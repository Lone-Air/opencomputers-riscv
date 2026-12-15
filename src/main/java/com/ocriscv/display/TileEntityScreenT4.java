package com.ocriscv.display;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;

import net.minecraft.block.Block;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EntityPlayerMP;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.NetworkManager;
import net.minecraft.network.Packet;
import net.minecraft.network.play.server.S35PacketUpdateTileEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.world.World;
import net.minecraftforge.common.util.ForgeDirection;

import com.ocriscv.CommonProxy;
import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.oc.OcConsoleBridge;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioInputDevice;

import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;
import li.cil.oc.api.Network;
import li.cil.oc.api.detail.Builder;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.SidedEnvironment;
import li.cil.oc.api.network.Visibility;

/**
 * TileEntity for {@link BlockScreenT4}, providing a 24-bit TrueColor pixel framebuffer display
 * connected to OpenComputers networks as component {@code "screen_t4"} with OpenComputers-style
 * rectangular multiblock merging/splitting (up to {@code 8x6} configurable) across all 12
 * orientations.
 *
 * <p>
 * Only the bottom-left {@code origin} block of a multiblock allocates a {@link ScreenT4Buffer} and
 * exposes {@link Visibility#Network} on its OpenComputers {@link Component}; slave blocks keep
 * their {@link Node} in the network graph (so cables attach anywhere) with {@link Visibility#None}
 * and hold zero pixel arrays.
 */
public class TileEntityScreenT4 extends TileEntity implements Environment, SidedEnvironment, IScreenT4Host {

    public static final String COMPONENT_NAME = "screen_t4";

    private static final String NBT_NODE = "oc:node";
    private static final String NBT_WIDTH = "t4Width";
    private static final String NBT_HEIGHT = "t4Height";
    private static final String NBT_MODE = "t4Mode";
    private static final String NBT_AUTO_RES = "t4AutoRes";
    private static final String NBT_PITCH = "t4Pitch";
    private static final String NBT_YAW = "t4Yaw";
    private static final String NBT_MB_WIDTH = "t4MbW";
    private static final String NBT_MB_HEIGHT = "t4MbH";
    private static final String NBT_IS_ORIGIN = "t4IsOrigin";
    private static final String NBT_VM_ACTIVE = "t4VmActive";
    private static final String NBT_PIXEL_ACTIVE = "t4PixelActive";

    /**
     * In-world live view radius squared (64 blocks, aligned with {@link PacketScreenT4SyncRequest#MAX_SYNC_DIST_SQ}).
     */
    public static final double VIEW_RANGE_SQ = PacketScreenT4SyncRequest.MAX_SYNC_DIST_SQ;
    /** Client-side timeout (ms) before retrying an unacknowledged initial full-sync request. */
    public static final long CLIENT_SYNC_RETRY_MS = 2000L;
    /** Maximum dirty-tile delta packets broadcast per server tick (idle / GUI open). */
    public static final int MAX_LIVE_PACKETS_PER_TICK_IDLE = 2;
    public static final int MAX_LIVE_PACKETS_PER_TICK_GUI = 4;
    /** Turbo-mode live delta packet budgets unlocked by the Tier 3 Graphics Accelerator Card. */
    public static final int TURBO_LIVE_PACKETS_PER_TICK_IDLE = 6;
    public static final int TURBO_LIVE_PACKETS_PER_TICK_GUI = 12;
    /** Maximum progressive full-sync packets sent per server tick (idle / GUI open). */
    private static final int MAX_SYNC_PACKETS_PER_TICK_IDLE = 2;
    private static final int MAX_SYNC_PACKETS_PER_TICK_GUI = 4;
    /** Maximum tiles attempted per packet before streaming packer stops cleanly &lt;= 24 KiB. */
    public static final int TILES_PER_BATCH_HINT = 64;
    public static final int TURBO_TILES_PER_BATCH_HINT = 128;
    /** Dirty tile backlog threshold activating adaptive RGB565 fast-motion mode in Turbo streaming. */
    public static final int TURBO_FAST_MOTION_DIRTY_THRESHOLD = 512;
    /** Minimum ticks between consecutive full-sync restarts per player (same resolution). */
    private static final long FULL_SYNC_COOLDOWN_TICKS = 20L;
    /**
     * Grace window (in server ticks) granted to newly arriving networked clients before falling
     * back to legacy {@link PacketScreenT4Tile}, giving modern Stream V3 clients time to deliver
     * their initial {@link PacketScreenT4StreamAck} without receiving torn partial tile slices.
     */
    public static final long LEGACY_FALLBACK_GRACE_TICKS = 20L;
    /** Per-player token-bucket burst capacity for clipboard paste (64 KiB). */
    public static final int CLIPBOARD_RATE_BURST_BYTES = 64 * 1024;
    /** Per-player token-bucket sustained refill rate for clipboard paste (32 KiB/s). */
    public static final int CLIPBOARD_RATE_REFILL_BYTES_PER_SEC = 32 * 1024;
    /** Maximum tracked player UUID buckets on an origin screen before oldest-entry eviction. */
    private static final int MAX_CLIPBOARD_RATE_BUCKETS = 64;
    /**
     * Maximum lead above {@link #streamEpochCounter} honored from a client-supplied Stream V3
     * {@code ackEpoch} (prevents crafted ACKs from inflating the shared epoch counter near
     * {@link Integer#MAX_VALUE} and forcing wrap-around for other viewers).
     */
    private static final long MAX_ACK_EPOCH_LEAD = 65536L;

    /**
     * Host-side listener receiving validated keyboard and pixel-accurate mouse events from players
     * interacting with this Tier 4 screen.
     */
    public interface InputListener {

        void onKeyEvent(int lwjglKeyCode, int linuxKeyCode, char typedChar, boolean pressed, int modifiers);

        void onMouseMove(int px, int py, int screenWidth, int screenHeight, int heldButton, int keyMods);

        void onMouseButton(int button, boolean pressed, int px, int py, int screenWidth, int screenHeight, int keyMods);

        void onMouseScroll(int delta, int px, int py, int screenWidth, int screenHeight, int keyMods);
    }

    /**
     * Optional extended {@link InputListener} receiving GUI close/disconnect notifications so host
     * input backends can release any held keys cleanly.
     */
    public interface GuiLifecycleInputListener extends InputListener {

        void onGuiClosed(UUID playerId);
    }

    /**
     * Optional extended {@link InputListener} receiving explicit release-all notifications (e.g.,
     * exiting VM input capture or window focus loss) so host input backends release all held keys
     * and mouse buttons cleanly.
     */
    public interface InputReleaseListener extends InputListener {

        void onReleaseAllInputs(UUID playerId);
    }

    /**
     * Optional extended {@link InputListener} receiving validated clipboard paste chunks from
     * players interacting with this Tier 4 screen.
     */
    public interface ClipboardInputListener extends InputListener {

        void onClipboard(String text, String playerName, boolean start, boolean end);
    }

    private static final class ClipboardRateBucket {

        double tokens;
        long lastNanos;

        ClipboardRateBucket(double tokens, long lastNanos) {
            this.tokens = tokens;
            this.lastNanos = lastNanos;
        }
    }

    private static final class PendingControl {

        final EntityPlayerMP player;
        final byte action;
        final int arg0;
        final int arg1;

        PendingControl(EntityPlayerMP player, byte action, int arg0, int arg1) {
            this.player = player;
            this.action = action;
            this.arg0 = arg0;
            this.arg1 = arg1;
        }
    }

    private static final class PlayerSyncCursor {

        int[] tileOrder;
        int nextIndex;
        int resolutionGen;

        PlayerSyncCursor(int totalTiles, int resolutionGen) {
            this.tileOrder = new int[totalTiles];
            for (int i = 0; i < totalTiles; i++) {
                this.tileOrder[i] = i;
            }
            this.nextIndex = 0;
            this.resolutionGen = resolutionGen;
        }
    }

    private final Component screenNode;
    private Visibility effectiveVisibility = Visibility.Network;

    // Allocated ONLY on origin; null on slave blocks (zero wasted slave VRAM).
    private volatile ScreenT4Buffer buffer;

    // Multiblock topology state (origin = bottom-left (0, 0) in (right, up) screen plane).
    private final Object topologyLock = new Object();
    private volatile TileEntityScreenT4 origin = this;
    private volatile int mbWidth = 1;
    private volatile int mbHeight = 1;
    private volatile int localX = 0;
    private volatile int localY = 0;
    private final Set<TileEntityScreenT4> screens = new HashSet<TileEntityScreenT4>();
    private volatile int orientationMeta = BlockScreenT4.DEFAULT_FACING;
    private volatile boolean orientationLoadedFromNbt;
    private volatile boolean shouldCheckMultiBlock = true;
    private volatile boolean pendingMultiBlockUpdate;
    private volatile Thread lastServerTickThread;
    private boolean autoResolution = true;
    private transient boolean breaking;
    private volatile boolean chunkUnloaded;

    private boolean addedToNetwork;
    /** Dedicated leaf lock guarding Netty-thread vs server-tick concurrent access to player sync/GUI maps. */
    private final Object syncStateLock = new Object();
    private final Set<UUID> guiOpenPlayers = new HashSet<UUID>();
    private final Set<UUID> remoteTerminalViewers = new HashSet<UUID>();
    private final Set<UUID> activeViewers = new HashSet<UUID>();
    private final Set<UUID> knownSyncedViewers = new HashSet<UUID>();
    private final Map<UUID, PlayerSyncCursor> fullSyncQueues = new HashMap<UUID, PlayerSyncCursor>();
    private final Map<UUID, Long> lastFullSyncTick = new HashMap<UUID, Long>();
    private final Map<UUID, Integer> lastFullSyncResGen = new HashMap<UUID, Integer>();
    private final Map<UUID, Long> viewerFirstSeenTick = new HashMap<UUID, Long>();
    private final Map<UUID, ScreenT4ClientStream> clientStreams = new HashMap<UUID, ScreenT4ClientStream>();
    private int streamEpochCounter = 1;
    private long[] streamDirtyScratch;
    private final Map<UUID, ClipboardRateBucket> clipboardRateBuckets = new HashMap<UUID, ClipboardRateBucket>();
    private final ConcurrentLinkedQueue<PendingControl> pendingControls = new ConcurrentLinkedQueue<PendingControl>();

    // Optional singleplayer same-JVM direct triple-buffered swapchain (null on dedicated servers or slaves)
    private volatile ScreenT4DirectSwapchain directSwapchain;
    private volatile boolean directNeedsBufferSync;
    private volatile boolean remoteNetworkViewersPresent;

    // Optional host attachments (used by RiscVArchitecture)
    private volatile InputListener inputListener;
    private volatile VirtioInputDevice attachedVirtioInput;
    private volatile Uart16550Device attachedUart;
    private volatile boolean turboStreamingEnabled;
    private volatile String lastWriterNodeAddress;
    private final boolean[] serverHeldKeys = new boolean[256];

    // Synced client-visible VM display state (plain primitives; zero client-only class fields!)
    private volatile boolean clientVmActive;
    private volatile boolean clientPixelModeActive;

    // Client-side tracking (plain primitives; zero client-only class fields!)
    private volatile int clientLastSeq;
    private volatile boolean clientSyncRequested;
    private volatile boolean clientHasReceivedTile;
    private volatile long clientLastSyncRequestMs;

    public TileEntityScreenT4() {
        this.screens.add(this);
        int[] initRes = ScreenT4Buffer.computeAutoResolution(1, 1, OcRiscVConfig.t4PixelsPerBlock);
        this.buffer = new ScreenT4Buffer(initRes[0], initRes[1]);
        Builder.NodeBuilder builder = Network.newNode(this, Visibility.Network);
        if (builder != null) {
            screenNode = builder.withComponent(COMPONENT_NAME)
                .create();
        } else {
            screenNode = null;
        }
    }

    @Override
    public boolean shouldRefresh(Block oldBlock, Block newBlock, int oldMeta, int newMeta, World world, int x, int y,
        int z) {
        return oldBlock != newBlock;
    }

    // -------------------------------------------------------------------------
    // Orientation & Multiblock accessors
    // -------------------------------------------------------------------------

    public int getOrientationMeta() {
        if (!orientationLoadedFromNbt && worldObj != null && worldObj.blockExists(xCoord, yCoord, zCoord)) {
            int meta = worldObj.getBlockMetadata(xCoord, yCoord, zCoord);
            if (BlockScreenT4.isValidOrientationMeta(meta)) {
                orientationMeta = meta;
            }
        }
        return BlockScreenT4.normalizeOrientationMeta(orientationMeta);
    }

    public void setOrientationMeta(int meta) {
        this.orientationMeta = BlockScreenT4.normalizeOrientationMeta(meta);
        this.orientationLoadedFromNbt = true;
    }

    /**
     * Side-effect-free orientation lookup safe to invoke from multi-threaded chunk meshers
     * (e.g., Angelica/Sodium worker threads) without mutating TileEntity state or touching
     * {@link #worldObj}.
     */
    public int getOrientationMetaSafe(int fallbackWorldMeta) {
        if (orientationLoadedFromNbt) {
            return BlockScreenT4.normalizeOrientationMeta(orientationMeta);
        }
        if (BlockScreenT4.isValidOrientationMeta(fallbackWorldMeta)) {
            return BlockScreenT4.normalizeOrientationMeta(fallbackWorldMeta);
        }
        return BlockScreenT4.normalizeOrientationMeta(orientationMeta);
    }

    public ForgeDirection getPitchDirection() {
        return BlockScreenT4.getPitchDirection(getOrientationMeta());
    }

    public ForgeDirection getYawDirection() {
        return BlockScreenT4.getYawDirection(getOrientationMeta());
    }

    public ForgeDirection getFrontDirection() {
        return BlockScreenT4.getFrontDirection(getOrientationMeta());
    }

    public ForgeDirection getUpDirection() {
        return BlockScreenT4.getUpDirection(getOrientationMeta());
    }

    public ForgeDirection getRightDirection() {
        return BlockScreenT4.getRightDirection(getOrientationMeta());
    }

    public boolean isOrigin() {
        return this.origin == this;
    }

    /**
     * Returns true if this TileEntity has been invalidated (broken/removed) OR unloaded via
     * {@link #onChunkUnload()} (where Minecraft 1.7.10 intentionally keeps {@link #isInvalid()}
     * false so chunk-save does not delete the TileEntity).
     */
    public boolean isUnloadedOrInvalid() {
        return isInvalid() || chunkUnloaded;
    }

    @Override
    public IScreenT4Host resolveHost() {
        return getOrigin();
    }

    @Override
    public boolean isHostInvalidOrUnloaded() {
        return isUnloadedOrInvalid();
    }

    @Override
    public String getDisplayHostTitle() {
        TileEntityScreenT4 orig = getOrigin();
        return "T4 (" + orig.xCoord + ", " + orig.yCoord + ", " + orig.zCoord + ")";
    }

    /**
     * Tracks a remote networked Smart Terminal viewer on this screen origin so
     * {@link #hasRemoteNetworkViewers()} keeps {@link ScreenT4Buffer} synced even while an
     * integrated-server singleplayer host uses {@link ScreenT4DirectSwapchain}.
     */
    public void addRemoteTerminalViewer(UUID playerId) {
        if (playerId == null) {
            return;
        }
        TileEntityScreenT4 orig = getOrigin();
        synchronized (orig.syncStateLock) {
            orig.remoteTerminalViewers.add(playerId);
        }
    }

    public void removeRemoteTerminalViewer(UUID playerId) {
        if (playerId == null) {
            return;
        }
        TileEntityScreenT4 orig = getOrigin();
        synchronized (orig.syncStateLock) {
            orig.remoteTerminalViewers.remove(playerId);
        }
    }

    public TileEntityScreenT4 getOrigin() {
        TileEntityScreenT4 cur = this.origin;
        if (cur == null || cur.isUnloadedOrInvalid()) {
            synchronized (topologyLock) {
                cur = this.origin;
                if (cur == null || cur.isUnloadedOrInvalid()) {
                    this.origin = this;
                    this.mbWidth = 1;
                    this.mbHeight = 1;
                    this.localX = 0;
                    this.localY = 0;
                    this.screens.clear();
                    this.screens.add(this);
                    this.shouldCheckMultiBlock = true;
                    this.clientSyncRequested = false;
                    this.clientHasReceivedTile = false;
                    this.clientLastSyncRequestMs = 0L;
                    this.clientLastSeq = 0;
                    ensureBufferAllocated();
                    return this;
                }
            }
        }
        if (cur != this) {
            TileEntityScreenT4 next = cur.origin;
            if (next != cur && next != null && !next.isUnloadedOrInvalid()) {
                cur = next;
                this.origin = cur;
            }
        }
        return cur;
    }

    public int getMbWidth() {
        return getOrigin().mbWidth;
    }

    public int getMbHeight() {
        return getOrigin().mbHeight;
    }

    public int getLocalX() {
        return localX;
    }

    public int getLocalY() {
        return localY;
    }

