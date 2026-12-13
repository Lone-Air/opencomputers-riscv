package com.ocriscv.cpu;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Sparse demand-paged little-endian guest physical RAM mapped at {@link #RAM_BASE}.
 *
 * <p>
 * Memory is backed by 64 KiB pages allocated on demand on first write, allowing large
 * guest RAM configurations (up to 1 GiB+) without wasting JVM heap or stalling NBT saves.
 * Supports NBT persistence using a compact sparse zlib format as well as backward-compatible
 * loading of legacy flat {@code ramZlib} saves.
 */
public final class RamMemory {

    /** Standard RISC-V physical RAM base address (compatible with QEMU virt / standard linker scripts). */
    public static final long RAM_BASE = 0x8000_0000L;

    /** Bit shift for 64 KiB backing pages ({@code 1 << 16 = 65536} bytes). */
    public static final int PAGE_SHIFT = 16;

    /** Backing page size in bytes (64 KiB). */
    public static final int PAGE_SIZE = 1 << PAGE_SHIFT;

    private static final int PAGE_MASK = PAGE_SIZE - 1;

    /** Maximum supported logical guest RAM size (16 GiB). */
    public static final long MAX_RAM_BYTES = 16L * 1024L * 1024L * 1024L;

    private static final String NBT_SIZE = "ramSize";
    private static final String NBT_SIZE_LONG = "ramSizeLong";
    private static final String NBT_LEGACY_DATA = "ramZlib";
    private static final String NBT_SPARSE_DATA = "ramSparseZlib";

    private final long baseAddress;
    private long sizeBytes;
    private byte[][] pages;
    private volatile long nativeHandle;
    private volatile NativeExecutionSession.HandleGuard nativeGuard;

    public RamMemory(int sizeBytes) {
        this(RAM_BASE, (long) sizeBytes);
    }

    public RamMemory(long baseAddress, int sizeBytes) {
        this(baseAddress, (long) sizeBytes);
    }

    public RamMemory(long baseAddress, long sizeBytes) {
        if (sizeBytes < 0L || sizeBytes > MAX_RAM_BYTES) {
            throw new IllegalArgumentException("RAM size out of range [0, " + MAX_RAM_BYTES + "]: " + sizeBytes);
        }
        this.baseAddress = baseAddress;
        this.sizeBytes = sizeBytes;
        this.pages = new byte[pageCountForSize(sizeBytes)][];
    }

    private static int pageCountForSize(long sizeBytes) {
        if (sizeBytes <= 0L) {
            return 0;
        }
        return (int) ((sizeBytes + PAGE_SIZE - 1L) >>> PAGE_SHIFT);
    }

    private int pageLength(int pageIndex) {
        long remaining = sizeBytes - (((long) pageIndex) << PAGE_SHIFT);
        return (int) Math.min((long) PAGE_SIZE, remaining);
    }

    private byte[] getOrAllocPage(int pageIndex) {
        byte[] page = pages[pageIndex];
        if (page == null) {
            page = new byte[pageLength(pageIndex)];
            pages[pageIndex] = page;
        }
        return page;
    }

    private int readByteUnchecked(long off) {
        byte[] page = pages[(int) (off >>> PAGE_SHIFT)];
        return page == null ? 0 : (page[(int) (off & PAGE_MASK)] & 0xFF);
    }

    private void writeByteUnchecked(long off, byte value) {
        byte[] page = getOrAllocPage((int) (off >>> PAGE_SHIFT));
        page[(int) (off & PAGE_MASK)] = value;
    }

    public long getBaseAddress() {
        return baseAddress;
    }

    /**
     * Returns logical guest RAM size clamped to signed 32-bit {@code int} for legacy callers.
     * Prefer {@link #getSizeBytes()} for full 64-bit RAM configurations (&gt;= 2 GiB).
     */
    public int getSize() {
        return (int) Math.min(sizeBytes, (long) Integer.MAX_VALUE);
    }

    /**
     * Returns full 64-bit logical guest RAM size in bytes (supports up to {@link #MAX_RAM_BYTES}).
     */
    public long getSizeBytes() {
        return sizeBytes;
    }

    public boolean isNativeBacked() {
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        return guard != null && guard.handle != 0L;
    }

    public long getNativeHandle() {
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        return guard != null ? guard.handle : 0L;
    }

    /**
     * Attaches a {@link NativeExecutionSession} so all subsequent RAM accesses share its
     * lifecycle lock and can never race {@link NativeExecutionSession#close()}.
     */
    public void attachNativeSession(NativeExecutionSession session) {
        if (session == null || !session.isOpen()) {
            detachNativeHandle();
            return;
        }
        attachNativeGuard(session.getHandleGuard());
    }

    /**
     * Attaches a native {@code rv64_cpu_t} handle so all subsequent RAM reads, writes,
     * resizes, clears, and NBT snapshots operate directly on native sparse memory.
     */
    public void attachNativeHandle(long handle) {
        if (handle == 0L) {
            detachNativeHandle();
            return;
        }
        NativeExecutionSession.HandleGuard guard = NativeExecutionSession.lookupGuard(handle);
        if (guard == null) {
            guard = new NativeExecutionSession.HandleGuard(handle);
        }
        attachNativeGuard(guard);
    }

    private void attachNativeGuard(NativeExecutionSession.HandleGuard guard) {
        guard.lock.readLock()
            .lock();
        try {
            long h = guard.handle;
            if (h == 0L) {
                detachNativeHandle();
                return;
            }
            for (int i = 0; i < pages.length; i++) {
                byte[] page = pages[i];
                if (page != null) {
                    long addr = baseAddress + (((long) i) << PAGE_SHIFT);
                    NativeCpuBridge.writeRamBytes(h, addr, page, 0, page.length);
                    pages[i] = null;
                }
            }
            this.nativeHandle = h;
            this.nativeGuard = guard;
        } finally {
            guard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Detaches any attached native RAM handle, reverting to pure-Java sparse backing storage.
     */
    public void detachNativeHandle() {
        this.nativeGuard = null;
        this.nativeHandle = 0L;
    }

    /**
     * Flushes the native TLB / SoftMMU / JIT VA cache if this RAM is attached to an open native
     * execution context. Safe against concurrent teardown.
     */
    public void flushNativeTlb() {
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard == null) {
            return;
        }
        guard.lock.readLock()
            .lock();
        try {
            long h = guard.handle;
            if (h != 0L) {
                NativeCpuBridge.flushTlb(h);
            }
        } finally {
            guard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Flushes the native JIT code cache (and VA jump cache) if this RAM is attached to an open
     * native execution context. Safe against concurrent teardown.
     */
    public void flushNativeJitCache() {
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard == null) {
            return;
        }
        guard.lock.readLock()
            .lock();
        try {
            long h = guard.handle;
            if (h != 0L) {
                NativeCpuBridge.flushJitCache(h);
            }
        } finally {
            guard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Returns the total number of logical 64 KiB page slots covering {@link #getSizeBytes()}.
     */
    public int getTotalPageCount() {
        return pageCountForSize(sizeBytes);
    }

    /**
     * Returns the valid byte length of page {@code pageIndex} (always {@link #PAGE_SIZE} except
     * possibly the final partial page).
     */
    public int getPageLength(int pageIndex) {
        int total = pageCountForSize(sizeBytes);
        if (pageIndex < 0 || pageIndex >= total) {
            throw new IndexOutOfBoundsException("pageIndex out of range: " + pageIndex + " / " + total);
        }
        return pageLength(pageIndex);
    }

    /**
     * Streams all non-zero 64 KiB backing pages to {@code dos} one page at a time using a reusable
     * {@code scratch64k} buffer (zero large heap allocations) in the format
     * {@code [int pageIdx, int pageLen, byte[pageLen]]*} terminated by {@code int -1}.
     *
     * @return the number of non-zero 64 KiB pages written
     */
    public int writeSparsePages(DataOutputStream dos, byte[] scratch64k) throws IOException {
        if (dos == null) {
            throw new IllegalArgumentException("dos must not be null");
        }
        if (scratch64k == null || scratch64k.length < PAGE_SIZE) {
            throw new IllegalArgumentException("scratch64k must be at least PAGE_SIZE bytes");
        }
        int totalPages = pageCountForSize(sizeBytes);
        int written = 0;
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        boolean handledNative = false;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    handledNative = true;
                    if (NativeCpuBridge.getAllocatedPageCount(h) > 0) {
                        for (int i = 0; i < totalPages; i++) {
                            int len = pageLength(i);
                            long addr = baseAddress + (((long) i) << PAGE_SHIFT);
                            if (!NativeCpuBridge.readRamBytes(h, addr, scratch64k, 0, len)) {
                                throw new IOException("Native RAM read failed while snapshotting page " + i);
                            }
                            if (hasNonZeroByte(scratch64k, len)) {
                                dos.writeInt(i);
                                dos.writeInt(len);
                                dos.write(scratch64k, 0, len);
                                written++;
                            }
                        }
                    }
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        if (!handledNative) {
            for (int i = 0; i < pages.length; i++) {
                byte[] page = pages[i];
                if (page != null && hasNonZeroByte(page, page.length)) {
                    dos.writeInt(i);
                    dos.writeInt(page.length);
                    dos.write(page, 0, page.length);
                    written++;
                }
            }
        }
        dos.writeInt(-1);
        return written;
    }

    /**
     * Clears RAM and streams sparse 64 KiB backing pages written by {@link #writeSparsePages} back
     * into this {@link RamMemory} using a reusable {@code scratch64k} buffer (zero large heap
     * allocations).
     *
     * @return the number of 64 KiB pages restored
     */
    public int readSparsePages(DataInputStream dis, byte[] scratch64k) throws IOException {
        if (dis == null) {
            throw new IllegalArgumentException("dis must not be null");
        }
        if (scratch64k == null || scratch64k.length < PAGE_SIZE) {
            throw new IllegalArgumentException("scratch64k must be at least PAGE_SIZE bytes");
        }
        clear();
        int totalPages = pageCountForSize(sizeBytes);
        int restored = 0;
        int lastPageIndex = -1;
        while (true) {
            int pageIndex = dis.readInt();
            if (pageIndex == -1) {
                break;
            }
            int pageLen = dis.readInt();
            if (restored >= totalPages || pageIndex <= lastPageIndex
                || pageIndex >= totalPages
                || pageLen <= 0
                || pageLen > PAGE_SIZE) {
                clear();
                throw new IOException(
                    "Invalid sparse RAM page header: index=" + pageIndex
                        + " lastIndex="
                        + lastPageIndex
                        + " restored="
                        + restored
                        + " total="
                        + totalPages
                        + " len="
                        + pageLen);
            }
            int expectedLen = pageLength(pageIndex);
            if (pageLen > expectedLen) {
                clear();
                throw new IOException(
                    "Sparse RAM page length exceeds bounds: index=" + pageIndex
                        + " len="
                        + pageLen
                        + " expected="
                        + expectedLen);
            }
            dis.readFully(scratch64k, 0, pageLen);
            NativeExecutionSession.HandleGuard guard = this.nativeGuard;
            boolean wroteNative = false;
            if (guard != null) {
                guard.lock.readLock()
                    .lock();
                try {
                    long h = guard.handle;
                    if (h != 0L) {
                        long addr = baseAddress + (((long) pageIndex) << PAGE_SHIFT);
                        if (!NativeCpuBridge.writeRamBytes(h, addr, scratch64k, 0, pageLen)) {
                            clear();
                            throw new IOException("Native RAM write failed while restoring page " + pageIndex);
                        }
                        wroteNative = true;
                    }
                } finally {
                    guard.lock.readLock()
                        .unlock();
                }
            }
            if (!wroteNative) {
                byte[] page = new byte[expectedLen];
                System.arraycopy(scratch64k, 0, page, 0, pageLen);
                pages[pageIndex] = page;
            }
            lastPageIndex = pageIndex;
            restored++;
        }
        return restored;
    }

    /**
     * Returns the number of currently allocated 64 KiB backing pages.
     */
    public int getAllocatedPageCount() {
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    return NativeCpuBridge.getAllocatedPageCount(h);
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int count = 0;
        for (int i = 0; i < pages.length; i++) {
            if (pages[i] != null) {
                count++;
            }
        }
        return count;
    }

    public void clear() {
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    NativeCpuBridge.clearRam(h);
                    return;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        Arrays.fill(pages, null);
    }

    /**
     * Resizes RAM while preserving existing content up to the minimum of old and new sizes.
     */
    public void resize(int newSizeBytes) {
        resize((long) newSizeBytes);
    }

    /**
     * Resizes RAM (up to {@link #MAX_RAM_BYTES}) while preserving existing content up to the
     * minimum of old and new sizes.
     */
    public void resize(long newSizeBytes) {
        if (newSizeBytes < 0L || newSizeBytes > MAX_RAM_BYTES) {
            throw new IllegalArgumentException("RAM size out of range [0, " + MAX_RAM_BYTES + "]: " + newSizeBytes);
        }
        if (newSizeBytes == sizeBytes) {
            return;
        }
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.writeLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    NativeCpuBridge.resizeRam(h, newSizeBytes);
                    sizeBytes = newSizeBytes;
                    pages = new byte[pageCountForSize(newSizeBytes)][];
                    return;
                }
            } finally {
                guard.lock.writeLock()
                    .unlock();
            }
        }
        long oldSize = sizeBytes;
        int newPageCount = pageCountForSize(newSizeBytes);
        byte[][] newPages = Arrays.copyOf(pages, newPageCount);
        sizeBytes = newSizeBytes;
        pages = newPages;

        if (newSizeBytes > oldSize && oldSize > 0L) {
            int oldLastIdx = (int) ((oldSize - 1L) >>> PAGE_SHIFT);
            byte[] oldLastPage = pages[oldLastIdx];
            if (oldLastPage != null) {
                int expectedLen = pageLength(oldLastIdx);
                if (oldLastPage.length < expectedLen) {
                    pages[oldLastIdx] = Arrays.copyOf(oldLastPage, expectedLen);
                }
            }
        } else if (newSizeBytes < oldSize && newSizeBytes > 0L) {
            int newLastIdx = (int) ((newSizeBytes - 1L) >>> PAGE_SHIFT);
            byte[] newLastPage = pages[newLastIdx];
            if (newLastPage != null) {
                int expectedLen = pageLength(newLastIdx);
                if (newLastPage.length > expectedLen) {
                    pages[newLastIdx] = Arrays.copyOf(newLastPage, expectedLen);
                }
            }
        }
    }

    private long translate(long addr, int width, long faultCause) throws TrapException {
        long offset = addr - baseAddress;
        if (offset < 0L || offset > sizeBytes - (long) width) {
            throw new TrapException(
                faultCause,
                addr,
                String.format("Memory access out of bounds: addr=0x%016x width=%d", addr, width));
        }
        return offset;
    }

    public int fetch16(long addr) throws TrapException {
        long off = translate(addr, 2, TrapException.CAUSE_INSN_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    return NativeCpuBridge.readRam16(h, addr) & 0xFFFF;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int pageOff = (int) (off & PAGE_MASK);
        if (pageOff <= PAGE_SIZE - 2) {
            byte[] page = pages[(int) (off >>> PAGE_SHIFT)];
            if (page == null) {
                return 0;
            }
            return (page[pageOff] & 0xFF) | ((page[pageOff + 1] & 0xFF) << 8);
        }
        return readByteUnchecked(off) | (readByteUnchecked(off + 1L) << 8);
    }

    public byte read8(long addr) throws TrapException {
        long off = translate(addr, 1, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    return (byte) NativeCpuBridge.readRamByte(h, addr);
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        byte[] page = pages[(int) (off >>> PAGE_SHIFT)];
        return page == null ? 0 : page[(int) (off & PAGE_MASK)];
    }

    public short read16(long addr) throws TrapException {
        long off = translate(addr, 2, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    return (short) NativeCpuBridge.readRam16(h, addr);
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int pageOff = (int) (off & PAGE_MASK);
        if (pageOff <= PAGE_SIZE - 2) {
            byte[] page = pages[(int) (off >>> PAGE_SHIFT)];
            if (page == null) {
                return 0;
            }
            return (short) ((page[pageOff] & 0xFF) | ((page[pageOff + 1] & 0xFF) << 8));
        }
        return (short) (readByteUnchecked(off) | (readByteUnchecked(off + 1L) << 8));
    }

    public int read32(long addr) throws TrapException {
        long off = translate(addr, 4, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    return NativeCpuBridge.readRam32(h, addr);
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int pageOff = (int) (off & PAGE_MASK);
        if (pageOff <= PAGE_SIZE - 4) {
            byte[] page = pages[(int) (off >>> PAGE_SHIFT)];
            if (page == null) {
                return 0;
            }
            return (page[pageOff] & 0xFF) | ((page[pageOff + 1] & 0xFF) << 8)
                | ((page[pageOff + 2] & 0xFF) << 16)
                | ((page[pageOff + 3] & 0xFF) << 24);
        }
        return readByteUnchecked(off) | (readByteUnchecked(off + 1L) << 8)
            | (readByteUnchecked(off + 2L) << 16)
            | (readByteUnchecked(off + 3L) << 24);
    }

    public long read64(long addr) throws TrapException {
        long off = translate(addr, 8, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    return NativeCpuBridge.readRam64(h, addr);
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int pageOff = (int) (off & PAGE_MASK);
        if (pageOff <= PAGE_SIZE - 8) {
            byte[] page = pages[(int) (off >>> PAGE_SHIFT)];
            if (page == null) {
                return 0L;
            }
            return (page[pageOff] & 0xFFL) | ((page[pageOff + 1] & 0xFFL) << 8)
                | ((page[pageOff + 2] & 0xFFL) << 16)
                | ((page[pageOff + 3] & 0xFFL) << 24)
                | ((page[pageOff + 4] & 0xFFL) << 32)
                | ((page[pageOff + 5] & 0xFFL) << 40)
                | ((page[pageOff + 6] & 0xFFL) << 48)
                | ((page[pageOff + 7] & 0xFFL) << 56);
        }
        return (readByteUnchecked(off) & 0xFFL) | ((readByteUnchecked(off + 1L) & 0xFFL) << 8)
            | ((readByteUnchecked(off + 2L) & 0xFFL) << 16)
            | ((readByteUnchecked(off + 3L) & 0xFFL) << 24)
            | ((readByteUnchecked(off + 4L) & 0xFFL) << 32)
            | ((readByteUnchecked(off + 5L) & 0xFFL) << 40)
            | ((readByteUnchecked(off + 6L) & 0xFFL) << 48)
            | ((readByteUnchecked(off + 7L) & 0xFFL) << 56);
    }

    public void write8(long addr, int value) throws TrapException {
        long off = translate(addr, 1, TrapException.CAUSE_STORE_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    NativeCpuBridge.writeRam8(h, addr, value);
                    return;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        byte[] page = getOrAllocPage((int) (off >>> PAGE_SHIFT));
        page[(int) (off & PAGE_MASK)] = (byte) value;
    }

    public void write16(long addr, int value) throws TrapException {
        long off = translate(addr, 2, TrapException.CAUSE_STORE_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    NativeCpuBridge.writeRam16(h, addr, value);
                    return;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int pageOff = (int) (off & PAGE_MASK);
        if (pageOff <= PAGE_SIZE - 2) {
            byte[] page = getOrAllocPage((int) (off >>> PAGE_SHIFT));
            page[pageOff] = (byte) value;
            page[pageOff + 1] = (byte) (value >>> 8);
            return;
        }
        writeByteUnchecked(off, (byte) value);
        writeByteUnchecked(off + 1L, (byte) (value >>> 8));
    }

    public void write32(long addr, int value) throws TrapException {
        long off = translate(addr, 4, TrapException.CAUSE_STORE_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    NativeCpuBridge.writeRam32(h, addr, value);
                    return;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int pageOff = (int) (off & PAGE_MASK);
        if (pageOff <= PAGE_SIZE - 4) {
            byte[] page = getOrAllocPage((int) (off >>> PAGE_SHIFT));
            page[pageOff] = (byte) value;
            page[pageOff + 1] = (byte) (value >>> 8);
            page[pageOff + 2] = (byte) (value >>> 16);
            page[pageOff + 3] = (byte) (value >>> 24);
            return;
        }
        writeByteUnchecked(off, (byte) value);
        writeByteUnchecked(off + 1L, (byte) (value >>> 8));
        writeByteUnchecked(off + 2L, (byte) (value >>> 16));
        writeByteUnchecked(off + 3L, (byte) (value >>> 24));
    }

    public void write64(long addr, long value) throws TrapException {
        long off = translate(addr, 8, TrapException.CAUSE_STORE_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    NativeCpuBridge.writeRam64(h, addr, value);
                    return;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int pageOff = (int) (off & PAGE_MASK);
        if (pageOff <= PAGE_SIZE - 8) {
            byte[] page = getOrAllocPage((int) (off >>> PAGE_SHIFT));
            page[pageOff] = (byte) value;
            page[pageOff + 1] = (byte) (value >>> 8);
            page[pageOff + 2] = (byte) (value >>> 16);
            page[pageOff + 3] = (byte) (value >>> 24);
            page[pageOff + 4] = (byte) (value >>> 32);
            page[pageOff + 5] = (byte) (value >>> 40);
            page[pageOff + 6] = (byte) (value >>> 48);
            page[pageOff + 7] = (byte) (value >>> 56);
            return;
        }
        for (int i = 0; i < 8; i++) {
            writeByteUnchecked(off + (long) i, (byte) (value >>> (i * 8)));
        }
    }

    public byte[] readBytes(long addr, int length) throws TrapException {
        if (length < 0) {
            throw new TrapException(TrapException.CAUSE_LOAD_ACCESS_FAULT, addr, "Negative read length: " + length);
        }
        if (length == 0) {
            return new byte[0];
        }
        // Validate physical address range BEFORE allocating new byte[length] so malformed lengths
        // raise TrapException instead of exhausting JVM heap with OutOfMemoryError.
        translate(addr, length, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        byte[] out = new byte[length];
        readBytes(addr, out, 0, length);
        return out;
    }

    /**
     * Zero-allocation read of {@code length} bytes from physical address {@code addr} directly into
     * {@code dst[dstOff .. dstOff + length - 1]}.
     */
    public void readBytes(long addr, byte[] dst, int dstOff, int length) throws TrapException {
        if (length < 0) {
            throw new TrapException(TrapException.CAUSE_LOAD_ACCESS_FAULT, addr, "Negative read length: " + length);
        }
        if (length == 0) {
            return;
        }
        if (dst == null || dstOff < 0 || dstOff > dst.length - length) {
            throw new TrapException(TrapException.CAUSE_LOAD_ACCESS_FAULT, addr, "Invalid destination buffer range");
        }
        long off = translate(addr, length, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    if (!NativeCpuBridge.readRamBytes(h, addr, dst, dstOff, length)) {
                        throw new TrapException(
                            TrapException.CAUSE_LOAD_ACCESS_FAULT,
                            addr,
                            String.format("Native RAM read failed: addr=0x%016x length=%d", addr, length));
                    }
                    return;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int remaining = length;
        int outPos = dstOff;
        long cur = off;
        while (remaining > 0) {
            int pageIdx = (int) (cur >>> PAGE_SHIFT);
            int pageOff = (int) (cur & PAGE_MASK);
            int chunk = Math.min(remaining, PAGE_SIZE - pageOff);
            byte[] page = pages[pageIdx];
            if (page != null) {
                System.arraycopy(page, pageOff, dst, outPos, chunk);
            } else {
                Arrays.fill(dst, outPos, outPos + chunk, (byte) 0);
            }
            cur += chunk;
            outPos += chunk;
            remaining -= chunk;
        }
    }

    public void writeBytes(long addr, byte[] src, int srcOff, int length) throws TrapException {
        if (length < 0) {
            throw new TrapException(TrapException.CAUSE_STORE_ACCESS_FAULT, addr, "Negative write length: " + length);
        }
        if (length == 0) {
            return;
        }
        long off = translate(addr, length, TrapException.CAUSE_STORE_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    if (!NativeCpuBridge.writeRamBytes(h, addr, src, srcOff, length)) {
                        throw new TrapException(
                            TrapException.CAUSE_STORE_ACCESS_FAULT,
                            addr,
                            String.format("Native RAM write failed: addr=0x%016x length=%d", addr, length));
                    }
                    return;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int remaining = length;
        int curSrc = srcOff;
        long cur = off;
        while (remaining > 0) {
            int pageIdx = (int) (cur >>> PAGE_SHIFT);
            int pageOff = (int) (cur & PAGE_MASK);
            int chunk = Math.min(remaining, PAGE_SIZE - pageOff);
            byte[] page = getOrAllocPage(pageIdx);
            System.arraycopy(src, curSrc, page, pageOff, chunk);
            cur += chunk;
            curSrc += chunk;
            remaining -= chunk;
        }
    }

    public void writeBytes(long addr, byte[] src) throws TrapException {
        writeBytes(addr, src, 0, src.length);
    }

    public void zeroBytes(long addr, int length) throws TrapException {
        if (length <= 0) {
            return;
        }
        long off = translate(addr, length, TrapException.CAUSE_STORE_ACCESS_FAULT);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    if (!NativeCpuBridge.zeroRamBytes(h, addr, length)) {
                        throw new TrapException(
                            TrapException.CAUSE_STORE_ACCESS_FAULT,
                            addr,
                            String.format("Native RAM zero failed: addr=0x%016x length=%d", addr, length));
                    }
                    return;
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        int remaining = length;
        long cur = off;
        while (remaining > 0) {
            int pageIdx = (int) (cur >>> PAGE_SHIFT);
            int pageOff = (int) (cur & PAGE_MASK);
            int pLen = pageLength(pageIdx);
            int chunk = Math.min(remaining, pLen - pageOff);
            byte[] page = pages[pageIdx];
            if (page != null) {
                if (pageOff == 0 && chunk == page.length) {
                    pages[pageIdx] = null;
                } else {
                    Arrays.fill(page, pageOff, pageOff + chunk, (byte) 0);
                }
            }
            cur += chunk;
            remaining -= chunk;
        }
    }

    public void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_SIZE, (int) Math.min(sizeBytes, (long) Integer.MAX_VALUE));
        nbt.setLong(NBT_SIZE_LONG, sizeBytes);
        nbt.removeTag(NBT_LEGACY_DATA);
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        byte[] rawSparse = null;
        boolean exportedNative = false;
        if (guard != null) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h != 0L) {
                    exportedNative = true;
                    rawSparse = NativeCpuBridge.exportRamSparse(h);
                }
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        if (exportedNative) {
            if (rawSparse == null) {
                throw new IllegalStateException(
                    "Native sparse RAM export returned null (serialized size exceeds 2 GiB limit or OOM)");
            }
            Deflater deflater = new Deflater(Deflater.BEST_SPEED);
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, rawSparse.length / 4));
                DeflaterOutputStream defOut = new DeflaterOutputStream(baos, deflater);
                defOut.write(rawSparse);
                defOut.finish();
                nbt.setByteArray(NBT_SPARSE_DATA, baos.toByteArray());
            } catch (IOException ignored) {
                // ByteArrayOutputStream never throws IOException.
            } finally {
                deflater.end();
            }
            return;
        }
        int nonNullPages = getAllocatedPageCount();
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, nonNullPages * 1024));
            DeflaterOutputStream defOut = new DeflaterOutputStream(baos, deflater);
            DataOutputStream dos = new DataOutputStream(defOut);
            dos.writeInt(nonNullPages);
            for (int i = 0; i < pages.length; i++) {
                byte[] page = pages[i];
                if (page != null) {
                    dos.writeInt(i);
                    dos.writeInt(page.length);
                    dos.write(page);
                }
            }
            dos.flush();
            defOut.finish();
            nbt.setByteArray(NBT_SPARSE_DATA, baos.toByteArray());
        } catch (IOException ignored) {
            // ByteArrayOutputStream never throws IOException.
        } finally {
            deflater.end();
        }
    }

    public void load(NBTTagCompound nbt) {
        NativeExecutionSession.HandleGuard guard = this.nativeGuard;
        if (nbt.hasKey(NBT_SPARSE_DATA)) {
            if (guard != null && loadSparseNative(nbt, guard)) {
                return;
            }
            loadSparse(nbt);
        } else if (nbt.hasKey(NBT_LEGACY_DATA)) {
            if (guard != null && loadLegacyNative(nbt, guard)) {
                return;
            }
            loadLegacy(nbt);
        }
    }

    private static long readSavedRamSize(NBTTagCompound nbt) {
        if (nbt.hasKey(NBT_SIZE_LONG)) {
            return nbt.getLong(NBT_SIZE_LONG);
        }
        return (long) nbt.getInteger(NBT_SIZE);
    }

    private boolean loadSparseNative(NBTTagCompound nbt, NativeExecutionSession.HandleGuard guard) {
        long savedSize = readSavedRamSize(nbt);
        if (savedSize == 0L) {
            guard.lock.readLock()
                .lock();
            try {
                long h = guard.handle;
                if (h == 0L) {
                    return false;
                }
                NativeCpuBridge.clearRam(h);
                return true;
            } finally {
                guard.lock.readLock()
                    .unlock();
            }
        }
        if (savedSize < 0L || savedSize > sizeBytes) {
            return guard.handle != 0L;
        }
        byte[] compressed = nbt.getByteArray(NBT_SPARSE_DATA);
        Inflater inflater = new Inflater();
        byte[] decompressed = null;
        try {
            ByteArrayInputStream bais = new ByteArrayInputStream(compressed);
            InflaterInputStream infIn = new InflaterInputStream(bais, inflater);
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(64, compressed.length * 2));
            byte[] buf = new byte[8192];
            int n;
            while ((n = infIn.read(buf)) >= 0) {
                if (n > 0) {
                    baos.write(buf, 0, n);
                }
            }
            decompressed = baos.toByteArray();
        } catch (IOException ignored) {
            decompressed = null;
        } finally {
            inflater.end();
        }
        guard.lock.readLock()
            .lock();
        try {
            long h = guard.handle;
            if (h == 0L) {
                return false;
            }
            if (decompressed != null) {
                NativeCpuBridge.importRamSparse(h, decompressed);
            } else {
                NativeCpuBridge.clearRam(h);
            }
            return true;
        } finally {
            guard.lock.readLock()
                .unlock();
        }
    }

    private boolean loadLegacyNative(NBTTagCompound nbt, NativeExecutionSession.HandleGuard guard) {
        int savedSize = nbt.getInteger(NBT_SIZE);
        if (savedSize <= 0 || savedSize > sizeBytes) {
            return guard.handle != 0L;
        }
        byte[] compressed = nbt.getByteArray(NBT_LEGACY_DATA);
        guard.lock.readLock()
            .lock();
        try {
            long h = guard.handle;
            if (h == 0L) {
                return false;
            }
            Inflater inflater = new Inflater();
            try {
                inflater.setInput(compressed);
                NativeCpuBridge.clearRam(h);
                byte[] pageBuf = new byte[PAGE_SIZE];
                int totalRead = 0;
                int pageIdx = 0;
                while (totalRead < savedSize && !inflater.finished()) {
                    int want = Math.min(PAGE_SIZE, savedSize - totalRead);
                    int filled = 0;
                    while (filled < want && !inflater.finished()) {
                        int n = inflater.inflate(pageBuf, filled, want - filled);
                        if (n == 0) {
                            if (inflater.needsInput() || inflater.needsDictionary()) {
                                break;
                            }
                        }
                        filled += n;
                    }
                    if (filled == 0) {
                        break;
                    }
                    if (hasNonZeroByte(pageBuf, filled)) {
                        int expectedLen = pageLength(pageIdx);
                        int copyLen = Math.min(filled, expectedLen);
                        long addr = baseAddress + (((long) pageIdx) << PAGE_SHIFT);
                        NativeCpuBridge.writeRamBytes(h, addr, pageBuf, 0, copyLen);
                    }
                    totalRead += filled;
                    pageIdx++;
                }
            } catch (DataFormatException ignored) {
                NativeCpuBridge.clearRam(h);
            } finally {
                inflater.end();
            }
            return true;
        } finally {
            guard.lock.readLock()
                .unlock();
        }
    }

    private void loadSparse(NBTTagCompound nbt) {
        long savedSize = readSavedRamSize(nbt);
        if (savedSize == 0L) {
            clear();
            return;
        }
        if (savedSize < 0L || savedSize > sizeBytes) {
            return;
        }
        byte[] compressed = nbt.getByteArray(NBT_SPARSE_DATA);
        Inflater inflater = new Inflater();
        try {
            ByteArrayInputStream bais = new ByteArrayInputStream(compressed);
            InflaterInputStream infIn = new InflaterInputStream(bais, inflater);
            DataInputStream dis = new DataInputStream(infIn);
            clear();
            int pageCount = dis.readInt();
            if (pageCount < 0 || pageCount > pages.length) {
                return;
            }
            for (int k = 0; k < pageCount; k++) {
                int pageIndex = dis.readInt();
                int pageLen = dis.readInt();
                if (pageIndex < 0 || pageIndex >= pages.length || pageLen < 0 || pageLen > PAGE_SIZE) {
                    clear();
                    return;
                }
                byte[] raw = new byte[pageLen];
                dis.readFully(raw);
                int expectedLen = pageLength(pageIndex);
                if (pageLen == expectedLen) {
                    pages[pageIndex] = raw;
                } else {
                    byte[] page = new byte[expectedLen];
                    System.arraycopy(raw, 0, page, 0, Math.min(pageLen, expectedLen));
                    pages[pageIndex] = page;
                }
            }
        } catch (IOException ignored) {
            // Keep zeroed RAM if NBT data is corrupt.
            clear();
        } finally {
            inflater.end();
        }
    }

    private void loadLegacy(NBTTagCompound nbt) {
        int savedSize = nbt.getInteger(NBT_SIZE);
        if (savedSize <= 0 || savedSize > sizeBytes) {
            return;
        }
        byte[] compressed = nbt.getByteArray(NBT_LEGACY_DATA);
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            clear();
            byte[] pageBuf = new byte[PAGE_SIZE];
            int totalRead = 0;
            int pageIdx = 0;
            while (totalRead < savedSize && !inflater.finished()) {
                int want = Math.min(PAGE_SIZE, savedSize - totalRead);
                int filled = 0;
                while (filled < want && !inflater.finished()) {
                    int n = inflater.inflate(pageBuf, filled, want - filled);
                    if (n == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) {
                            break;
                        }
                    }
                    filled += n;
                }
                if (filled == 0) {
                    break;
                }
                if (hasNonZeroByte(pageBuf, filled)) {
                    int expectedLen = pageLength(pageIdx);
                    byte[] page = new byte[expectedLen];
                    System.arraycopy(pageBuf, 0, page, 0, Math.min(filled, expectedLen));
                    pages[pageIdx] = page;
                }
                totalRead += filled;
                pageIdx++;
            }
        } catch (DataFormatException ignored) {
            // Keep zeroed RAM if NBT data is corrupt.
            clear();
        } finally {
            inflater.end();
        }
    }

    private static boolean hasNonZeroByte(byte[] buf, int length) {
        for (int i = 0; i < length; i++) {
            if (buf[i] != 0) {
                return true;
            }
        }
        return false;
    }
}
