package com.ocriscv.net;

import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;

import li.cil.oc.api.machine.Machine;

/**
 * {@link NetAccessPolicy} backed by OpenComputers' Internet Card component presence
 * and {@code li.cil.oc.Settings} / {@code InternetCard.isRequestAllowed} host filtering rules.
 *
 * <p>
 * All OpenComputers internal settings and filtering APIs are accessed via cached reflection
 * with a conservative fail-closed fallback so offline unit tests and standalone environments
 * work cleanly without requiring a full Minecraft/OpenComputers runtime.
 */
public final class OcInternetAccessPolicy implements NetAccessPolicy {

    public static final String COMPONENT_TYPE_INTERNET = "internet";

    /** Synthetic public IPv4 literal used only when a custom settings bridge lacks rule introspection. */
    private static final InetAddress DNS_PRECHECK_PROBE_IPV4 = createProbeIpv4();

    private static final String[] PRIVATE_DNS_SUFFIXES = new String[] { ".localhost", ".local", ".localdomain", ".lan",
        ".home", ".home.arpa", ".internal", ".intranet", ".corp", ".arpa" };

    private static InetAddress createProbeIpv4() {
        try {
            return InetAddress.getByAddress(new byte[] { 93, (byte) 184, (byte) 216, 34 });
        } catch (UnknownHostException e) {
            throw new IllegalStateException("4-byte IPv4 literal should never fail", e);
        }
    }

    /**
     * Abstraction over OpenComputers global internet settings for clean reflection and testing.
     */
    interface OcSettingsBridge {

        boolean isAvailable();

        boolean isInternetAccessAllowed();

        boolean isTcpEnabled();

        boolean isHttpEnabled();

        boolean isRequestAllowed(InetAddress addr, String host);

        /**
         * Pre-resolution domain check against OC {@code internetFilteringRules} so denied domains
         * and domain allowlists never leak host DNS queries to arbitrary domains.
         */
        default boolean isDnsHostnameAllowed(String host) {
            return isRequestAllowed(DNS_PRECHECK_PROBE_IPV4, host);
        }
    }

    private static final class ReflectionOcSettingsBridge implements OcSettingsBridge {

        private final Method settingsGetMethod;
        private final Method internetAccessAllowedMethod;
        private final Method tcpEnabledMethod;
        private final Method httpEnabledMethod;
        private final Method isRequestAllowedMethod;
        private final Method internetFilteringRulesMethod;
        private final Method ruleStringMethod;
        private final Method ruleInvalidMethod;

        ReflectionOcSettingsBridge() {
            Method getM = null;
            Method accessM = null;
            Method tcpM = null;
            Method httpM = null;
            Method reqAllowedM = null;
            Method rulesM = null;
            Method ruleStrM = null;
            Method ruleInvM = null;
            try {
                Class<?> settingsClass = Class.forName("li.cil.oc.Settings");
                getM = settingsClass.getMethod("get");
                accessM = settingsClass.getMethod("internetAccessAllowed");
                tcpM = settingsClass.getMethod("tcpEnabled");
                httpM = settingsClass.getMethod("httpEnabled");
                Class<?> cardClass = Class.forName("li.cil.oc.server.component.InternetCard");
                reqAllowedM = cardClass.getMethod("isRequestAllowed", settingsClass, InetAddress.class, String.class);
                try {
                    rulesM = settingsClass.getMethod("internetFilteringRules");
                    Class<?> ruleClass = Class.forName("li.cil.oc.util.InternetFilteringRule");
                    ruleStrM = ruleClass.getMethod("ruleString");
                    ruleInvM = ruleClass.getMethod("invalid");
                } catch (Throwable ignored) {
                    rulesM = null;
                    ruleStrM = null;
                    ruleInvM = null;
                }
            } catch (Throwable ignored) {
                getM = null;
                accessM = null;
                tcpM = null;
                httpM = null;
                reqAllowedM = null;
                rulesM = null;
                ruleStrM = null;
                ruleInvM = null;
            }
            this.settingsGetMethod = getM;
            this.internetAccessAllowedMethod = accessM;
            this.tcpEnabledMethod = tcpM;
            this.httpEnabledMethod = httpM;
            this.isRequestAllowedMethod = reqAllowedM;
            this.internetFilteringRulesMethod = rulesM;
            this.ruleStringMethod = ruleStrM;
            this.ruleInvalidMethod = ruleInvM;
        }

