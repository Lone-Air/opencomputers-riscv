package com.ocriscv.platform;

import java.io.Closeable;
import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Standard PCI Intel ICH6 High Definition Audio (HDA 1.0) Controller
 * ({@code VID=0x8086, DID=0x2668}, class {@code 0x040300}, BAR0 16 KiB MMIO, PCI Slot 11,
 * INTA -&gt; PLIC IRQ 35).
 *
 * <ul>
 * <li><b>Controller Registers:</b> {@code GCAP=0x4401} (4 ISS / 4 OSS, 64-bit OK), {@code VMIN=0},
 * {@code VMAJ=1}, {@code OUTPAY}/{@code INPAY}, {@code GCTL} reset + {@code STATESTS} codec 0
 * present, {@code WAKEEN}, {@code GSTS}, {@code INTCTL}/{@code INTSTS}, 24 MHz {@code WALCLK},
 * {@code CORB}/{@code RIRB} rings, {@code ICW}/{@code IRR}/{@code ICS} immediate command interface,
 * and DMA Position Buffer ({@code DPLBASE}/{@code DPUBASE}).</li>
 * <li><b>Duplex HDA Codec (Address 0):</b> Node 0 Root -&gt; Node 1 AFG -&gt; Node 2 Audio Output
 * DAC + Node 3 Speaker Pin Complex &amp; Node 4 Audio Input ADC + Node 5 Mic Pin Complex, handling
 * all standard HDA verbs.</li>
 * <li><b>Stream Descriptors:</b> 4 Input Streams ({@code 0x80, 0xA0, 0xC0, 0xE0}) and 4 Output
 * Streams ({@code 0x100, 0x120, 0x140, 0x160}) with cyclic BDL DMA paced by
 * {@link XhciUsbPciDevice.NanoClock} directly into/from {@link AudioHostChannel}.</li>
 * </ul>
 *
 * <p>
 * Pure server/common Java with zero Minecraft client, LWJGL, or {@code javax.sound} imports.
 */
public final class PciHdaAudioDevice extends PciDevice implements Closeable {

    public static final int VENDOR_ID = 0x8086;
    public static final int DEVICE_ID = 0x2668;
    public static final int REVISION_ID = 0x01;
    /** Multimedia Controller / High Definition Audio Device ({@code CC_040300}). */
    public static final int CLASS_CODE = 0x04_03_00;
    public static final int SUBSYSTEM_VENDOR_ID = 0x1AF4;
    public static final int SUBSYSTEM_ID = 0x1100;

    /** Default bus-0 PCI slot ({@code 00:0B.0}), INTA swizzles to PLIC IRQ 35. */
    public static final int DEFAULT_PCI_SLOT = 11;
    public static final int INTERRUPT_PIN_INTA = 1;

    public static final int BAR_MMIO = 0;
    public static final int BAR_MMIO_SIZE = 16384; // 16 KiB

    // Controller register offsets
    public static final int REG_GCAP = 0x00;
    public static final int REG_VMIN = 0x02;
    public static final int REG_VMAJ = 0x03;
    public static final int REG_OUTPAY = 0x04;
    public static final int REG_INPAY = 0x06;
    public static final int REG_GCTL = 0x08;
    public static final int REG_WAKEEN = 0x0C;
    public static final int REG_STATESTS = 0x0E;
    public static final int REG_GSTS = 0x10;
    public static final int REG_INTCTL = 0x20;
    public static final int REG_INTSTS = 0x24;
    public static final int REG_WALCLK = 0x30;
    public static final int REG_SSYNC = 0x38;

    public static final int REG_CORBLBASE = 0x40;
    public static final int REG_CORBUBASE = 0x44;
    public static final int REG_CORBWP = 0x48;
    public static final int REG_CORBRP = 0x4A;
    public static final int REG_CORBCTL = 0x4C;
    public static final int REG_CORBSTS = 0x4D;
    public static final int REG_CORBSIZE = 0x4E;

    public static final int REG_RIRBLBASE = 0x50;
    public static final int REG_RIRBUBASE = 0x54;
    public static final int REG_RIRBWP = 0x58;
    public static final int REG_RINTCNT = 0x5A;
    public static final int REG_RIRBCTL = 0x5C;
    public static final int REG_RIRBSTS = 0x5D;
    public static final int REG_RIRBSIZE = 0x5E;

    public static final int REG_ICW = 0x60;
    public static final int REG_IRR = 0x64;
    public static final int REG_ICS = 0x68;
    public static final int REG_DPLBASE = 0x70;
    public static final int REG_DPUBASE = 0x74;

    // Stream descriptor layout (4 ISS at 0x80..0xFF, 4 OSS at 0x100..0x17F)
    public static final int NUM_ISS = 4;
    public static final int NUM_OSS = 4;
    public static final int NUM_STREAMS = NUM_ISS + NUM_OSS; // 8
    public static final int STREAM_BASE_OFFSET = 0x80;
    public static final int STREAM_STRIDE = 0x20;
    public static final int STREAM_IN_0 = 0; // 0x80
    public static final int STREAM_OUT_0 = NUM_ISS; // 4 -> 0x100

    public static final int SD_CTL = 0x00; // 24-bit
    public static final int SD_STS = 0x03; // 8-bit R/W1C
    public static final int SD_LPIB = 0x04; // 32-bit RO
    public static final int SD_CBL = 0x08; // 32-bit RW
    public static final int SD_LVI = 0x0C; // 16-bit RW
    public static final int SD_FIFOS = 0x10; // 16-bit RO
    public static final int SD_FMT = 0x12; // 16-bit RW
    public static final int SD_BDPL = 0x18; // 32-bit RW
    public static final int SD_BDPU = 0x1C; // 32-bit RW

    // Controller register values & bitmasks
    public static final int GCAP_VALUE = 0x4401; // 4 OSS, 4 ISS, 64OK
    public static final int OUTPAY_VALUE = 0x003C;
    public static final int INPAY_VALUE = 0x001D;

    public static final int GCTL_CRST = 1 << 0;
    public static final int GCTL_FCNTRL = 1 << 1;
    public static final int GCTL_UNSOL = 1 << 8;

    public static final int INTCTL_GIE = 1 << 31;
    public static final int INTCTL_CIE = 1 << 30;

    public static final int CORBRP_RST = 1 << 15;
    public static final int CORBCTL_RUN = 1 << 1;
    public static final int RIRBWP_RST = 1 << 15;
    public static final int RIRBCTL_INT = 1 << 0;
    public static final int RIRBCTL_DMA = 1 << 1;
    public static final int RIRBSTS_RINTFL = 1 << 0;
    public static final int RIRBSTS_RIRBOIS = 1 << 2;

    public static final int ICS_ICB = 1 << 0;
    public static final int ICS_IRV = 1 << 1;

    public static final int SD_CTL_SRST = 1 << 0;
    public static final int SD_CTL_RUN = 1 << 1;
    public static final int SD_CTL_IOCE = 1 << 2;
    public static final int SD_CTL_FEIE = 1 << 3;
    public static final int SD_CTL_DEIE = 1 << 4;

    public static final int SD_STS_BCIS = 1 << 2;
    public static final int SD_STS_FIFOE = 1 << 3;
    public static final int SD_STS_DESE = 1 << 4;
    public static final int SD_STS_FIFORDY = 1 << 5;
    public static final int SD_STS_W1C_MASK = SD_STS_BCIS | SD_STS_FIFOE | SD_STS_DESE;

    // Codec NIDs & verbs
    public static final int NID_ROOT = 0;
    public static final int NID_AFG = 1;
    public static final int NID_DAC = 2;
    public static final int NID_SPEAKER_PIN = 3;
    public static final int NID_ADC = 4;
    public static final int NID_MIC_PIN = 5;

    public static final int CODEC_VENDOR_ID = 0x1AF4_0022;
    public static final int CODEC_REVISION_ID = 0x0010_0101;
    public static final int AMP_MAX_GAIN = 0x7F; // 127 steps -> 0 dB unity

    // Standard HDA 12-bit verbs
    public static final int VERB_GET_PARAMETER = 0xF00;
    public static final int VERB_GET_CONN_SELECT = 0xF01;
    public static final int VERB_SET_CONN_SELECT = 0x701;
    public static final int VERB_GET_CONN_LIST_ENTRY = 0xF02;
    public static final int VERB_GET_POWER_STATE = 0xF05;
    public static final int VERB_SET_POWER_STATE = 0x705;
    public static final int VERB_GET_CHANNEL_STREAMID = 0xF06;
    public static final int VERB_SET_CHANNEL_STREAMID = 0x706;
    public static final int VERB_GET_PIN_WIDGET_CONTROL = 0xF07;
    public static final int VERB_SET_PIN_WIDGET_CONTROL = 0x707;
    public static final int VERB_GET_PIN_SENSE = 0xF09;
    public static final int VERB_GET_CONFIG_DEFAULT = 0xF1C;
    public static final int VERB_FUNCTION_RESET = 0x7FF;

