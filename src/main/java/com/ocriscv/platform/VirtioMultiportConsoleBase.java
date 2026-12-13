package com.ocriscv.platform;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Reusable modern VirtIO-MMIO v2 Console ({@code device_id = 3}) multiport base engine supporting
 * {@link #VIRTIO_CONSOLE_F_MULTIPORT} ({@code /dev/vportXp0} raw 8-bit binary named ports via
 * {@code /sys/class/virtio-ports/vportXp0/name}) with zero TTY line discipline interference.
 *
 * <p>
 * Implements the complete VirtIO 1.0+ Section 5.3 controlq handshake
 * ({@code DEVICE_READY -> DEVICE_ADD -> PORT_READY -> PORT_NAME + PORT_OPEN(1)}) and notifies
 * subclasses on {@code PORT_OPEN(1)} / {@code PORT_OPEN(0)} for instant frame-parser reset and
 * orphan cleanup when a Linux guest process opens or closes the character device.
 *
 * <p>
 * Designed to be shared cleanly by both {@link VirtioGfxChannelDevice} ({@code 0x1000_F000}, IRQ 16,
 * {@code "org.ocriscv.gfx"}) and {@code VirtioOcBridgeDevice} ({@code 0x1000_D000}, IRQ 14,
 * {@code "org.ocriscv.bridge"}).
 */
public abstract class VirtioMultiportConsoleBase implements MmioDevice {

    public static final long SIZE = 0x1000L;

    public static final int MAGIC_VALUE = 0x7472_6976; // "virt"
    public static final int VERSION_MODERN = 2;
    public static final int DEVICE_ID_CONSOLE = 3;
    public static final int VENDOR_ID_QEMU = 0x554D_4551; // "QEMU"

    // VirtIO-Console multiport virtqueue indices (VirtIO 1.0+ Section 5.3.2, max_nr_ports = 1)
    public static final int QUEUE_PORT0_RX = 0; // receiveq(0): host -> guest data
    public static final int QUEUE_PORT0_TX = 1; // transmitq(0): guest -> host data
    public static final int QUEUE_CTRL_RX = 2; // control receiveq: host -> guest control messages
    public static final int QUEUE_CTRL_TX = 3; // control transmitq: guest -> host control messages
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
    public static final long REG_SHM_SEL = 0x0ACL;
    public static final long REG_SHM_LEN_LOW = 0x0B0L;
    public static final long REG_SHM_LEN_HIGH = 0x0B4L;
    public static final long REG_CONFIG_GENERATION = 0x0FCL;
    public static final long REG_CONFIG_BASE = 0x100L;

    // Feature bits
    public static final long VIRTIO_CONSOLE_F_MULTIPORT = 1L << 1;
    public static final long VIRTIO_F_VERSION_1 = 1L << 32;

    // Status & IRQ bits
    public static final int VIRTIO_CONFIG_S_DRIVER_OK = 0x04;
    public static final int VIRTIO_MMIO_INT_VRING = 1;
    public static final int VIRTIO_MMIO_INT_CONFIG = 2;

    // Virtqueue descriptor flags
    public static final int VRING_DESC_F_NEXT = 1;
    public static final int VRING_DESC_F_WRITE = 2;

    // VirtIO-Console control message events (VirtIO 1.0+ Section 5.3.6.2)
    public static final int CTRL_DEVICE_READY = 0;
    public static final int CTRL_DEVICE_ADD = 1;
    public static final int CTRL_DEVICE_REMOVE = 2;
    public static final int CTRL_PORT_READY = 3;
    public static final int CTRL_CONSOLE_PORT = 4;
    public static final int CTRL_RESIZE = 5;
    public static final int CTRL_PORT_OPEN = 6;
    public static final int CTRL_PORT_NAME = 7;

    public static final int CTRL_MSG_HDR_BYTES = 8;

    private static final int MAX_CTRL_QUEUE_MSGS = 64;
    private static final int MAX_CTRL_MSG_BYTES = 256;

