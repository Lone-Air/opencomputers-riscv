package com.ocriscv.storage;

import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import org.apache.logging.log4j.Logger;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;

/**
 * Crash-safe, fail-closed automatic Anvil ({@code .mca}) region file compactor.
 *
 * <p>Minecraft 1.7.10's {@code RegionFile} never shrinks or truncates dead/unreferenced sectors
 * after an oversized chunk is replaced by a normal-sized save. This utility discovers Anvil region
 * directories across all dimensions in a world save (strictly before worlds open or after worlds
 * finish flushing and closing), validates every live chunk including full stream decompression,
 * rewrites bloated regions bit-identically to a temporary file with {@code fsync} and full
 * post-write CRC32 re-verification, and atomically replaces the target file.
 */
public final class AnvilRegionCompactor {

    public static final int SECTOR_BYTES = 4096;
    public static final int HEADER_BYTES = 8192;
    public static final int CHUNKS_PER_REGION = 1024;
    public static final int MAX_SUPPORTED_SECTOR_COUNT = 254;
    public static final long MAX_ANVIL_SECTORS = 0x00FFFFFFL;
    public static final long DISK_SPACE_SAFETY_MARGIN_BYTES = 16L * 1024L * 1024L;

    static final int COMP_TYPE_GZIP = 1;
    static final int COMP_TYPE_ZLIB = 2;
    static final int NBT_TAG_COMPOUND = 10;

    static final String TEMP_PREFIX = ".";
    static final String TEMP_SUFFIX = ".ocriscv-compact.tmp";
    static final String BACKUP_SUFFIX = ".ocriscv-bak";

    private static final int DECOMPRESS_BUFFER_BYTES = 8192;
    private static final int INITIAL_IO_BUFFER_BYTES = 64 * 1024;
    private static final byte[] ZERO_SECTOR = new byte[SECTOR_BYTES];

    private static final Logger LOG = OcRiscVMod.LOG;

    private static final Comparator<File> FILE_PATH_COMPARATOR = new Comparator<File>() {

        @Override
        public int compare(File a, File b) {
            return a.getPath()
                .compareTo(b.getPath());
        }
    };

    private static final Comparator<ChunkRecord> CHUNK_OFFSET_COMPARATOR = new Comparator<ChunkRecord>() {

        @Override
        public int compare(ChunkRecord a, ChunkRecord b) {
            return Integer.compare(a.srcOffset, b.srcOffset);
        }
    };

    private AnvilRegionCompactor() {}

    /** Outcome status for a single inspected {@code .mca} region file. */
    public enum FileStatus {
        COMPACTED,
        SKIPPED_BELOW_THRESHOLD,
        SKIPPED_NO_SAVINGS,
        SKIPPED_LOW_DISK_SPACE,
        SKIPPED_INVALID_FORMAT,
        SKIPPED_UNSUPPORTED_CHUNKS,
        SKIPPED_CORRUPT_CHUNK,
        SKIPPED_IO_ERROR
    }

    /** Immutable result describing compaction outcome for a single {@code .mca} file. */
    public static final class FileResult {

        public final File file;
        public final FileStatus status;
        public final long originalBytes;
        public final long finalBytes;
        public final int liveChunks;
        public final String detail;

        public FileResult(File file, FileStatus status, long originalBytes, long finalBytes, int liveChunks,
            String detail) {
            this.file = file;
            this.status = status;
            this.originalBytes = originalBytes;
            this.finalBytes = finalBytes;
            this.liveChunks = liveChunks;
            this.detail = detail;
        }

        public long getReclaimedBytes() {
            return status == FileStatus.COMPACTED ? Math.max(0L, originalBytes - finalBytes) : 0L;
        }
    }

    /** Immutable aggregate summary across all discovered dimensions in a world save. */
    public static final class WorldSummary {

        public final int regionDirsScanned;
        public final int filesScanned;
        public final int filesCompacted;
        public final int filesSkipped;
        public final int staleTempsDeleted;
        public final int backupsRecovered;
        public final long totalBytesBefore;
        public final long totalBytesAfter;
        public final long totalReclaimedBytes;
        public final List<FileResult> compactedFiles;

        public WorldSummary(int regionDirsScanned, int filesScanned, int filesCompacted, int filesSkipped,
            int staleTempsDeleted, int backupsRecovered, long totalBytesBefore, long totalBytesAfter,
            long totalReclaimedBytes, List<FileResult> compactedFiles) {
            this.regionDirsScanned = regionDirsScanned;
            this.filesScanned = filesScanned;
            this.filesCompacted = filesCompacted;
            this.filesSkipped = filesSkipped;
            this.staleTempsDeleted = staleTempsDeleted;
            this.backupsRecovered = backupsRecovered;
            this.totalBytesBefore = totalBytesBefore;
            this.totalBytesAfter = totalBytesAfter;
            this.totalReclaimedBytes = totalReclaimedBytes;
            this.compactedFiles = Collections.unmodifiableList(new ArrayList<FileResult>(compactedFiles));
        }

        public static WorldSummary empty() {
            return new WorldSummary(0, 0, 0, 0, 0, 0, 0L, 0L, 0L, Collections.<FileResult>emptyList());
        }
    }

    private static final class ChunkRecord {

        final int slot;
        final int srcOffset;
        final int srcSectorCount;
        int length;
        int compType;
        int outSec;
        int dstOffset;
        long crc32;

        ChunkRecord(int slot, int srcOffset, int srcSectorCount) {
            this.slot = slot;
            this.srcOffset = srcOffset;
            this.srcSectorCount = srcSectorCount;
        }
    }

    private static final class CleanupStats {

        int staleTempsDeleted;
        int backupsRecovered;
    }

