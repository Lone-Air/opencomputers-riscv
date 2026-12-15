package com.ocriscv.display.client;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.client.Minecraft;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.display.NativeVideoBridge;
import com.ocriscv.display.PacketScreenT4StreamAck;
import com.ocriscv.display.PacketScreenT4SyncRequest;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.ScreenT4LocalBridge;
import com.ocriscv.display.ScreenT4Packets;
import com.ocriscv.display.ScreenT4StreamCodec;
import com.ocriscv.display.TileEntityScreenT4;

import cpw.mods.fml.client.registry.ClientRegistry;
import cpw.mods.fml.common.FMLCommonHandler;
import cpw.mods.fml.common.eventhandler.SubscribeEvent;
import cpw.mods.fml.common.gameevent.TickEvent;
import cpw.mods.fml.relauncher.Side;
import cpw.mods.fml.relauncher.SideOnly;

/**
 * Strictly client-side manager bridging {@link TileEntityScreenT4} instances to their OpenGL
 * {@link ScreenT4ClientTexture}s, TESR renderer registration, GUI creation, tile delta packets,
 * and deterministic OpenGL VRAM / {@code WorldClient} cleanup on unload or dimension change.
 *
 * <p>
 * Keeping all client texture references here guarantees {@link TileEntityScreenT4} contains zero
 * client-only imports and loads cleanly on dedicated servers.
 */
@SideOnly(Side.CLIENT)
public final class ScreenT4ClientHandler {

    private static final int MAX_PENDING_TILE_PACKETS = 512;
    private static final int MAX_PENDING_STREAM_CHUNKS = 4096;

    private static final class PendingStreamChunk {

        final int x;
        final int y;
        final int z;
        final int streamEpoch;
        final int frameSeq;
        final int width;
        final int height;
        final int chunkIdx;
        final int chunkCount;
        final byte flags;
        final byte[] payload;

