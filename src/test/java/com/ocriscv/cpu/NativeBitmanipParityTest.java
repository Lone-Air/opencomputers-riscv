package com.ocriscv.cpu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Exhaustive 3-way differential parity tests (Pure Java vs JNI C-Interpreter vs JNI x86_64 TCG-JIT)
 * for the complete RV64 {@code Zba} + {@code Zbb} + {@code Zbs} Bitmanip extensions, verifying
 * bit-exact architectural results and {@code jitFallbackSteps == 0}.
 */
public class NativeBitmanipParityTest {

    private static final long BASE = RamMemory.RAM_BASE;
    private static final int RAM_SIZE = 256 * 1024;
    private static final long TRAP_VEC = BASE + 0x10000L;

    private static int encR(int opcode, int rd, int f3, int rs1, int rs2, int f7) {
        return (f7 << 25) | (rs2 << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | opcode;
    }

    private static int encI(int opcode, int rd, int f3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | opcode;
    }

    private static int encU(int opcode, int rd, int imm32) {
        return (imm32 & 0xFFFF_F000) | (rd << 7) | opcode;
    }

    private static int encS(int opcode, int f3, int rs1, int rs2, int imm) {
        return (((imm >>> 5) & 0x7F) << 25) | (rs2 << 20) | (rs1 << 15) | (f3 << 12) | ((imm & 0x1F) << 7) | opcode;
    }

    private static int encB(int f3, int rs1, int rs2, int imm) {
        int b12 = (imm >>> 12) & 1;
        int b11 = (imm >>> 11) & 1;
        int b10_5 = (imm >>> 5) & 0x3F;
        int b4_1 = (imm >>> 1) & 0xF;
        return (b12 << 31) | (b10_5 << 25) | (rs2 << 20) | (rs1 << 15) | (f3 << 12) | (b4_1 << 8) | (b11 << 7) | 0x63;
    }

    private static int ecall() {
        return 0x0000_0073;
    }

    // Zba encoders
    private static int sh1add(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 2, rs1, rs2, 0x10);
    }

