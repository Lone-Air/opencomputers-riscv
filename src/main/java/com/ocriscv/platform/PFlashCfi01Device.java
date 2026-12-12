package com.ocriscv.platform;

import java.util.Arrays;
import java.util.zip.CRC32;

import net.minecraft.nbt.NBTTagCompound;

/**
 * QEMU-{@code virt}-compatible Intel StrataFlash CFI01 NOR parallel flash device
 * ({@code compatible = "cfi-flash"}, {@code bank-width = 4}, 256 KiB erase sectors).
 *
 * <p>
 * Backed by lazy sparse 4 KiB pages ({@code byte[pageCount][]} + {@code byte[pageCount] defaultFill})
 * so a 32 MiB PFlash1 NVRAM instance consumes only ~8–64 KiB of JVM heap and all VMs share a single
 * immutable {@link SharedReadOnlyImage} for 32 MiB PFlash0 firmware ROM (~1.5 MiB heap total).
 *
 * <p>
 * Supports full Intel/QEMU CFI01 command set matching EDK II {@code VirtNorFlashDxe} in both
 * 32-bit interleaved ({@code 0x00XX00XX}) and single-byte ({@code 0xXX}) encodings, aligned and
 * unaligned 8/16/32/64-bit reads/writes, read-only write-protect status reporting on PFlash0,
 * dirty tracking for NVRAM persistence, and a {@link PFlashMirrorListener} hook for synchronizing
 * Native C / TCG-JIT read-array mirrors.
 */
public final class PFlashCfi01Device implements MmioDevice {

    public static final long PFLASH0_BASE_ADDR = 0x2000_0000L;
    public static final long PFLASH1_BASE_ADDR = 0x2200_0000L;
    public static final int DEFAULT_SIZE = 32 * 1024 * 1024;

    public static final int PAGE_SIZE = 4096;
    public static final int PAGE_SHIFT = 12;
    public static final int CHUNK_64K_SIZE = 64 * 1024;
    public static final int PAGES_PER_64K = CHUNK_64K_SIZE / PAGE_SIZE;

    public static final int SECTOR_SIZE = 256 * 1024;
    public static final int BANK_WIDTH = 4;
    public static final int WRITE_BUFFER_MAX_WORDS = 32;
    public static final int WRITE_BUFFER_MAX_BYTES = WRITE_BUFFER_MAX_WORDS * BANK_WIDTH;

    // Intel StrataFlash IDs (2 interleaved x16 chips -> 0x00XX00XX)
    public static final int MANUFACTURER_ID = 0x89;
    public static final int DEVICE_ID = 0x18;

    // CFI01 Status Register bits (replicated across both x16 halves: 0x00XX00XX)
    public static final int STATUS_READY = 0x80;
    public static final int STATUS_ERASE_ERROR = 0x20;
    public static final int STATUS_PROG_ERROR = 0x10;
    public static final int STATUS_LOCK_ERROR = 0x02;

    // CFI01 Command Opcodes (extracted from low byte of 0x00XX00XX or 0xXX writes)
    public static final int CMD_READ_ARRAY = 0xFF;
    public static final int CMD_READ_ARRAY_ALT = 0x00;
    public static final int CMD_READ_ID = 0x90;
    public static final int CMD_CFI_QUERY = 0x98;
    public static final int CMD_READ_STATUS = 0x70;
    public static final int CMD_CLEAR_STATUS = 0x50;
    public static final int CMD_LOCK_SETUP = 0x60;
    public static final int CMD_BLOCK_ERASE = 0x20;
    public static final int CMD_WORD_PROGRAM = 0x40;
    public static final int CMD_WORD_PROGRAM_ALT = 0x10;
    public static final int CMD_WRITE_BUFFER = 0xE8;
    public static final int CMD_CONFIRM = 0xD0;
    public static final int CMD_LOCK_CONFIRM = 0x01;
    public static final int CMD_LOCK_DOWN_CONFIRM = 0x2F;

    // Read modes
    public static final int MODE_READ_ARRAY = 0;
    public static final int MODE_READ_ID = 1;
    public static final int MODE_CFI_QUERY = 2;
    public static final int MODE_READ_STATUS = 3;

    private static final byte[] ZERO_PAGE_4K = new byte[PAGE_SIZE];
    private static final byte[] FF_PAGE_4K = createFilledPage((byte) 0xFF);

    private static final String NBT_MODE = "pflashMode";
    private static final String NBT_WCYCLE = "pflashWcycle";
    private static final String NBT_ACTIVE_CMD = "pflashActiveCmd";
    private static final String NBT_STATUS = "pflashStatus";
    private static final String NBT_WBUF_REM = "pflashWbufRem";
    private static final String NBT_WBUF_CNT = "pflashWbufCnt";
    private static final String NBT_WBUF_OFFS = "pflashWbufOffs";
    private static final String NBT_WBUF_VALS_LO = "pflashWbufValsLo";
    private static final String NBT_WBUF_VALS_HI = "pflashWbufValsHi";
    private static final String NBT_WBUF_WIDTHS = "pflashWbufWidths";
    private static final String NBT_DIRTY = "pflashDirty";

    /**
     * Listener notified whenever CFI array-read mode changes or backing flash bytes are mutated,
     * allowing a Native C / TCG-JIT read-array mirror to stay 100% coherent with Java state.
     */
    public interface PFlashMirrorListener {

        void onArrayModeChanged(boolean arrayMode);

        void onBytesModified(int offset, byte[] data);

        void onRangeFilled(int offset, int len, byte fillByte);
    }

    /** Consumer for exporting non-default 64 KiB flash chunks to a native read-array mirror. */
    public interface Page64kConsumer {

        void accept(int offset, byte[] pageData64k);
    }

    /** Tri-state visitor over all 64 KiB flash chunks (uniform {@code 0x00}/{@code 0xFF} or mixed data). */
    public interface Page64kVisitor {

        void visitChunk64k(int chunkIndex, int offset, boolean uniform, byte fillByte, byte[] data);
    }

    /**
     * Immutable, thread-safe sparse 4 KiB page image shared across all VM instances for read-only
     * firmware ROM ({@code RISCV_VIRT_CODE.fd}) or cloned into writable NVRAM templates.
     */
    public static final class SharedReadOnlyImage {

