package com.ocriscv.cpu;

import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Pure-Java 64-bit RISC-V (RV64GC + Zicsr + Privileged M/S/U + Sv39 MMU) CPU emulator.
 */
public final class RiscVCpu {

    public static final int PRIV_U = CsrFile.PRIV_U;
    public static final int PRIV_S = CsrFile.PRIV_S;
    public static final int PRIV_M = CsrFile.PRIV_M;

    public static final int REG_ZERO = 0;
    public static final int REG_RA = 1;
    public static final int REG_SP = 2;
    public static final int REG_A0 = 10;
    public static final int REG_A1 = 11;
    public static final int REG_A2 = 12;
    public static final int REG_A3 = 13;
    public static final int REG_A4 = 14;
    public static final int REG_A5 = 15;
    public static final int REG_A6 = 16;
    public static final int REG_A7 = 17;

    public enum StepOutcome {
        CONTINUE,
        ECALL,
        SBI_ECALL,
        WFI,
        UNHANDLED_TRAP
    }

    private final long[] regs = new long[32];
    private final CsrFile csrs = new CsrFile();
    private final Mmu mmu = new Mmu();
    private final FpUnit fpUnit = new FpUnit();
    private final VectorUnit vectorUnit = new VectorUnit();
    private final MemoryBus bus;
    private final RamMemory ram;

    private long pc;
    private int privilege = PRIV_M;
    private boolean hostSbiEnabled;
    private int pendingEcallLength = 4;

    private boolean reservationValid;
    private long reservationAddr;

    private TrapException lastUnhandledTrap;

    public RiscVCpu(RamMemory ram) {
        this(MemoryBus.wrapRam(ram));
    }

    public RiscVCpu(MemoryBus bus) {
        this.bus = bus;
        this.ram = bus.getRam();
        this.pc = this.ram.getBaseAddress();
    }

    public void reset(long entryPc) {
        Arrays.fill(regs, 0L);
        fpUnit.reset();
        vectorUnit.reset();
        csrs.reset();
        mmu.flushTlb();
        pc = entryPc;
        privilege = PRIV_M;
        hostSbiEnabled = false;
        pendingEcallLength = 4;
        reservationValid = false;
        reservationAddr = 0L;
        lastUnhandledTrap = null;
    }

    public RamMemory getRam() {
        return ram;
    }

    public MemoryBus getBus() {
        return bus;
    }

    public CsrFile getCsrs() {
        return csrs;
    }

    public Mmu getMmu() {
        return mmu;
    }

    public FpUnit getFpUnit() {
        return fpUnit;
    }

    public VectorUnit getVectorUnit() {
        return vectorUnit;
    }

    public void flushTlb() {
        mmu.flushTlb();
    }

    public int getPrivilege() {
        return privilege;
    }

    public void setPrivilege(int privilege) {
        if (privilege != PRIV_U && privilege != PRIV_S && privilege != PRIV_M) {
            throw new IllegalArgumentException("Invalid RISC-V privilege level: " + privilege);
        }
        this.privilege = privilege;
    }

    public boolean isHostSbiEnabled() {
        return hostSbiEnabled;
    }

    public void setHostSbiEnabled(boolean hostSbiEnabled) {
        this.hostSbiEnabled = hostSbiEnabled;
        if (hostSbiEnabled) {
            csrs.configureHostSbiDelegation();
        }
    }

    public void setHostSbiEnabledRaw(boolean hostSbiEnabled) {
        this.hostSbiEnabled = hostSbiEnabled;
    }

    public boolean isReservationValid() {
        return reservationValid;
    }

    public long getReservationAddr() {
        return reservationAddr;
    }

    public void setReservation(boolean valid, long addr) {
        this.reservationValid = valid;
        this.reservationAddr = addr;
    }

    public int getPendingEcallLength() {
        return pendingEcallLength;
    }

    public void setPendingEcallLength(int length) {
        this.pendingEcallLength = (length == 2) ? 2 : 4;
    }

    public long getPc() {
        return pc;
    }

    public void setPc(long pc) {
        this.pc = pc;
    }

    public long getReg(int index) {
        return index == 0 ? 0L : regs[index & 31];
    }

    public void setReg(int index, long value) {
        int idx = index & 31;
        if (idx != 0) {
            regs[idx] = value;
        }
    }

    public TrapException getLastUnhandledTrap() {
        return lastUnhandledTrap;
    }

    public void setLastUnhandledTrap(TrapException trap) {
        this.lastUnhandledTrap = trap;
    }

    /**
     * Advances PC past the ECALL instruction once the host syscall or SBI call has finished.
     */
    public void advancePcAfterEcall() {
        pc += pendingEcallLength;
        csrs.incrementRetired();
    }

    /**
     * Executes a single RV64GC instruction (or delivers a pending enabled interrupt).
     */
    public StepOutcome step() {
        lastUnhandledTrap = null;

        StepOutcome irqOutcome = checkPendingInterrupt();
        if (irqOutcome != null) {
            return irqOutcome;
        }

        try {
            if ((pc & 1L) != 0L) {
                throw new TrapException(
                    TrapException.CAUSE_INSN_MISALIGNED,
                    pc,
                    String.format("Instruction address misaligned: pc=0x%016x", pc));
            }

            int low16;
            int insn;
            int insnLen;

            if (privilege == PRIV_M || csrs.getSatp() == 0L) {
                low16 = bus.fetch16(pc);
                if ((low16 & 0x3) != 0x3) {
                    insnLen = 2;
                    insn = CompressedDecoder.expand(low16, pc);
                } else {
                    insnLen = 4;
                    int high16 = bus.fetch16(pc + 2L);
                    insn = low16 | (high16 << 16);
                }
            } else {
                long paLow = mmu.translate(pc, Mmu.AccessType.FETCH, privilege, csrs, bus);
                low16 = bus.fetch16(paLow);
                if ((low16 & 0x3) != 0x3) {
                    insnLen = 2;
                    insn = CompressedDecoder.expand(low16, pc);
                } else {
                    insnLen = 4;
                    long paHigh = ((pc & 0xFFFL) != 0xFFEL) ? (paLow + 2L)
                        : mmu.translate(pc + 2L, Mmu.AccessType.FETCH, privilege, csrs, bus);
                    int high16 = bus.fetch16(paHigh);
                    insn = low16 | (high16 << 16);
                }
            }

            return execute32(insn, insnLen);
        } catch (TrapException trap) {
            return handleTrap(trap.getCauseCode(), trap.getTval(), trap);
        }
    }

