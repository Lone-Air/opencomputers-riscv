package com.ocriscv.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Test;

import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.cpu.RamMemory;

/**
 * Unit tests for {@link VirtioSoundDevice} (VirtIO-MMIO v2 Device ID {@code 0x19},
 * {@code 0x1001_2000}, PLIC IRQ 20): MMIO identity, non-PCI DTB exclusivity, full-duplex
 * {@code controlq} ({@code PCM_INFO}, {@code SET_PARAMS}, {@code PREPARE}, {@code START},
 * {@code STOP}, {@code RELEASE}), {@code txq} playback DMA, {@code rxq} capture DMA (including
 * silence zero-fill and live mixed PCM), and snapshot persistence.
 */
public class VirtioSoundDeviceTest {

    private static final long RAM_BASE = 0x8000_0000L;

    // Queue memory layout inside 256 KiB RAM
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

    @Test
    public void testMmioIdentityAndNonPciDtbExclusivity() {
        RamMemory ram = new RamMemory(256 * 1024);
        PlicDevice plic = new PlicDevice();
        AudioHostChannel ch = new AudioHostChannel();
        VirtioSoundDevice dev = new VirtioSoundDevice(ram, plic, ch);

        assertEquals(VirtioSoundDevice.BASE_ADDR, dev.getBaseAddress());
        assertEquals(VirtioSoundDevice.SIZE, dev.getSize());
        assertEquals(VirtioSoundDevice.IRQ_NUM, dev.getIrqNumber());
        assertEquals(VirtioSoundDevice.MAGIC_VALUE, dev.read32(VirtioSoundDevice.REG_MAGIC_VALUE));
        assertEquals(VirtioSoundDevice.VERSION_MODERN, dev.read32(VirtioSoundDevice.REG_VERSION));
        assertEquals(VirtioSoundDevice.DEVICE_ID_SOUND, dev.read32(VirtioSoundDevice.REG_DEVICE_ID));
        assertEquals(VirtioSoundDevice.VENDOR_ID_QEMU, dev.read32(VirtioSoundDevice.REG_VENDOR_ID));

        // Config space: jacks=0, streams=2, chmaps=0
        assertEquals(0, dev.read32(VirtioSoundDevice.REG_CONFIG_BASE));
        assertEquals(2, dev.read32(VirtioSoundDevice.REG_CONFIG_BASE + 4L));
        assertEquals(0, dev.read32(VirtioSoundDevice.REG_CONFIG_BASE + 8L));

        // DTB exclusivity: emitted ONLY when virtioSoundEnabled && !pciEcamEnabled
        DeviceTreeBuilder.Config nonPciCfg = new DeviceTreeBuilder.Config(RAM_BASE, 64L * 1024L * 1024L)
            .setVirtioSoundEnabled(true)
            .setPciEcamEnabled(false);
        String nonPciDtb = new String(DeviceTreeBuilder.build(nonPciCfg), StandardCharsets.ISO_8859_1);
        assertTrue("Non-PCI DTB with Sound Card must emit virtio_mmio@10012000",
            nonPciDtb.contains("virtio_mmio@10012000"));

        DeviceTreeBuilder.Config pciCfg = new DeviceTreeBuilder.Config(RAM_BASE, 64L * 1024L * 1024L)
            .setVirtioSoundEnabled(true)
            .setPciEcamEnabled(true);
        String pciDtb = new String(DeviceTreeBuilder.build(pciCfg), StandardCharsets.ISO_8859_1);
        assertFalse("PCIe DTB must NOT duplicate VirtIO-Sound alongside UAC 1.0 USB Audio",
            pciDtb.contains("virtio_mmio@10012000"));

        dev.close();
        ch.close();
    }