    private static int sh2add(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 4, rs1, rs2, 0x10);
    }

    private static int sh3add(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 6, rs1, rs2, 0x10);
    }

    private static int addUw(int rd, int rs1, int rs2) {
        return encR(0x3B, rd, 0, rs1, rs2, 0x04);
    }

    private static int sh1addUw(int rd, int rs1, int rs2) {
        return encR(0x3B, rd, 2, rs1, rs2, 0x10);
    }

    private static int sh2addUw(int rd, int rs1, int rs2) {
        return encR(0x3B, rd, 4, rs1, rs2, 0x10);
    }

    private static int sh3addUw(int rd, int rs1, int rs2) {
        return encR(0x3B, rd, 6, rs1, rs2, 0x10);
    }

    private static int slliUw(int rd, int rs1, int shamt) {
        return encI(0x1B, rd, 1, rs1, (0x02 << 6) | (shamt & 0x3F));
    }

    // Zbb encoders
    private static int andn(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 7, rs1, rs2, 0x20);
    }

    private static int orn(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 6, rs1, rs2, 0x20);
    }

    private static int xnor(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 4, rs1, rs2, 0x20);
    }

    private static int min(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 4, rs1, rs2, 0x05);
    }

    private static int minu(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 5, rs1, rs2, 0x05);
    }

    private static int max(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 6, rs1, rs2, 0x05);
    }

    private static int maxu(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 7, rs1, rs2, 0x05);
    }

    private static int rol(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 1, rs1, rs2, 0x30);
    }

    private static int ror(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 5, rs1, rs2, 0x30);
    }

    private static int zextH(int rd, int rs1) {
        return encR(0x3B, rd, 4, rs1, 0, 0x04);
    }

    private static int rolw(int rd, int rs1, int rs2) {
        return encR(0x3B, rd, 1, rs1, rs2, 0x30);
    }

    private static int rorw(int rd, int rs1, int rs2) {
        return encR(0x3B, rd, 5, rs1, rs2, 0x30);
    }

    private static int clz(int rd, int rs1) {
        return encI(0x13, rd, 1, rs1, 0x600);
    }

    private static int ctz(int rd, int rs1) {
        return encI(0x13, rd, 1, rs1, 0x601);
    }

    private static int cpop(int rd, int rs1) {
        return encI(0x13, rd, 1, rs1, 0x602);
    }

    private static int sextB(int rd, int rs1) {
        return encI(0x13, rd, 1, rs1, 0x604);
    }

    private static int sextH(int rd, int rs1) {
        return encI(0x13, rd, 1, rs1, 0x605);
    }

    private static int rori(int rd, int rs1, int shamt) {
        return encI(0x13, rd, 5, rs1, (0x18 << 6) | (shamt & 0x3F));
    }

    private static int orcB(int rd, int rs1) {
        return encI(0x13, rd, 5, rs1, 0x287);
    }

    private static int rev8(int rd, int rs1) {
        return encI(0x13, rd, 5, rs1, 0x6B8);
    }

    private static int clzw(int rd, int rs1) {
        return encI(0x1B, rd, 1, rs1, 0x600);
    }

    private static int ctzw(int rd, int rs1) {
        return encI(0x1B, rd, 1, rs1, 0x601);
    }

    private static int cpopw(int rd, int rs1) {
        return encI(0x1B, rd, 1, rs1, 0x602);
    }

    private static int roriw(int rd, int rs1, int shamt) {
        return encI(0x1B, rd, 5, rs1, (0x30 << 5) | (shamt & 0x1F));
    }

    // Zbs encoders
    private static int bset(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 1, rs1, rs2, 0x14);
    }

    private static int bclr(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 1, rs1, rs2, 0x24);
    }

    private static int binv(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 1, rs1, rs2, 0x34);
    }

    private static int bext(int rd, int rs1, int rs2) {
        return encR(0x33, rd, 5, rs1, rs2, 0x24);
    }

    private static int bseti(int rd, int rs1, int shamt) {
        return encI(0x13, rd, 1, rs1, (0x0A << 6) | (shamt & 0x3F));
    }

    private static int bclri(int rd, int rs1, int shamt) {
        return encI(0x13, rd, 1, rs1, (0x12 << 6) | (shamt & 0x3F));
    }

    private static int binvi(int rd, int rs1, int shamt) {
        return encI(0x13, rd, 1, rs1, (0x1A << 6) | (shamt & 0x3F));
    }

    private static int bexti(int rd, int rs1, int shamt) {
        return encI(0x13, rd, 5, rs1, (0x12 << 6) | (shamt & 0x3F));
    }

    private static void setupProgram(RamMemory ram, RiscVCpu cpu, int[] code, long[] initRegs) throws TrapException {
        cpu.reset(BASE);
        cpu.setPrivilege(RiscVCpu.PRIV_M);
        cpu.getCsrs()
            .setMtvec(TRAP_VEC);
        for (int i = 0; i < code.length; i++) {
            ram.write32(BASE + (long) i * 4L, code[i]);
        }
        ram.write32(TRAP_VEC, ecall());
        if (initRegs != null) {
            for (int r = 1; r < Math.min(32, initRegs.length); r++) {
                cpu.setReg(r, initRegs[r]);
            }
        }
    }

    private static void runProgram3Way(String label, int[] code, long[] initRegs, long[][] expectedChecks)
        throws Exception {
        assertTrue("Native JNI library must be loaded for 3-way parity", NativeLoader.isAvailable());

        // 1. Pure Java
        RamMemory javaRam = new RamMemory(BASE, RAM_SIZE);
        RiscVCpu javaCpu = new RiscVCpu(javaRam);
        setupProgram(javaRam, javaCpu, code, initRegs);
        for (int step = 0; step < 50000; step++) {
            RiscVCpu.StepOutcome out = javaCpu.step();
            if (out != RiscVCpu.StepOutcome.CONTINUE) {
                break;
            }
        }

        // 2. Native C-Interpreter
        NativeExecutionSession interpSess = new NativeExecutionSession(BASE, RAM_SIZE);
        RiscVCpu interpCpu;
        try {
            interpSess.setJitEnabled(false);
            assertFalse(label + " C-interp must have JIT disabled", interpSess.isJitActive());
            RamMemory interpRam = new RamMemory(BASE, RAM_SIZE);
            interpRam.attachNativeHandle(interpSess.getHandle());
            interpCpu = new RiscVCpu(interpRam);
            setupProgram(interpRam, interpCpu, code, initRegs);
            interpSess.pushCpuStateToNative(interpCpu);
            interpSess.runBatch(interpCpu, interpCpu.getBus(), null, null, 50000, 0L);
            interpRam.detachNativeHandle();
        } finally {
            interpSess.close();
        }

        // 3. Native x86_64 TCG-JIT
        NativeExecutionSession jitSess = new NativeExecutionSession(BASE, RAM_SIZE);
        RiscVCpu jitCpu;
        long jitFallbackSteps;
        long jitCompiledBlocks;
        try {
            jitSess.setJitEnabled(true);
            assertTrue(label + " JIT must be active", jitSess.isJitActive());
            RamMemory jitRam = new RamMemory(BASE, RAM_SIZE);
            jitRam.attachNativeHandle(jitSess.getHandle());
            jitCpu = new RiscVCpu(jitRam);
            setupProgram(jitRam, jitCpu, code, initRegs);
            jitSess.pushCpuStateToNative(jitCpu);
            jitSess.runBatch(jitCpu, jitCpu.getBus(), null, null, 50000, 0L);
            jitFallbackSteps = jitSess.getJitFallbackSteps();
            jitCompiledBlocks = jitSess.getJitCompiledBlocks();
            jitRam.detachNativeHandle();
        } finally {
            jitSess.close();
        }

        assertTrue(label + " JIT must compile >= 1 block", jitCompiledBlocks > 0L);
        assertEquals(label + " JIT fallback steps MUST be 0", 0L, jitFallbackSteps);

        // Verify 3-way bit-exact parity across ALL 32 GPRs + PC + mcause
        assertEquals(label + " C-interp PC", javaCpu.getPc(), interpCpu.getPc());
        assertEquals(label + " JIT PC", javaCpu.getPc(), jitCpu.getPc());
        assertEquals(
            label + " C-interp mcause",
            javaCpu.getCsrs()
                .getMcause(),
            interpCpu.getCsrs()
                .getMcause());
        assertEquals(
            label + " JIT mcause",
            javaCpu.getCsrs()
                .getMcause(),
            jitCpu.getCsrs()
                .getMcause());
        for (int r = 0; r < 32; r++) {
            assertEquals(label + " C-interp x" + r, javaCpu.getReg(r), interpCpu.getReg(r));
            assertEquals(label + " JIT x" + r, javaCpu.getReg(r), jitCpu.getReg(r));
        }

        if (expectedChecks != null) {
            for (int i = 0; i < expectedChecks.length; i++) {
                int reg = (int) expectedChecks[i][0];
                long expected = expectedChecks[i][1];
                assertEquals(label + " expected x" + reg, expected, javaCpu.getReg(reg));
            }
        }
    }

    @Test
    public void testAllZbaZbbZbsRuntimeOperands3WayParity() throws Exception {
        long[] init = new long[32];
        init[1] = 0x1234_5678_9ABC_DEF0L;
        init[2] = 0xFEDC_BA98_7654_3210L;
        init[3] = 0L;
        init[4] = -1L;
        init[5] = Long.MIN_VALUE;
        init[6] = 0xFFFF_FFFF_8000_0001L; // high 32 bits set, low 32 bits negative int32
        init[7] = 0x0001_0080_7F00_FF00L; // mixed zero & non-zero bytes for orc.b / rev8 / sext / zext
        init[8] = 63L;
        init[9] = 31L;
        init[10] = 32L;
        init[11] = 0L;
        init[12] = 13L;
        init[13] = 0xFFFF_FFFF_0000_0000L; // low 32 bits == 0, high 32 bits != 0

        // Exercise every Zba + Zbb + Zbs instruction with runtime inputs (no compile-time constants)
        int[] code = new int[] {
            // Zba
            sh1add(14, 1, 2),
            sh2add(15, 1, 2),
            sh3add(16, 1, 2),
            addUw(17, 6, 2),
            sh1addUw(18, 6, 2),
            sh2addUw(19, 6, 2),
            sh3addUw(20, 6, 2),
            slliUw(21, 6, 33),
            slliUw(22, 6, 0),
            // Zbb OP
            andn(23, 1, 2),
            orn(24, 1, 2),
            xnor(25, 1, 2),
            min(26, 5, 1),
            minu(27, 5, 1),
            max(28, 5, 1),
            maxu(29, 5, 1),
            rol(30, 1, 12),
            ror(31, 1, 12),
            // rd == 0 must remain 0
            sh3add(0, 1, 2),
            orcB(0, 7),
            bseti(0, 3, 5),
            ecall()
        };

        long u6 = init[6] & 0xFFFF_FFFFL;
        runProgram3Way(
            "Zba+Zbb-OP",
            code,
            init,
            new long[][] {
                { 14, (init[1] << 1) + init[2] },
                { 15, (init[1] << 2) + init[2] },
                { 16, (init[1] << 3) + init[2] },
                { 17, u6 + init[2] },
                { 18, (u6 << 1) + init[2] },
                { 19, (u6 << 2) + init[2] },
                { 20, (u6 << 3) + init[2] },
                { 21, u6 << 33 },
                { 22, u6 },
                { 23, init[1] & ~init[2] },
                { 24, init[1] | ~init[2] },
                { 25, ~(init[1] ^ init[2]) },
                { 26, Long.MIN_VALUE },
                { 27, init[1] },
                { 28, init[1] },
                { 29, Long.MIN_VALUE },
                { 30, Long.rotateLeft(init[1], 13) },
                { 31, Long.rotateRight(init[1], 13) },
                { 0, 0L }
            });

        // Second batch: Zbb OP-IMM / OP-IMM-32 / OP-32 + Zbs OP / OP-IMM + edge cases (0, -1, 31, 32, 63)
        int[] code2 = new int[] {
            clz(14, 3),   // clz(0) = 64
            clz(15, 5),   // clz(MIN_VALUE) = 0
            clz(16, 1),   // clz(0x1234...) = 3
            ctz(17, 3),   // ctz(0) = 64
            ctz(18, 5),   // ctz(MIN_VALUE) = 63
            cpop(19, 4),  // cpop(-1) = 64
            cpop(20, 1),
            sextB(21, 7), // low byte 0x00 -> 0
            sextB(22, 1), // low byte 0xF0 -> -16
            sextH(23, 7), // low half 0xFF00 -> -256
            zextH(24, 7), // low half 0xFF00 -> +0xFF00
            orcB(25, 7),  // 0x0001_0080_7F00_FF00 -> 0x00FF_00FF_FF00_FF00
            rev8(26, 1),
            rori(27, 1, 0),
            rori(28, 1, 63),
            clzw(29, 13), // low 32 bits == 0 -> 32
            ctzw(30, 13), // low 32 bits == 0 -> 32
            cpopw(31, 6), // popcount(0x80000001) = 2
            ecall()
        };

        runProgram3Way(
            "Zbb-Unary-Imm",
            code2,
            init,
            new long[][] {
                { 14, 64L },
                { 15, 0L },
                { 16, Long.numberOfLeadingZeros(init[1]) },
                { 17, 64L },
                { 18, 63L },
                { 19, 64L },
                { 20, Long.bitCount(init[1]) },
                { 21, 0L },
                { 22, -16L },
                { 23, -256L },
                { 24, 0xFF00L },
                { 25, 0x00FF_00FF_FF00_FF00L },
                { 26, Long.reverseBytes(init[1]) },
                { 27, init[1] },
                { 28, Long.rotateRight(init[1], 63) },
                { 29, 32L },
                { 30, 32L },
                { 31, 2L }
            });

        // Third batch: rolw/rorw/roriw (sign extension!) + Zbs (bset/bclr/binv/bext & imm forms) + aliasing (rd==rs1/rs2)
        int[] code3 = new int[] {
            rolw(14, 6, 9),   // rotl32(0x80000001, 31) = 0xC0000000 -> sign-extended negative!
            rorw(15, 6, 11),  // rotr32(0x80000001, 0) = 0x80000001 -> sign-extended negative!
            roriw(16, 6, 1),  // rotr32(0x80000001, 1) = 0xC0000000 -> sign-extended negative!
            roriw(17, 6, 0),  // rotr32(0x80000001, 0) = 0x80000001 -> sign-extended negative!
            bset(18, 3, 8),   // 0 | (1 << 63) = MIN_VALUE
            bclr(19, 4, 8),   // -1 & ~(1 << 63) = MAX_VALUE
            binv(20, 5, 8),   // MIN_VALUE ^ (1 << 63) = 0
            bext(21, 5, 8),   // (MIN_VALUE >>> 63) & 1 = 1
            bext(22, 5, 11),  // (MIN_VALUE >>> 0) & 1 = 0
            bseti(23, 3, 63),
            bclri(24, 4, 0),
            binvi(25, 1, 31),
            bexti(26, 6, 31),
            bexti(27, 6, 32),
            // Aliasing: rd == rs1 and rd == rs2
            sh2add(1, 1, 2),
            andn(2, 1, 2),
            bset(4, 4, 4),    // bit 63 (-1 & 63 == 63)
            ctz(12, 12),      // ctz(13) = 0
            encR(0x33, 28, 0, 12, 2, 0x00), // ensure ctz + add is NOT mis-fused with SLLI+ADD!
            ecall()
        };

        long expX1 = (init[1] << 2) + init[2];
        long expX2 = expX1 & ~init[2];
        runProgram3Way(
            "Zbb-Word+Zbs+Alias",
            code3,
            init,
            new long[][] {
                { 14, (long) Integer.rotateLeft((int) init[6], 31) },
                { 15, (long) Integer.rotateRight((int) init[6], 0) },
                { 16, (long) Integer.rotateRight((int) init[6], 1) },
                { 17, (long) Integer.rotateRight((int) init[6], 0) },
                { 18, Long.MIN_VALUE },
                { 19, Long.MAX_VALUE },
                { 20, 0L },
                { 21, 1L },
                { 22, 0L },
                { 23, Long.MIN_VALUE },
                { 24, -2L },
                { 25, init[1] ^ (1L << 31) },
                { 26, 1L },
                { 27, 1L },
                { 1, expX1 },
                { 2, expX2 },
                { 4, -1L },
                { 12, 0L },
                { 28, expX2 }
            });
    }

    @Test
    public void testBitmanipConstantFoldingAndIllegalEncodings3WayParity() throws Exception {
        // Compile-time constant-folded bitmanip operations inside a single TB (LUI/ADDI -> Zba/Zbb/Zbs)
        int[] codeConst = new int[] {
            encU(0x37, 1, 0x8000_1000),   // x1 = 0xFFFF_FFFF_8000_1000
            encI(0x13, 1, 0, 1, 0x07F),   // x1 = 0xFFFF_FFFF_8000_107F
            encI(0x13, 2, 0, 0, 17),      // x2 = 17
            sh1add(3, 1, 2),
            sh2add(4, 1, 2),
            sh3add(5, 1, 2),
            addUw(6, 1, 2),
            sh2addUw(7, 1, 2),
            slliUw(8, 1, 5),
            andn(9, 1, 2),
            orn(10, 1, 2),
            xnor(11, 1, 2),
            min(12, 1, 2),
            minu(13, 1, 2),
            max(14, 1, 2),
            maxu(15, 1, 2),
            rol(16, 1, 2),
            ror(17, 1, 2),
            rolw(18, 1, 2),
            rorw(19, 1, 2),
            roriw(20, 1, 5),
            zextH(21, 1),
            clz(22, 2),
            ctz(23, 1),
            cpop(24, 1),
            sextB(25, 1),
            sextH(26, 1),
            orcB(27, 1),
            rev8(28, 1),
            bseti(29, 2, 63),
            bclri(30, 1, 0),
            bext(31, 1, 2),
            ecall()
        };

        runProgram3Way("Bitmanip-ConstFold", codeConst, null, null);

        // Illegal bitmanip encodings MUST trap with CAUSE_ILLEGAL_INSN (2) across all 3 engines:
        // zext.h with rs2 != 0 (0x0810_40BB)
        int badZextH = encR(0x3B, 5, 4, 1, 1, 0x04);
        runProgram3Way("Illegal-zext.h-rs2!=0", new int[] { badZextH, ecall() }, null, null);

        // Verify mcause == CAUSE_ILLEGAL_INSN explicitly on Java engine
        RamMemory ram = new RamMemory(BASE, RAM_SIZE);
        RiscVCpu cpu = new RiscVCpu(ram);
        setupProgram(ram, cpu, new int[] { badZextH, ecall() }, null);
        cpu.step();
        assertEquals(
            TrapException.CAUSE_ILLEGAL_INSN,
            cpu.getCsrs()
                .getMcause());
    }
}
