package com.ocriscv.display;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

import com.ocriscv.OcRiscVMod;

/**
 * Per-client stateful Stream V3 transport controller for a {@link TileEntityScreenT4} origin.
 *
 * <p>
 * Tracks per-client epoch, sequence numbers, in-flight congestion window, GUI-open vs passive
 * in-world priority throttling, latest-frame-wins dirty tile coalescing, idle lossless refinement
 * of Turbo {@code OP_RGB565_FAST} tiles, and an encoder-owned exact client reference framebuffer
 * ({@link #refPixels} / {@link #refTileHashes}) that is allocated lazily on the encoder thread and
 * freed immediately when the viewer leaves range or the screen unloads.
 */
public final class ScreenT4ClientStream {

    // Flow control & priority constants (GUI open)
    public static final int GUI_MIN_INTERVAL_TICKS = 1;
    public static final int GUI_MAX_IN_FLIGHT_FRAMES = 2;
    public static final int GUI_MAX_IN_FLIGHT_FRAMES_TURBO = 2;
    public static final int GUI_MAX_IN_FLIGHT_BYTES_STD = 192 * 1024;
    public static final int GUI_MAX_IN_FLIGHT_BYTES_TURBO = 2 * 1024 * 1024;
    public static final int GUI_MAX_CHUNKS_PER_TICK_STD = 12;
    public static final int GUI_MAX_CHUNKS_PER_TICK_TURBO = 32;

    // Flow control & priority constants (passive in-world watcher)
    public static final int PASSIVE_CLOSE_INTERVAL_TICKS = 4;
    public static final int PASSIVE_FAR_INTERVAL_TICKS = 8;
    public static final double PASSIVE_FAR_DIST_SQ = 32.0D * 32.0D;
    public static final int PASSIVE_MAX_IN_FLIGHT_FRAMES = 1;
    public static final int PASSIVE_MAX_IN_FLIGHT_BYTES = 48 * 1024;
    public static final int PASSIVE_MAX_CHUNKS_PER_TICK = 4;

    // Turbo flow control for passive close in-world viewers (distSq <= PASSIVE_FAR_DIST_SQ)
    public static final int PASSIVE_TURBO_CLOSE_INTERVAL_TICKS = 1;
    public static final int PASSIVE_TURBO_MAX_CHUNKS_PER_TICK = 16;
    public static final int PASSIVE_TURBO_MAX_IN_FLIGHT_BYTES = 1024 * 1024;
    public static final int PASSIVE_TURBO_MAX_IN_FLIGHT_FRAMES = 2;

    /** Stale ACK recovery timeout (1500 ms) so dropped ACKs/chunks never stall a stream forever. */
    public static final long STALE_ACK_TIMEOUT_NANOS = 1_500_000_000L;

    /** Minimum interval between honoured {@code FLAG_WANT_KEYFRAME} ACKs (anti-DoS rate limit). */
    public static final long WANT_KEYFRAME_COOLDOWN_NANOS = 250_000_000L;

    /** Dirty tile threshold activating Turbo high-motion RGB565_FAST encoding. */
    public static final int TURBO_LOSSY_DIRTY_THRESHOLD = 256;
    /** Raw frame stream byte threshold above which Turbo RGB565_FAST activates. */
    public static final int TURBO_LOSSY_RAW_BUDGET_BYTES = 256 * 1024;

    private static final class InFlightFrame {

        final int seq;
        final int bytes;
        final long sentNanos;

        InFlightFrame(int seq, int bytes, long sentNanos) {
            this.seq = seq;
            this.bytes = bytes;
            this.sentNanos = sentNanos;
        }
    }

    private final Object stateLock = new Object();
    private final UUID playerId;

    private int streamEpoch;
    private int nextFrameSeq;
    private int lastAckedSeq;
    private int inFlightFrames;
    private int inFlightBytes;
    private final ArrayDeque<InFlightFrame> inFlightQueue = new ArrayDeque<InFlightFrame>(4);

