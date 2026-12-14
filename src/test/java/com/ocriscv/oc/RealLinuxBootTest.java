package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.zip.GZIPOutputStream;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioBlockDevice;

import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * End-to-end integration tests booting RV64GC Supervisor+User mode Linux-protocol kernels
 * ({@code Image} and {@code Image.gz}) through {@link RiscVArchitecture}, exercising:
 * <ul>
 * <li>{@code "OCLINUX1"} EEPROM disk scanning, direct EEPROM {@code Image}, and {@code SYS_BOOT_LINUX}</li>
 * <li>FDT ({@code .dtb}) handoff in {@code a1} with {@code a0 = 0} and {@code MISA_RV64GC}</li>
 * <li>RV64D floating-point instructions, Sv39 virtual memory translation, and U-mode {@code SRET}/{@code ECALL}</li>
 * <li>16550A UART MMIO + SBI DBCN output rendered on an OpenComputers GPU via {@link OcConsoleBridge}</li>
 * <li>OpenComputers {@code key_down} signal delivery via UART RX + PLIC IRQ 10</li>
 * <li>VirtIO-Blk split-virtqueue sector reads from {@code /boot/rootfs.img}</li>
 * <li>Clean shutdown/reboot via SBI SRST and SiFive Syscon, plus NBT persistence</li>
 * </ul>
 */
public class RealLinuxBootTest {

    private static final long IMAGE_BASE = RamMemory.RAM_BASE + LinuxBootLoader.DEFAULT_TEXT_OFFSET;
    private static final long SCRATCH_BASE = RamMemory.RAM_BASE + 0x0040_0000L;
    private static final long ROOT_PT_ADDR = RamMemory.RAM_BASE + 0x0041_0000L;
    private static final long USER_CODE_PA = RamMemory.RAM_BASE + 0x0042_0000L;
    private static final long USER_CODE_VA = 0x0000_0000_4000_0000L;
    private static final long L1_PT_ADDR = RamMemory.RAM_BASE + 0x0041_1000L;
    private static final long L0_PT_ADDR = RamMemory.RAM_BASE + 0x0041_2000L;
    private static final long VQ_DESC_ADDR = RamMemory.RAM_BASE + 0x0043_0000L;
    private static final long VQ_AVAIL_ADDR = RamMemory.RAM_BASE + 0x0043_1000L;
    private static final long VQ_USED_ADDR = RamMemory.RAM_BASE + 0x0043_2000L;
    private static final long VQ_REQ_ADDR = RamMemory.RAM_BASE + 0x0043_3000L;
    private static final long VQ_BUF_ADDR = RamMemory.RAM_BASE + 0x0043_4000L;
    private static final long VQ_STATUS_ADDR = RamMemory.RAM_BASE + 0x0043_5000L;
    private static final long STATE_FLAG_ADDR = SCRATCH_BASE + 0x100L;
    private static final long KEY_CHAR_ADDR = SCRATCH_BASE + 0x108L;
    private static final long USYS_ARG_ADDR = SCRATCH_BASE + 0x110L;

    /**
     * Full end-to-end test: boots a real RV64GC Linux-protocol {@code Image} via {@code "OCLINUX1"} EEPROM,
     * checks DTB + MISA_RV64GC, executes RV64D FP, enables Sv39 MMU, prints ANSI colored output via 16550A UART
     * and SBI DBCN, executes U-mode code via SRET/ECALL, handles OC {@code key_down('K')} via PLIC IRQ 10,
     * reads a sector from VirtIO-Blk {@code /boot/rootfs.img}, and powers off via SBI SRST.
     */
    @Test
    public void testFullRv64gcLinuxImageBootUartPlicVirtioAndSbiShutdown() {
        byte[] kernelImage = buildComprehensiveLinuxImage(false);
        assertTrue(LinuxBootLoader.isLinuxImage(kernelImage));

        byte[] rootfs = new byte[4096];
        byte[] diskMagic = "VIRTIO_DISK_OK".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(diskMagic, 0, rootfs, 0, diskMagic.length);

        Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        files.put("/boot/Image", kernelImage);
        files.put("/boot/rootfs.img", rootfs);

        LinuxSimEnv env = new LinuxSimEnv(
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            files);
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());

