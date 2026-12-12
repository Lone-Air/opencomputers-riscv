package com.ocriscv.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.optical.DiscMediaType;

/**
 * Modern VirtIO-MMIO v2 SCSI Host Adapter ({@code virtio-scsi}) compatible with QEMU {@code virt}
 * and Linux {@code virtio_mmio} + {@code virtio_scsi} + {@code sr_mod} / {@code sd_mod} drivers.
 *
 * <p>
 * Mapped at {@code 0x1001_0000} (size {@code 0x1000}) with dedicated PLIC IRQ {@code 17}.
 * Exposes 24 SCSI targets ({@code 0..23}, LUN {@code 0}) partitioned by storage class:
 * <ul>
 * <li>Targets {@code 0..7}: Optical Drives &amp; Optical Disc Burners ({@code TYPE_ROM = 0x05},
 * {@code RMB = 1}, 2048-byte sectors, MMC-3) exposed by Linux {@code sr_mod} as
 * {@code /dev/sr0..sr7}.</li>
 * <li>Targets {@code 8..15}: Removable OpenComputers Floppy Disk Drives ({@code TYPE_DISK = 0x00},
 * {@code RMB = 1}, 512-byte sectors, SBC) exposed by Linux {@code sd_mod} with live hot-swap and
 * page-cache invalidation.</li>
 * <li>Targets {@code 16..23}: Dynamic Hot-Add / Hot-Remove External HDDs ({@code TYPE_DISK = 0x00},
 * {@code RMB = 0}, 512-byte sectors, SBC) delivering {@code VIRTIO_SCSI_T_TRANSPORT_RESET}
 * {@code RESCAN} / {@code REMOVED} events without shifting boot {@code /dev/vdX} devices.</li>
 * </ul>
 */
public final class VirtioScsiDevice implements MmioDevice {

    public static final long BASE_ADDR = 0x1001_0000L;
    public static final long SIZE = 0x1000L;
    public static final int IRQ_NUM = 17;

    public static final int MAGIC_VALUE = 0x7472_6976; // "virt"
    public static final int VERSION_MODERN = 2;
    public static final int DEVICE_ID_SCSI = 8; // VIRTIO_ID_SCSI
    public static final int VENDOR_ID_QEMU = 0x554D_4551; // "QEMU"

    public static final int QUEUE_CONTROL = 0;
    public static final int QUEUE_EVENT = 1;
    public static final int QUEUE_REQUEST = 2;
    public static final int NUM_QUEUES = 3;
    public static final int QUEUE_NUM_MAX = 128;

    // Config space defaults (VirtIO-SCSI 1.0+ Section 5.6.4)
    public static final int CONFIG_NUM_QUEUES = 1;
    public static final int CONFIG_SEG_MAX = 126;
    public static final int CONFIG_MAX_SECTORS = 256;
    public static final int CONFIG_CMD_PER_LUN = 64;
    public static final int CONFIG_EVENT_INFO_SIZE = 16;
    public static final int DEFAULT_SENSE_SIZE = 96;
    public static final int DEFAULT_CDB_SIZE = 32;
    public static final int CONFIG_MAX_CHANNEL = 0;
    public static final int CONFIG_MAX_TARGET = 23;
    public static final int CONFIG_MAX_LUN = 0;

    // Target topology ranges (targets 0..23, lun 0)
    public static final int MAX_TARGETS = 24;
    public static final int OPTICAL_TARGET_START = 0;
    public static final int OPTICAL_TARGET_END = 7;
    public static final int FLOPPY_TARGET_START = 8;
    public static final int FLOPPY_TARGET_END = 15;
    public static final int HDD_TARGET_START = 16;
    public static final int HDD_TARGET_END = 23;

    public static final int SECTOR_SIZE_DISK = 512;
    public static final int SECTOR_SIZE_OPTICAL = 2048;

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

    // Feature bits (VirtIO-SCSI Section 5.6.3)
    public static final long VIRTIO_SCSI_F_INOUT = 1L << 0;
    public static final long VIRTIO_SCSI_F_HOTPLUG = 1L << 1;
    public static final long VIRTIO_SCSI_F_CHANGE = 1L << 2;
    public static final long VIRTIO_F_VERSION_1 = 1L << 32;

    // Device status & interrupt bits
    public static final int VIRTIO_CONFIG_S_DRIVER_OK = 0x04;
    public static final int VIRTIO_MMIO_INT_VRING = 1;
    public static final int VIRTIO_MMIO_INT_CONFIG = 2;

    // Virtqueue descriptor flags
    public static final int VRING_DESC_F_NEXT = 1;
    public static final int VRING_DESC_F_WRITE = 2;

    // VirtIO-SCSI response codes (include/uapi/linux/virtio_scsi.h)
    public static final int VIRTIO_SCSI_S_OK = 0;
    public static final int VIRTIO_SCSI_S_FUNCTION_COMPLETE = 0;
    public static final int VIRTIO_SCSI_S_OVERRUN = 1;
    public static final int VIRTIO_SCSI_S_ABORTED = 2;
    public static final int VIRTIO_SCSI_S_BAD_TARGET = 3;
    public static final int VIRTIO_SCSI_S_RESET = 4;
    public static final int VIRTIO_SCSI_S_BUSY = 5;
    public static final int VIRTIO_SCSI_S_TRANSPORT_FAILURE = 6;
    public static final int VIRTIO_SCSI_S_TARGET_FAILURE = 7;
    public static final int VIRTIO_SCSI_S_NEXUS_FAILURE = 8;
    public static final int VIRTIO_SCSI_S_FAILURE = 9;
    public static final int VIRTIO_SCSI_S_FUNCTION_SUCCEEDED = 10;
    public static final int VIRTIO_SCSI_S_FUNCTION_REJECTED = 11;
    public static final int VIRTIO_SCSI_S_INCORRECT_LUN = 12;

    // Controlq request types & TMF subtypes
    public static final int VIRTIO_SCSI_T_TMF = 0;
    public static final int VIRTIO_SCSI_T_AN_QUERY = 1;
    public static final int VIRTIO_SCSI_T_AN_SUBSCRIBE = 2;

    public static final int VIRTIO_SCSI_T_TMF_ABORT_TASK = 0;
    public static final int VIRTIO_SCSI_T_TMF_ABORT_TASK_SET = 1;
    public static final int VIRTIO_SCSI_T_TMF_CLEAR_ACA = 2;
    public static final int VIRTIO_SCSI_T_TMF_CLEAR_TASK_SET = 3;
    public static final int VIRTIO_SCSI_T_TMF_I_T_NEXUS_RESET = 4;
    public static final int VIRTIO_SCSI_T_TMF_LOGICAL_UNIT_RESET = 5;
    public static final int VIRTIO_SCSI_T_TMF_QUERY_TASK = 6;
    public static final int VIRTIO_SCSI_T_TMF_QUERY_TASK_SET = 7;

    // Eventq event types & reasons
    public static final int VIRTIO_SCSI_T_EVENTS_MISSED = 0x8000_0000;
    public static final int VIRTIO_SCSI_T_NO_EVENT = 0;
    public static final int VIRTIO_SCSI_T_TRANSPORT_RESET = 1;
    public static final int VIRTIO_SCSI_T_ASYNC_NOTIFY = 2;
    public static final int VIRTIO_SCSI_T_PARAM_CHANGE = 3;

    public static final int VIRTIO_SCSI_EVT_RESET_HARD = 0;
    public static final int VIRTIO_SCSI_EVT_RESET_RESCAN = 1;
    public static final int VIRTIO_SCSI_EVT_RESET_REMOVED = 2;

    public static final int VIRTIO_SCSI_EVT_ASYNC_OPERATIONAL_CHANGE = 1 << 1;
    public static final int VIRTIO_SCSI_EVT_ASYNC_MEDIA_CHANGE = 1 << 4;

    // SCSI SAM status codes
    public static final int SCSI_STATUS_GOOD = 0x00;
    public static final int SCSI_STATUS_CHECK_CONDITION = 0x02;

    // SCSI Peripheral Device Types
    public static final int SCSI_TYPE_DISK = 0x00;
    public static final int SCSI_TYPE_ROM = 0x05;

    // SCSI CDB opcodes
    public static final int CDB_TEST_UNIT_READY = 0x00;
    public static final int CDB_REQUEST_SENSE = 0x03;
    public static final int CDB_FORMAT_UNIT = 0x04;
    public static final int CDB_INQUIRY = 0x12;
    public static final int CDB_MODE_SELECT_6 = 0x15;
    public static final int CDB_MODE_SENSE_6 = 0x1A;
    public static final int CDB_START_STOP_UNIT = 0x1B;
    public static final int CDB_PREVENT_ALLOW_MEDIUM_REMOVAL = 0x1E;
    public static final int CDB_READ_FORMAT_CAPACITIES = 0x23;
    public static final int CDB_READ_CAPACITY_10 = 0x25;
    public static final int CDB_READ_10 = 0x28;
    public static final int CDB_WRITE_10 = 0x2A;
    public static final int CDB_SYNCHRONIZE_CACHE_10 = 0x35;
    public static final int CDB_READ_TOC = 0x43;
    public static final int CDB_GET_CONFIGURATION = 0x46;
    public static final int CDB_GET_EVENT_STATUS_NOTIFICATION = 0x4A;
    public static final int CDB_READ_DISC_INFORMATION = 0x51;
    public static final int CDB_READ_TRACK_INFORMATION = 0x52;
    public static final int CDB_RESERVE_TRACK = 0x53;
    public static final int CDB_SEND_OPC_INFORMATION = 0x54;
    public static final int CDB_MODE_SELECT_10 = 0x55;
    public static final int CDB_MODE_SENSE_10 = 0x5A;
    public static final int CDB_CLOSE_TRACK_SESSION = 0x5B;
    public static final int CDB_READ_BUFFER_CAPACITY = 0x5C;
    public static final int CDB_SEND_CUE_SHEET = 0x5D;
    public static final int CDB_READ_16 = 0x88;
    public static final int CDB_WRITE_16 = 0x8A;
    public static final int CDB_SYNCHRONIZE_CACHE_16 = 0x91;
    public static final int CDB_SERVICE_ACTION_IN_16 = 0x9E;
    public static final int CDB_SA_READ_CAPACITY_16 = 0x10;
    public static final int CDB_REPORT_LUNS = 0xA0;
    public static final int CDB_BLANK = 0xA1;
    public static final int CDB_READ_12 = 0xA8;
    public static final int CDB_WRITE_12 = 0xAA;
    public static final int CDB_GET_PERFORMANCE = 0xAC;
    public static final int CDB_READ_DISC_STRUCTURE = 0xAD;
    public static final int CDB_SET_STREAMING = 0xB6;
    public static final int CDB_SET_CD_SPEED = 0xBB;
    public static final int CDB_MECHANISM_STATUS = 0xBD;

    // SCSI Sense Keys / ASC / ASCQ
    public static final int SENSE_NO_SENSE = 0x00;
    public static final int SENSE_NOT_READY = 0x02;
    public static final int SENSE_MEDIUM_ERROR = 0x03;
    public static final int SENSE_ILLEGAL_REQUEST = 0x05;
    public static final int SENSE_UNIT_ATTENTION = 0x06;
    public static final int SENSE_DATA_PROTECT = 0x07;
    public static final int SENSE_BLANK_CHECK = 0x08;

    public static final int ASC_NONE = 0x00;
    public static final int ASC_LOGICAL_UNIT_NOT_READY = 0x04;
    public static final int ASCQ_NOT_READY_CAUSE_NOT_REPORTABLE = 0x00;
    public static final int ASCQ_NOT_READY_OPERATION_IN_PROGRESS = 0x07;
    public static final int ASC_WRITE_ERROR = 0x0C;
    public static final int ASC_UNRECOVERED_READ_ERROR = 0x11;
    public static final int ASC_INVALID_COMMAND_OPCODE = 0x20;
    public static final int ASC_LBA_OUT_OF_RANGE = 0x21;
    public static final int ASC_INVALID_FIELD_IN_CDB = 0x24;
    public static final int ASC_LUN_NOT_SUPPORTED = 0x25;
    public static final int ASC_INVALID_FIELD_IN_PARAM_LIST = 0x26;
    public static final int ASC_WRITE_PROTECTED = 0x27;
    public static final int ASC_MEDIUM_MAY_HAVE_CHANGED = 0x28;
    public static final int ASC_PARAMETERS_CHANGED = 0x2A;
    public static final int ASCQ_CAPACITY_DATA_CHANGED = 0x09;
    public static final int ASC_MEDIUM_NOT_PRESENT = 0x3A;

    // MMC-3 GET_EVENT_STATUS_NOTIFICATION Media Event Codes
    public static final int GESN_MEDIA_NO_CHANGE = 0;
    public static final int GESN_MEDIA_EJECT_REQUEST = 1;
    public static final int GESN_MEDIA_NEW_MEDIA = 2;
    public static final int GESN_MEDIA_REMOVAL = 3;
    public static final int GESN_MEDIA_CHANGED = 4;

    private static final int FIXED_SENSE_LEN = 18;
    private static final int EVENT_STRUCT_SIZE = 16;
    private static final int CMD_REQ_PREFIX_LEN = 19; // lun[8] + tag[8] + task_attr + prio + crn
    private static final int CMD_RESP_PREFIX_LEN = 12; // sense_len + resid + status_qual + status + response
    private static final int MAX_TRANSFER_BYTES = 16 * 1024 * 1024;
    private static final int DMA_CHUNK_BYTES = 64 * 1024;
    private static final int MAX_PENDING_EVENTS = 64;

    private static final String NBT_STATUS = "vscsiStatus";
    private static final String NBT_DEV_FEAT_SEL = "vscsiDevFeatSel";
    private static final String NBT_DRV_FEAT = "vscsiDrvFeat";
    private static final String NBT_DRV_FEAT_SEL = "vscsiDrvFeatSel";
    private static final String NBT_QUEUE_SEL = "vscsiQueueSel";
    private static final String NBT_IRQ_STATUS = "vscsiIrqStatus";
    private static final String NBT_CFG_GEN = "vscsiCfgGen";
    private static final String NBT_SENSE_SIZE = "vscsiSenseSize";
    private static final String NBT_CDB_SIZE = "vscsiCdbSize";
    private static final String NBT_EVENTS_MISSED = "vscsiEventsMissed";
    private static final String NBT_PENDING_EVENTS = "vscsiPendingEvents";

    /** Target device class defining SCSI peripheral type, RMB bit, and logical block size. */
    public enum TargetKind {

        OPTICAL(SCSI_TYPE_ROM, true, SECTOR_SIZE_OPTICAL, "Optical CD-ROM  "),
        FLOPPY(SCSI_TYPE_DISK, true, SECTOR_SIZE_DISK, "OC Floppy Drive "),
        HDD(SCSI_TYPE_DISK, false, SECTOR_SIZE_DISK, "OC External HDD ");

        public final int scsiDeviceType;
        public final boolean removable;
        public final int sectorSize;
        public final String defaultProductId;

        TargetKind(int scsiDeviceType, boolean removable, int sectorSize, String defaultProductId) {
            this.scsiDeviceType = scsiDeviceType;
            this.removable = removable;
            this.sectorSize = sectorSize;
            this.defaultProductId = defaultProductId;
        }
    }

    /** Optional callback notified when the guest issues {@code START_STOP_UNIT (LoEj=1, Start=0)}. */
    public interface GuestEjectListener {

        void onGuestEjectRequested(int target);
    }

    /** Per-target runtime state for LUN 0 on a SCSI target ({@code 0..23}). */
    public static final class TargetState {

        public final int target;
        public final TargetKind kind;
        private final boolean opticalBurner;
        private VirtioBlockDevice.BlockBackend backend;
        private String productId;
        private String label;
        private int unitAttentionAsc;
        private int unitAttentionAscq;
        private int lastSenseKey;
        private int lastSenseAsc;
        private int lastSenseAscq;
        private int gesnMediaEvent;
        private boolean preventRemoval;
        private int subscribedAsyncEvents;
        private final byte[] fallbackWriteParamsPage = OpticalScsiMediaBackend.createDefaultWriteParametersPage();

        TargetState(int target, TargetKind kind, VirtioBlockDevice.BlockBackend backend, String productId, String label,
            boolean opticalBurner) {
            this.target = target;
            this.kind = kind;
            this.opticalBurner = opticalBurner && kind == TargetKind.OPTICAL;
            this.backend = backend;
            this.productId = (productId != null && !productId.isEmpty()) ? productId
                : (this.opticalBurner ? "Optical Burner  " : kind.defaultProductId);
            this.label = label;
        }

        public boolean isOpticalBurner() {
            return opticalBurner;
        }

        public OpticalScsiMediaBackend getOpticalBackend() {
            return (backend instanceof OpticalScsiMediaBackend) ? (OpticalScsiMediaBackend) backend : null;
        }

        public VirtioBlockDevice.BlockBackend getBackend() {
            return backend;
        }

        public String getLabel() {
            return label;
        }

        public String getProductId() {
            return productId;
        }

        public boolean hasMedia() {
            return backend != null;
        }

        public boolean isBlankOpticalMedia() {
            OpticalScsiMediaBackend opt = getOpticalBackend();
            return opt != null && opt.isBlank();
        }

        public boolean isReadOnlyEffective() {
            if (kind == TargetKind.OPTICAL) {
                if (!opticalBurner) {
                    return true;
                }
                if (backend == null) {
                    return false;
                }
                return backend.isReadOnly();
            }
            return backend != null && backend.isReadOnly();
        }

        /**
         * Returns the SCSI Mode Parameter Header WP (Write Protect) bit state.
         * Rewritable ({@code -RW}) media inside an Optical Burner is never hardware write-protected
         * even if finalized/closed, so Linux {@code sr_mod} keeps {@code /sys/block/srX/ro == 0}
         * and permits {@code O_RDWR} for blanking/formatting.
         */
        public boolean isModeHeaderWriteProtected() {
            if (kind == TargetKind.OPTICAL && opticalBurner) {
                OpticalScsiMediaBackend opt = getOpticalBackend();
                if (opt != null && opt.isErasable()) {
                    return false;
                }
            }
            return isReadOnlyEffective();
        }