    private StepOutcome checkPendingInterrupt() {
        long pending = csrs.getMip() & csrs.getMie();
        if (pending == 0L) {
            return null;
        }

        long mideleg = csrs.getMideleg();
        long mstatus = csrs.getMstatus();

        // Machine-mode interrupts (not delegated to S-mode)
        long mPending = pending & ~mideleg;
        boolean mEnabled = (privilege < PRIV_M) || ((mstatus & CsrFile.MSTATUS_MIE) != 0L);
        if (mEnabled && mPending != 0L) {
            long irq = selectHighestPriorityIrq(mPending);
            if (irq >= 0L) {
                return handleTrap(TrapException.INTERRUPT_BIT | irq, 0L, null);
            }
        }

        // Supervisor-mode interrupts (delegated to S-mode)
        long sPending = pending & mideleg;
        boolean sEnabled = (privilege < PRIV_S) || (privilege == PRIV_S && (mstatus & CsrFile.MSTATUS_SIE) != 0L);
        if (sEnabled && sPending != 0L) {
            long irq = selectHighestPriorityIrq(sPending);
            if (irq >= 0L) {
                return handleTrap(TrapException.INTERRUPT_BIT | irq, 0L, null);
            }
        }

        return null;
    }

    private static long selectHighestPriorityIrq(long pendingMask) {
        if ((pendingMask & CsrFile.MIP_MEIP) != 0L) return TrapException.IRQ_M_EXT;
        if ((pendingMask & CsrFile.MIP_MSIP) != 0L) return TrapException.IRQ_M_SOFT;
        if ((pendingMask & CsrFile.MIP_MTIP) != 0L) return TrapException.IRQ_M_TIMER;
        if ((pendingMask & CsrFile.MIP_SEIP) != 0L) return TrapException.IRQ_S_EXT;
        if ((pendingMask & CsrFile.MIP_SSIP) != 0L) return TrapException.IRQ_S_SOFT;
        if ((pendingMask & CsrFile.MIP_STIP) != 0L) return TrapException.IRQ_S_TIMER;
        return -1L;
    }

    private StepOutcome handleTrap(long cause, long tval, TrapException sourceTrap) {
        reservationValid = false;
        boolean isInterrupt = (cause & TrapException.INTERRUPT_BIT) != 0L;
        long causeCode = cause & ~TrapException.INTERRUPT_BIT;

        boolean delegateToS = false;
        if (privilege <= PRIV_S && causeCode < 64L) {
            long deleg = isInterrupt ? csrs.getMideleg() : csrs.getMedeleg();
            delegateToS = ((deleg >>> causeCode) & 1L) != 0L;
        }

        if (delegateToS) {
            long stvec = csrs.getStvec();
            if (stvec == 0L) {
                lastUnhandledTrap = (sourceTrap != null) ? sourceTrap
                    : new TrapException(cause, tval, TrapException.causeName(cause));
                return StepOutcome.UNHANDLED_TRAP;
            }

            csrs.setSepc(pc);
            csrs.setScause(cause);
            csrs.setStval(tval);

            long mstatus = csrs.getMstatus();
            boolean sie = (mstatus & CsrFile.MSTATUS_SIE) != 0L;
            long nextMstatus = mstatus & ~(CsrFile.MSTATUS_SIE | CsrFile.MSTATUS_SPIE | CsrFile.MSTATUS_SPP);
            if (sie) {
                nextMstatus |= CsrFile.MSTATUS_SPIE;
            }
            if (privilege == PRIV_S) {
                nextMstatus |= CsrFile.MSTATUS_SPP;
            }
            csrs.setMstatus(nextMstatus);
            privilege = PRIV_S;

            long base = stvec & ~3L;
            long mode = stvec & 3L;
            pc = (isInterrupt && mode == 1L) ? (base + (causeCode << 2)) : base;
            return StepOutcome.CONTINUE;
        }

        long mtvec = csrs.getMtvec();
        if (mtvec == 0L) {
            lastUnhandledTrap = (sourceTrap != null) ? sourceTrap
                : new TrapException(cause, tval, TrapException.causeName(cause));
            return StepOutcome.UNHANDLED_TRAP;
        }

        csrs.setMepc(pc);
        csrs.setMcause(cause);
        csrs.setMtval(tval);

        long mstatus = csrs.getMstatus();
        boolean mie = (mstatus & CsrFile.MSTATUS_MIE) != 0L;
        long nextMstatus = mstatus & ~(CsrFile.MSTATUS_MIE | CsrFile.MSTATUS_MPIE | CsrFile.MSTATUS_MPP_MASK);
        if (mie) {
            nextMstatus |= CsrFile.MSTATUS_MPIE;
        }
        nextMstatus |= ((long) privilege) << CsrFile.MSTATUS_MPP_SHIFT;
        csrs.setMstatus(nextMstatus);
        privilege = PRIV_M;

        long base = mtvec & ~3L;
        long mode = mtvec & 3L;
        pc = (isInterrupt && mode == 1L) ? (base + (causeCode << 2)) : base;
        return StepOutcome.CONTINUE;
    }

    private boolean needsDataTranslation() {
        if (csrs.getSatp() == 0L) {
            return false;
        }
        if (privilege != PRIV_M) {
            return true;
        }
        long mstatus = csrs.getMstatus();
        if ((mstatus & CsrFile.MSTATUS_MPRV) == 0L) {
            return false;
        }
        int mpp = (int) ((mstatus & CsrFile.MSTATUS_MPP_MASK) >>> CsrFile.MSTATUS_MPP_SHIFT);
        return mpp != PRIV_M;
    }

    byte memRead8(long va) throws TrapException {
        if (!needsDataTranslation()) {
            return bus.read8(va);
        }
        long pa = mmu.translate(va, Mmu.AccessType.LOAD, privilege, csrs, bus);
        return bus.read8(pa);
    }

    short memRead16(long va) throws TrapException {
        if (!needsDataTranslation()) {
            return bus.read16(va);
        }
        if ((va & 0xFFFL) <= 0xFFEL) {
            long pa = mmu.translate(va, Mmu.AccessType.LOAD, privilege, csrs, bus);
            return bus.read16(pa);
        }
        long pa0 = mmu.translate(va, Mmu.AccessType.LOAD, privilege, csrs, bus);
        long pa1 = mmu.translate(va + 1L, Mmu.AccessType.LOAD, privilege, csrs, bus);
        int lo = bus.read8(pa0) & 0xFF;
        int hi = bus.read8(pa1) & 0xFF;
        return (short) (lo | (hi << 8));
    }

    int memRead32(long va) throws TrapException {
        if (!needsDataTranslation()) {
            return bus.read32(va);
        }
        if ((va & 0xFFFL) <= 0xFFCL) {
            long pa = mmu.translate(va, Mmu.AccessType.LOAD, privilege, csrs, bus);
            return bus.read32(pa);
        }
        int res = 0;
        for (int i = 0; i < 4; i++) {
            long pa = mmu.translate(va + i, Mmu.AccessType.LOAD, privilege, csrs, bus);
            res |= (bus.read8(pa) & 0xFF) << (i * 8);
        }
        return res;
    }