        private Object getSettings() {
            if (settingsGetMethod == null) {
                return null;
            }
            try {
                return settingsGetMethod.invoke(null);
            } catch (Throwable ignored) {
                return null;
            }
        }

        @Override
        public boolean isAvailable() {
            return getSettings() != null;
        }

        @Override
        public boolean isInternetAccessAllowed() {
            Object settings = getSettings();
            if (settings == null || internetAccessAllowedMethod == null) {
                return false;
            }
            try {
                Object res = internetAccessAllowedMethod.invoke(settings);
                return Boolean.TRUE.equals(res);
            } catch (Throwable ignored) {
                return false;
            }
        }

        @Override
        public boolean isTcpEnabled() {
            Object settings = getSettings();
            if (settings == null || tcpEnabledMethod == null) {
                return false;
            }
            try {
                Object res = tcpEnabledMethod.invoke(settings);
                return Boolean.TRUE.equals(res);
            } catch (Throwable ignored) {
                return false;
            }
        }

        @Override
        public boolean isHttpEnabled() {
            Object settings = getSettings();
            if (settings == null || httpEnabledMethod == null) {
                return false;
            }
            try {
                Object res = httpEnabledMethod.invoke(settings);
                return Boolean.TRUE.equals(res);
            } catch (Throwable ignored) {
                return false;
            }
        }

        @Override
        public boolean isRequestAllowed(InetAddress addr, String host) {
            if (addr == null) {
                return false;
            }
            Object settings = getSettings();
            if (settings == null || isRequestAllowedMethod == null) {
                return false;
            }
            try {
                String effectiveHost = (host != null && !host.isEmpty()) ? host : addr.getHostAddress();
                Object res = isRequestAllowedMethod.invoke(null, settings, addr, effectiveHost);
                return Boolean.TRUE.equals(res);
            } catch (Throwable ignored) {
                return false;
            }
        }

        @Override
        public boolean isDnsHostnameAllowed(String host) {
            if (host == null || host.isEmpty()) {
                return false;
            }
            Object settings = getSettings();
            if (settings == null) {
                return false;
            }
            if (internetFilteringRulesMethod != null && ruleStringMethod != null) {
                try {
                    Object rawRules = internetFilteringRulesMethod.invoke(settings);
                    if (rawRules instanceof Object[]) {
                        Object[] rules = (Object[]) rawRules;
                        String[] ruleStrings = new String[rules.length];
                        int count = 0;
                        for (int i = 0; i < rules.length; i++) {
                            Object rule = rules[i];
                            if (rule == null) {
                                continue;
                            }
                            if (ruleInvalidMethod != null && Boolean.TRUE.equals(ruleInvalidMethod.invoke(rule))) {
                                continue;
                            }
                            Object rs = ruleStringMethod.invoke(rule);
                            if (rs instanceof String) {
                                ruleStrings[count++] = (String) rs;
                            }
                        }
                        String[] effective = (count == ruleStrings.length) ? ruleStrings
                            : Arrays.copyOf(ruleStrings, count);
                        return evaluateDnsFilteringRules(effective, host);
                    }
                } catch (Throwable ignored) {
                    return false;
                }
            }
            return isRequestAllowed(DNS_PRECHECK_PROBE_IPV4, host);
        }
    }

    private static final ReflectionOcSettingsBridge DEFAULT_BRIDGE = new ReflectionOcSettingsBridge();

    private final Machine machine;
    private final OcSettingsBridge settingsBridge;
    private volatile Boolean probedTcpEnabled;
    private volatile Boolean probedHttpEnabled;

