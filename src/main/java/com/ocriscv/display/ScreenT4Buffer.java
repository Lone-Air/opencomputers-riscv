package com.ocriscv.display;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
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

    private static final byte DELTA_MAGIC = 0x54; // 'T'
    private static final byte DELTA_VERSION_RGB24 = 0x01;
    private static final int DELTA_HEADER_BYTES = 4;
    private static final int TILE_HEADER_BYTES = 6;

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
    private int sequence;
    private int resolutionGeneration;
    private int displayMode = MODE_AUTO;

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
        int words = (this.totalTiles + 63) >>> 6;
        this.dirtyTiles = new long[Math.max(1, words)];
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

    private void markTileDirtyLocked(int tileX, int tileY) {
        if (tileX < 0 || tileX >= tilesX || tileY < 0 || tileY >= tilesY) {
            return;
        }
        int idx = tileY * tilesX + tileX;
        dirtyTiles[idx >>> 6] |= (1L << (idx & 63));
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
                dirtyTiles[idx >>> 6] |= (1L << (idx & 63));
            }
        }
    }

    private void markAllDirtyLocked() {
        int fullWords = totalTiles >>> 6;
        for (int i = 0; i < fullWords; i++) {
            dirtyTiles[i] = -1L;
        }
        int rem = totalTiles & 63;
        if (rem > 0 && fullWords < dirtyTiles.length) {
            dirtyTiles[fullWords] = (1L << rem) - 1L;
        }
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
            return count == cap ? temp : Arrays.copyOf(temp, count);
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
            int x1 = Math.min(width, x + w);
            int y1 = Math.min(height, y + h);
            if (x0 >= x1 || y0 >= y1) {
                return;
            }
            for (int row = y0; row < y1; row++) {
                int base = row * width;
                for (int col = x0; col < x1; col++) {
                    if (pixels[base + col] != argb) {
                        pixels[base + col] = argb;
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
        if (w <= 0 || h <= 0 || rgb24Bytes == null) {
            return;
        }
        synchronized (lock) {
            int x0 = Math.max(0, x);
            int y0 = Math.max(0, y);
            int x1 = Math.min(width, x + w);
            int y1 = Math.min(height, y + h);
            if (x0 >= x1 || y0 >= y1) {
                return;
            }
            for (int row = y0; row < y1; row++) {
                int srcRow = row - y;
                int dstBase = row * width;
                for (int col = x0; col < x1; col++) {
                    int srcOff = (srcRow * w + (col - x)) * 3;
                    if (srcOff + 2 >= rgb24Bytes.length) {
                        break;
                    }
                    int r = rgb24Bytes[srcOff] & 0xFF;
                    int g = rgb24Bytes[srcOff + 1] & 0xFF;
                    int b = rgb24Bytes[srcOff + 2] & 0xFF;
                    int argb = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                    if (pixels[dstBase + col] != argb) {
                        pixels[dstBase + col] = argb;
                        markTileDirtyLocked(col >>> 5, row >>> 5);
                    }
                }
            }
        }
    }

    /**
     * Blits packed 32-bit {@code x8r8g8b8} / {@code 0xXXRRGGBB} pixels (length &gt;= {@code w * h}).
     */
    public void blitXrgb32(int x, int y, int w, int h, int[] xrgb32) {
        if (w <= 0 || h <= 0 || xrgb32 == null) {
            return;
        }
        synchronized (lock) {
            int x0 = Math.max(0, x);
            int y0 = Math.max(0, y);
            int x1 = Math.min(width, x + w);
            int y1 = Math.min(height, y + h);
            if (x0 >= x1 || y0 >= y1) {
                return;
            }
            for (int row = y0; row < y1; row++) {
                int srcRow = row - y;
                int dstBase = row * width;
                for (int col = x0; col < x1; col++) {
                    int srcIdx = srcRow * w + (col - x);
                    if (srcIdx >= xrgb32.length) {
                        break;
                    }
                    int argb = 0xFF00_0000 | (xrgb32[srcIdx] & 0x00FF_FFFF);
                    if (pixels[dstBase + col] != argb) {
                        pixels[dstBase + col] = argb;
                        markTileDirtyLocked(col >>> 5, row >>> 5);
                    }
                }
            }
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
                markTileDirtyLocked(tileX, tileY);
            }
        }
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
            int outW;
            int outH;
            if ((long) dstW * (long) sh <= (long) dstH * (long) sw) {
                outW = dstW;
                outH = Math.max(1, (int) Math.round((double) dstW * (double) sh / (double) sw));
            } else {
                outH = dstH;
                outW = Math.max(1, (int) Math.round((double) dstH * (double) sw / (double) sh));
            }
            if (outW > dstW) {
                outW = dstW;
            }
            if (outH > dstH) {
                outH = dstH;
            }
            int offX = (dstW - outW) / 2;
            int offY = (dstH - outH) / 2;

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
            // Clip source and destination together so offsets stay aligned.
            int adjSx = sx;
            int adjSy = sy;
            int adjDx = dx;
            int adjDy = dy;
            int copyW = w;
            int copyH = h;

            if (adjSx < 0) {
                copyW += adjSx;
                adjDx -= adjSx;
                adjSx = 0;
            }
            if (adjSy < 0) {
                copyH += adjSy;
                adjDy -= adjSy;
                adjSy = 0;
            }
            if (adjDx < 0) {
                copyW += adjDx;
                adjSx -= adjDx;
                adjDx = 0;
            }
            if (adjDy < 0) {
                copyH += adjDy;
                adjSy -= adjDy;
                adjDy = 0;
            }
            copyW = Math.min(copyW, Math.min(width - adjSx, width - adjDx));
            copyH = Math.min(copyH, Math.min(height - adjSy, height - adjDy));
            if (copyW <= 0 || copyH <= 0) {
                return;
            }

            if (adjDy > adjSy) {
                for (int row = copyH - 1; row >= 0; row--) {
                    System
                        .arraycopy(pixels, (adjSy + row) * width + adjSx, pixels, (adjDy + row) * width + adjDx, copyW);
                }
            } else if (adjDy < adjSy) {
                for (int row = 0; row < copyH; row++) {
                    System
                        .arraycopy(pixels, (adjSy + row) * width + adjSx, pixels, (adjDy + row) * width + adjDx, copyW);
                }
            } else {
                // Same row: System.arraycopy handles intra-array overlap cleanly!
                for (int row = 0; row < copyH; row++) {
                    System
                        .arraycopy(pixels, (adjSy + row) * width + adjSx, pixels, (adjDy + row) * width + adjDx, copyW);
                }
            }
            markRectDirtyLocked(adjDx, adjDy, adjDx + copyW, adjDy + copyH);
        }
    }

    /**
     * Renders a single 8x16 TrueColor text cell at character grid coordinate {@code (col, row)}.
     */
    public void renderTextCell(int col, int row, char ch, int fgRgb24, int bgRgb24) {
        int px = col * BitmapFont8x16.GLYPH_WIDTH;
        int py = row * BitmapFont8x16.GLYPH_HEIGHT;
        synchronized (lock) {
            if (px < 0 || py < 0 || px >= width || py >= height) {
                return;
            }
            BitmapFont8x16.renderGlyph(pixels, width, width, height, px, py, ch, fgRgb24, bgRgb24);
            int x1 = Math.min(width, px + BitmapFont8x16.GLYPH_WIDTH);
            int y1 = Math.min(height, py + BitmapFont8x16.GLYPH_HEIGHT);
            markRectDirtyLocked(px, py, x1, y1);
        }
    }

    /**
     * Renders a horizontal TrueColor text string starting at character grid coordinate
     * {@code (col, row)}, clipping at the right edge.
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
            int xStart = Integer.MAX_VALUE;
            int xEnd = -1;
            int len = text.length();
            for (int i = 0; i < len; i++) {
                int px = (col + i) * BitmapFont8x16.GLYPH_WIDTH;
                if (px >= width) {
                    break;
                }
                if (px + BitmapFont8x16.GLYPH_WIDTH <= 0) {
                    continue;
                }
                BitmapFont8x16.renderGlyph(pixels, width, width, height, px, py, text.charAt(i), fgRgb24, bgRgb24);
                if (px < xStart) {
                    xStart = Math.max(0, px);
                }
                int cellEnd = Math.min(width, px + BitmapFont8x16.GLYPH_WIDTH);
                if (cellEnd > xEnd) {
                    xEnd = cellEnd;
                }
            }
            if (xStart < xEnd) {
                markRectDirtyLocked(xStart, py, xEnd, Math.min(height, py + BitmapFont8x16.GLYPH_HEIGHT));
            }
        }
    }

    // -------------------------------------------------------------------------
    // Client OpenGL texture pixel copy helpers
    // -------------------------------------------------------------------------

    /**
     * Copies a full frame into a direct RGBA byte buffer ({@code R, G, B, A} per pixel) for
     * {@code glTexImage2D}.
     */
    public void copyFullFrameRgba(ByteBuffer dst) {
        synchronized (lock) {
            dst.clear();
            for (int i = 0; i < pixels.length; i++) {
                int p = pixels[i];
                dst.put((byte) ((p >>> 16) & 0xFF));
                dst.put((byte) ((p >>> 8) & 0xFF));
                dst.put((byte) (p & 0xFF));
                dst.put((byte) 0xFF);
            }
            dst.flip();
        }
    }

    /**
     * Copies a single {@code 32x32} tile (clipped to framebuffer bounds) into a direct RGBA byte
     * buffer for {@code glTexSubImage2D}, returning {@code [px, py, tileW, tileH]} or {@code null}
     * if out of bounds.
     */
    public int[] copyTileRgba(int tileIndex, ByteBuffer dst) {
        synchronized (lock) {
            if (tileIndex < 0 || tileIndex >= totalTiles) {
                return null;
            }
            int tileY = tileIndex / tilesX;
            int tileX = tileIndex - tileY * tilesX;
            int px = tileX * TILE_SIZE;
            int py = tileY * TILE_SIZE;
            int tw = Math.min(TILE_SIZE, width - px);
            int th = Math.min(TILE_SIZE, height - py);
            dst.clear();
            for (int r = 0; r < th; r++) {
                int rowBase = (py + r) * width + px;
                for (int c = 0; c < tw; c++) {
                    int p = pixels[rowBase + c];
                    dst.put((byte) ((p >>> 16) & 0xFF));
                    dst.put((byte) ((p >>> 8) & 0xFF));
                    dst.put((byte) (p & 0xFF));
                    dst.put((byte) 0xFF);
                }
            }
            dst.flip();
            return new int[] { px, py, tw, th };
        }
    }

    // -------------------------------------------------------------------------
    // Fast Deflate (BEST_SPEED) dirty-tile delta encoder & decoder
    // -------------------------------------------------------------------------

    /**
     * Drains dirty tiles and encodes a single compressed packet batch strictly &lt;=
     * {@code maxPayloadBytes} (clamped to {@link #MAX_PACKET_PAYLOAD_BYTES}). Any drained tiles
     * that do not fit in this batch are re-marked dirty so zero updates are lost.
     *
     * @return an {@link EncodedBatch}, or {@code null} if no tiles were dirty.
     */
    public EncodedBatch encodeDirtyBatch(int maxTiles, int maxPayloadBytes) {
        int cap = Math.max(1, maxTiles);
        int limit = Math.max(4096, Math.min(maxPayloadBytes, MAX_PACKET_PAYLOAD_BYTES));
        int[] drained = drainDirtyTileIndices(cap);
        if (drained.length == 0) {
            return null;
        }
        EncodedBatch batch = encodeTilesBatch(drained, 0, drained.length, limit);
        if (batch == null) {
            reMarkDirty(drained, 0);
            return null;
        }
        if (batch.tileCount < drained.length) {
            reMarkDirty(drained, batch.tileCount);
        }
        return batch;
    }

    private void reMarkDirty(int[] tileIndices, int startIdx) {
        synchronized (lock) {
            for (int i = startIdx; i < tileIndices.length; i++) {
                int idx = tileIndices[i];
                if (idx >= 0 && idx < totalTiles) {
                    dirtyTiles[idx >>> 6] |= (1L << (idx & 63));
                }
            }
        }
    }

    /**
     * Encodes up to {@code maxCount} tiles starting at {@code startOffset} from
     * {@code tileIndices} into a single Deflate-compressed packet guaranteed to be strictly
     * {@code <= maxPayloadBytes} (capped at {@link #MAX_PACKET_PAYLOAD_BYTES}).
     */
    public EncodedBatch encodeTilesBatch(int[] tileIndices, int startOffset, int maxCount, int maxPayloadBytes) {
        if (tileIndices == null || startOffset < 0 || startOffset >= tileIndices.length || maxCount <= 0) {
            return null;
        }
        int limit = Math.max(4096, Math.min(maxPayloadBytes, MAX_PACKET_PAYLOAD_BYTES));
        int available = Math.min(maxCount, tileIndices.length - startOffset);

        int snapWidth;
        int snapHeight;
        int snapTilesX;
        int snapTotalTiles;
        int seq;
        byte[][] tileRawPayloads;
        int[] validTileX;
        int[] validTileY;
        int[] validTileW;
        int[] validTileH;
        int validCount = 0;

        synchronized (lock) {
            snapWidth = this.width;
            snapHeight = this.height;
            snapTilesX = this.tilesX;
            snapTotalTiles = this.totalTiles;
            seq = ++this.sequence;

            tileRawPayloads = new byte[available][];
            validTileX = new int[available];
            validTileY = new int[available];
            validTileW = new int[available];
            validTileH = new int[available];

            for (int i = 0; i < available; i++) {
                int tileIdx = tileIndices[startOffset + i];
                if (tileIdx < 0 || tileIdx >= snapTotalTiles) {
                    continue;
                }
                int ty = tileIdx / snapTilesX;
                int tx = tileIdx - ty * snapTilesX;
                int px = tx * TILE_SIZE;
                int py = ty * TILE_SIZE;
                int tw = Math.min(TILE_SIZE, snapWidth - px);
                int th = Math.min(TILE_SIZE, snapHeight - py);
                byte[] rgb = new byte[tw * th * 3];
                int outPos = 0;
                for (int r = 0; r < th; r++) {
                    int rowBase = (py + r) * snapWidth + px;
                    for (int c = 0; c < tw; c++) {
                        int p = pixels[rowBase + c];
                        rgb[outPos++] = (byte) ((p >>> 16) & 0xFF);
                        rgb[outPos++] = (byte) ((p >>> 8) & 0xFF);
                        rgb[outPos++] = (byte) (p & 0xFF);
                    }
                }
                validTileX[validCount] = tx;
                validTileY[validCount] = ty;
                validTileW[validCount] = tw;
                validTileH[validCount] = th;
                tileRawPayloads[validCount] = rgb;
                validCount++;
            }
        }

        if (validCount == 0) {
            return null;
        }

        // First try compressing all validCount tiles together (fast path for typical text/UI tiles).
        byte[] fullCompressed = compressTileSubset(
            validCount,
            validTileX,
            validTileY,
            validTileW,
            validTileH,
            tileRawPayloads);
        if (fullCompressed.length <= limit) {
            return new EncodedBatch(snapWidth, snapHeight, seq, validCount, fullCompressed);
        }

        // Binary-search largest prefix of tiles that fits strictly within limit.
        int lo = 1;
        int hi = validCount - 1;
        int bestCount = 1;
        byte[] bestPayload = null;

        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            byte[] candidate = compressTileSubset(mid, validTileX, validTileY, validTileW, validTileH, tileRawPayloads);
            if (candidate.length <= limit) {
                bestCount = mid;
                bestPayload = candidate;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }

        if (bestPayload == null) {
            bestCount = 1;
            bestPayload = compressTileSubset(1, validTileX, validTileY, validTileW, validTileH, tileRawPayloads);
        }
        return new EncodedBatch(snapWidth, snapHeight, seq, bestCount, bestPayload);
    }

    private static byte[] compressTileSubset(int count, int[] tx, int[] ty, int[] tw, int[] th, byte[][] rgb) {
        int rawSize = DELTA_HEADER_BYTES;
        for (int i = 0; i < count; i++) {
            rawSize += TILE_HEADER_BYTES + rgb[i].length;
        }
        byte[] raw = new byte[rawSize];
        raw[0] = DELTA_MAGIC;
        raw[1] = DELTA_VERSION_RGB24;
        raw[2] = (byte) ((count >>> 8) & 0xFF);
        raw[3] = (byte) (count & 0xFF);
        int pos = DELTA_HEADER_BYTES;
        for (int i = 0; i < count; i++) {
            raw[pos++] = (byte) ((tx[i] >>> 8) & 0xFF);
            raw[pos++] = (byte) (tx[i] & 0xFF);
            raw[pos++] = (byte) ((ty[i] >>> 8) & 0xFF);
            raw[pos++] = (byte) (ty[i] & 0xFF);
            raw[pos++] = (byte) (tw[i] & 0xFF);
            raw[pos++] = (byte) (th[i] & 0xFF);
            System.arraycopy(rgb[i], 0, raw, pos, rgb[i].length);
            pos += rgb[i].length;
        }

        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(rawSize, 4096));
            byte[] buf = new byte[2048];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n <= 0) {
                    break;
                }
                baos.write(buf, 0, n);
            }
            return baos.toByteArray();
        } finally {
            deflater.end();
        }
    }

    /**
     * Decodes a Deflate-compressed tile delta packet and applies it into this buffer, resizing
     * first if {@code frameWidth x frameHeight} changed. Marks all updated tiles dirty so the
     * client OpenGL texture uploads only modified tiles.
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

        byte[] raw = inflateBounded(compressedPayload, MAX_DECODED_BYTES);
        if (raw == null || raw.length < DELTA_HEADER_BYTES) {
            return -1;
        }
        if (raw[0] != DELTA_MAGIC || raw[1] != DELTA_VERSION_RGB24) {
            return -1;
        }
        int tileCount = ((raw[2] & 0xFF) << 8) | (raw[3] & 0xFF);
        if (tileCount <= 0) {
            return 0;
        }

        synchronized (lock) {
            if (this.width != frameWidth || this.height != frameHeight) {
                allocateInternal(frameWidth, frameHeight);
            }
            int pos = DELTA_HEADER_BYTES;
            int applied = 0;
            for (int i = 0; i < tileCount; i++) {
                if (pos + TILE_HEADER_BYTES > raw.length) {
                    return -1;
                }
                int tx = ((raw[pos] & 0xFF) << 8) | (raw[pos + 1] & 0xFF);
                int ty = ((raw[pos + 2] & 0xFF) << 8) | (raw[pos + 3] & 0xFF);
                int tw = raw[pos + 4] & 0xFF;
                int th = raw[pos + 5] & 0xFF;
                pos += TILE_HEADER_BYTES;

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
                if (pos + rgbBytes > raw.length) {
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
    }

    private static byte[] inflateBounded(byte[] compressed, int maxBytes) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(maxBytes, 8192));
            byte[] buf = new byte[2048];
            int total = 0;
            while (!inflater.finished()) {
                int n = inflater.inflate(buf);
                if (n > 0) {
                    total += n;
                    if (total > maxBytes) {
                        return null;
                    }
                    baos.write(buf, 0, n);
                } else {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break;
                    }
                }
            }
            return baos.toByteArray();
        } catch (DataFormatException e) {
            return null;
        } finally {
            inflater.end();
        }
    }
}