        // Step 1: Run until the Linux kernel reaches WFI waiting for keyboard input via PLIC IRQ 10.
        ExecutionResult waitRes = runUntilSleepOrStop(arch, env, 50);
        assertTrue(
            "Expected Sleep(1) on WFI waiting for key_down, got: " + describe(waitRes),
            waitRes instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) waitRes).ticks >= 1);

        assertTrue("Architecture should be in Linux mode", arch.isLinuxMode());
        assertEquals(
            RiscVCpu.PRIV_S,
            arch.getCpu()
                .getPrivilege());
        assertEquals(
            CsrFile.MISA_RV64GCV,
            arch.getCpu()
                .getCsrs()
                .getMisa());
        assertEquals(1, arch.getVirtioBlockCount());

        // Verify ANSI UART + SBI DBCN output rendered on the OpenComputers GPU!
        String gpuBeforeKey = env.renderScreenText();
        assertTrue("Missing ANSI UART output on GPU: " + gpuBeforeKey, gpuBeforeKey.contains("RV64GC-OK"));
        assertTrue("Missing SBI DBCN output on GPU: " + gpuBeforeKey, gpuBeforeKey.contains("SBI-DBCN"));
        assertTrue("Missing U-mode ECALL marker on GPU: " + gpuBeforeKey, gpuBeforeKey.contains("UMODE-42"));
        assertTrue("GPU should have bound to screen", env.gpuBound);
        assertTrue("ANSI green color should have been applied on GPU", env.seenForegroundColors.contains(0x55FF55));

        // Step 2: Deliver OC key_down('K') -> UART RX -> PLIC IRQ 10 -> VirtIO-Blk read -> SBI SRST shutdown!
        env.pushKeyDown('K', 37);
        ExecutionResult endRes = runUntilNonSleep(arch, env, 50);
        assertTrue(
            "Expected clean Shutdown via SBI SRST, got: " + describe(endRes),
            endRes instanceof ExecutionResult.Shutdown);
        assertFalse("Expected shutdown (not reboot)", ((ExecutionResult.Shutdown) endRes).reboot);

        String finalGpuScreen = env.renderScreenText();
        assertTrue("Missing keyboard IRQ echo on GPU: " + finalGpuScreen, finalGpuScreen.contains("KEY:K"));
        assertTrue(
            "Missing VirtIO-Blk sector output on GPU: " + finalGpuScreen,
            finalGpuScreen.contains("BLK:VIRTIO_DISK_OK"));

        arch.close();
    }

    /**
     * Tests booting a gzipped {@code /boot/Image.gz} with {@code /boot/initramfs.cpio.gz} and
     * {@code /boot/cmdline.txt} via {@code "OCLINUX1"} EEPROM, verifying FDT bootargs/initrd placement
     * and clean reboot via SiFive Syscon ({@code 0x00100000} <- {@code 0x7777}).
     */
    @Test
    public void testGzippedImageInitrdCmdlineAndSysconReboot() throws Exception {
        byte[] rawImage = buildSimpleUartAndSysconImage("GZ-BOOT-OK\r\n", SysconDevice.FINISHER_RESET);
        byte[] gzImage = gzip(rawImage);
        assertTrue(LinuxBootLoader.isGzipped(gzImage));

        byte[] initrd = "MOCK_INITRAMFS_CPIO_DATA".getBytes(StandardCharsets.US_ASCII);
        byte[] cmdline = "console=ttyS0 earlycon=sbi quiet custom=1\n".getBytes(StandardCharsets.UTF_8);

        Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        files.put("/boot/Image.gz", gzImage);
        files.put("/boot/initramfs.cpio.gz", initrd);
        files.put("/boot/cmdline.txt", cmdline);

        LinuxSimEnv env = new LinuxSimEnv(
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            files);
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilNonSleep(arch, env, 50);
        assertTrue("Expected Reboot via Syscon, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
        assertTrue("Expected reboot=true", ((ExecutionResult.Shutdown) res).reboot);

        String screen = env.renderScreenText();
        assertTrue("Expected GZ-BOOT-OK on GPU screen: " + screen, screen.contains("GZ-BOOT-OK"));

        // Verify FDT placed in RAM contains our custom cmdline string and initrd properties.
        long dtbAddr = arch.getCpu()
            .getReg(RiscVCpu.REG_A1);
        byte[] dtbBytes = readFdtBytes(
            arch.getCpu()
                .getRam(),
            dtbAddr);
        String dtbAscii = new String(dtbBytes, StandardCharsets.ISO_8859_1);
        assertTrue("DTB missing custom cmdline", dtbAscii.contains("custom=1"));
        assertTrue("DTB missing linux,initrd-start", dtbAscii.contains("linux,initrd-start"));

        arch.close();
    }

    private static byte[] readFdtBytes(RamMemory ram, long dtbAddr) throws Exception {
        byte[] hdr = ram.readBytes(dtbAddr, 8);
        int magic = ((hdr[0] & 0xFF) << 24) | ((hdr[1] & 0xFF) << 16) | ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
        assertEquals("Invalid FDT magic at 0x" + Long.toHexString(dtbAddr), 0xD00DFEED, magic);
        int totalSize = ((hdr[4] & 0xFF) << 24) | ((hdr[5] & 0xFF) << 16) | ((hdr[6] & 0xFF) << 8) | (hdr[7] & 0xFF);
        int clamped = Math.max(40, Math.min(totalSize, 1024 * 1024));
        return ram.readBytes(dtbAddr, clamped);
    }

    /**
     * Tests Path A: putting a RISC-V Linux {@code Image} directly inside the EEPROM boots straight into
     * Supervisor mode without needing {@code "OCLINUX1"}.
     */
    @Test
    public void testDirectLinuxImageInEeprom() {
        byte[] directImage = buildSimpleUartAndSysconImage("DIRECT-EEPROM-LINUX\r\n", SysconDevice.FINISHER_PASS);
        LinuxSimEnv env = new LinuxSimEnv(directImage, Collections.<String, byte[]>emptyMap());
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilNonSleep(arch, env, 50);
        assertTrue("Expected Shutdown via Syscon, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
        assertFalse(((ExecutionResult.Shutdown) res).reboot);
        assertTrue(
            "Expected DIRECT-EEPROM-LINUX on screen",
            env.renderScreenText()
                .contains("DIRECT-EEPROM-LINUX"));
        arch.close();
    }

    /**
     * Regression test: an uncompressed Linux {@code Image} in EEPROM that fails RAM checks must return a
     * clear Linux boot error instead of silently falling through to M-mode raw binary execution.
     */
    @Test
    public void testDirectLinuxImageInsufficientRamReturnsError() {
        byte[] directImage = buildSimpleUartAndSysconImage("TOO-SMALL\r\n", SysconDevice.FINISHER_PASS);
        LinuxSimEnv env = new LinuxSimEnv(directImage, Collections.<String, byte[]>emptyMap());
        RiscVArchitecture arch = env.createArch(512 * 1024); // < 2 MiB text_offset
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilNonSleep(arch, env, 10);
        assertTrue("Expected Error for insufficient RAM, got: " + describe(res), res instanceof ExecutionResult.Error);
        String msg = ((ExecutionResult.Error) res).message;
        assertTrue("Expected Linux boot image error, got: " + msg, msg.contains("Linux boot image error"));
        assertFalse("Should not enter Linux mode on failed load", arch.isLinuxMode());
        arch.close();
    }

    /**
     * Tests Path C: an M-mode bootloader invokes {@code SYS_BOOT_LINUX (0x30)} to transition into S-mode Linux.
     */
    @Test
    public void testSysBootLinuxFromMModeBootloader() {
        byte[] linuxImage = buildSimpleUartAndSysconImage("SYS-BOOT-LINUX-OK\r\n", SysconDevice.FINISHER_PASS);

        // Place oc_linux_boot_req at RAM_BASE + 0x100 and linuxImage at RAM_BASE + 0x200 inside EEPROM raw binary.
        int reqOff = 0x100;
        int imgOff = 0x200;
        byte[] eeprom = new byte[imgOff + linuxImage.length];
        System.arraycopy(linuxImage, 0, eeprom, imgOff, linuxImage.length);

        Asm asm = new Asm();
        asm.li(RiscVCpu.REG_A0, RamMemory.RAM_BASE + reqOff);
        asm.li(RiscVCpu.REG_A7, SyscallNumbers.SYS_BOOT_LINUX);
        asm.ecall();
        byte[] loaderCode = asm.toBytes();
        System.arraycopy(loaderCode, 0, eeprom, 0, loaderCode.length);

        ByteBuffer req = ByteBuffer.wrap(eeprom, reqOff, 48)
            .order(ByteOrder.LITTLE_ENDIAN);
        req.putLong(RamMemory.RAM_BASE + imgOff); // kernel_ptr
        req.putLong(linuxImage.length); // kernel_len
        req.putLong(0L); // initrd_ptr
        req.putLong(0L); // initrd_len
        req.putLong(0L); // cmdline_ptr
        req.putLong(0L); // cmdline_len

        LinuxSimEnv env = new LinuxSimEnv(eeprom, Collections.<String, byte[]>emptyMap());
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilNonSleep(arch, env, 50);
        assertTrue(
            "Expected clean Shutdown after SYS_BOOT_LINUX, got: " + describe(res),
            res instanceof ExecutionResult.Shutdown);
        assertTrue(arch.isLinuxMode());
        assertTrue(
            "Expected SYS-BOOT-LINUX-OK on screen",
            env.renderScreenText()
                .contains("SYS-BOOT-LINUX-OK"));
        arch.close();
    }

    /**
     * Verifies clear error message when {@code "OCLINUX1"} EEPROM finds no Linux kernel on any disk.
     */
    @Test
    public void testOclinux1NoKernelError() {
        LinuxSimEnv env = new LinuxSimEnv(
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            Collections.<String, byte[]>emptyMap());
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilNonSleep(arch, env, 20);
        assertTrue("Expected Error when no kernel found, got: " + describe(res), res instanceof ExecutionResult.Error);
        String msg = ((ExecutionResult.Error) res).message;
        assertTrue("Unexpected error message: " + msg, msg.contains("no Linux kernel found"));
        arch.close();
    }

    /**
     * Verifies NBT save/load preserves Linux mode, S-mode CPU state, PLIC/CLINT/UART state, and console framebuffer,
     * allowing execution to resume cleanly after reload.
     */
    @Test
    public void testLinuxModeNbtSaveLoadRoundTrip() {
        byte[] kernelImage = buildComprehensiveLinuxImage(true);
        Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        files.put("/boot/Image", kernelImage);

        LinuxSimEnv env1 = new LinuxSimEnv(
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            files);
        RiscVArchitecture arch1 = env1.createArch(16 * 1024 * 1024);
        assertTrue(arch1.initialize());

        // Run until WFI waiting for key_down.
        ExecutionResult waitRes = runUntilSleepOrStop(arch1, env1, 50);
        assertTrue(
            "Expected WFI sleep before save, got: " + describe(waitRes),
            waitRes instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) waitRes).ticks >= 1);

        NBTTagCompound saved = new NBTTagCompound();
        arch1.save(saved);
        arch1.close();

        // Reload into a fresh RiscVArchitecture instance and deliver key_down('Q').
        LinuxSimEnv env2 = new LinuxSimEnv(
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            files);
        RiscVArchitecture arch2 = env2.createArch(16 * 1024 * 1024);
        arch2.load(saved);
        assertTrue("Loaded architecture must preserve linuxMode", arch2.isLinuxMode());
        assertEquals(
            RiscVCpu.PRIV_S,
            arch2.getCpu()
                .getPrivilege());
        assertTrue(
            "Restored console must contain pre-save text",
            arch2.getConsoleBridge()
                .getScreenText()
                .contains("RV64GC-OK"));

        env2.pushKeyDown('Q', 16);
        ExecutionResult endRes = runUntilNonSleep(arch2, env2, 50);
        assertTrue(
            "Expected clean Shutdown after NBT reload + key_down, got: " + describe(endRes),
            endRes instanceof ExecutionResult.Shutdown);
        assertTrue(
            "Restored GPU screen should show KEY:Q",
            env2.renderScreenText()
                .contains("KEY:Q"));
        arch2.close();
    }

    // -------------------------------------------------------------------------
    // RV64GC Linux Image Builders
    // -------------------------------------------------------------------------

    private static byte[] buildSimpleUartAndSysconImage(String message, int sysconCode) {
        Asm asm = new Asm();
        // Reserve 64-byte standard RISC-V Linux Image header; insn at +0 jumps to _start (+64).
        asm.jal(0, 64);
        while (asm.size() < 64) {
            asm.word(0);
        }

        // Write each byte of message to UART THR (0x10000000)
        asm.li(5, Uart16550Device.BASE_ADDR);
        byte[] msgBytes = message.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < msgBytes.length; i++) {
            asm.addi(6, 0, msgBytes[i] & 0xFF);
            asm.sb(5, 6, 0);
        }

        // Write sysconCode to Syscon (0x00100000)
        asm.li(7, SysconDevice.BASE_ADDR);
        asm.li(8, sysconCode);
        asm.sw(7, 8, 0);
        asm.wfi();

        return finalizeLinuxImage(asm.toBytes(), LinuxBootLoader.DEFAULT_TEXT_OFFSET);
    }

    /**
     * Builds a comprehensive RV64GC S-mode + U-mode Linux-protocol Image exercising DTB validation,
     * RV64D FP, Sv39 paging, ANSI UART MMIO, SBI DBCN, U-mode SRET/ECALL, PLIC IRQ 10 + UART RX,
     * optional VirtIO-Blk read, and SBI SRST shutdown.
     */
    private static byte[] buildComprehensiveLinuxImage(boolean skipVirtio) {
        Asm asm = new Asm();
        // Standard 64-byte Linux Image header: jump at offset 0 to _start at offset 64.
        asm.jal(0, 64);
        while (asm.size() < 64) {
            asm.word(0);
        }

        // Save DTB pointer (a1 -> s1) and check a0 == 0 & *(uint32_t*)a1 == 0xEDFE0DD0 (FDT magic BE 0xD00DFEED).
        asm.addi(9, 11, 0); // s1 = a1 (dtbAddr)
        asm.bne(10, 0, "fail");
        asm.lwu(5, 9, 0);
        asm.li(6, 0xEDFE_0DD0L);
        asm.bne(5, 6, "fail");

        // 1. RV64D Floating-point check: (double)4 + (double)2 = 6.0 -> int 6.
        asm.addi(5, 0, 4);
        asm.addi(6, 0, 2);
        asm.fcvtDW(1, 5); // f1 = 4.0
        asm.fcvtDW(2, 6); // f2 = 2.0
        asm.faddD(3, 1, 2); // f3 = 6.0
        asm.fcvtWD(7, 3); // x7 = 6
        asm.addi(8, 0, 6);
        asm.bne(7, 8, "fail");

        // 2. Write U-mode stub into USER_CODE_PA: `addi a0, zero, 42; ecall`.
        asm.li(5, USER_CODE_PA);
        asm.li(6, (42 << 20) | (10 << 7) | 0x13); // addi a0, x0, 42
        asm.sw(5, 6, 0);
        asm.li(6, 0x0000_0073L); // ecall
        asm.sw(5, 6, 4);

        // 3. Build Sv39 page tables at ROOT_PT_ADDR:
        // VPN[2]=0 (0x0000_0000..0x3FFF_FFFF): 1 GiB gigapage identity map for MMIO (V|R|W|A|D = 0xC7)
        // VPN[2]=1 (0x4000_0000): pointer to L1_PT_ADDR -> L0_PT_ADDR -> USER_CODE_PA (V|R|W|X|U|A|D = 0xDF)
        // VPN[2]=2 (0x8000_0000..0xBFFF_FFFF): 1 GiB gigapage identity map for RAM (V|R|W|X|A|D = 0xCF)
        asm.li(5, ROOT_PT_ADDR);
        // Entry 0: PA 0x0000_0000, gigapage RWAD
        asm.li(6, 0xC7L);
        asm.sd(5, 6, 0);
        // Entry 1: non-leaf pointer to L1_PT_ADDR
        asm.li(6, ((L1_PT_ADDR >>> 12) << 10) | 0x01L);
        asm.sd(5, 6, 8);
        // Entry 2: PA 0x8000_0000, gigapage RWXAD
        asm.li(6, ((0x8000_0000L >>> 12) << 10) | 0xCFL);
        asm.sd(5, 6, 16);

        // L1[0] -> L0_PT_ADDR
        asm.li(5, L1_PT_ADDR);
        asm.li(6, ((L0_PT_ADDR >>> 12) << 10) | 0x01L);
        asm.sd(5, 6, 0);

        // L0[0] -> USER_CODE_PA with V|R|W|X|U|A|D (0xDF)
        asm.li(5, L0_PT_ADDR);
        asm.li(6, ((USER_CODE_PA >>> 12) << 10) | 0xDFL);
        asm.sd(5, 6, 0);

        // Enable Sv39 MMU: satp = (8 << 60) | (ROOT_PT_ADDR >> 12), followed by SFENCE.VMA.
        asm.li(5, (8L << 60) | (ROOT_PT_ADDR >>> 12));
        asm.csrrw(0, CsrFile.CSR_SATP, 5);
        asm.sfenceVma();

        // Enable sstatus.SUM (bit 18) briefly to verify reading through Sv39 VA USER_CODE_VA works!
        asm.li(5, CsrFile.MSTATUS_SUM);
        asm.csrrs(0, CsrFile.CSR_SSTATUS, 5);
        asm.li(6, USER_CODE_VA);
        asm.lw(7, 6, 0);
        asm.li(8, (42 << 20) | (10 << 7) | 0x13);
        asm.bne(7, 8, "fail");

        // 4. Emit ANSI green colored text via 16550A UART MMIO (0x10000000).
        asm.emitUartPrint("\u001b[1;32mRV64GC-OK\u001b[0m\r\n");

        // 5. Emit "SBI-DBCN\r\n" via SBI DBCN (eid=0x4442434E, fid=0, a0=len, a1=physAddr, a2=0).
        byte[] dbcnStr = "SBI-DBCN\r\n".getBytes(StandardCharsets.US_ASCII);
        asm.li(5, SCRATCH_BASE);
        for (int i = 0; i < dbcnStr.length; i++) {
            asm.addi(6, 0, dbcnStr[i] & 0xFF);
            asm.sb(5, 6, i);
        }
        asm.li(10, dbcnStr.length);
        asm.li(11, SCRATCH_BASE);
        asm.addi(12, 0, 0);
        asm.addi(16, 0, 0); // fid = 0
        asm.li(17, SbiHandler.EID_DBCN);
        asm.ecall();

        // 6. Install S-mode trap handler in stvec.
        asm.la(5, "trap_handler");
        asm.csrrw(0, CsrFile.CSR_STVEC, 5);

        // 7. Transition to U-mode (sepc = USER_CODE_VA, clear sstatus.SPP, execute SRET).
        asm.li(5, USER_CODE_VA);
        asm.csrrw(0, CsrFile.CSR_SEPC, 5);
        asm.li(5, CsrFile.MSTATUS_SPP);
        asm.csrrc(0, CsrFile.CSR_SSTATUS, 5);
        // Save return address in sscratch so trap_handler returns to `after_umode` on U-mode ECALL!
        asm.la(5, "after_umode");
        asm.csrrw(0, CsrFile.CSR_SSCRATCH, 5);
        asm.sret();

        asm.label("after_umode");
        // Verify U-mode ECALL passed a0=42 into USYS_ARG_ADDR.
        asm.li(5, USYS_ARG_ADDR);
        asm.ld(6, 5, 0);
        asm.addi(7, 0, 42);
        asm.bne(6, 7, "fail");
        asm.emitUartPrint("UMODE-42\r\n");

        // 8. Configure PLIC (IRQ 10 priority=1, S-mode ctx1 enable bit 10, threshold=0) & UART IER=1.
        asm.li(5, PlicDevice.BASE_ADDR);
        asm.addi(6, 0, 1);
        asm.sw(5, 6, Uart16550Device.IRQ_NUM * 4); // priority[10] = 1
        asm.li(5, PlicDevice.BASE_ADDR + PlicDevice.ENABLE_CTX1_OFFSET);
        asm.li(6, 1L << Uart16550Device.IRQ_NUM);
        asm.sw(5, 6, 0); // enable IRQ 10 for S-mode context 1
        asm.li(5, PlicDevice.BASE_ADDR + PlicDevice.THRESHOLD_CTX1_OFFSET);
        asm.sw(5, 0, 0); // threshold = 0

        asm.li(5, Uart16550Device.BASE_ADDR);
        asm.addi(6, 0, Uart16550Device.IER_RX_AVAILABLE);
        asm.sb(5, 6, Uart16550Device.REG_IER_DLM);

        // Enable sie.SEIE (1 << 9) and sstatus.SIE (1 << 1).
        asm.li(5, CsrFile.MIP_SEIP);
        asm.csrrs(0, CsrFile.CSR_SIE, 5);
        asm.li(5, CsrFile.MSTATUS_SIE);
        asm.csrrs(0, CsrFile.CSR_SSTATUS, 5);

        // Wait in WFI loop until trap_handler receives a key and sets STATE_FLAG_ADDR = 1.
        asm.label("wait_key");
        asm.li(5, STATE_FLAG_ADDR);
        asm.ld(6, 5, 0);
        asm.bne(6, 0, "got_key");
        asm.wfi();
        asm.jal(0, "wait_key");

        asm.label("got_key");
        // Print "KEY:<ch>\r\n"
        asm.emitUartPrint("KEY:");
        asm.li(5, KEY_CHAR_ADDR);
        asm.lbu(6, 5, 0);
        asm.li(5, Uart16550Device.BASE_ADDR);
        asm.sb(5, 6, 0);
        asm.emitUartPrint("\r\n");

        // 9. Optionally read sector 0 from VirtIO-Blk (0x10001000) and print "BLK:<14 chars>\r\n".
        if (!skipVirtio) {
            asm.li(5, VirtioBlockDevice.BASE_ADDR);
            // Status: ACKNOWLEDGE|DRIVER|FEATURES_OK|DRIVER_OK = 0x0F
            asm.addi(6, 0, 0x0F);
            asm.sw(5, 6, (int) VirtioBlockDevice.REG_STATUS);
            // Queue 0, size 8
            asm.sw(5, 0, (int) VirtioBlockDevice.REG_QUEUE_SEL);
            asm.addi(6, 0, 8);
            asm.sw(5, 6, (int) VirtioBlockDevice.REG_QUEUE_NUM);
            // Desc / Driver(Avail) / Device(Used) addresses
            asm.li(6, VQ_DESC_ADDR);
            asm.sw(5, 6, (int) VirtioBlockDevice.REG_QUEUE_DESC_LOW);
            asm.sw(5, 0, (int) VirtioBlockDevice.REG_QUEUE_DESC_HIGH);
            asm.li(6, VQ_AVAIL_ADDR);
            asm.sw(5, 6, (int) VirtioBlockDevice.REG_QUEUE_DRIVER_LOW);
            asm.sw(5, 0, (int) VirtioBlockDevice.REG_QUEUE_DRIVER_HIGH);
            asm.li(6, VQ_USED_ADDR);
            asm.sw(5, 6, (int) VirtioBlockDevice.REG_QUEUE_DEVICE_LOW);
            asm.sw(5, 0, (int) VirtioBlockDevice.REG_QUEUE_DEVICE_HIGH);
            // QueueReady = 1
            asm.addi(6, 0, 1);
            asm.sw(5, 6, (int) VirtioBlockDevice.REG_QUEUE_READY);

            // Request header at VQ_REQ_ADDR: type=0 (IN), reserved=0, sector=0 (16 bytes zeroed)
            asm.li(7, VQ_REQ_ADDR);
            asm.sd(7, 0, 0);
            asm.sd(7, 0, 8);

            // Descriptor 0: req header (16B, NEXT -> 1)
            asm.li(7, VQ_DESC_ADDR);
            asm.li(8, VQ_REQ_ADDR);
            asm.sd(7, 8, 0);
            asm.addi(8, 0, 16);
            asm.sw(7, 8, 8);
            asm.addi(8, 0, VirtioBlockDevice.VRING_DESC_F_NEXT);
            asm.sh(7, 8, 12);
            asm.addi(8, 0, 1);
            asm.sh(7, 8, 14);

            // Descriptor 1: 512B buffer (NEXT|WRITE -> 2)
            asm.li(8, VQ_BUF_ADDR);
            asm.sd(7, 8, 16);
            asm.addi(8, 0, 512);
            asm.sw(7, 8, 24);
            asm.addi(8, 0, VirtioBlockDevice.VRING_DESC_F_NEXT | VirtioBlockDevice.VRING_DESC_F_WRITE);
            asm.sh(7, 8, 28);
            asm.addi(8, 0, 2);
            asm.sh(7, 8, 30);

            // Descriptor 2: 1B status (WRITE)
            asm.li(8, VQ_STATUS_ADDR);
            asm.sd(7, 8, 32);
            asm.addi(8, 0, 1);
            asm.sw(7, 8, 40);
            asm.addi(8, 0, VirtioBlockDevice.VRING_DESC_F_WRITE);
            asm.sh(7, 8, 44);
            asm.sh(7, 0, 46);

            // Pre-fill status byte with 0xFF so we confirm VirtIO overwrites with 0 (OK)
            asm.li(7, VQ_STATUS_ADDR);
            asm.addi(8, 0, 0xFF);
            asm.sb(7, 8, 0);

            // Avail ring: flags=0, idx=1, ring[0]=0
            asm.li(7, VQ_AVAIL_ADDR);
            asm.sh(7, 0, 0);
            asm.addi(8, 0, 1);
            asm.sh(7, 8, 2);
            asm.sh(7, 0, 4);

            // Notify queue 0 -> synchronous read!
            asm.sw(5, 0, (int) VirtioBlockDevice.REG_QUEUE_NOTIFY);

            // Verify status == 0
            asm.li(7, VQ_STATUS_ADDR);
            asm.lbu(8, 7, 0);
            asm.bne(8, 0, "fail");

            // Print "BLK:" + first 14 bytes of VQ_BUF_ADDR + "\r\n"
            asm.emitUartPrint("BLK:");
            asm.li(7, VQ_BUF_ADDR);
            asm.li(5, Uart16550Device.BASE_ADDR);
            for (int i = 0; i < 14; i++) {
                asm.lbu(8, 7, i);
                asm.sb(5, 8, 0);
            }
            asm.emitUartPrint("\r\n");
        }

        // 10. Clean shutdown via SBI SRST (eid=0x53525354, fid=0, a0=0 SHUTDOWN, a1=0).
        asm.addi(10, 0, 0);
        asm.addi(11, 0, 0);
        asm.addi(16, 0, 0);
        asm.li(17, SbiHandler.EID_SRST);
        asm.ecall();
        asm.wfi();

        // Fail handler: print "FAIL\r\n" and trigger illegal instruction so test fails loudly!
        asm.label("fail");
        asm.emitUartPrint("FAIL\r\n");
        asm.word(0x0000_0000);

        // S-mode Trap Handler (Direct mode):
        // - scause == 8 (ECALL from U-mode): store a0 -> USYS_ARG_ADDR, set sepc = sscratch, SPP = 1, sret
        // - scause == (1<<63)|9 (S-mode external IRQ): claim PLIC ctx1, read UART RBR, store KEY_CHAR_ADDR,
        // set STATE_FLAG_ADDR = 1, complete PLIC ctx1, sret
        asm.label("trap_handler");
        asm.csrrs(28, CsrFile.CSR_SCAUSE, 0); // t3 = scause
        asm.addi(29, 0, 8);
        asm.beq(28, 29, "handle_umode_ecall");

        // External interrupt path: claim PLIC context 1 (0x0C201004)
        asm.li(28, PlicDevice.BASE_ADDR + PlicDevice.CLAIM_CTX1_OFFSET);
        asm.lw(29, 28, 0); // t4 = claimed IRQ
        asm.li(30, Uart16550Device.BASE_ADDR);
        asm.lbu(31, 30, 0); // t6 = UART RBR byte
        asm.li(30, KEY_CHAR_ADDR);
        asm.sb(30, 31, 0);
        asm.li(30, STATE_FLAG_ADDR);
        asm.addi(31, 0, 1);
        asm.sd(30, 31, 0);
        // Complete PLIC IRQ
        asm.sw(28, 29, 0);
        asm.sret();

        asm.label("handle_umode_ecall");
        asm.li(28, USYS_ARG_ADDR);
        asm.sd(28, 10, 0); // store U-mode a0
        asm.csrrs(28, CsrFile.CSR_SSCRATCH, 0);
        asm.csrrw(0, CsrFile.CSR_SEPC, 28);
        asm.li(28, CsrFile.MSTATUS_SPP);
        asm.csrrs(0, CsrFile.CSR_SSTATUS, 28);
        asm.sret();

        return finalizeLinuxImage(asm.toBytes(), LinuxBootLoader.DEFAULT_TEXT_OFFSET);
    }

    private static byte[] finalizeLinuxImage(byte[] raw, long textOffset) {
        int len = Math.max(64, raw.length);
        byte[] img = Arrays.copyOf(raw, len);
        ByteBuffer bb = ByteBuffer.wrap(img)
            .order(ByteOrder.LITTLE_ENDIAN);
        bb.putLong(0x08, textOffset);
        bb.putLong(0x10, (long) len + 4096L);
        // Magic1 "RISCV\0\0\0" at 0x30 and Magic2 "RSC\x05" at 0x38
        img[0x30] = 'R';
        img[0x31] = 'I';
        img[0x32] = 'S';
        img[0x33] = 'C';
        img[0x34] = 'V';
        img[0x35] = 0;
        img[0x36] = 0;
        img[0x37] = 0;
        img[0x38] = 'R';
        img[0x39] = 'S';
        img[0x3A] = 'C';
        img[0x3B] = 0x05;
        return img;
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(raw);
        }
        return baos.toByteArray();
    }

    // -------------------------------------------------------------------------
    // Minimal RV64GC Two-Pass Assembler Helper for Unit Tests
    // -------------------------------------------------------------------------

    private static final class Asm {

        private final List<Integer> words = new ArrayList<Integer>();
        private final Map<String, Integer> labels = new HashMap<String, Integer>();
        private final List<Fixup> fixups = new ArrayList<Fixup>();

        private enum FixupKind {
            JAL,
            BEQ,
            BNE,
            LA
        }

        private static final class Fixup {

            final int wordIndex;
            final FixupKind kind;
            final String label;
            final int rdOrRs1;
            final int rs2;

            Fixup(int wordIndex, FixupKind kind, String label, int rdOrRs1, int rs2) {
                this.wordIndex = wordIndex;
                this.kind = kind;
                this.label = label;
                this.rdOrRs1 = rdOrRs1;
                this.rs2 = rs2;
            }
        }

        Asm() {}

        int size() {
            return words.size() * 4;
        }

        void label(String name) {
            labels.put(name, Integer.valueOf(words.size() * 4));
        }

        void word(int insn) {
            words.add(Integer.valueOf(insn));
        }

        void addi(int rd, int rs1, int imm) {
            word(((imm & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x13);
        }

        void ori(int rd, int rs1, int imm) {
            word(((imm & 0xFFF) << 20) | (rs1 << 15) | (6 << 12) | (rd << 7) | 0x13);
        }

        void slli(int rd, int rs1, int shamt) {
            word(((shamt & 0x3F) << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x13);
        }

        void lui(int rd, int upper20) {
            word((upper20 & 0xFFFF_F000) | (rd << 7) | 0x37);
        }

        void li(int rd, long value) {
            if (value >= -2048L && value <= 2047L) {
                addi(rd, 0, (int) value);
                return;
            }
            if (value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE) {
                int v32 = (int) value;
                int lo = (v32 << 20) >> 20;
                int hi = (v32 - lo) & 0xFFFF_F000;
                lui(rd, hi);
                if (lo != 0) {
                    addi(rd, rd, lo);
                }
                return;
            }
            // Build full 64-bit constant cleanly via 11-bit chunks from MSB down.
            long top = value >>> 32;
            int topLo = (int) ((top << 52) >> 52);
            int topHi = (int) (((top - topLo) & 0xFFFF_F000L));
            lui(rd, topHi);
            if (topLo != 0) {
                addi(rd, rd, topLo);
            }
            slli(rd, rd, 11);
            ori(rd, rd, (int) ((value >>> 21) & 0x7FFL));
            slli(rd, rd, 11);
            ori(rd, rd, (int) ((value >>> 10) & 0x7FFL));
            slli(rd, rd, 10);
            ori(rd, rd, (int) (value & 0x3FFL));
        }

        void la(int rd, String label) {
            int idx = words.size();
            fixups.add(new Fixup(idx, FixupKind.LA, label, rd, 0));
            word(0);
            word(0);
        }

        void jal(int rd, int byteOffset) {
            word(encodeJ(rd, byteOffset));
        }

        void jal(int rd, String label) {
            fixups.add(new Fixup(words.size(), FixupKind.JAL, label, rd, 0));
            word(0);
        }

        void beq(int rs1, int rs2, String label) {
            fixups.add(new Fixup(words.size(), FixupKind.BEQ, label, rs1, rs2));
            word(0);
        }

        void bne(int rs1, int rs2, String label) {
            fixups.add(new Fixup(words.size(), FixupKind.BNE, label, rs1, rs2));
            word(0);
        }

        void lbu(int rd, int rs1, int imm) {
            word(((imm & 0xFFF) << 20) | (rs1 << 15) | (4 << 12) | (rd << 7) | 0x03);
        }

        void lw(int rd, int rs1, int imm) {
            word(((imm & 0xFFF) << 20) | (rs1 << 15) | (2 << 12) | (rd << 7) | 0x03);
        }

        void lwu(int rd, int rs1, int imm) {
            word(((imm & 0xFFF) << 20) | (rs1 << 15) | (6 << 12) | (rd << 7) | 0x03);
        }

        void ld(int rd, int rs1, int imm) {
            word(((imm & 0xFFF) << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x03);
        }

        void sb(int rs1, int rs2, int imm) {
            word(encodeS(0, rs1, rs2, imm));
        }

        void sh(int rs1, int rs2, int imm) {
            word(encodeS(1, rs1, rs2, imm));
        }

        void sw(int rs1, int rs2, int imm) {
            word(encodeS(2, rs1, rs2, imm));
        }

        void sd(int rs1, int rs2, int imm) {
            word(encodeS(3, rs1, rs2, imm));
        }

        void csrrw(int rd, int csr, int rs1) {
            word(((csr & 0xFFF) << 20) | (rs1 << 15) | (1 << 12) | (rd << 7) | 0x73);
        }

        void csrrs(int rd, int csr, int rs1) {
            word(((csr & 0xFFF) << 20) | (rs1 << 15) | (2 << 12) | (rd << 7) | 0x73);
        }

        void csrrc(int rd, int csr, int rs1) {
            word(((csr & 0xFFF) << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x73);
        }

        void ecall() {
            word(0x0000_0073);
        }

        void sret() {
            word(0x1020_0073);
        }

        void wfi() {
            word(0x1050_0073);
        }

        void sfenceVma() {
            word(0x1200_0073);
        }

        void fcvtDW(int fd, int rs1) {
            word((0x69 << 25) | (0 << 20) | (rs1 << 15) | (0 << 12) | (fd << 7) | 0x53);
        }

        void faddD(int fd, int fs1, int fs2) {
            word((0x01 << 25) | (fs2 << 20) | (fs1 << 15) | (0 << 12) | (fd << 7) | 0x53);
        }

        void fcvtWD(int rd, int fs1) {
            word((0x61 << 25) | (0 << 20) | (fs1 << 15) | (1 << 12) | (rd << 7) | 0x53);
        }

        void emitUartPrint(String text) {
            li(5, Uart16550Device.BASE_ADDR);
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            for (int i = 0; i < bytes.length; i++) {
                addi(6, 0, bytes[i] & 0xFF);
                sb(5, 6, 0);
            }
        }

        byte[] toBytes() {
            for (int i = 0; i < fixups.size(); i++) {
                Fixup f = fixups.get(i);
                Integer targetOff = labels.get(f.label);
                assertNotNull("Undefined label: " + f.label, targetOff);
                int pcOff = f.wordIndex * 4;
                int rel = targetOff.intValue() - pcOff;
                if (f.kind == FixupKind.JAL) {
                    words.set(f.wordIndex, Integer.valueOf(encodeJ(f.rdOrRs1, rel)));
                } else if (f.kind == FixupKind.BEQ) {
                    words.set(f.wordIndex, Integer.valueOf(encodeB(0, f.rdOrRs1, f.rs2, rel)));
                } else if (f.kind == FixupKind.BNE) {
                    words.set(f.wordIndex, Integer.valueOf(encodeB(1, f.rdOrRs1, f.rs2, rel)));
                } else if (f.kind == FixupKind.LA) {
                    int lo = (rel << 20) >> 20;
                    int hi = (rel - lo) & 0xFFFF_F000;
                    words.set(f.wordIndex, Integer.valueOf(hi | (f.rdOrRs1 << 7) | 0x17)); // AUIPC
                    words.set(
                        f.wordIndex + 1,
                        Integer.valueOf(((lo & 0xFFF) << 20) | (f.rdOrRs1 << 15) | (f.rdOrRs1 << 7) | 0x13)); // ADDI
                }
            }
            byte[] out = new byte[words.size() * 4];
            for (int i = 0; i < words.size(); i++) {
                int w = words.get(i)
                    .intValue();
                out[i * 4] = (byte) w;
                out[i * 4 + 1] = (byte) (w >>> 8);
                out[i * 4 + 2] = (byte) (w >>> 16);
                out[i * 4 + 3] = (byte) (w >>> 24);
            }
            return out;
        }

        private static int encodeS(int funct3, int rs1, int rs2, int imm) {
            return (((imm >>> 5) & 0x7F) << 25) | (rs2 << 20)
                | (rs1 << 15)
                | (funct3 << 12)
                | ((imm & 0x1F) << 7)
                | 0x23;
        }

        private static int encodeB(int funct3, int rs1, int rs2, int rel) {
            int b12 = (rel >>> 12) & 1;
            int b11 = (rel >>> 11) & 1;
            int b10_5 = (rel >>> 5) & 0x3F;
            int b4_1 = (rel >>> 1) & 0xF;
            return (b12 << 31) | (b10_5 << 25)
                | (rs2 << 20)
                | (rs1 << 15)
                | (funct3 << 12)
                | (b4_1 << 8)
                | (b11 << 7)
                | 0x63;
        }

        private static int encodeJ(int rd, int rel) {
            int b20 = (rel >>> 20) & 1;
            int b10_1 = (rel >>> 1) & 0x3FF;
            int b11 = (rel >>> 11) & 1;
            int b19_12 = (rel >>> 12) & 0xFF;
            return (b20 << 31) | (b10_1 << 21) | (b11 << 20) | (b19_12 << 12) | (rd << 7) | 0x6F;
        }
    }

    // -------------------------------------------------------------------------
    // Execution Helpers & Mock OpenComputers Environment
    // -------------------------------------------------------------------------

    private static ExecutionResult runUntilSleepOrStop(RiscVArchitecture arch, LinuxSimEnv env, int maxSteps) {
        boolean syncReturn = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            syncReturn = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else if (res instanceof ExecutionResult.Sleep) {
                env.worldTime++;
                if (((ExecutionResult.Sleep) res).ticks > 0) {
                    return res;
                }
            } else {
                return res;
            }
        }
        return new ExecutionResult.Error("exceeded maxSteps waiting for Sleep/Stop");
    }

    private static ExecutionResult runUntilNonSleep(RiscVArchitecture arch, LinuxSimEnv env, int maxSteps) {
        boolean syncReturn = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            syncReturn = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else if (res instanceof ExecutionResult.Sleep) {
                env.worldTime++;
            } else {
                return res;
            }
        }
        return new ExecutionResult.Error("exceeded maxSteps waiting for Shutdown/Error");
    }

    private static String describe(ExecutionResult res) {
        if (res instanceof ExecutionResult.Error) {
            return "Error(" + ((ExecutionResult.Error) res).message + ")";
        }
        if (res instanceof ExecutionResult.Sleep) {
            return "Sleep(" + ((ExecutionResult.Sleep) res).ticks + ")";
        }
        if (res instanceof ExecutionResult.Shutdown) {
            return "Shutdown(reboot=" + ((ExecutionResult.Shutdown) res).reboot + ")";
        }
        return String.valueOf(res);
    }

    private static final class OpenFileHandle {

        final byte[] data;
        int offset;

        OpenFileHandle(byte[] data) {
            this.data = data;
        }
    }

    private static final class LinuxSimEnv {

        final byte[] eepromBytes;
        final Map<String, byte[]> files;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Component> compNodes = new HashMap<String, Component>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();
        final Map<Integer, OpenFileHandle> openHandles = new HashMap<Integer, OpenFileHandle>();
        final char[][] screenGrid = new char[25][80];
        final List<Integer> seenForegroundColors = new ArrayList<Integer>();

        int nextHandle = 1;
        long worldTime = 100L;
        boolean gpuBound;
        final Machine machine;

        LinuxSimEnv(byte[] eepromBytes, Map<String, byte[]> files) {
            this.eepromBytes = eepromBytes;
            this.files = files;
            for (int y = 0; y < screenGrid.length; y++) {
                Arrays.fill(screenGrid[y], ' ');
            }

            components.put("eeprom-1", "eeprom");
            components.put("gpu-1", "gpu");
            components.put("screen-1", "screen");
            components.put("fs-linux", "filesystem");

            Environment emptyEnv = (Environment) Proxy.newProxyInstance(
                Environment.class.getClassLoader(),
                new Class<?>[] { Environment.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        return null;
                    }
                });

            compNodes.put("gpu-1", makeComponent("gpu-1", emptyEnv));
            compNodes.put("screen-1", makeComponent("screen-1", emptyEnv));
            compNodes.put("fs-linux", makeComponent("fs-linux", emptyEnv));

            final Network network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args[0] instanceof String) {
                            return compNodes.get(args[0]);
                        }
                        return null;
                    }
                });

            final Node selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("network".equals(method.getName())) return network;
                        if ("address".equals(method.getName())) return "computer-linux-1";
                        return null;
                    }
                });

            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) return Collections.<ItemStack>emptyList();
                        if ("componentSlot".equals(method.getName())) return Integer.valueOf(0);
                        return null;
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return selfNode;
                        if ("components".equals(n)) return components;
                        if ("upTime".equals(n)) return Double.valueOf(worldTime / 20.0);
                        if ("worldTime".equals(n)) return Long.valueOf(worldTime);
                        if ("tmpAddress".equals(n)) return null;
                        if ("popSignal".equals(n)) return signals.poll();
                        if ("beep".equals(n)) return null;
                        if ("methods".equals(n)) return Collections.<String, Callback>emptyMap();
                        if ("invoke".equals(n) && args.length == 3 && args[0] instanceof String) {
                            return invokeComponent((String) args[0], (String) args[1], (Object[]) args[2]);
                        }
                        return null;
                    }
                });
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }

        void pushKeyDown(final int charCode, final int keyCode) {
            signals.add(new Signal() {

                @Override
                public String name() {
                    return "key_down";
                }

                @Override
                public Object[] args() {
                    return new Object[] { "kb-1", Integer.valueOf(charCode), Integer.valueOf(keyCode), "Tester" };
                }
            });
        }

        String renderScreenText() {
            StringBuilder sb = new StringBuilder();
            for (int y = 0; y < screenGrid.length; y++) {
                if (y > 0) {
                    sb.append('\n');
                }
                sb.append(screenGrid[y]);
            }
            return sb.toString();
        }

        private Object[] invokeComponent(String addr, String method, Object[] args) {
            if ("eeprom-1".equals(addr)) {
                if ("get".equals(method)) {
                    return new Object[] { eepromBytes };
                }
                if ("getData".equals(method)) {
                    return new Object[] { new byte[0] };
                }
            }
            if ("gpu-1".equals(addr)) {
                if ("bind".equals(method)) {
                    gpuBound = true;
                    return new Object[] { Boolean.TRUE };
                }
                if ("getResolution".equals(method)) {
                    return new Object[] { Integer.valueOf(80), Integer.valueOf(25) };
                }
                if ("setForeground".equals(method) && args.length >= 1 && args[0] instanceof Number) {
                    seenForegroundColors.add(Integer.valueOf(((Number) args[0]).intValue()));
                    return new Object[] { Integer.valueOf(0xFFFFFF) };
                }
                if ("setBackground".equals(method)) {
                    return new Object[] { Integer.valueOf(0x000000) };
                }
                if ("set".equals(method) && args.length >= 3) {
                    int x = ((Number) args[0]).intValue() - 1;
                    int y = ((Number) args[1]).intValue() - 1;
                    String text = String.valueOf(args[2]);
                    if (y >= 0 && y < screenGrid.length) {
                        for (int i = 0; i < text.length() && (x + i) < screenGrid[y].length; i++) {
                            if (x + i >= 0) {
                                screenGrid[y][x + i] = text.charAt(i);
                            }
                        }
                    }
                    return new Object[] { Boolean.TRUE };
                }
            }
            if ("fs-linux".equals(addr)) {
                if ("exists".equals(method)) {
                    String path = String.valueOf(args[0]);
                    return new Object[] { Boolean.valueOf(files.containsKey(path)) };
                }
                if ("open".equals(method)) {
                    String path = String.valueOf(args[0]);
                    byte[] data = files.get(path);
                    if (data == null) {
                        return new Object[] { null, "file not found" };
                    }
                    int id = nextHandle++;
                    openHandles.put(Integer.valueOf(id), new OpenFileHandle(data));
                    return new Object[] { Integer.valueOf(id) };
                }
                if ("read".equals(method)) {
                    int id = ((Number) args[0]).intValue();
                    int count = ((Number) args[1]).intValue();
                    OpenFileHandle h = openHandles.get(Integer.valueOf(id));
                    if (h == null || h.offset >= h.data.length) {
                        return new Object[] { null };
                    }
                    int end = Math.min(h.data.length, h.offset + count);
                    byte[] chunk = Arrays.copyOfRange(h.data, h.offset, end);
                    h.offset = end;
                    return new Object[] { chunk };
                }
                if ("close".equals(method)) {
                    int id = ((Number) args[0]).intValue();
                    openHandles.remove(Integer.valueOf(id));
                    return new Object[0];
                }
            }
            return new Object[0];
        }

        private static Component makeComponent(final String addr, final Environment host) {
            return (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("host".equals(method.getName())) return host;
                        if ("canBeSeenFrom".equals(method.getName())) return Boolean.TRUE;
                        if ("address".equals(method.getName())) return addr;
                        return null;
                    }
                });
        }
    }
}
