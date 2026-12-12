package com.ocriscv.cpu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import java.util.Arrays;

import org.junit.Test;

import com.ocriscv.platform.Edk2FirmwareAssets;
import com.ocriscv.platform.PFlashCfi01Device;
import com.ocriscv.platform.PhysicalBus;

/**
 * 3-way differential parity and TCG-JIT zero-fallback tests for Phase 2/4 Native C + x86_64
 * TCG-JIT sparse 64 KiB PFlash0/PFlash1 read-array mirror and XIP execution.
 */
public class NativePFlashJitTest {

    private static final long RAM_BASE = RamMemory.RAM_BASE;
    private static final long PFLASH0_BASE = PFlashCfi01Device.PFLASH0_BASE_ADDR;
    private static final long PFLASH1_BASE = PFlashCfi01Device.PFLASH1_BASE_ADDR;
    private static final int FLASH_TEST_SIZE = 512 * 1024; // 2 x 256 KiB sectors = 8 x 64 KiB chunks

    // -------------------------------------------------------------------------
    // RV64GC + RVC Instruction Encoders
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

    private static int encAddi(int rd, int rs1, int imm) {
        return encI(0x13, rd, 0, rs1, imm);
    }

    private static int encLui(int rd, int imm32) {
        return encU(0x37, rd, imm32);
    }

    private static int encAuipc(int rd, int imm32) {
        return encU(0x17, rd, imm32);
    }

    private static int encJal(int rd, int imm) {
        return encJ(rd, imm);
    }

    private static int encJalr(int rd, int rs1, int imm) {
        return encI(0x67, rd, 0, rs1, imm);
    }

    private static int encLb(int rd, int rs1, int imm) {
        return encI(0x03, rd, 0, rs1, imm);
    }

    private static int encLh(int rd, int rs1, int imm) {
        return encI(0x03, rd, 1, rs1, imm);
    }

    private static int encLw(int rd, int rs1, int imm) {
        return encI(0x03, rd, 2, rs1, imm);
    }

    private static int encLd(int rd, int rs1, int imm) {
        return encI(0x03, rd, 3, rs1, imm);
    }

    private static int encLbu(int rd, int rs1, int imm) {
        return encI(0x03, rd, 4, rs1, imm);
    }

    private static int encLhu(int rd, int rs1, int imm) {
        return encI(0x03, rd, 5, rs1, imm);
    }

    private static int encLwu(int rd, int rs1, int imm) {
        return encI(0x03, rd, 6, rs1, imm);
    }

    private static int encFlw(int rd, int rs1, int imm) {
        return encI(0x07, rd, 2, rs1, imm);
    }

    private static int encFld(int rd, int rs1, int imm) {
        return encI(0x07, rd, 3, rs1, imm);
    }

    private static int encSw(int rs1, int rs2, int imm) {
        return encS(0x23, 2, rs1, rs2, imm);
    }

    private static int encEcall() {
        return 0x0000_0073;
    }

    // Compressed RVC encoders (16-bit)
    private static int encCAddi(int rd, int nzimm6) {
        int b5 = (nzimm6 >>> 5) & 1;
        int b4_0 = nzimm6 & 0x1F;
        return (0 << 13) | (b5 << 12) | ((rd & 0x1F) << 7) | (b4_0 << 2) | 0x1;
    }

    private static int encCLi(int rd, int imm6) {
        int b5 = (imm6 >>> 5) & 1;
        int b4_0 = imm6 & 0x1F;
        return (2 << 13) | (b5 << 12) | ((rd & 0x1F) << 7) | (b4_0 << 2) | 0x1;
    }

    private static int encCAdd(int rd, int rs2) {
        return (4 << 13) | (1 << 12) | ((rd & 0x1F) << 7) | ((rs2 & 0x1F) << 2) | 0x2;
    }

    private static int encCBnez(int rs1pReg, int imm9) {
        int rs1p = (rs1pReg - 8) & 0x7;
        int b8 = (imm9 >>> 8) & 1;
        int b4_3 = (imm9 >>> 3) & 0x3;
        int b7_6 = (imm9 >>> 6) & 0x3;
        int b2_1 = (imm9 >>> 1) & 0x3;
        int b5 = (imm9 >>> 5) & 1;
        return (7 << 13) | (b8 << 12) | (b4_3 << 10) | (rs1p << 7) | (b7_6 << 5) | (b2_1 << 3) | (b5 << 2) | 0x1;
    }

    private static void emitLoadImm32(CodeWriter cw, int rd, int value) {
        int hi = (value + 0x800) & 0xFFFF_F000;
        int lo = value - hi;
        cw.emit32(encLui(rd, hi));
        if (lo != 0) {
            cw.emit32(encAddi(rd, rd, lo));
        }
    }

    private static final class CodeWriter {

        private final MemoryBus bus;
        private long pc;

        CodeWriter(MemoryBus bus, long startPc) {
            this.bus = bus;
            this.pc = startPc;
        }

        void emit32(int insn) {
            try {
                bus.write32(pc, insn);
            } catch (TrapException e) {
                throw new AssertionError(e);
            }
            pc += 4L;
        }

        long getPc() {
            return pc;
        }
    }

    // -------------------------------------------------------------------------
    // Sparse PFlash Image Builder & Counting MemoryBus Spy
    // -------------------------------------------------------------------------

    private static final class SparseImageBuilder {

        private final int sizeBytes;
        private final byte[][] pages;
        private final byte[] defaultFill;

        SparseImageBuilder(int sizeBytes, byte defaultByte) {
            this.sizeBytes = sizeBytes;
            int pageCount = sizeBytes >>> PFlashCfi01Device.PAGE_SHIFT;
            this.pages = new byte[pageCount][];
            this.defaultFill = new byte[pageCount];
            Arrays.fill(this.defaultFill, defaultByte);
        }

        void fillRangeUniformPages(int offset, int len, byte fillByte) {
            int first = offset >>> PFlashCfi01Device.PAGE_SHIFT;
            int count = len >>> PFlashCfi01Device.PAGE_SHIFT;
            for (int p = first; p < first + count; p++) {
                pages[p] = null;
                defaultFill[p] = fillByte;
            }
        }

        private void writeByte(int offset, byte val) {
            int p = offset >>> PFlashCfi01Device.PAGE_SHIFT;
            int inPage = offset & (PFlashCfi01Device.PAGE_SIZE - 1);
            if (pages[p] == null) {
                pages[p] = new byte[PFlashCfi01Device.PAGE_SIZE];
                Arrays.fill(pages[p], defaultFill[p]);
            }
            pages[p][inPage] = val;
        }

        void put16(int offset, int val) {
            writeByte(offset, (byte) (val & 0xFF));
            writeByte(offset + 1, (byte) ((val >>> 8) & 0xFF));
        }

        void put32(int offset, int val) {
            writeByte(offset, (byte) (val & 0xFF));
            writeByte(offset + 1, (byte) ((val >>> 8) & 0xFF));
            writeByte(offset + 2, (byte) ((val >>> 16) & 0xFF));
            writeByte(offset + 3, (byte) ((val >>> 24) & 0xFF));
        }

        void put64(int offset, long val) {
            put32(offset, (int) val);
            put32(offset + 4, (int) (val >>> 32));
        }

        PFlashCfi01Device.SharedReadOnlyImage build() {
            return PFlashCfi01Device.SharedReadOnlyImage.fromSparsePages(sizeBytes, pages, defaultFill);
        }
    }

