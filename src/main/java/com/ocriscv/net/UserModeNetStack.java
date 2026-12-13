package com.ocriscv.net;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.StandardProtocolFamily;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.DatagramChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.ocriscv.platform.VirtioNetDevice;

/**
 * Pure-Java user-mode SLIRP-style NAT network stack implementing {@link VirtioNetDevice.NetBackend}.
 *
 * <p>
 * Provides a virtual {@code 10.0.2.0/24} LAN for RISC-V Linux guests:
 * <ul>
 * <li>Gateway / DHCP / DNS IP: {@code 10.0.2.2} (MAC {@code 52:54:00:12:35:02})</li>
 * <li>Guest leased IP: {@code 10.0.2.15} (Subnet {@code 255.255.255.0})</li>
 * <li>ARP responder for {@code 10.0.2.2}</li>
 * <li>DHCP server (UDP 67/68, full DORA)</li>
 * <li>ICMP Echo responder for {@code 10.0.2.2}</li>
 * <li>Asynchronous non-blocking DNS forwarder (UDP 53 on {@code 10.0.2.2})</li>
 * <li>Non-blocking NIO {@link Selector}-driven TCP NAT proxy (capped at {@value #MAX_TCP_SOCKETS} sockets)</li>
 * <li>Non-blocking NIO {@link DatagramChannel} UDP NAT proxy (capped at {@value #MAX_UDP_SOCKETS} sockets)</li>
 * </ul>
 * All outbound DNS, TCP, and UDP traffic is strictly gated by {@link NetAccessPolicy}.
 */
public final class UserModeNetStack implements VirtioNetDevice.NetBackend {

    public static final int VIRTUAL_SUBNET = NetPacketUtil.ipToInt(10, 0, 2, 0);
    public static final int SUBNET_MASK = NetPacketUtil.ipToInt(255, 255, 255, 0);
    public static final int GATEWAY_IP = NetPacketUtil.ipToInt(10, 0, 2, 2);
    public static final int GUEST_IP = NetPacketUtil.ipToInt(10, 0, 2, 15);
    public static final int SUBNET_BROADCAST_IP = NetPacketUtil.ipToInt(10, 0, 2, 255);
    public static final int BROADCAST_IP = NetPacketUtil.ipToInt(255, 255, 255, 255);

    /** In-game multi-VM virtual LAN subnet ({@code 10.0.0.0/8}) sharing {@code 10.0.2.2} &amp; {@code 10.0.2.3}. */
    public static final int LAN_SUBNET = NetPacketUtil.ipToInt(10, 0, 0, 0);
    public static final int LAN_SUBNET_MASK = NetPacketUtil.ipToInt(255, 0, 0, 0);
    public static final int LAN_SUBNET_BROADCAST_IP = NetPacketUtil.ipToInt(10, 255, 255, 255);
    public static final int OC_MODEM_BRIDGE_IP = OcModemBridge.BRIDGE_IP;

    public static final byte[] GATEWAY_MAC = new byte[] { 0x52, 0x54, 0x00, 0x12, 0x35, 0x02 };
    public static final byte[] OC_MODEM_BRIDGE_MAC = OcModemBridge.BRIDGE_MAC;

    public static final int MAX_TCP_SOCKETS = 64;
    public static final int MAX_UDP_SOCKETS = 32;
    public static final int TCP_MSS = 1460;
    public static final int DHCP_LEASE_SECONDS = 86400;

    private static final int MAX_RX_QUEUE_FRAMES = 512;
    private static final int RX_BACKPRESSURE_LIMIT = MAX_RX_QUEUE_FRAMES - 64;
    private static final int MAX_TCP_TX_BUFFER_BYTES = 256 * 1024;
    private static final int TCP_HOST_WINDOW = 65535;
    private static final long TCP_IDLE_TIMEOUT_MS = 120_000L;
    private static final long TCP_CLOSING_TIMEOUT_MS = 15_000L;
    private static final long UDP_IDLE_TIMEOUT_MS = 60_000L;
    private static final long CLEANUP_INTERVAL_MS = 1_000L;
    private static final int DNS_THREADS = 2;
    private static final int DNS_MAX_PENDING = 32;
    private static final int DNS_TTL_SECONDS = 60;
    private static final int DNS_MAX_UDP_BYTES = 512;
    private static final int ICMP_MAX_THREADS = 8;
    private static final int ICMP_MAX_PENDING = 32;
    private static final int ICMP_TIMEOUT_MS = 2_000;
    private static final int MAX_UDP_PAYLOAD = NetPacketUtil.MTU - NetPacketUtil.IPV4_MIN_HEADER_LEN
        - NetPacketUtil.UDP_HEADER_LEN;
    private static final int MAX_IPV4_UDP_PAYLOAD = 65535 - NetPacketUtil.IPV4_MIN_HEADER_LEN
        - NetPacketUtil.UDP_HEADER_LEN;
    private static final int UDP_MAX_TRACKED_PEERS = 64;
    private static final int IP_HOST_CACHE_MAX = 256;

    private static final int DHCP_SERVER_PORT = 67;
    private static final int DHCP_CLIENT_PORT = 68;
    private static final int DNS_PORT = 53;
    private static final int DHCP_MAGIC_COOKIE = 0x6382_5363;

    private static final int DHCP_MSG_DISCOVER = 1;
    private static final int DHCP_MSG_OFFER = 2;
    private static final int DHCP_MSG_REQUEST = 3;
    private static final int DHCP_MSG_ACK = 5;
    private static final int DHCP_MSG_NAK = 6;
    private static final int DHCP_MSG_RELEASE = 7;

    private static final int DNS_TYPE_A = 1;
    private static final int DNS_TYPE_AAAA = 28;
    private static final int DNS_TYPE_ANY = 255;
    private static final int DNS_CLASS_IN = 1;

    private static final int DNS_RCODE_NOERROR = 0;
    private static final int DNS_RCODE_FORMERR = 1;
    private static final int DNS_RCODE_SERVFAIL = 2;
    private static final int DNS_RCODE_NXDOMAIN = 3;
    private static final int DNS_RCODE_REFUSED = 5;

    private static final byte[] TCP_MSS_OPTION = new byte[] { 0x02, 0x04, (byte) ((TCP_MSS >>> 8) & 0xFF),
        (byte) (TCP_MSS & 0xFF) };

    private static final AtomicInteger DNS_THREAD_COUNTER = new AtomicInteger(1);
    private static final AtomicInteger ICMP_THREAD_COUNTER = new AtomicInteger(1);

    /**
     * Pluggable DNS resolver interface (defaults to {@link InetAddress#getAllByName(String)}).
     */
    public interface DnsResolver {

        InetAddress[] resolveAll(String hostname) throws UnknownHostException;
    }

    /**
     * Pluggable ICMP Echo reachability prober for external IPv4 hosts.
     */
    public interface IcmpProber {

        boolean isReachable(InetAddress addr, int timeoutMs) throws IOException;
    }

    private static final DnsResolver SYSTEM_DNS_RESOLVER = new DnsResolver() {

        @Override
        public InetAddress[] resolveAll(String hostname) throws UnknownHostException {
            return InetAddress.getAllByName(hostname);
        }
    };

    private static volatile boolean windowsNativeIcmpVerified;
    private static volatile boolean windowsPreferPingExe;
    private static volatile boolean unixPingNumericFlagSupported = true;

    private static final int PING_OUTPUT_CAPTURE_LIMIT = 4096;

    private static final IcmpProber SYSTEM_ICMP_PROBER = new IcmpProber() {

        @Override
        public boolean isReachable(InetAddress addr, int timeoutMs) throws IOException {
            if (addr == null) {
                return false;
            }
            int clampedMs = Math.max(200, Math.min(timeoutMs, 10_000));
            String os = System.getProperty("os.name", "")
                .toLowerCase(Locale.ROOT);
            if (os.contains("win")) {
                return probeWindowsIcmp(addr, clampedMs);
            }
            if (addr instanceof Inet4Address) {
                return probeUnixIpv4Icmp(addr, os.contains("mac"), clampedMs);
            }
            return addr.isReachable(clampedMs);
        }
    };