    long memRead64(long va) throws TrapException {
        if (!needsDataTranslation()) {
            return bus.read64(va);
        }
        if ((va & 0xFFFL) <= 0xFF8L) {
            long pa = mmu.translate(va, Mmu.AccessType.LOAD, privilege, csrs, bus);
            return bus.read64(pa);
        }
        long res = 0L;
        for (int i = 0; i < 8; i++) {
            long pa = mmu.translate(va + i, Mmu.AccessType.LOAD, privilege, csrs, bus);
            res |= (bus.read8(pa) & 0xFFL) << (i * 8);
        }
        return res;
    }

    void memWrite8(long va, int val) throws TrapException {
        long pa = needsDataTranslation() ? mmu.translate(va, Mmu.AccessType.STORE, privilege, csrs, bus) : va;
        invalidateReservationIfOverlaps(pa, 1);
        bus.write8(pa, val);
    }

    void memWrite16(long va, int val) throws TrapException {
        if (!needsDataTranslation()) {
            invalidateReservationIfOverlaps(va, 2);
            bus.write16(va, val);
            return;
        }
        if ((va & 0xFFFL) <= 0xFFEL) {
            long pa = mmu.translate(va, Mmu.AccessType.STORE, privilege, csrs, bus);
            invalidateReservationIfOverlaps(pa, 2);
            bus.write16(pa, val);
            return;
        }
        // Translate both pages before mutating memory so a second-page fault is clean.
        long pa0 = mmu.translate(va, Mmu.AccessType.STORE, privilege, csrs, bus);
        long pa1 = mmu.translate(va + 1L, Mmu.AccessType.STORE, privilege, csrs, bus);
        invalidateReservationIfOverlaps(pa0, 1);
        invalidateReservationIfOverlaps(pa1, 1);
        bus.write8(pa0, val & 0xFF);
        bus.write8(pa1, (val >>> 8) & 0xFF);
    }

    void memWrite32(long va, int val) throws TrapException {
        if (!needsDataTranslation()) {
            invalidateReservationIfOverlaps(va, 4);
            bus.write32(va, val);
            return;
        }
        if ((va & 0xFFFL) <= 0xFFCL) {
            long pa = mmu.translate(va, Mmu.AccessType.STORE, privilege, csrs, bus);
            invalidateReservationIfOverlaps(pa, 4);
            bus.write32(pa, val);
            return;
        }
        long[] pas = new long[4];
        for (int i = 0; i < 4; i++) {
            pas[i] = mmu.translate(va + i, Mmu.AccessType.STORE, privilege, csrs, bus);
        }
        for (int i = 0; i < 4; i++) {
            invalidateReservationIfOverlaps(pas[i], 1);
            bus.write8(pas[i], (val >>> (i * 8)) & 0xFF);
        }
    }

    void memWrite64(long va, long val) throws TrapException {
        if (!needsDataTranslation()) {
            invalidateReservationIfOverlaps(va, 8);
            bus.write64(va, val);
            return;
        }
        if ((va & 0xFFFL) <= 0xFF8L) {
            long pa = mmu.translate(va, Mmu.AccessType.STORE, privilege, csrs, bus);
            invalidateReservationIfOverlaps(pa, 8);
            bus.write64(pa, val);
            return;
        }
        long[] pas = new long[8];
        for (int i = 0; i < 8; i++) {
            pas[i] = mmu.translate(va + i, Mmu.AccessType.STORE, privilege, csrs, bus);
        }
        for (int i = 0; i < 8; i++) {
            invalidateReservationIfOverlaps(pas[i], 1);
            bus.write8(pas[i], (int) ((val >>> (i * 8)) & 0xFFL));
        }
    }