        private final int sizeBytes;
        private final int pageCount;
        private final byte[][] pages;
        private final byte[] defaultFill;
        private final int allocatedPageCount;
        private final long crc32;

        private SharedReadOnlyImage(int sizeBytes, byte[][] pages, byte[] defaultFill, int allocatedPageCount,
            long crc32) {
            this.sizeBytes = sizeBytes;
            this.pageCount = pages.length;
            this.pages = pages;
            this.defaultFill = defaultFill;
            this.allocatedPageCount = allocatedPageCount;
            this.crc32 = crc32;
        }

        /**
         * Builds an immutable compacted sparse image from page arrays, collapsing any uniform
         * {@code 0x00} or {@code 0xFF} pages to {@code null} and computing exact whole-image CRC32.
         */
        public static SharedReadOnlyImage fromSparsePages(int sizeBytes, byte[][] srcPages, byte[] srcDefaultFill) {
            validateGeometry(sizeBytes);
            int expectedPages = sizeBytes >>> PAGE_SHIFT;
            if (srcPages == null || srcDefaultFill == null
                || srcPages.length != expectedPages
                || srcDefaultFill.length != expectedPages) {
                throw new IllegalArgumentException("Sparse page arrays do not match flash size " + sizeBytes);
            }
            byte[][] compacted = new byte[expectedPages][];
            byte[] fills = new byte[expectedPages];
            int allocated = 0;
            CRC32 crc = new CRC32();
            for (int p = 0; p < expectedPages; p++) {
                byte[] src = srcPages[p];
                if (src == null) {
                    byte fill = srcDefaultFill[p];
                    fills[p] = fill;
                    updateCrcUniform(crc, fill);
                } else {
                    if (src.length != PAGE_SIZE) {
                        throw new IllegalArgumentException("Invalid page length at page " + p + ": " + src.length);
                    }
                    int uniform = detectUniformFill(src);
                    if (uniform >= 0) {
                        byte fill = (byte) uniform;
                        fills[p] = fill;
                        updateCrcUniform(crc, fill);
                    } else {
                        byte[] copy = Arrays.copyOf(src, PAGE_SIZE);
                        compacted[p] = copy;
                        fills[p] = srcDefaultFill[p];
                        allocated++;
                        crc.update(copy, 0, PAGE_SIZE);
                    }
                }
            }
            return new SharedReadOnlyImage(sizeBytes, compacted, fills, allocated, crc.getValue());
        }

        public int getSizeBytes() {
            return sizeBytes;
        }

        public int getPageCount() {
            return pageCount;
        }

        public int getAllocatedPageCount() {
            return allocatedPageCount;
        }

        public long getCrc32() {
            return crc32;
        }

        public byte readRawByte(int offset) {
            if (offset < 0 || offset >= sizeBytes) {
                return (byte) 0xFF;
            }
            int p = offset >>> PAGE_SHIFT;
            byte[] pg = pages[p];
            return pg != null ? pg[offset & (PAGE_SIZE - 1)] : defaultFill[p];
        }

        public boolean isPageUniform(int pageIndex) {
            return pages[pageIndex] == null;
        }

        public byte getPageFillByte(int pageIndex) {
            return defaultFill[pageIndex];
        }

        public void copyPage(int pageIndex, byte[] dst, int dstOff) {
            byte[] pg = pages[pageIndex];
            if (pg != null) {
                System.arraycopy(pg, 0, dst, dstOff, PAGE_SIZE);
            } else {
                Arrays.fill(dst, dstOff, dstOff + PAGE_SIZE, defaultFill[pageIndex]);
            }
        }

        byte[][] sharedPagesRef() {
            return pages;
        }

        byte[] sharedDefaultFillRef() {
            return defaultFill;
        }

        byte[][] clonePages() {
            byte[][] out = new byte[pageCount][];
            for (int p = 0; p < pageCount; p++) {
                if (pages[p] != null) {
                    out[p] = Arrays.copyOf(pages[p], PAGE_SIZE);
                }
            }
            return out;
        }

        byte[] cloneDefaultFill() {
            return Arrays.copyOf(defaultFill, pageCount);
        }
    }

    private final long baseAddr;
    private final int sizeBytes;
    private final int pageCount;
    private final boolean readOnly;
    private final byte[] cfiTable;

    private byte[][] pages;
    private byte[] defaultFill;

    // CFI01 state machine registers
    private int mode = MODE_READ_ARRAY;
    private int wcycle;
    private int activeCmd;
    private int status = STATUS_READY;

    // Buffered write staging (0xE8 -> count-1 -> data writes -> 0xD0 confirm)
    private int writeBufRemaining;
    private int writeBufCount;
    private final long[] writeBufOffsets = new long[WRITE_BUFFER_MAX_WORDS];
    private final long[] writeBufValues = new long[WRITE_BUFFER_MAX_WORDS];
    private final byte[] writeBufWidths = new byte[WRITE_BUFFER_MAX_WORDS];

    // Dirty tracking for NVRAM persistence
    private volatile boolean dirty;
    private volatile long lastDirtyNanos;
    private long dirtyGeneration;

    // Optional Native C / JIT mirror sync listener
    private volatile PFlashMirrorListener mirrorListener;

    /**
     * Creates a read-only PFlash device sharing an immutable {@link SharedReadOnlyImage} with zero
     * extra per-VM ROM memory allocation.
     */
    public PFlashCfi01Device(long baseAddr, SharedReadOnlyImage readOnlyImage) {
        if (readOnlyImage == null) {
            throw new IllegalArgumentException("readOnlyImage must not be null");
        }
        this.baseAddr = baseAddr;
        this.sizeBytes = readOnlyImage.getSizeBytes();
        this.pageCount = readOnlyImage.getPageCount();
        this.readOnly = true;
        this.pages = readOnlyImage.sharedPagesRef();
        this.defaultFill = readOnlyImage.sharedDefaultFillRef();
        this.cfiTable = buildCfiTable(this.sizeBytes);
    }

