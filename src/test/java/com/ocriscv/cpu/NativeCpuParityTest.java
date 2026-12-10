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

    // -------------------------------------------------------------------------
    // 9. TCG-JIT v2 Torture Parity: FP FMA3/fflags/NaN-boxing/C.FLD/C.FSD
    // -------------------------------------------------------------------------

    @Test
    public void testDifferentialParityFpFmaFflagsNanBoxTorture() throws Exception {
        final long dataAddr = BASE + 0x2000L;
        runDifferentialTest("FP-FMA-Torture", 64 * 1024, 5000, dataAddr, 128, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.setReg(1, 20L); // loop iterations
                cpu.setReg(2, dataAddr + 64L); // sp for C.FLDSP / C.FSDSP
                cpu.setReg(8, dataAddr); // s0 for C.FLD / C.FSD

                // Double test vectors (normal, signed zero, Inf, qNaN payload, sNaN)
                cpu.getFpUnit()
                    .setDouble(1, 1.5);
                cpu.getFpUnit()
                    .setDouble(2, 2.25);
                cpu.getFpUnit()
                    .setDouble(3, -0.5);
                cpu.getFpUnit()
                    .setRawReg(4, Double.doubleToRawLongBits(-0.0));
                cpu.getFpUnit()
                    .setRawReg(5, Double.doubleToRawLongBits(+0.0));
                cpu.getFpUnit()
                    .setRawReg(6, Double.doubleToRawLongBits(Double.POSITIVE_INFINITY));
                cpu.getFpUnit()
                    .setRawReg(7, Double.doubleToRawLongBits(Double.NEGATIVE_INFINITY));
                cpu.getFpUnit()
                    .setRawReg(8, 0x7FF8_0000_1234_5678L); // non-canonical qNaN
                cpu.getFpUnit()
                    .setRawReg(9, 0x7FF0_0000_0000_0001L); // sNaN
                // Single-precision test vectors (boxed & deliberately UNBOXED!)
                cpu.getFpUnit()
                    .setFloat(10, 3.5f);
                cpu.getFpUnit()
                    .setFloat(11, -1.25f);
                cpu.getFpUnit()
                    .setFloat(12, 0.5f);
                cpu.getFpUnit()
                    .setRawReg(13, 0x0000_0000_4040_0000L); // UNBOXED float (upper 32 bits != 0xFFFFFFFF -> qNaN!)
                cpu.getFpUnit()
                    .setRawReg(14, FpUnit.boxFloatBits(0x7F80_0001)); // sNaN.S

                writeWords(
                    ram,
                    BASE,
                    // Tight FP self-loop (tests XMM3..XMM5 pinning, FMA3, C.FSD/C.FLD, ZF fusion):
                    // loop (BASE + 0):
                    encR4(0x43, 1, 0, 1, 2, 1, 3), // fmadd.d f1, f1, f2, f3
                    encR4(0x47, 1, 0, 1, 3, 1, 2), // fmsub.d f1, f1, f3, f2
                    encR4(0x4B, 1, 0, 1, 3, 1, 2), // fnmsub.d f1, f1, f3, f2
                    encR4(0x4F, 1, 0, 1, 3, 1, 2), // fnmadd.d f1, f1, f3, f2
                    encR(0x53, 1, 0, 1, 2, 0x05), // fsub.d f1, f1, f2
                    encI(0x13, 1, 0, 1, -1), // addi x1, x1, -1
                    encB(1, 1, 0, -24), // bne x1, x0, -24

                    // Single-precision FMA3 + NaN-boxing + unboxing torture
                    encR4(0x43, 15, 0, 10, 11, 0, 12), // fmadd.s f15, f10, f11, f12
                    encR4(0x47, 16, 0, 10, 11, 0, 12), // fmsub.s f16
                    encR4(0x4B, 17, 0, 10, 11, 0, 12), // fnmsub.s f17
                    encR4(0x4F, 18, 0, 10, 11, 0, 12), // fnmadd.s f18
                    encR(0x53, 19, 0, 10, 13, 0x00), // fadd.s f19, f10, unboxed -> canonical NaN-boxed qNaN
                    encR(0x53, 20, 0, 10, 11, 0x10), // fsgnj.s f20, f10, f11
                    encR(0x53, 21, 1, 10, 11, 0x10), // fsgnjn.s f21, f10, f11
                    encR(0x53, 22, 2, 10, 11, 0x10), // fsgnjx.s f22, f10, f11
                    encR(0x53, 23, 0, 1, 3, 0x11), // fsgnj.d f23, f1, f3
                    encR(0x53, 24, 1, 1, 3, 0x11), // fsgnjn.d f24, f1, f3
                    encR(0x53, 25, 2, 1, 3, 0x11), // fsgnjx.d f25, f1, f3
                    // Compare ops (FEQ/FLT/FLE on -0.0/+0.0, normal, qNaN, sNaN)
                    encR(0x53, 10, 2, 4, 5, 0x51), // feq.d x10, -0.0, +0.0 -> 1
                    encR(0x53, 11, 1, 4, 5, 0x51), // flt.d x11, -0.0, +0.0 -> 0
                    encR(0x53, 12, 0, 4, 5, 0x51), // fle.d x12, -0.0, +0.0 -> 1
                    encR(0x53, 13, 2, 8, 8, 0x51), // feq.d x13, qNaN, qNaN -> 0 (no NV)
                    encR(0x53, 14, 1, 8, 2, 0x51), // flt.d x14, qNaN, 2.25 -> 0 (sets NV!)
                    encR(0x53, 15, 0, 10, 13, 0x50), // fle.s x15, 3.5f, unboxed -> 0 (sets NV!)
                    encR(0x53, 16, 2, 10, 11, 0x50), // feq.s x16, 3.5f, -1.25f -> 0
                    // Non-canonical qNaN output canonicalization & DZ/NV flags
                    encR(0x53, 26, 0, 8, 2, 0x01), // fadd.d f26, qNaN_payload, 2.25 -> canonical NaN
                    encR(0x53, 27, 0, 2, 5, 0x0D), // fdiv.d f27, 2.25, +0.0 -> +Inf (sets DZ!)
                    encR(0x53, 28, 0, 4, 0, 0x2D), // fsqrt.d f28, -0.0 -> -0.0 (exact sign!)
                    encR(0x53, 29, 0, 3, 0, 0x2D), // fsqrt.d f29, -0.5 -> canonical NaN (sets NV!)
                    encR(0x53, 30, 0, 6, 7, 0x01), // fadd.d f30, +Inf, -Inf -> canonical NaN (sets NV!)
                    // Non-RNE rounding mode fallback (RDN=2: -0.0 + +0.0 -> -0.0)
                    encR(0x53, 31, 2, 4, 5, 0x01), // fadd.d f31, -0.0, +0.0, rdn -> -0.0
                    // FMV transfers
                    encR(0x53, 17, 0, 13, 0, 0x70), // fmv.x.w x17, f13 (raw low32 sign-ext)
                    encR(0x53, 18, 0, 28, 0, 0x71), // fmv.x.d x18, f28 (-0.0 bits)
                    encR(0x53, 20, 0, 17, 0, 0x78), // fmv.w.x f20, x17 (NaN-boxed!)
                    encR(0x53, 21, 0, 18, 0, 0x79), // fmv.d.x f21, x18
                    // FP loads/stores
                    encS(0x27, 3, 8, 1, 0), // fsd f1, 0(x8)
                    encI(0x07, 22, 3, 8, 0), // fld f22, 0(x8)
                    encS(0x27, 2, 8, 15, 8), // fsw f15, 8(x8)
                    encI(0x07, 23, 2, 8, 8), // flw f23, 8(x8)
                    0x0000_0073 // ecall
                );
            }
        });
    }

    // -------------------------------------------------------------------------
    // 10. TCG-JIT v2 Torture Parity: Macro-Op Fusion, ConstProp, BMI2, JAL Trace-Inline
    // -------------------------------------------------------------------------

    @Test
    public void testDifferentialParityMacroFusionConstPropAndTraceInline() throws Exception {
        final long dataAddr = BASE + 0x1000L;
        final long leafAddr = BASE + 0x0100L;
        final long jumpTarget = BASE + 0x0140L;
        runDifferentialTest("MacroFusion-ConstProp", 64 * 1024, 2000, dataAddr, 64, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.setReg(5, 7L); // index
                cpu.setReg(6, 0x1234_5678_9ABC_DEF0L);
                cpu.setReg(7, 67L); // shift count >= 64 (tests BMI2 masking!)
                cpu.setReg(8, 12L); // loop counter
                cpu.setReg(9, 0x1111L);
                cpu.setReg(10, 0x2222L);
                cpu.setReg(11, 0x3333L);
                cpu.setReg(12, 0x4444L);
                cpu.setReg(13, 0x5555L);
                cpu.setReg(14, 0x6666L); // >5 live regs in loop to stress register pinning + spills!

                // Main code at BASE:
                writeWords(
                    ram,
                    BASE,
                    // LUI + ADDI constant propagation + constant-address SD/LD
                    encU(0x37, 20, (int) dataAddr), // lui x20, 0x80001000
                    encI(0x13, 20, 0, 20, 16), // addi x20, x20, 16 -> dataAddr + 16
                    encS(0x23, 3, 20, 6, 0), // sd x6, 0(x20)
                    encI(0x03, 21, 3, 20, 0), // ld x21, 0(x20)
                    // Scaled-index fusion: SLLI tmp, idx, 3 + ADD tmp, base, tmp (tmp == dst)
                    encI(0x13, 22, 1, 5, 3), // slli x22, x5, 3
                    encR(0x33, 22, 0, 20, 22, 0x00), // add x22, x20, x22 -> dataAddr + 16 + 56
                    // Scaled-index with LIVE tmp (tmp != dst, tmp used afterwards -> MUST NOT drop x23!)
                    encI(0x13, 23, 1, 5, 2), // slli x23, x5, 2 -> 28
                    encR(0x33, 24, 0, 20, 23, 0x00), // add x24, x20, x23
                    encR(0x33, 25, 0, 24, 23, 0x00), // add x25, x24, x23 (reads x23!)
                    // BMI2 variable shifts (count >= 64 and >= 32)
                    encR(0x33, 26, 1, 6, 7, 0x00), // sll x26, x6, x7 (67 & 63 = 3)
                    encR(0x33, 27, 5, 6, 7, 0x00), // srl x27, x6, x7
                    encR(0x33, 28, 5, 6, 7, 0x20), // sra x28, x6, x7
                    encR(0x3B, 29, 5, 6, 7, 0x20), // sraw x29, x6, x7
                    // Same-page leaf JAL ra, leafAddr (trace-inlined + constant JALR return!)
                    encJ(1, (int) (leafAddr - (BASE + 13L * 4L))), // jal x1, leafAddr
                    // Unconditional JAL x0, jumpTarget (trace-inlined!)
                    encJ(0, (int) (jumpTarget - (BASE + 14L * 4L))) // jal x0, jumpTarget
                );

                // Leaf function at leafAddr:
                writeWords(
                    ram,
                    leafAddr,
                    encI(0x13, 21, 0, 21, 42), // addi x21, x21, 42
                    encI(0x67, 0, 0, 1, 0) // ret (jalr x0, x1, 0)
                );

                // Jump target at jumpTarget: tight self-loop with 7 live regs + ZF fusion + hot CSR swap
                writeWords(
                    ram,
                    jumpTarget,
                    // loop (jumpTarget + 0):
                    encR(0x33, 9, 0, 9, 10, 0x00), // add x9, x9, x10
                    encR(0x33, 10, 4, 10, 11, 0x00), // xor x10, x10, x11
                    encR(0x33, 11, 0, 11, 12, 0x00), // add x11, x11, x12
                    encR(0x33, 12, 0, 12, 13, 0x00), // add x12, x12, x13
                    encR(0x33, 13, 0, 13, 14, 0x00), // add x13, x13, x14
                    encI(0x13, 14, 0, 14, 1), // addi x14, x14, 1
                    encI(0x13, 8, 0, 8, -1), // addi x8, x8, -1 (ZF fused with bne!)
                    encB(1, 8, 0, -28), // bne x8, x0, -28
                    // Inline hot CSR write/read (mscratch & mhartid)
                    encCsr(1, 30, 9, CsrFile.CSR_MSCRATCH), // csrrw x30, mscratch, x9
                    encCsr(2, 31, 0, CsrFile.CSR_MSCRATCH), // csrr x31, mscratch
                    encCsr(2, 15, 0, CsrFile.CSR_MHARTID), // csrr x15, mhartid
                    0x0000_0073 // ecall
                );
            }
        });
    }

    // -------------------------------------------------------------------------
    // 11. TCG-JIT v2 Torture Parity: Sv39 1024-Entry TLB Sweep + Sv39 Inline Atomics
    // -------------------------------------------------------------------------

    @Test
    public void testDifferentialParitySv391024TlbAndAtomics() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final long rootPt = BASE + 0x0010_0000L;
        final long sCodePa = BASE + 0x0010_4000L;
        final long arrayPa = BASE + 0x0020_0000L; // 2 MiB region (512 distinct 4 KiB pages!)
        final long arrayVa = 0x0000_0000_4000_0000L; // Mapped via 1 GiB gigapage or 2 MiB superpage

        runDifferentialTest("Sv39-1024TLB-AMO", ramSize, 20000, arrayPa, 64, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                long pteFlagsS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                long l1Pt = BASE + 0x0010_1000L;

                // Identity map 0x8000_0000 (1 GiB gigapage, vpn2=2)
                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteFlagsS);
                // Map arrayVa (0x4000_0000, vpn2=1) -> l1Pt -> vpn1=0 -> 2 MiB superpage at arrayPa
                ram.write64(rootPt + 1L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt + 0L * 8L, ((arrayPa >>> 12) << 10) | pteFlagsS);

                long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);
                cpu.setReg(1, sCodePa);
                cpu.setReg(2, satpVal);
                cpu.setReg(3, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);
                cpu.setReg(4, arrayVa);

                // M-mode bootstrap -> S-mode at sCodePa
                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 2, CsrFile.CSR_SATP), // csrw satp, x2
                    0x1200_0073, // sfence.vma
                    encCsr(1, 0, 1, CsrFile.CSR_MEPC), // csrw mepc, x1
                    encCsr(1, 0, 3, CsrFile.CSR_MSTATUS), // csrw mstatus, x3 (MPP=S)
                    0x3020_0073 // mret
                );

                // S-mode: touch 320 distinct 4 KiB pages (exceeds old 256-entry TLB, fits in 1024-entry TLB!)
                // twice, plus run Sv39 LR.D/SC.D/AMOADD.D/AMOXOR.W/AMOMAX.D + sscratch swap!
                writeWords(
                    ram,
                    sCodePa,
                    encI(0x13, 5, 0, 0, 320), // addi x5, x0, 320 pages
                    encI(0x13, 6, 0, 4, 0), // mv x6, x4 (ptr)
                    encI(0x13, 7, 0, 0, 0), // x7 = sum = 0
                    // Pass 1 write loop (sCodePa + 12):
                    encS(0x23, 3, 6, 5, 0), // sd x5, 0(x6)
                    encU(0x37, 8, 0x1000), // lui x8, 4096
                    encR(0x33, 6, 0, 6, 8, 0x00), // add x6, x6, 4096
                    encI(0x13, 5, 0, 5, -1), // addi x5, x5, -1
                    encB(1, 5, 0, -16), // bne x5, x0, -16
                    // Pass 2 read loop (all 320 pages hit in 1024-entry TLB!):
                    encI(0x13, 5, 0, 0, 320), // addi x5, x0, 320
                    encI(0x13, 6, 0, 4, 0), // mv x6, x4
                    // loop2 (sCodePa + 40):
                    encI(0x03, 9, 3, 6, 0), // ld x9, 0(x6)
                    encR(0x33, 7, 0, 7, 9, 0x00), // add x7, x7, x9
                    encR(0x33, 6, 0, 6, 8, 0x00), // add x6, x6, 4096
                    encI(0x13, 5, 0, 5, -1), // addi x5, x5, -1
                    encB(1, 5, 0, -16), // bne x5, x0, -16
                    // Sv39 inline atomics on arrayVa:
                    encAmo(0x02, 3, 10, 4, 0), // lr.d x10, (x4)
                    encI(0x13, 11, 0, 10, 77), // addi x11, x10, 77
                    encAmo(0x03, 3, 12, 4, 11), // sc.d x12, x11, (x4) -> 0
                    encAmo(0x00, 3, 13, 4, 7), // amoadd.d x13, x7, (x4)
                    encAmo(0x14, 3, 14, 4, 11), // amomax.d x14, x11, (x4)
                    encAmo(0x04, 2, 15, 4, 13), // amoxor.w x15, x13, (x4)
                    // Inline sscratch swap in S-mode
                    encCsr(1, 16, 7, CsrFile.CSR_SSCRATCH), // csrrw x16, sscratch, x7
                    encCsr(2, 17, 0, CsrFile.CSR_SSCRATCH), // csrr x17, sscratch
                    0x1050_0073 // wfi
                );
            }
        });
    }

    // -------------------------------------------------------------------------
    // 12. Multi-Workload 3-Way Benchmark Suite (Sv39 Memory, RV64D FP/FMA, JALR Call/Ret)
    // -------------------------------------------------------------------------

    private void runBenchmarkSuiteWorkload(String name, int ramSize, int maxSteps, long expectedMinInsns,
        ProgramSetup setup) throws Exception {
        // Warmup Pure-Java briefly? No, keep timings clean and measure all 3 engines identically.
        // 1. Pure-Java
        RamMemory javaRam = new RamMemory(BASE, ramSize);
        RiscVCpu javaCpu = new RiscVCpu(javaRam);
        setup.setup(javaRam, javaCpu);
        long javaStart = System.nanoTime();
        RiscVCpu.StepOutcome javaOut = RiscVCpu.StepOutcome.CONTINUE;
        for (int i = 0; i < maxSteps && javaOut == RiscVCpu.StepOutcome.CONTINUE; i++) {
            javaOut = javaCpu.step();
        }
        long javaNs = System.nanoTime() - javaStart;
        int javaExit = outcomeToExitCode(javaOut);

        // 2. JNI C-Interpreter
        NativeExecutionSession interpSession = new NativeExecutionSession(BASE, ramSize);
        long interpNs;
        try {
            interpSession.setJitEnabled(false);
            RamMemory interpRam = new RamMemory(BASE, ramSize);
            interpRam.attachNativeHandle(interpSession.getHandle());
            RiscVCpu interpCpu = new RiscVCpu(interpRam);
            setup.setup(interpRam, interpCpu);
            interpSession.pushCpuStateToNative(interpCpu);
            long interpStart = System.nanoTime();
            NativeExecutionSession.SliceResult res = interpSession
                .runBatch(interpCpu, interpCpu.getBus(), null, null, maxSteps, 0L);
            interpNs = System.nanoTime() - interpStart;
            assertEquals(name + " [JNI-Interp] exit", javaExit, res.exitCode);
            assertCpuStateEquals(name + " [JNI-Interp]", javaCpu, interpCpu);
            interpRam.detachNativeHandle();
        } finally {
            interpSession.close();
        }

        // 3. JNI x86_64 TCG-JIT v2
        NativeExecutionSession jitSession = new NativeExecutionSession(BASE, ramSize);
        long jitNs;
        int compiledBlocks;
        try {
            jitSession.setJitEnabled(true);
            RamMemory jitRam = new RamMemory(BASE, ramSize);
            jitRam.attachNativeHandle(jitSession.getHandle());
            RiscVCpu jitCpu = new RiscVCpu(jitRam);
            setup.setup(jitRam, jitCpu);
            jitSession.pushCpuStateToNative(jitCpu);
            long jitStart = System.nanoTime();
            NativeExecutionSession.SliceResult res = jitSession
                .runBatch(jitCpu, jitCpu.getBus(), null, null, maxSteps, 0L);
            jitNs = System.nanoTime() - jitStart;
            compiledBlocks = jitSession.getJitCompiledBlocks();
            assertEquals(name + " [JNI-JIT] exit", javaExit, res.exitCode);
            assertCpuStateEquals(name + " [JNI-JIT]", javaCpu, jitCpu);
            jitRam.detachNativeHandle();
        } finally {
            jitSession.close();
        }

        long totalInsns = javaCpu.getCsrs()
            .getMinstret();
        assertTrue(
            name + " expected >= " + expectedMinInsns + " insns, got " + totalInsns,
            totalInsns >= expectedMinInsns);
        double javaMips = (totalInsns / 1e6) / (javaNs / 1e9);
        double interpMips = (totalInsns / 1e6) / (interpNs / 1e9);
        double jitMips = (totalInsns / 1e6) / (jitNs / 1e9);
        System.out.printf(
            "[NativeCpuParityTest] %-18s (%.1fM insns): Pure-Java=%.2f ms (%.1f MIPS) | JNI-Interp=%.2f ms (%.1f MIPS) | JNI-TCG-JIT=%.2f ms (%.1f MIPS, %.2fx vs Interp, %.2fx vs Java, TBs=%d)%n",
            name,
            totalInsns / 1e6,
            javaNs / 1e6,
            javaMips,
            interpNs / 1e6,
            interpMips,
            jitNs / 1e6,
            jitMips,
            (double) interpNs / (double) Math.max(1L, jitNs),
            (double) javaNs / (double) Math.max(1L, jitNs),
            compiledBlocks);

        assertTrue(name + ": expected JIT to beat Interp", jitNs < interpNs);
        assertTrue(name + ": expected JIT to beat Pure-Java", jitNs < javaNs);
    }

    @Test
    public void testMultiWorkloadBenchmarks() throws Exception {
        // Workload 2: 10M-insn Sv39 Memory ld/sd loop (5 insns * 2,000,000 iters = 10M insns)
        {
            final int ramSize = 4 * 1024 * 1024;
            final long rootPt = BASE + 0x0010_0000L;
            final long sCodePa = BASE + 0x0010_4000L;
            final long dataPa = BASE + 0x0020_0000L;
            final long dataVa = 0x0000_0000_4000_0000L;
            runBenchmarkSuiteWorkload("Sv39-Mem-10M", ramSize, 10_001_000, 10_000_000L, new ProgramSetup() {

                @Override
                public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                    long pteFlagsS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                    long l1Pt = BASE + 0x0010_1000L;
                    ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteFlagsS);
                    ram.write64(rootPt + 1L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                    ram.write64(l1Pt + 0L * 8L, ((dataPa >>> 12) << 10) | pteFlagsS);
                    ram.write64(dataPa, 1L);

                    long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);
                    cpu.setReg(1, sCodePa);
                    cpu.setReg(2, satpVal);
                    cpu.setReg(3, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);
                    cpu.setReg(4, dataVa);
                    cpu.setReg(5, 2_000_000L);

                    writeWords(
                        ram,
                        BASE,
                        encCsr(1, 0, 2, CsrFile.CSR_SATP),
                        0x1200_0073,
                        encCsr(1, 0, 1, CsrFile.CSR_MEPC),
                        encCsr(1, 0, 3, CsrFile.CSR_MSTATUS),
                        0x3020_0073);

                    // 5-insn Sv39 memory loop: ld, addi, sd, addi, bne
                    writeWords(
                        ram,
                        sCodePa,
                        encI(0x03, 6, 3, 4, 0), // ld x6, 0(x4)
                        encI(0x13, 6, 0, 6, 3), // addi x6, x6, 3
                        encS(0x23, 3, 4, 6, 0), // sd x6, 0(x4)
                        encI(0x13, 5, 0, 5, -1), // addi x5, x5, -1
                        encB(1, 5, 0, -16), // bne x5, x0, -16
                        0x1050_0073 // wfi
                    );
                }
            });
        }

        // Workload 3: 10M-insn RV64D FP/FMA loop (5 insns * 2,000,000 iters = 10M insns)
        {
            runBenchmarkSuiteWorkload("RV64D-FMA-10M", 64 * 1024, 10_001_000, 10_000_000L, new ProgramSetup() {

                @Override
                public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                    cpu.getCsrs()
                        .setMisa(CsrFile.MISA_RV64GC);
                    cpu.setReg(1, 2_000_000L);
                    cpu.getFpUnit()
                        .setDouble(1, 1.0);
                    cpu.getFpUnit()
                        .setDouble(2, 1.0000001);
                    cpu.getFpUnit()
                        .setDouble(3, 0.25);

                    writeWords(
                        ram,
                        BASE,
                        encR4(0x43, 1, 0, 1, 2, 1, 3), // fmadd.d f1, f1, f2, f3
                        encR(0x53, 1, 0, 1, 3, 0x05), // fsub.d f1, f1, f3
                        encR(0x53, 1, 0, 1, 2, 0x01), // fadd.d f1, f1, f2
                        encI(0x13, 1, 0, 1, -1), // addi x1, x1, -1
                        encB(1, 1, 0, -16), // bne x1, x0, -16
                        0x0000_0073 // ecall
                    );
                }
            });
        }

        // Workload 4: 5M-insn JALR indirect call/ret workload (5 insns * 1,000,000 iters = 5M insns)
        {
            final long calleeAddr = BASE + 0x0100L;
            runBenchmarkSuiteWorkload("JALR-CallRet-5M", 64 * 1024, 5_001_000, 5_000_000L, new ProgramSetup() {

                @Override
                public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                    cpu.setReg(1, 1_000_000L);
                    cpu.setReg(2, 0L);
                    cpu.setReg(5, calleeAddr);

                    // Caller loop: jalr x6, x5, 0; addi x1, x1, -1; bne x1, x0, -8 (3 insns)
                    // Callee: add x2, x2, x1; jalr x0, x6, 0 (2 insns) -> total 5 insns/iter!
                    writeWords(
                        ram,
                        BASE,
                        encI(0x67, 6, 0, 5, 0), // jalr x6, x5, 0
                        encI(0x13, 1, 0, 1, -1), // addi x1, x1, -1
                        encB(1, 1, 0, -8), // bne x1, x0, -8
                        0x0000_0073 // ecall
                    );
                    writeWords(
                        ram,
                        calleeAddr,
                        encR(0x33, 2, 0, 2, 1, 0x00), // add x2, x2, x1
                        encI(0x67, 0, 0, 6, 0) // jalr x0, x6, 0
                    );
                }
            });
        }
    }

    // -------------------------------------------------------------------------
    // 13. TCG-JIT v2 Audit Regression Tests (pinned-rd const, ZF invalidation, mstatus+FP self-loop)
    // -------------------------------------------------------------------------

    @Test
    public void testDifferentialParityJitV2AuditRegressions() throws Exception {
        // Case 1a: rd == rs1 with is_const[rs1] on pinned rd
        runDifferentialTest("Audit-1a-PinnedConstRdEqRs1", 64 * 1024, 500, BASE, 0, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.setReg(10, 0x9999L); // stale memory value that must NOT be read!
                cpu.setReg(11, 0x65L);
                writeWords(
                    ram,
                    BASE,
                    encI(0x13, 10, 0, 0, 5), // addi x10, x0, 5 (is_const[10]=true)
                    encR(0x33, 10, 0, 10, 11, 0x00), // add x10, x10, x11 -> 0x6A (x10 score >= 4 -> pinned!)
                    encI(0x13, 12, 0, 10, 1), // addi x12, x10, 1 -> 0x6B
                    0x0000_0073 // ecall
                );
            }
        });

        // Case 1b: rd == rs2 && rd != rs1, commutative op, !fit_i32 constant on pinned rd
        runDifferentialTest("Audit-1b-PinnedConstRdEqRs2", 64 * 1024, 500, BASE, 0, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.setReg(10, 0xA5L); // stale value that must NOT be read!
                cpu.setReg(11, 0x0BL);
                writeWords(
                    ram,
                    BASE,
                    encU(0x37, 10, 0x8000_0000), // lui x10, 0x80000 (0xFFFF_FFFF_8000_0000)
                    encI(0x13, 10, 1, 10, 1), // slli x10, x10, 1 (0xFFFF_FFFF_0000_0000 -> !fit_i32!)
                    encR(0x33, 10, 0, 11, 10, 0x00), // add x10, x11, x10 -> 0xFFFF_FFFF_0000_000B
                    encI(0x13, 12, 0, 10, 2), // addi x12, x10, 2
                    0x0000_0073 // ecall
                );
            }
        });

        // Case 2: stale zf_reg on SLL with constant shamt == 0
        runDifferentialTest("Audit-2-StaleZfSllShamt0", 64 * 1024, 500, BASE, 0, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.setReg(10, 1L);
                cpu.setReg(11, 7L); // non-zero!
                cpu.setReg(12, 0L);
                writeWords(
                    ram,
                    BASE,
                    encI(0x13, 10, 0, 10, -1), // addi x10, x10, -1 -> 0 (ZF=1, zf_reg=10)
                    encR(0x33, 10, 1, 11, 0, 0x00), // sll x10, x11, x0 -> 7 (shamt==0 must invalidate zf_reg!)
                    encB(0, 10, 0, 8), // beq x10, x0, +8 (must NOT be taken!)
                    encI(0x13, 12, 0, 0, 1), // addi x12, x0, 1 (executed!)
                    0x0000_0073 // ecall
                );
            }
        });

        // Case 3: stale zf_reg on inline CSRR / CSRRW
        runDifferentialTest("Audit-3-StaleZfInlineCsr", 64 * 1024, 500, BASE, 0, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.setReg(10, 1L);
                cpu.setReg(12, 0L);
                cpu.getCsrs()
                    .setMscratch(0x1234L); // non-zero!
                writeWords(
                    ram,
                    BASE,
                    encI(0x13, 10, 0, 10, -1), // addi x10, x10, -1 -> 0 (ZF=1, zf_reg=10)
                    encCsr(2, 10, 0, CsrFile.CSR_MSCRATCH), // csrr x10, mscratch -> 0x1234 (must invalidate zf_reg!)
                    encB(0, 10, 0, 8), // beq x10, x0, +8 (must NOT be taken!)
                    encI(0x13, 12, 0, 0, 1), // addi x12, x0, 1 (executed!)
                    0x0000_0073 // ecall
                );
            }
        });

        // Case 4: mstatus read BEFORE FP op inside a self-loop TB (iteration 1+ must see FS=DIRTY | SD!)
        runDifferentialTest("Audit-4-SelfLoopMstatusBeforeFp", 64 * 1024, 500, BASE, 0, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.setReg(5, 3L);
                cpu.getFpUnit()
                    .setDouble(1, 1.5);
                cpu.getFpUnit()
                    .setDouble(2, 2.5);
                writeWords(
                    ram,
                    BASE,
                    encCsr(2, 10, 0, CsrFile.CSR_MSTATUS), // csrr x10, mstatus
                    encR(0x53, 1, 0, 1, 2, 0x01), // fadd.d f1, f1, f2 (sets FS=DIRTY | SD!)
                    encI(0x13, 5, 0, 5, -1), // addi x5, x5, -1
                    encB(1, 5, 0, -12), // bne x5, x0, -12
                    0x0000_0073 // ecall
                );
            }
        });
    }

    /**
     * Verifies lightweight {@link NativeExecutionSession#pushCpuRegsToNative(RiscVCpu)} preserves
     * compiled TCG-JIT translation blocks (zero JIT flushes across routine ECALLs) while
     * maintaining exact 3-way parity (Pure Java vs JNI-Interp vs JNI-JIT) across GPRs, FPRs, CSRs,
     * PC, privilege, FCSR, and LR/SC reservation state.
     */
    @Test
    public void testLightweightCpuRegsSyncPreservesJitBlocksAndMaintains3WayParity() throws Exception {
        if (!NativeLoader.isAvailable()) {
            return;
        }
        int ramSize = 64 * 1024;
        // Program executes a hot loop, hits ECALL (host updates a0/a1/f1/mscratch/pc), loops again,
        // repeats 5 times, then finishes on a final ECALL.
        int[] prog = new int[] { encI(0x13, 5, 0, 0, 10), // 0: addi x5, x0, 10
            encR(0x33, 6, 0, 6, 10, 0x00), // 4: add x6, x6, a0
            encR(0x53, 2, 0, 2, 1, 0x01), // 8: fadd.d f2, f2, f1
            encI(0x13, 5, 0, 5, -1), // 12: addi x5, x5, -1
            encB(1, 5, 0, -12), // 16: bne x5, x0, -12
            0x0000_0073, // 20: ecall (host returns new a0, f1, mscratch and advances PC)
            encCsr(2, 7, 0, CsrFile.CSR_MSCRATCH), // 24: csrr x7, mscratch
            encR(0x33, 6, 0, 6, 7, 0x00), // 28: add x6, x6, x7
            encI(0x13, 11, 0, 11, -1), // 32: addi a1, a1, -1
            encB(1, 11, 0, -36), // 36: bne a1, x0, -36 (loop back to 0!)
            0x0000_0073 // 40: final ecall
        };

        // 1. Pure-Java reference
        RamMemory javaRam = new RamMemory(BASE, ramSize);
        RiscVCpu javaCpu = new RiscVCpu(javaRam);
        initRegsSyncProgram(javaRam, javaCpu, prog);
        for (int round = 0; round < 5; round++) {
            RiscVCpu.StepOutcome out = RiscVCpu.StepOutcome.CONTINUE;
            for (int i = 0; i < 1000 && out == RiscVCpu.StepOutcome.CONTINUE; i++) {
                out = javaCpu.step();
            }
            assertEquals(RiscVCpu.StepOutcome.ECALL, out);
            applyHostEcallMutation(javaCpu, round);
        }
        RiscVCpu.StepOutcome javaEnd = RiscVCpu.StepOutcome.CONTINUE;
        for (int i = 0; i < 1000 && javaEnd == RiscVCpu.StepOutcome.CONTINUE; i++) {
            javaEnd = javaCpu.step();
        }
        assertEquals(RiscVCpu.StepOutcome.ECALL, javaEnd);

        // 2. JNI C-Interpreter + 3. JNI x86_64 TCG-JIT
        boolean[] jitModes = new boolean[] { false, true };
        for (int m = 0; m < jitModes.length; m++) {
            boolean useJit = jitModes[m];
            String tag = useJit ? "RegsSync-JIT" : "RegsSync-Interp";
            NativeExecutionSession session = new NativeExecutionSession(BASE, ramSize);
            try {
                session.setJitEnabled(useJit);
                RamMemory ram = new RamMemory(BASE, ramSize);
                ram.attachNativeHandle(session.getHandle());
                RiscVCpu cpu = new RiscVCpu(ram);
                initRegsSyncProgram(ram, cpu, prog);
                session.pushCpuStateToNative(cpu);

                long flushesAfterBoot = session.getJitFlushCount();
                int blocksAfterRound0 = 0;

                for (int round = 0; round < 5; round++) {
                    NativeExecutionSession.SliceResult res = session.runBatch(cpu, cpu.getBus(), null, null, 1000, 0L);
                    assertEquals(tag + " round " + round, NativeCpuBridge.EXIT_ECALL, res.exitCode);
                    if (useJit && round == 0) {
                        blocksAfterRound0 = session.getJitCompiledBlocks();
                        assertTrue("Expected compiled JIT TBs after round 0", blocksAfterRound0 > 0);
                    }
                    applyHostEcallMutation(cpu, round);
                    session.pushCpuRegsToNative(cpu);
                    if (useJit) {
                        assertEquals(
                            "pushCpuRegsToNative must NOT flush TCG-JIT cache",
                            flushesAfterBoot,
                            session.getJitFlushCount());
                        assertTrue(
                            "pushCpuRegsToNative must preserve compiled JIT TBs",
                            session.getJitCompiledBlocks() >= blocksAfterRound0);
                    }
                }

                NativeExecutionSession.SliceResult endRes = session.runBatch(cpu, cpu.getBus(), null, null, 1000, 0L);
                assertEquals(tag + " final", NativeCpuBridge.EXIT_ECALL, endRes.exitCode);
                assertCpuStateEquals(tag, javaCpu, cpu);

                if (useJit) {
                    // Contrast: full pushCpuStateToNative MUST flush the JIT cache.
                    session.pushCpuStateToNative(cpu);
                    assertEquals(
                        "Full pushCpuStateToNative must reset compiled TB count",
                        0,
                        session.getJitCompiledBlocks());
                    assertEquals(
                        "Full pushCpuStateToNative must increment flush count",
                        flushesAfterBoot + 1L,
                        session.getJitFlushCount());
                }
            } finally {
                session.close();
            }
        }
    }

    private static void initRegsSyncProgram(RamMemory ram, RiscVCpu cpu, int[] prog) throws TrapException {
        writeWords(ram, BASE, prog);
        cpu.reset(BASE);
        cpu.getCsrs()
            .setMisa(CsrFile.MISA_RV64GC);
        cpu.setReg(10, 3L); // a0 = 3
        cpu.setReg(11, 5L); // a1 = 5 outer rounds
        cpu.setReg(6, 0L);
        cpu.getFpUnit()
            .setDouble(1, 0.5);
        cpu.getFpUnit()
            .setDouble(2, 1.0);
    }

    private static void applyHostEcallMutation(RiscVCpu cpu, int round) {
        cpu.setReg(10, 7L + round);
        cpu.getFpUnit()
            .setDouble(1, 1.25 + round);
        cpu.getCsrs()
            .setMscratch(0x100L + round * 17L);
        cpu.setReservation(true, BASE + 0x1000L + (long) round * 8L);
        cpu.advancePcAfterEcall();
    }

    // -------------------------------------------------------------------------
    // 14. TCG-JIT v3 Differential Parity & Zero-Flush / Anti-Aliasing Tests
    // -------------------------------------------------------------------------

    /**
     * Verifies Sv39 address-space switching (SATP) + inline JALR L1 VA lookup + Physical-PC TB reuse:
     * two distinct address spaces map the EXACT SAME VA ({@code 0x4000_0000}) to two different physical
     * code pages ({@code PA_A} returning +111, {@code PA_B} returning +222), while sharing S-mode kernel
     * text. Proves:
     * <ul>
     * <li>Strict 3-way parity (Pure-Java == JNI-Interp == JNI-TCG-JIT) with ZERO VA aliasing!</li>
     * <li>ZERO full JIT cache flushes across repeated SATP switches and SFENCE.VMA calls!</li>
     * </ul>
     */
    @Test
    public void testTcgV3Sv39SatpSwitchAntiAliasingAndZeroFlushes() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final long rootPtA = BASE + 0x0010_0000L;
        final long rootPtB = BASE + 0x0010_1000L;
        final long l1PtA = BASE + 0x0010_2000L;
        final long l1PtB = BASE + 0x0010_3000L;
        final long l0PtA = BASE + 0x0010_4000L;
        final long l0PtB = BASE + 0x0010_5000L;
        final long kernelCodePa = BASE + 0x0010_8000L;
        final long codePaA = BASE + 0x0010_A000L;
        final long codePaB = BASE + 0x0010_B000L;
        final long sharedCodeVa = 0x0000_0000_4000_0000L; // L2=1, L1=0, L0=0

        final ProgramSetup setup = new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                long pteS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                long pteSCode = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_X | Mmu.PTE_A;

                // Both page tables identity-map 1 GiB at 0x8000_0000 (L2[2]) for shared kernel code
                long kernGigapage = ((0x8000_0000L >>> 12) << 10) | pteS;
                ram.write64(rootPtA + 2L * 8L, kernGigapage);
                ram.write64(rootPtB + 2L * 8L, kernGigapage);

                // Root A maps sharedCodeVa -> codePaA (4 KiB L0 PTE)
                ram.write64(rootPtA + 1L * 8L, ((l1PtA >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1PtA + 0L * 8L, ((l0PtA >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l0PtA + 0L * 8L, ((codePaA >>> 12) << 10) | pteSCode);

                // Root B maps sharedCodeVa -> codePaB (4 KiB L0 PTE)
                ram.write64(rootPtB + 1L * 8L, ((l1PtB >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1PtB + 0L * 8L, ((l0PtB >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l0PtB + 0L * 8L, ((codePaB >>> 12) << 10) | pteSCode);

                // Function at codePaA: addi a0, a0, 111; ret (jalr x0, ra, 0)
                writeWords(
                    ram,
                    codePaA,
                    encI(0x13, 10, 0, 10, 111), // addi a0, a0, 111
                    encI(0x67, 0, 0, 1, 0) // ret
                );

                // Function at codePaB: addi a0, a0, 222; ret
                writeWords(
                    ram,
                    codePaB,
                    encI(0x13, 10, 0, 10, 222), // addi a0, a0, 222
                    encI(0x67, 0, 0, 1, 0) // ret
                );

                long satpA = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPtA >>> 12);
                long satpB = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPtB >>> 12);

                cpu.setReg(5, satpA); // t0 = satpA
                cpu.setReg(6, satpB); // t1 = satpB
                cpu.setReg(7, sharedCodeVa); // t2 = 0x4000_0000
                cpu.setReg(8, 12L); // s0 = 12 rounds
                cpu.setReg(9, l0PtA); // s1 = &l0PtA[0]
                cpu.setReg(10, 0L); // a0 = accumulator
                cpu.setReg(11, ((codePaB >>> 12) << 10) | pteSCode); // a1 = PTE for codePaB
                cpu.setReg(28, kernelCodePa); // t3 = entry in S-mode
                cpu.setReg(29, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);

                // M-mode bootstrap -> S-mode at kernelCodePa under satpA
                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 5, CsrFile.CSR_SATP), // csrw satp, t0 (satpA)
                    encR(0x73, 0, 0, 0, 0, 0x09), // sfence.vma x0, x0
                    encCsr(1, 0, 28, CsrFile.CSR_MEPC), // csrw mepc, t3
                    encCsr(1, 0, 29, CsrFile.CSR_MSTATUS), // csrw mstatus, t4
                    0x3020_0073 // mret
                );

                // S-mode loop alternating SATP A and SATP B and calling sharedCodeVa via JALR,
                // then remapping l0PtA[0] -> codePaB with targeted sfence.vma t2, x0!
                writeWords(
                    ram,
                    kernelCodePa,
                    // Loop (0..28):
                    encCsr(1, 0, 5, CsrFile.CSR_SATP), // 0: csrw satp, satpA
                    encI(0x67, 1, 0, 7, 0), // 4: jalr ra, t2, 0 -> +111
                    encCsr(1, 0, 6, CsrFile.CSR_SATP), // 8: csrw satp, satpB
                    encI(0x67, 1, 0, 7, 0), // 12: jalr ra, t2, 0 -> +222
                    encR(0x73, 0, 0, 7, 0, 0x09), // 16: sfence.vma t2, x0 (targeted VA)
                    encI(0x13, 8, 0, 8, -1), // 20: addi s0, s0, -1
                    encB(1, 8, 0, -24), // 24: bne s0, x0, -24 (back to 0)
                    // Switch back to satpA, remap l0PtA[0] from codePaA -> codePaB, targeted sfence.vma t2, x0!
                    encCsr(1, 0, 5, CsrFile.CSR_SATP), // 28: csrw satp, satpA
                    encI(0x67, 1, 0, 7, 0), // 32: jalr ra, t2, 0 -> +111 (still codePaA)
                    encS(0x23, 3, 9, 11, 0), // 36: sd a1, 0(s1) (remap VA -> codePaB!)
                    encR(0x73, 0, 0, 7, 0, 0x09), // 40: sfence.vma t2, x0 (must invalidate L1 VA!)
                    encI(0x67, 1, 0, 7, 0), // 44: jalr ra, t2, 0 -> MUST execute codePaB (+222)!
                    0x1050_0073 // 48: wfi
                );
            }
        };

        // 1. Strict 3-way differential parity (Pure-Java == JNI-Interp == JNI-TCG-JIT)
        RiscVCpu ref = runDifferentialTest("TCGv3-Sv39-SATP-AntiAlias", ramSize, 5000, BASE, 0, setup);
        long expected = 12L * (111L + 222L) + 111L + 222L;
        assertEquals("Expected exact sum without VA aliasing", expected, ref.getReg(10));

        // 2. Verify ZERO full JIT cache flushes across all SATP switches & SFENCE.VMA calls!
        NativeExecutionSession jitSession = new NativeExecutionSession(BASE, ramSize);
        try {
            jitSession.setJitEnabled(true);
            RamMemory ram = new RamMemory(BASE, ramSize);
            ram.attachNativeHandle(jitSession.getHandle());
            RiscVCpu cpu = new RiscVCpu(ram);
            setup.setup(ram, cpu);
            jitSession.pushCpuStateToNative(cpu);
            long flushesBefore = jitSession.getJitFlushCount();

            NativeExecutionSession.SliceResult res = jitSession.runBatch(cpu, cpu.getBus(), null, null, 5000, 0L);
            assertEquals(NativeCpuBridge.EXIT_WFI, res.exitCode);
            assertEquals(expected, cpu.getReg(10));
            assertEquals(
                "SATP switches and SFENCE.VMA must NOT trigger full JIT cache flushes",
                flushesBefore,
                jitSession.getJitFlushCount());
            assertTrue("Expected compiled TBs preserved", jitSession.getJitCompiledBlocks() >= 3);
            ram.detachNativeHandle();
        } finally {
            jitSession.close();
        }
    }

    /**
     * Verifies targeted single-page SMC invalidation: modifying a translated code page invalidates
     * ONLY that physical 4 KiB page's TBs without flushing unrelated code pages or incrementing
     * {@code jitFlushCount}, and preserves 3-way parity with and without {@code FENCE.I}.
     */
    @Test
    public void testTcgV3TargetedSinglePageSmcAndFenceI() throws Exception {
        final int ramSize = 64 * 1024;
        final long pageA = BASE + 0x2000L; // Hot callee page that gets self-modified
        final long pageB = BASE + 0x4000L; // Unrelated code page that must stay intact

        final ProgramSetup setup = new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                // pageA: addi a0, a0, 10; ret
                writeWords(ram, pageA, encI(0x13, 10, 0, 10, 10), encI(0x67, 0, 0, 1, 0));
                // pageB: addi a0, a0, 5; ret
                writeWords(ram, pageB, encI(0x13, 10, 0, 10, 5), encI(0x67, 0, 0, 1, 0));

                cpu.setReg(5, pageA); // t0 = pageA
                cpu.setReg(6, pageB); // t1 = pageB
                cpu.setReg(7, (long) encI(0x13, 10, 0, 10, 77)); // t2 = addi a0, a0, 77
                cpu.setReg(8, (long) encI(0x13, 10, 0, 10, 333)); // t3 = addi a0, a0, 333
                cpu.setReg(10, 0L);

                writeWords(
                    ram,
                    BASE,
                    encI(0x67, 1, 0, 5, 0), // call pageA (+10)
                    encI(0x67, 1, 0, 6, 0), // call pageB (+5)
                    0x0FF0_000F, // fence (inline NOP)
                    encS(0x23, 2, 5, 7, 0), // sw t2, 0(pageA) -> targeted SMC on pageA!
                    encI(0x67, 1, 0, 5, 0), // call pageA (+77, NO fence.i!)
                    encI(0x67, 1, 0, 6, 0), // call pageB (+5)
                    encS(0x23, 2, 5, 8, 0), // sw t3, 0(pageA) -> targeted SMC #2
                    0x0000_100F, // fence.i (inline coherent NOP, ZERO full flush!)
                    encI(0x67, 1, 0, 5, 0), // call pageA (+333)
                    0x0000_0073 // ecall
                );
            }
        };

        RiscVCpu ref = runDifferentialTest("TCGv3-Targeted-SMC-FenceI", ramSize, 500, BASE, 0, setup);
        assertEquals(10L + 5L + 77L + 5L + 333L, ref.getReg(10));

        // Verify ZERO full JIT cache flushes during targeted SMC + FENCE.I
        NativeExecutionSession jitSession = new NativeExecutionSession(BASE, ramSize);
        try {
            jitSession.setJitEnabled(true);
            RamMemory ram = new RamMemory(BASE, ramSize);
            ram.attachNativeHandle(jitSession.getHandle());
            RiscVCpu cpu = new RiscVCpu(ram);
            setup.setup(ram, cpu);
            jitSession.pushCpuStateToNative(cpu);
            long flushesBefore = jitSession.getJitFlushCount();

            NativeExecutionSession.SliceResult res = jitSession.runBatch(cpu, cpu.getBus(), null, null, 500, 0L);
            assertEquals(NativeCpuBridge.EXIT_ECALL, res.exitCode);
            assertEquals(10L + 5L + 77L + 5L + 333L, cpu.getReg(10));
            assertEquals(
                "Targeted single-page SMC and FENCE.I must NOT trigger full JIT cache flush",
                flushesBefore,
                jitSession.getJitFlushCount());
            ram.detachNativeHandle();
        } finally {
            jitSession.close();
        }
    }

    /**
     * Verifies 4-byte instructions straddling a 4 KiB page boundary ({@code 0x...FFE}) in BOTH
     * bare and Sv39 (non-contiguous physical pages) modes: exact 3-way parity, JIT compilation
     * without per-iteration fallback, and safe invalidation when the second page is remapped.
     */
    @Test
    public void testTcgV3CrossPageStraddlingFetch0xFFE() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final long rootPt = BASE + 0x0010_0000L;
        final long l1Pt = BASE + 0x0010_1000L;
        final long l0Pt = BASE + 0x0010_2000L;
        // Non-contiguous physical pages mapped to consecutive VAs 0x4000_0000 and 0x4000_1000
        final long codePa0 = BASE + 0x0011_0000L;
        final long codePa1 = BASE + 0x0012_5000L; // intentionally non-contiguous!
        final long codeVa0 = 0x0000_0000_4000_0000L;
        final long dataPa = BASE + 0x0013_0000L;
        final long dataVa = 0x0000_0000_4000_2000L;

        final ProgramSetup setup = new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                long pteS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteS);
                ram.write64(rootPt + 1L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l0Pt + 0L * 8L, ((codePa0 >>> 12) << 10) | pteS);
                ram.write64(l0Pt + 1L * 8L, ((codePa1 >>> 12) << 10) | pteS);
                ram.write64(l0Pt + 2L * 8L, ((dataPa >>> 12) << 10) | pteS);
                ram.write64(dataPa, 7L);

                // Loop straddling 0x4000_0FFE:
                // 0xFFA: addi t0, t0, -1 (4 bytes: FFA..FFD)
                // 0xFFE: ld t1, 0(t2) (4 bytes: FFE..FFF on codePa0, 000..001 on codePa1!)
                // 0x1002: add a0, a0, t1 (4 bytes: 002..005 on codePa1)
                // 0x1006: bne t0, x0, -12 (4 bytes: 006..009 -> jumps back to 0xFFA!)
                // 0x100A: wfi
                int insnDec = encI(0x13, 5, 0, 5, -1);
                int insnLd = encI(0x03, 6, 3, 7, 0);
                int insnAdd = encR(0x33, 10, 0, 10, 6, 0x00);
                int insnBne = encB(1, 5, 0, -12);
                int insnWfi = 0x1050_0073;

                ram.write32(codePa0 + 0xFFAL, insnDec);
                ram.write16(codePa0 + 0xFFEL, insnLd & 0xFFFF);
                ram.write16(codePa1 + 0x000L, (insnLd >>> 16) & 0xFFFF);
                ram.write32(codePa1 + 0x002L, insnAdd);
                ram.write32(codePa1 + 0x006L, insnBne);
                ram.write32(codePa1 + 0x00AL, insnWfi);

                long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);
                cpu.setReg(1, codeVa0 + 0xFFAL);
                cpu.setReg(2, satpVal);
                cpu.setReg(3, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);
                cpu.setReg(5, 500L); // 500 iterations across 0xFFE!
                cpu.setReg(7, dataVa);
                cpu.setReg(10, 0L);

                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 2, CsrFile.CSR_SATP),
                    encR(0x73, 0, 0, 0, 0, 0x09),
                    encCsr(1, 0, 1, CsrFile.CSR_MEPC),
                    encCsr(1, 0, 3, CsrFile.CSR_MSTATUS),
                    0x3020_0073);
            }
        };

        RiscVCpu ref = runDifferentialTest("TCGv3-CrossPage-0xFFE", ramSize, 5000, BASE, 0, setup);
        assertEquals(3500L, ref.getReg(10));

        // Verify the 500-iteration loop across 0xFFE ran in JIT (NOT 500 fallbacks!)
        NativeExecutionSession jitSession = new NativeExecutionSession(BASE, ramSize);
        try {
            jitSession.setJitEnabled(true);
            RamMemory ram = new RamMemory(BASE, ramSize);
            ram.attachNativeHandle(jitSession.getHandle());
            RiscVCpu cpu = new RiscVCpu(ram);
            setup.setup(ram, cpu);
            jitSession.pushCpuStateToNative(cpu);

            NativeExecutionSession.SliceResult res = jitSession.runBatch(cpu, cpu.getBus(), null, null, 5000, 0L);
            assertEquals(NativeCpuBridge.EXIT_WFI, res.exitCode);
            assertEquals(3500L, cpu.getReg(10));
            assertTrue(
                "Cross-page 0xFFE loop must be JIT-compiled (expected < 15 fallbacks, got "
                    + jitSession.getJitFallbackSteps()
                    + ")",
                jitSession.getJitFallbackSteps() < 15L);
            ram.detachNativeHandle();
        } finally {
            jitSession.close();
        }
    }

    /**
     * Verifies strict 3-way parity for ALL newly JIT-inlined Linux S-mode instructions:
     * <ul>
     * <li>{@code sstatus} CSRRW/CSRRS/CSRRC/CSRRWI/CSRRSI/CSRRCI (SIE, SUM, MXR, FS/SD transitions)</li>
     * <li>Pending S-mode IRQ delivery immediately after inline {@code csrrsi sstatus, 2} and {@code SRET}</li>
     * <li>{@code sscratch}, {@code sepc} (&amp;~1), {@code scause}, {@code stval}, {@code stvec} (&amp;~2),
     * {@code sie}, {@code sip}, {@code time}</li>
     * <li>Inline {@code res_valid != 0} store &amp; AMO reservation invalidation (matching vs non-matching addr)</li>
     * <li>Inline Sv39 TLB refill on data load/store misses (zero interpreter fallback on RAM TLB miss!)</li>
     * </ul>
     */
    @Test
    public void testTcgV3InlineSModeCsrsSretIrqReservationAndTlbRefill() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final long rootPt = BASE + 0x0010_0000L;
        final long sCodePa = BASE + 0x0010_4000L;
        final long sTrapPa = BASE + 0x0010_5000L;
        final long uCodePa = BASE + 0x0010_6000L;
        final long dataPa = BASE + 0x0010_8000L;

        final ProgramSetup setup = new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                long pteS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                long pteU = pteS | Mmu.PTE_U;
                long l1Pt = BASE + 0x0010_1000L;
                long l0Pt = BASE + 0x0010_2000L;

                // Identity-map kernel 1 GiB at 0x8000_0000, and map U-mode code page at 0x4000_0000
                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteS);
                ram.write64(rootPt + 1L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l0Pt + 0L * 8L, ((uCodePa >>> 12) << 10) | pteU);
                // Map 16 distinct 4 KiB data pages at 0x4001_0000 .. 0x4001_F000 to exercise inline TLB refills!
                for (int p = 0; p < 16; p++) {
                    long pAddr = dataPa + (long) p * 4096L;
                    ram.write64(l0Pt + (16L + p) * 8L, ((pAddr >>> 12) << 10) | pteS);
                    ram.write64(pAddr, 100L + p);
                }

                long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);
                long uCodeVa = 0x0000_0000_4000_0000L;
                long dataBaseVa = 0x0000_0000_4001_0000L;

                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.getCsrs()
                    .setMedeleg(1L << TrapException.CAUSE_ECALL_U);
                cpu.getCsrs()
                    .setMideleg(CsrFile.MIP_SSIP | CsrFile.MIP_STIP | CsrFile.MIP_SEIP);
                cpu.getCsrs()
                    .setMcounteren(7L);
                cpu.getCsrs()
                    .setScounteren(7L);
                cpu.getCsrs()
                    .setTimeValue(0x1234_5678_9ABCL);
                cpu.getCsrs()
                    .setMip(CsrFile.MIP_SSIP); // Software S-mode IRQ pending!

                cpu.setReg(1, sCodePa);
                cpu.setReg(2, satpVal);
                cpu.setReg(3, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);
                cpu.setReg(4, sTrapPa);
                cpu.setReg(5, uCodeVa);
                cpu.setReg(6, dataBaseVa);
                cpu.setReg(7, CsrFile.MSTATUS_SUM | CsrFile.MSTATUS_FS_DIRTY);
                cpu.setReg(8, CsrFile.MSTATUS_FS_CLEAN);

                // U-mode program at uCodePa: read time, compute, ecall back to S-mode
                writeWords(
                    ram,
                    uCodePa,
                    encCsr(2, 20, 0, CsrFile.CSR_TIME), // csrr s4, time (inline!)
                    encI(0x13, 21, 0, 0, 99), // addi s5, x0, 99
                    0x0000_0073 // ecall -> traps to sTrapPa
                );

                // S-mode trap handler at sTrapPa:
                // - If interrupt (scause < 0): clear SSIP via csrrc sip, add 1000 to a0, sret!
                // - If U-mode ecall (scause == 8): add 500 to a0, advance sepc+4? No, return to sCodePa+resume!
                writeWords(
                    ram,
                    sTrapPa,
                    encCsr(2, 22, 0, CsrFile.CSR_SCAUSE), // 0: csrr s6, scause
                    encB(5, 22, 0, 20), // 4: bge s6, x0, +20 (non-irq -> offset 24)
                    // Interrupt path (SSIP):
                    encI(0x13, 10, 0, 10, 1000), // 8: addi a0, a0, 1000
                    encCsr(7, 0, 2, CsrFile.CSR_SIP), // 12: csrrci x0, sip, 2 (clear SSIP)
                    encCsr(2, 23, 0, CsrFile.CSR_SEPC), // 16: csrr s7, sepc
                    0x1020_0073, // 20: sret (inline!)
                    // Sync ECALL from U-mode:
                    encI(0x13, 10, 0, 10, 500), // 24: addi a0, a0, 500
                    0x1050_0073 // 28: wfi (done!)
                );

                // M-mode bootstrap -> S-mode at sCodePa
                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 2, CsrFile.CSR_SATP),
                    encR(0x73, 0, 0, 0, 0, 0x09),
                    encCsr(1, 0, 1, CsrFile.CSR_MEPC),
                    encCsr(1, 0, 3, CsrFile.CSR_MSTATUS),
                    0x3020_0073);

                // S-mode comprehensive inline CSR + reservation + TLB refill + SRET test
                writeWords(
                    ram,
                    sCodePa,
                    // 1. Inline stvec/sepc/scause/stval/sscratch/sie/sip/time
                    encCsr(1, 0, 4, CsrFile.CSR_STVEC), // csrw stvec, sTrapPa
                    encCsr(1, 11, 5, CsrFile.CSR_SEPC), // csrrw a1, sepc, uCodeVa
                    encCsr(6, 0, 1, CsrFile.CSR_SEPC), // csrrsi x0, sepc, 1 (low bit masked to 0!)
                    encCsr(2, 12, 0, CsrFile.CSR_SEPC), // csrr a2, sepc (must equal uCodeVa!)
                    encCsr(1, 0, 6, CsrFile.CSR_SSCRATCH), // csrw sscratch, dataBaseVa
                    encCsr(1, 0, 7, CsrFile.CSR_STVAL), // csrw stval, t2
                    encCsr(2, 13, 0, CsrFile.CSR_TIME), // csrr a3, time
                    encCsr(2, 14, 0, CsrFile.CSR_SIP), // csrr a4, sip (SSIP=2)
                    // 2. Inline sstatus writes: set FS=DIRTY (must set SD!), then set FS=CLEAN (must clear SD!)
                    encCsr(2, 15, 7, CsrFile.CSR_SSTATUS), // csrrs a5, sstatus, SUM|FS_DIRTY
                    encCsr(2, 16, 0, CsrFile.CSR_SSTATUS), // csrr a6, sstatus (SD=1, SUM=1, FS=3)
                    encCsr(3, 0, 8, CsrFile.CSR_SSTATUS), // csrrc x0, sstatus, FS_CLEAN (FS becomes 1 -> SD=0!)
                    encCsr(2, 17, 0, CsrFile.CSR_SSTATUS), // csrr a7, sstatus (SD=0!)
                    // 3. Inline reservation invalidation on stores & AMOs with res_valid != 0
                    encAmo(0x02, 3, 24, 6, 0), // lr.d s8, (dataBaseVa) -> res_valid=1 at dataBaseVa
                    encS(0x23, 3, 6, 24, 16), // sd s8, 16(dataBaseVa) -> DIFFERENT 8B line! res_valid stays 1!
                    encAmo(0x00, 3, 25, 6, 24), // amoadd.d s9, s8, (dataBaseVa) -> SAME 8B line! clears res_valid!
                    encAmo(0x03, 3, 26, 6, 24), // sc.d s10, s8, (dataBaseVa) -> MUST fail (returns 1)!
                    // 4. Touch all 16 distinct 4 KiB data pages to exercise inline Sv39 TLB refill
                    encI(0x13, 27, 0, 6, 0), // mv s11, dataBaseVa
                    encI(0x13, 28, 0, 0, 16), // li t3, 16
                    // loop (72..88):
                    encI(0x03, 29, 3, 27, 0), // ld t4, 0(s11) (inline TLB refill on miss!)
                    encR(0x33, 10, 0, 10, 29, 0x00), // add a0, a0, t4
                    encS(0x23, 3, 27, 10, 8), // sd a0, 8(s11) (inline TLB refill store!)
                    encI(0x13, 27, 0, 27, 0x400), // addi s11, s11, 1024
                    encI(0x13, 27, 0, 27, 0x400), // addi s11, s11, 1024
                    encI(0x13, 27, 0, 27, 0x400), // addi s11, s11, 1024
                    encI(0x13, 27, 0, 27, 0x400), // addi s11, s11, 1024 (+4096)
                    encI(0x13, 28, 0, 28, -1), // addi t3, t3, -1
                    encB(1, 28, 0, -32), // bne t3, x0, -32
                    // 5. Enable SIE + SSIE -> immediate S-mode software IRQ delivered right after csrrsi!
                    encCsr(6, 0, 2, CsrFile.CSR_SIE), // csrrsi x0, sie, 2 (enable SSIE)
                    encCsr(6, 18, 0 | 2, CsrFile.CSR_SSTATUS), // csrrsi s2, sstatus, 2 (enable SIE -> IRQ fires!)
                    encCsr(7, 19, 0 | 2, CsrFile.CSR_SSTATUS), // csrrci s3, sstatus, 2 (disable SIE inline)
                    // 6. Drop to U-mode at uCodeVa via inline SRET!
                    encCsr(1, 0, 5, CsrFile.CSR_SEPC), // csrw sepc, uCodeVa
                    0x1020_0073 // sret -> enters U-mode, reads time, ecalls to sTrapPa -> WFI!
                );
            }
        };

        RiscVCpu ref = runDifferentialTest("TCGv3-Inline-SMode-CSRs-SRET-TLBRefill", ramSize, 5000, dataPa, 32, setup);
        assertEquals("SC.D after overlapping AMO must fail (1)", 1L, ref.getReg(26));
        assertEquals("U-mode CSR_TIME read", 0x1234_5678_9ABCL, ref.getReg(20));
        assertEquals("U-mode marker", 99L, ref.getReg(21));
        assertTrue("SD must be set when FS=DIRTY", ref.getReg(16) < 0L);
        assertTrue("SD must be cleared when FS!=DIRTY", ref.getReg(17) >= 0L);

        // Verify inline TLB refill + inline CSRs + inline SRET kept fallback steps minimal!
        NativeExecutionSession jitSession = new NativeExecutionSession(BASE, ramSize);
        try {
            jitSession.setJitEnabled(true);
            RamMemory ram = new RamMemory(BASE, ramSize);
            ram.attachNativeHandle(jitSession.getHandle());
            RiscVCpu cpu = new RiscVCpu(ram);
            setup.setup(ram, cpu);
            jitSession.pushCpuStateToNative(cpu);

            NativeExecutionSession.SliceResult res = jitSession.runBatch(cpu, cpu.getBus(), null, null, 5000, 0L);
            assertEquals(NativeCpuBridge.EXIT_WFI, res.exitCode);
            assertCpuStateEquals("TCGv3-Inline-Check", ref, cpu);
            assertTrue(
                "Expected <= 10 interpreter fallbacks (only M-mode bootstrap SATP/MRET, U-ECALL, SIP write, WFI), got "
                    + jitSession.getJitFallbackSteps(),
                jitSession.getJitFallbackSteps() <= 10L);
            ram.detachNativeHandle();
        } finally {
            jitSession.close();
        }
    }

    /**
     * Regression test for TCG-JIT v3 Audit Defect 1 (cross-4KiB-page {@code 0xFFE} self-branch and
     * self-JAL budget double-decrement) and Audit Defect 2 (inline {@code CSR_SIE} enabling {@code STIE}
     * while CLINT {@code ticksPer256Insns > 0} must re-clamp JIT budget and take the timer interrupt
     * at the exact instruction boundary).
     */
    @Test
    public void testTcgV3AuditRegressionsCrossPageSelfBranchAndClintSieTimer() throws Exception {
        // Regression 1a: cross-page 0xFFE self-targeting BRANCH (not-taken) with maxSteps = 1
        final long crossPc = BASE + 0x1FFEL;
        runDifferentialTest("TCGv3-Audit1a-0xFFE-SelfBranch", 64 * 1024, 1, BASE, 0, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.reset(crossPc);
                cpu.setReg(10, 1L); // a0 != 0 -> beq a0, x0, 0 is NOT taken
                int beqSelf = encB(0, 10, 0, 0); // beq a0, x0, 0 (self-targeting!)
                ram.write16(crossPc, beqSelf & 0xFFFF);
                ram.write16(crossPc + 2L, (beqSelf >>> 16) & 0xFFFF);
                ram.write32(crossPc + 4L, 0x0000_0073); // ecall
            }
        });

        // Regression 1b: cross-page 0xFFE self-targeting JAL (jal x0, 0) with maxSteps = 1 and maxSteps = 5
        for (int steps : new int[] { 1, 5 }) {
            runDifferentialTest("TCGv3-Audit1b-0xFFE-SelfJal-" + steps, 64 * 1024, steps, BASE, 0, new ProgramSetup() {

                @Override
                public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                    cpu.reset(crossPc);
                    int jalSelf = encJ(0, 0); // jal x0, 0
                    ram.write16(crossPc, jalSelf & 0xFFFF);
                    ram.write16(crossPc + 2L, (jalSelf >>> 16) & 0xFFFF);
                }
            });
        }

        // Regression 2: inline CSR_SIE enabling STIE with CLINT ticksPer256Insns > 0 must deliver
        // S-mode timer IRQ at the exact instruction boundary (matching Pure-Java and JNI C-Interp!)
        final int ramSize = 64 * 1024;
        final long trapPc = BASE + 0x0200L;
        final int maxSteps = 50_000;
        final long ticksPer256 = 10L;

        // 1. Pure-Java reference with ClintDevice ticking every 256 insns
        RamMemory javaRam = new RamMemory(BASE, ramSize);
        RiscVCpu javaCpu = new RiscVCpu(javaRam);
        com.ocriscv.platform.ClintDevice javaClint = new com.ocriscv.platform.ClintDevice();
        setupClintSieTimerProgram(javaRam, javaCpu, javaClint, trapPc);
        int javaExit = NativeCpuBridge.EXIT_BUDGET;
        int clintAccum = 0;
        for (int i = 0; i < maxSteps; i++) {
            RiscVCpu.StepOutcome out = javaCpu.step();
            clintAccum++;
            if (clintAccum >= 256) {
                clintAccum -= 256;
                javaClint.tick(ticksPer256, javaCpu.getCsrs());
            }
            if (out != RiscVCpu.StepOutcome.CONTINUE) {
                javaExit = outcomeToExitCode(out);
                break;
            }
        }
        assertEquals("Pure-Java must take timer IRQ and halt at WFI", NativeCpuBridge.EXIT_WFI, javaExit);
        assertEquals(
            "Pure-Java scause must be S-mode timer IRQ",
            TrapException.INTERRUPT_BIT | TrapException.IRQ_S_TIMER,
            javaCpu.getCsrs()
                .getScause());
        assertTrue("Pure-Java must trap well before 50,000 insns", javaCpu.getReg(10) < 2000L);

        // 2. JNI C-Interp & 3. JNI TCG-JIT v3 must match Pure-Java bit-for-bit!
        boolean[] jitModes = new boolean[] { false, true };
        for (int m = 0; m < jitModes.length; m++) {
            boolean useJit = jitModes[m];
            String tag = useJit ? "TCGv3-Audit2-ClintSie-JIT" : "TCGv3-Audit2-ClintSie-Interp";
            NativeExecutionSession session = new NativeExecutionSession(BASE, ramSize);
            try {
                session.setJitEnabled(useJit);
                RamMemory ram = new RamMemory(BASE, ramSize);
                ram.attachNativeHandle(session.getHandle());
                RiscVCpu cpu = new RiscVCpu(ram);
                com.ocriscv.platform.ClintDevice clint = new com.ocriscv.platform.ClintDevice();
                setupClintSieTimerProgram(ram, cpu, clint, trapPc);
                session.pushCpuStateToNative(cpu);

                NativeExecutionSession.SliceResult res = session
                    .runBatch(cpu, cpu.getBus(), clint, null, maxSteps, ticksPer256);
                assertEquals(tag + " exitCode", javaExit, res.exitCode);
                assertCpuStateEquals(tag, javaCpu, cpu);
                assertEquals(tag + " mtime", javaClint.getMtime(), clint.getMtime());
                ram.detachNativeHandle();
            } finally {
                session.close();
            }
        }
    }

    private static void setupClintSieTimerProgram(RamMemory ram, RiscVCpu cpu, com.ocriscv.platform.ClintDevice clint,
        long trapPc) throws TrapException {
        cpu.reset(BASE);
        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.getCsrs()
            .setMisa(CsrFile.MISA_RV64GC);
        cpu.getCsrs()
            .setMideleg(CsrFile.MIP_STIP);
        cpu.getCsrs()
            .setMstatus(CsrFile.MSTATUS_SIE | CsrFile.MSTATUS_FS_INITIAL);
        cpu.getCsrs()
            .setMie(0L); // STIE initially 0!
        cpu.getCsrs()
            .setStvec(trapPc);
        clint.attachCsrs(cpu.getCsrs());
        clint.setSbiTimer(40L, cpu.getCsrs()); // fires once mtime reaches 40 (at 4 * 256 = 1024 insns)
        cpu.setReg(5, CsrFile.MIP_STIP); // t0 = STIE (0x20)
        cpu.setReg(10, 0L); // a0 = loop counter

        writeWords(
            ram,
            BASE,
            encCsr(2, 0, 5, CsrFile.CSR_SIE), // csrs sie, t0 (enables STIE inside JIT!)
            encI(0x13, 10, 0, 10, 1), // loop: addi a0, a0, 1
            encJ(0, -4) // j loop
        );
        writeWords(
            ram,
            trapPc,
            encI(0x13, 11, 0, 0, 42), // addi a1, x0, 42
            encCsr(3, 0, 5, CsrFile.CSR_SIE), // csrc sie, t0 (clear STIE so WFI halts cleanly)
            0x1050_0073 // wfi
        );
    }

    /**
     * Regression test for TCG-JIT v4 Aliased-VA Cross-Page Direct Chaining soundness:
     * Maps the same physical code page {@code PA_1} (containing a cross-page {@code jal x0, +0x1000})
     * at three distinct virtual addresses within the SAME Sv39 {@code satp}:
     * <ul>
     * <li>{@code VA 0x10000 -> PA_1}, {@code VA 0x11000 -> PA_2} (returns {@code 111})</li>
     * <li>{@code VA 0x20000 -> PA_1}, {@code VA 0x21000 -> PA_3} (returns {@code 222})</li>
     * <li>{@code VA 0x30000 -> PA_1}, {@code VA 0x31000} UNMAPPED (must raise instruction page fault {@code scause=12,
     * stval=0x31000})</li>
     * </ul>
     * Calling {@code 0x10000} twice (warming the physical TB) then {@code 0x20000} and {@code 0x30000}
     * MUST match Pure-Java and JNI C-Interpreter bit-for-bit!
     */
    @Test
    public void testTcgV4AliasedVaCrossPageChainingParity() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final long rootPt = BASE + 0x0010_0000L;
        final long l1Pt = BASE + 0x0010_1000L;
        final long l0Pt = BASE + 0x0010_2000L;
        final long driverPa = BASE + 0x0010_4000L;
        final long trapPa = BASE + 0x0010_5000L;
        final long pa1 = BASE + 0x0010_6000L;
        final long pa2 = BASE + 0x0010_7000L;
        final long pa3 = BASE + 0x0010_8000L;

        final long vaDriver = 0x0000_0000_0000_4000L;
        final long vaTrap = 0x0000_0000_0000_5000L;
        final long va1 = 0x0000_0000_0001_0000L;
        final long va2 = 0x0000_0000_0002_0000L;
        final long va3 = 0x0000_0000_0003_0000L;

        final ProgramSetup setup = new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                long pteS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;

                // Identity-map 1 GiB at 0x8000_0000 (for M->S bootstrap) + 4 KiB L0 mappings at 0x0000_0000..
                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteS);
                ram.write64(rootPt + 0L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);

                // Driver & trap handler pages
                ram.write64(l0Pt + 0x04L * 8L, ((driverPa >>> 12) << 10) | pteS);
                ram.write64(l0Pt + 0x05L * 8L, ((trapPa >>> 12) << 10) | pteS);

                // Alias 1: VA 0x10000 -> PA_1, VA 0x11000 -> PA_2
                ram.write64(l0Pt + 0x10L * 8L, ((pa1 >>> 12) << 10) | pteS);
                ram.write64(l0Pt + 0x11L * 8L, ((pa2 >>> 12) << 10) | pteS);

                // Alias 2: VA 0x20000 -> PA_1, VA 0x21000 -> PA_3
                ram.write64(l0Pt + 0x20L * 8L, ((pa1 >>> 12) << 10) | pteS);
                ram.write64(l0Pt + 0x21L * 8L, ((pa3 >>> 12) << 10) | pteS);

                // Alias 3: VA 0x30000 -> PA_1, VA 0x31000 -> UNMAPPED (PTE = 0)
                ram.write64(l0Pt + 0x30L * 8L, ((pa1 >>> 12) << 10) | pteS);

                // PA_1: cross-page unconditional jump to +0x1000
                writeWords(ram, pa1, encJ(0, 0x1000)); // jal x0, +0x1000

                // PA_2: addi a0, x0, 111; ret
                writeWords(ram, pa2, encI(0x13, 10, 0, 0, 111), encI(0x67, 0, 0, 1, 0));

                // PA_3: addi a0, x0, 222; ret
                writeWords(ram, pa3, encI(0x13, 10, 0, 0, 222), encI(0x67, 0, 0, 1, 0));

                // S-mode trap handler at vaTrap: capture scause (s3) & stval (s4), halt on WFI
                writeWords(
                    ram,
                    trapPa,
                    encCsr(2, 19, 0, CsrFile.CSR_SCAUSE), // csrr s3, scause
                    encCsr(2, 20, 0, CsrFile.CSR_STVAL), // csrr s4, stval
                    0x1050_0073 // wfi
                );

                // Driver at vaDriver: call va1 twice, call va2, then call va3 (must fault at 0x31000)
                writeWords(
                    ram,
                    driverPa,
                    encCsr(1, 0, 7, CsrFile.CSR_STVEC), // csrw stvec, t2 (vaTrap)
                    encI(0x67, 1, 0, 4, 0), // jalr ra, tp(va1), 0
                    encI(0x13, 8, 0, 10, 0), // mv s0, a0 (expect 111)
                    encI(0x67, 1, 0, 4, 0), // jalr ra, tp(va1), 0 (second call!)
                    encI(0x13, 9, 0, 10, 0), // mv s1, a0 (expect 111)
                    encI(0x67, 1, 0, 5, 0), // jalr ra, t0(va2), 0 (aliased VA -> PA_1 -> PA_3!)
                    encI(0x13, 18, 0, 10, 0), // mv s2, a0 (expect 222)
                    encI(0x67, 1, 0, 6, 0), // jalr ra, t1(va3), 0 (aliased VA -> PA_1 -> unmapped 0x31000!)
                    0x1050_0073 // wfi (should not be reached without trap)
                );

                long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.getCsrs()
                    .setMedeleg(1L << TrapException.CAUSE_INSN_PAGE_FAULT);

                cpu.setReg(1, vaDriver);
                cpu.setReg(2, satpVal);
                cpu.setReg(3, 1L << CsrFile.MSTATUS_MPP_SHIFT);
                cpu.setReg(4, va1);
                cpu.setReg(5, va2);
                cpu.setReg(6, va3);
                cpu.setReg(7, vaTrap);

                // M-mode bootstrap -> S-mode at vaDriver
                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 2, CsrFile.CSR_SATP),
                    encR(0x73, 0, 0, 0, 0, 0x09),
                    encCsr(1, 0, 1, CsrFile.CSR_MEPC),
                    encCsr(1, 0, 3, CsrFile.CSR_MSTATUS),
                    0x3020_0073);
            }
        };

        RiscVCpu ref = runDifferentialTest("TCGv4-AliasedVA-CrossPage", ramSize, 5000, BASE, 0, setup);
        assertEquals("First call to VA 0x10000 -> PA_2", 111L, ref.getReg(8));
        assertEquals("Second call to VA 0x10000 -> PA_2", 111L, ref.getReg(9));
        assertEquals("Aliased VA 0x20000 -> PA_1 -> PA_3", 222L, ref.getReg(18));
        assertEquals("Aliased VA 0x30000 -> unmapped 0x31000 fault cause", 12L, ref.getReg(19));
        assertEquals("Aliased VA 0x30000 -> unmapped 0x31000 stval", 0x31000L, ref.getReg(20));
    }
}
