package com.ocriscv.audio;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.NativeLoader;

/**
 * Pure-common (dedicated-server-safe, zero client/LWJGL/{@code javax.sound} imports) JNI bridge to
 * the bundled C11 RFC 6716 Opus CELT 48 kHz 20 ms codec in {@code libocriscv_native.so} /
 * {@code ocriscv_native.dll}.
 *
 * <p>
 * Falls back gracefully when the native library is unavailable, disabled, or lacks audio symbols
 * (never throwing {@link UnsatisfiedLinkError} to callers), allowing callers to fall back cleanly
 * to {@link ImaAdpcmCodec}.
 */
public final class NativeAudioBridge {

    public static final int SAMPLE_RATE = 48000;
    public static final int FRAME_SAMPLES = 960;
    public static final int MIN_CHANNELS = 1;
    public static final int MAX_CHANNELS = 2;
    public static final int MIN_BITRATE_BPS = 16000;
    public static final int MAX_BITRATE_BPS = 510000;
    public static final int DEFAULT_MONO_BITRATE_BPS = 64000;
    public static final int DEFAULT_STEREO_BITRATE_BPS = 96000;
    public static final int MAX_PACKET_BYTES = 1275;

    public static final int ERR_INVALID_ARG = -1;
    public static final int ERR_NOMEM = -2;
    public static final int ERR_BUF_SMALL = -3;
    public static final int ERR_BITSTREAM = -4;
    public static final int ERR_UNSUPPORTED = -5;

    private static volatile boolean probeAttempted;
    private static volatile boolean opusAvailable;
    private static volatile int opusVersion;

    private NativeAudioBridge() {}

    /**
     * Returns {@code true} if the native C11 RFC 6716 Opus CELT codec is loaded and operational.
     * Returns {@code false} gracefully when native acceleration is disabled or unavailable so
     * callers can fall back cleanly to {@link ImaAdpcmCodec}.
     */
    public static boolean isOpusAvailable() {
        if (!OcRiscVConfig.enableNativeAccelerator) {
            return false;
        }
        if (!probeAttempted) {
            synchronized (NativeAudioBridge.class) {
                if (!probeAttempted) {
                    boolean ok = false;
                    int version = 0;
                    try {
                        if (NativeLoader.isAvailable()) {
                            version = nativeGetVersion();
                            ok = version >= 1;
                        }
                    } catch (Throwable t) {
                        ok = false;
                        version = 0;
                        OcRiscVMod.LOG.debug(
                            "Native Opus audio bridge unavailable; falling back to IMA-ADPCM: {}",
                            t.toString());
                    } finally {
                        opusVersion = version;
                        opusAvailable = ok;
                        probeAttempted = true;
                    }
                }
            }
        }
        return opusAvailable;
    }

    /**
     * Returns the native Opus codec ABI version ({@code >= 1}) if available, or {@code 0}
     * otherwise.
     */
    public static int getVersion() {
        return isOpusAvailable() ? opusVersion : 0;
    }

