package com.ocriscv.oc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import net.minecraft.item.ItemStack;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.optical.Iso9660FileSystem;
import com.ocriscv.optical.ReadOnlyFileSystem;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Unit and integration tests for real Linux ISO booting (Alpine {@code vmlinuz-lts}/{@code initramfs-lts},
 * GRUB/Extlinux config parsing, dynamic {@code /boot/} kernel/initrd scanning, EFI zboot {@code "zimg"}
 * containers, direct {@link FileSystem} fast-path reading, and OpenComputers 24-char EEPROM naming).
 */
public class AlpineIsoBootTest {

    private static final int ISO_SECTOR_SIZE = 2048;

    private File tempDir;

    @Before
    public void setUp() throws IOException {
        this.tempDir = Files.createTempDirectory("ocriscv_alpine_iso_test")
            .toFile();
    }

    @After
    public void tearDown() {
        deleteDir(this.tempDir);
    }

    @Test
    public void testBuiltInEepromNamesFitOpenComputers24CharLimit() {
        assertTrue(
            "LINUX_BOOT_EEPROM_NAME exceeds OC 24-char limit: '" + OcRiscVMod.LINUX_BOOT_EEPROM_NAME
                + "' ("
                + OcRiscVMod.LINUX_BOOT_EEPROM_NAME.length()
                + ")",
            OcRiscVMod.LINUX_BOOT_EEPROM_NAME.length() <= 24);
        assertEquals("EEPROM (RISC-V Linux)", OcRiscVMod.LINUX_BOOT_EEPROM_NAME);
        assertTrue(
            "BIOS_EEPROM_NAME exceeds OC 24-char limit: '" + OcRiscVMod.BIOS_EEPROM_NAME + "'",
            OcRiscVMod.BIOS_EEPROM_NAME.length() <= 24);
    }

    @Test
    public void testGrubAndExtlinuxConfigParsingAndAlpineCmdlineAdaptation() {
        String alpineGrub = "set timeout=1\n\n" + "menuentry \"Linux lts\" {\n"
            + "linux\t/boot/vmlinuz-lts modules=loop,squashfs,sd-mod,usb-storage quiet \n"
            + "initrd\t/boot/initramfs-lts\n"
            + "}\n"
            + "menuentry \"Fallback\" {\n"
            + "linux /boot/vmlinuz-other\n"
            + "}\n";

        RiscVArchitecture.BootConfigEntry grubEntry = RiscVArchitecture
            .parseBootloaderConfig(alpineGrub, "/boot/grub/grub.cfg");
        assertNotNull(grubEntry);
        assertEquals("/boot/vmlinuz-lts", grubEntry.kernelPath);
        assertEquals("/boot/initramfs-lts", grubEntry.initrdPath);
        assertEquals("modules=loop,squashfs,sd-mod,usb-storage quiet", grubEntry.cmdline);

        String adapted = RiscVArchitecture.adaptBootloaderCmdline(grubEntry.cmdline, true);
        assertNotNull(adapted);
        assertTrue("Expected console=ttyS0 in: " + adapted, adapted.contains("console=ttyS0"));
        assertTrue("Expected console=hvc0 in: " + adapted, adapted.contains("console=hvc0"));
        assertTrue("Expected earlycon=sbi in: " + adapted, adapted.contains("earlycon=sbi"));
        assertFalse("Expected quiet to be removed in: " + adapted, adapted.contains("quiet"));
        assertTrue("Expected virtio_mmio module in: " + adapted, adapted.contains("virtio_mmio"));
        assertTrue("Expected virtio_blk module in: " + adapted, adapted.contains("virtio_blk"));
        assertTrue("Expected virtio_scsi module in: " + adapted, adapted.contains("virtio_scsi"));
        assertTrue("Expected sr_mod module in: " + adapted, adapted.contains("sr_mod"));
        assertTrue("Expected virtio_console module in: " + adapted, adapted.contains("virtio_console"));
        assertTrue("Expected isofs module in: " + adapted, adapted.contains("isofs"));

        // Preserve explicit console= if present.
        String customConsole = RiscVArchitecture
            .adaptBootloaderCmdline("console=ttyS1,115200 root=/dev/vda1 quiet", false);
        assertTrue(customConsole.contains("console=ttyS1,115200"));
        assertFalse(customConsole.contains("console=ttyS0"));
        assertTrue(customConsole.contains("earlycon=sbi"));

        // Extlinux config with relative paths and initrd inside APPEND.
        String extlinux = "# Extlinux boot config\n" + "DEFAULT lts\n"
            + "LABEL lts\n"
            + "  LINUX vmlinuz-lts\n"
            + "  APPEND initrd=initramfs-lts root=/dev/vda2 ro\n"
            + "LABEL rescue\n"
            + "  LINUX vmlinuz-rescue\n";
        RiscVArchitecture.BootConfigEntry extEntry = RiscVArchitecture
            .parseBootloaderConfig(extlinux, "/boot/extlinux.conf");
        assertNotNull(extEntry);
        assertEquals("/boot/vmlinuz-lts", extEntry.kernelPath);
        assertEquals("/boot/initramfs-lts", extEntry.initrdPath);
        assertEquals("root=/dev/vda2 ro", extEntry.cmdline);
    }

