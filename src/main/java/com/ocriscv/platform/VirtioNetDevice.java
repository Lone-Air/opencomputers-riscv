package com.ocriscv.platform;

import java.io.Closeable;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Modern VirtIO-MMIO v2 Network Device ({@code virtio-net}) compatible with QEMU {@code virt}
 * and Linux {@code virtio_mmio} + {@code virtio_net} drivers.
 *
 * <p>
 * Mapped at {@code 0x10009000} (size {@code 0x1000}) with dedicated PLIC IRQ {@code 9}
 * (avoiding collision with {@link VirtioBlockDevice} slots {@code 0..7} at IRQs {@code 1..8}
 * and {@link Uart16550Device} at IRQ {@code 10}).
 */
public final class VirtioNetDevice implements MmioDevice, Closeable {

    public static final long BASE_ADDR = 0x1000_9000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 9;

    public static final int MAGIC_VALUE = 0x7472_6976; // "virt"
    public static final int VERSION_MODERN = 2;
    public static final int DEVICE_ID_NET = 1;
    public static final int VENDOR_ID_QEMU = 0x554D_4551; // "QEMU"

    public static final int QUEUE_RX = 0;
    public static final int QUEUE_TX = 1;
    public static final int NUM_QUEUES = 2;
    public static final int QUEUE_NUM_MAX = 256;

    /** Standard VirtIO 1.0+ {@code struct virtio_net_hdr_v1} size in bytes. */
    public static final int VIRTIO_NET_HDR_SIZE = 12;

    /** Link-up status bit in {@code virtio_net_config.status}. */
    public static final int VIRTIO_NET_S_LINK_UP = 1;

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

    // Feature bits
    public static final long VIRTIO_NET_F_MAC = 1L << 5;
    public static final long VIRTIO_NET_F_STATUS = 1L << 16;
    public static final long VIRTIO_F_VERSION_1 = 1L << 32;

    // Virtqueue descriptor flags
    public static final int VRING_DESC_F_NEXT = 1;
    public static final int VRING_DESC_F_WRITE = 2;

    /** Default guest Ethernet MAC address ({@code 52:54:00:12:34:56}). */
    public static final byte[] DEFAULT_MAC = new byte[] { 0x52, 0x54, 0x00, 0x12, 0x34, 0x56 };

    private static final int MAX_TX_PACKET_BYTES = VIRTIO_NET_HDR_SIZE + 65536;
    private static final byte[] ZERO_HDR = new byte[VIRTIO_NET_HDR_SIZE];

    private static final String NBT_STATUS = "vnetStatus";
    private static final String NBT_DEV_FEAT_SEL = "vnetDevFeatSel";
    private static final String NBT_DRV_FEAT = "vnetDrvFeat";
    private static final String NBT_DRV_FEAT_SEL = "vnetDrvFeatSel";
    private static final String NBT_QUEUE_SEL = "vnetQueueSel";
    private static final String NBT_IRQ_STATUS = "vnetIrqStatus";
    private static final String NBT_CFG_GEN = "vnetCfgGen";
    private static final String NBT_MAC = "vnetMac";
    private static final String NBT_LINK_UP = "vnetLinkUp";

    /**
     * Network backend interface connecting {@link VirtioNetDevice} Ethernet frames to a
     * host network stack (such as {@link com.ocriscv.net.UserModeNetStack}) or test harness.
     */
    public interface NetBackend extends Closeable {

        /** Handles a raw Ethernet II frame transmitted by the guest (without the 12-byte VirtIO header). */
        void onGuestTxFrame(byte[] frame);

        /** Performs non-blocking I/O polling (draining sockets, timers, DNS completions). */
        void poll();

        /** Returns {@code true} if at least one host-to-guest Ethernet frame is ready for RX delivery. */
        boolean hasPendingRxFrame();

        /** Removes and returns the next host-to-guest Ethernet frame, or {@code null} if none is queued. */
        byte[] pollRxFrame();

        /** Resets transient connection state when the guest resets the NIC. */
        void reset();

        /** Tears down active external sockets when host network access is revoked (e.g. Internet Card removed). */
        default void revokeExternalAccess() {}

        /** Re-enables external socket access when an Internet Card is hot-inserted. */
        default void enableExternalAccess() {}

        @Override
        void close();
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
            String p = "vnetQ" + index + "_";
            nbt.setInteger(p + "num", num);
            nbt.setBoolean(p + "ready", ready);
            nbt.setLong(p + "desc", descAddr);
            nbt.setLong(p + "avail", availAddr);
            nbt.setLong(p + "used", usedAddr);
            nbt.setInteger(p + "lastAvail", lastAvailIdx);
            nbt.setInteger(p + "lastUsed", lastUsedIdx);
        }