        public long getTotalBlocks() {
            if (backend == null) {
                return 0L;
            }
            if (backend instanceof OpticalScsiMediaBackend) {
                return ((OpticalScsiMediaBackend) backend).getWrittenBlocks();
            }
            long size = backend.getSizeBytes();
            if (size <= 0L) {
                return 0L;
            }
            if (kind == TargetKind.OPTICAL) {
                return (size + (long) (SECTOR_SIZE_OPTICAL - 1)) / (long) SECTOR_SIZE_OPTICAL;
            }
            return size / (long) kind.sectorSize;
        }

        public long getOpticalCapacityBlocks() {
            if (backend instanceof OpticalScsiMediaBackend) {
                return ((OpticalScsiMediaBackend) backend).getCapacityBlocks();
            }
            return getTotalBlocks();
        }

        public byte[] getWriteParamsPageCopy() {
            OpticalScsiMediaBackend opt = getOpticalBackend();
            if (opt != null) {
                return opt.getWriteParametersPageCopy();
            }
            return Arrays.copyOf(fallbackWriteParamsPage, fallbackWriteParamsPage.length);
        }

        public void setWriteParamsPage(byte[] page) {
            if (page == null || page.length < 3) {
                return;
            }
            int copyLen = Math.min(page.length, fallbackWriteParamsPage.length);
            System.arraycopy(page, 0, fallbackWriteParamsPage, 0, copyLen);
            fallbackWriteParamsPage[0] = 0x05;
            fallbackWriteParamsPage[1] = 0x32;
            OpticalScsiMediaBackend opt = getOpticalBackend();
            if (opt != null) {
                opt.setWriteParametersPage(fallbackWriteParamsPage);
            }
        }

        public int getUnitAttentionAsc() {
            return unitAttentionAsc;
        }

        public int getUnitAttentionAscq() {
            return unitAttentionAscq;
        }

        public int getGesnMediaEvent() {
            return gesnMediaEvent;
        }

        public boolean isPreventRemoval() {
            return preventRemoval;
        }

        public int getSubscribedAsyncEvents() {
            return subscribedAsyncEvents;
        }

        public void saveSenseState(NBTTagCompound tag) {
            tag.setInteger("uaAsc", unitAttentionAsc);
            tag.setInteger("uaAscq", unitAttentionAscq);
            tag.setInteger("lastSk", lastSenseKey);
            tag.setInteger("lastAsc", lastSenseAsc);
            tag.setInteger("lastAscq", lastSenseAscq);
            tag.setInteger("gesnEvent", gesnMediaEvent);
            tag.setBoolean("preventRemoval", preventRemoval);
            tag.setInteger("anSubMask", subscribedAsyncEvents);
            if (opticalBurner) {
                tag.setByteArray("modePage05", getWriteParamsPageCopy());
                OpticalScsiMediaBackend opt = getOpticalBackend();
                if (opt != null) {
                    tag.setLong("reservedBlocks", opt.getReservedBlocks());
                    tag.setBoolean("cueSheetActive", opt.isCueSheetActive());
                    tag.setBoolean("formatted", opt.isFormatted());
                }
            }
        }

        public void loadSenseState(NBTTagCompound tag) {
            if (tag == null) {
                return;
            }
            unitAttentionAsc = tag.getInteger("uaAsc") & 0xFF;
            unitAttentionAscq = tag.getInteger("uaAscq") & 0xFF;
            lastSenseKey = tag.getInteger("lastSk") & 0x0F;
            lastSenseAsc = tag.getInteger("lastAsc") & 0xFF;
            lastSenseAscq = tag.getInteger("lastAscq") & 0xFF;
            gesnMediaEvent = tag.getInteger("gesnEvent") & 0x0F;
            preventRemoval = tag.getBoolean("preventRemoval");
            subscribedAsyncEvents = tag.getInteger("anSubMask");
            if (opticalBurner && tag.hasKey("modePage05")) {
                byte[] mp05 = tag.getByteArray("modePage05");
                if (mp05 != null && mp05.length >= 3) {
                    setWriteParamsPage(mp05);
                }
            }
            if (opticalBurner && tag.hasKey("reservedBlocks")) {
                OpticalScsiMediaBackend opt = getOpticalBackend();
                if (opt != null) {
                    opt.setReservedBlocks(tag.getLong("reservedBlocks"));
                }
            }
            if (opticalBurner && (tag.hasKey("cueSheetActive") || tag.hasKey("formatted"))) {
                OpticalScsiMediaBackend opt = getOpticalBackend();
                if (opt != null) {
                    if (tag.hasKey("cueSheetActive")) {
                        opt.setCueSheetActive(tag.getBoolean("cueSheetActive"));
                    }
                    if (tag.hasKey("formatted")) {
                        opt.setFormatted(tag.getBoolean("formatted"));
                    }
                }
            }
        }
    }

    private static final class PendingEvent {

        final int event;
        final int target;
        final int lun;
        final int reason;

        PendingEvent(int event, int target, int lun, int reason) {
            this.event = event;
            this.target = target;
            this.lun = lun;
            this.reason = reason;
        }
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

    /** Virtual contiguous stream view over a list of readable or writable VirtQueue descriptors. */
    private static final class DescStream {

        final List<Descriptor> descs;
        final long totalBytes;

        DescStream(List<Descriptor> descs) {
            this.descs = descs;
            long sum = 0L;
            for (int i = 0; i < descs.size(); i++) {
                int l = descs.get(i).len;
                if (l > 0) {
                    sum += l;
                }
            }
            this.totalBytes = sum;
        }

        int readAt(VirtioScsiDevice dev, long streamOffset, byte[] dst, int dstOff, int len) throws TrapException {
            if (len <= 0 || streamOffset < 0L || streamOffset >= totalBytes) {
                return 0;
            }
            int toRead = (int) Math.min((long) len, totalBytes - streamOffset);
            int copied = 0;
            long cursor = 0L;
            for (int i = 0; i < descs.size() && copied < toRead; i++) {
                Descriptor d = descs.get(i);
                if (d.len <= 0) {
                    continue;
                }
                long segEnd = cursor + (long) d.len;
                if (segEnd > streamOffset + copied) {
                    long segOff = (streamOffset + copied) - cursor;
                    int segAvail = (int) Math.min((long) (toRead - copied), (long) d.len - segOff);
                    dev.readRamBytesInto(d.addr + segOff, dst, dstOff + copied, segAvail);
                    copied += segAvail;
                }
                cursor = segEnd;
            }
            return copied;
        }

        int writeAt(VirtioScsiDevice dev, long streamOffset, byte[] src, int srcOff, int len) throws TrapException {
            if (len <= 0 || streamOffset < 0L || streamOffset >= totalBytes) {
                return 0;
            }
            int toWrite = (int) Math.min((long) len, totalBytes - streamOffset);
            int copied = 0;
            long cursor = 0L;
            for (int i = 0; i < descs.size() && copied < toWrite; i++) {
                Descriptor d = descs.get(i);
                if (d.len <= 0) {
                    continue;
                }
                long segEnd = cursor + (long) d.len;
                if (segEnd > streamOffset + copied) {
                    long segOff = (streamOffset + copied) - cursor;
                    int segAvail = (int) Math.min((long) (toWrite - copied), (long) d.len - segOff);
                    dev.ram.writeBytes(d.addr + segOff, src, srcOff + copied, segAvail);
                    copied += segAvail;
                }
                cursor = segEnd;
            }
            return copied;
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
            String p = "vscsiQ" + index + "_";
            nbt.setInteger(p + "num", num);
            nbt.setBoolean(p + "ready", ready);
            nbt.setLong(p + "desc", descAddr);
            nbt.setLong(p + "avail", availAddr);
            nbt.setLong(p + "used", usedAddr);
            nbt.setInteger(p + "lastAvail", lastAvailIdx);
            nbt.setInteger(p + "lastUsed", lastUsedIdx);
        }

        void load(NBTTagCompound nbt, int index) {
            String p = "vscsiQ" + index + "_";
            num = nbt.getInteger(p + "num") & 0xFFFF;
            ready = nbt.getBoolean(p + "ready");
            descAddr = nbt.getLong(p + "desc");
            availAddr = nbt.getLong(p + "avail");
            usedAddr = nbt.getLong(p + "used");
            lastAvailIdx = nbt.getInteger(p + "lastAvail") & 0xFFFF;
            lastUsedIdx = nbt.getInteger(p + "lastUsed") & 0xFFFF;
        }
    }

    private static final class CmdResult {

        int virtioResponse = VIRTIO_SCSI_S_OK;
        int scsiStatus = SCSI_STATUS_GOOD;
        int senseLen;
        final byte[] sense = new byte[FIXED_SENSE_LEN];
        int dataInWritten;
        int resid;

        void reset() {
            virtioResponse = VIRTIO_SCSI_S_OK;
            scsiStatus = SCSI_STATUS_GOOD;
            senseLen = 0;
            Arrays.fill(sense, (byte) 0);
            dataInWritten = 0;
            resid = 0;
        }

        void setCheckCondition(int senseKey, int asc, int ascq, int residualBytes) {
            virtioResponse = VIRTIO_SCSI_S_OK;
            scsiStatus = SCSI_STATUS_CHECK_CONDITION;
            senseLen = FIXED_SENSE_LEN;
            Arrays.fill(sense, (byte) 0);
            sense[0] = 0x70; // Current errors, fixed format
            sense[2] = (byte) (senseKey & 0x0F);
            sense[7] = (byte) (FIXED_SENSE_LEN - 8); // Additional sense length = 10
            sense[12] = (byte) (asc & 0xFF);
            sense[13] = (byte) (ascq & 0xFF);
            dataInWritten = 0;
            resid = Math.max(0, residualBytes);
        }
    }

    private final RamMemory ram;
    private final PlicDevice plic;
    private final VirtQueue[] queues = new VirtQueue[NUM_QUEUES];
    private final TargetState[] targets = new TargetState[MAX_TARGETS];
    private final Deque<PendingEvent> pendingEvents = new ArrayDeque<PendingEvent>();
    private final Deque<Integer> pendingGuestEjects = new ArrayDeque<Integer>();

    private final byte[] descBuf = new byte[16];
    private final byte[] dmaChunk = new byte[DMA_CHUNK_BYTES];
    private final CmdResult scratchResult = new CmdResult();

    private int status;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int interruptStatus;
    private int configGeneration;
    private int senseSize = DEFAULT_SENSE_SIZE;
    private int cdbSize = DEFAULT_CDB_SIZE;
    private int rawSenseSizeConfig = DEFAULT_SENSE_SIZE;
    private int rawCdbSizeConfig = DEFAULT_CDB_SIZE;
    private boolean eventsMissed;

    private volatile GuestEjectListener guestEjectListener;

    public VirtioScsiDevice(RamMemory ram, PlicDevice plic) {
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        this.plic = plic;
        for (int i = 0; i < NUM_QUEUES; i++) {
            this.queues[i] = new VirtQueue();
        }
    }

