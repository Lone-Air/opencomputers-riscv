package com.ocriscv.cpu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

/**
 * Exhaustive 3-way differential parity tests (Pure Java vs JNI C-Interpreter vs JNI x86_64 TCG-JIT)
 * for the RVV 1.0 Vector Extension ({@code VLEN=128}, {@code ELEN=64}, {@code VLENB=16}), verifying
 * bit-exact architectural state ({@code x0..x31}, {@code v0..v31}, vector CSRs, {@code mstatus.VS}/SD,
 * guest RAM) and {@code jitFallbackSteps == 0}.
 */
public class NativeVectorParityTest {

    private static final long BASE = RamMemory.RAM_BASE;
    private static final int RAM_SIZE = 256 * 1024;
    private static final long TRAP_VEC = BASE + 0x10000L;
    private static final long DATA_BASE = BASE + 0x20000L;

    // -------------------------------------------------------------------------
    // Scalar + RVV 1.0 instruction encoders
    // -------------------------------------------------------------------------

    private static int ecall() {
        return 0x0000_0073;
    }

    private static int addi(int rd, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (rd << 7) | 0x13;
    }

    private static int add(int rd, int rs1, int rs2) {
        return (rs2 << 20) | (rs1 << 15) | (rd << 7) | 0x33;
    }

    private static int bne(int rs1, int rs2, int imm) {
        int b12 = (imm >>> 12) & 1;
        int b11 = (imm >>> 11) & 1;
        int b10_5 = (imm >>> 5) & 0x3F;
        int b4_1 = (imm >>> 1) & 0xF;
        return (b12 << 31) | (b10_5 << 25) | (rs2 << 20) | (rs1 << 15) | (1 << 12) | (b4_1 << 8) | (b11 << 7) | 0x63;
    }

    private static int blt(int rs1, int rs2, int imm) {
        int b12 = (imm >>> 12) & 1;
        int b11 = (imm >>> 11) & 1;
        int b10_5 = (imm >>> 5) & 0x3F;
        int b4_1 = (imm >>> 1) & 0xF;
        return (b12 << 31) | (b10_5 << 25) | (rs2 << 20) | (rs1 << 15) | (4 << 12) | (b4_1 << 8) | (b11 << 7) | 0x63;
    }

    private static int csrrs(int rd, int csr, int rs1) {
        return ((csr & 0xFFF) << 20) | (rs1 << 15) | (2 << 12) | (rd << 7) | 0x73;
    }

