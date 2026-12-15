package com.ocriscv.audio;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.Random;
import java.util.UUID;

import org.junit.After;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.audio.client.AudioClientEngine;
import com.ocriscv.audio.client.AudioPlaybackBufferController;

/**
 * End-to-end headless audio signal-integrity, jitter/stall/drift state-machine, and protocol
 * sequence verification tests:
 * <ol>
 * <li>44.1 kHz (44/45-frame 1 ms USB chunks) &amp; 48 kHz sine signal integrity through
 * {@link AudioHostChannel}'s 8-tap Kaiser windowed-sinc resampler -&gt; {@link AudioLocalBridge},
 * plus IMA-ADPCM &amp; native Opus stereo high-band intensity quality.</li>
 * <li>{@link AudioPlaybackBufferController} headless simulation under 80 ms lock stall, 120 ms &amp;
 * 250 ms autosave stalls, ±15 ms MP tick jitter, ±250 ppm clock drift over 60 s, extreme &gt;400 ms
 * overrun crossfade, and anti-click fade-in/fade-out ramps.</li>
 * <li>Multiplayer {@code SILENCE_END} -&gt; resume sequence continuity proving {@code lastSeq} sync
 * prevents false PLC injection while real packet drops still invoke PLC.</li>
 * <li>Atomic {@link AudioHostChannel#attachLocalDownlinkWithBackfill} zero-gap startup mirroring.</li>
 * </ol>
 */
public class AudioSignalIntegrityTest {

    private static final int RATE_48K = AudioHostChannel.CANONICAL_SAMPLE_RATE;
    private static final int RATE_44K = 44100;
    private static final int FRAME = AudioHostChannel.PACKET_FRAME_SAMPLES; // 960

    @After
    public void tearDown() {
        AudioClientEngine.clearStreamsForTest();
        AudioServerManager.clearAll();
        AudioLocalBridge.clearAll();
    }

    // -------------------------------------------------------------------------
    // 1. End-to-End 44.1 kHz & 48 kHz Sine Signal Integrity + Opus / ADPCM
    // -------------------------------------------------------------------------

    @Test
    public void testEndToEnd44100And48000SineSignalIntegrityAndOpusStereoQuality() {
        // A. 48 kHz stereo 2 s sine through AudioHostChannel -> AudioLocalBridge: bit-exact & 0 drops
        verifyResampledSineStream(RATE_48K, 440.0, 99.0, false);

        // B. 44.1 kHz stereo 2 s sine fed in realistic 1 ms USB Bresenham 44/45-frame chunks:
        //    8-tap Kaiser windowed-sinc must achieve >= 65 dB @ 440 Hz, >= 55 dB @ 4 kHz, >= 40 dB @ 10 kHz,
        //    with ZERO dropped frames and ZERO chunk-boundary clicks!
        verifyResampledSineStream(RATE_44K, 440.0, 65.0, true);
        verifyResampledSineStream(RATE_44K, 4000.0, 55.0, true);
        verifyResampledSineStream(RATE_44K, 10000.0, 40.0, true);

        // C. IMA-ADPCM 48 kHz stereo 2 s sine roundtrip >= 35 dB, 0 boundary clicks
        verifyAdpcm2SecIntegrity();

        // D. Native Opus stereo 96 kbps & 64 kbps music quality (tests adaptive high-band intensity!)
        boolean savedAccel = OcRiscVConfig.enableNativeAccelerator;
        OcRiscVConfig.enableNativeAccelerator = true;
        try {
            if (NativeAudioBridge.isOpusAvailable()) {
                double snr96Same = runOpusMusicRoundTrip(96000, false);
                assertTrue("Opus 96 kbps stereo music SNR must be >= 32 dB, got " + snr96Same, snr96Same >= 32.0);

                double snr96Wide = runOpusMusicRoundTrip(96000, true);
                assertTrue("Opus 96 kbps wide-stereo music SNR must be >= 19.5 dB, got " + snr96Wide,
                    snr96Wide >= 19.5);

                double snr64HiBand = runOpusHighBandIntensityRoundTrip(64000);
                assertTrue("Opus 64 kbps high-band stereo intensity SNR must be >= 24 dB, got " + snr64HiBand,
                    snr64HiBand >= 24.0);

                double snr96HiBand = runOpusHighBandIntensityRoundTrip(96000);
                assertTrue("Opus 96 kbps high-band stereo intensity SNR must be >= 28 dB, got " + snr96HiBand,
                    snr96HiBand >= 28.0);
            }
        } finally {
            OcRiscVConfig.enableNativeAccelerator = savedAccel;
        }
    }

