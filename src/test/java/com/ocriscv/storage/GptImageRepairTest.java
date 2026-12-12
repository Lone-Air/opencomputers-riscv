package com.ocriscv.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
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
import java.util.Arrays;
import java.util.zip.CRC32;

import net.minecraft.init.Bootstrap;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ObjectIntIdentityMap;
import net.minecraft.util.RegistryNamespaced;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ocriscv.firmware.ElToritoGptScanner;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.storage.disk.GptImageRepair;

import cpw.mods.fml.common.registry.GameRegistry;
import li.cil.oc.api.network.ComponentConnector;

/**
 * Comprehensive unit &amp; integration tests for {@link GptImageRepair} (Mode A post-download repair
 * and Mode B non-destructive auto-heal on open), covering:
 * <ul>
 * <li>128-entry 4 GiB GPT image flashed onto 8 GiB {@code .svhd}</li>
 * <li>Exact 8-entry {@code LiberNT}-style GPT layout matching {@code info2.png}
 * ({@code /dev/vda1 2048..4095}, {@code /dev/vda2 4096..12287}, {@code /dev/vda3 16384..147455},
 * {@code /dev/vda4 147456..8388607}) flashed onto 8 GiB {@code .svhd}</li>
 * <li>Corrupted Primary GPT + valid Backup GPT at old EOF ({@code TEST 1C} / {@code bug11.png})</li>
 * <li>All-zero LBA 0 (missing Protective MBR) synthesis &amp; hybrid/legacy MBR preservation</li>
 * <li>Non-GPT MBR-only &amp; raw ext4 disks (100% untouched no-op)</li>
 * <li>Mode B idempotency, non-zero EOF refusal, read-only refusal, and PMBR-only healing</li>
 * <li>End-to-end {@link TileEntityDataDownloader} download worker auto-repair</li>
 * </ul>
 */
public class GptImageRepairTest {

    private static final int SECTOR = 512;
    private static final long SIZE_4G = 4L * 1024L * 1024L * 1024L;
    private static final long SIZE_8G = 8L * 1024L * 1024L * 1024L;
    private static final long LAST_LBA_4G = SIZE_4G / SECTOR - 1L; // 8,388,607
    private static final long LAST_LBA_8G = SIZE_8G / SECTOR - 1L; // 16,777,215

