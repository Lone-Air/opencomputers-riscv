package com.ocriscv.storage.disk;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;

import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.VirtioBlockDevice;

/**
 * Pure-Java 64-bit GPT &amp; Protective MBR repair utility for sparse virtual hard disks ({@code .svhd}).
 *
 * <p>
 * When a smaller GPT-partitioned disk image (for example, a 4 GiB OS image with either 128 or 8
 * partition entries) is flashed onto a larger virtual HDD or OpenComputers RAID (for example, 8 GiB
 * or 64 GiB), the Backup GPT Header and Backup Partition Entry Array remain stranded at the old
 * image's end-of-disk LBA instead of the new device's {@code LastLBA}. If the Primary GPT Header at
 * LBA 1 is corrupted or truncated, or if LBA 0 lacks a {@code 0xEE} Protective MBR, TianoCore EDK II
 * {@code PartitionDxe} falls back strictly to {@code Media->LastBlock} (all zeros on the larger disk)
 * and fails to mount any partitions.
 *
 * <p>
 * Provides two strictly bounded, 64-bit LBA-clean repair modes:
 * <ul>
 * <li><b>Mode A ({@link #repairAfterDownload})</b>: invoked by the Data Downloader right after
 * streaming an image into a newly created {@code .svhd} backend, with knowledge of the source image's
 * virtual size. Supports Backup-to-Primary recovery from {@code sourceLastLba} or
 * {@code Primary.AlternateLBA}, relocates Backup GPT to {@code diskLastLba}, updates
 * {@code AlternateLBA}/{@code LastUsableLBA} &amp; CRC32s, and updates/synthesizes the Protective
 * MBR.</li>
 * <li><b>Mode B ({@link #autoHealIfSafeOnOpen})</b>: invoked when opening an already-flashed
 * read-write {@code .svhd} in a RISC-V VM. Runs an O(1) fast-path check on healthy disks and enforces
 * a strict non-destructive guard verifying that every target EOF sector in
 * {@code [newBackupTblLba .. diskLastLba]} is all-zero before writing.</li>
 * </ul>
 */
public final class GptImageRepair {

    public static final int SECTOR_SIZE = VirtioBlockDevice.SECTOR_SIZE;
    public static final long MIN_GPT_SECTORS = 34L;
    public static final long MIN_GPT_BYTES = MIN_GPT_SECTORS * (long) SECTOR_SIZE;

    private static final byte[] GPT_SIGNATURE = "EFI PART".getBytes(StandardCharsets.US_ASCII);
    private static final long GPT_REVISION_1_0 = 0x0001_0000L;
    private static final int MIN_HEADER_SIZE = 92;
    private static final int MAX_HEADER_SIZE = SECTOR_SIZE;
    private static final int MAX_NUM_ENTRIES = 16384;
    private static final int MIN_ENTRY_SIZE = 128;
    private static final int MAX_ENTRY_SIZE = 1024;
    private static final int MBR_PARTITION_TABLE_OFFSET = 446;
    private static final int MBR_TYPE_PROTECTIVE_GPT = 0xEE;
    private static final long MBR_MAX_SIZE_LBA = 0xFFFF_FFFFL;

    /**
     * Standard power-of-2 disk image sizes probed in Mode B when Primary GPT at LBA 1 is invalid
     * (16 MiB .. 64 GiB). Unallocated probes on {@link SparseDiskBlockBackend} are O(1) array lookups.
     */
    private static final long[] POWER_OF_TWO_PROBE_BYTES = new long[] { 16L * 1024L * 1024L, 32L * 1024L * 1024L,
        64L * 1024L * 1024L, 128L * 1024L * 1024L, 256L * 1024L * 1024L, 512L * 1024L * 1024L,
        1024L * 1024L * 1024L, 2L * 1024L * 1024L * 1024L, 4L * 1024L * 1024L * 1024L,
        8L * 1024L * 1024L * 1024L, 16L * 1024L * 1024L * 1024L, 32L * 1024L * 1024L * 1024L,
        64L * 1024L * 1024L * 1024L };

    private GptImageRepair() {}

    /**
     * Immutable outcome describing whether any GPT/PMBR structures were modified on the disk backend.
     */
    public static final class RepairResult {

        public static final RepairResult NO_OP = new RepairResult(
            false,
            false,
            false,
            false,
            false,
            -1L,
            -1L,
            -1L,
            "No GPT repair needed");

        public final boolean repaired;
        public final boolean recoveredPrimaryFromBackup;
        public final boolean updatedPrimaryAndBackup;
        public final boolean updatedProtectiveMbr;
        public final boolean synthesizedProtectiveMbr;
        public final long oldAlternateLba;
        public final long newAlternateLba;
        public final long newLastUsableLba;
        public final String summary;

