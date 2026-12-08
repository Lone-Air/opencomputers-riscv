package com.ocriscv.platform;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Memory-mapped I/O (MMIO) device attached to {@link PhysicalBus}.
 *
 * <p>
 * All {@code offset} arguments are relative to {@link #getBaseAddress()} and are guaranteed by the bus
 * to satisfy {@code 0 <= offset && offset + width <= getSize()}.
 */
public interface MmioDevice {

    long getBaseAddress();

    long getSize();

    int read8(long offset);

    int read16(long offset);

    int read32(long offset);

    long read64(long offset);

    void write8(long offset, int value);

    void write16(long offset, int value);

    void write32(long offset, int value);

    void write64(long offset, long value);

    void reset();

    void save(NBTTagCompound nbt);

    void load(NBTTagCompound nbt);
}
