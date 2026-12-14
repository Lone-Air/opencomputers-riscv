package com.ocriscv.cpu;

import java.math.BigDecimal;
import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

/**
 * RV64F (single-precision) and RV64D (double-precision) floating-point execution unit with IEEE 754-2008
 * semantics and RISC-V NaN-boxing.
 */
public final class FpUnit {

    public static final int FLAG_NX = 1 << 0;
    public static final int FLAG_UF = 1 << 1;
    public static final int FLAG_OF = 1 << 2;
    public static final int FLAG_DZ = 1 << 3;
    public static final int FLAG_NV = 1 << 4;

    public static final int CANONICAL_NAN_F = 0x7FC0_0000;
    public static final long CANONICAL_NAN_D = 0x7FF8_0000_0000_0000L;
    public static final long NAN_BOX_MASK = 0xFFFF_FFFF_0000_0000L;

    static final int SIGN_MASK_F = 0x8000_0000;
    static final long SIGN_MASK_D = 0x8000_0000_0000_0000L;

    private final long[] fregs = new long[32];

    public void reset() {
        Arrays.fill(fregs, 0L);
    }

    public long getRawReg(int index) {
        return fregs[index & 31];
    }

    public void setRawReg(int index, long bits) {
        fregs[index & 31] = bits;
    }

    public float getFloat(int index) {
        return unboxFloat(fregs[index & 31]);
    }

    public void setFloat(int index, float val) {
        fregs[index & 31] = boxFloat(val);
    }

    public double getDouble(int index) {
        return Double.longBitsToDouble(fregs[index & 31]);
    }

    public void setDouble(int index, double val) {
        fregs[index & 31] = Double.doubleToRawLongBits(val);
    }

    public static long boxFloatBits(int bits) {
        return NAN_BOX_MASK | (bits & 0xFFFF_FFFFL);
    }

    public static long boxFloat(float val) {
        if (Float.isNaN(val)) {
            return boxFloatBits(CANONICAL_NAN_F);
        }
        return boxFloatBits(Float.floatToRawIntBits(val));
    }

    public static int unboxFloatBits(long reg) {
        if ((reg & NAN_BOX_MASK) != NAN_BOX_MASK) {
            return CANONICAL_NAN_F;
        }
        return (int) reg;
    }

    public static float unboxFloat(long reg) {
        return Float.intBitsToFloat(unboxFloatBits(reg));
    }

    public static int canonicalFloatBits(float val) {
        if (Float.isNaN(val)) {
            return CANONICAL_NAN_F;
        }
        return Float.floatToRawIntBits(val);
    }

    public static long canonicalDoubleBits(double val) {
        if (Double.isNaN(val)) {
            return CANONICAL_NAN_D;
        }
        return Double.doubleToRawLongBits(val);
    }

    /**
     * Executes {@code FMADD} (0x43), {@code FMSUB} (0x47), {@code FNMSUB} (0x4B), or {@code FNMADD} (0x4F).
     */
    public void executeFma(int opcode, int insn, CsrFile csrs, long pc) throws TrapException {
        requireFpEnabled(csrs, insn, pc);

        int rd = (insn >>> 7) & 0x1F;
        int rm = resolveRoundingMode((insn >>> 12) & 0x7, csrs, insn, pc);
        int rs1 = (insn >>> 15) & 0x1F;
        int rs2 = (insn >>> 20) & 0x1F;
        int fmt = (insn >>> 25) & 0x3;
        int rs3 = (insn >>> 27) & 0x1F;

        boolean negProd = (opcode == 0x4B || opcode == 0x4F);
        boolean negAdd = (opcode == 0x47 || opcode == 0x4F);

        if (fmt == 0) {
            int aBits = unboxFloatBits(fregs[rs1]);
            int bBits = unboxFloatBits(fregs[rs2]);
            int cBits = unboxFloatBits(fregs[rs3]);
            if (isSignalingNanF(aBits) || isSignalingNanF(bBits) || isSignalingNanF(cBits)) {
                csrs.accrueFflags(FLAG_NV);
            }
            float a = Float.intBitsToFloat(negProd ? (aBits ^ SIGN_MASK_F) : aBits);
            float b = Float.intBitsToFloat(bBits);
            float c = Float.intBitsToFloat(negAdd ? (cBits ^ SIGN_MASK_F) : cBits);
            float res = fmaFloat(a, b, c, rm, csrs);
            fregs[rd] = boxFloat(res);
            csrs.markFpDirty();
        } else if (fmt == 1) {
            long aBits = fregs[rs1];
            long bBits = fregs[rs2];
            long cBits = fregs[rs3];
            if (isSignalingNanD(aBits) || isSignalingNanD(bBits) || isSignalingNanD(cBits)) {
                csrs.accrueFflags(FLAG_NV);
            }
            double a = Double.longBitsToDouble(negProd ? (aBits ^ SIGN_MASK_D) : aBits);
            double b = Double.longBitsToDouble(bBits);
            double c = Double.longBitsToDouble(negAdd ? (cBits ^ SIGN_MASK_D) : cBits);
            double res = fmaDouble(a, b, c, rm, csrs);
            fregs[rd] = canonicalDoubleBits(res);
            csrs.markFpDirty();
        } else {
            throw illegal(insn, pc);
        }
    }

