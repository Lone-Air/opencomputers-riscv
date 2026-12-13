package com.ocriscv.cpu;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.oc.BiosAndRiscOsBootTest;
import com.ocriscv.oc.RealLinuxBootTest;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.Uart16550Device;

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
            assertEquals(label + " [JNI-JIT] zero-fallback invariant violated", 0L, jitSession.getJitFallbackSteps());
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
            assertEquals(
                "Cross-page 0xFFE loop must have 0 interpreter fallbacks",
                0L,
                jitSession.getJitFallbackSteps());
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
            assertEquals("Zero-fallback TCG must have 0 interpreter fallbacks", 0L, jitSession.getJitFallbackSteps());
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
                if (useJit) {
                    assertEquals(tag + " jitFallbackSteps must be 0", 0L, session.getJitFallbackSteps());
                }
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

    // -------------------------------------------------------------------------
    // TCG Zero-Fallback (v0.12.0) Comprehensive 3-Way Parity Tests
    // -------------------------------------------------------------------------

    /**
     * Verifies strict 3-way parity AND {@code jitFallbackSteps == 0} across ALL trap & fault classes:
     * fetch page fault, fetch access fault, unallocated zero code page, misaligned PC, Sv39 load/store
     * page faults (single-PTW), misaligned AMO, illegal 16-bit RV64C & 32-bit encodings, FP with
     * {@code mstatus.FS == OFF}, {@code TVM}/{@code TSR}/{@code TW} traps, and unhandled trap ({@code mtvec == 0}).
     */
    @Test
    public void testZeroFallbackAllTrapsAndFaults() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final long rootPt = BASE + 0x0010_0000L;
        final long l1Pt = BASE + 0x0010_1000L;
        final long l0Pt = BASE + 0x0010_2000L;
        final long sCodePa = BASE + 0x0010_4000L;
        final long mTrapPa = BASE + 0x0010_5000L;
        final long roDataPa = BASE + 0x0010_6000L;
        final long noExecPa = BASE + 0x0010_7000L;
        final long dataPa = BASE + 0x0010_8000L;
        final long logPa = BASE + 0x0010_9000L;

        final long vaSCode = 0x0000_0000_0000_4000L;
        final long vaRoData = 0x0000_0000_0000_6000L;
        final long vaNoExec = 0x0000_0000_0000_7000L;
        final long vaData = 0x0000_0000_0000_8000L;
        final long vaUnmapped = 0x0000_0000_0000_F000L;

        // A. Handled traps logged into RAM (cause, tval, mepc) by M-mode trap handler
        final ProgramSetup handledSetup = new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                long pteRWX = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                long pteRO = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_A;
                long pteRW = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_A | Mmu.PTE_D;

                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteRWX);
                ram.write64(rootPt + 0L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l0Pt + 0x04L * 8L, ((sCodePa >>> 12) << 10) | pteRWX);
                ram.write64(l0Pt + 0x06L * 8L, ((roDataPa >>> 12) << 10) | pteRO);
                ram.write64(l0Pt + 0x07L * 8L, ((noExecPa >>> 12) << 10) | pteRW);
                ram.write64(l0Pt + 0x08L * 8L, ((dataPa >>> 12) << 10) | pteRW);

                // M-mode trap handler at mTrapPa:
                // Records (mcause, mtval) to [s10], bumps s10 += 16, bumps s11 += 1,
                // then sets mepc = s9 (next resume PC provided by test) or advances mepc += s8, and MRETs!
                // Using s9 != 0 ? (mepc = s9, s9 = 0) : (mepc += s8)
                writeWords(
                    ram,
                    mTrapPa,
                    encCsr(2, 5, 0, CsrFile.CSR_MCAUSE), // 0: csrr t0, mcause
                    encCsr(2, 6, 0, CsrFile.CSR_MTVAL), // 4: csrr t1, mtval
                    encS(0x23, 3, 26, 5, 0), // 8: sd t0, 0(s10)
                    encS(0x23, 3, 26, 6, 8), // 12: sd t1, 8(s10)
                    encI(0x13, 26, 0, 26, 16), // 16: addi s10, s10, 16
                    encI(0x13, 27, 0, 27, 1), // 20: addi s11, s11, 1
                    encB(0, 25, 0, 16), // 24: beq s9, x0, +16 (offset 40)
                    encCsr(1, 0, 25, CsrFile.CSR_MEPC), // 28: csrw mepc, s9
                    encI(0x13, 25, 0, 0, 0), // 32: li s9, 0
                    encJ(0, 16), // 36: j +16 (offset 52: mret)
                    encCsr(2, 7, 0, CsrFile.CSR_MEPC), // 40: csrr t2, mepc
                    encR(0x33, 7, 0, 7, 24, 0x00), // 44: add t2, t2, s8
                    encCsr(1, 0, 7, CsrFile.CSR_MEPC), // 48: csrw mepc, t2
                    0x3020_0073 // 52: mret
                );

                // S-mode test body at sCodePa (with TVM=1, TSR=1, TW=1, FS=OFF initially!)
                int[] sCode = new int[] {
                    // s8 = 4 (default 4-byte skip)
                    encI(0x13, 24, 0, 0, 4), // 0: li s8, 4
                    // 1. Load page fault (unmapped VA)
                    encI(0x03, 10, 3, 18, 0), // 4: ld a0, 0(s2=vaUnmapped)
                    // 2. Store page fault (RO page)
                    encS(0x23, 3, 19, 10, 0), // 8: sd a0, 0(s3=vaRoData)
                    // 3. Misaligned AMOADD.D at vaData + 3
                    encI(0x13, 11, 0, 20, 3), // 12: addi a1, s4(vaData), 3
                    encAmo(0x00, 3, 12, 11, 10), // 16: amoadd.d a2, a0, (a1)
                    // 4. Illegal 32-bit encoding
                    0xFFFF_FFFF, // 20: illegal 32-bit
                    // 5. FP with FS=OFF (FLW, FSW, FADD.D, CSRR fcsr)
                    encI(0x07, 1, 2, 20, 0), // 24: flw f1, 0(vaData)
                    encS(0x27, 2, 20, 1, 0), // 28: fsw f1, 0(vaData)
                    encR(0x53, 1, 0, 1, 2, 0x01), // 32: fadd.d f1, f1, f2
                    encCsr(2, 10, 0, CsrFile.CSR_FCSR), // 36: csrr a0, fcsr
                    // 6. TVM=1 (csrr satp & sfence.vma), TSR=1 (sret), TW=1 (wfi)
                    encCsr(2, 10, 0, CsrFile.CSR_SATP), // 40: csrr a0, satp -> TVM trap
                    encR(0x73, 0, 0, 0, 0, 0x09), // 44: sfence.vma -> TVM trap
                    0x1020_0073, // 48: sret -> TSR trap
                    0x1050_0073, // 52: wfi -> TW trap
                    // 7. Fetch page fault: jump to vaNoExec (!X), resume at offset 68 (s9 = vaSCode + 68)
                    encI(0x13, 25, 0, 1, 68), // 56: addi s9, ra(vaSCode), 68
                    encI(0x67, 0, 0, 21, 0), // 60: jalr x0, s5(vaNoExec), 0 -> fetch fault!
                    0x0000_0013, // 64: nop (skipped)
                    // 8. Illegal 16-bit compressed encoding (0x0000) + 16-bit C.NOP (0x0001) packed in 1 word!
                    encI(0x13, 24, 0, 0, 2), // 68: li s8, 2 (skip 2 bytes)
                    0x0001_0000, // 72: low16=0x0000 (illegal!), high16=0x0001 (C.NOP)
                    // 9. Done: ECALL from S-mode (hostSbiEnabled=false -> traps to M-mode, s9=mDone)
                    encI(0x13, 25, 0, 22, 0), // 76: mv s9, s6 (mDonePa in M-mode? No, stays S-mode -> wait: put WFI
                                              // after clearing TW or ECALL with s9)
                    0x0000_0073 // 80: ecall -> trap #15, resumes at offset 84? Let's just use s9 = vaSCode + 84 and
                                // finish in M-mode via ECALL!
                };
                writeWords(ram, sCodePa, sCode);
                // Offset 84: trap back to M-mode? Better: let M-mode check s11, OR test odd PC & access fault & zero
                // page right in M-mode first!
                // Place M-mode epilogue at vaSCode + 84 (mapped RWX) — actually just use a clean ECALL->M-mode or exit
                // via unhandled!
                // Wait: in M-mode we want to test odd PC, fetch access fault, and unallocated zero page TOO!
                // So at vaSCode + 84, let's put an ECALL with hostSbiEnabled=false -> M-mode trap handler sees
                // mcause==9?
                // Even simpler: set s9 = mPart2Pa? MRET restores MPP=S, so it's in S-mode. Put Part 2 right in M-mode
                // BEFORE dropping to S-mode!
                // Replace offset 76-80 with: jump back to S-mode stop (unmapped? No, just clear TW? No, let's set
                // hostSbiEnabled=true? No, keep hostSbiEnabled=false!)
                // Actually, let's just make M-mode drop to S-mode LAST and end with `s9 = vaSCode + 88` -> `ebreak` ->
                // M-mode? No, let M-mode stop on `WFI` at `BASE + 0x100`!
                // How do we get from S-mode to M-mode cleanly? Set `medeleg = 0` and in M-mode trap handler if `mcause
                // == 9` (ECALL_S), execute `wfi` directly!
                writeWords(
                    ram,
                    mTrapPa,
                    encCsr(2, 5, 0, CsrFile.CSR_MCAUSE), // 0: csrr t0, mcause
                    encCsr(2, 6, 0, CsrFile.CSR_MTVAL), // 4: csrr t1, mtval
                    encS(0x23, 3, 26, 5, 0), // 8: sd t0, 0(s10)
                    encS(0x23, 3, 26, 6, 8), // 12: sd t1, 8(s10)
                    encI(0x13, 26, 0, 26, 16), // 16: addi s10, s10, 16
                    encI(0x13, 27, 0, 27, 1), // 20: addi s11, s11, 1
                    encI(0x13, 7, 0, 0, 9), // 24: li t2, 9 (ECALL_S)
                    encB(1, 5, 7, 8), // 28: bne t0, t2, +8 (offset 36)
                    0x1050_0073, // 32: wfi (in M-mode -> clean exit!)
                    encB(0, 25, 0, 16), // 36: beq s9, x0, +16 (offset 52)
                    encCsr(1, 0, 25, CsrFile.CSR_MEPC), // 40: csrw mepc, s9
                    encI(0x13, 25, 0, 0, 0), // 44: li s9, 0
                    encJ(0, 16), // 48: j +16 (offset 64: mret)
                    encCsr(2, 7, 0, CsrFile.CSR_MEPC), // 52: csrr t2, mepc
                    encR(0x33, 7, 0, 7, 24, 0x00), // 56: add t2, t2, s8
                    encCsr(1, 0, 7, CsrFile.CSR_MEPC), // 60: csrw mepc, t2
                    0x3020_0073 // 64: mret
                );

                // M-mode Part 1 at BASE:
                // - Test unallocated sparse zero page fetch (BASE + 0x20_0000 -> never written -> page64==NULL ->
                // ILLEGAL_INSN tval=0!)
                // - Test fetch access fault (0x0000_0000_1000_0000 -> outside RAM -> INSN_ACCESS_FAULT!)
                // - Then enter S-mode at vaSCode with TVM|TSR|TW and FS=OFF!
                long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);
                long zeroCodePa = BASE + 0x0020_0000L; // untouched 64 KiB page!
                long outOfRamPa = 0x0000_0000_1000_0000L;
                long sModeMstatus = (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_TVM
                    | CsrFile.MSTATUS_TSR
                    | CsrFile.MSTATUS_TW; // FS == 0 (OFF)!

                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.getCsrs()
                    .setMtvec(mTrapPa);
                cpu.setReg(1, vaSCode); // ra = vaSCode
                cpu.setReg(2, satpVal);
                cpu.setReg(3, sModeMstatus);
                cpu.setReg(14, zeroCodePa);
                cpu.setReg(15, outOfRamPa);
                cpu.setReg(16, BASE + 16L); // resume after zeroCodePa fetch trap
                cpu.setReg(17, BASE + 28L); // resume after outOfRamPa fetch trap
                cpu.setReg(18, vaUnmapped);
                cpu.setReg(19, vaRoData);
                cpu.setReg(20, vaData);
                cpu.setReg(21, vaNoExec);
                cpu.setReg(26, logPa); // s10 = trap log ptr
                cpu.setReg(27, 0L); // s11 = trap count

                writeWords(
                    ram,
                    BASE,
                    encI(0x13, 25, 0, 16, 0), // 0: mv s9, a6 (BASE + 16)
                    encI(0x67, 0, 0, 14, 0), // 4: jalr x0, a4(zeroCodePa), 0 -> zero-page illegal insn!
                    0x0000_0013, // 8: nop
                    0x0000_0013, // 12: nop
                    encI(0x13, 25, 0, 17, 0), // 16: mv s9, a7 (BASE + 28)
                    encI(0x67, 0, 0, 15, 0), // 20: jalr x0, a5(outOfRamPa), 0 -> INSN_ACCESS_FAULT!
                    0x0000_0013, // 24: nop
                    encCsr(1, 0, 2, CsrFile.CSR_SATP), // 28: csrw satp, sp
                    encR(0x73, 0, 0, 0, 0, 0x09), // 32: sfence.vma
                    encCsr(1, 0, 1, CsrFile.CSR_MEPC), // 36: csrw mepc, vaSCode
                    encCsr(1, 0, 3, CsrFile.CSR_MSTATUS), // 40: csrw mstatus, sModeMstatus
                    0x3020_0073 // 44: mret -> S-mode at vaSCode
                );
            }
        };

        RiscVCpu ref = runDifferentialTest("ZeroFallback-AllTraps", ramSize, 5000, logPa, 18 * 16, handledSetup);
        assertEquals("Expected all 17 traps + final ECALL_S = 17 traps total", 17L, ref.getReg(27));

        // B. Odd PC (pc & 1 -> INSN_MISALIGNED) with handled M-mode trap
        runDifferentialTest("ZeroFallback-OddPC", 64 * 1024, 100, BASE, 0, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                long trapPc = BASE + 0x100L;
                cpu.reset(BASE + 1L); // odd PC!
                cpu.getCsrs()
                    .setMtvec(trapPc);
                writeWords(
                    ram,
                    trapPc,
                    encCsr(2, 10, 0, CsrFile.CSR_MCAUSE),
                    encCsr(2, 11, 0, CsrFile.CSR_MTVAL),
                    0x1050_0073);
            }
        });

        // C. Unhandled trap (mtvec == 0 -> EXIT_UNHANDLED_TRAP with 0 fallbacks and exact mcycle/minstret!)
        runDifferentialTest("ZeroFallback-UnhandledTrap", 64 * 1024, 100, BASE, 0, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.reset(BASE);
                cpu.getCsrs()
                    .setMtvec(0L); // unhandled!
                writeWords(
                    ram,
                    BASE,
                    encI(0x13, 10, 0, 0, 11), // addi a0, x0, 11
                    encI(0x13, 10, 0, 10, 22), // addi a0, a0, 22
                    0xFFFF_FFFF // illegal -> unhandled trap!
                );
            }
        });
    }

    /**
     * Verifies strict 3-way parity, {@code jitFallbackSteps == 0}, and exact {@code jitVmExitSteps}
     * across ALL host VM-exits: MMIO read/write (1/2/4/8B + FP FLW/FLD/FSW/FSD + faulting MMIO),
     * M-mode ECALL, S-mode SBI ECALL, and WFI (both yielding and waking on pending IRQ).
     */
    @Test
    public void testZeroFallbackAllVmExitsMmioEcallSbiWfi() throws Exception {
        final int ramSize = 64 * 1024;
        final long mmioBase = 0x1000_0000L;
        final long mmioSize = 0x1000L;
        final long faultMmioAddr = mmioBase + 0x2000L; // unmapped MMIO -> PhysicalBus raises LOAD_ACCESS_FAULT!
        final long trapPc = BASE + 0x400L;

        // Simple deterministic MMIO device supporting 1/2/4/8B read/write
        class TestMmioDevice implements com.ocriscv.platform.MmioDevice {

            final byte[] mem = new byte[256];

            @Override
            public long getBaseAddress() {
                return mmioBase;
            }

            @Override
            public long getSize() {
                return mmioSize;
            }

            @Override
            public int read8(long offset) {
                return mem[(int) offset & 0xFF] & 0xFF;
            }

            @Override
            public int read16(long offset) {
                int off = (int) offset & 0xFE;
                return (mem[off] & 0xFF) | ((mem[off + 1] & 0xFF) << 8);
            }

            @Override
            public int read32(long offset) {
                int off = (int) offset & 0xFC;
                return (mem[off] & 0xFF) | ((mem[off + 1] & 0xFF) << 8)
                    | ((mem[off + 2] & 0xFF) << 16)
                    | ((mem[off + 3] & 0xFF) << 24);
            }

            @Override
            public long read64(long offset) {
                long lo = read32(offset) & 0xFFFF_FFFFL;
                long hi = read32(offset + 4L) & 0xFFFF_FFFFL;
                return lo | (hi << 32);
            }

            @Override
            public void write8(long offset, int val) {
                mem[(int) offset & 0xFF] = (byte) val;
            }

            @Override
            public void write16(long offset, int val) {
                int off = (int) offset & 0xFE;
                mem[off] = (byte) val;
                mem[off + 1] = (byte) (val >>> 8);
            }

            @Override
            public void write32(long offset, int val) {
                int off = (int) offset & 0xFC;
                mem[off] = (byte) val;
                mem[off + 1] = (byte) (val >>> 8);
                mem[off + 2] = (byte) (val >>> 16);
                mem[off + 3] = (byte) (val >>> 24);
            }

            @Override
            public void write64(long offset, long val) {
                write32(offset, (int) val);
                write32(offset + 4L, (int) (val >>> 32));
            }

            @Override
            public void reset() {}

            @Override
            public void save(NBTTagCompound nbt) {}

            @Override
            public void load(NBTTagCompound nbt) {}
        }

        // Program:
        // 1. MMIO writes 1/2/4/8B + FSW/FSD -> 6 MMIO writes
        // 2. MMIO reads LB/LBU/LH/LHU/LW/LWU/LD/FLW/FLD -> 9 MMIO reads
        // 3. Faulting MMIO read at faultMmioAddr -> traps to trapPc (advances mepc+4 & MRET!) -> 1 MMIO read
        // 4. M-mode ECALL -> host advances PC + sets a7 += 100 -> 1 M-ECALL
        // 5. Switch to S-mode (hostSbiEnabled=true) -> S-mode SBI ECALL -> host advances PC + sets a7 += 200 -> 1 SBI
        // 6. WFI with pending IRQ (mip & mie != 0, SIE=0 so doesn't trap, but WFI MUST NOT yield!) -> 0 VM-exits
        // 7. Clear mie -> WFI yields (EXIT_WFI) -> 1 WFI VM-exit!
        // Total VM-exits = 6 + 9 + 1 + 1 + 1 + 1 = 19!
        final int[] prog = new int[] {
            // MMIO writes (base in x5 = mmioBase)
            encS(0x23, 0, 5, 6, 0), // sb x6(0x89), 0(x5)
            encS(0x23, 1, 5, 7, 2), // sh x7(0xF123), 2(x5)
            encS(0x23, 2, 5, 8, 4), // sw x8(0x87654321), 4(x5)
            encS(0x23, 3, 5, 9, 8), // sd x9(0xCAFEBABE11223344), 8(x5)
            encS(0x27, 2, 5, 1, 16), // fsw f1, 16(x5)
            encS(0x27, 3, 5, 2, 24), // fsd f2, 24(x5)
            // MMIO reads
            encI(0x03, 10, 0, 5, 0), // lb a0, 0(x5)
            encI(0x03, 11, 4, 5, 0), // lbu a1, 0(x5)
            encI(0x03, 12, 1, 5, 2), // lh a2, 2(x5)
            encI(0x03, 13, 5, 5, 2), // lhu a3, 2(x5)
            encI(0x03, 14, 2, 5, 4), // lw a4, 4(x5)
            encI(0x03, 15, 6, 5, 4), // lwu a5, 4(x5)
            encI(0x03, 16, 3, 5, 8), // ld a6, 8(x5)
            encI(0x07, 3, 2, 5, 16), // flw f3, 16(x5)
            encI(0x07, 4, 3, 5, 24), // fld f4, 24(x5)
            // Faulting MMIO read (x28 = faultMmioAddr)
            encI(0x03, 18, 2, 28, 0), // lw s2, 0(t3) -> MMIO fault -> trapPc sets s3=mcause & advances mepc+4
            // M-mode ECALL
            0x0000_0073, // ecall (M-mode)
            // Drop to S-mode at BASE + 88
            encCsr(1, 0, 29, CsrFile.CSR_MEPC), // csrw mepc, t4 (BASE + 88)
            encCsr(1, 0, 30, CsrFile.CSR_MSTATUS), // csrw mstatus, t5 (MPP=S, FS=DIRTY)
            0x3020_0073, // mret -> S-mode!
            0x0000_0013, // nop padding (offset 80)
            0x0000_0013, // nop padding (offset 84)
            // S-mode (offset 88):
            0x0000_0073, // 88: S-mode SBI ECALL!
            0x1050_0073, // 92: WFI with mip&mie!=0 (SSIP & SSIE set, SIE=0 -> wakes without yielding!)
            encCsr(7, 0, 2, CsrFile.CSR_SIE), // 96: csrrci x0, sie, 2 (clear SSIE so mip&mie==0)
            0x1050_0073 // 100: WFI -> yields (EXIT_WFI)!
        };

        final int[] trapCode = new int[] { encCsr(2, 19, 0, CsrFile.CSR_MCAUSE), // csrr s3, mcause
            encCsr(2, 20, 0, CsrFile.CSR_MTVAL), // csrr s4, mtval
            encCsr(2, 21, 0, CsrFile.CSR_MEPC), // csrr s5, mepc
            encI(0x13, 21, 0, 21, 4), // addi s5, s5, 4
            encCsr(1, 0, 21, CsrFile.CSR_MEPC), // csrw mepc, s5
            0x3020_0073 // mret
        };

        // Helper to initialize CPU + RAM + MMIO bus identically across all 3 backends
        RiscVCpu[] cpus = new RiscVCpu[3];
        long jitFallbacks = -1L;
        long jitVmExits = -1L;

        for (int backend = 0; backend < 3; backend++) {
            RamMemory ram = new RamMemory(BASE, ramSize);
            TestMmioDevice dev = new TestMmioDevice();
            com.ocriscv.platform.PhysicalBus bus = new com.ocriscv.platform.PhysicalBus(ram);
            bus.registerDevice(dev);

            NativeExecutionSession session = (backend > 0) ? new NativeExecutionSession(BASE, ramSize) : null;
            try {
                if (session != null) {
                    session.setJitEnabled(backend == 2);
                    ram.attachNativeHandle(session.getHandle());
                }
                RiscVCpu cpu = new RiscVCpu(bus);
                cpu.reset(BASE);
                cpu.setHostSbiEnabled(true);
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.getCsrs()
                    .setMtvec(trapPc);
                cpu.getCsrs()
                    .setMideleg(CsrFile.MIP_SSIP);
                cpu.getCsrs()
                    .setMie(CsrFile.MIP_SSIP);
                cpu.getCsrs()
                    .setMip(CsrFile.MIP_SSIP);
                cpu.setReg(5, mmioBase);
                cpu.setReg(6, 0x89L);
                cpu.setReg(7, 0xF123L);
                cpu.setReg(8, 0x8765_4321L);
                cpu.setReg(9, 0xCAFE_BABE_1122_3344L);
                cpu.setReg(17, 0L); // a7
                cpu.setReg(28, faultMmioAddr);
                cpu.setReg(29, BASE + 88L);
                cpu.setReg(30, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);
                cpu.getFpUnit()
                    .setFloat(1, -3.25f);
                cpu.getFpUnit()
                    .setDouble(2, 123.456789);
                writeWords(ram, BASE, prog);
                writeWords(ram, trapPc, trapCode);

                if (session != null) {
                    session.pushCpuStateToNative(cpu);
                }

                int finalExit = NativeCpuBridge.EXIT_BUDGET;
                for (int round = 0; round < 10; round++) {
                    int exit;
                    if (session == null) {
                        exit = NativeCpuBridge.EXIT_BUDGET;
                        for (int s = 0; s < 500; s++) {
                            RiscVCpu.StepOutcome o = cpu.step();
                            if (o != RiscVCpu.StepOutcome.CONTINUE) {
                                exit = outcomeToExitCode(o);
                                break;
                            }
                        }
                    } else {
                        NativeExecutionSession.SliceResult r = session.runBatch(cpu, bus, null, null, 500, 0L);
                        exit = r.exitCode;
                    }

                    if (exit == NativeCpuBridge.EXIT_ECALL) {
                        cpu.setReg(17, cpu.getReg(17) + 100L);
                        cpu.advancePcAfterEcall();
                        if (session != null) {
                            session.pushCpuRegsToNative(cpu);
                        }
                    } else if (exit == NativeCpuBridge.EXIT_SBI_ECALL) {
                        cpu.setReg(17, cpu.getReg(17) + 200L);
                        cpu.advancePcAfterEcall();
                        if (session != null) {
                            session.pushCpuRegsToNative(cpu);
                        }
                    } else {
                        finalExit = exit;
                        break;
                    }
                }
                assertEquals("Backend " + backend + " must finish at WFI", NativeCpuBridge.EXIT_WFI, finalExit);
                cpus[backend] = cpu;
                if (backend == 2 && session != null) {
                    jitFallbacks = session.getJitFallbackSteps();
                    jitVmExits = session.getJitVmExitSteps();
                }
                if (session != null) {
                    ram.detachNativeHandle();
                }
            } finally {
                if (session != null) {
                    session.close();
                }
            }
        }

        assertCpuStateEquals("ZeroFallback-VMExits [Interp]", cpus[0], cpus[1]);
        assertCpuStateEquals("ZeroFallback-VMExits [JIT]", cpus[0], cpus[2]);
        assertEquals("a7 must reflect both M-ECALL (+100) and S-SBI (+200)", 300L, cpus[0].getReg(17));
        assertEquals("Faulting MMIO mcause must be LOAD_ACCESS_FAULT (5)", 5L, cpus[0].getReg(19));
        assertEquals("Zero-fallback invariant on all VM-exits", 0L, jitFallbacks);
        assertEquals("Exact VM-exit count (6W + 9R + 1FaultR + 1MEcall + 1SBI + 1WFI = 19)", 19L, jitVmExits);
    }

    /**
     * Verifies strict 3-way parity AND {@code jitFallbackSteps == 0} across ALL 22 newly covered FP
     * instructions ({@code FCVT.*}, {@code FMIN/FMAX}, {@code FCLASS}), all 5 rounding modes
     * ({@code RNE/RTZ/RDN/RUP/RMM}) + {@code DYN}, {@code RDN} signed-zero cancellation, NaN/Inf/saturation,
     * and invalid rounding mode traps.
     */
    @Test
    public void testZeroFallbackFullFp22OpsAndAllRoundingModes() throws Exception {
        final int ramSize = 64 * 1024;
        final long dataAddr = BASE + 0x1000L;
        final long trapPc = BASE + 0x0800L;

        final ProgramSetup setup = new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.reset(BASE);
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.getCsrs()
                    .setMtvec(trapPc);
                cpu.getCsrs()
                    .setMstatus(
                        (3L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL
                            | CsrFile.MSTATUS_UXL_64
                            | CsrFile.MSTATUS_SXL_64);

                // Trap handler for invalid rounding mode tests: increment s11, advance mepc+4, mret
                writeWords(
                    ram,
                    trapPc,
                    encI(0x13, 27, 0, 27, 1), // addi s11, s11, 1
                    encCsr(2, 5, 0, CsrFile.CSR_MEPC),
                    encI(0x13, 5, 0, 5, 4),
                    encCsr(1, 0, 5, CsrFile.CSR_MEPC),
                    0x3020_0073);

                // Seed interesting FP values in f0..f15
                FpUnit fp = cpu.getFpUnit();
                fp.setDouble(0, 2.5); // tie-to-even edge
                fp.setDouble(1, -2.5);
                fp.setDouble(2, 3.7);
                fp.setDouble(3, -0.0);
                fp.setDouble(4, +0.0);
                fp.setDouble(5, Double.POSITIVE_INFINITY);
                fp.setDouble(6, Double.NEGATIVE_INFINITY);
                fp.setRawReg(7, 0x7FF0_0000_0000_0001L); // sNaN double
                fp.setRawReg(8, 0x7FF8_0000_0000_0000L); // qNaN double
                fp.setDouble(9, Double.MIN_VALUE); // +subnormal double
                fp.setDouble(10, -Double.MIN_VALUE); // -subnormal double
                fp.setFloat(11, 1.5f);
                fp.setFloat(12, -1.5f);
                fp.setFloat(13, -0.0f);
                fp.setFloat(14, +0.0f);
                fp.setRawReg(15, FpUnit.boxFloatBits(0x7F80_0001)); // sNaN float

                // Seed interesting integer values in x1..x6
                cpu.setReg(1, -42L);
                cpu.setReg(2, 0xFFFF_FFFFL); // UINT32_MAX
                cpu.setReg(3, Long.MIN_VALUE);
                cpu.setReg(4, -1L); // UINT64_MAX (high bit set!)
                cpu.setReg(5, 0x8000_0000_0000_0123L); // large unsigned 64-bit with LSB sticky bit!
                cpu.setReg(26, dataAddr); // s10 = output log

                int[] insns = new int[] {
                    // 1. FCVT.S.D & FCVT.D.S (normal + sNaN -> NV)
                    encR(0x53, 16, 0, 2, 1, 0x20), // fcvt.s.d f16, f2 (RNE)
                    encR(0x53, 17, 1, 7, 1, 0x20), // fcvt.s.d f17, f7 (sNaN, RTZ -> NV)
                    encR(0x53, 18, 2, 11, 0, 0x21), // fcvt.d.s f18, f11 (RDN)
                    encR(0x53, 19, 3, 15, 0, 0x21), // fcvt.d.s f19, f15 (sNaN, RUP -> NV)
                    // 2. FCVT.{S,D}.{W,WU,L,LU} (all 8 variants, incl. high-bit LU!)
                    encR(0x53, 20, 0, 1, 0, 0x68), // fcvt.s.w f20, x1
                    encR(0x53, 21, 1, 2, 1, 0x68), // fcvt.s.wu f21, x2
                    encR(0x53, 22, 2, 3, 2, 0x68), // fcvt.s.l f22, x3
                    encR(0x53, 23, 3, 4, 3, 0x68), // fcvt.s.lu f23, x4 (UINT64_MAX)
                    encR(0x53, 24, 4, 1, 0, 0x69), // fcvt.d.w f24, x1 (RMM)
                    encR(0x53, 25, 7, 2, 1, 0x69), // fcvt.d.wu f25, x2 (DYN)
                    encR(0x53, 26, 0, 3, 2, 0x69), // fcvt.d.l f26, x3
                    encR(0x53, 27, 0, 5, 3, 0x69), // fcvt.d.lu f27, x5 (high-bit + sticky!)
                    // 3. FMIN/FMAX.{S,D} (-0.0 vs +0.0, NaN, sNaN)
                    encR(0x53, 28, 0, 3, 4, 0x15), // fmin.d f28, -0.0, +0.0 -> -0.0
                    encR(0x53, 29, 1, 3, 4, 0x15), // fmax.d f29, -0.0, +0.0 -> +0.0
                    encR(0x53, 30, 0, 13, 14, 0x14), // fmin.s f30, -0.0f, +0.0f -> -0.0f
                    encR(0x53, 31, 1, 11, 15, 0x14), // fmax.s f31, 1.5f, sNaN -> 1.5f + NV
                    // 4. FCVT.{W,WU,L,LU}.{S,D} across all 5 rounding modes + DYN + saturation!
                    encR(0x53, 10, 0, 0, 0, 0x61), // fcvt.w.d a0, 2.5, RNE -> 2
                    encS(0x23, 3, 26, 10, 0), encR(0x53, 10, 4, 0, 0, 0x61), // fcvt.w.d a0, 2.5, RMM -> 3
                    encS(0x23, 3, 26, 10, 8), encR(0x53, 10, 1, 1, 0, 0x61), // fcvt.w.d a0, -2.5, RTZ -> -2
                    encS(0x23, 3, 26, 10, 16), encR(0x53, 10, 2, 1, 0, 0x61), // fcvt.w.d a0, -2.5, RDN -> -3
                    encS(0x23, 3, 26, 10, 24), encR(0x53, 10, 3, 2, 1, 0x61), // fcvt.wu.d a0, 3.7, RUP -> 4
                    encS(0x23, 3, 26, 10, 32), encR(0x53, 10, 0, 5, 2, 0x61), // fcvt.l.d a0, +Inf -> INT64_MAX + NV
                    encS(0x23, 3, 26, 10, 40), encR(0x53, 10, 0, 6, 3, 0x61), // fcvt.lu.d a0, -Inf -> 0 + NV
                    encS(0x23, 3, 26, 10, 48), encR(0x53, 10, 0, 8, 1, 0x61), // fcvt.wu.d a0, qNaN -> -1 + NV
                    encS(0x23, 3, 26, 10, 56), encR(0x53, 10, 4, 11, 2, 0x60), // fcvt.l.s a0, 1.5f, RMM -> 2
                    encS(0x23, 3, 26, 10, 64), encR(0x53, 10, 2, 12, 3, 0x60), // fcvt.lu.s a0, -1.5f, RDN -> 0 + NV
                    encS(0x23, 3, 26, 10, 72),
                    // 5. FCLASS.{S,D} on all classes (accumulated via shifts into s0)
                    encR(0x53, 11, 1, 6, 0, 0x71), // fclass.d a1, -Inf (bit 0)
                    encS(0x23, 3, 26, 11, 80), encR(0x53, 11, 1, 10, 0, 0x71), // fclass.d a1, -subnorm (bit 2)
                    encS(0x23, 3, 26, 11, 88), encR(0x53, 11, 1, 9, 0, 0x71), // fclass.d a1, +subnorm (bit 5)
                    encS(0x23, 3, 26, 11, 96), encR(0x53, 11, 1, 7, 0, 0x71), // fclass.d a1, sNaN (bit 8)
                    encS(0x23, 3, 26, 11, 104), encR(0x53, 11, 1, 15, 0, 0x70), // fclass.s a1, sNaN (bit 8)
                    encS(0x23, 3, 26, 11, 112),
                    // 6. Dynamic frm=2 (RDN) exact cancellation (-0.0) on FADD.D & FMADD.D + static RTZ/RUP/RMM ops
                    encCsr(5, 0, 2, CsrFile.CSR_FRM), // csrrwi x0, frm, 2 (RDN)
                    encR(0x53, 16, 7, 0, 1, 0x01), // fadd.d f16, 2.5, -2.5 (DYN=RDN -> -0.0!)
                    encR4(0x43, 17, 7, 0, 4, 1, 4), // fmadd.d f17, 2.5, +0.0, +0.0 (DYN=RDN)
                    encR(0x53, 18, 1, 0, 2, 0x09), // fmul.d f18, 2.5, 3.7 (RTZ)
                    encR(0x53, 19, 3, 2, 0, 0x0D), // fdiv.d f19, 3.7, 2.5 (RUP)
                    encR(0x53, 20, 4, 0, 0, 0x2D), // fsqrt.d f20, 2.5 (RMM)
                    // 7. Invalid rounding modes (static rm=5, rm=6, and DYN with frm=5 -> 3 illegal traps!)
                    encR(0x53, 16, 5, 0, 1, 0x01), // fadd.d rm=5 -> trap #1
                    encR(0x53, 16, 6, 0, 1, 0x09), // fmul.d rm=6 -> trap #2
                    encCsr(5, 0, 5, CsrFile.CSR_FRM), // csrrwi x0, frm, 5 (invalid dynamic rm!)
                    encR(0x53, 16, 7, 0, 1, 0x01), // fadd.d rm=DYN (frm=5) -> trap #3
                    0x1050_0073 // wfi
                };
                writeWords(ram, BASE, insns);
            }
        };

        RiscVCpu ref = runDifferentialTest("ZeroFallback-FullFP22-AllRM", ramSize, 5000, dataAddr, 120, setup);
        assertEquals("Expected 3 invalid-rm traps", 3L, ref.getReg(27));
        assertEquals(
            "RDN exact cancellation (2.5 + -2.5) must be -0.0",
            Long.MIN_VALUE,
            ref.getFpUnit()
                .getRawReg(16));
    }

    /**
     * Verifies strict 3-way parity AND {@code jitFallbackSteps == 0} across all remaining CSRs
     * ({@code mstatus}/{@code sstatus}/{@code mip}/{@code sip}/{@code mie}/{@code sie}/{@code mcycle}/
     * {@code minstret}/{@code cycle}/{@code instret}/{@code time}/{@code misa}/{@code medeleg}/{@code mideleg}/
     * {@code mcounteren}/{@code scounteren}/{@code pmp*}/{@code mvendorid}/{@code marchid}/{@code mimpid}/
     * {@code mhartid}), {@code MRET}, {@code EBREAK}, and active CLINT ticking ({@code ticksPer256 > 0}).
     */
    @Test
    public void testZeroFallbackAllCsrsMretEbreakAndLiveClintCounters() throws Exception {
        final int ramSize = 64 * 1024;
        final long trapPc = BASE + 0x400L;
        final long sCodePc = BASE + 0x800L;
        final long logAddr = BASE + 0x1000L;
        final long ticksPer256 = 17L;

        // 3-way run with active ClintDevice ticking every 256 insns!
        RiscVCpu[] cpus = new RiscVCpu[3];
        long[] mtimes = new long[3];
        long jitFallbacks = -1L;

        for (int backend = 0; backend < 3; backend++) {
            RamMemory ram = new RamMemory(BASE, ramSize);
            com.ocriscv.platform.ClintDevice clint = new com.ocriscv.platform.ClintDevice();
            NativeExecutionSession session = (backend > 0) ? new NativeExecutionSession(BASE, ramSize) : null;
            try {
                if (session != null) {
                    session.setJitEnabled(backend == 2);
                    ram.attachNativeHandle(session.getHandle());
                }
                RiscVCpu cpu = new RiscVCpu(ram);
                cpu.reset(BASE);
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.getCsrs()
                    .setMtvec(trapPc);
                clint.attachCsrs(cpu.getCsrs());
                clint.write64(com.ocriscv.platform.ClintDevice.MTIME_OFFSET, 100L);
                cpu.setReg(26, logAddr); // s10 = log ptr
                cpu.setReg(27, 0L); // s11 = trap counter
                cpu.setReg(28, sCodePc); // t3 = S-mode target

                // M-mode trap handler: log (mcause, mtval), advance mepc+4, mret
                writeWords(
                    ram,
                    trapPc,
                    encCsr(2, 5, 0, CsrFile.CSR_MCAUSE),
                    encCsr(2, 6, 0, CsrFile.CSR_MTVAL),
                    encS(0x23, 3, 26, 5, 0),
                    encS(0x23, 3, 26, 6, 8),
                    encI(0x13, 26, 0, 26, 16),
                    encI(0x13, 27, 0, 27, 1),
                    encCsr(2, 7, 0, CsrFile.CSR_MEPC),
                    encI(0x13, 7, 0, 7, 4),
                    encCsr(1, 0, 7, CsrFile.CSR_MEPC),
                    0x3020_0073);

                // M-mode test body: loop 300 iterations (crosses 256-insn CLINT boundary!), read live counters & all
                // CSRs, EBREAK, MRET->S
                writeWords(
                    ram,
                    BASE,
                    encI(0x13, 5, 0, 0, 300), // 0: li t0, 300
                    encI(0x13, 5, 0, 5, -1), // 4: loop: addi t0, t0, -1
                    encB(1, 5, 0, -4), // 8: bne t0, x0, -4 (600 insns -> crosses 256 twice!)
                    // Read live time/mcycle/minstret/cycle/instret while CLINT ticked!
                    encCsr(2, 10, 0, CsrFile.CSR_TIME), // csrr a0, time
                    encCsr(2, 11, 0, CsrFile.CSR_MCYCLE), // csrr a1, mcycle
                    encCsr(2, 12, 0, CsrFile.CSR_MINSTRET), // csrr a2, minstret
                    encCsr(2, 13, 0, CsrFile.CSR_CYCLE), // csrr a3, cycle
                    encCsr(2, 14, 0, CsrFile.CSR_INSTRET), // csrr a4, instret
                    // Write mcycle & minstret, then read back!
                    encI(0x13, 6, 0, 0, 777),
                    encCsr(1, 0, 6, CsrFile.CSR_MCYCLE),
                    encCsr(2, 15, 0, CsrFile.CSR_MCYCLE), // must be 778!
                    // All remaining M-mode CSRs + RO/unknown traps
                    encCsr(2, 16, 0, CsrFile.CSR_MISA),
                    encCsr(2, 17, 0, CsrFile.CSR_MARCHID),
                    encCsr(2, 18, 0, CsrFile.CSR_MIMPID),
                    encCsr(2, 19, 0, CsrFile.CSR_MVENDORID),
                    encCsr(1, 0, 6, CsrFile.CSR_PMPADDR0),
                    encCsr(2, 20, 0, CsrFile.CSR_PMPCFG0),
                    encI(0x13, 7, 0, 0, 7),
                    encCsr(1, 0, 7, CsrFile.CSR_MCOUNTEREN),
                    encCsr(1, 0, 7, CsrFile.CSR_SCOUNTEREN),
                    encCsr(6, 0, 2, CsrFile.CSR_MIDELEG), // delegate SSIP
                    encCsr(6, 0, 2, CsrFile.CSR_MIP), // set SSIP
                    encCsr(2, 21, 0, CsrFile.CSR_SIP), // read live sip while CLINT ticking!
                    encCsr(7, 0, 2, CsrFile.CSR_SIP), // clear SSIP via sip write
                    encCsr(1, 0, 6, CsrFile.CSR_MVENDORID), // RO write -> illegal trap #1 (tval = 0xF11)!
                    encCsr(2, 0, 0, 0xFFF), // unknown CSR -> illegal trap #2 (tval = 0xFFF)!
                    0x0010_0073, // EBREAK -> breakpoint trap #3 (cause=3, tval=pc)!
                    // MRET to S-mode at sCodePc (clearing MPRV!)
                    encCsr(1, 0, 28, CsrFile.CSR_MEPC),
                    encI(0x13, 8, 0, 0, 1),
                    encI(0x13, 8, 1, 8, 11), // MPP = S (1 << 11)
                    encI(0x13, 9, 0, 0, 1),
                    encI(0x13, 9, 1, 9, 17), // MPRV = (1 << 17)
                    encR(0x33, 8, 6, 8, 9, 0x00), // s0 = MPP=S | MPRV
                    encCsr(1, 0, 8, CsrFile.CSR_MSTATUS), // csrw mstatus, s0
                    0x3020_0073 // mret -> S-mode (MPRV must be cleared!)
                );

                // S-mode at sCodePc: read time/cycle/instret (permitted by mcounteren=7), then WFI!
                writeWords(
                    ram,
                    sCodePc,
                    encCsr(2, 22, 0, CsrFile.CSR_TIME),
                    encCsr(2, 23, 0, CsrFile.CSR_CYCLE),
                    encCsr(2, 24, 0, CsrFile.CSR_INSTRET),
                    0x1050_0073);

                if (session != null) {
                    session.pushCpuStateToNative(cpu);
                    NativeExecutionSession.SliceResult res = session
                        .runBatch(cpu, cpu.getBus(), clint, null, 5000, ticksPer256);
                    assertEquals("Backend " + backend + " exit WFI", NativeCpuBridge.EXIT_WFI, res.exitCode);
                    if (backend == 2) {
                        jitFallbacks = session.getJitFallbackSteps();
                    }
                    ram.detachNativeHandle();
                } else {
                    int accum = 0;
                    int exit = NativeCpuBridge.EXIT_BUDGET;
                    for (int s = 0; s < 5000; s++) {
                        RiscVCpu.StepOutcome o = cpu.step();
                        accum++;
                        if (accum >= 256) {
                            accum -= 256;
                            clint.tick(ticksPer256, cpu.getCsrs());
                        }
                        if (o != RiscVCpu.StepOutcome.CONTINUE) {
                            exit = outcomeToExitCode(o);
                            break;
                        }
                    }
                    assertEquals("Java exit WFI", NativeCpuBridge.EXIT_WFI, exit);
                }
                cpus[backend] = cpu;
                mtimes[backend] = clint.getMtime();
            } finally {
                if (session != null) {
                    session.close();
                }
            }
        }

        assertCpuStateEquals("ZeroFallback-CSRs-MRET-EBREAK [Interp]", cpus[0], cpus[1]);
        assertCpuStateEquals("ZeroFallback-CSRs-MRET-EBREAK [JIT]", cpus[0], cpus[2]);
        assertEquals("mtime parity [Interp]", mtimes[0], mtimes[1]);
        assertEquals("mtime parity [JIT]", mtimes[0], mtimes[2]);
        assertEquals("mcycle write + 1 read parity", 778L, cpus[0].getReg(15));
        assertEquals("3 traps (RO CSR, unknown CSR, EBREAK)", 3L, cpus[0].getReg(27));
        assertTrue("Live rdtime must have ticked past 100", cpus[0].getReg(10) > 100L);
        assertEquals("Zero-fallback invariant on all CSRs + MRET + EBREAK + CLINT", 0L, jitFallbacks);
    }

    /**
     * Verifies strict 3-way parity AND {@code jitFallbackSteps == 0} across {@code MPRV=1},
     * cross-4K unaligned loads/stores, SMC write into the active TB's own code page, {@code LR/SC}
     * reservation-active stores, and {@code BUDGET_LT_TB} across {@code budget = 1..15} and CLINT
     * 256-insn timer boundaries.
     */
    @Test
    public void testZeroFallbackMprvCross4kSmcLrScAndBudgetLtTb() throws Exception {
        // 1. MPRV=1 + Cross-4K unaligned Sv39 load/store + SMC active TB write + LR/SC reservation-active store
        final int ramSize = 4 * 1024 * 1024;
        final long rootPt = BASE + 0x0010_0000L;
        final long l1Pt = BASE + 0x0010_1000L;
        final long l0Pt = BASE + 0x0010_2000L;
        final long pageAPa = BASE + 0x0011_0000L;
        final long pageBPa = BASE + 0x0012_7000L; // non-contiguous second physical page!
        final long vaPageA = 0x0000_0000_0001_0000L;
        final long smcSlotPc = BASE + 0x0200L;

        RiscVCpu ref1 = runDifferentialTest(
            "ZeroFallback-MPRV-Cross4K-SMC-LRSC",
            ramSize,
            5000,
            pageBPa,
            16,
            new ProgramSetup() {

                @Override
                public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                    long pteS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                    ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteS);
                    ram.write64(rootPt + 0L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                    ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);
                    ram.write64(l0Pt + 0x10L * 8L, ((pageAPa >>> 12) << 10) | pteS);
                    ram.write64(l0Pt + 0x11L * 8L, ((pageBPa >>> 12) << 10) | pteS);

                    long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);
                    cpu.reset(BASE);
                    cpu.getCsrs()
                        .setMisa(CsrFile.MISA_RV64GC);
                    cpu.setReg(2, satpVal);
                    cpu.setReg(5, vaPageA + 0xFFCL); // straddles 0xFFC..0x1003 across pageAPa -> pageBPa!
                    cpu.setReg(6, 0x1122_3344_5566_7788L);
                    cpu.setReg(7, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_MPRV); // MPP=S, MPRV=1
                    cpu.setReg(8, (3L << CsrFile.MSTATUS_MPP_SHIFT)); // MPP=M, MPRV=0
                    cpu.setReg(9, smcSlotPc);
                    cpu.setReg(10, encI(0x13, 20, 0, 0, 99)); // patched insn: li s4, 99
                    cpu.setReg(11, pageAPa + 0x100L); // LR/SC target

                    // SMC target function at smcSlotPc (initially li s4, 11; ret)
                    writeWords(ram, smcSlotPc, encI(0x13, 20, 0, 0, 11), encI(0x67, 0, 0, 1, 0));

                    writeWords(
                        ram,
                        BASE,
                        // Enable Sv39 satp + MPRV=1 (M-mode data accesses translate through Sv39!)
                        encCsr(1, 0, 2, CsrFile.CSR_SATP),
                        encR(0x73, 0, 0, 0, 0, 0x09),
                        encCsr(1, 0, 7, CsrFile.CSR_MSTATUS), // MPRV=1, MPP=S
                        // Cross-4K unaligned 8B store & load through Sv39 under MPRV=1!
                        encS(0x23, 3, 5, 6, 0), // sd t1, 0(vaPageA + 0xFFC)
                        encI(0x03, 12, 3, 5, 0), // ld a2, 0(vaPageA + 0xFFC)
                        // Turn off MPRV
                        encCsr(1, 0, 8, CsrFile.CSR_MSTATUS),
                        // Call smcSlotPc once to compile its TB, then overwrite smcSlotPc (same 4K page as BASE!), then
                        // call again!
                        encI(0x67, 1, 0, 9, 0), // jalr ra, smcSlotPc -> s4 = 11
                        encI(0x13, 21, 0, 20, 0), // mv s5, s4 (11)
                        encS(0x23, 2, 9, 10, 0), // sw a0, 0(smcSlotPc) -> SMC write to active code page!
                        encI(0x67, 1, 0, 9, 0), // jalr ra, smcSlotPc -> s4 MUST be 99!
                        // LR/SC with non-overlapping & overlapping normal stores while res_valid != 0
                        encAmo(0x02, 3, 13, 11, 0), // lr.d a3, (a1)
                        encS(0x23, 3, 11, 6, 16), // sd t1, 16(a1) -> different 8B line, res stays valid!
                        encAmo(0x03, 3, 14, 11, 6), // sc.d a4, t1, (a1) -> MUST succeed (0)!
                        encAmo(0x02, 3, 15, 11, 0), // lr.d a5, (a1)
                        encS(0x23, 3, 11, 6, 0), // sd t1, 0(a1) -> SAME 8B line, invalidates res!
                        encAmo(0x03, 3, 16, 11, 6), // sc.d a6, t1, (a1) -> MUST fail (1)!
                        0x1050_0073 // wfi
                    );
                }
            });

        assertEquals("MPRV cross-4K load value", 0x1122_3344_5566_7788L, ref1.getReg(12));
        assertEquals("Pre-SMC result", 11L, ref1.getReg(21));
        assertEquals("Post-SMC result", 99L, ref1.getReg(20));
        assertEquals("Non-overlapping store must keep LR/SC valid (0)", 0L, ref1.getReg(14));
        assertEquals("Overlapping store must invalidate LR/SC (1)", 1L, ref1.getReg(16));

        // 2. BUDGET_LT_TB sweep: 12-instruction loop executed with budget = 1..15 across CLINT 256-insn boundaries!
        final int smallRam = 64 * 1024;
        final long timerTrapPc = BASE + 0x200L;
        final int[] loopProg = new int[] {
            // 12-instruction TB!
            encI(0x13, 10, 0, 10, 1), // addi a0, a0, 1
            encI(0x13, 11, 0, 11, 2), // addi a1, a1, 2
            encI(0x13, 12, 0, 12, 3), // addi a2, a2, 3
            encR(0x33, 13, 0, 10, 11, 0x00), // add a3, a0, a1
            encR(0x33, 13, 4, 13, 12, 0x00), // xor a3, a3, a2
            encI(0x13, 14, 0, 14, 5), // addi a4, a4, 5
            encR(0x33, 15, 0, 15, 13, 0x00), // add a5, a5, a3
            encR(0x33, 16, 0, 16, 14, 0x00), // add a6, a6, a4
            encI(0x13, 5, 0, 5, 1), // addi t0, t0, 1
            encI(0x13, 6, 0, 6, -1), // addi t1, t1, -1
            encB(1, 6, 0, -40), // bne t1, x0, -40 (back to offset 0!)
            0x1050_0073 // wfi
        };
        final int[] timerHandler = new int[] { encI(0x13, 27, 0, 27, 1), // addi s11, s11, 1
            encCsr(7, 0, 0, CsrFile.CSR_MIE), // dummy
            encI(0x13, 7, 0, 0, 0x80), // li t2, MTIE (0x80)
            encCsr(3, 0, 7, CsrFile.CSR_MIE), // csrc mie, t2 (disable MTIE)
            0x3020_0073 // mret
        };

        for (int sliceBudget = 1; sliceBudget <= 15; sliceBudget++) {
            final int totalStepsTarget = 300; // crosses 256-insn CLINT timer boundary mid-TB!
            RamMemory javaRam = new RamMemory(BASE, smallRam);
            RiscVCpu javaCpu = new RiscVCpu(javaRam);
            com.ocriscv.platform.ClintDevice javaClint = new com.ocriscv.platform.ClintDevice();
            setupBudgetLtTbProgram(javaRam, javaCpu, javaClint, timerTrapPc, loopProg, timerHandler);
            int accum = 0;
            for (int s = 0; s < totalStepsTarget; s++) {
                RiscVCpu.StepOutcome o = javaCpu.step();
                accum++;
                if (accum >= 256) {
                    accum -= 256;
                    javaClint.tick(5L, javaCpu.getCsrs());
                }
                if (o != RiscVCpu.StepOutcome.CONTINUE) break;
            }

            NativeExecutionSession jitSession = new NativeExecutionSession(BASE, smallRam);
            try {
                jitSession.setJitEnabled(true);
                RamMemory jitRam = new RamMemory(BASE, smallRam);
                jitRam.attachNativeHandle(jitSession.getHandle());
                RiscVCpu jitCpu = new RiscVCpu(jitRam);
                com.ocriscv.platform.ClintDevice jitClint = new com.ocriscv.platform.ClintDevice();
                setupBudgetLtTbProgram(jitRam, jitCpu, jitClint, timerTrapPc, loopProg, timerHandler);
                jitSession.pushCpuStateToNative(jitCpu);

                int remaining = totalStepsTarget;
                while (remaining > 0) {
                    int stepNow = Math.min(sliceBudget, remaining);
                    NativeExecutionSession.SliceResult r = jitSession
                        .runBatch(jitCpu, jitCpu.getBus(), jitClint, null, stepNow, 5L);
                    remaining -= r.stepsExecuted;
                    if (r.exitCode != NativeCpuBridge.EXIT_BUDGET || r.stepsExecuted == 0) {
                        break;
                    }
                }
                assertCpuStateEquals("BUDGET_LT_TB slice=" + sliceBudget, javaCpu, jitCpu);
                assertEquals("BUDGET_LT_TB mtime slice=" + sliceBudget, javaClint.getMtime(), jitClint.getMtime());
                assertEquals("BUDGET_LT_TB timer IRQ fired slice=" + sliceBudget, 1L, jitCpu.getReg(27));
                assertEquals("BUDGET_LT_TB zero-fallback slice=" + sliceBudget, 0L, jitSession.getJitFallbackSteps());
                jitRam.detachNativeHandle();
            } finally {
                jitSession.close();
            }
        }
    }

    private static void setupBudgetLtTbProgram(RamMemory ram, RiscVCpu cpu, com.ocriscv.platform.ClintDevice clint,
        long trapPc, int[] loopProg, int[] timerHandler) throws TrapException {
        cpu.reset(BASE);
        cpu.getCsrs()
            .setMisa(CsrFile.MISA_RV64GC);
        cpu.getCsrs()
            .setMtvec(trapPc);
        cpu.getCsrs()
            .setMstatus((3L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_MIE);
        cpu.getCsrs()
            .setMie(CsrFile.MIP_MTIP);
        clint.attachCsrs(cpu.getCsrs());
        clint.write64(com.ocriscv.platform.ClintDevice.MTIME_OFFSET, 0L);
        clint.write64(com.ocriscv.platform.ClintDevice.MTIMECMP_OFFSET, 5L); // fires at exact 256th instruction!
        cpu.setReg(6, 50L);
        writeWords(ram, BASE, loopProg);
        writeWords(ram, trapPc, timerHandler);
    }

    // -------------------------------------------------------------------------
    // Stage 2 v0.13.0: Native Linear VRAM Aperture 3-Way Parity & Zero-VM-Exit
    // -------------------------------------------------------------------------

    @Test
    public void testNativeVramApertureThreeWayParityZeroVmExit() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final int fbW = 128;
        final int fbH = 128;
        final int totalSteps = 300;
        final long rootPt = BASE + 0x0010_0000L;
        final long l1Pt = BASE + 0x0010_1000L;
        final long l0Pt = BASE + 0x0010_2000L;
        final long vaVramPage0 = 0x0000_0000_0002_0000L;

        final ProgramSetup vramProgram = new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                long pteS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
                // Identity-map RAM 1 GiB leaf at 0x8000_0000
                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteS);
                // Map vaVramPage0 -> VRAM page 0 (0x5000_0000) and vaVramPage0 + 4K -> VRAM page 2 (0x5000_2000)
                ram.write64(rootPt + 0L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l0Pt + 0x20L * 8L, ((FramebufferDevice.BASE_ADDR >>> 12) << 10) | pteS);
                ram.write64(l0Pt + 0x21L * 8L, (((FramebufferDevice.BASE_ADDR + 0x2000L) >>> 12) << 10) | pteS);

                long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);
                cpu.reset(BASE);
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                cpu.setReg(2, satpVal);
                cpu.setReg(3, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_MPRV); // MPRV=1, MPP=S
                cpu.setReg(4, (3L << CsrFile.MSTATUS_MPP_SHIFT)); // MPRV=0, MPP=M
                cpu.setReg(5, FramebufferDevice.BASE_ADDR); // t0: physical VRAM base
                cpu.setReg(6, 0x0011_2233_00AA_BBCCL); // t1: 2 pixels
                cpu.setReg(7, 0x0044_5566L); // t2: 1 pixel
                cpu.setReg(8, 0x1234L); // s0: halfword
                cpu.setReg(9, 0x5AL); // s1: byte
                cpu.setReg(10, vaVramPage0 + 0xFFCL); // a0: straddles VRAM page 0 -> non-contiguous VRAM page 2!
                cpu.setReg(28, FramebufferDevice.BASE_ADDR + 0x4100L); // t3: y=32, x=64 (tile (2,1))
                cpu.setReg(29, 8L); // t4: 8 loop iterations = 16 pixels

                writeWords(
                    ram,
                    BASE,
                    // 1. M-mode bare 8/4/2/1-byte aligned & unaligned VRAM stores
                    encS(0x23, 3, 5, 6, 0), // sd t1, 0(t0)
                    encS(0x23, 2, 5, 7, 16), // sw t2, 16(t0)
                    encS(0x23, 1, 5, 8, 22), // sh s0, 22(t0)
                    encS(0x23, 0, 5, 9, 25), // sb s1, 25(t0)
                    encS(0x23, 3, 5, 6, 3), // sd t1, 3(t0) -> unaligned 8B store!
                    encS(0x23, 2, 5, 7, 133), // sw t2, 133(t0) -> unaligned 4B store in tile (1,0)!
                    // 2. M-mode bare 8/4/2/1-byte aligned & unaligned VRAM loads
                    encI(0x03, 11, 3, 5, 0), // ld a1, 0(t0)
                    encI(0x03, 12, 3, 5, 3), // ld a2, 3(t0)
                    encI(0x03, 13, 2, 5, 16), // lw a3, 16(t0)
                    encI(0x03, 14, 6, 5, 133), // lwu a4, 133(t0)
                    encI(0x03, 15, 5, 5, 22), // lhu a5, 22(t0)
                    encI(0x03, 16, 4, 5, 25), // lbu a6, 25(t0)
                    encI(0x03, 17, 0, 5, 25), // lb a7, 25(t0)
                    // 3. Tight loop writing 16 pixels into tile (2,1)
                    encS(0x23, 3, 28, 6, 0), // loop: sd t1, 0(t3)
                    encI(0x13, 28, 0, 28, 8), // addi t3, t3, 8
                    encI(0x13, 29, 0, 29, -1), // addi t4, t4, -1
                    encB(1, 29, 0, -12), // bne t4, x0, loop
                    // 4. Sv39 MPRV=1 cross-4KiB-page unaligned VRAM store + load
                    encCsr(1, 0, 2, CsrFile.CSR_SATP),
                    encR(0x73, 0, 0, 0, 0, 0x09), // sfence.vma
                    encCsr(1, 0, 3, CsrFile.CSR_MSTATUS), // MPRV=1, MPP=S
                    encS(0x23, 3, 10, 6, 0), // sd t1, 0(vaVramPage0 + 0xFFC)
                    encI(0x03, 18, 3, 10, 0), // ld s2, 0(vaVramPage0 + 0xFFC)
                    encCsr(1, 0, 4, CsrFile.CSR_MSTATUS), // MPRV=0
                    // 5. Self-loop -> exits cleanly on EXIT_BUDGET with ZERO VM-exits!
                    encJ(0, 0) // j .
                );
            }
        };

        // 1. Pure-Java reference run
        RamMemory javaRam = new RamMemory(BASE, ramSize);
        PhysicalBus javaBus = new PhysicalBus(javaRam);
        FramebufferDevice javaFb = new FramebufferDevice(fbW, fbH);
        javaBus.registerDevice(javaFb);
        RiscVCpu javaCpu = new RiscVCpu(javaBus);
        vramProgram.setup(javaRam, javaCpu);
        for (int i = 0; i < totalSteps; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, javaCpu.step());
        }
        ScreenT4Buffer javaScreen = new ScreenT4Buffer(fbW, fbH);
        javaScreen.drainDirtyTileIndices(javaScreen.getTotalTiles());
        int javaDirtyCount = javaFb.getDirtyTileCount();
        assertTrue("Pure-Java VRAM writes must dirty multiple tiles", javaDirtyCount >= 4);
        assertEquals(0x0011_2233_00AA_BBCCL, javaCpu.getReg(12));
        assertEquals(0x0044_5566L, javaCpu.getReg(13));
        assertEquals(0x0044_5566L, javaCpu.getReg(14));
        assertEquals(0x1234L, javaCpu.getReg(15));
        assertEquals(0x5AL, javaCpu.getReg(16));
        assertEquals(0x0011_2233_00AA_BBCCL, javaCpu.getReg(18));
        javaFb.syncDirtyTilesTo(javaScreen);

        // 2. JNI C-Interpreter run with Native VRAM Aperture attached
        NativeExecutionSession interpSession = new NativeExecutionSession(BASE, ramSize);
        try {
            interpSession.setJitEnabled(false);
            RamMemory interpRam = new RamMemory(BASE, ramSize);
            interpRam.attachNativeHandle(interpSession.getHandle());
            PhysicalBus interpBus = new PhysicalBus(interpRam);
            FramebufferDevice interpFb = new FramebufferDevice(fbW, fbH);
            interpBus.registerDevice(interpFb);
            interpFb.attachNativeSession(interpSession);
            RiscVCpu interpCpu = new RiscVCpu(interpBus);
            vramProgram.setup(interpRam, interpCpu);
            interpSession.pushCpuStateToNative(interpCpu);

            NativeExecutionSession.SliceResult res = interpSession
                .runBatch(interpCpu, interpBus, null, null, totalSteps, 0L);
            assertEquals(NativeCpuBridge.EXIT_BUDGET, res.exitCode);
            assertCpuStateEquals("VRAM-Aperture [JNI-Interp]", javaCpu, interpCpu);
            assertTrue(interpFb.hasPixelWrites());
            assertEquals("VRAM-Aperture [JNI-Interp] dirty tile count", javaDirtyCount, interpFb.getDirtyTileCount());
            ScreenT4Buffer interpScreen = new ScreenT4Buffer(fbW, fbH);
            interpScreen.drainDirtyTileIndices(interpScreen.getTotalTiles());
            interpFb.syncDirtyTilesTo(interpScreen);
            assertScreensEqual("VRAM-Aperture [JNI-Interp] pixels", javaScreen, interpScreen);
            interpFb.detachNativeSession();
            interpRam.detachNativeHandle();
        } finally {
            interpSession.close();
        }

        // 3. JNI x86_64 TCG-JIT run with Native VRAM Aperture attached -> STRICT ZERO fallback & ZERO VM-exit!
        NativeExecutionSession jitSession = new NativeExecutionSession(BASE, ramSize);
        try {
            jitSession.setJitEnabled(true);
            assertTrue(jitSession.isJitActive());
            RamMemory jitRam = new RamMemory(BASE, ramSize);
            jitRam.attachNativeHandle(jitSession.getHandle());
            PhysicalBus jitBus = new PhysicalBus(jitRam);
            FramebufferDevice jitFb = new FramebufferDevice(fbW, fbH);
            jitBus.registerDevice(jitFb);
            jitFb.attachNativeSession(jitSession);
            RiscVCpu jitCpu = new RiscVCpu(jitBus);
            vramProgram.setup(jitRam, jitCpu);
            jitSession.pushCpuStateToNative(jitCpu);

            NativeExecutionSession.SliceResult res = jitSession.runBatch(jitCpu, jitBus, null, null, totalSteps, 0L);
            assertEquals(NativeCpuBridge.EXIT_BUDGET, res.exitCode);
            assertEquals("VRAM-Aperture [JNI-JIT] zero fallback steps", 0L, jitSession.getJitFallbackSteps());
            assertEquals("VRAM-Aperture [JNI-JIT] zero VM-exit steps", 0L, jitSession.getJitVmExitSteps());
            assertCpuStateEquals("VRAM-Aperture [JNI-JIT]", javaCpu, jitCpu);
            assertTrue(jitFb.hasPixelWrites());
            // Direct SoftMMU VRAM write tracking operates at 4 KiB page granularity, so dirty tile count
            // is a conservative superset of exact per-pixel tiles while producing bit-identical pixels.
            int jitDirtyCount = jitFb.getDirtyTileCount();
            assertTrue(
                "VRAM-Aperture [JNI-JIT] dirty tile count must cover all modified tiles (>= " + javaDirtyCount
                    + "), got: "
                    + jitDirtyCount,
                jitDirtyCount >= javaDirtyCount && jitDirtyCount <= (fbW / 32) * (fbH / 32));
            ScreenT4Buffer jitScreen = new ScreenT4Buffer(fbW, fbH);
            jitScreen.drainDirtyTileIndices(jitScreen.getTotalTiles());
            jitFb.syncDirtyTilesTo(jitScreen);
            assertScreensEqual("VRAM-Aperture [JNI-JIT] pixels", javaScreen, jitScreen);

            // Verify snapshotVramToJava(), writeSnapshotPixels/readSnapshotPixels, syncJavaToNativeVram(), and UEFI
            // GOP configure() resize!
            jitFb.snapshotVramToJava();
            java.io.ByteArrayOutputStream snapBaos = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream snapDos = new java.io.DataOutputStream(snapBaos);
            jitFb.writeSnapshotPixels(snapDos);
            snapDos.flush();
            byte[] snapBytes = snapBaos.toByteArray();
            assertEquals(9 + fbW * fbH * 3, snapBytes.length);

            jitFb.configure(256, 128);
            assertEquals(256, jitFb.getWidth());
            assertEquals(128, jitFb.getHeight());
            jitFb.fillRect(10, 10, 8, 8, 0x00F0E0D0);
            jitFb.syncJavaToNativeVram();
            assertEquals(0x00F0E0D0, jitFb.getPixelRgb24(12, 12));

            // Restore snapshot back into attached native VRAM -> dimensions & pixels synced cleanly!
            jitFb.readSnapshotPixels(new java.io.DataInputStream(new java.io.ByteArrayInputStream(snapBytes)));
            assertEquals(fbW, jitFb.getWidth());
            assertEquals(fbH, jitFb.getHeight());
            assertEquals(javaScreen.getPixel(4, 0), jitFb.getPixelRgb24(4, 0));

            jitFb.detachNativeSession();
            assertFalse(jitFb.isNativeVramAttached());
            jitRam.detachNativeHandle();
        } finally {
            jitSession.close();
        }
    }

    private static void assertScreensEqual(String label, ScreenT4Buffer expected, ScreenT4Buffer actual) {
        assertEquals(label + " width", expected.getWidth(), actual.getWidth());
        assertEquals(label + " height", expected.getHeight(), actual.getHeight());
        for (int y = 0; y < expected.getHeight(); y++) {
            for (int x = 0; x < expected.getWidth(); x++) {
                assertEquals(label + " px(" + x + "," + y + ")", expected.getPixel(x, y), actual.getPixel(x, y));
            }
        }
    }

    @Test
    public void testNativeVramApertureThroughputBenchmark() throws Exception {
        final int ramSize = 1024 * 1024;
        final int fbW = 1280;
        final int fbH = 960;
        // Native VRAM fill: FULL 1280x960 frame (614,400 64-bit sd stores = 1,228,800 pixels = 4.915 MB!)
        final int nativeStores = (fbW * fbH) / 2;
        // Legacy MMIO VM-exit fill: 16,384 64-bit sd stores (= 32,768 pixels) scaled to full-frame rate
        final int legacyStores = 16_384;

        final int[] fillLoop = new int[] { encS(0x23, 3, 5, 6, 0), // sd t1, 0(t0)
            encI(0x13, 5, 0, 5, 8), // addi t0, t0, 8
            encI(0x13, 7, 0, 7, -1), // addi t2, t2, -1
            encB(1, 7, 0, -12), // bne t2, x0, -12
            encJ(0, 0) // j .
        };

        // 1. WITH Native VRAM Aperture (zero VM-exits!)
        long nativeNs;
        NativeExecutionSession fastSess = new NativeExecutionSession(BASE, ramSize);
        try {
            fastSess.setJitEnabled(true);
            RamMemory ram = new RamMemory(BASE, ramSize);
            ram.attachNativeHandle(fastSess.getHandle());
            PhysicalBus bus = new PhysicalBus(ram);
            FramebufferDevice fb = new FramebufferDevice(fbW, fbH);
            bus.registerDevice(fb);
            fb.attachNativeSession(fastSess);
            RiscVCpu cpu = new RiscVCpu(bus);
            cpu.reset(BASE);
            cpu.getCsrs()
                .setMisa(CsrFile.MISA_RV64GC);
            cpu.setReg(5, FramebufferDevice.BASE_ADDR);
            cpu.setReg(6, 0x0011_2233_0044_5566L);
            cpu.setReg(7, nativeStores);
            writeWords(ram, BASE, fillLoop);
            fastSess.pushCpuStateToNative(cpu);

            long t0 = System.nanoTime();
            fastSess.runBatch(cpu, bus, null, null, nativeStores * 4 + 4, 0L);
            fb.snapshotVramToJava();
            nativeNs = System.nanoTime() - t0;

            assertEquals(0L, fastSess.getJitFallbackSteps());
            assertEquals(0L, fastSess.getJitVmExitSteps());
            assertEquals(0x0044_5566, fb.getPixelRgb24(0, 0));
            assertEquals(0x0011_2233, fb.getPixelRgb24(fbW - 1, fbH - 1));
            fb.detachNativeSession();
            ram.detachNativeHandle();
        } finally {
            fastSess.close();
        }

        // 2. WITHOUT Native VRAM Aperture (legacy MMIO VM-exit per sd store)
        long legacyNs;
        NativeExecutionSession slowSess = new NativeExecutionSession(BASE, ramSize);
        try {
            slowSess.setJitEnabled(true);
            RamMemory ram = new RamMemory(BASE, ramSize);
            ram.attachNativeHandle(slowSess.getHandle());
            PhysicalBus bus = new PhysicalBus(ram);
            FramebufferDevice fb = new FramebufferDevice(fbW, fbH);
            bus.registerDevice(fb);
            // Intentionally do NOT call fb.attachNativeSession(slowSess)
            RiscVCpu cpu = new RiscVCpu(bus);
            cpu.reset(BASE);
            cpu.getCsrs()
                .setMisa(CsrFile.MISA_RV64GC);
            cpu.setReg(5, FramebufferDevice.BASE_ADDR);
            cpu.setReg(6, 0x0011_2233_0044_5566L);
            cpu.setReg(7, legacyStores);
            writeWords(ram, BASE, fillLoop);
            slowSess.pushCpuStateToNative(cpu);

            long t0 = System.nanoTime();
            slowSess.runBatch(cpu, bus, null, null, legacyStores * 4 + 4, 0L);
            legacyNs = System.nanoTime() - t0;

            assertEquals(0L, slowSess.getJitFallbackSteps());
            assertTrue("Legacy MMIO path must incur VM-exits", slowSess.getJitVmExitSteps() >= legacyStores);
            assertEquals(0x0044_5566, fb.getPixelRgb24(0, 0));
            ram.detachNativeHandle();
        } finally {
            slowSess.close();
        }

        double nativeMsPerFrame = nativeNs / 1_000_000.0;
        double legacyMsPerFrame = (legacyNs / 1_000_000.0) * ((double) nativeStores / (double) legacyStores);
        double speedup = legacyMsPerFrame / Math.max(0.001, nativeMsPerFrame);
        System.out.printf(
            "[BENCHMARK][NativeVRAM] 1280x960 full-frame (1,228,800 px): native=%.2f ms/frame vs legacy-MMIO=%.2f ms/frame -> %.1fx speedup (0 VM-exits)%n",
            nativeMsPerFrame,
            legacyMsPerFrame,
            speedup);
        assertTrue("Native VRAM aperture must be dramatically faster than legacy MMIO VM-exit", speedup > 3.0);
    }

    // -------------------------------------------------------------------------
    // Stage 2 (v0.14.2) Regression & 3-Way Parity Tests (#2, #3, #5, #6, #7, #38, #43)
    // -------------------------------------------------------------------------

    /**
     * Regression for v0.14.2 #2: Sv39 TLB hit with stale {@code host_page == NULL} must re-resolve
     * the newly allocated 64 KiB backing page (e.g. after VirtIO DMA write or VA alias write)
     * instead of re-mapping {@code softmmu_r} to {@code k_zero_page_4k}.
     */
    @Test
    public void testSv39StaleNullHostPageAfterDmaAndAliasWrite() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final long rootPt = BASE + 0x0010_0000L;
        final long l1Pt = BASE + 0x0010_1000L;
        final long l0Pt = BASE + 0x0010_2000L;
        final long sCodePa = BASE + 0x0010_4000L;
        // Two completely untouched 64 KiB backing pages (ctx->pages[p] == NULL initially!)
        final long dmaTargetPa = BASE + 0x0020_0000L;
        final long aliasTargetPa = BASE + 0x0021_0000L;
        final long vaDma = 0x0000_0000_4000_0000L; // 4 KiB page -> dmaTargetPa
        final long vaAlias1 = 0x0000_0000_4000_1000L; // 4 KiB page -> aliasTargetPa
        final long vaAlias2 = 0x0000_0000_4000_2000L; // 4 KiB alias -> aliasTargetPa
        final long dmaMagic = 0xCAFE_BABE_1234_5678L;
        final long aliasMagic = 0xDEAD_BEEF_9988_7766L;

        final long pteFlagsS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
        final long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);

        RiscVCpu[] cpus = new RiscVCpu[3];
        RamMemory[] rams = new RamMemory[3];
        PhysicalBus[] buses = new PhysicalBus[3];
        NativeExecutionSession[] sessions = new NativeExecutionSession[3];
        try {
            for (int mode = 0; mode < 3; mode++) {
                RamMemory ram = new RamMemory(BASE, ramSize);
                if (mode > 0) {
                    NativeExecutionSession sess = new NativeExecutionSession(BASE, ramSize);
                    sess.setJitEnabled(mode == 2);
                    ram.attachNativeSession(sess);
                    sessions[mode] = sess;
                }
                PhysicalBus bus = new PhysicalBus(ram);
                RiscVCpu cpu = new RiscVCpu(bus);
                cpu.reset(BASE);
                cpu.setHostSbiEnabled(true);
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);

                // Identity map 0x8000_0000 (1 GiB gigapage, vpn2=2)
                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteFlagsS);
                // Map 0x4000_0000..0x4000_2FFF via 4 KiB leaf PTEs
                ram.write64(rootPt + 1L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l0Pt + 0L * 8L, ((dmaTargetPa >>> 12) << 10) | pteFlagsS);
                ram.write64(l0Pt + 1L * 8L, ((aliasTargetPa >>> 12) << 10) | pteFlagsS);
                ram.write64(l0Pt + 2L * 8L, ((aliasTargetPa >>> 12) << 10) | pteFlagsS);

                cpu.setReg(1, sCodePa);
                cpu.setReg(2, satpVal);
                cpu.setReg(3, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);
                cpu.setReg(5, vaDma);
                cpu.setReg(6, vaAlias1);
                cpu.setReg(7, vaAlias2);
                cpu.setReg(8, aliasMagic);

                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 2, CsrFile.CSR_SATP), // csrw satp, x2
                    0x1200_0073, // sfence.vma
                    encCsr(1, 0, 1, CsrFile.CSR_MEPC), // csrw mepc, x1
                    encCsr(1, 0, 3, CsrFile.CSR_MSTATUS), // csrw mstatus, x3 (MPP=S)
                    0x3020_0073 // mret
                );

                // S-mode:
                // 1) Load unallocated vaDma -> x10 (must be 0; caches TLB entry with host_page == NULL)
                // 2) Load unallocated vaAlias1 -> x12 (must be 0; caches TLB entry with host_page == NULL)
                // 3) SBI ECALL -> host performs VirtIO-style DMA write to dmaTargetPa!
                // 4) Load vaDma again (NO sfence.vma!) -> x11 (MUST be dmaMagic!)
                // 5) Store aliasMagic via alias vaAlias2, then load vaAlias1 (NO sfence.vma!) -> x13 (MUST be
                // aliasMagic!)
                // 6) Second SBI ECALL -> done!
                writeWords(
                    ram,
                    sCodePa,
                    encI(0x03, 10, 3, 5, 0), // ld x10, 0(x5) [vaDma -> 0]
                    encI(0x03, 12, 3, 6, 0), // ld x12, 0(x6) [vaAlias1 -> 0]
                    0x0000_0073, // ecall (yield for host DMA write!)
                    encI(0x03, 11, 3, 5, 0), // ld x11, 0(x5) [vaDma -> dmaMagic!]
                    encS(0x23, 3, 7, 8, 0), // sd x8, 0(x7) [store aliasMagic via vaAlias2]
                    encI(0x03, 13, 3, 6, 0), // ld x13, 0(x6) [vaAlias1 -> aliasMagic!]
                    0x0000_0073 // ecall (done)
                );

                if (mode > 0) {
                    sessions[mode].pushCpuStateToNative(cpu);
                }
                cpus[mode] = cpu;
                rams[mode] = ram;
                buses[mode] = bus;
            }

            // Slice 1: execute until first SBI ECALL
            for (int mode = 0; mode < 3; mode++) {
                if (mode == 0) {
                    RiscVCpu.StepOutcome out = RiscVCpu.StepOutcome.CONTINUE;
                    for (int s = 0; s < 50 && out == RiscVCpu.StepOutcome.CONTINUE; s++) {
                        out = cpus[0].step();
                    }
                    assertEquals(RiscVCpu.StepOutcome.SBI_ECALL, out);
                } else {
                    NativeExecutionSession.SliceResult res = sessions[mode]
                        .runBatch(cpus[mode], buses[mode], null, null, 50, 0L);
                    assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, res.exitCode);
                }
                assertEquals("Initial sparse load x10 must be 0", 0L, cpus[mode].getReg(10));
                assertEquals("Initial sparse load x12 must be 0", 0L, cpus[mode].getReg(12));

                // Host DMA populates dmaTargetPa without flushing Sv39 TLB!
                rams[mode].write64(dmaTargetPa, dmaMagic);
                cpus[mode].advancePcAfterEcall();
                if (mode > 0) {
                    // Lightweight reg sync ONLY (does NOT flush native TLB!)
                    sessions[mode].pushCpuRegsToNative(cpus[mode]);
                }
            }

            // Slice 2: reload vaDma + alias write/load
            for (int mode = 0; mode < 3; mode++) {
                if (mode == 0) {
                    RiscVCpu.StepOutcome out = RiscVCpu.StepOutcome.CONTINUE;
                    for (int s = 0; s < 50 && out == RiscVCpu.StepOutcome.CONTINUE; s++) {
                        out = cpus[0].step();
                    }
                    assertEquals(RiscVCpu.StepOutcome.SBI_ECALL, out);
                } else {
                    NativeExecutionSession.SliceResult res = sessions[mode]
                        .runBatch(cpus[mode], buses[mode], null, null, 50, 0L);
                    assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, res.exitCode);
                }
                assertEquals(
                    "Post-DMA Sv39 load x11 must observe real DMA bytes (mode=" + mode + ")",
                    dmaMagic,
                    cpus[mode].getReg(11));
                assertEquals(
                    "Post-alias-store Sv39 load x13 must observe real bytes (mode=" + mode + ")",
                    aliasMagic,
                    cpus[mode].getReg(13));
            }

            assertCpuStateEquals("Sv39-StaleNullHP Interp", cpus[0], cpus[1]);
            assertCpuStateEquals("Sv39-StaleNullHP JIT", cpus[0], cpus[2]);
            assertEquals("JIT fallback steps must be strictly 0", 0L, sessions[2].getJitFallbackSteps());
        } finally {
            for (int mode = 1; mode < 3; mode++) {
                if (rams[mode] != null) {
                    rams[mode].detachNativeHandle();
                }
                if (sessions[mode] != null) {
                    sessions[mode].close();
                }
            }
        }
    }

    /**
     * Regression for v0.14.2 #6: {@code SFENCE.VMA base, x0} after a {@code CSRW satp} context
     * switch MUST invalidate SATP-tagged JIT L1 VA entries inside a 2 MiB superpage even when the
     * compiled TB lies at a non-zero 4 KiB offset ({@code base + 0x2000}) inside that superpage.
     */
    @Test
    public void testSv39SfenceVmaSuperpageInvalidatesL1AfterSatpSwitch() throws Exception {
        final int ramSize = 8 * 1024 * 1024;
        final long rootPt1 = BASE + 0x0010_0000L;
        final long l1Pt1 = BASE + 0x0010_1000L;
        final long rootPt2 = BASE + 0x0010_2000L;
        final long sCodePa = BASE + 0x0010_4000L;
        final long stvecPa = BASE + 0x0010_5000L;
        final long superPaA = BASE + 0x0020_0000L; // 2 MiB aligned
        final long superPaB = BASE + 0x0040_0000L; // 2 MiB aligned
        final long superVaBase = 0x0000_0000_4000_0000L; // 2 MiB aligned
        final long fnOffset = 0x2000L; // Non-zero offset so l1_va_page_filter[superVaBase >> 12] == 0!

        runDifferentialTest("Sv39-Superpage-SFENCE-L1", ramSize, 2000, BASE, 16, new ProgramSetup() {

            @Override
            public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);
                long pteFlagsS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;

                // SATP1: identity map 0x8000_0000 (1 GiB) + 2 MiB superpage at superVaBase -> superPaA
                ram.write64(rootPt1 + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteFlagsS);
                ram.write64(rootPt1 + 1L * 8L, ((l1Pt1 >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt1 + 0L * 8L, ((superPaA >>> 12) << 10) | pteFlagsS);

                // SATP2: identity map 0x8000_0000 (1 GiB) only
                ram.write64(rootPt2 + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteFlagsS);

                // Function A at superPaA + 0x2000: addi a0, x0, 0x111; ret
                writeWords(ram, superPaA + fnOffset, encI(0x13, 10, 0, 0, 0x111), encI(0x67, 0, 0, 1, 0));

                // Function B at superPaB + 0x2000: addi a0, x0, 0x222; ret
                writeWords(ram, superPaB + fnOffset, encI(0x13, 10, 0, 0, 0x222), encI(0x67, 0, 0, 1, 0));

                // S-mode trap handler at stvecPa: record scause in x28, stval in x29, return to x1 (ra) via sret!
                writeWords(
                    ram,
                    stvecPa,
                    encCsr(2, 28, 0, CsrFile.CSR_SCAUSE), // csrr x28, scause
                    encCsr(2, 29, 0, CsrFile.CSR_STVAL), // csrr x29, stval
                    encCsr(1, 0, 1, CsrFile.CSR_SEPC), // csrw sepc, ra
                    0x1020_0073 // sret
                );

                long satp1 = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt1 >>> 12);
                long satp2 = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt2 >>> 12);
                long pteB = ((superPaB >>> 12) << 10) | pteFlagsS;

                cpu.setReg(2, satp1);
                cpu.setReg(3, satp2);
                cpu.setReg(4, sCodePa);
                cpu.setReg(5, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);
                cpu.setReg(6, superVaBase);
                cpu.setReg(7, superVaBase + fnOffset);
                cpu.setReg(8, l1Pt1);
                cpu.setReg(9, pteB);
                cpu.setReg(14, stvecPa);
                cpu.setReg(15, 1L << TrapException.CAUSE_INSN_PAGE_FAULT);

                // M-mode bootstrap: delegate INSN_PAGE_FAULT to S-mode, set stvec, enter S-mode under SATP1
                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 15, CsrFile.CSR_MEDELEG), // csrw medeleg, x15
                    encCsr(1, 0, 14, CsrFile.CSR_STVEC), // csrw stvec, x14
                    encCsr(1, 0, 2, CsrFile.CSR_SATP), // csrw satp, satp1
                    0x1200_0073, // sfence.vma
                    encCsr(1, 0, 4, CsrFile.CSR_MEPC), // csrw mepc, sCodePa
                    encCsr(1, 0, 5, CsrFile.CSR_MSTATUS), // csrw mstatus, MPP=S
                    0x3020_0073 // mret
                );

                // S-mode sequence:
                // 1) Call fn at superVaBase+0x2000 under SATP1 -> x20 = 0x111 (populates JIT L1!)
                // 2) Switch SATP1 -> SATP2 -> SATP1 (resets ctx->tlb_super_cnt = 0!)
                // 3) Remap l1Pt1[0] to superPaB and execute SFENCE.VMA superVaBase, x0!
                // 4) Call fn at superVaBase+0x2000 -> x21 MUST be 0x222 (NOT stale 0x111!)
                // 5) Switch SATP1 -> SATP2 -> SATP1 again, UNMAP l1Pt1[0] = 0, SFENCE.VMA superVaBase, x0!
                // 6) Call fn at superVaBase+0x2000 -> MUST trap INSN_PAGE_FAULT (12) into stvecPa (x28=12,
                // x29=superVaBase+0x2000)!
                int sfenceVaX6 = (0x09 << 25) | (0 << 20) | (6 << 15) | (0 << 12) | (0 << 7) | 0x73;
                writeWords(
                    ram,
                    sCodePa,
                    encI(0x67, 1, 0, 7, 0), // jalr ra, x7, 0 (call fn A)
                    encI(0x13, 20, 0, 10, 0), // mv x20, a0 (expect 0x111)
                    encCsr(1, 0, 3, CsrFile.CSR_SATP), // csrw satp, satp2
                    encCsr(1, 0, 2, CsrFile.CSR_SATP), // csrw satp, satp1
                    encS(0x23, 3, 8, 9, 0), // sd x9(pteB), 0(l1Pt1)
                    sfenceVaX6, // sfence.vma x6(superVaBase), x0
                    encI(0x67, 1, 0, 7, 0), // jalr ra, x7, 0 (call fn B!)
                    encI(0x13, 21, 0, 10, 0), // mv x21, a0 (expect 0x222!)
                    encCsr(1, 0, 3, CsrFile.CSR_SATP), // csrw satp, satp2
                    encCsr(1, 0, 2, CsrFile.CSR_SATP), // csrw satp, satp1
                    encS(0x23, 3, 8, 0, 0), // sd x0, 0(l1Pt1) [unmap superpage!]
                    sfenceVaX6, // sfence.vma x6(superVaBase), x0
                    encI(0x67, 1, 0, 7, 0), // jalr ra, x7, 0 -> MUST INSN_PAGE_FAULT!
                    0x0000_0073 // ecall (S-mode trap -> unhandled exit)
                );
            }
        });
    }

    /**
     * Regression for v0.14.2 #5: SBI {@code REMOTE_FENCE_I} and {@code REMOTE_SFENCE_VMA*} must
     * flush the native JIT code cache and native Sv39 TLB/SoftMMU/JIT L1 VA cache cleanly.
     */
    @Test
    public void testSbiRemoteFenceIAndSfenceVmaFlushNativeJitAndTlb() throws Exception {
        final int ramSize = 4 * 1024 * 1024;
        final long rootPt = BASE + 0x0010_0000L;
        final long l1Pt = BASE + 0x0010_1000L;
        final long l0Pt = BASE + 0x0010_2000L;
        final long sCodePa = BASE + 0x0010_4000L;
        final long pageAPa = BASE + 0x0011_0000L;
        final long pageBPa = BASE + 0x0012_0000L;
        final long mapVa = 0x0000_0000_4000_0000L;
        final long pteFlagsS = Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D;
        final long satpVal = (((long) Mmu.SATP_MODE_SV39) << 60) | (rootPt >>> 12);

        RiscVCpu[] cpus = new RiscVCpu[3];
        RamMemory[] rams = new RamMemory[3];
        PhysicalBus[] buses = new PhysicalBus[3];
        NativeExecutionSession[] sessions = new NativeExecutionSession[3];
        SbiHandler[] sbis = new SbiHandler[3];
        try {
            for (int mode = 0; mode < 3; mode++) {
                RamMemory ram = new RamMemory(BASE, ramSize);
                if (mode > 0) {
                    NativeExecutionSession sess = new NativeExecutionSession(BASE, ramSize);
                    sess.setJitEnabled(mode == 2);
                    ram.attachNativeSession(sess);
                    sessions[mode] = sess;
                }
                PhysicalBus bus = new PhysicalBus(ram);
                ClintDevice clint = new ClintDevice();
                PlicDevice plic = new PlicDevice();
                Uart16550Device uart = new Uart16550Device(plic);
                SbiHandler sbi = new SbiHandler(clint, uart);
                RiscVCpu cpu = new RiscVCpu(bus);
                cpu.reset(BASE);
                cpu.setHostSbiEnabled(true);
                cpu.getCsrs()
                    .setMisa(CsrFile.MISA_RV64GC);

                ram.write64(rootPt + 2L * 8L, ((0x8000_0000L >>> 12) << 10) | pteFlagsS);
                ram.write64(rootPt + 1L * 8L, ((l1Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l1Pt + 0L * 8L, ((l0Pt >>> 12) << 10) | Mmu.PTE_V);
                ram.write64(l0Pt + 0L * 8L, ((pageAPa >>> 12) << 10) | pteFlagsS);

                // Page A: code at +0 returns 0x101, data at +0x100 = 0xAAAA_1111L
                writeWords(ram, pageAPa, encI(0x13, 10, 0, 0, 0x101), encI(0x67, 0, 0, 1, 0));
                ram.write64(pageAPa + 0x100L, 0xAAAA_1111L);

                // Page B: code at +0 returns 0x202, data at +0x100 = 0xBBBB_2222L
                writeWords(ram, pageBPa, encI(0x13, 10, 0, 0, 0x202), encI(0x67, 0, 0, 1, 0));
                ram.write64(pageBPa + 0x100L, 0xBBBB_2222L);

                cpu.setReg(2, satpVal);
                cpu.setReg(3, sCodePa);
                cpu.setReg(4, (1L << CsrFile.MSTATUS_MPP_SHIFT) | CsrFile.MSTATUS_FS_INITIAL);
                cpu.setReg(5, mapVa);
                cpu.setReg(6, l0Pt);
                cpu.setReg(7, ((pageBPa >>> 12) << 10) | pteFlagsS);

                writeWords(
                    ram,
                    BASE,
                    encCsr(1, 0, 2, CsrFile.CSR_SATP),
                    0x1200_0073,
                    encCsr(1, 0, 3, CsrFile.CSR_MEPC),
                    encCsr(1, 0, 4, CsrFile.CSR_MSTATUS),
                    0x3020_0073);

                // S-mode:
                // 1) Call mapVa (Page A -> 0x101 -> x20) & load mapVa+0x100 (0xAAAA_1111 -> x21)
                // 2) Remap l0Pt[0] to Page B WITHOUT local SFENCE.VMA
                // 3) Invoke SBI EID_RFNC fid=1 (REMOTE_SFENCE_VMA)
                // 4) Call mapVa (MUST be Page B -> 0x202 -> x22) & load mapVa+0x100 (MUST be 0xBBBB_2222 -> x23)
                // 5) Invoke SBI EID_RFNC fid=0 (REMOTE_FENCE_I) -> MUST flush native JIT code cache!
                // 6) Invoke SBI EID_LEGACY_REMOTE_FENCE_I (0x05) -> MUST flush native JIT code cache!
                // 7) Invoke SBI EID_SRST shutdown
                cpu.setReg(18, SbiHandler.EID_RFNC);
                cpu.setReg(19, SbiHandler.EID_SRST);
                writeWords(
                    ram,
                    sCodePa,
                    encI(0x67, 1, 0, 5, 0), // jalr ra, mapVa -> 0x101
                    encI(0x13, 20, 0, 10, 0), // mv x20, a0
                    encI(0x03, 21, 3, 5, 0x100), // ld x21, 0x100(mapVa)
                    encS(0x23, 3, 6, 7, 0), // sd pteB, 0(l0Pt) [remap to Page B]
                    encI(0x13, 17, 0, 18, 0), // mv a7, EID_RFNC
                    encI(0x13, 16, 0, 0, 1), // li a6, 1 (REMOTE_SFENCE_VMA)
                    0x0000_0073, // ecall
                    encI(0x67, 1, 0, 5, 0), // jalr ra, mapVa -> MUST be 0x202!
                    encI(0x13, 22, 0, 10, 0), // mv x22, a0
                    encI(0x03, 23, 3, 5, 0x100), // ld x23, 0x100(mapVa) -> MUST be 0xBBBB_2222!
                    encI(0x13, 17, 0, 18, 0), // mv a7, EID_RFNC
                    encI(0x13, 16, 0, 0, 0), // li a6, 0 (REMOTE_FENCE_I)
                    0x0000_0073, // ecall
                    encI(0x13, 17, 0, 0, (int) SbiHandler.EID_LEGACY_REMOTE_FENCE_I), // li a7, 0x05
                    0x0000_0073, // ecall
                    encI(0x13, 17, 0, 19, 0), // mv a7, EID_SRST
                    encI(0x13, 16, 0, 0, 0), // li a6, 0
                    encI(0x13, 10, 0, 0, 0), // li a0, SHUTDOWN
                    0x0000_0073 // ecall
                );

                if (mode > 0) {
                    sessions[mode].pushCpuStateToNative(cpu);
                }
                cpus[mode] = cpu;
                rams[mode] = ram;
                buses[mode] = bus;
                sbis[mode] = sbi;
            }

            long jitFlushesBeforeFenceI = -1L;
            long jitFlushesAfterRfncFenceI = -1L;
            long jitFlushesAfterLegacyFenceI = -1L;

            for (int mode = 0; mode < 3; mode++) {
                int ecallNum = 0;
                boolean shutdown = false;
                for (int round = 0; round < 10 && !shutdown; round++) {
                    if (mode == 0) {
                        RiscVCpu.StepOutcome out = RiscVCpu.StepOutcome.CONTINUE;
                        for (int s = 0; s < 100 && out == RiscVCpu.StepOutcome.CONTINUE; s++) {
                            out = cpus[0].step();
                        }
                        assertEquals(RiscVCpu.StepOutcome.SBI_ECALL, out);
                    } else {
                        NativeExecutionSession.SliceResult res = sessions[mode]
                            .runBatch(cpus[mode], buses[mode], null, null, 100, 0L);
                        assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, res.exitCode);
                    }
                    ecallNum++;
                    if (mode == 2 && ecallNum == 2) {
                        jitFlushesBeforeFenceI = sessions[2].getJitFlushCount();
                        assertTrue(
                            "Expected compiled JIT blocks before REMOTE_FENCE_I",
                            sessions[2].getJitCompiledBlocks() > 0);
                    }
                    SbiHandler.Action act = sbis[mode].handle(cpus[mode], sessions[mode]);
                    if (mode == 2 && ecallNum == 2) {
                        jitFlushesAfterRfncFenceI = sessions[2].getJitFlushCount();
                        assertEquals(
                            "REMOTE_FENCE_I must flush compiled JIT blocks",
                            0,
                            sessions[2].getJitCompiledBlocks());
                    } else if (mode == 2 && ecallNum == 3) {
                        jitFlushesAfterLegacyFenceI = sessions[2].getJitFlushCount();
                        assertEquals(
                            "Legacy REMOTE_FENCE_I must flush compiled JIT blocks",
                            0,
                            sessions[2].getJitCompiledBlocks());
                    }
                    if (act == SbiHandler.Action.SHUTDOWN) {
                        shutdown = true;
                    } else if (mode > 0) {
                        sessions[mode].pushCpuRegsToNative(cpus[mode]);
                    }
                }
                assertTrue("Expected clean SBI shutdown (mode=" + mode + ")", shutdown);
                assertEquals(0x101L, cpus[mode].getReg(20));
                assertEquals(0xAAAA_1111L, cpus[mode].getReg(21));
                assertEquals(0x202L, cpus[mode].getReg(22));
                assertEquals(0xBBBB_2222L, cpus[mode].getReg(23));
            }

            assertTrue(
                "SBI RFNC REMOTE_FENCE_I must increment JIT flush count",
                jitFlushesAfterRfncFenceI > jitFlushesBeforeFenceI);
            assertTrue(
                "SBI Legacy REMOTE_FENCE_I must increment JIT flush count",
                jitFlushesAfterLegacyFenceI > jitFlushesAfterRfncFenceI);
            assertCpuStateEquals("SBI-RemoteFence Interp", cpus[0], cpus[1]);
            assertCpuStateEquals("SBI-RemoteFence JIT", cpus[0], cpus[2]);
            assertEquals("JIT fallback steps must be strictly 0", 0L, sessions[2].getJitFallbackSteps());
        } finally {
            for (int mode = 1; mode < 3; mode++) {
                if (rams[mode] != null) {
                    rams[mode].detachNativeHandle();
                }
                if (sessions[mode] != null) {
                    sessions[mode].close();
                }
            }
        }
    }

    /**
     * Regression for v0.14.2 #43: 3-way parity for RV64A trap priority (illegal encoding before
     * alignment), spec trap causes ({@code LOAD_MISALIGNED} for {@code LR},
     * {@code STORE_ACCESS_FAULT} for out-of-RAM {@code AMO*}), and unaligned stores spanning into
     * a reserved 8-byte granule clearing the active LR/SC reservation.
     */
    @Test
    public void testDifferentialParityRv64aTrapPriorityCausesAndUnalignedReservation() throws Exception {
        final int ramSize = 256 * 1024;
        final long trapHandlerPa = BASE + 0x1000L;
        final long logPa = BASE + 0x2000L;
        final long dataPa = BASE + 0x3000L;
        final long unmappedPa = 0x0000_0000_4000_0000L;

        final int illegalF5Amo = encAmo(0x1F, 2, 10, 5, 6); // illegal f5=0x1F on unaligned x5
        final int illegalLrRs2 = encAmo(0x02, 2, 10, 5, 6); // LR.W with rs2=6!=0 on unaligned x5
        final int illegalF3Amo = encAmo(0x00, 4, 10, 5, 6); // illegal f3=4 on unaligned x5
        final int lrWMisaligned = encAmo(0x02, 2, 10, 6, 0); // LR.W on dataPa+2 -> LOAD_MISALIGNED(4)
        final int lrDMisaligned = encAmo(0x02, 3, 10, 7, 0); // LR.D on dataPa+4 -> LOAD_MISALIGNED(4)
        final int scWMisaligned = encAmo(0x03, 2, 10, 6, 11); // SC.W on dataPa+2 -> STORE_MISALIGNED(6)
        final int amoDMisaligned = encAmo(0x00, 3, 10, 7, 11); // AMOADD.D on dataPa+4 -> STORE_MISALIGNED(6)
        final int amoWUnmapped = encAmo(0x00, 2, 10, 8, 11); // AMOADD.W on unmapped -> STORE_ACCESS_FAULT(7)
        final int amoDUnmapped = encAmo(0x00, 3, 10, 8, 11); // AMOADD.D on unmapped -> STORE_ACCESS_FAULT(7)
        final int lrWUnmapped = encAmo(0x02, 2, 10, 8, 0); // LR.W on unmapped -> LOAD_ACCESS_FAULT(5)

        RiscVCpu ref = runDifferentialTest(
            "RV64A-Traps-UnalignedRes",
            ramSize,
            2000,
            logPa,
            16 * 16,
            new ProgramSetup() {

                @Override
                public void setup(RamMemory ram, RiscVCpu cpu) throws Exception {
                    cpu.getCsrs()
                        .setMisa(CsrFile.MISA_RV64GC);
                    cpu.setReg(5, dataPa + 1L); // unaligned (+1)
                    cpu.setReg(6, dataPa + 2L); // unaligned for .W (+2)
                    cpu.setReg(7, dataPa + 4L); // unaligned for .D (+4)
                    cpu.setReg(8, unmappedPa); // aligned unmapped address
                    cpu.setReg(9, dataPa); // aligned base
                    cpu.setReg(11, 0x1234_5678L);
                    cpu.setReg(12, trapHandlerPa);
                    cpu.setReg(13, logPa); // trap log write pointer
                    cpu.setReg(14, 0L); // trap counter

                    // M-mode trap handler at trapHandlerPa:
                    // stores mcause at 0(x13), mtval at 8(x13), advances x13 += 16, x14 += 1, mepc += 4, mret
                    writeWords(
                        ram,
                        trapHandlerPa,
                        encCsr(2, 28, 0, CsrFile.CSR_MCAUSE),
                        encCsr(2, 29, 0, CsrFile.CSR_MTVAL),
                        encS(0x23, 3, 13, 28, 0),
                        encS(0x23, 3, 13, 29, 8),
                        encI(0x13, 13, 0, 13, 16),
                        encI(0x13, 14, 0, 14, 1),
                        encCsr(2, 30, 0, CsrFile.CSR_MEPC),
                        encI(0x13, 30, 0, 30, 4),
                        encCsr(1, 0, 30, CsrFile.CSR_MEPC),
                        0x3020_0073 // mret
                    );

                    // Main test sequence at BASE:
                    writeWords(
                        ram,
                        BASE,
                        encCsr(1, 0, 12, CsrFile.CSR_MTVEC), // csrw mtvec, trapHandlerPa
                        // 1..10: trap priority & spec causes
                        illegalF5Amo,
                        illegalLrRs2,
                        illegalF3Amo,
                        lrWMisaligned,
                        lrDMisaligned,
                        scWMisaligned,
                        amoDMisaligned,
                        amoWUnmapped,
                        amoDUnmapped,
                        lrWUnmapped,
                        // 11: Unaligned SW at dataPa+6 overlapping LR.D at dataPa+8 -> SC.D MUST fail (x20 = 1)
                        encI(0x13, 15, 0, 9, 8), // x15 = dataPa + 8
                        encAmo(0x02, 3, 16, 15, 0), // lr.d x16, (x15)
                        encS(0x23, 2, 9, 11, 6), // sw x11, 6(dataPa) [spans bytes 6..9 -> overlaps granule 8..15!]
                        encAmo(0x03, 3, 20, 15, 11), // sc.d x20, x11, (x15) -> MUST fail (1)!
                        // 12: Unaligned SH at dataPa+7 overlapping LR.W at dataPa+8 -> SC.W MUST fail (x21 = 1)
                        encAmo(0x02, 2, 16, 15, 0), // lr.w x16, (x15)
                        encS(0x23, 1, 9, 11, 7), // sh x11, 7(dataPa) [spans bytes 7..8 -> overlaps granule 8..15!]
                        encAmo(0x03, 2, 21, 15, 11), // sc.w x21, x11, (x15) -> MUST fail (1)!
                        // 13: Unaligned SW at dataPa+10 NOT overlapping LR.D at dataPa+16 -> SC.D MUST succeed (x22 =
                        // 0)
                        encI(0x13, 17, 0, 9, 16), // x17 = dataPa + 16
                        encAmo(0x02, 3, 16, 17, 0), // lr.d x16, (x17)
                        encS(0x23, 2, 9, 11, 10), // sw x11, 10(dataPa) [spans bytes 10..13 -> stays in granule 8..15]
                        encAmo(0x03, 3, 22, 17, 11), // sc.d x22, x11, (x17) -> MUST succeed (0)!
                        0x0000_0073 // ecall
                    );
                }
            });

        assertEquals("Expected exactly 10 RV64A traps", 10L, ref.getReg(14));
        RamMemory ram = ref.getRam();
        long[] expectedCauses = new long[] { TrapException.CAUSE_ILLEGAL_INSN, TrapException.CAUSE_ILLEGAL_INSN,
            TrapException.CAUSE_ILLEGAL_INSN, TrapException.CAUSE_LOAD_MISALIGNED, TrapException.CAUSE_LOAD_MISALIGNED,
            TrapException.CAUSE_STORE_MISALIGNED, TrapException.CAUSE_STORE_MISALIGNED,
            TrapException.CAUSE_STORE_ACCESS_FAULT, TrapException.CAUSE_STORE_ACCESS_FAULT,
            TrapException.CAUSE_LOAD_ACCESS_FAULT };
        long[] expectedTvals = new long[] { illegalF5Amo & 0xFFFF_FFFFL, illegalLrRs2 & 0xFFFF_FFFFL,
            illegalF3Amo & 0xFFFF_FFFFL, dataPa + 2L, dataPa + 4L, dataPa + 2L, dataPa + 4L, unmappedPa, unmappedPa,
            unmappedPa };
        for (int i = 0; i < expectedCauses.length; i++) {
            assertEquals("Trap #" + i + " mcause", expectedCauses[i], ram.read64(logPa + i * 16L));
            assertEquals("Trap #" + i + " mtval", expectedTvals[i], ram.read64(logPa + i * 16L + 8L));
        }
        assertEquals("Unaligned SW crossing into reserved granule must invalidate LR.D (SC.D=1)", 1L, ref.getReg(20));
        assertEquals("Unaligned SH crossing into reserved granule must invalidate LR.W (SC.W=1)", 1L, ref.getReg(21));
        assertEquals("Unaligned SW outside reserved granule must preserve LR.D (SC.D=0)", 0L, ref.getReg(22));
    }

    /**
     * Regression for v0.14.2 #7: concurrent {@link NativeLoader#isAvailable()} callers racing an
     * in-flight {@link NativeLoader#tryLoad()} must wait and never observe a premature {@code false}.
     */
    @Test
    public void testNativeLoaderConcurrentIsAvailableNeverReturnsFalseWhileLoading() throws Exception {
        final NativeLoader.LoaderState state = new NativeLoader.LoaderState();
        final CountDownLatch loadEntered = new CountDownLatch(1);
        final CountDownLatch releaseLoad = new CountDownLatch(1);
        final AtomicInteger loadInvocations = new AtomicInteger(0);
        final NativeLoader.LoaderState.LoadAction slowSuccess = new NativeLoader.LoaderState.LoadAction() {

            @Override
            public String load() throws Throwable {
                loadInvocations.incrementAndGet();
                loadEntered.countDown();
                if (!releaseLoad.await(5L, TimeUnit.SECONDS)) {
                    throw new AssertionError("Timed out waiting to release simulated native load");
                }
                return "test-x86_64 (JNI)";
            }
        };

        final int racers = 8;
        final CountDownLatch allDone = new CountDownLatch(racers + 1);
        final AtomicInteger successCount = new AtomicInteger(0);
        final AtomicReference<Throwable> firstErr = new AtomicReference<Throwable>();

        Thread t0 = new Thread(new Runnable() {

            @Override
            public void run() {
                try {
                    if (state.isAvailable(slowSuccess)) {
                        successCount.incrementAndGet();
                    }
                } catch (Throwable t) {
                    firstErr.compareAndSet(null, t);
                } finally {
                    allDone.countDown();
                }
            }
        }, "native-loader-primary");
        t0.start();

        assertTrue("Primary loader thread must enter load()", loadEntered.await(5L, TimeUnit.SECONDS));

        // Spawn 8 concurrent callers while Thread 0 is mid-load; NONE may prematurely return false!
        Thread[] workers = new Thread[racers];
        for (int i = 0; i < racers; i++) {
            workers[i] = new Thread(new Runnable() {

                @Override
                public void run() {
                    try {
                        if (state.isAvailable(slowSuccess)) {
                            if ("test-x86_64 (JNI)".equals(state.getLoadedLibraryInfo())
                                && state.getLastError() == null) {
                                successCount.incrementAndGet();
                            }
                        }
                    } catch (Throwable t) {
                        firstErr.compareAndSet(null, t);
                    } finally {
                        allDone.countDown();
                    }
                }
            }, "native-loader-racer-" + i);
            workers[i].start();
        }

        // Wait briefly so all 8 racers contend on isAvailable() while load() is still in flight.
        Thread.sleep(40L);
        assertEquals("No racer may return before primary load publishes final state", racers + 1L, allDone.getCount());

        releaseLoad.countDown();
        assertTrue("All loader callers must finish cleanly", allDone.await(5L, TimeUnit.SECONDS));
        assertNull("Unexpected loader exception: " + firstErr.get(), firstErr.get());
        assertEquals("LoadAction must run strictly once", 1, loadInvocations.get());
        assertEquals("ALL concurrent callers must observe available=true", racers + 1, successCount.get());
        assertTrue("Real NativeLoader.isAvailable() must report true", NativeLoader.isAvailable());
    }

    /**
     * Regression for v0.14.2 #38: {@link FramebufferDevice#configure(int, int)} with identical
     * {@code (width, height)} must zero native VRAM pixels, dirty tiles, and {@code vram_has_writes}.
     */
    @Test
    public void testFramebufferSameSizeConfigureClearsNativeVramAndWriteFlag() throws Exception {
        final int ramSize = 256 * 1024;
        final int w = 64;
        final int h = 64;

        NativeExecutionSession session = new NativeExecutionSession(BASE, ramSize);
        RamMemory ram = new RamMemory(BASE, ramSize);
        try {
            session.setJitEnabled(true);
            ram.attachNativeSession(session);
            PhysicalBus bus = new PhysicalBus(ram);
            FramebufferDevice fb = new FramebufferDevice(w, h);
            bus.registerDevice(fb);
            fb.attachNativeSession(session);

            RiscVCpu cpu = new RiscVCpu(bus);
            cpu.reset(BASE);
            cpu.getCsrs()
                .setMisa(CsrFile.MISA_RV64GC);
            cpu.setReg(5, FramebufferDevice.BASE_ADDR);
            cpu.setReg(6, 0x00AA_BBCC_0011_2233L);
            // Write two pixels into native VRAM, then ECALL; on resume, read back pixel 0 into x10 and ECALL.
            writeWords(
                ram,
                BASE,
                encS(0x23, 3, 5, 6, 0), // sd x6, 0(vram)
                0x0000_0073, // ecall
                encI(0x03, 10, 3, 5, 0), // ld x10, 0(vram)
                0x0000_0073 // ecall
            );
            session.pushCpuStateToNative(cpu);

            NativeExecutionSession.SliceResult r1 = session.runBatch(cpu, bus, null, null, 20, 0L);
            assertEquals(NativeCpuBridge.EXIT_ECALL, r1.exitCode);
            assertEquals(0L, session.getJitFallbackSteps());
            assertEquals("Only ECALL should VM-exit (VRAM sd must be 0 VM-exits)", 1L, session.getJitVmExitSteps());
            assertTrue("Native VRAM must report guest pixel writes", fb.hasPixelWrites());
            assertEquals(0x0011_2233, fb.getPixelRgb24(0, 0));
            assertEquals(0x00AA_BBCC, fb.getPixelRgb24(1, 0));

            // Reconfigure with the EXACT same (w, h) -> MUST clear native VRAM pixels & vram_has_writes!
            fb.configure(w, h);
            fb.snapshotVramToJava();
            assertFalse("Same-size configure() must clear vram_has_writes", fb.hasPixelWrites());
            assertEquals("Same-size configure() must zero pixel (0,0)", 0, fb.getPixelRgb24(0, 0));
            assertEquals("Same-size configure() must zero pixel (1,0)", 0, fb.getPixelRgb24(1, 0));

            // Guest readback directly from native VRAM must also observe 0!
            cpu.advancePcAfterEcall();
            session.pushCpuRegsToNative(cpu);
            NativeExecutionSession.SliceResult r2 = session.runBatch(cpu, bus, null, null, 20, 0L);
            assertEquals(NativeCpuBridge.EXIT_ECALL, r2.exitCode);
            assertEquals(0L, session.getJitFallbackSteps());
            assertEquals("Guest read from cleared native VRAM must return 0", 0L, cpu.getReg(10));
            assertFalse("Guest read alone must keep hasPixelWrites=false", fb.hasPixelWrites());

            fb.detachNativeSession();
            ram.detachNativeHandle();
        } finally {
            session.close();
        }
    }

    /**
     * Regression for v0.14.2 #3 (nativeHandle UAF guard): concurrent {@link RamMemory} readers and
     * writers racing {@link NativeExecutionSession#close()} must never crash or UAF native memory.
     */
    @Test
    public void testRamMemoryConcurrentReadsWritesAgainstNativeSessionCloseNoUaf() throws Exception {
        final int ramSize = 256 * 1024;
        for (int round = 0; round < 30; round++) {
            final NativeExecutionSession session = new NativeExecutionSession(BASE, ramSize);
            final RamMemory ram = new RamMemory(BASE, ramSize);
            if ((round & 1) == 0) {
                ram.attachNativeSession(session);
            } else {
                ram.attachNativeHandle(session.getHandle());
            }
            ram.write64(BASE + 0x1000L, 0x1122_3344_5566_7788L);

            final CountDownLatch start = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(4);
            final AtomicReference<Throwable> unexpectedErr = new AtomicReference<Throwable>();
            final byte[] scratch = new byte[256];

            for (int t = 0; t < 4; t++) {
                final int tid = t;
                new Thread(new Runnable() {

                    @Override
                    public void run() {
                        try {
                            start.await();
                            byte[] localBuf = new byte[128];
                            for (int iter = 0; iter < 500; iter++) {
                                long addr = BASE + 0x1000L + ((long) (tid * 16));
                                if ((tid & 1) == 0) {
                                    ram.read32(addr);
                                    ram.read64(addr);
                                    ram.readBytes(BASE + 0x2000L, localBuf, 0, localBuf.length);
                                } else {
                                    ram.write32(addr, iter);
                                    ram.writeBytes(BASE + 0x3000L, scratch, 0, 64);
                                }
                            }
                        } catch (TrapException ignored) {
                            // Allowed if bounds/backing changed mid-teardown.
                        } catch (Throwable err) {
                            unexpectedErr.compareAndSet(null, err);
                        } finally {
                            done.countDown();
                        }
                    }
                }, "ram-uaf-stress-" + round + "-" + tid).start();
            }

            start.countDown();
            Thread.yield();
            session.close();
            if ((round & 1) == 0) {
                ram.detachNativeHandle();
            }
            assertTrue("Stress threads must finish cleanly", done.await(10L, TimeUnit.SECONDS));
            assertNull("Unexpected error during concurrent close: " + unexpectedErr.get(), unexpectedErr.get());
        }
    }
}
