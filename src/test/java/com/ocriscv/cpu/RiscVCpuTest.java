package com.ocriscv.cpu;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.math.BigInteger;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

public class RiscVCpuTest {

    private static int encodeR(int opcode, int rd, int funct3, int rs1, int rs2, int funct7) {
        return (funct7 << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeI(int opcode, int rd, int funct3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (funct3 << 12) | (rd << 7) | opcode;
    }

    private static int encodeS(int opcode, int funct3, int rs1, int rs2, int imm) {
        return (((imm >>> 5) & 0x7F) << 25) | (rs2 << 20) | (rs1 << 15) | (funct3 << 12) | ((imm & 0x1F) << 7) | opcode;
    }

    private static int encodeU(int opcode, int rd, int imm32) {
        return (imm32 & 0xFFFF_F000) | (rd << 7) | opcode;
    }

    private static void writeProgram32(RamMemory ram, int... insns) throws TrapException {
        long addr = ram.getBaseAddress();
        for (int insn : insns) {
            ram.write32(addr, insn);
            addr += 4;
        }
    }

    @Test
    public void testRv64iArithmeticWordAndMemory() throws Exception {
        RamMemory ram = new RamMemory(4096);
        RiscVCpu cpu = new RiscVCpu(ram);
        long base = ram.getBaseAddress();
        long dataAddr = base + 0x200;

        writeProgram32(
            ram,
            encodeI(0x13, 1, 0, 0, -1), // addi x1, x0, -1 (0xFFFFFFFFFFFFFFFF)
            encodeI(0x1B, 2, 0, 1, 2), // addiw x2, x1, 2 -> 1
            encodeU(0x37, 3, 0x8000_0000), // lui x3, 0x80000 -> 0xFFFFFFFF80000000
            encodeI(0x1B, 4, 5, 3, 1), // srliw x4, x3, 1 -> 0x40000000
            encodeI(0x1B, 5, 5, 3, 0x401), // sraiw x5, x3, 1 -> 0xFFFFFFFFC0000000
            encodeI(0x13, 6, 0, 0, 0x200), // addi x6, x0, 0x200
            encodeU(0x17, 7, 0), // auipc x7, 0 -> base + 24
            encodeI(0x13, 7, 0, 7, -24), // addi x7, x7, -24 -> base
            encodeR(0x33, 6, 0, 7, 6, 0x00), // add x6, x7, x6 -> dataAddr
            encodeS(0x23, 3, 6, 3, 0), // sd x3, 0(x6)
            encodeI(0x03, 8, 3, 6, 0), // ld x8, 0(x6)
            encodeI(0x03, 9, 6, 6, 0), // lwu x9, 0(x6) -> 0x0000000080000000
            encodeI(0x13, 0, 0, 1, 123), // addi x0, x1, 123 (must stay 0)
            0x0000_0073 // ecall
        );

        for (int i = 0; i < 13; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }
        assertEquals(RiscVCpu.StepOutcome.ECALL, cpu.step());

        assertEquals(0L, cpu.getReg(0));
        assertEquals(-1L, cpu.getReg(1));
        assertEquals(1L, cpu.getReg(2));
        assertEquals(0xFFFF_FFFF_8000_0000L, cpu.getReg(3));
        assertEquals(0x0000_0000_4000_0000L, cpu.getReg(4));
        assertEquals(0xFFFF_FFFF_C000_0000L, cpu.getReg(5));
        assertEquals(dataAddr, cpu.getReg(6));
        assertEquals(0xFFFF_FFFF_8000_0000L, cpu.getReg(8));
        assertEquals(0x0000_0000_8000_0000L, cpu.getReg(9));
    }

    @Test
    public void testRv64mMultiplyHighAndDivisionEdgeCases() throws Exception {
        long[] edgeValues = new long[] { 0L, 1L, -1L, 2L, -2L, Long.MIN_VALUE, Long.MAX_VALUE, 0x1234_5678_9ABC_DEF0L,
            0xFED0_CBA9_8765_4321L };
        BigInteger two64 = BigInteger.ONE.shiftLeft(64);
        BigInteger mask64 = two64.subtract(BigInteger.ONE);

        for (long a : edgeValues) {
            for (long b : edgeValues) {
                BigInteger sa = BigInteger.valueOf(a);
                BigInteger sb = BigInteger.valueOf(b);
                BigInteger ua = sa.and(mask64);
                BigInteger ub = sb.and(mask64);

                long expectedMulh = sa.multiply(sb)
                    .shiftRight(64)
                    .longValue();
                long expectedMulhu = ua.multiply(ub)
                    .shiftRight(64)
                    .longValue();
                long expectedMulhsu = sa.multiply(ub)
                    .shiftRight(64)
                    .longValue();

                assertEquals(expectedMulh, RiscVCpu.mulHighSigned(a, b));
                assertEquals(expectedMulhu, RiscVCpu.mulHighUnsigned(a, b));
                assertEquals(expectedMulhsu, RiscVCpu.mulHighSignedUnsigned(a, b));
            }
        }

        RamMemory ram = new RamMemory(4096);
        RiscVCpu cpu = new RiscVCpu(ram);
        cpu.setReg(1, Long.MIN_VALUE);
        cpu.setReg(2, -1L);
        cpu.setReg(3, 0L);

        writeProgram32(
            ram,
            encodeR(0x33, 10, 4, 1, 2, 0x01), // div x10, MIN, -1 -> MIN
            encodeR(0x33, 11, 6, 1, 2, 0x01), // rem x11, MIN, -1 -> 0
            encodeR(0x33, 12, 4, 1, 3, 0x01), // div x12, MIN, 0 -> -1
            encodeR(0x33, 13, 6, 1, 3, 0x01), // rem x13, MIN, 0 -> MIN
            encodeR(0x33, 14, 5, 2, 3, 0x01), // divu x14, -1, 0 -> -1
            encodeR(0x33, 15, 7, 2, 3, 0x01), // remu x15, -1, 0 -> -1
            encodeR(0x3B, 16, 4, 2, 3, 0x01) // divw x16, -1, 0 -> -1
        );

        for (int i = 0; i < 7; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }
        assertEquals(Long.MIN_VALUE, cpu.getReg(10));
        assertEquals(0L, cpu.getReg(11));
        assertEquals(-1L, cpu.getReg(12));
        assertEquals(Long.MIN_VALUE, cpu.getReg(13));
        assertEquals(-1L, cpu.getReg(14));
        assertEquals(-1L, cpu.getReg(15));
        assertEquals(-1L, cpu.getReg(16));
    }

    @Test
    public void testRv64aAtomicsLrScAndAmo() throws Exception {
        RamMemory ram = new RamMemory(4096);
        RiscVCpu cpu = new RiscVCpu(ram);
        long slot = ram.getBaseAddress() + 0x100;
        ram.write64(slot, 100L);

        cpu.setReg(1, slot);
        cpu.setReg(2, 250L);
        cpu.setReg(3, 50L);

        writeProgram32(
            ram,
            encodeR(0x2F, 10, 3, 1, 0, 0x02 << 2), // lr.d x10, (x1) -> 100
            encodeR(0x2F, 11, 3, 1, 2, 0x03 << 2), // sc.d x11, x2, (x1) -> 0 (success, mem=250)
            encodeR(0x2F, 12, 3, 1, 3, 0x03 << 2), // sc.d x12, x3, (x1) -> 1 (fail, reservation cleared)
            encodeR(0x2F, 13, 3, 1, 3, 0x00 << 2), // amoadd.d x13, x3, (x1) -> old=250, mem=300
            encodeR(0x2F, 14, 3, 1, 2, 0x10 << 2) // amomin.d x14, x2, (x1) -> old=300, mem=min(300,250)=250
        );

        for (int i = 0; i < 5; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }

        assertEquals(100L, cpu.getReg(10));
        assertEquals(0L, cpu.getReg(11));
        assertEquals(1L, cpu.getReg(12));
        assertEquals(250L, cpu.getReg(13));
        assertEquals(300L, cpu.getReg(14));
        assertEquals(250L, ram.read64(slot));
    }

    @Test
    public void testRv64cCompressedInstructions() throws Exception {
        RamMemory ram = new RamMemory(4096);
        RiscVCpu cpu = new RiscVCpu(ram);
        long base = ram.getBaseAddress();
        cpu.setReg(RiscVCpu.REG_SP, base + 0x800);

        // Build a sequence of 16-bit compressed instructions:
        // 1. c.li x10, 15 (0x453D: funct3=010, bit12=0, rd=10, imm=15, op=01)
        int cLi = (2 << 13) | (10 << 7) | (15 << 2) | 1;
        // 2. c.addi x10, 5 (0x0515: funct3=000, rd=10, imm=5, op=01)
        int cAddi = (0 << 13) | (10 << 7) | (5 << 2) | 1;
        // 3. c.mv x11, x10 (funct3=100, bit12=0, rd=11, rs2=10, op=10)
        int cMv = (4 << 13) | (11 << 7) | (10 << 2) | 2;
        // 4. c.add x11, x10 (funct3=100, bit12=1, rd=11, rs2=10, op=10) -> 40
        int cAdd = (4 << 13) | (1 << 12) | (11 << 7) | (10 << 2) | 2;
        // 5. c.sdsp x11, 8(sp) (funct3=111, uimm=8 -> bits[12:10]=1, bits[9:7]=0, rs2=11, op=10)
        int cSdsp = (7 << 13) | (1 << 10) | (11 << 2) | 2;
        // 6. c.ldsp x12, 8(sp) (funct3=011, bit12=0, rd=12, uimm=8 -> bits[6:5]=1, op=10)
        int cLdsp = (3 << 13) | (12 << 7) | (1 << 5) | 2;
        // 7. c.slli x12, 1 (funct3=000, bit12=0, rd=12, shamt=1, op=10) -> 80
        int cSlli = (0 << 13) | (12 << 7) | (1 << 2) | 2;

        int[] insns16 = new int[] { cLi, cAddi, cMv, cAdd, cSdsp, cLdsp, cSlli };
        for (int i = 0; i < insns16.length; i++) {
            ram.write16(base + i * 2L, insns16[i]);
        }

        for (int i = 0; i < insns16.length; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }

        assertEquals(base + insns16.length * 2L, cpu.getPc());
        assertEquals(20L, cpu.getReg(10));
        assertEquals(40L, cpu.getReg(11));
        assertEquals(80L, cpu.getReg(12));
        assertEquals(40L, ram.read64(base + 0x800 + 8));
    }

    @Test
    public void testZicsrAndTrapHandlerMret() throws Exception {
        RamMemory ram = new RamMemory(4096);
        RiscVCpu cpu = new RiscVCpu(ram);
        long base = ram.getBaseAddress();
        long handlerAddr = base + 0x40;

        cpu.setReg(1, handlerAddr);

        writeProgram32(
            ram,
            encodeI(0x73, 10, 2, 0, CsrFile.CSR_MISA), // csrrs x10, misa, x0
            encodeI(0x73, 0, 1, 1, CsrFile.CSR_MTVEC), // csrrw x0, mtvec, x1
            0x0010_0073, // ebreak -> jumps to handlerAddr
            encodeI(0x13, 11, 0, 0, 99) // addi x11, x0, 99 (executed after mret)
        );

        // Trap handler at base + 0x40:
        // csrr x12, mcause
        // csrr x13, mepc
        // addi x13, x13, 4
        // csrw mepc, x13
        // mret
        long h = handlerAddr;
        ram.write32(h, encodeI(0x73, 12, 2, 0, CsrFile.CSR_MCAUSE));
        ram.write32(h + 4, encodeI(0x73, 13, 2, 0, CsrFile.CSR_MEPC));
        ram.write32(h + 8, encodeI(0x13, 13, 0, 13, 4));
        ram.write32(h + 12, encodeI(0x73, 0, 1, 13, CsrFile.CSR_MEPC));
        ram.write32(h + 16, 0x3020_0073); // mret

        for (int i = 0; i < 9; i++) {
            assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        }

        assertEquals(CsrFile.MISA_RV64IMAC, cpu.getReg(10));
        assertEquals(TrapException.CAUSE_BREAKPOINT, cpu.getReg(12));
        assertEquals(99L, cpu.getReg(11));
    }

    @Test
    public void testElf64LoaderAndNbtPersistence() throws Exception {
        // Construct a minimal valid ELF64 RISC-V image with 1 PT_LOAD segment (4 bytes code + 8 bytes BSS).
        byte[] elf = new byte[128];
        elf[0] = 0x7F;
        elf[1] = 'E';
        elf[2] = 'L';
        elf[3] = 'F';
        elf[4] = 2; // ELFCLASS64
        elf[5] = 1; // ELFDATA2LSB
        elf[6] = 1; // EV_CURRENT
        // e_machine = 243 (EM_RISCV) at offset 18
        elf[18] = (byte) 243;
        elf[19] = 0;
        // e_entry = 0x80000000 at offset 24
        putU64(elf, 24, RamMemory.RAM_BASE);
        // e_phoff = 64 at offset 32
        putU64(elf, 32, 64L);
        // e_phentsize = 56 at offset 54, e_phnum = 1 at offset 56
        elf[54] = 56;
        elf[56] = 1;

        // Program header at offset 64: PT_LOAD (1), p_offset=120, p_vaddr=0x80000000, p_paddr=0x80000000,
        // p_filesz=4, p_memsz=12
        putU32(elf, 64, 1);
        putU64(elf, 64 + 8, 120L);
        putU64(elf, 64 + 16, RamMemory.RAM_BASE);
        putU64(elf, 64 + 24, RamMemory.RAM_BASE);
        putU64(elf, 64 + 32, 4L);
        putU64(elf, 64 + 40, 12L);

        // Instruction at offset 120: addi x5, x0, 42
        putU32(elf, 120, encodeI(0x13, 5, 0, 0, 42));

        RamMemory ram = new RamMemory(4096);
        ram.write64(RamMemory.RAM_BASE + 4, 0xDEAD_BEEF_CAFE_BABEL); // should be zeroed by BSS!
        long entry = ElfLoader.load(elf, ram);
        assertEquals(RamMemory.RAM_BASE, entry);
        assertEquals(0L, ram.read64(RamMemory.RAM_BASE + 4));

        RiscVCpu cpu = new RiscVCpu(ram);
        cpu.reset(entry);
        assertEquals(RiscVCpu.StepOutcome.CONTINUE, cpu.step());
        assertEquals(42L, cpu.getReg(5));

        NBTTagCompound saved = new NBTTagCompound();
        cpu.save(saved);

        RiscVCpu restored = new RiscVCpu(new RamMemory(4096));
        restored.load(saved);
        assertEquals(cpu.getPc(), restored.getPc());
        assertEquals(42L, restored.getReg(5));
        assertEquals(
            1L,
            restored.getCsrs()
                .getMinstret());
        assertNotNull(restored.getRam());
        assertTrue(
            restored.getRam()
                .read32(RamMemory.RAM_BASE) == encodeI(0x13, 5, 0, 0, 42));
    }

    private static void putU32(byte[] buf, int off, int v) {
        buf[off] = (byte) v;
        buf[off + 1] = (byte) (v >>> 8);
        buf[off + 2] = (byte) (v >>> 16);
        buf[off + 3] = (byte) (v >>> 24);
    }

    private static void putU64(byte[] buf, int off, long v) {
        for (int i = 0; i < 8; i++) {
            buf[off + i] = (byte) (v >>> (8 * i));
        }
    }
}
