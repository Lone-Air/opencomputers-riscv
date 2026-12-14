package com.ocriscv.terminal;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.nbt.NBTTagString;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.world.World;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.display.IScreenT4Host;
import com.ocriscv.display.PacketScreenT4Clipboard;
import com.ocriscv.display.PacketScreenT4Control;
import com.ocriscv.display.PacketScreenT4Input;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.ScreenT4LocalBridge;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.platform.VirtioInputDevice;

import li.cil.oc.api.Network;
import li.cil.oc.api.component.RackBusConnectable;
import li.cil.oc.api.component.RackMountable;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.driver.DeviceInfo;
import li.cil.oc.api.internal.Rack;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.Analyzable;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.EnvironmentHost;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;
import li.cil.oc.api.util.Lifecycle;
import li.cil.oc.api.util.StateAware;

/**
 * Rack-mountable Smart Terminal Server ({@code ocriscv:smart_terminal_server}) providing a
 * virtual Tier 4 TrueColor Screen ({@code "screen_t4"}) and a virtual OpenComputers Keyboard
 * ({@code "keyboard"}) on the Rack's bus, matching OpenComputers' {@code TerminalServer} workflow
 * 1:1 while delivering full 24-bit TrueColor display, VirtIO-GPU, Graphics Accelerator, mouse,
 * keyboard, and clipboard streaming to up to {@value #MAX_BOUND_KEYS} paired handheld
 * {@link ItemSmartTerminal} devices.
 *
 * <p>
 * Strictly dedicated-server safe (zero {@code net.minecraft.client.*} or {@code org.lwjgl.*}
 * references).
 */