    /**
     * Scans and compacts bloated Anvil {@code .mca} regions across the Overworld and all direct
     * child dimension folders inside {@code worldSaveDir} using current {@link OcRiscVConfig}
     * thresholds.
     */
    public static WorldSummary compactWorldRegions(File worldSaveDir) {
        return compactWorldRegions(
            worldSaveDir,
            OcRiscVConfig.getRegionCompactionMinDeadMiBClamped(),
            OcRiscVConfig.getRegionCompactionMinDeadPercentClamped());
    }

    /**
     * Scans and compacts bloated Anvil {@code .mca} regions across {@code worldSaveDir} using
     * explicit thresholds (clamped to valid config ranges).
     */
    public static WorldSummary compactWorldRegions(File worldSaveDir, int minDeadMiB, int minDeadPercent) {
        int clampedMiB = clampInt(
            minDeadMiB,
            OcRiscVConfig.MIN_REGION_COMPACTION_MIN_DEAD_MIB,
            OcRiscVConfig.MAX_REGION_COMPACTION_MIN_DEAD_MIB);
        int clampedPercent = clampInt(
            minDeadPercent,
            OcRiscVConfig.MIN_REGION_COMPACTION_MIN_DEAD_PERCENT,
            OcRiscVConfig.MAX_REGION_COMPACTION_MIN_DEAD_PERCENT);
        long minDeadBytes = (long) clampedMiB * 1024L * 1024L;
        return compactWorldRegionsByBytes(worldSaveDir, minDeadBytes, clampedPercent, DISK_SPACE_SAFETY_MARGIN_BYTES);
    }

    /**
     * Package-private byte-threshold entry point for deterministic unit tests.
     */
    static WorldSummary compactWorldRegionsByBytes(File worldSaveDir, long minDeadBytes, int minDeadPercent,
        long diskSpaceMarginBytes) {
        if (worldSaveDir == null || !worldSaveDir.isDirectory()) {
            return WorldSummary.empty();
        }
        Path canonicalRoot;
        try {
            canonicalRoot = worldSaveDir.toPath()
                .toRealPath();
        } catch (IOException e) {
            LOG.warn(
                "Skipping Anvil region compaction: unable to resolve canonical path for {}: {}",
                worldSaveDir.getPath(),
                e.getMessage());
            return WorldSummary.empty();
        }

        long startNanos = System.nanoTime();
        List<File> regionDirs = discoverRegionDirectories(worldSaveDir, canonicalRoot);
        if (regionDirs.isEmpty()) {
            return WorldSummary.empty();
        }

        int filesScanned = 0;
        int filesCompacted = 0;
        int filesSkipped = 0;
        int staleTempsDeleted = 0;
        int backupsRecovered = 0;
        long totalBytesBefore = 0L;
        long totalBytesAfter = 0L;
        long totalReclaimedBytes = 0L;
        List<FileResult> compactedFiles = new ArrayList<FileResult>();

        for (File regionDir : regionDirs) {
            CleanupStats cleanup = cleanupAndRecoverRegionDir(regionDir, canonicalRoot);
            staleTempsDeleted += cleanup.staleTempsDeleted;
            backupsRecovered += cleanup.backupsRecovered;

            File[] entries = regionDir.listFiles();
            if (entries == null || entries.length == 0) {
                continue;
            }
            Arrays.sort(entries, FILE_PATH_COMPARATOR);

            for (File entry : entries) {
                String name = entry.getName();
                if (name.startsWith(".") || !name.endsWith(".mca")) {
                    continue;
                }
                Path entryPath = entry.toPath();
                if (Files.isSymbolicLink(entryPath) || !entry.isFile()) {
                    continue;
                }
                if (!isWithinCanonicalRoot(canonicalRoot, entry)) {
                    LOG.warn("Skipping Anvil region {} outside world save root", entry.getPath());
                    continue;
                }

                filesScanned++;
                String displayName = formatRelativeDisplayName(canonicalRoot, entry);
                FileResult result = compactRegionFileInternal(
                    entry,
                    minDeadBytes,
                    minDeadPercent,
                    diskSpaceMarginBytes,
                    displayName);
                if (result.status == FileStatus.COMPACTED) {
                    filesCompacted++;
                    totalBytesBefore += result.originalBytes;
                    totalBytesAfter += result.finalBytes;
                    totalReclaimedBytes += result.getReclaimedBytes();
                    compactedFiles.add(result);
                } else {
                    filesSkipped++;
                }
            }
        }

        long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
        if (filesCompacted > 0) {
            LOG.info(
                "Anvil region compaction finished in {} ms: compacted {} of {} region file(s) across {} dimension dir(s), reclaimed {} MiB total ({} MiB -> {} MiB)",
                Long.valueOf(elapsedMs),
                Integer.valueOf(filesCompacted),
                Integer.valueOf(filesScanned),
                Integer.valueOf(regionDirs.size()),
                formatMiB(totalReclaimedBytes),
                formatMiB(totalBytesBefore),
                formatMiB(totalBytesAfter));
        } else {
            LOG.debug(
                "Anvil region compaction scan finished in {} ms: {} region file(s) across {} dir(s), no bloated regions found",
                Long.valueOf(elapsedMs),
                Integer.valueOf(filesScanned),
                Integer.valueOf(regionDirs.size()));
        }

        return new WorldSummary(
            regionDirs.size(),
            filesScanned,
            filesCompacted,
            filesSkipped,
            staleTempsDeleted,
            backupsRecovered,
            totalBytesBefore,
            totalBytesAfter,
            totalReclaimedBytes,
            compactedFiles);
    }

