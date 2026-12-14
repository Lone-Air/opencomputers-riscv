package com.ocriscv.platform;

import java.io.Closeable;
import java.util.Arrays;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Legacy ISA Sound Blaster 16 (DSP 4.05) Full-Duplex Audio Controller mapped at BOTH:
 * <ul>
 * <li>Legacy ISA I/O ports {@code 0x220..0x22F} (CPU physical {@code 0x0300_0220..0x0300_022F}
 * via {@link PciEcamHostBridge.IoWindow}), AND</li>
 * <li>Dedicated RISC-V MMIO window at {@code 0x1001_3000} (size {@code 0x1000}) with PLIC IRQ
 * {@code 21} and Device Tree node {@code sb16@10013000}.</li>
 * </ul>
 *
 * <p>
 * Implements full SB16 DSP 4.05 reset ({@code 0xAA}), version ({@code 0xE1 -> 4.05}), DSP ID
 * invert ({@code 0xE0}), speaker on/off/status ({@code 0xD1}/{@code 0xD3}/{@code 0xD8}), sample
 * rates ({@code 0x41}/{@code 0x42}/{@code 0x40}), direct 8-bit DAC ({@code 0x10}), 16-bit and
 * 8-bit single-cycle &amp; auto-init playback/capture commands ({@code 0xB0..0xCF}), halt/continue
 * /exit ({@code 0xD0}/{@code 0xD4}/{@code 0xD5}/{@code 0xD6}/{@code 0xD9}/{@code 0xDA}), CT1745
 * Mixer ({@code +0x04}/{@code +0x05}), AND RISC-V-friendly MMIO DMA/FIFO streaming registers
 * ({@code +0x100..+0x124}) feeding cleanly into {@link AudioHostChannel}.
 *
 * <p>
 * Pure server/common Java with zero Minecraft client, LWJGL, or {@code javax.sound} imports.
 */
public final class IsaSb16AudioDevice implements MmioDevice, PciEcamHostBridge.LegacyIoDevice, Closeable {

    public static final long BASE_ADDR = 0x1001_3000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 21;

    public static final int ISA_IO_BASE = 0x0220;
    public static final int ISA_IO_SIZE = 0x10;

    // Standard Sound Blaster 16 I/O offsets (0x00..0x0F)
    public static final int REG_MIXER_ADDR = 0x04;
    public static final int REG_MIXER_DATA = 0x05;
    public static final int REG_DSP_RESET = 0x06;
    public static final int REG_DSP_READ = 0x0A;
    public static final int REG_DSP_WRITE = 0x0C; // Write command/data; Read write-buffer status
    public static final int REG_DSP_READ_STATUS = 0x0E; // Read buffer status + 8-bit IRQ ack
    public static final int REG_DSP_ACK_16 = 0x0F; // 16-bit IRQ ack

    // RISC-V-friendly MMIO DMA & Direct PCM FIFO registers (+0x100..+0x124)
    public static final int MMIO_DMA_TX_ADDR_LO = 0x100;
    public static final int MMIO_DMA_TX_ADDR_HI = 0x104;
    public static final int MMIO_DMA_TX_LEN = 0x108;
    public static final int MMIO_DMA_TX_POS = 0x10C;
    public static final int MMIO_DMA_RX_ADDR_LO = 0x110;
    public static final int MMIO_DMA_RX_ADDR_HI = 0x114;
    public static final int MMIO_DMA_RX_LEN = 0x118;
    public static final int MMIO_DMA_RX_POS = 0x11C;
    public static final int MMIO_PCM_FIFO = 0x120;
    public static final int MMIO_STATUS = 0x124;

    // Mixer register indices (CT1745)
    public static final int MIX_RESET = 0x00;
    public static final int MIX_MASTER_L = 0x30;
    public static final int MIX_MASTER_R = 0x31;
    public static final int MIX_VOICE_L = 0x32;
    public static final int MIX_VOICE_R = 0x33;
    public static final int MIX_MIC = 0x3A;
    public static final int MIX_IRQ_SETUP = 0x80;
    public static final int MIX_DMA_SETUP = 0x81;
    public static final int MIX_IRQ_STATUS = 0x82;

    // DSP constants & commands
    public static final int DSP_READY_BYTE = 0xAA;
    public static final int DSP_VERSION_MAJOR = 4;
    public static final int DSP_VERSION_MINOR = 5;

    public static final int CMD_DIRECT_DAC_8 = 0x10;
    public static final int CMD_SET_TIME_CONST = 0x40;
    public static final int CMD_SET_OUTPUT_RATE = 0x41;
    public static final int CMD_SET_INPUT_RATE = 0x42;
    public static final int CMD_HALT_DMA_8 = 0xD0;
    public static final int CMD_SPEAKER_ON = 0xD1;
    public static final int CMD_SPEAKER_OFF = 0xD3;
    public static final int CMD_CONTINUE_DMA_8 = 0xD4;
    public static final int CMD_HALT_DMA_16 = 0xD5;
    public static final int CMD_CONTINUE_DMA_16 = 0xD6;
    public static final int CMD_SPEAKER_STATUS = 0xD8;
    public static final int CMD_EXIT_AUTO_16 = 0xD9;
    public static final int CMD_EXIT_AUTO_8 = 0xDA;
    public static final int CMD_DSP_ID = 0xE0;
    public static final int CMD_DSP_VERSION = 0xE1;
    public static final int CMD_FORCE_IRQ_8 = 0xF2;
    public static final int CMD_FORCE_IRQ_16 = 0xF3;

