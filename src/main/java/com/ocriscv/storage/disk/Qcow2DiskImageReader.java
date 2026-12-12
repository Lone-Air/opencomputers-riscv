package com.ocriscv.storage.disk;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Pure-Java reader for QEMU QCOW2 v2/v3 ({@code QFI\xfb}) virtual hard disk images.
 *
 * <p>
 * Supports standard allocated clusters, unallocated / v3 bit-0 zero clusters (O(1) sparse skip),
 * and bit-62 zlib-compressed clusters (raw DEFLATE strictly capped at {@code clusterSize} bytes).
 * Strictly rejects backing files, encrypted images, and unsupported v3 incompatible features
 * ({@code corrupt}, {@code external_data_file}, {@code zstd}, {@code extended_l2}).
 */
public final class Qcow2DiskImageReader implements VirtualDiskImageReader {

    private static final int MAGIC = 0x514649FB; // "QFI\xfb"
    private static final int MIN_HEADER_V2 = 72;
    private static final int MIN_HEADER_V3 = 104;
    private static final int MIN_CLUSTER_BITS = 9;
    private static final int MAX_CLUSTER_BITS = 21;
    private static final int MAX_L1_SIZE = 1_048_576;
    private static final int L2_CACHE_MAX_ENTRIES = 16;

    private static final long OFFSET_MASK = 0x00FFFFFFFFFFFE00L;
    private static final long FLAG_COMPRESSED = 1L << 62;
    private static final long FLAG_ZERO_CLUSTER = 1L;

    // QCOW2 v3 incompatible feature bits:
    // bit 0 = dirty refcount table (safe for read-only data reads)
    // bit 1 = corrupt
    // bit 2 = external data file
    // bit 3 = compression type (non-zlib, e.g. zstd)
    // bit 4 = extended L2 entries
    private static final long INCOMPAT_CORRUPT = 1L << 1;
    private static final long INCOMPAT_EXTERNAL_DATA_FILE = 1L << 2;
    private static final long INCOMPAT_COMPRESSION_TYPE = 1L << 3;
    private static final long INCOMPAT_EXTENDED_L2 = 1L << 4;
    private static final long INCOMPAT_KNOWN_MASK = 0x1FL;

    private final RandomAccessFile raf;
    private final long fileLen;
    private final int clusterBits;
    private final int clusterSize;
    private final int l2Entries;
    private final long virtualSizeBytes;
    private final long[] l1Table;
    private final LinkedHashMap<Long, long[]> l2Cache;