    /**
     * Executes {@code OP-FP} (opcode {@code 0x53}) instructions.
     */
    public void executeOpFp(int insn, RiscVCpu cpu, CsrFile csrs, long pc) throws TrapException {
        requireFpEnabled(csrs, insn, pc);

        int rd = (insn >>> 7) & 0x1F;
        int funct3 = (insn >>> 12) & 0x7;
        int rs1 = (insn >>> 15) & 0x1F;
        int rs2 = (insn >>> 20) & 0x1F;
        int funct7 = (insn >>> 25) & 0x7F;

        switch (funct7) {
            case 0x00: { // FADD.S
                int rm = resolveRoundingMode(funct3, csrs, insn, pc);
                int aBits = unboxFloatBits(fregs[rs1]);
                int bBits = unboxFloatBits(fregs[rs2]);
                float a = Float.intBitsToFloat(aBits);
                float b = Float.intBitsToFloat(bBits);
                checkAddSubFlagsF(aBits, bBits, a, b, false, csrs);
                float res = addFloat(a, b, rm);
                fregs[rd] = boxFloat(res);
                csrs.markFpDirty();
                break;
            }
            case 0x01: { // FADD.D
                int rm = resolveRoundingMode(funct3, csrs, insn, pc);
                long aBits = fregs[rs1];
                long bBits = fregs[rs2];
                double a = Double.longBitsToDouble(aBits);
                double b = Double.longBitsToDouble(bBits);
                checkAddSubFlagsD(aBits, bBits, a, b, false, csrs);
                double res = addDouble(a, b, rm);
                fregs[rd] = canonicalDoubleBits(res);
                csrs.markFpDirty();
                break;
            }
            case 0x04: { // FSUB.S
                int rm = resolveRoundingMode(funct3, csrs, insn, pc);
                int aBits = unboxFloatBits(fregs[rs1]);
                int bBits = unboxFloatBits(fregs[rs2]);
                float a = Float.intBitsToFloat(aBits);
                float b = Float.intBitsToFloat(bBits);
                checkAddSubFlagsF(aBits, bBits, a, b, true, csrs);
                float res = addFloat(a, Float.intBitsToFloat(bBits ^ SIGN_MASK_F), rm);
                fregs[rd] = boxFloat(res);
                csrs.markFpDirty();
                break;
            }
            case 0x05: { // FSUB.D
                int rm = resolveRoundingMode(funct3, csrs, insn, pc);
                long aBits = fregs[rs1];
                long bBits = fregs[rs2];
                double a = Double.longBitsToDouble(aBits);
                double b = Double.longBitsToDouble(bBits);
                checkAddSubFlagsD(aBits, bBits, a, b, true, csrs);
                double res = addDouble(a, Double.longBitsToDouble(bBits ^ SIGN_MASK_D), rm);
                fregs[rd] = canonicalDoubleBits(res);
                csrs.markFpDirty();
                break;
            }
            case 0x08: { // FMUL.S
                resolveRoundingMode(funct3, csrs, insn, pc);
                int aBits = unboxFloatBits(fregs[rs1]);
                int bBits = unboxFloatBits(fregs[rs2]);
                float a = Float.intBitsToFloat(aBits);
                float b = Float.intBitsToFloat(bBits);
                if (isSignalingNanF(aBits) || isSignalingNanF(bBits)
                    || (Float.isInfinite(a) && b == 0.0f)
                    || (a == 0.0f && Float.isInfinite(b))) {
                    csrs.accrueFflags(FLAG_NV);
                }
                fregs[rd] = boxFloat(a * b);
                csrs.markFpDirty();
                break;
            }
            case 0x09: { // FMUL.D
                resolveRoundingMode(funct3, csrs, insn, pc);
                long aBits = fregs[rs1];
                long bBits = fregs[rs2];
                double a = Double.longBitsToDouble(aBits);
                double b = Double.longBitsToDouble(bBits);
                if (isSignalingNanD(aBits) || isSignalingNanD(bBits)
                    || (Double.isInfinite(a) && b == 0.0)
                    || (a == 0.0 && Double.isInfinite(b))) {
                    csrs.accrueFflags(FLAG_NV);
                }
                fregs[rd] = canonicalDoubleBits(a * b);
                csrs.markFpDirty();
                break;
            }
            case 0x0C: { // FDIV.S
                resolveRoundingMode(funct3, csrs, insn, pc);
                int aBits = unboxFloatBits(fregs[rs1]);
                int bBits = unboxFloatBits(fregs[rs2]);
                float a = Float.intBitsToFloat(aBits);
                float b = Float.intBitsToFloat(bBits);
                if (isSignalingNanF(aBits) || isSignalingNanF(bBits)
                    || (a == 0.0f && b == 0.0f)
                    || (Float.isInfinite(a) && Float.isInfinite(b))) {
                    csrs.accrueFflags(FLAG_NV);
                } else if (b == 0.0f && !Float.isNaN(a) && !Float.isInfinite(a)) {
                    csrs.accrueFflags(FLAG_DZ);
                }
                fregs[rd] = boxFloat(a / b);
                csrs.markFpDirty();
                break;
            }
            case 0x0D: { // FDIV.D
                resolveRoundingMode(funct3, csrs, insn, pc);
                long aBits = fregs[rs1];
                long bBits = fregs[rs2];
                double a = Double.longBitsToDouble(aBits);
                double b = Double.longBitsToDouble(bBits);
                if (isSignalingNanD(aBits) || isSignalingNanD(bBits)
                    || (a == 0.0 && b == 0.0)
                    || (Double.isInfinite(a) && Double.isInfinite(b))) {
                    csrs.accrueFflags(FLAG_NV);
                } else if (b == 0.0 && !Double.isNaN(a) && !Double.isInfinite(a)) {
                    csrs.accrueFflags(FLAG_DZ);
                }
                fregs[rd] = canonicalDoubleBits(a / b);
                csrs.markFpDirty();
                break;
            }
            case 0x2C: { // FSQRT.S
                if (rs2 != 0) throw illegal(insn, pc);
                resolveRoundingMode(funct3, csrs, insn, pc);
                int aBits = unboxFloatBits(fregs[rs1]);
                float a = Float.intBitsToFloat(aBits);
                if (isSignalingNanF(aBits) || a < 0.0f) {
                    csrs.accrueFflags(FLAG_NV);
                }
                float res = (aBits == SIGN_MASK_F) ? -0.0f : (float) Math.sqrt(a);
                fregs[rd] = boxFloat(res);
                csrs.markFpDirty();
                break;
            }
            case 0x2D: { // FSQRT.D
                if (rs2 != 0) throw illegal(insn, pc);
                resolveRoundingMode(funct3, csrs, insn, pc);
                long aBits = fregs[rs1];
                double a = Double.longBitsToDouble(aBits);
                if (isSignalingNanD(aBits) || a < 0.0) {
                    csrs.accrueFflags(FLAG_NV);
                }
                double res = (aBits == SIGN_MASK_D) ? -0.0 : Math.sqrt(a);
                fregs[rd] = canonicalDoubleBits(res);
                csrs.markFpDirty();
                break;
            }
            case 0x10: { // FSGNJ.S / FSGNJN.S / FSGNJX.S
                int aBits = unboxFloatBits(fregs[rs1]);
                int bBits = unboxFloatBits(fregs[rs2]);
                int resBits;
                switch (funct3) {
                    case 0:
                        resBits = (aBits & ~SIGN_MASK_F) | (bBits & SIGN_MASK_F);
                        break;
                    case 1:
                        resBits = (aBits & ~SIGN_MASK_F) | ((~bBits) & SIGN_MASK_F);
                        break;
                    case 2:
                        resBits = aBits ^ (bBits & SIGN_MASK_F);
                        break;
                    default:
                        throw illegal(insn, pc);
                }
                fregs[rd] = boxFloatBits(resBits);
                csrs.markFpDirty();
                break;
            }
            case 0x11: { // FSGNJ.D / FSGNJN.D / FSGNJX.D
                long aBits = fregs[rs1];
                long bBits = fregs[rs2];
                long resBits;
                switch (funct3) {
                    case 0:
                        resBits = (aBits & ~SIGN_MASK_D) | (bBits & SIGN_MASK_D);
                        break;
                    case 1:
                        resBits = (aBits & ~SIGN_MASK_D) | ((~bBits) & SIGN_MASK_D);
                        break;
                    case 2:
                        resBits = aBits ^ (bBits & SIGN_MASK_D);
                        break;
                    default:
                        throw illegal(insn, pc);
                }
                fregs[rd] = resBits;
                csrs.markFpDirty();
                break;
            }
            case 0x14: { // FMIN.S / FMAX.S
                if (funct3 != 0 && funct3 != 1) throw illegal(insn, pc);
                int aBits = unboxFloatBits(fregs[rs1]);
                int bBits = unboxFloatBits(fregs[rs2]);
                fregs[rd] = boxFloatBits(minMaxF(aBits, bBits, funct3 == 1, csrs));
                csrs.markFpDirty();
                break;
            }
            case 0x15: { // FMIN.D / FMAX.D
                if (funct3 != 0 && funct3 != 1) throw illegal(insn, pc);
                fregs[rd] = minMaxD(fregs[rs1], fregs[rs2], funct3 == 1, csrs);
                csrs.markFpDirty();
                break;
            }
            case 0x20: { // FCVT.S.D
                if (rs2 != 1) throw illegal(insn, pc);
                resolveRoundingMode(funct3, csrs, insn, pc);
                long aBits = fregs[rs1];
                if (isSignalingNanD(aBits)) {
                    csrs.accrueFflags(FLAG_NV);
                }
                double a = Double.longBitsToDouble(aBits);
                fregs[rd] = boxFloat((float) a);
                csrs.markFpDirty();
                break;
            }
            case 0x21: { // FCVT.D.S
                if (rs2 != 0) throw illegal(insn, pc);
                resolveRoundingMode(funct3, csrs, insn, pc);
                int aBits = unboxFloatBits(fregs[rs1]);
                if (isSignalingNanF(aBits)) {
                    csrs.accrueFflags(FLAG_NV);
                }
                float a = Float.intBitsToFloat(aBits);
                fregs[rd] = canonicalDoubleBits((double) a);
                csrs.markFpDirty();
                break;
            }
            case 0x50: { // FLE.S / FLT.S / FEQ.S
                int aBits = unboxFloatBits(fregs[rs1]);
                int bBits = unboxFloatBits(fregs[rs2]);
                float a = Float.intBitsToFloat(aBits);
                float b = Float.intBitsToFloat(bBits);
                boolean aNan = Float.isNaN(a);
                boolean bNan = Float.isNaN(b);
                long res;
                switch (funct3) {
                    case 0: // FLE.S
                        if (aNan || bNan) {
                            csrs.accrueFflags(FLAG_NV);
                            res = 0L;
                        } else {
                            res = (a <= b) ? 1L : 0L;
                        }
                        break;
                    case 1: // FLT.S
                        if (aNan || bNan) {
                            csrs.accrueFflags(FLAG_NV);
                            res = 0L;
                        } else {
                            res = (a < b) ? 1L : 0L;
                        }
                        break;
                    case 2: // FEQ.S
                        if (isSignalingNanF(aBits) || isSignalingNanF(bBits)) {
                            csrs.accrueFflags(FLAG_NV);
                        }
                        res = (!aNan && !bNan && a == b) ? 1L : 0L;
                        break;
                    default:
                        throw illegal(insn, pc);
                }
                cpu.setReg(rd, res);
                break;
            }
            case 0x51: { // FLE.D / FLT.D / FEQ.D
                long aBits = fregs[rs1];
                long bBits = fregs[rs2];
                double a = Double.longBitsToDouble(aBits);
                double b = Double.longBitsToDouble(bBits);
                boolean aNan = Double.isNaN(a);
                boolean bNan = Double.isNaN(b);
                long res;
                switch (funct3) {
                    case 0: // FLE.D
                        if (aNan || bNan) {
                            csrs.accrueFflags(FLAG_NV);
                            res = 0L;
                        } else {
                            res = (a <= b) ? 1L : 0L;
                        }
                        break;
                    case 1: // FLT.D
                        if (aNan || bNan) {
                            csrs.accrueFflags(FLAG_NV);
                            res = 0L;
                        } else {
                            res = (a < b) ? 1L : 0L;
                        }
                        break;
                    case 2: // FEQ.D
                        if (isSignalingNanD(aBits) || isSignalingNanD(bBits)) {
                            csrs.accrueFflags(FLAG_NV);
                        }
                        res = (!aNan && !bNan && a == b) ? 1L : 0L;
                        break;
                    default:
                        throw illegal(insn, pc);
                }
                cpu.setReg(rd, res);
                break;
            }
            case 0x60: { // FCVT.{W,WU,L,LU}.S
                int rm = resolveRoundingMode(funct3, csrs, insn, pc);
                double v = (double) unboxFloat(fregs[rs1]);
                cpu.setReg(rd, convertFpToInt(v, rs2, rm, csrs, insn, pc));
                break;
            }
            case 0x61: { // FCVT.{W,WU,L,LU}.D
                int rm = resolveRoundingMode(funct3, csrs, insn, pc);
                double v = Double.longBitsToDouble(fregs[rs1]);
                cpu.setReg(rd, convertFpToInt(v, rs2, rm, csrs, insn, pc));
                break;
            }
            case 0x68: { // FCVT.S.{W,WU,L,LU}
                resolveRoundingMode(funct3, csrs, insn, pc);
                long src = cpu.getReg(rs1);
                float res;
                switch (rs2) {
                    case 0: // W
                        res = (float) ((int) src);
                        break;
                    case 1: // WU
                        res = (float) (src & 0xFFFF_FFFFL);
                        break;
                    case 2: // L
                        res = (float) src;
                        break;
                    case 3: // LU
                        res = unsignedLongToFloat(src);
                        break;
                    default:
                        throw illegal(insn, pc);
                }
                fregs[rd] = boxFloat(res);
                csrs.markFpDirty();
                break;
            }
            case 0x69: { // FCVT.D.{W,WU,L,LU}
                resolveRoundingMode(funct3, csrs, insn, pc);
                long src = cpu.getReg(rs1);
                double res;
                switch (rs2) {
                    case 0: // W
                        res = (double) ((int) src);
                        break;
                    case 1: // WU
                        res = (double) (src & 0xFFFF_FFFFL);
                        break;
                    case 2: // L
                        res = (double) src;
                        break;
                    case 3: // LU
                        res = unsignedLongToDouble(src);
                        break;
                    default:
                        throw illegal(insn, pc);
                }
                fregs[rd] = canonicalDoubleBits(res);
                csrs.markFpDirty();
                break;
            }
            case 0x70: { // FMV.X.W / FCLASS.S
                if (rs2 != 0) throw illegal(insn, pc);
                if (funct3 == 0) {
                    // FMV.X.W transfers low 32 bits raw, sign-extended to 64 bits.
                    cpu.setReg(rd, (long) ((int) fregs[rs1]));
                } else if (funct3 == 1) {
                    cpu.setReg(rd, classifyFloat(unboxFloatBits(fregs[rs1])));
                } else {
                    throw illegal(insn, pc);
                }
                break;
            }
            case 0x71: { // FMV.X.D / FCLASS.D
                if (rs2 != 0) throw illegal(insn, pc);
                if (funct3 == 0) {
                    cpu.setReg(rd, fregs[rs1]);
                } else if (funct3 == 1) {
                    cpu.setReg(rd, classifyDouble(fregs[rs1]));
                } else {
                    throw illegal(insn, pc);
                }
                break;
            }
            case 0x78: { // FMV.W.X
                if (rs2 != 0 || funct3 != 0) throw illegal(insn, pc);
                fregs[rd] = boxFloatBits((int) cpu.getReg(rs1));
                csrs.markFpDirty();
                break;
            }
            case 0x79: { // FMV.D.X
                if (rs2 != 0 || funct3 != 0) throw illegal(insn, pc);
                fregs[rd] = cpu.getReg(rs1);
                csrs.markFpDirty();
                break;
            }
            default:
                throw illegal(insn, pc);
        }
    }

