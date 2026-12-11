package com.ocriscv.net;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Low-level Ethernet II, IPv4, ICMP, UDP, and TCP packet framing and RFC 1071 checksum helpers
 * for {@link UserModeNetStack}.
 */
public final class NetPacketUtil {

    public static final int ETH_HEADER_LEN = 14;
    public static final int IPV4_MIN_HEADER_LEN = 20;
    public static final int UDP_HEADER_LEN = 8;
    public static final int TCP_MIN_HEADER_LEN = 20;
    public static final int ICMP_HEADER_LEN = 8;
    public static final int MTU = 1500;

    public static final int ETH_TYPE_IPV4 = 0x0800;
    public static final int ETH_TYPE_ARP = 0x0806;

    public static final int IP_PROTO_ICMP = 1;
    public static final int IP_PROTO_TCP = 6;
    public static final int IP_PROTO_UDP = 17;

    public static final int ICMP_TYPE_ECHO_REPLY = 0;
    public static final int ICMP_TYPE_DEST_UNREACHABLE = 3;
    public static final int ICMP_CODE_ADMIN_PROHIBITED = 13;
    public static final int ICMP_TYPE_ECHO_REQUEST = 8;
    public static final int ICMP_TYPE_TIME_EXCEEDED = 11;
    public static final int ICMP_CODE_TTL_EXCEEDED = 0;

    public static final int TCP_FIN = 0x01;
    public static final int TCP_SYN = 0x02;
    public static final int TCP_RST = 0x04;
    public static final int TCP_PSH = 0x08;
    public static final int TCP_ACK = 0x10;

    public static final byte[] BROADCAST_MAC = new byte[] { (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
        (byte) 0xFF, (byte) 0xFF };

    private NetPacketUtil() {}

    public static int getU16(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    public static int getU32(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24) | ((buf[off + 1] & 0xFF) << 16)
            | ((buf[off + 2] & 0xFF) << 8)
            | (buf[off + 3] & 0xFF);
    }

    public static void putU16(byte[] buf, int off, int value) {
        buf[off] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 1] = (byte) (value & 0xFF);
    }

    public static void putU32(byte[] buf, int off, int value) {
        buf[off] = (byte) ((value >>> 24) & 0xFF);
        buf[off + 1] = (byte) ((value >>> 16) & 0xFF);
        buf[off + 2] = (byte) ((value >>> 8) & 0xFF);
        buf[off + 3] = (byte) (value & 0xFF);
    }

    public static int ipToInt(int a, int b, int c, int d) {
        return ((a & 0xFF) << 24) | ((b & 0xFF) << 16) | ((c & 0xFF) << 8) | (d & 0xFF);
    }

    public static int ipv4BytesToInt(byte[] addr) {
        return ((addr[0] & 0xFF) << 24) | ((addr[1] & 0xFF) << 16) | ((addr[2] & 0xFF) << 8) | (addr[3] & 0xFF);
    }

    public static byte[] intToIpv4Bytes(int ip) {
        return new byte[] { (byte) ((ip >>> 24) & 0xFF), (byte) ((ip >>> 16) & 0xFF), (byte) ((ip >>> 8) & 0xFF),
            (byte) (ip & 0xFF) };
    }

    public static InetAddress intToInetAddress(int ip) {
        try {
            return InetAddress.getByAddress(intToIpv4Bytes(ip));
        } catch (UnknownHostException e) {
            throw new IllegalStateException("4-byte IPv4 address should never fail", e);
        }
    }

    /**
     * Formats a 32-bit IPv4 address as a strict numeric dotted-quad literal ({@code a.b.c.d}).
     */
    public static String ipv4IntToString(int ip) {
        return ((ip >>> 24) & 0xFF) + "." + ((ip >>> 16) & 0xFF) + "." + ((ip >>> 8) & 0xFF) + "." + (ip & 0xFF);
    }

    /**
     * Computes standard RFC 1071 16-bit one's-complement Internet checksum.
     */
    public static int internetChecksum(byte[] data, int off, int len) {
        long sum = sumWords(0L, data, off, len);
        return finalizeChecksum(sum);
    }

