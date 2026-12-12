package com.ocriscv.storage.disk;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.ocriscv.platform.SparseDiskBlockBackend;

/**
 * Pure-Java reader for VirtualBox VDI v1.1 ({@code .vdi}) virtual hard disk images.
 *
 * <p>
 * Supports Dynamic ({@code imageType = 1}) and Fixed ({@code imageType = 2}) images, skipping
 * {@code 0xFFFFFFFF} (FREE) and {@code 0xFFFFFFFE} (ZERO) block map entries in O(1), while
 * strictly rejecting Undo ({@code 3}), Differencing ({@code 4}), and parent-linked images.
 */
public final class VdiDiskImageReader implements VirtualDiskImageReader {

    private static final int SIGNATURE = 0xBEDA107F;
    private static final int VERSION_1_1 = 0x00010001;
    private static final int MIN_HEADER_FILE_BYTES = 0x200;

    private static final int IMAGE_TYPE_DYNAMIC = 1;
    private static final int IMAGE_TYPE_FIXED = 2;
    private static final int IMAGE_TYPE_UNDO = 3;
    private static final int IMAGE_TYPE_DIFF = 4;

    private static final int MIN_BLOCK_SIZE = 4 * 1024;
    private static final int MAX_BLOCK_SIZE = 64 * 1024 * 1024;
    private static final int MAX_BLOCK_EXTRA = 64 * 1024;
    private static final int MAX_BLOCKS = 4_194_304;

    private static final int BLOCK_FREE = 0xFFFFFFFF;
    private static final int BLOCK_ZERO = 0xFFFFFFFE;

    private final RandomAccessFile raf;
    private final long fileLen;
    private final long virtualSizeBytes;
    private final long offBlocks;
    private final long offData;
    private final int cbBlock;
    private final int cbBlockExtra;
    private final int cBlocks;

    private VdiDiskImageReader(RandomAccessFile raf, long fileLen, long virtualSizeBytes, long offBlocks, long offData,
        int cbBlock, int cbBlockExtra, int cBlocks) {
        this.raf = raf;
        this.fileLen = fileLen;
        this.virtualSizeBytes = virtualSizeBytes;
        this.offBlocks = offBlocks;
        this.offData = offData;
        this.cbBlock = cbBlock;
        this.cbBlockExtra = cbBlockExtra;
        this.cBlocks = cBlocks;
    }

    public static boolean hasMagic(byte[] prefix, int len) {
        return len >= 0x44 && VirtualDiskIO.readS32LE(prefix, 0x40) == SIGNATURE;
    }