    public void requireFpEnabled(CsrFile csrs, int insn, long pc) throws TrapException {
        if (!csrs.isFpEnabled()) {
            throw new TrapException(
                TrapException.CAUSE_ILLEGAL_INSN,
                insn & 0xFFFF_FFFFL,
                String.format("FP instruction 0x%08x executed with mstatus.FS=0 at pc=0x%016x", insn, pc));
        }
    }

    private static int resolveRoundingMode(int rm, CsrFile csrs, int insn, long pc) throws TrapException {
        int effective = (rm == 7) ? csrs.getFrm() : rm;
        if (effective < 0 || effective > 4) {
            throw illegal(insn, pc);
        }
        return effective;
    }

    static float addFloat(float a, float b, int rm) {
        if (a == 0.0f && b == 0.0f) {
            boolean aNeg = (Float.floatToRawIntBits(a) & SIGN_MASK_F) != 0;
            boolean bNeg = (Float.floatToRawIntBits(b) & SIGN_MASK_F) != 0;
            if (aNeg != bNeg) {
                return (rm == 2) ? -0.0f : +0.0f;
            }
            return a;
        }
        float res = a + b;
        if (res == 0.0f && !Float.isNaN(a) && !Float.isNaN(b) && rm == 2) {
            return -0.0f;
        }
        return res;
    }