    private static boolean probeWindowsIcmp(InetAddress addr, int clampedMs) throws IOException {
        boolean isIpv4 = addr instanceof Inet4Address;
        String ipLiteral = isIpv4 ? NetPacketUtil.ipv4IntToString(NetPacketUtil.ipv4BytesToInt(addr.getAddress()))
            : null;
        boolean java9Plus = isJava9OrNewer(System.getProperty("java.specification.version", ""));

        // On Windows Java 8 (pre-JDK-8133015), InetAddress.isReachable() does NOT call Win32
        // IcmpSendEcho for unprivileged processes and falls back to TCP port 7 (100% loss on the
        // internet). Also bypass isReachable() once ping.exe is latched (e.g. firewall blocking java.exe).
        if (isIpv4 && (!java9Plus || windowsPreferPingExe)) {
            Boolean exeResult = tryWindowsPingExe(ipLiteral, clampedMs);
            if (exeResult != null) {
                return exeResult.booleanValue();
            }
            return addr.isReachable(clampedMs);
        }

        boolean nativeFailedFastOrThrew = false;
        long t0 = System.nanoTime();
        try {
            if (addr.isReachable(clampedMs)) {
                windowsNativeIcmpVerified = true;
                return true;
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            if (elapsedMs < (clampedMs / 2)) {
                nativeFailedFastOrThrew = true;
            }
        } catch (IOException e) {
            nativeFailedFastOrThrew = true;
            if (!isIpv4) {
                throw e;
            }
        }

        // Fall back to Windows ping.exe if native IcmpSendEcho threw, failed fast (Winsock/firewall
        // rejection), or has never succeeded on this JVM yet (e.g. Windows Defender Firewall silently
        // dropping ICMP for java.exe while permitting ping.exe).
        if (isIpv4 && (nativeFailedFastOrThrew || !windowsNativeIcmpVerified)) {
            Boolean exeResult = tryWindowsPingExe(ipLiteral, clampedMs);
            if (Boolean.TRUE.equals(exeResult)) {
                windowsPreferPingExe = true;
                return true;
            }
        }
        return false;
    }

    private static Boolean tryWindowsPingExe(String ipLiteral, int clampedMs) {
        ProcessBuilder pb = new ProcessBuilder("ping", "-n", "1", "-w", String.valueOf(clampedMs), ipLiteral);
        pb.redirectErrorStream(true);
        Process proc = null;
        try {
            proc = pb.start();
            boolean finished = proc.waitFor(clampedMs + 1000L, TimeUnit.MILLISECONDS);
            if (!finished) {
                return Boolean.FALSE;
            }
            String out = readBoundedOutput(proc.getInputStream(), PING_OUTPUT_CAPTURE_LIMIT);
            // Windows ping.exe can exit 0 on "Destination host unreachable" (Type 3); require TTL=<digits>.
            return Boolean.valueOf(proc.exitValue() == 0 && isWindowsPingEchoReply(out));
        } catch (InterruptedException e) {
            Thread.currentThread()
                .interrupt();
            return Boolean.FALSE;
        } catch (IOException e) {
            return null;
        } finally {
            if (proc != null) {
                proc.destroyForcibly();
            }
        }
    }

    private static boolean probeUnixIpv4Icmp(InetAddress addr, boolean isMac, int clampedMs) throws IOException {
        String ipLiteral = NetPacketUtil.ipv4IntToString(NetPacketUtil.ipv4BytesToInt(addr.getAddress()));
        int timeoutSec = Math.max(1, (clampedMs + 999) / 1000);
        boolean useNumeric = unixPingNumericFlagSupported;

        long t0 = System.nanoTime();
        Integer exitCode = tryUnixPing(buildUnixPingCommand(ipLiteral, timeoutSec, isMac, useNumeric), clampedMs);
        if (exitCode == null) {
            return addr.isReachable(clampedMs);
        }
        if (exitCode.intValue() == 0) {
            return true;
        }
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        // If ping exited non-zero immediately with -n (e.g. BusyBox builds lacking -n), retry without -n.
        if (useNumeric && elapsedMs < 500L) {
            long t1 = System.nanoTime();
            Integer retryExit = tryUnixPing(buildUnixPingCommand(ipLiteral, timeoutSec, isMac, false), clampedMs);
            if (retryExit != null && retryExit.intValue() == 0) {
                unixPingNumericFlagSupported = false;
                return true;
            }
            elapsedMs = (System.nanoTime() - t1) / 1_000_000L;
        }

        // If system ping failed immediately (e.g. container lacking cap_net_raw / ping_group_range),
        // fall back to JVM InetAddress.isReachable().
        if (elapsedMs < 500L) {
            return addr.isReachable(clampedMs);
        }
        return false;
    }

    private static Integer tryUnixPing(List<String> cmd, int clampedMs) {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        File devNull = new File("/dev/null");
        boolean redirectedToDevNull = devNull.exists();
        if (redirectedToDevNull) {
            pb.redirectOutput(devNull);
            pb.redirectError(devNull);
        } else {
            pb.redirectErrorStream(true);
        }
        Process proc = null;
        try {
            proc = pb.start();
            boolean finished = proc.waitFor(clampedMs + 500L, TimeUnit.MILLISECONDS);
            if (!finished) {
                return Integer.valueOf(-1);
            }
            if (!redirectedToDevNull) {
                readBoundedOutput(proc.getInputStream(), PING_OUTPUT_CAPTURE_LIMIT);
            }
            return Integer.valueOf(proc.exitValue());
        } catch (InterruptedException e) {
            Thread.currentThread()
                .interrupt();
            return Integer.valueOf(-1);
        } catch (IOException e) {
            return null;
        } finally {
            if (proc != null) {
                proc.destroyForcibly();
            }
        }
    }

    private static String readBoundedOutput(InputStream in, int maxBytes) {
        if (in == null || maxBytes <= 0) {
            return "";
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(256);
        byte[] buf = new byte[256];
        int remaining = maxBytes;
        try {
            while (remaining > 0) {
                int n = in.read(buf, 0, Math.min(buf.length, remaining));
                if (n <= 0) {
                    break;
                }
                baos.write(buf, 0, n);
                remaining -= n;
            }
        } catch (IOException ignored) {
            // Best-effort read of subprocess output.
        }
        return new String(baos.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    static List<String> buildUnixPingCommand(String ipLiteral, int timeoutSec, boolean isMac, boolean includeNumeric) {
        List<String> cmd = new ArrayList<String>(7);
        cmd.add("ping");
        cmd.add("-c");
        cmd.add("1");
        cmd.add(isMac ? "-t" : "-W");
        cmd.add(String.valueOf(Math.max(1, timeoutSec)));
        if (includeNumeric) {
            cmd.add("-n");
        }
        cmd.add(ipLiteral);
        return cmd;
    }

    static boolean isJava9OrNewer(String javaSpecVersion) {
        if (javaSpecVersion == null) {
            return false;
        }
        String trimmed = javaSpecVersion.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("1.")) {
            return false;
        }
        int end = 0;
        while (end < trimmed.length() && trimmed.charAt(end) >= '0' && trimmed.charAt(end) <= '9') {
            end++;
        }
        if (end == 0) {
            return false;
        }
        try {
            return Integer.parseInt(trimmed.substring(0, end)) >= 9;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * Checks whether Windows {@code ping.exe} output contains a genuine Echo Reply {@code TTL=<digits>}
     * token (locale-independent across English/Chinese/etc.), rejecting Windows {@code ping.exe}'s
     * exit-code-0 false positives such as {@code Destination host unreachable}.
     */
    static boolean isWindowsPingEchoReply(String output) {
        if (output == null || output.isEmpty()) {
            return false;
        }
        String lower = output.toLowerCase(Locale.ROOT);
        int idx = 0;
        while ((idx = lower.indexOf("ttl=", idx)) >= 0) {
            int digitPos = idx + 4;
            boolean boundaryBefore = (idx == 0) || Character.isWhitespace(lower.charAt(idx - 1))
                || lower.charAt(idx - 1) == ':';
            if (boundaryBefore && digitPos < lower.length()) {
                char c = lower.charAt(digitPos);
                if (c >= '0' && c <= '9') {
                    return true;
                }
            }
            idx += 4;
        }
        return false;
    }

    private enum TcpState {
        SYN_SENT,
        SYN_RECEIVED,
        ESTABLISHED,
        FIN_WAIT,
        CLOSE_WAIT,
        LAST_ACK,
        CLOSED
    }

    private static final class TcpKey {

        final int guestIp;
        final int guestPort;
        final int remoteIp;
        final int remotePort;

        TcpKey(int guestIp, int guestPort, int remoteIp, int remotePort) {
            this.guestIp = guestIp;
            this.guestPort = guestPort;
            this.remoteIp = remoteIp;
            this.remotePort = remotePort;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof TcpKey)) {
                return false;
            }
            TcpKey other = (TcpKey) o;
            return guestIp == other.guestIp && guestPort == other.guestPort
                && remoteIp == other.remoteIp
                && remotePort == other.remotePort;
        }

        @Override
        public int hashCode() {
            int h = guestIp;
            h = 31 * h + guestPort;
            h = 31 * h + remoteIp;
            h = 31 * h + remotePort;
            return h;
        }
    }

    private static final class TcpConn {

        final TcpKey key;
        final SocketChannel channel;
        SelectionKey selectionKey;
        TcpState state;
        int hostSeq;
        int hostAcked;
        int guestNextSeq;
        int guestWindow;
        int guestMss;
        boolean hostFinSent;
        boolean guestFinReceived;
        boolean outputShutdown;
        final Deque<ByteBuffer> txToRemote = new ArrayDeque<ByteBuffer>();
        int txQueuedBytes;
        long lastActivityMs;

        TcpConn(TcpKey key, SocketChannel channel, int initialHostSeq, int guestNextSeq, int guestWindow,
            int guestMss) {
            this.key = key;
            this.channel = channel;
            this.state = TcpState.SYN_SENT;
            this.hostSeq = initialHostSeq;
            this.hostAcked = initialHostSeq;
            this.guestNextSeq = guestNextSeq;
            this.guestWindow = guestWindow > 0 ? guestWindow : TCP_MSS;
            this.guestMss = guestMss;
            this.lastActivityMs = System.currentTimeMillis();
        }
    }

    private static final class UdpKey {

        final int guestIp;
        final int guestPort;

        UdpKey(int guestIp, int guestPort) {
            this.guestIp = guestIp;
            this.guestPort = guestPort;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof UdpKey)) {
                return false;
            }
            UdpKey other = (UdpKey) o;
            return guestIp == other.guestIp && guestPort == other.guestPort;
        }

        @Override
        public int hashCode() {
            return 31 * guestIp + guestPort;
        }
    }

    private static final class UdpBinding {

        final UdpKey key;
        final DatagramChannel channel;
        SelectionKey selectionKey;
        long lastActivityMs;
        final LinkedHashMap<Long, Long> contactedPeers = new LinkedHashMap<Long, Long>(16, 0.75f, true) {

            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, Long> eldest) {
                return size() > UDP_MAX_TRACKED_PEERS;
            }
        };

        UdpBinding(UdpKey key, DatagramChannel channel) {
            this.key = key;
            this.channel = channel;
            this.lastActivityMs = System.currentTimeMillis();
        }

        private static long peerKey(int remoteIp, int remotePort) {
            return (((long) remoteIp) << 32) | (remotePort & 0xFFFFL);
        }

        void recordContactedPeer(int remoteIp, int remotePort, long nowMs) {
            contactedPeers.put(Long.valueOf(peerKey(remoteIp, remotePort)), Long.valueOf(nowMs));
        }

        boolean isContactedPeer(int remoteIp, int remotePort, long nowMs) {
            Long key = Long.valueOf(peerKey(remoteIp, remotePort));
            Long lastOutbound = contactedPeers.get(key);
            if (lastOutbound == null) {
                return false;
            }
            if (nowMs - lastOutbound.longValue() >= UDP_IDLE_TIMEOUT_MS) {
                contactedPeers.remove(key);
                return false;
            }
            return true;
        }

        void pruneExpiredPeers(long nowMs) {
            Iterator<Map.Entry<Long, Long>> it = contactedPeers.entrySet()
                .iterator();
            while (it.hasNext()) {
                if (nowMs - it.next()
                    .getValue()
                    .longValue() >= UDP_IDLE_TIMEOUT_MS) {
                    it.remove();
                }
            }
        }
    }

    private final NetAccessPolicy policy;
    private final DnsResolver dnsResolver;
    private final IcmpProber icmpProber;
    private final byte[] guestMac = new byte[6];
    private final int leasedGuestIp;
    private final int subnetMask;
    private final int subnetBroadcastIp;
    private final ConcurrentLinkedQueue<byte[]> rxQueue = new ConcurrentLinkedQueue<byte[]>();
    private final AtomicInteger rxQueueSize = new AtomicInteger(0);
    private final AtomicInteger ipIdCounter = new AtomicInteger(1);
    private final AtomicInteger seqSeed = new AtomicInteger(0x1020_3040);
    private final AtomicLong accessEpoch = new AtomicLong(1L);

    private volatile OcVmNetEndpoint lanEndpoint;
    private volatile OcModemBridge modemBridge;
    private volatile Runnable rxWakeCallback;