    private StepOutcome execute32(int insn, int insnLen) throws TrapException {
        int opcode = insn & 0x7F;
        int rd = (insn >>> 7) & 0x1F;
        int funct3 = (insn >>> 12) & 0x7;
        int rs1 = (insn >>> 15) & 0x1F;
        int rs2 = (insn >>> 20) & 0x1F;
        int funct7 = (insn >>> 25) & 0x7F;

        long nextPc = pc + insnLen;

        switch (opcode) {
            case 0x37: { // LUI
                long imm = (long) (insn & 0xFFFF_F000);
                setReg(rd, imm);
                break;
            }
            case 0x17: { // AUIPC
                long imm = (long) (insn & 0xFFFF_F000);
                setReg(rd, pc + imm);
                break;
            }
            case 0x6F: { // JAL
                long imm = immJ(insn);
                long target = pc + imm;
                if ((target & 1L) != 0L) {
                    throw new TrapException(
                        TrapException.CAUSE_INSN_MISALIGNED,
                        target,
                        String.format("JAL target misaligned: 0x%016x", target));
                }
                setReg(rd, nextPc);
                nextPc = target;
                break;
            }
            case 0x67: { // JALR
                if (funct3 != 0) {
                    throw illegal(insn);
                }
                long target = (regs[rs1] + immI(insn)) & ~1L;
                setReg(rd, nextPc);
                nextPc = target;
                break;
            }
            case 0x63: { // BRANCH
                long a = regs[rs1];
                long b = regs[rs2];
                boolean taken;
                switch (funct3) {
                    case 0:
                        taken = (a == b);
                        break; // BEQ
                    case 1:
                        taken = (a != b);
                        break; // BNE
                    case 4:
                        taken = (a < b);
                        break; // BLT
                    case 5:
                        taken = (a >= b);
                        break; // BGE
                    case 6:
                        taken = (Long.compareUnsigned(a, b) < 0);
                        break; // BLTU
                    case 7:
                        taken = (Long.compareUnsigned(a, b) >= 0);
                        break; // BGEU
                    default:
                        throw illegal(insn);
                }
                if (taken) {
                    nextPc = pc + immB(insn);
                }
                break;
            }
            case 0x03: { // LOAD
                long addr = regs[rs1] + immI(insn);
                long val;
                switch (funct3) {
                    case 0:
                        val = memRead8(addr);
                        break; // LB
                    case 1:
                        val = memRead16(addr);
                        break; // LH
                    case 2:
                        val = memRead32(addr);
                        break; // LW
                    case 3:
                        val = memRead64(addr);
                        break; // LD
                    case 4:
                        val = memRead8(addr) & 0xFFL;
                        break; // LBU
                    case 5:
                        val = memRead16(addr) & 0xFFFFL;
                        break; // LHU
                    case 6:
                        val = memRead32(addr) & 0xFFFF_FFFFL;
                        break; // LWU
                    default:
                        throw illegal(insn);
                }
                setReg(rd, val);
                break;
            }
            case 0x07: { // LOAD-FP (FLW, FLD) + Vector Load (RVV 1.0)
                if (funct3 == 2 || funct3 == 3) {
                    fpUnit.requireFpEnabled(csrs, insn, pc);
                    long addr = regs[rs1] + immI(insn);
                    if (funct3 == 2) { // FLW
                        int bits = memRead32(addr);
                        fpUnit.setRawReg(rd, FpUnit.boxFloatBits(bits));
                        csrs.markFpDirty();
                    } else { // FLD
                        long bits = memRead64(addr);
                        fpUnit.setRawReg(rd, bits);
                        csrs.markFpDirty();
                    }
                } else {
                    vectorUnit.executeVectorLoad(insn, this, csrs, pc);
                }
                break;
            }
            case 0x23: { // STORE
                long addr = regs[rs1] + immS(insn);
                long val = regs[rs2];
                switch (funct3) {
                    case 0:
                        memWrite8(addr, (int) val);
                        break; // SB
                    case 1:
                        memWrite16(addr, (int) val);
                        break; // SH
                    case 2:
                        memWrite32(addr, (int) val);
                        break; // SW
                    case 3:
                        memWrite64(addr, val);
                        break; // SD
                    default:
                        throw illegal(insn);
                }
                break;
            }
            case 0x27: { // STORE-FP (FSW, FSD) + Vector Store (RVV 1.0)
                if (funct3 == 2 || funct3 == 3) {
                    fpUnit.requireFpEnabled(csrs, insn, pc);
                    long addr = regs[rs1] + immS(insn);
                    if (funct3 == 2) { // FSW
                        memWrite32(addr, (int) fpUnit.getRawReg(rs2));
                    } else { // FSD
                        memWrite64(addr, fpUnit.getRawReg(rs2));
                    }
                } else {
                    vectorUnit.executeVectorStore(insn, this, csrs, pc);
                }
                break;
            }
            case 0x43: // FMADD
            case 0x47: // FMSUB
            case 0x4B: // FNMSUB
            case 0x4F: { // FNMADD
                fpUnit.executeFma(opcode, insn, csrs, pc);
                break;
            }
            case 0x53: { // OP-FP
                fpUnit.executeOpFp(insn, this, csrs, pc);
                break;
            }
            case 0x57: { // OP-V (RVV 1.0)
                vectorUnit.executeOpV(insn, this, csrs, pc);
                break;
            }
            case 0x13: { // OP-IMM (64-bit)
                long a = regs[rs1];
                long imm = immI(insn);
                long res;
                switch (funct3) {
                    case 0:
                        res = a + imm;
                        break; // ADDI
                    case 2:
                        res = (a < imm) ? 1L : 0L;
                        break; // SLTI
                    case 3:
                        res = (Long.compareUnsigned(a, imm) < 0) ? 1L : 0L;
                        break; // SLTIU
                    case 4:
                        res = a ^ imm;
                        break; // XORI
                    case 6:
                        res = a | imm;
                        break; // ORI
                    case 7:
                        res = a & imm;
                        break; // ANDI
                    case 1: { // SLLI + Zbb unary (CLZ/CTZ/CPOP/SEXT.B/SEXT.H) + Zbs (BSETI/BCLRI/BINVI)
                        int top6 = insn >>> 26;
                        int imm12 = (insn >>> 20) & 0xFFF;
                        int shamt = imm12 & 0x3F;
                        if (top6 == 0x00) {
                            res = a << shamt;
                        } else if (top6 == 0x0A) { // BSETI
                            res = a | (1L << shamt);
                        } else if (top6 == 0x12) { // BCLRI
                            res = a & ~(1L << shamt);
                        } else if (top6 == 0x1A) { // BINVI
                            res = a ^ (1L << shamt);
                        } else if (imm12 == 0x600) { // CLZ
                            res = Long.numberOfLeadingZeros(a);
                        } else if (imm12 == 0x601) { // CTZ
                            res = Long.numberOfTrailingZeros(a);
                        } else if (imm12 == 0x602) { // CPOP
                            res = Long.bitCount(a);
                        } else if (imm12 == 0x604) { // SEXT.B
                            res = (long) (byte) a;
                        } else if (imm12 == 0x605) { // SEXT.H
                            res = (long) (short) a;
                        } else {
                            throw illegal(insn);
                        }
                        break;
                    }
                    case 5: { // SRLI / SRAI + Zbb (RORI/ORC.B/REV8) + Zbs (BEXTI)
                        int top6 = insn >>> 26;
                        int imm12 = (insn >>> 20) & 0xFFF;
                        int shamt = imm12 & 0x3F;
                        if (top6 == 0x00) {
                            res = a >>> shamt;
                        } else if (top6 == 0x10) {
                            res = a >> shamt;
                        } else if (top6 == 0x18) { // RORI
                            res = Long.rotateRight(a, shamt);
                        } else if (top6 == 0x12) { // BEXTI
                            res = (a >>> shamt) & 1L;
                        } else if (imm12 == 0x287) { // ORC.B
                            res = orcB(a);
                        } else if (imm12 == 0x6B8) { // REV8 (RV64)
                            res = Long.reverseBytes(a);
                        } else {
                            throw illegal(insn);
                        }
                        break;
                    }
                    default:
                        throw illegal(insn);
                }
                setReg(rd, res);
                break;
            }
            case 0x1B: { // OP-IMM-32 (RV64I word ops + Zba SLLI.UW + Zbb CLZW/CTZW/CPOPW/RORIW)
                int a = (int) regs[rs1];
                switch (funct3) {
                    case 0: // ADDIW
                        setReg(rd, (long) (a + (int) immI(insn)));
                        break;
                    case 1: {
                        int top6 = insn >>> 26;
                        int imm12 = (insn >>> 20) & 0xFFF;
                        if (funct7 == 0x00) { // SLLIW
                            setReg(rd, (long) (a << (rs2 & 0x1F)));
                        } else if (top6 == 0x02) { // SLLI.UW (Zba: full 64-bit result, 6-bit shamt)
                            setReg(rd, (regs[rs1] & 0xFFFF_FFFFL) << (imm12 & 0x3F));
                        } else if (imm12 == 0x600) { // CLZW
                            setReg(rd, (long) Integer.numberOfLeadingZeros(a));
                        } else if (imm12 == 0x601) { // CTZW
                            setReg(rd, (long) Integer.numberOfTrailingZeros(a));
                        } else if (imm12 == 0x602) { // CPOPW
                            setReg(rd, (long) Integer.bitCount(a));
                        } else {
                            throw illegal(insn);
                        }
                        break;
                    }
                    case 5: // SRLIW / SRAIW / RORIW
                        if (funct7 == 0x00) {
                            setReg(rd, (long) (a >>> (rs2 & 0x1F)));
                        } else if (funct7 == 0x20) {
                            setReg(rd, (long) (a >> (rs2 & 0x1F)));
                        } else if (funct7 == 0x30) { // RORIW
                            setReg(rd, (long) Integer.rotateRight(a, rs2 & 0x1F));
                        } else {
                            throw illegal(insn);
                        }
                        break;
                    default:
                        throw illegal(insn);
                }
                break;
            }
            case 0x33: { // OP (64-bit R-type + RV64M + Zba/Zbb/Zbs)
                long a = regs[rs1];
                long b = regs[rs2];
                long res;
                if (funct7 == 0x01) {
                    res = executeMulDiv64(funct3, a, b, insn);
                } else {
                    res = executeAlu64(funct3, funct7, a, b, insn);
                }
                setReg(rd, res);
                break;
            }
            case 0x3B: { // OP-32 (RV64I/M word R-type + Zba *.UW + Zbb ZEXT.H/ROLW/RORW)
                if (funct7 == 0x04 && funct3 == 0) { // ADD.UW (Zba: full 64-bit)
                    setReg(rd, (regs[rs1] & 0xFFFF_FFFFL) + regs[rs2]);
                    break;
                }
                if (funct7 == 0x10 && (funct3 == 2 || funct3 == 4 || funct3 == 6)) { // SH{1,2,3}ADD.UW (Zba)
                    int sh = funct3 >>> 1;
                    setReg(rd, ((regs[rs1] & 0xFFFF_FFFFL) << sh) + regs[rs2]);
                    break;
                }
                if (funct7 == 0x04 && funct3 == 4 && rs2 == 0) { // ZEXT.H (Zbb on RV64)
                    setReg(rd, regs[rs1] & 0xFFFFL);
                    break;
                }
                int a = (int) regs[rs1];
                int b = (int) regs[rs2];
                int res;
                if (funct7 == 0x01) {
                    res = executeMulDiv32(funct3, a, b, insn);
                } else {
                    res = executeAlu32(funct3, funct7, a, b, insn);
                }
                setReg(rd, (long) res);
                break;
            }
            case 0x0F: { // MISC-MEM (FENCE, FENCE.I)
                if (funct3 == 0 || funct3 == 1) {
                    // Single-hart interpreter: memory and instruction streams are already coherent.
                } else {
                    throw illegal(insn);
                }
                break;
            }
            case 0x2F: { // AMO (RV64A)
                executeAtomic(insn, rd, funct3, rs1, rs2);
                break;
            }
            case 0x73: { // SYSTEM (ECALL, EBREAK, SRET, MRET, WFI, SFENCE.VMA, Zicsr)
                if (funct3 == 0) {
                    if (insn == 0x0000_0073) { // ECALL
                        if (privilege == PRIV_U) {
                            throw new TrapException(
                                TrapException.CAUSE_ECALL_U,
                                0L,
                                String.format("ECALL from U-mode at pc=0x%016x", pc));
                        } else if (privilege == PRIV_S) {
                            if (hostSbiEnabled) {
                                pendingEcallLength = insnLen;
                                return StepOutcome.SBI_ECALL;
                            }
                            throw new TrapException(
                                TrapException.CAUSE_ECALL_S,
                                0L,
                                String.format("ECALL from S-mode at pc=0x%016x", pc));
                        } else {
                            pendingEcallLength = insnLen;
                            return StepOutcome.ECALL;
                        }
                    } else if (insn == 0x0010_0073) { // EBREAK
                        throw new TrapException(
                            TrapException.CAUSE_BREAKPOINT,
                            pc,
                            String.format("EBREAK at pc=0x%016x", pc));
                    } else if (insn == 0x1020_0073) { // SRET
                        if (privilege < PRIV_S) {
                            throw illegal(insn);
                        }
                        long mstatus = csrs.getMstatus();
                        if (privilege == PRIV_S && (mstatus & CsrFile.MSTATUS_TSR) != 0L) {
                            throw illegal(insn);
                        }
                        reservationValid = false;
                        int spp = ((mstatus & CsrFile.MSTATUS_SPP) != 0L) ? PRIV_S : PRIV_U;
                        boolean spie = (mstatus & CsrFile.MSTATUS_SPIE) != 0L;
                        long nextMstatus = (mstatus
                            & ~(CsrFile.MSTATUS_SIE | CsrFile.MSTATUS_SPP | CsrFile.MSTATUS_MPRV))
                            | CsrFile.MSTATUS_SPIE;
                        if (spie) {
                            nextMstatus |= CsrFile.MSTATUS_SIE;
                        }
                        csrs.setMstatus(nextMstatus);
                        privilege = spp;
                        nextPc = csrs.getSepc();
                    } else if (insn == 0x3020_0073) { // MRET
                        if (privilege != PRIV_M) {
                            throw illegal(insn);
                        }
                        reservationValid = false;
                        long mstatus = csrs.getMstatus();
                        int mpp = (int) ((mstatus & CsrFile.MSTATUS_MPP_MASK) >>> CsrFile.MSTATUS_MPP_SHIFT);
                        boolean mpie = (mstatus & CsrFile.MSTATUS_MPIE) != 0L;
                        long nextMstatus = (mstatus & ~(CsrFile.MSTATUS_MIE | CsrFile.MSTATUS_MPP_MASK))
                            | CsrFile.MSTATUS_MPIE;
                        if (mpie) {
                            nextMstatus |= CsrFile.MSTATUS_MIE;
                        }
                        if (mpp != PRIV_M) {
                            nextMstatus &= ~CsrFile.MSTATUS_MPRV;
                        }
                        csrs.setMstatus(nextMstatus);
                        privilege = mpp;
                        nextPc = csrs.getMepc();
                    } else if (insn == 0x1050_0073) { // WFI
                        if (privilege == PRIV_U
                            || (privilege == PRIV_S && (csrs.getMstatus() & CsrFile.MSTATUS_TW) != 0L)) {
                            throw illegal(insn);
                        }
                        pc = nextPc;
                        csrs.incrementRetired();
                        if ((csrs.getMip() & csrs.getMie()) != 0L) {
                            return StepOutcome.CONTINUE;
                        }
                        return StepOutcome.WFI;
                    } else if (funct7 == 0x09 && rd == 0) { // SFENCE.VMA
                        if (privilege < PRIV_S) {
                            throw illegal(insn);
                        }
                        if (privilege == PRIV_S && (csrs.getMstatus() & CsrFile.MSTATUS_TVM) != 0L) {
                            throw illegal(insn);
                        }
                        mmu.flushTlb();
                    } else {
                        throw illegal(insn);
                    }
                } else {
                    executeCsr(insn, rd, funct3, rs1);
                }
                break;
            }
            default:
                throw illegal(insn);
        }

        pc = nextPc;
        csrs.incrementRetired();
        return StepOutcome.CONTINUE;
    }

