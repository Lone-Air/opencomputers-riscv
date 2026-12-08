package com.ocriscv.cpu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

public class Rv64gcPrivilegedTest {

    private static int encodeR(int opcode, int rd, int funct3, int rs1, int rs2, int funct7) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeR4(int opcode, int rd, int funct3, int rs1, int rs2, int fmt, int rs3) {
        return (rs3 << 27) | (fmt << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeI(int opcode, int rd, int funct3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeS(int opcode, int funct3, int rs1, int rs2, int imm) {
        return (((imm >>> 5) & 0x7F) << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | ((imm & 0x1F) << 7) | opcode;
    }

    private static void writeProgram32(RamMemory ram, long startAddr, int... insns) throws TrapException {
        long addr = startAddr;
        for (int insn : insns) {
            ram.write32(addr, insn);
            addr += 4L;
        }
    }

    private static long makePte(long physAddr, long flags) {
        return ((physAddr >>> 12) << 10) | flags;
    }

    @Test
    public void testRv64fAndRv64dArithmeticNanBoxingAndConversions() throws Exception {
        RamMemory ram = new RamMemory(64 * 1024);
        RiscVCpu cpu = new RiscVCpu(ram);
        long base = ram.getBaseAddress();
        long data = base + 0x1000L;

        // Seed memory with float and double operands
        ram.write32(data, Float.floatToRawIntBits(1.5f));
        ram.write32(data + 4, Float.floatToRawIntBits(2.25f));
        ram.write32(data + 8, Float.floatToRawIntBits(-0.0f));
        ram.write32(data + 12, Float.floatToRawIntBits(+0.0f));
        ram.write64(data + 16, Double.doubleToRawLongBits(3.5));
        ram.write64(data + 24, Double.doubleToRawLongBits(2.0));
        ram.write64(data + 32, Double.doubleToRawLongBits(9.0));

        cpu.setReg(1, data);
        // Unboxed value in f20 (upper 32 bits != 0xFFFFFFFF) -> must unbox as canonical qNaN
        cpu.getFpUnit()
            .setRawReg(20, 0x0000_0000_3F80_0000L);

        writeProgram32(
            ram,
            base,
            // Load float & double
            encodeI(0x07, 1, 2, 1, 0), // flw f1, 0(x1) = 1.5f (NaN-boxed)
            encodeI(0x07, 2, 2, 1, 4), // flw f2, 4(x1) = 2.25f
            encodeI(0x07, 3, 2, 1, 8), // flw f3, 8(x1) = -0.0f
            encodeI(0x07, 4, 2, 1, 12), // flw f4, 12(x1) = +0.0f
            encodeI(0x07, 5, 3, 1, 16), // fld f5, 16(x1) = 3.5
            encodeI(0x07, 6, 3, 1, 24), // fld f6, 24(x1) = 2.0
            encodeI(0x07, 7, 3, 1, 32), // fld f7, 32(x1) = 9.0
            // Arithmetic: f8 = f1 + f2 = 3.75f; f9 = fmadd.d(f5, f6, f7) = 3.5*2 + 9 = 16.0
            encodeR(0x53, 8, 0, 1, 2, 0x00), // fadd.s f8, f1, f2
            encodeR4(0x43, 9, 0, 5, 6, 1, 7), // fmadd.d f9, f5, f6, f7
            encodeR(0x53, 10, 0, 9, 0, 0x2D), // fsqrt.d f10, f9 = 4.0
            // IEEE 754-2008 FMIN/FMAX signed-zero & NaN rules:
            encodeR(0x53, 11, 0, 4, 3, 0x14), // fmin.s f11, +0.0f, -0.0f -> -0.0f
            encodeR(0x53, 12, 1, 3, 4, 0x14), // fmax.s f12, -0.0f, +0.0f -> +0.0f
            // FMIN with unboxed f20 (treated as qNaN) and f1 (1.5f) -> must return 1.5f!
            encodeR(0x53, 13, 0, 20, 1, 0x14), // fmin.s f13, f20, f1 -> 1.5f
            // FCLASS.S on unboxed f20 -> quiet NaN (bit 9 = 0x200)
            encodeR(0x53, 10, 1, 20, 0, 0x70), // fclass.s x10, f20
            // FCVT.W.S on NaN (f20) -> Integer.MAX_VALUE (0x7FFFFFFF) + sets NV flag
            encodeR(0x53, 11, 0, 20, 0, 0x60), // fcvt.w.s x11, f20
            // FCVT.WU.D on 3.5 -> 4, and FCVT.WU.D on NaN -> -1L (sign-extended 0xFFFFFFFF)
            encodeR(0x53, 12, 0, 5, 1, 0x61), // fcvt.wu.d x12, f5 (RNE: 3.5 -> 4)
            encodeR(0x53, 13, 0, 10, 2, 0x61), // fcvt.l.d x13, f10 -> 4L
            // FMV.X.W sign-extension check on -0.0f (0x80000000 -> 0xFFFFFFFF80000000L)
            encodeR(0x53, 14, 0, 3, 0, 0x70), // fmv.x.w x14, f3
            // FSW and FSD back to memory
            encodeS(0x27, 2, 1, 8, 40), // fsw f8, 40(x1)
            encodeS(0x27, 3, 1, 10, 48) // fsd f10, 48(x1)
        );

        for (int i = 0; i < 20; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }

        // Check NaN-boxing on f1 and f8
        assertEquals(
            FpUnit.NAN_BOX_MASK,
            cpu.getFpUnit()
                .getRawReg(1) & FpUnit.NAN_BOX_MASK);
        assertEquals(
            3.75f,
            cpu.getFpUnit()
                .getFloat(8),
            0.0f);
        assertEquals(
            16.0,
            cpu.getFpUnit()
                .getDouble(9),
            0.0);
        assertEquals(
            4.0,
            cpu.getFpUnit()
                .getDouble(10),
            0.0);
        assertEquals(
            Float.floatToRawIntBits(-0.0f),
            FpUnit.unboxFloatBits(
                cpu.getFpUnit()
                    .getRawReg(11)));
        assertEquals(
            Float.floatToRawIntBits(+0.0f),
            FpUnit.unboxFloatBits(
                cpu.getFpUnit()
                    .getRawReg(12)));
        assertEquals(
            1.5f,
            cpu.getFpUnit()
                .getFloat(13),
            0.0f);

        assertEquals(1L << 9, cpu.getReg(10)); // quiet NaN
        assertEquals((long) Integer.MAX_VALUE, cpu.getReg(11));
        assertEquals(4L, cpu.getReg(12));
        assertEquals(4L, cpu.getReg(13));
        assertEquals(0xFFFF_FFFF_8000_0000L, cpu.getReg(14));
        assertEquals(Float.floatToRawIntBits(3.75f), ram.read32(data + 40));
        assertEquals(Double.doubleToRawLongBits(4.0), ram.read64(data + 48));

        // mstatus.FS must now be Dirty (3) and SD bit (63) must be set
        long mstatus = cpu.getCsrs()
            .getMstatus();
        assertEquals(CsrFile.MSTATUS_FS_DIRTY, mstatus & CsrFile.MSTATUS_FS_MASK);
        assertTrue((mstatus & CsrFile.MSTATUS_SD) != 0L);
        assertTrue(
            (cpu.getCsrs()
                .getFflags() & FpUnit.FLAG_NV) != 0);

        // Turning FS=OFF must cause FP instructions and FP CSR access to trap Illegal Instruction
        cpu.getCsrs()
            .setMstatus(mstatus & ~CsrFile.MSTATUS_FS_MASK);
        ram.write32(cpu.getPc(), encodeR(0x53, 8, 0, 1, 2, 0x00)); // fadd.s
        assertEquals(RiscVCpu.StepOutcome.UNHANDLED_TRAP, cpu.step());
        assertNotNull(cpu.getLastUnhandledTrap());
        assertEquals(
            TrapException.CAUSE_ILLEGAL_INSN,
            cpu.getLastUnhandledTrap()
                .getCauseCode());
    }

    @Test
    public void testRv64dcCompressedFpInstructions() throws Exception {
        RamMemory ram = new RamMemory(64 * 1024);
        RiscVCpu cpu = new RiscVCpu(ram);
        long base = ram.getBaseAddress();
        long sp = base + 0x2000L;
        long ptr = base + 0x3000L;

        cpu.setReg(RiscVCpu.REG_SP, sp);
        cpu.setReg(8, ptr);
        ram.write64(sp + 8, Double.doubleToRawLongBits(42.5));
        ram.write64(ptr + 16, Double.doubleToRawLongBits(-13.25));

        // 1. C.FLDSP f0, 8(sp): funct3=001, bit12=0, rd=0 (f0 valid!), uimm=8 -> bits[6:5]=1, op=10
        int cFldsp = (1 << 13) | (0 << 7) | (1 << 5) | 2;
        // 2. C.FSDSP f0, 16(sp): funct3=101, uimm=16 -> bits[12:10]=2, rs2=0, op=10
        int cFsdsp = (5 << 13) | (2 << 10) | (0 << 2) | 2;
        // 3. C.FLD f9 (rd'=1), 16(x8 rs1'=0): funct3=001, uimm=16 -> bits[12:10]=2, op=00
        int cFld = (1 << 13) | (2 << 10) | (0 << 7) | (1 << 2) | 0;
        // 4. C.FSD f9 (rs2'=1), 24(x8 rs1'=0): funct3=101, uimm=24 -> bits[12:10]=3, op=00
        int cFsd = (5 << 13) | (3 << 10) | (0 << 7) | (1 << 2) | 0;

        int[] insns = new int[] { cFldsp, cFsdsp, cFld, cFsd };
        for (int i = 0; i < insns.length; i++) {
            ram.write16(base + i * 2L, insns[i]);
        }

        for (int i = 0; i < insns.length; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }

        assertEquals(
            42.5,
            cpu.getFpUnit()
                .getDouble(0),
            0.0);
        assertEquals(Double.doubleToRawLongBits(42.5), ram.read64(sp + 16));
        assertEquals(
            -13.25,
            cpu.getFpUnit()
                .getDouble(9),
            0.0);
        assertEquals(Double.doubleToRawLongBits(-13.25), ram.read64(ptr + 24));
    }

    @Test
    public void testSv39TranslationSuperpagesPageFaultsAndSfence() throws Exception {
        // Allocate 4 MiB so we can test 2 MiB aligned megapages as well as 4 KiB pages
        RamMemory ram = new RamMemory(4 * 1024 * 1024);
        RiscVCpu cpu = new RiscVCpu(ram);
        long base = ram.getBaseAddress(); // 0x8000_0000

        // Page tables at 0x8001_0000 (L2), 0x8001_1000 (L1), 0x8001_2000 (L0)
        long ptL2 = base + 0x1_0000L;
        long ptL1 = base + 0x1_1000L;
        long ptL0 = base + 0x1_2000L;

        // Physical pages:
        // codePage0 = 0x8002_0000, codePage1 = 0x8002_1000 (for page-crossing fetch test)
        // dataPageA = 0x8002_2000, dataPageB = 0x8002_3000 (for sfence.vma remap test)
        // megaPage = 0x8020_0000 (2 MiB aligned!)
        long codePage0 = base + 0x2_0000L;
        long codePage1 = base + 0x2_1000L;
        long dataPageA = base + 0x2_2000L;
        long dataPageB = base + 0x2_3000L;
        long megaPage = base + 0x20_0000L;

        // Map VA 0x0000_0000_0000_0000 (vpn2=0):
        // L2[0] -> ptL1
        ram.write64(ptL2 + 0 * 8L, makePte(ptL1, Mmu.PTE_V));
        // L1[0] -> ptL0
        ram.write64(ptL1 + 0 * 8L, makePte(ptL0, Mmu.PTE_V));
        // L1[1] -> 2 MiB megapage at VA 0x0020_0000 -> PA 0x8020_0000 (RW, A, D)
        ram.write64(ptL1 + 1 * 8L, makePte(megaPage, Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_A | Mmu.PTE_D));

        // L0[0] (VA 0x0000) -> codePage0 (RX, A)
        ram.write64(ptL0 + 0 * 8L, makePte(codePage0, Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_X | Mmu.PTE_A));
        // L0[1] (VA 0x1000) -> codePage1 (RX, A)
        ram.write64(ptL0 + 1 * 8L, makePte(codePage1, Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_X | Mmu.PTE_A));
        // L0[2] (VA 0x2000) -> dataPageA (RW, A, D)
        ram.write64(ptL0 + 2 * 8L, makePte(dataPageA, Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_A | Mmu.PTE_D));
        // L0[3] (VA 0x3000) -> dataPageB (R-only, U=1, A=1, D=0)
        ram.write64(ptL0 + 3 * 8L, makePte(dataPageB, Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_U | Mmu.PTE_A));

        ram.write64(dataPageA + 0x10, 0x1111_2222_3333_4444L);
        ram.write64(dataPageB + 0x10, 0xAAAA_BBBB_CCCC_DDDDL);
        ram.write64(megaPage + 0x1230, 0xCAFE_BABE_DEAD_BEEFL);

        // Place a 32-bit instruction straddling page boundary VA 0x0FFE..0x1001:
        // addi x5, x0, 77
        int crossInsn = encodeI(0x13, 5, 0, 0, 77);
        ram.write16(codePage0 + 0xFFEL, crossInsn & 0xFFFF);
        ram.write16(codePage1 + 0x000L, (crossInsn >>> 16) & 0xFFFF);

        // Followed on codePage1+2 by:
        // ld x6, 0x10(x1) (reads VA 0x2010 -> dataPageA)
        // ld x7, 0x1230(x2) (reads VA 0x201230 -> 2 MiB megapage!)
        // sfence.vma
        // ld x8, 0x10(x1) (reads VA 0x2010 after PTE remap -> dataPageB!)
        int ldData = encodeI(0x03, 6, 3, 1, 0x10);
        int ldMega = encodeI(0x03, 7, 3, 2, 0x230);
        int sfence = 0x1200_0073;
        int ldRemap = encodeI(0x03, 8, 3, 1, 0x10);
        ram.write32(codePage1 + 2, ldData);
        ram.write32(codePage1 + 6, ldMega);
        ram.write32(codePage1 + 10, sfence);
        ram.write32(codePage1 + 14, ldRemap);

        // Verify satp WARL ignores unsupported Sv48 (9) and Sv57 (10) modes
        cpu.getCsrs()
            .setSatp((10L << 60) | (ptL2 >>> 12));
        assertEquals(
            0L,
            cpu.getCsrs()
                .getSatp());
        cpu.getCsrs()
            .setSatp((9L << 60) | (ptL2 >>> 12));
        assertEquals(
            0L,
            cpu.getCsrs()
                .getSatp());

        // Enable Sv39
        long satpSv39 = (((long) Mmu.SATP_MODE_SV39) << 60) | (ptL2 >>> 12);
        cpu.getCsrs()
            .setSatp(satpSv39);
        assertEquals(
            satpSv39,
            cpu.getCsrs()
                .getSatp());

        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.setPc(0x0FFEL);
        cpu.setReg(1, 0x2000L);
        cpu.setReg(2, 0x0020_1000L);

        // Step 1: page-crossing 32-bit fetch
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(77L, cpu.getReg(5));
        assertEquals(0x1002L, cpu.getPc());

        // Step 2: 4 KiB data load
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(0x1111_2222_3333_4444L, cpu.getReg(6));

        // Step 3: 2 MiB megapage load
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(0xCAFE_BABE_DEAD_BEEFL, cpu.getReg(7));

        // Remap L0[2] in RAM from dataPageA to dataPageB, then execute sfence.vma
        ram.write64(ptL0 + 2 * 8L, makePte(dataPageB, Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_A | Mmu.PTE_D));
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step()); // sfence.vma
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step()); // ld x8
        assertEquals(0xAAAA_BBBB_CCCC_DDDDL, cpu.getReg(8));

        // Direct MMU permission checks:
        // 1. Non-canonical VA must throw load page fault
        boolean threwNonCanonical = false;
        try {
            cpu.getMmu()
                .translate(0x0001_0000_0000_0000L, Mmu.AccessType.LOAD, RiscVCpu.PRIV_S, cpu.getCsrs(), cpu.getBus());
        } catch (TrapException e) {
            threwNonCanonical = (e.getCauseCode() == TrapException.CAUSE_LOAD_PAGE_FAULT);
        }
        assertTrue(threwNonCanonical);

        // 2. S-mode accessing U-page (VA 0x3010) with SUM=0 must fault; with SUM=1 must succeed!
        boolean threwSum = false;
        try {
            cpu.getMmu()
                .translate(0x3010L, Mmu.AccessType.LOAD, RiscVCpu.PRIV_S, cpu.getCsrs(), cpu.getBus());
        } catch (TrapException e) {
            threwSum = (e.getCauseCode() == TrapException.CAUSE_LOAD_PAGE_FAULT);
        }
        assertTrue(threwSum);

        cpu.getCsrs()
            .setMstatus(
                cpu.getCsrs()
                    .getMstatus() | CsrFile.MSTATUS_SUM);
        assertEquals(
            dataPageB + 0x10L,
            cpu.getMmu()
                .translate(0x3010L, Mmu.AccessType.LOAD, RiscVCpu.PRIV_S, cpu.getCsrs(), cpu.getBus()));

        // 3. Store to R-only page (VA 0x3010) must raise STORE_PAGE_FAULT
        boolean threwStoreFault = false;
        try {
            cpu.getMmu()
                .translate(0x3010L, Mmu.AccessType.STORE, RiscVCpu.PRIV_S, cpu.getCsrs(), cpu.getBus());
        } catch (TrapException e) {
            threwStoreFault = (e.getCauseCode() == TrapException.CAUSE_STORE_PAGE_FAULT);
        }
        assertTrue(threwStoreFault);
    }

    @Test
    public void testPrivilegeDelegationSretAndInterrupts() throws Exception {
        RamMemory ram = new RamMemory(64 * 1024);
        RiscVCpu cpu = new RiscVCpu(ram);
        long base = ram.getBaseAddress();

        long sCode = base + 0x0100L;
        long uCode = base + 0x0200L;
        long sTrap = base + 0x0400L;
        long mTrap = base + 0x0800L;

        // M-mode setup:
        // Delegate U-mode ECALL (cause 8) and S-timer IRQ (bit 5) to S-mode, drop to S-mode via MRET!
        cpu.getCsrs()
            .setMedeleg(1L << TrapException.CAUSE_ECALL_U);
        cpu.getCsrs()
            .setMideleg(CsrFile.MIP_STIP | CsrFile.MIP_SEIP);
        cpu.getCsrs()
            .write(CsrFile.CSR_MTVEC, mTrap, base, RiscVCpu.PRIV_M);
        cpu.getCsrs()
            .setStvec(sTrap);
        cpu.getCsrs()
            .setMepc(sCode);
        // Set MPP = PRIV_S (1)
        long mstatus = (cpu.getCsrs()
            .getMstatus() & ~CsrFile.MSTATUS_MPP_MASK) | (((long) RiscVCpu.PRIV_S) << CsrFile.MSTATUS_MPP_SHIFT);
        cpu.getCsrs()
            .setMstatus(mstatus);

        // At base: mret -> drops to S-mode at sCode
        ram.write32(base, 0x3020_0073); // mret

        // At sCode (S-mode):
        // csrw sepc, x1 (uCode)
        // sret -> drops to U-mode at uCode (SPP is 0)
        cpu.setReg(1, uCode);
        writeProgram32(
            ram,
            sCode,
            encodeI(0x73, 0, 1, 1, CsrFile.CSR_SEPC), // csrw sepc, x1
            0x1020_0073 // sret
        );

        // At uCode (U-mode):
        // ecall -> delegated to S-mode at sTrap with scause = 8!
        // addi x20, x0, 123 (resumed after SRET!)
        writeProgram32(
            ram,
            uCode,
            0x0000_0073, // ecall
            encodeI(0x13, 20, 0, 0, 123) // addi x20, x0, 123
        );

        // At sTrap (S-mode handler):
        // csrr x10, scause
        // csrr x11, sepc
        // addi x11, x11, 4
        // csrw sepc, x11
        // sret
        writeProgram32(
            ram,
            sTrap,
            encodeI(0x73, 10, 2, 0, CsrFile.CSR_SCAUSE),
            encodeI(0x73, 11, 2, 0, CsrFile.CSR_SEPC),
            encodeI(0x13, 11, 0, 11, 4),
            encodeI(0x73, 0, 1, 11, CsrFile.CSR_SEPC),
            0x1020_0073 // sret
        );

        // MRET -> S-mode
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(RiscVCpu.PRIV_S, cpu.getPrivilege());
        assertEquals(sCode, cpu.getPc());

        // csrw sepc + SRET -> U-mode
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(RiscVCpu.PRIV_U, cpu.getPrivilege());
        assertEquals(uCode, cpu.getPc());

        // U-mode ECALL -> delegated to S-mode
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(RiscVCpu.PRIV_S, cpu.getPrivilege());
        assertEquals(sTrap, cpu.getPc());

        // Run S-mode handler (5 instructions) -> returns to U-mode at uCode + 4
        for (int i = 0; i < 5; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }
        assertEquals(TrapException.CAUSE_ECALL_U, cpu.getReg(10));
        assertEquals(RiscVCpu.PRIV_U, cpu.getPrivilege());
        assertEquals(uCode + 4L, cpu.getPc());

        // Execute U-mode instruction after SRET
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(123L, cpu.getReg(20));

        // Now test vectored S-mode timer interrupt while in U-mode (even with SIE=0, U-mode takes S-interrupts!)
        long vectoredStvec = sTrap | 1L;
        cpu.getCsrs()
            .setStvec(vectoredStvec);
        cpu.getCsrs()
            .write(CsrFile.CSR_MIE, CsrFile.MIP_STIP | CsrFile.MIP_SEIP, base, RiscVCpu.PRIV_M);
        cpu.getCsrs()
            .setMipBits(CsrFile.MIP_STIP);

        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(RiscVCpu.PRIV_S, cpu.getPrivilege());
        assertEquals(
            TrapException.INTERRUPT_BIT | TrapException.IRQ_S_TIMER,
            cpu.getCsrs()
                .getScause());
        // Vectored interrupt jumps to base + 4 * causeCode (4 * 5 = 20)
        assertEquals(sTrap + 20L, cpu.getPc());

        // Now test Host SBI ECALL in S-mode
        cpu.getCsrs()
            .clearMipBits(CsrFile.MIP_STIP);
        cpu.setHostSbiEnabled(true);
        ram.write32(cpu.getPc(), 0x0000_0073); // ecall
        assertEquals(RiscVCpu.StepOutcome.SBI_ECALL, cpu.step());
        long ecallPc = cpu.getPc();
        cpu.advancePcAfterEcall();
        assertEquals(ecallPc + 4L, cpu.getPc());
    }

    @Test
    public void testNbtSaveLoadPreservesPrivilegedAndFpState() throws Exception {
        RamMemory ram = new RamMemory(64 * 1024);
        RiscVCpu cpu = new RiscVCpu(ram);
        cpu.reset(ram.getBaseAddress() + 0x200L);
        cpu.getCsrs()
            .setMisa(CsrFile.MISA_RV64GC);
        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.setHostSbiEnabled(true);
        cpu.getCsrs()
            .setStvec(0x8000_1000L);
        cpu.getCsrs()
            .setSepc(0x8000_2000L);
        cpu.getCsrs()
            .setSatp((((long) Mmu.SATP_MODE_SV39) << 60) | 0x80010L);
        cpu.getCsrs()
            .setFcsr(0x65);
        cpu.getFpUnit()
            .setDouble(0, 3.141592653589793);
        cpu.getFpUnit()
            .setFloat(15, -2.5f);

        NBTTagCompound tag = new NBTTagCompound();
        cpu.save(tag);

        RiscVCpu restored = new RiscVCpu(new RamMemory(64 * 1024));
        restored.load(tag);

        assertEquals(RiscVCpu.PRIV_S, restored.getPrivilege());
        assertTrue(restored.isHostSbiEnabled());
        assertEquals(
            CsrFile.MISA_RV64GC,
            restored.getCsrs()
                .getMisa());
        assertEquals(
            0x8000_1000L,
            restored.getCsrs()
                .getStvec());
        assertEquals(
            0x8000_2000L,
            restored.getCsrs()
                .getSepc());
        assertEquals(
            cpu.getCsrs()
                .getSatp(),
            restored.getCsrs()
                .getSatp());
        assertEquals(
            0x65,
            restored.getCsrs()
                .getFcsr());
        assertEquals(
            3.141592653589793,
            restored.getFpUnit()
                .getDouble(0),
            0.0);
        assertEquals(
            -2.5f,
            restored.getFpUnit()
                .getFloat(15),
            0.0f);
        assertFalse(restored.getLastUnhandledTrap() != null);
    }

    @Test
    public void testFmaVariantsComparisonsSignInjectTvmTsrMprvMxrAndSv39Atomics() throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        RiscVCpu cpu = new RiscVCpu(ram);
        long base = ram.getBaseAddress();

        // Test FMSUB, FNMSUB, FNMADD, FSGNJ/N/X, FEQ/FLT/FLE, FCVT.S.D/D.S
        cpu.getFpUnit()
            .setDouble(1, 3.0);
        cpu.getFpUnit()
            .setDouble(2, 4.0);
        cpu.getFpUnit()
            .setDouble(3, 2.0);
        cpu.getFpUnit()
            .setDouble(4, -5.0);

        writeProgram32(
            ram,
            base,
            encodeR4(0x47, 5, 0, 1, 2, 1, 3), // fmsub.d f5 = 3*4 - 2 = 10.0
            encodeR4(0x4B, 6, 0, 1, 2, 1, 3), // fnmsub.d f6 = -(3*4) + 2 = -10.0
            encodeR4(0x4F, 7, 0, 1, 2, 1, 3), // fnmadd.d f7 = -(3*4) - 2 = -14.0
            encodeR(0x53, 8, 0, 1, 4, 0x11), // fsgnj.d f8 = -3.0
            encodeR(0x53, 9, 1, 1, 4, 0x11), // fsgnjn.d f9 = +3.0
            encodeR(0x53, 10, 2, 4, 4, 0x11), // fsgnjx.d f10 = +5.0
            encodeR(0x53, 10, 2, 1, 9, 0x51), // feq.d x10 = (3.0 == 3.0) -> 1
            encodeR(0x53, 11, 1, 8, 1, 0x51), // flt.d x11 = (-3.0 < 3.0) -> 1
            encodeR(0x53, 12, 0, 1, 8, 0x51), // fle.d x12 = (3.0 <= -3.0) -> 0
            encodeR(0x53, 11, 0, 5, 1, 0x20), // fcvt.s.d f11 = 10.0f
            encodeR(0x53, 12, 0, 11, 0, 0x21) // fcvt.d.s f12 = 10.0
        );

        for (int i = 0; i < 11; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }
        assertEquals(
            10.0,
            cpu.getFpUnit()
                .getDouble(5),
            0.0);
        assertEquals(
            -10.0,
            cpu.getFpUnit()
                .getDouble(6),
            0.0);
        assertEquals(
            -14.0,
            cpu.getFpUnit()
                .getDouble(7),
            0.0);
        assertEquals(
            -3.0,
            cpu.getFpUnit()
                .getDouble(8),
            0.0);
        assertEquals(
            3.0,
            cpu.getFpUnit()
                .getDouble(9),
            0.0);
        assertEquals(
            5.0,
            cpu.getFpUnit()
                .getDouble(10),
            0.0);
        assertEquals(1L, cpu.getReg(10));
        assertEquals(1L, cpu.getReg(11));
        assertEquals(0L, cpu.getReg(12));
        assertEquals(
            10.0f,
            cpu.getFpUnit()
                .getFloat(11),
            0.0f);
        assertEquals(
            10.0,
            cpu.getFpUnit()
                .getDouble(12),
            0.0);

        // Test TVM/TSR/TW enforcement in S-mode
        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.getCsrs()
            .setMstatus(
                cpu.getCsrs()
                    .getMstatus() | CsrFile.MSTATUS_TVM
                    | CsrFile.MSTATUS_TSR
                    | CsrFile.MSTATUS_TW);

        long trapPc = base + 0x100L;
        ram.write32(trapPc, encodeI(0x73, 5, 2, 0, CsrFile.CSR_SATP)); // csrr satp -> TVM illegal
        cpu.setPc(trapPc);
        assertEquals(RiscVCpu.StepOutcome.UNHANDLED_TRAP, cpu.step());
        assertEquals(
            TrapException.CAUSE_ILLEGAL_INSN,
            cpu.getLastUnhandledTrap()
                .getCauseCode());

        ram.write32(trapPc, 0x1200_0073); // sfence.vma -> TVM illegal
        assertEquals(RiscVCpu.StepOutcome.UNHANDLED_TRAP, cpu.step());
        assertEquals(
            TrapException.CAUSE_ILLEGAL_INSN,
            cpu.getLastUnhandledTrap()
                .getCauseCode());

        ram.write32(trapPc, 0x1020_0073); // sret -> TSR illegal
        assertEquals(RiscVCpu.StepOutcome.UNHANDLED_TRAP, cpu.step());
        assertEquals(
            TrapException.CAUSE_ILLEGAL_INSN,
            cpu.getLastUnhandledTrap()
                .getCauseCode());

        ram.write32(trapPc, 0x1050_0073); // wfi -> TW illegal
        assertEquals(RiscVCpu.StepOutcome.UNHANDLED_TRAP, cpu.step());
        assertEquals(
            TrapException.CAUSE_ILLEGAL_INSN,
            cpu.getLastUnhandledTrap()
                .getCauseCode());

        // Test MXR (execute-only page readable only with MXR=1), MPRV (M-mode translated load),
        // cross-page unaligned load/store, and Sv39 AMOADD.D
        long ptL2 = base + 0x1_0000L;
        long ptL1 = base + 0x1_1000L;
        long ptL0 = base + 0x1_2000L;
        long page0 = base + 0x2_0000L;
        long page1 = base + 0x2_1000L;
        long xOnlyPage = base + 0x2_2000L;

        ram.write64(ptL2, makePte(ptL1, Mmu.PTE_V));
        ram.write64(ptL1, makePte(ptL0, Mmu.PTE_V));
        ram.write64(
            ptL0 + 0 * 8L,
            makePte(page0, Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_X | Mmu.PTE_A | Mmu.PTE_D));
        ram.write64(ptL0 + 1 * 8L, makePte(page1, Mmu.PTE_V | Mmu.PTE_R | Mmu.PTE_W | Mmu.PTE_A | Mmu.PTE_D));
        ram.write64(ptL0 + 2 * 8L, makePte(xOnlyPage, Mmu.PTE_V | Mmu.PTE_X | Mmu.PTE_A));

        ram.write64(xOnlyPage, 0x0123_4567_89AB_CDEFL);
        ram.write64(page0 + 0x100L, 50L);

        cpu.getCsrs()
            .setSatp((((long) Mmu.SATP_MODE_SV39) << 60) | (ptL2 >>> 12));
        cpu.flushTlb();
        cpu.getCsrs()
            .setMstatus(
                CsrFile.MSTATUS_FS_INITIAL | CsrFile.MSTATUS_UXL_64
                    | CsrFile.MSTATUS_SXL_64
                    | (((long) RiscVCpu.PRIV_S) << CsrFile.MSTATUS_MPP_SHIFT));

        // MXR=0: execute-only page (VA 0x2000) faults on LOAD
        boolean mxrFaulted = false;
        try {
            cpu.getMmu()
                .translate(0x2000L, Mmu.AccessType.LOAD, RiscVCpu.PRIV_S, cpu.getCsrs(), cpu.getBus());
        } catch (TrapException e) {
            mxrFaulted = (e.getCauseCode() == TrapException.CAUSE_LOAD_PAGE_FAULT);
        }
        assertTrue(mxrFaulted);

        // MXR=1 + MPRV=1 in M-mode (MPP=S): M-mode LD from VA 0x2000 translates through Sv39!
        cpu.setPrivilege(RiscVCpu.PRIV_M);
        cpu.getCsrs()
            .setMstatus(
                cpu.getCsrs()
                    .getMstatus() | CsrFile.MSTATUS_MXR
                    | CsrFile.MSTATUS_MPRV);
        cpu.setReg(1, 0x2000L);
        cpu.setReg(2, 0x0FFCL); // straddles page0 (0xFFC..0xFFF) and page1 (0x000..0x003)!
        cpu.setReg(3, 0x1122_3344_5566_7788L);
        cpu.setReg(4, 0x0100L);
        cpu.setReg(5, 25L);

        long mProg = base + 0x3000L;
        writeProgram32(
            ram,
            mProg,
            encodeI(0x03, 15, 3, 1, 0), // ld x15, 0(x1) -> xOnlyPage via MPRV+MXR
            encodeS(0x23, 3, 2, 3, 0), // sd x3, 0(x2) -> cross-page unaligned store!
            encodeI(0x03, 16, 3, 2, 0), // ld x16, 0(x2) -> cross-page unaligned load!
            encodeR(0x2F, 17, 3, 4, 5, 0x00 << 2) // amoadd.d x17, x5, (x4) -> translated AMO!
        );
        cpu.setPc(mProg);
        for (int i = 0; i < 4; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }

        assertEquals(0x0123_4567_89AB_CDEFL, cpu.getReg(15));
        assertEquals(0x1122_3344_5566_7788L, cpu.getReg(16));
        assertEquals(0x5566_7788, ram.read32(page0 + 0xFFCL));
        assertEquals(0x1122_3344, ram.read32(page1 + 0x000L));
        assertEquals(50L, cpu.getReg(17));
        assertEquals(75L, ram.read64(page0 + 0x100L));
    }
}
