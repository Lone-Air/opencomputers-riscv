package com.ocriscv.storage;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;
import java.util.zip.Deflater;
import java.util.zip.GZIPOutputStream;
import java.util.zip.InflaterInputStream;

import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.chunk.storage.RegionFile;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;

import cpw.mods.fml.relauncher.FMLInjectionData;

public class AnvilRegionCompactorTest {

    private File tempDir;
    private File savedMinecraftHome;
    private boolean savedEnableCompaction;
    private int savedMinDeadMiB;
    private int savedMinDeadPercent;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_region_compactor_test")
            .toFile();
        Field homeField = FMLInjectionData.class.getDeclaredField("minecraftHome");
        homeField.setAccessible(true);
        savedMinecraftHome = (File) homeField.get(null);
        homeField.set(null, tempDir);
        savedEnableCompaction = OcRiscVConfig.enableAutoRegionCompaction;
        savedMinDeadMiB = OcRiscVConfig.regionCompactionMinDeadMiB;
        savedMinDeadPercent = OcRiscVConfig.regionCompactionMinDeadPercent;
    }

    @After
    public void tearDown() throws Exception {
        OcRiscVConfig.enableAutoRegionCompaction = savedEnableCompaction;
        OcRiscVConfig.regionCompactionMinDeadMiB = savedMinDeadMiB;
        OcRiscVConfig.regionCompactionMinDeadPercent = savedMinDeadPercent;
        Field homeField = FMLInjectionData.class.getDeclaredField("minecraftHome");
        homeField.setAccessible(true);
        homeField.set(null, savedMinecraftHome);
        deleteRecursive(tempDir);
    }

    @Test
    public void testCompactsTrailingDeadSectorsAndFragmentedInternalHolesBitIdentical() throws Exception {
        File regionDir = new File(tempDir, "region");
        assertTrue(regionDir.mkdirs());
        File mca = new File(regionDir, "r.0.0.mca");

        NBTTagCompound chunk00 = makeChunkNbt(0, 0, "overworld_spawn", 128);
        NBTTagCompound chunk11 = makeChunkNbt(1, 1, "personal_dim_vm_rack", 5200);
        NBTTagCompound chunk3131 = makeChunkNbt(31, 31, "gzip_corner_chunk", 256);

        byte[] z00 = compressZlib(serializeNbt(chunk00));
        byte[] z11 = compressZlib(serializeNbt(chunk11));
        byte[] g3131 = compressGzip(serializeNbt(chunk3131));

        assertTrue("Expected multi-sector chunk (1,1)", z11.length > 4096 && z11.length < 8180);

        byte[] expectedTimestamps = makeDeterministicTimestamps(12345L);

        // Layout:
        // sectors 0..1 : header
        // sector 2     : (0,0) zlib, 1 sector
        // sectors 3..10: internal dead hole (8 sectors of non-zero garbage)
        // sectors 11..12: (1,1) zlib, 2 sectors
        // sectors 13..20: internal dead hole (8 sectors of non-zero garbage)
        // sector 21    : (31,31) gzip, 1 sector
        // sectors 22..2600: trailing dead bloat (~10.07 MiB non-zero garbage)
        int totalSectors = 2601;
        McaBuilder builder = new McaBuilder(totalSectors, expectedTimestamps);
        builder.putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, z00);
        builder.putChunk(1, 1, 11, 2, AnvilRegionCompactor.COMP_TYPE_ZLIB, z11);
        builder.putChunk(31, 31, 21, 1, AnvilRegionCompactor.COMP_TYPE_GZIP, g3131);
        builder.fillDeadSectorsWithNoise(999L);
        builder.writeTo(mca);

        long originalSize = (long) totalSectors * AnvilRegionCompactor.SECTOR_BYTES;
        assertEquals(originalSize, mca.length());

        // Exercise the public MiB-threshold API (8 MiB, 50%).
        AnvilRegionCompactor.FileResult result = AnvilRegionCompactor.compactRegionFile(mca, 8, 50);
        assertEquals(AnvilRegionCompactor.FileStatus.COMPACTED, result.status);
        assertEquals(3, result.liveChunks);
        assertEquals(originalSize, result.originalBytes);
        long expectedCompactedSize = (2L + 1L + 2L + 1L) * AnvilRegionCompactor.SECTOR_BYTES;
        assertEquals(expectedCompactedSize, result.finalBytes);
        assertEquals(expectedCompactedSize, mca.length());
        assertEquals(originalSize - expectedCompactedSize, result.getReclaimedBytes());

        // Verify exact bit-for-bit timestamps preservation (all 1024 entries, including empty slots).
        byte[] compactedBytes = Files.readAllBytes(mca.toPath());
        byte[] actualTimestamps = Arrays
            .copyOfRange(compactedBytes, AnvilRegionCompactor.SECTOR_BYTES, AnvilRegionCompactor.HEADER_BYTES);
        assertArrayEquals(expectedTimestamps, actualTimestamps);

        // Verify exact bit-for-bit raw chunk record payloads in compacted file.
        assertRawChunkRecord(compactedBytes, 0, 0, AnvilRegionCompactor.COMP_TYPE_ZLIB, z00);
        assertRawChunkRecord(compactedBytes, 1, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, z11);
        assertRawChunkRecord(compactedBytes, 31, 31, AnvilRegionCompactor.COMP_TYPE_GZIP, g3131);

        // Verify Minecraft's actual RegionFile reads every live chunk cleanly and matches NBT!
        Map<String, NBTTagCompound> expectedChunks = new LinkedHashMap<String, NBTTagCompound>();
        expectedChunks.put("0,0", chunk00);
        expectedChunks.put("1,1", chunk11);
        expectedChunks.put("31,31", chunk3131);
        verifyReadableByVanillaRegionFile(mca, expectedChunks);

        // Verify zero leftover .tmp or .bak files.
        assertFalse(
            AnvilRegionCompactor.getTempFile(regionDir, "r.0.0.mca")
                .exists());
        assertFalse(
            AnvilRegionCompactor.getBackupFile(regionDir, "r.0.0.mca")
                .exists());

        // Second compaction pass must be a fast no-op.
        AnvilRegionCompactor.FileResult second = AnvilRegionCompactor.compactRegionFile(mca, 8, 50);
        assertEquals(AnvilRegionCompactor.FileStatus.SKIPPED_BELOW_THRESHOLD, second.status);
        assertEquals(expectedCompactedSize, mca.length());
    }

    @Test
    public void testPreservesVanilla4092And8188And254SectorBoundaryChunks() throws Exception {
        File regionDir = new File(tempDir, "region_boundary");
        assertTrue(regionDir.mkdirs());
        File mca = new File(regionDir, "r.0.0.mca");

        // Exact vanilla off-by-one boundary chunks:
        // length = 4092 -> recordBytes = 4096 -> vanilla RegionFile.java:232 allocates 2 sectors!
        // length = 8188 -> recordBytes = 8192 -> vanilla allocates 3 sectors!
        // length = 254*4096 - 4 -> recordBytes = 254*4096 -> MUST stay 254 sectors (never 255)!
        byte[] payload4091 = makeExactLengthZlibNbt(4091, 2, 3);
        byte[] payload8187 = makeExactLengthZlibNbt(8187, 4, 5);
        int max254PayloadLen = 254 * AnvilRegionCompactor.SECTOR_BYTES - 5;
        byte[] payloadMax254 = makeExactLengthZlibNbt(max254PayloadLen, 6, 7);

        assertEquals(4091, payload4091.length);
        assertEquals(8187, payload8187.length);
        assertEquals(max254PayloadLen, payloadMax254.length);

        assertEquals(2, AnvilRegionCompactor.computeOutputSectorCount(4092));
        assertEquals(3, AnvilRegionCompactor.computeOutputSectorCount(8188));
        assertEquals(254, AnvilRegionCompactor.computeOutputSectorCount(max254PayloadLen + 1));

        NBTTagCompound nbt4092 = readZlibNbt(payload4091);
        NBTTagCompound nbt8188 = readZlibNbt(payload8187);
        NBTTagCompound nbtMax254 = readZlibNbt(payloadMax254);

        // Place them with trailing dead bloat (> 60% dead).
        int totalSectors = 900;
        McaBuilder builder = new McaBuilder(totalSectors, makeDeterministicTimestamps(77L));
        builder.putChunk(2, 3, 2, 2, AnvilRegionCompactor.COMP_TYPE_ZLIB, payload4091);
        builder.putChunk(4, 5, 10, 3, AnvilRegionCompactor.COMP_TYPE_ZLIB, payload8187);
        builder.putChunk(6, 7, 20, 254, AnvilRegionCompactor.COMP_TYPE_ZLIB, payloadMax254);
        builder.fillDeadSectorsWithNoise(88L);
        builder.writeTo(mca);

        AnvilRegionCompactor.FileResult result = AnvilRegionCompactor.compactRegionFileByBytes(mca, 64 * 1024L, 50, 0L);
        assertEquals(AnvilRegionCompactor.FileStatus.COMPACTED, result.status);
        assertEquals(3, result.liveChunks);
        long expectedSize = (2L + 2L + 3L + 254L) * AnvilRegionCompactor.SECTOR_BYTES;
        assertEquals(expectedSize, result.finalBytes);
        assertEquals(expectedSize, mca.length());

        // Check output location sector counts explicitly!
        byte[] outBytes = Files.readAllBytes(mca.toPath());
        assertEquals(2, getLocationSectorCount(outBytes, 2, 3));
        assertEquals(3, getLocationSectorCount(outBytes, 4, 5));
        assertEquals(254, getLocationSectorCount(outBytes, 6, 7));

        Map<String, NBTTagCompound> expected = new LinkedHashMap<String, NBTTagCompound>();
        expected.put("2,3", nbt4092);
        expected.put("4,5", nbt8188);
        expected.put("6,7", nbtMax254);
        verifyReadableByVanillaRegionFile(mca, expected);
    }

    @Test
    public void testFailClosedSkipsOversizedSectorCount255ChunkUntouched() throws Exception {
        File mca = new File(tempDir, "r.255.0.mca");
        byte[] z00 = compressZlib(serializeNbt(makeChunkNbt(0, 0, "normal", 64)));
        byte[] z01 = compressZlib(serializeNbt(makeChunkNbt(0, 1, "oversized_marker", 64)));

        McaBuilder builder = new McaBuilder(700, makeDeterministicTimestamps(1L));
        builder.putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, z00);
        builder.putChunk(0, 1, 3, 255, AnvilRegionCompactor.COMP_TYPE_ZLIB, z01);
        builder.fillDeadSectorsWithNoise(2L);
        builder.writeTo(mca);
        byte[] original = Files.readAllBytes(mca.toPath());

        AnvilRegionCompactor.FileResult result = AnvilRegionCompactor.compactRegionFileByBytes(mca, 64 * 1024L, 50, 0L);
        assertEquals(AnvilRegionCompactor.FileStatus.SKIPPED_UNSUPPORTED_CHUNKS, result.status);
        assertArrayEquals(original, Files.readAllBytes(mca.toPath()));
        assertFalse(
            AnvilRegionCompactor.getTempFile(tempDir, mca.getName())
                .exists());
    }

    @Test
    public void testFailClosedSkipsExternalMccCompressionType130Untouched() throws Exception {
        File mca = new File(tempDir, "r.mcc.0.mca");
        byte[] z00 = compressZlib(serializeNbt(makeChunkNbt(0, 0, "external_mcc", 64)));

        McaBuilder builder = new McaBuilder(128, makeDeterministicTimestamps(3L));
        builder.putChunk(0, 0, 2, 1, 130, z00); // 0x80 | 2 (.mcc external bit)
        builder.fillDeadSectorsWithNoise(4L);
        builder.writeTo(mca);
        byte[] original = Files.readAllBytes(mca.toPath());

        AnvilRegionCompactor.FileResult result = AnvilRegionCompactor.compactRegionFileByBytes(mca, 64 * 1024L, 50, 0L);
        assertEquals(AnvilRegionCompactor.FileStatus.SKIPPED_UNSUPPORTED_CHUNKS, result.status);
        assertArrayEquals(original, Files.readAllBytes(mca.toPath()));
    }

    @Test
    public void testFailClosedSkipsInvalidAndCorruptRegionFilesUntouched() throws Exception {
        byte[] validPayload = compressZlib(serializeNbt(makeChunkNbt(0, 0, "ok", 64)));

        // 1. Overlapping live chunk sectors
        File overlap = new File(tempDir, "r.overlap.mca");
        McaBuilder overlapBuilder = new McaBuilder(128, makeDeterministicTimestamps(10L));
        overlapBuilder.putChunk(0, 0, 2, 3, AnvilRegionCompactor.COMP_TYPE_ZLIB, validPayload);
        overlapBuilder.putChunk(1, 0, 4, 2, AnvilRegionCompactor.COMP_TYPE_ZLIB, validPayload);
        overlapBuilder.writeTo(overlap);
        assertSkippedUntouched(overlap, AnvilRegionCompactor.FileStatus.SKIPPED_INVALID_FORMAT);

        // 2. Out-of-bounds sector offset
        File oob = new File(tempDir, "r.oob.mca");
        McaBuilder oobBuilder = new McaBuilder(128, makeDeterministicTimestamps(11L));
        oobBuilder.putRawLocation(0, 0, (127 << 8) | 4); // ends at sector 131 > 128
        oobBuilder.writeTo(oob);
        assertSkippedUntouched(oob, AnvilRegionCompactor.FileStatus.SKIPPED_INVALID_FORMAT);

        // 3. Invalid offset < 2 (points into header sector 1)
        File badOffset = new File(tempDir, "r.badoff.mca");
        McaBuilder badOffBuilder = new McaBuilder(128, makeDeterministicTimestamps(12L));
        badOffBuilder.putRawLocation(0, 0, (1 << 8) | 1);
        badOffBuilder.writeTo(badOffset);
        assertSkippedUntouched(badOffset, AnvilRegionCompactor.FileStatus.SKIPPED_INVALID_FORMAT);

        // 4. Invalid sectorCount == 0 with non-zero offset
        File zeroSec = new File(tempDir, "r.zerosec.mca");
        McaBuilder zeroSecBuilder = new McaBuilder(128, makeDeterministicTimestamps(13L));
        zeroSecBuilder.putRawLocation(0, 0, (2 << 8));
        zeroSecBuilder.writeTo(zeroSec);
        assertSkippedUntouched(zeroSec, AnvilRegionCompactor.FileStatus.SKIPPED_INVALID_FORMAT);

        // 5. Non-4096-aligned file size and < 8192 file size
        File unaligned = new File(tempDir, "r.unaligned.mca");
        writeBytes(unaligned, new byte[128 * 4096 + 17]);
        assertSkippedUntouched(unaligned, AnvilRegionCompactor.FileStatus.SKIPPED_INVALID_FORMAT);

        File tooSmall = new File(tempDir, "r.small.mca");
        writeBytes(tooSmall, new byte[4096]);
        byte[] smallOrig = Files.readAllBytes(tooSmall.toPath());
        AnvilRegionCompactor.FileResult smallRes = AnvilRegionCompactor.compactRegionFileByBytes(tooSmall, 0L, 10, 0L);
        assertEquals(AnvilRegionCompactor.FileStatus.SKIPPED_INVALID_FORMAT, smallRes.status);
        assertArrayEquals(smallOrig, Files.readAllBytes(tooSmall.toPath()));

        // 6. Corrupt zlib stream (flipped payload bytes)
        File corruptZlib = new File(tempDir, "r.corrupt_zlib.mca");
        byte[] brokenZlib = Arrays.copyOf(validPayload, validPayload.length);
        brokenZlib[brokenZlib.length / 2] ^= (byte) 0xFF;
        brokenZlib[brokenZlib.length - 1] ^= (byte) 0x55;
        McaBuilder corruptBuilder = new McaBuilder(128, makeDeterministicTimestamps(14L));
        corruptBuilder.putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, brokenZlib);
        corruptBuilder.writeTo(corruptZlib);
        assertSkippedUntouched(corruptZlib, AnvilRegionCompactor.FileStatus.SKIPPED_CORRUPT_CHUNK);

        // 7. Truncated zlib stream (EOFException during inflate)
        File truncZlib = new File(tempDir, "r.trunc_zlib.mca");
        byte[] truncated = Arrays.copyOf(validPayload, Math.max(2, validPayload.length / 2));
        McaBuilder truncBuilder = new McaBuilder(128, makeDeterministicTimestamps(15L));
        truncBuilder.putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, truncated);
        truncBuilder.writeTo(truncZlib);
        assertSkippedUntouched(truncZlib, AnvilRegionCompactor.FileStatus.SKIPPED_CORRUPT_CHUNK);

        // 8. Valid zlib stream whose first decompressed byte is NOT TAG_Compound (10)
        File nonCompound = new File(tempDir, "r.non_compound.mca");
        byte[] notNbt = compressZlib("NOT_A_TAG_COMPOUND_ROOT".getBytes(StandardCharsets.UTF_8));
        McaBuilder nonCompBuilder = new McaBuilder(128, makeDeterministicTimestamps(16L));
        nonCompBuilder.putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, notNbt);
        nonCompBuilder.writeTo(nonCompound);
        assertSkippedUntouched(nonCompound, AnvilRegionCompactor.FileStatus.SKIPPED_CORRUPT_CHUNK);

        // 9. Chunk length exceeds allocated sector bytes (4 + length > sectorCount * 4096)
        File lengthOverflow = new File(tempDir, "r.len_overflow.mca");
        McaBuilder lenOverBuilder = new McaBuilder(128, makeDeterministicTimestamps(17L));
        lenOverBuilder.putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, validPayload);
        lenOverBuilder.writeTo(lengthOverflow);
        try (RandomAccessFile raf = new RandomAccessFile(lengthOverflow, "rw")) {
            raf.seek(2L * 4096L);
            raf.writeInt(4093); // 4 + 4093 = 4097 > 4096!
        }
        assertSkippedUntouched(lengthOverflow, AnvilRegionCompactor.FileStatus.SKIPPED_INVALID_FORMAT);

        // 10. Chunk length < 2 (empty payload)
        File lengthTooSmall = new File(tempDir, "r.len_small.mca");
        McaBuilder lenSmallBuilder = new McaBuilder(128, makeDeterministicTimestamps(18L));
        lenSmallBuilder.putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, validPayload);
        lenSmallBuilder.writeTo(lengthTooSmall);
        try (RandomAccessFile raf = new RandomAccessFile(lengthTooSmall, "rw")) {
            raf.seek(2L * 4096L);
            raf.writeInt(1); // length < 2!
        }
        assertSkippedUntouched(lengthTooSmall, AnvilRegionCompactor.FileStatus.SKIPPED_INVALID_FORMAT);
    }

    @Test
    public void testSkipsBelowThresholdAndLowDiskSpaceUntouched() throws Exception {
        byte[] validPayload = compressZlib(serializeNbt(makeChunkNbt(0, 0, "threshold_test", 64)));

        // Case 1: Below minDeadMiB (1 MiB file, 99% dead, threshold = 8 MiB) -> skipped without opening!
        File smallBloated = new File(tempDir, "r.small_bloat.mca");
        McaBuilder smallBuilder = new McaBuilder(256, makeDeterministicTimestamps(20L));
        smallBuilder.putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, validPayload);
        smallBuilder.writeTo(smallBloated);
        byte[] smallOrig = Files.readAllBytes(smallBloated.toPath());
        AnvilRegionCompactor.FileResult smallRes = AnvilRegionCompactor.compactRegionFile(smallBloated, 8, 50);
        assertEquals(AnvilRegionCompactor.FileStatus.SKIPPED_BELOW_THRESHOLD, smallRes.status);
        assertArrayEquals(smallOrig, Files.readAllBytes(smallBloated.toPath()));

        // Case 2: Enough dead bytes (>= 64 KiB) but below minDeadPercent (25% < 50%) -> skipped!
        File lowPct = new File(tempDir, "r.low_pct.mca");
        McaBuilder lowPctBuilder = new McaBuilder(100, makeDeterministicTimestamps(21L));
        // 73 live sectors (sectors 2..74), 25 dead sectors (25% dead = 100 KiB >= 64 KiB, < 50%).
        for (int i = 0; i < 73; i++) {
            lowPctBuilder.putChunk(i & 31, i >>> 5, 2 + i, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, validPayload);
        }
        lowPctBuilder.writeTo(lowPct);
        byte[] lowPctOrig = Files.readAllBytes(lowPct.toPath());
        AnvilRegionCompactor.FileResult lowPctRes = AnvilRegionCompactor
            .compactRegionFileByBytes(lowPct, 64 * 1024L, 50, 0L);
        assertEquals(AnvilRegionCompactor.FileStatus.SKIPPED_BELOW_THRESHOLD, lowPctRes.status);
        assertArrayEquals(lowPctOrig, Files.readAllBytes(lowPct.toPath()));

        // Case 3: Low disk space guard -> skipped untouched!
        AnvilRegionCompactor.FileResult lowDiskRes = AnvilRegionCompactor
            .compactRegionFileByBytes(smallBloated, 64 * 1024L, 50, Long.MAX_VALUE / 2L);
        assertEquals(AnvilRegionCompactor.FileStatus.SKIPPED_LOW_DISK_SPACE, lowDiskRes.status);
        assertArrayEquals(smallOrig, Files.readAllBytes(smallBloated.toPath()));
    }

    @Test
    public void testOrphanBackupRecoveryStaleTempCleanupAndBackupSwapRollback() throws Exception {
        File worldDir = new File(tempDir, "world_recovery");
        File regionDir = new File(worldDir, "region");
        assertTrue(regionDir.mkdirs());

        // 1. Stale .tmp file -> must be deleted!
        File staleTmp = AnvilRegionCompactor.getTempFile(regionDir, "r.0.0.mca");
        writeBytes(staleTmp, "partial_tmp_data".getBytes(StandardCharsets.UTF_8));

        // 2. Orphaned .bak whose primary r.1.2.mca is missing -> must be restored AND compacted!
        NBTTagCompound recoveredNbt = makeChunkNbt(5, 6, "recovered_chunk", 100);
        byte[] recoveredPayload = compressZlib(serializeNbt(recoveredNbt));
        File orphanBak = AnvilRegionCompactor.getBackupFile(regionDir, "r.1.2.mca");
        McaBuilder orphanBuilder = new McaBuilder(128, makeDeterministicTimestamps(30L));
        orphanBuilder.putChunk(5, 6, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, recoveredPayload);
        orphanBuilder.writeTo(orphanBak);

        // 3. Leftover .bak alongside an EXISTING primary r.3.4.mca -> primary MUST NOT be overwritten!
        File existingPrimary = new File(regionDir, "r.3.4.mca");
        NBTTagCompound primaryNbt = makeChunkNbt(0, 0, "primary_wins", 64);
        McaBuilder primaryBuilder = new McaBuilder(3, makeDeterministicTimestamps(31L));
        primaryBuilder
            .putChunk(0, 0, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, compressZlib(serializeNbt(primaryNbt)));
        primaryBuilder.writeTo(existingPrimary);
        byte[] primaryBytesBefore = Files.readAllBytes(existingPrimary.toPath());
        File leftoverBak = AnvilRegionCompactor.getBackupFile(regionDir, "r.3.4.mca");
        writeBytes(leftoverBak, "old_backup_must_not_overwrite".getBytes(StandardCharsets.UTF_8));

        AnvilRegionCompactor.WorldSummary summary = AnvilRegionCompactor
            .compactWorldRegionsByBytes(worldDir, 64 * 1024L, 50, 0L);

        assertEquals(1, summary.regionDirsScanned);
        assertEquals(1, summary.staleTempsDeleted);
        assertEquals(1, summary.backupsRecovered);
        assertEquals(2, summary.filesScanned);
        assertEquals(1, summary.filesCompacted);
        assertFalse("Stale .tmp must be deleted", staleTmp.exists());
        assertFalse("Recovered .bak must be moved to primary", orphanBak.exists());

        File recoveredPrimary = new File(regionDir, "r.1.2.mca");
        assertTrue("Recovered primary must exist", recoveredPrimary.isFile());
        assertEquals(3L * AnvilRegionCompactor.SECTOR_BYTES, recoveredPrimary.length());
        Map<String, NBTTagCompound> expectedRecovered = new LinkedHashMap<String, NBTTagCompound>();
        expectedRecovered.put("5,6", recoveredNbt);
        verifyReadableByVanillaRegionFile(recoveredPrimary, expectedRecovered);

        assertArrayEquals(
            "Existing primary must never be overwritten by leftover backup",
            primaryBytesBefore,
            Files.readAllBytes(existingPrimary.toPath()));

        // 4. Directly verify Windows-safe backup swap fallback happy path AND failure rollback.
        File swapDir = new File(tempDir, "swap_test");
        assertTrue(swapDir.mkdirs());
        File swapTarget = new File(swapDir, "r.7.7.mca");
        File swapTmp = AnvilRegionCompactor.getTempFile(swapDir, "r.7.7.mca");
        byte[] oldData = "ORIGINAL_REGION_CONTENT".getBytes(StandardCharsets.UTF_8);
        byte[] newData = "COMPACTED_REGION_CONTENT_NEW".getBytes(StandardCharsets.UTF_8);
        writeBytes(swapTarget, oldData);
        writeBytes(swapTmp, newData);

        AnvilRegionCompactor.replaceViaBackupSwap(swapTmp, swapTarget, newData.length, "r.7.7.mca");
        assertArrayEquals(newData, Files.readAllBytes(swapTarget.toPath()));
        assertFalse(swapTmp.exists());
        assertFalse(
            AnvilRegionCompactor.getBackupFile(swapDir, "r.7.7.mca")
                .exists());

        // Trigger rollback via expected-size mismatch: swapTarget must be restored to newData!
        byte[] badTmpData = "WRONG_SIZE".getBytes(StandardCharsets.UTF_8);
        writeBytes(swapTmp, badTmpData);
        try {
            AnvilRegionCompactor.replaceViaBackupSwap(swapTmp, swapTarget, 999999L, "r.7.7.mca");
            fail("Expected IOException on post-swap size mismatch");
        } catch (IOException expectedErr) {
            // Expected
        }
        assertArrayEquals("Target must be rolled back from .bak", newData, Files.readAllBytes(swapTarget.toPath()));
    }

    @Test
    public void testMultiDimensionDiscoveryAndSymlinkEscapeProtection() throws Exception {
        File worldDir = new File(tempDir, "multi_dim_world");
        File overworldRegion = new File(worldDir, "region");
        File netherRegion = new File(worldDir, "DIM-1/region");
        File personalDimRegion = new File(worldDir, "PERSONAL_DIM_180/region");
        File ignoredSubDir = new File(worldDir, "DIM_NO_REGION/other");
        assertTrue(overworldRegion.mkdirs());
        assertTrue(netherRegion.mkdirs());
        assertTrue(personalDimRegion.mkdirs());
        assertTrue(ignoredSubDir.mkdirs());
        writeBytes(new File(worldDir, "level.dat"), new byte[] { 10, 0, 0, 0 });

        NBTTagCompound owNbt = makeChunkNbt(0, 0, "overworld", 64);
        NBTTagCompound netherNbt = makeChunkNbt(1, 2, "nether", 64);
        NBTTagCompound pdimNbt = makeChunkNbt(1, 1, "personal_dim_180", 128);
        NBTTagCompound healthyNbt = makeChunkNbt(3, 3, "already_healthy", 64);

        File owBloated = new File(overworldRegion, "r.0.0.mca");
        writeBloatedSingleChunk(owBloated, 0, 0, owNbt, 128, 41L);

        File owHealthy = new File(overworldRegion, "r.0.1.mca");
        writeBloatedSingleChunk(owHealthy, 3, 3, healthyNbt, 3, 42L);
        byte[] owHealthyOrig = Files.readAllBytes(owHealthy.toPath());

        File netherBloated = new File(netherRegion, "r.-1.0.mca");
        writeBloatedSingleChunk(netherBloated, 1, 2, netherNbt, 150, 43L);

        File pdimBloated = new File(personalDimRegion, "r.0.0.mca");
        writeBloatedSingleChunk(pdimBloated, 1, 1, pdimNbt, 200, 44L);

        // Unrelated .mca outside a "region/" folder must be ignored.
        File ignoredMca = new File(ignoredSubDir, "r.9.9.mca");
        writeBloatedSingleChunk(ignoredMca, 0, 0, owNbt, 128, 45L);
        byte[] ignoredOrig = Files.readAllBytes(ignoredMca.toPath());

        // Symlinked dimension escaping worldDir must NEVER be followed or modified!
        File outsideDir = new File(tempDir, "outside_world_escape");
        File outsideRegion = new File(outsideDir, "region");
        assertTrue(outsideRegion.mkdirs());
        File outsideMca = new File(outsideRegion, "r.9.9.mca");
        writeBloatedSingleChunk(outsideMca, 0, 0, owNbt, 128, 46L);
        byte[] outsideOrig = Files.readAllBytes(outsideMca.toPath());

        boolean symlinkCreated = false;
        try {
            Files.createSymbolicLink(new File(worldDir, "DIM_ESCAPE").toPath(), outsideDir.toPath());
            symlinkCreated = true;
        } catch (UnsupportedOperationException | IOException ignored) {
            // Symlinks may require elevated privileges on Windows.
        }

        AnvilRegionCompactor.WorldSummary summary = AnvilRegionCompactor
            .compactWorldRegionsByBytes(worldDir, 64 * 1024L, 50, 0L);

        assertEquals(3, summary.regionDirsScanned);
        assertEquals(4, summary.filesScanned);
        assertEquals(3, summary.filesCompacted);
        assertEquals(1, summary.filesSkipped);
        assertEquals(3, summary.compactedFiles.size());
        assertTrue(summary.totalReclaimedBytes > 0L);

        assertEquals(3L * AnvilRegionCompactor.SECTOR_BYTES, owBloated.length());
        assertEquals(3L * AnvilRegionCompactor.SECTOR_BYTES, netherBloated.length());
        assertEquals(3L * AnvilRegionCompactor.SECTOR_BYTES, pdimBloated.length());
        assertArrayEquals(owHealthyOrig, Files.readAllBytes(owHealthy.toPath()));
        assertArrayEquals(ignoredOrig, Files.readAllBytes(ignoredMca.toPath()));
        if (symlinkCreated) {
            assertArrayEquals(
                "Symlink escaping world root must never be modified",
                outsideOrig,
                Files.readAllBytes(outsideMca.toPath()));
        }

        verifySingleChunkReadable(owBloated, 0, 0, owNbt);
        verifySingleChunkReadable(netherBloated, 1, 2, netherNbt);
        verifySingleChunkReadable(pdimBloated, 1, 1, pdimNbt);
    }

    @Test
    public void testConfigDefaultsClampingAndPreservation() throws Exception {
        assertEquals(true, OcRiscVConfig.DEFAULT_ENABLE_AUTO_REGION_COMPACTION);
        assertEquals(8, OcRiscVConfig.DEFAULT_REGION_COMPACTION_MIN_DEAD_MIB);
        assertEquals(50, OcRiscVConfig.DEFAULT_REGION_COMPACTION_MIN_DEAD_PERCENT);

        OcRiscVConfig.regionCompactionMinDeadMiB = -5;
        assertEquals(1, OcRiscVConfig.getRegionCompactionMinDeadMiBClamped());
        OcRiscVConfig.regionCompactionMinDeadMiB = 9999;
        assertEquals(1024, OcRiscVConfig.getRegionCompactionMinDeadMiBClamped());

        OcRiscVConfig.regionCompactionMinDeadPercent = 1;
        assertEquals(10, OcRiscVConfig.getRegionCompactionMinDeadPercentClamped());
        OcRiscVConfig.regionCompactionMinDeadPercent = 100;
        assertEquals(99, OcRiscVConfig.getRegionCompactionMinDeadPercentClamped());

        File cfgFile = new File(tempDir, "region_compactor.cfg");
        writeBytes(
            cfgFile,
            ("# Configuration file\n\ngeneral {\n" + "    I:configVersion=6\n"
                + "    I:maxRamMiB=768\n"
                + "    B:enableAutoRegionCompaction=false\n"
                + "    I:regionCompactionMinDeadMiB=32\n"
                + "    I:regionCompactionMinDeadPercent=75\n"
                + "}\n").getBytes(StandardCharsets.UTF_8));

        int savedMaxRamMiB = OcRiscVConfig.maxRamMiB;
        try {
            OcRiscVConfig.synchronizeConfiguration(cfgFile);
            assertEquals(6, OcRiscVConfig.configVersion);
            assertEquals(768, OcRiscVConfig.maxRamMiB);
            assertFalse(OcRiscVConfig.enableAutoRegionCompaction);
            assertEquals(32, OcRiscVConfig.regionCompactionMinDeadMiB);
            assertEquals(75, OcRiscVConfig.regionCompactionMinDeadPercent);
        } finally {
            OcRiscVConfig.setMaxRamMiB(savedMaxRamMiB);
        }
    }

    // ---- Test Helpers ----

    private static void assertSkippedUntouched(File mca, AnvilRegionCompactor.FileStatus expectedStatus)
        throws IOException {
        byte[] before = Files.readAllBytes(mca.toPath());
        AnvilRegionCompactor.FileResult res = AnvilRegionCompactor.compactRegionFileByBytes(mca, 64 * 1024L, 50, 0L);
        assertEquals("Unexpected status for " + mca.getName(), expectedStatus, res.status);
        assertArrayEquals(
            "File must remain byte-for-byte untouched: " + mca.getName(),
            before,
            Files.readAllBytes(mca.toPath()));
        assertFalse(
            AnvilRegionCompactor.getTempFile(mca.getParentFile(), mca.getName())
                .exists());
    }

    private static void writeBloatedSingleChunk(File mca, int cx, int cz, NBTTagCompound nbt, int totalSectors,
        long seed) throws IOException {
        byte[] payload = compressZlib(serializeNbt(nbt));
        McaBuilder builder = new McaBuilder(totalSectors, makeDeterministicTimestamps(seed));
        builder.putChunk(cx, cz, 2, 1, AnvilRegionCompactor.COMP_TYPE_ZLIB, payload);
        builder.fillDeadSectorsWithNoise(seed + 100L);
        builder.writeTo(mca);
    }

    private static void verifySingleChunkReadable(File mca, int cx, int cz, NBTTagCompound expectedNbt)
        throws IOException {
        Map<String, NBTTagCompound> expected = new LinkedHashMap<String, NBTTagCompound>();
        expected.put(cx + "," + cz, expectedNbt);
        verifyReadableByVanillaRegionFile(mca, expected);
    }

    private static void verifyReadableByVanillaRegionFile(File mca, Map<String, NBTTagCompound> expectedChunks)
        throws IOException {
        RegionFile rf = new RegionFile(mca);
        try {
            for (int z = 0; z < 32; z++) {
                for (int x = 0; x < 32; x++) {
                    String key = x + "," + z;
                    NBTTagCompound expected = expectedChunks.get(key);
                    if (expected != null) {
                        assertTrue("Expected chunk " + key + " to exist", rf.chunkExists(x, z));
                        DataInputStream dis = rf.getChunkDataInputStream(x, z);
                        assertNotNull("Expected readable DataInputStream for chunk " + key, dis);
                        try {
                            NBTTagCompound actual = CompressedStreamTools.read(dis);
                            assertEquals("Chunk NBT mismatch at " + key, expected, actual);
                        } finally {
                            dis.close();
                        }
                    } else {
                        assertFalse("Unexpected chunk present at " + key, rf.chunkExists(x, z));
                    }
                }
            }
        } finally {
            rf.close();
        }
    }

    private static int getLocationSectorCount(byte[] mcaBytes, int x, int z) {
        int slot = x + z * 32;
        int entry = ByteBuffer.wrap(mcaBytes, slot * 4, 4)
            .getInt();
        return entry & 0xFF;
    }

    private static void assertRawChunkRecord(byte[] mcaBytes, int x, int z, int expectedCompType,
        byte[] expectedPayload) {
        int slot = x + z * 32;
        int entry = ByteBuffer.wrap(mcaBytes, slot * 4, 4)
            .getInt();
        assertTrue("Expected non-zero location for (" + x + "," + z + ")", entry != 0);
        int offset = entry >>> 8;
        int pos = offset * AnvilRegionCompactor.SECTOR_BYTES;
        int len = ByteBuffer.wrap(mcaBytes, pos, 4)
            .getInt();
        assertEquals(expectedPayload.length + 1, len);
        assertEquals(expectedCompType, mcaBytes[pos + 4] & 0xFF);
        byte[] actualPayload = Arrays.copyOfRange(mcaBytes, pos + 5, pos + 5 + expectedPayload.length);
        assertArrayEquals(expectedPayload, actualPayload);
    }

    private static NBTTagCompound makeChunkNbt(int cx, int cz, String label, int dataBytes) {
        NBTTagCompound root = new NBTTagCompound();
        NBTTagCompound level = new NBTTagCompound();
        level.setInteger("xPos", cx);
        level.setInteger("zPos", cz);
        level.setLong("LastUpdate", 33440866L + cx * 31L + cz);
        level.setString("TestLabel", label);
        byte[] data = new byte[dataBytes];
        new Random((cx * 1009L) ^ (cz * 9173L) ^ label.hashCode()).nextBytes(data);
        level.setByteArray("TestData", data);
        root.setTag("Level", level);
        return root;
    }

    private static byte[] serializeNbt(NBTTagCompound tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            CompressedStreamTools.write(tag, dos);
        }
        return baos.toByteArray();
    }

    private static byte[] compressZlib(byte[] raw) {
        return compressZlibWithLevel(raw, Deflater.DEFAULT_COMPRESSION);
    }

    private static byte[] compressZlibWithLevel(byte[] raw, int level) {
        Deflater deflater = new Deflater(level);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream baos = new ByteArrayOutputStream(raw.length + 64);
            byte[] buf = new byte[8192];
            while (!deflater.finished()) {
                int n = deflater.deflate(buf);
                if (n > 0) {
                    baos.write(buf, 0, n);
                }
            }
            return baos.toByteArray();
        } finally {
            deflater.end();
        }
    }

    private static byte[] compressGzip(byte[] raw) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzos = new GZIPOutputStream(baos)) {
            gzos.write(raw);
        }
        return baos.toByteArray();
    }

    /**
     * Produces a valid zlib-compressed {@link NBTTagCompound} whose compressed byte length equals
     * {@code targetCompressedLen} exactly (using {@link Deflater#NO_COMPRESSION} stored blocks).
     */
    private static byte[] makeExactLengthZlibNbt(int targetCompressedLen, int cx, int cz) throws IOException {
        int padLen = Math.max(1, targetCompressedLen - 64);
        for (int attempt = 0; attempt < 8; attempt++) {
            NBTTagCompound tag = new NBTTagCompound();
            tag.setInteger("xPos", cx);
            tag.setInteger("zPos", cz);
            byte[] pad = new byte[padLen];
            for (int i = 0; i < pad.length; i++) {
                pad[i] = (byte) ((i * 31 + cx + cz) & 0xFF);
            }
            tag.setByteArray("pad", pad);
            byte[] compressed = compressZlibWithLevel(serializeNbt(tag), Deflater.NO_COMPRESSION);
            int diff = targetCompressedLen - compressed.length;
            if (diff == 0) {
                return compressed;
            }
            padLen += diff;
        }
        throw new AssertionError("Could not produce exact zlib length " + targetCompressedLen);
    }

    private static NBTTagCompound readZlibNbt(byte[] zlibPayload) throws IOException {
        InflaterInputStream iis = new InflaterInputStream(new ByteArrayInputStream(zlibPayload));
        try (DataInputStream dis = new DataInputStream(iis)) {
            return CompressedStreamTools.read(dis);
        }
    }

    private static byte[] makeDeterministicTimestamps(long seed) {
        byte[] ts = new byte[AnvilRegionCompactor.SECTOR_BYTES];
        new Random(seed).nextBytes(ts);
        return ts;
    }

    private static void writeBytes(File file, byte[] data) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(data);
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null) {
            return;
        }
        Path p = file.toPath();
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) {
                    deleteRecursive(child);
                }
            }
        }
        try {
            Files.deleteIfExists(p);
        } catch (IOException ignored) {
            file.delete();
        }
    }

    private static final class McaBuilder {

        private final int totalSectors;
        private final byte[] bytes;
        private final boolean[] usedSectors;

        McaBuilder(int totalSectors, byte[] timestamps) {
            this.totalSectors = totalSectors;
            this.bytes = new byte[totalSectors * AnvilRegionCompactor.SECTOR_BYTES];
            this.usedSectors = new boolean[totalSectors];
            this.usedSectors[0] = true;
            this.usedSectors[1] = true;
            System.arraycopy(timestamps, 0, this.bytes, AnvilRegionCompactor.SECTOR_BYTES, timestamps.length);
        }

        void putRawLocation(int x, int z, int locationEntry) {
            int slot = x + z * 32;
            ByteBuffer.wrap(bytes, slot * 4, 4)
                .putInt(locationEntry);
        }

        void putChunk(int x, int z, int sectorOffset, int sectorCount, int compType, byte[] payload) {
            putRawLocation(x, z, (sectorOffset << 8) | (sectorCount & 0xFF));
            int pos = sectorOffset * AnvilRegionCompactor.SECTOR_BYTES;
            ByteBuffer.wrap(bytes, pos, 4)
                .putInt(payload.length + 1);
            bytes[pos + 4] = (byte) compType;
            System.arraycopy(payload, 0, bytes, pos + 5, payload.length);
            for (int s = sectorOffset; s < sectorOffset + sectorCount && s < totalSectors; s++) {
                usedSectors[s] = true;
            }
        }

        void fillDeadSectorsWithNoise(long seed) {
            Random rng = new Random(seed);
            byte[] noise = new byte[AnvilRegionCompactor.SECTOR_BYTES];
            for (int s = 2; s < totalSectors; s++) {
                if (!usedSectors[s]) {
                    rng.nextBytes(noise);
                    // Ensure sector is non-zero just like real trailing bloat in r.0.0.mca.
                    noise[0] = (byte) ((s & 0x7F) | 1);
                    System.arraycopy(
                        noise,
                        0,
                        bytes,
                        s * AnvilRegionCompactor.SECTOR_BYTES,
                        AnvilRegionCompactor.SECTOR_BYTES);
                }
            }
        }

        void writeTo(File file) throws IOException {
            writeBytes(file, bytes);
        }
    }
}
