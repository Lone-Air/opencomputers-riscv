package com.ocriscv.platform;

import net.minecraft.nbt.NBTTagCompound;

/**
 * VirtIO 1.0 modern (non-transitional) PCI block device ({@code 1af4:1042}) layered on a
 * transport-neutral {@link VirtioBlockDevice} request engine.
 *
 * <p>
 * The {@link VirtioBlockDevice} core keeps all virtqueue, feature and DMA state (the exact same
 * arbitrary-length, 64 KiB-chunked block I/O path as VirtIO-MMIO) and is never mapped on the bus
 * itself; this class only translates the VirtIO-PCI register layout:
 * <ul>
 * <li>BAR4: 16 KiB 32-bit non-prefetchable memory BAR holding four vendor capabilities
 * ({@code cap_vndr = 0x09}) chained from config offset {@code 0x40}: {@code COMMON_CFG}
 * ({@code +0x0000}), {@code NOTIFY_CFG} ({@code +0x1000}, {@code notify_off_multiplier = 4}),
 * {@code ISR_CFG} ({@code +0x2000}, read-to-clear) and {@code DEVICE_CFG} ({@code +0x3000},
 * {@code virtio_blk_config}).</li>
 * <li>Interrupts: legacy INTA# routed through {@link PciEcamHostBridge} (no MSI-X; all vectors
 * read {@code VIRTIO_MSI_NO_VECTOR}).</li>
 * </ul>
 */
public final class VirtioPciBlockDevice extends PciDevice {

    public static final int VENDOR_ID = 0x1AF4;
    /** {@code 0x1040 + VIRTIO_ID_BLOCK (2)}. */
    public static final int DEVICE_ID = 0x1042;
    public static final int REVISION = 0x01;
    /** Mass storage / SCSI controller (matches QEMU {@code virtio-blk-pci}). */
    public static final int CLASS_CODE = 0x01_00_00;
    public static final int SUBSYSTEM_VENDOR_ID = 0x1AF4;
    /** VirtIO 1.0 §4.1.2.1 requires non-transitional Subsystem Device ID >= 0x40 (QEMU uses 0x1100). */
    public static final int SUBSYSTEM_ID = 0x1100;
    public static final int INTERRUPT_PIN_INTA = 1;

    public static final int BAR_INDEX = 4;
    public static final int BAR_SIZE = 0x4000;

    public static final int PCI_CAP_ID_VNDR = 0x09;
    public static final int VIRTIO_PCI_CAP_COMMON_CFG = 1;
    public static final int VIRTIO_PCI_CAP_NOTIFY_CFG = 2;
    public static final int VIRTIO_PCI_CAP_ISR_CFG = 3;
    public static final int VIRTIO_PCI_CAP_DEVICE_CFG = 4;

    public static final int CAP_COMMON_OFFSET = 0x40;
    public static final int CAP_NOTIFY_OFFSET = 0x50;
    public static final int CAP_ISR_OFFSET = 0x64;
    public static final int CAP_DEVICE_OFFSET = 0x74;

    public static final int COMMON_CFG_OFFSET = 0x0000;
    public static final int COMMON_CFG_LENGTH = 0x0100;
    public static final int NOTIFY_CFG_OFFSET = 0x1000;
    public static final int NOTIFY_CFG_LENGTH = 0x1000;
    public static final int NOTIFY_OFF_MULTIPLIER = 4;
    public static final int ISR_CFG_OFFSET = 0x2000;
    public static final int ISR_CFG_LENGTH = 0x0100;
    public static final int DEVICE_CFG_OFFSET = 0x3000;
    public static final int DEVICE_CFG_LENGTH = 0x0100;

    // struct virtio_pci_common_cfg offsets (VirtIO 1.0 section 4.1.4.3)
    public static final int COMMON_DFSELECT = 0x00;
    public static final int COMMON_DF = 0x04;
    public static final int COMMON_GFSELECT = 0x08;
    public static final int COMMON_GF = 0x0C;
    public static final int COMMON_MSIX = 0x10;
    public static final int COMMON_NUMQ = 0x12;
    public static final int COMMON_STATUS = 0x14;
    public static final int COMMON_CFGGENERATION = 0x15;
    public static final int COMMON_Q_SELECT = 0x16;
    public static final int COMMON_Q_SIZE = 0x18;
    public static final int COMMON_Q_MSIX = 0x1A;
    public static final int COMMON_Q_ENABLE = 0x1C;
    public static final int COMMON_Q_NOFF = 0x1E;
    public static final int COMMON_Q_DESC = 0x20;
    public static final int COMMON_Q_DRIVER = 0x28;
    public static final int COMMON_Q_DEVICE = 0x30;
    private static final int COMMON_IMAGE_SIZE = 0x38;