        void load(NBTTagCompound nbt, int index) {
            String p = "vnetQ" + index + "_";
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
    private final byte[] mac = new byte[6];
    private final VirtQueue[] queues = new VirtQueue[NUM_QUEUES];

    private NetBackend backend;
    private boolean linkUp = true;
    private boolean closed;

    private int status;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int interruptStatus;
    private int configGeneration;

    public VirtioNetDevice(RamMemory ram, PlicDevice plic, NetBackend backend) {
        this(ram, plic, backend, DEFAULT_MAC);
    }

    public VirtioNetDevice(RamMemory ram, PlicDevice plic, NetBackend backend, byte[] macAddress) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        this.plic = plic;
        this.backend = backend;
        if (macAddress != null && macAddress.length == 6) {
            System.arraycopy(macAddress, 0, this.mac, 0, 6);
        } else {
            System.arraycopy(DEFAULT_MAC, 0, this.mac, 0, 6);
        }
        for (int i = 0; i < NUM_QUEUES; i++) {
            this.queues[i] = new VirtQueue();
        }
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

    public synchronized byte[] getMacAddress() {
        return Arrays.copyOf(mac, 6);
    }

    public synchronized NetBackend getBackend() {
        return backend;
    }

    /**
     * Sets initial link state at VM boot before guest drivers probe the NIC (does not raise a
     * spurious configuration-change interrupt).
     */
    public synchronized void initLinkUp(boolean up) {
        this.linkUp = up;
    }

    public synchronized void setLinkUp(boolean up) {
        if (this.linkUp != up) {
            this.linkUp = up;
            this.configGeneration++;
            this.interruptStatus |= 2; // Configuration change notification
            updateIrq();
        }
    }

    /**
     * Updates link state and, when external access is disabled (e.g. OpenComputers Internet Card
     * removed), immediately tears down active backend sockets under the device lock and flushes
     * any resulting TCP RST frames to the guest RX ring.
     */
    public synchronized void setExternalAccessEnabled(boolean enabled) {
        setExternalAccessEnabled(enabled, true);
    }

    /**
     * Updates link state and backend external access policy, optionally deferring guest-RAM RX
     * ring DMA (passing {@code flushRxNow = false} from the Minecraft server thread when native
     * RAM is active so the VM worker thread's {@link #poll()} flushes queued RST frames safely).
     */
    public synchronized void setExternalAccessEnabled(boolean enabled, boolean flushRxNow) {
        setLinkUp(enabled);
        if (backend != null && !closed) {
            if (!enabled) {
                backend.revokeExternalAccess();
                if (flushRxNow) {
                    flushPendingRx();
                }
            } else {
                backend.enableExternalAccess();
            }
        }
    }

    public synchronized boolean isLinkUp() {
        return linkUp && backend != null && !closed;
    }

    private long getDeviceFeatures() {
        return VIRTIO_F_VERSION_1 | VIRTIO_NET_F_MAC | VIRTIO_NET_F_STATUS;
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
        if (cfgOff >= 0 && cfgOff < 6) {
            return mac[cfgOff] & 0xFF;
        }
        int linkStatus = isLinkUp() ? VIRTIO_NET_S_LINK_UP : 0;
        if (cfgOff == 6) {
            return linkStatus & 0xFF;
        }
        if (cfgOff == 7) {
            return (linkStatus >>> 8) & 0xFF;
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
            return backend != null ? DEVICE_ID_NET : 0;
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
    public synchronized void write8(long offset, int value) {
        // VirtIO-MMIO control registers are 32-bit; config space is read-only.
    }

    @Override
    public synchronized void write16(long offset, int value) {
        // VirtIO-MMIO control registers are 32-bit.
    }

    @Override
    public synchronized void write32(long offset, int value) {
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
                processTxQueue();
                flushPendingRx();
            } else if (value == QUEUE_RX) {
                flushPendingRx();
            }
        } else if (offset == REG_INTERRUPT_ACK) {
            interruptStatus &= ~value;
            updateIrq();
        } else if (offset == REG_STATUS) {
            if (value == 0) {
                reset();
            } else {
                status = value & 0xFF;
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

    @Override
    public synchronized void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    /**
     * Non-blocking poll invoked periodically from the machine execution loop to drain
     * host NIO sockets / DNS completions and inject incoming Ethernet frames into RX Queue 0.
     */
    public synchronized void poll() {
        if (closed || backend == null) {
            return;
        }
        backend.poll();
        flushPendingRx();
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

    private void processTxQueue() {
        VirtQueue tx = queues[QUEUE_TX];
        if (closed || !tx.ready || tx.num <= 0 || backend == null) {
            return;
        }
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
                long totalLen = 0L;
                boolean oversized = false;
                for (int i = 0; i < chain.size(); i++) {
                    Descriptor d = chain.get(i);
                    if ((d.flags & VRING_DESC_F_WRITE) != 0 || d.len == 0) {
                        continue;
                    }
                    long dLen = d.len & 0xFFFF_FFFFL;
                    if (dLen > (long) MAX_TX_PACKET_BYTES - totalLen) {
                        oversized = true;
                        break;
                    }
                    totalLen += dLen;
                }

                if (!oversized && totalLen > VIRTIO_NET_HDR_SIZE) {
                    int frameTotalLen = (int) totalLen;
                    byte[] raw = new byte[frameTotalLen];
                    int pos = 0;
                    for (int i = 0; i < chain.size(); i++) {
                        Descriptor d = chain.get(i);
                        if ((d.flags & VRING_DESC_F_WRITE) != 0 || d.len == 0) {
                            continue;
                        }
                        ram.readBytes(d.addr, raw, pos, d.len);
                        pos += d.len;
                    }
                    byte[] ethFrame = Arrays.copyOfRange(raw, VIRTIO_NET_HDR_SIZE, frameTotalLen);
                    try {
                        backend.onGuestTxFrame(ethFrame);
                    } catch (RuntimeException ignored) {
                        // Defensively isolate malformed guest frame processing so the VM cannot crash.
                    }
                }

                pushUsed(tx, headIdx, 0);
                processedAny = true;
                processed++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (processedAny) {
            interruptStatus |= 1;
            updateIrq();
        }
    }

    private void flushPendingRx() {
        VirtQueue rx = queues[QUEUE_RX];
        if (closed || !rx.ready || rx.num <= 0 || backend == null || !backend.hasPendingRxFrame()) {
            return;
        }
        boolean deliveredAny = false;
        try {
            int availIdx = ram.read16(rx.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(rx.num, 1);
            int delivered = 0;
            while (rx.lastAvailIdx != availIdx && delivered < maxIterations && backend.hasPendingRxFrame()) {
                byte[] frame = backend.pollRxFrame();
                if (frame == null) {
                    break;
                }
                int ringSlot = rx.lastAvailIdx % rx.num;
                int headIdx = ram.read16(rx.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                rx.lastAvailIdx = (rx.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readDescriptorChain(rx, headIdx);
                int totalToWrite = VIRTIO_NET_HDR_SIZE + frame.length;
                byte[] packet = new byte[totalToWrite];
                // 12-byte virtio_net_hdr_v1: flags=0, gso_type=NONE(0), hdr_len=0, gso_size=0,
                // csum_start=0, csum_offset=0, num_buffers=0 (no VIRTIO_NET_F_MRG_RXBUF).
                System.arraycopy(ZERO_HDR, 0, packet, 0, VIRTIO_NET_HDR_SIZE);
                System.arraycopy(frame, 0, packet, VIRTIO_NET_HDR_SIZE, frame.length);

                int written = 0;
                for (int i = 0; i < chain.size() && written < totalToWrite; i++) {
                    Descriptor d = chain.get(i);
                    if ((d.flags & VRING_DESC_F_WRITE) == 0 || d.len == 0) {
                        continue;
                    }
                    long dLen = d.len & 0xFFFF_FFFFL;
                    int chunkLen = (int) Math.min(dLen, (long) (totalToWrite - written));
                    ram.writeBytes(d.addr, packet, written, chunkLen);
                    written += chunkLen;
                }

                pushUsed(rx, headIdx, written);
                deliveredAny = true;
                delivered++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort cleanly.
        }
        if (deliveredAny) {
            interruptStatus |= 1;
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
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].reset();
        }
        interruptStatus = 0;
        if (backend != null && !closed) {
            backend.reset();
        }
        updateIrq();
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        interruptStatus = 0;
        updateIrq();
        if (backend != null) {
            backend.close();
        }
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
        nbt.setByteArray(NBT_MAC, Arrays.copyOf(mac, 6));
        nbt.setBoolean(NBT_LINK_UP, linkUp);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].save(nbt, i);
        }
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        status = nbt.getInteger(NBT_STATUS) & 0xFF;
        deviceFeaturesSel = nbt.getInteger(NBT_DEV_FEAT_SEL);
        driverFeatures = nbt.getLong(NBT_DRV_FEAT);
        driverFeaturesSel = nbt.getInteger(NBT_DRV_FEAT_SEL);
        queueSel = nbt.getInteger(NBT_QUEUE_SEL);
        interruptStatus = nbt.getInteger(NBT_IRQ_STATUS);
        configGeneration = nbt.getInteger(NBT_CFG_GEN);
        byte[] savedMac = nbt.getByteArray(NBT_MAC);
        if (savedMac != null && savedMac.length == 6) {
            System.arraycopy(savedMac, 0, mac, 0, 6);
        }
        linkUp = !nbt.hasKey(NBT_LINK_UP) || nbt.getBoolean(NBT_LINK_UP);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].load(nbt, i);
        }
        updateIrq();
    }
}
