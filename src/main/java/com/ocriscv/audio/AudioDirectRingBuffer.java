package com.ocriscv.audio;

import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java, dedicated-server-safe lock-free Single-Producer Single-Consumer (SPSC) PCM ring buffer
 * backed by interleaved {@code short[]} samples with a power-of-two frame capacity (default
 * {@code 16384} stereo frames = ~341.3 ms at 48 kHz).
 *
 * <p>
 * Uses monotonic {@link AtomicLong} {@code writePos} and {@code readPos} frame indices with
 * selectable overrun behavior ({@link OverrunPolicy#DROP_OLDEST} for low-latency live streams or
 * {@link OverrunPolicy#DROP_NEWEST} for strict FIFO capture).
 */
public final class AudioDirectRingBuffer {

    public enum OverrunPolicy {
        /** Evicts oldest unread frames on overflow so live audio stays low-latency. */
        DROP_OLDEST,
        /** Rejects excess incoming frames on overflow while preserving already-buffered audio. */
        DROP_NEWEST
    }

    public static final int DEFAULT_CAPACITY_FRAMES = 16384;
    public static final int MIN_CAPACITY_FRAMES = 64;
    public static final int MAX_CAPACITY_FRAMES = 1 << 20;

    private final int capacityFrames;
    private final int mask;
    private final int channels;
    private final OverrunPolicy overrunPolicy;
    private final short[] buffer;

    private final AtomicLong writePos = new AtomicLong(0L);
    private final AtomicLong readPos = new AtomicLong(0L);
    private final AtomicLong totalWrittenFrames = new AtomicLong(0L);
    private final AtomicLong totalReadFrames = new AtomicLong(0L);
    private final AtomicLong overrunDroppedFrames = new AtomicLong(0L);
    private final AtomicLong underrunCount = new AtomicLong(0L);

    private volatile boolean active = true;

    public AudioDirectRingBuffer(int channels) {
        this(DEFAULT_CAPACITY_FRAMES, channels, OverrunPolicy.DROP_OLDEST);
    }

    public AudioDirectRingBuffer(int capacityFrames, int channels) {
        this(capacityFrames, channels, OverrunPolicy.DROP_OLDEST);
    }

    public AudioDirectRingBuffer(int capacityFrames, int channels, OverrunPolicy overrunPolicy) {
        if (channels != 1 && channels != 2) {
            throw new IllegalArgumentException("channels must be 1 or 2, got " + channels);
        }
        int pow2 = nextPowerOfTwo(Math.max(MIN_CAPACITY_FRAMES, Math.min(MAX_CAPACITY_FRAMES, capacityFrames)));
        this.capacityFrames = pow2;
        this.mask = pow2 - 1;
        this.channels = channels;
        this.overrunPolicy = (overrunPolicy != null) ? overrunPolicy : OverrunPolicy.DROP_OLDEST;
        this.buffer = new short[pow2 * channels];
    }

    private static int nextPowerOfTwo(int v) {
        int n = v - 1;
        n |= n >>> 1;
        n |= n >>> 2;
        n |= n >>> 4;
        n |= n >>> 8;
        n |= n >>> 16;
        return (n < 0) ? MIN_CAPACITY_FRAMES : n + 1;
    }

    /**
     * Writes interleaved PCM frames from {@code src[srcSampleOffset ..]} into the ring buffer.
     *
     * <p>
     * Under {@link OverrunPolicy#DROP_OLDEST}, if incoming frames exceed free space, oldest unread
     * frames are atomically evicted via CAS before overwriting slots so the consumer never observes
     * torn samples. If {@code frameCount > capacityFrames}, only the most recent
     * {@code capacityFrames} frames are written and the earlier frames are counted as dropped.
     *
     * @return number of frames written into the buffer
     */
    public int writeFrames(short[] src, int srcSampleOffset, int frameCount) {
        if (src == null || srcSampleOffset < 0 || frameCount <= 0) {
            return 0;
        }
        long neededSamples = (long) srcSampleOffset + (long) frameCount * (long) channels;
        if (neededSamples > (long) src.length) {
            return 0;
        }

        int srcStartFrame = 0;
        int toWrite = frameCount;
        if (toWrite > capacityFrames) {
            if (overrunPolicy == OverrunPolicy.DROP_OLDEST) {
                int skip = toWrite - capacityFrames;
                srcStartFrame = skip;
                toWrite = capacityFrames;
                overrunDroppedFrames.addAndGet(skip);
            } else {
                int drop = toWrite - capacityFrames;
                toWrite = capacityFrames;
                overrunDroppedFrames.addAndGet(drop);
            }
        }

        long w = writePos.get();
        if (overrunPolicy == OverrunPolicy.DROP_NEWEST) {
            long r = readPos.get();
            long used = w - r;
            if (used < 0L) {
                used = 0L;
            }
            int free = (int) Math.max(0L, (long) capacityFrames - used);
            if (toWrite > free) {
                overrunDroppedFrames.addAndGet(toWrite - free);
                toWrite = free;
            }
            if (toWrite <= 0) {
                return 0;
            }
        } else {
            // DROP_OLDEST: atomically advance readPos BEFORE writing over evicted slots.
            while (true) {
                long r = readPos.get();
                long minRead = (w + toWrite) - (long) capacityFrames;
                if (minRead <= r) {
                    break;
                }
                if (readPos.compareAndSet(r, minRead)) {
                    overrunDroppedFrames.addAndGet(minRead - r);
                    break;
                }
            }
        }

        int startIdx = (int) (w & (long) mask);
        int firstPart = Math.min(toWrite, capacityFrames - startIdx);
        int secondPart = toWrite - firstPart;
        int srcPos = srcSampleOffset + srcStartFrame * channels;

        System.arraycopy(src, srcPos, buffer, startIdx * channels, firstPart * channels);
        if (secondPart > 0) {
            System.arraycopy(src, srcPos + firstPart * channels, buffer, 0, secondPart * channels);
        }

        // Volatile release ensures buffer writes are visible before writePos advances.
        writePos.set(w + (long) toWrite);
        totalWrittenFrames.addAndGet(toWrite);
        return toWrite;
    }

    /**
     * Reads up to {@code maxFrames} interleaved PCM frames into {@code dst[dstSampleOffset ..]}.
     *
     * <p>
     * Uses CAS commit on {@code readPos} so if a concurrent {@link OverrunPolicy#DROP_OLDEST}
     * eviction occurs mid-copy, the read retries cleanly without returning torn samples.
     *
     * @return actual number of frames read ({@code 0 .. maxFrames})
     */
    public int readFrames(short[] dst, int dstSampleOffset, int maxFrames) {
        if (dst == null || dstSampleOffset < 0 || maxFrames <= 0) {
            return 0;
        }
        long neededSamples = (long) dstSampleOffset + (long) maxFrames * (long) channels;
        if (neededSamples > (long) dst.length) {
            return 0;
        }

        while (true) {
            long r = readPos.get();
            long w = writePos.get();
            long avail = w - r;
            if (avail <= 0L) {
                underrunCount.incrementAndGet();
                return 0;
            }
            int toRead = (int) Math.min(Math.min((long) maxFrames, avail), (long) capacityFrames);
            int startIdx = (int) (r & (long) mask);
            int firstPart = Math.min(toRead, capacityFrames - startIdx);
            int secondPart = toRead - firstPart;

            System.arraycopy(buffer, startIdx * channels, dst, dstSampleOffset, firstPart * channels);
            if (secondPart > 0) {
                System.arraycopy(buffer, 0, dst, dstSampleOffset + firstPart * channels, secondPart * channels);
            }

            if (readPos.compareAndSet(r, r + (long) toRead)) {
                totalReadFrames.addAndGet(toRead);
                return toRead;
            }
            // Overrun evicted our read window mid-copy; retry immediately from the new readPos.
        }
    }

    /**
     * Reads up to {@code frameCount} frames into {@code dst} and zero-fills any remaining shortfall
     * so audio consumers never stall on underrun.
     *
     * @return actual number of live (non-zero-filled) frames read
     */
    public int readFramesOrSilence(short[] dst, int dstSampleOffset, int frameCount) {
        if (dst == null || dstSampleOffset < 0 || frameCount <= 0) {
            return 0;
        }
        int totalSamples = frameCount * channels;
        if (dstSampleOffset + totalSamples > dst.length) {
            return 0;
        }
        int got = readFrames(dst, dstSampleOffset, frameCount);
        if (got < frameCount) {
            Arrays.fill(dst, dstSampleOffset + got * channels, dstSampleOffset + totalSamples, (short) 0);
        }
        return got;
    }

    /**
     * Discards all currently buffered unread frames without breaking concurrent monotonicity.
     */
    public void clear() {
        while (true) {
            long r = readPos.get();
            long w = writePos.get();
            if (r >= w) {
                return;
            }
            if (readPos.compareAndSet(r, w)) {
                return;
            }
        }
    }

    public int availableFrames() {
        long avail = writePos.get() - readPos.get();
        if (avail <= 0L) {
            return 0;
        }
        return (avail > (long) capacityFrames) ? capacityFrames : (int) avail;
    }

    public int freeFrames() {
        return capacityFrames - availableFrames();
    }

    public int getCapacityFrames() {
        return capacityFrames;
    }

    public int getChannels() {
        return channels;
    }

    public OverrunPolicy getOverrunPolicy() {
        return overrunPolicy;
    }

    public long getTotalWrittenFrames() {
        return totalWrittenFrames.get();
    }

    public long getTotalReadFrames() {
        return totalReadFrames.get();
    }

    public long getOverrunDroppedFrames() {
        return overrunDroppedFrames.get();
    }

    public long getUnderrunCount() {
        return underrunCount.get();
    }

    public boolean isActive() {
        return active;
    }

    public void activate() {
        this.active = true;
    }

    public void deactivate() {
        this.active = false;
        clear();
    }
}
