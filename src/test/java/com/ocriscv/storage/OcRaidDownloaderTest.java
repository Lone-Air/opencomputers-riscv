package com.ocriscv.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Bootstrap;
import net.minecraft.inventory.IInventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.ObjectIntIdentityMap;
import net.minecraft.util.RegistryNamespaced;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.storage.net.PacketDataDownloaderAction;
import com.ocriscv.storage.net.PacketDataDownloaderSync;
import com.ocriscv.storage.net.PacketDataDownloaderSync.DiskImageInfo;
import com.ocriscv.storage.net.PacketDataDownloaderSync.RaidTargetInfo;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.registry.GameRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.fs.Label;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.ComponentConnector;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive verification suite for v0.18.0:
 * <ul>
 * <li>Exact 64-bit OpenComputers RAID capacity calculation bypassing OC 1.13.3's {@code l2i}
 * truncation bug (3x4 GB = 12 GB, 3x16 GB = 48 GB, 3x64 GB = 192 GB, mixed 1+4+16 = 21 GB,
 * incomplete 2/3 RAID)</li>
 * <li>Direct Data Downloader flashing (raw &amp; qemu-img QCOW2) to a connected OC RAID with an
 * empty local HDD slot 0, verifying 48 GB / 192 GB sparse {@code .svhd} capacity, byte-exact data,
 * sparse file size, RAID label commit, and OC {@code listTargets()}/{@code startDownload(name, id)}
 * APIs</li>
 * <li>Active-VM concurrency protection ({@link RiscVArchitecture#isDiskInUseByRunningVm}) rejecting
 * downloads both at {@code startDownload} and at atomic commit, plus concurrent Data Downloader
 * lock rejection</li>
 * <li>Mid-download RAID disconnect / drive removal abort cleanly deleting {@code .tmp} and
 * preserving pre-existing {@code .svhd}</li>
 * <li>Packet IDs {@code 11} &amp; {@code 12} wire round-trip with {@code RaidTargetInfo} list and
 * anti-DoS bounds</li>
 * </ul>
 */
public class OcRaidDownloaderTest {

    private static final String QEMU_IMG = findQemuImg();

    private static String findQemuImg() {
        String[] candidates = new String[] { "/usr/bin/qemu-img", "/usr/sbin/qemu-img", "/usr/local/bin/qemu-img" };
        for (String path : candidates) {
            File f = new File(path);
            if (f.isFile() && f.canExecute()) {
                return path;
            }
        }
        String envPath = System.getenv("PATH");
        if (envPath != null) {
            for (String dir : envPath.split(File.pathSeparator)) {
                if (dir == null || dir.isEmpty()) {
                    continue;
                }
                File f = new File(dir, "qemu-img");
                if (f.isFile() && f.canExecute()) {
                    return f.getAbsolutePath();
                }
            }
        }
        return "/usr/bin/qemu-img";
    }

    private static ItemLargeHdd hddItem;
    private File tempRoot;
    private File disksConfigDir;
    private File worldSaveDir;

    @BeforeClass
    public static void setUpClass() {
        try {
            Bootstrap.func_151354_b();
        } catch (Throwable ignored) {}
        try {
            GameRegistry.registerTileEntity(TileEntityDataDownloader.class, "ocriscv:data_downloader");
        } catch (IllegalArgumentException ignored) {}
        hddItem = new ItemLargeHdd();
        if (Item.getIdFromItem(hddItem) < 0) {
            registerTestItemId(hddItem, 5121);
        }
    }

    private static void registerTestItemId(Item item, int id) {
        try {
            Field mapField = RegistryNamespaced.class.getDeclaredField("underlyingIntegerMap");
            mapField.setAccessible(true);
            ObjectIntIdentityMap idMap = (ObjectIntIdentityMap) mapField.get(Item.itemRegistry);
            if (idMap != null) {
                idMap.func_148746_a(item, id);
            }
        } catch (Exception e) {
            throw new RuntimeException("Failed to register standalone test item ID", e);
        }
    }

    @Before
    public void setUp() throws Exception {
        tempRoot = Files.createTempDirectory("ocriscv_raid_test_")
            .toFile();
        disksConfigDir = new File(tempRoot, "config_disks");
        worldSaveDir = new File(tempRoot, "world_save");
        disksConfigDir.mkdirs();
        worldSaveDir.mkdirs();
        ServerDiskRegistry.setDirectoryOverrideForTest(disksConfigDir);
        TileEntityDataDownloader.setWorldSaveDirOverrideForTest(worldSaveDir);
    }

    @After
    public void tearDown() {
        TileEntityDataDownloader.shutdownAllDownloads();
        ServerDiskRegistry.setDirectoryOverrideForTest(null);
        TileEntityDataDownloader.setWorldSaveDirOverrideForTest(null);
        deleteRecursive(tempRoot);
        assertFalse("Temp test directory must be cleaned up", tempRoot.exists());
    }

    // -------------------------------------------------------------------------
    // 1. Exact 64-Bit RAID Capacity Computation (Bypassing OC l2i Bug)
    // -------------------------------------------------------------------------

    @Test
    public void testExact64BitRaidCapacityAndMixedIncompleteArrays() {
        FakeRaid raid3x4g = new FakeRaid(
            UUID.randomUUID()
                .toString(),
            "raid4g",
            10,
            64,
            20,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_4),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_4),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_4));
        OcRaidHelper.RaidDescriptor d12g = OcRaidHelper.describeRaid(raid3x4g);
        assertNotNull(d12g);
        assertTrue(d12g.ready);
        assertEquals(3, d12g.filledSlots);
        assertEquals(12L << 30, d12g.totalCapacityBytes);

        FakeRaid raid3x16g = new FakeRaid(
            UUID.randomUUID()
                .toString(),
            "raid16g",
            11,
            64,
            20,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_16),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_16),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_16));
        OcRaidHelper.RaidDescriptor d48g = OcRaidHelper.describeRaid(raid3x16g);
        assertTrue(d48g.ready);
        assertEquals(48L << 30, d48g.totalCapacityBytes);

        FakeRaid raid3x64g = new FakeRaid(
            UUID.randomUUID()
                .toString(),
            "raid64g",
            12,
            64,
            20,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64));
        OcRaidHelper.RaidDescriptor d192g = OcRaidHelper.describeRaid(raid3x64g);
        assertTrue(d192g.ready);
        assertEquals(192L << 30, d192g.totalCapacityBytes);
        assertTrue(d192g.totalCapacityBytes <= SparseDiskBlockBackend.MAX_CAPACITY_BYTES);

        // Mixed array: 1 GB + 4 GB + 16 GB = 21 GB (OC's l2i drops 4 GB and 16 GB to 0!)
        FakeRaid raidMixed = new FakeRaid(
            UUID.randomUUID()
                .toString(),
            "mixed",
            13,
            64,
            20,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_1),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_4),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_16));
        OcRaidHelper.RaidDescriptor dMixed = OcRaidHelper.describeRaid(raidMixed);
        assertTrue(dMixed.ready);
        assertEquals(21L << 30, dMixed.totalCapacityBytes);

        // Incomplete 2/3 RAID: 64 GB + 64 GB + empty -> filledSlots=2, ready=false
        FakeRaid raidIncomplete = new FakeRaid(
            "",
            "half",
            14,
            64,
            20,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64),
            null);
        OcRaidHelper.RaidDescriptor dInc = OcRaidHelper.describeRaid(raidIncomplete);
        assertFalse(dInc.ready);
        assertEquals(2, dInc.filledSlots);
        assertEquals(128L << 30, dInc.totalCapacityBytes);

        // Verify Component unwrapping + resolveEffectiveCapacityBytes bypasses OC's 0L l2i return!
        Component fakeFsComp = createFakeRaidFsComponent(raid3x64g);
        assertEquals(raid3x64g, OcRaidHelper.unwrapRaidFromComponent(fakeFsComp));
        assertEquals(192L << 30, OcRaidHelper.resolveEffectiveCapacityBytes(fakeFsComp, 0L));
    }

    @Test
    public void testDescribeRaidAgainstPlainIInventoryTileEntityAndScalaItemsFallback() {
        String raidUuid = UUID.randomUUID()
            .toString();
        PlainIInventoryRaidTile plainRaid = new PlainIInventoryRaidTile(
            raidUuid,
            "srg-raid",
            100,
            72,
            -40,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_32),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_16));
        Object plainObj = plainRaid;
        assertFalse("Mock must NOT implement RaidHostAdapter", plainObj instanceof OcRaidHelper.RaidHostAdapter);
        assertTrue("Mock must implement IInventory", plainObj instanceof IInventory);

        OcRaidHelper.setAdditionalRaidHostClassForTest(PlainIInventoryRaidTile.class);
        try {
            OcRaidHelper.RaidDescriptor desc = OcRaidHelper.describeRaid(plainRaid);
            assertNotNull(desc);
            assertTrue(desc.ready);
            assertEquals(3, desc.filledSlots);
            assertEquals(112L << 30, desc.totalCapacityBytes);
            assertEquals(raidUuid, desc.raidFsUuid);
            assertEquals("srg-raid", desc.label);
            assertEquals(100, desc.x);
            assertEquals(72, desc.y);
            assertEquals(-40, desc.z);

            assertTrue(OcRaidHelper.setRaidLabel(plainRaid, "flashed-os"));
            assertEquals("flashed-os", OcRaidHelper.readRaidLabel(plainRaid));

            // Invalidated TileEntity must report ready=false
            plainRaid.invalidate();
            assertTrue(OcRaidHelper.isRaidInvalid(plainRaid));
            OcRaidHelper.RaidDescriptor invalidDesc = OcRaidHelper.describeRaid(plainRaid);
            assertNotNull(invalidDesc);
            assertFalse(invalidDesc.ready);
        } finally {
            OcRaidHelper.setAdditionalRaidHostClassForTest(null);
        }

        // Also exercise non-IInventory Scala items() fallback (Object[] of Option-like / ItemStack elements)
        ScalaItemsOnlyRaidMock scalaRaid = new ScalaItemsOnlyRaidMock(
            raidUuid,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_8),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_8),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_8));
        Object scalaObj = scalaRaid;
        assertFalse(scalaObj instanceof IInventory);
        assertFalse(scalaObj instanceof OcRaidHelper.RaidHostAdapter);
        OcRaidHelper.setAdditionalRaidHostClassForTest(ScalaItemsOnlyRaidMock.class);
        try {
            OcRaidHelper.RaidDescriptor desc = OcRaidHelper.describeRaid(scalaRaid);
            assertNotNull(desc);
            assertTrue(desc.ready);
            assertEquals(3, desc.filledSlots);
            assertEquals(24L << 30, desc.totalCapacityBytes);
            assertEquals(raidUuid, desc.raidFsUuid);
        } finally {
            OcRaidHelper.setAdditionalRaidHostClassForTest(null);
        }
    }

    // -------------------------------------------------------------------------
    // 2. Direct Download to Connected 192 GB OC RAID (Empty Local HDD Slot 0!)
    // -------------------------------------------------------------------------

    @Test
    public void testDownloadQcow2AndRawToConnected192GbRaidWithEmptyLocalSlot() throws Exception {
        File rawSrc = new File(disksConfigDir, "debian_raid.raw");
        byte[] expectedBytes = createPatternedRawImage(rawSrc, 2 * 1024 * 1024);

        // Also generate a real QCOW2 image via qemu-img when available
        File qcow2Src = new File(disksConfigDir, "alpine_raid_boot.qcow2");
        File qemuImg = new File(QEMU_IMG);
        boolean hasQemuImg = qemuImg.isFile() && qemuImg.canExecute();
        String imageToFlash = rawSrc.getName();
        if (hasQemuImg) {
            runQemuImg("convert", "-f", "raw", "-O", "qcow2", rawSrc.getAbsolutePath(), qcow2Src.getAbsolutePath());
            imageToFlash = qcow2Src.getName();
        }

        String raidUuid = UUID.randomUUID()
            .toString();
        FakeRaid raid = new FakeRaid(
            raidUuid,
            "raid",
            42,
            70,
            -15,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_64));
        FakeNetwork net = new FakeNetwork();
        net.addRaid(raid);

        TileEntityDataDownloader te = new TileEntityDataDownloader();
        MockEnergy energy = new MockEnergy(8000.0D);
        te.setConnectorForTest(createMockConnector(energy, net.networkProxy()));

        // Local HDD slot 0 is intentionally EMPTY!
        assertNull(te.getStackInSlot(0));

        // Verify OC listTargets() exposes Local HDD (not present) + connected 192 GB RAID (ready)
        Object[] targetsRes = te.listTargets(null, null);
        assertEquals(1, targetsRes.length);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> targets = (List<Map<String, Object>>) targetsRes[0];
        assertEquals(2, targets.size());
        assertEquals("local_hdd", targets.get(0)
            .get("type"));
        assertEquals(Boolean.FALSE, targets.get(0)
            .get("present"));
        assertEquals("raid", targets.get(1)
            .get("type"));
        assertEquals(raidUuid, targets.get(1)
            .get("id"));
        assertEquals(Long.valueOf(192L << 30), targets.get(1)
            .get("capacity"));
        assertEquals(Boolean.TRUE, targets.get(1)
            .get("ready"));

        // Start download via OC 2-arg startDownload(name, raidUuid) callback!
        Object[] startRes = te.startDownload(null, mockArgs(imageToFlash, raidUuid));
        assertEquals(Boolean.TRUE, startRes[0]);
        assertTrue(te.isBusy());
        assertTrue(TileEntityDataDownloader.isTargetUuidDownloading(raidUuid));

        // Check getStatus() exposes targetId & targetType="raid"
        @SuppressWarnings("unchecked")
        Map<String, Object> statusDuring = (Map<String, Object>) te.getStatus(null, null)[0];
        assertEquals(raidUuid, statusDuring.get("targetId"));
        assertEquals("raid", statusDuring.get("targetType"));
        assertEquals(Integer.valueOf(1), statusDuring.get("raidCount"));

        // Tick until committed
        tickUntilIdle(te, 5000);
        assertFalse(te.isBusy());
        assertFalse(TileEntityDataDownloader.isTargetUuidDownloading(raidUuid));
        assertTrue(
            "Expected Flashed RAID status, got: " + te.getLastStatus(),
            te.getLastStatus()
                .startsWith("Flashed RAID:"));

        // Verify <worldSave>/ocriscv/disks/<raidUuid>.svhd initialized to full 192 GB & byte-exact!
        File committedSvhd = new File(new File(new File(worldSaveDir, "ocriscv"), "disks"), raidUuid + ".svhd");
        assertTrue(committedSvhd.isFile());
        assertTrue(
            "192 GB sparse .svhd should remain small on host disk, was " + committedSvhd.length(),
            committedSvhd.length() < 4L * 1024L * 1024L);

        SparseDiskBlockBackend verify = new SparseDiskBlockBackend(committedSvhd, 192L << 30, true);
        try {
            assertEquals(192L << 30, verify.getSizeBytes());
            byte[] actual = new byte[expectedBytes.length];
            verify.read(0L, actual, 0, actual.length);
            assertArrayEquals(expectedBytes, actual);
        } finally {
            verify.close();
        }

        // Verify RAID label was updated to derived image name (clamped <= 16 chars)
        String expectedLabel = TileEntityDataDownloader.deriveLabelFromFilename(imageToFlash);
        assertEquals(expectedLabel, raid.getRaidLabel());
    }

    // -------------------------------------------------------------------------
    // 3. Active-VM Busy Guard (Start & Commit) + Concurrent Downloader Guard
    // -------------------------------------------------------------------------

    @Test
    public void testVmBusyGuardRejectsStartAndCommitAndConcurrentDownloaderLock() throws Exception {
        File rawSrc = new File(disksConfigDir, "vm_guard.raw");
        createPatternedRawImage(rawSrc, 512 * 1024);

        String raidUuid = UUID.randomUUID()
            .toString();
        FakeRaid raid = new FakeRaid(
            raidUuid,
            "vmraid",
            5,
            65,
            5,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_16),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_16),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_16));
        FakeNetwork net = new FakeNetwork();
        net.addRaid(raid);

        File disksDir = new File(new File(worldSaveDir, "ocriscv"), "disks");
        disksDir.mkdirs();
        File existingSvhd = new File(disksDir, raidUuid + ".svhd");
        byte[] sentinel = "EXISTING-VM-RAID-DATA".getBytes(StandardCharsets.US_ASCII);
        SparseDiskBlockBackend init = new SparseDiskBlockBackend(existingSvhd, 48L << 30, false);
        try {
            init.write(0L, sentinel, 0, sentinel.length);
            init.flushSync();
        } finally {
            init.close();
        }

        TileEntityDataDownloader te1 = new TileEntityDataDownloader();
        MockEnergy energy1 = new MockEnergy(8000.0D);
        te1.setConnectorForTest(createMockConnector(energy1, net.networkProxy()));

        // Mount existingSvhd on an active RiscVArchitecture -> isDiskInUseByRunningVm must return true!
        Machine mockMachine = createMockMachine();
        RiscVArchitecture activeVm = new RiscVArchitecture(mockMachine);
        SparseDiskBlockBackend vmBackend = new SparseDiskBlockBackend(existingSvhd, 48L << 30, false);
        try {
            attachBackendToActiveVm(activeVm, vmBackend);
            assertTrue(RiscVArchitecture.isDiskInUseByRunningVm(raidUuid, existingSvhd));

            // 3a. startDownload rejected while VM has disk mounted
            String err = te1.startDownload(rawSrc.getName(), raidUuid);
            assertNotNull(err);
            assertTrue("Expected VM busy error, got: " + err, err.contains("running RISC-V VM"));

            // Also verify buildRaidTargetInfoList reports inUseByVm=true
            List<RaidTargetInfo> infos = te1.buildRaidTargetInfoList();
            assertEquals(1, infos.size());
            assertTrue(infos.get(0).inUseByVm);
        } finally {
            detachBackendFromActiveVm(activeVm);
            vmBackend.close();
            activeVm.close();
        }

        assertFalse(RiscVArchitecture.isDiskInUseByRunningVm(raidUuid, existingSvhd));

        // 3b. Concurrent downloader rejection on same raidUuid:
        // Pause te1 with low power right after start so it stays busy while te2 attempts same RAID
        MockEnergy lowEnergy1 = new MockEnergy(TileEntityDataDownloader.START_COST);
        te1.setConnectorForTest(createMockConnector(lowEnergy1, net.networkProxy()));
        assertNull(te1.startDownload(rawSrc.getName(), raidUuid));
        assertTrue(te1.isBusy());

        TileEntityDataDownloader te2 = new TileEntityDataDownloader();
        MockEnergy energy2 = new MockEnergy(8000.0D);
        te2.setConnectorForTest(createMockConnector(energy2, net.networkProxy()));
        String dupErr = te2.startDownload(rawSrc.getName(), raidUuid);
        assertNotNull(dupErr);
        assertTrue("Expected concurrent download error, got: " + dupErr, dupErr.contains("another Data Downloader"));

        // 3c. Commit-time VM busy guard: attach existingSvhd to a VM AFTER te1 started downloading,
        // then let te1 finish -> commitCompletedJob must abort, delete .tmp, and keep sentinel intact!
        Machine mockMachine2 = createMockMachine();
        RiscVArchitecture lateVm = new RiscVArchitecture(mockMachine2);
        SparseDiskBlockBackend lateBackend = new SparseDiskBlockBackend(existingSvhd, 48L << 30, false);
        try {
            attachBackendToActiveVm(lateVm, lateBackend);
            lowEnergy1.energy = 8000.0D; // resume worker
            tickUntilIdle(te1, 5000);

            assertFalse(te1.isBusy());
            assertTrue(
                "Expected commit-time VM busy error, got: " + te1.getLastStatus(),
                te1.getLastStatus()
                    .contains("running RISC-V VM"));
            assertEquals(0, countTempFiles(disksDir));

            byte[] check = new byte[sentinel.length];
            lateBackend.read(0L, check, 0, check.length);
            assertArrayEquals("Original RAID .svhd must remain untouched", sentinel, check);
        } finally {
            detachBackendFromActiveVm(lateVm);
            lateBackend.close();
            lateVm.close();
        }
    }

    // -------------------------------------------------------------------------
    // 4. Mid-Download RAID Disconnect / Drive Removal Clean Abort
    // -------------------------------------------------------------------------

    @Test
    public void testMidDownloadRaidDriveRemovalAbortsAndPreservesExistingSvhd() throws Exception {
        File rawSrc = new File(disksConfigDir, "disconnect_abort.raw");
        createPatternedRawImage(rawSrc, 4 * 1024 * 1024);

        String raidUuid = UUID.randomUUID()
            .toString();
        FakeRaid raid = new FakeRaid(
            raidUuid,
            "origlabel",
            1,
            64,
            1,
            ItemLargeHdd.createStack(hddItem, HddTier.GB_8),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_8),
            ItemLargeHdd.createStack(hddItem, HddTier.GB_8));
        FakeNetwork net = new FakeNetwork();
        net.addRaid(raid);

        File disksDir = new File(new File(worldSaveDir, "ocriscv"), "disks");
        disksDir.mkdirs();
        File existingSvhd = new File(disksDir, raidUuid + ".svhd");
        byte[] sentinel = "PRE-EXISTING-RAID-IMAGE".getBytes(StandardCharsets.US_ASCII);
        SparseDiskBlockBackend init = new SparseDiskBlockBackend(existingSvhd, 24L << 30, false);
        try {
            init.write(0L, sentinel, 0, sentinel.length);
            init.flushSync();
        } finally {
            init.close();
        }

        // Start with exact START_COST so first tick pauses for power while worker is live
        TileEntityDataDownloader te = new TileEntityDataDownloader();
        MockEnergy energy = new MockEnergy(TileEntityDataDownloader.START_COST);
        te.setConnectorForTest(createMockConnector(energy, net.networkProxy()));

        assertNull(te.startDownload(rawSrc.getName(), raidUuid));
        te.updateEntity(); // pauses for power
        assertTrue(te.isBusy());

        // Simulate pulling one HDD out of the RAID mid-download!
        raid.removeSlot(2);
        assertFalse(OcRaidHelper.isRaidStillValid(te.node(), raidUuid));

        tickUntilIdle(te, 3000);
        assertFalse(te.isBusy());
        assertTrue(
            "Expected RAID disconnect error, got: " + te.getLastStatus(),
            te.getLastStatus()
                .contains("RAID disconnected"));
        assertEquals(0, countTempFiles(disksDir));
        assertEquals("origlabel", raid.getRaidLabel());

        // Verify pre-existing .svhd is intact byte-for-byte
        SparseDiskBlockBackend verify = new SparseDiskBlockBackend(existingSvhd, 24L << 30, true);
        try {
            byte[] actual = new byte[sentinel.length];
            verify.read(0L, actual, 0, actual.length);
            assertArrayEquals(sentinel, actual);
        } finally {
            verify.close();
        }
    }

    // -------------------------------------------------------------------------
    // 5. Packet IDs 11 & 12 Wire Round-Trip + Anti-DoS Bounds
    // -------------------------------------------------------------------------

    @Test
    public void testActionAndSyncPacketsRoundTripWithRaidsAndAntiDosBounds() {
        String raidUuid = UUID.randomUUID()
            .toString();

        // Action packet (ID 11) round-trip with targetId
        PacketDataDownloaderAction actOut = new PacketDataDownloaderAction(
            PacketDataDownloaderAction.ACTION_START,
            10,
            64,
            -20,
            "ubuntu-rv64.qcow2",
            raidUuid);
        ByteBuf buf1 = Unpooled.buffer();
        actOut.toBytes(buf1);
        PacketDataDownloaderAction actIn = new PacketDataDownloaderAction();
        actIn.fromBytes(buf1);
        assertEquals(PacketDataDownloaderAction.ACTION_START, actIn.getAction());
        assertEquals(10, actIn.getX());
        assertEquals(64, actIn.getY());
        assertEquals(-20, actIn.getZ());
        assertEquals("ubuntu-rv64.qcow2", actIn.getImageName());
        assertEquals(raidUuid, actIn.getTargetId());

        // Action packet anti-DoS oversized targetId clamping
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 500; i++) {
            huge.append('A');
        }
        PacketDataDownloaderAction actOversized = new PacketDataDownloaderAction(
            PacketDataDownloaderAction.ACTION_START,
            1,
            2,
            3,
            "img.raw",
            huge.toString());
        assertEquals(
            PacketDataDownloaderAction.MAX_TARGET_ID_LEN,
            actOversized.getTargetId()
                .length());

        // Malformed oversized UTF-8 length in PacketDataDownloaderAction must discard entire tail (no trailing garbage)
        ByteBuf malformedAction = Unpooled.buffer();
        malformedAction.writeByte(PacketDataDownloaderAction.ACTION_START);
        malformedAction.writeInt(1);
        malformedAction.writeInt(2);
        malformedAction.writeInt(3);
        ByteBufUtils.writeVarInt(malformedAction, 5000, 2); // exceeds MAX_IMAGE_NAME_LEN * 4 (1024)
        malformedAction.writeBytes(new byte[] { 0x03, 'A', 'B', 'C' });
        PacketDataDownloaderAction malformedDecoded = new PacketDataDownloaderAction();
        malformedDecoded.fromBytes(malformedAction);
        assertEquals("", malformedDecoded.getImageName());
        assertEquals("", malformedDecoded.getTargetId());
        assertFalse("Malformed action tail must be completely consumed", malformedAction.isReadable());

        // Sync packet (ID 12) round-trip with DiskImageInfo + RaidTargetInfo (192 GB + incomplete + VM busy)
        List<DiskImageInfo> imgs = Collections.singletonList(
            new DiskImageInfo("big_rootfs.qcow2", "QCOW2", 64L << 30, 512L << 20, true, true, ""));
        List<RaidTargetInfo> raids = Arrays.asList(
            new RaidTargetInfo(raidUuid, "storage-1", 192L << 30, 3, true, false, 100, 70, -50),
            new RaidTargetInfo("busy-uuid-1234", "vm-disk", 48L << 30, 3, true, true, 102, 70, -50),
            new RaidTargetInfo("", "partial", 128L << 30, 2, false, false, 104, 70, -50));

        PacketDataDownloaderSync syncOut = new PacketDataDownloaderSync(
            10,
            64,
            -20,
            "big_rootfs.qcow2",
            raidUuid,
            "Downloading to RAID: big_rootfs.qcow2",
            imgs,
            raids);
        ByteBuf buf2 = Unpooled.buffer();
        syncOut.toBytes(buf2);

        PacketDataDownloaderSync syncIn = new PacketDataDownloaderSync();
        syncIn.fromBytes(buf2);
        assertEquals(raidUuid, syncIn.getActiveTargetId());
        assertEquals(1, syncIn.getImages().size());
        assertEquals(3, syncIn.getRaids().size());

        RaidTargetInfo r0 = syncIn.getRaids().get(0);
        assertEquals(raidUuid, r0.raidUuid);
        assertEquals("storage-1", r0.label);
        assertEquals(192L << 30, r0.capacityBytes);
        assertEquals(3, r0.filledSlots);
        assertTrue(r0.ready);
        assertFalse(r0.inUseByVm);
        assertEquals(100, r0.x);
        assertEquals(70, r0.y);
        assertEquals(-50, r0.z);

        RaidTargetInfo r1 = syncIn.getRaids().get(1);
        assertTrue(r1.inUseByVm);
        assertEquals(48L << 30, r1.capacityBytes);

        RaidTargetInfo r2 = syncIn.getRaids().get(2);
        assertFalse(r2.ready);
        assertEquals(2, r2.filledSlots);

        // Anti-DoS: malicious wire packet claiming 999,999 RAID entries with 0 trailing bytes must NOT OOM
        ByteBuf malicious = Unpooled.buffer();
        malicious.writeInt(0);
        malicious.writeInt(0);
        malicious.writeInt(0);
        ByteBufUtils.writeUTF8String(malicious, "");
        ByteBufUtils.writeUTF8String(malicious, "");
        malicious.writeInt(0); // 0 images
        ByteBufUtils.writeUTF8String(malicious, ""); // activeTargetId
        malicious.writeInt(999_999); // malicious raidCount > MAX_RAIDS (64)
        PacketDataDownloaderSync evilIn = new PacketDataDownloaderSync();
        evilIn.fromBytes(malicious);
        assertEquals(0, evilIn.getRaids().size());

        // Anti-DoS: encoding > MAX_RAIDS clamps cleanly at MAX_RAIDS (64)
        List<RaidTargetInfo> tooMany = new ArrayList<RaidTargetInfo>();
        for (int i = 0; i < 80; i++) {
            tooMany.add(new RaidTargetInfo("uuid-" + i, "r" + i, 12L << 30, 3, true, false, i, 64, 0));
        }
        PacketDataDownloaderSync clampOut = new PacketDataDownloaderSync(0, 0, 0, "", "", "ok", imgs, tooMany);
        ByteBuf clampBuf = Unpooled.buffer();
        clampOut.toBytes(clampBuf);
        PacketDataDownloaderSync clampIn = new PacketDataDownloaderSync();
        clampIn.fromBytes(clampBuf);
        assertEquals(PacketDataDownloaderSync.MAX_RAIDS, clampIn.getRaids().size());
    }

    // -------------------------------------------------------------------------
    // Helpers & Lightweight Mocks
    // -------------------------------------------------------------------------

    /**
     * Plain {@link TileEntity} + {@link IInventory} RAID double (intentionally does NOT implement
     * {@link OcRaidHelper.RaidHostAdapter}) verifying production SRG-remapped {@link IInventory}
     * calls in {@link OcRaidHelper#describeRaid}.
     */
    private static final class PlainIInventoryRaidTile extends TileEntity implements IInventory {

        private final ItemStack[] slots;
        private final Object fsComponent;
        private final Label raidLabel;

        PlainIInventoryRaidTile(String uuid, String initialLabel, int x, int y, int z, ItemStack s0, ItemStack s1,
            ItemStack s2) {
            this.xCoord = x;
            this.yCoord = y;
            this.zCoord = z;
            this.slots = new ItemStack[] { s0, s1, s2 };
            this.fsComponent = createSimpleFsComponent(uuid);
            final String[] box = new String[] { initialLabel };
            this.raidLabel = new Label() {

                @Override
                public String getLabel() {
                    return box[0];
                }

                @Override
                public void setLabel(String value) {
                    box[0] = value;
                }

                @Override
                public void load(net.minecraft.nbt.NBTTagCompound nbt) {}

                @Override
                public void save(net.minecraft.nbt.NBTTagCompound nbt) {}
            };
        }

        @SuppressWarnings("unused")
        public Object filesystem() {
            return fsComponent;
        }

        @SuppressWarnings("unused")
        public Label label() {
            return raidLabel;
        }

        @Override
        public int getSizeInventory() {
            return slots.length;
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return (slot >= 0 && slot < slots.length) ? slots[slot] : null;
        }

        @Override
        public ItemStack decrStackSize(int slot, int amount) {
            return null;
        }

        @Override
        public ItemStack getStackInSlotOnClosing(int slot) {
            return null;
        }

        @Override
        public void setInventorySlotContents(int slot, ItemStack stack) {
            if (slot >= 0 && slot < slots.length) {
                slots[slot] = stack;
            }
        }

        @Override
        public String getInventoryName() {
            return "oc.raid";
        }

        @Override
        public boolean hasCustomInventoryName() {
            return false;
        }

        @Override
        public int getInventoryStackLimit() {
            return 1;
        }

        @Override
        public boolean isUseableByPlayer(EntityPlayer player) {
            return true;
        }

        @Override
        public void openInventory() {}

        @Override
        public void closeInventory() {}

        @Override
        public boolean isItemValidForSlot(int slot, ItemStack stack) {
            return true;
        }
    }

    private static final class ScalaItemsOnlyRaidMock {

        private final Object[] rawItems;
        private final Object fsComponent;

        ScalaItemsOnlyRaidMock(String uuid, ItemStack s0, ItemStack s1, ItemStack s2) {
            this.rawItems = new Object[] { s0, s1, s2 };
            this.fsComponent = createSimpleFsComponent(uuid);
        }

        @SuppressWarnings("unused")
        public Object[] items() {
            return rawItems;
        }

        @SuppressWarnings("unused")
        public Object filesystem() {
            return fsComponent;
        }
    }

    private static Object createSimpleFsComponent(final String uuid) {
        final Node node = (Node) Proxy.newProxyInstance(
            Node.class.getClassLoader(),
            new Class<?>[] { Node.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("address".equals(method.getName())) {
                        return uuid;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
        return new Object() {

            @SuppressWarnings("unused")
            public Node node() {
                return node;
            }
        };
    }

    private static final class FakeRaid implements OcRaidHelper.RaidHostAdapter, Environment {

        private final ItemStack[] slots;
        private String uuid;
        private String label;
        private final int x;
        private final int y;
        private final int z;
        private boolean invalid;

        FakeRaid(String uuid, String label, int x, int y, int z, ItemStack s0, ItemStack s1, ItemStack s2) {
            this.uuid = uuid;
            this.label = label;
            this.x = x;
            this.y = y;
            this.z = z;
            this.slots = new ItemStack[] { s0, s1, s2 };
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

        void removeSlot(int idx) {
            slots[idx] = null;
            uuid = "";
        }

        @Override
        public int getRaidSlotCount() {
            return slots.length;
        }

        @Override
        public ItemStack getRaidStackInSlot(int slot) {
            return (slot >= 0 && slot < slots.length) ? slots[slot] : null;
        }

        @Override
        public String getRaidFsUuid() {
            return uuid;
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
            return x;
        }

        @Override
        public int getRaidY() {
            return y;
        }

        @Override
        public int getRaidZ() {
            return z;
        }

        @Override
        public boolean isRaidInvalid() {
            return invalid;
        }
    }

    private static final class FakeNetwork {

        private final List<Node> nodes = new ArrayList<Node>();
        private final Network proxy;

        FakeNetwork() {
            this.proxy = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object obj, Method method, Object[] args) {
                        if ("nodes".equals(method.getName())) {
                            return new ArrayList<Node>(nodes);
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        Network networkProxy() {
            return proxy;
        }

        void addRaid(final FakeRaid raid) {
            Node node = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object obj, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) {
                            return raid;
                        }
                        if ("network".equals(n)) {
                            return proxy;
                        }
                        if ("address".equals(n)) {
                            return raid.getRaidFsUuid();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
            nodes.add(node);
        }
    }

    private static final class MockEnergy {

        double energy;

        MockEnergy(double initial) {
            this.energy = initial;
        }
    }

    private static ComponentConnector createMockConnector(final MockEnergy energy, final Network network) {
        return (ComponentConnector) Proxy.newProxyInstance(
            ComponentConnector.class.getClassLoader(),
            new Class<?>[] { ComponentConnector.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("network".equals(name)) {
                        return network;
                    }
                    if ("localBuffer".equals(name) || "globalBuffer".equals(name)) {
                        return Double.valueOf(energy.energy);
                    }
                    if ("localBufferSize".equals(name) || "globalBufferSize".equals(name)) {
                        return Double.valueOf(TileEntityDataDownloader.ENERGY_CAPACITY);
                    }
                    if ("tryChangeBuffer".equals(name)) {
                        double delta = ((Double) args[0]).doubleValue();
                        if (delta < 0.0D && energy.energy + delta < -1e-6D) {
                            return Boolean.FALSE;
                        }
                        energy.energy = Math.max(0.0D, Math.min(TileEntityDataDownloader.ENERGY_CAPACITY, energy.energy + delta));
                        return Boolean.TRUE;
                    }
                    if ("address".equals(name)) {
                        return "downloader-node-addr";
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static Component createFakeRaidFsComponent(final FakeRaid raid) {
        final Environment fakeFsEnv = new Environment() {

            @SuppressWarnings("unused")
            public Object host() {
                return raid;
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
        };
        return (Component) Proxy.newProxyInstance(
            Component.class.getClassLoader(),
            new Class<?>[] { Component.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("host".equals(method.getName())) {
                        return fakeFsEnv;
                    }
                    if ("address".equals(method.getName())) {
                        return raid.getRaidFsUuid();
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static Machine createMockMachine() {
        return (Machine) Proxy.newProxyInstance(
            Machine.class.getClassLoader(),
            new Class<?>[] { Machine.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    if ("isRunning".equals(method.getName())) {
                        return Boolean.TRUE;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    @SuppressWarnings("unchecked")
    private static void attachBackendToActiveVm(RiscVArchitecture arch, SparseDiskBlockBackend backend)
        throws Exception {
        Field f = RiscVArchitecture.class.getDeclaredField("virtioBlocks");
        f.setAccessible(true);
        List<VirtioBlockDevice> blocks = (List<VirtioBlockDevice>) f.get(arch);
        RamMemory ram = new RamMemory(64 * 1024);
        PlicDevice plic = new PlicDevice();
        blocks.add(new VirtioBlockDevice(0, ram, plic, backend));
    }

    @SuppressWarnings("unchecked")
    private static void detachBackendFromActiveVm(RiscVArchitecture arch) throws Exception {
        Field f = RiscVArchitecture.class.getDeclaredField("virtioBlocks");
        f.setAccessible(true);
        List<VirtioBlockDevice> blocks = (List<VirtioBlockDevice>) f.get(arch);
        blocks.clear();
    }

    private static Arguments mockArgs(final Object... values) {
        return (Arguments) Proxy.newProxyInstance(
            Arguments.class.getClassLoader(),
            new Class<?>[] { Arguments.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String n = method.getName();
                    if ("count".equals(n)) {
                        return Integer.valueOf(values.length);
                    }
                    if ("checkString".equals(n)) {
                        int idx = ((Integer) args[0]).intValue();
                        return String.valueOf(values[idx]);
                    }
                    if ("optString".equals(n)) {
                        int idx = ((Integer) args[0]).intValue();
                        String def = (String) args[1];
                        return (idx >= 0 && idx < values.length && values[idx] != null) ? String.valueOf(values[idx])
                            : def;
                    }
                    if ("checkAny".equals(n)) {
                        int idx = ((Integer) args[0]).intValue();
                        return (idx >= 0 && idx < values.length) ? values[idx] : null;
                    }
                    return defaultReturn(method.getReturnType());
                }
            });
    }

    private static void tickUntilIdle(TileEntityDataDownloader te, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (te.isBusy() && System.currentTimeMillis() < deadline) {
            te.updateEntity();
            Thread.sleep(5L);
        }
        te.updateEntity();
    }

    private static byte[] createPatternedRawImage(File dst, int sizeBytes) throws IOException {
        byte[] data = new byte[sizeBytes];
        Random rng = new Random(0xC0FFEE18L);
        byte[] chunk = new byte[65536];
        rng.nextBytes(chunk);
        System.arraycopy(chunk, 0, data, 0, Math.min(chunk.length, sizeBytes));
        if (sizeBytes >= 256 * 1024) {
            rng.nextBytes(chunk);
            System.arraycopy(chunk, 0, data, sizeBytes - 65536, 65536);
        }
        FileOutputStream fos = new FileOutputStream(dst);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
        return data;
    }

    private static void runQemuImg(String... args) throws Exception {
        List<String> cmd = new ArrayList<String>();
        cmd.add(QEMU_IMG);
        Collections.addAll(cmd, args);
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true)
            .start();
        int rc = p.waitFor();
        assertEquals("qemu-img failed with exit code " + rc, 0, rc);
    }

    private static int countTempFiles(File dir) {
        File[] files = dir.listFiles();
        if (files == null) {
            return 0;
        }
        int count = 0;
        for (int i = 0; i < files.length; i++) {
            if (files[i].getName()
                .endsWith(".tmp")) {
                count++;
            }
        }
        return count;
    }

    private static Object defaultReturn(Class<?> rt) {
        if (rt == boolean.class) {
            return Boolean.FALSE;
        }
        if (rt == int.class) {
            return Integer.valueOf(0);
        }
        if (rt == long.class) {
            return Long.valueOf(0L);
        }
        if (rt == double.class) {
            return Double.valueOf(0.0D);
        }
        return null;
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (int i = 0; i < children.length; i++) {
                    deleteRecursive(children[i]);
                }
            }
        }
        f.delete();
    }
}