    static double addDouble(double a, double b, int rm) {
        if (a == 0.0 && b == 0.0) {
            boolean aNeg = (Double.doubleToRawLongBits(a) & SIGN_MASK_D) != 0L;
            boolean bNeg = (Double.doubleToRawLongBits(b) & SIGN_MASK_D) != 0L;
            if (aNeg != bNeg) {
                return (rm == 2) ? -0.0 : +0.0;
            }
            return a;
        }
        double res = a + b;
        if (res == 0.0 && !Double.isNaN(a) && !Double.isNaN(b) && rm == 2) {
            return -0.0;
        }
        return res;
    }

    static void checkAddSubFlagsF(int aBits, int bBits, float a, float b, boolean isSub, CsrFile csrs) {
        if (isSignalingNanF(aBits) || isSignalingNanF(bBits)) {
            csrs.accrueFflags(FLAG_NV);
            return;
        }
        if (Float.isInfinite(a) && Float.isInfinite(b)) {
            boolean sameSign = ((aBits ^ bBits) & SIGN_MASK_F) == 0;
            if (isSub ? sameSign : !sameSign) {
                csrs.accrueFflags(FLAG_NV);
            }
        }
    }

    static void checkAddSubFlagsD(long aBits, long bBits, double a, double b, boolean isSub, CsrFile csrs) {
        if (isSignalingNanD(aBits) || isSignalingNanD(bBits)) {
            csrs.accrueFflags(FLAG_NV);
            return;
        }
        if (Double.isInfinite(a) && Double.isInfinite(b)) {
            boolean sameSign = ((aBits ^ bBits) & SIGN_MASK_D) == 0L;
            if (isSub ? sameSign : !sameSign) {
                csrs.accrueFflags(FLAG_NV);
            }
        }
    }