    private Qcow2DiskImageReader(RandomAccessFile raf, long fileLen, int clusterBits, long virtualSizeBytes,
        long[] l1Table) {
        this.raf = raf;
        this.fileLen = fileLen;
        this.clusterBits = clusterBits;
        this.clusterSize = 1 << clusterBits;
        this.l2Entries = this.clusterSize / 8;
        this.virtualSizeBytes = virtualSizeBytes;
        this.l1Table = l1Table;
        this.l2Cache = new LinkedHashMap<Long, long[]>(24, 0.75f, true) {

            private static final long serialVersionUID = 1L;

            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, long[]> eldest) {
                return size() > L2_CACHE_MAX_ENTRIES;
            }
        };
    }

    public static boolean hasMagic(byte[] prefix, int len) {
        return len >= 4 && VirtualDiskIO.readS32BE(prefix, 0) == MAGIC;
    }

    public static DiskImageProbeResult probe(File file) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            ParsedHeader hdr = parseHeader(raf, raf.length());
            return DiskImageProbeResult.ok(DiskImageFormat.QCOW2, hdr.virtualSizeBytes, true);
        } catch (IOException e) {
            return DiskImageProbeResult.invalid(DiskImageFormat.QCOW2, e.getMessage());
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    public static Qcow2DiskImageReader open(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        boolean ok = false;
        try {
            long fileLen = raf.length();
            ParsedHeader hdr = parseHeader(raf, fileLen);
            long[] l1 = new long[hdr.l1Size];
            if (hdr.l1Size > 0) {
                byte[] l1Buf = new byte[hdr.l1Size * 8];
                VirtualDiskIO.readFullyAt(raf, fileLen, hdr.l1TableOffset, l1Buf, 0, l1Buf.length);
                for (int i = 0; i < hdr.l1Size; i++) {
                    l1[i] = VirtualDiskIO.readS64BE(l1Buf, i * 8);
                }
            }
            ok = true;
            return new Qcow2DiskImageReader(raf, fileLen, hdr.clusterBits, hdr.virtualSizeBytes, l1);
        } finally {
            if (!ok) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static final class ParsedHeader {

        final int clusterBits;
        final long virtualSizeBytes;
        final int l1Size;
        final long l1TableOffset;

        ParsedHeader(int clusterBits, long virtualSizeBytes, int l1Size, long l1TableOffset) {
            this.clusterBits = clusterBits;
            this.virtualSizeBytes = virtualSizeBytes;
            this.l1Size = l1Size;
            this.l1TableOffset = l1TableOffset;
        }
    }

    private static ParsedHeader parseHeader(RandomAccessFile raf, long fileLen) throws IOException {
        if (fileLen < MIN_HEADER_V2) {
            throw new IOException("Truncated QCOW2 header");
        }
        byte[] hdr = new byte[MIN_HEADER_V3];
        int toRead = (int) Math.min((long) MIN_HEADER_V3, fileLen);
        VirtualDiskIO.readFullyAt(raf, fileLen, 0L, hdr, 0, toRead);

        if (VirtualDiskIO.readS32BE(hdr, 0) != MAGIC) {
            throw new IOException("Invalid QCOW2 magic");
        }
        int version = VirtualDiskIO.readS32BE(hdr, 4);
        if (version != 2 && version != 3) {
            throw new IOException("Unsupported QCOW2 version: " + version);
        }
        long backingFileOffset = VirtualDiskIO.readS64BE(hdr, 8);
        long backingFileSize = VirtualDiskIO.readU32BE(hdr, 16);
        if (backingFileOffset != 0L || backingFileSize != 0L) {
            throw new IOException("QCOW2 images with external backing files are rejected for security");
        }
        int clusterBits = VirtualDiskIO.readS32BE(hdr, 20);
        if (clusterBits < MIN_CLUSTER_BITS || clusterBits > MAX_CLUSTER_BITS) {
            throw new IOException("QCOW2 cluster_bits out of supported range [9..21]: " + clusterBits);
        }
        long virtualSize = VirtualDiskIO.readS64BE(hdr, 24);
        VirtualDiskIO.validateVirtualSize(virtualSize, "QCOW2");

        int cryptMethod = VirtualDiskIO.readS32BE(hdr, 32);
        if (cryptMethod != 0) {
            throw new IOException("Encrypted QCOW2 images are not supported (crypt_method=" + cryptMethod + ")");
        }
        long l1SizeLong = VirtualDiskIO.readU32BE(hdr, 36);
        if (l1SizeLong > MAX_L1_SIZE) {
            throw new IOException("QCOW2 l1_size exceeds safety limit: " + l1SizeLong);
        }
        long l1TableOffset = VirtualDiskIO.readS64BE(hdr, 40);

        int minHeaderLen = MIN_HEADER_V2;
        if (version == 3) {
            if (fileLen < MIN_HEADER_V3) {
                throw new IOException("Truncated QCOW2 v3 header");
            }
            long incompat = VirtualDiskIO.readS64BE(hdr, 72);
            if ((incompat & INCOMPAT_CORRUPT) != 0L) {
                throw new IOException("QCOW2 image is marked corrupt (incompatible bit 1)");
            }
            if ((incompat & INCOMPAT_EXTERNAL_DATA_FILE) != 0L) {
                throw new IOException("QCOW2 external data file images are rejected for security");
            }
            if ((incompat & INCOMPAT_COMPRESSION_TYPE) != 0L) {
                throw new IOException("QCOW2 non-zlib compression (e.g. zstd) is not supported");
            }
            if ((incompat & INCOMPAT_EXTENDED_L2) != 0L) {
                throw new IOException("QCOW2 extended L2 entries are not supported");
            }
            if ((incompat & ~INCOMPAT_KNOWN_MASK) != 0L) {
                throw new IOException("Unsupported QCOW2 v3 incompatible feature flags: 0x" + Long.toHexString(incompat));
            }
            long headerLen = VirtualDiskIO.readU32BE(hdr, 100);
            if (headerLen < MIN_HEADER_V3 || headerLen > fileLen) {
                throw new IOException("Invalid QCOW2 v3 header_length: " + headerLen);
            }
            minHeaderLen = (int) Math.min(headerLen, (long) Integer.MAX_VALUE);
        }

        if (l1SizeLong > 0L) {
            long l1Bytes = l1SizeLong * 8L;
            if (l1TableOffset < (long) minHeaderLen || l1TableOffset > fileLen - l1Bytes) {
                throw new IOException("QCOW2 L1 table out of file bounds: offset=" + l1TableOffset);
            }
        }
        return new ParsedHeader(clusterBits, virtualSize, (int) l1SizeLong, l1TableOffset);
    }

    private long[] loadL2Table(long l2Offset) throws IOException {
        Long key = Long.valueOf(l2Offset);
        long[] cached = l2Cache.get(key);
        if (cached != null) {
            return cached;
        }
        if (l2Offset < (long) MIN_HEADER_V2 || l2Offset > fileLen - (long) clusterSize) {
            throw new IOException("QCOW2 L2 table out of file bounds: " + l2Offset);
        }
        byte[] raw = new byte[clusterSize];
        VirtualDiskIO.readFullyAt(raf, fileLen, l2Offset, raw, 0, clusterSize);
        long[] table = new long[l2Entries];
        for (int i = 0; i < l2Entries; i++) {
            table[i] = VirtualDiskIO.readS64BE(raw, i * 8);
        }
        l2Cache.put(key, table);
        return table;
    }

    private void decompressCluster(long l2Entry, byte[] outBuf) throws IOException {
        int csizeBits = clusterBits - 8;
        int csizeShift = 62 - csizeBits;
        long csizeMask = (1L << csizeBits) - 1L;
        long coffsetMask = (1L << csizeShift) - 1L;

        long coffset = l2Entry & coffsetMask;
        long nbCsectors = ((l2Entry >>> csizeShift) & csizeMask) + 1L;
        long csize = nbCsectors * 512L - (coffset & 511L);
        if (coffset < (long) MIN_HEADER_V2 || coffset >= fileLen || csize <= 0L) {
            throw new IOException("Invalid QCOW2 compressed cluster descriptor: off=" + coffset + " csize=" + csize);
        }
        long maxRead = Math.min(csize, fileLen - coffset);
        if (maxRead <= 0L || maxRead > (long) clusterSize + 65536L) {
            throw new IOException("QCOW2 compressed cluster size out of bounds: " + maxRead);
        }
        byte[] compressed = new byte[(int) maxRead];
        VirtualDiskIO.readFullyAt(raf, fileLen, coffset, compressed, 0, compressed.length);

        Arrays.fill(outBuf, (byte) 0);
        Inflater inflater = new Inflater(true); // Raw DEFLATE (no zlib header)
        try {
            inflater.setInput(compressed, 0, compressed.length);
            int totalOut = 0;
            while (totalOut < clusterSize && !inflater.finished()) {
                int produced = inflater.inflate(outBuf, totalOut, clusterSize - totalOut);
                if (produced > 0) {
                    totalOut += produced;
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break;
                }
            }
            if (!inflater.finished() && totalOut < clusterSize) {
                throw new IOException("Truncated or invalid QCOW2 compressed cluster stream at offset " + coffset);
            }
        } catch (DataFormatException e) {
            throw new IOException("Corrupt QCOW2 compressed cluster at offset " + coffset, e);
        } finally {
            inflater.end();
        }
    }

    @Override
    public DiskImageFormat getFormat() {
        return DiskImageFormat.QCOW2;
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
        byte[] scratch = new byte[Math.min(clusterSize, VirtualDiskIO.CHUNK_SIZE)];
        byte[] inflateBuf = null;
        long writtenBytes = 0L;
        long l1SpanBytes = (long) l2Entries * (long) clusterSize;

        for (int i = 0; i < l1Table.length; i++) {
            VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
            long l1StartVirt = (long) i * l1SpanBytes;
            if (l1StartVirt >= virtualSizeBytes) {
                break;
            }
            long l2Offset = l1Table[i] & OFFSET_MASK;
            if (l2Offset == 0L) {
                long processed = Math.min(virtualSizeBytes, l1StartVirt + l1SpanBytes);
                if (cb != null) {
                    cb.onProgress(processed, virtualSizeBytes, writtenBytes);
                }
                continue;
            }
            long[] l2 = loadL2Table(l2Offset);
            for (int j = 0; j < l2Entries; j++) {
                VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
                long clusterVirt = l1StartVirt + (long) j * (long) clusterSize;
                if (clusterVirt >= virtualSizeBytes) {
                    break;
                }
                long validLen = Math.min((long) clusterSize, virtualSizeBytes - clusterVirt);
                long entry = l2[j];
                if (entry == 0L) {
                    if (cb != null) {
                        cb.onProgress(clusterVirt + validLen, virtualSizeBytes, writtenBytes);
                    }
                    continue;
                }
                if ((entry & FLAG_COMPRESSED) != 0L) {
                    if (inflateBuf == null) {
                        inflateBuf = new byte[clusterSize];
                    }
                    decompressCluster(entry, inflateBuf);
                    writtenBytes += VirtualDiskIO
                        .writeChunkedNonZero(dst, clusterVirt, inflateBuf, 0, (int) validLen);
                    if (cb != null) {
                        cb.onProgress(clusterVirt + validLen, virtualSizeBytes, writtenBytes);
                    }
                } else {
                    if ((entry & FLAG_ZERO_CLUSTER) != 0L) {
                        if (cb != null) {
                            cb.onProgress(clusterVirt + validLen, virtualSizeBytes, writtenBytes);
                        }
                        continue;
                    }
                    long hostOff = entry & OFFSET_MASK;
                    if (hostOff == 0L) {
                        if (cb != null) {
                            cb.onProgress(clusterVirt + validLen, virtualSizeBytes, writtenBytes);
                        }
                        continue;
                    }
                    if (hostOff < (long) MIN_HEADER_V2 || hostOff > fileLen - (long) clusterSize) {
                        throw new IOException("QCOW2 data cluster out of file bounds: " + hostOff);
                    }
                    writtenBytes += VirtualDiskIO.streamContiguousRegion(
                        raf,
                        fileLen,
                        hostOff,
                        clusterVirt,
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
        }
        if (cb != null) {
            cb.onProgress(virtualSizeBytes, virtualSizeBytes, writtenBytes);
        }
    }

    @Override
    public void close() throws IOException {
        l2Cache.clear();
        raf.close();
    }
}
