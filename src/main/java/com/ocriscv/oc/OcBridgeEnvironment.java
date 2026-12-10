package com.ocriscv.oc;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import com.ocriscv.platform.VirtioOcBridgeDevice;

import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.driver.DeviceInfo;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.Visibility;
import li.cil.oc.api.prefab.ManagedEnvironment;

/**
 * OpenComputers managed environment for {@link ItemOcBridgeCard}, exposing component
 * {@code "oc_bridge"} with connection status and live RPC telemetry callbacks.
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class OcBridgeEnvironment extends ManagedEnvironment implements DeviceInfo {

    public static final String COMPONENT_NAME = "oc_bridge";

    private static final Map<String, String> DEVICE_INFO = buildDeviceInfo();

    private final EnvironmentHost host;
    private volatile VirtioOcBridgeDevice boundBridge;

    public OcBridgeEnvironment(EnvironmentHost host) {
        this.host = host;
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            setNode(
                builder.withComponent(COMPONENT_NAME)
                    .create());
        }
    }

    private static Map<String, String> buildDeviceInfo() {
        Map<String, String> info = new LinkedHashMap<String, String>();
        info.put(DeviceAttribute.Class, DeviceClass.Bridge);
        info.put(DeviceAttribute.Description, "RISC-V OpenComputers World Bridge Card");
        info.put(DeviceAttribute.Vendor, "OpenComputers RISC-V");
        info.put(DeviceAttribute.Product, "OC-RV Bridge-2000");
        info.put(DeviceAttribute.Version, "1.0");
        info.put(DeviceAttribute.Clock, "20");
        return Collections.unmodifiableMap(info);
    }

    public EnvironmentHost getHost() {
        return host;
    }

    public void bindRuntimeDevice(VirtioOcBridgeDevice bridge) {
        this.boundBridge = bridge;
    }

    public void unbindRuntimeDevice() {
        this.boundBridge = null;
    }

    public VirtioOcBridgeDevice getBoundBridge() {
        return boundBridge;
    }

    @Override
    public Map<String, String> getDeviceInfo() {
        return DEVICE_INFO;
    }

    @Callback(
        direct = true,
        doc = "function():boolean -- Returns true if a Linux userspace client currently has the org.ocriscv.bridge channel open.")
    public Object[] isConnected(Context context, Arguments args) {
        VirtioOcBridgeDevice bridge = this.boundBridge;
        return new Object[] { Boolean.valueOf(bridge != null && bridge.isGuestPortOpen()) };
    }

    @Callback(
        direct = true,
        doc = "function():table -- Returns live OC World Bridge RPC, queue, signal, and userdata handle telemetry.")
    public Object[] getCallStats(Context context, Arguments args) {
        Map<String, Object> stats = new LinkedHashMap<String, Object>();
        VirtioOcBridgeDevice bridge = this.boundBridge;
        stats.put("connected", Boolean.valueOf(bridge != null && bridge.isGuestPortOpen()));
        stats.put("portReady", Boolean.valueOf(bridge != null && bridge.isPortReady()));
        stats.put("protocol", "OCB1");
        stats.put("portName", VirtioOcBridgeDevice.PORT_NAME);
        stats.put("mmioBase", Long.valueOf(VirtioOcBridgeDevice.BASE_ADDR));
        stats.put("irq", Integer.valueOf(VirtioOcBridgeDevice.IRQ_NUM));
        stats.put("requestsTotal", Long.valueOf(bridge != null ? bridge.getRequestsTotal() : 0L));
        stats.put("directCalls", Long.valueOf(bridge != null ? bridge.getDirectCalls() : 0L));
        stats.put("serverThreadCalls", Long.valueOf(bridge != null ? bridge.getServerThreadCalls() : 0L));
        stats.put("limitRetries", Long.valueOf(bridge != null ? bridge.getLimitRetries() : 0L));
        stats.put("errorsTotal", Long.valueOf(bridge != null ? bridge.getErrorsTotal() : 0L));
        stats.put("pendingServerCalls", Integer.valueOf(bridge != null ? bridge.getPendingServerCallCount() : 0));
        stats.put("signalsQueued", Integer.valueOf(bridge != null ? bridge.getQueuedSignalCount() : 0));
        stats.put("signalsDropped", Long.valueOf(bridge != null ? bridge.getSignalsDropped() : 0L));
        stats.put("signalsPushedAsync", Long.valueOf(bridge != null ? bridge.getSignalsPushedAsync() : 0L));
        stats.put("subscribed", Boolean.valueOf(bridge != null && bridge.isSignalSubscribed()));
        stats.put("activeValueHandles", Integer.valueOf(bridge != null ? bridge.getActiveValueHandleCount() : 0));
        return new Object[] { stats };
    }
}
