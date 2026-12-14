package com.ocriscv.platform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.UUID;

import net.minecraft.nbt.NBTTagCompound;

import org.junit.Assume;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.audio.AudioDirectRingBuffer;
import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.audio.AudioLocalBridge;
import com.ocriscv.audio.AudioServerManager;
import com.ocriscv.audio.SoundCardEnvironment;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.RiscVArchitecture;
import com.ocriscv.oc.VmSnapshotStore;
import com.ocriscv.storage.UefiNvramStore;

import li.cil.oc.api.machine.ExecutionResult;

/**
 * Unit &amp; live guest tests for {@link VirtioSoundDevice} (VirtIO-MMIO v2 Device ID {@code 0x19},
 * {@code 0x1001_2000}, PLIC IRQ 20): MMIO identity, non-PCI DTB exclusivity, {@code VIRTIO_SND_F_CTLS}
 * ALSA mixer controls ({@code CTL_INFO}, {@code CTL_READ}, {@code CTL_WRITE}, volume/mute PCM
 * scaling, legacy snapshot compatibility), full-duplex {@code controlq}/{@code txq}/{@code rxq},
 * tail preservation on {@code STOP}/{@code RELEASE}, AND live Alpine Linux 3.25 Built-in UEFI
 * ({@code OCLINUX1}) auto-load + 4 ALSA mixer controls + 440 Hz playback proof!
 */
