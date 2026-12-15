package com.ocriscv.platform;

import java.io.Closeable;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Modern VirtIO-MMIO v2 Sound Device ({@code virtio-snd}, VirtIO 1.2 §5.14, Device ID {@code 25}
 * = {@code 0x19}) mapped at {@code 0x1001_2000} (size {@code 0x1000}) with PLIC IRQ {@code 20}.
 *
 * <p>
 * Exposed exclusively in non-PCI direct-boot / built-in UEFI Linux mode when a Sound Card
 * ({@code ocriscv:card_sound}) is installed (never duplicated alongside UAC 1.0 USB Audio in EDK II
 * PCIe mode). Shares {@link AudioHostChannel} with 4 virtqueues ({@code controlq}, {@code eventq},
 * {@code txq}, {@code rxq}) for full-duplex 48 kHz / 44.1 kHz S16_LE PCM playback and capture.
 *
 * <p>
 * Pure server/common Java with zero Minecraft client, LWJGL, or {@code javax.sound} imports.
 */
public final class VirtioSoundDevice implements MmioDevice, Closeable {

    public static final long BASE_ADDR = 0x1001_2000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 20;

    public static final int MAGIC_VALUE = 0x7472_6976; // "virt"
    public static final int VERSION_MODERN = 2;
    public static final int DEVICE_ID_SOUND = 0x19; // 25
    public static final int VENDOR_ID_QEMU = 0x554D_4551; // "QEMU"

    public static final int QUEUE_CONTROL = 0;
    public static final int QUEUE_EVENT = 1;
    public static final int QUEUE_TX = 2;
    public static final int QUEUE_RX = 3;
    public static final int NUM_QUEUES = 4;
    public static final int QUEUE_NUM_MAX = 256;

    // VirtIO-MMIO v2 register offsets
    public static final long REG_MAGIC_VALUE = 0x000L;
    public static final long REG_VERSION = 0x004L;
    public static final long REG_DEVICE_ID = 0x008L;
    public static final long REG_VENDOR_ID = 0x00CL;
    public static final long REG_DEVICE_FEATURES = 0x010L;
    public static final long REG_DEVICE_FEATURES_SEL = 0x014L;
    public static final long REG_DRIVER_FEATURES = 0x020L;
    public static final long REG_DRIVER_FEATURES_SEL = 0x024L;
    public static final long REG_QUEUE_SEL = 0x030L;
    public static final long REG_QUEUE_NUM_MAX = 0x034L;
    public static final long REG_QUEUE_NUM = 0x038L;
    public static final long REG_QUEUE_READY = 0x044L;
    public static final long REG_QUEUE_NOTIFY = 0x050L;
    public static final long REG_INTERRUPT_STATUS = 0x060L;
    public static final long REG_INTERRUPT_ACK = 0x064L;
    public static final long REG_STATUS = 0x070L;
    public static final long REG_QUEUE_DESC_LOW = 0x080L;
    public static final long REG_QUEUE_DESC_HIGH = 0x084L;
    public static final long REG_QUEUE_DRIVER_LOW = 0x090L;
    public static final long REG_QUEUE_DRIVER_HIGH = 0x094L;
    public static final long REG_QUEUE_DEVICE_LOW = 0x0A0L;
    public static final long REG_QUEUE_DEVICE_HIGH = 0x0A4L;
    public static final long REG_CONFIG_GENERATION = 0x0FCL;
    public static final long REG_CONFIG_BASE = 0x100L;

    public static final long VIRTIO_F_VERSION_1 = 1L << 32;
    public static final long VIRTIO_SND_F_CTLS = 1L << 0;

    public static final int VRING_DESC_F_NEXT = 1;
    public static final int VRING_DESC_F_WRITE = 2;

    // VirtIO-Sound streams
    public static final int STREAM_PLAYBACK = 0;
    public static final int STREAM_CAPTURE = 1;
    public static final int NUM_STREAMS = 2;

    // VirtIO-Sound ALSA mixer controls (VirtIO 1.2 §5.14.6.9)
    public static final int CTL_MASTER_PLAYBACK_VOLUME = 0;
    public static final int CTL_MASTER_PLAYBACK_SWITCH = 1;
    public static final int CTL_CAPTURE_VOLUME = 2;
    public static final int CTL_CAPTURE_SWITCH = 3;
    public static final int NUM_CONTROLS = 4;

    public static final int CTL_VOL_MIN = 0;
    public static final int CTL_VOL_MAX = 100;
    public static final int CTL_VOL_STEP = 1;

    // VirtIO-Sound directions
    public static final int VIRTIO_SND_D_OUTPUT = 0;
    public static final int VIRTIO_SND_D_INPUT = 1;

    // VirtIO-Sound control request codes (include/uapi/linux/virtio_snd.h)
    public static final int VIRTIO_SND_R_JACK_INFO = 0x0001;
    public static final int VIRTIO_SND_R_JACK_REMAP = 0x0002;
    public static final int VIRTIO_SND_R_PCM_INFO = 0x0100;
    public static final int VIRTIO_SND_R_PCM_SET_PARAMS = 0x0101;
    public static final int VIRTIO_SND_R_PCM_PREPARE = 0x0102;
    public static final int VIRTIO_SND_R_PCM_RELEASE = 0x0103;
    public static final int VIRTIO_SND_R_PCM_START = 0x0104;
    public static final int VIRTIO_SND_R_PCM_STOP = 0x0105;
    public static final int VIRTIO_SND_R_CHMAP_INFO = 0x0200;
    public static final int VIRTIO_SND_R_CTL_INFO = 0x0300;
    public static final int VIRTIO_SND_R_CTL_ENUM_ITEMS = 0x0301;
    public static final int VIRTIO_SND_R_CTL_READ = 0x0302;
    public static final int VIRTIO_SND_R_CTL_WRITE = 0x0303;

    // VirtIO-Sound control roles, types, and access bit masks (uapi/linux/virtio_snd.h)
    public static final int VIRTIO_SND_CTL_ROLE_UNDEFINED = 0;
    public static final int VIRTIO_SND_CTL_ROLE_VOLUME = 1;
    public static final int VIRTIO_SND_CTL_ROLE_MUTE = 2;
    public static final int VIRTIO_SND_CTL_ROLE_GAIN = 3;

    public static final int VIRTIO_SND_CTL_TYPE_BOOLEAN = 0;
    public static final int VIRTIO_SND_CTL_TYPE_INTEGER = 1;

    public static final int VIRTIO_SND_CTL_ACCESS_READ = 1 << 0;
    public static final int VIRTIO_SND_CTL_ACCESS_WRITE = 1 << 1;

    // VirtIO-Sound response status codes
    public static final int VIRTIO_SND_S_OK = 0x8000;
    public static final int VIRTIO_SND_S_BAD_MSG = 0x8001;
    public static final int VIRTIO_SND_S_NOT_SUPP = 0x8002;
    public static final int VIRTIO_SND_S_IO_ERR = 0x8003;

    // VirtIO-Sound PCM format & rate indices (VirtIO 1.2 §5.14.6.6)
    public static final int VIRTIO_SND_PCM_FMT_S16 = 5;
    public static final int VIRTIO_SND_PCM_RATE_44100 = 6;
    public static final int VIRTIO_SND_PCM_RATE_48000 = 7;

    public static final long SUPPORTED_FORMATS_MASK = 1L << VIRTIO_SND_PCM_FMT_S16;
    public static final long SUPPORTED_RATES_MASK = (1L << VIRTIO_SND_PCM_RATE_44100)
        | (1L << VIRTIO_SND_PCM_RATE_48000);

