package com.ocriscv.cpu;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Zicsr machine-mode Control and Status Registers (CSRs) for RV64IMAC.
 */
public final class CsrFile {

    // Machine Information Registers (read-only)
    public static final int CSR_MVENDORID = 0xF11;
    public static final int CSR_MARCHID = 0xF12;
    public static final int CSR_MIMPID = 0xF13;
    public static final int CSR_MHARTID = 0xF14;

    // Machine Trap Setup
    public static final int CSR_MSTATUS = 0x300;
    public static final int CSR_MISA = 0x301;
    public static final int CSR_MIE = 0x304;
    public static final int CSR_MTVEC = 0x305;
    public static final int CSR_MCOUNTEREN = 0x306;

    // Machine Trap Handling
    public static final int CSR_MSCRATCH = 0x340;
    public static final int CSR_MEPC = 0x341;
    public static final int CSR_MCAUSE = 0x342;
    public static final int CSR_MTVAL = 0x343;
    public static final int CSR_MIP = 0x344;

    // Machine Counters / Timers
    public static final int CSR_MCYCLE = 0xB00;
    public static final int CSR_MINSTRET = 0xB02;

    // Unprivileged Counter Shadows (read-only)
    public static final int CSR_CYCLE = 0xC00;
    public static final int CSR_TIME = 0xC01;
    public static final int CSR_INSTRET = 0xC02;

    /** MXL = 2 (64-bit) | Extensions: A (0), C (2), I (8), M (12). */
    public static final long MISA_RV64IMAC = (2L << 62) | (1L << 0) | (1L << 2) | (1L << 8) | (1L << 12);

    public static final long MSTATUS_MIE = 1L << 3;
    public static final long MSTATUS_MPIE = 1L << 7;
    public static final long MSTATUS_MPP_MASK = 3L << 11;
    public static final long MSTATUS_MPP_MACHINE = 3L << 11;

    private long mstatus = MSTATUS_MPP_MACHINE;
    private long mie;
    private long mtvec;
    private long mcounteren;
    private long mscratch;
    private long mepc;
    private long mcause;
    private long mtval;
    private long mip;
    private long mcycle;
    private long minstret;

    /** Host-supplied wall/uptime clock (milliseconds or ticks) returned by CSR_TIME. */
    private long timeValue;

    public void reset() {
        mstatus = MSTATUS_MPP_MACHINE;
        mie = 0L;
        mtvec = 0L;
        mcounteren = 0L;
        mscratch = 0L;
        mepc = 0L;
        mcause = 0L;
        mtval = 0L;
        mip = 0L;
        mcycle = 0L;
        minstret = 0L;
    }

    public void incrementRetired() {
        mcycle++;
        minstret++;
    }

    public void setTimeValue(long timeValue) {
        this.timeValue = timeValue;
    }

    public long getMstatus() {
        return mstatus;
    }

    public void setMstatus(long value) {
        // Keep MPP=M (11) since this implementation operates in Machine mode.
        this.mstatus = (value & (MSTATUS_MIE | MSTATUS_MPIE)) | MSTATUS_MPP_MACHINE;
    }

    public long getMtvec() {
        return mtvec;
    }

    public long getMepc() {
        return mepc;
    }

    public void setMepc(long value) {
        this.mepc = value & ~1L;
    }

    public long getMcause() {
        return mcause;
    }

    public void setMcause(long value) {
        this.mcause = value;
    }

    public long getMtval() {
        return mtval;
    }

    public void setMtval(long value) {
        this.mtval = value;
    }

    public long getMcycle() {
        return mcycle;
    }

    public long getMinstret() {
        return minstret;
    }

    public static boolean isReadOnly(int csr) {
        return ((csr >>> 10) & 0x3) == 0x3;
    }

