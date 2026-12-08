package com.ocriscv.cpu;

import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

/**
 * Pure-Java 64-bit RISC-V (RV64IMAC + Zicsr) CPU emulator.
 */
public final class RiscVCpu {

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
        WFI,
        UNHANDLED_TRAP
    }

    private final long[] regs = new long[32];
    private final CsrFile csrs = new CsrFile();
    private final RamMemory ram;

    private long pc;
    private int pendingEcallLength = 4;

    private boolean reservationValid;
    private long reservationAddr;

    private TrapException lastUnhandledTrap;

    public RiscVCpu(RamMemory ram) {
        this.ram = ram;
        this.pc = ram.getBaseAddress();
    }

    public void reset(long entryPc) {
        Arrays.fill(regs, 0L);
        csrs.reset();
        pc = entryPc;
        pendingEcallLength = 4;
        reservationValid = false;
        reservationAddr = 0L;
        lastUnhandledTrap = null;
    }

    public RamMemory getRam() {
        return ram;
    }

    public CsrFile getCsrs() {
        return csrs;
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

    /**
     * Advances PC past the ECALL instruction once the host syscall has finished.
     */
    public void advancePcAfterEcall() {
        pc += pendingEcallLength;
        csrs.incrementRetired();
    }

    /**
     * Executes a single RV64IMAC + Zicsr instruction.
     */
    public StepOutcome step() {
        lastUnhandledTrap = null;
        try {
            if ((pc & 1L) != 0L) {
                throw new TrapException(
                    TrapException.CAUSE_INSN_MISALIGNED,
                    pc,
                    String.format("Instruction address misaligned: pc=0x%016x", pc));
            }

            int low16 = ram.fetch16(pc);
            int insn;
            int insnLen;

            if ((low16 & 0x3) != 0x3) {
                insnLen = 2;
                insn = CompressedDecoder.expand(low16, pc);
            } else {
                insnLen = 4;
                int high16 = ram.fetch16(pc + 2L);
                insn = low16 | (high16 << 16);
            }

            return execute32(insn, insnLen);
        } catch (TrapException trap) {
            return handleTrap(trap);
        }
    }

    private StepOutcome handleTrap(TrapException trap) {
        reservationValid = false;
        long mtvec = csrs.getMtvec();
        if (mtvec == 0L) {
            lastUnhandledTrap = trap;
            return StepOutcome.UNHANDLED_TRAP;
        }

        csrs.setMepc(pc);
        csrs.setMcause(trap.getCauseCode());
        csrs.setMtval(trap.getTval());

        long mstatus = csrs.getMstatus();
        boolean mie = (mstatus & CsrFile.MSTATUS_MIE) != 0L;
        long nextMstatus = (mstatus & ~(CsrFile.MSTATUS_MIE | CsrFile.MSTATUS_MPIE)) | CsrFile.MSTATUS_MPP_MACHINE;
        if (mie) {
            nextMstatus |= CsrFile.MSTATUS_MPIE;
        }
        csrs.setMstatus(nextMstatus);

        // Synchronous exceptions jump to mtvec BASE (bits [63:2] << 2).
        pc = mtvec & ~3L;
        return StepOutcome.CONTINUE;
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
                        val = ram.read8(addr);
                        break; // LB
                    case 1:
                        val = ram.read16(addr);
                        break; // LH
                    case 2:
                        val = ram.read32(addr);
                        break; // LW
                    case 3:
                        val = ram.read64(addr);
                        break; // LD
                    case 4:
                        val = ram.read8(addr) & 0xFFL;
                        break; // LBU
                    case 5:
                        val = ram.read16(addr) & 0xFFFFL;
                        break; // LHU
                    case 6:
                        val = ram.read32(addr) & 0xFFFF_FFFFL;
                        break; // LWU
                    default:
                        throw illegal(insn);
                }
                setReg(rd, val);
                break;
            }
            case 0x23: { // STORE
                long addr = regs[rs1] + immS(insn);
                long val = regs[rs2];
                invalidateReservationIfOverlaps(addr);
                switch (funct3) {
                    case 0:
                        ram.write8(addr, (int) val);
                        break; // SB
                    case 1:
                        ram.write16(addr, (int) val);
                        break; // SH
                    case 2:
                        ram.write32(addr, (int) val);
                        break; // SW
                    case 3:
                        ram.write64(addr, val);
                        break; // SD
                    default:
                        throw illegal(insn);
                }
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
                    case 1: { // SLLI (6-bit shamt)
                        int top6 = insn >>> 26;
                        if (top6 != 0x00) {
                            throw illegal(insn);
                        }
                        res = a << ((insn >>> 20) & 0x3F);
                        break;
                    }
                    case 5: { // SRLI / SRAI (6-bit shamt)
                        int top6 = insn >>> 26;
                        int shamt = (insn >>> 20) & 0x3F;
                        if (top6 == 0x00) {
                            res = a >>> shamt;
                        } else if (top6 == 0x10) {
                            res = a >> shamt;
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
            case 0x1B: { // OP-IMM-32 (RV64I word ops)
                int a = (int) regs[rs1];
                int res;
                switch (funct3) {
                    case 0: // ADDIW
                        res = a + (int) immI(insn);
                        break;
                    case 1: // SLLIW
                        if (funct7 != 0x00) {
                            throw illegal(insn);
                        }
                        res = a << (rs2 & 0x1F);
                        break;
                    case 5: // SRLIW / SRAIW
                        if (funct7 == 0x00) {
                            res = a >>> (rs2 & 0x1F);
                        } else if (funct7 == 0x20) {
                            res = a >> (rs2 & 0x1F);
                        } else {
                            throw illegal(insn);
                        }
                        break;
                    default:
                        throw illegal(insn);
                }
                setReg(rd, (long) res);
                break;
            }
            case 0x33: { // OP (64-bit R-type + RV64M)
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
            case 0x3B: { // OP-32 (RV64I/M word R-type)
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
            case 0x73: { // SYSTEM (ECALL, EBREAK, MRET, WFI, Zicsr)
                if (funct3 == 0) {
                    if (insn == 0x0000_0073) { // ECALL
                        pendingEcallLength = insnLen;
                        return StepOutcome.ECALL;
                    } else if (insn == 0x0010_0073) { // EBREAK
                        throw new TrapException(
                            TrapException.CAUSE_BREAKPOINT,
                            pc,
                            String.format("EBREAK at pc=0x%016x", pc));
                    } else if (insn == 0x3020_0073) { // MRET
                        reservationValid = false;
                        long mstatus = csrs.getMstatus();
                        boolean mpie = (mstatus & CsrFile.MSTATUS_MPIE) != 0L;
                        long nextMstatus = (mstatus & ~CsrFile.MSTATUS_MIE) | CsrFile.MSTATUS_MPIE
                            | CsrFile.MSTATUS_MPP_MACHINE;
                        if (mpie) {
                            nextMstatus |= CsrFile.MSTATUS_MIE;
                        }
                        csrs.setMstatus(nextMstatus);
                        nextPc = csrs.getMepc();
                    } else if (insn == 0x1050_0073) { // WFI
                        pc = nextPc;
                        csrs.incrementRetired();
                        return StepOutcome.WFI;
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

    private long executeAlu64(int funct3, int funct7, long a, long b, int insn) throws TrapException {
        switch (funct3) {
            case 0:
                if (funct7 == 0x00) return a + b; // ADD
                if (funct7 == 0x20) return a - b; // SUB
                throw illegal(insn);
            case 1:
                if (funct7 == 0x00) return a << (b & 0x3F); // SLL
                throw illegal(insn);
            case 2:
                if (funct7 == 0x00) return (a < b) ? 1L : 0L; // SLT
                throw illegal(insn);
            case 3:
                if (funct7 == 0x00) return (Long.compareUnsigned(a, b) < 0) ? 1L : 0L; // SLTU
                throw illegal(insn);
            case 4:
                if (funct7 == 0x00) return a ^ b; // XOR
                throw illegal(insn);
            case 5:
                if (funct7 == 0x00) return a >>> (b & 0x3F); // SRL
                if (funct7 == 0x20) return a >> (b & 0x3F); // SRA
                throw illegal(insn);
            case 6:
                if (funct7 == 0x00) return a | b; // OR
                throw illegal(insn);
            case 7:
                if (funct7 == 0x00) return a & b; // AND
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
                throw illegal(insn);
            case 5:
                if (funct7 == 0x00) return a >>> (b & 0x1F); // SRLW
                if (funct7 == 0x20) return a >> (b & 0x1F); // SRAW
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
        long addr = regs[rs1];

        if (funct3 == 2) { // 32-bit .W
            if ((addr & 3L) != 0L) {
                throw new TrapException(
                    TrapException.CAUSE_STORE_MISALIGNED,
                    addr,
                    String.format("Misaligned 32-bit AMO/LR/SC at 0x%016x", addr));
            }
            if (funct5 == 0x02) { // LR.W
                if (rs2 != 0) throw illegal(insn);
                int val = ram.read32(addr);
                reservationValid = true;
                reservationAddr = addr;
                setReg(rd, (long) val);
                return;
            }
            if (funct5 == 0x03) { // SC.W
                boolean ok = reservationValid && reservationAddr == addr;
                reservationValid = false;
                if (ok) {
                    ram.write32(addr, (int) regs[rs2]);
                    setReg(rd, 0L);
                } else {
                    setReg(rd, 1L);
                }
                return;
            }
            int oldVal = ram.read32(addr);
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
            invalidateReservationIfOverlaps(addr);
            ram.write32(addr, newVal);
            setReg(rd, (long) oldVal);
        } else if (funct3 == 3) { // 64-bit .D
            if ((addr & 7L) != 0L) {
                throw new TrapException(
                    TrapException.CAUSE_STORE_MISALIGNED,
                    addr,
                    String.format("Misaligned 64-bit AMO/LR/SC at 0x%016x", addr));
            }
            if (funct5 == 0x02) { // LR.D
                if (rs2 != 0) throw illegal(insn);
                long val = ram.read64(addr);
                reservationValid = true;
                reservationAddr = addr;
                setReg(rd, val);
                return;
            }
            if (funct5 == 0x03) { // SC.D
                boolean ok = reservationValid && reservationAddr == addr;
                reservationValid = false;
                if (ok) {
                    ram.write64(addr, regs[rs2]);
                    setReg(rd, 0L);
                } else {
                    setReg(rd, 1L);
                }
                return;
            }
            long oldVal = ram.read64(addr);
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
            invalidateReservationIfOverlaps(addr);
            ram.write64(addr, newVal);
            setReg(rd, oldVal);
        } else {
            throw illegal(insn);
        }
    }

    private void executeCsr(int insn, int rd, int funct3, int rs1) throws TrapException {
        int csr = (insn >>> 20) & 0xFFF;
        switch (funct3) {
            case 1: { // CSRRW
                long src = regs[rs1];
                long oldVal = (rd != 0) ? csrs.read(csr, pc) : 0L;
                csrs.write(csr, src, pc);
                setReg(rd, oldVal);
                break;
            }
            case 2: { // CSRRS
                long src = regs[rs1];
                long oldVal = csrs.read(csr, pc);
                if (rs1 != 0) {
                    csrs.write(csr, oldVal | src, pc);
                }
                setReg(rd, oldVal);
                break;
            }
            case 3: { // CSRRC
                long src = regs[rs1];
                long oldVal = csrs.read(csr, pc);
                if (rs1 != 0) {
                    csrs.write(csr, oldVal & ~src, pc);
                }
                setReg(rd, oldVal);
                break;
            }
            case 5: { // CSRRWI
                long zimm = rs1 & 0x1FL;
                long oldVal = (rd != 0) ? csrs.read(csr, pc) : 0L;
                csrs.write(csr, zimm, pc);
                setReg(rd, oldVal);
                break;
            }
            case 6: { // CSRRSI
                long zimm = rs1 & 0x1FL;
                long oldVal = csrs.read(csr, pc);
                if (zimm != 0L) {
                    csrs.write(csr, oldVal | zimm, pc);
                }
                setReg(rd, oldVal);
                break;
            }
            case 7: { // CSRRCI
                long zimm = rs1 & 0x1FL;
                long oldVal = csrs.read(csr, pc);
                if (zimm != 0L) {
                    csrs.write(csr, oldVal & ~zimm, pc);
                }
                setReg(rd, oldVal);
                break;
            }
            default:
                throw illegal(insn);
        }
    }

    private void invalidateReservationIfOverlaps(long addr) {
        if (reservationValid && (addr & ~7L) == (reservationAddr & ~7L)) {
            reservationValid = false;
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
        for (int i = 1; i < 32; i++) {
            nbt.setLong("x" + i, regs[i]);
        }
        nbt.setLong("pc", pc);
        nbt.setInteger("pendingEcallLen", pendingEcallLength);
        nbt.setBoolean("resValid", reservationValid);
        nbt.setLong("resAddr", reservationAddr);

        NBTTagCompound csrTag = new NBTTagCompound();
        csrs.save(csrTag);
        nbt.setTag("csrs", csrTag);

        ram.save(nbt);
    }

    public void load(NBTTagCompound nbt) {
        regs[0] = 0L;
        for (int i = 1; i < 32; i++) {
            regs[i] = nbt.getLong("x" + i);
        }
        pc = nbt.getLong("pc");
        pendingEcallLength = nbt.hasKey("pendingEcallLen") ? nbt.getInteger("pendingEcallLen") : 4;
        reservationValid = nbt.getBoolean("resValid");
        reservationAddr = nbt.getLong("resAddr");

        if (nbt.hasKey("csrs")) {
            csrs.load(nbt.getCompoundTag("csrs"));
        }
        ram.load(nbt);
    }
}