    public static final int MODE_SIGNED = 1 << 4;
    public static final int MODE_STEREO = 1 << 5;

    private static final int READ_FIFO_CAP = 32;
    private static final int MIN_RATE = 5000;
    private static final int MAX_RATE = 48000;
    private static final long MAX_POLL_ELAPSED_NANOS = 100_000_000L; // 100 ms clamp

    private static final XhciUsbPciDevice.NanoClock SYSTEM_CLOCK = new XhciUsbPciDevice.NanoClock() {

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    };

    private static final class DmaChannelState {

        boolean active;
        boolean paused;
        boolean autoInit;
        boolean is16Bit;
        boolean signedPcm;
        int channels = 1;
        int blockSamples;
        int remainingSamples;
        long dmaAddr;
        int dmaLen;
        int dmaPos;
        long lastPollNanos;
        long fracNanosAcc;

        void reset(boolean resetDmaRegs) {
            active = false;
            paused = false;
            autoInit = false;
            is16Bit = true;
            signedPcm = true;
            channels = 1;
            blockSamples = 0;
            remainingSamples = 0;
            if (resetDmaRegs) {
                dmaAddr = 0L;
                dmaLen = 0;
            }
            dmaPos = 0;
            lastPollNanos = 0L;
            fracNanosAcc = 0L;
        }

        void save(NBTTagCompound nbt, String p) {
            nbt.setBoolean(p + "act", active);
            nbt.setBoolean(p + "pau", paused);
            nbt.setBoolean(p + "auto", autoInit);
            nbt.setBoolean(p + "b16", is16Bit);
            nbt.setBoolean(p + "sgn", signedPcm);
            nbt.setInteger(p + "ch", channels);
            nbt.setInteger(p + "blk", blockSamples);
            nbt.setInteger(p + "rem", remainingSamples);
            nbt.setLong(p + "addr", dmaAddr);
            nbt.setInteger(p + "len", dmaLen);
            nbt.setInteger(p + "pos", dmaPos);
        }

        void load(NBTTagCompound nbt, String p) {
            active = nbt.getBoolean(p + "act");
            paused = nbt.getBoolean(p + "pau");
            autoInit = nbt.getBoolean(p + "auto");
            is16Bit = nbt.getBoolean(p + "b16");
            signedPcm = nbt.getBoolean(p + "sgn");
            channels = Math.max(1, Math.min(2, nbt.getInteger(p + "ch")));
            blockSamples = Math.max(0, nbt.getInteger(p + "blk"));
            remainingSamples = Math.max(0, nbt.getInteger(p + "rem"));
            dmaAddr = nbt.getLong(p + "addr");
            dmaLen = Math.max(0, nbt.getInteger(p + "len"));
            dmaPos = Math.max(0, nbt.getInteger(p + "pos"));
            lastPollNanos = 0L;
            fracNanosAcc = 0L;
        }
    }

    private final RamMemory ram;
    private final PlicDevice plic;
    private volatile AudioHostChannel channel;
    private volatile XhciUsbPciDevice.NanoClock nanoClock = SYSTEM_CLOCK;
    private volatile boolean closed;

    // Mixer (256-byte register file)
    private int mixerIndex;
    private final byte[] mixerRegs = new byte[256];

    // DSP state
    private boolean inReset;
    private boolean speakerEnabled = true;
    private int outputSampleRate = AudioHostChannel.CANONICAL_SAMPLE_RATE;
    private int inputSampleRate = AudioHostChannel.CANONICAL_SAMPLE_RATE;
    private boolean irq8Pending;
    private boolean irq16Pending;

    // DSP Read FIFO
    private final byte[] readFifo = new byte[READ_FIFO_CAP];
    private int readFifoHead;
    private int readFifoCount;
    private byte lastReadByte;

    // DSP Command parameter collector
    private int pendingCmd = -1;
    private int pendingParamNeed;
    private int pendingParamCount;
    private final int[] pendingParams = new int[4];

    // Full-duplex DMA engines (Playback TX + Capture RX)
    private final DmaChannelState txDma = new DmaChannelState();
    private final DmaChannelState rxDma = new DmaChannelState();

    // Scratch buffers
    private byte[] dmaByteScratch = new byte[4096];
    private short[] pcmScratch = new short[2048];
    private final short[] singleFrameScratch = new short[2];

    // Telemetry
    private long playbackFramesProcessed;
    private long captureFramesProcessed;

