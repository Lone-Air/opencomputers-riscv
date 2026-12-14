package com.ocriscv.platform;

import java.io.Closeable;
import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Legacy PCI Intel ICH (82801AA) AC'97 Full-Duplex Audio Controller
 * ({@code VID=0x8086, DID=0x2415}, class {@code 0x040100}, PCI Slot 11, INTA -&gt; PLIC IRQ 35).
 *
 * <ul>
 * <li><b>BAR0 (256 B I/O — NAMBAR):</b> AC'97 2.1 SigmaTel STAC9700 Mixer registers (Reset,
 * Master/Headphone/Mono/PCM Out/Record volumes, Powerdown ready {@code 0x000F}, Extended Audio VRA
 * {@code 0x0001}, Front DAC / LR ADC variable sample rates {@code 8000..48000 Hz}, Vendor ID
 * {@code 0x8384:0x7600}).</li>
 * <li><b>BAR1 (64 B I/O — NABMBAR):</b> Bus Master DMA engines for PCM In ({@code 0x00}), PCM Out
 * ({@code 0x10}), and Mic In ({@code 0x20}) with 32-entry Buffer Descriptor Lists paced by
 * {@link XhciUsbPciDevice.NanoClock} directly into/from {@link AudioHostChannel}, plus Global
 * Control ({@code 0x2C}), Global Status ({@code 0x30}), and Codec Access Semaphore
 * ({@code 0x34}).</li>
 * </ul>
 *
 * <p>
 * Pure server/common Java with zero Minecraft client, LWJGL, or {@code javax.sound} imports.
 */
public final class PciAc97AudioDevice extends PciDevice implements Closeable {

    public static final int VENDOR_ID = 0x8086;
    public static final int DEVICE_ID = 0x2415;
    public static final int REVISION_ID = 0x01;
    /** Multimedia Controller / Multimedia Audio Controller ({@code CC_040100}). */
    public static final int CLASS_CODE = 0x04_01_00;
    public static final int SUBSYSTEM_VENDOR_ID = 0x8086;
    public static final int SUBSYSTEM_ID = 0x0000;

    /** Default bus-0 PCI slot ({@code 00:0B.0}), INTA swizzles to PLIC IRQ 35. */
    public static final int DEFAULT_PCI_SLOT = 11;
    public static final int INTERRUPT_PIN_INTA = 1;

    public static final int BAR_NAM = 0;
    public static final int BAR_NABM = 1;
    public static final int BAR_NAM_SIZE = 256;
    public static final int BAR_NABM_SIZE = 64;

    // NAMBAR (BAR0) AC'97 Mixer register offsets
    public static final int MIX_RESET = 0x00;
    public static final int MIX_MASTER_VOL = 0x02;
    public static final int MIX_HEADPHONE_VOL = 0x04;
    public static final int MIX_MONO_VOL = 0x06;
    public static final int MIX_PCM_OUT_VOL = 0x18;
    public static final int MIX_RECORD_SEL = 0x1A;
    public static final int MIX_RECORD_GAIN = 0x1C;
    public static final int MIX_POWERDOWN = 0x26;
    public static final int MIX_EXT_AUDIO_ID = 0x28;
    public static final int MIX_EXT_AUDIO_CTRL = 0x2A;
    public static final int MIX_PCM_FRONT_DAC_RATE = 0x2C;
    public static final int MIX_PCM_LR_ADC_RATE = 0x32;
    public static final int MIX_VENDOR_ID1 = 0x7C;
    public static final int MIX_VENDOR_ID2 = 0x7E;

    public static final int CODEC_VENDOR_ID1 = 0x8384; // SigmaTel
    public static final int CODEC_VENDOR_ID2 = 0x7600; // STAC9700
    public static final int POWERDOWN_READY_MASK = 0x000F;
    public static final int EXT_AUDIO_VRA = 0x0001;

    // NABMBAR (BAR1) Bus Master offsets
    public static final int ENGINE_PI = 0; // 0x00: PCM In (2ch stereo)
    public static final int ENGINE_PO = 1; // 0x10: PCM Out (2ch stereo)
    public static final int ENGINE_MC = 2; // 0x20: Mic In (1ch mono)
    public static final int NUM_ENGINES = 3;

    public static final int BM_BDBAR = 0x00;
    public static final int BM_CIV = 0x04;
    public static final int BM_LVI = 0x05;
    public static final int BM_SR = 0x06;
    public static final int BM_PICB = 0x08;
    public static final int BM_PIV = 0x0A;
    public static final int BM_CR = 0x0B;

    public static final int REG_GLOB_CNT = 0x2C;
    public static final int REG_GLOB_STA = 0x30;
    public static final int REG_CAS = 0x34;

    // Engine Status Register (SR) bits
    public static final int SR_DCH = 1 << 0;
    public static final int SR_CELV = 1 << 1;
    public static final int SR_LVBCI = 1 << 2;
    public static final int SR_BCIS = 1 << 3;
    public static final int SR_FIFOE = 1 << 4;
    public static final int SR_W1C_MASK = SR_LVBCI | SR_BCIS | SR_FIFOE;

