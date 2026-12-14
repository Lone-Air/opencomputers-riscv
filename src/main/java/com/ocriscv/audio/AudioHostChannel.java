package com.ocriscv.audio;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-VM full-duplex canonical 48 kHz stereo S16_LE PCM audio bus shared by {@code UsbAudioDevice}
 * and {@code VirtioSoundDevice}.
 *
 * <p>
 * Pure-common and dedicated-server safe (zero client/LWJGL/{@code javax.sound} dependencies):
 * <ul>
 * <li><b>Playback (Guest DAC -&gt; Server):</b> Guest writes 1 ms or arbitrary-sized 48 kHz (or
 * 44.1 kHz / arbitrary sample rate linear-resampled to 48 kHz) mono or stereo S16_LE frames into
 * the canonical stereo playback ring buffer, mirrors directly into any attached
 * {@link AudioLocalBridge} downlink ring buffers for zero-copy singleplayer playback, and tracks
 * RMS level + silence duration for Discontinuous Transmission (DTX idle after 100 ms of
 * silence).</li>
 * <li><b>Capture (Server Mixer -&gt; Guest ADC):</b> Server mixer pushes mixed 20 ms (960-sample)
 * mono or stereo 48 kHz frames into the capture ring buffer; guest ADC reads arbitrary / 1 ms
 * chunks with automatic resampling/channel conversion and automatic silent zero-fill when no
 * microphone input is active so guest recording never stalls.</li>
 * </ul>
 */
public final class AudioHostChannel {

    public static final int CANONICAL_SAMPLE_RATE = 48000;
    public static final int CANONICAL_CHANNELS = 2;
    public static final int PACKET_FRAME_SAMPLES = 960;
    public static final int DEFAULT_RING_CAPACITY_FRAMES = AudioDirectRingBuffer.DEFAULT_CAPACITY_FRAMES;
    public static final int DTX_SILENCE_MS = 100;
    public static final int DTX_SILENCE_FRAMES = (CANONICAL_SAMPLE_RATE * DTX_SILENCE_MS) / 1000; // 4800 frames
    public static final float DTX_SILENCE_RMS_THRESHOLD = 4.0f;
    public static final long PLAYBACK_IDLE_TIMEOUT_NANOS = 250_000_000L; // 250 ms wall-clock idle timeout

    /** Monotonic nanosecond clock source (injectable for deterministic unit testing). */
    public interface NanoClock {

        long nanoTime();
    }

    private static final NanoClock SYSTEM_CLOCK = new NanoClock() {

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    };

    private static final int MIN_SAMPLE_RATE = 8000;
    private static final int MAX_SAMPLE_RATE = 192000;

    private final AudioDirectRingBuffer playbackRing;
    private final AudioDirectRingBuffer captureRing;
    private final CopyOnWriteArraySet<UUID> localDownlinkIds = new CopyOnWriteArraySet<UUID>();

    private final Object playbackWriteLock = new Object();
    private final Object captureReadLock = new Object();
    private final Object capturePushLock = new Object();

    // Stateful playback linear resampler (guestRate -> 48 kHz stereo)
    private double pbPhase;
    private int pbLastRate = CANONICAL_SAMPLE_RATE;
    private short pbPrevL;
    private short pbPrevR;
    private boolean pbHasPrev;
    private short[] pbScratch = new short[2048 * CANONICAL_CHANNELS];
    private short[] pbByteScratch = new short[1024 * CANONICAL_CHANNELS];

    // Stateful capture linear resampler (48 kHz stereo -> guestRate)
    private double capPhase;
    private int capLastRate = CANONICAL_SAMPLE_RATE;
    private short capCurL;
    private short capCurR;
    private short capNextL;
    private short capNextR;
    private boolean capPrimed;
    private short[] capPushScratch = new short[PACKET_FRAME_SAMPLES * CANONICAL_CHANNELS];
    private short[] capReadScratch = new short[1024 * CANONICAL_CHANNELS];
    private final short[] capSingleFrame = new short[CANONICAL_CHANNELS];

    private volatile boolean playbackActive;
    private volatile boolean captureActive;
    private volatile boolean closed;

