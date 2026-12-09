package com.ocriscv.platform;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

/**
 * Crash-safe, portable, two-level chunked sparse virtual disk backend ({@code .svhd}) implementing
 * {@link VirtioBlockDevice.BlockBackend}.
 *
 * <p>
 * Disk address space is divided into 64 KiB data chunks indexed by a compact two-level L1 -&gt; L2
 * table (512 entries / 4 KiB per L2 page, covering 32 MiB per L1 entry). Unallocated chunks read as
 * zeros without consuming host storage; chunks are allocated on host disk only on the first non-zero
 * write, and chunks overwritten with all zeros are reclaimed. This allows GPT-partitioned 4 GiB+
 * virtual hard drives (which write a Backup GPT header at the very end of the disk) to occupy less
 * than 256 KiB on host filesystems across Linux, Windows NTFS, and macOS.
 */
public final class SparseDiskBlockBackend implements VirtioBlockDevice.BlockBackend {

    public static final byte[] MAGIC = "OCSVHD1\0".getBytes(StandardCharsets.US_ASCII);
    public static final int FORMAT_VERSION = 1;
    public static final int DEFAULT_CHUNK_SIZE = 64 * 1024; // 64 KiB
    public static final int L2_ENTRIES = 512; // 4 KiB per L2 table (covers 32 MiB per L1 entry)
    public static final int HEADER_SIZE = 64;
    private static final int PAGE_ALIGN = 4096;

    /** Maximum logical disk capacity supported (64 GiB) to bound L1 metadata safely. */
    public static final long MAX_CAPACITY_BYTES = 64L * 1024L * 1024L * 1024L;

    private final File file;
    private final RandomAccessFile raf;
    private final boolean readOnly;
    private final int chunkSize;
    private final long capacityBytes;
    private final long totalChunks;
    private final int l1Entries;
    private final long l1TableOffset;
    private final long dataRegionOffset;

    private final long[] l1Table;
    private final long[][] l2Tables;
    private final Deque<Long> freeChunkOffsets = new ArrayDeque<Long>();
    private final byte[] scratchChunk;

    private long fileEndOffset;
    private long allocatedChunkCount;
    private boolean closed;

    /**
     * Opens an existing {@code .svhd} sparse disk image or creates and initializes a new one with
     * the specified 64-bit logical capacity.
     *
     * @param file          backing host file (parent directories are created automatically when writable)
     * @param capacityBytes logical capacity in bytes when creating a new image (must be positive and &lt;= 64 GiB)
     * @param readOnly      whether writes are rejected
     */
    public SparseDiskBlockBackend(File file, long capacityBytes, boolean readOnly) throws IOException {
        if (file == null) {
            throw new IllegalArgumentException("file must not be null");
        }
        this.file = file;
        this.readOnly = readOnly;

        if (!readOnly) {
            File parent = file.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs() && !parent.isDirectory()) {
                throw new IOException("Failed to create parent directory for sparse disk: " + parent);
            }
        }

        boolean needsInit = !file.exists() || file.length() == 0L;
        if (needsInit && readOnly) {
            throw new IOException("Cannot create new sparse disk in read-only mode: " + file);
        }