        RepairResult(boolean repaired, boolean recoveredPrimaryFromBackup, boolean updatedPrimaryAndBackup,
            boolean updatedProtectiveMbr, boolean synthesizedProtectiveMbr, long oldAlternateLba,
            long newAlternateLba, long newLastUsableLba, String summary) {
            this.repaired = repaired;
            this.recoveredPrimaryFromBackup = recoveredPrimaryFromBackup;
            this.updatedPrimaryAndBackup = updatedPrimaryAndBackup;
            this.updatedProtectiveMbr = updatedProtectiveMbr;
            this.synthesizedProtectiveMbr = synthesizedProtectiveMbr;
            this.oldAlternateLba = oldAlternateLba;
            this.newAlternateLba = newAlternateLba;
            this.newLastUsableLba = newLastUsableLba;
            this.summary = summary != null ? summary : "";
        }
    }

    private static final class ParsedGpt {

        final byte[] headerSector;
        final int headerSize;
        final long myLba;
        final long alternateLba;
        final long firstUsableLba;
        final long lastUsableLba;
        final long partEntryLba;
        final int numEntries;
        final int entrySize;
        final long entrySectors;
        final byte[] entryArray;
        final long maxActivePartEndingLba;

        ParsedGpt(byte[] headerSector, int headerSize, long myLba, long alternateLba, long firstUsableLba,
            long lastUsableLba, long partEntryLba, int numEntries, int entrySize, long entrySectors,
            byte[] entryArray, long maxActivePartEndingLba) {
            this.headerSector = headerSector;
            this.headerSize = headerSize;
            this.myLba = myLba;
            this.alternateLba = alternateLba;
            this.firstUsableLba = firstUsableLba;
            this.lastUsableLba = lastUsableLba;
            this.partEntryLba = partEntryLba;
            this.numEntries = numEntries;
            this.entrySize = entrySize;
            this.entrySectors = entrySectors;
            this.entryArray = entryArray;
            this.maxActivePartEndingLba = maxActivePartEndingLba;
        }
    }

    /**
     * Mode A: Post-download GPT &amp; Protective MBR repair immediately after streaming a disk image
     * into {@code backend} (before closing/committing).
     *
     * @param backend                writable target disk backend ({@link SparseDiskBlockBackend} or any
     *                               512-byte sector {@link VirtioBlockDevice.BlockBackend})
     * @param sourceVirtualSizeBytes virtual byte length of the source image that was streamed
     * @return immutable {@link RepairResult} describing any updates performed
     * @throws IOException on block I/O failure
     */
    public static RepairResult repairAfterDownload(VirtioBlockDevice.BlockBackend backend, long sourceVirtualSizeBytes)
        throws IOException {
        if (backend == null || backend.isReadOnly()) {
            return RepairResult.NO_OP;
        }
        long diskBytes = backend.getSizeBytes();
        if (diskBytes < MIN_GPT_BYTES) {
            return RepairResult.NO_OP;
        }
        long diskLastLba = diskBytes / (long) SECTOR_SIZE - 1L;
        if (diskLastLba < 33L) {
            return RepairResult.NO_OP;
        }

        byte[] mbr = new byte[SECTOR_SIZE];
        byte[] lba1 = new byte[SECTOR_SIZE];
        backend.read(0L, mbr, 0, SECTOR_SIZE);
        backend.read((long) SECTOR_SIZE, lba1, 0, SECTOR_SIZE);

        long srcLastLba = (sourceVirtualSizeBytes >= MIN_GPT_BYTES)
            ? (sourceVirtualSizeBytes / (long) SECTOR_SIZE - 1L)
            : -1L;

        ParsedGpt primary = tryParseAndValidateGpt(backend, 1L, lba1, diskLastLba, true);
        ParsedGpt sourceGpt = null;
        boolean recoveredFromBackup = false;

        if (primary != null) {
            sourceGpt = primary;
        } else {
            // Backup-to-Primary recovery: probe sourceVirtualSizeBytes EOF, Primary.AlternateLBA, and diskLastLba.
            long[] candidates = collectModeABackupCandidates(lba1, srcLastLba, diskLastLba);
            for (int i = 0; i < candidates.length; i++) {
                long candLba = candidates[i];
                if (candLba < 33L || candLba > diskLastLba) {
                    continue;
                }
                byte[] candHdr = new byte[SECTOR_SIZE];
                backend.read(candLba * (long) SECTOR_SIZE, candHdr, 0, SECTOR_SIZE);
                ParsedGpt backup = tryParseAndValidateGpt(backend, candLba, candHdr, diskLastLba, false);
                if (backup != null) {
                    sourceGpt = backup;
                    recoveredFromBackup = true;
                    break;
                }
            }
        }

        if (sourceGpt == null) {
            return RepairResult.NO_OP;
        }

        long newBackupTblLba = diskLastLba - sourceGpt.entrySectors;
        long newLastUsableLba = newBackupTblLba - 1L;
        long primaryEntryLba = recoveredFromBackup ? 2L : sourceGpt.partEntryLba;

        // Strict geometry & partition bounds safety checks.
        if (newBackupTblLba <= primaryEntryLba + sourceGpt.entrySectors - 1L) {
            return RepairResult.NO_OP;
        }
        if (sourceGpt.firstUsableLba < primaryEntryLba + sourceGpt.entrySectors) {
            return RepairResult.NO_OP;
        }
        if (newLastUsableLba < sourceGpt.firstUsableLba) {
            return RepairResult.NO_OP;
        }
        if (sourceGpt.maxActivePartEndingLba > 0L && newLastUsableLba < sourceGpt.maxActivePartEndingLba) {
            return RepairResult.NO_OP;
        }

        boolean needsGptWrite = recoveredFromBackup
            || sourceGpt.alternateLba != diskLastLba
            || sourceGpt.lastUsableLba < newLastUsableLba
            || (sourceGpt.maxActivePartEndingLba > 0L && sourceGpt.lastUsableLba < sourceGpt.maxActivePartEndingLba)
            || !isValidBackupAtEof(backend, diskLastLba, sourceGpt, newBackupTblLba, newLastUsableLba);

        boolean needsPmbrUpdate = isExistingPmbrNeedingSizeUpdate(mbr, diskLastLba);
        boolean needsPmbrSynth = isAllZero(mbr, 0, SECTOR_SIZE);

        if (!needsGptWrite && !needsPmbrUpdate && !needsPmbrSynth) {
            return RepairResult.NO_OP;
        }

        long oldAlt = recoveredFromBackup ? sourceGpt.myLba : sourceGpt.alternateLba;
        if (needsGptWrite) {
            writeRepairedGptTables(
                backend,
                sourceGpt,
                recoveredFromBackup,
                primaryEntryLba,
                newBackupTblLba,
                newLastUsableLba,
                diskLastLba);
        }

        boolean updatedPmbr = false;
        boolean synthPmbr = false;
        if (needsPmbrUpdate) {
            updateProtectiveMbrSize(mbr, diskLastLba);
            backend.write(0L, mbr, 0, SECTOR_SIZE);
            updatedPmbr = true;
        } else if (needsPmbrSynth) {
            byte[] synth = buildProtectiveMbr(diskLastLba);
            backend.write(0L, synth, 0, SECTOR_SIZE);
            synthPmbr = true;
        }

        String summary = buildSummary(
            recoveredFromBackup,
            needsGptWrite,
            updatedPmbr,
            synthPmbr,
            oldAlt,
            diskLastLba,
            newLastUsableLba,
            sourceGpt.numEntries);
        return new RepairResult(
            true,
            recoveredFromBackup,
            needsGptWrite,
            updatedPmbr,
            synthPmbr,
            oldAlt,
            diskLastLba,
            newLastUsableLba,
            summary);
    }