    private boolean hasGuiOpen;
    private int syncedWidth;
    private int syncedHeight;
    private int syncedResGen;
    private boolean keyframeRequired;
    private long lastSendTick;
    private long lastAckNanos;
    private long lastActivityNanos;
    private boolean hasHonoredWant;
    private long lastHonoredWantNanos;
    private long wantKeyframeCooldownNanos = WANT_KEYFRAME_COOLDOWN_NANOS;
    private float rttMs;
    private int clientRecvWindowBytes;
    private boolean refinementPending;
    private volatile boolean closed;

    // Dirty bitset accumulated on the server thread while encoding/in-flight (latest-frame-wins)
    private long[] pendingDirtyBits;

    // Strict 1-in-flight encode job guard & ready chunk outbound queue
    private final AtomicBoolean encodingInFlight = new AtomicBoolean(false);
    private final ConcurrentLinkedQueue<PacketScreenT4StreamChunk> readyChunks = new ConcurrentLinkedQueue<PacketScreenT4StreamChunk>();

    // Encoder-thread-owned reference state (allocated lazily on encoder thread, freed on close!)
    private final Object refLock = new Object();
    private int[] refPixels;
    private long[] refTileHashes;
    private boolean[] refTileValid;
    private long[] lossyTileBits;
    private int refWidth;
    private int refHeight;

    // Reusable snapshot buffer owned by this stream (used only when !encodingInFlight)
    private int[] snapshotScratch;

    public ScreenT4ClientStream(UUID playerId, int initialEpoch, long nowNanos) {
        this.playerId = playerId;
        this.streamEpoch = Math.max(1, initialEpoch);
        this.nextFrameSeq = 1;
        this.lastAckedSeq = 0;
        this.keyframeRequired = true;
        this.lastSendTick = Long.MIN_VALUE / 4L;
        this.lastAckNanos = nowNanos;
        this.lastActivityNanos = nowNanos;
    }

    /** Advances an epoch by 1 while guarding against signed 32-bit wrap to &lt;= 0. */
    static int nextEpoch(int current) {
        return (current <= 0 || current == Integer.MAX_VALUE) ? 1 : (current + 1);
    }

    /** Advances {@code current} to at least {@code nextEpoch(current)} and {@code seed}, guarding wrap. */
    static int maxNextEpoch(int current, int seed) {
        int inc = nextEpoch(current);
        if (seed <= 0) {
            return inc;
        }
        return Math.max(inc, seed);
    }

    /** Package-private cooldown override for deterministic unit tests. */
    void setWantKeyframeCooldownNanosForTest(long cooldownNanos) {
        synchronized (stateLock) {
            this.wantKeyframeCooldownNanos = Math.max(0L, cooldownNanos);
        }
    }

    public UUID getPlayerId() {
        return playerId;
    }

    public int getStreamEpoch() {
        synchronized (stateLock) {
            return streamEpoch;
        }
    }

    public int getNextFrameSeq() {
        synchronized (stateLock) {
            return nextFrameSeq;
        }
    }

    public int getLastAckedSeq() {
        synchronized (stateLock) {
            return lastAckedSeq;
        }
    }

    public int getInFlightFrames() {
        synchronized (stateLock) {
            return inFlightFrames;
        }
    }

    public int getInFlightBytes() {
        synchronized (stateLock) {
            return inFlightBytes;
        }
    }

    public boolean hasGuiOpen() {
        synchronized (stateLock) {
            return hasGuiOpen;
        }
    }

    public void setGuiOpen(boolean guiOpen) {
        synchronized (stateLock) {
            this.hasGuiOpen = guiOpen;
        }
    }

    public boolean isKeyframeRequired() {
        synchronized (stateLock) {
            return keyframeRequired;
        }
    }