    // Playback DTX & telemetry
    private volatile NanoClock nanoClock = SYSTEM_CLOCK;
    private volatile long lastPlaybackWriteNanos;
    private volatile boolean playbackDtxIdle = true;
    private volatile float lastPlaybackRms;
    private long consecutiveSilentFrames = DTX_SILENCE_FRAMES;
    private final AtomicLong totalPlaybackFrames = new AtomicLong(0L);
    private final AtomicLong totalCapturePushedFrames = new AtomicLong(0L);
    private final AtomicLong totalCaptureReadFrames = new AtomicLong(0L);

    public AudioHostChannel() {
        this(DEFAULT_RING_CAPACITY_FRAMES);
    }

    public AudioHostChannel(int ringCapacityFrames) {
        this.playbackRing = new AudioDirectRingBuffer(
            ringCapacityFrames,
            CANONICAL_CHANNELS,
            AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);
        this.captureRing = new AudioDirectRingBuffer(
            ringCapacityFrames,
            CANONICAL_CHANNELS,
            AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);
    }

    public void setNanoClockForTest(NanoClock clock) {
        this.nanoClock = (clock != null) ? clock : SYSTEM_CLOCK;
    }

    /**
     * Attaches a same-JVM {@link AudioLocalBridge} downlink target UUID so canonical 48 kHz stereo
     * playback frames are mirrored directly into that ring buffer with zero codec/network latency.
     */
    public void attachLocalDownlink(UUID targetUuid) {
        if (targetUuid != null && !closed) {
            AudioLocalBridge.getOrCreateDownlink(targetUuid, CANONICAL_CHANNELS);
            localDownlinkIds.add(targetUuid);
        }
    }

    /**
     * Detaches a previously attached {@link AudioLocalBridge} downlink target UUID.
     */
    public void detachLocalDownlink(UUID targetUuid) {
        if (targetUuid != null) {
            localDownlinkIds.remove(targetUuid);
        }
    }

    /**
     * Detaches all attached local downlink targets.
     */
    public void clearLocalDownlinks() {
        localDownlinkIds.clear();
    }

    /**
     * Sets playback and capture active stream states atomically.
     */
    public void setStreamActive(boolean playback, boolean capture) {
        if (closed) {
            this.playbackActive = false;
            this.captureActive = false;
            return;
        }
        boolean wasPlayback = this.playbackActive;
        boolean wasCapture = this.captureActive;
        this.playbackActive = playback;
        this.captureActive = capture;
        if (!playback && wasPlayback) {
            synchronized (playbackWriteLock) {
                // Do NOT clear unread frames from playbackRing here so AudioServerManager drains the
                // final tail cleanly before sending graceful STREAM_FLAG_SILENCE_END (full clear stays
                // in reset() and close()).
                resetPlaybackResamplerLocked();
                lastPlaybackRms = 0.0f;
                consecutiveSilentFrames = DTX_SILENCE_FRAMES;
                if (playbackRing.availableFrames() == 0) {
                    playbackDtxIdle = true;
                }
            }
        }
        if (!capture && wasCapture) {
            synchronized (captureReadLock) {
                captureRing.clear();
                resetCaptureResamplerLocked();
            }
        }
    }

    public void setPlaybackActive(boolean playback) {
        setStreamActive(playback, this.captureActive);
    }

    public void setCaptureActive(boolean capture) {
        setStreamActive(this.playbackActive, capture);
    }

    public boolean isPlaybackActive() {
        return !closed && playbackActive;
    }

    public boolean isCaptureActive() {
        return !closed && captureActive;
    }

    public boolean isClosed() {
        return closed;
    }

    // -------------------------------------------------------------------------
    // Playback Path: Guest DAC -> Canonical 48 kHz Stereo Bus (+ Local Mirror)
    // -------------------------------------------------------------------------

    /**
     * Writes interleaved 48 kHz stereo S16_LE playback frames from the guest DAC.
     *
     * @return number of canonical 48 kHz stereo frames written
     */
    public int writePlaybackFrames48kStereo(short[] pcm, int sampleOffset, int frameCount) {
        return writePlaybackFrames(pcm, sampleOffset, frameCount, CANONICAL_SAMPLE_RATE, CANONICAL_CHANNELS);
    }