    private static long orcB(long a) {
        long lo = (a & 0x7F7F_7F7F_7F7F_7F7FL) + 0x7F7F_7F7F_7F7F_7F7FL;
        long msb = (lo | a) & 0x8080_8080_8080_8080L;
        return (msb - (msb >>> 7)) | msb;
    }

    private long executeAlu64(int funct3, int funct7, long a, long b, int insn) throws TrapException {
        switch (funct3) {
            case 0:
                if (funct7 == 0x00) return a + b; // ADD
                if (funct7 == 0x20) return a - b; // SUB
                throw illegal(insn);
            case 1:
                if (funct7 == 0x00) return a << (b & 0x3F); // SLL
                if (funct7 == 0x14) return a | (1L << (b & 0x3F)); // BSET (Zbs)
                if (funct7 == 0x24) return a & ~(1L << (b & 0x3F)); // BCLR (Zbs)
                if (funct7 == 0x30) return Long.rotateLeft(a, (int) (b & 0x3F)); // ROL (Zbb)
                if (funct7 == 0x34) return a ^ (1L << (b & 0x3F)); // BINV (Zbs)
                throw illegal(insn);
            case 2:
                if (funct7 == 0x00) return (a < b) ? 1L : 0L; // SLT
                if (funct7 == 0x10) return (a << 1) + b; // SH1ADD (Zba)
                throw illegal(insn);
            case 3:
                if (funct7 == 0x00) return (Long.compareUnsigned(a, b) < 0) ? 1L : 0L; // SLTU
                throw illegal(insn);
            case 4:
                if (funct7 == 0x00) return a ^ b; // XOR
                if (funct7 == 0x05) return (a < b) ? a : b; // MIN (Zbb)
                if (funct7 == 0x10) return (a << 2) + b; // SH2ADD (Zba)
                if (funct7 == 0x20) return ~(a ^ b); // XNOR (Zbb)
                throw illegal(insn);
            case 5:
                if (funct7 == 0x00) return a >>> (b & 0x3F); // SRL
                if (funct7 == 0x05) return (Long.compareUnsigned(a, b) < 0) ? a : b; // MINU (Zbb)
                if (funct7 == 0x20) return a >> (b & 0x3F); // SRA
                if (funct7 == 0x24) return (a >>> (b & 0x3F)) & 1L; // BEXT (Zbs)
                if (funct7 == 0x30) return Long.rotateRight(a, (int) (b & 0x3F)); // ROR (Zbb)
                throw illegal(insn);
            case 6:
                if (funct7 == 0x00) return a | b; // OR
                if (funct7 == 0x05) return (a > b) ? a : b; // MAX (Zbb)
                if (funct7 == 0x10) return (a << 3) + b; // SH3ADD (Zba)
                if (funct7 == 0x20) return a | ~b; // ORN (Zbb)
                throw illegal(insn);
            case 7:
                if (funct7 == 0x00) return a & b; // AND
                if (funct7 == 0x05) return (Long.compareUnsigned(a, b) > 0) ? a : b; // MAXU (Zbb)
                if (funct7 == 0x20) return a & ~b; // ANDN (Zbb)
                throw illegal(insn);
            default:
                throw illegal(insn);
        }
    }

