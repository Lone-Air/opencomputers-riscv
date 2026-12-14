package com.ocriscv.display;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.VirtioGfxChannelDevice;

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
 * OpenComputers managed environment for {@link ItemGraphicsAccelerator}, exposing component
 * {@code "riscv_gpu"} with live hardware telemetry, capability inspection, and runtime Turbo
 * streaming control.
 *
 * <p>
 * Strictly dedicated-server safe (zero client or LWJGL imports).
 */
public class GraphicsAcceleratorEnvironment extends ManagedEnvironment implements DeviceInfo {

    public static final String COMPONENT_NAME = "riscv_gpu";

    private static final String NBT_TURBO_MODE = "gfxTurboMode";

    private static final Map<String, String> DEVICE_INFO = buildDeviceInfo();

    private final EnvironmentHost host;
    private volatile boolean turboMode = true;
    private volatile GfxAccelDevice boundAccelerator;
    private volatile VirtioGfxChannelDevice boundChannel;
    private volatile IScreenT4Host boundScreenT4;
    private volatile List<IScreenT4Host> boundMirroredScreenT4s = Collections.emptyList();

    public GraphicsAcceleratorEnvironment(EnvironmentHost host) {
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
        info.put(DeviceAttribute.Class, DeviceClass.Display);
        info.put(DeviceAttribute.Description, "RISC-V Tier 3 2D Graphics Accelerator");
        info.put(DeviceAttribute.Vendor, "OpenComputers RISC-V");
        info.put(DeviceAttribute.Product, "OC-RV GFX-3000");
        info.put(DeviceAttribute.Version, "1.0");
        info.put(DeviceAttribute.Capacity, Integer.toString(16 * 1024 * 1024));
        info.put(DeviceAttribute.Width, Integer.toString(ScreenT4Buffer.MAX_WIDTH));
        info.put(DeviceAttribute.Clock, "20");
        return Collections.unmodifiableMap(info);
    }

    public EnvironmentHost getHost() {
        return host;
    }

    public boolean isTurboMode() {
        return turboMode;
    }

    /**
     * Dynamically resolves the live host of {@link #boundScreenT4}, transparently following
     * multiblock origin shifts and ignoring invalidated/disposed hosts.
     */
    private IScreenT4Host resolveLiveScreenT4() {
        IScreenT4Host screen = this.boundScreenT4;
        if (screen == null || screen.isHostInvalidOrUnloaded()) {
            return null;
        }
        IScreenT4Host orig = screen.resolveHost();
        if (orig != null && !orig.isHostInvalidOrUnloaded()) {
            if (orig != screen) {
                this.boundScreenT4 = orig;
            }
            return orig;
        }
        return screen;
    }

    public TileEntityScreenT4 getBoundScreenT4() {
        IScreenT4Host resolved = resolveLiveScreenT4();
        return (resolved instanceof TileEntityScreenT4) ? (TileEntityScreenT4) resolved : null;
    }

    public IScreenT4Host getBoundScreenT4Host() {
        return resolveLiveScreenT4();
    }

    private static List<IScreenT4Host> snapshotLiveMirrors(IScreenT4Host primary, List<IScreenT4Host> mirrors) {
        if (mirrors == null || mirrors.isEmpty()) {
            return Collections.emptyList();
        }
        List<IScreenT4Host> resolved = new ArrayList<IScreenT4Host>(mirrors.size());
        for (int i = 0; i < mirrors.size(); i++) {
            IScreenT4Host h = mirrors.get(i);
            if (h == null || h.isHostInvalidOrUnloaded()) {
                continue;
            }
            IScreenT4Host orig = h.resolveHost();
            if (orig == null || orig.isHostInvalidOrUnloaded() || orig == primary) {
                continue;
            }
            boolean dup = false;
            for (int j = 0; j < resolved.size(); j++) {
                if (resolved.get(j) == orig) {
                    dup = true;
                    break;
                }
            }
            if (!dup) {
                resolved.add(orig);
            }
        }
        return resolved.isEmpty() ? Collections.<IScreenT4Host>emptyList() : Collections.unmodifiableList(resolved);
    }

    public List<IScreenT4Host> getBoundMirroredScreenT4Hosts() {
        return this.boundMirroredScreenT4s;
    }

    public void setTurboModeInternal(boolean enabled) {
        this.turboMode = enabled;
        GfxAccelDevice accel = this.boundAccelerator;
        if (accel != null) {
            accel.setTurboMode(enabled);
        }
        IScreenT4Host screen = resolveLiveScreenT4();
        if (screen != null && !screen.isHostInvalidOrUnloaded()) {
            screen.setTurboStreamingEnabled(enabled);
        }
        List<IScreenT4Host> mirrors = this.boundMirroredScreenT4s;
        for (int i = 0; i < mirrors.size(); i++) {
            IScreenT4Host mirror = mirrors.get(i);
            if (mirror != null && !mirror.isHostInvalidOrUnloaded()) {
                IScreenT4Host orig = mirror.resolveHost();
                if (orig != null && !orig.isHostInvalidOrUnloaded()) {
                    orig.setTurboStreamingEnabled(enabled);
                }
            }
        }
    }