    /**
     * Writes raw little-endian S16_LE byte PCM from a guest DMA buffer (USB audio or VirtIO sound)
     * at any supported sample rate and channel count ({@code 1} or {@code 2}).
     *
     * @return number of canonical 48 kHz stereo frames written
     */
    public int writePlaybackBytesLe(byte[] pcmBytes, int byteOffset, int byteLen, int sampleRate, int channels) {
        if (closed || pcmBytes == null || byteOffset < 0 || byteLen <= 0 || (channels != 1 && channels != 2)) {
            return 0;
        }
        if (byteOffset + byteLen > pcmBytes.length) {
            return 0;
        }
        int bytesPerFrame = channels * 2;
        int frameCount = byteLen / bytesPerFrame;
        if (frameCount <= 0) {
            return 0;
        }
        int sampleCount = frameCount * channels;
        synchronized (playbackWriteLock) {
            if (pbByteScratch.length < sampleCount) {
                pbByteScratch = new short[sampleCount];
            }
            int p = byteOffset;
            for (int i = 0; i < sampleCount; i++) {
                int lo = pcmBytes[p++] & 0xFF;
                int hi = pcmBytes[p++];
                pbByteScratch[i] = (short) (lo | (hi << 8));
            }
            return writePlaybackFramesLocked(pbByteScratch, 0, frameCount, sampleRate, channels);
        }
    }

    /**
     * Writes guest playback frames at {@code sampleRate} Hz ({@code 8000..192000}) and
     * {@code channels} ({@code 1} or {@code 2}), converting/linearly resampling cleanly to
     * canonical 48 kHz stereo, updating DTX RMS/silence tracking, writing into the playback ring
     * buffer, and mirroring directly into all attached {@link AudioLocalBridge} downlink buffers.
     *
     * @return number of canonical 48 kHz stereo frames produced and written
     */
    public int writePlaybackFrames(short[] pcm, int sampleOffset, int frameCount, int sampleRate, int channels) {
        if (closed || pcm == null || sampleOffset < 0 || frameCount <= 0 || (channels != 1 && channels != 2)) {
            return 0;
        }
        long neededSamples = (long) sampleOffset + (long) frameCount * (long) channels;
        if (neededSamples > (long) pcm.length) {
            return 0;
        }
        synchronized (playbackWriteLock) {
            return writePlaybackFramesLocked(pcm, sampleOffset, frameCount, sampleRate, channels);
        }
    }

