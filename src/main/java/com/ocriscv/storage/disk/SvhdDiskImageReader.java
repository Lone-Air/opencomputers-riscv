package com.ocriscv.storage.disk;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Reader for native OpenComputers RISC-V {@code .svhd} ({@code OCSVHD1\0}) two-level sparse virtual
 * hard disk images. Validates header geometry and all L1/L2 file offsets, skipping unallocated L1
 * and L2 entries in O(1).
 */
public final class SvhdDiskImageReader implements VirtualDiskImageReader {

    public static final byte[] MAGIC = "OCSVHD1\0".getBytes(StandardCharsets.US_ASCII);
    private static final int HEADER_SIZE = 64;
    private static final int FORMAT_VERSION = 1;
    private static final int MIN_CHUNK_SIZE = 512;
    private static final int MAX_CHUNK_SIZE = 1024 * 1024;
    private static final int EXPECTED_L2_ENTRIES = 512;

    private final RandomAccessFile raf;
    private final long fileLen;
    private final int chunkSize;
    private final long virtualSizeBytes;
    private final int l1Entries;
    private final int l2Entries;
    private final long dataRegionOffset;
    private final long[] l1Table;

    private SvhdDiskImageReader(RandomAccessFile raf, long fileLen, int chunkSize, long virtualSizeBytes, int l1Entries,
        int l2Entries, long dataRegionOffset, long[] l1Table) {
        this.raf = raf;
        this.fileLen = fileLen;
        this.chunkSize = chunkSize;
        this.virtualSizeBytes = virtualSizeBytes;
        this.l1Entries = l1Entries;
        this.l2Entries = l2Entries;
        this.dataRegionOffset = dataRegionOffset;
        this.l1Table = l1Table;
    }

    public static boolean hasMagic(byte[] prefix, int len) {
        return len >= MAGIC.length && VirtualDiskIO.bytesMatch(prefix, 0, MAGIC);
    }