    private static void verifyResampledSineStream(int srcRate, double freqHz, double minSnrDb, boolean usb4445Chunks) {
        UUID tapId = UUID.randomUUID();
        AudioHostChannel ch = new AudioHostChannel();
        ch.setStreamActive(true, false);
        ch.attachLocalDownlink(tapId);
        AudioDirectRingBuffer localRing = AudioLocalBridge.getDownlink(tapId);
        assertNotNull(localRing);

        try {
            int totalInFrames = srcRate * 2; // 2.0 seconds
            double amp = 20000.0;
            short[] allIn = new short[totalInFrames * 2];
            for (int i = 0; i < totalInFrames; i++) {
                double t = (double) i / (double) srcRate;
                short l = (short) Math.round(amp * Math.sin(2.0 * Math.PI * freqHz * t));
                short r = (short) Math.round(amp * Math.cos(2.0 * Math.PI * freqHz * t));
                allIn[i * 2] = l;
                allIn[i * 2 + 1] = r;
            }

            short[] outAll = new short[(RATE_48K * 2 + 128) * 2];
            int outFrames = 0;
            short[] drainScratch = new short[FRAME * 2];
            short[] pbDrainScratch = new short[FRAME * 2];

            int off = 0;
            int chunkIdx = 0;
            while (off < totalInFrames) {
                int chunkFrames;
                if (usb4445Chunks) {
                    // Authentic UAC 1.0 44.1 kHz Bresenham pattern: 9x44 + 1x45 frames = 441 frames / 10 ms
                    chunkFrames = ((chunkIdx % 10) == 9) ? 45 : 44;
                } else {
                    chunkFrames = 48; // 1 ms @ 48 kHz
                }
                chunkFrames = Math.min(chunkFrames, totalInFrames - off);
                chunkIdx++;

                ch.writePlaybackFrames(allIn, off * 2, chunkFrames, srcRate, 2);
                off += chunkFrames;

                // Drain both rings periodically so neither overflows
                while (localRing.availableFrames() >= FRAME) {
                    int got = localRing.readFrames(drainScratch, 0, FRAME);
                    System.arraycopy(drainScratch, 0, outAll, outFrames * 2, got * 2);
                    outFrames += got;
                }
                while (ch.availablePlaybackFrames() >= FRAME) {
                    ch.readPlaybackFrames(pbDrainScratch, 0, FRAME);
                }
            }
            // Drain final remaining frames
            int rem = localRing.availableFrames();
            if (rem > 0) {
                int got = localRing.readFrames(drainScratch, 0, rem);
                System.arraycopy(drainScratch, 0, outAll, outFrames * 2, got * 2);
                outFrames += got;
            }

            assertEquals("Zero dropped frames in AudioHostChannel playbackRing", 0L, ch.getPlaybackDroppedFrames());
            assertEquals("Zero dropped frames in AudioLocalBridge downlink", 0L, localRing.getOverrunDroppedFrames());

            int expectedOut = RATE_48K * 2; // 96000
            int lenTolerance = (srcRate == RATE_48K) ? 0 : 4; // 8-tap causal sinc has exact 4-sample lookahead
            assertTrue("Output length mismatch for " + srcRate + " Hz: got " + outFrames + " vs " + expectedOut,
                Math.abs(outFrames - expectedOut) <= lenTolerance);

            if (srcRate == RATE_48K) {
                for (int i = 0; i < expectedOut * 2; i++) {
                    assertEquals("48 kHz stereo path must be bit-exact at sample " + i, allIn[i], outAll[i]);
                }
                return;
            }

            // Compute SNR & max adjacent sample-to-sample jump across ALL chunk boundaries (skip initial 32-sample startup)
            double sig = 0.0;
            double err = 0.0;
            int maxJump = 0;
            for (int k = 32; k < outFrames; k++) {
                double t = (double) k / (double) RATE_48K;
                double refL = amp * Math.sin(2.0 * Math.PI * freqHz * t);
                double refR = amp * Math.cos(2.0 * Math.PI * freqHz * t);
                double dL = refL - outAll[k * 2];
                double dR = refR - outAll[k * 2 + 1];
                sig += refL * refL + refR * refR;
                err += dL * dL + dR * dR;
                if (k > 32) {
                    int jumpL = Math.abs(outAll[k * 2] - outAll[(k - 1) * 2]);
                    int jumpR = Math.abs(outAll[k * 2 + 1] - outAll[(k - 1) * 2 + 1]);
                    if (jumpL > maxJump) {
                        maxJump = jumpL;
                    }
                    if (jumpR > maxJump) {
                        maxJump = jumpR;
                    }
                }
            }
            double snrDb = (err > 1e-9) ? (10.0 * Math.log10(sig / err)) : 99.0;
            double theoMaxSlope = amp * 2.0 * Math.PI * freqHz / (double) RATE_48K;
            assertTrue("44.1k->48k " + freqHz + " Hz SNR must be >= " + minSnrDb + " dB, got " + snrDb,
                snrDb >= minSnrDb);
            assertTrue("44.1k->48k " + freqHz + " Hz maxJump (" + maxJump + ") must be <= 1.25 * theoSlope ("
                + theoMaxSlope + ") (zero chunk-boundary clicks!)", maxJump <= 1.25 * theoMaxSlope);
        } finally {
            ch.close();
            AudioLocalBridge.removeDownlink(tapId);
        }
    }

    private static void verifyAdpcm2SecIntegrity() {
        int numFrames = 100; // 2.0 s
        short[] in = new short[FRAME * 2];
        short[] out = new short[FRAME * 2];
        byte[] wire = new byte[ImaAdpcmCodec.STEREO_FRAME_BYTES];
        double sig = 0.0;
        double err = 0.0;
        double amp = 18000.0;
        int prevL = 0;
        int maxBoundaryJump = 0;

        for (int f = 0; f < numFrames; f++) {
            for (int i = 0; i < FRAME; i++) {
                double t = (double) (f * FRAME + i) / (double) RATE_48K;
                in[i * 2] = (short) Math.round(amp * Math.sin(2.0 * Math.PI * 440.0 * t));
                in[i * 2 + 1] = (short) Math.round(amp * Math.sin(2.0 * Math.PI * 660.0 * t));
            }
            int len = ImaAdpcmCodec.encodeFrame(in, 0, FRAME, 2, wire, 0);
            assertEquals(ImaAdpcmCodec.STEREO_FRAME_BYTES, len);
            assertEquals(FRAME, ImaAdpcmCodec.decodeFrame(wire, 0, len, FRAME, 2, out, 0));
            if (f > 0) {
                int boundaryJump = Math.abs(out[0] - prevL);
                if (boundaryJump > maxBoundaryJump) {
                    maxBoundaryJump = boundaryJump;
                }
            }
            prevL = out[(FRAME - 1) * 2];
            for (int i = 0; i < FRAME * 2; i++) {
                double r = in[i];
                double d = r - out[i];
                sig += r * r;
                err += d * d;
            }
        }
        double snr = 10.0 * Math.log10(sig / Math.max(1e-9, err));
        double theoSlope = amp * 2.0 * Math.PI * 440.0 / (double) RATE_48K;
        assertTrue("IMA-ADPCM 2 s stereo SNR must be >= 35 dB, got " + snr, snr >= 35.0);
        assertTrue("IMA-ADPCM frame boundary jump must be <= 1.25 * theoSlope, got " + maxBoundaryJump,
            maxBoundaryJump <= 1.25 * theoSlope);
    }