    // Engine Control Register (CR) bits
    public static final int CR_RPBM = 1 << 0;
    public static final int CR_RR = 1 << 1;
    public static final int CR_LVBIE = 1 << 2;
    public static final int CR_FEIE = 1 << 3;
    public static final int CR_IOCE = 1 << 4;

    // Global Control / Status bits
    public static final int GLOB_CNT_COLD_RESET = 1 << 1;
    public static final int GLOB_CNT_WARM_RESET = 1 << 2;
    public static final int GLOB_STA_PIINT = 1 << 5;
    public static final int GLOB_STA_POINT = 1 << 6;
    public static final int GLOB_STA_MCINT = 1 << 7;
    public static final int GLOB_STA_PCR = 1 << 8;

    // BDL entry flags
    public static final int BDL_ENTRIES = 32;
    public static final int BDL_FLAG_BUP = 1 << 30;
    public static final int BDL_FLAG_IOC = 1 << 31;

    private static final int MIN_RATE = 8000;
    private static final int MAX_RATE = 48000;
    private static final long MAX_POLL_ELAPSED_NANOS = 100_000_000L; // 100 ms clamp

    private static final XhciUsbPciDevice.NanoClock SYSTEM_CLOCK = new XhciUsbPciDevice.NanoClock() {

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    };

    private static final class DmaEngine {

        final int index;
        final int channels; // 2 for PI/PO, 1 for MC
        final boolean playback;

        long bdbar;
        int civ;
        int lvi;
        int sr = SR_DCH;
        int picb;
        int piv;
        int cr;

        // Current BDL descriptor state
        long curBufAddr;
        int curBufTotalSamples;
        int curBufFlags;
        int curSampleOffset;
        boolean descriptorLoaded;
        long lastPollNanos;
        long fracNanosAcc;

        DmaEngine(int index, int channels, boolean playback) {
            this.index = index;
            this.channels = channels;
            this.playback = playback;
        }

        void resetRegs(boolean resetBdbar) {
            if (resetBdbar) {
                bdbar = 0L;
            }
            civ = 0;
            lvi = 0;
            sr = SR_DCH;
            picb = 0;
            piv = 0;
            cr = 0;
            curBufAddr = 0L;
            curBufTotalSamples = 0;
            curBufFlags = 0;
            curSampleOffset = 0;
            descriptorLoaded = false;
            lastPollNanos = 0L;
            fracNanosAcc = 0L;
        }

        boolean isRunning() {
            return (cr & CR_RPBM) != 0 && (sr & SR_DCH) == 0;
        }

        /**
         * Returns {@code true} while the guest stream is logically active (including a momentary
         * {@code civ == lvi} BDL tail wait with {@code CR_RPBM=1} and no fault) so
         * {@link AudioHostChannel} does not reset its resampler state on transient BDL underruns.
         */
        boolean isStreamActiveForChannel() {
            if ((cr & CR_RPBM) == 0 || (sr & SR_FIFOE) != 0 || bdbar == 0L) {
                return false;
            }
            return (sr & SR_DCH) == 0 || (sr & SR_CELV) != 0;
        }

        boolean hasActiveIrq() {
            return ((sr & SR_BCIS) != 0 && (cr & CR_IOCE) != 0)
                || ((sr & SR_LVBCI) != 0 && (cr & CR_LVBIE) != 0)
                || ((sr & SR_FIFOE) != 0 && (cr & CR_FEIE) != 0);
        }

        void save(NBTTagCompound nbt) {
            String p = "ac97E" + index + "_";
            nbt.setLong(p + "bdbar", bdbar);
            nbt.setInteger(p + "civ", civ);
            nbt.setInteger(p + "lvi", lvi);
            nbt.setInteger(p + "sr", sr);
            nbt.setInteger(p + "picb", picb);
            nbt.setInteger(p + "piv", piv);
            nbt.setInteger(p + "cr", cr);
            nbt.setLong(p + "curAddr", curBufAddr);
            nbt.setInteger(p + "curTot", curBufTotalSamples);
            nbt.setInteger(p + "curFlg", curBufFlags);
            nbt.setInteger(p + "curOff", curSampleOffset);
            nbt.setBoolean(p + "loaded", descriptorLoaded);
        }

        void load(NBTTagCompound nbt) {
            String p = "ac97E" + index + "_";
            bdbar = nbt.getLong(p + "bdbar") & 0xFFFF_FFF8L;
            civ = nbt.getInteger(p + "civ") & 0x1F;
            lvi = nbt.getInteger(p + "lvi") & 0x1F;
            sr = nbt.hasKey(p + "sr") ? (nbt.getInteger(p + "sr") & 0x1F) : SR_DCH;
            picb = nbt.getInteger(p + "picb") & 0xFFFF;
            piv = nbt.getInteger(p + "piv") & 0x1F;
            cr = nbt.getInteger(p + "cr") & 0x1F;
            curBufAddr = nbt.getLong(p + "curAddr") & 0xFFFF_FFFFL;
            curBufTotalSamples = Math.max(0, nbt.getInteger(p + "curTot"));
            curBufFlags = nbt.getInteger(p + "curFlg");
            curSampleOffset = Math.max(0, nbt.getInteger(p + "curOff"));
            descriptorLoaded = nbt.getBoolean(p + "loaded");
            lastPollNanos = 0L;
            fracNanosAcc = 0L;
        }
    }