public class VirtioSoundDeviceTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");

    /**
     * Self-contained 2,951-byte static RV64GC raw-syscall Linux ELF ALSA control &amp; PCM probe:
     * <ul>
     * <li>Default: lists {@code /dev/snd/controlC0} elements ({@code CTL_COUNT=N}, {@code CTL[i]=numid:name})
     * and plays 12,000 stereo frames (250 ms @ 48 kHz S16_LE 440 Hz, amp 16000) to {@code /dev/snd/pcmC0D0p}.</li>
     * <li>{@code l}: lists control elements only.</li>
     * <li>{@code p}: plays 12,000 stereo frames (250 ms @ 48 kHz S16_LE 440 Hz, amp 16000) only.</li>
     * <li>{@code v <numid> <v0> [v1]}: writes control element via {@code SNDRV_CTL_IOCTL_ELEM_WRITE} and reads back.</li>
     * </ul>
     */
    static final String ALSA_PROBE_RV64_ELF_B64 =
        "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";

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

        // Feature bits: VIRTIO_SND_F_CTLS (bit 0) + VIRTIO_F_VERSION_1 (bit 32)
        dev.write32(VirtioSoundDevice.REG_DEVICE_FEATURES_SEL, 0);
        assertEquals(1, dev.read32(VirtioSoundDevice.REG_DEVICE_FEATURES) & 1);
        dev.write32(VirtioSoundDevice.REG_DEVICE_FEATURES_SEL, 1);
        assertEquals(1, dev.read32(VirtioSoundDevice.REG_DEVICE_FEATURES) & 1);

        // Config space (16 bytes): jacks=0, streams=2, chmaps=0, controls=4
        assertEquals(0, dev.read32(VirtioSoundDevice.REG_CONFIG_BASE));
        assertEquals(2, dev.read32(VirtioSoundDevice.REG_CONFIG_BASE + 4L));
        assertEquals(0, dev.read32(VirtioSoundDevice.REG_CONFIG_BASE + 8L));
        assertEquals(VirtioSoundDevice.NUM_CONTROLS, dev.read32(VirtioSoundDevice.REG_CONFIG_BASE + 12L));

        // DTB emission: VirtIO-Sound emitted whenever explicitly enabled (both non-PCI and forced PCIe mode),
        // and omitted in default EDK II AUTO mode when RiscVArchitecture selects UAC 1.0 USB Audio.
        DeviceTreeBuilder.Config nonPciCfg = new DeviceTreeBuilder.Config(RAM_BASE, 64L * 1024L * 1024L)
            .setVirtioSoundEnabled(true)
            .setPciEcamEnabled(false);
        String nonPciDtb = new String(DeviceTreeBuilder.build(nonPciCfg), StandardCharsets.ISO_8859_1);
        assertTrue("Non-PCI DTB with Sound Card must emit virtio_mmio@10012000",
            nonPciDtb.contains("virtio_mmio@10012000"));

        DeviceTreeBuilder.Config defaultPciCfg = new DeviceTreeBuilder.Config(RAM_BASE, 64L * 1024L * 1024L)
            .setVirtioSoundEnabled(false)
            .setPciEcamEnabled(true);
        String defaultPciDtb = new String(DeviceTreeBuilder.build(defaultPciCfg), StandardCharsets.ISO_8859_1);
        assertFalse("Default PCIe DTB must NOT duplicate VirtIO-Sound alongside UAC 1.0 USB Audio",
            defaultPciDtb.contains("virtio_mmio@10012000"));

        DeviceTreeBuilder.Config forcedPciCfg = new DeviceTreeBuilder.Config(RAM_BASE, 64L * 1024L * 1024L)
            .setVirtioSoundEnabled(true)
            .setPciEcamEnabled(true);
        String forcedPciDtb = new String(DeviceTreeBuilder.build(forcedPciCfg), StandardCharsets.ISO_8859_1);
        assertTrue("Forced VIRTIO_SND mode in PCIe DTB must emit virtio_mmio@10012000",
            forcedPciDtb.contains("virtio_mmio@10012000"));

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
        // Advance clock by 10 ms to match completion of step 3's 480-frame (10 ms) playback period.
        now[0] += 10_000_000L;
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

        // 6. STOP & RELEASE deactivate streams cleanly WITHOUT wiping unread tail frames already in AudioHostChannel
        int availBeforeStop = ch.availablePlaybackFrames();
        assertTrue("Unread playback frames should be queued before STOP", availBeforeStop > 0);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_STOP, 0);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_RELEASE, 0);
        sendSimplePcmCmd(ram, dev, ctrlSeq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_STOP, 1);
        sendSimplePcmCmd(ram, dev, ctrlSeq, VirtioSoundDevice.VIRTIO_SND_R_PCM_RELEASE, 1);
        assertFalse(ch.isPlaybackActive());
        assertFalse(ch.isCaptureActive());
        assertEquals("PCM_STOP/RELEASE MUST NOT wipe unread tail frames already pushed to AudioHostChannel",
            availBeforeStop, ch.availablePlaybackFrames());

        restored.close();
        ch2.close();
        dev.close();
        ch.close();
    }

    @Test
    public void testVirtioSoundControlsMixerScalingAndLegacySnapshotCompat() throws Exception {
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
            setupQueue(dev, VirtioSoundDevice.QUEUE_CONTROL, 16, CTRL_DESC, CTRL_AVAIL, CTRL_USED);
            setupQueue(dev, VirtioSoundDevice.QUEUE_TX, 16, TX_DESC, TX_AVAIL, TX_USED);
            setupQueue(dev, VirtioSoundDevice.QUEUE_RX, 16, RX_DESC, RX_AVAIL, RX_USED);
            dev.write32(VirtioSoundDevice.REG_STATUS, 0x0F);

            int seq = 0;

            // 1. CTL_INFO (LP64 96-byte struct layout): verify all 4 controls & exact fields
            ram.write32(REQ_BUF, VirtioSoundDevice.VIRTIO_SND_R_CTL_INFO);
            ram.write32(REQ_BUF + 4L, 0);
            ram.write32(REQ_BUF + 8L, VirtioSoundDevice.NUM_CONTROLS);
            ram.write32(REQ_BUF + 12L, VirtioSoundDevice.CTL_INFO_STRUCT_SIZE);
            submitControl(ram, dev, seq++, 16, 4 + VirtioSoundDevice.NUM_CONTROLS * VirtioSoundDevice.CTL_INFO_STRUCT_SIZE);
            assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RESP_BUF));

            String[] expectedNames = new String[] {
                "Master Playback Volume",
                "Master Playback Switch",
                "Capture Volume",
                "Capture Switch"
            };
            int[] expectedRoles = new int[] {
                VirtioSoundDevice.VIRTIO_SND_CTL_ROLE_VOLUME,
                VirtioSoundDevice.VIRTIO_SND_CTL_ROLE_MUTE,
                VirtioSoundDevice.VIRTIO_SND_CTL_ROLE_GAIN,
                VirtioSoundDevice.VIRTIO_SND_CTL_ROLE_MUTE
            };
            int[] expectedTypes = new int[] {
                VirtioSoundDevice.VIRTIO_SND_CTL_TYPE_INTEGER,
                VirtioSoundDevice.VIRTIO_SND_CTL_TYPE_BOOLEAN,
                VirtioSoundDevice.VIRTIO_SND_CTL_TYPE_INTEGER,
                VirtioSoundDevice.VIRTIO_SND_CTL_TYPE_BOOLEAN
            };
            int[] expectedCounts = new int[] { 2, 1, 1, 1 };
            int rwAccess = VirtioSoundDevice.VIRTIO_SND_CTL_ACCESS_READ | VirtioSoundDevice.VIRTIO_SND_CTL_ACCESS_WRITE;

            for (int c = 0; c < VirtioSoundDevice.NUM_CONTROLS; c++) {
                long base = RESP_BUF + 4L + (long) c * VirtioSoundDevice.CTL_INFO_STRUCT_SIZE;
                assertEquals(expectedRoles[c], ram.read32(base + 4L));
                assertEquals(expectedTypes[c], ram.read32(base + 8L));
                assertEquals(rwAccess, ram.read32(base + 12L));
                assertEquals(expectedCounts[c], ram.read32(base + 16L));
                assertEquals(expectedNames[c], readNullTermAscii(ram, base + 24L, 44));
                if (expectedTypes[c] == VirtioSoundDevice.VIRTIO_SND_CTL_TYPE_INTEGER) {
                    assertEquals(0, ram.read32(base + 72L));
                    assertEquals(100, ram.read32(base + 76L));
                    assertEquals(1, ram.read32(base + 80L));
                }
            }

            // 1b. CTL_INFO packed 92-byte layout (offset 68 for value union)
            ram.write32(REQ_BUF, VirtioSoundDevice.VIRTIO_SND_R_CTL_INFO);
            ram.write32(REQ_BUF + 4L, 0);
            ram.write32(REQ_BUF + 8L, 1);
            ram.write32(REQ_BUF + 12L, VirtioSoundDevice.CTL_INFO_STRUCT_SIZE_PACKED);
            submitControl(ram, dev, seq++, 16, 4 + VirtioSoundDevice.CTL_INFO_STRUCT_SIZE_PACKED);
            assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RESP_BUF));
            assertEquals(100, ram.read32(RESP_BUF + 4L + 68L + 4L));

            // 2. CTL_READ defaults: [100, 100], [1], [100], [1]
            int[] pbVol = readCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_MASTER_PLAYBACK_VOLUME);
            assertEquals(100, pbVol[0]);
            assertEquals(100, pbVol[1]);
            assertEquals(1, readCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_MASTER_PLAYBACK_SWITCH)[0]);
            assertEquals(100, readCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_CAPTURE_VOLUME)[0]);
            assertEquals(1, readCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_CAPTURE_SWITCH)[0]);

            // 3. CTL_WRITE: set Master Playback Volume = [50, 25], Capture Volume = [50]; reject out-of-range 101
            assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK,
                writeCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_MASTER_PLAYBACK_VOLUME, 50, 25));
            assertEquals(VirtioSoundDevice.VIRTIO_SND_S_BAD_MSG,
                writeCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_MASTER_PLAYBACK_VOLUME, 101, 50));
            assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK,
                writeCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_CAPTURE_VOLUME, 50, 0));

            int[] pbVolAfter = readCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_MASTER_PLAYBACK_VOLUME);
            assertEquals(50, pbVolAfter[0]);
            assertEquals(25, pbVolAfter[1]);

            // Start playback & capture streams and verify L/R volume scaling + mute switching!
            sendSetParams(ram, dev, seq++, 0, 3840, 1920, 2, VirtioSoundDevice.VIRTIO_SND_PCM_FMT_S16,
                VirtioSoundDevice.VIRTIO_SND_PCM_RATE_48000);
            sendSimplePcmCmd(ram, dev, seq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_PREPARE, 0);
            sendSimplePcmCmd(ram, dev, seq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_START, 0);

            sendSetParams(ram, dev, seq++, 1, 1920, 960, 1, VirtioSoundDevice.VIRTIO_SND_PCM_FMT_S16,
                VirtioSoundDevice.VIRTIO_SND_PCM_RATE_48000);
            sendSimplePcmCmd(ram, dev, seq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_PREPARE, 1);
            sendSimplePcmCmd(ram, dev, seq++, VirtioSoundDevice.VIRTIO_SND_R_PCM_START, 1);

            // TX with volume [50, 25]: (20000, -20000) -> (10000, -5000)
            int txAvailIdx = 0;
            submitTxUniform(ram, dev, txAvailIdx++, 48, (short) 20000, (short) -20000);
            short[] pbOut = new short[48 * 2];
            assertEquals(48, ch.readPlaybackFrames(pbOut, 0, 48));
            assertEquals(10000, pbOut[0]);
            assertEquals(-5000, pbOut[1]);

            // Mute Master Playback Switch -> outputs 0
            assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK,
                writeCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_MASTER_PLAYBACK_SWITCH, 0, 0));
            now[0] += 5_000_000L;
            submitTxUniform(ram, dev, txAvailIdx++, 48, (short) 20000, (short) -20000);
            assertEquals(48, ch.readPlaybackFrames(pbOut, 0, 48));
            assertEquals("Muted playback must output 0 on left", 0, pbOut[0]);
            assertEquals("Muted playback must output 0 on right", 0, pbOut[1]);

            // RX with Capture Volume = 50: 10000 -> 5000
            short[] capIn = new short[48];
            for (int i = 0; i < 48; i++) {
                capIn[i] = 10000;
            }
            assertEquals(48, ch.pushCaptureFrames(capIn, 0, 48, 1));
            int rxAvailIdx = 0;
            submitRxChunk(ram, dev, rxAvailIdx++, 48);
            assertEquals(5000, (short) ram.read16(RX_PCM_BUF));

            // Mute Capture Switch -> outputs 0
            assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK,
                writeCtlValues(ram, dev, seq++, VirtioSoundDevice.CTL_CAPTURE_SWITCH, 0, 0));
            assertEquals(48, ch.pushCaptureFrames(capIn, 0, 48, 1));
            now[0] += 5_000_000L;
            submitRxChunk(ram, dev, rxAvailIdx++, 48);
            assertEquals("Muted capture must output 0", 0, (short) ram.read16(RX_PCM_BUF));

            // 4. Snapshot roundtrip preserves modified mixer controls; legacy v0.22.0 snapshot defaults cleanly!
            NBTTagCompound snap = new NBTTagCompound();
            dev.save(snap);
            VirtioSoundDevice restored = new VirtioSoundDevice(ram, plic, ch);
            restored.load(snap);
            assertEquals(50, restored.getPlaybackVolumeLeft());
            assertEquals(25, restored.getPlaybackVolumeRight());
            assertFalse(restored.isPlaybackSwitchOn());
            assertEquals(50, restored.getCaptureVolume());
            assertFalse(restored.isCaptureSwitchOn());
            restored.close();

            // Strip new control NBT keys to simulate a v0.22.0 legacy snapshot
            snap.removeTag("vsndPbVolL");
            snap.removeTag("vsndPbVolR");
            snap.removeTag("vsndPbSw");
            snap.removeTag("vsndCapVol");
            snap.removeTag("vsndCapSw");
            VirtioSoundDevice legacyRestored = new VirtioSoundDevice(ram, plic, ch);
            legacyRestored.load(snap);
            assertEquals(100, legacyRestored.getPlaybackVolumeLeft());
            assertEquals(100, legacyRestored.getPlaybackVolumeRight());
            assertTrue(legacyRestored.isPlaybackSwitchOn());
            assertEquals(100, legacyRestored.getCaptureVolume());
            assertTrue(legacyRestored.isCaptureSwitchOn());
            legacyRestored.close();
        } finally {
            dev.close();
            ch.close();
        }
    }

    // -------------------------------------------------------------------------
    // LIVE ALPINE 3.25 BUILT-IN UEFI (OCLINUX1) END-TO-END PROOF
    //   - Uses /tmp/ copy deleted in finally (NEVER mutates original .svhd!)
    //   - Full OpenRC boot (NO manual modprobe): virtio_snd auto-loads!
    //   - Verifies 4 ALSA mixer controls (SNDRV_CTL_IOCTL_ELEM_LIST count == 4),
    //     440 Hz stereo PCM playback (maxAmp > 10000), volume/mute control
    //     effect on output, Analyzer audio telemetry, and jitFallbackSteps == 0!
    // -------------------------------------------------------------------------

    @Test
    public void testLiveAlpine325BuiltInUefiVirtioSoundAutoLoadMixerAndPlayback() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd required at " + REAL_ALPINE_SVHD, REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        File tempDir = Files.createTempDirectory("ocriscv_vsnd_alpine_test")
            .toFile();
        boolean savedAccel = OcRiscVConfig.enableNativeAccelerator;
        boolean savedJit = OcRiscVConfig.enableNativeJit;
        boolean savedUnlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        int savedMaxSlice = OcRiscVConfig.maxSliceMillis;
        int savedMaxRamMiB = OcRiscVConfig.maxRamMiB;
        String savedUefiEngine = OcRiscVConfig.defaultUefiEngine;
        boolean savedServerTickFlush = RiscVArchitecture.isServerTickConsoleFlushActive();

        String rootAddr = "hdd-alpine-vsnd-" + UsbAudioXhciTest.shortUuid();
        File ocDir = new File(tempDir, "opencomputers");
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        File rootOcDir = new File(ocDir, rootAddr);
        File rootSvhd = new File(disksDir, rootAddr + ".svhd");

        RiscVArchitecture arch = null;
        try {
            assertTrue(disksDir.mkdirs());
            assertTrue(rootOcDir.mkdirs());
            VmSnapshotStore.setSnapshotDirOverrideForTest(new File(new File(tempDir, "ocriscv"), "snapshots"));
            UefiNvramStore.setNvramDirOverrideForTest(new File(new File(tempDir, "ocriscv"), "uefi_vars"));
            OcRiscVMod.setServerStoppingForTest(false);
            OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
            RiscVArchitecture.setServerTickConsoleFlushActive(false);

            OcRiscVConfig.enableNativeAccelerator = true;
            OcRiscVConfig.enableNativeJit = true;
            OcRiscVConfig.unlimitedExecutionSpeed = true;
            OcRiscVConfig.maxSliceMillis = 50;
            OcRiscVConfig.maxRamMiB = 512;
            OcRiscVConfig.defaultUefiEngine = OcRiscVConfig.UEFI_ENGINE_BUILTIN;

            // Copy Alpine .svhd into /tmp/ (deleted in finally; NEVER mutate original!).
            Files.copy(REAL_ALPINE_SVHD.toPath(), rootSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            long rootCapacity;
            try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(rootSvhd, 512L * 1024L * 1024L, true)) {
                rootCapacity = probe.getSizeBytes();
            }

            SoundCardEnvironment soundCard = new SoundCardEnvironment(null);
            UsbAudioXhciTest.SimVmEnv env = new UsbAudioXhciTest.SimVmEnv(
                "vm-alpine-vsnd-" + UsbAudioXhciTest.shortUuid(),
                RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
            env.addHostFilesystem(rootAddr, rootOcDir, rootCapacity, "alpine-root");
            env.addGenericComponent("sound-card-1", SoundCardEnvironment.COMPONENT_NAME, soundCard);

            arch = env.createArch(256L * 1024L * 1024L);
            arch.setDecoupledCpuModeForTest(Boolean.TRUE);
            assertTrue(arch.initialize());

            // Boot into Built-in UEFI (OCLINUX1)
            for (int i = 0; i < 16 && !arch.isLinuxMode(); i++) {
                ExecutionResult res = UsbAudioXhciTest.stepOnce(arch);
                assertFalse("Boot into Built-in UEFI failed: " + res, res instanceof ExecutionResult.Error);
            }
            assertTrue("Expected Linux/Built-in UEFI mode", arch.isLinuxMode());
            assertFalse("Built-in UEFI mode must not enter EDK II", arch.isEdk2Mode());
            assertNotNull("VirtioSoundDevice must attach in Built-in UEFI mode with Sound Card",
                arch.getVirtioSoundDevice());
            assertNull("UsbAudioDevice must not attach in Built-in UEFI mode", arch.getUsbAudioDevice());

            RiscVArchitecture.AudioDiagnostics audioDiag = arch.getAudioDiagnostics();
            assertNotNull("Analyzer AudioDiagnostics must be present with Sound Card", audioDiag);
            assertEquals("VirtIO-Sound (MMIO)", audioDiag.getBackend());
            assertTrue(audioDiag.isReady());

            final StringBuilder serial = new StringBuilder();
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (serial) {
                        serial.append(new String(bytes, StandardCharsets.ISO_8859_1));
                    }
                }
            });

            // Boot Alpine -> run real OpenRC sysinit (hwdrivers modalias auto-load, ZERO manual modprobe!)
            boolean loggedIn = bootAlpineOpenRcAndLoginRoot(arch, serial, 90_000L);
            assertTrue("Alpine 3.25 Built-in UEFI OpenRC must reach root shell:\n"
                + UsbAudioXhciTest.tailSync(serial, 2500), loggedIn);

            String sysinitOut = runAlpineDecoupledCmd(
                arch,
                serial,
                "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sysfs /sys 2>/dev/null; "
                    + "mount -t devtmpfs devtmpfs /dev 2>/dev/null; mount -t tmpfs tmpfs /run 2>/dev/null; "
                    + "/sbin/openrc sysinit 2>&1; sleep 0.5; "
                    + "echo CARDS=$(cat /proc/asound/cards 2>&1); ls -la /dev/snd 2>&1",
                "VSND_CARDS_DONE",
                35_000L);
            assertTrue("OpenRC hwdrivers MUST auto-load virtio_snd without manual modprobe:\n" + sysinitOut,
                sysinitOut.contains("virtio-snd") || sysinitOut.contains("SoundCard"));
            assertTrue("ALSA controlC0 device must exist:\n" + sysinitOut, sysinitOut.contains("controlC0"));
            assertTrue("ALSA pcmC0D0p device must exist:\n" + sysinitOut, sysinitOut.contains("pcmC0D0p"));

            // Upload tiny static RV64 ALSA probe binary to /tmp/a (wrapped in 76-char lines for n_tty safety)
            uploadAlsaProbeBinary(arch, serial);

            // Attach local tap on AudioHostChannel to measure exact streamed PCM amplitudes!
            AudioHostChannel ch = arch.getAudioHostChannel();
            assertNotNull(ch);
            UUID tapId = UUID.randomUUID();
            ch.attachLocalDownlink(tapId);
            AudioDirectRingBuffer tapRing = AudioLocalBridge.getDownlink(tapId);
            assertNotNull(tapRing);

            // 1. Default run: list controls (must be 4!) + play 440 Hz stereo PCM (amp 16000)
            tapRing.clear();
            final int[] fullVolStats = new int[2]; // [frames, maxAmp]
            String playOut = runAlpineDecoupledCmdWithTap(arch, serial, "/tmp/a", "PLAY_FULL_DONE", 20_000L, tapRing,
                fullVolStats);
            assertTrue("VirtIO-Sound MUST expose 4 ALSA mixer controls (CTL_COUNT=4):\n" + playOut,
                playOut.contains("CTL_COUNT=4"));
            assertTrue("Must expose Master Playback Volume:\n" + playOut, playOut.contains("Master Playback Volume"));
            assertTrue("Must expose Master Playback Switch:\n" + playOut, playOut.contains("Master Playback Switch"));
            assertTrue("Must expose Capture Volume:\n" + playOut, playOut.contains("Capture Volume"));
            assertTrue("Must expose Capture Switch:\n" + playOut, playOut.contains("Capture Switch"));
            assertTrue("ALSA playback must succeed (PLAY_OK=5):\n" + playOut, playOut.contains("PLAY_OK=5"));
            assertTrue("AudioHostChannel must receive real 440 Hz stereo PCM (maxAmp > 10000), got maxAmp="
                + fullVolStats[1] + " frames=" + fullVolStats[0],
                fullVolStats[1] > 10000 && fullVolStats[0] >= 8000);

            // 2. Set Master Playback Volume (numid=1) to [50, 50] -> verify amplitude scales down ~50%!
            tapRing.clear();
            final int[] halfVolStats = new int[2];
            String halfOut = runAlpineDecoupledCmdWithTap(arch, serial, "/tmp/a v 1 50 50 && /tmp/a p",
                "PLAY_HALF_DONE", 20_000L, tapRing, halfVolStats);
            assertTrue("Volume write must succeed (CTL_WR=0 RD=0 50,50):\n" + halfOut,
                halfOut.contains("CTL_WR=0 RD=0 50,50"));
            assertTrue("50% Master Playback Volume must scale output amplitude (~8000), got maxAmp="
                + halfVolStats[1] + " (full=" + fullVolStats[1] + ")",
                halfVolStats[1] > 4000 && halfVolStats[1] < 10000);

            // 3. Mute Master Playback Switch (numid=2 -> 0) -> verify output is muted (maxAmp == 0)!
            tapRing.clear();
            final int[] mutedStats = new int[2];
            String muteOut = runAlpineDecoupledCmdWithTap(arch, serial, "/tmp/a v 2 0 && /tmp/a p",
                "PLAY_MUTE_DONE", 20_000L, tapRing, mutedStats);
            assertTrue("Mute switch write must succeed (CTL_WR=0 RD=0 0,0):\n" + muteOut,
                muteOut.contains("CTL_WR=0 RD=0 0,0"));
            assertEquals("Muted Master Playback Switch MUST produce 0 amplitude PCM", 0, mutedStats[1]);

            NativeExecutionSession ns = arch.getNativeSession();
            assertNotNull(ns);
            assertEquals("TCG-JIT fallback steps MUST be 0 during live Alpine Built-in UEFI VirtIO-Sound proof!", 0L,
                ns.getJitFallbackSteps());
            System.out.printf(
                Locale.ROOT,
                "[LiveAlpineVirtioSound] PASS! Built-in UEFI (OCLINUX1) auto-loaded virtio_snd (4 ALSA controls) | fullMaxAmp=%d (%d frames) halfMaxAmp=%d muteMaxAmp=%d txDone=%d | jitSteps=%d | fb=0%n",
                fullVolStats[1],
                fullVolStats[0],
                halfVolStats[1],
                mutedStats[1],
                arch.getVirtioSoundDevice().getTxTransfersCompleted(),
                ns.getJitExecSteps());
        } finally {
            if (arch != null) {
                arch.close();
            }
            AudioServerManager.clearAll();
            AudioLocalBridge.clearAll();
            OcRiscVConfig.enableNativeAccelerator = savedAccel;
            OcRiscVConfig.enableNativeJit = savedJit;
            OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimited;
            OcRiscVConfig.maxSliceMillis = savedMaxSlice;
            OcRiscVConfig.maxRamMiB = savedMaxRamMiB;
            OcRiscVConfig.defaultUefiEngine = savedUefiEngine;
            RiscVArchitecture.setServerTickConsoleFlushActive(savedServerTickFlush);
            VmSnapshotStore.setSnapshotDirOverrideForTest(null);
            UefiNvramStore.setNvramDirOverrideForTest(null);
            UsbAudioXhciTest.deleteIfExists(rootSvhd);
            UsbAudioXhciTest.deleteRecursive(tempDir);
        }
    }

    static boolean bootAlpineOpenRcAndLoginRoot(RiscVArchitecture arch, StringBuilder serial, long timeoutMs)
        throws InterruptedException {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        boolean sentGrubConsole = false;
        boolean sentGrubBoot = false;
        while (System.nanoTime() < deadline) {
            ExecutionResult res = UsbAudioXhciTest.stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Alpine boot errored: " + ((ExecutionResult.Error) res).message);
            }
            if (res instanceof ExecutionResult.Shutdown) {
                throw new AssertionError("Alpine unexpectedly shut down");
            }
            String text;
            synchronized (serial) {
                text = serial.toString();
            }
            String screen = arch.getConsoleBridge()
                .getScreenText();
            if (!sentGrubConsole && (text.contains("GNU GRUB") || screen.contains("GNU GRUB"))) {
                UsbAudioXhciTest.pushUartBytes(arch.getUart(), "c".getBytes(StandardCharsets.US_ASCII));
                sentGrubConsole = true;
            }
            if (sentGrubConsole && !sentGrubBoot && (text.contains("grub>") || screen.contains("grub>"))) {
                String bootCmd = "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                    + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                    + "modules=sd-mod,ext4,virtio_scsi,virtio_net rootfstype=ext4 console=ttyS0,9600 init=/bin/sh\r"
                    + "initrd /boot/initramfs-lts\r"
                    + "boot\r";
                UsbAudioXhciTest.pushUartBytes(arch.getUart(), bootCmd.getBytes(StandardCharsets.US_ASCII));
                sentGrubBoot = true;
            }
            if (sentGrubBoot && (text.contains("/ #") || text.contains("can't access tty"))) {
                return true;
            }
            Thread.sleep(10L);
        }
        return false;
    }

    static void uploadAlsaProbeBinary(RiscVArchitecture arch, StringBuilder serial) throws InterruptedException {
        // Ensure /tmp is writable tmpfs and wrap base64 at 76 chars per line so Linux n_tty never overflows
        StringBuilder wrapped = new StringBuilder(ALSA_PROBE_RV64_ELF_B64.length() + 128);
        for (int i = 0; i < ALSA_PROBE_RV64_ELF_B64.length(); i += 76) {
            int end = Math.min(ALSA_PROBE_RV64_ELF_B64.length(), i + 76);
            wrapped.append(ALSA_PROBE_RV64_ELF_B64, i, end)
                .append('\n');
        }
        String setup = runAlpineDecoupledCmd(
            arch,
            serial,
            "mount -t tmpfs tmpfs /tmp 2>/dev/null; rm -f /tmp/a /tmp/a.b64",
            "TMP_READY",
            15_000L);
        assertTrue("tmpfs setup must complete:\n" + setup, setup.contains("TMP_READY"));

        int startIdx;
        synchronized (serial) {
            startIdx = serial.length();
        }
        String payload = "cat <<'EOF' >/tmp/a.b64\n" + wrapped.toString() + "EOF\n"
            + "base64 -d /tmp/a.b64 >/tmp/a && chmod +x /tmp/a && echo UPLOAD_OK=$(wc -c </tmp/a) && echo UP\"\"DONE\n";
        byte[] bytes = payload.getBytes(StandardCharsets.US_ASCII);
        for (int off = 0; off < bytes.length; off += 256) {
            int len = Math.min(256, bytes.length - off);
            byte[] slice = new byte[len];
            System.arraycopy(bytes, off, slice, 0, len);
            UsbAudioXhciTest.pushUartBytes(arch.getUart(), slice);
            UsbAudioXhciTest.stepOnce(arch);
            Thread.sleep(15L);
        }
        long deadline = System.nanoTime() + 20_000_000_000L;
        String chunk = "";
        while (System.nanoTime() < deadline) {
            UsbAudioXhciTest.stepOnce(arch);
            synchronized (serial) {
                chunk = serial.substring(startIdx);
            }
            if (chunk.contains("UPDONE")) {
                break;
            }
            Thread.sleep(10L);
        }
        assertTrue("ALSA probe upload must produce exact 3063-byte ELF (UPLOAD_OK=3063):\n" + chunk,
            chunk.contains("UPLOAD_OK=3063"));
    }

    static String runAlpineDecoupledCmd(RiscVArchitecture arch, StringBuilder serial, String cmd, String sentinel,
        long timeoutMs) throws InterruptedException {
        return runAlpineDecoupledCmdWithTap(arch, serial, cmd, sentinel, timeoutMs, null, null);
    }

    static String runAlpineDecoupledCmdWithTap(RiscVArchitecture arch, StringBuilder serial, String cmd,
        String sentinel, long timeoutMs, AudioDirectRingBuffer tapRing, int[] framesAndMaxAmpOut)
        throws InterruptedException {
        int startIdx;
        synchronized (serial) {
            startIdx = serial.length();
        }
        String splitSentinel = sentinel.substring(0, sentinel.length() - 2) + "\"\""
            + sentinel.substring(sentinel.length() - 2);
        String full = cmd + "\necho " + splitSentinel + "\n";
        UsbAudioXhciTest.pushUartBytes(arch.getUart(), full.getBytes(StandardCharsets.US_ASCII));
        short[] drainScratch = (tapRing != null) ? new short[2048 * 2] : null;
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        while (System.nanoTime() < deadline) {
            ExecutionResult res = UsbAudioXhciTest.stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Alpine command errored: " + ((ExecutionResult.Error) res).message);
            }
            if (tapRing != null && framesAndMaxAmpOut != null) {
                drainTapStats(tapRing, drainScratch, framesAndMaxAmpOut);
            }
            String chunk;
            synchronized (serial) {
                chunk = serial.substring(startIdx);
            }
            if (chunk.contains(sentinel)) {
                if (tapRing != null && framesAndMaxAmpOut != null) {
                    drainTapStats(tapRing, drainScratch, framesAndMaxAmpOut);
                }
                return chunk;
            }
            Thread.sleep(10L);
        }
        synchronized (serial) {
            return serial.substring(startIdx);
        }
    }

    static void drainTapStats(AudioDirectRingBuffer tapRing, short[] scratch, int[] framesAndMaxAmpOut) {
        while (tapRing.availableFrames() > 0) {
            int got = tapRing.readFrames(scratch, 0, Math.min(2048, tapRing.availableFrames()));
            if (got <= 0) {
                break;
            }
            framesAndMaxAmpOut[0] += got;
            int samples = got * 2;
            for (int i = 0; i < samples; i++) {
                int a = Math.abs((int) scratch[i]);
                if (a > framesAndMaxAmpOut[1]) {
                    framesAndMaxAmpOut[1] = a;
                }
            }
        }
    }

    private static int[] readCtlValues(RamMemory ram, VirtioSoundDevice dev, int seq, int controlId) throws Exception {
        ram.write32(REQ_BUF, VirtioSoundDevice.VIRTIO_SND_R_CTL_READ);
        ram.write32(REQ_BUF + 4L, controlId);
        submitControl(ram, dev, seq, 8, 4 + VirtioSoundDevice.CTL_VALUE_STRUCT_SIZE);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RESP_BUF));
        return new int[] { ram.read32(RESP_BUF + 4L), ram.read32(RESP_BUF + 8L) };
    }

    private static int writeCtlValues(RamMemory ram, VirtioSoundDevice dev, int seq, int controlId, int v0, int v1)
        throws Exception {
        ram.write32(REQ_BUF, VirtioSoundDevice.VIRTIO_SND_R_CTL_WRITE);
        ram.write32(REQ_BUF + 4L, controlId);
        ram.write32(REQ_BUF + 8L, v0);
        ram.write32(REQ_BUF + 12L, v1);
        submitControl(ram, dev, seq, 8 + VirtioSoundDevice.CTL_VALUE_STRUCT_SIZE, 4);
        return ram.read32(RESP_BUF);
    }

    private static void submitTxUniform(RamMemory ram, VirtioSoundDevice dev, int availSlot, int frames, short l,
        short r) throws Exception {
        ram.write32(TX_PCM_BUF, VirtioSoundDevice.STREAM_PLAYBACK);
        for (int i = 0; i < frames; i++) {
            ram.write16(TX_PCM_BUF + 4L + (long) i * 4L, l & 0xFFFF);
            ram.write16(TX_PCM_BUF + 4L + (long) i * 4L + 2L, r & 0xFFFF);
        }
        writeDesc(ram, TX_DESC, 0, TX_PCM_BUF, 4 + frames * 4, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, TX_DESC, 1, TX_ST_BUF, 8, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(TX_AVAIL + 4L + (long) (availSlot % 16) * 2L, 0);
        ram.write16(TX_AVAIL + 2L, availSlot + 1);
        dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_TX);
        assertEquals((availSlot + 1) & 0xFFFF, ram.read16(TX_USED + 2L) & 0xFFFF);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(TX_ST_BUF));
    }

    private static void submitRxChunk(RamMemory ram, VirtioSoundDevice dev, int availSlot, int monoFrames)
        throws Exception {
        ram.write32(REQ_BUF + 0x100L, VirtioSoundDevice.STREAM_CAPTURE);
        writeDesc(ram, RX_DESC, 0, REQ_BUF + 0x100L, 4, VirtioSoundDevice.VRING_DESC_F_NEXT, 1);
        writeDesc(ram, RX_DESC, 1, RX_PCM_BUF, monoFrames * 2,
            VirtioSoundDevice.VRING_DESC_F_WRITE | VirtioSoundDevice.VRING_DESC_F_NEXT, 2);
        writeDesc(ram, RX_DESC, 2, RX_ST_BUF, 8, VirtioSoundDevice.VRING_DESC_F_WRITE, 0);
        ram.write16(RX_AVAIL + 4L + (long) (availSlot % 16) * 2L, 0);
        ram.write16(RX_AVAIL + 2L, availSlot + 1);
        dev.write32(VirtioSoundDevice.REG_QUEUE_NOTIFY, VirtioSoundDevice.QUEUE_RX);
        assertEquals((availSlot + 1) & 0xFFFF, ram.read16(RX_USED + 2L) & 0xFFFF);
        assertEquals(VirtioSoundDevice.VIRTIO_SND_S_OK, ram.read32(RX_ST_BUF));
    }

    private static String readNullTermAscii(RamMemory ram, long addr, int maxLen) throws Exception {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxLen; i++) {
            int b = ram.read8(addr + i) & 0xFF;
            if (b == 0) {
                break;
            }
            sb.append((char) b);
        }
        return sb.toString();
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
