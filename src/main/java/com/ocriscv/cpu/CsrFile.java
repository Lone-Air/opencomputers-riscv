package com.ocriscv.cpu;

import java.util.concurrent.atomic.AtomicLongFieldUpdater;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Control and Status Registers (CSRs) for RV64GC (Machine, Supervisor, User, and FP CSRs).
 */
public final class CsrFile {

    public static final int PRIV_U = 0;
    public static final int PRIV_S = 1;
    public static final int PRIV_M = 3;

    // Unprivileged Floating-Point CSRs
    public static final int CSR_FFLAGS = 0x001;
    public static final int CSR_FRM = 0x002;
    public static final int CSR_FCSR = 0x003;

    // Unprivileged Vector CSRs (RVV 1.0)
    public static final int CSR_VSTART = 0x008;
    public static final int CSR_VXSAT = 0x009;
    public static final int CSR_VXRM = 0x00A;
    public static final int CSR_VCSR = 0x00F;

    // Supervisor Trap Setup
    public static final int CSR_SSTATUS = 0x100;
    public static final int CSR_SIE = 0x104;
    public static final int CSR_STVEC = 0x105;
    public static final int CSR_SCOUNTEREN = 0x106;
    public static final int CSR_SENVCFG = 0x10A;

    // Supervisor Trap Handling
    public static final int CSR_SSCRATCH = 0x140;
    public static final int CSR_SEPC = 0x141;
    public static final int CSR_SCAUSE = 0x142;
    public static final int CSR_STVAL = 0x143;
    public static final int CSR_SIP = 0x144;

    // Supervisor Protection and Translation
    public static final int CSR_SATP = 0x180;

    // Machine Trap Setup
    public static final int CSR_MSTATUS = 0x300;
    public static final int CSR_MISA = 0x301;
    public static final int CSR_MEDELEG = 0x302;
    public static final int CSR_MIDELEG = 0x303;
    public static final int CSR_MIE = 0x304;
    public static final int CSR_MTVEC = 0x305;
    public static final int CSR_MCOUNTEREN = 0x306;
    public static final int CSR_MENVCFG = 0x30A;
    public static final int CSR_MCOUNTINHIBIT = 0x320;

    // Machine Trap Handling
    public static final int CSR_MSCRATCH = 0x340;
    public static final int CSR_MEPC = 0x341;
    public static final int CSR_MCAUSE = 0x342;
    public static final int CSR_MTVAL = 0x343;
    public static final int CSR_MIP = 0x344;

    // Machine Memory Protection (WARL stubs)
    public static final int CSR_PMPCFG0 = 0x3A0;
    public static final int CSR_PMPCFG3 = 0x3A3;
    public static final int CSR_PMPADDR0 = 0x3B0;
    public static final int CSR_PMPADDR15 = 0x3BF;

    // Machine Counters / Timers
    public static final int CSR_MCYCLE = 0xB00;
    public static final int CSR_MINSTRET = 0xB02;

    // Unprivileged Counter Shadows & Vector Read-Only CSRs
    public static final int CSR_CYCLE = 0xC00;
    public static final int CSR_TIME = 0xC01;
    public static final int CSR_INSTRET = 0xC02;
    public static final int CSR_VL = 0xC20;
    public static final int CSR_VTYPE = 0xC21;
    public static final int CSR_VLENB = 0xC22;

    /** Default invalid vector type (vill = 1) per RVV 1.0 reset state. */
    public static final long VTYPE_VILL = 0x8000_0000_0000_0000L;

    // Machine Information Registers (read-only)
    public static final int CSR_MVENDORID = 0xF11;
    public static final int CSR_MARCHID = 0xF12;
    public static final int CSR_MIMPID = 0xF13;
    public static final int CSR_MHARTID = 0xF14;
    public static final int CSR_MCONFIGPTR = 0xF15;

    /** MXL = 2 (64-bit) | Extensions: A (0), C (2), I (8), M (12). */
    public static final long MISA_RV64IMAC = (2L << 62) | (1L << 0) | (1L << 2) | (1L << 8) | (1L << 12);

