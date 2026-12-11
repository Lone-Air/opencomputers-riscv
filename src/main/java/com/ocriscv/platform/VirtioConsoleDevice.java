package com.ocriscv.platform;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Modern VirtIO-MMIO v2 Console Device ({@code virtio-console}, {@code /dev/hvc0}) compatible with
 * QEMU {@code virt} and Linux {@code virtio_mmio} + {@code virtio_console} drivers.
 *
 * <p>
 * Mapped at {@code 0x1000B000} (size {@code 0x1000}) with dedicated PLIC IRQ {@code 12}.
 * Advertises {@link #VIRTIO_CONSOLE_F_SIZE} so Linux initializes {@code /dev/hvc0} with exact
 * live {@code (cols, rows)} for {@code ioctl(TIOCGWINSZ)} from boot time and receives automatic
 * VirtIO configuration-change interrupts ({@code SIGWINCH}) whenever the OpenComputers screen is
 * resized.
 */
public final class VirtioConsoleDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x1000_B000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 12;

    public static final int MAGIC_VALUE = 0x7472_6976; // "virt"
    public static final int VERSION_MODERN = 2;
    public static final int DEVICE_ID_CONSOLE = 3;
    public static final int VENDOR_ID_QEMU = 0x554D_4551; // "QEMU"

    public static final int QUEUE_RX = 0; // receiveq(0): host -> guest
    public static final int QUEUE_TX = 1; // transmitq(0): guest -> host
    public static final int NUM_QUEUES = 2;
    public static final int QUEUE_NUM_MAX = 256;

    public static final int RX_BUFFER_SIZE = 16384;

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

    // Feature bits (VirtIO 1.0+ Section 5.3.3)
    public static final long VIRTIO_CONSOLE_F_SIZE = 1L << 0;
    public static final long VIRTIO_CONSOLE_F_EMERG_WRITE = 1L << 2;
    public static final long VIRTIO_F_VERSION_1 = 1L << 32;

    // Device status bits
    public static final int VIRTIO_CONFIG_S_DRIVER_OK = 0x04;

    // Interrupt status bits
    public static final int VIRTIO_MMIO_INT_VRING = 1;
    public static final int VIRTIO_MMIO_INT_CONFIG = 2;

    // Virtqueue descriptor flags
    public static final int VRING_DESC_F_NEXT = 1;
    public static final int VRING_DESC_F_WRITE = 2;

    private static final int MAX_TX_CHUNK_BYTES = 65536;

    private static final String NBT_STATUS = "vconStatus";
    private static final String NBT_DEV_FEAT_SEL = "vconDevFeatSel";
    private static final String NBT_DRV_FEAT = "vconDrvFeat";
    private static final String NBT_DRV_FEAT_SEL = "vconDrvFeatSel";
    private static final String NBT_QUEUE_SEL = "vconQueueSel";
    private static final String NBT_IRQ_STATUS = "vconIrqStatus";
    private static final String NBT_CFG_GEN = "vconCfgGen";
    private static final String NBT_COLS = "vconCols";
    private static final String NBT_ROWS = "vconRows";
    private static final String NBT_TX_ACTIVE = "vconTxActive";
    private static final String NBT_RX_DATA = "vconRxData";

    /** Listener invoked whenever the guest transmits bytes on {@code transmitq} or {@code emerg_wr}. */
    public interface TxListener {

        void onGuestTxBytes(byte[] bytes, int offset, int length);
    }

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

        void save(NBTTagCompound nbt, int index) {
            String p = "vconQ" + index + "_";
            nbt.setInteger(p + "num", num);
            nbt.setBoolean(p + "ready", ready);
            nbt.setLong(p + "desc", descAddr);
            nbt.setLong(p + "avail", availAddr);
            nbt.setLong(p + "used", usedAddr);
            nbt.setInteger(p + "lastAvail", lastAvailIdx);
            nbt.setInteger(p + "lastUsed", lastUsedIdx);
        }

        void load(NBTTagCompound nbt, int index) {
            String p = "vconQ" + index + "_";
            num = nbt.getInteger(p + "num") & 0xFFFF;
            ready = nbt.getBoolean(p + "ready");
            descAddr = nbt.getLong(p + "desc");
            availAddr = nbt.getLong(p + "avail");
            usedAddr = nbt.getLong(p + "used");
            lastAvailIdx = nbt.getInteger(p + "lastAvail") & 0xFFFF;
            lastUsedIdx = nbt.getInteger(p + "lastUsed") & 0xFFFF;
        }
    }

    private final RamMemory ram;
    private final PlicDevice plic;
    private final VirtQueue[] queues = new VirtQueue[NUM_QUEUES];

    private final byte[] rxBuf = new byte[RX_BUFFER_SIZE];
    private int rxHead;
    private int rxTail;
    private int rxCount;

    private int cols = 80;
    private int rows = 25;
    private boolean hasTxActivity;

    private int status;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int interruptStatus;
    private int configGeneration;

    private volatile TxListener txListener;

    public VirtioConsoleDevice(RamMemory ram, PlicDevice plic) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        this.plic = plic;
        for (int i = 0; i < NUM_QUEUES; i++) {
            this.queues[i] = new VirtQueue();
        }
    }

    public void setTxListener(TxListener listener) {
        this.txListener = listener;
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

    public synchronized int getCols() {
        return cols;
    }

    public synchronized int getRows() {
        return rows;
    }

    public synchronized int getConfigGeneration() {
        return configGeneration;
    }

    public synchronized int getInterruptStatus() {
        return interruptStatus;
    }

    public synchronized boolean isDriverReady() {
        return (status & VIRTIO_CONFIG_S_DRIVER_OK) != 0 && queues[QUEUE_RX].ready && queues[QUEUE_RX].num > 0;
    }

    /**
     * Returns whether the guest has actually transmitted output over this VirtIO console since the
     * last reset (distinguishing an active {@code /dev/hvc0} console from a silently probed module).
     */
    public synchronized boolean hasTxActivity() {
        return hasTxActivity;
    }

    /**
     * Updates live terminal dimensions in VirtIO config space. If the guest driver is initialized
     * ({@code DRIVER_OK}) and dimensions changed, increments {@code ConfigGeneration} and fires a
     * VirtIO configuration-change interrupt so Linux delivers {@code SIGWINCH} to {@code /dev/hvc0}.
     */
    public synchronized void setSize(int newCols, int newRows) {
        int clampedCols = Math.max(1, Math.min(newCols, 0xFFFF));
        int clampedRows = Math.max(1, Math.min(newRows, 0xFFFF));
        if (clampedCols == this.cols && clampedRows == this.rows) {
            return;
        }
        this.cols = clampedCols;
        this.rows = clampedRows;
        this.configGeneration++;
        if ((status & VIRTIO_CONFIG_S_DRIVER_OK) != 0) {
            this.interruptStatus |= VIRTIO_MMIO_INT_CONFIG;
            updateIrq();
        }
    }

    public synchronized void pushRxByte(int b) {
        enqueueRxLocked(b & 0xFF);
        flushPendingRxLocked();
    }

    public synchronized void pushRxBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        for (int i = 0; i < bytes.length; i++) {
            enqueueRxLocked(bytes[i] & 0xFF);
        }
        flushPendingRxLocked();
    }

    /**
     * Enqueues RX bytes into the host ring buffer without touching guest RAM, so cross-thread
     * producers (such as the Netty IO thread when a native CPU session is active) can hand off
     * console input safely to {@link #poll()} on the VM execution thread.
     */
    public synchronized void enqueueRxBytes(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return;
        }
        for (int i = 0; i < bytes.length; i++) {
            enqueueRxLocked(bytes[i] & 0xFF);
        }
    }

    /** Flushes any queued RX bytes into available guest {@code receiveq} buffers on the VM thread. */
    public synchronized void poll() {
        flushPendingRxLocked();
    }

    public synchronized int getPendingRxCount() {
        return rxCount;
    }

    public synchronized int getAvailableRxSpace() {
        return RX_BUFFER_SIZE - rxCount;
    }

    /**
     * Atomically enqueues a framed RX sequence ({@code prefix + payload + suffix}), reserving
     * space for {@code prefix + suffix} first and truncating {@code payload} cleanly on a valid
     * UTF-8 boundary so {@code suffix} (such as bracketed paste end {@code ESC[201~}) is NEVER
     * dropped.
     */
    public synchronized boolean pushFramedRxBytes(byte[] prefix, byte[] payload, byte[] suffix, boolean flushNow) {
        int preLen = (prefix != null) ? prefix.length : 0;
        int sufLen = (suffix != null) ? suffix.length : 0;
        int avail = RX_BUFFER_SIZE - rxCount;
        if (avail < preLen + sufLen) {
            return false;
        }
        int payLen = 0;
        if (payload != null && payload.length > 0) {
            int maxPay = Math.min(payload.length, avail - preLen - sufLen);
            payLen = Uart16550Device.truncateUtf8Boundary(payload, maxPay);
        }
        for (int i = 0; i < preLen; i++) {
            enqueueRxLocked(prefix[i] & 0xFF);
        }
        for (int i = 0; i < payLen; i++) {
            enqueueRxLocked(payload[i] & 0xFF);
        }
        for (int i = 0; i < sufLen; i++) {
            enqueueRxLocked(suffix[i] & 0xFF);
        }
        if (flushNow) {
            flushPendingRxLocked();
        }
        return true;
    }

    private void enqueueRxLocked(int b) {
        if (rxCount >= RX_BUFFER_SIZE) {
            return;
        }
        rxBuf[rxTail] = (byte) b;
        rxTail = (rxTail + 1) % RX_BUFFER_SIZE;
        rxCount++;
    }

    private int dequeueRxLocked() {
        if (rxCount == 0) {
            return -1;
        }
        int b = rxBuf[rxHead] & 0xFF;
        rxHead = (rxHead + 1) % RX_BUFFER_SIZE;
        rxCount--;
        return b;
    }

    private long getDeviceFeatures() {
        return VIRTIO_F_VERSION_1 | VIRTIO_CONSOLE_F_SIZE | VIRTIO_CONSOLE_F_EMERG_WRITE;
    }

    private void updateIrq() {
        if (plic != null) {
            plic.setIrqLevel(IRQ_NUM, interruptStatus != 0);
        }
    }

    private VirtQueue selectedQueue() {
        if (queueSel >= 0 && queueSel < NUM_QUEUES) {
            return queues[queueSel];
        }
        return null;
    }

    private int readConfigByte(int cfgOff) {
        switch (cfgOff) {
            case 0:
                return cols & 0xFF;
            case 1:
                return (cols >>> 8) & 0xFF;
            case 2:
                return rows & 0xFF;
            case 3:
                return (rows >>> 8) & 0xFF;
            case 4:
                return 1; // max_nr_ports = 1
            case 5:
            case 6:
            case 7:
                return 0;
            default:
                return 0;
        }
    }

    @Override
    public synchronized int read8(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            return readConfigByte((int) (offset - REG_CONFIG_BASE));
        }
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 3L) * 8L);
        return (word >>> shift) & 0xFF;
    }

    @Override
    public synchronized int read16(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            int base = (int) (offset - REG_CONFIG_BASE);
            return readConfigByte(base) | (readConfigByte(base + 1) << 8);
        }
        int word = read32(offset & ~3L);
        int shift = (int) ((offset & 2L) * 8L);
        return (word >>> shift) & 0xFFFF;
    }

    @Override
    public synchronized int read32(long offset) {
        if (offset >= REG_CONFIG_BASE) {
            int base = (int) (offset - REG_CONFIG_BASE);
            return readConfigByte(base) | (readConfigByte(base + 1) << 8)
                | (readConfigByte(base + 2) << 16)
                | (readConfigByte(base + 3) << 24);
        }
        if (offset == REG_MAGIC_VALUE) {
            return MAGIC_VALUE;
        }
        if (offset == REG_VERSION) {
            return VERSION_MODERN;
        }
        if (offset == REG_DEVICE_ID) {
            return DEVICE_ID_CONSOLE;
        }
        if (offset == REG_VENDOR_ID) {
            return VENDOR_ID_QEMU;
        }
        if (offset == REG_DEVICE_FEATURES) {
            long feats = getDeviceFeatures();
            if (deviceFeaturesSel == 0) {
                return (int) feats;
            }
            if (deviceFeaturesSel == 1) {
                return (int) (feats >>> 32);
            }
            return 0;
        }
        if (offset == REG_QUEUE_NUM_MAX) {
            return selectedQueue() != null ? QUEUE_NUM_MAX : 0;
        }
        if (offset == REG_QUEUE_READY) {
            VirtQueue q = selectedQueue();
            return (q != null && q.ready) ? 1 : 0;
        }
        if (offset == REG_INTERRUPT_STATUS) {
            return interruptStatus;
        }
        if (offset == REG_STATUS) {
            return status;
        }
        if (offset == REG_QUEUE_DESC_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.descAddr : 0;
        }
        if (offset == REG_QUEUE_DESC_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.descAddr >>> 32) : 0;
        }
        if (offset == REG_QUEUE_DRIVER_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.availAddr : 0;
        }
        if (offset == REG_QUEUE_DRIVER_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.availAddr >>> 32) : 0;
        }
        if (offset == REG_QUEUE_DEVICE_LOW) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) q.usedAddr : 0;
        }
        if (offset == REG_QUEUE_DEVICE_HIGH) {
            VirtQueue q = selectedQueue();
            return q != null ? (int) (q.usedAddr >>> 32) : 0;
        }
        if (offset == REG_CONFIG_GENERATION) {
            return configGeneration;
        }
        return 0;
    }

    @Override
    public synchronized long read64(long offset) {
        long lo = read32(offset) & 0xFFFF_FFFFL;
        long hi = read32(offset + 4L) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    @Override
    public void write8(long offset, int value) {
        if (offset == REG_CONFIG_BASE + 8L) {
            emitEmergWrite(value & 0xFF);
        }
    }

    @Override
    public void write16(long offset, int value) {
        if (offset == REG_CONFIG_BASE + 8L) {
            emitEmergWrite(value & 0xFF);
        }
    }

    @Override
    public void write32(long offset, int value) {
        if (offset == REG_CONFIG_BASE + 8L) {
            emitEmergWrite(value & 0xFF);
            return;
        }
        List<byte[]> txChunks = null;
        synchronized (this) {
            if (offset == REG_DEVICE_FEATURES_SEL) {
                deviceFeaturesSel = value;
            } else if (offset == REG_DRIVER_FEATURES) {
                if (driverFeaturesSel == 0) {
                    driverFeatures = (driverFeatures & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                } else if (driverFeaturesSel == 1) {
                    driverFeatures = (driverFeatures & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                }
            } else if (offset == REG_DRIVER_FEATURES_SEL) {
                driverFeaturesSel = value;
            } else if (offset == REG_QUEUE_SEL) {
                queueSel = value;
            } else if (offset == REG_QUEUE_NUM) {
                VirtQueue q = selectedQueue();
                if (q != null) {
                    q.num = Math.min(value & 0xFFFF, QUEUE_NUM_MAX);
                }
            } else if (offset == REG_QUEUE_READY) {
                VirtQueue q = selectedQueue();
                if (q != null) {
                    q.ready = (value & 1) != 0;
                    if (!q.ready) {
                        q.lastAvailIdx = 0;
                        q.lastUsedIdx = 0;
                    }
                }
            } else if (offset == REG_QUEUE_NOTIFY) {
                if (value == QUEUE_TX) {
                    txChunks = processTxQueueLocked();
                } else if (value == QUEUE_RX) {
                    flushPendingRxLocked();
                }
            } else if (offset == REG_INTERRUPT_ACK) {
                interruptStatus &= ~value;
                updateIrq();
            } else if (offset == REG_STATUS) {
                if (value == 0) {
                    reset();
                } else {
                    boolean wasDriverOk = (status & VIRTIO_CONFIG_S_DRIVER_OK) != 0;
                    status = value & 0xFF;
                    boolean isDriverOk = (status & VIRTIO_CONFIG_S_DRIVER_OK) != 0;
                    if (isDriverOk) {
                        flushPendingRxLocked();
                        if (!wasDriverOk && (driverFeatures & VIRTIO_CONSOLE_F_SIZE) != 0L) {
                            // Raise a one-shot config-change IRQ on 0 -> DRIVER_OK so Linux <= 6.12
                            // initializes TIOCGWINSZ immediately via config_work_handler() (idempotent
                            // on Linux 6.13+ / 7.3.8).
                            interruptStatus |= VIRTIO_MMIO_INT_CONFIG;
                            updateIrq();
                        }
                    }
                }
            } else if (offset == REG_QUEUE_DESC_LOW) {
                VirtQueue q = selectedQueue();
                if (q != null) {
                    q.descAddr = (q.descAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                }
            } else if (offset == REG_QUEUE_DESC_HIGH) {
                VirtQueue q = selectedQueue();
                if (q != null) {
                    q.descAddr = (q.descAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                }
            } else if (offset == REG_QUEUE_DRIVER_LOW) {
                VirtQueue q = selectedQueue();
                if (q != null) {
                    q.availAddr = (q.availAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                }
            } else if (offset == REG_QUEUE_DRIVER_HIGH) {
                VirtQueue q = selectedQueue();
                if (q != null) {
                    q.availAddr = (q.availAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                }
            } else if (offset == REG_QUEUE_DEVICE_LOW) {
                VirtQueue q = selectedQueue();
                if (q != null) {
                    q.usedAddr = (q.usedAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                }
            } else if (offset == REG_QUEUE_DEVICE_HIGH) {
                VirtQueue q = selectedQueue();
                if (q != null) {
                    q.usedAddr = (q.usedAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                }
            }
        }
        if (txChunks != null) {
            TxListener listener = this.txListener;
            if (listener != null) {
                for (int i = 0; i < txChunks.size(); i++) {
                    byte[] chunk = txChunks.get(i);
                    listener.onGuestTxBytes(chunk, 0, chunk.length);
                }
            }
            synchronized (this) {
                flushPendingRxLocked();
            }
        }
    }

    @Override
    public void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    private void emitEmergWrite(int b) {
        synchronized (this) {
            hasTxActivity = true;
        }
        TxListener listener = this.txListener;
        if (listener != null) {
            byte[] single = new byte[] { (byte) b };
            listener.onGuestTxBytes(single, 0, 1);
        }
    }

    private List<Descriptor> readDescriptorChain(VirtQueue q, int headIdx) throws TrapException {
        List<Descriptor> chain = new ArrayList<Descriptor>(4);
        int cur = headIdx;
        int limit = Math.min(q.num, 256);
        for (int step = 0; step < limit; step++) {
            if (cur < 0 || cur >= q.num) {
                break;
            }
            long descPtr = q.descAddr + (long) cur * 16L;
            long addr = ram.read64(descPtr);
            int len = ram.read32(descPtr + 8L);
            int flags = ram.read16(descPtr + 12L) & 0xFFFF;
            int next = ram.read16(descPtr + 14L) & 0xFFFF;
            chain.add(new Descriptor(addr, len, flags));
            if ((flags & VRING_DESC_F_NEXT) == 0) {
                break;
            }
            cur = next;
        }
        return chain;
    }

    private void pushUsed(VirtQueue q, int headIdx, int writtenBytes) throws TrapException {
        int usedSlot = q.lastUsedIdx % q.num;
        long usedElemAddr = q.usedAddr + 4L + (long) usedSlot * 8L;
        ram.write32(usedElemAddr, headIdx);
        ram.write32(usedElemAddr + 4L, writtenBytes);
        q.lastUsedIdx = (q.lastUsedIdx + 1) & 0xFFFF;
        ram.write16(q.usedAddr + 2L, q.lastUsedIdx);
    }

    private List<byte[]> processTxQueueLocked() {
        VirtQueue tx = queues[QUEUE_TX];
        if (!tx.ready || tx.num <= 0) {
            return null;
        }
        List<byte[]> chunks = null;
        boolean processedAny = false;
        try {
            int availIdx = ram.read16(tx.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(tx.num, 1);
            int processed = 0;
            while (tx.lastAvailIdx != availIdx && processed < maxIterations) {
                int ringSlot = tx.lastAvailIdx % tx.num;
                int headIdx = ram.read16(tx.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                tx.lastAvailIdx = (tx.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readDescriptorChain(tx, headIdx);
                int totalLen = 0;
                for (int i = 0; i < chain.size(); i++) {
                    Descriptor d = chain.get(i);
                    if ((d.flags & VRING_DESC_F_WRITE) != 0 || d.len <= 0) {
                        continue;
                    }
                    totalLen += Math.min(d.len, MAX_TX_CHUNK_BYTES - totalLen);
                    if (totalLen >= MAX_TX_CHUNK_BYTES) {
                        break;
                    }
                }
                if (totalLen > 0) {
                    byte[] raw = new byte[totalLen];
                    int pos = 0;
                    for (int i = 0; i < chain.size() && pos < totalLen; i++) {
                        Descriptor d = chain.get(i);
                        if ((d.flags & VRING_DESC_F_WRITE) != 0 || d.len <= 0) {
                            continue;
                        }
                        int take = Math.min(d.len, totalLen - pos);
                        byte[] part = ram.readBytes(d.addr, take);
                        System.arraycopy(part, 0, raw, pos, take);
                        pos += take;
                    }
                    hasTxActivity = true;
                    if (chunks == null) {
                        chunks = new ArrayList<byte[]>(4);
                    }
                    chunks.add(raw);
                }

                pushUsed(tx, headIdx, 0);
                processedAny = true;
                processed++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (processedAny) {
            interruptStatus |= VIRTIO_MMIO_INT_VRING;
            updateIrq();
        }
        return chunks;
    }

    private void flushPendingRxLocked() {
        VirtQueue rx = queues[QUEUE_RX];
        if (!rx.ready || rx.num <= 0 || rxCount <= 0) {
            return;
        }
        boolean deliveredAny = false;
        try {
            int availIdx = ram.read16(rx.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(rx.num, 1);
            int delivered = 0;
            while (rx.lastAvailIdx != availIdx && delivered < maxIterations && rxCount > 0) {
                int ringSlot = rx.lastAvailIdx % rx.num;
                int headIdx = ram.read16(rx.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                rx.lastAvailIdx = (rx.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readDescriptorChain(rx, headIdx);
                int totalWritten = 0;
                for (int i = 0; i < chain.size() && rxCount > 0; i++) {
                    Descriptor d = chain.get(i);
                    if ((d.flags & VRING_DESC_F_WRITE) == 0 || d.len <= 0) {
                        continue;
                    }
                    int count = Math.min(d.len, rxCount);
                    byte[] chunk = new byte[count];
                    for (int k = 0; k < count; k++) {
                        chunk[k] = (byte) dequeueRxLocked();
                    }
                    ram.writeBytes(d.addr, chunk);
                    totalWritten += count;
                }

                pushUsed(rx, headIdx, totalWritten);
                deliveredAny = true;
                delivered++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (deliveredAny) {
            interruptStatus |= VIRTIO_MMIO_INT_VRING;
            updateIrq();
        }
    }

    @Override
    public synchronized void reset() {
        status = 0;
        deviceFeaturesSel = 0;
        driverFeatures = 0L;
        driverFeaturesSel = 0;
        queueSel = 0;
        interruptStatus = 0;
        hasTxActivity = false;
        rxHead = 0;
        rxTail = 0;
        rxCount = 0;
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].reset();
        }
        updateIrq();
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_STATUS, status);
        nbt.setInteger(NBT_DEV_FEAT_SEL, deviceFeaturesSel);
        nbt.setLong(NBT_DRV_FEAT, driverFeatures);
        nbt.setInteger(NBT_DRV_FEAT_SEL, driverFeaturesSel);
        nbt.setInteger(NBT_QUEUE_SEL, queueSel);
        nbt.setInteger(NBT_IRQ_STATUS, interruptStatus);
        nbt.setInteger(NBT_CFG_GEN, configGeneration);
        nbt.setInteger(NBT_COLS, cols);
        nbt.setInteger(NBT_ROWS, rows);
        nbt.setBoolean(NBT_TX_ACTIVE, hasTxActivity);
        byte[] savedRx = new byte[rxCount];
        for (int i = 0; i < rxCount; i++) {
            savedRx[i] = rxBuf[(rxHead + i) % RX_BUFFER_SIZE];
        }
        nbt.setByteArray(NBT_RX_DATA, savedRx);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].save(nbt, i);
        }
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        reset();
        status = nbt.getInteger(NBT_STATUS) & 0xFF;
        deviceFeaturesSel = nbt.getInteger(NBT_DEV_FEAT_SEL);
        driverFeatures = nbt.getLong(NBT_DRV_FEAT);
        driverFeaturesSel = nbt.getInteger(NBT_DRV_FEAT_SEL);
        queueSel = nbt.getInteger(NBT_QUEUE_SEL);
        interruptStatus = nbt.getInteger(NBT_IRQ_STATUS);
        configGeneration = nbt.getInteger(NBT_CFG_GEN);
        if (nbt.hasKey(NBT_COLS)) {
            cols = Math.max(1, Math.min(nbt.getInteger(NBT_COLS), 0xFFFF));
        }
        if (nbt.hasKey(NBT_ROWS)) {
            rows = Math.max(1, Math.min(nbt.getInteger(NBT_ROWS), 0xFFFF));
        }
        hasTxActivity = nbt.getBoolean(NBT_TX_ACTIVE);
        byte[] savedRx = nbt.getByteArray(NBT_RX_DATA);
        if (savedRx != null) {
            for (int i = 0; i < savedRx.length; i++) {
                enqueueRxLocked(savedRx[i] & 0xFF);
            }
        }
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].load(nbt, i);
        }
        updateIrq();
    }
}
