package com.ocriscv.net;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Virtual OpenComputers Modem Bridge exposed inside every RISC-V VM at {@code 10.0.2.3}
 * ({@code oc-modem.oc}, MAC {@code 52:54:00:12:35:03}) with zero custom guest driver required.
 *
 * <p>
 * Provides two complementary interfaces for VM &lt;-&gt; OC Lua ({@code component.modem})
 * communication over standard OpenComputers {@code "network.message"} {@code Packet}s:
 * <ol>
 * <li><b>NDJSON Typed Modem Stream ({@code TCP 10.0.2.3:9000})</b>: usable via {@code nc},
 * {@code python3}, {@code socat}, C, Go, or Rust. Emits a {@code hello} banner on connect; accepts
 * {@code open}, {@code close}, {@code send}, {@code broadcast}, {@code udp_bind}, and {@code peers}
 * commands; pushes real-time {@code modem_message} events.</li>
 * <li><b>Direct Raw UDP Mapping ({@code UDP 10.0.2.3:<ocPort>}, ports {@code 1..65535})</b>:
 * outbound UDP broadcasts raw {@code byte[]} (standard Lua {@code string}) on OC port
 * {@code <ocPort>} and auto-opens stateful reply listeners on {@code <srcPort>} and
 * {@code <ocPort>}; incoming OC {@code modem_message} packets deliver UDP datagrams back from
 * {@code 10.0.2.3:<ocPort>}.</li>
 * </ol>
 *
 * <p>
 * Strictly dedicated-server safe and thread-safe across the vCPU worker thread (TX) and Minecraft
 * server thread (OC RX).
 */
public final class OcModemBridge {

    public static final int BRIDGE_IP = NetPacketUtil.ipToInt(10, 0, 2, 3);
    public static final byte[] BRIDGE_MAC = new byte[] { 0x52, 0x54, 0x00, 0x12, 0x35, 0x03 };
    public static final int NDJSON_TCP_PORT = 9000;
    public static final int MAX_TCP_CLIENTS = 16;
    public static final int MAX_LINE_BYTES = 16384;
    public static final int MAX_UDP_ROUTES = 256;
    public static final long UDP_ROUTE_TTL_MS = 120_000L;
    public static final int MAX_OC_PACKET_SIZE = 8192;
    public static final int MAX_OC_PACKET_PARTS = 8;

    private static final int TCP_MSS = UserModeNetStack.TCP_MSS;
    private static final int TCP_WINDOW = 65535;
    private static final byte[] TCP_MSS_OPTION = new byte[] { 0x02, 0x04, (byte) ((TCP_MSS >>> 8) & 0xFF),
        (byte) (TCP_MSS & 0xFF) };

    /** Discovered peer VM snapshot returned by the {@code peers} command. */
    public static final class PeerInfo {

        public final String ocAddress;
        public final String shortId;
        public final int ipv4;
        public final byte[] mac;

        public PeerInfo(String ocAddress, int ipv4, byte[] mac) {
            this.ocAddress = ocAddress;
            this.shortId = shortUuid(ocAddress);
            this.ipv4 = ipv4;
            this.mac = (mac != null && mac.length == 6) ? Arrays.copyOf(mac, 6) : null;
        }
    }

    /** Outbound OC network sender implemented by {@link OcVmNetEndpoint}. */
    public interface PacketSender {

        String getLocalAddress();

        boolean isActive();

        boolean sendModemPacket(String destAddrOrNull, int port, Object[] data);

        List<PeerInfo> getDiscoveredPeers();
    }

    /** Inbound guest Ethernet frame sink implemented by {@link UserModeNetStack}. */
    public interface FrameEmitter {

        void emitBridgeRxFrame(byte[] ethFrame);

        int nextIpId();

        byte[] getGuestMac();

        int getGuestIp();
    }

    private static final class TcpSessionKey {

        final int guestIp;
        final int guestPort;