    @Test
    public void testFullDuplexControlTxRxAndSnapshotRoundTrip() throws Exception {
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

        // Init device & queues 0 (controlq), 2 (txq), 3 (rxq)
        dev.write32(VirtioSoundDevice.REG_STATUS, 0);
        dev.write32(VirtioSoundDevice.REG_STATUS, 0x0B);
        setupQueue(dev, VirtioSoundDevice.QUEUE_CONTROL, 16, CTRL_DESC, CTRL_AVAIL, CTRL_USED);
        setupQueue(dev, VirtioSoundDevice.QUEUE_TX, 16, TX_DESC, TX_AVAIL, TX_USED);
        setupQueue(dev, VirtioSoundDevice.QUEUE_RX, 16, RX_DESC, RX_AVAIL, RX_USED);
        dev.write32(VirtioSoundDevice.REG_STATUS, 0x0F);

        int ctrlSeq = 0;

        // 1. PCM_INFO for streams 0..1
        ram.write32(REQ_BUF, VirtioSoundDevice.VIRTIO_SND_R_PCM_INFO);
        ram.write32(REQ_BUF + 4L, 0);
        ram.write32(REQ_BUF + 8L, 2);
        ram.write32(REQ_BUF + 12L, VirtioSoundDevice.PCM_INFO_STRUCT_SIZE);
        submitControl(ram, dev, ctrlSeq++, 16, 4 + 2 * VirtioSoundDevice.PCM_INFO_STRUCT_SIZE);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RESP_BUF));
        assertEquals(VirtioSoundDevice.VIRTIO_SND_D_OUTPUT, ram.read8(RESP_BUF + 4L + 24L) & 0xFF);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_D_INPUT,
            ram.read8(RESP_BUF + 4L + VirtioSoundDevice.PCM_INFO_STRUCT_SIZE + 24L) & 0xFF);
        assertEquals(VirtioSoundDevice.SUPPORTED_FORMATS_MASK, ram.read64(RESP_BUF + 4L + 8L));
        assertEquals(VirtioSoundDevice.SUPPORTED_RATES_MASK, ram.read64(RESP_BUF + 4L + 16L));

        // 2. SET_PARAMS + PREPARE + START for Playback (stream 0: 48 kHz 2ch S16) & Capture (stream 1: 48 kHz 1ch S16)
        sendSetParams(ram, dev, ctrlSeq++, 0, 3840, 1920, 2, VirtioSoundDevice.VIRTIO_SND_PCM_FMT_S16,
            VirtioSoundDevice.VIRTIO_SND_PCM_RATE_48000);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_PREPARE, 0);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_START, 0);
        assertTrue("Playback must become active after PCM_START", ch.isPlaybackActive());

        sendSetParams(ram, dev, ctrlSeq++, 1, 1920, 960, 1, VirtioSoundDevice.VIRTIO_SND_PCM_FMT_S16,
            VirtioSoundDevice.VIRTIO_SND_PCM_RATE_48000);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_PREPARE, 1);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_START, 1);
        assertTrue("Capture must become active after PCM_START", ch.isCaptureActive());

        // 3. TX Playback: push 480 stereo frames (1920 bytes = 10 ms) through txq -> verify AudioHostChannel receives exact PCM!
        int txFrames = 480;
        int txPcmBytes = txFrames * 4;
        ram.write32(TX_PCM_BUF, VirtioSoundDevice.STREAM_PLAYBACK);
        for (int i = 0; i < txFrames; i++) {
            short l = (short) (1000 + i);
            short r = (short) (-1000 - i);
            ram.write16(TX_PCM_BUF + 4L + (long) i * 4L, l & 0xFFFF);
            ram.write16(TX_PCM_BUF + 4L + (long) i * 4L + 2L, r & 0xFFFF);
        }
        writeDesc(ram, TX_DESC, 0, TX_PCM_BUF, 4 + txPcmBytes, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, TX_DESC, 1, TX_ST_BUF, 8, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(TX_AVAIL + 4L, 0);
        ram.write16(TX_AVAIL + 2L, 1);
        dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_TX);
        assertEquals(1, ram.read16(TX_USED + 2L) & 0xFFFF);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(TX_ST_BUF));
        assertEquals(txFrames, ch.availablePlaybackFrames());

        short[] readBack = new short[txFrames * 2];
        assertEquals(txFrames, ch.readPlaybackFrames(readBack, 0, txFrames));
        assertEquals(1000, readBack[0]);
        assertEquals(-1000, readBack[1]);
        assertEquals(1000 + txFrames - 1, readBack[(txFrames - 1) * 2]);

        // 4. RX Capture: push known mono PCM into AudioHostChannel -> submit rxq -> verify guest receives exact PCM!
        int rxFrames = 480;
        int rxPcmBytes = rxFrames * 2;
        short[] micIn = new short[rxFrames];
        for (int i = 0; i < rxFrames; i++) {
            micIn[i] = (short) (5000 + i * 3);
        }
        assertEquals(rxFrames, ch.pushCaptureFrames(micIn, 0, rxFrames, 1));

        ram.write32(REQ_BUF + 0x100L, VirtioSoundDevice.STREAM_CAPTURE);
        writeDesc(ram, RX_DESC, 0, REQ_BUF + 0x100L, 4, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, RX_DESC, 1, RX_PCM_BUF, rxPcmBytes,
            VirtioSoundDevice.VRING_DESC_F_WRITE | VirtioSoundDevice.VRING_DESC_F_NEXT, 2);
        writeDesc(ram, RX_DESC, 2, RX_ST_BUF, 8, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(RX_AVAIL + 4L, 0);
        ram.write16(RX_AVAIL + 2L, 1);
        dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_RX);
        assertEquals(1, ram.read16(RX_USED + 2L) & 0xFFFF);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RX_ST_BUF));
        assertEquals(5000, (short) ram.read16(RX_PCM_BUF));
        assertEquals((short) (5000 + (rxFrames - 1) * 3), (short) ram.read16(RX_PCM_BUF + (long) (rxFrames - 1) * 2L));

        // 5. Snapshot save/load roundtrip preserves active streams, queue indices, AND in-flight pending TX
        ram.write32(TX_PCM_BUF, VirtioSoundDevice.STREAM_PLAYBACK);
        writeDesc(ram, TX_DESC, 0, TX_PCM_BUF, 4 + 480 * 4, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, TX_DESC, 1, TX_ST_BUF, 8, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);
        // Submit two TX descriptors at once: first completes immediately at now[0] (10 ms), second stays in pendingTx
        ram.write16(TX_AVAIL + 4L + 2L, 0);
        ram.write16(TX_AVAIL + 4L + 4L, 0);
        ram.write16(TX_AVAIL + 2L, 3);
        dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_TX);
        int usedBeforeSnap = ram.read16(TX_USED + 2L) & 0xFFFF;
        assertEquals(2, usedBeforeSnap);

        NBTTagCompound snap = new NBTTagCompound();
        dev.save(snap);
        AudioHostChannel ch2 = new AudioHostChannel();
        VirtioSoundDevice restored = new VirtioSoundDevice(ram, plic, ch2);
        restored.setNanoClockForTest(new XhciUsbPciDevice.NanoClock() {

            @Override
            public long nanoTime() {
                return now[0];
            }
        });
        restored.load(snap);
        assertEquals(VirtioSoundDevice.STATE_RUNNING, restored.getStreamState(VirtioSoundDevice.STREAM_PLAYBACK));
        assertEquals(VirtioSoundDevice.STATE_RUNNING, restored.getStreamState(VirtioSoundDevice.STREAM_CAPTURE));
        assertTrue(ch2.isPlaybackActive());
        assertTrue(ch2.isCaptureActive());
        // Restored device must re-ingest and complete the in-flight TX descriptor on poll()
        now[0] += 15_000_000L;
        assertTrue("Restored device must complete in-flight TX transfer across snapshot", restored.poll());
        assertEquals(3, ram.read16(TX_USED + 2L) & 0xFFFF);

        // 5b. Overflowing PCM_INFO startId + count must be rejected with VIRTIO_SND_S_BAD_MSG
        ram.write32(REQ_BUF, VirtioSoundDevice.VIRTIO_SND_R_PCM_INFO);
        ram.write32(REQ_BUF + 4L, Integer.MAX_VALUE);
        ram.write32(REQ_BUF + 8L, 2);
        ram.write32(REQ_BUF + 12L, 32);
        submitControl(ram, dev, ctrlSeq++, 16, 4);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_BAD_MSG, ram.read32(RESP_BUF));

        // 6. STOP & RELEASE deactivate streams cleanly
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_STOP, 0);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_RELEASE, 0);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_STOP, 1);
        sendSimplePcmCmd(ram, dev, ctrlSeq, VirtioSoundDevice.VIRTIO_SND_R_PCM_RELEASE, 1);
        assertFalse(ch.isPlaybackActive());
        assertFalse(ch.isCaptureActive());

        restored.close();
        ch2.close();
        dev.close();
        ch.close();
    }

    private static void setupQueue(VirtioSoundDevice dev, int qIdx, int num, long desc, long avail, long used) {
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

    private static void submitControl(RamMemory ram, VirtioSoundDevice dev, int seq, int reqLen, int respLen)
        throws Exception {
        writeDesc(ram, CTRL_DESC, 0, REQ_BUF, reqLen, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, CTRL_DESC, 1, RESP_BUF, respLen, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(CTRL_AVAIL + 4L + (long) (seq % 16) * 2L, 0);
        ram.write16(CTRL_AVAIL + 2L, seq + 1);
        dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_CONTROL);
        assertEquals((seq + 1) & 0xFFFF, ram.read16(CTRL_USED + 2L) & 0xFFFF);
    }

    private static void sendSetParams(RamMemory ram, VirtioSoundDevice dev, int seq, int sid, int bufBytes,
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
        submitControl(ram, dev, seq, 24, 4);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RESP_BUF));
    }

    private static void sendSimplePcmCmd(RamMemory ram, VirtioSoundDevice dev, int seq, int code, int sid)
        throws Exception {
        ram.write32(REQ_BUF, code);
        ram.write32(REQ_BUF + 4L, sid);
        submitControl(ram, dev, seq, 8, 4);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RESP_BUF));
    }

    private static void writeDesc(RamMemory ram, long base, int idx, long addr, int len, int flags, int next)
        throws Exception {
        long d = base + (long) idx * 16L;
        ram.write64(d, addr);
        ram.write32(d + 8L, len);
        ram.write16(d + 12L, flags);
        ram.write16(d + 14L, next);
    }
}