    public OcInternetAccessPolicy(Machine machine) {
        this(machine, DEFAULT_BRIDGE);
    }

    OcInternetAccessPolicy(Machine machine, OcSettingsBridge settingsBridge) {
        this.machine = machine;
        this.settingsBridge = settingsBridge != null ? settingsBridge : DEFAULT_BRIDGE;
    }

    /**
     * Returns whether an OpenComputers Internet Card ({@code "internet"} component)
     * is currently connected to {@code machine}'s network.
     */
    public static boolean hasInternetCard(Machine machine) {
        return findInternetComponentAddress(machine) != null;
    }

    /**
     * Returns the component UUID of the first attached OpenComputers {@code "internet"}
     * component, or {@code null} if none is installed.
     */
    public static String findInternetComponentAddress(Machine machine) {
        if (machine == null) {
            return null;
        }
        Map<String, String> components = machine.components();
        if (components == null) {
            return null;
        }
        synchronized (components) {
            for (Map.Entry<String, String> entry : components.entrySet()) {
                if (COMPONENT_TYPE_INTERNET.equals(entry.getValue())) {
                    return entry.getKey();
                }
            }
        }
        return null;
    }

    /**
     * Probes the attached OC {@code internet} component's {@code isTcpEnabled()} and
     * {@code isHttpEnabled()} callbacks on the synchronized server thread and caches the results.
     * Safe to invoke during Linux boot scanning; silently ignores errors.
     */
    public void probeInternetComponent() {
        String addr = findInternetComponentAddress(machine);
        if (addr == null) {
            probedTcpEnabled = Boolean.FALSE;
            probedHttpEnabled = Boolean.FALSE;
            return;
        }
        Boolean tcp = invokeBooleanCallback(addr, "isTcpEnabled");
        Boolean http = invokeBooleanCallback(addr, "isHttpEnabled");
        if (tcp != null) {
            probedTcpEnabled = tcp;
        }
        if (http != null) {
            probedHttpEnabled = http;
        }
    }

    private Boolean invokeBooleanCallback(String componentAddress, String method) {
        if (machine == null || componentAddress == null) {
            return null;
        }
        try {
            Object[] res = machine.invoke(componentAddress, method, new Object[0]);
            if (res != null && res.length > 0 && res[0] instanceof Boolean) {
                return (Boolean) res[0];
            }
        } catch (Throwable ignored) {
            // Component disconnected or not invocable on this thread.
        }
        return null;
    }

    /**
     * Returns whether RISC-V Linux networking should be enabled for this machine:
     * requires an installed Internet Card AND OpenComputers internet access enabled
     * (either TCP or HTTP allowed).
     */
    @Override
    public boolean isNetworkingEnabled() {
        if (!hasInternetCard(machine)) {
            return false;
        }
        if (settingsBridge.isAvailable()) {
            return settingsBridge.isInternetAccessAllowed()
                && (settingsBridge.isTcpEnabled() || settingsBridge.isHttpEnabled());
        }
        Boolean tcp = probedTcpEnabled;
        Boolean http = probedHttpEnabled;
        return Boolean.TRUE.equals(tcp) || Boolean.TRUE.equals(http);
    }

    /**
     * Static convenience check for wiring in {@code RiscVArchitecture}.
     */
    public static boolean isNetworkingEnabled(Machine machine) {
        return new OcInternetAccessPolicy(machine).isNetworkingEnabled();
    }

    private boolean effectiveTcpEnabled() {
        if (settingsBridge.isAvailable()) {
            return settingsBridge.isInternetAccessAllowed() && settingsBridge.isTcpEnabled();
        }
        return Boolean.TRUE.equals(probedTcpEnabled);
    }

    private boolean effectiveHttpEnabled() {
        if (settingsBridge.isAvailable()) {
            return settingsBridge.isInternetAccessAllowed() && settingsBridge.isHttpEnabled();
        }
        return Boolean.TRUE.equals(probedHttpEnabled);
    }

