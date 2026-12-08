package com.ocriscv.cpu;

/**
 * Physical memory bus abstraction connecting {@link RiscVCpu} and {@link Mmu} to RAM and MMIO devices.
 */
public interface MemoryBus {

    RamMemory getRam();

    int fetch16(long physAddr) throws TrapException;

    byte read8(long physAddr) throws TrapException;

    short read16(long physAddr) throws TrapException;

    int read32(long physAddr) throws TrapException;

    long read64(long physAddr) throws TrapException;

    void write8(long physAddr, int val) throws TrapException;

    void write16(long physAddr, int val) throws TrapException;

    void write32(long physAddr, int val) throws TrapException;

    void write64(long physAddr, long val) throws TrapException;

    byte[] readBytes(long physAddr, int len) throws TrapException;

    void writeBytes(long physAddr, byte[] src, int srcOff, int len) throws TrapException;

    /**
     * Wraps a standalone {@link RamMemory} instance as a {@link MemoryBus}.
     */
    static MemoryBus wrapRam(final RamMemory ram) {
        return new MemoryBus() {

            @Override
            public RamMemory getRam() {
                return ram;
            }

            @Override
            public int fetch16(long physAddr) throws TrapException {
                return ram.fetch16(physAddr);
            }

            @Override
            public byte read8(long physAddr) throws TrapException {
                return ram.read8(physAddr);
            }

            @Override
            public short read16(long physAddr) throws TrapException {
                return ram.read16(physAddr);
            }

            @Override
            public int read32(long physAddr) throws TrapException {
                return ram.read32(physAddr);
            }

            @Override
            public long read64(long physAddr) throws TrapException {
                return ram.read64(physAddr);
            }

            @Override
            public void write8(long physAddr, int val) throws TrapException {
                ram.write8(physAddr, val);
            }

            @Override
            public void write16(long physAddr, int val) throws TrapException {
                ram.write16(physAddr, val);
            }

            @Override
            public void write32(long physAddr, int val) throws TrapException {
                ram.write32(physAddr, val);
            }

            @Override
            public void write64(long physAddr, long val) throws TrapException {
                ram.write64(physAddr, val);
            }

            @Override
            public byte[] readBytes(long physAddr, int len) throws TrapException {
                return ram.readBytes(physAddr, len);
            }

            @Override
            public void writeBytes(long physAddr, byte[] src, int srcOff, int len) throws TrapException {
                ram.writeBytes(physAddr, src, srcOff, len);
            }
        };
    }
}
