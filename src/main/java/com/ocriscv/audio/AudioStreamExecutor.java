package com.ocriscv.audio;

import java.io.Closeable;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;

/**
 * Bounded daemon worker pool and per-host encode-once fan-out engine for multiplayer audio
 * streaming (RFC 6716 Opus CELT primary + stateless 4-bit IMA-ADPCM pure-Java fallback).
 *
 * <p>
 * Guarantees that for every active audio host and 20 ms ({@code 960}-sample) PCM frame, Opus /
 * ADPCM encoding executes AT MOST ONCE per needed channel layout (1 stereo stream for remote
 * Headphones + 1 mono downmix stream for remote 3D Speakers), fanning out identical encoded bytes
 * to all remote listeners with zero redundant CPU work.
 *
 * <p>
 * Strictly dedicated-server safe (zero client, LWJGL, or {@code javax.sound} imports).
 */
public final class AudioStreamExecutor {

    public static final int FRAME_SAMPLES = AudioHostChannel.PACKET_FRAME_SAMPLES; // 960

    private static final int WORK_QUEUE_CAPACITY = 128;
    private static final long SHUTDOWN_AWAIT_MS = 500L;

    private static final Object POOL_LOCK = new Object();
    private static final AtomicInteger THREAD_COUNTER = new AtomicInteger(0);
    private static ThreadPoolExecutor executor;

    private AudioStreamExecutor() {}

    /**
     * Encoded output for one 20 ms canonical 48 kHz audio frame from a single VM host, shared across
     * all remote listeners subscribed to that host.
     */
    public static final class EncodedHostFrame {

        public final byte[] stereoOpus;
        public final byte[] monoOpus;
        public final byte[] stereoAdpcm;
        public final byte[] monoAdpcm;

        public EncodedHostFrame(byte[] stereoOpus, byte[] monoOpus, byte[] stereoAdpcm, byte[] monoAdpcm) {
            this.stereoOpus = stereoOpus;
            this.monoOpus = monoOpus;
            this.stereoAdpcm = stereoAdpcm;
            this.monoAdpcm = monoAdpcm;
        }
    }

    /**
     * Per-host reusable encoder context owning native Opus stereo/mono encoder handles and scratch
     * buffers. Must be closed via {@link #close()} when the host stops or unregisters.
     */
    public static final class HostEncoderContext implements Closeable {

        private long stereoOpusHandle;
        private int stereoBitrateBps;
        private long monoOpusHandle;
        private int monoBitrateBps;
        private boolean closed;

        private final short[] monoDownmixBuf = new short[FRAME_SAMPLES];
        private final byte[] opusOutScratch = new byte[NativeAudioBridge.MAX_PACKET_BYTES];
        private final byte[] adpcmStereoScratch = new byte[ImaAdpcmCodec.STEREO_FRAME_BYTES];
        private final byte[] adpcmMonoScratch = new byte[ImaAdpcmCodec.MONO_FRAME_BYTES];

        private final AtomicLong stereoOpusEncodes = new AtomicLong();
        private final AtomicLong monoOpusEncodes = new AtomicLong();
        private final AtomicLong stereoAdpcmEncodes = new AtomicLong();
        private final AtomicLong monoAdpcmEncodes = new AtomicLong();

