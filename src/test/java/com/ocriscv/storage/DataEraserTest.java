package com.ocriscv.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileNotFoundException;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ObjectIntIdentityMap;
import net.minecraft.util.RegistryNamespaced;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.optical.gui.OcRiscVGuiHandler;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.storage.PacketDataEraserState.TargetInfo;
import com.ocriscv.storage.TileEntityDataEraser.DeletionResult;
import com.ocriscv.storage.TileEntityDataEraser.EraseResult;

import cpw.mods.fml.common.network.ByteBufUtils;
import cpw.mods.fml.common.registry.GameRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.Arguments;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.network.ComponentConnector;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive verification suite for the Hard Drive Data Eraser ({@code ocriscv:data_eraser}):
 * <ol>
 * <li>Wiping {@link ItemLargeHdd} deletes {@code <world>/opencomputers/<uuid>/} and
 * {@code <world>/ocriscv/disks/<uuid>.svhd*} cleanly, resets label/image/used-bytes NBT,
 * enforces power &amp; confirmation guards, and leaves sibling disks untouched.</li>
 * <li>Wiping vanilla OC {@code HardDiskDrive} deletes {@code opencomputers/<uuid>/},
 * {@code opencomputers/<uuid>.bin}, and {@code ocriscv/disks/<uuid>.svhd} cleanly.</li>
 * <li>Wiping connected OC RAID clears &amp; flushes its live OC {@link FileSystem}, deletes both
 * {@code opencomputers/<raidUuid>/} and {@code ocriscv/disks/<raidUuid>.svhd*}, resets RAID label,
 * and rejects incomplete RAIDs.</li>
 * <li>Running-VM guard ({@link RiscVArchitecture#isDiskInUseByRunningVm}) blocks erasure for
 * mounted HDDs, mounted RAIDs, and RAIDs containing a mounted member HDD while preserving all
 * files and OC energy.</li>
 * <li>Path-traversal UUID rejection and symlink-escape protection refuse unsafe paths without
 * touching files outside {@code opencomputers/} or {@code ocriscv/disks/}.</li>
 * <li>Packet wire round-trip ({@link PacketDataEraserAction} ID {@code 13} &amp;
 * {@link PacketDataEraserState} ID {@code 14}), anti-DoS bounds, GUI ID {@code 5}, and
 * dedicated-server zero-client-import audit.</li>
 * </ol>
 */
public class DataEraserTest {

    private static ItemLargeHdd largeHddItem;
    private static FakeVanillaOcHddItem vanillaHddItem;
    private static Item nonHddItem;

    private File tempRoot;
    private File worldSaveDir;
    private File ocSaveDir;
    private File disksDir;

    @BeforeClass
    public static void setUpClass() {
        try {
            Bootstrap.func_151354_b();
        } catch (Throwable ignored) {}
        try {
            GameRegistry.registerTileEntity(TileEntityDataEraser.class, "ocriscv:data_eraser");
        } catch (IllegalArgumentException ignored) {}

        largeHddItem = new ItemLargeHdd();
        if (Item.getIdFromItem(largeHddItem) < 0) {
            registerTestItemId(largeHddItem, 5122);
        }
        vanillaHddItem = new FakeVanillaOcHddItem(2048, 1); // Tier 2 (2 MB) vanilla OC HDD double
        if (Item.getIdFromItem(vanillaHddItem) < 0) {
            registerTestItemId(vanillaHddItem, 5123);
        }
        nonHddItem = new Item();
        if (Item.getIdFromItem(nonHddItem) < 0) {
            registerTestItemId(nonHddItem, 5124);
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
        tempRoot = Files.createTempDirectory("ocriscv_eraser_test_")
            .toFile();
        worldSaveDir = new File(tempRoot, "world_save");
        ocSaveDir = new File(worldSaveDir, "opencomputers");
        disksDir = new File(new File(worldSaveDir, "ocriscv"), "disks");
        assertTrue(ocSaveDir.mkdirs());
        assertTrue(disksDir.mkdirs());
        TileEntityDataEraser.setWorldSaveDirOverrideForTest(worldSaveDir);
        TileEntityDataEraser.setAdditionalHddItemClassForTest(FakeVanillaOcHddItem.class);
    }

    @After
    public void tearDown() {
        TileEntityDataEraser.setWorldSaveDirOverrideForTest(null);
        TileEntityDataEraser.setAdditionalHddItemClassForTest(null);
        deleteRecursive(tempRoot);
        assertFalse("Temp directory must be cleaned up", tempRoot.exists());
    }

    // -------------------------------------------------------------------------
    // 1. Wiping ItemLargeHdd (Both opencomputers/<uuid>/ and ocriscv/disks/<uuid>.svhd*)
    // -------------------------------------------------------------------------

    @Test
    public void testEraseLargeHddDeletesBothOcDirAndSvhdAndResetsNbt() throws Exception {
        String uuid = UUID.randomUUID()
            .toString();
        String siblingUuid = UUID.randomUUID()
            .toString();

        ItemStack hdd = ItemLargeHdd.createStack(largeHddItem, HddTier.GB_4);
        populateHddNbt(hdd, uuid, "my_alpine", "alpine-rv64.qcow2", 123456L);

        // Populate world-save files for target HDD + unrelated sibling HDD
        File ocDir = new File(ocSaveDir, uuid);
        File ocNested = new File(ocDir, "etc/init.d");
        assertTrue(ocNested.mkdirs());
        writeBytes(new File(ocNested, "rc.lua"), "print('hello')".getBytes(StandardCharsets.UTF_8));
        writeBytes(new File(ocDir, "readme.txt"), new byte[4096]);

        File svhdFile = new File(disksDir, uuid + ".svhd");
        createPopulatedSvhd(svhdFile, HddTier.GB_4.getCapacityBytes(), "ALPINE-ROOTFS-DATA");
        File svhdTmp = new File(disksDir, uuid + ".svhd.tmp");
        File svhdBak = new File(disksDir, uuid + ".svhd.bak");
        File legacyImg = new File(disksDir, uuid + ".img");
        File legacyVhd = new File(disksDir, uuid + ".vhd");
        writeBytes(svhdTmp, new byte[1024]);
        writeBytes(svhdBak, new byte[2048]);
        writeBytes(legacyImg, new byte[512]);
        writeBytes(legacyVhd, new byte[512]);

        File siblingOcDir = new File(ocSaveDir, siblingUuid);
        assertTrue(siblingOcDir.mkdirs());
        File siblingFile = new File(siblingOcDir, "keep.txt");
        writeBytes(siblingFile, "DO-NOT-DELETE".getBytes(StandardCharsets.UTF_8));
        File siblingSvhd = new File(disksDir, siblingUuid + ".svhd");
        createPopulatedSvhd(siblingSvhd, HddTier.MB_128.getCapacityBytes(), "SIBLING-DATA");

        TileEntityDataEraser te = new TileEntityDataEraser();
        MockEnergy energy = new MockEnergy(50.0D); // Too low (< 100 OC)
        FakeNetwork net = new FakeNetwork();
        te.setConnectorForTest(createMockConnector(energy, net.networkProxy()));

        // Slot validation: accepts Large HDD, rejects non-HDD
        assertFalse(te.isItemValidForSlot(TileEntityDataEraser.SLOT_HDD, new ItemStack(nonHddItem)));
        assertTrue(te.isItemValidForSlot(TileEntityDataEraser.SLOT_HDD, hdd));
        te.setInventorySlotContents(TileEntityDataEraser.SLOT_HDD, hdd);
        assertTrue(te.isLoaded());

        // Verify target list reports exact non-zero world-save usage
        List<TargetInfo> targetsBefore = te.buildTargetInfoList();
        assertEquals(1, targetsBefore.size());
        TargetInfo localInfo = targetsBefore.get(0);
        assertFalse(localInfo.isRaid);
        assertTrue(localInfo.present);
        assertTrue(localInfo.ready);
        assertFalse(localInfo.inUseByVm);
        assertEquals(uuid, localInfo.uuid);
        assertEquals("my_alpine", localInfo.label);
        assertEquals(HddTier.GB_4.getCapacityBytes(), localInfo.capacityBytes);
        assertTrue("Expected positive world-save usage", localInfo.worldSaveBytes > 8192L);

        // Unconfirmed GUI request must be refused without touching files
        EraseResult unconfirmed = te.eraseTargetFromGui(TileEntityDataEraser.TARGET_LOCAL_HDD, false);
        assertFalse(unconfirmed.success);
        assertEquals(TileEntityDataEraser.STATUS_KEY_UNCONFIRMED, unconfirmed.statusKey);
        assertTrue(svhdFile.isFile());
        assertTrue(ocDir.isDirectory());

        // Insufficient power must be refused without touching files
        EraseResult lowPower = te.eraseTargetFromGui(TileEntityDataEraser.TARGET_LOCAL_HDD, true);
        assertFalse(lowPower.success);
        assertEquals(TileEntityDataEraser.STATUS_KEY_NO_POWER, lowPower.statusKey);
        assertEquals(50.0D, energy.energy, 1e-6D);
        assertTrue(svhdFile.isFile());
        assertTrue(ocDir.isDirectory());

        // Supply power and execute confirmed erase!
        energy.energy = 500.0D;
        EraseResult res = te.eraseTargetFromGui(TileEntityDataEraser.TARGET_LOCAL_HDD, true);
        assertTrue("Expected erase success, got: " + res.message, res.success);
        assertEquals(TileEntityDataEraser.STATUS_KEY_ERASED_HDD, res.statusKey);
        assertEquals(400.0D, energy.energy, 1e-6D);
        assertTrue(res.freedBytes > 8192L);
        assertTrue(te.isActivelyErasing());

        // Active flash ticks down cleanly back to idle
        for (int i = 0; i < TileEntityDataEraser.ACTIVE_FLASH_TICKS; i++) {
            te.updateEntity();
        }
        assertFalse(te.isActivelyErasing());

        // Verify ALL world-save artifacts for target UUID are gone
        assertFalse("opencomputers/<uuid> dir must be deleted", ocDir.exists());
        assertFalse(".svhd must be deleted", svhdFile.exists());
        assertFalse(".svhd.tmp must be deleted", svhdTmp.exists());
        assertFalse(".svhd.bak must be deleted", svhdBak.exists());
        assertFalse(".img must be deleted", legacyImg.exists());
        assertFalse(".vhd must be deleted", legacyVhd.exists());
        assertEquals(0L, TileEntityDataEraser.computeWorldSaveUsageBytes(worldSaveDir, uuid));

        // Verify sibling HDD files are 100% untouched
        assertTrue("Sibling opencomputers file must remain intact", siblingFile.isFile());
        assertTrue("Sibling .svhd must remain intact", siblingSvhd.isFile());

        // Verify post-erase HDD NBT state is cleanly reset while preserving clean UUID
        ItemStack wiped = te.getStackInSlot(TileEntityDataEraser.SLOT_HDD);
        assertNotNull(wiped);
        assertNull("Label must be cleared", DriverLargeHdd.getLabel(wiped));
        assertNull("Image name must be cleared", DriverLargeHdd.getImageName(wiped));
        assertEquals("Cached fs.capacity.used must be cleared", -1L, DriverLargeHdd.getUsedBytes(wiped));
        assertEquals("Clean node.address UUID should be preserved", uuid, DriverLargeHdd.getAddress(wiped));
    }

    // -------------------------------------------------------------------------
    // 2. Wiping Vanilla OC HardDiskDrive (Managed dir, Unmanaged .bin, & .svhd)
    // -------------------------------------------------------------------------

    @Test
    public void testEraseVanillaOcHardDiskDriveDeletesOcDirUnmanagedBinAndSvhd() throws Exception {
        String uuid = UUID.randomUUID()
            .toString();
        ItemStack vanillaHdd = new ItemStack(vanillaHddItem, 1, 0);
        populateHddNbt(vanillaHdd, uuid, "openos_disk", null, 32768L);
        vanillaHdd.getTagCompound()
            .setString(DriverLargeHdd.LABEL_TAG, "openos_disk");

        assertTrue(TileEntityDataEraser.isSupportedHdd(vanillaHdd));
        assertTrue(TileEntityDataEraser.isVanillaOcHardDiskDrive(vanillaHdd));
        assertEquals(2L * 1024L * 1024L, TileEntityDataEraser.computeHddCapacityBytes(vanillaHdd));
        assertEquals(2, TileEntityDataEraser.resolveHddDisplayTier(vanillaHdd));

        File ocDir = new File(ocSaveDir, uuid);
        assertTrue(ocDir.mkdirs());
        writeBytes(new File(ocDir, "init.lua"), "return 0".getBytes(StandardCharsets.UTF_8));
        File unmanagedBin = new File(ocSaveDir, uuid + ".bin");
        writeBytes(unmanagedBin, new byte[4096]);
        File svhdFile = new File(disksDir, uuid + ".svhd");
        createPopulatedSvhd(svhdFile, 2L * 1024L * 1024L, "VANILLA-OC-HDD-DATA");

        TileEntityDataEraser te = new TileEntityDataEraser();
        MockEnergy energy = new MockEnergy(1000.0D);
        te.setConnectorForTest(createMockConnector(energy, new FakeNetwork().networkProxy()));
        te.setInventorySlotContents(TileEntityDataEraser.SLOT_HDD, vanillaHdd);

        EraseResult res = te.eraseTarget(TileEntityDataEraser.TARGET_LOCAL_HDD);
        assertTrue("Expected vanilla HDD erase success, got: " + res.message, res.success);
        assertFalse("Vanilla HDD opencomputers/<uuid> dir must be deleted", ocDir.exists());
        assertFalse("Vanilla HDD unmanaged <uuid>.bin must be deleted", unmanagedBin.exists());
        assertFalse("Vanilla HDD .svhd must be deleted", svhdFile.exists());
        assertEquals(0L, TileEntityDataEraser.computeWorldSaveUsageBytes(worldSaveDir, uuid));

        assertNull(TileEntityDataEraser.readHddLabel(vanillaHdd));
        assertFalse(
            vanillaHdd.getTagCompound()
                .hasKey(DriverLargeHdd.LABEL_TAG));
        assertEquals(-1L, DriverLargeHdd.getUsedBytes(vanillaHdd));
        assertEquals(uuid, TileEntityDataEraser.readHddAddress(vanillaHdd));
    }

    // -------------------------------------------------------------------------
    // 3. Wiping Connected OC RAID (Live OC FileSystem + World-Save + Label)
    // -------------------------------------------------------------------------

    @Test
    @SuppressWarnings("unchecked")
    public void testEraseConnectedOcRaidDeletesWorldSaveClearsLiveFsAndResetsLabel() throws Exception {
        String raidUuid = UUID.randomUUID()
            .toString();
        FakeBufferedOcFileSystem liveFs = new FakeBufferedOcFileSystem();
        liveFs.addFile("readme.txt", "hello raid".getBytes(StandardCharsets.UTF_8));
        liveFs.addFile("etc/fstab", "/dev/vda / ext4".getBytes(StandardCharsets.UTF_8));
        liveFs.addFile("bin/init", new byte[2048]);
        assertTrue(liveFs.spaceUsed() > 0L);

        FakeRaid readyRaid = new FakeRaid(
            raidUuid,
            "prod_array",
            10,
            64,
            20,
            liveFs,
            ItemLargeHdd.createStack(largeHddItem, HddTier.GB_16),
            ItemLargeHdd.createStack(largeHddItem, HddTier.GB_16),
            ItemLargeHdd.createStack(largeHddItem, HddTier.GB_16));

        String incompleteUuid = UUID.randomUUID()
            .toString();
        FakeRaid incompleteRaid = new FakeRaid(
            incompleteUuid,
            "half_raid",
            12,
            64,
            20,
            null,
            ItemLargeHdd.createStack(largeHddItem, HddTier.GB_4),
            ItemLargeHdd.createStack(largeHddItem, HddTier.GB_4),
            null);

        File raidOcDir = new File(ocSaveDir, raidUuid);
        File raidOcSub = new File(raidOcDir, "etc");
        assertTrue(raidOcSub.mkdirs());
        writeBytes(new File(raidOcSub, "fstab"), "/dev/vda /".getBytes(StandardCharsets.UTF_8));

        File raidSvhd = new File(disksDir, raidUuid + ".svhd");
        createPopulatedSvhd(raidSvhd, 48L << 30, "RAID-48G-SUPERBLOCK");
        File raidSvhdBak = new File(disksDir, raidUuid + ".svhd.bak");
        writeBytes(raidSvhdBak, new byte[1024]);

        FakeNetwork net = new FakeNetwork();
        net.addRaid(readyRaid);
        net.addRaid(incompleteRaid);

        TileEntityDataEraser te = new TileEntityDataEraser();
        MockEnergy energy = new MockEnergy(2000.0D);
        te.setConnectorForTest(createMockConnector(energy, net.networkProxy()));

        // Local slot 0 is intentionally EMPTY
        assertNull(te.getStackInSlot(TileEntityDataEraser.SLOT_HDD));

        // Verify listTargets() OC callback lists local HDD + both connected RAIDs
        Object[] listed = te.listTargets(null, null);
        assertEquals(1, listed.length);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) listed[0];
        assertEquals(3, rows.size());
        assertEquals("local_hdd", rows.get(0)
            .get("type"));
        assertEquals(Boolean.FALSE, rows.get(0)
            .get("present"));
        assertEquals("raid", rows.get(1)
            .get("type"));
        assertEquals(raidUuid, rows.get(1)
            .get("id"));
        assertEquals(Long.valueOf(48L << 30), rows.get(1)
            .get("capacity"));
        assertTrue(((Long) rows.get(1).get("worldSaveBytes")).longValue() > 0L);

        // Incomplete RAID must be refused cleanly
        EraseResult incRes = te.eraseTarget(incompleteUuid);
        assertFalse(incRes.success);
        assertEquals(TileEntityDataEraser.STATUS_KEY_RAID_INCOMPLETE, incRes.statusKey);

        // Erase ready RAID via OC callback erase(raidUuid)
        Object[] cbRes = te.erase(null, mockArgs(raidUuid));
        assertEquals(Boolean.TRUE, cbRes[0]);
        assertTrue(((Long) cbRes[2]).longValue() > 0L);

        // Verify live OC RAID filesystem was closed, emptied, and flushed!
        assertTrue("Live RAID FS close() must be called", liveFs.closed);
        assertTrue("Live RAID Buffered saveFiles() must be called", liveFs.saveFilesCalled);
        assertEquals("Live RAID FS must report 0 bytes used", 0L, liveFs.spaceUsed());
        assertEquals("Live RAID FS root must be empty", 0, liveFs.list("").length);

        // Verify world-save files deleted completely while preserving empty opencomputers/<raidUuid>/ directory
        assertTrue("RAID opencomputers/<raidUuid> directory must remain as empty dir", raidOcDir.isDirectory());
        assertEquals("RAID opencomputers/<raidUuid> must be empty", 0, raidOcDir.list().length);
        assertFalse("RAID .svhd must be deleted", raidSvhd.exists());
        assertFalse("RAID .svhd.bak must be deleted", raidSvhdBak.exists());
        assertEquals(0L, TileEntityDataEraser.computeWorldSaveUsageBytes(worldSaveDir, raidUuid));

        // Verify RAID label was reset cleanly to factory default
        assertEquals(TileEntityDataEraser.DEFAULT_RAID_LABEL, readyRaid.getRaidLabel());

        // Verify getStatus() callback
        Map<String, Object> st = (Map<String, Object>) te.getStatus(null, null)[0];
        assertEquals(Integer.valueOf(2), st.get("raidCount"));
        assertEquals(Double.valueOf(1900.0D), st.get("energy"));
    }

    // -------------------------------------------------------------------------
    // 4. Running-VM Guard Blocks HDD, RAID, and RAID Member Disk Erasure
    // -------------------------------------------------------------------------

    @Test
    public void testRunningVmGuardBlocksHddAndRaidAndMemberDiskErasure() throws Exception {
        String hddUuid = UUID.randomUUID()
            .toString();
        ItemStack hdd = ItemLargeHdd.createStack(largeHddItem, HddTier.MB_512);
        populateHddNbt(hdd, hddUuid, "live_vm_hdd", "linux.raw", 65536L);

        File hddOcDir = new File(ocSaveDir, hddUuid);
        assertTrue(hddOcDir.mkdirs());
        File hddOcFile = new File(hddOcDir, "boot.lua");
        writeBytes(hddOcFile, "os.execute()".getBytes(StandardCharsets.UTF_8));
        File hddSvhd = new File(disksDir, hddUuid + ".svhd");
        createPopulatedSvhd(hddSvhd, HddTier.MB_512.getCapacityBytes(), "RUNNING-VM-HDD-PAYLOAD");

        String raidUuid = UUID.randomUUID()
            .toString();
        String memberUuid = UUID.randomUUID()
            .toString();
        ItemStack member0 = ItemLargeHdd.createStack(largeHddItem, HddTier.GB_4);
        populateHddNbt(member0, memberUuid, "member0", null, 0L);

        FakeBufferedOcFileSystem raidFs = new FakeBufferedOcFileSystem();
        raidFs.addFile("data.bin", new byte[1024]);
        FakeRaid raid = new FakeRaid(
            raidUuid,
            "vm_raid",
            5,
            65,
            5,
            raidFs,
            member0,
            ItemLargeHdd.createStack(largeHddItem, HddTier.GB_4),
            ItemLargeHdd.createStack(largeHddItem, HddTier.GB_4));

        File raidOcDir = new File(ocSaveDir, raidUuid);
        assertTrue(raidOcDir.mkdirs());
        File raidOcFile = new File(raidOcDir, "state.dat");
        writeBytes(raidOcFile, "RAID-LIVE".getBytes(StandardCharsets.UTF_8));
        File raidSvhd = new File(disksDir, raidUuid + ".svhd");
        createPopulatedSvhd(raidSvhd, 12L << 30, "RUNNING-VM-RAID-PAYLOAD");

        FakeNetwork net = new FakeNetwork();
        net.addRaid(raid);

        TileEntityDataEraser te = new TileEntityDataEraser();
        MockEnergy energy = new MockEnergy(2000.0D);
        te.setConnectorForTest(createMockConnector(energy, net.networkProxy()));
        te.setInventorySlotContents(TileEntityDataEraser.SLOT_HDD, hdd);

        // 4a. Mount local HDD .svhd on a running RiscVArchitecture -> erasure MUST be blocked!
        Machine mockMachine = createMockMachine();
        RiscVArchitecture activeVm = new RiscVArchitecture(mockMachine);
        SparseDiskBlockBackend hddBackend = new SparseDiskBlockBackend(hddSvhd, HddTier.MB_512.getCapacityBytes(), false);
        try {
            attachBackendToActiveVm(activeVm, hddBackend);
            assertTrue(RiscVArchitecture.isDiskInUseByRunningVm(hddUuid, hddSvhd));

            List<TargetInfo> infos = te.buildTargetInfoList();
            assertTrue("Local HDD must report inUseByVm=true", infos.get(0).inUseByVm);

            EraseResult blockedHdd = te.eraseTarget(TileEntityDataEraser.TARGET_LOCAL_HDD);
            assertFalse("Running VM must block HDD erasure", blockedHdd.success);
            assertEquals(TileEntityDataEraser.STATUS_KEY_VM_IN_USE, blockedHdd.statusKey);
            assertTrue(blockedHdd.message.contains("in use by a running VM"));
            assertEquals("Energy must not be deducted on refusal", 2000.0D, energy.energy, 1e-6D);
            assertTrue("HDD .svhd must stay intact", hddSvhd.isFile());
            assertTrue("HDD opencomputers file must stay intact", hddOcFile.isFile());
            assertEquals("live_vm_hdd", DriverLargeHdd.getLabel(hdd));
        } finally {
            detachBackendFromActiveVm(activeVm);
            hddBackend.close();
            activeVm.close();
        }

        // 4b. Mount RAID .svhd on a running RiscVArchitecture -> RAID erasure MUST be blocked!
        RiscVArchitecture raidVm = new RiscVArchitecture(createMockMachine());
        SparseDiskBlockBackend raidBackend = new SparseDiskBlockBackend(raidSvhd, 12L << 30, false);
        try {
            attachBackendToActiveVm(raidVm, raidBackend);
            assertTrue(RiscVArchitecture.isDiskInUseByRunningVm(raidUuid, raidSvhd));

            List<TargetInfo> infos = te.buildTargetInfoList();
            assertTrue("Connected RAID must report inUseByVm=true", infos.get(1).inUseByVm);

            EraseResult blockedRaid = te.eraseTarget(raidUuid);
            assertFalse("Running VM must block RAID erasure", blockedRaid.success);
            assertEquals(TileEntityDataEraser.STATUS_KEY_VM_IN_USE, blockedRaid.statusKey);
            assertEquals(2000.0D, energy.energy, 1e-6D);
            assertTrue("RAID .svhd must stay intact", raidSvhd.isFile());
            assertTrue("RAID opencomputers file must stay intact", raidOcFile.isFile());
            assertFalse("Live RAID FS must NOT be cleared when blocked", raidFs.closed);
            assertEquals("vm_raid", raid.getRaidLabel());
        } finally {
            detachBackendFromActiveVm(raidVm);
            raidBackend.close();
            raidVm.close();
        }

        // 4c. Mount a RAID member disk UUID -> RAID erasure MUST ALSO be blocked!
        File memberSvhd = new File(disksDir, memberUuid + ".svhd");
        createPopulatedSvhd(memberSvhd, HddTier.GB_4.getCapacityBytes(), "MEMBER-IN-USE");
        RiscVArchitecture memberVm = new RiscVArchitecture(createMockMachine());
        SparseDiskBlockBackend memberBackend = new SparseDiskBlockBackend(
            memberSvhd,
            HddTier.GB_4.getCapacityBytes(),
            false);
        try {
            attachBackendToActiveVm(memberVm, memberBackend);
            EraseResult blockedMember = te.eraseTarget(raidUuid);
            assertFalse("Running VM using RAID member disk must block RAID erasure", blockedMember.success);
            assertEquals(TileEntityDataEraser.STATUS_KEY_VM_IN_USE, blockedMember.statusKey);
            assertTrue(raidSvhd.isFile());
        } finally {
            detachBackendFromActiveVm(memberVm);
            memberBackend.close();
            memberVm.close();
        }

        // 4d. Once all VMs detach, erasure succeeds immediately!
        assertFalse(RiscVArchitecture.isDiskInUseByRunningVm(hddUuid, hddSvhd));
        EraseResult afterStop = te.eraseTarget(TileEntityDataEraser.TARGET_LOCAL_HDD);
        assertTrue("HDD erase should succeed once VM releases disk", afterStop.success);
        assertFalse(hddSvhd.exists());
        assertFalse(hddOcDir.exists());
    }

    // -------------------------------------------------------------------------
    // 5. Path-Traversal UUID Rejection & Symlink Escape Safety
    // -------------------------------------------------------------------------

    @Test
    public void testPathTraversalUuidAndSymlinkEscapeRejection() throws Exception {
        // Strict regex validation
        assertTrue(TileEntityDataEraser.isSafeUuid("7b30549a-af11-44cd-af8c-33ccc52d484d"));
        assertTrue(TileEntityDataEraser.isSafeUuid("ABCDEF01-2345-6789-ABCD-EF0123456789"));
        assertFalse(TileEntityDataEraser.isSafeUuid(null));
        assertFalse(TileEntityDataEraser.isSafeUuid(""));
        assertFalse(TileEntityDataEraser.isSafeUuid("."));
        assertFalse(TileEntityDataEraser.isSafeUuid(".."));
        assertFalse(TileEntityDataEraser.isSafeUuid("../outside"));
        assertFalse(TileEntityDataEraser.isSafeUuid("../../etc/passwd"));
        assertFalse(TileEntityDataEraser.isSafeUuid("abc/def"));
        assertFalse(TileEntityDataEraser.isSafeUuid("abc\\def"));
        assertFalse(TileEntityDataEraser.isSafeUuid("-leading-dash"));
        assertFalse(TileEntityDataEraser.isSafeUuid("uuid with spaces"));
        assertFalse(TileEntityDataEraser.isSafeUuid("zzzzzzzz-0000-0000-0000-000000000000"));

        // Outside sentinel files that must NEVER be touched
        File outsideDir = new File(tempRoot, "outside_secret");
        assertTrue(outsideDir.mkdirs());
        File outsideFile = new File(outsideDir, "precious.txt");
        writeBytes(outsideFile, "TOP-SECRET".getBytes(StandardCharsets.UTF_8));
        File levelDat = new File(worldSaveDir, "level.dat");
        writeBytes(levelDat, "WORLD-LEVEL-DAT".getBytes(StandardCharsets.UTF_8));

        // Direct traversal attempts via deleteWorldSaveDataForUuid
        DeletionResult trav1 = TileEntityDataEraser.deleteWorldSaveDataForUuid(worldSaveDir, "../level.dat");
        assertFalse(trav1.allDeleted);
        assertEquals(0, trav1.deletedFiles);
        assertTrue(levelDat.isFile());

        DeletionResult trav2 = TileEntityDataEraser.deleteWorldSaveDataForUuid(worldSaveDir, "../../outside_secret");
        assertFalse(trav2.allDeleted);
        assertEquals(0, trav2.deletedFiles);
        assertTrue(outsideFile.isFile());

        // Malicious traversal UUID injected into HDD NBT must be refused by TileEntityDataEraser
        ItemStack evilHdd = ItemLargeHdd.createStack(largeHddItem, HddTier.MB_128);
        populateHddNbt(evilHdd, "../level.dat", "evil", null, 0L);

        TileEntityDataEraser te = new TileEntityDataEraser();
        MockEnergy energy = new MockEnergy(1000.0D);
        te.setConnectorForTest(createMockConnector(energy, new FakeNetwork().networkProxy()));
        te.setInventorySlotContents(TileEntityDataEraser.SLOT_HDD, evilHdd);

        EraseResult evilRes = te.eraseTarget(TileEntityDataEraser.TARGET_LOCAL_HDD);
        assertFalse("Path-traversal HDD UUID must be rejected", evilRes.success);
        assertEquals(TileEntityDataEraser.STATUS_KEY_INVALID_UUID, evilRes.statusKey);
        assertEquals("Energy must not be deducted on invalid UUID", 1000.0D, energy.energy, 1e-6D);
        assertTrue(levelDat.isFile());

        // Malicious traversal RAID target ID must be rejected immediately
        EraseResult evilRaidRes = te.eraseTarget("../../outside_secret");
        assertFalse("Path-traversal RAID targetId must be rejected", evilRaidRes.success);
        assertEquals(TileEntityDataEraser.STATUS_KEY_INVALID_UUID, evilRaidRes.statusKey);
        assertTrue(outsideFile.isFile());

        // Symlink inside opencomputers/<validUuid> pointing outside worldSaveDir must NOT delete target!
        String symlinkUuid = UUID.randomUUID()
            .toString();
        File symlinkInOc = new File(ocSaveDir, symlinkUuid);
        Files.createSymbolicLink(symlinkInOc.toPath(), outsideDir.toPath());
        assertFalse(TileEntityDataEraser.isStrictlyInsideDirectory(ocSaveDir, symlinkInOc));

        DeletionResult symRes = TileEntityDataEraser.deleteWorldSaveDataForUuid(worldSaveDir, symlinkUuid);
        assertFalse("Symlink escaping opencomputers/ must be rejected", symRes.allDeleted);
        assertTrue("Target behind symlink must remain untouched", outsideFile.isFile());
    }

    // -------------------------------------------------------------------------
    // 6. Packet Wire Round-Trip, Anti-DoS Bounds, Coordinated IDs & Server Safety
    // -------------------------------------------------------------------------

    @Test
    public void testPacketsRoundTripAntiDosBoundsCoordinatedIdsAndServerSafety() throws Exception {
        // Coordinated IDs (zero conflict with existing IDs 0..12 and GUI IDs 1..4)
        assertEquals(5, OcRiscVGuiHandler.GUI_DATA_ERASER);
        assertEquals(13, PacketDataEraserAction.PACKET_ID);
        assertEquals(14, PacketDataEraserState.PACKET_ID);

        // PacketDataEraserAction round-trip (confirmed erase)
        String raidUuid = UUID.randomUUID()
            .toString();
        PacketDataEraserAction actOut = new PacketDataEraserAction(
            PacketDataEraserAction.ACTION_ERASE,
            12,
            68,
            -34,
            raidUuid,
            true);
        ByteBuf buf1 = Unpooled.buffer();
        actOut.toBytes(buf1);
        PacketDataEraserAction actIn = new PacketDataEraserAction();
        actIn.fromBytes(buf1);
        assertEquals(PacketDataEraserAction.ACTION_ERASE, actIn.getAction());
        assertEquals(12, actIn.getX());
        assertEquals(68, actIn.getY());
        assertEquals(-34, actIn.getZ());
        assertEquals(raidUuid, actIn.getTargetId());
        assertTrue(actIn.isConfirmed());
        buf1.release();

        // Action packet anti-DoS clamping & malformed VarInt tail discard
        StringBuilder oversized = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            oversized.append('a');
        }
        PacketDataEraserAction clamped = new PacketDataEraserAction(
            PacketDataEraserAction.ACTION_REFRESH,
            1,
            2,
            3,
            oversized.toString(),
            false);
        assertEquals(
            PacketDataEraserAction.MAX_TARGET_ID_LEN,
            clamped.getTargetId()
                .length());
        assertFalse(clamped.isConfirmed());

        ByteBuf malformedAct = Unpooled.buffer();
        malformedAct.writeByte(PacketDataEraserAction.ACTION_ERASE);
        malformedAct.writeInt(1);
        malformedAct.writeInt(2);
        malformedAct.writeInt(3);
        ByteBufUtils.writeVarInt(malformedAct, 4096, 2); // exceeds MAX_TARGET_ID_LEN * 4
        malformedAct.writeByte(1); // trailing byte that must be discarded
        PacketDataEraserAction decodedBad = new PacketDataEraserAction();
        decodedBad.fromBytes(malformedAct);
        assertEquals("", decodedBad.getTargetId());
        assertFalse("Malformed packet must not decode confirmed=true from garbage tail", decodedBad.isConfirmed());
        malformedAct.release();

        // PacketDataEraserState round-trip with Local HDD + multiple connected RAIDs
        String hddUuid = UUID.randomUUID()
            .toString();
        List<TargetInfo> targets = Arrays.asList(
            new TargetInfo(
                false,
                "",
                "Large HDD (16 GB)",
                "debian",
                "Tier 3 / 16 GB",
                hddUuid,
                16L << 30,
                14L * 1024L * 1024L,
                1,
                true,
                true,
                false,
                0,
                0,
                0),
            new TargetInfo(
                true,
                raidUuid,
                "RAID #1",
                "cluster",
                "3/3 HDDs / 192.00 GB",
                raidUuid,
                192L << 30,
                512L * 1024L * 1024L,
                3,
                true,
                true,
                true,
                100,
                70,
                -40));

        PacketDataEraserState stateOut = new PacketDataEraserState(
            12,
            68,
            -34,
            1850,
            2000,
            true,
            TileEntityDataEraser.STATUS_KEY_ERASED_HDD,
            "14.0 MB",
            "Erased HDD cleanly (freed 14.0 MB)",
            targets);
        ByteBuf buf2 = Unpooled.buffer();
        stateOut.toBytes(buf2);

        PacketDataEraserState stateIn = new PacketDataEraserState();
        stateIn.fromBytes(buf2);
        assertEquals(12, stateIn.getX());
        assertEquals(68, stateIn.getY());
        assertEquals(-34, stateIn.getZ());
        assertEquals(1850, stateIn.getEnergyStored());
        assertEquals(2000, stateIn.getEnergyCapacity());
        assertTrue(stateIn.isActive());
        assertEquals(TileEntityDataEraser.STATUS_KEY_ERASED_HDD, stateIn.getStatusKey());
        assertEquals("14.0 MB", stateIn.getStatusArg());
        assertEquals("Erased HDD cleanly (freed 14.0 MB)", stateIn.getStatusFallback());
        assertEquals(2, stateIn.getTargets().size());

        TargetInfo t0 = stateIn.getTargets().get(0);
        assertFalse(t0.isRaid);
        assertEquals("Large HDD (16 GB)", t0.displayName);
        assertEquals("debian", t0.label);
        assertEquals(hddUuid, t0.uuid);
        assertEquals(16L << 30, t0.capacityBytes);
        assertEquals(14L * 1024L * 1024L, t0.worldSaveBytes);
        assertTrue(t0.present);
        assertTrue(t0.ready);
        assertFalse(t0.inUseByVm);

        TargetInfo t1 = stateIn.getTargets().get(1);
        assertTrue(t1.isRaid);
        assertEquals(raidUuid, t1.targetId);
        assertEquals("RAID #1", t1.displayName);
        assertEquals("cluster", t1.label);
        assertEquals(192L << 30, t1.capacityBytes);
        assertEquals(512L * 1024L * 1024L, t1.worldSaveBytes);
        assertEquals(3, t1.filledSlots);
        assertTrue(t1.inUseByVm);
        assertEquals(100, t1.rx);
        assertEquals(70, t1.ry);
        assertEquals(-40, t1.rz);
        buf2.release();

        // Anti-DoS: malicious state packet claiming 999,999 targets with 0 bytes must NOT OOM
        ByteBuf evilState = Unpooled.buffer();
        evilState.writeInt(0);
        evilState.writeInt(0);
        evilState.writeInt(0);
        evilState.writeInt(0);
        evilState.writeInt(2000);
        evilState.writeByte(0);
        ByteBufUtils.writeUTF8String(evilState, "k");
        ByteBufUtils.writeUTF8String(evilState, "");
        ByteBufUtils.writeUTF8String(evilState, "evil");
        evilState.writeInt(999_999);
        PacketDataEraserState evilDecoded = new PacketDataEraserState();
        evilDecoded.fromBytes(evilState);
        assertEquals(0, evilDecoded.getTargets().size());
        evilState.release();

        // Anti-DoS: truncated Action & State packets (including truncated VarInt) must NEVER throw
        ByteBuf emptyBuf = Unpooled.buffer();
        PacketDataEraserAction emptyAct = new PacketDataEraserAction();
        emptyAct.fromBytes(emptyBuf);
        assertFalse(emptyAct.isConfirmed());
        assertEquals("", emptyAct.getTargetId());
        PacketDataEraserState emptyState = new PacketDataEraserState();
        emptyState.fromBytes(emptyBuf);
        assertEquals(0, emptyState.getTargets().size());
        emptyBuf.release();

        ByteBuf truncVarInt = Unpooled.buffer();
        truncVarInt.writeByte(PacketDataEraserAction.ACTION_ERASE);
        truncVarInt.writeInt(1);
        truncVarInt.writeInt(2);
        truncVarInt.writeInt(3);
        truncVarInt.writeByte(0x80); // truncated multi-byte VarInt
        PacketDataEraserAction truncAct = new PacketDataEraserAction();
        truncAct.fromBytes(truncVarInt);
        assertFalse(truncAct.isConfirmed());
        assertEquals("", truncAct.getTargetId());
        truncVarInt.release();

        // Dedicated-server safety audit: ZERO net.minecraft.client.* or org.lwjgl.* imports!
        String[] serverSafeSources = new String[] { "src/main/java/com/ocriscv/storage/BlockDataEraser.java",
            "src/main/java/com/ocriscv/storage/TileEntityDataEraser.java",
            "src/main/java/com/ocriscv/storage/ContainerDataEraser.java",
            "src/main/java/com/ocriscv/storage/PacketDataEraserAction.java",
            "src/main/java/com/ocriscv/storage/PacketDataEraserState.java",
            "src/main/java/com/ocriscv/OcRiscVMod.java",
            "src/main/java/com/ocriscv/optical/gui/OcRiscVGuiHandler.java" };
        for (int i = 0; i < serverSafeSources.length; i++) {
            File srcFile = new File(serverSafeSources[i]);
            assertTrue("Expected source file: " + serverSafeSources[i], srcFile.isFile());
            String src = new String(Files.readAllBytes(srcFile.toPath()), StandardCharsets.UTF_8);
            assertFalse(
                "Forbidden net.minecraft.client import in " + serverSafeSources[i],
                src.contains("import net.minecraft.client."));
            assertFalse("Forbidden org.lwjgl import in " + serverSafeSources[i], src.contains("import org.lwjgl."));
        }
    }

    @Test
    public void testEraseConnectedRaidPreservesEmptyOcDirectoryForOnItemRemoved() throws Exception {
        String raidUuid = UUID.randomUUID()
            .toString();
        File ocDir = new File(ocSaveDir, raidUuid);
        File ocFile = new File(ocDir, "file.txt");
        writeBytes(ocFile, "raid-payload-bytes".getBytes(StandardCharsets.UTF_8));
        File svhdFile = new File(disksDir, raidUuid + ".svhd");
        createPopulatedSvhd(svhdFile, 8L * 1024L * 1024L, "RAID-SVHD-DATA");

        FakeBufferedOcFileSystem liveFs = new FakeBufferedOcFileSystem();
        liveFs.addFile("file.txt", "raid-payload-bytes".getBytes(StandardCharsets.UTF_8));

        ItemStack h0 = ItemLargeHdd.createStack(largeHddItem, HddTier.MB_128);
        ItemStack h1 = ItemLargeHdd.createStack(largeHddItem, HddTier.MB_128);
        ItemStack h2 = ItemLargeHdd.createStack(largeHddItem, HddTier.MB_128);
        FakeRaid raid = new FakeRaid(raidUuid, "cluster", 10, 64, 10, liveFs, h0, h1, h2);

        FakeNetwork net = new FakeNetwork();
        net.addRaid(raid);

        TileEntityDataEraser te = new TileEntityDataEraser();
        MockEnergy energy = new MockEnergy(1000.0D);
        te.setConnectorForTest(createMockConnector(energy, net.networkProxy()));

        EraseResult res = te.eraseTarget(raidUuid);
        assertTrue("Connected RAID erase must succeed: " + res.message, res.success);
        assertFalse("File inside opencomputers/<uuid>/ must be deleted", ocFile.exists());
        assertFalse("RAID .svhd file must be deleted", svhdFile.exists());
        assertEquals(
            "World save usage bytes must be 0 after RAID erase",
            0L,
            TileEntityDataEraser.computeWorldSaveUsageBytes(worldSaveDir, raidUuid));
        assertTrue(
            "Empty opencomputers/<uuid>/ directory must still exist so OC Raid.onItemRemoved() list('/') does not throw FileNotFoundException",
            ocDir.isDirectory());
        String[] remaining = ocDir.list();
        assertNotNull(remaining);
        assertEquals("opencomputers/<uuid>/ directory must be empty", 0, remaining.length);
    }

    // -------------------------------------------------------------------------
    // Helpers & Lightweight Mocks
    // -------------------------------------------------------------------------

    private static void populateHddNbt(ItemStack stack, String uuid, String label, String imageName, long usedBytes) {
        NBTTagCompound data = DriverLargeHdd.getOrCreateDataTag(stack);
        if (uuid != null) {
            NBTTagCompound node = new NBTTagCompound();
            node.setString(DriverLargeHdd.ADDRESS_TAG, uuid);
            data.setTag(DriverLargeHdd.NODE_TAG, node);
        }
        if (label != null) {
            DriverLargeHdd.setLabel(stack, label);
        }
        if (imageName != null) {
            DriverLargeHdd.setImageName(stack, imageName);
        }
        if (usedBytes >= 0L) {
            NBTTagCompound fs = new NBTTagCompound();
            fs.setLong(DriverLargeHdd.CAPACITY_USED_TAG, usedBytes);
            data.setTag(DriverLargeHdd.FS_TAG, fs);
        }
    }

    private static void createPopulatedSvhd(File svhdFile, long capacityBytes, String payload) throws IOException {
        SparseDiskBlockBackend backend = new SparseDiskBlockBackend(svhdFile, capacityBytes, false, 4);
        try {
            byte[] bytes = payload.getBytes(StandardCharsets.US_ASCII);
            backend.write(0L, bytes, 0, bytes.length);
            backend.flushSync();
        } finally {
            backend.close();
        }
    }

    private static void writeBytes(File f, byte[] data) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) {
            parent.mkdirs();
        }
        FileOutputStream fos = new FileOutputStream(f);
        try {
            fos.write(data);
        } finally {
            fos.close();
        }
    }

    private static final class FakeVanillaOcHddItem extends Item {

        private final int kiloBytes;
        private final int ocTier;

        FakeVanillaOcHddItem(int kiloBytes, int ocTier) {
            this.kiloBytes = kiloBytes;
            this.ocTier = ocTier;
            setMaxStackSize(1);
        }

        @SuppressWarnings("unused")
        public int kiloBytes() {
            return kiloBytes;
        }

        @SuppressWarnings("unused")
        public int tier() {
            return ocTier;
        }
    }

    /**
     * In-memory OC {@link FileSystem} double also exposing {@code saveFiles()} (mirroring OC's
     * {@code Buffered} filesystem trait) to verify live RAID clearing and flushing.
     */
    private static final class FakeBufferedOcFileSystem implements FileSystem {

        private final Map<String, byte[]> files = new LinkedHashMap<String, byte[]>();
        boolean closed;
        boolean saveFilesCalled;

        void addFile(String path, byte[] data) {
            files.put(normalize(path), data);
        }

        @SuppressWarnings("unused")
        public void saveFiles() {
            saveFilesCalled = true;
        }

        @Override
        public boolean isReadOnly() {
            return false;
        }

        @Override
        public long spaceTotal() {
            return 48L << 30;
        }

        @Override
        public long spaceUsed() {
            long sum = 0L;
            for (byte[] data : files.values()) {
                sum += data.length;
            }
            return sum;
        }

        @Override
        public boolean exists(String path) {
            String p = normalize(path);
            if (p.isEmpty()) {
                return true;
            }
            return files.containsKey(p) || isDirectory(p);
        }

        @Override
        public long size(String path) {
            byte[] d = files.get(normalize(path));
            return d != null ? d.length : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            String p = normalize(path);
            if (p.isEmpty()) {
                return true;
            }
            String prefix = p + "/";
            for (String k : files.keySet()) {
                if (k.startsWith(prefix)) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public long lastModified(String path) {
            return 0L;
        }

        @Override
        public String[] list(String path) {
            String p = normalize(path);
            String prefix = p.isEmpty() ? "" : (p + "/");
            Map<String, Boolean> children = new LinkedHashMap<String, Boolean>();
            for (String k : files.keySet()) {
                if (!k.startsWith(prefix)) {
                    continue;
                }
                String rest = k.substring(prefix.length());
                if (rest.isEmpty()) {
                    continue;
                }
                int slash = rest.indexOf('/');
                if (slash >= 0) {
                    children.put(rest.substring(0, slash) + "/", Boolean.TRUE);
                } else {
                    children.put(rest, Boolean.FALSE);
                }
            }
            return children.keySet()
                .toArray(new String[children.size()]);
        }

        @Override
        public boolean delete(String path) {
            String p = normalize(path);
            if (files.remove(p) != null) {
                return true;
            }
            // Empty directory deletion succeeds cleanly
            return !isDirectory(p);
        }

        @Override
        public boolean makeDirectory(String path) {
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
            throw new FileNotFoundException(path);
        }

        @Override
        public Handle getHandle(int id) {
            return null;
        }

        @Override
        public void close() {
            closed = true;
        }

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}

        private static String normalize(String path) {
            if (path == null) {
                return "";
            }
            String s = path.trim();
            while (s.startsWith("/")) {
                s = s.substring(1);
            }
            while (s.endsWith("/")) {
                s = s.substring(0, s.length() - 1);
            }
            return s;
        }
    }

    private static final class FakeRaid implements OcRaidHelper.RaidHostAdapter, Environment {

        private final ItemStack[] slots;
        private final String uuid;
        private String label;
        private final int x;
        private final int y;
        private final int z;
        private final Object fsComponent;

        FakeRaid(String uuid, String label, int x, int y, int z, final FileSystem liveFs, ItemStack s0, ItemStack s1,
            ItemStack s2) {
            this.uuid = uuid;
            this.label = label;
            this.x = x;
            this.y = y;
            this.z = z;
            this.slots = new ItemStack[] { s0, s1, s2 };
            this.fsComponent = liveFs == null ? null : new Object() {

                @SuppressWarnings("unused")
                public FileSystem fileSystem() {
                    return liveFs;
                }
            };
        }

        @SuppressWarnings("unused")
        public Object filesystem() {
            return fsComponent;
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
            return false;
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
                        return Double.valueOf(TileEntityDataEraser.ENERGY_CAPACITY);
                    }
                    if ("tryChangeBuffer".equals(name)) {
                        double delta = ((Double) args[0]).doubleValue();
                        if (delta < 0.0D && energy.energy + delta < -1e-6D) {
                            return Boolean.FALSE;
                        }
                        energy.energy = Math
                            .max(0.0D, Math.min(TileEntityDataEraser.ENERGY_CAPACITY, energy.energy + delta));
                        return Boolean.TRUE;
                    }
                    if ("address".equals(name)) {
                        return "eraser-node-addr";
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
        if (f == null || (!f.exists() && !Files.isSymbolicLink(f.toPath()))) {
            return;
        }
        if (Files.isSymbolicLink(f.toPath())) {
            f.delete();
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