    private final RamMemory ram;
    private volatile AudioHostChannel channel;
    private volatile XhciUsbPciDevice.NanoClock nanoClock = SYSTEM_CLOCK;
    private volatile boolean closed;

    // 128-byte AC'97 mixer register file (64 x 16-bit registers)
    private final short[] mixerRegs = new short[64];
    private final DmaEngine[] engines = new DmaEngine[] {
        new DmaEngine(ENGINE_PI, 2, false),
        new DmaEngine(ENGINE_PO, 2, true),
        new DmaEngine(ENGINE_MC, 1, false)
    };
    private int globCnt = GLOB_CNT_COLD_RESET;
    private int globSta = GLOB_STA_PCR;

    // Scratch buffers (accessed under synchronized(this))
    private byte[] dmaByteScratch = new byte[4096];
    private short[] pcmScratch = new short[2048];

    // Telemetry
    private long playbackFramesProcessed;
    private long captureFramesProcessed;

    public PciAc97AudioDevice(RamMemory ram, AudioHostChannel channel) {
        super(VENDOR_ID, DEVICE_ID, REVISION_ID, CLASS_CODE, SUBSYSTEM_VENDOR_ID, SUBSYSTEM_ID, INTERRUPT_PIN_INTA);
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        this.channel = channel;
        registerIoBar(BAR_NAM, BAR_NAM_SIZE);
        registerIoBar(BAR_NABM, BAR_NABM_SIZE);
        freezeResetImage();
        resetMixerLocked();
    }

    public void setNanoClockForTest(XhciUsbPciDevice.NanoClock clock) {
        this.nanoClock = (clock != null) ? clock : SYSTEM_CLOCK;
    }

    public AudioHostChannel getChannel() {
        return channel;
    }

    public synchronized int getPlaybackSampleRate() {
        int r = mixerRegs[MIX_PCM_FRONT_DAC_RATE >>> 1] & 0xFFFF;
        return clampRate(r);
    }

    public synchronized int getCaptureSampleRate() {
        int r = mixerRegs[MIX_PCM_LR_ADC_RATE >>> 1] & 0xFFFF;
        return clampRate(r);
    }

    public synchronized long getPlaybackFramesProcessed() {
        return playbackFramesProcessed;
    }

    public synchronized long getCaptureFramesProcessed() {
        return captureFramesProcessed;
    }

    public synchronized boolean hasActiveStreams() {
        return !closed && (engines[ENGINE_PO].isRunning() || engines[ENGINE_PI].isRunning()
            || engines[ENGINE_MC].isRunning());
    }

    private void resetMixerLocked() {
        Arrays.fill(mixerRegs, (short) 0);
        mixerRegs[MIX_RESET >>> 1] = 0x0000;
        mixerRegs[MIX_MASTER_VOL >>> 1] = 0x0000; // Unmuted, 0 dB
        mixerRegs[MIX_HEADPHONE_VOL >>> 1] = 0x0000;
        mixerRegs[MIX_MONO_VOL >>> 1] = 0x0000;
        mixerRegs[MIX_PCM_OUT_VOL >>> 1] = 0x0000; // Unmuted, 0 dB
        mixerRegs[MIX_RECORD_SEL >>> 1] = 0x0000; // Mic
        mixerRegs[MIX_RECORD_GAIN >>> 1] = 0x0000; // Unmuted, 0 dB
        mixerRegs[MIX_POWERDOWN >>> 1] = (short) POWERDOWN_READY_MASK;
        mixerRegs[MIX_EXT_AUDIO_ID >>> 1] = (short) EXT_AUDIO_VRA;
        mixerRegs[MIX_EXT_AUDIO_CTRL >>> 1] = (short) EXT_AUDIO_VRA;
        mixerRegs[MIX_PCM_FRONT_DAC_RATE >>> 1] = (short) AudioHostChannel.CANONICAL_SAMPLE_RATE;
        mixerRegs[MIX_PCM_LR_ADC_RATE >>> 1] = (short) AudioHostChannel.CANONICAL_SAMPLE_RATE;
        mixerRegs[MIX_VENDOR_ID1 >>> 1] = (short) CODEC_VENDOR_ID1;
        mixerRegs[MIX_VENDOR_ID2 >>> 1] = (short) CODEC_VENDOR_ID2;
    }

    // -------------------------------------------------------------------------
    // PCI BAR0 (NAMBAR Mixer) & BAR1 (NABMBAR Bus Master) Access
    // -------------------------------------------------------------------------

    @Override
    protected long readBar(int bar, long offset, int width) {
        if (bar == BAR_NAM) {
            return readNam((int) offset, width);
        }
        if (bar == BAR_NABM) {
            return readNabm((int) offset, width);
        }
        return allOnes(width);
    }

    @Override
    protected void writeBar(int bar, long offset, int width, long value) {
        if (bar == BAR_NAM) {
            writeNam((int) offset, width, value);
        } else if (bar == BAR_NABM) {
            writeNabm((int) offset, width, value);
        }
    }

