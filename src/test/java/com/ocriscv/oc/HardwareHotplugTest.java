package com.ocriscv.oc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.display.GraphicsAcceleratorEnvironment;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.net.UserModeNetStack;
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.OpticalDiscArchive;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.platform.GfxAccelDevice;
import com.ocriscv.platform.OpticalScsiMediaBackend;
import com.ocriscv.platform.PciDevice;
import com.ocriscv.platform.PciEcamHostBridge;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.UsbDevice;
import com.ocriscv.platform.UsbMassStorageDevice;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioGfxChannelDevice;
import com.ocriscv.platform.VirtioInputDevice;
import com.ocriscv.platform.VirtioMultiportConsoleBase;
import com.ocriscv.platform.VirtioNetDevice;
import com.ocriscv.platform.VirtioOcBridgeDevice;
import com.ocriscv.platform.VirtioScsiDevice;
import com.ocriscv.platform.XhciUsbPciDevice;
import com.ocriscv.storage.HddTier;
import com.ocriscv.storage.ItemLargeHdd;
import com.ocriscv.storage.OcRaidHelper;
import com.ocriscv.storage.UefiNvramStore;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.ComponentConnector;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive v0.21.0 Wave 1A hardware hot-plug &amp; hot-unplug verification suite covering all 8
 * hardware categories plus live Alpine 3.25 and LiberNT guest OS proofs:
 * <ol>
 * <li>RAM hot-swap native crash prevention &amp; {@link RamMemory#resize(long)} write-lock safety</li>
 * <li>Boot VirtIO-Blk HDD &amp; RAID hot-remove ({@code VIRTIO_BLK_S_IOERR}, lock release, zero hang) +
 * re-insert onto VirtIO-SCSI</li>
 * <li>Brand-new empty vanilla OC HDD &amp; Large HDD hot-insert + read-only {@code .svhd} hot-insert</li>
 * <li>Internet Card boot-without -&gt; hot-insert -&gt; hot-remove (server-thread policy probe &amp; link IRQ)</li>
 * <li>{@code oc_bridge} &amp; {@code riscv_gpu} boot-without -&gt; hot-insert -&gt; hot-remove (multiport
 * {@code DEVICE_ADD}/{@code DEVICE_REMOVE}, session cleanup, Turbo T4 toggle)</li>
 * <li>Classic OC Screen A-&gt;B rebind / unbind &amp; T4 Screen server-thread disconnect blanking + key release</li>
 * <li>Optical Burner mid-burn disconnect cleanup ({@code scsiBurnActive} cleared)</li>
 * <li>{@link XhciUsbPciDevice} USB Mass Storage BOT full I/O (Port 3 Audio reservation, Ports 4..11) +
 * zero-duplicate VirtIO-SCSI/xHCI routing guard</li>
 * <li>Live Alpine 3.25 ({@code /tmp/} copy): brand-new HDD hot-insert R/W + remove, boot {@code /dev/vdb}
 * hot-remove + zero hang + re-insert, boot without Internet Card -&gt; hot-insert {@code eth0} carrier UP</li>
 * <li>Live LiberNT ({@code /tmp/} copy): running {@code usbxhci.sys} + {@code usbstor.sys} live USB Mass
 * Storage hot-insert enumeration + clean hot-remove with 0 BSOD and {@code jitFallbackSteps == 0}</li>
 * </ol>
 */
public class HardwareHotplugTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");
    private static final File REAL_LIBERNT_SVHD = new File("/root/mcmods/LiberNT.svhd");
    private static final int RAM_16M = 16 * 1024 * 1024;
    private static final int RAM_64M = 64 * 1024 * 1024;
    private static final int RAM_256M = 256 * 1024 * 1024;
    private static final int RAM_512M = 512 * 1024 * 1024;

    private static ItemOpticalDisc discItem;
    private static ItemLargeHdd largeHddItem;

    private File tempDir;
    private File snapshotDir;
    private File nvramDir;

    private boolean savedNativeAccel;
    private boolean savedNativeJit;
    private boolean savedUnlimited;
    private int savedMaxSliceMillis;
    private int savedMaxRamMiB;
    private boolean savedServerTickFlush;
    private String savedDefaultUefiEngine;
    private int savedUefiBootTimeoutSeconds;

    @BeforeClass
    public static void setUpClass() {
        discItem = new ItemOpticalDisc();
        largeHddItem = new ItemLargeHdd();
    }

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_hotplug_test")
            .toFile();
        snapshotDir = new File(new File(tempDir, "ocriscv"), "snapshots");
        nvramDir = new File(new File(tempDir, "ocriscv"), "uefi_vars");
        VmSnapshotStore.setSnapshotDirOverrideForTest(snapshotDir);
        UefiNvramStore.setNvramDirOverrideForTest(nvramDir);
        ItemOpticalDisc.setStorageRootOverrideForTest(tempDir);
        OpticalDiscArchive.setStorageRootOverride(tempDir);
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
        RiscVArchitecture.endAutosaveCooperativeYield();

        savedNativeAccel = OcRiscVConfig.enableNativeAccelerator;
        savedNativeJit = OcRiscVConfig.enableNativeJit;
        savedUnlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        savedMaxSliceMillis = OcRiscVConfig.maxSliceMillis;
        savedMaxRamMiB = OcRiscVConfig.maxRamMiB;
        savedServerTickFlush = RiscVArchitecture.isServerTickConsoleFlushActive();
        savedDefaultUefiEngine = OcRiscVConfig.defaultUefiEngine;
        savedUefiBootTimeoutSeconds = OcRiscVConfig.uefiBootTimeoutSeconds;

        RiscVArchitecture.setServerTickConsoleFlushActive(false);
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = 50;
        OcRiscVConfig.maxRamMiB = 512;
        OcRiscVConfig.defaultUefiEngine = OcRiscVConfig.UEFI_ENGINE_BUILTIN;
        OcRiscVConfig.uefiBootTimeoutSeconds = 0;
    }

    @After
    public void tearDown() {
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
        VmSnapshotStore.setSnapshotDirOverrideForTest(null);
        UefiNvramStore.setNvramDirOverrideForTest(null);
        ItemOpticalDisc.setStorageRootOverrideForTest(null);
        OpticalDiscArchive.setStorageRootOverride(null);
        RiscVArchitecture.endAutosaveCooperativeYield();
        RiscVArchitecture.setServerTickConsoleFlushActive(savedServerTickFlush);
        OcRiscVConfig.enableNativeAccelerator = savedNativeAccel;
        OcRiscVConfig.enableNativeJit = savedNativeJit;
        OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimited;
        OcRiscVConfig.maxSliceMillis = savedMaxSliceMillis;
        OcRiscVConfig.maxRamMiB = savedMaxRamMiB;
        OcRiscVConfig.defaultUefiEngine = savedDefaultUefiEngine;
        OcRiscVConfig.uefiBootTimeoutSeconds = savedUefiBootTimeoutSeconds;
        deleteDir(tempDir);
    }

    // -------------------------------------------------------------------------
    // 1. RAM Hot-Swap Safety While Running + RamMemory.resize() Write-Lock Safety
    // -------------------------------------------------------------------------

    @Test
    public void testRamHotSwapSafeWhileRunningAndResizeWhenStopped() throws Exception {
        // Part A: RamMemory.resize() works cleanly with write-lock (including native RAM if available).
        RamMemory standalone = new RamMemory(4 * 1024 * 1024);
        NativeExecutionSession nativeSession = null;
        try {
            if (NativeLoader.isAvailable()) {
                nativeSession = new NativeExecutionSession(RamMemory.RAM_BASE, 4L * 1024L * 1024L, 1);
                standalone.attachNativeSession(nativeSession);
                assertTrue(standalone.isNativeBacked());
            }
            standalone.write32(RamMemory.RAM_BASE, 0xCAFE_BABE);
            standalone.resize(8L * 1024L * 1024L);
            assertEquals(8L * 1024L * 1024L, standalone.getSizeBytes());
            standalone.write32(RamMemory.RAM_BASE + 7L * 1024L * 1024L, 0x1234_5678);
            assertEquals(0x1234_5678, standalone.read32(RamMemory.RAM_BASE + 7L * 1024L * 1024L));
        } finally {
            standalone.detachNativeHandle();
            if (nativeSession != null) {
                nativeSession.close();
            }
        }

        // Part B: Running VM (in linuxMode with native RAM active if available) MUST NOT resize live RAM!
        final long[] installedRam = new long[] { RAM_16M };
        HotplugSimEnv env = new HotplugSimEnv("vm-ram-hotplug-" + shortUuid(), buildMinimalLinuxImage());
        RiscVArchitecture arch = env.createDynamicRamArch(installedRam);
        try {
            // initialize() allocates cpu+RamMemory while initialized==false (before first runThreaded boot).
            assertTrue(arch.initialize());
            assertEquals(RAM_16M, arch.getCpu().getRam().getSizeBytes());

            // Before boot (initialized==false && linuxMode==false): recomputeMemory() IS allowed to resize RAM!
            installedRam[0] = 32L * 1024L * 1024L;
            assertTrue(arch.recomputeMemory(Collections.<ItemStack>emptyList()));
            assertEquals(
                "Pre-boot recomputeMemory must resize stopped RAM",
                32L * 1024L * 1024L,
                arch.getCpu().getRam().getSizeBytes());
            assertEquals("Pre-boot immediate resize must leave pendingMemoryBytes unset (-1)", -1L, arch.getPendingMemoryBytes());

            bootIntoLinux(arch, 20);
            assertTrue("VM must enter linuxMode", arch.isLinuxMode());
            long runningSize = arch.getCpu().getRam().getSizeBytes();
            assertEquals(32L * 1024L * 1024L, runningSize);

            // Step once so native RAM / execution session is live.
            stepOnce(arch);

            // Hot-insert more RAM while VM is running -> must NOT crash or resize live RAM!
            installedRam[0] = RAM_64M;
            assertTrue(arch.recomputeMemory(Collections.<ItemStack>emptyList()));
            assertEquals("Live RAM must remain unchanged while running", runningSize, arch.getCpu().getRam().getSizeBytes());
            assertEquals("Pending memory size must record hot-inserted RAM", RAM_64M, arch.getPendingMemoryBytes());

            // Hot-remove partial RAM (still >= minRamBytes) -> returns true, still no live resize!
            installedRam[0] = RAM_16M;
            assertTrue(arch.recomputeMemory(Collections.<ItemStack>emptyList()));
            assertEquals("Live RAM must remain unchanged on partial RAM removal", runningSize, arch.getCpu().getRam().getSizeBytes());
            assertEquals(RAM_16M, arch.getPendingMemoryBytes());

            // Hot-remove ALL RAM (< minRamBytes) -> returns false cleanly without crashing or resizing!
            installedRam[0] = 0L;
            assertFalse("Removing all RAM below minRamBytes must return false", arch.recomputeMemory(Collections.<ItemStack>emptyList()));
            assertEquals("Live RAM must still be intact until OC shuts VM down", runningSize, arch.getCpu().getRam().getSizeBytes());

            // Stepping once more must still not crash native memory!
            ExecutionResult res = stepOnce(arch);
            assertFalse("VM must not crash after RAM hot-swap", res instanceof ExecutionResult.Error);
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 2. Boot VirtIO-Blk HDD & RAID Hot-Remove -> IOERR + Lock Release + Re-Insert
    // -------------------------------------------------------------------------

    @Test
    public void testBootVirtioBlkHddAndRaidHotRemoveIoErrLockReleaseAndReinsert() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        String hddUuid = UUID.randomUUID().toString();
        String raidUuid = UUID.randomUUID().toString();
        File ocOpenComputersDir = new File(tempDir, "opencomputers");
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());

        // Pre-populate boot HDD and boot RAID .svhd files with recognizable sector 0 markers.
        File hddHostDir = new File(ocOpenComputersDir, hddUuid);
        assertTrue(hddHostDir.mkdirs());
        File hddSvhd = new File(disksDir, hddUuid + ".svhd");
        byte[] hddMarker = markerSector("BOOT_HDD_MARKER_01");
        try (SparseDiskBlockBackend b = new SparseDiskBlockBackend(hddSvhd, 4L * 1024L * 1024L, false)) {
            b.write(0L, hddMarker, 0, 512);
            b.flush();
        }

        File raidHostDir = new File(ocOpenComputersDir, raidUuid);
        assertTrue(raidHostDir.mkdirs());
        File raidSvhd = new File(disksDir, raidUuid + ".svhd");
        byte[] raidMarker = markerSector("BOOT_RAID_MARKER_02");
        try (SparseDiskBlockBackend b = new SparseDiskBlockBackend(raidSvhd, 12L * 1024L * 1024L, false)) {
            b.write(0L, raidMarker, 0, 512);
            b.flush();
        }

        // Put a minimal Linux kernel on a tiny read-only boot FS (won't become a VirtIO-Blk disk).
        HotplugSimEnv env = new HotplugSimEnv("vm-boot-blk-" + shortUuid(), linuxBootMagic());
        env.addFilesystem("fs-boot-kernel", new MinimalKernelRoFs(buildMinimalLinuxImage()), "boot-kernel");
        env.addHostFilesystem(hddUuid, hddHostDir, 4L * 1024L * 1024L, "boot-hdd");
        MockRaidHost raidHost = new MockRaidHost(raidUuid, raidHostDir, 12L * 1024L * 1024L, "boot-raid");
        env.addGenericComponent(raidUuid, "filesystem", raidHost);

        RiscVArchitecture arch = env.createArch(RAM_16M);
        assertTrue(arch.initialize());
        try {
            bootIntoLinux(arch, 30);
            assertTrue(arch.isLinuxMode());
            assertEquals("Expected 2 boot VirtIO-Blk devices (HDD + RAID)", 2, arch.getVirtioBlockCount());
            assertTrue(
                "Boot HDD must be marked in-use by running VM",
                RiscVArchitecture.isDiskInUseByRunningVm(hddUuid, hddSvhd));
            assertTrue(
                "Boot RAID must be marked in-use by running VM",
                RiscVArchitecture.isDiskInUseByRunningVm(raidUuid, raidSvhd));

            VirtioBlockDevice blk0 = arch.getVirtioBlock(0);
            VirtioBlockDevice blk1 = arch.getVirtioBlock(1);
            assertNotNull(blk0);
            assertNotNull(blk1);
            assertFalse(blk0.isDetached());
            assertFalse(blk1.isDetached());

            // Also verify synthetic null-componentAddr backend would NEVER be detached:
            // check configGeneration before detach on blk0 and blk1.
            int gen0Before = blk0.read32(VirtioBlockDevice.REG_CONFIG_GENERATION);
            int gen1Before = blk1.read32(VirtioBlockDevice.REG_CONFIG_GENERATION);

            // 1) Hot-remove Boot HDD AND pull 1 member disk out of Boot RAID (degrading RAID while component visible!)
            env.removeComponent(hddUuid);
            raidHost.pullMemberDisk(2);
            arch.syncScsiStorageOnServerThread(true);

            assertTrue("Boot HDD slot 0 must be detached", blk0.isDetached());
            assertNull("Boot HDD slot 0 backend must be null", blk0.getBackend());
            assertTrue("Boot RAID slot 1 must be detached on member disk pull", blk1.isDetached());
            assertNull("Boot RAID slot 1 backend must be null", blk1.getBackend());

            // Config space must report 0 sectors, configGeneration bumped, and INT_CONFIG (bit 1) set!
            assertEquals(0, blk0.read32(VirtioBlockDevice.REG_CONFIG_BASE));
            assertEquals(0, blk0.read32(VirtioBlockDevice.REG_CONFIG_BASE + 4L));
            assertEquals(gen0Before + 1, blk0.read32(VirtioBlockDevice.REG_CONFIG_GENERATION));
            assertTrue("INT_CONFIG must be raised on blk0", (blk0.getInterruptStatus() & 2) != 0);
            assertEquals(0, blk1.read32(VirtioBlockDevice.REG_CONFIG_BASE));
            assertEquals(gen1Before + 1, blk1.read32(VirtioBlockDevice.REG_CONFIG_GENERATION));
            assertTrue("INT_CONFIG must be raised on blk1", (blk1.getInterruptStatus() & 2) != 0);

            // Locks MUST be released immediately so Data Eraser / Data Downloader can use the removed disks!
            assertFalse(
                "Boot HDD must no longer be locked as in-use after hot-remove",
                RiscVArchitecture.isDiskInUseByRunningVm(hddUuid, hddSvhd));
            assertFalse(
                "Boot RAID must no longer be locked as in-use after member disk pull",
                RiscVArchitecture.isDiskInUseByRunningVm(raidUuid, raidSvhd));

            // Submitting READ, WRITE, and FLUSH requests to detached VirtioBlockDevice MUST drain with IOERR (1)!
            RamMemory ram = arch.getCpu().getRam();
            initVirtioBlkQueue(ram, blk0, 0x8020_0000L);
            assertEquals(
                "Detached READ must return VIRTIO_BLK_S_IOERR (1)",
                VirtioBlockDevice.VIRTIO_BLK_S_IOERR,
                submitVirtioBlkReq(ram, blk0, 0x8020_0000L, 0, VirtioBlockDevice.VIRTIO_BLK_T_IN, 0L));
            assertEquals(
                "Detached WRITE must return VIRTIO_BLK_S_IOERR (1)",
                VirtioBlockDevice.VIRTIO_BLK_S_IOERR,
                submitVirtioBlkReq(ram, blk0, 0x8020_0000L, 1, VirtioBlockDevice.VIRTIO_BLK_T_OUT, 0L));
            assertEquals(
                "Detached FLUSH must return VIRTIO_BLK_S_IOERR (1)",
                VirtioBlockDevice.VIRTIO_BLK_S_IOERR,
                submitVirtioBlkReq(ram, blk0, 0x8020_0000L, 2, VirtioBlockDevice.VIRTIO_BLK_T_FLUSH, 0L));

            // 2) Re-insert the same HDD and restore the RAID's 3rd disk -> BOTH must immediately hot-attach on SCSI!
            env.addHostFilesystem(hddUuid, hddHostDir, 4L * 1024L * 1024L, "boot-hdd");
            raidHost.restoreAllMemberDisks();
            arch.syncScsiStorageOnServerThread(true);

            VirtioScsiDevice scsi = arch.getVirtioScsi();
            assertNotNull(scsi);
            VirtioScsiDevice.TargetState reattachedHdd = findScsiTargetWithMarker(scsi, hddMarker);
            VirtioScsiDevice.TargetState reattachedRaid = findScsiTargetWithMarker(scsi, raidMarker);
            assertNotNull("Re-inserted boot HDD must immediately hot-attach on VirtIO-SCSI", reattachedHdd);
            assertNotNull("Re-inserted boot RAID must immediately hot-attach on VirtIO-SCSI", reattachedRaid);
            assertTrue(RiscVArchitecture.isDiskInUseByRunningVm(hddUuid, hddSvhd));
            assertTrue(RiscVArchitecture.isDiskInUseByRunningVm(raidUuid, raidSvhd));
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 3. Brand-New Empty Vanilla OC HDD + Large HDD + Read-Only .svhd Hot-Insert
    // -------------------------------------------------------------------------

    @Test
    public void testBrandNewEmptyVanillaAndLargeHddAndReadOnlySvhdHotInsert() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        HotplugSimEnv env = new HotplugSimEnv("vm-empty-hdd-" + shortUuid(), buildMinimalLinuxImage());
        RiscVArchitecture arch = env.createArch(RAM_16M);
        assertTrue(arch.initialize());
        try {
            bootIntoLinux(arch, 20);
            assertTrue(arch.isLinuxMode());
            VirtioScsiDevice scsi = arch.getVirtioScsi();
            assertNotNull(scsi);

            File ocDir = new File(tempDir, "opencomputers");
            File disksDir = new File(new File(tempDir, "ocriscv"), "disks");

            // A) Brand-new empty vanilla OC Tier 1 HDD (1 MiB): NEITHER opencomputers/<uuid> NOR .svhd exists yet!
            String vanillaUuid = UUID.randomUUID().toString();
            File vanillaHostDir = new File(ocDir, vanillaUuid);
            File vanillaSvhd = new File(disksDir, vanillaUuid + ".svhd");
            assertFalse(vanillaHostDir.exists());
            assertFalse(vanillaSvhd.exists());
            env.addHostFilesystem(vanillaUuid, vanillaHostDir, 1024L * 1024L, "vanilla-t1");

            // B) Brand-new empty Large HDD (4 GiB): NEITHER opencomputers/<uuid> NOR .svhd exists yet!
            String largeUuid = UUID.randomUUID().toString();
            File largeHostDir = new File(ocDir, largeUuid);
            File largeSvhd = new File(disksDir, largeUuid + ".svhd");
            assertFalse(largeHostDir.exists());
            assertFalse(largeSvhd.exists());
            env.addHostFilesystem(largeUuid, largeHostDir, HddTier.GB_4.getCapacityBytes(), "large-4g");

            // C) Locked / read-only existing .svhd HDD (2 MiB) with pre-written marker sector!
            String roUuid = UUID.randomUUID().toString();
            File roHostDir = new File(ocDir, roUuid);
            assertTrue(roHostDir.mkdirs());
            File roSvhd = new File(disksDir, roUuid + ".svhd");
            byte[] roMarker = markerSector("READONLY_SVHD_OK");
            try (SparseDiskBlockBackend init = new SparseDiskBlockBackend(roSvhd, 2L * 1024L * 1024L, false)) {
                init.write(0L, roMarker, 0, 512);
                init.flush();
            }
            env.addHostFilesystem(roUuid, roHostDir, 2L * 1024L * 1024L, "locked-hdd", true);

            arch.syncScsiStorageOnServerThread(true);
            assertTrue("Brand-new vanilla HDD must create .svhd", vanillaSvhd.isFile());
            assertTrue("Brand-new Large HDD must create .svhd", largeSvhd.isFile());

            int attachedCount = 0;
            boolean sawVanilla = false;
            boolean sawLarge = false;
            boolean sawRo = false;
            for (int t = VirtioScsiDevice.HDD_TARGET_START; t <= VirtioScsiDevice.HDD_TARGET_END; t++) {
                VirtioScsiDevice.TargetState ts = scsi.getTarget(t);
                if (ts == null || ts.getBackend() == null) {
                    continue;
                }
                attachedCount++;
                long sz = ts.getBackend().getSizeBytes();
                if (sz == 1024L * 1024L && !ts.getBackend().isReadOnly()) {
                    sawVanilla = true;
                } else if (sz == HddTier.GB_4.getCapacityBytes() && !ts.getBackend().isReadOnly()) {
                    sawLarge = true;
                } else if (sz == 2L * 1024L * 1024L && ts.getBackend().isReadOnly()) {
                    byte[] check = new byte[512];
                    ts.getBackend().read(0L, check, 0, 512);
                    assertArrayEquals(roMarker, check);
                    boolean writeRejected = false;
                    try {
                        ts.getBackend().write(0L, new byte[512], 0, 512);
                    } catch (IOException expected) {
                        writeRejected = true;
                    }
                    assertTrue("Read-only .svhd must reject writes", writeRejected);
                    sawRo = true;
                }
            }
            assertEquals("All 3 hot-inserted HDDs must attach on VirtIO-SCSI", 3, attachedCount);
            assertTrue("Brand-new vanilla 1 MiB HDD must attach", sawVanilla);
            assertTrue("Brand-new 4 GiB Large HDD must attach", sawLarge);
            assertTrue("Read-only existing .svhd HDD must attach read-only", sawRo);

            // Hot-remove all 3 -> verify clean detach and lock release.
            env.removeComponent(vanillaUuid);
            env.removeComponent(largeUuid);
            env.removeComponent(roUuid);
            arch.syncScsiStorageOnServerThread(true);
            for (int t = VirtioScsiDevice.HDD_TARGET_START; t <= VirtioScsiDevice.HDD_TARGET_END; t++) {
                assertNull("Target " + t + " must be detached", scsi.getTarget(t));
            }
            assertFalse(RiscVArchitecture.isDiskInUseByRunningVm(vanillaUuid, vanillaSvhd));
            assertFalse(RiscVArchitecture.isDiskInUseByRunningVm(largeUuid, largeSvhd));
            assertFalse(RiscVArchitecture.isDiskInUseByRunningVm(roUuid, roSvhd));
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 4. Internet Card Boot-Without -> Hot-Insert -> Hot-Remove
    // -------------------------------------------------------------------------

    @Test
    public void testInternetCardBootWithoutThenHotInsertThenHotRemove() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        HotplugSimEnv env = new HotplugSimEnv("vm-net-hotplug-" + shortUuid(), buildMinimalLinuxImage());
        RiscVArchitecture arch = env.createArch(RAM_16M);
        assertTrue(arch.initialize());
        try {
            bootIntoLinux(arch, 20);
            assertTrue(arch.isLinuxMode());

            // Booted WITHOUT Internet Card: VirtioNetDevice is registered, but link is DOWN & NAT inactive!
            VirtioNetDevice net = arch.getVirtioNet();
            assertNotNull("VirtioNetDevice must always be registered for hot-plug", net);
            assertFalse("isVirtioNetAttached must be false without Internet Card", arch.isVirtioNetAttached());
            assertFalse("Link must start DOWN without Internet Card", net.isLinkUp());
            UserModeNetStack stack = (UserModeNetStack) net.getBackend();
            assertNotNull(stack);
            assertFalse("NAT stack must start inactive without Internet Card", stack.isExternalAccessActive());

            int genBefore = net.read32(VirtioNetDevice.REG_CONFIG_GENERATION);
            int probesBeforeWorker = env.internetProbeCount.get();

            // Hot-insert Internet Card + push component_added signal.
            env.addInternetCard("internet-1", true, true);
            env.pushSignal("component_added", "internet-1", "internet");

            // Stepping the worker thread (drainLinuxSignals) MUST NOT probe OC Internet callbacks!
            stepOnce(arch);
            assertEquals(
                "Worker thread drainLinuxSignals MUST NOT probe OC Internet callbacks",
                probesBeforeWorker,
                env.internetProbeCount.get());

            // Server-thread sync reconciles the EXACT shared OcInternetAccessPolicy!
            arch.syncScsiStorageOnServerThread(false);
            assertTrue(
                "Server thread must probe OC Internet Card callbacks",
                env.internetProbeCount.get() > probesBeforeWorker);
            assertTrue("isVirtioNetAttached must become true after hot-insert", arch.isVirtioNetAttached());
            assertTrue("VirtIO-Net link must flip UP after hot-insert", net.isLinkUp());
            assertTrue("NAT stack must become active after hot-insert", stack.isExternalAccessActive());
            assertTrue(
                "configGeneration must increment on link UP",
                net.read32(VirtioNetDevice.REG_CONFIG_GENERATION) > genBefore);
            assertTrue(
                "VirtIO-Net INT_CONFIG (bit 1) must be raised on link UP",
                (net.read32(VirtioNetDevice.REG_INTERRUPT_STATUS) & 2) != 0);

            // Acknowledge interrupt, then hot-remove Internet Card!
            net.write32(VirtioNetDevice.REG_INTERRUPT_ACK, 3);
            int genUp = net.read32(VirtioNetDevice.REG_CONFIG_GENERATION);
            env.removeComponent("internet-1");
            env.pushSignal("component_removed", "internet-1", "internet");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);

            assertFalse("isVirtioNetAttached must become false after hot-remove", arch.isVirtioNetAttached());
            assertFalse("VirtIO-Net link must flip DOWN after hot-remove", net.isLinkUp());
            assertFalse("NAT stack must be deactivated on hot-remove", stack.isExternalAccessActive());
            assertTrue(
                "configGeneration must increment on link DOWN",
                net.read32(VirtioNetDevice.REG_CONFIG_GENERATION) > genUp);
            assertTrue(
                "VirtIO-Net INT_CONFIG (bit 1) must be raised on link DOWN",
                (net.read32(VirtioNetDevice.REG_INTERRUPT_STATUS) & 2) != 0);
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 5. OC World Bridge (oc_bridge) & Graphics Accelerator (riscv_gpu) Hot-Plug
    // -------------------------------------------------------------------------

    @Test
    public void testOcBridgeAndGfxAccelBootWithoutThenHotInsertThenHotRemove() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        screenT4.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_AUTO);
        screenT4.getBuffer().setResolution(320, 240);

        HotplugSimEnv env = new HotplugSimEnv("vm-periph-hotplug-" + shortUuid(), buildMinimalLinuxImage());
        env.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
        env.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);

        RiscVArchitecture arch = env.createArch(RAM_16M);
        assertTrue(arch.initialize());
        try {
            bootIntoLinux(arch, 20);
            assertTrue(arch.isLinuxMode());

            // Booted WITHOUT oc_bridge & WITHOUT riscv_gpu:
            assertFalse(arch.hasOcBridge());
            assertNull(arch.getVirtioOcBridge());
            assertFalse(arch.hasGraphicsAccelerator());
            assertNull(arch.getGfxAccel());
            assertNull(arch.getVirtioGfxChannel());
            assertFalse(screenT4.isTurboStreamingEnabled());

            VirtioOcBridgeDevice bridge = arch.getRegisteredVirtioOcBridge();
            GfxAccelDevice gfx = arch.getRegisteredGfxAccel();
            VirtioGfxChannelDevice gfxChan = arch.getRegisteredVirtioGfxChannel();
            assertNotNull("VirtioOcBridgeDevice must be registered at boot for hot-plug", bridge);
            assertNotNull("GfxAccelDevice must be registered at boot for hot-plug", gfx);
            assertNotNull("VirtioGfxChannelDevice must be registered at boot for hot-plug", gfxChan);
            assertFalse(bridge.isPortAvailable());
            assertFalse(gfxChan.isPortAvailable());
            assertFalse(gfx.isHardwareEnabled());
            assertEquals("Disabled GfxAccelDevice must return 0 for REG_MAGIC", 0, gfx.read32(GfxAccelDevice.REG_MAGIC));

            // Initialize multiport VirtIO-Console queues on BOTH bridge and gfxChan and send CTRL_DEVICE_READY.
            RamMemory ram = arch.getCpu().getRam();
            MultiportHarness brH = new MultiportHarness(ram, bridge, 0x8030_0000L);
            MultiportHarness gfH = new MultiportHarness(ram, gfxChan, 0x8038_0000L);
            brH.sendCtrl(0, 0, 1); // VIRTIO_CONSOLE_DEVICE_READY = 1
            gfH.sendCtrl(0, 0, 1);
            assertEquals(
                "Bridge MUST NOT emit DEVICE_ADD while oc_bridge card is absent",
                0,
                brH.drainCtrlEvents().size());
            assertEquals(
                "GfxChannel MUST NOT emit DEVICE_ADD while riscv_gpu card is absent",
                0,
                gfH.drainCtrlEvents().size());

            // Hot-insert BOTH oc_bridge AND riscv_gpu cards!
            OcBridgeEnvironment bridgeEnv = new OcBridgeEnvironment(null);
            GraphicsAcceleratorEnvironment gfxEnv = new GraphicsAcceleratorEnvironment(null);
            env.addGenericComponent("oc-bridge-1", OcBridgeEnvironment.COMPONENT_NAME, bridgeEnv);
            env.addGenericComponent("gfx-accel-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME, gfxEnv);
            env.pushSignal("component_added", "oc-bridge-1", OcBridgeEnvironment.COMPONENT_NAME);
            env.pushSignal("component_added", "gfx-accel-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME);
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);

            assertTrue("hasOcBridge must flip true on hot-insert", arch.hasOcBridge());
            assertTrue("hasGraphicsAccelerator must flip true on hot-insert", arch.hasGraphicsAccelerator());
            assertTrue("bridge.isPortAvailable must be true", bridge.isPortAvailable());
            assertTrue("gfxChan.isPortAvailable must be true", gfxChan.isPortAvailable());
            assertTrue("gfx.isHardwareEnabled must be true", gfx.isHardwareEnabled());
            assertEquals(
                "Enabled GfxAccelDevice must return MAGIC_OCG1",
                GfxAccelDevice.MAGIC_OCG1,
                gfx.read32(GfxAccelDevice.REG_MAGIC));
            assertTrue("T4 Turbo streaming must activate on riscv_gpu hot-insert", screenT4.isTurboStreamingEnabled());

            // Verify BOTH channels emitted CTRL_DEVICE_ADD (event=1)!
            List<int[]> brAddEvs = brH.drainCtrlEvents();
            List<int[]> gfAddEvs = gfH.drainCtrlEvents();
            assertTrue("Bridge must emit CTRL_DEVICE_ADD", hasCtrlEvent(brAddEvs, 1));
            assertTrue("GfxChannel must emit CTRL_DEVICE_ADD", hasCtrlEvent(gfAddEvs, 1));

            // Guest responds CTRL_PORT_READY (event=3, value=1) -> devices emit PORT_NAME (7) + PORT_OPEN(1) (6)!
            brH.sendCtrl(0, 3, 1);
            gfH.sendCtrl(0, 3, 1);
            List<int[]> brReadyEvs = brH.drainCtrlEvents();
            List<int[]> gfReadyEvs = gfH.drainCtrlEvents();
            assertTrue("Bridge must emit PORT_NAME", hasCtrlEvent(brReadyEvs, 7));
            assertTrue("Bridge must emit PORT_OPEN(1)", hasCtrlEvent(brReadyEvs, 6, 1));
            assertTrue("GfxChannel must emit PORT_NAME", hasCtrlEvent(gfReadyEvs, 7));
            assertTrue("GfxChannel must emit PORT_OPEN(1)", hasCtrlEvent(gfReadyEvs, 6, 1));
            assertTrue(bridge.isPortReady());
            assertTrue(bridge.isHostPortOpen());
            assertTrue(gfxChan.isPortReady());

            // Guest opens bridge port (PORT_OPEN=1) -> OcBridgeEnvironment reports connected!
            brH.sendCtrl(0, 6, 1);
            assertEquals(Boolean.TRUE, bridgeEnv.isConnected(null, null)[0]);

            // Hot-remove BOTH oc_bridge AND riscv_gpu cards!
            env.removeComponent("oc-bridge-1");
            env.removeComponent("gfx-accel-1");
            env.pushSignal("component_removed", "oc-bridge-1", OcBridgeEnvironment.COMPONENT_NAME);
            env.pushSignal("component_removed", "gfx-accel-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME);
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);

            assertFalse("hasOcBridge must flip false on hot-remove", arch.hasOcBridge());
            assertFalse("hasGraphicsAccelerator must flip false on hot-remove", arch.hasGraphicsAccelerator());
            assertFalse(bridge.isPortAvailable());
            assertFalse(bridge.isGuestPortOpen());
            assertEquals(Boolean.FALSE, bridgeEnv.isConnected(null, null)[0]);
            assertFalse(gfx.isHardwareEnabled());
            assertEquals(0, gfx.read32(GfxAccelDevice.REG_MAGIC));
            assertFalse("T4 Turbo streaming must deactivate on riscv_gpu hot-remove", screenT4.isTurboStreamingEnabled());

            List<int[]> brRemEvs = brH.drainCtrlEvents();
            List<int[]> gfRemEvs = gfH.drainCtrlEvents();
            assertTrue("Bridge must emit PORT_OPEN(0) on hot-remove", hasCtrlEvent(brRemEvs, 6, 0));
            assertTrue("Bridge must emit DEVICE_REMOVE (2) on hot-remove", hasCtrlEvent(brRemEvs, 2));
            assertTrue("GfxChannel must emit PORT_OPEN(0) on hot-remove", hasCtrlEvent(gfRemEvs, 6, 0));
            assertTrue("GfxChannel must emit DEVICE_REMOVE (2) on hot-remove", hasCtrlEvent(gfRemEvs, 2));
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 6. Classic OC Screen A->B Swap/Unbind & T4 Server-Thread Disconnect Blanking
    // -------------------------------------------------------------------------

    @Test
    public void testClassicScreenSwapAndUnbindAndT4ServerThreadDisconnectBlanking() throws Exception {
        // Part A: Classic OcConsoleBridge Screen A -> Screen B hot-swap + screen disconnect unbind.
        OcConsoleBridge bridge = new OcConsoleBridge(80, 25);
        final List<String> boundScreens = new ArrayList<String>();
        Machine mockGpuMachine = (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("invoke".equals(method.getName()) && args != null && args.length >= 2) {
                        String cb = String.valueOf(args[1]);
                        Object[] cbArgs = (args.length >= 3 && args[2] instanceof Object[]) ? (Object[]) args[2]
                            : new Object[0];
                        if ("bind".equals(cb) && cbArgs.length >= 1) {
                            boundScreens.add(String.valueOf(cbArgs[0]));
                            return new Object[] { Boolean.TRUE };
                        }
                        if ("getScreen".equals(cb)) {
                            return new Object[] {
                                boundScreens.isEmpty() ? null : boundScreens.get(boundScreens.size() - 1) };
                        }
                        if ("maxResolution".equals(cb) || "getResolution".equals(cb)) {
                            return new Object[] { Integer.valueOf(80), Integer.valueOf(25) };
                        }
                        if ("maxDepth".equals(cb) || "getDepth".equals(cb)) {
                            return new Object[] { Integer.valueOf(4) };
                        }
                    }
                    return defaultReturn(method.getReturnType());
                }
            });

        bridge.feedOutput("Hello Screen A\n");
        bridge.flushToGpu(mockGpuMachine, "gpu-1", "screen-A");
        assertTrue("GPU must bind to Screen A", bridge.isGpuBound());
        assertEquals("screen-A", bridge.getBoundScreenAddress());
        assertEquals(Arrays.asList("screen-A"), boundScreens);

        // Swap classic Screen A -> Screen B while keeping the same GPU!
        bridge.feedOutput("Hello Screen B\n");
        bridge.flushToGpu(mockGpuMachine, "gpu-1", "screen-B");
        assertTrue("GPU must stay bound after Screen A -> Screen B swap", bridge.isGpuBound());
        assertEquals("screen-B", bridge.getBoundScreenAddress());
        assertEquals("GPU MUST rebind when screenAddr changes from A to B", Arrays.asList("screen-A", "screen-B"), boundScreens);

        // Disconnect Screen B -> unbindDisplay() clears binding cleanly!
        bridge.unbindDisplay();
        assertFalse("unbindDisplay must clear gpuBound", bridge.isGpuBound());
        assertNull("unbindDisplay must clear boundScreenAddr", bridge.getBoundScreenAddress());

        // Part B: T4 Screen disconnect must NEVER mutate TE on worker thread; server thread blanks + releases keys!
        OcRiscVConfig.enableNativeAccelerator = false;
        TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        screenT4.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_PIXEL);
        screenT4.getBuffer().setResolution(320, 240);
        GraphicsAcceleratorEnvironment gfxEnv = new GraphicsAcceleratorEnvironment(null);

        HotplugSimEnv env = new HotplugSimEnv("vm-t4-hotplug-" + shortUuid(), buildMinimalLinuxImage());
        env.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
        env.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);
        env.addGenericComponent("gfx-accel-1", GraphicsAcceleratorEnvironment.COMPONENT_NAME, gfxEnv);

        RiscVArchitecture arch = env.createArch(RAM_16M);
        assertTrue(arch.initialize());
        try {
            bootIntoLinux(arch, 20);
            arch.syncT4DisplayOnServerThread();
            assertNotNull("T4 input listener must be bound while connected", screenT4.getInputListener());
            assertTrue("T4 turbo must be active with riscv_gpu", screenT4.isTurboStreamingEnabled());

            // Paint bright blue pixels onto T4 buffer and hold down a key on VirtioInputDevice.
            screenT4.getBuffer().clear(0x0033CC);
            assertTrue("T4 buffer must have non-black pixels before disconnect", countNonBlackPixels(screenT4.getBuffer()) > 1000);
            VirtioInputDevice kbd = arch.getVirtioInput();
            assertNotNull(kbd);
            kbd.pushKey(30, true); // KEY_A held down
            assertTrue(kbd.isKeyPressed(30));

            // Enable real server-tick decoupling (matching production Minecraft):
            // worker thread MUST NOT mutate TileEntityScreenT4 directly on component_removed!
            RiscVArchitecture.setServerTickConsoleFlushActive(true);
            try {
                env.removeComponent("screen-t4-1");
                env.pushSignal("component_removed", "screen-t4-1", TileEntityScreenT4.COMPONENT_NAME);
                arch.runThreaded(false);
                assertNotNull(
                    "Worker thread MUST NOT clear TileEntityScreenT4.inputListener directly",
                    screenT4.getInputListener());
                assertTrue(
                    "Worker thread MUST NOT blank TileEntityScreenT4 buffer directly",
                    countNonBlackPixels(screenT4.getBuffer()) > 1000);
            } finally {
                RiscVArchitecture.setServerTickConsoleFlushActive(false);
            }

            // Now run MC server-thread T4 display sync -> MUST blank buffer, clear listener/turbo, release held keys!
            arch.syncT4DisplayOnServerThread();
            assertNull("Server thread must clear T4 inputListener on disconnect", screenT4.getInputListener());
            assertFalse("Server thread must disable T4 turbo on disconnect", screenT4.isTurboStreamingEnabled());
            assertEquals("Server thread must blank disconnected T4 buffer to 0x000000", 0, countNonBlackPixels(screenT4.getBuffer()));
            assertFalse("Held VirtIO keyboard keys must be released on T4 disconnect", kbd.isKeyPressed(30));

            // Re-connect T4 screen -> server thread re-binds input listener cleanly!
            env.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);
            env.pushSignal("component_added", "screen-t4-1", TileEntityScreenT4.COMPONENT_NAME);
            stepOnce(arch);
            arch.syncT4DisplayOnServerThread();
            assertNotNull("Re-connecting T4 screen must restore inputListener", screenT4.getInputListener());
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 7. Optical Burner Mid-Burn Hot-Disconnect Cleanup
    // -------------------------------------------------------------------------

    @Test
    public void testOpticalBurnerHotDisconnectMidBurn() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = false;
        TileEntityOpticalBurner burner = new TileEntityOpticalBurner();
        double[] energy = new double[] { 4000.0D };
        injectBurnerConnector(burner, energy);

        ItemStack dvdrw = ItemOpticalDisc.createDisc(discItem, ItemOpticalDisc.META_DVDRW);
        burner.setInventorySlotContents(0, dvdrw);

        HotplugSimEnv env = new HotplugSimEnv("vm-burner-hotplug-" + shortUuid(), buildMinimalLinuxImage());
        env.addGenericComponent("burner-1", "optical_burner", burner);

        RiscVArchitecture arch = env.createArch(RAM_16M);
        assertTrue(arch.initialize());
        try {
            bootIntoLinux(arch, 20);
            arch.syncScsiStorageOnServerThread(true);
            VirtioScsiDevice scsi = arch.getVirtioScsi();
            assertNotNull(scsi);
            VirtioScsiDevice.TargetState ts = scsi.getTarget(0);
            assertNotNull("Burner must attach on SCSI target 0", ts);
            OpticalScsiMediaBackend opt = ts.getOpticalBackend();
            assertNotNull("Burner target 0 must have OpticalScsiMediaBackend", opt);

            // Simulate active mid-burn write (writes sector 0 + marks scsiBurnActive = true!).
            byte[] isoSector = new byte[2048];
            Arrays.fill(isoSector, (byte) 0x55);
            opt.write(0L, isoSector, 0, 2048);
            burner.setScsiBurnActive(true);
            assertTrue("Burner must report scsiBurnActive=true mid-burn", burner.isScsiBurnActive());

            // Simulate cable cut / hot-disconnect of optical_burner mid-burn!
            env.removeComponent("burner-1");
            env.pushSignal("component_removed", "burner-1", "optical_burner");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(true);

            assertNull("Optical burner target 0 must detach on disconnect", scsi.getTarget(0));
            assertFalse(
                "TileEntityOpticalBurner.isScsiBurnActive() MUST be cleared on mid-burn disconnect",
                burner.isScsiBurnActive());
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 8. XhciUsbPciDevice USB Mass Storage BOT Full I/O + Zero-Duplicate Guard
    // -------------------------------------------------------------------------

    @Test
    public void testXhciUsbMassStorageBotFullIoAndZeroDuplicateGuard() throws Exception {
        // Part A: Pure xHCI + UsbMassStorageDevice BOT protocol test (Port 3 Audio reserved, Ports 4..11 BOT).
        File svhd = new File(tempDir, "usb_bot_test.svhd");
        SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd, 4L * 1024L * 1024L, false);
        try {
            XhciBotHarness h = new XhciBotHarness();
            h.initAndStartController();
            h.drainAllEvents();

            // Port 3 MUST be reserved empty for v0.22.0 UAC 1.0 Audio!
            assertNull("Port 3 must remain empty (reserved for Audio)", h.xhci.getPortDevice(XhciUsbPciDevice.PORT_AUDIO_RESERVED));
            assertEquals(0, h.readPortSc(XhciUsbPciDevice.PORT_AUDIO_RESERVED) & XhciUsbPciDevice.PORTSC_CCS);
            assertEquals(XhciUsbPciDevice.STORAGE_PORT_START, h.xhci.findFreeStoragePort());

            // Hot-attach USB Mass Storage BOT device on Port 4!
            UsbMassStorageDevice usbDisk = new UsbMassStorageDevice(
                VirtioScsiDevice.TargetKind.HDD,
                disk,
                "OC USB HDD      ",
                "usb-test",
                "a1b2c3d4-e5f6-7890-abcd-ef1234567890");
            assertTrue(h.xhci.attachPortDevice(XhciUsbPciDevice.STORAGE_PORT_START, usbDisk, true));
            int psc = h.readPortSc(XhciUsbPciDevice.STORAGE_PORT_START);
            assertTrue("PORTSC_CCS must be set on attach", (psc & XhciUsbPciDevice.PORTSC_CCS) != 0);
            assertTrue("PORTSC_CSC must be set on attach", (psc & XhciUsbPciDevice.PORTSC_CSC) != 0);
            assertEquals(
                "USB Mass Storage must attach at High-Speed",
                XhciUsbPciDevice.SPEED_HIGH,
                (psc >>> XhciUsbPciDevice.PORTSC_SPEED_SHIFT) & 0xF);

            long[] pscEv = h.popEvent();
            assertNotNull("Attach must emit EVT_PORT_STATUS_CHANGE", pscEv);
            assertEquals(XhciUsbPciDevice.EVT_PORT_STATUS_CHANGE, ((int) pscEv[2] >>> 10) & 0x3F);
            assertEquals(XhciUsbPciDevice.STORAGE_PORT_START, ((int) (pscEv[0] >>> 24)) & 0xFF);
            h.ackInterruptAndUpdateErdp();

            // Enumerate Port 4: Port Reset -> Enable Slot -> Address Device -> EP0 -> Configure Bulk OUT/IN!
            int slotId = h.enumerateStoragePort(XhciUsbPciDevice.STORAGE_PORT_START);

            // EP0 GET_DESCRIPTOR(DEVICE) -> verify VID/PID + USB 2.00 + Class 0x00 (interface-defined)
            byte[] devDesc = h.ep0In(slotId, 0x80, 0x06, 0x0100, 0, 18);
            assertEquals(18, devDesc.length);
            assertEquals(18, devDesc[0] & 0xFF);
            assertEquals(1, devDesc[1] & 0xFF);

            // EP0 GET_DESCRIPTOR(CONFIGURATION) -> verify Interface Class=0x08, SubClass=0x06, Protocol=0x50
            byte[] cfgDesc = h.ep0In(slotId, 0x80, 0x06, 0x0200, 0, 32);
            assertEquals(32, cfgDesc.length);
            assertEquals(0x08, cfgDesc[14] & 0xFF); // bInterfaceClass = Mass Storage
            assertEquals(0x06, cfgDesc[15] & 0xFF); // bInterfaceSubClass = SCSI Transparent
            assertEquals(0x50, cfgDesc[16] & 0xFF); // bInterfaceProtocol = Bulk-Only Transport

            // EP0 BOT GET_MAX_LUN (0xA1, 0xFE) -> 0 (1 LUN)
            byte[] maxLun = h.ep0In(slotId, 0xA1, 0xFE, 0, 0, 1);
            assertEquals(1, maxLun.length);
            assertEquals(0, maxLun[0] & 0xFF);

            // BOT: INQUIRY (0x12)
            BotResult inq = h.botCommand(slotId, 1, new byte[] { 0x12, 0, 0, 0, 36, 0 }, true, 36, null);
            assertEquals(0, inq.cswStatus);
            assertEquals(0x00, inq.dataIn[0] & 0x1F); // Direct-access block device
            assertEquals("OC-RISCV", new String(inq.dataIn, 8, 8, StandardCharsets.US_ASCII));

            // BOT: TEST_UNIT_READY (clears initial Unit Attention, then succeeds)
            BotResult tur1 = h.botCommand(slotId, 2, new byte[] { 0x00, 0, 0, 0, 0, 0 }, true, 0, null);
            if (tur1.cswStatus != 0) {
                BotResult rs = h.botCommand(slotId, 3, new byte[] { 0x03, 0, 0, 0, 18, 0 }, true, 18, null);
                assertEquals(0, rs.cswStatus);
                assertEquals(VirtioScsiDevice.SENSE_UNIT_ATTENTION, rs.dataIn[2] & 0x0F);
            }
            BotResult tur2 = h.botCommand(slotId, 4, new byte[] { 0x00, 0, 0, 0, 0, 0 }, true, 0, null);
            assertEquals(0, tur2.cswStatus);

            // BOT: READ_CAPACITY_10 (0x25) -> 4 MiB / 512 = 8192 sectors -> lastLba = 8191
            BotResult cap10 = h.botCommand(slotId, 5, new byte[] { 0x25, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, true, 8, null);
            assertEquals(0, cap10.cswStatus);
            ByteBuffer capBb = ByteBuffer.wrap(cap10.dataIn).order(ByteOrder.BIG_ENDIAN);
            assertEquals(8191, capBb.getInt(0));
            assertEquals(512, capBb.getInt(4));

            // BOT: WRITE_10 (4 sectors = 2048 bytes at LBA 10) + SYNCHRONIZE_CACHE_10 + READ_10!
            byte[] payload = new byte[2048];
            for (int i = 0; i < payload.length; i++) {
                payload[i] = (byte) ((i * 37 + 11) & 0xFF);
            }
            BotResult wr = h.botCommand(
                slotId,
                6,
                new byte[] { 0x2A, 0, 0, 0, 0, 10, 0, 0, 4, 0 },
                false,
                2048,
                payload);
            assertEquals(0, wr.cswStatus);
            BotResult sync = h.botCommand(slotId, 7, new byte[] { 0x35, 0, 0, 0, 0, 0, 0, 0, 0, 0 }, true, 0, null);
            assertEquals(0, sync.cswStatus);
            BotResult rd = h.botCommand(
                slotId,
                8,
                new byte[] { 0x28, 0, 0, 0, 0, 10, 0, 0, 4, 0 },
                true,
                2048,
                null);
            assertEquals(0, rd.cswStatus);
            assertArrayEquals("BOT READ_10 must return exact bytes written by WRITE_10", payload, rd.dataIn);
            assertTrue(usbDisk.getCompletedCommands() >= 6);
            assertEquals(2048L, usbDisk.getWriteBytesTotal());
            assertEquals(2048L, usbDisk.getReadBytesTotal());

            // Hot-detach Port 4 -> !PORTSC_CCS | PORTSC_CSC + EVT_PORT_STATUS_CHANGE!
            UsbDevice removed = h.xhci.detachPortDevice(XhciUsbPciDevice.STORAGE_PORT_START, true);
            assertEquals(usbDisk, removed);
            int pscAfter = h.readPortSc(XhciUsbPciDevice.STORAGE_PORT_START);
            assertEquals(0, pscAfter & XhciUsbPciDevice.PORTSC_CCS);
            assertTrue((pscAfter & XhciUsbPciDevice.PORTSC_CSC) != 0);
            long[] remEv = h.popEvent();
            assertNotNull("Detach must emit EVT_PORT_STATUS_CHANGE", remEv);
            assertEquals(XhciUsbPciDevice.EVT_PORT_STATUS_CHANGE, ((int) remEv[2] >>> 10) & 0x3F);
        } finally {
            disk.close();
        }

        // Part B: Zero-Duplicate Guard in RiscVArchitecture (EDK II PCIe mode):
        // Hot-plug HDD mirrors to xHCI ONLY while xhci.isControllerRunning() && !virtioScsi.isDriverReady(),
        // and immediately detaches from xHCI the instant virtioScsi becomes DRIVER_OK!
        Assume.assumeTrue("Native TCG-JIT library required for EDK II guard test", NativeLoader.isAvailable());
        HotplugSimEnv env = new HotplugSimEnv("vm-usb-guard-" + shortUuid(), edk2Magic());
        RiscVArchitecture arch = env.createArch(RAM_64M);
        assertTrue(arch.initialize());
        try {
            bootIntoEdk2(arch);
            XhciUsbPciDevice xhci = arch.getXhciUsb();
            VirtioScsiDevice scsi = arch.getVirtioScsi();
            assertNotNull(xhci);
            assertNotNull(scsi);
            assertFalse("VirtioScsi must not be DRIVER_OK initially", scsi.isDriverReady());

            // Start xHCI controller (USBCMD_RS = 1) directly via BAR0 so xhci.isControllerRunning() == true!
            xhci.writeConfig(PciDevice.REG_BAR0, 4, 0x4200_0000L);
            xhci.writeConfig(PciDevice.REG_COMMAND, 2, PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
            long mmioBase = arch.getPciHost().getMmioWindow().getBaseAddress();
            arch.getPciHost()
                .getMmioWindow()
                .write32(0x4200_0000L - mmioBase + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_RS);
            assertTrue("xHCI controller must be running", xhci.isControllerRunning());

            // Hot-insert a brand-new HDD while virtioScsi is NOT ready -> MUST mirror to xHCI Port 4!
            String hddUuid = UUID.randomUUID().toString();
            env.addHostFilesystem(hddUuid, new File(new File(tempDir, "opencomputers"), hddUuid), 4L * 1024L * 1024L, "usb-mirror");
            arch.syncScsiStorageOnServerThread(true);
            assertNotNull("HDD must attach on VirtioScsi target 16", scsi.getTarget(VirtioScsiDevice.HDD_TARGET_START));
            assertTrue(
                "HDD must mirror onto xHCI Port 4 while virtio_scsi is not ready",
                xhci.getPortDevice(XhciUsbPciDevice.STORAGE_PORT_START) instanceof UsbMassStorageDevice);

            // Simulate Linux virtio_scsi driver setting up requestq and reaching DRIVER_OK
            // -> xHCI Port 4 MUST immediately detach!
            scsi.write32(VirtioScsiDevice.REG_STATUS, 0x0B);
            scsi.write32(VirtioScsiDevice.REG_QUEUE_SEL, VirtioScsiDevice.QUEUE_REQUEST);
            scsi.write32(VirtioScsiDevice.REG_QUEUE_NUM, 16);
            scsi.write32(VirtioScsiDevice.REG_QUEUE_READY, 1);
            scsi.write32(VirtioScsiDevice.REG_STATUS, 0x0F); // ACK | DRIVER | FEATURES_OK | DRIVER_OK
            assertTrue(scsi.isDriverReady());
            arch.syncScsiStorageOnServerThread(false);
            assertNull(
                "Zero-duplicate guard: xHCI Port 4 MUST detach immediately when virtio_scsi becomes DRIVER_OK",
                xhci.getPortDevice(XhciUsbPciDevice.STORAGE_PORT_START));
            assertNotNull(
                "VirtioScsi target 16 must remain intact for Linux",
                scsi.getTarget(VirtioScsiDevice.HDD_TARGET_START));
        } finally {
            arch.close();
        }
    }

    @Test
    public void testAuditRegressionsVirtioBlkAvailDrainUsbBoundsAndLegacyXhciSnapshot() throws Exception {
        // 1. VirtioBlockDevice.detachBackend() MUST immediately drain already-queued avail-ring
        //    requests with VIRTIO_BLK_S_IOERR (1) + INT_USED | INT_CONFIG without waiting for NOTIFY!
        RamMemory ram = new RamMemory(4 * 1024 * 1024);
        PlicDevice plic = new PlicDevice();
        VirtioBlockDevice blk = new VirtioBlockDevice(
            0,
            ram,
            plic,
            new VirtioBlockDevice.MemoryBlockBackend(new byte[4096], false));
        long ringBase = RamMemory.RAM_BASE + 0x10_0000L;
        initVirtioBlkQueue(ram, blk, ringBase);
        // Place a READ request directly in the avail ring WITHOUT ringing REG_QUEUE_NOTIFY!
        long descBase = ringBase;
        long availBase = ringBase + 0x1000L;
        long usedBase = ringBase + 0x2000L;
        long hdrAddr = ringBase + 0x3000L;
        long dataAddr = ringBase + 0x3100L;
        long statusAddr = ringBase + 0x3400L;
        ram.write32(hdrAddr, VirtioBlockDevice.VIRTIO_BLK_T_IN);
        ram.write32(hdrAddr + 4L, 0);
        ram.write64(hdrAddr + 8L, 0L);
        ram.write8(statusAddr, 0x55);
        // Descriptor chain: 0 (hdr) -> 1 (data) -> 2 (status)
        ram.write64(descBase, hdrAddr);
        ram.write32(descBase + 8L, 16);
        ram.write16(descBase + 12L, VirtioBlockDevice.VRING_DESC_F_NEXT);
        ram.write16(descBase + 14L, 1);
        ram.write64(descBase + 16L, dataAddr);
        ram.write32(descBase + 24L, 512);
        ram.write16(descBase + 28L, VirtioBlockDevice.VRING_DESC_F_NEXT | VirtioBlockDevice.VRING_DESC_F_WRITE);
        ram.write16(descBase + 30L, 2);
        ram.write64(descBase + 32L, statusAddr);
        ram.write32(descBase + 40L, 1);
        ram.write16(descBase + 44L, VirtioBlockDevice.VRING_DESC_F_WRITE);
        ram.write16(descBase + 46L, 0);
        ram.write16(availBase + 4L, 0);
        ram.write16(availBase + 2L, 1); // avail.idx = 1 (queued, NOT yet notified)

        blk.detachBackend();
        assertEquals("detachBackend() must drain queued avail ring immediately", 1, ram.read16(usedBase + 2L) & 0xFFFF);
        assertEquals(
            "Drained queued request must finish with VIRTIO_BLK_S_IOERR (1)",
            VirtioBlockDevice.VIRTIO_BLK_S_IOERR,
            ram.read8(statusAddr) & 0xFF);
        assertEquals(
            "Both INT_USED (1) and INT_CONFIG (2) must be raised",
            3,
            blk.getInterruptStatus() & 3);

        // 2. UsbMassStorageDevice CBW/Data/CSW bounds safety: huge dCBWDataTransferLength, invalid
        //    LUN/CDB/LBA, integer-overflow Bulk OUT args, and oversized DATA_OUT must NEVER crash!
        VirtioBlockDevice.MemoryBlockBackend memDisk = new VirtioBlockDevice.MemoryBlockBackend(new byte[4096], false);
        UsbMassStorageDevice u = new UsbMassStorageDevice(
            VirtioScsiDevice.TargetKind.HDD,
            memDisk,
            "OC USB TEST     ",
            "bounds",
            "deadbeef0123");
        // Integer-overflow offset + length must return false without ArrayIndexOutOfBoundsException
        assertFalse(u.handleBulkOut(UsbMassStorageDevice.EP_OUT_DCI, new byte[31], Integer.MAX_VALUE, 10));
        // Huge 4 GiB transfer length CBW must be rejected immediately (STALL, zero allocation)
        byte[] hugeCbw = new byte[31];
        ByteBuffer.wrap(hugeCbw).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0, UsbMassStorageDevice.CBW_SIGNATURE)
            .putInt(4, 0x1111)
            .putInt(8, 0xFFFF_FFFF)
            .put(12, (byte) 0x80)
            .put(13, (byte) 0)
            .put(14, (byte) 10)
            .put(15, (byte) 0x28);
        assertFalse("Oversized 4 GiB CBW must be rejected", u.handleBulkOut(UsbMassStorageDevice.EP_OUT_DCI, hugeCbw, 0, 31));
        u.resetUsb(false);
        // Invalid LUN != 0 must return failed CSW cleanly without crashing
        byte[] badLunCbw = new byte[31];
        ByteBuffer.wrap(badLunCbw).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0, UsbMassStorageDevice.CBW_SIGNATURE)
            .putInt(4, 0x2222)
            .putInt(8, 0)
            .put(12, (byte) 0x80)
            .put(13, (byte) 3)
            .put(14, (byte) 6)
            .put(15, (byte) 0x00);
        assertTrue(u.handleBulkOut(UsbMassStorageDevice.EP_OUT_DCI, badLunCbw, 0, 31));
        byte[] badLunCsw = u.handleBulkIn(UsbMassStorageDevice.EP_IN_DCI, 13);
        assertNotNull(badLunCsw);
        assertEquals(UsbMassStorageDevice.CSW_STATUS_FAILED, badLunCsw[12] & 0xFF);
        // Oversized DATA_OUT payload exceeding dCBWDataTransferLength must return false (Phase Error)
        byte[] writeCbw = new byte[31];
        ByteBuffer.wrap(writeCbw).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0, UsbMassStorageDevice.CBW_SIGNATURE)
            .putInt(4, 0x3333)
            .putInt(8, 512)
            .put(12, (byte) 0x00)
            .put(13, (byte) 0)
            .put(14, (byte) 10)
            .put(15, (byte) 0x2A);
        assertTrue(u.handleBulkOut(UsbMassStorageDevice.EP_OUT_DCI, writeCbw, 0, 31));
        assertFalse("Oversized DATA_OUT (> expected 512) must fail cleanly", u.handleBulkOut(UsbMassStorageDevice.EP_OUT_DCI, new byte[1024], 0, 1024));
        byte[] phaseCsw = u.handleBulkIn(UsbMassStorageDevice.EP_IN_DCI, 13);
        assertEquals(UsbMassStorageDevice.CSW_STATUS_PHASE_ERROR, phaseCsw[12] & 0xFF);

        // 3. XhciUsbPciDevice backward-compatible v0.20.0 4-port snapshot load:
        //    loading a 4-port xhciPorts tag into 13-port v0.21.0 xHCI must preserve HID ports 1..2
        //    and cleanly keep Port 3 (Audio reserved) and Ports 4..13 empty!
        XhciUsbPciDevice legacyXhci = new XhciUsbPciDevice(ram);
        NBTTagCompound snap = new NBTTagCompound();
        legacyXhci.saveState(snap);
        NBTTagList oldPorts = snap.getTagList("xhciPorts", 10);
        NBTTagList fourPorts = new NBTTagList();
        for (int i = 0; i < 4; i++) {
            fourPorts.appendTag(oldPorts.getCompoundTagAt(i).copy());
        }
        snap.setTag("xhciPorts", fourPorts);
        XhciUsbPciDevice restoredXhci = new XhciUsbPciDevice(ram);
        restoredXhci.loadState(snap);
        assertNotNull(restoredXhci.getPortDevice(XhciUsbPciDevice.PORT_KEYBOARD));
        assertNotNull(restoredXhci.getPortDevice(XhciUsbPciDevice.PORT_TABLET));
        assertNull("Port 3 must remain empty after v0.20.0 4-port snapshot load", restoredXhci.getPortDevice(XhciUsbPciDevice.PORT_AUDIO_RESERVED));
        assertNull("Port 4 must remain empty after v0.20.0 4-port snapshot load", restoredXhci.getPortDevice(XhciUsbPciDevice.STORAGE_PORT_START));
    }

    // -------------------------------------------------------------------------
    // 9. LIVE ALPINE 3.25 PROOF (using /tmp/ copy, deleted in finally!)
    //    - Hot-insert brand-new HDD -> /dev/sda R/W -> hot-remove removes /dev/sda
    //    - Hot-remove non-root boot /dev/vdb -> zero hang + lock freed + re-insert
    //    - Boot without Internet Card -> hot-insert brings eth0 carrier UP
    // -------------------------------------------------------------------------

    @Test
    public void testLiveAlpine325HotplugHddBootBlkRemoveReinsertAndInternetCard() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd required at " + REAL_ALPINE_SVHD, REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        String rootAddr = "hdd-alpine-root-" + shortUuid();
        String vdbAddr = "hdd-alpine-vdb-" + shortUuid();
        String hotAddr = "hdd-alpine-hot-" + shortUuid();

        File ocDir = new File(tempDir, "opencomputers");
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File rootOcDir = new File(ocDir, rootAddr);
        File vdbOcDir = new File(ocDir, vdbAddr);
        assertTrue(rootOcDir.mkdirs());
        assertTrue(vdbOcDir.mkdirs());

        // Copy Alpine .svhd into /tmp/ (deleted in finally; NEVER touch original!).
        File rootSvhd = new File(disksDir, rootAddr + ".svhd");
        File vdbSvhd = new File(disksDir, vdbAddr + ".svhd");
        File hotSvhd = new File(disksDir, hotAddr + ".svhd");

        RiscVArchitecture arch = null;
        try {
            Files.copy(REAL_ALPINE_SVHD.toPath(), rootSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            long rootCapacity;
            try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(rootSvhd, 512L * 1024L * 1024L, true)) {
                rootCapacity = probe.getSizeBytes();
            }

            // Prepare non-root boot disk /dev/vdb with recognizable ASCII marker at sector 0.
            byte[] vdbSector0 = new byte[512];
            byte[] vdbTag = "VDB_REINSERT_PROOF_v021\n".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(vdbTag, 0, vdbSector0, 0, vdbTag.length);
            try (SparseDiskBlockBackend vdbInit = new SparseDiskBlockBackend(vdbSvhd, 16L * 1024L * 1024L, false)) {
                vdbInit.write(0L, vdbSector0, 0, 512);
                vdbInit.flush();
            }

            // Boot Alpine WITHOUT Internet Card, with root (/dev/vda) + secondary boot disk (/dev/vdb).
            HotplugSimEnv env = new HotplugSimEnv("vm-alpine-hotplug-" + shortUuid(), edk2Magic());
            env.addHostFilesystem(rootAddr, rootOcDir, rootCapacity, "alpine-root");
            env.addHostFilesystem(vdbAddr, vdbOcDir, 16L * 1024L * 1024L, "boot-vdb");

            arch = env.createArch(RAM_256M);
            assertTrue(arch.initialize());
            bootIntoEdk2(arch);
            assertEquals("Expected 2 boot VirtIO-Blk disks (/dev/vda + /dev/vdb)", 2, arch.getVirtioBlockCount());
            assertFalse("Must start without Internet Card", arch.isVirtioNetAttached());

            final StringBuilder serial = new StringBuilder();
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (serial) {
                        serial.append(new String(bytes, StandardCharsets.ISO_8859_1));
                    }
                }
            });

            // 1. Boot EDK II -> GRUB2 -> Alpine 3.25 Linux 7.3.8-lts -> live root shell (/ #)!
            boolean loggedIn = bootAlpineToRootShell(arch, serial, 90_000L);
            assertTrue("Alpine 3.25 must reach root shell:\n" + tailSync(serial, 2500), loggedIn);

            // Mount virtual filesystems & load virtio_scsi, sd_mod, virtio_net modules.
            String prepOut = runAlpineCmd(
                arch,
                serial,
                "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sys /sys 2>/dev/null; "
                    + "mount -t devtmpfs dev /dev 2>/dev/null; "
                    + "modprobe sd_mod 2>/dev/null; modprobe virtio_scsi 2>/dev/null; modprobe virtio_net 2>/dev/null; "
                    + "ls /sys/block /sys/class/net",
                "PREP_OK",
                30_000L);
            assertTrue("Alpine must expose vda, vdb, eth0:\n" + prepOut, prepOut.contains("vdb") && prepOut.contains("eth0"));

            // Verify zero-duplicate guard kept xHCI storage ports empty on Linux (virtio_scsi is active).
            assertTrue("Linux virtio_scsi must be ready", arch.getVirtioScsi().isDriverReady());

            // 2. Brand-new empty HDD hot-insert -> /dev/sda read/write -> hot-remove!
            File hotOcDir = new File(ocDir, hotAddr); // Intentionally NOT created beforehand!
            env.addHostFilesystem(hotAddr, hotOcDir, 64L * 1024L * 1024L, "hot-hdd");
            env.pushSignal("component_added", hotAddr, "filesystem");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);
            assertTrue("Brand-new HDD .svhd must be created", hotSvhd.isFile());

            // Wait for Linux /dev/sda, write unique payload, read back!
            String sdaOut = runAlpineCmd(
                arch,
                serial,
                "i=0; while [ ! -b /dev/sda ] && [ $i -lt 40 ]; do sleep 0.2; i=$((i+1)); done; "
                    + "ls -l /dev/sda && printf 'HOTPLUG_RW_OK_021\\n' | dd of=/dev/sda bs=512 count=1 conv=sync 2>/dev/null && sync && "
                    + "dd if=/dev/sda bs=512 count=1 iflag=direct 2>/dev/null | head -c 17; echo ''",
                "SDA_RW_OK",
                30_000L);
            assertTrue("Alpine must see /dev/sda and read back written payload:\n" + sdaOut, sdaOut.contains("HOTPLUG_RW_OK_021"));

            // Hot-remove the HDD -> verify /dev/sda disappears!
            env.removeComponent(hotAddr);
            env.pushSignal("component_removed", hotAddr, "filesystem");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);
            assertFalse("Removed hot HDD must no longer be locked", RiscVArchitecture.isDiskInUseByRunningVm(hotAddr, hotSvhd));

            String sdaGoneOut = runAlpineCmd(
                arch,
                serial,
                "i=0; while [ -e /sys/block/sda ] && [ $i -lt 40 ]; do sleep 0.2; i=$((i+1)); done; "
                    + "if [ ! -e /sys/block/sda ]; then echo SDA_REM_\"\"PASS; else echo SDA_STILL_PRESENT; fi",
                "SDA_REM_OK",
                30_000L);
            assertTrue("Hot-removing HDD must remove /sys/block/sda:\n" + sdaGoneOut, sdaGoneOut.contains("SDA_REM_PASS"));

            // 3. Non-root boot /dev/vdb hot-remove -> zero hang + lock freed + re-insert!
            assertTrue("Boot /dev/vdb must be locked before removal", RiscVArchitecture.isDiskInUseByRunningVm(vdbAddr, vdbSvhd));
            env.removeComponent(vdbAddr);
            env.pushSignal("component_removed", vdbAddr, "filesystem");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);
            assertTrue("Boot VirtIO-Blk slot 1 (/dev/vdb) must be detached", arch.getVirtioBlock(1).isDetached());
            assertFalse("Boot /dev/vdb lock MUST be freed immediately", RiscVArchitecture.isDiskInUseByRunningVm(vdbAddr, vdbSvhd));

            String vdbErrOut = runAlpineCmd(
                arch,
                serial,
                "echo VDB_SIZE=$(cat /sys/block/vdb/size 2>/dev/null || echo GONE); "
                    + "dd if=/dev/vdb of=/dev/null bs=512 count=1 iflag=direct 2>&1; echo VDB_ERR_RC=$?",
                "VDB_ERR_OK",
                25_000L);
            assertTrue(
                "Detached /dev/vdb must report size 0 and complete dd promptly without hanging:\n" + vdbErrOut,
                vdbErrOut.contains("VDB_SIZE=0")
                    && (vdbErrOut.contains("0+0 records in") || vdbErrOut.contains("VDB_ERR_RC=1")));

            // Re-insert the same disk -> attaches cleanly on SCSI (/dev/sda) with original marker intact!
            env.addHostFilesystem(vdbAddr, vdbOcDir, 16L * 1024L * 1024L, "boot-vdb");
            env.pushSignal("component_added", vdbAddr, "filesystem");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);

            String vdbReinsertOut = runAlpineCmd(
                arch,
                serial,
                "i=0; while [ ! -b /dev/sda ] && [ $i -lt 40 ]; do sleep 0.2; i=$((i+1)); done; "
                    + "dd if=/dev/sda bs=512 count=1 iflag=direct 2>/dev/null | head -c 23; echo ''",
                "VDB_REINSERT_OK",
                30_000L);
            assertTrue(
                "Re-inserted boot /dev/vdb must hot-attach on /dev/sda with original data:\n" + vdbReinsertOut,
                vdbReinsertOut.contains("VDB_REINSERT_PROOF_v021"));

            // 4. Boot without Internet Card -> eth0 starts carrier 0 -> hot-insert -> eth0 carrier 1 -> hot-remove -> 0!
            String ethBefore = runAlpineCmd(
                arch,
                serial,
                "ip link set eth0 up; sleep 0.5; echo CARRIER_BEFORE=$(cat /sys/class/net/eth0/carrier 2>/dev/null || echo ERR)",
                "ETH_BEFORE_OK",
                20_000L);
            assertTrue("eth0 carrier must start 0 without Internet Card:\n" + ethBefore, ethBefore.contains("CARRIER_BEFORE=0"));

            env.addInternetCard("internet-live-1", true, true);
            env.pushSignal("component_added", "internet-live-1", "internet");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);
            assertTrue("VirtIO-Net link must flip UP on live Internet Card insert", arch.isVirtioNetAttached());

            String ethAfter = runAlpineCmd(
                arch,
                serial,
                "i=0; while [ \"$(cat /sys/class/net/eth0/carrier 2>/dev/null)\" != \"1\" ] && [ $i -lt 30 ]; do sleep 0.2; i=$((i+1)); done; "
                    + "echo CARRIER_AFTER=$(cat /sys/class/net/eth0/carrier 2>/dev/null || echo ERR)",
                "ETH_AFTER_OK",
                25_000L);
            assertTrue("eth0 carrier MUST go UP (1) after hot-inserting Internet Card:\n" + ethAfter, ethAfter.contains("CARRIER_AFTER=1"));

            env.removeComponent("internet-live-1");
            env.pushSignal("component_removed", "internet-live-1", "internet");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);
            assertFalse("VirtIO-Net link must flip DOWN on live Internet Card remove", arch.isVirtioNetAttached());

            String ethRemoved = runAlpineCmd(
                arch,
                serial,
                "i=0; while [ \"$(cat /sys/class/net/eth0/carrier 2>/dev/null)\" != \"0\" ] && [ $i -lt 30 ]; do sleep 0.2; i=$((i+1)); done; "
                    + "echo CARRIER_REMOVED=$(cat /sys/class/net/eth0/carrier 2>/dev/null || echo ERR)",
                "ETH_REM_OK",
                25_000L);
            assertTrue("eth0 carrier MUST return DOWN (0) after hot-removing Internet Card:\n" + ethRemoved, ethRemoved.contains("CARRIER_REMOVED=0"));

            // Also verify zero TCG-JIT fallback steps!
            NativeExecutionSession ns = arch.getNativeSession();
            assertNotNull(ns);
            assertEquals("TCG-JIT fallback steps must be 0", 0L, ns.getJitFallbackSteps());
            System.out.printf(
                Locale.ROOT,
                "[LiveAlpineHotplug] ALL PASSED! sda R/W + remove + vdb detach/reinsert + eth0 carrier 0->1 | jitSteps=%d | fb=0%n",
                ns.getJitExecSteps());
        } finally {
            if (arch != null) {
                arch.close();
            }
            deleteIfExists(rootSvhd);
            deleteIfExists(vdbSvhd);
            deleteIfExists(hotSvhd);
        }
    }

    // -------------------------------------------------------------------------
    // 10. LIVE LIBERNT PROOF (using /tmp/ copy, deleted in finally!)
    //     - Boot LiberNT until usbxhci.sys running & HID ready
    //     - Hot-insert brand-new HDD -> usbxhci.sys + usbstor.sys live enumeration
    //     - Hot-remove HDD -> clean detach, 0 BSOD, 0 crashes, jitFallbackSteps == 0
    // -------------------------------------------------------------------------

    @Test
    public void testLiveLiberNtHotplugUsbMassStorageInsertAndRemove() throws Exception {
        Assume.assumeTrue("Real LiberNT .svhd required at " + REAL_LIBERNT_SVHD, REAL_LIBERNT_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        String bootAddr = "hdd-libernt-boot-" + shortUuid();
        String hotAddr = "hdd-libernt-hot-" + shortUuid();
        File ocDir = new File(tempDir, "opencomputers");
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File bootOcDir = new File(ocDir, bootAddr);
        assertTrue(bootOcDir.mkdirs());
        File bootSvhd = new File(disksDir, bootAddr + ".svhd");
        File hotSvhd = new File(disksDir, hotAddr + ".svhd");

        RiscVArchitecture arch = null;
        try {
            // Copy LiberNT .svhd into /tmp/ (deleted in finally; NEVER touch original!).
            Files.copy(REAL_LIBERNT_SVHD.toPath(), bootSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            long bootCapacity;
            try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(bootSvhd, 512L * 1024L * 1024L, true)) {
                bootCapacity = probe.getSizeBytes();
            }

            TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
            screenT4.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_AUTO);
            screenT4.getBuffer().setResolution(1024, 768);

            HotplugSimEnv env = new HotplugSimEnv("vm-libernt-hotplug-" + shortUuid(), edk2Magic());
            env.addHostFilesystem(bootAddr, bootOcDir, bootCapacity, "libernt");
            env.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
            env.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);

            arch = env.createArch(RAM_512M);
            assertTrue(arch.initialize());
            bootIntoEdk2(arch);

            XhciUsbPciDevice xhci = arch.getXhciUsb();
            PciEcamHostBridge pci = arch.getPciHost();
            assertNotNull(xhci);
            assertNotNull(pci);

            long t0 = System.nanoTime();
            long bootDeadline = t0 + 240_000_000_000L; // up to 4 min budget
            int enterKicks = 0;
            boolean xhciReady = false;
            OcRiscVConfig.maxSliceMillis = 20;

            while (System.nanoTime() < bootDeadline) {
                ExecutionResult res = stepOnce(arch);
                assertFalse("LiberNT errored during boot: " + res, res instanceof ExecutionResult.Error);
                assertFalse("LiberNT shut down unexpectedly during boot", res instanceof ExecutionResult.Shutdown);
                if (arch.isEdk2PreOsActive() && enterKicks < 3) {
                    String screen = arch.getConsoleBridge().getScreenText();
                    if (screen.contains("Press any key") || screen.contains("Windows Boot Manager")
                        || screen.contains("Choose an operating system")) {
                        pushUartBytes(arch.getUart(), "\r".getBytes(StandardCharsets.US_ASCII));
                        enterKicks++;
                    }
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint().tick(arch.isEdk2OsEntered() ? 50_000L : 250_000L, arch.getCpu().getCsrs());
                }
                if (arch.isEdk2OsEntered() && xhci.isControllerRunning() && xhci.isKeyboardReady()
                    && xhci.isTabletReady()) {
                    xhciReady = true;
                    break;
                }
            }
            long readyMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(
                "LiberNT usbxhci.sys must boot and enumerate HID devices (osEntered=" + arch.isEdk2OsEntered()
                    + " run=" + xhci.isControllerRunning()
                    + " kbd=" + xhci.isKeyboardReady()
                    + " tab=" + xhci.isTabletReady() + ")",
                xhciReady);

            // Hot-insert a brand-new 64 MiB HDD into the LIVE running LiberNT guest!
            File hotOcDir = new File(ocDir, hotAddr);
            env.addHostFilesystem(hotAddr, hotOcDir, 64L * 1024L * 1024L, "libernt-usb");
            env.pushSignal("component_added", hotAddr, "filesystem");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);
            assertTrue("Brand-new LiberNT hot HDD .svhd must be created", hotSvhd.isFile());

            UsbDevice port4Dev = xhci.getPortDevice(XhciUsbPciDevice.STORAGE_PORT_START);
            assertTrue(
                "Hot-inserted HDD must appear as UsbMassStorageDevice on xHCI Port 4",
                port4Dev instanceof UsbMassStorageDevice);
            UsbMassStorageDevice usbDisk = (UsbMassStorageDevice) port4Dev;

            // Step LiberNT and verify usbxhci.sys + usbstor.sys enumerate Port 4 and issue BOT SCSI commands!
            long enumDeadline = System.nanoTime() + 90_000_000_000L;
            boolean usbEnumerated = false;
            long lastLogNanos = System.nanoTime();
            while (System.nanoTime() < enumDeadline) {
                ExecutionResult res = stepOnce(arch);
                assertFalse("LiberNT crashed after USB Mass Storage hot-insert: " + res, res instanceof ExecutionResult.Error);
                assertFalse("LiberNT shut down/BSOD rebooted after USB hot-insert", res instanceof ExecutionResult.Shutdown);
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint().tick(50_000L, arch.getCpu().getCsrs());
                }
                if (usbDisk.getCompletedCommands() >= 2L) {
                    usbEnumerated = true;
                    break;
                }
                if (System.nanoTime() - lastLogNanos >= 10_000_000_000L) {
                    lastLogNanos = System.nanoTime();
                    System.out.printf(
                        Locale.ROOT,
                        "[LiveLiberNtHotplug] waiting enum... cmds=%d xhciCmds=%d portResets=%d readB=%d%n",
                        usbDisk.getCompletedCommands(),
                        xhci.getCommandsProcessed(),
                        xhci.getPortResets(),
                        usbDisk.getReadBytesTotal());
                }
            }
            long enumMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue(
                "LiberNT usbxhci.sys + usbstor.sys must enumerate hot-inserted USB Mass Storage (completedCmds="
                    + usbDisk.getCompletedCommands()
                    + " xhciCmds=" + xhci.getCommandsProcessed()
                    + " portResets=" + xhci.getPortResets() + ")",
                usbEnumerated);

            long cmdsBeforeRemove = usbDisk.getCompletedCommands();
            long readBytesBeforeRemove = usbDisk.getReadBytesTotal();

            // Hot-remove the HDD from live LiberNT -> verify Port 4 detaches cleanly and LiberNT stays healthy!
            env.removeComponent(hotAddr);
            env.pushSignal("component_removed", hotAddr, "filesystem");
            stepOnce(arch);
            arch.syncScsiStorageOnServerThread(false);
            assertNull(
                "xHCI Port 4 must be detached after hot-remove",
                xhci.getPortDevice(XhciUsbPciDevice.STORAGE_PORT_START));
            assertFalse("Hot-removed disk lock must be released", RiscVArchitecture.isDiskInUseByRunningVm(hotAddr, hotSvhd));

            // Keep stepping LiberNT for 5 seconds after hot-remove to prove 0 BSOD / 0 crashes!
            long postRemoveEnd = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < postRemoveEnd) {
                ExecutionResult res = stepOnce(arch);
                assertFalse("LiberNT crashed after USB hot-remove: " + res, res instanceof ExecutionResult.Error);
                assertFalse("LiberNT shut down/BSOD rebooted after USB hot-remove", res instanceof ExecutionResult.Shutdown);
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint().tick(50_000L, arch.getCpu().getCsrs());
                }
            }

            NativeExecutionSession ns = arch.getNativeSession();
            assertNotNull(ns);
            assertEquals("TCG-JIT fallback steps MUST be 0 during live LiberNT hot-plug!", 0L, ns.getJitFallbackSteps());
            assertEquals("Zero undecoded PCI MMIO accesses expected", 0L, pci.getUndecodedMmioAccesses());
            System.out.printf(
                Locale.ROOT,
                "[LiveLiberNtHotplug] ALL PASSED! xHCI ready=%dms enum=%dms botCmds=%d readBytes=%d jitSteps=%d fb=0%n",
                readyMs,
                enumMs,
                cmdsBeforeRemove,
                readBytesBeforeRemove,
                ns.getJitExecSteps());
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
            if (arch != null) {
                arch.close();
            }
            deleteIfExists(bootSvhd);
            deleteIfExists(hotSvhd);
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Mocks
    // -------------------------------------------------------------------------

    private static byte[] edk2Magic() {
        return RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] linuxBootMagic() {
        return RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
    }

    /** Minimal valid 64-byte RISC-V Linux Image header + WFI spin loop (boots into linuxMode in < 2ms). */
    private static byte[] buildMinimalLinuxImage() {
        byte[] img = new byte[128];
        ByteBuffer bb = ByteBuffer.wrap(img).order(ByteOrder.LITTLE_ENDIAN);
        // 0x00: j +0x40 (JAL x0, 64 -> 0x0400006F)
        bb.putInt(0x00, 0x0400_006F);
        // 0x08: text_offset = 0x200000
        bb.putLong(0x08, 0x0020_0000L);
        // 0x10: image_size = 0x1000
        bb.putLong(0x10, 0x1000L);
        // 0x30: magic = "RISCV\0\0\0"
        img[0x30] = 'R';
        img[0x31] = 'I';
        img[0x32] = 'S';
        img[0x33] = 'C';
        img[0x34] = 'V';
        // 0x38: magic2 = "RSC\x05"
        img[0x38] = 'R';
        img[0x39] = 'S';
        img[0x3A] = 'C';
        img[0x3B] = 0x05;
        // 0x40: wfi (0x10500073); j -4 (0xFFDFF06F)
        bb.putInt(0x40, 0x1050_0073);
        bb.putInt(0x44, 0xFFDF_F06F);
        return img;
    }

    private static byte[] markerSector(String text) {
        byte[] s = new byte[512];
        byte[] b = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, s, 0, Math.min(b.length, 512));
        return s;
    }

    private static void bootIntoLinux(RiscVArchitecture arch, int maxSteps) {
        for (int i = 0; i < maxSteps && !arch.isLinuxMode(); i++) {
            ExecutionResult res = stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot into linuxMode failed: " + ((ExecutionResult.Error) res).message);
            }
        }
        assertTrue("Expected VM to enter linuxMode", arch.isLinuxMode());
    }

    private static void bootIntoEdk2(RiscVArchitecture arch) {
        for (int i = 0; i < 16 && !arch.isEdk2Mode(); i++) {
            ExecutionResult res = stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot into EDK II failed: " + ((ExecutionResult.Error) res).message);
            }
        }
        assertTrue("Expected VM to enter EDK II mode", arch.isEdk2Mode());
    }

    private static ExecutionResult stepOnce(RiscVArchitecture arch) {
        ExecutionResult res = arch.runThreaded(false);
        int guard = 0;
        while (res instanceof ExecutionResult.SynchronizedCall && guard++ < 8) {
            arch.runSynchronized();
            res = arch.runThreaded(true);
        }
        return res;
    }

    private static void pushUartBytes(Uart16550Device uart, byte[] data) {
        for (int i = 0; i < data.length; i++) {
            uart.pushRxByte(data[i] & 0xFF);
        }
    }

    private static boolean bootAlpineToRootShell(RiscVArchitecture arch, StringBuilder serial, long timeoutMs) {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        boolean sentGrubConsole = false;
        boolean sentGrubBoot = false;
        OcRiscVConfig.maxSliceMillis = 10;
        try {
            while (System.nanoTime() < deadline) {
                if (arch.isEdk2OsEntered()) {
                    OcRiscVConfig.maxSliceMillis = 50;
                }
                ExecutionResult res = stepOnce(arch);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError("Alpine boot error: " + ((ExecutionResult.Error) res).message);
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    throw new AssertionError("Alpine unexpectedly shut down");
                }
                String text;
                synchronized (serial) {
                    text = serial.toString();
                }
                String screen = arch.getConsoleBridge().getScreenText();
                if (!sentGrubConsole && arch.isEdk2PreOsActive()
                    && (text.contains("GNU GRUB") || screen.contains("GNU GRUB"))) {
                    pushUartBytes(arch.getUart(), "c".getBytes(StandardCharsets.US_ASCII));
                    sentGrubConsole = true;
                }
                if (sentGrubConsole && !sentGrubBoot && arch.isEdk2PreOsActive()
                    && (text.contains("grub>") || screen.contains("grub>"))) {
                    String bootCmd = "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                        + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                        + "modules=sd-mod,ext4,virtio_scsi,virtio_net rootfstype=ext4 console=ttyS0,9600 init=/bin/sh\r"
                        + "initrd /boot/initramfs-lts\r"
                        + "boot\r";
                    pushUartBytes(arch.getUart(), bootCmd.getBytes(StandardCharsets.US_ASCII));
                    sentGrubBoot = true;
                }
                if (arch.isEdk2OsEntered() && (text.contains("/ #") || text.contains("can't access tty"))) {
                    return true;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint().tick(250_000L, arch.getCpu().getCsrs());
                }
            }
            return false;
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
        }
    }

    private static String runAlpineCmd(RiscVArchitecture arch, StringBuilder serial, String cmd, String sentinel,
        long timeoutMs) {
        int startIdx;
        synchronized (serial) {
            startIdx = serial.length();
        }
        // Split sentinel with empty shell quotes so echoed command never matches the sentinel output!
        String splitSentinel = sentinel.substring(0, sentinel.length() - 2) + "\"\""
            + sentinel.substring(sentinel.length() - 2);
        String full = cmd + "; echo " + splitSentinel + "\n";
        pushUartBytes(arch.getUart(), full.getBytes(StandardCharsets.US_ASCII));
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            ExecutionResult res = stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Alpine command errored: " + ((ExecutionResult.Error) res).message);
            }
            String chunk;
            synchronized (serial) {
                chunk = serial.substring(startIdx);
            }
            if (chunk.contains(sentinel)) {
                return chunk;
            }
            if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                arch.getClint().tick(250_000L, arch.getCpu().getCsrs());
            }
        }
        synchronized (serial) {
            return serial.substring(startIdx);
        }
    }

    private static String tailSync(StringBuilder sb, int maxChars) {
        synchronized (sb) {
            if (sb.length() <= maxChars) {
                return sb.toString();
            }
            return sb.substring(sb.length() - maxChars);
        }
    }

    private static VirtioScsiDevice.TargetState findScsiTargetWithMarker(VirtioScsiDevice scsi, byte[] expected)
        throws IOException {
        byte[] buf = new byte[512];
        for (int t = VirtioScsiDevice.HDD_TARGET_START; t <= VirtioScsiDevice.HDD_TARGET_END; t++) {
            VirtioScsiDevice.TargetState ts = scsi.getTarget(t);
            if (ts != null && ts.getBackend() != null) {
                ts.getBackend().read(0L, buf, 0, 512);
                if (Arrays.equals(expected, buf)) {
                    return ts;
                }
            }
        }
        return null;
    }

    private static void initVirtioBlkQueue(RamMemory ram, VirtioBlockDevice blk, long base) throws Exception {
        long desc = base;
        long avail = base + 0x1000L;
        long used = base + 0x2000L;
        blk.write32(VirtioBlockDevice.REG_STATUS, 0);
        blk.write32(VirtioBlockDevice.REG_STATUS, 0x0B); // ACK | DRIVER | FEATURES_OK
        blk.write32(VirtioBlockDevice.REG_QUEUE_SEL, 0);
        blk.write32(VirtioBlockDevice.REG_QUEUE_NUM, 16);
        blk.write32(VirtioBlockDevice.REG_QUEUE_DESC_LOW, (int) desc);
        blk.write32(VirtioBlockDevice.REG_QUEUE_DESC_HIGH, (int) (desc >>> 32));
        blk.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_LOW, (int) avail);
        blk.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_HIGH, (int) (avail >>> 32));
        blk.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_LOW, (int) used);
        blk.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_HIGH, (int) (used >>> 32));
        blk.write32(VirtioBlockDevice.REG_QUEUE_READY, 1);
        blk.write32(VirtioBlockDevice.REG_STATUS, 0x0F); // DRIVER_OK
        ram.write16(avail + 2L, 0);
        ram.write16(used + 2L, 0);
    }

    private static int submitVirtioBlkReq(RamMemory ram, VirtioBlockDevice blk, long base, int seq, int type,
        long sector) throws Exception {
        long desc = base;
        long avail = base + 0x1000L;
        long used = base + 0x2000L;
        long hdrAddr = base + 0x3000L;
        long dataAddr = base + 0x4000L;
        long statusAddr = base + 0x5000L;

        ram.write32(hdrAddr, type);
        ram.write32(hdrAddr + 4L, 0);
        ram.write64(hdrAddr + 8L, sector);
        ram.write8(statusAddr, (byte) 0x7F);

        int usedBefore = ram.read16(used + 2L) & 0xFFFF;

        if (type == VirtioBlockDevice.VIRTIO_BLK_T_FLUSH) {
            writeVirtqDesc(ram, desc, 0, hdrAddr, 16, 1, 1);
            writeVirtqDesc(ram, desc, 1, statusAddr, 1, 2, 0);
        } else {
            int dataFlags = (type == VirtioBlockDevice.VIRTIO_BLK_T_IN) ? (1 | 2) : 1;
            writeVirtqDesc(ram, desc, 0, hdrAddr, 16, 1, 1);
            writeVirtqDesc(ram, desc, 1, dataAddr, 512, dataFlags, 2);
            writeVirtqDesc(ram, desc, 2, statusAddr, 1, 2, 0);
        }

        ram.write16(avail + 4L + (long) (seq % 16) * 2L, 0);
        ram.write16(avail + 2L, seq + 1);
        blk.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, 0);

        int usedAfter = ram.read16(used + 2L) & 0xFFFF;
        assertEquals("Detached VirtIO-Blk request must complete without hanging", usedBefore + 1, usedAfter);
        return ram.read8(statusAddr) & 0xFF;
    }

    private static void writeVirtqDesc(RamMemory ram, long descBase, int idx, long addr, int len, int flags, int next)
        throws Exception {
        long d = descBase + (long) idx * 16L;
        ram.write64(d, addr);
        ram.write32(d + 8L, len);
        ram.write16(d + 12L, flags);
        ram.write16(d + 14L, next);
    }

    private static boolean hasCtrlEvent(List<int[]> events, int eventType) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i)[0] == eventType) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasCtrlEvent(List<int[]> events, int eventType, int value) {
        for (int i = 0; i < events.size(); i++) {
            if (events.get(i)[0] == eventType && events.get(i)[1] == value) {
                return true;
            }
        }
        return false;
    }

    private static int countNonBlackPixels(ScreenT4Buffer buf) {
        int[] meta = new int[3];
        int[] px = buf.snapshotPixelsForStream(null, meta);
        int n = 0;
        for (int i = 0; i < px.length; i++) {
            if ((px[i] & 0x00FF_FFFF) != 0) {
                n++;
            }
        }
        return n;
    }

    private static void injectBurnerConnector(TileEntityOpticalBurner burner, final double[] energy) throws Exception {
        ComponentConnector connector = (ComponentConnector) Proxy.newProxyInstance(
            ComponentConnector.class.getClassLoader(),
            new Class<?>[] { ComponentConnector.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("localBuffer".equals(name) || "globalBuffer".equals(name)) {
                        return Double.valueOf(energy[0]);
                    }
                    if ("localBufferSize".equals(name) || "globalBufferSize".equals(name)) {
                        return Double.valueOf(TileEntityOpticalBurner.ENERGY_CAPACITY);
                    }
                    if ("tryChangeBuffer".equals(name) && args != null && args.length == 1) {
                        double delta = ((Number) args[0]).doubleValue();
                        if (energy[0] + delta < 0.0D) {
                            return Boolean.FALSE;
                        }
                        energy[0] = Math.min(TileEntityOpticalBurner.ENERGY_CAPACITY, energy[0] + delta);
                        return Boolean.TRUE;
                    }
                    if ("changeBuffer".equals(name) && args != null && args.length == 1) {
                        double delta = ((Number) args[0]).doubleValue();
                        energy[0] = Math.max(0.0D, Math.min(TileEntityOpticalBurner.ENERGY_CAPACITY, energy[0] + delta));
                        return Double.valueOf(0.0D);
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
        Field f = TileEntityOpticalBurner.class.getDeclaredField("burnerNode");
        f.setAccessible(true);
        f.set(burner, connector);
    }

    private static String shortUuid() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static void deleteIfExists(File f) {
        if (f != null && f.exists() && !f.delete()) {
            f.deleteOnExit();
        }
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (int i = 0; i < children.length; i++) {
                deleteDir(children[i]);
            }
        }
        dir.delete();
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return Integer.valueOf(0);
        if (type == long.class) return Long.valueOf(0L);
        if (type == double.class) return Double.valueOf(0.0);
        if (type == float.class) return Float.valueOf(0.0f);
        return null;
    }

    // -------------------------------------------------------------------------
    // Multiport VirtIO-Console Test Harness (for oc_bridge & riscv_gpu)
    // -------------------------------------------------------------------------

    private static final class MultiportHarness {

        private final RamMemory ram;
        private final VirtioMultiportConsoleBase dev;
        private final long ctrlRxDesc;
        private final long ctrlRxAvail;
        private final long ctrlRxUsed;
        private final long ctrlTxDesc;
        private final long ctrlTxAvail;
        private final long ctrlTxUsed;
        private final long ctrlRxBufBase;
        private final long ctrlTxBuf;
        private int rxPosted;
        private int rxConsumed;
        private int txPosted;

        MultiportHarness(RamMemory ram, VirtioMultiportConsoleBase dev, long base) throws Exception {
            this.ram = ram;
            this.dev = dev;
            this.ctrlRxDesc = base;
            this.ctrlRxAvail = base + 0x1000L;
            this.ctrlRxUsed = base + 0x2000L;
            this.ctrlTxDesc = base + 0x3000L;
            this.ctrlTxAvail = base + 0x4000L;
            this.ctrlTxUsed = base + 0x5000L;
            this.ctrlRxBufBase = base + 0x6000L;
            this.ctrlTxBuf = base + 0xA000L;

            dev.write32(VirtioMultiportConsoleBase.REG_STATUS, 0);
            dev.write32(VirtioMultiportConsoleBase.REG_STATUS, 0x0B);
            setupQueue(VirtioMultiportConsoleBase.QUEUE_CTRL_RX, ctrlRxDesc, ctrlRxAvail, ctrlRxUsed);
            setupQueue(VirtioMultiportConsoleBase.QUEUE_CTRL_TX, ctrlTxDesc, ctrlTxAvail, ctrlTxUsed);
            dev.write32(VirtioMultiportConsoleBase.REG_STATUS, 0x0F);

            // Post 16 receive buffers on CTRL_RX
            for (int i = 0; i < 16; i++) {
                postRxBuf(i);
            }
        }

        private void setupQueue(int q, long desc, long avail, long used) throws Exception {
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_SEL, q);
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NUM, 16);
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DESC_LOW, (int) desc);
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DESC_HIGH, (int) (desc >>> 32));
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DRIVER_LOW, (int) avail);
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DRIVER_HIGH, (int) (avail >>> 32));
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DEVICE_LOW, (int) used);
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DEVICE_HIGH, (int) (used >>> 32));
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_READY, 1);
            ram.write16(avail + 2L, 0);
            ram.write16(used + 2L, 0);
        }

        private void postRxBuf(int slot) throws Exception {
            long buf = ctrlRxBufBase + (long) slot * 128L;
            writeVirtqDesc(ram, ctrlRxDesc, slot, buf, 128, 2, 0);
            ram.write16(ctrlRxAvail + 4L + (long) (rxPosted % 16) * 2L, slot);
            rxPosted++;
            ram.write16(ctrlRxAvail + 2L, rxPosted);
        }

        void sendCtrl(int portId, int event, int value) throws Exception {
            byte[] msg = VirtioMultiportConsoleBase.buildCtrlMsg(portId, event, value, null);
            ram.writeBytes(ctrlTxBuf, msg, 0, msg.length);
            int slot = txPosted % 16;
            writeVirtqDesc(ram, ctrlTxDesc, slot, ctrlTxBuf, msg.length, 0, 0);
            ram.write16(ctrlTxAvail + 4L + (long) slot * 2L, slot);
            txPosted++;
            ram.write16(ctrlTxAvail + 2L, txPosted);
            dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_TX);
        }

        List<int[]> drainCtrlEvents() throws Exception {
            List<int[]> out = new ArrayList<int[]>();
            int usedIdx = ram.read16(ctrlRxUsed + 2L) & 0xFFFF;
            while (rxConsumed != usedIdx) {
                long elem = ctrlRxUsed + 4L + (long) (rxConsumed % 16) * 8L;
                int slot = ram.read32(elem);
                long buf = ctrlRxBufBase + (long) slot * 128L;
                int ev = ram.read16(buf + 4L) & 0xFFFF;
                int val = ram.read16(buf + 6L) & 0xFFFF;
                out.add(new int[] { ev, val });
                rxConsumed = (rxConsumed + 1) & 0xFFFF;
                postRxBuf(slot);
            }
            return out;
        }
    }

    // -------------------------------------------------------------------------
    // xHCI Bulk-Only Transport Test Harness
    // -------------------------------------------------------------------------

    private static final class BotResult {

        final int cswStatus;
        final byte[] dataIn;

        BotResult(int cswStatus, byte[] dataIn) {
            this.cswStatus = cswStatus;
            this.dataIn = dataIn;
        }
    }

    private static final class XhciBotHarness {

        private static final long RAM_BASE = RamMemory.RAM_BASE;
        private static final long ECAM = PciEcamHostBridge.ECAM_BASE;
        private static final int SLOT = XhciUsbPciDevice.DEFAULT_PCI_SLOT;
        private static final long BAR0 = 0x4200_0000L;

        private static final long DCBAA = RAM_BASE + 0x1000L;
        private static final long CMD_RING = RAM_BASE + 0x2000L;
        private static final long ERST = RAM_BASE + 0x3000L;
        private static final long EVT_RING = RAM_BASE + 0x4000L;
        private static final long IN_CTX = RAM_BASE + 0x5000L;
        private static final long OUT_CTX = RAM_BASE + 0x6000L;
        private static final long EP0_RING = RAM_BASE + 0x7000L;
        private static final long BULK_OUT_RING = RAM_BASE + 0x8000L;
        private static final long BULK_IN_RING = RAM_BASE + 0x9000L;
        private static final long CBW_BUF = RAM_BASE + 0xA000L;
        private static final long CSW_BUF = RAM_BASE + 0xA200L;
        private static final long DATA_BUF = RAM_BASE + 0xB000L;
        private static final int EVT_RING_SIZE = 32;

        final RamMemory ram = new RamMemory(256 * 1024);
        final PlicDevice plic = new PlicDevice();
        final PhysicalBus bus = new PhysicalBus(ram);
        final PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        final XhciUsbPciDevice xhci = new XhciUsbPciDevice(ram);

        int cmdIdx;
        int evtIdx;
        boolean evtCycle = true;
        int ep0Idx;
        int bulkOutIdx;
        int bulkInIdx;

        XhciBotHarness() {
            bridge.attachDevice(SLOT, xhci);
            bus.registerDevice(bridge);
            bus.registerDevice(bridge.getMmioWindow());
        }

        void initAndStartController() throws Exception {
            long cfgBase = ECAM + ((long) SLOT << 15);
            bus.write32(cfgBase + PciDevice.REG_BAR0, (int) BAR0);
            bus.write16(cfgBase + PciDevice.REG_COMMAND, PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
            bus.write32(BAR0 + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_HCRST);
            bus.write32(BAR0 + XhciUsbPciDevice.OP_CONFIG, XhciUsbPciDevice.MAX_SLOTS);
            bus.write64(BAR0 + XhciUsbPciDevice.OP_DCBAAP_LO, DCBAA);
            for (int s = 1; s <= 4; s++) {
                ram.write64(DCBAA + (long) s * 8L, OUT_CTX + (long) (s - 1) * 0x400L);
            }
            bus.write64(BAR0 + XhciUsbPciDevice.OP_CRCR_LO, CMD_RING | XhciUsbPciDevice.CRCR_RCS);
            ram.write64(ERST, EVT_RING);
            ram.write32(ERST + 8L, EVT_RING_SIZE);
            bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_ERSTSZ, 1);
            bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERDP_LO, EVT_RING);
            bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERSTBA_LO, ERST);
            bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_IMAN, XhciUsbPciDevice.IMAN_IE | XhciUsbPciDevice.IMAN_IP);
            bus.write32(BAR0 + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_RS | XhciUsbPciDevice.USBCMD_INTE);
        }

        int readPortSc(int portId) throws Exception {
            return bus.read32(
                BAR0 + XhciUsbPciDevice.OP_PORTS_BASE + (long) (portId - 1) * XhciUsbPciDevice.PORT_REG_STRIDE);
        }

        long[] popEvent() throws Exception {
            long addr = EVT_RING + (long) evtIdx * 16L;
            int ctrl = ram.read32(addr + 12L);
            if (((ctrl & 1) != 0) != evtCycle) {
                return null;
            }
            long param = ram.read64(addr);
            int status = ram.read32(addr + 8L);
            evtIdx++;
            if (evtIdx >= EVT_RING_SIZE) {
                evtIdx = 0;
                evtCycle = !evtCycle;
            }
            return new long[] { param, status & 0xFFFF_FFFFL, ctrl & 0xFFFF_FFFFL };
        }

        void ackInterruptAndUpdateErdp() throws Exception {
            bus.write32(BAR0 + XhciUsbPciDevice.OP_USBSTS, XhciUsbPciDevice.USBSTS_EINT);
            bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_IMAN, XhciUsbPciDevice.IMAN_IE | XhciUsbPciDevice.IMAN_IP);
            bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERDP_LO, (EVT_RING + (long) evtIdx * 16L) | XhciUsbPciDevice.ERDP_EHB);
        }

        void drainAllEvents() throws Exception {
            while (popEvent() != null) {
                // drain
            }
            ackInterruptAndUpdateErdp();
        }

        private void enqueueCmd(long param, int status, int ctrlNoCycle) throws Exception {
            long addr = CMD_RING + (long) cmdIdx * 16L;
            ram.write64(addr, param);
            ram.write32(addr + 8L, status);
            ram.write32(addr + 12L, (ctrlNoCycle & ~1) | 1);
            cmdIdx++;
            bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        }

        int enumerateStoragePort(int portId) throws Exception {
            long portsc = BAR0 + XhciUsbPciDevice.OP_PORTS_BASE
                + (long) (portId - 1) * XhciUsbPciDevice.PORT_REG_STRIDE;
            bus.write32(portsc, XhciUsbPciDevice.PORTSC_CSC);
            bus.write32(portsc, XhciUsbPciDevice.PORTSC_PR);
            bus.write32(portsc, XhciUsbPciDevice.PORTSC_PRC);
            drainAllEvents();

            enqueueCmd(0L, 0, XhciUsbPciDevice.CMD_ENABLE_SLOT << 10);
            long[] ev = popEvent();
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            int slotId = ((int) ev[2] >>> 24) & 0xFF;
            ackInterruptAndUpdateErdp();

            // Address Device
            zeroMem(IN_CTX, 0x200);
            ram.write32(IN_CTX + 4L, (1 << 0) | (1 << 1));
            ram.write32(IN_CTX + 0x20L, (1 << 27) | (XhciUsbPciDevice.SPEED_HIGH << 20));
            ram.write32(IN_CTX + 0x24L, portId << 16);
            ram.write32(IN_CTX + 0x44L, (64 << 16) | (4 << 3) | (3 << 1));
            ram.write64(IN_CTX + 0x48L, EP0_RING | 1L);
            enqueueCmd(IN_CTX, 0, (slotId << 24) | (XhciUsbPciDevice.CMD_ADDRESS_DEVICE << 10));
            ev = popEvent();
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            ackInterruptAndUpdateErdp();

            // Configure Endpoint: EP1 Bulk OUT (DCI 2, type=2) + EP2 Bulk IN (DCI 5, type=6), MPS=512
            zeroMem(IN_CTX, 0x200);
            ram.write32(IN_CTX + 4L, (1 << 0) | (1 << 2) | (1 << 5));
            ram.write32(IN_CTX + 0x20L, (5 << 27) | (XhciUsbPciDevice.SPEED_HIGH << 20));
            ram.write32(IN_CTX + 0x24L, portId << 16);
            long epOutCtx = IN_CTX + 0x20L + 2L * 0x20L;
            ram.write32(epOutCtx + 4L, (512 << 16) | (2 << 3) | (3 << 1));
            ram.write64(epOutCtx + 8L, BULK_OUT_RING | 1L);
            long epInCtx = IN_CTX + 0x20L + 5L * 0x20L;
            ram.write32(epInCtx + 4L, (512 << 16) | (6 << 3) | (3 << 1));
            ram.write64(epInCtx + 8L, BULK_IN_RING | 1L);
            enqueueCmd(IN_CTX, 0, (slotId << 24) | (XhciUsbPciDevice.CMD_CONFIGURE_ENDPOINT << 10));
            ev = popEvent();
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            ackInterruptAndUpdateErdp();
            return slotId;
        }

        byte[] ep0In(int slotId, int bmReqType, int bReq, int wVal, int wIdx, int wLen) throws Exception {
            long setup = (bmReqType & 0xFFL) | ((bReq & 0xFFL) << 8)
                | ((wVal & 0xFFFFL) << 16)
                | ((wIdx & 0xFFFFL) << 32)
                | ((wLen & 0xFFFFL) << 48);
            putTrb(EP0_RING, ep0Idx++, setup, 8, (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | (3 << 16) | 1);
            putTrb(EP0_RING, ep0Idx++, DATA_BUF, wLen, (XhciUsbPciDevice.TRB_DATA << 10) | (1 << 16) | 1);
            putTrb(EP0_RING, ep0Idx++, 0L, 0, (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
            bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, 1);
            long[] ev = popEvent();
            assertNotNull("EP0 transfer must complete", ev);
            int cc = ((int) ev[1] >>> 24) & 0xFF;
            assertTrue("EP0 must succeed (cc=" + cc + ")", cc == XhciUsbPciDevice.COMP_SUCCESS || cc == XhciUsbPciDevice.COMP_SHORT_PACKET);
            ackInterruptAndUpdateErdp();
            byte[] out = new byte[wLen];
            ram.readBytes(DATA_BUF, out, 0, wLen);
            return out;
        }

        BotResult botCommand(int slotId, int tag, byte[] cdb, boolean dataIn, int dataLen, byte[] dataOut)
            throws Exception {
            byte[] cbw = new byte[31];
            ByteBuffer bb = ByteBuffer.wrap(cbw).order(ByteOrder.LITTLE_ENDIAN);
            bb.putInt(0, UsbMassStorageDevice.CBW_SIGNATURE);
            bb.putInt(4, tag);
            bb.putInt(8, dataLen);
            cbw[12] = dataIn ? (byte) 0x80 : 0x00;
            cbw[13] = 0; // LUN 0
            cbw[14] = (byte) cdb.length;
            System.arraycopy(cdb, 0, cbw, 15, cdb.length);
            ram.writeBytes(CBW_BUF, cbw, 0, 31);

            // 1. Send CBW on Bulk OUT (DCI 2)
            putTrb(BULK_OUT_RING, bulkOutIdx++, CBW_BUF, 31, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
            bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, 2);
            long[] ev = popEvent();
            assertNotNull("CBW transfer must complete", ev);
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            ackInterruptAndUpdateErdp();

            // 2. Optional Data phase (test chained TRBs when dataLen >= 1024!)
            byte[] received = new byte[dataIn ? dataLen : 0];
            if (dataLen > 0) {
                if (dataIn) {
                    if (dataLen >= 1024) {
                        int first = dataLen / 2;
                        putTrb(BULK_IN_RING, bulkInIdx++, DATA_BUF, first, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
                        putTrb(BULK_IN_RING, bulkInIdx++, DATA_BUF + first, dataLen - first, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
                    } else {
                        putTrb(BULK_IN_RING, bulkInIdx++, DATA_BUF, dataLen, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
                    }
                    bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, 5);
                    ev = popEvent();
                    assertNotNull("Bulk IN data transfer must complete", ev);
                    ackInterruptAndUpdateErdp();
                    ram.readBytes(DATA_BUF, received, 0, dataLen);
                } else {
                    ram.writeBytes(DATA_BUF, dataOut, 0, dataLen);
                    if (dataLen >= 1024) {
                        int first = dataLen / 2;
                        putTrb(BULK_OUT_RING, bulkOutIdx++, DATA_BUF, first, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_CHAIN | 1);
                        putTrb(BULK_OUT_RING, bulkOutIdx++, DATA_BUF + first, dataLen - first, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
                    } else {
                        putTrb(BULK_OUT_RING, bulkOutIdx++, DATA_BUF, dataLen, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
                    }
                    bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, 2);
                    ev = popEvent();
                    assertNotNull("Bulk OUT data transfer must complete", ev);
                    ackInterruptAndUpdateErdp();
                }
            }

            // 3. Receive 13-byte CSW on Bulk IN (DCI 5)
            putTrb(BULK_IN_RING, bulkInIdx++, CSW_BUF, 13, (XhciUsbPciDevice.TRB_NORMAL << 10) | XhciUsbPciDevice.TRB_IOC | 1);
            bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, 5);
            ev = popEvent();
            assertNotNull("CSW transfer must complete", ev);
            assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
            ackInterruptAndUpdateErdp();

            byte[] csw = new byte[13];
            ram.readBytes(CSW_BUF, csw, 0, 13);
            ByteBuffer cswBb = ByteBuffer.wrap(csw).order(ByteOrder.LITTLE_ENDIAN);
            assertEquals("CSW signature must match USBS", UsbMassStorageDevice.CSW_SIGNATURE, cswBb.getInt(0));
            assertEquals("CSW tag must echo CBW tag", tag, cswBb.getInt(4));
            return new BotResult(csw[12] & 0xFF, received);
        }

        private void putTrb(long ring, int idx, long param, int status, int ctrl) throws Exception {
            long addr = ring + (long) idx * 16L;
            ram.write64(addr, param);
            ram.write32(addr + 8L, status);
            ram.write32(addr + 12L, ctrl);
        }

        private void zeroMem(long addr, int len) throws Exception {
            for (int i = 0; i < len; i += 4) {
                ram.write32(addr + i, 0);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Dynamic OpenComputers Hot-Plug Machine / Network Harness
    // -------------------------------------------------------------------------

    private static final class HotplugSimEnv {

        private final String machineUuid;
        private final byte[] eepromBytes;
        private byte[] eepromData = new byte[0];
        private final Map<String, String> componentTypes = new LinkedHashMap<String, String>();
        private final Map<String, Component> componentsByAddr = new LinkedHashMap<String, Component>();
        private final Map<String, boolean[]> internetCapsByAddr = new LinkedHashMap<String, boolean[]>();
        private final Queue<Signal> signalQueue = new ArrayDeque<Signal>();
        final AtomicInteger internetProbeCount = new AtomicInteger(0);
        private final Network network;
        private final Node machineNode;
        private final MachineHost host;
        private final Machine machine;

        HotplugSimEnv(String machineUuid, byte[] eepromBytes) {
            this.machineUuid = machineUuid;
            this.eepromBytes = eepromBytes;
            this.componentTypes.put("eeprom-1", "eeprom");

            this.network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("node".equals(name) && args != null && args.length == 1) {
                            return componentsByAddr.get(String.valueOf(args[0]));
                        }
                        if ("nodes".equals(name)) {
                            return new ArrayList<Component>(componentsByAddr.values());
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.machineNode = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("address".equals(name)) {
                            return HotplugSimEnv.this.machineUuid;
                        }
                        if ("network".equals(name)) {
                            return network;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) {
                            return Collections.emptyList();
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
                        if ("node".equals(name)) {
                            return machineNode;
                        }
                        if ("components".equals(name)) {
                            return new LinkedHashMap<String, String>(componentTypes);
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("isPaused".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("popSignal".equals(name)) {
                            synchronized (signalQueue) {
                                return signalQueue.poll();
                            }
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String mName = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr)) {
                                if ("get".equals(mName)) {
                                    return new Object[] { HotplugSimEnv.this.eepromBytes };
                                }
                                if ("getData".equals(mName)) {
                                    return new Object[] { HotplugSimEnv.this.eepromData };
                                }
                                if ("setData".equals(mName) && args.length >= 3 && args[2] instanceof Object[]) {
                                    Object[] callArgs = (Object[]) args[2];
                                    HotplugSimEnv.this.eepromData = (callArgs.length > 0 && callArgs[0] instanceof byte[])
                                        ? (byte[]) callArgs[0]
                                        : new byte[0];
                                    return new Object[0];
                                }
                            }
                            boolean[] caps = internetCapsByAddr.get(addr);
                            if (caps != null) {
                                if ("isHttpEnabled".equals(mName)) {
                                    internetProbeCount.incrementAndGet();
                                    return new Object[] { Boolean.valueOf(caps[0]) };
                                }
                                if ("isTcpEnabled".equals(mName)) {
                                    internetProbeCount.incrementAndGet();
                                    return new Object[] { Boolean.valueOf(caps[1]) };
                                }
                            }
                            if ("getLabel".equals(mName)) {
                                return new Object[] { addr };
                            }
                            return new Object[0];
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        void pushSignal(final String sigName, final Object... sigArgs) {
            Signal sig = (Signal) Proxy.newProxyInstance(
                Signal.class.getClassLoader(),
                new Class<?>[] { Signal.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("name".equals(method.getName())) {
                            return sigName;
                        }
                        if ("args".equals(method.getName())) {
                            return sigArgs;
                        }
                        return null;
                    }
                });
            synchronized (signalQueue) {
                signalQueue.add(sig);
            }
        }

        void addInternetCard(String addr, boolean httpEnabled, boolean tcpEnabled) {
            internetCapsByAddr.put(addr, new boolean[] { httpEnabled, tcpEnabled });
            addGenericComponent(addr, "internet", new DummyEnvironment());
        }

        void addHostFilesystem(String addr, File hostRootDir, long capacityBytes, String label) {
            addHostFilesystem(addr, hostRootDir, capacityBytes, label, false);
        }

        void addHostFilesystem(String addr, File hostRootDir, long capacityBytes, String label, boolean readOnly) {
            addFilesystem(addr, new HostDirOcFs(hostRootDir, capacityBytes, readOnly), label);
        }

        void addFilesystem(String addr, FileSystem fs, String label) {
            addGenericComponent(addr, "filesystem", new FsHostWrapper(fs, label));
        }

        void addGenericComponent(final String addr, final String typeName, final Object hostObj) {
            Component comp = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("address".equals(name)) {
                            return addr;
                        }
                        if ("name".equals(name)) {
                            return typeName;
                        }
                        if ("host".equals(name)) {
                            return hostObj;
                        }
                        if ("canBeSeenFrom".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("network".equals(name)) {
                            return network;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
            componentTypes.put(addr, typeName);
            componentsByAddr.put(addr, comp);
        }

        void removeComponent(String addr) {
            componentTypes.remove(addr);
            componentsByAddr.remove(addr);
            internetCapsByAddr.remove(addr);
        }

        RiscVArchitecture createArch(final long ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytes;
                }
            };
        }

        RiscVArchitecture createDynamicRamArch(final long[] ramBytesRef) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytesRef[0];
                }
            };
        }
    }

    public static final class DummyEnvironment implements Environment {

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

    public static final class FsHostWrapper implements Environment {

        private final FileSystem fs;
        private final String label;

        FsHostWrapper(FileSystem fs, String label) {
            this.fs = fs;
            this.label = label;
        }

        public FileSystem fileSystem() {
            return fs;
        }

        public String getLabel() {
            return label;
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

    public static final class HostDirOcFs implements FileSystem {

        private final File rootDir;
        private final long capacity;
        private final boolean readOnly;

        HostDirOcFs(File rootDir, long capacity, boolean readOnly) {
            this.rootDir = rootDir;
            this.capacity = capacity;
            this.readOnly = readOnly;
        }

        public File fileRoot() {
            return rootDir;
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
            return 0L;
        }

        @Override
        public boolean exists(String path) {
            return new File(rootDir, path).exists();
        }

        @Override
        public long size(String path) {
            File f = new File(rootDir, path);
            return f.isFile() ? f.length() : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            return new File(rootDir, path).isDirectory();
        }

        @Override
        public long lastModified(String path) {
            return new File(rootDir, path).lastModified();
        }

        @Override
        public String[] list(String path) {
            String[] names = new File(rootDir, path).list();
            return names != null ? names : new String[0];
        }

        @Override
        public boolean delete(String path) {
            return false;
        }

        @Override
        public boolean makeDirectory(String path) {
            return false;
        }

        @Override
        public boolean rename(String from, String to) {
            return false;
        }

        @Override
        public boolean setLastModified(String path, long time) {
            return false;
        }

        @Override
        public int open(String path, Mode mode) {
            return -1;
        }

        @Override
        public Handle getHandle(int handle) {
            return null;
        }

        @Override
        public void close() {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    /** Mock OpenComputers RAID host implementing {@link OcRaidHelper.RaidHostAdapter} and exposing {@code fileSystem()}. */
    public static final class MockRaidHost implements Environment, OcRaidHelper.RaidHostAdapter {

        private final String raidUuid;
        private final FileSystem fs;
        private final ItemStack[] slots = new ItemStack[3];
        private String label;
        private final long capacity;

        MockRaidHost(String raidUuid, File hostDir, long capacityBytes, String label) {
            this.raidUuid = raidUuid;
            this.capacity = capacityBytes;
            this.label = label;
            this.fs = new HostDirOcFs(hostDir, capacityBytes, false);
            restoreAllMemberDisks();
        }

        public FileSystem fileSystem() {
            return fs;
        }

        void pullMemberDisk(int slot) {
            slots[slot] = null;
        }

        void restoreAllMemberDisks() {
            for (int i = 0; i < 3; i++) {
                slots[i] = new ItemStack(largeHddItem, 1, HddTier.MB_128.getMeta());
            }
        }

        @Override
        public int getRaidSlotCount() {
            return 3;
        }

        @Override
        public ItemStack getRaidStackInSlot(int slot) {
            return (slot >= 0 && slot < 3) ? slots[slot] : null;
        }

        @Override
        public String getRaidFsUuid() {
            return raidUuid;
        }

        @Override
        public String getRaidLabel() {
            return label;
        }

        @Override
        public void setRaidLabel(String label) {
            this.label = label;
        }

        @Override
        public int getRaidX() {
            return 1;
        }

        @Override
        public int getRaidY() {
            return 64;
        }

        @Override
        public int getRaidZ() {
            return 1;
        }

        @Override
        public boolean isRaidInvalid() {
            return false;
        }

        @Override
        public long getFallbackFsSpaceTotal() {
            return capacity;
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

    /** Minimal read-only in-memory OC FileSystem serving {@code /boot/Image} for fast Linux boot tests. */
    private static final class MinimalKernelRoFs implements FileSystem {

        private final byte[] kernel;
        private int nextHandle = 1;
        private final Map<Integer, Handle> handles = new LinkedHashMap<Integer, Handle>();

        MinimalKernelRoFs(byte[] kernel) {
            this.kernel = kernel;
        }

        private static String norm(String p) {
            if (p == null) {
                return "";
            }
            String s = p.trim();
            while (s.startsWith("/")) {
                s = s.substring(1);
            }
            while (s.endsWith("/")) {
                s = s.substring(0, s.length() - 1);
            }
            return s;
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public long spaceTotal() {
            return kernel.length;
        }

        @Override
        public long spaceUsed() {
            return kernel.length;
        }

        @Override
        public boolean exists(String path) {
            String n = norm(path);
            return n.isEmpty() || "boot".equals(n) || "boot/Image".equals(n);
        }

        @Override
        public long size(String path) {
            return "boot/Image".equals(norm(path)) ? kernel.length : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            String n = norm(path);
            return n.isEmpty() || "boot".equals(n);
        }

        @Override
        public long lastModified(String path) {
            return 0L;
        }

        @Override
        public String[] list(String path) {
            String n = norm(path);
            if (n.isEmpty()) {
                return new String[] { "boot/" };
            }
            if ("boot".equals(n)) {
                return new String[] { "Image" };
            }
            return new String[0];
        }

        @Override
        public boolean delete(String path) {
            return false;
        }

        @Override
        public boolean makeDirectory(String path) {
            return false;
        }

        @Override
        public boolean rename(String from, String to) {
            return false;
        }

        @Override
        public boolean setLastModified(String path, long time) {
            return false;
        }

        @Override
        public int open(String path, Mode mode) {
            if (!"boot/Image".equals(norm(path))) {
                return -1;
            }
            final int id = nextHandle++;
            final int[] pos = new int[] { 0 };
            handles.put(Integer.valueOf(id), new Handle() {

                @Override
                public long position() {
                    return pos[0];
                }

                @Override
                public long length() {
                    return kernel.length;
                }

                @Override
                public void close() {
                    handles.remove(Integer.valueOf(id));
                }

                @Override
                public int read(byte[] into) {
                    if (pos[0] >= kernel.length) {
                        return -1;
                    }
                    int n = Math.min(into.length, kernel.length - pos[0]);
                    System.arraycopy(kernel, pos[0], into, 0, n);
                    pos[0] += n;
                    return n;
                }

                @Override
                public long seek(long to) {
                    pos[0] = (int) Math.max(0L, Math.min(kernel.length, to));
                    return pos[0];
                }

                @Override
                public void write(byte[] value) {}
            });
            return id;
        }

        @Override
        public Handle getHandle(int handle) {
            return handles.get(Integer.valueOf(handle));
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
}