    /** MXL = 2 (64-bit) | Extensions: A (0), C (2), D (3), F (5), I (8), M (12), S (18), U (20). */
    public static final long MISA_RV64GC = (2L << 62) | (1L << 0)
        | (1L << 2)
        | (1L << 3)
        | (1L << 5)
        | (1L << 8)
        | (1L << 12)
        | (1L << 18)
        | (1L << 20);

    /** RV64GC + V (bit 21: Vector Extension 1.0). */
    public static final long MISA_RV64GCV = MISA_RV64GC | (1L << 21);

    // mstatus / sstatus bit definitions
    public static final long MSTATUS_SIE = 1L << 1;
    public static final long MSTATUS_MIE = 1L << 3;
    public static final long MSTATUS_SPIE = 1L << 5;
    public static final long MSTATUS_MPIE = 1L << 7;
    public static final long MSTATUS_SPP = 1L << 8;
    public static final int MSTATUS_VS_SHIFT = 9;
    public static final long MSTATUS_VS_MASK = 3L << 9;
    public static final long MSTATUS_VS_OFF = 0L;
    public static final long MSTATUS_VS_INITIAL = 1L << 9;
    public static final long MSTATUS_VS_CLEAN = 2L << 9;
    public static final long MSTATUS_VS_DIRTY = 3L << 9;
    public static final int MSTATUS_MPP_SHIFT = 11;
    public static final long MSTATUS_MPP_MASK = 3L << 11;
    public static final long MSTATUS_MPP_MACHINE = 3L << 11;
    public static final int MSTATUS_FS_SHIFT = 13;
    public static final long MSTATUS_FS_MASK = 3L << 13;
    public static final long MSTATUS_FS_OFF = 0L;
    public static final long MSTATUS_FS_INITIAL = 1L << 13;
    public static final long MSTATUS_FS_CLEAN = 2L << 13;
    public static final long MSTATUS_FS_DIRTY = 3L << 13;
    public static final long MSTATUS_MPRV = 1L << 17;
    public static final long MSTATUS_SUM = 1L << 18;
    public static final long MSTATUS_MXR = 1L << 19;
    public static final long MSTATUS_TVM = 1L << 20;
    public static final long MSTATUS_TW = 1L << 21;
    public static final long MSTATUS_TSR = 1L << 22;
    public static final long MSTATUS_UXL_64 = 2L << 32;
    public static final long MSTATUS_SXL_64 = 2L << 34;
    public static final long MSTATUS_SD = 1L << 63;

    private static final long MSTATUS_WRITE_MASK = MSTATUS_SIE | MSTATUS_MIE
        | MSTATUS_SPIE
        | MSTATUS_MPIE
        | MSTATUS_SPP
        | MSTATUS_VS_MASK
        | MSTATUS_MPP_MASK
        | MSTATUS_FS_MASK
        | MSTATUS_MPRV
        | MSTATUS_SUM
        | MSTATUS_MXR
        | MSTATUS_TVM
        | MSTATUS_TW
        | MSTATUS_TSR;

    private static final long SSTATUS_WRITE_MASK = MSTATUS_SIE | MSTATUS_SPIE
        | MSTATUS_SPP
        | MSTATUS_VS_MASK
        | MSTATUS_FS_MASK
        | MSTATUS_SUM
        | MSTATUS_MXR;

    private static final long SSTATUS_READ_MASK = SSTATUS_WRITE_MASK | MSTATUS_UXL_64 | MSTATUS_SD;

    private static final long DEFAULT_MSTATUS = MSTATUS_MPP_MACHINE | MSTATUS_FS_INITIAL
        | MSTATUS_UXL_64
        | MSTATUS_SXL_64;