    private int writePlaybackFramesLocked(short[] pcm, int sampleOffset, int frameCount, int sampleRate, int channels) {
        if (closed) {
            return 0;
        }
        int rate = clampSampleRate(sampleRate);
        short[] outBuf;
        int outOffset;
        int outFrames;

        if (rate == CANONICAL_SAMPLE_RATE && channels == CANONICAL_CHANNELS) {
            // Fast zero-copy path for canonical 48 kHz stereo
            outBuf = pcm;
            outOffset = sampleOffset;
            outFrames = frameCount;
            pbLastRate = CANONICAL_SAMPLE_RATE;
            pbPhase = 0.0;
            int lastBase = sampleOffset + (frameCount - 1) * 2;
            pbPrevL = pcm[lastBase];
            pbPrevR = pcm[lastBase + 1];
            pbHasPrev = true;
        } else if (rate == CANONICAL_SAMPLE_RATE && channels == 1) {
            // Fast mono -> stereo upmix at 48 kHz
            ensurePlaybackScratch(frameCount);
            for (int i = 0; i < frameCount; i++) {
                short s = pcm[sampleOffset + i];
                pbScratch[i * 2] = s;
                pbScratch[i * 2 + 1] = s;
            }
            outBuf = pbScratch;
            outOffset = 0;
            outFrames = frameCount;
            pbLastRate = CANONICAL_SAMPLE_RATE;
            pbPhase = 0.0;
            short last = pcm[sampleOffset + frameCount - 1];
            pbPrevL = last;
            pbPrevR = last;
            pbHasPrev = true;
        } else {
            // Fractional linear resampler: guest rate -> 48 kHz stereo
            if (rate != pbLastRate) {
                pbLastRate = rate;
                pbPhase = 0.0;
                pbHasPrev = false;
            }
            double step = (double) rate / (double) CANONICAL_SAMPLE_RATE;
            int estOut = (int) Math.ceil((frameCount + 2) / step) + 4;
            ensurePlaybackScratch(estOut);

            if (!pbHasPrev) {
                pbPrevL = pcm[sampleOffset];
                pbPrevR = (channels == 2) ? pcm[sampleOffset + 1] : pbPrevL;
                pbHasPrev = true;
            }

            int produced = 0;
            double pos = pbPhase;
            // Virtual sample index -1 is (pbPrevL, pbPrevR), indices 0..frameCount-1 are current chunk.
            while (pos < (double) frameCount) {
                int idx0 = (int) Math.floor(pos);
                double frac = pos - (double) idx0;
                int idx1 = idx0 + 1;

                short l0;
                short r0;
                if (idx0 < 0) {
                    l0 = pbPrevL;
                    r0 = pbPrevR;
                } else {
                    int base0 = sampleOffset + idx0 * channels;
                    l0 = pcm[base0];
                    r0 = (channels == 2) ? pcm[base0 + 1] : l0;
                }

                short l1;
                short r1;
                if (idx1 >= frameCount) {
                    break;
                } else if (idx1 < 0) {
                    l1 = pbPrevL;
                    r1 = pbPrevR;
                } else {
                    int base1 = sampleOffset + idx1 * channels;
                    l1 = pcm[base1];
                    r1 = (channels == 2) ? pcm[base1 + 1] : l1;
                }

                if (produced * 2 + 1 >= pbScratch.length) {
                    ensurePlaybackScratch(produced + 256);
                }
                pbScratch[produced * 2] = clampToShort(Math.round(l0 + (l1 - l0) * frac));
                pbScratch[produced * 2 + 1] = clampToShort(Math.round(r0 + (r1 - r0) * frac));
                produced++;
                pos += step;
            }
            pbPhase = pos - (double) frameCount;
            int lastBase = sampleOffset + (frameCount - 1) * channels;
            pbPrevL = pcm[lastBase];
            pbPrevR = (channels == 2) ? pcm[lastBase + 1] : pbPrevL;

            outBuf = pbScratch;
            outOffset = 0;
            outFrames = produced;
        }

        if (outFrames <= 0) {
            return 0;
        }

        // Compute RMS and update DTX silence timer (100 ms silence -> DTX idle)
        double sumSq = 0.0;
        int totalSamples = outFrames * CANONICAL_CHANNELS;
        for (int i = 0; i < totalSamples; i++) {
            double s = outBuf[outOffset + i];
            sumSq += s * s;
        }
        float rms = (float) Math.sqrt(sumSq / (double) totalSamples);

        // Write playback ring & stamp lastPlaybackWriteNanos BEFORE clearing playbackDtxIdle
        // so concurrent readers never observe playbackDtxIdle==false with an empty ring or stale timestamp.
        int written = playbackRing.writeFrames(outBuf, outOffset, outFrames);
        totalPlaybackFrames.addAndGet(outFrames);
        this.lastPlaybackWriteNanos = this.nanoClock.nanoTime();
        this.lastPlaybackRms = rms;
        boolean nowIdle = this.playbackDtxIdle;
        if (rms > DTX_SILENCE_RMS_THRESHOLD) {
            this.consecutiveSilentFrames = 0L;
            nowIdle = false;
            this.playbackDtxIdle = false;
        } else {
            this.consecutiveSilentFrames += outFrames;
            if (this.consecutiveSilentFrames >= DTX_SILENCE_FRAMES) {
                nowIdle = true;
                this.playbackDtxIdle = true;
            }
        }

        // Mirror directly into same-JVM singleplayer listeners via AudioLocalBridge while not DTX idle
        if (!nowIdle && !localDownlinkIds.isEmpty()) {
            for (UUID targetId : localDownlinkIds) {
                AudioDirectRingBuffer localRing = AudioLocalBridge.getDownlink(targetId);
                if (localRing != null && localRing.isActive()) {
                    localRing.writeFrames(outBuf, outOffset, outFrames);
                }
            }
        }
        return written;
    }