    /**
     * Creates a native Opus CELT 48 kHz 20 ms encoder handle, or returns {@code 0L} if unavailable
     * or arguments are invalid.
     */
    public static long createEncoder(int sampleRate, int channels, int bitrateBps) {
        if (!isOpusAvailable() || sampleRate != SAMPLE_RATE || channels < MIN_CHANNELS || channels > MAX_CHANNELS) {
            return 0L;
        }
        int clampedBitrate = bitrateBps;
        if (clampedBitrate <= 0) {
            clampedBitrate = (channels == 1) ? DEFAULT_MONO_BITRATE_BPS : DEFAULT_STEREO_BITRATE_BPS;
        } else if (clampedBitrate < MIN_BITRATE_BPS) {
            clampedBitrate = MIN_BITRATE_BPS;
        } else if (clampedBitrate > MAX_BITRATE_BPS) {
            clampedBitrate = MAX_BITRATE_BPS;
        }
        try {
            return nativeCreateEncoder(sampleRate, channels, clampedBitrate);
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * Destroys a native Opus encoder handle (safe no-op if {@code handle == 0L}).
     */
    public static void destroyEncoder(long handle) {
        if (handle == 0L || !opusAvailable) {
            return;
        }
        try {
            nativeDestroyEncoder(handle);
        } catch (Throwable ignored) {}
    }

    /**
     * Encodes one interleaved S16_LE PCM frame ({@code frameSamplesPerCh == 960} at 48 kHz) into
     * {@code outBuf[outOffset .. outOffset + outMaxLen - 1]}.
     *
     * @return encoded RFC 6716 Opus packet byte length ({@code > 0}), or a negative {@code ERR_*}
     *         code on error
     */
    public static int encodeFrame(long handle, short[] pcmIn, int pcmOffset, int frameSamplesPerCh, byte[] outBuf,
        int outOffset, int outMaxLen) {
        if (handle == 0L || pcmIn == null || outBuf == null || pcmOffset < 0 || frameSamplesPerCh <= 0
            || outOffset < 0 || outMaxLen <= 0 || outOffset > outBuf.length || outMaxLen > outBuf.length - outOffset
            || !isOpusAvailable()) {
            return ERR_INVALID_ARG;
        }
        try {
            return nativeEncodeFrame(handle, pcmIn, pcmOffset, frameSamplesPerCh, outBuf, outOffset, outMaxLen);
        } catch (Throwable t) {
            return ERR_UNSUPPORTED;
        }
    }

    /**
     * Convenience overload encoding from offset 0 into {@code outBuf}.
     */
    public static int encodeFrame(long handle, short[] pcmIn, int frameSamplesPerCh, byte[] outBuf) {
        if (outBuf == null) {
            return ERR_INVALID_ARG;
        }
        return encodeFrame(handle, pcmIn, 0, frameSamplesPerCh, outBuf, 0, outBuf.length);
    }

    /**
     * Creates a native Opus CELT 48 kHz decoder handle, or returns {@code 0L} if unavailable or
     * arguments are invalid.
     */
    public static long createDecoder(int sampleRate, int channels) {
        if (!isOpusAvailable() || sampleRate != SAMPLE_RATE || channels < MIN_CHANNELS || channels > MAX_CHANNELS) {
            return 0L;
        }
        try {
            return nativeCreateDecoder(sampleRate, channels);
        } catch (Throwable t) {
            return 0L;
        }
    }

    /**
     * Destroys a native Opus decoder handle (safe no-op if {@code handle == 0L}).
     */
    public static void destroyDecoder(long handle) {
        if (handle == 0L || !opusAvailable) {
            return;
        }
        try {
            nativeDestroyDecoder(handle);
        } catch (Throwable ignored) {}
    }

    /**
     * Decodes one RFC 6716 Opus CELT packet into interleaved S16_LE PCM
     * {@code pcmOut[pcmOffset ..]}. Passing {@code inBuf == null} or {@code inLen == 0} invokes
     * smooth Packet Loss Concealment (PLC).
     *
     * @return decoded samples per channel ({@code > 0}), or a negative {@code ERR_*} code on error
     */
    public static int decodeFrame(long handle, byte[] inBuf, int inOffset, int inLen, short[] pcmOut, int pcmOffset,
        int maxSamplesPerCh) {
        if (handle == 0L || pcmOut == null || pcmOffset < 0 || maxSamplesPerCh <= 0 || inLen < 0
            || !isOpusAvailable()) {
            return ERR_INVALID_ARG;
        }
        if (inBuf != null && inLen > 0) {
            if (inOffset < 0 || inOffset > inBuf.length || inLen > inBuf.length - inOffset) {
                return ERR_INVALID_ARG;
            }
        }
        try {
            return nativeDecodeFrame(handle, inBuf, inOffset, inLen, pcmOut, pcmOffset, maxSamplesPerCh);
        } catch (Throwable t) {
            return ERR_UNSUPPORTED;
        }
    }

    /**
     * Invokes native Packet Loss Concealment (PLC) for one lost frame.
     */
    public static int decodePlc(long handle, short[] pcmOut, int pcmOffset, int maxSamplesPerCh) {
        return decodeFrame(handle, null, 0, 0, pcmOut, pcmOffset, maxSamplesPerCh);
    }

    private static native int nativeGetVersion();

    private static native long nativeCreateEncoder(int sampleRate, int channels, int bitrateBps);

    private static native void nativeDestroyEncoder(long handle);

    private static native int nativeEncodeFrame(long handle, short[] pcmIn, int pcmOffset, int frameSamplesPerCh,
        byte[] outBuf, int outOffset, int outMaxLen);

    private static native long nativeCreateDecoder(int sampleRate, int channels);

    private static native void nativeDestroyDecoder(long handle);

    private static native int nativeDecodeFrame(long handle, byte[] inBuf, int inOffset, int inLen, short[] pcmOut,
        int pcmOffset, int maxSamplesPerCh);
}