    public static final int PCM_INFO_STRUCT_SIZE = 32;
    public static final int PCM_STATUS_STRUCT_SIZE = 8;
    public static final int CTL_INFO_STRUCT_SIZE_PACKED = 92;
    public static final int CTL_INFO_STRUCT_SIZE = 96;
    public static final int CTL_VALUE_STRUCT_SIZE = 512;

    public static final int STATE_IDLE = 0;
    public static final int STATE_PARAMS_SET = 1;
    public static final int STATE_PREPARED = 2;
    public static final int STATE_RUNNING = 3;

    private static final int MAX_XFER_BYTES = 256 * 1024;
    private static final int MAX_PENDING_XFERS = 64;
    private static final long MAX_PACE_LAG_NANOS = 100_000_000L;

    private static final XhciUsbPciDevice.NanoClock SYSTEM_CLOCK = new XhciUsbPciDevice.NanoClock() {

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    };

    private static final class Descriptor {

        final long addr;
        final int len;
        final int flags;

        Descriptor(long addr, int len, int flags) {
            this.addr = addr;
            this.len = len;
            this.flags = flags;
        }
    }

    private static final class VirtQueue {

        int num;
        boolean ready;
        long descAddr;
        long availAddr;
        long usedAddr;
        int lastAvailIdx;
        int lastUsedIdx;

        void reset() {
            num = 0;
            ready = false;
            descAddr = 0L;
            availAddr = 0L;
            usedAddr = 0L;
            lastAvailIdx = 0;
            lastUsedIdx = 0;
        }

        void save(NBTTagCompound nbt, int index, int rewindAvailCount) {
            String p = "vsndQ" + index + "_";
            nbt.setInteger(p + "num", num);
            nbt.setBoolean(p + "ready", ready);
            nbt.setLong(p + "desc", descAddr);
            nbt.setLong(p + "avail", availAddr);
            nbt.setLong(p + "used", usedAddr);
            int savedLastAvail = (lastAvailIdx - Math.max(0, rewindAvailCount)) & 0xFFFF;
            nbt.setInteger(p + "lastAvail", savedLastAvail);
            nbt.setInteger(p + "lastUsed", lastUsedIdx);
        }

        void load(NBTTagCompound nbt, int index) {
            String p = "vsndQ" + index + "_";
            num = Math.min(nbt.getInteger(p + "num") & 0xFFFF, QUEUE_NUM_MAX);
            ready = nbt.getBoolean(p + "ready");
            descAddr = nbt.getLong(p + "desc");
            availAddr = nbt.getLong(p + "avail");
            usedAddr = nbt.getLong(p + "used");
            lastAvailIdx = nbt.getInteger(p + "lastAvail") & 0xFFFF;
            lastUsedIdx = nbt.getInteger(p + "lastUsed") & 0xFFFF;
        }
    }

    private static final class StreamState {

        int state = STATE_IDLE;
        int channels = 2;
        int sampleRate = AudioHostChannel.CANONICAL_SAMPLE_RATE;
        int bufferBytes;
        int periodBytes;
        long nextDueNanos;

        void reset(int defaultChannels) {
            state = STATE_IDLE;
            channels = defaultChannels;
            sampleRate = AudioHostChannel.CANONICAL_SAMPLE_RATE;
            bufferBytes = 0;
            periodBytes = 0;
            nextDueNanos = 0L;
        }

        void save(NBTTagCompound nbt, int idx) {
            String p = "vsndS" + idx + "_";
            nbt.setInteger(p + "state", state);
            nbt.setInteger(p + "ch", channels);
            nbt.setInteger(p + "rate", sampleRate);
            nbt.setInteger(p + "buf", bufferBytes);
            nbt.setInteger(p + "per", periodBytes);
        }

        void load(NBTTagCompound nbt, int idx, int defaultChannels) {
            String p = "vsndS" + idx + "_";
            state = nbt.getInteger(p + "state");
            if (state < STATE_IDLE || state > STATE_RUNNING) {
                state = STATE_IDLE;
            }
            int ch = nbt.getInteger(p + "ch");
            channels = (ch == 1 || ch == 2) ? ch : defaultChannels;
            int r = nbt.getInteger(p + "rate");
            sampleRate = (r == 44100) ? 44100 : AudioHostChannel.CANONICAL_SAMPLE_RATE;
            bufferBytes = Math.max(0, nbt.getInteger(p + "buf"));
            periodBytes = Math.max(0, nbt.getInteger(p + "per"));
            nextDueNanos = 0L;
        }
    }

    private static final class PendingXfer {

        final int headIdx;
        final List<Descriptor> writeDescs;
        final int totalWriteBytes;
        final int pcmByteLen;
        final byte[] txPcmData; // non-null for TX, null for RX

        PendingXfer(int headIdx, List<Descriptor> writeDescs, int totalWriteBytes, int pcmByteLen, byte[] txPcmData) {
            this.headIdx = headIdx;
            this.writeDescs = writeDescs;
            this.totalWriteBytes = totalWriteBytes;
            this.pcmByteLen = pcmByteLen;
            this.txPcmData = txPcmData;
        }
    }

    private final RamMemory ram;
    private final PlicDevice plic;
    private final VirtQueue[] queues = new VirtQueue[NUM_QUEUES];
    private final StreamState[] streams = new StreamState[NUM_STREAMS];
    private final Deque<PendingXfer> pendingTx = new ArrayDeque<PendingXfer>();
    private final Deque<PendingXfer> pendingRx = new ArrayDeque<PendingXfer>();

    private volatile AudioHostChannel channel;
    private volatile XhciUsbPciDevice.NanoClock nanoClock = SYSTEM_CLOCK;

    private int status;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int interruptStatus;
    private int configGeneration;
    private boolean closed;

    // VirtIO-Sound ALSA mixer controls (default unmuted at 100%)
    private int playbackVolLeft = CTL_VOL_MAX;
    private int playbackVolRight = CTL_VOL_MAX;
    private boolean playbackSwitch = true;
    private int captureVol = CTL_VOL_MAX;
    private boolean captureSwitch = true;

    // Telemetry
    private long controlRequests;
    private long txTransfersCompleted;
    private long rxTransfersCompleted;