    private boolean checkAddressAllowed(InetAddress addr, String hostname) {
        if (addr == null) {
            return false;
        }
        if (settingsBridge.isAvailable()) {
            return settingsBridge.isRequestAllowed(addr, hostname);
        }
        // Safe offline fallback: never allow loopback, private LAN, link-local, or multicast.
        return isPublicUnicastAddress(addr);
    }

    @Override
    public boolean isTcpAllowed(InetAddress addr, int port) {
        return isTcpAllowed(addr, port, null);
    }

    @Override
    public boolean isTcpAllowed(InetAddress addr, int port, String hostname) {
        if (addr == null || port <= 0 || port > 65535) {
            return false;
        }
        if (!hasInternetCard(machine)) {
            return false;
        }
        boolean tcpAllowed = effectiveTcpEnabled();
        boolean httpOnlyPort = (port == 80 || port == 443) && effectiveHttpEnabled();
        if (!tcpAllowed && !httpOnlyPort) {
            return false;
        }
        return checkAddressAllowed(addr, hostname);
    }

    @Override
    public boolean isUdpAllowed(InetAddress addr, int port) {
        return isUdpAllowed(addr, port, null);
    }

    @Override
    public boolean isUdpAllowed(InetAddress addr, int port, String hostname) {
        if (addr == null || port <= 0 || port > 65535) {
            return false;
        }
        if (!hasInternetCard(machine)) {
            return false;
        }
        if (!effectiveTcpEnabled()) {
            return false;
        }
        return checkAddressAllowed(addr, hostname);
    }

