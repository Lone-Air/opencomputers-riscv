package com.ocriscv.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.cpu.RamMemory;

/**
 * Headless real-time pacing &amp; hardware signal-continuity tests for {@link VirtioSoundDevice},
 * {@link XhciUsbPciDevice} (+ {@link UsbAudioDevice}), and {@link PciAc97AudioDevice}:
 * <ol>
 * <li>{@link VirtioSoundDevice} exact 1.000x pacing under 1-period-in-flight &amp; 2-period-in-flight
 * TX/RX streaming with sub-period ISR refill gaps, plus idle re-anchoring after &gt;100 ms pause.</li>
 * <li>{@link XhciUsbPciDevice} exact 1.000x Isoch pacing under 1/4/8-frame {@code SIA=1} URBs and
 * {@code SIA=0} explicit FrameID scheduling with 0.3 ms guest ISR refill gaps and zero scheduling
 * drift.</li>
 * <li>{@link PciAc97AudioDevice} momentary {@code civ == lvi} BDL underrun keeps
 * {@link AudioHostChannel} playback active (preserving resampler state) until explicit stop.</li>
 * </ol>
 */
public class AudioDevicePacingTest {

    private static final long RAM_BASE = 0x8000_0000L;
    private static final long ECAM = 0x3000_0000L;
    private static final long BAR0 = 0x4000_0000L;
    private static final int XHCI_SLOT = 5;

    // VirtioSound memory map
    private static final long CTRL_DESC = RAM_BASE + 0x1000L;
    private static final long CTRL_AVAIL = RAM_BASE + 0x2000L;
    private static final long CTRL_USED = RAM_BASE + 0x3000L;
    private static final long TX_DESC = RAM_BASE + 0x4000L;
    private static final long TX_AVAIL = RAM_BASE + 0x5000L;
    private static final long TX_USED = RAM_BASE + 0x6000L;
    private static final long RX_DESC = RAM_BASE + 0x7000L;
    private static final long RX_AVAIL = RAM_BASE + 0x8000L;
    private static final long RX_USED = RAM_BASE + 0x9000L;
    private static final long REQ_BUF = RAM_BASE + 0x10000L;
    private static final long RESP_BUF = RAM_BASE + 0x12000L;
    private static final long TX_PCM_BUF = RAM_BASE + 0x14000L;
    private static final long TX_ST_BUF = RAM_BASE + 0x18000L;
    private static final long RX_PCM_BUF = RAM_BASE + 0x1A000L;
    private static final long RX_ST_BUF = RAM_BASE + 0x1E000L;

    // xHCI memory map
    private static final long DCBAA = RAM_BASE + 0x1000L;
    private static final long OUT_CTX_S1 = RAM_BASE + 0x2000L;
    private static final long INPUT_CTX = RAM_BASE + 0x3000L;
    private static final long CMD_RING = RAM_BASE + 0x4000L;
    private static final long ERST = RAM_BASE + 0x5000L;
    private static final long EVT_RING = RAM_BASE + 0x6000L;
    private static final int EVT_RING_SIZE = 128;
    private static final long EP0_RING = RAM_BASE + 0x8000L;
    private static final long EP2_OUT_RING = RAM_BASE + 0x10000L;
    private static final int ISOCH_RING_SLOTS = 256; // slots 0..254 TDs + slot 255 LINK
    private static final long DATA_BUF = RAM_BASE + 0x20000L;

    @Test
    public void testVirtioSoundExact1xPacingOneAndTwoInFlightAndIdleReanchor() throws Exception {
        // 1. 1-period-in-flight TX (20 ms = 960 stereo frames @ 48 kHz) over 1000 ms with 0.3 ms ISR refill gap
        runVirtioSoundTxPacingSim(1, 20, 1000);
        // 2. 2-periods-in-flight TX over 1000 ms
        runVirtioSoundTxPacingSim(2, 20, 1000);
        // 3. 1-period-in-flight RX capture over 1000 ms
        runVirtioSoundRxPacingSim(1, 20, 1000);
    }

