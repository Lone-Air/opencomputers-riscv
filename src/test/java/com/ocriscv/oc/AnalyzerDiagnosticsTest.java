package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.item.ItemStack;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;

import li.cil.oc.api.component.RackMountable;
import li.cil.oc.api.internal.Rack;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;

/**
 * Unit tests for OpenComputers Analyzer reporting on running RISC-V machines:
 * <ul>
 * <li>ExecutionMode detection across JAVA_INTERPRETER, C_INTERPRETER, and TCG_JIT + fallback reasons</li>
 * <li>Native TCG-JIT vs C-interpreter fallback step counter accuracy with 100% parity</li>
 * <li>Live {@link RiscVArchitecture#getActiveArchitecture(Machine)} registry lifecycle</li>
 * <li>{@link RiscVAnalyzerHandler} {@code isRunning()} gating, single-host, and multi-slot rack formatting</li>
 * </ul>
 */
public class AnalyzerDiagnosticsTest {

    private boolean savedAccel;
    private boolean savedJit;
    private int savedMModeSlice;
    private boolean savedUnlimited;

    @Before
    public void setUp() {
        savedAccel = OcRiscVConfig.enableNativeAccelerator;
        savedJit = OcRiscVConfig.enableNativeJit;
        savedMModeSlice = OcRiscVConfig.instructionsPerTickSlice;
        savedUnlimited = OcRiscVConfig.unlimitedExecutionSpeed;
    }

    @After
    public void tearDown() {
        OcRiscVConfig.enableNativeAccelerator = savedAccel;
        OcRiscVConfig.enableNativeJit = savedJit;
        OcRiscVConfig.instructionsPerTickSlice = savedMModeSlice;
        OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimited;
    }

    // -------------------------------------------------------------------------
    // Instruction encoding helpers
    // -------------------------------------------------------------------------

    private static int encI(int opcode, int rd, int f3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | opcode;
    }

    private static int encB(int f3, int rs1, int rs2, int imm) {
        int b12 = (imm >>> 12) & 1;
        int b11 = (imm >>> 11) & 1;
        int b10_5 = (imm >>> 5) & 0x3F;
        int b4_1 = (imm >>> 1) & 0xF;
        return (b12 << 31) | (b10_5 << 25) | (rs2 << 20) | (rs1 << 15) | (f3 << 12) | (b4_1 << 8) | (b11 << 7) | 0x63;
    }

