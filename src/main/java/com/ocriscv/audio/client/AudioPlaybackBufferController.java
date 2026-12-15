package com.ocriscv.audio.client;

import java.util.Arrays;

import com.ocriscv.audio.AudioDirectRingBuffer;
import com.ocriscv.audio.AudioHostChannel;

/**
 * Pure-Java, headless playback queue, prebuffer/re-prebuffer, micro-pitch drift-tracking,
 * overlap-add crossfade, and anti-click state machine used by {@link AudioClientEngine}.
 *
 * <p>
 * Kept strictly free of LWJGL, OpenAL, Paulscode, and Minecraft client imports so the exact
 * production jitter/stall/drift/fade/crossfade logic can be verified empirically in headless JUnit
 * tests.
 */
public final class AudioPlaybackBufferController {

    public static final int FRAME_SAMPLES = AudioHostChannel.PACKET_FRAME_SAMPLES; // 960 (20 ms @ 48 kHz)
    public static final int BUFFERS_PER_STREAM = 24; // 480 ms OpenAL buffer pool
    public static final int PREBUFFER_FRAMES_LOCAL = 5; // 100 ms singleplayer cushion
    public static final int PREBUFFER_FRAMES_REMOTE = 7; // 140 ms multiplayer jitter cushion
    public static final int MAX_QUEUED_BUFFERS = 16; // 320 ms OpenAL queue cap
    public static final int MAX_CONSECUTIVE_PLAY_FAILURES = 3;
    public static final long STALE_TAIL_AUTO_DRAIN_NANOS = 250_000_000L; // 250 ms without new packet -> flush short tail

    /** Extreme total buffered backlog (> 400 ms) triggering smooth 5 ms overlap-add trim. */
    public static final int EXTREME_OVERRUN_TOTAL_FRAMES = 20 * FRAME_SAMPLES;

    /** Smooth 3 ms (144-sample @ 48 kHz) half-cosine anti-click fade-in / fade-out length. */
    public static final int FADE_IN_SAMPLES = 144;
    public static final int FADE_OUT_SAMPLES = 144;

    /** Smooth 5 ms (240-sample @ 48 kHz) overlap-add crossfade length for extreme overrun trims. */
    public static final int CROSSFADE_SAMPLES = 240;

    /** Gentle ±0.8% (~±14 cents) micro-pitch bounds absorbing ±200+ ppm clock drift cleanly. */
    public static final float MIN_PITCH = 0.992f;
    public static final float MAX_PITCH = 1.008f;
    public static final float PITCH_DEADBAND_BUFFERS = 0.35f;
    public static final float PITCH_GAIN_PER_BUFFER = 0.0015f;
    public static final float PITCH_SLEW_PER_PUMP = 0.0005f;
    public static final float FILL_SMOOTH_ALPHA = 0.016f;

    private final int outChannels;
    private final short[] crossfadeTail;
    private final short[] trimScratch;

    private boolean startedPlaying;
    private boolean needFadeIn = true;
    private float smoothedFillBuffers;
    private boolean fillInitialized;
    private float currentPitch = 1.0f;
    private boolean pendingCrossfade;

    // Diagnostics / test telemetry
    private long underrunCount;
    private long smoothOverrunTrims;
    private long smoothTrimmedFrames;
    private long fadeInsApplied;
    private long fadeOutsApplied;

    public AudioPlaybackBufferController(int outChannels) {
        if (outChannels != 1 && outChannels != 2) {
            throw new IllegalArgumentException("outChannels must be 1 or 2, got " + outChannels);
        }
        this.outChannels = outChannels;
        this.crossfadeTail = new short[CROSSFADE_SAMPLES * outChannels];
        this.trimScratch = new short[FRAME_SAMPLES * outChannels];
    }

    public static int getTargetPrebuffer(boolean localDirect) {
        return localDirect ? PREBUFFER_FRAMES_LOCAL : PREBUFFER_FRAMES_REMOTE;
    }

    /**
     * Resets transient playback state (called on OpenAL source creation or context reload drop).
     */
    public void reset() {
        startedPlaying = false;
        needFadeIn = true;
        smoothedFillBuffers = 0.0f;
        fillInitialized = false;
        currentPitch = 1.0f;
        pendingCrossfade = false;
    }