        TcpSessionKey(int guestIp, int guestPort) {
            this.guestIp = guestIp;
            this.guestPort = guestPort;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof TcpSessionKey)) {
                return false;
            }
            TcpSessionKey other = (TcpSessionKey) o;
            return guestIp == other.guestIp && guestPort == other.guestPort;
        }

        @Override
        public int hashCode() {
            return 31 * guestIp + guestPort;
        }
    }

    private enum SessionState {
        SYN_RECEIVED,
        ESTABLISHED,
        CLOSED
    }

    private static final class TcpSession {

        final TcpSessionKey key;
        SessionState state;
        int hostSeq;
        int guestNextSeq;
        int guestMss;
        final Set<Integer> openPorts = new HashSet<Integer>();
        final StringBuilder lineBuf = new StringBuilder(256);

        TcpSession(TcpSessionKey key, int initialHostSeq, int guestNextSeq, int guestMss) {
            this.key = key;
            this.state = SessionState.SYN_RECEIVED;
            this.hostSeq = initialHostSeq;
            this.guestNextSeq = guestNextSeq;
            this.guestMss = guestMss;
        }
    }

    private static final class UdpRoute {

        final int ocPort;
        final int guestIp;
        final int guestPort;
        final boolean sticky;
        long lastActivityMs;

        UdpRoute(int ocPort, int guestIp, int guestPort, boolean sticky, long nowMs) {
            this.ocPort = ocPort;
            this.guestIp = guestIp;
            this.guestPort = guestPort;
            this.sticky = sticky;
            this.lastActivityMs = nowMs;
        }
    }

    private final PacketSender sender;
    private final FrameEmitter emitter;
    private final Object lock = new Object();
    private final AtomicInteger seqSeed = new AtomicInteger(0x2345_6789);
    private final Map<TcpSessionKey, TcpSession> tcpSessions = new HashMap<TcpSessionKey, TcpSession>();
    private final Map<Long, UdpRoute> udpRoutes = new LinkedHashMap<Long, UdpRoute>(32, 0.75f, true);

    public OcModemBridge(PacketSender sender, FrameEmitter emitter) {
        if (sender == null || emitter == null) {
            throw new IllegalArgumentException("sender and emitter must not be null");
        }
        this.sender = sender;
        this.emitter = emitter;
    }

    /** Handles an Ethernet II frame addressed to {@link #BRIDGE_MAC} (or IP {@link #BRIDGE_IP}). */
    public void onGuestTxFrame(byte[] frame) {
        if (frame == null || frame.length < NetPacketUtil.ETH_HEADER_LEN) {
            return;
        }
        int etherType = NetPacketUtil.getU16(frame, 12);
        if (etherType == NetPacketUtil.ETH_TYPE_ARP) {
            handleArp(frame);
        } else if (etherType == NetPacketUtil.ETH_TYPE_IPV4) {
            handleIpv4(frame);
        }
    }

    /** Handles an ARP request targeting {@link #BRIDGE_IP} (returns {@code true} if handled). */
    public boolean handleArp(byte[] frame) {
        if (frame.length < NetPacketUtil.ETH_HEADER_LEN + 28) {
            return false;
        }
        int off = NetPacketUtil.ETH_HEADER_LEN;
        int htype = NetPacketUtil.getU16(frame, off);
        int ptype = NetPacketUtil.getU16(frame, off + 2);
        int hlen = frame[off + 4] & 0xFF;
        int plen = frame[off + 5] & 0xFF;
        int oper = NetPacketUtil.getU16(frame, off + 6);
        if (htype != 1 || ptype != NetPacketUtil.ETH_TYPE_IPV4 || hlen != 6 || plen != 4 || oper != 1) {
            return false;
        }
        int targetIp = NetPacketUtil.getU32(frame, off + 24);
        if (targetIp != BRIDGE_IP) {
            return false;
        }
        byte[] senderMac = Arrays.copyOfRange(frame, off + 8, off + 14);
        int senderIp = NetPacketUtil.getU32(frame, off + 14);
        byte[] arpReply = new byte[28];
        NetPacketUtil.putU16(arpReply, 0, 1);
        NetPacketUtil.putU16(arpReply, 2, NetPacketUtil.ETH_TYPE_IPV4);
        arpReply[4] = 6;
        arpReply[5] = 4;
        NetPacketUtil.putU16(arpReply, 6, 2);
        System.arraycopy(BRIDGE_MAC, 0, arpReply, 8, 6);
        NetPacketUtil.putU32(arpReply, 14, BRIDGE_IP);
        System.arraycopy(senderMac, 0, arpReply, 18, 6);
        NetPacketUtil.putU32(arpReply, 24, senderIp);
        emitter.emitBridgeRxFrame(
            NetPacketUtil
                .buildEthernetFrame(senderMac, BRIDGE_MAC, NetPacketUtil.ETH_TYPE_ARP, arpReply, 0, arpReply.length));
        return true;
    }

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
        if ((fragField & 0x3FFF) != 0) {
            return;
        }
        int proto = frame[ipOff + 9] & 0xFF;
        int srcIp = NetPacketUtil.getU32(frame, ipOff + 12);
        int dstIp = NetPacketUtil.getU32(frame, ipOff + 16);
        if (dstIp != BRIDGE_IP) {
            return;
        }
        int l4Off = ipOff + ihl;
        int l4Len = totalLen - ihl;
        if (proto == NetPacketUtil.IP_PROTO_ICMP) {
            handleIcmp(srcIp, frame, l4Off, l4Len);
        } else if (proto == NetPacketUtil.IP_PROTO_TCP) {
            handleTcp(srcIp, frame, l4Off, l4Len);
        } else if (proto == NetPacketUtil.IP_PROTO_UDP) {
            handleUdp(srcIp, frame, l4Off, l4Len);
        }
    }

    private void handleIcmp(int srcIp, byte[] frame, int l4Off, int l4Len) {
        if (l4Len < NetPacketUtil.ICMP_HEADER_LEN) {
            return;
        }
        int type = frame[l4Off] & 0xFF;
        int code = frame[l4Off + 1] & 0xFF;
        if (type != NetPacketUtil.ICMP_TYPE_ECHO_REQUEST || code != 0) {
            return;
        }
        emitter.emitBridgeRxFrame(
            NetPacketUtil.buildIcmpEchoReplyFrame(
                emitter.getGuestMac(),
                BRIDGE_MAC,
                BRIDGE_IP,
                srcIp,
                emitter.nextIpId(),
                frame,
                l4Off,
                l4Len));
    }

    // -------------------------------------------------------------------------
    // TCP 10.0.2.3:9000 NDJSON Typed Modem Stream
    // -------------------------------------------------------------------------

    private void handleTcp(int guestIp, byte[] frame, int l4Off, int l4Len) {
        if (l4Len < NetPacketUtil.TCP_MIN_HEADER_LEN) {
            return;
        }
        int guestPort = NetPacketUtil.getU16(frame, l4Off);
        int dstPort = NetPacketUtil.getU16(frame, l4Off + 2);
        int guestSeq = NetPacketUtil.getU32(frame, l4Off + 4);
        int guestAck = NetPacketUtil.getU32(frame, l4Off + 8);
        int dataOff = ((frame[l4Off + 12] & 0xF0) >>> 4) * 4;
        if (dataOff < NetPacketUtil.TCP_MIN_HEADER_LEN || dataOff > l4Len) {
            return;
        }
        int flags = frame[l4Off + 13] & 0x3F;
        int payloadOff = l4Off + dataOff;
        int payloadLen = l4Len - dataOff;

        boolean syn = (flags & NetPacketUtil.TCP_SYN) != 0;
        boolean ack = (flags & NetPacketUtil.TCP_ACK) != 0;
        boolean fin = (flags & NetPacketUtil.TCP_FIN) != 0;
        boolean rst = (flags & NetPacketUtil.TCP_RST) != 0;

        if (dstPort != NDJSON_TCP_PORT || !sender.isActive()) {
            if (!rst) {
                if (ack) {
                    sendTcpReset(guestIp, guestPort, dstPort, guestAck, 0, NetPacketUtil.TCP_RST);
                } else {
                    int nextSeq = guestSeq + payloadLen + ((syn || fin) ? 1 : 0);
                    sendTcpReset(
                        guestIp,
                        guestPort,
                        dstPort,
                        0,
                        nextSeq,
                        NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
                }
            }
            return;
        }

        List<String> linesToDispatch = null;
        TcpSession sessionRef = null;
        synchronized (lock) {
            TcpSessionKey key = new TcpSessionKey(guestIp, guestPort);
            TcpSession session = tcpSessions.get(key);
            if (rst) {
                if (session != null) {
                    session.state = SessionState.CLOSED;
                    tcpSessions.remove(key);
                }
                return;
            }
            if (syn && !ack) {
                if (session == null && tcpSessions.size() >= MAX_TCP_CLIENTS) {
                    sendTcpReset(
                        guestIp,
                        guestPort,
                        dstPort,
                        0,
                        guestSeq + 1,
                        NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
                    return;
                }
                int mss = parseTcpMss(
                    frame,
                    l4Off + NetPacketUtil.TCP_MIN_HEADER_LEN,
                    dataOff - NetPacketUtil.TCP_MIN_HEADER_LEN);
                session = new TcpSession(key, seqSeed.addAndGet(0x0101_0103), guestSeq + 1, mss);
                tcpSessions.put(key, session);
                sendTcpSegmentLocked(
                    session,
                    session.hostSeq,
                    session.guestNextSeq,
                    NetPacketUtil.TCP_SYN | NetPacketUtil.TCP_ACK,
                    TCP_MSS_OPTION,
                    null,
                    0,
                    0);
                session.hostSeq += 1;
                return;
            }
            if (session == null) {
                if (ack) {
                    sendTcpReset(guestIp, guestPort, dstPort, guestAck, 0, NetPacketUtil.TCP_RST);
                } else {
                    sendTcpReset(
                        guestIp,
                        guestPort,
                        dstPort,
                        0,
                        guestSeq + payloadLen + (fin ? 1 : 0),
                        NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
                }
                return;
            }

            if (session.state == SessionState.SYN_RECEIVED && ack && guestAck == session.hostSeq) {
                session.state = SessionState.ESTABLISHED;
                sendLineLocked(session, buildHelloEvent());
            }

            if (session.state != SessionState.ESTABLISHED) {
                return;
            }

            boolean needAck = false;
            if (payloadLen > 0) {
                long rel = (long) (guestSeq - session.guestNextSeq);
                if (rel > 0L) {
                    sendTcpSegmentLocked(
                        session,
                        session.hostSeq,
                        session.guestNextSeq,
                        NetPacketUtil.TCP_ACK,
                        null,
                        null,
                        0,
                        0);
                    return;
                }
                long skip = -rel;
                if (skip < (long) payloadLen) {
                    int skipInt = (int) skip;
                    int accOff = payloadOff + skipInt;
                    int accLen = payloadLen - skipInt;
                    session.guestNextSeq += accLen;
                    needAck = true;
                    linesToDispatch = appendGuestBytesLocked(session, frame, accOff, accLen);
                    sessionRef = session;
                } else {
                    needAck = true;
                }
            }

            if (fin && ((guestSeq + payloadLen) == session.guestNextSeq)) {
                session.guestNextSeq += 1;
                sendTcpSegmentLocked(
                    session,
                    session.hostSeq,
                    session.guestNextSeq,
                    NetPacketUtil.TCP_FIN | NetPacketUtil.TCP_ACK,
                    null,
                    null,
                    0,
                    0);
                session.hostSeq += 1;
                session.state = SessionState.CLOSED;
                tcpSessions.remove(key);
                needAck = false;
            }

            if (needAck) {
                sendTcpSegmentLocked(
                    session,
                    session.hostSeq,
                    session.guestNextSeq,
                    NetPacketUtil.TCP_ACK,
                    null,
                    null,
                    0,
                    0);
            }
        }

        if (linesToDispatch != null && sessionRef != null) {
            for (int i = 0; i < linesToDispatch.size(); i++) {
                dispatchNdjsonCommand(sessionRef, linesToDispatch.get(i));
            }
        }
    }

    private List<String> appendGuestBytesLocked(TcpSession session, byte[] buf, int off, int len) {
        List<String> lines = null;
        String chunk = new String(buf, off, len, StandardCharsets.UTF_8);
        for (int i = 0; i < chunk.length(); i++) {
            char c = chunk.charAt(i);
            if (c == '\n') {
                int end = session.lineBuf.length();
                if (end > 0 && session.lineBuf.charAt(end - 1) == '\r') {
                    end--;
                }
                String line = session.lineBuf.substring(0, end)
                    .trim();
                session.lineBuf.setLength(0);
                if (!line.isEmpty()) {
                    if (lines == null) {
                        lines = new ArrayList<String>(2);
                    }
                    lines.add(line);
                }
            } else if (session.lineBuf.length() < MAX_LINE_BYTES) {
                session.lineBuf.append(c);
            }
        }
        return lines;
    }

    private void dispatchNdjsonCommand(TcpSession session, String rawLine) {
        Object parsed;
        try {
            parsed = parseJsonValue(rawLine);
        } catch (IllegalArgumentException e) {
            sendSessionLine(session, buildErrorEvent(null, "invalid json: " + e.getMessage()));
            return;
        }
        if (!(parsed instanceof Map)) {
            sendSessionLine(session, buildErrorEvent(null, "command must be a json object"));
            return;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> obj = (Map<String, Object>) parsed;
        String cmd = getStringField(obj, "cmd");
        if (cmd == null) {
            cmd = getStringField(obj, "op");
        }
        if (cmd == null) {
            cmd = getStringField(obj, "action");
        }
        if (cmd == null || cmd.isEmpty()) {
            sendSessionLine(session, buildErrorEvent(null, "missing cmd"));
            return;
        }

        if ("open".equals(cmd)) {
            int port = getIntField(obj, "port", -1);
            if (port < 1 || port > 65535) {
                sendSessionLine(session, buildErrorEvent(cmd, "invalid port"));
                return;
            }
            synchronized (lock) {
                if (session.state == SessionState.ESTABLISHED) {
                    session.openPorts.add(Integer.valueOf(port));
                }
            }
            sendSessionLine(session, "{\"event\":\"ok\",\"cmd\":\"open\",\"port\":" + port + ",\"open\":true}");
            return;
        }

        if ("close".equals(cmd)) {
            int port = getIntField(obj, "port", -1);
            synchronized (lock) {
                if (port >= 1 && port <= 65535) {
                    session.openPorts.remove(Integer.valueOf(port));
                } else {
                    session.openPorts.clear();
                }
            }
            if (port >= 1 && port <= 65535) {
                sendSessionLine(session, "{\"event\":\"ok\",\"cmd\":\"close\",\"port\":" + port + "}");
            } else {
                sendSessionLine(session, "{\"event\":\"ok\",\"cmd\":\"close\"}");
            }
            return;
        }

        if ("broadcast".equals(cmd) || "send".equals(cmd)) {
            int port = getIntField(obj, "port", -1);
            if (port < 1 || port > 65535) {
                sendSessionLine(session, buildErrorEvent(cmd, "invalid port"));
                return;
            }
            String destAddr = null;
            if ("send".equals(cmd)) {
                destAddr = getStringField(obj, "address");
                if (destAddr == null) {
                    destAddr = getStringField(obj, "dest");
                }
                if (destAddr == null) {
                    destAddr = getStringField(obj, "target");
                }
                if (destAddr == null || destAddr.isEmpty()) {
                    sendSessionLine(session, buildErrorEvent(cmd, "missing address"));
                    return;
                }
            }
            Object rawData = obj.get("data");
            Object[] ocData;
            try {
                ocData = decodeOcPayloadArray(rawData);
            } catch (IllegalArgumentException e) {
                sendSessionLine(session, buildErrorEvent(cmd, e.getMessage()));
                return;
            }
            if (ocData.length > MAX_OC_PACKET_PARTS) {
                sendSessionLine(session, buildErrorEvent(cmd, "too many packet parts"));
                return;
            }
            if (computeOcPacketSize(ocData) > MAX_OC_PACKET_SIZE) {
                sendSessionLine(session, buildErrorEvent(cmd, "packet exceeds 8192 bytes"));
                return;
            }
            boolean queued = sender.sendModemPacket(destAddr, port, ocData);
            if (!queued) {
                sendSessionLine(session, buildErrorEvent(cmd, "link inactive or tx queue full"));
                return;
            }
            if ("send".equals(cmd)) {
                sendSessionLine(
                    session,
                    "{\"event\":\"ok\",\"cmd\":\"send\",\"address\":" + jsonString(destAddr)
                        + ",\"port\":"
                        + port
                        + "}");
            } else {
                sendSessionLine(session, "{\"event\":\"ok\",\"cmd\":\"broadcast\",\"port\":" + port + "}");
            }
            return;
        }

        if ("udp_bind".equals(cmd)) {
            int ocPort = getIntField(obj, "port", getIntField(obj, "ocPort", -1));
            int guestPort = getIntField(obj, "guestPort", ocPort);
            if (ocPort < 1 || ocPort > 65535 || guestPort < 1 || guestPort > 65535) {
                sendSessionLine(session, buildErrorEvent(cmd, "invalid port"));
                return;
            }
            registerUdpRoute(ocPort, session.key.guestIp, guestPort, true, System.currentTimeMillis());
            sendSessionLine(
                session,
                "{\"event\":\"ok\",\"cmd\":\"udp_bind\",\"port\":" + ocPort + ",\"guestPort\":" + guestPort + "}");
            return;
        }

        if ("peers".equals(cmd)) {
            sendSessionLine(session, buildPeersEvent(sender.getDiscoveredPeers()));
            return;
        }

        sendSessionLine(session, buildErrorEvent(cmd, "unknown command"));
    }

    // -------------------------------------------------------------------------
    // UDP 10.0.2.3:<ocPort> Direct Raw Byte Mapping
    // -------------------------------------------------------------------------

    private void handleUdp(int guestIp, byte[] frame, int l4Off, int l4Len) {
        if (l4Len < NetPacketUtil.UDP_HEADER_LEN || !sender.isActive()) {
            return;
        }
        int srcPort = NetPacketUtil.getU16(frame, l4Off);
        int ocPort = NetPacketUtil.getU16(frame, l4Off + 2);
        int udpLen = NetPacketUtil.getU16(frame, l4Off + 4);
        if (udpLen < NetPacketUtil.UDP_HEADER_LEN || udpLen > l4Len) {
            return;
        }
        if (ocPort < 1 || ocPort > 65535) {
            return;
        }
        int dataOff = l4Off + NetPacketUtil.UDP_HEADER_LEN;
        int dataLen = udpLen - NetPacketUtil.UDP_HEADER_LEN;
        if (dataLen > MAX_OC_PACKET_SIZE - 4) {
            return;
        }
        byte[] payload = Arrays.copyOfRange(frame, dataOff, dataOff + dataLen);
        long now = System.currentTimeMillis();
        // Auto-open stateful reply listeners on <ocPort> and <srcPort>.
        if (srcPort >= 1 && srcPort <= 65535) {
            registerUdpRoute(ocPort, guestIp, srcPort, false, now);
            if (srcPort != ocPort) {
                registerUdpRoute(srcPort, guestIp, srcPort, false, now);
            }
        }
        sender.sendModemPacket(null, ocPort, new Object[] { payload });
    }

    private void registerUdpRoute(int ocPort, int guestIp, int guestPort, boolean sticky, long nowMs) {
        long rKey = (((long) ocPort) << 32) | (((long) guestPort) << 16) | (guestIp & 0xFFFFL);
        synchronized (lock) {
            pruneExpiredUdpRoutesLocked(nowMs);
            if (!udpRoutes.containsKey(Long.valueOf(rKey)) && udpRoutes.size() >= MAX_UDP_ROUTES) {
                Iterator<Map.Entry<Long, UdpRoute>> it = udpRoutes.entrySet()
                    .iterator();
                if (it.hasNext()) {
                    it.next();
                    it.remove();
                }
            }
            UdpRoute existing = udpRoutes.get(Long.valueOf(rKey));
            if (existing != null) {
                existing.lastActivityMs = nowMs;
            } else {
                udpRoutes.put(Long.valueOf(rKey), new UdpRoute(ocPort, guestIp, guestPort, sticky, nowMs));
            }
        }
    }

    private void pruneExpiredUdpRoutesLocked(long nowMs) {
        Iterator<Map.Entry<Long, UdpRoute>> it = udpRoutes.entrySet()
            .iterator();
        while (it.hasNext()) {
            UdpRoute r = it.next()
                .getValue();
            if (!r.sticky && (nowMs - r.lastActivityMs) >= UDP_ROUTE_TTL_MS) {
                it.remove();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Incoming OC "network.message" Delivery (Called on Minecraft Server Thread)
    // -------------------------------------------------------------------------

    /**
     * Delivers an incoming OpenComputers {@code modem_message} packet to any subscribed TCP NDJSON
     * clients (on port {@code 9000}) and any bound/auto-opened UDP listeners.
     */
    public void onOcPacketReceived(String sourceAddr, int ocPort, double distance, Object[] data) {
        if (ocPort < 1 || ocPort > 65535) {
            return;
        }
        String localAddr = sender.getLocalAddress();
        String ndjsonLine = null;
        byte[] rawUdpPayload = null;
        long now = System.currentTimeMillis();

        synchronized (lock) {
            // 1. Push to all TCP NDJSON sessions with ocPort open.
            for (TcpSession session : tcpSessions.values()) {
                if (session.state == SessionState.ESTABLISHED && session.openPorts.contains(Integer.valueOf(ocPort))) {
                    if (ndjsonLine == null) {
                        ndjsonLine = buildModemMessageEvent(localAddr, sourceAddr, ocPort, distance, data);
                    }
                    sendLineLocked(session, ndjsonLine);
                }
            }

            // 2. Push to all matching UDP routes (explicit udp_bind or stateful reply listeners).
            pruneExpiredUdpRoutesLocked(now);
            if (!udpRoutes.isEmpty()) {
                byte[] dstMac = emitter.getGuestMac();
                for (UdpRoute route : udpRoutes.values()) {
                    if (route.ocPort != ocPort) {
                        continue;
                    }
                    if (rawUdpPayload == null) {
                        rawUdpPayload = extractRawUdpPayload(data);
                    }
                    route.lastActivityMs = now;
                    List<byte[]> frames = NetPacketUtil.buildUdpFrames(
                        dstMac,
                        BRIDGE_MAC,
                        BRIDGE_IP,
                        ocPort,
                        route.guestIp,
                        route.guestPort,
                        emitter.nextIpId(),
                        rawUdpPayload,
                        0,
                        rawUdpPayload.length);
                    for (int i = 0; i < frames.size(); i++) {
                        emitter.emitBridgeRxFrame(frames.get(i));
                    }
                }
            }
        }
    }

    /** Closes all virtual TCP sessions (emitting RSTs if requested) and clears transient UDP routes. */
    public void reset(boolean sendResets) {
        synchronized (lock) {
            if (sendResets && !tcpSessions.isEmpty()) {
                for (TcpSession s : tcpSessions.values()) {
                    if (s.state != SessionState.CLOSED) {
                        sendTcpReset(
                            s.key.guestIp,
                            s.key.guestPort,
                            NDJSON_TCP_PORT,
                            s.hostSeq,
                            s.guestNextSeq,
                            NetPacketUtil.TCP_RST | NetPacketUtil.TCP_ACK);
                    }
                }
            }
            tcpSessions.clear();
            udpRoutes.clear();
        }
    }

    public int getActiveTcpSessionCount() {
        synchronized (lock) {
            return tcpSessions.size();
        }
    }

    // -------------------------------------------------------------------------
    // TCP Framing Helpers
    // -------------------------------------------------------------------------

    private void sendSessionLine(TcpSession session, String jsonLine) {
        synchronized (lock) {
            if (session.state == SessionState.ESTABLISHED) {
                sendLineLocked(session, jsonLine);
            }
        }
    }

    private void sendLineLocked(TcpSession session, String jsonLine) {
        byte[] bytes = (jsonLine + "\n").getBytes(StandardCharsets.UTF_8);
        int mss = Math.max(536, Math.min(TCP_MSS, session.guestMss));
        int off = 0;
        while (off < bytes.length) {
            int segLen = Math.min(mss, bytes.length - off);
            boolean last = (off + segLen == bytes.length);
            int flags = last ? (NetPacketUtil.TCP_ACK | NetPacketUtil.TCP_PSH) : NetPacketUtil.TCP_ACK;
            sendTcpSegmentLocked(session, session.hostSeq, session.guestNextSeq, flags, null, bytes, off, segLen);
            session.hostSeq += segLen;
            off += segLen;
        }
    }

    private void sendTcpSegmentLocked(TcpSession session, int seq, int ack, int flags, byte[] options, byte[] payload,
        int payloadOff, int payloadLen) {
        emitter.emitBridgeRxFrame(
            NetPacketUtil.buildTcpFrame(
                emitter.getGuestMac(),
                BRIDGE_MAC,
                BRIDGE_IP,
                NDJSON_TCP_PORT,
                session.key.guestIp,
                session.key.guestPort,
                emitter.nextIpId(),
                seq,
                ack,
                flags,
                TCP_WINDOW,
                options,
                payload,
                payloadOff,
                payloadLen));
    }

    private void sendTcpReset(int guestIp, int guestPort, int srcPort, int seq, int ack, int flags) {
        emitter.emitBridgeRxFrame(
            NetPacketUtil.buildTcpFrame(
                emitter.getGuestMac(),
                BRIDGE_MAC,
                BRIDGE_IP,
                srcPort,
                guestIp,
                guestPort,
                emitter.nextIpId(),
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
                break;
            }
            if (kind == 1) {
                pos++;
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
                return Math.max(536, Math.min(TCP_MSS, mss));
            }
            pos += len;
        }
        return TCP_MSS;
    }

    // -------------------------------------------------------------------------
    // OC Packet Size & Payload Conversion Helpers
    // -------------------------------------------------------------------------

    /**
     * Exact OpenComputers {@code Network$Packet} size formula:
     * {@code 2 * data.length + sum(partSize)}.
     */
    public static int computeOcPacketSize(Object[] data) {
        if (data == null || data.length == 0) {
            return 0;
        }
        int total = 2 * data.length;
        for (int i = 0; i < data.length; i++) {
            Object v = data[i];
            if (v == null || v instanceof Boolean) {
                total += 1;
            } else if (v instanceof byte[]) {
                total += Math.max(((byte[]) v).length, 1);
            } else if (v instanceof String) {
                total += Math.max(((String) v).getBytes(StandardCharsets.UTF_8).length, 1);
            } else if (v instanceof Integer || v instanceof Float || v instanceof Short || v instanceof Byte) {
                total += 4;
            } else if (v instanceof Long || v instanceof Double) {
                total += 8;
            } else {
                total += Math.max(String.valueOf(v).length(), 1);
            }
        }
        return total;
    }

    private static Object[] decodeOcPayloadArray(Object rawData) {
        if (rawData == null) {
            return new Object[0];
        }
        if (!(rawData instanceof List)) {
            throw new IllegalArgumentException("data must be a json array");
        }
        @SuppressWarnings("unchecked")
        List<Object> list = (List<Object>) rawData;
        Object[] out = new Object[list.size()];
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (item == null || item instanceof String || item instanceof Boolean || item instanceof Number) {
                out[i] = item;
            } else if (item instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> m = (Map<String, Object>) item;
                String b64 = getStringField(m, "b64");
                if (b64 == null) {
                    b64 = getStringField(m, "base64");
                }
                if (b64 == null) {
                    b64 = getStringField(m, "bytes");
                }
                if (b64 == null) {
                    throw new IllegalArgumentException("unsupported object in data array (expected {\"b64\":\"...\"})");
                }
                try {
                    out[i] = Base64.getDecoder()
                        .decode(b64);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("invalid base64 in data array");
                }
            } else {
                throw new IllegalArgumentException("unsupported value type in data array");
            }
        }
        return out;
    }

    private static byte[] extractRawUdpPayload(Object[] data) {
        if (data == null || data.length == 0) {
            return new byte[0];
        }
        if (data.length == 1) {
            Object v = data[0];
            if (v instanceof byte[]) {
                return (byte[]) v;
            }
            if (v instanceof String) {
                return ((String) v).getBytes(StandardCharsets.UTF_8);
            }
            return (v != null ? String.valueOf(v) : "").getBytes(StandardCharsets.UTF_8);
        }
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < data.length; i++) {
            if (i > 0) {
                sb.append('\t');
            }
            Object v = data[i];
            if (v instanceof byte[]) {
                sb.append(new String((byte[]) v, StandardCharsets.UTF_8));
            } else if (v != null) {
                sb.append(v);
            }
        }
        return sb.toString()
            .getBytes(StandardCharsets.UTF_8);
    }

    // -------------------------------------------------------------------------
    // Self-Contained JSON Serialization & Parsing (Zero External Dependencies)
    // -------------------------------------------------------------------------

    private String buildHelloEvent() {
        String addr = sender.getLocalAddress();
        String macStr = formatMac(emitter.getGuestMac());
        String ipStr = NetPacketUtil.ipv4IntToString(emitter.getGuestIp());
        return "{\"event\":\"hello\",\"address\":" + jsonString(addr != null ? addr : "")
            + ",\"mac\":"
            + jsonString(macStr)
            + ",\"ip\":"
            + jsonString(ipStr)
            + ",\"maxPacketSize\":"
            + MAX_OC_PACKET_SIZE
            + ",\"maxPacketParts\":"
            + MAX_OC_PACKET_PARTS
            + "}";
    }

    private static String buildErrorEvent(String cmd, String msg) {
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"event\":\"error\"");
        if (cmd != null) {
            sb.append(",\"cmd\":")
                .append(jsonString(cmd));
        }
        sb.append(",\"error\":")
            .append(jsonString(msg != null ? msg : "error"))
            .append('}');
        return sb.toString();
    }

    private static String buildPeersEvent(List<PeerInfo> peers) {
        StringBuilder sb = new StringBuilder(128);
        sb.append("{\"event\":\"peers\",\"peers\":[");
        if (peers != null) {
            for (int i = 0; i < peers.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                PeerInfo p = peers.get(i);
                sb.append("{\"address\":")
                    .append(jsonString(p.ocAddress != null ? p.ocAddress : ""))
                    .append(",\"short\":")
                    .append(jsonString(p.shortId != null ? p.shortId : ""))
                    .append(",\"ip\":")
                    .append(jsonString(p.ipv4 != 0 ? NetPacketUtil.ipv4IntToString(p.ipv4) : ""))
                    .append(",\"mac\":")
                    .append(jsonString(p.mac != null ? formatMac(p.mac) : ""))
                    .append('}');
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    private static String buildModemMessageEvent(String localAddr, String remoteAddr, int port, double distance,
        Object[] data) {
        StringBuilder sb = new StringBuilder(160);
        sb.append("{\"event\":\"modem_message\",\"local\":")
            .append(jsonString(localAddr != null ? localAddr : ""))
            .append(",\"remote\":")
            .append(jsonString(remoteAddr != null ? remoteAddr : ""))
            .append(",\"port\":")
            .append(port)
            .append(",\"distance\":")
            .append(Double.isNaN(distance) || Double.isInfinite(distance) ? 0.0 : distance)
            .append(",\"data\":[");
        if (data != null) {
            for (int i = 0; i < data.length; i++) {
                if (i > 0) {
                    sb.append(',');
                }
                appendOcValueJson(sb, data[i]);
            }
        }
        sb.append("]}");
        return sb.toString();
    }

    private static void appendOcValueJson(StringBuilder sb, Object v) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof Boolean) {
            sb.append(((Boolean) v).booleanValue() ? "true" : "false");
        } else if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) {
                sb.append("null");
            } else {
                sb.append(v);
            }
        } else if (v instanceof String) {
            sb.append(jsonString((String) v));
        } else if (v instanceof byte[]) {
            byte[] bytes = (byte[]) v;
            String utf8 = tryDecodePrintableUtf8(bytes);
            if (utf8 != null) {
                sb.append(jsonString(utf8));
            } else {
                sb.append("{\"b64\":")
                    .append(
                        jsonString(
                            Base64.getEncoder()
                                .encodeToString(bytes)))
                    .append('}');
            }
        } else {
            sb.append(jsonString(String.valueOf(v)));
        }
    }

    private static String tryDecodePrintableUtf8(byte[] bytes) {
        CharsetDecoder dec = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        String s;
        try {
            s = dec.decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') {
                return null;
            }
        }
        return s;
    }

    static String jsonString(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\b':
                    sb.append("\\b");
                    break;
                case '\f':
                    sb.append("\\f");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", Integer.valueOf(c)));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    public static String formatMac(byte[] mac) {
        if (mac == null || mac.length < 6) {
            return "00:00:00:00:00:00";
        }
        return String.format(
            "%02x:%02x:%02x:%02x:%02x:%02x",
            Integer.valueOf(mac[0] & 0xFF),
            Integer.valueOf(mac[1] & 0xFF),
            Integer.valueOf(mac[2] & 0xFF),
            Integer.valueOf(mac[3] & 0xFF),
            Integer.valueOf(mac[4] & 0xFF),
            Integer.valueOf(mac[5] & 0xFF));
    }

    public static String shortUuid(String uuid) {
        if (uuid == null || uuid.isEmpty()) {
            return "";
        }
        String clean = uuid.trim();
        return clean.length() > 8 ? clean.substring(0, 8) : clean;
    }

    private static String getStringField(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return (v instanceof String) ? (String) v : null;
    }

    private static int getIntField(Map<String, Object> map, String key, int defVal) {
        Object v = map.get(key);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        return defVal;
    }

    // Minimal recursive-descent RFC 8259 JSON parser (bounded depth = 16).
    static Object parseJsonValue(String src) {
        JsonParser p = new JsonParser(src);
        Object val = p.parseValue(0);
        p.skipWs();
        if (p.pos != p.len) {
            throw new IllegalArgumentException("trailing garbage");
        }
        return val;
    }

    private static final class JsonParser {

        private static final int MAX_DEPTH = 16;
        final String s;
        final int len;
        int pos;

        JsonParser(String s) {
            this.s = s != null ? s : "";
            this.len = this.s.length();
        }

        void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue(int depth) {
            if (depth > MAX_DEPTH) {
                throw new IllegalArgumentException("nesting too deep");
            }
            skipWs();
            if (pos >= len) {
                throw new IllegalArgumentException("unexpected end");
            }
            char c = s.charAt(pos);
            if (c == '{') {
                return parseObject(depth + 1);
            }
            if (c == '[') {
                return parseArray(depth + 1);
            }
            if (c == '"') {
                return parseString();
            }
            if (c == 't') {
                expectLiteral("true");
                return Boolean.TRUE;
            }
            if (c == 'f') {
                expectLiteral("false");
                return Boolean.FALSE;
            }
            if (c == 'n') {
                expectLiteral("null");
                return null;
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                return parseNumber();
            }
            throw new IllegalArgumentException("unexpected char '" + c + "'");
        }

        Map<String, Object> parseObject(int depth) {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            skipWs();
            if (pos < len && s.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= len || s.charAt(pos) != '"') {
                    throw new IllegalArgumentException("expected key string");
                }
                String key = parseString();
                skipWs();
                if (pos >= len || s.charAt(pos) != ':') {
                    throw new IllegalArgumentException("expected ':'");
                }
                pos++;
                Object val = parseValue(depth);
                map.put(key, val);
                skipWs();
                if (pos >= len) {
                    throw new IllegalArgumentException("unterminated object");
                }
                char sep = s.charAt(pos++);
                if (sep == '}') {
                    return map;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("expected ',' or '}'");
                }
            }
        }

        List<Object> parseArray(int depth) {
            pos++; // '['
            List<Object> list = new ArrayList<Object>();
            skipWs();
            if (pos < len && s.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue(depth));
                skipWs();
                if (pos >= len) {
                    throw new IllegalArgumentException("unterminated array");
                }
                char sep = s.charAt(pos++);
                if (sep == ']') {
                    return list;
                }
                if (sep != ',') {
                    throw new IllegalArgumentException("expected ',' or ']'");
                }
            }
        }

        String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder(32);
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= len) {
                        throw new IllegalArgumentException("unterminated escape");
                    }
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"':
                            sb.append('"');
                            break;
                        case '\\':
                            sb.append('\\');
                            break;
                        case '/':
                            sb.append('/');
                            break;
                        case 'b':
                            sb.append('\b');
                            break;
                        case 'f':
                            sb.append('\f');
                            break;
                        case 'n':
                            sb.append('\n');
                            break;
                        case 'r':
                            sb.append('\r');
                            break;
                        case 't':
                            sb.append('\t');
                            break;
                        case 'u':
                            if (pos + 4 > len) {
                                throw new IllegalArgumentException("short unicode escape");
                            }
                            int code = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            sb.append((char) code);
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("bad escape \\" + e);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        Number parseNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') {
                pos++;
            }
            while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                pos++;
            }
            boolean isFloat = false;
            if (pos < len && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) {
                    pos++;
                }
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') {
                    pos++;
                }
            }
            String token = s.substring(start, pos);
            try {
                if (isFloat) {
                    return Double.valueOf(Double.parseDouble(token));
                }
                long l = Long.parseLong(token);
                if (l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) {
                    return Integer.valueOf((int) l);
                }
                return Long.valueOf(l);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("invalid number: " + token);
            }
        }

        void expectLiteral(String lit) {
            if (!s.startsWith(lit, pos)) {
                throw new IllegalArgumentException("expected " + lit);
            }
            pos += lit.length();
        }
    }
}
