package com.ocriscv.storage.disk;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Pure-Java reader for Microsoft VHDX ({@code .vhdx}) virtual hard disk images.
 *
 * <p>
 * Selects the highest-{@code SequenceNumber} valid {@code "head"} (CRC32C Castagnoli
 * {@code 0x82F63B78}), rejects un-replayed dirty logs, parses the {@code "regi"} Region Table
 * (rejecting unknown {@code Required} regions) and {@code "metadata"} table (rejecting
 * {@code HasParent} / differencing images and unknown required metadata items), and streams the
 * interleaved BAT skipping states {@code 0..3} in O(1) while rejecting state {@code 7}.
 */
public final class VhdxDiskImageReader implements VirtualDiskImageReader {

    private static final byte[] FILE_MAGIC = "vhdxfile".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] HEAD_MAGIC = "head".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] REGI_MAGIC = "regi".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] META_MAGIC = "metadata".getBytes(StandardCharsets.US_ASCII);

    private static final long HEADER_1_OFFSET = 0x10000L;
    private static final long HEADER_2_OFFSET = 0x20000L;
    private static final int HEADER_SIZE = 4096;
    private static final long REGION_1_OFFSET = 0x30000L;
    private static final long REGION_2_OFFSET = 0x40000L;
    private static final int REGION_TABLE_SIZE = 65536;
    private static final int MAX_ENTRIES = 2047;
    private static final long MIN_DATA_OFFSET = 0x100000L; // 1 MiB
    private static final int MIN_BLOCK_SIZE = 1024 * 1024; // 1 MiB
    private static final int MAX_BLOCK_SIZE = 256 * 1024 * 1024; // 256 MiB

    // Windows mixed-endian GUID byte sequences
    private static final byte[] GUID_REGION_BAT = hexBytes("6677c22d23f600429d64115e9bfd4a08");
    private static final byte[] GUID_REGION_METADATA = hexBytes("06a27c8b90479a4bb8fe575f050f886e");

    private static final byte[] GUID_META_FILE_PARAMS = hexBytes("3767a1ca36fa434db3b633f0aa44e76b");
    private static final byte[] GUID_META_VIRTUAL_DISK_SIZE = hexBytes("2442a52f1bcd7648b2115dbed83bf4b8");
    private static final byte[] GUID_META_LOGICAL_SECTOR_SIZE = hexBytes("1dbf41816fa90947ba47f233a8faab5f");
    private static final byte[] GUID_META_PHYSICAL_SECTOR_SIZE = hexBytes("c748a3cd5d4471449cc9e9885251c556");
    private static final byte[] GUID_META_PAGE83_DATA = hexBytes("ab12cabee6b2234593efc309e000c746");
    private static final byte[] GUID_META_PARENT_LOCATOR = hexBytes("2d5fd3a80bb34d45abf7d3d84834ab0c");

    private final RandomAccessFile raf;
    private final long fileLen;
    private final long virtualSizeBytes;
    private final int blockSize;
    private final int logicalSectorSize;
    private final long batOffset;
    private final long batLength;

    private VhdxDiskImageReader(RandomAccessFile raf, long fileLen, long virtualSizeBytes, int blockSize,
        int logicalSectorSize, long batOffset, long batLength) {
        this.raf = raf;
        this.fileLen = fileLen;
        this.virtualSizeBytes = virtualSizeBytes;
        this.blockSize = blockSize;
        this.logicalSectorSize = logicalSectorSize;
        this.batOffset = batOffset;
        this.batLength = batLength;
    }

    public static boolean hasMagic(byte[] prefix, int len) {
        return len >= FILE_MAGIC.length && VirtualDiskIO.bytesMatch(prefix, 0, FILE_MAGIC);
    }

    public static DiskImageProbeResult probe(File file) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            ParsedVhdx parsed = parseMetadata(raf, raf.length());
            return DiskImageProbeResult.ok(DiskImageFormat.VHDX, parsed.virtualSizeBytes, true);
        } catch (IOException e) {
            return DiskImageProbeResult.invalid(DiskImageFormat.VHDX, e.getMessage());
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    public static VhdxDiskImageReader open(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        boolean ok = false;
        try {
            long fileLen = raf.length();
            ParsedVhdx parsed = parseMetadata(raf, fileLen);
            ok = true;
            return new VhdxDiskImageReader(
                raf,
                fileLen,
                parsed.virtualSizeBytes,
                parsed.blockSize,
                parsed.logicalSectorSize,
                parsed.batOffset,
                parsed.batLength);
        } finally {
            if (!ok) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static final class ParsedVhdx {

        final long virtualSizeBytes;
        final int blockSize;
        final int logicalSectorSize;
        final long batOffset;
        final long batLength;

        ParsedVhdx(long virtualSizeBytes, int blockSize, int logicalSectorSize, long batOffset, long batLength) {
            this.virtualSizeBytes = virtualSizeBytes;
            this.blockSize = blockSize;
            this.logicalSectorSize = logicalSectorSize;
            this.batOffset = batOffset;
            this.batLength = batLength;
        }
    }

    private static final class ParsedHeader {

        final long sequenceNumber;
        final boolean hasActiveLogGuid;

        ParsedHeader(long sequenceNumber, boolean hasActiveLogGuid) {
            this.sequenceNumber = sequenceNumber;
            this.hasActiveLogGuid = hasActiveLogGuid;
        }
    }

    private static ParsedHeader tryParseHeader(RandomAccessFile raf, long fileLen, long offset) throws IOException {
        if (offset + HEADER_SIZE > fileLen) {
            return null;
        }
        byte[] buf = new byte[HEADER_SIZE];
        VirtualDiskIO.readFullyAt(raf, fileLen, offset, buf, 0, HEADER_SIZE);
        if (!VirtualDiskIO.bytesMatch(buf, 0, HEAD_MAGIC)) {
            return null;
        }
        int storedCrc = VirtualDiskIO.readS32LE(buf, 4);
        int calcCrc = VirtualDiskIO.crc32cWithZeroField(buf, HEADER_SIZE, 4);
        if (storedCrc != calcCrc) {
            return null;
        }
        int logVersion = VirtualDiskIO.readU16LE(buf, 64);
        int version = VirtualDiskIO.readU16LE(buf, 66);
        if (version != 1 || logVersion != 0) {
            return null;
        }
        long seq = VirtualDiskIO.readS64LE(buf, 8);
        boolean activeLog = !VirtualDiskIO.isAllZeroRegion(buf, 48, 16);
        return new ParsedHeader(seq, activeLog);
    }

    private static byte[] loadValidRegionTable(RandomAccessFile raf, long fileLen) throws IOException {
        long[] offsets = new long[] { REGION_1_OFFSET, REGION_2_OFFSET };
        byte[] buf = new byte[REGION_TABLE_SIZE];
        for (int i = 0; i < offsets.length; i++) {
            if (offsets[i] + REGION_TABLE_SIZE > fileLen) {
                continue;
            }
            VirtualDiskIO.readFullyAt(raf, fileLen, offsets[i], buf, 0, REGION_TABLE_SIZE);
            if (!VirtualDiskIO.bytesMatch(buf, 0, REGI_MAGIC)) {
                continue;
            }
            int storedCrc = VirtualDiskIO.readS32LE(buf, 4);
            int calcCrc = VirtualDiskIO.crc32cWithZeroField(buf, REGION_TABLE_SIZE, 4);
            if (storedCrc == calcCrc) {
                return buf;
            }
        }
        throw new IOException("No valid VHDX Region Table found (CRC32C check failed)");
    }

    private static ParsedVhdx parseMetadata(RandomAccessFile raf, long fileLen) throws IOException {
        if (fileLen < REGION_1_OFFSET + REGION_TABLE_SIZE) {
            throw new IOException("Truncated VHDX image");
        }
        byte[] magic = new byte[8];
        VirtualDiskIO.readFullyAt(raf, fileLen, 0L, magic, 0, 8);
        if (!VirtualDiskIO.bytesMatch(magic, 0, FILE_MAGIC)) {
            throw new IOException("Invalid VHDX file identifier");
        }

        ParsedHeader h1 = tryParseHeader(raf, fileLen, HEADER_1_OFFSET);
        ParsedHeader h2 = tryParseHeader(raf, fileLen, HEADER_2_OFFSET);
        ParsedHeader active;
        if (h1 != null && h2 != null) {
            active = Long.compareUnsigned(h1.sequenceNumber, h2.sequenceNumber) >= 0 ? h1 : h2;
        } else if (h1 != null) {
            active = h1;
        } else if (h2 != null) {
            active = h2;
        } else {
            throw new IOException("No valid VHDX header found (signature/CRC32C failed)");
        }
        if (active.hasActiveLogGuid) {
            throw new IOException("VHDX image has an un-replayed dirty log (LogGuid != 0); replay before importing");
        }

        byte[] regi = loadValidRegionTable(raf, fileLen);
        long entryCountLong = VirtualDiskIO.readU32LE(regi, 8);
        if (entryCountLong > MAX_ENTRIES) {
            throw new IOException("VHDX Region Table EntryCount exceeds 2047: " + entryCountLong);
        }
        int entryCount = (int) entryCountLong;

        long batOffset = -1L;
        long batLength = -1L;
        long metaOffset = -1L;
        long metaLength = -1L;

        for (int i = 0; i < entryCount; i++) {
            int off = 16 + i * 32;
            long regionFileOff = VirtualDiskIO.readS64LE(regi, off + 16);
            long regionLen = VirtualDiskIO.readU32LE(regi, off + 24);
            int required = VirtualDiskIO.readS32LE(regi, off + 28);

            if (VirtualDiskIO.bytesMatch(regi, off, GUID_REGION_BAT)) {
                batOffset = regionFileOff;
                batLength = regionLen;
            } else if (VirtualDiskIO.bytesMatch(regi, off, GUID_REGION_METADATA)) {
                metaOffset = regionFileOff;
                metaLength = regionLen;
            } else if ((required & 1) != 0) {
                throw new IOException("VHDX image contains an unknown required region");
            }
        }

        if (batOffset < MIN_DATA_OFFSET || batLength <= 0L || batOffset > fileLen - batLength) {
            throw new IOException("VHDX BAT region missing or out of bounds");
        }
        if (metaOffset < MIN_DATA_OFFSET || metaLength < 65536L
            || metaLength > 1024L * 1024L
            || metaOffset > fileLen - metaLength) {
            throw new IOException("VHDX Metadata region missing or out of bounds");
        }

        byte[] meta = new byte[(int) metaLength];
        VirtualDiskIO.readFullyAt(raf, fileLen, metaOffset, meta, 0, meta.length);
        if (!VirtualDiskIO.bytesMatch(meta, 0, META_MAGIC)) {
            throw new IOException("Invalid VHDX metadata table signature");
        }
        int metaEntries = VirtualDiskIO.readU16LE(meta, 10);
        if (metaEntries > MAX_ENTRIES || 32 + metaEntries * 32 > meta.length) {
            throw new IOException("Invalid VHDX metadata entry count: " + metaEntries);
        }

        int blockSize = -1;
        long virtualSize = -1L;
        int logicalSectorSize = -1;

        for (int i = 0; i < metaEntries; i++) {
            int off = 32 + i * 32;
            long itemOffset = VirtualDiskIO.readU32LE(meta, off + 16);
            long itemLen = VirtualDiskIO.readU32LE(meta, off + 20);
            int flags = VirtualDiskIO.readS32LE(meta, off + 24);
            boolean isRequired = (flags & 4) != 0;

            if (VirtualDiskIO.bytesMatch(meta, off, GUID_META_PARENT_LOCATOR)) {
                throw new IOException("VHDX differencing images (Parent Locator) are rejected for security");
            } else if (VirtualDiskIO.bytesMatch(meta, off, GUID_META_FILE_PARAMS)) {
                checkMetaItemBounds(itemOffset, itemLen, 8, meta.length, "File Parameters");
                int bs = VirtualDiskIO.readS32LE(meta, (int) itemOffset);
                int fpFlags = VirtualDiskIO.readS32LE(meta, (int) itemOffset + 4);
                if ((fpFlags & 2) != 0) {
                    throw new IOException("VHDX differencing images (HasParent=1) are rejected for security");
                }
                if (bs < MIN_BLOCK_SIZE || bs > MAX_BLOCK_SIZE || !VirtualDiskIO.isPowerOfTwo(bs)) {
                    throw new IOException("Invalid VHDX BlockSize: " + bs);
                }
                blockSize = bs;
            } else if (VirtualDiskIO.bytesMatch(meta, off, GUID_META_VIRTUAL_DISK_SIZE)) {
                checkMetaItemBounds(itemOffset, itemLen, 8, meta.length, "Virtual Disk Size");
                virtualSize = VirtualDiskIO.readS64LE(meta, (int) itemOffset);
            } else if (VirtualDiskIO.bytesMatch(meta, off, GUID_META_LOGICAL_SECTOR_SIZE)) {
                checkMetaItemBounds(itemOffset, itemLen, 4, meta.length, "Logical Sector Size");
                logicalSectorSize = VirtualDiskIO.readS32LE(meta, (int) itemOffset);
            } else if (VirtualDiskIO.bytesMatch(meta, off, GUID_META_PHYSICAL_SECTOR_SIZE)
                || VirtualDiskIO.bytesMatch(meta, off, GUID_META_PAGE83_DATA)) {
                // Known standard optional metadata items.
            } else if (isRequired) {
                throw new IOException("VHDX image contains an unknown required metadata item");
            }
        }

        if (blockSize <= 0) {
            throw new IOException("VHDX File Parameters metadata item missing");
        }
        VirtualDiskIO.validateVirtualSize(virtualSize, "VHDX");
        if (logicalSectorSize != 512 && logicalSectorSize != 4096) {
            throw new IOException("Unsupported VHDX Logical Sector Size: " + logicalSectorSize);
        }
        return new ParsedVhdx(virtualSize, blockSize, logicalSectorSize, batOffset, batLength);
    }

    private static void checkMetaItemBounds(long itemOff, long itemLen, int minLen, int regionLen, String name)
        throws IOException {
        if (itemLen < minLen || itemOff < 64L || itemOff + itemLen > regionLen) {
            throw new IOException("VHDX metadata item '" + name + "' out of bounds");
        }
    }

    private static byte[] hexBytes(String hex) {
        byte[] out = new byte[hex.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    @Override
    public DiskImageFormat getFormat() {
        return DiskImageFormat.VHDX;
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

        long chunkRatio = ((1L << 23) * (long) logicalSectorSize) / (long) blockSize;
        if (chunkRatio <= 0L) {
            throw new IOException("Invalid VHDX chunk ratio");
        }
        long totalPayloadBlocks = (virtualSizeBytes + (long) blockSize - 1L) / (long) blockSize;
        byte[] entryBuf = new byte[8];
        byte[] scratch = new byte[VirtualDiskIO.CHUNK_SIZE];
        long writtenBytes = 0L;

        for (long pbIdx = 0L; pbIdx < totalPayloadBlocks; pbIdx++) {
            VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
            long blockVirt = pbIdx * (long) blockSize;
            long validLen = Math.min((long) blockSize, virtualSizeBytes - blockVirt);

            long batIdx = pbIdx + (pbIdx / chunkRatio);
            long entryRelOff = batIdx * 8L;
            if (entryRelOff + 8L > batLength) {
                throw new IOException("VHDX BAT truncated before payload block " + pbIdx);
            }
            VirtualDiskIO.readFullyAt(raf, fileLen, batOffset + entryRelOff, entryBuf, 0, 8);
            long entry = VirtualDiskIO.readS64LE(entryBuf, 0);
            int state = (int) (entry & 0x7L);

            if (state >= 0 && state <= 3) {
                // NOT_PRESENT (0), UNDEFINED (1), ZERO (2), UNMAPPED (3) -> sparse skip O(1)
                if (cb != null) {
                    cb.onProgress(blockVirt + validLen, virtualSizeBytes, writtenBytes);
                }
                continue;
            }
            if (state == 6) {
                // PAYLOAD_BLOCK_FULLY_PRESENT
                long physOff = (entry >>> 20) << 20;
                if (physOff < MIN_DATA_OFFSET || physOff > fileLen - (long) blockSize) {
                    throw new IOException("VHDX BAT payload block " + pbIdx + " offset out of bounds: " + physOff);
                }
                writtenBytes += VirtualDiskIO.streamContiguousRegion(
                    raf,
                    fileLen,
                    physOff,
                    blockVirt,
                    validLen,
                    virtualSizeBytes,
                    writtenBytes,
                    scratch,
                    dst,
                    cb,
                    cancelFlag,
                    pauseCheck);
                continue;
            }
            throw new IOException("Unsupported VHDX BAT payload block state " + state + " at block " + pbIdx);
        }
        if (cb != null) {
            cb.onProgress(virtualSizeBytes, virtualSizeBytes, writtenBytes);
        }
    }

    @Override
    public void close() throws IOException {
        raf.close();
    }
}