    /**
     * Mode B: Non-destructive, O(1)-fast-path auto-heal invoked when opening an already-flashed
     * read-write {@code .svhd} backend in a RISC-V VM.
     *
     * <p>
     * Never writes to {@code [newBackupTblLba .. diskLastLba]} unless every single byte in that
     * trailing range is strictly all-zero (except when only repairing a missing/stale Protective MBR
     * while the Backup GPT at {@code diskLastLba} is already valid).
     *
     * @param backend writable sparse disk backend
     * @return immutable {@link RepairResult} describing any updates performed
     * @throws IOException on block I/O failure
     */
    public static RepairResult autoHealIfSafeOnOpen(VirtioBlockDevice.BlockBackend backend) throws IOException {
        if (backend == null || backend.isReadOnly()) {
            return RepairResult.NO_OP;
        }
        long diskBytes = backend.getSizeBytes();
        if (diskBytes < MIN_GPT_BYTES) {
            return RepairResult.NO_OP;
        }
        long diskLastLba = diskBytes / (long) SECTOR_SIZE - 1L;
        if (diskLastLba < 34L) {
            return RepairResult.NO_OP;
        }

        byte[] mbr = new byte[SECTOR_SIZE];
        byte[] lba1 = new byte[SECTOR_SIZE];
        backend.read(0L, mbr, 0, SECTOR_SIZE);
        backend.read((long) SECTOR_SIZE, lba1, 0, SECTOR_SIZE);

        // Fast O(1) healthy check: valid Primary header pointing to diskLastLba + valid 0xEE PMBR +
        // "EFI PART" signature at diskLastLba -> immediately return NO_OP in 3 sector reads!
        if (isPrimaryHeaderQuickHealthy(lba1, diskLastLba) && hasHealthyProtectiveMbr(mbr, diskLastLba)) {
            byte[] eofSector = new byte[SECTOR_SIZE];
            backend.read(diskLastLba * (long) SECTOR_SIZE, eofSector, 0, SECTOR_SIZE);
            if (startsWithGptSignature(eofSector)) {
                return RepairResult.NO_OP;
            }
        }

        ParsedGpt primary = tryParseAndValidateGpt(backend, 1L, lba1, diskLastLba, true);
        ParsedGpt sourceGpt = null;
        boolean recoveredFromBackup = false;
        long foundBackupLba = -1L;

        if (primary != null) {
            sourceGpt = primary;
        } else {
            // Only probe for Backup GPT if disk shows explicit GPT signature or 0xEE Protective MBR.
            boolean hasGptHint = startsWithGptSignature(lba1) || hasAnyProtectiveMbrEntry(mbr);
            if (!hasGptHint) {
                return RepairResult.NO_OP;
            }
            long[] candidates = collectModeBBackupCandidates(lba1, diskLastLba);
            for (int i = 0; i < candidates.length; i++) {
                long candLba = candidates[i];
                if (candLba < 33L || candLba > diskLastLba) {
                    continue;
                }
                byte[] candHdr = new byte[SECTOR_SIZE];
                backend.read(candLba * (long) SECTOR_SIZE, candHdr, 0, SECTOR_SIZE);
                ParsedGpt backup = tryParseAndValidateGpt(backend, candLba, candHdr, diskLastLba, false);
                if (backup != null) {
                    sourceGpt = backup;
                    recoveredFromBackup = true;
                    foundBackupLba = candLba;
                    break;
                }
            }
        }

        if (sourceGpt == null) {
            return RepairResult.NO_OP;
        }

        long newBackupTblLba = diskLastLba - sourceGpt.entrySectors;
        long newLastUsableLba = newBackupTblLba - 1L;
        long primaryEntryLba = recoveredFromBackup ? 2L : sourceGpt.partEntryLba;

        if (newBackupTblLba <= primaryEntryLba + sourceGpt.entrySectors - 1L) {
            return RepairResult.NO_OP;
        }
        if (sourceGpt.firstUsableLba < primaryEntryLba + sourceGpt.entrySectors) {
            return RepairResult.NO_OP;
        }
        if (newLastUsableLba < sourceGpt.firstUsableLba) {
            return RepairResult.NO_OP;
        }
        if (sourceGpt.maxActivePartEndingLba > 0L && newLastUsableLba < sourceGpt.maxActivePartEndingLba) {
            return RepairResult.NO_OP;
        }

        boolean needsRelocateBackup;
        boolean needsWritePrimary;
        if (recoveredFromBackup) {
            needsWritePrimary = true;
            needsRelocateBackup = (foundBackupLba != diskLastLba)
                || !isValidBackupAtEof(backend, diskLastLba, sourceGpt, newBackupTblLba, newLastUsableLba);
        } else {
            // Never shrink or touch a GPT whose AlternateLBA already exceeds diskLastLba.
            if (sourceGpt.alternateLba > diskLastLba) {
                return RepairResult.NO_OP;
            }
            boolean backupValidAtEof = isValidBackupAtEof(
                backend,
                diskLastLba,
                sourceGpt,
                newBackupTblLba,
                newLastUsableLba);
            needsRelocateBackup = (sourceGpt.alternateLba < diskLastLba) || !backupValidAtEof;
            needsWritePrimary = needsRelocateBackup
                || (sourceGpt.maxActivePartEndingLba > 0L
                    && sourceGpt.lastUsableLba < sourceGpt.maxActivePartEndingLba);
        }

        boolean needsPmbrUpdate = isExistingPmbrNeedingSizeUpdate(mbr, diskLastLba);
        boolean needsPmbrSynth = isAllZero(mbr, 0, SECTOR_SIZE);

        if (!needsRelocateBackup && !needsWritePrimary && !needsPmbrUpdate && !needsPmbrSynth) {
            return RepairResult.NO_OP;
        }

        // Mandatory non-destructive guard in Mode B: BEFORE writing Backup GPT at [newBackupTblLba .. diskLastLba],
        // verify EVERY sector in that trailing range is strictly all-zero!
        if (needsRelocateBackup) {
            if (!isSectorRangeAllZero(backend, newBackupTblLba, diskLastLba)) {
                return RepairResult.NO_OP;
            }
        }

        long oldAlt = recoveredFromBackup ? sourceGpt.myLba : sourceGpt.alternateLba;
        long effectiveLastUsableLba = newLastUsableLba;
        if (needsRelocateBackup) {
            writeRepairedGptTables(
                backend,
                sourceGpt,
                recoveredFromBackup,
                primaryEntryLba,
                newBackupTblLba,
                newLastUsableLba,
                diskLastLba);
        } else if (needsWritePrimary) {
            // Backup at diskLastLba is already valid; only recover/update Primary GPT at LBA 1 (and LBA 2).
            // Preserve a valid smaller Backup LastUsableLBA so Primary and Backup do not disagree.
            if (sourceGpt.lastUsableLba < newLastUsableLba
                && sourceGpt.lastUsableLba >= sourceGpt.maxActivePartEndingLba) {
                effectiveLastUsableLba = sourceGpt.lastUsableLba;
            }
            if (recoveredFromBackup) {
                writePaddedEntryArray(backend, primaryEntryLba, sourceGpt.entryArray, sourceGpt.entrySectors);
            }
            byte[] primaryHdr = buildUpdatedGptHeader(
                sourceGpt,
                1L,
                diskLastLba,
                effectiveLastUsableLba,
                primaryEntryLba);
            backend.write((long) SECTOR_SIZE, primaryHdr, 0, SECTOR_SIZE);
        }

        boolean updatedPmbr = false;
        boolean synthPmbr = false;
        if (needsPmbrUpdate) {
            updateProtectiveMbrSize(mbr, diskLastLba);
            backend.write(0L, mbr, 0, SECTOR_SIZE);
            updatedPmbr = true;
        } else if (needsPmbrSynth) {
            byte[] synth = buildProtectiveMbr(diskLastLba);
            backend.write(0L, synth, 0, SECTOR_SIZE);
            synthPmbr = true;
        }

        if (backend instanceof SparseDiskBlockBackend) {
            ((SparseDiskBlockBackend) backend).flushAsync();
        } else {
            backend.flush();
        }

        String summary = buildSummary(
            recoveredFromBackup,
            needsRelocateBackup || needsWritePrimary,
            updatedPmbr,
            synthPmbr,
            oldAlt,
            diskLastLba,
            effectiveLastUsableLba,
            sourceGpt.numEntries);
        return new RepairResult(
            true,
            recoveredFromBackup,
            needsRelocateBackup || needsWritePrimary,
            updatedPmbr,
            synthPmbr,
            oldAlt,
            diskLastLba,
            effectiveLastUsableLba,
            summary);
    }