    /**
     * Creates a writable or read-only PFlash device initialized from a {@link SharedReadOnlyImage}
     * template (cloning only non-uniform 4 KiB pages when writable).
     */
    public PFlashCfi01Device(long baseAddr, SharedReadOnlyImage template, boolean readOnly) {
        if (template == null) {
            throw new IllegalArgumentException("template must not be null");
        }
        this.baseAddr = baseAddr;
        this.sizeBytes = template.getSizeBytes();
        this.pageCount = template.getPageCount();
        this.readOnly = readOnly;
        if (readOnly) {
            this.pages = template.sharedPagesRef();
            this.defaultFill = template.sharedDefaultFillRef();
        } else {
            this.pages = template.clonePages();
            this.defaultFill = template.cloneDefaultFill();
        }
        this.cfiTable = buildCfiTable(this.sizeBytes);
    }

    /**
     * Creates a sparse PFlash device uniformly filled with {@code initialFill} (typically {@code 0xFF}
     * or {@code 0x00}).
     */
    public PFlashCfi01Device(long baseAddr, int sizeBytes, boolean readOnly, byte initialFill) {
        validateGeometry(sizeBytes);
        this.baseAddr = baseAddr;
        this.sizeBytes = sizeBytes;
        this.pageCount = sizeBytes >>> PAGE_SHIFT;
        this.readOnly = readOnly;
        this.pages = new byte[this.pageCount][];
        this.defaultFill = new byte[this.pageCount];
        Arrays.fill(this.defaultFill, initialFill);
        this.cfiTable = buildCfiTable(this.sizeBytes);
    }

    private static void validateGeometry(int sizeBytes) {
        if (sizeBytes < SECTOR_SIZE || (sizeBytes % SECTOR_SIZE) != 0 || (sizeBytes & (sizeBytes - 1)) != 0) {
            throw new IllegalArgumentException(
                "PFlash size must be a power-of-two multiple of 256 KiB sector size: " + sizeBytes);
        }
    }

    private static byte[] createFilledPage(byte fill) {
        byte[] page = new byte[PAGE_SIZE];
        Arrays.fill(page, fill);
        return page;
    }

    private static int detectUniformFill(byte[] page) {
        byte first = page[0];
        if (first != 0 && first != (byte) 0xFF) {
            return -1;
        }
        for (int i = 1; i < page.length; i++) {
            if (page[i] != first) {
                return -1;
            }
        }
        return first & 0xFF;
    }

    private static void updateCrcUniform(CRC32 crc, byte fill) {
        if (fill == 0) {
            crc.update(ZERO_PAGE_4K, 0, PAGE_SIZE);
        } else if (fill == (byte) 0xFF) {
            crc.update(FF_PAGE_4K, 0, PAGE_SIZE);
        } else {
            byte[] tmp = createFilledPage(fill);
            crc.update(tmp, 0, PAGE_SIZE);
        }
    }

    private static byte[] buildCfiTable(int sizeBytes) {
        byte[] t = new byte[0x40];
        t[0x00] = (byte) MANUFACTURER_ID;
        t[0x01] = (byte) DEVICE_ID;

        // CFI Query Identification String ("Q", "R", "Y" at word indices 0x10..0x12 -> byte offsets +0x40/+0x44/+0x48)
        t[0x10] = 'Q';
        t[0x11] = 'R';
        t[0x12] = 'Y';
        t[0x13] = 0x01; // Primary OEM Command Set: Intel/Sharp Extended (0x0001)
        t[0x14] = 0x00;
        t[0x15] = 0x31; // Primary Extended Query Table address (0x0031)
        t[0x16] = 0x00;
        t[0x17] = 0x00; // Alternate OEM Command Set: none
        t[0x18] = 0x00;
        t[0x19] = 0x00;
        t[0x1A] = 0x00;

        // System Interface String (matching QEMU pflash_cfi01)
        t[0x1B] = 0x45; // Vcc Min 4.5V
        t[0x1C] = 0x55; // Vcc Max 5.5V
        t[0x1D] = 0x00; // Vpp Min
        t[0x1E] = 0x00; // Vpp Max
        t[0x1F] = 0x01; // Typical single write timeout
        t[0x20] = 0x01; // Typical buffer write timeout
        t[0x21] = 0x01; // Typical block erase timeout
        t[0x22] = 0x00; // Typical chip erase timeout (not supported)
        t[0x23] = 0x00; // Max single write timeout
        t[0x24] = 0x00; // Max buffer write timeout
        t[0x25] = 0x00; // Max block erase timeout
        t[0x26] = 0x00; // Max chip erase timeout

        // Device Geometry Definition
        int deviceSizeLog2 = Integer.numberOfTrailingZeros(sizeBytes); // 25 for 32 MiB
        int numSectors = sizeBytes / SECTOR_SIZE; // 128 for 32 MiB
        int sectorBlocksMinus1 = numSectors - 1; // 127
        int sectorUnits256 = SECTOR_SIZE / 256; // 1024 = 0x0400

        t[0x27] = (byte) (deviceSizeLog2 & 0xFF);
        t[0x28] = 0x02; // Flash device interface: x8/x16 async
        t[0x29] = 0x00;
        t[0x2A] = 0x07; // Max multi-byte buffer write = 2^7 = 128 bytes (32 x 32-bit words)
        t[0x2B] = 0x00;
        t[0x2C] = 0x01; // Number of erase block regions = 1
        t[0x2D] = (byte) (sectorBlocksMinus1 & 0xFF);
        t[0x2E] = (byte) ((sectorBlocksMinus1 >>> 8) & 0xFF);
        t[0x2F] = (byte) (sectorUnits256 & 0xFF);
        t[0x30] = (byte) ((sectorUnits256 >>> 8) & 0xFF);

        // Intel Primary Vendor-Specific Extended Query Table ("PRI" v1.0)
        t[0x31] = 'P';
        t[0x32] = 'R';
        t[0x33] = 'I';
        t[0x34] = '1';
        t[0x35] = '0';
        t[0x3F] = 0x01;
        return t;
    }

    private static int interleaveByte(int b) {
        int v = b & 0xFF;
        return (v << 16) | v;
    }

    // -------------------------------------------------------------------------
    // Configuration, Dirty Tracking & Mirror Listener API
    // -------------------------------------------------------------------------

    @Override
    public long getBaseAddress() {
        return baseAddr;
    }

    @Override
    public long getSize() {
        return sizeBytes;
    }

    public int getSizeBytes() {
        return sizeBytes;
    }

    public int getPageCount() {
        return pageCount;
    }

    public boolean isReadOnly() {
        return readOnly;
    }

    public synchronized boolean isArrayMode() {
        return mode == MODE_READ_ARRAY && wcycle == 0;
    }

