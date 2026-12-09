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

    private static final String NBT_SIZE = "ramSize";
    private static final String NBT_LEGACY_DATA = "ramZlib";
    private static final String NBT_SPARSE_DATA = "ramSparseZlib";

    private final long baseAddress;
    private int sizeBytes;
    private byte[][] pages;
    private long nativeHandle;

    public RamMemory(int sizeBytes) {
        this(RAM_BASE, sizeBytes);
    }

    public RamMemory(long baseAddress, int sizeBytes) {
        if (sizeBytes < 0) {
            throw new IllegalArgumentException("RAM size must be non-negative: " + sizeBytes);
        }
        this.baseAddress = baseAddress;
        this.sizeBytes = sizeBytes;
        this.pages = new byte[pageCountForSize(sizeBytes)][];
    }

    private static int pageCountForSize(int sizeBytes) {
        if (sizeBytes <= 0) {
            return 0;
        }
        return (int) (((long) sizeBytes + PAGE_SIZE - 1L) >>> PAGE_SHIFT);
    }

    private int pageLength(int pageIndex) {
        int remaining = sizeBytes - (pageIndex << PAGE_SHIFT);
        return Math.min(PAGE_SIZE, remaining);
    }

    private byte[] getOrAllocPage(int pageIndex) {
        byte[] page = pages[pageIndex];
        if (page == null) {
            page = new byte[pageLength(pageIndex)];
            pages[pageIndex] = page;
        }
        return page;
    }

    private int readByteUnchecked(int off) {
        byte[] page = pages[off >>> PAGE_SHIFT];
        return page == null ? 0 : (page[off & PAGE_MASK] & 0xFF);
    }

    private void writeByteUnchecked(int off, byte value) {
        byte[] page = getOrAllocPage(off >>> PAGE_SHIFT);
        page[off & PAGE_MASK] = value;
    }

    public long getBaseAddress() {
        return baseAddress;
    }

    public int getSize() {
        return sizeBytes;
    }

    public boolean isNativeBacked() {
        return nativeHandle != 0L;
    }

    public long getNativeHandle() {
        return nativeHandle;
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
        for (int i = 0; i < pages.length; i++) {
            byte[] page = pages[i];
            if (page != null) {
                long addr = baseAddress + (((long) i) << PAGE_SHIFT);
                NativeCpuBridge.writeRamBytes(handle, addr, page, 0, page.length);
                pages[i] = null;
            }
        }
        this.nativeHandle = handle;
    }

    /**
     * Detaches any attached native RAM handle, reverting to pure-Java sparse backing storage.
     */
    public void detachNativeHandle() {
        this.nativeHandle = 0L;
    }

    /**
     * Returns the number of currently allocated 64 KiB backing pages.
     */
    public int getAllocatedPageCount() {
        if (nativeHandle != 0L) {
            return NativeCpuBridge.getAllocatedPageCount(nativeHandle);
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
        if (nativeHandle != 0L) {
            NativeCpuBridge.clearRam(nativeHandle);
            return;
        }
        Arrays.fill(pages, null);
    }

    /**
     * Resizes RAM while preserving existing content up to the minimum of old and new sizes.
     */
    public void resize(int newSizeBytes) {
        if (newSizeBytes < 0) {
            throw new IllegalArgumentException("RAM size must be non-negative: " + newSizeBytes);
        }
        if (newSizeBytes == sizeBytes) {
            return;
        }
        if (nativeHandle != 0L) {
            NativeCpuBridge.resizeRam(nativeHandle, newSizeBytes);
            sizeBytes = newSizeBytes;
            pages = new byte[pageCountForSize(newSizeBytes)][];
            return;
        }
        int oldSize = sizeBytes;
        int newPageCount = pageCountForSize(newSizeBytes);
        byte[][] newPages = Arrays.copyOf(pages, newPageCount);
        sizeBytes = newSizeBytes;
        pages = newPages;

        if (newSizeBytes > oldSize && oldSize > 0) {
            int oldLastIdx = (oldSize - 1) >>> PAGE_SHIFT;
            byte[] oldLastPage = pages[oldLastIdx];
            if (oldLastPage != null) {
                int expectedLen = pageLength(oldLastIdx);
                if (oldLastPage.length < expectedLen) {
                    pages[oldLastIdx] = Arrays.copyOf(oldLastPage, expectedLen);
                }
            }
        } else if (newSizeBytes < oldSize && newSizeBytes > 0) {
            int newLastIdx = (newSizeBytes - 1) >>> PAGE_SHIFT;
            byte[] newLastPage = pages[newLastIdx];
            if (newLastPage != null) {
                int expectedLen = pageLength(newLastIdx);
                if (newLastPage.length > expectedLen) {
                    pages[newLastIdx] = Arrays.copyOf(newLastPage, expectedLen);
                }
            }
        }
    }

    private int translate(long addr, int width, long faultCause) throws TrapException {
        long offset = addr - baseAddress;
        if (offset < 0 || offset > (long) sizeBytes - width) {
            throw new TrapException(
                faultCause,
                addr,
                String.format("Memory access out of bounds: addr=0x%016x width=%d", addr, width));
        }
        return (int) offset;
    }

    public int fetch16(long addr) throws TrapException {
        int off = translate(addr, 2, TrapException.CAUSE_INSN_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            return NativeCpuBridge.readRam16(nativeHandle, addr) & 0xFFFF;
        }
        int pageOff = off & PAGE_MASK;
        if (pageOff <= PAGE_SIZE - 2) {
            byte[] page = pages[off >>> PAGE_SHIFT];
            if (page == null) {
                return 0;
            }
            return (page[pageOff] & 0xFF) | ((page[pageOff + 1] & 0xFF) << 8);
        }
        return readByteUnchecked(off) | (readByteUnchecked(off + 1) << 8);
    }

    public byte read8(long addr) throws TrapException {
        int off = translate(addr, 1, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            return (byte) NativeCpuBridge.readRamByte(nativeHandle, addr);
        }
        byte[] page = pages[off >>> PAGE_SHIFT];
        return page == null ? 0 : page[off & PAGE_MASK];
    }

    public short read16(long addr) throws TrapException {
        int off = translate(addr, 2, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            return (short) NativeCpuBridge.readRam16(nativeHandle, addr);
        }
        int pageOff = off & PAGE_MASK;
        if (pageOff <= PAGE_SIZE - 2) {
            byte[] page = pages[off >>> PAGE_SHIFT];
            if (page == null) {
                return 0;
            }
            return (short) ((page[pageOff] & 0xFF) | ((page[pageOff + 1] & 0xFF) << 8));
        }
        return (short) (readByteUnchecked(off) | (readByteUnchecked(off + 1) << 8));
    }

    public int read32(long addr) throws TrapException {
        int off = translate(addr, 4, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            return NativeCpuBridge.readRam32(nativeHandle, addr);
        }
        int pageOff = off & PAGE_MASK;
        if (pageOff <= PAGE_SIZE - 4) {
            byte[] page = pages[off >>> PAGE_SHIFT];
            if (page == null) {
                return 0;
            }
            return (page[pageOff] & 0xFF) | ((page[pageOff + 1] & 0xFF) << 8)
                | ((page[pageOff + 2] & 0xFF) << 16)
                | ((page[pageOff + 3] & 0xFF) << 24);
        }
        return readByteUnchecked(off) | (readByteUnchecked(off + 1) << 8)
            | (readByteUnchecked(off + 2) << 16)
            | (readByteUnchecked(off + 3) << 24);
    }

    public long read64(long addr) throws TrapException {
        int off = translate(addr, 8, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            return NativeCpuBridge.readRam64(nativeHandle, addr);
        }
        int pageOff = off & PAGE_MASK;
        if (pageOff <= PAGE_SIZE - 8) {
            byte[] page = pages[off >>> PAGE_SHIFT];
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
        return (readByteUnchecked(off) & 0xFFL) | ((readByteUnchecked(off + 1) & 0xFFL) << 8)
            | ((readByteUnchecked(off + 2) & 0xFFL) << 16)
            | ((readByteUnchecked(off + 3) & 0xFFL) << 24)
            | ((readByteUnchecked(off + 4) & 0xFFL) << 32)
            | ((readByteUnchecked(off + 5) & 0xFFL) << 40)
            | ((readByteUnchecked(off + 6) & 0xFFL) << 48)
            | ((readByteUnchecked(off + 7) & 0xFFL) << 56);
    }

    public void write8(long addr, int value) throws TrapException {
        int off = translate(addr, 1, TrapException.CAUSE_STORE_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            NativeCpuBridge.writeRam8(nativeHandle, addr, value);
            return;
        }
        byte[] page = getOrAllocPage(off >>> PAGE_SHIFT);
        page[off & PAGE_MASK] = (byte) value;
    }

    public void write16(long addr, int value) throws TrapException {
        int off = translate(addr, 2, TrapException.CAUSE_STORE_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            NativeCpuBridge.writeRam16(nativeHandle, addr, value);
            return;
        }
        int pageOff = off & PAGE_MASK;
        if (pageOff <= PAGE_SIZE - 2) {
            byte[] page = getOrAllocPage(off >>> PAGE_SHIFT);
            page[pageOff] = (byte) value;
            page[pageOff + 1] = (byte) (value >>> 8);
            return;
        }
        writeByteUnchecked(off, (byte) value);
        writeByteUnchecked(off + 1, (byte) (value >>> 8));
    }

    public void write32(long addr, int value) throws TrapException {
        int off = translate(addr, 4, TrapException.CAUSE_STORE_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            NativeCpuBridge.writeRam32(nativeHandle, addr, value);
            return;
        }
        int pageOff = off & PAGE_MASK;
        if (pageOff <= PAGE_SIZE - 4) {
            byte[] page = getOrAllocPage(off >>> PAGE_SHIFT);
            page[pageOff] = (byte) value;
            page[pageOff + 1] = (byte) (value >>> 8);
            page[pageOff + 2] = (byte) (value >>> 16);
            page[pageOff + 3] = (byte) (value >>> 24);
            return;
        }
        writeByteUnchecked(off, (byte) value);
        writeByteUnchecked(off + 1, (byte) (value >>> 8));
        writeByteUnchecked(off + 2, (byte) (value >>> 16));
        writeByteUnchecked(off + 3, (byte) (value >>> 24));
    }

    public void write64(long addr, long value) throws TrapException {
        int off = translate(addr, 8, TrapException.CAUSE_STORE_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            NativeCpuBridge.writeRam64(nativeHandle, addr, value);
            return;
        }
        int pageOff = off & PAGE_MASK;
        if (pageOff <= PAGE_SIZE - 8) {
            byte[] page = getOrAllocPage(off >>> PAGE_SHIFT);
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
            writeByteUnchecked(off + i, (byte) (value >>> (i * 8)));
        }
    }

    public byte[] readBytes(long addr, int length) throws TrapException {
        if (length < 0) {
            throw new TrapException(TrapException.CAUSE_LOAD_ACCESS_FAULT, addr, "Negative read length: " + length);
        }
        if (length == 0) {
            return new byte[0];
        }
        int off = translate(addr, length, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        byte[] out = new byte[length];
        if (nativeHandle != 0L) {
            if (!NativeCpuBridge.readRamBytes(nativeHandle, addr, out, 0, length)) {
                throw new TrapException(
                    TrapException.CAUSE_LOAD_ACCESS_FAULT,
                    addr,
                    String.format("Native RAM read failed: addr=0x%016x length=%d", addr, length));
            }
            return out;
        }
        int remaining = length;
        int dstOff = 0;
        int cur = off;
        while (remaining > 0) {
            int pageIdx = cur >>> PAGE_SHIFT;
            int pageOff = cur & PAGE_MASK;
            int chunk = Math.min(remaining, PAGE_SIZE - pageOff);
            byte[] page = pages[pageIdx];
            if (page != null) {
                System.arraycopy(page, pageOff, out, dstOff, chunk);
            }
            cur += chunk;
            dstOff += chunk;
            remaining -= chunk;
        }
        return out;
    }

    public void writeBytes(long addr, byte[] src, int srcOff, int length) throws TrapException {
        if (length < 0) {
            throw new TrapException(TrapException.CAUSE_STORE_ACCESS_FAULT, addr, "Negative write length: " + length);
        }
        if (length == 0) {
            return;
        }
        int off = translate(addr, length, TrapException.CAUSE_STORE_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            if (!NativeCpuBridge.writeRamBytes(nativeHandle, addr, src, srcOff, length)) {
                throw new TrapException(
                    TrapException.CAUSE_STORE_ACCESS_FAULT,
                    addr,
                    String.format("Native RAM write failed: addr=0x%016x length=%d", addr, length));
            }
            return;
        }
        int remaining = length;
        int curSrc = srcOff;
        int cur = off;
        while (remaining > 0) {
            int pageIdx = cur >>> PAGE_SHIFT;
            int pageOff = cur & PAGE_MASK;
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
        int off = translate(addr, length, TrapException.CAUSE_STORE_ACCESS_FAULT);
        if (nativeHandle != 0L) {
            if (!NativeCpuBridge.zeroRamBytes(nativeHandle, addr, length)) {
                throw new TrapException(
                    TrapException.CAUSE_STORE_ACCESS_FAULT,
                    addr,
                    String.format("Native RAM zero failed: addr=0x%016x length=%d", addr, length));
            }
            return;
        }
        int remaining = length;
        int cur = off;
        while (remaining > 0) {
            int pageIdx = cur >>> PAGE_SHIFT;
            int pageOff = cur & PAGE_MASK;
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
        nbt.setInteger(NBT_SIZE, sizeBytes);
        nbt.removeTag(NBT_LEGACY_DATA);
        if (nativeHandle != 0L) {
            byte[] rawSparse = NativeCpuBridge.exportRamSparse(nativeHandle);
            if (rawSparse == null) {
                rawSparse = new byte[] { 0, 0, 0, 0 };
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
        if (nbt.hasKey(NBT_SPARSE_DATA)) {
            if (nativeHandle != 0L) {
                loadSparseNative(nbt);
            } else {
                loadSparse(nbt);
            }
        } else if (nbt.hasKey(NBT_LEGACY_DATA)) {
            if (nativeHandle != 0L) {
                loadLegacyNative(nbt);
            } else {
                loadLegacy(nbt);
            }
        }
    }

    private void loadSparseNative(NBTTagCompound nbt) {
        int savedSize = nbt.getInteger(NBT_SIZE);
        if (savedSize == 0) {
            clear();
            return;
        }
        if (savedSize < 0 || savedSize > sizeBytes) {
            return;
        }
        byte[] compressed = nbt.getByteArray(NBT_SPARSE_DATA);
        Inflater inflater = new Inflater();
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
            NativeCpuBridge.importRamSparse(nativeHandle, baos.toByteArray());
        } catch (IOException ignored) {
            clear();
        } finally {
            inflater.end();
        }
    }

    private void loadLegacyNative(NBTTagCompound nbt) {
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
                    int copyLen = Math.min(filled, expectedLen);
                    long addr = baseAddress + (((long) pageIdx) << PAGE_SHIFT);
                    NativeCpuBridge.writeRamBytes(nativeHandle, addr, pageBuf, 0, copyLen);
                }
                totalRead += filled;
                pageIdx++;
            }
        } catch (DataFormatException ignored) {
            clear();
        } finally {
            inflater.end();
        }
    }

    private void loadSparse(NBTTagCompound nbt) {
        int savedSize = nbt.getInteger(NBT_SIZE);
        if (savedSize == 0) {
            clear();
            return;
        }
        if (savedSize < 0 || savedSize > sizeBytes) {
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