    private static int csrrw(int rd, int csr, int rs1) {
        return ((csr & 0xFFF) << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73;
    }

    private static int csrrc(int rd, int csr, int rs1) {
        return ((csr & 0xFFF) << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x73;
    }

    private static int csrr(int rd, int csr) {
        return csrrs(rd, csr, 0);
    }

    private static int vsetvli(int rd, int rs1, int vtypei) {
        return ((vtypei & 0x7FF) << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x57;
    }

    private static int vsetivli(int rd, int uimm5, int vtypei) {
        return (0x3 << 30) | ((vtypei & 0x3FF) << 20) | ((uimm5 & 0x1F) << 15) | (7 << 12) | (rd << 7) | 0x57;
    }

    private static int vsetvl(int rd, int rs1, int rs2) {
        return (0x40 << 25) | (rs2 << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x57;
    }

    private static int vtypei(int sewBits, int lmulBits, boolean ta, boolean ma) {
        return (ma ? 0x80 : 0) | (ta ? 0x40 : 0) | ((sewBits & 7) << 3) | (lmulBits & 7);
    }

    private static int vload(int vd, int rs1, int lumop, int mop, int width, boolean vm, int nf) {
        return ((nf & 7) << 29) | ((mop & 3) << 26) | ((vm ? 1 : 0) << 25) | ((lumop & 0x1F) << 20) | (rs1 << 15)
            | ((width & 7) << 12)
            | (vd << 7)
            | 0x07;
    }

    private static int vstore(int vs3, int rs1, int sumop, int mop, int width, boolean vm, int nf) {
        return ((nf & 7) << 29) | ((mop & 3) << 26) | ((vm ? 1 : 0) << 25) | ((sumop & 0x1F) << 20) | (rs1 << 15)
            | ((width & 7) << 12)
            | (vs3 << 7)
            | 0x27;
    }

    private static int vop(int f6, boolean vm, int vs2, int src1, int f3, int vd) {
        return ((f6 & 0x3F) << 26) | ((vm ? 1 : 0) << 25) | ((vs2 & 0x1F) << 20) | ((src1 & 0x1F) << 15)
            | ((f3 & 7) << 12)
            | ((vd & 0x1F) << 7)
            | 0x57;
    }

    private static int vle(int vd, int rs1, int width, boolean vm) {
        return vload(vd, rs1, 0, 0, width, vm, 0);
    }

    private static int vle8ff(int vd, int rs1, boolean vm) {
        return vload(vd, rs1, 0x10, 0, 0, vm, 0);
    }

    private static int vse(int vs3, int rs1, int width, boolean vm) {
        return vstore(vs3, rs1, 0, 0, width, vm, 0);
    }

    private static int vlse(int vd, int rs1, int rs2, int width, boolean vm) {
        return vload(vd, rs1, rs2, 2, width, vm, 0);
    }

    private static int vsse(int vs3, int rs1, int rs2, int width, boolean vm) {
        return vstore(vs3, rs1, rs2, 2, width, vm, 0);
    }

    private static int vluxei(int vd, int rs1, int vs2, int width, boolean vm) {
        return vload(vd, rs1, vs2, 1, width, vm, 0);
    }

    private static int vsuxei(int vs3, int rs1, int vs2, int width, boolean vm) {
        return vstore(vs3, rs1, vs2, 1, width, vm, 0);
    }

    private static int vlm(int vd, int rs1) {
        return vload(vd, rs1, 0x0B, 0, 0, true, 0);
    }

    private static int vsm(int vs3, int rs1) {
        return vstore(vs3, rs1, 0x0B, 0, 0, true, 0);
    }

    private static int vlWhole(int vd, int rs1, int nf) {
        return vload(vd, rs1, 0x08, 0, 0, true, nf);
    }

    private static int vsWhole(int vs3, int rs1, int nf) {
        return vstore(vs3, rs1, 0x08, 0, 0, true, nf);
    }

    // -------------------------------------------------------------------------
    // 3-way test harness (Pure Java vs C-Interpreter vs x86_64 TCG-JIT)
    // -------------------------------------------------------------------------

    private interface RamInitializer {

        void init(RamMemory ram, RiscVCpu cpu) throws TrapException;
    }

    private static final class RunResult {

        final RiscVCpu javaCpu;
        final RiscVCpu interpCpu;
        final RiscVCpu jitCpu;
        final byte[] javaData;
        final byte[] interpData;
        final byte[] jitData;

        RunResult(RiscVCpu javaCpu, RiscVCpu interpCpu, RiscVCpu jitCpu, byte[] javaData, byte[] interpData,
            byte[] jitData) {
            this.javaCpu = javaCpu;
            this.interpCpu = interpCpu;
            this.jitCpu = jitCpu;
            this.javaData = javaData;
            this.interpData = interpData;
            this.jitData = jitData;
        }
    }

    private static void setupCpu(RamMemory ram, RiscVCpu cpu, int[] code, long[] initRegs, long initMstatus,
        int initPriv, RamInitializer ramInit) throws TrapException {
        cpu.reset(BASE);
        cpu.setPrivilege(initPriv);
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
        if (ramInit != null) {
            ramInit.init(ram, cpu);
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

    private static RunResult run3Way(String label, int[] code, long[] initRegs, long initMstatus, int initPriv,
        RamInitializer ramInit, int dataCompareBytes) throws Exception {
        assertTrue("Native JNI library must be loaded for 3-way parity", NativeLoader.isAvailable());

        // 1. Pure Java
        RamMemory javaRam = new RamMemory(BASE, RAM_SIZE);
        RiscVCpu javaCpu = new RiscVCpu(javaRam);
        setupCpu(javaRam, javaCpu, code, initRegs, initMstatus, initPriv, ramInit);
        for (int step = 0; step < 50000; step++) {
            if (javaCpu.step() != RiscVCpu.StepOutcome.CONTINUE) {
                break;
            }
        }
        byte[] javaData = readDataSlice(javaRam, dataCompareBytes);

        // 2. Native C-Interpreter
        NativeExecutionSession interpSess = new NativeExecutionSession(BASE, RAM_SIZE);
        RiscVCpu interpCpu;
        byte[] interpData;
        try {
            interpSess.setJitEnabled(false);
            assertFalse(label + " C-interp must have JIT disabled", interpSess.isJitActive());
            RamMemory interpRam = new RamMemory(BASE, RAM_SIZE);
            interpRam.attachNativeHandle(interpSess.getHandle());
            interpCpu = new RiscVCpu(interpRam);
            setupCpu(interpRam, interpCpu, code, initRegs, initMstatus, initPriv, ramInit);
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
            setupCpu(jitRam, jitCpu, code, initRegs, initMstatus, initPriv, ramInit);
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

        // Bit-exact architectural parity: PC, privilege, CSRs, GPRs, all 32x128-bit vector regs, RAM
        assertEquals(label + " C-interp PC", javaCpu.getPc(), interpCpu.getPc());
        assertEquals(label + " JIT PC", javaCpu.getPc(), jitCpu.getPc());
        assertEquals(label + " C-interp priv", javaCpu.getPrivilege(), interpCpu.getPrivilege());
        assertEquals(label + " JIT priv", javaCpu.getPrivilege(), jitCpu.getPrivilege());

        CsrFile jc = javaCpu.getCsrs();
        CsrFile ic = interpCpu.getCsrs();
        CsrFile tc = jitCpu.getCsrs();
        assertEquals(label + " C-interp mstatus", jc.getMstatus(), ic.getMstatus());
        assertEquals(label + " JIT mstatus", jc.getMstatus(), tc.getMstatus());
        assertEquals(label + " C-interp mcause", jc.getMcause(), ic.getMcause());
        assertEquals(label + " JIT mcause", jc.getMcause(), tc.getMcause());
        assertEquals(label + " C-interp scause", jc.getScause(), ic.getScause());
        assertEquals(label + " JIT scause", jc.getScause(), tc.getScause());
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

        return new RunResult(javaCpu, interpCpu, jitCpu, javaData, interpData, jitData);
    }

    // -------------------------------------------------------------------------
    // Test 1: mstatus.VS Off/Initial/Clean/Dirty gating & SD bit + Vector CSRs
    // -------------------------------------------------------------------------

    @Test
    public void testVectorVsStateGatingAndCsrParity() throws Exception {
        // 1A: With VS == Off (0), vsetvli MUST trap with illegal instruction (cause 2) and mtval == exact 32-bit insn
        int[] trapVsetvli = new int[] { vsetvli(5, 10, vtypei(0, 0, true, true)), ecall() };
        RunResult r1 = run3Way("VS=Off vsetvli trap", trapVsetvli, null, 0L, RiscVCpu.PRIV_M, null, 0);
        assertEquals(2L, r1.javaCpu.getCsrs()
            .getMcause());
        assertEquals(trapVsetvli[0] & 0xFFFF_FFFFL, r1.javaCpu.getCsrs()
            .getMtval());
        assertEquals(TRAP_VEC, r1.javaCpu.getPc());

        // 1B: With VS == Off (0), csrr vlenb MUST trap with illegal instruction (cause 2) and mtval == exact 32-bit
        // insn (required by Linux riscv_v_first_use_handler() to recognize lazy vector enable!)
        int[] trapVlenb = new int[] { csrr(5, CsrFile.CSR_VLENB), ecall() };
        RunResult r2 = run3Way("VS=Off vlenb trap", trapVlenb, null, 0L, RiscVCpu.PRIV_M, null, 0);
        assertEquals(2L, r2.javaCpu.getCsrs()
            .getMcause());
        assertEquals(trapVlenb[0] & 0xFFFF_FFFFL, r2.javaCpu.getCsrs()
            .getMtval());

        // 1C: With VS == Initial (0x200), reading vlenb returns 16 without dirtying VS;
        //     executing vsetvli dirties VS -> 3 (0x600) and sets SD (bit 63)!
        long[] init = new long[32];
        init[1] = 0x200L; // VS = Initial
        init[2] = 0x600L; // VS mask
        init[10] = 32L;
        int[] vsTransitions = new int[] { csrrs(0, CsrFile.CSR_MSTATUS, 1), // set VS=Initial
            csrr(5, CsrFile.CSR_VLENB), // x5 = 16
            csrr(6, CsrFile.CSR_MSTATUS), // x6: VS still Initial, SD=0
            vsetvli(7, 10, vtypei(0, 0, true, true)), // x7 = 16 (e8,m1), dirties VS -> Dirty + SD=1
            csrr(8, CsrFile.CSR_MSTATUS), // x8: VS=Dirty (3), SD=1
            csrr(9, CsrFile.CSR_VL), // x9 = 16
            csrr(11, CsrFile.CSR_VTYPE), // x11 = 0xC0 (ta|ma|e8|m1)
            addi(12, 0, 5), csrrw(0, CsrFile.CSR_VSTART, 12), csrr(13, CsrFile.CSR_VSTART), // x13 = 5
            addi(14, 0, 3), csrrw(0, CsrFile.CSR_VXRM, 14), addi(15, 0, 1), csrrw(0, CsrFile.CSR_VXSAT, 15),
            csrr(16, CsrFile.CSR_VCSR), // x16 = (3 << 1) | 1 = 7
            csrrc(0, CsrFile.CSR_MSTATUS, 2), // clear VS back to Off (0)
            csrr(17, CsrFile.CSR_MSTATUS), // x17: VS=0, SD=0
            ecall() };
        RunResult r3 = run3Way("VS transitions & CSRs", vsTransitions, init, 0L, RiscVCpu.PRIV_M, null, 0);
        assertEquals(16L, r3.javaCpu.getReg(5));
        assertEquals(CsrFile.MSTATUS_VS_INITIAL, r3.javaCpu.getReg(6) & CsrFile.MSTATUS_VS_MASK);
        assertEquals(0L, r3.javaCpu.getReg(6) & CsrFile.MSTATUS_SD);
        assertEquals(16L, r3.javaCpu.getReg(7));
        assertEquals(CsrFile.MSTATUS_VS_DIRTY, r3.javaCpu.getReg(8) & CsrFile.MSTATUS_VS_MASK);
        assertTrue((r3.javaCpu.getReg(8) & CsrFile.MSTATUS_SD) != 0L);
        assertEquals(16L, r3.javaCpu.getReg(9));
        assertEquals(0xC0L, r3.javaCpu.getReg(11));
        assertEquals(5L, r3.javaCpu.getReg(13));
        assertEquals(7L, r3.javaCpu.getReg(16));
        assertEquals(0L, r3.javaCpu.getReg(17) & CsrFile.MSTATUS_VS_MASK);
        assertEquals(0L, r3.javaCpu.getReg(17) & CsrFile.MSTATUS_SD);
    }

    // -------------------------------------------------------------------------
    // Test 2: vsetvli / vsetivli / vsetvl (all SEW/LMUL combinations + vill)
    // -------------------------------------------------------------------------

    @Test
    public void testVsetvlAllSewLmulAndVillParity() throws Exception {
        long[] init = new long[32];
        init[1] = 1000L; // large AVL
        init[2] = 5L; // small AVL
        init[3] = vtypei(3, 1, true, false); // e64, m2 -> VLMAX = 4
        init[4] = (1L << 3) | 7; // invalid e16, mf2 -> valid VLMAX=4; try e64, mf8 -> SEW/LMUL=512 > 64 -> vill!
        init[4] = vtypei(3, 5, false, false); // e64, mf8 -> illegal (vill=1, vl=0)
        int[] code = new int[] { vsetvli(5, 1, vtypei(0, 0, true, true)), // e8, m1 -> 16
            vsetvli(6, 1, vtypei(0, 3, true, true)), // e8, m8 -> 128
            vsetvli(7, 1, vtypei(1, 2, false, false)), // e16, m4 -> 32
            vsetvli(8, 1, vtypei(2, 1, true, false)), // e32, m2 -> 8
            vsetvli(9, 1, vtypei(3, 0, false, true)), // e64, m1 -> 2
            vsetvli(10, 1, vtypei(0, 5, true, true)), // e8, mf8 -> 2
            vsetvli(11, 0, vtypei(0, 2, true, true)), // rs1=0, rd!=0 -> VLMAX(e8,m4)=64
            vsetivli(12, 19, vtypei(0, 1, true, true)), // uimm=19, e8, m2 (VLMAX=32) -> 19
            vsetvli(0, 0, vtypei(0, 1, false, false)), // rs1=0, rd=0 -> keep vl=19
            csrr(13, CsrFile.CSR_VL), // 19
            vsetvl(14, 2, 3), // avl=5, e64, m2 (VLMAX=4) -> 4
            vsetvl(15, 1, 4), // illegal vtype -> vill=1, vl=0
            csrr(16, CsrFile.CSR_VTYPE), // Long.MIN_VALUE
            ecall() };
        RunResult r = run3Way("vsetvl matrix", code, init, CsrFile.MSTATUS_VS_INITIAL, RiscVCpu.PRIV_M, null, 0);
        assertEquals(16L, r.javaCpu.getReg(5));
        assertEquals(128L, r.javaCpu.getReg(6));
        assertEquals(32L, r.javaCpu.getReg(7));
        assertEquals(8L, r.javaCpu.getReg(8));
        assertEquals(2L, r.javaCpu.getReg(9));
        assertEquals(2L, r.javaCpu.getReg(10));
        assertEquals(64L, r.javaCpu.getReg(11));
        assertEquals(19L, r.javaCpu.getReg(12));
        assertEquals(19L, r.javaCpu.getReg(13));
        assertEquals(4L, r.javaCpu.getReg(14));
        assertEquals(0L, r.javaCpu.getReg(15));
        assertEquals(CsrFile.VTYPE_VILL, r.javaCpu.getReg(16));
    }

    // -------------------------------------------------------------------------
    // Test 3: Loads/Stores (unit-stride, masked, strided, indexed, mask, whole-reg)
    // -------------------------------------------------------------------------

    @Test
    public void testVectorLoadStoreAndWholeRegisterParity() throws Exception {
        long[] init = new long[32];
        init[1] = DATA_BASE; // src 0..255
        init[2] = DATA_BASE + 0x100L; // dst
        init[3] = DATA_BASE + 0x200L; // whole-reg save/restore area (128 bytes)
        init[4] = 8L; // stride = 8 bytes
        init[5] = DATA_BASE + 0x300L; // index array
        init[6] = vtypei(3, 5, false, false); // illegal vtype -> vill=1

        int[] code = new int[] {
            // Unit-stride e8, m2 load & store
            vsetivli(0, 24, vtypei(0, 1, true, true)), vle(2, 1, 0, true), // v2..v3 <- DATA[0..23]
            vse(2, 2, 0, true), // dst[0..23] <- v2..v3

            // Masked unit-stride store (mask in v0 loaded via vlm.v from DATA+0x40)
            addi(7, 1, 0x40), vlm(0, 7), // v0 mask = 0xAA (odd bits)
            vsetivli(0, 8, vtypei(0, 0, false, false)), // e8, m1, vl=8
            vop(0x17, true, 0, 15, 3, 4), // vmv.v.i v4, 15 (0x0F) -> wait: imm5=15
            addi(8, 2, 0x40), vle(5, 8, 0, true), // load initial dst+0x40 (all 0x55)
            vse(4, 8, 0, false), // masked store (vm=0): overwrite only odd bytes with 0x0F
            addi(9, 2, 0x50), vsm(0, 9), // store mask byte

            // Strided e16 load & store (stride 8)
            vsetivli(0, 4, vtypei(1, 0, true, true)), vlse(6, 1, 4, 5, true), // vlse16.v v6, (x1), x4
            addi(10, 2, 0x60), vsse(6, 10, 4, 5, true), // vsse16.v v6, (dst+0x60), x4

            // Indexed e8 load & store (indices in v7 = [7, 5, 3, 1, 6, 4, 2, 0])
            vsetivli(0, 8, vtypei(0, 0, true, true)), vle(7, 5, 0, true), vluxei(8, 1, 7, 0, true),
            addi(11, 2, 0xA0), vsuxei(8, 11, 7, 0, true),

            // Whole-register vs8r.v & vl8r.v MUST work even when vill == 1 (ntoskrnl.exe ctx switch!)
            vsetvl(0, 0, 6), // force vill=1, vl=0
            vsWhole(0, 3, 7), // vs8r.v v0..v7 -> DATA+0x200 (128 bytes)
            vlWhole(16, 3, 7), // vl8r.v v16..v23 <- DATA+0x200
            ecall() };

        RamInitializer ramInit = new RamInitializer() {

            @Override
            public void init(RamMemory ram, RiscVCpu cpu) throws TrapException {
                for (int i = 0; i < 64; i++) {
                    ram.write8(DATA_BASE + i, 0x10 + i);
                }
                ram.write8(DATA_BASE + 0x40L, 0xAA); // mask bits
                for (int i = 0; i < 16; i++) {
                    ram.write8(DATA_BASE + 0x140L + i, 0x55);
                }
                int[] idx = { 7, 5, 3, 1, 6, 4, 2, 0 };
                for (int i = 0; i < idx.length; i++) {
                    ram.write8(DATA_BASE + 0x300L + i, idx[i]);
                }
            }
        };

        RunResult r = run3Way("Vector load/store/whole-reg", code, init, CsrFile.MSTATUS_VS_INITIAL, RiscVCpu.PRIV_M,
            ramInit, 0x310);

        // Check masked store output at dst+0x40 (offset 0x140 from DATA_BASE)
        for (int i = 0; i < 8; i++) {
            int expected = ((i & 1) == 1) ? 0x0F : 0x55;
            assertEquals("masked store byte " + i, (byte) expected, r.javaData[0x140 + i]);
        }
        // Check whole-register copy v2 == v18
        VectorUnit vu = r.javaCpu.getVectorUnit();
        assertEquals(vu.getRawLong(2 * 2), vu.getRawLong(18 * 2));
        assertEquals(vu.getRawLong(2 * 2 + 1), vu.getRawLong(18 * 2 + 1));
    }

    // -------------------------------------------------------------------------
    // Test 4: Fault-only-first vle8ff.v across Sv39 unmapped page boundary
    // -------------------------------------------------------------------------

    @Test
    public void testFaultOnlyFirstVle8ffSv39PageBoundaryParity() throws Exception {
        // Identity-map CODE page (BASE), TRAP_VEC page, and ONE data page (DATA_BASE),
        // leaving DATA_BASE + 0x1000 UNMAPPED in Sv39!
        // Read 16 bytes starting at DATA_BASE + 0xFFB (only 5 bytes valid before unmapped page).
        // vle8ff.v MUST NOT trap and MUST shrink vl to 5!
        final long l2Pt = BASE + 0x4000L;
        final long l1Pt = BASE + 0x5000L;
        final long l0Pt = BASE + 0x6000L;

        long[] init = new long[32];
        init[10] = DATA_BASE + 0xFFBL; // 5 bytes before page boundary
        init[11] = DATA_BASE + 0x1000L; // unmapped page (element 0 fault!)
        init[12] = 16L;

        // Part A: element 0 valid, elements 5..15 unmapped -> shrinks vl to 5 without trap!
        int[] codeShrink = new int[] { vsetvli(5, 12, vtypei(0, 0, true, true)), // vl = 16
            vle8ff(1, 10, true), // vle8ff.v v1, (DATA_BASE + 0xFFB) -> must shrink vl to 5
            csrr(6, CsrFile.CSR_VL), // x6 = 5
            ecall() };

        // Part B: element 0 itself unmapped -> MUST trap with scause = 13 (Load Page Fault)!
        int[] codeElem0Fault = new int[] { vsetvli(5, 12, vtypei(0, 0, true, true)), vle8ff(1, 11, true), ecall() };

        RamInitializer sv39Init = new RamInitializer() {

            @Override
            public void init(RamMemory ram, RiscVCpu cpu) throws TrapException {
                // Sv39 VPN2 for 0x8000_0000 is 2 (bits [38:30])
                ram.write64(l2Pt + 2L * 8L, ((l1Pt >>> 12) << 10) | 0x01L);
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | 0x01L);
                // Map BASE (vpn0=0), TRAP_VEC (vpn0=0x10), DATA_BASE (vpn0=0x20) — leave 0x21 UNMAPPED!
                long rwxAD = 0xCFL; // V|R|W|X|A|D
                ram.write64(l0Pt + 0x00L * 8L, ((BASE >>> 12) << 10) | rwxAD);
                ram.write64(l0Pt + 0x10L * 8L, ((TRAP_VEC >>> 12) << 10) | rwxAD);
                ram.write64(l0Pt + 0x20L * 8L, ((DATA_BASE >>> 12) << 10) | rwxAD);
                // Write 5 known bytes right before the unmapped page boundary
                ram.write8(DATA_BASE + 0xFFBL, 'H');
                ram.write8(DATA_BASE + 0xFFCL, 'e');
                ram.write8(DATA_BASE + 0xFFDL, 'l');
                ram.write8(DATA_BASE + 0xFFEL, 'l');
                ram.write8(DATA_BASE + 0xFFFL, 'o');
                cpu.getCsrs()
                    .setMedeleg(0xFDFFL); // delegate page faults (13) to S-mode, keep S-mode ECALL (9) in M-mode halt
                cpu.getCsrs()
                    .setSatp((8L << 60) | (l2Pt >>> 12));
            }
        };

        RunResult rA = run3Way("vle8ff Sv39 shrink", codeShrink, init, CsrFile.MSTATUS_VS_INITIAL, RiscVCpu.PRIV_S,
            sv39Init, 0);
        assertEquals(16L, rA.javaCpu.getReg(5));
        assertEquals(5L, rA.javaCpu.getReg(6));
        assertEquals(5L, rA.javaCpu.getCsrs()
            .getVl());
        VectorUnit vu = rA.javaCpu.getVectorUnit();
        assertEquals((long) 'H' | ((long) 'e' << 8) | ((long) 'l' << 16) | ((long) 'l' << 24) | ((long) 'o' << 32),
            vu.getRawLong(2) & 0xFFFF_FFFF_FFL);

        RunResult rB = run3Way("vle8ff Sv39 elem0 fault", codeElem0Fault, init, CsrFile.MSTATUS_VS_INITIAL,
            RiscVCpu.PRIV_S, sv39Init, 0);
        assertEquals(13L, rB.javaCpu.getCsrs()
            .getScause());
        assertEquals(DATA_BASE + 0x1000L, rB.javaCpu.getCsrs()
            .getStval());
    }

    // -------------------------------------------------------------------------
    // Test 5: Exact LiberNT msvcrt.dll strlen + strcpy + memmove + memset RVV loops
    // -------------------------------------------------------------------------

    @Test
    public void testMsvcrtRvvStringAndMemoryLoopsParity() throws Exception {
        final String testStr = "LiberNT-RV64GCV-msvcrt-1234567890-OK!";
        long[] init = new long[32];
        init[10] = DATA_BASE; // a0 = src string
        init[11] = DATA_BASE + 0x100L; // a1 = strcpy dst
        init[12] = DATA_BASE + 0x200L; // a2 = memset dst
        init[13] = 53L; // a3 = memset len
        init[14] = 0x5AL; // a4 = memset fill byte

        // Loop 1: RVV strlen (vsetvli e8,m1 + vle8ff.v + csrr vl + vmseq.vi 0 + vfirst.m)
        // Loop 2: RVV strcpy (vsetvli e8,m1 + vle8ff.v + vmseq.vi 0 + vmsif.m + vse8.v masked + vfirst.m)
        // Loop 3: RVV memset (vsetvli e8,m1 + vmv.v.x + vse8.v)
        int[] code = new int[] {
            // --- strlen(a0) -> x20 ---
            addi(15, 10, 0), // 0: t0 = ptr
            vsetvli(0, 0, vtypei(0, 0, true, true)), // 1: e8, m1, vl=16 (rs1=0, rd=0? wait: use x5!)
            addi(5, 0, 16), // 2: x5 = 16
            // strlen_loop (idx 3):
            vsetvli(0, 5, vtypei(0, 0, true, true)), // 3
            vle8ff(1, 15, true), // 4: vle8ff.v v1, (t0)
            csrr(6, CsrFile.CSR_VL), // 5: t1 = vl
            vop(0x18, true, 1, 0, 3, 2), // 6: vmseq.vi v2, v1, 0
            vop(0x10, true, 2, 0x11, 2, 7), // 7: vfirst.m t2, v2
            add(15, 15, 6), // 8: t0 += vl
            blt(7, 0, -24), // 9: if t2 < 0 goto idx 3 (-6*4 = -24)
            // Compute len = (t0 - vl) + t2 - a0
            addi(20, 7, 0), // 10: x20 = t2
            add(20, 20, 15), // 11
            // subtract (a0 + vl) using scalar sub:
            (0x20 << 25) | (6 << 20) | (20 << 15) | (20 << 7) | 0x33, // 12: sub x20, x20, t1
            (0x20 << 25) | (10 << 20) | (20 << 15) | (20 << 7) | 0x33, // 13: sub x20, x20, a0

            // --- strcpy(a1, a0) ---
            addi(15, 10, 0), // 14: src
            addi(16, 11, 0), // 15: dst
            // strcpy_loop (idx 16):
            vsetvli(0, 5, vtypei(0, 0, true, true)), // 16
            vle8ff(1, 15, true), // 17
            csrr(6, CsrFile.CSR_VL), // 18
            vop(0x18, true, 1, 0, 3, 2), // 19: vmseq.vi v2, v1, 0
            vop(0x14, true, 2, 0x03, 2, 0), // 20: vmsif.m v0, v2 (include NUL byte!)
            vse(1, 16, 0, false), // 21: vse8.v v1, (dst), v0.t
            vop(0x10, true, 2, 0x11, 2, 7), // 22: vfirst.m t2, v2
            add(15, 15, 6), // 23
            add(16, 16, 6), // 24
            blt(7, 0, -36), // 25: if t2 < 0 goto idx 16 (-9*4 = -36)

            // --- memset(a2, a4, a3) ---
            addi(16, 12, 0), // 26: ptr
            addi(17, 13, 0), // 27: rem
            // memset_loop (idx 28):
            vsetvli(6, 17, vtypei(0, 0, true, true)), // 28: t1 = vsetvli(rem, e8, m1)
            vop(0x17, true, 0, 14, 4, 3), // 29: vmv.v.x v3, a4
            vse(3, 16, 0, true), // 30: vse8.v v3, (ptr)
            add(16, 16, 6), // 31
            (0x20 << 25) | (6 << 20) | (17 << 15) | (17 << 7) | 0x33, // 32: sub rem, rem, t1
            bne(17, 0, -20), // 33: if rem != 0 goto idx 28 (-5*4 = -20)
            ecall() };

        RamInitializer ramInit = new RamInitializer() {

            @Override
            public void init(RamMemory ram, RiscVCpu cpu) throws TrapException {
                byte[] s = testStr.getBytes(StandardCharsets.US_ASCII);
                ram.writeBytes(DATA_BASE, s, 0, s.length);
                ram.write8(DATA_BASE + s.length, 0);
                // Pre-fill dst with sentinel 0xCC so we verify strcpy stops cleanly right after NUL
                for (int i = 0; i < 64; i++) {
                    ram.write8(DATA_BASE + 0x100L + i, 0xCC);
                }
            }
        };

        RunResult r = run3Way("msvcrt RVV strlen/strcpy/memset", code, init, CsrFile.MSTATUS_VS_INITIAL,
            RiscVCpu.PRIV_M, ramInit, 0x240);
        assertEquals(testStr.length(), r.javaCpu.getReg(20));
        for (int i = 0; i < testStr.length(); i++) {
            assertEquals("strcpy byte " + i, (byte) testStr.charAt(i), r.javaData[0x100 + i]);
        }
        assertEquals("strcpy NUL", (byte) 0, r.javaData[0x100 + testStr.length()]);
        assertEquals("strcpy sentinel untouched", (byte) 0xCC, r.javaData[0x100 + testStr.length() + 1]);
        for (int i = 0; i < 53; i++) {
            assertEquals("memset byte " + i, (byte) 0x5A, r.javaData[0x200 + i]);
        }
        assertEquals("memset sentinel", (byte) 0, r.javaData[0x200 + 53]);
    }

    // -------------------------------------------------------------------------
    // Test 6: Integer ALU, Mul/Div/Macc, Mask-Logical, Reductions, Permutations
    // -------------------------------------------------------------------------

    @Test
    public void testAluMaskPermutationReductionAndWideningParity() throws Exception {
        long[] init = new long[32];
        init[1] = 10L;
        init[2] = -3L;
        init[3] = 2L;
        init[4] = 0x1234_5678L;
        int[] code = new int[] {
            // Setup e32, m1 (vl = 4)
            vsetivli(0, 4, vtypei(2, 0, true, true)),
            // v1 = [0, 1, 2, 3] via vid.v
            vop(0x14, true, 0, 0x11, 2, 1),
            // v2 = v1 + 10 -> [10, 11, 12, 13]
            vop(0x00, true, 1, 1, 4, 2), // vadd.vx v2, v1, x1
            // v3 = v2 * v1 -> [0, 11, 24, 39]
            vop(0x25, true, 2, 1, 2, 3), // vmul.vv v3, v2, v1
            // v4 = v2 - v1 -> [10, 10, 10, 10]
            vop(0x02, true, 2, 1, 0, 4), // vsub.vv v4, v2, v1
            // vmacc.vx v4, x3, v1 -> v4[i] += 2 * i -> [10, 12, 14, 16]
            vop(0x2D, true, 1, 3, 6, 4),
            // vdivu.vx v5, v4, x3 -> [5, 6, 7, 8]
            vop(0x20, true, 4, 3, 6, 5),
            // vmsgtu.vi v6, v5, 5 -> mask bits [0, 1, 1, 1] = 0b1110 = 0xE
            vop(0x1E, true, 5, 5, 3, 6),
            // vmsle.vi v7, v5, 7 -> mask bits [1, 1, 1, 0] = 0b0111 = 0x7
            vop(0x1D, true, 5, 7, 3, 7),
            // vmand.mm v8, v6, v7 -> 0b0110 = 0x6
            vop(0x19, true, 6, 7, 2, 8),
            // vmor.mm v9, v6, v7 -> 0b1111 = 0xF
            vop(0x1A, true, 6, 7, 2, 9),
            // vmxor.mm v10, v6, v7 -> 0b1001 = 0x9
            vop(0x1B, true, 6, 7, 2, 10),
            // vcpop.m x10, v8 -> 2
            vop(0x10, true, 8, 0x10, 2, 10),
            // vfirst.m x11, v8 -> 1
            vop(0x10, true, 8, 0x11, 2, 11),
            // vmsbf.m v11, v8 -> 0b0001
            vop(0x14, true, 8, 0x01, 2, 11),
            // vmsof.m v12, v8 -> 0b0010
            vop(0x14, true, 8, 0x02, 2, 12),
            // viota.m v13, v8 -> [0, 0, 1, 2]
            vop(0x14, true, 8, 0x10, 2, 13),
            // vredsum.vs v14, v5, v1 -> v14[0] = v1[0] + 5 + 6 + 7 + 8 = 26
            vop(0x00, true, 5, 1, 2, 14),
            // vmv.x.s x12, v14 -> 26
            vop(0x10, true, 14, 0, 2, 12),
            // vslidedown.vi v15, v5, 2 -> [7, 8, 0, 0]
            vop(0x0F, true, 5, 2, 3, 15),
            // vmv.x.s x13, v15 -> 7
            vop(0x10, true, 15, 0, 2, 13),
            // vcompress.vm v16, v5, v8 -> [6, 7, ...]
            vop(0x17, true, 5, 8, 2, 16),
            // vmv.x.s x14, v16 -> 6
            vop(0x10, true, 16, 0, 2, 14),
            // vrgather.vi v17, v5, 3 -> [8, 8, 8, 8]
            vop(0x0C, true, 5, 3, 3, 17),
            // vmv.x.s x15, v17 -> 8
            vop(0x10, true, 17, 0, 2, 15),
            // Widening vwmul.vv v18(m2), v5, v4 -> e64 [50, 72, 98, 128]
            vop(0x3B, true, 5, 4, 2, 18),
            // Switch to e64, m2 to read v18[0] via vmv.x.s
            vsetivli(0, 4, vtypei(3, 1, true, true)), vop(0x10, true, 18, 0, 2, 16), // x16 = 50
            // Whole-reg move vmv1r.v v20, v5
            vop(0x27, true, 5, 0, 3, 20),
            // Scalar-to-vec vmv.s.x v21, x4
            vop(0x10, true, 0, 4, 6, 21), vop(0x10, true, 21, 0, 2, 17), // x17 = 0x1234_5678
            ecall() };

        RunResult r = run3Way("Vector ALU/mask/perm/red/wide", code, init, CsrFile.MSTATUS_VS_INITIAL, RiscVCpu.PRIV_M,
            null, 0);
        assertEquals(2L, r.javaCpu.getReg(10));
        assertEquals(1L, r.javaCpu.getReg(11));
        assertEquals(26L, r.javaCpu.getReg(12));
        assertEquals(7L, r.javaCpu.getReg(13));
        assertEquals(6L, r.javaCpu.getReg(14));
        assertEquals(8L, r.javaCpu.getReg(15));
        assertEquals(50L, r.javaCpu.getReg(16));
        assertEquals(0x1234_5678L, r.javaCpu.getReg(17));
    }

    // -------------------------------------------------------------------------
    // Test 7: NBT snapshot round-trip of v0..v31 + vector CSRs + mstatus.VS
    // -------------------------------------------------------------------------

    @Test
    public void testVectorNbtSaveLoadRoundTrip() throws Exception {
        RamMemory ram1 = new RamMemory(BASE, 64 * 1024);
        RiscVCpu cpu1 = new RiscVCpu(ram1);
        cpu1.reset(BASE);
        cpu1.getCsrs()
            .setMisa(CsrFile.MISA_RV64GCV);
        cpu1.getCsrs()
            .setMstatus(CsrFile.MSTATUS_VS_DIRTY);
        cpu1.getCsrs()
            .setVstart(3L);
        cpu1.getCsrs()
            .setVcsr(5);
        cpu1.getCsrs()
            .setVl(11L);
        cpu1.getCsrs()
            .setVtype(0xC8L);
        long[] orig = new long[64];
        for (int i = 0; i < 64; i++) {
            orig[i] = 0x0123_4567_89AB_CDE0L ^ ((long) i * 0x1000_0001_0000_0001L);
            cpu1.getVectorUnit()
                .setRawLong(i, orig[i]);
        }

        NBTTagCompound tag = new NBTTagCompound();
        cpu1.save(tag);

        RamMemory ram2 = new RamMemory(BASE, 64 * 1024);
        RiscVCpu cpu2 = new RiscVCpu(ram2);
        cpu2.load(tag);

        assertEquals(cpu1.getCsrs()
            .getMstatus(),
            cpu2.getCsrs()
                .getMstatus());
        assertEquals(3L, cpu2.getCsrs()
            .getVstart());
        assertEquals(5, cpu2.getCsrs()
            .getVcsr());
        assertEquals(11L, cpu2.getCsrs()
            .getVl());
        assertEquals(0xC8L, cpu2.getCsrs()
            .getVtype());
        for (int i = 0; i < 64; i++) {
            assertEquals("restored vreg word " + i, orig[i], cpu2.getVectorUnit()
                .getRawLong(i));
        }
    }

    @Test
    public void testCorruptVlAboveVlmaxAndWideAddOverflowSafe() throws Exception {
        // 1. Corrupt vl > vlmax loaded via NBT must clamp safely in Java + C + JIT without OOB crash
        RamMemory ram = new RamMemory(BASE, 64 * 1024);
        RiscVCpu cpu = new RiscVCpu(ram);
        cpu.reset(BASE);
        cpu.getCsrs().setMisa(CsrFile.MISA_RV64GCV);
        cpu.getCsrs().setMstatus(CsrFile.MSTATUS_VS_DIRTY);
        cpu.getCsrs().setVtype(0x10L); // e32, m1 -> vlmax = 4
        cpu.getCsrs().setVl(999L); // > VLEN!
        NBTTagCompound badNbt = new NBTTagCompound();
        cpu.save(badNbt);
        RiscVCpu loaded = new RiscVCpu(new RamMemory(BASE, 64 * 1024));
        loaded.load(badNbt);
        assertEquals("CsrFile.load must clamp vl to VLEN (128)", VectorUnit.VLEN, loaded.getCsrs().getVl());

        // Execute vadd.vv with vl=128 > vlmax=4 (e32, m1): must clamp to vlmax=4 safely with zero OOB!
        int[] addProg = new int[] {
            vop(0x00, true, 2, 1, 0, 3), // vadd.vv v3, v2, v1
            ecall()
        };
        for (int i = 0; i < addProg.length; i++) {
            loaded.getRam().write32(BASE + (long) i * 4L, addProg[i]);
        }
        loaded.setPc(BASE);
        loaded.getVectorUnit().setRawLong(2, 0x0000_0001_0000_0002L);
        loaded.getVectorUnit().setRawLong(4, 0x0000_0003_0000_0004L);
        loaded.step();
        assertEquals(0x0000_0004_0000_0006L, loaded.getVectorUnit().getRawLong(6));

        // 2. 3-way parity on vwadd.wv / vwsub.wv at SEW=32 with INT64_MAX/INT64_MIN wrap + huge strided load (vl=1)
        int[] prog = new int[] {
            // x10 = 0x7FFF_FFFF_FFFF_FFFF (huge stride & INT64_MAX)
            addi(10, 0, -1),
            0x0015_5513, // srli x10, x10, 1 -> 0x7FFF_FFFF_FFFF_FFFF
            // vsetivli x0, 2, e64, m2 -> fill v4..v5 with INT64_MAX
            vsetivli(0, 2, vtypei(3, 1, false, false)),
            vop(0x17, true, 0, 10, 4, 4), // vmv.v.x v4, x10 (INT64_MAX in v4[0..1])
            // vsetivli x0, 2, e32, m1 -> fill v2 with +1, then vwadd.wv v6, v4, v2 (wraps INT64_MAX+1!)
            vsetivli(0, 2, vtypei(2, 0, false, false)),
            vop(0x17, true, 0, 1, 3, 2), // vmv.v.i v2, 1
            vop(0x35, true, 4, 2, 2, 6), // vwadd.wv v6, v4, v2 (INT64_MAX + 1 -> INT64_MIN)
            vop(0x37, true, 6, 2, 2, 8), // vwsub.wv v8, v6, v2 (INT64_MIN - 1 -> INT64_MAX)
            // Strided load (EEW=32 -> width=6) with huge stride (x10 = INT64_MAX) and vl=1 from x11 = DATA_BASE
            vsetivli(0, 1, vtypei(2, 0, false, false)),
            vlse(10, 11, 10, 6, true), // vlse32.v v10, (x11), x10
            ecall()
        };
        long[] initRegs = new long[32];
        initRegs[11] = DATA_BASE;
        RunResult r = run3Way("corruptVlAndWideOverflow", prog, initRegs, CsrFile.MSTATUS_VS_INITIAL, 3,
            new RamInitializer() {

                @Override
                public void init(RamMemory m, RiscVCpu c) throws TrapException {
                    m.write32(DATA_BASE, 0xCAFE_BABE);
                }
            }, 0);
        assertEquals(Long.MIN_VALUE, r.javaCpu.getVectorUnit().getRawLong(12)); // v6[0] = INT64_MIN
        assertEquals(Long.MAX_VALUE, r.javaCpu.getVectorUnit().getRawLong(16)); // v8[0] = INT64_MAX
        assertEquals(0xCAFE_BABEL, r.javaCpu.getVectorUnit().getRawLong(20) & 0xFFFF_FFFFL);
    }
}