    static float fmaFloat(float a, float b, float c, int rm, CsrFile csrs) {
        if (Float.isNaN(a) || Float.isNaN(b) || Float.isNaN(c)) {
            return Float.NaN;
        }
        if ((Float.isInfinite(a) && b == 0.0f) || (a == 0.0f && Float.isInfinite(b))) {
            csrs.accrueFflags(FLAG_NV);
            return Float.NaN;
        }
        if (Float.isInfinite(a) || Float.isInfinite(b)) {
            float prod = a * b;
            if (Float.isInfinite(c)
                && ((Float.floatToRawIntBits(prod) ^ Float.floatToRawIntBits(c)) & SIGN_MASK_F) != 0) {
                csrs.accrueFflags(FLAG_NV);
                return Float.NaN;
            }
            return prod;
        }
        if (Float.isInfinite(c)) {
            return c;
        }
        if (a == 0.0f || b == 0.0f) {
            return addFloat(a * b, c, rm);
        }
        BigDecimal exact = new BigDecimal(a).multiply(new BigDecimal(b))
            .add(new BigDecimal(c));
        if (exact.signum() == 0) {
            return (rm == 2) ? -0.0f : +0.0f;
        }
        return exact.floatValue();
    }

    static double fmaDouble(double a, double b, double c, int rm, CsrFile csrs) {
        if (Double.isNaN(a) || Double.isNaN(b) || Double.isNaN(c)) {
            return Double.NaN;
        }
        if ((Double.isInfinite(a) && b == 0.0) || (a == 0.0 && Double.isInfinite(b))) {
            csrs.accrueFflags(FLAG_NV);
            return Double.NaN;
        }
        if (Double.isInfinite(a) || Double.isInfinite(b)) {
            double prod = a * b;
            if (Double.isInfinite(c)
                && ((Double.doubleToRawLongBits(prod) ^ Double.doubleToRawLongBits(c)) & SIGN_MASK_D) != 0L) {
                csrs.accrueFflags(FLAG_NV);
                return Double.NaN;
            }
            return prod;
        }
        if (Double.isInfinite(c)) {
            return c;
        }
        if (a == 0.0 || b == 0.0) {
            return addDouble(a * b, c, rm);
        }
        BigDecimal exact = new BigDecimal(a).multiply(new BigDecimal(b))
            .add(new BigDecimal(c));
        if (exact.signum() == 0) {
            return (rm == 2) ? -0.0 : +0.0;
        }
        return exact.doubleValue();
    }