    /**
     * Reads canonical 48 kHz stereo frames from the playback ring buffer for server network
     * encoding (Opus / IMA-ADPCM).
     *
     * @return actual number of stereo frames read ({@code 0 .. maxFrames})
     */
    public int readPlaybackFrames(short[] dstStereo, int dstSampleOffset, int maxFrames) {
        if (closed) {
            return 0;
        }
        return playbackRing.readFrames(dstStereo, dstSampleOffset, maxFrames);
    }

    public int availablePlaybackFrames() {
        return closed ? 0 : playbackRing.availableFrames();
    }

    /**
     * Returns {@code true} if no playback frames have been written for at least
     * {@link #PLAYBACK_IDLE_TIMEOUT_NANOS} (250 ms).
     */
    public boolean isPlaybackWriteTimedOut() {
        long lastWrite = this.lastPlaybackWriteNanos;
        return lastWrite != 0L && (this.nanoClock.nanoTime() - lastWrite) >= PLAYBACK_IDLE_TIMEOUT_NANOS;
    }

    public boolean isPlaybackDtxIdle() {
        if (playbackDtxIdle) {
            return true;
        }
        if (playbackRing.availableFrames() != 0) {
            return false;
        }
        boolean stopped = !playbackActive;
        long lastWrite = this.lastPlaybackWriteNanos;
        boolean timedOut = lastWrite != 0L && (this.nanoClock.nanoTime() - lastWrite) >= PLAYBACK_IDLE_TIMEOUT_NANOS;
        if (!stopped && !timedOut) {
            return false;
        }
        // Slow-path idle transition: synchronize on leaf playbackWriteLock and re-verify so a
        // concurrent writePlaybackFramesLocked() on the vCPU thread can never be clobbered.
        synchronized (playbackWriteLock) {
            if (playbackDtxIdle) {
                return true;
            }
            if (playbackRing.availableFrames() == 0) {
                long lw = this.lastPlaybackWriteNanos;
                if (!playbackActive || (lw != 0L && (this.nanoClock.nanoTime() - lw) >= PLAYBACK_IDLE_TIMEOUT_NANOS)) {
                    this.lastPlaybackRms = 0.0f;
                    this.playbackDtxIdle = true;
                    return true;
                }
            }
        }
        return false;
    }

    public float getLastPlaybackRms() {
        if (isPlaybackDtxIdle()) {
            return 0.0f;
        }
        return lastPlaybackRms;
    }

    public long getConsecutiveSilentFrames() {
        synchronized (playbackWriteLock) {
            return consecutiveSilentFrames;
        }
    }

    public long getTotalPlaybackFrames() {
        return totalPlaybackFrames.get();
    }

    public long getPlaybackDroppedFrames() {
        return playbackRing.getOverrunDroppedFrames();
    }

    // -------------------------------------------------------------------------
    // Capture Path: Server Mixer -> Canonical 48 kHz Stereo Bus -> Guest ADC
    // -------------------------------------------------------------------------

    /**
     * Pushes mixed 48 kHz mono or stereo frames (typically 20 ms = 960 samples) from the server
     * microphone mixer into this VM's capture ring buffer.
     *
     * @return number of 48 kHz stereo frames written into the capture ring
     */
    public int pushCaptureFrames(short[] pcm, int sampleOffset, int frameCount, int channels) {
        if (closed || pcm == null || sampleOffset < 0 || frameCount <= 0 || (channels != 1 && channels != 2)) {
            return 0;
        }
        long neededSamples = (long) sampleOffset + (long) frameCount * (long) channels;
        if (neededSamples > (long) pcm.length) {
            return 0;
        }
        synchronized (capturePushLock) {
            if (closed) {
                return 0;
            }
            int written;
            if (channels == CANONICAL_CHANNELS) {
                written = captureRing.writeFrames(pcm, sampleOffset, frameCount);
            } else {
                int neededStereo = frameCount * CANONICAL_CHANNELS;
                if (capPushScratch.length < neededStereo) {
                    capPushScratch = new short[neededStereo];
                }
                for (int i = 0; i < frameCount; i++) {
                    short s = pcm[sampleOffset + i];
                    capPushScratch[i * 2] = s;
                    capPushScratch[i * 2 + 1] = s;
                }
                written = captureRing.writeFrames(capPushScratch, 0, frameCount);
            }
            totalCapturePushedFrames.addAndGet(written);
            return written;
        }
    }