    private synchronized long readNam(int offset, int width) {
        int off = offset & 0x7F;
        if (width == 2 && (off & 1) == 0) {
            return readMixerWordLocked(off) & 0xFFFFL;
        }
        if (width == 4 && (off & 1) == 0) {
            int lo = readMixerWordLocked(off) & 0xFFFF;
            int hi = readMixerWordLocked((off + 2) & 0x7F) & 0xFFFF;
            return (lo | ((long) hi << 16)) & 0xFFFF_FFFFL;
        }
        long res = 0L;
        for (int i = 0; i < width; i++) {
            int bOff = (off + i) & 0x7F;
            int word = readMixerWordLocked(bOff & ~1);
            int b = ((bOff & 1) == 0) ? (word & 0xFF) : ((word >>> 8) & 0xFF);
            res |= ((long) b) << (i * 8);
        }
        return res;
    }

    private synchronized void writeNam(int offset, int width, long value) {
        int off = offset & 0x7F;
        if (width == 2 && (off & 1) == 0) {
            writeMixerWordLocked(off, (int) (value & 0xFFFFL));
            return;
        }
        if (width == 4 && (off & 1) == 0) {
            writeMixerWordLocked(off, (int) (value & 0xFFFFL));
            writeMixerWordLocked((off + 2) & 0x7F, (int) ((value >>> 16) & 0xFFFFL));
            return;
        }
        for (int i = 0; i < width; i++) {
            int bOff = (off + i) & 0x7F;
            int regOff = bOff & ~1;
            int cur = readMixerWordLocked(regOff) & 0xFFFF;
            int b = (int) ((value >>> (i * 8)) & 0xFFL);
            int next = ((bOff & 1) == 0) ? ((cur & 0xFF00) | b) : ((cur & 0x00FF) | (b << 8));
            writeMixerWordLocked(regOff, next);
        }
    }

    private int readMixerWordLocked(int regOff) {
        int idx = (regOff >>> 1) & 0x3F;
        if (regOff == MIX_POWERDOWN) {
            return (mixerRegs[idx] & 0xFF00) | POWERDOWN_READY_MASK;
        }
        if (regOff == MIX_EXT_AUDIO_ID) {
            return EXT_AUDIO_VRA;
        }
        if (regOff == MIX_VENDOR_ID1) {
            return CODEC_VENDOR_ID1;
        }
        if (regOff == MIX_VENDOR_ID2) {
            return CODEC_VENDOR_ID2;
        }
        return mixerRegs[idx] & 0xFFFF;
    }

    private void writeMixerWordLocked(int regOff, int val) {
        int v = val & 0xFFFF;
        int idx = (regOff >>> 1) & 0x3F;
        if (regOff == MIX_RESET) {
            resetMixerLocked();
            return;
        }
        if (regOff == MIX_EXT_AUDIO_ID || regOff == MIX_VENDOR_ID1 || regOff == MIX_VENDOR_ID2) {
            return; // Read-only
        }
        if (regOff == MIX_POWERDOWN) {
            mixerRegs[idx] = (short) ((v & 0xFF00) | POWERDOWN_READY_MASK);
            return;
        }
        if (regOff == MIX_EXT_AUDIO_CTRL) {
            boolean wasVra = (mixerRegs[idx] & EXT_AUDIO_VRA) != 0;
            boolean nowVra = (v & EXT_AUDIO_VRA) != 0;
            mixerRegs[idx] = (short) (v & EXT_AUDIO_VRA);
            if (wasVra && !nowVra) {
                mixerRegs[MIX_PCM_FRONT_DAC_RATE >>> 1] = (short) AudioHostChannel.CANONICAL_SAMPLE_RATE;
                mixerRegs[MIX_PCM_LR_ADC_RATE >>> 1] = (short) AudioHostChannel.CANONICAL_SAMPLE_RATE;
            }
            return;
        }
        if (regOff == MIX_PCM_FRONT_DAC_RATE || regOff == MIX_PCM_LR_ADC_RATE) {
            mixerRegs[idx] = (short) clampRate(v);
            return;
        }
        mixerRegs[idx] = (short) v;
    }

    private long readNabm(int offset, int width) {
        synchronized (this) {
            if (offset < 0 || offset + width > BAR_NABM_SIZE) {
                return allOnes(width);
            }
            if (offset < 0x30 && offset < NUM_ENGINES * 0x10) {
                int engIdx = offset >>> 4;
                int reg = offset & 0x0F;
                return readEngineLocked(engines[engIdx], reg, width);
            }
            if (offset >= REG_GLOB_CNT && offset < REG_GLOB_CNT + 4) {
                return extractSubword(globCnt, offset - REG_GLOB_CNT, width);
            }
            if (offset >= REG_GLOB_STA && offset < REG_GLOB_STA + 4) {
                int sta = computeGlobStaLocked();
                return extractSubword(sta, offset - REG_GLOB_STA, width);
            }
            if (offset == REG_CAS) {
                return 0L; // Codec access semaphore immediately free
            }
            return 0L;
        }
    }

