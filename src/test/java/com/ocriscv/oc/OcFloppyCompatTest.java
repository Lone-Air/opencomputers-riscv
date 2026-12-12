package com.ocriscv.oc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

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
import com.ocriscv.firmware.FatEspReader;
import com.ocriscv.firmware.UefiFirmware;
import com.ocriscv.optical.Iso9660FileSystem;
import com.ocriscv.optical.ReadOnlyFileSystem;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.OcFloppyBlockBackend;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioScsiDevice;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive tests for Linux-mode OpenComputers Floppy Disk compatibility
 * ({@link OcFloppyBlockBackend}, FAT16 + VFAT LFN synthesis, bidirectional writable sync,
 * read-only enforcement, {@link RiscVArchitecture} auto-attachment without hijacking UEFI boot,
 * and guarded live Alpine Linux {@code mount -t vfat} read/write verification).
 */
public class OcFloppyCompatTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");

    private File tempDir;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_floppy_test")
            .toFile();
    }

    @After
    public void tearDown() {
        deleteDir(tempDir);
    }

    // -------------------------------------------------------------------------
    // 1. FAT16 + VFAT LFN Synthesis & FatEspReader Verification
    // -------------------------------------------------------------------------

    @Test
    public void testFat16SynthesisWithNestedDirsLfnMixedCaseAndBinaryFiles() throws Exception {
        InMemoryOcFileSystem fs = new InMemoryOcFileSystem(512L * 1024L, false);
        byte[] helloBytes = "Hello from OC Floppy!\n".getBytes(StandardCharsets.UTF_8);
        byte[] longNameBytes = "Nested VFAT Long File Name content with mixed case.".getBytes(StandardCharsets.UTF_8);
        byte[] dotFileBytes = "label=TestFloppy\n".getBytes(StandardCharsets.UTF_8);
        byte[] binaryBytes = new byte[4096 + 137];
        for (int i = 0; i < binaryBytes.length; i++) {
            binaryBytes[i] = (byte) ((i * 73 + 19) & 0xFF);
        }

        fs.putFile("hello.txt", helloBytes);
        fs.putFile("README.MD", "UPPERCASE 8.3".getBytes(StandardCharsets.US_ASCII));
        fs.putFile(".prop", dotFileBytes);
        fs.putDir("sub");
        fs.putDir("sub/DeepNestedFolderName");
        fs.putFile("sub/long_filename_test.txt", longNameBytes);
        fs.putFile("sub/long_filename_test_2.txt", "collision check".getBytes(StandardCharsets.UTF_8));
        fs.putFile("sub/DeepNestedFolderName/BinaryPayload.bin", binaryBytes);
        fs.putFile("empty.dat", new byte[0]);

        try (OcFloppyBlockBackend backend = new OcFloppyBlockBackend(fs, "MyFloppy", false)) {
            assertFalse(backend.isReadOnly());
            assertTrue("Expected FAT16 image >= 2 MiB", backend.getSizeBytes() >= 2L * 1024L * 1024L);

            FatEspReader fat = FatEspReader.open(backend);
            assertNotNull("Expected valid FAT filesystem", fat);
            assertEquals("Expected unambiguous FAT16", FatEspReader.FatType.FAT16, fat.getFatType());

            assertArrayEquals(helloBytes, fat.readFile("/hello.txt", 64 * 1024));
            assertArrayEquals(
                "UPPERCASE 8.3".getBytes(StandardCharsets.US_ASCII),
                fat.readFile("/README.MD", 64 * 1024));
            assertArrayEquals(dotFileBytes, fat.readFile("/.prop", 64 * 1024));
            assertArrayEquals(longNameBytes, fat.readFile("/sub/long_filename_test.txt", 64 * 1024));
            assertArrayEquals(
                "collision check".getBytes(StandardCharsets.UTF_8),
                fat.readFile("/sub/long_filename_test_2.txt", 64 * 1024));
            assertArrayEquals(binaryBytes, fat.readFile("/sub/DeepNestedFolderName/BinaryPayload.bin", 64 * 1024));
            assertArrayEquals(new byte[0], fat.readFile("/empty.dat", 64 * 1024));

            // Verify exact mixed-case LFN preservation in directory listings.
            List<FatEspReader.DirEntry> subEntries = fat.listDirectory("/sub");
            assertNotNull(subEntries);
            Set<String> subNames = new LinkedHashSet<String>();
            for (FatEspReader.DirEntry e : subEntries) {
                subNames.add(e.name);
            }
            assertTrue(
                "Missing exact LFN DeepNestedFolderName: " + subNames,
                subNames.contains("DeepNestedFolderName"));
            assertTrue(
                "Missing exact LFN long_filename_test.txt: " + subNames,
                subNames.contains("long_filename_test.txt"));
            assertTrue(
                "Missing exact LFN long_filename_test_2.txt: " + subNames,
                subNames.contains("long_filename_test_2.txt"));
        }
    }

    // -------------------------------------------------------------------------
    // 2. Read-Only Floppy Enforcement (VIRTIO_BLK_F_RO)
    // -------------------------------------------------------------------------

    @Test
    public void testReadOnlyFloppyRejectsWritesAndAdvertisesVirtioRoFeature() throws Exception {
        InMemoryOcFileSystem roFs = new InMemoryOcFileSystem(-1L, true);
        roFs.putFile("boot/kernel.bin", "RISCOS_KERNEL".getBytes(StandardCharsets.US_ASCII));

        try (OcFloppyBlockBackend backend = new OcFloppyBlockBackend(roFs, "RiscOS", true)) {
            assertTrue(backend.isReadOnly());
            FatEspReader fat = FatEspReader.open(backend);
            assertNotNull(fat);
            assertEquals(FatEspReader.FatType.FAT16, fat.getFatType());
            assertArrayEquals(
                "RISCOS_KERNEL".getBytes(StandardCharsets.US_ASCII),
                fat.readFile("/boot/kernel.bin", 4096));

            try {
                backend.write(0L, new byte[512], 0, 512);
                fail("Expected IOException when writing to read-only OC floppy backend");
            } catch (IOException expected) {
                // Expected.
            }

            // Verify VirtioBlockDevice advertises VIRTIO_BLK_F_RO (bit 5) in device features!
            RamMemory ram = new RamMemory(RamMemory.RAM_BASE, 1024 * 1024);
            VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, null, backend);
            vblk.write32(VirtioBlockDevice.REG_DEVICE_FEATURES_SEL, 0);
            int featsLo = vblk.read32(VirtioBlockDevice.REG_DEVICE_FEATURES);
            assertTrue(
                "Expected VIRTIO_BLK_F_RO feature bit set",
                (featsLo & (int) VirtioBlockDevice.VIRTIO_BLK_F_RO) != 0);
        }
    }

    // -------------------------------------------------------------------------
    // 3. Writable Floppy Bidirectional Sync Round-Trip + Corruption Guard
    // -------------------------------------------------------------------------

    @Test
    public void testWritableFloppySyncsAddedModifiedDeletedFilesAndIgnoresCorruptImage() throws Exception {
        // Initial OC floppy state
        InMemoryOcFileSystem targetFs = new InMemoryOcFileSystem(512L * 1024L, false);
        targetFs.putFile("keep.txt", "unchanged".getBytes(StandardCharsets.UTF_8));
        targetFs.putFile("modify.txt", "before".getBytes(StandardCharsets.UTF_8));
        targetFs.putFile("delete_me.txt", "bye".getBytes(StandardCharsets.UTF_8));
        targetFs.putDir("old_dir");
        targetFs.putFile("old_dir/old.txt", "old".getBytes(StandardCharsets.UTF_8));

        // Build a second FAT16 image representing guest modifications (added file + dir, modified file, deleted
        // file/dir)
        InMemoryOcFileSystem desiredFs = new InMemoryOcFileSystem(512L * 1024L, false);
        desiredFs.putFile("keep.txt", "unchanged".getBytes(StandardCharsets.UTF_8));
        desiredFs.putFile("modify.txt", "after_linux_edit".getBytes(StandardCharsets.UTF_8));
        desiredFs.putDir("new_folder");
        desiredFs.putFile("new_folder/Created_By_Linux_Guest.txt", "new content!".getBytes(StandardCharsets.UTF_8));

        byte[] modifiedFatImage;
        try (OcFloppyBlockBackend donor = new OcFloppyBlockBackend(desiredFs, "MyFloppy", false)) {
            modifiedFatImage = new byte[(int) donor.getSizeBytes()];
            donor.read(0L, modifiedFatImage, 0, modifiedFatImage.length);
        }

        try (OcFloppyBlockBackend backend = new OcFloppyBlockBackend(targetFs, "MyFloppy", false)) {
            assertEquals(modifiedFatImage.length, backend.getSizeBytes());

            // Simulate guest writing the modified FAT16 image sectors and flushing.
            backend.write(0L, modifiedFatImage, 0, modifiedFatImage.length);
            assertTrue(backend.isDirty());
            backend.flush();
            assertFalse(backend.isDirty());

            // Verify exact bidirectional sync back into targetFs!
            assertTrue(targetFs.exists("keep.txt"));
            assertArrayEquals("unchanged".getBytes(StandardCharsets.UTF_8), targetFs.getFileBytes("keep.txt"));
            assertTrue(targetFs.exists("modify.txt"));
            assertArrayEquals("after_linux_edit".getBytes(StandardCharsets.UTF_8), targetFs.getFileBytes("modify.txt"));
            assertFalse("Deleted file must be removed from OC FS", targetFs.exists("delete_me.txt"));
            assertFalse("Deleted dir child must be removed from OC FS", targetFs.exists("old_dir/old.txt"));
            assertFalse("Deleted dir must be removed from OC FS", targetFs.exists("old_dir"));
            assertTrue("Created dir must exist in OC FS", targetFs.exists("new_folder"));
            assertTrue(targetFs.isDirectory("new_folder"));
            assertArrayEquals(
                "new content!".getBytes(StandardCharsets.UTF_8),
                targetFs.getFileBytes("new_folder/Created_By_Linux_Guest.txt"));

            // Now simulate a mid-mkfs corrupted boot sector -> flush() must NOT wipe targetFs!
            byte[] zeros = new byte[512];
            backend.write(0L, zeros, 0, 512);
            backend.flush();
            assertTrue("Corrupt BPB must not delete OC FS files", targetFs.exists("keep.txt"));
            assertTrue(
                "Corrupt BPB must not delete OC FS files",
                targetFs.exists("new_folder/Created_By_Linux_Guest.txt"));
        }
    }

    @Test
    public void testFat16TruncatedChainNotSyncedAndSfnCollisionSubdirAllocatesEnoughClusters() throws Exception {
        // (a) Truncated FAT16 chain (directory fileSize > linked cluster bytes) must be rejected as corrupt!
        InMemoryOcFileSystem fsTrunc = new InMemoryOcFileSystem(512L * 1024L, false);
        byte[] origPayload = new byte[2048]; // spans 4 sectors (4 clusters at 512B/cluster)
        Arrays.fill(origPayload, (byte) 'A');
        fsTrunc.putFile("DATA.BIN", origPayload);

        try (OcFloppyBlockBackend backend = new OcFloppyBlockBackend(fsTrunc, "TruncTest", false)) {
            byte[] img = backend.exportImageBytes();
            int sectorsPerFat = (img[22] & 0xFF) | ((img[23] & 0xFF) << 8);
            int fat1Off = 512;
            int rootOff = (1 + 2 * sectorsPerFat) * 512;
            // Locate DATA.BIN entry in root directory and truncate its FAT16 chain to 1 cluster (EOC).
            int startCluster = -1;
            for (int off = rootOff; off < rootOff + 512 * 32; off += 32) {
                if ((img[off] & 0xFF) == 0) {
                    break;
                }
                String sfn = new String(img, off, 11, StandardCharsets.ISO_8859_1);
                if ("DATA    BIN".equals(sfn)) {
                    startCluster = (img[off + 26] & 0xFF) | ((img[off + 27] & 0xFF) << 8);
                    break;
                }
            }
            assertTrue("Expected DATA.BIN start cluster >= 2", startCluster >= 2);
            byte[] eoc = new byte[] { (byte) 0xFF, (byte) 0xFF };
            backend.write((long) fat1Off + (long) startCluster * 2L, eoc, 0, 2);
            backend.flush();
            // Original 2048-byte file on OC FS must remain completely intact (NOT truncated to 512 bytes)!
            assertArrayEquals(origPayload, fsTrunc.getFileBytes("DATA.BIN"));
        }

        // (b) Subdirectory SFN collision at a cluster boundary (e.g. ABCDEFGHIJKL before ABCDEF~1)
        // must pre-allocate enough clusters so ZERO entries are truncated!
        InMemoryOcFileSystem fsSub = new InMemoryOcFileSystem(512L * 1024L, false);
        fsSub.putDir("collide");
        // Fill 13 strict-8.3 siblings + ABCDEFGHIJKL (2 slots, grabs ABCDEF~1) + ABCDEF~1 (forced to ABCDEF~2 + LFN = 2
        // slots!) + "." + ".." = 19 slots > 16 slots (512B cluster) -> MUST allocate 2 clusters!
        fsSub.putFile("collide/ABCDEFGHIJKL", "long_one".getBytes(StandardCharsets.US_ASCII));
        fsSub.putFile("collide/ABCDEF~1", "colliding_83".getBytes(StandardCharsets.US_ASCII));
        for (int i = 0; i < 13; i++) {
            fsSub.putFile(String.format("collide/F%02d.TXT", i), ("v" + i).getBytes(StandardCharsets.US_ASCII));
        }

        try (OcFloppyBlockBackend backend = new OcFloppyBlockBackend(fsSub, "SfnCol", false)) {
            FatEspReader fat = FatEspReader.open(backend);
            assertNotNull(fat);
            assertArrayEquals(
                "long_one".getBytes(StandardCharsets.US_ASCII),
                fat.readFile("/collide/ABCDEFGHIJKL", 4096));
            assertArrayEquals(
                "colliding_83".getBytes(StandardCharsets.US_ASCII),
                fat.readFile("/collide/ABCDEF~1", 4096));
            for (int i = 0; i < 13; i++) {
                String path = String.format("/collide/F%02d.TXT", i);
                assertArrayEquals(("v" + i).getBytes(StandardCharsets.US_ASCII), fat.readFile(path, 4096));
            }
        }
    }

    // -------------------------------------------------------------------------
    // 4. RiscVArchitecture Auto-Attachment & Non-UEFI-Hijack Ordering
    // -------------------------------------------------------------------------

    @Test
    public void testRiscVArchitectureAttachesOcFloppiesWithoutHijackingUefiBoot() throws Exception {
        // Create a bootable UEFI CD-ROM ISO (same minimal pattern as HddCompatTest)
        byte[] efiApp = buildMinimalUefiShutdownAppPe("FLOPPY-BOOT-OK\r\n");
        byte[] esp = buildMinimalFat12Esp("BOOTRISCV64.EFI", efiApp);
        byte[] isoBytes = buildHybridElToritoIso(esp);
        File isoFile = new File(tempDir, "boot.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(isoBytes);
        }

        // Create a writable OC floppy (512 KiB) and a read-only OC floppy (RiscOS) + tmpfs
        InMemoryOcFileSystem writableFloppy = new InMemoryOcFileSystem(512L * 1024L, false);
        writableFloppy.putFile("notes.txt", "floppy_notes".getBytes(StandardCharsets.UTF_8));
        // Even if a floppy happens to contain /EFI/BOOT/BOOTRISCV64.EFI, it MUST NOT hijack CD-ROM/HDD UEFI boot!
        writableFloppy.putDir("EFI");
        writableFloppy.putDir("EFI/BOOT");
        writableFloppy.putFile("EFI/BOOT/BOOTRISCV64.EFI", buildMinimalUefiShutdownAppPe("WRONG-FLOPPY-BOOT\r\n"));

        InMemoryOcFileSystem roLootFloppy = new InMemoryOcFileSystem(-1L, true);
        roLootFloppy.putFile("boot/kernel.bin", "RISCOS".getBytes(StandardCharsets.US_ASCII));

        InMemoryOcFileSystem tmpfs = new InMemoryOcFileSystem(512L * 1024L, false);
        tmpfs.putFile("scratch.tmp", "volatile".getBytes(StandardCharsets.US_ASCII));

        boolean prevNative = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = false;
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            FloppyArchSimEnv env = new FloppyArchSimEnv("fs-tmpfs");
            // Register floppies BEFORE CD-ROM in OC component list to prove floppies still sort AFTER CD-ROM!
            env.addFilesystem("fs-floppy-rw", writableFloppy, "myfloppy");
            env.addFilesystem("fs-floppy-ro", roLootFloppy, "RiscOS");
            env.addFilesystem("fs-tmpfs", tmpfs, "tmpfs");
            env.addFilesystem("fs-cdrom", new ReadOnlyFileSystem(isoFs), "boot_cd");

            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            ExecutionResult res = runUntilStop(arch, 60);
            String desc = (res instanceof ExecutionResult.Error)
                ? ("Error(" + ((ExecutionResult.Error) res).message + ")")
                : String.valueOf(res);
            assertTrue("Expected clean UEFI shutdown, got: " + desc, res instanceof ExecutionResult.Shutdown);

            // Optical CD-ROM + 2 OC floppies live on VirtIO-SCSI (0 VirtIO-Blk HDDs; tmpfs excluded!):
            // External addresses sort lexicographically by UUID, so SCSI0 = CD-ROM,
            // SCSI8 = RO floppy ("fs-floppy-ro"), SCSI9 = RW floppy ("fs-floppy-rw").
            assertEquals(
                "Expected 0 VirtIO-Blk HDDs (CD-ROM & floppies are on VirtIO-SCSI)",
                0,
                arch.getVirtioBlockCount());
            VirtioScsiDevice scsi = arch.getVirtioScsi();
            assertNotNull("Expected VirtioScsiDevice attached", scsi);
            assertEquals(
                "Expected CD-ROM + 2 floppies on VirtIO-SCSI (tmpfs excluded)",
                3,
                scsi.getAttachedTargetCount());
            assertTrue(
                scsi.getBackend(VirtioScsiDevice.OPTICAL_TARGET_START)
                    .isReadOnly());
            assertFalse(scsi.getBackend(VirtioScsiDevice.OPTICAL_TARGET_START) instanceof OcFloppyBlockBackend);

            assertTrue(scsi.getBackend(VirtioScsiDevice.FLOPPY_TARGET_START) instanceof OcFloppyBlockBackend);
            assertTrue(
                scsi.getBackend(VirtioScsiDevice.FLOPPY_TARGET_START)
                    .isReadOnly());

            assertTrue(scsi.getBackend(VirtioScsiDevice.FLOPPY_TARGET_START + 1) instanceof OcFloppyBlockBackend);
            assertFalse(
                scsi.getBackend(VirtioScsiDevice.FLOPPY_TARGET_START + 1)
                    .isReadOnly());

            String screen = arch.getConsoleBridge()
                .getScreenText();
            assertTrue("Expected CD-ROM UEFI app output:\n" + screen, screen.contains("FLOPPY-BOOT-OK"));
            assertFalse("Floppy must never hijack UEFI boot:\n" + screen, screen.contains("WRONG-FLOPPY-BOOT"));
            assertTrue("POST must list SCSI8 [FLOPPY] RO:\n" + screen, screen.contains("SCSI8: [FLOPPY]"));
            assertTrue("POST must list SCSI9 [FLOPPY] RW:\n" + screen, screen.contains("SCSI9: [FLOPPY]"));

            arch.close();
        } finally {
            OcRiscVConfig.enableNativeAccelerator = prevNative;
            isoFs.close();
        }
    }

    // -------------------------------------------------------------------------
    // 5. Guarded Live Alpine Linux End-to-End VFAT Mount, Read & Write Sync Test
    // -------------------------------------------------------------------------

    @Test
    public void testGuardedLiveAlpineLinuxMountsReadsAndWritesOcFloppy() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd image not present", REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native RV64GC accelerator not available", NativeLoader.isAvailable());

        File tmpSvhd = Files.createTempFile("ocriscv_floppy_live_", ".svhd")
            .toFile();
        SparseDiskBlockBackend hddBackend = null;
        OcFloppyBlockBackend floppyBackend = null;
        NativeExecutionSession nativeSession = null;
        try {
            // NEVER mutate the original .svhd! Always copy to /tmp and delete in finally.
            Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            hddBackend = new SparseDiskBlockBackend(tmpSvhd, 4L * 1024L * 1024L * 1024L, false);

            // Populate writable OC floppy with root file + nested LFN file.
            InMemoryOcFileSystem ocFloppyFs = new InMemoryOcFileSystem(512L * 1024L, false);
            ocFloppyFs.putFile("hello.txt", "HELLO_OC_FLOPPY_42\n".getBytes(StandardCharsets.UTF_8));
            ocFloppyFs.putDir("sub");
            ocFloppyFs.putFile("sub/long_filename_test.txt", "NESTED_LFN_OK_99\n".getBytes(StandardCharsets.UTF_8));
            floppyBackend = new OcFloppyBlockBackend(ocFloppyFs, "OCFLOPPY", false);

            long ramBytes = 256L * 1024L * 1024L;
            RamMemory ram = new RamMemory(RamMemory.RAM_BASE, ramBytes);
            nativeSession = new NativeExecutionSession(ram.getBaseAddress(), ram.getSizeBytes());
            nativeSession.setJitEnabled(true);
            ram.attachNativeHandle(nativeSession.getHandle());

            PhysicalBus bus = new PhysicalBus(ram);
            SysconDevice syscon = new SysconDevice();
            ClintDevice clint = new ClintDevice();
            PlicDevice plic = new PlicDevice();
            Uart16550Device uart = new Uart16550Device(plic);
            VirtioBlockDevice vblk0 = new VirtioBlockDevice(0, ram, plic, hddBackend);
            VirtioBlockDevice vblk1 = new VirtioBlockDevice(1, ram, plic, floppyBackend);

            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);
            bus.registerDevice(uart);
            bus.registerDevice(vblk0);
            bus.registerDevice(vblk1);

            RiscVCpu cpu = new RiscVCpu(bus);
            clint.attachCsrs(cpu.getCsrs());
            SbiHandler sbi = new SbiHandler(clint, uart);

            List<UefiFirmware.DriveDescriptor> drives = Arrays.asList(
                new UefiFirmware.DriveDescriptor(0, hddBackend, false, false, "Alpine-HDD"),
                new UefiFirmware.DriveDescriptor(1, floppyBackend, false, true, "OCFLOPPY"));
            UefiFirmware.BootCandidate candidate = UefiFirmware.findBootableEfi(drives);
            assertNotNull("Expected UEFI BOOTRISCV64.EFI on Alpine .svhd", candidate);
            assertEquals("UEFI must boot Alpine HDD, not floppy", 0, candidate.drive.slotIndex);

            UefiFirmware fw = UefiFirmware.boot(candidate, drives, cpu, clint, uart, ramBytes);
            nativeSession.pushCpuStateToNative(cpu);

            StringBuilder serialLog = new StringBuilder();
            long deadline = System.nanoTime() + 45_000_000_000L;
            boolean sentGrubConsole = false;
            boolean sentGrubBoot = false;
            boolean sentMountCmd = false;
            boolean sawVdbQueueReady = false;
            boolean completedMountTest = false;

            while (System.nanoTime() < deadline) {
                NativeExecutionSession.SliceResult sr = nativeSession
                    .runBatch(cpu, bus, clint, plic, syscon, 5_000_000, 16L);

                byte[] tx = uart.drainTxBytes();
                if (tx.length > 0) {
                    serialLog.append(new String(tx, StandardCharsets.ISO_8859_1));
                }

                if (fw.isBootServicesExited() && !sawVdbQueueReady
                    && vblk1.read32(VirtioBlockDevice.REG_QUEUE_READY) == 1) {
                    sawVdbQueueReady = true;
                }

                // Enter GRUB command line ('c') to boot directly into /bin/sh with verbose console
                // so we can run real Linux vfat mount/read/write/umount against /dev/vdb (OC floppy).
                if (!sentGrubConsole && !fw.isBootServicesExited() && serialLog.indexOf("GNU GRUB") >= 0) {
                    uart.pushRxByte('c');
                    sentGrubConsole = true;
                }
                if (sentGrubConsole && !sentGrubBoot && !fw.isBootServicesExited() && serialLog.indexOf("grub>") >= 0) {
                    pushString(
                        uart,
                        "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                            + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                            + "modules=sd-mod,usb-storage,ext4 rootfstype=ext4 console=ttyS0,9600 init=/bin/sh\r"
                            + "initrd /boot/initramfs-lts\r"
                            + "boot\r");
                    sentGrubBoot = true;
                }
                if (fw.isBootServicesExited() && !sentMountCmd
                    && (serialLog.indexOf("/ #") >= 0 || serialLog.indexOf("can't access tty") >= 0)) {
                    pushString(
                        uart,
                        "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sys /sys 2>/dev/null; "
                            + "mount -t devtmpfs dev /dev 2>/dev/null; mount -t tmpfs tmpfs /tmp 2>/dev/null; "
                            + "modprobe vfat; modprobe nls_cp437; modprobe nls_utf8; "
                            + "mkdir -p /tmp/fp && mount -t vfat /dev/vdb /tmp/fp && "
                            + "cat /tmp/fp/hello.txt && cat /tmp/fp/sub/long_filename_test.txt && "
                            + "echo WRITTEN_FROM_ALPINE > /tmp/fp/guest_created_long.txt && "
                            + "sync && umount /tmp/fp && echo FLOPPY_\"\"LINUX_DONE\n");
                    sentMountCmd = true;
                }
                if (sentMountCmd && serialLog.indexOf("FLOPPY_LINUX_DONE") >= 0) {
                    completedMountTest = true;
                    break;
                }

                if (sr.exitCode == NativeCpuBridge.EXIT_BUDGET) {
                    clint.tick(5_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                } else if (sr.exitCode == NativeCpuBridge.EXIT_SBI_ECALL || sr.exitCode == NativeCpuBridge.EXIT_ECALL) {
                    if (fw.isStubPc(cpu.getPc())) {
                        UefiFirmware.Action act = fw.handleEcall(cpu);
                        if (act == UefiFirmware.Action.YIELD_WFI) {
                            clint.tick(500_000L, cpu.getCsrs());
                            plic.updateCsrs(cpu.getCsrs());
                        }
                        nativeSession.pushCpuStateToNative(cpu);
                    } else {
                        sbi.handle(cpu);
                        nativeSession.pushCpuRegsToNative(cpu);
                    }
                } else if (sr.exitCode == NativeCpuBridge.EXIT_UNHANDLED_TRAP) {
                    throw new AssertionError(
                        "Unhandled CPU trap during live Alpine floppy test: " + cpu.getLastUnhandledTrap()
                            + "\nSerial tail:\n"
                            + tail(serialLog, 1500));
                } else if (sr.exitCode == NativeCpuBridge.EXIT_WFI) {
                    clint.tick(500_000L, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    nativeSession.pushCpuRegsToNative(cpu);
                }
            }

            String log = serialLog.toString();
            assertTrue("Expected POST banner to list VirtIO1 [FLOPPY]:\n" + log, log.contains("VirtIO1: [FLOPPY]"));
            assertTrue("Expected Linux virtio_blk to initialize /dev/vdb queue", sawVdbQueueReady);
            assertTrue("Expected Linux kernel to detect /dev/vdb:\n" + tail(serialLog, 1500), log.contains("vdb"));
            assertTrue(
                "Expected Alpine Linux vfat mount & read/write test to finish:\n" + tail(serialLog, 1500),
                completedMountTest);
            assertTrue(
                "Expected Linux to read /mnt/fp/hello.txt:\n" + tail(serialLog, 1500),
                log.contains("HELLO_OC_FLOPPY_42"));
            assertTrue(
                "Expected Linux to read /mnt/fp/sub/long_filename_test.txt:\n" + tail(serialLog, 1500),
                log.contains("NESTED_LFN_OK_99"));

            // Close floppy backend -> triggers bidirectional sync back to ocFloppyFs!
            floppyBackend.close();
            floppyBackend = null;

            assertTrue(
                "Expected Linux-written file synced back to OC FileSystem!",
                ocFloppyFs.exists("guest_created_long.txt"));
            String syncedContent = new String(ocFloppyFs.getFileBytes("guest_created_long.txt"), StandardCharsets.UTF_8)
                .trim();
            assertEquals("WRITTEN_FROM_ALPINE", syncedContent);
        } finally {
            if (floppyBackend != null) {
                try {
                    floppyBackend.close();
                } catch (IOException ignored) {}
            }
            if (nativeSession != null) {
                nativeSession.close();
            }
            if (hddBackend != null) {
                try {
                    hddBackend.close();
                } catch (IOException ignored) {}
            }
            tmpSvhd.delete();
        }
    }

    @Test
    public void testFloppyNeverDeletesUnprojectedHostFilesOnRootOverflowOrCaps() throws Exception {
        // 1. Root directory overflow: 220 long-named files (~660 FAT16 root slots > 512 fixed slots).
        InMemoryOcFileSystem rootOverflowFs = new InMemoryOcFileSystem(512L * 1024L, false);
        for (int i = 0; i < 220; i++) {
            String name = String.format("long_player_document_number_%03d.txt", i);
            rootOverflowFs.putFile(name, ("FILE_" + i).getBytes(StandardCharsets.US_ASCII));
        }
        OcFloppyBlockBackend backend = new OcFloppyBlockBackend(rootOverflowFs, "OVERFLOW", false);
        try {
            // Trigger dirty + flush via a harmless sector-0 rewrite (preserves valid FAT16 BPB).
            byte[] bpb = new byte[512];
            backend.read(0L, bpb, 0, 512);
            backend.write(0L, bpb, 0, 512);
            backend.flush();

            // EVERY single one of the 220 host files (including the ~50 omitted from the 512-slot root!)
            // MUST remain intact on the underlying OC FileSystem!
            for (int i = 0; i < 220; i++) {
                String name = String.format("long_player_document_number_%03d.txt", i);
                assertTrue("Unprojected root-overflow file was deleted: " + name, rootOverflowFs.exists(name));
                assertEquals("FILE_" + i, new String(rootOverflowFs.getFileBytes(name), StandardCharsets.US_ASCII));
            }

            // Also verify fromRestoredImage() preserves the same protection for unprojected host files!
            byte[] savedImg = backend.exportImageBytes();
            OcFloppyBlockBackend restored = OcFloppyBlockBackend
                .fromRestoredImage(rootOverflowFs, "OVERFLOW", false, savedImg);
            restored.write(0L, bpb, 0, 512);
            restored.flush();
            restored.close();
            for (int i = 0; i < 220; i++) {
                String name = String.format("long_player_document_number_%03d.txt", i);
                assertTrue("Restored floppy deleted unprojected host file: " + name, rootOverflowFs.exists(name));
            }
        } finally {
            backend.close();
        }

        // 2. MAX_FILES cap (> 1024 files in a subdirectory so root dir does NOT overflow):
        // Unwalked files beyond MAX_FILES must never be deleted on flush!
        InMemoryOcFileSystem manyFilesFs = new InMemoryOcFileSystem(2L * 1024L * 1024L, false);
        int totalFiles = OcFloppyBlockBackend.MAX_FILES + 12;
        for (int i = 0; i < totalFiles; i++) {
            manyFilesFs.putFile(String.format("sub/F%04d.TXT", i), ("D" + i).getBytes(StandardCharsets.US_ASCII));
        }
        OcFloppyBlockBackend manyBackend = new OcFloppyBlockBackend(manyFilesFs, "MANY", false);
        try {
            byte[] bpb = new byte[512];
            manyBackend.read(0L, bpb, 0, 512);
            manyBackend.write(0L, bpb, 0, 512);
            manyBackend.flush();
            for (int i = 0; i < totalFiles; i++) {
                String path = String.format("sub/F%04d.TXT", i);
                assertTrue("File beyond MAX_FILES cap was deleted: " + path, manyFilesFs.exists(path));
            }
        } finally {
            manyBackend.close();
        }

        // 3. MAX_DEPTH cap (> 16 nested dirs): deep host files must never be deleted on flush!
        InMemoryOcFileSystem deepFs = new InMemoryOcFileSystem(512L * 1024L, false);
        StringBuilder deepPath = new StringBuilder();
        for (int d = 1; d <= OcFloppyBlockBackend.MAX_DEPTH + 3; d++) {
            if (d > 1) {
                deepPath.append('/');
            }
            deepPath.append("d")
                .append(d);
        }
        String deepFile = deepPath + "/deep_secret.txt";
        deepFs.putFile(deepFile, "DEEP_DATA_SAFE".getBytes(StandardCharsets.US_ASCII));
        deepFs.putFile("top.txt", "TOP_OK".getBytes(StandardCharsets.US_ASCII));
        OcFloppyBlockBackend deepBackend = new OcFloppyBlockBackend(deepFs, "DEEP", false);
        try {
            byte[] bpb = new byte[512];
            deepBackend.read(0L, bpb, 0, 512);
            deepBackend.write(0L, bpb, 0, 512);
            deepBackend.flush();
            assertTrue("Deep file beyond MAX_DEPTH must not be deleted", deepFs.exists(deepFile));
            assertEquals("DEEP_DATA_SAFE", new String(deepFs.getFileBytes(deepFile), StandardCharsets.US_ASCII));
            assertTrue("Top-level file must remain intact", deepFs.exists("top.txt"));
        } finally {
            deepBackend.close();
        }

        // 4. Parser MAX_FILES overflow: if the FAT16 image itself grows beyond MAX_FILES (1025+ entries),
        // parseFat16Directory() MUST mark tree.corrupt = true and skip destructive sync!
        InMemoryOcFileSystem parseCapFs = new InMemoryOcFileSystem(2L * 1024L * 1024L, false);
        parseCapFs.putFile("keep_me.txt", "PROTECTED".getBytes(StandardCharsets.US_ASCII));
        // Build a valid FAT16 image with 1024 files in sub/ plus 2 entries at root (1026 total > MAX_FILES)
        // by appending extra valid 8.3 entries directly into a synthesized subdirectory cluster chain.
        InMemoryOcFileSystem seedFs = new InMemoryOcFileSystem(2L * 1024L * 1024L, false);
        for (int i = 0; i < OcFloppyBlockBackend.MAX_FILES - 2; i++) {
            seedFs.putFile(String.format("big/A%04d.TXT", i), new byte[0]);
        }
        seedFs.putFile("keep_me.txt", "PROTECTED".getBytes(StandardCharsets.US_ASCII));
        OcFloppyBlockBackend seedBackend = new OcFloppyBlockBackend(seedFs, "PARSECAP", false);
        byte[] img = seedBackend.exportImageBytes();
        seedBackend.close();

        // Inject 10 extra empty 8.3 file entries into the root directory so total parsed entries > MAX_FILES (1024).
        int reserved = (img[14] & 0xFF) | ((img[15] & 0xFF) << 8);
        int numFats = img[16] & 0xFF;
        int spf = (img[22] & 0xFF) | ((img[23] & 0xFF) << 8);
        int rootOff = (reserved + numFats * spf) * 512;
        int rootEntries = (img[17] & 0xFF) | ((img[18] & 0xFF) << 8);
        int freeOff = -1;
        for (int off = rootOff; off < rootOff + rootEntries * 32; off += 32) {
            if (img[off] == 0x00) {
                freeOff = off;
                break;
            }
        }
        assertTrue("Expected free root slot for extra entries", freeOff > 0);
        for (int k = 0; k < 10; k++) {
            writeDirEntry83(img, freeOff + k * 32, String.format("EXTRA%03dTXT", k), 0x20, 0, 0);
        }
        // Also delete keep_me.txt's entry in the corrupt-capped image -> if parser did NOT abort on MAX_FILES,
        // flush() would delete keep_me.txt from parseCapFs!
        for (int off = rootOff; off < freeOff; off += 32) {
            String raw = new String(img, off, 11, StandardCharsets.ISO_8859_1);
            if (raw.startsWith("KEEP_ME")) {
                img[off] = (byte) 0xE5;
            }
        }
        OcFloppyBlockBackend capBackend = OcFloppyBlockBackend.fromRestoredImage(parseCapFs, "PARSECAP", false, img);
        try {
            byte[] bpb = Arrays.copyOf(img, 512);
            capBackend.write(0L, bpb, 0, 512);
            capBackend.flush();
            assertTrue(
                "MAX_FILES parse overflow must set tree.corrupt=true and refuse destructive sync",
                parseCapFs.exists("keep_me.txt"));
        } finally {
            capBackend.close();
        }
    }

    /**
     * Regression for v0.14.2 verifier-15 P2: {@code OcFloppyBlockBackend.reconcileProjectedFromParsed()}
     * (used on snapshot restore via {@link OcFloppyBlockBackend#fromRestoredImage}) must NOT add a
     * directory to {@code syncedDirs} if any descendant file or subdirectory is unprojected in the
     * restored FAT16 image, so even a recursive {@code FileSystem.delete()} can never wipe unprojected
     * host descendants when the guest removes the directory.
     */
    @Test
    public void testReconcileProjectedFromParsedProtectsDirectoryWithUnprojectedDescendant() throws Exception {
        // 1. Create initial floppy with keepdir/nested/projected.txt and export its exact FAT16 image.
        InMemoryOcFileSystem baseFs = new InMemoryOcFileSystem(512L * 1024L, false);
        baseFs.putDir("keepdir");
        baseFs.putDir("keepdir/nested");
        baseFs.putFile("keepdir/nested/projected.txt", "visible".getBytes(StandardCharsets.UTF_8));
        baseFs.putDir("emptydir");
        OcFloppyBlockBackend orig = new OcFloppyBlockBackend(baseFs, "SNAPDIR", false);
        byte[] savedImg;
        try {
            savedImg = orig.exportImageBytes();
        } finally {
            orig.close();
        }

        // 2. Add an unprojected descendant file on the live OC filesystem that does NOT exist in savedImg.
        baseFs.putFile("keepdir/nested/secret.bin", "DO_NOT_DELETE".getBytes(StandardCharsets.UTF_8));

        // Wrap baseFs with a recursive-deleting FileSystem that tracks delete() calls so any erroneous
        // delete("keepdir") or delete("keepdir/nested") would immediately wipe secret.bin!
        final List<String> deletedPaths = new ArrayList<String>();
        FileSystem recursiveDeleteFs = new FileSystem() {

            @Override
            public boolean isReadOnly() {
                return baseFs.isReadOnly();
            }

            @Override
            public long spaceTotal() {
                return baseFs.spaceTotal();
            }

            @Override
            public long spaceUsed() {
                return baseFs.spaceUsed();
            }

            @Override
            public boolean exists(String path) {
                return baseFs.exists(path);
            }

            @Override
            public long size(String path) {
                return baseFs.size(path);
            }

            @Override
            public boolean isDirectory(String path) {
                return baseFs.isDirectory(path);
            }

            @Override
            public long lastModified(String path) {
                return baseFs.lastModified(path);
            }

            @Override
            public String[] list(String path) {
                return baseFs.list(path);
            }

            @Override
            public boolean delete(String path) {
                deletedPaths.add(path);
                // Recursive delete simulation: remove the path and any descendants!
                String norm = path.startsWith("/") ? path.substring(1) : path;
                if (baseFs.isDirectory(norm)) {
                    String[] kids = baseFs.list(norm);
                    if (kids != null) {
                        for (int i = 0; i < kids.length; i++) {
                            String k = kids[i].endsWith("/") ? kids[i].substring(0, kids[i].length() - 1) : kids[i];
                            delete(norm + "/" + k);
                        }
                    }
                }
                return baseFs.delete(norm);
            }

            @Override
            public boolean makeDirectory(String path) {
                return baseFs.makeDirectory(path);
            }

            @Override
            public boolean rename(String from, String to) throws FileNotFoundException {
                return baseFs.rename(from, to);
            }

            @Override
            public boolean setLastModified(String path, long time) {
                return baseFs.setLastModified(path, time);
            }

            @Override
            public int open(String path, Mode mode) throws FileNotFoundException {
                return baseFs.open(path, mode);
            }

            @Override
            public Handle getHandle(int id) {
                return baseFs.getHandle(id);
            }

            @Override
            public void close() {
                baseFs.close();
            }

            @Override
            public void load(NBTTagCompound nbt) {
                baseFs.load(nbt);
            }

            @Override
            public void save(NBTTagCompound nbt) {
                baseFs.save(nbt);
            }
        };

        // 3. Restore via fromRestoredImage() -> invokes reconcileProjectedFromParsed().
        OcFloppyBlockBackend restored = OcFloppyBlockBackend
            .fromRestoredImage(recursiveDeleteFs, "SNAPDIR", false, Arrays.copyOf(savedImg, savedImg.length));
        try {
            // Simulate guest removing BOTH keepdir and emptydir in the FAT16 root directory.
            byte[] modified = restored.exportImageBytes();
            int reserved = (modified[14] & 0xFF) | ((modified[15] & 0xFF) << 8);
            int numFats = modified[16] & 0xFF;
            int spf = (modified[22] & 0xFF) | ((modified[23] & 0xFF) << 8);
            int rootOff = (reserved + numFats * spf) * 512;
            int rootEntries = (modified[17] & 0xFF) | ((modified[18] & 0xFF) << 8);
            boolean markedKeep = false;
            boolean markedEmpty = false;
            for (int off = rootOff; off < rootOff + rootEntries * 32; off += 32) {
                int first = modified[off] & 0xFF;
                if (first == 0x00) {
                    break;
                }
                if (first == 0xE5 || (modified[off + 11] & 0xFF) == 0x0F) {
                    continue;
                }
                String raw = new String(modified, off, 11, StandardCharsets.ISO_8859_1);
                if (raw.startsWith("KEEPDI")) {
                    modified[off] = (byte) 0xE5;
                    for (int prev = off - 32; prev >= rootOff && (modified[prev + 11] & 0xFF) == 0x0F; prev -= 32) {
                        modified[prev] = (byte) 0xE5;
                    }
                    markedKeep = true;
                } else if (raw.startsWith("EMPTYD")) {
                    modified[off] = (byte) 0xE5;
                    for (int prev = off - 32; prev >= rootOff && (modified[prev + 11] & 0xFF) == 0x0F; prev -= 32) {
                        modified[prev] = (byte) 0xE5;
                    }
                    markedEmpty = true;
                }
            }
            assertTrue("Expected KEEPDIR entry in root dir", markedKeep);
            assertTrue("Expected EMPTYDIR entry in root dir", markedEmpty);

            restored.write(rootOff, modified, rootOff, rootEntries * 32);
            restored.flush();

            // Unprojected descendant and its ancestor dirs MUST survive untouched!
            assertTrue(
                "Unprojected descendant file MUST survive snapshot-restored rmdir",
                baseFs.exists("keepdir/nested/secret.bin"));
            assertArrayEquals(
                "DO_NOT_DELETE".getBytes(StandardCharsets.UTF_8),
                baseFs.getFileBytes("keepdir/nested/secret.bin"));
            assertTrue("Ancestor directory keepdir MUST survive", baseFs.exists("keepdir"));
            assertTrue("Ancestor directory keepdir/nested MUST survive", baseFs.exists("keepdir/nested"));
            assertFalse(
                "Projected file inside keepdir/nested should still sync removal",
                baseFs.exists("keepdir/nested/projected.txt"));
            assertFalse(
                "Fully projected empty directory emptydir should still sync removal",
                baseFs.exists("emptydir"));
            for (int i = 0; i < deletedPaths.size(); i++) {
                String p = deletedPaths.get(i);
                assertFalse("Must never invoke delete() on keepdir: " + p, "keepdir".equals(p) || "/keepdir".equals(p));
                assertFalse(
                    "Must never invoke delete() on keepdir/nested: " + p,
                    "keepdir/nested".equals(p) || "/keepdir/nested".equals(p));
            }
        } finally {
            restored.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Minimal Test Doubles
    // -------------------------------------------------------------------------

    private static void pushString(Uart16550Device uart, String s) {
        byte[] bytes = s.getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < bytes.length; i++) {
            uart.pushRxByte(bytes[i] & 0xFF);
        }
    }

    private static String tail(StringBuilder sb, int maxChars) {
        if (sb.length() <= maxChars) {
            return sb.toString();
        }
        return sb.substring(sb.length() - maxChars);
    }

    private static ExecutionResult runUntilStop(RiscVArchitecture arch, int maxSteps) throws Exception {
        boolean syncReturn = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncReturn);
            syncReturn = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncReturn = true;
                continue;
            }
            if (res instanceof ExecutionResult.Shutdown || res instanceof ExecutionResult.Error) {
                return res;
            }
        }
        return null;
    }

    /** Clean in-memory OC {@link FileSystem} test double supporting reads, writes, directories, and deletions. */
    private static final class InMemoryOcFileSystem implements FileSystem {

        private final long capacity;
        private final boolean readOnly;
        private final Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        private final Set<String> dirs = new LinkedHashSet<String>();
        private final Map<Integer, Handle> handles = new HashMap<Integer, Handle>();
        private int nextHandleId = 1;

        InMemoryOcFileSystem(long capacity, boolean readOnly) {
            this.capacity = capacity;
            this.readOnly = readOnly;
        }

        void putDir(String path) {
            String norm = norm(path);
            if (!norm.isEmpty()) {
                dirs.add(norm);
            }
        }

        void putFile(String path, byte[] data) {
            String norm = norm(path);
            int slash = norm.indexOf('/');
            while (slash > 0) {
                dirs.add(norm.substring(0, slash));
                slash = norm.indexOf('/', slash + 1);
            }
            files.put(norm, Arrays.copyOf(data, data.length));
        }

        byte[] getFileBytes(String path) {
            return files.get(norm(path));
        }

        private static String norm(String raw) {
            if (raw == null) {
                return "";
            }
            int s = 0;
            int e = raw.length();
            while (s < e && raw.charAt(s) == '/') {
                s++;
            }
            while (e > s && raw.charAt(e - 1) == '/') {
                e--;
            }
            return raw.substring(s, e);
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public long spaceTotal() {
            return capacity;
        }

        @Override
        public long spaceUsed() {
            long sum = 0L;
            for (byte[] b : files.values()) {
                sum += b.length;
            }
            return sum;
        }

        @Override
        public boolean exists(String path) {
            String n = norm(path);
            return n.isEmpty() || files.containsKey(n) || dirs.contains(n);
        }

        @Override
        public long size(String path) {
            byte[] b = files.get(norm(path));
            return b != null ? b.length : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            String n = norm(path);
            return n.isEmpty() || dirs.contains(n);
        }

        @Override
        public long lastModified(String path) {
            return 1735689600000L;
        }

        @Override
        public String[] list(String path) {
            String dir = norm(path);
            if (!dir.isEmpty() && !dirs.contains(dir)) {
                return null;
            }
            String prefix = dir.isEmpty() ? "" : (dir + "/");
            Set<String> children = new LinkedHashSet<String>();
            for (String d : dirs) {
                if (d.startsWith(prefix)) {
                    String rem = d.substring(prefix.length());
                    int sl = rem.indexOf('/');
                    if (sl < 0 && !rem.isEmpty()) {
                        children.add(rem + "/");
                    }
                }
            }
            for (String f : files.keySet()) {
                if (f.startsWith(prefix)) {
                    String rem = f.substring(prefix.length());
                    if (rem.indexOf('/') < 0 && !rem.isEmpty()) {
                        children.add(rem);
                    }
                }
            }
            return children.toArray(new String[0]);
        }

        @Override
        public boolean delete(String path) {
            if (readOnly) {
                return false;
            }
            String n = norm(path);
            if (files.remove(n) != null) {
                return true;
            }
            if (dirs.contains(n)) {
                String prefix = n + "/";
                for (String f : files.keySet()) {
                    if (f.startsWith(prefix)) {
                        return false;
                    }
                }
                for (String d : dirs) {
                    if (d.startsWith(prefix)) {
                        return false;
                    }
                }
                return dirs.remove(n);
            }
            return false;
        }

        @Override
        public boolean makeDirectory(String path) {
            if (readOnly) {
                return false;
            }
            String n = norm(path);
            if (n.isEmpty() || files.containsKey(n)) {
                return false;
            }
            dirs.add(n);
            return true;
        }

        @Override
        public boolean rename(String from, String to) throws FileNotFoundException {
            return false;
        }

        @Override
        public boolean setLastModified(String path, long time) {
            return false;
        }

        @Override
        public int open(String path, Mode mode) throws FileNotFoundException {
            final String n = norm(path);
            if (mode == Mode.Read) {
                final byte[] data = files.get(n);
                if (data == null) {
                    throw new FileNotFoundException(path);
                }
                int id = nextHandleId++;
                handles.put(Integer.valueOf(id), new Handle() {

                    private int pos;

                    @Override
                    public long position() {
                        return pos;
                    }

                    @Override
                    public long length() {
                        return data.length;
                    }

                    @Override
                    public void close() {
                        handles.remove(Integer.valueOf(id));
                    }

                    @Override
                    public int read(byte[] dst) {
                        if (pos >= data.length) {
                            return -1;
                        }
                        int take = Math.min(dst.length, data.length - pos);
                        System.arraycopy(data, pos, dst, 0, take);
                        pos += take;
                        return take;
                    }

                    @Override
                    public long seek(long to) {
                        pos = (int) Math.max(0L, Math.min((long) data.length, to));
                        return pos;
                    }

                    @Override
                    public void write(byte[] src) throws IOException {
                        throw new IOException("read-only handle");
                    }
                });
                return id;
            }
            if (readOnly) {
                throw new FileNotFoundException("read-only filesystem");
            }
            int id = nextHandleId++;
            final ByteArrayOutputStream baos = new ByteArrayOutputStream();
            files.put(n, new byte[0]);
            handles.put(Integer.valueOf(id), new Handle() {

                @Override
                public long position() {
                    return baos.size();
                }

                @Override
                public long length() {
                    return baos.size();
                }

                @Override
                public void close() {
                    files.put(n, baos.toByteArray());
                    handles.remove(Integer.valueOf(id));
                }

                @Override
                public int read(byte[] dst) throws IOException {
                    throw new IOException("write-only handle");
                }

                @Override
                public long seek(long to) {
                    return baos.size();
                }

                @Override
                public void write(byte[] src) throws IOException {
                    baos.write(src);
                    files.put(n, baos.toByteArray());
                }
            });
            return id;
        }

        @Override
        public Handle getHandle(int id) {
            return handles.get(Integer.valueOf(id));
        }

        @Override
        public void close() {
            handles.clear();
        }

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    public static final class MockOcFsHost implements Environment {

        private final FileSystem fs;

        MockOcFsHost(FileSystem fs) {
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

    /** Minimal OC Machine sim environment for testing RiscVArchitecture floppy enumeration. */
    private static final class FloppyArchSimEnv {

        private final String tmpAddr;
        private final Map<String, String> components = new LinkedHashMap<String, String>();
        private final Map<String, Component> compProxies = new LinkedHashMap<String, Component>();
        private final Map<String, String> labels = new HashMap<String, String>();
        private final byte[] eepromBytes = RiscVArchitecture.LINUX_BOOT_MAGIC_STRING
            .getBytes(StandardCharsets.US_ASCII);

        FloppyArchSimEnv(String tmpAddr) {
            this.tmpAddr = tmpAddr;
            components.put("eeprom-1", "eeprom");
        }

        void addFilesystem(final String addr, final FileSystem fs, final String label) {
            components.put(addr, "filesystem");
            labels.put(addr, label);
            final Environment fsHost = new MockOcFsHost(fs);
            Component comp = (Component) Proxy
                .newProxyInstance(Component.class.getClassLoader(), new Class<?>[] { Component.class }, (p, m, a) -> {
                    String n = m.getName();
                    if ("address".equals(n)) return addr;
                    if ("name".equals(n)) return "filesystem";
                    if ("host".equals(n)) return fsHost;
                    if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                    return defaultVal(m.getReturnType());
                });
            compProxies.put(addr, comp);
        }

        RiscVArchitecture createArch(final int ramBytes) {
            final Network network = (Network) Proxy
                .newProxyInstance(Network.class.getClassLoader(), new Class<?>[] { Network.class }, (p, m, a) -> {
                    if ("node".equals(m.getName()) && a != null && a.length == 1) {
                        return compProxies.get(String.valueOf(a[0]));
                    }
                    return defaultVal(m.getReturnType());
                });
            final Node machineNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, (p, m, a) -> {
                    String n = m.getName();
                    if ("address".equals(n)) return "machine-node";
                    if ("network".equals(n)) return network;
                    return defaultVal(m.getReturnType());
                });
            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                (p, m, a) -> {
                    if ("internalComponents".equals(m.getName())) {
                        return Collections.<ItemStack>emptyList();
                    }
                    return defaultVal(m.getReturnType());
                });
            final Machine machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return machineNode;
                        if ("components".equals(n)) return components;
                        if ("tmpAddress".equals(n)) return tmpAddr;
                        if ("isRunning".equals(n)) return Boolean.TRUE;
                        if ("isPaused".equals(n)) return Boolean.FALSE;
                        if ("invoke".equals(n)) {
                            String addr = (String) args[0];
                            String cb = (String) args[1];
                            if ("eeprom-1".equals(addr) && "get".equals(cb)) {
                                return new Object[] { eepromBytes };
                            }
                            if ("getLabel".equals(cb)) {
                                return new Object[] { labels.get(addr) };
                            }
                            return new Object[0];
                        }
                        return defaultVal(method.getReturnType());
                    }
                });
            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }

        private static Object defaultVal(Class<?> rt) {
            if (rt == boolean.class) return Boolean.FALSE;
            if (rt == int.class) return Integer.valueOf(0);
            if (rt == long.class) return Long.valueOf(0L);
            if (rt == double.class) return Double.valueOf(0.0);
            return null;
        }
    }

    // Minimal UEFI PE32+ image that prints `message` to UART and shuts down via Syscon.
    private static byte[] buildMinimalUefiShutdownAppPe(String message) {
        byte[] msgBytes = message.getBytes(StandardCharsets.US_ASCII);
        List<Integer> code = new ArrayList<Integer>();
        // li t0, 0x10000000 (UART)
        code.add(0x1000_02B7); // lui t0, 0x10000
        for (int i = 0; i < msgBytes.length; i++) {
            int ch = msgBytes[i] & 0xFF;
            code.add((ch << 20) | (0 << 15) | (0 << 12) | (6 << 7) | 0x13); // addi t1, x0, ch
            code.add((6 << 20) | (5 << 15) | (0 << 12) | (0 << 7) | 0x23); // sb t1, 0(t0)
        }
        // Syscon shutdown: li t0, 0x00100000; li t1, 0x5555; sw t1, 0(t0)
        code.add(0x0010_02B7); // lui t0, 0x100
        code.add(0x0000_5337); // lui t1, 0x5
        code.add(0x5553_0313); // addi t1, t1, 0x555
        code.add((6 << 20) | (5 << 15) | (2 << 12) | (0 << 7) | 0x23); // sw t1, 0(t0)
        code.add(0x0000_006F); // j .

        int codeBytesLen = code.size() * 4;
        int rawSize = (codeBytesLen + 511) & ~511;
        int imageSize = 0x1000 + ((rawSize + 0xFFF) & ~0xFFF);
        byte[] pe = new byte[0x200 + rawSize];

        // DOS header
        pe[0] = 'M';
        pe[1] = 'Z';
        putU32LE(pe, 0x3C, 0x80L);
        // PE signature
        pe[0x80] = 'P';
        pe[0x81] = 'E';
        // COFF header
        putU16LE(pe, 0x84, 0x5064); // IMAGE_FILE_MACHINE_RISCV64
        putU16LE(pe, 0x86, 1); // NumberOfSections
        putU16LE(pe, 0x94, 0xF0); // SizeOfOptionalHeader
        putU16LE(pe, 0x96, 0x22); // Characteristics
        // Optional header (PE32+)
        int opt = 0x98;
        putU16LE(pe, opt, 0x020B);
        putU32LE(pe, opt + 16, 0x1000L); // AddressOfEntryPoint
        putU32LE(pe, opt + 32, 0x1000L); // SectionAlignment
        putU32LE(pe, opt + 36, 0x200L); // FileAlignment
        putU32LE(pe, opt + 56, (long) imageSize); // SizeOfImage
        putU32LE(pe, opt + 60, 0x200L); // SizeOfHeaders
        putU16LE(pe, opt + 68, 10); // EFI_APPLICATION
        putU32LE(pe, opt + 108, 16L); // NumberOfRvaAndSizes
        // Section table (.text)
        int sec = opt + 0xF0;
        System.arraycopy(".text\0\0\0".getBytes(StandardCharsets.US_ASCII), 0, pe, sec, 8);
        putU32LE(pe, sec + 8, (long) codeBytesLen);
        putU32LE(pe, sec + 12, 0x1000L);
        putU32LE(pe, sec + 16, (long) rawSize);
        putU32LE(pe, sec + 20, 0x200L);
        putU32LE(pe, sec + 36, 0x6000_0020L);

        for (int i = 0; i < code.size(); i++) {
            putU32LE(pe, 0x200 + i * 4, code.get(i) & 0xFFFF_FFFFL);
        }
        return pe;
    }

    private static byte[] buildMinimalFat12Esp(String efiFileName, byte[] efiBytes) {
        int totalSectors = 128;
        byte[] fat = new byte[totalSectors * 512];
        fat[0] = (byte) 0xEB;
        fat[1] = 0x3C;
        fat[2] = (byte) 0x90;
        putU16LE(fat, 11, 512);
        fat[13] = 1;
        putU16LE(fat, 14, 1);
        fat[16] = 1;
        putU16LE(fat, 17, 16);
        putU16LE(fat, 19, totalSectors);
        fat[21] = (byte) 0xF8;
        putU16LE(fat, 22, 1);
        fat[510] = 0x55;
        fat[511] = (byte) 0xAA;

        // FAT at sector 1, Root at sector 2, Data starts at sector 3 (cluster 2)
        int fatOff = 512;
        int rootOff = 1024;
        int dataOff = 1536;
        setFat12(fat, fatOff, 0, 0xFF8);
        setFat12(fat, fatOff, 1, 0xFFF);
        setFat12(fat, fatOff, 2, 0xFFF); // EFI dir
        setFat12(fat, fatOff, 3, 0xFFF); // BOOT dir

        int fileClusters = Math.max(1, (efiBytes.length + 511) / 512);
        for (int i = 0; i < fileClusters; i++) {
            int c = 4 + i;
            setFat12(fat, fatOff, c, (i + 1 < fileClusters) ? (c + 1) : 0xFFF);
        }

        // Root entry: EFI
        writeDirEntry83(fat, rootOff, "EFI        ", 0x10, 2, 0);
        // Cluster 2 (/EFI): BOOT
        writeDirEntry83(fat, dataOff, "BOOT       ", 0x10, 3, 0);
        // Cluster 3 (/EFI/BOOT): BOOTRISCV64.EFI -> use LFN + SFN
        String name = efiFileName;
        byte[] sfn = "BOOTRI~1EFI".getBytes(StandardCharsets.US_ASCII);
        int cksum = 0;
        for (int i = 0; i < 11; i++) {
            cksum = ((((cksum & 1) != 0) ? 0x80 : 0) + ((cksum >>> 1) & 0x7F) + (sfn[i] & 0xFF)) & 0xFF;
        }
        int bootDirOff = dataOff + 512;
        int lfnCount = (name.length() + 12) / 13;
        int[] lfnOffs = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };
        int pos = bootDirOff;
        for (int seq = lfnCount; seq >= 1; seq--) {
            fat[pos] = (byte) (seq | (seq == lfnCount ? 0x40 : 0));
            fat[pos + 11] = 0x0F;
            fat[pos + 13] = (byte) cksum;
            int base = (seq - 1) * 13;
            for (int k = 0; k < 13; k++) {
                int idx = base + k;
                int ch = (idx < name.length()) ? name.charAt(idx) : (idx == name.length() ? 0x0000 : 0xFFFF);
                putU16LE(fat, pos + lfnOffs[k], ch);
            }
            pos += 32;
        }
        System.arraycopy(sfn, 0, fat, pos, 11);
        fat[pos + 11] = 0x20;
        putU16LE(fat, pos + 26, 4);
        putU32LE(fat, pos + 28, (long) efiBytes.length);

        System.arraycopy(efiBytes, 0, fat, dataOff + 2 * 512, efiBytes.length);
        return fat;
    }

    private static byte[] buildHybridElToritoIso(byte[] espBytes) {
        int espIsoBlocks = (espBytes.length + 2047) / 2048;
        int totalIsoBlocks = 24 + espIsoBlocks;
        byte[] iso = new byte[totalIsoBlocks * 2048];
        // PVD at sector 16
        int pvd = 16 * 2048;
        iso[pvd] = 1;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, iso, pvd + 1, 5);
        iso[pvd + 6] = 1;
        putU16LE(iso, pvd + 128, 2048);
        iso[pvd + 156] = 34;
        putU32LE(iso, pvd + 156 + 2, 19L);
        putU32LE(iso, pvd + 156 + 10, 2048L);
        iso[pvd + 156 + 25] = 0x02;
        iso[pvd + 156 + 32] = 1;
        // El Torito Boot Record Volume Descriptor at sector 17
        int br = 17 * 2048;
        iso[br] = 0;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, iso, br + 1, 5);
        iso[br + 6] = 1;
        System.arraycopy("EL TORITO SPECIFICATION".getBytes(StandardCharsets.US_ASCII), 0, iso, br + 7, 23);
        putU32LE(iso, br + 0x47, 20L); // Boot Catalog at ISO sector 20
        // Terminator at sector 18
        int term = 18 * 2048;
        iso[term] = (byte) 0xFF;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, iso, term + 1, 5);
        iso[term + 6] = 1;
        // Boot Catalog at sector 20
        int cat = 20 * 2048;
        iso[cat] = 0x01; // Validation entry
        iso[cat + 1] = (byte) 0xEF; // EFI platform
        iso[cat + 30] = 0x55;
        iso[cat + 31] = (byte) 0xAA;
        int sum = 0;
        for (int i = 0; i < 32; i += 2) {
            if (i != 28) {
                sum += ((iso[cat + i] & 0xFF) | ((iso[cat + i + 1] & 0xFF) << 8));
            }
        }
        putU16LE(iso, cat + 28, (-sum) & 0xFFFF);
        // Default boot entry at cat + 32
        int ent = cat + 32;
        iso[ent] = (byte) 0x88; // Bootable
        putU16LE(iso, ent + 6, espBytes.length / 512);
        putU32LE(iso, ent + 8, 22L); // Load RBA = ISO sector 22
        System.arraycopy(espBytes, 0, iso, 22 * 2048, espBytes.length);
        return iso;
    }

    private static void setFat12(byte[] img, int fatOff, int cluster, int value) {
        int pos = fatOff + (cluster * 3) / 2;
        if ((cluster & 1) == 0) {
            img[pos] = (byte) (value & 0xFF);
            img[pos + 1] = (byte) ((img[pos + 1] & 0xF0) | ((value >>> 8) & 0x0F));
        } else {
            img[pos] = (byte) ((img[pos] & 0x0F) | ((value & 0x0F) << 4));
            img[pos + 1] = (byte) ((value >>> 4) & 0xFF);
        }
    }

    private static void writeDirEntry83(byte[] img, int off, String name11, int attr, int cluster, int size) {
        System.arraycopy(name11.getBytes(StandardCharsets.US_ASCII), 0, img, off, 11);
        img[off + 11] = (byte) attr;
        putU16LE(img, off + 26, cluster);
        putU32LE(img, off + 28, (long) size);
    }

    private static void putU16LE(byte[] buf, int off, int value) {
        buf[off] = (byte) (value & 0xFF);
        buf[off + 1] = (byte) ((value >>> 8) & 0xFF);
    }

    private static void putU32LE(byte[] buf, int off, long value) {
        buf[off] = (byte) (value & 0xFFL);
        buf[off + 1] = (byte) ((value >>> 8) & 0xFFL);
        buf[off + 2] = (byte) ((value >>> 16) & 0xFFL);
        buf[off + 3] = (byte) ((value >>> 24) & 0xFFL);
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isDirectory()) {
                    deleteDir(c);
                } else {
                    c.delete();
                }
            }
        }
        dir.delete();
    }
}