    /**
     * Computes TCP or UDP checksum including the IPv4 pseudo-header.
     */
    public static int transportChecksum(int srcIp, int dstIp, int proto, byte[] l4, int l4Off, int l4Len) {
        long sum = 0L;
        sum += (srcIp >>> 16) & 0xFFFFL;
        sum += srcIp & 0xFFFFL;
        sum += (dstIp >>> 16) & 0xFFFFL;
        sum += dstIp & 0xFFFFL;
        sum += proto & 0xFFL;
        sum += l4Len & 0xFFFFL;
        sum = sumWords(sum, l4, l4Off, l4Len);
        return finalizeChecksum(sum);
    }

    private static long sumWords(long initial, byte[] data, int off, int len) {
        long sum = initial;
        int i = off;
        int end = off + len;
        while (i + 1 < end) {
            int word = ((data[i] & 0xFF) << 8) | (data[i + 1] & 0xFF);
            sum += word;
            i += 2;
        }
        if (i < end) {
            sum += (data[i] & 0xFF) << 8;
        }
        return sum;
    }

    private static int finalizeChecksum(long sum) {
        while ((sum >>> 16) != 0L) {
            sum = (sum & 0xFFFFL) + (sum >>> 16);
        }
        return (int) (~sum & 0xFFFFL);
    }