    private void writeNabm(int offset, int width, long value) {
        boolean irqDirty = false;
        synchronized (this) {
            if (offset < 0 || offset + width > BAR_NABM_SIZE) {
                return;
            }
            if (offset < NUM_ENGINES * 0x10) {
                int engIdx = offset >>> 4;
                int reg = offset & 0x0F;
                irqDirty = writeEngineLocked(engines[engIdx], reg, width, value);
            } else if (offset >= REG_GLOB_CNT && offset < REG_GLOB_CNT + 4) {
                int merged = mergeSubword(globCnt, offset - REG_GLOB_CNT, width, value);
                if ((merged & GLOB_CNT_COLD_RESET) == 0) {
                    resetMixerLocked();
                    for (int i = 0; i < NUM_ENGINES; i++) {
                        engines[i].resetRegs(true);
                    }
                    syncChannelStreamStateLocked();
                    irqDirty = true;
                }
                if ((merged & GLOB_CNT_WARM_RESET) != 0) {
                    merged &= ~GLOB_CNT_WARM_RESET;
                }
                globCnt = merged;
            } else if (offset >= REG_GLOB_STA && offset < REG_GLOB_STA + 4) {
                int w = (int) (value & 0xFFFF_FFFFL) << ((offset - REG_GLOB_STA) * 8);
                // Clear writable sticky bits (keep PCR high)
                globSta = (globSta & ~w) | GLOB_STA_PCR;
                irqDirty = true;
            }
        }
        if (irqDirty) {
            refreshIntx();
        }
    }

    private long readEngineLocked(DmaEngine e, int reg, int width) {
        if (reg == BM_BDBAR && width == 4) {
            return e.bdbar & 0xFFFF_FFFFL;
        }
        long res = 0L;
        for (int i = 0; i < width; i++) {
            int r = reg + i;
            int b;
            if (r >= BM_BDBAR && r < BM_BDBAR + 4) {
                b = (int) ((e.bdbar >>> ((r - BM_BDBAR) * 8)) & 0xFFL);
            } else if (r == BM_CIV) {
                b = e.civ & 0x1F;
            } else if (r == BM_LVI) {
                b = e.lvi & 0x1F;
            } else if (r == BM_SR) {
                b = e.sr & 0xFF;
            } else if (r == BM_SR + 1) {
                b = (e.sr >>> 8) & 0xFF;
            } else if (r == BM_PICB) {
                b = e.picb & 0xFF;
            } else if (r == BM_PICB + 1) {
                b = (e.picb >>> 8) & 0xFF;
            } else if (r == BM_PIV) {
                b = e.piv & 0x1F;
            } else if (r == BM_CR) {
                b = e.cr & 0xFF;
            } else {
                b = 0;
            }
            res |= ((long) b) << (i * 8);
        }
        return res;
    }

    private boolean writeEngineLocked(DmaEngine e, int reg, int width, long value) {
        boolean irqDirty = false;
        if (reg == BM_BDBAR && width == 4) {
            e.bdbar = value & 0xFFFF_FFF8L;
            return false;
        }
        // Handle byte-granular updates so 8/16/32-bit combined writes (e.g., LVI+SR or CR) all work
        for (int i = 0; i < width; i++) {
            int r = reg + i;
            int b = (int) ((value >>> (i * 8)) & 0xFFL);
            if (r >= BM_BDBAR && r < BM_BDBAR + 4) {
                int shift = (r - BM_BDBAR) * 8;
                long mask = 0xFFL << shift;
                e.bdbar = ((e.bdbar & ~mask) | ((long) b << shift)) & 0xFFFF_FFF8L;
            } else if (r == BM_LVI) {
                int newLvi = b & 0x1F;
                boolean wasHaltedAtLvi = (e.cr & CR_RPBM) != 0 && (e.sr & SR_DCH) != 0 && (e.sr & SR_CELV) != 0;
                e.lvi = newLvi;
                if (wasHaltedAtLvi && newLvi != e.civ) {
                    // Guest appended more BDL descriptors while RPBM=1 -> resume from next index!
                    e.civ = (e.civ + 1) & 0x1F;
                    e.piv = (e.civ + 1) & 0x1F;
                    e.sr &= ~(SR_DCH | SR_CELV);
                    e.descriptorLoaded = false;
                    e.lastPollNanos = nanoClock.nanoTime();
                    e.fracNanosAcc = 0L;
                    loadCurrentBdlEntryLocked(e);
                    syncChannelStreamStateLocked();
                    irqDirty = true;
                }
            } else if (r == BM_SR) {
                e.sr &= ~(b & SR_W1C_MASK);
                irqDirty = true;
            } else if (r == BM_CR) {
                if ((b & CR_RR) != 0) {
                    e.resetRegs(false);
                    syncChannelStreamStateLocked();
                    irqDirty = true;
                } else {
                    boolean wasRun = (e.cr & CR_RPBM) != 0;
                    boolean nowRun = (b & CR_RPBM) != 0;
                    e.cr = b & (CR_RPBM | CR_LVBIE | CR_FEIE | CR_IOCE);
                    if (nowRun && !wasRun) {
                        if (e.bdbar != 0L) {
                            e.sr &= ~(SR_DCH | SR_CELV);
                            e.piv = (e.civ + 1) & 0x1F;
                            e.lastPollNanos = nanoClock.nanoTime();
                            e.fracNanosAcc = 0L;
                            if (!e.descriptorLoaded || e.picb <= 0) {
                                loadCurrentBdlEntryLocked(e);
                            }
                        } else {
                            e.sr |= SR_DCH;
                        }
                        syncChannelStreamStateLocked();
                    } else if (!nowRun && wasRun) {
                        e.sr |= SR_DCH;
                        syncChannelStreamStateLocked();
                    }
                    irqDirty = true;
                }
            }
        }
        return irqDirty;
    }