    /**
     * Validates and compacts a single Anvil {@code .mca} region file if its dead space meets both
     * {@code minDeadMiB} and {@code minDeadPercent}.
     */
    public static FileResult compactRegionFile(File mcaFile, int minDeadMiB, int minDeadPercent) {
        int clampedMiB = clampInt(
            minDeadMiB,
            OcRiscVConfig.MIN_REGION_COMPACTION_MIN_DEAD_MIB,
            OcRiscVConfig.MAX_REGION_COMPACTION_MIN_DEAD_MIB);
        int clampedPercent = clampInt(
            minDeadPercent,
            OcRiscVConfig.MIN_REGION_COMPACTION_MIN_DEAD_PERCENT,
            OcRiscVConfig.MAX_REGION_COMPACTION_MIN_DEAD_PERCENT);
        long minDeadBytes = (long) clampedMiB * 1024L * 1024L;
        String displayName = (mcaFile != null) ? mcaFile.getName() : "<null>";
        return compactRegionFileInternal(
            mcaFile,
            minDeadBytes,
            clampedPercent,
            DISK_SPACE_SAFETY_MARGIN_BYTES,
            displayName);
    }

    /**
     * Package-private byte-threshold entry point for deterministic unit tests.
     */
    static FileResult compactRegionFileByBytes(File mcaFile, long minDeadBytes, int minDeadPercent,
        long diskSpaceMarginBytes) {
        String displayName = (mcaFile != null) ? mcaFile.getName() : "<null>";
        return compactRegionFileInternal(mcaFile, minDeadBytes, minDeadPercent, diskSpaceMarginBytes, displayName);
    }

    static File getTempFile(File regionDir, String mcaFileName) {
        return new File(regionDir, TEMP_PREFIX + mcaFileName + TEMP_SUFFIX);
    }

    static File getBackupFile(File regionDir, String mcaFileName) {
        return new File(regionDir, TEMP_PREFIX + mcaFileName + BACKUP_SUFFIX);
    }

    /**
     * Computes vanilla 1.7.10 {@code RegionFile} output sector count for a chunk record of length
     * {@code recordBytes = 4 + chunkLength}, preserving vanilla's off-by-one padding on exact
     * 4096-byte multiples ({@code 4092/8188/12284}-byte chunks) without ever promoting 254 to 255.
     */
    static int computeOutputSectorCount(int chunkLength) {
        long recordBytes = 4L + (long) chunkLength;
        int minSec = (int) ((recordBytes + (long) SECTOR_BYTES - 1L) / (long) SECTOR_BYTES);
        int vanillaSec = (int) (recordBytes / (long) SECTOR_BYTES) + 1;
        return (vanillaSec <= MAX_SUPPORTED_SECTOR_COUNT) ? vanillaSec : minSec;
    }

    private static List<File> discoverRegionDirectories(File worldSaveDir, Path canonicalRoot) {
        List<File> result = new ArrayList<File>();
        Set<Path> seen = new HashSet<Path>();

        addRegionDirIfSafe(new File(worldSaveDir, "region"), canonicalRoot, seen, result);

        File[] children = worldSaveDir.listFiles();
        if (children != null) {
            Arrays.sort(children, FILE_PATH_COMPARATOR);
            for (File child : children) {
                if ("region".equals(child.getName())) {
                    continue;
                }
                if (Files.isSymbolicLink(child.toPath()) || !child.isDirectory()) {
                    continue;
                }
                if (!isWithinCanonicalRoot(canonicalRoot, child)) {
                    continue;
                }
                addRegionDirIfSafe(new File(child, "region"), canonicalRoot, seen, result);
            }
        }
        return result;
    }

    private static void addRegionDirIfSafe(File candidate, Path canonicalRoot, Set<Path> seen, List<File> out) {
        if (candidate == null || Files.isSymbolicLink(candidate.toPath()) || !candidate.isDirectory()) {
            return;
        }
        try {
            Path real = candidate.toPath()
                .toRealPath();
            if (real.startsWith(canonicalRoot) && seen.add(real)) {
                out.add(candidate);
            }
        } catch (IOException e) {
            LOG.warn(
                "Skipping region directory {} due to path resolution error: {}",
                candidate.getPath(),
                e.getMessage());
        }
    }

    private static boolean isWithinCanonicalRoot(Path canonicalRoot, File candidate) {
        if (candidate == null || !candidate.exists()) {
            return false;
        }
        try {
            Path real = candidate.toPath()
                .toRealPath();
            return real.startsWith(canonicalRoot);
        } catch (IOException e) {
            return false;
        }
    }

    private static CleanupStats cleanupAndRecoverRegionDir(File regionDir, Path canonicalRoot) {
        CleanupStats stats = new CleanupStats();
        File[] files = regionDir.listFiles();
        if (files == null || files.length == 0) {
            return stats;
        }
        Arrays.sort(files, FILE_PATH_COMPARATOR);

        for (File f : files) {
            String name = f.getName();
            Path path = f.toPath();
            if (Files.isSymbolicLink(path) || !f.isFile()) {
                continue;
            }
            if (!isWithinCanonicalRoot(canonicalRoot, f)) {
                continue;
            }
            if (name.startsWith(TEMP_PREFIX) && name.endsWith(TEMP_SUFFIX)) {
                String staleDisplay = formatRelativeDisplayName(canonicalRoot, f);
                try {
                    if (Files.deleteIfExists(path)) {
                        stats.staleTempsDeleted++;
                        LOG.warn("Deleted stale Anvil compaction temp file {}", staleDisplay);
                    }
                } catch (IOException e) {
                    LOG.warn(
                        "Unable to delete stale Anvil compaction temp file {}: {}",
                        staleDisplay,
                        e.getMessage());
                }
            } else if (name.startsWith(TEMP_PREFIX) && name.endsWith(BACKUP_SUFFIX)) {
                String primaryName = extractPrimaryNameFromBackup(name);
                if (primaryName == null) {
                    continue;
                }
                String backupDisplay = formatRelativeDisplayName(canonicalRoot, f);
                File primary = new File(regionDir, primaryName);
                String primaryDisplay = formatRelativeDisplayName(canonicalRoot, regionDir) + "/" + primaryName;
                if (!primary.exists()) {
                    try {
                        Files.move(path, primary.toPath());
                        fsyncDirectoryBestEffort(regionDir);
                        stats.backupsRecovered++;
                        LOG.warn(
                            "Recovered orphaned Anvil region backup {} -> {} (primary file was missing)",
                            backupDisplay,
                            primaryDisplay);
                    } catch (IOException e) {
                        LOG.error(
                            "Failed to recover orphaned Anvil region backup {} -> {}: {}",
                            backupDisplay,
                            primaryDisplay,
                            e.getMessage());
                    }
                } else {
                    LOG.warn(
                        "Found leftover Anvil region backup {} alongside existing primary {}; leaving primary untouched",
                        backupDisplay,
                        primaryDisplay);
                }
            }
        }
        return stats;
    }

