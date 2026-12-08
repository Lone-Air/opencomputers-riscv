package com.ocriscv.cpu;

/**
 * Expands 16-bit RV64C compressed instructions into canonical 32-bit RV64I instructions.
 */
public final class CompressedDecoder {

    private static final int OP_LOAD = 0x03;
    private static final int OP_LOAD_FP = 0x07;
    private static final int OP_IMM = 0x13;
    private static final int OP_IMM_32 = 0x1B;
    private static final int OP_STORE = 0x23;
    private static final int OP_STORE_FP = 0x27;
    private static final int OP_REG = 0x33;
    private static final int OP_REG_32 = 0x3B;
    private static final int OP_LUI = 0x37;
    private static final int OP_BRANCH = 0x63;
    private static final int OP_JALR = 0x67;
    private static final int OP_JAL = 0x6F;
    private static final int INSN_EBREAK = 0x0010_0073;

    private CompressedDecoder() {}

    /**
     * Expands a 16-bit RV64C instruction to its equivalent 32-bit RV64I instruction.
     *
     * @throws TrapException if the 16-bit encoding is illegal or reserved in RV64C.
     */
    public static int expand(int insn16, long pc) throws TrapException {
        int insn = insn16 & 0xFFFF;
        int quadrant = insn & 0x3;
        int funct3 = (insn >>> 13) & 0x7;

        switch (quadrant) {
            case 0:
                return expandQ0(insn, funct3, pc);
            case 1:
                return expandQ1(insn, funct3, pc);
            case 2:
                return expandQ2(insn, funct3, pc);
            default:
                throw illegal(insn, pc);
        }
    }

    private static int expandQ0(int insn, int funct3, long pc) throws TrapException {
        int rdPrime = 8 + ((insn >>> 2) & 0x7);
        int rs1Prime = 8 + ((insn >>> 7) & 0x7);

        switch (funct3) {
            case 0: {
                // C.ADDI4SPN: addi rd', x2, nzuimm
                int nzuimm = (((insn >>> 11) & 0x3) << 4) | (((insn >>> 7) & 0xF) << 6)
                    | (((insn >>> 6) & 0x1) << 2)
                    | (((insn >>> 5) & 0x1) << 3);
                if (nzuimm == 0) {
                    throw illegal(insn, pc);
                }
                return encodeI(OP_IMM, rdPrime, 0, 2, nzuimm);
            }
            case 1: {
                // C.FLD (RV64DC): fld rd', uimm(rs1')
                int uimm = (((insn >>> 10) & 0x7) << 3) | (((insn >>> 5) & 0x3) << 6);
                return encodeI(OP_LOAD_FP, rdPrime, 3, rs1Prime, uimm);
            }
            case 2: {
                // C.LW: lw rd', uimm(rs1')
                int uimm = (((insn >>> 10) & 0x7) << 3) | (((insn >>> 6) & 0x1) << 2) | (((insn >>> 5) & 0x1) << 6);
                return encodeI(OP_LOAD, rdPrime, 2, rs1Prime, uimm);
            }
            case 3: {
                // C.LD (RV64C): ld rd', uimm(rs1')
                int uimm = (((insn >>> 10) & 0x7) << 3) | (((insn >>> 5) & 0x3) << 6);
                return encodeI(OP_LOAD, rdPrime, 3, rs1Prime, uimm);
            }
            case 5: {
                // C.FSD (RV64DC): fsd rs2', uimm(rs1')
                int uimm = (((insn >>> 10) & 0x7) << 3) | (((insn >>> 5) & 0x3) << 6);
                return encodeS(OP_STORE_FP, 3, rs1Prime, rdPrime, uimm);
            }
            case 6: {
                // C.SW: sw rs2', uimm(rs1')
                int uimm = (((insn >>> 10) & 0x7) << 3) | (((insn >>> 6) & 0x1) << 2) | (((insn >>> 5) & 0x1) << 6);
                return encodeS(OP_STORE, 2, rs1Prime, rdPrime, uimm);
            }
            case 7: {
                // C.SD (RV64C): sd rs2', uimm(rs1')
                int uimm = (((insn >>> 10) & 0x7) << 3) | (((insn >>> 5) & 0x3) << 6);
                return encodeS(OP_STORE, 3, rs1Prime, rdPrime, uimm);
            }
            default:
                throw illegal(insn, pc);
        }
    }