    public boolean isRefinementPending() {
        synchronized (stateLock) {
            return refinementPending;
        }
    }

    public boolean isEncodingInFlight() {
        return encodingInFlight.get();
    }

    public boolean isClosed() {
        return closed;
    }

    public float getRttMs() {
        synchronized (stateLock) {
            return rttMs;
        }
    }

    public int getSyncedWidth() {
        synchronized (stateLock) {
            return syncedWidth;
        }
    }

    public int getSyncedHeight() {
        synchronized (stateLock) {
            return syncedHeight;
        }
    }

    public int getSyncedResGen() {
        synchronized (stateLock) {
            return syncedResGen;
        }
    }

    public int getReadyChunkCount() {
        return readyChunks.size();
    }

    public boolean hasAllocatedReferenceBuffer() {
        synchronized (refLock) {
            return refPixels != null;
        }
    }

    public int getMinIntervalTicks(double distSq) {
        return getMinIntervalTicks(false, distSq);
    }

    public int getMinIntervalTicks(boolean turbo, double distSq) {
        if (hasGuiOpen()) {
            return GUI_MIN_INTERVAL_TICKS;
        }
        if (distSq > PASSIVE_FAR_DIST_SQ) {
            return PASSIVE_FAR_INTERVAL_TICKS;
        }
        return turbo ? PASSIVE_TURBO_CLOSE_INTERVAL_TICKS : PASSIVE_CLOSE_INTERVAL_TICKS;
    }

    public int getMaxChunksPerTick(boolean turbo) {
        if (hasGuiOpen()) {
            return turbo ? GUI_MAX_CHUNKS_PER_TICK_TURBO : GUI_MAX_CHUNKS_PER_TICK_STD;
        }
        return PASSIVE_MAX_CHUNKS_PER_TICK;
    }

    public int getMaxChunksPerTick(boolean turbo, double distSq) {
        if (hasGuiOpen()) {
            return turbo ? GUI_MAX_CHUNKS_PER_TICK_TURBO : GUI_MAX_CHUNKS_PER_TICK_STD;
        }
        if (turbo && distSq <= PASSIVE_FAR_DIST_SQ) {
            return PASSIVE_TURBO_MAX_CHUNKS_PER_TICK;
        }
        return PASSIVE_MAX_CHUNKS_PER_TICK;
    }

    public int getMaxInFlightFrames() {
        return hasGuiOpen() ? GUI_MAX_IN_FLIGHT_FRAMES : PASSIVE_MAX_IN_FLIGHT_FRAMES;
    }

    public int getMaxInFlightFrames(boolean turbo, double distSq) {
        if (hasGuiOpen()) {
            return turbo ? GUI_MAX_IN_FLIGHT_FRAMES_TURBO : GUI_MAX_IN_FLIGHT_FRAMES;
        }
        if (turbo && distSq <= PASSIVE_FAR_DIST_SQ) {
            return PASSIVE_TURBO_MAX_IN_FLIGHT_FRAMES;
        }
        return PASSIVE_MAX_IN_FLIGHT_FRAMES;
    }

    public int getMaxInFlightBytes(boolean turbo) {
        return getMaxInFlightBytes(turbo, Double.MAX_VALUE);
    }

    public int getMaxInFlightBytes(boolean turbo, double distSq) {
        int base;
        if (hasGuiOpen()) {
            base = turbo ? GUI_MAX_IN_FLIGHT_BYTES_TURBO : GUI_MAX_IN_FLIGHT_BYTES_STD;
        } else if (turbo && distSq <= PASSIVE_FAR_DIST_SQ) {
            base = PASSIVE_TURBO_MAX_IN_FLIGHT_BYTES;
        } else {
            base = PASSIVE_MAX_IN_FLIGHT_BYTES;
        }
        int clientHint;
        synchronized (stateLock) {
            clientHint = clientRecvWindowBytes;
        }
        if (clientHint > 0) {
            return Math.min(base, Math.max(ScreenT4StreamCodec.MAX_CHUNK_PAYLOAD_BYTES, clientHint));
        }
        return base;
    }