    private int executeAlu32(int funct3, int funct7, int a, int b, int insn) throws TrapException {
        switch (funct3) {
            case 0:
                if (funct7 == 0x00) return a + b; // ADDW
                if (funct7 == 0x20) return a - b; // SUBW
                throw illegal(insn);
            case 1:
                if (funct7 == 0x00) return a << (b & 0x1F); // SLLW
                if (funct7 == 0x30) return Integer.rotateLeft(a, b & 0x1F); // ROLW (Zbb)
                throw illegal(insn);
            case 5:
                if (funct7 == 0x00) return a >>> (b & 0x1F); // SRLW
                if (funct7 == 0x20) return a >> (b & 0x1F); // SRAW
                if (funct7 == 0x30) return Integer.rotateRight(a, b & 0x1F); // RORW (Zbb)
                throw illegal(insn);
            default:
                throw illegal(insn);
        }
    }

    private long executeMulDiv64(int funct3, long a, long b, int insn) throws TrapException {
        switch (funct3) {
            case 0: // MUL
                return a * b;
            case 1: // MULH (signed x signed upper 64)
                return mulHighSigned(a, b);
            case 2: // MULHSU (signed x unsigned upper 64)
                return mulHighSignedUnsigned(a, b);
            case 3: // MULHU (unsigned x unsigned upper 64)
                return mulHighUnsigned(a, b);
            case 4: // DIV
                if (b == 0L) return -1L;
                if (a == Long.MIN_VALUE && b == -1L) return Long.MIN_VALUE;
                return a / b;
            case 5: // DIVU
                if (b == 0L) return -1L;
                return Long.divideUnsigned(a, b);
            case 6: // REM
                if (b == 0L) return a;
                if (a == Long.MIN_VALUE && b == -1L) return 0L;
                return a % b;
            case 7: // REMU
                if (b == 0L) return a;
                return Long.remainderUnsigned(a, b);
            default:
                throw illegal(insn);
        }
    }

    private int executeMulDiv32(int funct3, int a, int b, int insn) throws TrapException {
        switch (funct3) {
            case 0: // MULW
                return a * b;
            case 4: // DIVW
                if (b == 0) return -1;
                if (a == Integer.MIN_VALUE && b == -1) return Integer.MIN_VALUE;
                return a / b;
            case 5: // DIVUW
                if (b == 0) return -1;
                return Integer.divideUnsigned(a, b);
            case 6: // REMW
                if (b == 0) return a;
                if (a == Integer.MIN_VALUE && b == -1) return 0;
                return a % b;
            case 7: // REMUW
                if (b == 0) return a;
                return Integer.remainderUnsigned(a, b);
            default:
                throw illegal(insn);
        }
    }

    /** Exact unsigned 64x64 -> upper 64 bits (Java 8 compatible). */
    public static long mulHighUnsigned(long a, long b) {
        long aLo = a & 0xFFFF_FFFFL;
        long aHi = a >>> 32;
        long bLo = b & 0xFFFF_FFFFL;
        long bHi = b >>> 32;

        long p00 = aLo * bLo;
        long p01 = aLo * bHi;
        long p10 = aHi * bLo;
        long p11 = aHi * bHi;

        long mid = (p00 >>> 32) + (p01 & 0xFFFF_FFFFL) + (p10 & 0xFFFF_FFFFL);
        return p11 + (p01 >>> 32) + (p10 >>> 32) + (mid >>> 32);
    }

    /** Exact signed 64x64 -> upper 64 bits (Java 8 compatible). */
    public static long mulHighSigned(long a, long b) {
        long hi = mulHighUnsigned(a, b);
        if (a < 0L) hi -= b;
        if (b < 0L) hi -= a;
        return hi;
    }

    /** Exact signed x unsigned 64x64 -> upper 64 bits (Java 8 compatible). */
    public static long mulHighSignedUnsigned(long a, long b) {
        long hi = mulHighUnsigned(a, b);
        if (a < 0L) hi -= b;
        return hi;
    }