    public synchronized int getCfiMode() {
        return mode;
    }

    public synchronized int getStatusRegister() {
        return status & 0xFF;
    }

    public boolean isDirty() {
        return dirty;
    }

    public long getLastDirtyNanos() {
        return lastDirtyNanos;
    }

    public synchronized long getDirtyGeneration() {
        return this.dirtyGeneration;
    }

    public synchronized void clearDirty() {
        this.dirty = false;
    }

    /**
     * Clears the dirty flag ONLY if no flash mutation has occurred since {@code expectedGen} was
     * captured under {@code synchronized (this)}, returning {@code true} if the flag was cleared.
     */
    public synchronized boolean clearDirtyIfGenerationMatches(long expectedGen) {
        if (this.dirtyGeneration == expectedGen) {
            this.dirty = false;
            return true;
        }
        return false;
    }

    public synchronized void markDirty() {
        this.dirty = true;
        this.lastDirtyNanos = System.nanoTime();
        this.dirtyGeneration++;
    }

    public void setMirrorListener(PFlashMirrorListener listener) {
        this.mirrorListener = listener;
    }

    public PFlashMirrorListener getMirrorListener() {
        return this.mirrorListener;
    }

    public synchronized int getAllocatedPageCount() {
        int count = 0;
        for (int p = 0; p < pageCount; p++) {
            if (pages[p] != null) {
                count++;
            }
        }
        return count;
    }

    /**
     * Reads a raw backing flash byte directly, bypassing CFI query/ID/status modes (used for
     * checksums, NVRAM validation, and serialization).
     */
    public synchronized byte readRawByte(int offset) {
        if (offset < 0 || offset >= sizeBytes) {
            return (byte) 0xFF;
        }
        int p = offset >>> PAGE_SHIFT;
        byte[] pg = pages[p];
        return pg != null ? pg[offset & (PAGE_SIZE - 1)] : defaultFill[p];
    }

    /** Copies raw backing bytes directly (bypassing CFI command mode). */
    public synchronized void readRawBytes(int offset, byte[] dst, int dstOff, int len) {
        if (offset < 0 || len < 0 || offset > sizeBytes - len) {
            throw new IllegalArgumentException("Out-of-bounds raw read: off=" + offset + " len=" + len);
        }
        int remaining = len;
        int curOff = offset;
        int outPos = dstOff;
        while (remaining > 0) {
            int p = curOff >>> PAGE_SHIFT;
            int inPage = curOff & (PAGE_SIZE - 1);
            int step = Math.min(remaining, PAGE_SIZE - inPage);
            byte[] pg = pages[p];
            if (pg != null) {
                System.arraycopy(pg, inPage, dst, outPos, step);
            } else {
                Arrays.fill(dst, outPos, outPos + step, defaultFill[p]);
            }
            curOff += step;
            outPos += step;
            remaining -= step;
        }
    }

    /** Returns {@code true} if 4 KiB page {@code pageIndex} is uniformly filled with one byte. */
    public synchronized boolean isPageUniform(int pageIndex) {
        return pages[pageIndex] == null;
    }

    /**
     * Classifies 4 KiB page {@code pageIndex} for tri-state sparse persistence:
     * returns {@code 0} if all {@code 0x00}, {@code 1} if all {@code 0xFF}, or {@code 2} if mixed.
     */
    public synchronized int classifyPageTriState(int pageIndex) {
        byte[] pg = pages[pageIndex];
        if (pg == null) {
            byte fill = defaultFill[pageIndex];
            if (fill == 0) {
                return 0;
            }
            if (fill == (byte) 0xFF) {
                return 1;
            }
            return 2;
        }
        int uniform = detectUniformFill(pg);
        if (uniform == 0) {
            return 0;
        }
        if (uniform == 0xFF) {
            return 1;
        }
        return 2;
    }

    /** Copies the 4 KiB contents of {@code pageIndex} into {@code dst[dstOff .. dstOff + 4096)}. */
    public synchronized void copyPage(int pageIndex, byte[] dst, int dstOff) {
        byte[] pg = pages[pageIndex];
        if (pg != null) {
            System.arraycopy(pg, 0, dst, dstOff, PAGE_SIZE);
        } else {
            Arrays.fill(dst, dstOff, dstOff + PAGE_SIZE, defaultFill[pageIndex]);
        }
    }

    /** Computes standard CRC32 over the full raw flash array without allocating a 32 MiB buffer. */
    public synchronized long computeCrc32() {
        CRC32 crc = new CRC32();
        for (int p = 0; p < pageCount; p++) {
            byte[] pg = pages[p];
            if (pg != null) {
                crc.update(pg, 0, PAGE_SIZE);
            } else {
                updateCrcUniform(crc, defaultFill[p]);
            }
        }
        return crc.getValue();
    }

    /**
     * Replaces the writable backing pages atomically (used by {@code UefiNvramStore} and pristine
     * template resets) and synchronizes any attached {@link PFlashMirrorListener}.
     */
    public synchronized void loadSparsePages(byte[][] newPages, byte[] newDefaultFill, boolean clearDirtyFlag) {
        if (readOnly) {
            throw new IllegalStateException("Cannot replace backing pages on read-only PFlash device");
        }
        if (newPages == null || newDefaultFill == null
            || newPages.length != pageCount
            || newDefaultFill.length != pageCount) {
            throw new IllegalArgumentException("Sparse page arrays do not match flash pageCount " + pageCount);
        }
        byte[][] copiedPages = new byte[pageCount][];
        byte[] copiedFills = new byte[pageCount];
        for (int p = 0; p < pageCount; p++) {
            byte[] src = newPages[p];
            if (src == null) {
                copiedFills[p] = newDefaultFill[p];
            } else {
                if (src.length != PAGE_SIZE) {
                    throw new IllegalArgumentException("Invalid page length at page " + p);
                }
                int uniform = detectUniformFill(src);
                if (uniform >= 0) {
                    copiedFills[p] = (byte) uniform;
                } else {
                    copiedPages[p] = Arrays.copyOf(src, PAGE_SIZE);
                    copiedFills[p] = newDefaultFill[p];
                }
            }
        }
        this.pages = copiedPages;
        this.defaultFill = copiedFills;
        this.dirtyGeneration++;
        if (clearDirtyFlag) {
            this.dirty = false;
        } else {
            this.dirty = true;
            this.lastDirtyNanos = System.nanoTime();
        }
        syncFullBackingToListenerLocked();
    }