    @Override
    public boolean isDnsAllowed(String hostname) {
        if (hostname == null) {
            return false;
        }
        String trimmed = hostname.trim();
        if (trimmed.isEmpty() || trimmed.length() > 253) {
            return false;
        }
        if (!isNetworkingEnabled()) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        while (lower.endsWith(".")) {
            lower = lower.substring(0, lower.length() - 1);
        }
        if (lower.isEmpty() || lower.startsWith(".")) {
            return false;
        }
        int labelLen = 0;
        boolean hasDot = false;
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            if (c == '.') {
                if (labelLen == 0 || labelLen > 63) {
                    return false;
                }
                hasDot = true;
                labelLen = 0;
                continue;
            }
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '_';
            if (!valid) {
                return false;
            }
            labelLen++;
        }
        if (labelLen == 0 || labelLen > 63) {
            return false;
        }
        // Reject single-label non-FQDN hostnames (only resolvable via host /etc/hosts or LAN search domains).
        if (!hasDot) {
            return false;
        }
        if ("localhost".equals(lower)) {
            return false;
        }
        for (int i = 0; i < PRIVATE_DNS_SUFFIXES.length; i++) {
            if (lower.endsWith(PRIVATE_DNS_SUFFIXES[i])) {
                return false;
            }
        }
        if (settingsBridge.isAvailable()) {
            return settingsBridge.isDnsHostnameAllowed(lower);
        }
        return true;
    }

    /**
     * Evaluates OpenComputers {@code internetFilteringRules} strings pre-resolution against a
     * normalized lowercase FQDN so domain allowlists/denylists block disallowed DNS queries before
     * any host {@link InetAddress#getAllByName(String)} lookup occurs.
     */
    static boolean evaluateDnsFilteringRules(String[] ruleStrings, String hostname) {
        if (ruleStrings == null || ruleStrings.length == 0 || hostname == null) {
            return false;
        }
        String lowerHost = hostname.trim()
            .toLowerCase(Locale.ROOT);
        while (lowerHost.endsWith(".")) {
            lowerHost = lowerHost.substring(0, lowerHost.length() - 1);
        }
        if (lowerHost.isEmpty()) {
            return false;
        }
        for (int i = 0; i < ruleStrings.length; i++) {
            String raw = ruleStrings[i];
            if (raw == null) {
                continue;
            }
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            String[] parts = trimmed.split("\\s+");
            String action = parts[0].toLowerCase(Locale.ROOT);
            if ("removeme".equals(action)) {
                continue;
            }
            boolean isAllow;
            if ("allow".equals(action)) {
                isAllow = true;
            } else if ("deny".equals(action)) {
                isAllow = false;
            } else {
                continue;
            }

            boolean hasDomainPred = false;
            boolean domainMatched = true;
            boolean hasSpecificIpPred = false;
            boolean hasFamilyPred = false;
            boolean hasDefaultPred = false;
            boolean unknownPred = false;

            for (int j = 1; j < parts.length; j++) {
                String tok = parts[j];
                int colon = tok.indexOf(':');
                String key = (colon >= 0 ? tok.substring(0, colon) : tok).toLowerCase(Locale.ROOT);
                if ("all".equals(key)) {
                    // Matches unconditionally.
                } else if ("default".equals(key)) {
                    hasDefaultPred = true;
                } else if ("private".equals(key) || "bogon".equals(key) || "ipv4-embedded-ipv6".equals(key)) {
                    hasSpecificIpPred = true;
                } else if ("ip".equals(key)) {
                    if (colon < 0 || colon + 1 >= tok.length()) {
                        unknownPred = true;
                        break;
                    }
                    hasSpecificIpPred = true;
                } else if ("ipv4".equals(key) || "ipv6".equals(key)) {
                    hasFamilyPred = true;
                } else if ("domain".equals(key)) {
                    if (colon < 0 || colon + 1 >= tok.length()) {
                        unknownPred = true;
                        break;
                    }
                    hasDomainPred = true;
                    String ruleDom = tok.substring(colon + 1)
                        .trim()
                        .toLowerCase(Locale.ROOT);
                    while (ruleDom.endsWith(".")) {
                        ruleDom = ruleDom.substring(0, ruleDom.length() - 1);
                    }
                    if (!lowerHost.equals(ruleDom)) {
                        domainMatched = false;
                    }
                } else {
                    unknownPred = true;
                    break;
                }
            }
            if (unknownPred) {
                continue;
            }

            if (!isAllow) {
                // In OC InternetFilteringRule, "deny default" never matches any address.
                if (hasDefaultPred) {
                    continue;
                }
                if (!hasSpecificIpPred && !hasFamilyPred && (!hasDomainPred || domainMatched)) {
                    return false;
                }
            } else {
                if (hasDomainPred) {
                    if (domainMatched) {
                        return true;
                    }
                } else if (hasDefaultPred || !hasSpecificIpPred) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public boolean isResolvedHostAllowed(InetAddress addr, String hostname) {
        if (addr == null || !isNetworkingEnabled()) {
            return false;
        }
        return checkAddressAllowed(addr, hostname);
    }

    @Override
    public boolean isIcmpAllowed(InetAddress addr, String hostname) {
        if (addr == null || !hasInternetCard(machine) || !isNetworkingEnabled()) {
            return false;
        }
        return checkAddressAllowed(addr, hostname);
    }

    /**
     * Returns {@code true} only for globally routable unicast IPv4/IPv6 addresses,
     * rejecting loopback, RFC 1918 private LAN, link-local, CGNAT, multicast, broadcast,
     * unspecified, and reserved ranges.
     */
    public static boolean isPublicUnicastAddress(InetAddress addr) {
        if (addr == null) {
            return false;
        }
        if (addr.isAnyLocalAddress() || addr.isLoopbackAddress()
            || addr.isLinkLocalAddress()
            || addr.isSiteLocalAddress()
            || addr.isMulticastAddress()) {
            return false;
        }
        if (addr instanceof Inet4Address) {
            byte[] b = addr.getAddress();
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            int b2 = b[2] & 0xFF;
            if (b0 == 0 || b0 == 10 || b0 == 127) {
                return false;
            }
            // 100.64.0.0/10 (RFC 6598 CGNAT)
            if (b0 == 100 && (b1 & 0xC0) == 64) {
                return false;
            }
            // 169.254.0.0/16 (link-local)
            if (b0 == 169 && b1 == 254) {
                return false;
            }
            // 172.16.0.0/12
            if (b0 == 172 && (b1 & 0xF0) == 16) {
                return false;
            }
            // 192.0.0.0/24, 192.0.2.0/24, 192.168.0.0/16
            if (b0 == 192 && ((b1 == 0 && (b2 == 0 || b2 == 2)) || b1 == 168)) {
                return false;
            }
            // 198.18.0.0/15 (benchmarking), 198.51.100.0/24, 203.0.113.0/24
            if (b0 == 198 && ((b1 & 0xFE) == 18 || (b1 == 51 && b2 == 100))) {
                return false;
            }
            if (b0 == 203 && b1 == 0 && b2 == 113) {
                return false;
            }
            // 224.0.0.0/4 (multicast) and 240.0.0.0/4 (reserved/broadcast)
            if (b0 >= 224) {
                return false;
            }
            return true;
        }
        if (addr instanceof Inet6Address) {
            byte[] b = addr.getAddress();
            if (b.length != 16) {
                return false;
            }
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            int w0 = (b0 << 8) | b1;
            int w1 = ((b[2] & 0xFF) << 8) | (b[3] & 0xFF);
            int w2 = ((b[4] & 0xFF) << 8) | (b[5] & 0xFF);
            int w3 = ((b[6] & 0xFF) << 8) | (b[7] & 0xFF);
            int w4 = ((b[8] & 0xFF) << 8) | (b[9] & 0xFF);
            int w5 = ((b[10] & 0xFF) << 8) | (b[11] & 0xFF);

            // fc00::/7 Unique Local Addresses (RFC 4193)
            if ((b0 & 0xFE) == 0xFC) {
                return false;
            }
            // fe80::/10 Link-Local, fec0::/10 Deprecated Site-Local, ff00::/8 Multicast
            if (b0 == 0xFF || (b0 == 0xFE && (b1 & 0x80) != 0)) {
                return false;
            }
            // ::/96 (deprecated IPv4-compatible, loopback ::1, unspecified ::),
            // ::ffff:0:0/96 (IPv4-mapped), and ::ffff:0:0:0/96 (IPv4-translated SIIT)
            if (w0 == 0 && w1 == 0
                && w2 == 0
                && w3 == 0
                && ((w4 == 0 && (w5 == 0 || w5 == 0xFFFF)) || (w4 == 0xFFFF && w5 == 0))) {
                return false;
            }
            // 64:ff9b::/96 (RFC 6052 Well-Known NAT64) & 64:ff9b:1::/48 (RFC 8215 Local-Use NAT64)
            if (w0 == 0x0064 && w1 == 0xFF9B && ((w2 == 0 && w3 == 0 && w4 == 0 && w5 == 0) || w2 == 0x0001)) {
                return false;
            }
            // 100::/64 Discard-Only (RFC 6666)
            if (w0 == 0x0100 && w1 == 0 && w2 == 0 && w3 == 0) {
                return false;
            }
            // 2001::/32 Teredo (RFC 4380), 2001:2::/48 Benchmarking, 2001:10::/28 ORCHID,
            // 2001:20::/28 ORCHIDv2, and 2001:db8::/32 Documentation (RFC 3849)
            if (w0 == 0x2001) {
                if (w1 == 0x0000 || (w1 == 0x0002 && w2 == 0)
                    || (w1 & 0xFFF0) == 0x0010
                    || (w1 & 0xFFF0) == 0x0020
                    || w1 == 0x0DB8) {
                    return false;
                }
            }
            // 2002::/16 6to4 (RFC 3056, embeds IPv4 in bytes 2..5)
            if (w0 == 0x2002) {
                return false;
            }
            // 3fff::/20 Documentation (RFC 9637)
            if (w0 == 0x3FFF && (w1 & 0xF000) == 0) {
                return false;
            }
            // Only IANA Global Unicast 2000::/3 is globally routable on the public Internet.
            return (b0 & 0xE0) == 0x20;
        }
        return false;
    }
}