    // Standard HDA 4-bit verbs (encoded in bits 19:16)
    public static final int VERB4_SET_STREAM_FORMAT = 0x2;
    public static final int VERB4_SET_AMP_GAIN_MUTE = 0x3;
    public static final int VERB4_GET_STREAM_FORMAT = 0xA;
    public static final int VERB4_GET_AMP_GAIN_MUTE = 0xB;

    // Standard HDA Parameters (for VERB_GET_PARAMETER)
    public static final int PARAM_VENDOR_ID = 0x00;
    public static final int PARAM_REVISION_ID = 0x02;
    public static final int PARAM_SUB_NODE_COUNT = 0x04;
    public static final int PARAM_FUNC_GROUP_TYPE = 0x05;
    public static final int PARAM_AUDIO_FG_CAPS = 0x08;
    public static final int PARAM_AUDIO_WIDGET_CAPS = 0x09;
    public static final int PARAM_PCM_SIZE_RATES = 0x0A;
    public static final int PARAM_STREAM_FORMATS = 0x0B;
    public static final int PARAM_PIN_CAPS = 0x0C;
    public static final int PARAM_IN_AMP_CAPS = 0x0D;
    public static final int PARAM_CONN_LIST_LEN = 0x0E;
    public static final int PARAM_POWER_STATES = 0x0F;
    public static final int PARAM_OUT_AMP_CAPS = 0x12;

    private static final long MAX_POLL_ELAPSED_NANOS = 100_000_000L; // 100 ms clamp

    private static final XhciUsbPciDevice.NanoClock SYSTEM_CLOCK = new XhciUsbPciDevice.NanoClock() {

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    };

    private static final class StreamDesc {

        final int index; // 0..3 ISS, 4..7 OSS
        final boolean output;

        int ctl; // 24-bit
        int sts; // 8-bit
        int lpib;
        int cbl;
        int lvi;
        int fmt = 0x0011; // 48 kHz, 16-bit, stereo
        long bdlBase;

        // Cyclic BDL traversal state
        int curBdlIndex;
        long curEntryAddr;
        int curEntryLen;
        boolean curEntryIoc;
        int curEntryOffset;
        boolean entryLoaded;
        long lastPollNanos;
        long fracNanosAcc;

        StreamDesc(int index, boolean output) {
            this.index = index;
            this.output = output;
        }

        void reset() {
            ctl = 0;
            sts = 0;
            lpib = 0;
            cbl = 0;
            lvi = 0;
            fmt = 0x0011;
            bdlBase = 0L;
            curBdlIndex = 0;
            curEntryAddr = 0L;
            curEntryLen = 0;
            curEntryIoc = false;
            curEntryOffset = 0;
            entryLoaded = false;
            lastPollNanos = 0L;
            fracNanosAcc = 0L;
        }

        boolean isRunning() {
            return (ctl & SD_CTL_RUN) != 0 && (ctl & SD_CTL_SRST) == 0 && bdlBase != 0L && cbl > 0;
        }

        boolean hasPendingIrq() {
            return ((sts & SD_STS_BCIS) != 0 && (ctl & SD_CTL_IOCE) != 0)
                || ((sts & SD_STS_FIFOE) != 0 && (ctl & SD_CTL_FEIE) != 0)
                || ((sts & SD_STS_DESE) != 0 && (ctl & SD_CTL_DEIE) != 0);
        }

        int getStreamTag() {
            return (ctl >>> 20) & 0x0F;
        }

        void save(NBTTagCompound nbt) {
            String p = "hdaS" + index + "_";
            nbt.setInteger(p + "ctl", ctl);
            nbt.setInteger(p + "sts", sts);
            nbt.setInteger(p + "lpib", lpib);
            nbt.setInteger(p + "cbl", cbl);
            nbt.setInteger(p + "lvi", lvi);
            nbt.setInteger(p + "fmt", fmt);
            nbt.setLong(p + "bdl", bdlBase);
            nbt.setInteger(p + "idx", curBdlIndex);
            nbt.setLong(p + "eAddr", curEntryAddr);
            nbt.setInteger(p + "eLen", curEntryLen);
            nbt.setBoolean(p + "eIoc", curEntryIoc);
            nbt.setInteger(p + "eOff", curEntryOffset);
            nbt.setBoolean(p + "loaded", entryLoaded);
        }

        void load(NBTTagCompound nbt) {
            String p = "hdaS" + index + "_";
            ctl = nbt.getInteger(p + "ctl") & 0x00FF_FFFF;
            sts = nbt.getInteger(p + "sts") & 0xFF;
            lpib = nbt.getInteger(p + "lpib");
            cbl = nbt.getInteger(p + "cbl");
            lvi = nbt.getInteger(p + "lvi") & 0xFF;
            fmt = nbt.hasKey(p + "fmt") ? (nbt.getInteger(p + "fmt") & 0xFFFF) : 0x0011;
            bdlBase = nbt.getLong(p + "bdl") & ~0x7FL;
            curBdlIndex = nbt.getInteger(p + "idx") & 0xFF;
            curEntryAddr = nbt.getLong(p + "eAddr");
            curEntryLen = Math.max(0, nbt.getInteger(p + "eLen"));
            curEntryIoc = nbt.getBoolean(p + "eIoc");
            curEntryOffset = Math.max(0, nbt.getInteger(p + "eOff"));
            entryLoaded = nbt.getBoolean(p + "loaded");
            lastPollNanos = 0L;
            fracNanosAcc = 0L;
        }
    }

    private final RamMemory ram;
    private volatile AudioHostChannel channel;
    private volatile XhciUsbPciDevice.NanoClock nanoClock = SYSTEM_CLOCK;
    private volatile boolean closed;

    // Controller registers
    private int gctl;
    private int wakeen;
    private int statests;
    private int gsts;
    private int intctl;
    private int ssync;
    private long walclkOriginNanos;

    // CORB / RIRB / Immediate Command
    private long corbBase;
    private int corbWp;
    private int corbRp;
    private int corbCtl;
    private int corbSts;
    private int corbSizeReg = 0x42; // cap 256 (0x40) | active 256 (0x02)

    private long rirbBase;
    private int rirbWp;
    private int rintCnt = 1;
    private int rirbResponseCount;
    private int rirbCtl;
    private int rirbSts;
    private int rirbSizeReg = 0x42; // cap 256 (0x40) | active 256 (0x02)

    private int icw;
    private int irr;
    private int ics;
    private long dpBase;

    // Codec 0 state (AFG, DAC Node 2, Speaker Pin Node 3, ADC Node 4, Mic Pin Node 5)
    private int afgPowerState;
    private int dacPowerState;
    private int adcPowerState;
    private int dacStreamFormat = 0x0011; // 48 kHz 16-bit stereo
    private int adcStreamFormat = 0x0011;
    private int dacChannelStreamId = 0x10; // stream 1, ch 0
    private int adcChannelStreamId = 0x10;
    private int dacAmpL = AMP_MAX_GAIN; // bit 7 = mute (0), bits 6:0 = gain 127 (0 dB)
    private int dacAmpR = AMP_MAX_GAIN;
    private int adcAmpL = AMP_MAX_GAIN;
    private int adcAmpR = AMP_MAX_GAIN;
    private int speakerPinCtrl = 0x40; // OUT_EN
    private int micPinCtrl = 0x20; // IN_EN

    private final StreamDesc[] streams = new StreamDesc[NUM_STREAMS];

    private byte[] dmaByteScratch = new byte[4096];
    private short[] pcmScratch = new short[2048];
    private long playbackFramesProcessed;
    private long captureFramesProcessed;

    public PciHdaAudioDevice(RamMemory ram, AudioHostChannel channel) {
        super(VENDOR_ID, DEVICE_ID, REVISION_ID, CLASS_CODE, SUBSYSTEM_VENDOR_ID, SUBSYSTEM_ID, INTERRUPT_PIN_INTA);
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        this.channel = channel;
        for (int i = 0; i < NUM_STREAMS; i++) {
            streams[i] = new StreamDesc(i, i >= NUM_ISS);
        }
        defineMemoryBar32(BAR_MMIO, BAR_MMIO_SIZE);
        freezeResetImage();
        walclkOriginNanos = nanoClock.nanoTime();
    }

    public void setNanoClockForTest(XhciUsbPciDevice.NanoClock clock) {
        this.nanoClock = (clock != null) ? clock : SYSTEM_CLOCK;
        this.walclkOriginNanos = this.nanoClock.nanoTime();
    }

    public AudioHostChannel getChannel() {
        return channel;
    }

    public synchronized int getPlaybackSampleRate() {
        for (int i = NUM_ISS; i < NUM_STREAMS; i++) {
            if (streams[i].isRunning()) {
                return decodeFormatSampleRate(streams[i].fmt);
            }
        }
        return decodeFormatSampleRate(dacStreamFormat);
    }