    /**
     * Returns a zero-allocation, side-effect-free packed snapshot of
     * {@code (mbWidth, mbHeight, localX, localY)} safe to invoke from multi-threaded chunk meshers
     * (e.g., Angelica/Sodium worker threads): bits {@code [0..7]=mbWidth},
     * {@code [8..15]=mbHeight}, {@code [16..23]=localX}, {@code [24..31]=localY}. Falls back to
     * {@code (1, 1, 0, 0)} if unloading or mid-transition.
     */
    public int getPackedRenderLayout() {
        TileEntityScreenT4 orig = this.origin;
        if (orig == null || orig.isUnloadedOrInvalid()) {
            return 1 | (1 << 8);
        }
        int w = orig.mbWidth;
        int h = orig.mbHeight;
        int lx = (orig == this) ? 0 : this.localX;
        int ly = (orig == this) ? 0 : this.localY;
        if (w < 1 || h < 1 || w > 255 || h > 255 || lx < 0 || lx >= w || ly < 0 || ly >= h) {
            return 1 | (1 << 8);
        }
        return (w & 0xFF) | ((h & 0xFF) << 8) | ((lx & 0xFF) << 16) | ((ly & 0xFF) << 24);
    }

    public int getScreenCount() {
        TileEntityScreenT4 orig = getOrigin();
        synchronized (orig.topologyLock) {
            return orig.screens.size();
        }
    }

    private List<TileEntityScreenT4> snapshotScreens() {
        synchronized (topologyLock) {
            return new ArrayList<TileEntityScreenT4>(screens);
        }
    }

    public Visibility getEffectiveVisibility() {
        return effectiveVisibility;
    }

    public boolean hasAllocatedBuffer() {
        return this.buffer != null;
    }

    public boolean isAutoResolution() {
        return getOrigin().autoResolution;
    }

    public void setAutoResolution(boolean auto) {
        TileEntityScreenT4 orig = getOrigin();
        orig.autoResolution = auto;
        if (auto) {
            orig.applyAutoResolutionIfEnabled();
        }
        orig.markDirty();
        orig.notifyMultiBlockUpdate();
    }

    private ScreenT4Buffer ensureBufferAllocated() {
        ScreenT4Buffer b = this.buffer;
        if (b == null) {
            synchronized (topologyLock) {
                b = this.buffer;
                if (b == null) {
                    int[] res = ScreenT4Buffer
                        .computeAutoResolution(this.mbWidth, this.mbHeight, OcRiscVConfig.t4PixelsPerBlock);
                    b = new ScreenT4Buffer(res[0], res[1]);
                    this.buffer = b;
                }
            }
        }
        return b;
    }

    public ScreenT4Buffer getBuffer() {
        TileEntityScreenT4 orig = getOrigin();
        return orig.ensureBufferAllocated();
    }

    public void setInputListener(InputListener listener) {
        TileEntityScreenT4 orig = getOrigin();
        orig.inputListener = listener;
        if (listener != null) {
            orig.lastWriterNodeAddress = null;
            if (!orig.clientVmActive) {
                orig.setClientDisplayState(true, orig.clientPixelModeActive);
            }
        } else {
            Arrays.fill(orig.serverHeldKeys, false);
            orig.setClientDisplayState(false, false);
        }
    }

    public InputListener getInputListener() {
        return getOrigin().inputListener;
    }

    public boolean isClientVmActive() {
        return getOrigin().clientVmActive;
    }

    public boolean isClientPixelModeActive() {
        return getOrigin().clientPixelModeActive;
    }

    /**
     * Updates the client-synced VM-active and pixel-mode-active flags on the multiblock origin,
     * triggering a multiblock description update ONLY when either flag actually transitions.
     */
    public void setClientDisplayState(boolean vmActive, boolean pixelModeActive) {
        TileEntityScreenT4 orig = getOrigin();
        if (orig.clientVmActive == vmActive && orig.clientPixelModeActive == pixelModeActive) {
            return;
        }
        orig.clientVmActive = vmActive;
        orig.clientPixelModeActive = pixelModeActive;
        if (orig.worldObj != null && !orig.worldObj.isRemote) {
            orig.notifyMultiBlockUpdate();
        }
    }

    public void attachVirtioInput(VirtioInputDevice virtioInput) {
        getOrigin().attachedVirtioInput = virtioInput;
    }

    public void attachUart(Uart16550Device uart) {
        getOrigin().attachedUart = uart;
    }

    public void setTurboStreamingEnabled(boolean enabled) {
        getOrigin().turboStreamingEnabled = enabled;
    }

    public boolean isTurboStreamingEnabled() {
        return getOrigin().turboStreamingEnabled;
    }

    public int getEffectiveMaxLivePacketsPerTick(boolean guiOpen) {
        if (isTurboStreamingEnabled()) {
            return guiOpen ? TURBO_LIVE_PACKETS_PER_TICK_GUI : TURBO_LIVE_PACKETS_PER_TICK_IDLE;
        }
        return guiOpen ? MAX_LIVE_PACKETS_PER_TICK_GUI : MAX_LIVE_PACKETS_PER_TICK_IDLE;
    }

    public int getEffectiveTilesPerBatchHint() {
        return isTurboStreamingEnabled() ? TURBO_TILES_PER_BATCH_HINT : TILES_PER_BATCH_HINT;
    }

    public void scheduleMultiBlockCheck() {
        this.shouldCheckMultiBlock = true;
    }

    // -------------------------------------------------------------------------
    // Multiblock AABB, reach distance & client render bounding box
    // -------------------------------------------------------------------------

