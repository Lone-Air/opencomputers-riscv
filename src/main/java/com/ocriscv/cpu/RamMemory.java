package com.ocriscv.cpu;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Little-endian guest physical RAM mapped at {@link #RAM_BASE}.
 * Supports NBT persistence using zlib compression so world saves remain compact.
 */
public final class RamMemory {

    /** Standard RISC-V physical RAM base address (compatible with QEMU virt / standard linker scripts). */
    public static final long RAM_BASE = 0x8000_0000L;

    private static final String NBT_SIZE = "ramSize";
    private static final String NBT_DATA = "ramZlib";

    private final long baseAddress;
    private byte[] data;

    public RamMemory(int sizeBytes) {
        this(RAM_BASE, sizeBytes);
    }

    public RamMemory(long baseAddress, int sizeBytes) {
        if (sizeBytes < 0) {
            throw new IllegalArgumentException("RAM size must be non-negative: " + sizeBytes);
        }
        this.baseAddress = baseAddress;
        this.data = new byte[sizeBytes];
    }

    public long getBaseAddress() {
        return baseAddress;
    }

    public int getSize() {
        return data.length;
    }

    public void clear() {
        Arrays.fill(data, (byte) 0);
    }

    /**
     * Resizes RAM while preserving existing content up to the minimum of old and new sizes.
     */
    public void resize(int newSizeBytes) {
        if (newSizeBytes < 0) {
            throw new IllegalArgumentException("RAM size must be non-negative: " + newSizeBytes);
        }
        if (newSizeBytes == data.length) {
            return;
        }
        data = Arrays.copyOf(data, newSizeBytes);
    }

    private int translate(long addr, int width, long faultCause) throws TrapException {
        long offset = addr - baseAddress;
        if (offset < 0 || offset > (long) data.length - width) {
            throw new TrapException(
                faultCause,
                addr,
                String.format("Memory access out of bounds: addr=0x%016x width=%d", addr, width));
        }
        return (int) offset;
    }

    public int fetch16(long addr) throws TrapException {
        int off = translate(addr, 2, TrapException.CAUSE_INSN_ACCESS_FAULT);
        return (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8);
    }

    public byte read8(long addr) throws TrapException {
        int off = translate(addr, 1, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        return data[off];
    }

    public short read16(long addr) throws TrapException {
        int off = translate(addr, 2, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        return (short) ((data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8));
    }

    public int read32(long addr) throws TrapException {
        int off = translate(addr, 4, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        return (data[off] & 0xFF) | ((data[off + 1] & 0xFF) << 8)
            | ((data[off + 2] & 0xFF) << 16)
            | ((data[off + 3] & 0xFF) << 24);
    }

    public long read64(long addr) throws TrapException {
        int off = translate(addr, 8, TrapException.CAUSE_LOAD_ACCESS_FAULT);
        return (data[off] & 0xFFL) | ((data[off + 1] & 0xFFL) << 8)
            | ((data[off + 2] & 0xFFL) << 16)
            | ((data[off + 3] & 0xFFL) << 24)
            | ((data[off + 4] & 0xFFL) << 32)
            | ((data[off + 5] & 0xFFL) << 40)
            | ((data[off + 6] & 0xFFL) << 48)
            | ((data[off + 7] & 0xFFL) << 56);
    }

    public void write8(long addr, int value) throws TrapException {
        int off = translate(addr, 1, TrapException.CAUSE_STORE_ACCESS_FAULT);
        data[off] = (byte) value;
    }

    public void write16(long addr, int value) throws TrapException {
        int off = translate(addr, 2, TrapException.CAUSE_STORE_ACCESS_FAULT);
        data[off] = (byte) value;
        data[off + 1] = (byte) (value >>> 8);
    }

    public void write32(long addr, int value) throws TrapException {
        int off = translate(addr, 4, TrapException.CAUSE_STORE_ACCESS_FAULT);
        data[off] = (byte) value;
        data[off + 1] = (byte) (value >>> 8);
        data[off + 2] = (byte) (value >>> 16);
        data[off + 3] = (byte) (value >>> 24);
    }

    public void write64(long addr, long value) throws TrapException {
        int off = translate(addr, 8, TrapException.CAUSE_STORE_ACCESS_FAULT);
        data[off] = (byte) value;
        data[off + 1] = (byte) (value >>> 8);
        data[off + 2] = (byte) (value >>> 16);
        data[off + 3] = (byte) (value >>> 24);
        data[off + 4] = (byte) (value >>> 32);
        data[off + 5] = (byte) (value >>> 40);
        data[off + 6] = (byte) (value >>> 48);
        data[off + 7] = (byte) (value >>> 56);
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
        System.arraycopy(data, off, out, 0, length);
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
        System.arraycopy(src, srcOff, data, off, length);
    }

    public void writeBytes(long addr, byte[] src) throws TrapException {
        writeBytes(addr, src, 0, src.length);
    }

    public void zeroBytes(long addr, int length) throws TrapException {
        if (length <= 0) {
            return;
        }
        int off = translate(addr, length, TrapException.CAUSE_STORE_ACCESS_FAULT);
        Arrays.fill(data, off, off + length, (byte) 0);
    }

    public void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_SIZE, data.length);
        Deflater deflater = new Deflater(Deflater.BEST_SPEED);
        try {
            deflater.setInput(data);
            deflater.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(data.length, 4096));
            byte[] buf = new byte[4096];
            while (!deflater.finished()) {
                int count = deflater.deflate(buf);
                if (count > 0) {
                    baos.write(buf, 0, count);
                }
            }
            nbt.setByteArray(NBT_DATA, baos.toByteArray());
        } finally {
            deflater.end();
        }
    }

    public void load(NBTTagCompound nbt) {
        if (!nbt.hasKey(NBT_DATA)) {
            return;
        }
        int savedSize = nbt.getInteger(NBT_SIZE);
        if (savedSize > 0 && savedSize <= data.length) {
            byte[] compressed = nbt.getByteArray(NBT_DATA);
            Inflater inflater = new Inflater();
            try {
                inflater.setInput(compressed);
                byte[] restored = new byte[savedSize];
                int offset = 0;
                while (!inflater.finished() && offset < savedSize) {
                    int n = inflater.inflate(restored, offset, savedSize - offset);
                    if (n == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) {
                            break;
                        }
                    }
                    offset += n;
                }
                Arrays.fill(data, (byte) 0);
                System.arraycopy(restored, 0, data, 0, Math.min(offset, data.length));
            } catch (DataFormatException ignored) {
                // Keep zeroed RAM if NBT data is corrupt.
            } finally {
                inflater.end();
            }
        }
    }
}