    private void loadCurrentBdlEntryLocked(DmaEngine e) {
        if (e.bdbar == 0L) {
            e.sr |= SR_DCH;
            e.descriptorLoaded = false;
            syncChannelStreamStateLocked();
            return;
        }
        long entryAddr = e.bdbar + (long) (e.civ & 0x1F) * 8L;
        try {
            long bufAddr = ram.read32(entryAddr) & 0xFFFF_FFFFL;
            int ctl = ram.read32(entryAddr + 4L);
            int samples = ctl & 0xFFFF;
            e.curBufAddr = bufAddr;
            e.curBufTotalSamples = samples;
            e.curBufFlags = ctl;
            e.curSampleOffset = 0;
            e.picb = samples;
            e.piv = (e.civ + 1) & 0x1F;
            e.descriptorLoaded = true;
        } catch (TrapException ex) {
            e.sr |= SR_FIFOE | SR_DCH;
            e.descriptorLoaded = false;
            syncChannelStreamStateLocked();
        }
    }

    private int computeGlobStaLocked() {
        int sta = (globSta & ~(GLOB_STA_PIINT | GLOB_STA_POINT | GLOB_STA_MCINT)) | GLOB_STA_PCR;
        if (engines[ENGINE_PI].hasActiveIrq()) {
            sta |= GLOB_STA_PIINT;
        }
        if (engines[ENGINE_PO].hasActiveIrq()) {
            sta |= GLOB_STA_POINT;
        }
        if (engines[ENGINE_MC].hasActiveIrq()) {
            sta |= GLOB_STA_MCINT;
        }
        return sta;
    }

    private void refreshIntx() {
        boolean assertIrq;
        synchronized (this) {
            assertIrq = !closed && (engines[ENGINE_PI].hasActiveIrq() || engines[ENGINE_PO].hasActiveIrq()
                || engines[ENGINE_MC].hasActiveIrq());
        }
        setIntxAsserted(assertIrq);
    }

    private void syncChannelStreamStateLocked() {
        AudioHostChannel ch = this.channel;
        if (ch == null || ch.isClosed()) {
            return;
        }
        boolean pb = !closed && engines[ENGINE_PO].isStreamActiveForChannel();
        boolean cap = !closed
            && (engines[ENGINE_PI].isStreamActiveForChannel() || engines[ENGINE_MC].isStreamActiveForChannel());
        ch.setStreamActive(pb, cap);
    }

    // -------------------------------------------------------------------------
    // Wall-Clock Paced BDL DMA Poll
    // -------------------------------------------------------------------------

    /**
     * Advances running PCM Out, PCM In, and Mic In BDL DMA engines paced by {@link #nanoClock},
     * pushing/pulling PCM through {@link AudioHostChannel} and asserting PCI INTx on IOC/LVB.
     */
    public void poll() {
        boolean irqDirty = false;
        synchronized (this) {
            if (closed) {
                return;
            }
            long now = nanoClock.nanoTime();
            for (int i = 0; i < NUM_ENGINES; i++) {
                DmaEngine e = engines[i];
                if (!e.isRunning()) {
                    continue;
                }
                if (pollEngineLocked(e, now)) {
                    irqDirty = true;
                }
            }
        }
        if (irqDirty) {
            refreshIntx();
        }
    }