    private static double runOpusMusicRoundTrip(int bitrateBps, boolean wideDifferentLR) {
        long enc = NativeAudioBridge.createEncoder(RATE_48K, 2, bitrateBps);
        long dec = NativeAudioBridge.createDecoder(RATE_48K, 2);
        assertTrue(enc != 0L && dec != 0L);
        try {
            int numFrames = 40; // 800 ms
            short[] allIn = new short[numFrames * FRAME * 2];
            short[] allOut = new short[numFrames * FRAME * 2];
            short[] frameIn = new short[FRAME * 2];
            short[] frameOut = new short[FRAME * 2];
            byte[] wire = new byte[NativeAudioBridge.MAX_PACKET_BYTES];

            for (int f = 0; f < numFrames; f++) {
                for (int i = 0; i < FRAME; i++) {
                    double t = (double) (f * FRAME + i) / (double) RATE_48K;
                    // Rich multi-band music-like harmonic chord spanning low, mid, and high CELT bands
                    double left = 9000.0 * Math.sin(2.0 * Math.PI * 330.0 * t)
                        + 5000.0 * Math.sin(2.0 * Math.PI * 1320.0 * t)
                        + 2500.0 * Math.sin(2.0 * Math.PI * 5280.0 * t)
                        + 1200.0 * Math.sin(2.0 * Math.PI * 10560.0 * t);
                    double right;
                    if (wideDifferentLR) {
                        right = 9000.0 * Math.sin(2.0 * Math.PI * 440.0 * t + 0.7)
                            + 5000.0 * Math.sin(2.0 * Math.PI * 1760.0 * t + 1.1)
                            + 2500.0 * Math.sin(2.0 * Math.PI * 6600.0 * t + 0.4)
                            + 1200.0 * Math.sin(2.0 * Math.PI * 11440.0 * t + 0.9);
                    } else {
                        right = left;
                    }
                    frameIn[i * 2] = clampShort(Math.round(left));
                    frameIn[i * 2 + 1] = clampShort(Math.round(right));
                }
                System.arraycopy(frameIn, 0, allIn, f * FRAME * 2, FRAME * 2);
                int n = NativeAudioBridge.encodeFrame(enc, frameIn, FRAME, wire);
                assertTrue("Opus packet must be positive, got " + n, n > 0);
                assertEquals(FRAME, NativeAudioBridge.decodeFrame(dec, wire, 0, n, frameOut, 0, FRAME));
                System.arraycopy(frameOut, 0, allOut, f * FRAME * 2, FRAME * 2);
            }

            int skipSamples = 4 * FRAME * 2;
            double bestSnr = -100.0;
            for (int lag = 0; lag <= 240; lag += 4) {
                int lagSamples = lag * 2;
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
                }
            }
            return bestSnr;
        } finally {
            NativeAudioBridge.destroyEncoder(enc);
            NativeAudioBridge.destroyDecoder(dec);
        }
    }

    private static double runOpusHighBandIntensityRoundTrip(int bitrateBps) {
        long enc = NativeAudioBridge.createEncoder(RATE_48K, 2, bitrateBps);
        long dec = NativeAudioBridge.createDecoder(RATE_48K, 2);
        assertTrue(enc != 0L && dec != 0L);
        try {
            int numFrames = 30;
            short[] allIn = new short[numFrames * FRAME * 2];
            short[] allOut = new short[numFrames * FRAME * 2];
            short[] frameIn = new short[FRAME * 2];
            short[] frameOut = new short[FRAME * 2];
            byte[] wire = new byte[NativeAudioBridge.MAX_PACKET_BYTES];

            for (int f = 0; f < numFrames; f++) {
                for (int i = 0; i < FRAME; i++) {
                    double t = (double) (f * FRAME + i) / (double) RATE_48K;
                    // Stereo signal with correlated high-band energy in CELT bands 17..20 (8..18 kHz)
                    double s = 8000.0 * Math.sin(2.0 * Math.PI * 1000.0 * t)
                        + 5000.0 * Math.sin(2.0 * Math.PI * 9000.0 * t)
                        + 4000.0 * Math.sin(2.0 * Math.PI * 14000.0 * t);
                    frameIn[i * 2] = clampShort(Math.round(s));
                    frameIn[i * 2 + 1] = clampShort(Math.round(0.85 * s));
                }
                System.arraycopy(frameIn, 0, allIn, f * FRAME * 2, FRAME * 2);
                int n = NativeAudioBridge.encodeFrame(enc, frameIn, FRAME, wire);
                assertTrue(n > 0);
                assertEquals(FRAME, NativeAudioBridge.decodeFrame(dec, wire, 0, n, frameOut, 0, FRAME));
                System.arraycopy(frameOut, 0, allOut, f * FRAME * 2, FRAME * 2);
            }

            int skipSamples = 4 * FRAME * 2;
            double bestSnr = -100.0;
            for (int lag = 0; lag <= 240; lag += 4) {
                int lagSamples = lag * 2;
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
                }
            }
            return bestSnr;
        } finally {
            NativeAudioBridge.destroyEncoder(enc);
            NativeAudioBridge.destroyDecoder(dec);
        }
    }

    // -------------------------------------------------------------------------
    // 2. AudioPlaybackBufferController Stall, Jitter, Drift & Anti-Click Sim
    // -------------------------------------------------------------------------

    @Test
    public void testPlaybackControllerStallsJitterDriftCrossfadeAndAntiClick() {
        // 2a. 80 ms THREAD_SYNC / lock stall in singleplayer (100 ms prebuffer cushion) -> 0 underruns!
        SimResult lockStall80 = simulatePlayback(true, 6.0, 0.0, 0.0, 1.5, 0.080, false);
        assertEquals("80 ms lock stall must cause 0 underruns with 100 ms local cushion", 0L, lockStall80.underruns);
        assertEquals("80 ms lock stall must drop 0 frames", 0L, lockStall80.ringDrops + lockStall80.overrunTrims);

        // 2b. ±15 ms multiplayer tick jitter over 10 s (50 ms server ticks, 120 ms remote cushion) -> 0 underruns!
        SimResult mpJitter = simulatePlayback(false, 10.0, 0.0, 15.0, -1.0, 0.0, true);
        assertEquals("±15 ms MP tick jitter over 10 s must cause 0 underruns", 0L, mpJitter.underruns);
        assertEquals("±15 ms MP tick jitter must drop 0 frames", 0L, mpJitter.ringDrops + mpJitter.overrunTrims);

        // 2c. +250 ppm positive clock drift over 60 s -> 0 underruns, 0 drops, pitch tracks > 1.0f cleanly!
        SimResult driftPos = simulatePlayback(true, 60.0, +250.0, 0.0, -1.0, 0.0, false);
        assertEquals("+250 ppm drift over 60 s must cause 0 underruns", 0L, driftPos.underruns);
        assertEquals("+250 ppm drift over 60 s must cause 0 hard/trim drops", 0L,
            driftPos.ringDrops + driftPos.overrunTrims);
        assertTrue("+250 ppm drift must smoothly nudge pitch > 1.0f within [0.992, 1.008], maxPitch="
            + driftPos.maxPitch, driftPos.maxPitch > 1.0001f && driftPos.maxPitch <= AudioPlaybackBufferController.MAX_PITCH);

        // 2d. -250 ppm negative clock drift over 60 s -> 0 underruns, 0 drops, pitch tracks < 1.0f cleanly!
        SimResult driftNeg = simulatePlayback(true, 60.0, -250.0, 0.0, -1.0, 0.0, false);
        assertEquals("-250 ppm drift over 60 s must cause 0 underruns", 0L, driftNeg.underruns);
        assertEquals("-250 ppm drift over 60 s must cause 0 drops", 0L, driftNeg.ringDrops + driftNeg.overrunTrims);
        assertTrue("-250 ppm drift must smoothly nudge pitch < 1.0f within [0.992, 1.008], minPitch="
            + driftNeg.minPitch, driftNeg.minPitch < 0.9999f && driftNeg.minPitch >= AudioPlaybackBufferController.MIN_PITCH);

        // 2e. 120 ms autosave stall & 250 ms severe stall -> <= 1 underrun (re-prebuffer breaks 110-underrun loop!)
        //     with smooth 3 ms cosine fade-in (max opening step <= 500!)
        SimResult stall120 = simulatePlayback(true, 6.0, 0.0, 0.0, 1.5, 0.120, false);
        assertTrue("120 ms autosave stall must have <= 1 underrun (no crackle loop!), got " + stall120.underruns,
            stall120.underruns <= 1L);
        assertTrue("Fade-in max opening step must be <= 500, got " + stall120.maxFadeInOpeningStep,
            stall120.maxFadeInOpeningStep <= 500);

        SimResult stall250 = simulatePlayback(true, 6.0, 0.0, 0.0, 1.5, 0.250, false);
        assertEquals("Forced 250 ms stall must cause exactly 1 underrun then re-prebuffer cleanly!", 1L,
            stall250.underruns);
        assertTrue("Post-underrun recovery must apply fade-in (>= 2 total: startup + recovery), got "
            + stall250.fadeInsApplied, stall250.fadeInsApplied >= 2L);
        assertTrue("Post-underrun fade-in max opening step must be <= 500, got " + stall250.maxFadeInOpeningStep,
            stall250.maxFadeInOpeningStep <= 500);

        // 2f. Extreme >400 ms overrun triggers smooth 5 ms overlap-add crossfade (NO hard pcmQueue.clear() pop!)
        verifyExtremeOverrunCrossfadeAndDrainingTailFadeOut();
    }

    private static void verifyExtremeOverrunCrossfadeAndDrainingTailFadeOut() {
        AudioPlaybackBufferController ctrl = new AudioPlaybackBufferController(2);
        AudioDirectRingBuffer ring = new AudioDirectRingBuffer(
            AudioDirectRingBuffer.DEFAULT_CAPACITY_FRAMES,
            2,
            AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);

        // Write 10 full 20 ms buffers (200 ms) into ring while 16 buffers (320 ms) are already queued in OpenAL
        // Total = 520 ms (> 400 ms extreme overrun threshold!)
        short[] tone = new short[FRAME * 10 * 2];
        for (int i = 0; i < FRAME * 10; i++) {
            short s = (short) Math.round(20000.0 * Math.sin(2.0 * Math.PI * 440.0 * (i / (double) RATE_48K)));
            tone[i * 2] = s;
            tone[i * 2 + 1] = s;
        }
        ring.writeFrames(tone, 0, FRAME * 10);

        // Record the head sample right before trim (sample 0 of old head)
        short oldFirstSample = tone[0];
        int trimmed = ctrl.trimExtremeOverrunIfNeeded(ring, 16, true, false);
        assertTrue("Extreme 520 ms overrun must trim excess frames smoothly", trimmed > 0);
        assertEquals(1L, ctrl.getSmoothOverrunTrims());
        assertTrue("Crossfade tail must be armed for next buffer upload", ctrl.isPendingCrossfade());

        // Prepare next buffer (as if OpenAL is already playing with queued=15)
        ctrl.shouldStartOrResumePlayback(false, false, 16, true); // mark startedPlaying=true
        short[] nextBuf = new short[FRAME * 2];
        assertEquals(FRAME, ctrl.prepareNextBuffer(ring, nextBuf, 15, false));
        assertFalse("Crossfade must be consumed on next buffer", ctrl.isPendingCrossfade());

        // First sample of crossfaded buffer must smoothly continue from oldFirstSample (not jump wildly!)
        assertTrue("5 ms overlap-add crossfade must avoid abrupt step at sample 0: diff="
            + Math.abs(nextBuf[0] - oldFirstSample), Math.abs(nextBuf[0] - oldFirstSample) <= 1500);

        // Verify draining partial < 960 tail applies 3 ms cosine fade-out cleanly to 0 before zero-padding
        ring.clear();
        short[] partialDc = new short[400 * 2];
        for (int i = 0; i < partialDc.length; i++) {
            partialDc[i] = 24000;
        }
        ring.writeFrames(partialDc, 0, 400);
        short[] tailOut = new short[FRAME * 2];
        assertEquals(FRAME, ctrl.prepareNextBuffer(ring, tailOut, 1, true));
        assertEquals(1L, ctrl.getFadeOutsApplied());
        assertEquals("Unfaded head of partial tail must remain full amplitude", 24000, tailOut[0]);
        assertTrue("Final valid sample of 3 ms fade-out must reach ~0 before zero-pad, got " + tailOut[399 * 2],
            Math.abs(tailOut[399 * 2]) <= 10);
        assertEquals("Zero-padded region must be 0", 0, tailOut[400 * 2]);
    }

    private static final class SimResult {

        long underruns;
        long ringDrops;
        long overrunTrims;
        long fadeInsApplied;
        int maxFadeInOpeningStep;
        float minPitch = 1.0f;
        float maxPitch = 1.0f;
    }

    private static SimResult simulatePlayback(boolean localDirect, double totalSeconds, double producerDriftPpm,
        double mpJitterMs, double stallStartSec, double stallDurationSec, boolean mp50msTicks) {
        AudioPlaybackBufferController ctrl = new AudioPlaybackBufferController(2);
        AudioDirectRingBuffer pcmQueue = new AudioDirectRingBuffer(
            AudioDirectRingBuffer.DEFAULT_CAPACITY_FRAMES,
            2,
            AudioDirectRingBuffer.OverrunPolicy.DROP_OLDEST);
        Random rng = new Random(0xA0D10_51AL);
        SimResult res = new SimResult();

        double prodRate = (double) RATE_48K * (1.0 + producerDriftPpm * 1.0e-6);
        double prodAcc = 0.0;
        long producedSampleIdx = 0L;

        // OpenAL simulated queue (each queued buffer holds 960 frames)
        int alQueued = 0;
        boolean alPlaying = false;
        double alCurrentBufConsumed = 0.0;
        float alPitch = 1.0f;
        int maxFadeStep = 0;

        double dt = 0.001; // 1 ms simulation tick
        int totalTicks = (int) Math.round(totalSeconds / dt);
        double nextPumpAt = 0.008;
        double nextMpSendAt = 0.050;
        short[] prodScratch = new short[4096 * 2];
        short[] frameOut = new short[FRAME * 2];

        for (int tick = 0; tick < totalTicks; tick++) {
            double t = tick * dt;
            boolean inStall = (stallStartSec >= 0.0 && t >= stallStartSec && t < (stallStartSec + stallDurationSec));

            // 1. Producer generates 440 Hz stereo audio (paused during stall)
            if (!inStall) {
                prodAcc += prodRate * dt;
                if (mp50msTicks) {
                    if (t >= nextMpSendAt) {
                        int wholeFrames = ((int) prodAcc / FRAME) * FRAME;
                        if (wholeFrames > 0) {
                            writeSineFrames(pcmQueue, prodScratch, producedSampleIdx, wholeFrames);
                            producedSampleIdx += wholeFrames;
                            prodAcc -= wholeFrames;
                        }
                        double jitterSec = ((rng.nextDouble() * 2.0) - 1.0) * (mpJitterMs * 0.001);
                        nextMpSendAt = t + Math.max(0.020, 0.050 + jitterSec);
                    }
                } else {
                    // Singleplayer: continuous 1 ms / 8 ms chunks into ring
                    int n = (int) prodAcc;
                    if (n > 0) {
                        writeSineFrames(pcmQueue, prodScratch, producedSampleIdx, n);
                        producedSampleIdx += n;
                        prodAcc -= n;
                    }
                }
            }

            // 2. OpenAL DAC consumes frames at exact 48000 * alPitch frames/sec
            if (alPlaying) {
                alCurrentBufConsumed += (double) RATE_48K * (double) alPitch * dt;
                while (alCurrentBufConsumed >= (double) FRAME && alQueued > 0) {
                    alCurrentBufConsumed -= (double) FRAME;
                    alQueued--;
                }
                if (alQueued == 0) {
                    alPlaying = false;
                    alCurrentBufConsumed = 0.0;
                }
            }

            // 3. Client pump thread runs every 8 ms (also paused during lock stall if stall is lock stall;
            //    note: pausing producer OR pump for stallDurationSec stresses OpenAL cushion identically!)
            if (t >= nextPumpAt) {
                nextPumpAt += 0.008;
                ctrl.onSourceStateObserved(alPlaying, false, alQueued);
                ctrl.trimExtremeOverrunIfNeeded(pcmQueue, alQueued, localDirect, false);

                while (alQueued < AudioPlaybackBufferController.MAX_QUEUED_BUFFERS) {
                    boolean willFadeIn = !ctrl.isStartedPlaying() && alQueued == 0 && ctrl.isNeedFadeIn();
                    int ready = ctrl.prepareNextBuffer(pcmQueue, frameOut, alQueued, false);
                    if (ready <= 0) {
                        break;
                    }
                    if (willFadeIn) {
                        // Opening step from silence (0) into sample 0, and adjacent sample step across initial ramp
                        int opening = Math.max(Math.abs(frameOut[0]), Math.abs(frameOut[1]));
                        if (opening > maxFadeStep) {
                            maxFadeStep = opening;
                        }
                        for (int s = 1; s < 16; s++) {
                            int stepL = Math.abs(frameOut[s * 2] - frameOut[(s - 1) * 2]);
                            if (stepL > maxFadeStep) {
                                maxFadeStep = stepL;
                            }
                        }
                    }
                    alQueued++;
                }

                if (ctrl.shouldStartOrResumePlayback(alPlaying, false, alQueued, localDirect)) {
                    alPlaying = true;
                }

                alPitch = ctrl.updateMicroPitch(alQueued, pcmQueue.availableFrames(), localDirect, false, alPlaying);
                if (alPitch < res.minPitch) {
                    res.minPitch = alPitch;
                }
                if (alPitch > res.maxPitch) {
                    res.maxPitch = alPitch;
                }
            }
        }

        res.underruns = ctrl.getUnderrunCount();
        res.ringDrops = pcmQueue.getOverrunDroppedFrames();
        res.overrunTrims = ctrl.getSmoothOverrunTrims();
        res.fadeInsApplied = ctrl.getFadeInsApplied();
        res.maxFadeInOpeningStep = maxFadeStep;
        return res;
    }

    private static void writeSineFrames(AudioDirectRingBuffer ring, short[] scratch, long sampleBase, int frames) {
        int rem = frames;
        long base = sampleBase;
        while (rem > 0) {
            int chunk = Math.min(rem, scratch.length / 2);
            for (int i = 0; i < chunk; i++) {
                // Use non-zero phase offset so even frame 0 starts at high amplitude (stress-tests fade-in!)
                double t = (double) (base + i) / (double) RATE_48K;
                short s = (short) Math.round(24000.0 * Math.cos(2.0 * Math.PI * 440.0 * t));
                scratch[i * 2] = s;
                scratch[i * 2 + 1] = s;
            }
            ring.writeFrames(scratch, 0, chunk);
            base += chunk;
            rem -= chunk;
        }
    }

    // -------------------------------------------------------------------------
    // 3. Multiplayer SILENCE_END -> Resume Sequence Sync (Zero False PLC!)
    // -------------------------------------------------------------------------

    @Test
    public void testMultiplayerSilenceEndResumeSyncsLastSeqPreventsFalsePlc() {
        UUID hostId = UUID.randomUUID();
        byte mode = AudioPackets.MODE_SPEAKER;
        int x = 12;
        int y = 64;
        int z = -8;

        // Encode 1 valid 20 ms mono IMA-ADPCM frame
        short[] monoTone = new short[FRAME];
        for (int i = 0; i < FRAME; i++) {
            monoTone[i] = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * 440.0 * (i / (double) RATE_48K)));
        }
        byte[] adpcmFrame = new byte[ImaAdpcmCodec.MONO_FRAME_BYTES];
        assertEquals(ImaAdpcmCodec.MONO_FRAME_BYTES, ImaAdpcmCodec.encodeFrame(monoTone, 0, FRAME, 1, adpcmFrame, 0));

        // Packet seq=1: 2 audio frames (1920 samples)
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 1,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, (byte) 0,
            new byte[][] { adpcmFrame, adpcmFrame }));
        assertEquals(1, AudioClientEngine.getActiveStreamCountForTest());
        assertFalse(AudioClientEngine.isStreamDrainingForTest(hostId, mode, x, y, z));
        assertEquals(0L, AudioClientEngine.getStreamPlcFramesForTest(hostId, mode, x, y, z));
        assertEquals(FRAME * 2, AudioClientEngine.getStreamBufferedFramesForTest(hostId, mode, x, y, z));

        // Packet seq=2: graceful DTX SILENCE_END (server incremented playbackSeq to 2!)
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 2,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, AudioPackets.STREAM_FLAG_SILENCE_END,
            null));
        assertTrue("Graceful SILENCE_END must mark stream draining",
            AudioClientEngine.isStreamDrainingForTest(hostId, mode, x, y, z));
        assertEquals(0L, AudioClientEngine.getStreamPlcFramesForTest(hostId, mode, x, y, z));

        // Packet seq=3: audio resumes within 600 ms drain window -> MUST NOT inject spurious PLC/silence frame!
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 3,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, (byte) 0,
            new byte[][] { adpcmFrame, adpcmFrame }));
        assertFalse("Resumed audio must clear draining flag",
            AudioClientEngine.isStreamDrainingForTest(hostId, mode, x, y, z));
        assertEquals("SILENCE_END -> resume MUST NOT trigger false PLC!", 0L,
            AudioClientEngine.getStreamPlcFramesForTest(hostId, mode, x, y, z));
        assertEquals("Must buffer exact 4 decoded frames (0 spurious silence frames)", FRAME * 4,
            AudioClientEngine.getStreamBufferedFramesForTest(hostId, mode, x, y, z));

        // Packet seq=5 (real lost packet seq=4, NO SILENCE_END) -> MUST invoke 1 PLC/concealment frame!
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 5,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, (byte) 0,
            new byte[][] { adpcmFrame }));
        assertEquals("Genuine dropped packet seq=4 must invoke exactly 1 PLC frame", 1L,
            AudioClientEngine.getStreamPlcFramesForTest(hostId, mode, x, y, z));
        assertEquals("Total buffered frames must be 4 + 1 PLC + 1 new = 6 frames", FRAME * 6,
            AudioClientEngine.getStreamBufferedFramesForTest(hostId, mode, x, y, z));
    }

    @Test
    public void testSilenceEndResumeWithin50MsAndAfter650MsWithoutPermanentSilence() throws Exception {
        UUID hostId = UUID.randomUUID();
        byte mode = AudioPackets.MODE_SPEAKER;
        int x = 4;
        int y = 70;
        int z = 9;

        short[] monoTone = new short[FRAME];
        for (int i = 0; i < FRAME; i++) {
            monoTone[i] = (short) Math.round(14000.0 * Math.sin(2.0 * Math.PI * 440.0 * (i / (double) RATE_48K)));
        }
        byte[] adpcmFrame = new byte[ImaAdpcmCodec.MONO_FRAME_BYTES];
        assertEquals(ImaAdpcmCodec.MONO_FRAME_BYTES, ImaAdpcmCodec.encodeFrame(monoTone, 0, FRAME, 1, adpcmFrame, 0));

        // 1. Start stream with seq=1
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 1,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, (byte) 0,
            new byte[][] { adpcmFrame }));
        assertEquals(1, AudioClientEngine.getActiveStreamCountForTest());
        assertFalse(AudioClientEngine.isStreamDrainingForTest(hostId, mode, x, y, z));

        // 2. SILENCE_END -> resume within 50 ms
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 2,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, AudioPackets.STREAM_FLAG_SILENCE_END,
            null));
        assertTrue(AudioClientEngine.isStreamDrainingForTest(hostId, mode, x, y, z));
        Thread.sleep(50L);
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 3,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, (byte) 0,
            new byte[][] { adpcmFrame }));
        assertFalse("50 ms resume must clear draining flag",
            AudioClientEngine.isStreamDrainingForTest(hostId, mode, x, y, z));
        assertEquals(FRAME * 2, AudioClientEngine.getStreamBufferedFramesForTest(hostId, mode, x, y, z));

        // 3. SILENCE_END -> wait 650 ms (> old 600 ms DRAIN_TIMEOUT_NANOS, < 1.5 s STREAM_IDLE_TIMEOUT_NANOS) -> resume!
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 4,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, AudioPackets.STREAM_FLAG_SILENCE_END,
            null));
        assertTrue(AudioClientEngine.isStreamDrainingForTest(hostId, mode, x, y, z));
        Thread.sleep(650L);
        assertEquals("Stream must stay alive across 650 ms DTX pause (kept warm until 1.5 s)", 1,
            AudioClientEngine.getActiveStreamCountForTest());
        AudioClientEngine.handleStreamPacket(new PacketAudioStream(
            hostId, mode, x, y, z, 24.0f, 1.0f, 1, 5,
            AudioPackets.CODEC_ADPCM, (byte) 1, RATE_48K, (byte) 0,
            new byte[][] { adpcmFrame }));
        assertFalse("650 ms resume must clear draining flag cleanly",
            AudioClientEngine.isStreamDrainingForTest(hostId, mode, x, y, z));
        assertEquals(0L, AudioClientEngine.getStreamPlcFramesForTest(hostId, mode, x, y, z));
        assertEquals(FRAME * 3, AudioClientEngine.getStreamBufferedFramesForTest(hostId, mode, x, y, z));
    }

    // -------------------------------------------------------------------------
    // 4. Atomic Backfill + Attach on AudioHostChannel (Zero Startup Gap!)
    // -------------------------------------------------------------------------

    @Test
    public void testAtomicLocalDownlinkBackfillAttach() {
        UUID hostId = UUID.randomUUID();
        AudioHostChannel ch = new AudioHostChannel();
        ch.setStreamActive(true, false);
        try {
            // Write 1 full 960-frame chunk + 300-frame partial chunk before local downlink is attached
            short[] full = new short[FRAME * 2];
            for (int i = 0; i < FRAME; i++) {
                full[i * 2] = (short) (1000 + i);
                full[i * 2 + 1] = (short) (-1000 - i);
            }
            short[] rem = new short[300 * 2];
            for (int i = 0; i < 300; i++) {
                rem[i * 2] = (short) (5000 + i);
                rem[i * 2 + 1] = (short) (-5000 - i);
            }
            ch.writePlaybackFrames48kStereo(full, 0, FRAME);
            ch.writePlaybackFrames48kStereo(rem, 0, 300);

            // Simulate server draining the first 960 frames, leaving 300 in playbackRing, then atomic attach+backfill
            short[][] drained = new short[1][FRAME * 2];
            int[] counts = new int[1];
            counts[0] = ch.readPlaybackFrames(drained[0], 0, FRAME);
            assertEquals(FRAME, counts[0]);
            assertEquals(300, ch.availablePlaybackFrames());

            ch.attachLocalDownlinkWithBackfill(hostId, drained, counts, 1, true, true);
            assertEquals("Remaining playbackRing frames must be drained atomically into localRing", 0,
                ch.availablePlaybackFrames());

            // Subsequent write mirrors immediately with zero gap
            short[] after = new short[100 * 2];
            for (int i = 0; i < 100; i++) {
                after[i * 2] = (short) (9000 + i);
                after[i * 2 + 1] = (short) (-9000 - i);
            }
            ch.writePlaybackFrames48kStereo(after, 0, 100);

            AudioDirectRingBuffer localRing = AudioLocalBridge.getDownlink(hostId);
            assertNotNull(localRing);
            assertEquals(FRAME + 300 + 100, localRing.availableFrames());

            short[] gotFull = new short[FRAME * 2];
            short[] gotRem = new short[300 * 2];
            short[] gotAfter = new short[100 * 2];
            assertEquals(FRAME, localRing.readFrames(gotFull, 0, FRAME));
            assertEquals(300, localRing.readFrames(gotRem, 0, 300));
            assertEquals(100, localRing.readFrames(gotAfter, 0, 100));
            assertArrayEquals(full, gotFull);
            assertArrayEquals(rem, gotRem);
            assertArrayEquals(after, gotAfter);
        } finally {
            ch.close();
            AudioLocalBridge.removeDownlink(hostId);
        }
    }

    @Test
    public void testOpenAlAutoHealStaleTailAndStrictSilenceEndTailOrdering() throws Exception {
        // 1. OpenAL auto-heal detector catches invalid source, buffer-accounting leak, and >= 3 play failures
        assertFalse(AudioPlaybackBufferController.shouldAutoHealOpenAlSource(true, 6, 18, 24, 0));
        assertTrue("Invalidated OpenAL source must auto-heal immediately",
            AudioPlaybackBufferController.shouldAutoHealOpenAlSource(false, 6, 18, 24, 0));
        assertTrue("Leaked OpenAL buffer count drift must auto-heal",
            AudioPlaybackBufferController.shouldAutoHealOpenAlSource(true, 6, 17, 24, 0));
        assertTrue("3 consecutive alSourcePlay failures must auto-heal",
            AudioPlaybackBufferController.shouldAutoHealOpenAlSource(true, 6, 18, 24, 3));

        // 2. Client stale-tail auto-drain triggers after >= 250 ms without new packets when stopped with buffered audio
        assertFalse(AudioPlaybackBufferController.shouldAutoDrainStaleTail(true, false, 4, 0, 500_000_000L));
        assertFalse(AudioPlaybackBufferController.shouldAutoDrainStaleTail(false, false, 4, 0, 100_000_000L));
        assertTrue("Stopped stream holding short tail for >= 250 ms must auto-drain",
            AudioPlaybackBufferController.shouldAutoDrainStaleTail(false, false, 4, 0, 260_000_000L));
        assertTrue("Stopped stream holding pcmQueue tail for >= 250 ms must auto-drain",
            AudioPlaybackBufferController.shouldAutoDrainStaleTail(false, false, 0, 480, 260_000_000L));

        // 3. Server tail preservation + strict SILENCE_END ordering behind async AudioStreamExecutor
        final UUID hostId = UUID.randomUUID();
        final UUID playerId = UUID.randomUUID();
        final java.util.List<PacketAudioStream> captured = java.util.Collections
            .synchronizedList(new java.util.ArrayList<PacketAudioStream>());
        AudioHostChannel ch = new AudioHostChannel();
        AudioServerManager.setTestPacketSink(new AudioServerManager.TestPacketSink() {

            @Override
            public void onPacket(UUID pUuid, PacketAudioStream pkt) {
                captured.add(pkt);
            }
        });
        AudioServerManager.registerHost(hostId, ch, null, 0, 0, 64, 0);
        AudioServerManager.RegisteredAudioHost host = AudioServerManager.getHost(hostId);
        try {
            ch.setStreamActive(true, false);
            short[] tone = new short[FRAME * 2];
            for (int i = 0; i < FRAME; i++) {
                short s = (short) Math.round(14000.0 * Math.sin(2.0 * Math.PI * 440.0 * i / 48000.0));
                tone[i * 2] = s;
                tone[i * 2 + 1] = s;
            }
            // Write 2 full frames + 1 partial 480-frame tail, then stop playback immediately before draining tail!
            ch.writePlaybackFrames48kStereo(tone, 0, FRAME);
            ch.writePlaybackFrames48kStereo(tone, 0, FRAME);
            AudioServerManager.tickHostPlaybackRemoteSpeakerForTest(host, playerId, 1, 64, 1, 24.0f, 1.0f, false);

            ch.writePlaybackFrames48kStereo(tone, 0, 480);
            ch.setStreamActive(false, false);
            // This single tick drains the 480-frame partial tail while !playingNow -> MUST STILL encode & send it,
            // followed strictly by SILENCE_END with higher seq!
            AudioServerManager.tickHostPlaybackRemoteSpeakerForTest(host, playerId, 1, 64, 1, 24.0f, 1.0f, false);

            long deadline = System.nanoTime() + 2_000_000_000L;
            while (captured.size() < 3 && System.nanoTime() < deadline) {
                Thread.sleep(5L);
            }
            assertEquals("Expected initial batch + final partial tail batch + trailing SILENCE_END", 3,
                captured.size());
            PacketAudioStream p0 = captured.get(0);
            PacketAudioStream p1 = captured.get(1);
            PacketAudioStream p2 = captured.get(2);
            assertEquals(0, p0.flags & AudioPackets.STREAM_FLAG_SILENCE_END);
            assertEquals("Partial tail packet must be encoded & transmitted even when !playingNow", 0,
                p1.flags & AudioPackets.STREAM_FLAG_SILENCE_END);
            assertNotNull(p1.frames);
            assertEquals(1, p1.frames.length);
            assertTrue("SILENCE_END must arrive strictly LAST after async tail packet",
                (p2.flags & AudioPackets.STREAM_FLAG_SILENCE_END) != 0);
            assertTrue("Monotonic seq: p0 < p1 < p2", p0.seq < p1.seq && p1.seq < p2.seq);
        } finally {
            AudioServerManager.setTestPacketSink(null);
            AudioServerManager.unregisterHost(hostId);
            ch.close();
        }
    }

    private static short clampShort(long v) {
        if (v > 32767L) {
            return 32767;
        }
        if (v < -32768L) {
            return -32768;
        }
        return (short) v;
    }
}
