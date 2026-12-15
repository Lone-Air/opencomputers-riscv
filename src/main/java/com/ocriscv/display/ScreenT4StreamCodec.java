package com.ocriscv.display;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Common (dedicated-server-safe) Stream V3 multi-codec frame encoder, MTU-bounded chunk slicer,
 * anti-DoS two-pass validator/decoder, and stateful client-side frame reassembler for Tier 4
 * TrueColor screens.
 *
 * <p>
 * Wire format (uncompressed stream inside a single outer {@link Deflater#BEST_SPEED} zlib frame):
 * {@code [STREAM_MAGIC(0x53), STREAM_VERSION(0x03), flags(1), opCount(u16 BE)]} followed by
 * {@code opCount} variable-length ops:
 * <ul>
 * <li>{@link #OP_COPY_RECT} ({@code 0x01}): 13 B vertical scroll / pan rect copy.</li>
 * <li>{@link #OP_SOLID_TILE} ({@code 0x02}): 6 B uniform RGB24 32x32 tile.</li>
 * <li>{@link #OP_PALETTE_TILE} ({@code 0x03}): 4-bit ({@code K <= 16}) or 8-bit ({@code K <= 256})
 * indexed color tile for crisp text and desktop UI.</li>
 * <li>{@link #OP_DELTA_XOR_DEFLATE} ({@code 0x04}): temporal XOR residual against the client's
 * exact reference buffer when &gt;= 40% of pixels are unchanged.</li>
 * <li>{@link #OP_RAW_DEFLATE} ({@code 0x05}): lossless RGB24 fallback.</li>
 * <li>{@link #OP_RGB565_FAST} ({@code 0x06}): Turbo high-motion lossy RGB565 tile (refined
 * losslessly when idle).</li>
 * </ul>
 */
public final class ScreenT4StreamCodec {

    public static final byte STREAM_MAGIC = 0x53; // 'S'
    public static final byte STREAM_VERSION = 0x03;

    public static final int STREAM_HEADER_BYTES = 5;
    public static final int STREAMING_OP_COUNT_SENTINEL = 0xFFFF;

    /** Frame-level wire flags. */
    public static final byte FRAME_FLAG_KEYFRAME = 0x01;
    public static final byte FRAME_FLAG_LOSSY = 0x02;

    /** Stream V3 opcodes. */
    public static final int OP_COPY_RECT = 0x01;
    public static final int OP_SOLID_TILE = 0x02;
    public static final int OP_PALETTE_TILE = 0x03;
    public static final int OP_DELTA_XOR_DEFLATE = 0x04;
    public static final int OP_RAW_DEFLATE = 0x05;
    public static final int OP_RGB565_FAST = 0x06;

    /** Strict per-packet compressed chunk payload cap (24 KiB, well under Forge 1.7.10 32 KiB limit). */
    public static final int MAX_CHUNK_PAYLOAD_BYTES = 24 * 1024;
    /** Anti-DoS cap on chunks per frame (1920x1200 worst-case raw RGB24 is ~288 chunks). */
    public static final int MAX_CHUNKS_PER_FRAME = 512;
    /** Anti-DoS cap on inflated Stream V3 frame bytes (8 MiB, safely above 1920x1200 raw RGB24 + headers). */
    public static final int MAX_INFLATED_FRAME_BYTES = 8 * 1024 * 1024;
    /** Anti-DoS cap on reassembled compressed frame bytes. */
    public static final int MAX_COMPRESSED_FRAME_BYTES = MAX_CHUNKS_PER_FRAME * MAX_CHUNK_PAYLOAD_BYTES;

    /** Common vertical scroll shifts probed first on P-frames (dy = dstY - srcY). */
    private static final int[] COMMON_SCROLL_SHIFTS = new int[] { -32, -16, -8, 8, 16, 32 };
    /** Percentage of unchanged pixels required to consider OP_DELTA_XOR_DEFLATE. */
    private static final int XOR_MIN_UNCHANGED_PCT = 40;

    private static final int PAL_HASH_SIZE = 512;
    private static final int PAL_HASH_MASK = PAL_HASH_SIZE - 1;

    private static final class StreamScratch {

        final Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        final Inflater inflater = new Inflater();
        byte[] rawOut = new byte[256 * 1024];
        byte[] compOut = new byte[128 * 1024];
        byte[] inflateOut = new byte[512 * 1024];
        final byte[] probeByte = new byte[1];

        // Stamp-cleared O(1) open-addressing palette table (<= 256 unique colors)
        final int[] palHashKey = new int[PAL_HASH_SIZE];
        final int[] palHashStamp = new int[PAL_HASH_SIZE];
        final int[] palHashVal = new int[PAL_HASH_SIZE];
        int palStamp = 1;
        final int[] paletteRgb = new int[256];
        final int[] pixelPalIdx = new int[ScreenT4Buffer.TILE_SIZE * ScreenT4Buffer.TILE_SIZE];

        // Row hashes for OP_COPY_RECT scroll detection
        final long[] curRowHashes = new long[ScreenT4Buffer.MAX_HEIGHT];
        final long[] refRowHashes = new long[ScreenT4Buffer.MAX_HEIGHT];
        final boolean[] curRowUniform = new boolean[ScreenT4Buffer.MAX_HEIGHT];
        final int[] candidateShifts = new int[32];

        byte[] ensureRawCapacity(int needed) {
            if (rawOut.length >= needed) {
                return rawOut;
            }
            int next = Math.max(needed, rawOut.length << 1);
            rawOut = Arrays.copyOf(rawOut, next);
            return rawOut;
        }

        byte[] ensureCompCapacity(int needed) {
            if (compOut.length >= needed) {
                return compOut;
            }
            int next = Math.max(needed, compOut.length << 1);
            compOut = Arrays.copyOf(compOut, next);
            return compOut;
        }

        byte[] ensureInflateCapacity(int needed) {
            if (inflateOut.length >= needed) {
                return inflateOut;
            }
            int next = Math.min(MAX_INFLATED_FRAME_BYTES, Math.max(needed, inflateOut.length << 1));
            inflateOut = Arrays.copyOf(inflateOut, next);
            return inflateOut;
        }
    }

    private static final ThreadLocal<StreamScratch> SCRATCH_POOL = new ThreadLocal<StreamScratch>() {

        @Override
        protected StreamScratch initialValue() {
            return new StreamScratch();
        }
    };

    private ScreenT4StreamCodec() {}

    /**
     * Immutable result of encoding a single Stream V3 or Stream V4 (H.264) frame.
     */
    public static final class EncodedFrame {

        public final int width;
        public final int height;
        public final boolean keyframe;
        public final boolean lossy;
        public final boolean h264;
        public final int opCount;
        public final int rawPayloadBytes;
        public final byte[] compressedPayload;
        public final int copyRectCount;
        public final int solidTileCount;
        public final int palette4TileCount;
        public final int palette8TileCount;
        public final int xorTileCount;
        public final int rawTileCount;
        public final int rgb565TileCount;
        public final int hashSkippedCount;

        public EncodedFrame(int width, int height, boolean keyframe, boolean lossy, int opCount, int rawPayloadBytes,
            byte[] compressedPayload, int copyRectCount, int solidTileCount, int palette4TileCount,
            int palette8TileCount, int xorTileCount, int rawTileCount, int rgb565TileCount, int hashSkippedCount) {
            this(
                width,
                height,
                keyframe,
                lossy,
                false,
                opCount,
                rawPayloadBytes,
                compressedPayload,
                copyRectCount,
                solidTileCount,
                palette4TileCount,
                palette8TileCount,
                xorTileCount,
                rawTileCount,
                rgb565TileCount,
                hashSkippedCount);
        }

        public EncodedFrame(int width, int height, boolean keyframe, boolean lossy, boolean h264, int opCount,
            int rawPayloadBytes, byte[] compressedPayload, int copyRectCount, int solidTileCount, int palette4TileCount,
            int palette8TileCount, int xorTileCount, int rawTileCount, int rgb565TileCount, int hashSkippedCount) {
            this.width = width;
            this.height = height;
            this.keyframe = keyframe;
            this.lossy = lossy;
            this.h264 = h264;
            this.opCount = opCount;
            this.rawPayloadBytes = rawPayloadBytes;
            this.compressedPayload = compressedPayload;
            this.copyRectCount = copyRectCount;
            this.solidTileCount = solidTileCount;
            this.palette4TileCount = palette4TileCount;
            this.palette8TileCount = palette8TileCount;
            this.xorTileCount = xorTileCount;
            this.rawTileCount = rawTileCount;
            this.rgb565TileCount = rgb565TileCount;
            this.hashSkippedCount = hashSkippedCount;
        }

        public static EncodedFrame h264Frame(int width, int height, boolean keyframe, byte[] annexBPayload) {
            return new EncodedFrame(
                width,
                height,
                keyframe,
                true,
                true,
                1,
                width * height * 3,
                annexBPayload,
                0,
                0,
                0,
                0,
                0,
                0,
                0,
                0);
        }
    }

    /**
     * Result of validating, inflating/decoding, and atomically applying a Stream V3 or H.264 frame.
     */
    public static final class DecodeResult {

        public static final DecodeResult INVALID = new DecodeResult(false, 0, -1, -1, false, false, false);

        public final boolean valid;
        public final int opCount;
        public final int dirtyMinY;
        public final int dirtyMaxY;
        public final boolean keyframe;
        public final boolean lossy;
        public final boolean h264;

        public DecodeResult(boolean valid, int opCount, int dirtyMinY, int dirtyMaxY, boolean keyframe, boolean lossy) {
            this(valid, opCount, dirtyMinY, dirtyMaxY, keyframe, lossy, false);
        }

        public DecodeResult(boolean valid, int opCount, int dirtyMinY, int dirtyMaxY, boolean keyframe, boolean lossy,
            boolean h264) {
            this.valid = valid;
            this.opCount = opCount;
            this.dirtyMinY = dirtyMinY;
            this.dirtyMaxY = dirtyMaxY;
            this.keyframe = keyframe;
            this.lossy = lossy;
            this.h264 = h264;
        }

        public boolean hasDirtyBand() {
            return valid && dirtyMinY >= 0 && dirtyMaxY >= dirtyMinY;
        }
    }

    /**
     * Encodes a Stream V3 frame from {@code curPixels} against the per-client reference state
     * ({@code refPixels}, {@code refTileHashes}, {@code refTileValid}), updating the reference
     * arrays in place to match the exact pixels the client will decode.
     *
     * @param curPixels        snapshot of current {@code 0xFFRRGGBB} framebuffer ({@code width * height})
     * @param width            frame width
     * @param height           frame height
     * @param dirtyBits        per-tile dirty bitset (ignored on keyframes; may be {@code null} for all tiles)
     * @param refPixels        client reference pixels ({@code width * height}); updated in place
     * @param refTileHashes    client per-tile 64-bit hashes; updated in place
     * @param refTileValid     client per-tile validity flags; updated in place
     * @param keyframe         if {@code true}, encodes a self-contained keyframe (no COPY_RECT or XOR)
     * @param allowLossyRgb565 whether Turbo high-motion RGB565_FAST is permitted on high-entropy tiles
     * @param lossyBudgetBytes raw stream byte threshold above which RGB565_FAST engages when enabled
     * @param outLossyTileBits optional bitset receiving tiles encoded with OP_RGB565_FAST (cleared for lossless tiles)
     * @return encoded frame, or {@code null} if P-frame had zero changed ops
     */
    public static EncodedFrame encodeFrame(int[] curPixels, int width, int height, long[] dirtyBits, int[] refPixels,
        long[] refTileHashes, boolean[] refTileValid, boolean keyframe, boolean allowLossyRgb565, int lossyBudgetBytes,
        long[] outLossyTileBits) {
        if (curPixels == null || !ScreenT4Buffer.isValidResolution(width, height)
            || curPixels.length < width * height) {
            return null;
        }
        int tilesX = (width + ScreenT4Buffer.TILE_SIZE - 1) / ScreenT4Buffer.TILE_SIZE;
        int tilesY = (height + ScreenT4Buffer.TILE_SIZE - 1) / ScreenT4Buffer.TILE_SIZE;
        int totalTiles = tilesX * tilesY;
        boolean hasValidRef = !keyframe && refPixels != null
            && refPixels.length >= width * height
            && refTileHashes != null
            && refTileHashes.length >= totalTiles
            && refTileValid != null
            && refTileValid.length >= totalTiles;

        StreamScratch scratch = SCRATCH_POOL.get();
        int rawPos = STREAM_HEADER_BYTES;
        int opCount = 0;
        int copyRectCnt = 0;
        int solidCnt = 0;
        int pal4Cnt = 0;
        int pal8Cnt = 0;
        int xorCnt = 0;
        int rawCnt = 0;
        int rgb565Cnt = 0;
        int hashSkippedCnt = 0;

        // Build mutable working copy of dirty bits so OP_COPY_RECT can expand/check affected tiles cleanly.
        int bitWords = Math.max(1, (totalTiles + 63) >>> 6);
        long[] workDirty = new long[bitWords];
        int dirtyCount = 0;
        if (keyframe || dirtyBits == null) {
            setAllBits(workDirty, totalTiles);
            dirtyCount = totalTiles;
        } else {
            int copyWords = Math.min(bitWords, dirtyBits.length);
            for (int i = 0; i < copyWords; i++) {
                workDirty[i] = dirtyBits[i];
                dirtyCount += Long.bitCount(dirtyBits[i]);
            }
            if (dirtyCount == 0) {
                return null;
            }
        }

        // 1. Scroll / pan detection on P-frames (OP_COPY_RECT)
        // Skip scroll detection on full-screen Turbo video frames where >75% of tiles changed.
        int scrollThreshold = Math.min(24, Math.max(4, totalTiles / 2));
        boolean skipScrollForVideo = allowLossyRgb565 && dirtyCount > (totalTiles * 3) / 4;
        if (hasValidRef && !skipScrollForVideo && dirtyCount >= scrollThreshold
            && allTilesRefValid(refTileValid, totalTiles)) {
            int[] scroll = detectVerticalScroll(scratch, curPixels, refPixels, width, height);
            if (scroll != null) {
                int srcY = scroll[0];
                int dstY = scroll[1];
                int bandH = scroll[2];
                byte[] out = scratch.ensureRawCapacity(rawPos + 13);
                out[rawPos++] = (byte) OP_COPY_RECT;
                rawPos = writeU16(out, rawPos, 0);
                rawPos = writeU16(out, rawPos, srcY);
                rawPos = writeU16(out, rawPos, width);
                rawPos = writeU16(out, rawPos, bandH);
                rawPos = writeU16(out, rawPos, 0);
                rawPos = writeU16(out, rawPos, dstY);
                opCount++;
                copyRectCnt++;

                // Mirror exact OP_COPY_RECT into refPixels and update refTileHashes for touched rows.
                copyRectInPlace(refPixels, width, 0, srcY, width, bandH, 0, dstY);
                int ty0 = dstY >>> 5;
                int ty1 = (dstY + bandH - 1) >>> 5;
                for (int ty = ty0; ty <= ty1; ty++) {
                    int rowBase = ty * tilesX;
                    for (int tx = 0; tx < tilesX; tx++) {
                        int tid = rowBase + tx;
                        refTileHashes[tid] = computeTileHash(refPixels, width, height, tx, ty);
                        refTileValid[tid] = true;
                        // Ensure any tile in copied band is checked against curPixels (identical ones are skipped via
                        // hash).
                        workDirty[tid >>> 6] |= (1L << (tid & 63));
                    }
                }
            }
        }

        // Recount dirty tiles for lossy budget heuristics.
        int remainingDirty = 0;
        for (int w = 0; w < workDirty.length; w++) {
            remainingDirty += Long.bitCount(workDirty[w]);
        }

        // 2. Per-tile encoding with 64-bit hash dedup & optimal op selection
        for (int w = 0; w < workDirty.length; w++) {
            long word = workDirty[w];
            while (word != 0L) {
                int bit = Long.numberOfTrailingZeros(word);
                word &= ~(1L << bit);
                int tid = (w << 6) + bit;
                if (tid >= totalTiles) {
                    break;
                }
                int ty = tid / tilesX;
                int tx = tid - ty * tilesX;
                int px = tx * ScreenT4Buffer.TILE_SIZE;
                int py = ty * ScreenT4Buffer.TILE_SIZE;
                int tw = Math.min(ScreenT4Buffer.TILE_SIZE, width - px);
                int th = Math.min(ScreenT4Buffer.TILE_SIZE, height - py);
                int totalPx = tw * th;

                long curHash = computeTileHash(curPixels, width, height, tx, ty);
                boolean tileHasRef = hasValidRef && refTileValid[tid];
                if (tileHasRef && curHash == refTileHashes[tid]) {
                    hashSkippedCnt++;
                    remainingDirty--;
                    continue;
                }

                // Precompute Turbo lossy engagement so high-entropy video tiles bail out of palette
                // hash probing at >16 unique colors (preserving crisp 4-bit lossless UI/text tiles).
                boolean engageLossy = allowLossyRgb565 && (rawPos >= lossyBudgetBytes || remainingDirty > 256);
                int palLimit = engageLossy ? 16 : 256;

                // Single-pass analysis: solid check + unchanged pixel count + unique color palette
                int firstRgb = curPixels[py * width + px] & 0x00FF_FFFF;
                boolean isSolid = true;
                int unchangedPx = 0;

                int stamp = ++scratch.palStamp;
                if (stamp == 0) {
                    Arrays.fill(scratch.palHashStamp, 0);
                    stamp = 1;
                    scratch.palStamp = 1;
                }
                int[] palHashKey = scratch.palHashKey;
                int[] palHashStamp = scratch.palHashStamp;
                int[] palHashVal = scratch.palHashVal;
                int[] paletteRgb = scratch.paletteRgb;
                int[] pixelPalIdx = scratch.pixelPalIdx;
                int uniqueColors = 0;
                boolean palOk = true;

                int pixOut = 0;
                for (int r = 0; r < th; r++) {
                    int rowBase = (py + r) * width + px;
                    for (int c = 0; c < tw; c++) {
                        int idx = rowBase + c;
                        int rgb = curPixels[idx] & 0x00FF_FFFF;
                        if (rgb != firstRgb) {
                            isSolid = false;
                        }
                        if (tileHasRef && (refPixels[idx] & 0x00FF_FFFF) == rgb) {
                            unchangedPx++;
                        }
                        if (palOk) {
                            int slot = ((rgb * 0x9E37_79B1) >>> 23) & PAL_HASH_MASK;
                            while (true) {
                                if (palHashStamp[slot] != stamp) {
                                    if (uniqueColors >= palLimit) {
                                        palOk = false;
                                        break;
                                    }
                                    palHashStamp[slot] = stamp;
                                    palHashKey[slot] = rgb;
                                    palHashVal[slot] = uniqueColors;
                                    paletteRgb[uniqueColors] = rgb;
                                    pixelPalIdx[pixOut] = uniqueColors;
                                    uniqueColors++;
                                    break;
                                }
                                if (palHashKey[slot] == rgb) {
                                    pixelPalIdx[pixOut] = palHashVal[slot];
                                    break;
                                }
                                slot = (slot + 1) & PAL_HASH_MASK;
                            }
                        }
                        pixOut++;
                    }
                }

                // Choose optimal op for this tile
                if (isSolid) {
                    byte[] out = scratch.ensureRawCapacity(rawPos + 6);
                    out[rawPos++] = (byte) OP_SOLID_TILE;
                    out[rawPos++] = (byte) (tx & 0xFF);
                    out[rawPos++] = (byte) (ty & 0xFF);
                    out[rawPos++] = (byte) ((firstRgb >>> 16) & 0xFF);
                    out[rawPos++] = (byte) ((firstRgb >>> 8) & 0xFF);
                    out[rawPos++] = (byte) (firstRgb & 0xFF);
                    solidCnt++;
                    opCount++;
                    updateRefTileLossless(
                        curPixels,
                        refPixels,
                        refTileHashes,
                        refTileValid,
                        outLossyTileBits,
                        width,
                        px,
                        py,
                        tw,
                        th,
                        tid,
                        curHash);
                    remainingDirty--;
                    continue;
                }

                boolean canXor = tileHasRef && (unchangedPx * 100 >= totalPx * XOR_MIN_UNCHANGED_PCT);
                int palIdxBytes = (uniqueColors <= 16) ? ((totalPx + 1) >>> 1) : totalPx;
                int palTotalBytes = palOk ? (4 + uniqueColors * 3 + palIdxBytes) : Integer.MAX_VALUE;
                int xorChangedBytes = (totalPx - unchangedPx) * 3;

                if (canXor && (!palOk || xorChangedBytes < palTotalBytes)) {
                    byte[] out = scratch.ensureRawCapacity(rawPos + 3 + totalPx * 3);
                    out[rawPos++] = (byte) OP_DELTA_XOR_DEFLATE;
                    out[rawPos++] = (byte) (tx & 0xFF);
                    out[rawPos++] = (byte) (ty & 0xFF);
                    for (int r = 0; r < th; r++) {
                        int rowBase = (py + r) * width + px;
                        for (int c = 0; c < tw; c++) {
                            int idx = rowBase + c;
                            int xorRgb = (curPixels[idx] ^ refPixels[idx]) & 0x00FF_FFFF;
                            out[rawPos++] = (byte) ((xorRgb >>> 16) & 0xFF);
                            out[rawPos++] = (byte) ((xorRgb >>> 8) & 0xFF);
                            out[rawPos++] = (byte) (xorRgb & 0xFF);
                        }
                    }
                    xorCnt++;
                    opCount++;
                    updateRefTileLossless(
                        curPixels,
                        refPixels,
                        refTileHashes,
                        refTileValid,
                        outLossyTileBits,
                        width,
                        px,
                        py,
                        tw,
                        th,
                        tid,
                        curHash);
                } else if (palOk && (uniqueColors <= 16 || !engageLossy || palTotalBytes <= totalPx * 2)) {
                    byte[] out = scratch.ensureRawCapacity(rawPos + palTotalBytes);
                    out[rawPos++] = (byte) OP_PALETTE_TILE;
                    out[rawPos++] = (byte) (tx & 0xFF);
                    out[rawPos++] = (byte) (ty & 0xFF);
                    out[rawPos++] = (byte) ((uniqueColors - 1) & 0xFF);
                    for (int k = 0; k < uniqueColors; k++) {
                        int rgb = paletteRgb[k];
                        out[rawPos++] = (byte) ((rgb >>> 16) & 0xFF);
                        out[rawPos++] = (byte) ((rgb >>> 8) & 0xFF);
                        out[rawPos++] = (byte) (rgb & 0xFF);
                    }
                    if (uniqueColors <= 16) {
                        for (int p = 0; p < totalPx; p += 2) {
                            int hi = pixelPalIdx[p] & 0x0F;
                            int lo = (p + 1 < totalPx) ? (pixelPalIdx[p + 1] & 0x0F) : 0;
                            out[rawPos++] = (byte) ((hi << 4) | lo);
                        }
                        pal4Cnt++;
                    } else {
                        for (int p = 0; p < totalPx; p++) {
                            out[rawPos++] = (byte) (pixelPalIdx[p] & 0xFF);
                        }
                        pal8Cnt++;
                    }
                    opCount++;
                    updateRefTileLossless(
                        curPixels,
                        refPixels,
                        refTileHashes,
                        refTileValid,
                        outLossyTileBits,
                        width,
                        px,
                        py,
                        tw,
                        th,
                        tid,
                        curHash);
                } else if (engageLossy) {
                    byte[] out = scratch.ensureRawCapacity(rawPos + 3 + totalPx * 2);
                    out[rawPos++] = (byte) OP_RGB565_FAST;
                    out[rawPos++] = (byte) (tx & 0xFF);
                    out[rawPos++] = (byte) (ty & 0xFF);
                    for (int r = 0; r < th; r++) {
                        int rowBase = (py + r) * width + px;
                        for (int c = 0; c < tw; c++) {
                            int p = curPixels[rowBase + c];
                            int r5 = (p >>> 19) & 0x1F;
                            int g6 = (p >>> 10) & 0x3F;
                            int b5 = (p >>> 3) & 0x1F;
                            int v = (r5 << 11) | (g6 << 5) | b5;
                            out[rawPos++] = (byte) (v & 0xFF);
                            out[rawPos++] = (byte) ((v >>> 8) & 0xFF);
                            if (refPixels != null && refPixels.length >= width * height) {
                                int decR = (r5 << 3) | (r5 >>> 2);
                                int decG = (g6 << 2) | (g6 >>> 4);
                                int decB = (b5 << 3) | (b5 >>> 2);
                                refPixels[rowBase + c] = 0xFF00_0000 | (decR << 16) | (decG << 8) | decB;
                            }
                        }
                    }
                    if (refPixels != null && refPixels.length >= width * height
                        && refTileHashes != null
                        && refTileValid != null) {
                        refTileHashes[tid] = computeTileHash(refPixels, width, height, tx, ty);
                        refTileValid[tid] = true;
                    }
                    if (outLossyTileBits != null && (tid >>> 6) < outLossyTileBits.length) {
                        outLossyTileBits[tid >>> 6] |= (1L << (tid & 63));
                    }
                    rgb565Cnt++;
                    opCount++;
                } else {
                    byte[] out = scratch.ensureRawCapacity(rawPos + 3 + totalPx * 3);
                    out[rawPos++] = (byte) OP_RAW_DEFLATE;
                    out[rawPos++] = (byte) (tx & 0xFF);
                    out[rawPos++] = (byte) (ty & 0xFF);
                    for (int r = 0; r < th; r++) {
                        int rowBase = (py + r) * width + px;
                        for (int c = 0; c < tw; c++) {
                            int p = curPixels[rowBase + c];
                            out[rawPos++] = (byte) ((p >>> 16) & 0xFF);
                            out[rawPos++] = (byte) ((p >>> 8) & 0xFF);
                            out[rawPos++] = (byte) (p & 0xFF);
                        }
                    }
                    rawCnt++;
                    opCount++;
                    updateRefTileLossless(
                        curPixels,
                        refPixels,
                        refTileHashes,
                        refTileValid,
                        outLossyTileBits,
                        width,
                        px,
                        py,
                        tw,
                        th,
                        tid,
                        curHash);
                }
                remainingDirty--;
            }
        }

        if (opCount == 0 && !keyframe) {
            return null;
        }

        boolean isLossy = (rgb565Cnt > 0);
        byte frameFlags = 0;
        if (keyframe) {
            frameFlags |= FRAME_FLAG_KEYFRAME;
        }
        if (isLossy) {
            frameFlags |= FRAME_FLAG_LOSSY;
        }

        byte[] raw = scratch.rawOut;
        raw[0] = STREAM_MAGIC;
        raw[1] = STREAM_VERSION;
        raw[2] = frameFlags;
        int headerCount = (opCount < STREAMING_OP_COUNT_SENTINEL) ? opCount : STREAMING_OP_COUNT_SENTINEL;
        raw[3] = (byte) ((headerCount >>> 8) & 0xFF);
        raw[4] = (byte) (headerCount & 0xFF);

        // Compress entire frame stream with thread-local pooled Deflater(BEST_SPEED)
        byte[] compressed = deflatePooled(scratch, raw, rawPos);
        if (compressed == null || compressed.length == 0) {
            return null;
        }

        return new EncodedFrame(
            width,
            height,
            keyframe,
            isLossy,
            opCount,
            rawPos,
            compressed,
            copyRectCnt,
            solidCnt,
            pal4Cnt,
            pal8Cnt,
            xorCnt,
            rawCnt,
            rgb565Cnt,
            hashSkippedCnt);
    }

    /**
     * Slices a compressed {@link EncodedFrame} into MTU-bounded (&lt;= 24 KiB)
     * {@link PacketScreenT4StreamChunk} packets.
     */
    public static List<PacketScreenT4StreamChunk> sliceToChunks(int x, int y, int z, int streamEpoch, int frameSeq,
        EncodedFrame frame) {
        List<PacketScreenT4StreamChunk> chunks = new ArrayList<PacketScreenT4StreamChunk>();
        if (frame == null || frame.compressedPayload == null || frame.compressedPayload.length == 0) {
            return chunks;
        }
        byte[] data = frame.compressedPayload;
        int totalLen = data.length;
        int chunkCount = (totalLen + MAX_CHUNK_PAYLOAD_BYTES - 1) / MAX_CHUNK_PAYLOAD_BYTES;
        if (chunkCount <= 0 || chunkCount > MAX_CHUNKS_PER_FRAME) {
            return chunks;
        }
        byte baseFlags = 0;
        if (frame.keyframe) {
            baseFlags |= PacketScreenT4StreamChunk.FLAG_KEYFRAME;
        }
        if (frame.lossy) {
            baseFlags |= PacketScreenT4StreamChunk.FLAG_LOSSY;
        }
        if (frame.h264) {
            baseFlags |= PacketScreenT4StreamChunk.FLAG_CODEC_H264;
        }
        for (int i = 0; i < chunkCount; i++) {
            int off = i * MAX_CHUNK_PAYLOAD_BYTES;
            int len = Math.min(MAX_CHUNK_PAYLOAD_BYTES, totalLen - off);
            byte[] slice = Arrays.copyOfRange(data, off, off + len);
            byte chunkFlags = baseFlags;
            if (i == chunkCount - 1) {
                chunkFlags |= PacketScreenT4StreamChunk.FLAG_END_OF_FRAME;
            }
            chunks.add(
                new PacketScreenT4StreamChunk(
                    x,
                    y,
                    z,
                    streamEpoch,
                    frameSeq,
                    frame.width,
                    frame.height,
                    i,
                    chunkCount,
                    chunkFlags,
                    slice));
        }
        return chunks;
    }

    /**
     * Inflates, validates (anti-DoS two-pass), and atomically applies a compressed Stream V3 frame
     * into {@code targetBuffer}, returning the exact modified scanline bounds
     * {@code (dirtyMinY, dirtyMaxY)}.
     */
    public static DecodeResult decodeAndApply(ScreenT4Buffer targetBuffer, int frameWidth, int frameHeight,
        byte[] compressedPayload) {
        if (targetBuffer == null || !ScreenT4Buffer.isValidResolution(frameWidth, frameHeight)) {
            return DecodeResult.INVALID;
        }
        if (compressedPayload == null || compressedPayload.length == 0
            || compressedPayload.length > MAX_COMPRESSED_FRAME_BYTES) {
            return DecodeResult.INVALID;
        }

        StreamScratch scratch = SCRATCH_POOL.get();
        int rawLen = inflateBoundedPooled(scratch, compressedPayload, MAX_INFLATED_FRAME_BYTES);
        if (rawLen < STREAM_HEADER_BYTES) {
            return DecodeResult.INVALID;
        }

        byte[] raw = scratch.inflateOut;
        if (raw[0] != STREAM_MAGIC || raw[1] != STREAM_VERSION) {
            return DecodeResult.INVALID;
        }
        byte frameFlags = raw[2];
        int declaredOpCount = ((raw[3] & 0xFF) << 8) | (raw[4] & 0xFF);

        // Pass 1: strict bounds validation outside targetBuffer lock (zero partial mutation on malformed frames!)
        if (!validateStreamOps(raw, rawLen, frameWidth, frameHeight, declaredOpCount)) {
            return DecodeResult.INVALID;
        }

        // Pass 2: atomic tear-free apply inside targetBuffer lock
        int[] stats = targetBuffer.applyValidatedStreamV3Ops(frameWidth, frameHeight, raw, rawLen, declaredOpCount);
        if (stats == null || stats.length < 3 || stats[0] < 0) {
            return DecodeResult.INVALID;
        }
        boolean isKeyframe = (frameFlags & FRAME_FLAG_KEYFRAME) != 0;
        boolean isLossy = (frameFlags & FRAME_FLAG_LOSSY) != 0;
        return new DecodeResult(true, stats[0], stats[1], stats[2], isKeyframe, isLossy);
    }

    private static boolean validateStreamOps(byte[] raw, int rawLen, int frameWidth, int frameHeight,
        int declaredOpCount) {
        int tilesX = (frameWidth + ScreenT4Buffer.TILE_SIZE - 1) / ScreenT4Buffer.TILE_SIZE;
        int tilesY = (frameHeight + ScreenT4Buffer.TILE_SIZE - 1) / ScreenT4Buffer.TILE_SIZE;
        boolean streaming = (declaredOpCount == STREAMING_OP_COUNT_SENTINEL);
        int pos = STREAM_HEADER_BYTES;
        int ops = 0;

        while (streaming ? (pos < rawLen) : (ops < declaredOpCount)) {
            if (pos >= rawLen) {
                return false;
            }
            int op = raw[pos++] & 0xFF;
            switch (op) {
                case OP_COPY_RECT: {
                    if (pos + 12 > rawLen) {
                        return false;
                    }
                    int sx = ((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF);
                    int sy = ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
                    int rw = ((raw[pos + 4] & 0xFF) << 8) | (raw[pos + 5] & 0xFF);
                    int rh = ((raw[pos + 6] & 0xFF) << 8) | (raw[pos + 7] & 0xFF);
                    int dx = ((raw[pos + 8] & 0xFF) << 8) | (raw[pos + 9] & 0xFF);
                    int dy = ((raw[pos + 10] & 0xFF) << 8) | (raw[pos + 11] & 0xFF);
                    pos += 12;
                    if (rw <= 0 || rh <= 0
                        || sx < 0
                        || sy < 0
                        || dx < 0
                        || dy < 0
                        || sx + rw > frameWidth
                        || sy + rh > frameHeight
                        || dx + rw > frameWidth
                        || dy + rh > frameHeight) {
                        return false;
                    }
                    break;
                }
                case OP_SOLID_TILE: {
                    if (pos + 5 > rawLen) {
                        return false;
                    }
                    int tx = raw[pos] & 0xFF;
                    int ty = raw[pos + 1] & 0xFF;
                    pos += 5;
                    if (tx >= tilesX || ty >= tilesY) {
                        return false;
                    }
                    break;
                }
                case OP_PALETTE_TILE: {
                    if (pos + 3 > rawLen) {
                        return false;
                    }
                    int tx = raw[pos++] & 0xFF;
                    int ty = raw[pos++] & 0xFF;
                    int count = (raw[pos++] & 0xFF) + 1;
                    if (tx >= tilesX || ty >= tilesY) {
                        return false;
                    }
                    int tw = Math.min(ScreenT4Buffer.TILE_SIZE, frameWidth - tx * ScreenT4Buffer.TILE_SIZE);
                    int th = Math.min(ScreenT4Buffer.TILE_SIZE, frameHeight - ty * ScreenT4Buffer.TILE_SIZE);
                    int totalPx = tw * th;
                    int palBytes = count * 3;
                    int idxBytes = (count <= 16) ? ((totalPx + 1) >>> 1) : totalPx;
                    if (pos + palBytes + idxBytes > rawLen) {
                        return false;
                    }
                    int idxStart = pos + palBytes;
                    if (count <= 16) {
                        for (int p = 0; p < totalPx; p++) {
                            int b = raw[idxStart + (p >>> 1)] & 0xFF;
                            int idx = ((p & 1) == 0) ? (b >>> 4) : (b & 0x0F);
                            if (idx >= count) {
                                return false;
                            }
                        }
                    } else if (count < 256) {
                        for (int p = 0; p < totalPx; p++) {
                            if ((raw[idxStart + p] & 0xFF) >= count) {
                                return false;
                            }
                        }
                    }
                    pos += palBytes + idxBytes;
                    break;
                }
                case OP_DELTA_XOR_DEFLATE:
                case OP_RAW_DEFLATE: {
                    if (pos + 2 > rawLen) {
                        return false;
                    }
                    int tx = raw[pos++] & 0xFF;
                    int ty = raw[pos++] & 0xFF;
                    if (tx >= tilesX || ty >= tilesY) {
                        return false;
                    }
                    int tw = Math.min(ScreenT4Buffer.TILE_SIZE, frameWidth - tx * ScreenT4Buffer.TILE_SIZE);
                    int th = Math.min(ScreenT4Buffer.TILE_SIZE, frameHeight - ty * ScreenT4Buffer.TILE_SIZE);
                    int rgbBytes = tw * th * 3;
                    if (pos + rgbBytes > rawLen) {
                        return false;
                    }
                    pos += rgbBytes;
                    break;
                }
                case OP_RGB565_FAST: {
                    if (pos + 2 > rawLen) {
                        return false;
                    }
                    int tx = raw[pos++] & 0xFF;
                    int ty = raw[pos++] & 0xFF;
                    if (tx >= tilesX || ty >= tilesY) {
                        return false;
                    }
                    int tw = Math.min(ScreenT4Buffer.TILE_SIZE, frameWidth - tx * ScreenT4Buffer.TILE_SIZE);
                    int th = Math.min(ScreenT4Buffer.TILE_SIZE, frameHeight - ty * ScreenT4Buffer.TILE_SIZE);
                    int rgb565Bytes = tw * th * 2;
                    if (pos + rgb565Bytes > rawLen) {
                        return false;
                    }
                    pos += rgb565Bytes;
                    break;
                }
                default:
                    return false;
            }
            ops++;
        }
        return !streaming ? (ops == declaredOpCount && pos == rawLen) : (pos == rawLen);
    }

    // -------------------------------------------------------------------------
    // Scroll / Pan Detection (OP_COPY_RECT) & Hashing Helpers
    // -------------------------------------------------------------------------

    private static int[] detectVerticalScroll(StreamScratch scratch, int[] curPixels, int[] refPixels, int width,
        int height) {
        // Fast 3-probe-row pre-filter: sample 4 columns across 3 rows before hashing all 2*H rows.
        // Rejects non-scrolling video frames in <15 us instead of millions of FNV ops while
        // preserving 100% detection for common and arbitrary dynamic scroll offsets.
        if (width >= 4 && height >= 16) {
            int c0 = 0;
            int c1 = width / 3;
            int c2 = (width * 2) / 3;
            int c3 = width - 1;
            int[] probeRows = new int[] { height / 4, height / 2, (height * 3) / 4 };
            int nonUniformProbes = 0;
            boolean anyCandidateMatch = false;
            for (int pi = 0; pi < probeRows.length && !anyCandidateMatch; pi++) {
                int sy = probeRows[pi];
                int curBase = sy * width;
                int p0 = curPixels[curBase + c0] & 0x00FF_FFFF;
                int p1 = curPixels[curBase + c1] & 0x00FF_FFFF;
                int p2 = curPixels[curBase + c2] & 0x00FF_FFFF;
                int p3 = curPixels[curBase + c3] & 0x00FF_FFFF;
                if (p0 == p1 && p1 == p2 && p2 == p3) {
                    continue;
                }
                nonUniformProbes++;
                for (int ry = 0; ry < height; ry++) {
                    if (ry == sy) {
                        continue;
                    }
                    int refBase = ry * width;
                    if ((refPixels[refBase + c0] & 0x00FF_FFFF) == p0
                        && (refPixels[refBase + c1] & 0x00FF_FFFF) == p1
                        && (refPixels[refBase + c2] & 0x00FF_FFFF) == p2
                        && (refPixels[refBase + c3] & 0x00FF_FFFF) == p3) {
                        anyCandidateMatch = true;
                        break;
                    }
                }
            }
            if (nonUniformProbes > 0 && !anyCandidateMatch) {
                return null;
            }
        }

        long[] curHashes = scratch.curRowHashes;
        long[] refHashes = scratch.refRowHashes;
        boolean[] curUniform = scratch.curRowUniform;

        for (int y = 0; y < height; y++) {
            int base = y * width;
            int first = curPixels[base] & 0x00FF_FFFF;
            boolean uniform = true;
            long hCur = 0xCBF2_9CE4_8422_2325L;
            long hRef = 0xCBF2_9CE4_8422_2325L;
            for (int x = 0; x < width; x++) {
                int cp = curPixels[base + x] & 0x00FF_FFFF;
                if (cp != first) {
                    uniform = false;
                }
                hCur ^= cp;
                hCur *= 0x100_0000_01B3L;
                hRef ^= (refPixels[base + x] & 0x00FF_FFFFL);
                hRef *= 0x100_0000_01B3L;
            }
            curHashes[y] = hCur;
            refHashes[y] = hRef;
            curUniform[y] = uniform;
        }

        // Collect candidate vertical shifts: common shifts + dynamic middle-row matches.
        int[] candidates = scratch.candidateShifts;
        int candCount = 0;
        for (int i = 0; i < COMMON_SCROLL_SHIFTS.length; i++) {
            int dy = COMMON_SCROLL_SHIFTS[i];
            if (Math.abs(dy) < height) {
                candidates[candCount++] = dy;
            }
        }
        int[] sampleRows = new int[] { height / 2, (height * 3) / 8, (height * 5) / 8, height / 4, (height * 3) / 4 };
        for (int si = 0; si < sampleRows.length && candCount < candidates.length; si++) {
            int sy = sampleRows[si];
            if (sy < 0 || sy >= height || curUniform[sy]) {
                continue;
            }
            long targetHash = curHashes[sy];
            for (int ry = 0; ry < height && candCount < candidates.length; ry++) {
                if (ry == sy) {
                    continue;
                }
                if (refHashes[ry] == targetHash) {
                    int dy = sy - ry;
                    if (!containsInt(candidates, candCount, dy)) {
                        candidates[candCount++] = dy;
                    }
                }
            }
        }

        int bestSrcY = 0;
        int bestDstY = 0;
        int bestBandH = 0;
        int minBandH = Math.max(16, Math.min(32, height / 4));

        for (int ci = 0; ci < candCount; ci++) {
            int dy = candidates[ci];
            int yStart = Math.max(0, dy);
            int yEnd = Math.min(height, height + dy);
            if (yEnd - yStart < minBandH) {
                continue;
            }
            int runStart = -1;
            int runChanged = 0;
            for (int y = yStart; y <= yEnd; y++) {
                boolean match = false;
                if (y < yEnd) {
                    int srcY = y - dy;
                    if (curHashes[y] == refHashes[srcY] && rowsEqual(curPixels, y, refPixels, srcY, width)) {
                        match = true;
                    }
                }
                if (match) {
                    if (runStart < 0) {
                        runStart = y;
                        runChanged = 0;
                    }
                    if (curHashes[y] != refHashes[y]) {
                        runChanged++;
                    }
                } else if (runStart >= 0) {
                    int runH = y - runStart;
                    if (runH >= minBandH && runChanged >= Math.max(4, runH / 8) && runH > bestBandH) {
                        bestBandH = runH;
                        bestDstY = runStart;
                        bestSrcY = runStart - dy;
                    }
                    runStart = -1;
                    runChanged = 0;
                }
            }
        }

        if (bestBandH < minBandH) {
            return null;
        }
        return new int[] { bestSrcY, bestDstY, bestBandH };
    }

    private static boolean rowsEqual(int[] a, int rowA, int[] b, int rowB, int width) {
        int offA = rowA * width;
        int offB = rowB * width;
        for (int x = 0; x < width; x++) {
            if ((a[offA + x] & 0x00FF_FFFF) != (b[offB + x] & 0x00FF_FFFF)) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsInt(int[] arr, int len, int val) {
        for (int i = 0; i < len; i++) {
            if (arr[i] == val) {
                return true;
            }
        }
        return false;
    }

    private static void copyRectInPlace(int[] pixels, int stride, int sx, int sy, int rw, int rh, int dx, int dy) {
        if (sx == dx && sy == dy) {
            return;
        }
        if (dy > sy) {
            for (int row = rh - 1; row >= 0; row--) {
                System.arraycopy(pixels, (sy + row) * stride + sx, pixels, (dy + row) * stride + dx, rw);
            }
        } else if (dy < sy || dx <= sx) {
            for (int row = 0; row < rh; row++) {
                System.arraycopy(pixels, (sy + row) * stride + sx, pixels, (dy + row) * stride + dx, rw);
            }
        } else {
            for (int row = 0; row < rh; row++) {
                int sBase = (sy + row) * stride + sx;
                int dBase = (dy + row) * stride + dx;
                for (int c = rw - 1; c >= 0; c--) {
                    pixels[dBase + c] = pixels[sBase + c];
                }
            }
        }
    }

    public static long computeTileHash(int[] pixels, int width, int height, int tileX, int tileY) {
        int px = tileX * ScreenT4Buffer.TILE_SIZE;
        int py = tileY * ScreenT4Buffer.TILE_SIZE;
        int tw = Math.min(ScreenT4Buffer.TILE_SIZE, width - px);
        int th = Math.min(ScreenT4Buffer.TILE_SIZE, height - py);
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

    private static void updateRefTileLossless(int[] curPixels, int[] refPixels, long[] refTileHashes,
        boolean[] refTileValid, long[] outLossyTileBits, int width, int px, int py, int tw, int th, int tid,
        long curHash) {
        if (refPixels != null && refPixels.length >= width * (py + th)) {
            for (int r = 0; r < th; r++) {
                int rowOff = (py + r) * width + px;
                System.arraycopy(curPixels, rowOff, refPixels, rowOff, tw);
            }
        }
        if (refTileHashes != null && tid < refTileHashes.length) {
            refTileHashes[tid] = curHash;
        }
        if (refTileValid != null && tid < refTileValid.length) {
            refTileValid[tid] = true;
        }
        if (outLossyTileBits != null && (tid >>> 6) < outLossyTileBits.length) {
            outLossyTileBits[tid >>> 6] &= ~(1L << (tid & 63));
        }
    }

    private static boolean allTilesRefValid(boolean[] refTileValid, int totalTiles) {
        for (int i = 0; i < totalTiles; i++) {
            if (!refTileValid[i]) {
                return false;
            }
        }
        return true;
    }

    private static void setAllBits(long[] bits, int totalBits) {
        int fullWords = totalBits >>> 6;
        for (int i = 0; i < fullWords; i++) {
            bits[i] = -1L;
        }
        int rem = totalBits & 63;
        if (rem > 0 && fullWords < bits.length) {
            bits[fullWords] = (1L << rem) - 1L;
        }
    }

    private static int writeU16(byte[] out, int pos, int v) {
        out[pos] = (byte) ((v >>> 8) & 0xFF);
        out[pos + 1] = (byte) (v & 0xFF);
        return pos + 2;
    }

    private static byte[] deflatePooled(StreamScratch scratch, byte[] raw, int rawLen) {
        Deflater def = scratch.deflater;
        def.reset();
        def.setInput(raw, 0, rawLen);
        def.finish();
        int compPos = 0;
        while (!def.finished()) {
            byte[] out = scratch.ensureCompCapacity(compPos + 32768);
            int n = def.deflate(out, compPos, out.length - compPos);
            if (n <= 0) {
                break;
            }
            compPos += n;
        }
        return Arrays.copyOf(scratch.compOut, compPos);
    }

    private static int inflateBoundedPooled(StreamScratch scratch, byte[] compressed, int maxBytes) {
        Inflater inf = scratch.inflater;
        inf.reset();
        inf.setInput(compressed);
        int total = 0;
        try {
            while (!inf.finished()) {
                if (total >= maxBytes) {
                    int extra = inf.inflate(scratch.probeByte, 0, 1);
                    if (extra > 0) {
                        return -1;
                    }
                    break;
                }
                byte[] out = scratch.ensureInflateCapacity(Math.min(maxBytes, total + 65536));
                int avail = Math.min(maxBytes, out.length) - total;
                if (avail <= 0) {
                    return -1;
                }
                int n = inf.inflate(out, total, avail);
                if (n > 0) {
                    total += n;
                } else if (inf.needsInput() || inf.needsDictionary()) {
                    return -1;
                }
            }
            return total;
        } catch (DataFormatException e) {
            return -1;
        }
    }

    // -------------------------------------------------------------------------
    // Client-Side Chunk Reassembler (common, headless-testable, zero GL imports)
    // -------------------------------------------------------------------------

    /**
     * Outcome returned by {@link FrameReassembler#onChunk} telling the caller whether to send a
     * normal ACK, request a keyframe, or simply wait for more chunks.
     */
    public static final class ReassemblyOutcome {

        public static final int ACTION_NONE = 0;
        public static final int ACTION_ACK_FRAME = 1;
        public static final int ACTION_WANT_KEYFRAME = 2;

        public static final ReassemblyOutcome NONE = new ReassemblyOutcome(ACTION_NONE, 0, 0, null);

        public final int action;
        public final int streamEpoch;
        public final int frameSeq;
        public final DecodeResult decodeResult;

        public ReassemblyOutcome(int action, int streamEpoch, int frameSeq, DecodeResult decodeResult) {
            this.action = action;
            this.streamEpoch = streamEpoch;
            this.frameSeq = frameSeq;
            this.decodeResult = decodeResult;
        }
    }

    /**
     * Stateful per-screen chunk reassembler handling out-of-order chunk arrival, stale epoch/seq
     * discarding, sequence-gap keyframe recovery, 500 ms incomplete-frame timeout, and atomic
     * tear-free commit into {@link ScreenT4Buffer}.
     */
    public static final class FrameReassembler {

        /** Chunk-stall silence timeout (500 ms since last valid chunk arrival). */
        public static final long INCOMPLETE_FRAME_TIMEOUT_NANOS = 500_000_000L;
        /** Absolute total assembly safety ceiling (3000 ms) preventing runaway partial frames. */
        public static final long MAX_TOTAL_FRAME_ASSEMBLY_NANOS = 3_000_000_000L;
        public static final long KEYFRAME_REQUEST_COOLDOWN_NANOS = 250_000_000L;

        private int activeEpoch;
        private int lastAppliedSeq;
        private boolean hasAppliedFrame;

        private int pendingEpoch = -1;
        private int pendingSeq = -1;
        private int pendingWidth;
        private int pendingHeight;
        private byte pendingCodecFlags;
        private int pendingChunkCount;
        private byte[][] pendingChunks;
        private int receivedChunks;
        private int pendingTotalBytes;
        private long pendingStartNanos;
        private long pendingLastChunkNanos;
        private long lastKeyframeReqNanos;

        // Native H.264 decoder handle & lock-free double-buffered direct RGBA8 output (freed in close())
        private long h264DecoderHandle;
        private boolean preferDirectRgbaForH264;
        private final ByteBuffer[] h264RgbaBuffers = new ByteBuffer[2];
        private int h264WriteIdx;
        private volatile ByteBuffer h264RgbaDirect;
        private int[] h264XrgbScratch;
        private final int[] h264DimsScratch = new int[2];
        private volatile boolean h264DirectActive;
        private final AtomicBoolean h264DirectDirty = new AtomicBoolean(false);
        private volatile int h264DirectWidth;
        private volatile int h264DirectHeight;
        private volatile boolean closed;

        public int getActiveEpoch() {
            return activeEpoch;
        }

        public int getLastAppliedSeq() {
            return lastAppliedSeq;
        }

        public boolean hasAppliedFrame() {
            return hasAppliedFrame;
        }

        public boolean hasPendingIncompleteFrame() {
            return pendingSeq >= 0;
        }

        /**
         * Enables zero-copy native H.264 YUV420p -&gt; direct RGBA8 decoding (used by the live
         * client renderer to upload straight to OpenGL/Vulkan via {@code uploadRgbaDirect}).
         */
        public void setPreferDirectRgbaForH264(boolean preferDirect) {
            this.preferDirectRgbaForH264 = preferDirect;
        }

        public boolean isH264DirectActive() {
            return h264DirectActive && h264RgbaDirect != null && h264DirectWidth > 0 && h264DirectHeight > 0;
        }

        public boolean consumeH264DirectFrameDirty() {
            return h264DirectDirty.getAndSet(false);
        }

        public void markClosing() {
            this.closed = true;
        }

        public boolean isClosed() {
            return this.closed;
        }

        public ByteBuffer getH264RgbaDirect() {
            return h264RgbaDirect;
        }

        public int getH264DirectWidth() {
            return h264DirectWidth;
        }

        public int getH264DirectHeight() {
            return h264DirectHeight;
        }

        public boolean hasNativeH264Decoder() {
            return h264DecoderHandle != 0L;
        }

        public void reset() {
            activeEpoch = 0;
            lastAppliedSeq = 0;
            hasAppliedFrame = false;
            h264DirectActive = false;
            h264DirectDirty.set(false);
            h264DirectWidth = 0;
            h264DirectHeight = 0;
            clearPending();
            lastKeyframeReqNanos = 0L;
        }

        /**
         * Destroys any lazily allocated native H.264 decoder handle and releases scratch buffers.
         * Safe to invoke multiple times.
         */
        public void close() {
            closed = true;
            reset();
            long h = h264DecoderHandle;
            h264DecoderHandle = 0L;
            if (h != 0L) {
                NativeVideoBridge.destroyH264Decoder(h);
            }
            h264RgbaDirect = null;
            h264RgbaBuffers[0] = null;
            h264RgbaBuffers[1] = null;
            h264XrgbScratch = null;
        }

        private void clearPending() {
            pendingEpoch = -1;
            pendingSeq = -1;
            pendingWidth = 0;
            pendingHeight = 0;
            pendingCodecFlags = 0;
            pendingChunkCount = 0;
            pendingChunks = null;
            receivedChunks = 0;
            pendingTotalBytes = 0;
            pendingStartNanos = 0L;
            pendingLastChunkNanos = 0L;
        }

        private ReassemblyOutcome maybeRequestKeyframe(int epochHint, long nowNanos) {
            if (lastKeyframeReqNanos != 0L && (nowNanos - lastKeyframeReqNanos) < KEYFRAME_REQUEST_COOLDOWN_NANOS) {
                return ReassemblyOutcome.NONE;
            }
            lastKeyframeReqNanos = nowNanos;
            return new ReassemblyOutcome(ReassemblyOutcome.ACTION_WANT_KEYFRAME, epochHint, lastAppliedSeq, null);
        }

        private boolean isPendingTimedOut(long nowNanos) {
            return (nowNanos - pendingLastChunkNanos) >= INCOMPLETE_FRAME_TIMEOUT_NANOS
                || (nowNanos - pendingStartNanos) >= MAX_TOTAL_FRAME_ASSEMBLY_NANOS;
        }

        /**
         * Checks whether a partially received frame has stalled (no valid chunk arrived for
         * &gt;= 500 ms) or exceeded the 3000 ms absolute safety ceiling; if so, discards partial
         * chunks and returns {@code ACTION_WANT_KEYFRAME}.
         */
        public ReassemblyOutcome checkIncompleteTimeout(long nowNanos) {
            if (pendingSeq >= 0 && isPendingTimedOut(nowNanos)) {
                int ep = pendingEpoch;
                clearPending();
                return maybeRequestKeyframe(ep, nowNanos);
            }
            return ReassemblyOutcome.NONE;
        }

        public ReassemblyOutcome onChunk(ScreenT4Buffer targetBuffer, PacketScreenT4StreamChunk chunk, long nowNanos) {
            if (chunk == null || !chunk.isValid()) {
                return ReassemblyOutcome.NONE;
            }
            return onChunk(
                targetBuffer,
                chunk.getStreamEpoch(),
                chunk.getFrameSeq(),
                chunk.getWidth(),
                chunk.getHeight(),
                chunk.getChunkIdx(),
                chunk.getChunkCount(),
                chunk.getFlags(),
                chunk.getPayload(),
                nowNanos);
        }

        public ReassemblyOutcome onChunk(ScreenT4Buffer targetBuffer, int streamEpoch, int frameSeq, int width,
            int height, int chunkIdx, int chunkCount, byte flags, byte[] payload, long nowNanos) {
            if (targetBuffer == null || payload == null
                || payload.length == 0
                || payload.length > MAX_CHUNK_PAYLOAD_BYTES
                || !ScreenT4Buffer.isValidResolution(width, height)
                || chunkCount <= 0
                || chunkCount > MAX_CHUNKS_PER_FRAME
                || chunkIdx < 0
                || chunkIdx >= chunkCount
                || streamEpoch <= 0
                || frameSeq <= 0) {
                return ReassemblyOutcome.NONE;
            }

            boolean isKeyframe = (flags & PacketScreenT4StreamChunk.FLAG_KEYFRAME) != 0;

            // Discard stale epoch or already-applied sequence.
            // Defense-in-depth: if a keyframe arrives from a stale epoch (< activeEpoch) or resets
            // onto an already-applied sequence in activeEpoch, return WANT_KEYFRAME carrying
            // activeEpoch (rate-limited to >= 250 ms) so the server advances above activeEpoch.
            if (activeEpoch > 0 && streamEpoch < activeEpoch) {
                if (isKeyframe) {
                    return maybeRequestKeyframe(activeEpoch, nowNanos);
                }
                return ReassemblyOutcome.NONE;
            }
            if (streamEpoch == activeEpoch && hasAppliedFrame && frameSeq <= lastAppliedSeq) {
                if (isKeyframe) {
                    return maybeRequestKeyframe(activeEpoch, nowNanos);
                }
                return ReassemblyOutcome.NONE;
            }

            // New epoch handling
            if (streamEpoch > activeEpoch) {
                if (!isKeyframe) {
                    clearPending();
                    return maybeRequestKeyframe(streamEpoch, nowNanos);
                }
                if (pendingEpoch != streamEpoch || pendingSeq != frameSeq) {
                    clearPending();
                }
            } else {
                // Same epoch: verify continuity unless keyframe
                if (!hasAppliedFrame && !isKeyframe) {
                    clearPending();
                    return maybeRequestKeyframe(streamEpoch, nowNanos);
                }
                if (hasAppliedFrame && !isKeyframe && frameSeq > lastAppliedSeq + 1) {
                    clearPending();
                    return maybeRequestKeyframe(streamEpoch, nowNanos);
                }
            }

            // Handle conflict with an existing pending frame
            if (pendingSeq >= 0 && (pendingEpoch != streamEpoch || pendingSeq != frameSeq)) {
                if (isKeyframe && (streamEpoch > pendingEpoch || frameSeq > pendingSeq)) {
                    clearPending();
                } else if (isPendingTimedOut(nowNanos)) {
                    clearPending();
                    if (!isKeyframe) {
                        return maybeRequestKeyframe(streamEpoch, nowNanos);
                    }
                } else {
                    return ReassemblyOutcome.NONE;
                }
            }

            byte frameCodecFlags = (byte) (flags & ~PacketScreenT4StreamChunk.FLAG_END_OF_FRAME);
            if (pendingSeq < 0) {
                pendingEpoch = streamEpoch;
                pendingSeq = frameSeq;
                pendingWidth = width;
                pendingHeight = height;
                pendingCodecFlags = frameCodecFlags;
                pendingChunkCount = chunkCount;
                pendingChunks = new byte[chunkCount][];
                receivedChunks = 0;
                pendingTotalBytes = 0;
                pendingStartNanos = nowNanos;
                pendingLastChunkNanos = nowNanos;
            } else if (pendingWidth != width || pendingHeight != height
                || pendingChunkCount != chunkCount
                || pendingCodecFlags != frameCodecFlags) {
                    clearPending();
                    return maybeRequestKeyframe(streamEpoch, nowNanos);
                }

            if (pendingChunks[chunkIdx] == null) {
                if (pendingTotalBytes + payload.length > MAX_COMPRESSED_FRAME_BYTES) {
                    clearPending();
                    return maybeRequestKeyframe(streamEpoch, nowNanos);
                }
                pendingChunks[chunkIdx] = payload;
                receivedChunks++;
                pendingTotalBytes += payload.length;
                pendingLastChunkNanos = nowNanos;
            }

            if (receivedChunks < pendingChunkCount) {
                return ReassemblyOutcome.NONE;
            }

            // Assemble all chunks and commit atomically
            byte[] assembled;
            if (pendingChunkCount == 1) {
                assembled = pendingChunks[0];
            } else {
                assembled = new byte[pendingTotalBytes];
                int off = 0;
                for (int i = 0; i < pendingChunkCount; i++) {
                    byte[] c = pendingChunks[i];
                    System.arraycopy(c, 0, assembled, off, c.length);
                    off += c.length;
                }
            }

            int commitW = pendingWidth;
            int commitH = pendingHeight;
            byte commitFlags = pendingCodecFlags;
            clearPending();

            boolean isH264Frame = (commitFlags & PacketScreenT4StreamChunk.FLAG_CODEC_H264) != 0;
            DecodeResult result;
            if (isH264Frame) {
                result = decodeAndApplyH264(
                    targetBuffer,
                    commitW,
                    commitH,
                    (commitFlags & PacketScreenT4StreamChunk.FLAG_KEYFRAME) != 0,
                    assembled);
            } else {
                result = decodeAndApply(targetBuffer, commitW, commitH, assembled);
                if (result.valid) {
                    h264DirectActive = false;
                    h264DirectDirty.set(false);
                    if (h264DecoderHandle != 0L
                        && com.ocriscv.OcRiscVConfig.SCREEN_T4_CODEC_STREAM_V3
                            .equalsIgnoreCase(com.ocriscv.OcRiscVConfig.screenT4VideoCodec)) {
                        long h = h264DecoderHandle;
                        h264DecoderHandle = 0L;
                        NativeVideoBridge.destroyH264Decoder(h);
                        h264RgbaDirect = null;
                        h264RgbaBuffers[0] = null;
                        h264RgbaBuffers[1] = null;
                        h264XrgbScratch = null;
                    }
                }
            }
            if (!result.valid) {
                return maybeRequestKeyframe(streamEpoch, nowNanos);
            }

            activeEpoch = streamEpoch;
            lastAppliedSeq = frameSeq;
            hasAppliedFrame = true;
            lastKeyframeReqNanos = 0L;
            return new ReassemblyOutcome(ReassemblyOutcome.ACTION_ACK_FRAME, streamEpoch, frameSeq, result);
        }

        private DecodeResult decodeAndApplyH264(ScreenT4Buffer targetBuffer, int frameW, int frameH, boolean keyframe,
            byte[] annexB) {
            if (!NativeVideoBridge.isH264Available() || annexB == null || annexB.length < 5) {
                return DecodeResult.INVALID;
            }
            if (h264DecoderHandle == 0L) {
                h264DecoderHandle = NativeVideoBridge.createH264Decoder();
                if (h264DecoderHandle == 0L) {
                    return DecodeResult.INVALID;
                }
            }
            int expectedDecW = (frameW + 1) & ~1;
            int expectedDecH = (frameH + 1) & ~1;
            if (preferDirectRgbaForH264) {
                int neededBytes = expectedDecW * expectedDecH * 4;
                ByteBuffer backBuf = h264RgbaBuffers[h264WriteIdx];
                if (backBuf == null || backBuf.capacity() < neededBytes) {
                    backBuf = ByteBuffer.allocateDirect(neededBytes)
                        .order(ByteOrder.LITTLE_ENDIAN);
                    h264RgbaBuffers[h264WriteIdx] = backBuf;
                }
                h264DimsScratch[0] = 0;
                h264DimsScratch[1] = 0;
                int rc = NativeVideoBridge.decodeH264ToRgbaDirect(
                    h264DecoderHandle,
                    annexB,
                    0,
                    annexB.length,
                    backBuf,
                    h264DimsScratch);
                if (rc != 1 || h264DimsScratch[0] != expectedDecW || h264DimsScratch[1] != expectedDecH) {
                    return DecodeResult.INVALID;
                }
                targetBuffer.ensurePixelDimensions(frameW, frameH);
                h264DirectWidth = expectedDecW;
                h264DirectHeight = expectedDecH;
                h264RgbaDirect = backBuf;
                h264DirectActive = true;
                h264DirectDirty.set(true);
                h264WriteIdx ^= 1;
                return new DecodeResult(true, 1, 0, expectedDecH - 1, keyframe, true, true);
            }

            int neededPixels = expectedDecW * expectedDecH;
            if (h264XrgbScratch == null || h264XrgbScratch.length < neededPixels) {
                h264XrgbScratch = new int[neededPixels];
            }
            h264DimsScratch[0] = 0;
            h264DimsScratch[1] = 0;
            int rc = NativeVideoBridge.decodeH264ToXrgb(
                h264DecoderHandle,
                annexB,
                0,
                annexB.length,
                h264XrgbScratch,
                h264DimsScratch);
            if (rc != 1 || h264DimsScratch[0] != expectedDecW || h264DimsScratch[1] != expectedDecH) {
                return DecodeResult.INVALID;
            }
            if (expectedDecW != frameW) {
                for (int row = 1; row < frameH; row++) {
                    System.arraycopy(h264XrgbScratch, row * expectedDecW, h264XrgbScratch, row * frameW, frameW);
                }
            }
            targetBuffer.ensurePixelDimensions(frameW, frameH);
            targetBuffer.blitXrgb32(0, 0, frameW, frameH, h264XrgbScratch);
            h264DirectActive = false;
            h264DirectDirty.set(false);
            return new DecodeResult(true, 1, 0, frameH - 1, keyframe, true, true);
        }
    }
}