    public static final int VIRTIO_MSI_NO_VECTOR = 0xFFFF;
    public static final int NUM_QUEUES = 1;

    private static final String NBT_CORE = "virtioBlk";

    /** {@code {offset, width}} of every struct virtio_pci_common_cfg field. */
    private static final int[][] COMMON_FIELDS = { { COMMON_DFSELECT, 4 }, { COMMON_DF, 4 }, { COMMON_GFSELECT, 4 },
        { COMMON_GF, 4 }, { COMMON_MSIX, 2 }, { COMMON_NUMQ, 2 }, { COMMON_STATUS, 1 }, { COMMON_CFGGENERATION, 1 },
        { COMMON_Q_SELECT, 2 }, { COMMON_Q_SIZE, 2 }, { COMMON_Q_MSIX, 2 }, { COMMON_Q_ENABLE, 2 },
        { COMMON_Q_NOFF, 2 }, { COMMON_Q_DESC, 8 }, { COMMON_Q_DRIVER, 8 }, { COMMON_Q_DEVICE, 8 } };

    private final VirtioBlockDevice core;

    public VirtioPciBlockDevice(VirtioBlockDevice core) {
        super(
            VENDOR_ID,
            DEVICE_ID,
            REVISION,
            CLASS_CODE,
            SUBSYSTEM_VENDOR_ID,
            SUBSYSTEM_ID,
            INTERRUPT_PIN_INTA);
        if (core == null) {
            throw new IllegalArgumentException("core must not be null");
        }
        this.core = core;
        defineMemoryBar32(BAR_INDEX, BAR_SIZE);
        setCapabilitiesPointer(CAP_COMMON_OFFSET);
        writeVirtioCap(
            CAP_COMMON_OFFSET,
            CAP_NOTIFY_OFFSET,
            16,
            VIRTIO_PCI_CAP_COMMON_CFG,
            COMMON_CFG_OFFSET,
            COMMON_CFG_LENGTH);
        writeVirtioCap(
            CAP_NOTIFY_OFFSET,
            CAP_ISR_OFFSET,
            20,
            VIRTIO_PCI_CAP_NOTIFY_CFG,
            NOTIFY_CFG_OFFSET,
            NOTIFY_CFG_LENGTH);
        setConfigDword(CAP_NOTIFY_OFFSET + 16, NOTIFY_OFF_MULTIPLIER);
        writeVirtioCap(CAP_ISR_OFFSET, CAP_DEVICE_OFFSET, 16, VIRTIO_PCI_CAP_ISR_CFG, ISR_CFG_OFFSET, ISR_CFG_LENGTH);
        writeVirtioCap(CAP_DEVICE_OFFSET, 0, 16, VIRTIO_PCI_CAP_DEVICE_CFG, DEVICE_CFG_OFFSET, DEVICE_CFG_LENGTH);
        freezeResetImage();
        applyDefaultQueueSize();
        core.setInterruptSink(new VirtioBlockDevice.InterruptSink() {

            @Override
            public void setInterruptLevel(boolean high) {
                setIntxAsserted(high);
            }
        });
    }

    private void writeVirtioCap(int capOff, int next, int capLen, int cfgType, int barOffset, int length) {
        setConfigByte(capOff, PCI_CAP_ID_VNDR);
        setConfigByte(capOff + 1, next);
        setConfigByte(capOff + 2, capLen);
        setConfigByte(capOff + 3, cfgType);
        setConfigByte(capOff + 4, BAR_INDEX);
        setConfigDword(capOff + 8, barOffset);
        setConfigDword(capOff + 12, length);
    }

    public VirtioBlockDevice getCore() {
        return core;
    }

    /** VirtIO-PCI {@code queue_size} reads the maximum until the driver writes a smaller size. */
    private void applyDefaultQueueSize() {
        if (core.getQueueNum() == 0) {
            int savedSel = core.getQueueSelect();
            core.write32(VirtioBlockDevice.REG_QUEUE_SEL, 0);
            core.write32(VirtioBlockDevice.REG_QUEUE_NUM, VirtioBlockDevice.QUEUE_NUM_MAX);
            core.write32(VirtioBlockDevice.REG_QUEUE_SEL, savedSel);
        }
    }

    // -------------------------------------------------------------------------
    // BAR4 MMIO
    // -------------------------------------------------------------------------