    /**
     * Reads capture PCM frames for the guest ADC at {@code sampleRate} Hz and {@code channels}
     * ({@code 1} or {@code 2}), silently zero-filling whenever capture is inactive or no mic input
     * is available so guest recording never stalls.
     *
     * @return always {@code frameCount} on valid arguments (with silence zero-filled on underrun),
     *         or {@code 0} on invalid arguments / closed channel
     */
    public int readCaptureFrames(short[] dst, int dstSampleOffset, int frameCount, int sampleRate, int channels) {
        if (dst == null || dstSampleOffset < 0 || frameCount <= 0 || (channels != 1 && channels != 2)) {
            return 0;
        }
        int totalOutSamples = frameCount * channels;
        if (dstSampleOffset + totalOutSamples > dst.length) {
            return 0;
        }
        if (closed || !captureActive) {
            Arrays.fill(dst, dstSampleOffset, dstSampleOffset + totalOutSamples, (short) 0);
            return frameCount;
        }

        int rate = clampSampleRate(sampleRate);
        synchronized (captureReadLock) {
            if (rate == CANONICAL_SAMPLE_RATE) {
                capLastRate = CANONICAL_SAMPLE_RATE;
                capPhase = 0.0;
                capPrimed = false;
                if (channels == CANONICAL_CHANNELS) {
                    captureRing.readFramesOrSilence(dst, dstSampleOffset, frameCount);
                } else {
                    int neededStereo = frameCount * CANONICAL_CHANNELS;
                    if (capReadScratch.length < neededStereo) {
                        capReadScratch = new short[neededStereo];
                    }
                    captureRing.readFramesOrSilence(capReadScratch, 0, frameCount);
                    for (int i = 0; i < frameCount; i++) {
                        int mix = (capReadScratch[i * 2] + capReadScratch[i * 2 + 1]) >> 1;
                        dst[dstSampleOffset + i] = (short) mix;
                    }
                }
            } else {
                // Fractional linear resampler: 48 kHz stereo -> guest rate
                if (rate != capLastRate) {
                    capLastRate = rate;
                    capPhase = 0.0;
                    capPrimed = false;
                }
                double step = (double) CANONICAL_SAMPLE_RATE / (double) rate;
                if (!capPrimed) {
                    readOneCaptureFrameOrZero();
                    capCurL = capSingleFrame[0];
                    capCurR = capSingleFrame[1];
                    readOneCaptureFrameOrZero();
                    capNextL = capSingleFrame[0];
                    capNextR = capSingleFrame[1];
                    capPrimed = true;
                }
                for (int i = 0; i < frameCount; i++) {
                    while (capPhase >= 1.0) {
                        capPhase -= 1.0;
                        capCurL = capNextL;
                        capCurR = capNextR;
                        readOneCaptureFrameOrZero();
                        capNextL = capSingleFrame[0];
                        capNextR = capSingleFrame[1];
                    }
                    double f = capPhase;
                    short l = clampToShort(Math.round(capCurL + (capNextL - capCurL) * f));
                    short r = clampToShort(Math.round(capCurR + (capNextR - capCurR) * f));
                    if (channels == CANONICAL_CHANNELS) {
                        dst[dstSampleOffset + i * 2] = l;
                        dst[dstSampleOffset + i * 2 + 1] = r;
                    } else {
                        dst[dstSampleOffset + i] = (short) ((l + r) >> 1);
                    }
                    capPhase += step;
                }
            }
        }
        totalCaptureReadFrames.addAndGet(frameCount);
        return frameCount;
    }

