package com.ocriscv.platform;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.CsrFile;

/**
 * SiFive Core Local Interruptor (CLINT) compatible with QEMU {@code virt} (hart 0).
 *
 * <p>
 * Drives both M-mode timer/software interrupts ({@code mtimecmp -> MTIP}, {@code msip -> MSIP})
 * for firmware/OpenSBI boots and S-mode Host SBI timer/IPI interrupts ({@code stimecmp -> STIP},
 * {@code sbiIpiPending -> SSIP}) for direct Supervisor-mode Linux boots.
 */
public final class ClintDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x0200_0000L;
    public static final long SIZE = 0x10000L;
    public static final long TIMEBASE_HZ = 10_000_000L;

    public static final long MSIP_OFFSET = 0x0000L;
    public static final long MTIMECMP_OFFSET = 0x4000L;
    public static final long MTIME_OFFSET = 0xBFF8L;

    private static final String NBT_MSIP = "clintMsip";
    private static final String NBT_MTIMECMP = "clintMtimecmp";
    private static final String NBT_MTIME = "clintMtime";
    private static final String NBT_STIMECMP = "clintStimecmp";
    private static final String NBT_SBI_TIMER_ARMED = "clintSbiTimerArmed";
    private static final String NBT_SBI_IPI = "clintSbiIpi";

    private int msip;
    private long mtimecmp = -1L;
    private long mtime;
    private long stimecmp = -1L;
    private boolean sbiTimerArmed;
    private boolean sbiIpiPending;

    private CsrFile attachedCsrs;

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public void attachCsrs(CsrFile csrs) {
        this.attachedCsrs = csrs;
        if (csrs != null) {
            syncCsrs(csrs);
        }
    }

    public long getMtime() {
        return mtime;
    }

    public long getMtimecmp() {
        return mtimecmp;
    }

    public long getStimecmp() {
        return stimecmp;
    }

    public boolean isSbiTimerArmed() {
        return sbiTimerArmed;
    }

    public int getMsip() {
        return msip;
    }

    public boolean isSbiIpiPending() {
        return sbiIpiPending;
    }

    /**
     * Advances {@code mtime} by {@code deltaTicks} and synchronizes CSR time and timer/software
     * interrupt pending bits.
     */
    public void tick(long deltaTicks, CsrFile csrs) {
        if (deltaTicks > 0L) {
            mtime += deltaTicks;
        }
        if (csrs != null) {
            attachedCsrs = csrs;
            syncCsrs(csrs);
        }
    }

    /**
     * Programs the Host SBI S-mode timer target ({@code sbi_set_timer}). Clears {@code STIP}
     * immediately unless {@code mtime >= stimecmp} (unsigned).
     */
    public void setSbiTimer(long stimecmp, CsrFile csrs) {
        this.stimecmp = stimecmp;
        this.sbiTimerArmed = true;
        if (csrs != null) {
            attachedCsrs = csrs;
            if (Long.compareUnsigned(mtime, this.stimecmp) >= 0) {
                csrs.setMipBits(CsrFile.MIP_STIP);
            } else {
                csrs.clearMipBits(CsrFile.MIP_STIP);
            }
        }
    }

    public void setMsip(int val, CsrFile csrs) {
        this.msip = val & 1;
        if (csrs != null) {
            attachedCsrs = csrs;
            if (this.msip != 0) {
                csrs.setMipBits(CsrFile.MIP_MSIP);
            } else {
                csrs.clearMipBits(CsrFile.MIP_MSIP);
            }
        }
    }

    public void setSbiIpi(boolean pending, CsrFile csrs) {
        this.sbiIpiPending = pending;
        if (csrs != null) {
            attachedCsrs = csrs;
            if (pending) {
                csrs.setMipBits(CsrFile.MIP_SSIP);
            } else {
                csrs.clearMipBits(CsrFile.MIP_SSIP);
            }
        }
    }

    private void syncCsrs(CsrFile csrs) {
        csrs.setTimeValue(mtime);
        if ((msip & 1) != 0) {
            csrs.setMipBits(CsrFile.MIP_MSIP);
        } else {
            csrs.clearMipBits(CsrFile.MIP_MSIP);
        }
        if (Long.compareUnsigned(mtime, mtimecmp) >= 0) {
            csrs.setMipBits(CsrFile.MIP_MTIP);
        } else {
            csrs.clearMipBits(CsrFile.MIP_MTIP);
        }
        if (sbiTimerArmed) {
            if (Long.compareUnsigned(mtime, stimecmp) >= 0) {
                csrs.setMipBits(CsrFile.MIP_STIP);
            } else {
                csrs.clearMipBits(CsrFile.MIP_STIP);
            }
        }
    }

    @Override
    public int read8(long offset) {
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 3L) * 8L);
        return (word >>> shift) & 0xFF;
    }

    @Override
    public int read16(long offset) {
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 2L) * 8L);
        return (word >>> shift) & 0xFFFF;
    }

    @Override
    public int read32(long offset) {
        if (offset == MSIP_OFFSET) {
            return msip & 1;
        }
        if (offset == MTIMECMP_OFFSET) {
            return (int) mtimecmp;
        }
        if (offset == MTIMECMP_OFFSET + 4L) {
            return (int) (mtimecmp >>> 32);
        }
        if (offset == MTIME_OFFSET) {
            return (int) mtime;
        }
        if (offset == MTIME_OFFSET + 4L) {
            return (int) (mtime >>> 32);
        }
        return 0;
    }

    @Override
    public long read64(long offset) {
        if (offset == MSIP_OFFSET) {
            return msip & 1L;
        }
        if (offset == MTIMECMP_OFFSET) {
            return mtimecmp;
        }
        if (offset == MTIME_OFFSET) {
            return mtime;
        }
        long lo = read32(offset) & 0xFFFF_FFFFL;
        long hi = read32(offset + 4L) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    @Override
    public void write8(long offset, int value) {
        long aligned = offset & ~3L;
        int shift = (int) ((offset & 3L) * 8L);
        int mask = ~(0xFF << shift);
        int merged = (read32(aligned) & mask) | ((value & 0xFF) << shift);
        write32(aligned, merged);
    }

    @Override
    public void write16(long offset, int value) {
        long aligned = offset & ~3L;
        int shift = (int) ((offset & 2L) * 8L);
        int mask = ~(0xFFFF << shift);
        int merged = (read32(aligned) & mask) | ((value & 0xFFFF) << shift);
        write32(aligned, merged);
    }

    @Override
    public void write32(long offset, int value) {
        if (offset == MSIP_OFFSET) {
            msip = value & 1;
        } else if (offset == MTIMECMP_OFFSET) {
            mtimecmp = (mtimecmp & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
        } else if (offset == MTIMECMP_OFFSET + 4L) {
            mtimecmp = (mtimecmp & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
        } else if (offset == MTIME_OFFSET) {
            mtime = (mtime & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
        } else if (offset == MTIME_OFFSET + 4L) {
            mtime = (mtime & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
        } else {
            return;
        }
        if (attachedCsrs != null) {
            syncCsrs(attachedCsrs);
        }
    }

    @Override
    public void write64(long offset, long value) {
        if (offset == MSIP_OFFSET) {
            msip = (int) (value & 1L);
        } else if (offset == MTIMECMP_OFFSET) {
            mtimecmp = value;
        } else if (offset == MTIME_OFFSET) {
            mtime = value;
        } else {
            return;
        }
        if (attachedCsrs != null) {
            syncCsrs(attachedCsrs);
        }
    }

    @Override
    public void reset() {
        msip = 0;
        mtimecmp = -1L;
        mtime = 0L;
        stimecmp = -1L;
        sbiTimerArmed = false;
        sbiIpiPending = false;
        if (attachedCsrs != null) {
            attachedCsrs.setTimeValue(0L);
            attachedCsrs.clearMipBits(CsrFile.MIP_MSIP | CsrFile.MIP_MTIP | CsrFile.MIP_STIP | CsrFile.MIP_SSIP);
        }
    }

    @Override
    public void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_MSIP, msip);
        nbt.setLong(NBT_MTIMECMP, mtimecmp);
        nbt.setLong(NBT_MTIME, mtime);
        nbt.setLong(NBT_STIMECMP, stimecmp);
        nbt.setBoolean(NBT_SBI_TIMER_ARMED, sbiTimerArmed);
        nbt.setBoolean(NBT_SBI_IPI, sbiIpiPending);
    }

    @Override
    public void load(NBTTagCompound nbt) {
        msip = nbt.getInteger(NBT_MSIP) & 1;
        mtimecmp = nbt.hasKey(NBT_MTIMECMP) ? nbt.getLong(NBT_MTIMECMP) : -1L;
        mtime = nbt.getLong(NBT_MTIME);
        stimecmp = nbt.hasKey(NBT_STIMECMP) ? nbt.getLong(NBT_STIMECMP) : -1L;
        sbiTimerArmed = nbt.getBoolean(NBT_SBI_TIMER_ARMED);
        sbiIpiPending = nbt.getBoolean(NBT_SBI_IPI);
        if (attachedCsrs != null) {
            syncCsrs(attachedCsrs);
        }
    }
}
