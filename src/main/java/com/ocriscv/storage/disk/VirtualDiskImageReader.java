package com.ocriscv.storage.disk;

import java.io.Closeable;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Unified pure-Java streaming reader for virtual hard disk images, converting any supported format
 * into a sparse {@link SparseDiskBlockBackend} ({@code .svhd}) while skipping unallocated and
 * all-zero extents in O(1) without allocating unnecessary host blocks.
 */
public interface VirtualDiskImageReader extends Closeable {

    /**
     * Progress callback invoked periodically during {@link #convertToSparseBackend}.
     */
    interface ProgressCallback {

        /**
         * Reports conversion progress.
         *
         * @param processedVirtualBytes virtual bytes processed (including skipped sparse holes)
         * @param totalVirtualBytes     total virtual disk size (or {@code 0} if unknown while streaming)
         * @param writtenNonZeroBytes   cumulative non-zero bytes written to the destination backend
         */
        void onProgress(long processedVirtualBytes, long totalVirtualBytes, long writtenNonZeroBytes);
    }

    /**
     * Checked {@link IOException} thrown when {@code cancelFlag} becomes {@code true} during conversion.
     */
    final class DownloadCancelledException extends IOException {

        private static final long serialVersionUID = 1L;

        public DownloadCancelledException() {
            super("Disk image download cancelled");
        }
    }

    DiskImageFormat getFormat();

    long getVirtualSizeBytes();

    boolean isExactSize();

    /**
     * Streams the virtual disk image into {@code dst} in 64 KiB chunks, skipping unallocated and
     * all-zero extents in O(1), honoring {@code maxTargetBytes}, {@code cancelFlag}, and
     * {@code pauseCheck}.
     *
     * @param dst            destination sparse disk backend
     * @param maxTargetBytes maximum allowed logical bytes (target HDD capacity)
     * @param cb             optional progress callback
     * @param cancelFlag     optional cancellation flag polled cooperatively
     * @param pauseCheck     optional pause supplier; when it returns {@code true}, the worker sleeps
     *                       briefly until unpaused or cancelled
     * @throws DownloadCancelledException if cancelled via {@code cancelFlag}
     * @throws IOException                on corrupt image, size overflow, zip-bomb, or I/O failure
     */
    void convertToSparseBackend(SparseDiskBlockBackend dst, long maxTargetBytes, ProgressCallback cb,
        AtomicBoolean cancelFlag, BooleanSupplier pauseCheck) throws IOException;
}
