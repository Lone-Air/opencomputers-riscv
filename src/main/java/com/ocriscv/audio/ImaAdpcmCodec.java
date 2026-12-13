package com.ocriscv.audio;

import java.util.Arrays;

/**
 * Pure-Java 4-bit IMA-ADPCM fallback audio codec for 48 kHz mono and stereo PCM streams.
 *
 * <p>
 * Designed as a stateless per-frame fallback when {@link NativeAudioBridge#isOpusAvailable()} is
 * {@code false}: every encoded frame carries its own little-endian 16-bit predictor and step-index
 * header per channel so dropped Netty/UDP audio packets never accumulate decoder drift.
 *
 * <p>
 * Canonical 20 ms (960 samples/ch) wire sizes:
 * <ul>
 * <li>Mono (1 ch): {@code 4} B header + {@code 480} B payload = {@code 484} bytes.</li>
 * <li>Stereo (2 ch): {@code 8} B header + {@code 960} B payload = {@code 968} bytes.</li>
 * </ul>
 */
public final class ImaAdpcmCodec {

    public static final int SAMPLE_RATE = 48000;
    public static final int FRAME_SAMPLES = 960;
    public static final int HEADER_BYTES_PER_CH = 4;
    public static final int MONO_FRAME_BYTES = 484;
    public static final int STEREO_FRAME_BYTES = 968;

    private static final int MAX_STEP_INDEX = 88;

    private static final int[] INDEX_TABLE = { -1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8 };

    private static final int[] STEP_TABLE = { 7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41,
        45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408,
        449, 494, 544, 598, 658, 724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749,
        3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289,
        16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767 };

    private ImaAdpcmCodec() {}

    /**
     * Returns the exact encoded byte length for {@code frameSamplesPerCh} samples per channel and
     * {@code channels} ({@code 1} or {@code 2}), or {@code -1} if invalid.
     */
    public static int encodedSize(int frameSamplesPerCh, int channels) {
        if (frameSamplesPerCh <= 0 || (channels != 1 && channels != 2)) {
            return -1;
        }
        int deltaSamples = frameSamplesPerCh - 1;
        int payloadPerCh = (deltaSamples + 1) >>> 1;
        return channels * (HEADER_BYTES_PER_CH + payloadPerCh);
    }

    /**
     * Encodes one interleaved S16_LE PCM frame into a self-contained stateless IMA-ADPCM packet.
     *
     * <p>
     * Packet layout:
     * <ol>
     * <li>For each channel {@code c in [0..channels-1]}: 4-byte header
     * {@code [predLo, predHi, stepIndex, 0]}.</li>
     * <li>For each channel {@code c in [0..channels-1]}: {@code ceil((frameSamplesPerCh - 1) / 2)}
     * packed nibble bytes encoding samples {@code 1 .. frameSamplesPerCh - 1} (low nibble first,
     * high nibble second).</li>
     * </ol>
     *
     * @return encoded byte count ({@code 484} for 960 mono, {@code 968} for 960 stereo), or
     *         {@code < 0} on invalid arguments / insufficient buffer space
     */
    public static int encodeFrame(short[] pcmIn, int pcmOffset, int frameSamplesPerCh, int channels, byte[] outBuf,
        int outOffset) {
        int totalBytes = encodedSize(frameSamplesPerCh, channels);
        if (totalBytes <= 0 || pcmIn == null || outBuf == null || pcmOffset < 0 || outOffset < 0) {
            return -1;
        }
        long pcmNeeded = (long) pcmOffset + (long) frameSamplesPerCh * (long) channels;
        if (pcmNeeded > (long) pcmIn.length || outOffset + totalBytes > outBuf.length) {
            return -1;
        }

        int deltaSamples = frameSamplesPerCh - 1;
        int payloadPerCh = (deltaSamples + 1) >>> 1;
        int payloadBase = outOffset + channels * HEADER_BYTES_PER_CH;

        for (int ch = 0; ch < channels; ch++) {
            int predictor = pcmIn[pcmOffset + ch];
            int stepIndex = estimateInitialStepIndex(pcmIn, pcmOffset, frameSamplesPerCh, channels, ch);

            int hdrPos = outOffset + ch * HEADER_BYTES_PER_CH;
            outBuf[hdrPos] = (byte) (predictor & 0xFF);
            outBuf[hdrPos + 1] = (byte) ((predictor >>> 8) & 0xFF);
            outBuf[hdrPos + 2] = (byte) stepIndex;
            outBuf[hdrPos + 3] = 0;

            int outPos = payloadBase + ch * payloadPerCh;
            int nibbleIdx = 0;
            int packed = 0;

            for (int i = 1; i < frameSamplesPerCh; i++) {
                int sample = pcmIn[pcmOffset + i * channels + ch];
                int step = STEP_TABLE[stepIndex];
                int diff = sample - predictor;
                int code = 0;
                if (diff < 0) {
                    code = 8;
                    diff = -diff;
                }

                int vpdiff = step >>> 3;
                if (diff >= step) {
                    code |= 4;
                    diff -= step;
                    vpdiff += step;
                }
                int halfStep = step >>> 1;
                if (diff >= halfStep) {
                    code |= 2;
                    diff -= halfStep;
                    vpdiff += halfStep;
                }
                int quarterStep = step >>> 2;
                if (diff >= quarterStep) {
                    code |= 1;
                    vpdiff += quarterStep;
                }

                if ((code & 8) != 0) {
                    predictor -= vpdiff;
                } else {
                    predictor += vpdiff;
                }
                if (predictor > 32767) {
                    predictor = 32767;
                } else if (predictor < -32768) {
                    predictor = -32768;
                }

                stepIndex += INDEX_TABLE[code];
                if (stepIndex < 0) {
                    stepIndex = 0;
                } else if (stepIndex > MAX_STEP_INDEX) {
                    stepIndex = MAX_STEP_INDEX;
                }

                if ((nibbleIdx & 1) == 0) {
                    packed = code & 0x0F;
                } else {
                    outBuf[outPos++] = (byte) (packed | ((code & 0x0F) << 4));
                }
                nibbleIdx++;
            }
            if ((nibbleIdx & 1) != 0) {
                outBuf[outPos] = (byte) packed;
            }
        }
        return totalBytes;
    }