    // -------------------------------------------------------------------------
    // GPT Parsing, Validation & Construction Helpers
    // -------------------------------------------------------------------------

    private static boolean isPrimaryHeaderQuickHealthy(byte[] hdr, long diskLastLba) {
        if (!startsWithGptSignature(hdr)) {
            return false;
        }
        if (readU32LE(hdr, 8) != GPT_REVISION_1_0) {
            return false;
        }
        long headerSizeL = readU32LE(hdr, 12);
        if (headerSizeL < MIN_HEADER_SIZE || headerSizeL > MAX_HEADER_SIZE) {
            return false;
        }
        int headerSize = (int) headerSizeL;
        if (computeHeaderCrc32(hdr, headerSize) != (int) readU32LE(hdr, 16)) {
            return false;
        }
        long myLba = readU64LE(hdr, 24);
        long altLba = readU64LE(hdr, 32);
        long firstUsable = readU64LE(hdr, 40);
        long lastUsable = readU64LE(hdr, 48);
        long partEntryLba = readU64LE(hdr, 72);
        long numEntries = readU32LE(hdr, 80);
        long entrySize = readU32LE(hdr, 84);
        if (myLba != 1L || altLba != diskLastLba) {
            return false;
        }
        if (numEntries <= 0L || numEntries > MAX_NUM_ENTRIES) {
            return false;
        }
        if (entrySize < MIN_ENTRY_SIZE || entrySize > MAX_ENTRY_SIZE || (entrySize & (entrySize - 1L)) != 0L) {
            return false;
        }
        long entrySectors = (numEntries * entrySize + (long) SECTOR_SIZE - 1L) / (long) SECTOR_SIZE;
        long expectedLastUsable = diskLastLba - entrySectors - 1L;
        return partEntryLba >= 2L && partEntryLba <= diskLastLba - entrySectors + 1L
            && firstUsable >= partEntryLba + entrySectors
            && lastUsable >= firstUsable
            && lastUsable <= expectedLastUsable;
    }