    public VirtioSoundDevice(RamMemory ram, PlicDevice plic, AudioHostChannel channel) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        this.plic = plic;
        this.channel = channel;
        for (int i = 0; i < NUM_QUEUES; i++) {
            this.queues[i] = new VirtQueue();
        }
        this.streams[STREAM_PLAYBACK] = new StreamState();
        this.streams[STREAM_PLAYBACK].reset(2);
        this.streams[STREAM_CAPTURE] = new StreamState();
        this.streams[STREAM_CAPTURE].reset(1);
    }

    public void setNanoClockForTest(XhciUsbPciDevice.NanoClock clock) {
        synchronized (this) {
            this.nanoClock = (clock != null) ? clock : SYSTEM_CLOCK;
            this.streams[STREAM_PLAYBACK].nextDueNanos = 0L;
            this.streams[STREAM_CAPTURE].nextDueNanos = 0L;
        }
    }

    public AudioHostChannel getChannel() {
        return channel;
    }

    public synchronized void setChannel(AudioHostChannel channel) {
        this.channel = channel;
        syncChannelStreamStateLocked();
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public int getIrqNumber() {
        return IRQ_NUM;
    }

    public synchronized int getStreamState(int streamId) {
        if (streamId < 0 || streamId >= NUM_STREAMS) {
            return STATE_IDLE;
        }
        return streams[streamId].state;
    }

    public synchronized boolean isAnyStreamRunning() {
        return streams[STREAM_PLAYBACK].state == STATE_RUNNING || streams[STREAM_CAPTURE].state == STATE_RUNNING;
    }

    public synchronized boolean hasPendingTransfers() {
        return !pendingTx.isEmpty() || !pendingRx.isEmpty();
    }

    public synchronized int getPlaybackVolumeLeft() {
        return playbackVolLeft;
    }

    public synchronized int getPlaybackVolumeRight() {
        return playbackVolRight;
    }

    public synchronized boolean isPlaybackSwitchOn() {
        return playbackSwitch;
    }

    public synchronized int getCaptureVolume() {
        return captureVol;
    }

    public synchronized boolean isCaptureSwitchOn() {
        return captureSwitch;
    }

    public synchronized long getControlRequests() {
        return controlRequests;
    }

    public synchronized long getTxTransfersCompleted() {
        return txTransfersCompleted;
    }

    public synchronized long getRxTransfersCompleted() {
        return rxTransfersCompleted;
    }

    public synchronized void reset() {
        status = 0;
        deviceFeaturesSel = 0;
        driverFeatures = 0L;
        driverFeaturesSel = 0;
        queueSel = 0;
        interruptStatus = 0;
        playbackVolLeft = CTL_VOL_MAX;
        playbackVolRight = CTL_VOL_MAX;
        playbackSwitch = true;
        captureVol = CTL_VOL_MAX;
        captureSwitch = true;
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].reset();
        }
        streams[STREAM_PLAYBACK].reset(2);
        streams[STREAM_CAPTURE].reset(1);
        pendingTx.clear();
        pendingRx.clear();
        syncChannelStreamStateLocked();
        updateIrqLocked();
    }

    @Override
    public synchronized void close() {
        closed = true;
        streams[STREAM_PLAYBACK].state = STATE_IDLE;
        streams[STREAM_PLAYBACK].nextDueNanos = 0L;
        streams[STREAM_CAPTURE].state = STATE_IDLE;
        streams[STREAM_CAPTURE].nextDueNanos = 0L;
        pendingTx.clear();
        pendingRx.clear();
        syncChannelStreamStateLocked();
        interruptStatus = 0;
        updateIrqLocked();
    }

    /**
     * Polls clock-paced TX/RX transfers on the vCPU hart 0 thread (strictly race-free with native
     * guest RAM).
     */
    public synchronized boolean poll() {
        if (closed) {
            return false;
        }
        // Re-ingest any descriptors remaining in avail rings (e.g. after snapshot restore or MAX_PENDING_XFERS cap).
        if (queues[QUEUE_TX].ready && pendingTx.size() < MAX_PENDING_XFERS
            && (streams[STREAM_PLAYBACK].state == STATE_RUNNING || streams[STREAM_PLAYBACK].state == STATE_PREPARED)) {
            ingestTxQueueLocked();
        }
        if (queues[QUEUE_RX].ready && pendingRx.size() < MAX_PENDING_XFERS
            && (streams[STREAM_CAPTURE].state == STATE_RUNNING || streams[STREAM_CAPTURE].state == STATE_PREPARED)) {
            ingestRxQueueLocked();
        }
        boolean completedAny = false;
        long nowNanos = nanoClock.nanoTime();
        if (drainDueTxLocked(nowNanos)) {
            completedAny = true;
        }
        if (drainDueRxLocked(nowNanos)) {
            completedAny = true;
        }
        if (completedAny) {
            interruptStatus |= 1;
            updateIrqLocked();
        }
        return completedAny;
    }

    // -------------------------------------------------------------------------
    // MMIO Register Read / Write
    // -------------------------------------------------------------------------

    @Override
    public synchronized int read8(long offset) {
        return (int) (readInternal(offset, 1) & 0xFFL);
    }

    @Override
    public synchronized int read16(long offset) {
        return (int) (readInternal(offset, 2) & 0xFFFFL);
    }

    @Override
    public synchronized int read32(long offset) {
        return (int) readInternal(offset, 4);
    }

    @Override
    public synchronized long read64(long offset) {
        long lo = readInternal(offset, 4) & 0xFFFF_FFFFL;
        long hi = readInternal(offset + 4L, 4) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    @Override
    public synchronized void write8(long offset, int value) {
        writeInternal(offset, 1, value & 0xFFL);
    }

    @Override
    public synchronized void write16(long offset, int value) {
        writeInternal(offset, 2, value & 0xFFFFL);
    }

    @Override
    public synchronized void write32(long offset, int value) {
        writeInternal(offset, 4, value & 0xFFFF_FFFFL);
    }

    @Override
    public synchronized void write64(long offset, long value) {
        writeInternal(offset, 4, value & 0xFFFF_FFFFL);
        writeInternal(offset + 4L, 4, (value >>> 32) & 0xFFFF_FFFFL);
    }

    private long readInternal(long offset, int width) {
        if (offset < 0L || offset + width > SIZE) {
            return 0L;
        }
        if (offset >= REG_CONFIG_BASE) {
            return readConfigBytesLocked((int) (offset - REG_CONFIG_BASE), width);
        }
        if (width == 4 && (offset & 3L) == 0L) {
            return readReg32Locked(offset) & 0xFFFF_FFFFL;
        }
        long res = 0L;
        for (int i = 0; i < width; i++) {
            long addr = offset + i;
            int dw = readReg32Locked(addr & ~3L);
            int b = (dw >>> ((int) (addr & 3L) * 8)) & 0xFF;
            res |= ((long) b) << (i * 8);
        }
        return res;
    }

    private void writeInternal(long offset, int width, long value) {
        if (offset < 0L || offset + width > SIZE || offset >= REG_CONFIG_BASE) {
            return;
        }
        int val = (int) value;
        if (offset == REG_DEVICE_FEATURES_SEL) {
            deviceFeaturesSel = val;
        } else if (offset == REG_DRIVER_FEATURES) {
            if (driverFeaturesSel == 0) {
                driverFeatures = (driverFeatures & 0xFFFF_FFFF_0000_0000L) | (val & 0xFFFF_FFFFL);
            } else if (driverFeaturesSel == 1) {
                driverFeatures = (driverFeatures & 0x0000_0000_FFFF_FFFFL) | ((val & 0xFFFF_FFFFL) << 32);
            }
        } else if (offset == REG_DRIVER_FEATURES_SEL) {
            driverFeaturesSel = val;
        } else if (offset == REG_QUEUE_SEL) {
            queueSel = val;
        } else if (offset == REG_QUEUE_NUM) {
            VirtQueue q = selectedQueueLocked();
            if (q != null) {
                q.num = Math.min(val & 0xFFFF, QUEUE_NUM_MAX);
            }
        } else if (offset == REG_QUEUE_READY) {
            VirtQueue q = selectedQueueLocked();
            if (q != null) {
                q.ready = (val != 0);
            }
        } else if (offset == REG_QUEUE_NOTIFY) {
            int qIdx = val & 0xFFFF;
            if (qIdx == QUEUE_CONTROL) {
                processControlQueueLocked();
            } else if (qIdx == QUEUE_TX) {
                ingestTxQueueLocked();
                poll();
            } else if (qIdx == QUEUE_RX) {
                ingestRxQueueLocked();
                poll();
            }
        } else if (offset == REG_INTERRUPT_ACK) {
            interruptStatus &= ~val;
            updateIrqLocked();
        } else if (offset == REG_STATUS) {
            if (val == 0) {
                reset();
            } else {
                status = val;
            }
        } else if (offset == REG_QUEUE_DESC_LOW) {
            VirtQueue q = selectedQueueLocked();
            if (q != null) {
                q.descAddr = (q.descAddr & 0xFFFF_FFFF_0000_0000L) | (val & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DESC_HIGH) {
            VirtQueue q = selectedQueueLocked();
            if (q != null) {
                q.descAddr = (q.descAddr & 0x0000_0000_FFFF_FFFFL) | ((val & 0xFFFF_FFFFL) << 32);
            }
        } else if (offset == REG_QUEUE_DRIVER_LOW) {
            VirtQueue q = selectedQueueLocked();
            if (q != null) {
                q.availAddr = (q.availAddr & 0xFFFF_FFFF_0000_0000L) | (val & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DRIVER_HIGH) {
            VirtQueue q = selectedQueueLocked();
            if (q != null) {
                q.availAddr = (q.availAddr & 0x0000_0000_FFFF_FFFFL) | ((val & 0xFFFF_FFFFL) << 32);
            }
        } else if (offset == REG_QUEUE_DEVICE_LOW) {
            VirtQueue q = selectedQueueLocked();
            if (q != null) {
                q.usedAddr = (q.usedAddr & 0xFFFF_FFFF_0000_0000L) | (val & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DEVICE_HIGH) {
            VirtQueue q = selectedQueueLocked();
            if (q != null) {
                q.usedAddr = (q.usedAddr & 0x0000_0000_FFFF_FFFFL) | ((val & 0xFFFF_FFFFL) << 32);
            }
        }
    }

    private int readReg32Locked(long offset) {
        if (offset == REG_MAGIC_VALUE) {
            return MAGIC_VALUE;
        }
        if (offset == REG_VERSION) {
            return VERSION_MODERN;
        }
        if (offset == REG_DEVICE_ID) {
            return DEVICE_ID_SOUND;
        }
        if (offset == REG_VENDOR_ID) {
            return VENDOR_ID_QEMU;
        }
        if (offset == REG_DEVICE_FEATURES) {
            long features = VIRTIO_F_VERSION_1 | VIRTIO_SND_F_CTLS;
            if (deviceFeaturesSel == 0) {
                return (int) features;
            }
            if (deviceFeaturesSel == 1) {
                return (int) (features >>> 32);
            }
            return 0;
        }
        if (offset == REG_QUEUE_NUM_MAX) {
            return (queueSel >= 0 && queueSel < NUM_QUEUES) ? QUEUE_NUM_MAX : 0;
        }
        if (offset == REG_QUEUE_READY) {
            VirtQueue q = selectedQueueLocked();
            return (q != null && q.ready) ? 1 : 0;
        }
        if (offset == REG_INTERRUPT_STATUS) {
            return interruptStatus;
        }
        if (offset == REG_STATUS) {
            return status;
        }
        if (offset == REG_CONFIG_GENERATION) {
            return configGeneration;
        }
        return 0;
    }

    /**
     * {@code struct virtio_snd_config} (16 bytes): {@code le32 jacks (0), le32 streams (2),
     * le32 chmaps (0), le32 controls (4)}.
     */
    private long readConfigBytesLocked(int rel, int width) {
        byte[] cfg = new byte[16];
        putLe32(cfg, 0, 0); // jacks = 0
        putLe32(cfg, 4, NUM_STREAMS); // streams = 2
        putLe32(cfg, 8, 0); // chmaps = 0
        putLe32(cfg, 12, NUM_CONTROLS); // controls = 4 (VIRTIO_SND_F_CTLS)
        long res = 0L;
        for (int i = 0; i < width; i++) {
            int idx = rel + i;
            int b = (idx >= 0 && idx < cfg.length) ? (cfg[idx] & 0xFF) : 0;
            res |= ((long) b) << (i * 8);
        }
        return res;
    }

    private VirtQueue selectedQueueLocked() {
        return (queueSel >= 0 && queueSel < NUM_QUEUES) ? queues[queueSel] : null;
    }

    // -------------------------------------------------------------------------
    // Control Queue (Queue 0)
    // -------------------------------------------------------------------------

    private void processControlQueueLocked() {
        VirtQueue q = queues[QUEUE_CONTROL];
        if (!q.ready || q.num <= 0) {
            return;
        }
        boolean usedAny = false;
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            int guard = 0;
            while (q.lastAvailIdx != availIdx && guard++ < QUEUE_NUM_MAX) {
                int ringSlot = q.lastAvailIdx % q.num;
                int headIdx = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> readDescs = new ArrayList<Descriptor>();
                List<Descriptor> writeDescs = new ArrayList<Descriptor>();
                collectChainLocked(q, headIdx, readDescs, writeDescs);

                byte[] reqBytes = readDescriptorsLocked(readDescs, 4096);
                byte[] respBytes = handleControlCommandLocked(reqBytes);
                int written = writeDescriptorsLocked(writeDescs, respBytes, 0, respBytes.length);
                pushUsedLocked(q, headIdx, written);
                controlRequests++;
                usedAny = true;
            }
        } catch (TrapException ignored) {}
        if (usedAny) {
            interruptStatus |= 1;
            updateIrqLocked();
        }
    }

    private byte[] handleControlCommandLocked(byte[] req) {
        if (req == null || req.length < 4) {
            return le32Bytes(VIRTIO_SND_S_BAD_MSG);
        }
        int code = getLe32(req, 0);
        switch (code) {
            case VIRTIO_SND_R_PCM_INFO: {
                if (req.length < 16) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                int startId = getLe32(req, 4);
                int count = getLe32(req, 8);
                int entrySize = getLe32(req, 12);
                if (startId < 0 || count < 0 || startId > NUM_STREAMS || count > NUM_STREAMS - startId
                    || entrySize < PCM_INFO_STRUCT_SIZE || entrySize > 256) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                byte[] out = new byte[4 + count * entrySize];
                putLe32(out, 0, VIRTIO_SND_S_OK);
                for (int i = 0; i < count; i++) {
                    int sid = startId + i;
                    int off = 4 + i * entrySize;
                    putLe32(out, off, 0); // hda_fn_nid
                    putLe32(out, off + 4, 0); // features
                    putLe64(out, off + 8, SUPPORTED_FORMATS_MASK);
                    putLe64(out, off + 16, SUPPORTED_RATES_MASK);
                    out[off + 24] = (byte) (sid == STREAM_PLAYBACK ? VIRTIO_SND_D_OUTPUT : VIRTIO_SND_D_INPUT);
                    out[off + 25] = (byte) (sid == STREAM_PLAYBACK ? 2 : 1); // channels_min
                    out[off + 26] = 2; // channels_max
                }
                return out;
            }
            case VIRTIO_SND_R_PCM_SET_PARAMS: {
                if (req.length < 24) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                int sid = getLe32(req, 4);
                int bufBytes = getLe32(req, 8);
                int perBytes = getLe32(req, 12);
                int ch = req[20] & 0xFF;
                int fmt = req[21] & 0xFF;
                int rateIdx = req[22] & 0xFF;
                if (sid < 0 || sid >= NUM_STREAMS) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                if (fmt != VIRTIO_SND_PCM_FMT_S16 || (ch != 1 && ch != 2)) {
                    return le32Bytes(VIRTIO_SND_S_NOT_SUPP);
                }
                int hz;
                if (rateIdx == VIRTIO_SND_PCM_RATE_48000) {
                    hz = 48000;
                } else if (rateIdx == VIRTIO_SND_PCM_RATE_44100) {
                    hz = 44100;
                } else {
                    return le32Bytes(VIRTIO_SND_S_NOT_SUPP);
                }
                StreamState s = streams[sid];
                s.channels = ch;
                s.sampleRate = hz;
                s.bufferBytes = Math.max(0, bufBytes);
                s.periodBytes = Math.max(0, perBytes);
                s.state = STATE_PARAMS_SET;
                return le32Bytes(VIRTIO_SND_S_OK);
            }
            case VIRTIO_SND_R_PCM_PREPARE: {
                if (req.length < 8) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                int sid = getLe32(req, 4);
                if (sid < 0 || sid >= NUM_STREAMS) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                streams[sid].state = STATE_PREPARED;
                streams[sid].nextDueNanos = 0L;
                syncChannelStreamStateLocked();
                flushPendingForStreamLocked(sid);
                return le32Bytes(VIRTIO_SND_S_OK);
            }
            case VIRTIO_SND_R_PCM_START: {
                if (req.length < 8) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                int sid = getLe32(req, 4);
                if (sid < 0 || sid >= NUM_STREAMS) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                streams[sid].state = STATE_RUNNING;
                streams[sid].nextDueNanos = 0L;
                syncChannelStreamStateLocked();
                return le32Bytes(VIRTIO_SND_S_OK);
            }
            case VIRTIO_SND_R_PCM_STOP: {
                if (req.length < 8) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                int sid = getLe32(req, 4);
                if (sid < 0 || sid >= NUM_STREAMS) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                streams[sid].state = STATE_PREPARED;
                streams[sid].nextDueNanos = 0L;
                syncChannelStreamStateLocked();
                flushPendingForStreamLocked(sid);
                return le32Bytes(VIRTIO_SND_S_OK);
            }
            case VIRTIO_SND_R_PCM_RELEASE: {
                if (req.length < 8) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                int sid = getLe32(req, 4);
                if (sid < 0 || sid >= NUM_STREAMS) {
                    return le32Bytes(VIRTIO_SND_S_BAD_MSG);
                }
                streams[sid].state = STATE_IDLE;
                streams[sid].nextDueNanos = 0L;
                syncChannelStreamStateLocked();
                flushPendingForStreamLocked(sid);
                return le32Bytes(VIRTIO_SND_S_OK);
            }
            case VIRTIO_SND_R_CTL_INFO:
                return handleCtlInfoLocked(req);
            case VIRTIO_SND_R_CTL_READ:
                return handleCtlReadLocked(req);
            case VIRTIO_SND_R_CTL_WRITE:
                return handleCtlWriteLocked(req);
            case VIRTIO_SND_R_JACK_INFO:
            case VIRTIO_SND_R_CHMAP_INFO:
                return le32Bytes(VIRTIO_SND_S_BAD_MSG);
            default:
                return le32Bytes(VIRTIO_SND_S_NOT_SUPP);
        }
    }

    private byte[] handleCtlInfoLocked(byte[] req) {
        if (req.length < 16) {
            return le32Bytes(VIRTIO_SND_S_BAD_MSG);
        }
        int startId = getLe32(req, 4);
        int count = getLe32(req, 8);
        int entrySize = getLe32(req, 12);
        if (startId < 0 || count < 0 || startId > NUM_CONTROLS || count > NUM_CONTROLS - startId
            || entrySize < CTL_INFO_STRUCT_SIZE_PACKED || entrySize > 256) {
            return le32Bytes(VIRTIO_SND_S_BAD_MSG);
        }
        // On LP64 (riscv64/x86_64) union value contains __le64 so offsetof(value)==72 and sizeof==96;
        // on 32-bit packed/ILP32 (entrySize==92), value starts at offset 68.
        int valueOff = (entrySize >= CTL_INFO_STRUCT_SIZE) ? 72 : 68;
        int rwAccess = VIRTIO_SND_CTL_ACCESS_READ | VIRTIO_SND_CTL_ACCESS_WRITE;
        byte[] out = new byte[4 + count * entrySize];
        putLe32(out, 0, VIRTIO_SND_S_OK);
        for (int i = 0; i < count; i++) {
            int cid = startId + i;
            int off = 4 + i * entrySize;
            putLe32(out, off, 0); // hda_fn_nid
            if (cid == CTL_MASTER_PLAYBACK_VOLUME) {
                putLe32(out, off + 4, VIRTIO_SND_CTL_ROLE_VOLUME);
                putLe32(out, off + 8, VIRTIO_SND_CTL_TYPE_INTEGER);
                putLe32(out, off + 12, rwAccess);
                putLe32(out, off + 16, 2); // stereo L/R
                putLe32(out, off + 20, 0); // index
                putAsciiName44(out, off + 24, "Master Playback Volume");
                putLe32(out, off + valueOff, CTL_VOL_MIN);
                putLe32(out, off + valueOff + 4, CTL_VOL_MAX);
                putLe32(out, off + valueOff + 8, CTL_VOL_STEP);
            } else if (cid == CTL_MASTER_PLAYBACK_SWITCH) {
                putLe32(out, off + 4, VIRTIO_SND_CTL_ROLE_MUTE);
                putLe32(out, off + 8, VIRTIO_SND_CTL_TYPE_BOOLEAN);
                putLe32(out, off + 12, rwAccess);
                putLe32(out, off + 16, 1);
                putLe32(out, off + 20, 0);
                putAsciiName44(out, off + 24, "Master Playback Switch");
            } else if (cid == CTL_CAPTURE_VOLUME) {
                putLe32(out, off + 4, VIRTIO_SND_CTL_ROLE_GAIN);
                putLe32(out, off + 8, VIRTIO_SND_CTL_TYPE_INTEGER);
                putLe32(out, off + 12, rwAccess);
                putLe32(out, off + 16, 1);
                putLe32(out, off + 20, 0);
                putAsciiName44(out, off + 24, "Capture Volume");
                putLe32(out, off + valueOff, CTL_VOL_MIN);
                putLe32(out, off + valueOff + 4, CTL_VOL_MAX);
                putLe32(out, off + valueOff + 8, CTL_VOL_STEP);
            } else if (cid == CTL_CAPTURE_SWITCH) {
                putLe32(out, off + 4, VIRTIO_SND_CTL_ROLE_MUTE);
                putLe32(out, off + 8, VIRTIO_SND_CTL_TYPE_BOOLEAN);
                putLe32(out, off + 12, rwAccess);
                putLe32(out, off + 16, 1);
                putLe32(out, off + 20, 0);
                putAsciiName44(out, off + 24, "Capture Switch");
            }
        }
        return out;
    }

    private byte[] handleCtlReadLocked(byte[] req) {
        if (req.length < 8) {
            return le32Bytes(VIRTIO_SND_S_BAD_MSG);
        }
        int cid = getLe32(req, 4);
        if (cid < 0 || cid >= NUM_CONTROLS) {
            return le32Bytes(VIRTIO_SND_S_BAD_MSG);
        }
        byte[] out = new byte[4 + CTL_VALUE_STRUCT_SIZE];
        putLe32(out, 0, VIRTIO_SND_S_OK);
        if (cid == CTL_MASTER_PLAYBACK_VOLUME) {
            putLe32(out, 4, playbackVolLeft);
            putLe32(out, 8, playbackVolRight);
        } else if (cid == CTL_MASTER_PLAYBACK_SWITCH) {
            putLe32(out, 4, playbackSwitch ? 1 : 0);
        } else if (cid == CTL_CAPTURE_VOLUME) {
            putLe32(out, 4, captureVol);
        } else if (cid == CTL_CAPTURE_SWITCH) {
            putLe32(out, 4, captureSwitch ? 1 : 0);
        }
        return out;
    }

    private byte[] handleCtlWriteLocked(byte[] req) {
        if (req.length < 12) {
            return le32Bytes(VIRTIO_SND_S_BAD_MSG);
        }
        int cid = getLe32(req, 4);
        if (cid < 0 || cid >= NUM_CONTROLS) {
            return le32Bytes(VIRTIO_SND_S_BAD_MSG);
        }
        if (cid == CTL_MASTER_PLAYBACK_VOLUME) {
            if (req.length < 16) {
                return le32Bytes(VIRTIO_SND_S_BAD_MSG);
            }
            int vL = getLe32(req, 8);
            int vR = getLe32(req, 12);
            if (vL < CTL_VOL_MIN || vL > CTL_VOL_MAX || vR < CTL_VOL_MIN || vR > CTL_VOL_MAX) {
                return le32Bytes(VIRTIO_SND_S_BAD_MSG);
            }
            playbackVolLeft = vL;
            playbackVolRight = vR;
            return le32Bytes(VIRTIO_SND_S_OK);
        }
        if (cid == CTL_MASTER_PLAYBACK_SWITCH) {
            int sw = getLe32(req, 8);
            playbackSwitch = (sw != 0);
            return le32Bytes(VIRTIO_SND_S_OK);
        }
        if (cid == CTL_CAPTURE_VOLUME) {
            int v = getLe32(req, 8);
            if (v < CTL_VOL_MIN || v > CTL_VOL_MAX) {
                return le32Bytes(VIRTIO_SND_S_BAD_MSG);
            }
            captureVol = v;
            return le32Bytes(VIRTIO_SND_S_OK);
        }
        if (cid == CTL_CAPTURE_SWITCH) {
            int sw = getLe32(req, 8);
            captureSwitch = (sw != 0);
            return le32Bytes(VIRTIO_SND_S_OK);
        }
        return le32Bytes(VIRTIO_SND_S_BAD_MSG);
    }

    private static void putAsciiName44(byte[] dst, int off, String name) {
        byte[] ascii = name.getBytes(StandardCharsets.US_ASCII);
        int len = Math.min(ascii.length, 43);
        System.arraycopy(ascii, 0, dst, off, len);
        dst[off + len] = 0;
    }

    // -------------------------------------------------------------------------
    // TX Playback Queue (Queue 2) & RX Capture Queue (Queue 3)
    // -------------------------------------------------------------------------

    private void ingestTxQueueLocked() {
        VirtQueue q = queues[QUEUE_TX];
        if (!q.ready || q.num <= 0) {
            return;
        }
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            int guard = 0;
            while (q.lastAvailIdx != availIdx && pendingTx.size() < MAX_PENDING_XFERS && guard++ < QUEUE_NUM_MAX) {
                int ringSlot = q.lastAvailIdx % q.num;
                int headIdx = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> readDescs = new ArrayList<Descriptor>();
                List<Descriptor> writeDescs = new ArrayList<Descriptor>();
                collectChainLocked(q, headIdx, readDescs, writeDescs);

                byte[] raw = readDescriptorsLocked(readDescs, MAX_XFER_BYTES + 4);
                int totalWrite = sumLengths(writeDescs);
                if (raw.length < 4 || getLe32(raw, 0) != STREAM_PLAYBACK) {
                    byte[] st = buildPcmStatus(VIRTIO_SND_S_BAD_MSG, 0);
                    int w = writeDescriptorsLocked(writeDescs, st, 0, st.length);
                    pushUsedLocked(q, headIdx, w);
                    interruptStatus |= 1;
                    updateIrqLocked();
                    continue;
                }
                int pcmLen = raw.length - 4;
                byte[] pcmData = new byte[pcmLen];
                if (pcmLen > 0) {
                    System.arraycopy(raw, 4, pcmData, 0, pcmLen);
                }
                pendingTx.addLast(new PendingXfer(headIdx, writeDescs, totalWrite, pcmLen, pcmData));
            }
        } catch (TrapException ignored) {}
    }

    private void ingestRxQueueLocked() {
        VirtQueue q = queues[QUEUE_RX];
        if (!q.ready || q.num <= 0) {
            return;
        }
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            int guard = 0;
            while (q.lastAvailIdx != availIdx && pendingRx.size() < MAX_PENDING_XFERS && guard++ < QUEUE_NUM_MAX) {
                int ringSlot = q.lastAvailIdx % q.num;
                int headIdx = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> readDescs = new ArrayList<Descriptor>();
                List<Descriptor> writeDescs = new ArrayList<Descriptor>();
                collectChainLocked(q, headIdx, readDescs, writeDescs);

                byte[] hdr = readDescriptorsLocked(readDescs, 16);
                int totalWrite = sumLengths(writeDescs);
                if (hdr.length < 4 || getLe32(hdr, 0) != STREAM_CAPTURE || totalWrite < PCM_STATUS_STRUCT_SIZE) {
                    byte[] st = buildPcmStatus(VIRTIO_SND_S_BAD_MSG, 0);
                    int w = writeDescriptorsLocked(writeDescs, st, 0, st.length);
                    pushUsedLocked(q, headIdx, w);
                    interruptStatus |= 1;
                    updateIrqLocked();
                    continue;
                }
                int pcmLen = Math.min(totalWrite - PCM_STATUS_STRUCT_SIZE, MAX_XFER_BYTES);
                pendingRx.addLast(new PendingXfer(headIdx, writeDescs, totalWrite, pcmLen, null));
            }
        } catch (TrapException ignored) {}
    }

    private boolean drainDueTxLocked(long nowNanos) {
        StreamState s = streams[STREAM_PLAYBACK];
        if (s.state != STATE_RUNNING) {
            return false;
        }
        if (pendingTx.isEmpty()) {
            // Keep active period deadline intact across sub-period ISR refill gaps so 1-period-in-flight
            // streams run at exact 1.000x real-time; only clear after prolonged idle > 100 ms.
            if (s.nextDueNanos != 0L && (nowNanos - s.nextDueNanos) > MAX_PACE_LAG_NANOS) {
                s.nextDueNanos = 0L;
            }
            return false;
        }
        VirtQueue q = queues[QUEUE_TX];
        if (s.nextDueNanos == 0L || (nowNanos - s.nextDueNanos) > MAX_PACE_LAG_NANOS) {
            s.nextDueNanos = nowNanos;
        }
        boolean completedAny = false;
        // Cap TX completion to at most 1 period per poll so vCPU pauses (e.g. 45s autosave) never
        // burst multiple queued periods in one instant and push ALSA hw_ptr past appl_ptr (XRUN).
        if (!pendingTx.isEmpty() && nowNanos >= s.nextDueNanos) {
            PendingXfer xfer = pendingTx.pollFirst();
            AudioHostChannel ch = this.channel;
            if (ch != null && !ch.isClosed() && xfer.txPcmData != null && xfer.pcmByteLen > 0) {
                byte[] pcmOut = applyPlaybackMixerLocked(xfer.txPcmData, xfer.pcmByteLen, s.channels);
                ch.writePlaybackBytesLe(pcmOut, 0, xfer.pcmByteLen, s.sampleRate, s.channels);
            }
            byte[] st = buildPcmStatus(VIRTIO_SND_S_OK, 0);
            try {
                int w = writeDescriptorsLocked(xfer.writeDescs, st, 0, st.length);
                pushUsedLocked(q, xfer.headIdx, w);
            } catch (TrapException ignored) {}
            txTransfersCompleted++;
            completedAny = true;
            long periodNanos = computeDurationNanos(xfer.pcmByteLen, s.sampleRate, s.channels);
            if ((nowNanos - s.nextDueNanos) > periodNanos) {
                s.nextDueNanos = nowNanos + periodNanos;
            } else {
                s.nextDueNanos += periodNanos;
            }
        }
        if (!pendingTx.isEmpty() && (nowNanos - s.nextDueNanos) > MAX_PACE_LAG_NANOS) {
            s.nextDueNanos = nowNanos;
        }
        return completedAny;
    }

    private boolean drainDueRxLocked(long nowNanos) {
        StreamState s = streams[STREAM_CAPTURE];
        if (s.state != STATE_RUNNING) {
            return false;
        }
        if (pendingRx.isEmpty()) {
            // Keep active capture deadline intact across sub-period refill gaps; clear only after > 100 ms idle.
            if (s.nextDueNanos != 0L && (nowNanos - s.nextDueNanos) > MAX_PACE_LAG_NANOS) {
                s.nextDueNanos = 0L;
            }
            return false;
        }
        VirtQueue q = queues[QUEUE_RX];
        if (s.nextDueNanos == 0L || (nowNanos - s.nextDueNanos) > MAX_PACE_LAG_NANOS) {
            s.nextDueNanos = nowNanos;
        }
        boolean completedAny = false;
        // Cap RX completion to at most 1 period per poll so vCPU pauses never trigger capture XRUNs.
        if (!pendingRx.isEmpty() && nowNanos >= s.nextDueNanos) {
            PendingXfer xfer = pendingRx.pollFirst();
            int bytesPerFrame = Math.max(2, s.channels * 2);
            int frameCount = xfer.pcmByteLen / bytesPerFrame;
            int outLen = xfer.pcmByteLen + PCM_STATUS_STRUCT_SIZE;
            byte[] outBuf = new byte[outLen];
            AudioHostChannel ch = this.channel;
            if (ch != null && !ch.isClosed() && frameCount > 0) {
                ch.readCaptureBytesLe(outBuf, 0, frameCount, s.sampleRate, s.channels);
                applyCaptureMixerInPlaceLocked(outBuf, frameCount * bytesPerFrame);
            }
            putLe32(outBuf, xfer.pcmByteLen, VIRTIO_SND_S_OK);
            putLe32(outBuf, xfer.pcmByteLen + 4, 0);
            try {
                int w = writeDescriptorsLocked(xfer.writeDescs, outBuf, 0, outBuf.length);
                pushUsedLocked(q, xfer.headIdx, w);
            } catch (TrapException ignored) {}
            rxTransfersCompleted++;
            completedAny = true;
            long periodNanos = computeDurationNanos(xfer.pcmByteLen, s.sampleRate, s.channels);
            if ((nowNanos - s.nextDueNanos) > periodNanos) {
                s.nextDueNanos = nowNanos + periodNanos;
            } else {
                s.nextDueNanos += periodNanos;
            }
        }
        if (!pendingRx.isEmpty() && (nowNanos - s.nextDueNanos) > MAX_PACE_LAG_NANOS) {
            s.nextDueNanos = nowNanos;
        }
        return completedAny;
    }

    private void flushPendingForStreamLocked(int streamId) {
        boolean flushedAny = false;
        if (streamId == STREAM_PLAYBACK) {
            VirtQueue q = queues[QUEUE_TX];
            byte[] st = buildPcmStatus(VIRTIO_SND_S_OK, 0);
            while (!pendingTx.isEmpty()) {
                PendingXfer xfer = pendingTx.pollFirst();
                try {
                    int w = writeDescriptorsLocked(xfer.writeDescs, st, 0, st.length);
                    pushUsedLocked(q, xfer.headIdx, w);
                    flushedAny = true;
                } catch (TrapException ignored) {}
            }
        } else if (streamId == STREAM_CAPTURE) {
            VirtQueue q = queues[QUEUE_RX];
            while (!pendingRx.isEmpty()) {
                PendingXfer xfer = pendingRx.pollFirst();
                byte[] outBuf = new byte[xfer.pcmByteLen + PCM_STATUS_STRUCT_SIZE];
                putLe32(outBuf, xfer.pcmByteLen, VIRTIO_SND_S_OK);
                putLe32(outBuf, xfer.pcmByteLen + 4, 0);
                try {
                    int w = writeDescriptorsLocked(xfer.writeDescs, outBuf, 0, outBuf.length);
                    pushUsedLocked(q, xfer.headIdx, w);
                    flushedAny = true;
                } catch (TrapException ignored) {}
            }
        }
        if (flushedAny) {
            interruptStatus |= 1;
            updateIrqLocked();
        }
    }

    private static long computeDurationNanos(int pcmByteLen, int sampleRate, int channels) {
        int bytesPerFrame = Math.max(2, channels * 2);
        long frames = Math.max(1L, pcmByteLen / bytesPerFrame);
        long rate = Math.max(8000L, sampleRate);
        return (frames * 1_000_000_000L + (rate >>> 1)) / rate;
    }

    private void syncChannelStreamStateLocked() {
        AudioHostChannel ch = this.channel;
        if (ch != null && !ch.isClosed()) {
            boolean pb = (streams[STREAM_PLAYBACK].state == STATE_RUNNING);
            boolean cap = (streams[STREAM_CAPTURE].state == STATE_RUNNING);
            ch.setStreamActive(pb, cap);
        }
    }

    // -------------------------------------------------------------------------
    // Virtqueue DMA Helpers
    // -------------------------------------------------------------------------

    private void collectChainLocked(VirtQueue q, int headIdx, List<Descriptor> readOut, List<Descriptor> writeOut)
        throws TrapException {
        int idx = headIdx;
        int guard = 0;
        while (idx >= 0 && idx < q.num && guard++ < q.num) {
            long descBase = q.descAddr + (long) idx * 16L;
            long addr = ram.read64(descBase);
            int len = ram.read32(descBase + 8L);
            int flags = ram.read16(descBase + 12L) & 0xFFFF;
            int next = ram.read16(descBase + 14L) & 0xFFFF;
            Descriptor d = new Descriptor(addr, Math.max(0, len), flags);
            if ((flags & VRING_DESC_F_WRITE) != 0) {
                writeOut.add(d);
            } else {
                readOut.add(d);
            }
            if ((flags & VRING_DESC_F_NEXT) == 0) {
                break;
            }
            idx = next;
        }
    }

    private byte[] readDescriptorsLocked(List<Descriptor> descs, int maxBytes) throws TrapException {
        int total = Math.min(sumLengths(descs), maxBytes);
        byte[] out = new byte[total];
        int off = 0;
        for (int i = 0; i < descs.size() && off < total; i++) {
            Descriptor d = descs.get(i);
            int copy = Math.min(d.len, total - off);
            if (copy > 0) {
                ram.readBytes(d.addr, out, off, copy);
                off += copy;
            }
        }
        return out;
    }

    private int writeDescriptorsLocked(List<Descriptor> descs, byte[] src, int srcOff, int len) throws TrapException {
        int written = 0;
        for (int i = 0; i < descs.size() && written < len; i++) {
            Descriptor d = descs.get(i);
            int copy = Math.min(d.len, len - written);
            if (copy > 0) {
                ram.writeBytes(d.addr, src, srcOff + written, copy);
                written += copy;
            }
        }
        return written;
    }

    private void pushUsedLocked(VirtQueue q, int headIdx, int writtenLen) throws TrapException {
        if (q.num <= 0) {
            return;
        }
        int slot = q.lastUsedIdx % q.num;
        long elemAddr = q.usedAddr + 4L + (long) slot * 8L;
        ram.write32(elemAddr, headIdx);
        ram.write32(elemAddr + 4L, writtenLen);
        q.lastUsedIdx = (q.lastUsedIdx + 1) & 0xFFFF;
        ram.write16(q.usedAddr + 2L, q.lastUsedIdx);
    }

    private void updateIrqLocked() {
        if (plic != null) {
            plic.setIrqLevel(IRQ_NUM, interruptStatus != 0);
        }
    }

    // -------------------------------------------------------------------------
    // Snapshot Persistence
    // -------------------------------------------------------------------------

    public synchronized void save(NBTTagCompound nbt) {
        if (nbt == null) {
            return;
        }
        nbt.setInteger("vsndStatus", status);
        nbt.setInteger("vsndDevFeatSel", deviceFeaturesSel);
        nbt.setLong("vsndDrvFeat", driverFeatures);
        nbt.setInteger("vsndDrvFeatSel", driverFeaturesSel);
        nbt.setInteger("vsndQueueSel", queueSel);
        nbt.setInteger("vsndIrqStatus", interruptStatus);
        nbt.setInteger("vsndCfgGen", configGeneration);
        for (int i = 0; i < NUM_QUEUES; i++) {
            int rewind = 0;
            if (i == QUEUE_TX) {
                rewind = pendingTx.size();
            } else if (i == QUEUE_RX) {
                rewind = pendingRx.size();
            }
            queues[i].save(nbt, i, rewind);
        }
        for (int i = 0; i < NUM_STREAMS; i++) {
            streams[i].save(nbt, i);
        }
        nbt.setInteger("vsndPbVolL", playbackVolLeft);
        nbt.setInteger("vsndPbVolR", playbackVolRight);
        nbt.setBoolean("vsndPbSw", playbackSwitch);
        nbt.setInteger("vsndCapVol", captureVol);
        nbt.setBoolean("vsndCapSw", captureSwitch);
    }

    public synchronized void load(NBTTagCompound nbt) {
        reset();
        if (nbt == null) {
            return;
        }
        status = nbt.getInteger("vsndStatus");
        deviceFeaturesSel = nbt.getInteger("vsndDevFeatSel");
        driverFeatures = nbt.getLong("vsndDrvFeat");
        driverFeaturesSel = nbt.getInteger("vsndDrvFeatSel");
        queueSel = nbt.getInteger("vsndQueueSel");
        interruptStatus = nbt.getInteger("vsndIrqStatus");
        configGeneration = nbt.getInteger("vsndCfgGen");
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].load(nbt, i);
        }
        streams[STREAM_PLAYBACK].load(nbt, STREAM_PLAYBACK, 2);
        streams[STREAM_CAPTURE].load(nbt, STREAM_CAPTURE, 1);
        // Backward-compatible with v0.22.0 snapshots (which predate VIRTIO_SND_F_CTLS)
        if (nbt.hasKey("vsndPbVolL")) {
            playbackVolLeft = clampCtlVol(nbt.getInteger("vsndPbVolL"));
        }
        if (nbt.hasKey("vsndPbVolR")) {
            playbackVolRight = clampCtlVol(nbt.getInteger("vsndPbVolR"));
        }
        if (nbt.hasKey("vsndPbSw")) {
            playbackSwitch = nbt.getBoolean("vsndPbSw");
        }
        if (nbt.hasKey("vsndCapVol")) {
            captureVol = clampCtlVol(nbt.getInteger("vsndCapVol"));
        }
        if (nbt.hasKey("vsndCapSw")) {
            captureSwitch = nbt.getBoolean("vsndCapSw");
        }
        syncChannelStreamStateLocked();
        updateIrqLocked();
    }

    private byte[] applyPlaybackMixerLocked(byte[] pcmData, int byteLen, int channels) {
        if (!playbackSwitch || (playbackVolLeft == 0 && playbackVolRight == 0)) {
            return new byte[byteLen];
        }
        if (playbackVolLeft == CTL_VOL_MAX && playbackVolRight == CTL_VOL_MAX) {
            return pcmData;
        }
        if (channels == 2) {
            float gainL = playbackVolLeft / (float) CTL_VOL_MAX;
            float gainR = playbackVolRight / (float) CTL_VOL_MAX;
            int limit = byteLen & ~3;
            for (int p = 0; p < limit; p += 4) {
                short l = (short) ((pcmData[p] & 0xFF) | (pcmData[p + 1] << 8));
                short r = (short) ((pcmData[p + 2] & 0xFF) | (pcmData[p + 3] << 8));
                short sl = clampShort(Math.round(l * gainL));
                short sr = clampShort(Math.round(r * gainR));
                pcmData[p] = (byte) (sl & 0xFF);
                pcmData[p + 1] = (byte) ((sl >>> 8) & 0xFF);
                pcmData[p + 2] = (byte) (sr & 0xFF);
                pcmData[p + 3] = (byte) ((sr >>> 8) & 0xFF);
            }
        } else {
            float gain = ((playbackVolLeft + playbackVolRight) * 0.5f) / (float) CTL_VOL_MAX;
            scalePcmS16LeInPlace(pcmData, byteLen, gain);
        }
        return pcmData;
    }

    private void applyCaptureMixerInPlaceLocked(byte[] pcmData, int byteLen) {
        if (byteLen <= 0) {
            return;
        }
        if (!captureSwitch || captureVol == 0) {
            Arrays.fill(pcmData, 0, byteLen, (byte) 0);
            return;
        }
        if (captureVol == CTL_VOL_MAX) {
            return;
        }
        float gain = captureVol / (float) CTL_VOL_MAX;
        scalePcmS16LeInPlace(pcmData, byteLen, gain);
    }

    private static void scalePcmS16LeInPlace(byte[] pcmData, int byteLen, float gain) {
        int limit = byteLen & ~1;
        for (int p = 0; p < limit; p += 2) {
            short s = (short) ((pcmData[p] & 0xFF) | (pcmData[p + 1] << 8));
            short scaled = clampShort(Math.round(s * gain));
            pcmData[p] = (byte) (scaled & 0xFF);
            pcmData[p + 1] = (byte) ((scaled >>> 8) & 0xFF);
        }
    }

    private static int clampCtlVol(int v) {
        if (v < CTL_VOL_MIN) {
            return CTL_VOL_MIN;
        }
        if (v > CTL_VOL_MAX) {
            return CTL_VOL_MAX;
        }
        return v;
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

    private static int sumLengths(List<Descriptor> descs) {
        long sum = 0L;
        for (int i = 0; i < descs.size(); i++) {
            sum += descs.get(i).len;
        }
        return (int) Math.min(sum, (long) Integer.MAX_VALUE);
    }

    private static byte[] buildPcmStatus(int statusCode, int latencyBytes) {
        byte[] b = new byte[PCM_STATUS_STRUCT_SIZE];
        putLe32(b, 0, statusCode);
        putLe32(b, 4, latencyBytes);
        return b;
    }

    private static byte[] le32Bytes(int v) {
        byte[] b = new byte[4];
        putLe32(b, 0, v);
        return b;
    }

    private static int getLe32(byte[] b, int off) {
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
            | ((b[off + 2] & 0xFF) << 16)
            | ((b[off + 3] & 0xFF) << 24);
    }

    private static void putLe32(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putLe64(byte[] b, int off, long v) {
        putLe32(b, off, (int) v);
        putLe32(b, off + 4, (int) (v >>> 32));
    }
}