    private static String extractPrimaryNameFromBackup(String backupFileName) {
        int minLen = TEMP_PREFIX.length() + BACKUP_SUFFIX.length() + 4;
        if (backupFileName == null || backupFileName.length() <= minLen) {
            return null;
        }
        String primaryName = backupFileName
            .substring(TEMP_PREFIX.length(), backupFileName.length() - BACKUP_SUFFIX.length());
        if (!primaryName.endsWith(".mca") || primaryName.startsWith(".")
            || primaryName.indexOf('/') >= 0
            || primaryName.indexOf('\\') >= 0) {
            return null;
        }
        return primaryName;
    }

    private static FileResult compactRegionFileInternal(File mcaFile, long minDeadBytes, int minDeadPercent,
        long diskSpaceMarginBytes, String displayName) {
        if (mcaFile == null || !mcaFile.isFile() || Files.isSymbolicLink(mcaFile.toPath())) {
            return new FileResult(mcaFile, FileStatus.SKIPPED_IO_ERROR, 0L, 0L, 0, "missing or non-regular file");
        }

        // Fast path: skip files smaller than minDeadBytes without even opening them.
        long fileSize = mcaFile.length();
        if (minDeadBytes > 0L && fileSize < minDeadBytes) {
            return new FileResult(
                mcaFile,
                FileStatus.SKIPPED_BELOW_THRESHOLD,
                fileSize,
                fileSize,
                0,
                "file size below minDeadBytes");
        }
        if (fileSize < HEADER_BYTES || (fileSize & (SECTOR_BYTES - 1L)) != 0L) {
            LOG.warn(
                "Skipping Anvil region {}: invalid file size {} B (must be >= 8192 and 4096-byte aligned)",
                displayName,
                Long.valueOf(fileSize));
            return new FileResult(
                mcaFile,
                FileStatus.SKIPPED_INVALID_FORMAT,
                fileSize,
                fileSize,
                0,
                "invalid file size");
        }

        File regionDir = mcaFile.getParentFile();
        if (regionDir == null || !regionDir.isDirectory()) {
            return new FileResult(mcaFile, FileStatus.SKIPPED_IO_ERROR, fileSize, fileSize, 0, "missing parent dir");
        }

        File tmpFile = getTempFile(regionDir, mcaFile.getName());
        boolean tmpCreated = false;
        boolean compacted = false;

        try {
            byte[] rawTimestamps = new byte[SECTOR_BYTES];
            int[] newLocations = new int[CHUNKS_PER_REGION];
            List<ChunkRecord> liveChunks = new ArrayList<ChunkRecord>();
            long compactedSize;
            byte[] ioBuf = new byte[INITIAL_IO_BUFFER_BYTES];

            // Phase 1 & 2: Read-only validation of source + streaming copy to .tmp (then close source!).
            try (FileChannel srcChannel = FileChannel.open(mcaFile.toPath(), StandardOpenOption.READ)) {
                long channelSize = srcChannel.size();
                if (channelSize != fileSize || channelSize < HEADER_BYTES
                    || (channelSize & (SECTOR_BYTES - 1L)) != 0L) {
                    LOG.warn(
                        "Skipping Anvil region {}: file size changed or invalid ({} B)",
                        displayName,
                        Long.valueOf(channelSize));
                    return new FileResult(
                        mcaFile,
                        FileStatus.SKIPPED_INVALID_FORMAT,
                        channelSize,
                        channelSize,
                        0,
                        "invalid channel size");
                }

                long totalSectorsLong = channelSize / (long) SECTOR_BYTES;
                if (totalSectorsLong > MAX_ANVIL_SECTORS) {
                    LOG.warn(
                        "Skipping Anvil region {}: sector count {} exceeds 24-bit Anvil limit",
                        displayName,
                        Long.valueOf(totalSectorsLong));
                    return new FileResult(
                        mcaFile,
                        FileStatus.SKIPPED_INVALID_FORMAT,
                        channelSize,
                        channelSize,
                        0,
                        "sector count exceeds 24-bit Anvil limit");
                }
                int totalSectors = (int) totalSectorsLong;

                // Read 8 KiB Anvil header (4 KiB locations + 4 KiB timestamps).
                byte[] headerBytes = new byte[HEADER_BYTES];
                readFully(srcChannel, 0L, headerBytes, 0, HEADER_BYTES);
                System.arraycopy(headerBytes, SECTOR_BYTES, rawTimestamps, 0, SECTOR_BYTES);

                ByteBuffer locBuf = ByteBuffer.wrap(headerBytes, 0, SECTOR_BYTES);
                BitSet occupiedSectors = new BitSet(totalSectors);
                occupiedSectors.set(0, 2);
                long totalSrcLiveSectors = 0L;

                for (int slot = 0; slot < CHUNKS_PER_REGION; slot++) {
                    int entry = locBuf.getInt(slot * 4);
                    if (entry == 0) {
                        continue;
                    }
                    int offset = entry >>> 8;
                    int sectorCount = entry & 0xFF;

                    if (sectorCount == 255) {
                        LOG.warn(
                            "Skipping Anvil region {}: live chunk ({},{}) uses sectorCount=255 (oversized chunk format not touched)",
                            displayName,
                            Integer.valueOf(slot & 31),
                            Integer.valueOf(slot >>> 5));
                        return new FileResult(
                            mcaFile,
                            FileStatus.SKIPPED_UNSUPPORTED_CHUNKS,
                            channelSize,
                            channelSize,
                            liveChunks.size(),
                            "live chunk has sectorCount == 255");
                    }
                    if (offset < 2 || sectorCount == 0 || (long) offset + (long) sectorCount > (long) totalSectors) {
                        LOG.warn(
                            "Skipping Anvil region {}: live chunk ({},{}) has invalid location (offset={}, sectors={}, totalSectors={})",
                            displayName,
                            Integer.valueOf(slot & 31),
                            Integer.valueOf(slot >>> 5),
                            Integer.valueOf(offset),
                            Integer.valueOf(sectorCount),
                            Integer.valueOf(totalSectors));
                        return new FileResult(
                            mcaFile,
                            FileStatus.SKIPPED_INVALID_FORMAT,
                            channelSize,
                            channelSize,
                            liveChunks.size(),
                            "invalid chunk location");
                    }
                    int conflict = occupiedSectors.nextSetBit(offset);
                    if (conflict >= 0 && conflict < offset + sectorCount) {
                        LOG.warn(
                            "Skipping Anvil region {}: overlapping live chunk sectors at ({},{}) (offset={}, sectors={}, conflictSector={})",
                            displayName,
                            Integer.valueOf(slot & 31),
                            Integer.valueOf(slot >>> 5),
                            Integer.valueOf(offset),
                            Integer.valueOf(sectorCount),
                            Integer.valueOf(conflict));
                        return new FileResult(
                            mcaFile,
                            FileStatus.SKIPPED_INVALID_FORMAT,
                            channelSize,
                            channelSize,
                            liveChunks.size(),
                            "overlapping live chunk sectors");
                    }
                    occupiedSectors.set(offset, offset + sectorCount);
                    totalSrcLiveSectors += (long) sectorCount;
                    liveChunks.add(new ChunkRecord(slot, offset, sectorCount));
                }

                // Header-level fast threshold gate: avoids decompressing normal healthy 8-11 MiB regions!
                long headerDeadBytes = ((long) totalSectors - 2L - totalSrcLiveSectors) * (long) SECTOR_BYTES;
                if (headerDeadBytes < minDeadBytes
                    || (minDeadPercent > 0 && headerDeadBytes * 100L < channelSize * (long) minDeadPercent)) {
                    return new FileResult(
                        mcaFile,
                        FileStatus.SKIPPED_BELOW_THRESHOLD,
                        channelSize,
                        channelSize,
                        liveChunks.size(),
                        "header dead space below threshold");
                }

                // Sort live chunks by source offset for sequential I/O.
                Collections.sort(liveChunks, CHUNK_OFFSET_COMPARATOR);

                // Phase 1: Full per-chunk header validation, CRC32 capture, and full decompression check.
                byte[] decompressScratch = new byte[DECOMPRESS_BUFFER_BYTES];
                CRC32 crc = new CRC32();
                long totalOutSectors = 0L;

                for (ChunkRecord chunk : liveChunks) {
                    long chunkPos = (long) chunk.srcOffset * (long) SECTOR_BYTES;
                    readFully(srcChannel, chunkPos, ioBuf, 0, 5);
                    int length = ((ioBuf[0] & 0xFF) << 24) | ((ioBuf[1] & 0xFF) << 16)
                        | ((ioBuf[2] & 0xFF) << 8)
                        | (ioBuf[3] & 0xFF);
                    int compType = ioBuf[4] & 0xFF;

                    long recordBytesLong = 4L + (long) length;
                    long allocatedBytes = (long) chunk.srcSectorCount * (long) SECTOR_BYTES;
                    if (length < 2 || recordBytesLong > allocatedBytes) {
                        LOG.warn(
                            "Skipping Anvil region {}: chunk ({},{}) has invalid length {} for {} allocated sectors",
                            displayName,
                            Integer.valueOf(chunk.slot & 31),
                            Integer.valueOf(chunk.slot >>> 5),
                            Integer.valueOf(length),
                            Integer.valueOf(chunk.srcSectorCount));
                        return new FileResult(
                            mcaFile,
                            FileStatus.SKIPPED_INVALID_FORMAT,
                            channelSize,
                            channelSize,
                            liveChunks.size(),
                            "invalid chunk length");
                    }
                    if (compType != COMP_TYPE_GZIP && compType != COMP_TYPE_ZLIB) {
                        LOG.warn(
                            "Skipping Anvil region {}: chunk ({},{}) uses unsupported compression type {} (external .mcc or custom codec not touched)",
                            displayName,
                            Integer.valueOf(chunk.slot & 31),
                            Integer.valueOf(chunk.slot >>> 5),
                            Integer.valueOf(compType));
                        return new FileResult(
                            mcaFile,
                            FileStatus.SKIPPED_UNSUPPORTED_CHUNKS,
                            channelSize,
                            channelSize,
                            liveChunks.size(),
                            "unsupported compression type " + compType);
                    }

                    int outSec = computeOutputSectorCount(length);
                    if (outSec < 1 || outSec > MAX_SUPPORTED_SECTOR_COUNT) {
                        LOG.warn(
                            "Skipping Anvil region {}: chunk ({},{}) computed invalid output sector count {}",
                            displayName,
                            Integer.valueOf(chunk.slot & 31),
                            Integer.valueOf(chunk.slot >>> 5),
                            Integer.valueOf(outSec));
                        return new FileResult(
                            mcaFile,
                            FileStatus.SKIPPED_UNSUPPORTED_CHUNKS,
                            channelSize,
                            channelSize,
                            liveChunks.size(),
                            "output sector count out of bounds");
                    }

                    int recordBytes = (int) recordBytesLong;
                    if (ioBuf.length < recordBytes) {
                        ioBuf = new byte[recordBytes];
                        // Re-read the 5-byte header prefix into the resized buffer before reading payload.
                        readFully(srcChannel, chunkPos, ioBuf, 0, recordBytes);
                    } else {
                        readFully(srcChannel, chunkPos + 5L, ioBuf, 5, length - 1);
                    }

                    if (!verifyChunkDecompression(
                        ioBuf,
                        5,
                        length - 1,
                        compType,
                        decompressScratch,
                        displayName,
                        chunk.slot)) {
                        return new FileResult(
                            mcaFile,
                            FileStatus.SKIPPED_CORRUPT_CHUNK,
                            channelSize,
                            channelSize,
                            liveChunks.size(),
                            "chunk decompression verification failed");
                    }

                    crc.reset();
                    crc.update(ioBuf, 0, recordBytes);
                    chunk.length = length;
                    chunk.compType = compType;
                    chunk.outSec = outSec;
                    chunk.crc32 = crc.getValue();
                    totalOutSectors += (long) outSec;
                }

                if (2L + totalOutSectors > MAX_ANVIL_SECTORS) {
                    LOG.warn(
                        "Skipping Anvil region {}: compacted sector count {} exceeds 24-bit Anvil limit",
                        displayName,
                        Long.valueOf(2L + totalOutSectors));
                    return new FileResult(
                        mcaFile,
                        FileStatus.SKIPPED_INVALID_FORMAT,
                        channelSize,
                        channelSize,
                        liveChunks.size(),
                        "compacted sector count exceeds limit");
                }

                compactedSize = (2L + totalOutSectors) * (long) SECTOR_BYTES;
                if (compactedSize >= channelSize) {
                    return new FileResult(
                        mcaFile,
                        FileStatus.SKIPPED_NO_SAVINGS,
                        channelSize,
                        channelSize,
                        liveChunks.size(),
                        "no space savings");
                }

                long actualDeadBytes = channelSize - compactedSize;
                if (actualDeadBytes < minDeadBytes
                    || (minDeadPercent > 0 && actualDeadBytes * 100L < channelSize * (long) minDeadPercent)) {
                    return new FileResult(
                        mcaFile,
                        FileStatus.SKIPPED_BELOW_THRESHOLD,
                        channelSize,
                        channelSize,
                        liveChunks.size(),
                        "actual dead bytes below threshold");
                }

                long usableSpace = regionDir.getUsableSpace();
                long safeMargin = Math.max(0L, diskSpaceMarginBytes);
                long requiredSpace = (compactedSize > Long.MAX_VALUE - safeMargin) ? Long.MAX_VALUE
                    : compactedSize + safeMargin;
                if (usableSpace < requiredSpace) {
                    LOG.warn(
                        "Skipping Anvil region {}: insufficient free disk space ({} B usable, require >= {} B)",
                        displayName,
                        Long.valueOf(usableSpace),
                        Long.valueOf(requiredSpace));
                    return new FileResult(
                        mcaFile,
                        FileStatus.SKIPPED_LOW_DISK_SPACE,
                        channelSize,
                        channelSize,
                        liveChunks.size(),
                        "insufficient free disk space");
                }

                // Assign packed contiguous output sector offsets starting at sector 2.
                int nextDstSector = 2;
                for (ChunkRecord chunk : liveChunks) {
                    chunk.dstOffset = nextDstSector;
                    newLocations[chunk.slot] = (chunk.dstOffset << 8) | (chunk.outSec & 0xFF);
                    nextDstSector += chunk.outSec;
                }

                // Phase 2: Write verified bit-identical compacted temp file + fsync.
                Files.deleteIfExists(tmpFile.toPath());
                tmpCreated = true;
                try (FileChannel tmpChannel = FileChannel.open(
                    tmpFile.toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING,
                    StandardOpenOption.WRITE)) {
                    byte[] outHeader = new byte[HEADER_BYTES];
                    ByteBuffer outLocBuf = ByteBuffer.wrap(outHeader, 0, SECTOR_BYTES);
                    for (int slot = 0; slot < CHUNKS_PER_REGION; slot++) {
                        outLocBuf.putInt(slot * 4, newLocations[slot]);
                    }
                    System.arraycopy(rawTimestamps, 0, outHeader, SECTOR_BYTES, SECTOR_BYTES);
                    writeFully(tmpChannel, outHeader, 0, HEADER_BYTES);

                    for (ChunkRecord chunk : liveChunks) {
                        int recordBytes = 4 + chunk.length;
                        if (ioBuf.length < recordBytes) {
                            ioBuf = new byte[recordBytes];
                        }
                        readFully(srcChannel, (long) chunk.srcOffset * (long) SECTOR_BYTES, ioBuf, 0, recordBytes);
                        crc.reset();
                        crc.update(ioBuf, 0, recordBytes);
                        if (crc.getValue() != chunk.crc32) {
                            throw new IOException(
                                "Source chunk (" + (chunk.slot & 31)
                                    + ","
                                    + (chunk.slot >>> 5)
                                    + ") changed during compaction copy");
                        }

                        writeFully(tmpChannel, ioBuf, 0, recordBytes);
                        int padBytes = chunk.outSec * SECTOR_BYTES - recordBytes;
                        writeZeroPadding(tmpChannel, padBytes);
                    }

                    long writtenSize = tmpChannel.size();
                    if (writtenSize != compactedSize) {
                        throw new IOException(
                            "Unexpected compacted temp file size: expected " + compactedSize + ", wrote " + writtenSize);
                    }
                    tmpChannel.force(true);
                }
            }

            // Phase 3: Re-open .tmp independently (after closing source!) and verify 100% of bytes.
            verifyCompactedTempFile(tmpFile, compactedSize, newLocations, rawTimestamps, liveChunks, ioBuf);

            // Phase 4: Crash-safe atomic replacement of target file.
            replaceAtomically(tmpFile, mcaFile, compactedSize, displayName);
            compacted = true;

            long reclaimedBytes = fileSize - compactedSize;
            LOG.info(
                "Compacted bloated Anvil region {}: {} MiB -> {} MiB ({} live chunks verified, reclaimed {} MiB)",
                displayName,
                formatMiB(fileSize),
                formatMiB(compactedSize),
                Integer.valueOf(liveChunks.size()),
                formatMiB(reclaimedBytes));
            return new FileResult(
                mcaFile,
                FileStatus.COMPACTED,
                fileSize,
                compactedSize,
                liveChunks.size(),
                "compacted");
        } catch (IOException e) {
            LOG.warn("Skipping Anvil region {} due to I/O or verification error: {}", displayName, e.getMessage());
            return new FileResult(mcaFile, FileStatus.SKIPPED_IO_ERROR, fileSize, fileSize, 0, e.getMessage());
        } finally {
            if (tmpCreated && !compacted) {
                try {
                    Files.deleteIfExists(tmpFile.toPath());
                } catch (IOException deleteErr) {
                    LOG.warn(
                        "Failed to clean up temporary Anvil compaction file {}: {}",
                        tmpFile.getPath(),
                        deleteErr.getMessage());
                }
            }
        }
    }