    /**
     * Inspects the OpenAL source playing state immediately after unqueuing processed buffers and
     * BEFORE uploading fresh buffers.
     *
     * <p>
     * If an active ({@code startedPlaying && !draining}) source hits {@code AL_STOPPED} (underrun),
     * resets {@code startedPlaying = false} and arms a 3 ms half-cosine fade-in so playback
     * cleanly re-prebuffers back to target cushion instead of entering a 1-buffer crackle loop.
     *
     * @return {@code true} iff an underrun transition was detected
     */
    public boolean onSourceStateObserved(boolean isPlaying, boolean draining, int queuedBuffers) {
        if (startedPlaying && !draining && !isPlaying) {
            underrunCount++;
            startedPlaying = false;
            needFadeIn = true;
            fillInitialized = false;
            currentPitch = 1.0f;
            return true;
        }
        return false;
    }

    /**
     * Smoothly trims extreme overrun backlogs ({@code > 400 ms} total buffered across OpenAL +
     * {@code pcmQueue}) while capturing a 5 ms (240-sample) tail from the old waveform head so the
     * next buffer uploaded performs a click-free half-cosine overlap-add crossfade instead of a
     * violent {@code pcmQueue.clear()}.
     *
     * @return number of excess frames trimmed (0 if within normal bounds)
     */
    public int trimExtremeOverrunIfNeeded(AudioDirectRingBuffer pcmQueue, int queuedBuffers, boolean localDirect,
        boolean draining) {
        if (draining || pcmQueue == null) {
            return 0;
        }
        int avail = pcmQueue.availableFrames();
        int totalFrames = queuedBuffers * FRAME_SAMPLES + avail;
        if (totalFrames <= EXTREME_OVERRUN_TOTAL_FRAMES) {
            return 0;
        }
        int targetTotalBuffers = getTargetPrebuffer(localDirect) + 2;
        int targetKeepInQueue = Math.max(FRAME_SAMPLES, (targetTotalBuffers - queuedBuffers) * FRAME_SAMPLES);
        int toSkip = avail - targetKeepInQueue;
        if (toSkip < FRAME_SAMPLES || avail < CROSSFADE_SAMPLES + FRAME_SAMPLES) {
            return 0;
        }

        int skipped = 0;
        if (!pendingCrossfade) {
            int gotTail = pcmQueue.readFrames(crossfadeTail, 0, CROSSFADE_SAMPLES);
            if (gotTail == CROSSFADE_SAMPLES) {
                pendingCrossfade = true;
                toSkip -= CROSSFADE_SAMPLES;
            }
        }
        while (toSkip > 0 && pcmQueue.availableFrames() > targetKeepInQueue) {
            int maxRemovable = pcmQueue.availableFrames() - targetKeepInQueue;
            int chunk = Math.min(FRAME_SAMPLES, Math.min(toSkip, maxRemovable));
            if (chunk <= 0) {
                break;
            }
            int got = pcmQueue.readFrames(trimScratch, 0, chunk);
            if (got <= 0) {
                break;
            }
            toSkip -= got;
            skipped += got;
        }
        if (skipped > 0) {
            smoothOverrunTrims++;
            smoothTrimmedFrames += skipped;
            smoothedFillBuffers = (float) queuedBuffers + ((float) pcmQueue.availableFrames() / (float) FRAME_SAMPLES);
            fillInitialized = true;
        }
        return skipped;
    }

    /**
     * Reads the next 20 ms ({@link #FRAME_SAMPLES}) buffer (or draining partial tail) from
     * {@code pcmQueue} into {@code frameOut}, applying any pending 5 ms overlap-add crossfade,
     * 3 ms half-cosine fade-in on start/re-prebuffer recovery, and 3 ms half-cosine fade-out on
     * partial draining tails before zero-padding.
     *
     * @return {@link #FRAME_SAMPLES} if a buffer is ready to upload to OpenAL, or {@code 0}
     */
    public int prepareNextBuffer(AudioDirectRingBuffer pcmQueue, short[] frameOut, int queuedBuffers,
        boolean draining) {
        if (pcmQueue == null || frameOut == null) {
            return 0;
        }
        int avail = pcmQueue.availableFrames();
        if (avail >= FRAME_SAMPLES) {
            int got = pcmQueue.readFrames(frameOut, 0, FRAME_SAMPLES);
            if (got <= 0) {
                return 0;
            }
            applyPendingCrossfadeAndFadeIn(frameOut, got, queuedBuffers);
            if (got < FRAME_SAMPLES) {
                applyFadeOutInPlace(frameOut, got, outChannels);
                fadeOutsApplied++;
                Arrays.fill(frameOut, got * outChannels, FRAME_SAMPLES * outChannels, (short) 0);
            }
            return FRAME_SAMPLES;
        }
        if (draining && avail > 0) {
            int got = pcmQueue.readFrames(frameOut, 0, avail);
            if (got <= 0) {
                return 0;
            }
            applyPendingCrossfadeAndFadeIn(frameOut, got, queuedBuffers);
            applyFadeOutInPlace(frameOut, got, outChannels);
            fadeOutsApplied++;
            if (got < FRAME_SAMPLES) {
                Arrays.fill(frameOut, got * outChannels, FRAME_SAMPLES * outChannels, (short) 0);
            }
            return FRAME_SAMPLES;
        }
        return 0;
    }