    static int minMaxF(int aBits, int bBits, boolean isMax, CsrFile csrs) {
        if (isSignalingNanF(aBits) || isSignalingNanF(bBits)) {
            csrs.accrueFflags(FLAG_NV);
        }
        float a = Float.intBitsToFloat(aBits);
        float b = Float.intBitsToFloat(bBits);
        boolean aNan = Float.isNaN(a);
        boolean bNan = Float.isNaN(b);
        if (aNan && bNan) {
            return CANONICAL_NAN_F;
        }
        if (aNan) {
            return bBits;
        }
        if (bNan) {
            return aBits;
        }
        if (a == 0.0f && b == 0.0f) {
            if (isMax) {
                return ((aBits & SIGN_MASK_F) == 0) ? aBits : bBits;
            }
            return ((aBits & SIGN_MASK_F) != 0) ? aBits : bBits;
        }
        if (isMax) {
            return (a > b) ? aBits : bBits;
        }
        return (a < b) ? aBits : bBits;
    }

    static long minMaxD(long aBits, long bBits, boolean isMax, CsrFile csrs) {
        if (isSignalingNanD(aBits) || isSignalingNanD(bBits)) {
            csrs.accrueFflags(FLAG_NV);
        }
        double a = Double.longBitsToDouble(aBits);
        double b = Double.longBitsToDouble(bBits);
        boolean aNan = Double.isNaN(a);
        boolean bNan = Double.isNaN(b);
        if (aNan && bNan) {
            return CANONICAL_NAN_D;
        }
        if (aNan) {
            return bBits;
        }
        if (bNan) {
            return aBits;
        }
        if (a == 0.0 && b == 0.0) {
            if (isMax) {
                return ((aBits & SIGN_MASK_D) == 0L) ? aBits : bBits;
            }
            return ((aBits & SIGN_MASK_D) != 0L) ? aBits : bBits;
        }
        if (isMax) {
            return (a > b) ? aBits : bBits;
        }
        return (a < b) ? aBits : bBits;
    }