    private static int expandQ1(int insn, int funct3, long pc) throws TrapException {
        int rd = (insn >>> 7) & 0x1F;
        int bit12 = (insn >>> 12) & 0x1;

        switch (funct3) {
            case 0: {
                // C.NOP / C.ADDI: addi rd, rd, imm
                int imm = signExtend6((bit12 << 5) | ((insn >>> 2) & 0x1F));
                return encodeI(OP_IMM, rd, 0, rd, imm);
            }
            case 1: {
                // C.ADDIW (RV64C): addiw rd, rd, imm (rd == 0 is reserved)
                if (rd == 0) {
                    throw illegal(insn, pc);
                }
                int imm = signExtend6((bit12 << 5) | ((insn >>> 2) & 0x1F));
                return encodeI(OP_IMM_32, rd, 0, rd, imm);
            }
            case 2: {
                // C.LI: addi rd, x0, imm
                int imm = signExtend6((bit12 << 5) | ((insn >>> 2) & 0x1F));
                return encodeI(OP_IMM, rd, 0, 0, imm);
            }
            case 3: {
                if (rd == 2) {
                    // C.ADDI16SP: addi x2, x2, nzimm
                    int raw = (bit12 << 9) | (((insn >>> 6) & 0x1) << 4)
                        | (((insn >>> 5) & 0x1) << 6)
                        | (((insn >>> 3) & 0x3) << 7)
                        | (((insn >>> 2) & 0x1) << 5);
                    int nzimm = (raw << 22) >> 22;
                    if (nzimm == 0) {
                        throw illegal(insn, pc);
                    }
                    return encodeI(OP_IMM, 2, 0, 2, nzimm);
                } else {
                    // C.LUI: lui rd, nzimm
                    int raw = (bit12 << 5) | ((insn >>> 2) & 0x1F);
                    if (raw == 0) {
                        throw illegal(insn, pc);
                    }
                    int imm = signExtend6(raw) << 12;
                    return encodeU(OP_LUI, rd, imm);
                }
            }
            case 4: {
                int funct2 = (insn >>> 10) & 0x3;
                int rdPrime = 8 + ((insn >>> 7) & 0x7);
                int shamt = (bit12 << 5) | ((insn >>> 2) & 0x1F);
                switch (funct2) {
                    case 0:
                        // C.SRLI (RV64C 6-bit shamt): srli rd', rd', shamt
                        return encodeI(OP_IMM, rdPrime, 5, rdPrime, shamt);
                    case 1:
                        // C.SRAI (RV64C 6-bit shamt): srai rd', rd', shamt
                        return encodeI(OP_IMM, rdPrime, 5, rdPrime, 0x400 | shamt);
                    case 2: {
                        // C.ANDI: andi rd', rd', imm
                        int imm = signExtend6(shamt);
                        return encodeI(OP_IMM, rdPrime, 7, rdPrime, imm);
                    }
                    case 3: {
                        int op2 = (insn >>> 5) & 0x3;
                        int rs2Prime = 8 + ((insn >>> 2) & 0x7);
                        if (bit12 == 0) {
                            switch (op2) {
                                case 0:
                                    return encodeR(OP_REG, rdPrime, 0, rdPrime, rs2Prime, 0x20); // C.SUB
                                case 1:
                                    return encodeR(OP_REG, rdPrime, 4, rdPrime, rs2Prime, 0x00); // C.XOR
                                case 2:
                                    return encodeR(OP_REG, rdPrime, 6, rdPrime, rs2Prime, 0x00); // C.OR
                                case 3:
                                    return encodeR(OP_REG, rdPrime, 7, rdPrime, rs2Prime, 0x00); // C.AND
                                default:
                                    throw illegal(insn, pc);
                            }
                        } else {
                            switch (op2) {
                                case 0:
                                    return encodeR(OP_REG_32, rdPrime, 0, rdPrime, rs2Prime, 0x20); // C.SUBW
                                case 1:
                                    return encodeR(OP_REG_32, rdPrime, 0, rdPrime, rs2Prime, 0x00); // C.ADDW
                                default:
                                    throw illegal(insn, pc);
                            }
                        }
                    }
                    default:
                        throw illegal(insn, pc);
                }
            }
            case 5: {
                // C.J: jal x0, offset
                int raw = (bit12 << 11) | (((insn >>> 11) & 0x1) << 4)
                    | (((insn >>> 9) & 0x3) << 8)
                    | (((insn >>> 8) & 0x1) << 10)
                    | (((insn >>> 7) & 0x1) << 6)
                    | (((insn >>> 6) & 0x1) << 7)
                    | (((insn >>> 3) & 0x7) << 1)
                    | (((insn >>> 2) & 0x1) << 5);
                int offset = (raw << 20) >> 20;
                return encodeJ(OP_JAL, 0, offset);
            }
            case 6:
            case 7: {
                // C.BEQZ / C.BNEZ
                int rs1Prime = 8 + ((insn >>> 7) & 0x7);
                int raw = (bit12 << 8) | (((insn >>> 10) & 0x3) << 3)
                    | (((insn >>> 5) & 0x3) << 6)
                    | (((insn >>> 3) & 0x3) << 1)
                    | (((insn >>> 2) & 0x1) << 5);
                int offset = (raw << 23) >> 23;
                return encodeB(OP_BRANCH, funct3 == 6 ? 0 : 1, rs1Prime, 0, offset);
            }
            default:
                throw illegal(insn, pc);
        }
    }