    private static void runVirtioSoundTxPacingSim(int inFlight, int periodMs, int durationMs) throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        AudioHostChannel ch = new AudioHostChannel();
        VirtioSoundDevice dev = new VirtioSoundDevice(ram, plic, ch);
        final long[] now = new long[] { 100_000_000L };
        dev.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });

        try {
            dev.write32(VirtioSoundDevice.REG_STATUS, 0);
            dev.write32(VirtioSoundDevice.REG_STATUS, 0x0B);
            setupVirtioQueue(dev, VirtioSoundDevice.QUEUE_CONTROL, 16, CTRL_DESC, CTRL_AVAIL, CTRL_USED);
            setupVirtioQueue(dev, VirtioSoundDevice.QUEUE_TX, 32, TX_DESC, TX_AVAIL, TX_USED);
            dev.write32(VirtioSoundDevice.REG_STATUS, 0x0F);

            int framesPerPeriod = (48000 * periodMs) / 1000;
            int pcmBytes = framesPerPeriod * 4;
            int ctrlSeq = 0;
            sendVirtioSetParams(ram, dev, ctrlSeq++, 0, pcmBytes * Math.max(2, inFlight), pcmBytes, 2,
                VirtioSoundDevice.VIRTIO_SND_PCM_FMT_S16, VirtioSoundDevice.VIRTIO_SND_PCM_RATE_48000);
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_PREPARE, 0);
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_START, 0);

            // Populate 1 period of 440 Hz stereo PCM
            ram.write32(TX_PCM_BUF, VirtioSoundDevice.STREAM_PLAYBACK);
            for (int i = 0; i < framesPerPeriod; i++) {
                short s = (short) Math.round(16000.0 * Math.sin(2.0 * Math.PI * 440.0 * (i / 48000.0)));
                ram.write16(TX_PCM_BUF + 4L + (long) i * 4L, s & 0xFFFF);
                ram.write16(TX_PCM_BUF + 4L + (long) i * 4L + 2L, s & 0xFFFF);
            }
            writeVirtioDesc(ram, TX_DESC, 0, TX_PCM_BUF, 4 + pcmBytes, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
            writeVirtioDesc(ram, TX_DESC, 1, TX_ST_BUF, 8, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);

            int availIdx = 0;
            int seenUsed = 0;
            // Submit initial in-flight periods
            for (int k = 0; k < inFlight; k++) {
                ram.write16(TX_AVAIL + 4L + (long) (availIdx % 32) * 2L, 0);
                availIdx++;
            }
            ram.write16(TX_AVAIL + 2L, availIdx & 0xFFFF);
            dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_TX);

            long pendingIsrRefillAt = -1L;
            int pendingRefills = 0;
            short[] drainBuf = new short[framesPerPeriod * 2];

            // Step in 100 us increments over durationMs (simulating real 0.3 ms guest ISR refill delay + periodic poll)
            long startNanos = now[0];
            long endNanos = startNanos + (long) durationMs * 1_000_000L;
            long stepNanos = 100_000L; // 0.1 ms
            long nextDrainAt = startNanos + 20_000_000L;

            while (now[0] < endNanos) {
                dev.poll();
                int usedNow = ram.read16(TX_USED + 2L) & 0xFFFF;
                int newlyDone = (usedNow - seenUsed) & 0xFFFF;
                if (newlyDone > 0) {
                    seenUsed = usedNow;
                    pendingRefills += newlyDone;
                    if (pendingIsrRefillAt < 0L) {
                        pendingIsrRefillAt = now[0] + 300_000L; // 0.3 ms ISR refill latency
                    }
                }
                if (pendingRefills > 0 && now[0] >= pendingIsrRefillAt) {
                    for (int r = 0; r < pendingRefills; r++) {
                        ram.write16(TX_AVAIL + 4L + (long) (availIdx % 32) * 2L, 0);
                        availIdx++;
                    }
                    pendingRefills = 0;
                    pendingIsrRefillAt = -1L;
                    ram.write16(TX_AVAIL + 2L, availIdx & 0xFFFF);
                    dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_TX);
                }
                // Drain AudioHostChannel at real-time 1x rate (960 frames every 20 ms)
                if (now[0] >= nextDrainAt) {
                    ch.readPlaybackFrames(drainBuf, 0, framesPerPeriod);
                    nextDrainAt += 20_000_000L;
                }
                now[0] += stepNanos;
            }

            double expected = (double) durationMs / (double) periodMs;
            double completed = (double) dev.getTxTransfersCompleted();
            double ratio = completed / expected;
            assertTrue("VirtioSound TX (inFlight=" + inFlight + ") pacing ratio must be in [0.98, 1.02], got " + ratio
                + " (" + completed + " / " + expected + ")", ratio >= 0.98 && ratio <= 1.02);
            assertEquals("VirtioSound TX (inFlight=" + inFlight + ") must drop 0 frames", 0L,
                ch.getPlaybackDroppedFrames());

            // Verify >100 ms idle cleanly re-anchors without bursting 4 newly submitted periods at once
            long beforeIdle = dev.getTxTransfersCompleted();
            // Drain any remaining pending TX first
            for (int ms = 0; ms < periodMs * (inFlight + 2); ms++) {
                now[0] += 1_000_000L;
                dev.poll();
            }
            long afterDrain = dev.getTxTransfersCompleted();
            assertTrue(afterDrain >= beforeIdle);
            now[0] += 250_000_000L; // 250 ms idle (> 100 ms)
            dev.poll();
            // Submit 4 periods simultaneously after long idle -> ONLY 1 should complete immediately!
            for (int k = 0; k < 4; k++) {
                ram.write16(TX_AVAIL + 4L + (long) (availIdx % 32) * 2L, 0);
                availIdx++;
            }
            ram.write16(TX_AVAIL + 2L, availIdx & 0xFFFF);
            dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_TX);
            assertEquals("After >100 ms idle, submitting 4 periods must complete only 1 immediately (no burst)",
                afterDrain + 1L, dev.getTxTransfersCompleted());
        } finally {
            dev.close();
            ch.close();
        }
    }

    private static void runVirtioSoundRxPacingSim(int inFlight, int periodMs, int durationMs) throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        AudioHostChannel ch = new AudioHostChannel();
        VirtioSoundDevice dev = new VirtioSoundDevice(ram, plic, ch);
        final long[] now = new long[] { 200_000_000L };
        dev.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });

        try {
            dev.write32(VirtioSoundDevice.REG_STATUS, 0);
            dev.write32(VirtioSoundDevice.REG_STATUS, 0x0B);
            setupVirtioQueue(dev, VirtioSoundDevice.QUEUE_CONTROL, 16, CTRL_DESC, CTRL_AVAIL, CTRL_USED);
            setupVirtioQueue(dev, VirtioSoundDevice.QUEUE_RX, 32, RX_DESC, RX_AVAIL, RX_USED);
            dev.write32(VirtioSoundDevice.REG_STATUS, 0x0F);

            int framesPerPeriod = (48000 * periodMs) / 1000;
            int pcmBytes = framesPerPeriod * 2; // mono capture
            int ctrlSeq = 0;
            sendVirtioSetParams(ram, dev, ctrlSeq++, 1, pcmBytes * 2, pcmBytes, 1,
                VirtioSoundDevice.VIRTIO_SND_PCM_FMT_S16, VirtioSoundDevice.VIRTIO_SND_PCM_RATE_48000);
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_PREPARE, 1);
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_START, 1);

            ram.write32(REQ_BUF + 0x100L, VirtioSoundDevice.STREAM_CAPTURE);
            writeVirtioDesc(ram, RX_DESC, 0, REQ_BUF + 0x100L, 4, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
            writeVirtioDesc(ram, RX_DESC, 1, RX_PCM_BUF, pcmBytes,
                VirtioSoundDevice.VRING_DESC_F_WRITE | VirtioSoundDevice.VRING_DESC_F_NEXT, 2);
            writeVirtioDesc(ram, RX_DESC, 2, RX_ST_BUF, 8, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);

            int availIdx = 0;
            int seenUsed = 0;
            for (int k = 0; k < inFlight; k++) {
                ram.write16(RX_AVAIL + 4L + (long) (availIdx % 32) * 2L, 0);
                availIdx++;
            }
            ram.write16(RX_AVAIL + 2L, availIdx & 0xFFFF);
            dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_RX);

            long pendingRefillAt = -1L;
            int pendingRefills = 0;
            long endNanos = now[0] + (long) durationMs * 1_000_000L;
            while (now[0] < endNanos) {
                dev.poll();
                int usedNow = ram.read16(RX_USED + 2L) & 0xFFFF;
                int newlyDone = (usedNow - seenUsed) & 0xFFFF;
                if (newlyDone > 0) {
                    seenUsed = usedNow;
                    pendingRefills += newlyDone;
                    if (pendingRefillAt < 0L) {
                        pendingRefillAt = now[0] + 300_000L;
                    }
                }
                if (pendingRefills > 0 && now[0] >= pendingRefillAt) {
                    for (int r = 0; r < pendingRefills; r++) {
                        ram.write16(RX_AVAIL + 4L + (long) (availIdx % 32) * 2L, 0);
                        availIdx++;
                    }
                    pendingRefills = 0;
                    pendingRefillAt = -1L;
                    ram.write16(RX_AVAIL + 2L, availIdx & 0xFFFF);
                    dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_RX);
                }
                now[0] += 100_000L;
            }

            double expected = (double) durationMs / (double) periodMs;
            double ratio = (double) dev.getRxTransfersCompleted() / expected;
            assertTrue("VirtioSound RX (inFlight=" + inFlight + ") pacing ratio must be in [0.98, 1.02], got " + ratio,
                ratio >= 0.98 && ratio <= 1.02);
        } finally {
            dev.close();
            ch.close();
        }
    }

    @Test
    public void testXhciIsochExact1xPacingSia1AndSia0FrameAlignment() throws Exception {
        // SIA=1 URBs of 1, 4, and 8 frames with 0.3 ms guest ISR refill gaps -> exact 1.000x pacing!
        runXhciIsochPacingSim(1, true, 1000);
        runXhciIsochPacingSim(4, true, 1000);
        runXhciIsochPacingSim(8, true, 1000);
        // SIA=0 explicit FrameID scheduling -> exact 1.000x pacing AND exact MFINDEX boundary alignment!
        runXhciIsochPacingSim(4, false, 1000);
        verifyXhciSia0ExactFrameBoundaryAlignment();
    }

    private static void runXhciIsochPacingSim(int framesPerUrb, boolean sia1, int durationMs) throws Exception {
        XhciRig rig = createXhciAudioRig(100_000_000L);
        try {
            // Prepare 1 ms (48 stereo frames = 192 bytes) PCM packet
            byte[] pcm1ms = new byte[192];
            for (int i = 0; i < 48; i++) {
                short s = (short) Math.round(14000.0 * Math.sin(2.0 * Math.PI * 440.0 * (i / 48000.0)));
                pcm1ms[i * 4] = (byte) (s & 0xFF);
                pcm1ms[i * 4 + 1] = (byte) ((s >>> 8) & 0xFF);
                pcm1ms[i * 4 + 2] = (byte) (s & 0xFF);
                pcm1ms[i * 4 + 3] = (byte) ((s >>> 8) & 0xFF);
            }
            rig.ram.writeBytes(DATA_BUF, pcm1ms, 0, pcm1ms.length);

            IsochRingWriter ring = new IsochRingWriter(rig.ram, EP2_OUT_RING, ISOCH_RING_SLOTS);
            int curTargetFrame = 0;
            // Submit first URB
            for (int f = 0; f < framesPerUrb; f++) {
                int frameId = sia1 ? 0 : (curTargetFrame++ & 0x7FF);
                ring.pushIsochTd(DATA_BUF, 192, sia1, frameId, f == framesPerUrb - 1);
            }
            rig.ringAudioOutDoorbell();

            long startNanos = rig.now[0];
            long endNanos = startNanos + (long) durationMs * 1_000_000L;
            long pendingRefillAt = -1L;
            int pendingUrbs = 0;
            long nextDrainAt = startNanos + 20_000_000L;
            short[] drainBuf = new short[960 * 2];

            while (rig.now[0] < endNanos) {
                rig.xhci.poll();
                // Drain completed transfer events (1 IOC per URB)
                int completedUrbs = 0;
                while (rig.evCur.pop() != null) {
                    completedUrbs++;
                }
                if (completedUrbs > 0) {
                    rig.evCur.ack();
                    pendingUrbs += completedUrbs;
                    if (pendingRefillAt < 0L) {
                        pendingRefillAt = rig.now[0] + 300_000L; // 0.3 ms guest ISR refill gap
                    }
                }
                if (pendingUrbs > 0 && rig.now[0] >= pendingRefillAt) {
                    for (int u = 0; u < pendingUrbs; u++) {
                        for (int f = 0; f < framesPerUrb; f++) {
                            int frameId = sia1 ? 0 : (curTargetFrame++ & 0x7FF);
                            ring.pushIsochTd(DATA_BUF, 192, sia1, frameId, f == framesPerUrb - 1);
                        }
                    }
                    pendingUrbs = 0;
                    pendingRefillAt = -1L;
                    rig.ringAudioOutDoorbell();
                }
                if (rig.now[0] >= nextDrainAt) {
                    rig.ch.readPlaybackFrames(drainBuf, 0, 960);
                    nextDrainAt += 20_000_000L;
                }
                rig.now[0] += 100_000L; // 0.1 ms step
            }

            double completed = (double) rig.xhci.getIsochOutCompleted();
            double expected = (double) durationMs;
            double ratio = completed / expected;
            String label = (sia1 ? "SIA=1" : "SIA=0") + " urb=" + framesPerUrb;
            assertTrue("xHCI Isoch (" + label + ") pacing ratio must be in [0.98, 1.02], got " + ratio + " ("
                + completed + " / " + expected + ")", ratio >= 0.98 && ratio <= 1.02);
            assertEquals("xHCI Isoch (" + label + ") must drop 0 frames in AudioHostChannel", 0L,
                rig.ch.getPlaybackDroppedFrames());
        } finally {
            rig.ch.close();
        }
    }

    private static void verifyXhciSia0ExactFrameBoundaryAlignment() throws Exception {
        // Controller starts at t = 100.000 ms (MFINDEX = 0, Frame 0 starts at 100.000 ms).
        XhciRig rig = createXhciAudioRig(100_000_000L);
        try {
            byte[] pcm1ms = new byte[192];
            rig.ram.writeBytes(DATA_BUF, pcm1ms, 0, pcm1ms.length);
            IsochRingWriter ring = new IsochRingWriter(rig.ram, EP2_OUT_RING, ISOCH_RING_SLOTS);

            // Advance 5.700 ms into Frame 5 -> Frame 6 boundary is at EXACT 106.000 ms (0.300 ms ahead!)
            rig.now[0] = 105_700_000L;
            ring.pushIsochTd(DATA_BUF, 192, false, 6, true);
            rig.ringAudioOutDoorbell();
            assertEquals("Frame 6 TD submitted at 105.700 ms must wait for Frame 6 boundary", 0L,
                rig.xhci.getIsochOutCompleted());

            // At 105.999 ms: still Frame 5 -> MUST NOT execute early!
            rig.now[0] = 105_999_000L;
            rig.xhci.poll();
            assertEquals("Frame 6 TD must not execute at 105.999 ms", 0L, rig.xhci.getIsochOutCompleted());

            // At EXACT 106.000 ms (only 0.300 ms after 105.700 ms, NOT 106.700 ms!): MUST execute on exact boundary!
            rig.now[0] = 106_000_000L;
            assertTrue("Frame 6 TD must execute at exact 106.000 ms boundary (zero 0.7 ms drift!)", rig.xhci.poll());
            assertEquals(1L, rig.xhci.getIsochOutCompleted());
        } finally {
            rig.ch.close();
        }
    }

    @Test
    public void testAc97MomentaryLviUnderrunPreservesChannelActiveAndResampler() throws Exception {
        RamMemory ram = new RamMemory(RAM_BASE, 512 * 1024);
        AudioHostChannel ch = new AudioHostChannel();
        PciAc97AudioDevice ac97 = new PciAc97AudioDevice(ram, ch);
        final long[] now = new long[] { 50_000_000L };
        ac97.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });

        try {
            // Configure 44.1 kHz playback so AudioHostChannel runs its stateful windowed-sinc resampler
            ac97.writeBar(PciAc97AudioDevice.BAR_NAM, PciAc97AudioDevice.MIX_PCM_FRONT_DAC_RATE, 2, 44100);
            long bdlAddr = RAM_BASE + 0x1000L;
            long buf0 = RAM_BASE + 0x4000L;
            long buf1 = RAM_BASE + 0x8000L;
            int framesPerBuf = 441; // 10 ms @ 44.1 kHz
            int samplesPerBuf = framesPerBuf * 2;
            for (int f = 0; f < framesPerBuf * 2; f++) {
                short s = (short) Math.round(18000.0 * Math.sin(2.0 * Math.PI * 440.0 * (f / 44100.0)));
                long dst = (f < framesPerBuf) ? (buf0 + (long) f * 4L) : (buf1 + (long) (f - framesPerBuf) * 4L);
                ram.write16(dst, s & 0xFFFF);
                ram.write16(dst + 2L, s & 0xFFFF);
            }
            ram.write32(bdlAddr, (int) buf0);
            ram.write32(bdlAddr + 4L, samplesPerBuf | PciAc97AudioDevice.BDL_FLAG_IOC);
            ram.write32(bdlAddr + 8L, (int) buf1);
            ram.write32(bdlAddr + 12L, samplesPerBuf | PciAc97AudioDevice.BDL_FLAG_IOC);

            int poBase = PciAc97AudioDevice.ENGINE_PO * 0x10;
            ac97.writeBar(PciAc97AudioDevice.BAR_NABM, poBase + PciAc97AudioDevice.BM_BDBAR, 4, bdlAddr);
            ac97.writeBar(PciAc97AudioDevice.BAR_NABM, poBase + PciAc97AudioDevice.BM_LVI, 1, 0); // only entry 0 first
            ac97.writeBar(PciAc97AudioDevice.BAR_NABM, poBase + PciAc97AudioDevice.BM_CR, 1,
                PciAc97AudioDevice.CR_RPBM | PciAc97AudioDevice.CR_IOCE | PciAc97AudioDevice.CR_LVBIE);
            assertTrue(ch.isPlaybackActive());

            // Finish entry 0 -> hits momentary civ == lvi underrun (SR_CELV | SR_DCH) while CR_RPBM is still 1!
            now[0] += 10_000_000L;
            ac97.poll();
            int sr = (int) ac97.readBar(PciAc97AudioDevice.BAR_NABM, poBase + PciAc97AudioDevice.BM_SR, 2);
            assertTrue("Expected SR_CELV on civ == lvi tail wait", (sr & PciAc97AudioDevice.SR_CELV) != 0);
            assertTrue("Momentary civ == lvi underrun MUST keep AudioHostChannel playbackActive=true (no resampler reset!)",
                ch.isPlaybackActive());

            // Guest ISR updates LVI=1 -> resumes seamlessly across boundary with zero click!
            ac97.writeBar(PciAc97AudioDevice.BAR_NABM, poBase + PciAc97AudioDevice.BM_LVI, 1, 1);
            now[0] += 10_000_000L;
            ac97.poll();
            int avail = ch.availablePlaybackFrames();
            assertTrue("Expected ~956 canonical 48 kHz frames across 20 ms 44.1 kHz playback, got " + avail,
                avail >= 945 && avail <= 965);
            short[] out = new short[avail * 2];
            assertEquals(avail, ch.readPlaybackFrames(out, 0, avail));
            int maxJump = 0;
            for (int i = 10; i < avail; i++) {
                int diff = Math.abs(out[i * 2] - out[(i - 1) * 2]);
                if (diff > maxJump) {
                    maxJump = diff;
                }
            }
            double theoSlope = 18000.0 * 2.0 * Math.PI * 440.0 / 48000.0;
            assertTrue("Resuming across AC97 LVI wait must have zero resampler-reset click: maxJump=" + maxJump
                + " vs theoSlope=" + theoSlope, maxJump <= 1.25 * theoSlope);

            // Explicit stop (clear CR_RPBM) MUST deactivate AudioHostChannel
            ac97.writeBar(PciAc97AudioDevice.BAR_NABM, poBase + PciAc97AudioDevice.BM_CR, 1, 0);
            assertFalse("Clearing CR_RPBM must deactivate AudioHostChannel playback", ch.isPlaybackActive());
        } finally {
            ac97.close();
            ch.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static void setupVirtioQueue(VirtioSoundDevice dev, int qIdx, int num, long desc, long avail, long used) {
        dev.write32(VirtioSoundDevice.REG_QUEUE_SEL, qIdx);
        dev.write32(VirtioSoundDevice.REG_QUEUE_NUM, num);
        dev.write32(VirtioSoundDevice.REG_QUEUE_DESC_LOW, (int) desc);
        dev.write32(VirtioSoundDevice.REG_QUEUE_DESC_HIGH, (int) (desc >>> 32));
        dev.write32(VirtioSoundDevice.REG_QUEUE_DRIVER_LOW, (int) avail);
        dev.write32(VirtioSoundDevice.REG_QUEUE_DRIVER_HIGH, (int) (avail >>> 32));
        dev.write32(VirtioSoundDevice.REG_QUEUE_DEVICE_LOW, (int) used);
        dev.write32(VirtioSoundDevice.REG_QUEUE_DEVICE_HIGH, (int) (used >>> 32));
        dev.write32(VirtioSoundDevice.REG_QUEUE_READY, 1);
    }

    private static void submitVirtioControl(RamMemory ram, VirtioSoundDevice dev, int seq, int reqLen, int respLen)
        throws Exception {
        writeVirtioDesc(ram, CTRL_DESC, 0, REQ_BUF, reqLen, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
        writeVirtioDesc(ram, CTRL_DESC, 1, RESP_BUF, respLen, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(CTRL_AVAIL + 4L + (long) (seq % 16) * 2L, 0);
        ram.write16(CTRL_AVAIL + 2L, seq + 1);
        dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_CONTROL);
        assertEquals((seq + 1) & 0xFFFF, ram.read16(CTRL_USED + 2L) & 0xFFFF);
    }

    private static void sendVirtioSetParams(RamMemory ram, VirtioSoundDevice dev, int seq, int sid, int bufBytes,
        int perBytes, int ch, int fmt, int rate) throws Exception {
        ram.write32(REQ_BUF, VirtioSoundDevice.VIRTIO_SND_R_PCM_SET_PARAMS);
        ram.write32(REQ_BUF + 4L, sid);
        ram.write32(REQ_BUF + 8L, bufBytes);
        ram.write32(REQ_BUF + 12L, perBytes);
        ram.write32(REQ_BUF + 16L, 0);
        ram.write8(REQ_BUF + 20L, (byte) ch);
        ram.write8(REQ_BUF + 21L, (byte) fmt);
        ram.write8(REQ_BUF + 22L, (byte) rate);
        ram.write8(REQ_BUF + 23L, (byte) 0);
        submitVirtioControl(ram, dev, seq, 24, 4);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RESP_BUF));
    }

    private static void sendVirtioSimpleCmd(RamMemory ram, VirtioSoundDevice dev, int seq, int code, int sid)
        throws Exception {
        ram.write32(REQ_BUF, code);
        ram.write32(REQ_BUF + 4L, sid);
        submitVirtioControl(ram, dev, seq, 8, 4);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RESP_BUF));
    }

    private static void writeVirtioDesc(RamMemory ram, long base, int idx, long addr, int len, int flags, int next)
        throws Exception {
        long d = base + (long) idx * 16L;
        ram.write64(d, addr);
        ram.write32(d + 8L, len);
        ram.write16(d + 12L, flags);
        ram.write16(d + 14L, next);
    }

    private static final class XhciRig {

        final RamMemory ram;
        final PhysicalBus bus;
        final XhciUsbPciDevice xhci;
        final AudioHostChannel ch;
        final long[] now;
        final EventCursor evCur;
        final int slotId;

        XhciRig(RamMemory ram, PhysicalBus bus, XhciUsbPciDevice xhci, AudioHostChannel ch, long[] now,
            EventCursor evCur, int slotId) {
            this.ram = ram;
            this.bus = bus;
            this.xhci = xhci;
            this.ch = ch;
            this.now = now;
            this.evCur = evCur;
            this.slotId = slotId;
        }

        void ringAudioOutDoorbell() throws Exception {
            bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, UsbAudioDevice.EP_PLAYBACK_OUT_DCI);
        }
    }

    private static XhciRig createXhciAudioRig(long initialNanos) throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        PhysicalBus bus = new PhysicalBus(ram);
        PciEcamHostBridge bridge = new PciEcamHostBridge(plic);
        XhciUsbPciDevice xhci = new XhciUsbPciDevice(ram);
        bridge.attachDevice(XHCI_SLOT, xhci);
        bus.registerDevice(bridge);
        bus.registerDevice(bridge.getMmioWindow());

        final long[] now = new long[] { initialNanos };
        xhci.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });

        bus.write32(ECAM + ((long) XHCI_SLOT << 15) + PciDevice.REG_BAR0, (int) BAR0);
        bus.write16(ECAM + ((long) XHCI_SLOT << 15) + PciDevice.REG_COMMAND,
            PciDevice.CMD_MEM_SPACE | PciDevice.CMD_BUS_MASTER);
        bus.write32(BAR0 + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_HCRST);
        bus.write32(BAR0 + XhciUsbPciDevice.OP_CONFIG, XhciUsbPciDevice.MAX_SLOTS);
        bus.write64(BAR0 + XhciUsbPciDevice.OP_DCBAAP_LO, DCBAA);
        ram.write64(DCBAA + 8L, OUT_CTX_S1);
        bus.write64(BAR0 + XhciUsbPciDevice.OP_CRCR_LO, CMD_RING | XhciUsbPciDevice.CRCR_RCS);
        ram.write64(ERST, EVT_RING);
        ram.write32(ERST + 8L, EVT_RING_SIZE);
        bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_ERSTSZ, 1);
        bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERDP_LO, EVT_RING);
        bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERSTBA_LO, ERST);
        bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_IMAN, XhciUsbPciDevice.IMAN_IE | XhciUsbPciDevice.IMAN_IP);
        bus.write32(BAR0 + XhciUsbPciDevice.OP_USBCMD, XhciUsbPciDevice.USBCMD_RS | XhciUsbPciDevice.USBCMD_INTE);

        EventCursor evCur = new EventCursor(ram, bus);
        evCur.drainAll();

        AudioHostChannel ch = new AudioHostChannel();
        UsbAudioDevice usbAudio = new UsbAudioDevice(ch);
        assertTrue(xhci.attachAudioDevice(usbAudio, false));
        xhci.poll();
        evCur.drainAll();

        long p3Reg = BAR0 + XhciUsbPciDevice.OP_PORTS_BASE + 2L * XhciUsbPciDevice.PORT_REG_STRIDE;
        bus.write32(p3Reg, XhciUsbPciDevice.PORTSC_CSC);
        bus.write32(p3Reg, XhciUsbPciDevice.PORTSC_PR);
        bus.write32(p3Reg, XhciUsbPciDevice.PORTSC_PRC);
        evCur.drainAll();

        int cmdIdx = 0;
        writeTrb(ram, CMD_RING, cmdIdx++, 0L, 0, (XhciUsbPciDevice.CMD_ENABLE_SLOT << 10) | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        long[] ev = evCur.pop();
        assertNotNull(ev);
        int slotId = ((int) ev[2] >>> 24) & 0xFF;
        evCur.ack();

        // Address Device (Port 3)
        zeroMem(ram, INPUT_CTX, 0x200);
        ram.write32(INPUT_CTX + 4L, (1 << 0) | (1 << 1));
        ram.write32(INPUT_CTX + 0x20L, (1 << 27) | (XhciUsbPciDevice.SPEED_FULL << 20));
        ram.write32(INPUT_CTX + 0x24L, XhciUsbPciDevice.PORT_AUDIO << 16);
        ram.write32(INPUT_CTX + 0x44L, (64 << 16) | (XhciUsbPciDevice.EP_TYPE_CONTROL << 3) | (3 << 1));
        ram.write64(INPUT_CTX + 0x48L, EP0_RING | 1L);
        writeTrb(ram, CMD_RING, cmdIdx++, INPUT_CTX, 0,
            (slotId << 24) | (XhciUsbPciDevice.CMD_ADDRESS_DEVICE << 10) | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) evCur.pop()[1] >>> 24) & 0xFF);
        evCur.ack();

        // Configure Endpoint: DCI 4 (Isoch OUT, MPS=196)
        zeroMem(ram, INPUT_CTX, 0x200);
        ram.write32(INPUT_CTX + 4L, (1 << 0) | (1 << UsbAudioDevice.EP_PLAYBACK_OUT_DCI));
        ram.write32(INPUT_CTX + 0x20L, (4 << 27) | (XhciUsbPciDevice.SPEED_FULL << 20));
        ram.write32(INPUT_CTX + 0x24L, XhciUsbPciDevice.PORT_AUDIO << 16);
        long ep4Ctx = INPUT_CTX + 0x20L + (long) UsbAudioDevice.EP_PLAYBACK_OUT_DCI * 0x20L;
        ram.write32(ep4Ctx + 4L, (196 << 16) | (XhciUsbPciDevice.EP_TYPE_ISOCH_OUT << 3));
        ram.write64(ep4Ctx + 8L, EP2_OUT_RING | 1L);
        writeTrb(ram, CMD_RING, cmdIdx++, INPUT_CTX, 0,
            (slotId << 24) | (XhciUsbPciDevice.CMD_CONFIGURE_ENDPOINT << 10) | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE, 0);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) evCur.pop()[1] >>> 24) & 0xFF);
        evCur.ack();

        // SET_CONFIGURATION(1) & SET_INTERFACE(1, 1)
        int ep0Idx = 0;
        ep0Idx = sendControlNoData(ram, bus, slotId, EP0_RING, ep0Idx, 0x00, 0x09, 1, 0, evCur);
        sendControlNoData(ram, bus, slotId, EP0_RING, ep0Idx, 0x01, 0x0B, 1, 1, evCur);
        assertTrue(ch.isPlaybackActive());

        return new XhciRig(ram, bus, xhci, ch, now, evCur, slotId);
    }

    private static final class IsochRingWriter {

        private final RamMemory ram;
        private final long base;
        private final int dataSlots;
        private int idx;
        private int cycle = 1;

        IsochRingWriter(RamMemory ram, long base, int totalSlots) throws Exception {
            this.ram = ram;
            this.base = base;
            this.dataSlots = totalSlots - 1;
            zeroMem(ram, base, totalSlots * 16);
        }

        void pushIsochTd(long bufAddr, int len, boolean sia, int frameId, boolean ioc) throws Exception {
            if (idx == dataSlots) {
                // Write LINK TRB with TC=1 back to base, then toggle producer cycle bit
                int linkCtrl = (XhciUsbPciDevice.TRB_LINK << 10) | XhciUsbPciDevice.TRB_TC | cycle;
                writeTrb(ram, base, dataSlots, base, 0, linkCtrl);
                idx = 0;
                cycle ^= 1;
            }
            int ctrl = (XhciUsbPciDevice.TRB_ISOCH << 10) | cycle;
            if (sia) {
                ctrl |= XhciUsbPciDevice.TRB_ISOCH_SIA;
            } else {
                ctrl |= (frameId & 0x7FF) << 20;
            }
            if (ioc) {
                ctrl |= XhciUsbPciDevice.TRB_IOC;
            }
            writeTrb(ram, base, idx++, bufAddr, len, ctrl);
        }
    }

    private static int sendControlNoData(RamMemory ram, PhysicalBus bus, int slotId, long ep0Ring, int idx, int bmReq,
        int bReq, int wVal, int wIdx, EventCursor evCur) throws Exception {
        long setup = (bmReq & 0xFFL) | ((bReq & 0xFFL) << 8) | ((wVal & 0xFFFFL) << 16) | ((wIdx & 0xFFFFL) << 32);
        writeTrb(ram, ep0Ring, idx++, setup, 8,
            (XhciUsbPciDevice.TRB_SETUP << 10) | XhciUsbPciDevice.TRB_IDT | 1);
        writeTrb(ram, ep0Ring, idx++, 0L, 0,
            (1 << 16) | (XhciUsbPciDevice.TRB_STATUS << 10) | XhciUsbPciDevice.TRB_IOC | 1);
        bus.write32(BAR0 + XhciUsbPciDevice.DB_BASE + (long) slotId * 4L, 1);
        long[] ev = evCur.pop();
        assertNotNull(ev);
        assertEquals(XhciUsbPciDevice.COMP_SUCCESS, ((int) ev[1] >>> 24) & 0xFF);
        evCur.ack();
        return idx;
    }

    private static void writeTrb(RamMemory ram, long base, int idx, long param, int status, int ctrl) throws Exception {
        long a = base + (long) idx * 16L;
        ram.write64(a, param);
        ram.write32(a + 8L, status);
        ram.write32(a + 12L, ctrl);
    }

    private static void zeroMem(RamMemory ram, long addr, int len) throws Exception {
        ram.writeBytes(addr, new byte[len], 0, len);
    }

    private static final class EventCursor {

        private final RamMemory ram;
        private final PhysicalBus bus;
        private int idx;
        private int cycle = 1;

        EventCursor(RamMemory ram, PhysicalBus bus) {
            this.ram = ram;
            this.bus = bus;
        }

        long[] pop() throws Exception {
            long addr = EVT_RING + (long) idx * 16L;
            int ctrl = ram.read32(addr + 12L);
            if ((ctrl & 1) != cycle) {
                return null;
            }
            long[] ev = new long[] {
                ram.read64(addr),
                ram.read32(addr + 8L) & 0xFFFF_FFFFL,
                ctrl & 0xFFFF_FFFFL
            };
            idx++;
            if (idx >= EVT_RING_SIZE) {
                idx = 0;
                cycle ^= 1;
            }
            return ev;
        }

        void ack() throws Exception {
            long erdp = EVT_RING + (long) idx * 16L;
            bus.write64(BAR0 + XhciUsbPciDevice.RT_IR0_ERDP_LO, erdp | XhciUsbPciDevice.ERDP_EHB);
            bus.write32(BAR0 + XhciUsbPciDevice.RT_IR0_IMAN, XhciUsbPciDevice.IMAN_IE | XhciUsbPciDevice.IMAN_IP);
        }

        void drainAll() throws Exception {
            while (pop() != null) {
                // drain
            }
            ack();
        }
    }

    @Test
    public void testVirtioSoundClockJumpSinglePeriodCapAndStopPrepareStartResume() throws Exception {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        AudioHostChannel ch = new AudioHostChannel();
        VirtioSoundDevice dev = new VirtioSoundDevice(ram, plic, ch);
        final long[] now = new long[] { 100_000_000L };
        dev.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });

        try {
            dev.write32(VirtioSoundDevice.REG_STATUS, 0);
            dev.write32(VirtioSoundDevice.REG_STATUS, 0x0B);
            setupVirtioQueue(dev, VirtioSoundDevice.QUEUE_CONTROL, 16, CTRL_DESC, CTRL_AVAIL, CTRL_USED);
            setupVirtioQueue(dev, VirtioSoundDevice.QUEUE_TX, 32, TX_DESC, TX_AVAIL, TX_USED);
            dev.write32(VirtioSoundDevice.REG_STATUS, 0x0F);

            int framesPerPeriod = 960; // 20 ms @ 48 kHz
            int pcmBytes = framesPerPeriod * 4;
            int ctrlSeq = 0;
            sendVirtioSetParams(
                ram,
                dev,
                ctrlSeq++,
                0,
                pcmBytes * 4,
                pcmBytes,
                2,
                VirtioSoundDevice.VIRTIO_SND_PCM_FMT_S16,
                VirtioSoundDevice.VIRTIO_SND_PCM_RATE_48000);
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_PREPARE, 0);
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_START, 0);

            ram.write32(TX_PCM_BUF, VirtioSoundDevice.STREAM_PLAYBACK);
            for (int i = 0; i < framesPerPeriod; i++) {
                short s = (short) Math.round(12000.0 * Math.sin(2.0 * Math.PI * 440.0 * (i / 48000.0)));
                ram.write16(TX_PCM_BUF + 4L + (long) i * 4L, s & 0xFFFF);
                ram.write16(TX_PCM_BUF + 4L + (long) i * 4L + 2L, s & 0xFFFF);
            }
            writeVirtioDesc(ram, TX_DESC, 0, TX_PCM_BUF, 4 + pcmBytes, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
            writeVirtioDesc(ram, TX_DESC, 1, TX_ST_BUF, 8, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);

            // Queue 4 periods at once
            int availIdx = 0;
            for (int k = 0; k < 4; k++) {
                ram.write16(TX_AVAIL + 4L + (long) (availIdx % 32) * 2L, 0);
                availIdx++;
            }
            ram.write16(TX_AVAIL + 2L, availIdx & 0xFFFF);
            dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_TX);

            // Simulate a 300 ms host GC/autosave clock jump -> MUST complete at most 1 period per poll (no burst XRUN!)
            int usedBeforeJump = ram.read16(TX_USED + 2L) & 0xFFFF;
            now[0] += 300_000_000L;
            dev.poll();
            int usedAfterJump = ram.read16(TX_USED + 2L) & 0xFFFF;
            int completedOnJump = usedAfterJump - usedBeforeJump;
            assertTrue(
                "300 ms clock jump must complete at most 1 period per poll to avoid burst XRUN, got " + completedOnJump,
                completedOnJump <= 1);

            // Now perform PCM_STOP -> PCM_PREPARE -> PCM_START and verify playback resumes cleanly
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_STOP, 0);
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_PREPARE, 0);
            sendVirtioSimpleCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_START, 0);

            int usedBeforeResume = ram.read16(TX_USED + 2L) & 0xFFFF;
            ram.write16(TX_AVAIL + 4L + (long) (availIdx % 32) * 2L, 0);
            availIdx++;
            ram.write16(TX_AVAIL + 2L, availIdx & 0xFFFF);
            dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_TX);

            now[0] += 25_000_000L;
            dev.poll();
            int usedAfterResume = ram.read16(TX_USED + 2L) & 0xFFFF;
            assertTrue(
                "PCM_STOP -> PCM_PREPARE -> PCM_START must resume completing TX periods cleanly",
                usedAfterResume > usedBeforeResume);
        } finally {
            dev.close();
            ch.close();
        }
    }
}