    public long read(int csr, long pc) throws TrapException {
        switch (csr) {
            case CSR_MVENDORID:
                return 0L;
            case CSR_MARCHID:
                return 0x4F43_5256L; // "OCRV"
            case CSR_MIMPID:
                return 0x0001_0000L;
            case CSR_MHARTID:
                return 0L;
            case CSR_MSTATUS:
                return mstatus;
            case CSR_MISA:
                return MISA_RV64IMAC;
            case CSR_MIE:
                return mie;
            case CSR_MTVEC:
                return mtvec;
            case CSR_MCOUNTEREN:
                return mcounteren;
            case CSR_MSCRATCH:
                return mscratch;
            case CSR_MEPC:
                return mepc;
            case CSR_MCAUSE:
                return mcause;
            case CSR_MTVAL:
                return mtval;
            case CSR_MIP:
                return mip;
            case CSR_MCYCLE:
            case CSR_CYCLE:
                return mcycle;
            case CSR_TIME:
                return timeValue;
            case CSR_MINSTRET:
            case CSR_INSTRET:
                return minstret;
            default:
                throw new TrapException(
                    TrapException.CAUSE_ILLEGAL_INSN,
                    csr,
                    String.format("Read from unsupported CSR 0x%03x at pc=0x%016x", csr, pc));
        }
    }

    public void write(int csr, long value, long pc) throws TrapException {
        if (isReadOnly(csr)) {
            throw new TrapException(
                TrapException.CAUSE_ILLEGAL_INSN,
                csr,
                String.format("Write to read-only CSR 0x%03x at pc=0x%016x", csr, pc));
        }
        switch (csr) {
            case CSR_MSTATUS:
                setMstatus(value);
                break;
            case CSR_MISA:
                // WARL: ISA extensions are fixed.
                break;
            case CSR_MIE:
                mie = value;
                break;
            case CSR_MTVEC:
                // Support Direct (mode 0) and Vectored (mode 1), clear bit 1.
                mtvec = value & ~2L;
                break;
            case CSR_MCOUNTEREN:
                mcounteren = value & 0x7L;
                break;
            case CSR_MSCRATCH:
                mscratch = value;
                break;
            case CSR_MEPC:
                mepc = value & ~1L;
                break;
            case CSR_MCAUSE:
                mcause = value;
                break;
            case CSR_MTVAL:
                mtval = value;
                break;
            case CSR_MIP:
                mip = value;
                break;
            case CSR_MCYCLE:
                mcycle = value;
                break;
            case CSR_MINSTRET:
                minstret = value;
                break;
            default:
                throw new TrapException(
                    TrapException.CAUSE_ILLEGAL_INSN,
                    csr,
                    String.format("Write to unsupported CSR 0x%03x at pc=0x%016x", csr, pc));
        }
    }

    public void save(NBTTagCompound nbt) {
        nbt.setLong("mstatus", mstatus);
        nbt.setLong("mie", mie);
        nbt.setLong("mtvec", mtvec);
        nbt.setLong("mcounteren", mcounteren);
        nbt.setLong("mscratch", mscratch);
        nbt.setLong("mepc", mepc);
        nbt.setLong("mcause", mcause);
        nbt.setLong("mtval", mtval);
        nbt.setLong("mip", mip);
        nbt.setLong("mcycle", mcycle);
        nbt.setLong("minstret", minstret);
    }

    public void load(NBTTagCompound nbt) {
        if (nbt.hasKey("mstatus")) {
            setMstatus(nbt.getLong("mstatus"));
        }
        mie = nbt.getLong("mie");
        mtvec = nbt.getLong("mtvec");
        mcounteren = nbt.getLong("mcounteren");
        mscratch = nbt.getLong("mscratch");
        mepc = nbt.getLong("mepc");
        mcause = nbt.getLong("mcause");
        mtval = nbt.getLong("mtval");
        mip = nbt.getLong("mip");
        mcycle = nbt.getLong("mcycle");
        minstret = nbt.getLong("minstret");
    }
}