    private static boolean verifyChunkDecompression(byte[] buf, int offset, int payloadLen, int compType,
        byte[] scratch, String displayName, int slot) {
        ByteArrayInputStream bais = new ByteArrayInputStream(buf, offset, payloadLen);
        try (InputStream decomp = (compType == COMP_TYPE_GZIP) ? new GZIPInputStream(bais)
            : new InflaterInputStream(bais)) {
            int firstByte = -1;
            long totalDecompressed = 0L;
            int n;
            while ((n = decomp.read(scratch, 0, scratch.length)) != -1) {
                if (n > 0) {
                    if (firstByte < 0) {
                        firstByte = scratch[0] & 0xFF;
                    }
                    totalDecompressed += (long) n;
                }
            }
            if (totalDecompressed <= 0L || firstByte != NBT_TAG_COMPOUND) {
                LOG.warn(
                    "Skipping Anvil region {}: chunk ({},{}) decompressed to invalid NBT root (bytes={}, firstByte={})",
                    displayName,
                    Integer.valueOf(slot & 31),
                    Integer.valueOf(slot >>> 5),
                    Long.valueOf(totalDecompressed),
                    Integer.valueOf(firstByte));
                return false;
            }
            return true;
        } catch (IOException e) {
            LOG.warn(
                "Skipping Anvil region {}: chunk ({},{}) failed decompression verification (compType={}): {}",
                displayName,
                Integer.valueOf(slot & 31),
                Integer.valueOf(slot >>> 5),
                Integer.valueOf(compType),
                e.getMessage());
            return false;
        }
    }

