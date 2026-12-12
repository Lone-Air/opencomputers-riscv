package com.ocriscv.display.client;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.client.Minecraft;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.world.World;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.world.WorldEvent;

import com.ocriscv.display.PacketScreenT4StreamAck;
import com.ocriscv.display.PacketScreenT4SyncRequest;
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

    private static final Map<TileEntityScreenT4, ScreenT4ClientTexture> TEXTURES = new IdentityHashMap<TileEntityScreenT4, ScreenT4ClientTexture>();
    private static final Map<TileEntityScreenT4, ScreenT4StreamCodec.FrameReassembler> STREAM_REASSEMBLERS = new IdentityHashMap<TileEntityScreenT4, ScreenT4StreamCodec.FrameReassembler>();
    private static final Object DISPOSE_LOCK = new Object();
    private static final List<ScreenT4ClientTexture> PENDING_DISPOSE = new ArrayList<ScreenT4ClientTexture>();
    private static final ConcurrentLinkedQueue<PendingTilePacket> PENDING_TILE_PACKETS = new ConcurrentLinkedQueue<PendingTilePacket>();
    private static final AtomicInteger PENDING_TILE_PACKET_COUNT = new AtomicInteger();
    private static final ConcurrentLinkedQueue<PendingStreamChunk> PENDING_STREAM_CHUNKS = new ConcurrentLinkedQueue<PendingStreamChunk>();
    private static final AtomicInteger PENDING_STREAM_CHUNK_COUNT = new AtomicInteger();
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
        if (screen == null || screen.isUnloadedOrInvalid()) {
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

    /**
     * Sends a Stream V3 ACK/opt-in/keyframe-request packet for {@code orig} using its current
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
        byte flags = PacketScreenT4StreamAck.FLAG_STREAM_V3;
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
     * Drains queued incoming Stream V3 chunks strictly on the client main/render thread,
     * reassembling frames tear-free and sending immediate ACKs or keyframe recovery requests.
     */
    public static void drainPendingStreamChunks() {
        Minecraft mc = Minecraft.getMinecraft();
        World world = (mc != null) ? mc.theWorld : null;
        long nowNanos = System.nanoTime();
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
            TileEntityScreenT4 orig = ((TileEntityScreenT4) te).getOrigin();
            if (orig == null || orig.isUnloadedOrInvalid()) {
                continue;
            }
            ScreenT4StreamCodec.FrameReassembler reassembler = STREAM_REASSEMBLERS.get(orig);
            if (reassembler == null) {
                reassembler = new ScreenT4StreamCodec.FrameReassembler();
                STREAM_REASSEMBLERS.put(orig, reassembler);
            }
            ScreenT4StreamCodec.ReassemblyOutcome outcome = reassembler.onChunk(
                orig.getBuffer(),
                pkt.streamEpoch,
                pkt.frameSeq,
                pkt.width,
                pkt.height,
                pkt.chunkIdx,
                pkt.chunkCount,
                pkt.flags,
                pkt.payload,
                nowNanos);
            if (outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_ACK_FRAME) {
                orig.markClientStreamFrameApplied(outcome.frameSeq);
                byte ackFlags = PacketScreenT4StreamAck.FLAG_STREAM_V3;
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
                byte nackFlags = (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3
                    | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME);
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
                it.remove();
                continue;
            }
            if (mc != null && mc.thePlayer != null) {
                double distSq = orig
                    .getDistanceSqToMultiBlock(mc.thePlayer.posX, mc.thePlayer.posY, mc.thePlayer.posZ);
                if (distSq > PacketScreenT4SyncRequest.MAX_SYNC_DIST_SQ) {
                    // Out of server sync range (even when TESR is culled): reset sync & reassembler state.
                    orig.resetClientSyncState();
                    it.remove();
                    continue;
                }
            }
            if (getActiveLocalSwapchain(orig) != null) {
                continue;
            }
            ScreenT4StreamCodec.ReassemblyOutcome outcome = entry.getValue()
                .checkIncompleteTimeout(nowNanos);
            if (outcome.action == ScreenT4StreamCodec.ReassemblyOutcome.ACTION_WANT_KEYFRAME) {
                byte nackFlags = (byte) (PacketScreenT4StreamAck.FLAG_STREAM_V3
                    | PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME);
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
                STREAM_REASSEMBLERS.remove(orig);
            } else if (getActiveLocalSwapchain(orig) == null) {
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
        STREAM_REASSEMBLERS.remove(screen);
        if (activeGuiOrigin == screen) {
            activeGuiOrigin = null;
        }
        ScreenT4ClientTexture removed = TEXTURES.remove(screen);
        if (removed != null) {
            enqueueDispose(removed);
        }
    }

    /**
     * Releases all cached GPU textures belonging to {@code unloadedWorld} (or all worlds if
     * {@code unloadedWorld == null}) to prevent {@code WorldClient} and VRAM leaks.
     */
    public static void onClientWorldUnload(World unloadedWorld) {
        while (PENDING_TILE_PACKETS.poll() != null) {
            PENDING_TILE_PACKET_COUNT.decrementAndGet();
        }
        PENDING_TILE_PACKET_COUNT.set(0);
        while (PENDING_STREAM_CHUNKS.poll() != null) {
            PENDING_STREAM_CHUNK_COUNT.decrementAndGet();
        }
        PENDING_STREAM_CHUNK_COUNT.set(0);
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
                STREAM_REASSEMBLERS.remove(te);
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
                    if (!TEXTURES.isEmpty()) {
                        onClientWorldUnload(null);
                    }
                } else {
                    pruneInvalidatedTextures();
                }
            }
        }
    }
}