    // Interrupt pending / enable bits (mip / mie / sip / sie / mideleg)
    public static final long MIP_SSIP = 1L << 1;
    public static final long MIP_MSIP = 1L << 3;
    public static final long MIP_STIP = 1L << 5;
    public static final long MIP_MTIP = 1L << 7;
    public static final long MIP_SEIP = 1L << 9;
    public static final long MIP_MEIP = 1L << 11;

    private static final long MIP_S_MASK = MIP_SSIP | MIP_STIP | MIP_SEIP;
    private static final long MIP_ALL_MASK = MIP_SSIP | MIP_MSIP | MIP_STIP | MIP_MTIP | MIP_SEIP | MIP_MEIP;

    /** Standard delegation when Host SBI emulates M-mode firmware for direct S-mode Linux boot. */
    private static final long HOST_SBI_MEDELEG = (1L << TrapException.CAUSE_INSN_MISALIGNED)
        | (1L << TrapException.CAUSE_INSN_ACCESS_FAULT)
        | (1L << TrapException.CAUSE_ILLEGAL_INSN)
        | (1L << TrapException.CAUSE_BREAKPOINT)
        | (1L << TrapException.CAUSE_LOAD_MISALIGNED)
        | (1L << TrapException.CAUSE_LOAD_ACCESS_FAULT)
        | (1L << TrapException.CAUSE_STORE_MISALIGNED)
        | (1L << TrapException.CAUSE_STORE_ACCESS_FAULT)
        | (1L << TrapException.CAUSE_ECALL_U)
        | (1L << TrapException.CAUSE_INSN_PAGE_FAULT)
        | (1L << TrapException.CAUSE_LOAD_PAGE_FAULT)
        | (1L << TrapException.CAUSE_STORE_PAGE_FAULT);

    private static final AtomicLongFieldUpdater<CsrFile> MIP_UPDATER = AtomicLongFieldUpdater
        .newUpdater(CsrFile.class, "mip");

    private int hartId;
    private long misa = MISA_RV64IMAC;
    private long mstatus = DEFAULT_MSTATUS;
    private long medeleg;
    private long mideleg;
    private long mie;
    private long mtvec;
    private long mcounteren;
    private long mscratch;
    private long mepc;
    private long mcause;
    private long mtval;
    private volatile long mip;
    private long mcycle;
    private long minstret;

    // Supervisor CSRs
    private long stvec;
    private long scounteren;
    private long sscratch;
    private long sepc;
    private long scause;
    private long stval;
    private long satp;

    // Floating-point control & status register (bits [7:5] = frm, bits [4:0] = fflags)
    private int fcsr;

    // RVV 1.0 vector CSRs
    private long vstart;
    private int vcsr;
    private long vl;
    private long vtype = VTYPE_VILL;

    /** Host-supplied wall/uptime clock (or CLINT mtime) returned by CSR_TIME. */
    private long timeValue;

    public void reset() {
        misa = MISA_RV64IMAC;
        mstatus = DEFAULT_MSTATUS;
        medeleg = 0L;
        mideleg = 0L;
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
        stvec = 0L;
        scounteren = 0L;
        sscratch = 0L;
        sepc = 0L;
        scause = 0L;
        stval = 0L;
        satp = 0L;
        fcsr = 0;
        vstart = 0L;
        vcsr = 0;
        vl = 0L;
        vtype = VTYPE_VILL;
    }

    /**
     * Configures M-mode trap/interrupt delegation and counter access as OpenSBI does before entering S-mode.
     */
    public void configureHostSbiDelegation() {
        medeleg = HOST_SBI_MEDELEG;
        mideleg = MIP_S_MASK;
        mcounteren = 0x7L;
    }

    public void incrementRetired() {
        mcycle++;
        minstret++;
    }

    public void setTimeValue(long timeValue) {
        this.timeValue = timeValue;
    }

    public long getTimeValue() {
        return timeValue;
    }

    public int getHartId() {
        return hartId;
    }

    public void setHartId(int hartId) {
        this.hartId = Math.max(0, hartId);
    }

    public long getMisa() {
        return misa;
    }

    public void setMisa(long misa) {
        this.misa = misa;
    }