    private static ParsedGpt tryParseAndValidateGpt(VirtioBlockDevice.BlockBackend backend, long expectedMyLba,
        byte[] hdr, long diskLastLba, boolean isPrimary) throws IOException {
        if (expectedMyLba < 1L || expectedMyLba > diskLastLba) {
            return null;
        }
        if (!startsWithGptSignature(hdr)) {
            return null;
        }
        if (readU32LE(hdr, 8) != GPT_REVISION_1_0) {
            return null;
        }
        long headerSizeL = readU32LE(hdr, 12);
        if (headerSizeL < MIN_HEADER_SIZE || headerSizeL > MAX_HEADER_SIZE) {
            return null;
        }
        int headerSize = (int) headerSizeL;
        int storedHeaderCrc = (int) readU32LE(hdr, 16);
        if (computeHeaderCrc32(hdr, headerSize) != storedHeaderCrc) {
            return null;
        }

        long myLba = readU64LE(hdr, 24);
        if (myLba != expectedMyLba) {
            return null;
        }
        long alternateLba = readU64LE(hdr, 32);
        if (alternateLba < 1L) {
            return null;
        }
        if (!isPrimary && alternateLba != 1L) {
            return null;
        }

        long firstUsableLba = readU64LE(hdr, 40);
        long lastUsableLba = readU64LE(hdr, 48);
        if (firstUsableLba < 2L || firstUsableLba > diskLastLba || lastUsableLba < firstUsableLba) {
            return null;
        }

        long partEntryLba = readU64LE(hdr, 72);
        long numEntriesL = readU32LE(hdr, 80);
        long entrySizeL = readU32LE(hdr, 84);
        if (numEntriesL <= 0L || numEntriesL > MAX_NUM_ENTRIES) {
            return null;
        }
        if (entrySizeL < MIN_ENTRY_SIZE || entrySizeL > MAX_ENTRY_SIZE || (entrySizeL & (entrySizeL - 1L)) != 0L) {
            return null;
        }

        int numEntries = (int) numEntriesL;
        int entrySize = (int) entrySizeL;
        long tableBytes = (long) numEntries * (long) entrySize;
        long entrySectors = (tableBytes + (long) SECTOR_SIZE - 1L) / (long) SECTOR_SIZE;
        if (entrySectors <= 0L || partEntryLba < 2L) {
            return null;
        }
        if (partEntryLba > diskLastLba - entrySectors + 1L) {
            return null;
        }
        if (isPrimary) {
            if (firstUsableLba < partEntryLba + entrySectors) {
                return null;
            }
        } else {
            // Backup partition entry array must reside strictly before the Backup GPT Header.
            if (partEntryLba + entrySectors - 1L >= expectedMyLba) {
                return null;
            }
            // When recovered to Primary LBA 2, entry table [2 .. 2 + entrySectors - 1] must not overlap FirstUsableLBA.
            if (firstUsableLba < 2L + entrySectors) {
                return null;
            }
        }

        byte[] entryArray = new byte[(int) tableBytes];
        backend.read(partEntryLba * (long) SECTOR_SIZE, entryArray, 0, entryArray.length);
        int storedArrayCrc = (int) readU32LE(hdr, 88);
        if (computeCrc32(entryArray, 0, entryArray.length) != storedArrayCrc) {
            return null;
        }

        long maxEndingLba = 0L;
        for (int i = 0; i < numEntries; i++) {
            int off = i * entrySize;
            if (isAllZero(entryArray, off, 16)) {
                continue;
            }
            long startLba = readU64LE(entryArray, off + 32);
            long endLba = readU64LE(entryArray, off + 40);
            if (startLba < firstUsableLba || endLba < startLba || endLba > diskLastLba) {
                return null;
            }
            if (endLba > maxEndingLba) {
                maxEndingLba = endLba;
            }
        }

        return new ParsedGpt(
            Arrays.copyOf(hdr, SECTOR_SIZE),
            headerSize,
            myLba,
            alternateLba,
            firstUsableLba,
            lastUsableLba,
            partEntryLba,
            numEntries,
            entrySize,
            entrySectors,
            entryArray,
            maxEndingLba);
    }

