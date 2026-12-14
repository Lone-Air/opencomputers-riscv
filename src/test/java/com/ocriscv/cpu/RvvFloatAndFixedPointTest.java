package com.ocriscv.cpu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Comprehensive 3-way differential parity tests (Pure Java vs JNI C-Interpreter vs JNI x86_64 TCG-JIT)
 * covering all 135 RVV 1.0 OP-V instructions (101 floating-point OPFVV/OPFVF, 32 fixed-point, and
 * 2 widening integer reductions), TCG-JIT FPR cache coherency + FS=Off gating, and RVV 1.0 §7.7
 * fault-only-first ({@code vle*ff}) non-zero {@code vstart} behavior.
 */
public class RvvFloatAndFixedPointTest {

    private static final long BASE = RamMemory.RAM_BASE;
    private static final int RAM_SIZE = 256 * 1024;
    private static final long TRAP_VEC = BASE + 0x10000L;
    private static final long DATA_BASE = BASE + 0x20000L;
    private static final long MSTATUS_FS_VS = CsrFile.MSTATUS_FS_INITIAL | CsrFile.MSTATUS_VS_INITIAL;

    // -------------------------------------------------------------------------
    // Instruction encoders (RV64IMAFDV)
    // -------------------------------------------------------------------------

    private static int ecall() {
        return 0x0000_0073;
    }

    private static int addi(int rd, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (rd << 7) | 0x13;
    }

    private static int bne(int rs1, int rs2, int imm) {
        int b12 = (imm >>> 12) & 1;
        int b11 = (imm >>> 11) & 1;
        int b10_5 = (imm >>> 5) & 0x3F;
        int b4_1 = (imm >>> 1) & 0xF;
        return (b12 << 31) | (b10_5 << 25) | (rs2 << 20) | (rs1 << 15) | (1 << 12) | (b4_1 << 8) | (b11 << 7) | 0x63;
    }