    private void applyPendingCrossfadeAndFadeIn(short[] frameOut, int validFrames, int queuedBuffers) {
        if (pendingCrossfade) {
            int xfadeLen = Math.min(CROSSFADE_SAMPLES, validFrames);
            applyCrossfadeInPlace(crossfadeTail, frameOut, xfadeLen, outChannels);
            pendingCrossfade = false;
        }
        if (!startedPlaying && queuedBuffers == 0 && needFadeIn) {
            applyFadeInInPlace(frameOut, validFrames, outChannels);
            needFadeIn = false;
            fadeInsApplied++;
        }
    }

    /**
     * Decides whether OpenAL playback should be started/resumed now. Requires reaching the target
     * prebuffer cushion ({@code 5} local = 100 ms, {@code 6} remote = 120 ms) on both initial start
     * and post-underrun recovery, unless {@code draining} is active with remaining queued frames.
     */
    public boolean shouldStartOrResumePlayback(boolean isPlaying, boolean draining, int queuedBuffers,
        boolean localDirect) {
        if (isPlaying || queuedBuffers <= 0) {
            return false;
        }
        int prebuf = getTargetPrebuffer(localDirect);
        if (draining || queuedBuffers >= prebuf) {
            startedPlaying = true;
            // Anchor smoothed fill to steady-state operating point (prebuf unplayed + ~0.5 playing + ~0.5 filling)
            smoothedFillBuffers = (float) prebuf + 1.0f;
            fillInitialized = true;
            return true;
        }
        return false;
    }

    /**
     * Computes a gently low-pass-filtered, slew-rate-limited micro-pitch factor in
     * {@code [0.992f, 1.008f]} based on total buffered fill ({@code queuedBuffers + pcmQueue})
     * relative to the target prebuffer cushion, absorbing ±200+ ppm clock drift and catch-up bursts
     * without dropping frames or underrunning.
     */
    public float updateMicroPitch(int queuedBuffers, int pcmQueueAvailFrames, boolean localDirect, boolean draining,
        boolean isPlaying) {
        float desired = 1.0f;
        if (!draining && isPlaying) {
            // AL_BUFFERS_QUEUED includes the partially consumed currently-playing buffer (~0.5 buf)
            // and pcmQueue holds the currently accumulating 20 ms frame (~0.5 buf), so maintaining
            // prebuf full unplayed buffers corresponds to (prebuf + 1.0f) total reported buffers.
            float target = (float) getTargetPrebuffer(localDirect) + 1.0f;
            float totalBuffers = (float) queuedBuffers + ((float) pcmQueueAvailFrames / (float) FRAME_SAMPLES);
            if (!fillInitialized) {
                smoothedFillBuffers = totalBuffers;
                fillInitialized = true;
            } else {
                smoothedFillBuffers += FILL_SMOOTH_ALPHA * (totalBuffers - smoothedFillBuffers);
            }
            float err = smoothedFillBuffers - target;
            if (err > PITCH_DEADBAND_BUFFERS) {
                desired = 1.0f + (err - PITCH_DEADBAND_BUFFERS) * PITCH_GAIN_PER_BUFFER;
            } else if (err < -PITCH_DEADBAND_BUFFERS) {
                desired = 1.0f + (err + PITCH_DEADBAND_BUFFERS) * PITCH_GAIN_PER_BUFFER;
            }
            if (desired > MAX_PITCH) {
                desired = MAX_PITCH;
            } else if (desired < MIN_PITCH) {
                desired = MIN_PITCH;
            }
        }
        float delta = desired - currentPitch;
        if (delta > PITCH_SLEW_PER_PUMP) {
            currentPitch += PITCH_SLEW_PER_PUMP;
        } else if (delta < -PITCH_SLEW_PER_PUMP) {
            currentPitch -= PITCH_SLEW_PER_PUMP;
        } else {
            currentPitch = desired;
        }
        return currentPitch;
    }

    /** Applies a smooth 3 ms (144-sample) half-cosine fade-in ({@code 0 -> 1}) in place. */
    public static void applyFadeInInPlace(short[] pcm, int validFrames, int channels) {
        if (pcm == null || validFrames <= 0 || channels <= 0) {
            return;
        }
        int fadeFrames = Math.min(FADE_IN_SAMPLES, validFrames);
        for (int i = 0; i < fadeFrames; i++) {
            double gain = 0.5 * (1.0 - Math.cos(Math.PI * (double) i / (double) fadeFrames));
            int base = i * channels;
            for (int c = 0; c < channels; c++) {
                pcm[base + c] = clampToShort(Math.round(pcm[base + c] * gain));
            }
        }
    }