    public void bindRuntimeDevices(GfxAccelDevice accel, VirtioGfxChannelDevice channel, TileEntityScreenT4 screenT4) {
        bindRuntimeDevices(accel, channel, (IScreenT4Host) screenT4, Collections.<IScreenT4Host>emptyList());
    }

    public void bindRuntimeDevices(GfxAccelDevice accel, VirtioGfxChannelDevice channel, IScreenT4Host screenT4) {
        bindRuntimeDevices(accel, channel, screenT4, Collections.<IScreenT4Host>emptyList());
    }

    public void bindRuntimeDevices(GfxAccelDevice accel, VirtioGfxChannelDevice channel, IScreenT4Host screenT4,
        List<IScreenT4Host> mirroredScreens) {
        IScreenT4Host resolvedScreen = (screenT4 != null && !screenT4.isHostInvalidOrUnloaded()) ? screenT4.resolveHost()
            : null;
        List<IScreenT4Host> resolvedMirrors = snapshotLiveMirrors(resolvedScreen, mirroredScreens);
        this.boundAccelerator = accel;
        this.boundChannel = channel;
        this.boundScreenT4 = resolvedScreen;
        this.boundMirroredScreenT4s = resolvedMirrors;
        if (accel != null) {
            accel.setTurboMode(this.turboMode);
        }
        if (resolvedScreen != null && !resolvedScreen.isHostInvalidOrUnloaded()) {
            resolvedScreen.setTurboStreamingEnabled(this.turboMode);
        }
        for (int i = 0; i < resolvedMirrors.size(); i++) {
            IScreenT4Host mirror = resolvedMirrors.get(i);
            if (mirror != null && !mirror.isHostInvalidOrUnloaded()) {
                mirror.setTurboStreamingEnabled(this.turboMode);
            }
        }
    }

    public void updateBoundScreenT4Hosts(IScreenT4Host screenT4, List<IScreenT4Host> mirroredScreens) {
        IScreenT4Host resolvedScreen = (screenT4 != null && !screenT4.isHostInvalidOrUnloaded()) ? screenT4.resolveHost()
            : null;
        List<IScreenT4Host> resolvedMirrors = snapshotLiveMirrors(resolvedScreen, mirroredScreens);
        this.boundScreenT4 = resolvedScreen;
        this.boundMirroredScreenT4s = resolvedMirrors;
        if (resolvedScreen != null && !resolvedScreen.isHostInvalidOrUnloaded()) {
            resolvedScreen.setTurboStreamingEnabled(this.turboMode);
        }
        for (int i = 0; i < resolvedMirrors.size(); i++) {
            IScreenT4Host mirror = resolvedMirrors.get(i);
            if (mirror != null && !mirror.isHostInvalidOrUnloaded()) {
                mirror.setTurboStreamingEnabled(this.turboMode);
            }
        }
    }

    public void unbindRuntimeDevices() {
        IScreenT4Host prevScreen = resolveLiveScreenT4();
        List<IScreenT4Host> prevMirrors = this.boundMirroredScreenT4s;
        this.boundAccelerator = null;
        this.boundChannel = null;
        this.boundScreenT4 = null;
        this.boundMirroredScreenT4s = Collections.emptyList();
        if (prevScreen != null && !prevScreen.isHostInvalidOrUnloaded()) {
            prevScreen.setTurboStreamingEnabled(false);
        }
        for (int i = 0; i < prevMirrors.size(); i++) {
            IScreenT4Host mirror = prevMirrors.get(i);
            if (mirror != null && !mirror.isHostInvalidOrUnloaded()) {
                IScreenT4Host orig = mirror.resolveHost();
                if (orig != null && !orig.isHostInvalidOrUnloaded()) {
                    orig.setTurboStreamingEnabled(false);
                }
            }
        }
    }

    @Override
    public Map<String, String> getDeviceInfo() {
        return DEVICE_INFO;
    }

    @Override
    public void load(NBTTagCompound nbt) {
        super.load(nbt);
        if (nbt != null && nbt.hasKey(NBT_TURBO_MODE)) {
            setTurboModeInternal(nbt.getBoolean(NBT_TURBO_MODE));
        }
    }

    @Override
    public void save(NBTTagCompound nbt) {
        super.save(nbt);
        if (nbt != null) {
            nbt.setBoolean(NBT_TURBO_MODE, turboMode);
        }
    }