    private static long convertFpToInt(double v, int rs2, int rm, CsrFile csrs, int insn, long pc)
        throws TrapException {
        switch (rs2) {
            case 0: { // W (signed 32-bit, sign-extended to 64)
                if (Double.isNaN(v)) {
                    csrs.accrueFflags(FLAG_NV);
                    return (long) Integer.MAX_VALUE;
                }
                double r = roundToIntegral(v, rm);
                if (r >= 2147483648.0) {
                    csrs.accrueFflags(FLAG_NV);
                    return (long) Integer.MAX_VALUE;
                }
                if (r < -2147483648.0) {
                    csrs.accrueFflags(FLAG_NV);
                    return (long) Integer.MIN_VALUE;
                }
                if (r != v) {
                    csrs.accrueFflags(FLAG_NX);
                }
                return (long) ((int) r);
            }
            case 1: { // WU (unsigned 32-bit, sign-extended from bit 31 to 64)
                if (Double.isNaN(v)) {
                    csrs.accrueFflags(FLAG_NV);
                    return -1L;
                }
                double r = roundToIntegral(v, rm);
                if (r >= 4294967296.0) {
                    csrs.accrueFflags(FLAG_NV);
                    return -1L;
                }
                if (r < 0.0) {
                    csrs.accrueFflags(FLAG_NV);
                    return 0L;
                }
                if (r != v) {
                    csrs.accrueFflags(FLAG_NX);
                }
                return (long) ((int) ((long) r));
            }
            case 2: { // L (signed 64-bit)
                if (Double.isNaN(v)) {
                    csrs.accrueFflags(FLAG_NV);
                    return Long.MAX_VALUE;
                }
                double r = roundToIntegral(v, rm);
                if (r >= 9223372036854775808.0) {
                    csrs.accrueFflags(FLAG_NV);
                    return Long.MAX_VALUE;
                }
                if (r < -9223372036854775808.0) {
                    csrs.accrueFflags(FLAG_NV);
                    return Long.MIN_VALUE;
                }
                if (r != v) {
                    csrs.accrueFflags(FLAG_NX);
                }
                return (long) r;
            }
            case 3: { // LU (unsigned 64-bit)
                if (Double.isNaN(v)) {
                    csrs.accrueFflags(FLAG_NV);
                    return -1L;
                }
                double r = roundToIntegral(v, rm);
                if (r >= 18446744073709551616.0) {
                    csrs.accrueFflags(FLAG_NV);
                    return -1L;
                }
                if (r < 0.0) {
                    csrs.accrueFflags(FLAG_NV);
                    return 0L;
                }
                if (r != v) {
                    csrs.accrueFflags(FLAG_NX);
                }
                if (r >= 9223372036854775808.0) {
                    return ((long) (r - 9223372036854775808.0)) | Long.MIN_VALUE;
                }
                return (long) r;
            }
            default:
                throw illegal(insn, pc);
        }
    }