    /**
     * Builds an Ethernet II frame with the given destination MAC, source MAC, EtherType, and payload.
     */
    public static byte[] buildEthernetFrame(byte[] dstMac, byte[] srcMac, int etherType, byte[] payload, int payloadOff,
        int payloadLen) {
        byte[] frame = new byte[ETH_HEADER_LEN + payloadLen];
        System.arraycopy(dstMac, 0, frame, 0, 6);
        System.arraycopy(srcMac, 0, frame, 6, 6);
        putU16(frame, 12, etherType);
        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOff, frame, ETH_HEADER_LEN, payloadLen);
        }
        return frame;
    }

    /**
     * Builds an Ethernet II + IPv4 packet wrapping {@code l4Payload} with Don't-Fragment set.
     */
    public static byte[] buildIpv4Frame(byte[] dstMac, byte[] srcMac, int srcIp, int dstIp, int proto, int ipId,
        byte[] l4Payload, int l4Off, int l4Len) {
        return buildIpv4FragmentFrame(dstMac, srcMac, srcIp, dstIp, proto, ipId, 0x4000, l4Payload, l4Off, l4Len);
    }

    /**
     * Builds an Ethernet II + IPv4 packet wrapping {@code l4Payload} with an explicit 16-bit IPv4
     * flags/fragment-offset field ({@code 0x4000} = DF, {@code 0x2000} = MF, low 13 bits = offset/8).
     */
    public static byte[] buildIpv4FragmentFrame(byte[] dstMac, byte[] srcMac, int srcIp, int dstIp, int proto, int ipId,
        int fragField, byte[] l4Payload, int l4Off, int l4Len) {
        int totalIpLen = IPV4_MIN_HEADER_LEN + l4Len;
        byte[] frame = new byte[ETH_HEADER_LEN + totalIpLen];
        System.arraycopy(dstMac, 0, frame, 0, 6);
        System.arraycopy(srcMac, 0, frame, 6, 6);
        putU16(frame, 12, ETH_TYPE_IPV4);

        int ipOff = ETH_HEADER_LEN;
        frame[ipOff] = 0x45; // IPv4, IHL = 5 (20 bytes)
        frame[ipOff + 1] = 0x00;
        putU16(frame, ipOff + 2, totalIpLen);
        putU16(frame, ipOff + 4, ipId & 0xFFFF);
        putU16(frame, ipOff + 6, fragField & 0xFFFF);
        frame[ipOff + 8] = 64; // TTL
        frame[ipOff + 9] = (byte) proto;
        putU16(frame, ipOff + 10, 0);
        putU32(frame, ipOff + 12, srcIp);
        putU32(frame, ipOff + 16, dstIp);

        int csum = internetChecksum(frame, ipOff, IPV4_MIN_HEADER_LEN);
        putU16(frame, ipOff + 10, csum);

        if (l4Len > 0) {
            System.arraycopy(l4Payload, l4Off, frame, ipOff + IPV4_MIN_HEADER_LEN, l4Len);
        }
        return frame;
    }

    /**
     * Builds an Ethernet II + IPv4 + ICMP Echo Reply (Type 0, Code 0) preserving the request's
     * identifier, sequence number, and payload bytes with valid IPv4 and ICMP checksums.
     */
    public static byte[] buildIcmpEchoReplyFrame(byte[] dstMac, byte[] srcMac, int srcIp, int dstIp, int ipId,
        byte[] reqIcmp, int reqOff, int reqLen) {
        byte[] reply = new byte[reqLen];
        System.arraycopy(reqIcmp, reqOff, reply, 0, reqLen);
        reply[0] = (byte) ICMP_TYPE_ECHO_REPLY;
        reply[1] = 0;
        reply[2] = 0;
        reply[3] = 0;
        int csum = internetChecksum(reply, 0, reply.length);
        putU16(reply, 2, csum);
        return buildIpv4Frame(dstMac, srcMac, srcIp, dstIp, IP_PROTO_ICMP, ipId, reply, 0, reply.length);
    }

    /**
     * Builds an Ethernet II + IPv4 + ICMP Error frame (RFC 792: Type 3 Destination Unreachable or
     * Type 11 Time Exceeded) embedding the original IPv4 header plus up to the first 8 bytes of
     * original transport payload.
     */
    public static byte[] buildIcmpErrorFrame(byte[] dstMac, byte[] srcMac, int srcIp, int dstIp, int ipId, int icmpType,
        int icmpCode, byte[] origFrame, int origIpOff, int origIpTotalLen) {
        int origIhl = IPV4_MIN_HEADER_LEN;
        if (origFrame != null && origIpOff >= 0 && origIpOff < origFrame.length) {
            int parsedIhl = (origFrame[origIpOff] & 0x0F) * 4;
            if (parsedIhl >= IPV4_MIN_HEADER_LEN) {
                origIhl = parsedIhl;
            }
        }
        int maxQuote = origIhl + 8;
        int avail = (origFrame != null && origIpOff >= 0) ? Math.max(0, origFrame.length - origIpOff) : 0;
        int quoteLen = Math.min(Math.min(origIpTotalLen, maxQuote), avail);
        byte[] icmp = new byte[ICMP_HEADER_LEN + quoteLen];
        icmp[0] = (byte) (icmpType & 0xFF);
        icmp[1] = (byte) (icmpCode & 0xFF);
        // bytes 2..3 checksum, bytes 4..7 unused (zero)
        if (quoteLen > 0) {
            System.arraycopy(origFrame, origIpOff, icmp, ICMP_HEADER_LEN, quoteLen);
        }
        int csum = internetChecksum(icmp, 0, icmp.length);
        putU16(icmp, 2, csum);
        return buildIpv4Frame(dstMac, srcMac, srcIp, dstIp, IP_PROTO_ICMP, ipId, icmp, 0, icmp.length);
    }

    /**
     * Builds an Ethernet II + IPv4 + UDP frame with valid IPv4 and UDP checksums.
     */
    public static byte[] buildUdpFrame(byte[] dstMac, byte[] srcMac, int srcIp, int srcPort, int dstIp, int dstPort,
        int ipId, byte[] payload, int payloadOff, int payloadLen) {
        int udpLen = UDP_HEADER_LEN + payloadLen;
        byte[] udp = new byte[udpLen];
        putU16(udp, 0, srcPort);
        putU16(udp, 2, dstPort);
        putU16(udp, 4, udpLen);
        putU16(udp, 6, 0);
        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOff, udp, UDP_HEADER_LEN, payloadLen);
        }
        int csum = transportChecksum(srcIp, dstIp, IP_PROTO_UDP, udp, 0, udpLen);
        putU16(udp, 6, csum == 0 ? 0xFFFF : csum);
        return buildIpv4Frame(dstMac, srcMac, srcIp, dstIp, IP_PROTO_UDP, ipId, udp, 0, udpLen);
    }

    /**
     * Builds one or more RFC 791 IPv4 Ethernet frames encapsulating a UDP datagram up to 65,507 bytes
     * (emitting a single unfragmented frame when {@code payloadLen <= MTU - 28}, or 8-byte-aligned
     * IPv4 fragments sharing {@code ipId} with full UDP length and checksum computed over the complete
     * datagram).
     */
    public static List<byte[]> buildUdpFrames(byte[] dstMac, byte[] srcMac, int srcIp, int srcPort, int dstIp,
        int dstPort, int ipId, byte[] payload, int payloadOff, int payloadLen) {
        int maxUnfragPayload = MTU - IPV4_MIN_HEADER_LEN - UDP_HEADER_LEN;
        if (payloadLen <= maxUnfragPayload) {
            return Collections.singletonList(
                buildUdpFrame(dstMac, srcMac, srcIp, srcPort, dstIp, dstPort, ipId, payload, payloadOff, payloadLen));
        }
        int udpLen = UDP_HEADER_LEN + payloadLen;
        byte[] udp = new byte[udpLen];
        putU16(udp, 0, srcPort);
        putU16(udp, 2, dstPort);
        putU16(udp, 4, udpLen);
        putU16(udp, 6, 0);
        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOff, udp, UDP_HEADER_LEN, payloadLen);
        }
        int csum = transportChecksum(srcIp, dstIp, IP_PROTO_UDP, udp, 0, udpLen);
        putU16(udp, 6, csum == 0 ? 0xFFFF : csum);

        int maxFragPayload = ((MTU - IPV4_MIN_HEADER_LEN) / 8) * 8; // 1480 bytes (exact multiple of 8)
        int fragCount = (udpLen + maxFragPayload - 1) / maxFragPayload;
        List<byte[]> frames = new ArrayList<byte[]>(fragCount);
        for (int off = 0; off < udpLen; off += maxFragPayload) {
            int fragLen = Math.min(maxFragPayload, udpLen - off);
            boolean moreFrags = (off + fragLen) < udpLen;
            int fragField = (moreFrags ? 0x2000 : 0) | ((off >>> 3) & 0x1FFF);
            frames.add(
                buildIpv4FragmentFrame(dstMac, srcMac, srcIp, dstIp, IP_PROTO_UDP, ipId, fragField, udp, off, fragLen));
        }
        return frames;
    }

    /**
     * Builds an Ethernet II + IPv4 + TCP frame with optional TCP options (must be 4-byte aligned)
     * and valid IPv4 + TCP checksums.
     */
    public static byte[] buildTcpFrame(byte[] dstMac, byte[] srcMac, int srcIp, int srcPort, int dstIp, int dstPort,
        int ipId, int seq, int ack, int flags, int window, byte[] options, byte[] payload, int payloadOff,
        int payloadLen) {
        int optLen = options != null ? options.length : 0;
        int hdrLen = TCP_MIN_HEADER_LEN + optLen;
        byte[] tcp = new byte[hdrLen + payloadLen];
        putU16(tcp, 0, srcPort);
        putU16(tcp, 2, dstPort);
        putU32(tcp, 4, seq);
        putU32(tcp, 8, ack);
        tcp[12] = (byte) ((hdrLen / 4) << 4);
        tcp[13] = (byte) (flags & 0x3F);
        putU16(tcp, 14, window & 0xFFFF);
        putU16(tcp, 16, 0);
        putU16(tcp, 18, 0);
        if (optLen > 0) {
            System.arraycopy(options, 0, tcp, TCP_MIN_HEADER_LEN, optLen);
        }
        if (payloadLen > 0) {
            System.arraycopy(payload, payloadOff, tcp, hdrLen, payloadLen);
        }
        int csum = transportChecksum(srcIp, dstIp, IP_PROTO_TCP, tcp, 0, tcp.length);
        putU16(tcp, 16, csum);
        return buildIpv4Frame(dstMac, srcMac, srcIp, dstIp, IP_PROTO_TCP, ipId, tcp, 0, tcp.length);
    }
}