        RandomAccessFile opened = new RandomAccessFile(file, readOnly ? "r" : "rw");
        boolean success = false;
        try {
            if (needsInit) {
                validateCapacity(capacityBytes);
                this.chunkSize = DEFAULT_CHUNK_SIZE;
                this.capacityBytes = capacityBytes;
                this.totalChunks = (capacityBytes + (long) chunkSize - 1L) / (long) chunkSize;
                this.l1Entries = (int) ((totalChunks + (long) L2_ENTRIES - 1L) / (long) L2_ENTRIES);
                this.l1TableOffset = HEADER_SIZE;
                this.dataRegionOffset = alignUp(l1TableOffset + (long) l1Entries * 8L, PAGE_ALIGN);
                this.l1Table = new long[l1Entries];
                this.l2Tables = new long[l1Entries][];
                this.scratchChunk = new byte[chunkSize];
                this.fileEndOffset = dataRegionOffset;
                this.allocatedChunkCount = 0L;

                byte[] header = new byte[HEADER_SIZE];
                System.arraycopy(MAGIC, 0, header, 0, MAGIC.length);
                putU32LE(header, 8, FORMAT_VERSION);
                putU32LE(header, 12, chunkSize);
                putU64LE(header, 16, capacityBytes);
                putU32LE(header, 24, l1Entries);
                putU32LE(header, 28, L2_ENTRIES);
                putU64LE(header, 32, l1TableOffset);
                putU64LE(header, 40, dataRegionOffset);

                opened.setLength(dataRegionOffset);
                opened.seek(0L);
                opened.write(header);
                // Ensure L1 region is explicitly zeroed.
                int l1Bytes = l1Entries * 8;
                if (l1Bytes > 0) {
                    opened.seek(l1TableOffset);
                    opened.write(new byte[l1Bytes]);
                }
            } else {
                if (opened.length() < HEADER_SIZE) {
                    throw new IOException("Truncated sparse disk header: " + file);
                }
                byte[] header = new byte[HEADER_SIZE];
                opened.seek(0L);
                opened.readFully(header);
                for (int i = 0; i < MAGIC.length; i++) {
                    if (header[i] != MAGIC[i]) {
                        throw new IOException("Invalid sparse disk magic in " + file);
                    }
                }
                int version = readU32LE(header, 8);
                if (version != FORMAT_VERSION) {
                    throw new IOException("Unsupported sparse disk format version: " + version);
                }
                int storedChunkSize = readU32LE(header, 12);
                if (storedChunkSize < VirtioBlockDevice.SECTOR_SIZE || storedChunkSize > 1024 * 1024
                    || (storedChunkSize & (storedChunkSize - 1)) != 0) {
                    throw new IOException("Invalid sparse disk chunk size: " + storedChunkSize);
                }
                long storedCapacity = readU64LE(header, 16);
                validateCapacity(storedCapacity);
                int storedL1Entries = readU32LE(header, 24);
                int storedL2Entries = readU32LE(header, 28);
                if (storedL2Entries != L2_ENTRIES) {
                    throw new IOException("Unsupported sparse disk L2 size: " + storedL2Entries);
                }
                long storedL1Offset = readU64LE(header, 32);
                long storedDataOffset = readU64LE(header, 40);

                long expectedChunks = (storedCapacity + (long) storedChunkSize - 1L) / (long) storedChunkSize;
                int expectedL1 = (int) ((expectedChunks + (long) L2_ENTRIES - 1L) / (long) L2_ENTRIES);
                if (storedL1Entries != expectedL1 || storedL1Offset < HEADER_SIZE
                    || storedDataOffset < storedL1Offset + (long) storedL1Entries * 8L) {
                    throw new IOException("Corrupt sparse disk geometry in " + file);
                }
                if (opened.length() < storedDataOffset) {
                    throw new IOException("Truncated sparse disk L1 table in " + file);
                }

                this.chunkSize = storedChunkSize;
                this.capacityBytes = storedCapacity;
                this.totalChunks = expectedChunks;
                this.l1Entries = storedL1Entries;
                this.l1TableOffset = storedL1Offset;
                this.dataRegionOffset = storedDataOffset;
                this.l1Table = new long[l1Entries];
                this.l2Tables = new long[l1Entries][];
                this.scratchChunk = new byte[chunkSize];

                byte[] l1Buf = new byte[l1Entries * 8];
                opened.seek(l1TableOffset);
                opened.readFully(l1Buf);

                long maxEnd = Math.max(storedDataOffset, opened.length());
                long allocCount = 0L;
                byte[] l2Buf = new byte[L2_ENTRIES * 8];
                for (int i = 0; i < l1Entries; i++) {
                    long l2Off = readU64LE(l1Buf, i * 8);
                    l1Table[i] = l2Off;
                    if (l2Off == 0L) {
                        continue;
                    }
                    if (l2Off < storedDataOffset || l2Off + (long) l2Buf.length > opened.length()) {
                        throw new IOException("Corrupt L1 entry " + i + " offset=" + l2Off + " in " + file);
                    }
                    opened.seek(l2Off);
                    opened.readFully(l2Buf);
                    long[] l2 = new long[L2_ENTRIES];
                    for (int j = 0; j < L2_ENTRIES; j++) {
                        long chunkOff = readU64LE(l2Buf, j * 8);
                        if (chunkOff != 0L) {
                            if (chunkOff < storedDataOffset || chunkOff + (long) chunkSize > opened.length()) {
                                throw new IOException(
                                    "Corrupt L2 entry [" + i + "," + j + "] offset=" + chunkOff + " in " + file);
                            }
                            l2[j] = chunkOff;
                            allocCount++;
                            if (chunkOff + (long) chunkSize > maxEnd) {
                                maxEnd = chunkOff + (long) chunkSize;
                            }
                        }
                    }
                    l2Tables[i] = l2;
                }
                this.fileEndOffset = alignUp(maxEnd, PAGE_ALIGN);
                this.allocatedChunkCount = allocCount;
            }
            this.raf = opened;
            success = true;
        } finally {
            if (!success) {
                try {
                    opened.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static void validateCapacity(long capacityBytes) {
        if (capacityBytes <= 0L || capacityBytes > MAX_CAPACITY_BYTES) {
            throw new IllegalArgumentException(
                "Sparse disk capacity out of range (1.." + MAX_CAPACITY_BYTES + "): " + capacityBytes);
        }
    }

    public File getFile() {
        return file;
    }

    public int getChunkSizeBytes() {
        return chunkSize;
    }

    public synchronized long getAllocatedChunkCount() {
        return allocatedChunkCount;
    }

    @Override
    public long getSizeBytes() {
        return capacityBytes;
    }

    @Override
    public boolean isReadOnly() {
        return readOnly;
    }

    @Override
    public synchronized void read(long offset, byte[] dst, int dstOff, int len) throws IOException {
        ensureOpen();
        if (dst == null || dstOff < 0 || len < 0 || dstOff > dst.length - len) {
            throw new IOException("Invalid destination buffer bounds");
        }
        if (offset < 0L || offset > capacityBytes || (long) len > capacityBytes - offset) {
            throw new IOException(
                "Block read out of range: offset=" + offset + " len=" + len + " size=" + capacityBytes);
        }
        if (len == 0) {
            return;
        }

        int remaining = len;
        int curDst = dstOff;
        long curOff = offset;

        while (remaining > 0) {
            long chunkIdx = curOff / (long) chunkSize;
            int inChunkOff = (int) (curOff % (long) chunkSize);
            int step = Math.min(remaining, chunkSize - inChunkOff);

            long physOff = lookupChunkOffset(chunkIdx);
            if (physOff == 0L) {
                Arrays.fill(dst, curDst, curDst + step, (byte) 0);
            } else {
                raf.seek(physOff + (long) inChunkOff);
                raf.readFully(dst, curDst, step);
            }

            curOff += (long) step;
            curDst += step;
            remaining -= step;
        }
    }

    @Override
    public synchronized void write(long offset, byte[] src, int srcOff, int len) throws IOException {
        ensureOpen();
        if (readOnly) {
            throw new IOException("Block backend is read-only");
        }
        if (src == null || srcOff < 0 || len < 0 || srcOff > src.length - len) {
            throw new IOException("Invalid source buffer bounds");
        }
        if (offset < 0L || offset > capacityBytes || (long) len > capacityBytes - offset) {
            throw new IOException(
                "Block write out of range: offset=" + offset + " len=" + len + " size=" + capacityBytes);
        }
        if (len == 0) {
            return;
        }

        int remaining = len;
        int curSrc = srcOff;
        long curOff = offset;

        while (remaining > 0) {
            long chunkIdx = curOff / (long) chunkSize;
            int inChunkOff = (int) (curOff % (long) chunkSize);
            int step = Math.min(remaining, chunkSize - inChunkOff);

            int l1Idx = (int) (chunkIdx / (long) L2_ENTRIES);
            int l2Idx = (int) (chunkIdx % (long) L2_ENTRIES);
            long[] l2 = l2Tables[l1Idx];
            long physOff = (l2 != null) ? l2[l2Idx] : 0L;
            boolean writeAllZero = isAllZero(src, curSrc, step);

            if (physOff == 0L) {
                // Unallocated chunk: writing zeros is a pure no-op!
                if (!writeAllZero) {
                    allocateAndWriteChunk(l1Idx, l2Idx, inChunkOff, src, curSrc, step);
                }
            } else if (writeAllZero && inChunkOff == 0 && step == chunkSize) {
                // Full-chunk overwrite with zeros: immediately reclaim chunk.
                deallocateChunk(l1Idx, l2Idx, physOff);
            } else {
                raf.seek(physOff + (long) inChunkOff);
                raf.write(src, curSrc, step);
                if (writeAllZero) {
                    // Check if the entire chunk is now all zeros; if so, reclaim it.
                    raf.seek(physOff);
                    raf.readFully(scratchChunk, 0, chunkSize);
                    if (isAllZero(scratchChunk, 0, chunkSize)) {
                        deallocateChunk(l1Idx, l2Idx, physOff);
                    }
                }
            }

            curOff += (long) step;
            curSrc += step;
            remaining -= step;
        }
    }

    @Override
    public synchronized void flush() throws IOException {
        ensureOpen();
        if (!readOnly) {
            raf.getFD()
                .sync();
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (!readOnly) {
                raf.getFD()
                    .sync();
            }
        } finally {
            raf.close();
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("Sparse disk backend is closed: " + file);
        }
    }

    private long lookupChunkOffset(long chunkIdx) {
        int l1Idx = (int) (chunkIdx / (long) L2_ENTRIES);
        int l2Idx = (int) (chunkIdx % (long) L2_ENTRIES);
        long[] l2 = l2Tables[l1Idx];
        return (l2 != null) ? l2[l2Idx] : 0L;
    }

    private void allocateAndWriteChunk(int l1Idx, int l2Idx, int inChunkOff, byte[] src, int srcOff, int step)
        throws IOException {
        // Reserve offsets without advancing fileEndOffset until writes succeed.
        // When allocating a new L2 page alongside a new data chunk, place L2 before the data chunk
        // so that freeing the tail data chunk can immediately truncate trailing file space, while
        // still writing data -> L2 -> L1 in strict crash-safe order.
        long l2PhysOff = l1Table[l1Idx];
        long[] l2 = l2Tables[l1Idx];
        boolean needNewL2 = (l2PhysOff == 0L || l2 == null);
        int l2ByteSize = L2_ENTRIES * 8;

        long cursor = alignUp(fileEndOffset, PAGE_ALIGN);
        if (needNewL2) {
            l2PhysOff = cursor;
            cursor = alignUp(cursor + (long) l2ByteSize, PAGE_ALIGN);
        }

        boolean reusedFree = !freeChunkOffsets.isEmpty();
        long chunkPhysOff;
        if (reusedFree) {
            chunkPhysOff = freeChunkOffsets.peekFirst()
                .longValue();
        } else {
            chunkPhysOff = cursor;
            cursor = chunkPhysOff + (long) chunkSize;
        }

        // 1. Write full data chunk BEFORE publishing any L2/L1 metadata pointer.
        if (inChunkOff == 0 && step == chunkSize) {
            raf.seek(chunkPhysOff);
            raf.write(src, srcOff, chunkSize);
        } else {
            Arrays.fill(scratchChunk, (byte) 0);
            System.arraycopy(src, srcOff, scratchChunk, inChunkOff, step);
            raf.seek(chunkPhysOff);
            raf.write(scratchChunk, 0, chunkSize);
        }

        // 2. Write L2 (and L1 if new) pointing to the already-written data chunk.
        if (needNewL2) {
            byte[] l2Bytes = new byte[l2ByteSize];
            putU64LE(l2Bytes, l2Idx * 8, chunkPhysOff);
            raf.seek(l2PhysOff);
            raf.write(l2Bytes);

            writeU64At(l1TableOffset + (long) l1Idx * 8L, l2PhysOff);
            l1Table[l1Idx] = l2PhysOff;
            l2 = new long[L2_ENTRIES];
            l2[l2Idx] = chunkPhysOff;
            l2Tables[l1Idx] = l2;
        } else {
            writeU64At(l2PhysOff + (long) l2Idx * 8L, chunkPhysOff);
            l2[l2Idx] = chunkPhysOff;
        }

        if (reusedFree) {
            freeChunkOffsets.removeFirst();
        }
        if (cursor > fileEndOffset) {
            fileEndOffset = cursor;
        }
        allocatedChunkCount++;
    }

    private void deallocateChunk(int l1Idx, int l2Idx, long physOff) throws IOException {
        long l2PhysOff = l1Table[l1Idx];
        long[] l2 = l2Tables[l1Idx];
        if (l2 == null || l2PhysOff == 0L || l2[l2Idx] == 0L) {
            return;
        }

        // Unlink pointer first for crash safety.
        writeU64At(l2PhysOff + (long) l2Idx * 8L, 0L);
        l2[l2Idx] = 0L;
        if (allocatedChunkCount > 0L) {
            allocatedChunkCount--;
        }

        freeChunkOffsets.addLast(Long.valueOf(physOff));
        trimTrailingFreeChunks();
    }

    private void trimTrailingFreeChunks() throws IOException {
        boolean shrank = true;
        while (shrank && !freeChunkOffsets.isEmpty()) {
            shrank = false;
            Long tailMatch = null;
            for (Long off : freeChunkOffsets) {
                if (off.longValue() + (long) chunkSize == fileEndOffset) {
                    tailMatch = off;
                    break;
                }
            }
            if (tailMatch != null) {
                freeChunkOffsets.remove(tailMatch);
                fileEndOffset = tailMatch.longValue();
                if (raf.length() > fileEndOffset) {
                    raf.setLength(fileEndOffset);
                }
                shrank = true;
            }
        }
    }

    private void writeU64At(long fileOffset, long value) throws IOException {
        byte[] buf = new byte[8];
        putU64LE(buf, 0, value);
        raf.seek(fileOffset);
        raf.write(buf);
    }

    private static boolean isAllZero(byte[] buf, int off, int len) {
        int end = off + len;
        for (int i = off; i < end; i++) {
            if (buf[i] != 0) {
                return false;
            }
        }
        return true;
    }

    private static long alignUp(long value, long alignment) {
        return (value + alignment - 1L) & ~(alignment - 1L);
    }

    private static int readU32LE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16)
            | ((buf[off + 3] & 0xFF) << 24);
    }

    private static long readU64LE(byte[] buf, int off) {
        long lo = readU32LE(buf, off) & 0xFFFF_FFFFL;
        long hi = readU32LE(buf, off + 4) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    private static void putU32LE(byte[] buf, int off, int v) {
        buf[off] = (byte) (v & 0xFF);
        buf[off + 1] = (byte) ((v >>> 8) & 0xFF);
        buf[off + 2] = (byte) ((v >>> 16) & 0xFF);
        buf[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putU64LE(byte[] buf, int off, long v) {
        putU32LE(buf, off, (int) v);
        putU32LE(buf, off + 4, (int) (v >>> 32));
    }
}