    private static boolean isValidBackupAtEof(VirtioBlockDevice.BlockBackend backend, long diskLastLba,
        ParsedGpt sourceGpt, long expectedBackupTblLba, long expectedLastUsableLba) throws IOException {
        byte[] eofHdr = new byte[SECTOR_SIZE];
        backend.read(diskLastLba * (long) SECTOR_SIZE, eofHdr, 0, SECTOR_SIZE);
        ParsedGpt backup = tryParseAndValidateGpt(backend, diskLastLba, eofHdr, diskLastLba, false);
        if (backup == null) {
            return false;
        }
        return backup.alternateLba == 1L && backup.partEntryLba == expectedBackupTblLba
            && backup.lastUsableLba <= expectedLastUsableLba
            && (backup.lastUsableLba == expectedLastUsableLba || backup.lastUsableLba == sourceGpt.lastUsableLba)
            && backup.numEntries == sourceGpt.numEntries
            && backup.entrySize == sourceGpt.entrySize
            && Arrays.equals(backup.entryArray, sourceGpt.entryArray);
    }

    private static void writeRepairedGptTables(VirtioBlockDevice.BlockBackend backend, ParsedGpt sourceGpt,
        boolean recoveredFromBackup, long primaryEntryLba, long newBackupTblLba, long newLastUsableLba,
        long diskLastLba) throws IOException {
        // Write Backup entry array + Backup header at EOF first, then Primary entry array (if recovered) + Primary
        // header at LBA 1 so a crash mid-repair never leaves Primary pointing to an uninitialized Backup.
        writePaddedEntryArray(backend, newBackupTblLba, sourceGpt.entryArray, sourceGpt.entrySectors);
        byte[] backupHdr = buildUpdatedGptHeader(
            sourceGpt,
            diskLastLba,
            1L,
            newLastUsableLba,
            newBackupTblLba);
        backend.write(diskLastLba * (long) SECTOR_SIZE, backupHdr, 0, SECTOR_SIZE);

        if (recoveredFromBackup) {
            writePaddedEntryArray(backend, primaryEntryLba, sourceGpt.entryArray, sourceGpt.entrySectors);
        }
        byte[] primaryHdr = buildUpdatedGptHeader(
            sourceGpt,
            1L,
            diskLastLba,
            newLastUsableLba,
            primaryEntryLba);
        backend.write((long) SECTOR_SIZE, primaryHdr, 0, SECTOR_SIZE);
    }

    private static void writePaddedEntryArray(VirtioBlockDevice.BlockBackend backend, long startLba, byte[] entryArray,
        long entrySectors) throws IOException {
        long paddedBytes = entrySectors * (long) SECTOR_SIZE;
        if ((long) entryArray.length == paddedBytes) {
            backend.write(startLba * (long) SECTOR_SIZE, entryArray, 0, entryArray.length);
            return;
        }
        byte[] padded = new byte[(int) paddedBytes];
        System.arraycopy(entryArray, 0, padded, 0, entryArray.length);
        backend.write(startLba * (long) SECTOR_SIZE, padded, 0, padded.length);
    }

