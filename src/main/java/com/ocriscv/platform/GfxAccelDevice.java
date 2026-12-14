package com.ocriscv.platform;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.display.BitmapFont8x16;
import com.ocriscv.display.ScreenT4Buffer;

/**
 * Hardware 2D Graphics Accelerator MMIO Device ({@code GfxAccelDevice}) gated by the craftable
 * OpenComputers Tier 3 Graphics Accelerator Card ({@code ocriscv:card_gfx_accel} / component
 * {@code "riscv_gpu"}).
 *
 * <p>
 * Mapped at physical address {@code 0x1000_E000} (size {@code 0x1000}) with dedicated PLIC IRQ
 * {@code 15}. Provides tear-free double-buffered rendering ({@code backBuffer -> frontBuffer})
 * with 64-bit per-tile hash diffing on {@code PRESENT}, alpha-blended 2D primitives, hardware
 * 64x64 ARGB cursor overlay, 8x16 scaled bitmap text, and zero-copy guest RAM DMA blits.
 * Shared directly with {@link VirtioGfxChannelDevice} ({@code 0x1000_F000}, IRQ 16,
 * {@code "org.ocriscv.gfx"}) for unprivileged Linux userspace rendering via protocol {@code OCG1}.
 */
public final class GfxAccelDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x1000_E000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 15;

    /** Framed protocol magic 'O','C','G','1' (little-endian 0x3147434F). */
    public static final int MAGIC_OCG1 = 0x3147_434F;
    public static final int PROTOCOL_VERSION = 1;
    public static final int MAX_PAYLOAD_BYTES = 4 * 1024 * 1024;
    public static final int MAX_CURSOR_SIZE = 64;
    public static final int MAX_TEXT_BYTES = 4096;
    private static final int TILE_SIZE = ScreenT4Buffer.TILE_SIZE;

    // Shared OCG1 opcodes (used by both MMIO REG_CMD and VirtIO-Gfx OCG1 frames)
    public static final int OP_GET_INFO = 0x01;
    public static final int OP_CLEAR = 0x02;
    public static final int OP_FILL_RECT = 0x03;
    public static final int OP_COPY_RECT = 0x04;
    public static final int OP_DRAW_LINE = 0x05;
    public static final int OP_BLIT_RGBA = 0x06;
    public static final int OP_DRAW_TEXT = 0x07;
    public static final int OP_SET_CURSOR = 0x08;
    public static final int OP_PRESENT = 0x09;

    // Pixel formats for OP_BLIT_RGBA
    public static final int FMT_XRGB8888 = 0; // LE [B, G, R, X]
    public static final int FMT_ARGB8888 = 1; // LE [B, G, R, A] (alpha blended)
    public static final int FMT_RGBA8888 = 2; // bytes [R, G, B, A] (alpha blended)
    public static final int FMT_RGBX8888 = 3; // bytes [R, G, B, X]
    public static final int FMT_RGB565 = 4; // LE u16 R5G6B5
    public static final int FMT_RGB24 = 5; // bytes [R, G, B]

    // Capability bitmask
    public static final int CAP_2D_ACCEL = 1 << 0;
    public static final int CAP_DOUBLE_BUFFER = 1 << 1;
    public static final int CAP_ALPHA_BLEND = 1 << 2;
    public static final int CAP_HW_CURSOR = 1 << 3;
    public static final int CAP_TEXT_8X16 = 1 << 4;
    public static final int CAP_TURBO_STREAM = 1 << 5;
    public static final int CAP_DMA_BLIT = 1 << 6;
    public static final int CAPS_ALL = CAP_2D_ACCEL | CAP_DOUBLE_BUFFER
        | CAP_ALPHA_BLEND
        | CAP_HW_CURSOR
        | CAP_TEXT_8X16
        | CAP_TURBO_STREAM
        | CAP_DMA_BLIT;

    // Error / status codes
    public static final int ERR_OK = 0;
    public static final int ERR_INVALID_OP = -1;
    public static final int ERR_BAD_PAYLOAD = -2;
    public static final int ERR_OUT_OF_RANGE = -3;
    public static final int ERR_TOO_LARGE = -4;
    public static final int ERR_DMA_FAULT = -5;

    // Status register bits
    public static final int STATUS_READY = 1 << 0;
    public static final int STATUS_ACTIVE = 1 << 1;
    public static final int STATUS_TURBO = 1 << 2;
    public static final int STATUS_CURSOR_VISIBLE = 1 << 3;
    public static final int STATUS_IRQ_PENDING = 1 << 4;

    // IRQ bits
    public static final int IRQ_PRESENT_DONE = 1 << 0;

    // MMIO register offsets (0x000..0x05C)
    public static final long REG_MAGIC = 0x000L;
    public static final long REG_VERSION = 0x004L;
    public static final long REG_CAPS = 0x008L;
    public static final long REG_STATUS = 0x00CL;
    public static final long REG_WIDTH = 0x010L;
    public static final long REG_HEIGHT = 0x014L;
    public static final long REG_FRAME_LO = 0x018L;
    public static final long REG_FRAME_HI = 0x01CL;
    public static final long REG_IRQ_ENABLE = 0x020L;
    public static final long REG_IRQ_STATUS = 0x024L;
    public static final long REG_LAST_ERROR = 0x028L;
    public static final long REG_LAST_DIRTY_TILES = 0x02CL;
    public static final long REG_ARG0 = 0x030L;
    public static final long REG_ARG1 = 0x034L;
    public static final long REG_ARG2 = 0x038L;
    public static final long REG_ARG3 = 0x03CL;
    public static final long REG_ARG4 = 0x040L;
    public static final long REG_ARG5 = 0x044L;
    public static final long REG_ARG6 = 0x048L;
    public static final long REG_ARG7 = 0x04CL;
    public static final long REG_DMA_ADDR_LO = 0x050L;
    public static final long REG_DMA_ADDR_HI = 0x054L;
    public static final long REG_CMD = 0x058L;
    public static final long REG_TILES_SKIPPED = 0x05CL;

    private static final int MAX_NBT_FRONT_ZLIB = 256 * 1024;
    private static final int MAX_EXTERNAL_FRONT_ZLIB = 16 * 1024 * 1024;
    private static final int SNAPSHOT_PIXELS_MAGIC = 0x4746_5850; // "GFXP"
    private static final int SNAPSHOT_PIXELS_VERSION = 1;

    private static final String NBT_WIDTH = "gfxW";
    private static final String NBT_HEIGHT = "gfxH";
    private static final String NBT_FRAME_COUNT = "gfxFrames";
    private static final String NBT_HAS_PRESENTED = "gfxPresented";
    private static final String NBT_TURBO = "gfxTurbo";
    private static final String NBT_HW_ENABLED = "gfxHwEn";
    private static final String NBT_IRQ_ENABLE = "gfxIrqEn";
    private static final String NBT_IRQ_STATUS = "gfxIrqSt";
    private static final String NBT_LAST_ERR = "gfxLastErr";
    private static final String NBT_ARGS = "gfxArgs";
    private static final String NBT_DMA_ADDR = "gfxDmaAddr";
    private static final String NBT_CUR_VIS = "gfxCurVis";
    private static final String NBT_CUR_X = "gfxCurX";
    private static final String NBT_CUR_Y = "gfxCurY";
    private static final String NBT_CUR_W = "gfxCurW";
    private static final String NBT_CUR_H = "gfxCurH";
    private static final String NBT_CUR_HOT_X = "gfxCurHotX";
    private static final String NBT_CUR_HOT_Y = "gfxCurHotY";
    private static final String NBT_CUR_PIXELS = "gfxCurPixels";
    private static final String NBT_FRONT_ZLIB = "gfxFrontZlib";
    private static final String NBT_BACK_ZLIB = "gfxBackZlib";
    private static final String NBT_BACK_DIRTY = "gfxBackDirty";

    /** Summary returned by {@link #present(boolean)}. */
    public static final class PresentResult {

        public final long frameCount;
        public final int dirtyTilesFlipped;
        public final int skippedTiles;

        public PresentResult(long frameCount, int dirtyTilesFlipped, int skippedTiles) {
            this.frameCount = frameCount;
            this.dirtyTilesFlipped = dirtyTilesFlipped;
            this.skippedTiles = skippedTiles;
        }
    }

    private final RamMemory ram;
    private final PlicDevice plic;

    private int width;
    private int height;
    private int tilesX;
    private int tilesY;
    private int totalTiles;
    private int[] backBuffer;
    private int[] frontBuffer;
    private long[] backDirtyTiles;
    private long[] frontDirtyTiles;
    private long[] frontTileHashes;
    private boolean[] frontTileHashValid;
    private boolean frontFullDirty;

    private long frameCount;
    private long totalDrawOps;
    private long totalTilesFlipped;
    private long totalTilesSkipped;
    private int lastPresentDirtyTiles;
    private int lastPresentSkippedTiles;
    private boolean hasPresentedFrame;
    private volatile boolean turboMode = true;
    private volatile boolean hardwareEnabled = true;

    // Hardware cursor overlay state
    private boolean cursorVisible;
    private int cursorX;
    private int cursorY;
    private int cursorW;
    private int cursorH;
    private int cursorHotX;
    private int cursorHotY;
    private int[] cursorPixels;

    // MMIO register file
    private int irqEnable;
    private int irqStatus;
    private int lastError;
    private final int[] args = new int[8];
    private long dmaAddr;

    /**
     * Optional callback invoked immediately at the end of {@link #present(boolean)} or hardware
     * cursor updates to push the tear-free front buffer straight into a same-JVM singleplayer
     * direct swapchain at native FPS.
     */
    public interface PresentListener {

        void onFramePresented(int[] xrgbPixels, int width, int height, int dirtyMinY, int dirtyMaxY);
    }

    // Reusable host scratch buffers
    private int[] presentedOutputScratch;
    private volatile PresentListener presentListener;
    private byte[] dmaScratch = new byte[0];

    public GfxAccelDevice(RamMemory ram, PlicDevice plic, int initialWidth, int initialHeight) {
        this.ram = ram;
        this.plic = plic;
        allocateBuffersLocked(initialWidth, initialHeight);
    }

    private void allocateBuffersLocked(int requestedW, int requestedH) {
        int w = clampDim(requestedW, ScreenT4Buffer.MIN_WIDTH, ScreenT4Buffer.MAX_WIDTH);
        int h = clampDim(requestedH, ScreenT4Buffer.MIN_HEIGHT, ScreenT4Buffer.MAX_HEIGHT);
        if ((long) w * (long) h > ScreenT4Buffer.MAX_PIXELS) {
            w = ScreenT4Buffer.DEFAULT_WIDTH;
            h = ScreenT4Buffer.DEFAULT_HEIGHT;
        }
        this.width = w;
        this.height = h;
        this.tilesX = (w + TILE_SIZE - 1) / TILE_SIZE;
        this.tilesY = (h + TILE_SIZE - 1) / TILE_SIZE;
        this.totalTiles = this.tilesX * this.tilesY;
        int words = Math.max(1, (this.totalTiles + 63) >>> 6);
        this.backBuffer = new int[w * h];
        this.frontBuffer = new int[w * h];
        Arrays.fill(this.backBuffer, 0xFF00_0000);
        Arrays.fill(this.frontBuffer, 0xFF00_0000);
        this.backDirtyTiles = new long[words];
        this.frontDirtyTiles = new long[words];
        this.frontTileHashes = new long[this.totalTiles];
        this.frontTileHashValid = new boolean[this.totalTiles];
        this.frontFullDirty = false;
    }

    private static int clampDim(int val, int min, int max) {
        if (val < min) {
            return min;
        }
        if (val > max) {
            return max;
        }
        return val;
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public int getIrqNumber() {
        return IRQ_NUM;
    }

    public synchronized int getWidth() {
        return width;
    }

    public synchronized int getHeight() {
        return height;
    }

    public synchronized long getFrameCount() {
        return frameCount;
    }

    public synchronized long getTotalDrawOps() {
        return totalDrawOps;
    }

    public synchronized long getTotalTilesFlipped() {
        return totalTilesFlipped;
    }

    public synchronized long getTotalTilesSkipped() {
        return totalTilesSkipped;
    }

    public synchronized int getLastPresentDirtyTiles() {
        return lastPresentDirtyTiles;
    }

    public synchronized int getLastPresentSkippedTiles() {
        return lastPresentSkippedTiles;
    }

    public synchronized boolean hasPresentedFrame() {
        return hasPresentedFrame;
    }

    public synchronized boolean hasBackDirtyTiles() {
        for (int i = 0; i < backDirtyTiles.length; i++) {
            if (backDirtyTiles[i] != 0L) {
                return true;
            }
        }
        return false;
    }

    /**
     * Deactivates active presentation (for example, when a guest {@code org.ocriscv.gfx} app
     * closes its channel port or exits) and clears the hardware cursor overlay so {@code MODE_AUTO}
     * cleanly returns to the terminal console without wiping telemetry counters or resolution.
     */
    public synchronized void deactivatePresentation() {
        this.hasPresentedFrame = false;
        this.cursorVisible = false;
        this.cursorX = 0;
        this.cursorY = 0;
        this.cursorW = 0;
        this.cursorH = 0;
        this.cursorHotX = 0;
        this.cursorHotY = 0;
        this.cursorPixels = null;
        this.frontFullDirty = false;
        Arrays.fill(this.frontDirtyTiles, 0L);
        Arrays.fill(this.frontTileHashes, 0L);
        Arrays.fill(this.frontTileHashValid, false);
    }

    public boolean isTurboMode() {
        return turboMode;
    }

    public void setTurboMode(boolean turbo) {
        this.turboMode = turbo;
    }

    /** Returns {@code true} when a physical {@code riscv_gpu} card is installed and enabling this accelerator. */
    public boolean isHardwareEnabled() {
        return hardwareEnabled;
    }

    /**
     * Dynamically enables or disables hardware MMIO/presentation access when a Tier 3 Graphics
     * Accelerator Card ({@code riscv_gpu}) is hot-inserted or hot-removed.
     */
    public synchronized void setHardwareEnabled(boolean enabled) {
        if (this.hardwareEnabled == enabled) {
            return;
        }
        this.hardwareEnabled = enabled;
        if (!enabled) {
            deactivatePresentation();
            irqStatus = 0;
            updateIrqLocked();
        }
    }

    public synchronized boolean isCursorVisible() {
        return cursorVisible;
    }

    public synchronized int getCursorX() {
        return cursorX;
    }

    public synchronized int getCursorY() {
        return cursorY;
    }

    public synchronized int getCursorWidth() {
        return cursorW;
    }

    public synchronized int getCursorHeight() {
        return cursorH;
    }

    public synchronized int getCursorHotX() {
        return cursorHotX;
    }

    public synchronized int getCursorHotY() {
        return cursorHotY;
    }

    public synchronized int getLastError() {
        return lastError;
    }

    public synchronized int getIrqStatus() {
        return irqStatus;
    }

    public synchronized int getBackPixelRgb24(int x, int y) {
        if (x < 0 || y < 0 || x >= width || y >= height) {
            return 0;
        }
        return backBuffer[y * width + x] & 0x00FF_FFFF;
    }

    public synchronized int getFrontPixelRgb24(int x, int y) {
        if (x < 0 || y < 0 || x >= width || y >= height) {
            return 0;
        }
        return frontBuffer[y * width + x] & 0x00FF_FFFF;
    }

    public synchronized boolean hasFrontDirtyTiles() {
        if (frontFullDirty) {
            return true;
        }
        for (int i = 0; i < frontDirtyTiles.length; i++) {
            if (frontDirtyTiles[i] != 0L) {
                return true;
            }
        }
        return false;
    }

    public synchronized void markFrontAllDirty() {
        if (hasPresentedFrame) {
            frontFullDirty = true;
        }
    }

    /**
     * Resizes the accelerator buffers to match a runtime T4 screen resolution change.
     */
    public synchronized void resize(int newWidth, int newHeight) {
        int w = clampDim(newWidth, ScreenT4Buffer.MIN_WIDTH, ScreenT4Buffer.MAX_WIDTH);
        int h = clampDim(newHeight, ScreenT4Buffer.MIN_HEIGHT, ScreenT4Buffer.MAX_HEIGHT);
        if (w == this.width && h == this.height) {
            return;
        }
        allocateBuffersLocked(w, h);
        if (hasPresentedFrame) {
            frontFullDirty = true;
        }
    }

    // -------------------------------------------------------------------------
    // Core 2D Hardware Accelerator Primitives (backBuffer -> frontBuffer)
    // -------------------------------------------------------------------------

    private void markBackTileDirtyLocked(int tx, int ty) {
        if (tx < 0 || tx >= tilesX || ty < 0 || ty >= tilesY) {
            return;
        }
        int idx = ty * tilesX + tx;
        backDirtyTiles[idx >>> 6] |= (1L << (idx & 63));
    }

    private void markBackRectDirtyLocked(int x0, int y0, int x1, int y1) {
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
                backDirtyTiles[idx >>> 6] |= (1L << (idx & 63));
            }
        }
    }

    private void markFrontRectDirtyLocked(int x0, int y0, int x1, int y1) {
        int cx0 = Math.max(0, x0);
        int cy0 = Math.max(0, y0);
        int cx1 = Math.min(width, x1);
        int cy1 = Math.min(height, y1);
        if (cx0 >= cx1 || cy0 >= cy1) {
            return;
        }
        int tx0 = cx0 >>> 5;
        int tx1 = (cx1 - 1) >>> 5;
        int ty0 = cy0 >>> 5;
        int ty1 = (cy1 - 1) >>> 5;
        for (int ty = ty0; ty <= ty1; ty++) {
            int rowBase = ty * tilesX;
            for (int tx = tx0; tx <= tx1; tx++) {
                int idx = rowBase + tx;
                frontDirtyTiles[idx >>> 6] |= (1L << (idx & 63));
            }
        }
    }

    private static int blendPixel(int bgArgb, int fgArgb) {
        int a = (fgArgb >>> 24) & 0xFF;
        if (a == 0) {
            return bgArgb;
        }
        if (a == 255) {
            return 0xFF00_0000 | (fgArgb & 0x00FF_FFFF);
        }
        int invA = 255 - a;
        int r = (((fgArgb >>> 16) & 0xFF) * a + ((bgArgb >>> 16) & 0xFF) * invA + 127) / 255;
        int g = (((fgArgb >>> 8) & 0xFF) * a + ((bgArgb >>> 8) & 0xFF) * invA + 127) / 255;
        int b = ((fgArgb & 0xFF) * a + (bgArgb & 0xFF) * invA + 127) / 255;
        return 0xFF00_0000 | (r << 16) | (g << 8) | b;
    }

    /** Opcode 0x02: CLEAR(argb). */
    public synchronized void clear(int argb) {
        int val = 0xFF00_0000 | (argb & 0x00FF_FFFF);
        Arrays.fill(backBuffer, val);
        int fullWords = totalTiles >>> 6;
        for (int i = 0; i < fullWords; i++) {
            backDirtyTiles[i] = -1L;
        }
        int rem = totalTiles & 63;
        if (rem > 0 && fullWords < backDirtyTiles.length) {
            backDirtyTiles[fullWords] = (1L << rem) - 1L;
        }
        totalDrawOps++;
    }

    /** Opcode 0x03: FILL_RECT(x, y, w, h, argb, alphaBlend). */
    public synchronized void fillRect(int x, int y, int w, int h, int argb, boolean alphaBlend) {
        if (w <= 0 || h <= 0) {
            return;
        }
        int x0 = Math.max(0, x);
        int y0 = Math.max(0, y);
        int x1 = Math.min(width, (int) Math.min((long) width, (long) x + (long) w));
        int y1 = Math.min(height, (int) Math.min((long) height, (long) y + (long) h));
        if (x0 >= x1 || y0 >= y1) {
            return;
        }
        if (!alphaBlend || ((argb >>> 24) & 0xFF) == 255) {
            int opaque = 0xFF00_0000 | (argb & 0x00FF_FFFF);
            for (int row = y0; row < y1; row++) {
                int base = row * width;
                Arrays.fill(backBuffer, base + x0, base + x1, opaque);
            }
            markBackRectDirtyLocked(x0, y0, x1, y1);
        } else {
            int a = (argb >>> 24) & 0xFF;
            if (a == 0) {
                totalDrawOps++;
                return;
            }
            for (int row = y0; row < y1; row++) {
                int base = row * width;
                for (int col = x0; col < x1; col++) {
                    backBuffer[base + col] = blendPixel(backBuffer[base + col], argb);
                }
            }
            markBackRectDirtyLocked(x0, y0, x1, y1);
        }
        totalDrawOps++;
    }

    /** Opcode 0x04: COPY_RECT(srcX, srcY, dstX, dstY, w, h). */
    public synchronized void copyRect(int srcX, int srcY, int dstX, int dstY, int w, int h) {
        if (w <= 0 || h <= 0 || (srcX == dstX && srcY == dstY)) {
            return;
        }
        long sx = srcX;
        long sy = srcY;
        long dx = dstX;
        long dy = dstY;
        long cw = w;
        long ch = h;
        if (sx < 0L) {
            cw += sx;
            dx -= sx;
            sx = 0L;
        }
        if (sy < 0L) {
            ch += sy;
            dy -= sy;
            sy = 0L;
        }
        if (dx < 0L) {
            cw += dx;
            sx -= dx;
            dx = 0L;
        }
        if (dy < 0L) {
            ch += dy;
            sy -= dy;
            dy = 0L;
        }
        if (sx >= (long) width || sy >= (long) height || dx >= (long) width || dy >= (long) height) {
            return;
        }
        cw = Math.min(cw, Math.min((long) width - sx, (long) width - dx));
        ch = Math.min(ch, Math.min((long) height - sy, (long) height - dy));
        if (cw <= 0L || ch <= 0L) {
            return;
        }
        int isx = (int) sx;
        int isy = (int) sy;
        int idx = (int) dx;
        int idy = (int) dy;
        int icw = (int) cw;
        int ich = (int) ch;
        if (idy > isy) {
            for (int r = ich - 1; r >= 0; r--) {
                System.arraycopy(backBuffer, (isy + r) * width + isx, backBuffer, (idy + r) * width + idx, icw);
            }
        } else {
            for (int r = 0; r < ich; r++) {
                System.arraycopy(backBuffer, (isy + r) * width + isx, backBuffer, (idy + r) * width + idx, icw);
            }
        }
        markBackRectDirtyLocked(idx, idy, idx + icw, idy + ich);
        totalDrawOps++;
    }

    /** Opcode 0x05: DRAW_LINE(x0, y0, x1, y1, argb, alphaBlend). */
    public synchronized void drawLine(int x0, int y0, int x1, int y1, int argb, boolean alphaBlend) {
        int a = alphaBlend ? ((argb >>> 24) & 0xFF) : 255;
        if (a == 0) {
            totalDrawOps++;
            return;
        }
        int opaque = 0xFF00_0000 | (argb & 0x00FF_FFFF);
        int dx = Math.abs(x1 - x0);
        int dy = -Math.abs(y1 - y0);
        int sx = x0 < x1 ? 1 : -1;
        int sy = y0 < y1 ? 1 : -1;
        int err = dx + dy;
        int cx = x0;
        int cy = y0;
        int maxSteps = Math.max(width, height) * 4 + 16;
        for (int step = 0; step < maxSteps; step++) {
            if (cx >= 0 && cx < width && cy >= 0 && cy < height) {
                int idx = cy * width + cx;
                backBuffer[idx] = (a == 255) ? opaque : blendPixel(backBuffer[idx], argb);
                markBackTileDirtyLocked(cx >>> 5, cy >>> 5);
            }
            if (cx == x1 && cy == y1) {
                break;
            }
            int e2 = err << 1;
            if (e2 >= dy) {
                if (cx == x1) {
                    break;
                }
                err += dy;
                cx += sx;
            }
            if (e2 <= dx) {
                if (cy == y1) {
                    break;
                }
                err += dx;
                cy += sy;
            }
        }
        totalDrawOps++;
    }

    /** Opcode 0x06: BLIT_RGBA(dstX, dstY, w, h, strideBytes, format, srcBytes, srcOff, srcLen). */
    public synchronized int blitPixels(int dstX, int dstY, int w, int h, int strideBytes, int format, byte[] src,
        int srcOff, int srcLen) {
        if (w <= 0 || h <= 0 || src == null || srcOff < 0 || srcLen < 0 || srcOff > src.length - srcLen) {
            return ERR_BAD_PAYLOAD;
        }
        int bpp = bytesPerPixelForFormat(format);
        if (bpp <= 0) {
            return ERR_BAD_PAYLOAD;
        }
        long minStride = (long) w * (long) bpp;
        long rowStrideL = (strideBytes <= 0) ? minStride : (long) strideBytes;
        if (rowStrideL < minStride || rowStrideL > (long) Integer.MAX_VALUE) {
            return ERR_BAD_PAYLOAD;
        }
        int rowStride = (int) rowStrideL;
        long requiredBytes = (long) (h - 1) * rowStrideL + minStride;
        if (requiredBytes <= 0L || requiredBytes > (long) srcLen) {
            return ERR_BAD_PAYLOAD;
        }

        int x0 = Math.max(0, dstX);
        int y0 = Math.max(0, dstY);
        int x1 = Math.min(width, (int) Math.min((long) width, (long) dstX + (long) w));
        int y1 = Math.min(height, (int) Math.min((long) height, (long) dstY + (long) h));
        if (x0 >= x1 || y0 >= y1) {
            totalDrawOps++;
            return ERR_OK;
        }

        for (int dy = y0; dy < y1; dy++) {
            int sy = dy - dstY;
            int srcRowBase = srcOff + sy * rowStride;
            int dstRowBase = dy * width;
            for (int dx = x0; dx < x1; dx++) {
                int sx = dx - dstX;
                int pOff = srcRowBase + sx * bpp;
                int dstIdx = dstRowBase + dx;
                switch (format) {
                    case FMT_XRGB8888: {
                        int b = src[pOff] & 0xFF;
                        int g = src[pOff + 1] & 0xFF;
                        int r = src[pOff + 2] & 0xFF;
                        backBuffer[dstIdx] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                        break;
                    }
                    case FMT_ARGB8888: {
                        int b = src[pOff] & 0xFF;
                        int g = src[pOff + 1] & 0xFF;
                        int r = src[pOff + 2] & 0xFF;
                        int a = src[pOff + 3] & 0xFF;
                        backBuffer[dstIdx] = blendPixel(backBuffer[dstIdx], (a << 24) | (r << 16) | (g << 8) | b);
                        break;
                    }
                    case FMT_RGBA8888: {
                        int r = src[pOff] & 0xFF;
                        int g = src[pOff + 1] & 0xFF;
                        int b = src[pOff + 2] & 0xFF;
                        int a = src[pOff + 3] & 0xFF;
                        backBuffer[dstIdx] = blendPixel(backBuffer[dstIdx], (a << 24) | (r << 16) | (g << 8) | b);
                        break;
                    }
                    case FMT_RGBX8888: {
                        int r = src[pOff] & 0xFF;
                        int g = src[pOff + 1] & 0xFF;
                        int b = src[pOff + 2] & 0xFF;
                        backBuffer[dstIdx] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                        break;
                    }
                    case FMT_RGB565: {
                        int v = (src[pOff] & 0xFF) | ((src[pOff + 1] & 0xFF) << 8);
                        int r5 = (v >>> 11) & 0x1F;
                        int g6 = (v >>> 5) & 0x3F;
                        int b5 = v & 0x1F;
                        int r = (r5 << 3) | (r5 >>> 2);
                        int g = (g6 << 2) | (g6 >>> 4);
                        int b = (b5 << 3) | (b5 >>> 2);
                        backBuffer[dstIdx] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                        break;
                    }
                    case FMT_RGB24: {
                        int r = src[pOff] & 0xFF;
                        int g = src[pOff + 1] & 0xFF;
                        int b = src[pOff + 2] & 0xFF;
                        backBuffer[dstIdx] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
                        break;
                    }
                    default:
                        return ERR_BAD_PAYLOAD;
                }
            }
        }
        markBackRectDirtyLocked(x0, y0, x1, y1);
        totalDrawOps++;
        return ERR_OK;
    }

    public static int bytesPerPixelForFormat(int format) {
        switch (format) {
            case FMT_XRGB8888:
            case FMT_ARGB8888:
            case FMT_RGBA8888:
            case FMT_RGBX8888:
                return 4;
            case FMT_RGB565:
                return 2;
            case FMT_RGB24:
                return 3;
            default:
                return -1;
        }
    }

    /** Opcode 0x07: DRAW_TEXT(x, y, fgRgb, bgArgb, scale, text). */
    public synchronized void drawText(int x, int y, int fgRgb, int bgArgb, int scale, String text) {
        if (text == null || text.isEmpty()) {
            return;
        }
        int sc = Math.max(1, Math.min(4, scale));
        int fgOpaque = 0xFF00_0000 | (fgRgb & 0x00FF_FFFF);
        int bgAlpha = (bgArgb >>> 24) & 0xFF;
        int bgOpaque = 0xFF00_0000 | (bgArgb & 0x00FF_FFFF);
        int charW = BitmapFont8x16.GLYPH_WIDTH * sc;
        int charH = BitmapFont8x16.GLYPH_HEIGHT * sc;
        byte[] glyph = new byte[BitmapFont8x16.GLYPH_HEIGHT];

        int minDx = Integer.MAX_VALUE;
        int minDy = Integer.MAX_VALUE;
        int maxDx = Integer.MIN_VALUE;
        int maxDy = Integer.MIN_VALUE;

        int curX = x;
        int curY = y;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char ch = text.charAt(i);
            if (ch == '\n') {
                curX = x;
                curY += charH;
                continue;
            }
            if (ch == '\r') {
                continue;
            }
            if (curX < width && curY < height && curX + charW > 0 && curY + charH > 0) {
                BitmapFont8x16.getGlyph(ch, glyph);
                for (int gr = 0; gr < BitmapFont8x16.GLYPH_HEIGHT; gr++) {
                    int rowBits = glyph[gr] & 0xFF;
                    int py0 = curY + gr * sc;
                    for (int sy = 0; sy < sc; sy++) {
                        int py = py0 + sy;
                        if (py < 0 || py >= height) {
                            continue;
                        }
                        int dstRow = py * width;
                        for (int gc = 0; gc < BitmapFont8x16.GLYPH_WIDTH; gc++) {
                            boolean lit = (rowBits & (0x80 >>> gc)) != 0;
                            if (!lit && bgAlpha == 0) {
                                continue;
                            }
                            int px0 = curX + gc * sc;
                            for (int sx = 0; sx < sc; sx++) {
                                int px = px0 + sx;
                                if (px < 0 || px >= width) {
                                    continue;
                                }
                                int idx = dstRow + px;
                                if (lit) {
                                    backBuffer[idx] = fgOpaque;
                                } else if (bgAlpha == 255) {
                                    backBuffer[idx] = bgOpaque;
                                } else {
                                    backBuffer[idx] = blendPixel(backBuffer[idx], bgArgb);
                                }
                                if (px < minDx) minDx = px;
                                if (px + 1 > maxDx) maxDx = px + 1;
                                if (py < minDy) minDy = py;
                                if (py + 1 > maxDy) maxDy = py + 1;
                            }
                        }
                    }
                }
            }
            curX += charW;
        }
        if (minDx < maxDx && minDy < maxDy) {
            markBackRectDirtyLocked(minDx, minDy, maxDx, maxDy);
        }
        totalDrawOps++;
    }

    public void setPresentListener(PresentListener listener) {
        this.presentListener = listener;
    }

    /**
     * Immediately publishes the current tear-free front buffer (with cursor overlay if visible) to
     * the registered {@link PresentListener}, if any.
     */
    public synchronized void publishCurrentFrameToListener() {
        if (hasPresentedFrame && frontBuffer != null && width > 0 && height > 0) {
            notifyPresentListenerLocked(0, height - 1);
        }
    }

    private int[] prepareFrontOutputLocked() {
        boolean curVis = this.cursorVisible && this.cursorPixels != null && this.cursorW > 0 && this.cursorH > 0;
        if (!curVis) {
            return frontBuffer;
        }
        int len = width * height;
        if (presentedOutputScratch == null || presentedOutputScratch.length != len) {
            presentedOutputScratch = new int[len];
        }
        System.arraycopy(frontBuffer, 0, presentedOutputScratch, 0, len);
        compositeCursorOntoBuffer(presentedOutputScratch, width, height, 0, 0, cursorX - cursorHotX, cursorY - cursorHotY);
        return presentedOutputScratch;
    }

    private void notifyPresentListenerLocked(int dirtyMinY, int dirtyMaxY) {
        PresentListener listener = this.presentListener;
        if (listener == null || !hasPresentedFrame || frontBuffer == null || width <= 0 || height <= 0) {
            return;
        }
        int minY = Math.max(0, Math.min(height - 1, dirtyMinY));
        int maxY = Math.max(minY, Math.min(height - 1, dirtyMaxY));
        int[] out = prepareFrontOutputLocked();
        listener.onFramePresented(out, width, height, minY, maxY);
    }

    /** Opcode 0x08: SET_CURSOR(visible, x, y, w, h, hotX, hotY, argbPixels). */
    public synchronized int setCursor(boolean visible, int x, int y, int w, int h, int hotX, int hotY,
        int[] argbPixels) {
        if (w < 0 || h < 0 || w > MAX_CURSOR_SIZE || h > MAX_CURSOR_SIZE) {
            return ERR_OUT_OF_RANGE;
        }
        if (w > 0 && h > 0 && (argbPixels == null || argbPixels.length < w * h)) {
            return ERR_BAD_PAYLOAD;
        }
        int dirtyMinY = Integer.MAX_VALUE;
        int dirtyMaxY = -1;
        if (hasPresentedFrame && cursorVisible && cursorW > 0 && cursorH > 0) {
            int ox = cursorX - cursorHotX;
            int oy = cursorY - cursorHotY;
            markFrontRectDirtyLocked(ox, oy, ox + cursorW, oy + cursorH);
            dirtyMinY = Math.min(dirtyMinY, oy);
            dirtyMaxY = Math.max(dirtyMaxY, oy + cursorH - 1);
        }
        this.cursorVisible = visible;
        this.cursorX = x;
        this.cursorY = y;
        this.cursorHotX = hotX;
        this.cursorHotY = hotY;
        if (w > 0 && h > 0) {
            this.cursorW = w;
            this.cursorH = h;
            this.cursorPixels = Arrays.copyOf(argbPixels, w * h);
        }
        if (hasPresentedFrame && cursorVisible && cursorW > 0 && cursorH > 0) {
            int nx = cursorX - cursorHotX;
            int ny = cursorY - cursorHotY;
            markFrontRectDirtyLocked(nx, ny, nx + cursorW, ny + cursorH);
            dirtyMinY = Math.min(dirtyMinY, ny);
            dirtyMaxY = Math.max(dirtyMaxY, ny + cursorH - 1);
        }
        if (hasPresentedFrame && dirtyMinY <= dirtyMaxY) {
            notifyPresentListenerLocked(dirtyMinY, dirtyMaxY);
        }
        return ERR_OK;
    }

    /**
     * Opcode 0x09: PRESENT(vsync). Atomically diffs dirty back-buffer tiles against the front
     * buffer using 64-bit tile hashes, copies only modified tiles into {@code frontBuffer}, marks
     * them dirty for the T4 display sync, increments {@code frameCount}, and raises PLIC IRQ 15
     * when enabled.
     */
    public synchronized PresentResult present(boolean vsync) {
        if (!hardwareEnabled) {
            return new PresentResult(frameCount, 0, 0);
        }
        int flipped = 0;
        int skipped = 0;
        int txCount = this.tilesX;
        int total = this.totalTiles;
        boolean firstFrame = !this.hasPresentedFrame;
        int dirtyMinY = firstFrame ? 0 : Integer.MAX_VALUE;
        int dirtyMaxY = firstFrame ? (this.height - 1) : -1;

        for (int wordIdx = 0; wordIdx < backDirtyTiles.length; wordIdx++) {
            long word = backDirtyTiles[wordIdx];
            if (word == 0L) {
                continue;
            }
            backDirtyTiles[wordIdx] = 0L;
            while (word != 0L) {
                int bit = Long.numberOfTrailingZeros(word);
                word &= word - 1L;
                int tileIdx = (wordIdx << 6) + bit;
                if (tileIdx >= total) {
                    break;
                }
                int ty = tileIdx / txCount;
                int tx = tileIdx - ty * txCount;
                long backHash = computeBackTileHashLocked(tx, ty);
                if (!firstFrame && frontTileHashValid[tileIdx]
                    && frontTileHashes[tileIdx] == backHash
                    && tileBackEqualsFrontLocked(tx, ty)) {
                    skipped++;
                    continue;
                }
                copyBackTileToFrontLocked(tx, ty);
                frontTileHashes[tileIdx] = backHash;
                frontTileHashValid[tileIdx] = true;
                frontDirtyTiles[wordIdx] |= (1L << bit);
                int py0 = ty << 5;
                int py1 = Math.min(this.height - 1, py0 + TILE_SIZE - 1);
                if (py0 < dirtyMinY) {
                    dirtyMinY = py0;
                }
                if (py1 > dirtyMaxY) {
                    dirtyMaxY = py1;
                }
                flipped++;
            }
        }

        if (firstFrame) {
            // Ensure entire initial front frame is synced cleanly to T4 Screen.
            frontFullDirty = true;
        }
        if (cursorVisible && cursorW > 0 && cursorH > 0) {
            int cx = cursorX - cursorHotX;
            int cy = cursorY - cursorHotY;
            markFrontRectDirtyLocked(cx, cy, cx + cursorW, cy + cursorH);
            if (cy < dirtyMinY) {
                dirtyMinY = cy;
            }
            if (cy + cursorH - 1 > dirtyMaxY) {
                dirtyMaxY = cy + cursorH - 1;
            }
        }

        this.hasPresentedFrame = true;
        this.frameCount++;
        this.lastPresentDirtyTiles = flipped;
        this.lastPresentSkippedTiles = skipped;
        this.totalTilesFlipped += flipped;
        this.totalTilesSkipped += skipped;

        if (dirtyMinY <= dirtyMaxY) {
            notifyPresentListenerLocked(dirtyMinY, dirtyMaxY);
        }

        if ((this.irqEnable & IRQ_PRESENT_DONE) != 0) {
            this.irqStatus |= IRQ_PRESENT_DONE;
            updateIrqLocked();
        }
        return new PresentResult(this.frameCount, flipped, skipped);
    }

    private long computeBackTileHashLocked(int tx, int ty) {
        int px = tx << 5;
        int py = ty << 5;
        int tw = Math.min(TILE_SIZE, width - px);
        int th = Math.min(TILE_SIZE, height - py);
        long h = 0xCBF2_9CE4_8422_2325L ^ ((long) tw << 32) ^ (long) th;
        for (int r = 0; r < th; r++) {
            int rowBase = (py + r) * width + px;
            for (int c = 0; c < tw; c++) {
                h ^= (backBuffer[rowBase + c] & 0x00FF_FFFFL);
                h *= 0x100_0000_01B3L;
            }
        }
        return h;
    }

    private boolean tileBackEqualsFrontLocked(int tx, int ty) {
        int px = tx << 5;
        int py = ty << 5;
        int tw = Math.min(TILE_SIZE, width - px);
        int th = Math.min(TILE_SIZE, height - py);
        for (int r = 0; r < th; r++) {
            int rowBase = (py + r) * width + px;
            for (int c = 0; c < tw; c++) {
                if (backBuffer[rowBase + c] != frontBuffer[rowBase + c]) {
                    return false;
                }
            }
        }
        return true;
    }

    private void copyBackTileToFrontLocked(int tx, int ty) {
        int px = tx << 5;
        int py = ty << 5;
        int tw = Math.min(TILE_SIZE, width - px);
        int th = Math.min(TILE_SIZE, height - py);
        for (int r = 0; r < th; r++) {
            int rowBase = (py + r) * width + px;
            System.arraycopy(backBuffer, rowBase, frontBuffer, rowBase, tw);
        }
    }

    // -------------------------------------------------------------------------
    // Host sync to ScreenT4Buffer (reads ONLY tear-free frontBuffer + cursor overlay)
    // -------------------------------------------------------------------------

    public synchronized int syncDirtyTo(ScreenT4Buffer target, boolean forceFull) {
        if (target == null || !hasPresentedFrame) {
            return 0;
        }
        boolean doFull = forceFull || frontFullDirty;
        if (!doFull && !hasFrontDirtyTiles()) {
            return 0;
        }

        int[] src = prepareFrontOutputLocked();
        int dstW = target.getWidth();
        int dstH = target.getHeight();
        boolean exactMatch = (dstW == width && dstH == height);

        if (!exactMatch) {
            frontFullDirty = false;
            Arrays.fill(frontDirtyTiles, 0L);
            target.blitScaledXrgb32(src, width, height, 0, 0, width, height);
            return target.getTotalTiles();
        }

        int copied = target
            .commitTilesFromXrgb32Bits(src, width, height, frontDirtyTiles, tilesX, tilesY, doFull);
        Arrays.fill(frontDirtyTiles, 0L);
        frontFullDirty = false;
        return copied;
    }

    /**
     * Non-destructive multi-target fan-out variant of {@link #syncDirtyTo(ScreenT4Buffer, boolean)}.
     * Prepares the composited front buffer once, commits dirty tiles (or full catch-up for targets
     * with {@code forceFullPerTarget[i] == true}) into every non-null target, and clears producer
     * dirty tracking once at the end so primary and mirrored displays stay 100% in sync without
     * starving secondary targets or forcing full-frame repaints on already-synced targets.
     */
    public synchronized int syncDirtyTo(ScreenT4Buffer[] targets, boolean[] forceFullPerTarget) {
        if (targets == null || targets.length == 0 || !hasPresentedFrame) {
            return 0;
        }
        boolean producerDirty = frontFullDirty || hasFrontDirtyTiles();
        boolean anyForceFull = false;
        if (forceFullPerTarget != null) {
            int limit = Math.min(targets.length, forceFullPerTarget.length);
            for (int i = 0; i < limit; i++) {
                if (targets[i] != null && forceFullPerTarget[i]) {
                    anyForceFull = true;
                    break;
                }
            }
        }
        if (!producerDirty && !anyForceFull) {
            return 0;
        }

        int[] src = prepareFrontOutputLocked();
        int maxCopied = 0;
        boolean syncedAny = false;
        for (int i = 0; i < targets.length; i++) {
            ScreenT4Buffer target = targets[i];
            if (target == null) {
                continue;
            }
            boolean targetForce = (forceFullPerTarget != null && i < forceFullPerTarget.length)
                && forceFullPerTarget[i];
            boolean doFull = targetForce || frontFullDirty;
            if (!doFull && !producerDirty) {
                continue;
            }
            syncedAny = true;
            int copied;
            int dstW = target.getWidth();
            int dstH = target.getHeight();
            if (dstW != width || dstH != height) {
                target.blitScaledXrgb32(src, width, height, 0, 0, width, height);
                copied = target.getTotalTiles();
            } else {
                copied = target
                    .commitTilesFromXrgb32Bits(src, width, height, frontDirtyTiles, tilesX, tilesY, doFull);
            }
            if (copied > maxCopied) {
                maxCopied = copied;
            }
        }
        if (syncedAny && producerDirty) {
            Arrays.fill(frontDirtyTiles, 0L);
            frontFullDirty = false;
        }
        return maxCopied;
    }

    private void compositeCursorOntoBuffer(int[] dst, int dstW, int dstH, int originX, int originY, int curDrawX,
        int curDrawY) {
        int[] cur = this.cursorPixels;
        if (cur == null || cursorW <= 0 || cursorH <= 0) {
            return;
        }
        int x0 = Math.max(originX, curDrawX);
        int y0 = Math.max(originY, curDrawY);
        int x1 = Math.min(originX + dstW, curDrawX + cursorW);
        int y1 = Math.min(originY + dstH, curDrawY + cursorH);
        if (x0 >= x1 || y0 >= y1) {
            return;
        }
        for (int sy = y0; sy < y1; sy++) {
            int cy = sy - curDrawY;
            int dy = sy - originY;
            int cRow = cy * cursorW;
            int dRow = dy * dstW;
            for (int sx = x0; sx < x1; sx++) {
                int argb = cur[cRow + (sx - curDrawX)];
                int a = (argb >>> 24) & 0xFF;
                if (a == 0) {
                    continue;
                }
                int dIdx = dRow + (sx - originX);
                dst[dIdx] = (a == 255) ? (0xFF00_0000 | (argb & 0x00FF_FFFF)) : blendPixel(dst[dIdx], argb);
            }
        }
    }

    // -------------------------------------------------------------------------
    // MMIO Register Interface (0x1000_E000, PLIC IRQ 15)
    // -------------------------------------------------------------------------

    private void updateIrqLocked() {
        if (plic != null) {
            plic.setIrqLevel(IRQ_NUM, irqStatus != 0);
        }
    }

    private int executeMmioCommandLocked(int opcode) {
        switch (opcode) {
            case OP_GET_INFO:
                args[0] = width;
                args[1] = height;
                args[2] = CAPS_ALL;
                args[3] = (int) frameCount;
                args[4] = (int) (frameCount >>> 32);
                args[5] = turboMode ? 1 : 0;
                return ERR_OK;
            case OP_CLEAR:
                clear(args[0]);
                return ERR_OK;
            case OP_FILL_RECT:
                fillRect(args[0], args[1], args[2], args[3], args[4], args[5] != 0);
                return ERR_OK;
            case OP_COPY_RECT:
                copyRect(args[0], args[1], args[2], args[3], args[4], args[5]);
                return ERR_OK;
            case OP_DRAW_LINE:
                drawLine(args[0], args[1], args[2], args[3], args[4], args[5] != 0);
                return ERR_OK;
            case OP_BLIT_RGBA:
                return executeMmioDmaBlitLocked();
            case OP_DRAW_TEXT:
                return executeMmioDmaTextLocked();
            case OP_SET_CURSOR:
                return executeMmioCursorLocked();
            case OP_PRESENT:
                present(args[0] != 0);
                return ERR_OK;
            default:
                return ERR_INVALID_OP;
        }
    }

    private int executeMmioDmaBlitLocked() {
        if (ram == null) {
            return ERR_DMA_FAULT;
        }
        int dstX = args[0];
        int dstY = args[1];
        int w = args[2];
        int h = args[3];
        int stride = args[4];
        int format = args[5];
        int bpp = bytesPerPixelForFormat(format);
        if (w <= 0 || h <= 0 || bpp <= 0) {
            return ERR_BAD_PAYLOAD;
        }
        long minStride = (long) w * (long) bpp;
        long rowStrideL = (stride <= 0) ? minStride : (long) stride;
        if (rowStrideL < minStride || rowStrideL > (long) Integer.MAX_VALUE) {
            return ERR_BAD_PAYLOAD;
        }
        int rowStride = (int) rowStrideL;
        long totalBytes = (long) (h - 1) * rowStrideL + minStride;
        if (totalBytes <= 0L || totalBytes > (long) MAX_PAYLOAD_BYTES) {
            return ERR_TOO_LARGE;
        }
        int len = (int) totalBytes;
        if (dmaScratch.length < len) {
            dmaScratch = new byte[len];
        }
        try {
            ram.readBytes(dmaAddr, dmaScratch, 0, len);
        } catch (TrapException e) {
            return ERR_DMA_FAULT;
        }
        return blitPixels(dstX, dstY, w, h, rowStride, format, dmaScratch, 0, len);
    }

    private int executeMmioDmaTextLocked() {
        if (ram == null) {
            return ERR_DMA_FAULT;
        }
        int x = args[0];
        int y = args[1];
        int fgRgb = args[2];
        int bgArgb = args[3];
        int scale = args[4];
        int textLen = args[5];
        if (textLen <= 0 || textLen > MAX_TEXT_BYTES) {
            return ERR_BAD_PAYLOAD;
        }
        if (dmaScratch.length < textLen) {
            dmaScratch = new byte[textLen];
        }
        try {
            ram.readBytes(dmaAddr, dmaScratch, 0, textLen);
        } catch (TrapException e) {
            return ERR_DMA_FAULT;
        }
        String text = new String(dmaScratch, 0, textLen, StandardCharsets.UTF_8);
        drawText(x, y, fgRgb, bgArgb, scale, text);
        return ERR_OK;
    }

    private int executeMmioCursorLocked() {
        boolean vis = args[0] != 0;
        int cx = args[1];
        int cy = args[2];
        int cw = args[3];
        int ch = args[4];
        int hx = args[5];
        int hy = args[6];
        int[] pix = null;
        if (cw > 0 && ch > 0) {
            if (cw > MAX_CURSOR_SIZE || ch > MAX_CURSOR_SIZE) {
                return ERR_OUT_OF_RANGE;
            }
            if (ram == null) {
                return ERR_DMA_FAULT;
            }
            int byteLen = cw * ch * 4;
            if (dmaScratch.length < byteLen) {
                dmaScratch = new byte[byteLen];
            }
            try {
                ram.readBytes(dmaAddr, dmaScratch, 0, byteLen);
            } catch (TrapException e) {
                return ERR_DMA_FAULT;
            }
            pix = new int[cw * ch];
            for (int i = 0; i < pix.length; i++) {
                int o = i * 4;
                pix[i] = (dmaScratch[o] & 0xFF) | ((dmaScratch[o + 1] & 0xFF) << 8)
                    | ((dmaScratch[o + 2] & 0xFF) << 16)
                    | ((dmaScratch[o + 3] & 0xFF) << 24);
            }
        }
        return setCursor(vis, cx, cy, cw, ch, hx, hy, pix);
    }

    @Override
    public synchronized int read8(long offset) {
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 3L) * 8L);
        return (word >>> shift) & 0xFF;
    }

    @Override
    public synchronized int read16(long offset) {
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 2L) * 8L);
        return (word >>> shift) & 0xFFFF;
    }

    @Override
    public synchronized int read32(long offset) {
        if (!hardwareEnabled) {
            return 0;
        }
        if (offset == REG_MAGIC) {
            return MAGIC_OCG1;
        }
        if (offset == REG_VERSION) {
            return (PROTOCOL_VERSION << 16);
        }
        if (offset == REG_CAPS) {
            return CAPS_ALL;
        }
        if (offset == REG_STATUS) {
            int st = STATUS_READY;
            if (hasPresentedFrame) st |= STATUS_ACTIVE;
            if (turboMode) st |= STATUS_TURBO;
            if (cursorVisible) st |= STATUS_CURSOR_VISIBLE;
            if (irqStatus != 0) st |= STATUS_IRQ_PENDING;
            return st;
        }
        if (offset == REG_WIDTH) {
            return width;
        }
        if (offset == REG_HEIGHT) {
            return height;
        }
        if (offset == REG_FRAME_LO) {
            return (int) frameCount;
        }
        if (offset == REG_FRAME_HI) {
            return (int) (frameCount >>> 32);
        }
        if (offset == REG_IRQ_ENABLE) {
            return irqEnable;
        }
        if (offset == REG_IRQ_STATUS) {
            return irqStatus;
        }
        if (offset == REG_LAST_ERROR) {
            return lastError;
        }
        if (offset == REG_LAST_DIRTY_TILES) {
            return lastPresentDirtyTiles;
        }
        if (offset >= REG_ARG0 && offset <= REG_ARG7 && (offset & 3L) == 0L) {
            return args[(int) ((offset - REG_ARG0) >>> 2)];
        }
        if (offset == REG_DMA_ADDR_LO) {
            return (int) dmaAddr;
        }
        if (offset == REG_DMA_ADDR_HI) {
            return (int) (dmaAddr >>> 32);
        }
        if (offset == REG_TILES_SKIPPED) {
            return (int) totalTilesSkipped;
        }
        return 0;
    }

    @Override
    public synchronized long read64(long offset) {
        long lo = read32(offset) & 0xFFFF_FFFFL;
        long hi = read32(offset + 4L) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    @Override
    public synchronized void write8(long offset, int value) {
        write32(offset & ~3L, value & 0xFF);
    }

    @Override
    public synchronized void write16(long offset, int value) {
        write32(offset & ~3L, value & 0xFFFF);
    }

    @Override
    public synchronized void write32(long offset, int value) {
        if (!hardwareEnabled) {
            lastError = ERR_INVALID_OP;
            return;
        }
        if (offset == REG_IRQ_ENABLE) {
            irqEnable = value & IRQ_PRESENT_DONE;
            return;
        }
        if (offset == REG_IRQ_STATUS) {
            irqStatus &= ~value;
            updateIrqLocked();
            return;
        }
        if (offset >= REG_ARG0 && offset <= REG_ARG7 && (offset & 3L) == 0L) {
            args[(int) ((offset - REG_ARG0) >>> 2)] = value;
            return;
        }
        if (offset == REG_DMA_ADDR_LO) {
            dmaAddr = (dmaAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            return;
        }
        if (offset == REG_DMA_ADDR_HI) {
            dmaAddr = (dmaAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            return;
        }
        if (offset == REG_CMD) {
            lastError = executeMmioCommandLocked(value);
        }
    }

    @Override
    public synchronized void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    // -------------------------------------------------------------------------
    // Reset & Optional Backward-Compatible NBT Persistence
    // -------------------------------------------------------------------------

    @Override
    public synchronized void reset() {
        Arrays.fill(backBuffer, 0xFF00_0000);
        Arrays.fill(frontBuffer, 0xFF00_0000);
        Arrays.fill(backDirtyTiles, 0L);
        Arrays.fill(frontDirtyTiles, 0L);
        Arrays.fill(frontTileHashes, 0L);
        Arrays.fill(frontTileHashValid, false);
        frontFullDirty = false;
        frameCount = 0L;
        totalDrawOps = 0L;
        totalTilesFlipped = 0L;
        totalTilesSkipped = 0L;
        lastPresentDirtyTiles = 0;
        lastPresentSkippedTiles = 0;
        hasPresentedFrame = false;
        cursorVisible = false;
        cursorX = 0;
        cursorY = 0;
        cursorW = 0;
        cursorH = 0;
        cursorHotX = 0;
        cursorHotY = 0;
        cursorPixels = null;
        irqEnable = 0;
        irqStatus = 0;
        lastError = ERR_OK;
        Arrays.fill(args, 0);
        dmaAddr = 0L;
        updateIrqLocked();
    }

    /**
     * Saves only compact metadata (registers, cursor, dimensions, flags) without embedding
     * compressed framebuffer pixel blobs in NBT; pair with {@link #exportSnapshotPixels()} /
     * {@link #importSnapshotPixels(byte[])} for external {@code .ocsnap} snapshots so large
     * detailed frames never drop pixels or bloat NBT.
     */
    public synchronized void saveMetadataOnly(NBTTagCompound nbt) {
        nbt.setInteger(NBT_WIDTH, width);
        nbt.setInteger(NBT_HEIGHT, height);
        nbt.setLong(NBT_FRAME_COUNT, frameCount);
        nbt.setBoolean(NBT_HAS_PRESENTED, hasPresentedFrame);
        nbt.setBoolean(NBT_TURBO, turboMode);
        nbt.setBoolean(NBT_HW_ENABLED, hardwareEnabled);
        nbt.setInteger(NBT_IRQ_ENABLE, irqEnable);
        nbt.setInteger(NBT_IRQ_STATUS, irqStatus);
        nbt.setInteger(NBT_LAST_ERR, lastError);
        nbt.setIntArray(NBT_ARGS, Arrays.copyOf(args, args.length));
        nbt.setLong(NBT_DMA_ADDR, dmaAddr);
        nbt.setBoolean(NBT_CUR_VIS, cursorVisible);
        nbt.setInteger(NBT_CUR_X, cursorX);
        nbt.setInteger(NBT_CUR_Y, cursorY);
        nbt.setInteger(NBT_CUR_W, cursorW);
        nbt.setInteger(NBT_CUR_H, cursorH);
        nbt.setInteger(NBT_CUR_HOT_X, cursorHotX);
        nbt.setInteger(NBT_CUR_HOT_Y, cursorHotY);
        if (cursorPixels != null && cursorW > 0 && cursorH > 0) {
            nbt.setIntArray(NBT_CUR_PIXELS, Arrays.copyOf(cursorPixels, cursorW * cursorH));
        }
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        saveMetadataOnly(nbt);
        if (hasPresentedFrame) {
            byte[] compressed = compressRgb24(frontBuffer, MAX_NBT_FRONT_ZLIB);
            if (compressed != null && compressed.length <= MAX_NBT_FRONT_ZLIB) {
                nbt.setByteArray(NBT_FRONT_ZLIB, compressed);
            }
        }
    }

    /**
     * Saves full state into an external-snapshot NBT tag using a large external compression cap
     * ({@value #MAX_EXTERNAL_FRONT_ZLIB} bytes) including {@code backBuffer} if modified since the
     * last {@link #present(boolean)}.
     */
    public synchronized void saveExternal(NBTTagCompound nbt) {
        saveMetadataOnly(nbt);
        if (hasPresentedFrame) {
            byte[] compressedFront = compressRgb24(frontBuffer, MAX_EXTERNAL_FRONT_ZLIB);
            if (compressedFront != null) {
                nbt.setByteArray(NBT_FRONT_ZLIB, compressedFront);
            }
        }
        if (hasBackDiffersFromFrontLocked()) {
            byte[] compressedBack = compressRgb24(backBuffer, MAX_EXTERNAL_FRONT_ZLIB);
            if (compressedBack != null) {
                nbt.setByteArray(NBT_BACK_ZLIB, compressedBack);
                nbt.setIntArray(NBT_BACK_DIRTY, packLongsToInts(backDirtyTiles));
            }
        }
    }

    private boolean hasBackDiffersFromFrontLocked() {
        if (!hasPresentedFrame && !hasBackDirtyTiles()) {
            return false;
        }
        return !Arrays.equals(backBuffer, frontBuffer);
    }

    /**
     * Exports full RGB24 {@code frontBuffer} (and {@code backBuffer} + dirty tile bitset when
     * differing from {@code frontBuffer}) for streaming inside an external {@code .ocsnap}
     * Deflate-compressed payload without any 256 KiB cap.
     */
    public synchronized byte[] exportSnapshotPixels() throws IOException {
        boolean saveFront = this.hasPresentedFrame;
        boolean saveBack = hasBackDiffersFromFrontLocked();
        int approx = 32 + (saveFront ? width * height * 3 : 0) + (saveBack ? width * height * 3 : 0);
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(approx, 65536));
        DataOutputStream dos = new DataOutputStream(baos);
        writeSnapshotPixels(dos);
        dos.flush();
        return baos.toByteArray();
    }

    /** Streams full RGB24 pixel buffers into an external {@code .ocsnap} payload stream. */
    public synchronized void writeSnapshotPixels(DataOutputStream dos) throws IOException {
        boolean saveFront = this.hasPresentedFrame;
        boolean saveBack = hasBackDiffersFromFrontLocked();
        dos.writeInt(SNAPSHOT_PIXELS_MAGIC);
        dos.writeInt(SNAPSHOT_PIXELS_VERSION);
        dos.writeInt(width);
        dos.writeInt(height);
        dos.writeBoolean(saveFront);
        dos.writeBoolean(saveBack);
        if (saveFront) {
            writeRgb24Stream(dos, frontBuffer, width, height);
        }
        if (saveBack) {
            writeRgb24Stream(dos, backBuffer, width, height);
            dos.writeInt(backDirtyTiles.length);
            for (int i = 0; i < backDirtyTiles.length; i++) {
                dos.writeLong(backDirtyTiles[i]);
            }
        }
    }

    /** Restores full RGB24 pixel buffers from an external {@code .ocsnap} payload blob. */
    public synchronized void importSnapshotPixels(byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            return;
        }
        readSnapshotPixels(new DataInputStream(new ByteArrayInputStream(data)));
    }

    /** Restores full RGB24 pixel buffers from an external {@code .ocsnap} payload stream. */
    public synchronized void readSnapshotPixels(DataInputStream dis) throws IOException {
        int magic = dis.readInt();
        int version = dis.readInt();
        if (magic != SNAPSHOT_PIXELS_MAGIC || version != SNAPSHOT_PIXELS_VERSION) {
            throw new IOException("Invalid GfxAccel snapshot pixel header");
        }
        int w = dis.readInt();
        int h = dis.readInt();
        boolean hasFront = dis.readBoolean();
        boolean hasBack = dis.readBoolean();
        if (!ScreenT4Buffer.isValidResolution(w, h)) {
            throw new IOException("Invalid GfxAccel snapshot pixel dimensions: " + w + "x" + h);
        }
        if (w != this.width || h != this.height) {
            allocateBuffersLocked(w, h);
        }
        if (hasFront) {
            readRgb24Stream(dis, frontBuffer, w, h);
            System.arraycopy(frontBuffer, 0, backBuffer, 0, frontBuffer.length);
            Arrays.fill(frontTileHashValid, false);
            this.hasPresentedFrame = true;
            this.frontFullDirty = true;
        }
        if (hasBack) {
            readRgb24Stream(dis, backBuffer, w, h);
            int words = dis.readInt();
            if (words < 0 || words > 4096) {
                throw new IOException("Invalid GfxAccel snapshot backDirty word count: " + words);
            }
            Arrays.fill(backDirtyTiles, 0L);
            for (int i = 0; i < words; i++) {
                long word = dis.readLong();
                if (i < backDirtyTiles.length) {
                    backDirtyTiles[i] = word;
                }
            }
        }
    }

    private static void writeRgb24Stream(DataOutputStream dos, int[] src, int w, int h) throws IOException {
        byte[] rowBuf = new byte[w * 3];
        for (int y = 0; y < h; y++) {
            int rowBase = y * w;
            for (int x = 0; x < w; x++) {
                int p = src[rowBase + x];
                int off = x * 3;
                rowBuf[off] = (byte) ((p >>> 16) & 0xFF);
                rowBuf[off + 1] = (byte) ((p >>> 8) & 0xFF);
                rowBuf[off + 2] = (byte) (p & 0xFF);
            }
            dos.write(rowBuf);
        }
    }

    private static void readRgb24Stream(DataInputStream dis, int[] dst, int w, int h) throws IOException {
        byte[] rowBuf = new byte[w * 3];
        for (int y = 0; y < h; y++) {
            dis.readFully(rowBuf);
            int rowBase = y * w;
            for (int x = 0; x < w; x++) {
                int off = x * 3;
                int r = rowBuf[off] & 0xFF;
                int g = rowBuf[off + 1] & 0xFF;
                int b = rowBuf[off + 2] & 0xFF;
                dst[rowBase + x] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
        }
    }

    private static int[] packLongsToInts(long[] words) {
        int[] out = new int[words.length * 2];
        for (int i = 0; i < words.length; i++) {
            out[i * 2] = (int) words[i];
            out[i * 2 + 1] = (int) (words[i] >>> 32);
        }
        return out;
    }

    private static void unpackIntsToLongs(int[] packed, long[] dst) {
        if (packed == null) {
            return;
        }
        int pairs = Math.min(dst.length, packed.length / 2);
        for (int i = 0; i < pairs; i++) {
            long lo = packed[i * 2] & 0xFFFF_FFFFL;
            long hi = packed[i * 2 + 1] & 0xFFFF_FFFFL;
            dst[i] = lo | (hi << 32);
        }
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        int w = nbt.hasKey(NBT_WIDTH) ? nbt.getInteger(NBT_WIDTH) : ScreenT4Buffer.DEFAULT_WIDTH;
        int h = nbt.hasKey(NBT_HEIGHT) ? nbt.getInteger(NBT_HEIGHT) : ScreenT4Buffer.DEFAULT_HEIGHT;
        allocateBuffersLocked(w, h);
        reset();
        frameCount = nbt.getLong(NBT_FRAME_COUNT);
        hasPresentedFrame = nbt.getBoolean(NBT_HAS_PRESENTED);
        if (nbt.hasKey(NBT_TURBO)) {
            turboMode = nbt.getBoolean(NBT_TURBO);
        }
        hardwareEnabled = !nbt.hasKey(NBT_HW_ENABLED) || nbt.getBoolean(NBT_HW_ENABLED);
        irqEnable = nbt.getInteger(NBT_IRQ_ENABLE) & IRQ_PRESENT_DONE;
        irqStatus = nbt.getInteger(NBT_IRQ_STATUS) & IRQ_PRESENT_DONE;
        lastError = nbt.getInteger(NBT_LAST_ERR);
        int[] savedArgs = nbt.getIntArray(NBT_ARGS);
        if (savedArgs != null) {
            System.arraycopy(savedArgs, 0, args, 0, Math.min(savedArgs.length, args.length));
        }
        dmaAddr = nbt.getLong(NBT_DMA_ADDR);
        cursorVisible = nbt.getBoolean(NBT_CUR_VIS);
        cursorX = nbt.getInteger(NBT_CUR_X);
        cursorY = nbt.getInteger(NBT_CUR_Y);
        cursorW = Math.max(0, Math.min(MAX_CURSOR_SIZE, nbt.getInteger(NBT_CUR_W)));
        cursorH = Math.max(0, Math.min(MAX_CURSOR_SIZE, nbt.getInteger(NBT_CUR_H)));
        cursorHotX = nbt.getInteger(NBT_CUR_HOT_X);
        cursorHotY = nbt.getInteger(NBT_CUR_HOT_Y);
        if (cursorW > 0 && cursorH > 0 && nbt.hasKey(NBT_CUR_PIXELS)) {
            int[] cp = nbt.getIntArray(NBT_CUR_PIXELS);
            if (cp != null && cp.length >= cursorW * cursorH) {
                cursorPixels = Arrays.copyOf(cp, cursorW * cursorH);
            } else {
                cursorVisible = false;
                cursorW = 0;
                cursorH = 0;
            }
        }
        if (hasPresentedFrame && nbt.hasKey(NBT_FRONT_ZLIB)) {
            if (decompressRgb24(nbt.getByteArray(NBT_FRONT_ZLIB), frontBuffer)) {
                System.arraycopy(frontBuffer, 0, backBuffer, 0, frontBuffer.length);
                frontFullDirty = true;
            }
        } else if (hasPresentedFrame) {
            frontFullDirty = true;
        }
        if (nbt.hasKey(NBT_BACK_ZLIB)) {
            if (decompressRgb24(nbt.getByteArray(NBT_BACK_ZLIB), backBuffer)) {
                if (nbt.hasKey(NBT_BACK_DIRTY)) {
                    unpackIntsToLongs(nbt.getIntArray(NBT_BACK_DIRTY), backDirtyTiles);
                }
            }
        }
        updateIrqLocked();
    }

    private static byte[] compressRgb24(int[] src, int maxCompressedBytes) {
        byte[] raw = new byte[src.length * 3];
        for (int i = 0; i < src.length; i++) {
            int p = src[i];
            int base = i * 3;
            raw[base] = (byte) ((p >>> 16) & 0xFF);
            raw[base + 1] = (byte) ((p >>> 8) & 0xFF);
            raw[base + 2] = (byte) (p & 0xFF);
        }
        Deflater def = new Deflater(Deflater.BEST_SPEED);
        try {
            def.setInput(raw);
            def.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(raw.length, 16384));
            byte[] buf = new byte[4096];
            while (!def.finished()) {
                int n = def.deflate(buf);
                if (n <= 0) {
                    break;
                }
                baos.write(buf, 0, n);
                if (baos.size() > maxCompressedBytes) {
                    return null;
                }
            }
            return baos.toByteArray();
        } finally {
            def.end();
        }
    }

    private static boolean decompressRgb24(byte[] compressed, int[] dst) {
        if (compressed == null || compressed.length == 0) {
            return false;
        }
        int expectedLen = dst.length * 3;
        byte[] raw = new byte[expectedLen];
        Inflater inf = new Inflater();
        try {
            inf.setInput(compressed);
            int total = 0;
            while (!inf.finished() && total < expectedLen) {
                int n = inf.inflate(raw, total, expectedLen - total);
                if (n <= 0) {
                    break;
                }
                total += n;
            }
            if (total != expectedLen) {
                return false;
            }
            for (int i = 0; i < dst.length; i++) {
                int base = i * 3;
                int r = raw[base] & 0xFF;
                int g = raw[base + 1] & 0xFF;
                int b = raw[base + 2] & 0xFF;
                dst[i] = 0xFF00_0000 | (r << 16) | (g << 8) | b;
            }
            return true;
        } catch (DataFormatException e) {
            return false;
        } finally {
            inf.end();
        }
    }
}