    private static int expandQ2(int insn, int funct3, long pc) throws TrapException {
        int rd = (insn >>> 7) & 0x1F;
        int rs2 = (insn >>> 2) & 0x1F;
        int bit12 = (insn >>> 12) & 0x1;

        switch (funct3) {
            case 0: {
                // C.SLLI (RV64C 6-bit shamt): slli rd, rd, shamt
                int shamt = (bit12 << 5) | rs2;
                return encodeI(OP_IMM, rd, 1, rd, shamt);
            }
            case 1: {
                // C.FLDSP (RV64DC): fld rd, uimm(x2) (rd == 0 is valid for f0)
                int uimm = (bit12 << 5) | (((insn >>> 5) & 0x3) << 3) | (((insn >>> 2) & 0x7) << 6);
                return encodeI(OP_LOAD_FP, rd, 3, 2, uimm);
            }
            case 2: {
                // C.LWSP: lw rd, uimm(x2) (rd == 0 is reserved)
                if (rd == 0) {
                    throw illegal(insn, pc);
                }
                int uimm = (bit12 << 5) | (((insn >>> 4) & 0x7) << 2) | (((insn >>> 2) & 0x3) << 6);
                return encodeI(OP_LOAD, rd, 2, 2, uimm);
            }
            case 3: {
                // C.LDSP (RV64C): ld rd, uimm(x2) (rd == 0 is reserved)
                if (rd == 0) {
                    throw illegal(insn, pc);
                }
                int uimm = (bit12 << 5) | (((insn >>> 5) & 0x3) << 3) | (((insn >>> 2) & 0x7) << 6);
                return encodeI(OP_LOAD, rd, 3, 2, uimm);
            }
            case 4: {
                if (bit12 == 0) {
                    if (rs2 == 0) {
                        // C.JR: jalr x0, 0(rs1)
                        if (rd == 0) {
                            throw illegal(insn, pc);
                        }
                        return encodeI(OP_JALR, 0, 0, rd, 0);
                    } else {
                        // C.MV: add rd, x0, rs2
                        return encodeR(OP_REG, rd, 0, 0, rs2, 0x00);
                    }
                } else {
                    if (rs2 == 0) {
                        if (rd == 0) {
                            // C.EBREAK
                            return INSN_EBREAK;
                        } else {
                            // C.JALR: jalr x1, 0(rs1)
                            return encodeI(OP_JALR, 1, 0, rd, 0);
                        }
                    } else {
                        // C.ADD: add rd, rd, rs2
                        return encodeR(OP_REG, rd, 0, rd, rs2, 0x00);
                    }
                }
            }
            case 5: {
                // C.FSDSP (RV64DC): fsd rs2, uimm(x2)
                int uimm = (((insn >>> 10) & 0x7) << 3) | (((insn >>> 7) & 0x7) << 6);
                return encodeS(OP_STORE_FP, 3, 2, rs2, uimm);
            }
            case 6: {
                // C.SWSP: sw rs2, uimm(x2)
                int uimm = (((insn >>> 9) & 0xF) << 2) | (((insn >>> 7) & 0x3) << 6);
                return encodeS(OP_STORE, 2, 2, rs2, uimm);
            }
            case 7: {
                // C.SDSP (RV64C): sd rs2, uimm(x2)
                int uimm = (((insn >>> 10) & 0x7) << 3) | (((insn >>> 7) & 0x7) << 6);
                return encodeS(OP_STORE, 3, 2, rs2, uimm);
            }
            default:
                throw illegal(insn, pc);
        }
    }