    /** Replaces writable backing pages from an immutable {@link SharedReadOnlyImage} template. */
    public synchronized void loadFromTemplate(SharedReadOnlyImage template, boolean clearDirtyFlag) {
        if (readOnly) {
            throw new IllegalStateException("Cannot overwrite read-only PFlash device");
        }
        if (template == null || template.getSizeBytes() != this.sizeBytes) {
            throw new IllegalArgumentException("Template size mismatch");
        }
        this.pages = template.clonePages();
        this.defaultFill = template.cloneDefaultFill();
        this.dirtyGeneration++;
        if (clearDirtyFlag) {
            this.dirty = false;
        } else {
            this.dirty = true;
            this.lastDirtyNanos = System.nanoTime();
        }
        syncFullBackingToListenerLocked();
    }

    private void syncFullBackingToListenerLocked() {
        PFlashMirrorListener listener = this.mirrorListener;
        if (listener == null) {
            return;
        }
        // Coalesce contiguous uniform runs and send literal pages for mixed pages.
        int p = 0;
        while (p < pageCount) {
            if (pages[p] == null) {
                byte fill = defaultFill[p];
                int start = p;
                p++;
                while (p < pageCount && pages[p] == null && defaultFill[p] == fill) {
                    p++;
                }
                listener.onRangeFilled(start << PAGE_SHIFT, (p - start) << PAGE_SHIFT, fill);
            } else {
                listener.onBytesModified(p << PAGE_SHIFT, Arrays.copyOf(pages[p], PAGE_SIZE));
                p++;
            }
        }
    }

    /**
     * Exports every 64 KiB chunk whose bytes differ from uniform {@code 0x00} to {@code consumer},
     * returning the number of exported 64 KiB chunks.
     */
    public synchronized int exportNonDefault64kPages(Page64kConsumer consumer) {
        return exportNonDefault64kPages((byte) 0x00, consumer);
    }

    /**
     * Exports every 64 KiB chunk whose bytes differ from uniform {@code defaultFillByte} to
     * {@code consumer}, returning the number of exported 64 KiB chunks.
     */
    public synchronized int exportNonDefault64kPages(byte defaultFillByte, Page64kConsumer consumer) {
        if (consumer == null) {
            throw new IllegalArgumentException("consumer must not be null");
        }
        int numChunks = sizeBytes / CHUNK_64K_SIZE;
        byte[] buf = new byte[CHUNK_64K_SIZE];
        int exported = 0;
        for (int c = 0; c < numChunks; c++) {
            int firstPage = c * PAGES_PER_64K;
            boolean matchesDefault = true;
            for (int k = 0; k < PAGES_PER_64K; k++) {
                int p = firstPage + k;
                if (pages[p] != null || defaultFill[p] != defaultFillByte) {
                    matchesDefault = false;
                    break;
                }
            }
            if (matchesDefault) {
                continue;
            }
            for (int k = 0; k < PAGES_PER_64K; k++) {
                copyPage(firstPage + k, buf, k * PAGE_SIZE);
            }
            consumer.accept(c * CHUNK_64K_SIZE, buf);
            exported++;
        }
        return exported;
    }

    /**
     * Visits every 64 KiB chunk in order, distinguishing uniform ({@code 0x00}/{@code 0xFF}) chunks
     * from mixed-data chunks so a native mirror can share static uniform pages with zero RAM waste.
     */
    public synchronized void visit64kChunks(Page64kVisitor visitor) {
        if (visitor == null) {
            throw new IllegalArgumentException("visitor must not be null");
        }
        int numChunks = sizeBytes / CHUNK_64K_SIZE;
        byte[] buf = new byte[CHUNK_64K_SIZE];
        for (int c = 0; c < numChunks; c++) {
            int firstPage = c * PAGES_PER_64K;
            boolean uniform = (pages[firstPage] == null);
            byte fill = defaultFill[firstPage];
            if (uniform) {
                for (int k = 1; k < PAGES_PER_64K; k++) {
                    int p = firstPage + k;
                    if (pages[p] != null || defaultFill[p] != fill) {
                        uniform = false;
                        break;
                    }
                }
            }
            if (uniform) {
                visitor.visitChunk64k(c, c * CHUNK_64K_SIZE, true, fill, null);
            } else {
                for (int k = 0; k < PAGES_PER_64K; k++) {
                    copyPage(firstPage + k, buf, k * PAGE_SIZE);
                }
                visitor.visitChunk64k(c, c * CHUNK_64K_SIZE, false, (byte) 0, buf);
            }
        }
    }

    // -------------------------------------------------------------------------
    // MmioDevice Reads (8 / 16 / 32 / 64-bit, aligned & unaligned)
    // -------------------------------------------------------------------------

    private int readNonArrayWord32Locked(long alignedOffset) {
        if (wcycle > 0 || mode == MODE_READ_STATUS) {
            return interleaveByte(status);
        }
        if (mode == MODE_READ_ID) {
            long blockWordOff = alignedOffset & ((long) SECTOR_SIZE - 1L);
            if (blockWordOff == 0x00L) {
                return interleaveByte(MANUFACTURER_ID);
            }
            if (blockWordOff == 0x04L) {
                return interleaveByte(DEVICE_ID);
            }
            if (blockWordOff == 0x08L) {
                return 0x0000_0000; // Block unlocked
            }
            return 0x0000_0000;
        }
        if (mode == MODE_CFI_QUERY) {
            long wordIdx = (alignedOffset & ((long) SECTOR_SIZE - 1L)) >>> 2;
            if (wordIdx >= 0L && wordIdx < cfiTable.length) {
                return interleaveByte(cfiTable[(int) wordIdx] & 0xFF);
            }
            return 0x0000_0000;
        }
        return 0x0000_0000;
    }

    private int readArrayByteLocked(int offset) {
        if (offset < 0 || offset >= sizeBytes) {
            return 0xFF;
        }
        int p = offset >>> PAGE_SHIFT;
        byte[] pg = pages[p];
        return (pg != null ? pg[offset & (PAGE_SIZE - 1)] : defaultFill[p]) & 0xFF;
    }