    private boolean pollEngineLocked(DmaEngine e, long now) {
        if (e.lastPollNanos == 0L) {
            e.lastPollNanos = now;
            return false;
        }
        long elapsed = now - e.lastPollNanos;
        if (elapsed <= 0L) {
            return false;
        }
        if (elapsed > MAX_POLL_ELAPSED_NANOS) {
            elapsed = MAX_POLL_ELAPSED_NANOS;
        }
        e.lastPollNanos = now;

        int rate = e.playback ? getPlaybackSampleRate() : getCaptureSampleRate();
        long scaled = elapsed * (long) rate + e.fracNanosAcc;
        int dueFrames = (int) (scaled / 1_000_000_000L);
        e.fracNanosAcc = scaled % 1_000_000_000L;
        if (dueFrames <= 0) {
            return false;
        }

        boolean irqDirty = false;
        int guard = 0;
        while (dueFrames > 0 && e.isRunning() && guard++ < BDL_ENTRIES + 4) {
            if (!e.descriptorLoaded) {
                loadCurrentBdlEntryLocked(e);
                if (!e.descriptorLoaded) {
                    irqDirty = true;
                    break;
                }
            }
            if (e.picb <= 0) {
                if (finishCurrentBdlEntryLocked(e)) {
                    irqDirty = true;
                }
                continue;
            }
            int availFramesInDesc = Math.max(1, e.picb / e.channels);
            int chunkFrames = Math.min(dueFrames, availFramesInDesc);
            int chunkSamples = Math.min(e.picb, chunkFrames * e.channels);
            if (chunkSamples <= 0) {
                break;
            }
            int actualFrames = Math.max(1, chunkSamples / e.channels);
            int actualSamples = actualFrames * e.channels;
            int actualBytes = actualSamples * 2;
            long physAddr = e.curBufAddr + (long) e.curSampleOffset * 2L;

            ensureScratch(actualSamples, actualBytes);
            AudioHostChannel ch = this.channel;
            if (e.playback) {
                try {
                    byte[] src = ram.readBytes(physAddr, actualBytes);
                    float gainL = computePlaybackGainL();
                    float gainR = computePlaybackGainR();
                    for (int f = 0; f < actualFrames; f++) {
                        int bOff = f * 4;
                        short l = (short) ((src[bOff] & 0xFF) | (src[bOff + 1] << 8));
                        short r = (short) ((src[bOff + 2] & 0xFF) | (src[bOff + 3] << 8));
                        pcmScratch[f * 2] = scaleSample(l, gainL);
                        pcmScratch[f * 2 + 1] = scaleSample(r, gainR);
                    }
                    if (ch != null && !ch.isClosed()) {
                        ch.writePlaybackFrames(pcmScratch, 0, actualFrames, rate, 2);
                    }
                    playbackFramesProcessed += actualFrames;
                } catch (TrapException ex) {
                    e.sr |= SR_FIFOE | SR_DCH;
                    syncChannelStreamStateLocked();
                    irqDirty = true;
                    break;
                }
            } else {
                if (ch != null && !ch.isClosed()) {
                    ch.readCaptureFrames(pcmScratch, 0, actualFrames, rate, e.channels);
                } else {
                    Arrays.fill(pcmScratch, 0, actualSamples, (short) 0);
                }
                float gainL = computeRecordGainL();
                float gainR = computeRecordGainR();
                if (e.channels == 2) {
                    for (int f = 0; f < actualFrames; f++) {
                        short l = scaleSample(pcmScratch[f * 2], gainL);
                        short r = scaleSample(pcmScratch[f * 2 + 1], gainR);
                        int bOff = f * 4;
                        dmaByteScratch[bOff] = (byte) (l & 0xFF);
                        dmaByteScratch[bOff + 1] = (byte) ((l >>> 8) & 0xFF);
                        dmaByteScratch[bOff + 2] = (byte) (r & 0xFF);
                        dmaByteScratch[bOff + 3] = (byte) ((r >>> 8) & 0xFF);
                    }
                } else {
                    float g = 0.5f * (gainL + gainR);
                    for (int f = 0; f < actualFrames; f++) {
                        short s = scaleSample(pcmScratch[f], g);
                        int bOff = f * 2;
                        dmaByteScratch[bOff] = (byte) (s & 0xFF);
                        dmaByteScratch[bOff + 1] = (byte) ((s >>> 8) & 0xFF);
                    }
                }
                try {
                    ram.writeBytes(physAddr, dmaByteScratch, 0, actualBytes);
                    captureFramesProcessed += actualFrames;
                } catch (TrapException ex) {
                    e.sr |= SR_FIFOE | SR_DCH;
                    syncChannelStreamStateLocked();
                    irqDirty = true;
                    break;
                }
            }

            e.curSampleOffset += actualSamples;
            e.picb = Math.max(0, e.picb - actualSamples);
            dueFrames -= actualFrames;

            if (e.picb == 0) {
                if (finishCurrentBdlEntryLocked(e)) {
                    irqDirty = true;
                }
            }
        }
        return irqDirty;
    }

    private boolean finishCurrentBdlEntryLocked(DmaEngine e) {
        boolean irqDirty = false;
        if ((e.curBufFlags & BDL_FLAG_IOC) != 0) {
            e.sr |= SR_BCIS;
            irqDirty = true;
        }
        if (e.civ == e.lvi) {
            e.sr |= SR_LVBCI | SR_CELV | SR_DCH;
            e.descriptorLoaded = false;
            irqDirty = true;
        } else {
            e.civ = (e.civ + 1) & 0x1F;
            e.piv = (e.civ + 1) & 0x1F;
            e.descriptorLoaded = false;
            loadCurrentBdlEntryLocked(e);
        }
        return irqDirty;
    }

    private float computePlaybackGainL() {
        int master = mixerRegs[MIX_MASTER_VOL >>> 1] & 0xFFFF;
        int pcm = mixerRegs[MIX_PCM_OUT_VOL >>> 1] & 0xFFFF;
        if ((master & 0x8000) != 0 || (pcm & 0x8000) != 0) {
            return 0.0f;
        }
        int attenSteps = ((master >>> 8) & 0x1F) + ((pcm >>> 8) & 0x1F);
        if (attenSteps <= 0) {
            return 1.0f;
        }
        return (float) Math.pow(10.0, (-1.5 * attenSteps) / 20.0);
    }