public class SmartTerminalServer
    implements RackMountable, EnvironmentHost, Analyzable, DeviceInfo, Lifecycle, IScreenT4Host {

    public static final String COMPONENT_NAME = TileEntityScreenT4.COMPONENT_NAME;
    public static final String KEYBOARD_COMPONENT_NAME = "keyboard";
    public static final int MAX_BOUND_KEYS = 4;

    public static final String NBT_NODE = "oc:node";
    public static final String NBT_KEYBOARD_NODE = "oc:keyboardNode";
    public static final String NBT_SERVER_UUID = "stServerUuid";
    public static final String NBT_KEYS = "stKeys";
    public static final String NBT_RANGE = "stRange";
    public static final String NBT_WIDTH = "t4Width";
    public static final String NBT_HEIGHT = "t4Height";
    public static final String NBT_MODE = "t4Mode";

    public static final String DATA_SERVER_UUID = "stServerUuid";
    public static final String DATA_BOUND_COUNT = "stBoundCount";
    public static final String DATA_ACTIVE_VIEWERS = "stActiveViewers";
    public static final String DATA_WORKING = "stWorking";

    private static final int MAX_CLIPBOARD_RATE_BUCKETS = 64;
    private static final Map<String, String> DEVICE_INFO = buildDeviceInfo();

    /**
     * Lightweight virtual OpenComputers {@code "keyboard"} component automatically connected to
     * this {@link SmartTerminalServer}'s Rack bus node so RISC-V Server blades see both
     * {@code "screen_t4"} and {@code "keyboard"} with a single Rack bus wire.
     */
    public static final class VirtualKeyboardEnvironment implements Environment, DeviceInfo {

        private static final Map<String, String> KBD_INFO = buildKeyboardDeviceInfo();
        private volatile Component node;

        private static Map<String, String> buildKeyboardDeviceInfo() {
            Map<String, String> info = new LinkedHashMap<String, String>();
            info.put(DeviceAttribute.Class, DeviceClass.Input);
            info.put(DeviceAttribute.Description, "Smart Terminal Virtual Keyboard");
            info.put(DeviceAttribute.Vendor, "OpenComputers RISC-V");
            info.put(DeviceAttribute.Product, "OC-RV Smart Terminal KBD");
            info.put(DeviceAttribute.Version, "1.0");
            return Collections.unmodifiableMap(info);
        }

        void setNode(Component node) {
            this.node = node;
        }

        @Override
        public Node node() {
            return node;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}

        @Override
        public Map<String, String> getDeviceInfo() {
            return KBD_INFO;
        }
    }

    private static final class ClipboardRateBucket {

        double tokens;
        long lastNanos;

        ClipboardRateBucket(double tokens, long lastNanos) {
            this.tokens = tokens;
            this.lastNanos = lastNanos;
        }
    }

    private final Rack rack;
    private final int initialSlot;
    private final Component screenNode;
    private final VirtualKeyboardEnvironment keyboardEnv;
    private final Component keyboardNode;

    private final Object keysLock = new Object();
    private final List<String> bindingKeys = new ArrayList<String>(MAX_BOUND_KEYS);
    private final Object bufferLock = new Object();
    private final Object clipboardLock = new Object();
    private final Map<UUID, ClipboardRateBucket> clipboardRateBuckets = new HashMap<UUID, ClipboardRateBucket>();
    private final boolean[] serverHeldKeys = new boolean[256];

    private volatile UUID serverUuid = UUID.randomUUID();
    private volatile double range = OcRiscVConfig.getSmartTerminalRangeClamped();
    private volatile ScreenT4Buffer buffer;
    private volatile boolean disposed;
    private volatile boolean registeredInManager;

    private volatile TileEntityScreenT4.InputListener inputListener;
    private volatile boolean turboStreamingEnabled;
    private volatile boolean clientVmActive;
    private volatile boolean clientPixelModeActive;
    private volatile String lastWriterNodeAddress;
    private volatile ScreenT4DirectSwapchain directSwapchain;
    private volatile boolean directNeedsBufferSync;
    private volatile boolean lastReportedWorking;
    private volatile int lastReportedBoundCount = -1;
    private volatile boolean remoteNetworkViewersPresent;

    public SmartTerminalServer(Rack rack, int slot) {
        this(rack, slot, null, null);
    }

    /**
     * Package-private constructor allowing headless unit tests to inject custom/mock OC
     * {@link Component} nodes without bootstrapping full FML OpenComputers static state.
     */
    SmartTerminalServer(Rack rack, int slot, Component customScreenNode, Component customKeyboardNode) {
        this.rack = rack;
        this.initialSlot = slot;
        this.keyboardEnv = new VirtualKeyboardEnvironment();

        if (customScreenNode != null) {
            this.screenNode = customScreenNode;
        } else {
            Builder.NodeBuilder screenBuilder = Network.newNode(this, Visibility.Network);
            this.screenNode = (screenBuilder != null) ? screenBuilder.withComponent(COMPONENT_NAME)
                .create() : null;
        }

        if (customKeyboardNode != null) {
            this.keyboardNode = customKeyboardNode;
        } else {
            Builder.NodeBuilder kbdBuilder = Network.newNode(this.keyboardEnv, Visibility.Network);
            this.keyboardNode = (kbdBuilder != null) ? kbdBuilder.withComponent(KEYBOARD_COMPONENT_NAME)
                .create() : null;
        }
        this.keyboardEnv.setNode(this.keyboardNode);

        if (!isRemote()) {
            this.buffer = new ScreenT4Buffer(ScreenT4Buffer.DEFAULT_WIDTH, ScreenT4Buffer.DEFAULT_HEIGHT);
        }
    }

    private static Map<String, String> buildDeviceInfo() {
        Map<String, String> info = new LinkedHashMap<String, String>();
        info.put(DeviceAttribute.Class, DeviceClass.Display);
        info.put(DeviceAttribute.Description, "Smart Terminal Server (Tier 4 TrueColor)");
        info.put(DeviceAttribute.Vendor, "OpenComputers RISC-V");
        info.put(DeviceAttribute.Product, "OC-RV Smart Terminal Server");
        info.put(DeviceAttribute.Version, "1.0");
        info.put(DeviceAttribute.Capacity, Integer.toString(MAX_BOUND_KEYS));
        info.put(DeviceAttribute.Width, Integer.toString(ScreenT4Buffer.MAX_WIDTH));
        return Collections.unmodifiableMap(info);
    }

    // -------------------------------------------------------------------------
    // Identity, Range, Slot & Key Management
    // -------------------------------------------------------------------------

    public Rack getRack() {
        return rack;
    }

    public int getResolvedSlot() {
        if (rack != null) {
            int idx = rack.indexOfMountable(this);
            if (idx >= 0) {
                return idx;
            }
        }
        return initialSlot;
    }

    public UUID getServerUuid() {
        return serverUuid;
    }

    public Component getKeyboardNode() {
        return keyboardNode;
    }

    public VirtualKeyboardEnvironment getKeyboardEnvironment() {
        return keyboardEnv;
    }

    public double getRange() {
        return range;
    }

    public double setRangeInternal(double requested) {
        double clamped = clampRange(requested);
        if (this.range != clamped) {
            this.range = clamped;
            markChanged();
        }
        return clamped;
    }

    public static double clampRange(double raw) {
        if (Double.isNaN(raw) || Double.isInfinite(raw)) {
            return OcRiscVConfig.getSmartTerminalRangeClamped();
        }
        if (raw < OcRiscVConfig.MIN_SMART_TERMINAL_RANGE) {
            return OcRiscVConfig.MIN_SMART_TERMINAL_RANGE;
        }
        if (raw > OcRiscVConfig.MAX_SMART_TERMINAL_RANGE) {
            return OcRiscVConfig.MAX_SMART_TERMINAL_RANGE;
        }
        return raw;
    }

    public int getBoundCountInternal() {
        synchronized (keysLock) {
            return bindingKeys.size();
        }
    }

    public List<String> getBindingKeysSnapshot() {
        synchronized (keysLock) {
            return new ArrayList<String>(bindingKeys);
        }
    }

    public boolean isValidBindingKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        synchronized (keysLock) {
            return bindingKeys.contains(key);
        }
    }

    /**
     * Registers a new unique binding key in FIFO order (evicting the oldest key if already at
     * {@link #MAX_BOUND_KEYS}) and removes {@code previousKeyForSameTerminal} first if present.
     */
    public String issueBindingKey(String previousKeyForSameTerminal) {
        String newKey = UUID.randomUUID()
            .toString();
        List<String> evicted = null;
        synchronized (keysLock) {
            if (previousKeyForSameTerminal != null && !previousKeyForSameTerminal.isEmpty()) {
                bindingKeys.remove(previousKeyForSameTerminal);
            }
            while (bindingKeys.size() >= MAX_BOUND_KEYS) {
                String removed = bindingKeys.remove(0);
                if (evicted == null) {
                    evicted = new ArrayList<String>(1);
                }
                evicted.add(removed);
            }
            bindingKeys.add(newKey);
        }
        if (evicted != null) {
            UUID id = this.serverUuid;
            for (int i = 0; i < evicted.size(); i++) {
                SmartTerminalManager.onBindingKeyEvicted(id, evicted.get(i));
            }
        }
        notifyRackSlotChanged();
        return newKey;
    }

    public int getDimId() {
        World w = world();
        return (w != null && w.provider != null) ? w.provider.dimensionId : 0;
    }

    public boolean isRemote() {
        World w = world();
        return w != null && w.isRemote;
    }

    public boolean isWithinWirelessRange(int playerDim, double px, double py, double pz) {
        if (isHostInvalidOrUnloaded() || playerDim != getDimId()) {
            return false;
        }
        double maxR = getRange();
        if (Double.isNaN(maxR) || maxR <= 0.0D) {
            return false;
        }
        double dx = px - xPosition();
        double dy = py - yPosition();
        double dz = pz - zPosition();
        return (dx * dx + dy * dy + dz * dz) <= (maxR * maxR);
    }

    public double getDistanceSqTo(double px, double py, double pz) {
        double dx = px - xPosition();
        double dy = py - yPosition();
        double dz = pz - zPosition();
        return dx * dx + dy * dy + dz * dz;
    }

    private void ensureRegistered() {
        if (!disposed && !isRemote()) {
            if (!registeredInManager) {
                registeredInManager = true;
                SmartTerminalManager.registerServer(this);
            }
        }
    }

    public void disposeServer() {
        disposed = true;
        registeredInManager = false;
        SmartTerminalManager.unregisterServer(this);
        unregisterDirectSwapchain();
        if (keyboardNode != null) {
            keyboardNode.remove();
        }
        Arrays.fill(serverHeldKeys, false);
        synchronized (clipboardLock) {
            clipboardRateBuckets.clear();
        }
        inputListener = null;
        lastWriterNodeAddress = null;
    }

    void notifyRackSlotChanged() {
        if (rack != null && !isRemote()) {
            int slot = getResolvedSlot();
            if (slot >= 0) {
                rack.markChanged(slot);
            }
            rack.markChanged();
        }
    }

    // -------------------------------------------------------------------------
    // EnvironmentHost
    // -------------------------------------------------------------------------

    @Override
    public World world() {
        return (rack != null) ? rack.world() : null;
    }

    @Override
    public double xPosition() {
        return (rack != null) ? rack.xPosition() : 0.5D;
    }

    @Override
    public double yPosition() {
        return (rack != null) ? rack.yPosition() : 0.5D;
    }

    @Override
    public double zPosition() {
        return (rack != null) ? rack.zPosition() : 0.5D;
    }

    @Override
    public void markChanged() {
        if (rack != null) {
            rack.markChanged();
        }
    }

    // -------------------------------------------------------------------------
    // RackMountable, StateAware, Analyzable, DeviceInfo, Lifecycle
    // -------------------------------------------------------------------------

    @Override
    public Node node() {
        return screenNode;
    }

    @Override
    public void onConnect(Node node) {
        if (node == this.screenNode && this.screenNode != null) {
            this.disposed = false;
            if (this.keyboardNode != null) {
                this.screenNode.connect(this.keyboardNode);
            }
            ensureRegistered();
        }
    }

    @Override
    public void onDisconnect(Node node) {
        if (node == this.screenNode) {
            // Match OC TerminalServer: rewiring a Rack bus calls onDisconnect followed by
            // onConnect on the new bus. Detach the virtual keyboard node cleanly without
            // permanently disposing the mountable (actual unmount/unload triggers Lifecycle
            // Disposing/Disposed -> disposeServer()).
            if (this.keyboardNode != null) {
                this.keyboardNode.remove();
            }
        }
    }

    @Override
    public void onMessage(Message message) {
        if (message == null || !"computer.stopped".equals(message.name())) {
            return;
        }
        if (this.inputListener != null) {
            return;
        }
        Node sender = message.source();
        String senderAddr = (sender != null) ? sender.address() : null;
        String writerAddr = this.lastWriterNodeAddress;
        if (senderAddr != null && senderAddr.equals(writerAddr)) {
            this.lastWriterNodeAddress = null;
            deactivateDirectSwapchain();
            getBuffer().clear(0x000000);
        }
    }

    @Override
    public void onLifecycleStateChange(LifecycleState state) {
        if (isRemote() || state == null) {
            return;
        }
        if (state == LifecycleState.Initialized) {
            disposed = false;
            ensureRegistered();
        } else if (state == LifecycleState.Disposing || state == LifecycleState.Disposed) {
            disposeServer();
        }
    }

    @Override
    public boolean canUpdate() {
        return !isRemote();
    }

    @Override
    public void update() {
        if (isRemote() || disposed) {
            return;
        }
        ensureRegistered();
        boolean working = SmartTerminalManager.hasActiveSessionForServer(this.serverUuid);
        int boundCount = getBoundCountInternal();
        if (working != this.lastReportedWorking || boundCount != this.lastReportedBoundCount) {
            this.lastReportedWorking = working;
            this.lastReportedBoundCount = boundCount;
            notifyRackSlotChanged();
        }
        if (this.directNeedsBufferSync) {
            this.directNeedsBufferSync = false;
            ScreenT4DirectSwapchain sc = getDirectSwapchain();
            if (sc != null && sc.isActive()) {
                getBuffer().publishDirtyBandToDirectSwapchain(sc, false);
            }
        }
    }

    @Override
    public NBTTagCompound getData() {
        if (!isRemote() && this.screenNode != null && this.screenNode.address() == null) {
            Network.joinNewNetwork(this.screenNode);
        }
        NBTTagCompound data = new NBTTagCompound();
        data.setString(DATA_SERVER_UUID, this.serverUuid.toString());
        data.setInteger(DATA_BOUND_COUNT, getBoundCountInternal());
        int activeViewers = SmartTerminalManager.getActiveViewerCountForServer(this.serverUuid);
        data.setInteger(DATA_ACTIVE_VIEWERS, activeViewers);
        data.setBoolean(DATA_WORKING, activeViewers > 0);
        return data;
    }

    @Override
    public int getConnectableCount() {
        return 0;
    }

    @Override
    public RackBusConnectable getConnectableAt(int index) {
        return null;
    }

    @Override
    public boolean onActivate(EntityPlayer player, float hitX, float hitY) {
        if (player == null) {
            return false;
        }
        ItemStack held = player.getHeldItem();
        if (!ItemSmartTerminal.isSmartTerminal(held)) {
            return false;
        }
        if (isRemote()) {
            return true;
        }
        ensureRegistered();

        String prevKey = null;
        if (ItemSmartTerminal.getBindMode(held) == ItemSmartTerminal.BIND_MODE_RACK_SERVER) {
            UUID prevServer = ItemSmartTerminal.getTargetUuid(held);
            if (this.serverUuid.equals(prevServer)) {
                prevKey = ItemSmartTerminal.getBindingKey(held);
            }
        }
        String newKey = issueBindingKey(prevKey);

        int bx = (int) Math.floor(xPosition());
        int by = (int) Math.floor(yPosition());
        int bz = (int) Math.floor(zPosition());
        int dim = getDimId();
        int slot = getResolvedSlot();
        String label = (slot >= 0) ? ("Rack (" + bx + ", " + by + ", " + bz + ") #" + (slot + 1))
            : ("Rack (" + bx + ", " + by + ", " + bz + ")");

        ItemSmartTerminal.bindToRackServer(held, this.serverUuid, newKey, dim, bx, by, bz, label);
        if (player.inventory != null) {
            player.inventory.markDirty();
        }
        if (player.inventoryContainer != null) {
            player.inventoryContainer.detectAndSendChanges();
        }
        World w = world();
        if (w != null) {
            w.playSoundAtEntity(player, "random.orb", 0.5F, 1.35F);
        }
        try {
            player.addChatMessage(new ChatComponentTranslation("chat.ocriscv.smart_terminal.paired", label));
        } catch (Throwable ignored) {
            // Headless unit-test fake player safety.
        }
        return true;
    }

    @Override
    public EnumSet<State> getCurrentState() {
        if (!disposed && SmartTerminalManager.hasActiveSessionForServer(this.serverUuid)) {
            return EnumSet.of(State.IsWorking);
        }
        return EnumSet.noneOf(State.class);
    }

    @Override
    public Node[] onAnalyze(EntityPlayer player, int side, float hitX, float hitY, float hitZ) {
        if (screenNode != null && keyboardNode != null) {
            return new Node[] { screenNode, keyboardNode };
        }
        if (screenNode != null) {
            return new Node[] { screenNode };
        }
        if (keyboardNode != null) {
            return new Node[] { keyboardNode };
        }
        return new Node[0];
    }

    @Override
    public Map<String, String> getDeviceInfo() {
        return DEVICE_INFO;
    }

    // -------------------------------------------------------------------------
    // NBT Persistence
    // -------------------------------------------------------------------------

    @Override
    public void load(NBTTagCompound nbt) {
        if (nbt == null) {
            return;
        }
        if (!isRemote()) {
            if (screenNode != null && nbt.hasKey(NBT_NODE, 10)) {
                screenNode.load(nbt.getCompoundTag(NBT_NODE));
            }
            if (keyboardNode != null && nbt.hasKey(NBT_KEYBOARD_NODE, 10)) {
                keyboardNode.load(nbt.getCompoundTag(NBT_KEYBOARD_NODE));
            }
        }
        if (nbt.hasKey(NBT_SERVER_UUID)) {
            String rawUuid = nbt.getString(NBT_SERVER_UUID);
            if (rawUuid != null && !rawUuid.isEmpty()) {
                try {
                    UUID loaded = UUID.fromString(rawUuid);
                    UUID old = this.serverUuid;
                    if (!loaded.equals(old)) {
                        if (registeredInManager) {
                            SmartTerminalManager.unregisterServer(this);
                            unregisterDirectSwapchain();
                        }
                        this.serverUuid = loaded;
                        if (registeredInManager && !disposed && !isRemote()) {
                            SmartTerminalManager.registerServer(this);
                        }
                    }
                } catch (IllegalArgumentException ignored) {
                    // Keep generated UUID if corrupted NBT.
                }
            }
        }
        synchronized (keysLock) {
            bindingKeys.clear();
            if (nbt.hasKey(NBT_KEYS, 9)) {
                NBTTagList list = nbt.getTagList(NBT_KEYS, 8);
                int count = Math.min(list.tagCount(), MAX_BOUND_KEYS);
                for (int i = 0; i < count; i++) {
                    String k = list.getStringTagAt(i);
                    if (k != null && !k.isEmpty() && !bindingKeys.contains(k)) {
                        bindingKeys.add(k);
                    }
                }
            }
        }
        if (nbt.hasKey(NBT_RANGE)) {
            this.range = clampRange(nbt.getDouble(NBT_RANGE));
        }
        if (!isRemote()) {
            ScreenT4Buffer buf = getBuffer();
            int w = nbt.hasKey(NBT_WIDTH) ? nbt.getInteger(NBT_WIDTH) : ScreenT4Buffer.DEFAULT_WIDTH;
            int h = nbt.hasKey(NBT_HEIGHT) ? nbt.getInteger(NBT_HEIGHT) : ScreenT4Buffer.DEFAULT_HEIGHT;
            if (ScreenT4Buffer.isValidResolution(w, h)) {
                buf.setResolution(w, h);
            }
            if (nbt.hasKey(NBT_MODE)) {
                buf.setDisplayMode(nbt.getInteger(NBT_MODE));
            }
        }
    }

    @Override
    public void save(NBTTagCompound nbt) {
        if (nbt == null) {
            return;
        }
        if (screenNode != null) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            screenNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }
        if (keyboardNode != null) {
            NBTTagCompound kbdTag = new NBTTagCompound();
            keyboardNode.save(kbdTag);
            nbt.setTag(NBT_KEYBOARD_NODE, kbdTag);
        }
        nbt.setString(NBT_SERVER_UUID, this.serverUuid.toString());
        NBTTagList keyList = new NBTTagList();
        synchronized (keysLock) {
            for (int i = 0; i < bindingKeys.size(); i++) {
                keyList.appendTag(new NBTTagString(bindingKeys.get(i)));
            }
        }
        nbt.setTag(NBT_KEYS, keyList);
        nbt.setDouble(NBT_RANGE, this.range);
        ScreenT4Buffer buf = this.buffer;
        if (buf != null) {
            nbt.setInteger(NBT_WIDTH, buf.getWidth());
            nbt.setInteger(NBT_HEIGHT, buf.getHeight());
            nbt.setInteger(NBT_MODE, buf.getDisplayMode());
        }
    }

    // -------------------------------------------------------------------------
    // IScreenT4Host Implementation
    // -------------------------------------------------------------------------

    @Override
    public IScreenT4Host resolveHost() {
        return this;
    }

    @Override
    public boolean isHostInvalidOrUnloaded() {
        if (disposed || rack == null) {
            return true;
        }
        if (rack instanceof TileEntity) {
            TileEntity te = (TileEntity) rack;
            if (te.isInvalid() || rack.indexOfMountable(this) < 0) {
                return true;
            }
        }
        return false;
    }

    @Override
    public ScreenT4Buffer getBuffer() {
        ScreenT4Buffer b = this.buffer;
        if (b == null) {
            synchronized (bufferLock) {
                b = this.buffer;
                if (b == null) {
                    b = new ScreenT4Buffer(ScreenT4Buffer.DEFAULT_WIDTH, ScreenT4Buffer.DEFAULT_HEIGHT);
                    this.buffer = b;
                }
            }
        }
        return b;
    }

    @Override
    public void setInputListener(TileEntityScreenT4.InputListener listener) {
        this.inputListener = listener;
        if (listener != null) {
            this.lastWriterNodeAddress = null;
            this.clientVmActive = true;
        } else {
            Arrays.fill(this.serverHeldKeys, false);
            this.clientVmActive = false;
            this.clientPixelModeActive = false;
        }
    }

    @Override
    public TileEntityScreenT4.InputListener getInputListener() {
        return inputListener;
    }

    @Override
    public void setClientDisplayState(boolean vmActive, boolean pixelModeActive) {
        this.clientVmActive = vmActive;
        this.clientPixelModeActive = pixelModeActive;
    }

    @Override
    public boolean isClientVmActive() {
        return clientVmActive || inputListener != null;
    }

    @Override
    public boolean isClientPixelModeActive() {
        return clientPixelModeActive;
    }

    @Override
    public void setTurboStreamingEnabled(boolean enabled) {
        this.turboStreamingEnabled = enabled;
    }

    @Override
    public boolean isTurboStreamingEnabled() {
        return turboStreamingEnabled;
    }

    protected boolean isIntegratedServerSingleplayer() {
        Boolean override = SmartTerminalManager.getIntegratedSingleplayerOverrideForTest();
        if (override != null) {
            return override.booleanValue();
        }
        try {
            MinecraftServer srv = MinecraftServer.getServer();
            return srv != null && !srv.isDedicatedServer();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    public ScreenT4DirectSwapchain getDirectSwapchain() {
        if (isRemote() || disposed || !isIntegratedServerSingleplayer()) {
            return null;
        }
        if (OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer) {
            ScreenT4DirectSwapchain existing = this.directSwapchain;
            if (existing != null && existing.isActive()) {
                existing.deactivate();
            }
            return null;
        }
        ScreenT4DirectSwapchain sc = this.directSwapchain;
        if (sc != null) {
            return sc;
        }
        sc = ScreenT4LocalBridge.getOrCreateByUuid(this.serverUuid);
        this.directSwapchain = sc;
        return sc;
    }

    @Override
    public boolean isDirectSwapchainActive() {
        ScreenT4DirectSwapchain sc = this.directSwapchain;
        return sc != null && sc.isActive() && !OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer;
    }

    @Override
    public void deactivateDirectSwapchain() {
        ScreenT4DirectSwapchain sc = this.directSwapchain;
        if (sc != null) {
            sc.deactivate();
        }
    }

    private void unregisterDirectSwapchain() {
        ScreenT4DirectSwapchain sc = this.directSwapchain;
        this.directSwapchain = null;
        if (sc != null) {
            sc.deactivate();
        }
        ScreenT4LocalBridge.removeByUuid(this.serverUuid);
    }

    private void markDirectBufferSyncIfActive() {
        ScreenT4DirectSwapchain sc = this.directSwapchain;
        if (sc != null && sc.isActive()) {
            this.directNeedsBufferSync = true;
        }
    }

    @Override
    public boolean hasRemoteNetworkViewers() {
        return remoteNetworkViewersPresent || SmartTerminalManager.hasRemoteNetworkSessionForServer(this.serverUuid);
    }

    void setRemoteNetworkViewersPresent(boolean present) {
        this.remoteNetworkViewersPresent = present;
    }

    @Override
    public boolean hasKeyboard() {
        return !disposed;
    }

    @Override
    public List<String> getAttachedKeyboardAddresses() {
        if (keyboardNode != null && keyboardNode.address() != null && !keyboardNode.address()
            .isEmpty()) {
            return Collections.singletonList(keyboardNode.address());
        }
        return Collections.emptyList();
    }

    @Override
    public boolean isAutoResolution() {
        return false;
    }

    @Override
    public String getDisplayHostTitle() {
        int bx = (int) Math.floor(xPosition());
        int by = (int) Math.floor(yPosition());
        int bz = (int) Math.floor(zPosition());
        int slot = getResolvedSlot();
        if (slot >= 0) {
            return "Smart Terminal #" + (slot + 1) + " (" + bx + ", " + by + ", " + bz + ")";
        }
        return "Smart Terminal (" + bx + ", " + by + ", " + bz + ")";
    }

    // -------------------------------------------------------------------------
    // Remote Input, Control & Clipboard Routing
    // -------------------------------------------------------------------------

    @Override
    public void handleRemoteTerminalControl(EntityPlayerMP player, byte action, int arg0, int arg1) {
        if (isRemote() || disposed) {
            return;
        }
        ScreenT4Buffer buf = getBuffer();
        if (action == PacketScreenT4Control.ACTION_SET_MODE) {
            if (arg0 == ScreenT4Buffer.MODE_AUTO || arg0 == ScreenT4Buffer.MODE_TEXT
                || arg0 == ScreenT4Buffer.MODE_PIXEL) {
                buf.setDisplayMode(arg0);
                markChanged();
            }
        } else if (action == PacketScreenT4Control.ACTION_SET_RESOLUTION) {
            if (ScreenT4Buffer.isValidResolution(arg0, arg1)) {
                boolean changed = (buf.getWidth() != arg0 || buf.getHeight() != arg1);
                buf.setResolution(arg0, arg1);
                if (changed) {
                    emitScreenResizedSignal(arg0, arg1);
                }
                markDirectBufferSyncIfActive();
                markChanged();
            }
        }
    }

    private void emitScreenResizedSignal(int newWidth, int newHeight) {
        if (!isRemote() && screenNode != null && screenNode.network() != null) {
            screenNode.sendToReachable(
                "computer.signal",
                "screen_resized",
                screenNode.address(),
                Integer.valueOf(newWidth),
                Integer.valueOf(newHeight));
        }
    }

    @Override
    public void handleRemoteTerminalInput(EntityPlayerMP player, byte eventType, int arg0, int arg1, char typedChar,
        byte modifiers) {
        if (isRemote() || disposed) {
            return;
        }
        UUID playerId = (player != null) ? player.getUniqueID() : null;
        String playerName = (player != null) ? player.getCommandSenderName() : "SmartTerminal";

        if (eventType == PacketScreenT4Input.TYPE_GUI_OPEN) {
            return;
        }
        if (eventType == PacketScreenT4Input.TYPE_GUI_CLOSE) {
            Arrays.fill(this.serverHeldKeys, false);
            TileEntityScreenT4.InputListener listener = this.inputListener;
            if (listener instanceof TileEntityScreenT4.GuiLifecycleInputListener) {
                ((TileEntityScreenT4.GuiLifecycleInputListener) listener).onGuiClosed(playerId);
            }
            return;
        }
        if (eventType == PacketScreenT4Input.TYPE_RELEASE_ALL) {
            Arrays.fill(this.serverHeldKeys, false);
            TileEntityScreenT4.InputListener listener = this.inputListener;
            if (listener instanceof TileEntityScreenT4.InputReleaseListener) {
                ((TileEntityScreenT4.InputReleaseListener) listener).onReleaseAllInputs(playerId);
            } else if (listener instanceof TileEntityScreenT4.GuiLifecycleInputListener) {
                ((TileEntityScreenT4.GuiLifecycleInputListener) listener).onGuiClosed(playerId);
            }
            return;
        }

        ScreenT4Buffer buf = getBuffer();
        int fbWidth = buf.getWidth();
        int fbHeight = buf.getHeight();
        TileEntityScreenT4.InputListener listener = this.inputListener;

        if (eventType == PacketScreenT4Input.TYPE_KEY_DOWN || eventType == PacketScreenT4Input.TYPE_KEY_UP) {
            boolean pressed = (eventType == PacketScreenT4Input.TYPE_KEY_DOWN);
            int lwjglKey = arg0 & 0xFF;
            int linuxKey = VirtioInputDevice.lwjglToLinuxKey(lwjglKey);
            int mods = modifiers & 0xFF;
            if (lwjglKey > 0 && lwjglKey < serverHeldKeys.length) {
                serverHeldKeys[lwjglKey] = pressed;
            }
            if (listener != null) {
                listener.onKeyEvent(lwjglKey, linuxKey, typedChar, pressed, mods);
            } else if (screenNode != null && screenNode.network() != null) {
                String kbdAddr = (keyboardNode != null && keyboardNode.address() != null) ? keyboardNode.address()
                    : screenNode.address();
                screenNode.sendToReachable(
                    "computer.signal",
                    pressed ? "key_down" : "key_up",
                    kbdAddr,
                    Integer.valueOf((int) typedChar),
                    Integer.valueOf(lwjglKey),
                    playerName);
            }
            return;
        }

        int px = Math.max(0, Math.min(fbWidth - 1, arg0));
        int py = Math.max(0, Math.min(fbHeight - 1, arg1));

        if (eventType == PacketScreenT4Input.TYPE_MOUSE_MOVE) {
            int heldBtnPlusOne = modifiers & 0x0F;
            int heldButton = (heldBtnPlusOne >= 1 && heldBtnPlusOne <= 5) ? (heldBtnPlusOne - 1) : -1;
            int keyMods = (modifiers >>> PacketScreenT4Input.MOUSE_KEY_MODS_SHIFT)
                & PacketScreenT4Input.MOUSE_KEY_MODS_MASK;
            if (listener != null) {
                listener.onMouseMove(px, py, fbWidth, fbHeight, heldButton, keyMods);
            } else if (screenNode != null && screenNode.network() != null && heldButton >= 0) {
                screenNode.sendToReachable(
                    "computer.signal",
                    "drag",
                    screenNode.address(),
                    Integer.valueOf(px),
                    Integer.valueOf(py),
                    Integer.valueOf(heldButton),
                    playerName);
            }
        } else if (eventType == PacketScreenT4Input.TYPE_MOUSE_DOWN || eventType == PacketScreenT4Input.TYPE_MOUSE_UP) {
            boolean pressed = (eventType == PacketScreenT4Input.TYPE_MOUSE_DOWN);
            int button = modifiers & 0x0F;
            int keyMods = (modifiers >>> PacketScreenT4Input.MOUSE_KEY_MODS_SHIFT)
                & PacketScreenT4Input.MOUSE_KEY_MODS_MASK;
            if (button > 4) {
                return;
            }
            if (listener != null) {
                listener.onMouseButton(button, pressed, px, py, fbWidth, fbHeight, keyMods);
            } else if (screenNode != null && screenNode.network() != null) {
                screenNode.sendToReachable(
                    "computer.signal",
                    pressed ? "touch" : "drop",
                    screenNode.address(),
                    Integer.valueOf(px),
                    Integer.valueOf(py),
                    Integer.valueOf(button),
                    playerName);
            }
        } else if (eventType == PacketScreenT4Input.TYPE_MOUSE_SCROLL) {
            int delta = modifiers;
            int keyMods = typedChar & PacketScreenT4Input.MOUSE_KEY_MODS_MASK;
            if (listener != null) {
                listener.onMouseScroll(delta, px, py, fbWidth, fbHeight, keyMods);
            } else if (screenNode != null && screenNode.network() != null) {
                screenNode.sendToReachable(
                    "computer.signal",
                    "scroll",
                    screenNode.address(),
                    Integer.valueOf(px),
                    Integer.valueOf(py),
                    Integer.valueOf(delta),
                    playerName);
            }
        }
    }

    private boolean tryConsumeClipboardQuota(UUID playerId, int utf8Bytes, long nowNanos) {
        if (playerId == null || utf8Bytes <= 0 || utf8Bytes > TileEntityScreenT4.CLIPBOARD_RATE_BURST_BYTES) {
            return false;
        }
        synchronized (clipboardLock) {
            ClipboardRateBucket bucket = clipboardRateBuckets.get(playerId);
            if (bucket == null) {
                if (clipboardRateBuckets.size() >= MAX_CLIPBOARD_RATE_BUCKETS) {
                    UUID oldestKey = null;
                    long oldestNanos = Long.MAX_VALUE;
                    for (Map.Entry<UUID, ClipboardRateBucket> entry : clipboardRateBuckets.entrySet()) {
                        if (entry.getValue().lastNanos < oldestNanos) {
                            oldestNanos = entry.getValue().lastNanos;
                            oldestKey = entry.getKey();
                        }
                    }
                    if (oldestKey != null) {
                        clipboardRateBuckets.remove(oldestKey);
                    }
                }
                bucket = new ClipboardRateBucket(TileEntityScreenT4.CLIPBOARD_RATE_BURST_BYTES, nowNanos);
                clipboardRateBuckets.put(playerId, bucket);
            } else {
                long elapsedNanos = nowNanos - bucket.lastNanos;
                if (elapsedNanos > 0L) {
                    double refill = (elapsedNanos * (double) TileEntityScreenT4.CLIPBOARD_RATE_REFILL_BYTES_PER_SEC)
                        / 1_000_000_000.0D;
                    bucket.tokens = Math.min(TileEntityScreenT4.CLIPBOARD_RATE_BURST_BYTES, bucket.tokens + refill);
                    bucket.lastNanos = nowNanos;
                } else if (elapsedNanos < 0L) {
                    bucket.lastNanos = nowNanos;
                }
            }
            if (bucket.tokens < utf8Bytes) {
                return false;
            }
            bucket.tokens -= utf8Bytes;
            return true;
        }
    }

    @Override
    public void handleRemoteTerminalClipboard(EntityPlayerMP player, String text, boolean start, boolean end) {
        if (isRemote() || disposed || text == null || text.isEmpty()) {
            return;
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length == 0 || utf8.length > PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES) {
            return;
        }
        UUID playerId = (player != null) ? player.getUniqueID() : null;
        if (playerId != null && !tryConsumeClipboardQuota(playerId, utf8.length, System.nanoTime())) {
            return;
        }
        String playerName = (player != null) ? player.getCommandSenderName() : "SmartTerminal";
        TileEntityScreenT4.InputListener listener = this.inputListener;
        if (listener instanceof TileEntityScreenT4.ClipboardInputListener) {
            ((TileEntityScreenT4.ClipboardInputListener) listener).onClipboard(text, playerName, start, end);
        } else if (listener == null && screenNode != null && screenNode.network() != null) {
            String kbdAddr = (keyboardNode != null && keyboardNode.address() != null) ? keyboardNode.address()
                : screenNode.address();
            screenNode.sendToReachable(
                "computer.signal",
                "clipboard",
                kbdAddr,
                PacketScreenT4Clipboard.normalizeLf(text),
                playerName);
        }
    }

    private void recordWriter(Context context) {
        if (context == null) {
            return;
        }
        Node callerNode = context.node();
        if (callerNode != null) {
            String addr = callerNode.address();
            if (addr != null && !addr.isEmpty()) {
                this.lastWriterNodeAddress = addr;
            }
        }
    }

    // -------------------------------------------------------------------------
    // OpenComputers Component Callbacks ("screen_t4" + Smart Terminal Server)
    // -------------------------------------------------------------------------

    @Callback(direct = true, doc = "function():number -- Returns wireless terminal range in blocks.")
    public Object[] getRange(Context context, Arguments args) {
        return new Object[] { Double.valueOf(this.range) };
    }

    @Callback(
        direct = false,
        doc = "function(blocks:number):number -- Sets wireless terminal range in [8, 256] blocks.")
    public Object[] setRange(Context context, Arguments args) {
        double updated = setRangeInternal(args.checkDouble(0));
        return new Object[] { Double.valueOf(updated) };
    }

    @Callback(
        direct = true,
        doc = "function():number -- Returns the number of Smart Terminals currently bound to this server (0..4).")
    public Object[] getBoundCount(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(getBoundCountInternal()) };
    }

    @Callback(direct = true, doc = "function():number, number -- Returns the pixel resolution (width, height).")
    public Object[] getResolution(Context context, Arguments args) {
        ScreenT4Buffer buf = getBuffer();
        return new Object[] { Integer.valueOf(buf.getWidth()), Integer.valueOf(buf.getHeight()) };
    }

    @Callback(
        direct = false,
        doc = "function(width:number, height:number):boolean[, string] -- Sets pixel resolution (64..1920 x 64..1200).")
    public Object[] setResolution(Context context, Arguments args) {
        int w = args.checkInteger(0);
        int h = args.checkInteger(1);
        if (!ScreenT4Buffer.isValidResolution(w, h)) {
            return new Object[] { Boolean.FALSE, "resolution out of bounds (64..1920 x 64..1200)" };
        }
        ScreenT4Buffer buf = getBuffer();
        boolean changed = (buf.getWidth() != w || buf.getHeight() != h);
        buf.setResolution(w, h);
        if (changed) {
            emitScreenResizedSignal(w, h);
        }
        markDirectBufferSyncIfActive();
        markChanged();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(direct = true, doc = "function():number -- Returns color depth in bits per pixel (24-bit TrueColor).")
    public Object[] getDepth(Context context, Arguments args) {
        return new Object[] { Integer.valueOf(24) };
    }

    @Callback(direct = true, doc = "function():string -- Returns current display mode ('auto', 'text', or 'pixel').")
    public Object[] getMode(Context context, Arguments args) {
        return new Object[] { ScreenT4Buffer.modeToString(getBuffer().getDisplayMode()) };
    }

    @Callback(
        direct = false,
        doc = "function(mode:string):boolean[, string] -- Sets display mode ('auto', 'text', or 'pixel').")
    public Object[] setMode(Context context, Arguments args) {
        String modeStr = args.checkString(0);
        int parsed = ScreenT4Buffer.parseMode(modeStr);
        if (parsed < 0) {
            return new Object[] { Boolean.FALSE, "invalid mode (expected 'auto', 'text', or 'pixel')" };
        }
        getBuffer().setDisplayMode(parsed);
        markChanged();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 4096,
        doc = "function(x:number, y:number, rgb24:number):boolean -- Sets pixel at 0-based (x, y) to 24-bit RGB color.")
    public Object[] setPixel(Context context, Arguments args) {
        int x = args.checkInteger(0);
        int y = args.checkInteger(1);
        int rgb24 = args.checkInteger(2);
        recordWriter(context);
        getBuffer().setPixel(x, y, rgb24);
        markDirectBufferSyncIfActive();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 4096,
        doc = "function(x:number, y:number):number -- Gets 24-bit RGB color of pixel at 0-based (x, y).")
    public Object[] getPixel(Context context, Arguments args) {
        int x = args.checkInteger(0);
        int y = args.checkInteger(1);
        return new Object[] { Integer.valueOf(getBuffer().getPixel(x, y)) };
    }

    @Callback(
        direct = true,
        limit = 512,
        doc = "function(x:number, y:number, w:number, h:number, rgb24:number):boolean -- Fills a rectangle with 24-bit RGB color.")
    public Object[] fillRect(Context context, Arguments args) {
        int x = args.checkInteger(0);
        int y = args.checkInteger(1);
        int w = args.checkInteger(2);
        int h = args.checkInteger(3);
        int rgb24 = args.checkInteger(4);
        recordWriter(context);
        getBuffer().fillRect(x, y, w, h, rgb24);
        markDirectBufferSyncIfActive();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 64,
        doc = "function(x:number, y:number, w:number, h:number, rgb24Bytes:string):boolean[, string] -- Blits packed 24-bit RGB bytes into rectangle.")
    public Object[] blit(Context context, Arguments args) {
        int x = args.checkInteger(0);
        int y = args.checkInteger(1);
        int w = args.checkInteger(2);
        int h = args.checkInteger(3);
        byte[] data = args.checkByteArray(4);
        if (w <= 0 || h <= 0) {
            return new Object[] { Boolean.FALSE, "invalid blit dimensions" };
        }
        long expected = (long) w * (long) h * 3L;
        if (data == null || data.length < expected) {
            return new Object[] { Boolean.FALSE, "rgb24 data shorter than w*h*3 bytes" };
        }
        recordWriter(context);
        getBuffer().blitRgb24(x, y, w, h, data);
        markDirectBufferSyncIfActive();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 256,
        doc = "function(sx:number, sy:number, w:number, h:number, dx:number, dy:number):boolean -- Copies a pixel rectangle within the framebuffer.")
    public Object[] copyRect(Context context, Arguments args) {
        int sx = args.checkInteger(0);
        int sy = args.checkInteger(1);
        int w = args.checkInteger(2);
        int h = args.checkInteger(3);
        int dx = args.checkInteger(4);
        int dy = args.checkInteger(5);
        recordWriter(context);
        getBuffer().copyRect(sx, sy, w, h, dx, dy);
        markDirectBufferSyncIfActive();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 64,
        doc = "function([rgb24:number]):boolean -- Clears the entire screen to the specified 24-bit RGB color (default black).")
    public Object[] clear(Context context, Arguments args) {
        int rgb24 = args.optInteger(0, 0x000000);
        recordWriter(context);
        getBuffer().clear(rgb24);
        markDirectBufferSyncIfActive();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        limit = 512,
        doc = "function(col:number, row:number, text:string[, fgRgb24:number[, bgRgb24:number]]):boolean -- Renders TrueColor 8x16 text at 0-based (col, row).")
    public Object[] setText(Context context, Arguments args) {
        int col = args.checkInteger(0);
        int row = args.checkInteger(1);
        String text = args.checkString(2);
        int fg = args.optInteger(3, 0xFFFFFF);
        int bg = args.optInteger(4, 0x000000);
        recordWriter(context);
        getBuffer().renderTextString(col, row, text, fg, bg);
        markDirectBufferSyncIfActive();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        doc = "function():number, number -- Returns the 8x16 character grid resolution (columns, rows).")
    public Object[] getTextResolution(Context context, Arguments args) {
        ScreenT4Buffer buf = getBuffer();
        return new Object[] { Integer.valueOf(buf.getTextColumns()), Integer.valueOf(buf.getTextRows()) };
    }

    @Callback(
        direct = true,
        doc = "function():table -- Returns the list of OpenComputers keyboard addresses attached to this server.")
    public Object[] getKeyboards(Context context, Arguments args) {
        List<String> keyboards = getAttachedKeyboardAddresses();
        return new Object[] { keyboards.toArray(new String[keyboards.size()]) };
    }
}