    public long getMstatus() {
        return mstatus;
    }

    public void setMstatus(long value) {
        long prevMpp = this.mstatus & MSTATUS_MPP_MASK;
        long next = (value & MSTATUS_WRITE_MASK) | MSTATUS_UXL_64 | MSTATUS_SXL_64;
        // MPP = 2 is reserved (WARL): keep previous legal MPP value.
        if (((next & MSTATUS_MPP_MASK) >>> MSTATUS_MPP_SHIFT) == 2L) {
            next = (next & ~MSTATUS_MPP_MASK) | prevMpp;
        }
        if ((next & MSTATUS_FS_MASK) == MSTATUS_FS_DIRTY || (next & MSTATUS_VS_MASK) == MSTATUS_VS_DIRTY) {
            next |= MSTATUS_SD;
        }
        this.mstatus = next;
    }

    public boolean isFpEnabled() {
        return (mstatus & MSTATUS_FS_MASK) != MSTATUS_FS_OFF;
    }

    public void markFpDirty() {
        mstatus = (mstatus & ~MSTATUS_FS_MASK) | MSTATUS_FS_DIRTY | MSTATUS_SD;
    }

    public boolean isVectorEnabled() {
        return (mstatus & MSTATUS_VS_MASK) != MSTATUS_VS_OFF;
    }

    public void markVectorDirty() {
        mstatus = (mstatus & ~MSTATUS_VS_MASK) | MSTATUS_VS_DIRTY | MSTATUS_SD;
    }

    public long getMedeleg() {
        return medeleg;
    }

    public void setMedeleg(long value) {
        this.medeleg = value & ~(1L << TrapException.CAUSE_ECALL_M);
    }

    public long getMideleg() {
        return mideleg;
    }

    public void setMideleg(long value) {
        this.mideleg = value & MIP_S_MASK;
    }

    public long getMie() {
        return mie;
    }

    public void setMie(long value) {
        this.mie = value & MIP_ALL_MASK;
    }

    public long getMip() {
        return mip;
    }

    public void setMip(long value) {
        this.mip = value & MIP_ALL_MASK;
    }

    public void setMipBits(long mask) {
        long bits = mask & MIP_ALL_MASK;
        if (bits == 0L) {
            return;
        }
        while (true) {
            long cur = this.mip;
            long next = cur | bits;
            if (next == cur || MIP_UPDATER.compareAndSet(this, cur, next)) {
                return;
            }
        }
    }

    public void clearMipBits(long mask) {
        long bits = mask & MIP_ALL_MASK;
        if (bits == 0L) {
            return;
        }
        while (true) {
            long cur = this.mip;
            long next = cur & ~bits;
            if (next == cur || MIP_UPDATER.compareAndSet(this, cur, next)) {
                return;
            }
        }
    }

    public long getMtvec() {
        return mtvec;
    }

    public void setMtvec(long value) {
        this.mtvec = value & ~2L;
    }

    public long getMcounteren() {
        return mcounteren;
    }

    public void setMcounteren(long value) {
        this.mcounteren = value & 0x7L;
    }

    public long getMscratch() {
        return mscratch;
    }