    private static int signExtend6(int val) {
        return (val << 26) >> 26;
    }

    private static int encodeR(int opcode, int rd, int funct3, int rs1, int rs2, int funct7) {
        return ((funct7 & 0x7F) << 25) | ((rs2 & 0x1F) << 20)
            | ((rs1 & 0x1F) << 15)
            | ((funct3 & 0x7) << 12)
            | ((rd & 0x1F) << 7)
            | (opcode & 0x7F);
    }

    private static int encodeI(int opcode, int rd, int funct3, int rs1, int imm12) {
        return ((imm12 & 0xFFF) << 20) | ((rs1 & 0x1F) << 15)
            | ((funct3 & 0x7) << 12)
            | ((rd & 0x1F) << 7)
            | (opcode & 0x7F);
    }

    private static int encodeS(int opcode, int funct3, int rs1, int rs2, int imm12) {
        return (((imm12 >>> 5) & 0x7F) << 25) | ((rs2 & 0x1F) << 20)
            | ((rs1 & 0x1F) << 15)
            | ((funct3 & 0x7) << 12)
            | ((imm12 & 0x1F) << 7)
            | (opcode & 0x7F);
    }

    private static int encodeB(int opcode, int funct3, int rs1, int rs2, int imm13) {
        return (((imm13 >>> 12) & 0x1) << 31) | (((imm13 >>> 5) & 0x3F) << 25)
            | ((rs2 & 0x1F) << 20)
            | ((rs1 & 0x1F) << 15)
            | ((funct3 & 0x7) << 12)
            | (((imm13 >>> 1) & 0xF) << 8)
            | (((imm13 >>> 11) & 0x1) << 7)
            | (opcode & 0x7F);
    }

    private static int encodeU(int opcode, int rd, int imm32) {
        return (imm32 & 0xFFFF_F000) | ((rd & 0x1F) << 7) | (opcode & 0x7F);
    }

    private static int encodeJ(int opcode, int rd, int imm21) {
        return (((imm21 >>> 20) & 0x1) << 31) | (((imm21 >>> 1) & 0x3FF) << 21)
            | (((imm21 >>> 11) & 0x1) << 20)
            | (((imm21 >>> 12) & 0xFF) << 12)
            | ((rd & 0x1F) << 7)
            | (opcode & 0x7F);
    }

    private static TrapException illegal(int insn16, long pc) {
        return new TrapException(
            TrapException.CAUSE_ILLEGAL_INSN,
            insn16 & 0xFFFFL,
            String.format("Illegal compressed instruction 0x%04x at pc=0x%016x", insn16 & 0xFFFF, pc));
    }
}