    /**
     * Decodes a stateless IMA-ADPCM packet produced by {@link #encodeFrame} into interleaved S16_LE
     * PCM samples.
     *
     * @return decoded samples per channel ({@code frameSamplesPerCh}), or {@code < 0} on invalid or
     *         truncated input
     */
    public static int decodeFrame(byte[] inBuf, int inOffset, int inLen, int frameSamplesPerCh, int channels,
        short[] pcmOut, int pcmOffset) {
        int expectedBytes = encodedSize(frameSamplesPerCh, channels);
        if (expectedBytes <= 0 || inBuf == null || pcmOut == null || inOffset < 0 || inLen < expectedBytes
            || inOffset + inLen > inBuf.length || pcmOffset < 0) {
            return -1;
        }
        long pcmNeeded = (long) pcmOffset + (long) frameSamplesPerCh * (long) channels;
        if (pcmNeeded > (long) pcmOut.length) {
            return -1;
        }

        int deltaSamples = frameSamplesPerCh - 1;
        int payloadPerCh = (deltaSamples + 1) >>> 1;
        int payloadBase = inOffset + channels * HEADER_BYTES_PER_CH;

        for (int ch = 0; ch < channels; ch++) {
            int hdrPos = inOffset + ch * HEADER_BYTES_PER_CH;
            int predictor = (short) ((inBuf[hdrPos] & 0xFF) | ((inBuf[hdrPos + 1] & 0xFF) << 8));
            int stepIndex = inBuf[hdrPos + 2] & 0xFF;
            if (stepIndex > MAX_STEP_INDEX) {
                stepIndex = MAX_STEP_INDEX;
            }

            pcmOut[pcmOffset + ch] = (short) predictor;

            int inPos = payloadBase + ch * payloadPerCh;
            int nibbleIdx = 0;
            int curByte = 0;

            for (int i = 1; i < frameSamplesPerCh; i++) {
                int code;
                if ((nibbleIdx & 1) == 0) {
                    curByte = inBuf[inPos++] & 0xFF;
                    code = curByte & 0x0F;
                } else {
                    code = (curByte >>> 4) & 0x0F;
                }
                nibbleIdx++;

                int step = STEP_TABLE[stepIndex];
                int vpdiff = step >>> 3;
                if ((code & 4) != 0) {
                    vpdiff += step;
                }
                if ((code & 2) != 0) {
                    vpdiff += step >>> 1;
                }
                if ((code & 1) != 0) {
                    vpdiff += step >>> 2;
                }

                if ((code & 8) != 0) {
                    predictor -= vpdiff;
                } else {
                    predictor += vpdiff;
                }
                if (predictor > 32767) {
                    predictor = 32767;
                } else if (predictor < -32768) {
                    predictor = -32768;
                }

                stepIndex += INDEX_TABLE[code];
                if (stepIndex < 0) {
                    stepIndex = 0;
                } else if (stepIndex > MAX_STEP_INDEX) {
                    stepIndex = MAX_STEP_INDEX;
                }

                pcmOut[pcmOffset + i * channels + ch] = (short) predictor;
            }
        }
        return frameSamplesPerCh;
    }

    /**
     * Conceals a dropped IMA-ADPCM packet by smoothly fading {@code pcmOut} to silence.
     */
    public static int decodeSilence(short[] pcmOut, int pcmOffset, int frameSamplesPerCh, int channels) {
        if (pcmOut == null || pcmOffset < 0 || frameSamplesPerCh <= 0 || (channels != 1 && channels != 2)) {
            return -1;
        }
        int totalSamples = frameSamplesPerCh * channels;
        if (pcmOffset + totalSamples > pcmOut.length) {
            return -1;
        }
        Arrays.fill(pcmOut, pcmOffset, pcmOffset + totalSamples, (short) 0);
        return frameSamplesPerCh;
    }

    /**
     * Chooses an initial IMA step index matched to the opening slope of the frame so stateless
     * frames lock onto high-amplitude waveforms immediately without initial slewing distortion.
     */
    private static int estimateInitialStepIndex(short[] pcmIn, int pcmOffset, int frameSamplesPerCh, int channels,
        int ch) {
        if (frameSamplesPerCh < 2) {
            return 0;
        }
        int lookahead = Math.min(frameSamplesPerCh - 1, 8);
        int maxDiff = 0;
        int prev = pcmIn[pcmOffset + ch];
        for (int i = 1; i <= lookahead; i++) {
            int cur = pcmIn[pcmOffset + i * channels + ch];
            int d = Math.abs(cur - prev);
            if (d > maxDiff) {
                maxDiff = d;
            }
            prev = cur;
        }
        // Target step roughly ~maxDiff / 2 so 4-bit code range (~1.875 * step) covers opening slope cleanly.
        int targetStep = maxDiff >>> 1;
        int lo = 0;
        int hi = MAX_STEP_INDEX;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (STEP_TABLE[mid] < targetStep) {
                lo = mid + 1;
            } else {
                hi = mid;
            }
        }
        return lo;
    }
}
