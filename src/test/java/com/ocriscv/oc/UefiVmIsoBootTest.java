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
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.item.ItemStack;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.firmware.ElToritoGptScanner;
import com.ocriscv.firmware.FatEspReader;
import com.ocriscv.firmware.Pe32PlusLoader;
import com.ocriscv.firmware.UefiConstants;
import com.ocriscv.firmware.UefiFirmware;
import com.ocriscv.net.NetAccessPolicy;
import com.ocriscv.net.OcModemBridge;
import com.ocriscv.net.UserModeNetStack;
import com.ocriscv.optical.Iso9660FileSystem;
import com.ocriscv.optical.ReadOnlyFileSystem;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioConsoleDevice;
import com.ocriscv.platform.VirtioNetDevice;
import com.ocriscv.platform.VirtioScsiDevice;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Unit and end-to-end VM integration tests for real virtual-machine Linux ISO booting:
 * <ul>
 * <li>{@link ElToritoGptScanner} (ISO 9660 El Torito Platform {@code 0xEF}, GPT ESP, MBR {@code 0xEF})</li>
 * <li>{@link FatEspReader} (FAT12/FAT16 + VFAT LFN lookup for {@code /EFI/BOOT/BOOTRISCV64.EFI})</li>
 * <li>{@link Pe32PlusLoader} (PE32+ {@code 0x5064} sections, BSS zeroing, {@code DIR64} relocations)</li>
 * <li>{@link UefiFirmware} (ConOut, {@code RISCV_EFI_BOOT_PROTOCOL}, {@code AllocatePages}/{@code GetMemoryMap}/
 * {@code ExitBootServices}, {@code ResetSystem})</li>
 * <li>{@link RiscVArchitecture} Virtual Storage Bus + automatic UEFI VM boot with zero host kernel peeking</li>
 * <li>Guarded live boot test of real unmodified {@code alpine-standard-3.25.0-riscv64.iso} through unmodified
 * GNU GRUB 2.16 -&gt; Linux 7.3.7-1-lts PE32+ EFI stub -&gt; {@code ExitBootServices()} -&gt; Linux kernel</li>
 * </ul>
 */
public class UefiVmIsoBootTest {

    private static final int ISO_SECTOR = 2048;
    private static final int BLK_SECTOR = 512;
    private static final File REAL_ALPINE_ISO = new File(
        "/mnt/d/GT_New_Horizons_2.9.0_Server_Java_17-26/config/ocriscv/isos/alpine-standard-3.25.0-riscv64.iso");
    private static final File REAL_DEBIAN_ISO = new File(
        "/mnt/d/GT_New_Horizons_2.9.0_Server_Java_17-26/config/ocriscv/isos/debian-testing-riscv64-DVD-1.iso");

    private File tempDir;

    @Before
    public void setUp() throws IOException {
        this.tempDir = Files.createTempDirectory("ocriscv_uefi_vm_test")
            .toFile();
    }

    @After
    public void tearDown() {
        deleteDir(this.tempDir);
    }

    @Test
    public void testElToritoGptAndMbrScannerWithFat12EspReader() throws Exception {
        byte[] efiPayload = "SYNTHETIC_BOOTRISCV64_PAYLOAD_DATA".getBytes(StandardCharsets.US_ASCII);
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiPayload);

        // 1. Test hybrid GPT + El Torito ISO image.
        byte[] isoBytes = buildHybridElToritoGptIso(fat12Esp);
        VirtioBlockDevice.MemoryBlockBackend isoBackend = new VirtioBlockDevice.MemoryBlockBackend(isoBytes, true);
        ElToritoGptScanner.ScanResult scan = ElToritoGptScanner.scan(isoBackend);

        assertTrue("Expected ISO 9660 detection", scan.hasIso9660);
        assertTrue("Expected GPT detection", scan.hasGpt);
        assertNotNull("Expected El Torito ESP", scan.elToritoEsp);
        assertNotNull("Expected preferred ESP", scan.preferredEsp);
        assertTrue(scan.preferredEsp.esp);
        assertEquals(ElToritoGptScanner.PartitionScheme.EL_TORITO, scan.preferredEsp.scheme);

        ElToritoGptScanner.SliceBlockBackend espSlice = new ElToritoGptScanner.SliceBlockBackend(
            isoBackend,
            scan.preferredEsp.byteOffset,
            scan.preferredEsp.byteLength,
            true);
        assertTrue(espSlice.isReadOnly());
        FatEspReader fat = FatEspReader.open(espSlice);
        assertNotNull("Expected valid FAT12 ESP", fat);
        assertEquals(FatEspReader.FatType.FAT12, fat.getFatType());
        assertTrue(fat.exists("/EFI/BOOT/BOOTRISCV64.EFI"));
        assertTrue(fat.exists("\\efi\\boot\\bootriscv64.efi"));
        assertArrayEquals(efiPayload, fat.readFile("/EFI/BOOT/BOOTRISCV64.EFI", 1024 * 1024));

        // 2. Test legacy MBR partition type 0xEF ESP.
        byte[] mbrDisk = new byte[64 * BLK_SECTOR + fat12Esp.length];
        mbrDisk[510] = 0x55;
        mbrDisk[511] = (byte) 0xAA;
        int pOff = 446;
        mbrDisk[pOff + 4] = (byte) 0xEF; // EFI System Partition
        putU32LE(mbrDisk, pOff + 8, 64);
        putU32LE(mbrDisk, pOff + 12, fat12Esp.length / BLK_SECTOR);
        System.arraycopy(fat12Esp, 0, mbrDisk, 64 * BLK_SECTOR, fat12Esp.length);

