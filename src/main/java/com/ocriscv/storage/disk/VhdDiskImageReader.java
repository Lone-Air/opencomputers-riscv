package com.ocriscv.storage.disk;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Pure-Java reader for Microsoft VHD ({@code .vhd} / {@code vpc}) virtual hard disk images.
 *
 * <p>
 * Validates the 512-byte big-endian {@code "conectix"} EOF footer and its one's-complement
 * checksum. Supports Fixed ({@code diskType = 2}) and Dynamic ({@code diskType = 3}, validating
 * {@code "cxsparse"} header checksum, BAT {@code 0xFFFFFFFF} O(1) sparse skips, and MSB-first
 * per-block sector bitmaps). Strictly rejects Differencing ({@code diskType = 4}) images.
 */
public final class VhdDiskImageReader implements VirtualDiskImageReader {

    private static final byte[] FOOTER_COOKIE = "conectix".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] DYNAMIC_COOKIE = "cxsparse".getBytes(StandardCharsets.US_ASCII);
    private static final int FOOTER_SIZE = 512;
    private static final int DYNAMIC_HEADER_SIZE = 1024;
    private static final int SECTOR_SIZE = 512;

    private static final int DISK_TYPE_FIXED = 2;
    private static final int DISK_TYPE_DYNAMIC = 3;
    private static final int DISK_TYPE_DIFFERENCING = 4;

    private static final int MAX_BAT_ENTRIES = 4_194_304;
    private static final int MIN_BLOCK_SIZE = 512;
    private static final int MAX_BLOCK_SIZE = 64 * 1024 * 1024;

    private final RandomAccessFile raf;
    private final long fileLen;
    private final int diskType;
    private final long virtualSizeBytes;
    private final long tableOffset;
    private final int maxTableEntries;
    private final int blockSize;

    private VhdDiskImageReader(RandomAccessFile raf, long fileLen, int diskType, long virtualSizeBytes,
        long tableOffset, int maxTableEntries, int blockSize) {
        this.raf = raf;
        this.fileLen = fileLen;
        this.diskType = diskType;
        this.virtualSizeBytes = virtualSizeBytes;
        this.tableOffset = tableOffset;
        this.maxTableEntries = maxTableEntries;
        this.blockSize = blockSize;
    }

    public static boolean hasFooterCookie(RandomAccessFile raf, long fileLen) throws IOException {
        if (fileLen < FOOTER_SIZE) {
            return false;
        }
        byte[] cookie = new byte[8];
        VirtualDiskIO.readFullyAt(raf, fileLen, fileLen - FOOTER_SIZE, cookie, 0, 8);
        return VirtualDiskIO.bytesMatch(cookie, 0, FOOTER_COOKIE);
    }

    public static DiskImageProbeResult probe(File file) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            ParsedVhd hdr = parseMetadata(raf, raf.length());
            return DiskImageProbeResult.ok(DiskImageFormat.VHD, hdr.virtualSizeBytes, true);
        } catch (IOException e) {
            return DiskImageProbeResult.invalid(DiskImageFormat.VHD, e.getMessage());
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    public static VhdDiskImageReader open(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        boolean ok = false;
        try {
            long fileLen = raf.length();
            ParsedVhd hdr = parseMetadata(raf, fileLen);
            ok = true;
            return new VhdDiskImageReader(
                raf,
                fileLen,
                hdr.diskType,
                hdr.virtualSizeBytes,
                hdr.tableOffset,
                hdr.maxTableEntries,
                hdr.blockSize);
        } finally {
            if (!ok) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static final class ParsedVhd {

        final int diskType;
        final long virtualSizeBytes;
        final long tableOffset;
        final int maxTableEntries;
        final int blockSize;

        ParsedVhd(int diskType, long virtualSizeBytes, long tableOffset, int maxTableEntries, int blockSize) {
            this.diskType = diskType;
            this.virtualSizeBytes = virtualSizeBytes;
            this.tableOffset = tableOffset;
            this.maxTableEntries = maxTableEntries;
            this.blockSize = blockSize;
        }
    }

    private static ParsedVhd parseMetadata(RandomAccessFile raf, long fileLen) throws IOException {
        if (fileLen < FOOTER_SIZE) {
            throw new IOException("Truncated VHD image (smaller than 512-byte footer)");
        }
        byte[] footer = new byte[FOOTER_SIZE];
        VirtualDiskIO.readFullyAt(raf, fileLen, fileLen - FOOTER_SIZE, footer, 0, FOOTER_SIZE);
        if (!VirtualDiskIO.bytesMatch(footer, 0, FOOTER_COOKIE)) {
            throw new IOException("Invalid VHD footer cookie");
        }
        int storedChecksum = VirtualDiskIO.readS32BE(footer, 64);
        int computedChecksum = computeOnesComplementChecksum(footer, FOOTER_SIZE, 64);
        if (storedChecksum != computedChecksum) {
            throw new IOException("VHD footer checksum mismatch");
        }
        int formatVersion = VirtualDiskIO.readS32BE(footer, 12);
        if ((formatVersion >>> 16) != 1) {
            throw new IOException("Unsupported VHD format version: 0x" + Integer.toHexString(formatVersion));
        }
        long dataOffset = VirtualDiskIO.readS64BE(footer, 16);
        long currentSize = VirtualDiskIO.readS64BE(footer, 48);
        VirtualDiskIO.validateVirtualSize(currentSize, "VHD");

        int diskType = VirtualDiskIO.readS32BE(footer, 60);
        if (diskType == DISK_TYPE_DIFFERENCING) {
            throw new IOException("VHD differencing disks (diskType=4) are rejected for security");
        }
        if (diskType == DISK_TYPE_FIXED) {
            if (currentSize > fileLen - FOOTER_SIZE) {
                throw new IOException(
                    "Fixed VHD file truncated: virtualSize=" + currentSize + " dataArea=" + (fileLen - FOOTER_SIZE));
            }
            return new ParsedVhd(DISK_TYPE_FIXED, currentSize, 0L, 0, 0);
        }
        if (diskType != DISK_TYPE_DYNAMIC) {
            throw new IOException("Unsupported VHD diskType: " + diskType);
        }

        if (dataOffset < FOOTER_SIZE || dataOffset > fileLen - FOOTER_SIZE - DYNAMIC_HEADER_SIZE) {
            throw new IOException("VHD dynamic header offset out of bounds: " + dataOffset);
        }
        byte[] dyn = new byte[DYNAMIC_HEADER_SIZE];
        VirtualDiskIO.readFullyAt(raf, fileLen, dataOffset, dyn, 0, DYNAMIC_HEADER_SIZE);
        if (!VirtualDiskIO.bytesMatch(dyn, 0, DYNAMIC_COOKIE)) {
            throw new IOException("Invalid VHD dynamic header cookie");
        }
        int dynChecksum = VirtualDiskIO.readS32BE(dyn, 36);
        if (dynChecksum != computeOnesComplementChecksum(dyn, DYNAMIC_HEADER_SIZE, 36)) {
            throw new IOException("VHD dynamic header checksum mismatch");
        }
        long tableOffset = VirtualDiskIO.readS64BE(dyn, 16);
        long maxEntriesLong = VirtualDiskIO.readU32BE(dyn, 28);
        int blockSize = VirtualDiskIO.readS32BE(dyn, 32);
        if (blockSize < MIN_BLOCK_SIZE || blockSize > MAX_BLOCK_SIZE || !VirtualDiskIO.isPowerOfTwo(blockSize)) {
            throw new IOException("Invalid VHD dynamic blockSize: " + blockSize);
        }
        if (maxEntriesLong <= 0L || maxEntriesLong > MAX_BAT_ENTRIES) {
            throw new IOException("VHD BAT entry count out of safety bounds: " + maxEntriesLong);
        }
        long batBytes = maxEntriesLong * 4L;
        if (tableOffset < FOOTER_SIZE || tableOffset > fileLen - FOOTER_SIZE - batBytes) {
            throw new IOException("VHD BAT table out of file bounds: offset=" + tableOffset);
        }
        return new ParsedVhd(DISK_TYPE_DYNAMIC, currentSize, tableOffset, (int) maxEntriesLong, blockSize);
    }

    private static int computeOnesComplementChecksum(byte[] buf, int len, int checksumOffset) {
        int sum = 0;
        for (int i = 0; i < len; i++) {
            if (i >= checksumOffset && i < checksumOffset + 4) {
                continue;
            }
            sum += (buf[i] & 0xFF);
        }
        return ~sum;
    }

    @Override
    public DiskImageFormat getFormat() {
        return DiskImageFormat.VHD;
    }

    @Override
    public long getVirtualSizeBytes() {
        return virtualSizeBytes;
    }

    @Override
    public boolean isExactSize() {
        return true;
    }

    @Override
    public void convertToSparseBackend(SparseDiskBlockBackend dst, long maxTargetBytes, ProgressCallback cb,
        AtomicBoolean cancelFlag, BooleanSupplier pauseCheck) throws IOException {
        VirtualDiskIO.validateTargetCapacity(virtualSizeBytes, maxTargetBytes, dst);
        byte[] scratch = new byte[VirtualDiskIO.CHUNK_SIZE];
        if (diskType == DISK_TYPE_FIXED) {
            long written = VirtualDiskIO.streamContiguousRegion(
                raf,
                fileLen - FOOTER_SIZE,
                0L,
                0L,
                virtualSizeBytes,
                virtualSizeBytes,
                0L,
                scratch,
                dst,
                cb,
                cancelFlag,
                pauseCheck);
            if (cb != null) {
                cb.onProgress(virtualSizeBytes, virtualSizeBytes, written);
            }
            return;
        }

        // Dynamic VHD
        long dataEndLimit = fileLen - FOOTER_SIZE;
        byte[] batBytes = new byte[maxTableEntries * 4];
        VirtualDiskIO.readFullyAt(raf, dataEndLimit, tableOffset, batBytes, 0, batBytes.length);

        int sectorsPerBlock = blockSize / SECTOR_SIZE;
        int bitmapRawBytes = (sectorsPerBlock + 7) / 8;
        int bitmapPaddedBytes = ((bitmapRawBytes + SECTOR_SIZE - 1) / SECTOR_SIZE) * SECTOR_SIZE;
        byte[] bitmap = new byte[bitmapRawBytes];

        long numBlocks = (virtualSizeBytes + (long) blockSize - 1L) / (long) blockSize;
        int iterBlocks = (int) Math.min(numBlocks, (long) maxTableEntries);
        long writtenBytes = 0L;

        for (int b = 0; b < iterBlocks; b++) {
            VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
            long blockVirt = (long) b * (long) blockSize;
            long blockValidLen = Math.min((long) blockSize, virtualSizeBytes - blockVirt);
            int batEntry = VirtualDiskIO.readS32BE(batBytes, b * 4);
            if (batEntry == 0xFFFFFFFF) {
                if (cb != null) {
                    cb.onProgress(blockVirt + blockValidLen, virtualSizeBytes, writtenBytes);
                }
                continue;
            }
            long blockFileOff = (batEntry & 0xFFFFFFFFL) * (long) SECTOR_SIZE;
            long dataFileOff = blockFileOff + (long) bitmapPaddedBytes;
            if (blockFileOff < FOOTER_SIZE || dataFileOff > dataEndLimit) {
                throw new IOException("VHD BAT entry " + b + " out of bounds: sector=" + (batEntry & 0xFFFFFFFFL));
            }
            VirtualDiskIO.readFullyAt(raf, dataEndLimit, blockFileOff, bitmap, 0, bitmapRawBytes);

            int sectorsInValidBlock = (int) ((blockValidLen + SECTOR_SIZE - 1L) / SECTOR_SIZE);
            int chunkSectors = VirtualDiskIO.CHUNK_SIZE / SECTOR_SIZE; // 128 sectors = 64 KiB
            for (int s = 0; s < sectorsInValidBlock; s += chunkSectors) {
                VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
                int count = Math.min(chunkSectors, sectorsInValidBlock - s);
                int presentCount = 0;
                for (int k = 0; k < count; k++) {
                    if (isSectorPresent(bitmap, s + k)) {
                        presentCount++;
                    }
                }
                long chunkVirt = blockVirt + (long) s * (long) SECTOR_SIZE;
                int chunkBytes = (int) Math.min((long) count * (long) SECTOR_SIZE, virtualSizeBytes - chunkVirt);
                if (presentCount == 0) {
                    if (cb != null) {
                        cb.onProgress(chunkVirt + chunkBytes, virtualSizeBytes, writtenBytes);
                    }
                    continue;
                }
                if (presentCount == count) {
                    long readFileOff = dataFileOff + (long) s * (long) SECTOR_SIZE;
                    VirtualDiskIO.readFullyAt(raf, dataEndLimit, readFileOff, scratch, 0, chunkBytes);
                } else {
                    Arrays.fill(scratch, 0, chunkBytes, (byte) 0);
                    int k = 0;
                    while (k < count) {
                        if (!isSectorPresent(bitmap, s + k)) {
                            k++;
                            continue;
                        }
                        int runStart = k;
                        while (k < count && isSectorPresent(bitmap, s + k)) {
                            k++;
                        }
                        int bufOff = runStart * SECTOR_SIZE;
                        int runBytes = Math.min((k - runStart) * SECTOR_SIZE, chunkBytes - bufOff);
                        if (runBytes > 0) {
                            long runFileOff = dataFileOff + (long) (s + runStart) * (long) SECTOR_SIZE;
                            VirtualDiskIO.readFullyAt(raf, dataEndLimit, runFileOff, scratch, bufOff, runBytes);
                        }
                    }
                }
                if (!VirtualDiskIO.isAllZero(scratch, 0, chunkBytes)) {
                    dst.write(chunkVirt, scratch, 0, chunkBytes);
                    writtenBytes += (long) chunkBytes;
                }
                if (cb != null) {
                    cb.onProgress(chunkVirt + chunkBytes, virtualSizeBytes, writtenBytes);
                }
            }
        }
        if (cb != null) {
            cb.onProgress(virtualSizeBytes, virtualSizeBytes, writtenBytes);
        }
    }

    private static boolean isSectorPresent(byte[] bitmap, int sectorIdx) {
        return (bitmap[sectorIdx >>> 3] & (0x80 >>> (sectorIdx & 7))) != 0;
    }

    @Override
    public void close() throws IOException {
        raf.close();
    }
}