    @Override
    public synchronized int read8(long offset) {
        if (offset < 0L || offset >= (long) sizeBytes) {
            return 0xFF;
        }
        if (isArrayMode()) {
            return readArrayByteLocked((int) offset);
        }
        int word = readNonArrayWord32Locked(offset & ~3L);
        int shift = (int) ((offset & 3L) * 8L);
        return (word >>> shift) & 0xFF;
    }

    @Override
    public synchronized int read16(long offset) {
        if (offset < 0L || offset + 2L > (long) sizeBytes) {
            return 0xFFFF;
        }
        if (isArrayMode()) {
            int off = (int) offset;
            return readArrayByteLocked(off) | (readArrayByteLocked(off + 1) << 8);
        }
        return read8(offset) | (read8(offset + 1L) << 8);
    }

    @Override
    public synchronized int read32(long offset) {
        if (offset < 0L || offset + 4L > (long) sizeBytes) {
            return -1;
        }
        if (isArrayMode()) {
            int off = (int) offset;
            return readArrayByteLocked(off) | (readArrayByteLocked(off + 1) << 8)
                | (readArrayByteLocked(off + 2) << 16)
                | (readArrayByteLocked(off + 3) << 24);
        }
        if ((offset & 3L) == 0L) {
            return readNonArrayWord32Locked(offset);
        }
        return read8(offset) | (read8(offset + 1L) << 8) | (read8(offset + 2L) << 16) | (read8(offset + 3L) << 24);
    }

