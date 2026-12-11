package com.ocriscv.net;

import java.net.InetAddress;

/**
 * Access-control policy governing outbound networking from the RISC-V Linux
 * user-mode NAT stack ({@link UserModeNetStack}).
 *
 * <p>
 * In production this is implemented by {@link OcInternetAccessPolicy}, which enforces
 * OpenComputers Internet Card presence, OC TCP/HTTP enable flags, and OC host/IP
 * filtering rules.
 */
public interface NetAccessPolicy {

    /**
     * Returns whether an outbound TCP connection to {@code addr}:{@code port} is permitted.
     */
    boolean isTcpAllowed(InetAddress addr, int port);

    /**
     * Returns whether an outbound UDP datagram to {@code addr}:{@code port} is permitted.
     */
    boolean isUdpAllowed(InetAddress addr, int port);

    /**
     * Returns whether a DNS lookup for {@code hostname} is permitted.
     */
    boolean isDnsAllowed(String hostname);

    /**
     * Returns whether a resolved address for {@code hostname} is permitted for the given
     * transport protocol. Default delegates to {@link #isTcpAllowed(InetAddress, int)} or
     * {@link #isUdpAllowed(InetAddress, int)}.
     */
    default boolean isResolvedHostAllowed(InetAddress addr, String hostname) {
        return isTcpAllowed(addr, 443) || isUdpAllowed(addr, 53);
    }

    /**
     * Hostname-aware TCP check used when the stack knows which DNS name resolved to {@code addr}.
     * Default delegates to {@link #isTcpAllowed(InetAddress, int)}.
     */
    default boolean isTcpAllowed(InetAddress addr, int port, String hostname) {
        return isTcpAllowed(addr, port);
    }

    /**
     * Hostname-aware UDP check used when the stack knows which DNS name resolved to {@code addr}.
     * Default delegates to {@link #isUdpAllowed(InetAddress, int)}.
     */
    default boolean isUdpAllowed(InetAddress addr, int port, String hostname) {
        return isUdpAllowed(addr, port);
    }

    /**
     * Returns whether external networking is currently enabled (e.g. an OpenComputers Internet Card
     * is installed and OC settings permit internet access). When this returns {@code false},
     * {@link UserModeNetStack} tears down active external TCP/UDP channels and suppresses pending
     * async ICMP/DNS replies.
     */
    default boolean isNetworkingEnabled() {
        return true;
    }

    /**
     * Returns whether an outbound ICMP probe (e.g. Echo Request / {@code ping}) to {@code addr}
     * is permitted. Default delegates to {@link #isResolvedHostAllowed(InetAddress, String)}.
     */
    default boolean isIcmpAllowed(InetAddress addr, String hostname) {
        return isResolvedHostAllowed(addr, hostname);
    }
}