    private static byte[] buildUpdatedGptHeader(ParsedGpt sourceGpt, long myLba, long alternateLba,
        long lastUsableLba, long partEntryLba) {
        byte[] hdr = Arrays.copyOf(sourceGpt.headerSector, SECTOR_SIZE);
        if (sourceGpt.headerSize < SECTOR_SIZE) {
            Arrays.fill(hdr, sourceGpt.headerSize, SECTOR_SIZE, (byte) 0);
        }
        putU64LE(hdr, 24, myLba);
        putU64LE(hdr, 32, alternateLba);
        putU64LE(hdr, 40, sourceGpt.firstUsableLba);
        putU64LE(hdr, 48, lastUsableLba);
        putU64LE(hdr, 72, partEntryLba);
        putU32LE(hdr, 80, sourceGpt.numEntries);
        putU32LE(hdr, 84, sourceGpt.entrySize);
        putU32LE(hdr, 88, computeCrc32(sourceGpt.entryArray, 0, sourceGpt.entryArray.length));
        putU32LE(hdr, 16, 0);
        int crc = computeHeaderCrc32(hdr, sourceGpt.headerSize);
        putU32LE(hdr, 16, crc);
        return hdr;
    }

    // -------------------------------------------------------------------------
    // Backup Probe Candidate Lists & Non-Destructive Guard
    // -------------------------------------------------------------------------

    private static long[] collectModeABackupCandidates(byte[] lba1, long srcLastLba, long diskLastLba) {
        long[] buf = new long[3];
        int count = 0;
        if (srcLastLba >= 33L && srcLastLba <= diskLastLba) {
            count = appendUnique(buf, count, srcLastLba);
        }
        if (startsWithGptSignature(lba1)) {
            long alt = readU64LE(lba1, 32);
            if (alt >= 33L && alt <= diskLastLba) {
                count = appendUnique(buf, count, alt);
            }
        }
        count = appendUnique(buf, count, diskLastLba);
        return Arrays.copyOf(buf, count);
    }

    private static long[] collectModeBBackupCandidates(byte[] lba1, long diskLastLba) {
        long[] buf = new long[POWER_OF_TWO_PROBE_BYTES.length + 2];
        int count = 0;
        if (startsWithGptSignature(lba1)) {
            long alt = readU64LE(lba1, 32);
            if (alt >= 33L && alt <= diskLastLba) {
                count = appendUnique(buf, count, alt);
            }
        }
        for (int i = 0; i < POWER_OF_TWO_PROBE_BYTES.length; i++) {
            long cand = POWER_OF_TWO_PROBE_BYTES[i] / (long) SECTOR_SIZE - 1L;
            if (cand >= 33L && cand < diskLastLba) {
                count = appendUnique(buf, count, cand);
            }
        }
        count = appendUnique(buf, count, diskLastLba);
        return Arrays.copyOf(buf, count);
    }

    private static int appendUnique(long[] buf, int count, long value) {
        for (int i = 0; i < count; i++) {
            if (buf[i] == value) {
                return count;
            }
        }
        buf[count] = value;
        return count + 1;
    }

    private static boolean isSectorRangeAllZero(VirtioBlockDevice.BlockBackend backend, long startLba, long endLba)
        throws IOException {
        if (startLba > endLba) {
            return true;
        }
        byte[] chunk = new byte[Math.min(64 * 1024, (int) Math.min(64L * 1024L, (endLba - startLba + 1L) * 512L))];
        long curLba = startLba;
        long totalSectors = endLba - startLba + 1L;
        long remaining = totalSectors;
        int sectorsPerChunk = Math.max(1, chunk.length / SECTOR_SIZE);
        while (remaining > 0L) {
            int batchSectors = (int) Math.min(remaining, (long) sectorsPerChunk);
            int byteLen = batchSectors * SECTOR_SIZE;
            backend.read(curLba * (long) SECTOR_SIZE, chunk, 0, byteLen);
            if (!isAllZero(chunk, 0, byteLen)) {
                return false;
            }
            curLba += (long) batchSectors;
            remaining -= (long) batchSectors;
        }
        return true;
    }

    // -------------------------------------------------------------------------
    // Protective MBR Helpers (LBA 0)
    // -------------------------------------------------------------------------

    private static boolean hasMbrSignature(byte[] mbr) {
        return mbr != null && mbr.length >= SECTOR_SIZE && (mbr[510] & 0xFF) == 0x55 && (mbr[511] & 0xFF) == 0xAA;
    }