    /**
     * ORs newly dirtied tile bits from the shared {@link ScreenT4Buffer} into this stream's
     * per-client dirty accumulator (latest-frame-wins, zero missed tiles).
     */
    public void accumulateDirtyBits(long[] deltaBits) {
        if (deltaBits == null || deltaBits.length == 0 || closed) {
            return;
        }
        synchronized (stateLock) {
            if (pendingDirtyBits == null || pendingDirtyBits.length != deltaBits.length) {
                pendingDirtyBits = new long[deltaBits.length];
            }
            for (int i = 0; i < deltaBits.length; i++) {
                pendingDirtyBits[i] |= deltaBits[i];
            }
        }
    }

    /**
     * Forces a fresh epoch and keyframe (invoked on resolution change, multiblock topology change,
     * or range re-entry).
     *
     * @return the stream's resulting {@code streamEpoch}.
     */
    public int bumpEpochForKeyframe(int newEpoch, long nowNanos) {
        return bumpEpochForKeyframe(newEpoch, 0, 0, 0, nowNanos);
    }

    /**
     * Forces a fresh epoch and keyframe while optionally synchronizing {@code syncedResGen},
     * {@code syncedWidth}, and {@code syncedHeight} so a single resolution change does not
     * double-bump the epoch on the subsequent {@link #tryScheduleEncode} tick.
     *
     * @return the stream's resulting {@code streamEpoch}.
     */
    public int bumpEpochForKeyframe(int newEpoch, int resGen, int width, int height, long nowNanos) {
        synchronized (stateLock) {
            this.streamEpoch = maxNextEpoch(this.streamEpoch, newEpoch);
            this.nextFrameSeq = 1;
            this.lastAckedSeq = 0;
            this.inFlightFrames = 0;
            this.inFlightBytes = 0;
            this.inFlightQueue.clear();
            this.keyframeRequired = true;
            this.refinementPending = false;
            if (width > 0 && height > 0) {
                this.syncedResGen = resGen;
                this.syncedWidth = width;
                this.syncedHeight = height;
            }
            this.lastActivityNanos = nowNanos;
            this.readyChunks.clear();
            if (pendingDirtyBits != null) {
                Arrays.fill(pendingDirtyBits, 0L);
            }
            return this.streamEpoch;
        }
    }