        ElToritoGptScanner.ScanResult mbrScan = ElToritoGptScanner
            .scan(new VirtioBlockDevice.MemoryBlockBackend(mbrDisk, false));
        assertTrue(mbrScan.hasMbr);
        assertFalse(mbrScan.hasGpt);
        assertNotNull(mbrScan.preferredEsp);
        assertEquals(ElToritoGptScanner.PartitionScheme.MBR, mbrScan.preferredEsp.scheme);
        assertEquals(64L * BLK_SECTOR, mbrScan.preferredEsp.byteOffset);
    }

    @Test
    public void testPe32PlusLoaderSectionsBssAndDir64Relocations() throws Exception {
        byte[] textCode = new byte[] { 0x13, 0x00, 0x00, 0x00, 0x67, (byte) 0x80, 0x00, 0x00 }; // nop; ret
        byte[] dataSec = new byte[16];
        long origBase = 0x0000_0000_0010_0000L;
        putU64LE(dataSec, 0, origBase + 0x2008L); // Pointer to be DIR64-relocated!
        putU64LE(dataSec, 8, 0x1122_3344_5566_7788L);

        byte[] pe = buildSyntheticPe32Plus(origBase, textCode, dataSec, new int[] { 0x2000 });
        assertTrue(Pe32PlusLoader.isRiscV64Pe(pe));

        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 16 * 1024 * 1024);
        long loadAddr = RamMemory.RAM_BASE + 0x0040_0000L;
        Pe32PlusLoader.LoadedPe loaded = Pe32PlusLoader.load(pe, ram, loadAddr);

        assertEquals(loadAddr, loaded.loadAddress);
        assertEquals(loadAddr + 0x1000L, loaded.entryPc);
        assertEquals(Pe32PlusLoader.SUBSYSTEM_EFI_APPLICATION, loaded.subsystem);

        // Verify .text loaded cleanly and DIR64 relocation adjusted pointer by (loadAddr - origBase).
        assertEquals(0x0000_0013, ram.read32(loadAddr + 0x1000L));
        assertEquals(0x0000_8067, ram.read32(loadAddr + 0x1004L));
        assertEquals(loadAddr + 0x2008L, ram.read64(loadAddr + 0x2000L));
        assertEquals(0x1122_3344_5566_7788L, ram.read64(loadAddr + 0x2008L));

        // Invalid machine architecture must be rejected.
        byte[] badPe = pe.clone();
        int peOff = readU32LE(badPe, 0x3C);
        badPe[peOff + 4] = (byte) 0x64;
        badPe[peOff + 5] = (byte) 0x86; // x86_64
        assertFalse(Pe32PlusLoader.isRiscV64Pe(badPe));
        try {
            Pe32PlusLoader.inspect(badPe);
            fail("Expected IllegalArgumentException for non-RISCV64 PE32+");
        } catch (IllegalArgumentException expected) {}
    }

    @Test
    public void testUefiFirmwareExecutesSyntheticPe32PlusAndBootsThroughRiscVArchitecture() throws Exception {
        // Build a synthetic RV64 PE32+ UEFI application that exercises:
        // 1) ConOut->OutputString(L"UEFI-VM-OK\r\n")
        // 2) BS->LocateProtocol(RISCV_EFI_BOOT_PROTOCOL) -> GetBootHartid() == 0
        // 3) BS->AllocatePages() -> BS->GetMemoryMap() -> BS->ExitBootServices() (testing wrong MapKey first!)
        // 4) RS->ResetSystem(EfiResetShutdown)
        byte[] efiApp = buildSyntheticUefiTestAppPe();
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        byte[] isoBytes = buildHybridElToritoGptIso(fat12Esp);

        File isoFile = new File(this.tempDir, "synthetic_uefi_vm.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(isoBytes);
        }

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            ReadOnlyFileSystem roFs = new ReadOnlyFileSystem(isoFs);
            UefiArchSimEnv env = new UefiArchSimEnv(roFs);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());

            ExecutionResult res = runUntilStop(arch, 60);
            assertTrue(
                "Expected clean UEFI ResetSystem Shutdown, got: " + describe(res),
                res instanceof ExecutionResult.Shutdown);
            assertFalse("Expected shutdown (not reboot)", ((ExecutionResult.Shutdown) res).reboot);
            assertTrue("Architecture must enter Linux/VM mode", arch.isLinuxMode());
            assertEquals("Expected 0 VirtIO-Blk HDDs (CD-ROM is on VirtIO-SCSI)", 0, arch.getVirtioBlockCount());
            assertNotNull("VirtioScsiDevice must be attached", arch.getVirtioScsi());
            assertNotNull(
                "SCSI optical target 0 CD-ROM must be attached",
                arch.getVirtioScsi()
                    .getBackend(VirtioScsiDevice.OPTICAL_TARGET_START));
            assertNotNull("UefiFirmware instance must be active", arch.getUefiFirmware());
            assertTrue(
                "ExitBootServices() must have succeeded",
                arch.getUefiFirmware()
                    .isBootServicesExited());

            String screen = arch.getConsoleBridge()
                .getScreenText();
            assertTrue("Expected VM POST banner on OC screen:\n" + screen, screen.contains("OC-RISC-V UEFI Firmware"));
            assertTrue("Expected SCSI0 CD-ROM in POST:\n" + screen, screen.contains("SCSI0: [CD-ROM]"));
            assertTrue("Expected PE32+ ConOut output 'UEFI-VM-OK':\n" + screen, screen.contains("UEFI-VM-OK"));
            assertTrue("Expected ExitBootServices confirmation 'EBS-OK':\n" + screen, screen.contains("EBS-OK"));

            arch.close();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
            isoFs.close();
        }
    }

    @Test
    public void testUefiRngProtocolGetInfoGetRngAndErrorHandling() throws Exception {
        byte[] efiApp = buildSyntheticUefiRngTestAppPe();
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        byte[] isoBytes = buildHybridElToritoGptIso(fat12Esp);

        File isoFile = new File(this.tempDir, "synthetic_uefi_rng.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(isoBytes);
        }

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            ReadOnlyFileSystem roFs = new ReadOnlyFileSystem(isoFs);
            UefiArchSimEnv env = new UefiArchSimEnv(roFs);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());

            ExecutionResult res = runUntilStop(arch, 60);
            assertTrue(
                "Expected clean UEFI shutdown after EFI_RNG_PROTOCOL checks, got: " + describe(res),
                res instanceof ExecutionResult.Shutdown);
            assertFalse(((ExecutionResult.Shutdown) res).reboot);

            RiscVCpu cpu = arch.getCpu();
            RamMemory ram = cpu.getRam();
            long dataBase = cpu.getReg(21); // s5 holds .data base
            assertTrue("Expected valid .data base in s5", dataBase >= RamMemory.RAM_BASE);

            // Verify every UEFI status returned by BS->LocateProtocol, GetInfo, and GetRNG
            assertEquals("LocateProtocol(EFI_RNG_PROTOCOL)", UefiConstants.EFI_SUCCESS, ram.read64(dataBase + 0x100L));
            assertTrue("Non-null EFI_RNG_PROTOCOL interface pointer", ram.read64(dataBase + 0x0A0L) != 0L);

            assertEquals(
                "GetInfo with size=0 must return EFI_BUFFER_TOO_SMALL",
                UefiConstants.EFI_BUFFER_TOO_SMALL,
                ram.read64(dataBase + 0x108L));
            assertEquals("GetInfo must report required buffer size 16", 16L, ram.read64(dataBase + 0x0A8L));

            assertEquals(
                "GetInfo with size=16 must return EFI_SUCCESS",
                UefiConstants.EFI_SUCCESS,
                ram.read64(dataBase + 0x110L));
            assertEquals("GetInfo written size must be 16", 16L, ram.read64(dataBase + 0x0B0L));
            assertArrayEquals(
                "GetInfo must advertise EFI_RNG_ALGORITHM_RAW",
                UefiConstants.GUID_RNG_ALGORITHM_RAW.bytes,
                ram.readBytes(dataBase + 0x0C0L, 16));

            assertEquals(
                "GetRNG(RAW, 32) must return EFI_SUCCESS",
                UefiConstants.EFI_SUCCESS,
                ram.read64(dataBase + 0x118L));
            assertEquals(
                "GetRNG(NULL, 32) must return EFI_SUCCESS",
                UefiConstants.EFI_SUCCESS,
                ram.read64(dataBase + 0x120L));
            assertEquals(
                "GetRNG(unknown alg) must return EFI_UNSUPPORTED",
                UefiConstants.EFI_UNSUPPORTED,
                ram.read64(dataBase + 0x128L));
            assertEquals(
                "GetRNG(len=0) must return EFI_INVALID_PARAMETER",
                UefiConstants.EFI_INVALID_PARAMETER,
                ram.read64(dataBase + 0x130L));
            assertEquals(
                "GetRNG(out=NULL) must return EFI_INVALID_PARAMETER",
                UefiConstants.EFI_INVALID_PARAMETER,
                ram.read64(dataBase + 0x138L));

            byte[] rand1 = ram.readBytes(dataBase + 0x200L, 32);
            byte[] rand2 = ram.readBytes(dataBase + 0x240L, 32);
            assertFalse("First 32-byte RNG output must not be all zeros", Arrays.equals(rand1, new byte[32]));
            assertFalse("Second 32-byte RNG output must not be all zeros", Arrays.equals(rand2, new byte[32]));
            assertFalse("Two consecutive GetRNG calls must produce distinct entropy", Arrays.equals(rand1, rand2));

            arch.close();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
            isoFs.close();
        }
    }

    /**
     * Guarded live integration test booting the real unmodified {@code alpine-standard-3.25.0-riscv64.iso}
     * through real unmodified GNU GRUB 2.16 ({@code /EFI/BOOT/bootriscv64.efi}) -&gt; Linux 7.3.7-1-lts
     * PE32+ EFI stub -&gt; {@code ExitBootServices()} -&gt; {@code SetVirtualAddressMap()} -&gt; Linux kernel
     * under TCG-JIT v2. Skipped cleanly on machines where {@code /mnt/d/.../alpine-standard-3.25.0-riscv64.iso}
     * is not present.
     */
    @Test
    public void testLiveRealAlpineIsoBootsThroughUnmodifiedGrub2AndLinuxEfiStub() throws Exception {
        Assume.assumeTrue("Real Alpine ISO not present on host", REAL_ALPINE_ISO.isFile());
        Assume.assumeTrue("Native TCG-JIT v2 not available on host", NativeLoader.isAvailable());

        int ramSize = 256 * 1024 * 1024;
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramSize);
        NativeExecutionSession nativeSession = new NativeExecutionSession(ram.getBaseAddress(), ram.getSize());
        VirtioBlockDevice.FileBlockBackend isoBackend = new VirtioBlockDevice.FileBlockBackend(REAL_ALPINE_ISO, true);

        try {
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            SbiHandler sbi = new SbiHandler(clint, uart);
            VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, isoBackend);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());

            List<UefiFirmware.DriveDescriptor> drives = Collections
                .singletonList(new UefiFirmware.DriveDescriptor(0, isoBackend, true, REAL_ALPINE_ISO.getName()));
            UefiFirmware.BootCandidate cand = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Real Alpine ISO must be detected as UEFI-bootable", cand);
            assertEquals(ElToritoGptScanner.PartitionScheme.EL_TORITO, cand.espPartition.scheme);

            UefiFirmware uefi = UefiFirmware.boot(cand, drives, cpu, clint, uart);
            clint.attachCsrs(cpu.getCsrs());
            plic.updateCsrs(cpu.getCsrs());
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder consoleOut = new StringBuilder();
            long startWallMs = System.currentTimeMillis();
            long deadline = startWallMs + 20_000L;
            long postEbsSteps = 0L;
            long ecallSyncs = 0L;

            while (System.currentTimeMillis() < deadline && postEbsSteps < 400_000_000L) {
                if (uart.hasTxData()) {
                    consoleOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
                }
                NativeExecutionSession.SliceResult res = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);
                if (uefi.isBootServicesExited()) {
                    postEbsSteps += res.stepsExecuted;
                }
                if (res.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (res.exitCode == NativeCpuBridge.EXIT_SBI_ECALL) {
                    boolean wasEbs = uefi.isBootServicesExited();
                    if (uefi.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = uefi.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        } else if (act != UefiFirmware.Action.CONTINUE) {
                            break;
                        }
                    } else {
                        SbiHandler.Action act = sbi.handle(cpu);
                        if (act != SbiHandler.Action.CONTINUE) {
                            break;
                        }
                    }
                    ecallSyncs++;
                    if (!wasEbs && uefi.isBootServicesExited()) {
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (res.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else {
                    fail(
                        "Unexpected trap during real Alpine UEFI boot: exitCode=" + res.exitCode
                            + " pc=0x"
                            + Long.toHexString(cpu.getPc()));
                }
            }
            long elapsedMs = System.currentTimeMillis() - startWallMs;
            System.out.println(
                "[Alpine Live Boot] wallMs=" + elapsedMs
                    + " ecallSyncs="
                    + ecallSyncs
                    + " jitFlushes="
                    + nativeSession.getJitFlushCount()
                    + " jitBlocks="
                    + nativeSession.getJitCompiledBlocks());

            if (uart.hasTxData()) {
                consoleOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
            }
            String consoleText = consoleOut.toString();
            assertTrue("Expected VM POST banner in console output", consoleText.contains("OC-RISC-V UEFI Firmware"));
            assertTrue("Expected real GNU GRUB banner in console output", consoleText.contains("GNU GRUB"));
            assertTrue("Expected GRUB menu booting Linux lts", consoleText.contains("Booting `Linux lts'"));
            assertTrue("Expected Linux EFI stub to complete ExitBootServices()", uefi.isBootServicesExited());

            // Verify live Linux 7.3.7-1-lts kernel printk buffer in guest RAM.
            String dmesg = extractDmesgFromRam(ram, ramSize);
            assertTrue("Expected Linux version 7.3.7 in kernel dmesg", dmesg.contains("Linux version 7.3.7"));
            assertTrue("Expected EFI v2.10 by OC-RISC-V UEFI in dmesg", dmesg.contains("EFI v2.10 by OC-RISC-V UEFI"));
            assertTrue(
                "Expected efivars registration in dmesg",
                dmesg.contains("efivars: Registered efivars operations"));
            assertTrue("Expected ttyS0 16550A console enabled in dmesg", dmesg.contains("console [ttyS0] enabled"));
        } finally {
            ram.detachNativeHandle();
            nativeSession.close();
            isoBackend.close();
        }
    }

    /**
     * Guarded live integration test booting the real unmodified 4.48 GiB {@code debian-testing-riscv64-DVD-1.iso}
     * (&gt; 4 GiB / &gt; {@code Integer.MAX_VALUE}) through unmodified GNU GRUB2 ({@code /EFI/BOOT/BOOTRISCV64.EFI}),
     * loading {@code /boot/grub/grub.cfg} from the ISO 9660 volume, selecting the default {@code Install} entry,
     * and booting Debian's RISC-V64 Linux kernel EFI stub through {@code ExitBootServices()} under TCG-JIT v2.
     */
    @Test
    public void testLiveRealDebianIsoBootsThroughUnmodifiedGrub2AndLinuxEfiStub() throws Exception {
        Assume.assumeTrue("Real Debian ISO not present on host", REAL_DEBIAN_ISO.isFile());
        Assume.assumeTrue("Native TCG-JIT v2 not available on host", NativeLoader.isAvailable());

        assertTrue(
            "Expected Debian DVD ISO to exceed 4 GiB (got " + REAL_DEBIAN_ISO.length() + ")",
            REAL_DEBIAN_ISO.length() > (4L * 1024L * 1024L * 1024L));

        int ramSize = 256 * 1024 * 1024;
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramSize);
        NativeExecutionSession nativeSession = new NativeExecutionSession(ram.getBaseAddress(), ram.getSize());
        VirtioBlockDevice.FileBlockBackend isoBackend = new VirtioBlockDevice.FileBlockBackend(REAL_DEBIAN_ISO, true);

        try {
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            SbiHandler sbi = new SbiHandler(clint, uart);
            VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, isoBackend);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());

            List<UefiFirmware.DriveDescriptor> drives = Collections
                .singletonList(new UefiFirmware.DriveDescriptor(0, isoBackend, true, REAL_DEBIAN_ISO.getName()));
            UefiFirmware.BootCandidate cand = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Real Debian DVD ISO must be detected as UEFI-bootable", cand);
            assertEquals(ElToritoGptScanner.PartitionScheme.EL_TORITO, cand.espPartition.scheme);

            // Also verify the >4 GiB MBR 0xEF partition on Debian DVD is parsed cleanly without 32-bit overflow.
            boolean foundOver4GiBPartition = false;
            for (ElToritoGptScanner.PartitionInfo p : cand.scan.partitions) {
                if (p.byteOffset > 0xFFFF_FFFFL && p.esp) {
                    foundOver4GiBPartition = true;
                    ElToritoGptScanner.SliceBlockBackend highSlice = new ElToritoGptScanner.SliceBlockBackend(
                        isoBackend,
                        p.byteOffset,
                        p.byteLength,
                        true);
                    FatEspReader highFat = FatEspReader.open(highSlice);
                    assertNotNull("Expected valid FAT ESP beyond 4 GiB", highFat);
                    assertTrue(highFat.exists(UefiFirmware.DEFAULT_BOOT_EFI_PATH));
                }
            }
            assertTrue("Expected >4 GiB MBR ESP partition on Debian DVD ISO", foundOver4GiBPartition);

            UefiFirmware uefi = UefiFirmware.boot(cand, drives, cpu, clint, uart);
            clint.attachCsrs(cpu.getCsrs());
            plic.updateCsrs(cpu.getCsrs());
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder consoleOut = new StringBuilder();
            long startWallMs = System.currentTimeMillis();
            long deadline = startWallMs + 60_000L;
            long postEbsSteps = 0L;
            long ecallSyncs = 0L;
            boolean sentEnter = false;

            while (System.currentTimeMillis() < deadline && postEbsSteps < 500_000_000L) {
                if (uart.hasTxData()) {
                    consoleOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
                }
                if (!sentEnter && consoleOut.indexOf("GNU GRUB") >= 0 && consoleOut.indexOf("Install") >= 0) {
                    uart.pushRxByte('\r');
                    sentEnter = true;
                }
                NativeExecutionSession.SliceResult res = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);
                if (uefi.isBootServicesExited()) {
                    postEbsSteps += res.stepsExecuted;
                }
                if (res.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (res.exitCode == NativeCpuBridge.EXIT_SBI_ECALL) {
                    boolean wasEbs = uefi.isBootServicesExited();
                    if (uefi.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = uefi.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        } else if (act != UefiFirmware.Action.CONTINUE) {
                            break;
                        }
                    } else {
                        SbiHandler.Action act = sbi.handle(cpu);
                        if (act != SbiHandler.Action.CONTINUE) {
                            break;
                        }
                    }
                    ecallSyncs++;
                    if (!wasEbs && uefi.isBootServicesExited()) {
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (res.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else {
                    fail(
                        "Unexpected trap during real Debian UEFI boot: exitCode=" + res.exitCode
                            + " pc=0x"
                            + Long.toHexString(cpu.getPc())
                            + "\nConsole:\n"
                            + consoleOut);
                }
            }
            long elapsedMs = System.currentTimeMillis() - startWallMs;
            System.out.println(
                "[Debian Live Boot] wallMs=" + elapsedMs
                    + " ecallSyncs="
                    + ecallSyncs
                    + " jitFlushes="
                    + nativeSession.getJitFlushCount()
                    + " jitBlocks="
                    + nativeSession.getJitCompiledBlocks());

            if (uart.hasTxData()) {
                consoleOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
            }
            String consoleText = consoleOut.toString();
            String dmesg = extractDmesgFromRam(ram, ramSize);

            assertTrue(
                "Expected VM POST banner in Debian console output",
                consoleText.contains("OC-RISC-V UEFI Firmware"));
            assertTrue("Expected real GNU GRUB banner in Debian console output", consoleText.contains("GNU GRUB"));
            assertTrue("Expected Debian GRUB menu 'Install' entry", consoleText.contains("Install"));
            assertTrue("Expected Enter key sent to Debian GRUB menu", sentEnter);
            assertTrue(
                "Expected Debian Linux EFI stub to complete ExitBootServices(). Console:\n" + consoleText,
                uefi.isBootServicesExited());
            assertTrue(
                "Expected Linux kernel boot banner in Debian dmesg:\n" + dmesg,
                dmesg.contains("Linux version "));
            assertTrue(
                "Expected EFI v2.10 by OC-RISC-V UEFI in Debian dmesg:\n" + dmesg,
                dmesg.contains("EFI v2.10 by OC-RISC-V UEFI"));
            assertTrue(
                "Expected Debian initrd passed via UEFI LINUX_INITRD_MEDIA in dmesg:\n" + dmesg,
                dmesg.contains("efi: INITRD="));
            assertTrue(
                "Expected Debian grub.cfg command line in dmesg:\n" + dmesg,
                dmesg.contains("BOOT_IMAGE=/install/vmlinuz"));
        } finally {
            ram.detachNativeHandle();
            nativeSession.close();
            isoBackend.close();
        }
    }

    @Test
    public void testRamClampingAndLowRamPostWarnings() throws Exception {
        byte[] efiApp = buildSyntheticUefiTestAppPe();
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        byte[] isoBytes = buildHybridElToritoGptIso(fat12Esp);

        File isoFile = new File(this.tempDir, "clamped_ram_uefi.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(isoBytes);
        }

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        int prevMaxRam = OcRiscVConfig.maxRamBytes;
        OcRiscVConfig.enableNativeAccelerator = false;
        OcRiscVConfig.maxRamBytes = 16 * 1024 * 1024;
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            ReadOnlyFileSystem roFs = new ReadOnlyFileSystem(isoFs);
            UefiArchSimEnv env = new UefiArchSimEnv(roFs);
            RiscVArchitecture arch = env.createArchWithInstalledRam(256L * 1024L * 1024L);
            assertTrue(arch.initialize());
            assertEquals(256L * 1024L * 1024L, arch.getInstalledMemoryBytes());
            assertEquals(16 * 1024 * 1024, arch.getMemoryBytes());

            ExecutionResult res = runUntilStop(arch, 60);
            assertTrue("Expected clean shutdown, got: " + describe(res), res instanceof ExecutionResult.Shutdown);

            String screen = arch.getConsoleBridge()
                .getScreenText();
            String unwrapped = screen.replace("\n", "");
            assertTrue(
                "Expected RAM clamping warning in VM POST banner:\n" + screen,
                unwrapped
                    .contains("WARNING: Installed RAM (256 MiB) clamped to 16 MiB by config/ocriscv.cfg (maxRamMiB)"));
            assertTrue(
                "Expected low-RAM UEFI warning in VM POST banner:\n" + screen,
                unwrapped.contains(
                    "WARNING: Only 16 MiB RAM available; UEFI GRUB/Linux typically needs >= 64-256 MiB RAM."));
            arch.close();

            // With 64 MiB unclamped RAM, neither warning should appear.
            OcRiscVConfig.maxRamBytes = 1024 * 1024 * 1024;
            RiscVArchitecture arch64 = env.createArchWithInstalledRam(64L * 1024L * 1024L);
            assertTrue(arch64.initialize());
            assertEquals(64L * 1024L * 1024L, arch64.getInstalledMemoryBytes());
            assertEquals(64 * 1024 * 1024, arch64.getMemoryBytes());
            ExecutionResult res64 = runUntilStop(arch64, 60);
            assertTrue(
                "Expected clean shutdown for 64 MiB, got: " + describe(res64),
                res64 instanceof ExecutionResult.Shutdown);
            String screen64 = arch64.getConsoleBridge()
                .getScreenText();
            assertFalse("Did not expect clamping warning at 64 MiB:\n" + screen64, screen64.contains("clamped to"));
            assertFalse(
                "Did not expect low-RAM warning at 64 MiB:\n" + screen64,
                screen64.contains("Only 64 MiB RAM available"));
            arch64.close();
        } finally {
            OcRiscVConfig.maxRamBytes = prevMaxRam;
            OcRiscVConfig.enableNativeAccelerator = prevNative;
            isoFs.close();
        }
    }

    @Test
    public void testRiscVArchitectureVirtioNetGatingAndCleanClose() throws Exception {
        byte[] efiApp = buildSyntheticUefiTestAppPe();
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        byte[] isoBytes = buildHybridElToritoGptIso(fat12Esp);

        File isoFile = new File(this.tempDir, "virtionet_gating_uefi.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(isoBytes);
        }

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        boolean prevLan = OcRiscVConfig.enableInGameVirtualLan;
        OcRiscVConfig.enableNativeAccelerator = false;
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            ReadOnlyFileSystem roFs = new ReadOnlyFileSystem(isoFs);

            // 1. Without OC Internet Card -> VirtIO-Net must NOT be attached or advertised (even with Virtual LAN on).
            OcRiscVConfig.enableInGameVirtualLan = true;
            UefiArchSimEnv envNoCard = new UefiArchSimEnv(roFs);
            RiscVArchitecture archNoCard = envNoCard.createArch(32 * 1024 * 1024);
            assertTrue(archNoCard.initialize());
            ExecutionResult resNoCard = runUntilStop(archNoCard, 60);
            assertTrue(
                "Expected clean shutdown without Internet Card, got: " + describe(resNoCard),
                resNoCard instanceof ExecutionResult.Shutdown);
            assertFalse("VirtIO-Net must not be attached without OC Internet Card", archNoCard.isVirtioNetAttached());
            String screenNoCard = archNoCard.getConsoleBridge()
                .getScreenText();
            assertFalse(
                "POST banner must not list VirtIO-Net without card:\n" + screenNoCard,
                screenNoCard.contains("VirtIO-Net:"));
            archNoCard.close();

            // 2a. With OC Internet Card installed, OC TCP & HTTP disabled, and Virtual LAN disabled -> link DOWN.
            OcRiscVConfig.enableInGameVirtualLan = false;
            UefiArchSimEnv envDisabledCard = new UefiArchSimEnv(roFs, true, false, false);
            RiscVArchitecture archDisabled = envDisabledCard.createArch(32 * 1024 * 1024);
            assertTrue(archDisabled.initialize());
            ExecutionResult resDisabled = runUntilStop(archDisabled, 60);
            assertTrue(
                "Expected clean shutdown with disabled Internet Card, got: " + describe(resDisabled),
                resDisabled instanceof ExecutionResult.Shutdown);
            assertFalse(
                "VirtIO-Net must not be attached when OC disables TCP & HTTP and Virtual LAN is disabled",
                archDisabled.isVirtioNetAttached());
            archDisabled.close();

            // 2b. With OC Internet Card installed, OC TCP & HTTP disabled, and Virtual LAN enabled -> LAN-only link UP,
            //     external Internet strictly disabled!
            OcRiscVConfig.enableInGameVirtualLan = true;
            UefiArchSimEnv envLanOnly = new UefiArchSimEnv(roFs, true, false, false);
            RiscVArchitecture archLanOnly = envLanOnly.createArch(32 * 1024 * 1024);
            assertTrue(archLanOnly.initialize());
            ExecutionResult resLanOnly = runUntilStop(archLanOnly, 60);
            assertTrue(
                "Expected clean shutdown with LAN-only Internet Card, got: " + describe(resLanOnly),
                resLanOnly instanceof ExecutionResult.Shutdown);
            assertTrue(
                "VirtIO-Net link must be up for in-game Virtual LAN when Internet Card is installed",
                archLanOnly.isVirtioNetAttached());
            RiscVArchitecture.NetworkDiagnostics lanOnlyDiag = archLanOnly.getNetworkDiagnostics();
            assertNotNull(lanOnlyDiag);
            assertFalse("External Internet access must remain strictly blocked when OC disables TCP & HTTP",
                lanOnlyDiag.isExternalActive());
            archLanOnly.close();

            // 3. With OC Internet Card installed & enabled -> VirtIO-Net attached, in POST banner, closed cleanly.
            UefiArchSimEnv envWithCard = new UefiArchSimEnv(roFs, true, true, true);
            RiscVArchitecture archWithCard = envWithCard.createArch(32 * 1024 * 1024);
            assertTrue(archWithCard.initialize());
            ExecutionResult resWithCard = runUntilStop(archWithCard, 60);
            assertTrue(
                "Expected clean shutdown with Internet Card, got: " + describe(resWithCard),
                resWithCard instanceof ExecutionResult.Shutdown);
            assertTrue("VirtIO-Net MUST be attached with OC Internet Card", archWithCard.isVirtioNetAttached());
            assertNotNull(archWithCard.getVirtioNet());
            assertEquals(
                VirtioNetDevice.BASE_ADDR,
                archWithCard.getVirtioNet()
                    .getBaseAddress());
            assertEquals(
                VirtioNetDevice.IRQ_NUM,
                archWithCard.getVirtioNet()
                    .getIrqNumber());
            String expectedMac = OcModemBridge.formatMac(UserModeNetStack.deriveVmMac("comp-1"));
            assertEquals(expectedMac, OcModemBridge.formatMac(archWithCard.getVirtioNet()
                .getMacAddress()));
            String screenWithCard = archWithCard.getConsoleBridge()
                .getScreenText()
                .replace("\n", "");
            assertTrue(
                "POST banner must advertise VirtIO-Net with deterministic per-VM MAC " + expectedMac + ":\n"
                    + screenWithCard,
                screenWithCard.contains("VirtIO-Net: eth0 (MAC " + expectedMac + ", OC Internet Card)"));
            archWithCard.close();
            assertFalse("VirtIO-Net must be cleared on close()", archWithCard.isVirtioNetAttached());
        } finally {
            OcRiscVConfig.enableInGameVirtualLan = prevLan;
            OcRiscVConfig.enableNativeAccelerator = prevNative;
            isoFs.close();
        }
    }

    @Test
    public void testLiveAlpineUefiBootWithVirtioNetDeviceAttached() throws Exception {
        Assume.assumeTrue("Real Alpine ISO not present on host", REAL_ALPINE_ISO.isFile());
        Assume.assumeTrue("Native TCG-JIT v2 not available on host", NativeLoader.isAvailable());

        int ramSize = 256 * 1024 * 1024;
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramSize);
        NativeExecutionSession nativeSession = new NativeExecutionSession(ram.getBaseAddress(), ram.getSize());
        VirtioBlockDevice.FileBlockBackend isoBackend = new VirtioBlockDevice.FileBlockBackend(REAL_ALPINE_ISO, true);
        NetAccessPolicy offlineDenyAll = new NetAccessPolicy() {

            @Override
            public boolean isTcpAllowed(java.net.InetAddress addr, int port) {
                return false;
            }

            @Override
            public boolean isUdpAllowed(java.net.InetAddress addr, int port) {
                return false;
            }

            @Override
            public boolean isDnsAllowed(String hostname) {
                return false;
            }
        };
        UserModeNetStack netStack = new UserModeNetStack(offlineDenyAll, VirtioNetDevice.DEFAULT_MAC);
        VirtioNetDevice vnet = null;

        try {
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            SbiHandler sbi = new SbiHandler(clint, uart);
            VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, isoBackend);
            vnet = new VirtioNetDevice(ram, plic, netStack, VirtioNetDevice.DEFAULT_MAC);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk);
            bus.registerDevice(vnet);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());

            List<UefiFirmware.DriveDescriptor> drives = Collections
                .singletonList(new UefiFirmware.DriveDescriptor(0, isoBackend, true, REAL_ALPINE_ISO.getName()));
            UefiFirmware.BootCandidate cand = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Real Alpine ISO must be detected as UEFI-bootable", cand);

            UefiFirmware uefi = UefiFirmware.boot(
                cand,
                drives,
                cpu,
                clint,
                uart,
                ramSize,
                UefiFirmware.DEFAULT_CONSOLE_COLS,
                UefiFirmware.DEFAULT_CONSOLE_ROWS,
                true,
                VirtioNetDevice.DEFAULT_MAC);
            clint.attachCsrs(cpu.getCsrs());
            plic.updateCsrs(cpu.getCsrs());
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder consoleOut = new StringBuilder();
            long deadline = System.currentTimeMillis() + 20_000L;
            long postEbsSteps = 0L;

            while (System.currentTimeMillis() < deadline && postEbsSteps < 400_000_000L) {
                if (uart.hasTxData()) {
                    consoleOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
                }
                NativeExecutionSession.SliceResult res = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);
                vnet.poll();
                if (uefi.isBootServicesExited()) {
                    postEbsSteps += res.stepsExecuted;
                }
                if (res.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (res.exitCode == NativeCpuBridge.EXIT_SBI_ECALL) {
                    boolean wasEbs = uefi.isBootServicesExited();
                    if (uefi.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = uefi.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        } else if (act != UefiFirmware.Action.CONTINUE) {
                            break;
                        }
                    } else {
                        SbiHandler.Action act = sbi.handle(cpu);
                        if (act != SbiHandler.Action.CONTINUE) {
                            break;
                        }
                    }
                    if (!wasEbs && uefi.isBootServicesExited()) {
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (res.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else {
                    fail(
                        "Unexpected trap during Alpine+VirtioNet UEFI boot: exitCode=" + res.exitCode
                            + " pc=0x"
                            + Long.toHexString(cpu.getPc()));
                }
            }
            if (uart.hasTxData()) {
                consoleOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
            }

            String consoleText = consoleOut.toString();
            assertTrue(
                "Expected VirtIO-Net in Alpine VM POST banner:\n" + consoleText,
                consoleText.contains("VirtIO-Net: eth0 (MAC 52:54:00:12:34:56, OC Internet Card)"));
            assertTrue("Expected Alpine EFI stub ExitBootServices() with VirtIO-Net", uefi.isBootServicesExited());
            String dmesg = extractDmesgFromRam(ram, ramSize);
            assertTrue("Expected Linux version 7.3.7 in dmesg with VirtIO-Net", dmesg.contains("Linux version 7.3.7"));
            assertTrue(
                "Expected ttyS0 16550A console enabled in dmesg with VirtIO-Net",
                dmesg.contains("console [ttyS0] enabled"));
        } finally {
            if (vnet != null) {
                vnet.close();
            } else {
                netStack.close();
            }
            ram.detachNativeHandle();
            nativeSession.close();
            isoBackend.close();
        }
    }

    @Test
    public void testOver4GiB64BitSliceAndPartitionLbaMath() throws Exception {
        final long diskSize = 5L * 1024L * 1024L * 1024L; // 5 GiB (> Integer.MAX_VALUE and > 0xFFFFFFFFL)
        final long espLba512 = 9_162_720L; // Exact Debian DVD MBR ESP LBA -> 4,691,312,640 bytes (> 4 GiB)
        final long espByteOff = espLba512 * BLK_SECTOR;

        byte[] efiPayload = "OVER_4GIB_BOOTRISCV64_OK".getBytes(StandardCharsets.US_ASCII);
        final byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiPayload);
        final byte[] mbr = new byte[BLK_SECTOR];
        mbr[510] = 0x55;
        mbr[511] = (byte) 0xAA;
        int pOff = 446;
        mbr[pOff + 4] = (byte) 0xEF;
        putU32LE(mbr, pOff + 8, (int) espLba512);
        putU32LE(mbr, pOff + 12, fat12Esp.length / BLK_SECTOR);

        VirtioBlockDevice.BlockBackend sparse5GiB = new VirtioBlockDevice.BlockBackend() {

            @Override
            public long getSizeBytes() {
                return diskSize;
            }

            @Override
            public boolean isReadOnly() {
                return true;
            }

            @Override
            public void read(long offset, byte[] dst, int dstOff, int len) throws IOException {
                if (offset < 0L || len < 0 || offset > diskSize || (long) len > diskSize - offset) {
                    throw new IOException("out of bounds");
                }
                for (int i = 0; i < len; i++) {
                    long pos = offset + i;
                    if (pos < mbr.length) {
                        dst[dstOff + i] = mbr[(int) pos];
                    } else if (pos >= espByteOff && pos < espByteOff + fat12Esp.length) {
                        dst[dstOff + i] = fat12Esp[(int) (pos - espByteOff)];
                    } else {
                        dst[dstOff + i] = 0;
                    }
                }
            }

            @Override
            public void write(long offset, byte[] src, int srcOff, int len) throws IOException {
                throw new IOException("read-only");
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        ElToritoGptScanner.ScanResult scan = ElToritoGptScanner.scan(sparse5GiB);
        assertTrue(scan.hasMbr);
        assertNotNull("Expected MBR ESP above 4 GiB", scan.preferredEsp);
        assertEquals(espLba512, scan.preferredEsp.startLba);
        assertEquals(espByteOff, scan.preferredEsp.byteOffset);
        assertEquals((long) fat12Esp.length, scan.preferredEsp.byteLength);

        ElToritoGptScanner.SliceBlockBackend slice = new ElToritoGptScanner.SliceBlockBackend(
            sparse5GiB,
            scan.preferredEsp.byteOffset,
            scan.preferredEsp.byteLength,
            true);
        FatEspReader fat = FatEspReader.open(slice);
        assertNotNull("Expected valid FAT12 ESP above 4 GiB", fat);
        assertArrayEquals(efiPayload, fat.readFile(UefiFirmware.DEFAULT_BOOT_EFI_PATH, 1024 * 1024));

        // Verify overflow-resistant bounds check on SliceBlockBackend.
        try {
            new ElToritoGptScanner.SliceBlockBackend(sparse5GiB, Long.MAX_VALUE - 16L, 64L, true);
            fail("Expected IllegalArgumentException for overflowing baseOffset + sliceLength");
        } catch (IllegalArgumentException expected) {}
        try {
            slice.read(Long.MAX_VALUE - 4L, new byte[16], 0, 16);
            fail("Expected IOException for overflowing offset + len");
        } catch (IOException expected) {}
    }

    @Test
    public void testUefiLiveIsoLoadOptionsPatchingAndStartImageIntegration() throws Exception {
        // 1. Alpine Live ISO (no root=, has modules= without console=) -> adds virtio_mmio,virtio_console,
        // virtio_scsi,sr_mod,isofs AND console=ttyS0 console=hvc0 (built-in ttyS0 MUST precede hvc0!).
        String isoNoConsole = UefiFirmware
            .patchLiveIsoLoadOptions("vmlinuz-lts modules=loop,squashfs,sd-mod,usb-storage quiet");
        assertEquals(
            "vmlinuz-lts modules=loop,squashfs,sd-mod,usb-storage,virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs quiet console=ttyS0 console=hvc0",
            isoNoConsole);
        assertTrue(
            "console=ttyS0 must precede console=hvc0: " + isoNoConsole,
            isoNoConsole.indexOf("console=ttyS0") >= 0
                && isoNoConsole.indexOf("console=ttyS0") < isoNoConsole.indexOf("console=hvc0"));

        // 2. Alpine Live ISO (no root=, has modules= AND console=ttyS0,115200) -> NEVER strips console=ttyS0,*;
        // keeps built-in console=ttyS0,115200 first and appends console=hvc0!
        String isoWithTtyS0 = UefiFirmware
            .patchLiveIsoLoadOptions("vmlinuz-lts modules=loop,squashfs quiet console=ttyS0,115200");
        assertEquals(
            "vmlinuz-lts modules=loop,squashfs,virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs quiet console=ttyS0,115200 console=hvc0",
            isoWithTtyS0);
        assertTrue(isoWithTtyS0.indexOf("console=ttyS0,115200") < isoWithTtyS0.indexOf("console=hvc0"));

        // 2b. Alpine Live ISO that already had both console=ttyS0 and console=hvc0 -> keeps BOTH in order!
        String isoBothConsoles = UefiFirmware
            .patchLiveIsoLoadOptions("vmlinuz-lts modules=loop,squashfs console=ttyS0 console=hvc0");
        assertEquals(
            "vmlinuz-lts modules=loop,squashfs,virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs console=ttyS0 console=hvc0",
            isoBothConsoles);

        // 2c. Alpine Live ISO with console=hvc0 alone -> inserts built-in console=ttyS0 BEFORE console=hvc0!
        String isoHvcOnly = UefiFirmware.patchLiveIsoLoadOptions("vmlinuz-lts modules=loop,squashfs console=hvc0");
        assertEquals(
            "vmlinuz-lts modules=loop,squashfs,virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs console=ttyS0 console=hvc0",
            isoHvcOnly);

        // 2d. Alpine Live ISO with reversed console=hvc0 console=ttyS0 -> reorders console=ttyS0 before console=hvc0!
        String isoReversed = UefiFirmware
            .patchLiveIsoLoadOptions("vmlinuz-lts modules=loop,squashfs console=hvc0 console=ttyS0");
        assertEquals(
            "vmlinuz-lts modules=loop,squashfs,virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs console=ttyS0 console=hvc0",
            isoReversed);

        // 3. Non-Alpine Live ISO (no root=, has console=ttyS0 without modules=) -> keeps console=ttyS0 + appends
        // console=hvc0.
        String isoConsoleOnly = UefiFirmware.patchLiveIsoLoadOptions("vmlinuz-lts console=ttyS0");
        assertEquals("vmlinuz-lts console=ttyS0 console=hvc0", isoConsoleOnly);

        // 4. Already has virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs and console=ttyS0 console=hvc0 ->
        // idempotent!
        assertEquals(isoNoConsole, UefiFirmware.patchLiveIsoLoadOptions(isoNoConsole));
        assertEquals(isoWithTtyS0, UefiFirmware.patchLiveIsoLoadOptions(isoWithTtyS0));
        assertEquals(isoBothConsoles, UefiFirmware.patchLiveIsoLoadOptions(isoBothConsoles));
        assertEquals(isoHvcOnly, UefiFirmware.patchLiveIsoLoadOptions(isoHvcOnly));
        assertEquals(isoReversed, UefiFirmware.patchLiveIsoLoadOptions(isoReversed));

        // 4b. RiscVArchitecture.ALPINE_DEFAULT_BOOTARGS MUST emit console=ttyS0 before console=hvc0 (and before
        // earlycon=sbi) plus virtio_mmio and isofs!
        int defTty = RiscVArchitecture.ALPINE_DEFAULT_BOOTARGS.indexOf("console=ttyS0");
        int defHvc = RiscVArchitecture.ALPINE_DEFAULT_BOOTARGS.indexOf("console=hvc0");
        int defEarly = RiscVArchitecture.ALPINE_DEFAULT_BOOTARGS.indexOf("earlycon=sbi");
        assertTrue("ALPINE_DEFAULT_BOOTARGS must include console=ttyS0", defTty >= 0);
        assertTrue("ALPINE_DEFAULT_BOOTARGS must include console=hvc0", defHvc >= 0);
        assertTrue("ALPINE_DEFAULT_BOOTARGS must place console=ttyS0 before console=hvc0", defTty < defHvc);
        assertTrue("ALPINE_DEFAULT_BOOTARGS must place console=hvc0 before earlycon=sbi", defHvc < defEarly);
        assertTrue(RiscVArchitecture.ALPINE_DEFAULT_BOOTARGS.contains("virtio_mmio"));
        assertTrue(RiscVArchitecture.ALPINE_DEFAULT_BOOTARGS.contains("isofs"));

        // 5. Installed HDD cmdlines specifying root= MUST remain 100% untouched!
        String hddUuid = "vmlinuz-lts root=UUID=abcd-1234 modules=sd-mod,usb-storage,ext4 quiet rootfstype=ext4 console=ttyS0,9600";
        assertEquals(hddUuid, UefiFirmware.patchLiveIsoLoadOptions(hddUuid));
        String hddDev = "vmlinuz-lts root=/dev/vda3 console=ttyS0";
        assertEquals(hddDev, UefiFirmware.patchLiveIsoLoadOptions(hddDev));

        // 6. Non-Linux EFI app options / unrelated args remain 100% untouched!
        String efiPath = "\\EFI\\BOOT\\BOOTRISCV64.EFI";
        assertEquals(efiPath, UefiFirmware.patchLiveIsoLoadOptions(efiPath));
        String debianArgs = "BOOT_IMAGE=/install/vmlinuz --- quiet";
        assertEquals(debianArgs, UefiFirmware.patchLiveIsoLoadOptions(debianArgs));

        // 7. End-to-end BS->LoadImage + BS->StartImage integration test in UefiFirmware:
        // Parent PE32+ loads child PE32+, writes LoadOptions into child's EFI_LOADED_IMAGE_PROTOCOL,
        // calls BS->StartImage; child reads its own LoadOptions back and records pointer/size in RAM.
        String liveObserved = runStartImageLoadOptionsCase("vmlinuz-lts modules=loop,squashfs console=ttyS0", true);
        assertEquals(
            "vmlinuz-lts modules=loop,squashfs,virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs console=ttyS0 console=hvc0",
            liveObserved);

        // Without VirtIO-Console in DTB, console=ttyS0 must NOT be stripped or replaced with console=hvc0!
        String liveNoHvc = runStartImageLoadOptionsCase("vmlinuz-lts modules=loop,squashfs quiet", false);
        assertEquals(
            "vmlinuz-lts modules=loop,squashfs,virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs quiet",
            liveNoHvc);

        String hddObserved = runStartImageLoadOptionsCase(hddUuid, true);
        assertEquals(hddUuid, hddObserved);
    }

    @Test
    public void testLiveRealAlpineIsoWithVirtioConsoleBootsThroughSwitchRootOnHvc0() throws Exception {
        Assume.assumeTrue("Real Alpine ISO not present on host", REAL_ALPINE_ISO.isFile());
        Assume.assumeTrue("Native TCG-JIT v2 not available on host", NativeLoader.isAvailable());

        final int ramSize = 256 * 1024 * 1024;
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramSize);
        NativeExecutionSession nativeSession = new NativeExecutionSession(RamMemory.RAM_BASE, ramSize);
        VirtioBlockDevice.FileBlockBackend isoBackend = new VirtioBlockDevice.FileBlockBackend(REAL_ALPINE_ISO, true);
        try {
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            VirtioConsoleDevice vcon = new VirtioConsoleDevice(ram, plic);
            vcon.setSize(200, 75);
            SbiHandler sbi = new SbiHandler(clint, uart);
            VirtioScsiDevice vscsi = new VirtioScsiDevice(ram, plic);
            vscsi.attachTarget(0, VirtioScsiDevice.TargetKind.OPTICAL, isoBackend, "Optical CD-ROM  ", "alpine", false);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vcon);
            bus.registerDevice(vscsi);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());

            List<UefiFirmware.DriveDescriptor> drives = Collections.singletonList(
                UefiFirmware.DriveDescriptor.scsi(0, isoBackend, true, false, REAL_ALPINE_ISO.getName()));
            UefiFirmware.BootCandidate cand = UefiFirmware.findBootableEfi(drives);
            assertNotNull(cand);

            UefiFirmware uefi;
            DeviceTreeBuilder.setThreadDefaultVirtioConsole(true);
            DeviceTreeBuilder.setThreadDefaultVirtioScsi(true);
            try {
                uefi = UefiFirmware.boot(cand, drives, cpu, clint, uart);
            } finally {
                DeviceTreeBuilder.setThreadDefaultVirtioConsole(false);
                DeviceTreeBuilder.setThreadDefaultVirtioScsi(false);
            }
            clint.attachCsrs(cpu.getCsrs());
            plic.updateCsrs(cpu.getCsrs());
            nativeSession.pushCpuStateToNative(cpu);

            final StringBuilder hvcOut = new StringBuilder();
            vcon.setTxListener(new VirtioConsoleDevice.TxListener() {

                @Override
                public void onGuestTxBytes(byte[] bytes, int offset, int length) {
                    synchronized (hvcOut) {
                        hvcOut.append(new String(bytes, offset, length, StandardCharsets.ISO_8859_1));
                    }
                }
            });
            StringBuilder uartOut = new StringBuilder();
            long deadline = System.currentTimeMillis() + 60_000L;
            long postEbsSteps = 0L;
            boolean reachedUserspaceOnHvc0 = false;
            while (System.currentTimeMillis() < deadline && postEbsSteps < 6_000_000_000L) {
                if (uart.hasTxData()) {
                    uartOut.append(new String(uart.drainTxBytes(), StandardCharsets.ISO_8859_1));
                }
                String hvcStr;
                synchronized (hvcOut) {
                    hvcStr = hvcOut.toString();
                }
                if (hvcStr.contains("OpenRC") || hvcStr.contains("Welcome to Alpine")
                    || hvcStr.contains("localhost login:")) {
                    reachedUserspaceOnHvc0 = true;
                    break;
                }
                if (hvcStr.contains("switch_root: can't execute '/sbin/init'") || hvcStr.contains("Kernel panic")) {
                    fail("Regression: Alpine Live ISO hit switch_root kernel panic!\nhvc0:\n" + hvcStr);
                }

                NativeExecutionSession.SliceResult res = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);
                vscsi.poll();
                if (uefi.isBootServicesExited()) {
                    postEbsSteps += res.stepsExecuted;
                }
                if (res.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (res.exitCode == NativeCpuBridge.EXIT_SBI_ECALL) {
                    boolean wasEbs = uefi.isBootServicesExited();
                    if (uefi.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = uefi.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        } else if (act != UefiFirmware.Action.CONTINUE) {
                            break;
                        }
                    } else {
                        SbiHandler.Action act = sbi.handle(cpu);
                        if (act != SbiHandler.Action.CONTINUE) {
                            break;
                        }
                    }
                    if (!wasEbs && uefi.isBootServicesExited()) {
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (res.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else {
                    fail("Unexpected trap during Alpine+VirtioConsole UEFI boot: exitCode=" + res.exitCode);
                }
            }
            assertTrue("Alpine EFI stub must complete ExitBootServices()", uefi.isBootServicesExited());
            String dmesg = extractDmesgFromRam(ram, ramSize);
            int idxTty = dmesg.indexOf("console=ttyS0");
            int idxHvc = dmesg.indexOf("console=hvc0");
            assertTrue("Expected console=ttyS0 in Linux cmdline:\n" + dmesg, idxTty >= 0);
            assertTrue("Expected console=hvc0 in Linux cmdline:\n" + dmesg, idxHvc >= 0);
            assertTrue("console=ttyS0 must precede console=hvc0 in Linux cmdline:\n" + dmesg, idxTty < idxHvc);
            String finalHvc;
            synchronized (hvcOut) {
                finalHvc = hvcOut.toString();
            }
            String allOut = uartOut.toString() + "\n" + finalHvc;
            assertFalse(
                "Must NEVER hit switch_root /sbin/init panic:\n" + allOut,
                allOut.contains("switch_root: can't execute '/sbin/init'"));
            assertFalse("Must NEVER hit kernel panic:\n" + allOut, allOut.contains("Kernel panic"));
            assertTrue(
                "Expected Alpine Live ISO to pass switch_root and reach OpenRC/userspace on /dev/hvc0!\nhvc0:\n"
                    + finalHvc
                    + "\nuart:\n"
                    + uartOut,
                reachedUserspaceOnHvc0);
        } finally {
            ram.detachNativeHandle();
            nativeSession.close();
            isoBackend.close();
        }
    }

    @Test
    public void testUefiConInDecodesF1ThroughF12Ss3AndSpecialKeys() throws Exception {
        // Synthetic PE32+ UEFI app that reads 20 EFI_INPUT_KEY structs from ST->ConIn->ReadKeyStroke
        // into .data[0..79], then shuts down cleanly via RS->ResetSystem(SHUTDOWN).
        final int expectedCount = 20;
        byte[] data = new byte[256];
        RvAsm a = new RvAsm();
        a.mv(9, 11); // s1 = SystemTable
        a.ld(18, 9, 0x30); // s2 = ST->ConIn
        a.ld(19, 9, 0x58); // s3 = ST->RuntimeServices
        int auipcPos = a.size();
        int dataRel = 0x1000 - auipcPos;
        int hi = (dataRel + 0x800) & ~0xFFF;
        int lo = dataRel - hi;
        a.auipc(21, hi);
        a.addi(21, 21, lo); // s5 = .data base
        for (int i = 0; i < expectedCount; i++) {
            a.mv(10, 18); // a0 = ConIn
            a.addi(11, 21, i * 4); // a1 = &data[i * 4]
            a.ld(5, 18, 0x08); // t0 = ConIn->ReadKeyStroke
            a.jalr(1, 5, 0);
        }
        a.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 0, 0);
        a.ld(5, 19, 0x68);
        a.jalr(1, 5, 0);

        byte[] pe = buildSyntheticPe32Plus(0L, a.toBytes(), data, null);
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 16 * 1024 * 1024);
        PhysicalBus bus = new PhysicalBus(ram);
        SysconDevice syscon = new SysconDevice();
        ClintDevice clint = new ClintDevice();
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);
        bus.registerDevice(syscon);
        bus.registerDevice(clint);
        bus.registerDevice(plic);
        bus.registerDevice(uart);

        RiscVCpu cpu = new RiscVCpu(bus);
        clint.attachCsrs(cpu.getCsrs());

        // Push F1..F12 (SS3 + CSI tilde), Insert, Delete, PgUp, PgDn, Home, End, SS3 Up, standalone ESC!
        String[] seqs = new String[] { "\033OP", "\033OQ", "\033OR", "\033OS", "\033[15~", "\033[17~", "\033[18~",
            "\033[19~", "\033[20~", "\033[21~", "\033[23~", "\033[24~", "\033[2~", "\033[3~", "\033[5~", "\033[6~",
            "\033[1~", "\033[4~", "\033OA", "\033" };
        int[] expectedScans = new int[] { UefiConstants.SCAN_F1, UefiConstants.SCAN_F2, UefiConstants.SCAN_F3,
            UefiConstants.SCAN_F4, UefiConstants.SCAN_F5, UefiConstants.SCAN_F6, UefiConstants.SCAN_F7,
            UefiConstants.SCAN_F8, UefiConstants.SCAN_F9, UefiConstants.SCAN_F10, UefiConstants.SCAN_F11,
            UefiConstants.SCAN_F12, UefiConstants.SCAN_INSERT, UefiConstants.SCAN_DELETE, UefiConstants.SCAN_PAGE_UP,
            UefiConstants.SCAN_PAGE_DOWN, UefiConstants.SCAN_HOME, UefiConstants.SCAN_END, UefiConstants.SCAN_UP,
            UefiConstants.SCAN_ESC };
        assertEquals(expectedCount, seqs.length);
        for (int i = 0; i < seqs.length; i++) {
            uart.pushRxBytes(seqs[i].getBytes(StandardCharsets.ISO_8859_1));
        }

        UefiFirmware.BootCandidate cand = UefiFirmware.createStandaloneBootCandidate(pe, "/EFI/BOOT/KEYTEST.EFI");
        UefiFirmware fw = UefiFirmware
            .boot(cand, Collections.<UefiFirmware.DriveDescriptor>emptyList(), cpu, clint, uart);

        boolean shutdown = false;
        for (int step = 0; step < 50_000; step++) {
            RiscVCpu.StepOutcome r = cpu.step();
            if (r == RiscVCpu.StepOutcome.ECALL || r == RiscVCpu.StepOutcome.SBI_ECALL) {
                UefiFirmware.Action act = fw.handleEcall(cpu);
                if (act == UefiFirmware.Action.SHUTDOWN) {
                    shutdown = true;
                    break;
                }
            } else if (r == RiscVCpu.StepOutcome.UNHANDLED_TRAP) {
                throw new AssertionError("Unhandled trap: " + cpu.getLastUnhandledTrap());
            }
        }
        assertTrue("Key test EFI app must reach shutdown", shutdown);
        long dataBase = cpu.getReg(21); // s5
        for (int i = 0; i < expectedCount; i++) {
            int scan = ram.read16(dataBase + (long) i * 4L) & 0xFFFF;
            int uni = ram.read16(dataBase + (long) i * 4L + 2L) & 0xFFFF;
            assertEquals("Mismatch at key index " + i, expectedScans[i], scan);
            assertEquals("Expected unicodeChar == 0 for special key " + i, 0, uni);
        }
    }

    @Test
    public void testElToritoNon2048AlignedFatEspFinalSectorsReadableViaBlockIo() throws Exception {
        // Build a synthetic PE32+ UEFI app that queries LoadedImage->DeviceHandle's EFI_BLOCK_IO_PROTOCOL,
        // records BlockSize (s6) and LastBlock (s7), reads the VERY LAST block into .data[0x100..0x2FF]
        // (storing status in s8), and attempts an out-of-range read at LastBlock+1 (storing status in s9).
        byte[] data = new byte[2048];
        System.arraycopy(UefiConstants.GUID_LOADED_IMAGE.bytes, 0, data, 0x00, 16);
        System.arraycopy(UefiConstants.GUID_BLOCK_IO.bytes, 0, data, 0x10, 16);

        RvAsm a = new RvAsm();
        a.mv(8, 10); // s0 = ImageHandle
        a.mv(9, 11); // s1 = SystemTable
        a.ld(18, 9, 0x60); // s2 = BS
        a.ld(19, 9, 0x58); // s3 = RS
        int auipcPos = a.size();
        int dataRel = 0x1000 - auipcPos;
        int hi = (dataRel + 0x800) & ~0xFFF;
        int lo = dataRel - hi;
        a.auipc(21, hi);
        a.addi(21, 21, lo); // s5 = .data base

        // 1. BS->HandleProtocol(ImageHandle, &GUID_LOADED_IMAGE, &data[0x40])
        a.mv(10, 8);
        a.addi(11, 21, 0x00);
        a.addi(12, 21, 0x40);
        a.ld(5, 18, 0x98);
        a.jalr(1, 5, 0);

        // 2. deviceHandle = li->DeviceHandle (+0x18); BS->HandleProtocol(deviceHandle, &GUID_BLOCK_IO, &data[0x48])
        a.ld(20, 21, 0x40); // s4 = li
        a.ld(10, 20, UefiConstants.LI_OFF_DEVICE_HANDLE);
        a.addi(11, 21, 0x10);
        a.addi(12, 21, 0x48);
        a.ld(5, 18, 0x98);
        a.jalr(1, 5, 0);

        // 3. s4 = blkIo; t1 = blkIo->Media (+0x08);
        // t2 (x7) = MediaId (lw +0x00); s6 (x22) = BlockSize (lw +0x0C); s7 (x23) = LastBlock (ld +0x18)
        a.ld(20, 21, 0x48); // s4 = blkIo
        a.ld(6, 20, 0x08); // t1 = Media
        a.emit((0x000 << 20) | (6 << 15) | (2 << 12) | (7 << 7) | 0x03); // lw t2(7), 0(t1)
        a.emit((0x00C << 20) | (6 << 15) | (2 << 12) | (22 << 7) | 0x03); // lw s6(22), 12(t1)
        a.ld(23, 6, 0x18); // ld s7(23), 24(t1)

        // 4. ReadBlocks(blkIo, MediaId, LastBlock, BlockSize, &data[0x100]) -> s8 (x24) = status
        a.mv(10, 20);
        a.mv(11, 7);
        a.mv(12, 23);
        a.mv(13, 22);
        a.addi(14, 21, 0x100);
        a.ld(5, 20, 0x18); // blkIo->ReadBlocks
        a.jalr(1, 5, 0);
        a.mv(24, 10); // s8 = lastBlockReadStatus

        // 5. ReadBlocks(blkIo, MediaId, LastBlock + 1, BlockSize, &data[0x100]) -> s9 (x25) = oobStatus
        a.mv(10, 20);
        a.mv(11, 7);
        a.addi(12, 23, 1);
        a.mv(13, 22);
        a.addi(14, 21, 0x100);
        a.ld(5, 20, 0x18);
        a.jalr(1, 5, 0);
        a.mv(25, 10); // s9 = oobReadStatus

        // 6. RS->ResetSystem(SHUTDOWN)
        a.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 0, 0);
        a.ld(5, 19, 0x68);
        a.jalr(1, 5, 0);

        byte[] efiPe = buildSyntheticPe32Plus(0L, a.toBytes(), data, null);
        // Build a FAT12 ESP image and extend its exact sector count by +3 sectors (NOT divisible by 4 ->
        // +1536 bytes past the last 2048B boundary!) with unique sentinel bytes in the very last 512B sector!
        byte[] baseEsp = buildMinimalFat12Esp("bootriscv64.efi", efiPe);
        assertEquals(0, baseEsp.length % 2048);
        int oddSectors512 = (baseEsp.length / 512) + 3;
        int lastSectorIdx = oddSectors512 - 1;
        byte[] oddEsp = Arrays.copyOf(baseEsp, oddSectors512 * 512);
        putU16LE(oddEsp, 19, oddSectors512); // BPB_TotSec16
        byte[] tailSentinel = "ELTORITO_NON_2048_TAIL_SECTOR_INTACT!".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(tailSentinel, 0, oddEsp, lastSectorIdx * 512, tailSentinel.length);
        oddEsp[oddSectors512 * 512 - 1] = (byte) 0xA7;

        // Build an El Torito ISO (no GPT, pure El Torito) whose boot catalog declares secCount512 = 67!
        int espLba2048 = 24;
        int totalIsoSectors = espLba2048 + ((oddEsp.length + ISO_SECTOR - 1) / ISO_SECTOR);
        byte[] iso = new byte[totalIsoSectors * ISO_SECTOR];
        int pvd = 16 * ISO_SECTOR;
        iso[pvd] = 1;
        writeAscii(iso, pvd + 1, "CD001");
        iso[pvd + 6] = 1;
        putU16LE(iso, pvd + 128, ISO_SECTOR);
        int brvd = 17 * ISO_SECTOR;
        iso[brvd] = 0;
        writeAscii(iso, brvd + 1, "CD001");
        iso[brvd + 6] = 1;
        writeAscii(iso, brvd + 7, "EL TORITO SPECIFICATION");
        putU32LE(iso, brvd + 71, 21);
        int term = 18 * ISO_SECTOR;
        iso[term] = (byte) 0xFF;
        writeAscii(iso, term + 1, "CD001");
        iso[term + 6] = 1;
        int cat = 21 * ISO_SECTOR;
        iso[cat] = 0x01;
        iso[cat + 1] = (byte) 0xEF;
        iso[cat + 30] = 0x55;
        iso[cat + 31] = (byte) 0xAA;
        iso[cat + 32] = (byte) 0x88;
        putU16LE(iso, cat + 32 + 6, oddSectors512);
        putU32LE(iso, cat + 32 + 8, espLba2048);
        System.arraycopy(oddEsp, 0, iso, espLba2048 * ISO_SECTOR, oddEsp.length);

        VirtioBlockDevice.MemoryBlockBackend isoBackend = new VirtioBlockDevice.MemoryBlockBackend(iso, true);
        List<UefiFirmware.DriveDescriptor> drives = Collections
            .singletonList(UefiFirmware.DriveDescriptor.scsi(0, isoBackend, true, false, "odd-esp.iso"));
        UefiFirmware.BootCandidate cand = UefiFirmware.findBootableEfi(drives);
        assertNotNull("Non-2048-aligned El Torito FAT ESP must be bootable", cand);
        assertEquals(ElToritoGptScanner.PartitionScheme.EL_TORITO, cand.espPartition.scheme);
        assertEquals((long) oddSectors512 * 512L, cand.espPartition.byteLength);

        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 16 * 1024 * 1024);
        PhysicalBus bus = new PhysicalBus(ram);
        SysconDevice syscon = new SysconDevice();
        ClintDevice clint = new ClintDevice();
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);
        bus.registerDevice(syscon);
        bus.registerDevice(clint);
        bus.registerDevice(plic);
        bus.registerDevice(uart);
        RiscVCpu cpu = new RiscVCpu(bus);
        clint.attachCsrs(cpu.getCsrs());

        UefiFirmware fw = UefiFirmware.boot(cand, drives, cpu, clint, uart);
        boolean shutdown = false;
        for (int step = 0; step < 50_000; step++) {
            RiscVCpu.StepOutcome r = cpu.step();
            if (r == RiscVCpu.StepOutcome.ECALL || r == RiscVCpu.StepOutcome.SBI_ECALL) {
                UefiFirmware.Action act = fw.handleEcall(cpu);
                if (act == UefiFirmware.Action.SHUTDOWN) {
                    shutdown = true;
                    break;
                }
            } else if (r == RiscVCpu.StepOutcome.UNHANDLED_TRAP) {
                throw new AssertionError("Unhandled trap: " + cpu.getLastUnhandledTrap());
            }
        }
        assertTrue("El Torito tail-read EFI app must reach shutdown", shutdown);
        assertEquals("Non-2048-aligned El Torito FAT ESP should expose 512B blocks", 512L, cpu.getReg(22));
        assertEquals("LastBlock must equal secCount512 - 1", (long) lastSectorIdx, cpu.getReg(23));
        assertEquals("Reading final 512B tail sector must succeed", UefiConstants.EFI_SUCCESS, cpu.getReg(24));
        assertEquals(
            "Reading past LastBlock must return EFI_INVALID_PARAMETER",
            UefiConstants.EFI_INVALID_PARAMETER,
            cpu.getReg(25));
        byte[] readBack = ram.readBytes(cpu.getReg(21) + 0x100L, 512);
        assertArrayEquals(tailSentinel, Arrays.copyOf(readBack, tailSentinel.length));
        assertEquals((byte) 0xA7, readBack[511]);
    }

    @Test
    public void testRiscVArchitectureActivateUefiBootGatesGopByT4DisplayMode() throws Exception {
        byte[] efiApp = buildSyntheticUefiTestAppPe();
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        byte[] isoBytes = buildHybridElToritoGptIso(fat12Esp);

        File isoFile = new File(this.tempDir, "t4_mode_gop_gate.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(isoBytes);
        }

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            ReadOnlyFileSystem roFs = new ReadOnlyFileSystem(isoFs);

            // 1. MODE_TEXT: activateUefiBoot() MUST pass exposeGop == false (while keeping framebuffer for DTB)!
            TileEntityScreenT4 t4Text = new TileEntityScreenT4();
            t4Text.getBuffer()
                .setResolution(640, 480);
            t4Text.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_TEXT);
            UefiArchSimEnv envText = new UefiArchSimEnv(roFs, t4Text);
            RiscVArchitecture archText = envText.createArch(32 * 1024 * 1024);
            assertTrue(archText.initialize());
            try {
                ExecutionResult res = runUntilStop(archText, 60);
                assertTrue(
                    "Expected clean shutdown in MODE_TEXT, got: " + describe(res),
                    res instanceof ExecutionResult.Shutdown);
                assertNotNull(
                    "FramebufferDevice must still be attached for DTB simple-framebuffer",
                    archText.getFramebuffer());
                assertNotNull(archText.getUefiFirmware());
                assertFalse(
                    "MODE_TEXT must hide UEFI GOP so GRUB falls back to ConOut",
                    archText.getUefiFirmware()
                        .isGopExposed());
                assertEquals(
                    0,
                    archText.getUefiFirmware()
                        .getGopModeCount());
                String bannerText = archText.getConsoleBridge()
                    .getScreenText();
                assertTrue(
                    "MODE_TEXT POST banner must advertise UEFI ConOut:\n" + bannerText,
                    bannerText.contains("simplefb / UEFI ConOut"));
            } finally {
                archText.close();
            }

            // 2. MODE_AUTO & MODE_PIXEL: activateUefiBoot() MUST expose UEFI GOP!
            int[] gopModes = new int[] { ScreenT4Buffer.MODE_AUTO, ScreenT4Buffer.MODE_PIXEL };
            for (int i = 0; i < gopModes.length; i++) {
                TileEntityScreenT4 t4 = new TileEntityScreenT4();
                t4.getBuffer()
                    .setResolution(640, 480);
                t4.getBuffer()
                    .setDisplayMode(gopModes[i]);
                UefiArchSimEnv env = new UefiArchSimEnv(roFs, t4);
                RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
                assertTrue(arch.initialize());
                try {
                    ExecutionResult res = runUntilStop(arch, 60);
                    assertTrue(
                        "Expected clean shutdown for T4 mode=" + gopModes[i] + ", got: " + describe(res),
                        res instanceof ExecutionResult.Shutdown);
                    assertNotNull(arch.getUefiFirmware());
                    assertTrue(
                        "T4 mode=" + gopModes[i] + " must expose UEFI GOP",
                        arch.getUefiFirmware()
                            .isGopExposed());
                    assertTrue(
                        arch.getUefiFirmware()
                            .getGopModeCount() >= 8);
                    String banner = arch.getConsoleBridge()
                        .getScreenText();
                    assertTrue(
                        "POST banner must advertise UEFI GOP:\n" + banner,
                        banner.contains("simplefb / UEFI GOP"));
                } finally {
                    arch.close();
                }
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
            isoFs.close();
        }
    }

    private static String runStartImageLoadOptionsCase(String initialLoadOptions, boolean virtioConsoleEnabled)
        throws Exception {
        // Child PE32+: calls BS->HandleProtocol(ImageHandle, &GUID_LOADED_IMAGE, &liPtr),
        // loads li->LoadOptionsSize into s6 (x22) and li->LoadOptions into s7 (x23), then calls RS->ResetSystem!
        byte[] childData = new byte[256];
        System.arraycopy(UefiConstants.GUID_LOADED_IMAGE.bytes, 0, childData, 0x00, 16);
        RvAsm childAsm = new RvAsm();
        childAsm.mv(8, 10); // s0 = ImageHandle
        childAsm.mv(9, 11); // s1 = SystemTable
        childAsm.ld(18, 9, 0x60); // s2 = BS
        childAsm.ld(19, 9, 0x58); // s3 = RS
        int cAuipc = childAsm.size();
        int cRel = 0x1000 - cAuipc;
        int cHi = (cRel + 0x800) & ~0xFFF;
        int cLo = cRel - cHi;
        childAsm.auipc(21, cHi);
        childAsm.addi(21, 21, cLo); // s5 = child .data

        // BS->HandleProtocol(s0, &GUID_LOADED_IMAGE, &childData[0x40])
        childAsm.mv(10, 8);
        childAsm.addi(11, 21, 0x00);
        childAsm.addi(12, 21, 0x40);
        childAsm.ld(5, 18, 0x98); // BS->HandleProtocol
        childAsm.jalr(1, 5, 0);

        // s4 = liPtr; s6 = *(u32*)(s4 + 0x30); s7 = *(u64*)(s4 + 0x38)
        childAsm.ld(20, 21, 0x40);
        // lw s6(22), 0x30(s4=20)
        childAsm
            .emit(((UefiConstants.LI_OFF_LOAD_OPTIONS_SIZE & 0xFFF) << 20) | (20 << 15) | (2 << 12) | (22 << 7) | 0x03);
        childAsm.ld(23, 20, UefiConstants.LI_OFF_LOAD_OPTIONS);

        // RS->ResetSystem(SHUTDOWN)
        childAsm.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        childAsm.addi(11, 0, 0);
        childAsm.addi(12, 0, 0);
        childAsm.addi(13, 0, 0);
        childAsm.ld(5, 19, 0x68);
        childAsm.jalr(1, 5, 0);
        byte[] childPe = buildSyntheticPe32Plus(0L, childAsm.toBytes(), childData, null);

        // Parent PE32+: stores childPe + initial UTF-16LE LoadOptions in .data, calls:
        // 1) BS->LoadImage(0, ImageHandle, NULL, &childPe, childPe.length, &childHandle)
        // 2) BS->HandleProtocol(childHandle, &GUID_LOADED_IMAGE, &childLiPtr)
        // 3) childLi->LoadOptionsSize = optBytesLen; childLi->LoadOptions = &optUtf16
        // 4) BS->StartImage(childHandle, NULL, NULL)
        int optBytesLen = (initialLoadOptions.length() + 1) * 2;
        int childPeOff = 0x200;
        int parentDataSize = alignUp(childPeOff + childPe.length, 64);
        byte[] parentData = new byte[parentDataSize];
        System.arraycopy(UefiConstants.GUID_LOADED_IMAGE.bytes, 0, parentData, 0x00, 16);
        writeUtf16(parentData, 0x60, initialLoadOptions);
        putU64LE(parentData, 0x20, childPe.length);
        putU64LE(parentData, 0x28, optBytesLen);
        System.arraycopy(childPe, 0, parentData, childPeOff, childPe.length);

        RvAsm pAsm = new RvAsm();
        pAsm.mv(8, 10); // s0 = parent ImageHandle
        pAsm.mv(9, 11); // s1 = SystemTable
        pAsm.ld(18, 9, 0x60); // s2 = BS
        int pAuipc = pAsm.size();
        int pRel = 0x1000 - pAuipc;
        int pHi = (pRel + 0x800) & ~0xFFF;
        int pLo = pRel - pHi;
        pAsm.auipc(21, pHi);
        pAsm.addi(21, 21, pLo); // s5 = parent .data

        // 1. BS->LoadImage(0, s0, 0, s5+0x200, *(u64*)(s5+0x20), s5+0x30)
        pAsm.addi(10, 0, 0);
        pAsm.mv(11, 8);
        pAsm.addi(12, 0, 0);
        pAsm.addi(13, 21, childPeOff);
        pAsm.ld(14, 21, 0x20);
        pAsm.addi(15, 21, 0x30);
        pAsm.ld(5, 18, 0xC8); // BS->LoadImage
        pAsm.jalr(1, 5, 0);

        // 2. BS->HandleProtocol(childHandle, &GUID_LOADED_IMAGE, s5+0x38)
        pAsm.ld(10, 21, 0x30);
        pAsm.addi(11, 21, 0x00);
        pAsm.addi(12, 21, 0x38);
        pAsm.ld(5, 18, 0x98); // BS->HandleProtocol
        pAsm.jalr(1, 5, 0);

        // 3. Write LoadOptionsSize (u32) & LoadOptions (u64) into child LoadedImage
        pAsm.ld(20, 21, 0x38); // s4 = childLi
        pAsm.ld(6, 21, 0x28); // t1 = optBytesLen
        // sw t1(6), 0x30(s4=20)
        int swHi = (UefiConstants.LI_OFF_LOAD_OPTIONS_SIZE >>> 5) & 0x7F;
        int swLo = UefiConstants.LI_OFF_LOAD_OPTIONS_SIZE & 0x1F;
        pAsm.emit((swHi << 25) | (6 << 20) | (20 << 15) | (2 << 12) | (swLo << 7) | 0x23);
        pAsm.addi(7, 21, 0x60); // t2 = &optUtf16
        pAsm.sd(7, 20, UefiConstants.LI_OFF_LOAD_OPTIONS);

        // 4. BS->StartImage(childHandle, NULL, NULL)
        pAsm.ld(10, 21, 0x30);
        pAsm.addi(11, 0, 0);
        pAsm.addi(12, 0, 0);
        pAsm.ld(5, 18, 0xD0); // BS->StartImage
        pAsm.jalr(1, 5, 0);

        byte[] parentPe = buildSyntheticPe32Plus(0L, pAsm.toBytes(), parentData, null);

        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 32 * 1024 * 1024);
        PhysicalBus bus = new PhysicalBus(ram);
        SysconDevice syscon = new SysconDevice();
        ClintDevice clint = new ClintDevice();
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);
        bus.registerDevice(syscon);
        bus.registerDevice(clint);
        bus.registerDevice(plic);
        bus.registerDevice(uart);

        RiscVCpu cpu = new RiscVCpu(bus);
        clint.attachCsrs(cpu.getCsrs());

        UefiFirmware.BootCandidate cand = UefiFirmware.createStandaloneBootCandidate(parentPe, "/EFI/BOOT/GRUBSIM.EFI");
        UefiFirmware fw;
        DeviceTreeBuilder.setThreadDefaultVirtioConsole(virtioConsoleEnabled);
        try {
            fw = UefiFirmware.boot(cand, Collections.<UefiFirmware.DriveDescriptor>emptyList(), cpu, clint, uart);
        } finally {
            DeviceTreeBuilder.setThreadDefaultVirtioConsole(false);
        }

        boolean shutdown = false;
        for (int step = 0; step < 50_000; step++) {
            RiscVCpu.StepOutcome r = cpu.step();
            if (r == RiscVCpu.StepOutcome.ECALL || r == RiscVCpu.StepOutcome.SBI_ECALL) {
                if (fw.isStubPc(cpu.getPc())) {
                    UefiFirmware.Action act = fw.handleEcall(cpu);
                    if (act == UefiFirmware.Action.SHUTDOWN) {
                        shutdown = true;
                        break;
                    }
                    continue;
                }
                throw new AssertionError("Unexpected ECALL at 0x" + Long.toHexString(cpu.getPc()));
            }
            if (r == RiscVCpu.StepOutcome.UNHANDLED_TRAP) {
                throw new AssertionError("Unhandled trap: " + cpu.getLastUnhandledTrap());
            }
        }
        assertTrue("Child EFI app must reach shutdown cleanly", shutdown);

        int observedSize = (int) cpu.getReg(22); // s6
        long observedPtr = cpu.getReg(23); // s7
        assertTrue("Child LoadOptionsSize must be > 0", observedSize >= 2);
        assertTrue("Child LoadOptions pointer must be valid", observedPtr >= RamMemory.RAM_BASE);
        byte[] raw = ram.readBytes(observedPtr, observedSize);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < raw.length; i += 2) {
            int ch = (raw[i] & 0xFF) | ((raw[i + 1] & 0xFF) << 8);
            if (ch == 0) {
                break;
            }
            sb.append((char) ch);
        }
        return sb.toString();
    }

    // -------------------------------------------------------------------------
    // Synthetic UEFI PE32+ app, FAT12 ESP, and Hybrid El Torito + GPT builders
    // -------------------------------------------------------------------------

    /**
     * Builds a real RV64 PE32+ UEFI application (code in .text at RVA 0x1000, data/strings in .data at RVA 0x2000)
     * that exercises ConOut, RISCV_EFI_BOOT_PROTOCOL, AllocatePages, GetMemoryMap, ExitBootServices (wrong key
     * rejection + valid key success), and ResetSystem(Shutdown).
     */
    private static byte[] buildSyntheticUefiTestAppPe() {
        // .data layout (RVA 0x2000):
        // +0x000: UTF-16LE "UEFI-VM-OK\r\n"
        // +0x040: UTF-16LE "EBS-OK\r\n"
        // +0x080: GUID_RISCV_EFI_BOOT (16 bytes)
        // +0x0A0: scratch out ptrs (protoPtr, hartId, pageAddr, mapSize, mapKey, descSize, descVer)
        // +0x100: memory map buffer (3584 bytes)
        byte[] data = new byte[4096];
        writeUtf16(data, 0x000, "UEFI-VM-OK\r\n");
        writeUtf16(data, 0x040, "EBS-OK\r\n");
        System.arraycopy(UefiConstants.GUID_RISCV_EFI_BOOT.bytes, 0, data, 0x080, 16);

        RvAsm a = new RvAsm();
        // Entry: a0 = ImageHandle, a1 = SystemTable
        // s0 = ImageHandle, s1 = SystemTable, s2 = BootServices, s3 = RuntimeServices, s4 = ConOut, s5 = .data base
        a.mv(8, 10); // s0 = ImageHandle
        a.mv(9, 11); // s1 = SystemTable
        a.ld(18, 9, 0x60); // s2 = SystemTable->BootServices
        a.ld(19, 9, 0x58); // s3 = SystemTable->RuntimeServices
        a.ld(20, 9, 0x40); // s4 = SystemTable->ConOut

        // Compute s5 = PC-relative address of .data (at RVA 0x2000; current offset is a.size() inside .text at RVA
        // 0x1000)
        int auipcPos = a.size();
        int dataRel = 0x1000 - auipcPos; // (0x2000 - (0x1000 + auipcPos))
        int hi = (dataRel + 0x800) & ~0xFFF;
        int lo = dataRel - hi;
        a.auipc(21, hi); // s5 = pc + hi
        a.addi(21, 21, lo); // s5 = .data base

        // 1. ConOut->OutputString(ConOut, L"UEFI-VM-OK\r\n")
        a.mv(10, 20);
        a.addi(11, 21, 0x000);
        a.ld(5, 20, 0x08); // ConOut->OutputString
        a.jalr(1, 5, 0);

        // 2. BS->LocateProtocol(&GUID_RISCV_EFI_BOOT, NULL, &protoPtr)
        a.addi(10, 21, 0x080);
        a.addi(11, 0, 0);
        a.addi(12, 21, 0x0A0);
        a.ld(5, 18, 0x140); // BS->LocateProtocol
        a.jalr(1, 5, 0);
        // Call proto->GetBootHartid(proto, &hartId)
        a.ld(10, 21, 0x0A0);
        a.addi(11, 21, 0x0A8);
        a.ld(5, 10, 0x08);
        a.jalr(1, 5, 0);

        // 3. BS->AllocatePages(ALLOCATE_ANY_PAGES=0, EFI_LOADER_DATA=2, 2 pages, &pageAddr)
        a.addi(10, 0, 0);
        a.addi(11, 0, 2);
        a.addi(12, 0, 2);
        a.addi(13, 21, 0x0B0);
        a.ld(5, 18, 0x28); // BS->AllocatePages
        a.jalr(1, 5, 0);

        // 4. BS->GetMemoryMap(&mapSize, mapBuf, &mapKey, &descSize, &descVer)
        a.addi(6, 0, 2047);
        a.sd(6, 21, 0x0B8); // mapSize = 2047
        a.addi(10, 21, 0x0B8);
        a.addi(11, 21, 0x100);
        a.addi(12, 21, 0x0C0);
        a.addi(13, 21, 0x0C8);
        a.addi(14, 21, 0x0D0);
        a.ld(5, 18, 0x38); // BS->GetMemoryMap
        a.jalr(1, 5, 0);

        // 5a. Call ExitBootServices with wrong key (mapKey + 1) -> must NOT exit yet!
        a.mv(10, 8);
        a.ld(11, 21, 0x0C0);
        a.addi(11, 11, 1);
        a.ld(5, 18, 0xE8); // BS->ExitBootServices
        a.jalr(1, 5, 0);

        // Print "EBS-OK\r\n" while ConOut is still alive (proves wrong MapKey was rejected!)
        a.mv(10, 20);
        a.addi(11, 21, 0x040);
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);

        // 5b. Call ExitBootServices with real mapKey -> succeeds!
        a.mv(10, 8);
        a.ld(11, 21, 0x0C0);
        a.ld(5, 18, 0xE8);
        a.jalr(1, 5, 0);

        // 6. RS->ResetSystem(EFI_RESET_SHUTDOWN=2, 0, 0, NULL)
        a.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 0, 0);
        a.ld(5, 19, 0x68); // RS->ResetSystem
        a.jalr(1, 5, 0);

        // Fallback loop
        a.emit(0x0000_006F);

        return buildSyntheticPe32Plus(0L, a.toBytes(), data, null);
    }

    /**
     * Builds a synthetic RV64 PE32+ UEFI application exercising {@code EFI_RNG_PROTOCOL} ({@code GetInfo} and
     * {@code GetRNG} with raw algorithm, default NULL algorithm, unsupported algorithm, zero length, and NULL
     * output buffer), recording all {@code EFI_STATUS} codes and random buffers into {@code .data} (pointed to by
     * {@code s5}) before invoking {@code ResetSystem(EfiResetShutdown)}.
     */
    private static byte[] buildSyntheticUefiRngTestAppPe() {
        // .data layout (RVA 0x2000):
        // +0x000: GUID_RNG_PROTOCOL (16 bytes)
        // +0x010: GUID_RNG_ALGORITHM_RAW (16 bytes)
        // +0x020: Unknown algorithm GUID (16 bytes)
        // +0x0A0: rngProtoPtr
        // +0x0A8: size0 (initially 0)
        // +0x0B0: size16 (initially 16)
        // +0x0C0: algOutBuf (16 bytes)
        // +0x100..+0x138: recorded EFI_STATUS results (8 x u64)
        // +0x200: randBuf1 (32 bytes)
        // +0x240: randBuf2 (32 bytes)
        byte[] data = new byte[1024];
        System.arraycopy(UefiConstants.GUID_RNG_PROTOCOL.bytes, 0, data, 0x000, 16);
        System.arraycopy(UefiConstants.GUID_RNG_ALGORITHM_RAW.bytes, 0, data, 0x010, 16);
        System.arraycopy(UefiConstants.GUID_GLOBAL_VARIABLE.bytes, 0, data, 0x020, 16);
        putU64LE(data, 0x0A8, 0L);
        putU64LE(data, 0x0B0, 16L);

        RvAsm a = new RvAsm();
        a.mv(9, 11); // s1 = SystemTable
        a.ld(18, 9, 0x60); // s2 = BootServices
        a.ld(19, 9, 0x58); // s3 = RuntimeServices

        int auipcPos = a.size();
        int dataRel = 0x1000 - auipcPos;
        int hi = (dataRel + 0x800) & ~0xFFF;
        int lo = dataRel - hi;
        a.auipc(21, hi);
        a.addi(21, 21, lo); // s5 = .data base (preserved across UEFI calls!)

        // 1. BS->LocateProtocol(&GUID_RNG_PROTOCOL, NULL, &rngProtoPtr)
        a.addi(10, 21, 0x000);
        a.addi(11, 0, 0);
        a.addi(12, 21, 0x0A0);
        a.ld(5, 18, 0x140);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x100);

        a.ld(20, 21, 0x0A0); // s4 = rngProto

        // 2. rng->GetInfo(rng, &size0, NULL) -> EFI_BUFFER_TOO_SMALL, size0=16
        a.mv(10, 20);
        a.addi(11, 21, 0x0A8);
        a.addi(12, 0, 0);
        a.ld(5, 20, 0x00);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x108);

        // 3. rng->GetInfo(rng, &size16, &algOutBuf) -> EFI_SUCCESS
        a.mv(10, 20);
        a.addi(11, 21, 0x0B0);
        a.addi(12, 21, 0x0C0);
        a.ld(5, 20, 0x00);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x110);

        // 4. rng->GetRNG(rng, &GUID_RNG_ALGORITHM_RAW, 32, &randBuf1) -> EFI_SUCCESS
        a.mv(10, 20);
        a.addi(11, 21, 0x010);
        a.addi(12, 0, 32);
        a.addi(13, 21, 0x200);
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x118);

        // 5. rng->GetRNG(rng, NULL, 32, &randBuf2) -> EFI_SUCCESS
        a.mv(10, 20);
        a.addi(11, 0, 0);
        a.addi(12, 0, 32);
        a.addi(13, 21, 0x240);
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x120);

        // 6. rng->GetRNG(rng, &UNKNOWN_GUID, 32, &randBuf2) -> EFI_UNSUPPORTED
        a.mv(10, 20);
        a.addi(11, 21, 0x020);
        a.addi(12, 0, 32);
        a.addi(13, 21, 0x240);
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x128);

        // 7. rng->GetRNG(rng, NULL, 0, &randBuf2) -> EFI_INVALID_PARAMETER
        a.mv(10, 20);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 21, 0x240);
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x130);

        // 8. rng->GetRNG(rng, NULL, 32, NULL) -> EFI_INVALID_PARAMETER
        a.mv(10, 20);
        a.addi(11, 0, 0);
        a.addi(12, 0, 32);
        a.addi(13, 0, 0);
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);
        a.sd(10, 21, 0x138);

        // 9. RS->ResetSystem(EFI_RESET_SHUTDOWN, 0, 0, NULL)
        a.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 0, 0);
        a.ld(5, 19, 0x68);
        a.jalr(1, 5, 0);

        a.emit(0x0000_006F);
        return buildSyntheticPe32Plus(0L, a.toBytes(), data, null);
    }

    private static byte[] buildSyntheticPe32Plus(long imageBase, byte[] textBytes, byte[] dataBytes,
        int[] dir64RelocRvas) {
        int headersSize = 0x1000;
        int textRva = 0x1000;
        int textRawSize = alignUp(Math.max(16, textBytes.length), 0x1000);
        int dataRva = textRva + textRawSize;
        int dataRawSize = alignUp(Math.max(16, dataBytes.length), 0x1000);
        boolean hasReloc = dir64RelocRvas != null && dir64RelocRvas.length > 0;
        int relocRva = dataRva + dataRawSize;
        byte[] relocBuf = hasReloc ? buildDir64RelocBlock(dir64RelocRvas) : new byte[0];
        int relocRawSize = hasReloc ? alignUp(relocBuf.length, 0x1000) : 0;
        int totalSize = headersSize + textRawSize + dataRawSize + relocRawSize;

        byte[] pe = new byte[totalSize];
        pe[0] = 'M';
        pe[1] = 'Z';
        int peOff = 0x40;
        putU32LE(pe, 0x3C, peOff);

        pe[peOff] = 'P';
        pe[peOff + 1] = 'E';
        putU16LE(pe, peOff + 4, Pe32PlusLoader.IMAGE_FILE_MACHINE_RISCV64);
        int numSections = hasReloc ? 3 : 2;
        putU16LE(pe, peOff + 6, numSections);
        int optSize = 112 + 16 * 8;
        putU16LE(pe, peOff + 20, optSize);
        putU16LE(pe, peOff + 22, 0x022E); // characteristics

        int opt = peOff + 24;
        putU16LE(pe, opt + 0, Pe32PlusLoader.PE32_PLUS_MAGIC);
        putU32LE(pe, opt + 16, textRva); // AddressOfEntryPoint
        putU64LE(pe, opt + 24, imageBase);
        putU32LE(pe, opt + 32, 0x1000); // SectionAlignment
        putU32LE(pe, opt + 36, 0x200); // FileAlignment
        putU32LE(pe, opt + 56, totalSize); // SizeOfImage
        putU32LE(pe, opt + 60, headersSize); // SizeOfHeaders
        putU16LE(pe, opt + 68, Pe32PlusLoader.SUBSYSTEM_EFI_APPLICATION);
        putU32LE(pe, opt + 108, 16); // NumberOfRvaAndSizes
        if (hasReloc) {
            putU32LE(pe, opt + 112 + 5 * 8, relocRva);
            putU32LE(pe, opt + 112 + 5 * 8 + 4, relocBuf.length);
        }

        int sec = opt + optSize;
        writeSectionHeader(pe, sec, ".text", textBytes.length, textRva, textRawSize, textRva);
        writeSectionHeader(pe, sec + 40, ".data", dataBytes.length, dataRva, dataRawSize, dataRva);
        if (hasReloc) {
            writeSectionHeader(pe, sec + 80, ".reloc", relocBuf.length, relocRva, relocRawSize, relocRva);
        }

        System.arraycopy(textBytes, 0, pe, textRva, textBytes.length);
        System.arraycopy(dataBytes, 0, pe, dataRva, dataBytes.length);
        if (hasReloc) {
            System.arraycopy(relocBuf, 0, pe, relocRva, relocBuf.length);
        }
        return pe;
    }

    private static byte[] buildDir64RelocBlock(int[] rvas) {
        int pageRva = rvas[0] & ~0xFFF;
        int entryCount = rvas.length + ((rvas.length & 1) != 0 ? 1 : 0);
        int blockSize = 8 + entryCount * 2;
        byte[] out = new byte[blockSize];
        putU32LE(out, 0, pageRva);
        putU32LE(out, 4, blockSize);
        for (int i = 0; i < rvas.length; i++) {
            int entry = (10 << 12) | (rvas[i] & 0xFFF); // IMAGE_REL_BASED_DIR64
            putU16LE(out, 8 + i * 2, entry);
        }
        return out;
    }

    private static void writeSectionHeader(byte[] pe, int off, String name, int vSize, int vAddr, int rawSize,
        int rawPtr) {
        byte[] nb = name.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(nb, 0, pe, off, Math.min(8, nb.length));
        putU32LE(pe, off + 8, vSize);
        putU32LE(pe, off + 12, vAddr);
        putU32LE(pe, off + 16, rawSize);
        putU32LE(pe, off + 20, rawPtr);
    }

    private static byte[] buildMinimalFat12Esp(String efiFileName, byte[] efiData) {
        int bps = 512;
        int totalSectors = 256; // 128 KiB FAT12 ESP
        int spf = 1;
        int rootEnts = 64;
        int rootSectors = (rootEnts * 32) / bps; // 4
        int fatOff = 1 * bps;
        int rootOff = (1 + 2 * spf) * bps;
        int dataOff = rootOff + rootSectors * bps;
        byte[] img = new byte[totalSectors * bps];

        // BPB
        img[0] = (byte) 0xEB;
        img[1] = 0x3C;
        img[2] = (byte) 0x90;
        putU16LE(img, 11, bps);
        img[13] = 1; // sectors per cluster
        putU16LE(img, 14, 1); // reserved sectors
        img[16] = 2; // 2 FATs
        putU16LE(img, 17, rootEnts);
        putU16LE(img, 19, totalSectors);
        img[21] = (byte) 0xF0;
        putU16LE(img, 22, spf);
        img[510] = 0x55;
        img[511] = (byte) 0xAA;

        // FAT12 media descriptors + directory clusters 2 (EFI), 3 (BOOT), file clusters 4..N
        int fileClusters = Math.max(1, (efiData.length + bps - 1) / bps);
        setFat12(img, fatOff, 0, 0xFF0);
        setFat12(img, fatOff, 1, 0xFFF);
        setFat12(img, fatOff, 2, 0xFFF); // /EFI
        setFat12(img, fatOff, 3, 0xFFF); // /EFI/BOOT
        for (int i = 0; i < fileClusters; i++) {
            int cur = 4 + i;
            int next = (i + 1 < fileClusters) ? (cur + 1) : 0xFFF;
            setFat12(img, fatOff, cur, next);
        }
        System.arraycopy(img, fatOff, img, fatOff + spf * bps, spf * bps);

        // Root dir -> "EFI" (cluster 2)
        writeShortDirEntry(img, rootOff, "EFI        ", 0x10, 2, 0);

        // /EFI dir (cluster 2) -> "BOOT" (cluster 3)
        int efiDirOff = dataOff + (2 - 2) * bps;
        writeShortDirEntry(img, efiDirOff, "BOOT       ", 0x10, 3, 0);

        // /EFI/BOOT dir (cluster 3) -> VFAT LFN entries + SFN for bootriscv64.efi (cluster 4)
        int bootDirOff = dataOff + (3 - 2) * bps;
        int sfnOff = writeLfnEntries(img, bootDirOff, efiFileName, 0x00);
        writeShortDirEntry(img, sfnOff, "BOOTRI~1EFI", 0x20, 4, efiData.length);

        // File payload at cluster 4
        int fileOff = dataOff + (4 - 2) * bps;
        System.arraycopy(efiData, 0, img, fileOff, efiData.length);
        return img;
    }

    private static void setFat12(byte[] img, int fatOff, int cluster, int value) {
        int o = fatOff + (cluster * 3) / 2;
        if ((cluster & 1) == 0) {
            img[o] = (byte) (value & 0xFF);
            img[o + 1] = (byte) ((img[o + 1] & 0xF0) | ((value >>> 8) & 0x0F));
        } else {
            img[o] = (byte) ((img[o] & 0x0F) | ((value << 4) & 0xF0));
            img[o + 1] = (byte) ((value >>> 4) & 0xFF);
        }
    }

    private static void writeShortDirEntry(byte[] img, int off, String name11, int attr, int cluster, int size) {
        byte[] nb = name11.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(nb, 0, img, off, 11);
        img[off + 11] = (byte) attr;
        putU16LE(img, off + 26, cluster & 0xFFFF);
        putU32LE(img, off + 28, size);
    }

    private static int writeLfnEntries(byte[] img, int off, String name, int checksum) {
        int numSlots = Math.max(1, (name.length() + 12) / 13);
        int curOff = off;
        for (int slot = numSlots; slot >= 1; slot--) {
            int order = (slot == numSlots) ? (0x40 | slot) : slot;
            int start = (slot - 1) * 13;
            String chunk = (start < name.length()) ? name.substring(start, Math.min(name.length(), start + 13)) : "";
            writeLfnEntry(img, curOff, order, chunk, checksum);
            curOff += 32;
        }
        return curOff;
    }

    private static void writeLfnEntry(byte[] img, int off, int order, String name, int checksum) {
        img[off] = (byte) order;
        img[off + 11] = 0x0F;
        img[off + 13] = (byte) checksum;
        int[] charOffs = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };
        for (int i = 0; i < charOffs.length; i++) {
            int val;
            if (i < name.length()) {
                val = name.charAt(i);
            } else if (i == name.length()) {
                val = 0x0000;
            } else {
                val = 0xFFFF;
            }
            putU16LE(img, off + charOffs[i], val);
        }
    }

    private static byte[] buildHybridElToritoGptIso(byte[] fat12Esp) {
        int espLba2048 = 24;
        int espSectors2048 = (fat12Esp.length + ISO_SECTOR - 1) / ISO_SECTOR;
        int totalSectors2048 = espLba2048 + espSectors2048 + 4;
        byte[] iso = new byte[totalSectors2048 * ISO_SECTOR];

        // Protective MBR at LBA 0
        iso[446 + 4] = (byte) 0xEE;
        putU32LE(iso, 446 + 8, 1);
        putU32LE(iso, 446 + 12, totalSectors2048 * 4 - 1);
        iso[510] = 0x55;
        iso[511] = (byte) 0xAA;

        // GPT Header at 512B LBA 1
        int gptOff = 512;
        writeAscii(iso, gptOff, "EFI PART");
        putU64LE(iso, gptOff + 72, 2L); // partition entry array at LBA 2
        putU32LE(iso, gptOff + 80, 4); // 4 entries
        putU32LE(iso, gptOff + 84, 128);

        // GPT Partition 0 = ESP
        int peOff = 2 * 512;
        System.arraycopy(ElToritoGptScanner.GPT_ESP_TYPE_GUID, 0, iso, peOff, 16);
        iso[peOff + 16] = 0x42; // non-zero unique GUID
        long espFirst512 = (long) espLba2048 * 4L;
        long espLast512 = espFirst512 + (fat12Esp.length / 512L) - 1L;
        putU64LE(iso, peOff + 32, espFirst512);
        putU64LE(iso, peOff + 40, espLast512);

        // ISO 9660 PVD at Sector 16
        int pvd = 16 * ISO_SECTOR;
        iso[pvd] = 1;
        writeAscii(iso, pvd + 1, "CD001");
        iso[pvd + 6] = 1;
        putU16LE(iso, pvd + 128, ISO_SECTOR);
        iso[pvd + 156] = 34;
        putU32LE(iso, pvd + 156 + 2, 20);
        putU32LE(iso, pvd + 156 + 10, ISO_SECTOR);
        iso[pvd + 156 + 25] = 0x02;
        iso[pvd + 156 + 32] = 1;

        // El Torito Boot Record VD at Sector 17 (Catalog at LBA 21)
        int brvd = 17 * ISO_SECTOR;
        iso[brvd] = 0;
        writeAscii(iso, brvd + 1, "CD001");
        iso[brvd + 6] = 1;
        writeAscii(iso, brvd + 7, "EL TORITO SPECIFICATION");
        putU32LE(iso, brvd + 71, 21);

        // VD Terminator at Sector 18
        int term = 18 * ISO_SECTOR;
        iso[term] = (byte) 0xFF;
        writeAscii(iso, term + 1, "CD001");
        iso[term + 6] = 1;

        // El Torito Boot Catalog at Sector 21
        int cat = 21 * ISO_SECTOR;
        iso[cat] = 0x01; // Validation entry
        iso[cat + 1] = (byte) 0xEF; // Platform EFI
        iso[cat + 30] = 0x55;
        iso[cat + 31] = (byte) 0xAA;
        // Boot Entry at +32
        iso[cat + 32] = (byte) 0x88; // Bootable
        putU16LE(iso, cat + 32 + 6, fat12Esp.length / 512);
        putU32LE(iso, cat + 32 + 8, espLba2048);

        // Copy FAT12 ESP at espLba2048
        System.arraycopy(fat12Esp, 0, iso, espLba2048 * ISO_SECTOR, fat12Esp.length);
        return iso;
    }

    private static String extractDmesgFromRam(RamMemory ram, int ramSize) throws Exception {
        byte[] needle = "Booting Linux on hartid 0".getBytes(StandardCharsets.US_ASCII);
        for (int off = 0; off < ramSize; off += 65536) {
            byte[] page = ram.readBytes(RamMemory.RAM_BASE + off, 65536);
            for (int i = 0; i <= page.length - needle.length; i++) {
                boolean match = true;
                for (int j = 0; j < needle.length; j++) {
                    if (page[i + j] != needle[j]) {
                        match = false;
                        break;
                    }
                }
                if (match) {
                    int len = Math.min(262144, ramSize - (off + i));
                    byte[] dump = ram.readBytes(RamMemory.RAM_BASE + off + i, len);
                    StringBuilder sb = new StringBuilder();
                    int zeroRun = 0;
                    for (int k = 0; k < dump.length; k++) {
                        int c = dump[k] & 0xFF;
                        if (c == 0) {
                            zeroRun++;
                            if (zeroRun > 128) break;
                            if (zeroRun == 1) sb.append('\n');
                        } else {
                            zeroRun = 0;
                            if (c == '\n' || c == '\r' || (c >= 32 && c < 127)) sb.append((char) c);
                        }
                    }
                    return sb.toString();
                }
            }
        }
        return "";
    }

    private static final class RvAsm {

        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        int size() {
            return out.size();
        }

        byte[] toBytes() {
            return out.toByteArray();
        }

        void emit(int insn) {
            out.write(insn & 0xFF);
            out.write((insn >>> 8) & 0xFF);
            out.write((insn >>> 16) & 0xFF);
            out.write((insn >>> 24) & 0xFF);
        }

        void addi(int rd, int rs1, int imm12) {
            emit(((imm12 & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x13);
        }

        void mv(int rd, int rs1) {
            addi(rd, rs1, 0);
        }

        void auipc(int rd, int imm20) {
            emit((imm20 & 0xFFFF_F000) | (rd << 7) | 0x17);
        }

        void ld(int rd, int rs1, int imm12) {
            emit(((imm12 & 0xFFF) << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x03);
        }

        void sd(int rs2, int rs1, int imm12) {
            int hi = (imm12 >>> 5) & 0x7F;
            int lo = imm12 & 0x1F;
            emit((hi << 25) | (rs2 << 20) | (rs1 << 15) | (3 << 12) | (lo << 7) | 0x23);
        }

        void jalr(int rd, int rs1, int imm12) {
            emit(((imm12 & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x67);
        }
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
        return new ExecutionResult.Error("timed out waiting for UEFI guest stop");
    }

    private static String describe(ExecutionResult res) {
        if (res instanceof ExecutionResult.Error) return "Error(" + ((ExecutionResult.Error) res).message + ")";
        if (res instanceof ExecutionResult.Shutdown)
            return "Shutdown(reboot=" + ((ExecutionResult.Shutdown) res).reboot + ")";
        if (res instanceof ExecutionResult.Sleep) return "Sleep(" + ((ExecutionResult.Sleep) res).ticks + ")";
        return String.valueOf(res);
    }

    private static void writeUtf16(byte[] dst, int off, String s) {
        for (int i = 0; i < s.length(); i++) {
            putU16LE(dst, off + i * 2, s.charAt(i));
        }
        putU16LE(dst, off + s.length() * 2, 0);
    }

    private static void writeAscii(byte[] dst, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, dst, off, b.length);
    }

    private static int alignUp(int v, int a) {
        return (v + a - 1) & ~(a - 1);
    }

    private static void putU16LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putU32LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putU64LE(byte[] dst, int off, long v) {
        ByteBuffer.wrap(dst, off, 8)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putLong(v);
    }

    private static int readU32LE(byte[] src, int off) {
        return (src[off] & 0xFF) | ((src[off + 1] & 0xFF) << 8)
            | ((src[off + 2] & 0xFF) << 16)
            | ((src[off + 3] & 0xFF) << 24);
    }

    private static void deleteDir(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File c : kids) deleteDir(c);
            }
        }
        f.delete();
    }

    public static final class MockFsHost implements Environment {

        private final FileSystem fs;

        MockFsHost(FileSystem fs) {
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
        public void onMessage(Message message) {}
    }

    private static final class UefiArchSimEnv {

        final FileSystem directFs;
        final TileEntityScreenT4 screenT4;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final boolean internetTcpEnabled;
        final boolean internetHttpEnabled;

        UefiArchSimEnv(FileSystem directFs) {
            this(directFs, false, false, false, null);
        }

        UefiArchSimEnv(FileSystem directFs, TileEntityScreenT4 screenT4) {
            this(directFs, false, false, false, screenT4);
        }

        UefiArchSimEnv(FileSystem directFs, boolean withInternetCard, boolean internetTcpEnabled,
            boolean internetHttpEnabled) {
            this(directFs, withInternetCard, internetTcpEnabled, internetHttpEnabled, null);
        }

        UefiArchSimEnv(FileSystem directFs, boolean withInternetCard, boolean internetTcpEnabled,
            boolean internetHttpEnabled, TileEntityScreenT4 screenT4) {
            this.directFs = directFs;
            this.screenT4 = screenT4;
            this.internetTcpEnabled = internetTcpEnabled;
            this.internetHttpEnabled = internetHttpEnabled;
            this.components.put("eeprom-1", "eeprom");
            this.components.put("fs-iso", "filesystem");
            if (withInternetCard) {
                this.components.put("inet-1", "internet");
            }
            if (screenT4 != null) {
                this.components.put("gpu-1", "gpu");
                this.components.put("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME);
            }
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return createArchWithInstalledRam((long) ramBytes);
        }

        RiscVArchitecture createArchWithInstalledRam(final long installedRamBytes) {
            final byte[] eeprom = RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
            final Component fsComp = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("address".equals(n)) return "fs-iso";
                        if ("host".equals(n)) return new MockFsHost(directFs);
                        if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                        if ("name".equals(n)) return "filesystem";
                        return null;
                    }
                });
            final Component t4Comp = (screenT4 == null) ? null
                : (Component) Proxy.newProxyInstance(
                    Component.class.getClassLoader(),
                    new Class<?>[] { Component.class },
                    new InvocationHandler() {

                        @Override
                        public Object invoke(Object proxy, Method method, Object[] args) {
                            String n = method.getName();
                            if ("address".equals(n)) return "screen-t4-1";
                            if ("host".equals(n)) return screenT4;
                            if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                            if ("name".equals(n)) return TileEntityScreenT4.COMPONENT_NAME;
                            return null;
                        }
                    });
            final Network net = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args != null && args.length == 1) {
                            if ("fs-iso".equals(args[0])) {
                                return fsComp;
                            }
                            if ("screen-t4-1".equals(args[0])) {
                                return t4Comp;
                            }
                        }
                        return null;
                    }
                });
            final Node selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("network".equals(method.getName())) return net;
                        if ("address".equals(method.getName())) return "comp-1";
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
                        return null;
                    }
                });
            final Machine machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return selfNode;
                        if ("components".equals(n)) return components;
                        if ("tmpAddress".equals(n)) return null;
                        if ("worldTime".equals(n)) return Long.valueOf(100L);
                        if ("upTime".equals(n)) return Double.valueOf(1.0);
                        if ("popSignal".equals(n)) return null;
                        if ("invoke".equals(n) && args != null && args.length == 3) {
                            if ("eeprom-1".equals(args[0]) && "get".equals(args[1])) return new Object[] { eeprom };
                            if ("eeprom-1".equals(args[0]) && "getData".equals(args[1]))
                                return new Object[] { new byte[0] };
                            if ("inet-1".equals(args[0]) && "isTcpEnabled".equals(args[1]))
                                return new Object[] { Boolean.valueOf(internetTcpEnabled) };
                            if ("inet-1".equals(args[0]) && "isHttpEnabled".equals(args[1]))
                                return new Object[] { Boolean.valueOf(internetHttpEnabled) };
                        }
                        return null;
                    }
                });
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                    return installedRamBytes;
                }
            };
        }
    }
}
