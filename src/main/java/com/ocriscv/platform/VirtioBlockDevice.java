package com.ocriscv.platform;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * Modern VirtIO-MMIO v2 Block Device ({@code virtio-blk}) compatible with QEMU {@code virt}
 * and Linux {@code virtio_mmio} + {@code virtio_blk} drivers.
 */
public final class VirtioBlockDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x1000_1000L;
    public static final long STRIDE = 0x1000L;
    public static final long SIZE = 0x1000L;
    public static final int BASE_IRQ = 1;
    /** Maximum virtio-mmio block slots (IRQs 1..8, avoiding collision with UART IRQ 10). */
    public static final int MAX_SLOTS = 8;
    public static final int SECTOR_SIZE = 512;

    public static final int MAGIC_VALUE = 0x7472_6976; // "virt"
    public static final int VERSION_MODERN = 2;
    public static final int DEVICE_ID_BLOCK = 2;
    public static final int VENDOR_ID_QEMU = 0x554D_4551; // "QEMU"
    public static final int QUEUE_NUM_MAX = 128;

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
    public static final long VIRTIO_BLK_F_SIZE_MAX = 1L << 1;
    public static final long VIRTIO_BLK_F_SEG_MAX = 1L << 2;
    public static final long VIRTIO_BLK_F_RO = 1L << 5;
    public static final long VIRTIO_BLK_F_BLK_SIZE = 1L << 6;
    public static final long VIRTIO_BLK_F_FLUSH = 1L << 9;
    public static final long VIRTIO_F_VERSION_1 = 1L << 32;

    // Virtqueue descriptor flags
    public static final int VRING_DESC_F_NEXT = 1;
    public static final int VRING_DESC_F_WRITE = 2;

    // VirtIO-Blk request types
    public static final int VIRTIO_BLK_T_IN = 0;
    public static final int VIRTIO_BLK_T_OUT = 1;
    public static final int VIRTIO_BLK_T_FLUSH = 4;
    public static final int VIRTIO_BLK_T_GET_ID = 8;

    // VirtIO-Blk status codes
    public static final int VIRTIO_BLK_S_OK = 0;
    public static final int VIRTIO_BLK_S_IOERR = 1;
    public static final int VIRTIO_BLK_S_UNSUPP = 2;

    private static final int VIRTIO_BLK_ID_BYTES = 20;
    /** Advertised {@code size_max} in VirtIO-blk config space (1 MiB hint for Linux virtio_blk). */
    private static final int CONFIG_SIZE_MAX = 1 << 20;
    /** Hard per-descriptor acceptance cap (64 MiB); guests like EDK II VirtioBlkDxe ignore size_max. */
    private static final int MAX_SEG_SIZE = 64 << 20;
    /** Maximum data segments per request without INDIRECT_DESC: leaves 2 descriptors for header + status. */
    public static final int MAX_SEG_COUNT = QUEUE_NUM_MAX - 2;
    private static final int DMA_CHUNK_SIZE = 64 * 1024;
    private static final int MAX_REUSABLE_DMA_BYTES = DMA_CHUNK_SIZE;

    private static final String NBT_STATUS = "vblkStatus";
    private static final String NBT_DEV_FEAT_SEL = "vblkDevFeatSel";
    private static final String NBT_DRV_FEAT = "vblkDrvFeat";
    private static final String NBT_DRV_FEAT_SEL = "vblkDrvFeatSel";
    private static final String NBT_QUEUE_SEL = "vblkQueueSel";
    private static final String NBT_QUEUE_NUM = "vblkQueueNum";
    private static final String NBT_QUEUE_READY = "vblkQueueReady";
    private static final String NBT_QUEUE_DESC = "vblkQueueDesc";
    private static final String NBT_QUEUE_AVAIL = "vblkQueueAvail";
    private static final String NBT_QUEUE_USED = "vblkQueueUsed";
    private static final String NBT_LAST_AVAIL = "vblkLastAvail";
    private static final String NBT_LAST_USED = "vblkLastUsed";
    private static final String NBT_IRQ_STATUS = "vblkIrqStatus";
    private static final String NBT_CFG_GEN = "vblkCfgGen";
    private static final String NBT_DETACHED = "vblkDetached";

    /**
     * Storage backend interface for {@link VirtioBlockDevice}.
     */
    public interface BlockBackend extends Closeable {

        long getSizeBytes();

        boolean isReadOnly();

        void read(long offset, byte[] dst, int dstOff, int len) throws IOException;

        void write(long offset, byte[] src, int srcOff, int len) throws IOException;

        void flush() throws IOException;

        @Override
        void close() throws IOException;
    }

    /**
     * File-backed {@link BlockBackend} using {@link RandomAccessFile}.
     */
    public static final class FileBlockBackend implements BlockBackend {

        private final File file;
        private final RandomAccessFile raf;
        private final boolean readOnly;
        private final long sizeBytes;

        public FileBlockBackend(File file, boolean readOnly) throws IOException {
            if (file == null) {
                throw new IllegalArgumentException("file must not be null");
            }
            this.file = file;
            this.readOnly = readOnly;
            this.raf = new RandomAccessFile(file, readOnly ? "r" : "rw");
            this.sizeBytes = raf.length();
        }

        public FileBlockBackend(File file, boolean readOnly, long fixedSizeBytes) throws IOException {
            if (file == null) {
                throw new IllegalArgumentException("file must not be null");
            }
            if (fixedSizeBytes < 0L) {
                throw new IllegalArgumentException("fixedSizeBytes must be non-negative: " + fixedSizeBytes);
            }
            this.file = file;
            this.readOnly = readOnly;
            this.raf = new RandomAccessFile(file, readOnly ? "r" : "rw");
            if (!readOnly && raf.length() < fixedSizeBytes) {
                raf.setLength(fixedSizeBytes);
            }
            this.sizeBytes = fixedSizeBytes;
        }

        public File getFile() {
            return file;
        }

        @Override
        public long getSizeBytes() {
            return sizeBytes;
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public synchronized void read(long offset, byte[] dst, int dstOff, int len) throws IOException {
            if (offset < 0L || len < 0 || offset > sizeBytes || (long) len > sizeBytes - offset) {
                throw new IOException(
                    "Block read out of range: offset=" + offset + " len=" + len + " size=" + sizeBytes);
            }
            if (len == 0) {
                return;
            }
            raf.seek(offset);
            int total = 0;
            while (total < len) {
                int n = raf.read(dst, dstOff + total, len - total);
                if (n < 0) {
                    for (int i = total; i < len; i++) {
                        dst[dstOff + i] = 0;
                    }
                    break;
                }
                total += n;
            }
        }

        @Override
        public synchronized void write(long offset, byte[] src, int srcOff, int len) throws IOException {
            if (readOnly) {
                throw new IOException("Block backend is read-only");
            }
            if (offset < 0L || len < 0 || offset > sizeBytes || (long) len > sizeBytes - offset) {
                throw new IOException(
                    "Block write out of range: offset=" + offset + " len=" + len + " size=" + sizeBytes);
            }
            if (len == 0) {
                return;
            }
            raf.seek(offset);
            raf.write(src, srcOff, len);
        }

        @Override
        public synchronized void flush() throws IOException {
            if (!readOnly) {
                raf.getFD()
                    .sync();
            }
        }

        @Override
        public synchronized void close() throws IOException {
            raf.close();
        }
    }

    /**
     * In-memory {@link BlockBackend} backed by a byte array.
     */
    public static final class MemoryBlockBackend implements BlockBackend {

        private final byte[] data;
        private final boolean readOnly;

        public MemoryBlockBackend(int sizeBytes, boolean readOnly) {
            if (sizeBytes < 0) {
                throw new IllegalArgumentException("sizeBytes must be non-negative: " + sizeBytes);
            }
            this.data = new byte[sizeBytes];
            this.readOnly = readOnly;
        }

        public MemoryBlockBackend(byte[] data, boolean readOnly) {
            if (data == null) {
                throw new IllegalArgumentException("data must not be null");
            }
            this.data = data;
            this.readOnly = readOnly;
        }

        public byte[] getData() {
            return data;
        }

        @Override
        public long getSizeBytes() {
            return data.length;
        }

        @Override
        public boolean isReadOnly() {
            return readOnly;
        }

        @Override
        public synchronized void read(long offset, byte[] dst, int dstOff, int len) throws IOException {
            if (offset < 0L || len < 0 || offset > (long) data.length || (long) len > (long) data.length - offset) {
                throw new IOException(
                    "Block read out of range: offset=" + offset + " len=" + len + " size=" + data.length);
            }
            if (len > 0) {
                System.arraycopy(data, (int) offset, dst, dstOff, len);
            }
        }

        @Override
        public synchronized void write(long offset, byte[] src, int srcOff, int len) throws IOException {
            if (readOnly) {
                throw new IOException("Block backend is read-only");
            }
            if (offset < 0L || len < 0 || offset > (long) data.length || (long) len > (long) data.length - offset) {
                throw new IOException(
                    "Block write out of range: offset=" + offset + " len=" + len + " size=" + data.length);
            }
            if (len > 0) {
                System.arraycopy(src, srcOff, data, (int) offset, len);
            }
        }

        @Override
        public void flush() {
            // In-memory writes are immediately visible.
        }

        @Override
        public void close() {
            // Nothing to close.
        }
    }

    /**
     * Optional interrupt output override: when set, the device drives this sink instead of its
     * dedicated PLIC source (used by {@link VirtioPciBlockDevice} to route via PCI INTx).
     */
    public interface InterruptSink {

        void setInterruptLevel(boolean high);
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

    private final int slotIndex;
    private final RamMemory ram;
    private final PlicDevice plic;
    private BlockBackend backend;
    private volatile boolean detached;
    private volatile InterruptSink interruptSink;

    // Reusable per-device scratch buffers to eliminate per-descriptor heap allocations and JNI calls.
    private final byte[] descBuf = new byte[16];
    private final byte[] reqHeaderBuf = new byte[16];
    private final List<Descriptor> scratchChain = new ArrayList<Descriptor>(8);
    private byte[] dmaBuf = new byte[4096];

    private int status;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int queueNum;
    private boolean queueReady;
    private long queueDesc;
    private long queueAvail;
    private long queueUsed;
    private int lastAvailIdx;
    private int lastUsedIdx;
    private int interruptStatus;
    private int configGeneration;
    /** Diagnostic count of completed requests since construction (not snapshotted). */
    private volatile long completedRequests;

    public VirtioBlockDevice(int slotIndex, RamMemory ram, PlicDevice plic, BlockBackend backend) {
        if (slotIndex < 0 || slotIndex >= MAX_SLOTS) {
            throw new IllegalArgumentException("slotIndex must be in [0, " + (MAX_SLOTS - 1) + "]: " + slotIndex);
        }
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.slotIndex = slotIndex;
        this.ram = ram;
        this.plic = plic;
        this.backend = backend;
    }

    @Override
    public long getBaseAddress() {
        return BASE_ADDR + (long) slotIndex * STRIDE;
    }

    @Override
    public long getSize() {
        return SIZE;
    }

    public int getSlotIndex() {
        return slotIndex;
    }

    public int getIrqNumber() {
        return BASE_IRQ + slotIndex;
    }

    public synchronized BlockBackend getBackend() {
        return backend;
    }

    public boolean isDetached() {
        return detached;
    }

    public synchronized void setBackend(BlockBackend backend) {
        this.backend = backend;
        this.detached = (backend == null);
        this.configGeneration++;
    }

    /**
     * Dynamically detaches the active storage backend (e.g. physical boot HDD/RAID hot-removed
     * from a running VM), immediately draining any queued avail-ring requests with
     * {@link #VIRTIO_BLK_S_IOERR} + IRQ, reporting {@code capacity = 0}, bumping
     * {@code config_generation}, and raising a VirtIO configuration-change interrupt
     * ({@code INT_CONFIG = 2}).
     *
     * @return the previously attached backend (caller should flush and close it)
     */
    public synchronized BlockBackend detachBackend() {
        return detachBackend(true);
    }

    /**
     * Dynamically detaches the active storage backend, optionally deferring avail-ring guest-RAM
     * draining ({@code drainQueueNow = false} from the Minecraft server thread when native RAM is
     * active; the VM worker thread then calls {@link #pollDetachedQueue()} to drain pending entries
     * safely with {@link #VIRTIO_BLK_S_IOERR} + IRQ).
     *
     * @return the previously attached backend (caller should flush and close it)
     */
    public synchronized BlockBackend detachBackend(boolean drainQueueNow) {
        BlockBackend prev = this.backend;
        this.backend = null;
        this.detached = true;
        this.configGeneration++;
        this.interruptStatus |= 2; // VIRTIO_MMIO_INT_CONFIG
        if (drainQueueNow) {
            processQueue();
        }
        updateIrq();
        return prev;
    }

    /**
     * Drains any pending avail-ring requests on a detached device with {@link #VIRTIO_BLK_S_IOERR}
     * and raises {@code INT_USED | INT_CONFIG} on the VM worker thread.
     */
    public synchronized void pollDetachedQueue() {
        if (detached) {
            processQueue();
        }
    }

    private long getDeviceFeatures() {
        long features = VIRTIO_F_VERSION_1 | VIRTIO_BLK_F_BLK_SIZE
            | VIRTIO_BLK_F_FLUSH
            | VIRTIO_BLK_F_SIZE_MAX
            | VIRTIO_BLK_F_SEG_MAX;
        if (backend != null && backend.isReadOnly()) {
            features |= VIRTIO_BLK_F_RO;
        }
        return features;
    }

    /**
     * Routes this device's interrupt output to {@code sink} (or back to its dedicated PLIC source
     * when {@code null}) and immediately re-drives the current level.
     */
    public synchronized void setInterruptSink(InterruptSink sink) {
        this.interruptSink = sink;
        updateIrq();
    }

    public InterruptSink getInterruptSink() {
        return interruptSink;
    }

    // Transport-neutral state accessors (used by VirtioPciBlockDevice's common configuration).

    int getDeviceFeaturesSelect() {
        return deviceFeaturesSel;
    }

    int getDriverFeaturesSelect() {
        return driverFeaturesSel;
    }

    long getDriverFeatures() {
        return driverFeatures;
    }

    int getQueueSelect() {
        return queueSel;
    }

    int getQueueNum() {
        return queueNum;
    }

    boolean isQueueReady() {
        return queueReady;
    }

    public int getDeviceStatus() {
        return status;
    }

    int getConfigGeneration() {
        return configGeneration;
    }

    long getQueueDescAddr() {
        return queueDesc;
    }

    long getQueueDriverAddr() {
        return queueAvail;
    }

    long getQueueDeviceAddr() {
        return queueUsed;
    }

    /** Diagnostic count of virtqueue requests completed since construction. */
    public long getCompletedRequests() {
        return completedRequests;
    }

    public int getInterruptStatus() {
        return interruptStatus;
    }

    private void updateIrq() {
        InterruptSink sink = interruptSink;
        if (sink != null) {
            sink.setInterruptLevel(interruptStatus != 0);
            return;
        }
        if (plic != null) {
            plic.setIrqLevel(getIrqNumber(), interruptStatus != 0);
        }
    }

    private int readConfigByte(int cfgOff) {
        long capacitySectors = (!detached && backend != null) ? (backend.getSizeBytes() / SECTOR_SIZE) : 0L;
        if (cfgOff >= 0 && cfgOff < 8) {
            return (int) ((capacitySectors >>> (cfgOff * 8)) & 0xFFL);
        }
        if (cfgOff >= 8 && cfgOff < 12) {
            return (CONFIG_SIZE_MAX >>> ((cfgOff - 8) * 8)) & 0xFF;
        }
        if (cfgOff >= 12 && cfgOff < 16) {
            return (MAX_SEG_COUNT >>> ((cfgOff - 12) * 8)) & 0xFF;
        }
        if (cfgOff >= 20 && cfgOff < 24) {
            return (SECTOR_SIZE >>> ((cfgOff - 20) * 8)) & 0xFF;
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
            return (backend != null || detached) ? DEVICE_ID_BLOCK : 0;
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
            return queueSel == 0 ? QUEUE_NUM_MAX : 0;
        }
        if (offset == REG_QUEUE_READY) {
            return (queueSel == 0 && queueReady) ? 1 : 0;
        }
        if (offset == REG_INTERRUPT_STATUS) {
            return interruptStatus;
        }
        if (offset == REG_STATUS) {
            return status;
        }
        if (offset == REG_QUEUE_DESC_LOW) {
            return (int) queueDesc;
        }
        if (offset == REG_QUEUE_DESC_HIGH) {
            return (int) (queueDesc >>> 32);
        }
        if (offset == REG_QUEUE_DRIVER_LOW) {
            return (int) queueAvail;
        }
        if (offset == REG_QUEUE_DRIVER_HIGH) {
            return (int) (queueAvail >>> 32);
        }
        if (offset == REG_QUEUE_DEVICE_LOW) {
            return (int) queueUsed;
        }
        if (offset == REG_QUEUE_DEVICE_HIGH) {
            return (int) (queueUsed >>> 32);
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
            if (queueSel == 0) {
                queueNum = value & 0xFFFF;
            }
        } else if (offset == REG_QUEUE_READY) {
            if (queueSel == 0) {
                queueReady = (value & 1) != 0;
                if (!queueReady) {
                    lastAvailIdx = 0;
                    lastUsedIdx = 0;
                }
            }
        } else if (offset == REG_QUEUE_NOTIFY) {
            if (value == 0) {
                processQueue();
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
            if (queueSel == 0) {
                queueDesc = (queueDesc & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DESC_HIGH) {
            if (queueSel == 0) {
                queueDesc = (queueDesc & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
        } else if (offset == REG_QUEUE_DRIVER_LOW) {
            if (queueSel == 0) {
                queueAvail = (queueAvail & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DRIVER_HIGH) {
            if (queueSel == 0) {
                queueAvail = (queueAvail & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
        } else if (offset == REG_QUEUE_DEVICE_LOW) {
            if (queueSel == 0) {
                queueUsed = (queueUsed & 0xFFFF_FFFF_0000_0000L) | (value & 0xFFFF_FFFFL);
            }
        } else if (offset == REG_QUEUE_DEVICE_HIGH) {
            if (queueSel == 0) {
                queueUsed = (queueUsed & 0x0000_0000_FFFF_FFFFL) | ((value & 0xFFFF_FFFFL) << 32);
            }
        }
    }

    @Override
    public synchronized void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    private void processQueue() {
        if (!queueReady || queueNum <= 0) {
            return;
        }
        boolean processedAny = false;
        try {
            int availIdx = ram.read16(queueAvail + 2L) & 0xFFFF;
            int maxIterations = Math.max(queueNum, 1);
            int processed = 0;
            while (lastAvailIdx != availIdx && processed < maxIterations) {
                int ringSlot = lastAvailIdx % queueNum;
                int headIdx = ram.read16(queueAvail + 4L + (long) ringSlot * 2L) & 0xFFFF;
                lastAvailIdx = (lastAvailIdx + 1) & 0xFFFF;
                int writtenBytes = processDescriptorChain(headIdx);

                int usedSlot = lastUsedIdx % queueNum;
                long usedElemAddr = queueUsed + 4L + (long) usedSlot * 8L;
                ram.write32(usedElemAddr, headIdx);
                ram.write32(usedElemAddr + 4L, writtenBytes);
                lastUsedIdx = (lastUsedIdx + 1) & 0xFFFF;
                ram.write16(queueUsed + 2L, lastUsedIdx);

                processedAny = true;
                processed++;
                completedRequests++;
            }
        } catch (TrapException ignored) {
            // Malformed guest ring pointers; abort processing cleanly.
        }
        if (processedAny) {
            interruptStatus |= 1;
            updateIrq();
        }
    }

    private byte[] acquireDmaBuffer(int len) {
        if (len > MAX_REUSABLE_DMA_BYTES) {
            return new byte[len];
        }
        if (dmaBuf.length < len) {
            int newSize = Math.min(MAX_REUSABLE_DMA_BYTES, Math.max(len, dmaBuf.length * 2));
            dmaBuf = new byte[newSize];
        }
        return dmaBuf;
    }

    private void readRamBytesInto(long addr, byte[] dst, int dstOff, int len) throws TrapException {
        if (len <= 0) {
            return;
        }
        ram.readBytes(addr, dst, dstOff, len);
    }

    private static int readU16LE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8);
    }

    private static int readU32LE(byte[] buf, int off) {
        return (buf[off] & 0xFF) | ((buf[off + 1] & 0xFF) << 8)
            | ((buf[off + 2] & 0xFF) << 16)
            | ((buf[off + 3] & 0xFF) << 24);
    }

    private static long readU64LE(byte[] buf, int off) {
        long lo = readU32LE(buf, off) & 0xFFFF_FFFFL;
        long hi = readU32LE(buf, off + 4) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    private int processDescriptorChain(int headIdx) throws TrapException {
        List<Descriptor> chain = this.scratchChain;
        chain.clear();
        int cur = headIdx;
        int limit = Math.min(queueNum, 1024);
        for (int step = 0; step < limit; step++) {
            if (cur >= queueNum) {
                break;
            }
            long descAddr = queueDesc + (long) cur * 16L;
            readRamBytesInto(descAddr, descBuf, 0, 16);
            long addr = readU64LE(descBuf, 0);
            int len = readU32LE(descBuf, 8);
            int flags = readU16LE(descBuf, 12);
            int next = readU16LE(descBuf, 14);
            chain.add(new Descriptor(addr, len, flags));
            if ((flags & VRING_DESC_F_NEXT) == 0) {
                break;
            }
            cur = next;
        }

        if (chain.size() < 2) {
            return 0;
        }

        Descriptor headerDesc = chain.get(0);
        Descriptor statusDesc = chain.get(chain.size() - 1);
        if (headerDesc.len < 16 || statusDesc.len < 1) {
            if (statusDesc.len >= 1) {
                ram.write8(statusDesc.addr, VIRTIO_BLK_S_IOERR);
                return 1;
            }
            return 0;
        }

        readRamBytesInto(headerDesc.addr, reqHeaderBuf, 0, 16);
        int reqType = readU32LE(reqHeaderBuf, 0);
        long sector = readU64LE(reqHeaderBuf, 8);

        int reqStatus = VIRTIO_BLK_S_OK;
        int writtenBytes = 0;

        if (detached || backend == null) {
            ram.write8(statusDesc.addr, VIRTIO_BLK_S_IOERR);
            return 1;
        }

        try {
            if (reqType == VIRTIO_BLK_T_IN) {
                long backendSize = backend.getSizeBytes();
                if (sector < 0L || sector > backendSize / SECTOR_SIZE) {
                    reqStatus = VIRTIO_BLK_S_IOERR;
                } else {
                    long byteOff = sector * SECTOR_SIZE;
                    for (int i = 1; i < chain.size() - 1; i++) {
                        Descriptor d = chain.get(i);
                        if (d.len < 0 || d.len > MAX_SEG_SIZE
                            || (long) d.len > backendSize - byteOff
                            || (long) writtenBytes + (long) d.len > (long) Integer.MAX_VALUE - 1L) {
                            reqStatus = VIRTIO_BLK_S_IOERR;
                            break;
                        }
                        if (d.len == 0) {
                            continue;
                        }
                        int remaining = d.len;
                        long guestAddr = d.addr;
                        while (remaining > 0) {
                            int chunk = Math.min(remaining, DMA_CHUNK_SIZE);
                            byte[] buf = acquireDmaBuffer(chunk);
                            backend.read(byteOff, buf, 0, chunk);
                            ram.writeBytes(guestAddr, buf, 0, chunk);
                            byteOff += chunk;
                            guestAddr += chunk;
                            remaining -= chunk;
                            writtenBytes += chunk;
                        }
                    }
                }
            } else if (reqType == VIRTIO_BLK_T_OUT) {
                if (backend.isReadOnly()) {
                    reqStatus = VIRTIO_BLK_S_UNSUPP;
                } else {
                    long backendSize = backend.getSizeBytes();
                    if (sector < 0L || sector > backendSize / SECTOR_SIZE) {
                        reqStatus = VIRTIO_BLK_S_IOERR;
                    } else {
                        long byteOff = sector * SECTOR_SIZE;
                        for (int i = 1; i < chain.size() - 1; i++) {
                            Descriptor d = chain.get(i);
                            if (d.len < 0 || d.len > MAX_SEG_SIZE || (long) d.len > backendSize - byteOff) {
                                reqStatus = VIRTIO_BLK_S_IOERR;
                                break;
                            }
                            if (d.len == 0) {
                                continue;
                            }
                            int remaining = d.len;
                            long guestAddr = d.addr;
                            while (remaining > 0) {
                                int chunk = Math.min(remaining, DMA_CHUNK_SIZE);
                                byte[] buf = acquireDmaBuffer(chunk);
                                readRamBytesInto(guestAddr, buf, 0, chunk);
                                backend.write(byteOff, buf, 0, chunk);
                                byteOff += chunk;
                                guestAddr += chunk;
                                remaining -= chunk;
                            }
                        }
                    }
                }
            } else if (reqType == VIRTIO_BLK_T_FLUSH) {
                backend.flush();
            } else if (reqType == VIRTIO_BLK_T_GET_ID) {
                byte[] idRaw = ("ocriscv-vblk" + slotIndex).getBytes(StandardCharsets.US_ASCII);
                byte[] idPadded = new byte[VIRTIO_BLK_ID_BYTES];
                System.arraycopy(idRaw, 0, idPadded, 0, Math.min(idRaw.length, idPadded.length));
                int idPos = 0;
                for (int i = 1; i < chain.size() - 1 && idPos < idPadded.length; i++) {
                    Descriptor d = chain.get(i);
                    if (d.len <= 0) {
                        continue;
                    }
                    int copyLen = Math.min(d.len, idPadded.length - idPos);
                    ram.writeBytes(d.addr, idPadded, idPos, copyLen);
                    idPos += copyLen;
                    writtenBytes += copyLen;
                }
            } else {
                reqStatus = VIRTIO_BLK_S_UNSUPP;
            }
        } catch (IOException e) {
            reqStatus = VIRTIO_BLK_S_IOERR;
        } catch (TrapException e) {
            reqStatus = VIRTIO_BLK_S_IOERR;
        }

        ram.write8(statusDesc.addr, reqStatus);
        writtenBytes += 1;
        return writtenBytes;
    }

    @Override
    public synchronized void reset() {
        status = 0;
        deviceFeaturesSel = 0;
        driverFeatures = 0L;
        driverFeaturesSel = 0;
        queueSel = 0;
        queueNum = 0;
        queueReady = false;
        queueDesc = 0L;
        queueAvail = 0L;
        queueUsed = 0L;
        lastAvailIdx = 0;
        lastUsedIdx = 0;
        interruptStatus = 0;
        updateIrq();
    }

    @Override
    public synchronized void save(NBTTagCompound nbt) {
        nbt.setInteger(NBT_STATUS, status);
        nbt.setInteger(NBT_DEV_FEAT_SEL, deviceFeaturesSel);
        nbt.setLong(NBT_DRV_FEAT, driverFeatures);
        nbt.setInteger(NBT_DRV_FEAT_SEL, driverFeaturesSel);
        nbt.setInteger(NBT_QUEUE_SEL, queueSel);
        nbt.setInteger(NBT_QUEUE_NUM, queueNum);
        nbt.setBoolean(NBT_QUEUE_READY, queueReady);
        nbt.setLong(NBT_QUEUE_DESC, queueDesc);
        nbt.setLong(NBT_QUEUE_AVAIL, queueAvail);
        nbt.setLong(NBT_QUEUE_USED, queueUsed);
        nbt.setInteger(NBT_LAST_AVAIL, lastAvailIdx);
        nbt.setInteger(NBT_LAST_USED, lastUsedIdx);
        nbt.setInteger(NBT_IRQ_STATUS, interruptStatus);
        nbt.setInteger(NBT_CFG_GEN, configGeneration);
        if (detached) {
            nbt.setBoolean(NBT_DETACHED, true);
        }
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        status = nbt.getInteger(NBT_STATUS) & 0xFF;
        deviceFeaturesSel = nbt.getInteger(NBT_DEV_FEAT_SEL);
        driverFeatures = nbt.getLong(NBT_DRV_FEAT);
        driverFeaturesSel = nbt.getInteger(NBT_DRV_FEAT_SEL);
        queueSel = nbt.getInteger(NBT_QUEUE_SEL);
        queueNum = nbt.getInteger(NBT_QUEUE_NUM) & 0xFFFF;
        queueReady = nbt.getBoolean(NBT_QUEUE_READY);
        queueDesc = nbt.getLong(NBT_QUEUE_DESC);
        queueAvail = nbt.getLong(NBT_QUEUE_AVAIL);
        queueUsed = nbt.getLong(NBT_QUEUE_USED);
        lastAvailIdx = nbt.getInteger(NBT_LAST_AVAIL) & 0xFFFF;
        lastUsedIdx = nbt.getInteger(NBT_LAST_USED) & 0xFFFF;
        interruptStatus = nbt.getInteger(NBT_IRQ_STATUS);
        configGeneration = nbt.getInteger(NBT_CFG_GEN);
        detached = nbt.hasKey(NBT_DETACHED) && nbt.getBoolean(NBT_DETACHED);
        updateIrq();
    }
}