    public void setMscratch(long value) {
        this.mscratch = value;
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

    public long getStvec() {
        return stvec;
    }

    public void setStvec(long value) {
        this.stvec = value & ~2L;
    }

    public long getScounteren() {
        return scounteren;
    }

    public void setScounteren(long value) {
        this.scounteren = value & 0x7L;
    }

    public long getSscratch() {
        return sscratch;
    }

    public void setSscratch(long value) {
        this.sscratch = value;
    }

    public long getSepc() {
        return sepc;
    }

    public void setSepc(long value) {
        this.sepc = value & ~1L;
    }

    public long getScause() {
        return scause;
    }

    public void setScause(long value) {
        this.scause = value;
    }

    public long getStval() {
        return stval;
    }

    public void setStval(long value) {
        this.stval = value;
    }

    public long getSatp() {
        return satp;
    }

    public void setSatp(long value) {
        int mode = (int) ((value >>> 60) & 0xFL);
        if (mode == Mmu.SATP_MODE_BARE) {
            satp = value & 0x0FFF_FFFF_FFFFL;
        } else if (mode == Mmu.SATP_MODE_SV39) {
            // ASIDLEN = 0 (bits 59:44 hardwired to 0), 44-bit PPN.
            satp = (((long) mode) << 60) | (value & 0x0FFF_FFFF_FFFFL);
        }
        // Any unsupported mode (e.g. Sv48/Sv57) is ignored per RISC-V WARL rules.
    }

    public int getFflags() {
        return fcsr & 0x1F;
    }

    public void setFflags(int flags) {
        fcsr = (fcsr & ~0x1F) | (flags & 0x1F);
        markFpDirty();
    }

    public void accrueFflags(int flags) {
        int masked = flags & 0x1F;
        if (masked != 0) {
            fcsr |= masked;
            markFpDirty();
        }
    }

    public int getFrm() {
        return (fcsr >>> 5) & 0x7;
    }

    public void setFrm(int frm) {
        fcsr = (fcsr & 0x1F) | ((frm & 0x7) << 5);
        markFpDirty();
    }

    public int getFcsr() {
        return fcsr & 0xFF;
    }

    public void setFcsr(int value) {
        fcsr = value & 0xFF;
        markFpDirty();
    }

    public void setFcsrRaw(int value) {
        fcsr = value & 0xFF;
    }

    public long getVstart() {
        return vstart;
    }

    public void setVstart(long value) {
        vstart = value & 0xFFFFL;
        markVectorDirty();
    }

    public void setVstartRaw(long value) {
        vstart = value & 0xFFFFL;
    }

    public int getVcsr() {
        return vcsr & 0x7;
    }

    public void setVcsr(int value) {
        vcsr = value & 0x7;
        markVectorDirty();
    }

    public void setVcsrRaw(int value) {
        vcsr = value & 0x7;
    }

    public int getVxsat() {
        return vcsr & 0x1;
    }

    public void setVxsat(int value) {
        vcsr = (vcsr & ~0x1) | (value & 0x1);
        markVectorDirty();
    }

    public int getVxrm() {
        return (vcsr >>> 1) & 0x3;
    }

    public void setVxrm(int value) {
        vcsr = (vcsr & 0x1) | ((value & 0x3) << 1);
        markVectorDirty();
    }

    public long getVl() {
        return vl;
    }

    public void setVl(long value) {
        vl = value;
    }

    public long getVtype() {
        return vtype;
    }

    public void setVtype(long value) {
        vtype = value;
    }

    public long getMcycle() {
        return mcycle;
    }

    public void setMcycle(long value) {
        this.mcycle = value;
    }

    public long getMinstret() {
        return minstret;
    }

    public void setMinstret(long value) {
        this.minstret = value;
    }

    public static boolean isReadOnly(int csr) {
        return ((csr >>> 10) & 0x3) == 0x3;
    }

    public long read(int csr, long pc) throws TrapException {
        return read(csr, pc, PRIV_M);
    }

    public void write(int csr, long value, long pc) throws TrapException {
        write(csr, value, pc, PRIV_M);
    }

    public long read(int csr, long pc, int priv) throws TrapException {
        checkPrivilege(csr, pc, priv);

        // WARL PMP CSRs (pmpcfg0..3 and pmpaddr0..15)
        if ((csr >= CSR_PMPCFG0 && csr <= CSR_PMPCFG3) || (csr >= CSR_PMPADDR0 && csr <= CSR_PMPADDR15)) {
            return 0L;
        }

        switch (csr) {
            case CSR_FFLAGS:
                checkFpAccess(csr, pc);
                return fcsr & 0x1FL;
            case CSR_FRM:
                checkFpAccess(csr, pc);
                return (fcsr >>> 5) & 0x7L;
            case CSR_FCSR:
                checkFpAccess(csr, pc);
                return fcsr & 0xFFL;

            case CSR_VSTART:
                checkVectorAccess(csr, pc);
                return vstart;
            case CSR_VXSAT:
                checkVectorAccess(csr, pc);
                return vcsr & 0x1L;
            case CSR_VXRM:
                checkVectorAccess(csr, pc);
                return (vcsr >>> 1) & 0x3L;
            case CSR_VCSR:
                checkVectorAccess(csr, pc);
                return vcsr & 0x7L;
            case CSR_VL:
                checkVectorAccess(csr, pc);
                return vl;
            case CSR_VTYPE:
                checkVectorAccess(csr, pc);
                return vtype;
            case CSR_VLENB:
                checkVectorAccess(csr, pc);
                return VectorUnit.VLENB;

            case CSR_SSTATUS:
                return mstatus & SSTATUS_READ_MASK;
            case CSR_SIE:
                return mie & mideleg;
            case CSR_STVEC:
                return stvec;
            case CSR_SCOUNTEREN:
                return scounteren;
            case CSR_SENVCFG:
                return 0L;
            case CSR_SSCRATCH:
                return sscratch;
            case CSR_SEPC:
                return sepc;
            case CSR_SCAUSE:
                return scause;
            case CSR_STVAL:
                return stval;
            case CSR_SIP:
                return mip & mideleg;
            case CSR_SATP:
                if (priv == PRIV_S && (mstatus & MSTATUS_TVM) != 0L) {
                    throw new TrapException(
                        TrapException.CAUSE_ILLEGAL_INSN,
                        csr,
                        String.format("TVM traps SATP read in S-mode at pc=0x%016x", pc));
                }
                return satp;

            case CSR_MVENDORID:
                return 0L;
            case CSR_MARCHID:
                return 0x4F43_5256L; // "OCRV"
            case CSR_MIMPID:
                return 0x0001_0000L;
            case CSR_MHARTID:
                return hartId & 0xFFFF_FFFFL;
            case CSR_MCONFIGPTR:
                return 0L;
            case CSR_MSTATUS:
                return mstatus;
            case CSR_MISA:
                return misa;
            case CSR_MEDELEG:
                return medeleg;
            case CSR_MIDELEG:
                return mideleg;
            case CSR_MIE:
                return mie;
            case CSR_MTVEC:
                return mtvec;
            case CSR_MCOUNTEREN:
                return mcounteren;
            case CSR_MENVCFG:
            case CSR_MCOUNTINHIBIT:
                return 0L;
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
                return mcycle;
            case CSR_MINSTRET:
                return minstret;
            case CSR_CYCLE:
                checkCounterAccess(0, csr, pc, priv);
                return mcycle;
            case CSR_TIME:
                checkCounterAccess(1, csr, pc, priv);
                return timeValue;
            case CSR_INSTRET:
                checkCounterAccess(2, csr, pc, priv);
                return minstret;
            default:
                throw new TrapException(
                    TrapException.CAUSE_ILLEGAL_INSN,
                    csr,
                    String.format("Read from unsupported CSR 0x%03x at pc=0x%016x", csr, pc));
        }
    }

    public void write(int csr, long value, long pc, int priv) throws TrapException {
        checkPrivilege(csr, pc, priv);
        if (isReadOnly(csr)) {
            throw new TrapException(
                TrapException.CAUSE_ILLEGAL_INSN,
                csr,
                String.format("Write to read-only CSR 0x%03x at pc=0x%016x", csr, pc));
        }

        // WARL PMP CSRs (ignore writes cleanly)
        if ((csr >= CSR_PMPCFG0 && csr <= CSR_PMPCFG3) || (csr >= CSR_PMPADDR0 && csr <= CSR_PMPADDR15)) {
            return;
        }

        switch (csr) {
            case CSR_FFLAGS:
                checkFpAccess(csr, pc);
                setFflags((int) value);
                break;
            case CSR_FRM:
                checkFpAccess(csr, pc);
                setFrm((int) value);
                break;
            case CSR_FCSR:
                checkFpAccess(csr, pc);
                setFcsr((int) value);
                break;

            case CSR_VSTART:
                checkVectorAccess(csr, pc);
                setVstart(value);
                break;
            case CSR_VXSAT:
                checkVectorAccess(csr, pc);
                setVxsat((int) value);
                break;
            case CSR_VXRM:
                checkVectorAccess(csr, pc);
                setVxrm((int) value);
                break;
            case CSR_VCSR:
                checkVectorAccess(csr, pc);
                setVcsr((int) value);
                break;

            case CSR_SSTATUS:
                setMstatus((mstatus & ~SSTATUS_WRITE_MASK) | (value & SSTATUS_WRITE_MASK));
                break;
            case CSR_SIE:
                mie = (mie & ~mideleg) | (value & mideleg);
                break;
            case CSR_STVEC:
                stvec = value & ~2L;
                break;
            case CSR_SCOUNTEREN:
                scounteren = value & 0x7L;
                break;
            case CSR_SENVCFG:
                // WARL = 0
                break;
            case CSR_SSCRATCH:
                sscratch = value;
                break;
            case CSR_SEPC:
                sepc = value & ~1L;
                break;
            case CSR_SCAUSE:
                scause = value;
                break;
            case CSR_STVAL:
                stval = value;
                break;
            case CSR_SIP: {
                long writableMask = mideleg & MIP_SSIP;
                if (writableMask != 0L) {
                    long maskedVal = value & writableMask;
                    while (true) {
                        long cur = this.mip;
                        long next = (cur & ~writableMask) | maskedVal;
                        if (next == cur || MIP_UPDATER.compareAndSet(this, cur, next)) {
                            break;
                        }
                    }
                }
                break;
            }
            case CSR_SATP:
                if (priv == PRIV_S && (mstatus & MSTATUS_TVM) != 0L) {
                    throw new TrapException(
                        TrapException.CAUSE_ILLEGAL_INSN,
                        csr,
                        String.format("TVM traps SATP write in S-mode at pc=0x%016x", pc));
                }
                setSatp(value);
                break;

            case CSR_MSTATUS:
                setMstatus(value);
                break;
            case CSR_MISA:
                // WARL: ISA extensions are fixed.
                break;
            case CSR_MEDELEG:
                setMedeleg(value);
                break;
            case CSR_MIDELEG:
                setMideleg(value);
                break;
            case CSR_MIE:
                mie = value & MIP_ALL_MASK;
                break;
            case CSR_MTVEC:
                // Support Direct (mode 0) and Vectored (mode 1), clear bit 1.
                mtvec = value & ~2L;
                break;
            case CSR_MCOUNTEREN:
                mcounteren = value & 0x7L;
                break;
            case CSR_MENVCFG:
            case CSR_MCOUNTINHIBIT:
                // WARL = 0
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
                mip = value & MIP_ALL_MASK;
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

    private void checkPrivilege(int csr, long pc, int priv) throws TrapException {
        int requiredPriv = (csr >>> 8) & 0x3;
        if (priv < requiredPriv) {
            throw new TrapException(
                TrapException.CAUSE_ILLEGAL_INSN,
                csr,
                String.format(
                    "Insufficient privilege (%d < %d) for CSR 0x%03x at pc=0x%016x",
                    priv,
                    requiredPriv,
                    csr,
                    pc));
        }
    }

    private void checkFpAccess(int csr, long pc) throws TrapException {
        if (!isFpEnabled()) {
            throw new TrapException(
                TrapException.CAUSE_ILLEGAL_INSN,
                csr,
                String.format("FP CSR 0x%03x accessed with mstatus.FS=0 at pc=0x%016x", csr, pc));
        }
    }

    private void checkVectorAccess(int csr, long pc) throws TrapException {
        if (!isVectorEnabled()) {
            throw new TrapException(
                TrapException.CAUSE_ILLEGAL_INSN,
                csr,
                String.format("Vector CSR 0x%03x accessed with mstatus.VS=0 at pc=0x%016x", csr, pc));
        }
    }

    private void checkCounterAccess(int bit, int csr, long pc, int priv) throws TrapException {
        long mask = 1L << bit;
        if (priv == PRIV_S && (mcounteren & mask) == 0L) {
            throw new TrapException(
                TrapException.CAUSE_ILLEGAL_INSN,
                csr,
                String.format("Counter CSR 0x%03x disabled by mcounteren in S-mode at pc=0x%016x", csr, pc));
        }
        if (priv == PRIV_U && ((mcounteren & mask) == 0L || (scounteren & mask) == 0L)) {
            throw new TrapException(
                TrapException.CAUSE_ILLEGAL_INSN,
                csr,
                String.format("Counter CSR 0x%03x disabled in U-mode at pc=0x%016x", csr, pc));
        }
    }

    public void save(NBTTagCompound nbt) {
        nbt.setLong("misa", misa);
        nbt.setLong("mstatus", mstatus);
        nbt.setLong("medeleg", medeleg);
        nbt.setLong("mideleg", mideleg);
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
        nbt.setLong("stvec", stvec);
        nbt.setLong("scounteren", scounteren);
        nbt.setLong("sscratch", sscratch);
        nbt.setLong("sepc", sepc);
        nbt.setLong("scause", scause);
        nbt.setLong("stval", stval);
        nbt.setLong("satp", satp);
        nbt.setInteger("fcsr", fcsr);
        nbt.setLong("vstart", vstart);
        nbt.setInteger("vcsr", vcsr);
        nbt.setLong("vl", vl);
        nbt.setLong("vtype", vtype);
        nbt.setLong("timeValue", timeValue);
        if (hartId != 0) {
            nbt.setInteger("hartId", hartId);
        }
    }

    public void load(NBTTagCompound nbt) {
        misa = nbt.hasKey("misa") ? nbt.getLong("misa") : MISA_RV64IMAC;
        if (nbt.hasKey("mstatus")) {
            setMstatus(nbt.getLong("mstatus"));
        } else {
            mstatus = DEFAULT_MSTATUS;
        }
        medeleg = nbt.getLong("medeleg");
        mideleg = nbt.getLong("mideleg") & MIP_S_MASK;
        mie = nbt.getLong("mie") & MIP_ALL_MASK;
        mtvec = nbt.getLong("mtvec") & ~2L;
        mcounteren = nbt.getLong("mcounteren") & 0x7L;
        mscratch = nbt.getLong("mscratch");
        mepc = nbt.getLong("mepc") & ~1L;
        mcause = nbt.getLong("mcause");
        mtval = nbt.getLong("mtval");
        mip = nbt.getLong("mip") & MIP_ALL_MASK;
        mcycle = nbt.getLong("mcycle");
        minstret = nbt.getLong("minstret");
        stvec = nbt.getLong("stvec") & ~2L;
        scounteren = nbt.getLong("scounteren") & 0x7L;
        sscratch = nbt.getLong("sscratch");
        sepc = nbt.getLong("sepc") & ~1L;
        scause = nbt.getLong("scause");
        stval = nbt.getLong("stval");
        satp = 0L;
        if (nbt.hasKey("satp")) {
            setSatp(nbt.getLong("satp"));
        }
        fcsr = nbt.getInteger("fcsr") & 0xFF;
        vstart = nbt.getLong("vstart") & 0xFFFFL;
        vcsr = nbt.getInteger("vcsr") & 0x7;
        long loadedVl = nbt.getLong("vl");
        vl = (loadedVl < 0L || loadedVl > (long) VectorUnit.VLEN) ? (long) VectorUnit.VLEN : loadedVl;
        vtype = nbt.hasKey("vtype") ? nbt.getLong("vtype") : VTYPE_VILL;
        timeValue = nbt.getLong("timeValue");
        if (nbt.hasKey("hartId")) {
            hartId = Math.max(0, nbt.getInteger("hartId"));
        }
    }
}