    private static final String NBT_STATUS = "vmpStatus";
    private static final String NBT_DEV_FEAT_SEL = "vmpDevFeatSel";
    private static final String NBT_DRV_FEAT = "vmpDrvFeat";
    private static final String NBT_DRV_FEAT_SEL = "vmpDrvFeatSel";
    private static final String NBT_QUEUE_SEL = "vmpQueueSel";
    private static final String NBT_IRQ_STATUS = "vmpIrqStatus";
    private static final String NBT_CFG_GEN = "vmpCfgGen";
    private static final String NBT_DEV_READY = "vmpDevReady";
    private static final String NBT_PORT_READY = "vmpPortReady";
    private static final String NBT_HOST_OPEN = "vmpHostOpen";
    private static final String NBT_GUEST_OPEN = "vmpGuestOpen";
    private static final String NBT_PORT_AVAIL = "vmpPortAvail";
    private static final String NBT_PORT_ADDED = "vmpPortAdded";
    private static final String NBT_CTRL_RX = "vmpCtrlRx";
    private static final String NBT_PORT_RX = "vmpPortRx";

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
            String p = "vmpQ" + index + "_";
            nbt.setInteger(p + "num", num);
            nbt.setBoolean(p + "ready", ready);
            nbt.setLong(p + "desc", descAddr);
            nbt.setLong(p + "avail", availAddr);
            nbt.setLong(p + "used", usedAddr);
            nbt.setInteger(p + "lastAvail", lastAvailIdx);
            nbt.setInteger(p + "lastUsed", lastUsedIdx);
        }

        void load(NBTTagCompound nbt, int index) {
            String p = "vmpQ" + index + "_";
            num = nbt.getInteger(p + "num") & 0xFFFF;
            ready = nbt.getBoolean(p + "ready");
            descAddr = nbt.getLong(p + "desc");
            availAddr = nbt.getLong(p + "avail");
            usedAddr = nbt.getLong(p + "used");
            lastAvailIdx = nbt.getInteger(p + "lastAvail") & 0xFFFF;
            lastUsedIdx = nbt.getInteger(p + "lastUsed") & 0xFFFF;
        }
    }

    private static final class PendingRxChunk {

        final byte[] data;
        final boolean droppable;
        int offset;

        PendingRxChunk(byte[] data, boolean droppable) {
            this.data = data;
            this.droppable = droppable;
            this.offset = 0;
        }

        int remaining() {
            return data.length - offset;
        }
    }

    protected final RamMemory ram;
    protected final PlicDevice plic;
    private final long baseAddr;
    private final int irqNum;
    private final String portName;
    private final int maxTxChunkBytes;
    private final int maxRxQueueBytes;

    private final VirtQueue[] queues = new VirtQueue[NUM_QUEUES];
    private final Deque<byte[]> ctrlRxQueue = new ArrayDeque<byte[]>();
    private final Deque<PendingRxChunk> portRxQueue = new ArrayDeque<PendingRxChunk>();
    private int portRxQueuedBytes;

    private int status;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int interruptStatus;
    private int configGeneration;

    private boolean deviceReady;
    private boolean portReady;
    private boolean hostPortOpen;
    private boolean guestPortOpen;
    private boolean portAvailable = true;
    private boolean portAddedToGuest;

    protected VirtioMultiportConsoleBase(long baseAddr, int irqNum, String portName, RamMemory ram, PlicDevice plic,
        int maxTxChunkBytes, int maxRxQueueBytes) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        if (portName == null || portName.isEmpty()) {
            throw new IllegalArgumentException("portName must not be empty");
        }
        this.baseAddr = baseAddr;
        this.irqNum = irqNum;
        this.portName = portName;
        this.ram = ram;
        this.plic = plic;
        this.maxTxChunkBytes = Math.max(4096, maxTxChunkBytes);
        this.maxRxQueueBytes = Math.max(4096, maxRxQueueBytes);
        for (int i = 0; i < NUM_QUEUES; i++) {
            this.queues[i] = new VirtQueue();
        }
    }

    // -------------------------------------------------------------------------
    // Subclass lifecycle & binary payload callbacks (invoked outside transport lock)
    // -------------------------------------------------------------------------

    /** Invoked when guest transmits raw bytes on port 0 ({@code transmitq(0)}). */
    protected abstract void onPortTxBytes(byte[] bytes, int offset, int length);

    /** Invoked when guest userspace opens {@code /dev/vportXp0} ({@code PORT_OPEN=1}). */
    protected void onGuestPortOpen() {}

    /** Invoked when guest userspace closes {@code /dev/vportXp0} ({@code PORT_OPEN=0}). */
    protected void onGuestPortClose() {}

    /**
     * Invoked outside the transport lock when the host dynamically hot-removes port 0 via
     * {@link #setPortAvailable(boolean)} ({@code true -> false}). Defaults to {@link #onGuestPortClose()}.
     */
    protected void onPortRemoved() {
        onGuestPortClose();
    }

    /**
     * Invoked while holding the transport monitor ({@code synchronized (this)}) at the exact instant
     * {@code PORT_OPEN=0} clears {@code portRxQueue}. Subclasses MUST keep this lock-free and fast
     * (e.g. bumping an atomic session generation counter).
     */
    protected void onGuestPortCloseLocked() {}

    /** Invoked when the VirtIO device is reset via {@code REG_STATUS = 0} or {@link #reset()}. */
    protected void onDeviceReset() {}

    /**
     * Invoked while holding the transport monitor ({@code synchronized (this)}) at the exact instant
     * {@code resetTransportLocked()} clears transport state. Subclasses MUST keep this lock-free and fast.
     */
    protected void onDeviceResetLocked() {}

    /**
     * Invoked while holding the transport monitor ({@code synchronized (this)}) during RX flush when
     * port RX capacity may be available to promote subclass backpressure queues.
     *
     * @return {@code true} if one or more chunks were promoted into {@code portRxQueue}.
     */
    protected boolean onPortRxSpaceAvailableLocked() {
        return false;
    }

    // -------------------------------------------------------------------------
    // Accessors & host -> guest binary transmit
    // -------------------------------------------------------------------------

    @Override
    public long getBaseAddress() {
        return baseAddr;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public int getIrqNumber() {
        return irqNum;
    }

    public String getPortName() {
        return portName;
    }

    public synchronized boolean isDriverReady() {
        return (status & VIRTIO_CONFIG_S_DRIVER_OK) != 0 && queues[QUEUE_PORT0_RX].ready
            && queues[QUEUE_PORT0_RX].num > 0;
    }

    public synchronized boolean isDeviceReady() {
        return deviceReady;
    }

    public synchronized boolean isPortReady() {
        return portReady;
    }

    public synchronized boolean isHostPortOpen() {
        return hostPortOpen;
    }

    public synchronized boolean isGuestPortOpen() {
        return guestPortOpen;
    }

    public synchronized boolean isPortAvailable() {
        return portAvailable;
    }

    /**
     * Sets initial port availability before the guest boots (no controlq messages queued yet;
     * when {@code false}, {@code CTRL_DEVICE_READY} will withhold {@code CTRL_DEVICE_ADD} until
     * {@link #setPortAvailable(boolean)} transitions {@code false -> true}).
     */
    public synchronized void setInitialPortAvailable(boolean available) {
        this.portAvailable = available;
        if (!available) {
            this.portAddedToGuest = false;
            this.portReady = false;
            this.hostPortOpen = false;
            this.guestPortOpen = false;
        }
    }

    /** Dynamically hot-plugs or hot-unplugs port 0, flushing controlq immediately. */
    public void setPortAvailable(boolean available) {
        setPortAvailable(available, true);
    }

    /**
     * Dynamically hot-plugs ({@code false -> true}: {@code CTRL_DEVICE_ADD}) or hot-unplugs
     * ({@code true -> false}: {@code CTRL_PORT_OPEN(0)} + {@code CTRL_DEVICE_REMOVE}) port 0.
     * Pass {@code flushNow = false} from off-thread callers (such as the Minecraft server thread
     * when native RAM is active) and let {@link #poll()} flush controlq on the VM worker thread.
     */
    public void setPortAvailable(boolean available, boolean flushNow) {
        boolean notifyRemoved = false;
        synchronized (this) {
            if (this.portAvailable == available) {
                return;
            }
            this.portAvailable = available;
            if (available) {
                if (deviceReady && !portAddedToGuest) {
                    portAddedToGuest = true;
                    portReady = false;
                    hostPortOpen = false;
                    guestPortOpen = false;
                    enqueueCtrlRxLocked(buildCtrlMsg(0, CTRL_DEVICE_ADD, 0, null));
                    if (flushNow) {
                        flushCtrlRxLocked();
                    }
                }
            } else {
                boolean wasOpen = guestPortOpen || hostPortOpen;
                guestPortOpen = false;
                hostPortOpen = false;
                portReady = false;
                portRxQueue.clear();
                portRxQueuedBytes = 0;
                onGuestPortCloseLocked();
                if (deviceReady && portAddedToGuest) {
                    portAddedToGuest = false;
                    if (wasOpen) {
                        enqueueCtrlRxLocked(buildCtrlMsg(0, CTRL_PORT_OPEN, 0, null));
                    }
                    enqueueCtrlRxLocked(buildCtrlMsg(0, CTRL_DEVICE_REMOVE, 0, null));
                    if (flushNow) {
                        flushCtrlRxLocked();
                    }
                }
                notifyRemoved = true;
            }
        }
        if (notifyRemoved) {
            onPortRemoved();
        }
    }

    public synchronized int getInterruptStatus() {
        return interruptStatus;
    }

    public synchronized int getPendingPortRxBytes() {
        return portRxQueuedBytes;
    }

    protected int getMaxRxQueueBytes() {
        return maxRxQueueBytes;
    }

    public synchronized int getPendingCtrlRxCount() {
        return ctrlRxQueue.size();
    }

    /**
     * Enqueues a binary response/event payload on port 0 RX ({@code receiveq(0)}), flushes any
     * posted guest RX descriptors immediately, and raises the device PLIC IRQ.
     *
     * @return {@code true} if enqueued (or immediately delivered); {@code false} if RX queue full.
     */
    public synchronized boolean sendPortRxBytes(byte[] data) {
        return sendPortRxBytes(data, true);
    }

    /**
     * Enqueues a binary response/event payload on port 0 RX ({@code receiveq(0)}) without touching
     * guest RAM; call {@link #poll()} on the VM worker thread to flush descriptors and raise IRQ.
     */
    public synchronized boolean enqueuePortRxBytes(byte[] data) {
        return sendPortRxBytes(data, false);
    }

    /**
     * Enqueues a binary response/event payload on port 0 RX ({@code receiveq(0)}), optionally
     * flushing posted guest RX descriptors immediately when {@code flushNow} is {@code true}.
     *
     * @return {@code true} if enqueued (or immediately delivered); {@code false} if RX queue full.
     */
    public synchronized boolean sendPortRxBytes(byte[] data, boolean flushNow) {
        return sendPortRxBytesLocked(data, flushNow, false);
    }

    /**
     * Transport-locked helper allowing subclasses to enqueue droppable (best-effort async event) or
     * non-droppable (RPC reply) frames atomically under {@code synchronized (this)}.
     */
    protected boolean sendPortRxBytesLocked(byte[] data, boolean flushNow, boolean droppable) {
        if (data == null || data.length == 0) {
            return true;
        }
        if (flushNow && portRxQueuedBytes + data.length > maxRxQueueBytes) {
            flushPortRxLocked();
        }
        if (portRxQueuedBytes + data.length > maxRxQueueBytes) {
            return false;
        }
        portRxQueue.addLast(new PendingRxChunk(data, droppable));
        portRxQueuedBytes += data.length;
        if (flushNow) {
            flushPortRxLocked();
        }
        return true;
    }

    /**
     * Evicts completely unsent ({@code offset == 0}) droppable RX chunks to free space for a
     * non-droppable reply of {@code bytesNeeded} bytes (never splitting a partially delivered frame).
     * Must be invoked while holding {@code synchronized (this)}.
     *
     * @return number of droppable chunks evicted.
     */
    protected int evictDroppablePortRxLocked(int bytesNeeded) {
        if (bytesNeeded <= 0 || portRxQueuedBytes + bytesNeeded <= maxRxQueueBytes) {
            return 0;
        }
        int evicted = 0;
        Iterator<PendingRxChunk> it = portRxQueue.iterator();
        while (it.hasNext() && portRxQueuedBytes + bytesNeeded > maxRxQueueBytes) {
            PendingRxChunk chunk = it.next();
            if (chunk.droppable && chunk.offset == 0) {
                it.remove();
                portRxQueuedBytes -= chunk.data.length;
                evicted++;
            }
        }
        return evicted;
    }

    /** Flushes pending port 0 RX chunks while already holding {@code synchronized (this)}. */
    protected void flushPortRxDirectLocked() {
        flushPortRxLocked();
    }

    /**
     * Flushes any pending controlq and port 0 RX frames into posted guest virtqueue buffers and
     * asserts the PLIC IRQ (must be invoked on the VM worker thread when native RAM is active).
     */
    public synchronized void poll() {
        flushCtrlRxLocked();
        flushPortRxLocked();
    }

    /** Drops any buffered unread port RX bytes (e.g. on guest port close / frame reset). */
    public synchronized void clearPendingPortRx() {
        portRxQueue.clear();
        portRxQueuedBytes = 0;
    }

    // -------------------------------------------------------------------------
    // VirtIO-MMIO v2 registers
    // -------------------------------------------------------------------------

    private long getDeviceFeatures() {
        return VIRTIO_F_VERSION_1 | VIRTIO_CONSOLE_F_MULTIPORT;
    }

    private void updateIrqLocked() {
        if (plic != null) {
            plic.setIrqLevel(irqNum, interruptStatus != 0);
        }
    }

    private VirtQueue selectedQueueLocked() {
        if (queueSel >= 0 && queueSel < NUM_QUEUES) {
            return queues[queueSel];
        }
        return null;
    }

    private static int readConfigByte(int cfgOff) {
        // struct virtio_console_config: le16 cols(0), le16 rows(0), le32 max_nr_ports(1), le32 emerg_wr(0)
        if (cfgOff == 4) {
            return 1; // max_nr_ports = 1
        }
        return 0;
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
            return selectedQueueLocked() != null ? QUEUE_NUM_MAX : 0;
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
        if (offset == REG_QUEUE_DESC_LOW) {
            VirtQueue q = selectedQueueLocked();
            return q != null ? (int) q.descAddr : 0;
        }
        if (offset == REG_QUEUE_DESC_HIGH) {
            VirtQueue q = selectedQueueLocked();
            return q != null ? (int) (q.descAddr >>> 32) : 0;
        }
        if (offset == REG_QUEUE_DRIVER_LOW) {
            VirtQueue q = selectedQueueLocked();
            return q != null ? (int) q.availAddr : 0;
        }
        if (offset == REG_QUEUE_DRIVER_HIGH) {
            VirtQueue q = selectedQueueLocked();
            return q != null ? (int) (q.availAddr >>> 32) : 0;
        }
        if (offset == REG_QUEUE_DEVICE_LOW) {
            VirtQueue q = selectedQueueLocked();
            return q != null ? (int) q.usedAddr : 0;
        }
        if (offset == REG_QUEUE_DEVICE_HIGH) {
            VirtQueue q = selectedQueueLocked();
            return q != null ? (int) (q.usedAddr >>> 32) : 0;
        }
        if (offset == REG_SHM_LEN_LOW || offset == REG_SHM_LEN_HIGH) {
            return -1;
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
        if (offset < REG_CONFIG_BASE) {
            write32(offset & ~3L, value & 0xFF);
        }
    }

    @Override
    public void write16(long offset, int value) {
        if (offset < REG_CONFIG_BASE) {
            write32(offset & ~3L, value & 0xFFFF);
        }
    }

    @Override
    public void write32(long offset, int value) {
        List<byte[]> portTxChunks = null;
        List<Integer> openEvents = null;
        boolean didReset = false;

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
                VirtQueue q = selectedQueueLocked();
                if (q != null) {
                    q.num = Math.min(value & 0xFFFF, QUEUE_NUM_MAX);
                }
            } else if (offset == REG_QUEUE_READY) {
                VirtQueue q = selectedQueueLocked();
                if (q != null) {
                    q.ready = (value & 1) != 0;
                    if (!q.ready) {
                        q.lastAvailIdx = 0;
                        q.lastUsedIdx = 0;
                    }
                }
            } else if (offset == REG_QUEUE_NOTIFY) {
                if (value == QUEUE_PORT0_TX) {
                    portTxChunks = processPortTxLocked();
                } else if (value == QUEUE_PORT0_RX) {
                    flushPortRxLocked();
                } else if (value == QUEUE_CTRL_TX) {
                    openEvents = processCtrlTxLocked();
                } else if (value == QUEUE_CTRL_RX) {
                    flushCtrlRxLocked();
                }
            } else if (offset == REG_INTERRUPT_ACK) {
                interruptStatus &= ~value;
                updateIrqLocked();
            } else if (offset == REG_STATUS) {
                if (value == 0) {
                    resetTransportLocked();
                    didReset = true;
                } else {
                    status = value & 0xFF;
                    if ((status & VIRTIO_CONFIG_S_DRIVER_OK) != 0) {
                        flushCtrlRxLocked();
                        flushPortRxLocked();
                    }
                }
            } else if (offset == REG_QUEUE_DESC_LOW) {
                VirtQueue q = selectedQueueLocked();
                if (q != null) {
                    q.descAddr = (q.descAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                }
            } else if (offset == REG_QUEUE_DESC_HIGH) {
                VirtQueue q = selectedQueueLocked();
                if (q != null) {
                    q.descAddr = (q.descAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                }
            } else if (offset == REG_QUEUE_DRIVER_LOW) {
                VirtQueue q = selectedQueueLocked();
                if (q != null) {
                    q.availAddr = (q.availAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                }
            } else if (offset == REG_QUEUE_DRIVER_HIGH) {
                VirtQueue q = selectedQueueLocked();
                if (q != null) {
                    q.availAddr = (q.availAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                }
            } else if (offset == REG_QUEUE_DEVICE_LOW) {
                VirtQueue q = selectedQueueLocked();
                if (q != null) {
                    q.usedAddr = (q.usedAddr & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
                }
            } else if (offset == REG_QUEUE_DEVICE_HIGH) {
                VirtQueue q = selectedQueueLocked();
                if (q != null) {
                    q.usedAddr = (q.usedAddr & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
                }
            }
        }

        if (didReset) {
            onDeviceReset();
            return;
        }
        if (openEvents != null) {
            for (int i = 0; i < openEvents.size(); i++) {
                if (openEvents.get(i)
                    .intValue() != 0) {
                    onGuestPortOpen();
                } else {
                    onGuestPortClose();
                }
            }
        }
        if (portTxChunks != null) {
            for (int i = 0; i < portTxChunks.size(); i++) {
                byte[] chunk = portTxChunks.get(i);
                onPortTxBytes(chunk, 0, chunk.length);
            }
            synchronized (this) {
                flushPortRxLocked();
            }
        }
    }

    @Override
    public void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    // -------------------------------------------------------------------------
    // VirtQueue & Multiport Controlq Engine
    // -------------------------------------------------------------------------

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

    private List<Integer> processCtrlTxLocked() {
        VirtQueue q = queues[QUEUE_CTRL_TX];
        if (!q.ready || q.num <= 0) {
            return null;
        }
        List<Integer> openEvents = null;
        boolean processedAny = false;
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(q.num, 1);
            int processed = 0;
            while (q.lastAvailIdx != availIdx && processed < maxIterations) {
                int ringSlot = q.lastAvailIdx % q.num;
                int headIdx = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readDescriptorChain(q, headIdx);
                byte[] msg = readChainReadableBytes(chain, MAX_CTRL_MSG_BYTES);
                if (msg.length >= CTRL_MSG_HDR_BYTES) {
                    int portId = getLe32(msg, 0);
                    int event = getLe16(msg, 4);
                    int val = getLe16(msg, 6);
                    Integer openEvt = handleCtrlMessageLocked(portId, event, val);
                    if (openEvt != null) {
                        if (openEvents == null) {
                            openEvents = new ArrayList<Integer>(2);
                        }
                        openEvents.add(openEvt);
                    }
                }
                pushUsed(q, headIdx, 0);
                processedAny = true;
                processed++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (processedAny) {
            interruptStatus |= VIRTIO_MMIO_INT_VRING;
            updateIrqLocked();
        }
        flushCtrlRxLocked();
        return openEvents;
    }

    private Integer handleCtrlMessageLocked(int portId, int event, int val) {
        if (event == CTRL_DEVICE_READY) {
            if (val != 0) {
                deviceReady = true;
                if (portAvailable && !portAddedToGuest) {
                    portAddedToGuest = true;
                    enqueueCtrlRxLocked(buildCtrlMsg(0, CTRL_DEVICE_ADD, 0, null));
                }
            }
            return null;
        }
        if (event == CTRL_PORT_READY) {
            if (portId == 0 && val != 0 && portAvailable && portAddedToGuest) {
                portReady = true;
                byte[] nameAscii = portName.getBytes(StandardCharsets.UTF_8);
                byte[] nameNul = new byte[nameAscii.length + 1];
                System.arraycopy(nameAscii, 0, nameNul, 0, nameAscii.length);
                enqueueCtrlRxLocked(buildCtrlMsg(0, CTRL_PORT_NAME, 1, nameNul));
                hostPortOpen = true;
                enqueueCtrlRxLocked(buildCtrlMsg(0, CTRL_PORT_OPEN, 1, null));
            }
            return null;
        }
        if (event == CTRL_PORT_OPEN && portId == 0) {
            if (val != 0 && portAvailable && portAddedToGuest) {
                guestPortOpen = true;
                return Integer.valueOf(1);
            } else {
                guestPortOpen = false;
                portRxQueue.clear();
                portRxQueuedBytes = 0;
                onGuestPortCloseLocked();
                return Integer.valueOf(0);
            }
        }
        return null;
    }

    private void enqueueCtrlRxLocked(byte[] msg) {
        if (msg == null || msg.length == 0 || ctrlRxQueue.size() >= MAX_CTRL_QUEUE_MSGS) {
            return;
        }
        ctrlRxQueue.addLast(msg);
    }

    private void flushCtrlRxLocked() {
        VirtQueue q = queues[QUEUE_CTRL_RX];
        if (!q.ready || q.num <= 0 || ctrlRxQueue.isEmpty()) {
            return;
        }
        boolean deliveredAny = false;
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(q.num, 1);
            int delivered = 0;
            while (q.lastAvailIdx != availIdx && delivered < maxIterations && !ctrlRxQueue.isEmpty()) {
                int ringSlot = q.lastAvailIdx % q.num;
                int headIdx = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readDescriptorChain(q, headIdx);
                byte[] msg = ctrlRxQueue.pollFirst();
                int written = writeChainWritableBytes(chain, msg, 0, msg.length);
                pushUsed(q, headIdx, written);
                deliveredAny = true;
                delivered++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (deliveredAny) {
            interruptStatus |= VIRTIO_MMIO_INT_VRING;
            updateIrqLocked();
        }
    }

    private List<byte[]> processPortTxLocked() {
        VirtQueue q = queues[QUEUE_PORT0_TX];
        if (!q.ready || q.num <= 0) {
            return null;
        }
        List<byte[]> chunks = null;
        boolean processedAny = false;
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(q.num, 1);
            int processed = 0;
            while (q.lastAvailIdx != availIdx && processed < maxIterations) {
                int ringSlot = q.lastAvailIdx % q.num;
                int headIdx = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readDescriptorChain(q, headIdx);
                byte[] raw = readChainReadableBytes(chain, maxTxChunkBytes);
                if (raw.length > 0) {
                    if (chunks == null) {
                        chunks = new ArrayList<byte[]>(4);
                    }
                    chunks.add(raw);
                }
                pushUsed(q, headIdx, 0);
                processedAny = true;
                processed++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (processedAny) {
            interruptStatus |= VIRTIO_MMIO_INT_VRING;
            updateIrqLocked();
        }
        return chunks;
    }

    private void flushPortRxLocked() {
        VirtQueue q = queues[QUEUE_PORT0_RX];
        if (!q.ready || q.num <= 0) {
            return;
        }
        onPortRxSpaceAvailableLocked();
        if (portRxQueue.isEmpty()) {
            return;
        }
        boolean deliveredAny = false;
        try {
            int availIdx = ram.read16(q.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(q.num, 1);
            int delivered = 0;
            while (q.lastAvailIdx != availIdx && delivered < maxIterations) {
                if (portRxQueue.isEmpty() && !onPortRxSpaceAvailableLocked()) {
                    break;
                }
                if (portRxQueue.isEmpty()) {
                    break;
                }
                int ringSlot = q.lastAvailIdx % q.num;
                int headIdx = ram.read16(q.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                q.lastAvailIdx = (q.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readDescriptorChain(q, headIdx);
                int totalWritten = 0;
                for (int i = 0; i < chain.size() && !portRxQueue.isEmpty(); i++) {
                    Descriptor d = chain.get(i);
                    if ((d.flags & VRING_DESC_F_WRITE) == 0 || d.len <= 0) {
                        continue;
                    }
                    int descPos = 0;
                    while (descPos < d.len && !portRxQueue.isEmpty()) {
                        PendingRxChunk head = portRxQueue.peekFirst();
                        int take = Math.min(d.len - descPos, head.remaining());
                        ram.writeBytes(d.addr + (long) descPos, head.data, head.offset, take);
                        head.offset += take;
                        descPos += take;
                        totalWritten += take;
                        portRxQueuedBytes -= take;
                        if (head.remaining() <= 0) {
                            portRxQueue.pollFirst();
                        }
                    }
                }
                pushUsed(q, headIdx, totalWritten);
                deliveredAny = true;
                delivered++;
                onPortRxSpaceAvailableLocked();
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (deliveredAny) {
            interruptStatus |= VIRTIO_MMIO_INT_VRING;
            updateIrqLocked();
        }
    }

    private byte[] readChainReadableBytes(List<Descriptor> chain, int maxBytes) throws TrapException {
        int totalLen = 0;
        for (int i = 0; i < chain.size(); i++) {
            Descriptor d = chain.get(i);
            if ((d.flags & VRING_DESC_F_WRITE) != 0 || d.len <= 0) {
                continue;
            }
            totalLen += Math.min(d.len, maxBytes - totalLen);
            if (totalLen >= maxBytes) {
                break;
            }
        }
        if (totalLen <= 0) {
            return new byte[0];
        }
        byte[] raw = new byte[totalLen];
        int pos = 0;
        for (int i = 0; i < chain.size() && pos < totalLen; i++) {
            Descriptor d = chain.get(i);
            if ((d.flags & VRING_DESC_F_WRITE) != 0 || d.len <= 0) {
                continue;
            }
            int take = Math.min(d.len, totalLen - pos);
            ram.readBytes(d.addr, raw, pos, take);
            pos += take;
        }
        return raw;
    }

    private int writeChainWritableBytes(List<Descriptor> chain, byte[] src, int srcOff, int srcLen)
        throws TrapException {
        if (src == null || srcLen <= 0) {
            return 0;
        }
        int written = 0;
        for (int i = 0; i < chain.size() && written < srcLen; i++) {
            Descriptor d = chain.get(i);
            if ((d.flags & VRING_DESC_F_WRITE) == 0 || d.len <= 0) {
                continue;
            }
            int take = Math.min(d.len, srcLen - written);
            ram.writeBytes(d.addr, src, srcOff + written, take);
            written += take;
        }
        return written;
    }

    public static byte[] buildCtrlMsg(int portId, int event, int value, byte[] extraPayload) {
        int extraLen = (extraPayload != null) ? extraPayload.length : 0;
        byte[] msg = new byte[CTRL_MSG_HDR_BYTES + extraLen];
        putLe32(msg, 0, portId);
        putLe16(msg, 4, event);
        putLe16(msg, 6, value);
        if (extraLen > 0) {
            System.arraycopy(extraPayload, 0, msg, CTRL_MSG_HDR_BYTES, extraLen);
        }
        return msg;
    }

    // -------------------------------------------------------------------------
    // Reset & NBT persistence
    // -------------------------------------------------------------------------

    private void resetTransportLocked() {
        status = 0;
        deviceFeaturesSel = 0;
        driverFeatures = 0L;
        driverFeaturesSel = 0;
        queueSel = 0;
        interruptStatus = 0;
        deviceReady = false;
        portReady = false;
        hostPortOpen = false;
        guestPortOpen = false;
        portAddedToGuest = false;
        ctrlRxQueue.clear();
        portRxQueue.clear();
        portRxQueuedBytes = 0;
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].reset();
        }
        onDeviceResetLocked();
        updateIrqLocked();
    }

    @Override
    public void reset() {
        synchronized (this) {
            resetTransportLocked();
        }
        onDeviceReset();
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        if (nbt == null) {
            return;
        }
        nbt.setInteger(NBT_STATUS, status);
        nbt.setInteger(NBT_DEV_FEAT_SEL, deviceFeaturesSel);
        nbt.setLong(NBT_DRV_FEAT, driverFeatures);
        nbt.setInteger(NBT_DRV_FEAT_SEL, driverFeaturesSel);
        nbt.setInteger(NBT_QUEUE_SEL, queueSel);
        nbt.setInteger(NBT_IRQ_STATUS, interruptStatus);
        nbt.setInteger(NBT_CFG_GEN, configGeneration);
        nbt.setBoolean(NBT_DEV_READY, deviceReady);
        nbt.setBoolean(NBT_PORT_READY, portReady);
        nbt.setBoolean(NBT_HOST_OPEN, hostPortOpen);
        nbt.setBoolean(NBT_GUEST_OPEN, guestPortOpen);
        nbt.setBoolean(NBT_PORT_AVAIL, portAvailable);
        nbt.setBoolean(NBT_PORT_ADDED, portAddedToGuest);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].save(nbt, i);
        }

        NBTTagList ctrlList = new NBTTagList();
        for (byte[] msg : ctrlRxQueue) {
            NBTTagCompound ct = new NBTTagCompound();
            ct.setByteArray("d", msg);
            ctrlList.appendTag(ct);
        }
        nbt.setTag(NBT_CTRL_RX, ctrlList);

        NBTTagList portList = new NBTTagList();
        for (PendingRxChunk chunk : portRxQueue) {
            int rem = chunk.remaining();
            if (rem > 0) {
                byte[] copy = new byte[rem];
                System.arraycopy(chunk.data, chunk.offset, copy, 0, rem);
                NBTTagCompound pt = new NBTTagCompound();
                pt.setByteArray("d", copy);
                if (chunk.droppable) {
                    pt.setBoolean("dr", true);
                }
                portList.appendTag(pt);
            }
        }
        nbt.setTag(NBT_PORT_RX, portList);
    }

    @Override
    public void load(NBTTagCompound nbt) {
        synchronized (this) {
            loadTransportLocked(nbt);
        }
        onDeviceReset();
    }

    private void loadTransportLocked(NBTTagCompound nbt) {
        resetTransportLocked();
        if (nbt == null) {
            return;
        }
        status = nbt.getInteger(NBT_STATUS) & 0xFF;
        deviceFeaturesSel = nbt.getInteger(NBT_DEV_FEAT_SEL);
        driverFeatures = nbt.getLong(NBT_DRV_FEAT);
        driverFeaturesSel = nbt.getInteger(NBT_DRV_FEAT_SEL);
        queueSel = nbt.getInteger(NBT_QUEUE_SEL);
        interruptStatus = nbt.getInteger(NBT_IRQ_STATUS);
        configGeneration = nbt.getInteger(NBT_CFG_GEN);
        deviceReady = nbt.getBoolean(NBT_DEV_READY);
        portReady = nbt.getBoolean(NBT_PORT_READY);
        hostPortOpen = nbt.getBoolean(NBT_HOST_OPEN);
        guestPortOpen = nbt.getBoolean(NBT_GUEST_OPEN);
        portAvailable = !nbt.hasKey(NBT_PORT_AVAIL) || nbt.getBoolean(NBT_PORT_AVAIL);
        portAddedToGuest = nbt.hasKey(NBT_PORT_ADDED) ? nbt.getBoolean(NBT_PORT_ADDED) : (deviceReady && portAvailable);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].load(nbt, i);
        }
        if (nbt.hasKey(NBT_CTRL_RX)) {
            NBTTagList ctrlList = nbt.getTagList(NBT_CTRL_RX, 10);
            for (int i = 0; i < ctrlList.tagCount() && ctrlRxQueue.size() < MAX_CTRL_QUEUE_MSGS; i++) {
                byte[] d = ctrlList.getCompoundTagAt(i)
                    .getByteArray("d");
                if (d != null && d.length > 0) {
                    ctrlRxQueue.addLast(d);
                }
            }
        }
        if (nbt.hasKey(NBT_PORT_RX)) {
            NBTTagList portList = nbt.getTagList(NBT_PORT_RX, 10);
            for (int i = 0; i < portList.tagCount(); i++) {
                NBTTagCompound pt = portList.getCompoundTagAt(i);
                byte[] d = pt.getByteArray("d");
                if (d != null && d.length > 0 && portRxQueuedBytes + d.length <= maxRxQueueBytes) {
                    portRxQueue.addLast(new PendingRxChunk(d, pt.getBoolean("dr")));
                    portRxQueuedBytes += d.length;
                }
            }
        }
        updateIrqLocked();
    }

    // -------------------------------------------------------------------------
    // Little-endian helpers
    // -------------------------------------------------------------------------

    protected static int getLe16(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
    }

    protected static int getLe32(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16)
            | ((buf[off + 3] & 0xFF) << 24);
    }

    protected static void putLe16(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
    }

    protected static void putLe32(byte[] dst, int off, int val) {
        dst[off] = (byte) (val & 0xFF);
        dst[off + 1] = (byte) ((val >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((val >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }

    protected static void putLe64(byte[] dst, int off, long val) {
        putLe32(dst, off, (int) val);
        putLe32(dst, off + 4, (int) (val >>> 32));
    }
}