    public void setGuestEjectListener(GuestEjectListener listener) {
        this.guestEjectListener = listener;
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

    public synchronized int getInterruptStatus() {
        return interruptStatus;
    }

    public synchronized boolean isDriverReady() {
        return (status & VIRTIO_CONFIG_S_DRIVER_OK) != 0 && queues[QUEUE_REQUEST].ready
            && queues[QUEUE_REQUEST].num > 0;
    }

    public synchronized int getPendingEventCount() {
        return pendingEvents.size();
    }

    public synchronized boolean hasPendingGuestEjects() {
        return !pendingGuestEjects.isEmpty();
    }

    /** Drains all queued guest {@code START_STOP_UNIT (LoEj=1, Start=0)} target eject requests. */
    public synchronized List<Integer> drainPendingGuestEjects() {
        if (pendingGuestEjects.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        List<Integer> out = new ArrayList<Integer>(pendingGuestEjects.size());
        while (!pendingGuestEjects.isEmpty()) {
            out.add(pendingGuestEjects.poll());
        }
        return out;
    }

    // -------------------------------------------------------------------------
    // Target Topology & Live Hot-Swap / Hotplug Management
    // -------------------------------------------------------------------------

    /**
     * Registers or replaces a SCSI target ({@code 0..23}, LUN 0). For removable optical drives and
     * floppy drives, {@code backend} may be {@code null} to represent an empty tray.
     *
     * @return any previously attached {@link VirtioBlockDevice.BlockBackend} (caller must flush/close)
     */
    public synchronized VirtioBlockDevice.BlockBackend attachTarget(int target, TargetKind kind,
        VirtioBlockDevice.BlockBackend backend, String productId, String label, boolean emitRescanEvent) {
        return attachTarget(target, kind, backend, productId, label, emitRescanEvent, true, false);
    }

    /**
     * Registers or replaces a SCSI target ({@code 0..23}, LUN 0). When {@code flushEventNow} is
     * {@code false}, any emitted {@code eventq} notification is queued without touching guest RAM
     * so it can be flushed later on the VM worker thread via {@link #pollEvents()}.
     */
    public synchronized VirtioBlockDevice.BlockBackend attachTarget(int target, TargetKind kind,
        VirtioBlockDevice.BlockBackend backend, String productId, String label, boolean emitRescanEvent,
        boolean flushEventNow) {
        return attachTarget(target, kind, backend, productId, label, emitRescanEvent, flushEventNow, false);
    }

    /**
     * Registers or replaces a SCSI target ({@code 0..23}, LUN 0) with explicit MMC-3/5 optical burner
     * capability flag ({@code opticalBurner == true} strictly for {@code TileEntityOpticalBurner}).
     */
    public synchronized VirtioBlockDevice.BlockBackend attachTarget(int target, TargetKind kind,
        VirtioBlockDevice.BlockBackend backend, String productId, String label, boolean emitRescanEvent,
        boolean flushEventNow, boolean opticalBurner) {
        validateTargetIndex(target);
        if (kind == null) {
            throw new IllegalArgumentException("kind must not be null");
        }
        TargetState prev = targets[target];
        VirtioBlockDevice.BlockBackend prevBackend = (prev != null) ? prev.backend : null;
        targets[target] = new TargetState(target, kind, backend, productId, label, opticalBurner);
        if (emitRescanEvent) {
            enqueueEventLocked(VIRTIO_SCSI_T_TRANSPORT_RESET, target, 0, VIRTIO_SCSI_EVT_RESET_RESCAN);
            if (flushEventNow) {
                flushPendingEventsLocked();
            }
        }
        return prevBackend;
    }

    /**
     * Unregisters a SCSI target ({@code 0..23}) and optionally emits
     * {@code VIRTIO_SCSI_T_TRANSPORT_RESET (REMOVED)} so Linux removes the SCSI device live.
     *
     * @return the detached {@link VirtioBlockDevice.BlockBackend}, or {@code null} if none
     */
    public synchronized VirtioBlockDevice.BlockBackend detachTarget(int target, boolean emitRemovedEvent) {
        return detachTarget(target, emitRemovedEvent, true);
    }

    /**
     * Unregisters a SCSI target ({@code 0..23}), deferring guest-RAM {@code eventq} flushing to
     * {@link #pollEvents()} when {@code flushEventNow} is {@code false}.
     */
    public synchronized VirtioBlockDevice.BlockBackend detachTarget(int target, boolean emitRemovedEvent,
        boolean flushEventNow) {
        validateTargetIndex(target);
        TargetState prev = targets[target];
        targets[target] = null;
        if (emitRemovedEvent) {
            enqueueEventLocked(VIRTIO_SCSI_T_TRANSPORT_RESET, target, 0, VIRTIO_SCSI_EVT_RESET_REMOVED);
            if (flushEventNow) {
                flushPendingEventsLocked();
            }
        }
        return (prev != null) ? prev.backend : null;
    }

    /**
     * Live-replaces (inserts, swaps, or ejects when {@code newBackend == null}) the removable media
     * inside an already-registered optical or floppy target, latching {@code UNIT_ATTENTION} and
     * emitting VirtIO-SCSI {@code eventq} notifications.
     *
     * @return the previous {@link VirtioBlockDevice.BlockBackend} (caller must flush/close outside lock)
     */
    public synchronized VirtioBlockDevice.BlockBackend replaceMedia(int target,
        VirtioBlockDevice.BlockBackend newBackend, String mediaLabel) {
        return replaceMedia(target, newBackend, mediaLabel, true);
    }

    /**
     * Live-replaces removable media inside an attached target, deferring guest-RAM {@code eventq}
     * DMA flushing to {@link #pollEvents()} when {@code flushEventNow} is {@code false}.
     */
    public synchronized VirtioBlockDevice.BlockBackend replaceMedia(int target,
        VirtioBlockDevice.BlockBackend newBackend, String mediaLabel, boolean flushEventNow) {
        validateTargetIndex(target);
        TargetState slot = targets[target];
        if (slot == null) {
            throw new IllegalStateException("SCSI target " + target + " is not attached");
        }
        VirtioBlockDevice.BlockBackend prevBackend = slot.backend;
        boolean hadMedia = (prevBackend != null);
        boolean hasNewMedia = (newBackend != null);
        if (!hadMedia && !hasNewMedia) {
            slot.label = null;
            return null;
        }
        slot.backend = newBackend;
        slot.label = mediaLabel;
        if (slot.opticalBurner) {
            byte[] defMp = OpticalScsiMediaBackend.createDefaultWriteParametersPage();
            System.arraycopy(defMp, 0, slot.fallbackWriteParamsPage, 0, defMp.length);
        }

        // Latch UNIT_ATTENTION / MEDIUM_MAY_HAVE_CHANGED (0x06/0x28/0x00)
        slot.unitAttentionAsc = ASC_MEDIUM_MAY_HAVE_CHANGED;
        slot.unitAttentionAscq = 0x00;

        if (!hadMedia && hasNewMedia) {
            slot.gesnMediaEvent = GESN_MEDIA_NEW_MEDIA;
        } else if (hadMedia && !hasNewMedia) {
            slot.gesnMediaEvent = GESN_MEDIA_REMOVAL;
        } else {
            slot.gesnMediaEvent = GESN_MEDIA_CHANGED;
        }

        int paramReason = (ASC_PARAMETERS_CHANGED & 0xFF) | ((ASCQ_CAPACITY_DATA_CHANGED & 0xFF) << 8);
        if (slot.kind == TargetKind.OPTICAL) {
            if ((slot.subscribedAsyncEvents & VIRTIO_SCSI_EVT_ASYNC_MEDIA_CHANGE) != 0) {
                enqueueEventLocked(VIRTIO_SCSI_T_ASYNC_NOTIFY, target, 0, VIRTIO_SCSI_EVT_ASYNC_MEDIA_CHANGE);
            }
            enqueueEventLocked(VIRTIO_SCSI_T_PARAM_CHANGE, target, 0, paramReason);
        } else {
            enqueueEventLocked(VIRTIO_SCSI_T_PARAM_CHANGE, target, 0, paramReason);
        }
        if (flushEventNow) {
            flushPendingEventsLocked();
        }
        return prevBackend;
    }

    /** Ejects media from a removable target ({@code replaceMedia(target, null, null)}). */
    public VirtioBlockDevice.BlockBackend ejectMedia(int target) {
        return replaceMedia(target, null, null, true);
    }

    /**
     * Ejects media from a removable target, deferring guest-RAM {@code eventq} flushing to
     * {@link #pollEvents()} when {@code flushEventNow} is {@code false}.
     */
    public VirtioBlockDevice.BlockBackend ejectMedia(int target, boolean flushEventNow) {
        return replaceMedia(target, null, null, flushEventNow);
    }

    public synchronized TargetState getTarget(int target) {
        if (target < 0 || target >= MAX_TARGETS) {
            return null;
        }
        return targets[target];
    }

    public synchronized VirtioBlockDevice.BlockBackend getBackend(int target) {
        TargetState slot = getTarget(target);
        return slot != null ? slot.backend : null;
    }

    public synchronized int getAttachedTargetCount() {
        int count = 0;
        for (int i = 0; i < MAX_TARGETS; i++) {
            if (targets[i] != null) {
                count++;
            }
        }
        return count;
    }

    /** Finds the first free target index in {@code [startTarget, endTarget]}, or {@code -1} if full. */
    public synchronized int findFreeTarget(int startTarget, int endTarget) {
        int lo = Math.max(0, startTarget);
        int hi = Math.min(MAX_TARGETS - 1, endTarget);
        for (int t = lo; t <= hi; t++) {
            if (targets[t] == null) {
                return t;
            }
        }
        return -1;
    }

    /** Detaches and returns all currently attached backends (for VM shutdown/teardown). */
    public synchronized List<VirtioBlockDevice.BlockBackend> detachAllBackends() {
        List<VirtioBlockDevice.BlockBackend> out = new ArrayList<VirtioBlockDevice.BlockBackend>();
        for (int i = 0; i < MAX_TARGETS; i++) {
            if (targets[i] != null) {
                if (targets[i].backend != null) {
                    out.add(targets[i].backend);
                }
                targets[i] = null;
            }
        }
        return out;
    }

    /** Enqueues a VirtIO-SCSI asynchronous event without touching guest RAM (flushed via {@link #pollEvents()}). */
    public synchronized void enqueueEvent(int eventType, int target, int lun, int reason) {
        enqueueEventLocked(eventType, target, lun, reason);
    }

    /** Explicitly enqueues a VirtIO-SCSI asynchronous event and delivers it if {@code eventq} is ready. */
    public synchronized void pushEvent(int eventType, int target, int lun, int reason) {
        enqueueEventLocked(eventType, target, lun, reason);
        flushPendingEventsLocked();
    }

    /** Attempts to flush any queued {@code eventq} notifications into newly posted guest buffers. */
    public synchronized void pollEvents() {
        flushPendingEventsLocked();
    }

    /** Attempts to flush any queued {@code eventq} notifications into newly posted guest buffers. */
    public synchronized void poll() {
        flushPendingEventsLocked();
    }

    private static void validateTargetIndex(int target) {
        if (target < 0 || target >= MAX_TARGETS) {
            throw new IllegalArgumentException("SCSI target must be in [0, " + (MAX_TARGETS - 1) + "]: " + target);
        }
    }

    // -------------------------------------------------------------------------
    // VirtIO-MMIO v2 Register Interface
    // -------------------------------------------------------------------------

    private long getDeviceFeatures() {
        return VIRTIO_F_VERSION_1 | VIRTIO_SCSI_F_HOTPLUG | VIRTIO_SCSI_F_CHANGE;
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
        if (cfgOff < 0 || cfgOff >= 36) {
            return 0;
        }
        int word;
        if (cfgOff < 4) {
            word = CONFIG_NUM_QUEUES;
            return (word >>> (cfgOff * 8)) & 0xFF;
        }
        if (cfgOff < 8) {
            word = CONFIG_SEG_MAX;
            return (word >>> ((cfgOff - 4) * 8)) & 0xFF;
        }
        if (cfgOff < 12) {
            word = CONFIG_MAX_SECTORS;
            return (word >>> ((cfgOff - 8) * 8)) & 0xFF;
        }
        if (cfgOff < 16) {
            word = CONFIG_CMD_PER_LUN;
            return (word >>> ((cfgOff - 12) * 8)) & 0xFF;
        }
        if (cfgOff < 20) {
            word = CONFIG_EVENT_INFO_SIZE;
            return (word >>> ((cfgOff - 16) * 8)) & 0xFF;
        }
        if (cfgOff < 24) {
            word = senseSize;
            return (word >>> ((cfgOff - 20) * 8)) & 0xFF;
        }
        if (cfgOff < 28) {
            word = cdbSize;
            return (word >>> ((cfgOff - 24) * 8)) & 0xFF;
        }
        if (cfgOff < 30) {
            word = CONFIG_MAX_CHANNEL;
            return (word >>> ((cfgOff - 28) * 8)) & 0xFF;
        }
        if (cfgOff < 32) {
            word = CONFIG_MAX_TARGET;
            return (word >>> ((cfgOff - 30) * 8)) & 0xFF;
        }
        word = CONFIG_MAX_LUN;
        return (word >>> ((cfgOff - 32) * 8)) & 0xFF;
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
            return DEVICE_ID_SCSI;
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
        synchronized (this) {
            writeConfigByteLocked(offset, value & 0xFF);
        }
    }

    @Override
    public void write16(long offset, int value) {
        synchronized (this) {
            writeConfigByteLocked(offset, value & 0xFF);
            writeConfigByteLocked(offset + 1L, (value >>> 8) & 0xFF);
        }
    }

    private void writeConfigByteLocked(long offset, int byteVal) {
        if (offset >= REG_CONFIG_BASE + 20L && offset < REG_CONFIG_BASE + 24L) {
            int shift = (int) ((offset - (REG_CONFIG_BASE + 20L)) * 8L);
            rawSenseSizeConfig = (rawSenseSizeConfig & ~(0xFF << shift)) | ((byteVal & 0xFF) << shift);
            if (rawSenseSizeConfig >= FIXED_SENSE_LEN && rawSenseSizeConfig <= 256) {
                senseSize = rawSenseSizeConfig;
            }
            return;
        }
        if (offset >= REG_CONFIG_BASE + 24L && offset < REG_CONFIG_BASE + 28L) {
            int shift = (int) ((offset - (REG_CONFIG_BASE + 24L)) * 8L);
            rawCdbSizeConfig = (rawCdbSizeConfig & ~(0xFF << shift)) | ((byteVal & 0xFF) << shift);
            if (rawCdbSizeConfig >= 16 && rawCdbSizeConfig <= 256) {
                cdbSize = rawCdbSizeConfig;
            }
        }
    }

    @Override
    public void write32(long offset, int value) {
        List<Integer> newlyEjected = null;
        synchronized (this) {
            if (offset == REG_CONFIG_BASE + 20L) {
                // Driver may configure sense_size (clamped safely to [18, 256]).
                rawSenseSizeConfig = value;
                if (value >= FIXED_SENSE_LEN && value <= 256) {
                    senseSize = value;
                }
                return;
            }
            if (offset == REG_CONFIG_BASE + 24L) {
                // Driver may configure cdb_size (clamped safely to [16, 256]).
                rawCdbSizeConfig = value;
                if (value >= 16 && value <= 256) {
                    cdbSize = value;
                }
                return;
            }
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
                if (value == QUEUE_CONTROL) {
                    processControlQueueLocked();
                } else if (value == QUEUE_EVENT) {
                    flushPendingEventsLocked();
                } else if (value == QUEUE_REQUEST) {
                    newlyEjected = processRequestQueueLocked();
                }
            } else if (offset == REG_INTERRUPT_ACK) {
                interruptStatus &= ~value;
                updateIrq();
            } else if (offset == REG_STATUS) {
                if (value == 0) {
                    reset();
                } else {
                    status = value & 0xFF;
                    if ((status & VIRTIO_CONFIG_S_DRIVER_OK) != 0) {
                        flushPendingEventsLocked();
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
        if (newlyEjected != null) {
            GuestEjectListener listener = this.guestEjectListener;
            if (listener != null) {
                for (int i = 0; i < newlyEjected.size(); i++) {
                    listener.onGuestEjectRequested(
                        newlyEjected.get(i)
                            .intValue());
                }
            }
        }
    }

    @Override
    public void write64(long offset, long value) {
        write32(offset, (int) value);
        write32(offset + 4L, (int) (value >>> 32));
    }

    // -------------------------------------------------------------------------
    // VirtQueue Ring Helpers
    // -------------------------------------------------------------------------

    private void readRamBytesInto(long addr, byte[] dst, int dstOff, int len) throws TrapException {
        if (len <= 0) {
            return;
        }
        ram.readBytes(addr, dst, dstOff, len);
    }

    private List<Descriptor> readDescriptorChain(VirtQueue q, int headIdx) throws TrapException {
        List<Descriptor> chain = new ArrayList<Descriptor>(8);
        int cur = headIdx;
        int limit = Math.min(q.num, 256);
        for (int step = 0; step < limit; step++) {
            if (cur < 0 || cur >= q.num) {
                break;
            }
            long descPtr = q.descAddr + (long) cur * 16L;
            readRamBytesInto(descPtr, descBuf, 0, 16);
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

    private static void splitReadWriteStreams(List<Descriptor> chain, List<Descriptor> outRead,
        List<Descriptor> outWrite) {
        for (int i = 0; i < chain.size(); i++) {
            Descriptor d = chain.get(i);
            if ((d.flags & VRING_DESC_F_WRITE) != 0) {
                outWrite.add(d);
            } else {
                outRead.add(d);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Queue 0: controlq (TMF & Async Notification Query/Subscribe)
    // -------------------------------------------------------------------------

    private void processControlQueueLocked() {
        VirtQueue cq = queues[QUEUE_CONTROL];
        if (!cq.ready || cq.num <= 0) {
            return;
        }
        boolean processedAny = false;
        try {
            int availIdx = ram.read16(cq.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(cq.num, 1);
            int processed = 0;
            while (cq.lastAvailIdx != availIdx && processed < maxIterations) {
                int ringSlot = cq.lastAvailIdx % cq.num;
                int headIdx = ram.read16(cq.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                cq.lastAvailIdx = (cq.lastAvailIdx + 1) & 0xFFFF;

                int written = handleControlChainLocked(cq, headIdx);
                pushUsed(cq, headIdx, written);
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
    }

    private int handleControlChainLocked(VirtQueue cq, int headIdx) throws TrapException {
        List<Descriptor> chain = readDescriptorChain(cq, headIdx);
        List<Descriptor> readDescs = new ArrayList<Descriptor>(4);
        List<Descriptor> writeDescs = new ArrayList<Descriptor>(4);
        splitReadWriteStreams(chain, readDescs, writeDescs);
        DescStream outStream = new DescStream(readDescs);
        DescStream inStream = new DescStream(writeDescs);

        if (outStream.totalBytes < 4L || inStream.totalBytes < 1L) {
            return 0;
        }
        byte[] typeBuf = new byte[4];
        outStream.readAt(this, 0L, typeBuf, 0, 4);
        int ctrlType = readU32LE(typeBuf, 0);

        if (ctrlType == VIRTIO_SCSI_T_TMF) {
            byte[] req = new byte[24];
            int respCode = VIRTIO_SCSI_S_FUNCTION_REJECTED;
            if (outStream.totalBytes >= 24L) {
                outStream.readAt(this, 0L, req, 0, 24);
                int subtype = readU32LE(req, 4);
                int target = parseTargetFromLun(req, 8);
                int lunId = parseLunIdFromLun(req, 8);
                switch (subtype) {
                    case VIRTIO_SCSI_T_TMF_ABORT_TASK:
                    case VIRTIO_SCSI_T_TMF_ABORT_TASK_SET:
                    case VIRTIO_SCSI_T_TMF_CLEAR_ACA:
                    case VIRTIO_SCSI_T_TMF_CLEAR_TASK_SET:
                    case VIRTIO_SCSI_T_TMF_I_T_NEXUS_RESET:
                    case VIRTIO_SCSI_T_TMF_LOGICAL_UNIT_RESET:
                    case VIRTIO_SCSI_T_TMF_QUERY_TASK:
                    case VIRTIO_SCSI_T_TMF_QUERY_TASK_SET:
                        if (target >= 0 && target < MAX_TARGETS && lunId == 0 && targets[target] != null) {
                            if (subtype == VIRTIO_SCSI_T_TMF_I_T_NEXUS_RESET
                                || subtype == VIRTIO_SCSI_T_TMF_LOGICAL_UNIT_RESET) {
                                targets[target].lastSenseKey = SENSE_NO_SENSE;
                                targets[target].lastSenseAsc = ASC_NONE;
                                targets[target].lastSenseAscq = 0;
                            }
                            respCode = VIRTIO_SCSI_S_FUNCTION_COMPLETE;
                        } else if (lunId != 0) {
                            respCode = VIRTIO_SCSI_S_INCORRECT_LUN;
                        } else {
                            // Even for unattached targets, TMF completion avoids host reset timeouts.
                            respCode = VIRTIO_SCSI_S_FUNCTION_COMPLETE;
                        }
                        break;
                    default:
                        respCode = VIRTIO_SCSI_S_FUNCTION_REJECTED;
                        break;
                }
            }
            byte[] resp = new byte[] { (byte) (respCode & 0xFF) };
            return inStream.writeAt(this, 0L, resp, 0, 1);
        }

        if (ctrlType == VIRTIO_SCSI_T_AN_QUERY || ctrlType == VIRTIO_SCSI_T_AN_SUBSCRIBE) {
            int supported = VIRTIO_SCSI_EVT_ASYNC_OPERATIONAL_CHANGE | VIRTIO_SCSI_EVT_ASYNC_MEDIA_CHANGE;
            int actual = 0;
            int respCode = VIRTIO_SCSI_S_FUNCTION_REJECTED;
            if (outStream.totalBytes >= 16L) {
                byte[] req = new byte[16];
                outStream.readAt(this, 0L, req, 0, 16);
                int target = parseTargetFromLun(req, 4);
                int lunId = parseLunIdFromLun(req, 4);
                int requested = readU32LE(req, 12);
                if (target < 0 || target >= MAX_TARGETS || targets[target] == null) {
                    respCode = VIRTIO_SCSI_S_BAD_TARGET;
                } else if (lunId != 0) {
                    respCode = VIRTIO_SCSI_S_INCORRECT_LUN;
                } else {
                    actual = requested & supported;
                    if (ctrlType == VIRTIO_SCSI_T_AN_SUBSCRIBE) {
                        targets[target].subscribedAsyncEvents = actual;
                    }
                    respCode = VIRTIO_SCSI_S_OK;
                }
            }
            byte[] resp = new byte[5];
            putU32LE(resp, 0, actual);
            resp[4] = (byte) (respCode & 0xFF);
            int writeLen = (int) Math.min(5L, inStream.totalBytes);
            return inStream.writeAt(this, 0L, resp, 0, writeLen);
        }

        byte[] resp = new byte[] { (byte) VIRTIO_SCSI_S_FUNCTION_REJECTED };
        return inStream.writeAt(this, 0L, resp, 0, 1);
    }

    // -------------------------------------------------------------------------
    // Queue 1: eventq (Hotplug & Media Change Notifications)
    // -------------------------------------------------------------------------

    private void enqueueEventLocked(int eventType, int target, int lun, int reason) {
        if (pendingEvents.size() >= MAX_PENDING_EVENTS) {
            eventsMissed = true;
            pendingEvents.pollFirst();
        }
        pendingEvents.addLast(new PendingEvent(eventType, target, lun, reason));
    }

    private void flushPendingEventsLocked() {
        VirtQueue eq = queues[QUEUE_EVENT];
        if ((status & VIRTIO_CONFIG_S_DRIVER_OK) == 0 || !eq.ready || eq.num <= 0 || pendingEvents.isEmpty()) {
            return;
        }
        boolean deliveredAny = false;
        try {
            int availIdx = ram.read16(eq.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(eq.num, 1);
            int delivered = 0;
            while (eq.lastAvailIdx != availIdx && delivered < maxIterations && !pendingEvents.isEmpty()) {
                int ringSlot = eq.lastAvailIdx % eq.num;
                int headIdx = ram.read16(eq.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                eq.lastAvailIdx = (eq.lastAvailIdx + 1) & 0xFFFF;

                List<Descriptor> chain = readDescriptorChain(eq, headIdx);
                List<Descriptor> readDescs = new ArrayList<Descriptor>(2);
                List<Descriptor> writeDescs = new ArrayList<Descriptor>(4);
                splitReadWriteStreams(chain, readDescs, writeDescs);
                DescStream inStream = new DescStream(writeDescs);

                PendingEvent ev = pendingEvents.pollFirst();
                int eventWord = ev.event;
                if (eventsMissed) {
                    eventWord |= VIRTIO_SCSI_T_EVENTS_MISSED;
                    eventsMissed = false;
                }
                byte[] pkt = new byte[EVENT_STRUCT_SIZE];
                putU32LE(pkt, 0, eventWord);
                encodeEventLun(pkt, 4, ev.target, ev.lun);
                putU32LE(pkt, 12, ev.reason);

                int written = inStream.writeAt(this, 0L, pkt, 0, EVENT_STRUCT_SIZE);
                pushUsed(eq, headIdx, written);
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

    /**
     * Encodes LUN address in {@code virtio_scsi_event.lun[8]} matching Linux
     * {@code virtscsi_handle_transport_reset} / {@code virtscsi_handle_param_change}:
     * {@code lun[0]=1, lun[1]=target, lun[2]=(lun>>8)&0x3F, lun[3]=lun&0xFF}.
     */
    private static void encodeEventLun(byte[] dst, int off, int target, int lun) {
        dst[off] = 1;
        dst[off + 1] = (byte) (target & 0xFF);
        dst[off + 2] = (byte) ((lun >>> 8) & 0x3F);
        dst[off + 3] = (byte) (lun & 0xFF);
        dst[off + 4] = 0;
        dst[off + 5] = 0;
        dst[off + 6] = 0;
        dst[off + 7] = 0;
    }

    private static int parseTargetFromLun(byte[] buf, int off) {
        if ((buf[off] & 0xFF) != 1) {
            return -1;
        }
        return buf[off + 1] & 0xFF;
    }

    private static int parseLunIdFromLun(byte[] buf, int off) {
        // Accept both peripheral (0x00) and flat-space (0x40) single-level LUN addressing.
        int hi = buf[off + 2] & 0x3F;
        int lo = buf[off + 3] & 0xFF;
        // Non-zero second-level LUN bytes indicate an unsupported multi-level LUN.
        if ((buf[off + 4] | buf[off + 5] | buf[off + 6] | buf[off + 7]) != 0) {
            return 0xFFFF;
        }
        return (hi << 8) | lo;
    }

    // -------------------------------------------------------------------------
    // Queue 2: requestq (SCSI CDB Execution Engine)
    // -------------------------------------------------------------------------

    private List<Integer> processRequestQueueLocked() {
        VirtQueue rq = queues[QUEUE_REQUEST];
        if (!rq.ready || rq.num <= 0) {
            return null;
        }
        List<Integer> newlyEjected = null;
        boolean processedAny = false;
        try {
            int availIdx = ram.read16(rq.availAddr + 2L) & 0xFFFF;
            int maxIterations = Math.max(rq.num, 1);
            int processed = 0;
            while (rq.lastAvailIdx != availIdx && processed < maxIterations) {
                int ringSlot = rq.lastAvailIdx % rq.num;
                int headIdx = ram.read16(rq.availAddr + 4L + (long) ringSlot * 2L) & 0xFFFF;
                rq.lastAvailIdx = (rq.lastAvailIdx + 1) & 0xFFFF;

                int[] ejectOut = new int[] { -1 };
                int written = handleRequestChainLocked(rq, headIdx, ejectOut);
                pushUsed(rq, headIdx, written);
                if (ejectOut[0] >= 0) {
                    if (newlyEjected == null) {
                        newlyEjected = new ArrayList<Integer>(2);
                    }
                    newlyEjected.add(Integer.valueOf(ejectOut[0]));
                }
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
        return newlyEjected;
    }

    private int handleRequestChainLocked(VirtQueue rq, int headIdx, int[] ejectTargetOut) throws TrapException {
        List<Descriptor> chain = readDescriptorChain(rq, headIdx);
        List<Descriptor> readDescs = new ArrayList<Descriptor>(8);
        List<Descriptor> writeDescs = new ArrayList<Descriptor>(8);
        splitReadWriteStreams(chain, readDescs, writeDescs);
        DescStream outStream = new DescStream(readDescs);
        DescStream inStream = new DescStream(writeDescs);

        int reqHdrLen = CMD_REQ_PREFIX_LEN + cdbSize;
        int respHdrLen = CMD_RESP_PREFIX_LEN + senseSize;
        if (inStream.totalBytes < (long) respHdrLen) {
            return 0;
        }

        CmdResult res = this.scratchResult;
        res.reset();

        if (outStream.totalBytes < (long) reqHdrLen) {
            res.virtioResponse = VIRTIO_SCSI_S_FAILURE;
            return writeCmdResp(inStream, respHdrLen, res);
        }

        byte[] reqHdr = new byte[reqHdrLen];
        outStream.readAt(this, 0L, reqHdr, 0, reqHdrLen);

        int target = parseTargetFromLun(reqHdr, 0);
        int lunId = parseLunIdFromLun(reqHdr, 0);
        byte[] cdb = new byte[cdbSize];
        System.arraycopy(reqHdr, CMD_REQ_PREFIX_LEN, cdb, 0, cdbSize);

        long dataOutLen = outStream.totalBytes - (long) reqHdrLen;
        long dataInCap = inStream.totalBytes - (long) respHdrLen;

        if (target < 0 || target >= MAX_TARGETS || targets[target] == null) {
            res.virtioResponse = VIRTIO_SCSI_S_BAD_TARGET;
            res.resid = (int) Math.min(Math.max(dataInCap, dataOutLen), (long) Integer.MAX_VALUE);
            return writeCmdResp(inStream, respHdrLen, res);
        }

        TargetState slot = targets[target];
        int opcode = cdb[0] & 0xFF;

        // Handle unsupported LUN != 0 per SPC-3
        if (lunId != 0) {
            if (opcode == CDB_INQUIRY) {
                executeInquiryUnsupportedLun(cdb, inStream, respHdrLen, dataInCap, res);
            } else if (opcode == CDB_REQUEST_SENSE) {
                executeRequestSenseUnsupportedLun(cdb, inStream, respHdrLen, dataInCap, res);
            } else {
                res.setCheckCondition(
                    SENSE_ILLEGAL_REQUEST,
                    ASC_LUN_NOT_SUPPORTED,
                    0x00,
                    (int) Math.min(Math.max(dataInCap, dataOutLen), (long) Integer.MAX_VALUE));
            }
            return writeCmdResp(inStream, respHdrLen, res);
        }

        // Deliver pending UNIT_ATTENTION on media-sensitive commands (never on INQUIRY/REPORT_LUNS/REQUEST_SENSE/GESN).
        if (slot.unitAttentionAsc != 0 && !isUnitAttentionExempt(opcode)) {
            int asc = slot.unitAttentionAsc;
            int ascq = slot.unitAttentionAscq;
            slot.unitAttentionAsc = 0;
            slot.unitAttentionAscq = 0;
            recordSense(slot, SENSE_UNIT_ATTENTION, asc, ascq);
            res.setCheckCondition(
                SENSE_UNIT_ATTENTION,
                asc,
                ascq,
                (int) Math.min(Math.max(dataInCap, dataOutLen), (long) Integer.MAX_VALUE));
            return writeCmdResp(inStream, respHdrLen, res);
        }

        executeScsiCommand(
            slot,
            opcode,
            cdb,
            outStream,
            reqHdrLen,
            dataOutLen,
            inStream,
            respHdrLen,
            dataInCap,
            res,
            ejectTargetOut);
        return writeCmdResp(inStream, respHdrLen, res);
    }

    private int writeCmdResp(DescStream inStream, int respHdrLen, CmdResult res) throws TrapException {
        byte[] respHdr = new byte[respHdrLen];
        int copySense = Math.min(res.senseLen, senseSize);
        putU32LE(respHdr, 0, copySense);
        putU32LE(respHdr, 4, res.resid);
        putU16LE(respHdr, 8, 0); // status_qualifier
        respHdr[10] = (byte) (res.scsiStatus & 0xFF);
        respHdr[11] = (byte) (res.virtioResponse & 0xFF);
        if (copySense > 0) {
            System.arraycopy(res.sense, 0, respHdr, CMD_RESP_PREFIX_LEN, copySense);
        }
        inStream.writeAt(this, 0L, respHdr, 0, respHdrLen);
        return respHdrLen + res.dataInWritten;
    }

    private static boolean isUnitAttentionExempt(int opcode) {
        return opcode == CDB_INQUIRY || opcode == CDB_REPORT_LUNS
            || opcode == CDB_REQUEST_SENSE
            || opcode == CDB_GET_EVENT_STATUS_NOTIFICATION
            || opcode == CDB_GET_CONFIGURATION
            || opcode == CDB_MECHANISM_STATUS;
    }

    private static void recordSense(TargetState slot, int senseKey, int asc, int ascq) {
        slot.lastSenseKey = senseKey & 0x0F;
        slot.lastSenseAsc = asc & 0xFF;
        slot.lastSenseAscq = ascq & 0xFF;
    }

    private void failCheckCondition(TargetState slot, int senseKey, int asc, int ascq, long resid, CmdResult res) {
        recordSense(slot, senseKey, asc, ascq);
        res.setCheckCondition(senseKey, asc, ascq, (int) Math.min(Math.max(0L, resid), (long) Integer.MAX_VALUE));
    }

    private void executeScsiCommand(TargetState slot, int opcode, byte[] cdb, DescStream outStream, int reqHdrLen,
        long dataOutLen, DescStream inStream, int respHdrLen, long dataInCap, CmdResult res, int[] ejectTargetOut)
        throws TrapException {
        switch (opcode) {
            case CDB_TEST_UNIT_READY:
                if (!slot.hasMedia()) {
                    failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, 0L, res);
                } else if (slot.getOpticalBackend() != null && slot.getOpticalBackend()
                    .isGuiBurnBusy()) {
                        failCheckCondition(
                            slot,
                            SENSE_NOT_READY,
                            ASC_LOGICAL_UNIT_NOT_READY,
                            ASCQ_NOT_READY_OPERATION_IN_PROGRESS,
                            0L,
                            res);
                    } else {
                        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
                    }
                return;

            case CDB_REQUEST_SENSE:
                executeRequestSense(slot, cdb, inStream, respHdrLen, dataInCap, res);
                return;

            case CDB_FORMAT_UNIT:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataOutLen, res);
                } else {
                    executeFormatUnit(slot, cdb, outStream, reqHdrLen, dataOutLen, res);
                }
                return;

            case CDB_INQUIRY:
                executeInquiry(slot, cdb, inStream, respHdrLen, dataInCap, res);
                return;

            case CDB_REPORT_LUNS:
                executeReportLuns(cdb, inStream, respHdrLen, dataInCap, res);
                return;

            case CDB_MODE_SELECT_6:
                executeModeSelect6(slot, cdb, outStream, reqHdrLen, dataOutLen, res);
                return;

            case CDB_MODE_SELECT_10:
                executeModeSelect10(slot, cdb, outStream, reqHdrLen, dataOutLen, res);
                return;

            case CDB_MODE_SENSE_6:
                executeModeSense6(slot, cdb, inStream, respHdrLen, dataInCap, res);
                return;

            case CDB_MODE_SENSE_10:
                executeModeSense10(slot, cdb, inStream, respHdrLen, dataInCap, res);
                return;

            case CDB_PREVENT_ALLOW_MEDIUM_REMOVAL:
                slot.preventRemoval = (cdb[4] & 0x01) != 0;
                recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
                return;

            case CDB_START_STOP_UNIT:
                executeStartStopUnit(slot, cdb, res, ejectTargetOut);
                return;

            case CDB_READ_FORMAT_CAPACITIES:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeReadFormatCapacities(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_READ_CAPACITY_10:
                executeReadCapacity10(slot, inStream, respHdrLen, dataInCap, res);
                return;

            case CDB_SERVICE_ACTION_IN_16: {
                int sa = cdb[1] & 0x1F;
                if (sa == CDB_SA_READ_CAPACITY_16) {
                    executeReadCapacity16(slot, cdb, inStream, respHdrLen, dataInCap, res);
                } else {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
                }
                return;
            }

            case CDB_READ_10: {
                long lba = readU32BE(cdb, 2) & 0xFFFF_FFFFL;
                long blocks = readU16BE(cdb, 7) & 0xFFFFL;
                executeReadBlocks(slot, lba, blocks, inStream, respHdrLen, dataInCap, res);
                return;
            }

            case CDB_READ_12: {
                long lba = readU32BE(cdb, 2) & 0xFFFF_FFFFL;
                long blocks = readU32BE(cdb, 6) & 0xFFFF_FFFFL;
                executeReadBlocks(slot, lba, blocks, inStream, respHdrLen, dataInCap, res);
                return;
            }

            case CDB_READ_16: {
                long lba = readU64BE(cdb, 2);
                long blocks = readU32BE(cdb, 10) & 0xFFFF_FFFFL;
                executeReadBlocks(slot, lba, blocks, inStream, respHdrLen, dataInCap, res);
                return;
            }

            case CDB_WRITE_10: {
                int rawLba = readU32BE(cdb, 2);
                long lba = rawLba & 0xFFFF_FFFFL;
                long blocks = readU16BE(cdb, 7) & 0xFFFFL;
                executeWriteBlocks(slot, lba, rawLba, true, blocks, outStream, reqHdrLen, dataOutLen, res);
                return;
            }

            case CDB_WRITE_12: {
                int rawLba = readU32BE(cdb, 2);
                long lba = rawLba & 0xFFFF_FFFFL;
                long blocks = readU32BE(cdb, 6) & 0xFFFF_FFFFL;
                executeWriteBlocks(slot, lba, rawLba, true, blocks, outStream, reqHdrLen, dataOutLen, res);
                return;
            }

            case CDB_WRITE_16: {
                long lba = readU64BE(cdb, 2);
                long blocks = readU32BE(cdb, 10) & 0xFFFF_FFFFL;
                executeWriteBlocks(slot, lba, 0, false, blocks, outStream, reqHdrLen, dataOutLen, res);
                return;
            }

            case CDB_SYNCHRONIZE_CACHE_10:
            case CDB_SYNCHRONIZE_CACHE_16:
                executeSynchronizeCache(slot, res);
                return;

            case CDB_READ_TOC:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeReadToc(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_GET_CONFIGURATION:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeGetConfiguration(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_GET_EVENT_STATUS_NOTIFICATION:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeGetEventStatusNotification(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_MECHANISM_STATUS:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeMechanismStatus(cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_READ_DISC_INFORMATION:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeReadDiscInformation(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_READ_TRACK_INFORMATION:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeReadTrackInformation(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_RESERVE_TRACK:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, 0L, res);
                } else {
                    executeReserveTrack(slot, cdb, res);
                }
                return;

            case CDB_SEND_OPC_INFORMATION:
                if (slot.kind != TargetKind.OPTICAL || !slot.isOpticalBurner()) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataOutLen, res);
                } else if (!slot.hasMedia()) {
                    failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataOutLen, res);
                } else {
                    recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
                }
                return;

            case CDB_CLOSE_TRACK_SESSION:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, 0L, res);
                } else {
                    executeCloseTrackSession(slot, cdb, res);
                }
                return;

            case CDB_READ_BUFFER_CAPACITY:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeReadBufferCapacity(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_SEND_CUE_SHEET:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataOutLen, res);
                } else {
                    executeSendCueSheet(slot, cdb, outStream, reqHdrLen, dataOutLen, res);
                }
                return;

            case CDB_BLANK:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, 0L, res);
                } else {
                    executeBlank(slot, cdb, res);
                }
                return;

            case CDB_GET_PERFORMANCE:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeGetPerformance(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_READ_DISC_STRUCTURE:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataInCap, res);
                } else {
                    executeReadDiscStructure(slot, cdb, inStream, respHdrLen, dataInCap, res);
                }
                return;

            case CDB_SET_STREAMING:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, dataOutLen, res);
                } else {
                    int paramLen = readU16BE(cdb, 9);
                    if ((long) paramLen > dataOutLen) {
                        res.virtioResponse = VIRTIO_SCSI_S_OVERRUN;
                        res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
                    } else {
                        res.resid = (int) Math.min(Math.max(0L, dataOutLen - (long) paramLen), (long) Integer.MAX_VALUE);
                        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
                    }
                }
                return;

            case CDB_SET_CD_SPEED:
                if (slot.kind != TargetKind.OPTICAL) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_COMMAND_OPCODE, 0x00, 0L, res);
                } else {
                    recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
                }
                return;

            default:
                failCheckCondition(
                    slot,
                    SENSE_ILLEGAL_REQUEST,
                    ASC_INVALID_COMMAND_OPCODE,
                    0x00,
                    Math.max(dataInCap, dataOutLen),
                    res);
                return;
        }
    }

    // -------------------------------------------------------------------------
    // Individual SPC / MMC / SBC Command Implementations
    // -------------------------------------------------------------------------

    private void writeDataInPayload(byte[] payload, int allocLen, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        int limit = (int) Math.min((long) Math.max(0, allocLen), dataInCap);
        int toWrite = Math.min(payload.length, limit);
        if (toWrite > 0) {
            inStream.writeAt(this, respHdrLen, payload, 0, toWrite);
        }
        res.dataInWritten = toWrite;
        long residual = dataInCap - (long) toWrite;
        res.resid = (int) Math.min(Math.max(0L, residual), (long) Integer.MAX_VALUE);
    }

    private void executeRequestSense(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        int allocLen = cdb[4] & 0xFF;
        int sk;
        int asc;
        int ascq;
        if (slot.unitAttentionAsc != 0) {
            sk = SENSE_UNIT_ATTENTION;
            asc = slot.unitAttentionAsc;
            ascq = slot.unitAttentionAscq;
            slot.unitAttentionAsc = 0;
            slot.unitAttentionAscq = 0;
        } else if (slot.lastSenseKey != SENSE_NO_SENSE || slot.lastSenseAsc != ASC_NONE) {
            sk = slot.lastSenseKey;
            asc = slot.lastSenseAsc;
            ascq = slot.lastSenseAscq;
            slot.lastSenseKey = SENSE_NO_SENSE;
            slot.lastSenseAsc = ASC_NONE;
            slot.lastSenseAscq = 0;
        } else if (!slot.hasMedia()) {
            sk = SENSE_NOT_READY;
            asc = ASC_MEDIUM_NOT_PRESENT;
            ascq = 0x00;
        } else {
            sk = SENSE_NO_SENSE;
            asc = ASC_NONE;
            ascq = 0x00;
        }
        byte[] data = new byte[FIXED_SENSE_LEN];
        data[0] = 0x70;
        data[2] = (byte) (sk & 0x0F);
        data[7] = (byte) (FIXED_SENSE_LEN - 8);
        data[12] = (byte) (asc & 0xFF);
        data[13] = (byte) (ascq & 0xFF);
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeRequestSenseUnsupportedLun(byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        int allocLen = cdb[4] & 0xFF;
        byte[] data = new byte[FIXED_SENSE_LEN];
        data[0] = 0x70;
        data[2] = (byte) (SENSE_ILLEGAL_REQUEST & 0x0F);
        data[7] = (byte) (FIXED_SENSE_LEN - 8);
        data[12] = (byte) (ASC_LUN_NOT_SUPPORTED & 0xFF);
        data[13] = 0x00;
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeInquiryUnsupportedLun(byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        int allocLen = readU16BE(cdb, 3);
        byte[] data = new byte[36];
        data[0] = 0x7F; // PQ=3 (LUN not supported/connected), device type=0x1F
        data[2] = 0x05; // SPC-3
        data[3] = 0x02; // Response Data Format
        data[4] = 31;
        writeAsciiPadded(data, 8, "OCRISCV", 8);
        writeAsciiPadded(data, 16, "No LUN", 16);
        writeAsciiPadded(data, 32, "0.15", 4);
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeInquiry(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        boolean evpd = (cdb[1] & 0x01) != 0;
        int pageCode = cdb[2] & 0xFF;
        int allocLen = readU16BE(cdb, 3);

        if (!evpd) {
            if (pageCode != 0) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
                return;
            }
            byte[] data = new byte[36];
            data[0] = (byte) (slot.kind.scsiDeviceType & 0x1F);
            data[1] = (byte) (slot.kind.removable ? 0x80 : 0x00);
            data[2] = 0x05; // SPC-3
            data[3] = 0x02; // Response Data Format = 2
            data[4] = 31; // Additional length (36 - 5)
            data[7] = 0x02; // CmdQue = 1
            writeAsciiPadded(data, 8, "OCRISCV", 8);
            writeAsciiPadded(data, 16, slot.productId, 16);
            writeAsciiPadded(data, 32, "0.15", 4);
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }

        // EVPD pages: 0x00 (Supported VPD), 0x80 (Unit Serial), 0x83 (Device Identification)
        if (pageCode == 0x00) {
            byte[] data = new byte[] { (byte) (slot.kind.scsiDeviceType & 0x1F), 0x00, 0x00, 0x03, 0x00, (byte) 0x80,
                (byte) 0x83 };
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }
        if (pageCode == 0x80) {
            String serial = String.format("OCRISCV-SCSI-T%02d", slot.target);
            byte[] serialBytes = serial.getBytes(StandardCharsets.US_ASCII);
            byte[] data = new byte[4 + serialBytes.length];
            data[0] = (byte) (slot.kind.scsiDeviceType & 0x1F);
            data[1] = (byte) 0x80;
            data[2] = 0x00;
            data[3] = (byte) serialBytes.length;
            System.arraycopy(serialBytes, 0, data, 4, serialBytes.length);
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }
        if (pageCode == 0x83) {
            String id = String.format("OCRISCV OCRISCV-SCSI-T%02d", slot.target);
            byte[] idBytes = id.getBytes(StandardCharsets.US_ASCII);
            int descLen = 4 + idBytes.length;
            byte[] data = new byte[4 + descLen];
            data[0] = (byte) (slot.kind.scsiDeviceType & 0x1F);
            data[1] = (byte) 0x83;
            putU16BE(data, 2, descLen);
            data[4] = 0x02; // Code Set: ASCII
            data[5] = 0x01; // Designator Type: T10 Vendor ID based
            data[6] = 0x00;
            data[7] = (byte) idBytes.length;
            System.arraycopy(idBytes, 0, data, 8, idBytes.length);
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }
        failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
    }

    private void executeReportLuns(byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap, CmdResult res)
        throws TrapException {
        long allocLenLong = readU32BE(cdb, 6) & 0xFFFF_FFFFL;
        int allocLen = (int) Math.min(allocLenLong, (long) Integer.MAX_VALUE);
        // Only LUN 0 is present: 8-byte header + one 8-byte LUN entry (= 0).
        byte[] data = new byte[16];
        putU32BE(data, 0, 8); // LUN list length = 8 bytes
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeModeSelect6(TargetState slot, byte[] cdb, DescStream outStream, int reqHdrLen, long dataOutLen,
        CmdResult res) throws TrapException {
        int paramLen = cdb[4] & 0xFF;
        executeModeSelect(slot, paramLen, 4, false, outStream, reqHdrLen, dataOutLen, res);
    }

    private void executeModeSelect10(TargetState slot, byte[] cdb, DescStream outStream, int reqHdrLen, long dataOutLen,
        CmdResult res) throws TrapException {
        int paramLen = readU16BE(cdb, 7);
        executeModeSelect(slot, paramLen, 8, true, outStream, reqHdrLen, dataOutLen, res);
    }

    private void executeModeSelect(TargetState slot, int paramLen, int headerLen, boolean is10Byte,
        DescStream outStream, int reqHdrLen, long dataOutLen, CmdResult res) throws TrapException {
        if (paramLen == 0) {
            res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
            recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
            return;
        }
        if ((long) paramLen > dataOutLen) {
            res.virtioResponse = VIRTIO_SCSI_S_OVERRUN;
            res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
            return;
        }
        if (paramLen < headerLen || paramLen > 4096) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_PARAM_LIST, 0x00, dataOutLen, res);
            return;
        }
        byte[] buf = new byte[paramLen];
        outStream.readAt(this, (long) reqHdrLen, buf, 0, paramLen);
        int bdLen = is10Byte ? readU16BE(buf, 6) : (buf[3] & 0xFF);
        int off = headerLen + bdLen;
        if (off > paramLen) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_PARAM_LIST, 0x00, dataOutLen, res);
            return;
        }
        while (off < paramLen) {
            if (off + 2 > paramLen) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_PARAM_LIST, 0x00, dataOutLen, res);
                return;
            }
            int pageCode = buf[off] & 0x3F;
            int pageLen = buf[off + 1] & 0xFF;
            if (off + 2 + pageLen > paramLen) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_PARAM_LIST, 0x00, dataOutLen, res);
                return;
            }
            if (pageCode == 0x05) {
                if (!slot.isOpticalBurner() || pageLen < 8 || pageLen > 50) {
                    failCheckCondition(
                        slot,
                        SENSE_ILLEGAL_REQUEST,
                        ASC_INVALID_FIELD_IN_PARAM_LIST,
                        0x00,
                        dataOutLen,
                        res);
                    return;
                }
                int writeType = buf[off + 2] & 0x0F;
                if (writeType > 2) {
                    // Support Packet/Incremental (0), TAO (1), and SAO/DAO (2) for 2048B Mode 1 burning.
                    failCheckCondition(
                        slot,
                        SENSE_ILLEGAL_REQUEST,
                        ASC_INVALID_FIELD_IN_PARAM_LIST,
                        0x00,
                        dataOutLen,
                        res);
                    return;
                }
                byte[] updated = slot.getWriteParamsPageCopy();
                System.arraycopy(buf, off, updated, 0, Math.min(2 + pageLen, updated.length));
                slot.setWriteParamsPage(updated);
            } else if (pageCode == 0x01 || pageCode == 0x08 || pageCode == 0x1C || pageCode == 0x2A) {
                // Accept benign error-recovery / caching / informational / capabilities mode select pages cleanly.
            } else {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_PARAM_LIST, 0x00, dataOutLen, res);
                return;
            }
            off += 2 + pageLen;
        }
        res.resid = (int) Math.min(Math.max(0L, dataOutLen - (long) paramLen), (long) Integer.MAX_VALUE);
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void executeModeSense6(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        int pc = (cdb[2] >>> 6) & 0x03;
        int pageCode = cdb[2] & 0x3F;
        int allocLen = cdb[4] & 0xFF;
        byte[] pages = buildModePages(slot, pageCode, pc);
        if (pages == null) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
            return;
        }
        byte[] data = new byte[4 + pages.length];
        data[0] = (byte) Math.min(255, data.length - 1);
        data[1] = 0x00; // Medium type
        data[2] = (byte) (slot.isModeHeaderWriteProtected() ? 0x80 : 0x00); // WP bit 7
        data[3] = 0x00; // Block descriptor length = 0
        System.arraycopy(pages, 0, data, 4, pages.length);
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeModeSense10(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        int pc = (cdb[2] >>> 6) & 0x03;
        int pageCode = cdb[2] & 0x3F;
        int allocLen = readU16BE(cdb, 7);
        byte[] pages = buildModePages(slot, pageCode, pc);
        if (pages == null) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
            return;
        }
        byte[] data = new byte[8 + pages.length];
        putU16BE(data, 0, data.length - 2);
        data[2] = 0x00;
        data[3] = (byte) (slot.isModeHeaderWriteProtected() ? 0x80 : 0x00); // WP bit 7
        putU16BE(data, 6, 0); // Block descriptor length = 0
        System.arraycopy(pages, 0, data, 8, pages.length);
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private static byte[] buildModePages(TargetState slot, int pageCode, int pc) {
        if (pageCode == 0x00) {
            return new byte[0];
        }
        if (pageCode == 0x01) {
            return buildErrorRecoveryModePage(pc);
        }
        if (pageCode == 0x05 && slot.isOpticalBurner()) {
            return buildWriteParametersModePage(slot, pc);
        }
        if (pageCode == 0x08) {
            return buildCachingModePage(slot, pc);
        }
        if (pageCode == 0x1C) {
            // Informational Exceptions Control Mode Page (12 bytes)
            byte[] p = new byte[12];
            p[0] = 0x1C;
            p[1] = 10;
            return p;
        }
        if (pageCode == 0x2A && slot.kind == TargetKind.OPTICAL) {
            return buildCdCapabilitiesModePage(slot, pc);
        }
        if (pageCode == 0x3F) {
            byte[] errRec = buildErrorRecoveryModePage(pc);
            byte[] cache = buildCachingModePage(slot, pc);
            if (slot.kind == TargetKind.OPTICAL) {
                byte[] caps = buildCdCapabilitiesModePage(slot, pc);
                if (slot.isOpticalBurner()) {
                    byte[] wp = buildWriteParametersModePage(slot, pc);
                    byte[] combined = new byte[errRec.length + wp.length + cache.length + caps.length];
                    int off = 0;
                    System.arraycopy(errRec, 0, combined, off, errRec.length);
                    off += errRec.length;
                    System.arraycopy(wp, 0, combined, off, wp.length);
                    off += wp.length;
                    System.arraycopy(cache, 0, combined, off, cache.length);
                    off += cache.length;
                    System.arraycopy(caps, 0, combined, off, caps.length);
                    return combined;
                }
                byte[] combined = new byte[errRec.length + cache.length + caps.length];
                int off = 0;
                System.arraycopy(errRec, 0, combined, off, errRec.length);
                off += errRec.length;
                System.arraycopy(cache, 0, combined, off, cache.length);
                off += cache.length;
                System.arraycopy(caps, 0, combined, off, caps.length);
                return combined;
            }
            byte[] combined = new byte[errRec.length + cache.length];
            System.arraycopy(errRec, 0, combined, 0, errRec.length);
            System.arraycopy(cache, 0, combined, errRec.length, cache.length);
            return combined;
        }
        return null;
    }

    private static byte[] buildErrorRecoveryModePage(int pc) {
        // Read/Write Error Recovery Mode Page (MMC-3/5 Section 7.2, 12 bytes)
        byte[] p = new byte[12];
        p[0] = 0x01; // Page Code = 0x01, PS=0
        p[1] = 10; // Page Length = 10 (total 12 bytes)
        if (pc == 1) {
            p[2] = 0x37; // Changeable Error Recovery Parameter bits
            p[3] = (byte) 0xFF; // Read Retry Count
            p[8] = (byte) 0xFF; // Write Retry Count
        } else {
            p[2] = 0x00;
            p[3] = 0x05; // Read Retry Count = 5
            p[8] = 0x05; // Write Retry Count = 5
        }
        return p;
    }

    private static byte[] buildWriteParametersModePage(TargetState slot, int pc) {
        if (pc == 1) {
            return OpticalScsiMediaBackend.createChangeableWriteParametersPage();
        }
        if (pc == 2) {
            return OpticalScsiMediaBackend.createDefaultWriteParametersPage();
        }
        return slot.getWriteParamsPageCopy();
    }

    private static byte[] buildCachingModePage(TargetState slot, int pc) {
        byte[] p = new byte[20];
        p[0] = 0x08;
        p[1] = 18;
        if (pc != 1) {
            p[2] = (byte) (slot.isModeHeaderWriteProtected() ? 0x00 : 0x04); // WCE=1 for writable targets
        }
        return p;
    }

    private static byte[] buildCdCapabilitiesModePage(TargetState slot, int pc) {
        byte[] p = new byte[28];
        p[0] = 0x2A;
        p[1] = 26;
        if (pc == 1) {
            // Capabilities page is read-only (no changeable fields).
            return p;
        }
        if (slot.isOpticalBurner()) {
            p[2] = 0x3F; // Reads CD-R, CD-RW, Method 2, DVD-ROM, DVD-R, DVD-RAM
            p[3] = 0x17; // Writes CD-R (0x01) | CD-RW (0x02) | Test Write (0x04) | DVD-R (0x10) -> Linux CDC_CD_RW
            p[4] = 0x71; // Multisession, Mode 2 Form 1/2
            p[5] = 0x00;
            p[6] = 0x29; // Tray loading mechanism (1<<5) | Eject (1<<3) | Lock (1<<0)
            p[7] = 0x00;
            putU16BE(p, 8, 0x1B90); // Max read speed ~40x (7056 KB/s)
            putU16BE(p, 12, 0x0800); // 2048 KiB buffer
            putU16BE(p, 14, 0x1B90); // Current read speed ~40x
            putU16BE(p, 18, 0x1B90); // Obsolete max write speed ~40x
            putU16BE(p, 20, 0x1B90); // Current write speed ~40x
            putU16BE(p, 26, 0x1B90); // Selected write speed ~40x
        } else {
            p[2] = 0x3B; // Reads CD-R, CD-RW, Method 2, DVD-ROM, DVD-R
            p[3] = 0x00; // Read-only drive: zero write capability bits -> Linux set_disk_ro(1)
            p[4] = 0x71; // Multisession, Mode 2 Form 1/2
            p[5] = 0x00;
            p[6] = 0x29; // Tray loading mechanism (1<<5) | Eject (1<<3) | Lock (1<<0)
            p[7] = 0x00;
            putU16BE(p, 8, 0x1B90); // Max read speed ~40x
            putU16BE(p, 12, 0x0800); // 2048 KiB buffer
            putU16BE(p, 14, 0x1B90); // Current read speed ~40x
        }
        return p;
    }

    private void executeStartStopUnit(TargetState slot, byte[] cdb, CmdResult res, int[] ejectTargetOut) {
        boolean start = (cdb[4] & 0x01) != 0;
        boolean loEj = (cdb[4] & 0x02) != 0;
        if (loEj && !start && slot.kind.removable) {
            pendingGuestEjects.addLast(Integer.valueOf(slot.target));
            ejectTargetOut[0] = slot.target;
        }
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void executeReadCapacity10(TargetState slot, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataInCap, res);
            return;
        }
        if (slot.kind == TargetKind.OPTICAL && slot.isBlankOpticalMedia()) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
            return;
        }
        long totalBlocks = slot.getTotalBlocks();
        long lastLba = (totalBlocks > 0L) ? Math.min(totalBlocks - 1L, 0xFFFF_FFFFL) : 0L;
        byte[] data = new byte[8];
        putU32BE(data, 0, (int) lastLba);
        putU32BE(data, 4, slot.kind.sectorSize);
        writeDataInPayload(data, 8, inStream, respHdrLen, dataInCap, res);
    }

    private void executeReadCapacity16(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataInCap, res);
            return;
        }
        if (slot.kind == TargetKind.OPTICAL && slot.isBlankOpticalMedia()) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
            return;
        }
        long allocLong = readU32BE(cdb, 10) & 0xFFFF_FFFFL;
        int allocLen = (int) Math.min(allocLong, (long) Integer.MAX_VALUE);
        long totalBlocks = slot.getTotalBlocks();
        long lastLba = (totalBlocks > 0L) ? (totalBlocks - 1L) : 0L;
        byte[] data = new byte[32];
        putU64BE(data, 0, lastLba);
        putU32BE(data, 8, slot.kind.sectorSize);
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeReadBlocks(TargetState slot, long lba, long blocks, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataInCap, res);
            return;
        }
        long totalBlocks = slot.getTotalBlocks();
        long blockSize = slot.kind.sectorSize;

