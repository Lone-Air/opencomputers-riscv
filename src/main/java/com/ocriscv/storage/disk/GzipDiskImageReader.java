package com.ocriscv.storage.disk;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.zip.GZIPInputStream;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Streaming reader for gzipped raw virtual hard disk images ({@code .img.gz} / {@code .raw.gz}).
 *
 * <p>
 * Probes the GZIP deflate magic ({@code 0x1F 0x8B 0x08}) and 32-bit trailer {@code ISIZE} hint
 * ({@code exactSize = false}). During conversion, strictly enforces anti-zip-bomb bounds by
 * aborting immediately if decompressed bytes exceed {@code maxTargetBytes} or 256 GiB.
 */
public final class GzipDiskImageReader implements VirtualDiskImageReader {

    private static final int MIN_GZIP_BYTES = 18;

    private final File file;
    private final long isizeHint;

    private GzipDiskImageReader(File file, long isizeHint) {
        this.file = file;
        this.isizeHint = isizeHint;
    }

    public static boolean hasMagic(byte[] prefix, int len) {
        return len >= 3 && (prefix[0] & 0xFF) == 0x1F && (prefix[1] & 0xFF) == 0x8B && (prefix[2] & 0xFF) == 0x08;
    }

    public static DiskImageProbeResult probe(File file) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            long len = raf.length();
            if (len < MIN_GZIP_BYTES) {
                return DiskImageProbeResult.invalid(DiskImageFormat.GZIP, "Truncated GZIP file");
            }
            byte[] hdr = new byte[3];
            VirtualDiskIO.readFullyAt(raf, len, 0L, hdr, 0, 3);
            if (!hasMagic(hdr, 3)) {
                return DiskImageProbeResult.invalid(DiskImageFormat.GZIP, "Invalid GZIP deflate header");
            }
            byte[] trailer = new byte[4];
            VirtualDiskIO.readFullyAt(raf, len, len - 4L, trailer, 0, 4);
            long isize = VirtualDiskIO.readU32LE(trailer, 0);
            return DiskImageProbeResult.ok(DiskImageFormat.GZIP, isize, false);
        } catch (IOException e) {
            return DiskImageProbeResult.invalid(DiskImageFormat.GZIP, e.getMessage());
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    public static GzipDiskImageReader open(File file) throws IOException {
        DiskImageProbeResult res = probe(file);
        if (!res.valid) {
            throw new IOException(res.errorReason);
        }
        return new GzipDiskImageReader(file, res.virtualSizeBytes);
    }

    @Override
    public DiskImageFormat getFormat() {
        return DiskImageFormat.GZIP;
    }

    @Override
    public long getVirtualSizeBytes() {
        return isizeHint;
    }

    @Override
    public boolean isExactSize() {
        return false;
    }

    @Override
    public void convertToSparseBackend(SparseDiskBlockBackend dst, long maxTargetBytes, ProgressCallback cb,
        AtomicBoolean cancelFlag, BooleanSupplier pauseCheck) throws IOException {
        if (dst == null) {
            throw new IllegalArgumentException("dst must not be null");
        }
        long effectiveLimit = Math
            .min(VirtualDiskIO.MAX_VIRTUAL_SIZE_BYTES, Math.min(maxTargetBytes, dst.getSizeBytes()));
        if (effectiveLimit <= 0L) {
            throw new IOException("Invalid target disk capacity: " + effectiveLimit);
        }

        byte[] chunk = new byte[VirtualDiskIO.CHUNK_SIZE];
        long totalDecompressed = 0L;
        long totalWritten = 0L;
        long reportedTotal = isizeHint > 0L ? isizeHint : 0L;

        GZIPInputStream gzis = null;
        try {
            gzis = new GZIPInputStream(new BufferedInputStream(new FileInputStream(file), 65536), 65536);
            int filled = 0;
            while (true) {
                VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
                long remainingAllowed = effectiveLimit - (totalDecompressed + (long) filled);
                // Read up to 1 byte past effectiveLimit to detect zip-bomb overflow immediately without
                // ever decompressing excess data into memory or writing out of bounds.
                int maxToRead = (int) Math
                    .min((long) (chunk.length - filled), Math.min((long) Integer.MAX_VALUE, remainingAllowed + 1L));
                int n = gzis.read(chunk, filled, maxToRead);
                if (n < 0) {
                    if (filled > 0) {
                        if (totalDecompressed + (long) filled > effectiveLimit) {
                            throw new IOException(
                                "Decompressed GZIP image exceeds target HDD capacity (" + effectiveLimit + " bytes)");
                        }
                        if (!VirtualDiskIO.isAllZero(chunk, 0, filled)) {
                            dst.write(totalDecompressed, chunk, 0, filled);
                            totalWritten += (long) filled;
                        }
                        totalDecompressed += (long) filled;
                        if (cb != null) {
                            cb.onProgress(
                                totalDecompressed,
                                Math.max(reportedTotal, totalDecompressed),
                                totalWritten);
                        }
                    }
                    break;
                }
                if (n == 0) {
                    continue;
                }
                filled += n;
                if (totalDecompressed + (long) filled > effectiveLimit) {
                    throw new IOException(
                        "Decompressed GZIP image exceeds target HDD capacity (" + effectiveLimit + " bytes)");
                }
                if (filled == chunk.length) {
                    if (!VirtualDiskIO.isAllZero(chunk, 0, filled)) {
                        dst.write(totalDecompressed, chunk, 0, filled);
                        totalWritten += (long) filled;
                    }
                    totalDecompressed += (long) filled;
                    filled = 0;
                    if (cb != null) {
                        cb.onProgress(totalDecompressed, Math.max(reportedTotal, totalDecompressed), totalWritten);
                    }
                }
            }
            if (totalDecompressed <= 0L) {
                throw new IOException("GZIP disk image decompressed to 0 bytes");
            }
            if (cb != null) {
                cb.onProgress(totalDecompressed, totalDecompressed, totalWritten);
            }
        } finally {
            if (gzis != null) {
                try {
                    gzis.close();
                } catch (IOException ignored) {}
            }
        }
    }

    @Override
    public void close() throws IOException {
        // Stream is opened and closed inside convertToSparseBackend.
    }
}