    @Test
    public void testDynamicKernelAndInitrdCandidateRanking() {
        String[] bootDirEntries = new String[] { "System.map-7.3.7-1-lts", "config-7.3.7-1-lts", "dtbs-lts/", "grub/",
            "initramfs-lts", "initramfs-virt", "modloop-lts", "vmlinuz-lts", "vmlinuz-lts.sig", "Image.bak" };

        List<String> kernels = RiscVArchitecture.findKernelCandidates("/boot", bootDirEntries);
        assertEquals(Collections.singletonList("/boot/vmlinuz-lts"), kernels);

        String suffix = RiscVArchitecture.extractKernelSuffix("/boot/vmlinuz-lts");
        assertEquals("-lts", suffix);

        List<String> initrds = RiscVArchitecture.findInitrdCandidates("/boot", bootDirEntries, suffix);
        assertEquals(Arrays.asList("/boot/initramfs-lts", "/boot/initramfs-virt"), initrds);
    }

    @Test
    public void testEfiZbootGzipAndUncompressedUnwrapping() throws Exception {
        byte[] innerImage = buildMinimalUartAndSysconImage("ZBOOT-OK\r\n", SysconDevice.FINISHER_PASS);
        byte[] gzPayload = gzip(innerImage);
        byte[] zbootGz = wrapEfiZboot(gzPayload, "gzip");

        assertTrue(LinuxBootLoader.isEfiZboot(zbootGz));
        assertTrue(LinuxBootLoader.isRecognizedKernelImage(zbootGz));
        assertArrayEquals(innerImage, LinuxBootLoader.unwrapKernelImage(zbootGz, 16 * 1024 * 1024));

        // Verify full loadLinux() succeeds on an EFI zboot gzip kernel.
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 16 * 1024 * 1024);
        RiscVCpu cpu = new RiscVCpu(new PhysicalBus(ram));
        LinuxBootLoader.BootResult res = LinuxBootLoader.loadLinux(new LinuxBootLoader.BootConfig(zbootGz), cpu);
        assertEquals(RamMemory.RAM_BASE + LinuxBootLoader.DEFAULT_TEXT_OFFSET, res.entryPc);

        // Uncompressed EFI zboot container also unwraps cleanly.
        byte[] zbootRaw = wrapEfiZboot(innerImage, "");
        assertArrayEquals(innerImage, LinuxBootLoader.unwrapKernelImage(zbootRaw, 16 * 1024 * 1024));

