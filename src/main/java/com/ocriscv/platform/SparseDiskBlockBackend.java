package com.ocriscv.platform;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.ocriscv.OcRiscVConfig;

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
 *
 * <p>
 * Performance &amp; durability design:
 * <ul>
 * <li>Bounded 16 MiB (256 x 64 KiB) LRU chunk cache with incremental per-chunk non-zero byte
 * tracking eliminates both hot ext4 metadata syscalls and 64 KiB read-backs on partial zero
 * writes.</li>
 * <li>Clean {@link #flush()} calls are an O(1) no-op.</li>
 * <li>In {@code COALESCED} mode (default), guest {@code VIRTIO_BLK_T_FLUSH} writes dirty chunks to
 * the OS page cache and schedules a coalesced background {@code FD.sync()} (at most once per ~250
 * ms on a shared daemon thread without blocking guest reads/writes), while {@link #flushSync()},
 * {@link #close()}, world {@code save()}, and guest shutdown/reboot always perform a synchronous
 * {@code FD.sync()}.</li>
 * <li>In {@code STRICT} mode, {@link #flush()} performs an immediate synchronous
 * {@code FD.sync()}.</li>
 * </ul>
 */
public final class SparseDiskBlockBackend implements VirtioBlockDevice.BlockBackend {

    public static final byte[] MAGIC = "OCSVHD1\0".getBytes(StandardCharsets.US_ASCII);
    public static final int FORMAT_VERSION = 1;
    public static final int DEFAULT_CHUNK_SIZE = 64 * 1024; // 64 KiB
    public static final int L2_ENTRIES = 512; // 4 KiB per L2 table (covers 32 MiB per L1 entry)
    public static final int HEADER_SIZE = 64;
    private static final int PAGE_ALIGN = 4096;

    /** Default bounded LRU chunk cache size: 256 x 64 KiB = 16 MiB per disk. */
    public static final int DEFAULT_CACHE_MAX_CHUNKS = 256;

    /** Coalescing window for background {@code FD.sync()} calls in {@code COALESCED} mode. */
    public static final long COALESCED_SYNC_INTERVAL_MS = 250L;

    /** Maximum logical disk capacity supported (256 GiB) to bound L1 metadata safely (supports 3x64 GiB RAIDs). */
    public static final long MAX_CAPACITY_BYTES = 256L * 1024L * 1024L * 1024L;

    /** Per-thread cumulative nanoseconds spent inside synchronous {@code FD.sync()} calls (for MIPS telemetry). */
    private static final ThreadLocal<long[]> THREAD_SYNC_NANOS = new ThreadLocal<long[]>() {

        @Override
        protected long[] initialValue() {
            return new long[1];
        }
    };

    /** Returns cumulative nanoseconds spent by the current thread in synchronous {@code FD.sync()} calls. */
    public static long getThreadDiskSyncNanos() {
        return THREAD_SYNC_NANOS.get()[0];
    }

    /** Flushes all pending coalesced background syncs and async closes synchronously (e.g., on server stop). */
    public static void flushAllCoalescedSyncs() {
        CoalescedSyncScheduler.flushAllNow();
        awaitAllPendingAsyncCloses();
    }

    private static final Object PENDING_CLOSE_LOCK = new Object();
    private static final Map<String, PendingAsyncClose> PENDING_ASYNC_CLOSES = new HashMap<String, PendingAsyncClose>();

    private static final class PendingAsyncClose {

        final String fileKey;
        final SparseDiskBlockBackend backend;
        boolean completed;

        PendingAsyncClose(String fileKey, SparseDiskBlockBackend backend) {
            this.fileKey = fileKey;
            this.backend = backend;
        }
    }

    private static String canonicalFileKey(File file) {
        if (file == null) {
            return "";
        }
        try {
            return file.getCanonicalFile()
                .getPath();
        } catch (IOException e) {
            return file.getAbsoluteFile()
                .getPath();
        }
    }

    /**
     * Waits for (and cooperatively completes) any in-flight asynchronous close on {@code file} so
     * immediately reopening the same {@code .svhd} image on rapid power-off -&gt; power-on reboot
     * is 100% race-free and never hits Windows NTFS file-lock conflicts.
     */
    public static void awaitPendingAsyncClose(File file) {
        if (file == null) {
            return;
        }
        String key = canonicalFileKey(file);
        PendingAsyncClose entry;
        synchronized (PENDING_CLOSE_LOCK) {
            entry = PENDING_ASYNC_CLOSES.get(key);
        }
        if (entry == null) {
            return;
        }
        entry.backend.finishAsyncClose(entry);
        synchronized (PENDING_CLOSE_LOCK) {
            while (!entry.completed) {
                try {
                    PENDING_CLOSE_LOCK.wait(5L);
                } catch (InterruptedException e) {
                    Thread.currentThread()
                        .interrupt();
                    break;
                }
            }
        }
    }

    /** Waits for and synchronously completes all currently pending async closes. */
    public static void awaitAllPendingAsyncCloses() {
        List<PendingAsyncClose> snapshot;
        synchronized (PENDING_CLOSE_LOCK) {
            if (PENDING_ASYNC_CLOSES.isEmpty()) {
                return;
            }
            snapshot = new ArrayList<PendingAsyncClose>(PENDING_ASYNC_CLOSES.values());
        }
        for (int i = 0; i < snapshot.size(); i++) {
            PendingAsyncClose entry = snapshot.get(i);
            entry.backend.finishAsyncClose(entry);
            synchronized (PENDING_CLOSE_LOCK) {
                while (!entry.completed) {
                    try {
                        PENDING_CLOSE_LOCK.wait(5L);
                    } catch (InterruptedException e) {
                        Thread.currentThread()
                            .interrupt();
                        break;
                    }
                }
            }
        }
    }

    private static void completePendingAsyncClose(PendingAsyncClose entry) {
        if (entry == null) {
            return;
        }
        synchronized (PENDING_CLOSE_LOCK) {
            entry.completed = true;
            if (PENDING_ASYNC_CLOSES.get(entry.fileKey) == entry) {
                PENDING_ASYNC_CLOSES.remove(entry.fileKey);
            }
            PENDING_CLOSE_LOCK.notifyAll();
        }
    }

    private static final class CachedChunk {

        final long chunkIdx;
        final int l1Idx;
        final int l2Idx;
        final long physOff;
        final byte[] data;
        int nonZeroCount;
        boolean dirty;

        CachedChunk(long chunkIdx, int l1Idx, int l2Idx, long physOff, byte[] data, int nonZeroCount, boolean dirty) {
            this.chunkIdx = chunkIdx;
            this.l1Idx = l1Idx;
            this.l2Idx = l2Idx;
            this.physOff = physOff;
            this.data = data;
            this.nonZeroCount = nonZeroCount;
            this.dirty = dirty;
        }
    }

    /**
     * Single shared daemon flusher thread coalescing background {@code FD.sync()} calls across all
     * open {@link SparseDiskBlockBackend} instances in {@code COALESCED} mode.
     */
    private static final class CoalescedSyncScheduler {

        private static final Object LOCK = new Object();
        private static final Set<SparseDiskBlockBackend> PENDING = Collections
            .newSetFromMap(new IdentityHashMap<SparseDiskBlockBackend, Boolean>());
        private static final Deque<PendingAsyncClose> PENDING_CLOSES = new ArrayDeque<PendingAsyncClose>();
        private static Thread workerThread;

        private CoalescedSyncScheduler() {}

        static void schedule(SparseDiskBlockBackend backend) {
            synchronized (LOCK) {
                PENDING.add(backend);
                ensureWorkerStartedLocked();
                LOCK.notifyAll();
            }
        }

        static void scheduleAsyncClose(PendingAsyncClose closeEntry) {
            synchronized (LOCK) {
                PENDING.remove(closeEntry.backend);
                PENDING_CLOSES.addLast(closeEntry);
                ensureWorkerStartedLocked();
                LOCK.notifyAll();
            }
        }

        static void cancel(SparseDiskBlockBackend backend) {
            synchronized (LOCK) {
                PENDING.remove(backend);
            }
        }

        static void flushAllNow() {
            List<PendingAsyncClose> closeSnapshot = null;
            List<SparseDiskBlockBackend> syncSnapshot = null;
            synchronized (LOCK) {
                if (!PENDING_CLOSES.isEmpty()) {
                    closeSnapshot = new ArrayList<PendingAsyncClose>(PENDING_CLOSES);
                    PENDING_CLOSES.clear();
                }
                if (!PENDING.isEmpty()) {
                    syncSnapshot = new ArrayList<SparseDiskBlockBackend>(PENDING);
                    PENDING.clear();
                }
            }
            if (closeSnapshot != null) {
                for (int i = 0; i < closeSnapshot.size(); i++) {
                    PendingAsyncClose entry = closeSnapshot.get(i);
                    entry.backend.finishAsyncClose(entry);
                }
            }
            if (syncSnapshot != null) {
                for (int i = 0; i < syncSnapshot.size(); i++) {
                    syncSnapshot.get(i)
                        .performScheduledCoalescedSync();
                }
            }
        }

        private static void ensureWorkerStartedLocked() {
            if (workerThread != null && workerThread.isAlive()) {
                return;
            }
            Thread t = new Thread(new Runnable() {

                @Override
                public void run() {
                    runLoop();
                }
            }, "ocriscv-disk-flusher");
            t.setDaemon(true);
            t.start();
            workerThread = t;
        }

        private static void runLoop() {
            while (true) {
                List<PendingAsyncClose> closeBatch = null;
                List<SparseDiskBlockBackend> syncBatch = null;
                synchronized (LOCK) {
                    while (PENDING.isEmpty() && PENDING_CLOSES.isEmpty()) {
                        try {
                            LOCK.wait();
                        } catch (InterruptedException ignored) {}
                    }
                    if (!PENDING_CLOSES.isEmpty()) {
                        closeBatch = new ArrayList<PendingAsyncClose>(PENDING_CLOSES);
                        PENDING_CLOSES.clear();
                    } else {
                        // Coalesce burst flushes within COALESCED_SYNC_INTERVAL_MS into a single FD.sync(),
                        // waking immediately if an async close arrives!
                        long deadline = System.currentTimeMillis() + COALESCED_SYNC_INTERVAL_MS;
                        while (!PENDING.isEmpty() && PENDING_CLOSES.isEmpty()) {
                            long remaining = deadline - System.currentTimeMillis();
                            if (remaining <= 0L) {
                                break;
                            }
                            try {
                                LOCK.wait(remaining);
                            } catch (InterruptedException ignored) {}
                        }
                        if (!PENDING_CLOSES.isEmpty()) {
                            closeBatch = new ArrayList<PendingAsyncClose>(PENDING_CLOSES);
                            PENDING_CLOSES.clear();
                        }
                        if (!PENDING.isEmpty()) {
                            syncBatch = new ArrayList<SparseDiskBlockBackend>(PENDING);
                            PENDING.clear();
                        }
                    }
                }
                if (closeBatch != null) {
                    for (int i = 0; i < closeBatch.size(); i++) {
                        PendingAsyncClose entry = closeBatch.get(i);
                        entry.backend.finishAsyncClose(entry);
                    }
                }
                if (syncBatch != null) {
                    for (int i = 0; i < syncBatch.size(); i++) {
                        syncBatch.get(i)
                            .performScheduledCoalescedSync();
                    }
                }
            }
        }
    }

    private final File file;
    private final RandomAccessFile raf;
    private final boolean readOnly;
    private final int chunkSize;
    private final long capacityBytes;
    private final long totalChunks;
    private final int l1Entries;
    private final long l1TableOffset;
    private final long dataRegionOffset;
    private final int maxCacheChunks;

    /**
     * Lock ordering invariant: ALWAYS acquire {@link #fdSyncLock} BEFORE {@code this}, NEVER
     * {@code this} before {@link #fdSyncLock}. This allows background {@code FD.sync()} calls to
     * run without blocking guest {@link #read}/{@link #write} while preventing {@link #close()}
     * from racing an in-flight {@code FD.sync()}.
     */
    private final Object fdSyncLock = new Object();

    private final long[] l1Table;
    private final long[][] l2Tables;
    private final Deque<Long> freeChunkOffsets = new ArrayDeque<Long>();
    private final LinkedHashMap<Long, CachedChunk> chunkCache;

    private long fileEndOffset;
    private long allocatedChunkCount;
    private boolean dirty;
    private long writeGeneration;
    private long syncedGeneration;
    private long syncCount;
    private long cacheHitCount;
    private long cacheMissCount;
    private volatile String flushModeOverride;
    private boolean closed;
    private boolean rafClosed;
    private PendingAsyncClose pendingAsyncClose;

    /**
     * Opens an existing {@code .svhd} sparse disk image or creates and initializes a new one with
     * the specified 64-bit logical capacity and default 16 MiB LRU chunk cache.
     *
     * @param file          backing host file (parent directories are created automatically when writable)
     * @param capacityBytes logical capacity in bytes when creating a new image (must be positive and &lt;= 256 GiB)
     * @param readOnly      whether writes are rejected
     */
    public SparseDiskBlockBackend(File file, long capacityBytes, boolean readOnly) throws IOException {
        this(file, capacityBytes, readOnly, DEFAULT_CACHE_MAX_CHUNKS);
    }

    /**
     * Opens or creates a {@code .svhd} sparse disk image with an explicit LRU chunk cache capacity.
     *
     * @param maxCacheChunks maximum number of 64 KiB chunks retained in the in-memory LRU cache (minimum 1)
     */
    public SparseDiskBlockBackend(File file, long capacityBytes, boolean readOnly, int maxCacheChunks)
        throws IOException {
        if (file == null) {
            throw new IllegalArgumentException("file must not be null");
        }
        // Coordinate with any in-flight background closeAsync() on the same canonical .svhd file.
        awaitPendingAsyncClose(file);
        this.file = file;
        this.readOnly = readOnly;
        this.maxCacheChunks = Math.max(1, maxCacheChunks);
        this.chunkCache = new LinkedHashMap<Long, CachedChunk>(Math.min(64, this.maxCacheChunks + 1), 0.75f, true);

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
                this.dirty = true;
                this.writeGeneration = 1L;
                this.syncedGeneration = 0L;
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
                this.dirty = false;
                this.writeGeneration = 0L;
                this.syncedGeneration = 0L;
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

    public int getMaxCacheChunks() {
        return maxCacheChunks;
    }

    /**
     * Optional per-instance override for flush mode ({@code "COALESCED"}, {@code "STRICT"}, or
     * {@code null} to follow {@link OcRiscVConfig#diskFlushMode}).
     */
    public void setFlushModeOverride(String mode) {
        this.flushModeOverride = (mode == null) ? null : OcRiscVConfig.normalizeDiskFlushMode(mode);
    }

    private boolean isStrictFlushEffective() {
        String override = this.flushModeOverride;
        if (override != null) {
            return OcRiscVConfig.DISK_FLUSH_MODE_STRICT.equalsIgnoreCase(override);
        }
        return OcRiscVConfig.isStrictDiskFlushMode();
    }

    public synchronized long getAllocatedChunkCount() {
        return allocatedChunkCount;
    }

    public synchronized int getCachedChunkCount() {
        return chunkCache.size();
    }

    public synchronized boolean isDirty() {
        return dirty;
    }

    public synchronized long getSyncCount() {
        return syncCount;
    }

    public synchronized long getCacheHitCount() {
        return cacheHitCount;
    }

    public synchronized long getCacheMissCount() {
        return cacheMissCount;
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

            int l1Idx = (int) (chunkIdx / (long) L2_ENTRIES);
            int l2Idx = (int) (chunkIdx % (long) L2_ENTRIES);
            long[] l2 = l2Tables[l1Idx];
            long physOff = (l2 != null) ? l2[l2Idx] : 0L;
            if (physOff == 0L) {
                Arrays.fill(dst, curDst, curDst + step, (byte) 0);
            } else {
                CachedChunk cached = getOrLoadChunkLocked(chunkIdx, l1Idx, l2Idx, physOff);
                System.arraycopy(cached.data, inChunkOff, dst, curDst, step);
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

            if (physOff == 0L) {
                // Unallocated chunk: writing zeros is a pure no-op!
                if (!isAllZero(src, curSrc, step)) {
                    allocateAndWriteChunkLocked(chunkIdx, l1Idx, l2Idx, inChunkOff, src, curSrc, step);
                }
            } else {
                Long key = Long.valueOf(chunkIdx);
                CachedChunk cached = chunkCache.get(key);
                if (cached != null) {
                    cacheHitCount++;
                    boolean modified = applySliceToCachedChunk(cached, inChunkOff, src, curSrc, step);
                    if (cached.nonZeroCount == 0) {
                        chunkCache.remove(key);
                        deallocateChunkLocked(l1Idx, l2Idx, physOff);
                    } else if (modified) {
                        cached.dirty = true;
                        markDirtyLocked();
                    }
                } else {
                    cacheMissCount++;
                    if (inChunkOff == 0 && step == chunkSize) {
                        int nz = countNonZero(src, curSrc, step);
                        if (nz == 0) {
                            // Full-chunk overwrite with zeros: immediately reclaim without reading disk.
                            deallocateChunkLocked(l1Idx, l2Idx, physOff);
                        } else {
                            byte[] data = new byte[chunkSize];
                            System.arraycopy(src, curSrc, data, 0, chunkSize);
                            evictOneIfFullLocked();
                            chunkCache.put(key, new CachedChunk(chunkIdx, l1Idx, l2Idx, physOff, data, nz, true));
                            markDirtyLocked();
                        }
                    } else {
                        // Partial write to an uncached allocated chunk: load into LRU cache, update in-place.
                        CachedChunk loaded = loadChunkFromDiskLocked(chunkIdx, l1Idx, l2Idx, physOff);
                        boolean modified = applySliceToCachedChunk(loaded, inChunkOff, src, curSrc, step);
                        if (loaded.nonZeroCount == 0) {
                            deallocateChunkLocked(l1Idx, l2Idx, physOff);
                        } else {
                            if (modified) {
                                loaded.dirty = true;
                                markDirtyLocked();
                            }
                            evictOneIfFullLocked();
                            chunkCache.put(key, loaded);
                        }
                    }
                }
            }

            curOff += (long) step;
            curSrc += step;
            remaining -= step;
        }
    }

    /**
     * Handles guest {@code VIRTIO_BLK_T_FLUSH} barriers.
     *
     * <p>
     * Clean flushes return immediately in O(1). Dirty flushes always write back cached dirty chunks
     * to the OS page cache; in {@code COALESCED} mode they schedule a coalesced background
     * {@code FD.sync()}, whereas in {@code STRICT} mode they invoke synchronous {@code FD.sync()}.
     */
    @Override
    public void flush() throws IOException {
        if (isStrictFlushEffective()) {
            flushSync();
            return;
        }
        flushAsync();
    }

    /**
     * Non-blocking flush for Minecraft server-thread autosaves: writes dirty cached chunks to the
     * OS page cache and schedules a coalesced background {@code FD.sync()} on the shared daemon
     * flusher thread without ever blocking the calling thread on {@code FD.sync()} (even when
     * {@code diskFlushMode=STRICT}).
     */
    public void flushAsync() throws IOException {
        synchronized (this) {
            ensureOpen();
            if (readOnly || !dirty) {
                return;
            }
            writeBackAllDirtyChunksLocked();
            if (syncedGeneration == writeGeneration) {
                dirty = false;
                return;
            }
            CoalescedSyncScheduler.schedule(this);
        }
    }

    /**
     * Forces all dirty cached chunks to the OS page cache and performs an immediate synchronous
     * {@code FD.sync()} whenever uncommitted writes exist. Used on {@link #close()}, world
     * {@code save()}, guest shutdown/reboot, and {@code STRICT} flush mode.
     */
    public void flushSync() throws IOException {
        synchronized (fdSyncLock) {
            long genToSync;
            synchronized (this) {
                ensureOpen();
                if (readOnly || !dirty) {
                    return;
                }
                writeBackAllDirtyChunksLocked();
                if (syncedGeneration == writeGeneration) {
                    dirty = false;
                    return;
                }
                genToSync = writeGeneration;
            }
            CoalescedSyncScheduler.cancel(this);
            long t0 = System.nanoTime();
            raf.getFD()
                .sync();
            long elapsed = System.nanoTime() - t0;
            if (elapsed > 0L) {
                THREAD_SYNC_NANOS.get()[0] += elapsed;
            }
            synchronized (this) {
                syncCount++;
                if (syncedGeneration < genToSync) {
                    syncedGeneration = genToSync;
                }
                if (syncedGeneration == writeGeneration && !hasDirtyCachedChunksLocked()) {
                    dirty = false;
                }
            }
        }
    }

    private void performScheduledCoalescedSync() {
        synchronized (fdSyncLock) {
            long genToSync;
            synchronized (this) {
                if (closed || readOnly || !dirty) {
                    return;
                }
                try {
                    writeBackAllDirtyChunksLocked();
                } catch (IOException ignored) {
                    return;
                }
                if (syncedGeneration == writeGeneration) {
                    dirty = false;
                    return;
                }
                genToSync = writeGeneration;
            }
            try {
                raf.getFD()
                    .sync();
            } catch (IOException ignored) {
                return;
            }
            synchronized (this) {
                syncCount++;
                if (syncedGeneration < genToSync) {
                    syncedGeneration = genToSync;
                }
                if (syncedGeneration == writeGeneration && !hasDirtyCachedChunksLocked()) {
                    dirty = false;
                }
            }
        }
    }

    /**
     * Non-blocking close for user power-button stops on the Minecraft Server Main Thread:
     * writes all dirty cached chunks into the OS page cache immediately, marks this backend closed,
     * registers a per-canonical-file pending-close barrier, and hands off blocking {@code FD.sync()}
     * + {@code raf.close()} to the background {@code ocriscv-disk-flusher} daemon. Any immediate
     * reopen of the same {@code .svhd} file awaits completion automatically.
     */
    public void closeAsync() throws IOException {
        CoalescedSyncScheduler.cancel(this);
        PendingAsyncClose entry;
        IOException writeErr = null;
        synchronized (this) {
            if (closed) {
                return;
            }
            closed = true;
            try {
                if (!readOnly) {
                    writeBackAllDirtyChunksLocked();
                }
            } catch (IOException ioe) {
                writeErr = ioe;
            } finally {
                chunkCache.clear();
            }
            entry = new PendingAsyncClose(canonicalFileKey(this.file), this);
            this.pendingAsyncClose = entry;
        }
        PendingAsyncClose previous;
        synchronized (PENDING_CLOSE_LOCK) {
            previous = PENDING_ASYNC_CLOSES.get(entry.fileKey);
        }
        if (previous != null && previous != entry) {
            previous.backend.finishAsyncClose(previous);
        }
        synchronized (PENDING_CLOSE_LOCK) {
            PENDING_ASYNC_CLOSES.put(entry.fileKey, entry);
        }
        CoalescedSyncScheduler.scheduleAsyncClose(entry);
        if (writeErr != null) {
            throw writeErr;
        }
    }

    private void finishAsyncClose(PendingAsyncClose entry) {
        try {
            synchronized (fdSyncLock) {
                boolean needSync;
                synchronized (this) {
                    if (rafClosed) {
                        return;
                    }
                    needSync = !readOnly && (dirty || syncedGeneration != writeGeneration);
                }
                try {
                    if (needSync) {
                        try {
                            raf.getFD()
                                .sync();
                            synchronized (this) {
                                syncCount++;
                                syncedGeneration = writeGeneration;
                                dirty = false;
                            }
                        } catch (IOException ignored) {}
                    }
                } finally {
                    synchronized (this) {
                        if (!rafClosed) {
                            rafClosed = true;
                            try {
                                raf.close();
                            } catch (IOException ignored) {}
                        }
                    }
                }
            }
        } finally {
            completePendingAsyncClose(entry);
        }
    }

    @Override
    public void close() throws IOException {
        CoalescedSyncScheduler.cancel(this);
        PendingAsyncClose asyncEntry = null;
        synchronized (this) {
            if (closed) {
                asyncEntry = this.pendingAsyncClose;
            }
        }
        if (asyncEntry != null) {
            finishAsyncClose(asyncEntry);
            return;
        }
        synchronized (fdSyncLock) {
            synchronized (this) {
                if (closed) {
                    asyncEntry = this.pendingAsyncClose;
                } else {
                    closed = true;
                    try {
                        if (!readOnly) {
                            writeBackAllDirtyChunksLocked();
                            if (dirty || syncedGeneration != writeGeneration) {
                                long t0 = System.nanoTime();
                                raf.getFD()
                                    .sync();
                                long elapsed = System.nanoTime() - t0;
                                if (elapsed > 0L) {
                                    THREAD_SYNC_NANOS.get()[0] += elapsed;
                                }
                                syncCount++;
                                syncedGeneration = writeGeneration;
                                dirty = false;
                            }
                        }
                    } finally {
                        chunkCache.clear();
                        if (!rafClosed) {
                            rafClosed = true;
                            raf.close();
                        }
                    }
                    return;
                }
            }
        }
        if (asyncEntry != null) {
            finishAsyncClose(asyncEntry);
        }
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("Sparse disk backend is closed: " + file);
        }
    }

    private void markDirtyLocked() {
        this.dirty = true;
        this.writeGeneration++;
    }

    private boolean hasDirtyCachedChunksLocked() {
        for (CachedChunk chunk : chunkCache.values()) {
            if (chunk.dirty) {
                return true;
            }
        }
        return false;
    }

    private CachedChunk getOrLoadChunkLocked(long chunkIdx, int l1Idx, int l2Idx, long physOff) throws IOException {
        Long key = Long.valueOf(chunkIdx);
        CachedChunk cached = chunkCache.get(key);
        if (cached != null) {
            cacheHitCount++;
            return cached;
        }
        cacheMissCount++;
        CachedChunk loaded = loadChunkFromDiskLocked(chunkIdx, l1Idx, l2Idx, physOff);
        evictOneIfFullLocked();
        chunkCache.put(key, loaded);
        return loaded;
    }

    private CachedChunk loadChunkFromDiskLocked(long chunkIdx, int l1Idx, int l2Idx, long physOff) throws IOException {
        byte[] data = new byte[chunkSize];
        raf.seek(physOff);
        raf.readFully(data, 0, chunkSize);
        int nz = countNonZero(data, 0, chunkSize);
        return new CachedChunk(chunkIdx, l1Idx, l2Idx, physOff, data, nz, false);
    }

    private void evictOneIfFullLocked() throws IOException {
        if (chunkCache.size() < maxCacheChunks) {
            return;
        }
        Iterator<Map.Entry<Long, CachedChunk>> it = chunkCache.entrySet()
            .iterator();
        if (it.hasNext()) {
            Map.Entry<Long, CachedChunk> eldest = it.next();
            CachedChunk chunk = eldest.getValue();
            // Flush dirty chunk BEFORE removing from cache so I/O errors never silently drop dirty data.
            writeBackChunkLocked(chunk);
            it.remove();
        }
    }

    private void writeBackChunkLocked(CachedChunk chunk) throws IOException {
        if (chunk == null || !chunk.dirty || readOnly) {
            return;
        }
        raf.seek(chunk.physOff);
        raf.write(chunk.data, 0, chunkSize);
        chunk.dirty = false;
    }

    private void writeBackAllDirtyChunksLocked() throws IOException {
        if (readOnly || chunkCache.isEmpty()) {
            return;
        }
        for (CachedChunk chunk : chunkCache.values()) {
            if (chunk.dirty) {
                raf.seek(chunk.physOff);
                raf.write(chunk.data, 0, chunkSize);
                chunk.dirty = false;
            }
        }
    }

    private static boolean applySliceToCachedChunk(CachedChunk chunk, int inChunkOff, byte[] src, int srcOff,
        int step) {
        byte[] data = chunk.data;
        int nz = chunk.nonZeroCount;
        boolean modified = false;
        for (int i = 0; i < step; i++) {
            byte oldB = data[inChunkOff + i];
            byte newB = src[srcOff + i];
            if (oldB != newB) {
                if (oldB == 0) {
                    nz++;
                } else if (newB == 0) {
                    nz--;
                }
                data[inChunkOff + i] = newB;
                modified = true;
            }
        }
        chunk.nonZeroCount = nz;
        return modified;
    }

    private void allocateAndWriteChunkLocked(long chunkIdx, int l1Idx, int l2Idx, int inChunkOff, byte[] src,
        int srcOff, int step) throws IOException {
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

        // Prepare full chunk payload in memory and compute non-zero count.
        byte[] data = new byte[chunkSize];
        System.arraycopy(src, srcOff, data, inChunkOff, step);
        int nz = countNonZero(data, inChunkOff, step);

        // 1. Write full data chunk BEFORE publishing any L2/L1 metadata pointer.
        raf.seek(chunkPhysOff);
        raf.write(data, 0, chunkSize);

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
        markDirtyLocked();

        // Cache the freshly written clean chunk in LRU so subsequent reads/writes hit RAM.
        evictOneIfFullLocked();
        chunkCache.put(Long.valueOf(chunkIdx), new CachedChunk(chunkIdx, l1Idx, l2Idx, chunkPhysOff, data, nz, false));
    }

    private void deallocateChunkLocked(int l1Idx, int l2Idx, long physOff) throws IOException {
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
        trimTrailingFreeChunksLocked();
        markDirtyLocked();
    }

    private void trimTrailingFreeChunksLocked() throws IOException {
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

    private static int countNonZero(byte[] buf, int off, int len) {
        int count = 0;
        int end = off + len;
        for (int i = off; i < end; i++) {
            if (buf[i] != 0) {
                count++;
            }
        }
        return count;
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