    /**
     * Processes a validated client {@link PacketScreenT4StreamAck}, updating GUI priority state,
     * sliding the congestion window, or triggering an epoch-bumped keyframe on recovery request
     * (guarded by stale-epoch rejection, pending-keyframe deduplication, and a 250 ms anti-DoS
     * cooldown).
     *
     * @return the stream's active {@code streamEpoch} after processing this ACK.
     */
    public int onAck(int ackEpoch, int lastAppliedSeq, byte flags, int recvWindowBytes, int nextEpochSeed,
        long nowNanos) {
        if (closed) {
            return getStreamEpoch();
        }
        synchronized (stateLock) {
            this.hasGuiOpen = (flags & PacketScreenT4StreamAck.FLAG_GUI_OPEN) != 0;
            if (recvWindowBytes > 0) {
                this.clientRecvWindowBytes = recvWindowBytes;
            }
            this.lastAckNanos = nowNanos;
            this.lastActivityNanos = nowNanos;

            if ((flags & PacketScreenT4StreamAck.FLAG_WANT_KEYFRAME) != 0) {
                // Reject stale WANT ACKs from older epochs (allow ackEpoch==0 hello,
                // ackEpoch==streamEpoch recovery, and ackEpoch>streamEpoch P1 recovery).
                if (ackEpoch > 0 && ackEpoch < this.streamEpoch) {
                    return this.streamEpoch;
                }
                // Suppress redundant WANT while a keyframe is already pending, unless the client
                // reports ackEpoch >= streamEpoch (requiring an epoch advance above ackEpoch).
                if (this.keyframeRequired && ackEpoch < this.streamEpoch) {
                    return this.streamEpoch;
                }
                // Honor the first WANT immediately; rate-limit subsequent WANTs to >= 250 ms.
                if (this.hasHonoredWant && (nowNanos - this.lastHonoredWantNanos) < this.wantKeyframeCooldownNanos) {
                    return this.streamEpoch;
                }
                int targetEpoch = maxNextEpoch(this.streamEpoch, nextEpochSeed);
                if (ackEpoch > 0 && ackEpoch < Integer.MAX_VALUE) {
                    targetEpoch = Math.max(targetEpoch, ackEpoch + 1);
                }
                this.streamEpoch = targetEpoch;
                this.nextFrameSeq = 1;
                this.lastAckedSeq = 0;
                this.inFlightFrames = 0;
                this.inFlightBytes = 0;
                this.inFlightQueue.clear();
                this.keyframeRequired = true;
                this.refinementPending = false;
                this.readyChunks.clear();
                this.hasHonoredWant = true;
                this.lastHonoredWantNanos = nowNanos;
                return this.streamEpoch;
            }

            if (ackEpoch != this.streamEpoch) {
                return this.streamEpoch;
            }
            if (lastAppliedSeq > this.lastAckedSeq) {
                this.lastAckedSeq = lastAppliedSeq;
                while (!inFlightQueue.isEmpty()) {
                    InFlightFrame head = inFlightQueue.peekFirst();
                    if (head.seq <= lastAppliedSeq) {
                        inFlightQueue.removeFirst();
                        inFlightFrames = Math.max(0, inFlightFrames - 1);
                        inFlightBytes = Math.max(0, inFlightBytes - head.bytes);
                        long rttNanos = nowNanos - head.sentNanos;
                        if (rttNanos >= 0L) {
                            float sampleMs = rttNanos / 1_000_000.0F;
                            rttMs = (rttMs <= 0.0F) ? sampleMs : (rttMs * 0.75F + sampleMs * 0.25F);
                        }
                    } else {
                        break;
                    }
                }
            }
            return this.streamEpoch;
        }
    }

    /**
     * Polls the next ready chunk matching the current {@code streamEpoch}, automatically discarding
     * any stale chunks from superseded epochs.
     */
    public PacketScreenT4StreamChunk pollReadyChunk(long nowNanos) {
        int curEpoch;
        synchronized (stateLock) {
            curEpoch = this.streamEpoch;
        }
        while (true) {
            PacketScreenT4StreamChunk chunk = readyChunks.poll();
            if (chunk == null) {
                return null;
            }
            if (chunk.getStreamEpoch() == curEpoch) {
                synchronized (stateLock) {
                    this.lastActivityNanos = nowNanos;
                }
                return chunk;
            }
        }
    }

    /**
     * Checks stale ACK timeout (&gt; 1500 ms with in-flight frames and no remaining queued chunks).
     * Recovers cleanly by resetting the stalled window and requesting a fresh keyframe on the next
     * eligible encode so a lost packet/ACK never stalls the viewer permanently.
     */
    public boolean checkStaleAckTimeout(long nowNanos) {
        if (closed || !readyChunks.isEmpty() || encodingInFlight.get()) {
            return false;
        }
        synchronized (stateLock) {
            if (inFlightFrames > 0 && (nowNanos - lastActivityNanos) > STALE_ACK_TIMEOUT_NANOS) {
                inFlightFrames = 0;
                inFlightBytes = 0;
                inFlightQueue.clear();
                keyframeRequired = true;
                lastActivityNanos = nowNanos;
                return true;
            }
            return false;
        }
    }

