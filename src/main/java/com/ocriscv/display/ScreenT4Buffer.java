package com.ocriscv.display;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Thread-safe 24-bit TrueColor ({@code 0xFFRRGGBB}) pixel framebuffer with {@code 32x32} dirty-tile
 * tracking and fast Deflate ({@link Deflater#BEST_SPEED}) delta encoding/decoding.
 *
 * <p>
 * Every encoded delta batch is strictly bounded to {@link #MAX_PACKET_PAYLOAD_BYTES} (24 KiB),
 * safely under Forge 1.7.10's 32 KiB network packet limit, even on worst-case incompressible
 * random-noise frames.
 */
public final class ScreenT4Buffer {

    public static final int TILE_SIZE = 32;
    public static final int DEFAULT_WIDTH = 1280;
    public static final int DEFAULT_HEIGHT = 960;
    public static final int MIN_WIDTH = 64;
    public static final int MIN_HEIGHT = 64;
    public static final int MAX_WIDTH = 1920;
    public static final int MAX_HEIGHT = 1200;
    public static final int MAX_PIXELS = MAX_WIDTH * MAX_HEIGHT;

    /** Maximum compressed payload size per network packet (strictly &lt;= 24 KiB). */
    public static final int MAX_PACKET_PAYLOAD_BYTES = 24 * 1024;

    /** Maximum allowed inflated delta payload bytes to guard clients against malformed packets. */
    public static final int MAX_DECODED_BYTES = 1024 * 1024;

    public static final int MODE_AUTO = 0;
    public static final int MODE_TEXT = 1;
    public static final int MODE_PIXEL = 2;

    /** Standard resolution presets supported by the Tier 4 screen and UEFI GOP. */
    public static final int[][] PRESETS = new int[][] { { 640, 480 }, { 800, 600 }, { 1024, 768 }, { 1280, 720 },
        { 1280, 800 }, { 1280, 960 }, { 1600, 900 }, { 1920, 1080 } };

    public static final byte DELTA_MAGIC = 0x54; // 'T'
    public static final byte DELTA_VERSION_RGB24 = 0x01;
    public static final byte DELTA_VERSION_V2 = 0x02;

    /** Wire v2 per-tile compact encodings. */
    public static final int TILE_ENC_SOLID_RGB24 = 0;
    public static final int TILE_ENC_RLE_RGB24 = 1;
    public static final int TILE_ENC_RAW_RGB24 = 2;
    public static final int TILE_ENC_COPY_TILE = 3;
    public static final int TILE_ENC_RGB565_FAST = 4;

    private static final int DELTA_HEADER_BYTES = 4;
    private static final int TILE_HEADER_BYTES_V1 = 6;
    private static final int TILE_HEADER_BYTES_V2 = 7;
    private static final int STREAMING_TILE_COUNT_SENTINEL = 0xFFFF;
    private static final int COPY_HASH_TABLE_SIZE = 4096;
    private static final int COPY_HASH_TABLE_MASK = COPY_HASH_TABLE_SIZE - 1;
    private static final int MAX_COALESCED_UPLOAD_RECTS = 8;
    private static final int FULL_UPLOAD_AREA_THRESHOLD_PCT = 65;

    /**
     * Thread-local pooled zlib codecs and reusable scratch arrays eliminating per-packet
     * {@link Deflater}/{@link Inflater} native init/end overhead and GC churn.
     */
    private static final class CodecScratch {

        final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        final Inflater inflater = new Inflater();
        final byte[] hdrBuf = new byte[DELTA_HEADER_BYTES];
        final byte[] tileBuf = new byte[TILE_HEADER_BYTES_V2 + TILE_SIZE * TILE_SIZE * 3 + 16];
        final byte[] rleBuf = new byte[2 + TILE_SIZE * TILE_SIZE * 4];
        final byte[] compOut = new byte[MAX_PACKET_PAYLOAD_BYTES + 8192];
        final byte[] inflateOut = new byte[MAX_DECODED_BYTES];
        final int[] hashToTile = new int[COPY_HASH_TABLE_SIZE];
        final long[] hashKeys = new long[COPY_HASH_TABLE_SIZE];
        final int[] filterScratch = new int[MAX_PIXELS / (TILE_SIZE * TILE_SIZE) + 128];
        final boolean[] inBatchFlags = new boolean[4096];
    }

    private static final ThreadLocal<CodecScratch> CODEC_POOL = new ThreadLocal<CodecScratch>() {

        @Override
        protected CodecScratch initialValue() {
            return new CodecScratch();
        }
    };

    /**
     * Immutable compressed delta packet batch produced by {@link #encodeTilesBatch} or
     * {@link #encodeDirtyBatch}.
     */
    public static final class EncodedBatch {

        public final int width;
        public final int height;
        public final int sequence;
        public final int tileCount;
        public final byte[] payload;

        public EncodedBatch(int width, int height, int sequence, int tileCount, byte[] payload) {
            this.width = width;
            this.height = height;
            this.sequence = sequence;
            this.tileCount = tileCount;
            this.payload = payload;
        }
    }

    private final Object lock = new Object();

    private int width;
    private int height;
    private int tilesX;
    private int tilesY;
    private int totalTiles;
    private int[] pixels;
    private long[] dirtyTiles;
    private long[] streamDirtyTiles;
    private long[] terminalDirtyTiles;
    private long[] refinedPendingTiles;
    private long[] sentTileHashes;
    private boolean[] sentTileHashValid;
    private int dirtyMinY = Integer.MAX_VALUE;
    private int dirtyMaxY = -1;
    private int sequence;
    private int resolutionGeneration;
    private int displayMode = MODE_AUTO;
    private boolean drawnContent;

    // Telemetry from most recent encoded batch
    private int lastBatchSolidCount;
    private int lastBatchRleCount;
    private int lastBatchRawCount;
    private int lastBatchCopyCount;
    private int lastBatchRgb565Count;
    private int lastBatchHashSkippedCount;

    public ScreenT4Buffer() {
        this(DEFAULT_WIDTH, DEFAULT_HEIGHT);
    }

    public ScreenT4Buffer(int width, int height) {
        allocateInternal(width, height);
    }

    private void allocateInternal(int requestedWidth, int requestedHeight) {
        int w = clamp(requestedWidth, MIN_WIDTH, MAX_WIDTH);
        int h = clamp(requestedHeight, MIN_HEIGHT, MAX_HEIGHT);
        if ((long) w * (long) h > MAX_PIXELS) {
            w = DEFAULT_WIDTH;
            h = DEFAULT_HEIGHT;
        }
        this.width = w;
        this.height = h;
        this.tilesX = (w + TILE_SIZE - 1) / TILE_SIZE;
        this.tilesY = (h + TILE_SIZE - 1) / TILE_SIZE;
        this.totalTiles = this.tilesX * this.tilesY;
        this.pixels = new int[w * h];
        Arrays.fill(this.pixels, 0xFF00_0000);
        int words = Math.max(1, (this.totalTiles + 63) >>> 6);
        this.dirtyTiles = new long[words];
        this.streamDirtyTiles = new long[words];
        this.terminalDirtyTiles = new long[words];
        this.refinedPendingTiles = new long[words];
        this.sentTileHashes = new long[this.totalTiles];
        this.sentTileHashValid = new boolean[this.totalTiles];
        this.dirtyMinY = Integer.MAX_VALUE;
        this.dirtyMaxY = -1;
        this.resolutionGeneration++;
        markAllDirtyLocked();
    }

    private static int clamp(int value, int min, int max) {
        if (value < min) {
            return min;
        }
        if (value > max) {
            return max;
        }
        return value;
    }

    public static boolean isValidResolution(int width, int height) {
        return width >= MIN_WIDTH && width <= MAX_WIDTH
            && height >= MIN_HEIGHT
            && height <= MAX_HEIGHT
            && (long) width * (long) height <= MAX_PIXELS;
    }

    /**
     * Computes a crisp 16-pixel-aligned resolution matching the {@code (mbWidth, mbHeight)}
     * multiblock aspect ratio, clamped to {@code [MIN_WIDTH..MAX_WIDTH] x [MIN_HEIGHT..MAX_HEIGHT]}.
     *
     * <p>
     * For a single {@code 1x1} block at the default {@code pixelsPerBlock = 512}, returns
     * {@code 1280x960} (4:3, providing {@code 80x30} columns/rows even in Alpine Linux's 16x32
     * {@code TER16x32} framebuffer font and {@code 160x60} in 8x16 TrueColor text mode).
     * Multi-block screens ({@code mbWidth > 1 || mbHeight > 1}) match the exact {@code W:H}
     * aspect ratio up to {@code 1920x1200} with zero in-world letterboxing.
     */
    public static int[] computeAutoResolution(int mbWidth, int mbHeight, int pixelsPerBlock) {
        int bw = Math.max(1, mbWidth);
        int bh = Math.max(1, mbHeight);
        int ppb = clamp(pixelsPerBlock, 128, MAX_WIDTH);

        if (bw == 1 && bh == 1) {
            double scale = (double) ppb / 512.0D;
            int w = snap16(clamp((int) Math.round(1280.0D * scale), MIN_WIDTH, MAX_WIDTH));
            int h = snap16(clamp((int) Math.round(960.0D * scale), MIN_HEIGHT, MAX_HEIGHT));
            return new int[] { w, h };
        }

        double maxScale = Math.min((double) MAX_WIDTH / (double) bw, (double) MAX_HEIGHT / (double) bh);
        double desiredScale = (double) ppb;
        // Boost 2-block-wide/tall screens so 2x1 reaches 1600x800 (100x25 in TER16x32) at default ppb=512.
        if (Math.max(bw, bh) <= 2) {
            desiredScale = Math.max(desiredScale, ((double) ppb) * (800.0D / 512.0D));
        }
        double effectiveScale = Math.min(desiredScale, maxScale);
        int rawW = (int) Math.round(bw * effectiveScale);
        int rawH = (int) Math.round(bh * effectiveScale);
        int w = snap16(clamp(rawW, MIN_WIDTH, MAX_WIDTH));
        int h = snap16(clamp(rawH, MIN_HEIGHT, MAX_HEIGHT));
        while ((long) w * (long) h > MAX_PIXELS && (w > MIN_WIDTH || h > MIN_HEIGHT)) {
            if (w >= h && w > MIN_WIDTH) {
                w -= 16;
            } else if (h > MIN_HEIGHT) {
                h -= 16;
            } else {
                break;
            }
        }
        return new int[] { w, h };
    }

    private static int snap16(int val) {
        int snapped = (val / 16) * 16;
        if (snapped < MIN_WIDTH) {
            snapped = MIN_WIDTH;
        }
        return snapped;
    }

    public boolean setResolution(int newWidth, int newHeight) {
        if (!isValidResolution(newWidth, newHeight)) {
            return false;
        }
        synchronized (lock) {
            if (this.width == newWidth && this.height == newHeight) {
                return true;
            }
            allocateInternal(newWidth, newHeight);
            return true;
        }
    }

    /**
     * Ensures this buffer's pixel dimensions match {@code (w, h)} cleanly without unnecessary
     * reallocations (used by the client direct swapchain path so GUI mouse mapping stays accurate).
     */
    public void ensurePixelDimensions(int w, int h) {
        if (!isValidResolution(w, h)) {
            return;
        }
        synchronized (lock) {
            if (this.width != w || this.height != h) {
                allocateInternal(w, h);
            }
        }
    }

    public int getWidth() {
        synchronized (lock) {
            return width;
        }
    }

    public int getHeight() {
        synchronized (lock) {
            return height;
        }
    }

    public int getTilesX() {
        synchronized (lock) {
            return tilesX;
        }
    }

    public int getTilesY() {
        synchronized (lock) {
            return tilesY;
        }
    }

    public int getTotalTiles() {
        synchronized (lock) {
            return totalTiles;
        }
    }

    public int getTextColumns() {
        synchronized (lock) {
            return width / BitmapFont8x16.GLYPH_WIDTH;
        }
    }

    public int getTextRows() {
        synchronized (lock) {
            return height / BitmapFont8x16.GLYPH_HEIGHT;
        }
    }

    public int getResolutionGeneration() {
        synchronized (lock) {
            return resolutionGeneration;
        }
    }

    public int getDisplayMode() {
        synchronized (lock) {
            return displayMode;
        }
    }

    public void setDisplayMode(int mode) {
        if (mode != MODE_AUTO && mode != MODE_TEXT && mode != MODE_PIXEL) {
            return;
        }
        synchronized (lock) {
            this.displayMode = mode;
        }
    }

    /** Returns whether any pixel/text/blit draw operation has written into this framebuffer. */
    public boolean hasDrawnContent() {
        synchronized (lock) {
            return drawnContent;
        }
    }

    public static String modeToString(int mode) {
        if (mode == MODE_TEXT) {
            return "text";
        }
        if (mode == MODE_PIXEL) {
            return "pixel";
        }
        return "auto";
    }

    public static int parseMode(String mode) {
        if (mode == null) {
            return -1;
        }
        if ("auto".equalsIgnoreCase(mode)) {
            return MODE_AUTO;
        }
        if ("text".equalsIgnoreCase(mode)) {
            return MODE_TEXT;
        }
        if ("pixel".equalsIgnoreCase(mode)) {
            return MODE_PIXEL;
        }
        return -1;
    }

    // -------------------------------------------------------------------------
    // Dirty tile bitset helpers (caller holds lock)
    // -------------------------------------------------------------------------

    private void expandDirtyBandLocked(int y0, int y1Exclusive) {
        int clampedStart = Math.max(0, y0);
        int clampedEnd = Math.min(height, y1Exclusive) - 1;
        if (clampedStart <= clampedEnd) {
            if (clampedStart < dirtyMinY) {
                dirtyMinY = clampedStart;
            }
            if (clampedEnd > dirtyMaxY) {
                dirtyMaxY = clampedEnd;
            }
        }
    }

    private void resetDirtyBandLocked() {
        dirtyMinY = Integer.MAX_VALUE;
        dirtyMaxY = -1;
    }

    private void markTileDirtyLocked(int tileX, int tileY) {
        if (tileX < 0 || tileX >= tilesX || tileY < 0 || tileY >= tilesY) {
            return;
        }
        int idx = tileY * tilesX + tileX;
        long mask = 1L << (idx & 63);
        dirtyTiles[idx >>> 6] |= mask;
        streamDirtyTiles[idx >>> 6] |= mask;
        terminalDirtyTiles[idx >>> 6] |= mask;
        int py0 = tileY * TILE_SIZE;
        expandDirtyBandLocked(py0, py0 + TILE_SIZE);
    }

    private void markRectDirtyLocked(int x0, int y0, int x1, int y1) {
        if (x0 >= x1 || y0 >= y1) {
            return;
        }
        int tx0 = x0 >>> 5;
        int tx1 = (x1 - 1) >>> 5;
        int ty0 = y0 >>> 5;
        int ty1 = (y1 - 1) >>> 5;
        for (int ty = ty0; ty <= ty1; ty++) {
            int rowBase = ty * tilesX;
            for (int tx = tx0; tx <= tx1; tx++) {
                int idx = rowBase + tx;
                long mask = 1L << (idx & 63);
                dirtyTiles[idx >>> 6] |= mask;
                streamDirtyTiles[idx >>> 6] |= mask;
                terminalDirtyTiles[idx >>> 6] |= mask;
            }
        }
        expandDirtyBandLocked(y0, y1);
    }

    private void markAllDirtyLocked() {
        int fullWords = totalTiles >>> 6;
        for (int i = 0; i < fullWords; i++) {
            dirtyTiles[i] = -1L;
            streamDirtyTiles[i] = -1L;
            terminalDirtyTiles[i] = -1L;
        }
        int rem = totalTiles & 63;
        if (rem > 0 && fullWords < dirtyTiles.length) {
            long mask = (1L << rem) - 1L;
            dirtyTiles[fullWords] = mask;
            streamDirtyTiles[fullWords] = mask;
            terminalDirtyTiles[fullWords] = mask;
        }
        dirtyMinY = 0;
        dirtyMaxY = height - 1;
    }

    public void markAllDirty() {
        synchronized (lock) {
            markAllDirtyLocked();
        }
    }

    public boolean hasDirtyTiles() {
        synchronized (lock) {
            for (int i = 0; i < dirtyTiles.length; i++) {
                if (dirtyTiles[i] != 0L) {
                    return true;
                }
            }
            return false;
        }
    }

    public int getDirtyTileCount() {
        synchronized (lock) {
            int count = 0;
            for (int i = 0; i < dirtyTiles.length; i++) {
                count += Long.bitCount(dirtyTiles[i]);
            }
            return count;
        }
    }

    public boolean hasRefinementTiles() {
        synchronized (lock) {
            for (int i = 0; i < refinedPendingTiles.length; i++) {
                if (refinedPendingTiles[i] != 0L) {
                    return true;
                }
            }
            return false;
        }
    }

    public int getRefinementTileCount() {
        synchronized (lock) {
            int count = 0;
            for (int i = 0; i < refinedPendingTiles.length; i++) {
                count += Long.bitCount(refinedPendingTiles[i]);
            }
            return count;
        }
    }

    /**
     * Promotes any tiles previously sent with lossy {@link #TILE_ENC_RGB565_FAST} back into the
     * dirty bitset so idle ticks refine them to 100% lossless 24-bit TrueColor.
     *
     * @return number of tiles promoted for lossless refinement
     */
    public int promoteLossyTilesForRefinement() {
        synchronized (lock) {
            int promoted = 0;
            for (int i = 0; i < refinedPendingTiles.length; i++) {
                long word = refinedPendingTiles[i];
                if (word != 0L) {
                    promoted += Long.bitCount(word);
                    dirtyTiles[i] |= word;
                    refinedPendingTiles[i] = 0L;
                }
            }
            return promoted;
        }
    }

    public int getLastBatchSolidCount() {
        return lastBatchSolidCount;
    }

    public int getLastBatchRleCount() {
        return lastBatchRleCount;
    }

    public int getLastBatchRawCount() {
        return lastBatchRawCount;
    }

    public int getLastBatchCopyCount() {
        return lastBatchCopyCount;
    }

    public int getLastBatchRgb565Count() {
        return lastBatchRgb565Count;
    }

    public int getLastBatchHashSkippedCount() {
        return lastBatchHashSkippedCount;
    }

    /**
     * Drains up to {@code maxTiles} dirty tile indices (clearing their dirty bits).
     */
    public int[] drainDirtyTileIndices(int maxTiles) {
        if (maxTiles <= 0) {
            return new int[0];
        }
        synchronized (lock) {
            int cap = Math.min(maxTiles, totalTiles);
            int[] temp = new int[cap];
            int count = 0;
            for (int w = 0; w < dirtyTiles.length && count < cap; w++) {
                long word = dirtyTiles[w];
                while (word != 0L && count < cap) {
                    int bit = Long.numberOfTrailingZeros(word);
                    long mask = 1L << bit;
                    word &= ~mask;
                    dirtyTiles[w] &= ~mask;
                    int tileIdx = (w << 6) + bit;
                    if (tileIdx < totalTiles) {
                        temp[count++] = tileIdx;
                    }
                }
            }
            if (count > 0) {
                boolean anyRemaining = false;
                for (int i = 0; i < dirtyTiles.length; i++) {
                    if (dirtyTiles[i] != 0L) {
                        anyRemaining = true;
                        break;
                    }
                }
                if (!anyRemaining) {
                    resetDirtyBandLocked();
                }
            }
            return count == cap ? temp : Arrays.copyOf(temp, count);
        }
    }

    /**
     * Atomically copies and clears the independent Stream V3 dirty-tile bitset so per-client
     * streaming encoders observe every newly dirtied tile even when legacy viewers also drain
     * {@link #dirtyTiles}.
     *
     * @return a newly allocated or resized array containing the drained dirty tile bitset, or
     *         {@code null} if no tiles were dirtied since the last drain.
     */
    public long[] drainStreamDirtyBits(long[] reuse) {
        synchronized (lock) {
            boolean any = false;
            for (int i = 0; i < streamDirtyTiles.length; i++) {
                if (streamDirtyTiles[i] != 0L) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return null;
            }
            long[] out = (reuse != null && reuse.length == streamDirtyTiles.length) ? reuse
                : new long[streamDirtyTiles.length];
            System.arraycopy(streamDirtyTiles, 0, out, 0, streamDirtyTiles.length);
            Arrays.fill(streamDirtyTiles, 0L);
            return out;
        }
    }

    /**
     * Atomically copies and clears the independent Smart Terminal dirty-tile bitset so wireless
     * Smart Terminal sessions observe every newly dirtied tile without competing against physical
     * in-world {@link TileEntityScreenT4} stream viewers.
     *
     * @return a newly allocated or resized array containing the drained dirty tile bitset, or
     *         {@code null} if no tiles were dirtied since the last drain.
     */
    public long[] drainTerminalDirtyBits(long[] reuse) {
        synchronized (lock) {
            boolean any = false;
            for (int i = 0; i < terminalDirtyTiles.length; i++) {
                if (terminalDirtyTiles[i] != 0L) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return null;
            }
            long[] out = (reuse != null && reuse.length == terminalDirtyTiles.length) ? reuse
                : new long[terminalDirtyTiles.length];
            System.arraycopy(terminalDirtyTiles, 0, out, 0, terminalDirtyTiles.length);
            Arrays.fill(terminalDirtyTiles, 0L);
            return out;
        }
    }

    /**
     * Clears legacy dirty tile tracking without touching {@code streamDirtyTiles} (used when only
     * Stream V3 clients are attached so legacy bitset does not accumulate stale bits), and
     * invalidates legacy sent-tile hash / refinement state so future legacy viewers never skip
     * modified tiles against stale hashes.
     */
    public void clearLegacyDirtyTiles() {
        synchronized (lock) {
            Arrays.fill(dirtyTiles, 0L);
            Arrays.fill(refinedPendingTiles, 0L);
            Arrays.fill(sentTileHashValid, false);
            resetDirtyBandLocked();
        }
    }

    /**
     * Takes a fast raw {@code 0xFFRRGGBB} pixel snapshot under a brief lock acquisition for
     * off-thread Stream V3 encoding. Writes {@code [width, height, resolutionGeneration]} into
     * {@code outMeta3} if non-null (length &gt;= 3).
     */
    public int[] snapshotPixelsForStream(int[] reusePixels, int[] outMeta3) {
        synchronized (lock) {
            int len = pixels.length;
            int[] dst = (reusePixels != null && reusePixels.length == len) ? reusePixels : new int[len];
            System.arraycopy(pixels, 0, dst, 0, len);
            if (outMeta3 != null && outMeta3.length >= 3) {
                outMeta3[0] = this.width;
                outMeta3[1] = this.height;
                outMeta3[2] = this.resolutionGeneration;
            }
            return dst;
        }
    }

    /**
     * Writes the inclusive modified scanline range {@code [dirtyMinY, dirtyMaxY]} into
     * {@code outMinMax2} (length &gt;= 2) and returns {@code true} if at least one scanline is
     * dirty.
     */
    public boolean getDirtyBandBounds(int[] outMinMax2) {
        synchronized (lock) {
            if (dirtyMinY > dirtyMaxY || dirtyMinY < 0 || dirtyMaxY >= height) {
                if (outMinMax2 != null && outMinMax2.length >= 2) {
                    outMinMax2[0] = -1;
                    outMinMax2[1] = -1;
                }
                return false;
            }
            if (outMinMax2 != null && outMinMax2.length >= 2) {
                outMinMax2[0] = dirtyMinY;
                outMinMax2[1] = dirtyMaxY;
            }
            return true;
        }
    }

    // -------------------------------------------------------------------------
    // TrueColor pixel & text drawing primitives
    // -------------------------------------------------------------------------

    public void setPixel(int x, int y, int rgb24) {
        int argb = 0xFF00_0000 | (rgb24 & 0x00FF_FFFF);
        synchronized (lock) {
            if (x < 0 || x >= width || y < 0 || y >= height) {
                return;
            }
            int idx = y * width + x;
            if (pixels[idx] != argb) {
                pixels[idx] = argb;
                drawnContent = true;
                markTileDirtyLocked(x >>> 5, y >>> 5);
            }
        }
    }

    public int getPixel(int x, int y) {
        synchronized (lock) {
            if (x < 0 || x >= width || y < 0 || y >= height) {
                return 0;
            }
            return pixels[y * width + x] & 0x00FF_FFFF;
        }
    }

    public void clear(int rgb24) {
        int argb = 0xFF00_0000 | (rgb24 & 0x00FF_FFFF);
        synchronized (lock) {
            boolean changed = false;
            for (int i = 0; i < pixels.length; i++) {
                if (pixels[i] != argb) {
                    pixels[i] = argb;
                    changed = true;
                }
            }
            if (changed) {
                if ((rgb24 & 0x00FF_FFFF) != 0) {
                    drawnContent = true;
                }
                markAllDirtyLocked();
            }
        }
    }

    public void fillRect(int x, int y, int w, int h, int rgb24) {
        if (w <= 0 || h <= 0) {
            return;
        }
        int argb = 0xFF00_0000 | (rgb24 & 0x00FF_FFFF);
        synchronized (lock) {
            int x0 = Math.max(0, x);
            int y0 = Math.max(0, y);
            int x1 = (int) Math.min((long) width, (long) x + (long) w);
            int y1 = (int) Math.min((long) height, (long) y + (long) h);
            if (x0 >= x1 || y0 >= y1) {
                return;
            }
            for (int row = y0; row < y1; row++) {
                int base = row * width;
                for (int col = x0; col < x1; col++) {
                    if (pixels[base + col] != argb) {
                        pixels[base + col] = argb;
                        drawnContent = true;
                        markTileDirtyLocked(col >>> 5, row >>> 5);
                    }
                }
            }
        }
    }

    /**
     * Blits packed 24-bit RGB bytes ({@code R, G, B} per pixel, length &gt;= {@code w * h * 3}).
     */
    public void blitRgb24(int x, int y, int w, int h, byte[] rgb24Bytes) {
        if (w <= 0 || h <= 0 || rgb24Bytes == null || rgb24Bytes.length < 3) {
            return;
        }
        long maxPixels = (long) (rgb24Bytes.length / 3);
        synchronized (lock) {
            int x0 = Math.max(0, x);
            int y0 = Math.max(0, y);
            int x1 = (int) Math.min((long) width, (long) x + (long) w);
            int y1 = (int) Math.min((long) height, (long) y + (long) h);
            if (x0 >= x1 || y0 >= y1) {
                return;
            }
            for (int row = y0; row < y1; row++) {
                long srcRow = (long) row - (long) y;
                int dstBase = row * width;
                for (int col = x0; col < x1; col++) {
                    long srcPixelIdx = srcRow * (long) w + ((long) col - (long) x);
                    if (srcPixelIdx < 0L || srcPixelIdx >= maxPixels) {
                        break;
                    }
                    int srcOff = (int) (srcPixelIdx * 3L);
                    int r = rgb24Bytes[srcOff] & 0xFF;
                    int g = rgb24Bytes[srcOff + 1] & 0xFF;
                    int b = rgb24Bytes[srcOff + 2] & 0xFF;
                    int argb = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                    if (pixels[dstBase + col] != argb) {
                        pixels[dstBase + col] = argb;
                        drawnContent = true;
                        markTileDirtyLocked(col >>> 5, row >>> 5);
                    }
                }
            }
        }
    }

    /**
     * Blits packed 32-bit {@code x8r8g8b8} / {@code 0xXXRRGGBB} pixels (length &gt;= {@code w * h}),
     * marking each affected {@code 32x32} tile dirty at most once instead of per pixel.
     */
    public void blitXrgb32(int x, int y, int w, int h, int[] xrgb32) {
        if (w <= 0 || h <= 0 || xrgb32 == null || xrgb32.length == 0) {
            return;
        }
        synchronized (lock) {
            int x0 = Math.max(0, x);
            int y0 = Math.max(0, y);
            int x1 = (int) Math.min((long) width, (long) x + (long) w);
            int y1 = (int) Math.min((long) height, (long) y + (long) h);
            if (x0 >= x1 || y0 >= y1) {
                return;
            }
            int tx0 = x0 >>> 5;
            int tx1 = (x1 - 1) >>> 5;
            int ty0 = y0 >>> 5;
            int ty1 = (y1 - 1) >>> 5;
            long srcLenL = (long) xrgb32.length;
            long wL = (long) w;
            for (int ty = ty0; ty <= ty1; ty++) {
                int rStart = Math.max(y0, ty << 5);
                int rEnd = Math.min(y1, (ty + 1) << 5);
                for (int tx = tx0; tx <= tx1; tx++) {
                    int cStart = Math.max(x0, tx << 5);
                    int cEnd = Math.min(x1, (tx + 1) << 5);
                    boolean tileChanged = false;
                    for (int row = rStart; row < rEnd; row++) {
                        long srcRowBase = ((long) row - (long) y) * wL;
                        int dstBase = row * width;
                        for (int col = cStart; col < cEnd; col++) {
                            long srcIdxL = srcRowBase + ((long) col - (long) x);
                            if (srcIdxL < 0L || srcIdxL >= srcLenL) {
                                break;
                            }
                            int argb = 0xFF00_0000 | (xrgb32[(int) srcIdxL] & 0x00FF_FFFF);
                            if (pixels[dstBase + col] != argb) {
                                pixels[dstBase + col] = argb;
                                tileChanged = true;
                            }
                        }
                    }
                    if (tileChanged) {
                        drawnContent = true;
                        markTileDirtyLocked(tx, ty);
                    }
                }
            }
        }
    }

    /**
     * Atomically commits all dirty {@code 32x32} tiles (or the full frame when {@code fullCopy} is
     * {@code true}) from an {@code x8r8g8b8} source buffer into this framebuffer under ONE single
     * {@link #lock} acquisition, eliminating inter-tile tearing windows.
     *
     * @return number of tiles processed
     */
    public int commitTilesFromXrgb32(int[] srcXrgb, int srcW, int srcH, boolean[] dirtyTileFlags, int tileCols,
        int tileRows, boolean fullCopy) {
        if (srcXrgb == null || srcW <= 0 || srcH <= 0 || srcXrgb.length < srcW * srcH) {
            return 0;
        }
        synchronized (lock) {
            int maxW = Math.min(this.width, srcW);
            int maxH = Math.min(this.height, srcH);
            if (maxW <= 0 || maxH <= 0) {
                return 0;
            }
            if (fullCopy) {
                int copied = 0;
                int maxTx = Math.min(this.tilesX, (maxW + TILE_SIZE - 1) / TILE_SIZE);
                int maxTy = Math.min(this.tilesY, (maxH + TILE_SIZE - 1) / TILE_SIZE);
                for (int ty = 0; ty < maxTy; ty++) {
                    for (int tx = 0; tx < maxTx; tx++) {
                        copyTileLocked(tx, ty, srcXrgb, srcW, maxW, maxH);
                        copied++;
                    }
                }
                return copied;
            }
            if (dirtyTileFlags == null || tileCols <= 0 || tileRows <= 0) {
                return 0;
            }
            int limitTx = Math.min(this.tilesX, tileCols);
            int limitTy = Math.min(this.tilesY, tileRows);
            int copied = 0;
            for (int ty = 0; ty < limitTy; ty++) {
                int rowBase = ty * tileCols;
                for (int tx = 0; tx < limitTx; tx++) {
                    int idx = rowBase + tx;
                    if (idx < dirtyTileFlags.length && dirtyTileFlags[idx]) {
                        copyTileLocked(tx, ty, srcXrgb, srcW, maxW, maxH);
                        copied++;
                    }
                }
            }
            return copied;
        }
    }

    /**
     * Zero-allocation bitset overload of {@link #commitTilesFromXrgb32} committing all tiles whose
     * bit is set in {@code dirtyTileBits} (or the full frame when {@code fullCopy} is {@code true})
     * under ONE single {@link #lock} acquisition.
     *
     * @return number of tiles processed
     */
    public int commitTilesFromXrgb32Bits(int[] srcXrgb, int srcW, int srcH, long[] dirtyTileBits, int tileCols,
        int tileRows, boolean fullCopy) {
        if (srcXrgb == null || srcW <= 0 || srcH <= 0 || srcXrgb.length < srcW * srcH) {
            return 0;
        }
        synchronized (lock) {
            int maxW = Math.min(this.width, srcW);
            int maxH = Math.min(this.height, srcH);
            if (maxW <= 0 || maxH <= 0) {
                return 0;
            }
            if (fullCopy) {
                int copied = 0;
                int maxTx = Math.min(this.tilesX, (maxW + TILE_SIZE - 1) / TILE_SIZE);
                int maxTy = Math.min(this.tilesY, (maxH + TILE_SIZE - 1) / TILE_SIZE);
                for (int ty = 0; ty < maxTy; ty++) {
                    for (int tx = 0; tx < maxTx; tx++) {
                        copyTileLocked(tx, ty, srcXrgb, srcW, maxW, maxH);
                        copied++;
                    }
                }
                return copied;
            }
            if (dirtyTileBits == null || tileCols <= 0 || tileRows <= 0) {
                return 0;
            }
            int total = tileCols * tileRows;
            int words = Math.min(dirtyTileBits.length, (total + 63) >>> 6);
            int copied = 0;
            for (int w = 0; w < words; w++) {
                long word = dirtyTileBits[w];
                while (word != 0L) {
                    int bit = Long.numberOfTrailingZeros(word);
                    word &= word - 1L;
                    int tileIdx = (w << 6) + bit;
                    if (tileIdx >= total) {
                        break;
                    }
                    int ty = tileIdx / tileCols;
                    int tx = tileIdx - ty * tileCols;
                    if (tx < this.tilesX && ty < this.tilesY) {
                        copyTileLocked(tx, ty, srcXrgb, srcW, maxW, maxH);
                        copied++;
                    }
                }
            }
            return copied;
        }
    }

    private void copyTileLocked(int tileX, int tileY, int[] srcPixels, int srcStride, int maxW, int maxH) {
        int px0 = tileX * TILE_SIZE;
        int py0 = tileY * TILE_SIZE;
        int px1 = Math.min(maxW, px0 + TILE_SIZE);
        int py1 = Math.min(maxH, py0 + TILE_SIZE);
        if (px0 >= px1 || py0 >= py1) {
            return;
        }
        boolean changed = false;
        for (int y = py0; y < py1; y++) {
            int dstRow = y * width;
            int srcRow = y * srcStride;
            for (int x = px0; x < px1; x++) {
                int argb = 0xFF00_0000 | (srcPixels[srcRow + x] & 0x00FF_FFFF);
                if (pixels[dstRow + x] != argb) {
                    pixels[dstRow + x] = argb;
                    changed = true;
                }
            }
        }
        if (changed) {
            drawnContent = true;
            markTileDirtyLocked(tileX, tileY);
        }
    }

    /**
     * Fast tile-level import from an external {@code x8r8g8b8} framebuffer (such as
     * {@link com.ocriscv.platform.FramebufferDevice}) for a single {@code 32x32} tile.
     */
    public void copyTileFromXrgb32(int tileX, int tileY, int[] srcPixels, int srcWidth, int srcHeight) {
        if (srcPixels == null || srcWidth <= 0 || srcHeight <= 0) {
            return;
        }
        synchronized (lock) {
            if (tileX < 0 || tileX >= tilesX || tileY < 0 || tileY >= tilesY) {
                return;
            }
            int px0 = tileX * TILE_SIZE;
            int py0 = tileY * TILE_SIZE;
            int px1 = Math.min(Math.min(width, srcWidth), px0 + TILE_SIZE);
            int py1 = Math.min(Math.min(height, srcHeight), py0 + TILE_SIZE);
            boolean changed = false;
            for (int y = py0; y < py1; y++) {
                int dstRow = y * width;
                int srcRow = y * srcWidth;
                for (int x = px0; x < px1; x++) {
                    int argb = 0xFF00_0000 | (srcPixels[srcRow + x] & 0x00FF_FFFF);
                    if (pixels[dstRow + x] != argb) {
                        pixels[dstRow + x] = argb;
                        changed = true;
                    }
                }
            }
            if (changed) {
                drawnContent = true;
                markTileDirtyLocked(tileX, tileY);
            }
        }
    }

    /**
     * Computes the aspect-preserving centered letterbox/pillarbox destination viewport
     * {@code [offX, offY, outW, outH]} for blitting a {@code srcW x srcH} source image into a
     * {@code dstW x dstH} framebuffer (matching {@link #blitScaledXrgb32}).
     */
    public static int[] computeLetterboxViewport(int srcW, int srcH, int dstW, int dstH) {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) {
            return new int[] { 0, 0, Math.max(1, dstW), Math.max(1, dstH) };
        }
        if (srcW == dstW && srcH == dstH) {
            return new int[] { 0, 0, dstW, dstH };
        }
        int outW;
        int outH;
        if ((long) dstW * (long) srcH <= (long) dstH * (long) srcW) {
            outW = dstW;
            outH = Math.max(1, (int) Math.round((double) dstW * (double) srcH / (double) srcW));
        } else {
            outH = dstH;
            outW = Math.max(1, (int) Math.round((double) dstH * (double) srcW / (double) srcH));
        }
        if (outW > dstW) {
            outW = dstW;
        }
        if (outH > dstH) {
            outH = dstH;
        }
        int offX = (dstW - outW) / 2;
        int offY = (dstH - outH) / 2;
        return new int[] { offX, offY, outW, outH };
    }

    /**
     * Inverse-maps a {@code dstW x dstH} framebuffer pointer coordinate {@code (px, py)} through
     * the active {@code srcW x srcH} letterbox/pillarbox viewport into
     * {@code [mappedX, mappedY, mappedW, mappedH]} clamped cleanly to the content rectangle.
     */
    public static int[] mapPointerThroughLetterbox(int px, int py, int dstW, int dstH, int srcW, int srcH) {
        if (srcW <= 0 || srcH <= 0 || (srcW == dstW && srcH == dstH)) {
            int w = Math.max(1, dstW);
            int h = Math.max(1, dstH);
            return new int[] { Math.max(0, Math.min(w - 1, px)), Math.max(0, Math.min(h - 1, py)), w, h };
        }
        int[] vp = computeLetterboxViewport(srcW, srcH, dstW, dstH);
        int offX = vp[0];
        int offY = vp[1];
        int outW = Math.max(1, vp[2]);
        int outH = Math.max(1, vp[3]);
        int relX = Math.max(0, Math.min(outW - 1, px - offX));
        int relY = Math.max(0, Math.min(outH - 1, py - offY));
        return new int[] { relX, relY, outW, outH };
    }

    /**
     * Scales and centers a rectangular source region {@code (srcX, srcY, subW, subH)} from an
     * {@code x8r8g8b8} buffer ({@code srcWidth x srcHeight}) into this framebuffer while preserving
     * exact aspect ratio (black letterbox/pillarbox bars) WITHOUT mutating this buffer's
     * resolution. Marks only changed {@code 32x32} tiles dirty.
     */
    public void blitScaledXrgb32(int[] srcPixels, int srcWidth, int srcHeight, int srcX, int srcY, int subW, int subH) {
        if (srcPixels == null || srcWidth <= 0 || srcHeight <= 0 || subW <= 0 || subH <= 0) {
            return;
        }
        int sx0 = Math.max(0, Math.min(srcWidth - 1, srcX));
        int sy0 = Math.max(0, Math.min(srcHeight - 1, srcY));
        int sw = Math.max(1, Math.min(subW, srcWidth - sx0));
        int sh = Math.max(1, Math.min(subH, srcHeight - sy0));

        synchronized (lock) {
            int dstW = this.width;
            int dstH = this.height;
            if (dstW <= 0 || dstH <= 0) {
                return;
            }
            if (sx0 == 0 && sy0 == 0 && sw == dstW && sh == dstH && srcWidth == dstW) {
                // Fast exact 1:1 path
                for (int y = 0; y < dstH; y++) {
                    int rowBase = y * dstW;
                    for (int x = 0; x < dstW; x++) {
                        int idx = rowBase + x;
                        if (idx >= srcPixels.length) {
                            break;
                        }
                        int argb = 0xFF00_0000 | (srcPixels[idx] & 0x00FF_FFFF);
                        if (pixels[idx] != argb) {
                            pixels[idx] = argb;
                            markTileDirtyLocked(x >>> 5, y >>> 5);
                        }
                    }
                }
                return;
            }

            // Compute aspect-preserving centered destination viewport inside dstW x dstH.
            int[] vp = computeLetterboxViewport(sw, sh, dstW, dstH);
            int offX = vp[0];
            int offY = vp[1];
            int outW = vp[2];
            int outH = vp[3];

            // Precompute nearest-neighbor X lookup table for fast inner scanline blit.
            int[] xMap = new int[outW];
            for (int dx = 0; dx < outW; dx++) {
                xMap[dx] = sx0 + (int) (((long) dx * (long) sw) / (long) outW);
            }

            final int black = 0xFF00_0000;
            for (int dy = 0; dy < dstH; dy++) {
                int dstRow = dy * dstW;
                if (dy < offY || dy >= offY + outH) {
                    for (int dx = 0; dx < dstW; dx++) {
                        if (pixels[dstRow + dx] != black) {
                            pixels[dstRow + dx] = black;
                            markTileDirtyLocked(dx >>> 5, dy >>> 5);
                        }
                    }
                    continue;
                }
                int sy = sy0 + (int) (((long) (dy - offY) * (long) sh) / (long) outH);
                int srcRow = sy * srcWidth;
                for (int dx = 0; dx < offX; dx++) {
                    if (pixels[dstRow + dx] != black) {
                        pixels[dstRow + dx] = black;
                        markTileDirtyLocked(dx >>> 5, dy >>> 5);
                    }
                }
                for (int dx = 0; dx < outW; dx++) {
                    int sIdx = srcRow + xMap[dx];
                    int argb = (sIdx >= 0 && sIdx < srcPixels.length) ? (0xFF00_0000 | (srcPixels[sIdx] & 0x00FF_FFFF))
                        : black;
                    int pxIdx = dstRow + offX + dx;
                    if (pixels[pxIdx] != argb) {
                        pixels[pxIdx] = argb;
                        markTileDirtyLocked((offX + dx) >>> 5, dy >>> 5);
                    }
                }
                for (int dx = offX + outW; dx < dstW; dx++) {
                    if (pixels[dstRow + dx] != black) {
                        pixels[dstRow + dx] = black;
                        markTileDirtyLocked(dx >>> 5, dy >>> 5);
                    }
                }
            }
        }
    }

    /**
     * Copies a rectangular region within the framebuffer, handling overlapping source and
     * destination regions cleanly.
     */
    public void copyRect(int sx, int sy, int w, int h, int dx, int dy) {
        if (w <= 0 || h <= 0 || (sx == dx && sy == dy)) {
            return;
        }
        synchronized (lock) {
            // Clip source and destination together in 64-bit arithmetic so offsets stay aligned without int overflow.
            long adjSxL = sx;
            long adjSyL = sy;
            long adjDxL = dx;
            long adjDyL = dy;
            long copyWL = w;
            long copyHL = h;

            if (adjSxL < 0L) {
                copyWL += adjSxL;
                adjDxL -= adjSxL;
                adjSxL = 0L;
            }
            if (adjSyL < 0L) {
                copyHL += adjSyL;
                adjDyL -= adjSyL;
                adjSyL = 0L;
            }
            if (adjDxL < 0L) {
                copyWL += adjDxL;
                adjSxL -= adjDxL;
                adjDxL = 0L;
            }
            if (adjDyL < 0L) {
                copyHL += adjDyL;
                adjSyL -= adjDyL;
                adjDyL = 0L;
            }
            if (adjSxL >= (long) width || adjSyL >= (long) height
                || adjDxL >= (long) width
                || adjDyL >= (long) height) {
                return;
            }
            copyWL = Math.min(copyWL, Math.min((long) width - adjSxL, (long) width - adjDxL));
            copyHL = Math.min(copyHL, Math.min((long) height - adjSyL, (long) height - adjDyL));
            if (copyWL <= 0L || copyHL <= 0L) {
                return;
            }
            int adjSx = (int) adjSxL;
            int adjSy = (int) adjSyL;
            int adjDx = (int) adjDxL;
            int adjDy = (int) adjDyL;
            int copyW = (int) copyWL;
            int copyH = (int) copyHL;

            if (adjDy > adjSy) {
                for (int row = copyH - 1; row >= 0; row--) {
                    int sBase = (adjSy + row) * width + adjSx;
                    int dBase = (adjDy + row) * width + adjDx;
                    int dRow = adjDy + row;
                    for (int c = 0; c < copyW; c++) {
                        int p = pixels[sBase + c];
                        if (pixels[dBase + c] != p) {
                            pixels[dBase + c] = p;
                            markTileDirtyLocked((adjDx + c) >>> 5, dRow >>> 5);
                        }
                    }
                }
            } else if (adjDy < adjSy || adjDx <= adjSx) {
                for (int row = 0; row < copyH; row++) {
                    int sBase = (adjSy + row) * width + adjSx;
                    int dBase = (adjDy + row) * width + adjDx;
                    int dRow = adjDy + row;
                    for (int c = 0; c < copyW; c++) {
                        int p = pixels[sBase + c];
                        if (pixels[dBase + c] != p) {
                            pixels[dBase + c] = p;
                            markTileDirtyLocked((adjDx + c) >>> 5, dRow >>> 5);
                        }
                    }
                }
            } else {
                // Same row overlapping right shift (adjDy == adjSy && adjDx > adjSx): copy right-to-left.
                for (int row = 0; row < copyH; row++) {
                    int sBase = (adjSy + row) * width + adjSx;
                    int dBase = (adjDy + row) * width + adjDx;
                    int dRow = adjDy + row;
                    for (int c = copyW - 1; c >= 0; c--) {
                        int p = pixels[sBase + c];
                        if (pixels[dBase + c] != p) {
                            pixels[dBase + c] = p;
                            markTileDirtyLocked((adjDx + c) >>> 5, dRow >>> 5);
                        }
                    }
                }
            }
        }
    }

    /**
     * Renders a single 8x16 TrueColor text cell at character grid coordinate {@code (col, row)},
     * marking affected tiles dirty only if at least one pixel actually changed.
     */
    public void renderTextCell(int col, int row, char ch, int fgRgb24, int bgRgb24) {
        int px = col * BitmapFont8x16.GLYPH_WIDTH;
        int py = row * BitmapFont8x16.GLYPH_HEIGHT;
        synchronized (lock) {
            if (px < 0 || py < 0 || px >= width || py >= height) {
                return;
            }
            if (BitmapFont8x16.renderGlyphDiff(pixels, width, width, height, px, py, ch, fgRgb24, bgRgb24)) {
                drawnContent = true;
                int x1 = Math.min(width, px + BitmapFont8x16.GLYPH_WIDTH);
                int y1 = Math.min(height, py + BitmapFont8x16.GLYPH_HEIGHT);
                markRectDirtyLocked(px, py, x1, y1);
            }
        }
    }

    /**
     * Renders a horizontal TrueColor text string starting at character grid coordinate
     * {@code (col, row)}, clipping at the right edge and marking only tiles whose pixels changed.
     */
    public void renderTextString(int col, int row, String text, int fgRgb24, int bgRgb24) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int py = row * BitmapFont8x16.GLYPH_HEIGHT;
        synchronized (lock) {
            if (py < 0 || py >= height) {
                return;
            }
            int yEnd = Math.min(height, py + BitmapFont8x16.GLYPH_HEIGHT);
            int len = text.length();
            for (int i = 0; i < len; i++) {
                int px = (col + i) * BitmapFont8x16.GLYPH_WIDTH;
                if (px >= width) {
                    break;
                }
                if (px + BitmapFont8x16.GLYPH_WIDTH <= 0) {
                    continue;
                }
                if (BitmapFont8x16
                    .renderGlyphDiff(pixels, width, width, height, px, py, text.charAt(i), fgRgb24, bgRgb24)) {
                    drawnContent = true;
                    int xStart = Math.max(0, px);
                    int xEnd = Math.min(width, px + BitmapFont8x16.GLYPH_WIDTH);
                    if (xStart < xEnd) {
                        markRectDirtyLocked(xStart, py, xEnd, yEnd);
                    }
                }
            }
        }
    }

    /**
     * Fast single-lock vertical text scroll shifting the rendered 8x16 text region up by
     * {@code cellRows} character rows ({@code cellRows * 16} pixels) using ONE single
     * {@link System#arraycopy} instead of re-rasterizing thousands of glyph cells.
     *
     * @param cellRows number of character rows to scroll upward
     * @return {@code true} if pixels were shifted or cleared
     */
    public boolean shiftTextPixelsUp(int cellRows) {
        return shiftTextPixelsUp(cellRows, 0x000000);
    }

    /**
     * Fast single-lock vertical text scroll shifting the rendered 8x16 text region up by
     * {@code cellRows} character rows and filling the vacated bottom rows with {@code bgRgb24}.
     */
    public boolean shiftTextPixelsUp(int cellRows, int bgRgb24) {
        if (cellRows <= 0) {
            return false;
        }
        int bgArgb = 0xFF00_0000 | (bgRgb24 & 0x00FF_FFFF);
        synchronized (lock) {
            int maxRows = this.height / BitmapFont8x16.GLYPH_HEIGHT;
            int usedH = maxRows * BitmapFont8x16.GLYPH_HEIGHT;
            if (usedH <= 0 || this.width <= 0) {
                return false;
            }
            int shiftPx = cellRows * BitmapFont8x16.GLYPH_HEIGHT;
            if (shiftPx >= usedH) {
                Arrays.fill(this.pixels, 0, usedH * this.width, bgArgb);
            } else {
                int keepPixels = (usedH - shiftPx) * this.width;
                System.arraycopy(this.pixels, shiftPx * this.width, this.pixels, 0, keepPixels);
                Arrays.fill(this.pixels, keepPixels, usedH * this.width, bgArgb);
            }
            this.drawnContent = true;
            markRectDirtyLocked(0, 0, this.width, usedH);
            return true;
        }
    }

    /**
     * Single-lock batch TrueColor 8x16 text cell renderer (1 lock acquisition per terminal flush
     * instead of thousands of per-cell {@link #renderTextCell} locks).
     *
     * @param rows            character rows ({@code [maxRows][maxCols]})
     * @param fgColors        24-bit RGB foreground colors per cell
     * @param bgColors        24-bit RGB background colors per cell
     * @param dirtyRows       row dirty flags (if {@code null}, renders all rows {@code 0..maxRows-1})
     * @param maxCols         columns to render
     * @param maxRows         rows to render
     * @param drawCursor      whether to invert foreground/background at {@code (cursorX, cursorY)}
     * @param cursorX         cursor column
     * @param cursorY         cursor row
     * @param clearMargins    if {@code true}, clears unused right/bottom margins outside the text grid
     * @param marginBgRgb24   24-bit RGB color for cleared margins
     * @param outDirtyMinMax2 optional {@code int[2]} receiving tight inclusive modified scanline band
     *                        {@code [minY, maxY]} (or {@code [-1, -1]} if no pixel changed)
     * @return {@code true} if at least one pixel changed
     */
    public boolean renderTextCellsBatch(char[][] rows, int[][] fgColors, int[][] bgColors, boolean[] dirtyRows,
        int maxCols, int maxRows, boolean drawCursor, int cursorX, int cursorY, boolean clearMargins, int marginBgRgb24,
        int[] outDirtyMinMax2) {
        if (rows == null || fgColors == null || bgColors == null || maxCols <= 0 || maxRows <= 0) {
            if (outDirtyMinMax2 != null && outDirtyMinMax2.length >= 2) {
                outDirtyMinMax2[0] = -1;
                outDirtyMinMax2[1] = -1;
            }
            return false;
        }
        synchronized (lock) {
            int cols = Math.min(maxCols, this.width / BitmapFont8x16.GLYPH_WIDTH);
            int rowLim = Math.min(Math.min(maxRows, rows.length), this.height / BitmapFont8x16.GLYPH_HEIGHT);
            int minY = Integer.MAX_VALUE;
            int maxY = -1;
            boolean anyChanged = false;

            if (clearMargins) {
                int usedW = cols * BitmapFont8x16.GLYPH_WIDTH;
                int usedH = rowLim * BitmapFont8x16.GLYPH_HEIGHT;
                int marginArgb = 0xFF00_0000 | (marginBgRgb24 & 0x00FF_FFFF);
                if (usedW < this.width) {
                    for (int r = 0; r < this.height; r++) {
                        int base = r * this.width;
                        boolean rowChg = false;
                        for (int c = usedW; c < this.width; c++) {
                            if (this.pixels[base + c] != marginArgb) {
                                this.pixels[base + c] = marginArgb;
                                rowChg = true;
                            }
                        }
                        if (rowChg) {
                            anyChanged = true;
                            if (r < minY) {
                                minY = r;
                            }
                            if (r > maxY) {
                                maxY = r;
                            }
                        }
                    }
                    if (anyChanged) {
                        markRectDirtyLocked(usedW, 0, this.width, this.height);
                    }
                }
                if (usedH < this.height) {
                    boolean botChg = false;
                    for (int r = usedH; r < this.height; r++) {
                        int base = r * this.width;
                        for (int c = 0; c < this.width; c++) {
                            if (this.pixels[base + c] != marginArgb) {
                                this.pixels[base + c] = marginArgb;
                                botChg = true;
                            }
                        }
                    }
                    if (botChg) {
                        anyChanged = true;
                        if (usedH < minY) {
                            minY = usedH;
                        }
                        if (this.height - 1 > maxY) {
                            maxY = this.height - 1;
                        }
                        markRectDirtyLocked(0, usedH, this.width, this.height);
                    }
                }
            }

            for (int y = 0; y < rowLim; y++) {
                if (dirtyRows != null && (y >= dirtyRows.length || !dirtyRows[y])) {
                    continue;
                }
                char[] rowChars = rows[y];
                int[] rowFg = fgColors[y];
                int[] rowBg = bgColors[y];
                if (rowChars == null || rowFg == null || rowBg == null) {
                    continue;
                }
                int rowCols = Math.min(cols, Math.min(rowChars.length, Math.min(rowFg.length, rowBg.length)));
                int py = y * BitmapFont8x16.GLYPH_HEIGHT;
                int yEnd = Math.min(this.height, py + BitmapFont8x16.GLYPH_HEIGHT);
                int rowMinX = Integer.MAX_VALUE;
                int rowMaxX = -1;
                for (int x = 0; x < rowCols; x++) {
                    int fg = rowFg[x];
                    int bg = rowBg[x];
                    if (drawCursor && y == cursorY && x == cursorX) {
                        int tmp = fg;
                        fg = bg;
                        bg = tmp;
                    }
                    int px = x * BitmapFont8x16.GLYPH_WIDTH;
                    if (BitmapFont8x16.renderGlyphDiff(
                        this.pixels,
                        this.width,
                        this.width,
                        this.height,
                        px,
                        py,
                        rowChars[x],
                        fg,
                        bg)) {
                        if (px < rowMinX) {
                            rowMinX = px;
                        }
                        int xEnd = Math.min(this.width, px + BitmapFont8x16.GLYPH_WIDTH);
                        if (xEnd > rowMaxX) {
                            rowMaxX = xEnd;
                        }
                    }
                }
                if (rowMinX < rowMaxX) {
                    this.drawnContent = true;
                    anyChanged = true;
                    markRectDirtyLocked(rowMinX, py, rowMaxX, yEnd);
                    if (py < minY) {
                        minY = py;
                    }
                    if (yEnd - 1 > maxY) {
                        maxY = yEnd - 1;
                    }
                }
            }

            if (outDirtyMinMax2 != null && outDirtyMinMax2.length >= 2) {
                if (anyChanged && minY <= maxY) {
                    outDirtyMinMax2[0] = minY;
                    outDirtyMinMax2[1] = maxY;
                } else {
                    outDirtyMinMax2[0] = -1;
                    outDirtyMinMax2[1] = -1;
                }
            }
            return anyChanged;
        }
    }

    /**
     * Convenience overload of {@link #renderTextCellsBatch} without margin clearing.
     */
    public boolean renderTextCellsBatch(char[][] rows, int[][] fgColors, int[][] bgColors, boolean[] dirtyRows,
        int maxCols, int maxRows, boolean drawCursor, int cursorX, int cursorY, int[] outDirtyMinMax2) {
        return renderTextCellsBatch(
            rows,
            fgColors,
            bgColors,
            dirtyRows,
            maxCols,
            maxRows,
            drawCursor,
            cursorX,
            cursorY,
            false,
            0x000000,
            outDirtyMinMax2);
    }

    /**
     * Publishes this buffer's current pixels tear-free straight into {@code swapchain} with the
     * given inclusive dirty scanline band {@code [dirtyMinY .. dirtyMaxY]} (or full frame if
     * {@code dirtyMinY < 0 || dirtyMaxY < dirtyMinY}).
     */
    public void publishToDirectSwapchain(ScreenT4DirectSwapchain swapchain, int dirtyMinY, int dirtyMaxY) {
        if (swapchain == null) {
            return;
        }
        synchronized (lock) {
            swapchain.publishFrame(this.pixels, this.width, this.height, dirtyMinY, dirtyMaxY);
        }
    }

    /**
     * Publishes this buffer's current dirty scanline band (or full frame if the swapchain is not
     * yet active) into {@code swapchain} under a single lock acquisition.
     */
    public boolean publishDirtyBandToDirectSwapchain(ScreenT4DirectSwapchain swapchain, boolean forceFull) {
        if (swapchain == null) {
            return false;
        }
        synchronized (lock) {
            if (forceFull || !swapchain.isActive()) {
                swapchain.publishFrame(this.pixels, this.width, this.height, 0, this.height - 1);
                return true;
            }
            if (this.dirtyMinY <= this.dirtyMaxY && this.dirtyMinY >= 0 && this.dirtyMaxY < this.height) {
                swapchain.publishFrame(this.pixels, this.width, this.height, this.dirtyMinY, this.dirtyMaxY);
                return true;
            }
            return false;
        }
    }

    // -------------------------------------------------------------------------
    // Client OpenGL texture pixel copy helpers (SSE2 / IntBuffer fast packing + rect coalescing)
    // -------------------------------------------------------------------------

    /**
     * Copies a full frame into a direct RGBA byte buffer ({@code R, G, B, A} per pixel) for
     * {@code glTexImage2D} / {@code glTexSubImage2D} using {@link NativeVideoBridge#packXrgbToRgbaDirect}.
     */
    public void copyFullFrameRgba(ByteBuffer dst) {
        synchronized (lock) {
            packRectRgbaLocked(0, 0, this.width, this.height, dst);
        }
    }

    /**
     * Atomically copies the full framebuffer into {@code dst} (packed 32-bit RGBA) and clears all
     * dirty tile bits under a single {@link #lock} acquisition so concurrent updates cannot lose
     * dirty notifications between full-frame readback and dirty-bit clearing.
     *
     * <p>
     * Writes {@code [width, height, resolutionGeneration]} into {@code outMeta3} if provided
     * (length &gt;= 3). Returns {@code false} (without clearing dirty bits) if {@code dst} does
     * not have enough capacity for the current dimensions.
     */
    public boolean copyFullFrameRgbaAndClearDirty(ByteBuffer dst, int[] outMeta3) {
        if (dst == null) {
            return false;
        }
        synchronized (lock) {
            int count = pixels.length;
            int requiredBytes = count * 4;
            if (outMeta3 != null && outMeta3.length >= 3) {
                outMeta3[0] = this.width;
                outMeta3[1] = this.height;
                outMeta3[2] = this.resolutionGeneration;
            }
            if (dst.capacity() < requiredBytes) {
                return false;
            }
            packRectRgbaLocked(0, 0, this.width, this.height, dst);
            Arrays.fill(dirtyTiles, 0L);
            resetDirtyBandLocked();
            return true;
        }
    }

    /**
     * Atomically packs full-width scanlines {@code [minY .. maxY]} (inclusive) into {@code dst}
     * (tightly packed 32-bit RGBA, {@code GL_UNPACK_ROW_LENGTH = 0}, 4-byte aligned) and clears
     * dirty tile bits and dirty scanline bounds.
     */
    public boolean copyBandRgbaAndClearDirty(int minY, int maxY, ByteBuffer dst) {
        if (dst == null) {
            return false;
        }
        synchronized (lock) {
            int y0 = Math.max(0, minY);
            int y1 = Math.min(this.height - 1, maxY);
            if (y0 > y1) {
                return false;
            }
            int bandH = y1 - y0 + 1;
            int requiredBytes = this.width * bandH * 4;
            if (dst.capacity() < requiredBytes) {
                return false;
            }
            packRectRgbaLocked(0, y0, this.width, bandH, dst);
            Arrays.fill(dirtyTiles, 0L);
            resetDirtyBandLocked();
            return true;
        }
    }

    /**
     * Atomically reads the current dirty scanline band {@code [dirtyMinY .. dirtyMaxY]}, packs it
     * tightly into {@code dst} for a single-call {@code glTexSubImage2D(0, dirtyMinY, w, dirtyH)},
     * and clears dirty tile bits &amp; band bounds under one {@link #lock} acquisition.
     *
     * <p>
     * Writes {@code [width, height, resolutionGeneration, dirtyMinY, dirtyMaxY]} into
     * {@code outBandMeta5} (length &gt;= 5). Returns {@code false} without clearing dirty bits if
     * nothing is dirty ({@code dirtyMinY == -1}) or if {@code dst} lacks capacity.
     */
    public boolean copyDirtyBandRgbaAndClearDirty(ByteBuffer dst, int[] outBandMeta5) {
        if (dst == null) {
            return false;
        }
        synchronized (lock) {
            int y0 = this.dirtyMinY;
            int y1 = this.dirtyMaxY;
            boolean hasBand = (y0 <= y1 && y0 >= 0 && y1 < this.height);
            if (!hasBand) {
                // Fallback: if dirtyTiles has bits set (e.g. from promoteLossyTilesForRefinement),
                // compute exact scanline bounds from dirtyTiles.
                int minTy = Integer.MAX_VALUE;
                int maxTy = -1;
                for (int w = 0; w < dirtyTiles.length; w++) {
                    long word = dirtyTiles[w];
                    while (word != 0L) {
                        int bit = Long.numberOfTrailingZeros(word);
                        word &= ~(1L << bit);
                        int tid = (w << 6) + bit;
                        if (tid < totalTiles) {
                            int ty = tid / tilesX;
                            if (ty < minTy) {
                                minTy = ty;
                            }
                            if (ty > maxTy) {
                                maxTy = ty;
                            }
                        }
                    }
                }
                if (minTy <= maxTy) {
                    y0 = minTy * TILE_SIZE;
                    y1 = Math.min(this.height - 1, (maxTy + 1) * TILE_SIZE - 1);
                    hasBand = true;
                }
            }
            if (outBandMeta5 != null && outBandMeta5.length >= 5) {
                outBandMeta5[0] = this.width;
                outBandMeta5[1] = this.height;
                outBandMeta5[2] = this.resolutionGeneration;
                outBandMeta5[3] = hasBand ? y0 : -1;
                outBandMeta5[4] = hasBand ? y1 : -1;
            }
            if (!hasBand) {
                return false;
            }
            int bandH = y1 - y0 + 1;
            int requiredBytes = this.width * bandH * 4;
            if (dst.capacity() < requiredBytes) {
                return false;
            }
            packRectRgbaLocked(0, y0, this.width, bandH, dst);
            Arrays.fill(dirtyTiles, 0L);
            resetDirtyBandLocked();
            return true;
        }
    }

    /**
     * Copies a single {@code 32x32} tile (clipped to framebuffer bounds) into a direct RGBA byte
     * buffer for {@code glTexSubImage2D}, returning {@code [px, py, tileW, tileH]} or {@code null}
     * if out of bounds.
     */
    public int[] copyTileRgba(int tileIndex, ByteBuffer dst) {
        int[] rect = new int[4];
        return copyTileRgba(tileIndex, dst, rect) ? rect : null;
    }

    /**
     * Zero-allocation variant of {@link #copyTileRgba(int, ByteBuffer)} writing
     * {@code [px, py, tileW, tileH]} into {@code outRect4}.
     */
    public boolean copyTileRgba(int tileIndex, ByteBuffer dst, int[] outRect4) {
        synchronized (lock) {
            if (tileIndex < 0 || tileIndex >= totalTiles) {
                return false;
            }
            int tileY = tileIndex / tilesX;
            int tileX = tileIndex - tileY * tilesX;
            int px = tileX * TILE_SIZE;
            int py = tileY * TILE_SIZE;
            int tw = Math.min(TILE_SIZE, width - px);
            int th = Math.min(TILE_SIZE, height - py);
            packRectRgbaLocked(px, py, tw, th, dst);
            if (outRect4 != null && outRect4.length >= 4) {
                outRect4[0] = px;
                outRect4[1] = py;
                outRect4[2] = tw;
                outRect4[3] = th;
            }
            return true;
        }
    }

    /**
     * Tightly packs arbitrary rectangle {@code [x, x + w) x [y, y + h)} into a direct RGBA
     * {@link ByteBuffer} (4-byte aligned, {@code GL_UNPACK_ROW_LENGTH = 0}) via SSE2 or fast
     * 32-bit packing.
     */
    public boolean copyRectRgba(int x, int y, int w, int h, ByteBuffer dst) {
        synchronized (lock) {
            if (x < 0 || y < 0 || w <= 0 || h <= 0 || x + w > width || y + h > height) {
                return false;
            }
            packRectRgbaLocked(x, y, w, h, dst);
            return true;
        }
    }

    private void packRectRgbaLocked(int px, int py, int rw, int rh, ByteBuffer dst) {
        NativeVideoBridge.packXrgbToRgbaDirect(pixels, py * width + px, rw, rh, width, dst);
    }

    /**
     * Coalesces dirty {@code 32x32} tile indices into an optimal list of tightly-packed upload
     * rectangles {@code [x, y, w, h]} for {@code glTexSubImage2D}:
     * <ul>
     * <li>If dirty tile count &lt;= 8, emits individual clipped tiles.</li>
     * <li>If dirty area exceeds 65% of the frame, collapses to a single full-frame rect.</li>
     * <li>Otherwise merges contiguous horizontal tile runs and vertically adjacent same-span strips,
     * greedily coalescing minimum-waste pairs until at most 8 upload rects remain (or collapsing to
     * full frame if the coalesced upload area exceeds 65%).</li>
     * </ul>
     */
    public static List<int[]> coalesceDirtyTiles(int[] dirtyIndices, int tilesX, int tilesY, int width, int height) {
        List<int[]> rects = new ArrayList<int[]>(MAX_COALESCED_UPLOAD_RECTS);
        if (dirtyIndices == null || dirtyIndices.length == 0
            || tilesX <= 0
            || tilesY <= 0
            || width <= 0
            || height <= 0) {
            return rects;
        }
        int totalTiles = tilesX * tilesY;
        if (dirtyIndices.length * 100 > totalTiles * FULL_UPLOAD_AREA_THRESHOLD_PCT) {
            rects.add(new int[] { 0, 0, width, height });
            return rects;
        }
        if (dirtyIndices.length <= MAX_COALESCED_UPLOAD_RECTS) {
            for (int i = 0; i < dirtyIndices.length; i++) {
                int idx = dirtyIndices[i];
                if (idx < 0 || idx >= totalTiles) {
                    continue;
                }
                int ty = idx / tilesX;
                int tx = idx - ty * tilesX;
                int px = tx * TILE_SIZE;
                int py = ty * TILE_SIZE;
                int tw = Math.min(TILE_SIZE, width - px);
                int th = Math.min(TILE_SIZE, height - py);
                if (tw > 0 && th > 0) {
                    rects.add(new int[] { px, py, tw, th });
                }
            }
            return rects;
        }

        // Build per-row dirty presence table and merge horizontal runs into strips.
        boolean[] dirtyMap = new boolean[totalTiles];
        for (int i = 0; i < dirtyIndices.length; i++) {
            int idx = dirtyIndices[i];
            if (idx >= 0 && idx < totalTiles) {
                dirtyMap[idx] = true;
            }
        }
        List<int[]> strips = new ArrayList<int[]>(32);
        for (int ty = 0; ty < tilesY; ty++) {
            int rowBase = ty * tilesX;
            int py = ty * TILE_SIZE;
            int th = Math.min(TILE_SIZE, height - py);
            int tx = 0;
            while (tx < tilesX) {
                if (!dirtyMap[rowBase + tx]) {
                    tx++;
                    continue;
                }
                int startTx = tx;
                while (tx < tilesX && dirtyMap[rowBase + tx]) {
                    tx++;
                }
                int px = startTx * TILE_SIZE;
                int rxEnd = Math.min(width, tx * TILE_SIZE);
                int rw = rxEnd - px;
                if (rw <= 0 || th <= 0) {
                    continue;
                }
                // Try vertical merge with an existing strip ending exactly at py with identical [px, rw].
                boolean merged = false;
                for (int s = strips.size() - 1; s >= 0; s--) {
                    int[] prev = strips.get(s);
                    if (prev[1] + prev[3] < py) {
                        break;
                    }
                    if (prev[0] == px && prev[2] == rw && prev[1] + prev[3] == py) {
                        prev[3] += th;
                        merged = true;
                        break;
                    }
                }
                if (!merged) {
                    strips.add(new int[] { px, py, rw, th });
                }
            }
        }

        // Greedily merge minimum-waste pairs until <= MAX_COALESCED_UPLOAD_RECTS remain.
        while (strips.size() > MAX_COALESCED_UPLOAD_RECTS) {
            int bestA = 0;
            int bestB = 1;
            long bestWaste = Long.MAX_VALUE;
            int bestUx = 0;
            int bestUy = 0;
            int bestUw = 0;
            int bestUh = 0;
            int n = strips.size();
            for (int a = 0; a < n; a++) {
                int[] ra = strips.get(a);
                long areaA = (long) ra[2] * (long) ra[3];
                for (int b = a + 1; b < n; b++) {
                    int[] rb = strips.get(b);
                    int ux0 = Math.min(ra[0], rb[0]);
                    int uy0 = Math.min(ra[1], rb[1]);
                    int ux1 = Math.max(ra[0] + ra[2], rb[0] + rb[2]);
                    int uy1 = Math.max(ra[1] + ra[3], rb[1] + rb[3]);
                    int uw = ux1 - ux0;
                    int uh = uy1 - uy0;
                    long unionArea = (long) uw * (long) uh;
                    long waste = unionArea - areaA - (long) rb[2] * (long) rb[3];
                    if (waste < bestWaste) {
                        bestWaste = waste;
                        bestA = a;
                        bestB = b;
                        bestUx = ux0;
                        bestUy = uy0;
                        bestUw = uw;
                        bestUh = uh;
                    }
                }
            }
            int[] dst = strips.get(bestA);
            dst[0] = bestUx;
            dst[1] = bestUy;
            dst[2] = bestUw;
            dst[3] = bestUh;
            strips.remove(bestB);
        }

        long coalescedArea = 0L;
        for (int i = 0; i < strips.size(); i++) {
            int[] r = strips.get(i);
            coalescedArea += (long) r[2] * (long) r[3];
        }
        long frameArea = (long) width * (long) height;
        if (coalescedArea * 100L > frameArea * (long) FULL_UPLOAD_AREA_THRESHOLD_PCT) {
            rects.add(new int[] { 0, 0, width, height });
            return rects;
        }
        rects.addAll(strips);
        return rects;
    }

    // -------------------------------------------------------------------------
    // Zero-Alloc Single-Pass Wire v2 Deflate Dirty-Tile Encoder & v1/v2 Decoder
    // -------------------------------------------------------------------------

    /**
     * Drains dirty tiles and encodes a single compressed v2 packet batch strictly &lt;=
     * {@code maxPayloadBytes} (clamped to {@link #MAX_PACKET_PAYLOAD_BYTES}). Any drained tiles
     * that do not fit in this batch are re-marked dirty so zero updates are lost.
     *
     * @return an {@link EncodedBatch}, or {@code null} if no tiles were dirty or changed.
     */
    public EncodedBatch encodeDirtyBatch(int maxTiles, int maxPayloadBytes) {
        return encodeDirtyBatch(maxTiles, maxPayloadBytes, true, false);
    }

    /**
     * Drains dirty tiles with configurable {@code COPY_TILE} clean-tile matching and optional
     * Turbo fast-motion {@link #TILE_ENC_RGB565_FAST} encoding (auto-refined to lossless on idle).
     */
    public EncodedBatch encodeDirtyBatch(int maxTiles, int maxPayloadBytes, boolean allowCleanCopy,
        boolean allowLossyRgb565) {
        int cap = Math.max(1, maxTiles);
        int limit = Math.max(4096, Math.min(maxPayloadBytes, MAX_PACKET_PAYLOAD_BYTES));
        int[] drained = drainDirtyTileIndices(cap);
        if (drained.length == 0) {
            return null;
        }
        return encodeBatchInternal(drained, 0, drained.length, limit, true, allowCleanCopy, allowLossyRgb565);
    }

    private void reMarkDirtyLocked(int[] tileIndices, int startIdx, int endIdx) {
        for (int i = startIdx; i < endIdx; i++) {
            int idx = tileIndices[i];
            if (idx >= 0 && idx < totalTiles) {
                dirtyTiles[idx >>> 6] |= (1L << (idx & 63));
            }
        }
    }

    /**
     * Encodes up to {@code maxCount} tiles starting at {@code startOffset} from
     * {@code tileIndices} into a single Deflate-compressed v2 packet guaranteed to be strictly
     * {@code <= maxPayloadBytes} (capped at {@link #MAX_PACKET_PAYLOAD_BYTES}).
     */
    public EncodedBatch encodeTilesBatch(int[] tileIndices, int startOffset, int maxCount, int maxPayloadBytes) {
        return encodeTilesBatch(tileIndices, startOffset, maxCount, maxPayloadBytes, false, false);
    }

    public EncodedBatch encodeTilesBatch(int[] tileIndices, int startOffset, int maxCount, int maxPayloadBytes,
        boolean allowCleanCopy, boolean allowLossyRgb565) {
        if (tileIndices == null || startOffset < 0 || startOffset >= tileIndices.length || maxCount <= 0) {
            return null;
        }
        int limit = Math.max(4096, Math.min(maxPayloadBytes, MAX_PACKET_PAYLOAD_BYTES));
        int available = Math.min(maxCount, tileIndices.length - startOffset);
        return encodeBatchInternal(tileIndices, startOffset, available, limit, false, allowCleanCopy, allowLossyRgb565);
    }

    /**
     * Legacy wire v1 ({@link #DELTA_VERSION_RGB24}) encoder retained package-private solely for
     * backward-compatibility unit tests.
     */
    EncodedBatch encodeTilesBatchV1ForTest(int[] tileIndices, int startOffset, int maxCount, int maxPayloadBytes) {
        if (tileIndices == null || startOffset < 0 || startOffset >= tileIndices.length || maxCount <= 0) {
            return null;
        }
        CodecScratch scratch = CODEC_POOL.get();
        int limit = Math.max(4096, Math.min(maxPayloadBytes, MAX_PACKET_PAYLOAD_BYTES));
        int available = Math.min(maxCount, tileIndices.length - startOffset);
        synchronized (lock) {
            int seq = ++this.sequence;
            int valid = 0;
            int rawEst = DELTA_HEADER_BYTES;
            int[] validIdx = scratch.filterScratch;
            for (int i = 0; i < available; i++) {
                int tileIdx = tileIndices[startOffset + i];
                if (tileIdx < 0 || tileIdx >= totalTiles) {
                    continue;
                }
                int ty = tileIdx / tilesX;
                int tx = tileIdx - ty * tilesX;
                int tw = Math.min(TILE_SIZE, width - tx * TILE_SIZE);
                int th = Math.min(TILE_SIZE, height - ty * TILE_SIZE);
                int tileBytes = TILE_HEADER_BYTES_V1 + tw * th * 3;
                if (valid > 0 && rawEst + tileBytes > limit - 64) {
                    break;
                }
                validIdx[valid++] = tileIdx;
                rawEst += tileBytes;
            }
            if (valid == 0) {
                return null;
            }
            byte[] raw = new byte[rawEst];
            raw[0] = DELTA_MAGIC;
            raw[1] = DELTA_VERSION_RGB24;
            raw[2] = (byte) ((valid >>> 8) & 0xFF);
            raw[3] = (byte) (valid & 0xFF);
            int pos = DELTA_HEADER_BYTES;
            for (int i = 0; i < valid; i++) {
                int tileIdx = validIdx[i];
                int ty = tileIdx / tilesX;
                int tx = tileIdx - ty * tilesX;
                int px = tx * TILE_SIZE;
                int py = ty * TILE_SIZE;
                int tw = Math.min(TILE_SIZE, width - px);
                int th = Math.min(TILE_SIZE, height - py);
                raw[pos++] = (byte) ((tx >>> 8) & 0xFF);
                raw[pos++] = (byte) (tx & 0xFF);
                raw[pos++] = (byte) ((ty >>> 8) & 0xFF);
                raw[pos++] = (byte) (ty & 0xFF);
                raw[pos++] = (byte) (tw & 0xFF);
                raw[pos++] = (byte) (th & 0xFF);
                for (int r = 0; r < th; r++) {
                    int rowBase = (py + r) * width + px;
                    for (int c = 0; c < tw; c++) {
                        int p = pixels[rowBase + c];
                        raw[pos++] = (byte) ((p >>> 16) & 0xFF);
                        raw[pos++] = (byte) ((p >>> 8) & 0xFF);
                        raw[pos++] = (byte) (p & 0xFF);
                    }
                }
            }
            Deflater def = scratch.deflater;
            def.reset();
            def.setInput(raw, 0, pos);
            def.finish();
            int compPos = 0;
            while (!def.finished()) {
                int n = def.deflate(scratch.compOut, compPos, scratch.compOut.length - compPos);
                if (n <= 0) {
                    break;
                }
                compPos += n;
            }
            return new EncodedBatch(width, height, seq, valid, Arrays.copyOf(scratch.compOut, compPos));
        }
    }

    private EncodedBatch encodeBatchInternal(int[] tileIndices, int startOffset, int count, int limit,
        boolean dirtyMode, boolean allowCleanCopy, boolean allowLossyRgb565) {
        CodecScratch scratch = CODEC_POOL.get();
        int[] candidateIdx = scratch.filterScratch;
        boolean[] inBatch = scratch.inBatchFlags;
        int[] hashToTile = scratch.hashToTile;
        long[] hashKeys = scratch.hashKeys;

        synchronized (lock) {
            int snapTotal = this.totalTiles;
            int snapTilesX = this.tilesX;
            int snapW = this.width;
            int snapH = this.height;

            // 1. Filter valid indices and (in live dirty mode) deduplicate unchanged 64-bit tile hashes.
            int filteredCount = 0;
            int hashSkipped = 0;
            for (int i = 0; i < count; i++) {
                int tileIdx = tileIndices[startOffset + i];
                if (tileIdx < 0 || tileIdx >= snapTotal) {
                    continue;
                }
                if (dirtyMode && sentTileHashValid[tileIdx] && !isRefinementPendingLocked(tileIdx)) {
                    int ty = tileIdx / snapTilesX;
                    int tx = tileIdx - ty * snapTilesX;
                    long curHash = computeTileHashLocked(tx, ty);
                    if (curHash == sentTileHashes[tileIdx]) {
                        hashSkipped++;
                        continue;
                    }
                }
                candidateIdx[filteredCount++] = tileIdx;
            }

            if (filteredCount == 0) {
                this.lastBatchSolidCount = 0;
                this.lastBatchRleCount = 0;
                this.lastBatchRawCount = 0;
                this.lastBatchCopyCount = 0;
                this.lastBatchRgb565Count = 0;
                this.lastBatchHashSkippedCount = hashSkipped;
                return null;
            }

            // 2. Prepare O(1) COPY_TILE hash lookup table using only safe tiles already known on client.
            Arrays.fill(hashToTile, -1);
            if (allowCleanCopy) {
                int clearLimit = Math.min(snapTotal, inBatch.length);
                Arrays.fill(inBatch, 0, clearLimit, false);
                for (int i = 0; i < filteredCount; i++) {
                    int tid = candidateIdx[i];
                    if (tid < inBatch.length) {
                        inBatch[tid] = true;
                    }
                }
                for (int tid = 0; tid < snapTotal; tid++) {
                    if (!sentTileHashValid[tid]) {
                        continue;
                    }
                    if ((dirtyTiles[tid >>> 6] & (1L << (tid & 63))) != 0L) {
                        continue;
                    }
                    if (tid < inBatch.length && inBatch[tid]) {
                        continue;
                    }
                    long h = sentTileHashes[tid];
                    int slot = hashSlot(h);
                    hashToTile[slot] = tid;
                    hashKeys[slot] = h;
                }
            }

            // 3. Single-pass streaming Deflate packing (stops cleanly <= limit, zero binary search!).
            Deflater def = scratch.deflater;
            def.reset();
            byte[] compOut = scratch.compOut;
            int compPos = 0;

            byte[] hdr = scratch.hdrBuf;
            hdr[0] = DELTA_MAGIC;
            hdr[1] = DELTA_VERSION_V2;
            hdr[2] = (byte) ((STREAMING_TILE_COUNT_SENTINEL >>> 8) & 0xFF);
            hdr[3] = (byte) (STREAMING_TILE_COUNT_SENTINEL & 0xFF);
            def.setInput(hdr, 0, DELTA_HEADER_BYTES);
            compPos = deflateAvailable(def, compOut, compPos);

            int sinceSyncRaw = DELTA_HEADER_BYTES;
            int packed = 0;
            int solidCnt = 0;
            int rleCnt = 0;
            int rawCnt = 0;
            int copyCnt = 0;
            int rgb565Cnt = 0;

            for (int i = 0; i < filteredCount; i++) {
                int tileIdx = candidateIdx[i];
                int ty = tileIdx / snapTilesX;
                int tx = tileIdx - ty * snapTilesX;
                int px = tx * TILE_SIZE;
                int py = ty * TILE_SIZE;
                int tw = Math.min(TILE_SIZE, snapW - px);
                int th = Math.min(TILE_SIZE, snapH - py);

                long tileHash = computeTileHashLocked(tx, ty);
                int encKind = encodeSingleTileV2Locked(
                    scratch,
                    tx,
                    ty,
                    px,
                    py,
                    tw,
                    th,
                    tileIdx,
                    tileHash,
                    allowLossyRgb565,
                    hashToTile,
                    hashKeys);
                int tileLen = encKind >>> 8;
                int encType = encKind & 0xFF;

                // Single-pass budget check: sync-flush only when raw budget nears limit!
                if (packed > 0 && compPos + sinceSyncRaw + tileLen + 64 > limit) {
                    compPos = deflateSyncFlush(def, compOut, compPos);
                    sinceSyncRaw = 0;
                    if (compPos + tileLen + 64 > limit) {
                        break;
                    }
                }

                def.setInput(scratch.tileBuf, 0, tileLen);
                compPos = deflateAvailable(def, compOut, compPos);
                sinceSyncRaw += tileLen;
                packed++;

                switch (encType) {
                    case TILE_ENC_SOLID_RGB24:
                        solidCnt++;
                        break;
                    case TILE_ENC_RLE_RGB24:
                        rleCnt++;
                        break;
                    case TILE_ENC_COPY_TILE:
                        copyCnt++;
                        break;
                    case TILE_ENC_RGB565_FAST:
                        rgb565Cnt++;
                        break;
                    default:
                        rawCnt++;
                        break;
                }

                if (encType == TILE_ENC_RGB565_FAST) {
                    if (dirtyMode) {
                        refinedPendingTiles[tileIdx >>> 6] |= (1L << (tileIdx & 63));
                        sentTileHashValid[tileIdx] = false;
                    }
                } else {
                    if (dirtyMode) {
                        refinedPendingTiles[tileIdx >>> 6] &= ~(1L << (tileIdx & 63));
                        sentTileHashes[tileIdx] = tileHash;
                        sentTileHashValid[tileIdx] = true;
                    }
                    // Newly emitted lossless tile is now safe for subsequent tiles in this batch to COPY_TILE!
                    int slot = hashSlot(tileHash);
                    hashToTile[slot] = tileIdx;
                    hashKeys[slot] = tileHash;
                }
            }

            if (dirtyMode && packed < filteredCount) {
                reMarkDirtyLocked(candidateIdx, packed, filteredCount);
            }

            if (packed == 0) {
                return null;
            }

            def.finish();
            while (!def.finished()) {
                int avail = compOut.length - compPos;
                if (avail <= 0) {
                    break;
                }
                int n = def.deflate(compOut, compPos, avail);
                if (n <= 0) {
                    break;
                }
                compPos += n;
            }

            int seq = ++this.sequence;
            this.lastBatchSolidCount = solidCnt;
            this.lastBatchRleCount = rleCnt;
            this.lastBatchRawCount = rawCnt;
            this.lastBatchCopyCount = copyCnt;
            this.lastBatchRgb565Count = rgb565Cnt;
            this.lastBatchHashSkippedCount = hashSkipped;

            return new EncodedBatch(snapW, snapH, seq, packed, Arrays.copyOf(compOut, compPos));
        }
    }

    /**
     * Encodes a single tile into {@code scratch.tileBuf} and returns {@code (encodedLen << 8) | encType}.
     */
    private int encodeSingleTileV2Locked(CodecScratch scratch, int tx, int ty, int px, int py, int tw, int th,
        int tileIdx, long tileHash, boolean allowLossyRgb565, int[] hashToTile, long[] hashKeys) {
        byte[] out = scratch.tileBuf;
        out[0] = (byte) ((tx >>> 8) & 0xFF);
        out[1] = (byte) (tx & 0xFF);
        out[2] = (byte) ((ty >>> 8) & 0xFF);
        out[3] = (byte) (ty & 0xFF);
        out[4] = (byte) (tw & 0xFF);
        out[5] = (byte) (th & 0xFF);

        // 1. Check SOLID_RGB24 (3 bytes payload!)
        int firstPixel = pixels[py * width + px] & 0x00FF_FFFF;
        boolean isSolid = true;
        for (int r = 0; r < th && isSolid; r++) {
            int rowBase = (py + r) * width + px;
            for (int c = 0; c < tw; c++) {
                if ((pixels[rowBase + c] & 0x00FF_FFFF) != firstPixel) {
                    isSolid = false;
                    break;
                }
            }
        }
        if (isSolid) {
            out[6] = (byte) TILE_ENC_SOLID_RGB24;
            out[7] = (byte) ((firstPixel >>> 16) & 0xFF);
            out[8] = (byte) ((firstPixel >>> 8) & 0xFF);
            out[9] = (byte) (firstPixel & 0xFF);
            return ((TILE_HEADER_BYTES_V2 + 3) << 8) | TILE_ENC_SOLID_RGB24;
        }

        // 2. Check COPY_TILE(srcTx, srcTy) (2 bytes payload!) via O(1) hash probe + exact pixel verify
        int slot = hashSlot(tileHash);
        int candIdx = hashToTile[slot];
        if (candIdx >= 0 && candIdx != tileIdx && hashKeys[slot] == tileHash) {
            int srcTy = candIdx / tilesX;
            int srcTx = candIdx - srcTy * tilesX;
            if (srcTx <= 255 && srcTy <= 255) {
                int srcPx = srcTx * TILE_SIZE;
                int srcPy = srcTy * TILE_SIZE;
                int srcTw = Math.min(TILE_SIZE, width - srcPx);
                int srcTh = Math.min(TILE_SIZE, height - srcPy);
                if (srcTw == tw && srcTh == th && tilesPixelsEqualLocked(px, py, srcPx, srcPy, tw, th)) {
                    out[6] = (byte) TILE_ENC_COPY_TILE;
                    out[7] = (byte) (srcTx & 0xFF);
                    out[8] = (byte) (srcTy & 0xFF);
                    return ((TILE_HEADER_BYTES_V2 + 2) << 8) | TILE_ENC_COPY_TILE;
                }
            }
        }

        // 3. Check RLE_RGB24 (great for text, UI, vector/2D art — always lossless & often < 200 bytes!)
        int rawRgbBytes = tw * th * 3;
        int maxRleRuns = (rawRgbBytes - 2) / 4;
        byte[] rle = scratch.rleBuf;
        int runCount = 0;
        int rlePos = 2;
        int curRgb = firstPixel;
        int runLen = 0;
        boolean rleFits = true;
        for (int r = 0; r < th && rleFits; r++) {
            int rowBase = (py + r) * width + px;
            for (int c = 0; c < tw; c++) {
                int rgb = pixels[rowBase + c] & 0x00FF_FFFF;
                if (rgb == curRgb && runLen < 256) {
                    runLen++;
                } else {
                    if (runCount >= maxRleRuns) {
                        rleFits = false;
                        break;
                    }
                    rle[rlePos++] = (byte) ((runLen - 1) & 0xFF);
                    rle[rlePos++] = (byte) ((curRgb >>> 16) & 0xFF);
                    rle[rlePos++] = (byte) ((curRgb >>> 8) & 0xFF);
                    rle[rlePos++] = (byte) (curRgb & 0xFF);
                    runCount++;
                    curRgb = rgb;
                    runLen = 1;
                }
            }
        }
        if (rleFits && runLen > 0) {
            if (runCount < maxRleRuns) {
                rle[rlePos++] = (byte) ((runLen - 1) & 0xFF);
                rle[rlePos++] = (byte) ((curRgb >>> 16) & 0xFF);
                rle[rlePos++] = (byte) ((curRgb >>> 8) & 0xFF);
                rle[rlePos++] = (byte) (curRgb & 0xFF);
                runCount++;
            } else {
                rleFits = false;
            }
        }
        // In Turbo fast-motion mode, prefer RLE if it is even smaller than RGB565 (e.g. text/UI);
        // otherwise use RGB565_FAST for high-entropy photographic/video motion tiles!
        int rgb565Bytes = tw * th * 2;
        if (rleFits && (!allowLossyRgb565 || rlePos <= rgb565Bytes)) {
            rle[0] = (byte) ((runCount >>> 8) & 0xFF);
            rle[1] = (byte) (runCount & 0xFF);
            out[6] = (byte) TILE_ENC_RLE_RGB24;
            System.arraycopy(rle, 0, out, TILE_HEADER_BYTES_V2, rlePos);
            return ((TILE_HEADER_BYTES_V2 + rlePos) << 8) | TILE_ENC_RLE_RGB24;
        }

        // 4. Turbo high-motion RGB565_FAST (2 bytes/pixel, auto-refined to lossless on idle!)
        if (allowLossyRgb565) {
            out[6] = (byte) TILE_ENC_RGB565_FAST;
            int pos = TILE_HEADER_BYTES_V2;
            for (int r = 0; r < th; r++) {
                int rowBase = (py + r) * width + px;
                for (int c = 0; c < tw; c++) {
                    int p = pixels[rowBase + c];
                    int r5 = (p >>> 19) & 0x1F;
                    int g6 = (p >>> 10) & 0x3F;
                    int b5 = (p >>> 3) & 0x1F;
                    int v = (r5 << 11) | (g6 << 5) | b5;
                    out[pos++] = (byte) (v & 0xFF);
                    out[pos++] = (byte) ((v >>> 8) & 0xFF);
                }
            }
            return (pos << 8) | TILE_ENC_RGB565_FAST;
        }

        // 5. Fallback RAW_RGB24 (lossless 3 bytes/pixel)
        out[6] = (byte) TILE_ENC_RAW_RGB24;
        int pos = TILE_HEADER_BYTES_V2;
        for (int r = 0; r < th; r++) {
            int rowBase = (py + r) * width + px;
            for (int c = 0; c < tw; c++) {
                int p = pixels[rowBase + c];
                out[pos++] = (byte) ((p >>> 16) & 0xFF);
                out[pos++] = (byte) ((p >>> 8) & 0xFF);
                out[pos++] = (byte) (p & 0xFF);
            }
        }
        return (pos << 8) | TILE_ENC_RAW_RGB24;
    }

    private boolean isRefinementPendingLocked(int tileIdx) {
        return (refinedPendingTiles[tileIdx >>> 6] & (1L << (tileIdx & 63))) != 0L;
    }

    private long computeTileHashLocked(int tileX, int tileY) {
        int px = tileX * TILE_SIZE;
        int py = tileY * TILE_SIZE;
        int tw = Math.min(TILE_SIZE, width - px);
        int th = Math.min(TILE_SIZE, height - py);
        long h = 0xCBF2_9CE4_8422_2325L ^ ((long) tw << 32) ^ (long) th;
        for (int r = 0; r < th; r++) {
            int rowBase = (py + r) * width + px;
            for (int c = 0; c < tw; c++) {
                h ^= (pixels[rowBase + c] & 0x00FF_FFFFL);
                h *= 0x100_0000_01B3L;
            }
        }
        return h;
    }

    private boolean tilesPixelsEqualLocked(int pxA, int pyA, int pxB, int pyB, int tw, int th) {
        for (int r = 0; r < th; r++) {
            int rowA = (pyA + r) * width + pxA;
            int rowB = (pyB + r) * width + pxB;
            for (int c = 0; c < tw; c++) {
                if ((pixels[rowA + c] & 0x00FF_FFFF) != (pixels[rowB + c] & 0x00FF_FFFF)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static int hashSlot(long h) {
        return (int) ((h ^ (h >>> 32) ^ (h >>> 16)) & COPY_HASH_TABLE_MASK);
    }

    private static int deflateAvailable(Deflater def, byte[] out, int pos) {
        while (!def.needsInput()) {
            int avail = out.length - pos;
            if (avail <= 0) {
                break;
            }
            int n = def.deflate(out, pos, avail, Deflater.NO_FLUSH);
            if (n <= 0) {
                break;
            }
            pos += n;
        }
        return pos;
    }

    private static int deflateSyncFlush(Deflater def, byte[] out, int pos) {
        while (true) {
            int avail = out.length - pos;
            if (avail <= 0) {
                break;
            }
            int n = def.deflate(out, pos, avail, Deflater.SYNC_FLUSH);
            if (n <= 0) {
                break;
            }
            pos += n;
            if (n < avail) {
                break;
            }
        }
        return pos;
    }

    /**
     * Decodes a Deflate-compressed tile delta packet (supporting BOTH wire v2
     * {@link #DELTA_VERSION_V2} and legacy v1 {@link #DELTA_VERSION_RGB24}) and applies it into
     * this buffer, resizing first if {@code frameWidth x frameHeight} changed. Marks all updated
     * tiles dirty so the client OpenGL texture uploads only modified tiles.
     *
     * @param outUpdatedTiles optional list receiving updated tile indices (may be {@code null})
     * @return number of tiles successfully applied, or {@code -1} if the packet is malformed.
     */
    public int decodeAndApplyPacket(int frameWidth, int frameHeight, byte[] compressedPayload,
        List<Integer> outUpdatedTiles) {
        if (!isValidResolution(frameWidth, frameHeight)) {
            return -1;
        }
        if (compressedPayload == null || compressedPayload.length == 0
            || compressedPayload.length > MAX_PACKET_PAYLOAD_BYTES) {
            return -1;
        }

        CodecScratch scratch = CODEC_POOL.get();
        int rawLen = inflateBoundedPooled(scratch, compressedPayload, MAX_DECODED_BYTES);
        if (rawLen < DELTA_HEADER_BYTES) {
            return -1;
        }
        byte[] raw = scratch.inflateOut;
        if (raw[0] != DELTA_MAGIC) {
            return -1;
        }
        byte version = raw[1];
        if (version != DELTA_VERSION_RGB24 && version != DELTA_VERSION_V2) {
            return -1;
        }
        int tileCount = ((raw[2] & 0xFF) << 8) | (raw[3] & 0xFF);
        if (tileCount == 0) {
            return 0;
        }

        synchronized (lock) {
            if (this.width != frameWidth || this.height != frameHeight) {
                allocateInternal(frameWidth, frameHeight);
            }
            if (version == DELTA_VERSION_RGB24) {
                return decodeV1Locked(raw, rawLen, tileCount, outUpdatedTiles);
            }
            return decodeV2Locked(raw, rawLen, tileCount, outUpdatedTiles);
        }
    }

    private int decodeV1Locked(byte[] raw, int rawLen, int tileCount, List<Integer> outUpdatedTiles) {
        int pos = DELTA_HEADER_BYTES;
        int applied = 0;
        for (int i = 0; i < tileCount; i++) {
            if (pos + TILE_HEADER_BYTES_V1 > rawLen) {
                return -1;
            }
            int tx = ((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF);
            int ty = ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
            int tw = raw[pos + 4] & 0xFF;
            int th = raw[pos + 5] & 0xFF;
            pos += TILE_HEADER_BYTES_V1;

            if (tx < 0 || tx >= tilesX || ty < 0 || ty >= tilesY) {
                return -1;
            }
            if (tw <= 0 || tw > TILE_SIZE || th <= 0 || th > TILE_SIZE) {
                return -1;
            }
            int px = tx * TILE_SIZE;
            int py = ty * TILE_SIZE;
            if (px + tw > width || py + th > height) {
                return -1;
            }
            int rgbBytes = tw * th * 3;
            if (pos + rgbBytes > rawLen) {
                return -1;
            }

            for (int r = 0; r < th; r++) {
                int dstRow = (py + r) * width + px;
                for (int c = 0; c < tw; c++) {
                    int red = raw[pos++] & 0xFF;
                    int green = raw[pos++] & 0xFF;
                    int blue = raw[pos++] & 0xFF;
                    pixels[dstRow + c] = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                }
            }
            markTileDirtyLocked(tx, ty);
            if (outUpdatedTiles != null) {
                outUpdatedTiles.add(Integer.valueOf(ty * tilesX + tx));
            }
            applied++;
        }
        return applied;
    }

    private int decodeV2Locked(byte[] raw, int rawLen, int declaredCount, List<Integer> outUpdatedTiles) {
        boolean streaming = (declaredCount == STREAMING_TILE_COUNT_SENTINEL);
        int pos = DELTA_HEADER_BYTES;
        int applied = 0;
        while (streaming ? (pos < rawLen) : (applied < declaredCount)) {
            if (pos + TILE_HEADER_BYTES_V2 > rawLen) {
                return -1;
            }
            int tx = ((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF);
            int ty = ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
            int tw = raw[pos + 4] & 0xFF;
            int th = raw[pos + 5] & 0xFF;
            int enc = raw[pos + 6] & 0xFF;
            pos += TILE_HEADER_BYTES_V2;

            if (tx < 0 || tx >= tilesX || ty < 0 || ty >= tilesY) {
                return -1;
            }
            if (tw <= 0 || tw > TILE_SIZE || th <= 0 || th > TILE_SIZE) {
                return -1;
            }
            int px = tx * TILE_SIZE;
            int py = ty * TILE_SIZE;
            if (px + tw > width || py + th > height) {
                return -1;
            }

            switch (enc) {
                case TILE_ENC_SOLID_RGB24: {
                    if (pos + 3 > rawLen) {
                        return -1;
                    }
                    int red = raw[pos++] & 0xFF;
                    int green = raw[pos++] & 0xFF;
                    int blue = raw[pos++] & 0xFF;
                    int argb = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                    for (int r = 0; r < th; r++) {
                        int dstRow = (py + r) * width + px;
                        Arrays.fill(pixels, dstRow, dstRow + tw, argb);
                    }
                    break;
                }
                case TILE_ENC_RLE_RGB24: {
                    if (pos + 2 > rawLen) {
                        return -1;
                    }
                    int runCount = ((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF);
                    pos += 2;
                    if (pos + runCount * 4 > rawLen) {
                        return -1;
                    }
                    int totalPx = tw * th;
                    int written = 0;
                    for (int ri = 0; ri < runCount; ri++) {
                        int runLen = (raw[pos++] & 0xFF) + 1;
                        int red = raw[pos++] & 0xFF;
                        int green = raw[pos++] & 0xFF;
                        int blue = raw[pos++] & 0xFF;
                        if (written + runLen > totalPx) {
                            return -1;
                        }
                        int argb = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                        for (int k = 0; k < runLen; k++) {
                            int r = written / tw;
                            int c = written - r * tw;
                            pixels[(py + r) * width + px + c] = argb;
                            written++;
                        }
                    }
                    if (written != totalPx) {
                        return -1;
                    }
                    break;
                }
                case TILE_ENC_RAW_RGB24: {
                    int rgbBytes = tw * th * 3;
                    if (pos + rgbBytes > rawLen) {
                        return -1;
                    }
                    for (int r = 0; r < th; r++) {
                        int dstRow = (py + r) * width + px;
                        for (int c = 0; c < tw; c++) {
                            int red = raw[pos++] & 0xFF;
                            int green = raw[pos++] & 0xFF;
                            int blue = raw[pos++] & 0xFF;
                            pixels[dstRow + c] = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                        }
                    }
                    break;
                }
                case TILE_ENC_COPY_TILE: {
                    if (pos + 2 > rawLen) {
                        return -1;
                    }
                    int srcTx = raw[pos++] & 0xFF;
                    int srcTy = raw[pos++] & 0xFF;
                    if (srcTx < 0 || srcTx >= tilesX || srcTy < 0 || srcTy >= tilesY) {
                        return -1;
                    }
                    int srcPx = srcTx * TILE_SIZE;
                    int srcPy = srcTy * TILE_SIZE;
                    if (srcPx + tw > width || srcPy + th > height) {
                        return -1;
                    }
                    for (int r = 0; r < th; r++) {
                        System.arraycopy(pixels, (srcPy + r) * width + srcPx, pixels, (py + r) * width + px, tw);
                    }
                    break;
                }
                case TILE_ENC_RGB565_FAST: {
                    int bytes565 = tw * th * 2;
                    if (pos + bytes565 > rawLen) {
                        return -1;
                    }
                    for (int r = 0; r < th; r++) {
                        int dstRow = (py + r) * width + px;
                        for (int c = 0; c < tw; c++) {
                            int v = (raw[pos++] & 0xFF) | ((raw[pos++] & 0xFF) << 8);
                            int r5 = (v >>> 11) & 0x1F;
                            int g6 = (v >>> 5) & 0x3F;
                            int b5 = v & 0x1F;
                            int red = (r5 << 3) | (r5 >>> 2);
                            int green = (g6 << 2) | (g6 >>> 4);
                            int blue = (b5 << 3) | (b5 >>> 2);
                            pixels[dstRow + c] = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                        }
                    }
                    break;
                }
                default:
                    return -1;
            }

            markTileDirtyLocked(tx, ty);
            if (outUpdatedTiles != null) {
                outUpdatedTiles.add(Integer.valueOf(ty * tilesX + tx));
            }
            applied++;
        }
        return applied;
    }

    /**
     * Atomically applies a pre-validated Stream V3 op stream under {@link #lock} (tear-free!) and
     * returns {@code [appliedOps, dirtyMinY, dirtyMaxY]}.
     */
    int[] applyValidatedStreamV3Ops(int frameWidth, int frameHeight, byte[] raw, int rawLen, int declaredOpCount) {
        synchronized (lock) {
            boolean resized = (this.width != frameWidth || this.height != frameHeight);
            if (resized) {
                allocateInternal(frameWidth, frameHeight);
            }
            int minY = resized ? 0 : Integer.MAX_VALUE;
            int maxY = resized ? (this.height - 1) : -1;
            int pos = ScreenT4StreamCodec.STREAM_HEADER_BYTES;
            boolean streaming = (declaredOpCount == ScreenT4StreamCodec.STREAMING_OP_COUNT_SENTINEL);
            int applied = 0;

            while (streaming ? (pos < rawLen) : (applied < declaredOpCount)) {
                int op = raw[pos++] & 0xFF;
                switch (op) {
                    case ScreenT4StreamCodec.OP_COPY_RECT: {
                        int sx = ((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF);
                        int sy = ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
                        int rw = ((raw[pos + 4] & 0xFF) << 8) | (raw[pos + 5] & 0xFF);
                        int rh = ((raw[pos + 6] & 0xFF) << 8) | (raw[pos + 7] & 0xFF);
                        int dx = ((raw[pos + 8] & 0xFF) << 8) | (raw[pos + 9] & 0xFF);
                        int dy = ((raw[pos + 10] & 0xFF) << 8) | (raw[pos + 11] & 0xFF);
                        pos += 12;

                        copyRectPixelsLocked(sx, sy, rw, rh, dx, dy);
                        drawnContent = true;
                        markRectDirtyLocked(dx, dy, dx + rw, dy + rh);
                        if (dy < minY) {
                            minY = dy;
                        }
                        int endY = dy + rh - 1;
                        if (endY > maxY) {
                            maxY = endY;
                        }
                        break;
                    }
                    case ScreenT4StreamCodec.OP_SOLID_TILE: {
                        int tx = raw[pos++] & 0xFF;
                        int ty = raw[pos++] & 0xFF;
                        int red = raw[pos++] & 0xFF;
                        int green = raw[pos++] & 0xFF;
                        int blue = raw[pos++] & 0xFF;
                        int px = tx * TILE_SIZE;
                        int py = ty * TILE_SIZE;
                        int tw = Math.min(TILE_SIZE, width - px);
                        int th = Math.min(TILE_SIZE, height - py);
                        int argb = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                        for (int r = 0; r < th; r++) {
                            int dstRow = (py + r) * width + px;
                            Arrays.fill(pixels, dstRow, dstRow + tw, argb);
                        }
                        drawnContent = true;
                        markTileDirtyLocked(tx, ty);
                        if (py < minY) {
                            minY = py;
                        }
                        int endY = py + th - 1;
                        if (endY > maxY) {
                            maxY = endY;
                        }
                        break;
                    }
                    case ScreenT4StreamCodec.OP_PALETTE_TILE: {
                        int tx = raw[pos++] & 0xFF;
                        int ty = raw[pos++] & 0xFF;
                        int count = (raw[pos++] & 0xFF) + 1;
                        int px = tx * TILE_SIZE;
                        int py = ty * TILE_SIZE;
                        int tw = Math.min(TILE_SIZE, width - px);
                        int th = Math.min(TILE_SIZE, height - py);
                        int palBase = pos;
                        pos += count * 3;
                        if (count <= 16) {
                            int totalPx = tw * th;
                            int pIdx = 0;
                            for (int r = 0; r < th; r++) {
                                int dstRow = (py + r) * width + px;
                                for (int c = 0; c < tw; c++) {
                                    int b = raw[pos + (pIdx >>> 1)] & 0xFF;
                                    int idx = ((pIdx & 1) == 0) ? (b >>> 4) : (b & 0x0F);
                                    int po = palBase + idx * 3;
                                    int red = raw[po] & 0xFF;
                                    int green = raw[po + 1] & 0xFF;
                                    int blue = raw[po + 2] & 0xFF;
                                    pixels[dstRow + c] = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                                    pIdx++;
                                }
                            }
                            pos += (totalPx + 1) >>> 1;
                        } else {
                            for (int r = 0; r < th; r++) {
                                int dstRow = (py + r) * width + px;
                                for (int c = 0; c < tw; c++) {
                                    int idx = raw[pos++] & 0xFF;
                                    int po = palBase + idx * 3;
                                    int red = raw[po] & 0xFF;
                                    int green = raw[po + 1] & 0xFF;
                                    int blue = raw[po + 2] & 0xFF;
                                    pixels[dstRow + c] = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                                }
                            }
                        }
                        drawnContent = true;
                        markTileDirtyLocked(tx, ty);
                        if (py < minY) {
                            minY = py;
                        }
                        int endY = py + th - 1;
                        if (endY > maxY) {
                            maxY = endY;
                        }
                        break;
                    }
                    case ScreenT4StreamCodec.OP_DELTA_XOR_DEFLATE: {
                        int tx = raw[pos++] & 0xFF;
                        int ty = raw[pos++] & 0xFF;
                        int px = tx * TILE_SIZE;
                        int py = ty * TILE_SIZE;
                        int tw = Math.min(TILE_SIZE, width - px);
                        int th = Math.min(TILE_SIZE, height - py);
                        for (int r = 0; r < th; r++) {
                            int dstRow = (py + r) * width + px;
                            for (int c = 0; c < tw; c++) {
                                int xr = raw[pos++] & 0xFF;
                                int xg = raw[pos++] & 0xFF;
                                int xb = raw[pos++] & 0xFF;
                                int prev = pixels[dstRow + c];
                                int xorRgb = (xr << 16) | (xg << 8) | xb;
                                pixels[dstRow + c] = 0xFF00_0000 | ((prev ^ xorRgb) & 0x00FF_FFFF);
                            }
                        }
                        drawnContent = true;
                        markTileDirtyLocked(tx, ty);
                        if (py < minY) {
                            minY = py;
                        }
                        int endY = py + th - 1;
                        if (endY > maxY) {
                            maxY = endY;
                        }
                        break;
                    }
                    case ScreenT4StreamCodec.OP_RAW_DEFLATE: {
                        int tx = raw[pos++] & 0xFF;
                        int ty = raw[pos++] & 0xFF;
                        int px = tx * TILE_SIZE;
                        int py = ty * TILE_SIZE;
                        int tw = Math.min(TILE_SIZE, width - px);
                        int th = Math.min(TILE_SIZE, height - py);
                        for (int r = 0; r < th; r++) {
                            int dstRow = (py + r) * width + px;
                            for (int c = 0; c < tw; c++) {
                                int red = raw[pos++] & 0xFF;
                                int green = raw[pos++] & 0xFF;
                                int blue = raw[pos++] & 0xFF;
                                pixels[dstRow + c] = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                            }
                        }
                        drawnContent = true;
                        markTileDirtyLocked(tx, ty);
                        if (py < minY) {
                            minY = py;
                        }
                        int endY = py + th - 1;
                        if (endY > maxY) {
                            maxY = endY;
                        }
                        break;
                    }
                    case ScreenT4StreamCodec.OP_RGB565_FAST: {
                        int tx = raw[pos++] & 0xFF;
                        int ty = raw[pos++] & 0xFF;
                        int px = tx * TILE_SIZE;
                        int py = ty * TILE_SIZE;
                        int tw = Math.min(TILE_SIZE, width - px);
                        int th = Math.min(TILE_SIZE, height - py);
                        for (int r = 0; r < th; r++) {
                            int dstRow = (py + r) * width + px;
                            for (int c = 0; c < tw; c++) {
                                int v = (raw[pos++] & 0xFF) | ((raw[pos++] & 0xFF) << 8);
                                int r5 = (v >>> 11) & 0x1F;
                                int g6 = (v >>> 5) & 0x3F;
                                int b5 = v & 0x1F;
                                int red = (r5 << 3) | (r5 >>> 2);
                                int green = (g6 << 2) | (g6 >>> 4);
                                int blue = (b5 << 3) | (b5 >>> 2);
                                pixels[dstRow + c] = 0xFF00_0000 | (red << 16) | (green << 8) | blue;
                            }
                        }
                        drawnContent = true;
                        markTileDirtyLocked(tx, ty);
                        if (py < minY) {
                            minY = py;
                        }
                        int endY = py + th - 1;
                        if (endY > maxY) {
                            maxY = endY;
                        }
                        break;
                    }
                    default:
                        return new int[] { -1, -1, -1 };
                }
                applied++;
            }
            return new int[] { applied, (minY <= maxY) ? minY : -1, (minY <= maxY) ? maxY : -1 };
        }
    }

    private void copyRectPixelsLocked(int sx, int sy, int rw, int rh, int dx, int dy) {
        if (sx == dx && sy == dy) {
            return;
        }
        if (dy > sy) {
            for (int row = rh - 1; row >= 0; row--) {
                System.arraycopy(pixels, (sy + row) * width + sx, pixels, (dy + row) * width + dx, rw);
            }
        } else if (dy < sy || dx <= sx) {
            for (int row = 0; row < rh; row++) {
                System.arraycopy(pixels, (sy + row) * width + sx, pixels, (dy + row) * width + dx, rw);
            }
        } else {
            for (int row = 0; row < rh; row++) {
                int sBase = (sy + row) * width + sx;
                int dBase = (dy + row) * width + dx;
                for (int c = rw - 1; c >= 0; c--) {
                    pixels[dBase + c] = pixels[sBase + c];
                }
            }
        }
    }

    private static int inflateBoundedPooled(CodecScratch scratch, byte[] compressed, int maxBytes) {
        Inflater inflater = scratch.inflater;
        inflater.reset();
        inflater.setInput(compressed);
        byte[] out = scratch.inflateOut;
        int cap = Math.min(maxBytes, out.length);
        int total = 0;
        try {
            while (!inflater.finished()) {
                int avail = cap - total;
                if (avail <= 0) {
                    // Check if inflater still has output exceeding maxBytes
                    byte[] probe = scratch.hdrBuf;
                    int extra = inflater.inflate(probe, 0, 1);
                    if (extra > 0) {
                        return -1;
                    }
                    break;
                }
                int n = inflater.inflate(out, total, avail);
                if (n > 0) {
                    total += n;
                } else {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                }
            }
            return total;
        } catch (DataFormatException e) {
            return -1;
        }
    }
}