    @Override
    protected long readBar(int bar, long offset, int width) {
        if (bar != BAR_INDEX) {
            return allOnes(width);
        }
        synchronized (core) {
            if (offset >= COMMON_CFG_OFFSET && offset + width <= COMMON_CFG_OFFSET + COMMON_CFG_LENGTH) {
                return readCommon((int) (offset - COMMON_CFG_OFFSET), width);
            }
            if (offset >= NOTIFY_CFG_OFFSET && offset + width <= NOTIFY_CFG_OFFSET + NOTIFY_CFG_LENGTH) {
                return 0L;
            }
            if (offset >= ISR_CFG_OFFSET && offset + width <= ISR_CFG_OFFSET + ISR_CFG_LENGTH) {
                return readIsr((int) (offset - ISR_CFG_OFFSET), width);
            }
            if (offset >= DEVICE_CFG_OFFSET && offset + width <= DEVICE_CFG_OFFSET + DEVICE_CFG_LENGTH) {
                long cfgOff = VirtioBlockDevice.REG_CONFIG_BASE + (offset - DEVICE_CFG_OFFSET);
                long v = 0L;
                for (int i = 0; i < width; i++) {
                    v |= (long) (core.read8(cfgOff + i) & 0xFF) << (i * 8);
                }
                return v;
            }
            return 0L;
        }
    }

    @Override
    protected void writeBar(int bar, long offset, int width, long value) {
        if (bar != BAR_INDEX) {
            return;
        }
        synchronized (core) {
            if (offset >= COMMON_CFG_OFFSET && offset + width <= COMMON_CFG_OFFSET + COMMON_CFG_LENGTH) {
                writeCommon((int) (offset - COMMON_CFG_OFFSET), width, value);
            } else if (offset >= NOTIFY_CFG_OFFSET && offset + width <= NOTIFY_CFG_OFFSET + NOTIFY_CFG_LENGTH) {
                // queue_notify_off = 0 for queue 0; the driver writes the 16-bit queue index.
                int queueIndex = (int) (value & 0xFFFFL);
                long notifyOff = offset - NOTIFY_CFG_OFFSET;
                if (notifyOff == 0L) {
                    core.write32(VirtioBlockDevice.REG_QUEUE_NOTIFY, queueIndex);
                }
            }
            // ISR and device config are read-only.
        }
    }

    private long readIsr(int isrOff, int width) {
        if (isrOff != 0) {
            return 0L;
        }
        int isr = core.getInterruptStatus() & 0xFF;
        if (isr != 0) {
            // Read-to-clear: acknowledges all causes and deasserts INTx.
            core.write32(VirtioBlockDevice.REG_INTERRUPT_ACK, isr);
        }
        return isr;
    }

    private byte[] buildCommonImage() {
        byte[] img = new byte[COMMON_IMAGE_SIZE];
        int dfSel = core.getDeviceFeaturesSelect();
        putLe32(img, COMMON_DFSELECT, dfSel);
        putLe32(img, COMMON_DF, core.read32(VirtioBlockDevice.REG_DEVICE_FEATURES));
        int gfSel = core.getDriverFeaturesSelect();
        long drv = core.getDriverFeatures();
        putLe32(img, COMMON_GFSELECT, gfSel);
        putLe32(img, COMMON_GF, gfSel == 0 ? (int) drv : (gfSel == 1 ? (int) (drv >>> 32) : 0));
        putLe16(img, COMMON_MSIX, VIRTIO_MSI_NO_VECTOR);
        putLe16(img, COMMON_NUMQ, NUM_QUEUES);
        img[COMMON_STATUS] = (byte) core.getDeviceStatus();
        img[COMMON_CFGGENERATION] = (byte) core.getConfigGeneration();
        int qSel = core.getQueueSelect();
        putLe16(img, COMMON_Q_SELECT, qSel);
        boolean q0 = (qSel == 0);
        putLe16(img, COMMON_Q_SIZE, q0 ? core.getQueueNum() : 0);
        putLe16(img, COMMON_Q_MSIX, VIRTIO_MSI_NO_VECTOR);
        putLe16(img, COMMON_Q_ENABLE, (q0 && core.isQueueReady()) ? 1 : 0);
        putLe16(img, COMMON_Q_NOFF, 0);
        putLe64(img, COMMON_Q_DESC, q0 ? core.getQueueDescAddr() : 0L);
        putLe64(img, COMMON_Q_DRIVER, q0 ? core.getQueueDriverAddr() : 0L);
        putLe64(img, COMMON_Q_DEVICE, q0 ? core.getQueueDeviceAddr() : 0L);
        return img;
    }