    /** Applies a smooth 3 ms (144-sample) half-cosine fade-out ({@code 1 -> 0}) in place. */
    public static void applyFadeOutInPlace(short[] pcm, int validFrames, int channels) {
        if (pcm == null || validFrames <= 0 || channels <= 0) {
            return;
        }
        int fadeFrames = Math.min(FADE_OUT_SAMPLES, validFrames);
        int startFrame = validFrames - fadeFrames;
        for (int i = 0; i < fadeFrames; i++) {
            double gain = 0.5 * (1.0 + Math.cos(Math.PI * (double) (i + 1) / (double) fadeFrames));
            int base = (startFrame + i) * channels;
            for (int c = 0; c < channels; c++) {
                pcm[base + c] = clampToShort(Math.round(pcm[base + c] * gain));
            }
        }
    }

    /** Applies a smooth 5 ms (240-sample) half-cosine overlap-add crossfade ({@code oldTail -> dst}). */
    public static void applyCrossfadeInPlace(short[] oldTail, short[] dst, int crossfadeFrames, int channels) {
        if (oldTail == null || dst == null || crossfadeFrames <= 0 || channels <= 0) {
            return;
        }
        for (int i = 0; i < crossfadeFrames; i++) {
            double alpha = 0.5 * (1.0 - Math.cos(Math.PI * (double) (i + 1) / (double) crossfadeFrames));
            double inv = 1.0 - alpha;
            int base = i * channels;
            for (int c = 0; c < channels; c++) {
                double blended = oldTail[base + c] * inv + dst[base + c] * alpha;
                dst[base + c] = clampToShort(Math.round(blended));
            }
        }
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

    /**
     * Pure-Java OpenAL health check deciding whether an active stream's OpenAL source &amp; buffer
     * pool must be automatically recreated (self-healing equivalent to GTNH "Refresh Audio"):
     * <ul>
     * <li>{@code !isValidSource}: source invalidated by OpenAL context/Paulscode/SoundPhysics reload.</li>
     * <li>{@code queued < 0 || queued + freeCount != totalBuffers}: buffer-ID accounting drift/leak.</li>
     * <li>{@code consecutivePlayFailures >= MAX_CONSECUTIVE_PLAY_FAILURES}: OpenAL failed to start playback.</li>
     * </ul>
     */
    public static boolean shouldAutoHealOpenAlSource(boolean isValidSource, int queuedBuffers, int freeBufferCount,
        int totalBuffers, int consecutivePlayFailures) {
        if (!isValidSource) {
            return true;
        }
        if (queuedBuffers < 0 || freeBufferCount < 0 || (queuedBuffers + freeBufferCount) != totalBuffers) {
            return true;
        }
        return consecutivePlayFailures >= MAX_CONSECUTIVE_PLAY_FAILURES;
    }

    /**
     * Returns {@code true} when a stopped, non-draining stream still holds buffered audio
     * ({@code queued > 0} or {@code pcmFrames > 0}) and no new audio packet has arrived for at least
     * {@link #STALE_TAIL_AUTO_DRAIN_NANOS}, ensuring short clips or delayed {@code SILENCE_END}
     * tails are flushed and played instead of sitting silent below the prebuffer threshold.
     */
    public static boolean shouldAutoDrainStaleTail(boolean isPlaying, boolean draining, int queuedBuffers,
        int pcmQueueAvailFrames, long elapsedSinceLastAudioNanos) {
        if (isPlaying || draining) {
            return false;
        }
        if (queuedBuffers <= 0 && pcmQueueAvailFrames <= 0) {
            return false;
        }
        return elapsedSinceLastAudioNanos >= STALE_TAIL_AUTO_DRAIN_NANOS;
    }

    public boolean isStartedPlaying() {
        return startedPlaying;
    }

    public boolean isNeedFadeIn() {
        return needFadeIn;
    }

    public boolean isPendingCrossfade() {
        return pendingCrossfade;
    }

    public float getCurrentPitch() {
        return currentPitch;
    }

    public float getSmoothedFillBuffers() {
        return smoothedFillBuffers;
    }

    public long getUnderrunCount() {
        return underrunCount;
    }

    public long getSmoothOverrunTrims() {
        return smoothOverrunTrims;
    }

    public long getSmoothTrimmedFrames() {
        return smoothTrimmedFrames;
    }

    public long getFadeInsApplied() {
        return fadeInsApplied;
    }

    public long getFadeOutsApplied() {
        return fadeOutsApplied;
    }
}
