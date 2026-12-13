package com.ocriscv.audio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Random;

import org.junit.Assume;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;

/**
 * Unit tests for the native C11 RFC 6716 Opus CELT 48 kHz 20 ms JNI bridge
 * ({@link NativeAudioBridge}) and pure-Java stateless 4-bit IMA-ADPCM fallback codec
 * ({@link ImaAdpcmCodec}): mono/stereo SNR, wire sizes, Packet Loss Concealment (PLC), 2,500+
 * corrupt/truncated bitstream fuzzing, and argument validation.
 */
public class AudioOpusCodecTest {

    private static final int RATE = NativeAudioBridge.SAMPLE_RATE; // 48000
    private static final int FRAME = NativeAudioBridge.FRAME_SAMPLES; // 960

    @Test
    public void testNativeOpusMonoAndStereoRoundTripSnr() {
        boolean savedAccel = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = true;
        try {
            Assume.assumeTrue("Native JNI Opus library required", NativeAudioBridge.isOpusAvailable());
            assertTrue("Native Opus version must be >= 1", NativeAudioBridge.getVersion() >= 1);

            double monoSnr = runOpusRoundTrip(1, 64000, 20);
            assertTrue("Opus 48 kHz mono 64 kbps SNR must be >= 25 dB, got " + monoSnr, monoSnr >= 25.0);

            double stereoSnr = runOpusRoundTrip(2, 96000, 20);
            assertTrue("Opus 48 kHz stereo 96 kbps SNR must be >= 25 dB, got " + stereoSnr, stereoSnr >= 25.0);
        } finally {
            OcRiscVConfig.enableNativeAccelerator = savedAccel;
        }
    }