    /**
     * Delegating {@link MemoryBus} that counts every MMIO read/write performed by
     * {@link NativeExecutionSession#runBatch}.
     */
    private static final class CountingMemoryBus implements MemoryBus {

        private final PhysicalBus delegate;
        int mmioReads;
        int mmioWrites;

        CountingMemoryBus(PhysicalBus delegate) {
            this.delegate = delegate;
        }

        @Override
        public RamMemory getRam() {
            return delegate.getRam();
        }

        @Override
        public int fetch16(long physAddr) throws TrapException {
            return delegate.fetch16(physAddr);
        }

        @Override
        public byte read8(long physAddr) throws TrapException {
            mmioReads++;
            return delegate.read8(physAddr);
        }

        @Override
        public short read16(long physAddr) throws TrapException {
            mmioReads++;
            return delegate.read16(physAddr);
        }

        @Override
        public int read32(long physAddr) throws TrapException {
            mmioReads++;
            return delegate.read32(physAddr);
        }

        @Override
        public long read64(long physAddr) throws TrapException {
            mmioReads++;
            return delegate.read64(physAddr);
        }

        @Override
        public void write8(long physAddr, int val) throws TrapException {
            mmioWrites++;
            delegate.write8(physAddr, val);
        }

        @Override
        public void write16(long physAddr, int val) throws TrapException {
            mmioWrites++;
            delegate.write16(physAddr, val);
        }

        @Override
        public void write32(long physAddr, int val) throws TrapException {
            mmioWrites++;
            delegate.write32(physAddr, val);
        }

        @Override
        public void write64(long physAddr, long val) throws TrapException {
            mmioWrites++;
            delegate.write64(physAddr, val);
        }

        @Override
        public byte[] readBytes(long physAddr, int len) throws TrapException {
            return delegate.readBytes(physAddr, len);
        }

        @Override
        public void writeBytes(long physAddr, byte[] src, int srcOff, int len) throws TrapException {
            delegate.writeBytes(physAddr, src, srcOff, len);
        }
    }

    // -------------------------------------------------------------------------
    // 3-Way Harness Helpers
    // -------------------------------------------------------------------------

    private static final class BackendResult {

        final RiscVCpu cpu;
        final PFlashCfi01Device pflash0;
        final PFlashCfi01Device pflash1;
        final int exitCode;
        final int mmioReads;
        final int mmioWrites;
        final long jitExecSteps;
        final long jitFallbackSteps;
        final int jitCompiledBlocks;

        BackendResult(RiscVCpu cpu, PFlashCfi01Device pflash0, PFlashCfi01Device pflash1, int exitCode, int mmioReads,
            int mmioWrites, long jitExecSteps, long jitFallbackSteps, int jitCompiledBlocks) {
            this.cpu = cpu;
            this.pflash0 = pflash0;
            this.pflash1 = pflash1;
            this.exitCode = exitCode;
            this.mmioReads = mmioReads;
            this.mmioWrites = mmioWrites;
            this.jitExecSteps = jitExecSteps;
            this.jitFallbackSteps = jitFallbackSteps;
            this.jitCompiledBlocks = jitCompiledBlocks;
        }
    }

    private interface ScenarioSetup {

        void setup(RamMemory ram, PhysicalBus bus, RiscVCpu cpu, PFlashCfi01Device pflash0, PFlashCfi01Device pflash1)
            throws Exception;
    }

    private interface PFlashFactory {

        PFlashCfi01Device create() throws Exception;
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

    private static BackendResult runPureJava(int ramSize, int maxSteps, PFlashFactory pf0Factory,
        PFlashFactory pf1Factory, ScenarioSetup setup) throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, ramSize);
        PhysicalBus bus = new PhysicalBus(ram);
        PFlashCfi01Device pf0 = pf0Factory != null ? pf0Factory.create() : null;
        PFlashCfi01Device pf1 = pf1Factory != null ? pf1Factory.create() : null;
        if (pf0 != null) {
            bus.registerDevice(pf0);
        }
        if (pf1 != null) {
            bus.registerDevice(pf1);
        }
        RiscVCpu cpu = new RiscVCpu(bus);
        setup.setup(ram, bus, cpu, pf0, pf1);