    static double roundToIntegral(double v, int rm) {
        if (Double.isInfinite(v) || Double.isNaN(v)) {
            return v;
        }
        switch (rm) {
            case 0: // RNE
                return Math.rint(v);
            case 1: // RTZ
                return v >= 0.0 ? Math.floor(v) : Math.ceil(v);
            case 2: // RDN
                return Math.floor(v);
            case 3: // RUP
                return Math.ceil(v);
            case 4: // RMM
                if (v >= 0.0) {
                    double fl = Math.floor(v);
                    return (v - fl >= 0.5) ? fl + 1.0 : fl;
                }
                double ce = Math.ceil(v);
                return (ce - v >= 0.5) ? ce - 1.0 : ce;
            default:
                return Math.rint(v);
        }
    }

    static float unsignedLongToFloat(long x) {
        if (x >= 0L) {
            return (float) x;
        }
        return ((float) ((x >>> 1) | (x & 1L))) * 2.0f;
    }

    static double unsignedLongToDouble(long x) {
        if (x >= 0L) {
            return (double) x;
        }
        return ((double) ((x >>> 1) | (x & 1L))) * 2.0;
    }

    static long classifyFloat(int bits) {
        boolean neg = (bits & SIGN_MASK_F) != 0;
        int exp = (bits >>> 23) & 0xFF;
        int frac = bits & 0x7F_FFFF;

        if (exp == 0xFF) {
            if (frac == 0) {
                return neg ? (1L << 0) : (1L << 7);
            }
            return ((frac & 0x40_0000) != 0) ? (1L << 9) : (1L << 8);
        }
        if (exp == 0) {
            if (frac == 0) {
                return neg ? (1L << 3) : (1L << 4);
            }
            return neg ? (1L << 2) : (1L << 5);
        }
        return neg ? (1L << 1) : (1L << 6);
    }

    static long classifyDouble(long bits) {
        boolean neg = (bits & SIGN_MASK_D) != 0L;
        int exp = (int) ((bits >>> 52) & 0x7FFL);
        long frac = bits & 0x000F_FFFF_FFFF_FFFFL;

        if (exp == 0x7FF) {
            if (frac == 0L) {
                return neg ? (1L << 0) : (1L << 7);
            }
            return ((frac & 0x0008_0000_0000_0000L) != 0L) ? (1L << 9) : (1L << 8);
        }
        if (exp == 0) {
            if (frac == 0L) {
                return neg ? (1L << 3) : (1L << 4);
            }
            return neg ? (1L << 2) : (1L << 5);
        }
        return neg ? (1L << 1) : (1L << 6);
    }

    static boolean isSignalingNanF(int bits) {
        return (bits & 0x7F80_0000) == 0x7F80_0000 && (bits & 0x0040_0000) == 0 && (bits & 0x003F_FFFF) != 0;
    }

    static boolean isSignalingNanD(long bits) {
        return (bits & 0x7FF0_0000_0000_0000L) == 0x7FF0_0000_0000_0000L && (bits & 0x0008_0000_0000_0000L) == 0L
            && (bits & 0x0007_FFFF_FFFF_FFFFL) != 0L;
    }

    private static TrapException illegal(int insn, long pc) {
        return new TrapException(
            TrapException.CAUSE_ILLEGAL_INSN,
            insn & 0xFFFF_FFFFL,
            String.format("Illegal FP instruction 0x%08x at pc=0x%016x", insn, pc));
    }

    public void save(NBTTagCompound nbt) {
        for (int i = 0; i < 32; i++) {
            nbt.setLong("f" + i, fregs[i]);
        }
    }

    public void load(NBTTagCompound nbt) {
        for (int i = 0; i < 32; i++) {
            fregs[i] = nbt.getLong("f" + i);
        }
    }
}
