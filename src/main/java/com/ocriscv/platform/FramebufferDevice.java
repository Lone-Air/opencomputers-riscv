package com.ocriscv.platform;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.display.ScreenT4Buffer;

/**
 * Linear 32bpp {@code x8r8g8b8} ({@code BGRX8888}) MMIO framebuffer device for Linux
 * {@code simple-framebuffer} / {@code simpledrm} and UEFI Graphics Output Protocol (GOP).
 *
 * <p>
 * Mapped at physical address {@code 0x50000000} (size 16 MiB, covering resolutions up to
 * {@code 1920x1200x4}) with zero conflict against CLINT, PLIC, UART, VirtIO-MMIO slots, or guest
 * RAM ({@code 0x80000000+}).
 *
 * <p>
 * Guest pixel writes mark {@code 32x32} dirty tiles lock-free via {@link AtomicLongArray},
 * allowing the host server tick to copy only modified tiles into a {@link ScreenT4Buffer}.
 */
public final class FramebufferDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x5000_0000L;
    public static final long MMIO_BASE = BASE_ADDR;
    public static final long MAX_SIZE = 0x0100_0000L; // 16 MiB (fits up to 1920x1200x4 = 9.2 MiB)

    public static final int DEFAULT_WIDTH = ScreenT4Buffer.DEFAULT_WIDTH;
    public static final int DEFAULT_HEIGHT = ScreenT4Buffer.DEFAULT_HEIGHT;
    public static final int MIN_WIDTH = ScreenT4Buffer.MIN_WIDTH;
    public static final int MIN_HEIGHT = ScreenT4Buffer.MIN_HEIGHT;
    public static final int MAX_WIDTH = ScreenT4Buffer.MAX_WIDTH;
    public static final int MAX_HEIGHT = ScreenT4Buffer.MAX_HEIGHT;
    public static final int BYTES_PER_PIXEL = 4;
    public static final int TILE_SIZE = ScreenT4Buffer.TILE_SIZE;
    public static final String FORMAT_NAME = "x8r8g8b8";

    private static final int MAX_NBT_COMPRESSED_BYTES = 256 * 1024;
    private static final int OFFSCREEN_SPARSE_MAGIC = 0x4F46_5631; // "OFV1"
    private static final int OFFSCREEN_SPARSE_PAGE_WORDS = 1024; // 4 KiB pages

    private static final String NBT_WIDTH = "fbWidth";
    private static final String NBT_HEIGHT = "fbHeight";
    private static final String NBT_PIXEL_WRITTEN = "fbPixelWritten";
    private static final String NBT_PIXELS_ZLIB = "fbPixelsZlib";

    /**
     * Optional callback receiving tear-free frame snapshots for same-JVM singleplayer direct
     * display updates.
     */
    public interface PresentListener {

        void onFramePresented(int[] xrgbPixels, int width, int height, int dirtyMinY, int dirtyMaxY);
    }

    private final Object resizeLock = new Object();

    private volatile int width;
    private volatile int height;
    private volatile int tilesX;
    private volatile int tilesY;
    private volatile int totalTiles;
    private volatile int[] pixels;
    private volatile int apertureBytes;
    private volatile int[] offscreenVram;
    private volatile AtomicLongArray dirtyTileBits;
    private volatile boolean pixelWritten;
    private volatile boolean directPublishDirty;
    private volatile long nativeVramBase = BASE_ADDR;
    private volatile long nativeVramAliasBase;
    private volatile NativeExecutionSession nativeSession;
    private volatile PresentListener presentListener;
    private final long[] nativeDirtyScratch = new long[64];
    private long[] syncDirtyScratch = new long[64];

    public FramebufferDevice() {
        this(DEFAULT_WIDTH, DEFAULT_HEIGHT);
    }

    public FramebufferDevice(int width, int height) {
        configureInternal(width, height);
    }

    private void configureInternal(int requestedWidth, int requestedHeight) {
        int w = clampDimension(requestedWidth, MIN_WIDTH, MAX_WIDTH);
        int h = clampDimension(requestedHeight, MIN_HEIGHT, MAX_HEIGHT);
        long byteSize = (long) w * (long) h * BYTES_PER_PIXEL;
        if (byteSize > MAX_SIZE) {
            throw new IllegalArgumentException("Framebuffer dimensions exceed 16 MiB MMIO window: " + w + "x" + h);
        }
        int tx = (w + TILE_SIZE - 1) / TILE_SIZE;
        int ty = (h + TILE_SIZE - 1) / TILE_SIZE;
        int total = tx * ty;
        int words = (total + 63) >>> 6;

        this.width = w;
        this.height = h;
        this.tilesX = tx;
        this.tilesY = ty;
        this.totalTiles = total;
        this.pixels = new int[w * h];
        this.offscreenVram = allocateOffscreenVram(w * h, this.apertureBytes);
        this.dirtyTileBits = new AtomicLongArray(Math.max(1, words));
        this.pixelWritten = false;
    }

    private static int[] allocateOffscreenVram(int scanoutPixels, int apertureBytes) {
        if (apertureBytes <= 0) {
            return null;
        }
        int totalWords = Math.min((int) (MAX_SIZE >>> 2), apertureBytes >>> 2);
        int extra = totalWords - scanoutPixels;
        return extra > 0 ? new int[extra] : null;
    }

    private static int clampDimension(int val, int min, int max) {
        if (val < min) {
            return min;
        }
        if (val > max) {
            return max;
        }
        return val;
    }

    /**
     * Reconfigures the active framebuffer resolution, clearing pixels and resetting dirty state.
     */
    public void configure(int newWidth, int newHeight) {
        configure(newWidth, newHeight, true);
    }

    /**
     * Reconfigures the active framebuffer resolution. When {@code clearPixels} is {@code false} and
     * the clamped dimensions match the current buffer, existing pixels are preserved.
     */
    public void configure(int newWidth, int newHeight, boolean clearPixels) {
        synchronized (resizeLock) {
            int clampedW = clampDimension(newWidth, MIN_WIDTH, MAX_WIDTH);
            int clampedH = clampDimension(newHeight, MIN_HEIGHT, MAX_HEIGHT);
            boolean sameDims = (clampedW == this.width && clampedH == this.height && this.pixels != null);
            NativeExecutionSession session = this.nativeSession;
            if (!clearPixels && sameDims) {
                if (session != null && session.isOpen()) {
                    drainNativeVramLocked(session);
                    drainOffscreenVramLocked(session);
                    configureSessionVramLocked(session, false);
                    syncFullVramToNativeLocked(session, false, this.pixelWritten);
                }
                return;
            }
            configureInternal(clampedW, clampedH);
            if (session != null && session.isOpen()) {
                configureSessionVramLocked(session, true);
                session.writeVramPixels(null, false, false);
            }
        }
    }

    /**
     * Configures the total byte size of the VRAM backing aperture (up to {@link #MAX_SIZE} = 16 MiB)
     * so PCI display drivers (e.g. LiberNT {@code qemuvga.sys} / WDDM {@code VidMm}) can allocate
     * offscreen surfaces and redirection bitmaps above the active {@code width x height} scanout
     * with full read/write persistence across Java, C-interpreter, and x86-64 TCG-JIT engines.
     */
    public void setApertureBytes(int bytes) {
        int clamped = (bytes <= 0) ? 0 : (int) Math.min(MAX_SIZE, bytes & ~3L);
        synchronized (resizeLock) {
            if (this.apertureBytes == clamped) {
                return;
            }
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainNativeVramLocked(session);
                drainOffscreenVramLocked(session);
            }
            int[] prevOffscreen = this.offscreenVram;
            this.apertureBytes = clamped;
            int[] nextOffscreen = allocateOffscreenVram(this.width * this.height, clamped);
            if (prevOffscreen != null && nextOffscreen != null) {
                System.arraycopy(prevOffscreen, 0, nextOffscreen, 0, Math.min(prevOffscreen.length, nextOffscreen.length));
            }
            this.offscreenVram = nextOffscreen;
            if (session != null && session.isOpen()) {
                configureSessionVramLocked(session, false);
                syncFullVramToNativeLocked(session, false, this.pixelWritten);
            }
        }
    }

    /** Returns the configured total VRAM aperture size in bytes (at least {@code width * height * 4}). */
    public int getApertureBytes() {
        int scanout = this.width * this.height * BYTES_PER_PIXEL;
        return Math.max(scanout, this.apertureBytes);
    }

    private void configureSessionVramLocked(NativeExecutionSession session, boolean clearMemory) {
        session.configureVram(this.nativeVramBase, this.width, this.height, this.apertureBytes, clearMemory);
        long alias = this.nativeVramAliasBase;
        if (alias == 0L && this.nativeVramBase != BASE_ADDR) {
            alias = BASE_ADDR;
        }
        session.configureVramAlias(alias != this.nativeVramBase ? alias : 0L);
    }

    /**
     * Updates the physical guest address accelerated by the native C VRAM fast path (e.g. a
     * dynamically assigned PCI display BAR0 inside {@code 0x4000_0000..0x4FFF_FFFF}), preserving
     * current pixels AND keeping {@link #BASE_ADDR} mapped as a secondary native VRAM alias so
     * DTB {@code simple-framebuffer}/{@code simpledrm} and PCI Bochs BAR0 never fall back to JNI!
     * Pass {@link #BASE_ADDR} to restore the default single static MMIO aperture.
     */
    public void setNativeVramBase(long baseAddr) {
        long target = (baseAddr != 0L) ? baseAddr : BASE_ADDR;
        long targetAlias = (target != BASE_ADDR) ? BASE_ADDR : 0L;
        synchronized (resizeLock) {
            if (this.nativeVramBase == target && this.nativeVramAliasBase == targetAlias) {
                return;
            }
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainNativeVramLocked(session);
                drainOffscreenVramLocked(session);
            }
            this.nativeVramBase = target;
            this.nativeVramAliasBase = targetAlias;
            if (session != null && session.isOpen()) {
                configureSessionVramLocked(session, false);
                syncFullVramToNativeLocked(session, false, this.pixelWritten);
            }
        }
    }

    /** Updates an explicit secondary physical VRAM aperture alias (or {@code 0L} to disable). */
    public void setNativeVramAliasBase(long aliasAddr) {
        synchronized (resizeLock) {
            long target = (aliasAddr == this.nativeVramBase) ? 0L : aliasAddr;
            if (this.nativeVramAliasBase == target) {
                return;
            }
            this.nativeVramAliasBase = target;
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                session.configureVramAlias(target);
            }
        }
    }

    /** Returns the physical guest base address currently accelerated in native VRAM. */
    public long getNativeVramBase() {
        return nativeVramBase;
    }

    /** Returns the secondary native VRAM alias address, or {@code 0L} if none is active. */
    public long getNativeVramAliasBase() {
        return nativeVramAliasBase;
    }

    /**
     * Attaches a native execution session so guest VRAM loads/stores at {@link #getNativeVramBase()}
     * (and any secondary alias) execute directly in native C (zero JNI VM-exit) and synchronizes
     * current Java pixels into native VRAM.
     */
    public void attachNativeSession(NativeExecutionSession session) {
        synchronized (resizeLock) {
            NativeExecutionSession prev = this.nativeSession;
            if (prev != null && prev != session && prev.isOpen()) {
                drainNativeVramLocked(prev);
                drainOffscreenVramLocked(prev);
                prev.configureVram(0L, 0, 0, 0, true);
            }
            this.nativeSession = session;
            if (session != null && session.isOpen()) {
                configureSessionVramLocked(session, true);
                syncFullVramToNativeLocked(session, false, this.pixelWritten);
            }
        }
    }

    /**
     * Pulls any pending native VRAM guest writes into Java memory and disables the native VRAM
     * aperture on the currently attached session.
     */
    public void detachNativeSession() {
        synchronized (resizeLock) {
            NativeExecutionSession prev = this.nativeSession;
            this.nativeSession = null;
            if (prev != null && prev.isOpen()) {
                drainNativeVramLocked(prev);
                drainOffscreenVramLocked(prev);
                prev.configureVram(0L, 0, 0, 0, true);
            }
        }
    }

    public boolean isNativeVramAttached() {
        NativeExecutionSession session = this.nativeSession;
        return session != null && session.isOpen();
    }

    /**
     * Drains any dirty tiles (and offscreen VRAM aperture words) from native VRAM into Java's
     * {@code pixels[]}, {@code offscreenVram[]}, and {@code dirtyTileBits} (used before snapshots,
     * UEFI GOP reads, and host inspection).
     */
    public void snapshotVramToJava() {
        NativeExecutionSession session = this.nativeSession;
        if (session == null || !session.isOpen()) {
            return;
        }
        synchronized (resizeLock) {
            NativeExecutionSession cur = this.nativeSession;
            if (cur != null && cur.isOpen()) {
                drainNativeVramLocked(cur);
                drainOffscreenVramLocked(cur);
            }
        }
    }

    /**
     * Pushes Java's {@code pixels[]} (and any non-zero offscreen VRAM) and dimensions into native
     * VRAM (used after snapshot restore, NBT load, or host-side UEFI GOP Blt writes).
     */
    public void syncJavaToNativeVram() {
        NativeExecutionSession session = this.nativeSession;
        if (session == null || !session.isOpen()) {
            return;
        }
        synchronized (resizeLock) {
            NativeExecutionSession cur = this.nativeSession;
            if (cur != null && cur.isOpen()) {
                configureSessionVramLocked(cur, false);
                syncFullVramToNativeLocked(cur, false, this.pixelWritten);
            }
        }
    }

    private void drainOffscreenVramLocked(NativeExecutionSession session) {
        if (session == null || !session.isOpen()) {
            return;
        }
        int[] off = this.offscreenVram;
        int[] buf = this.pixels;
        if (off != null && off.length > 0 && buf != null) {
            session.readVramWords(buf.length, off, off.length);
        }
    }

    private boolean hasNonZeroOffscreenLocked() {
        int[] off = this.offscreenVram;
        if (off == null) {
            return false;
        }
        for (int i = 0; i < off.length; i++) {
            if (off[i] != 0) {
                return true;
            }
        }
        return false;
    }

    private void syncFullVramToNativeLocked(NativeExecutionSession session, boolean markDirty, boolean hasWrites) {
        int[] buf = this.pixels;
        if (buf == null) {
            return;
        }
        int[] off = this.offscreenVram;
        if (off != null && off.length > 0 && hasNonZeroOffscreenLocked()) {
            int[] combined = new int[buf.length + off.length];
            System.arraycopy(buf, 0, combined, 0, buf.length);
            System.arraycopy(off, 0, combined, buf.length, off.length);
            session.writeVramPixels(combined, markDirty, hasWrites);
            return;
        }
        session.writeVramPixels(buf, markDirty, hasWrites);
    }

    public void setPresentListener(PresentListener listener) {
        this.presentListener = listener;
    }

    private boolean drainNativeVramLocked(NativeExecutionSession session) {
        if (session == null || !session.isOpen()) {
            return false;
        }
        Arrays.fill(nativeDirtyScratch, 0L);
        boolean hasWrites = session.drainVramDirtyTiles(this.pixels, nativeDirtyScratch);
        AtomicLongArray bits = this.dirtyTileBits;
        int words = Math.min(bits.length(), nativeDirtyScratch.length);
        boolean anyDirty = false;
        for (int i = 0; i < words; i++) {
            long word = nativeDirtyScratch[i];
            if (word != 0L) {
                anyDirty = true;
                long cur = bits.get(i);
                while ((cur | word) != cur) {
                    if (bits.compareAndSet(i, cur, cur | word)) {
                        break;
                    }
                    cur = bits.get(i);
                }
            }
        }
        boolean newlyWritten = hasWrites && !this.pixelWritten;
        if (newlyWritten) {
            this.pixelWritten = true;
        }
        if (anyDirty || newlyWritten) {
            this.directPublishDirty = true;
        }
        return anyDirty || newlyWritten;
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return MAX_SIZE;
    }

    public int getWidth() {
        return width;
    }

    public int getHeight() {
        return height;
    }

    public int getStrideBytes() {
        return width * BYTES_PER_PIXEL;
    }

    public int getActiveByteSize() {
        return width * height * BYTES_PER_PIXEL;
    }

    public String getFormatName() {
        return FORMAT_NAME;
    }

    public int getTilesX() {
        return tilesX;
    }

    public int getTilesY() {
        return tilesY;
    }

    /**
     * Returns {@code true} once the guest OS or UEFI firmware has written at least one pixel
     * into the active framebuffer region.
     */
    public boolean hasPixelWrites() {
        if (!pixelWritten && isNativeVramAttached()) {
            snapshotVramToJava();
        }
        return pixelWritten;
    }

    public void clearPixelWritesFlag() {
        synchronized (resizeLock) {
            pixelWritten = false;
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainNativeVramLocked(session);
                pixelWritten = false;
                session.writeVramPixels(this.pixels, false, false);
            }
        }
    }

    /**
     * Reads a single pixel as 24-bit RGB ({@code 0x00RRGGBB}) for host inspection/tests.
     */
    public int getPixelRgb24(int x, int y) {
        if (isNativeVramAttached()) {
            snapshotVramToJava();
        }
        int w = width;
        int h = height;
        int[] buf = pixels;
        if (x < 0 || x >= w || y < 0 || y >= h) {
            return 0;
        }
        int idx = y * w + x;
        if (idx < 0 || idx >= buf.length) {
            return 0;
        }
        return buf[idx] & 0x00FF_FFFF;
    }

    /**
     * Returns the number of currently dirty {@code 32x32} tiles.
     */
    public int getDirtyTileCount() {
        if (isNativeVramAttached()) {
            snapshotVramToJava();
        }
        AtomicLongArray bits = dirtyTileBits;
        int count = 0;
        int len = bits.length();
        for (int i = 0; i < len; i++) {
            count += Long.bitCount(bits.get(i));
        }
        return count;
    }

    public boolean hasDirtyTiles() {
        if (isNativeVramAttached()) {
            snapshotVramToJava();
        }
        AtomicLongArray bits = dirtyTileBits;
        int len = bits.length();
        for (int i = 0; i < len; i++) {
            if (bits.get(i) != 0L) {
                return true;
            }
        }
        return false;
    }

    public void markAllDirty() {
        AtomicLongArray bits = dirtyTileBits;
        int total = totalTiles;
        int fullWords = total >>> 6;
        for (int i = 0; i < fullWords; i++) {
            bits.set(i, -1L);
        }
        int rem = total & 63;
        if (rem > 0 && fullWords < bits.length()) {
            bits.set(fullWords, (1L << rem) - 1L);
        }
        this.directPublishDirty = true;
    }

    private void markPixelDirty(int pixelIdx, int w, int tx, AtomicLongArray bits) {
        int py = pixelIdx / w;
        int px = pixelIdx - py * w;
        int tileIdx = (py >>> 5) * tx + (px >>> 5);
        int wordIdx = tileIdx >>> 6;
        if (wordIdx < 0 || wordIdx >= bits.length()) {
            return;
        }
        long mask = 1L << (tileIdx & 63);
        long cur = bits.get(wordIdx);
        while ((cur & mask) == 0L) {
            if (bits.compareAndSet(wordIdx, cur, cur | mask)) {
                break;
            }
            cur = bits.get(wordIdx);
        }
        this.directPublishDirty = true;
        if (!pixelWritten) {
            pixelWritten = true;
        }
    }

    // -------------------------------------------------------------------------
    // MmioDevice 1 / 2 / 4 / 8-byte little-endian pixel memory access
    // -------------------------------------------------------------------------

    private int readVramWord(int wordIdx) {
        int[] buf = pixels;
        if (wordIdx < 0) {
            return 0;
        }
        if (wordIdx < buf.length) {
            return buf[wordIdx];
        }
        int[] off = offscreenVram;
        int offIdx = wordIdx - buf.length;
        return (off != null && offIdx < off.length) ? off[offIdx] : 0;
    }

    private void writeVramWord(int wordIdx, int value) {
        int[] buf = pixels;
        if (wordIdx < 0) {
            return;
        }
        if (wordIdx < buf.length) {
            int oldVal = buf[wordIdx];
            buf[wordIdx] = value;
            if (value != oldVal || !pixelWritten) {
                markPixelDirty(wordIdx, width, tilesX, dirtyTileBits);
            }
            return;
        }
        int[] off = offscreenVram;
        int offIdx = wordIdx - buf.length;
        if (off != null && offIdx < off.length) {
            off[offIdx] = value;
        }
    }

    @Override
    public int read8(long offset) {
        if (offset < 0L) {
            return 0;
        }
        int wordIdx = (int) (offset >>> 2);
        int shift = (int) ((offset & 3L) << 3);
        return (readVramWord(wordIdx) >>> shift) & 0xFF;
    }

    @Override
    public int read16(long offset) {
        if (offset < 0L) {
            return 0;
        }
        if ((offset & 3L) <= 2L) {
            int wordIdx = (int) (offset >>> 2);
            int shift = (int) ((offset & 3L) << 3);
            return (readVramWord(wordIdx) >>> shift) & 0xFFFF;
        }
        return read8(offset) | (read8(offset + 1L) << 8);
    }

    @Override
    public int read32(long offset) {
        if (offset < 0L) {
            return 0;
        }
        if ((offset & 3L) == 0L) {
            return readVramWord((int) (offset >>> 2));
        }
        return read8(offset) | (read8(offset + 1L) << 8) | (read8(offset + 2L) << 16) | (read8(offset + 3L) << 24);
    }

    @Override
    public long read64(long offset) {
        if (offset < 0L) {
            return 0L;
        }
        if ((offset & 3L) == 0L) {
            int idx0 = (int) (offset >>> 2);
            long lo = readVramWord(idx0) & 0xFFFF_FFFFL;
            long hi = readVramWord(idx0 + 1) & 0xFFFF_FFFFL;
            return lo | (hi << 32);
        }
        long lo = read32(offset) & 0xFFFF_FFFFL;
        long hi = read32(offset + 4L) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    @Override
    public void write8(long offset, int value) {
        if (offset < 0L) {
            return;
        }
        int wordIdx = (int) (offset >>> 2);
        int shift = (int) ((offset & 3L) << 3);
        int mask = ~(0xFF << shift);
        int oldVal = readVramWord(wordIdx);
        writeVramWord(wordIdx, (oldVal & mask) | ((value & 0xFF) << shift));
    }

    @Override
    public void write16(long offset, int value) {
        if (offset < 0L) {
            return;
        }
        if ((offset & 3L) <= 2L) {
            int wordIdx = (int) (offset >>> 2);
            int shift = (int) ((offset & 3L) << 3);
            int mask = ~(0xFFFF << shift);
            int oldVal = readVramWord(wordIdx);
            writeVramWord(wordIdx, (oldVal & mask) | ((value & 0xFFFF) << shift));
            return;
        }
        write8(offset, value & 0xFF);
        write8(offset + 1L, (value >>> 8) & 0xFF);
    }

    @Override
    public void write32(long offset, int value) {
        if (offset < 0L) {
            return;
        }
        if ((offset & 3L) == 0L) {
            writeVramWord((int) (offset >>> 2), value);
            return;
        }
        write8(offset, value & 0xFF);
        write8(offset + 1L, (value >>> 8) & 0xFF);
        write8(offset + 2L, (value >>> 16) & 0xFF);
        write8(offset + 3L, (value >>> 24) & 0xFF);
    }

    @Override
    public void write64(long offset, long value) {
        if (offset < 0L) {
            return;
        }
        if ((offset & 3L) == 0L) {
            int idx0 = (int) (offset >>> 2);
            writeVramWord(idx0, (int) value);
            writeVramWord(idx0 + 1, (int) (value >>> 32));
            return;
        }
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    /**
     * Bulk-copies a rectangle of raw {@code x8r8g8b8} pixels directly into the framebuffer (used by
     * UEFI GOP {@code Blt} or host helpers) and marks affected tiles dirty.
     */
    public void fillRect(int x, int y, int w, int h, int rgb24) {
        if (w <= 0 || h <= 0) {
            return;
        }
        synchronized (resizeLock) {
            int fbW = this.width;
            int fbH = this.height;
            int x0 = Math.max(0, x);
            int y0 = Math.max(0, y);
            int x1 = (int) Math.min((long) fbW, (long) x + (long) w);
            int y1 = (int) Math.min((long) fbH, (long) y + (long) h);
            if (x0 >= x1 || y0 >= y1) {
                return;
            }
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainNativeVramLocked(session);
            }
            int[] buf = this.pixels;
            int tx = this.tilesX;
            AtomicLongArray bits = this.dirtyTileBits;

            int val = rgb24 & 0x00FF_FFFF;
            for (int row = y0; row < y1; row++) {
                int rowBase = row * fbW;
                Arrays.fill(buf, rowBase + x0, rowBase + x1, val);
            }
            int tX0 = x0 >>> 5;
            int tX1 = (x1 - 1) >>> 5;
            int tY0 = y0 >>> 5;
            int tY1 = (y1 - 1) >>> 5;
            for (int ty = tY0; ty <= tY1; ty++) {
                for (int txi = tX0; txi <= tX1; txi++) {
                    int tileIdx = ty * tx + txi;
                    int wordIdx = tileIdx >>> 6;
                    long mask = 1L << (tileIdx & 63);
                    long cur = bits.get(wordIdx);
                    while ((cur & mask) == 0L) {
                        if (bits.compareAndSet(wordIdx, cur, cur | mask)) {
                            break;
                        }
                        cur = bits.get(wordIdx);
                    }
                }
            }
            this.pixelWritten = true;
            this.directPublishDirty = true;
            if (session != null && session.isOpen()) {
                syncJavaToNativeVram();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Host sync to ScreenT4Buffer (drains dirty 32x32 tiles cleanly)
    // -------------------------------------------------------------------------

    /**
     * Drains dirty {@code 32x32} tiles from this MMIO framebuffer into {@code target}, scaling
     * cleanly without mutating {@code target}'s resolution if dimensions differ. Returns the number
     * of tiles copied.
     */
    public int syncDirtyTilesTo(ScreenT4Buffer target) {
        return syncDirtyTilesTo(target, false);
    }

    /**
     * Publishes a snapshot of the framebuffer to the registered {@link PresentListener} (if any)
     * when {@code forceFull} is {@code true} or guest writes occurred since the previous publish,
     * without clearing {@link #dirtyTileBits} (so remote multiplayer viewers still receive every
     * modified tile on server ticks).
     */
    public boolean publishToPresentListenerIfDirty(boolean forceFull) {
        PresentListener listener = this.presentListener;
        if (listener == null) {
            return false;
        }
        synchronized (resizeLock) {
            boolean wasJavaDirectDirty = this.directPublishDirty;
            NativeExecutionSession session = this.nativeSession;
            boolean nativeDirty = (session != null && session.isOpen()) && drainNativeVramLocked(session);
            if (!forceFull && !wasJavaDirectDirty && !nativeDirty && !this.directPublishDirty) {
                return false;
            }
            this.directPublishDirty = false;
            int w = this.width;
            int h = this.height;
            int tx = this.tilesX;
            int total = this.totalTiles;
            int[] src = this.pixels;
            if (src == null || w <= 0 || h <= 0) {
                return false;
            }
            int dirtyMinY = 0;
            int dirtyMaxY = h - 1;
            if (!forceFull && tx > 0 && total > 0) {
                int dirtyMinTy = Integer.MAX_VALUE;
                int dirtyMaxTy = -1;
                if (nativeDirty) {
                    int nWords = Math.min(this.dirtyTileBits.length(), nativeDirtyScratch.length);
                    for (int i = 0; i < nWords; i++) {
                        long word = nativeDirtyScratch[i];
                        if (word != 0L) {
                            int firstTile = (i << 6) + Long.numberOfTrailingZeros(word);
                            int lastTile = Math.min(total - 1, (i << 6) + (63 - Long.numberOfLeadingZeros(word)));
                            if (firstTile < total) {
                                int firstRow = firstTile / tx;
                                if (firstRow < dirtyMinTy) {
                                    dirtyMinTy = firstRow;
                                }
                            }
                            if (lastTile >= 0) {
                                int lastRow = lastTile / tx;
                                if (lastRow > dirtyMaxTy) {
                                    dirtyMaxTy = lastRow;
                                }
                            }
                        }
                    }
                }
                if (wasJavaDirectDirty || dirtyMinTy > dirtyMaxTy) {
                    AtomicLongArray bits = this.dirtyTileBits;
                    int bWords = bits.length();
                    for (int i = 0; i < bWords; i++) {
                        long word = bits.get(i);
                        if (word != 0L) {
                            int firstTile = (i << 6) + Long.numberOfTrailingZeros(word);
                            int lastTile = Math.min(total - 1, (i << 6) + (63 - Long.numberOfLeadingZeros(word)));
                            if (firstTile < total) {
                                int firstRow = firstTile / tx;
                                if (firstRow < dirtyMinTy) {
                                    dirtyMinTy = firstRow;
                                }
                            }
                            if (lastTile >= 0) {
                                int lastRow = lastTile / tx;
                                if (lastRow > dirtyMaxTy) {
                                    dirtyMaxTy = lastRow;
                                }
                            }
                        }
                    }
                }
                if (dirtyMinTy <= dirtyMaxTy) {
                    dirtyMinY = Math.max(0, dirtyMinTy * TILE_SIZE);
                    dirtyMaxY = Math.min(h - 1, (dirtyMaxTy + 1) * TILE_SIZE - 1);
                }
            }
            listener.onFramePresented(src, w, h, dirtyMinY, dirtyMaxY);
            return true;
        }
    }

    /**
     * Synchronizes modified {@code 32x32} tiles (or all tiles when {@code forceFull} is {@code true})
     * into {@code target} under {@link #resizeLock} and ONE single {@link ScreenT4Buffer} lock
     * acquisition. When {@code target}'s resolution differs from this boot-time framebuffer,
     * scales/letterboxes cleanly into {@code target} without overwriting {@code target}'s
     * dimensions. Returns the number of tiles copied.
     */
    public int syncDirtyTilesTo(ScreenT4Buffer target, boolean forceFull) {
        if (target == null) {
            return 0;
        }
        synchronized (resizeLock) {
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainNativeVramLocked(session);
            }
            int w = this.width;
            int h = this.height;
            int tx = this.tilesX;
            int ty = this.tilesY;
            int total = this.totalTiles;
            int[] src = this.pixels;
            AtomicLongArray bits = this.dirtyTileBits;
            int wordCount = bits.length();
            if (syncDirtyScratch.length < wordCount) {
                syncDirtyScratch = new long[wordCount];
            }

            boolean anyDirty = forceFull;
            int dirtyMinTy = Integer.MAX_VALUE;
            int dirtyMaxTy = -1;
            for (int i = 0; i < wordCount; i++) {
                long word = bits.getAndSet(i, 0L);
                syncDirtyScratch[i] = word;
                if (word != 0L) {
                    anyDirty = true;
                    if (!forceFull) {
                        int firstTile = (i << 6) + Long.numberOfTrailingZeros(word);
                        int lastTile = (i << 6) + (63 - Long.numberOfLeadingZeros(word));
                        if (firstTile < total) {
                            int firstRow = firstTile / tx;
                            if (firstRow < dirtyMinTy) {
                                dirtyMinTy = firstRow;
                            }
                        }
                        int clampedLast = Math.min(total - 1, lastTile);
                        if (clampedLast >= 0) {
                            int lastRow = clampedLast / tx;
                            if (lastRow > dirtyMaxTy) {
                                dirtyMaxTy = lastRow;
                            }
                        }
                    }
                }
            }
            if (!anyDirty) {
                return 0;
            }
            this.directPublishDirty = false;

            int copied;
            boolean sizeDiffers = (target.getWidth() != w || target.getHeight() != h);
            if (sizeDiffers) {
                target.blitScaledXrgb32(src, w, h, 0, 0, w, h);
                copied = total;
            } else {
                copied = target.commitTilesFromXrgb32Bits(src, w, h, syncDirtyScratch, tx, ty, forceFull);
            }

            PresentListener listener = this.presentListener;
            if (listener != null) {
                int dirtyMinY;
                int dirtyMaxY;
                if (forceFull || dirtyMinTy > dirtyMaxTy) {
                    dirtyMinY = 0;
                    dirtyMaxY = h - 1;
                } else {
                    dirtyMinY = Math.max(0, dirtyMinTy * TILE_SIZE);
                    dirtyMaxY = Math.min(h - 1, (dirtyMaxTy + 1) * TILE_SIZE - 1);
                }
                listener.onFramePresented(src, w, h, dirtyMinY, dirtyMaxY);
            }
            return copied;
        }
    }

    /**
     * Non-destructive multi-target fan-out variant of
     * {@link #syncDirtyTilesTo(ScreenT4Buffer, boolean)}. Drains native VRAM and producer dirty
     * tile bits once, commits into every non-null target (honoring per-target full catch-up without
     * forcing full repaints on already-synced targets), and notifies the direct present listener
     * once at the end.
     */
    public int syncDirtyTilesTo(ScreenT4Buffer[] targets, boolean[] forceFullPerTarget) {
        if (targets == null || targets.length == 0) {
            return 0;
        }
        boolean hasAnyTarget = false;
        boolean anyForceFull = false;
        for (int i = 0; i < targets.length; i++) {
            if (targets[i] != null) {
                hasAnyTarget = true;
                if (forceFullPerTarget != null && i < forceFullPerTarget.length && forceFullPerTarget[i]) {
                    anyForceFull = true;
                }
            }
        }
        if (!hasAnyTarget) {
            return 0;
        }
        synchronized (resizeLock) {
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainNativeVramLocked(session);
            }
            int w = this.width;
            int h = this.height;
            int tx = this.tilesX;
            int ty = this.tilesY;
            int total = this.totalTiles;
            int[] src = this.pixels;
            AtomicLongArray bits = this.dirtyTileBits;
            int wordCount = bits.length();
            if (syncDirtyScratch.length < wordCount) {
                syncDirtyScratch = new long[wordCount];
            }

            boolean anyProducerDirty = false;
            int dirtyMinTy = Integer.MAX_VALUE;
            int dirtyMaxTy = -1;
            for (int i = 0; i < wordCount; i++) {
                long word = bits.getAndSet(i, 0L);
                syncDirtyScratch[i] = word;
                if (word != 0L) {
                    anyProducerDirty = true;
                    if (!anyForceFull) {
                        int firstTile = (i << 6) + Long.numberOfTrailingZeros(word);
                        int lastTile = (i << 6) + (63 - Long.numberOfLeadingZeros(word));
                        if (firstTile < total) {
                            int firstRow = firstTile / tx;
                            if (firstRow < dirtyMinTy) {
                                dirtyMinTy = firstRow;
                            }
                        }
                        int clampedLast = Math.min(total - 1, lastTile);
                        if (clampedLast >= 0) {
                            int lastRow = clampedLast / tx;
                            if (lastRow > dirtyMaxTy) {
                                dirtyMaxTy = lastRow;
                            }
                        }
                    }
                }
            }
            if (!anyProducerDirty && !anyForceFull) {
                return 0;
            }
            this.directPublishDirty = false;

            int maxCopied = 0;
            for (int i = 0; i < targets.length; i++) {
                ScreenT4Buffer target = targets[i];
                if (target == null) {
                    continue;
                }
                boolean targetForce = (forceFullPerTarget != null && i < forceFullPerTarget.length)
                    && forceFullPerTarget[i];
                if (!targetForce && !anyProducerDirty) {
                    continue;
                }
                int copied;
                if (target.getWidth() != w || target.getHeight() != h) {
                    target.blitScaledXrgb32(src, w, h, 0, 0, w, h);
                    copied = total;
                } else {
                    copied = target.commitTilesFromXrgb32Bits(src, w, h, syncDirtyScratch, tx, ty, targetForce);
                }
                if (copied > maxCopied) {
                    maxCopied = copied;
                }
            }

            PresentListener listener = this.presentListener;
            if (listener != null) {
                int dirtyMinY;
                int dirtyMaxY;
                if (anyForceFull || dirtyMinTy > dirtyMaxTy) {
                    dirtyMinY = 0;
                    dirtyMaxY = h - 1;
                } else {
                    dirtyMinY = Math.max(0, dirtyMinTy * TILE_SIZE);
                    dirtyMaxY = Math.min(h - 1, (dirtyMaxTy + 1) * TILE_SIZE - 1);
                }
                listener.onFramePresented(src, w, h, dirtyMinY, dirtyMaxY);
            }
            return maxCopied;
        }
    }

    // -------------------------------------------------------------------------
    // Reset & NBT persistence
    // -------------------------------------------------------------------------

    @Override
    public void reset() {
        synchronized (resizeLock) {
            Arrays.fill(pixels, 0);
            int[] off = this.offscreenVram;
            if (off != null) {
                Arrays.fill(off, 0);
            }
            int len = dirtyTileBits.length();
            for (int i = 0; i < len; i++) {
                dirtyTileBits.set(i, 0L);
            }
            pixelWritten = false;
            directPublishDirty = false;
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                session.writeVramPixels(null, false, false);
            }
        }
    }

    @Override
    public void save(NBTTagCompound nbt) {
        synchronized (resizeLock) {
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainNativeVramLocked(session);
                drainOffscreenVramLocked(session);
            }
            nbt.setInteger(NBT_WIDTH, width);
            nbt.setInteger(NBT_HEIGHT, height);
            nbt.setBoolean(NBT_PIXEL_WRITTEN, pixelWritten);
            if (pixelWritten) {
                byte[] compressed = compressPixels(pixels);
                if (compressed != null && compressed.length <= MAX_NBT_COMPRESSED_BYTES) {
                    nbt.setByteArray(NBT_PIXELS_ZLIB, compressed);
                }
            }
        }
    }

    @Override
    public void load(NBTTagCompound nbt) {
        synchronized (resizeLock) {
            int w = nbt.hasKey(NBT_WIDTH) ? nbt.getInteger(NBT_WIDTH) : DEFAULT_WIDTH;
            int h = nbt.hasKey(NBT_HEIGHT) ? nbt.getInteger(NBT_HEIGHT) : DEFAULT_HEIGHT;
            configureInternal(w, h);
            boolean written = nbt.getBoolean(NBT_PIXEL_WRITTEN);
            if (written && nbt.hasKey(NBT_PIXELS_ZLIB)) {
                byte[] compressed = nbt.getByteArray(NBT_PIXELS_ZLIB);
                if (decompressPixels(compressed, pixels)) {
                    pixelWritten = true;
                    markAllDirty();
                }
            } else {
                pixelWritten = written;
            }
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                configureSessionVramLocked(session, true);
                syncFullVramToNativeLocked(session, false, this.pixelWritten);
            }
        }
    }

    /**
     * Encodes any non-zero 4 KiB pages of the offscreen VRAM aperture (bytes above the active
     * {@code width x height} scanout, e.g. PCI Bochs 16 MiB BAR0 surfaces) for external snapshots.
     * Returns {@code null} when no offscreen VRAM aperture is allocated or all offscreen words are
     * zero.
     */
    public byte[] exportOffscreenVramSparse() throws IOException {
        synchronized (resizeLock) {
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainOffscreenVramLocked(session);
            }
            int[] off = this.offscreenVram;
            if (off == null || off.length == 0) {
                return null;
            }
            int pageCount = 0;
            for (int base = 0; base < off.length; base += OFFSCREEN_SPARSE_PAGE_WORDS) {
                int end = Math.min(off.length, base + OFFSCREEN_SPARSE_PAGE_WORDS);
                for (int i = base; i < end; i++) {
                    if (off[i] != 0) {
                        pageCount++;
                        break;
                    }
                }
            }
            if (pageCount == 0) {
                return null;
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(off.length * 4, pageCount * 4104 + 16));
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeInt(OFFSCREEN_SPARSE_MAGIC);
            dos.writeInt(off.length);
            dos.writeInt(pageCount);
            byte[] pageBytes = new byte[OFFSCREEN_SPARSE_PAGE_WORDS * 4];
            for (int base = 0; base < off.length; base += OFFSCREEN_SPARSE_PAGE_WORDS) {
                int end = Math.min(off.length, base + OFFSCREEN_SPARSE_PAGE_WORDS);
                boolean nonZero = false;
                for (int i = base; i < end; i++) {
                    if (off[i] != 0) {
                        nonZero = true;
                        break;
                    }
                }
                if (!nonZero) {
                    continue;
                }
                int count = end - base;
                dos.writeInt(base);
                dos.writeInt(count);
                for (int i = 0; i < count; i++) {
                    int w = off[base + i];
                    int p = i << 2;
                    pageBytes[p] = (byte) (w & 0xFF);
                    pageBytes[p + 1] = (byte) ((w >>> 8) & 0xFF);
                    pageBytes[p + 2] = (byte) ((w >>> 16) & 0xFF);
                    pageBytes[p + 3] = (byte) ((w >>> 24) & 0xFF);
                }
                dos.write(pageBytes, 0, count << 2);
            }
            dos.flush();
            return baos.toByteArray();
        }
    }

    /**
     * Restores sparse non-zero offscreen VRAM pages produced by {@link #exportOffscreenVramSparse()}
     * and synchronizes the full VRAM aperture to any attached native execution session.
     */
    public void importOffscreenVramSparse(byte[] encoded) throws IOException {
        if (encoded == null || encoded.length == 0) {
            return;
        }
        synchronized (resizeLock) {
            DataInputStream dis = new DataInputStream(new ByteArrayInputStream(encoded));
            int magic = dis.readInt();
            if (magic != OFFSCREEN_SPARSE_MAGIC) {
                throw new IOException("Invalid offscreen VRAM snapshot magic: 0x" + Integer.toHexString(magic));
            }
            int savedWords = dis.readInt();
            int pageCount = dis.readInt();
            int maxOffWords = (int) (MAX_SIZE >>> 2) - this.pixels.length;
            if (savedWords < 0 || savedWords > maxOffWords || pageCount < 0
                || pageCount > (maxOffWords / OFFSCREEN_SPARSE_PAGE_WORDS) + 1) {
                throw new IOException("Invalid offscreen VRAM snapshot header: words=" + savedWords + " pages="
                    + pageCount);
            }
            int neededAperture = (this.pixels.length + savedWords) << 2;
            if (this.apertureBytes < neededAperture) {
                this.apertureBytes = (int) Math.min(MAX_SIZE, neededAperture & ~3L);
            }
            int[] off = this.offscreenVram;
            if (off == null || off.length < savedWords) {
                off = allocateOffscreenVram(this.pixels.length, Math.max(this.apertureBytes, neededAperture));
                this.offscreenVram = off;
            }
            if (off != null) {
                Arrays.fill(off, 0);
            }
            byte[] pageBytes = new byte[OFFSCREEN_SPARSE_PAGE_WORDS * 4];
            for (int p = 0; p < pageCount; p++) {
                int base = dis.readInt();
                int count = dis.readInt();
                if (base < 0 || count <= 0 || count > OFFSCREEN_SPARSE_PAGE_WORDS || off == null
                    || (long) base + (long) count > off.length) {
                    throw new IOException("Invalid offscreen VRAM sparse page bounds: base=" + base + " count="
                        + count);
                }
                dis.readFully(pageBytes, 0, count << 2);
                for (int i = 0; i < count; i++) {
                    int bi = i << 2;
                    off[base + i] = (pageBytes[bi] & 0xFF) | ((pageBytes[bi + 1] & 0xFF) << 8)
                        | ((pageBytes[bi + 2] & 0xFF) << 16)
                        | ((pageBytes[bi + 3] & 0xFF) << 24);
                }
            }
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                configureSessionVramLocked(session, true);
                syncFullVramToNativeLocked(session, false, this.pixelWritten);
            }
        }
    }

    /**
     * Streams the full 24-bit RGB pixel buffer into an external compressed VM snapshot stream
     * without enforcing the inline chunk-NBT size cap.
     */
    public void writeSnapshotPixels(DataOutputStream dos) throws IOException {
        synchronized (resizeLock) {
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                drainNativeVramLocked(session);
                drainOffscreenVramLocked(session);
            }
            dos.writeInt(width);
            dos.writeInt(height);
            dos.writeBoolean(pixelWritten);
            if (!pixelWritten) {
                return;
            }
            int[] src = pixels;
            byte[] rowBuf = new byte[width * 3];
            for (int y = 0; y < height; y++) {
                int rowBase = y * width;
                for (int x = 0; x < width; x++) {
                    int p = src[rowBase + x];
                    int off = x * 3;
                    rowBuf[off] = (byte) ((p >>> 16) & 0xFF);
                    rowBuf[off + 1] = (byte) ((p >>> 8) & 0xFF);
                    rowBuf[off + 2] = (byte) (p & 0xFF);
                }
                dos.write(rowBuf);
            }
        }
    }

    /**
     * Restores the full framebuffer dimensions and pixel contents from an external VM snapshot
     * stream and marks all tiles dirty so the attached Tier 4 Screen repaints on the next tick.
     */
    public void readSnapshotPixels(DataInputStream dis) throws IOException {
        synchronized (resizeLock) {
            int w = dis.readInt();
            int h = dis.readInt();
            boolean written = dis.readBoolean();
            if (w < MIN_WIDTH || w > MAX_WIDTH
                || h < MIN_HEIGHT
                || h > MAX_HEIGHT
                || (long) w * (long) h * BYTES_PER_PIXEL > MAX_SIZE) {
                throw new IOException("Invalid snapshot framebuffer dimensions: " + w + "x" + h);
            }
            configureInternal(w, h);
            if (!written) {
                pixelWritten = false;
                NativeExecutionSession session = this.nativeSession;
                if (session != null && session.isOpen()) {
                    configureSessionVramLocked(session, true);
                    session.writeVramPixels(null, false, false);
                }
                return;
            }
            int[] dst = pixels;
            byte[] rowBuf = new byte[w * 3];
            for (int y = 0; y < h; y++) {
                dis.readFully(rowBuf);
                int rowBase = y * w;
                for (int x = 0; x < w; x++) {
                    int off = x * 3;
                    int r = rowBuf[off] & 0xFF;
                    int g = rowBuf[off + 1] & 0xFF;
                    int b = rowBuf[off + 2] & 0xFF;
                    dst[rowBase + x] = (r << 16) | (g << 8) | b;
                }
            }
            pixelWritten = true;
            markAllDirty();
            NativeExecutionSession session = this.nativeSession;
            if (session != null && session.isOpen()) {
                configureSessionVramLocked(session, true);
                syncFullVramToNativeLocked(session, false, true);
            }
        }
    }

    private static byte[] compressPixels(int[] src) {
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
                if (baos.size() > MAX_NBT_COMPRESSED_BYTES) {
                    return null;
                }
            }
            return baos.toByteArray();
        } finally {
            def.end();
        }
    }

    private static boolean decompressPixels(byte[] compressed, int[] dst) {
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
                dst[i] = (r << 16) | (g << 8) | b;
            }
            return true;
        } catch (DataFormatException e) {
            return false;
        } finally {
            inf.end();
        }
    }
}