        int exit = NativeCpuBridge.EXIT_BUDGET;
        for (int i = 0; i < maxSteps; i++) {
            RiscVCpu.StepOutcome out = cpu.step();
            if (out != RiscVCpu.StepOutcome.CONTINUE) {
                exit = outcomeToExitCode(out);
                break;
            }
        }
        return new BackendResult(cpu, pf0, pf1, exit, 0, 0, 0L, 0L, 0);
    }

    private static BackendResult runNative(int ramSize, int maxSteps, int stepChunk, boolean enableJit,
        PFlashFactory pf0Factory, PFlashFactory pf1Factory, ScenarioSetup setup) throws Exception {
        NativeExecutionSession session = new NativeExecutionSession(RAM_BASE, ramSize);
        try {
            session.setJitEnabled(enableJit);
            assertEquals("JIT active state mismatch", enableJit, session.isJitActive());

            RamMemory ram = new RamMemory(RAM_BASE, ramSize);
            ram.attachNativeHandle(session.getHandle());
            PhysicalBus bus = new PhysicalBus(ram);
            PFlashCfi01Device pf0 = pf0Factory != null ? pf0Factory.create() : null;
            PFlashCfi01Device pf1 = pf1Factory != null ? pf1Factory.create() : null;
            if (pf0 != null) {
                bus.registerDevice(pf0);
                session.attachPFlash(0, pf0);
            }
            if (pf1 != null) {
                bus.registerDevice(pf1);
                session.attachPFlash(1, pf1);
            }
            CountingMemoryBus spyBus = new CountingMemoryBus(bus);
            RiscVCpu cpu = new RiscVCpu(bus);
            setup.setup(ram, bus, cpu, pf0, pf1);
            session.pushCpuStateToNative(cpu);

            int remaining = maxSteps;
            int exit = NativeCpuBridge.EXIT_BUDGET;
            while (remaining > 0) {
                int slice = Math.min(remaining, stepChunk);
                NativeExecutionSession.SliceResult sr = session.runBatch(cpu, spyBus, null, null, slice, 0L);
                remaining -= sr.getStepsExecuted();
                exit = sr.getExitCode();
                if (exit != NativeCpuBridge.EXIT_BUDGET || sr.getStepsExecuted() <= 0) {
                    break;
                }
            }
            return new BackendResult(
                cpu,
                pf0,
                pf1,
                exit,
                spyBus.mmioReads,
                spyBus.mmioWrites,
                session.getJitExecSteps(),
                session.getJitFallbackSteps(),
                session.getJitCompiledBlocks());
        } finally {
            session.close();
        }
    }

    private static void assertCpuParity(String label, RiscVCpu expected, RiscVCpu actual) {
        assertEquals(label + " PC", expected.getPc(), actual.getPc());
        assertEquals(label + " privilege", expected.getPrivilege(), actual.getPrivilege());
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
        assertEquals(label + " mcause", ec.getMcause(), ac.getMcause());
        assertEquals(label + " mtval", ec.getMtval(), ac.getMtval());
        assertEquals(label + " scause", ec.getScause(), ac.getScause());
        assertEquals(label + " stval", ec.getStval(), ac.getStval());
        assertEquals(label + " satp", ec.getSatp(), ac.getSatp());
        assertEquals(label + " minstret", ec.getMinstret(), ac.getMinstret());
    }

    private static long makeSv39LeafPte(long pa, boolean r, boolean w, boolean x, boolean u) {
        long ppn = (pa >>> 12) & 0x0000_0FFF_FFFF_FFFFL;
        long flags = 0x01L | (1L << 6); // V | A
        if (r) {
            flags |= 0x02L;
        }
        if (w) {
            flags |= 0x04L | (1L << 7); // W | D
        }
        if (x) {
            flags |= 0x08L;
        }
        if (u) {
            flags |= 0x10L;
        }
        return (ppn << 10) | flags;
    }

    private static long makeSv39BranchPte(long nextTablePa) {
        long ppn = (nextTablePa >>> 12) & 0x0000_0FFF_FFFF_FFFFL;
        return (ppn << 10) | 0x01L; // V
    }

    // -------------------------------------------------------------------------
    // Test 1: XIP RV64GC + RVC at 0x2000_0000 (Loops, Branches, Cross-4K 0xFFE)
    // -------------------------------------------------------------------------

    @Test
    public void testXipRv64gcAndRvcAndCross4kAtPFlash0() throws Exception {
        assumeTrue("Native library required", NativeLoader.isAvailable());

        SparseImageBuilder imgBuilder = new SparseImageBuilder(FLASH_TEST_SIZE, (byte) 0xFF);

        // Page 0 (0x2000_0000): RVC + RV64M loop summing 1..20 into x10 (a0 = 210)
        // 0x000: c.li a0, 0       (x10 = 0)
        // 0x002: c.li a1, 20      (x11 = 20)
        // 0x004: c.add a0, a1     (x10 += x11)       <-- loop head
        // 0x006: c.addi a1, -1    (x11 -= 1)
        // 0x008: c.bnez a1, -4    (branch back to 0x004 -> exercises same-page chaining!)
        // 0x00A: addi a2, zero, 7 (32-bit at 2-byte aligned offset!)
        // 0x00E: mul a3, a0, a2   (x13 = 210 * 7 = 1470)
        // 0x012: jal x0, 0xFEA    (jump to 0x2000_0FFC!)
        imgBuilder.put16(0x000, encCLi(10, 0));
        imgBuilder.put16(0x002, encCLi(11, 20));
        imgBuilder.put16(0x004, encCAdd(10, 11));
        imgBuilder.put16(0x006, encCAddi(11, -1));
        imgBuilder.put16(0x008, encCBnez(11, -4));
        imgBuilder.put32(0x00A, encAddi(12, 0, 7));
        imgBuilder.put32(0x00E, encR(0x33, 13, 0, 10, 12, 0x01)); // MUL
        imgBuilder.put32(0x012, encJal(0, 0x0FFC - 0x012));

        // Straddling 4 KiB page boundary (0x2000_0FFC .. 0x2000_1004):
        // 0x0FFC: c.addi a3, 10           (x13 = 1480)
        // 0x0FFE: addi a3, a3, 0x123      (32-bit straddling 0x0FFE..0x1001! x13 = 1480 + 291 = 1771)
        // 0x1002: c.addi a3, 5            (x13 = 1776)
        // 0x1004: auipc t0, 0x1000        (t0 = 0x2000_2004)
        // 0x1008: jalr ra, t0, -4         (indirect jump to 0x2000_2000 -> exercises L1 lookup!)
        // 0x100C: addi a4, a3, 100        (x14 = 1876 + 100 = 1976 after return)
        // 0x1010: ecall
        imgBuilder.put16(0x0FFC, encCAddi(13, 10));
        imgBuilder.put32(0x0FFE, encAddi(13, 13, 0x123));
        imgBuilder.put16(0x1002, encCAddi(13, 5));
        imgBuilder.put32(0x1004, encAuipc(5, 0x1000));
        imgBuilder.put32(0x1008, encJalr(1, 5, -4));
        imgBuilder.put32(0x100C, encAddi(14, 13, 100));
        imgBuilder.put32(0x1010, encEcall());

        // Page 2 (0x2000_2000): cross-page subroutine target
        // 0x2000: addi a3, a3, 100        (x13 = 1876)
        // 0x2004: jalr x0, ra, 0          (ret to 0x2000_100C)
        imgBuilder.put32(0x2000, encAddi(13, 13, 100));
        imgBuilder.put32(0x2004, encJalr(0, 1, 0));

        final PFlashCfi01Device.SharedReadOnlyImage romImage = imgBuilder.build();
        PFlashFactory pf0Factory = new PFlashFactory() {

            @Override
            public PFlashCfi01Device create() {
                return new PFlashCfi01Device(PFLASH0_BASE, romImage);
            }
        };

        ScenarioSetup setup = new ScenarioSetup() {

            @Override
            public void setup(RamMemory ram, PhysicalBus bus, RiscVCpu cpu, PFlashCfi01Device pflash0,
                PFlashCfi01Device pflash1) {
                cpu.reset(PFLASH0_BASE);
            }
        };

        int ramSize = 64 * 1024;
        BackendResult javaRes = runPureJava(ramSize, 1000, pf0Factory, null, setup);
        BackendResult interpRes = runNative(ramSize, 1000, 1000, false, pf0Factory, null, setup);
        BackendResult jitRes = runNative(ramSize, 1000, 1000, true, pf0Factory, null, setup);
        // Also test single-step budget (chunk = 1) in TCG-JIT to exercise ss_table on PFlash + 0xFFE cross-page!
        BackendResult jitSsRes = runNative(ramSize, 1000, 1, true, pf0Factory, null, setup);

        assertEquals(NativeCpuBridge.EXIT_ECALL, javaRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_ECALL, interpRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_ECALL, jitRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_ECALL, jitSsRes.exitCode);

        assertEquals(210L, javaRes.cpu.getReg(10));
        assertEquals(1876L, javaRes.cpu.getReg(13));
        assertEquals(1976L, javaRes.cpu.getReg(14));

        assertCpuParity("XIP-Interp", javaRes.cpu, interpRes.cpu);
        assertCpuParity("XIP-JIT", javaRes.cpu, jitRes.cpu);
        assertCpuParity("XIP-JIT-SingleStep", javaRes.cpu, jitSsRes.cpu);

        assertEquals("C-Interp must perform 0 MMIO reads during XIP", 0, interpRes.mmioReads);
        assertEquals("TCG-JIT must perform 0 MMIO reads during XIP", 0, jitRes.mmioReads);
        assertEquals("TCG-JIT must have 0 fallback steps during XIP", 0L, jitRes.jitFallbackSteps);
        assertEquals("TCG-JIT single-step must have 0 fallback steps during XIP", 0L, jitSsRes.jitFallbackSteps);
        assertTrue("TCG-JIT must compile PFlash TBs", jitRes.jitCompiledBlocks > 0);
        assertTrue("TCG-JIT must execute PFlash instructions", jitRes.jitExecSteps > 50L);
    }

    // -------------------------------------------------------------------------
    // Test 2: Sv39 Identity-Mapped & Aliased XIP + Loads Over 0x2000_0000
    // -------------------------------------------------------------------------

    @Test
    public void testSv39PagingXipAndCrossPageLoadOverPFlash0() throws Exception {
        assumeTrue("Native library required", NativeLoader.isAvailable());

        SparseImageBuilder imgBuilder = new SparseImageBuilder(FLASH_TEST_SIZE, (byte) 0xFF);

        // Code at 0x2000_0000 (Sv39 S-mode):
        // - Loop 10 iterations summing into a0 (= 55)
        // - Read 64-bit value at 0x2000_2000 (same-page Sv39 SoftMMU read -> a1)
        // - Read 64-bit value straddling 4 KiB Sv39 boundary at 0x2000_2FFC (cross-page Sv39 read -> a2)
        // - Jump to 0x2000_0FFE (32-bit straddling 4 KiB Sv39 fetch boundary -> addi a3, a0, 0x200)
        // - Execute SBI ECALL at 0x2000_1002
        imgBuilder.put16(0x000, encCLi(10, 0));
        imgBuilder.put16(0x002, encCLi(14, 10));
        imgBuilder.put16(0x004, encCAdd(10, 14));
        imgBuilder.put16(0x006, encCAddi(14, -1));
        imgBuilder.put16(0x008, encCBnez(14, -4));
        imgBuilder.put32(0x00A, encLui(6, 0x2000_2000));
        imgBuilder.put32(0x00E, encLd(11, 6, 0)); // a1 = *(uint64_t*)0x2000_2000
        imgBuilder.put32(0x012, encLui(7, 0x2000_3000));
        imgBuilder.put32(0x016, encLd(12, 7, -4)); // a2 = *(uint64_t*)0x2000_2FFC (cross-4K Sv39!)
        imgBuilder.put32(0x01A, encJal(0, 0x0FFE - 0x01A));

        imgBuilder.put32(0x0FFE, encAddi(13, 10, 0x200)); // cross-4K Sv39 XIP fetch! a3 = 55 + 512 = 567
        imgBuilder.put32(0x1002, encEcall());

        // Data on pages 2 and 3 (0x2000_2000 and 0x2000_2FFC..0x2000_3003)
        imgBuilder.put64(0x2000, 0x1122_3344_5566_7788L);
        imgBuilder.put32(0x2FFC, 0xAABB_CCDD);
        imgBuilder.put32(0x3000, 0x5566_7788);

        final PFlashCfi01Device.SharedReadOnlyImage romImage = imgBuilder.build();
        PFlashFactory pf0Factory = new PFlashFactory() {

            @Override
            public PFlashCfi01Device create() {
                return new PFlashCfi01Device(PFLASH0_BASE, romImage);
            }
        };

        final long l2TablePa = RAM_BASE + 0x1000L;
        final long l1TablePa = RAM_BASE + 0x2000L;
        final long l0TablePa = RAM_BASE + 0x3000L;
        final long satpVal = (8L << 60) | (l2TablePa >>> 12);

        ScenarioSetup setup = new ScenarioSetup() {

            @Override
            public void setup(RamMemory ram, PhysicalBus bus, RiscVCpu cpu, PFlashCfi01Device pflash0,
                PFlashCfi01Device pflash1) throws Exception {
                // Build fine-grained 4 KiB Sv39 page tables identity-mapping 0x2000_0000..0x2000_4000
                // VPN[2] of 0x2000_0000 = 0, VPN[1] = 256 (0x100), VPN[0] = 0..3
                ram.write64(l2TablePa + 0L * 8L, makeSv39BranchPte(l1TablePa));
                ram.write64(l1TablePa + 256L * 8L, makeSv39BranchPte(l0TablePa));
                for (int p = 0; p < 4; p++) {
                    long pagePa = PFLASH0_BASE + (p * 4096L);
                    ram.write64(l0TablePa + (p * 8L), makeSv39LeafPte(pagePa, true, false, true, false));
                }
                // 1 GiB gigapage for RAM at 0x8000_0000 (VPN[2] = 2)
                ram.write64(l2TablePa + 2L * 8L, makeSv39LeafPte(RAM_BASE, true, true, true, false));

                cpu.reset(PFLASH0_BASE);
                cpu.setPrivilege(RiscVCpu.PRIV_S);
                cpu.setHostSbiEnabled(true);
                cpu.getCsrs()
                    .setSatp(satpVal);
            }
        };

        int ramSize = 64 * 1024;
        BackendResult javaRes = runPureJava(ramSize, 1000, pf0Factory, null, setup);
        BackendResult interpRes = runNative(ramSize, 1000, 1000, false, pf0Factory, null, setup);
        BackendResult jitRes = runNative(ramSize, 1000, 1000, true, pf0Factory, null, setup);

        assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, javaRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, interpRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, jitRes.exitCode);

        assertEquals(55L, javaRes.cpu.getReg(10));
        assertEquals(0x1122_3344_5566_7788L, javaRes.cpu.getReg(11));
        assertEquals(0x5566_7788_AABB_CCDDL, javaRes.cpu.getReg(12));
        assertEquals(567L, javaRes.cpu.getReg(13));

        assertCpuParity("Sv39-XIP-Interp", javaRes.cpu, interpRes.cpu);
        assertCpuParity("Sv39-XIP-JIT", javaRes.cpu, jitRes.cpu);

        assertEquals("C-Interp must perform 0 MMIO reads under Sv39 PFlash", 0, interpRes.mmioReads);
        assertEquals("TCG-JIT must perform 0 MMIO reads under Sv39 PFlash", 0, jitRes.mmioReads);
        assertEquals("TCG-JIT must have 0 fallback steps under Sv39 PFlash", 0L, jitRes.jitFallbackSteps);
    }

    // -------------------------------------------------------------------------
    // Test 3: Fast-Path Read-Array Loads From Both Slots (Mixed, 0xFF, 0x00)
    // -------------------------------------------------------------------------

    @Test
    public void testFastPathReadArrayLoadsBothSlotsZeroMmioReadExits() throws Exception {
        assumeTrue("Native library required", NativeLoader.isAvailable());

        // Slot 0 (0x2000_0000): chunk 0 mixed, chunk 1 uniform 0x00, chunk 2 uniform 0xFF, chunk 3 mixed
        SparseImageBuilder pf0Builder = new SparseImageBuilder(FLASH_TEST_SIZE, (byte) 0xFF);
        pf0Builder.fillRangeUniformPages(0x10000, 0x10000, (byte) 0x00); // chunk 1 = all 0x00
        pf0Builder.put64(0x0000, 0x89AB_CDEF_0123_4567L);
        pf0Builder.put32(0x0FFC, 0x1234_5678); // cross-4K boundary low half
        pf0Builder.put32(0x1000, 0x9ABC_DEF0); // cross-4K boundary high half
        pf0Builder.put32(0xFFFC, 0xDEAD_BEEF); // cross-64K boundary into uniform 0x00 chunk 1!
        pf0Builder.put64(0x30000, 0x4009_21FB_5444_2D18L); // IEEE-754 double pi for FLD
        pf0Builder.put32(0x30008, Float.floatToRawIntBits(3.5f)); // IEEE-754 float for FLW
        final PFlashCfi01Device.SharedReadOnlyImage pf0Img = pf0Builder.build();

        // Slot 1 (0x2200_0000): chunk 0 uniform 0xFF, chunk 1 uniform 0x00, chunk 2 mixed
        SparseImageBuilder pf1Builder = new SparseImageBuilder(FLASH_TEST_SIZE, (byte) 0xFF);
        pf1Builder.fillRangeUniformPages(0x10000, 0x10000, (byte) 0x00); // chunk 1 = all 0x00
        pf1Builder.put64(0x20000, 0xFEDC_BA98_7654_3210L);
        final PFlashCfi01Device.SharedReadOnlyImage pf1Img = pf1Builder.build();

        PFlashFactory pf0Factory = new PFlashFactory() {

            @Override
            public PFlashCfi01Device create() {
                return new PFlashCfi01Device(PFLASH0_BASE, pf0Img);
            }
        };
        PFlashFactory pf1Factory = new PFlashFactory() {

            @Override
            public PFlashCfi01Device create() {
                return new PFlashCfi01Device(PFLASH1_BASE, pf1Img, false);
            }
        };

        ScenarioSetup setup = new ScenarioSetup() {

            @Override
            public void setup(RamMemory ram, PhysicalBus bus, RiscVCpu cpu, PFlashCfi01Device pflash0,
                PFlashCfi01Device pflash1) {
                cpu.reset(RAM_BASE);
                CodeWriter cw = new CodeWriter(bus, RAM_BASE);

                // x5 = 0x2000_0000 (PFlash0 mixed chunk 0)
                cw.emit32(encLui(5, (int) PFLASH0_BASE));
                cw.emit32(encLb(10, 5, 7)); // signed 0x89 -> -119
                cw.emit32(encLbu(11, 5, 7)); // unsigned 0x89
                cw.emit32(encLh(12, 5, 6)); // signed 0x89AB
                cw.emit32(encLhu(13, 5, 6)); // unsigned 0x89AB
                cw.emit32(encLw(14, 5, 4)); // signed 0x89ABCDEF
                cw.emit32(encLwu(15, 5, 4)); // unsigned 0x89ABCDEF
                cw.emit32(encLd(16, 5, 0)); // 0x89AB_CDEF_0123_4567

                // Cross-4K unaligned 8-byte load at 0x2000_0FFC -> 0x9ABC_DEF0_1234_5678
                cw.emit32(encLui(6, (int) (PFLASH0_BASE + 0x1000L)));
                cw.emit32(encLd(17, 6, -4));

                // Cross-64K unaligned 8-byte load at 0x2000_FFFC (mixed chunk 0 -> 0x00 chunk 1)
                cw.emit32(encLui(6, (int) (PFLASH0_BASE + 0x10000L)));
                cw.emit32(encLd(18, 6, -4)); // 0x0000_0000_DEAD_BEEF
                cw.emit32(encLd(19, 6, 0)); // uniform 0x00 chunk 1 -> 0x0

                // Cross-64K unaligned 8-byte load at 0x2001_FFFC (0x00 chunk 1 -> 0xFF chunk 2)
                cw.emit32(encLui(6, (int) (PFLASH0_BASE + 0x20000L)));
                cw.emit32(encLd(20, 6, -4)); // 0xFFFF_FFFF_0000_0000
                cw.emit32(encLd(21, 6, 0)); // uniform 0xFF chunk 2 -> -1L

                // FP loads (FLD / FLW) from PFlash0 chunk 3
                cw.emit32(encLui(6, (int) (PFLASH0_BASE + 0x30000L)));
                cw.emit32(encFld(1, 6, 0));
                cw.emit32(encFlw(2, 6, 8));

                // Slot 1 (0x2200_0000): uniform 0xFF, uniform 0x00, mixed chunk 2
                cw.emit32(encLui(7, (int) PFLASH1_BASE));
                cw.emit32(encLd(22, 7, 0)); // 0xFF chunk 0 -> -1L
                cw.emit32(encLui(7, (int) (PFLASH1_BASE + 0x10000L)));
                cw.emit32(encLd(23, 7, 0)); // 0x00 chunk 1 -> 0L
                cw.emit32(encLui(7, (int) (PFLASH1_BASE + 0x20000L)));
                cw.emit32(encLd(24, 7, 0)); // mixed chunk 2 -> 0xFEDC_BA98_7654_3210
                // Second warm SoftMMU read from same page
                cw.emit32(encLd(25, 7, 0));
                cw.emit32(encEcall());
            }
        };

        int ramSize = 64 * 1024;
        BackendResult javaRes = runPureJava(ramSize, 1000, pf0Factory, pf1Factory, setup);
        BackendResult interpRes = runNative(ramSize, 1000, 1000, false, pf0Factory, pf1Factory, setup);
        BackendResult jitRes = runNative(ramSize, 1000, 1000, true, pf0Factory, pf1Factory, setup);

        assertEquals(NativeCpuBridge.EXIT_ECALL, javaRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_ECALL, interpRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_ECALL, jitRes.exitCode);

        assertEquals(0x89AB_CDEF_0123_4567L, javaRes.cpu.getReg(16));
        assertEquals(0x9ABC_DEF0_1234_5678L, javaRes.cpu.getReg(17));
        assertEquals(0x0000_0000_DEAD_BEEFL, javaRes.cpu.getReg(18));
        assertEquals(0L, javaRes.cpu.getReg(19));
        assertEquals(0xFFFF_FFFF_0000_0000L, javaRes.cpu.getReg(20));
        assertEquals(-1L, javaRes.cpu.getReg(21));
        assertEquals(-1L, javaRes.cpu.getReg(22));
        assertEquals(0L, javaRes.cpu.getReg(23));
        assertEquals(0xFEDC_BA98_7654_3210L, javaRes.cpu.getReg(24));
        assertEquals(0xFEDC_BA98_7654_3210L, javaRes.cpu.getReg(25));

        assertCpuParity("ReadArray-Interp", javaRes.cpu, interpRes.cpu);
        assertCpuParity("ReadArray-JIT", javaRes.cpu, jitRes.cpu);

        assertEquals("C-Interp must have 0 MMIO reads in Read Array mode", 0, interpRes.mmioReads);
        assertEquals("C-Interp must have 0 MMIO writes in Read Array mode", 0, interpRes.mmioWrites);
        assertEquals("TCG-JIT must have 0 MMIO reads in Read Array mode", 0, jitRes.mmioReads);
        assertEquals("TCG-JIT must have 0 MMIO writes in Read Array mode", 0, jitRes.mmioWrites);
        assertEquals("TCG-JIT must have 0 fallback steps", 0L, jitRes.jitFallbackSteps);
    }

    // -------------------------------------------------------------------------
    // Test 4: Live CFI01 Query / Erase / Word Program / Buffered Program Cycle
    // -------------------------------------------------------------------------

    @Test
    public void testLiveCfi01QueryEraseProgramReadbackCoherencyInTcgJit() throws Exception {
        assumeTrue("Native library required", NativeLoader.isAvailable());

        // Sector 0 (0x2200_0000): pre-populated word 0xCAFEBABE at +0.
        // Sector 1 (0x2204_0000): uniform 0xFF (backed by k_pflash_ff_page in native!).
        SparseImageBuilder pf1Builder = new SparseImageBuilder(FLASH_TEST_SIZE, (byte) 0xFF);
        pf1Builder.put32(0x0000, 0xCAFE_BABE);
        final PFlashCfi01Device.SharedReadOnlyImage pf1Template = pf1Builder.build();

        PFlashFactory pf1Factory = new PFlashFactory() {

            @Override
            public PFlashCfi01Device create() {
                return new PFlashCfi01Device(PFLASH1_BASE, pf1Template, false);
            }
        };

        ScenarioSetup setup = new ScenarioSetup() {

            @Override
            public void setup(RamMemory ram, PhysicalBus bus, RiscVCpu cpu, PFlashCfi01Device pflash0,
                PFlashCfi01Device pflash1) {
                cpu.reset(RAM_BASE);
                CodeWriter cw = new CodeWriter(bus, RAM_BASE);

                // x5 = PFlash1 sector 0 (0x2200_0000), x6 = PFlash1 sector 1 (0x2204_0000)
                cw.emit32(encLui(5, (int) PFLASH1_BASE));
                cw.emit32(encLui(6, (int) (PFLASH1_BASE + 0x40000L)));

                // Step 1: Warm SoftMMU read entries for BOTH sector 0 (allocated chunk) and sector 1 (k_pflash_ff_page)
                cw.emit32(encLwu(10, 5, 0)); // x10 = 0xCAFEBABE
                cw.emit32(encLwu(11, 6, 0x10)); // x11 = 0xFFFFFFFF (caches k_pflash_ff_page!)

                // Step 2: Enter Read ID mode (0x00900090) -> arrayMode 1 -> 0 -> MUST flush SoftMMU!
                emitLoadImm32(cw, 7, 0x0090_0090);
                cw.emit32(encSw(5, 7, 0));
                cw.emit32(encLwu(12, 5, 0)); // x12 = 0x00890089 (Manufacturer ID; NO stale 0xCAFEBABE!)
                cw.emit32(encLwu(13, 5, 4)); // x13 = 0x00180018 (Device ID)

                // Step 3: Enter CFI Query mode (0x00980098) -> read 'Q', 'R', 'Y'
                emitLoadImm32(cw, 7, 0x0098_0098);
                cw.emit32(encSw(5, 7, 0));
                cw.emit32(encLwu(14, 5, 0x40)); // x14 = 0x00510051 ('Q')
                cw.emit32(encLwu(15, 5, 0x44)); // x15 = 0x00520052 ('R')

                // Step 4: Return to Read Array (0x00FF00FF), then Erase Sector 0 (0x20 + 0xD0)
                emitLoadImm32(cw, 7, 0x00FF_00FF);
                cw.emit32(encSw(5, 7, 0));
                cw.emit32(encLwu(16, 5, 0)); // x16 = 0xCAFEBABE via SoftMMU again

                emitLoadImm32(cw, 7, 0x0020_0020);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, 0x00D0_00D0);
                cw.emit32(encSw(5, 7, 0));
                cw.emit32(encLwu(17, 5, 0)); // x17 = 0x00800080 (status ready)

                // Back to Read Array -> sector 0 MUST read 0xFFFFFFFF (chunks freed to NULL / k_pflash_ff_page!)
                emitLoadImm32(cw, 7, 0x00FF_00FF);
                cw.emit32(encSw(5, 7, 0));
                cw.emit32(encLwu(18, 5, 0)); // x18 = 0xFFFFFFFF (caches k_pflash_ff_page!)

                // Step 5: Word Program (0x00400040) at 0x2200_0000 -> NULL chunk transitions to allocated!
                emitLoadImm32(cw, 7, 0x0040_0040);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, 0x1357_2468);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, 0x00FF_00FF);
                cw.emit32(encSw(5, 7, 0));
                cw.emit32(encLwu(19, 5, 0)); // x19 = 0x13572468 via SoftMMU (NO stale k_pflash_ff_page!)

                // Step 6: Buffered Program (0x00E800E8, 3 words + 0x00D000D0) at sector 1 + 0x10 (0x2204_0010)
                emitLoadImm32(cw, 7, 0x00E8_00E8);
                cw.emit32(encSw(6, 7, 0x10));
                emitLoadImm32(cw, 7, 0x0002_0002); // count - 1 = 2 -> 3 words
                cw.emit32(encSw(6, 7, 0x10));
                emitLoadImm32(cw, 7, 0x1111_2222);
                cw.emit32(encSw(6, 7, 0x10));
                emitLoadImm32(cw, 7, 0x3333_4444);
                cw.emit32(encSw(6, 7, 0x14));
                emitLoadImm32(cw, 7, 0x5555_6666);
                cw.emit32(encSw(6, 7, 0x18));
                emitLoadImm32(cw, 7, 0x00D0_00D0);
                cw.emit32(encSw(6, 7, 0x10));
                emitLoadImm32(cw, 7, 0x00FF_00FF);
                cw.emit32(encSw(6, 7, 0x10));

                // Read back buffered words via SoftMMU (NO stale k_pflash_ff_page!) + untouched offset still 0xFF
                cw.emit32(encLwu(20, 6, 0x10)); // 0x1111_2222
                cw.emit32(encLwu(21, 6, 0x14)); // 0x3333_4444
                cw.emit32(encLwu(22, 6, 0x18)); // 0x5555_6666
                cw.emit32(encLwu(23, 6, 0x1C)); // 0xFFFF_FFFF (unprogrammed bytes in new chunk)
                cw.emit32(encLwu(24, 6, 0x10)); // second warm SoftMMU read

                cw.emit32(encEcall());
            }
        };

        int ramSize = 64 * 1024;
        BackendResult javaRes = runPureJava(ramSize, 2000, null, pf1Factory, setup);
        BackendResult interpRes = runNative(ramSize, 2000, 2000, false, null, pf1Factory, setup);
        BackendResult jitRes = runNative(ramSize, 2000, 2000, true, null, pf1Factory, setup);

        assertEquals(NativeCpuBridge.EXIT_ECALL, javaRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_ECALL, interpRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_ECALL, jitRes.exitCode);

        assertEquals(0xCAFE_BABEL, javaRes.cpu.getReg(10));
        assertEquals(0xFFFF_FFFFL, javaRes.cpu.getReg(11));
        assertEquals(0x0089_0089L, javaRes.cpu.getReg(12));
        assertEquals(0x0018_0018L, javaRes.cpu.getReg(13));
        assertEquals(0x0051_0051L, javaRes.cpu.getReg(14));
        assertEquals(0x0052_0052L, javaRes.cpu.getReg(15));
        assertEquals(0xCAFE_BABEL, javaRes.cpu.getReg(16));
        assertEquals(0x0080_0080L, javaRes.cpu.getReg(17));
        assertEquals(0xFFFF_FFFFL, javaRes.cpu.getReg(18));
        assertEquals(0x1357_2468L, javaRes.cpu.getReg(19));
        assertEquals(0x1111_2222L, javaRes.cpu.getReg(20));
        assertEquals(0x3333_4444L, javaRes.cpu.getReg(21));
        assertEquals(0x5555_6666L, javaRes.cpu.getReg(22));
        assertEquals(0xFFFF_FFFFL, javaRes.cpu.getReg(23));
        assertEquals(0x1111_2222L, javaRes.cpu.getReg(24));

        assertCpuParity("CFI01-Interp", javaRes.cpu, interpRes.cpu);
        assertCpuParity("CFI01-JIT", javaRes.cpu, jitRes.cpu);

        // Exactly 5 non-array reads occurred: ID0, ID1, CFI 'Q', CFI 'R', Status Ready!
        // All 10 array-mode loads MUST stay in native SoftMMU with ZERO MMIO read exits!
        assertEquals("C-Interp must only MMIO-read during non-array CFI/status modes", 5, interpRes.mmioReads);
        assertEquals("TCG-JIT must only MMIO-read during non-array CFI/status modes", 5, jitRes.mmioReads);
        assertTrue("All CFI writes must exit MMIO_WRITE to Java", jitRes.mmioWrites > 0);
        assertEquals("TCG-JIT must have 0 fallback steps across live CFI01 cycle", 0L, jitRes.jitFallbackSteps);
        assertEquals(
            "Java & JIT PFlash1 backing CRC32 must match",
            javaRes.pflash1.computeCrc32(),
            jitRes.pflash1.computeCrc32());
    }

    // -------------------------------------------------------------------------
    // Test 5: XIP Flash Reprogramming Flushes Stale JIT TBs + Lifecycle & EDK II ROM
    // -------------------------------------------------------------------------

    @Test
    public void testXipFlashReprogramFlushesJitTbAndDetachAndEdk2CodeAsset() throws Exception {
        assumeTrue("Native library required", NativeLoader.isAvailable());

        // Pre-program XIP function at PFlash1 0x2200_0000: addi a0, zero, 42; ret
        SparseImageBuilder pf1Builder = new SparseImageBuilder(FLASH_TEST_SIZE, (byte) 0xFF);
        pf1Builder.put32(0x0000, encAddi(10, 0, 42));
        pf1Builder.put32(0x0004, encJalr(0, 1, 0));
        final PFlashCfi01Device.SharedReadOnlyImage pf1Template = pf1Builder.build();

        PFlashFactory pf1Factory = new PFlashFactory() {

            @Override
            public PFlashCfi01Device create() {
                return new PFlashCfi01Device(PFLASH1_BASE, pf1Template, false);
            }
        };

        final int newInsn0 = encAddi(10, 0, 99);
        final int newInsn1 = encJalr(0, 1, 0);

        ScenarioSetup setup = new ScenarioSetup() {

            @Override
            public void setup(RamMemory ram, PhysicalBus bus, RiscVCpu cpu, PFlashCfi01Device pflash0,
                PFlashCfi01Device pflash1) {
                cpu.reset(RAM_BASE);
                CodeWriter cw = new CodeWriter(bus, RAM_BASE);

                cw.emit32(encLui(5, (int) PFLASH1_BASE));
                // 1. Call XIP function in PFlash1 -> compiles JIT TB, sets has_jit_tb = 1, returns 42 in a0
                cw.emit32(encJalr(1, 5, 0));
                cw.emit32(encAddi(11, 10, 0)); // x11 = 42

                // 2. Erase sector 0 and reprogram PFlash1 0x2200_0000 with: addi a0, zero, 99; ret
                emitLoadImm32(cw, 7, 0x0020_0020);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, 0x00D0_00D0);
                cw.emit32(encSw(5, 7, 0));

                emitLoadImm32(cw, 7, 0x0040_0040);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, newInsn0);
                cw.emit32(encSw(5, 7, 0));

                emitLoadImm32(cw, 7, 0x0040_0040);
                cw.emit32(encSw(5, 7, 4));
                emitLoadImm32(cw, 7, newInsn1);
                cw.emit32(encSw(5, 7, 4));

                emitLoadImm32(cw, 7, 0x00FF_00FF);
                cw.emit32(encSw(5, 7, 0));

                // 3. Call XIP function again -> MUST execute new TB returning 99 (NO stale JIT TB!)
                cw.emit32(encJalr(1, 5, 0));
                cw.emit32(encAddi(12, 10, 0)); // x12 = 99
                cw.emit32(encEcall());
            }
        };

        int ramSize = 64 * 1024;
        BackendResult javaRes = runPureJava(ramSize, 1000, null, pf1Factory, setup);
        BackendResult interpRes = runNative(ramSize, 1000, 1000, false, null, pf1Factory, setup);
        BackendResult jitRes = runNative(ramSize, 1000, 1000, true, null, pf1Factory, setup);

        assertEquals(42L, javaRes.cpu.getReg(11));
        assertEquals(99L, javaRes.cpu.getReg(12));
        assertCpuParity("XIP-Reprog-Interp", javaRes.cpu, interpRes.cpu);
        assertCpuParity("XIP-Reprog-JIT", javaRes.cpu, jitRes.cpu);
        assertEquals("TCG-JIT must have 0 fallback steps on XIP reprogram", 0L, jitRes.jitFallbackSteps);
        assertEquals("TCG-JIT must have 0 MMIO read exits", 0, jitRes.mmioReads);

        // Verify attach/detach/reconfigure/close listener lifecycle + real 32 MiB EDK II CODE asset mirror!
        PFlashCfi01Device edk2Code = Edk2FirmwareAssets.createCodeFlashDevice();
        PFlashCfi01Device edk2Vars = Edk2FirmwareAssets.createPristineVarsFlashDevice();
        int expectedWord0 = edk2Code.read32(0L);
        int expectedVarsFvh = edk2Vars.read32(0x28L); // "_FVH" signature

        NativeExecutionSession session = new NativeExecutionSession(RAM_BASE, ramSize);
        try {
            session.setJitEnabled(true);
            session.attachPFlash(0, edk2Code);
            session.attachPFlash(1, edk2Vars);
            assertNotNull("Slot 0 mirror listener must be attached", edk2Code.getMirrorListener());
            assertNotNull("Slot 1 mirror listener must be attached", edk2Vars.getMirrorListener());

            RamMemory ram = new RamMemory(RAM_BASE, ramSize);
            ram.attachNativeHandle(session.getHandle());
            PhysicalBus bus = new PhysicalBus(ram);
            bus.registerDevice(edk2Code);
            bus.registerDevice(edk2Vars);
            CountingMemoryBus spyBus = new CountingMemoryBus(bus);

            RiscVCpu cpu = new RiscVCpu(bus);
            cpu.reset(RAM_BASE);
            CodeWriter cw = new CodeWriter(bus, RAM_BASE);
            cw.emit32(encLui(5, (int) PFLASH0_BASE));
            cw.emit32(encLwu(10, 5, 0)); // real EDK II reset vector word0
            cw.emit32(encLui(6, (int) PFLASH1_BASE));
            cw.emit32(encLwu(11, 6, 0x28)); // real EDK II NVRAM "_FVH" signature
            cw.emit32(encEcall());
            session.pushCpuStateToNative(cpu);

            NativeExecutionSession.SliceResult sr = session.runBatch(cpu, spyBus, null, null, 200, 0L);
            assertEquals(NativeCpuBridge.EXIT_ECALL, sr.getExitCode());
            assertEquals(expectedWord0 & 0xFFFF_FFFFL, cpu.getReg(10));
            assertEquals(expectedVarsFvh & 0xFFFF_FFFFL, cpu.getReg(11));
            assertEquals("Real EDK II CODE+VARS array reads must incur 0 MMIO read exits", 0, spyBus.mmioReads);
            assertEquals("Real EDK II CODE+VARS reads must incur 0 JIT fallback steps", 0L, session.getJitFallbackSteps());

            // Detach slot 1 and verify listener cleared & read now exits MMIO_READ to Java!
            session.detachPFlash(1);
            assertNull("detachPFlash must clear mirror listener", edk2Vars.getMirrorListener());
            cpu.reset(RAM_BASE);
            session.pushCpuStateToNative(cpu);
            sr = session.runBatch(cpu, spyBus, null, null, 200, 0L);
            assertEquals(NativeCpuBridge.EXIT_ECALL, sr.getExitCode());
            assertEquals(expectedVarsFvh & 0xFFFF_FFFFL, cpu.getReg(11));
            assertEquals("Detached PFlash1 read must fall back cleanly to Java MMIO_READ", 1, spyBus.mmioReads);
            assertFalse("Slot 0 must remain attached after detaching slot 1", edk2Code.getMirrorListener() == null);
        } finally {
            session.close();
        }
        assertNull("session.close() must clear attached slot 0 mirror listener", edk2Code.getMirrorListener());
        assertNull("session.close() must clear attached slot 1 mirror listener", edk2Vars.getMirrorListener());
    }

    // -------------------------------------------------------------------------
    // Test 6: Live CFI01 Under Active Sv39 Paging + Real EDK II Reset Vector XIP
    // -------------------------------------------------------------------------

    @Test
    public void testLiveCfi01UnderSv39PagingAndRealEdk2ResetVectorXip() throws Exception {
        assumeTrue("Native library required", NativeLoader.isAvailable());

        // Part A: Live CFI01 write/erase/program/readback under Sv39 S-mode paging (EDK II DXE/BDS condition!)
        SparseImageBuilder pf1Builder = new SparseImageBuilder(FLASH_TEST_SIZE, (byte) 0xFF);
        pf1Builder.put32(0x0000, 0x55AA_1234);
        final PFlashCfi01Device.SharedReadOnlyImage pf1Template = pf1Builder.build();

        PFlashFactory pf1Factory = new PFlashFactory() {

            @Override
            public PFlashCfi01Device create() {
                return new PFlashCfi01Device(PFLASH1_BASE, pf1Template, false);
            }
        };

        final long l2TablePa = RAM_BASE + 0x1000L;
        final long satpVal = (8L << 60) | (l2TablePa >>> 12);

        ScenarioSetup sv39CfiSetup = new ScenarioSetup() {

            @Override
            public void setup(RamMemory ram, PhysicalBus bus, RiscVCpu cpu, PFlashCfi01Device pflash0,
                PFlashCfi01Device pflash1) throws Exception {
                // Identity-map 0x0000_0000..0x3FFF_FFFF (1 GiB gigapage covering PFlash0/1) as R+W+X
                // and 0x8000_0000..0xBFFF_FFFF (1 GiB gigapage covering RAM) as R+W+X.
                ram.write64(l2TablePa + 0L * 8L, makeSv39LeafPte(0x0000_0000L, true, true, true, false));
                ram.write64(l2TablePa + 2L * 8L, makeSv39LeafPte(RAM_BASE, true, true, true, false));

                CodeWriter cw = new CodeWriter(bus, RAM_BASE);
                cw.emit32(encLui(5, (int) PFLASH1_BASE));
                cw.emit32(encLwu(10, 5, 0)); // warm Sv39 SoftMMU read -> 0x55AA_1234
                emitLoadImm32(cw, 7, 0x0090_0090);
                cw.emit32(encSw(5, 7, 0)); // arrayMode 1 -> 0 under Sv39
                cw.emit32(encLwu(11, 5, 0)); // MUST read Manufacturer ID 0x00890089 (no stale Sv39 SoftMMU!)
                emitLoadImm32(cw, 7, 0x0020_0020);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, 0x00D0_00D0);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, 0x00FF_00FF);
                cw.emit32(encSw(5, 7, 0));
                cw.emit32(encLwu(12, 5, 0)); // MUST read 0xFFFFFFFF (caches k_pflash_ff_page in Sv39 SoftMMU)
                emitLoadImm32(cw, 7, 0x0040_0040);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, 0xABCD_EF01);
                cw.emit32(encSw(5, 7, 0));
                emitLoadImm32(cw, 7, 0x00FF_00FF);
                cw.emit32(encSw(5, 7, 0));
                cw.emit32(encLwu(13, 5, 0)); // MUST read 0xABCD_EF01 (no stale k_pflash_ff_page in Sv39 SoftMMU!)
                cw.emit32(encEcall());

                cpu.reset(RAM_BASE);
                cpu.setPrivilege(RiscVCpu.PRIV_S);
                cpu.setHostSbiEnabled(true);
                cpu.getCsrs()
                    .setSatp(satpVal);
            }
        };

        int ramSize = 64 * 1024;
        BackendResult javaRes = runPureJava(ramSize, 1000, null, pf1Factory, sv39CfiSetup);
        BackendResult interpRes = runNative(ramSize, 1000, 1000, false, null, pf1Factory, sv39CfiSetup);
        BackendResult jitRes = runNative(ramSize, 1000, 1000, true, null, pf1Factory, sv39CfiSetup);

        assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, javaRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, interpRes.exitCode);
        assertEquals(NativeCpuBridge.EXIT_SBI_ECALL, jitRes.exitCode);
        assertEquals(0x55AA_1234L, javaRes.cpu.getReg(10));
        assertEquals(0x0089_0089L, javaRes.cpu.getReg(11));
        assertEquals(0xFFFF_FFFFL, javaRes.cpu.getReg(12));
        assertEquals(0xABCD_EF01L, javaRes.cpu.getReg(13));
        assertCpuParity("Sv39-CFI01-Interp", javaRes.cpu, interpRes.cpu);
        assertCpuParity("Sv39-CFI01-JIT", javaRes.cpu, jitRes.cpu);
        assertEquals("Sv39 CFI01 must only MMIO-read on ID query", 1, jitRes.mmioReads);
        assertEquals("Sv39 CFI01 must incur 0 JIT fallback steps", 0L, jitRes.jitFallbackSteps);

        // Part B: Execute real bundled EDK II RISCV_VIRT_CODE.fd reset vector (0x2000_0000 -> SecCoreNative 0x2000_03b8)
        PFlashFactory edk2CodeFactory = new PFlashFactory() {

            @Override
            public PFlashCfi01Device create() throws Exception {
                return Edk2FirmwareAssets.createCodeFlashDevice();
            }
        };
        ScenarioSetup edk2EntrySetup = new ScenarioSetup() {

            @Override
            public void setup(RamMemory ram, PhysicalBus bus, RiscVCpu cpu, PFlashCfi01Device pflash0,
                PFlashCfi01Device pflash1) {
                cpu.reset(PFLASH0_BASE);
                cpu.setPrivilege(RiscVCpu.PRIV_S);
                cpu.setHostSbiEnabled(true);
                cpu.setReg(10, 0L); // boot hartid = 0
                cpu.setReg(11, RAM_BASE + 0x03E0_0000L); // DTB pointer
            }
        };

        int edk2RamSize = 64 * 1024 * 1024; // 64 MiB (SecCoreNative temp RAM @ 0x8200_0000..0x8400_0000)
        BackendResult edk2Java = runPureJava(edk2RamSize, 25, edk2CodeFactory, null, edk2EntrySetup);
        BackendResult edk2Interp = runNative(edk2RamSize, 25, 25, false, edk2CodeFactory, null, edk2EntrySetup);
        BackendResult edk2Jit = runNative(edk2RamSize, 25, 25, true, edk2CodeFactory, null, edk2EntrySetup);

        assertEquals(NativeCpuBridge.EXIT_BUDGET, edk2Java.exitCode);
        assertEquals(NativeCpuBridge.EXIT_BUDGET, edk2Interp.exitCode);
        assertEquals(NativeCpuBridge.EXIT_BUDGET, edk2Jit.exitCode);
        assertTrue("EDK II reset vector must jump into SecCoreNative in PFlash0", edk2Java.cpu.getPc() >= PFLASH0_BASE);
        assertCpuParity("EDK2-XIP-Interp", edk2Java.cpu, edk2Interp.cpu);
        assertCpuParity("EDK2-XIP-JIT", edk2Java.cpu, edk2Jit.cpu);
        assertEquals("EDK II XIP entry must incur 0 MMIO read exits", 0, edk2Jit.mmioReads);
        assertEquals("EDK II XIP entry must incur 0 JIT fallback steps", 0L, edk2Jit.jitFallbackSteps);
    }
}