    private void executeAtomic(int insn, int rd, int funct3, int rs1, int rs2) throws TrapException {
        int funct5 = (insn >>> 27) & 0x1F;

        // Validate RV64A encoding before alignment/translation (RISC-V Priv Spec trap priority).
        if (funct3 != 2 && funct3 != 3) {
            throw illegal(insn);
        }
        boolean isLr = (funct5 == 0x02);
        boolean isSc = (funct5 == 0x03);
        if (isLr) {
            if (rs2 != 0) {
                throw illegal(insn);
            }
        } else if (!isSc && funct5 != 0x01
            && funct5 != 0x00
            && funct5 != 0x04
            && funct5 != 0x0C
            && funct5 != 0x08
            && funct5 != 0x10
            && funct5 != 0x14
            && funct5 != 0x18
            && funct5 != 0x1C) {
                throw illegal(insn);
            }

        long addr = regs[rs1];
        boolean translate = needsDataTranslation();

        if (funct3 == 2) { // 32-bit .W
            if ((addr & 3L) != 0L) {
                throw new TrapException(
                    isLr ? TrapException.CAUSE_LOAD_MISALIGNED : TrapException.CAUSE_STORE_MISALIGNED,
                    addr,
                    String.format("Misaligned 32-bit AMO/LR/SC at 0x%016x", addr));
            }
            if (isLr) { // LR.W
                long pa = translate ? mmu.translate(addr, Mmu.AccessType.LOAD, privilege, csrs, bus) : addr;
                int val = bus.read32(pa);
                reservationValid = true;
                reservationAddr = pa;
                setReg(rd, (long) val);
                return;
            }
            if (isSc) { // SC.W
                long pa = translate ? mmu.translate(addr, Mmu.AccessType.STORE, privilege, csrs, bus) : addr;
                boolean ok = reservationValid && reservationAddr == pa;
                reservationValid = false;
                if (ok) {
                    bus.write32(pa, (int) regs[rs2]);
                    setReg(rd, 0L);
                } else {
                    setReg(rd, 1L);
                }
                return;
            }
            long pa = translate ? mmu.translate(addr, Mmu.AccessType.STORE, privilege, csrs, bus) : addr;
            int oldVal;
            try {
                oldVal = bus.read32(pa);
            } catch (TrapException e) {
                if (e.getCauseCode() == TrapException.CAUSE_LOAD_ACCESS_FAULT) {
                    throw new TrapException(TrapException.CAUSE_STORE_ACCESS_FAULT, e.getTval(), e.getMessage());
                }
                throw e;
            }
            int src = (int) regs[rs2];
            int newVal;
            switch (funct5) {
                case 0x01:
                    newVal = src;
                    break; // AMOSWAP.W
                case 0x00:
                    newVal = oldVal + src;
                    break; // AMOADD.W
                case 0x04:
                    newVal = oldVal ^ src;
                    break; // AMOXOR.W
                case 0x0C:
                    newVal = oldVal & src;
                    break; // AMOAND.W
                case 0x08:
                    newVal = oldVal | src;
                    break; // AMOOR.W
                case 0x10:
                    newVal = Math.min(oldVal, src);
                    break; // AMOMIN.W
                case 0x14:
                    newVal = Math.max(oldVal, src);
                    break; // AMOMAX.W
                case 0x18:
                    newVal = (Integer.compareUnsigned(oldVal, src) < 0) ? oldVal : src;
                    break; // AMOMINU.W
                case 0x1C:
                    newVal = (Integer.compareUnsigned(oldVal, src) > 0) ? oldVal : src;
                    break; // AMOMAXU.W
                default:
                    throw illegal(insn);
            }
            invalidateReservationIfOverlaps(pa, 4);
            bus.write32(pa, newVal);
            setReg(rd, (long) oldVal);
        } else { // 64-bit .D
            if ((addr & 7L) != 0L) {
                throw new TrapException(
                    isLr ? TrapException.CAUSE_LOAD_MISALIGNED : TrapException.CAUSE_STORE_MISALIGNED,
                    addr,
                    String.format("Misaligned 64-bit AMO/LR/SC at 0x%016x", addr));
            }
            if (isLr) { // LR.D
                long pa = translate ? mmu.translate(addr, Mmu.AccessType.LOAD, privilege, csrs, bus) : addr;
                long val = bus.read64(pa);
                reservationValid = true;
                reservationAddr = pa;
                setReg(rd, val);
                return;
            }
            if (isSc) { // SC.D
                long pa = translate ? mmu.translate(addr, Mmu.AccessType.STORE, privilege, csrs, bus) : addr;
                boolean ok = reservationValid && reservationAddr == pa;
                reservationValid = false;
                if (ok) {
                    bus.write64(pa, regs[rs2]);
                    setReg(rd, 0L);
                } else {
                    setReg(rd, 1L);
                }
                return;
            }
            long pa = translate ? mmu.translate(addr, Mmu.AccessType.STORE, privilege, csrs, bus) : addr;
            long oldVal;
            try {
                oldVal = bus.read64(pa);
            } catch (TrapException e) {
                if (e.getCauseCode() == TrapException.CAUSE_LOAD_ACCESS_FAULT) {
                    throw new TrapException(TrapException.CAUSE_STORE_ACCESS_FAULT, e.getTval(), e.getMessage());
                }
                throw e;
            }
            long src = regs[rs2];
            long newVal;
            switch (funct5) {
                case 0x01:
                    newVal = src;
                    break; // AMOSWAP.D
                case 0x00:
                    newVal = oldVal + src;
                    break; // AMOADD.D
                case 0x04:
                    newVal = oldVal ^ src;
                    break; // AMOXOR.D
                case 0x0C:
                    newVal = oldVal & src;
                    break; // AMOAND.D
                case 0x08:
                    newVal = oldVal | src;
                    break; // AMOOR.D
                case 0x10:
                    newVal = Math.min(oldVal, src);
                    break; // AMOMIN.D
                case 0x14:
                    newVal = Math.max(oldVal, src);
                    break; // AMOMAX.D
                case 0x18:
                    newVal = (Long.compareUnsigned(oldVal, src) < 0) ? oldVal : src;
                    break; // AMOMINU.D
                case 0x1C:
                    newVal = (Long.compareUnsigned(oldVal, src) > 0) ? oldVal : src;
                    break; // AMOMAXU.D
                default:
                    throw illegal(insn);
            }
            invalidateReservationIfOverlaps(pa, 8);
            bus.write64(pa, newVal);
            setReg(rd, oldVal);
        }
    }