    @Override
    public synchronized long read64(long offset) {
        if (offset < 0L || offset + 8L > (long) sizeBytes) {
            return -1L;
        }
        long lo = read32(offset) & 0xFFFF_FFFFL;
        long hi = read32(offset + 4L) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    // -------------------------------------------------------------------------
    // MmioDevice Writes & Intel CFI01 Command State Machine
    // -------------------------------------------------------------------------

    @Override
    public synchronized void write8(long offset, int value) {
        handleWriteLocked(offset, 1, value & 0xFFL);
    }

    @Override
    public synchronized void write16(long offset, int value) {
        handleWriteLocked(offset, 2, value & 0xFFFFL);
    }

    @Override
    public synchronized void write32(long offset, int value) {
        handleWriteLocked(offset, 4, value & 0xFFFF_FFFFL);
    }

    @Override
    public synchronized void write64(long offset, long value) {
        // In buffered-write data phase, a 64-bit store supplies two consecutive 32-bit bus words.
        if (wcycle == 2 && activeCmd == CMD_WRITE_BUFFER && writeBufRemaining >= 2) {
            handleWriteLocked(offset, 4, value & 0xFFFF_FFFFL);
            handleWriteLocked(offset + 4L, 4, (value >>> 32) & 0xFFFF_FFFFL);
            return;
        }
        handleWriteLocked(offset, 8, value);
    }

    private void handleWriteLocked(long offset, int width, long value) {
        if (offset < 0L || offset + (long) width > (long) sizeBytes) {
            return;
        }
        boolean prevArrayMode = isArrayMode();

        if (wcycle == 0) {
            int cmd = (int) (value & 0xFFL);
            switch (cmd) {
                case CMD_READ_ARRAY:
                case CMD_READ_ARRAY_ALT:
                    mode = MODE_READ_ARRAY;
                    activeCmd = 0;
                    wcycle = 0;
                    break;
                case CMD_READ_ID:
                    mode = MODE_READ_ID;
                    activeCmd = CMD_READ_ID;
                    wcycle = 0;
                    break;
                case CMD_CFI_QUERY:
                    mode = MODE_CFI_QUERY;
                    activeCmd = CMD_CFI_QUERY;
                    wcycle = 0;
                    break;
                case CMD_READ_STATUS:
                    mode = MODE_READ_STATUS;
                    activeCmd = CMD_READ_STATUS;
                    wcycle = 0;
                    break;
                case CMD_CLEAR_STATUS:
                    status = STATUS_READY;
                    mode = MODE_READ_ARRAY;
                    activeCmd = 0;
                    wcycle = 0;
                    break;
                case CMD_LOCK_SETUP:
                    activeCmd = CMD_LOCK_SETUP;
                    mode = MODE_READ_STATUS;
                    wcycle = 1;
                    status |= STATUS_READY;
                    break;
                case CMD_BLOCK_ERASE:
                    activeCmd = CMD_BLOCK_ERASE;
                    mode = MODE_READ_STATUS;
                    wcycle = 1;
                    status |= STATUS_READY;
                    break;
                case CMD_WORD_PROGRAM:
                case CMD_WORD_PROGRAM_ALT:
                    activeCmd = CMD_WORD_PROGRAM;
                    mode = MODE_READ_STATUS;
                    wcycle = 1;
                    status |= STATUS_READY;
                    break;
                case CMD_WRITE_BUFFER:
                    activeCmd = CMD_WRITE_BUFFER;
                    mode = MODE_READ_STATUS;
                    wcycle = 1;
                    writeBufRemaining = 0;
                    writeBufCount = 0;
                    status |= STATUS_READY;
                    break;
                default:
                    // Unrecognized command returns cleanly to Read Array mode.
                    mode = MODE_READ_ARRAY;
                    activeCmd = 0;
                    wcycle = 0;
                    break;
            }
        } else if (wcycle == 1) {
            if (activeCmd == CMD_LOCK_SETUP) {
                int confirm = (int) (value & 0xFFL);
                if (confirm == CMD_CONFIRM || confirm == CMD_LOCK_CONFIRM || confirm == CMD_LOCK_DOWN_CONFIRM) {
                    status = STATUS_READY;
                    mode = MODE_READ_STATUS;
                } else if (confirm == CMD_READ_ARRAY) {
                    mode = MODE_READ_ARRAY;
                } else {
                    status = STATUS_READY | STATUS_PROG_ERROR;
                    mode = MODE_READ_STATUS;
                }
                wcycle = 0;
                activeCmd = 0;
            } else if (activeCmd == CMD_BLOCK_ERASE) {
                int confirm = (int) (value & 0xFFL);
                if (confirm == CMD_CONFIRM) {
                    if (readOnly) {
                        status = STATUS_READY | STATUS_PROG_ERROR;
                    } else {
                        int sectorOffset = (int) (offset & ~((long) SECTOR_SIZE - 1L));
                        eraseSectorLocked(sectorOffset);
                        status = STATUS_READY;
                    }
                    mode = MODE_READ_STATUS;
                } else if (confirm == CMD_READ_ARRAY) {
                    mode = MODE_READ_ARRAY;
                } else {
                    status = STATUS_READY | STATUS_ERASE_ERROR | STATUS_PROG_ERROR;
                    mode = MODE_READ_STATUS;
                }
                wcycle = 0;
                activeCmd = 0;
            } else if (activeCmd == CMD_WORD_PROGRAM) {
                if (readOnly) {
                    status = STATUS_READY | STATUS_PROG_ERROR;
                } else {
                    programBytesLocked((int) offset, width, value);
                    status = STATUS_READY;
                }
                wcycle = 0;
                activeCmd = 0;
                mode = MODE_READ_STATUS;
            } else if (activeCmd == CMD_WRITE_BUFFER) {
                int countMinus1 = (width == 1) ? ((int) (value & 0xFFL)) : ((int) (value & 0xFFFFL));
                if (countMinus1 < 0 || countMinus1 >= WRITE_BUFFER_MAX_WORDS) {
                    status = STATUS_READY | STATUS_PROG_ERROR;
                    wcycle = 0;
                    activeCmd = 0;
                    mode = MODE_READ_STATUS;
                } else {
                    writeBufRemaining = countMinus1 + 1;
                    writeBufCount = 0;
                    wcycle = 2;
                }
            } else {
                wcycle = 0;
                activeCmd = 0;
                mode = MODE_READ_ARRAY;
            }
        } else if (wcycle == 2 && activeCmd == CMD_WRITE_BUFFER) {
            if (writeBufCount < WRITE_BUFFER_MAX_WORDS) {
                writeBufOffsets[writeBufCount] = offset;
                writeBufValues[writeBufCount] = value;
                writeBufWidths[writeBufCount] = (byte) width;
                writeBufCount++;
            }
            writeBufRemaining--;
            if (writeBufRemaining <= 0) {
                wcycle = 3;
            }
        } else if (wcycle == 3 && activeCmd == CMD_WRITE_BUFFER) {
            int confirm = (int) (value & 0xFFL);
            if (confirm == CMD_CONFIRM) {
                if (readOnly) {
                    status = STATUS_READY | STATUS_PROG_ERROR;
                } else {
                    commitWriteBufferLocked();
                    status = STATUS_READY;
                }
                mode = MODE_READ_STATUS;
            } else if (confirm == CMD_READ_ARRAY) {
                mode = MODE_READ_ARRAY;
            } else {
                status = STATUS_READY | STATUS_PROG_ERROR;
                mode = MODE_READ_STATUS;
            }
            writeBufCount = 0;
            writeBufRemaining = 0;
            wcycle = 0;
            activeCmd = 0;
        } else {
            wcycle = 0;
            activeCmd = 0;
            mode = MODE_READ_ARRAY;
        }

        boolean newArrayMode = isArrayMode();
        if (prevArrayMode != newArrayMode) {
            PFlashMirrorListener listener = this.mirrorListener;
            if (listener != null) {
                listener.onArrayModeChanged(newArrayMode);
            }
        }
    }

    private void eraseSectorLocked(int sectorOffset) {
        int startPage = sectorOffset >>> PAGE_SHIFT;
        int pagesInSector = SECTOR_SIZE >>> PAGE_SHIFT;
        for (int p = startPage; p < startPage + pagesInSector; p++) {
            pages[p] = null;
            defaultFill[p] = (byte) 0xFF;
        }
        this.dirty = true;
        this.lastDirtyNanos = System.nanoTime();
        this.dirtyGeneration++;
        PFlashMirrorListener listener = this.mirrorListener;
        if (listener != null) {
            listener.onRangeFilled(sectorOffset, SECTOR_SIZE, (byte) 0xFF);
        }
    }

    private byte[] ensureWritablePageLocked(int pageIndex) {
        byte[] pg = pages[pageIndex];
        if (pg == null) {
            pg = new byte[PAGE_SIZE];
            Arrays.fill(pg, defaultFill[pageIndex]);
            pages[pageIndex] = pg;
        }
        return pg;
    }

    /**
     * Programs {@code width} little-endian bytes at {@code offset} using NOR flash bitwise-AND
     * ({@code old & new}) semantics, returning the resulting programmed bytes.
     */
    private byte[] applyNorProgramNoNotifyLocked(int offset, int width, long value) {
        byte[] result = new byte[width];
        for (int i = 0; i < width; i++) {
            int pos = offset + i;
            if (pos < 0 || pos >= sizeBytes) {
                continue;
            }
            byte newByte = (byte) ((value >>> (i * 8)) & 0xFFL);
            int p = pos >>> PAGE_SHIFT;
            int inPage = pos & (PAGE_SIZE - 1);
            byte[] pg = pages[p];
            byte oldByte = (pg != null) ? pg[inPage] : defaultFill[p];
            byte programmed = (byte) (oldByte & newByte);
            if (programmed != oldByte) {
                byte[] writable = ensureWritablePageLocked(p);
                writable[inPage] = programmed;
            }
            result[i] = programmed;
        }
        return result;
    }

    private void programBytesLocked(int offset, int width, long value) {
        byte[] programmed = applyNorProgramNoNotifyLocked(offset, width, value);
        this.dirty = true;
        this.lastDirtyNanos = System.nanoTime();
        this.dirtyGeneration++;
        PFlashMirrorListener listener = this.mirrorListener;
        if (listener != null) {
            listener.onBytesModified(offset, programmed);
        }
    }

    private void commitWriteBufferLocked() {
        if (writeBufCount <= 0) {
            return;
        }
        // Check whether all staged entries are contiguous in ascending offset order for a single mirror update.
        boolean contiguous = true;
        int totalBytes = 0;
        long expectedOff = writeBufOffsets[0];
        for (int i = 0; i < writeBufCount; i++) {
            int w = writeBufWidths[i] & 0xFF;
            if (writeBufOffsets[i] != expectedOff) {
                contiguous = false;
            }
            expectedOff += w;
            totalBytes += w;
        }

        PFlashMirrorListener listener = this.mirrorListener;
        if (contiguous && totalBytes > 0) {
            byte[] combined = new byte[totalBytes];
            int cursor = 0;
            for (int i = 0; i < writeBufCount; i++) {
                int off = (int) writeBufOffsets[i];
                int w = writeBufWidths[i] & 0xFF;
                byte[] res = applyNorProgramNoNotifyLocked(off, w, writeBufValues[i]);
                System.arraycopy(res, 0, combined, cursor, w);
                cursor += w;
            }
            this.dirty = true;
            this.lastDirtyNanos = System.nanoTime();
            this.dirtyGeneration++;
            if (listener != null) {
                listener.onBytesModified((int) writeBufOffsets[0], combined);
            }
        } else {
            this.dirty = true;
            this.lastDirtyNanos = System.nanoTime();
            this.dirtyGeneration++;
            for (int i = 0; i < writeBufCount; i++) {
                int off = (int) writeBufOffsets[i];
                int w = writeBufWidths[i] & 0xFF;
                byte[] res = applyNorProgramNoNotifyLocked(off, w, writeBufValues[i]);
                if (listener != null) {
                    listener.onBytesModified(off, res);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Reset & NBT Snapshot State Serialization
    // -------------------------------------------------------------------------

    @Override
    public synchronized void reset() {
        boolean prevArrayMode = isArrayMode();
        mode = MODE_READ_ARRAY;
        wcycle = 0;
        activeCmd = 0;
        status = STATUS_READY;
        writeBufRemaining = 0;
        writeBufCount = 0;
        Arrays.fill(writeBufOffsets, 0L);
        Arrays.fill(writeBufValues, 0L);
        Arrays.fill(writeBufWidths, (byte) 0);
        if (!prevArrayMode) {
            PFlashMirrorListener listener = this.mirrorListener;
            if (listener != null) {
                listener.onArrayModeChanged(true);
            }
        }
    }

    /** Convenience helper returning a fresh NBT compound populated with CFI state. */
    public NBTTagCompound saveState() {
        NBTTagCompound tag = new NBTTagCompound();
        save(tag);
        return tag;
    }

    /** Convenience alias for {@link #load(NBTTagCompound)}. */
    public void loadState(NBTTagCompound nbt) {
        if (nbt != null) {
            load(nbt);
        }
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_MODE, mode);
        nbt.setInteger(NBT_WCYCLE, wcycle);
        nbt.setInteger(NBT_ACTIVE_CMD, activeCmd);
        nbt.setInteger(NBT_STATUS, status);
        nbt.setInteger(NBT_WBUF_REM, writeBufRemaining);
        nbt.setInteger(NBT_WBUF_CNT, writeBufCount);
        nbt.setBoolean(NBT_DIRTY, dirty);
        if (writeBufCount > 0) {
            int[] offs = new int[writeBufCount];
            int[] valsLo = new int[writeBufCount];
            int[] valsHi = new int[writeBufCount];
            byte[] widths = new byte[writeBufCount];
            for (int i = 0; i < writeBufCount; i++) {
                offs[i] = (int) writeBufOffsets[i];
                valsLo[i] = (int) writeBufValues[i];
                valsHi[i] = (int) (writeBufValues[i] >>> 32);
                widths[i] = writeBufWidths[i];
            }
            nbt.setIntArray(NBT_WBUF_OFFS, offs);
            nbt.setIntArray(NBT_WBUF_VALS_LO, valsLo);
            nbt.setIntArray(NBT_WBUF_VALS_HI, valsHi);
            nbt.setByteArray(NBT_WBUF_WIDTHS, widths);
        }
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        boolean prevArrayMode = isArrayMode();
        mode = nbt.hasKey(NBT_MODE) ? nbt.getInteger(NBT_MODE) : MODE_READ_ARRAY;
        if (mode < MODE_READ_ARRAY || mode > MODE_READ_STATUS) {
            mode = MODE_READ_ARRAY;
        }
        wcycle = nbt.hasKey(NBT_WCYCLE) ? nbt.getInteger(NBT_WCYCLE) : 0;
        if (wcycle < 0 || wcycle > 3) {
            wcycle = 0;
        }
        activeCmd = nbt.hasKey(NBT_ACTIVE_CMD) ? (nbt.getInteger(NBT_ACTIVE_CMD) & 0xFF) : 0;
        status = nbt.hasKey(NBT_STATUS) ? (nbt.getInteger(NBT_STATUS) & 0xFF) : STATUS_READY;
        writeBufRemaining = nbt.hasKey(NBT_WBUF_REM) ? Math.max(0, nbt.getInteger(NBT_WBUF_REM)) : 0;
        int cnt = nbt.hasKey(NBT_WBUF_CNT) ? nbt.getInteger(NBT_WBUF_CNT) : 0;
        writeBufCount = Math.max(0, Math.min(cnt, WRITE_BUFFER_MAX_WORDS));
        Arrays.fill(writeBufOffsets, 0L);
        Arrays.fill(writeBufValues, 0L);
        Arrays.fill(writeBufWidths, (byte) 0);
        if (writeBufCount > 0) {
            int[] offs = nbt.getIntArray(NBT_WBUF_OFFS);
            int[] valsLo = nbt.getIntArray(NBT_WBUF_VALS_LO);
            int[] valsHi = nbt.getIntArray(NBT_WBUF_VALS_HI);
            byte[] widths = nbt.getByteArray(NBT_WBUF_WIDTHS);
            int avail = Math.min(
                writeBufCount,
                Math.min(
                    offs != null ? offs.length : 0,
                    Math.min(
                        valsLo != null ? valsLo.length : 0,
                        Math.min(valsHi != null ? valsHi.length : 0, widths != null ? widths.length : 0))));
            writeBufCount = avail;
            for (int i = 0; i < avail; i++) {
                writeBufOffsets[i] = offs[i] & 0xFFFF_FFFFL;
                writeBufValues[i] = (valsLo[i] & 0xFFFF_FFFFL) | ((valsHi[i] & 0xFFFF_FFFFL) << 32);
                writeBufWidths[i] = widths[i];
            }
        }
        dirty = !readOnly && nbt.getBoolean(NBT_DIRTY);
        if (dirty) {
            lastDirtyNanos = System.nanoTime();
            dirtyGeneration++;
        }
        boolean newArrayMode = isArrayMode();
        if (prevArrayMode != newArrayMode) {
            PFlashMirrorListener listener = this.mirrorListener;
            if (listener != null) {
                listener.onArrayModeChanged(newArrayMode);
            }
        }
    }
}