    private static void verifyCompactedTempFile(File tmpFile, long expectedSize, int[] expectedLocations,
        byte[] expectedTimestamps, List<ChunkRecord> liveChunks, byte[] ioBuf) throws IOException {
        try (FileChannel verifyChannel = FileChannel.open(tmpFile.toPath(), StandardOpenOption.READ)) {
            long actualSize = verifyChannel.size();
            if (actualSize != expectedSize) {
                throw new IOException(
                    "Temp file size mismatch: expected " + expectedSize + " B, found " + actualSize + " B");
            }

            byte[] verifyHeader = new byte[HEADER_BYTES];
            readFully(verifyChannel, 0L, verifyHeader, 0, HEADER_BYTES);

            ByteBuffer locBuf = ByteBuffer.wrap(verifyHeader, 0, SECTOR_BYTES);
            int nonZeroCount = 0;
            for (int slot = 0; slot < CHUNKS_PER_REGION; slot++) {
                int actualLoc = locBuf.getInt(slot * 4);
                if (actualLoc != expectedLocations[slot]) {
                    throw new IOException(
                        "Temp file location mismatch at slot " + slot
                            + ": expected 0x"
                            + Integer.toHexString(expectedLocations[slot])
                            + ", found 0x"
                            + Integer.toHexString(actualLoc));
                }
                if (actualLoc != 0) {
                    nonZeroCount++;
                }
            }
            if (nonZeroCount != liveChunks.size()) {
                throw new IOException(
                    "Temp file live chunk count mismatch: expected " + liveChunks.size() + ", found " + nonZeroCount);
            }

            for (int i = 0; i < SECTOR_BYTES; i++) {
                if (verifyHeader[SECTOR_BYTES + i] != expectedTimestamps[i]) {
                    throw new IOException("Temp file timestamps table mismatch at byte " + i);
                }
            }

            CRC32 crc = new CRC32();
            byte[] buf = ioBuf;
            for (ChunkRecord chunk : liveChunks) {
                int totalAllocBytes = chunk.outSec * SECTOR_BYTES;
                if (buf.length < totalAllocBytes) {
                    buf = new byte[totalAllocBytes];
                }
                readFully(verifyChannel, (long) chunk.dstOffset * (long) SECTOR_BYTES, buf, 0, totalAllocBytes);

                int recordBytes = 4 + chunk.length;
                crc.reset();
                crc.update(buf, 0, recordBytes);
                if (crc.getValue() != chunk.crc32) {
                    throw new IOException(
                        "Temp file CRC32 mismatch for chunk (" + (chunk.slot & 31)
                            + ","
                            + (chunk.slot >>> 5)
                            + "): expected "
                            + Long.toHexString(chunk.crc32)
                            + ", found "
                            + Long.toHexString(crc.getValue()));
                }
                for (int i = recordBytes; i < totalAllocBytes; i++) {
                    if (buf[i] != 0) {
                        throw new IOException(
                            "Temp file non-zero sector padding for chunk (" + (chunk.slot & 31)
                                + ","
                                + (chunk.slot >>> 5)
                                + ")");
                    }
                }
            }
        }
    }

