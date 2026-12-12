package com.ocriscv.storage.disk;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Reader for flat {@code .raw} / {@code .img} virtual hard disk images. Streams 64 KiB chunks and
 * skips all-zero chunks so output {@code .svhd} files remain compact and sparse.
 */
public final class RawDiskImageReader implements VirtualDiskImageReader {

    private final RandomAccessFile raf;
    private final long virtualSizeBytes;

    private RawDiskImageReader(RandomAccessFile raf, long virtualSizeBytes) {
        this.raf = raf;
        this.virtualSizeBytes = virtualSizeBytes;
    }

    public static DiskImageProbeResult probe(File file) {
        if (file == null || !file.isFile()) {
            return DiskImageProbeResult.invalid(DiskImageFormat.RAW, "File does not exist");
        }
        long len = file.length();
        if (len <= 0L || len > VirtualDiskIO.MAX_VIRTUAL_SIZE_BYTES) {
            return DiskImageProbeResult
                .invalid(DiskImageFormat.RAW, "Raw disk image size out of range (1 .. 256 GiB): " + len);
        }
        return DiskImageProbeResult.ok(DiskImageFormat.RAW, len, true);
    }

    public static RawDiskImageReader open(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        boolean ok = false;
        try {
            long len = raf.length();
            VirtualDiskIO.validateVirtualSize(len, "RAW");
            ok = true;
            return new RawDiskImageReader(raf, len);
        } finally {
            if (!ok) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    @Override
    public DiskImageFormat getFormat() {
        return DiskImageFormat.RAW;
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
        byte[] buf = new byte[VirtualDiskIO.CHUNK_SIZE];
        long written = VirtualDiskIO.streamContiguousRegion(
            raf,
            virtualSizeBytes,
            0L,
            0L,
            virtualSizeBytes,
            virtualSizeBytes,
            0L,
            buf,
            dst,
            cb,
            cancelFlag,
            pauseCheck);
        if (cb != null) {
            cb.onProgress(virtualSizeBytes, virtualSizeBytes, written);
        }
    }

    @Override
    public void close() throws IOException {
        raf.close();
    }
}