    /**
     * Attempts to snapshot {@code buffer} and schedule an off-thread Stream V3 encode task if this
     * stream meets its flow-control window, rate-limit interval, and has dirty/keyframe/refinement
     * work pending.
     *
     * @return {@code true} if an encode task was submitted to {@link ScreenT4StreamExecutor}.
     */
    public boolean tryScheduleEncode(ScreenT4Buffer buffer, final int x, final int y, final int z, long nowTick,
        final long nowNanos, double distSq, final boolean turbo) {
        if (buffer == null || closed) {
            return false;
        }
        int maxChunks = getMaxChunksPerTick(turbo, distSq);
        if (readyChunks.size() > maxChunks) {
            return false;
        }
        if (encodingInFlight.get()) {
            return false;
        }

        int curResGen = buffer.getResolutionGeneration();
        int curWidth = buffer.getWidth();
        int curHeight = buffer.getHeight();

        final int encodeEpoch;
        final int encodeSeq;
        final boolean encodeKeyframe;
        final boolean encodeRefinement;
        final long[] capturedDirtyBits;

        synchronized (stateLock) {
            if (closed || readyChunks.size() > maxChunks) {
                return false;
            }
            // Detect resolution mismatch automatically
            if (syncedResGen != curResGen || syncedWidth != curWidth || syncedHeight != curHeight) {
                if (syncedWidth != 0) {
                    streamEpoch = nextEpoch(streamEpoch);
                    nextFrameSeq = 1;
                    lastAckedSeq = 0;
                    inFlightFrames = 0;
                    inFlightBytes = 0;
                    inFlightQueue.clear();
                    readyChunks.clear();
                }
                syncedResGen = curResGen;
                syncedWidth = curWidth;
                syncedHeight = curHeight;
                keyframeRequired = true;
                refinementPending = false;
            }

            // Flow-control window check (always allow starting a frame when inFlightFrames == 0)
            boolean closePassiveTurbo = !hasGuiOpen && turbo && distSq <= PASSIVE_FAR_DIST_SQ;
            int maxFrames = hasGuiOpen ? (turbo ? GUI_MAX_IN_FLIGHT_FRAMES_TURBO : GUI_MAX_IN_FLIGHT_FRAMES)
                : (closePassiveTurbo ? PASSIVE_TURBO_MAX_IN_FLIGHT_FRAMES : PASSIVE_MAX_IN_FLIGHT_FRAMES);
            int maxBytes = getMaxInFlightBytes(turbo, distSq);
            if (inFlightFrames >= maxFrames || (inFlightFrames > 0 && inFlightBytes >= maxBytes)) {
                return false;
            }

            // Interval check (keyframes bypass interval for immediate initial paint/recovery)
            int minInterval;
            if (hasGuiOpen) {
                minInterval = GUI_MIN_INTERVAL_TICKS;
            } else if (distSq > PASSIVE_FAR_DIST_SQ) {
                minInterval = PASSIVE_FAR_INTERVAL_TICKS;
            } else {
                minInterval = turbo ? PASSIVE_TURBO_CLOSE_INTERVAL_TICKS : PASSIVE_CLOSE_INTERVAL_TICKS;
            }
            if (!keyframeRequired && (nowTick - lastSendTick) < minInterval) {
                return false;
            }

            boolean hasDirty = hasAnyBitSet(pendingDirtyBits);
            if (!keyframeRequired && !hasDirty && !refinementPending) {
                return false;
            }

            if (!encodingInFlight.compareAndSet(false, true)) {
                return false;
            }

            encodeKeyframe = keyframeRequired;
            encodeRefinement = !encodeKeyframe && !hasDirty && refinementPending;
            encodeEpoch = streamEpoch;
            encodeSeq = nextFrameSeq;
            if (encodeKeyframe) {
                capturedDirtyBits = null;
                if (pendingDirtyBits != null) {
                    Arrays.fill(pendingDirtyBits, 0L);
                }
            } else if (hasDirty) {
                capturedDirtyBits = Arrays.copyOf(pendingDirtyBits, pendingDirtyBits.length);
                Arrays.fill(pendingDirtyBits, 0L);
            } else {
                capturedDirtyBits = null;
            }
            this.lastSendTick = nowTick;
        }

        // Fast raw pixel snapshot under brief ScreenT4Buffer.lock (< 0.15 ms)
        int[] meta3 = new int[3];
        final int[] snapshotPixels = buffer.snapshotPixelsForStream(snapshotScratch, meta3);
        snapshotScratch = snapshotPixels;
        final int snapW = meta3[0];
        final int snapH = meta3[1];
        final int snapResGen = meta3[2];

        Runnable encodeTask = new Runnable() {

            @Override
            public void run() {
                runEncodeTask(
                    x,
                    y,
                    z,
                    snapshotPixels,
                    snapW,
                    snapH,
                    snapResGen,
                    encodeEpoch,
                    encodeSeq,
                    encodeKeyframe,
                    encodeRefinement,
                    capturedDirtyBits,
                    turbo,
                    nowNanos);
            }
        };

        if (!ScreenT4StreamExecutor.submit(encodeTask)) {
            // Queue saturated: restore dirty bits and clear encodingInFlight cleanly without losing tiles
            synchronized (stateLock) {
                if (capturedDirtyBits != null) {
                    if (pendingDirtyBits == null || pendingDirtyBits.length != capturedDirtyBits.length) {
                        pendingDirtyBits = Arrays.copyOf(capturedDirtyBits, capturedDirtyBits.length);
                    } else {
                        for (int i = 0; i < capturedDirtyBits.length; i++) {
                            pendingDirtyBits[i] |= capturedDirtyBits[i];
                        }
                    }
                }
                if (encodeKeyframe) {
                    keyframeRequired = true;
                }
            }
            encodingInFlight.set(false);
            return false;
        }
        return true;
    }