    public static DiskImageProbeResult probe(File file) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            ParsedVdi hdr = parseHeader(raf, raf.length());
            return DiskImageProbeResult.ok(DiskImageFormat.VDI, hdr.virtualSizeBytes, true);
        } catch (IOException e) {
            return DiskImageProbeResult.invalid(DiskImageFormat.VDI, e.getMessage());
        } finally {
            if (raf != null) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    public static VdiDiskImageReader open(File file) throws IOException {
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        boolean ok = false;
        try {
            long fileLen = raf.length();
            ParsedVdi hdr = parseHeader(raf, fileLen);
            ok = true;
            return new VdiDiskImageReader(
                raf,
                fileLen,
                hdr.virtualSizeBytes,
                hdr.offBlocks,
                hdr.offData,
                hdr.cbBlock,
                hdr.cbBlockExtra,
                hdr.cBlocks);
        } finally {
            if (!ok) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static final class ParsedVdi {

        final long virtualSizeBytes;
        final long offBlocks;
        final long offData;
        final int cbBlock;
        final int cbBlockExtra;
        final int cBlocks;

        ParsedVdi(long virtualSizeBytes, long offBlocks, long offData, int cbBlock, int cbBlockExtra, int cBlocks) {
            this.virtualSizeBytes = virtualSizeBytes;
            this.offBlocks = offBlocks;
            this.offData = offData;
            this.cbBlock = cbBlock;
            this.cbBlockExtra = cbBlockExtra;
            this.cBlocks = cBlocks;
        }
    }

    private static ParsedVdi parseHeader(RandomAccessFile raf, long fileLen) throws IOException {
        if (fileLen < MIN_HEADER_FILE_BYTES) {
            throw new IOException("Truncated VDI header");
        }
        byte[] hdr = new byte[MIN_HEADER_FILE_BYTES];
        VirtualDiskIO.readFullyAt(raf, fileLen, 0L, hdr, 0, MIN_HEADER_FILE_BYTES);

        if (VirtualDiskIO.readS32LE(hdr, 0x40) != SIGNATURE) {
            throw new IOException("Invalid VDI signature");
        }
        int version = VirtualDiskIO.readS32LE(hdr, 0x44);
        if (version != VERSION_1_1) {
            throw new IOException("Unsupported VDI version: 0x" + Integer.toHexString(version));
        }
        long cbHeader = VirtualDiskIO.readU32LE(hdr, 0x48);
        if (cbHeader < 0x180L) {
            throw new IOException("Truncated VDI header size: " + cbHeader);
        }
        int imageType = VirtualDiskIO.readS32LE(hdr, 0x4C);
        if (imageType == IMAGE_TYPE_UNDO || imageType == IMAGE_TYPE_DIFF) {
            throw new IOException("VDI Undo/Differencing images (imageType=" + imageType + ") are rejected");
        }
        if (imageType != IMAGE_TYPE_DYNAMIC && imageType != IMAGE_TYPE_FIXED) {
            throw new IOException("Unsupported VDI imageType: " + imageType);
        }
        // Check uuidLinkage / parent UUID (offset 0x1A8, 16 bytes) and uuidParentModify (offset 0x1B8, 16 bytes)
        if (!VirtualDiskIO.isAllZeroRegion(hdr, 0x1A8, 16) || !VirtualDiskIO.isAllZeroRegion(hdr, 0x1B8, 16)) {
            throw new IOException("VDI image with non-zero parent/linkage UUID is rejected for security");
        }

        long offBlocks = VirtualDiskIO.readU32LE(hdr, 0x154);
        long offData = VirtualDiskIO.readU32LE(hdr, 0x158);
        long cbDisk = VirtualDiskIO.readS64LE(hdr, 0x170);
        VirtualDiskIO.validateVirtualSize(cbDisk, "VDI");

        long cbBlockLong = VirtualDiskIO.readU32LE(hdr, 0x178);
        if (cbBlockLong < MIN_BLOCK_SIZE || cbBlockLong > MAX_BLOCK_SIZE || !VirtualDiskIO.isPowerOfTwo(cbBlockLong)) {
            throw new IOException("Invalid VDI cbBlock: " + cbBlockLong);
        }
        long cbBlockExtraLong = VirtualDiskIO.readU32LE(hdr, 0x17C);
        if (cbBlockExtraLong > MAX_BLOCK_EXTRA) {
            throw new IOException("VDI cbBlockExtra exceeds 64 KiB limit: " + cbBlockExtraLong);
        }
        long cBlocksLong = VirtualDiskIO.readU32LE(hdr, 0x180);
        if (cBlocksLong <= 0L || cBlocksLong > MAX_BLOCKS) {
            throw new IOException("VDI cBlocks out of safety bounds: " + cBlocksLong);
        }
        long blockMapBytes = cBlocksLong * 4L;
        if (offBlocks < 0x190L || offBlocks > fileLen - blockMapBytes) {
            throw new IOException("VDI block map out of file bounds: offset=" + offBlocks);
        }
        if (offData < offBlocks + blockMapBytes || offData > fileLen) {
            throw new IOException("VDI data offset out of file bounds: offset=" + offData);
        }
        return new ParsedVdi(
            cbDisk,
            offBlocks,
            offData,
            (int) cbBlockLong,
            (int) cbBlockExtraLong,
            (int) cBlocksLong);
    }

    @Override
    public DiskImageFormat getFormat() {
        return DiskImageFormat.VDI;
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

        byte[] blockMap = new byte[cBlocks * 4];
        VirtualDiskIO.readFullyAt(raf, fileLen, offBlocks, blockMap, 0, blockMap.length);

        byte[] scratch = new byte[VirtualDiskIO.CHUNK_SIZE];
        long blockStride = (long) cbBlock + (long) cbBlockExtra;
        long writtenBytes = 0L;

        for (int b = 0; b < cBlocks; b++) {
            VirtualDiskIO.checkCancelAndPause(cancelFlag, pauseCheck);
            long blockVirt = (long) b * (long) cbBlock;
            if (blockVirt >= virtualSizeBytes) {
                break;
            }
            long validLen = Math.min((long) cbBlock, virtualSizeBytes - blockVirt);
            int entry = VirtualDiskIO.readS32LE(blockMap, b * 4);
            if (entry == BLOCK_FREE || entry == BLOCK_ZERO) {
                if (cb != null) {
                    cb.onProgress(blockVirt + validLen, virtualSizeBytes, writtenBytes);
                }
                continue;
            }
            long physIdx = entry & 0xFFFFFFFFL;
            long physOff = offData + physIdx * blockStride + (long) cbBlockExtra;
            if (physOff < offData || physOff > fileLen - (long) cbBlock) {
                throw new IOException("VDI block " + b + " physical offset out of bounds: " + physOff);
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