    private long readCommon(int off, int width) {
        byte[] img = buildCommonImage();
        long v = 0L;
        for (int i = 0; i < width; i++) {
            int o = off + i;
            int b = (o < img.length) ? (img[o] & 0xFF) : 0;
            v |= (long) b << (i * 8);
        }
        return v;
    }

    private void writeCommon(int off, int width, long value) {
        byte[] img = buildCommonImage();
        for (int i = 0; i < width; i++) {
            int o = off + i;
            if (o < img.length) {
                img[o] = (byte) (value >>> (i * 8));
            }
        }
        int end = off + width;
        for (int f = 0; f < COMMON_FIELDS.length; f++) {
            int fo = COMMON_FIELDS[f][0];
            int fw = COMMON_FIELDS[f][1];
            if (fo >= end || fo + fw <= off) {
                continue;
            }
            dispatchCommonWrite(fo, img);
        }
    }

    private void dispatchCommonWrite(int field, byte[] img) {
        switch (field) {
            case COMMON_DFSELECT:
                core.write32(VirtioBlockDevice.REG_DEVICE_FEATURES_SEL, getLe32(img, COMMON_DFSELECT));
                break;
            case COMMON_GFSELECT:
                core.write32(VirtioBlockDevice.REG_DRIVER_FEATURES_SEL, getLe32(img, COMMON_GFSELECT));
                break;
            case COMMON_GF:
                core.write32(VirtioBlockDevice.REG_DRIVER_FEATURES, getLe32(img, COMMON_GF));
                break;
            case COMMON_STATUS: {
                int st = img[COMMON_STATUS] & 0xFF;
                core.write32(VirtioBlockDevice.REG_STATUS, st);
                if (st == 0) {
                    applyDefaultQueueSize();
                }
                break;
            }
            case COMMON_Q_SELECT:
                core.write32(VirtioBlockDevice.REG_QUEUE_SEL, getLe16(img, COMMON_Q_SELECT));
                break;
            case COMMON_Q_SIZE: {
                int size = getLe16(img, COMMON_Q_SIZE);
                if (size > 0 && size <= VirtioBlockDevice.QUEUE_NUM_MAX) {
                    core.write32(VirtioBlockDevice.REG_QUEUE_NUM, size);
                }
                break;
            }
            case COMMON_Q_ENABLE:
                core.write32(VirtioBlockDevice.REG_QUEUE_READY, getLe16(img, COMMON_Q_ENABLE) & 1);
                break;
            case COMMON_Q_DESC:
                core.write32(VirtioBlockDevice.REG_QUEUE_DESC_LOW, getLe32(img, COMMON_Q_DESC));
                core.write32(VirtioBlockDevice.REG_QUEUE_DESC_HIGH, getLe32(img, COMMON_Q_DESC + 4));
                break;
            case COMMON_Q_DRIVER:
                core.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_LOW, getLe32(img, COMMON_Q_DRIVER));
                core.write32(VirtioBlockDevice.REG_QUEUE_DRIVER_HIGH, getLe32(img, COMMON_Q_DRIVER + 4));
                break;
            case COMMON_Q_DEVICE:
                core.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_LOW, getLe32(img, COMMON_Q_DEVICE));
                core.write32(VirtioBlockDevice.REG_QUEUE_DEVICE_HIGH, getLe32(img, COMMON_Q_DEVICE + 4));
                break;
            default:
                // device_feature, num_queues, config_generation, queue_notify_off: read-only.
                // msix_config / queue_msix_vector: no MSI-X capability, always NO_VECTOR.
                break;
        }
    }

    private static void putLe64(byte[] b, int off, long v) {
        putLe32(b, off, (int) v);
        putLe32(b, off + 4, (int) (v >>> 32));
    }

    // -------------------------------------------------------------------------
    // Lifecycle
    // -------------------------------------------------------------------------

    /** PCI function reset (config space) plus VirtIO device reset. */
    @Override
    public void reset() {
        super.reset();
        synchronized (core) {
            core.reset();
            applyDefaultQueueSize();
        }
    }

    /** Saves PCI config state plus the VirtIO-Blk core state (under {@code "virtioBlk"}). */
    @Override
    public void save(NBTTagCompound nbt) {
        savePciConfig(nbt);
        NBTTagCompound coreTag = new NBTTagCompound();
        synchronized (core) {
            core.save(coreTag);
        }
        nbt.setTag(NBT_CORE, coreTag);
    }

    @Override
    public void load(NBTTagCompound nbt) {
        loadPciConfig(nbt);
        if (nbt.hasKey(NBT_CORE)) {
            synchronized (core) {
                core.load(nbt.getCompoundTag(NBT_CORE));
            }
        }
    }
}