    public IsaSb16AudioDevice(RamMemory ram, PlicDevice plic, AudioHostChannel channel) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        this.plic = plic;
        this.channel = channel;
        resetMixerLocked();
    }

    public void setNanoClockForTest(XhciUsbPciDevice.NanoClock clock) {
        this.nanoClock = (clock != null) ? clock : SYSTEM_CLOCK;
    }

    public AudioHostChannel getChannel() {
        return channel;
    }

    public synchronized int getOutputSampleRate() {
        return outputSampleRate;
    }

    public synchronized int getInputSampleRate() {
        return inputSampleRate;
    }

    public synchronized boolean isSpeakerEnabled() {
        return speakerEnabled;
    }

    public synchronized boolean isIrq8Pending() {
        return irq8Pending;
    }

    public synchronized boolean isIrq16Pending() {
        return irq16Pending;
    }

    public synchronized long getPlaybackFramesProcessed() {
        return playbackFramesProcessed;
    }

    public synchronized long getCaptureFramesProcessed() {
        return captureFramesProcessed;
    }

    public synchronized boolean hasActiveStreams() {
        return !closed && ((txDma.active && !txDma.paused) || (rxDma.active && !rxDma.paused));
    }

    private void resetMixerLocked() {
        Arrays.fill(mixerRegs, (byte) 0);
        mixerRegs[MIX_MASTER_L] = (byte) 0xF8;
        mixerRegs[MIX_MASTER_R] = (byte) 0xF8;
        mixerRegs[MIX_VOICE_L] = (byte) 0xF8;
        mixerRegs[MIX_VOICE_R] = (byte) 0xF8;
        mixerRegs[MIX_MIC] = (byte) 0xF8;
        mixerRegs[MIX_IRQ_SETUP] = (byte) 0x02; // IRQ 5
        mixerRegs[MIX_DMA_SETUP] = (byte) 0x22; // 8-bit DMA 1, 16-bit DMA 5
    }

    private void resetDspLocked(boolean resetDmaAddrs) {
        speakerEnabled = true;
        outputSampleRate = AudioHostChannel.CANONICAL_SAMPLE_RATE;
        inputSampleRate = AudioHostChannel.CANONICAL_SAMPLE_RATE;
        irq8Pending = false;
        irq16Pending = false;
        readFifoHead = 0;
        readFifoCount = 0;
        pendingCmd = -1;
        pendingParamNeed = 0;
        pendingParamCount = 0;
        txDma.reset(resetDmaAddrs);
        rxDma.reset(resetDmaAddrs);
        syncChannelStreamStateLocked();
    }

    // -------------------------------------------------------------------------
    // MmioDevice (0x1001_3000) & LegacyIoDevice (0x220..0x22F)
    // -------------------------------------------------------------------------

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    @Override
    public int getIoBasePort() {
        return ISA_IO_BASE;
    }

    @Override
    public int getIoSize() {
        return ISA_IO_SIZE;
    }

    @Override
    public long readIoPort(int offset, int width) {
        return readInternal(offset, width);
    }

    @Override
    public void writeIoPort(int offset, int width, long value) {
        writeInternal(offset, width, value);
    }

    @Override
    public int read8(long offset) {
        return (int) (readInternal((int) offset, 1) & 0xFFL);
    }

    @Override
    public int read16(long offset) {
        return (int) (readInternal((int) offset, 2) & 0xFFFFL);
    }

    @Override
    public int read32(long offset) {
        return (int) readInternal((int) offset, 4);
    }

    @Override
    public long read64(long offset) {
        long lo = readInternal((int) offset, 4) & 0xFFFF_FFFFL;
        long hi = readInternal((int) offset + 4, 4) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    @Override
    public void write8(long offset, int value) {
        writeInternal((int) offset, 1, value & 0xFFL);
    }

    @Override
    public void write16(long offset, int value) {
        writeInternal((int) offset, 2, value & 0xFFFFL);
    }

    @Override
    public void write32(long offset, int value) {
        writeInternal((int) offset, 4, value & 0xFFFF_FFFFL);
    }

    @Override
    public void write64(long offset, long value) {
        writeInternal((int) offset, 4, value & 0xFFFF_FFFFL);
        writeInternal((int) offset + 4, 4, (value >>> 32) & 0xFFFF_FFFFL);
    }

    private long readInternal(int off, int width) {
        boolean irqDirty = false;
        long result = 0L;
        synchronized (this) {
            if (off >= 0 && off < ISA_IO_SIZE) {
                switch (off) {
                    case REG_MIXER_ADDR:
                        result = mixerIndex & 0xFFL;
                        break;
                    case REG_MIXER_DATA:
                        result = readMixerRegLocked(mixerIndex) & 0xFFL;
                        break;
                    case REG_DSP_READ:
                        result = popReadFifoLocked() & 0xFFL;
                        break;
                    case REG_DSP_WRITE:
                        // Bit 7 == 0 -> DSP ready to accept command/data
                        result = 0x00L;
                        break;
                    case REG_DSP_READ_STATUS:
                        if (irq8Pending) {
                            irq8Pending = false;
                            irqDirty = true;
                        }
                        result = (readFifoCount > 0) ? 0x80L : 0x00L;
                        break;
                    case REG_DSP_ACK_16:
                        if (irq16Pending) {
                            irq16Pending = false;
                            irqDirty = true;
                        }
                        result = 0xFFL;
                        break;
                    default:
                        result = 0xFFL;
                        break;
                }
            } else if (off >= MMIO_DMA_TX_ADDR_LO && off <= MMIO_STATUS) {
                switch (off) {
                    case MMIO_DMA_TX_ADDR_LO:
                        result = txDma.dmaAddr & 0xFFFF_FFFFL;
                        break;
                    case MMIO_DMA_TX_ADDR_HI:
                        result = (txDma.dmaAddr >>> 32) & 0xFFFF_FFFFL;
                        break;
                    case MMIO_DMA_TX_LEN:
                        result = txDma.dmaLen & 0xFFFF_FFFFL;
                        break;
                    case MMIO_DMA_TX_POS:
                        result = txDma.dmaPos & 0xFFFF_FFFFL;
                        break;
                    case MMIO_DMA_RX_ADDR_LO:
                        result = rxDma.dmaAddr & 0xFFFF_FFFFL;
                        break;
                    case MMIO_DMA_RX_ADDR_HI:
                        result = (rxDma.dmaAddr >>> 32) & 0xFFFF_FFFFL;
                        break;
                    case MMIO_DMA_RX_LEN:
                        result = rxDma.dmaLen & 0xFFFF_FFFFL;
                        break;
                    case MMIO_DMA_RX_POS:
                        result = rxDma.dmaPos & 0xFFFF_FFFFL;
                        break;
                    case MMIO_PCM_FIFO:
                        result = readDirectPcmFifoLocked(width);
                        break;
                    case MMIO_STATUS: {
                        int st = ((DSP_VERSION_MAJOR << 8) | DSP_VERSION_MINOR) << 16;
                        if (txDma.active && !txDma.paused) {
                            st |= 1 << 0;
                        }
                        if (rxDma.active && !rxDma.paused) {
                            st |= 1 << 1;
                        }
                        if (irq8Pending) {
                            st |= 1 << 2;
                        }
                        if (irq16Pending) {
                            st |= 1 << 3;
                        }
                        if (speakerEnabled) {
                            st |= 1 << 4;
                        }
                        result = st & 0xFFFF_FFFFL;
                        break;
                    }
                    default:
                        result = 0L;
                        break;
                }
            }
        }
        if (irqDirty) {
            updatePlicIrq();
        }
        return result;
    }

    private void writeInternal(int off, int width, long value) {
        boolean irqDirty = false;
        synchronized (this) {
            if (off >= 0 && off < ISA_IO_SIZE) {
                int b = (int) (value & 0xFFL);
                switch (off) {
                    case REG_MIXER_ADDR:
                        mixerIndex = b;
                        break;
                    case REG_MIXER_DATA:
                        writeMixerRegLocked(mixerIndex, b);
                        break;
                    case REG_DSP_RESET:
                        if ((b & 1) != 0) {
                            inReset = true;
                        } else if (inReset) {
                            inReset = false;
                            resetDspLocked(false);
                            pushReadFifoLocked(DSP_READY_BYTE);
                            irqDirty = true;
                        }
                        break;
                    case REG_DSP_WRITE:
                        irqDirty = handleDspWriteByteLocked(b);
                        break;
                    default:
                        break;
                }
            } else if (off >= MMIO_DMA_TX_ADDR_LO && off <= MMIO_STATUS) {
                switch (off) {
                    case MMIO_DMA_TX_ADDR_LO:
                        txDma.dmaAddr = (txDma.dmaAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                        txDma.dmaPos = 0;
                        break;
                    case MMIO_DMA_TX_ADDR_HI:
                        txDma.dmaAddr = (txDma.dmaAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                        break;
                    case MMIO_DMA_TX_LEN:
                        txDma.dmaLen = Math.max(0, (int) value);
                        txDma.dmaPos = 0;
                        break;
                    case MMIO_DMA_RX_ADDR_LO:
                        rxDma.dmaAddr = (rxDma.dmaAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                        rxDma.dmaPos = 0;
                        break;
                    case MMIO_DMA_RX_ADDR_HI:
                        rxDma.dmaAddr = (rxDma.dmaAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                        break;
                    case MMIO_DMA_RX_LEN:
                        rxDma.dmaLen = Math.max(0, (int) value);
                        rxDma.dmaPos = 0;
                        break;
                    case MMIO_PCM_FIFO:
                        writeDirectPcmFifoLocked(width, value);
                        break;
                    default:
                        break;
                }
            }
        }
        if (irqDirty) {
            updatePlicIrq();
        }
    }

    // -------------------------------------------------------------------------
    // Mixer & DSP 4.05 Command Engine
    // -------------------------------------------------------------------------

    private int readMixerRegLocked(int idx) {
        int reg = idx & 0xFF;
        if (reg == MIX_IRQ_STATUS) {
            int st = 0x20;
            if (irq8Pending) {
                st |= 0x01;
            }
            if (irq16Pending) {
                st |= 0x02;
            }
            return st;
        }
        return mixerRegs[reg] & 0xFF;
    }

    private void writeMixerRegLocked(int idx, int val) {
        int reg = idx & 0xFF;
        if (reg == MIX_RESET) {
            resetMixerLocked();
            return;
        }
        if (reg == MIX_IRQ_STATUS) {
            return; // Read-only
        }
        mixerRegs[reg] = (byte) val;
    }

    private void pushReadFifoLocked(int b) {
        if (readFifoCount < READ_FIFO_CAP) {
            int tail = (readFifoHead + readFifoCount) % READ_FIFO_CAP;
            readFifo[tail] = (byte) b;
            readFifoCount++;
        }
    }

    private int popReadFifoLocked() {
        if (readFifoCount <= 0) {
            return lastReadByte & 0xFF;
        }
        byte b = readFifo[readFifoHead];
        readFifoHead = (readFifoHead + 1) % READ_FIFO_CAP;
        readFifoCount--;
        lastReadByte = b;
        return b & 0xFF;
    }

    private boolean handleDspWriteByteLocked(int b) {
        if (pendingCmd >= 0) {
            pendingParams[pendingParamCount++] = b & 0xFF;
            if (pendingParamCount < pendingParamNeed) {
                return false;
            }
            int cmd = pendingCmd;
            pendingCmd = -1;
            pendingParamNeed = 0;
            pendingParamCount = 0;
            return executeDspCommandWithParamsLocked(cmd);
        }

        int cmd = b & 0xFF;
        // Commands with parameters
        if (cmd == CMD_DIRECT_DAC_8 || cmd == CMD_SET_TIME_CONST || cmd == CMD_DSP_ID) {
            pendingCmd = cmd;
            pendingParamNeed = 1;
            pendingParamCount = 0;
            return false;
        }
        if (cmd == CMD_SET_OUTPUT_RATE || cmd == CMD_SET_INPUT_RATE) {
            pendingCmd = cmd;
            pendingParamNeed = 2;
            pendingParamCount = 0;
            return false;
        }
        if (cmd >= 0xB0 && cmd <= 0xCF) {
            pendingCmd = cmd;
            pendingParamNeed = 3; // mode, lenLo, lenHi
            pendingParamCount = 0;
            return false;
        }

        // Zero-parameter commands
        switch (cmd) {
            case CMD_DSP_VERSION:
                pushReadFifoLocked(DSP_VERSION_MAJOR);
                pushReadFifoLocked(DSP_VERSION_MINOR);
                return false;
            case CMD_SPEAKER_ON:
                speakerEnabled = true;
                return false;
            case CMD_SPEAKER_OFF:
                speakerEnabled = false;
                return false;
            case CMD_SPEAKER_STATUS:
                pushReadFifoLocked(speakerEnabled ? 0xFF : 0x00);
                return false;
            case CMD_HALT_DMA_8:
                if (txDma.active && !txDma.is16Bit) {
                    txDma.paused = true;
                }
                if (rxDma.active && !rxDma.is16Bit) {
                    rxDma.paused = true;
                }
                syncChannelStreamStateLocked();
                return false;
            case CMD_CONTINUE_DMA_8:
                if (txDma.active && !txDma.is16Bit) {
                    txDma.paused = false;
                    txDma.lastPollNanos = nanoClock.nanoTime();
                }
                if (rxDma.active && !rxDma.is16Bit) {
                    rxDma.paused = false;
                    rxDma.lastPollNanos = nanoClock.nanoTime();
                }
                syncChannelStreamStateLocked();
                return false;
            case CMD_HALT_DMA_16:
                if (txDma.active && txDma.is16Bit) {
                    txDma.paused = true;
                }
                if (rxDma.active && rxDma.is16Bit) {
                    rxDma.paused = true;
                }
                syncChannelStreamStateLocked();
                return false;
            case CMD_CONTINUE_DMA_16:
                if (txDma.active && txDma.is16Bit) {
                    txDma.paused = false;
                    txDma.lastPollNanos = nanoClock.nanoTime();
                }
                if (rxDma.active && rxDma.is16Bit) {
                    rxDma.paused = false;
                    rxDma.lastPollNanos = nanoClock.nanoTime();
                }
                syncChannelStreamStateLocked();
                return false;
            case CMD_EXIT_AUTO_16:
                if (txDma.is16Bit) {
                    txDma.autoInit = false;
                }
                if (rxDma.is16Bit) {
                    rxDma.autoInit = false;
                }
                return false;
            case CMD_EXIT_AUTO_8:
                if (!txDma.is16Bit) {
                    txDma.autoInit = false;
                }
                if (!rxDma.is16Bit) {
                    rxDma.autoInit = false;
                }
                return false;
            case CMD_FORCE_IRQ_8:
                irq8Pending = true;
                return true;
            case CMD_FORCE_IRQ_16:
                irq16Pending = true;
                return true;
            default:
                return false;
        }
    }

    private boolean executeDspCommandWithParamsLocked(int cmd) {
        if (cmd == CMD_DSP_ID) {
            pushReadFifoLocked((~pendingParams[0]) & 0xFF);
            return false;
        }
        if (cmd == CMD_SET_OUTPUT_RATE) {
            int rate = (pendingParams[0] << 8) | pendingParams[1];
            outputSampleRate = clampRate(rate);
            return false;
        }
        if (cmd == CMD_SET_INPUT_RATE) {
            int rate = (pendingParams[0] << 8) | pendingParams[1];
            inputSampleRate = clampRate(rate);
            return false;
        }
        if (cmd == CMD_SET_TIME_CONST) {
            int tc = pendingParams[0] & 0xFF;
            int denom = Math.max(1, 256 - tc);
            int rate = clampRate(1_000_000 / denom);
            outputSampleRate = rate;
            inputSampleRate = rate;
            return false;
        }
        if (cmd == CMD_DIRECT_DAC_8) {
            AudioHostChannel ch = this.channel;
            if (ch != null && !ch.isClosed()) {
                short raw = (short) ((pendingParams[0] - 128) << 8);
                singleFrameScratch[0] = scaleSample(raw, speakerEnabled ? computePlaybackGainL() : 0.0f);
                singleFrameScratch[1] = scaleSample(raw, speakerEnabled ? computePlaybackGainR() : 0.0f);
                ch.setPlaybackActive(true);
                ch.writePlaybackFrames(singleFrameScratch, 0, 1, outputSampleRate, 2);
                playbackFramesProcessed++;
            }
            return false;
        }
        if (cmd >= 0xB0 && cmd <= 0xCF) {
            boolean is16 = (cmd & 0xF0) == 0xB0;
            boolean isCapture = (cmd & 0x08) != 0;
            boolean autoInit = (cmd & 0x04) != 0;
            int mode = pendingParams[0] & 0xFF;
            int lenMinus1 = (pendingParams[1] & 0xFF) | ((pendingParams[2] & 0xFF) << 8);
            int totalSamples = lenMinus1 + 1;
            int chCount = ((mode & MODE_STEREO) != 0) ? 2 : 1;
            boolean signed = (mode & MODE_SIGNED) != 0;

            DmaChannelState st = isCapture ? rxDma : txDma;
            st.is16Bit = is16;
            st.autoInit = autoInit;
            st.signedPcm = signed;
            st.channels = chCount;
            st.blockSamples = totalSamples;
            st.remainingSamples = totalSamples;
            st.paused = false;
            st.active = true;
            st.lastPollNanos = nanoClock.nanoTime();
            st.fracNanosAcc = 0L;
            syncChannelStreamStateLocked();
            return false;
        }
        return false;
    }

    private void writeDirectPcmFifoLocked(int width, long value) {
        AudioHostChannel ch = this.channel;
        if (ch == null || ch.isClosed()) {
            return;
        }
        ch.setPlaybackActive(true);
        float gainL = speakerEnabled ? computePlaybackGainL() : 0.0f;
        float gainR = speakerEnabled ? computePlaybackGainR() : 0.0f;
        if (width >= 4) {
            short l = (short) (value & 0xFFFFL);
            short r = (short) ((value >>> 16) & 0xFFFFL);
            singleFrameScratch[0] = scaleSample(l, gainL);
            singleFrameScratch[1] = scaleSample(r, gainR);
            ch.writePlaybackFrames(singleFrameScratch, 0, 1, outputSampleRate, 2);
        } else {
            short s = (width == 1) ? (short) (((value & 0xFFL) - 128) << 8) : (short) (value & 0xFFFFL);
            singleFrameScratch[0] = scaleSample(s, gainL);
            singleFrameScratch[1] = scaleSample(s, gainR);
            ch.writePlaybackFrames(singleFrameScratch, 0, 1, outputSampleRate, 2);
        }
        playbackFramesProcessed++;
    }

    private long readDirectPcmFifoLocked(int width) {
        AudioHostChannel ch = this.channel;
        if (ch == null || ch.isClosed()) {
            return 0L;
        }
        if (!ch.isCaptureActive()) {
            ch.setCaptureActive(true);
        }
        float gain = computeMicGain();
        if (width >= 4) {
            ch.readCaptureFrames(singleFrameScratch, 0, 1, inputSampleRate, 2);
            short l = scaleSample(singleFrameScratch[0], gain);
            short r = scaleSample(singleFrameScratch[1], gain);
            captureFramesProcessed++;
            return (l & 0xFFFFL) | ((r & 0xFFFFL) << 16);
        }
        ch.readCaptureFrames(singleFrameScratch, 0, 1, inputSampleRate, 1);
        short s = scaleSample(singleFrameScratch[0], gain);
        captureFramesProcessed++;
        return (width == 1) ? (((s >> 8) + 128) & 0xFFL) : (s & 0xFFFFL);
    }

    // -------------------------------------------------------------------------
    // Wall-Clock Paced SB16 DMA Poll
    // -------------------------------------------------------------------------

    /**
     * Advances active SB16 playback and capture DMA engines paced by {@link #nanoClock}, streaming
     * PCM through {@link AudioHostChannel} and asserting PLIC IRQ 21 on block completion.
     */
    public void poll() {
        boolean irqDirty = false;
        synchronized (this) {
            if (closed) {
                return;
            }
            long now = nanoClock.nanoTime();
            if (txDma.active && !txDma.paused) {
                if (pollDmaChannelLocked(txDma, true, now)) {
                    irqDirty = true;
                }
            }
            if (rxDma.active && !rxDma.paused) {
                if (pollDmaChannelLocked(rxDma, false, now)) {
                    irqDirty = true;
                }
            }
        }
        if (irqDirty) {
            updatePlicIrq();
        }
    }

    private boolean pollDmaChannelLocked(DmaChannelState st, boolean playback, long now) {
        if (st.lastPollNanos == 0L) {
            st.lastPollNanos = now;
            return false;
        }
        long elapsed = now - st.lastPollNanos;
        if (elapsed <= 0L) {
            return false;
        }
        if (elapsed > MAX_POLL_ELAPSED_NANOS) {
            elapsed = MAX_POLL_ELAPSED_NANOS;
        }
        st.lastPollNanos = now;

        int rate = playback ? outputSampleRate : inputSampleRate;
        long scaled = elapsed * (long) rate + st.fracNanosAcc;
        int dueFrames = (int) (scaled / 1_000_000_000L);
        st.fracNanosAcc = scaled % 1_000_000_000L;
        if (dueFrames <= 0) {
            return false;
        }

        boolean irqDirty = false;
        int bytesPerSample = st.is16Bit ? 2 : 1;
        int guard = 0;
        while (dueFrames > 0 && st.active && !st.paused && guard++ < 16) {
            int remFrames = Math.max(1, st.remainingSamples / st.channels);
            int chunkFrames = Math.min(dueFrames, remFrames);
            int chunkSamples = Math.min(st.remainingSamples, chunkFrames * st.channels);
            int actualFrames = Math.max(1, chunkSamples / st.channels);
            int actualSamples = actualFrames * st.channels;
            int actualBytes = actualSamples * bytesPerSample;

            ensureScratch(actualSamples, actualBytes);
            AudioHostChannel ch = this.channel;

            if (st.dmaAddr != 0L) {
                if (playback) {
                    if (!readRingBytesLocked(st, dmaByteScratch, actualBytes)) {
                        st.active = false;
                        syncChannelStreamStateLocked();
                        break;
                    }
                    float gainL = speakerEnabled ? computePlaybackGainL() : 0.0f;
                    float gainR = speakerEnabled ? computePlaybackGainR() : 0.0f;
                    decodeSb16Samples(dmaByteScratch, actualFrames, st.channels, st.is16Bit, st.signedPcm, gainL, gainR,
                        pcmScratch);
                    if (ch != null && !ch.isClosed()) {
                        ch.writePlaybackFrames(pcmScratch, 0, actualFrames, rate, st.channels);
                    }
                    playbackFramesProcessed += actualFrames;
                } else {
                    if (ch != null && !ch.isClosed()) {
                        ch.readCaptureFrames(pcmScratch, 0, actualFrames, rate, st.channels);
                    } else {
                        Arrays.fill(pcmScratch, 0, actualSamples, (short) 0);
                    }
                    float gain = computeMicGain();
                    encodeSb16Samples(pcmScratch, actualFrames, st.channels, st.is16Bit, st.signedPcm, gain,
                        dmaByteScratch);
                    if (!writeRingBytesLocked(st, dmaByteScratch, actualBytes)) {
                        st.active = false;
                        syncChannelStreamStateLocked();
                        break;
                    }
                    captureFramesProcessed += actualFrames;
                }
            }

            st.remainingSamples = Math.max(0, st.remainingSamples - actualSamples);
            dueFrames -= actualFrames;

            if (st.remainingSamples == 0) {
                if (st.is16Bit) {
                    irq16Pending = true;
                } else {
                    irq8Pending = true;
                }
                irqDirty = true;
                if (st.autoInit && st.blockSamples > 0) {
                    st.remainingSamples = st.blockSamples;
                } else {
                    st.active = false;
                    syncChannelStreamStateLocked();
                    break;
                }
            }
        }
        return irqDirty;
    }

    private boolean readRingBytesLocked(DmaChannelState st, byte[] dst, int len) {
        if (len <= 0) {
            return true;
        }
        int ringLen = st.dmaLen;
        try {
            if (ringLen <= 0) {
                long linearPos = st.dmaPos & 0xFFFF_FFFFL;
                byte[] chunk = ram.readBytes(st.dmaAddr + linearPos, len);
                System.arraycopy(chunk, 0, dst, 0, len);
                st.dmaPos = (int) (linearPos + len);
                return true;
            }
            int pos = st.dmaPos % ringLen;
            if (pos < 0) {
                pos += ringLen;
            }
            // Read at most one full cycle (<= 2 contiguous RAM slices) and tile in memory if len > ringLen,
            // guaranteeing O(1) RAM operations even against malicious 1-byte ring lengths.
            int unique = Math.min(len, ringLen);
            int firstSlice = Math.min(unique, ringLen - pos);
            byte[] firstChunk = ram.readBytes(st.dmaAddr + pos, firstSlice);
            System.arraycopy(firstChunk, 0, dst, 0, firstSlice);
            int secondSlice = unique - firstSlice;
            if (secondSlice > 0) {
                byte[] secondChunk = ram.readBytes(st.dmaAddr, secondSlice);
                System.arraycopy(secondChunk, 0, dst, firstSlice, secondSlice);
            }
            int filled = unique;
            while (filled < len) {
                int copy = Math.min(filled, len - filled);
                System.arraycopy(dst, 0, dst, filled, copy);
                filled += copy;
            }
            st.dmaPos = (int) (((long) pos + len) % ringLen);
            return true;
        } catch (TrapException ex) {
            return false;
        }
    }

    private boolean writeRingBytesLocked(DmaChannelState st, byte[] src, int len) {
        if (len <= 0) {
            return true;
        }
        int ringLen = st.dmaLen;
        try {
            if (ringLen <= 0) {
                long linearPos = st.dmaPos & 0xFFFF_FFFFL;
                ram.writeBytes(st.dmaAddr + linearPos, src, 0, len);
                st.dmaPos = (int) (linearPos + len);
                return true;
            }
            int pos = st.dmaPos % ringLen;
            if (pos < 0) {
                pos += ringLen;
            }
            // Write at most the final ringLen bytes (<= 2 contiguous RAM slices) for O(1) RAM operations.
            int inOff;
            int writeLen;
            int startPos;
            if (len > ringLen) {
                int skipped = len - ringLen;
                inOff = skipped;
                writeLen = ringLen;
                startPos = (int) (((long) pos + skipped) % ringLen);
            } else {
                inOff = 0;
                writeLen = len;
                startPos = pos;
            }
            int firstSlice = Math.min(writeLen, ringLen - startPos);
            ram.writeBytes(st.dmaAddr + startPos, src, inOff, firstSlice);
            int secondSlice = writeLen - firstSlice;
            if (secondSlice > 0) {
                ram.writeBytes(st.dmaAddr, src, inOff + firstSlice, secondSlice);
            }
            st.dmaPos = (int) (((long) pos + len) % ringLen);
            return true;
        } catch (TrapException ex) {
            return false;
        }
    }

    private static void decodeSb16Samples(byte[] src, int frames, int channels, boolean is16Bit, boolean signed,
        float gainL, float gainR, short[] dst) {
        int p = 0;
        for (int f = 0; f < frames; f++) {
            for (int c = 0; c < channels; c++) {
                short s;
                if (is16Bit) {
                    int raw = (src[p] & 0xFF) | ((src[p + 1] & 0xFF) << 8);
                    p += 2;
                    s = signed ? (short) raw : (short) (raw - 32768);
                } else {
                    int raw = src[p++] & 0xFF;
                    s = signed ? (short) (((byte) raw) << 8) : (short) ((raw - 128) << 8);
                }
                float g = (c == 0) ? gainL : gainR;
                dst[f * channels + c] = scaleSample(s, g);
            }
        }
    }

    private static void encodeSb16Samples(short[] src, int frames, int channels, boolean is16Bit, boolean signed,
        float gain, byte[] dst) {
        int p = 0;
        for (int f = 0; f < frames; f++) {
            for (int c = 0; c < channels; c++) {
                short s = scaleSample(src[f * channels + c], gain);
                if (is16Bit) {
                    int out = signed ? (s & 0xFFFF) : ((s + 32768) & 0xFFFF);
                    dst[p++] = (byte) (out & 0xFF);
                    dst[p++] = (byte) ((out >>> 8) & 0xFF);
                } else {
                    int out = signed ? ((s >> 8) & 0xFF) : (((s >> 8) + 128) & 0xFF);
                    dst[p++] = (byte) out;
                }
            }
        }
    }

    private float computePlaybackGainL() {
        float master = ((mixerRegs[MIX_MASTER_L] & 0xF8) >>> 3) / 31.0f;
        float voice = ((mixerRegs[MIX_VOICE_L] & 0xF8) >>> 3) / 31.0f;
        return master * voice;
    }

    private float computePlaybackGainR() {
        float master = ((mixerRegs[MIX_MASTER_R] & 0xF8) >>> 3) / 31.0f;
        float voice = ((mixerRegs[MIX_VOICE_R] & 0xF8) >>> 3) / 31.0f;
        return master * voice;
    }

    private float computeMicGain() {
        return ((mixerRegs[MIX_MIC] & 0xF8) >>> 3) / 31.0f;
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

    private void syncChannelStreamStateLocked() {
        AudioHostChannel ch = this.channel;
        if (ch == null || ch.isClosed()) {
            return;
        }
        boolean pb = !closed && txDma.active && !txDma.paused;
        boolean cap = !closed && rxDma.active && !rxDma.paused;
        ch.setStreamActive(pb, cap);
    }

    private void updatePlicIrq() {
        if (plic == null) {
            return;
        }
        boolean level;
        synchronized (this) {
            level = !closed && (irq8Pending || irq16Pending);
        }
        plic.setIrqLevel(IRQ_NUM, level);
    }

    // -------------------------------------------------------------------------
    // Lifecycle & Snapshots
    // -------------------------------------------------------------------------

    @Override
    public void reset() {
        synchronized (this) {
            inReset = false;
            mixerIndex = 0;
            resetMixerLocked();
            resetDspLocked(true);
            playbackFramesProcessed = 0L;
            captureFramesProcessed = 0L;
        }
        updatePlicIrq();
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger("sb16MixIdx", mixerIndex);
        nbt.setByteArray("sb16Mixer", Arrays.copyOf(mixerRegs, mixerRegs.length));
        nbt.setBoolean("sb16InReset", inReset);
        nbt.setBoolean("sb16SpkOn", speakerEnabled);
        nbt.setInteger("sb16OutRate", outputSampleRate);
        nbt.setInteger("sb16InRate", inputSampleRate);
        nbt.setBoolean("sb16Irq8", irq8Pending);
        nbt.setBoolean("sb16Irq16", irq16Pending);
        byte[] fifoSnap = new byte[readFifoCount];
        for (int i = 0; i < readFifoCount; i++) {
            fifoSnap[i] = readFifo[(readFifoHead + i) % READ_FIFO_CAP];
        }
        nbt.setByteArray("sb16Fifo", fifoSnap);
        txDma.save(nbt, "sb16Tx_");
        rxDma.save(nbt, "sb16Rx_");
    }

    @Override
    public void load(NBTTagCompound nbt) {
        synchronized (this) {
            resetMixerLocked();
            mixerIndex = nbt.getInteger("sb16MixIdx") & 0xFF;
            if (nbt.hasKey("sb16Mixer")) {
                byte[] saved = nbt.getByteArray("sb16Mixer");
                System.arraycopy(saved, 0, mixerRegs, 0, Math.min(saved.length, mixerRegs.length));
            }
            inReset = nbt.getBoolean("sb16InReset");
            speakerEnabled = !nbt.hasKey("sb16SpkOn") || nbt.getBoolean("sb16SpkOn");
            outputSampleRate = nbt.hasKey("sb16OutRate") ? clampRate(nbt.getInteger("sb16OutRate"))
                : AudioHostChannel.CANONICAL_SAMPLE_RATE;
            inputSampleRate = nbt.hasKey("sb16InRate") ? clampRate(nbt.getInteger("sb16InRate"))
                : AudioHostChannel.CANONICAL_SAMPLE_RATE;
            irq8Pending = nbt.getBoolean("sb16Irq8");
            irq16Pending = nbt.getBoolean("sb16Irq16");
            readFifoHead = 0;
            readFifoCount = 0;
            if (nbt.hasKey("sb16Fifo")) {
                byte[] fifoSnap = nbt.getByteArray("sb16Fifo");
                for (int i = 0; i < Math.min(fifoSnap.length, READ_FIFO_CAP); i++) {
                    pushReadFifoLocked(fifoSnap[i] & 0xFF);
                }
            }
            pendingCmd = -1;
            pendingParamNeed = 0;
            pendingParamCount = 0;
            txDma.load(nbt, "sb16Tx_");
            rxDma.load(nbt, "sb16Rx_");
            syncChannelStreamStateLocked();
        }
        updatePlicIrq();
    }

    @Override
    public void close() {
        synchronized (this) {
            closed = true;
            txDma.active = false;
            rxDma.active = false;
            irq8Pending = false;
            irq16Pending = false;
            syncChannelStreamStateLocked();
        }
        updatePlicIrq();
    }
}