        // Unsupported compression reports a clear error.
        byte[] zbootZstd = wrapEfiZboot(new byte[] { 0x28, (byte) 0xB5, 0x2F, (byte) 0xFD }, "zstd");
        try {
            LinuxBootLoader.unwrapKernelImage(zbootZstd, 16 * 1024 * 1024);
            fail("Expected IllegalArgumentException for unsupported zstd EFI zboot");
        } catch (IllegalArgumentException expected) {
            assertTrue(
                "Error message should mention zstd: " + expected.getMessage(),
                expected.getMessage()
                    .contains("zstd"));
        }
    }

    @Test
    public void testAlpineRockRidgeIsoBootsViaDirectFileSystemFastPath() throws Exception {
        byte[] rawKernel = buildMinimalUartAndSysconImage("ALPINE-ISO-OK\r\n", SysconDevice.FINISHER_PASS);
        byte[] vmlinuzLts = gzip(rawKernel);
        byte[] initramfsLts = gzip("ALPINE_INITRAMFS_PAYLOAD".getBytes(StandardCharsets.US_ASCII));
        byte[] grubCfg = ("set timeout=1\n\nmenuentry \"Linux lts\" {\n"
            + "linux\t/boot/vmlinuz-lts modules=loop,squashfs,sd-mod,usb-storage quiet \n"
            + "initrd\t/boot/initramfs-lts\n}\n").getBytes(StandardCharsets.UTF_8);

        File isoFile = new File(this.tempDir, "alpine-standard-test-riscv64.iso");
        writeSyntheticAlpineRockRidgeIso(isoFile, vmlinuzLts, initramfsLts, grubCfg);

        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            assertTrue("Synthetic Alpine ISO must parse as ISO 9660", isoFs.isIso9660());
            assertTrue(isoFs.exists("/boot/vmlinuz-lts"));
            assertTrue(isoFs.exists("/boot/initramfs-lts"));
            assertTrue(isoFs.exists("/boot/grub/grub.cfg"));

            ReadOnlyFileSystem roFs = new ReadOnlyFileSystem(isoFs);
            AlpineSimEnv env = new AlpineSimEnv(
                RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
                roFs,
                null);
            RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
            assertTrue(arch.initialize());

            ExecutionResult res = runUntilStop(arch, 40);
            assertTrue("Expected clean Shutdown, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
            assertFalse(((ExecutionResult.Shutdown) res).reboot);
            assertTrue("Architecture must enter Linux mode", arch.isLinuxMode());

            // Verify direct FileSystem fast path avoided OC callback reads (and hddReadCost energy drain).
            assertEquals("Expected zero machine.invoke('read') calls when direct FS is available", 0, env.ocReadCalls);

            // Verify UART console captured kernel output and DTB contains initrd + adapted Alpine cmdline.
            String uartText = env.capturedOutput(arch);
            assertTrue("Missing ALPINE-ISO-OK output: " + uartText, uartText.contains("ALPINE-ISO-OK"));

            long dtbAddr = arch.getCpu()
                .getReg(RiscVCpu.REG_A1);
            byte[] dtbBytes = readFdtBytes(
                arch.getCpu()
                    .getRam(),
                dtbAddr);
            String dtbAscii = new String(dtbBytes, StandardCharsets.ISO_8859_1);
            assertTrue("DTB missing linux,initrd-start", dtbAscii.contains("linux,initrd-start"));
            assertTrue("DTB missing console=ttyS0", dtbAscii.contains("console=ttyS0"));
            assertTrue("DTB missing earlycon=sbi", dtbAscii.contains("earlycon=sbi"));
            assertTrue("DTB missing modules=loop,squashfs", dtbAscii.contains("modules=loop,squashfs"));
            assertFalse("DTB should not retain quiet flag", dtbAscii.contains("quiet"));

            arch.close();
        } finally {
            isoFs.close();
        }
    }

    @Test
    public void testDynamicBootScanFindsVersionedEfiZbootKernelAndMatchingInitrd() throws Exception {
        byte[] rawKernel = buildMinimalUartAndSysconImage("DEBIAN-ZBOOT-OK\r\n", SysconDevice.FINISHER_PASS);
        byte[] zbootKernel = wrapEfiZboot(gzip(rawKernel), "gzip");
        byte[] matchingInitrd = "DEBIAN_INITRD_6_12".getBytes(StandardCharsets.US_ASCII);

        Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        files.put("/boot/config-6.12.0-riscv64", "CONFIG_RISCV=y\n".getBytes(StandardCharsets.UTF_8));
        files.put("/boot/System.map-6.12.0-riscv64", "00000000 T _start\n".getBytes(StandardCharsets.UTF_8));
        files.put("/boot/vmlinuz-6.12.0-riscv64.sig", "FAKE_SIG".getBytes(StandardCharsets.US_ASCII));
        files.put("/boot/vmlinuz-6.12.0-riscv64", zbootKernel);
        files.put("/boot/initrd.img-6.12.0-riscv64", matchingInitrd);

        AlpineSimEnv env = new AlpineSimEnv(
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            null,
            files);
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilStop(arch, 40);
        assertTrue("Expected clean Shutdown, got: " + describe(res), res instanceof ExecutionResult.Shutdown);
        assertTrue(arch.isLinuxMode());

        String uartText = env.capturedOutput(arch);
        assertTrue("Missing DEBIAN-ZBOOT-OK output: " + uartText, uartText.contains("DEBIAN-ZBOOT-OK"));

        long dtbAddr = arch.getCpu()
            .getReg(RiscVCpu.REG_A1);
        byte[] dtbBytes = readFdtBytes(
            arch.getCpu()
                .getRam(),
            dtbAddr);
        String dtbAscii = new String(dtbBytes, StandardCharsets.ISO_8859_1);
        assertTrue("DTB missing linux,initrd-start for versioned initrd", dtbAscii.contains("linux,initrd-start"));

        arch.close();
    }

    @Test
    public void testOversizedKernelReportsClearRamHintInsteadOfMissingKernel() {
        byte[] bigKernel = new byte[2 * 1024 * 1024 + 4096]; // > 1 MiB guest RAM
        bigKernel[0] = 0x1F;
        bigKernel[1] = (byte) 0x8B;

        Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        files.put("/boot/vmlinuz-lts", bigKernel);

        AlpineSimEnv env = new AlpineSimEnv(
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII),
            null,
            files);
        RiscVArchitecture arch = env.createArch(1024 * 1024); // 1 MiB RAM
        assertTrue(arch.initialize());

        ExecutionResult res = runUntilStop(arch, 20);
        assertTrue("Expected Error for oversized kernel, got: " + describe(res), res instanceof ExecutionResult.Error);
        String msg = ((ExecutionResult.Error) res).message;
        assertTrue("Expected RAM-limit hint, got: " + msg, msg.contains("exceeds guest RAM"));
        assertTrue("Expected kernel path in hint, got: " + msg, msg.contains("/boot/vmlinuz-lts"));
        arch.close();
    }

    // -------------------------------------------------------------------------
    // Helpers: minimal RV64 Linux Image builder, EFI zboot wrapper, ISO builder
    // -------------------------------------------------------------------------

    private static byte[] readFdtBytes(RamMemory ram, long dtbAddr) throws Exception {
        byte[] hdr = ram.readBytes(dtbAddr, 8);
        int magic = ((hdr[0] & 0xFF) << 24) | ((hdr[1] & 0xFF) << 16) | ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
        assertEquals("Invalid FDT magic at 0x" + Long.toHexString(dtbAddr), 0xD00DFEED, magic);
        int totalSize = ((hdr[4] & 0xFF) << 24) | ((hdr[5] & 0xFF) << 16) | ((hdr[6] & 0xFF) << 8) | (hdr[7] & 0xFF);
        int clamped = Math.max(40, Math.min(totalSize, 1024 * 1024));
        return ram.readBytes(dtbAddr, clamped);
    }

    private static byte[] buildMinimalUartAndSysconImage(String message, int sysconValue) {
        ByteArrayOutputStream code = new ByteArrayOutputStream();
        // 64-byte RISC-V Linux Image header: JAL x0, +64 (0x0400006F) at 0x00, text_offset=2 MiB, magic="RISCV\0\0\0"
        byte[] hdr = new byte[64];
        ByteBuffer hb = ByteBuffer.wrap(hdr)
            .order(ByteOrder.LITTLE_ENDIAN);
        hb.putInt(0x00, 0x0400_006F); // j +0x40 (skip 64-byte header)
        hb.putLong(0x08, LinuxBootLoader.DEFAULT_TEXT_OFFSET);
        hb.putLong(0x10, 0x4000L);
        hdr[0x30] = 'R';
        hdr[0x31] = 'I';
        hdr[0x32] = 'S';
        hdr[0x33] = 'C';
        hdr[0x34] = 'V';
        hdr[0x38] = 'R';
        hdr[0x39] = 'S';
        hdr[0x3A] = 'C';
        hdr[0x3B] = 0x05;
        code.write(hdr, 0, hdr.length);

        // Emit instructions at offset 0x40:
        // lui t0, 0x10000 (UART_BASE)
        emitU32(code, encodeU(0x37, 5, (int) (Uart16550Device.BASE_ADDR & 0xFFFF_F000L)));
        byte[] msgBytes = message.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < msgBytes.length; i++) {
            int ch = msgBytes[i] & 0xFF;
            // addi t1, x0, ch
            emitU32(code, encodeI(0x13, 6, 0, 0, ch));
            // sb t1, 0(t0)
            emitU32(code, encodeS(0x23, 0, 5, 6, 0));
        }
        // lui t0, 0x00100 (SYSCON_BASE = 0x00100000)
        emitU32(code, encodeU(0x37, 5, (int) (SysconDevice.BASE_ADDR & 0xFFFF_F000L)));
        // lui t1, upper20(sysconValue); addi t1, t1, lower12(sysconValue)
        int hi = (sysconValue + 0x800) & ~0xFFF;
        int lo = sysconValue - hi;
        emitU32(code, encodeU(0x37, 6, hi));
        emitU32(code, encodeI(0x13, 6, 0, 6, lo));
        // sw t1, 0(t0)
        emitU32(code, encodeS(0x23, 2, 5, 6, 0));
        // infinite loop fallback: j .
        emitU32(code, 0x0000_006F);

        return code.toByteArray();
    }

    private static byte[] wrapEfiZboot(byte[] payload, String compType) {
        int headerSize = 0x40;
        byte[] out = new byte[headerSize + payload.length];
        out[0] = 'M';
        out[1] = 'Z';
        out[4] = 'z';
        out[5] = 'i';
        out[6] = 'm';
        out[7] = 'g';
        ByteBuffer bb = ByteBuffer.wrap(out)
            .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0x08, headerSize);
        bb.putInt(0x0C, payload.length);
        if (compType != null && !compType.isEmpty()) {
            byte[] compBytes = compType.getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(compBytes, 0, out, 0x18, Math.min(compBytes.length, 31));
        }
        System.arraycopy(payload, 0, out, headerSize, payload.length);
        return out;
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
            gz.write(raw);
        }
        return baos.toByteArray();
    }

    private static void emitU32(ByteArrayOutputStream out, int v) {
        out.write(v & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 24) & 0xFF);
    }

    private static int encodeU(int opcode, int rd, int imm32) {
        return (imm32 & 0xFFFF_F000) | ((rd & 0x1F) << 7) | (opcode & 0x7F);
    }

    private static int encodeI(int opcode, int rd, int funct3, int rs1, int imm12) {
        return ((imm12 & 0xFFF) << 20) | ((rs1 & 0x1F) << 15)
            | ((funct3 & 0x7) << 12)
            | ((rd & 0x1F) << 7)
            | (opcode & 0x7F);
    }

    private static int encodeS(int opcode, int funct3, int rs1, int rs2, int imm12) {
        int hi = (imm12 >>> 5) & 0x7F;
        int lo = imm12 & 0x1F;
        return (hi << 25) | ((rs2 & 0x1F) << 20)
            | ((rs1 & 0x1F) << 15)
            | ((funct3 & 0x7) << 12)
            | (lo << 7)
            | (opcode & 0x7F);
    }

    /**
     * Writes a minimal valid ISO 9660 + Rock Ridge ISO image replicating Alpine Linux's layout:
     * {@code /.alpine-release}, {@code /boot/vmlinuz-lts}, {@code /boot/initramfs-lts},
     * {@code /boot/config-7.3.7-1-lts}, and {@code /boot/grub/grub.cfg}.
     */
    private static void writeSyntheticAlpineRockRidgeIso(File dest, byte[] vmlinuzLts, byte[] initramfsLts,
        byte[] grubCfg) throws IOException {
        byte[] alpineRel = "alpine-standard 3.25.0 riscv64\n".getBytes(StandardCharsets.UTF_8);
        byte[] configTxt = "# Linux/riscv 7.3.7\nCONFIG_MMU=y\n".getBytes(StandardCharsets.UTF_8);

        int sectorPvd = 16;
        int sectorTerm = 17;
        int sectorRoot = 20;
        int sectorBoot = 21;
        int sectorGrub = 22;

        int nextSector = 24;
        int sectorAlpineRel = nextSector;
        nextSector += sectorsFor(alpineRel.length);
        int sectorConfig = nextSector;
        nextSector += sectorsFor(configTxt.length);
        int sectorGrubCfg = nextSector;
        nextSector += sectorsFor(grubCfg.length);
        int sectorKernel = nextSector;
        nextSector += sectorsFor(vmlinuzLts.length);
        int sectorInitrd = nextSector;
        nextSector += sectorsFor(initramfsLts.length);

        byte[] img = new byte[nextSector * ISO_SECTOR_SIZE];

        // Primary Volume Descriptor at sector 16.
        int pvd = sectorPvd * ISO_SECTOR_SIZE;
        img[pvd] = 1;
        writeAscii(img, pvd + 1, "CD001");
        img[pvd + 6] = 1;
        putU16Both(img, pvd + 128, ISO_SECTOR_SIZE);
        byte[] rootRec = buildDirRecord(new byte[] { 0x00 }, sectorRoot, ISO_SECTOR_SIZE, true, null);
        System.arraycopy(rootRec, 0, img, pvd + 156, rootRec.length);

        // Volume Descriptor Set Terminator at sector 17.
        int term = sectorTerm * ISO_SECTOR_SIZE;
        img[term] = (byte) 0xFF;
        writeAscii(img, term + 1, "CD001");
        img[term + 6] = 1;

        // Root directory (with Rock Ridge SP signature on ".").
        byte[] spSu = new byte[] { 'S', 'P', 7, 1, (byte) 0xBE, (byte) 0xEF, 0 };
        int pos = sectorRoot * ISO_SECTOR_SIZE;
        pos = appendRec(img, pos, buildDirRecord(new byte[] { 0x00 }, sectorRoot, ISO_SECTOR_SIZE, true, spSu));
        pos = appendRec(img, pos, buildDirRecord(new byte[] { 0x01 }, sectorRoot, ISO_SECTOR_SIZE, true, null));
        pos = appendRec(
            img,
            pos,
            buildDirRecord(
                ".ALPINE_RELEASE;1".getBytes(StandardCharsets.ISO_8859_1),
                sectorAlpineRel,
                alpineRel.length,
                false,
                buildRrNm(".alpine-release")));
        appendRec(
            img,
            pos,
            buildDirRecord(
                "BOOT".getBytes(StandardCharsets.ISO_8859_1),
                sectorBoot,
                ISO_SECTOR_SIZE,
                true,
                buildRrNm("boot")));

        // /boot directory.
        pos = sectorBoot * ISO_SECTOR_SIZE;
        pos = appendRec(img, pos, buildDirRecord(new byte[] { 0x00 }, sectorBoot, ISO_SECTOR_SIZE, true, null));
        pos = appendRec(img, pos, buildDirRecord(new byte[] { 0x01 }, sectorRoot, ISO_SECTOR_SIZE, true, null));
        pos = appendRec(
            img,
            pos,
            buildDirRecord(
                "CONFIG_7.;1".getBytes(StandardCharsets.ISO_8859_1),
                sectorConfig,
                configTxt.length,
                false,
                buildRrNm("config-7.3.7-1-lts")));
        pos = appendRec(
            img,
            pos,
            buildDirRecord(
                "GRUB".getBytes(StandardCharsets.ISO_8859_1),
                sectorGrub,
                ISO_SECTOR_SIZE,
                true,
                buildRrNm("grub")));
        pos = appendRec(
            img,
            pos,
            buildDirRecord(
                "INITRAMFS_LTS.;1".getBytes(StandardCharsets.ISO_8859_1),
                sectorInitrd,
                initramfsLts.length,
                false,
                buildRrNm("initramfs-lts")));
        appendRec(
            img,
            pos,
            buildDirRecord(
                "VMLINUZ_LTS.;1".getBytes(StandardCharsets.ISO_8859_1),
                sectorKernel,
                vmlinuzLts.length,
                false,
                buildRrNm("vmlinuz-lts")));

        // /boot/grub directory.
        pos = sectorGrub * ISO_SECTOR_SIZE;
        pos = appendRec(img, pos, buildDirRecord(new byte[] { 0x00 }, sectorGrub, ISO_SECTOR_SIZE, true, null));
        pos = appendRec(img, pos, buildDirRecord(new byte[] { 0x01 }, sectorBoot, ISO_SECTOR_SIZE, true, null));
        appendRec(
            img,
            pos,
            buildDirRecord(
                "GRUB.CFG;1".getBytes(StandardCharsets.ISO_8859_1),
                sectorGrubCfg,
                grubCfg.length,
                false,
                buildRrNm("grub.cfg")));

        // File payloads.
        System.arraycopy(alpineRel, 0, img, sectorAlpineRel * ISO_SECTOR_SIZE, alpineRel.length);
        System.arraycopy(configTxt, 0, img, sectorConfig * ISO_SECTOR_SIZE, configTxt.length);
        System.arraycopy(grubCfg, 0, img, sectorGrubCfg * ISO_SECTOR_SIZE, grubCfg.length);
        System.arraycopy(vmlinuzLts, 0, img, sectorKernel * ISO_SECTOR_SIZE, vmlinuzLts.length);
        System.arraycopy(initramfsLts, 0, img, sectorInitrd * ISO_SECTOR_SIZE, initramfsLts.length);

        try (FileOutputStream fos = new FileOutputStream(dest)) {
            fos.write(img);
        }
    }

    private static int sectorsFor(int byteLen) {
        return Math.max(1, (byteLen + ISO_SECTOR_SIZE - 1) / ISO_SECTOR_SIZE);
    }

    private static byte[] buildRrNm(String name) {
        byte[] nb = name.getBytes(StandardCharsets.UTF_8);
        byte[] nm = new byte[5 + nb.length];
        nm[0] = 'N';
        nm[1] = 'M';
        nm[2] = (byte) nm.length;
        nm[3] = 1;
        nm[4] = 0;
        System.arraycopy(nb, 0, nm, 5, nb.length);
        return nm;
    }

    private static byte[] buildDirRecord(byte[] nameBytes, int extentLba, int dataLen, boolean isDir,
        byte[] systemUse) {
        int pad = (nameBytes.length % 2 == 0) ? 1 : 0;
        int suLen = (systemUse != null) ? systemUse.length : 0;
        int recLen = 33 + nameBytes.length + pad + suLen;
        if ((recLen & 1) != 0) {
            recLen++;
        }
        byte[] rec = new byte[recLen];
        rec[0] = (byte) recLen;
        putU32Both(rec, 2, extentLba);
        putU32Both(rec, 10, dataLen);
        rec[18] = 126; // 2026
        rec[19] = 12;
        rec[20] = 9;
        rec[25] = isDir ? (byte) 0x02 : (byte) 0x00;
        putU16Both(rec, 28, 1);
        rec[32] = (byte) nameBytes.length;
        System.arraycopy(nameBytes, 0, rec, 33, nameBytes.length);
        if (suLen > 0) {
            System.arraycopy(systemUse, 0, rec, 33 + nameBytes.length + pad, suLen);
        }
        return rec;
    }

    private static int appendRec(byte[] img, int pos, byte[] rec) {
        System.arraycopy(rec, 0, img, pos, rec.length);
        return pos + rec.length;
    }

    private static void writeAscii(byte[] dst, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, dst, off, b.length);
    }

    private static void putU16Both(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 3] = (byte) (val & 0xFF);
    }

    private static void putU32Both(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
        dst[off + 4] = (byte) ((val >>> 24) & 0xFF);
        dst[off + 5] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 6] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 7] = (byte) (val & 0xFF);
    }

    private static ExecutionResult runUntilStop(RiscVArchitecture arch, int maxSteps) {
        boolean syncReturn = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            syncReturn = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
            } else if (!(res instanceof ExecutionResult.Sleep)) {
                return res;
            }
        }
        return new ExecutionResult.Error("timed out waiting for Linux guest stop");
    }

    private static String describe(ExecutionResult res) {
        if (res instanceof ExecutionResult.Error) {
            return "Error(" + ((ExecutionResult.Error) res).message + ")";
        }
        if (res instanceof ExecutionResult.Shutdown) {
            return "Shutdown(reboot=" + ((ExecutionResult.Shutdown) res).reboot + ")";
        }
        if (res instanceof ExecutionResult.Sleep) {
            return "Sleep(" + ((ExecutionResult.Sleep) res).ticks + ")";
        }
        return String.valueOf(res);
    }

    private static void deleteDir(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteDir(c);
                }
            }
        }
        f.delete();
    }

    // -------------------------------------------------------------------------
    // Minimal OpenComputers Machine / Component test harness
    // -------------------------------------------------------------------------

    /** Simulates OpenComputers' {@code li.cil.oc.server.component.FileSystem} host exposing {@code fileSystem()}. */
    public static final class MockOcFileSystemHost implements Environment {

        private final FileSystem fs;

        MockOcFileSystemHost(FileSystem fs) {
            this.fs = fs;
        }

        public FileSystem fileSystem() {
            return fs;
        }

        @Override
        public Node node() {
            return null;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(li.cil.oc.api.network.Message message) {}
    }

    private static final class AlpineSimEnv {

        final byte[] eepromBytes;
        final FileSystem directFs;
        final Map<String, byte[]> ocMapFs;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<Integer, byte[]> openHandles = new HashMap<Integer, byte[]>();
        final Map<Integer, Integer> handleOffsets = new HashMap<Integer, Integer>();
        int nextHandle = 1;
        int ocReadCalls = 0;

        AlpineSimEnv(byte[] eepromBytes, FileSystem directFs, Map<String, byte[]> ocMapFs) {
            this.eepromBytes = eepromBytes;
            this.directFs = directFs;
            this.ocMapFs = ocMapFs;
            this.components.put("eeprom-1", "eeprom");
            this.components.put("fs-1", "filesystem");
        }

        String capturedOutput(RiscVArchitecture arch) {
            OcConsoleBridge bridge = arch.getConsoleBridge();
            return (bridge != null) ? bridge.getScreenText() : "";
        }

        RiscVArchitecture createArch(final int ramBytes) {
            final Component fsComp = (directFs != null) ? makeComponent("fs-1", new MockOcFileSystemHost(directFs))
                : null;
            final Network net = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args != null && args.length == 1) {
                            if ("fs-1".equals(args[0])) {
                                return fsComp;
                            }
                        }
                        return null;
                    }
                });
            final Node selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("network".equals(n)) return net;
                        if ("address".equals(n)) return "computer-1";
                        return null;
                    }
                });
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
                        String name = method.getName();
                        if ("host".equals(name)) return host;
                        if ("node".equals(name)) return selfNode;
                        if ("components".equals(name)) return components;
                        if ("tmpAddress".equals(name)) return null;
                        if ("worldTime".equals(name)) return Long.valueOf(100L);
                        if ("upTime".equals(name)) return Double.valueOf(1.0);
                        if ("popSignal".equals(name)) return null;
                        if ("invoke".equals(name) && args != null && args.length == 3 && args[0] instanceof String) {
                            return invokeComponent((String) args[0], (String) args[1], (Object[]) args[2]);
                        }
                        return null;
                    }
                });

            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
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
            if ("fs-1".equals(addr) && ocMapFs != null) {
                if ("exists".equals(method)) {
                    String p = (String) args[0];
                    return new Object[] { Boolean.valueOf(ocMapFs.containsKey(p) || hasDir(p)) };
                }
                if ("isDirectory".equals(method)) {
                    String p = (String) args[0];
                    return new Object[] { Boolean.valueOf(!ocMapFs.containsKey(p) && hasDir(p)) };
                }
                if ("size".equals(method)) {
                    byte[] data = ocMapFs.get((String) args[0]);
                    return new Object[] { Long.valueOf(data != null ? data.length : 0L) };
                }
                if ("list".equals(method)) {
                    String dir = (String) args[0];
                    String prefix = "/".equals(dir) ? "/" : (dir.endsWith("/") ? dir : dir + "/");
                    List<String> entries = new ArrayList<String>();
                    for (String k : ocMapFs.keySet()) {
                        if (k.startsWith(prefix)) {
                            String rest = k.substring(prefix.length());
                            int slash = rest.indexOf('/');
                            String item = (slash >= 0) ? rest.substring(0, slash + 1) : rest;
                            if (!entries.contains(item)) {
                                entries.add(item);
                            }
                        }
                    }
                    return new Object[] { entries.toArray(new String[entries.size()]) };
                }
                if ("open".equals(method)) {
                    byte[] data = ocMapFs.get((String) args[0]);
                    if (data == null) return null;
                    int h = nextHandle++;
                    openHandles.put(Integer.valueOf(h), data);
                    handleOffsets.put(Integer.valueOf(h), Integer.valueOf(0));
                    return new Object[] { Integer.valueOf(h) };
                }
                if ("read".equals(method)) {
                    ocReadCalls++;
                    Integer h = (Integer) args[0];
                    int count = ((Number) args[1]).intValue();
                    byte[] data = openHandles.get(h);
                    int off = handleOffsets.get(h)
                        .intValue();
                    if (data == null || off >= data.length) {
                        return new Object[] { null };
                    }
                    int len = Math.min(count, data.length - off);
                    handleOffsets.put(h, Integer.valueOf(off + len));
                    return new Object[] { Arrays.copyOfRange(data, off, off + len) };
                }
                if ("close".equals(method)) {
                    Integer h = (Integer) args[0];
                    openHandles.remove(h);
                    handleOffsets.remove(h);
                    return new Object[0];
                }
            }
            return null;
        }

        private boolean hasDir(String path) {
            if ("/".equals(path)) return true;
            String prefix = path.endsWith("/") ? path : path + "/";
            for (String k : ocMapFs.keySet()) {
                if (k.startsWith(prefix)) return true;
            }
            return false;
        }

        private static Component makeComponent(final String address, final Environment host) {
            return (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("address".equals(n)) return address;
                        if ("host".equals(n)) return host;
                        if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                        if ("name".equals(n)) return "filesystem";
                        return null;
                    }
                });
        }
    }
}
