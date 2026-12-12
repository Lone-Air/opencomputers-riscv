package com.ocriscv.storage.disk;

import java.io.EOFException;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Shared bounds-checked binary I/O, CRC32C (Castagnoli), power-of-two validation, zero-chunk
 * detection, and cooperative pause/cancel helpers for all virtual disk image readers.
 */
final class VirtualDiskIO {

    static final long MAX_VIRTUAL_SIZE_BYTES = 256L * 1024L * 1024L * 1024L; // 256 GiB
    static final int CHUNK_SIZE = 64 * 1024; // 64 KiB
    private static final int PAUSE_POLL_MS = 50;

    private static final int[] CRC32C_TABLE = buildCrc32cTable();

    private VirtualDiskIO() {}

    private static int[] buildCrc32cTable() {
        int[] table = new int[256];
        for (int i = 0; i < 256; i++) {
            int crc = i;
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 1) != 0) {
                    crc = (crc >>> 1) ^ 0x82F63B78;
                } else {
                    crc >>>= 1;
                }
            }
            table[i] = crc;
        }
        return table;
    }

    /** Computes Castagnoli CRC-32C ({@code 0x82F63B78}) over {@code buf[off .. off + len)}. */
    static int crc32c(byte[] buf, int off, int len) {
        int crc = 0xFFFFFFFF;
        int end = off + len;
        for (int i = off; i < end; i++) {
            crc = (crc >>> 8) ^ CRC32C_TABLE[(crc ^ buf[i]) & 0xFF];
        }
        return ~crc;
    }

    /**
     * Computes Castagnoli CRC-32C over {@code buf[0 .. len)} treating the 4-byte field at
     * {@code zeroFieldOffset} as zeros (used by VHDX headers and region tables).
     */
    static int crc32cWithZeroField(byte[] buf, int len, int zeroFieldOffset) {
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < len; i++) {
            int b = (i >= zeroFieldOffset && i < zeroFieldOffset + 4) ? 0 : (buf[i] & 0xFF);
            crc = (crc >>> 8) ^ CRC32C_TABLE[(crc ^ b) & 0xFF];
        }
        return ~crc;
    }

    static void validateVirtualSize(long virtualSizeBytes, String formatLabel) throws IOException {
        if (virtualSizeBytes <= 0L || virtualSizeBytes > MAX_VIRTUAL_SIZE_BYTES) {
            throw new IOException(
                formatLabel + " virtual disk size out of supported range (1 .. 256 GiB): " + virtualSizeBytes);
        }
    }

    static boolean isPowerOfTwo(long v) {
        return v > 0L && (v & (v - 1L)) == 0L;
    }

    static boolean isAllZero(byte[] buf, int off, int len) {
        int end = off + len;
        for (int i = off; i < end; i++) {
            if (buf[i] != 0) {
                return false;
            }
        }
        return true;
    }

    static boolean bytesMatch(byte[] buf, int off, byte[] expected) {
        if (buf == null || expected == null || off < 0 || off + expected.length > buf.length) {
            return false;
        }
        for (int i = 0; i < expected.length; i++) {
            if (buf[off + i] != expected[i]) {
                return false;
            }
        }
        return true;
    }

    static boolean isAllZeroRegion(byte[] buf, int off, int len) {
        return isAllZero(buf, off, len);
    }

    static int readU16LE(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8);
    }

    static int readS32LE(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }

    static long readU32LE(byte[] b, int o) {
        return readS32LE(b, o) & 0xFFFFFFFFL;
    }

    static long readS64LE(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8)
            | ((b[o + 2] & 0xFFL) << 16)
            | ((b[o + 3] & 0xFFL) << 24)
            | ((b[o + 4] & 0xFFL) << 32)
            | ((b[o + 5] & 0xFFL) << 40)
            | ((b[o + 6] & 0xFFL) << 48)
            | ((b[o + 7] & 0xFFL) << 56);
    }

    static int readS32BE(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }

    static long readU32BE(byte[] b, int o) {
        return readS32BE(b, o) & 0xFFFFFFFFL;
    }

    static long readS64BE(byte[] b, int o) {
        return ((b[o] & 0xFFL) << 56) | ((b[o + 1] & 0xFFL) << 48)
            | ((b[o + 2] & 0xFFL) << 40)
            | ((b[o + 3] & 0xFFL) << 32)
            | ((b[o + 4] & 0xFFL) << 24)
            | ((b[o + 5] & 0xFFL) << 16)
            | ((b[o + 6] & 0xFFL) << 8)
            | (b[o + 7] & 0xFFL);
    }

    /** Reads exactly {@code len} bytes from {@code raf} at {@code fileOffset}, verifying bounds. */
    static void readFullyAt(RandomAccessFile raf, long fileLen, long fileOffset, byte[] dst, int dstOff, int len)
        throws IOException {
        if (len == 0) {
            return;
        }
        if (fileOffset < 0L || len < 0 || fileOffset > fileLen - (long) len) {
            throw new EOFException(
                "Disk image read out of bounds: offset=" + fileOffset + " len=" + len + " fileLen=" + fileLen);
        }
        raf.seek(fileOffset);
        raf.readFully(dst, dstOff, len);
    }

    /**
     * Checks {@code cancelFlag} and cooperatively blocks while {@code pauseCheck} returns
     * {@code true}, waking promptly if {@code cancelFlag} is set.
     */
    static void checkCancelAndPause(AtomicBoolean cancelFlag, BooleanSupplier pauseCheck) throws IOException {
        if (cancelFlag != null && cancelFlag.get()) {
            throw new VirtualDiskImageReader.DownloadCancelledException();
        }
        if (pauseCheck == null) {
            return;
        }
        while (pauseCheck.getAsBoolean()) {
            if (cancelFlag != null && cancelFlag.get()) {
                throw new VirtualDiskImageReader.DownloadCancelledException();
            }
            try {
                Thread.sleep(PAUSE_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread()
                    .interrupt();
                if (cancelFlag != null && cancelFlag.get()) {
                    throw new VirtualDiskImageReader.DownloadCancelledException();
                }
            }
        }
        if (cancelFlag != null && cancelFlag.get()) {
            throw new VirtualDiskImageReader.DownloadCancelledException();
        }
    }

    static void validateTargetCapacity(long virtualSizeBytes, long maxTargetBytes, SparseDiskBlockBackend dst)
        throws IOException {
        if (dst == null) {
            throw new IllegalArgumentException("dst must not be null");
        }
        long effectiveLimit = Math.min(maxTargetBytes, dst.getSizeBytes());
        if (virtualSizeBytes > effectiveLimit) {
            throw new IOException(
                "Image virtual size (" + virtualSizeBytes + " bytes) exceeds target HDD capacity ("
                    + effectiveLimit
                    + " bytes)");
        }
    }

    /**
     * Writes {@code buf[off .. off + len)} at {@code virtualOffset} in 64 KiB slices, skipping any
     * slice that is all zeros, and returns the number of non-zero bytes written.
     */
    static long writeChunkedNonZero(SparseDiskBlockBackend dst, long virtualOffset, byte[] buf, int off, int len)
        throws IOException {
        long written = 0L;
        int pos = 0;
        while (pos < len) {
            int step = Math.min(CHUNK_SIZE, len - pos);
            if (!isAllZero(buf, off + pos, step)) {
                dst.write(virtualOffset + (long) pos, buf, off + pos, step);
                written += (long) step;
            }
            pos += step;
        }
        return written;
    }

    /**
     * Streams a contiguous host region {@code [fileOffset, fileOffset + length)} into {@code dst}
     * at {@code virtualOffset} in 64 KiB chunks, skipping all-zero chunks, polling pause/cancel,
     * and invoking {@code cb}.
     *
     * @return non-zero bytes written during this call
     */
    static long streamContiguousRegion(RandomAccessFile raf, long fileLen, long fileOffset, long virtualOffset,
        long length, long totalVirtualBytes, long priorWrittenBytes, byte[] scratchBuf, SparseDiskBlockBackend dst,
        VirtualDiskImageReader.ProgressCallback cb, AtomicBoolean cancelFlag, BooleanSupplier pauseCheck)
        throws IOException {
        long written = 0L;
        long done = 0L;
        while (done < length) {
            checkCancelAndPause(cancelFlag, pauseCheck);
            int step = (int) Math.min((long) scratchBuf.length, length - done);
            readFullyAt(raf, fileLen, fileOffset + done, scratchBuf, 0, step);
            if (!isAllZero(scratchBuf, 0, step)) {
                dst.write(virtualOffset + done, scratchBuf, 0, step);
                written += (long) step;
            }
            done += (long) step;
            if (cb != null) {
                cb.onProgress(virtualOffset + done, totalVirtualBytes, priorWrittenBytes + written);
            }
        }
        return written;
    }
}