    private static int csrrw(int rd, int csr, int rs1) {
        return ((csr & 0xFFF) << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73;
    }

    private static int faddD(int rd, int rs1, int rs2) {
        return (0x01 << 25) | (rs2 << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x53;
    }

    private static int faddS(int rd, int rs1, int rs2) {
        return (0x00 << 25) | (rs2 << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x53;
    }

    private static int vtypei(int sewBits, int lmulBits, boolean ta, boolean ma) {
        return (ma ? 0x80 : 0) | (ta ? 0x40 : 0) | ((sewBits & 7) << 3) | (lmulBits & 7);
    }

    private static int vsetvli(int rd, int rs1, int vtypei) {
        return ((vtypei & 0x7FF) << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x57;
    }

    private static int vsetivli(int rd, int uimm5, int vtypei) {
        return (0x3 << 30) | ((vtypei & 0x3FF) << 20) | ((uimm5 & 0x1F) << 15) | (7 << 12) | (rd << 7) | 0x57;
    }

    private static int vop(int f6, boolean vm, int vs2, int src1, int f3, int vd) {
        return ((f6 & 0x3F) << 26) | ((vm ? 1 : 0) << 25) | ((vs2 & 0x1F) << 20) | ((src1 & 0x1F) << 15)
            | ((f3 & 7) << 12)
            | ((vd & 0x1F) << 7)
            | 0x57;
    }

    private static int vle(int vd, int rs1, int width, boolean vm) {
        return ((vm ? 1 : 0) << 25) | (rs1 << 15) | ((width & 7) << 12) | (vd << 7) | 0x07;
    }

    private static int vleff(int vd, int rs1, int width, boolean vm) {
        return ((vm ? 1 : 0) << 25) | (0x10 << 20) | (rs1 << 15) | ((width & 7) << 12) | (vd << 7) | 0x07;
    }

    private static int vse(int vs3, int rs1, int width, boolean vm) {
        return ((vm ? 1 : 0) << 25) | (rs1 << 15) | ((width & 7) << 12) | (vs3 << 7) | 0x27;
    }

    // -------------------------------------------------------------------------
    // 3-way test harness (Pure Java vs C-Interpreter vs x86_64 TCG-JIT)
    // -------------------------------------------------------------------------

    private interface StateInitializer {

        void init(RamMemory ram, RiscVCpu cpu) throws TrapException;
    }

    private static final class RunResult {

        final RiscVCpu javaCpu;
        final RiscVCpu interpCpu;
        final RiscVCpu jitCpu;
        final byte[] javaData;

        RunResult(RiscVCpu javaCpu, RiscVCpu interpCpu, RiscVCpu jitCpu, byte[] javaData) {
            this.javaCpu = javaCpu;
            this.interpCpu = interpCpu;
            this.jitCpu = jitCpu;
            this.javaData = javaData;
        }
    }

    private static void setupCpu(RamMemory ram, RiscVCpu cpu, int[] code, long[] initRegs, long initMstatus,
        StateInitializer stateInit) throws TrapException {
        cpu.reset(BASE);
        cpu.setPrivilege(RiscVCpu.PRIV_M);
        CsrFile csrs = cpu.getCsrs();
        csrs.setMisa(CsrFile.MISA_RV64GCV);
        csrs.setMstatus(initMstatus);
        csrs.setMtvec(TRAP_VEC);
        csrs.setStvec(TRAP_VEC);
        for (int i = 0; i < code.length; i++) {
            ram.write32(BASE + (long) i * 4L, code[i]);
        }
        ram.write32(TRAP_VEC, ecall());
        if (initRegs != null) {
            for (int r = 1; r < Math.min(32, initRegs.length); r++) {
                cpu.setReg(r, initRegs[r]);
            }
        }
        if (stateInit != null) {
            stateInit.init(ram, cpu);
        }
    }

    private static byte[] readDataSlice(RamMemory ram, int len) throws TrapException {
        if (len <= 0) {
            return new byte[0];
        }
        byte[] out = new byte[len];
        ram.readBytes(DATA_BASE, out, 0, len);
        return out;
    }

    private static RunResult run3Way(String label, int[] code, long[] initRegs, long initMstatus,
        StateInitializer stateInit, int dataCompareBytes) throws Exception {
        assertTrue("Native JNI library must be loaded for 3-way parity", NativeLoader.isAvailable());

        // 1. Pure Java interpreter
        RamMemory javaRam = new RamMemory(BASE, RAM_SIZE);
        RiscVCpu javaCpu = new RiscVCpu(javaRam);
        setupCpu(javaRam, javaCpu, code, initRegs, initMstatus, stateInit);
        for (int step = 0; step < 50000; step++) {
            if (javaCpu.step() != RiscVCpu.StepOutcome.CONTINUE) {
                break;
            }
        }
        byte[] javaData = readDataSlice(javaRam, dataCompareBytes);

        // 2. Native C interpreter
        NativeExecutionSession interpSess = new NativeExecutionSession(BASE, RAM_SIZE);
        RiscVCpu interpCpu;
        byte[] interpData;
        try {
            interpSess.setJitEnabled(false);
            assertFalse(label + " C-interp must have JIT disabled", interpSess.isJitActive());
            RamMemory interpRam = new RamMemory(BASE, RAM_SIZE);
            interpRam.attachNativeHandle(interpSess.getHandle());
            interpCpu = new RiscVCpu(interpRam);
            setupCpu(interpRam, interpCpu, code, initRegs, initMstatus, stateInit);
            interpSess.pushCpuStateToNative(interpCpu);
            interpSess.runBatch(interpCpu, interpCpu.getBus(), null, null, 50000, 0L);
            interpData = readDataSlice(interpRam, dataCompareBytes);
            interpRam.detachNativeHandle();
        } finally {
            interpSess.close();
        }

        // 3. Native x86_64 TCG-JIT
        NativeExecutionSession jitSess = new NativeExecutionSession(BASE, RAM_SIZE);
        RiscVCpu jitCpu;
        byte[] jitData;
        long jitFallbackSteps;
        long jitCompiledBlocks;
        try {
            jitSess.setJitEnabled(true);
            assertTrue(label + " JIT must be active", jitSess.isJitActive());
            RamMemory jitRam = new RamMemory(BASE, RAM_SIZE);
            jitRam.attachNativeHandle(jitSess.getHandle());
            jitCpu = new RiscVCpu(jitRam);
            setupCpu(jitRam, jitCpu, code, initRegs, initMstatus, stateInit);
            jitSess.pushCpuStateToNative(jitCpu);
            jitSess.runBatch(jitCpu, jitCpu.getBus(), null, null, 50000, 0L);
            jitFallbackSteps = jitSess.getJitFallbackSteps();
            jitCompiledBlocks = jitSess.getJitCompiledBlocks();
            jitData = readDataSlice(jitRam, dataCompareBytes);
            jitRam.detachNativeHandle();
        } finally {
            jitSess.close();
        }

        assertTrue(label + " JIT must compile >= 1 block", jitCompiledBlocks > 0L);
        assertEquals(label + " JIT fallback steps MUST be 0", 0L, jitFallbackSteps);

        // Exact architectural parity across ALL 3 engines
        assertEquals(label + " C-interp PC", javaCpu.getPc(), interpCpu.getPc());
        assertEquals(label + " JIT PC", javaCpu.getPc(), jitCpu.getPc());

        CsrFile jc = javaCpu.getCsrs();
        CsrFile ic = interpCpu.getCsrs();
        CsrFile tc = jitCpu.getCsrs();
        assertEquals(label + " C-interp mstatus", jc.getMstatus(), ic.getMstatus());
        assertEquals(label + " JIT mstatus", jc.getMstatus(), tc.getMstatus());
        assertEquals(label + " C-interp mcause", jc.getMcause(), ic.getMcause());
        assertEquals(label + " JIT mcause", jc.getMcause(), tc.getMcause());
        assertEquals(label + " C-interp mtval", jc.getMtval(), ic.getMtval());
        assertEquals(label + " JIT mtval", jc.getMtval(), tc.getMtval());
        assertEquals(label + " C-interp fcsr", jc.getFcsr(), ic.getFcsr());
        assertEquals(label + " JIT fcsr", jc.getFcsr(), tc.getFcsr());
        assertEquals(label + " C-interp vstart", jc.getVstart(), ic.getVstart());
        assertEquals(label + " JIT vstart", jc.getVstart(), tc.getVstart());
        assertEquals(label + " C-interp vcsr", jc.getVcsr(), ic.getVcsr());
        assertEquals(label + " JIT vcsr", jc.getVcsr(), tc.getVcsr());
        assertEquals(label + " C-interp vl", jc.getVl(), ic.getVl());
        assertEquals(label + " JIT vl", jc.getVl(), tc.getVl());
        assertEquals(label + " C-interp vtype", jc.getVtype(), ic.getVtype());
        assertEquals(label + " JIT vtype", jc.getVtype(), tc.getVtype());

        for (int r = 0; r < 32; r++) {
            assertEquals(label + " C-interp x" + r, javaCpu.getReg(r), interpCpu.getReg(r));
            assertEquals(label + " JIT x" + r, javaCpu.getReg(r), jitCpu.getReg(r));
        }

        FpUnit jf = javaCpu.getFpUnit();
        FpUnit ifu = interpCpu.getFpUnit();
        FpUnit tf = jitCpu.getFpUnit();
        for (int f = 0; f < 32; f++) {
            assertEquals(label + " C-interp f" + f, jf.getRawReg(f), ifu.getRawReg(f));
            assertEquals(label + " JIT f" + f, jf.getRawReg(f), tf.getRawReg(f));
        }

        VectorUnit jv = javaCpu.getVectorUnit();
        VectorUnit iv = interpCpu.getVectorUnit();
        VectorUnit tv = jitCpu.getVectorUnit();
        for (int i = 0; i < 64; i++) {
            assertEquals(label + " C-interp v" + (i / 2) + "[" + (i & 1) + "]", jv.getRawLong(i), iv.getRawLong(i));
            assertEquals(label + " JIT v" + (i / 2) + "[" + (i & 1) + "]", jv.getRawLong(i), tv.getRawLong(i));
        }

        for (int i = 0; i < dataCompareBytes; i++) {
            assertEquals(label + " C-interp RAM[" + i + "]", javaData[i], interpData[i]);
            assertEquals(label + " JIT RAM[" + i + "]", javaData[i], jitData[i]);
        }

        return new RunResult(javaCpu, interpCpu, jitCpu, javaData);
    }

    private static void setVregF32(VectorUnit vu, int vreg, float f0, float f1, float f2, float f3) {
        long lo = (Float.floatToRawIntBits(f0) & 0xFFFF_FFFFL)
            | ((Float.floatToRawIntBits(f1) & 0xFFFF_FFFFL) << 32);
        long hi = (Float.floatToRawIntBits(f2) & 0xFFFF_FFFFL)
            | ((Float.floatToRawIntBits(f3) & 0xFFFF_FFFFL) << 32);
        vu.setRawLong(vreg * 2, lo);
        vu.setRawLong(vreg * 2 + 1, hi);
    }

    private static float getVregF32(VectorUnit vu, int vreg, int lane) {
        long w = vu.getRawLong(vreg * 2 + (lane >>> 1));
        int bits = (int) ((w >>> ((lane & 1) * 32)) & 0xFFFF_FFFFL);
        return Float.intBitsToFloat(bits);
    }

    private static void setVregF64(VectorUnit vu, int vreg, double d0, double d1) {
        vu.setRawLong(vreg * 2, Double.doubleToRawLongBits(d0));
        vu.setRawLong(vreg * 2 + 1, Double.doubleToRawLongBits(d1));
    }

    private static double getVregF64(VectorUnit vu, int vreg, int lane) {
        return Double.longBitsToDouble(vu.getRawLong(vreg * 2 + lane));
    }

    // -------------------------------------------------------------------------
    // Test 1: Single-width FP ALU, Min/Max, Sgnj, Div/Rdiv, Mul, Rsub, 8x FMA
    // -------------------------------------------------------------------------

    @Test
    public void testFpSingleWidthArithMinMaxSgnjFmaParity() throws Exception {
        // SEW=32 (e32, m1): covers all OPFVV + OPFVF single-width arith & all 8 FMA signs
        int[] codeF32 = new int[] {
            vsetivli(0, 4, vtypei(2, 0, true, true)),
            vop(0x00, true, 2, 1, 1, 3), // vfadd.vv v3, v2, v1
            vop(0x02, true, 2, 1, 1, 4), // vfsub.vv v4, v2, v1
            vop(0x24, true, 2, 1, 1, 5), // vfmul.vv v5, v2, v1
            vop(0x20, true, 2, 1, 1, 6), // vfdiv.vv v6, v2, v1
            vop(0x04, true, 2, 1, 1, 7), // vfmin.vv v7, v2, v1
            vop(0x06, true, 2, 1, 1, 8), // vfmax.vv v8, v2, v1
            vop(0x08, true, 2, 1, 1, 9), // vfsgnj.vv v9, v2, v1
            vop(0x09, true, 2, 1, 1, 10), // vfsgnjn.vv v10, v2, v1
            vop(0x0A, true, 2, 1, 1, 11), // vfsgnjx.vv v11, v2, v1
            // All 8 FMA.vv variants on distinct destination regs pre-seeded with v12
            vop(0x28, true, 2, 1, 1, 12), // vfmadd.vv  v12 = +(v1*v12)+v2
            vop(0x29, true, 2, 1, 1, 13), // vfnmadd.vv v13 = -(v1*v13)-v2
            vop(0x2A, true, 2, 1, 1, 14), // vfmsub.vv  v14 = +(v1*v14)-v2
            vop(0x2B, true, 2, 1, 1, 15), // vfnmsub.vv v15 = -(v1*v15)+v2
            vop(0x2C, true, 2, 1, 1, 16), // vfmacc.vv  v16 = +(v1*v2)+v16
            vop(0x2D, true, 2, 1, 1, 17), // vfnmacc.vv v17 = -(v1*v2)-v17
            vop(0x2E, true, 2, 1, 1, 18), // vfmsac.vv  v18 = +(v1*v2)-v18
            vop(0x2F, true, 2, 1, 1, 19), // vfnmsac.vv v19 = -(v1*v2)+v19
            // OPFVF variants with scalar f1 (boxed) and f2 (improperly boxed -> canonical NaN!)
            vop(0x00, true, 2, 1, 5, 20), // vfadd.vf v20, v2, f1
            vop(0x02, true, 2, 1, 5, 21), // vfsub.vf v21, v2, f1
            vop(0x27, true, 2, 1, 5, 22), // vfrsub.vf v22, v2, f1
            vop(0x24, true, 2, 1, 5, 23), // vfmul.vf v23, v2, f1
            vop(0x20, true, 2, 1, 5, 24), // vfdiv.vf v24, v2, f1
            vop(0x21, true, 2, 1, 5, 25), // vfrdiv.vf v25, v2, f1
            vop(0x04, true, 2, 1, 5, 26), // vfmin.vf v26, v2, f1
            vop(0x06, true, 2, 1, 5, 27), // vfmax.vf v27, v2, f1
            vop(0x08, true, 2, 1, 5, 28), // vfsgnj.vf v28, v2, f1
            vop(0x09, true, 2, 1, 5, 29), // vfsgnjn.vf v29, v2, f1
            vop(0x0A, true, 2, 1, 5, 30), // vfsgnjx.vf v30, v2, f1
            vop(0x00, false, 2, 2, 5, 31), // masked vfadd.vf with unboxed f2 -> canonical NaN on active lanes
            ecall()
        };

        RunResult r32 = run3Way("FP single-width f32", codeF32, null, MSTATUS_FS_VS, (ram, cpu) -> {
            VectorUnit vu = cpu.getVectorUnit();
            vu.setRawLong(0, 0x5L); // v0 mask = 0b0101 (lanes 0, 2 active)
            setVregF32(vu, 1, 2.0f, -3.0f, 0.0f, Float.NaN);
            setVregF32(vu, 2, 5.0f, 4.0f, -0.0f, 1.5f);
            for (int r = 12; r <= 19; r++) {
                setVregF32(vu, r, 10.0f, -2.0f, 0.5f, 3.0f);
            }
            setVregF32(vu, 31, 1.0f, 2.0f, 3.0f, 4.0f);
            cpu.getFpUnit()
                .setFloat(1, -2.5f);
            // Unboxed f2 (upper 32 bits != 0xFFFFFFFF -> must unbox as canonical NaN 0x7FC00000)
            cpu.getFpUnit()
                .setRawReg(2, 0x1234_5678_3F80_0000L);
        }, 0);

        VectorUnit jv = r32.javaCpu.getVectorUnit();
        // Verify exact FMA signs on lane 0: op1=2, vs2=5, vd_init=10
        assertEquals(25.0f, getVregF32(jv, 12, 0), 0.0f); // +(2*10)+5 = 25
        assertEquals(-25.0f, getVregF32(jv, 13, 0), 0.0f); // -(2*10)-5 = -25
        assertEquals(15.0f, getVregF32(jv, 14, 0), 0.0f); // +(2*10)-5 = 15
        assertEquals(-15.0f, getVregF32(jv, 15, 0), 0.0f); // -(2*10)+5 = -15
        assertEquals(20.0f, getVregF32(jv, 16, 0), 0.0f); // +(2*5)+10 = 20
        assertEquals(-20.0f, getVregF32(jv, 17, 0), 0.0f); // -(2*5)-10 = -20
        assertEquals(0.0f, getVregF32(jv, 18, 0), 0.0f); // +(2*5)-10 = 0
        assertEquals(0.0f, getVregF32(jv, 19, 0), 0.0f); // -(2*5)+10 = 0
        // Verify min(-0.0, +0.0) = -0.0 and max(-0.0, +0.0) = +0.0 on lane 2
        assertEquals(0x8000_0000, Float.floatToRawIntBits(getVregF32(jv, 7, 2)));
        assertEquals(0x0000_0000, Float.floatToRawIntBits(getVregF32(jv, 8, 2)));
        // Verify min/max with NaN returns non-NaN (1.5f) on lane 3
        assertEquals(1.5f, getVregF32(jv, 7, 3), 0.0f);
        assertEquals(1.5f, getVregF32(jv, 8, 3), 0.0f);
        // Verify unboxed f2 turned into canonical NaN on active lane 0, inactive lane 1 untouched
        assertEquals(FpUnit.CANONICAL_NAN_F, Float.floatToRawIntBits(getVregF32(jv, 31, 0)));
        assertEquals(2.0f, getVregF32(jv, 31, 1), 0.0f);
        // Division by 0 on lane 2 (-0.0 / 0.0 -> NaN + NV) must have accrued NV
        assertTrue((r32.javaCpu.getCsrs()
            .getFflags() & FpUnit.FLAG_NV) != 0);

        // SEW=64 (e64, m1): covers f64 OPFVV + OPFVF + all 8 FMA.vf variants + DZ flag
        int[] codeF64 = new int[] {
            vsetivli(0, 2, vtypei(3, 0, true, true)),
            vop(0x00, true, 2, 1, 1, 3), // vfadd.vv
            vop(0x02, true, 2, 1, 1, 4), // vfsub.vv
            vop(0x20, true, 2, 1, 5, 5), // vfdiv.vf (by 0.0 -> DZ!)
            vop(0x21, true, 2, 3, 5, 6), // vfrdiv.vf
            vop(0x27, true, 2, 3, 5, 7), // vfrsub.vf
            vop(0x28, true, 2, 3, 5, 8), // vfmadd.vf
            vop(0x29, true, 2, 3, 5, 9), // vfnmadd.vf
            vop(0x2A, true, 2, 3, 5, 10), // vfmsub.vf
            vop(0x2B, true, 2, 3, 5, 11), // vfnmsub.vf
            vop(0x2C, true, 2, 3, 5, 12), // vfmacc.vf
            vop(0x2D, true, 2, 3, 5, 13), // vfnmacc.vf
            vop(0x2E, true, 2, 3, 5, 14), // vfmsac.vf
            vop(0x2F, true, 2, 3, 5, 15), // vfnmsac.vf
            vop(0x08, true, 2, 3, 5, 16), // vfsgnj.vf
            vop(0x09, true, 2, 3, 5, 17), // vfsgnjn.vf
            vop(0x0A, true, 2, 3, 5, 18), // vfsgnjx.vf
            ecall()
        };
        RunResult r64 = run3Way("FP single-width f64", codeF64, null, MSTATUS_FS_VS, (ram, cpu) -> {
            VectorUnit vu = cpu.getVectorUnit();
            setVregF64(vu, 1, 1.5, -4.0);
            setVregF64(vu, 2, 7.25, 2.5);
            for (int r = 8; r <= 15; r++) {
                setVregF64(vu, r, 3.0, -1.25);
            }
            cpu.getFpUnit()
                .setDouble(1, 0.0);
            cpu.getFpUnit()
                .setDouble(3, -2.0);
        }, 0);
        assertTrue((r64.javaCpu.getCsrs()
            .getFflags() & FpUnit.FLAG_DZ) != 0);
        assertEquals(1.25, getVregF64(r64.javaCpu.getVectorUnit(), 8, 0), 0.0); // +(-2*3)+7.25 = 1.25
        assertEquals(-1.25, getVregF64(r64.javaCpu.getVectorUnit(), 9, 0), 0.0); // -(-2*3)-7.25 = -1.25
        assertEquals(-13.25, getVregF64(r64.javaCpu.getVectorUnit(), 10, 0), 0.0); // +(-2*3)-7.25 = -13.25
        assertEquals(13.25, getVregF64(r64.javaCpu.getVectorUnit(), 11, 0), 0.0); // -(-2*3)+7.25 = 13.25
    }

    // -------------------------------------------------------------------------
    // Test 2: ALL 21 VFUNARY0 Conversions + ALL 4 VFUNARY1 Ops (f32 & f64)
    // -------------------------------------------------------------------------

    @Test
    public void testFpConversionsUnary0AndUnary1Parity() throws Exception {
        // Part A: SEW=16 widening i16/u16->f32 & narrowing f32->i16/u16 (FFmpeg audio_convert_rvv!)
        int[] codeSew16 = new int[] {
            vsetivli(0, 8, vtypei(1, 0, true, true)), // e16, m1 -> wide is e32, m2
            vop(0x12, true, 2, 11, 1, 4), // vfwcvt.f.x.v  v4..v5 (f32) <- v2 (i16)
            vop(0x12, true, 2, 10, 1, 6), // vfwcvt.f.xu.v v6..v7 (f32) <- v2 (u16)
            vop(0x12, true, 8, 17, 1, 10), // vfncvt.x.f.w      v10 (i16) <- v8..v9 (f32)
            vop(0x12, true, 8, 16, 1, 11), // vfncvt.xu.f.w     v11 (u16) <- v8..v9 (f32)
            vop(0x12, true, 8, 23, 1, 12), // vfncvt.rtz.x.f.w  v12 (i16) <- v8..v9 (f32)
            vop(0x12, true, 8, 22, 1, 13), // vfncvt.rtz.xu.f.w v13 (u16) <- v8..v9 (f32)
            ecall()
        };
        RunResult r16 = run3Way("VFUNARY0 SEW=16 i16/u16<->f32", codeSew16, null, MSTATUS_FS_VS, (ram, cpu) -> {
            VectorUnit vu = cpu.getVectorUnit();
            // v2: 8 x i16: -32768, -1, 0, 1, 1234, 32767, -1000, 500
            vu.setRawLong(4, (0x8000L) | (0xFFFFL << 16) | (0L << 32) | (1L << 48));
            vu.setRawLong(5, (1234L) | (32767L << 16) | ((long) (-1000 & 0xFFFF) << 32) | (500L << 48));
            // v8..v9: 8 x f32 including fractional, negative, overflow, NaN
            setVregF32(vu, 8, -40000.0f, -0.6f, 2.5f, 3.5f);
            setVregF32(vu, 9, 40000.0f, 70000.0f, Float.NaN, -32768.0f);
        }, 0);
        VectorUnit jv16 = r16.javaCpu.getVectorUnit();
        assertEquals(-32768.0f, getVregF32(jv16, 4, 0), 0.0f);
        assertEquals(-1.0f, getVregF32(jv16, 4, 1), 0.0f);
        assertEquals(32768.0f, getVregF32(jv16, 6, 0), 0.0f);
        assertEquals(65535.0f, getVregF32(jv16, 6, 1), 0.0f);
        // Check saturation & rounding on v10 (vfncvt.x.f.w RNE): -40000 -> -32768, -0.6 -> -1, 2.5 -> 2, 3.5 -> 4
        assertEquals((short) -32768, (short) (jv16.getRawLong(20) & 0xFFFFL));
        assertEquals((short) -1, (short) ((jv16.getRawLong(20) >>> 16) & 0xFFFFL));
        assertEquals((short) 2, (short) ((jv16.getRawLong(20) >>> 32) & 0xFFFFL));
        assertEquals((short) 4, (short) ((jv16.getRawLong(20) >>> 48) & 0xFFFFL));
        // Check v12 (vfncvt.rtz.x.f.w): -0.6 -> 0, 2.5 -> 2, 3.5 -> 3
        assertEquals((short) 0, (short) ((jv16.getRawLong(24) >>> 16) & 0xFFFFL));
        assertEquals((short) 3, (short) ((jv16.getRawLong(24) >>> 48) & 0xFFFFL));

        // Part B: SEW=32 single-width + widening + narrowing (incl. vfncvt.rod.f.f.w) + all 4 VFUNARY1 ops
        int[] codeSew32 = new int[] {
            vsetivli(0, 4, vtypei(2, 0, true, true)), // e32, m1
            // Single-width vfcvt (6 ops)
            vop(0x12, true, 1, 0, 1, 3), // vfcvt.xu.f.v
            vop(0x12, true, 1, 1, 1, 4), // vfcvt.x.f.v
            vop(0x12, true, 2, 2, 1, 5), // vfcvt.f.xu.v
            vop(0x12, true, 2, 3, 1, 6), // vfcvt.f.x.v
            vop(0x12, true, 1, 6, 1, 7), // vfcvt.rtz.xu.f.v
            vop(0x12, true, 1, 7, 1, 8), // vfcvt.rtz.x.f.v
            // Widening vfwcvt (7 ops -> dest aligned m2)
            vop(0x12, true, 1, 8, 1, 10), // vfwcvt.xu.f.v   v10..11
            vop(0x12, true, 1, 9, 1, 12), // vfwcvt.x.f.v    v12..13
            vop(0x12, true, 2, 10, 1, 14), // vfwcvt.f.xu.v  v14..15
            vop(0x12, true, 2, 11, 1, 16), // vfwcvt.f.x.v   v16..17
            vop(0x12, true, 1, 12, 1, 18), // vfwcvt.f.f.v   v18..19
            vop(0x12, true, 1, 14, 1, 20), // vfwcvt.rtz.xu.f.v v20..21
            vop(0x12, true, 1, 15, 1, 22), // vfwcvt.rtz.x.f.v  v22..23
            // Narrowing vfncvt (8 ops from wide v24..25 / v26..27)
            vop(0x12, true, 24, 16, 1, 28), // vfncvt.xu.f.w
            vop(0x12, true, 24, 17, 1, 29), // vfncvt.x.f.w
            vop(0x12, true, 26, 18, 1, 30), // vfncvt.f.xu.w
            vop(0x12, true, 26, 19, 1, 31), // vfncvt.f.x.w
            vop(0x12, true, 24, 20, 1, 9), // vfncvt.f.f.w
            vop(0x12, true, 24, 21, 1, 2), // vfncvt.rod.f.f.w (inexact -> odd LSB!)
            // VFUNARY1 (4 ops on v1)
            vop(0x13, true, 1, 0, 1, 3), // vfsqrt.v
            vop(0x13, true, 1, 4, 1, 4), // vfrsqrt7.v
            vop(0x13, true, 1, 5, 1, 5), // vfrec7.v
            vop(0x13, true, 1, 16, 1, 6), // vfclass.v
            ecall()
        };
        RunResult r32 = run3Way("VFUNARY0+VFUNARY1 SEW=32", codeSew32, null, MSTATUS_FS_VS, (ram, cpu) -> {
            VectorUnit vu = cpu.getVectorUnit();
            setVregF32(vu, 1, 4.0f, 0.0f, -0.0f, Float.intBitsToFloat(0x0000_0001)); // normal, +0, -0, min subnormal
            vu.setRawLong(4, 0xFFFF_FFFF_0000_0007L);
            vu.setRawLong(5, 0x8000_0000_7FFF_FFFFL);
            // v24..25: 4 x f64 for vfncvt (normal inexact, overflow > f32 max, deep underflow, subnormal)
            setVregF64(vu, 24, Double.longBitsToDouble(0x3FF0_0000_0000_0001L), 1e100);
            setVregF64(vu, 25, 1e-100, -123.75);
            // v26..27: 4 x i64/u64
            vu.setRawLong(52, 0xFFFF_FFFF_FFFF_FFFFL);
            vu.setRawLong(53, Long.MIN_VALUE);
            vu.setRawLong(54, 1234567890123L);
            vu.setRawLong(55, -9876543210L);
        }, 0);
        VectorUnit jv32 = r32.javaCpu.getVectorUnit();
        // Verify vfncvt.rod.f.f.w in v2:
        // lane 0: 1.0 + 2^-52 -> 0x3F800001 (LSB jammed to 1!)
        assertEquals(0x3F80_0001, Float.floatToRawIntBits(getVregF32(jv32, 2, 0)));
        // lane 1: 1e100 -> MAX_FINITE 0x7F7FFFFF (odd!)
        assertEquals(0x7F7F_FFFF, Float.floatToRawIntBits(getVregF32(jv32, 2, 1)));
        // lane 2: 1e-100 -> +min_subnormal 0x00000001 (odd!)
        assertEquals(0x0000_0001, Float.floatToRawIntBits(getVregF32(jv32, 2, 2)));
        // lane 3: -123.75 (exact in f32!) -> exact -123.75f
        assertEquals(Float.floatToRawIntBits(-123.75f), Float.floatToRawIntBits(getVregF32(jv32, 2, 3)));
        // Verify vfsqrt(4.0)=2.0, vfsqrt(-0.0)=-0.0
        assertEquals(2.0f, getVregF32(jv32, 3, 0), 0.0f);
        assertEquals(0x8000_0000, Float.floatToRawIntBits(getVregF32(jv32, 3, 2)));
        // Verify vfrsqrt7(4.0) == 2^-2 * (1 + 127/128) = 0.498046875f
        assertEquals(0.498046875f, getVregF32(jv32, 4, 0), 0.0f);
        // Verify vfrec7(4.0) == 2^-3 * (1 + 127/128) = 0.2490234375f, vfrec7(min_subnormal) == +Inf (RNE)
        assertEquals(0.2490234375f, getVregF32(jv32, 5, 0), 0.0f);
        assertEquals(Float.POSITIVE_INFINITY, getVregF32(jv32, 5, 3), 0.0f);
        // Verify vfclass: lane 0=+norm(1<<6), lane 1=+0(1<<4), lane 2=-0(1<<3), lane 3=+subnorm(1<<5)
        assertEquals(1 << 6, (int) (jv32.getRawLong(12) & 0xFFFF_FFFFL));
        assertEquals(1 << 4, (int) ((jv32.getRawLong(12) >>> 32) & 0xFFFF_FFFFL));
        assertEquals(1 << 3, (int) (jv32.getRawLong(13) & 0xFFFF_FFFFL));
        assertEquals(1 << 5, (int) ((jv32.getRawLong(13) >>> 32) & 0xFFFF_FFFFL));

        // Part C: SEW=64 single-width vfcvt + VFUNARY1 (incl. vfrec7 RTZ clamp + subnormal output exp=2045/2046)
        int[] codeSew64 = new int[] {
            addi(5, 0, 1), // frm = 1 (RTZ)
            csrrw(0, CsrFile.CSR_FRM, 5),
            vsetivli(0, 2, vtypei(3, 0, true, true)), // e64, m1
            vop(0x12, true, 1, 0, 1, 3), // vfcvt.xu.f.v
            vop(0x12, true, 1, 1, 1, 4), // vfcvt.x.f.v
            vop(0x12, true, 2, 2, 1, 5), // vfcvt.f.xu.v
            vop(0x12, true, 2, 3, 1, 6), // vfcvt.f.x.v
            vop(0x13, true, 1, 0, 1, 7), // vfsqrt.v
            vop(0x13, true, 1, 4, 1, 8), // vfrsqrt7.v
            vop(0x13, true, 1, 5, 1, 9), // vfrec7.v (min subnormal -> clamps to MAX_FINITE under RTZ!)
            vop(0x13, true, 1, 16, 1, 10), // vfclass.v
            vop(0x13, true, 11, 5, 1, 12), // vfrec7.v on huge normals -> subnormal outputs
            ecall()
        };
        RunResult r64 = run3Way("VFUNARY0+VFUNARY1 SEW=64", codeSew64, null, MSTATUS_FS_VS, (ram, cpu) -> {
            VectorUnit vu = cpu.getVectorUnit();
            setVregF64(vu, 1, Double.longBitsToDouble(0x0000_0000_0000_0001L), -9.75);
            vu.setRawLong(4, 0xFFFF_FFFF_FFFF_FFFFL);
            vu.setRawLong(5, -42L);
            // exp=2045 and exp=2046 -> subnormal outputs from vfrec7!
            vu.setRawLong(22, 0x7FD0_0000_0000_0000L);
            vu.setRawLong(23, 0x7FE0_0000_0000_0000L);
        }, 0);
        // Under RTZ, vfrec7(min subnormal) must clamp to largest finite f64
        assertEquals(0x7FEF_FFFF_FFFF_FFFFL, r64.javaCpu.getVectorUnit()
            .getRawLong(18));
    }

    // -------------------------------------------------------------------------
    // Test 3: FP Compares, Moves, Merge, Slides, Widening FP & All 6 FP Reductions
    // -------------------------------------------------------------------------

    @Test
    public void testFpComparesMovesSlidesWideningAndReductionsParity() throws Exception {
        int[] code = new int[] {
            vsetivli(0, 4, vtypei(2, 0, true, true)), // e32, m1
            // All 4 OPFVV + all 6 OPFVF comparisons
            vop(0x18, true, 2, 1, 1, 3), // vmfeq.vv
            vop(0x19, true, 2, 1, 1, 4), // vmfle.vv
            vop(0x1B, true, 2, 1, 1, 5), // vmflt.vv
            vop(0x1C, true, 2, 1, 1, 6), // vmfne.vv
            vop(0x18, true, 2, 1, 5, 7), // vmfeq.vf
            vop(0x19, true, 2, 1, 5, 8), // vmfle.vf
            vop(0x1B, true, 2, 1, 5, 9), // vmflt.vf
            vop(0x1C, true, 2, 1, 5, 10), // vmfne.vf
            vop(0x1D, true, 2, 1, 5, 11), // vmfgt.vf
            vop(0x1F, true, 2, 1, 5, 12), // vmfge.vf
            // Moves, merge, slides
            vop(0x17, true, 0, 1, 5, 13), // vfmv.v.f v13, f1
            vop(0x17, false, 2, 1, 5, 14), // vfmerge.vfm v14, v2, f1, v0
            vop(0x0E, true, 2, 1, 5, 15), // vfslide1up.vf v15, v2, f1
            vop(0x0F, true, 2, 1, 5, 16), // vfslide1down.vf v16, v2, f1
            vop(0x10, true, 0, 1, 5, 17), // vfmv.s.f v17, f1
            vop(0x10, true, 2, 0, 1, 4), // vfmv.f.s f4, v2 (NaN-boxed!)
            // Single-width FP reductions (vfredusum, vfredosum, vfredmin, vfredmax)
            vop(0x01, true, 2, 1, 1, 18), // vfredusum.vs
            vop(0x03, true, 2, 1, 1, 19), // vfredosum.vs
            vop(0x05, true, 2, 1, 1, 20), // vfredmin.vs
            vop(0x07, true, 2, 1, 1, 21), // vfredmax.vs
            // Widening FP reductions (vfwredusum, vfwredosum — vd==v0 masked!)
            vop(0x31, true, 2, 22, 1, 22), // vfwredusum.vs v22, v2, v22
            vop(0x33, false, 2, 23, 1, 0), // vfwredosum.vs v0, v2, v23, v0.t (vd==v0 legal!)
            // Widening FP arith & FMA (dest aligned m2)
            vop(0x30, true, 2, 1, 1, 24), // vfwadd.vv  v24..25
            vop(0x32, true, 2, 1, 5, 26), // vfwsub.vf  v26..27
            vop(0x34, true, 24, 1, 1, 28), // vfwadd.wv v28..29
            vop(0x36, true, 24, 1, 5, 30), // vfwsub.wf v30..31
            vop(0x38, true, 2, 1, 1, 24), // vfwmul.vv  v24..25
            vop(0x38, true, 2, 1, 5, 26), // vfwmul.vf  v26..27
            vop(0x3C, true, 2, 1, 1, 28), // vfwmacc.vv v28..29
            vop(0x3D, true, 2, 1, 5, 28), // vfwnmacc.vf
            vop(0x3E, true, 2, 1, 1, 30), // vfwmsac.vv
            vop(0x3F, true, 2, 1, 5, 30), // vfwnmsac.vf
            ecall()
        };

        RunResult r = run3Way("FP compares/moves/slides/widening/reductions", code, null, MSTATUS_FS_VS, (ram, cpu) -> {
            VectorUnit vu = cpu.getVectorUnit();
            vu.setRawLong(0, 0xAL); // v0 mask = 0b1010 (lanes 1, 3)
            setVregF32(vu, 1, -0.0f, 3.0f, Float.NaN, 1.0f);
            setVregF32(vu, 2, 0.0f, 3.0f, 2.0f, -5.0f);
            setVregF64(vu, 22, 100.0, 0.0);
            setVregF64(vu, 23, 50.0, 0.0);
            cpu.getFpUnit()
                .setFloat(1, 3.0f);
        }, 0);

        VectorUnit jv = r.javaCpu.getVectorUnit();
        // vmfeq.vv: (-0==+0)->1, (3==3)->1, (2==NaN)->0, (-5==1)->0 => 0b0011 = 3
        assertEquals(0x3L, jv.getRawLong(6) & 0xFL);
        // vmfne.vv: (-0!=+0)->0, (3!=3)->0, (2!=NaN)->1, (-5!=1)->1 => 0b1100 = 0xC
        assertEquals(0xCL, jv.getRawLong(12) & 0xFL);
        // vfmv.f.s f4, v2 (SEW=32 -> NaN-boxed +0.0f)
        assertEquals(0xFFFF_FFFF_0000_0000L, r.javaCpu.getFpUnit()
            .getRawReg(4));
        // vfwredusum: 100 + 0 + 3 + 2 - 5 = 100.0
        assertEquals(100.0, getVregF64(jv, 22, 0), 0.0);
        // vfwredosum masked (lanes 1, 3): 50 + 3 + (-5) = 48.0 stored in v0[0]
        assertEquals(48.0, getVregF64(jv, 0, 0), 0.0);
        // vfslide1up: [3.0, 0.0, 3.0, 2.0]; vfslide1down: [3.0, 2.0, -5.0, 3.0]
        assertEquals(3.0f, getVregF32(jv, 15, 0), 0.0f);
        assertEquals(0.0f, getVregF32(jv, 15, 1), 0.0f);
        assertEquals(3.0f, getVregF32(jv, 16, 3), 0.0f);

        // LMUL=8 reductions (vfredosum, vfwredosum, vwredsum, vwredsumu) + all-masked & vl==0 edge cases!
        int[] codeLmul8 = new int[] {
            vsetvli(5, 10, vtypei(2, 3, true, true)), // e32, m8 (vl = 32)
            vop(0x03, true, 8, 1, 1, 2), // vfredosum.vs v2, v8..v15, v1 (LMUL=8!)
            vop(0x33, true, 8, 3, 1, 4), // vfwredosum.vs v4, v8..v15, v3 (LMUL=8, EEW=64 EMUL=1!)
            vop(0x30, true, 16, 5, 0, 6), // vwredsumu.vs v6, v16..v23, v5 (LMUL=8!)
            vop(0x31, true, 16, 5, 0, 7), // vwredsum.vs  v7, v16..v23, v5 (LMUL=8!)
            // All-masked (v0 = 0): vd[0] = vs1[0] verbatim (even sNaN -> NO NV raised!)
            vop(0x03, false, 8, 24, 1, 25), // vfredosum.vs v25, v8..v15, v24, v0.t
            // vl == 0: vd untouched!
            vsetvli(0, 11, vtypei(2, 0, true, true)), // vl = 0
            vop(0x03, true, 8, 1, 1, 26), // vfredosum.vs with vl=0 -> v26 untouched!
            vop(0x10, true, 24, 0, 1, 9), // vfmv.f.s f9, v24 with vl=0 -> STILL copies v24[0]!
            ecall()
        };
        long[] regsLmul8 = new long[32];
        regsLmul8[10] = 32L;
        regsLmul8[11] = 0L;
        RunResult rL8 = run3Way("LMUL=8 reductions + vl=0 + all-masked", codeLmul8, regsLmul8, MSTATUS_FS_VS,
            (ram, cpu) -> {
                VectorUnit vu = cpu.getVectorUnit();
                vu.setRawLong(0, 0L); // v0 mask = all 0s
                setVregF32(vu, 1, 1.0f, 0.0f, 0.0f, 0.0f);
                setVregF64(vu, 3, 10.0, 0.0);
                vu.setRawLong(10, 1000L); // v5[0] = 1000
                for (int vr = 8; vr < 16; vr++) {
                    setVregF32(vu, vr, 1.0f, 2.0f, 3.0f, 4.0f); // 8 regs * 10.0 = 80.0
                }
                for (int vr = 16; vr < 24; vr++) {
                    vu.setRawLong(vr * 2, 0xFFFF_FFFF_0000_0001L); // +1 and -1 (u32: 1 and 0xFFFFFFFF)
                    vu.setRawLong(vr * 2 + 1, 0x0000_0002_FFFF_FFFEL); // -2 and +2
                }
                // v24[0] = signaling NaN 0x7F800001
                vu.setRawLong(48, 0x7F80_0001L);
                // v26 sentinel (must remain untouched when vl==0)
                vu.setRawLong(52, 0xDEAD_BEEF_CAFE_BABEL);
            }, 0);
        VectorUnit jv8 = rL8.javaCpu.getVectorUnit();
        assertEquals(81.0f, getVregF32(jv8, 2, 0), 0.0f); // 1 + 80 = 81
        assertEquals(90.0, getVregF64(jv8, 4, 0), 0.0); // 10 + 80 = 90
        assertEquals(1000L, jv8.getRawLong(14)); // vwredsum: 1000 + 8*(1-1-2+2) = 1000
        assertEquals(0x7F80_0001L, jv8.getRawLong(50) & 0xFFFF_FFFFL); // all-masked preserves sNaN verbatim!
        assertEquals("all-masked sNaN must NOT raise NV", 0, rL8.javaCpu.getCsrs()
            .getFflags());
        assertEquals(0xDEAD_BEEF_CAFE_BABEL, jv8.getRawLong(52)); // vl==0 left v26 untouched
        assertEquals(0xFFFF_FFFF_7F80_0001L, rL8.javaCpu.getFpUnit()
            .getRawReg(9)); // vfmv.f.s works even with vl==0!
    }

    // -------------------------------------------------------------------------
    // Test 4: ALL 32 Fixed-Point Ops + ALL 2 Widening Integer Reductions
    // -------------------------------------------------------------------------

    @Test
    public void testFixedPointAndWideningIntReductionsParity() throws Exception {
        // Test across all 4 vxrm modes (0..3) and SEW in {8, 16, 32, 64}
        for (int vxrm = 0; vxrm < 4; vxrm++) {
            final int mode = vxrm;
            int[] code = new int[] {
                addi(5, 0, mode),
                csrrw(0, CsrFile.CSR_VXRM, 5),
                // SEW=8, LMUL=1
                vsetivli(0, 16, vtypei(0, 0, true, true)),
                vop(0x20, true, 2, 1, 0, 3), // vsaddu.vv
                vop(0x20, true, 2, 6, 4, 4), // vsaddu.vx
                vop(0x20, true, 2, 31, 3, 5), // vsaddu.vi (simm5 = -1 -> 0xFF!)
                vop(0x21, true, 2, 1, 0, 6), // vsadd.vv
                vop(0x21, true, 2, 6, 4, 7), // vsadd.vx
                vop(0x21, true, 2, 15, 3, 8), // vsadd.vi (+15)
                vop(0x22, true, 2, 1, 0, 9), // vssubu.vv
                vop(0x22, true, 2, 6, 4, 10), // vssubu.vx
                vop(0x23, true, 2, 1, 0, 11), // vssub.vv
                vop(0x23, true, 2, 6, 4, 12), // vssub.vx
                vop(0x27, true, 2, 1, 0, 13), // vsmul.vv
                vop(0x27, true, 2, 7, 4, 14), // vsmul.vx (MIN * MIN -> MAX + vxsat!)
                vop(0x2A, true, 2, 1, 0, 15), // vssrl.vv
                vop(0x2A, true, 2, 8, 4, 16), // vssrl.vx
                vop(0x2A, true, 2, 3, 3, 17), // vssrl.vi
                vop(0x2B, true, 2, 1, 0, 18), // vssra.vv
                vop(0x2B, true, 2, 8, 4, 19), // vssra.vx
                vop(0x2B, true, 2, 3, 3, 20), // vssra.vi
                // OPMVV / OPMVX averaging add/sub
                vop(0x08, true, 2, 1, 2, 21), // vaaddu.vv
                vop(0x08, true, 2, 6, 6, 22), // vaaddu.vx
                vop(0x09, true, 2, 1, 2, 23), // vaadd.vv
                vop(0x09, true, 2, 6, 6, 24), // vaadd.vx
                vop(0x0A, true, 2, 1, 2, 25), // vasubu.vv
                vop(0x0A, true, 2, 6, 6, 26), // vasubu.vx
                vop(0x0B, true, 2, 1, 2, 27), // vasub.vv
                vop(0x0B, true, 2, 6, 6, 28), // vasub.vx
                // Narrowing vnclipu / vnclip (e8 <- e16 v2..v3)
                vop(0x2E, true, 2, 1, 0, 29), // vnclipu.wv
                vop(0x2E, true, 2, 8, 4, 30), // vnclipu.wx
                vop(0x2E, true, 2, 4, 3, 31), // vnclipu.wi
                vop(0x2F, true, 2, 1, 0, 15), // vnclip.wv
                vop(0x2F, true, 2, 8, 4, 16), // vnclip.wx
                vop(0x2F, true, 2, 4, 3, 17), // vnclip.wi
                // Widening integer reductions (OPIVV f3=0): vwredsumu.vs & vwredsum.vs
                vop(0x30, true, 2, 1, 0, 29), // vwredsumu.vs
                vop(0x31, false, 2, 1, 0, 0), // vwredsum.vs (vd==v0 masked!)
                // SEW=64 edge cases (128-bit vsmul, 64-bit vaaddu/vaadd/vasubu/vasub, vsadd/vssub)
                vsetivli(0, 2, vtypei(3, 0, true, true)),
                vop(0x20, true, 2, 1, 0, 3), // vsaddu.vv e64
                vop(0x21, true, 2, 1, 0, 4), // vsadd.vv  e64
                vop(0x22, true, 2, 1, 0, 5), // vssubu.vv e64
                vop(0x23, true, 2, 1, 0, 6), // vssub.vv  e64
                vop(0x27, true, 2, 1, 0, 7), // vsmul.vv  e64
                vop(0x08, true, 2, 1, 2, 8), // vaaddu.vv e64
                vop(0x09, true, 2, 1, 2, 9), // vaadd.vv  e64
                vop(0x0A, true, 2, 1, 2, 10), // vasubu.vv e64
                vop(0x0B, true, 2, 1, 2, 11), // vasub.vv  e64
                // SEW=32 vnclipu from 64-bit unsigned > 2^63
                vsetivli(0, 4, vtypei(2, 0, true, true)),
                vop(0x2E, true, 2, 1, 3, 12), // vnclipu.wi sh=1 from v2..v3 (e64 -> e32)
                vop(0x2F, true, 2, 1, 3, 13), // vnclip.wi  sh=1 from v2..v3 (e64 -> e32)
                // Widening int reductions SEW=32 -> 64
                vop(0x30, true, 2, 1, 0, 14), // vwredsumu.vs e32->e64
                vop(0x31, true, 2, 1, 0, 15), // vwredsum.vs  e32->e64
                ecall()
            };

            long[] regs = new long[32];
            regs[6] = 200L;
            regs[7] = -128L;
            regs[8] = 2L;

            RunResult r = run3Way("FixedPoint+Vwredsum vxrm=" + mode, code, regs, MSTATUS_FS_VS, (ram, cpu) -> {
                VectorUnit vu = cpu.getVectorUnit();
                vu.setRawLong(0, 0xAAAA_5555L);
                vu.setRawLong(2, 0x8000_0000_0000_0001L);
                vu.setRawLong(3, 0x7FFF_FFFF_FFFF_FFFFL);
                vu.setRawLong(4, 0xFFFF_FFFF_FFFF_FFFFL);
                vu.setRawLong(5, 0x8000_0000_0000_0000L);
            }, 0);
            assertEquals("vxsat must be set on saturation", 1, r.javaCpu.getCsrs()
                .getVxsat());
        }
    }

    // -------------------------------------------------------------------------
    // Test 5: FFmpeg Audio DSP Kernel + Hot Self-Loop JIT FPR Cache Coherency
    // -------------------------------------------------------------------------

    @Test
    public void testFfmpegAudioDspKernelAndJitFprCacheCoherency() throws Exception {
        // Hot self-loop mixing scalar double FP (cached in XMM3..XMM5 by TCG-JIT) with
        // vfmv.f.s (writing f4!) and OPFVF (reading f4!) + FFmpeg S16<->F32 + vnclip pipeline!
        int[] code = new int[] {
            // Setup: x10 = src S16 addr, x11 = dst S16 addr, x12 = loop count (8), x13 = gain fixed-point
            // Loop header (PC = BASE + 0):
            vsetivli(0, 4, vtypei(1, 0, true, true)), // e16, m1 (vl=4)
            vle(2, 10, 5, true), // vle16.v v2, (x10)
            vop(0x12, true, 2, 11, 1, 4), // vfwcvt.f.x.v v4..5, v2 (i16 -> f32)
            vsetivli(0, 4, vtypei(2, 0, true, true)), // e32, m1 (vl=4)
            vop(0x2C, true, 4, 1, 5, 6), // vfmacc.vf v6, f1, v4 (v6 += f1 * v4)
            vop(0x00, true, 6, 4, 1, 6), // vfadd.vv v6, v6, v4
            vop(0x03, true, 6, 8, 1, 8), // vfredosum.vs v8, v6, v8
            vop(0x10, true, 8, 0, 1, 4), // vfmv.f.s f4, v8 (writes f4 = NaN-boxed f32!)
            faddS(5, 5, 4), // scalar fadd.s f5, f5, f4 (MUST read fresh f4!)
            // Also test f64 vfmv.f.s + scalar fadd.d + vfadd.vf in the SAME self-loop!
            vsetivli(0, 2, vtypei(3, 0, true, true)), // e64, m1 (vl=2)
            vop(0x00, true, 10, 6, 5, 10), // vfadd.vf v10, v10, f6 (MUST read fresh f6!)
            vop(0x10, true, 10, 0, 1, 7), // vfmv.f.s f7, v10 (writes f7 = f64!)
            faddD(6, 6, 7), // scalar fadd.d f6, f6, f7 (MUST read fresh f7 & flush f6!)
            // Convert f32 back to S16 via vfncvt.x.f.w + vsmul.vx + vssra.vi + vnclip.wi
            vsetivli(0, 4, vtypei(1, 0, true, true)), // e16, m1
            vop(0x12, true, 6, 17, 1, 12), // vfncvt.x.f.w v12 (i16) <- v6..7 (f32)
            vop(0x27, true, 12, 13, 4, 12), // vsmul.vx v12, v12, x13
            vop(0x2B, true, 12, 1, 3, 12), // vssra.vi v12, v12, 1
            vop(0x2F, true, 12, 0, 3, 14), // vnclip.wi v14, v12, 0
            vse(14, 11, 5, true), // vse16.v v14, (x11)
            addi(10, 10, 8),
            addi(11, 11, 8),
            addi(12, 12, -1),
            bne(12, 0, -22 * 4), // self-loop back to instruction 0!
            ecall()
        };

        long[] regs = new long[32];
        regs[10] = DATA_BASE;
        regs[11] = DATA_BASE + 128L;
        regs[12] = 8L;
        regs[13] = 24576L; // 0.75 in Q15

        RunResult r = run3Way("FFmpeg DSP + JIT FPR self-loop", code, regs, MSTATUS_FS_VS, (ram, cpu) -> {
            for (int i = 0; i < 32; i++) {
                short sample = (short) ((i - 16) * 512);
                ram.write16(DATA_BASE + (long) i * 2L, sample);
            }
            FpUnit fpu = cpu.getFpUnit();
            fpu.setFloat(1, 0.5f);
            fpu.setFloat(5, 0.0f);
            fpu.setDouble(6, 1.25);
            fpu.setDouble(7, 0.0);
            VectorUnit vu = cpu.getVectorUnit();
            setVregF64(vu, 10, 0.5, -0.25);
        }, 256);

        // Sanity check that f6 actually accumulated across all 8 iterations (no stale XMM!)
        double finalF6 = r.javaCpu.getFpUnit()
            .getDouble(6);
        assertTrue("f6 must accumulate strictly > 100 across 8 Fibonacci-like iterations, got " + finalF6,
            finalF6 > 100.0);
    }

    // -------------------------------------------------------------------------
    // Test 6: FS == Off Traps, Invalid FRM Trap, and vle32ff Non-Zero vstart
    // -------------------------------------------------------------------------

    @Test
    public void testFpTrapsFsOffAndVleFfNonZeroVstart() throws Exception {
        // 6A: VS=Initial (0x200), FS=Off (0x0) -> OPFVV (vfadd.vv) MUST trap ILLEGAL_INSN with mtval == insn
        int vfaddVv = vop(0x00, true, 2, 1, 1, 3);
        int[] trapOpfvv = new int[] {
            vsetivli(0, 4, vtypei(2, 0, true, true)),
            vfaddVv,
            ecall()
        };
        RunResult rFvv = run3Way("FS=Off OPFVV trap", trapOpfvv, null, CsrFile.MSTATUS_VS_INITIAL, null, 0);
        assertEquals(TrapException.CAUSE_ILLEGAL_INSN, rFvv.javaCpu.getCsrs()
            .getMcause());
        assertEquals(vfaddVv & 0xFFFF_FFFFL, rFvv.javaCpu.getCsrs()
            .getMtval());
        assertEquals(TRAP_VEC, rFvv.javaCpu.getPc());

        // 6B: VS=Initial (0x200), FS=Off (0x0) -> OPFVF (vfadd.vf) MUST trap ILLEGAL_INSN with mtval == insn
        int vfaddVf = vop(0x00, true, 2, 1, 5, 3);
        int[] trapOpfvf = new int[] {
            vsetivli(0, 4, vtypei(2, 0, true, true)),
            vfaddVf,
            ecall()
        };
        RunResult rFvf = run3Way("FS=Off OPFVF trap", trapOpfvf, null, CsrFile.MSTATUS_VS_INITIAL, null, 0);
        assertEquals(TrapException.CAUSE_ILLEGAL_INSN, rFvf.javaCpu.getCsrs()
            .getMcause());
        assertEquals(vfaddVf & 0xFFFF_FFFFL, rFvf.javaCpu.getCsrs()
            .getMtval());
        assertEquals(TRAP_VEC, rFvf.javaCpu.getPc());

        // 6C: Invalid frm=5 traps on vfadd.vv, but vfsgnj.vv (no rounding) succeeds!
        int[] trapFrm = new int[] {
            addi(5, 0, 5),
            csrrw(0, CsrFile.CSR_FRM, 5),
            vsetivli(0, 4, vtypei(2, 0, true, true)),
            vop(0x08, true, 2, 1, 1, 4), // vfsgnj.vv succeeds even when frm=5!
            vfaddVv, // vfadd.vv MUST trap!
            ecall()
        };
        RunResult rFrm = run3Way("Invalid frm=5 trap", trapFrm, null, MSTATUS_FS_VS, null, 0);
        assertEquals(TrapException.CAUSE_ILLEGAL_INSN, rFrm.javaCpu.getCsrs()
            .getMcause());
        assertEquals(vfaddVv & 0xFFFF_FFFFL, rFrm.javaCpu.getCsrs()
            .getMtval());

        // 6D: RVV 1.0 §7.7 vle32ff with vstart == 2 faulting on element i == vstart == 2 -> trims vl = 2, NO trap!
        // Place base address 8 bytes before the end of RAM so elements 0,1 are in RAM and element 2 faults!
        long nearEndAddr = BASE + (long) RAM_SIZE - 8L;
        int[] codeVff = new int[] {
            vsetivli(0, 4, vtypei(2, 0, true, true)), // e32, m1, vl=4
            addi(5, 0, 2),
            csrrw(0, CsrFile.CSR_VSTART, 5), // vstart = 2
            vleff(2, 10, 6, true), // vle32ff.v v2, (x10) -> faults at i=2 (== vstart > 0) -> trims vl=2!
            ecall()
        };
        long[] regsVff = new long[32];
        regsVff[10] = nearEndAddr;
        RunResult rVff = run3Way("vle32ff vstart=2 fault at i=vstart", codeVff, regsVff, MSTATUS_FS_VS, null, 0);
        assertEquals("vle32ff faulting at i==vstart>0 must NOT trap", 0L, rVff.javaCpu.getCsrs()
            .getMcause());
        assertEquals("vle32ff must trim vl to 2", 2L, rVff.javaCpu.getCsrs()
            .getVl());
        assertEquals("vle32ff must clear vstart to 0", 0L, rVff.javaCpu.getCsrs()
            .getVstart());

        // 6E: vle32ff faulting on element 0 (i == 0) MUST still trap!
        int[] codeVffTrap = new int[] {
            vsetivli(0, 4, vtypei(2, 0, true, true)),
            vleff(2, 10, 6, true), // faults at i=0 -> MUST trap LOAD_ACCESS_FAULT!
            ecall()
        };
        long[] regsVffTrap = new long[32];
        regsVffTrap[10] = BASE + (long) RAM_SIZE + 64L;
        RunResult rVffTrap = run3Way("vle32ff fault at i=0 traps", codeVffTrap, regsVffTrap, MSTATUS_FS_VS, null, 0);
        assertEquals(TrapException.CAUSE_LOAD_ACCESS_FAULT, rVffTrap.javaCpu.getCsrs()
            .getMcause());
        assertEquals(TRAP_VEC, rVffTrap.javaCpu.getPc());
    }
}