        // Strictly validate all LBA/length bounds in 64-bit long (zero int or long overflow).
        if (lba < 0L || blocks < 0L) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataInCap, res);
            return;
        }
        if (blocks == 0L) {
            long limitBlocks = (slot.kind == TargetKind.OPTICAL && slot.getOpticalBackend() != null)
                ? slot.getOpticalCapacityBlocks()
                : totalBlocks;
            if (limitBlocks > 0L && lba >= limitBlocks) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataInCap, res);
                return;
            }
            res.dataInWritten = 0;
            res.resid = (int) Math.min(dataInCap, (long) Integer.MAX_VALUE);
            return;
        }
        if (slot.kind == TargetKind.OPTICAL && slot.getOpticalBackend() != null) {
            OpticalScsiMediaBackend opt = slot.getOpticalBackend();
            long capBlocks = opt.getCapacityBlocks();
            if (lba >= capBlocks || blocks > capBlocks - lba) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataInCap, res);
                return;
            }
            if (opt.isBlank() || lba >= totalBlocks || blocks > totalBlocks - lba) {
                failCheckCondition(slot, SENSE_BLANK_CHECK, ASC_NONE, 0x00, dataInCap, res);
                return;
            }
        } else if (lba >= totalBlocks || blocks > totalBlocks - lba) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataInCap, res);
            return;
        }
        if (blocks > (long) MAX_TRANSFER_BYTES / blockSize) {
            res.virtioResponse = VIRTIO_SCSI_S_OVERRUN;
            res.resid = (int) Math.min(dataInCap, (long) Integer.MAX_VALUE);
            return;
        }

        long totalBytesLong = blocks * blockSize;
        if (totalBytesLong > dataInCap) {
            res.virtioResponse = VIRTIO_SCSI_S_OVERRUN;
            res.resid = (int) Math.min(dataInCap, (long) Integer.MAX_VALUE);
            return;
        }

        long curByteOff = lba * blockSize;
        long backendSize = slot.backend.getSizeBytes();
        int totalBytes = (int) totalBytesLong;
        int transferred = 0;
        try {
            while (transferred < totalBytes) {
                int chunk = Math.min(DMA_CHUNK_BYTES, totalBytes - transferred);
                long availInBackend = Math.max(0L, Math.min((long) chunk, backendSize - curByteOff));
                int readFromBackend = (int) availInBackend;
                if (readFromBackend > 0) {
                    slot.backend.read(curByteOff, dmaChunk, 0, readFromBackend);
                }
                if (readFromBackend < chunk) {
                    // Zero-pad partial final optical 2048-byte sector if image size wasn't 2048-aligned.
                    Arrays.fill(dmaChunk, readFromBackend, chunk, (byte) 0);
                }
                inStream.writeAt(this, (long) respHdrLen + (long) transferred, dmaChunk, 0, chunk);
                curByteOff += (long) chunk;
                transferred += chunk;
            }
        } catch (IOException e) {
            failCheckCondition(slot, SENSE_MEDIUM_ERROR, ASC_UNRECOVERED_READ_ERROR, 0x00, dataInCap, res);
            return;
        }

        res.dataInWritten = transferred;
        long residLong = dataInCap - (long) transferred;
        res.resid = (int) Math.min(Math.max(0L, residLong), (long) Integer.MAX_VALUE);
    }

    private void executeWriteBlocks(TargetState slot, long lba, int rawSignedLba, boolean is32BitLba, long blocks,
        DescStream outStream, int reqHdrLen, long dataOutLen, CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataOutLen, res);
            return;
        }
        if (slot.isReadOnlyEffective()) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, dataOutLen, res);
            return;
        }

        if (slot.kind == TargetKind.OPTICAL) {
            executeOpticalWriteBlocks(slot, lba, rawSignedLba, is32BitLba, blocks, outStream, reqHdrLen, dataOutLen,
                res);
            return;
        }

        long totalBlocks = slot.getTotalBlocks();
        long blockSize = slot.kind.sectorSize;

        if (lba < 0L || blocks < 0L) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataOutLen, res);
            return;
        }
        if (blocks == 0L) {
            if (totalBlocks > 0L && lba >= totalBlocks) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataOutLen, res);
                return;
            }
            res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
            return;
        }
        if (lba >= totalBlocks || blocks > totalBlocks - lba) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataOutLen, res);
            return;
        }
        if (blocks > (long) MAX_TRANSFER_BYTES / blockSize) {
            res.virtioResponse = VIRTIO_SCSI_S_OVERRUN;
            res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
            return;
        }

        long totalBytesLong = blocks * blockSize;
        if (totalBytesLong > dataOutLen) {
            res.virtioResponse = VIRTIO_SCSI_S_OVERRUN;
            res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
            return;
        }

        long curByteOff = lba * blockSize;
        int totalBytes = (int) totalBytesLong;
        int transferred = 0;
        try {
            while (transferred < totalBytes) {
                int chunk = Math.min(DMA_CHUNK_BYTES, totalBytes - transferred);
                outStream.readAt(this, (long) reqHdrLen + (long) transferred, dmaChunk, 0, chunk);
                slot.backend.write(curByteOff, dmaChunk, 0, chunk);
                curByteOff += (long) chunk;
                transferred += chunk;
            }
        } catch (IOException e) {
            failCheckCondition(slot, SENSE_MEDIUM_ERROR, ASC_WRITE_ERROR, 0x00, dataOutLen, res);
            return;
        }

        long residLong = dataOutLen - (long) transferred;
        res.resid = (int) Math.min(Math.max(0L, residLong), (long) Integer.MAX_VALUE);
    }

    private void executeOpticalWriteBlocks(TargetState slot, long lba, int rawSignedLba, boolean is32BitLba,
        long blocks, DescStream outStream, int reqHdrLen, long dataOutLen, CmdResult res) throws TrapException {
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        if (!slot.isOpticalBurner() || opt == null || opt.isReadOnly()) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, dataOutLen, res);
            return;
        }
        if (opt.isServerIsoBacked() && !(opt.getMediaType() == DiscMediaType.EVDRW && opt.isErasable() && lba == 0L)) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, dataOutLen, res);
            return;
        }

        long capBlocks = opt.getCapacityBlocks();
        long blockSize = SECTOR_SIZE_OPTICAL;
        boolean isSaoPregap = is32BitLba && opt.isCueSheetActive() && rawSignedLba < 0 && rawSignedLba >= -450;

        if (blocks < 0L || (!isSaoPregap && lba < 0L)) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataOutLen, res);
            return;
        }
        if (blocks == 0L) {
            if (!isSaoPregap && lba > capBlocks) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataOutLen, res);
                return;
            }
            res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
            recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
            return;
        }
        if (blocks > (long) MAX_TRANSFER_BYTES / blockSize) {
            res.virtioResponse = VIRTIO_SCSI_S_OVERRUN;
            res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
            return;
        }
        long totalBytesLong = blocks * blockSize;
        if (totalBytesLong > dataOutLen) {
            res.virtioResponse = VIRTIO_SCSI_S_OVERRUN;
            res.resid = (int) Math.min(dataOutLen, (long) Integer.MAX_VALUE);
            return;
        }

        long skipBytesLong = 0L;
        long effectiveLba = lba;
        long effectiveBlocks = blocks;
        if (isSaoPregap) {
            // MMC-3 CD-ROM SAO pregap: libburn writes signed negative LBAs (-150..-1, e.g. 0xFFFFFF6A)
            // before Track 1 Index 01 (LBA 0). Discard pregap sectors without writing them to burned.iso,
            // and handle writes that straddle LBA 0 (e.g. -6..+9) seamlessly.
            long endSigned = (long) rawSignedLba + blocks;
            if (endSigned <= 0L) {
                OpticalScsiMediaBackend.PowerCheckResult powerRes = opt.checkPowerAndBusyState();
                if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.GUI_BUSY) {
                    failCheckCondition(
                        slot,
                        SENSE_NOT_READY,
                        ASC_LOGICAL_UNIT_NOT_READY,
                        ASCQ_NOT_READY_OPERATION_IN_PROGRESS,
                        dataOutLen,
                        res);
                    return;
                }
                if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.NO_POWER) {
                    failCheckCondition(
                        slot,
                        SENSE_NOT_READY,
                        ASC_LOGICAL_UNIT_NOT_READY,
                        ASCQ_NOT_READY_CAUSE_NOT_REPORTABLE,
                        dataOutLen,
                        res);
                    return;
                }
                opt.markScsiBurnActivity();
                int totalBytes = (int) totalBytesLong;
                int consumed = 0;
                while (consumed < totalBytes) {
                    int chunk = Math.min(DMA_CHUNK_BYTES, totalBytes - consumed);
                    outStream.readAt(this, (long) reqHdrLen + (long) consumed, dmaChunk, 0, chunk);
                    consumed += chunk;
                }
                res.resid = (int) Math.min(Math.max(0L, dataOutLen - (long) consumed), (long) Integer.MAX_VALUE);
                recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
                return;
            }
            long pregapBlocks = -(long) rawSignedLba;
            skipBytesLong = pregapBlocks * blockSize;
            effectiveLba = 0L;
            effectiveBlocks = endSigned;
        }

        if (effectiveLba >= capBlocks || effectiveBlocks > capBlocks - effectiveLba) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataOutLen, res);
            return;
        }

        double energyCost = (double) effectiveBlocks * OpticalScsiMediaBackend.COST_PER_SECTOR_WRITE;
        OpticalScsiMediaBackend.PowerCheckResult powerRes = opt.tryDebitPower(energyCost);
        if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.GUI_BUSY) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_OPERATION_IN_PROGRESS,
                dataOutLen,
                res);
            return;
        }
        if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.NO_POWER) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_CAUSE_NOT_REPORTABLE,
                dataOutLen,
                res);
            return;
        }

        opt.markScsiBurnActivity();

        int totalBytes = (int) totalBytesLong;
        if (opt.isTestWrite()) {
            // Test Write mode: simulate full streaming without modifying host .iso or media metadata.
            int consumed = 0;
            while (consumed < totalBytes) {
                int chunk = Math.min(DMA_CHUNK_BYTES, totalBytes - consumed);
                outStream.readAt(this, (long) reqHdrLen + (long) consumed, dmaChunk, 0, chunk);
                consumed += chunk;
            }
            res.resid = (int) Math.min(Math.max(0L, dataOutLen - (long) consumed), (long) Integer.MAX_VALUE);
            recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
            return;
        }

        int skipBytes = (int) skipBytesLong;
        int skipped = 0;
        while (skipped < skipBytes) {
            int chunk = Math.min(DMA_CHUNK_BYTES, skipBytes - skipped);
            outStream.readAt(this, (long) reqHdrLen + (long) skipped, dmaChunk, 0, chunk);
            skipped += chunk;
        }

        long curByteOff = effectiveLba * blockSize;
        int writeBytes = totalBytes - skipBytes;
        int transferred = 0;
        try {
            while (transferred < writeBytes) {
                int chunk = Math.min(DMA_CHUNK_BYTES, writeBytes - transferred);
                outStream.readAt(this, (long) reqHdrLen + (long) skipBytes + (long) transferred, dmaChunk, 0, chunk);
                opt.write(curByteOff, dmaChunk, 0, chunk);
                curByteOff += (long) chunk;
                transferred += chunk;
            }
        } catch (IOException e) {
            failCheckCondition(slot, SENSE_MEDIUM_ERROR, ASC_WRITE_ERROR, 0x00, dataOutLen, res);
            return;
        }

        long residLong = dataOutLen - (long) totalBytes;
        res.resid = (int) Math.min(Math.max(0L, residLong), (long) Integer.MAX_VALUE);
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void emitCapacityParamChangeLocked(TargetState slot) {
        int paramReason = (ASC_PARAMETERS_CHANGED & 0xFF) | ((ASCQ_CAPACITY_DATA_CHANGED & 0xFF) << 8);
        enqueueEventLocked(VIRTIO_SCSI_T_PARAM_CHANGE, slot.target, 0, paramReason);
        flushPendingEventsLocked();
    }

    private void executeSynchronizeCache(TargetState slot, CmdResult res) {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, 0L, res);
            return;
        }
        if (slot.kind == TargetKind.OPTICAL) {
            OpticalScsiMediaBackend opt = slot.getOpticalBackend();
            if (slot.isOpticalBurner() && opt != null && !opt.isReadOnly()) {
                try {
                    boolean autoCloseSaoDao = opt.isSessionOpen() && (opt.isCueSheetActive()
                        || (opt.isDaoWriteMode() && opt.getReservedBlocks() > 0L
                            && opt.getWrittenBlocks() >= opt.getReservedBlocks()));
                    boolean notifyCap;
                    if (autoCloseSaoDao) {
                        notifyCap = opt.commitSyncOrClose(true, true);
                    } else {
                        if (opt.isTestWrite() && opt.isCueSheetActive()) {
                            opt.setCueSheetActive(false);
                        }
                        notifyCap = opt.commitSyncOrClose(false, false);
                    }
                    if (notifyCap) {
                        emitCapacityParamChangeLocked(slot);
                    }
                } catch (IOException e) {
                    failCheckCondition(slot, SENSE_MEDIUM_ERROR, ASC_WRITE_ERROR, 0x00, 0L, res);
                    return;
                }
            }
            recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
            return;
        }
        if (!slot.isReadOnlyEffective()) {
            try {
                slot.backend.flush();
            } catch (IOException e) {
                failCheckCondition(slot, SENSE_MEDIUM_ERROR, ASC_WRITE_ERROR, 0x00, 0L, res);
                return;
            }
        }
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void executeReadToc(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataInCap, res);
            return;
        }
        boolean msf = (cdb[1] & 0x02) != 0;
        int format = cdb[2] & 0x0F;
        if (format == 0) {
            // Support legacy vendor/SFF-8020 format bits in CDB byte 9 bits 7..6.
            format = (cdb[9] >>> 6) & 0x03;
        }
        int track = cdb[6] & 0xFF;
        int allocLen = readU16BE(cdb, 7);

        if (format == 4) {
            // MMC-3 Format 0x04 (ATIP): valid on blank AND written CD-R / CD-RW media.
            OpticalScsiMediaBackend opt = slot.getOpticalBackend();
            DiscMediaType mt = (opt != null) ? opt.getMediaType() : null;
            if (!slot.isOpticalBurner() || (mt != DiscMediaType.CDR && mt != DiscMediaType.CDRW)) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
                return;
            }
            byte[] data = new byte[28];
            putU16BE(data, 0, data.length - 2); // ATIP Data Length = 26
            data[4] = 0x41; // Indicative Target Writing Power = 4, Reference Speed = 1
            data[5] = 0x40; // URU = 1
            data[6] = (byte) (mt == DiscMediaType.CDRW ? 0x40 : 0x00); // Bit 6: Erasable (CD-RW)
            // ATIP Start Time of Lead-in: 97:26:00
            data[8] = 97;
            data[9] = 26;
            data[10] = 0;
            // ATIP Last Possible Start Time of Lead-out (MSF)
            int[] loMsf = lbaToMsf(opt.getCapacityBlocks());
            data[12] = (byte) loMsf[0];
            data[13] = (byte) loMsf[1];
            data[14] = (byte) loMsf[2];
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }

        if (slot.isBlankOpticalMedia()) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
            return;
        }
        long leadOutLba = slot.getTotalBlocks();

        if (format == 0) {
            // Formatted TOC
            if (track > 1 && track != 0xAA) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
                return;
            }
            boolean includeTrack1 = (track <= 1);
            int numDescs = includeTrack1 ? 2 : 1;
            byte[] data = new byte[4 + numDescs * 8];
            putU16BE(data, 0, data.length - 2);
            data[2] = 1; // First track
            data[3] = 1; // Last track
            int pos = 4;
            if (includeTrack1) {
                data[pos + 1] = 0x14; // ADR=1, CTRL=4 (data track)
                data[pos + 2] = 0x01; // Track 1
                writeTocAddr(data, pos + 4, 0L, msf);
                pos += 8;
            }
            data[pos + 1] = 0x14;
            data[pos + 2] = (byte) 0xAA; // Lead-out
            writeTocAddr(data, pos + 4, leadOutLba, msf);
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }

        if (format == 1) {
            // Multi-session info (single session starting at track 1, LBA 0)
            byte[] data = new byte[12];
            putU16BE(data, 0, 10);
            data[2] = 1; // First complete session
            data[3] = 1; // Last complete session
            data[5] = 0x14;
            data[6] = 0x01;
            writeTocAddr(data, 8, 0L, msf);
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }

        if (format == 2) {
            // Raw TOC (4 descriptors: 0xA0 first track, 0xA1 last track, 0xA2 lead-out, 0x01 track 1)
            byte[] data = new byte[4 + 4 * 11];
            putU16BE(data, 0, data.length - 2);
            data[2] = 1; // First session
            data[3] = 1; // Last session
            // 0xA0: First track = 1, disc type = CD-ROM (0x00)
            writeRawTocDesc(data, 4, 1, 0x14, 0xA0, 1, 0, 0);
            // 0xA1: Last track = 1
            writeRawTocDesc(data, 15, 1, 0x14, 0xA1, 1, 0, 0);
            // 0xA2: Lead-out position (MSF)
            int[] loMsf = lbaToMsf(leadOutLba);
            writeRawTocDesc(data, 26, 1, 0x14, 0xA2, loMsf[0], loMsf[1], loMsf[2]);
            // 0x01: Track 1 start (00:02:00)
            int[] t1Msf = lbaToMsf(0L);
            writeRawTocDesc(data, 37, 1, 0x14, 0x01, t1Msf[0], t1Msf[1], t1Msf[2]);
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }

        failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
    }

    private static void writeRawTocDesc(byte[] dst, int off, int session, int adrCtrl, int point, int pMin, int pSec,
        int pFrame) {
        dst[off] = (byte) session;
        dst[off + 1] = (byte) adrCtrl;
        dst[off + 3] = (byte) point;
        dst[off + 8] = (byte) pMin;
        dst[off + 9] = (byte) pSec;
        dst[off + 10] = (byte) pFrame;
    }

    private static void writeTocAddr(byte[] dst, int off, long lba, boolean msf) {
        if (msf) {
            int[] m = lbaToMsf(lba);
            dst[off] = 0;
            dst[off + 1] = (byte) m[0];
            dst[off + 2] = (byte) m[1];
            dst[off + 3] = (byte) m[2];
        } else {
            putU32BE(dst, off, (int) Math.min(lba, 0xFFFF_FFFFL));
        }
    }

    private static int[] lbaToMsf(long lba) {
        long frames = Math.max(0L, lba) + 150L;
        int f = (int) (frames % 75L);
        long totalSec = frames / 75L;
        int s = (int) (totalSec % 60L);
        int m = (int) Math.min(99L, totalSec / 60L);
        return new int[] { m, s, f };
    }

    private static int resolveCurrentOpticalProfile(TargetState slot) {
        if (!slot.hasMedia()) {
            return 0x0000;
        }
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        if (opt != null) {
            return opt.getMmcProfileCode(slot.isOpticalBurner());
        }
        long sizeBytes = slot.backend.getSizeBytes();
        if (sizeBytes > 4700L * 1000L * 1000L) {
            return 0x0040; // BD-ROM (EVD)
        }
        if (sizeBytes > 700L * 1024L * 1024L) {
            return 0x0010; // DVD-ROM
        }
        return 0x0008; // CD-ROM
    }

    private void executeGetConfiguration(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        int rt = cdb[1] & 0x03;
        int startFeature = readU16BE(cdb, 2);
        int allocLen = readU16BE(cdb, 7);

        boolean burner = slot.isOpticalBurner();
        int currentProfile = resolveCurrentOpticalProfile(slot);
        boolean isBlank = slot.isBlankOpticalMedia();
        boolean ro = slot.isReadOnlyEffective();
        boolean isCd = (currentProfile == 0x0008 || currentProfile == 0x0009 || currentProfile == 0x000A);
        boolean isDvd = (currentProfile == 0x0010 || currentProfile == 0x0011 || currentProfile == 0x0014);
        boolean isBd = (currentProfile == 0x0040 || currentProfile == 0x0041 || currentProfile == 0x0043);
        boolean isWritableProfile = (currentProfile == 0x0009 || currentProfile == 0x000A
            || currentProfile == 0x0011
            || currentProfile == 0x0014
            || currentProfile == 0x0041
            || currentProfile == 0x0043);

        // Build MMC-3/5 feature descriptors in strictly ascending feature code order.
        List<byte[]> features = new ArrayList<byte[]>(18);

        // 0x0000: Profile List
        int[] profiles = burner
            ? new int[] { 0x0043, 0x0041, 0x0040, 0x0014, 0x0011, 0x0010, 0x000A, 0x0009, 0x0008 }
            : new int[] { 0x0040, 0x0010, 0x0008 };
        byte[] fProfileList = new byte[4 + profiles.length * 4];
        putU16BE(fProfileList, 0, 0x0000);
        fProfileList[2] = 0x03; // Persistent + Current
        fProfileList[3] = (byte) (profiles.length * 4);
        for (int i = 0; i < profiles.length; i++) {
            int off = 4 + i * 4;
            putU16BE(fProfileList, off, profiles[i]);
            fProfileList[off + 2] = (byte) (profiles[i] == currentProfile ? 0x01 : 0x00);
        }
        features.add(fProfileList);

        // 0x0001: Core
        byte[] fCore = new byte[12];
        putU16BE(fCore, 0, 0x0001);
        fCore[2] = 0x0B; // Version=2, Persistent, Current
        fCore[3] = 8;
        putU32BE(fCore, 4, 0x0000_0001); // Physical Interface = SCSI
        fCore[8] = 0x01; // DBE=1
        features.add(fCore);

        // 0x0002: Morphing
        byte[] fMorphing = new byte[8];
        putU16BE(fMorphing, 0, 0x0002);
        fMorphing[2] = 0x07; // Version=1, Persistent, Current
        fMorphing[3] = 4;
        fMorphing[4] = 0x02; // OCEvent=1
        features.add(fMorphing);

        // 0x0003: Removable Medium
        byte[] fRemovable = new byte[8];
        putU16BE(fRemovable, 0, 0x0003);
        fRemovable[2] = 0x03; // Persistent, Current
        fRemovable[3] = 4;
        fRemovable[4] = 0x29; // Tray | Eject | Lock
        features.add(fRemovable);

        // 0x0010: Random Readable
        byte[] fRandomRead = new byte[12];
        putU16BE(fRandomRead, 0, 0x0010);
        fRandomRead[2] = (byte) ((currentProfile != 0 && !isBlank) ? 0x01 : 0x00);
        fRandomRead[3] = 8;
        putU32BE(fRandomRead, 4, SECTOR_SIZE_OPTICAL);
        putU16BE(fRandomRead, 8, 1); // Blocking = 1
        features.add(fRandomRead);

        if (burner) {
            // 0x001D: Multi-Read
            byte[] fMultiRead = new byte[4];
            putU16BE(fMultiRead, 0, 0x001D);
            fMultiRead[2] = (byte) (isCd ? 0x01 : 0x00);
            fMultiRead[3] = 0;
            features.add(fMultiRead);
        }

        // 0x001E: CD Read
        byte[] fCdRead = new byte[8];
        putU16BE(fCdRead, 0, 0x001E);
        fCdRead[2] = (byte) (isCd ? 0x01 : 0x00);
        fCdRead[3] = 4;
        features.add(fCdRead);

        // 0x001F: DVD Read
        byte[] fDvdRead = new byte[8];
        putU16BE(fDvdRead, 0, 0x001F);
        fDvdRead[2] = (byte) (isDvd ? 0x01 : 0x00);
        fDvdRead[3] = 4;
        features.add(fDvdRead);

        if (burner) {
            long capBlocks = slot.getOpticalCapacityBlocks();
            long lastLba = capBlocks > 0L ? Math.min(capBlocks - 1L, 0xFFFF_FFFFL) : 0L;

            // 0x0020: Random Writable (BD-RE / EVD-RW)
            byte[] fRandomWrite = new byte[16];
            putU16BE(fRandomWrite, 0, 0x0020);
            fRandomWrite[2] = (byte) ((currentProfile == 0x0043 && !ro) ? 0x05 : 0x04); // Version=1
            fRandomWrite[3] = 12;
            putU32BE(fRandomWrite, 4, (int) lastLba);
            putU32BE(fRandomWrite, 8, SECTOR_SIZE_OPTICAL);
            putU16BE(fRandomWrite, 12, 32); // Blocking = 32 sectors (BD cluster)
            features.add(fRandomWrite);

            // 0x0021: Incremental Streaming Writable (excludes BD-RE 0x0043 which is Random Writable 0x0020)
            byte[] fIncWrite = new byte[12];
            putU16BE(fIncWrite, 0, 0x0021);
            fIncWrite[2] = (byte) ((isWritableProfile && currentProfile != 0x0043 && !ro) ? 0x05 : 0x04);
            fIncWrite[3] = 8;
            putU16BE(fIncWrite, 4, 0x0100); // Bit 8 = Mode 1 (2048B)
            fIncWrite[6] = 0x01; // BUF=1
            fIncWrite[7] = 0x01; // Number of Link Sizes = 1
            fIncWrite[8] = 16; // Link Size = 16
            features.add(fIncWrite);

            // 0x0023: Formattable (CD-RW / DVD-RW / BD-RE — remains Current even if finalized so RW can be erased)
            OpticalScsiMediaBackend optCfg = slot.getOpticalBackend();
            boolean erasableNow = (optCfg != null && optCfg.isErasable());
            byte[] fFormattable = new byte[4];
            putU16BE(fFormattable, 0, 0x0023);
            fFormattable[2] = (byte) (((currentProfile == 0x000A || currentProfile == 0x0014
                || currentProfile == 0x0043) && (!ro || erasableNow)) ? 0x01 : 0x00);
            fFormattable[3] = 0;
            features.add(fFormattable);

            // 0x0026: Restricted Overwrite (not Current on DVD-RW Sequential 0x0014)
            byte[] fRestrOw = new byte[4];
            putU16BE(fRestrOw, 0, 0x0026);
            fRestrOw[2] = 0x00;
            fRestrOw[3] = 0;
            features.add(fRestrOw);

            // 0x002D: CD Track at Once
            byte[] fCdTao = new byte[8];
            putU16BE(fCdTao, 0, 0x002D);
            fCdTao[2] = (byte) (((currentProfile == 0x0009 || currentProfile == 0x000A) && !ro) ? 0x05 : 0x04);
            fCdTao[3] = 4;
            fCdTao[4] = 0x46; // BUF (0x40) | TestWrite (0x04) | CD-RW (0x02)
            putU16BE(fCdTao, 6, 0x0100); // Mode 1 (2048B)
            features.add(fCdTao);

            // 0x002E: CD Mastering (SAO)
            byte[] fCdSao = new byte[8];
            putU16BE(fCdSao, 0, 0x002E);
            fCdSao[2] = (byte) (((currentProfile == 0x0009 || currentProfile == 0x000A) && !ro) ? 0x05 : 0x04);
            fCdSao[3] = 4;
            fCdSao[4] = 0x64; // BUF (0x40) | SAO (0x20) | TestWrite (0x04)
            fCdSao[5] = 0x00;
            fCdSao[6] = 0x10; // Max Cue Sheet Length = 4096
            fCdSao[7] = 0x00;
            features.add(fCdSao);

            // 0x002F: DVD-R/-RW Write
            byte[] fDvdWrite = new byte[8];
            putU16BE(fDvdWrite, 0, 0x002F);
            fDvdWrite[2] = (byte) (((currentProfile == 0x0011 || currentProfile == 0x0014) && !ro) ? 0x05 : 0x04);
            fDvdWrite[3] = 4;
            fDvdWrite[4] = 0x46; // BUF (0x40) | TestWrite (0x04) | DVD-RW (0x02)
            features.add(fDvdWrite);
        }

        // 0x0040: BD Read (EVD)
        byte[] fBdRead = new byte[32];
        putU16BE(fBdRead, 0, 0x0040);
        fBdRead[2] = (byte) (isBd ? 0x01 : 0x00);
        fBdRead[3] = 28;
        putU16BE(fBdRead, 8, 0x0001); // Class 0 BD-RE read support
        putU16BE(fBdRead, 16, 0x0001); // Class 0 BD-R read support
        putU16BE(fBdRead, 24, 0x0001); // Class 0 BD-ROM read support
        features.add(fBdRead);

        if (burner) {
            // 0x0041: BD Write (EVD-R / EVD-RW)
            byte[] fBdWrite = new byte[24];
            putU16BE(fBdWrite, 0, 0x0041);
            fBdWrite[2] = (byte) (((currentProfile == 0x0041 || currentProfile == 0x0043) && !ro) ? 0x01 : 0x00);
            fBdWrite[3] = 20;
            putU16BE(fBdWrite, 8, 0x0001); // Class 0 BD-RE write support
            putU16BE(fBdWrite, 16, 0x0001); // Class 0 BD-R write support
            features.add(fBdWrite);
        }

        int bodyLen = 0;
        List<byte[]> selected = new ArrayList<byte[]>(features.size());
        for (int i = 0; i < features.size(); i++) {
            byte[] f = features.get(i);
            int code = readU16BE(f, 0);
            boolean isCurrent = (f[2] & 0x01) != 0;
            if (rt == 0 && code >= startFeature) {
                selected.add(f);
                bodyLen += f.length;
            } else if (rt == 1 && isCurrent && code >= startFeature) {
                selected.add(f);
                bodyLen += f.length;
            } else if (rt == 2 && code == startFeature) {
                selected.add(f);
                bodyLen += f.length;
            }
        }

        byte[] data = new byte[8 + bodyLen];
        putU32BE(data, 0, data.length - 4);
        putU16BE(data, 6, currentProfile);
        int pos = 8;
        for (int i = 0; i < selected.size(); i++) {
            byte[] f = selected.get(i);
            System.arraycopy(f, 0, data, pos, f.length);
            pos += f.length;
        }
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeGetEventStatusNotification(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        boolean polled = (cdb[1] & 0x01) != 0;
        if (!polled) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
            return;
        }
        int classRequest = cdb[4] & 0xFF;
        int allocLen = readU16BE(cdb, 7);
        int supportedClasses = 0x10; // Bit 4 = Media Event Class

        if ((classRequest & supportedClasses) != 0) {
            byte[] data = new byte[8];
            putU16BE(data, 0, 4); // Event descriptor length = 4 bytes
            data[2] = 0x04; // Notification Class = 4 (Media), NEA = 0
            data[3] = (byte) supportedClasses;
            data[4] = (byte) (slot.gesnMediaEvent & 0x0F);
            data[5] = (byte) (slot.hasMedia() ? 0x02 : 0x00); // Bit 1 = Media Present, Bit 0 = Door Open (0)
            data[6] = 0x00; // Start slot
            data[7] = 0x00; // End slot
            // Consume pending one-shot media event once the full 8-byte response is requested.
            if (allocLen >= 8 && dataInCap >= 8L && slot.gesnMediaEvent != GESN_MEDIA_NO_CHANGE) {
                slot.gesnMediaEvent = GESN_MEDIA_NO_CHANGE;
            }
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
        } else {
            byte[] data = new byte[4];
            putU16BE(data, 0, 0);
            data[2] = (byte) 0x80; // NEA = 1 (No Event Available for requested classes)
            data[3] = (byte) supportedClasses;
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
        }
    }

    private void executeMechanismStatus(byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap, CmdResult res)
        throws TrapException {
        int allocLen = readU16BE(cdb, 8);
        byte[] data = new byte[8];
        // Header: slot 0, door closed, mechanism idle, 0 slot table entries
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeReadDiscInformation(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataInCap, res);
            return;
        }
        int allocLen = readU16BE(cdb, 7);
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        byte[] data = new byte[34];
        putU16BE(data, 0, 32); // Disc Information Length

        int statusByte;
        int flagsByte = 0x20; // URU=1 (Unrestricted Use)
        DiscMediaType optMt = (opt != null) ? opt.getMediaType() : null;
        boolean isCdWritable = (opt != null && slot.isOpticalBurner()
            && (optMt == DiscMediaType.CDR || optMt == DiscMediaType.CDRW));

        if (opt == null || !slot.isOpticalBurner()
            || optMt.isAlwaysReadOnly()
            || opt.isFinalized()
            || opt.isServerIsoBacked()) {
            int erasableBit = (opt != null && slot.isOpticalBurner() && opt.isErasable()) ? 0x10 : 0x00;
            if (opt != null && opt.isBlank()) {
                statusByte = erasableBit; // Empty disc (0x00) | Empty last session (0x00)
            } else {
                statusByte = 0x0E | erasableBit; // Complete disc (0x02) | Complete last session (0x0C)
            }
            if (opt != null && slot.isOpticalBurner()
                && optMt == DiscMediaType.EVDRW
                && (!opt.isBlank() || opt.isFormatted())) {
                flagsByte |= 0x03; // BD-RE Background Format complete
            }
        } else {
            int erasableBit = opt.isErasable() ? 0x10 : 0x00;
            if (opt.isBlank()) {
                statusByte = erasableBit; // Empty disc (0x00) | Empty last session (0x00)
            } else if (opt.isSessionOpen()) {
                statusByte = 0x05 | erasableBit; // Incomplete disc (0x01) | Incomplete session (0x04)
            } else {
                statusByte = 0x0E | erasableBit; // Complete disc (0x02) | Complete session (0x0C)
            }
            if (optMt == DiscMediaType.EVDRW && (!opt.isBlank() || opt.isFormatted())) {
                flagsByte |= 0x03; // BD-RE Background Format complete
            }
        }

        data[2] = (byte) statusByte;
        data[3] = 1; // First Track Number on Disc
        data[4] = 1; // Number of Sessions (LSB)
        data[5] = 1; // First Track Number in Last Session (LSB)
        data[6] = 1; // Last Track Number in Last Session (LSB)
        data[7] = (byte) flagsByte; // URU=1
        data[8] = 0x00; // Disc Type = CD-ROM / DVD / BD

        if (isCdWritable && opt != null) {
            // ATIP Lead-in start time (97:26:00) & Last Possible Lead-out start time (MSF)
            data[16] = 0x00;
            data[17] = 97;
            data[18] = 26;
            data[19] = 0;
            int[] loMsf = lbaToMsf(opt.getCapacityBlocks());
            data[20] = 0x00;
            data[21] = (byte) loMsf[0];
            data[22] = (byte) loMsf[1];
            data[23] = (byte) loMsf[2];
        } else {
            // Per MMC-3/5: 0xFFFFFFFF for DVD/BD/ROM
            data[16] = (byte) 0xFF;
            data[17] = (byte) 0xFF;
            data[18] = (byte) 0xFF;
            data[19] = (byte) 0xFF;
            data[20] = (byte) 0xFF;
            data[21] = (byte) 0xFF;
            data[22] = (byte) 0xFF;
            data[23] = (byte) 0xFF;
        }
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeReadTrackInformation(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataInCap, res);
            return;
        }
        int addrType = cdb[1] & 0x03;
        long addr = readU32BE(cdb, 2) & 0xFFFF_FFFFL;
        int allocLen = readU16BE(cdb, 7);

        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        boolean ro = slot.isReadOnlyEffective();
        boolean isBlank = (opt != null && opt.isBlank());
        long capBlocks = slot.getOpticalCapacityBlocks();
        long writtenBlocks = slot.getTotalBlocks();
        long nwa = (opt != null) ? opt.getNextWritableLba() : writtenBlocks;
        long reserved = (opt != null) ? opt.getReservedBlocks() : 0L;

        if (addrType == 0) {
            long maxLba = Math.max(capBlocks, writtenBlocks);
            if (addr > 0L && addr >= maxLba) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_LBA_OUT_OF_RANGE, 0x00, dataInCap, res);
                return;
            }
        } else if (addrType == 1) {
            if (addr == 0xFFL) {
                // Track 0xFF requests invisible/incomplete track (valid only when blank or appendable/writable).
                if (ro && !isBlank) {
                    failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
                    return;
                }
            } else if (addr != 1L) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
                return;
            }
        } else if (addrType == 2) {
            if (addr != 1L) {
                failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
                return;
            }
        } else {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
            return;
        }

        DiscMediaType mt = (opt != null) ? opt.getMediaType() : null;
        boolean nwaValid = !ro && opt != null
            && (isBlank || opt.isSessionOpen() || mt == DiscMediaType.EVDRW)
            && nwa < capBlocks;
        boolean lraValid = !isBlank && writtenBlocks > 0L;
        long trackLimit = (reserved > 0L && reserved <= capBlocks) ? reserved : capBlocks;
        long freeBlocks = nwaValid ? Math.max(0L, trackLimit - nwa) : 0L;
        long trackSize;
        if (reserved > 0L) {
            trackSize = reserved;
        } else if (isBlank || mt == DiscMediaType.EVDRW) {
            trackSize = capBlocks;
        } else {
            trackSize = writtenBlocks;
        }
        long lra = lraValid ? (writtenBlocks - 1L) : 0L;

        byte[] data = new byte[36];
        putU16BE(data, 0, 34); // Track Information Length
        data[2] = 1; // Track Number (LSB)
        data[3] = 1; // Session Number (LSB)
        data[5] = 0x04; // Data track, uninterrupted
        int byte6 = 0x01; // Data Mode 1 (2048B)
        if (reserved > 0L) {
            byte6 |= 0x80; // RT (Reserved Track)
        }
        if (isBlank) {
            byte6 |= 0x40; // Blank
        }
        data[6] = (byte) byte6;
        int byte7 = 0;
        if (nwaValid) {
            byte7 |= 0x01; // NWA_V
        }
        if (lraValid) {
            byte7 |= 0x02; // LRA_V
        }
        data[7] = (byte) byte7;
        putU32BE(data, 8, 0); // Track Start Address = 0
        putU32BE(data, 12, (int) Math.min(nwa, 0xFFFF_FFFFL)); // Next Writable Address
        putU32BE(data, 16, (int) Math.min(freeBlocks, 0xFFFF_FFFFL)); // Free Blocks
        putU32BE(data, 20, 16); // Fixed Packet Size
        putU32BE(data, 24, (int) Math.min(trackSize, 0xFFFF_FFFFL)); // Track Size
        putU32BE(data, 28, (int) Math.min(lra, 0xFFFF_FFFFL)); // Last Recorded Address
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeReadFormatCapacities(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        int allocLen = readU16BE(cdb, 7);
        if (!slot.hasMedia()) {
            // MMC-3 Section 6.22: Descriptor Code 0x03 = No Media Present (max EVD capacity)
            long maxBlocks = DiscMediaType.EVDRW.getDefaultCapacity() / (long) SECTOR_SIZE_OPTICAL;
            byte[] data = new byte[12];
            data[3] = 8;
            putU32BE(data, 4, (int) Math.min(maxBlocks, 0xFFFF_FFFFL));
            data[8] = 0x03; // No Media Present
            data[9] = 0x00;
            data[10] = 0x08;
            data[11] = 0x00; // 2048B block length
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        boolean isBlank = (opt != null && opt.isBlank());
        boolean isFormatted = !isBlank || (opt != null && opt.isFormatted());
        boolean isErasable = (opt != null && slot.isOpticalBurner() && opt.isErasable());
        DiscMediaType mt = (opt != null) ? opt.getMediaType() : null;
        long capBlocks = slot.getOpticalCapacityBlocks();
        long curBlocks = (isBlank || mt == DiscMediaType.EVDRW) ? capBlocks : slot.getTotalBlocks();

        int numExtra = isErasable ? 1 : 0;
        byte[] data = new byte[4 + (1 + numExtra) * 8];
        data[3] = (byte) ((1 + numExtra) * 8);
        putU32BE(data, 4, (int) Math.min(curBlocks, 0xFFFF_FFFFL));
        data[8] = (byte) (isFormatted ? 0x02 : 0x01); // 0x01=Unformatted, 0x02=Formatted
        data[9] = 0x00;
        data[10] = 0x08;
        data[11] = 0x00; // 2048B
        if (isErasable) {
            putU32BE(data, 12, (int) Math.min(capBlocks, 0xFFFF_FFFFL));
            data[16] = 0x00; // Format Type 0x00 (Full Format)
            data[17] = 0x00;
            data[18] = 0x08;
            data[19] = 0x00; // 2048B
        }
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeReserveTrack(TargetState slot, byte[] cdb, CmdResult res) {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, 0L, res);
            return;
        }
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        if (!slot.isOpticalBurner() || opt == null || opt.isReadOnly()) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, 0L, res);
            return;
        }
        long reservationSize = readU32BE(cdb, 5) & 0xFFFF_FFFFL;
        long maxAvail = opt.getCapacityBlocks() - opt.getNextWritableLba();
        if (reservationSize <= 0L || reservationSize > maxAvail) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, 0L, res);
            return;
        }
        opt.setReservedBlocks(reservationSize);
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void executeCloseTrackSession(TargetState slot, byte[] cdb, CmdResult res) {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, 0L, res);
            return;
        }
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        if (!slot.isOpticalBurner() || opt == null) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, 0L, res);
            return;
        }
        if (opt.isGuiBurnBusy()) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_OPERATION_IN_PROGRESS,
                0L,
                res);
            return;
        }
        int closeFunc = cdb[2] & 0x07;
        if (closeFunc == 0x00) {
            // Stop background format (no-op).
            recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
            return;
        }
        if (closeFunc != 0x01 && closeFunc != 0x02 && closeFunc != 0x05 && closeFunc != 0x06) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, 0L, res);
            return;
        }
        if (opt.isReadOnly()) {
            // Already finalized or ROM: accept idempotent close cleanly on already-closed burned disc,
            // or reject if ROM.
            if (opt.getMediaType()
                .isAlwaysReadOnly()) {
                failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, 0L, res);
                return;
            }
            recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
            return;
        }
        boolean closeSession = (closeFunc == 0x02 || closeFunc == 0x05 || closeFunc == 0x06);
        boolean finalizeR = (closeFunc == 0x02 || closeFunc == 0x05 || closeFunc == 0x06);
        try {
            boolean notifyCap = opt.commitSyncOrClose(closeSession, finalizeR);
            if (closeFunc == 0x01) {
                opt.setReservedBlocks(0L);
            }
            if (notifyCap) {
                emitCapacityParamChangeLocked(slot);
            }
        } catch (IOException e) {
            failCheckCondition(slot, SENSE_MEDIUM_ERROR, ASC_WRITE_ERROR, 0x00, 0L, res);
            return;
        }
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void executeReadBufferCapacity(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        boolean blockMode = (cdb[1] & 0x01) != 0;
        int allocLen = readU16BE(cdb, 7);
        int totalUnits = blockMode ? (2 * 1024 * 1024 / SECTOR_SIZE_OPTICAL) : (2 * 1024 * 1024);
        byte[] data = new byte[12];
        putU16BE(data, 0, 10); // Data Length
        putU32BE(data, 4, totalUnits); // Length of Buffer (2 MiB)
        putU32BE(data, 8, totalUnits); // Blank Length of Buffer (2 MiB)
        writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
    }

    private void executeSendCueSheet(TargetState slot, byte[] cdb, DescStream outStream, int reqHdrLen, long dataOutLen,
        CmdResult res) throws TrapException {
        if (!slot.isOpticalBurner()) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, dataOutLen, res);
            return;
        }
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataOutLen, res);
            return;
        }
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        if (opt == null || slot.isReadOnlyEffective() || opt.isReadOnly() || opt.isServerIsoBacked()) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, dataOutLen, res);
            return;
        }
        OpticalScsiMediaBackend.PowerCheckResult powerRes = opt.checkPowerAndBusyState();
        if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.GUI_BUSY) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_OPERATION_IN_PROGRESS,
                dataOutLen,
                res);
            return;
        }
        if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.NO_POWER) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_CAUSE_NOT_REPORTABLE,
                dataOutLen,
                res);
            return;
        }
        int cueLen = ((cdb[6] & 0xFF) << 16) | ((cdb[7] & 0xFF) << 8) | (cdb[8] & 0xFF);
        if (cueLen < 8 || cueLen > 4096 || (cueLen % 8) != 0 || (long) cueLen > dataOutLen) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataOutLen, res);
            return;
        }
        byte[] cueBuf = new byte[cueLen];
        outStream.readAt(this, (long) reqHdrLen, cueBuf, 0, cueLen);
        opt.setCueSheetActive(true);
        res.resid = (int) Math.min(Math.max(0L, dataOutLen - (long) cueLen), (long) Integer.MAX_VALUE);
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void executeBlank(TargetState slot, byte[] cdb, CmdResult res) {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, 0L, res);
            return;
        }
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        if (!slot.isOpticalBurner() || opt == null || !opt.isErasable()) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, 0L, res);
            return;
        }
        int blankType = cdb[1] & 0x07;
        if (blankType == 0x07) {
            failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, 0L, res);
            return;
        }
        OpticalScsiMediaBackend.PowerCheckResult powerRes = opt
            .tryDebitPower(OpticalScsiMediaBackend.COST_BLANK_OR_FORMAT);
        if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.GUI_BUSY) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_OPERATION_IN_PROGRESS,
                0L,
                res);
            return;
        }
        if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.NO_POWER) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_CAUSE_NOT_REPORTABLE,
                0L,
                res);
            return;
        }
        try {
            opt.blankMedia();
            emitCapacityParamChangeLocked(slot);
        } catch (IOException e) {
            failCheckCondition(slot, SENSE_MEDIUM_ERROR, ASC_WRITE_ERROR, 0x00, 0L, res);
            return;
        }
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void executeFormatUnit(TargetState slot, byte[] cdb, DescStream outStream, int reqHdrLen, long dataOutLen,
        CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataOutLen, res);
            return;
        }
        OpticalScsiMediaBackend opt = slot.getOpticalBackend();
        if (!slot.isOpticalBurner() || opt == null || !opt.isErasable()) {
            failCheckCondition(slot, SENSE_DATA_PROTECT, ASC_WRITE_PROTECTED, 0x00, dataOutLen, res);
            return;
        }
        boolean fmtData = (cdb[1] & 0x10) != 0;
        if (fmtData && dataOutLen > 0L) {
            int hdrLen = (int) Math.min(dataOutLen, 12L);
            byte[] fmtBuf = new byte[hdrLen];
            outStream.readAt(this, (long) reqHdrLen, fmtBuf, 0, hdrLen);
            res.resid = (int) Math.min(Math.max(0L, dataOutLen - (long) hdrLen), (long) Integer.MAX_VALUE);
        }
        OpticalScsiMediaBackend.PowerCheckResult powerRes = opt
            .tryDebitPower(OpticalScsiMediaBackend.COST_BLANK_OR_FORMAT);
        if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.GUI_BUSY) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_OPERATION_IN_PROGRESS,
                dataOutLen,
                res);
            return;
        }
        if (powerRes == OpticalScsiMediaBackend.PowerCheckResult.NO_POWER) {
            failCheckCondition(
                slot,
                SENSE_NOT_READY,
                ASC_LOGICAL_UNIT_NOT_READY,
                ASCQ_NOT_READY_CAUSE_NOT_REPORTABLE,
                dataOutLen,
                res);
            return;
        }
        try {
            opt.formatMedia();
            emitCapacityParamChangeLocked(slot);
        } catch (IOException e) {
            failCheckCondition(slot, SENSE_MEDIUM_ERROR, ASC_WRITE_ERROR, 0x00, dataOutLen, res);
            return;
        }
        recordSense(slot, SENSE_NO_SENSE, ASC_NONE, 0);
    }

    private void executeGetPerformance(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen, long dataInCap,
        CmdResult res) throws TrapException {
        int dataType = cdb[1] & 0x1F;
        int maxDesc = readU16BE(cdb, 8);
        int type = cdb[10] & 0xFF;
        long capBlocks = slot.hasMedia() ? slot.getOpticalCapacityBlocks()
            : (DiscMediaType.EVDRW.getDefaultCapacity() / (long) SECTOR_SIZE_OPTICAL);
        long endLba = capBlocks > 0L ? Math.min(capBlocks - 1L, 0xFFFF_FFFFL) : 0L;

        if (type == 0x00) {
            boolean writePerf = (dataType & 0x04) != 0;
            int descCount = maxDesc > 0 ? 1 : 0;
            byte[] data = new byte[8 + descCount * 16];
            putU32BE(data, 0, data.length - 4);
            data[4] = (byte) (writePerf ? 0x02 : 0x00);
            if (descCount > 0) {
                putU32BE(data, 8, 0); // Start LBA
                putU32BE(data, 12, 7056); // Start Performance (KB/s)
                putU32BE(data, 16, (int) endLba); // End LBA
                putU32BE(data, 20, 7056); // End Performance (KB/s)
            }
            writeDataInPayload(data, data.length, inStream, respHdrLen, dataInCap, res);
            return;
        }
        if (type == 0x03) {
            // Write Speed Descriptor
            int descCount = maxDesc > 0 ? 1 : 0;
            byte[] data = new byte[8 + descCount * 16];
            putU32BE(data, 0, data.length - 4);
            if (descCount > 0) {
                data[8] = 0x00; // CLV / normal
                putU32BE(data, 12, (int) endLba); // End LBA
                putU32BE(data, 16, 7056); // Read Speed (KB/s)
                putU32BE(data, 20, slot.isOpticalBurner() ? 7056 : 0); // Write Speed (KB/s)
            }
            writeDataInPayload(data, data.length, inStream, respHdrLen, dataInCap, res);
            return;
        }
        failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
    }

    private void executeReadDiscStructure(TargetState slot, byte[] cdb, DescStream inStream, int respHdrLen,
        long dataInCap, CmdResult res) throws TrapException {
        if (!slot.hasMedia()) {
            failCheckCondition(slot, SENSE_NOT_READY, ASC_MEDIUM_NOT_PRESENT, 0x00, dataInCap, res);
            return;
        }
        int mediaTypeCode = cdb[1] & 0x0F; // 0 = DVD, 1 = BD
        int format = cdb[7] & 0xFF;
        int allocLen = readU16BE(cdb, 8);

        if (format == 0x00) {
            byte[] data = new byte[4 + 2048];
            putU16BE(data, 0, 2050);
            long capBlocks = slot.getOpticalCapacityBlocks();
            OpticalScsiMediaBackend opt = slot.getOpticalBackend();
            DiscMediaType mt = (opt != null) ? opt.getMediaType() : DiscMediaType.DVDROM;
            boolean isBd = (mediaTypeCode == 1) || mt == DiscMediaType.EVDROM
                || mt == DiscMediaType.EVDR
                || mt == DiscMediaType.EVDRW;
            if (isBd) {
                // Minimal BD Disc Information (DI) structure
                data[4] = 'D';
                data[5] = 'I';
                data[6] = 0x01; // DI format
                data[7] = 0x01; // Sequence number
                if (mt == DiscMediaType.EVDRW) {
                    data[12] = 'B';
                    data[13] = 'D';
                    data[14] = 'W';
                } else if (mt == DiscMediaType.EVDR) {
                    data[12] = 'B';
                    data[13] = 'D';
                    data[14] = 'R';
                } else {
                    data[12] = 'B';
                    data[13] = 'D';
                    data[14] = 'O';
                }
                putU32BE(data, 20, (int) Math.min(capBlocks, 0xFFFF_FFFFL));
            } else {
                // DVD Physical Format Information (2048B)
                int catVer;
                int layerType;
                if (mt == DiscMediaType.DVDR) {
                    catVer = 0x25;
                    layerType = 0x02;
                } else if (mt == DiscMediaType.DVDRW) {
                    catVer = 0x32;
                    layerType = 0x04;
                } else {
                    catVer = 0x01;
                    layerType = 0x01;
                }
                data[4] = (byte) catVer;
                data[5] = 0x02; // 120mm, 10.08 Mbps
                data[6] = (byte) layerType;
                int startPsn = 0x0003_0000;
                int endPsn = startPsn + (int) Math.min(Math.max(0L, capBlocks - 1L), 0x00FF_FFFFL);
                putU32BE(data, 8, startPsn);
                putU32BE(data, 12, endPsn);
            }
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }
        if (format == 0xFF) {
            // Read Disc Structure Capabilities list
            byte[] data = new byte[8];
            putU16BE(data, 0, 6);
            data[4] = 0x00; // Format code 0x00
            data[5] = 0x40; // RDS=1 (Readable)
            putU16BE(data, 6, 2052);
            writeDataInPayload(data, allocLen, inStream, respHdrLen, dataInCap, res);
            return;
        }
        failCheckCondition(slot, SENSE_ILLEGAL_REQUEST, ASC_INVALID_FIELD_IN_CDB, 0x00, dataInCap, res);
    }

    // -------------------------------------------------------------------------
    // Reset & NBT Snapshot Persistence
    // -------------------------------------------------------------------------

    @Override
    public synchronized void reset() {
        status = 0;
        deviceFeaturesSel = 0;
        driverFeatures = 0L;
        driverFeaturesSel = 0;
        queueSel = 0;
        interruptStatus = 0;
        senseSize = DEFAULT_SENSE_SIZE;
        cdbSize = DEFAULT_CDB_SIZE;
        rawSenseSizeConfig = DEFAULT_SENSE_SIZE;
        rawCdbSizeConfig = DEFAULT_CDB_SIZE;
        eventsMissed = false;
        pendingEvents.clear();
        pendingGuestEjects.clear();
        for (int i = 0; i < MAX_TARGETS; i++) {
            if (targets[i] != null) {
                targets[i].subscribedAsyncEvents = 0;
            }
        }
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
        nbt.setInteger(NBT_SENSE_SIZE, senseSize);
        nbt.setInteger(NBT_CDB_SIZE, cdbSize);
        nbt.setBoolean(NBT_EVENTS_MISSED, eventsMissed);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].save(nbt, i);
        }
        NBTTagList evList = new NBTTagList();
        for (PendingEvent ev : pendingEvents) {
            NBTTagCompound evTag = new NBTTagCompound();
            evTag.setInteger("event", ev.event);
            evTag.setInteger("target", ev.target);
            evTag.setInteger("lun", ev.lun);
            evTag.setInteger("reason", ev.reason);
            evList.appendTag(evTag);
        }
        nbt.setTag(NBT_PENDING_EVENTS, evList);
    }

    @Override
    public synchronized void load(NBTTagCompound nbt) {
        reset();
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
        if (nbt.hasKey(NBT_SENSE_SIZE)) {
            int s = nbt.getInteger(NBT_SENSE_SIZE);
            if (s >= FIXED_SENSE_LEN && s <= 256) {
                senseSize = s;
                rawSenseSizeConfig = s;
            }
        }
        if (nbt.hasKey(NBT_CDB_SIZE)) {
            int c = nbt.getInteger(NBT_CDB_SIZE);
            if (c >= 16 && c <= 256) {
                cdbSize = c;
                rawCdbSizeConfig = c;
            }
        }
        eventsMissed = nbt.getBoolean(NBT_EVENTS_MISSED);
        for (int i = 0; i < NUM_QUEUES; i++) {
            queues[i].load(nbt, i);
        }
        if (nbt.hasKey(NBT_PENDING_EVENTS)) {
            NBTTagList evList = nbt.getTagList(NBT_PENDING_EVENTS, 10);
            for (int i = 0; i < evList.tagCount(); i++) {
                NBTTagCompound evTag = evList.getCompoundTagAt(i);
                pendingEvents.addLast(
                    new PendingEvent(
                        evTag.getInteger("event"),
                        evTag.getInteger("target"),
                        evTag.getInteger("lun"),
                        evTag.getInteger("reason")));
            }
        }
        updateIrq();
    }

    // -------------------------------------------------------------------------
    // Endian & Encoding Helpers
    // -------------------------------------------------------------------------

    private static void writeAsciiPadded(byte[] dst, int off, String text, int width) {
        Arrays.fill(dst, off, off + width, (byte) ' ');
        if (text == null || text.isEmpty()) {
            return;
        }
        byte[] raw = text.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(raw, 0, dst, off, Math.min(raw.length, width));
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

    private static void putU16LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putU32LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static int readU16BE(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 8) | (buf[off + 1] & 0xFF);
    }

    private static int readU32BE(byte[] buf, int off) {
        return ((buf[off] & 0xFF) << 24) | ((buf[off + 1] & 0xFF) << 16)
            | ((buf[off + 2] & 0xFF) << 8)
            | (buf[off + 3] & 0xFF);
    }

    private static long readU64BE(byte[] buf, int off) {
        long hi = readU32BE(buf, off) & 0xFFFF_FFFFL;
        long lo = readU32BE(buf, off + 4) & 0xFFFF_FFFFL;
        return (hi << 32) | lo;
    }

    private static void putU16BE(byte[] dst, int off, int v) {
        dst[off] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 1] = (byte) (v & 0xFF);
    }

    private static void putU32BE(byte[] dst, int off, int v) {
        dst[off] = (byte) ((v >>> 24) & 0xFF);
        dst[off + 1] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 3] = (byte) (v & 0xFF);
    }

    private static void putU64BE(byte[] dst, int off, long v) {
        putU32BE(dst, off, (int) (v >>> 32));
        putU32BE(dst, off + 4, (int) v);
    }
}
