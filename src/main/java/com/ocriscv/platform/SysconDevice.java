package com.ocriscv.platform;

import net.minecraft.nbt.NBTTagCompound;

/**
 * SiFive Test / Syscon poweroff &amp; reboot MMIO device compatible with QEMU {@code virt}.
 *
 * <p>
 * Writing {@code 0x5555} (or {@code 0x3333}) in the low 16 bits at offset 0 requests shutdown;
 * writing {@code 0x7777} requests reboot.
 */
public final class SysconDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x0010_0000L;
    public static final long SIZE = 0x1000L;

    public static final int ACTION_NONE = 0;
    public static final int ACTION_SHUTDOWN = 1;
    public static final int ACTION_REBOOT = 2;

    public static final int FINISHER_FAIL = 0x3333;
    public static final int FINISHER_PASS = 0x5555;
    public static final int FINISHER_RESET = 0x7777;

    private static final String NBT_ACTION = "sysconAction";

    private volatile int requestedAction = ACTION_NONE;

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public int getRequestedAction() {
        return requestedAction;
    }

    public synchronized void clearRequestedAction() {
        requestedAction = ACTION_NONE;
    }

    private synchronized void handleCommand(int value) {
        int code = value & 0xFFFF;
        if (code == FINISHER_PASS || code == FINISHER_FAIL) {
            requestedAction = ACTION_SHUTDOWN;
        } else if (code == FINISHER_RESET) {
            requestedAction = ACTION_REBOOT;
        }
    }

    @Override
    public int read8(long offset) {
        return 0;
    }

    @Override
    public int read16(long offset) {
        return 0;
    }

    @Override
    public int read32(long offset) {
        return 0;
    }

    @Override
    public long read64(long offset) {
        return 0L;
    }

    @Override
    public void write8(long offset, int value) {
        // Syscon commands are 16/32-bit writes.
    }

    @Override
    public void write16(long offset, int value) {
        if (offset == 0L) {
            handleCommand(value);
        }
    }

    @Override
    public void write32(long offset, int value) {
        if (offset == 0L) {
            handleCommand(value);
        }
    }

    @Override
    public void write64(long offset, long value) {
        if (offset == 0L) {
            handleCommand((int) value);
        }
    }

    @Override
    public synchronized void reset() {
        requestedAction = ACTION_NONE;
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_ACTION, requestedAction);
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        requestedAction = nbt.getInteger(NBT_ACTION);
    }
}