    private static void replaceAtomically(File tmpFile, File targetFile, long expectedSize, String displayName)
        throws IOException {
        Path tmpPath = tmpFile.toPath();
        Path targetPath = targetFile.toPath();
        try {
            Files.move(tmpPath, targetPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            fsyncDirectoryBestEffort(targetFile.getParentFile());
            return;
        } catch (AtomicMoveNotSupportedException | AccessDeniedException fallbackTrigger) {
            // Fall through to crash-safe backup swap below.
        } catch (IOException fallbackTrigger) {
            if (!tmpFile.exists()) {
                throw fallbackTrigger;
            }
        }
        replaceViaBackupSwap(tmpFile, targetFile, expectedSize, displayName);
    }

    /**
     * Crash-safe fallback replacement for filesystems/OSes where {@code ATOMIC_MOVE} over an
     * existing target is unsupported (e.g., Windows): moves {@code target -> .bak}, then
     * {@code tmp -> target}, verifies {@code target.length() == expectedSize}, and deletes
     * {@code .bak}. Restores {@code .bak -> target} on any error.
     */
    static void replaceViaBackupSwap(File tmpFile, File targetFile, long expectedSize, String displayName)
        throws IOException {
        File regionDir = targetFile.getParentFile();
        File bakFile = getBackupFile(regionDir, targetFile.getName());
        Path tmpPath = tmpFile.toPath();
        Path targetPath = targetFile.toPath();
        Path bakPath = bakFile.toPath();

        boolean movedTargetToBak = false;
        try {
            Files.move(targetPath, bakPath, StandardCopyOption.REPLACE_EXISTING);
            movedTargetToBak = true;
            Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
            if (!targetFile.isFile() || targetFile.length() != expectedSize) {
                throw new IOException(
                    "Post-swap verification failed for " + displayName
                        + ": expected "
                        + expectedSize
                        + " B, found "
                        + targetFile.length()
                        + " B");
            }
            fsyncDirectoryBestEffort(regionDir);
            try {
                Files.deleteIfExists(bakPath);
            } catch (IOException deleteErr) {
                LOG.warn(
                    "Compacted Anvil region {}, but could not delete temporary backup {}: {}",
                    displayName,
                    bakFile.getName(),
                    deleteErr.getMessage());
            }
        } catch (IOException swapErr) {
            if (movedTargetToBak && bakFile.exists()) {
                try {
                    Files.move(bakPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
                    fsyncDirectoryBestEffort(regionDir);
                    LOG.warn(
                        "Restored original Anvil region {} from backup after swap failure: {}",
                        displayName,
                        swapErr.getMessage());
                } catch (IOException restoreErr) {
                    LOG.error(
                        "Failed to restore backup {} -> {} after swap failure ({}); backup preserved on disk",
                        bakFile.getPath(),
                        targetFile.getPath(),
                        swapErr.getMessage(),
                        restoreErr);
                }
            }
            throw swapErr;
        }
    }

    private static void fsyncDirectoryBestEffort(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return;
        }
        try (FileChannel dirChannel = FileChannel.open(dir.toPath(), StandardOpenOption.READ)) {
            dirChannel.force(true);
        } catch (IOException ignored) {
            // Directory fsync is unsupported on Windows and some virtual filesystems.
        }
    }

    private static void readFully(FileChannel channel, long position, byte[] dst, int offset, int length)
        throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(dst, offset, length);
        long pos = position;
        while (buf.hasRemaining()) {
            int n = channel.read(buf, pos);
            if (n < 0) {
                throw new EOFException("Unexpected EOF reading Anvil region at offset " + pos);
            }
            pos += (long) n;
        }
    }

    private static void writeFully(FileChannel channel, byte[] src, int offset, int length) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(src, offset, length);
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    private static void writeZeroPadding(FileChannel channel, int padBytes) throws IOException {
        int remaining = padBytes;
        while (remaining > 0) {
            int chunk = Math.min(remaining, ZERO_SECTOR.length);
            writeFully(channel, ZERO_SECTOR, 0, chunk);
            remaining -= chunk;
        }
    }

    private static String formatRelativeDisplayName(Path canonicalRoot, File file) {
        try {
            Path rel = canonicalRoot.relativize(
                file.toPath()
                    .toRealPath());
            return rel.toString()
                .replace(File.separatorChar, '/');
        } catch (IOException e) {
            return file.getName();
        }
    }

    private static String formatMiB(long bytes) {
        return String.format(Locale.ROOT, "%.2f", Double.valueOf((double) bytes / (1024.0D * 1024.0D)));
    }

    private static int clampInt(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }
}