    private void runEncodeTask(int x, int y, int z, int[] snapshotPixels, int snapW, int snapH, int snapResGen,
        int encodeEpoch, int encodeSeq, boolean encodeKeyframe, boolean encodeRefinement, long[] dirtyBits,
        boolean turbo, long submitNanos) {
        try {
            if (closed) {
                return;
            }
            int tilesX = (snapW + ScreenT4Buffer.TILE_SIZE - 1) / ScreenT4Buffer.TILE_SIZE;
            int tilesY = (snapH + ScreenT4Buffer.TILE_SIZE - 1) / ScreenT4Buffer.TILE_SIZE;
            int totalTiles = tilesX * tilesY;
            int bitWords = Math.max(1, (totalTiles + 63) >>> 6);

            // Lazily allocate or resize reference state strictly on encoder thread
            int[] localRefPixels;
            long[] localRefHashes;
            boolean[] localRefValid;
            long[] localLossyBits;
            boolean effectiveKeyframe = encodeKeyframe;

            synchronized (refLock) {
                if (closed) {
                    return;
                }
                if (refPixels == null || refWidth != snapW || refHeight != snapH) {
                    refPixels = new int[snapW * snapH];
                    refTileHashes = new long[totalTiles];
                    refTileValid = new boolean[totalTiles];
                    lossyTileBits = new long[bitWords];
                    refWidth = snapW;
                    refHeight = snapH;
                    effectiveKeyframe = true;
                }
                localRefPixels = refPixels;
                localRefHashes = refTileHashes;
                localRefValid = refTileValid;
                localLossyBits = lossyTileBits;
            }

            long[] encodeDirty = dirtyBits;
            if (encodeRefinement && !effectiveKeyframe) {
                encodeDirty = Arrays.copyOf(localLossyBits, localLossyBits.length);
                if (!hasAnyBitSet(encodeDirty)) {
                    synchronized (stateLock) {
                        refinementPending = false;
                    }
                    return;
                }
            }

            boolean allowLossy = turbo && !encodeRefinement && countSetBits(encodeDirty, totalTiles, effectiveKeyframe)
                > TURBO_LOSSY_DIRTY_THRESHOLD;

            ScreenT4StreamCodec.EncodedFrame encoded = ScreenT4StreamCodec.encodeFrame(
                snapshotPixels,
                snapW,
                snapH,
                encodeDirty,
                localRefPixels,
                localRefHashes,
                localRefValid,
                effectiveKeyframe,
                allowLossy,
                TURBO_LOSSY_RAW_BUDGET_BYTES,
                localLossyBits);

            if (encoded == null) {
                synchronized (stateLock) {
                    if (streamEpoch == encodeEpoch && encodeRefinement) {
                        refinementPending = false;
                    }
                }
                return;
            }

            List<PacketScreenT4StreamChunk> chunks = ScreenT4StreamCodec
                .sliceToChunks(x, y, z, encodeEpoch, encodeSeq, encoded);
            if (chunks.isEmpty()) {
                return;
            }

            boolean hasMoreLossy = hasAnyBitSet(localLossyBits);
            long doneNanos = System.nanoTime();
            long sentNanos = Math.max(submitNanos, doneNanos);

            synchronized (stateLock) {
                if (closed || streamEpoch != encodeEpoch) {
                    return;
                }
                this.nextFrameSeq = encodeSeq + 1;
                this.syncedWidth = snapW;
                this.syncedHeight = snapH;
                this.syncedResGen = snapResGen;
                if (effectiveKeyframe) {
                    this.keyframeRequired = false;
                }
                this.refinementPending = hasMoreLossy;
                this.inFlightFrames++;
                this.inFlightBytes += encoded.compressedPayload.length;
                this.inFlightQueue.addLast(new InFlightFrame(encodeSeq, encoded.compressedPayload.length, sentNanos));
                this.lastActivityNanos = sentNanos;
                for (int i = 0; i < chunks.size(); i++) {
                    this.readyChunks.add(chunks.get(i));
                }
            }
        } catch (Throwable t) {
            synchronized (stateLock) {
                this.keyframeRequired = true;
            }
            OcRiscVMod.LOG.warn(
                "Stream V3 encode failed for player {} at ({}, {}, {}); forcing keyframe recovery",
                playerId,
                Integer.valueOf(x),
                Integer.valueOf(y),
                Integer.valueOf(z),
                t);
        } finally {
            encodingInFlight.set(false);
            if (closed) {
                releaseReferenceBuffers();
            }
        }
    }