    private static boolean hasAnyProtectiveMbrEntry(byte[] mbr) {
        if (!hasMbrSignature(mbr)) {
            return false;
        }
        for (int p = 0; p < 4; p++) {
            int off = MBR_PARTITION_TABLE_OFFSET + p * 16;
            if ((mbr[off + 4] & 0xFF) == MBR_TYPE_PROTECTIVE_GPT && readU32LE(mbr, off + 8) == 1L) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasHealthyProtectiveMbr(byte[] mbr, long diskLastLba) {
        if (!hasMbrSignature(mbr)) {
            return false;
        }
        long expectedSize = Math.min(MBR_MAX_SIZE_LBA, diskLastLba);
        for (int p = 0; p < 4; p++) {
            int off = MBR_PARTITION_TABLE_OFFSET + p * 16;
            if ((mbr[off + 4] & 0xFF) == MBR_TYPE_PROTECTIVE_GPT && readU32LE(mbr, off + 8) == 1L) {
                return readU32LE(mbr, off + 12) == expectedSize;
            }
        }
        return false;
    }

    private static boolean isExistingPmbrNeedingSizeUpdate(byte[] mbr, long diskLastLba) {
        if (!hasMbrSignature(mbr)) {
            return false;
        }
        long expectedSize = Math.min(MBR_MAX_SIZE_LBA, diskLastLba);
        for (int p = 0; p < 4; p++) {
            int off = MBR_PARTITION_TABLE_OFFSET + p * 16;
            if ((mbr[off + 4] & 0xFF) == MBR_TYPE_PROTECTIVE_GPT && readU32LE(mbr, off + 8) == 1L) {
                if (readU32LE(mbr, off + 12) != expectedSize) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void updateProtectiveMbrSize(byte[] mbr, long diskLastLba) {
        int expectedSize = (int) Math.min(MBR_MAX_SIZE_LBA, diskLastLba);
        for (int p = 0; p < 4; p++) {
            int off = MBR_PARTITION_TABLE_OFFSET + p * 16;
            if ((mbr[off + 4] & 0xFF) == MBR_TYPE_PROTECTIVE_GPT && readU32LE(mbr, off + 8) == 1L) {
                putU32LE(mbr, off + 12, expectedSize);
            }
        }
    }

    private static byte[] buildProtectiveMbr(long diskLastLba) {
        byte[] mbr = new byte[SECTOR_SIZE];
        int off = MBR_PARTITION_TABLE_OFFSET;
        mbr[off] = 0x00; // BootIndicator
        mbr[off + 1] = 0x00; // StartingCHS: head 0
        mbr[off + 2] = 0x02; // StartingCHS: sector 2 (LBA 1)
        mbr[off + 3] = 0x00; // StartingCHS: cylinder 0
        mbr[off + 4] = (byte) MBR_TYPE_PROTECTIVE_GPT; // OSIndicator = 0xEE
        mbr[off + 5] = (byte) 0xFF; // EndingCHS
        mbr[off + 6] = (byte) 0xFF;
        mbr[off + 7] = (byte) 0xFF;
        putU32LE(mbr, off + 8, 1); // StartingLBA = 1
        putU32LE(mbr, off + 12, (int) Math.min(MBR_MAX_SIZE_LBA, diskLastLba)); // SizeInLBA
        mbr[510] = 0x55;
        mbr[511] = (byte) 0xAA;
        return mbr;
    }

    // -------------------------------------------------------------------------
    // Low-Level Little-Endian & CRC32 Utilities
    // -------------------------------------------------------------------------

    private static boolean startsWithGptSignature(byte[] sector) {
        if (sector == null || sector.length < GPT_SIGNATURE.length) {
            return false;
        }
        for (int i = 0; i < GPT_SIGNATURE.length; i++) {
            if (sector[i] != GPT_SIGNATURE[i]) {
                return false;
            }
        }
        return true;
    }

    private static int computeHeaderCrc32(byte[] hdr, int headerSize) {
        CRC32 crc = new CRC32();
        crc.update(hdr, 0, 16);
        crc.update(new byte[4], 0, 4);
        if (headerSize > 20) {
            crc.update(hdr, 20, headerSize - 20);
        }
        return (int) crc.getValue();
    }

    private static int computeCrc32(byte[] data, int off, int len) {
        CRC32 crc = new CRC32();
        crc.update(data, off, len);
        return (int) crc.getValue();
    }

    private static boolean isAllZero(byte[] buf, int off, int len) {
        for (int i = 0; i < len; i++) {
            if (buf[off + i] != 0) {
                return false;
            }
        }
        return true;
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

    private static String buildSummary(boolean recoveredFromBackup, boolean updatedGpt, boolean updatedPmbr,
        boolean synthPmbr, long oldAlt, long newAlt, long newLastUsable, int numEntries) {
        StringBuilder sb = new StringBuilder();
        if (recoveredFromBackup) {
            sb.append("recovered Primary GPT from Backup LBA ")
                .append(oldAlt);
        } else if (updatedGpt) {
            sb.append("relocated Backup GPT LBA ")
                .append(oldAlt)
                .append(" -> ")
                .append(newAlt);
        }
        if (updatedGpt) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("LastUsableLBA=")
                .append(newLastUsable)
                .append(" (entries=")
                .append(numEntries)
                .append(')');
        }
        if (updatedPmbr) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("updated Protective MBR SizeInLBA");
        } else if (synthPmbr) {
            if (sb.length() > 0) {
                sb.append(", ");
            }
            sb.append("synthesized Protective MBR");
        }
        return sb.toString();
    }
}
