package com.ocriscv.cpu;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.oc.BiosAndRiscOsBootTest;
import com.ocriscv.oc.RealLinuxBootTest;
import com.ocriscv.oc.RiscVArchitecture;

import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;

/**
 * 3-way differential parity (Pure-Java vs JNI C-Interpreter vs JNI x86_64 TCG-JIT),
 * self-modifying code (SMC) invalidation, cross-backend NBT persistence, full-architecture boot,
 * and 20M-instruction performance benchmark tests.
 */
public class NativeCpuParityTest {

    private static final long BASE = RamMemory.RAM_BASE;

    // -------------------------------------------------------------------------
    // Instruction encoding helpers
    // -------------------------------------------------------------------------

    private static int encR(int opcode, int rd, int f3, int rs1, int rs2, int f7) {
        return (f7 << 25) | (rs2 << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | opcode;
    }

    private static int encI(int opcode, int rd, int f3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | opcode;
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

    private static int encU(int opcode, int rd, int imm32) {
        return (imm32 & 0xFFFF_F000) | (rd << 7) | opcode;
    }

    private static int encJ(int rd, int imm) {
        int b20 = (imm >>> 20) & 1;
        int b10_1 = (imm >>> 1) & 0x3FF;
        int b11 = (imm >>> 11) & 1;
        int b19_12 = (imm >>> 12) & 0xFF;
        return (b20 << 31) | (b10_1 << 21) | (b11 << 20) | (b19_12 << 12) | (rd << 7) | 0x6F;
    }

    private static int encR4(int opcode, int rd, int rm, int rs1, int rs2, int fmt, int rs3) {
        return (rs3 << 27) | (fmt << 25) | (rs2 << 20) | (rs1 << 15) | (rm << 12) | (rd << 7) | opcode;
    }

    private static int encAmo(int f5, int f3, int rd, int rs1, int rs2) {
        return (f5 << 27) | (rs2 << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | 0x2F;
    }

    private static int encCsr(int f3, int rd, int rs1, int csr) {
        return ((csr & 0xFFF) << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | 0x73;
    }

    private static void writeWords(RamMemory ram, long startAddr, int... words) throws TrapException {
        long addr = startAddr;
        for (int i = 0; i < words.length; i++) {
            ram.write32(addr, words[i]);
            addr += 4L;
        }
    }

    private static void writeHalfs(RamMemory ram, long startAddr, int... halfs) throws TrapException {
        long addr = startAddr;
        for (int i = 0; i < halfs.length; i++) {
            ram.write16(addr, halfs[i]);
            addr += 2L;
        }
    }

    private static void assertCpuStateEquals(String label, RiscVCpu expected, RiscVCpu actual) {
        assertEquals(label + " PC", expected.getPc(), actual.getPc());
        assertEquals(label + " privilege", expected.getPrivilege(), actual.getPrivilege());
        assertEquals(label + " hostSbi", expected.isHostSbiEnabled(), actual.isHostSbiEnabled());
        assertEquals(label + " resValid", expected.isReservationValid(), actual.isReservationValid());
        assertEquals(label + " resAddr", expected.getReservationAddr(), actual.getReservationAddr());
        for (int i = 0; i < 32; i++) {
            assertEquals(label + " x" + i, expected.getReg(i), actual.getReg(i));
        }
        for (int i = 0; i < 32; i++) {
            assertEquals(
                label + " f" + i,
                expected.getFpUnit()
                    .getRawReg(i),
                actual.getFpUnit()
                    .getRawReg(i));
        }
        CsrFile ec = expected.getCsrs();
        CsrFile ac = actual.getCsrs();
        assertEquals(label + " mstatus", ec.getMstatus(), ac.getMstatus());
        assertEquals(label + " misa", ec.getMisa(), ac.getMisa());
        assertEquals(label + " medeleg", ec.getMedeleg(), ac.getMedeleg());
        assertEquals(label + " mideleg", ec.getMideleg(), ac.getMideleg());
        assertEquals(label + " mie", ec.getMie(), ac.getMie());
        assertEquals(label + " mtvec", ec.getMtvec(), ac.getMtvec());
        assertEquals(label + " mcounteren", ec.getMcounteren(), ac.getMcounteren());
        assertEquals(label + " mscratch", ec.getMscratch(), ac.getMscratch());
        assertEquals(label + " mepc", ec.getMepc(), ac.getMepc());
        assertEquals(label + " mcause", ec.getMcause(), ac.getMcause());
        assertEquals(label + " mtval", ec.getMtval(), ac.getMtval());
        assertEquals(label + " mip", ec.getMip(), ac.getMip());
        assertEquals(label + " mcycle", ec.getMcycle(), ac.getMcycle());
        assertEquals(label + " minstret", ec.getMinstret(), ac.getMinstret());
        assertEquals(label + " stvec", ec.getStvec(), ac.getStvec());
        assertEquals(label + " scounteren", ec.getScounteren(), ac.getScounteren());
        assertEquals(label + " sscratch", ec.getSscratch(), ac.getSscratch());
        assertEquals(label + " sepc", ec.getSepc(), ac.getSepc());
        assertEquals(label + " scause", ec.getScause(), ac.getScause());
        assertEquals(label + " stval", ec.getStval(), ac.getStval());
        assertEquals(label + " satp", ec.getSatp(), ac.getSatp());
        assertEquals(label + " fcsr", ec.getFcsr(), ac.getFcsr());
    }

    private static int outcomeToExitCode(RiscVCpu.StepOutcome outcome) {
        switch (outcome) {
            case CONTINUE:
                return NativeCpuBridge.EXIT_BUDGET;
            case ECALL:
                return NativeCpuBridge.EXIT_ECALL;
            case SBI_ECALL:
                return NativeCpuBridge.EXIT_SBI_ECALL;
            case WFI:
                return NativeCpuBridge.EXIT_WFI;
            case UNHANDLED_TRAP:
                return NativeCpuBridge.EXIT_UNHANDLED_TRAP;
            default:
                throw new AssertionError("Unknown outcome: " + outcome);
        }
    }

    private interface ProgramSetup {

        void setup(RamMemory ram, RiscVCpu cpu) throws Exception;
    }

    private static RiscVCpu runDifferentialTest(String label, int ramSize, int maxSteps, long checkAddr, int checkLen,
        ProgramSetup setup) throws Exception {
        // 1. Pure-Java run
        RamMemory javaRam = new RamMemory(BASE, ramSize);
        RiscVCpu javaCpu = new RiscVCpu(javaRam);
        setup.setup(javaRam, javaCpu);
        int javaExit = NativeCpuBridge.EXIT_BUDGET;
        for (int i = 0; i < maxSteps; i++) {
            RiscVCpu.StepOutcome out = javaCpu.step();
            if (out != RiscVCpu.StepOutcome.CONTINUE) {
                javaExit = outcomeToExitCode(out);
                break;
            }
        }

        // 2. JNI C-Interpreter run (enableNativeJit = false)
        NativeExecutionSession interpSession = new NativeExecutionSession(BASE, ramSize);
        try {
            interpSession.setJitEnabled(false);
            assertFalse(label + " JNI-Interp must have JIT inactive", interpSession.isJitActive());

            RamMemory interpRam = new RamMemory(BASE, ramSize);
            interpRam.attachNativeHandle(interpSession.getHandle());
            RiscVCpu interpCpu = new RiscVCpu(interpRam);
            setup.setup(interpRam, interpCpu);
            interpSession.pushCpuStateToNative(interpCpu);

            NativeExecutionSession.SliceResult res = interpSession
                .runBatch(interpCpu, interpCpu.getBus(), null, null, maxSteps, 0L);

            assertEquals(label + " [JNI-Interp] exitCode", javaExit, res.exitCode);
            assertCpuStateEquals(label + " [JNI-Interp]", javaCpu, interpCpu);
            if (checkLen > 0) {
                assertArrayEquals(
                    label + " [JNI-Interp] RAM",
                    javaRam.readBytes(checkAddr, checkLen),
                    interpRam.readBytes(checkAddr, checkLen));
            }
            interpRam.detachNativeHandle();
        } finally {
            interpSession.close();
        }

        // 3. JNI x86_64 TCG-JIT run (enableNativeJit = true)
        NativeExecutionSession jitSession = new NativeExecutionSession(BASE, ramSize);
        try {
            jitSession.setJitEnabled(true);
            assertTrue(label + " JNI-JIT must be active on x86_64", jitSession.isJitActive());

            RamMemory jitRam = new RamMemory(BASE, ramSize);
            jitRam.attachNativeHandle(jitSession.getHandle());
            RiscVCpu jitCpu = new RiscVCpu(jitRam);
            setup.setup(jitRam, jitCpu);
            jitSession.pushCpuStateToNative(jitCpu);

            NativeExecutionSession.SliceResult res = jitSession
                .runBatch(jitCpu, jitCpu.getBus(), null, null, maxSteps, 0L);

            assertTrue(label + " JNI-JIT must remain active", jitSession.isJitActive());
            assertTrue(
                label + " JNI-JIT must compile at least 1 translation block, got " + jitSession.getJitCompiledBlocks(),
                jitSession.getJitCompiledBlocks() > 0);
            assertEquals(label + " [JNI-JIT] exitCode", javaExit, res.exitCode);
            assertCpuStateEquals(label + " [JNI-JIT]", javaCpu, jitCpu);
            if (checkLen > 0) {
                assertArrayEquals(
                    label + " [JNI-JIT] RAM",
                    javaRam.readBytes(checkAddr, checkLen),
                    jitRam.readBytes(checkAddr, checkLen));
            }
            jitRam.detachNativeHandle();
        } finally {
            jitSession.close();
        }

        return javaCpu;
    }

    // -------------------------------------------------------------------------
    // 1. NativeLoader availability
    // -------------------------------------------------------------------------

    @Test
    public void testNativeLoaderIsAvailableOnLinuxX64() {
        assertTrue("Native JNI library must load cleanly on Linux x86_64", NativeLoader.isAvailable());
        String info = NativeLoader.getLoadedLibraryInfo();
        assertTrue("Expected JNI backend info, got: " + info, info.contains("JNI"));
    }

    @Test
    public void testRiscVArchitectureNativeJitFlag() {
        final MachineHost host = (MachineHost) Proxy.newProxyInstance(
            MachineHost.class.getClassLoader(),
            new Class<?>[] { MachineHost.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("internalComponents".equals(method.getName())) {
                        return Collections.<ItemStack>emptyList();
                    }
                    return null;
                }
            });
        final Machine machine = (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("host".equals(method.getName())) {
                        return host;
                    }
                    return null;
                }
            });

        boolean prevAccel = OcRiscVConfig.enableNativeAccelerator;
        boolean prevJit = OcRiscVConfig.enableNativeJit;
        try {
            // Mode 1: JNI + TCG-JIT
            OcRiscVConfig.enableNativeAccelerator = true;
            OcRiscVConfig.enableNativeJit = true;
            RiscVArchitecture archJit = new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> components) {
                    return 64 * 1024;
                }
            };
            assertTrue(archJit.initialize());
            assertTrue(archJit.isNativeAccelerated());
            assertTrue(archJit.isNativeJitActive());
            NBTTagCompound saved = new NBTTagCompound();
            archJit.save(saved);
            archJit.close();
            assertFalse(archJit.isNativeAccelerated());
            assertFalse(archJit.isNativeJitActive());

            // Mode 2: JNI C-Interpreter (JIT disabled) + load() applies enableNativeJit=false
            OcRiscVConfig.enableNativeAccelerator = true;
            OcRiscVConfig.enableNativeJit = false;
            RiscVArchitecture archInterp = new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> components) {
                    return 64 * 1024;
                }
            };
            archInterp.load(saved);
            assertTrue(archInterp.isNativeAccelerated());
            assertFalse(archInterp.isNativeJitActive());
            archInterp.close();

            // Mode 3: Pure-Java
            OcRiscVConfig.enableNativeAccelerator = false;
            OcRiscVConfig.enableNativeJit = true;
            RiscVArchitecture archJava = new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> components) {
                    return 64 * 1024;
                }
            };
            assertTrue(archJava.initialize());
            assertFalse(archJava.isNativeAccelerated());
            assertFalse(archJava.isNativeJitActive());
            archJava.close();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevAccel;
            OcRiscVConfig.enableNativeJit = prevJit;
        }
    }

    // -------------------------------------------------------------------------
    // 2. Differential parity: RV64I + RV64M + RV64A
    // -------------------------------------------------------------------------

    @Test
    public void testDifferentialParityRv64ima() throws Exception {
        final long dataAddr = BASE + 0x1000L;
        runDifferentialTest("RV64IMA", 64 * 1024, 500, dataAddr, 128, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.setReg(1, 0x8000_0000_0000_0001L);
                cpu.setReg(2, 0xFFFF_FFFF_FFFF_FFFFL);
                cpu.setReg(3, 0x1234_5678_9ABC_DEF0L);
                cpu.setReg(4, 0xFED0_CBA9_8765_4321L);
                cpu.setReg(5, Long.MIN_VALUE);
                cpu.setReg(6, 0L);
                cpu.setReg(7, dataAddr);

                ram.write64(dataAddr, 0x1122_3344_5566_7788L);
                ram.write32(dataAddr + 16L, 0x8000_0005);

                writeWords(
                    ram,
                    BASE,
                    // RV64M 128-bit high multiplies & signed/unsigned divisions
                    encR(0x33, 8, 0, 3, 4, 0x01), // mul x8, x3, x4
                    encR(0x33, 9, 1, 3, 4, 0x01), // mulh x9, x3, x4
                    encR(0x33, 10, 2, 1, 4, 0x01), // mulhsu x10, x1, x4
                    encR(0x33, 11, 3, 1, 4, 0x01), // mulhu x11, x1, x4
                    encR(0x33, 12, 4, 5, 2, 0x01), // div x12, MIN, -1 -> MIN
                    encR(0x33, 13, 6, 5, 2, 0x01), // rem x13, MIN, -1 -> 0
                    encR(0x33, 14, 5, 3, 6, 0x01), // divu x14, x3, 0 -> -1
                    encR(0x33, 15, 7, 3, 6, 0x01), // remu x15, x3, 0 -> x3
                    encR(0x3B, 16, 4, 5, 2, 0x01), // divw x16
                    encR(0x3B, 17, 6, 1, 3, 0x01), // remw x17
                    encI(0x1B, 18, 0, 1, -7), // addiw x18, x1, -7
                    encI(0x1B, 19, 5, 1, 0x403), // sraiw x19, x1, 3
                    // RV64A LR.D / SC.D success
                    encAmo(0x02, 3, 20, 7, 0), // lr.d x20, (x7)
                    encAmo(0x03, 3, 21, 7, 3), // sc.d x21, x3, (x7) -> 0
                    // RV64A LR.D invalidated by store -> SC.D fails (returns 1)
                    encAmo(0x02, 3, 22, 7, 0), // lr.d x22, (x7)
                    encS(0x23, 3, 7, 4, 0), // sd x4, 0(x7) (invalidates reservation)
                    encAmo(0x03, 3, 23, 7, 1), // sc.d x23, x1, (x7) -> 1
                    // RV64A AMO.D + AMO.W
                    encAmo(0x00, 3, 24, 7, 1), // amoadd.d x24, x1, (x7)
                    encAmo(0x10, 3, 25, 7, 5), // amomin.d x25, x5, (x7)
                    encAmo(0x1C, 3, 26, 7, 2), // amomaxu.d x26, x2, (x7)
                    encI(0x13, 27, 0, 7, 16), // addi x27, x7, 16
                    encAmo(0x04, 2, 28, 27, 3), // amoxor.w x28, x3, (x27)
                    encAmo(0x14, 2, 29, 27, 2), // amomax.w x29, x2, (x27)
                    // Unaligned load/store
                    encS(0x23, 3, 7, 3, 35), // sd x3, 35(x7)
                    encI(0x03, 30, 3, 7, 35), // ld x30, 35(x7)
                    encI(0x03, 31, 6, 7, 37), // lwu x31, 37(x7)
                    0x0000_0073 // ecall
                );
            }
        });
    }

    // -------------------------------------------------------------------------
    // 3. Differential parity: RV64F + RV64D + RV64C/DC
    // -------------------------------------------------------------------------

    @Test
    public void testDifferentialParityRv64fdc() throws Exception {
        final long dataAddr = BASE + 0x2000L;
        runDifferentialTest("RV64FDC", 64 * 1024, 500, dataAddr, 128, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.setReg(2, dataAddr + 64L); // sp for C.FSDSP / C.FLDSP
                cpu.setReg(8, dataAddr); // s0/x8 for C.FLD / C.FSD / C.ADDIW
                cpu.setReg(9, 0xFFFF_FFFF_8000_0001L);
                cpu.setReg(10, 0x0000_0000_4049_0FDBL); // float ~3.1415927f
                cpu.setReg(11, Double.doubleToRawLongBits(2.5));
                cpu.setReg(12, Double.doubleToRawLongBits(-0.0));
                cpu.setReg(13, Double.doubleToRawLongBits(+0.0));
                cpu.setReg(14, Double.doubleToRawLongBits(Double.NaN));

                writeWords(
                    ram,
                    BASE,
                    // FMV.W.X (NaN-boxing), FMV.D.X
                    encR(0x53, 1, 0, 10, 0, 0x78), // fmv.w.x f1, x10
                    encR(0x53, 2, 0, 11, 0, 0x79), // fmv.d.x f2, x11 (2.5)
                    encR(0x53, 3, 0, 12, 0, 0x79), // fmv.d.x f3, x12 (-0.0)
                    encR(0x53, 4, 0, 13, 0, 0x79), // fmv.d.x f4, x13 (+0.0)
                    encR(0x53, 5, 0, 14, 0, 0x79), // fmv.d.x f5, x14 (NaN)
                    // FADD.D, FMUL.D, FDIV.D, FSQRT.D, FMADD.D
                    encR(0x53, 6, 0, 2, 2, 0x01), // fadd.d f6, f2, f2 (5.0)
                    encR(0x53, 7, 0, 6, 2, 0x09), // fmul.d f7, f6, f2 (12.5)
                    encR(0x53, 8, 0, 7, 2, 0x0D), // fdiv.d f8, f7, f2 (5.0)
                    encR(0x53, 9, 0, 6, 0, 0x2D), // fsqrt.d f9, f6
                    encR4(0x43, 10, 0, 2, 6, 1, 8), // fmadd.d f10, f2, f6, f8 (17.5)
                    // FMIN.D / FMAX.D signed-zero & single-NaN semantics
                    encR(0x53, 11, 0, 3, 4, 0x15), // fmin.d f11, -0.0, +0.0 -> -0.0
                    encR(0x53, 12, 1, 3, 4, 0x15), // fmax.d f12, -0.0, +0.0 -> +0.0
                    encR(0x53, 13, 0, 5, 2, 0x15), // fmin.d f13, NaN, 2.5 -> 2.5
                    // FCVT & FMV.X.W sign-extension & FCLASS
                    encR(0x53, 15, 1, 10, 0, 0x61), // fcvt.w.d x15, f10, rtz -> 17
                    encR(0x53, 16, 1, 5, 3, 0x61), // fcvt.lu.d x16, NaN -> -1 (NV flag)
                    encR(0x53, 17, 0, 1, 0, 0x70), // fmv.x.w x17, f1 (sign-extended)
                    encR(0x53, 18, 1, 3, 0, 0x71), // fclass.d x18, -0.0 -> bit 3
                    encR(0x53, 19, 2, 3, 4, 0x51), // feq.d x19, -0.0, +0.0 -> 1
                    // FLW / FSW / FLD / FSD
                    encS(0x27, 2, 8, 1, 0), // fsw f1, 0(x8)
                    encI(0x07, 14, 2, 8, 0), // flw f14, 0(x8)
                    encS(0x27, 3, 8, 10, 8), // fsd f10, 8(x8)
                    encI(0x07, 15, 3, 8, 8) // fld f15, 8(x8)
                );

                // Append RV64C + RV64DC compressed instructions right after the 22 32-bit instructions (BASE + 88)
                long cBase = BASE + 22L * 4L;
                // C.ADDIW x9, 5: funct3=001, imm[5]=0, rd=9, imm[4:0]=5, op=01 -> 0x2495
                int cAddiw = (1 << 13) | (9 << 7) | (5 << 2) | 0x1;
                // C.FSD f10 (rs2'=2), 16(x8 / rs1'=0): funct3=101, uimm[5:3]=2, rs1'=0, uimm[7:6]=0, rs2'=2, op=00
                int cFsd = (5 << 13) | (2 << 10) | (0 << 7) | (0 << 5) | (2 << 2) | 0x0;
                // C.FLD f11 (rd'=3), 16(x8 / rs1'=0): funct3=001, uimm[5:3]=2, rs1'=0, uimm[7:6]=0, rd'=3, op=00
                int cFld = (1 << 13) | (2 << 10) | (0 << 7) | (0 << 5) | (3 << 2) | 0x0;
                // C.FSDSP f15, 8(sp): funct3=101, uimm[5:3]=1, uimm[8:6]=0, rs2=15, op=10
                int cFsdsp = (5 << 13) | (1 << 10) | (15 << 2) | 0x2;
                // C.FLDSP f16, 8(sp): funct3=001, uimm[5]=0, rd=16, uimm[4:3]=1, uimm[8:6]=0, op=10
                int cFldsp = (1 << 13) | (16 << 7) | (1 << 5) | 0x2;

                writeHalfs(ram, cBase, cAddiw, cFsd, cFld, cFsdsp, cFldsp);
                // 32-bit ECALL at cBase + 10 (halfword-aligned!)
                ram.write32(cBase + 10L, 0x0000_0073);
            }
        });
    }

    // -------------------------------------------------------------------------
    // 4. Differential parity: Sv39 MMU (4 KiB & 2 MiB superpages) + M/S/U traps + SRET/MRET
    // -------------------------------------------------------------------------

    @Test
    public void testDifferentialParitySv39MmuAndPrivilegeTraps() throws Exception {
        final int ramSize = 4 * 1024 * 1024; // 4 MiB so we have a 2 MiB-aligned region at BASE + 2 MiB
        final long rootPt = BASE + 0x0010_0000L;
        final long l1Pt = BASE + 0x0010_1000L;
        final long l0Pt = BASE + 0x0010_2000L;
        final long sCodePa = BASE + 0x0010_4000L;
        final long sTrapPa = BASE + 0x0010_5000L;
        final long uCodePa = BASE + 0x0010_6000L;
        final long superPagePa = BASE + 0x0020_0000L; // 2 MiB aligned!
        final long dataPa = superPagePa + 0x0100L;

        // Virtual addresses:
        // - Identity-map 1 GiB gigapage at 0x8000_0000 for S-mode code & trap handler (vpn2 = 2)
        // - Map 4 KiB user page at VA 0x0000_4000 (vpn2=0, vpn1=0, vpn0=4) -> uCodePa (U+R+X)
        // - Map 2 MiB superpage at VA 0x0020_0000 (vpn2=0, vpn1=1) -> superPagePa (U+R+W)
        final long uCodeVa = 0x0000_0000_0000_4000L;
        final long superPageVa = 0x0000_0000_0020_0000L;

        runDifferentialTest("Sv39+Traps", ramSize, 500, dataPa, 32, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);

                long pteFlagsS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                long pteFlagsUCode = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_X | Mmu.PTE_U | Mmu.PTE_A;
                long pteFlagsUData = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_U | Mmu.PTE_A | Mmu.PTE_D;

                // Root L2 entries:
                // vpn2=0 -> pointer to l1Pt
                ram.write64(rootPt + 0L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                // vpn2=2 (0x8000_0000..0xBFFF_FFFF) -> 1 GiB gigapage identity map
                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteFlagsS);

                // L1 entries under vpn2=0:
                // vpn1=0 -> pointer to l0Pt
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);
                // vpn1=1 (0x0020_0000..0x003F_FFFF) -> 2 MiB superpage at superPagePa
                ram.write64(l1Pt + 1L * 8L, ((superPagePa >>> 12) << 10) | pteFlagsUData);

                // L0 entry under vpn2=0, vpn1=0:
                // vpn0=4 (0x0000_4000) -> 4 KiB page at uCodePa
                ram.write64(l0Pt + 4L * 8L, ((uCodePa >>> 12) << 10) | pteFlagsUCode);

                long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);

                // Pre-load register constants for M-mode bootstrap
                cpu.setReg(1, sCodePa);
                cpu.setReg(2, sTrapPa);
                cpu.setReg(3, uCodeVa);
                cpu.setReg(4, superPageVa + 0x0100L);
                cpu.setReg(5, satpVal);
                cpu.setReg(6, 1L << TrapException.CAUSE_ECALL_U); // medeleg: delegate U-mode ECALL to S-mode
                cpu.setReg(7, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL | CsrFile.MSTATUS_SUM);

                // M-mode code at BASE: delegate ECALL_U, set stvec, set satp, MRET to S-mode
                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 6, CsrFile.CSR_MEDELEG), // csrw medeleg, x6
                    encCsr(1, 0, 2, CsrFile.CSR_STVEC), // csrw stvec, x2
                    encCsr(1, 0, 5, CsrFile.CSR_SATP), // csrw satp, x5
                    0x1200_0073, // sfence.vma
                    encCsr(1, 0, 1, CsrFile.CSR_MEPC), // csrw mepc, x1
                    encCsr(1, 0, 7, CsrFile.CSR_MSTATUS), // csrw mstatus, x7 (MPP=S, SUM=1)
                    0x3020_0073 // mret -> enters S-mode at sCodePa!
                );

                // S-mode code at sCodePa: write sentinel via 2 MiB superpage VA (SUM=1), then SRET to U-mode at uCodeVa
                writeWords(
                    ram,
                    sCodePa,
                    encI(0x13, 10, 0, 0, 0x55), // addi x10, x0, 0x55
                    encS(0x23, 3, 4, 10, 0), // sd x10, 0(x4) (writes to superPagePa + 0x100)
                    encCsr(1, 0, 3, CsrFile.CSR_SEPC), // csrw sepc, x3 (uCodeVa)
                    encI(0x13, 11, 0, 0, (int) CsrFile.MSTATUS_SPP),
                    encCsr(3, 0, 11, CsrFile.CSR_SSTATUS), // csrc sstatus, SPP (SPP=U)
                    0x1020_0073 // sret -> enters U-mode at uCodeVa!
                );

                // U-mode code at uCodePa (mapped at uCodeVa): read from 2 MiB superpage, add 0x22, store back, ECALL!
                writeWords(
                    ram,
                    uCodePa,
                    encI(0x03, 12, 3, 4, 0), // ld x12, 0(x4) -> 0x55
                    encI(0x13, 12, 0, 12, 0x22), // addi x12, x12, 0x22 -> 0x77
                    encS(0x23, 3, 4, 12, 8), // sd x12, 8(x4)
                    0x0000_0073 // ecall (traps to S-mode stvec!)
                );

                // S-mode trap handler at sTrapPa: read scause/sepc/sstatus, verify via regs, then WFI to exit cleanly
                writeWords(
                    ram,
                    sTrapPa,
                    encCsr(2, 20, 0, CsrFile.CSR_SCAUSE), // csrr x20, scause (8)
                    encCsr(2, 21, 0, CsrFile.CSR_SEPC), // csrr x21, sepc (uCodeVa + 12)
                    encCsr(2, 22, 0, CsrFile.CSR_SSTATUS), // csrr x22, sstatus
                    encI(0x03, 23, 3, 4, 8), // ld x23, 8(x4) -> 0x77
                    0x1050_0073 // wfi
                );
            }
        });
    }

    // -------------------------------------------------------------------------
    // 5. Differential parity: Self-Modifying Code (SMC) TB invalidation
    // -------------------------------------------------------------------------

    @Test
    public void testDifferentialParitySelfModifyingCode() throws Exception {
        final long patchAddr = BASE + 0x100L; // Same 4 KiB code page as BASE!
        final int insnAdd1 = encI(0x13, 10, 0, 10, 1); // addi x10, x10, 1
        final int insnAdd100 = encI(0x13, 10, 0, 10, 100); // addi x10, x10, 100
        final int insnSub7 = encI(0x13, 10, 0, 10, -7); // addi x10, x10, -7
        final int insnRet = encI(0x67, 0, 0, 1, 0); // jalr x0, x1, 0

        RiscVCpu refCpu = runDifferentialTest("SMC", 64 * 1024, 2000, patchAddr, 16, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.setReg(5, patchAddr);
                cpu.setReg(6, insnAdd100 & 0xFFFF_FFFFL);
                cpu.setReg(7, insnSub7 & 0xFFFF_FFFFL);
                cpu.setReg(10, 0L);

                // Initial target routine on the same 4 KiB code page
                writeWords(ram, patchAddr, insnAdd1, insnRet);

                // Caller:
                // Phase 1: call patchAddr 5 times -> x10 = 5
                // Phase 2: overwrite instruction at patchAddr with `addi x10, x10, 100` (NO FENCE.I!)
                // call patchAddr 5 times -> x10 = 505
                // Phase 3: overwrite instruction at patchAddr with `addi x10, x10, -7` (NO FENCE.I!)
                // call patchAddr 3 times -> x10 = 484
                writeWords(
                    ram,
                    BASE,
                    encI(0x13, 11, 0, 0, 5), // addi x11, x0, 5
                    // loop1 (BASE + 4):
                    encI(0x67, 1, 0, 5, 0), // jalr x1, x5, 0
                    encI(0x13, 11, 0, 11, -1), // addi x11, x11, -1
                    encB(1, 11, 0, -8), // bne x11, x0, -8
                    // Self-modify patchAddr -> addi x10, x10, 100
                    encS(0x23, 2, 5, 6, 0), // sw x6, 0(x5)
                    encI(0x13, 11, 0, 0, 5), // addi x11, x0, 5
                    // loop2 (BASE + 24):
                    encI(0x67, 1, 0, 5, 0), // jalr x1, x5, 0
                    encI(0x13, 11, 0, 11, -1), // addi x11, x11, -1
                    encB(1, 11, 0, -8), // bne x11, x0, -8
                    // Self-modify patchAddr -> addi x10, x10, -7
                    encS(0x23, 2, 5, 7, 0), // sw x7, 0(x5)
                    encI(0x13, 11, 0, 0, 3), // addi x11, x0, 3
                    // loop3 (BASE + 44):
                    encI(0x67, 1, 0, 5, 0), // jalr x1, x5, 0
                    encI(0x13, 11, 0, 11, -1), // addi x11, x11, -1
                    encB(1, 11, 0, -8), // bne x11, x0, -8
                    0x0000_0073 // ecall
                );
            }
        });

        assertEquals("SMC final accumulator x10", 484L, refCpu.getReg(10));
    }

    // -------------------------------------------------------------------------
    // 6. Full RiscVArchitecture boot parity (Linux + BIOS/RiscOS) across all 3 modes
    // -------------------------------------------------------------------------

    @Test
    public void testRealLinuxBootParityAllThreeModes() throws Exception {
        boolean prevAccel = OcRiscVConfig.enableNativeAccelerator;
        boolean prevJit = OcRiscVConfig.enableNativeJit;
        RealLinuxBootTest linuxTests = new RealLinuxBootTest();
        try {
            // Mode 1: JNI x86_64 TCG-JIT
            OcRiscVConfig.enableNativeAccelerator = true;
            OcRiscVConfig.enableNativeJit = true;
            linuxTests.testFullRv64gcLinuxImageBootUartPlicVirtioAndSbiShutdown();
            linuxTests.testGzippedImageInitrdCmdlineAndSysconReboot();

            // Mode 2: JNI C-Interpreter
            OcRiscVConfig.enableNativeAccelerator = true;
            OcRiscVConfig.enableNativeJit = false;
            linuxTests.testFullRv64gcLinuxImageBootUartPlicVirtioAndSbiShutdown();
            linuxTests.testGzippedImageInitrdCmdlineAndSysconReboot();

            // Mode 3: Pure-Java
            OcRiscVConfig.enableNativeAccelerator = false;
            OcRiscVConfig.enableNativeJit = false;
            linuxTests.testFullRv64gcLinuxImageBootUartPlicVirtioAndSbiShutdown();
            linuxTests.testGzippedImageInitrdCmdlineAndSysconReboot();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevAccel;
            OcRiscVConfig.enableNativeJit = prevJit;
        }
    }

    @Test
    public void testBiosAndRiscOsBootParityAllThreeModes() {
        boolean prevAccel = OcRiscVConfig.enableNativeAccelerator;
        boolean prevJit = OcRiscVConfig.enableNativeJit;
        BiosAndRiscOsBootTest biosTests = new BiosAndRiscOsBootTest();
        try {
            // Mode 1: JNI x86_64 TCG-JIT
            OcRiscVConfig.enableNativeAccelerator = true;
            OcRiscVConfig.enableNativeJit = true;
            biosTests.testEndToEndBiosBootsRiscOsAndRunsShellCommands();

            // Mode 2: JNI C-Interpreter
            OcRiscVConfig.enableNativeAccelerator = true;
            OcRiscVConfig.enableNativeJit = false;
            biosTests.testEndToEndBiosBootsRiscOsAndRunsShellCommands();

            // Mode 3: Pure-Java
            OcRiscVConfig.enableNativeAccelerator = false;
            OcRiscVConfig.enableNativeJit = false;
            biosTests.testEndToEndBiosBootsRiscOsAndRunsShellCommands();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevAccel;
            OcRiscVConfig.enableNativeJit = prevJit;
        }
    }

    // -------------------------------------------------------------------------
    // 6. Cross-backend NBT save/load parity (Native <-> Pure-Java)
    // -------------------------------------------------------------------------

    @Test
    public void testCrossBackendNbtSaveLoadParity() throws Exception {
        final int ramSize = 256 * 1024;
        final long page0Data = BASE + 0x0400L;
        final long page2Data = BASE + 0x20100L; // 3rd 64 KiB page (page index 2)

        int[] prog = new int[] { encI(0x13, 1, 0, 0, 10), // addi x1, x0, 10
            encI(0x13, 2, 0, 0, 0), // addi x2, x0, 0
            // loop (BASE + 8):
            encR(0x33, 2, 0, 2, 1, 0x00), // add x2, x2, x1
            encI(0x13, 1, 0, 1, -1), // addi x1, x1, -1
            encB(1, 1, 0, -8), // bne x1, x0, -8
            encS(0x23, 3, 5, 2, 0), // sd x2, 0(x5) (page0Data)
            encS(0x23, 3, 6, 2, 0), // sd x2, 0(x6) (page2Data)
            0x0000_0073 // ecall
        };

        // --- Direction A: Save from Native JNI mid-execution -> Load into Pure-Java and finish ---
        NBTTagCompound nativeSave = new NBTTagCompound();
        NativeExecutionSession sessionA = new NativeExecutionSession(BASE, ramSize);
        try {
            RamMemory nativeRam = new RamMemory(BASE, ramSize);
            nativeRam.attachNativeHandle(sessionA.getHandle());
            assertTrue(nativeRam.isNativeBacked());

            RiscVCpu nativeCpu = new RiscVCpu(nativeRam);
            nativeCpu.setReg(5, page0Data);
            nativeCpu.setReg(6, page2Data);
            nativeCpu.getFpUnit()
                .setDouble(3, 42.75);
            nativeCpu.getCsrs()
                .setMscratch(0xCAFE_BABE_1234_5678L);
            writeWords(nativeRam, BASE, prog);
            nativeRam.write64(page2Data + 16L, 0xDEAD_BEEF_F00D_1234L);
            assertEquals(2, nativeRam.getAllocatedPageCount());

            sessionA.pushCpuStateToNative(nativeCpu);
            // Execute only 12 instructions (mid-loop!)
            NativeExecutionSession.SliceResult mid = sessionA
                .runBatch(nativeCpu, nativeCpu.getBus(), null, null, 12, 0L);
            assertEquals(NativeCpuBridge.EXIT_BUDGET, mid.exitCode);

            nativeCpu.save(nativeSave);
            nativeRam.detachNativeHandle();
        } finally {
            sessionA.close();
        }

        // Load into Pure-Java and complete!
        RamMemory javaRamA = new RamMemory(BASE, ramSize);
        assertFalse(javaRamA.isNativeBacked());
        RiscVCpu javaCpuA = new RiscVCpu(javaRamA);
        javaCpuA.load(nativeSave);
        assertEquals(2, javaRamA.getAllocatedPageCount());
        assertEquals(0xDEAD_BEEF_F00D_1234L, javaRamA.read64(page2Data + 16L));
        assertEquals(
            Double.doubleToRawLongBits(42.75),
            javaCpuA.getFpUnit()
                .getRawReg(3));
        assertEquals(
            0xCAFE_BABE_1234_5678L,
            javaCpuA.getCsrs()
                .getMscratch());

        RiscVCpu.StepOutcome outA = RiscVCpu.StepOutcome.CONTINUE;
        for (int i = 0; i < 200 && outA == RiscVCpu.StepOutcome.CONTINUE; i++) {
            outA = javaCpuA.step();
        }
        assertEquals(RiscVCpu.StepOutcome.ECALL, outA);
        assertEquals(55L, javaCpuA.getReg(2));
        assertEquals(55L, javaRamA.read64(page0Data));
        assertEquals(55L, javaRamA.read64(page2Data));

        // --- Direction B: Save from Pure-Java mid-execution -> Load into Native JNI and finish ---
        NBTTagCompound javaSave = new NBTTagCompound();
        RamMemory javaRamB = new RamMemory(BASE, ramSize);
        RiscVCpu javaCpuB = new RiscVCpu(javaRamB);
        javaCpuB.setReg(5, page0Data);
        javaCpuB.setReg(6, page2Data);
        javaCpuB.getFpUnit()
            .setDouble(3, 42.75);
        javaCpuB.getCsrs()
            .setMscratch(0xCAFE_BABE_1234_5678L);
        writeWords(javaRamB, BASE, prog);
        javaRamB.write64(page2Data + 16L, 0xDEAD_BEEF_F00D_1234L);
        for (int i = 0; i < 12; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, javaCpuB.step());
        }
        javaCpuB.save(javaSave);

        NativeExecutionSession sessionB = new NativeExecutionSession(BASE, ramSize);
        try {
            RamMemory nativeRamB = new RamMemory(BASE, ramSize);
            nativeRamB.attachNativeHandle(sessionB.getHandle());
            RiscVCpu nativeCpuB = new RiscVCpu(nativeRamB);
            nativeCpuB.load(javaSave);
            assertEquals(2, nativeRamB.getAllocatedPageCount());
            assertEquals(0xDEAD_BEEF_F00D_1234L, nativeRamB.read64(page2Data + 16L));

            sessionB.pushCpuStateToNative(nativeCpuB);
            NativeExecutionSession.SliceResult endB = sessionB
                .runBatch(nativeCpuB, nativeCpuB.getBus(), null, null, 200, 0L);
            assertEquals(NativeCpuBridge.EXIT_ECALL, endB.exitCode);
            assertCpuStateEquals("CrossBackend-B", javaCpuA, nativeCpuB);
            assertEquals(55L, nativeRamB.read64(page0Data));
            assertEquals(55L, nativeRamB.read64(page2Data));

            // Also test native RamMemory zeroBytes frees full page & resize preserves content
            nativeRamB.zeroBytes(BASE + 0x20000L, RamMemory.PAGE_SIZE);
            assertEquals(1, nativeRamB.getAllocatedPageCount());
            nativeRamB.resize(128 * 1024);
            assertEquals(128 * 1024, nativeRamB.getSize());
            assertEquals(55L, nativeRamB.read64(page0Data));

            nativeRamB.detachNativeHandle();
        } finally {
            sessionB.close();
        }
    }

    // -------------------------------------------------------------------------
    // 8. 3-way performance benchmark: 20,000,000-instruction RV64 loop
    // (Pure-Java vs JNI C-Interpreter vs JNI x86_64 TCG-JIT)
    // -------------------------------------------------------------------------

    @Test
    public void testPerformanceBenchmark20MillionInstructions() throws Exception {
        // 5-instruction loop body * 4,000,000 iterations = 20,000,000 instructions!
        final int iterations = 4_000_000;
        final int maxSteps = 20_000_100;
        final int ramSize = 64 * 1024;

        // Loop body (5 instructions per iteration):
        // add x2, x2, x1
        // xor x3, x3, x2
        // slli x4, x3, 1
        // addi x1, x1, -1
        // bne x1, x0, -16
        final int[] benchProg = new int[] { encR(0x33, 2, 0, 2, 1, 0x00), // add x2, x2, x1
            encR(0x33, 3, 4, 3, 2, 0x00), // xor x3, x3, x2
            encI(0x13, 4, 1, 3, 1), // slli x4, x3, 1
            encI(0x13, 1, 0, 1, -1), // addi x1, x1, -1
            encB(1, 1, 0, -16), // bne x1, x0, -16
            0x0000_0073 // ecall
        };

        // Warmup JVM C2 briefly (200k insns) so Pure-Java timing is fair
        {
            RamMemory wRam = new RamMemory(BASE, ramSize);
            RiscVCpu wCpu = new RiscVCpu(wRam);
            writeWords(wRam, BASE, benchProg);
            wCpu.setReg(1, 40_000L);
            while (wCpu.step() == RiscVCpu.StepOutcome.CONTINUE) {}
        }

        // 1. Timed Pure-Java run (20,000,000 instructions)
        RamMemory javaRam = new RamMemory(BASE, ramSize);
        RiscVCpu javaCpu = new RiscVCpu(javaRam);
        writeWords(javaRam, BASE, benchProg);
        javaCpu.setReg(1, iterations);

        long javaStart = System.nanoTime();
        RiscVCpu.StepOutcome javaOut = RiscVCpu.StepOutcome.CONTINUE;
        for (int i = 0; i < maxSteps && javaOut == RiscVCpu.StepOutcome.CONTINUE; i++) {
            javaOut = javaCpu.step();
        }
        long javaNs = System.nanoTime() - javaStart;
        assertEquals(RiscVCpu.StepOutcome.ECALL, javaOut);

        // 2. Timed JNI C-Interpreter run (enableNativeJit = false)
        NativeExecutionSession interpSession = new NativeExecutionSession(BASE, ramSize);
        long interpNs;
        try {
            interpSession.setJitEnabled(false);
            assertFalse("JNI C-Interpreter must have JIT disabled", interpSession.isJitActive());

            RamMemory interpRam = new RamMemory(BASE, ramSize);
            interpRam.attachNativeHandle(interpSession.getHandle());
            RiscVCpu interpCpu = new RiscVCpu(interpRam);
            writeWords(interpRam, BASE, benchProg);
            interpCpu.setReg(1, iterations);
            interpSession.pushCpuStateToNative(interpCpu);

            long interpStart = System.nanoTime();
            NativeExecutionSession.SliceResult res = interpSession
                .runBatch(interpCpu, interpCpu.getBus(), null, null, maxSteps, 0L);
            interpNs = System.nanoTime() - interpStart;

            assertEquals(NativeCpuBridge.EXIT_ECALL, res.exitCode);
            assertCpuStateEquals("Benchmark20M [JNI-Interp]", javaCpu, interpCpu);
            interpRam.detachNativeHandle();
        } finally {
            interpSession.close();
        }

        // 3. Timed JNI x86_64 TCG-JIT run (enableNativeJit = true)
        NativeExecutionSession jitSession = new NativeExecutionSession(BASE, ramSize);
        long jitNs;
        int compiledBlocks;
        try {
            jitSession.setJitEnabled(true);
            assertTrue("JNI TCG-JIT must be active on x86_64", jitSession.isJitActive());

            RamMemory jitRam = new RamMemory(BASE, ramSize);
            jitRam.attachNativeHandle(jitSession.getHandle());
            RiscVCpu jitCpu = new RiscVCpu(jitRam);
            writeWords(jitRam, BASE, benchProg);
            jitCpu.setReg(1, iterations);
            jitSession.pushCpuStateToNative(jitCpu);

            long jitStart = System.nanoTime();
            NativeExecutionSession.SliceResult res = jitSession
                .runBatch(jitCpu, jitCpu.getBus(), null, null, maxSteps, 0L);
            jitNs = System.nanoTime() - jitStart;

            compiledBlocks = jitSession.getJitCompiledBlocks();
            assertTrue("Expected compiled JIT blocks > 0", compiledBlocks > 0);
            assertEquals(NativeCpuBridge.EXIT_ECALL, res.exitCode);
            assertCpuStateEquals("Benchmark20M [JNI-JIT]", javaCpu, jitCpu);
            jitRam.detachNativeHandle();
        } finally {
            jitSession.close();
        }

        long totalInsns = javaCpu.getCsrs()
            .getMinstret();
        assertEquals(20_000_000L, totalInsns);
        double javaMips = (totalInsns / 1e6) / (javaNs / 1e9);
        double interpMips = (totalInsns / 1e6) / (interpNs / 1e9);
        double jitMips = (totalInsns / 1e6) / (jitNs / 1e9);
        double interpVsJava = (double) javaNs / (double) Math.max(1L, interpNs);
        double jitVsInterp = (double) interpNs / (double) Math.max(1L, jitNs);
        double jitVsJava = (double) javaNs / (double) Math.max(1L, jitNs);

        System.out.printf(
            "[NativeCpuParityTest] 20M RV64 insns: Pure-Java=%.2f ms (%.1f MIPS) | JNI-Interp=%.2f ms (%.1f MIPS, %.2fx vs Java) | JNI-TCG-JIT=%.2f ms (%.1f MIPS, %.2fx vs Interp, %.2fx vs Java, TBs=%d)%n",
            javaNs / 1e6,
            javaMips,
            interpNs / 1e6,
            interpMips,
            interpVsJava,
            jitNs / 1e6,
            jitMips,
            jitVsInterp,
            jitVsJava,
            compiledBlocks);

        assertTrue(
            String.format(
                "Expected JNI TCG-JIT (%.2f ms) to outperform JNI C-Interpreter (%.2f ms)",
                jitNs / 1e6,
                interpNs / 1e6),
            jitNs < interpNs);
        assertTrue(
            String
                .format("Expected JNI TCG-JIT (%.2f ms) to outperform Pure-Java (%.2f ms)", jitNs / 1e6, javaNs / 1e6),
            jitNs < javaNs);
    }
}