    /**
     * Closes this stream and frees all reference pixel buffers (invoked when the viewer leaves
     * range, disconnects, or the {@link TileEntityScreenT4} unloads/splits).
     */
    public void closeAndRelease() {
        closed = true;
        synchronized (stateLock) {
            readyChunks.clear();
            inFlightQueue.clear();
            inFlightFrames = 0;
            inFlightBytes = 0;
            pendingDirtyBits = null;
            snapshotScratch = null;
        }
        if (!encodingInFlight.get()) {
            releaseReferenceBuffers();
        }
    }

    private void releaseReferenceBuffers() {
        synchronized (refLock) {
            refPixels = null;
            refTileHashes = null;
            refTileValid = null;
            lossyTileBits = null;
            refWidth = 0;
            refHeight = 0;
        }
    }

    private static boolean hasAnyBitSet(long[] bits) {
        if (bits == null) {
            return false;
        }
        for (int i = 0; i < bits.length; i++) {
            if (bits[i] != 0L) {
                return true;
            }
        }
        return false;
    }

    private static int countSetBits(long[] bits, int totalTiles, boolean keyframe) {
        if (keyframe || bits == null) {
            return totalTiles;
        }
        int count = 0;
        for (int i = 0; i < bits.length; i++) {
            count += Long.bitCount(bits[i]);
        }
        return count;
    }
}