    public synchronized int getCaptureSampleRate() {
        for (int i = 0; i < NUM_ISS; i++) {
            if (streams[i].isRunning()) {
                return decodeFormatSampleRate(streams[i].fmt);
            }
        }
        return decodeFormatSampleRate(adcStreamFormat);
    }

    public synchronized long getPlaybackFramesProcessed() {
        return playbackFramesProcessed;
    }

    public synchronized long getCaptureFramesProcessed() {
        return captureFramesProcessed;
    }

    public synchronized boolean hasActiveStreams() {
        if (closed) {
            return false;
        }
        for (int i = 0; i < NUM_STREAMS; i++) {
            if (streams[i].isRunning()) {
                return true;
            }
        }
        return false;
    }

    /** Decodes HDA {@code SD_FMT} 16-bit format word into sample rate in Hz. */
    public static int decodeFormatSampleRate(int fmt) {
        int base = ((fmt & (1 << 14)) != 0) ? 44100 : 48000;
        int mult = ((fmt >>> 11) & 0x7) + 1;
        int div = ((fmt >>> 8) & 0x7) + 1;
        int rate = (base * mult) / div;
        if (rate < 8000) {
            return 8000;
        }
        if (rate > 192000) {
            return 192000;
        }
        return rate;
    }

    /** Decodes HDA {@code SD_FMT} bits 3:0 into channel count (clamped 1..2 for host audio bus). */
    public static int decodeFormatChannels(int fmt) {
        int ch = (fmt & 0x0F) + 1;
        return (ch <= 1) ? 1 : 2;
    }

    /** Decodes HDA {@code SD_FMT} bits 6:4 into sample container size in bytes (1, 2, or 4). */
    public static int decodeFormatBytesPerSample(int fmt) {
        int bitsCode = (fmt >>> 4) & 0x07;
        if (bitsCode == 0) {
            return 1; // 8-bit
        }
        if (bitsCode == 1) {
            return 2; // 16-bit
        }
        return 4; // 20/24/32-bit packed in 32-bit container
    }

    // -------------------------------------------------------------------------
    // BAR0 MMIO Read / Write
    // -------------------------------------------------------------------------

    @Override
    protected long readBar(int bar, long offset, int width) {
        if (bar != BAR_MMIO || offset < 0L || offset + width > BAR_MMIO_SIZE) {
            return allOnes(width);
        }
        synchronized (this) {
            int off = (int) offset;
            if (off >= STREAM_BASE_OFFSET && off < STREAM_BASE_OFFSET + NUM_STREAMS * STREAM_STRIDE) {
                int sIdx = (off - STREAM_BASE_OFFSET) / STREAM_STRIDE;
                int sReg = (off - STREAM_BASE_OFFSET) % STREAM_STRIDE;
                return readStreamLocked(streams[sIdx], sReg, width);
            }
            // Support 1/2/4-byte accesses cleanly over controller register space
            long res = 0L;
            for (int i = 0; i < width; i++) {
                int b = readControllerByteLocked(off + i);
                res |= ((long) (b & 0xFF)) << (i * 8);
            }
            return res;
        }
    }

    @Override
    protected void writeBar(int bar, long offset, int width, long value) {
        if (bar != BAR_MMIO || offset < 0L || offset + width > BAR_MMIO_SIZE) {
            return;
        }
        boolean irqDirty = false;
        synchronized (this) {
            int off = (int) offset;
            if (off >= STREAM_BASE_OFFSET && off < STREAM_BASE_OFFSET + NUM_STREAMS * STREAM_STRIDE) {
                int sIdx = (off - STREAM_BASE_OFFSET) / STREAM_STRIDE;
                int sReg = (off - STREAM_BASE_OFFSET) % STREAM_STRIDE;
                irqDirty = writeStreamLocked(streams[sIdx], sReg, width, value);
            } else {
                irqDirty = writeControllerLocked(off, width, value);
            }
        }
        if (irqDirty) {
            refreshIntx();
        }
    }

    private int readControllerByteLocked(int off) {
        switch (off) {
            case REG_GCAP:
                return GCAP_VALUE & 0xFF;
            case REG_GCAP + 1:
                return (GCAP_VALUE >>> 8) & 0xFF;
            case REG_VMIN:
                return 0x00;
            case REG_VMAJ:
                return 0x01;
            case REG_OUTPAY:
                return OUTPAY_VALUE & 0xFF;
            case REG_OUTPAY + 1:
                return (OUTPAY_VALUE >>> 8) & 0xFF;
            case REG_INPAY:
                return INPAY_VALUE & 0xFF;
            case REG_INPAY + 1:
                return (INPAY_VALUE >>> 8) & 0xFF;
            case REG_GCTL:
            case REG_GCTL + 1:
            case REG_GCTL + 2:
            case REG_GCTL + 3:
                return (gctl >>> ((off - REG_GCTL) * 8)) & 0xFF;
            case REG_WAKEEN:
                return wakeen & 0xFF;
            case REG_WAKEEN + 1:
                return (wakeen >>> 8) & 0xFF;
            case REG_STATESTS:
                return statests & 0xFF;
            case REG_STATESTS + 1:
                return (statests >>> 8) & 0xFF;
            case REG_GSTS:
                return gsts & 0xFF;
            case REG_GSTS + 1:
                return (gsts >>> 8) & 0xFF;
            case REG_INTCTL:
            case REG_INTCTL + 1:
            case REG_INTCTL + 2:
            case REG_INTCTL + 3:
                return (intctl >>> ((off - REG_INTCTL) * 8)) & 0xFF;
            case REG_INTSTS:
            case REG_INTSTS + 1:
            case REG_INTSTS + 2:
            case REG_INTSTS + 3:
                return (computeIntStsLocked() >>> ((off - REG_INTSTS) * 8)) & 0xFF;
            case REG_WALCLK:
            case REG_WALCLK + 1:
            case REG_WALCLK + 2:
            case REG_WALCLK + 3: {
                long elapsedNanos = Math.max(0L, nanoClock.nanoTime() - walclkOriginNanos);
                int ticks = (int) ((elapsedNanos * 24L) / 1000L);
                return (ticks >>> ((off - REG_WALCLK) * 8)) & 0xFF;
            }
            case REG_SSYNC:
            case REG_SSYNC + 1:
            case REG_SSYNC + 2:
            case REG_SSYNC + 3:
                return (ssync >>> ((off - REG_SSYNC) * 8)) & 0xFF;
            case REG_CORBLBASE:
            case REG_CORBLBASE + 1:
            case REG_CORBLBASE + 2:
            case REG_CORBLBASE + 3:
                return (int) ((corbBase >>> ((off - REG_CORBLBASE) * 8)) & 0xFFL);
            case REG_CORBUBASE:
            case REG_CORBUBASE + 1:
            case REG_CORBUBASE + 2:
            case REG_CORBUBASE + 3:
                return (int) ((corbBase >>> (32 + (off - REG_CORBUBASE) * 8)) & 0xFFL);
            case REG_CORBWP:
                return corbWp & 0xFF;
            case REG_CORBWP + 1:
                return (corbWp >>> 8) & 0xFF;
            case REG_CORBRP:
                return corbRp & 0xFF;
            case REG_CORBRP + 1:
                return (corbRp >>> 8) & 0xFF;
            case REG_CORBCTL:
                return corbCtl & 0xFF;
            case REG_CORBSTS:
                return corbSts & 0xFF;
            case REG_CORBSIZE:
                return corbSizeReg & 0xFF;
            case REG_RIRBLBASE:
            case REG_RIRBLBASE + 1:
            case REG_RIRBLBASE + 2:
            case REG_RIRBLBASE + 3:
                return (int) ((rirbBase >>> ((off - REG_RIRBLBASE) * 8)) & 0xFFL);
            case REG_RIRBUBASE:
            case REG_RIRBUBASE + 1:
            case REG_RIRBUBASE + 2:
            case REG_RIRBUBASE + 3:
                return (int) ((rirbBase >>> (32 + (off - REG_RIRBUBASE) * 8)) & 0xFFL);
            case REG_RIRBWP:
                return rirbWp & 0xFF;
            case REG_RIRBWP + 1:
                return (rirbWp >>> 8) & 0xFF;
            case REG_RINTCNT:
                return rintCnt & 0xFF;
            case REG_RINTCNT + 1:
                return (rintCnt >>> 8) & 0xFF;
            case REG_RIRBCTL:
                return rirbCtl & 0xFF;
            case REG_RIRBSTS:
                return rirbSts & 0xFF;
            case REG_RIRBSIZE:
                return rirbSizeReg & 0xFF;
            case REG_ICW:
            case REG_ICW + 1:
            case REG_ICW + 2:
            case REG_ICW + 3:
                return (icw >>> ((off - REG_ICW) * 8)) & 0xFF;
            case REG_IRR:
            case REG_IRR + 1:
            case REG_IRR + 2:
            case REG_IRR + 3:
                return (irr >>> ((off - REG_IRR) * 8)) & 0xFF;
            case REG_ICS:
                return ics & 0xFF;
            case REG_ICS + 1:
                return (ics >>> 8) & 0xFF;
            case REG_DPLBASE:
            case REG_DPLBASE + 1:
            case REG_DPLBASE + 2:
            case REG_DPLBASE + 3:
                return (int) ((dpBase >>> ((off - REG_DPLBASE) * 8)) & 0xFFL);
            case REG_DPUBASE:
            case REG_DPUBASE + 1:
            case REG_DPUBASE + 2:
            case REG_DPUBASE + 3:
                return (int) ((dpBase >>> (32 + (off - REG_DPUBASE) * 8)) & 0xFFL);
            default:
                return 0;
        }
    }

