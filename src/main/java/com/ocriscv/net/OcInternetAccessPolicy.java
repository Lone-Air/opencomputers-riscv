package com.ocriscv.net;

import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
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

    /**
     * Abstraction over OpenComputers global internet settings for clean reflection and testing.
     */
    interface OcSettingsBridge {

        boolean isAvailable();

        boolean isInternetAccessAllowed();

        boolean isTcpEnabled();

        boolean isHttpEnabled();

        boolean isRequestAllowed(InetAddress addr, String host);
    }

    private static final class ReflectionOcSettingsBridge implements OcSettingsBridge {

        private final Method settingsGetMethod;
        private final Method internetAccessAllowedMethod;
        private final Method tcpEnabledMethod;
        private final Method httpEnabledMethod;
        private final Method isRequestAllowedMethod;

        ReflectionOcSettingsBridge() {
            Method getM = null;
            Method accessM = null;
            Method tcpM = null;
            Method httpM = null;
            Method reqAllowedM = null;
            try {
                Class<?> settingsClass = Class.forName("li.cil.oc.Settings");
                getM = settingsClass.getMethod("get");
                accessM = settingsClass.getMethod("internetAccessAllowed");
                tcpM = settingsClass.getMethod("tcpEnabled");
                httpM = settingsClass.getMethod("httpEnabled");
                Class<?> cardClass = Class.forName("li.cil.oc.server.component.InternetCard");
                reqAllowedM = cardClass.getMethod("isRequestAllowed", settingsClass, InetAddress.class, String.class);
            } catch (Throwable ignored) {
                getM = null;
                accessM = null;
                tcpM = null;
                httpM = null;
                reqAllowedM = null;
            }
            this.settingsGetMethod = getM;
            this.internetAccessAllowedMethod = accessM;
            this.tcpEnabledMethod = tcpM;
            this.httpEnabledMethod = httpM;
            this.isRequestAllowedMethod = reqAllowedM;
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
        if (lower.isEmpty()) {
            return false;
        }
        for (int i = 0; i < lower.length(); i++) {
            char c = lower.charAt(i);
            boolean valid = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-' || c == '.' || c == '_';
            if (!valid) {
                return false;
            }
        }
        if ("localhost".equals(lower) || lower.endsWith(".localhost") || lower.endsWith(".local")) {
            return false;
        }
        return true;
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
            int b0 = b[0] & 0xFF;
            // fc00::/7 Unique Local Addresses
            if ((b0 & 0xFE) == 0xFC) {
                return false;
            }
            return true;
        }
        return false;
    }
}