    private static final byte[] LINUX_FS_GUID = new byte[] { (byte) 0xAF, 0x3D, (byte) 0xC6, 0x0F, (byte) 0x83,
        (byte) 0x84, 0x72, 0x47, (byte) 0x8E, 0x79, 0x3D, 0x69, (byte) 0xD8, 0x47, 0x7D, (byte) 0xE4 };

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
            try {
                Field mapField = RegistryNamespaced.class.getDeclaredField("underlyingIntegerMap");
                mapField.setAccessible(true);
                ObjectIntIdentityMap idMap = (ObjectIntIdentityMap) mapField.get(Item.itemRegistry);
                if (idMap != null) {
                    idMap.func_148746_a(hddItem, 5121);
                }
            } catch (Exception e) {
                throw new RuntimeException("Failed to register standalone test item ID", e);
            }
        }
    }

    @Before
    public void setUp() throws Exception {
        tempRoot = Files.createTempDirectory("ocriscv_gpt_repair_test_")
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
    }

    @Test
    public void testModeA128Entry4GiBGptFlashedOnto8GiBSvhd() throws Exception {
        File svhdFile = new File(tempRoot, "gpt128_4g_in_8g.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdFile, SIZE_8G, false, 16)) {
            long[][] parts = new long[][] { { 2048L, 264191L }, { 264192L, LAST_LBA_4G - 33L } };
            byte[][] types = new byte[][] { ElToritoGptScanner.GPT_ESP_TYPE_GUID, LINUX_FS_GUID };
            writeGptImageIntoBackend(disk, SIZE_4G, 128, 128, 34L, LAST_LBA_4G - 33L, parts, types, true);

            GptImageRepair.RepairResult res = GptImageRepair.repairAfterDownload(disk, SIZE_4G);
            assertTrue("Expected Mode A repair to run", res.repaired);
            assertFalse("Primary was valid, should not mark recoveredFromBackup", res.recoveredPrimaryFromBackup);
            assertTrue(res.updatedPrimaryAndBackup);
            assertTrue(res.updatedProtectiveMbr);
            assertFalse(res.synthesizedProtectiveMbr);
            assertEquals(LAST_LBA_4G, res.oldAlternateLba);
            assertEquals(LAST_LBA_8G, res.newAlternateLba);
            assertEquals(LAST_LBA_8G - 33L, res.newLastUsableLba);

            verifyValidGptPair(disk, 128, 128, LAST_LBA_8G, LAST_LBA_8G - 33L, parts);
            verifyProtectiveMbr(disk, LAST_LBA_8G);

            // Second call must be a clean NO_OP (strictly idempotent).
            GptImageRepair.RepairResult second = GptImageRepair.repairAfterDownload(disk, SIZE_4G);
            assertFalse("Second Mode A call must be a NO_OP", second.repaired);
        }
    }

    @Test
    public void testModeAExact8EntryLiberNtLayoutInfo2On8GiBSvhd() throws Exception {
        // Exact info2.png layout: 8-entry GPT (2 sectors of entries), 4 partitions with /dev/vda4 ending at 8388607!
        File svhdFile = new File(tempRoot, "libernt_8entry_4g_in_8g.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdFile, SIZE_8G, false, 16)) {
            long[][] parts = new long[][] { { 2048L, 4095L }, { 4096L, 12287L }, { 16384L, 147455L },
                { 147456L, 8388607L } };
            byte[][] types = new byte[][] { LINUX_FS_GUID, LINUX_FS_GUID, ElToritoGptScanner.GPT_ESP_TYPE_GUID,
                LINUX_FS_GUID };
            // Even when old LastUsableLBA (8388604) < Partition 4 EndingLBA (8388607), Mode A MUST fix it!
            writeGptImageIntoBackend(disk, SIZE_4G, 8, 128, 34L, LAST_LBA_4G - 3L, parts, types, true);

            GptImageRepair.RepairResult res = GptImageRepair.repairAfterDownload(disk, SIZE_4G);
            assertTrue("Expected 8-entry LiberNT GPT repair", res.repaired);
            assertTrue(res.updatedPrimaryAndBackup);
            assertTrue(res.updatedProtectiveMbr);
            // 16,777,215 (Backup Hdr) - 2 (8x128B entries) - 1 = 16,777,212 (exact info2.png free space end!)
            assertEquals(16777212L, res.newLastUsableLba);
            assertEquals(LAST_LBA_8G, res.newAlternateLba);

            verifyValidGptPair(disk, 8, 128, LAST_LBA_8G, 16777212L, parts);
            verifyProtectiveMbr(disk, LAST_LBA_8G);
        }
    }

    @Test
    public void testModeABackupToPrimaryRecoveryCorruptedPrimaryAndZeroedPrimary() throws Exception {
        // Case 1: TEST 1C / bug11.png — Primary Header at LBA 1 has corrupted CRC, valid Backup at 4 GiB EOF!
        File svhd1 = new File(tempRoot, "corrupt_primary_crc.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd1, SIZE_8G, false, 16)) {
            long[][] parts = new long[][] { { 2048L, 4095L }, { 4096L, 12287L }, { 16384L, 147455L },
                { 147456L, 8388600L } };
            byte[][] types = new byte[][] { LINUX_FS_GUID, LINUX_FS_GUID, ElToritoGptScanner.GPT_ESP_TYPE_GUID,
                LINUX_FS_GUID };
            writeGptImageIntoBackend(disk, SIZE_4G, 8, 128, 34L, LAST_LBA_4G - 3L, parts, types, true);

            // Corrupt Primary Header CRC at LBA 1 AND Primary Entry Array at LBA 2!
            byte[] lba1 = readSector(disk, 1L);
            lba1[16] ^= (byte) 0xFF;
            disk.write(SECTOR, lba1, 0, SECTOR);
            byte[] garbage = new byte[2 * SECTOR];
            Arrays.fill(garbage, (byte) 0xAA);
            disk.write(2L * SECTOR, garbage, 0, garbage.length);

            GptImageRepair.RepairResult res = GptImageRepair.repairAfterDownload(disk, SIZE_4G);
            assertTrue("Expected Backup-to-Primary recovery", res.repaired);
            assertTrue("Must flag recoveredPrimaryFromBackup", res.recoveredPrimaryFromBackup);
            assertTrue(res.updatedPrimaryAndBackup);
            assertEquals(16777212L, res.newLastUsableLba);

            verifyValidGptPair(disk, 8, 128, LAST_LBA_8G, 16777212L, parts);
            verifyProtectiveMbr(disk, LAST_LBA_8G);
        }

        // Case 2: Completely zeroed LBA 0 + LBA 1 + LBA 2, valid Backup at 4 GiB EOF!
        File svhd2 = new File(tempRoot, "zeroed_primary_and_pmbr.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd2, SIZE_8G, false, 16)) {
            long[][] parts = new long[][] { { 2048L, 147455L }, { 147456L, 8388600L } };
            byte[][] types = new byte[][] { ElToritoGptScanner.GPT_ESP_TYPE_GUID, LINUX_FS_GUID };
            writeGptImageIntoBackend(disk, SIZE_4G, 8, 128, 34L, LAST_LBA_4G - 3L, parts, types, false);

            // Wipe LBA 0, LBA 1, LBA 2..3 completely.
            disk.write(0L, new byte[4 * SECTOR], 0, 4 * SECTOR);

            GptImageRepair.RepairResult res = GptImageRepair.repairAfterDownload(disk, SIZE_4G);
            assertTrue("Expected recovery from sourceVirtualSizeBytes EOF", res.repaired);
            assertTrue(res.recoveredPrimaryFromBackup);
            assertTrue("Expected Protective MBR synthesis on all-zero LBA 0", res.synthesizedProtectiveMbr);
            assertFalse(res.updatedProtectiveMbr);

            verifyValidGptPair(disk, 8, 128, LAST_LBA_8G, 16777212L, parts);
            verifyProtectiveMbr(disk, LAST_LBA_8G);
        }
    }

    @Test
    public void testModeASynthesizesMissingPmbrAndPreservesHybridBootCode() throws Exception {
        // 1. All-zero LBA 0 + valid GPT -> synthesizes standard UEFI 0xEE PMBR
        File svhd1 = new File(tempRoot, "missing_pmbr.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd1, SIZE_8G, false, 16)) {
            long[][] parts = new long[][] { { 2048L, 147455L } };
            byte[][] types = new byte[][] { ElToritoGptScanner.GPT_ESP_TYPE_GUID };
            writeGptImageIntoBackend(disk, SIZE_8G, 128, 128, 34L, LAST_LBA_8G - 33L, parts, types, false);

            GptImageRepair.RepairResult res = GptImageRepair.repairAfterDownload(disk, SIZE_8G);
            assertTrue("Expected missing PMBR synthesis", res.repaired);
            assertTrue(res.synthesizedProtectiveMbr);
            assertFalse(res.updatedPrimaryAndBackup);
            verifyProtectiveMbr(disk, LAST_LBA_8G);
        }

        // 2. Hybrid MBR with non-zero legacy boot code & 0xEE entry -> preserves boot code, updates only SizeInLBA
        File svhd2 = new File(tempRoot, "hybrid_mbr.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd2, SIZE_8G, false, 16)) {
            long[][] parts = new long[][] { { 2048L, 147455L } };
            byte[][] types = new byte[][] { ElToritoGptScanner.GPT_ESP_TYPE_GUID };
            writeGptImageIntoBackend(disk, SIZE_4G, 128, 128, 34L, LAST_LBA_4G - 33L, parts, types, true);

            byte[] mbr = readSector(disk, 0L);
            byte[] bootCode = "CUSTOM-HYBRID-MBR-BOOTLOADER-CODE-DO-NOT-CLOBBER".getBytes(StandardCharsets.US_ASCII);
            System.arraycopy(bootCode, 0, mbr, 0, bootCode.length);
            // Put a 2nd hybrid partition entry at slot 1 (offset 462)
            mbr[462 + 4] = 0x0C;
            putU32LE(mbr, 462 + 8, 2048);
            putU32LE(mbr, 462 + 12, 145408);
            disk.write(0L, mbr, 0, SECTOR);

            GptImageRepair.RepairResult res = GptImageRepair.repairAfterDownload(disk, SIZE_4G);
            assertTrue(res.repaired);
            assertTrue(res.updatedProtectiveMbr);
            assertFalse(res.synthesizedProtectiveMbr);

            byte[] afterMbr = readSector(disk, 0L);
            assertArrayEquals("Hybrid MBR boot code must be preserved!", bootCode, Arrays.copyOf(afterMbr, bootCode.length));
            assertEquals("Hybrid partition slot 1 must be preserved!", 0x0C, afterMbr[462 + 4] & 0xFF);
            assertEquals(LAST_LBA_8G, readU32LE(afterMbr, 446 + 12));
        }

        // 3. Non-zero legacy MBR without 0xEE entry + valid GPT -> NEVER touches LBA 0!
        File svhd3 = new File(tempRoot, "legacy_bootcode_no_ee.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd3, SIZE_8G, false, 16)) {
            long[][] parts = new long[][] { { 2048L, 147455L } };
            byte[][] types = new byte[][] { ElToritoGptScanner.GPT_ESP_TYPE_GUID };
            writeGptImageIntoBackend(disk, SIZE_4G, 128, 128, 34L, LAST_LBA_4G - 33L, parts, types, false);

            byte[] customLba0 = new byte[SECTOR];
            customLba0[0] = (byte) 0xEB;
            customLba0[1] = 0x58;
            customLba0[510] = 0x55;
            customLba0[511] = (byte) 0xAA;
            disk.write(0L, customLba0, 0, SECTOR);

            GptImageRepair.RepairResult res = GptImageRepair.repairAfterDownload(disk, SIZE_4G);
            assertTrue(res.repaired);
            assertFalse(res.updatedProtectiveMbr);
            assertFalse(res.synthesizedProtectiveMbr);
            assertArrayEquals("Non-zero LBA 0 without 0xEE must never be overwritten", customLba0, readSector(disk, 0L));
        }
    }

    @Test
    public void testNonGptMbrOnlyAndRawExt4AreUntouchedNoOps() throws Exception {
        // 1. Legacy MBR-only disk (no GPT)
        byte[] mbrOnly = new byte[1024 * 1024];
        mbrOnly[446 + 4] = (byte) 0x83; // Linux partition
        putU32LE(mbrOnly, 446 + 8, 2048);
        putU32LE(mbrOnly, 446 + 12, 1000);
        mbrOnly[510] = 0x55;
        mbrOnly[511] = (byte) 0xAA;
        byte[] mbrBefore = Arrays.copyOf(mbrOnly, mbrOnly.length);

        VirtioBlockDevice.MemoryBlockBackend mbrBackend = new VirtioBlockDevice.MemoryBlockBackend(mbrOnly, false);
        assertFalse(GptImageRepair.repairAfterDownload(mbrBackend, 512L * 1024L).repaired);
        assertFalse(GptImageRepair.autoHealIfSafeOnOpen(mbrBackend).repaired);
        assertArrayEquals("MBR-only disk must be byte-for-byte untouched", mbrBefore, readAll(mbrBackend));

        // 2. Raw ext4 superblock at offset 1024 (magic 0xEF53 at 1024 + 56)
        byte[] rawExt4 = new byte[1024 * 1024];
        rawExt4[1024 + 56] = 0x53;
        rawExt4[1024 + 57] = (byte) 0xEF;
        byte[] ext4Before = Arrays.copyOf(rawExt4, rawExt4.length);

        VirtioBlockDevice.MemoryBlockBackend ext4Backend = new VirtioBlockDevice.MemoryBlockBackend(rawExt4, false);
        assertFalse(GptImageRepair.repairAfterDownload(ext4Backend, 512L * 1024L).repaired);
        assertFalse(GptImageRepair.autoHealIfSafeOnOpen(ext4Backend).repaired);
        assertArrayEquals("Raw ext4 disk must be byte-for-byte untouched", ext4Before, readAll(ext4Backend));
    }

    @Test
    public void testModeBAutoHealIdempotencyNonZeroGuardAndReadOnlyRefusal() throws Exception {
        // 1. Already-flashed 4 GiB GPT in 8 GiB .svhd -> heals on 1st open, O(1) NO_OP on 2nd open!
        File svhd1 = new File(tempRoot, "mode_b_heal.svhd");
        long[][] parts = new long[][] { { 2048L, 4095L }, { 4096L, 12287L }, { 16384L, 147455L },
            { 147456L, 8388607L } };
        byte[][] types = new byte[][] { LINUX_FS_GUID, LINUX_FS_GUID, ElToritoGptScanner.GPT_ESP_TYPE_GUID,
            LINUX_FS_GUID };
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd1, SIZE_8G, false, 16)) {
            writeGptImageIntoBackend(disk, SIZE_4G, 8, 128, 34L, LAST_LBA_4G - 3L, parts, types, true);
        }

        // Read-only open MUST refuse to modify!
        try (SparseDiskBlockBackend roDisk = new SparseDiskBlockBackend(svhd1, SIZE_8G, true, 16)) {
            GptImageRepair.RepairResult roRes = GptImageRepair.autoHealIfSafeOnOpen(roDisk);
            assertFalse("Read-only backend must never be mutated", roRes.repaired);
        }

        // Read-write open MUST heal!
        try (SparseDiskBlockBackend rwDisk = new SparseDiskBlockBackend(svhd1, SIZE_8G, false, 16)) {
            GptImageRepair.RepairResult res1 = GptImageRepair.autoHealIfSafeOnOpen(rwDisk);
            assertTrue("Mode B must auto-heal already-flashed 4G-in-8G disk", res1.repaired);
            assertEquals(16777212L, res1.newLastUsableLba);
            verifyValidGptPair(rwDisk, 8, 128, LAST_LBA_8G, 16777212L, parts);
            verifyProtectiveMbr(rwDisk, LAST_LBA_8G);

            // Second open / call is a strict O(1) NO_OP!
            GptImageRepair.RepairResult res2 = GptImageRepair.autoHealIfSafeOnOpen(rwDisk);
            assertFalse("Second Mode B call must be O(1) NO_OP", res2.repaired);
        }

        // 2. Mode B corrupted-Primary recovery using power-of-2 boundary probing (4 GiB EOF)!
        File svhdCorrupt = new File(tempRoot, "mode_b_corrupt_primary.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdCorrupt, SIZE_8G, false, 16)) {
            long[][] safeParts = new long[][] { { 2048L, 147455L }, { 147456L, 8388600L } };
            byte[][] safeTypes = new byte[][] { ElToritoGptScanner.GPT_ESP_TYPE_GUID, LINUX_FS_GUID };
            writeGptImageIntoBackend(disk, SIZE_4G, 8, 128, 34L, LAST_LBA_4G - 3L, safeParts, safeTypes, true);

            // Corrupt Primary Header CRC at LBA 1 (keep PMBR 0xEE at LBA 0)
            byte[] lba1 = readSector(disk, 1L);
            lba1[16] ^= 0x5A;
            disk.write(SECTOR, lba1, 0, SECTOR);

            GptImageRepair.RepairResult res = GptImageRepair.autoHealIfSafeOnOpen(disk);
            assertTrue("Mode B must recover corrupted Primary from 4 GiB power-of-2 Backup GPT", res.repaired);
            assertTrue(res.recoveredPrimaryFromBackup);
            verifyValidGptPair(disk, 8, 128, LAST_LBA_8G, 16777212L, safeParts);
        }

        // 3. Mandatory non-destructive guard: non-zero byte in [newBackupTblLba .. diskLastLba] MUST refuse!
        File svhdDirtyEof = new File(tempRoot, "mode_b_dirty_eof.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdDirtyEof, SIZE_8G, false, 16)) {
            writeGptImageIntoBackend(disk, SIZE_4G, 8, 128, 34L, LAST_LBA_4G - 3L, parts, types, true);

            byte[] userPayload = new byte[SECTOR];
            userPayload[123] = 0x77;
            // Write non-zero sentinel inside newBackupTblLba (16777213)
            disk.write((LAST_LBA_8G - 2L) * SECTOR, userPayload, 0, SECTOR);

            GptImageRepair.RepairResult res = GptImageRepair.autoHealIfSafeOnOpen(disk);
            assertFalse("Mode B MUST refuse when trailing Backup GPT sectors are non-zero!", res.repaired);
            assertArrayEquals(
                "User payload in EOF sector must remain completely untouched",
                userPayload,
                readSector(disk, LAST_LBA_8G - 2L));
        }

        // 4. PMBR-only healing when Backup GPT at diskLastLba is already valid "EFI PART" (non-zero EOF is expected!)
        File svhdPmbrOnly = new File(tempRoot, "mode_b_pmbr_only.svhd");
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdPmbrOnly, SIZE_8G, false, 16)) {
            long[][] safeParts = new long[][] { { 2048L, 147455L } };
            byte[][] safeTypes = new byte[][] { ElToritoGptScanner.GPT_ESP_TYPE_GUID };
            writeGptImageIntoBackend(disk, SIZE_8G, 8, 128, 34L, 16777212L, safeParts, safeTypes, false);

            GptImageRepair.RepairResult res = GptImageRepair.autoHealIfSafeOnOpen(disk);
            assertTrue("Mode B must synthesize missing PMBR when Primary+Backup are already valid", res.repaired);
            assertTrue(res.synthesizedProtectiveMbr);
            assertFalse(res.updatedPrimaryAndBackup);
            verifyProtectiveMbr(disk, LAST_LBA_8G);
        }
    }

    @Test
    public void testEndToEndDataDownloaderRepairsSmallerGptImageOntoLargerHdd() throws Exception {
        // Build a 16 MiB raw GPT image (8 entries, corrupted Primary + valid Backup at 16 MiB EOF + zero PMBR)
        // and flash it via TileEntityDataDownloader onto a 128 MiB ItemLargeHdd!
        final long srcBytes = 16L * 1024L * 1024L;
        final long srcLastLba = srcBytes / SECTOR - 1L;
        final long dstBytes = HddTier.MB_128.getCapacityBytes();
        final long dstLastLba = dstBytes / SECTOR - 1L;

        File rawImg = new File(disksConfigDir, "libernt-16m-test.img");
        byte[] rawBuf = new byte[(int) srcBytes];
        VirtioBlockDevice.MemoryBlockBackend mem = new VirtioBlockDevice.MemoryBlockBackend(rawBuf, false);
        long[][] parts = new long[][] { { 2048L, 8191L }, { 8192L, srcLastLba - 3L } };
        byte[][] types = new byte[][] { ElToritoGptScanner.GPT_ESP_TYPE_GUID, LINUX_FS_GUID };
        writeGptImageIntoBackend(mem, srcBytes, 8, 128, 34L, srcLastLba - 3L, parts, types, false);
        // Corrupt Primary Header CRC at LBA 1 to simulate TEST 1C / bug11.png
        byte[] badPrimary = readSector(mem, 1L);
        badPrimary[16] ^= (byte) 0xFF;
        mem.write(SECTOR, badPrimary, 0, SECTOR);
        try (FileOutputStream fos = new FileOutputStream(rawImg)) {
            fos.write(readAll(mem));
        }

        TileEntityDataDownloader te = new TileEntityDataDownloader();
        te.setConnectorForTest(createInfiniteEnergyConnector());
        ItemStack hdd128 = ItemLargeHdd.createStack(hddItem, HddTier.MB_128);
        te.setInventorySlotContents(TileEntityDataDownloader.SLOT_HDD, hdd128);

        String err = te.startDownload("libernt-16m-test.img");
        assertEquals("Download start must succeed (null error)", null, err);

        long deadline = System.currentTimeMillis() + 15_000L;
        while (te.isBusy() && System.currentTimeMillis() < deadline) {
            te.updateEntity();
            Thread.sleep(10L);
        }
        assertFalse("Download must finish within timeout: " + te.getLastStatus(), te.isBusy());
        assertTrue(
            "Expected Flashed status, got: " + te.getLastStatus(),
            te.getLastStatus()
                .startsWith("Flashed:"));

        String uuid = DriverLargeHdd.getAddress(hdd128);
        assertNotNull(uuid);
        File committed = new File(new File(new File(worldSaveDir, "ocriscv"), "disks"), uuid + ".svhd");
        assertTrue("Committed .svhd must exist", committed.isFile());

        try (SparseDiskBlockBackend check = new SparseDiskBlockBackend(committed, dstBytes, true, 16)) {
            assertEquals(dstBytes, check.getSizeBytes());
            verifyValidGptPair(check, 8, 128, dstLastLba, dstLastLba - 3L, parts);
            verifyProtectiveMbr(check, dstLastLba);
        }
    }

    // -------------------------------------------------------------------------
    // GPT Construction & Verification Helpers
    // -------------------------------------------------------------------------

    static void writeGptImageIntoBackend(VirtioBlockDevice.BlockBackend backend, long imageSizeBytes, int numEntries,
        int entrySize, long firstUsableLba, long lastUsableLba, long[][] partRanges, byte[][] partTypes,
        boolean writePmbr) throws IOException {
        long imgLastLba = imageSizeBytes / SECTOR - 1L;
        long tableBytes = (long) numEntries * (long) entrySize;
        long entrySectors = (tableBytes + SECTOR - 1L) / SECTOR;
        long backupTblLba = imgLastLba - entrySectors;

        if (writePmbr) {
            byte[] mbr = new byte[SECTOR];
            mbr[446 + 1] = 0x00;
            mbr[446 + 2] = 0x02;
            mbr[446 + 3] = 0x00;
            mbr[446 + 4] = (byte) 0xEE;
            mbr[446 + 5] = (byte) 0xFF;
            mbr[446 + 6] = (byte) 0xFF;
            mbr[446 + 7] = (byte) 0xFF;
            putU32LE(mbr, 446 + 8, 1);
            putU32LE(mbr, 446 + 12, (int) Math.min(0xFFFF_FFFFL, imgLastLba));
            mbr[510] = 0x55;
            mbr[511] = (byte) 0xAA;
            backend.write(0L, mbr, 0, SECTOR);
        }

        byte[] entries = new byte[(int) tableBytes];
        for (int i = 0; i < partRanges.length; i++) {
            int off = i * entrySize;
            System.arraycopy(partTypes[i], 0, entries, off, 16);
            // Unique partition GUID
            entries[off + 16] = (byte) (0x10 + i);
            entries[off + 17] = 0x22;
            entries[off + 31] = (byte) (0xA0 + i);
            putU64LE(entries, off + 32, partRanges[i][0]);
            putU64LE(entries, off + 40, partRanges[i][1]);
        }
        int entryCrc = crc32(entries, 0, entries.length);

        byte[] diskGuid = new byte[] { 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B, 0x0C, 0x0D,
            0x0E, 0x0F, 0x10 };
        byte[] primaryHdr = buildGptHeader(
            1L,
            imgLastLba,
            firstUsableLba,
            lastUsableLba,
            diskGuid,
            2L,
            numEntries,
            entrySize,
            entryCrc);
        byte[] backupHdr = buildGptHeader(
            imgLastLba,
            1L,
            firstUsableLba,
            lastUsableLba,
            diskGuid,
            backupTblLba,
            numEntries,
            entrySize,
            entryCrc);

        backend.write(SECTOR, primaryHdr, 0, SECTOR);
        backend.write(2L * SECTOR, entries, 0, entries.length);
        backend.write(backupTblLba * SECTOR, entries, 0, entries.length);
        backend.write(imgLastLba * SECTOR, backupHdr, 0, SECTOR);
    }

    private static byte[] buildGptHeader(long myLba, long altLba, long firstUsable, long lastUsable, byte[] diskGuid,
        long partEntryLba, int numEntries, int entrySize, int entryCrc) {
        byte[] hdr = new byte[SECTOR];
        byte[] sig = "EFI PART".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(sig, 0, hdr, 0, 8);
        putU32LE(hdr, 8, 0x0001_0000);
        putU32LE(hdr, 12, 92);
        putU64LE(hdr, 24, myLba);
        putU64LE(hdr, 32, altLba);
        putU64LE(hdr, 40, firstUsable);
        putU64LE(hdr, 48, lastUsable);
        System.arraycopy(diskGuid, 0, hdr, 56, 16);
        putU64LE(hdr, 72, partEntryLba);
        putU32LE(hdr, 80, numEntries);
        putU32LE(hdr, 84, entrySize);
        putU32LE(hdr, 88, entryCrc);
        putU32LE(hdr, 16, crc32(hdr, 0, 92));
        return hdr;
    }

    private static void verifyValidGptPair(VirtioBlockDevice.BlockBackend disk, int expectedNumEntries,
        int expectedEntrySize, long expectedDiskLastLba, long expectedLastUsableLba, long[][] expectedParts)
        throws IOException {
        long entryBytes = (long) expectedNumEntries * (long) expectedEntrySize;
        long entrySectors = (entryBytes + SECTOR - 1L) / SECTOR;
        long expectedBackupTblLba = expectedDiskLastLba - entrySectors;

        byte[] pHdr = readSector(disk, 1L);
        byte[] bHdr = readSector(disk, expectedDiskLastLba);

        assertEquals("EFI PART", new String(pHdr, 0, 8, StandardCharsets.US_ASCII));
        assertEquals("EFI PART", new String(bHdr, 0, 8, StandardCharsets.US_ASCII));
        assertEquals(1L, readU64LE(pHdr, 24));
        assertEquals(expectedDiskLastLba, readU64LE(pHdr, 32));
        assertEquals(expectedLastUsableLba, readU64LE(pHdr, 48));
        assertEquals(2L, readU64LE(pHdr, 72));
        assertEquals(expectedNumEntries, (int) readU32LE(pHdr, 80));
        assertEquals(expectedEntrySize, (int) readU32LE(pHdr, 84));
        assertEquals("Primary HeaderCRC32 mismatch", computeHeaderCrc(pHdr, 92), (int) readU32LE(pHdr, 16));

        assertEquals(expectedDiskLastLba, readU64LE(bHdr, 24));
        assertEquals(1L, readU64LE(bHdr, 32));
        assertEquals(expectedLastUsableLba, readU64LE(bHdr, 48));
        assertEquals(expectedBackupTblLba, readU64LE(bHdr, 72));
        assertEquals(expectedNumEntries, (int) readU32LE(bHdr, 80));
        assertEquals(expectedEntrySize, (int) readU32LE(bHdr, 84));
        assertEquals("Backup HeaderCRC32 mismatch", computeHeaderCrc(bHdr, 92), (int) readU32LE(bHdr, 16));

        byte[] pArr = new byte[(int) entryBytes];
        byte[] bArr = new byte[(int) entryBytes];
        disk.read(2L * SECTOR, pArr, 0, pArr.length);
        disk.read(expectedBackupTblLba * SECTOR, bArr, 0, bArr.length);
        assertArrayEquals("Primary and Backup entry arrays must match byte-for-byte", pArr, bArr);

        int arrCrc = crc32(pArr, 0, pArr.length);
        assertEquals("Primary PartitionEntryArrayCRC32 mismatch", arrCrc, (int) readU32LE(pHdr, 88));
        assertEquals("Backup PartitionEntryArrayCRC32 mismatch", arrCrc, (int) readU32LE(bHdr, 88));

        for (int i = 0; i < expectedParts.length; i++) {
            int off = i * expectedEntrySize;
            assertEquals("Partition " + (i + 1) + " StartingLBA", expectedParts[i][0], readU64LE(pArr, off + 32));
            assertEquals("Partition " + (i + 1) + " EndingLBA", expectedParts[i][1], readU64LE(pArr, off + 40));
        }
    }

    private static void verifyProtectiveMbr(VirtioBlockDevice.BlockBackend disk, long expectedDiskLastLba)
        throws IOException {
        byte[] mbr = readSector(disk, 0L);
        assertEquals(0x55, mbr[510] & 0xFF);
        assertEquals(0xAA, mbr[511] & 0xFF);
        assertEquals(0xEE, mbr[446 + 4] & 0xFF);
        assertEquals(1L, readU32LE(mbr, 446 + 8));
        assertEquals(Math.min(0xFFFF_FFFFL, expectedDiskLastLba), readU32LE(mbr, 446 + 12));
    }

    private static byte[] readSector(VirtioBlockDevice.BlockBackend disk, long lba) throws IOException {
        byte[] buf = new byte[SECTOR];
        disk.read(lba * SECTOR, buf, 0, SECTOR);
        return buf;
    }

    private static byte[] readAll(VirtioBlockDevice.BlockBackend disk) throws IOException {
        byte[] buf = new byte[(int) disk.getSizeBytes()];
        disk.read(0L, buf, 0, buf.length);
        return buf;
    }

    private static int computeHeaderCrc(byte[] hdr, int headerSize) {
        byte[] copy = Arrays.copyOf(hdr, headerSize);
        copy[16] = 0;
        copy[17] = 0;
        copy[18] = 0;
        copy[19] = 0;
        return crc32(copy, 0, headerSize);
    }

    private static int crc32(byte[] data, int off, int len) {
        CRC32 crc = new CRC32();
        crc.update(data, off, len);
        return (int) crc.getValue();
    }

    private static long readU32LE(byte[] buf, int off) {
        return ((long) (buf[off] & 0xFF)) | (((long) (buf[off + 1] & 0xFF)) << 8)
            | (((long) (buf[off + 2] & 0xFF)) << 16)
            | (((long) (buf[off + 3] & 0xFF)) << 24);
    }

    private static long readU64LE(byte[] buf, int off) {
        return readU32LE(buf, off) | (readU32LE(buf, off + 4) << 32);
    }

    private static void putU32LE(byte[] buf, int off, int val) {
        buf[off] = (byte) (val & 0xFF);
        buf[off + 1] = (byte) ((val >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((val >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    private static void putU64LE(byte[] buf, int off, long val) {
        putU32LE(buf, off, (int) (val & 0xFFFF_FFFFL));
        putU32LE(buf, off + 4, (int) ((val >>> 32) & 0xFFFF_FFFFL));
    }

    private static ComponentConnector createInfiniteEnergyConnector() {
        return (ComponentConnector) Proxy.newProxyInstance(
            ComponentConnector.class.getClassLoader(),
            new Class<?>[] { ComponentConnector.class },
            new InvocationHandler() {

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) {
                    String name = method.getName();
                    if ("tryChangeBuffer".equals(name)) {
                        return Boolean.TRUE;
                    }
                    if ("globalBuffer".equals(name) || "localBuffer".equals(name)
                        || "globalBufferSize".equals(name)
                        || "localBufferSize".equals(name)) {
                        return Double.valueOf(8000.0D);
                    }
                    if ("address".equals(name)) {
                        return "downloader-test-node";
                    }
                    Class<?> rt = method.getReturnType();
                    if (rt == boolean.class) return Boolean.FALSE;
                    if (rt == int.class) return Integer.valueOf(0);
                    if (rt == long.class) return Long.valueOf(0L);
                    if (rt == double.class) return Double.valueOf(0.0D);
                    return null;
                }
            });
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursive(c);
            }
        }
        f.delete();
    }
}