    /**
     * Reads capture PCM directly into a guest DMA little-endian S16_LE byte buffer, silently
     * zero-filling on underrun or inactive capture.
     *
     * @return number of bytes written ({@code frameCount * channels * 2}), or {@code 0} on invalid
     *         arguments
     */
    public int readCaptureBytesLe(byte[] dstBytes, int byteOffset, int frameCount, int sampleRate, int channels) {
        if (dstBytes == null || byteOffset < 0 || frameCount <= 0 || (channels != 1 && channels != 2)) {
            return 0;
        }
        int totalSamples = frameCount * channels;
        int totalBytes = totalSamples * 2;
        if (byteOffset + totalBytes > dstBytes.length) {
            return 0;
        }
        short[] tmp = new short[totalSamples];
        int frames = readCaptureFrames(tmp, 0, frameCount, sampleRate, channels);
        int samples = frames * channels;
        int p = byteOffset;
        for (int i = 0; i < samples; i++) {
            short s = tmp[i];
            dstBytes[p++] = (byte) (s & 0xFF);
            dstBytes[p++] = (byte) ((s >>> 8) & 0xFF);
        }
        return samples * 2;
    }

    public int availableCaptureFrames() {
        return closed ? 0 : captureRing.availableFrames();
    }

    public long getTotalCapturePushedFrames() {
        return totalCapturePushedFrames.get();
    }

    public long getTotalCaptureReadFrames() {
        return totalCaptureReadFrames.get();
    }

    // -------------------------------------------------------------------------
    // Lifecycle: Reset & Close
    // -------------------------------------------------------------------------

    /**
     * Resets stream buffers, resampler phase, and DTX state while keeping the channel open and
     * retaining attached local downlink registrations.
     */
    public void reset() {
        this.playbackActive = false;
        this.captureActive = false;
        synchronized (playbackWriteLock) {
            playbackRing.clear();
            resetPlaybackResamplerLocked();
            playbackDtxIdle = true;
            lastPlaybackRms = 0.0f;
            lastPlaybackWriteNanos = 0L;
            consecutiveSilentFrames = DTX_SILENCE_FRAMES;
        }
        synchronized (captureReadLock) {
            captureRing.clear();
            resetCaptureResamplerLocked();
        }
        totalPlaybackFrames.set(0L);
        totalCapturePushedFrames.set(0L);
        totalCaptureReadFrames.set(0L);
    }

    /**
     * Permanently closes this audio host channel, deactivating streams, clearing ring buffers, and
     * detaching all local downlink targets.
     */
    public void close() {
        this.closed = true;
        this.playbackActive = false;
        this.captureActive = false;
        this.playbackDtxIdle = true;
        this.lastPlaybackRms = 0.0f;
        this.lastPlaybackWriteNanos = 0L;
        localDownlinkIds.clear();
        playbackRing.deactivate();
        captureRing.deactivate();
    }

    private void ensurePlaybackScratch(int minFrames) {
        int neededSamples = minFrames * CANONICAL_CHANNELS;
        if (pbScratch.length < neededSamples) {
            pbScratch = new short[neededSamples];
        }
    }

    private void resetPlaybackResamplerLocked() {
        pbPhase = 0.0;
        pbLastRate = CANONICAL_SAMPLE_RATE;
        pbPrevL = 0;
        pbPrevR = 0;
        pbHasPrev = false;
    }

    private void resetCaptureResamplerLocked() {
        capPhase = 0.0;
        capLastRate = CANONICAL_SAMPLE_RATE;
        capCurL = 0;
        capCurR = 0;
        capNextL = 0;
        capNextR = 0;
        capPrimed = false;
    }

    private void readOneCaptureFrameOrZero() {
        if (captureRing.readFrames(capSingleFrame, 0, 1) == 0) {
            capSingleFrame[0] = 0;
            capSingleFrame[1] = 0;
        }
    }

    private static int clampSampleRate(int sampleRate) {
        if (sampleRate < MIN_SAMPLE_RATE) {
            return MIN_SAMPLE_RATE;
        }
        if (sampleRate > MAX_SAMPLE_RATE) {
            return MAX_SAMPLE_RATE;
        }
        return sampleRate;
    }

    private static short clampToShort(long v) {
        if (v > 32767L) {
            return 32767;
        }
        if (v < -32768L) {
            return -32768;
        }
        return (short) v;
    }
}