    private static int encCsr(int f3, int rd, int rs1, int csr) {
        return ((csr & 0xFFF) << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | 0x73;
    }

    private static byte[] wordsToBytes(int... insns) {
        byte[] out = new byte[insns.length * 4];
        for (int i = 0; i < insns.length; i++) {
            int w = insns[i];
            out[i * 4] = (byte) w;
            out[i * 4 + 1] = (byte) (w >>> 8);
            out[i * 4 + 2] = (byte) (w >>> 16);
            out[i * 4 + 3] = (byte) (w >>> 24);
        }
        return out;
    }

    private static void writeWords(RamMemory ram, long startAddr, int... words) throws TrapException {
        long addr = startAddr;
        for (int i = 0; i < words.length; i++) {
            ram.write32(addr, words[i]);
            addr += 4L;
        }
    }

    // -------------------------------------------------------------------------
    // 1. ExecutionMode detection across all 3 modes + fallback reasons
    // -------------------------------------------------------------------------

    @Test
    public void testExecutionModeDetectionAndFallbackReasons() {
        assertTrue("Native JNI library must be available in test environment", NativeLoader.isAvailable());

        // Tight pure-ALU infinite spin loop in M-mode EEPROM:
        // x5 = x5 + 1; bne x5, x0, -4
        byte[] spinEeprom = wordsToBytes(encI(0x13, 5, 0, 5, 1), encB(1, 5, 0, -4));
        OcRiscVConfig.unlimitedExecutionSpeed = false;
        OcRiscVConfig.instructionsPerTickSlice = 20_000;

        // Mode 1: Pure Java Interpreter (enableNativeAccelerator = false)
        OcRiscVConfig.enableNativeAccelerator = false;
        OcRiscVConfig.enableNativeJit = true;
        MockMachineHarness javaHarness = new MockMachineHarness(spinEeprom, true);
        RiscVArchitecture javaArch = javaHarness.createArch();
        try {
            assertTrue(javaArch.initialize());
            bootAndRunSlice(javaArch);
            RiscVArchitecture.ExecutionDiagnostics diag = javaArch.getExecutionDiagnostics();
            assertEquals(RiscVArchitecture.ExecutionMode.JAVA_INTERPRETER, diag.getMode());
            assertNotNull(diag.getFallbackReason());
            assertTrue(
                "Expected config reason, got: " + diag.getFallbackReason(),
                diag.getFallbackReason()
                    .contains("enableNativeAccelerator=false"));
            assertTrue("Expected positive executed steps", diag.getTotalSteps() > 0L);
            assertTrue("Expected positive rolling MIPS", diag.getRecentMips() > 0.0);
        } finally {
            javaArch.close();
        }

        // Mode 2: Native C Interpreter (enableNativeAccelerator = true, enableNativeJit = false)
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = false;
        MockMachineHarness cHarness = new MockMachineHarness(spinEeprom, true);
        RiscVArchitecture cArch = cHarness.createArch();
        try {
            assertTrue(cArch.initialize());
            bootAndRunSlice(cArch);
            RiscVArchitecture.ExecutionDiagnostics diag = cArch.getExecutionDiagnostics();
            assertEquals(RiscVArchitecture.ExecutionMode.C_INTERPRETER, diag.getMode());
            assertNotNull(diag.getFallbackReason());
            assertTrue(
                "Expected JIT disabled config reason, got: " + diag.getFallbackReason(),
                diag.getFallbackReason()
                    .contains("enableNativeJit=false"));
            assertTrue("Expected positive executed steps", diag.getTotalSteps() > 0L);
            assertTrue("Expected positive rolling MIPS", diag.getRecentMips() > 0.0);
        } finally {
            cArch.close();
        }

        // Mode 3: Native TCG (JIT) (enableNativeAccelerator = true, enableNativeJit = true)
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        MockMachineHarness jitHarness = new MockMachineHarness(spinEeprom, true);
        RiscVArchitecture jitArch = jitHarness.createArch();
        try {
            assertTrue(jitArch.initialize());
            bootAndRunSlice(jitArch);
            RiscVArchitecture.ExecutionDiagnostics diag = jitArch.getExecutionDiagnostics();
            assertEquals(RiscVArchitecture.ExecutionMode.TCG_JIT, diag.getMode());
            assertNull("TCG_JIT mode must not report a fallback reason", diag.getFallbackReason());
            assertTrue("Expected positive executed steps", diag.getTotalSteps() > 0L);
            assertTrue("Expected positive rolling MIPS", diag.getRecentMips() > 0.0);
            assertTrue("Expected JIT executed steps > 0", diag.getJitExecSteps() > 0L);
            assertTrue("Expected JIT ratio >= 95% on pure ALU loop", diag.getJitRatioPercent() >= 95.0);
            assertTrue("Expected at least 1 compiled TB", diag.getJitTbCount() > 0);
        } finally {
            jitArch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 2. Native jit_exec_steps vs jit_fallback_steps accuracy + parity
    // -------------------------------------------------------------------------

    @Test
    public void testNativeJitAndFallbackStepTelemetryAccuracyAndParity() throws Exception {
        assertTrue("Native JNI library must be available", NativeLoader.isAvailable());
        final long base = RamMemory.RAM_BASE;
        final int ramSize = 64 * 1024;

        // A. Pure ALU loop: 4 instructions per iteration, 10,000 iterations = 40,000 instructions.
        // x1 = 10000; loop: x2 += 3; x1 -= 1; bne x1, x0, -8; wfi
        int[] pureAluProg = new int[] { encI(0x13, 1, 0, 0, 1000), // x1 = 1000
            encI(0x13, 2, 0, 0, 0), // x2 = 0
            // loop (pc = base + 8):
            encI(0x13, 2, 0, 2, 3), // x2 += 3
            encI(0x13, 1, 0, 1, -1), // x1 -= 1
            encB(1, 1, 0, -8), // bne x1, x0, loop
            0x1050_0073 // wfi
        };

        // Pure-Java reference
        RamMemory javaRamA = new RamMemory(base, ramSize);
        RiscVCpu javaCpuA = new RiscVCpu(javaRamA);
        writeWords(javaRamA, base, pureAluProg);
        javaCpuA.reset(base);
        for (int i = 0; i < 10_000; i++) {
            if (javaCpuA.step() != RiscVCpu.StepOutcome.CONTINUE) {
                break;
            }
        }

        NativeExecutionSession jitSessionA = new NativeExecutionSession(base, ramSize);
        try {
            jitSessionA.setJitEnabled(true);
            assertTrue(jitSessionA.isJitActive());
            RamMemory jitRamA = new RamMemory(base, ramSize);
            jitRamA.attachNativeHandle(jitSessionA.getHandle());
            RiscVCpu jitCpuA = new RiscVCpu(jitRamA);
            writeWords(jitRamA, base, pureAluProg);
            jitCpuA.reset(base);
            jitSessionA.pushCpuStateToNative(jitCpuA);

            NativeExecutionSession.SliceResult resA = jitSessionA
                .runBatch(jitCpuA, jitCpuA.getBus(), null, null, 10_000, 0L);
            assertEquals(NativeCpuBridge.EXIT_WFI, resA.exitCode);
            assertEquals("Pure ALU parity x2", javaCpuA.getReg(2), jitCpuA.getReg(2));
            assertEquals(
                "Pure ALU parity minstret",
                javaCpuA.getCsrs()
                    .getMinstret(),
                jitCpuA.getCsrs()
                    .getMinstret());

            long jitStepsA = jitSessionA.getJitExecSteps();
            long fbStepsA = jitSessionA.getJitFallbackSteps();
            long vmExitsA = jitSessionA.getJitVmExitSteps();
            // 2 init + 1000 * 3 + 1 WFI = 3003 JIT steps, 0 fallbacks, 1 VM-exit (WFI)!
            assertEquals("Pure ALU loop + WFI must execute 3003 steps in JIT", 3003L, jitStepsA);
            assertEquals("Zero-fallback TCG must have 0 interpreter fallback steps", 0L, fbStepsA);
            assertEquals("WFI must be accounted as 1 host VM-exit", 1L, vmExitsA);
            double pctA = (jitStepsA * 100.0) / (jitStepsA + fbStepsA);
            assertEquals("Expected 100.0% JIT on pure ALU loop", 100.0, pctA, 0.0001);

            // Reset must zero all counters cleanly.
            jitSessionA.reset(base);
            assertEquals(0L, jitSessionA.getJitExecSteps());
            assertEquals(0L, jitSessionA.getJitFallbackSteps());
            assertEquals(0L, jitSessionA.getJitVmExitSteps());
            jitRamA.detachNativeHandle();
        } finally {
            jitSessionA.close();
        }

        // B. Mixed loop containing an unsupported-by-JIT CSR instruction (csrrs x3, misa, x0):
        // x1 = 200; x2 = 0;
        // loop: csrrs x3, misa, x0 (fallback); x2 += 5 (JIT); x1 -= 1 (JIT); bne x1, x0, loop (JIT); wfi (fallback)
        int[] fallbackProg = new int[] { encI(0x13, 1, 0, 0, 200), // x1 = 200
            encI(0x13, 2, 0, 0, 0), // x2 = 0
            // loop (pc = base + 8):
            encCsr(2, 3, 0, CsrFile.CSR_MISA), // csrrs x3, misa, x0 -> C interpreter fallback!
            encI(0x13, 2, 0, 2, 5), // x2 += 5
            encI(0x13, 1, 0, 1, -1), // x1 -= 1
            encB(1, 1, 0, -12), // bne x1, x0, loop
            0x1050_0073 // wfi
        };

        RamMemory javaRamB = new RamMemory(base, ramSize);
        RiscVCpu javaCpuB = new RiscVCpu(javaRamB);
        writeWords(javaRamB, base, fallbackProg);
        javaCpuB.reset(base);
        for (int i = 0; i < 10_000; i++) {
            if (javaCpuB.step() != RiscVCpu.StepOutcome.CONTINUE) {
                break;
            }
        }

        NativeExecutionSession jitSessionB = new NativeExecutionSession(base, ramSize);
        try {
            jitSessionB.setJitEnabled(true);
            assertTrue(jitSessionB.isJitActive());
            RamMemory jitRamB = new RamMemory(base, ramSize);
            jitRamB.attachNativeHandle(jitSessionB.getHandle());
            RiscVCpu jitCpuB = new RiscVCpu(jitRamB);
            writeWords(jitRamB, base, fallbackProg);
            jitCpuB.reset(base);
            jitSessionB.pushCpuStateToNative(jitCpuB);

            NativeExecutionSession.SliceResult resB = jitSessionB
                .runBatch(jitCpuB, jitCpuB.getBus(), null, null, 10_000, 0L);
            assertEquals(NativeCpuBridge.EXIT_WFI, resB.exitCode);
            assertEquals("Mixed fallback parity x2", javaCpuB.getReg(2), jitCpuB.getReg(2));
            assertEquals("Mixed fallback parity x3 (misa)", javaCpuB.getReg(3), jitCpuB.getReg(3));
            assertEquals(
                "Mixed fallback parity minstret",
                javaCpuB.getCsrs()
                    .getMinstret(),
                jitCpuB.getCsrs()
                    .getMinstret());

            long jitStepsB = jitSessionB.getJitExecSteps();
            long fbStepsB = jitSessionB.getJitFallbackSteps();
            long vmExitsB = jitSessionB.getJitVmExitSteps();
            // 2 init + 200 * 4 (CSRR misa + 3 ALU/BR) + 1 WFI = 803 JIT steps, 0 fallbacks, 1 VM-exit!
            assertEquals("Expected 803 JIT steps in mixed loop", 803L, jitStepsB);
            assertEquals("Expected 0 fallback steps (CSRR misa + WFI via TCG helpers)", 0L, fbStepsB);
            assertEquals("Expected 1 VM-exit step (WFI)", 1L, vmExitsB);
            jitRamB.detachNativeHandle();
        } finally {
            jitSessionB.close();
        }
    }

    // -------------------------------------------------------------------------
    // 3. RiscVArchitecture.getActiveArchitecture(machine) registry lifecycle
    // -------------------------------------------------------------------------

    @Test
    public void testActiveArchitectureRegistryLifecycle() {
        assertNull(RiscVArchitecture.getActiveArchitecture(null));

        MockMachineHarness harness = new MockMachineHarness(new byte[0], true);
        RiscVArchitecture arch1 = harness.createArch();
        assertSame(arch1, RiscVArchitecture.getActiveArchitecture(harness.machine));

        assertTrue(arch1.initialize());
        assertSame(arch1, RiscVArchitecture.getActiveArchitecture(harness.machine));

        // Replacing with a second architecture for the same Machine must NOT be clobbered when arch1 closes.
        RiscVArchitecture arch2 = harness.createArch();
        assertSame(arch2, RiscVArchitecture.getActiveArchitecture(harness.machine));

        arch1.close();
        assertSame(
            "Closing superseded architecture must not remove current active architecture",
            arch2,
            RiscVArchitecture.getActiveArchitecture(harness.machine));

        arch2.close();
        assertNull(
            "Closing active architecture must unregister machine",
            RiscVArchitecture.getActiveArchitecture(harness.machine));
    }

    // -------------------------------------------------------------------------
    // 4. RiscVAnalyzerHandler formatting, isRunning() gating & Rack support
    // -------------------------------------------------------------------------

    @Test
    public void testAnalyzerHandlerSingleHostAndStoppedGating() {
        byte[] spinEeprom = wordsToBytes(encI(0x13, 5, 0, 5, 1), encB(1, 5, 0, -4));
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.instructionsPerTickSlice = 10_000;

        MockMachineHarness harness = new MockMachineHarness(spinEeprom, false);
        RiscVArchitecture arch = harness.createArch();
        try {
            assertTrue(arch.initialize());
            bootAndRunSlice(arch);

            // Stopped machine -> MUST emit nothing!
            assertEquals(
                0,
                RiscVAnalyzerHandler.buildDiagnosticMessages(harness.host)
                    .size());

            // Running machine -> MUST emit 2 localized ChatComponentTranslation lines!
            harness.running = true;
            List<IChatComponent> msgs = RiscVAnalyzerHandler.buildDiagnosticMessages(harness.host);
            assertEquals(2, msgs.size());

            ChatComponentTranslation line1 = (ChatComponentTranslation) msgs.get(0);
            ChatComponentTranslation line2 = (ChatComponentTranslation) msgs.get(1);
            assertEquals("chat.ocriscv.analyzer.exec_mode", line1.getKey());
            assertEquals(
                "chat.ocriscv.analyzer.mode.tcg",
                ((ChatComponentTranslation) line1.getFormatArgs()[0]).getKey());
            assertEquals("chat.ocriscv.analyzer.runtime_jit", line2.getKey());
            assertEquals(
                "chat.ocriscv.analyzer.guest.bios",
                ((ChatComponentTranslation) line2.getFormatArgs()[0]).getKey());
            assertEquals(
                "Expected 9 format args for runtime_jit (including duty cycle and VM-exit count)",
                9,
                line2.getFormatArgs().length);
        } finally {
            arch.close();
        }
    }

    @Test
    public void testAnalyzerHandlerMultiSlotRackAndFallbackFormatting() {
        byte[] spinEeprom = wordsToBytes(encI(0x13, 5, 0, 5, 1), encB(1, 5, 0, -4));
        OcRiscVConfig.instructionsPerTickSlice = 5_000;

        // Slot 1: Running TCG-JIT server
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        MockMachineHarness slot1 = new MockMachineHarness(spinEeprom, true);
        RiscVArchitecture arch1 = slot1.createArch();

        // Slot 2: Stopped RISC-V server (must be ignored)
        MockMachineHarness slot2 = new MockMachineHarness(spinEeprom, false);
        RiscVArchitecture arch2 = slot2.createArch();

        // Slot 4: Running C-Interpreter server (fallback reason must be reported; runtime uses runtime_interp!)
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = false;
        MockMachineHarness slot4 = new MockMachineHarness(spinEeprom, true);
        RiscVArchitecture arch4 = slot4.createArch();

        try {
            OcRiscVConfig.enableNativeJit = true;
            assertTrue(arch1.initialize());
            bootAndRunSlice(arch1);

            assertTrue(arch2.initialize());

            OcRiscVConfig.enableNativeJit = false;
            assertTrue(arch4.initialize());
            bootAndRunSlice(arch4);

            final RackMountable[] mountables = new RackMountable[] { createServerMountable(slot1.machine),
                createServerMountable(slot2.machine), null, createServerMountable(slot4.machine) };
            Rack rack = createRackProxy(mountables);

            List<IChatComponent> msgs = RiscVAnalyzerHandler.buildDiagnosticMessages(rack);
            assertEquals("Expected 2 lines each for running Slot 1 and Slot 4", 4, msgs.size());

            ChatComponentTranslation s1Mode = (ChatComponentTranslation) msgs.get(0);
            ChatComponentTranslation s1Runtime = (ChatComponentTranslation) msgs.get(1);
            assertEquals("chat.ocriscv.analyzer.rack.exec_mode", s1Mode.getKey());
            assertEquals(Integer.valueOf(1), s1Mode.getFormatArgs()[0]);
            assertEquals("chat.ocriscv.analyzer.rack.runtime_jit", s1Runtime.getKey());
            assertEquals(Integer.valueOf(1), s1Runtime.getFormatArgs()[0]);

            ChatComponentTranslation s4Mode = (ChatComponentTranslation) msgs.get(2);
            ChatComponentTranslation s4Runtime = (ChatComponentTranslation) msgs.get(3);
            assertEquals("chat.ocriscv.analyzer.rack.exec_mode_fallback", s4Mode.getKey());
            assertEquals(Integer.valueOf(4), s4Mode.getFormatArgs()[0]);
            assertEquals(
                "chat.ocriscv.analyzer.mode.c",
                ((ChatComponentTranslation) s4Mode.getFormatArgs()[1]).getKey());
            assertTrue(
                String.valueOf(s4Mode.getFormatArgs()[2])
                    .contains("enableNativeJit=false"));
            assertEquals("chat.ocriscv.analyzer.rack.runtime_interp", s4Runtime.getKey());
            assertEquals(Integer.valueOf(4), s4Runtime.getFormatArgs()[0]);
        } finally {
            arch1.close();
            arch2.close();
            arch4.close();
        }
    }

    @Test
    public void testLowJitRatioWarningColorAndNumberFormatting() {
        RiscVArchitecture.ExecutionDiagnostics healthyJit = new RiscVArchitecture.ExecutionDiagnostics(
            RiscVArchitecture.ExecutionMode.TCG_JIT,
            null,
            true,
            false,
            1500.25,
            100_000L,
            99_000L,
            1_000L,
            42,
            1L);
        ChatComponentTranslation healthyLine = RiscVAnalyzerHandler.formatRuntimeLine(-1, healthyJit);
        assertEquals(
            EnumChatFormatting.GRAY,
            healthyLine.getChatStyle()
                .getColor());
        assertEquals(
            "chat.ocriscv.analyzer.guest.linux",
            ((ChatComponentTranslation) healthyLine.getFormatArgs()[0]).getKey());

        RiscVArchitecture.ExecutionDiagnostics degradedJit = new RiscVArchitecture.ExecutionDiagnostics(
            RiscVArchitecture.ExecutionMode.TCG_JIT,
            null,
            true,
            true,
            42.5,
            10_000L,
            2_500L,
            7_500L,
            8,
            50L);
        ChatComponentTranslation degradedLine = RiscVAnalyzerHandler.formatRuntimeLine(-1, degradedJit);
        assertEquals(
            EnumChatFormatting.YELLOW,
            degradedLine.getChatStyle()
                .getColor());
        assertEquals(
            "chat.ocriscv.analyzer.guest.uefi",
            ((ChatComponentTranslation) degradedLine.getFormatArgs()[0]).getKey());

        assertEquals("0", RiscVAnalyzerHandler.formatStepCount(0L));
        assertEquals("999", RiscVAnalyzerHandler.formatStepCount(999L));
        assertEquals("1.5K", RiscVAnalyzerHandler.formatStepCount(1_500L));
        assertEquals("2.50M", RiscVAnalyzerHandler.formatStepCount(2_500_000L));
        assertEquals("1.25G", RiscVAnalyzerHandler.formatStepCount(1_250_000_000L));
        assertEquals("0.0", RiscVAnalyzerHandler.formatMips(Double.NaN));
        assertEquals("100.0", RiscVAnalyzerHandler.formatPercent(105.0));
    }

    @Test
    public void testActiveMipsIgnoresTinyWfiWakeupsAndDiskSyncStallsAndReportsDutyCycle() {
        byte[] spinEeprom = wordsToBytes(encI(0x13, 5, 0, 5, 1), encB(1, 5, 0, -4));
        OcRiscVConfig.enableNativeAccelerator = false;
        MockMachineHarness harness = new MockMachineHarness(spinEeprom, true);
        RiscVArchitecture arch = harness.createArch();
        try {
            assertTrue(arch.initialize());

            // 1. Record 4 active busy slices: 10M instructions in 10ms = 1000.0 MIPS, with 12ms OC delay
            // between 150ms-scale busy slices -> verify duty cycle & active MIPS.
            long t = 1_000_000_000L;
            for (int i = 0; i < 4; i++) {
                long start = t;
                long end = start + 150_000_000L; // 150 ms active
                arch.recordSliceTelemetry(150_000_000L, start, end, 0L); // 1000.0 MIPS
                t = end + 12_000_000L; // 12 ms OC executionDelay
            }

            RiscVArchitecture.ExecutionDiagnostics busyDiag = arch.getExecutionDiagnosticsAt(t);
            assertEquals("Active MIPS should be 1000.0", 1000.0, busyDiag.getRecentMips(), 0.5);
            assertTrue(
                "Duty cycle during 150ms active / 12ms delay should be >= 90%, got " + busyDiag.getDutyCyclePercent(),
                busyDiag.getDutyCyclePercent() >= 90.0 && busyDiag.getDutyCyclePercent() <= 96.0);
            assertTrue("Effective wall MIPS should be >= 900", busyDiag.getEffectiveWallMips() >= 900.0);

            // 2. Now simulate sitting at an idle Linux shell prompt: 10 tiny WFI wakeup slices (< 100k steps),
            // each taking 0.5ms for 2,000 steps (4 MIPS) separated by 50ms MC ticks!
            for (int i = 0; i < 10; i++) {
                long start = t;
                long end = start + 500_000L; // 0.5 ms
                arch.recordSliceTelemetry(2_000L, start, end, 0L);
                t = end + 50_000_000L; // 50 ms idle tick
            }

            RiscVArchitecture.ExecutionDiagnostics idleDiag = arch.getExecutionDiagnosticsAt(t);
            assertEquals(
                "Tiny WFI wakeup slices (<100k steps) must NOT pollute active MIPS into fake ~20 MIPS",
                1000.0,
                idleDiag.getRecentMips(),
                0.5);
            assertTrue(
                "Duty cycle should drop noticeably when mostly idle in WFI, got " + idleDiag.getDutyCyclePercent(),
                idleDiag.getDutyCyclePercent() < 60.0);

            // 3. Simulate a busy slice containing a 5ms synchronous FD.sync() disk stall inside a 15ms slice
            // (10ms pure CPU time executing 10M steps -> still 1000.0 MIPS!).
            long syncStart = t;
            long syncEnd = syncStart + 15_000_000L;
            arch.recordSliceTelemetry(10_000_000L, syncStart, syncEnd, 5_000_000L);
            RiscVArchitecture.ExecutionDiagnostics afterDiskDiag = arch.getExecutionDiagnosticsAt(syncEnd);
            assertEquals(
                "Disk sync stall must be excluded from pure active CPU MIPS",
                1000.0,
                afterDiskDiag.getRecentMips(),
                0.5);

            // 4. Verify RiscVAnalyzerHandler formats duty cycle cleanly for both JIT and Interpreter lines.
            RiscVArchitecture.ExecutionDiagnostics jitDiag = new RiscVArchitecture.ExecutionDiagnostics(
                RiscVArchitecture.ExecutionMode.TCG_JIT,
                null,
                true,
                false,
                1234.5,
                92.6,
                1_000_000_000L,
                999_000_000L,
                1_000_000L,
                4096,
                2L);
            ChatComponentTranslation jitLine = RiscVAnalyzerHandler.formatRuntimeLine(-1, jitDiag);
            assertEquals("1234.5", jitLine.getFormatArgs()[1]);
            assertEquals("92.6", jitLine.getFormatArgs()[2]);

            ChatComponentTranslation rackInterpLine = RiscVAnalyzerHandler.formatRuntimeLine(
                3,
                new RiscVArchitecture.ExecutionDiagnostics(
                    RiscVArchitecture.ExecutionMode.C_INTERPRETER,
                    "config enableNativeJit=false",
                    true,
                    false,
                    210.4,
                    88.3,
                    500_000L,
                    0L,
                    0L,
                    0,
                    0L));
            assertEquals("chat.ocriscv.analyzer.rack.runtime_interp", rackInterpLine.getKey());
            assertEquals(Integer.valueOf(3), rackInterpLine.getFormatArgs()[0]);
            assertEquals("210.4", rackInterpLine.getFormatArgs()[2]);
            assertEquals("88.3", rackInterpLine.getFormatArgs()[3]);
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test helpers
    // -------------------------------------------------------------------------

    private static void bootAndRunSlice(RiscVArchitecture arch) {
        ExecutionResult r1 = arch.runThreaded(false);
        if (r1 instanceof ExecutionResult.SynchronizedCall) {
            arch.runSynchronized();
            arch.runThreaded(true);
        }
    }

    private interface RackServerMountable extends RackMountable, MachineHost {
    }

    private static RackMountable createServerMountable(final Machine machine) {
        return (RackMountable) Proxy.newProxyInstance(
            RackServerMountable.class.getClassLoader(),
            new Class<?>[] { RackServerMountable.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("machine".equals(method.getName())) {
                        return machine;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static Rack createRackProxy(final RackMountable[] slots) {
        return (Rack) Proxy
            .newProxyInstance(Rack.class.getClassLoader(), new Class<?>[] { Rack.class }, new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("getSizeInventory".equals(name)) {
                        return Integer.valueOf(slots.length);
                    }
                    if ("getMountable".equals(name) && args != null && args.length == 1) {
                        int idx = ((Integer) args[0]).intValue();
                        return (idx >= 0 && idx < slots.length) ? slots[idx] : null;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0L);
        if (type == double.class) return Double.valueOf(0.0);
        if (type == float.class) return Float.valueOf(0.0f);
        return null;
    }

    private static final class MockMachineHarness {

        final byte[] eepromBytes;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final MachineHost host;
        final Machine machine;
        boolean running;

        MockMachineHarness(byte[] eepromBytes, boolean initiallyRunning) {
            this.eepromBytes = eepromBytes;
            this.running = initiallyRunning;
            this.components.put("eeprom-1", "eeprom");

            final Machine[] machineHolder = new Machine[1];
            this.host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("internalComponents".equals(name)) {
                            return Collections.<ItemStack>emptyList();
                        }
                        if ("machine".equals(name)) {
                            return machineHolder[0];
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("host".equals(name)) {
                            return host;
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.valueOf(running);
                        }
                        if ("components".equals(name)) {
                            return components;
                        }
                        if ("upTime".equals(name)) {
                            return Double.valueOf(1.0);
                        }
                        if ("worldTime".equals(name)) {
                            return Long.valueOf(100L);
                        }
                        if ("invoke".equals(name) && args != null
                            && args.length >= 2
                            && "eeprom-1".equals(args[0])
                            && "get".equals(args[1])) {
                            return new Object[] { MockMachineHarness.this.eepromBytes };
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
            machineHolder[0] = this.machine;
        }

        RiscVArchitecture createArch() {
            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> components) {
                    return 64 * 1024;
                }
            };
        }
    }
}