    private void executeCsr(int insn, int rd, int funct3, int rs1) throws TrapException {
        int csr = (insn >>> 20) & 0xFFF;
        boolean wrote = false;
        try {
            switch (funct3) {
                case 1: { // CSRRW
                    long src = regs[rs1];
                    long oldVal = (rd != 0) ? csrs.read(csr, pc, privilege) : 0L;
                    csrs.write(csr, src, pc, privilege);
                    wrote = true;
                    setReg(rd, oldVal);
                    break;
                }
                case 2: { // CSRRS
                    long src = regs[rs1];
                    long oldVal = csrs.read(csr, pc, privilege);
                    if (rs1 != 0) {
                        csrs.write(csr, oldVal | src, pc, privilege);
                        wrote = true;
                    }
                    setReg(rd, oldVal);
                    break;
                }
                case 3: { // CSRRC
                    long src = regs[rs1];
                    long oldVal = csrs.read(csr, pc, privilege);
                    if (rs1 != 0) {
                        csrs.write(csr, oldVal & ~src, pc, privilege);
                        wrote = true;
                    }
                    setReg(rd, oldVal);
                    break;
                }
                case 5: { // CSRRWI
                    long zimm = rs1 & 0x1FL;
                    long oldVal = (rd != 0) ? csrs.read(csr, pc, privilege) : 0L;
                    csrs.write(csr, zimm, pc, privilege);
                    wrote = true;
                    setReg(rd, oldVal);
                    break;
                }
                case 6: { // CSRRSI
                    long zimm = rs1 & 0x1FL;
                    long oldVal = csrs.read(csr, pc, privilege);
                    if (zimm != 0L) {
                        csrs.write(csr, oldVal | zimm, pc, privilege);
                        wrote = true;
                    }
                    setReg(rd, oldVal);
                    break;
                }
                case 7: { // CSRRCI
                    long zimm = rs1 & 0x1FL;
                    long oldVal = csrs.read(csr, pc, privilege);
                    if (zimm != 0L) {
                        csrs.write(csr, oldVal & ~zimm, pc, privilege);
                        wrote = true;
                    }
                    setReg(rd, oldVal);
                    break;
                }
                default:
                    throw illegal(insn);
            }
        } catch (TrapException e) {
            // Privileged spec §3.1.16 / §4.1.9: mtval/stval holds the faulting instruction encoding
            // (required by Linux riscv_v_first_use_handler() on lazy VS=Off CSR accesses such as vlenb).
            if (e.getCauseCode() == TrapException.CAUSE_ILLEGAL_INSN) {
                throw new TrapException(TrapException.CAUSE_ILLEGAL_INSN, insn & 0xFFFF_FFFFL, e.getMessage());
            }
            throw e;
        }
        if (wrote && csr == CsrFile.CSR_SATP) {
            mmu.flushTlb();
        }
    }

    private void invalidateReservationIfOverlaps(long physAddr, int width) {
        if (reservationValid && width > 0) {
            long resGranule = reservationAddr & ~7L;
            long firstGranule = physAddr & ~7L;
            long lastGranule = (physAddr + (long) width - 1L) & ~7L;
            if (resGranule == firstGranule || resGranule == lastGranule) {
                reservationValid = false;
            }
        }
    }

    private static long immI(int insn) {
        return (long) (insn >> 20);
    }

    private static long immS(int insn) {
        int raw = ((insn >>> 7) & 0x1F) | ((insn >> 20) & ~0x1F);
        return (long) raw;
    }

    private static long immB(int insn) {
        int raw = (((insn >>> 31) & 1) << 12) | (((insn >>> 7) & 1) << 11)
            | (((insn >>> 25) & 0x3F) << 5)
            | (((insn >>> 8) & 0xF) << 1);
        return (long) ((raw << 19) >> 19);
    }

    private static long immJ(int insn) {
        int raw = (((insn >>> 31) & 1) << 20) | (((insn >>> 12) & 0xFF) << 12)
            | (((insn >>> 20) & 1) << 11)
            | (((insn >>> 21) & 0x3FF) << 1);
        return (long) ((raw << 11) >> 11);
    }

    private TrapException illegal(int insn) {
        return new TrapException(
            TrapException.CAUSE_ILLEGAL_INSN,
            insn & 0xFFFF_FFFFL,
            String.format("Illegal instruction 0x%08x at pc=0x%016x", insn, pc));
    }

    public void save(NBTTagCompound nbt) {
        saveStateWithoutRam(nbt);
        ram.save(nbt);
    }

    /**
     * Saves all architectural CPU state (GPRs, FPRs, CSRs, PC, privilege level, reservation, and
     * SBI flags) without serializing guest RAM inline. Used by external streaming VM snapshots.
     */
    public void saveStateWithoutRam(NBTTagCompound nbt) {
        for (int i = 1; i < 32; i++) {
            nbt.setLong("x" + i, regs[i]);
        }
        nbt.setLong("pc", pc);
        nbt.setInteger("priv", privilege);
        nbt.setBoolean("hostSbi", hostSbiEnabled);
        nbt.setInteger("pendingEcallLen", pendingEcallLength);
        nbt.setBoolean("resValid", reservationValid);
        nbt.setLong("resAddr", reservationAddr);

        NBTTagCompound fpTag = new NBTTagCompound();
        fpUnit.save(fpTag);
        nbt.setTag("fp", fpTag);

        NBTTagCompound vecTag = new NBTTagCompound();
        vectorUnit.save(vecTag);
        nbt.setTag("vec", vecTag);

        NBTTagCompound csrTag = new NBTTagCompound();
        csrs.save(csrTag);
        nbt.setTag("csrs", csrTag);
    }

    public void load(NBTTagCompound nbt) {
        loadStateWithoutRam(nbt);
        ram.load(nbt);
    }

    /**
     * Restores all architectural CPU state without reading inline RAM from {@code nbt}.
     */
    public void loadStateWithoutRam(NBTTagCompound nbt) {
        regs[0] = 0L;
        for (int i = 1; i < 32; i++) {
            regs[i] = nbt.getLong("x" + i);
        }
        pc = nbt.getLong("pc");
        int loadedPriv = nbt.hasKey("priv") ? nbt.getInteger("priv") : PRIV_M;
        privilege = (loadedPriv == PRIV_U || loadedPriv == PRIV_S || loadedPriv == PRIV_M) ? loadedPriv : PRIV_M;
        hostSbiEnabled = nbt.getBoolean("hostSbi");
        pendingEcallLength = nbt.hasKey("pendingEcallLen") ? nbt.getInteger("pendingEcallLen") : 4;
        reservationValid = nbt.getBoolean("resValid");
        reservationAddr = nbt.getLong("resAddr");

        fpUnit.reset();
        if (nbt.hasKey("fp")) {
            fpUnit.load(nbt.getCompoundTag("fp"));
        }
        vectorUnit.reset();
        if (nbt.hasKey("vec")) {
            vectorUnit.load(nbt.getCompoundTag("vec"));
        }
        if (nbt.hasKey("csrs")) {
            csrs.load(nbt.getCompoundTag("csrs"));
        }
        mmu.flushTlb();
    }
}