    @Callback(
        direct = true,
        doc = "function():table -- Returns live graphics accelerator telemetry and frame statistics.")
    public Object[] getStats(Context context, Arguments args) {
        Map<String, Object> stats = new LinkedHashMap<String, Object>();
        GfxAccelDevice accel = this.boundAccelerator;
        VirtioGfxChannelDevice chan = this.boundChannel;
        IScreenT4Host screen = resolveLiveScreenT4();
        stats.put("turboMode", Boolean.valueOf(this.turboMode));
        stats.put("active", Boolean.valueOf(accel != null && accel.hasPresentedFrame()));
        stats.put("framesPresented", Long.valueOf(accel != null ? accel.getFrameCount() : 0L));
        stats.put("drawOps", Long.valueOf(accel != null ? accel.getTotalDrawOps() : 0L));
        stats.put("tilesFlipped", Long.valueOf(accel != null ? accel.getTotalTilesFlipped() : 0L));
        stats.put("tilesSkipped", Long.valueOf(accel != null ? accel.getTotalTilesSkipped() : 0L));
        stats.put("cursorVisible", Boolean.valueOf(accel != null && accel.isCursorVisible()));
        stats.put("channelConnected", Boolean.valueOf(chan != null && chan.isGuestPortOpen()));
        stats.put("channelFrames", Long.valueOf(chan != null ? chan.getFramesReceived() : 0L));
        int w = (accel != null) ? accel.getWidth()
            : ((screen != null && !screen.isHostInvalidOrUnloaded()) ? screen.getBuffer()
                .getWidth() : ScreenT4Buffer.DEFAULT_WIDTH);
        int h = (accel != null) ? accel.getHeight()
            : ((screen != null && !screen.isHostInvalidOrUnloaded()) ? screen.getBuffer()
                .getHeight() : ScreenT4Buffer.DEFAULT_HEIGHT);
        stats.put("width", Integer.valueOf(w));
        stats.put("height", Integer.valueOf(h));
        return new Object[] { stats };
    }

    @Callback(direct = true, doc = "function():table -- Returns hardware capabilities and protocol endpoints.")
    public Object[] getCapabilities(Context context, Arguments args) {
        Map<String, Object> caps = new LinkedHashMap<String, Object>();
        caps.put("tier", Integer.valueOf(3));
        caps.put("turboStreaming", Boolean.TRUE);
        caps.put("hw2dAccel", Boolean.TRUE);
        caps.put("doubleBuffered", Boolean.TRUE);
        caps.put("alphaBlend", Boolean.TRUE);
        caps.put("hwCursor", Boolean.TRUE);
        caps.put("dmaBlit", Boolean.TRUE);
        caps.put("protocol", "OCG1");
        caps.put("mmioBase", Long.valueOf(GfxAccelDevice.BASE_ADDR));
        caps.put("mmioIrq", Integer.valueOf(GfxAccelDevice.IRQ_NUM));
        caps.put("channelBase", Long.valueOf(VirtioGfxChannelDevice.BASE_ADDR));
        caps.put("channelIrq", Integer.valueOf(VirtioGfxChannelDevice.IRQ_NUM));
        caps.put("channelPort", VirtioGfxChannelDevice.PORT_NAME);
        caps.put("maxWidth", Integer.valueOf(ScreenT4Buffer.MAX_WIDTH));
        caps.put("maxHeight", Integer.valueOf(ScreenT4Buffer.MAX_HEIGHT));
        caps.put("turboMaxPacketsGui", Integer.valueOf(TileEntityScreenT4.TURBO_LIVE_PACKETS_PER_TICK_GUI));
        caps.put("turboMaxPacketsIdle", Integer.valueOf(TileEntityScreenT4.TURBO_LIVE_PACKETS_PER_TICK_IDLE));
        caps.put("turboBatchHint", Integer.valueOf(TileEntityScreenT4.TURBO_TILES_PER_BATCH_HINT));
        return new Object[] { caps };
    }

    @Callback(direct = true, doc = "function(enabled:boolean):boolean -- Enables or disables Turbo T4 streaming mode.")
    public Object[] setTurboMode(Context context, Arguments args) {
        boolean enabled = args.checkBoolean(0);
        setTurboModeInternal(enabled);
        return new Object[] { Boolean.valueOf(this.turboMode) };
    }

    @Callback(
        direct = true,
        doc = "function():number, number -- Returns the current accelerated display resolution (width, height).")
    public Object[] getResolution(Context context, Arguments args) {
        GfxAccelDevice accel = this.boundAccelerator;
        if (accel != null) {
            return new Object[] { Integer.valueOf(accel.getWidth()), Integer.valueOf(accel.getHeight()) };
        }
        IScreenT4Host screen = resolveLiveScreenT4();
        if (screen != null && !screen.isHostInvalidOrUnloaded()) {
            ScreenT4Buffer buf = screen.getBuffer();
            return new Object[] { Integer.valueOf(buf.getWidth()), Integer.valueOf(buf.getHeight()) };
        }
        return new Object[] { Integer.valueOf(ScreenT4Buffer.DEFAULT_WIDTH),
            Integer.valueOf(ScreenT4Buffer.DEFAULT_HEIGHT) };
    }
}