    @Test
    public void testNativeOpusPlcAndRecovery() {
        boolean savedAccel = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = true;
        try {
            Assume.assumeTrue("Native JNI Opus library required", NativeAudioBridge.isOpusAvailable());
            long enc = NativeAudioBridge.createEncoder(RATE, 2, 96000);
            long dec = NativeAudioBridge.createDecoder(RATE, 2);
            assertTrue(enc != 0L && dec != 0L);
            try {
                short[] in = new short[FRAME * 2];
                short[] out = new short[FRAME * 2];
                byte[] pkt = new byte[NativeAudioBridge.MAX_PACKET_BYTES];

                // Prime encoder/decoder with 12 clean 440/660 Hz stereo frames
                for (int f = 0; f < 12; f++) {
                    fillStereoTone(in, f * FRAME, 440.0, 660.0, 18000.0);
                    int n = NativeAudioBridge.encodeFrame(enc, in, FRAME, pkt);
                    assertTrue("Encoded packet must be positive: " + n, n > 0 && n <= 400);
                    int decN = NativeAudioBridge.decodeFrame(dec, pkt, 0, n, out, 0, FRAME);
                    assertEquals(FRAME, decN);
                }

                // Invoke PLC for 2 lost frames (via null / 0-len)
                int plc1 = NativeAudioBridge.decodePlc(dec, out, 0, FRAME);
                assertEquals(FRAME, plc1);
                double plcRms = computeRms(out, 0, FRAME * 2);
                assertTrue("PLC frame must conceal smoothly with non-zero energy, rms=" + plcRms, plcRms > 500.0);

                int plc2 = NativeAudioBridge.decodeFrame(dec, pkt, 0, 0, out, 0, FRAME);
                assertEquals(FRAME, plc2);

                // Post-loss recovery over 6 subsequent frames
                double lastRecoveryRms = 0.0;
                for (int f = 14; f < 20; f++) {
                    fillStereoTone(in, f * FRAME, 440.0, 660.0, 18000.0);
                    int n = NativeAudioBridge.encodeFrame(enc, in, FRAME, pkt);
                    assertTrue(n > 0);
                    int decN = NativeAudioBridge.decodeFrame(dec, pkt, 0, n, out, 0, FRAME);
                    assertEquals(FRAME, decN);
                    lastRecoveryRms = computeRms(out, 0, FRAME * 2);
                }
                assertTrue("Post-PLC recovery must restore signal amplitude, rms=" + lastRecoveryRms,
                    lastRecoveryRms > 8000.0);
            } finally {
                NativeAudioBridge.destroyEncoder(enc);
                NativeAudioBridge.destroyDecoder(dec);
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = savedAccel;
        }
    }

    @Test
    public void testNativeOpusCorruptBitstreamFuzz() {
        boolean savedAccel = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = true;
        try {
            Assume.assumeTrue("Native JNI Opus library required", NativeAudioBridge.isOpusAvailable());
            long decMono = NativeAudioBridge.createDecoder(RATE, 1);
            long decStereo = NativeAudioBridge.createDecoder(RATE, 2);
            assertTrue(decMono != 0L && decStereo != 0L);
            try {
                Random rng = new Random(0x5A17_C0DEL);
                short[] out = new short[FRAME * 2];
                for (int i = 0; i < 2500; i++) {
                    int len = 1 + rng.nextInt(320);
                    byte[] garbage = new byte[len];
                    rng.nextBytes(garbage);
                    if ((i & 3) == 0) {
                        // Force valid CELT FB 20 ms TOC byte with random body
                        garbage[0] = (byte) ((i & 4) == 0 ? 0xF8 : 0xFC);
                    }
                    long h = ((i & 1) == 0) ? decMono : decStereo;
                    int r = NativeAudioBridge.decodeFrame(h, garbage, 0, len, out, 0, FRAME);
                    assertTrue("Decoder must either decode <= FRAME samples or return negative error, got " + r,
                        r <= FRAME);
                }
            } finally {
                NativeAudioBridge.destroyDecoder(decMono);
                NativeAudioBridge.destroyDecoder(decStereo);
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = savedAccel;
        }
    }

    @Test
    public void testImaAdpcmFallbackMonoStereoSnrAndStatelessDropRecovery() {
        assertEquals(ImaAdpcmCodec.MONO_FRAME_BYTES, ImaAdpcmCodec.encodedSize(FRAME, 1));
        assertEquals(ImaAdpcmCodec.STEREO_FRAME_BYTES, ImaAdpcmCodec.encodedSize(FRAME, 2));

        // Mono round-trip
        short[] monoIn = new short[FRAME];
        short[] monoOut = new short[FRAME];
        byte[] monoWire = new byte[ImaAdpcmCodec.MONO_FRAME_BYTES];
        fillMonoTone(monoIn, 0, 523.25, 20000.0);
        int mLen = ImaAdpcmCodec.encodeFrame(monoIn, 0, FRAME, 1, monoWire, 0);
        assertEquals(ImaAdpcmCodec.MONO_FRAME_BYTES, mLen);
        assertEquals(FRAME, ImaAdpcmCodec.decodeFrame(monoWire, 0, mLen, FRAME, 1, monoOut, 0));
        double monoSnr = computeSnrDb(monoIn, monoOut, FRAME);
        assertTrue("IMA-ADPCM mono SNR must be >= 35 dB, got " + monoSnr, monoSnr >= 35.0);

        // Stereo round-trip + dropped frame stateless recovery (frame 5 decoded directly without frames 1..4)
        short[] stIn = new short[FRAME * 2];
        short[] stOut = new short[FRAME * 2];
        byte[] stWire = new byte[ImaAdpcmCodec.STEREO_FRAME_BYTES];
        fillStereoTone(stIn, 5 * FRAME, 440.0, 880.0, 18000.0);
        int sLen = ImaAdpcmCodec.encodeFrame(stIn, 0, FRAME, 2, stWire, 0);
        assertEquals(ImaAdpcmCodec.STEREO_FRAME_BYTES, sLen);
        assertEquals(FRAME, ImaAdpcmCodec.decodeFrame(stWire, 0, sLen, FRAME, 2, stOut, 0));
        double stSnr = computeSnrDb(stIn, stOut, FRAME * 2);
        assertTrue("IMA-ADPCM stereo SNR must be >= 35 dB, got " + stSnr, stSnr >= 35.0);

        // Truncated packet must cleanly fail (< 0)
        assertTrue(ImaAdpcmCodec.decodeFrame(stWire, 0, 12, FRAME, 2, stOut, 0) < 0);

        // Silence conceal zeroes output cleanly
        assertEquals(FRAME, ImaAdpcmCodec.decodeSilence(stOut, 0, FRAME, 2));
        assertEquals(0.0, computeRms(stOut, 0, FRAME * 2), 0.001);
    }

    private static double runOpusRoundTrip(int channels, int bitrateBps, int numFrames) {
        long enc = NativeAudioBridge.createEncoder(RATE, channels, bitrateBps);
        long dec = NativeAudioBridge.createDecoder(RATE, channels);
        assertTrue("Encoder & decoder handles must be non-zero", enc != 0L && dec != 0L);
        try {
            short[] allIn = new short[numFrames * FRAME * channels];
            short[] allOut = new short[numFrames * FRAME * channels];
            short[] frameIn = new short[FRAME * channels];
            short[] frameOut = new short[FRAME * channels];
            byte[] wire = new byte[NativeAudioBridge.MAX_PACKET_BYTES];

            for (int f = 0; f < numFrames; f++) {
                if (channels == 1) {
                    fillMonoTone(frameIn, f * FRAME, 440.0, 18000.0);
                } else {
                    fillStereoTone(frameIn, f * FRAME, 440.0, 659.25, 18000.0);
                }
                System.arraycopy(frameIn, 0, allIn, f * FRAME * channels, FRAME * channels);

                int n = NativeAudioBridge.encodeFrame(enc, frameIn, FRAME, wire);
                assertTrue("Opus packet size must be > 0 and <= 512, got " + n, n > 0 && n <= 512);
                int decN = NativeAudioBridge.decodeFrame(dec, wire, 0, n, frameOut, 0, FRAME);
                assertEquals(FRAME, decN);
                System.arraycopy(frameOut, 0, allOut, f * FRAME * channels, FRAME * channels);
            }

            // Skip initial 3 frames of MDCT overlap warmup + compensate 120-sample CELT lookahead delay
            int skipSamples = 3 * FRAME * channels;
            int bestLag = 0;
            double bestSnr = -100.0;
            for (int lag = 0; lag <= 320; lag += 4) {
                int lagSamples = lag * channels;
                int len = allIn.length - skipSamples - lagSamples;
                double sig = 0.0;
                double err = 0.0;
                for (int i = 0; i < len; i++) {
                    double ref = allIn[skipSamples + i];
                    double got = allOut[skipSamples + lagSamples + i];
                    sig += ref * ref;
                    double d = ref - got;
                    err += d * d;
                }
                double snr = (err > 1e-9) ? (10.0 * Math.log10(sig / err)) : 99.0;
                if (snr > bestSnr) {
                    bestSnr = snr;
                    bestLag = lag;
                }
            }
            assertTrue("Expected CELT lookahead lag within [0..320], got " + bestLag, bestLag >= 0 && bestLag <= 320);
            return bestSnr;
        } finally {
            NativeAudioBridge.destroyEncoder(enc);
            NativeAudioBridge.destroyDecoder(dec);
        }
    }

    private static void fillMonoTone(short[] dst, int sampleBase, double freqHz, double amp) {
        for (int i = 0; i < FRAME; i++) {
            double t = (double) (sampleBase + i) / (double) RATE;
            dst[i] = (short) Math.round(amp * Math.sin(2.0 * Math.PI * freqHz * t));
        }
    }

    private static void fillStereoTone(short[] dst, int frameBase, double freqL, double freqR, double amp) {
        for (int i = 0; i < FRAME; i++) {
            double t = (double) (frameBase + i) / (double) RATE;
            dst[i * 2] = (short) Math.round(amp * Math.sin(2.0 * Math.PI * freqL * t));
            dst[i * 2 + 1] = (short) Math.round(amp * Math.sin(2.0 * Math.PI * freqR * t));
        }
    }

    private static double computeRms(short[] pcm, int off, int len) {
        double sum = 0.0;
        for (int i = 0; i < len; i++) {
            double s = pcm[off + i];
            sum += s * s;
        }
        return Math.sqrt(sum / Math.max(1, len));
    }

    private static double computeSnrDb(short[] ref, short[] got, int len) {
        double sig = 0.0;
        double err = 0.0;
        for (int i = 0; i < len; i++) {
            double r = ref[i];
            double d = r - got[i];
            sig += r * r;
            err += d * d;
        }
        return (err > 1e-9) ? (10.0 * Math.log10(sig / err)) : 99.0;
    }
}