    /**
     * Computes the exact world-space bounding box covering the entire {@code mbWidth x mbHeight}
     * multiblock screen. Dedicated-server safe ({@link AxisAlignedBB} is common).
     */
    public AxisAlignedBB getMultiBlockBounds() {
        TileEntityScreenT4 orig = getOrigin();
        int w = Math.max(1, orig.mbWidth);
        int h = Math.max(1, orig.mbHeight);
        ForgeDirection right = orig.getRightDirection();
        ForgeDirection up = orig.getUpDirection();
        int ax = orig.xCoord;
        int ay = orig.yCoord;
        int az = orig.zCoord;
        int bx = ax + (w - 1) * right.offsetX + (h - 1) * up.offsetX;
        int by = ay + (w - 1) * right.offsetY + (h - 1) * up.offsetY;
        int bz = az + (w - 1) * right.offsetZ + (h - 1) * up.offsetZ;
        double minX = Math.min(ax, bx);
        double minY = Math.min(ay, by);
        double minZ = Math.min(az, bz);
        double maxX = Math.max(ax, bx) + 1.0D;
        double maxY = Math.max(ay, by) + 1.0D;
        double maxZ = Math.max(az, bz) + 1.0D;
        return AxisAlignedBB.getBoundingBox(minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Returns the squared Euclidean distance from world point {@code (px, py, pz)} to the nearest
     * point on the full multiblock AABB.
     */
    public double getDistanceSqToMultiBlock(double px, double py, double pz) {
        AxisAlignedBB box = getMultiBlockBounds();
        double dx = (px < box.minX) ? (box.minX - px) : (px > box.maxX ? (px - box.maxX) : 0.0D);
        double dy = (py < box.minY) ? (box.minY - py) : (py > box.maxY ? (py - box.maxY) : 0.0D);
        double dz = (pz < box.minZ) ? (box.minZ - pz) : (pz > box.maxZ ? (pz - box.maxZ) : 0.0D);
        return dx * dx + dy * dy + dz * dz;
    }

    @Override
    @SideOnly(Side.CLIENT)
    public AxisAlignedBB getRenderBoundingBox() {
        if (isOrigin() && (mbWidth > 1 || mbHeight > 1)) {
            return getMultiBlockBounds();
        }
        return super.getRenderBoundingBox();
    }

    // -------------------------------------------------------------------------
    // OC-Style Rectangular Multiblock Merge / Split Algorithm
    // -------------------------------------------------------------------------

    /**
     * Looks up a neighboring {@link TileEntity} at {@code (x, y, z)}. Protected so unit tests can
     * provide an in-memory coordinate grid without bootstrapping a full Minecraft world.
     */
    protected TileEntity getTileEntityAt(int x, int y, int z) {
        if (worldObj == null || !worldObj.blockExists(x, y, z)) {
            return null;
        }
        TileEntity te = worldObj.getTileEntity(x, y, z);
        return (te != null && !te.isInvalid()) ? te : null;
    }

    /**
     * Looks up a neighboring {@link TileEntityScreenT4} at {@code (x, y, z)}. Protected so unit
     * tests can provide an in-memory coordinate grid without bootstrapping a full Minecraft world.
     */
    protected TileEntityScreenT4 getScreenAt(int x, int y, int z) {
        TileEntity te = getTileEntityAt(x, y, z);
        if (te instanceof TileEntityScreenT4 && !((TileEntityScreenT4) te).isUnloadedOrInvalid()) {
            return (TileEntityScreenT4) te;
        }
        return null;
    }

    /**
     * Returns whether {@code te} is an OpenComputers Keyboard that is validly connected on
     * {@code sideOnKeyboard} (matching native OC {@code Screen.hasKeyboard()} and
     * {@code Keyboard.hasNodeOnSide()} on both server and client without hard-depending on OC
     * internal Scala classes).
     */
    public static boolean isAttachedOcKeyboard(TileEntity te, ForgeDirection sideOnKeyboard) {
        if (te == null || te.isInvalid() || sideOnKeyboard == null || sideOnKeyboard == ForgeDirection.UNKNOWN) {
            return false;
        }
        boolean isOcKeyboardClass = "li.cil.oc.common.tileentity.Keyboard".equals(
            te.getClass()
                .getName());
        boolean isKeyboardComponent = false;
        if (!isOcKeyboardClass && te instanceof Environment) {
            Node n = ((Environment) te).node();
            if (n instanceof Component && "keyboard".equals(((Component) n).name())) {
                isKeyboardComponent = true;
            }
        }
        if (!isOcKeyboardClass && !isKeyboardComponent) {
            return false;
        }
        boolean isRemote = te.getWorldObj() != null && te.getWorldObj().isRemote;
        if (te instanceof SidedEnvironment
            && !CommonProxy.canSidedEnvironmentConnectSafe((SidedEnvironment) te, sideOnKeyboard, isRemote)) {
            return false;
        }
        return true;
    }

    /**
     * Returns whether any block in this Tier 4 multiblock screen has an adjacent, validly oriented
     * OpenComputers Keyboard attached (matching native OC {@code Screen.hasKeyboard()}).
     */
    public boolean hasKeyboard() {
        TileEntityScreenT4 orig = getOrigin();
        if (orig == null || orig.isUnloadedOrInvalid()) {
            return false;
        }
        List<TileEntityScreenT4> members = orig.snapshotScreens();
        if (members.isEmpty()) {
            return hasKeyboardAdjacentToBlock(orig);
        }
        for (int i = 0; i < members.size(); i++) {
            TileEntityScreenT4 member = members.get(i);
            if (member != null && !member.isUnloadedOrInvalid() && hasKeyboardAdjacentToBlock(member)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasKeyboardAdjacentToBlock(TileEntityScreenT4 member) {
        for (int i = 0; i < ForgeDirection.VALID_DIRECTIONS.length; i++) {
            ForgeDirection dir = ForgeDirection.VALID_DIRECTIONS[i];
            TileEntity neighbor = member
                .getTileEntityAt(member.xCoord + dir.offsetX, member.yCoord + dir.offsetY, member.zCoord + dir.offsetZ);
            if (isAttachedOcKeyboard(neighbor, dir.getOpposite())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the OpenComputers component addresses of all keyboards physically attached to any
     * constituent block of this Tier 4 multiblock screen.
     */
    public List<String> getAttachedKeyboardAddresses() {
        TileEntityScreenT4 orig = getOrigin();
        if (orig == null || orig.isUnloadedOrInvalid()) {
            return Collections.emptyList();
        }
        Set<String> addresses = new LinkedHashSet<String>();
        List<TileEntityScreenT4> members = orig.snapshotScreens();
        if (members.isEmpty()) {
            collectAdjacentKeyboardAddresses(orig, addresses);
        } else {
            for (int i = 0; i < members.size(); i++) {
                TileEntityScreenT4 member = members.get(i);
                if (member != null && !member.isUnloadedOrInvalid()) {
                    collectAdjacentKeyboardAddresses(member, addresses);
                }
            }
        }
        return new ArrayList<String>(addresses);
    }

    private static void collectAdjacentKeyboardAddresses(TileEntityScreenT4 member, Set<String> out) {
        for (int i = 0; i < ForgeDirection.VALID_DIRECTIONS.length; i++) {
            ForgeDirection dir = ForgeDirection.VALID_DIRECTIONS[i];
            TileEntity neighbor = member
                .getTileEntityAt(member.xCoord + dir.offsetX, member.yCoord + dir.offsetY, member.zCoord + dir.offsetZ);
            if (isAttachedOcKeyboard(neighbor, dir.getOpposite()) && neighbor instanceof Environment) {
                Node node = ((Environment) neighbor).node();
                if (node != null && node.address() != null
                    && !node.address()
                        .isEmpty()) {
                    out.add(node.address());
                }
            }
        }
    }

    private TileEntityScreenT4 getCompatibleOriginAt(TileEntityScreenT4 baseOrigin, int offsetR, int offsetU) {
        ForgeDirection right = baseOrigin.getRightDirection();
        ForgeDirection up = baseOrigin.getUpDirection();
        int nx = baseOrigin.xCoord + offsetR * right.offsetX + offsetU * up.offsetX;
        int ny = baseOrigin.yCoord + offsetR * right.offsetY + offsetU * up.offsetY;
        int nz = baseOrigin.zCoord + offsetR * right.offsetZ + offsetU * up.offsetZ;
        TileEntityScreenT4 neighbor = getScreenAt(nx, ny, nz);
        if (neighbor == null || neighbor.isUnloadedOrInvalid() || neighbor.breaking) {
            return null;
        }
        if (neighbor.getOrientationMeta() != baseOrigin.getOrientationMeta()) {
            return null;
        }
        TileEntityScreenT4 other = neighbor.getOrigin();
        if (other == null || other.isUnloadedOrInvalid() || other.breaking || other == baseOrigin) {
            return null;
        }
        if (other.getOrientationMeta() != baseOrigin.getOrientationMeta()) {
            return null;
        }
        return other;
    }

    private static boolean isAtPlaneOffset(TileEntityScreenT4 from, TileEntityScreenT4 target, int expectedR,
        int expectedU) {
        ForgeDirection right = from.getRightDirection();
        ForgeDirection up = from.getUpDirection();
        int ex = from.xCoord + expectedR * right.offsetX + expectedU * up.offsetX;
        int ey = from.yCoord + expectedR * right.offsetY + expectedU * up.offsetY;
        int ez = from.zCoord + expectedR * right.offsetZ + expectedU * up.offsetZ;
        return target.xCoord == ex && target.yCoord == ey && target.zCoord == ez;
    }

    /**
     * Checks whether this origin's tracked {@link #screens} match {@code mbWidth * mbHeight} valid
     * loaded members; if any member unloaded or became invalid, detaches remaining valid members
     * back to standalone {@code 1x1} blocks (preserving origin state) so {@link #checkMultiBlock()}
     * rebuilds clean rectangles without phantom/overlapping screens.
     */
    private boolean repairInvalidMultiBlockIfNeeded() {
        TileEntityScreenT4 orig = getOrigin();
        List<TileEntityScreenT4> members = orig.snapshotScreens();
        int expected = Math.max(1, orig.mbWidth) * Math.max(1, orig.mbHeight);
        boolean corrupt = (members.size() != expected);
        if (!corrupt) {
            for (int i = 0; i < members.size(); i++) {
                TileEntityScreenT4 m = members.get(i);
                if (m == null || m.isUnloadedOrInvalid() || m.origin != orig) {
                    corrupt = true;
                    break;
                }
            }
        }
        if (!corrupt) {
            return false;
        }
        orig.detachRemainingMembersForRebuild(null, false);
        return true;
    }

    /**
     * Detaches all surviving valid members of {@code this} origin back to standalone {@code 1x1}
     * tiles marked {@code shouldCheckMultiBlock = true}, keeping {@code this} origin's buffer,
     * listeners, and settings intact if {@code this} is not excluded.
     */
    private void detachRemainingMembersForRebuild(TileEntityScreenT4 excluded, boolean unloadingOrigin) {
        AxisAlignedBB oldClientBounds = (worldObj != null && worldObj.isRemote) ? getMultiBlockBounds() : null;
        List<TileEntityScreenT4> oldMembers;
        synchronized (topologyLock) {
            oldMembers = new ArrayList<TileEntityScreenT4>(this.screens);
            this.screens.clear();
            if (!unloadingOrigin && !this.isUnloadedOrInvalid() && this != excluded) {
                this.screens.add(this);
            }
        }
        boolean savedAutoRes = this.autoResolution;
        ScreenT4Buffer origBuf = this.buffer;
        int savedMode = (origBuf != null) ? origBuf.getDisplayMode() : ScreenT4Buffer.MODE_AUTO;
        int savedW = (origBuf != null) ? origBuf.getWidth() : ScreenT4Buffer.DEFAULT_WIDTH;
        int savedH = (origBuf != null) ? origBuf.getHeight() : ScreenT4Buffer.DEFAULT_HEIGHT;

        if (!unloadingOrigin && !this.isUnloadedOrInvalid() && this != excluded) {
            this.origin = this;
            this.mbWidth = 1;
            this.mbHeight = 1;
            this.localX = 0;
            this.localY = 0;
            this.shouldCheckMultiBlock = true;
            this.clientSyncRequested = false;
            this.clientHasReceivedTile = false;
            this.clientLastSyncRequestMs = 0L;
        } else {
            this.origin = this;
            this.mbWidth = 1;
            this.mbHeight = 1;
            this.localX = 0;
            this.localY = 0;
        }
        this.closeAndClearClientStreams();

        for (int i = 0; i < oldMembers.size(); i++) {
            TileEntityScreenT4 m = oldMembers.get(i);
            if (m == null || m == this || m == excluded || m.isUnloadedOrInvalid()) {
                continue;
            }
            m.closeAndClearClientStreams();
            synchronized (m.topologyLock) {
                m.origin = m;
                m.mbWidth = 1;
                m.mbHeight = 1;
                m.localX = 0;
                m.localY = 0;
                m.screens.clear();
                m.screens.add(m);
            }
            m.autoResolution = savedAutoRes;
            if (!savedAutoRes || savedMode != ScreenT4Buffer.MODE_AUTO) {
                ScreenT4Buffer mbuf = m.ensureBufferAllocated();
                mbuf.setDisplayMode(savedMode);
                if (!savedAutoRes) {
                    mbuf.setResolution(savedW, savedH);
                }
            }
            m.setEffectiveVisibility(Visibility.Network);
            m.shouldCheckMultiBlock = true;
            m.clientSyncRequested = false;
            m.clientHasReceivedTile = false;
            m.clientLastSyncRequestMs = 0L;
            m.clientLastSeq = 0;
        }
        if (oldClientBounds != null) {
            markClientRenderBoundsDirty(oldClientBounds);
        }
    }

    /**
     * Greedily merges this multiblock with any aligned, same-orientation rectangular neighbors in
     * its display plane up to {@code OcRiscVConfig.t4ScreenMaxWidth x t4ScreenMaxHeight}.
     */
    public void checkMultiBlock() {
        this.shouldCheckMultiBlock = false;
        if (isUnloadedOrInvalid()) {
            return;
        }
        boolean repaired = repairInvalidMultiBlockIfNeeded();
        boolean mergedAny = false;
        int safety = 0;
        while (safety++ < 128 && tryMerge()) {
            mergedAny = true;
        }
        TileEntityScreenT4 orig = getOrigin();
        orig.updateMultiBlockVisibilityAndBuffers();
        if (mergedAny || repaired) {
            if (worldObj != null && worldObj.isRemote) {
                orig.resetClientSyncState();
            }
            orig.applyAutoResolutionIfEnabled();
            orig.markDirty();
            orig.notifyMultiBlockUpdate();
        }
    }

    private boolean tryMerge() {
        TileEntityScreenT4 orig = getOrigin();
        int maxW = Math.max(
            OcRiscVConfig.MIN_T4_SCREEN_MAX_DIM,
            Math.min(OcRiscVConfig.MAX_T4_SCREEN_MAX_DIM, OcRiscVConfig.t4ScreenMaxWidth));
        int maxH = Math.max(
            OcRiscVConfig.MIN_T4_SCREEN_MAX_DIM,
            Math.min(OcRiscVConfig.MAX_T4_SCREEN_MAX_DIM, OcRiscVConfig.t4ScreenMaxHeight));

        // 1. Try merge Right (+right)
        if (orig.mbWidth < maxW) {
            TileEntityScreenT4 rightOrig = getCompatibleOriginAt(orig, orig.mbWidth, 0);
            if (rightOrig != null && rightOrig.mbHeight == orig.mbHeight
                && orig.mbWidth + rightOrig.mbWidth <= maxW
                && isAtPlaneOffset(orig, rightOrig, orig.mbWidth, 0)) {
                mergeRectangles(orig, rightOrig, orig.mbWidth, 0, orig.mbWidth + rightOrig.mbWidth, orig.mbHeight);
                return true;
            }
        }

        // 2. Try merge Left (-right): shifts origin to leftOrig!
        if (orig.mbWidth < maxW) {
            TileEntityScreenT4 leftOrig = getCompatibleOriginAt(orig, -1, 0);
            if (leftOrig != null && leftOrig.mbHeight == orig.mbHeight
                && leftOrig.mbWidth + orig.mbWidth <= maxW
                && isAtPlaneOffset(leftOrig, orig, leftOrig.mbWidth, 0)) {
                mergeRectangles(leftOrig, orig, leftOrig.mbWidth, 0, leftOrig.mbWidth + orig.mbWidth, orig.mbHeight);
                return true;
            }
        }

        // 3. Try merge Up (+up)
        if (orig.mbHeight < maxH) {
            TileEntityScreenT4 upOrig = getCompatibleOriginAt(orig, 0, orig.mbHeight);
            if (upOrig != null && upOrig.mbWidth == orig.mbWidth
                && orig.mbHeight + upOrig.mbHeight <= maxH
                && isAtPlaneOffset(orig, upOrig, 0, orig.mbHeight)) {
                mergeRectangles(orig, upOrig, 0, orig.mbHeight, orig.mbWidth, orig.mbHeight + upOrig.mbHeight);
                return true;
            }
        }

        // 4. Try merge Down (-up): shifts origin to downOrig!
        if (orig.mbHeight < maxH) {
            TileEntityScreenT4 downOrig = getCompatibleOriginAt(orig, 0, -1);
            if (downOrig != null && downOrig.mbWidth == orig.mbWidth
                && downOrig.mbHeight + orig.mbHeight <= maxH
                && isAtPlaneOffset(downOrig, orig, 0, downOrig.mbHeight)) {
                mergeRectangles(downOrig, orig, 0, downOrig.mbHeight, orig.mbWidth, downOrig.mbHeight + orig.mbHeight);
                return true;
            }
        }

        return false;
    }

    /**
     * Merges {@code absorbed} into {@code keeper} at local offset {@code (shiftX, shiftY)} inside
     * the new {@code newW x newH} rectangle. Seamlessly transfers VM listeners/buffer/settings when
     * {@code absorbed} held an active VM or custom state.
     */
    private static void mergeRectangles(TileEntityScreenT4 keeper, TileEntityScreenT4 absorbed, int shiftX, int shiftY,
        int newW, int newH) {
        if (keeper == null || absorbed == null
            || keeper == absorbed
            || keeper.isUnloadedOrInvalid()
            || absorbed.isUnloadedOrInvalid()) {
            return;
        }
        keeper.adoptStateFrom(absorbed);

        ForgeDirection right = keeper.getRightDirection();
        ForgeDirection up = keeper.getUpDirection();

        Set<TileEntityScreenT4> absorbedMembers = new LinkedHashSet<TileEntityScreenT4>();
        synchronized (absorbed.topologyLock) {
            absorbedMembers.addAll(absorbed.screens);
            absorbed.screens.clear();
        }
        absorbedMembers.add(absorbed);

        List<TileEntityScreenT4> validAbsorbed = new ArrayList<TileEntityScreenT4>(absorbedMembers.size());
        for (TileEntityScreenT4 member : absorbedMembers) {
            if (member == null || member == keeper || member.isUnloadedOrInvalid()) {
                continue;
            }
            int dx = member.xCoord - keeper.xCoord;
            int dy = member.yCoord - keeper.yCoord;
            int dz = member.zCoord - keeper.zCoord;
            int lx = dx * right.offsetX + dy * right.offsetY + dz * right.offsetZ;
            int ly = dx * up.offsetX + dy * up.offsetY + dz * up.offsetZ;
            synchronized (member.topologyLock) {
                member.origin = keeper;
                member.localX = lx;
                member.localY = ly;
                member.mbWidth = 1;
                member.mbHeight = 1;
                member.screens.clear();
                member.buffer = null; // Zero wasted slave VRAM!
            }
            member.setEffectiveVisibility(Visibility.None);
            member.unregisterDirectSwapchain();
            member.shouldCheckMultiBlock = false;
            member.clientSyncRequested = false;
            member.clientHasReceivedTile = false;
            member.clientLastSyncRequestMs = 0L;
            member.clientLastSeq = 0;
            validAbsorbed.add(member);
        }

        synchronized (keeper.topologyLock) {
            Set<TileEntityScreenT4> rebuilt = new HashSet<TileEntityScreenT4>();
            for (TileEntityScreenT4 existing : keeper.screens) {
                if (existing != null && !existing.isUnloadedOrInvalid()) {
                    rebuilt.add(existing);
                }
            }
            rebuilt.add(keeper);
            rebuilt.addAll(validAbsorbed);
            keeper.screens.clear();
            keeper.screens.addAll(rebuilt);
            keeper.origin = keeper;
            keeper.localX = 0;
            keeper.localY = 0;
            keeper.mbWidth = newW;
            keeper.mbHeight = newH;
        }
        keeper.ensureBufferAllocated();
        keeper.setEffectiveVisibility(Visibility.Network);
        keeper.shouldCheckMultiBlock = false;
    }

    /**
     * Transfers active VM listeners, Turbo streaming state, GUI sessions, display mode, non-VM
     * buffer contents, and auto-resolution preference from {@code donor} onto {@code this} (the
     * surviving origin) during an origin shift.
     */
    private void adoptStateFrom(TileEntityScreenT4 donor) {
        if (donor == null || donor == this) {
            return;
        }
        boolean donorHasVm = (donor.inputListener != null) || (donor.attachedVirtioInput != null)
            || (donor.attachedUart != null);
        boolean keeperHasVm = (this.inputListener != null) || (this.attachedVirtioInput != null)
            || (this.attachedUart != null);
        boolean donorTurbo = donor.turboStreamingEnabled;
        ScreenT4Buffer donorBuf = donor.buffer;
        ScreenT4Buffer keeperBuf = this.buffer;

        if (donorHasVm && !keeperHasVm) {
            this.inputListener = donor.inputListener;
            this.attachedVirtioInput = donor.attachedVirtioInput;
            this.attachedUart = donor.attachedUart;
            this.turboStreamingEnabled = donorTurbo;
            if (donorBuf != null) {
                this.buffer = donorBuf;
            }
            this.autoResolution = donor.autoResolution;
        } else if (keeperBuf == null && donorBuf != null) {
            this.buffer = donorBuf;
            this.autoResolution = donor.autoResolution;
            if (donorTurbo) {
                this.turboStreamingEnabled = true;
            }
        } else if (!keeperHasVm && donorBuf != null) {
            boolean donorCustomMode = donorBuf.getDisplayMode() != ScreenT4Buffer.MODE_AUTO;
            boolean keeperCustomMode = keeperBuf.getDisplayMode() != ScreenT4Buffer.MODE_AUTO;
            boolean donorHasNonVmState = !donor.autoResolution || donorCustomMode
                || donorBuf.hasDrawnContent()
                || donor.lastWriterNodeAddress != null
                || donorTurbo;
            boolean keeperHasNonVmState = !this.autoResolution || keeperCustomMode
                || keeperBuf.hasDrawnContent()
                || this.lastWriterNodeAddress != null
                || this.turboStreamingEnabled;

            if (!donor.autoResolution && this.autoResolution) {
                this.buffer = donorBuf;
                this.autoResolution = false;
            } else if (donorHasNonVmState && !keeperHasNonVmState) {
                this.buffer = donorBuf;
                this.autoResolution = donor.autoResolution;
            } else if (donorCustomMode && !keeperCustomMode) {
                keeperBuf.setDisplayMode(donorBuf.getDisplayMode());
            }
            if (donorTurbo) {
                this.turboStreamingEnabled = true;
            }
        } else if (donorTurbo) {
            this.turboStreamingEnabled = true;
        }

        Set<UUID> donorGuiPlayers = null;
        synchronized (donor.syncStateLock) {
            if (!donor.guiOpenPlayers.isEmpty()) {
                donorGuiPlayers = new HashSet<UUID>(donor.guiOpenPlayers);
                donor.guiOpenPlayers.clear();
            }
            donor.activeViewers.clear();
            donor.knownSyncedViewers.clear();
            donor.fullSyncQueues.clear();
            donor.lastFullSyncTick.clear();
            donor.lastFullSyncResGen.clear();
            donor.viewerFirstSeenTick.clear();
            donor.clipboardRateBuckets.clear();
        }
        donor.closeAndClearClientStreams();
        donor.unregisterDirectSwapchain();
        int donorEpochCounter;
        synchronized (donor.syncStateLock) {
            donorEpochCounter = donor.streamEpochCounter;
        }
        synchronized (this.syncStateLock) {
            syncStreamEpochCounterLocked(donorEpochCounter);
            this.clipboardRateBuckets.clear();
            if (donorGuiPlayers != null && !donorGuiPlayers.isEmpty()) {
                this.guiOpenPlayers.addAll(donorGuiPlayers);
            }
        }
        this.bumpClientStreamsEpoch();
        if (this.lastWriterNodeAddress == null && donor.lastWriterNodeAddress != null) {
            this.lastWriterNodeAddress = donor.lastWriterNodeAddress;
        }
        donor.inputListener = null;
        donor.attachedVirtioInput = null;
        donor.attachedUart = null;
        donor.turboStreamingEnabled = false;
        donor.lastWriterNodeAddress = null;
        donor.buffer = null;
    }

    private void setEffectiveVisibility(Visibility vis) {
        this.effectiveVisibility = vis;
        if (screenNode != null) {
            screenNode.setVisibility(vis);
        }
    }

    private void updateMultiBlockVisibilityAndBuffers() {
        if (!isOrigin()) {
            this.buffer = null;
            unregisterDirectSwapchain();
            setEffectiveVisibility(Visibility.None);
            return;
        }
        ensureBufferAllocated();
        setEffectiveVisibility(Visibility.Network);
        List<TileEntityScreenT4> members = snapshotScreens();
        for (int i = 0; i < members.size(); i++) {
            TileEntityScreenT4 member = members.get(i);
            if (member != null && member != this) {
                member.origin = this;
                member.buffer = null;
                member.unregisterDirectSwapchain();
                member.setEffectiveVisibility(Visibility.None);
            }
        }
    }

    /**
     * Called from {@link BlockScreenT4#breakBlock} when this block is removed from the world.
     * Splits the multiblock and deterministically re-merges all remaining plane neighbors while
     * preserving active VM attachments on the surviving screen.
     */
    public void onBlockBroken() {
        splitAndRebuildExcluding(this, -1);
    }

    /**
     * Called from {@link BlockScreenT4#rotateBlock} when this block is rotated with a wrench.
     * Splits from any previous multiblock, updates orientation, and re-merges with new neighbors.
     */
    public void onRotated(int newOrientationMeta) {
        splitAndRebuildExcluding(this, newOrientationMeta);
    }

    private void splitAndRebuildExcluding(TileEntityScreenT4 excluded, int rotatedNewMeta) {
        TileEntityScreenT4 oldOrig = getOrigin();
        AxisAlignedBB oldClientBounds = (worldObj != null && worldObj.isRemote) ? oldOrig.getMultiBlockBounds() : null;
        final ForgeDirection oldRight = oldOrig.getRightDirection();
        final ForgeDirection oldUp = oldOrig.getUpDirection();

        // Snapshot VM attachments & display preferences from old origin before resetting.
        InputListener savedListener = oldOrig.inputListener;
        VirtioInputDevice savedVinp = oldOrig.attachedVirtioInput;
        Uart16550Device savedUart = oldOrig.attachedUart;
        boolean savedTurbo = oldOrig.turboStreamingEnabled;
        String savedLastWriter = oldOrig.lastWriterNodeAddress;
        boolean savedVmActive = oldOrig.clientVmActive;
        boolean savedPixelActive = oldOrig.clientPixelModeActive;
        boolean savedAutoRes = oldOrig.autoResolution;
        int savedMode = (oldOrig.buffer != null) ? oldOrig.buffer.getDisplayMode() : ScreenT4Buffer.MODE_AUTO;
        int savedW = (oldOrig.buffer != null) ? oldOrig.buffer.getWidth() : ScreenT4Buffer.DEFAULT_WIDTH;
        int savedH = (oldOrig.buffer != null) ? oldOrig.buffer.getHeight() : ScreenT4Buffer.DEFAULT_HEIGHT;
        Set<UUID> savedGuiPlayers;
        synchronized (oldOrig.syncStateLock) {
            savedGuiPlayers = new HashSet<UUID>(oldOrig.guiOpenPlayers);
        }

        List<TileEntityScreenT4> survivors = new ArrayList<TileEntityScreenT4>();
        List<TileEntityScreenT4> oldMembers = oldOrig.snapshotScreens();
        for (int i = 0; i < oldMembers.size(); i++) {
            TileEntityScreenT4 member = oldMembers.get(i);
            if (member != null && member != excluded && !member.isUnloadedOrInvalid()) {
                survivors.add(member);
            }
        }

        // Reset excluded block cleanly and mark breaking so survivors never re-merge into it while
        // Block.breakBlock is still running before TileEntity removal.
        excluded.breaking = true;
        synchronized (excluded.topologyLock) {
            excluded.origin = excluded;
            excluded.mbWidth = 1;
            excluded.mbHeight = 1;
            excluded.localX = 0;
            excluded.localY = 0;
            excluded.screens.clear();
            excluded.screens.add(excluded);
        }
        excluded.inputListener = null;
        excluded.attachedVirtioInput = null;
        excluded.attachedUart = null;
        excluded.turboStreamingEnabled = false;
        excluded.lastWriterNodeAddress = null;
        excluded.clientVmActive = false;
        excluded.clientPixelModeActive = false;
        Arrays.fill(excluded.serverHeldKeys, false);
        synchronized (excluded.syncStateLock) {
            excluded.guiOpenPlayers.clear();
            excluded.activeViewers.clear();
            excluded.knownSyncedViewers.clear();
            excluded.fullSyncQueues.clear();
            excluded.lastFullSyncTick.clear();
            excluded.lastFullSyncResGen.clear();
            excluded.viewerFirstSeenTick.clear();
        }
        excluded.closeAndClearClientStreams();
        excluded.unregisterDirectSwapchain();
        oldOrig.closeAndClearClientStreams();
        oldOrig.unregisterDirectSwapchain();

        // Reset all survivors to standalone 1x1 origins first
        for (int i = 0; i < survivors.size(); i++) {
            TileEntityScreenT4 s = survivors.get(i);
            synchronized (s.topologyLock) {
                s.origin = s;
                s.mbWidth = 1;
                s.mbHeight = 1;
                s.localX = 0;
                s.localY = 0;
                s.screens.clear();
                s.screens.add(s);
            }
            s.inputListener = null;
            s.attachedVirtioInput = null;
            s.attachedUart = null;
            s.turboStreamingEnabled = false;
            s.lastWriterNodeAddress = null;
            s.clientVmActive = false;
            s.clientPixelModeActive = false;
            Arrays.fill(s.serverHeldKeys, false);
            synchronized (s.syncStateLock) {
                s.guiOpenPlayers.clear();
                s.activeViewers.clear();
                s.knownSyncedViewers.clear();
                s.fullSyncQueues.clear();
                s.lastFullSyncTick.clear();
                s.lastFullSyncResGen.clear();
                s.viewerFirstSeenTick.clear();
            }
            s.closeAndClearClientStreams();
            s.unregisterDirectSwapchain();
            s.autoResolution = savedAutoRes;
            s.ensureBufferAllocated();
            s.buffer.setDisplayMode(savedMode);
            if (!savedAutoRes) {
                s.buffer.setResolution(savedW, savedH);
            }
            s.setEffectiveVisibility(Visibility.Network);
        }

        // Deterministic row-major sort along (up, right) guarantees maximal rectangular rebuilds!
        Collections.sort(survivors, new Comparator<TileEntityScreenT4>() {

            @Override
            public int compare(TileEntityScreenT4 a, TileEntityScreenT4 b) {
                int au = a.xCoord * oldUp.offsetX + a.yCoord * oldUp.offsetY + a.zCoord * oldUp.offsetZ;
                int bu = b.xCoord * oldUp.offsetX + b.yCoord * oldUp.offsetY + b.zCoord * oldUp.offsetZ;
                if (au != bu) {
                    return Integer.compare(au, bu);
                }
                int ar = a.xCoord * oldRight.offsetX + a.yCoord * oldRight.offsetY + a.zCoord * oldRight.offsetZ;
                int br = b.xCoord * oldRight.offsetX + b.yCoord * oldRight.offsetY + b.zCoord * oldRight.offsetZ;
                return Integer.compare(ar, br);
            }
        });

        for (int i = 0; i < survivors.size(); i++) {
            survivors.get(i)
                .checkMultiBlock();
        }

        // Re-apply auto-resolution and re-attach VM state to the primary surviving origin
        // (preferring oldOrig if it survived, otherwise the largest surviving multiblock).
        TileEntityScreenT4 primarySurvivor = null;
        if (!survivors.isEmpty()) {
            if (oldOrig != excluded && !oldOrig.isUnloadedOrInvalid()) {
                primarySurvivor = oldOrig.getOrigin();
            } else {
                int bestArea = -1;
                for (int i = 0; i < survivors.size(); i++) {
                    TileEntityScreenT4 cand = survivors.get(i)
                        .getOrigin();
                    int area = cand.mbWidth * cand.mbHeight;
                    if (area > bestArea) {
                        bestArea = area;
                        primarySurvivor = cand;
                    }
                }
            }
        }

        if (primarySurvivor != null) {
            primarySurvivor.inputListener = savedListener;
            primarySurvivor.attachedVirtioInput = savedVinp;
            primarySurvivor.attachedUart = savedUart;
            primarySurvivor.turboStreamingEnabled = savedTurbo;
            primarySurvivor.lastWriterNodeAddress = savedLastWriter;
            primarySurvivor.clientVmActive = savedVmActive;
            primarySurvivor.clientPixelModeActive = savedPixelActive;
            if (!savedGuiPlayers.isEmpty()) {
                synchronized (primarySurvivor.syncStateLock) {
                    primarySurvivor.guiOpenPlayers.addAll(savedGuiPlayers);
                }
            }
        }

        // Ensure every surviving origin updates its auto-res and notifies clients
        Set<TileEntityScreenT4> updatedOrigins = new HashSet<TileEntityScreenT4>();
        for (int i = 0; i < survivors.size(); i++) {
            TileEntityScreenT4 o = survivors.get(i)
                .getOrigin();
            if (updatedOrigins.add(o)) {
                o.applyAutoResolutionIfEnabled();
                o.markDirty();
                o.notifyMultiBlockUpdate();
            }
        }

        // If this was a wrench rotation rather than block break, update orientation and merge into new plane
        if (rotatedNewMeta >= 0) {
            excluded.breaking = false;
            excluded.setOrientationMeta(rotatedNewMeta);
            excluded.autoResolution = savedAutoRes;
            excluded.ensureBufferAllocated();
            excluded.buffer.setDisplayMode(savedMode);
            if (!savedAutoRes) {
                excluded.buffer.setResolution(savedW, savedH);
            }
            excluded.setEffectiveVisibility(Visibility.Network);
            if (primarySurvivor == null) {
                excluded.inputListener = savedListener;
                excluded.attachedVirtioInput = savedVinp;
                excluded.attachedUart = savedUart;
                excluded.turboStreamingEnabled = savedTurbo;
                excluded.lastWriterNodeAddress = savedLastWriter;
                excluded.clientVmActive = savedVmActive;
                excluded.clientPixelModeActive = savedPixelActive;
                if (!savedGuiPlayers.isEmpty()) {
                    synchronized (excluded.syncStateLock) {
                        excluded.guiOpenPlayers.addAll(savedGuiPlayers);
                    }
                }
            }
            excluded.checkMultiBlock();
            TileEntityScreenT4 newOrig = excluded.getOrigin();
            newOrig.applyAutoResolutionIfEnabled();
            newOrig.markDirty();
            newOrig.notifyMultiBlockUpdate();
        }
        if (oldClientBounds != null) {
            markClientRenderBoundsDirty(oldClientBounds);
        }
    }

    private void applyAutoResolutionIfEnabled() {
        if (!isOrigin() || !autoResolution) {
            return;
        }
        int[] target = ScreenT4Buffer
            .computeAutoResolution(this.mbWidth, this.mbHeight, OcRiscVConfig.t4PixelsPerBlock);
        ScreenT4Buffer buf = ensureBufferAllocated();
        if (buf.getWidth() != target[0] || buf.getHeight() != target[1]) {
            buf.setResolution(target[0], target[1]);
            onResolutionChanged(target[0], target[1]);
        }
    }

    private void onResolutionChanged(int newWidth, int newHeight) {
        synchronized (syncStateLock) {
            knownSyncedViewers.addAll(activeViewers);
            activeViewers.clear();
            fullSyncQueues.clear();
            lastFullSyncTick.clear();
            lastFullSyncResGen.clear();
        }
        bumpClientStreamsEpoch();
        if (worldObj != null && !worldObj.isRemote && screenNode != null && screenNode.network() != null) {
            screenNode.sendToReachable(
                "computer.signal",
                "screen_resized",
                screenNode.address(),
                Integer.valueOf(newWidth),
                Integer.valueOf(newHeight));
        }
    }

    private boolean isSafeForDirectServerWorldCall() {
        Thread cur = Thread.currentThread();
        Thread srv = this.lastServerTickThread;
        if (srv != null && cur != srv) {
            return false;
        }
        String name = cur.getName();
        if (name != null) {
            if (name.startsWith("OpenComputers-") || name.startsWith("oc-riscv-") || name.startsWith("ocriscv-")
                || name.startsWith("Netty")) {
                return false;
            }
        }
        return true;
    }

    private void notifyMultiBlockUpdate() {
        if (worldObj == null) {
            return;
        }
        if (worldObj.isRemote) {
            markClientRenderBoundsDirty(getMultiBlockBounds());
            return;
        }
        if (!isSafeForDirectServerWorldCall()) {
            this.pendingMultiBlockUpdate = true;
            return;
        }
        List<TileEntityScreenT4> members = snapshotScreens();
        for (int i = 0; i < members.size(); i++) {
            TileEntityScreenT4 member = members.get(i);
            if (member != null && !member.isUnloadedOrInvalid()) {
                try {
                    worldObj.markBlockForUpdate(member.xCoord, member.yCoord, member.zCoord);
                } catch (NullPointerException ignored) {
                    // Unit-test mock worlds allocated without worldAccesses list.
                }
            }
        }
    }

    private void markClientRenderBoundsDirty(AxisAlignedBB bounds) {
        if (worldObj == null || !worldObj.isRemote || bounds == null) {
            return;
        }
        worldObj.markBlockRangeForRenderUpdate(
            (int) Math.floor(bounds.minX),
            (int) Math.floor(bounds.minY),
            (int) Math.floor(bounds.minZ),
            (int) Math.ceil(bounds.maxX) - 1,
            (int) Math.ceil(bounds.maxY) - 1,
            (int) Math.ceil(bounds.maxZ) - 1);
    }

    // -------------------------------------------------------------------------
    // Client-side buffer helpers
    // -------------------------------------------------------------------------

    public int getClientLastSeq() {
        return getOrigin().clientLastSeq;
    }

    public boolean isClientSyncRequested() {
        return getOrigin().clientSyncRequested;
    }

    public boolean hasClientReceivedTile() {
        return getOrigin().clientHasReceivedTile;
    }

    /**
     * Returns whether the client should (re-)request a full sync from the server: true initially,
     * after leaving/re-entering view range, after multiblock topology/resolution changes, or if
     * the previous request timed out after {@link #CLIENT_SYNC_RETRY_MS} without receiving any tile.
     */
    public boolean shouldRequestClientSync(long nowMs) {
        TileEntityScreenT4 orig = getOrigin();
        if (!orig.clientSyncRequested) {
            return true;
        }
        return !orig.clientHasReceivedTile && (nowMs - orig.clientLastSyncRequestMs) >= CLIENT_SYNC_RETRY_MS;
    }

    public void markClientSyncRequested() {
        markClientSyncRequested(System.currentTimeMillis());
    }

    public void markClientSyncRequested(long nowMs) {
        TileEntityScreenT4 orig = getOrigin();
        orig.clientSyncRequested = true;
        orig.clientLastSyncRequestMs = nowMs;
    }

    public void resetClientSyncState() {
        TileEntityScreenT4 orig = getOrigin();
        orig.clientSyncRequested = false;
        orig.clientHasReceivedTile = false;
        orig.clientLastSyncRequestMs = 0L;
        orig.clientLastSeq = 0;
    }

    /**
     * Applies a received server delta packet to the local client buffer on the origin.
     */
    public void applyClientTilePacket(int width, int height, int seq, byte[] payload) {
        TileEntityScreenT4 orig = getOrigin();
        orig.clientLastSeq = seq;
        orig.clientHasReceivedTile = true;
        orig.ensureBufferAllocated()
            .decodeAndApplyPacket(width, height, payload, null);
    }

    /**
     * Records that a complete Stream V3 frame was atomically applied on the client origin.
     */
    public void markClientStreamFrameApplied(int frameSeq) {
        TileEntityScreenT4 orig = getOrigin();
        orig.clientLastSeq = frameSeq;
        orig.clientHasReceivedTile = true;
    }

    /**
     * Handles a validated client {@link PacketScreenT4StreamAck} on the server thread, activating
     * or updating that player's per-client Stream V3 transport state.
     */
    public void handleClientStreamAck(EntityPlayerMP player, int streamEpoch, int lastAppliedSeq, byte flags,
        int recvWindowBytes) {
        handleClientStreamAck(player, streamEpoch, lastAppliedSeq, flags, recvWindowBytes, System.nanoTime());
    }

    /**
     * Package-private overload with explicit timestamp for deterministic unit tests.
     */
    void handleClientStreamAck(EntityPlayerMP player, int streamEpoch, int lastAppliedSeq, byte flags,
        int recvWindowBytes, long nowNanos) {
        if (player == null || worldObj == null || worldObj.isRemote) {
            return;
        }
        TileEntityScreenT4 orig = getOrigin();
        if (orig != this) {
            orig.handleClientStreamAck(player, streamEpoch, lastAppliedSeq, flags, recvWindowBytes, nowNanos);
            return;
        }
        if ((flags & PacketScreenT4StreamAck.FLAG_STREAM_V3) == 0) {
            return;
        }
        UUID playerId = player.getUniqueID();
        boolean wantKeyframe = (flags & PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME) != 0;
        ScreenT4ClientStream stream;
        int effectiveAckEpoch = streamEpoch;
        int nextEpochSeed;
        synchronized (syncStateLock) {
            if (effectiveAckEpoch < 0 || (long) effectiveAckEpoch > (long) streamEpochCounter + MAX_ACK_EPOCH_LEAD) {
                effectiveAckEpoch = 0;
            }
            fullSyncQueues.remove(playerId);
            viewerFirstSeenTick.remove(playerId);
            knownSyncedViewers.remove(playerId);
            stream = clientStreams.get(playerId);
            if (stream == null || stream.isClosed()) {
                nextEpochSeed = computeNextEpochSeed(streamEpochCounter, effectiveAckEpoch);
                streamEpochCounter = nextEpochSeed;
                stream = new ScreenT4ClientStream(playerId, nextEpochSeed, nowNanos);
                if (guiOpenPlayers.contains(playerId)) {
                    stream.setGuiOpen(true);
                }
                clientStreams.put(playerId, stream);
            } else if (wantKeyframe) {
                // Compute candidate seed without mutating streamEpochCounter until onAck honors WANT
                nextEpochSeed = computeNextEpochSeed(streamEpochCounter, effectiveAckEpoch);
            } else {
                nextEpochSeed = stream.getStreamEpoch();
            }
        }
        int resultingEpoch = stream
            .onAck(effectiveAckEpoch, lastAppliedSeq, flags, recvWindowBytes, nextEpochSeed, nowNanos);
        synchronized (syncStateLock) {
            syncStreamEpochCounterLocked(resultingEpoch);
        }
    }

    private static int computeNextEpochSeed(int currentCounter, int ackEpoch) {
        int nextCounter = ScreenT4ClientStream.nextEpoch(currentCounter);
        if (ackEpoch > 0 && ackEpoch < Integer.MAX_VALUE
            && (long) ackEpoch <= (long) currentCounter + MAX_ACK_EPOCH_LEAD) {
            int aboveAck = ackEpoch + 1;
            if (aboveAck > nextCounter) {
                return aboveAck;
            }
        }
        return nextCounter;
    }

    private void syncStreamEpochCounterLocked(int observedEpoch) {
        if (observedEpoch > streamEpochCounter) {
            streamEpochCounter = observedEpoch;
        }
    }

    int getStreamEpochCounterForTest() {
        TileEntityScreenT4 orig = getOrigin();
        synchronized (orig.syncStateLock) {
            return orig.streamEpochCounter;
        }
    }

    public int getActiveClientStreamCount() {
        TileEntityScreenT4 orig = getOrigin();
        synchronized (orig.syncStateLock) {
            return orig.clientStreams.size();
        }
    }

    ScreenT4ClientStream getClientStreamForTest(UUID playerId) {
        TileEntityScreenT4 orig = getOrigin();
        synchronized (orig.syncStateLock) {
            return orig.clientStreams.get(playerId);
        }
    }

    private void closeAndClearClientStreams() {
        List<ScreenT4ClientStream> toClose = null;
        synchronized (syncStateLock) {
            if (!clientStreams.isEmpty()) {
                toClose = new ArrayList<ScreenT4ClientStream>(clientStreams.values());
                for (int i = 0; i < toClose.size(); i++) {
                    syncStreamEpochCounterLocked(
                        toClose.get(i)
                            .getStreamEpoch());
                }
                clientStreams.clear();
            }
            streamEpochCounter = ScreenT4ClientStream.nextEpoch(streamEpochCounter);
        }
        if (toClose != null) {
            for (int i = 0; i < toClose.size(); i++) {
                toClose.get(i)
                    .closeAndRelease();
            }
        }
    }

    private void bumpClientStreamsEpoch() {
        long nowNanos = System.nanoTime();
        List<ScreenT4ClientStream> active = null;
        int newEpoch;
        synchronized (syncStateLock) {
            newEpoch = ScreenT4ClientStream.nextEpoch(streamEpochCounter);
            streamEpochCounter = newEpoch;
            if (!clientStreams.isEmpty()) {
                active = new ArrayList<ScreenT4ClientStream>(clientStreams.values());
            }
        }
        if (active != null) {
            ScreenT4Buffer buf = this.buffer;
            int resGen = (buf != null) ? buf.getResolutionGeneration() : 0;
            int w = (buf != null) ? buf.getWidth() : 0;
            int h = (buf != null) ? buf.getHeight() : 0;
            int maxBumped = newEpoch;
            for (int i = 0; i < active.size(); i++) {
                int ep = active.get(i)
                    .bumpEpochForKeyframe(newEpoch, resGen, w, h, nowNanos);
                if (ep > maxBumped) {
                    maxBumped = ep;
                }
            }
            if (maxBumped > newEpoch) {
                synchronized (syncStateLock) {
                    syncStreamEpochCounterLocked(maxBumped);
                }
            }
        }
    }

    /**
     * Enqueues a player control action for execution on the server tick thread inside
     * {@link #updateEntity()}.
     */
    public void enqueuePlayerControl(EntityPlayerMP player, byte action, int arg0, int arg1) {
        TileEntityScreenT4 orig = getOrigin();
        if (orig != null && !orig.isUnloadedOrInvalid()) {
            orig.pendingControls.add(new PendingControl(player, action, arg0, arg1));
        }
    }

    private void drainPendingControls() {
        PendingControl ctrl;
        while ((ctrl = pendingControls.poll()) != null) {
            handlePlayerControl(ctrl.player, ctrl.action, ctrl.arg0, ctrl.arg1);
        }
    }

    // -------------------------------------------------------------------------
    // Same-JVM Singleplayer Direct Triple-Buffered Swapchain Helpers
    // -------------------------------------------------------------------------

    /**
     * Returns whether the current server is an integrated singleplayer server (never {@code true}
     * on dedicated servers). Protected so headless unit tests can exercise singleplayer direct
     * swapchain bypass deterministically.
     */
    protected boolean isIntegratedServerSingleplayer() {
        try {
            MinecraftServer srv = MinecraftServer.getServer();
            return srv != null && !srv.isDedicatedServer();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns whether {@code player} is connected over the in-JVM Netty local channel (integrated
     * singleplayer host player; returns {@code false} for remote Open-to-LAN or dedicated-server
     * clients).
     */
    protected boolean isLocalSameJvmPlayer(EntityPlayerMP player) {
        if (player == null || player.playerNetServerHandler == null
            || player.playerNetServerHandler.netManager == null) {
            return false;
        }
        return player.playerNetServerHandler.netManager.isLocalChannel();
    }

    /**
     * Returns whether {@code player} is a live networked client eligible for the Stream V3
     * handshake grace window before legacy {@link PacketScreenT4Tile} fallback.
     */
    protected boolean isLegacyGraceEligible(EntityPlayerMP player) {
        return player != null && player.playerNetServerHandler != null;
    }

    /**
     * Lazily returns the origin's {@link ScreenT4DirectSwapchain} registered in
     * {@link ScreenT4LocalBridge} when running on an integrated singleplayer server, or
     * {@code null} on dedicated servers, clients, or invalid/unloaded TileEntities.
     */
    public ScreenT4DirectSwapchain getDirectSwapchain() {
        TileEntityScreenT4 orig = getOrigin();
        if (orig != this) {
            return orig.getDirectSwapchain();
        }
        if (worldObj == null || worldObj.isRemote || isUnloadedOrInvalid() || !isIntegratedServerSingleplayer()) {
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
        int dimId = (worldObj.provider != null) ? worldObj.provider.dimensionId : 0;
        sc = ScreenT4LocalBridge.getOrCreate(dimId, xCoord, yCoord, zCoord);
        this.directSwapchain = sc;
        return sc;
    }

    public boolean isDirectSwapchainActive() {
        TileEntityScreenT4 orig = getOrigin();
        ScreenT4DirectSwapchain sc = orig.directSwapchain;
        return sc != null && sc.isActive() && !OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer;
    }

    /**
     * Returns whether at least one remote networked player (not bypassed via the same-JVM
     * singleplayer direct swapchain) is currently within live view range of this screen.
     */
    @Override
    public boolean hasRemoteNetworkViewers() {
        TileEntityScreenT4 orig = getOrigin();
        if (orig.remoteNetworkViewersPresent) {
            return true;
        }
        synchronized (orig.syncStateLock) {
            return !orig.remoteTerminalViewers.isEmpty();
        }
    }

    private void markDirectBufferSyncIfActive() {
        TileEntityScreenT4 orig = getOrigin();
        ScreenT4DirectSwapchain sc = orig.directSwapchain;
        if (sc != null && sc.isActive()) {
            orig.directNeedsBufferSync = true;
        }
    }

    /**
     * Deactivates this screen origin's singleplayer direct swapchain (if active) so the local
     * client immediately falls back to {@link ScreenT4Buffer} (e.g., on text mode switch, screen
     * clear, OC callback draw, or VM shutdown).
     */
    public void deactivateDirectSwapchain() {
        TileEntityScreenT4 orig = getOrigin();
        ScreenT4DirectSwapchain sc = orig.directSwapchain;
        if (sc != null) {
            boolean wasActive = sc.isActive();
            sc.deactivate();
            if (wasActive && orig.worldObj != null && !orig.worldObj.isRemote) {
                orig.bumpClientStreamsEpoch();
            }
        }
    }

    private void unregisterDirectSwapchain() {
        ScreenT4DirectSwapchain sc = this.directSwapchain;
        this.directSwapchain = null;
        if (sc != null) {
            sc.deactivate();
        }
        if (worldObj != null && !worldObj.isRemote) {
            int dimId = (worldObj.provider != null) ? worldObj.provider.dimensionId : 0;
            ScreenT4LocalBridge.remove(dimId, xCoord, yCoord, zCoord);
        }
    }

    // -------------------------------------------------------------------------
    // Server & Client tick
    // -------------------------------------------------------------------------

    @Override
    public void updateEntity() {
        if (worldObj == null) {
            return;
        }
        if (!worldObj.isRemote && !pendingControls.isEmpty()) {
            drainPendingControls();
        }
        if (!shouldCheckMultiBlock && isOrigin()) {
            List<TileEntityScreenT4> members = snapshotScreens();
            if (members.size() != Math.max(1, mbWidth) * Math.max(1, mbHeight)) {
                shouldCheckMultiBlock = true;
            } else {
                for (int i = 0; i < members.size(); i++) {
                    TileEntityScreenT4 m = members.get(i);
                    if (m == null || m.isUnloadedOrInvalid()) {
                        shouldCheckMultiBlock = true;
                        break;
                    }
                }
            }
        }
        if (shouldCheckMultiBlock) {
            checkMultiBlock();
        }
        if (worldObj.isRemote) {
            return;
        }
        this.lastServerTickThread = Thread.currentThread();
        if (this.pendingMultiBlockUpdate) {
            this.pendingMultiBlockUpdate = false;
            notifyMultiBlockUpdate();
        }
        if (!addedToNetwork) {
            addedToNetwork = true;
            Network.joinOrCreateNetwork(this);
            setEffectiveVisibility(isOrigin() ? Visibility.Network : Visibility.None);
        }
        if (!isOrigin()) {
            return;
        }

        List<EntityPlayerMP> recipients = collectNearbyRecipients();
        if (recipients.isEmpty()) {
            this.remoteNetworkViewersPresent = false;
            // Nobody watching: record departed viewers so re-entry auto-resyncs, prune stale sync
            // cursors, free per-client Stream V3 reference buffers, and avoid burning CPU on Deflate.
            synchronized (syncStateLock) {
                if (!activeViewers.isEmpty()) {
                    for (UUID prevId : activeViewers) {
                        if (!clientStreams.containsKey(prevId) && !viewerFirstSeenTick.containsKey(prevId)
                            && knownSyncedViewers.size() < 256) {
                            knownSyncedViewers.add(prevId);
                        }
                    }
                    activeViewers.clear();
                }
                if (!fullSyncQueues.isEmpty()) {
                    fullSyncQueues.clear();
                }
                if (!lastFullSyncTick.isEmpty()) {
                    lastFullSyncTick.clear();
                    lastFullSyncResGen.clear();
                }
                if (!viewerFirstSeenTick.isEmpty()) {
                    viewerFirstSeenTick.clear();
                }
            }
            closeAndClearClientStreams();
            return;
        }

        // Automatically enqueue a fresh progressive full sync for any previously-known legacy viewer
        // who left >64 blocks (or saw a resolution change) and just re-entered live view range, and
        // evict Stream V3/V4 state for viewers who left range (freeing refPixels & native handles immediately).
        ScreenT4DirectSwapchain localSwap = this.directSwapchain;
        boolean directAllowed = isIntegratedServerSingleplayer()
            && !OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer;
        if (!directAllowed && localSwap != null && localSwap.isActive()) {
            localSwap.deactivate();
            bumpClientStreamsEpoch();
        }
        if (directAllowed && this.directNeedsBufferSync) {
            this.directNeedsBufferSync = false;
            ScreenT4DirectSwapchain targetSwap = getDirectSwapchain();
            if (targetSwap != null) {
                ensureBufferAllocated().publishDirtyBandToDirectSwapchain(targetSwap, false);
                localSwap = targetSwap;
            }
        }
        boolean directActive = directAllowed && (localSwap != null && localSwap.isActive());
        boolean anyLocalDirectBypassed = false;
        boolean anyRemoteNetworkViewer = false;
        boolean anyLegacyGraceWaiting = false;
        long nowTick = worldObj.getTotalWorldTime();

        Set<UUID> currentViewerIds = new HashSet<UUID>(recipients.size() * 2);
        List<EntityPlayerMP> reenteredViewers = null;
        List<ScreenT4ClientStream> evictedStreams = null;
        List<EntityPlayerMP> streamPlayers = null;
        List<ScreenT4ClientStream> activeStreams = null;
        List<EntityPlayerMP> legacyRecipients = null;
        synchronized (syncStateLock) {
            for (int i = 0; i < recipients.size(); i++) {
                EntityPlayerMP mp = recipients.get(i);
                UUID id = mp.getUniqueID();
                currentViewerIds.add(id);
                if (directActive && isLocalSameJvmPlayer(mp)) {
                    // Integrated singleplayer same-JVM host player reads tear-free frames directly
                    // from ScreenT4DirectSwapchain -> skip Stream V3, Deflate, Netty, and legacy!
                    viewerFirstSeenTick.remove(id);
                    anyLocalDirectBypassed = true;
                    continue;
                }
                anyRemoteNetworkViewer = true;
                ScreenT4ClientStream st = clientStreams.get(id);
                if (st != null && !st.isClosed()) {
                    viewerFirstSeenTick.remove(id);
                    if (streamPlayers == null) {
                        streamPlayers = new ArrayList<EntityPlayerMP>(recipients.size());
                        activeStreams = new ArrayList<ScreenT4ClientStream>(recipients.size());
                    }
                    streamPlayers.add(mp);
                    activeStreams.add(st);
                } else {
                    if (isLegacyGraceEligible(mp) && !knownSyncedViewers.contains(id)
                        && !fullSyncQueues.containsKey(id)) {
                        Long firstSeen = viewerFirstSeenTick.get(id);
                        if (firstSeen == null) {
                            viewerFirstSeenTick.put(id, Long.valueOf(nowTick));
                            anyLegacyGraceWaiting = true;
                            continue;
                        }
                        if ((nowTick - firstSeen.longValue()) < LEGACY_FALLBACK_GRACE_TICKS) {
                            anyLegacyGraceWaiting = true;
                            continue;
                        }
                        viewerFirstSeenTick.remove(id);
                        if (reenteredViewers == null) {
                            reenteredViewers = new ArrayList<EntityPlayerMP>(2);
                        }
                        reenteredViewers.add(mp);
                    }
                    if (legacyRecipients == null) {
                        legacyRecipients = new ArrayList<EntityPlayerMP>(recipients.size());
                    }
                    legacyRecipients.add(mp);
                    if (knownSyncedViewers.contains(id) && !activeViewers.contains(id)) {
                        if (reenteredViewers == null) {
                            reenteredViewers = new ArrayList<EntityPlayerMP>(2);
                        }
                        reenteredViewers.add(mp);
                    }
                }
            }
            if (!viewerFirstSeenTick.isEmpty()) {
                Iterator<UUID> graceIt = viewerFirstSeenTick.keySet()
                    .iterator();
                while (graceIt.hasNext()) {
                    if (!currentViewerIds.contains(graceIt.next())) {
                        graceIt.remove();
                    }
                }
            }
            Set<UUID> evictedStreamIds = null;
            if (!clientStreams.isEmpty()) {
                Iterator<Map.Entry<UUID, ScreenT4ClientStream>> it = clientStreams.entrySet()
                    .iterator();
                while (it.hasNext()) {
                    Map.Entry<UUID, ScreenT4ClientStream> entry = it.next();
                    if (!currentViewerIds.contains(entry.getKey()) || entry.getValue()
                        .isClosed()) {
                        if (evictedStreams == null) {
                            evictedStreams = new ArrayList<ScreenT4ClientStream>(2);
                        }
                        if (evictedStreamIds == null) {
                            evictedStreamIds = new HashSet<UUID>(4);
                        }
                        ScreenT4ClientStream evicted = entry.getValue();
                        syncStreamEpochCounterLocked(evicted.getStreamEpoch());
                        evictedStreams.add(evicted);
                        evictedStreamIds.add(entry.getKey());
                        knownSyncedViewers.remove(entry.getKey());
                        it.remove();
                    }
                }
            }
            for (UUID prevId : activeViewers) {
                if (!currentViewerIds.contains(prevId)
                    && (evictedStreamIds == null || !evictedStreamIds.contains(prevId))
                    && knownSyncedViewers.size() < 256) {
                    knownSyncedViewers.add(prevId);
                }
            }
            activeViewers.clear();
            if (legacyRecipients != null) {
                for (int i = 0; i < legacyRecipients.size(); i++) {
                    activeViewers.add(
                        legacyRecipients.get(i)
                            .getUniqueID());
                }
            }
        }
        this.remoteNetworkViewersPresent = anyRemoteNetworkViewer;
        if (evictedStreams != null) {
            for (int i = 0; i < evictedStreams.size(); i++) {
                evictedStreams.get(i)
                    .closeAndRelease();
            }
        }
        if (reenteredViewers != null) {
            for (int i = 0; i < reenteredViewers.size(); i++) {
                requestPlayerFullSync(reenteredViewers.get(i));
            }
        }

        ScreenT4Buffer buf = ensureBufferAllocated();
        boolean turbo = this.turboStreamingEnabled;

        // 0. Stream V3 off-thread per-client streaming pipeline (OR newly dirtied tiles BEFORE legacy
        // drain so heterogeneous legacy + Stream V3 viewers never miss a tile!).
        if (streamPlayers != null && activeStreams != null) {
            long[] newlyDirty = buf.drainStreamDirtyBits(streamDirtyScratch);
            if (newlyDirty != null) {
                streamDirtyScratch = newlyDirty;
            }
            long nowNanos = System.nanoTime();
            int maxObservedEpoch = 0;
            for (int i = 0; i < activeStreams.size(); i++) {
                EntityPlayerMP player = streamPlayers.get(i);
                ScreenT4ClientStream stream = activeStreams.get(i);
                if (newlyDirty != null) {
                    stream.accumulateDirtyBits(newlyDirty);
                }
                double distSq = getDistanceSqToMultiBlock(player.posX, player.posY, player.posZ);
                int maxChunks = stream.getMaxChunksPerTick(turbo, distSq);
                // Schedule encode BEFORE polling ready chunks so fast encodes begin sending on
                // the same tick instead of incurring an extra 50 ms tick delay.
                stream.checkStaleAckTimeout(nowNanos);
                boolean scheduled = stream
                    .tryScheduleEncode(buf, xCoord, yCoord, zCoord, nowTick, nowNanos, distSq, turbo);
                int sentChunks = 0;
                for (int c = 0; c < maxChunks; c++) {
                    PacketScreenT4StreamChunk chunk = stream.pollReadyChunk(nowNanos);
                    if (chunk == null) {
                        break;
                    }
                    sendStreamChunkToPlayer(chunk, player);
                    sentChunks++;
                }
                if (!scheduled && sentChunks > 0) {
                    stream.tryScheduleEncode(buf, xCoord, yCoord, zCoord, nowTick, nowNanos, distSq, turbo);
                }
                int streamEp = stream.getStreamEpoch();
                if (streamEp > maxObservedEpoch) {
                    maxObservedEpoch = streamEp;
                }
            }
            if (maxObservedEpoch > 0) {
                synchronized (syncStateLock) {
                    syncStreamEpochCounterLocked(maxObservedEpoch);
                }
            }
        }

        if (legacyRecipients == null || legacyRecipients.isEmpty()) {
            if (!anyLegacyGraceWaiting) {
                if (anyLocalDirectBypassed && (streamPlayers == null || streamPlayers.isEmpty())) {
                    long[] drained = buf.drainStreamDirtyBits(streamDirtyScratch);
                    if (drained != null) {
                        streamDirtyScratch = drained;
                    }
                }
                // All active viewers use Stream V3 or singleplayer direct swapchain: clear legacy dirty bitset.
                buf.clearLegacyDirtyTiles();
            }
            return;
        }

        boolean guiOpen;
        boolean allowCleanCopy;
        synchronized (syncStateLock) {
            guiOpen = !guiOpenPlayers.isEmpty();
            allowCleanCopy = fullSyncQueues.isEmpty();
        }
        int maxLive = getEffectiveMaxLivePacketsPerTick(guiOpen);
        int batchHint = getEffectiveTilesPerBatchHint();
        int maxSync = guiOpen ? MAX_SYNC_PACKETS_PER_TICK_GUI : MAX_SYNC_PACKETS_PER_TICK_IDLE;
        int maxPacketsThisTick = maxLive + maxSync;
        int totalPacketsSent = 0;

        // If idle (no fresh dirty tiles), auto-refine any Turbo fast-motion RGB565 tiles to lossless RGB24!
        if (!buf.hasDirtyTiles() && buf.hasRefinementTiles()) {
            buf.promoteLossyTilesForRefinement();
        }

        // 1. Broadcast live dirty-tile deltas (<= 24 KiB each) to legacy viewers only,
        // capped to a 2 ms wall-time budget per tick so legacy viewers never stall the server thread.
        int liveSent = 0;
        int emptyAttempts = 0;
        final int maxEmptyAttempts = 8;
        final long legacyEncodeDeadlineNanos = System.nanoTime() + 2_000_000L;
        while (liveSent < maxLive && totalPacketsSent < maxPacketsThisTick && buf.hasDirtyTiles()) {
            if (liveSent > 0 && System.nanoTime() >= legacyEncodeDeadlineNanos) {
                break;
            }
            boolean useFastRgb565 = turbo && buf.getDirtyTileCount() > TURBO_FAST_MOTION_DIRTY_THRESHOLD;
            ScreenT4Buffer.EncodedBatch batch = buf
                .encodeDirtyBatch(batchHint, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES, allowCleanCopy, useFastRgb565);
            if (batch == null) {
                if (!buf.hasDirtyTiles() || ++emptyAttempts >= maxEmptyAttempts) {
                    break;
                }
                continue;
            }
            PacketScreenT4Tile pkt = new PacketScreenT4Tile(
                xCoord,
                yCoord,
                zCoord,
                batch.width,
                batch.height,
                batch.sequence,
                batch.payload);
            for (int i = 0; i < legacyRecipients.size(); i++) {
                sendTilePacketToPlayer(pkt, legacyRecipients.get(i));
            }
            liveSent++;
            totalPacketsSent++;
        }

        // 2. Drain progressive per-player full-sync queues for legacy viewers without bandwidth spikes.
        if (totalPacketsSent < maxPacketsThisTick) {
            List<UUID> queuedIds;
            synchronized (syncStateLock) {
                queuedIds = fullSyncQueues.isEmpty() ? null : new ArrayList<UUID>(fullSyncQueues.keySet());
            }
            if (queuedIds != null) {
                int syncSent = 0;
                int currentResGen = buf.getResolutionGeneration();
                Map<UUID, EntityPlayerMP> byUuid = new HashMap<UUID, EntityPlayerMP>(legacyRecipients.size());
                for (int i = 0; i < legacyRecipients.size(); i++) {
                    EntityPlayerMP p = legacyRecipients.get(i);
                    byUuid.put(p.getUniqueID(), p);
                }

                for (int i = 0; i < queuedIds.size() && syncSent < maxSync
                    && totalPacketsSent < maxPacketsThisTick; i++) {
                    UUID playerId = queuedIds.get(i);
                    EntityPlayerMP player = byUuid.get(playerId);
                    if (player == null) {
                        synchronized (syncStateLock) {
                            fullSyncQueues.remove(playerId);
                        }
                        continue;
                    }
                    int[] tileOrder;
                    int startIndex;
                    int cursorResGen;
                    synchronized (syncStateLock) {
                        PlayerSyncCursor cursor = fullSyncQueues.get(playerId);
                        if (cursor == null) {
                            continue;
                        }
                        if (cursor.resolutionGen != currentResGen) {
                            cursor = new PlayerSyncCursor(buf.getTotalTiles(), currentResGen);
                            fullSyncQueues.put(playerId, cursor);
                        }
                        if (cursor.nextIndex >= cursor.tileOrder.length) {
                            fullSyncQueues.remove(playerId);
                            continue;
                        }
                        tileOrder = cursor.tileOrder;
                        startIndex = cursor.nextIndex;
                        cursorResGen = cursor.resolutionGen;
                    }
                    ScreenT4Buffer.EncodedBatch batch = buf
                        .encodeTilesBatch(tileOrder, startIndex, batchHint, ScreenT4Buffer.MAX_PACKET_PAYLOAD_BYTES);
                    if (batch == null || batch.tileCount <= 0) {
                        synchronized (syncStateLock) {
                            PlayerSyncCursor cur = fullSyncQueues.get(playerId);
                            if (cur != null && cur.resolutionGen == cursorResGen && cur.nextIndex == startIndex) {
                                fullSyncQueues.remove(playerId);
                            }
                        }
                        continue;
                    }
                    synchronized (syncStateLock) {
                        PlayerSyncCursor cur = fullSyncQueues.get(playerId);
                        if (cur != null && cur.resolutionGen == cursorResGen && cur.nextIndex == startIndex) {
                            cur.nextIndex += batch.tileCount;
                            if (cur.nextIndex >= cur.tileOrder.length) {
                                fullSyncQueues.remove(playerId);
                            }
                        }
                    }
                    PacketScreenT4Tile pkt = new PacketScreenT4Tile(
                        xCoord,
                        yCoord,
                        zCoord,
                        batch.width,
                        batch.height,
                        batch.sequence,
                        batch.payload);
                    sendTilePacketToPlayer(pkt, player);
                    syncSent++;
                    totalPacketsSent++;
                }
            }
        }
    }

    /**
     * Dispatches an encoded tile delta packet to a recipient player. Protected so headless unit
     * tests can stress-test server-tick sync concurrently with Netty packet handlers.
     */
    protected void sendTilePacketToPlayer(PacketScreenT4Tile pkt, EntityPlayerMP player) {
        ScreenT4Packets.getChannel()
            .sendTo(pkt, player);
    }

    /**
     * Dispatches an encoded Stream V3 chunk packet to a recipient player. Protected so headless
     * unit tests can capture and verify streaming transport without a full Netty stack.
     */
    protected void sendStreamChunkToPlayer(PacketScreenT4StreamChunk pkt, EntityPlayerMP player) {
        ScreenT4Packets.getChannel()
            .sendTo(pkt, player);
    }

    private List<EntityPlayerMP> collectNearbyRecipients() {
        List<EntityPlayerMP> out = new ArrayList<EntityPlayerMP>(4);
        if (worldObj == null || worldObj.playerEntities == null) {
            return out;
        }
        Set<UUID> guiSnapshot;
        synchronized (syncStateLock) {
            guiSnapshot = guiOpenPlayers.isEmpty() ? null : new HashSet<UUID>(guiOpenPlayers);
        }
        Set<UUID> seenGui = (guiSnapshot != null) ? new HashSet<UUID>() : null;
        List<EntityPlayer> players = worldObj.playerEntities;
        for (int i = 0; i < players.size(); i++) {
            EntityPlayer obj = players.get(i);
            if (!(obj instanceof EntityPlayerMP)) {
                continue;
            }
            EntityPlayerMP mp = (EntityPlayerMP) obj;
            UUID id = mp.getUniqueID();
            double distSq = getDistanceSqToMultiBlock(mp.posX, mp.posY, mp.posZ);
            boolean hasGuiOpen = (guiSnapshot != null && guiSnapshot.contains(id));
            if (hasGuiOpen && distSq <= PacketScreenT4Input.MAX_INPUT_DIST_SQ) {
                seenGui.add(id);
                out.add(mp);
            } else if (distSq <= VIEW_RANGE_SQ) {
                out.add(mp);
            }
        }
        if (guiSnapshot != null) {
            List<UUID> prunedGuiPlayers = null;
            synchronized (syncStateLock) {
                for (UUID snapId : guiSnapshot) {
                    if (!seenGui.contains(snapId)) {
                        if (guiOpenPlayers.remove(snapId)) {
                            ScreenT4ClientStream st = clientStreams.get(snapId);
                            if (st != null) {
                                st.setGuiOpen(false);
                            }
                            if (prunedGuiPlayers == null) {
                                prunedGuiPlayers = new ArrayList<UUID>(2);
                            }
                            prunedGuiPlayers.add(snapId);
                        }
                    }
                }
            }
            if (prunedGuiPlayers != null) {
                for (int i = 0; i < prunedGuiPlayers.size(); i++) {
                    notifyGuiClosedToInputBackends(prunedGuiPlayers.get(i));
                }
            }
        }
        return out;
    }

    private void notifyGuiClosedToInputBackends(UUID playerId) {
        Arrays.fill(this.serverHeldKeys, false);
        InputListener listener = this.inputListener;
        if (listener instanceof GuiLifecycleInputListener) {
            ((GuiLifecycleInputListener) listener).onGuiClosed(playerId);
        }
        VirtioInputDevice virtio = this.attachedVirtioInput;
        if (virtio != null) {
            virtio.releaseAllPressedKeys();
            virtio.releaseAllPressedButtons();
        }
    }

    private void notifyReleaseAllToInputBackends(UUID playerId) {
        Arrays.fill(this.serverHeldKeys, false);
        InputListener listener = this.inputListener;
        if (listener instanceof InputReleaseListener) {
            ((InputReleaseListener) listener).onReleaseAllInputs(playerId);
        } else if (listener instanceof GuiLifecycleInputListener) {
            ((GuiLifecycleInputListener) listener).onGuiClosed(playerId);
        }
        VirtioInputDevice virtio = this.attachedVirtioInput;
        if (virtio != null) {
            virtio.releaseAllPressedKeys();
            virtio.releaseAllPressedButtons();
        }
    }

    /**
     * Enqueues a progressive full-frame sync for {@code player}, ignoring duplicate requests while
     * an active cursor for the same resolution is already streaming or within the anti-spam cooldown.
     */
    public void requestPlayerFullSync(EntityPlayerMP player) {
        if (player == null || worldObj == null || worldObj.isRemote) {
            return;
        }
        TileEntityScreenT4 orig = getOrigin();
        if (orig != this) {
            orig.requestPlayerFullSync(player);
            return;
        }
        ScreenT4Buffer buf = ensureBufferAllocated();
        UUID id = player.getUniqueID();
        int resGen = buf.getResolutionGeneration();
        int totalTiles = buf.getTotalTiles();
        long nowTick = worldObj.getTotalWorldTime();
        synchronized (syncStateLock) {
            PlayerSyncCursor existing = fullSyncQueues.get(id);
            if (existing != null && existing.resolutionGen == resGen
                && existing.nextIndex < existing.tileOrder.length) {
                return;
            }
            Long lastTick = lastFullSyncTick.get(id);
            Integer lastGen = lastFullSyncResGen.get(id);
            if (lastTick != null && lastGen != null
                && lastGen.intValue() == resGen
                && (nowTick - lastTick.longValue()) >= 0L
                && (nowTick - lastTick.longValue()) < FULL_SYNC_COOLDOWN_TICKS) {
                return;
            }
            lastFullSyncTick.put(id, Long.valueOf(nowTick));
            lastFullSyncResGen.put(id, Integer.valueOf(resGen));
            viewerFirstSeenTick.remove(id);
            fullSyncQueues.put(id, new PlayerSyncCursor(totalTiles, resGen));
            if (knownSyncedViewers.size() < 256) {
                knownSyncedViewers.add(id);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Server-side control dispatch (Mode / Resolution / Auto-Res from GuiScreenT4)
    // -------------------------------------------------------------------------

    public void handlePlayerControl(EntityPlayerMP player, byte action, int arg0, int arg1) {
        if (worldObj == null || worldObj.isRemote) {
            return;
        }
        TileEntityScreenT4 orig = getOrigin();
        if (orig != this) {
            orig.handlePlayerControl(player, action, arg0, arg1);
            return;
        }
        ScreenT4Buffer buf = ensureBufferAllocated();
        if (action == PacketScreenT4Control.ACTION_SET_MODE) {
            if (arg0 == ScreenT4Buffer.MODE_AUTO || arg0 == ScreenT4Buffer.MODE_TEXT
                || arg0 == ScreenT4Buffer.MODE_PIXEL) {
                buf.setDisplayMode(arg0);
                markDirty();
                notifyMultiBlockUpdate();
            }
        } else if (action == PacketScreenT4Control.ACTION_SET_RESOLUTION) {
            if (ScreenT4Buffer.isValidResolution(arg0, arg1)) {
                this.autoResolution = false;
                boolean changed = (buf.getWidth() != arg0 || buf.getHeight() != arg1);
                buf.setResolution(arg0, arg1);
                if (changed) {
                    onResolutionChanged(arg0, arg1);
                }
                markDirty();
                notifyMultiBlockUpdate();
                if (player != null) {
                    requestPlayerFullSync(player);
                }
            }
        } else if (action == PacketScreenT4Control.ACTION_SET_AUTO_RES) {
            this.autoResolution = true;
            applyAutoResolutionIfEnabled();
            markDirty();
            notifyMultiBlockUpdate();
            if (player != null) {
                requestPlayerFullSync(player);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Server-side input dispatch (VirtioInput + UART + InputListener + OC signals)
    // -------------------------------------------------------------------------

    @Override
    public void handleRemoteTerminalControl(EntityPlayerMP player, byte action, int arg0, int arg1) {
        handlePlayerControl(player, action, arg0, arg1);
    }

    @Override
    public void handleRemoteTerminalInput(EntityPlayerMP player, byte eventType, int arg0, int arg1, char typedChar,
        byte modifiers) {
        handlePlayerInputInternal(player, eventType, arg0, arg1, typedChar, modifiers, true);
    }

    public void handlePlayerInput(EntityPlayerMP player, byte eventType, int arg0, int arg1, char typedChar,
        byte modifiers) {
        handlePlayerInputInternal(player, eventType, arg0, arg1, typedChar, modifiers, false);
    }

    private void handlePlayerInputInternal(EntityPlayerMP player, byte eventType, int arg0, int arg1, char typedChar,
        byte modifiers, boolean remoteTerminal) {
        if (worldObj == null || worldObj.isRemote || player == null) {
            return;
        }
        TileEntityScreenT4 orig = getOrigin();
        if (orig != this) {
            orig.handlePlayerInputInternal(player, eventType, arg0, arg1, typedChar, modifiers, remoteTerminal);
            return;
        }
        ScreenT4Buffer buf = ensureBufferAllocated();
        UUID playerId = player.getUniqueID();
        int fbWidth = buf.getWidth();
        int fbHeight = buf.getHeight();
        String playerName = player.getCommandSenderName();

        if (eventType == PacketScreenT4Input.TYPE_GUI_OPEN) {
            if (remoteTerminal) {
                return;
            }
            boolean usesStreamV3;
            synchronized (syncStateLock) {
                guiOpenPlayers.add(playerId);
                ScreenT4ClientStream st = clientStreams.get(playerId);
                usesStreamV3 = (st != null && !st.isClosed());
                if (usesStreamV3) {
                    st.setGuiOpen(true);
                }
            }
            if (!usesStreamV3) {
                requestPlayerFullSync(player);
            }
            return;
        }
        if (eventType == PacketScreenT4Input.TYPE_GUI_CLOSE) {
            if (!remoteTerminal) {
                synchronized (syncStateLock) {
                    guiOpenPlayers.remove(playerId);
                    ScreenT4ClientStream st = clientStreams.get(playerId);
                    if (st != null) {
                        st.setGuiOpen(false);
                    }
                }
            }
            notifyGuiClosedToInputBackends(playerId);
            return;
        }
        if (eventType == PacketScreenT4Input.TYPE_RELEASE_ALL) {
            // Always honor RELEASE_ALL even when no OC Keyboard is attached so breaking a keyboard
            // mid-press or exiting capture never leaves keys or buttons stuck in the VM.
            notifyReleaseAllToInputBackends(playerId);
            return;
        }

        InputListener listener = this.inputListener;
        VirtioInputDevice virtio = this.attachedVirtioInput;
        Uart16550Device uart = this.attachedUart;

        if (eventType == PacketScreenT4Input.TYPE_KEY_DOWN || eventType == PacketScreenT4Input.TYPE_KEY_UP) {
            boolean pressed = (eventType == PacketScreenT4Input.TYPE_KEY_DOWN);
            int lwjglKey = arg0 & 0xFF;
            int linuxKey = VirtioInputDevice.lwjglToLinuxKey(lwjglKey);
            int mods = modifiers & 0xFF;
            // Authoritative server gate matching native OC screens: physical wall-screen keyboard
            // input requires an attached OC Keyboard block adjacent to any block of this T4
            // multiblock screen (Smart Terminal provides its own built-in handheld keyboard).
            // Allow key-up releases for keys that were already pressed if the keyboard was removed
            // mid-hold so VM input backends never get stuck.
            if (!remoteTerminal && !hasKeyboard()) {
                if (pressed || (listener == null && virtio == null)) {
                    return;
                }
                boolean wasHeld = (lwjglKey > 0 && lwjglKey < serverHeldKeys.length && serverHeldKeys[lwjglKey])
                    || (virtio != null && linuxKey > 0 && virtio.isKeyPressed(linuxKey));
                if (!wasHeld) {
                    return;
                }
                if (lwjglKey > 0 && lwjglKey < serverHeldKeys.length) {
                    serverHeldKeys[lwjglKey] = false;
                }
                if (listener != null) {
                    listener.onKeyEvent(lwjglKey, linuxKey, typedChar, false, mods);
                }
                if (virtio != null && linuxKey > 0) {
                    virtio.pushKey(linuxKey, false);
                }
                return;
            }
            if (lwjglKey > 0 && lwjglKey < serverHeldKeys.length) {
                serverHeldKeys[lwjglKey] = pressed;
            }

            if (listener != null) {
                listener.onKeyEvent(lwjglKey, linuxKey, typedChar, pressed, mods);
            }
            if (virtio != null && linuxKey > 0) {
                virtio.pushKey(linuxKey, pressed);
            }
            if (uart != null && pressed) {
                forwardKeyToUart(uart, lwjglKey, typedChar, mods);
            }
            // When driven by an active RISC-V Linux VM (listener != null), do NOT broadcast
            // key_down/key_up over the OC cable network (prevents duplicate delivery into the VM
            // and stops leaking keystrokes to other computers sharing the cable).
            if (listener == null && screenNode != null && screenNode.network() != null) {
                screenNode.sendToReachable(
                    "computer.signal",
                    pressed ? "key_down" : "key_up",
                    screenNode.address(),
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
            }
            if (virtio != null) {
                virtio.pushMouseMovePixel(px, py, fbWidth, fbHeight);
            }
            if (listener == null && screenNode != null && screenNode.network() != null && heldButton >= 0) {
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
            }
            if (virtio != null) {
                virtio.pushMouseMovePixel(px, py, fbWidth, fbHeight);
                virtio.pushMouseButton(button, pressed);
            }
            if (listener == null && screenNode != null && screenNode.network() != null) {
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
            int delta = modifiers; // signed byte
            int keyMods = typedChar & PacketScreenT4Input.MOUSE_KEY_MODS_MASK;
            if (listener != null) {
                listener.onMouseScroll(delta, px, py, fbWidth, fbHeight, keyMods);
            }
            if (virtio != null) {
                virtio.pushMouseMovePixel(px, py, fbWidth, fbHeight);
                virtio.pushMouseWheel(delta);
            }
            if (listener == null && screenNode != null && screenNode.network() != null) {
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
        if (playerId == null || utf8Bytes <= 0 || utf8Bytes > CLIPBOARD_RATE_BURST_BYTES) {
            return false;
        }
        synchronized (syncStateLock) {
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
                bucket = new ClipboardRateBucket(CLIPBOARD_RATE_BURST_BYTES, nowNanos);
                clipboardRateBuckets.put(playerId, bucket);
            } else {
                long elapsedNanos = nowNanos - bucket.lastNanos;
                if (elapsedNanos > 0L) {
                    double refill = (elapsedNanos * (double) CLIPBOARD_RATE_REFILL_BYTES_PER_SEC) / 1_000_000_000.0D;
                    bucket.tokens = Math.min(CLIPBOARD_RATE_BURST_BYTES, bucket.tokens + refill);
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

    /**
     * Handles a validated client clipboard paste chunk on the server thread.
     *
     * <p>
     * Authoritatively enforces {@link #hasKeyboard()} and per-player token-bucket rate limiting on
     * the multiblock origin. When an active VM listener is bound, dispatches exclusively to it
     * without broadcasting over the OpenComputers cable (strict Multi-TTY isolation); when no
     * listener is attached, emits a standard OpenComputers {@code "clipboard"} signal for OpenOS
     * Lua / bare-metal guests.
     */
    @Override
    public void handleRemoteTerminalClipboard(EntityPlayerMP player, String text, boolean start, boolean end) {
        handlePlayerClipboardInternal(player, text, start, end, System.nanoTime(), true);
    }

    public void handlePlayerClipboard(EntityPlayerMP player, String text, boolean start, boolean end) {
        handlePlayerClipboardInternal(player, text, start, end, System.nanoTime(), false);
    }

    void handlePlayerClipboard(EntityPlayerMP player, String text, boolean start, boolean end, long nowNanos) {
        handlePlayerClipboardInternal(player, text, start, end, nowNanos, false);
    }

    private void handlePlayerClipboardInternal(EntityPlayerMP player, String text, boolean start, boolean end,
        long nowNanos, boolean remoteTerminal) {
        if (worldObj == null || worldObj.isRemote || player == null || text == null || text.isEmpty()) {
            return;
        }
        TileEntityScreenT4 orig = getOrigin();
        if (orig != this) {
            orig.handlePlayerClipboardInternal(player, text, start, end, nowNanos, remoteTerminal);
            return;
        }
        if (!remoteTerminal && !hasKeyboard()) {
            return;
        }
        byte[] utf8 = text.getBytes(StandardCharsets.UTF_8);
        if (utf8.length == 0 || utf8.length > PacketScreenT4Clipboard.MAX_CHUNK_UTF8_BYTES) {
            return;
        }
        if (!tryConsumeClipboardQuota(player.getUniqueID(), utf8.length, nowNanos)) {
            return;
        }

        String playerName = player.getCommandSenderName();
        InputListener listener = this.inputListener;
        VirtioInputDevice virtio = this.attachedVirtioInput;
        Uart16550Device uart = this.attachedUart;

        if (listener instanceof ClipboardInputListener) {
            ((ClipboardInputListener) listener).onClipboard(text, playerName, start, end);
        }
        if (virtio != null) {
            String normalized = PacketScreenT4Clipboard.normalizeLf(text);
            int maxChars = Math.min(normalized.length(), 128);
            for (int i = 0; i < maxChars; i++) {
                virtio.pushAsciiChar(normalized.charAt(i));
            }
        }
        if (uart != null) {
            String sanitized = OcConsoleBridge.sanitizeClipboardForTerminal(text);
            if (!sanitized.isEmpty()) {
                byte[] sanitizedBytes = sanitized.getBytes(StandardCharsets.UTF_8);
                int avail = uart.getAvailableRxSpace();
                if (avail > 0) {
                    int take = Uart16550Device
                        .truncateUtf8Boundary(sanitizedBytes, Math.min(sanitizedBytes.length, avail));
                    if (take > 0) {
                        if (take == sanitizedBytes.length) {
                            uart.pushRxBytes(sanitizedBytes);
                        } else {
                            uart.pushRxBytes(Arrays.copyOf(sanitizedBytes, take));
                        }
                    }
                }
            }
        }
        // Strict Multi-TTY isolation: when a VM listener is attached (listener != null), NEVER
        // broadcast clipboard text over the OC cable network.
        if (listener == null && screenNode != null && screenNode.network() != null) {
            screenNode.sendToReachable(
                "computer.signal",
                "clipboard",
                screenNode.address(),
                PacketScreenT4Clipboard.normalizeLf(text),
                playerName);
        }
    }

    /**
     * Translates an LWJGL 2 key press into ANSI/VT100 serial bytes for {@link Uart16550Device}
     * (so serial console / GRUB / shell input works seamlessly from {@code GuiScreenT4}).
     */
    public static void forwardKeyToUart(Uart16550Device uart, int lwjglKey, char typedChar, int modifiers) {
        forwardKeyToUart(uart, lwjglKey, typedChar, modifiers, false);
    }

    /**
     * Translates an LWJGL 2 key press into ANSI/VT100/xterm serial bytes for
     * {@link Uart16550Device}, honoring VT100 {@code DECCKM} application cursor key mode when
     * {@code appCursorKeys} is set.
     */
    public static void forwardKeyToUart(Uart16550Device uart, int lwjglKey, char typedChar, int modifiers,
        boolean appCursorKeys) {
        if (uart == null) {
            return;
        }
        byte[] seq = encodeConsoleKeyBytes(lwjglKey, typedChar, modifiers, appCursorKeys);
        if (seq != null && seq.length > 0) {
            for (int i = 0; i < seq.length; i++) {
                uart.pushRxByte(seq[i] & 0xFF);
            }
        }
    }

    /**
     * Encodes an LWJGL 2 key press into ANSI/VT100/xterm byte sequence for Text-Mode consoles
     * (shared by {@link #forwardKeyToUart} and {@code RiscVArchitecture.encodeKeyForConsole}).
     *
     * <p>
     * Supports {@code Shift+Tab} ({@code ESC[Z}), xterm modified arrows/Home/End/Ins/Del/PgUp/PgDn
     * and {@code F1..F12} ({@code mod = 1 + (S?1:0) + (A?2:0) + (C?4:0)}), {@code Alt+Enter}/
     * {@code Alt+Tab}/{@code Alt+ESC}/{@code Alt+digit/symbol/Shift+letter}, and NumLock-OFF
     * Numpad navigation when {@code typedChar == '\0'}. Dedicated-server safe (zero LWJGL imports).
     */
    public static byte[] encodeConsoleKeyBytes(int lwjglKey, char typedChar, int modifiers, boolean appCursorKeys) {
        boolean shift = (modifiers & PacketScreenT4Input.MOD_SHIFT) != 0;
        boolean ctrl = (modifiers & PacketScreenT4Input.MOD_CTRL) != 0;
        boolean alt = (modifiers & PacketScreenT4Input.MOD_ALT) != 0;
        int xtermMod = 1 + (shift ? 1 : 0) + (alt ? 2 : 0) + (ctrl ? 4 : 0);

        int effectiveKey = (typedChar == '\0') ? remapNumLockOffKey(lwjglKey) : lwjglKey;
        switch (effectiveKey) {
            case 1: // ESC
                return alt ? new byte[] { 0x1B, 0x1B } : new byte[] { 0x1B };
            case 14: // BACKSPACE
                return alt ? new byte[] { 0x1B, 0x7F } : new byte[] { 0x7F };
            case 15: // TAB
                if (shift) {
                    return (alt ? "\u001B\u001B[Z" : "\u001B[Z").getBytes(StandardCharsets.US_ASCII);
                }
                return alt ? new byte[] { 0x1B, '\t' } : new byte[] { '\t' };
            case 28: // RETURN
            case 156: // NUMPADENTER
                return alt ? new byte[] { 0x1B, '\r' } : new byte[] { '\r' };
            case 199: // HOME
                return encodeXtermCursorKey('H', xtermMod, appCursorKeys);
            case 200: // UP
                return encodeXtermCursorKey('A', xtermMod, appCursorKeys);
            case 201: // PGUP
                return encodeXtermTildeKey(5, xtermMod);
            case 203: // LEFT
                return encodeXtermCursorKey('D', xtermMod, appCursorKeys);
            case 205: // RIGHT
                return encodeXtermCursorKey('C', xtermMod, appCursorKeys);
            case 207: // END
                return encodeXtermCursorKey('F', xtermMod, appCursorKeys);
            case 208: // DOWN
                return encodeXtermCursorKey('B', xtermMod, appCursorKeys);
            case 209: // PGDN
                return encodeXtermTildeKey(6, xtermMod);
            case 210: // INSERT
                return encodeXtermTildeKey(2, xtermMod);
            case 211: // DELETE
                return encodeXtermTildeKey(3, xtermMod);
            case 59: // F1
                return encodeXtermSs3FuncKey('P', xtermMod);
            case 60: // F2
                return encodeXtermSs3FuncKey('Q', xtermMod);
            case 61: // F3
                return encodeXtermSs3FuncKey('R', xtermMod);
            case 62: // F4
                return encodeXtermSs3FuncKey('S', xtermMod);
            case 63: // F5
                return encodeXtermTildeKey(15, xtermMod);
            case 64: // F6
                return encodeXtermTildeKey(17, xtermMod);
            case 65: // F7
                return encodeXtermTildeKey(18, xtermMod);
            case 66: // F8
                return encodeXtermTildeKey(19, xtermMod);
            case 67: // F9
                return encodeXtermTildeKey(20, xtermMod);
            case 68: // F10
                return encodeXtermTildeKey(21, xtermMod);
            case 87: // F11
                return encodeXtermTildeKey(23, xtermMod);
            case 88: // F12
                return encodeXtermTildeKey(24, xtermMod);
            default:
                break;
        }
        if (ctrl) {
            int ctrlByte = resolveCtrlByte(lwjglKey, typedChar);
            if (ctrlByte >= 0) {
                if (alt) {
                    return new byte[] { 0x1B, (byte) ctrlByte };
                }
                return new byte[] { (byte) ctrlByte };
            }
        }
        if (typedChar >= 0x20 && typedChar <= 0x7E) {
            if (alt) {
                return new byte[] { 0x1B, (byte) typedChar };
            }
            return new byte[] { (byte) typedChar };
        }
        if (alt && !ctrl) {
            int altAscii = lwjglKeyToAltFallbackAscii(lwjglKey, shift);
            if (altAscii > 0) {
                return new byte[] { 0x1B, (byte) altAscii };
            }
        }
        if (typedChar >= 0x80) {
            return String.valueOf(typedChar)
                .getBytes(StandardCharsets.UTF_8);
        }
        return null;
    }

    private static int remapNumLockOffKey(int lwjglKey) {
        switch (lwjglKey) {
            case 71: // KEY_NUMPAD7 -> HOME
                return 199;
            case 72: // KEY_NUMPAD8 -> UP
                return 200;
            case 73: // KEY_NUMPAD9 -> PGUP
                return 201;
            case 75: // KEY_NUMPAD4 -> LEFT
                return 203;
            case 77: // KEY_NUMPAD6 -> RIGHT
                return 205;
            case 79: // KEY_NUMPAD1 -> END
                return 207;
            case 80: // KEY_NUMPAD2 -> DOWN
                return 208;
            case 81: // KEY_NUMPAD3 -> PGDN
                return 209;
            case 82: // KEY_NUMPAD0 -> INSERT
                return 210;
            case 83: // KEY_DECIMAL -> DELETE
                return 211;
            default:
                return lwjglKey;
        }
    }

    private static byte[] encodeXtermCursorKey(char finalChar, int xtermMod, boolean appCursorKeys) {
        String seq;
        if (xtermMod <= 1) {
            seq = (appCursorKeys ? "\u001BO" : "\u001B[") + finalChar;
        } else {
            seq = "\u001B[1;" + xtermMod + finalChar;
        }
        return seq.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] encodeXtermSs3FuncKey(char finalChar, int xtermMod) {
        String seq = (xtermMod <= 1) ? ("\u001BO" + finalChar) : ("\u001B[1;" + xtermMod + finalChar);
        return seq.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] encodeXtermTildeKey(int num, int xtermMod) {
        String seq = (xtermMod <= 1) ? ("\u001B[" + num + "~") : ("\u001B[" + num + ";" + xtermMod + "~");
        return seq.getBytes(StandardCharsets.US_ASCII);
    }

    private static int lwjglKeyToAltFallbackAscii(int lwjglKey, boolean shift) {
        int letter = lwjglKeyToLowerAsciiLetter(lwjglKey);
        if (letter > 0) {
            return shift ? (letter - ('a' - 'A')) : letter;
        }
        switch (lwjglKey) {
            case 2:
                return shift ? '!' : '1';
            case 3:
                return shift ? '@' : '2';
            case 4:
                return shift ? '#' : '3';
            case 5:
                return shift ? '$' : '4';
            case 6:
                return shift ? '%' : '5';
            case 7:
                return shift ? '^' : '6';
            case 8:
                return shift ? '&' : '7';
            case 9:
                return shift ? '*' : '8';
            case 10:
                return shift ? '(' : '9';
            case 11:
                return shift ? ')' : '0';
            case 12:
                return shift ? '_' : '-';
            case 13:
                return shift ? '+' : '=';
            case 26:
                return shift ? '{' : '[';
            case 27:
                return shift ? '}' : ']';
            case 39:
                return shift ? ':' : ';';
            case 40:
                return shift ? '"' : '\'';
            case 41:
                return shift ? '~' : '`';
            case 43:
                return shift ? '|' : '\\';
            case 51:
                return shift ? '<' : ',';
            case 52:
                return shift ? '>' : '.';
            case 53:
                return shift ? '?' : '/';
            case 57:
                return ' ';
            default:
                return -1;
        }
    }

    /**
     * Resolves an ASCII control character ({@code 0x00..0x1F}) when {@code Ctrl} is held, handling
     * {@code Ctrl+A..Z}, {@code Ctrl+[@\^_]}, and {@code Ctrl+Space} ({@code 0x00}) reliably even
     * under LWJGL3ify or non-US X11 layouts where {@code typedChar} is {@code '\0'}, unshifted
     * ASCII, or non-Latin. Returns {@code -1} if the key does not map to a control byte.
     */
    public static int resolveCtrlByte(int lwjglKey, char typedChar) {
        if (typedChar >= 1 && typedChar <= 31) {
            return typedChar;
        }
        if (typedChar >= 'a' && typedChar <= 'z') {
            return typedChar - 'a' + 1;
        }
        if (typedChar >= 'A' && typedChar <= 'Z') {
            return typedChar - 'A' + 1;
        }
        if (typedChar == ' ' || typedChar == '@') {
            return 0x00;
        }
        if (typedChar == '[') {
            return 0x1B;
        }
        if (typedChar == '\\') {
            return 0x1C;
        }
        if (typedChar == ']') {
            return 0x1D;
        }
        if (typedChar == '^') {
            return 0x1E;
        }
        if (typedChar == '_') {
            return 0x1F;
        }
        int letter = lwjglKeyToLowerAsciiLetter(lwjglKey);
        if (letter >= 'a' && letter <= 'z') {
            return letter - 'a' + 1;
        }
        switch (lwjglKey) {
            case 57: // KEY_SPACE -> NUL (0x00)
            case 3: // KEY_2 (Ctrl+2 / Ctrl+@) -> NUL (0x00)
                return 0x00;
            case 26: // KEY_LBRACKET -> ESC (0x1B)
                return 0x1B;
            case 43: // KEY_BACKSLASH -> FS (0x1C)
                return 0x1C;
            case 27: // KEY_RBRACKET -> GS (0x1D)
                return 0x1D;
            case 7: // KEY_6 (Ctrl+6 / Ctrl+^) -> RS (0x1E)
                return 0x1E;
            case 12: // KEY_MINUS (Ctrl+- / Ctrl+_) -> US (0x1F)
                return 0x1F;
            default:
                return -1;
        }
    }

    /**
     * Maps LWJGL 2 letter scancodes ({@code KEY_A..KEY_Z}) to lowercase ASCII {@code 'a'..'z'},
     * or {@code -1} if not a letter scancode. Dedicated-server safe (zero LWJGL imports).
     */
    public static int lwjglKeyToLowerAsciiLetter(int lwjglKey) {
        switch (lwjglKey) {
            case 30:
                return 'a';
            case 48:
                return 'b';
            case 46:
                return 'c';
            case 32:
                return 'd';
            case 18:
                return 'e';
            case 33:
                return 'f';
            case 34:
                return 'g';
            case 35:
                return 'h';
            case 23:
                return 'i';
            case 36:
                return 'j';
            case 37:
                return 'k';
            case 38:
                return 'l';
            case 50:
                return 'm';
            case 49:
                return 'n';
            case 24:
                return 'o';
            case 25:
                return 'p';
            case 16:
                return 'q';
            case 19:
                return 'r';
            case 31:
                return 's';
            case 20:
                return 't';
            case 22:
                return 'u';
            case 47:
                return 'v';
            case 17:
                return 'w';
            case 45:
                return 'x';
            case 21:
                return 'y';
            case 44:
                return 'z';
            default:
                return -1;
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle & OpenComputers Environment / SidedEnvironment
    // -------------------------------------------------------------------------

    @Override
    public void validate() {
        super.validate();
        this.chunkUnloaded = false;
    }

    @Override
    public void onChunkUnload() {
        super.onChunkUnload();
        this.chunkUnloaded = true;
        // Cleanly detach surviving loaded multiblock members across chunk boundaries without
        // touching unloaded chunks or leaving dangling references to this unloading TileEntity;
        // deferred shouldCheckMultiBlock re-links loaded neighbors on their next tick.
        TileEntityScreenT4 rawOrig = this.origin;
        if (rawOrig == this) {
            detachRemainingMembersForRebuild(this, true);
        } else if (rawOrig != null && !rawOrig.isUnloadedOrInvalid()) {
            rawOrig.detachRemainingMembersForRebuild(this, false);
            synchronized (this.topologyLock) {
                this.screens.clear();
                this.origin = this;
                this.mbWidth = 1;
                this.mbHeight = 1;
                this.localX = 0;
                this.localY = 0;
            }
        } else {
            synchronized (this.topologyLock) {
                this.screens.clear();
                this.origin = this;
                this.mbWidth = 1;
                this.mbHeight = 1;
                this.localX = 0;
                this.localY = 0;
            }
        }
        teardown();
    }

    @Override
    public void invalidate() {
        super.invalidate();
        teardown();
    }

    private void teardown() {
        if (worldObj != null && worldObj.isRemote && OcRiscVMod.proxy != null) {
            OcRiscVMod.proxy.onScreenT4Unloaded(this);
        }
        if (screenNode != null) {
            screenNode.remove();
        }
        addedToNetwork = false;
        pendingControls.clear();
        synchronized (syncStateLock) {
            guiOpenPlayers.clear();
            remoteTerminalViewers.clear();
            activeViewers.clear();
            knownSyncedViewers.clear();
            fullSyncQueues.clear();
            lastFullSyncTick.clear();
            lastFullSyncResGen.clear();
            viewerFirstSeenTick.clear();
            clipboardRateBuckets.clear();
        }
        closeAndClearClientStreams();
        unregisterDirectSwapchain();
        inputListener = null;
        attachedVirtioInput = null;
        attachedUart = null;
        lastWriterNodeAddress = null;
    }

    @Override
    public Node node() {
        return screenNode;
    }

    @Override
    public Node sidedNode(ForgeDirection side) {
        if (canConnectStandardSide(side)) {
            return screenNode;
        }
        // Match native OC Screen.sidedNode: allow a keyboard mounted directly on the front face
        // to connect to this screen's network node.
        if (side != null && side != ForgeDirection.UNKNOWN) {
            TileEntity neighbor = getTileEntityAt(xCoord + side.offsetX, yCoord + side.offsetY, zCoord + side.offsetZ);
            if (isAttachedOcKeyboard(neighbor, side.getOpposite())) {
                return screenNode;
            }
        }
        return null;
    }

    private boolean canConnectStandardSide(ForgeDirection side) {
        if (side == null || side == ForgeDirection.UNKNOWN) {
            return true;
        }
        return side != getFrontDirection();
    }

    @Override
    @SideOnly(Side.CLIENT)
    public boolean canConnect(ForgeDirection side) {
        return canConnectStandardSide(side);
    }

    @Override
    public void onConnect(Node node) {
        // No special action required on connect.
    }

    @Override
    public void onDisconnect(Node node) {
        // No special action required on disconnect.
    }

    @Override
    public void onMessage(Message message) {
        if (message == null || !"computer.stopped".equals(message.name())) {
            return;
        }
        TileEntityScreenT4 orig = getOrigin();
        if (orig != this || orig.inputListener != null) {
            return;
        }
        Node sender = message.source();
        String senderAddr = (sender != null) ? sender.address() : null;
        String writerAddr = orig.lastWriterNodeAddress;
        if (senderAddr != null && senderAddr.equals(writerAddr)) {
            orig.lastWriterNodeAddress = null;
            orig.deactivateDirectSwapchain();
            orig.ensureBufferAllocated()
                .clear(0x000000);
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
                getOrigin().lastWriterNodeAddress = addr;
            }
        }
    }

    // -------------------------------------------------------------------------
    // NBT & description packet synchronization
    // -------------------------------------------------------------------------

    @Override
    public void readFromNBT(NBTTagCompound nbt) {
        super.readFromNBT(nbt);
        this.chunkUnloaded = false;
        // Reset stale multiblock topology fields cleanly so chunks reloading independently always
        // start as valid standalone 1x1 origins and merge cleanly on their first tick.
        synchronized (topologyLock) {
            this.origin = this;
            this.mbWidth = 1;
            this.mbHeight = 1;
            this.localX = 0;
            this.localY = 0;
            this.screens.clear();
            this.screens.add(this);
        }
        this.clientSyncRequested = false;
        this.clientHasReceivedTile = false;
        this.clientLastSyncRequestMs = 0L;
        this.clientLastSeq = 0;

        if (nbt.hasKey(NBT_PITCH) && nbt.hasKey(NBT_YAW)) {
            ForgeDirection pitch = ForgeDirection.getOrientation(nbt.getByte(NBT_PITCH) & 0xFF);
            ForgeDirection yaw = ForgeDirection.getOrientation(nbt.getByte(NBT_YAW) & 0xFF);
            this.orientationMeta = BlockScreenT4.encodeOrientationMeta(pitch, yaw);
            this.orientationLoadedFromNbt = true;
        }
        this.autoResolution = !nbt.hasKey(NBT_AUTO_RES) || nbt.getBoolean(NBT_AUTO_RES);
        boolean wasOrigin = !nbt.hasKey(NBT_IS_ORIGIN) || nbt.getBoolean(NBT_IS_ORIGIN);
        if (wasOrigin) {
            ScreenT4Buffer buf = ensureBufferAllocated();
            int w = nbt.hasKey(NBT_WIDTH) ? nbt.getInteger(NBT_WIDTH) : ScreenT4Buffer.DEFAULT_WIDTH;
            int h = nbt.hasKey(NBT_HEIGHT) ? nbt.getInteger(NBT_HEIGHT) : ScreenT4Buffer.DEFAULT_HEIGHT;
            if (ScreenT4Buffer.isValidResolution(w, h)) {
                buf.setResolution(w, h);
            }
            if (nbt.hasKey(NBT_MODE)) {
                buf.setDisplayMode(nbt.getInteger(NBT_MODE));
            }
        } else {
            ensureBufferAllocated();
        }
        this.shouldCheckMultiBlock = true;
        if (screenNode != null && screenNode.host() == this && nbt.hasKey(NBT_NODE, 10)) {
            screenNode.load(nbt.getCompoundTag(NBT_NODE));
        }
    }

    @Override
    public void writeToNBT(NBTTagCompound nbt) {
        super.writeToNBT(nbt);
        nbt.setByte(NBT_PITCH, (byte) getPitchDirection().ordinal());
        nbt.setByte(NBT_YAW, (byte) getYawDirection().ordinal());
        nbt.setBoolean(NBT_IS_ORIGIN, isOrigin());
        if (isOrigin()) {
            ScreenT4Buffer buf = ensureBufferAllocated();
            nbt.setInteger(NBT_WIDTH, buf.getWidth());
            nbt.setInteger(NBT_HEIGHT, buf.getHeight());
            nbt.setInteger(NBT_MODE, buf.getDisplayMode());
            nbt.setBoolean(NBT_AUTO_RES, this.autoResolution);
        }
        if (screenNode != null && screenNode.host() == this) {
            NBTTagCompound nodeTag = new NBTTagCompound();
            screenNode.save(nodeTag);
            nbt.setTag(NBT_NODE, nodeTag);
        }
    }

    @Override
    public Packet getDescriptionPacket() {
        NBTTagCompound tag = new NBTTagCompound();
        tag.setByte(NBT_PITCH, (byte) getPitchDirection().ordinal());
        tag.setByte(NBT_YAW, (byte) getYawDirection().ordinal());
        tag.setBoolean(NBT_IS_ORIGIN, isOrigin());
        if (isOrigin()) {
            ScreenT4Buffer buf = ensureBufferAllocated();
            tag.setInteger(NBT_WIDTH, buf.getWidth());
            tag.setInteger(NBT_HEIGHT, buf.getHeight());
            tag.setInteger(NBT_MODE, buf.getDisplayMode());
            tag.setBoolean(NBT_AUTO_RES, this.autoResolution);
            tag.setInteger(NBT_MB_WIDTH, this.mbWidth);
            tag.setInteger(NBT_MB_HEIGHT, this.mbHeight);
            tag.setBoolean(NBT_VM_ACTIVE, this.clientVmActive || this.inputListener != null);
            tag.setBoolean(NBT_PIXEL_ACTIVE, this.clientPixelModeActive);
        }
        return new S35PacketUpdateTileEntity(xCoord, yCoord, zCoord, 1, tag);
    }

    @Override
    @SideOnly(Side.CLIENT)
    public void onDataPacket(NetworkManager net, S35PacketUpdateTileEntity pkt) {
        NBTTagCompound tag = pkt.func_148857_g();
        int prevMeta = getOrientationMeta();
        int nextMeta = prevMeta;
        if (tag.hasKey(NBT_PITCH) && tag.hasKey(NBT_YAW)) {
            ForgeDirection pitch = ForgeDirection.getOrientation(tag.getByte(NBT_PITCH) & 0xFF);
            ForgeDirection yaw = ForgeDirection.getOrientation(tag.getByte(NBT_YAW) & 0xFF);
            nextMeta = BlockScreenT4.encodeOrientationMeta(pitch, yaw);
        }
        boolean serverIsOrigin = !tag.hasKey(NBT_IS_ORIGIN) || tag.getBoolean(NBT_IS_ORIGIN);
        int serverMbW = tag.hasKey(NBT_MB_WIDTH) ? Math.max(1, tag.getInteger(NBT_MB_WIDTH)) : -1;
        int serverMbH = tag.hasKey(NBT_MB_HEIGHT) ? Math.max(1, tag.getInteger(NBT_MB_HEIGHT)) : -1;

        TileEntityScreenT4 rawOldOrig = this.origin;
        boolean prevIsOrigin = (rawOldOrig == this);
        int prevMbW = (rawOldOrig != null) ? rawOldOrig.mbWidth : 1;
        int prevMbH = (rawOldOrig != null) ? rawOldOrig.mbHeight : 1;

        boolean orientationChanged = (nextMeta != prevMeta);
        boolean originRoleChanged = (serverIsOrigin != prevIsOrigin);
        boolean sizeChanged = serverIsOrigin
            && ((serverMbW > 0 && serverMbW != prevMbW) || (serverMbH > 0 && serverMbH != prevMbH));
        boolean oldOriginInvalid = (rawOldOrig == null || rawOldOrig.isUnloadedOrInvalid());
        boolean topologyChanged = orientationChanged || originRoleChanged || sizeChanged || oldOriginInvalid;

        AxisAlignedBB staleRenderBounds = null;
        if (topologyChanged) {
            TileEntityScreenT4 boundsAnchor = (rawOldOrig != null) ? rawOldOrig : this;
            staleRenderBounds = boundsAnchor.getMultiBlockBounds();
            detachClientMultiBlock(rawOldOrig);
        }

        if (tag.hasKey(NBT_PITCH) && tag.hasKey(NBT_YAW)) {
            this.orientationMeta = nextMeta;
            this.orientationLoadedFromNbt = true;
        }
        if (serverIsOrigin) {
            this.autoResolution = !tag.hasKey(NBT_AUTO_RES) || tag.getBoolean(NBT_AUTO_RES);
            ScreenT4Buffer buf = ensureBufferAllocated();
            int w = tag.getInteger(NBT_WIDTH);
            int h = tag.getInteger(NBT_HEIGHT);
            if (ScreenT4Buffer.isValidResolution(w, h)) {
                boolean resChanged = (buf.getWidth() != w || buf.getHeight() != h);
                buf.setResolution(w, h);
                if (resChanged) {
                    resetClientSyncState();
                }
            }
            buf.setDisplayMode(tag.getInteger(NBT_MODE));
            this.clientVmActive = tag.hasKey(NBT_VM_ACTIVE) && tag.getBoolean(NBT_VM_ACTIVE);
            this.clientPixelModeActive = tag.hasKey(NBT_PIXEL_ACTIVE) && tag.getBoolean(NBT_PIXEL_ACTIVE);
        }
        this.shouldCheckMultiBlock = true;
        if (worldObj != null && worldObj.isRemote) {
            if (staleRenderBounds != null) {
                markClientRenderBoundsDirty(staleRenderBounds);
            } else {
                worldObj.markBlockRangeForRenderUpdate(xCoord, yCoord, zCoord, xCoord, yCoord, zCoord);
            }
        }
    }

    /**
     * Resets all members of a stale client-side multiblock back to standalone {@code 1x1} tiles
     * with {@code shouldCheckMultiBlock = true} and cleared client sync state so the client
     * cleanly re-merges only the surviving blocks and requests a fresh sync on the next tick after
     * a break, split, or wrench rotation.
     */
    private void detachClientMultiBlock(TileEntityScreenT4 oldOrig) {
        List<TileEntityScreenT4> toReset = new ArrayList<TileEntityScreenT4>();
        if (oldOrig != null) {
            toReset.addAll(oldOrig.snapshotScreens());
            toReset.add(oldOrig);
        }
        toReset.addAll(this.snapshotScreens());
        toReset.add(this);
        for (int i = 0; i < toReset.size(); i++) {
            TileEntityScreenT4 member = toReset.get(i);
            if (member == null) {
                continue;
            }
            synchronized (member.topologyLock) {
                member.origin = member;
                member.mbWidth = 1;
                member.mbHeight = 1;
                member.localX = 0;
                member.localY = 0;
                member.screens.clear();
                member.screens.add(member);
            }
            member.shouldCheckMultiBlock = true;
            member.clientSyncRequested = false;
            member.clientHasReceivedTile = false;
            member.clientLastSyncRequestMs = 0L;
            member.clientLastSeq = 0;
        }
    }

    // -------------------------------------------------------------------------
    // OpenComputers component callbacks ("screen_t4")
    // -------------------------------------------------------------------------

    @Callback(direct = true, doc = "function():number, number -- Returns the pixel resolution (width, height).")
    public Object[] getResolution(Context context, Arguments args) {
        ScreenT4Buffer buf = getBuffer();
        return new Object[] { Integer.valueOf(buf.getWidth()), Integer.valueOf(buf.getHeight()) };
    }

    @Callback(
        direct = false,
        doc = "function(width:number, height:number):boolean[, string] -- Sets pixel resolution (64..1920 x 64..1200) and disables auto-resolution.")
    public Object[] setResolution(Context context, Arguments args) {
        int w = args.checkInteger(0);
        int h = args.checkInteger(1);
        if (!ScreenT4Buffer.isValidResolution(w, h)) {
            return new Object[] { Boolean.FALSE, "resolution out of bounds (64..1920 x 64..1200)" };
        }
        TileEntityScreenT4 orig = getOrigin();
        ScreenT4Buffer buf = orig.ensureBufferAllocated();
        orig.autoResolution = false;
        boolean changed = (buf.getWidth() != w || buf.getHeight() != h);
        buf.setResolution(w, h);
        if (changed) {
            orig.onResolutionChanged(w, h);
        }
        orig.markDirty();
        orig.notifyMultiBlockUpdate();
        return new Object[] { Boolean.TRUE };
    }

    @Callback(
        direct = true,
        doc = "function():number, number -- Returns the multiblock screen dimensions in blocks (width, height).")
    public Object[] getBlockSize(Context context, Arguments args) {
        TileEntityScreenT4 orig = getOrigin();
        return new Object[] { Integer.valueOf(orig.mbWidth), Integer.valueOf(orig.mbHeight) };
    }

    @Callback(
        direct = true,
        doc = "function():boolean -- Returns whether multiblock auto-resolution scaling is enabled.")
    public Object[] isAutoResolution(Context context, Arguments args) {
        return new Object[] { Boolean.valueOf(isAutoResolution()) };
    }

    @Callback(
        direct = false,
        doc = "function(enabled:boolean):boolean -- Enables or disables automatic multiblock resolution scaling.")
    public Object[] setAutoResolution(Context context, Arguments args) {
        boolean enabled = args.checkBoolean(0);
        setAutoResolution(enabled);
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
        TileEntityScreenT4 orig = getOrigin();
        orig.ensureBufferAllocated()
            .setDisplayMode(parsed);
        orig.markDirty();
        orig.notifyMultiBlockUpdate();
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
        doc = "function(x:number, y:number, w:number, h:number, rgb24Bytes:string):boolean[, string] -- Blits packed 24-bit RGB bytes (3 bytes per pixel) into rectangle.")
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
        doc = "function():table -- Returns the list of OpenComputers keyboard addresses attached to this screen.")
    public Object[] getKeyboards(Context context, Arguments args) {
        List<String> keyboards = getAttachedKeyboardAddresses();
        return new Object[] { keyboards.toArray(new String[keyboards.size()]) };
    }
}