    private final Map<TcpKey, TcpConn> tcpConns = new HashMap<TcpKey, TcpConn>();
    private final Map<UdpKey, UdpBinding> udpBindings = new HashMap<UdpKey, UdpBinding>();
    private final Map<Integer, String> ipToHostname = Collections
        .synchronizedMap(new LinkedHashMap<Integer, String>(64, 0.75f, true) {

            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<Integer, String> eldest) {
                return size() > IP_HOST_CACHE_MAX;
            }
        });

    private final ByteBuffer tcpReadBuf = ByteBuffer.allocate(TCP_MSS * 4);
    private final ByteBuffer udpReadBuf = ByteBuffer.allocate(MAX_IPV4_UDP_PAYLOAD + 64);

    private final Selector selector;
    private final ExecutorService dnsExecutor;
    private final ExecutorService icmpExecutor;
    private long lastCleanupMs = System.currentTimeMillis();
    private volatile boolean externalAccessActive = true;
    private volatile boolean closed;

    public UserModeNetStack(NetAccessPolicy policy) {
        this(policy, VirtioNetDevice.DEFAULT_MAC, GUEST_IP, SUBNET_MASK, SYSTEM_DNS_RESOLVER, SYSTEM_ICMP_PROBER);
    }

    public UserModeNetStack(NetAccessPolicy policy, byte[] guestMac) {
        this(policy, guestMac, GUEST_IP, SUBNET_MASK, SYSTEM_DNS_RESOLVER, SYSTEM_ICMP_PROBER);
    }

    public UserModeNetStack(NetAccessPolicy policy, byte[] guestMac, DnsResolver dnsResolver) {
        this(policy, guestMac, GUEST_IP, SUBNET_MASK, dnsResolver, SYSTEM_ICMP_PROBER);
    }

    public UserModeNetStack(NetAccessPolicy policy, byte[] guestMac, DnsResolver dnsResolver, IcmpProber icmpProber) {
        this(policy, guestMac, GUEST_IP, SUBNET_MASK, dnsResolver, icmpProber);
    }

    public UserModeNetStack(NetAccessPolicy policy, byte[] guestMac, int leasedGuestIp, int subnetMask,
        DnsResolver dnsResolver, IcmpProber icmpProber) {
        if (policy == null) {
            throw new IllegalArgumentException("policy must not be null");
        }
        this.policy = policy;
        this.dnsResolver = dnsResolver != null ? dnsResolver : SYSTEM_DNS_RESOLVER;
        this.icmpProber = icmpProber != null ? icmpProber : SYSTEM_ICMP_PROBER;
        if (guestMac != null && guestMac.length == 6) {
            System.arraycopy(guestMac, 0, this.guestMac, 0, 6);
        } else {
            System.arraycopy(VirtioNetDevice.DEFAULT_MAC, 0, this.guestMac, 0, 6);
        }
        this.leasedGuestIp = (leasedGuestIp != 0) ? leasedGuestIp : GUEST_IP;
        this.subnetMask = (subnetMask != 0) ? subnetMask : SUBNET_MASK;
        this.subnetBroadcastIp = (this.leasedGuestIp & this.subnetMask) | ~this.subnetMask;

        Selector sel = null;
        try {
            sel = Selector.open();
        } catch (IOException ignored) {
            sel = null;
        }
        this.selector = sel;

        ThreadPoolExecutor exec = new ThreadPoolExecutor(
            DNS_THREADS,
            DNS_THREADS,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(DNS_MAX_PENDING),
            new ThreadFactory() {

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ocriscv-net-dns-" + DNS_THREAD_COUNTER.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });
        exec.allowCoreThreadTimeOut(true);
        this.dnsExecutor = exec;

        ThreadPoolExecutor icmpExec = new ThreadPoolExecutor(
            ICMP_MAX_THREADS,
            ICMP_MAX_THREADS,
            30L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(ICMP_MAX_PENDING),
            new ThreadFactory() {

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ocriscv-net-icmp-" + ICMP_THREAD_COUNTER.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            });
        icmpExec.allowCoreThreadTimeOut(true);
        this.icmpExecutor = icmpExec;
    }

    /**
     * Derives a deterministic, persistent, locally-administered unicast MAC address
     * ({@code 52:54:XX:XX:XX:XX}) from SHA-256 of {@code machineNodeAddress}, avoiding collisions
     * with {@link #GATEWAY_MAC}, {@link #OC_MODEM_BRIDGE_MAC}, and broadcast.
     */
    public static byte[] deriveVmMac(String machineNodeAddress) {
        if (machineNodeAddress == null || machineNodeAddress.isEmpty()) {
            return Arrays.copyOf(VirtioNetDevice.DEFAULT_MAC, 6);
        }
        byte[] hash = sha256(machineNodeAddress);
        byte[] mac = new byte[] { 0x52, 0x54, hash[0], hash[1], hash[2], hash[3] };
        if (Arrays.equals(mac, GATEWAY_MAC) || Arrays.equals(mac, OC_MODEM_BRIDGE_MAC)
            || Arrays.equals(mac, NetPacketUtil.BROADCAST_MAC)) {
            mac[5] ^= 0x10;
        }
        return mac;
    }

    /**
     * Derives a deterministic, persistent VM LAN IPv4 address inside {@code 10.0.0.0/8}
     * ({@code 10.<1..254>.<0..255>.<1..254>}, strictly excluding {@code 10.0.2.0/24}) from SHA-256
     * of {@code machineNodeAddress}.
     */
    public static int deriveVmLanIp(String machineNodeAddress) {
        if (machineNodeAddress == null || machineNodeAddress.isEmpty()) {
            return GUEST_IP;
        }
        byte[] hash = sha256(machineNodeAddress);
        int b1 = 1 + ((hash[4] & 0xFF) % 254);
        int b2 = hash[5] & 0xFF;
        int b3 = 1 + ((hash[6] & 0xFF) % 254);
        return NetPacketUtil.ipToInt(10, b1, b2, b3);
    }

    private static byte[] sha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return md.digest(input.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 must be available in standard JVM", e);
        }
    }

    public NetAccessPolicy getPolicy() {
        return policy;
    }

    public byte[] getGuestMac() {
        return Arrays.copyOf(guestMac, 6);
    }

    public void setGuestMac(byte[] mac) {
        if (mac != null && mac.length == 6 && (mac[0] & 1) == 0) {
            System.arraycopy(mac, 0, this.guestMac, 0, 6);
        }
    }

    public int getLeasedGuestIp() {
        return leasedGuestIp;
    }

    public int getSubnetMask() {
        return subnetMask;
    }

    public OcVmNetEndpoint getLanEndpoint() {
        return lanEndpoint;
    }

    public OcModemBridge getModemBridge() {
        return modemBridge;
    }

    /**
     * Attaches an {@link OcVmNetEndpoint} and automatically wires the virtual {@link OcModemBridge}
     * at {@code 10.0.2.3} ({@code oc-modem.oc}) onto both this stack and the endpoint.
     */
    public OcModemBridge attachVirtualLan(OcVmNetEndpoint endpoint, Runnable rxWakeCallback) {
        this.lanEndpoint = endpoint;
        this.rxWakeCallback = rxWakeCallback;
        if (endpoint == null) {
            this.modemBridge = null;
            return null;
        }
        OcModemBridge bridge = new OcModemBridge(endpoint, new OcModemBridge.FrameEmitter() {

            @Override
            public void emitBridgeRxFrame(byte[] ethFrame) {
                enqueueRxFrame(ethFrame);
                Runnable wake = UserModeNetStack.this.rxWakeCallback;
                if (wake != null) {
                    wake.run();
                }
            }

            @Override
            public int nextIpId() {
                return UserModeNetStack.this.nextIpId();
            }

            @Override
            public byte[] getGuestMac() {
                return UserModeNetStack.this.getGuestMac();
            }

            @Override
            public int getGuestIp() {
                return UserModeNetStack.this.leasedGuestIp;
            }
        });
        this.modemBridge = bridge;
        endpoint.setModemBridge(bridge);
        return bridge;
    }

    /** Enqueues an inbound raw L2 Ethernet frame received from the OC virtual LAN (lock-free). */
    public void enqueueLanRxFrame(byte[] rawEthFrame) {
        enqueueRxFrame(rawEthFrame);
    }

    public boolean isExternalAccessActive() {
        return externalAccessActive;
    }

    public void setExternalAccessActive(boolean active) {
        if (!active) {
            revokeExternalAccess();
        } else {
            externalAccessActive = true;
        }
    }

    public int getActiveTcpCount() {
        return tcpConns.size();
    }

    public int getActiveUdpCount() {
        return udpBindings.size();
    }

    private int nextIpId() {
        return ipIdCounter.getAndIncrement() & 0xFFFF;
    }

    private int nextInitialSeq() {
        return seqSeed.addAndGet(0x0102_0305);
    }

    private void enqueueRxFrame(byte[] frame) {
        if (closed || frame == null) {
            return;
        }
        if (rxQueueSize.get() >= MAX_RX_QUEUE_FRAMES) {
            return;
        }
        rxQueue.offer(frame);
        rxQueueSize.incrementAndGet();
    }

    @Override
    public boolean hasPendingRxFrame() {
        return !rxQueue.isEmpty();
    }

    @Override
    public byte[] pollRxFrame() {
        byte[] frame = rxQueue.poll();
        if (frame != null) {
            rxQueueSize.decrementAndGet();
        }
        return frame;
    }

    @Override
    public void onGuestTxFrame(byte[] frame) {
        if (closed || frame == null || frame.length < NetPacketUtil.ETH_HEADER_LEN) {
            return;
        }
        // Track guest unicast source MAC if valid
        if ((frame[6] & 1) == 0) {
            System.arraycopy(frame, 6, guestMac, 0, 6);
        }

        int etherType = NetPacketUtil.getU16(frame, 12);
        OcVmNetEndpoint lan = this.lanEndpoint;
        OcModemBridge bridge = this.modemBridge;
        boolean lanActive = (lan != null && lan.isActive());

        // 1. Virtual OC Modem Bridge destination (10.0.2.3, MAC 52:54:00:12:35:03)
        if (macEquals(frame, 0, OC_MODEM_BRIDGE_MAC)) {
            if (bridge != null) {
                bridge.onGuestTxFrame(frame);
            }
            return;
        }

        // 2. Virtual SLIRP Gateway destination (10.0.2.2, MAC 52:54:00:12:35:02)
        if (macEquals(frame, 0, GATEWAY_MAC)) {
            if (etherType == NetPacketUtil.ETH_TYPE_ARP) {
                handleArp(frame);
            } else if (etherType == NetPacketUtil.ETH_TYPE_IPV4) {
                if (bridge != null && extractIpv4DstIp(frame) == OC_MODEM_BRIDGE_IP) {
                    bridge.onGuestTxFrame(frame);
                } else {
                    handleIpv4(frame);
                }
            }
            return;
        }

        // 3. Broadcast / Multicast destination
        boolean isBroadcast = macEquals(frame, 0, NetPacketUtil.BROADCAST_MAC);
        boolean isMulticast = !isBroadcast && ((frame[0] & 1) != 0);
        if (isBroadcast || isMulticast) {
            if (etherType == NetPacketUtil.ETH_TYPE_ARP) {
                int targetIp = extractArpTargetIp(frame);
                if (targetIp == GATEWAY_IP) {
                    handleArp(frame);
                    return;
                }
                if (targetIp == OC_MODEM_BRIDGE_IP && bridge != null) {
                    bridge.handleArp(frame);
                    return;
                }
                if (lanActive) {
                    lan.enqueueEthernetFrame(frame);
                }
                return;
            }
            if (etherType == NetPacketUtil.ETH_TYPE_IPV4 && isDhcpClientRequestFrame(frame)) {
                handleIpv4(frame);
                return;
            }
            if (lanActive) {
                lan.enqueueEthernetFrame(frame);
            }
            return;
        }

        // 4. Any other unicast MAC -> direct L2 virtual LAN forwarding over OC Switch/Relay!
        if (lanActive) {
            lan.enqueueEthernetFrame(frame);
        }
    }

    private static boolean macEquals(byte[] frame, int off, byte[] expected) {
        if (frame == null || expected == null || frame.length < off + 6 || expected.length < 6) {
            return false;
        }
        return frame[off] == expected[0] && frame[off + 1] == expected[1]
            && frame[off + 2] == expected[2]
            && frame[off + 3] == expected[3]
            && frame[off + 4] == expected[4]
            && frame[off + 5] == expected[5];
    }

    private static int extractArpTargetIp(byte[] frame) {
        if (frame.length < NetPacketUtil.ETH_HEADER_LEN + 28) {
            return 0;
        }
        return NetPacketUtil.getU32(frame, NetPacketUtil.ETH_HEADER_LEN + 24);
    }

    private static int extractIpv4DstIp(byte[] frame) {
        if (frame.length < NetPacketUtil.ETH_HEADER_LEN + NetPacketUtil.IPV4_MIN_HEADER_LEN) {
            return 0;
        }
        return NetPacketUtil.getU32(frame, NetPacketUtil.ETH_HEADER_LEN + 16);
    }

    private boolean isDhcpClientRequestFrame(byte[] frame) {
        int ipOff = NetPacketUtil.ETH_HEADER_LEN;
        if (frame.length < ipOff + NetPacketUtil.IPV4_MIN_HEADER_LEN + NetPacketUtil.UDP_HEADER_LEN) {
            return false;
        }
        int verIhl = frame[ipOff] & 0xFF;
        if ((verIhl >>> 4) != 4) {
            return false;
        }
        int ihl = (verIhl & 0x0F) * 4;
        if (ihl < NetPacketUtil.IPV4_MIN_HEADER_LEN || frame.length < ipOff + ihl + NetPacketUtil.UDP_HEADER_LEN) {
            return false;
        }
        if ((frame[ipOff + 9] & 0xFF) != NetPacketUtil.IP_PROTO_UDP) {
            return false;
        }
        int dstIp = NetPacketUtil.getU32(frame, ipOff + 16);
        int dstPort = NetPacketUtil.getU16(frame, ipOff + ihl + 2);
        return dstPort == DHCP_SERVER_PORT
            && (dstIp == BROADCAST_IP || dstIp == GATEWAY_IP || dstIp == subnetBroadcastIp);
    }

    // -------------------------------------------------------------------------
    // ARP
    // -------------------------------------------------------------------------

    private void handleArp(byte[] frame) {
        if (frame.length < NetPacketUtil.ETH_HEADER_LEN + 28) {
            return;
        }
        int off = NetPacketUtil.ETH_HEADER_LEN;
        int htype = NetPacketUtil.getU16(frame, off);
        int ptype = NetPacketUtil.getU16(frame, off + 2);
        int hlen = frame[off + 4] & 0xFF;
        int plen = frame[off + 5] & 0xFF;
        int oper = NetPacketUtil.getU16(frame, off + 6);
        if (htype != 1 || ptype != NetPacketUtil.ETH_TYPE_IPV4 || hlen != 6 || plen != 4 || oper != 1) {
            return;
        }
        byte[] senderMac = Arrays.copyOfRange(frame, off + 8, off + 14);
        int senderIp = NetPacketUtil.getU32(frame, off + 14);
        int targetIp = NetPacketUtil.getU32(frame, off + 24);
        if (targetIp != GATEWAY_IP) {
            return;
        }

        byte[] arpReply = new byte[28];
        NetPacketUtil.putU16(arpReply, 0, 1); // Ethernet
        NetPacketUtil.putU16(arpReply, 2, NetPacketUtil.ETH_TYPE_IPV4);
        arpReply[4] = 6;
        arpReply[5] = 4;
        NetPacketUtil.putU16(arpReply, 6, 2); // ARP Reply
        System.arraycopy(GATEWAY_MAC, 0, arpReply, 8, 6);
        NetPacketUtil.putU32(arpReply, 14, GATEWAY_IP);
        System.arraycopy(senderMac, 0, arpReply, 18, 6);
        NetPacketUtil.putU32(arpReply, 24, senderIp);

        enqueueRxFrame(
            NetPacketUtil
                .buildEthernetFrame(senderMac, GATEWAY_MAC, NetPacketUtil.ETH_TYPE_ARP, arpReply, 0, arpReply.length));
    }

    // -------------------------------------------------------------------------
    // IPv4 Demultiplexing
    // -------------------------------------------------------------------------

    private void handleIpv4(byte[] frame) {
        int ipOff = NetPacketUtil.ETH_HEADER_LEN;
        if (frame.length < ipOff + NetPacketUtil.IPV4_MIN_HEADER_LEN) {
            return;
        }
        int verIhl = frame[ipOff] & 0xFF;
        if ((verIhl >>> 4) != 4) {
            return;
        }
        int ihl = (verIhl & 0x0F) * 4;
        if (ihl < NetPacketUtil.IPV4_MIN_HEADER_LEN) {
            return;
        }
        int totalLen = NetPacketUtil.getU16(frame, ipOff + 2);
        if (totalLen < ihl || ipOff + totalLen > frame.length) {
            return;
        }
        int fragField = NetPacketUtil.getU16(frame, ipOff + 6);
        // Ignore IP fragments (MF bit or non-zero fragment offset)
        if ((fragField & 0x3FFF) != 0) {
            return;
        }
        int ttl = frame[ipOff + 8] & 0xFF;
        int proto = frame[ipOff + 9] & 0xFF;
        int srcIp = NetPacketUtil.getU32(frame, ipOff + 12);
        int dstIp = NetPacketUtil.getU32(frame, ipOff + 16);
        int l4Off = ipOff + ihl;
        int l4Len = totalLen - ihl;

        // Per RFC 1812: forwarded packets with TTL <= 1 expire at the gateway -> ICMP Time Exceeded (11/0).
        if (ttl <= 1 && dstIp != GATEWAY_IP
            && dstIp != BROADCAST_IP
            && dstIp != subnetBroadcastIp
            && dstIp != 0
            && srcIp != 0) {
            boolean isIcmpError = (proto == NetPacketUtil.IP_PROTO_ICMP) && l4Len >= 1
                && (frame[l4Off] & 0xFF) != NetPacketUtil.ICMP_TYPE_ECHO_REQUEST;
            if (!isIcmpError) {
                enqueueRxFrame(
                    NetPacketUtil.buildIcmpErrorFrame(
                        guestMac,
                        GATEWAY_MAC,
                        GATEWAY_IP,
                        srcIp,
                        nextIpId(),
                        NetPacketUtil.ICMP_TYPE_TIME_EXCEEDED,
                        NetPacketUtil.ICMP_CODE_TTL_EXCEEDED,
                        frame,
                        ipOff,
                        totalLen));
            }
            return;
        }

        if (proto == NetPacketUtil.IP_PROTO_ICMP) {
            handleIcmp(srcIp, dstIp, frame, ipOff, totalLen, l4Off, l4Len);
        } else if (proto == NetPacketUtil.IP_PROTO_UDP) {
            handleUdp(srcIp, dstIp, frame, l4Off, l4Len);
        } else if (proto == NetPacketUtil.IP_PROTO_TCP) {
            handleTcp(srcIp, dstIp, frame, l4Off, l4Len);
        }
    }

    // -------------------------------------------------------------------------
    // ICMP (Local Gateway Echo, Async Policy-Gated External Echo, ICMP Errors)
    // -------------------------------------------------------------------------

    private void handleIcmp(final int srcIp, final int dstIp, byte[] frame, int ipOff, int ipTotalLen, int l4Off,
        int l4Len) {
        if (l4Len < NetPacketUtil.ICMP_HEADER_LEN) {
            return;
        }
        int type = frame[l4Off] & 0xFF;
        int code = frame[l4Off + 1] & 0xFF;
        if (type != NetPacketUtil.ICMP_TYPE_ECHO_REQUEST || code != 0) {
            return;
        }

        // Instant local Echo Reply for virtual gateway 10.0.2.2
        if (dstIp == GATEWAY_IP) {
            enqueueRxFrame(
                NetPacketUtil.buildIcmpEchoReplyFrame(
                    guestMac,
                    GATEWAY_MAC,
                    GATEWAY_IP,
                    srcIp,
                    nextIpId(),
                    frame,
                    l4Off,
                    l4Len));
            return;
        }

        // Ignore broadcast, unspecified, or loopback-to-guest-self targets
        if (dstIp == 0 || dstIp == BROADCAST_IP || dstIp == subnetBroadcastIp || dstIp == srcIp) {
            return;
        }

        if (!policy.isNetworkingEnabled()) {
            teardownExternalConnections(true);
            enqueueRxFrame(
                NetPacketUtil.buildIcmpErrorFrame(
                    guestMac,
                    GATEWAY_MAC,
                    GATEWAY_IP,
                    srcIp,
                    nextIpId(),
                    NetPacketUtil.ICMP_TYPE_DEST_UNREACHABLE,
                    NetPacketUtil.ICMP_CODE_ADMIN_PROHIBITED,
                    frame,
                    ipOff,
                    ipTotalLen));
            return;
        }

        final InetAddress remoteAddr = NetPacketUtil.intToInetAddress(dstIp);
        final String knownHost = ipToHostname.get(Integer.valueOf(dstIp));
        if (!policy.isIcmpAllowed(remoteAddr, knownHost)) {
            enqueueRxFrame(
                NetPacketUtil.buildIcmpErrorFrame(
                    guestMac,
                    GATEWAY_MAC,
                    GATEWAY_IP,
                    srcIp,
                    nextIpId(),
                    NetPacketUtil.ICMP_TYPE_DEST_UNREACHABLE,
                    NetPacketUtil.ICMP_CODE_ADMIN_PROHIBITED,
                    frame,
                    ipOff,
                    ipTotalLen));
            return;
        }

        final byte[] dstMacCopy = Arrays.copyOf(guestMac, 6);
        final byte[] reqIcmpCopy = Arrays.copyOfRange(frame, l4Off, l4Off + l4Len);
        final long epoch = accessEpoch.get();
        try {
            icmpExecutor.execute(new Runnable() {

                @Override
                public void run() {
                    probeIcmpAsync(epoch, dstMacCopy, srcIp, dstIp, remoteAddr, knownHost, reqIcmpCopy);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // Bounded ICMP probe queue saturated; drop cleanly like congested network.
        }
    }

    private void probeIcmpAsync(long epoch, byte[] dstMac, int guestIp, int remoteIp, InetAddress remoteAddr,
        String knownHost, byte[] reqIcmp) {
        if (closed || accessEpoch.get() != epoch || !policy.isNetworkingEnabled()) {
            return;
        }
        try {
            if (icmpProber.isReachable(remoteAddr, ICMP_TIMEOUT_MS) && !closed
                && accessEpoch.get() == epoch
                && policy.isNetworkingEnabled()
                && policy.isIcmpAllowed(remoteAddr, knownHost)) {
                enqueueRxFrame(
                    NetPacketUtil.buildIcmpEchoReplyFrame(
                        dstMac,
                        GATEWAY_MAC,
                        remoteIp,
                        guestIp,
                        nextIpId(),
                        reqIcmp,
                        0,
                        reqIcmp.length));
            }
        } catch (Throwable ignored) {
            // Host unreachable / probe failure -> guest ping times out cleanly.
        }
    }

    // -------------------------------------------------------------------------
    // UDP (DHCP, DNS, Outbound UDP NAT Proxy)
    // -------------------------------------------------------------------------

    private void handleUdp(int srcIp, int dstIp, byte[] frame, int l4Off, int l4Len) {
        if (l4Len < NetPacketUtil.UDP_HEADER_LEN) {
            return;
        }
        int srcPort = NetPacketUtil.getU16(frame, l4Off);
        int dstPort = NetPacketUtil.getU16(frame, l4Off + 2);
        int udpLen = NetPacketUtil.getU16(frame, l4Off + 4);
        if (udpLen < NetPacketUtil.UDP_HEADER_LEN || udpLen > l4Len) {
            return;
        }
        int dataOff = l4Off + NetPacketUtil.UDP_HEADER_LEN;
        int dataLen = udpLen - NetPacketUtil.UDP_HEADER_LEN;

        if (dstPort == DHCP_SERVER_PORT
            && (dstIp == BROADCAST_IP || dstIp == GATEWAY_IP || dstIp == subnetBroadcastIp)) {
            handleDhcp(frame, dataOff, dataLen);
            return;
        }
        if (dstIp == GATEWAY_IP && dstPort == DNS_PORT) {
            handleDnsQuery(srcIp, srcPort, frame, dataOff, dataLen);
            return;
        }
        if (dstIp == GATEWAY_IP || dstIp == BROADCAST_IP || dstIp == subnetBroadcastIp || dstIp == 0) {
            return;
        }
        handleOutboundUdp(srcIp, srcPort, dstIp, dstPort, frame, dataOff, dataLen);
    }

    // -------------------------------------------------------------------------
    // DHCP Server (RFC 2131 DORA)
    // -------------------------------------------------------------------------

    private void handleDhcp(byte[] frame, int off, int len) {
        if (len < 240) {
            return;
        }
        int op = frame[off] & 0xFF;
        if (op != 1) { // BOOTREQUEST
            return;
        }
        int magic = NetPacketUtil.getU32(frame, off + 236);
        if (magic != DHCP_MAGIC_COOKIE) {
            return;
        }
        int xid = NetPacketUtil.getU32(frame, off + 4);
        int flags = NetPacketUtil.getU16(frame, off + 10);
        byte[] chaddr = Arrays.copyOfRange(frame, off + 28, off + 44);
        byte[] clientMac = Arrays.copyOf(chaddr, 6);

        int msgType = 0;
        boolean hasRequestedIp = false;
        int requestedIp = 0;
        int pos = off + 240;
        int end = off + len;
        while (pos < end) {
            int opt = frame[pos++] & 0xFF;
            if (opt == 0) {
                continue;
            }
            if (opt == 255) {
                break;
            }
            if (pos >= end) {
                break;
            }
            int optLen = frame[pos++] & 0xFF;
            if (pos + optLen > end) {
                break;
            }
            if (opt == 53 && optLen >= 1) {
                msgType = frame[pos] & 0xFF;
            } else if (opt == 50 && optLen == 4) {
                hasRequestedIp = true;
                requestedIp = NetPacketUtil.getU32(frame, pos);
            }
            pos += optLen;
        }

        int replyType;
        if (msgType == DHCP_MSG_DISCOVER) {
            replyType = DHCP_MSG_OFFER;
        } else if (msgType == DHCP_MSG_REQUEST) {
            if (hasRequestedIp && requestedIp != leasedGuestIp && requestedIp != 0) {
                replyType = DHCP_MSG_NAK;
            } else {
                replyType = DHCP_MSG_ACK;
            }
        } else if (msgType == DHCP_MSG_RELEASE) {
            return;
        } else {
            return;
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream(320);
        byte[] header = new byte[240];
        header[0] = 2; // BOOTREPLY
        header[1] = 1; // Ethernet
        header[2] = 6; // MAC length
        header[3] = 0;
        NetPacketUtil.putU32(header, 4, xid);
        NetPacketUtil.putU16(header, 10, flags);
        if (replyType != DHCP_MSG_NAK) {
            NetPacketUtil.putU32(header, 16, leasedGuestIp); // yiaddr
        }
        NetPacketUtil.putU32(header, 20, GATEWAY_IP); // siaddr
        System.arraycopy(chaddr, 0, header, 28, 16);
        NetPacketUtil.putU32(header, 236, DHCP_MAGIC_COOKIE);
        out.write(header, 0, header.length);

        // Option 53: DHCP Message Type
        out.write(53);
        out.write(1);
        out.write(replyType);

        // Option 54: Server Identifier
        writeDhcpIpOption(out, 54, GATEWAY_IP);

        if (replyType != DHCP_MSG_NAK) {
            // Option 51: Lease Time (86400s)
            out.write(51);
            out.write(4);
            writeBe32(out, DHCP_LEASE_SECONDS);

            // Option 1: Subnet Mask
            writeDhcpIpOption(out, 1, subnetMask);

            // Option 3: Router (10.0.2.2)
            writeDhcpIpOption(out, 3, GATEWAY_IP);

            // Option 6: DNS Server (10.0.2.2)
            writeDhcpIpOption(out, 6, GATEWAY_IP);

            // Option 28: Broadcast Address
            writeDhcpIpOption(out, 28, subnetBroadcastIp);

            // Option 26: Interface MTU (1500)
            out.write(26);
            out.write(2);
            out.write((NetPacketUtil.MTU >>> 8) & 0xFF);
            out.write(NetPacketUtil.MTU & 0xFF);
        }

        // Option 255: End
        out.write(255);

        while (out.size() < 300) {
            out.write(0);
        }

        byte[] dhcpPayload = out.toByteArray();
        boolean useBroadcast = (flags & 0x8000) != 0 || replyType == DHCP_MSG_NAK;
        byte[] dstMac = useBroadcast ? NetPacketUtil.BROADCAST_MAC : clientMac;
        int dstIp = useBroadcast ? BROADCAST_IP : leasedGuestIp;

        enqueueRxFrame(
            NetPacketUtil.buildUdpFrame(
                dstMac,
                GATEWAY_MAC,
                GATEWAY_IP,
                DHCP_SERVER_PORT,
                dstIp,
                DHCP_CLIENT_PORT,
                nextIpId(),
                dhcpPayload,
                0,
                dhcpPayload.length));
    }

    private static void writeDhcpIpOption(ByteArrayOutputStream out, int code, int ip) {
        out.write(code);
        out.write(4);
        writeBe32(out, ip);
    }

    private static void writeBe32(ByteArrayOutputStream out, int v) {
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    // -------------------------------------------------------------------------
    // Asynchronous DNS Forwarder (UDP 53 on 10.0.2.2)
    // -------------------------------------------------------------------------

    private void handleDnsQuery(final int guestIp, final int guestPort, byte[] frame, int off, int len) {
        if (len < 12) {
            return;
        }
        final int txId = NetPacketUtil.getU16(frame, off);
        final int queryFlags = NetPacketUtil.getU16(frame, off + 2);
        int qdCount = NetPacketUtil.getU16(frame, off + 4);
        // Must be standard query (QR=0, OPCODE=0)
        if ((queryFlags & 0xF800) != 0 || qdCount < 1) {
            return;
        }

        // Parse QNAME starting at offset + 12
        StringBuilder nameBuilder = new StringBuilder(64);
        int pos = off + 12;
        int end = off + len;
        boolean parsed = false;
        int labelCount = 0;
        while (pos < end && labelCount < 128) {
            int labelLen = frame[pos++] & 0xFF;
            if (labelLen == 0) {
                parsed = true;
                break;
            }
            if ((labelLen & 0xC0) != 0 || pos + labelLen > end) {
                break;
            }
            if (nameBuilder.length() > 0) {
                nameBuilder.append('.');
            }
            for (int i = 0; i < labelLen; i++) {
                nameBuilder.append((char) (frame[pos + i] & 0xFF));
            }
            pos += labelLen;
            labelCount++;
        }

        if (!parsed || pos + 4 > end) {
            sendDnsReply(guestIp, guestPort, txId, queryFlags, DNS_RCODE_FORMERR, new byte[0], null);
            return;
        }

        final int qtype = NetPacketUtil.getU16(frame, pos);
        final int qclass = NetPacketUtil.getU16(frame, pos + 2);
        final int qEnd = pos + 4;
        final byte[] questionBytes = Arrays.copyOfRange(frame, off + 12, qEnd);
        final String hostname = nameBuilder.toString();

        if (qclass != DNS_CLASS_IN) {
            sendDnsReply(guestIp, guestPort, txId, queryFlags, DNS_RCODE_NOERROR, questionBytes, null);
            return;
        }
        // Local in-game .oc DNS (never touches host DNS; works even when real internet is disabled).
        if (tryHandleLocalOcDns(guestIp, guestPort, txId, queryFlags, hostname, qtype, questionBytes)) {
            return;
        }
        if (!policy.isDnsAllowed(hostname)) {
            sendDnsReply(guestIp, guestPort, txId, queryFlags, DNS_RCODE_REFUSED, questionBytes, null);
            return;
        }
        if (qtype != DNS_TYPE_A && qtype != DNS_TYPE_AAAA && qtype != DNS_TYPE_ANY) {
            sendDnsReply(guestIp, guestPort, txId, queryFlags, DNS_RCODE_NOERROR, questionBytes, null);
            return;
        }

        final byte[] dstMacCopy = Arrays.copyOf(guestMac, 6);
        final long epoch = accessEpoch.get();
        try {
            dnsExecutor.execute(new Runnable() {

                @Override
                public void run() {
                    resolveDnsAsync(
                        epoch,
                        guestIp,
                        guestPort,
                        dstMacCopy,
                        txId,
                        queryFlags,
                        hostname,
                        qtype,
                        questionBytes);
                }
            });
        } catch (RejectedExecutionException e) {
            sendDnsReply(guestIp, guestPort, txId, queryFlags, DNS_RCODE_SERVFAIL, questionBytes, null);
        }
    }

    private boolean tryHandleLocalOcDns(int guestIp, int guestPort, int txId, int queryFlags, String hostname,
        int qtype, byte[] questionBytes) {
        if (hostname == null) {
            return false;
        }
        OcVmNetEndpoint lan = this.lanEndpoint;
        OcModemBridge bridge = this.modemBridge;
        if (lan == null && bridge == null) {
            return false;
        }
        String lower = hostname.trim()
            .toLowerCase(Locale.ROOT);
        while (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        boolean isOcDomain = lower.endsWith(".oc") && lower.length() > 3;
        boolean isModemLanAlias = "oc-modem.lan".equals(lower);
        if (!isOcDomain && !isModemLanAlias) {
            return false;
        }

        int resolvedIp = 0;
        if ("oc-modem.oc".equals(lower) || isModemLanAlias) {
            if (bridge != null) {
                resolvedIp = OC_MODEM_BRIDGE_IP;
            }
        } else if ("gateway.oc".equals(lower)) {
            resolvedIp = GATEWAY_IP;
        } else {
            String label = lower.substring(0, lower.length() - 3);
            if ("self".equals(label)) {
                resolvedIp = leasedGuestIp;
            } else if (lan != null) {
                String ownAddr = lan.getLocalAddress();
                if (ownAddr != null && label.length() >= 4
                    && ownAddr.toLowerCase(Locale.ROOT)
                        .startsWith(label)) {
                    resolvedIp = leasedGuestIp;
                } else {
                    resolvedIp = lan.resolvePeerIp(label);
                }
            }
        }

        if (resolvedIp == 0) {
            sendDnsReply(guestIp, guestPort, txId, queryFlags, DNS_RCODE_NXDOMAIN, questionBytes, null);
            return true;
        }
        if (qtype == DNS_TYPE_A || qtype == DNS_TYPE_ANY) {
            List<InetAddress> ans = Collections.singletonList(NetPacketUtil.intToInetAddress(resolvedIp));
            sendDnsReply(guestIp, guestPort, txId, queryFlags, DNS_RCODE_NOERROR, questionBytes, ans);
        } else {
            sendDnsReply(guestIp, guestPort, txId, queryFlags, DNS_RCODE_NOERROR, questionBytes, null);
        }
        return true;
    }

    private void resolveDnsAsync(long epoch, int guestIp, int guestPort, byte[] dstMac, int txId, int queryFlags,
        String hostname, int qtype, byte[] questionBytes) {
        if (closed || accessEpoch.get() != epoch || !policy.isNetworkingEnabled()) {
            return;
        }
        try {
            InetAddress[] resolved = dnsResolver.resolveAll(hostname);
            if (closed || accessEpoch.get() != epoch || !policy.isNetworkingEnabled()) {
                return;
            }
            if (resolved == null || resolved.length == 0) {
                sendDnsReplyToMac(
                    dstMac,
                    guestIp,
                    guestPort,
                    txId,
                    queryFlags,
                    DNS_RCODE_NXDOMAIN,
                    questionBytes,
                    null);
                return;
            }
            List<InetAddress> allowed = new ArrayList<InetAddress>(resolved.length);
            boolean sawAnyAllowed = false;
            boolean sawMatchingFamily = false;
            for (int i = 0; i < resolved.length; i++) {
                InetAddress addr = resolved[i];
                if (addr == null) {
                    continue;
                }
                boolean addrAllowed = policy.isResolvedHostAllowed(addr, hostname);
                if (addrAllowed) {
                    sawAnyAllowed = true;
                }
                boolean matchesType = (qtype == DNS_TYPE_A && addr instanceof Inet4Address)
                    || (qtype == DNS_TYPE_AAAA && addr instanceof Inet6Address)
                    || (qtype == DNS_TYPE_ANY && (addr instanceof Inet4Address || addr instanceof Inet6Address));
                if (!matchesType) {
                    continue;
                }
                sawMatchingFamily = true;
                if (addrAllowed) {
                    allowed.add(addr);
                    if (addr instanceof Inet4Address) {
                        int ipv4Int = NetPacketUtil.ipv4BytesToInt(addr.getAddress());
                        ipToHostname.put(Integer.valueOf(ipv4Int), hostname);
                    }
                }
            }
            if (!sawAnyAllowed || (sawMatchingFamily && allowed.isEmpty())) {
                // Return uniform NXDOMAIN (matching UnknownHostException) when all resolved IPs are
                // policy-blocked so internal LAN/host DNS records cannot be enumerated via REFUSED vs NXDOMAIN.
                sendDnsReplyToMac(
                    dstMac,
                    guestIp,
                    guestPort,
                    txId,
                    queryFlags,
                    DNS_RCODE_NXDOMAIN,
                    questionBytes,
                    null);
                return;
            }
            // If !sawMatchingFamily (e.g. AAAA query for IPv4-only allowed host), return NOERROR with 0 answers.
            sendDnsReplyToMac(dstMac, guestIp, guestPort, txId, queryFlags, DNS_RCODE_NOERROR, questionBytes, allowed);
        } catch (UnknownHostException e) {
            if (!closed && accessEpoch.get() == epoch && policy.isNetworkingEnabled()) {
                sendDnsReplyToMac(
                    dstMac,
                    guestIp,
                    guestPort,
                    txId,
                    queryFlags,
                    DNS_RCODE_NXDOMAIN,
                    questionBytes,
                    null);
            }
        } catch (Throwable t) {
            if (!closed && accessEpoch.get() == epoch && policy.isNetworkingEnabled()) {
                sendDnsReplyToMac(
                    dstMac,
                    guestIp,
                    guestPort,
                    txId,
                    queryFlags,
                    DNS_RCODE_SERVFAIL,
                    questionBytes,
                    null);
            }
        }
    }

    private void sendDnsReply(int guestIp, int guestPort, int txId, int queryFlags, int rcode, byte[] questionBytes,
        List<InetAddress> answers) {
        sendDnsReplyToMac(
            Arrays.copyOf(guestMac, 6),
            guestIp,
            guestPort,
            txId,
            queryFlags,
            rcode,
            questionBytes,
            answers);
    }

    private void sendDnsReplyToMac(byte[] dstMac, int guestIp, int guestPort, int txId, int queryFlags, int rcode,
        byte[] questionBytes, List<InetAddress> answers) {
        if (closed) {
            return;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(128);
        int flags = 0x8080 | (queryFlags & 0x0100) | (rcode & 0x0F); // QR=1, RA=1, preserve RD
        int qdCount = questionBytes.length > 0 ? 1 : 0;

        List<InetAddress> included = new ArrayList<InetAddress>();
        int projectedLen = 12 + questionBytes.length;
        if (answers != null) {
            for (int i = 0; i < answers.size(); i++) {
                InetAddress addr = answers.get(i);
                int rdLen = addr.getAddress().length;
                if (projectedLen + 12 + rdLen > DNS_MAX_UDP_BYTES) {
                    break;
                }
                included.add(addr);
                projectedLen += 12 + rdLen;
            }
        }

        byte[] hdr = new byte[12];
        NetPacketUtil.putU16(hdr, 0, txId);
        NetPacketUtil.putU16(hdr, 2, flags);
        NetPacketUtil.putU16(hdr, 4, qdCount);
        NetPacketUtil.putU16(hdr, 6, included.size());
        NetPacketUtil.putU16(hdr, 8, 0);
        NetPacketUtil.putU16(hdr, 10, 0);
        out.write(hdr, 0, hdr.length);
        if (questionBytes.length > 0) {
            out.write(questionBytes, 0, questionBytes.length);
        }

        for (int i = 0; i < included.size(); i++) {
            InetAddress addr = included.get(i);
            byte[] rawIp = addr.getAddress();
            int rrType = (rawIp.length == 16) ? DNS_TYPE_AAAA : DNS_TYPE_A;
            // Pointer to QNAME at offset 12 (0xC00C)
            out.write(0xC0);
            out.write(0x0C);
            out.write((rrType >>> 8) & 0xFF);
            out.write(rrType & 0xFF);
            out.write(0);
            out.write(DNS_CLASS_IN);
            writeBe32(out, DNS_TTL_SECONDS);
            out.write((rawIp.length >>> 8) & 0xFF);
            out.write(rawIp.length & 0xFF);
            out.write(rawIp, 0, rawIp.length);
        }

        byte[] dnsPayload = out.toByteArray();
        enqueueRxFrame(
            NetPacketUtil.buildUdpFrame(
                dstMac,
                GATEWAY_MAC,
                GATEWAY_IP,
                DNS_PORT,
                guestIp,
                guestPort,
                nextIpId(),
                dnsPayload,
                0,
                dnsPayload.length));
    }

    // -------------------------------------------------------------------------
    // Outbound UDP NAT Proxy (DatagramChannel, capped at 32 sockets)
    // -------------------------------------------------------------------------

    private void handleOutboundUdp(int guestIp, int guestPort, int remoteIp, int remotePort, byte[] frame, int dataOff,
        int dataLen) {
        if (selector == null || remotePort <= 0 || remotePort > 65535) {
            return;
        }
        if (!policy.isNetworkingEnabled()) {
            teardownExternalConnections(true);
            return;
        }
        InetAddress remoteAddr = NetPacketUtil.intToInetAddress(remoteIp);
        String knownHost = ipToHostname.get(Integer.valueOf(remoteIp));
        if (!policy.isUdpAllowed(remoteAddr, remotePort, knownHost)) {
            return;
        }

        UdpKey key = new UdpKey(guestIp, guestPort);
        UdpBinding binding = udpBindings.get(key);
        if (binding == null) {
            if (udpBindings.size() >= MAX_UDP_SOCKETS) {
                evictOldestUdpBinding();
            }
            if (udpBindings.size() >= MAX_UDP_SOCKETS) {
                return;
            }
            DatagramChannel ch = null;
            try {
                ch = openIpv4DatagramChannel();
                ch.configureBlocking(false);
                ch.bind(null);
                binding = new UdpBinding(key, ch);
                binding.selectionKey = ch.register(selector, SelectionKey.OP_READ, binding);
                udpBindings.put(key, binding);
            } catch (IOException e) {
                closeQuietly(ch);
                return;
            }
        }

        long now = System.currentTimeMillis();
        binding.lastActivityMs = now;
        binding.recordContactedPeer(remoteIp, remotePort, now);
        try {
            binding.channel
                .send(ByteBuffer.wrap(frame, dataOff, dataLen), new InetSocketAddress(remoteAddr, remotePort));
        } catch (ClosedChannelException e) {
            closeUdpBinding(binding);
        } catch (IOException ignored) {
            // Drop datagram on transient send failure; UDP is best-effort.
            if (!binding.channel.isOpen()) {
                closeUdpBinding(binding);
            }
        }
    }

    private static DatagramChannel openIpv4DatagramChannel() throws IOException {
        try {
            return DatagramChannel.open(StandardProtocolFamily.INET);
        } catch (UnsupportedOperationException e) {
            return DatagramChannel.open();
        }
    }

    private static int extractIpv4Int(InetAddress addr) {
        if (addr instanceof Inet4Address) {
            return NetPacketUtil.ipv4BytesToInt(addr.getAddress());
        }
        if (addr instanceof Inet6Address) {
            byte[] b = addr.getAddress();
            if (b.length == 16) {
                boolean mapped = true;
                for (int i = 0; i < 10; i++) {
                    if (b[i] != 0) {
                        mapped = false;
                        break;
                    }
                }
                if (mapped && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
                    return ((b[12] & 0xFF) << 24) | ((b[13] & 0xFF) << 16) | ((b[14] & 0xFF) << 8) | (b[15] & 0xFF);
                }
            }
        }
        return 0;
    }

    private void handleUdpReadable(UdpBinding binding) {
        if (!policy.isNetworkingEnabled()) {
            teardownExternalConnections(true);
            return;
        }
        for (int i = 0; i < 8; i++) {
            if (rxQueueSize.get() >= RX_BACKPRESSURE_LIMIT) {
                return;
            }
            udpReadBuf.clear();
            SocketAddress sender;
            try {
                sender = binding.channel.receive(udpReadBuf);
            } catch (IOException e) {
                closeUdpBinding(binding);
                return;
            }
            if (sender == null) {
                return;
            }
            if (!(sender instanceof InetSocketAddress)) {
                continue;
            }
            InetSocketAddress isa = (InetSocketAddress) sender;
            int remoteIp = extractIpv4Int(isa.getAddress());
            int remotePort = isa.getPort();
            if (remoteIp == 0 || remotePort <= 0 || remotePort > 65535) {
                continue;
            }
            long now = System.currentTimeMillis();
            if (!binding.isContactedPeer(remoteIp, remotePort, now)) {
                continue;
            }
            InetAddress remoteAddr = NetPacketUtil.intToInetAddress(remoteIp);
            String knownHost = ipToHostname.get(Integer.valueOf(remoteIp));
            if (!policy.isUdpAllowed(remoteAddr, remotePort, knownHost)) {
                if (!policy.isNetworkingEnabled()) {
                    teardownExternalConnections(true);
                    return;
                }
                continue;
            }

            udpReadBuf.flip();
            int len = udpReadBuf.remaining();
            if (len > MAX_IPV4_UDP_PAYLOAD) {
                // Drop oversized datagrams (> 65507B) cleanly instead of truncating with a bogus checksum.
                continue;
            }
            binding.lastActivityMs = now;
            byte[] payload = new byte[len];
            udpReadBuf.get(payload, 0, len);
            deliverIncomingUdpPayload(
                remoteIp,
                remotePort,
                binding.key.guestIp,
                binding.key.guestPort,
                payload,
                0,
                len);
        }
    }

    /**
     * Encapsulates an accepted incoming UDP datagram into either a single IPv4 frame ({@code <= 1472B})
     * or RFC 791 IPv4 fragments ({@code 1473..65507B}), dropping datagrams exceeding {@code 65507B}
     * cleanly instead of truncating with a corrupt UDP checksum. Package-private for unit tests.
     */
    boolean deliverIncomingUdpPayload(int remoteIp, int remotePort, int guestIp, int guestPort, byte[] payload, int off,
        int len) {
        if (payload == null || off < 0 || len < 0 || off + len > payload.length || len > MAX_IPV4_UDP_PAYLOAD) {
            return false;
        }
        if (len <= MAX_UDP_PAYLOAD) {
            enqueueRxFrame(
                NetPacketUtil.buildUdpFrame(
                    guestMac,
                    GATEWAY_MAC,
                    remoteIp,
                    remotePort,
                    guestIp,
                    guestPort,
                    nextIpId(),
                    payload,
                    off,
                    len));
            return true;
        }
        List<byte[]> frags = NetPacketUtil.buildUdpFrames(
            guestMac,
            GATEWAY_MAC,
            remoteIp,
            remotePort,
            guestIp,
            guestPort,
            nextIpId(),
            payload,
            off,
            len);
        if (rxQueueSize.get() + frags.size() > MAX_RX_QUEUE_FRAMES) {
            return false;
        }
        for (int f = 0; f < frags.size(); f++) {
            enqueueRxFrame(frags.get(f));
        }
        return true;
    }

    private void evictOldestUdpBinding() {
        UdpBinding oldest = null;
        for (UdpBinding b : udpBindings.values()) {
            if (oldest == null || b.lastActivityMs < oldest.lastActivityMs) {
                oldest = b;
            }
        }
        if (oldest != null) {
            closeUdpBinding(oldest);
        }
    }

    private void closeUdpBinding(UdpBinding binding) {
        if (binding == null) {
            return;
        }
        udpBindings.remove(binding.key);
        if (binding.selectionKey != null) {
            binding.selectionKey.cancel();
            binding.selectionKey = null;
        }
        closeQuietly(binding.channel);
    }

    // -------------------------------------------------------------------------
    // Stateful Non-blocking TCP NAT Proxy (SocketChannel, capped at 64 sockets)
    // -------------------------------------------------------------------------

    private void handleTcp(int guestIp, int remoteIp, byte[] frame, int l4Off, int l4Len) {
        if (l4Len < NetPacketUtil.TCP_MIN_HEADER_LEN) {
            return;
        }
        int guestPort = NetPacketUtil.getU16(frame, l4Off);
        int remotePort = NetPacketUtil.getU16(frame, l4Off + 2);
        int guestSeq = NetPacketUtil.getU32(frame, l4Off + 4);
        int guestAck = NetPacketUtil.getU32(frame, l4Off + 8);
        int dataOffsetBytes = ((frame[l4Off + 12] & 0xF0) >>> 4) * 4;
        if (dataOffsetBytes < NetPacketUtil.TCP_MIN_HEADER_LEN || dataOffsetBytes > l4Len) {
            return;
        }
        int flags = frame[l4Off + 13] & 0x3F;
        int window = NetPacketUtil.getU16(frame, l4Off + 14);
        int payloadOff = l4Off + dataOffsetBytes;
        int payloadLen = l4Len - dataOffsetBytes;

        boolean syn = (flags & NetPacketUtil.TCP_SYN) != 0;
        boolean ack = (flags & NetPacketUtil.TCP_ACK) != 0;
        boolean fin = (flags & NetPacketUtil.TCP_FIN) != 0;
        boolean rst = (flags & NetPacketUtil.TCP_RST) != 0;

        TcpKey key = new TcpKey(guestIp, guestPort, remoteIp, remotePort);
        TcpConn conn = tcpConns.get(key);

        if (rst) {
            if (conn != null) {
                closeTcpConn(conn);
            }
            return;
        }

        if (!policy.isNetworkingEnabled()) {
            teardownExternalConnections(true);
            if (conn == null) {
                if (ack) {
                    sendTcpReset(guestIp, guestPort, remoteIp, remotePort, guestAck, 0, NetPacketUtil.TCP_RST);
                } else {
                    int nextSeq = guestSeq + payloadLen + (syn || fin ? 1 : 0);
                    sendTcpReset(
                        guestIp,
                        guestPort,
                        remoteIp,
                        remotePort,
                        0,
                        nextSeq,
                        NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
                }
            }
            return;
        }

        if (syn && !ack) {
            if (conn != null) {
                if (conn.state == TcpState.SYN_SENT) {
                    return; // Duplicate SYN while connecting
                }
                if (conn.state == TcpState.SYN_RECEIVED) {
                    sendTcpSegment(
                        conn,
                        conn.hostSeq - 1,
                        conn.guestNextSeq,
                        NetPacketUtil.TCP_SYN | NetPacketUtil.TCP_ACK,
                        TCP_MSS_OPTION,
                        null,
                        0,
                        0);
                    return;
                }
                closeTcpConn(conn);
            }
            openTcpConn(
                key,
                guestSeq,
                window,
                parseTcpMss(
                    frame,
                    l4Off + NetPacketUtil.TCP_MIN_HEADER_LEN,
                    dataOffsetBytes - NetPacketUtil.TCP_MIN_HEADER_LEN));
            return;
        }

        if (conn == null) {
            // Unexpected segment for unknown connection -> RST
            if (ack) {
                sendTcpReset(guestIp, guestPort, remoteIp, remotePort, guestAck, 0, NetPacketUtil.TCP_RST);
            } else {
                int nextSeq = guestSeq + payloadLen + (fin ? 1 : 0);
                sendTcpReset(
                    guestIp,
                    guestPort,
                    remoteIp,
                    remotePort,
                    0,
                    nextSeq,
                    NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
            }
            return;
        }

        conn.lastActivityMs = System.currentTimeMillis();

        if (ack) {
            conn.guestWindow = window;
            if ((guestAck - conn.hostAcked) > 0 && (guestAck - conn.hostSeq) <= 0) {
                conn.hostAcked = guestAck;
            }
            if (conn.state == TcpState.SYN_RECEIVED && guestAck == conn.hostSeq) {
                conn.state = TcpState.ESTABLISHED;
                updateTcpInterestOps(conn);
            } else if (conn.state == TcpState.LAST_ACK && isReadyToClose(conn)) {
                closeTcpConn(conn);
                return;
            }
        }

        if (conn.state == TcpState.LAST_ACK) {
            // During simultaneous close or while flushing buffered TX bytes before close,
            // acknowledge any retransmitted FIN without emitting a spurious RST.
            if (fin && ((guestSeq + payloadLen) - conn.guestNextSeq) < 0) {
                sendTcpSegment(conn, conn.hostSeq, conn.guestNextSeq, NetPacketUtil.TCP_ACK, null, null, 0, 0);
            }
            updateTcpInterestOps(conn);
            return;
        }

        if (conn.state != TcpState.ESTABLISHED && conn.state != TcpState.CLOSE_WAIT
            && conn.state != TcpState.FIN_WAIT) {
            return;
        }

        boolean sendAckNow = false;

        if (payloadLen > 0) {
            // Widen modular 32-bit sequence delta to signed 64-bit so rel == Integer.MIN_VALUE
            // never overflows on negation (-Integer.MIN_VALUE == Integer.MIN_VALUE in 32-bit int).
            long rel = (long) (guestSeq - conn.guestNextSeq);
            if (rel > 0L) {
                // Out-of-order future segment -> request retransmit via dup ACK
                sendTcpSegment(conn, conn.hostSeq, conn.guestNextSeq, NetPacketUtil.TCP_ACK, null, null, 0, 0);
                return;
            }
            long skip = -rel;
            if (skip < (long) payloadLen) {
                int skipInt = (int) skip;
                int acceptOff = payloadOff + skipInt;
                int acceptLen = payloadLen - skipInt;
                if (acceptLen <= MAX_TCP_TX_BUFFER_BYTES - conn.txQueuedBytes) {
                    byte[] copy = Arrays.copyOfRange(frame, acceptOff, acceptOff + acceptLen);
                    conn.txToRemote.addLast(ByteBuffer.wrap(copy));
                    conn.txQueuedBytes += acceptLen;
                    conn.guestNextSeq += acceptLen;
                    sendAckNow = true;
                    drainTcpWrites(conn);
                    if (conn.state == TcpState.CLOSED) {
                        return;
                    }
                } else {
                    // Receive buffer temporarily saturated; advertise zero window
                    sendAckNow = true;
                }
            } else {
                // Pure duplicate segment (including 1-byte keepalive probe) -> ACK current expected seq
                sendAckNow = true;
            }
        } else if (ack && !fin && (guestSeq - conn.guestNextSeq) < 0) {
            // RFC 1122 Section 4.2.3.6: 0-byte TCP keepalive probe (guestSeq == guestNextSeq - 1)
            // -> reply with current (hostSeq, guestNextSeq) ACK so idle SO_KEEPALIVE sockets stay alive.
            sendAckNow = true;
        }

        if (fin && !conn.guestFinReceived && ((guestSeq + payloadLen) == conn.guestNextSeq)) {
            conn.guestNextSeq += 1;
            conn.guestFinReceived = true;
            sendAckNow = true;
            if (conn.txToRemote.isEmpty() && !conn.outputShutdown) {
                try {
                    conn.channel.shutdownOutput();
                    conn.outputShutdown = true;
                } catch (IOException ignored) {
                    // Remote already closed
                }
            }
            if (conn.state == TcpState.ESTABLISHED) {
                conn.state = TcpState.FIN_WAIT;
            } else if (conn.state == TcpState.CLOSE_WAIT) {
                conn.state = TcpState.LAST_ACK;
                sendTcpSegment(conn, conn.hostSeq, conn.guestNextSeq, NetPacketUtil.TCP_ACK, null, null, 0, 0);
                if (isReadyToClose(conn)) {
                    closeTcpConn(conn);
                } else {
                    updateTcpInterestOps(conn);
                }
                return;
            }
        }

        if (sendAckNow) {
            sendTcpSegment(conn, conn.hostSeq, conn.guestNextSeq, NetPacketUtil.TCP_ACK, null, null, 0, 0);
        }

        updateTcpInterestOps(conn);
    }

    private void openTcpConn(TcpKey key, int guestInitialSeq, int guestWindow, int guestMss) {
        if (selector == null || key.remoteIp == GATEWAY_IP
            || key.remoteIp == 0
            || key.remotePort <= 0
            || key.remotePort > 65535) {
            sendTcpReset(
                key.guestIp,
                key.guestPort,
                key.remoteIp,
                key.remotePort,
                0,
                guestInitialSeq + 1,
                NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
            return;
        }
        InetAddress remoteAddr = NetPacketUtil.intToInetAddress(key.remoteIp);
        String knownHost = ipToHostname.get(Integer.valueOf(key.remoteIp));
        if (!policy.isTcpAllowed(remoteAddr, key.remotePort, knownHost)) {
            sendTcpReset(
                key.guestIp,
                key.guestPort,
                key.remoteIp,
                key.remotePort,
                0,
                guestInitialSeq + 1,
                NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
            return;
        }

        if (tcpConns.size() >= MAX_TCP_SOCKETS) {
            sweepIdleConnections(System.currentTimeMillis());
        }
        if (tcpConns.size() >= MAX_TCP_SOCKETS) {
            sendTcpReset(
                key.guestIp,
                key.guestPort,
                key.remoteIp,
                key.remotePort,
                0,
                guestInitialSeq + 1,
                NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
            return;
        }

        SocketChannel ch = null;
        try {
            ch = SocketChannel.open();
            ch.configureBlocking(false);
            ch.socket()
                .setTcpNoDelay(true);
            boolean connected = ch.connect(new InetSocketAddress(remoteAddr, key.remotePort));
            TcpConn conn = new TcpConn(key, ch, nextInitialSeq(), guestInitialSeq + 1, guestWindow, guestMss);
            if (connected) {
                conn.state = TcpState.SYN_RECEIVED;
                conn.selectionKey = ch.register(selector, 0, conn);
                tcpConns.put(key, conn);
                sendTcpSegment(
                    conn,
                    conn.hostSeq,
                    conn.guestNextSeq,
                    NetPacketUtil.TCP_SYN | NetPacketUtil.TCP_ACK,
                    TCP_MSS_OPTION,
                    null,
                    0,
                    0);
                conn.hostSeq += 1;
            } else {
                conn.state = TcpState.SYN_SENT;
                conn.selectionKey = ch.register(selector, SelectionKey.OP_CONNECT, conn);
                tcpConns.put(key, conn);
            }
        } catch (IOException e) {
            closeQuietly(ch);
            sendTcpReset(
                key.guestIp,
                key.guestPort,
                key.remoteIp,
                key.remotePort,
                0,
                guestInitialSeq + 1,
                NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
        }
    }

    private void handleTcpConnectable(TcpConn conn) {
        try {
            if (conn.channel.finishConnect()) {
                conn.state = TcpState.SYN_RECEIVED;
                conn.lastActivityMs = System.currentTimeMillis();
                if (conn.selectionKey != null && conn.selectionKey.isValid()) {
                    conn.selectionKey.interestOps(0);
                }
                sendTcpSegment(
                    conn,
                    conn.hostSeq,
                    conn.guestNextSeq,
                    NetPacketUtil.TCP_SYN | NetPacketUtil.TCP_ACK,
                    TCP_MSS_OPTION,
                    null,
                    0,
                    0);
                conn.hostSeq += 1;
            }
        } catch (IOException e) {
            sendTcpReset(
                conn.key.guestIp,
                conn.key.guestPort,
                conn.key.remoteIp,
                conn.key.remotePort,
                0,
                conn.guestNextSeq,
                NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
            closeTcpConn(conn);
        }
    }

    private void handleTcpReadable(TcpConn conn) {
        if (conn.state != TcpState.ESTABLISHED && conn.state != TcpState.FIN_WAIT) {
            return;
        }
        int availWin = effectiveGuestWindow(conn);
        if (availWin <= 0 || rxQueueSize.get() >= RX_BACKPRESSURE_LIMIT) {
            return;
        }
        int maxRead = Math.min(availWin, tcpReadBuf.capacity());
        tcpReadBuf.clear();
        tcpReadBuf.limit(maxRead);
        int n;
        try {
            n = conn.channel.read(tcpReadBuf);
        } catch (IOException e) {
            sendTcpReset(
                conn.key.guestIp,
                conn.key.guestPort,
                conn.key.remoteIp,
                conn.key.remotePort,
                conn.hostSeq,
                conn.guestNextSeq,
                NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
            closeTcpConn(conn);
            return;
        }
        if (n == 0) {
            return;
        }
        conn.lastActivityMs = System.currentTimeMillis();
        if (n < 0) {
            // Remote EOF -> send FIN|ACK to guest
            sendTcpSegment(
                conn,
                conn.hostSeq,
                conn.guestNextSeq,
                NetPacketUtil.TCP_FIN | NetPacketUtil.TCP_ACK,
                null,
                null,
                0,
                0);
            conn.hostSeq += 1;
            conn.hostFinSent = true;
            if (conn.state == TcpState.ESTABLISHED) {
                conn.state = TcpState.CLOSE_WAIT;
            } else if (conn.state == TcpState.FIN_WAIT) {
                conn.state = TcpState.LAST_ACK;
            }
            updateTcpInterestOps(conn);
            return;
        }

        tcpReadBuf.flip();
        byte[] data = new byte[n];
        tcpReadBuf.get(data, 0, n);
        int off = 0;
        while (off < n) {
            int segLen = Math.min(conn.guestMss, n - off);
            boolean last = (off + segLen == n);
            int flags = last ? (NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH) : NetPacketUtil.TCP_ACK;
            sendTcpSegment(conn, conn.hostSeq, conn.guestNextSeq, flags, null, data, off, segLen);
            conn.hostSeq += segLen;
            off += segLen;
        }
        updateTcpInterestOps(conn);
    }

    private void drainTcpWrites(TcpConn conn) {
        while (!conn.txToRemote.isEmpty()) {
            ByteBuffer head = conn.txToRemote.peekFirst();
            try {
                int written = conn.channel.write(head);
                if (written > 0) {
                    conn.txQueuedBytes -= written;
                    conn.lastActivityMs = System.currentTimeMillis();
                }
                if (head.hasRemaining()) {
                    break;
                }
                conn.txToRemote.removeFirst();
            } catch (IOException e) {
                sendTcpReset(
                    conn.key.guestIp,
                    conn.key.guestPort,
                    conn.key.remoteIp,
                    conn.key.remotePort,
                    conn.hostSeq,
                    conn.guestNextSeq,
                    NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
                closeTcpConn(conn);
                return;
            }
        }
        if (conn.txToRemote.isEmpty() && conn.guestFinReceived && !conn.outputShutdown) {
            try {
                conn.channel.shutdownOutput();
                conn.outputShutdown = true;
            } catch (IOException ignored) {
                // Remote already closed
            }
        }
        if (conn.state == TcpState.LAST_ACK && isReadyToClose(conn)) {
            closeTcpConn(conn);
            return;
        }
        updateTcpInterestOps(conn);
    }

    private boolean isHostFinAcked(TcpConn conn) {
        return conn.hostFinSent && (conn.hostAcked - conn.hostSeq) >= 0;
    }

    private boolean isReadyToClose(TcpConn conn) {
        return conn.guestFinReceived && conn.txToRemote.isEmpty() && isHostFinAcked(conn);
    }

    private int effectiveGuestWindow(TcpConn conn) {
        int inFlight = conn.hostSeq - conn.hostAcked;
        if (inFlight < 0) {
            inFlight = 0;
        }
        int avail = conn.guestWindow - inFlight;
        return avail > 0 ? avail : 0;
    }

    private int advertisedHostWindow(TcpConn conn) {
        int free = MAX_TCP_TX_BUFFER_BYTES - conn.txQueuedBytes;
        if (free <= 0) {
            return 0;
        }
        return Math.min(free, TCP_HOST_WINDOW);
    }

    private void updateTcpInterestOps(TcpConn conn) {
        if (conn.selectionKey == null || !conn.selectionKey.isValid()) {
            return;
        }
        int ops = 0;
        if (conn.state == TcpState.SYN_SENT) {
            ops = SelectionKey.OP_CONNECT;
        } else {
            if ((conn.state == TcpState.ESTABLISHED || conn.state == TcpState.FIN_WAIT)
                && rxQueueSize.get() < RX_BACKPRESSURE_LIMIT
                && effectiveGuestWindow(conn) > 0) {
                ops |= SelectionKey.OP_READ;
            }
            if (!conn.txToRemote.isEmpty() && (conn.state == TcpState.ESTABLISHED || conn.state == TcpState.CLOSE_WAIT
                || conn.state == TcpState.FIN_WAIT
                || conn.state == TcpState.LAST_ACK)) {
                ops |= SelectionKey.OP_WRITE;
            }
        }
        if (conn.selectionKey.interestOps() != ops) {
            conn.selectionKey.interestOps(ops);
        }
    }

    private void sendTcpSegment(TcpConn conn, int seq, int ack, int flags, byte[] options, byte[] payload,
        int payloadOff, int payloadLen) {
        enqueueRxFrame(
            NetPacketUtil.buildTcpFrame(
                guestMac,
                GATEWAY_MAC,
                conn.key.remoteIp,
                conn.key.remotePort,
                conn.key.guestIp,
                conn.key.guestPort,
                nextIpId(),
                seq,
                ack,
                flags,
                advertisedHostWindow(conn),
                options,
                payload,
                payloadOff,
                payloadLen));
    }

    private void sendTcpReset(int guestIp, int guestPort, int remoteIp, int remotePort, int seq, int ack, int flags) {
        enqueueRxFrame(
            NetPacketUtil.buildTcpFrame(
                guestMac,
                GATEWAY_MAC,
                remoteIp,
                remotePort,
                guestIp,
                guestPort,
                nextIpId(),
                seq,
                ack,
                flags,
                0,
                null,
                null,
                0,
                0));
    }

    private static int parseTcpMss(byte[] buf, int optOff, int optLen) {
        int pos = optOff;
        int end = optOff + optLen;
        while (pos < end) {
            int kind = buf[pos] & 0xFF;
            if (kind == 0) {
                break; // End of Option List
            }
            if (kind == 1) {
                pos++; // NOP
                continue;
            }
            if (pos + 1 >= end) {
                break;
            }
            int len = buf[pos + 1] & 0xFF;
            if (len < 2 || pos + len > end) {
                break;
            }
            if (kind == 2 && len == 4) {
                int mss = NetPacketUtil.getU16(buf, pos + 2);
                if (mss >= 536 && mss <= TCP_MSS) {
                    return mss;
                }
                if (mss > TCP_MSS) {
                    return TCP_MSS;
                }
                return 536;
            }
            pos += len;
        }
        return TCP_MSS;
    }

    private void closeTcpConn(TcpConn conn) {
        if (conn == null) {
            return;
        }
        conn.state = TcpState.CLOSED;
        tcpConns.remove(conn.key);
        if (conn.selectionKey != null) {
            conn.selectionKey.cancel();
            conn.selectionKey = null;
        }
        conn.txToRemote.clear();
        conn.txQueuedBytes = 0;
        closeQuietly(conn.channel);
    }

    @Override
    public void revokeExternalAccess() {
        externalAccessActive = false;
        teardownExternalConnections(true);
    }

    @Override
    public void enableExternalAccess() {
        externalAccessActive = true;
    }

    private void teardownExternalConnections(boolean sendTcpResets) {
        accessEpoch.incrementAndGet();
        if (!tcpConns.isEmpty()) {
            List<TcpConn> conns = new ArrayList<TcpConn>(tcpConns.values());
            for (int i = 0; i < conns.size(); i++) {
                TcpConn conn = conns.get(i);
                if (sendTcpResets && !closed) {
                    sendTcpReset(
                        conn.key.guestIp,
                        conn.key.guestPort,
                        conn.key.remoteIp,
                        conn.key.remotePort,
                        conn.hostSeq,
                        conn.guestNextSeq,
                        NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
                }
                closeTcpConn(conn);
            }
        }
        if (!udpBindings.isEmpty()) {
            List<UdpBinding> bindings = new ArrayList<UdpBinding>(udpBindings.values());
            for (int i = 0; i < bindings.size(); i++) {
                closeUdpBinding(bindings.get(i));
            }
        }
        ipToHostname.clear();
    }

    // -------------------------------------------------------------------------
    // Non-blocking Poll, Cleanup, Reset, Close
    // -------------------------------------------------------------------------

    @Override
    public void poll() {
        if (closed || selector == null || !selector.isOpen()) {
            return;
        }
        if (!policy.isNetworkingEnabled()) {
            if (externalAccessActive || !tcpConns.isEmpty() || !udpBindings.isEmpty()) {
                externalAccessActive = false;
                teardownExternalConnections(true);
            }
            return;
        }
        externalAccessActive = true;
        if (tcpConns.isEmpty() && udpBindings.isEmpty()) {
            return;
        }
        // Refresh interestOps for TCP connections (e.g. after RX queue drains)
        if (!tcpConns.isEmpty()) {
            for (TcpConn conn : tcpConns.values()) {
                updateTcpInterestOps(conn);
            }
        }
        try {
            int ready = selector.selectNow();
            if (ready > 0) {
                Set<SelectionKey> selected = selector.selectedKeys();
                Iterator<SelectionKey> it = selected.iterator();
                while (it.hasNext()) {
                    SelectionKey key = it.next();
                    it.remove();
                    if (!key.isValid()) {
                        continue;
                    }
                    Object att = key.attachment();
                    if (att instanceof TcpConn) {
                        TcpConn conn = (TcpConn) att;
                        if (key.isValid() && key.isConnectable()) {
                            handleTcpConnectable(conn);
                        }
                        if (key.isValid() && key.isWritable()) {
                            drainTcpWrites(conn);
                        }
                        if (key.isValid() && key.isReadable()) {
                            handleTcpReadable(conn);
                        }
                    } else if (att instanceof UdpBinding) {
                        if (key.isValid() && key.isReadable()) {
                            handleUdpReadable((UdpBinding) att);
                        }
                    }
                }
            }
        } catch (IOException ignored) {
            // Selector closed or transient error
        }

        long now = System.currentTimeMillis();
        if (now - lastCleanupMs >= CLEANUP_INTERVAL_MS) {
            lastCleanupMs = now;
            sweepIdleConnections(now);
        }
    }

    private void sweepIdleConnections(long now) {
        if (!policy.isNetworkingEnabled()) {
            teardownExternalConnections(true);
            return;
        }
        if (!tcpConns.isEmpty()) {
            List<TcpConn> expiredTcp = null;
            List<TcpConn> revokedTcp = null;
            for (TcpConn conn : tcpConns.values()) {
                long limit = (conn.state == TcpState.ESTABLISHED) ? TCP_IDLE_TIMEOUT_MS : TCP_CLOSING_TIMEOUT_MS;
                if (now - conn.lastActivityMs >= limit) {
                    if (expiredTcp == null) {
                        expiredTcp = new ArrayList<TcpConn>();
                    }
                    expiredTcp.add(conn);
                    continue;
                }
                InetAddress remoteAddr = NetPacketUtil.intToInetAddress(conn.key.remoteIp);
                String knownHost = ipToHostname.get(Integer.valueOf(conn.key.remoteIp));
                if (!policy.isTcpAllowed(remoteAddr, conn.key.remotePort, knownHost)) {
                    if (revokedTcp == null) {
                        revokedTcp = new ArrayList<TcpConn>();
                    }
                    revokedTcp.add(conn);
                }
            }
            if (expiredTcp != null) {
                for (int i = 0; i < expiredTcp.size(); i++) {
                    closeTcpConn(expiredTcp.get(i));
                }
            }
            if (revokedTcp != null) {
                for (int i = 0; i < revokedTcp.size(); i++) {
                    TcpConn conn = revokedTcp.get(i);
                    sendTcpReset(
                        conn.key.guestIp,
                        conn.key.guestPort,
                        conn.key.remoteIp,
                        conn.key.remotePort,
                        conn.hostSeq,
                        conn.guestNextSeq,
                        NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
                    closeTcpConn(conn);
                }
            }
        }
        if (!udpBindings.isEmpty()) {
            List<UdpBinding> expiredUdp = null;
            for (UdpBinding b : udpBindings.values()) {
                b.pruneExpiredPeers(now);
                if (now - b.lastActivityMs >= UDP_IDLE_TIMEOUT_MS) {
                    if (expiredUdp == null) {
                        expiredUdp = new ArrayList<UdpBinding>();
                    }
                    expiredUdp.add(b);
                }
            }
            if (expiredUdp != null) {
                for (int i = 0; i < expiredUdp.size(); i++) {
                    closeUdpBinding(expiredUdp.get(i));
                }
            }
        }
    }

    @Override
    public void reset() {
        accessEpoch.incrementAndGet();
        List<TcpConn> conns = new ArrayList<TcpConn>(tcpConns.values());
        for (int i = 0; i < conns.size(); i++) {
            closeTcpConn(conns.get(i));
        }
        List<UdpBinding> bindings = new ArrayList<UdpBinding>(udpBindings.values());
        for (int i = 0; i < bindings.size(); i++) {
            closeUdpBinding(bindings.get(i));
        }
        rxQueue.clear();
        rxQueueSize.set(0);
        ipToHostname.clear();
        OcModemBridge bridge = this.modemBridge;
        if (bridge != null) {
            bridge.reset(false);
        }
    }

    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        reset();
        if (selector != null) {
            try {
                selector.close();
            } catch (IOException ignored) {
                // Ignore close failure
            }
        }
        dnsExecutor.shutdownNow();
        icmpExecutor.shutdownNow();
    }

    private static void closeQuietly(Closeable c) {
        if (c != null) {
            try {
                c.close();
            } catch (IOException ignored) {
                // Ignore
            }
        }
    }
}