    private boolean writeControllerLocked(int off, int width, long value) {
        boolean irqDirty = false;
        if (off == REG_GCTL && width == 4) {
            int newGctl = (int) value;
            boolean wasReset = (gctl & GCTL_CRST) == 0;
            boolean nowReset = (newGctl & GCTL_CRST) == 0;
            gctl = newGctl & (GCTL_CRST | GCTL_FCNTRL | GCTL_UNSOL);
            if (nowReset) {
                resetControllerRegistersLocked(false);
                irqDirty = true;
            } else if (wasReset) {
                // Coming out of controller reset: Codec 0 asserts presence in STATESTS!
                statests = 0x0001;
                walclkOriginNanos = nanoClock.nanoTime();
                irqDirty = true;
            }
            if ((newGctl & GCTL_FCNTRL) != 0) {
                gsts |= 0x0002; // FSTS flush complete
                gctl &= ~GCTL_FCNTRL;
            }
            return irqDirty;
        }
        if (off == REG_WAKEEN && width <= 2) {
            wakeen = (int) (value & 0xFFFFL);
            return true;
        }
        if (off == REG_STATESTS && width <= 2) {
            statests &= ~((int) value & 0xFFFF);
            return true;
        }
        if (off == REG_GSTS && width <= 2) {
            gsts &= ~((int) value & 0xFFFF);
            return false;
        }
        if (off == REG_INTCTL && width == 4) {
            intctl = (int) value;
            return true;
        }
        if (off == REG_SSYNC && width == 4) {
            ssync = (int) value & 0xFF;
            return false;
        }
        if (off == REG_CORBLBASE && width == 4) {
            corbBase = (corbBase & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FF80L);
            return false;
        }
        if (off == REG_CORBUBASE && width == 4) {
            corbBase = (corbBase & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            return false;
        }
        if (off == REG_CORBWP && width <= 2) {
            corbWp = (int) (value & 0xFFL);
            if ((corbCtl & CORBCTL_RUN) != 0) {
                if (drainCorbLocked()) {
                    irqDirty = true;
                }
            }
            return irqDirty;
        }
        if (off == REG_CORBRP && width <= 2) {
            int v = (int) (value & 0xFFFFL);
            if ((v & CORBRP_RST) != 0) {
                corbRp = CORBRP_RST; // Pointer reset to 0 while holding RST bit
            } else {
                corbRp = 0;
            }
            return false;
        }
        if (off == REG_CORBCTL && width == 1) {
            corbCtl = (int) (value & 0x03L);
            if ((corbCtl & CORBCTL_RUN) != 0 && drainCorbLocked()) {
                irqDirty = true;
            }
            return irqDirty;
        }
        if (off == REG_CORBSTS && width == 1) {
            corbSts &= ~((int) value & 0x01);
            return true;
        }
        if (off == REG_CORBSIZE && width == 1) {
            int sel = (int) (value & 0x03L);
            if (sel <= 2) {
                corbSizeReg = 0x40 | sel;
            }
            return false;
        }
        if (off == REG_RIRBLBASE && width == 4) {
            rirbBase = (rirbBase & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FF80L);
            return false;
        }
        if (off == REG_RIRBUBASE && width == 4) {
            rirbBase = (rirbBase & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            return false;
        }
        if (off == REG_RIRBWP && width <= 2) {
            if ((value & RIRBWP_RST) != 0) {
                rirbWp = 0;
                rirbResponseCount = 0;
            }
            return false;
        }
        if (off == REG_RINTCNT && width <= 2) {
            rintCnt = (int) (value & 0xFFL);
            return false;
        }
        if (off == REG_RIRBCTL && width == 1) {
            rirbCtl = (int) (value & 0x07L);
            return true;
        }
        if (off == REG_RIRBSTS && width == 1) {
            rirbSts &= ~((int) value & (RIRBSTS_RINTFL | RIRBSTS_RIRBOIS));
            return true;
        }
        if (off == REG_RIRBSIZE && width == 1) {
            int sel = (int) (value & 0x03L);
            if (sel <= 2) {
                rirbSizeReg = 0x40 | sel;
            }
            return false;
        }
        if (off == REG_ICW && width == 4) {
            icw = (int) value;
            return false;
        }
        if (off == REG_ICS && width <= 2) {
            int v = (int) (value & 0xFFFFL);
            if ((v & ICS_IRV) != 0) {
                ics &= ~ICS_IRV;
            }
            if ((v & ICS_ICB) != 0) {
                irr = executeCodecVerbLocked(icw);
                ics = ICS_IRV; // Completed immediately, ICB=0, IRV=1
            }
            return false;
        }
        if (off == REG_DPLBASE && width == 4) {
            dpBase = (dpBase & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FF81L);
            return false;
        }
        if (off == REG_DPUBASE && width == 4) {
            dpBase = (dpBase & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            return false;
        }
        // Fallback: split multi-byte writes into aligned sub-writes (e.g. 16/32-bit write covering CORBCTL+CORBSTS)
        if (width == 2 && (off == REG_CORBCTL || off == REG_RIRBCTL)) {
            irqDirty |= writeControllerLocked(off, 1, value & 0xFFL);
            irqDirty |= writeControllerLocked(off + 1, 1, (value >>> 8) & 0xFFL);
            return irqDirty;
        }
        if (width == 4 && (off == REG_CORBCTL || off == REG_RIRBCTL || off == REG_WAKEEN || off == REG_CORBWP
            || off == REG_RIRBWP)) {
            if (off == REG_WAKEEN) {
                irqDirty |= writeControllerLocked(REG_WAKEEN, 2, value & 0xFFFFL);
                irqDirty |= writeControllerLocked(REG_STATESTS, 2, (value >>> 16) & 0xFFFFL);
                return irqDirty;
            }
            if (off == REG_CORBWP) {
                irqDirty |= writeControllerLocked(REG_CORBWP, 2, value & 0xFFFFL);
                irqDirty |= writeControllerLocked(REG_CORBRP, 2, (value >>> 16) & 0xFFFFL);
                return irqDirty;
            }
            if (off == REG_RIRBWP) {
                irqDirty |= writeControllerLocked(REG_RIRBWP, 2, value & 0xFFFFL);
                irqDirty |= writeControllerLocked(REG_RINTCNT, 2, (value >>> 16) & 0xFFFFL);
                return irqDirty;
            }
            for (int i = 0; i < 4; i++) {
                irqDirty |= writeControllerLocked(off + i, 1, (value >>> (i * 8)) & 0xFFL);
            }
            return irqDirty;
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // CORB / RIRB & HDA Codec Verb Execution
    // -------------------------------------------------------------------------

    private int ringEntryCount(int sizeReg) {
        int sel = sizeReg & 0x03;
        if (sel == 0) {
            return 2;
        }
        if (sel == 1) {
            return 16;
        }
        return 256;
    }

    private boolean drainCorbLocked() {
        if (corbBase == 0L || (corbRp & CORBRP_RST) != 0) {
            return false;
        }
        int corbEntries = ringEntryCount(corbSizeReg);
        int rp = (corbRp & 0xFF) % corbEntries;
        int wp = (corbWp & 0xFF) % corbEntries;
        boolean irqDirty = false;
        int guard = 0;
        while (rp != wp && guard++ < corbEntries) {
            rp = (rp + 1) % corbEntries;
            long cmdAddr = corbBase + (long) rp * 4L;
            int verb;
            try {
                verb = ram.read32(cmdAddr);
            } catch (TrapException ex) {
                corbSts |= 0x01; // CMEI
                irqDirty = true;
                break;
            }
            int cad = (verb >>> 28) & 0x0F;
            if (cad == 0) {
                int response = executeCodecVerbLocked(verb);
                if (pushRirbLocked(response, 0)) {
                    irqDirty = true;
                }
            }
        }
        corbRp = rp;
        return irqDirty;
    }

    private boolean pushRirbLocked(int response, int responseEx) {
        if ((rirbCtl & RIRBCTL_DMA) == 0 || rirbBase == 0L) {
            return false;
        }
        int rirbEntries = ringEntryCount(rirbSizeReg);
        rirbWp = (rirbWp + 1) % rirbEntries;
        long entryAddr = rirbBase + (long) rirbWp * 8L;
        try {
            ram.write32(entryAddr, response);
            ram.write32(entryAddr + 4L, responseEx);
        } catch (TrapException ex) {
            rirbSts |= RIRBSTS_RIRBOIS;
            return true;
        }
        rirbResponseCount++;
        int threshold = (rintCnt == 0) ? 256 : rintCnt;
        if (rirbResponseCount >= threshold) {
            rirbResponseCount = 0;
            rirbSts |= RIRBSTS_RINTFL;
            return true;
        }
        return false;
    }

    /** Executes one 32-bit HDA verb addressed to Codec 0 and returns the 32-bit response. */
    private int executeCodecVerbLocked(int cmd) {
        int cad = (cmd >>> 28) & 0x0F;
        if (cad != 0) {
            return 0;
        }
        int nid = (cmd >>> 20) & 0xFF;
        int top4 = (cmd >>> 16) & 0x0F;

        // 4-bit verbs (0x2, 0x3, 0xA, 0xB) carry 16-bit payload
        if (top4 == VERB4_SET_STREAM_FORMAT) {
            int fmt = cmd & 0xFFFF;
            if (nid == NID_DAC) {
                dacStreamFormat = fmt;
            } else if (nid == NID_ADC) {
                adcStreamFormat = fmt;
            }
            return 0;
        }
        if (top4 == VERB4_GET_STREAM_FORMAT) {
            if (nid == NID_DAC) {
                return dacStreamFormat & 0xFFFF;
            }
            if (nid == NID_ADC) {
                return adcStreamFormat & 0xFFFF;
            }
            return 0;
        }
        if (top4 == VERB4_SET_AMP_GAIN_MUTE) {
            int payload = cmd & 0xFFFF;
            boolean setLeft = (payload & (1 << 13)) != 0;
            boolean setRight = (payload & (1 << 12)) != 0;
            int val = payload & 0xFF; // bit 7 = mute, bits 6:0 = gain
            if (nid == NID_DAC) {
                if (setLeft) {
                    dacAmpL = val;
                }
                if (setRight) {
                    dacAmpR = val;
                }
            } else if (nid == NID_ADC) {
                if (setLeft) {
                    adcAmpL = val;
                }
                if (setRight) {
                    adcAmpR = val;
                }
            }
            return 0;
        }
        if (top4 == VERB4_GET_AMP_GAIN_MUTE) {
            int payload = cmd & 0xFFFF;
            boolean getLeft = (payload & (1 << 13)) != 0;
            if (nid == NID_DAC) {
                return (getLeft ? dacAmpL : dacAmpR) & 0xFF;
            }
            if (nid == NID_ADC) {
                return (getLeft ? adcAmpL : adcAmpR) & 0xFF;
            }
            return 0;
        }

        // 12-bit verbs carry 8-bit payload
        int verb = (cmd >>> 8) & 0xFFF;
        int param = cmd & 0xFF;

        if (verb == VERB_GET_PARAMETER) {
            return handleGetParameterLocked(nid, param);
        }
        if (verb == VERB_GET_CONN_LIST_ENTRY) {
            if (nid == NID_SPEAKER_PIN && param == 0) {
                return NID_DAC;
            }
            if (nid == NID_ADC && param == 0) {
                return NID_MIC_PIN;
            }
            return 0;
        }
        if (verb == VERB_GET_CONN_SELECT || verb == VERB_SET_CONN_SELECT) {
            return 0;
        }
        if (verb == VERB_GET_POWER_STATE) {
            int ps = (nid == NID_DAC) ? dacPowerState : ((nid == NID_ADC) ? adcPowerState : afgPowerState);
            return (ps & 0x0F) | ((ps & 0x0F) << 4); // actual == set
        }
        if (verb == VERB_SET_POWER_STATE) {
            int ps = param & 0x0F;
            if (nid == NID_AFG) {
                afgPowerState = ps;
            } else if (nid == NID_DAC) {
                dacPowerState = ps;
            } else if (nid == NID_ADC) {
                adcPowerState = ps;
            }
            return 0;
        }
        if (verb == VERB_GET_CHANNEL_STREAMID) {
            if (nid == NID_DAC) {
                return dacChannelStreamId & 0xFF;
            }
            if (nid == NID_ADC) {
                return adcChannelStreamId & 0xFF;
            }
            return 0;
        }
        if (verb == VERB_SET_CHANNEL_STREAMID) {
            if (nid == NID_DAC) {
                dacChannelStreamId = param & 0xFF;
            } else if (nid == NID_ADC) {
                adcChannelStreamId = param & 0xFF;
            }
            return 0;
        }
        if (verb == VERB_GET_PIN_WIDGET_CONTROL) {
            if (nid == NID_SPEAKER_PIN) {
                return speakerPinCtrl & 0xFF;
            }
            if (nid == NID_MIC_PIN) {
                return micPinCtrl & 0xFF;
            }
            return 0;
        }
        if (verb == VERB_SET_PIN_WIDGET_CONTROL) {
            if (nid == NID_SPEAKER_PIN) {
                speakerPinCtrl = param & 0xFF;
            } else if (nid == NID_MIC_PIN) {
                micPinCtrl = param & 0xFF;
            }
            return 0;
        }
        if (verb == VERB_GET_PIN_SENSE) {
            if (nid == NID_SPEAKER_PIN || nid == NID_MIC_PIN) {
                return 0x8000_0000; // Jack presence detected
            }
            return 0;
        }
        if (verb == VERB_GET_CONFIG_DEFAULT) {
            if (nid == NID_SPEAKER_PIN) {
                return 0x0101_4010; // Rear green jack, Line Out / Speaker, assoc 1 seq 0
            }
            if (nid == NID_MIC_PIN) {
                return 0x01A1_9020; // Rear pink jack, Mic In, assoc 2 seq 0
            }
            return 0;
        }
        if (verb == VERB_FUNCTION_RESET) {
            resetCodecStateLocked();
            return 0;
        }
        return 0;
    }

    private int handleGetParameterLocked(int nid, int param) {
        switch (nid) {
            case NID_ROOT:
                if (param == PARAM_VENDOR_ID) {
                    return CODEC_VENDOR_ID;
                }
                if (param == PARAM_REVISION_ID) {
                    return CODEC_REVISION_ID;
                }
                if (param == PARAM_SUB_NODE_COUNT) {
                    return (NID_AFG << 16) | 1;
                }
                return 0;
            case NID_AFG:
                if (param == PARAM_SUB_NODE_COUNT) {
                    return (NID_DAC << 16) | 4; // Nodes 2, 3, 4, 5
                }
                if (param == PARAM_FUNC_GROUP_TYPE) {
                    return 0x0000_0001; // Audio Function Group
                }
                if (param == PARAM_AUDIO_FG_CAPS) {
                    return 0x0001_0001;
                }
                if (param == PARAM_PCM_SIZE_RATES) {
                    return 0x0002_007F; // 16-bit PCM, 8..48 kHz (incl. 44.1 & 48 kHz)
                }
                if (param == PARAM_STREAM_FORMATS) {
                    return 0x0000_0001; // PCM
                }
                if (param == PARAM_POWER_STATES) {
                    return 0x0000_0009; // D0 & D3
                }
                if (param == PARAM_IN_AMP_CAPS || param == PARAM_OUT_AMP_CAPS) {
                    return 0x8003_7F7F; // Mute capable, 0.5 dB step, 127 steps, 0 dB at 127
                }
                return 0;
            case NID_DAC:
                if (param == PARAM_AUDIO_WIDGET_CAPS) {
                    return 0x0000_041D; // Audio Output, AmpOverride, OutAmp, FmtOverride, Power, Stereo
                }
                if (param == PARAM_PCM_SIZE_RATES) {
                    return 0x0002_007F;
                }
                if (param == PARAM_STREAM_FORMATS) {
                    return 0x0000_0001;
                }
                if (param == PARAM_OUT_AMP_CAPS) {
                    return 0x8003_7F7F;
                }
                return 0;
            case NID_SPEAKER_PIN:
                if (param == PARAM_AUDIO_WIDGET_CAPS) {
                    return 0x0040_0101; // Pin Complex, ConnList, Stereo
                }
                if (param == PARAM_PIN_CAPS) {
                    return 0x0000_0014; // Output + Presence Detect
                }
                if (param == PARAM_CONN_LIST_LEN) {
                    return 1;
                }
                return 0;
            case NID_ADC:
                if (param == PARAM_AUDIO_WIDGET_CAPS) {
                    return 0x0010_051B; // Audio Input, AmpOverride, InAmp, FmtOverride, ConnList, Power, Stereo
                }
                if (param == PARAM_PCM_SIZE_RATES) {
                    return 0x0002_007F;
                }
                if (param == PARAM_STREAM_FORMATS) {
                    return 0x0000_0001;
                }
                if (param == PARAM_IN_AMP_CAPS) {
                    return 0x8003_7F7F;
                }
                if (param == PARAM_CONN_LIST_LEN) {
                    return 1;
                }
                return 0;
            case NID_MIC_PIN:
                if (param == PARAM_AUDIO_WIDGET_CAPS) {
                    return 0x0040_0001; // Pin Complex, Stereo
                }
                if (param == PARAM_PIN_CAPS) {
                    return 0x0000_0024; // Input + Presence Detect
                }
                return 0;
            default:
                return 0;
        }
    }

    // -------------------------------------------------------------------------
    // Stream Descriptors (0x80..0x17F)
    // -------------------------------------------------------------------------

    private long readStreamLocked(StreamDesc s, int reg, int width) {
        long res = 0L;
        for (int i = 0; i < width; i++) {
            int r = reg + i;
            int b;
            if (r >= SD_CTL && r < SD_CTL + 3) {
                b = (s.ctl >>> ((r - SD_CTL) * 8)) & 0xFF;
            } else if (r == SD_STS) {
                int st = s.sts & 0xDF;
                if ((s.ctl & SD_CTL_RUN) != 0 && (s.ctl & SD_CTL_SRST) == 0) {
                    st |= SD_STS_FIFORDY;
                }
                b = st & 0xFF;
            } else if (r >= SD_LPIB && r < SD_LPIB + 4) {
                b = (s.lpib >>> ((r - SD_LPIB) * 8)) & 0xFF;
            } else if (r >= SD_CBL && r < SD_CBL + 4) {
                b = (s.cbl >>> ((r - SD_CBL) * 8)) & 0xFF;
            } else if (r == SD_LVI) {
                b = s.lvi & 0xFF;
            } else if (r == SD_LVI + 1) {
                b = (s.lvi >>> 8) & 0xFF;
            } else if (r == SD_FIFOS) {
                b = 0x80; // 128-byte FIFO
            } else if (r == SD_FIFOS + 1) {
                b = 0x00;
            } else if (r == SD_FMT) {
                b = s.fmt & 0xFF;
            } else if (r == SD_FMT + 1) {
                b = (s.fmt >>> 8) & 0xFF;
            } else if (r >= SD_BDPL && r < SD_BDPL + 4) {
                b = (int) ((s.bdlBase >>> ((r - SD_BDPL) * 8)) & 0xFFL);
            } else if (r >= SD_BDPU && r < SD_BDPU + 4) {
                b = (int) ((s.bdlBase >>> (32 + (r - SD_BDPU) * 8)) & 0xFFL);
            } else {
                b = 0;
            }
            res |= ((long) b) << (i * 8);
        }
        return res;
    }

    private boolean writeStreamLocked(StreamDesc s, int reg, int width, long value) {
        boolean irqDirty = false;
        boolean wasRunning = s.isRunning();
        for (int i = 0; i < width; i++) {
            int r = reg + i;
            int b = (int) ((value >>> (i * 8)) & 0xFFL);
            if (r >= SD_CTL && r < SD_CTL + 3) {
                int shift = (r - SD_CTL) * 8;
                int mask = 0xFF << shift;
                s.ctl = (s.ctl & ~mask) | (b << shift);
                if (r == SD_CTL && (b & SD_CTL_SRST) != 0) {
                    // Enter stream reset: clear pointers & status, keep SRST=1 until guest clears it
                    s.sts = 0;
                    s.lpib = 0;
                    s.curBdlIndex = 0;
                    s.curEntryOffset = 0;
                    s.entryLoaded = false;
                    s.lastPollNanos = 0L;
                    s.fracNanosAcc = 0L;
                    s.ctl &= ~SD_CTL_RUN;
                }
                irqDirty = true;
            } else if (r == SD_STS) {
                s.sts &= ~(b & SD_STS_W1C_MASK);
                irqDirty = true;
            } else if (r >= SD_CBL && r < SD_CBL + 4) {
                int shift = (r - SD_CBL) * 8;
                int mask = 0xFF << shift;
                s.cbl = (s.cbl & ~mask) | (b << shift);
            } else if (r == SD_LVI) {
                s.lvi = b & 0xFF;
            } else if (r == SD_FMT) {
                s.fmt = (s.fmt & 0xFF00) | b;
            } else if (r == SD_FMT + 1) {
                s.fmt = (s.fmt & 0x00FF) | (b << 8);
            } else if (r >= SD_BDPL && r < SD_BDPL + 4) {
                int shift = (r - SD_BDPL) * 8;
                long mask = 0xFFL << shift;
                s.bdlBase = ((s.bdlBase & ~mask) | ((long) b << shift)) & ~0x7FL;
            } else if (r >= SD_BDPU && r < SD_BDPU + 4) {
                int shift = 32 + (r - SD_BDPU) * 8;
                long mask = 0xFFL << shift;
                s.bdlBase = (s.bdlBase & ~mask) | ((long) b << shift);
            }
        }
        boolean nowRunning = s.isRunning();
        if (nowRunning && !wasRunning) {
            s.curBdlIndex = 0;
            s.curEntryOffset = 0;
            s.lpib = 0;
            s.entryLoaded = false;
            s.lastPollNanos = nanoClock.nanoTime();
            s.fracNanosAcc = 0L;
            loadStreamBdlEntryLocked(s);
            syncChannelStreamStateLocked();
        } else if (!nowRunning && wasRunning) {
            syncChannelStreamStateLocked();
        }
        return irqDirty;
    }

    private void loadStreamBdlEntryLocked(StreamDesc s) {
        if (s.bdlBase == 0L) {
            s.entryLoaded = false;
            return;
        }
        long descAddr = s.bdlBase + (long) s.curBdlIndex * 16L;
        try {
            long bufAddr = ram.read64(descAddr);
            int len = ram.read32(descAddr + 8L);
            int ioc = ram.read32(descAddr + 12L);
            s.curEntryAddr = bufAddr;
            s.curEntryLen = Math.max(0, len);
            s.curEntryIoc = (ioc & 1) != 0;
            s.curEntryOffset = 0;
            s.entryLoaded = true;
        } catch (TrapException ex) {
            s.sts |= SD_STS_DESE;
            s.ctl &= ~SD_CTL_RUN;
            s.entryLoaded = false;
            syncChannelStreamStateLocked();
        }
    }

    private int computeIntStsLocked() {
        int sis = 0;
        for (int i = 0; i < NUM_STREAMS; i++) {
            if ((streams[i].sts & SD_STS_W1C_MASK) != 0) {
                sis |= (1 << i);
            }
        }
        boolean cis = ((rirbSts & (RIRBSTS_RINTFL | RIRBSTS_RIRBOIS)) != 0)
            || ((statests & wakeen) != 0)
            || ((corbSts & 0x01) != 0);
        int sts = sis;
        if (cis) {
            sts |= INTCTL_CIE;
        }
        if (sis != 0 || cis) {
            sts |= INTCTL_GIE;
        }
        return sts;
    }

    private void refreshIntx() {
        boolean assertIrq;
        synchronized (this) {
            if (closed || (intctl & INTCTL_GIE) == 0) {
                assertIrq = false;
            } else {
                boolean ctrlIrq = (intctl & INTCTL_CIE) != 0
                    && (((rirbSts & RIRBSTS_RINTFL) != 0 && (rirbCtl & RIRBCTL_INT) != 0)
                        || ((rirbSts & RIRBSTS_RIRBOIS) != 0 && (rirbCtl & 0x04) != 0)
                        || ((statests & wakeen) != 0));
                boolean streamIrq = false;
                for (int i = 0; i < NUM_STREAMS; i++) {
                    if ((intctl & (1 << i)) != 0 && streams[i].hasPendingIrq()) {
                        streamIrq = true;
                        break;
                    }
                }
                assertIrq = ctrlIrq || streamIrq;
            }
        }
        setIntxAsserted(assertIrq);
    }

    private void syncChannelStreamStateLocked() {
        AudioHostChannel ch = this.channel;
        if (ch == null || ch.isClosed()) {
            return;
        }
        boolean pb = false;
        boolean cap = false;
        if (!closed) {
            for (int i = 0; i < NUM_ISS; i++) {
                if (streams[i].isRunning()) {
                    cap = true;
                    break;
                }
            }
            for (int i = NUM_ISS; i < NUM_STREAMS; i++) {
                if (streams[i].isRunning()) {
                    pb = true;
                    break;
                }
            }
        }
        ch.setStreamActive(pb, cap);
    }

    // -------------------------------------------------------------------------
    // Wall-Clock Paced Stream BDL DMA Poll
    // -------------------------------------------------------------------------

    /**
     * Advances running Input &amp; Output HDA streams paced by {@link #nanoClock}, streaming PCM
     * into/from {@link AudioHostChannel}, updating {@code SD_LPIB} and DMA Position Buffer, and
     * raising PCI INTx when {@code IOC} completes.
     */
    public void poll() {
        boolean irqDirty = false;
        synchronized (this) {
            if (closed || (gctl & GCTL_CRST) == 0) {
                return;
            }
            long now = nanoClock.nanoTime();
            for (int i = 0; i < NUM_STREAMS; i++) {
                StreamDesc s = streams[i];
                if (!s.isRunning()) {
                    continue;
                }
                if ((ssync & (1 << i)) != 0) {
                    s.lastPollNanos = now;
                    continue;
                }
                if (pollStreamLocked(s, now)) {
                    irqDirty = true;
                }
            }
        }
        if (irqDirty) {
            refreshIntx();
        }
    }

    private boolean pollStreamLocked(StreamDesc s, long now) {
        if (s.lastPollNanos == 0L) {
            s.lastPollNanos = now;
            return false;
        }
        long elapsed = now - s.lastPollNanos;
        if (elapsed <= 0L) {
            return false;
        }
        if (elapsed > MAX_POLL_ELAPSED_NANOS) {
            elapsed = MAX_POLL_ELAPSED_NANOS;
        }
        s.lastPollNanos = now;

        int rate = decodeFormatSampleRate(s.fmt);
        int channels = decodeFormatChannels(s.fmt);
        int bytesPerSample = decodeFormatBytesPerSample(s.fmt);
        int bytesPerFrame = channels * bytesPerSample;
        if (bytesPerFrame <= 0) {
            return false;
        }

        long scaled = elapsed * (long) rate + s.fracNanosAcc;
        int dueFrames = (int) (scaled / 1_000_000_000L);
        s.fracNanosAcc = scaled % 1_000_000_000L;
        if (dueFrames <= 0) {
            return false;
        }

        boolean irqDirty = false;
        int guard = 0;
        while (dueFrames > 0 && s.isRunning() && guard++ < 64) {
            if (!s.entryLoaded) {
                loadStreamBdlEntryLocked(s);
                if (!s.entryLoaded) {
                    irqDirty = true;
                    break;
                }
            }
            int remBytes = s.curEntryLen - s.curEntryOffset;
            if (remBytes < bytesPerFrame) {
                if (advanceStreamBdlLocked(s)) {
                    irqDirty = true;
                }
                continue;
            }
            int availFrames = remBytes / bytesPerFrame;
            int chunkFrames = Math.min(dueFrames, availFrames);
            int chunkBytes = chunkFrames * bytesPerFrame;
            int chunkSamples = chunkFrames * channels;
            long physAddr = s.curEntryAddr + (long) s.curEntryOffset;

            ensureScratch(chunkSamples, chunkBytes);
            AudioHostChannel ch = this.channel;
            if (s.output) {
                try {
                    byte[] src = ram.readBytes(physAddr, chunkBytes);
                    float gainL = ampToGain(dacAmpL);
                    float gainR = ampToGain(dacAmpR);
                    if ((speakerPinCtrl & 0x40) == 0) {
                        gainL = 0.0f;
                        gainR = 0.0f;
                    }
                    decodeGuestPcm(src, chunkFrames, channels, bytesPerSample, gainL, gainR, pcmScratch);
                    if (ch != null && !ch.isClosed()) {
                        ch.writePlaybackFrames(pcmScratch, 0, chunkFrames, rate, channels);
                    }
                    playbackFramesProcessed += chunkFrames;
                } catch (TrapException ex) {
                    s.sts |= SD_STS_FIFOE;
                    s.ctl &= ~SD_CTL_RUN;
                    syncChannelStreamStateLocked();
                    irqDirty = true;
                    break;
                }
            } else {
                if (ch != null && !ch.isClosed()) {
                    ch.readCaptureFrames(pcmScratch, 0, chunkFrames, rate, channels);
                } else {
                    Arrays.fill(pcmScratch, 0, chunkSamples, (short) 0);
                }
                float gainL = ampToGain(adcAmpL);
                float gainR = ampToGain(adcAmpR);
                if ((micPinCtrl & 0x20) == 0) {
                    gainL = 0.0f;
                    gainR = 0.0f;
                }
                encodeGuestPcm(pcmScratch, chunkFrames, channels, bytesPerSample, gainL, gainR, dmaByteScratch);
                try {
                    ram.writeBytes(physAddr, dmaByteScratch, 0, chunkBytes);
                    captureFramesProcessed += chunkFrames;
                } catch (TrapException ex) {
                    s.sts |= SD_STS_FIFOE;
                    s.ctl &= ~SD_CTL_RUN;
                    syncChannelStreamStateLocked();
                    irqDirty = true;
                    break;
                }
            }

            s.curEntryOffset += chunkBytes;
            if (s.cbl > 0) {
                s.lpib = (int) (((long) s.lpib + chunkBytes) % (long) s.cbl);
            } else {
                s.lpib += chunkBytes;
            }
            writeDmaPosBufferLocked(s);
            dueFrames -= chunkFrames;

            if (s.curEntryOffset >= s.curEntryLen) {
                if (advanceStreamBdlLocked(s)) {
                    irqDirty = true;
                }
            }
        }
        return irqDirty;
    }

    private boolean advanceStreamBdlLocked(StreamDesc s) {
        boolean irqDirty = false;
        if (s.curEntryIoc) {
            s.sts |= SD_STS_BCIS;
            irqDirty = true;
        }
        int entryCount = Math.max(1, (s.lvi & 0xFF) + 1);
        s.curBdlIndex = (s.curBdlIndex + 1) % entryCount;
        s.entryLoaded = false;
        loadStreamBdlEntryLocked(s);
        return irqDirty;
    }

    private void writeDmaPosBufferLocked(StreamDesc s) {
        if ((dpBase & 1L) == 0L) {
            return;
        }
        long base = dpBase & ~0x7FL;
        if (base == 0L) {
            return;
        }
        try {
            ram.write32(base + (long) s.index * 8L, s.lpib);
        } catch (TrapException ignored) {}
    }

    private static float ampToGain(int ampReg) {
        if ((ampReg & 0x80) != 0) {
            return 0.0f; // Muted
        }
        int gainStep = ampReg & 0x7F;
        if (gainStep >= AMP_MAX_GAIN) {
            return 1.0f;
        }
        int attenSteps = AMP_MAX_GAIN - gainStep;
        return (float) Math.pow(10.0, (-0.5 * attenSteps) / 20.0);
    }

    private static void decodeGuestPcm(byte[] src, int frames, int channels, int bytesPerSample, float gainL,
        float gainR, short[] dst) {
        int p = 0;
        for (int f = 0; f < frames; f++) {
            for (int c = 0; c < channels; c++) {
                short s;
                if (bytesPerSample == 2) {
                    s = (short) ((src[p] & 0xFF) | (src[p + 1] << 8));
                    p += 2;
                } else if (bytesPerSample == 1) {
                    s = (short) ((src[p++] - 128) << 8);
                } else {
                    int s32 = (src[p] & 0xFF) | ((src[p + 1] & 0xFF) << 8) | ((src[p + 2] & 0xFF) << 16)
                        | (src[p + 3] << 24);
                    p += 4;
                    s = (short) (s32 >> 16);
                }
                float g = (c == 0) ? gainL : gainR;
                dst[f * channels + c] = scaleSample(s, g);
            }
        }
    }

    private static void encodeGuestPcm(short[] src, int frames, int channels, int bytesPerSample, float gainL,
        float gainR, byte[] dst) {
        int p = 0;
        for (int f = 0; f < frames; f++) {
            for (int c = 0; c < channels; c++) {
                float g = (c == 0) ? gainL : gainR;
                short s = scaleSample(src[f * channels + c], g);
                if (bytesPerSample == 2) {
                    dst[p++] = (byte) (s & 0xFF);
                    dst[p++] = (byte) ((s >>> 8) & 0xFF);
                } else if (bytesPerSample == 1) {
                    dst[p++] = (byte) (((s >> 8) + 128) & 0xFF);
                } else {
                    int s32 = ((int) s) << 16;
                    dst[p++] = (byte) (s32 & 0xFF);
                    dst[p++] = (byte) ((s32 >>> 8) & 0xFF);
                    dst[p++] = (byte) ((s32 >>> 16) & 0xFF);
                    dst[p++] = (byte) ((s32 >>> 24) & 0xFF);
                }
            }
        }
    }

    private static short scaleSample(short s, float gain) {
        if (gain == 1.0f) {
            return s;
        }
        if (gain <= 0.0f) {
            return 0;
        }
        int scaled = Math.round(s * gain);
        if (scaled > 32767) {
            return 32767;
        }
        if (scaled < -32768) {
            return -32768;
        }
        return (short) scaled;
    }

    private void ensureScratch(int samples, int bytes) {
        if (pcmScratch.length < samples) {
            pcmScratch = new short[samples];
        }
        if (dmaByteScratch.length < bytes) {
            dmaByteScratch = new byte[bytes];
        }
    }

    private void resetCodecStateLocked() {
        afgPowerState = 0;
        dacPowerState = 0;
        adcPowerState = 0;
        dacStreamFormat = 0x0011;
        adcStreamFormat = 0x0011;
        dacChannelStreamId = 0x10;
        adcChannelStreamId = 0x10;
        dacAmpL = AMP_MAX_GAIN;
        dacAmpR = AMP_MAX_GAIN;
        adcAmpL = AMP_MAX_GAIN;
        adcAmpR = AMP_MAX_GAIN;
        speakerPinCtrl = 0x40;
        micPinCtrl = 0x20;
    }

    private void resetControllerRegistersLocked(boolean clearGctl) {
        if (clearGctl) {
            gctl = 0;
        }
        wakeen = 0;
        statests = 0;
        gsts = 0;
        intctl = 0;
        ssync = 0;
        corbBase = 0L;
        corbWp = 0;
        corbRp = 0;
        corbCtl = 0;
        corbSts = 0;
        corbSizeReg = 0x42;
        rirbBase = 0L;
        rirbWp = 0;
        rintCnt = 1;
        rirbResponseCount = 0;
        rirbCtl = 0;
        rirbSts = 0;
        rirbSizeReg = 0x42;
        icw = 0;
        irr = 0;
        ics = 0;
        dpBase = 0L;
        resetCodecStateLocked();
        for (int i = 0; i < NUM_STREAMS; i++) {
            streams[i].reset();
        }
        syncChannelStreamStateLocked();
    }

    // -------------------------------------------------------------------------
    // Lifecycle & Snapshots
    // -------------------------------------------------------------------------

    @Override
    public void reset() {
        super.reset();
        synchronized (this) {
            resetControllerRegistersLocked(true);
            walclkOriginNanos = nanoClock.nanoTime();
            playbackFramesProcessed = 0L;
            captureFramesProcessed = 0L;
        }
        setIntxAsserted(false);
    }

    @Override
    public void save(NBTTagCompound nbt) {
        super.save(nbt);
        saveState(nbt);
    }

    @Override
    public void load(NBTTagCompound nbt) {
        super.load(nbt);
        loadState(nbt);
    }

    public synchronized void saveState(NBTTagCompound nbt) {
        nbt.setInteger("hdaGctl", gctl);
        nbt.setInteger("hdaWakeen", wakeen);
        nbt.setInteger("hdaStatests", statests);
        nbt.setInteger("hdaGsts", gsts);
        nbt.setInteger("hdaIntctl", intctl);
        nbt.setInteger("hdaSsync", ssync);
        nbt.setLong("hdaCorbBase", corbBase);
        nbt.setInteger("hdaCorbWp", corbWp);
        nbt.setInteger("hdaCorbRp", corbRp);
        nbt.setInteger("hdaCorbCtl", corbCtl);
        nbt.setInteger("hdaCorbSts", corbSts);
        nbt.setInteger("hdaCorbSz", corbSizeReg);
        nbt.setLong("hdaRirbBase", rirbBase);
        nbt.setInteger("hdaRirbWp", rirbWp);
        nbt.setInteger("hdaRintCnt", rintCnt);
        nbt.setInteger("hdaRirbCtl", rirbCtl);
        nbt.setInteger("hdaRirbSts", rirbSts);
        nbt.setInteger("hdaRirbSz", rirbSizeReg);
        nbt.setInteger("hdaIcw", icw);
        nbt.setInteger("hdaIrr", irr);
        nbt.setInteger("hdaIcs", ics);
        nbt.setLong("hdaDpBase", dpBase);
        nbt.setInteger("hdaAfgPs", afgPowerState);
        nbt.setInteger("hdaDacPs", dacPowerState);
        nbt.setInteger("hdaAdcPs", adcPowerState);
        nbt.setInteger("hdaDacFmt", dacStreamFormat);
        nbt.setInteger("hdaAdcFmt", adcStreamFormat);
        nbt.setInteger("hdaDacSid", dacChannelStreamId);
        nbt.setInteger("hdaAdcSid", adcChannelStreamId);
        nbt.setInteger("hdaDacAmpL", dacAmpL);
        nbt.setInteger("hdaDacAmpR", dacAmpR);
        nbt.setInteger("hdaAdcAmpL", adcAmpL);
        nbt.setInteger("hdaAdcAmpR", adcAmpR);
        nbt.setInteger("hdaSpkPin", speakerPinCtrl);
        nbt.setInteger("hdaMicPin", micPinCtrl);
        for (int i = 0; i < NUM_STREAMS; i++) {
            streams[i].save(nbt);
        }
    }

    public void loadState(NBTTagCompound nbt) {
        synchronized (this) {
            gctl = nbt.getInteger("hdaGctl");
            wakeen = nbt.getInteger("hdaWakeen") & 0xFFFF;
            statests = nbt.getInteger("hdaStatests") & 0xFFFF;
            gsts = nbt.getInteger("hdaGsts") & 0xFFFF;
            intctl = nbt.getInteger("hdaIntctl");
            ssync = nbt.getInteger("hdaSsync") & 0xFF;
            corbBase = nbt.getLong("hdaCorbBase");
            corbWp = nbt.getInteger("hdaCorbWp") & 0xFF;
            corbRp = nbt.getInteger("hdaCorbRp") & 0xFFFF;
            corbCtl = nbt.getInteger("hdaCorbCtl") & 0x03;
            corbSts = nbt.getInteger("hdaCorbSts") & 0x01;
            corbSizeReg = nbt.hasKey("hdaCorbSz") ? (nbt.getInteger("hdaCorbSz") & 0xFF) : 0x42;
            rirbBase = nbt.getLong("hdaRirbBase");
            rirbWp = nbt.getInteger("hdaRirbWp") & 0xFF;
            rintCnt = nbt.hasKey("hdaRintCnt") ? (nbt.getInteger("hdaRintCnt") & 0xFF) : 1;
            rirbCtl = nbt.getInteger("hdaRirbCtl") & 0x07;
            rirbSts = nbt.getInteger("hdaRirbSts") & 0xFF;
            rirbSizeReg = nbt.hasKey("hdaRirbSz") ? (nbt.getInteger("hdaRirbSz") & 0xFF) : 0x42;
            icw = nbt.getInteger("hdaIcw");
            irr = nbt.getInteger("hdaIrr");
            ics = nbt.getInteger("hdaIcs") & 0xFFFF;
            dpBase = nbt.getLong("hdaDpBase");
            afgPowerState = nbt.getInteger("hdaAfgPs") & 0x0F;
            dacPowerState = nbt.getInteger("hdaDacPs") & 0x0F;
            adcPowerState = nbt.getInteger("hdaAdcPs") & 0x0F;
            dacStreamFormat = nbt.hasKey("hdaDacFmt") ? (nbt.getInteger("hdaDacFmt") & 0xFFFF) : 0x0011;
            adcStreamFormat = nbt.hasKey("hdaAdcFmt") ? (nbt.getInteger("hdaAdcFmt") & 0xFFFF) : 0x0011;
            dacChannelStreamId = nbt.hasKey("hdaDacSid") ? (nbt.getInteger("hdaDacSid") & 0xFF) : 0x10;
            adcChannelStreamId = nbt.hasKey("hdaAdcSid") ? (nbt.getInteger("hdaAdcSid") & 0xFF) : 0x10;
            dacAmpL = nbt.hasKey("hdaDacAmpL") ? (nbt.getInteger("hdaDacAmpL") & 0xFF) : AMP_MAX_GAIN;
            dacAmpR = nbt.hasKey("hdaDacAmpR") ? (nbt.getInteger("hdaDacAmpR") & 0xFF) : AMP_MAX_GAIN;
            adcAmpL = nbt.hasKey("hdaAdcAmpL") ? (nbt.getInteger("hdaAdcAmpL") & 0xFF) : AMP_MAX_GAIN;
            adcAmpR = nbt.hasKey("hdaAdcAmpR") ? (nbt.getInteger("hdaAdcAmpR") & 0xFF) : AMP_MAX_GAIN;
            speakerPinCtrl = nbt.hasKey("hdaSpkPin") ? (nbt.getInteger("hdaSpkPin") & 0xFF) : 0x40;
            micPinCtrl = nbt.hasKey("hdaMicPin") ? (nbt.getInteger("hdaMicPin") & 0xFF) : 0x20;
            for (int i = 0; i < NUM_STREAMS; i++) {
                streams[i].load(nbt);
            }
            walclkOriginNanos = nanoClock.nanoTime();
            syncChannelStreamStateLocked();
        }
        refreshIntx();
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            for (int i = 0; i < NUM_STREAMS; i++) {
                streams[i].ctl &= ~SD_CTL_RUN;
            }
            syncChannelStreamStateLocked();
        }
        setIntxAsserted(false);
    }
}