        PendingStreamChunk(int x, int y, int z, int streamEpoch, int frameSeq, int width, int height, int chunkIdx,
            int chunkCount, byte flags, byte[] payload) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.streamEpoch = streamEpoch;
            this.frameSeq = frameSeq;
            this.width = width;
            this.height = height;
            this.chunkIdx = chunkIdx;
            this.chunkCount = chunkCount;
            this.flags = flags;
            this.payload = payload;
        }
    }

    private static final class PendingTilePacket {

        final int x;
        final int y;
        final int z;
        final int width;
        final int height;
        final int seq;
        final byte[] payload;

        PendingTilePacket(int x, int y, int z, int width, int height, int seq, byte[] payload) {
            this.x = x;
            this.y = y;
            this.z = z;
            this.width = width;
            this.height = height;
            this.seq = seq;
            this.payload = payload;
        }
    }

    private static final class PendingStreamOutcome {

        final TileEntityScreenT4 orig;
        final ScreenT4StreamCodec.ReassemblyOutcome outcome;

        PendingStreamOutcome(TileEntityScreenT4 orig, ScreenT4StreamCodec.ReassemblyOutcome outcome) {
            this.orig = orig;
            this.outcome = outcome;
        }
    }

    private static final Map<TileEntityScreenT4, ScreenT4ClientTexture> TEXTURES = new IdentityHashMap<TileEntityScreenT4, ScreenT4ClientTexture>();
    private static final Map<TileEntityScreenT4, ScreenT4StreamCodec.FrameReassembler> STREAM_REASSEMBLERS = new IdentityHashMap<TileEntityScreenT4, ScreenT4StreamCodec.FrameReassembler>();
    private static final Object DISPOSE_LOCK = new Object();
    private static final List<ScreenT4ClientTexture> PENDING_DISPOSE = new ArrayList<ScreenT4ClientTexture>();
    private static final ConcurrentLinkedQueue<PendingTilePacket> PENDING_TILE_PACKETS = new ConcurrentLinkedQueue<PendingTilePacket>();
    private static final AtomicInteger PENDING_TILE_PACKET_COUNT = new AtomicInteger();
    private static final ConcurrentLinkedQueue<PendingStreamChunk> PENDING_STREAM_CHUNKS = new ConcurrentLinkedQueue<PendingStreamChunk>();
    private static final AtomicInteger PENDING_STREAM_CHUNK_COUNT = new AtomicInteger();
    private static final ConcurrentLinkedQueue<PendingStreamOutcome> PENDING_STREAM_OUTCOMES = new ConcurrentLinkedQueue<PendingStreamOutcome>();
    private static final ExecutorService DECODER_EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {

        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "OC-RISCV-ScreenT4-Decoder");
            t.setDaemon(true);
            return t;
        }
    });
    private static TileEntityScreenT4 activeGuiOrigin;
    private static boolean hooksRegistered;

    private ScreenT4ClientHandler() {}

    /**
     * Registers {@link TileEntityScreenT4Renderer} and client lifecycle cleanup hooks on the
     * Minecraft client.
     */
    public static void registerClientRenderers() {
        ClientRegistry.bindTileEntitySpecialRenderer(TileEntityScreenT4.class, new TileEntityScreenT4Renderer());
        if (!hooksRegistered) {
            hooksRegistered = true;
            ClientCleanupHooks hooks = new ClientCleanupHooks();
            MinecraftForge.EVENT_BUS.register(hooks);
            FMLCommonHandler.instance()
                .bus()
                .register(hooks);
        }
    }

    /**
     * Creates the interactive {@link GuiScreenT4} for {@code OcRiscVGuiHandler}.
     */
    public static Object createGui(TileEntityScreenT4 screen) {
        return new GuiScreenT4(screen);
    }

    /**
     * Records the currently open {@link GuiScreenT4} origin on the client so Stream V3 ACKs report
     * {@link PacketScreenT4StreamAck#FLAG_GUI_OPEN} accurately.
     */
    public static void setActiveGuiOrigin(TileEntityScreenT4 orig) {
        activeGuiOrigin = (orig != null) ? orig.getOrigin() : null;
    }

    /**
     * Clears the active {@link GuiScreenT4} origin on GUI close.
     */
    public static void clearActiveGuiOrigin(TileEntityScreenT4 orig) {
        if (orig == null || activeGuiOrigin == orig || activeGuiOrigin == orig.getOrigin()) {
            activeGuiOrigin = null;
        }
    }

    public static boolean isGuiOpenFor(TileEntityScreenT4 orig) {
        return orig != null && activeGuiOrigin != null && activeGuiOrigin == orig.getOrigin();
    }

    /**
     * Returns the active same-JVM singleplayer {@link ScreenT4DirectSwapchain} for {@code screen}
     * when running against an integrated singleplayer server, or {@code null} in multiplayer or
     * when the direct swapchain is inactive (e.g., text mode / powered off).
     */
    public static ScreenT4DirectSwapchain getActiveLocalSwapchain(TileEntityScreenT4 screen) {
        if (screen == null || screen.isUnloadedOrInvalid() || OcRiscVConfig.screenT4ForceNetworkCodecInSingleplayer) {
            return null;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || !mc.isSingleplayer()) {
            return null;
        }
        TileEntityScreenT4 orig = screen.getOrigin();
        if (orig == null || orig.isUnloadedOrInvalid()) {
            return null;
        }
        World w = orig.getWorldObj();
        if (w == null || w.provider == null) {
            return null;
        }
        ScreenT4DirectSwapchain sc = ScreenT4LocalBridge
            .get(w.provider.dimensionId, orig.xCoord, orig.yCoord, orig.zCoord);
        return (sc != null && sc.isActive()) ? sc : null;
    }

    private static byte buildClientCodecFlags() {
        byte flags = PacketScreenT4StreamAck.FLAG_STREAM_V3;
        if (NativeVideoBridge.isH264Available() && !OcRiscVConfig.SCREEN_T4_CODEC_STREAM_V3
            .equalsIgnoreCase(OcRiscVConfig.screenT4VideoCodec)) {
            flags |= PacketScreenT4StreamAck.FLAG_CODEC_H264;
        }
        return flags;
    }

    /**
     * Uploads the latest decoded H.264 direct RGBA8 frame straight into {@code tex} if the screen's
     * active stream reassembler is currently presenting H.264 frames.
     *
     * @return {@code true} if {@code tex} now displays the active H.264 frame (caller should skip
     *         {@code ScreenT4Buffer} texture sync); {@code false} if Stream V3 / {@code ScreenT4Buffer}
     *         owns the display.
     */
    public static boolean syncTextureFromH264IfActive(TileEntityScreenT4 screen, ScreenT4ClientTexture tex,
        boolean leaveBound) {
        if (screen == null || tex == null || screen.isUnloadedOrInvalid()) {
            return false;
        }
        TileEntityScreenT4 orig = screen.getOrigin();
        if (orig == null || orig.isUnloadedOrInvalid()) {
            return false;
        }
        ScreenT4StreamCodec.FrameReassembler reasm = STREAM_REASSEMBLERS.get(orig);
        if (reasm == null || !reasm.isH264DirectActive()) {
            return false;
        }
        boolean dirty = reasm.consumeH264DirectFrameDirty();
        if (dirty || !tex.isLastSyncedViaH264() || tex.getGlTexId() == 0) {
            int w = reasm.getH264DirectWidth();
            int h = reasm.getH264DirectHeight();
            if (leaveBound) {
                return tex.uploadAndBindRgbaDirect(reasm.getH264RgbaDirect(), w, h, 0, h - 1);
            }
            return tex.uploadRgbaDirect(reasm.getH264RgbaDirect(), w, h, 0, h - 1);
        }
        return tex.keepBoundIfH264Synced(leaveBound);
    }

    private static void closeReassembler(final ScreenT4StreamCodec.FrameReassembler reasm) {
        if (reasm == null) {
            return;
        }
        reasm.markClosing();
        DECODER_EXECUTOR.execute(new Runnable() {

            @Override
            public void run() {
                reasm.close();
            }
        });
    }

    /**
     * Sends a Stream V3/V4 ACK/opt-in/keyframe-request packet for {@code orig} using its current
     * reassembler epoch &amp; sequence numbers. Suppresses {@code FLAG_WANT_KEYFRAME} loopback
     * traffic while a same-JVM singleplayer {@link ScreenT4DirectSwapchain} is active.
     */
    public static void sendStreamAckForOrigin(TileEntityScreenT4 orig, boolean guiOpen, boolean wantKeyframe) {
        if (orig == null || orig.isUnloadedOrInvalid()) {
            return;
        }
        TileEntityScreenT4 resolved = orig.getOrigin();
        if (wantKeyframe && getActiveLocalSwapchain(resolved) != null) {
            return;
        }
        ScreenT4StreamCodec.FrameReassembler reassembler = STREAM_REASSEMBLERS.get(resolved);
        int epoch = (reassembler != null) ? reassembler.getActiveEpoch() : 0;
        int seq = (reassembler != null) ? reassembler.getLastAppliedSeq() : 0;
        byte flags = buildClientCodecFlags();
        if (guiOpen) {
            flags |= PacketScreenT4StreamAck.FLAG_GUI_OPEN;
        }
        if (wantKeyframe) {
            flags |= PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME;
        }
        ScreenT4Packets.getChannel()
            .sendToServer(
                new PacketScreenT4StreamAck(resolved.xCoord, resolved.yCoord, resolved.zCoord, epoch, seq, flags, 0));
    }

    /**
     * Handles an incoming {@link com.ocriscv.display.PacketScreenT4StreamChunk} from the Netty
     * client IO thread by queueing it for safe reassembly &amp; atomic commit on the Minecraft
     * client main/render thread.
     */
    public static void handleStreamChunk(int x, int y, int z, int streamEpoch, int frameSeq, int width, int height,
        int chunkIdx, int chunkCount, byte flags, byte[] payload) {
        if (payload == null || payload.length == 0) {
            return;
        }
        while (PENDING_STREAM_CHUNK_COUNT.get() >= MAX_PENDING_STREAM_CHUNKS) {
            if (PENDING_STREAM_CHUNKS.poll() != null) {
                PENDING_STREAM_CHUNK_COUNT.decrementAndGet();
            } else {
                break;
            }
        }
        PENDING_STREAM_CHUNKS.add(
            new PendingStreamChunk(x, y, z, streamEpoch, frameSeq, width, height, chunkIdx, chunkCount, flags, payload));
        PENDING_STREAM_CHUNK_COUNT.incrementAndGet();
    }

    /**
     * Drains queued incoming Stream V3/H.264 chunks on the client main/render thread by resolving
     * target {@link TileEntityScreenT4} origins and offloading heavy native H.264 / Zlib decoding
     * to {@link #DECODER_EXECUTOR}, then sends ACKs/NACKs for completed off-thread decodes.
     */
    public static void drainPendingStreamChunks() {
        drainPendingStreamOutcomes();

        Minecraft mc = Minecraft.getMinecraft();
        World world = (mc != null) ? mc.theWorld : null;
        final long nowNanos = System.nanoTime();
        PendingStreamChunk pkt;
        while ((pkt = PENDING_STREAM_CHUNKS.poll()) != null) {
            PENDING_STREAM_CHUNK_COUNT.decrementAndGet();
            if (world == null || !world.blockExists(pkt.x, pkt.y, pkt.z)) {
                continue;
            }
            TileEntity te = world.getTileEntity(pkt.x, pkt.y, pkt.z);
            if (!(te instanceof TileEntityScreenT4) || ((TileEntityScreenT4) te).isUnloadedOrInvalid()) {
                continue;
            }
            final TileEntityScreenT4 orig = ((TileEntityScreenT4) te).getOrigin();
            if (orig == null || orig.isUnloadedOrInvalid()) {
                continue;
            }
            ScreenT4StreamCodec.FrameReassembler reassembler = STREAM_REASSEMBLERS.get(orig);
            if (reassembler == null) {
                reassembler = new ScreenT4StreamCodec.FrameReassembler();
                reassembler.setPreferDirectRgbaForH264(true);
                STREAM_REASSEMBLERS.put(orig, reassembler);
            }
            final ScreenT4StreamCodec.FrameReassembler reasm = reassembler;
            final ScreenT4Buffer targetBuffer = orig.getBuffer();
            final PendingStreamChunk chunk = pkt;
            DECODER_EXECUTOR.execute(new Runnable() {

                @Override
                public void run() {
                    if (reasm.isClosed()) {
                        return;
                    }
                    ScreenT4StreamCodec.ReassemblyOutcome outcome = reasm.onChunk(
                        targetBuffer,
                        chunk.streamEpoch,
                        chunk.frameSeq,
                        chunk.width,
                        chunk.height,
                        chunk.chunkIdx,
                        chunk.chunkCount,
                        chunk.flags,
                        chunk.payload,
                        nowNanos);
                    if (!reasm.isClosed() && (outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME
                        || outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME)) {
                        PENDING_STREAM_OUTCOMES.add(new PendingStreamOutcome(orig, outcome));
                    }
                }
            });
        }
    }

    private static void drainPendingStreamOutcomes() {
        PendingStreamOutcome item;
        while ((item = PENDING_STREAM_OUTCOMES.poll()) != null) {
            TileEntityScreenT4 orig = item.orig;
            if (orig == null || orig.isUnloadedOrInvalid()) {
                continue;
            }
            ScreenT4StreamCodec.ReassemblyOutcome outcome = item.outcome;
            if (outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME) {
                orig.markClientStreamFrameApplied(outcome.frameSeq);
                byte ackFlags = buildClientCodecFlags();
                if (isGuiOpenFor(orig)) {
                    ackFlags |= PacketScreenT4StreamAck.FLAG_GUI_OPEN;
                }
                ScreenT4Packets.getChannel()
                    .sendToServer(
                        new PacketScreenT4StreamAck(
                            orig.xCoord,
                            orig.yCoord,
                            orig.zCoord,
                            outcome.streamEpoch,
                            outcome.frameSeq,
                            ackFlags,
                            0));
            } else if (outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME) {
                byte nackFlags = (byte) (buildClientCodecFlags() | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME);
                if (isGuiOpenFor(orig)) {
                    nackFlags |= PacketScreenT4StreamAck.FLAG_GUI_OPEN;
                }
                ScreenT4Packets.getChannel()
                    .sendToServer(
                        new PacketScreenT4StreamAck(
                            orig.xCoord,
                            orig.yCoord,
                            orig.zCoord,
                            outcome.streamEpoch,
                            outcome.frameSeq,
                            nackFlags,
                            0));
            }
        }
    }

    private static void checkPendingStreamTimeouts() {
        if (STREAM_REASSEMBLERS.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        long nowNanos = System.nanoTime();
        Iterator<Map.Entry<TileEntityScreenT4, ScreenT4StreamCodec.FrameReassembler>> it = STREAM_REASSEMBLERS
            .entrySet()
            .iterator();
        while (it.hasNext()) {
            Map.Entry<TileEntityScreenT4, ScreenT4StreamCodec.FrameReassembler> entry = it.next();
            TileEntityScreenT4 orig = entry.getKey();
            if (orig == null || orig.isUnloadedOrInvalid() || !orig.isOrigin()) {
                closeReassembler(entry.getValue());
                it.remove();
                continue;
            }
            if (mc != null && mc.thePlayer != null) {
                double distSq = orig
                    .getDistanceSqToMultiBlock(mc.thePlayer.posX, mc.thePlayer.posY, mc.thePlayer.posZ);
                if (distSq > PacketScreenT4SyncRequest.MAX_SYNC_DIST_SQ) {
                    // Out of server sync range (even when TESR is culled): reset sync & release native decoder.
                    orig.resetClientSyncState();
                    closeReassembler(entry.getValue());
                    it.remove();
                    continue;
                }
            }
            if (getActiveLocalSwapchain(orig) != null) {
                continue;
            }
            final TileEntityScreenT4 targetOrig = orig;
            final ScreenT4StreamCodec.FrameReassembler reasm = entry.getValue();
            final long checkNanos = nowNanos;
            DECODER_EXECUTOR.execute(new Runnable() {

                @Override
                public void run() {
                    if (reasm.isClosed()) {
                        return;
                    }
                    ScreenT4StreamCodec.ReassemblyOutcome outcome = reasm.checkIncompleteTimeout(checkNanos);
                    if (!reasm.isClosed()
                        && outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME) {
                        PENDING_STREAM_OUTCOMES.add(new PendingStreamOutcome(targetOrig, outcome));
                    }
                }
            });
        }
    }

    /**
     * Handles an incoming {@link com.ocriscv.display.PacketScreenT4Tile} from the Netty client IO
     * thread by enqueueing it for safe application on the Minecraft client main/render thread
     * (never racing {@code WorldClient}, {@code onDataPacket()}, or {@code checkMultiBlock()}).
     */
    public static void handleTilePacket(int x, int y, int z, int width, int height, int seq, byte[] payload) {
        if (payload == null || payload.length == 0) {
            return;
        }
        while (PENDING_TILE_PACKET_COUNT.get() >= MAX_PENDING_TILE_PACKETS) {
            if (PENDING_TILE_PACKETS.poll() != null) {
                PENDING_TILE_PACKET_COUNT.decrementAndGet();
            } else {
                break;
            }
        }
        PENDING_TILE_PACKETS.add(new PendingTilePacket(x, y, z, width, height, seq, payload));
        PENDING_TILE_PACKET_COUNT.incrementAndGet();
    }

    /**
     * Drains queued incoming tile delta packets strictly on the client main/render thread.
     */
    public static void drainPendingTilePackets() {
        Minecraft mc = Minecraft.getMinecraft();
        World world = (mc != null) ? mc.theWorld : null;
        PendingTilePacket pkt;
        while ((pkt = PENDING_TILE_PACKETS.poll()) != null) {
            PENDING_TILE_PACKET_COUNT.decrementAndGet();
            if (world == null || !world.blockExists(pkt.x, pkt.y, pkt.z)) {
                continue;
            }
            TileEntity te = world.getTileEntity(pkt.x, pkt.y, pkt.z);
            if (te instanceof TileEntityScreenT4 && !((TileEntityScreenT4) te).isUnloadedOrInvalid()) {
                ((TileEntityScreenT4) te).applyClientTilePacket(pkt.width, pkt.height, pkt.seq, pkt.payload);
            }
        }
    }

    /**
     * Returns the {@link ScreenT4ClientTexture} for {@code screen}, creating it on demand and
     * requesting an initial progressive full sync from the server once the player is within sync
     * range (with automatic timeout retry if no tile has arrived yet).
     */
    public static ScreenT4ClientTexture getOrCreateTexture(TileEntityScreenT4 screen) {
        drainPendingDisposals();
        drainPendingTilePackets();
        drainPendingStreamChunks();
        pruneInvalidatedTextures();

        TileEntityScreenT4 orig = screen.getOrigin();
        ScreenT4ClientTexture tex = TEXTURES.get(orig);
        if (tex == null) {
            tex = new ScreenT4ClientTexture();
            TEXTURES.put(orig, tex);
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.thePlayer != null) {
            double distSq = orig.getDistanceSqToMultiBlock(mc.thePlayer.posX, mc.thePlayer.posY, mc.thePlayer.posZ);
            if (distSq > PacketScreenT4SyncRequest.MAX_SYNC_DIST_SQ) {
                // Out of server sync range: clear sync & stream state so walking back in range requests a fresh keyframe.
                orig.resetClientSyncState();
                closeReassembler(STREAM_REASSEMBLERS.remove(orig));
            } else if (getActiveLocalSwapchain(orig) != null) {
                closeReassembler(STREAM_REASSEMBLERS.remove(orig));
            } else {
                long nowMs = System.currentTimeMillis();
                if (orig.shouldRequestClientSync(nowMs)) {
                    orig.markClientSyncRequested(nowMs);
                    sendStreamAckForOrigin(orig, isGuiOpenFor(orig), true);
                }
            }
        }
        return tex;
    }

    /**
     * Invoked when a client {@link TileEntityScreenT4} is unloaded or invalidated, scheduling its
     * GPU texture for safe disposal on the client render thread.
     */
    public static void onTileEntityUnloaded(TileEntityScreenT4 screen) {
        if (screen == null) {
            return;
        }
        closeReassembler(STREAM_REASSEMBLERS.remove(screen));
        if (activeGuiOrigin == screen) {
            activeGuiOrigin = null;
        }
        ScreenT4ClientTexture removed = TEXTURES.remove(screen);
        if (removed != null) {
            enqueueDispose(removed);
        }
    }

    /**
     * Releases any active {@link GuiScreenT4} mouse grab cleanly when disconnecting or unloading a
     * client world so the host cursor can never stay trapped.
     */
    public static void forceReleaseActiveGuiCapture() {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.currentScreen instanceof GuiScreenT4) {
            ((GuiScreenT4) mc.currentScreen).forceReleaseCapture();
        }
    }

    /**
     * Releases all cached GPU textures belonging to {@code unloadedWorld} (or all worlds if
     * {@code unloadedWorld == null}) to prevent {@code WorldClient} and VRAM leaks.
     */
    public static void onClientWorldUnload(World unloadedWorld) {
        forceReleaseActiveGuiCapture();
        while (PENDING_TILE_PACKETS.poll() != null) {
            PENDING_TILE_PACKET_COUNT.decrementAndGet();
        }
        PENDING_TILE_PACKET_COUNT.set(0);
        while (PENDING_STREAM_CHUNKS.poll() != null) {
            PENDING_STREAM_CHUNK_COUNT.decrementAndGet();
        }
        PENDING_STREAM_CHUNK_COUNT.set(0);
        PENDING_STREAM_OUTCOMES.clear();
        for (ScreenT4StreamCodec.FrameReassembler reasm : STREAM_REASSEMBLERS.values()) {
            closeReassembler(reasm);
        }
        STREAM_REASSEMBLERS.clear();
        activeGuiOrigin = null;
        if (unloadedWorld == null) {
            ScreenT4LocalBridge.clearAll();
        }
        Iterator<Map.Entry<TileEntityScreenT4, ScreenT4ClientTexture>> it = TEXTURES.entrySet()
            .iterator();
        while (it.hasNext()) {
            Map.Entry<TileEntityScreenT4, ScreenT4ClientTexture> entry = it.next();
            TileEntityScreenT4 te = entry.getKey();
            if (unloadedWorld == null || te == null
                || te.isUnloadedOrInvalid()
                || te.getWorldObj() == null
                || te.getWorldObj() == unloadedWorld) {
                enqueueDispose(entry.getValue());
                it.remove();
            }
        }
        drainPendingDisposals();
    }

    private static void enqueueDispose(ScreenT4ClientTexture tex) {
        if (tex == null) {
            return;
        }
        synchronized (DISPOSE_LOCK) {
            PENDING_DISPOSE.add(tex);
        }
    }

    private static void drainPendingDisposals() {
        if (!AngelicaRenderCompat.isRenderContextCurrent()) {
            return;
        }
        List<ScreenT4ClientTexture> toDispose;
        synchronized (DISPOSE_LOCK) {
            if (PENDING_DISPOSE.isEmpty()) {
                return;
            }
            toDispose = new ArrayList<ScreenT4ClientTexture>(PENDING_DISPOSE);
            PENDING_DISPOSE.clear();
        }
        for (int i = 0; i < toDispose.size(); i++) {
            toDispose.get(i)
                .dispose();
        }
    }

    private static void pruneInvalidatedTextures() {
        if (TEXTURES.isEmpty()) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        World activeWorld = (mc != null) ? mc.theWorld : null;
        boolean contextReady = AngelicaRenderCompat.isRenderContextCurrent();
        Iterator<Map.Entry<TileEntityScreenT4, ScreenT4ClientTexture>> it = TEXTURES.entrySet()
            .iterator();
        while (it.hasNext()) {
            Map.Entry<TileEntityScreenT4, ScreenT4ClientTexture> entry = it.next();
            TileEntityScreenT4 te = entry.getKey();
            if (te == null || te.isUnloadedOrInvalid()
                || te.getWorldObj() == null
                || !te.isOrigin()
                || (activeWorld != null && te.getWorldObj() != activeWorld)) {
                ScreenT4ClientTexture tex = entry.getValue();
                closeReassembler(STREAM_REASSEMBLERS.remove(te));
                if (activeGuiOrigin == te) {
                    activeGuiOrigin = null;
                }
                it.remove();
                if (contextReady) {
                    tex.dispose();
                } else {
                    enqueueDispose(tex);
                }
            }
        }
    }

    @SideOnly(Side.CLIENT)
    public static final class ClientCleanupHooks {

        @SubscribeEvent
        public void onWorldUnload(WorldEvent.Unload event) {
            if (event != null && event.world != null && event.world.isRemote) {
                onClientWorldUnload(event.world);
            }
        }

        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event == null) {
                return;
            }
            if (event.phase == TickEvent.Phase.START) {
                drainPendingTilePackets();
                drainPendingStreamChunks();
                return;
            }
            if (event.phase == TickEvent.Phase.END) {
                drainPendingTilePackets();
                drainPendingStreamChunks();
                checkPendingStreamTimeouts();
                drainPendingDisposals();
                Minecraft mc = Minecraft.getMinecraft();
                if (mc == null || mc.theWorld == null) {
                    forceReleaseActiveGuiCapture();
                    if (!TEXTURES.isEmpty() || !STREAM_REASSEMBLERS.isEmpty()
                        || !PENDING_STREAM_CHUNKS.isEmpty()
                        || !PENDING_TILE_PACKETS.isEmpty()) {
                        onClientWorldUnload(null);
                    }
                } else {
                    pruneInvalidatedTextures();
                }
            }
        }
    }
}