    public static DiskImageProbeResult probe(File file) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            ParsedHeader hdr = parseHeader(raf, raf.length());
            return DiskImageProbeResult.ok(DiskImageFormat.SVHD, hdr.capacityBytes, true);
        } catch (IOException e) {
            return DiskImageProbeResult.invalid(DiskImageFormat.SVHD, e.getMessage());
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    public static SvhdDiskImageReader open(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        boolean ok = false;
        try {
            long fileLen = raf.length();
            ParsedHeader hdr = parseHeader(raf, fileLen);
            byte[] l1Buf = new byte[hdr.l1Entries * 8];
            VirtualDiskIO.readFullyAt(raf, fileLen, hdr.l1TableOffset, l1Buf, 0, l1Buf.length);
            long[] l1 = new long[hdr.l1Entries];
            long l2TableBytes = (long) hdr.l2Entries * 8L;
            byte[] l2Buf = new byte[(int) l2TableBytes];
            for (int i = 0; i < hdr.l1Entries; i++) {
                long l2Off = VirtualDiskIO.readS64LE(l1Buf, i * 8);
                l1[i] = l2Off;
                if (l2Off == 0L) {
                    continue;
                }
                if (l2Off < hdr.dataRegionOffset || l2Off > fileLen - l2TableBytes) {
                    throw new IOException("SVHD L1 entry " + i + " out of file bounds: " + l2Off);
                }
                VirtualDiskIO.readFullyAt(raf, fileLen, l2Off, l2Buf, 0, l2Buf.length);
                for (int j = 0; j < hdr.l2Entries; j++) {
                    long chunkOff = VirtualDiskIO.readS64LE(l2Buf, j * 8);
                    if (chunkOff != 0L && (chunkOff < hdr.dataRegionOffset || chunkOff > fileLen - hdr.chunkSize)) {
                        throw new IOException("SVHD L2 entry [" + i + "," + j + "] out of file bounds: " + chunkOff);
                    }
                }
            }
            ok = true;
            return new SvhdDiskImageReader(
                raf,
                fileLen,
                hdr.chunkSize,
                hdr.capacityBytes,
                hdr.l1Entries,
                hdr.l2Entries,
                hdr.dataRegionOffset,
                l1);
        } finally {
            if (!ok) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static final class ParsedHeader {

        final int chunkSize;
        final long capacityBytes;
        final int l1Entries;
        final int l2Entries;
        final long l1TableOffset;
        final long dataRegionOffset;

        ParsedHeader(int chunkSize, long capacityBytes, int l1Entries, int l2Entries, long l1TableOffset,
            long dataRegionOffset) {
            this.chunkSize = chunkSize;
            this.capacityBytes = capacityBytes;
            this.l1Entries = l1Entries;
            this.l2Entries = l2Entries;
            this.l1TableOffset = l1TableOffset;
            this.dataRegionOffset = dataRegionOffset;
        }
    }

    private static ParsedHeader parseHeader(RandomAccessFile raf, long fileLen) throws IOException {
        if (fileLen < HEADER_SIZE) {
            throw new IOException("Truncated SVHD header");
        }
        byte[] header = new byte[HEADER_SIZE];
        VirtualDiskIO.readFullyAt(raf, fileLen, 0L, header, 0, HEADER_SIZE);
        if (!VirtualDiskIO.bytesMatch(header, 0, MAGIC)) {
            throw new IOException("Invalid SVHD magic");
        }
        int version = VirtualDiskIO.readS32LE(header, 8);
        if (version != FORMAT_VERSION) {
            throw new IOException("Unsupported SVHD version: " + version);
        }
        int chunkSize = VirtualDiskIO.readS32LE(header, 12);
        if (chunkSize < MIN_CHUNK_SIZE || chunkSize > MAX_CHUNK_SIZE || !VirtualDiskIO.isPowerOfTwo(chunkSize)) {
            throw new IOException("Invalid SVHD chunkSize: " + chunkSize);
        }
        long capacity = VirtualDiskIO.readS64LE(header, 16);
        VirtualDiskIO.validateVirtualSize(capacity, "SVHD");
        int l1Entries = VirtualDiskIO.readS32LE(header, 24);
        int l2Entries = VirtualDiskIO.readS32LE(header, 28);
        if (l2Entries != EXPECTED_L2_ENTRIES) {
            throw new IOException("Unsupported SVHD l2Entries: " + l2Entries);
        }
        long l1Offset = VirtualDiskIO.readS64LE(header, 32);
        long dataOffset = VirtualDiskIO.readS64LE(header, 40);

        long expectedChunks = (capacity + (long) chunkSize - 1L) / (long) chunkSize;
        long expectedL1Long = (expectedChunks + (long) l2Entries - 1L) / (long) l2Entries;
        if (expectedL1Long <= 0L || expectedL1Long > 1_048_576L || l1Entries != (int) expectedL1Long) {
            throw new IOException("Corrupt SVHD L1 entry count: " + l1Entries);
        }
        long l1Bytes = (long) l1Entries * 8L;
        if (l1Offset < HEADER_SIZE || dataOffset < l1Offset + l1Bytes || dataOffset > fileLen) {
            throw new IOException("Corrupt SVHD table offsets");
        }
        return new ParsedHeader(chunkSize, capacity, l1Entries, l2Entries, l1Offset, dataOffset);
    }

    @Override
    public DiskImageFormat getFormat() {
        return DiskImageFormat.SVHD;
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
        byte[] l2Buf = new byte[l2Entries * 8];
        byte[] scratch = new byte[Math.min(chunkSize, VirtualDiskIO.CHUNK_SIZE)];
        long writtenBytes = 0L;
        long l1SpanBytes = (long) l2Entries * (long) chunkSize;

        for (int i = 0; i < l1Entries; i++) {
            VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
            long l1StartVirt = (long) i * l1SpanBytes;
            if (l1StartVirt >= virtualSizeBytes) {
                break;
            }
            long l2Off = l1Table[i];
            if (l2Off == 0L) {
                long processed = Math.min(virtualSizeBytes, l1StartVirt + l1SpanBytes);
                if (cb != null) {
                    cb.onProgress(processed, virtualSizeBytes, writtenBytes);
                }
                continue;
            }
            VirtualDiskIO.readFullyAt(raf, fileLen, l2Off, l2Buf, 0, l2Buf.length);
            for (int j = 0; j < l2Entries; j++) {
                VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
                long chunkVirt = l1StartVirt + (long) j * (long) chunkSize;
                if (chunkVirt >= virtualSizeBytes) {
                    break;
                }
                long validLen = Math.min((long) chunkSize, virtualSizeBytes - chunkVirt);
                long chunkOff = VirtualDiskIO.readS64LE(l2Buf, j * 8);
                if (chunkOff == 0L) {
                    if (cb != null) {
                        cb.onProgress(chunkVirt + validLen, virtualSizeBytes, writtenBytes);
                    }
                    continue;
                }
                if (chunkOff < dataRegionOffset || chunkOff > fileLen - (long) chunkSize) {
                    throw new IOException("SVHD L2 entry [" + i + "," + j + "] out of bounds: " + chunkOff);
                }
                writtenBytes += VirtualDiskIO.streamContiguousRegion(
                    raf,
                    fileLen,
                    chunkOff,
                    chunkVirt,
                    validLen,
                    virtualSizeBytes,
                    writtenBytes,
                    scratch,
                    dst,
                    cb,
                    cancelFlag,
                    pauseCheck);
            }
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
