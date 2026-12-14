package com.ocriscv.platform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import com.ocriscv.cpu.MemoryBus;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Physical address bus routing guest physical accesses to {@link RamMemory} (fast path)
 * or registered {@link MmioDevice}s, raising RISC-V access faults for unmapped addresses.
 */
public final class PhysicalBus implements MemoryBus {

    private final RamMemory ram;
    private final List<MmioDevice> devices = new ArrayList<MmioDevice>();
    private volatile MmioDevice[] deviceArray = new MmioDevice[0];

    public PhysicalBus(RamMemory ram) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
    }

    public synchronized void registerDevice(MmioDevice dev) {
        if (dev == null) {
            throw new IllegalArgumentException("device must not be null");
        }
        devices.add(dev);
        deviceArray = devices.toArray(new MmioDevice[devices.size()]);
    }

    public synchronized void unregisterDevice(MmioDevice dev) {
        if (dev != null && devices.remove(dev)) {
            deviceArray = devices.toArray(new MmioDevice[devices.size()]);
        }
    }

    public synchronized void clearDevices() {
        devices.clear();
        deviceArray = new MmioDevice[0];
    }

    public List<MmioDevice> getDevices() {
        return Collections.unmodifiableList(Arrays.asList(deviceArray));
    }

    @Override
    public RamMemory getRam() {
        return ram;
    }

    private boolean isRamAccess(long physAddr, int width) {
        long offset = physAddr - ram.getBaseAddress();
        return offset >= 0L && offset <= ram.getSizeBytes() - (long) width;
    }

    private MmioDevice findDevice(long physAddr, int width) {
        MmioDevice[] arr = this.deviceArray;
        for (int i = 0; i < arr.length; i++) {
            MmioDevice dev = arr[i];
            long off = physAddr - dev.getBaseAddress();
            if (off >= 0L && off <= dev.getSize() - width) {
                return dev;
            }
        }
        return null;
    }

    private static TrapException accessFault(long cause, long physAddr, int width) {
        return new TrapException(
            cause,
            physAddr,
            String.format("Unmapped physical memory access: addr=0x%016x width=%d", physAddr, width));
    }

    @Override
    public int fetch16(long physAddr) throws TrapException {
        if (isRamAccess(physAddr, 2)) {
            return ram.fetch16(physAddr);
        }
        MmioDevice dev = findDevice(physAddr, 2);
        if (dev != null) {
            return dev.read16(physAddr - dev.getBaseAddress()) & 0xFFFF;
        }
        throw accessFault(TrapException.CAUSE_INSN_ACCESS_FAULT, physAddr, 2);
    }

    @Override
    public byte read8(long physAddr) throws TrapException {
        if (isRamAccess(physAddr, 1)) {
            return ram.read8(physAddr);
        }
        MmioDevice dev = findDevice(physAddr, 1);
        if (dev != null) {
            return (byte) dev.read8(physAddr - dev.getBaseAddress());
        }
        throw accessFault(TrapException.CAUSE_LOAD_ACCESS_FAULT, physAddr, 1);
    }

    @Override
    public short read16(long physAddr) throws TrapException {
        if (isRamAccess(physAddr, 2)) {
            return ram.read16(physAddr);
        }
        MmioDevice dev = findDevice(physAddr, 2);
        if (dev != null) {
            return (short) dev.read16(physAddr - dev.getBaseAddress());
        }
        throw accessFault(TrapException.CAUSE_LOAD_ACCESS_FAULT, physAddr, 2);
    }

    @Override
    public int read32(long physAddr) throws TrapException {
        if (isRamAccess(physAddr, 4)) {
            return ram.read32(physAddr);
        }
        MmioDevice dev = findDevice(physAddr, 4);
        if (dev != null) {
            return dev.read32(physAddr - dev.getBaseAddress());
        }
        throw accessFault(TrapException.CAUSE_LOAD_ACCESS_FAULT, physAddr, 4);
    }

    @Override
    public long read64(long physAddr) throws TrapException {
        if (isRamAccess(physAddr, 8)) {
            return ram.read64(physAddr);
        }
        MmioDevice dev = findDevice(physAddr, 8);
        if (dev != null) {
            return dev.read64(physAddr - dev.getBaseAddress());
        }
        throw accessFault(TrapException.CAUSE_LOAD_ACCESS_FAULT, physAddr, 8);
    }

    @Override
    public void write8(long physAddr, int val) throws TrapException {
        if (isRamAccess(physAddr, 1)) {
            ram.write8(physAddr, val);
            return;
        }
        MmioDevice dev = findDevice(physAddr, 1);
        if (dev != null) {
            dev.write8(physAddr - dev.getBaseAddress(), val);
            return;
        }
        throw accessFault(TrapException.CAUSE_STORE_ACCESS_FAULT, physAddr, 1);
    }

    @Override
    public void write16(long physAddr, int val) throws TrapException {
        if (isRamAccess(physAddr, 2)) {
            ram.write16(physAddr, val);
            return;
        }
        MmioDevice dev = findDevice(physAddr, 2);
        if (dev != null) {
            dev.write16(physAddr - dev.getBaseAddress(), val);
            return;
        }
        throw accessFault(TrapException.CAUSE_STORE_ACCESS_FAULT, physAddr, 2);
    }

    @Override
    public void write32(long physAddr, int val) throws TrapException {
        if (isRamAccess(physAddr, 4)) {
            ram.write32(physAddr, val);
            return;
        }
        MmioDevice dev = findDevice(physAddr, 4);
        if (dev != null) {
            dev.write32(physAddr - dev.getBaseAddress(), val);
            return;
        }
        throw accessFault(TrapException.CAUSE_STORE_ACCESS_FAULT, physAddr, 4);
    }

    @Override
    public void write64(long physAddr, long val) throws TrapException {
        if (isRamAccess(physAddr, 8)) {
            ram.write64(physAddr, val);
            return;
        }
        MmioDevice dev = findDevice(physAddr, 8);
        if (dev != null) {
            dev.write64(physAddr - dev.getBaseAddress(), val);
            return;
        }
        throw accessFault(TrapException.CAUSE_STORE_ACCESS_FAULT, physAddr, 8);
    }

    @Override
    public byte[] readBytes(long physAddr, int len) throws TrapException {
        if (len < 0) {
            throw new TrapException(TrapException.CAUSE_LOAD_ACCESS_FAULT, physAddr, "Negative read length: " + len);
        }
        if (len == 0) {
            return new byte[0];
        }
        if (isRamAccess(physAddr, len)) {
            return ram.readBytes(physAddr, len);
        }
        MmioDevice dev = findDevice(physAddr, len);
        if (dev != null) {
            long baseOff = physAddr - dev.getBaseAddress();
            byte[] out = new byte[len];
            for (int i = 0; i < len; i++) {
                out[i] = (byte) dev.read8(baseOff + i);
            }
            return out;
        }
        throw accessFault(TrapException.CAUSE_LOAD_ACCESS_FAULT, physAddr, len);
    }

    @Override
    public void writeBytes(long physAddr, byte[] src, int srcOff, int len) throws TrapException {
        if (len < 0) {
            throw new TrapException(TrapException.CAUSE_STORE_ACCESS_FAULT, physAddr, "Negative write length: " + len);
        }
        if (len == 0) {
            return;
        }
        if (isRamAccess(physAddr, len)) {
            ram.writeBytes(physAddr, src, srcOff, len);
            return;
        }
        MmioDevice dev = findDevice(physAddr, len);
        if (dev != null) {
            long baseOff = physAddr - dev.getBaseAddress();
            for (int i = 0; i < len; i++) {
                dev.write8(baseOff + i, src[srcOff + i] & 0xFF);
            }
            return;
        }
        throw accessFault(TrapException.CAUSE_STORE_ACCESS_FAULT, physAddr, len);
    }
}