    private float computePlaybackGainR() {
        int master = mixerRegs[MIX_MASTER_VOL >>> 1] & 0xFFFF;
        int pcm = mixerRegs[MIX_PCM_OUT_VOL >>> 1] & 0xFFFF;
        if ((master & 0x8000) != 0 || (pcm & 0x8000) != 0) {
            return 0.0f;
        }
        int attenSteps = (master & 0x1F) + (pcm & 0x1F);
        if (attenSteps <= 0) {
            return 1.0f;
        }
        return (float) Math.pow(10.0, (-1.5 * attenSteps) / 20.0);
    }

    private float computeRecordGainL() {
        int rec = mixerRegs[MIX_RECORD_GAIN >>> 1] & 0xFFFF;
        if ((rec & 0x8000) != 0) {
            return 0.0f;
        }
        int steps = (rec >>> 8) & 0x0F;
        if (steps <= 0) {
            return 1.0f;
        }
        return (float) Math.pow(10.0, (1.5 * steps) / 20.0);
    }

    private float computeRecordGainR() {
        int rec = mixerRegs[MIX_RECORD_GAIN >>> 1] & 0xFFFF;
        if ((rec & 0x8000) != 0) {
            return 0.0f;
        }
        int steps = rec & 0x0F;
        if (steps <= 0) {
            return 1.0f;
        }
        return (float) Math.pow(10.0, (1.5 * steps) / 20.0);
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

    private static int clampRate(int r) {
        if (r < MIN_RATE) {
            return MIN_RATE;
        }
        if (r > MAX_RATE) {
            return MAX_RATE;
        }
        return r;
    }

    private static long extractSubword(int word, int byteOff, int width) {
        long shifted = (word & 0xFFFF_FFFFL) >>> (byteOff * 8);
        return shifted & allOnes(width);
    }

    private static int mergeSubword(int oldWord, int byteOff, int width, long value) {
        long mask = allOnes(width) << (byteOff * 8);
        long inserted = (value & allOnes(width)) << (byteOff * 8);
        return (int) ((oldWord & ~mask) | inserted);
    }

    // -------------------------------------------------------------------------
    // Lifecycle & Snapshots
    // -------------------------------------------------------------------------

    @Override
    public void reset() {
        super.reset();
        synchronized (this) {
            resetMixerLocked();
            for (int i = 0; i < NUM_ENGINES; i++) {
                engines[i].resetRegs(true);
            }
            globCnt = GLOB_CNT_COLD_RESET;
            globSta = GLOB_STA_PCR;
            playbackFramesProcessed = 0L;
            captureFramesProcessed = 0L;
            syncChannelStreamStateLocked();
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
        byte[] mixerBytes = new byte[mixerRegs.length * 2];
        for (int i = 0; i < mixerRegs.length; i++) {
            int v = mixerRegs[i] & 0xFFFF;
            mixerBytes[i * 2] = (byte) (v & 0xFF);
            mixerBytes[i * 2 + 1] = (byte) ((v >>> 8) & 0xFF);
        }
        nbt.setByteArray("ac97Mixer", mixerBytes);
        nbt.setInteger("ac97GlobCnt", globCnt);
        nbt.setInteger("ac97GlobSta", globSta);
        for (int i = 0; i < NUM_ENGINES; i++) {
            engines[i].save(nbt);
        }
    }

    public void loadState(NBTTagCompound nbt) {
        synchronized (this) {
            resetMixerLocked();
            if (nbt.hasKey("ac97Mixer")) {
                byte[] mixerBytes = nbt.getByteArray("ac97Mixer");
                int count = Math.min(mixerRegs.length, mixerBytes.length / 2);
                for (int i = 0; i < count; i++) {
                    int lo = mixerBytes[i * 2] & 0xFF;
                    int hi = mixerBytes[i * 2 + 1] & 0xFF;
                    mixerRegs[i] = (short) (lo | (hi << 8));
                }
                mixerRegs[MIX_POWERDOWN >>> 1] = (short) ((mixerRegs[MIX_POWERDOWN >>> 1] & 0xFF00)
                    | POWERDOWN_READY_MASK);
                mixerRegs[MIX_EXT_AUDIO_ID >>> 1] = (short) EXT_AUDIO_VRA;
                mixerRegs[MIX_VENDOR_ID1 >>> 1] = (short) CODEC_VENDOR_ID1;
                mixerRegs[MIX_VENDOR_ID2 >>> 1] = (short) CODEC_VENDOR_ID2;
            }
            globCnt = nbt.hasKey("ac97GlobCnt") ? nbt.getInteger("ac97GlobCnt") : GLOB_CNT_COLD_RESET;
            globSta = (nbt.hasKey("ac97GlobSta") ? nbt.getInteger("ac97GlobSta") : GLOB_STA_PCR) | GLOB_STA_PCR;
            for (int i = 0; i < NUM_ENGINES; i++) {
                engines[i].load(nbt);
            }
            syncChannelStreamStateLocked();
        }
        refreshIntx();
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            for (int i = 0; i < NUM_ENGINES; i++) {
                engines[i].sr |= SR_DCH;
                engines[i].cr &= ~CR_RPBM;
            }
            syncChannelStreamStateLocked();
        }
        setIntxAsserted(false);
    }
}