        /**
         * Encodes a single 20 ms ({@code 960}-frame) 48 kHz stereo PCM buffer AT MOST ONCE per
         * requested wire format for zero-duplication fan-out.
         */
        public synchronized EncodedHostFrame encodeOnce(short[] stereoPcm960, boolean needStereoOpus,
            boolean needMonoOpus, boolean needStereoAdpcm, boolean needMonoAdpcm) {
            if (closed || stereoPcm960 == null || stereoPcm960.length < FRAME_SAMPLES * 2) {
                return new EncodedHostFrame(null, null, null, null);
            }
            boolean opusAvail = NativeAudioBridge.isOpusAvailable();
            boolean effStereoOpus = needStereoOpus && opusAvail;
            boolean effMonoOpus = needMonoOpus && opusAvail;
            boolean effStereoAdpcm = needStereoAdpcm || (needStereoOpus && !opusAvail);
            boolean effMonoAdpcm = needMonoAdpcm || (needMonoOpus && !opusAvail);

            byte[] stereoOpusBytes = null;
            byte[] monoOpusBytes = null;
            byte[] stereoAdpcmBytes = null;
            byte[] monoAdpcmBytes = null;

            if (effStereoOpus) {
                int targetBps = OcRiscVConfig.getAudioOpusStereoBitrateBps();
                if (stereoOpusHandle == 0L || stereoBitrateBps != targetBps) {
                    if (stereoOpusHandle != 0L) {
                        NativeAudioBridge.destroyEncoder(stereoOpusHandle);
                        stereoOpusHandle = 0L;
                    }
                    stereoOpusHandle = NativeAudioBridge
                        .createEncoder(AudioHostChannel.CANONICAL_SAMPLE_RATE, 2, targetBps);
                    stereoBitrateBps = targetBps;
                }
                if (stereoOpusHandle != 0L) {
                    int n = NativeAudioBridge
                        .encodeFrame(stereoOpusHandle, stereoPcm960, 0, FRAME_SAMPLES, opusOutScratch, 0,
                            opusOutScratch.length);
                    if (n > 0) {
                        stereoOpusBytes = Arrays.copyOf(opusOutScratch, n);
                        stereoOpusEncodes.incrementAndGet();
                    }
                }
                if (stereoOpusBytes == null) {
                    effStereoAdpcm = true;
                }
            }

            if (effStereoAdpcm) {
                int n = ImaAdpcmCodec.encodeFrame(stereoPcm960, 0, FRAME_SAMPLES, 2, adpcmStereoScratch, 0);
                if (n > 0) {
                    stereoAdpcmBytes = Arrays.copyOf(adpcmStereoScratch, n);
                    stereoAdpcmEncodes.incrementAndGet();
                }
            }

            if (effMonoOpus || effMonoAdpcm) {
                downmixStereoToMono(stereoPcm960, 0, monoDownmixBuf, 0, FRAME_SAMPLES);
            }

            if (effMonoOpus) {
                int targetBps = OcRiscVConfig.getAudioOpusMonoBitrateBps();
                if (monoOpusHandle == 0L || monoBitrateBps != targetBps) {
                    if (monoOpusHandle != 0L) {
                        NativeAudioBridge.destroyEncoder(monoOpusHandle);
                        monoOpusHandle = 0L;
                    }
                    monoOpusHandle = NativeAudioBridge
                        .createEncoder(AudioHostChannel.CANONICAL_SAMPLE_RATE, 1, targetBps);
                    monoBitrateBps = targetBps;
                }
                if (monoOpusHandle != 0L) {
                    int n = NativeAudioBridge
                        .encodeFrame(monoOpusHandle, monoDownmixBuf, 0, FRAME_SAMPLES, opusOutScratch, 0,
                            opusOutScratch.length);
                    if (n > 0) {
                        monoOpusBytes = Arrays.copyOf(opusOutScratch, n);
                        monoOpusEncodes.incrementAndGet();
                    }
                }
                if (monoOpusBytes == null) {
                    effMonoAdpcm = true;
                }
            }

            if (effMonoAdpcm) {
                int n = ImaAdpcmCodec.encodeFrame(monoDownmixBuf, 0, FRAME_SAMPLES, 1, adpcmMonoScratch, 0);
                if (n > 0) {
                    monoAdpcmBytes = Arrays.copyOf(adpcmMonoScratch, n);
                    monoAdpcmEncodes.incrementAndGet();
                }
            }

            return new EncodedHostFrame(stereoOpusBytes, monoOpusBytes, stereoAdpcmBytes, monoAdpcmBytes);
        }

        public long getStereoOpusEncodes() {
            return stereoOpusEncodes.get();
        }

        public long getMonoOpusEncodes() {
            return monoOpusEncodes.get();
        }

        public long getStereoAdpcmEncodes() {
            return stereoAdpcmEncodes.get();
        }

        public long getMonoAdpcmEncodes() {
            return monoAdpcmEncodes.get();
        }

        @Override
        public synchronized void close() {
            closed = true;
            if (stereoOpusHandle != 0L) {
                NativeAudioBridge.destroyEncoder(stereoOpusHandle);
                stereoOpusHandle = 0L;
            }
            if (monoOpusHandle != 0L) {
                NativeAudioBridge.destroyEncoder(monoOpusHandle);
                monoOpusHandle = 0L;
            }
        }
    }

    public static void downmixStereoToMono(short[] stereoIn, int inOffset, short[] monoOut, int outOffset,
        int frameCount) {
        for (int i = 0; i < frameCount; i++) {
            int l = stereoIn[inOffset + i * 2];
            int r = stereoIn[inOffset + i * 2 + 1];
            monoOut[outOffset + i] = (short) ((l + r) >> 1);
        }
    }

    public static int computeWorkerCount() {
        int cpus = Runtime.getRuntime()
            .availableProcessors();
        return Math.min(2, Math.max(1, cpus / 2));
    }

    private static ThreadPoolExecutor getOrCreateLocked() {
        if (executor == null || executor.isShutdown() || executor.isTerminated()) {
            int threads = computeWorkerCount();
            executor = new ThreadPoolExecutor(
                threads,
                threads,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(WORK_QUEUE_CAPACITY),
                new ThreadFactory() {

                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "ocriscv-audio-enc-" + THREAD_COUNTER.incrementAndGet());
                        t.setDaemon(true);
                        t.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy());
            executor.allowCoreThreadTimeOut(true);
        }
        return executor;
    }

    public static boolean submit(final Runnable task) {
        if (task == null) {
            return false;
        }
        synchronized (POOL_LOCK) {
            ThreadPoolExecutor pool = getOrCreateLocked();
            try {
                pool.execute(new Runnable() {

                    @Override
                    public void run() {
                        try {
                            task.run();
                        } catch (Throwable t) {
                            OcRiscVMod.LOG.warn("Unhandled error in audio stream encoder worker", t);
                        }
                    }
                });
                return true;
            } catch (RuntimeException rejected) {
                return false;
            }
        }
    }

    public static void shutdown() {
        ThreadPoolExecutor toStop;
        synchronized (POOL_LOCK) {
            toStop = executor;
            executor = null;
        }
        if (toStop != null) {
            toStop.shutdownNow();
            try {
                toStop.awaitTermination(SHUTDOWN_AWAIT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ie) {
                Thread.currentThread()
                    .interrupt();
            }
        }
    }
}
