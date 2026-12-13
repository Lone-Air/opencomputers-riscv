package com.ocriscv.platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * Virtual USB 2.0 High-Speed Mass Storage Bulk-Only Transport (BOT) device
 * ({@code Class=0x08}, {@code SubClass=0x06} SCSI Transparent Command Set, {@code Protocol=0x50}
 * Bulk-Only Transport) for {@link XhciUsbPciDevice} hot-plug storage ports.
 *
 * <p>
 * Enables universal live storage hot-plug and hot-unplug for PCIe-only guests (such as LiberNT
 * {@code usbxhci.sys} + {@code usbstor.sys} + {@code disk.sys}/{@code cdrom.sys}) as well as Linux
 * kernels without {@code virtio_scsi}, using standard Bulk OUT EP1 ({@code 0x01}, DCI {@code 2})
 * and Bulk IN EP2 ({@code 0x82}, DCI {@code 5}).
 */
public final class UsbMassStorageDevice implements UsbDevice {

    public static final int USB_VID = XhciUsbPciDevice.USB_VID; // 0x0627
    public static final int USB_PID_DISK = 0x0010;
    public static final int USB_PID_CDROM = 0x0011;

    public static final int CLASS_MASS_STORAGE = 0x08;
    public static final int SUBCLASS_SCSI = 0x06;
    public static final int PROTOCOL_BOT = 0x50;

    /** Bulk OUT Endpoint 1 ({@code 0x01} -> xHCI DCI {@code 2}). */
    public static final int EP_OUT_ADDR = 0x01;
    public static final int EP_OUT_DCI = 2;
    /** Bulk IN Endpoint 2 ({@code 0x82} -> xHCI DCI {@code 5}). */
    public static final int EP_IN_ADDR = 0x82;
    public static final int EP_IN_DCI = 5;
    public static final int BULK_MAX_PACKET_SIZE = 512;

    // USB Mass Storage BOT Class-Specific Control Requests
    public static final int REQ_GET_MAX_LUN = 0xFE;
    public static final int REQ_BOMSR = 0xFF;

    // BOT CBW / CSW signatures and sizes
    public static final int CBW_SIGNATURE = 0x4342_5355; // "USBC" LE
    public static final int CBW_SIZE = 31;
    public static final int CSW_SIGNATURE = 0x5342_5355; // "USBS" LE
    public static final int CSW_SIZE = 13;

    public static final int CSW_STATUS_PASSED = 0x00;
    public static final int CSW_STATUS_FAILED = 0x01;
    public static final int CSW_STATUS_PHASE_ERROR = 0x02;

    private static final int MAX_TRANSFER_BYTES = 16 * 1024 * 1024;
    private static final int FIXED_SENSE_LEN = 18;
    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final byte[] USB_STRING_LANG = new byte[] { 4, 0x03, 0x09, 0x04 };
    private static final byte[] USB_STRING_MANUFACTURER = buildUsbStringDescriptor("OC-RISCV");
    private static final byte[] DEVICE_QUALIFIER_DESC = new byte[] {
        10, 0x06, 0x00, 0x02, 0x00, 0x00, 0x00, 64, 1, 0
    };
    private static final byte[] CONFIG_DESC = buildConfigDescriptor(0x02, BULK_MAX_PACKET_SIZE);
    private static final byte[] OTHER_SPEED_CONFIG_DESC = buildConfigDescriptor(0x07, 64);

    private enum BotPhase {
        WAIT_CBW,
        DATA_OUT,
        DATA_IN,
        SEND_CSW
    }

    private final VirtioScsiDevice.TargetKind kind;
    private final String productId;
    private final String serialHex;
    private final byte[] deviceDesc;
    private final byte[] productStringDesc;
    private final byte[] serialStringDesc;

    private VirtioBlockDevice.BlockBackend backend;
    private String label;

    // USB Chapter 9 state
    private int usbAddress;
    private int configuration;

    // BOT transport state
    private BotPhase phase = BotPhase.WAIT_CBW;
    private int currentCbwTag;
    private int currentExpectedLen;
    private byte[] pendingCdb;
    private int pendingCbLen;
    private byte[] dataInBuf = EMPTY_BYTES;
    private int dataInOffset;
    private byte[] dataOutBuf = EMPTY_BYTES;
    private int dataOutExpected;
    private int dataOutOffset;
    private boolean dataOutSkipOnly;
    private final byte[] cswBuf = new byte[CSW_SIZE];

    // SCSI sense & unit attention state
    private int unitAttentionAsc;
    private int unitAttentionAscq;
    private int senseKey;
    private int senseAsc;
    private int senseAscq;
    private boolean preventRemoval;

    // Diagnostics
    private long completedCommands;
    private long readBytesTotal;
    private long writeBytesTotal;

    public UsbMassStorageDevice(VirtioScsiDevice.TargetKind kind, VirtioBlockDevice.BlockBackend backend,
        String productId, String label, String serialHint) {
        this.kind = (kind != null) ? kind : VirtioScsiDevice.TargetKind.HDD;
        this.backend = backend;
        this.productId = (productId != null && !productId.isEmpty()) ? productId : this.kind.defaultProductId;
        this.label = label;
        this.serialHex = sanitizeHexSerial(serialHint);
        int pid = (this.kind == VirtioScsiDevice.TargetKind.OPTICAL) ? USB_PID_CDROM : USB_PID_DISK;
        this.deviceDesc = buildDeviceDescriptor(USB_VID, pid);
        String prodName = (this.kind == VirtioScsiDevice.TargetKind.OPTICAL) ? "OC USB CD-ROM"
            : ((this.kind == VirtioScsiDevice.TargetKind.FLOPPY) ? "OC USB Floppy" : "OC USB Storage");
        this.productStringDesc = buildUsbStringDescriptor(prodName);
        this.serialStringDesc = buildUsbStringDescriptor(this.serialHex);
    }

    public VirtioScsiDevice.TargetKind getTargetKind() {
        return kind;
    }

    public String getSerialHex() {
        return serialHex;
    }

    public synchronized VirtioBlockDevice.BlockBackend getBackend() {
        return backend;
    }

    public synchronized String getLabel() {
        return label;
    }

    public synchronized void replaceMedia(VirtioBlockDevice.BlockBackend newBackend, String newLabel) {
        this.backend = newBackend;
        this.label = newLabel;
        this.unitAttentionAsc = VirtioScsiDevice.ASC_MEDIUM_MAY_HAVE_CHANGED;
        this.unitAttentionAscq = 0x00;
    }

    public synchronized void ejectMedia() {
        this.backend = null;
        this.label = null;
        this.unitAttentionAsc = VirtioScsiDevice.ASC_MEDIUM_MAY_HAVE_CHANGED;
        this.unitAttentionAscq = 0x00;
    }

    public synchronized long getCompletedCommands() {
        return completedCommands;
    }

    public synchronized long getReadBytesTotal() {
        return readBytesTotal;
    }

    public synchronized long getWriteBytesTotal() {
        return writeBytesTotal;
    }

    @Override
    public int getPortSpeed() {
        return XhciUsbPciDevice.SPEED_HIGH;
    }

    @Override
    public synchronized void resetUsb(boolean clearHostLiveState) {
        usbAddress = 0;
        configuration = 0;
        resetBotStateLocked();
        clearSenseLocked();
        preventRemoval = false;
    }

    @Override
    public synchronized void setUsbAddress(int usbAddress) {
        this.usbAddress = usbAddress & 0x7F;
    }

    @Override
    public synchronized int getUsbAddress() {
        return usbAddress;
    }

    private void resetBotStateLocked() {
        phase = BotPhase.WAIT_CBW;
        currentCbwTag = 0;
        currentExpectedLen = 0;
        pendingCdb = null;
        pendingCbLen = 0;
        dataInBuf = EMPTY_BYTES;
        dataInOffset = 0;
        dataOutBuf = EMPTY_BYTES;
        dataOutExpected = 0;
        dataOutOffset = 0;
        dataOutSkipOnly = false;
        Arrays.fill(cswBuf, (byte) 0);
    }

    private void clearSenseLocked() {
        senseKey = VirtioScsiDevice.SENSE_NO_SENSE;
        senseAsc = VirtioScsiDevice.ASC_NONE;
        senseAscq = 0x00;
    }

    private void setSenseLocked(int key, int asc, int ascq) {
        senseKey = key & 0x0F;
        senseAsc = asc & 0xFF;
        senseAscq = ascq & 0xFF;
    }

    @Override
    public synchronized void onEndpointReset(int dci) {
        if (dci == EP_IN_DCI && phase == BotPhase.DATA_IN) {
            // After host clears halt on Bulk IN during a failed Data-In phase, present the pending CSW.
            dataInBuf = EMPTY_BYTES;
            dataInOffset = 0;
            phase = BotPhase.SEND_CSW;
        } else if (dci == EP_OUT_DCI && phase == BotPhase.DATA_OUT) {
            dataOutBuf = EMPTY_BYTES;
            dataOutExpected = 0;
            dataOutOffset = 0;
            phase = BotPhase.SEND_CSW;
        }
    }

    // -------------------------------------------------------------------------
    // USB Control Endpoint (EP0)
    // -------------------------------------------------------------------------

    @Override
    public synchronized byte[] handleControlRequest(int bmRequestType, int bRequest, int wValue, int wIndex,
        int wLength, byte[] outData) {
        int type = (bmRequestType >>> 5) & 0x03;
        int recipient = bmRequestType & 0x1F;
        boolean dirIn = (bmRequestType & 0x80) != 0;

        if (type == 0) {
            if (recipient == 0) {
                return handleStandardDeviceRequestLocked(dirIn, bRequest, wValue, wLength);
            }
            if (recipient == 1) {
                return handleStandardInterfaceRequestLocked(dirIn, bRequest, wValue, wIndex, wLength);
            }
            if (recipient == 2) {
                return handleStandardEndpointRequestLocked(dirIn, bRequest, wValue, wIndex, wLength);
            }
            return null;
        }
        if (type == 1 && recipient == 1 && (wIndex & 0xFF) == 0) {
            // USB Mass Storage BOT Class-Specific Requests (0x21 / 0xA1)
            if (bRequest == REQ_GET_MAX_LUN && dirIn && wValue == 0) {
                return truncate(new byte[] { 0x00 }, wLength);
            }
            if (bRequest == REQ_BOMSR && !dirIn && wValue == 0 && wLength == 0) {
                resetBotStateLocked();
                return EMPTY_BYTES;
            }
        }
        return null;
    }

    private byte[] handleStandardDeviceRequestLocked(boolean dirIn, int bRequest, int wValue, int wLength) {
        switch (bRequest) {
            case 0x00: // GET_STATUS (Self-Powered = bit 0)
                return dirIn ? truncate(new byte[] { 0x01, 0x00 }, wLength) : null;
            case 0x01: // CLEAR_FEATURE
            case 0x03: // SET_FEATURE
                return dirIn ? null : EMPTY_BYTES;
            case 0x05: // SET_ADDRESS
                if (dirIn) {
                    return null;
                }
                usbAddress = wValue & 0x7F;
                return EMPTY_BYTES;
            case 0x06: // GET_DESCRIPTOR
                if (!dirIn) {
                    return null;
                }
                return getDescriptorLocked((wValue >>> 8) & 0xFF, wValue & 0xFF, wLength);
            case 0x08: // GET_CONFIGURATION
                return dirIn ? truncate(new byte[] { (byte) (configuration & 0xFF) }, wLength) : null;
            case 0x09: // SET_CONFIGURATION
                if (dirIn) {
                    return null;
                }
                int cfg = wValue & 0xFF;
                if (cfg != 0 && cfg != 1) {
                    return null;
                }
                configuration = cfg;
                resetBotStateLocked();
                return EMPTY_BYTES;
            default:
                return null;
        }
    }

    private byte[] handleStandardInterfaceRequestLocked(boolean dirIn, int bRequest, int wValue, int wIndex,
        int wLength) {
        if ((wIndex & 0xFF) != 0) {
            return null;
        }
        switch (bRequest) {
            case 0x00: // GET_STATUS
                return dirIn ? truncate(new byte[] { 0x00, 0x00 }, wLength) : null;
            case 0x01: // CLEAR_FEATURE
            case 0x03: // SET_FEATURE
                return dirIn ? null : EMPTY_BYTES;
            case 0x0A: // GET_INTERFACE
                return dirIn ? truncate(new byte[] { 0x00 }, wLength) : null;
            case 0x0B: // SET_INTERFACE
                return (!dirIn && wValue == 0) ? EMPTY_BYTES : null;
            default:
                return null;
        }
    }

    private byte[] handleStandardEndpointRequestLocked(boolean dirIn, int bRequest, int wValue, int wIndex,
        int wLength) {
        switch (bRequest) {
            case 0x00: // GET_STATUS
                return dirIn ? truncate(new byte[] { 0x00, 0x00 }, wLength) : null;
            case 0x01: // CLEAR_FEATURE (ENDPOINT_HALT = 0)
                if (dirIn || wValue != 0) {
                    return null;
                }
                int epAddr = wIndex & 0xFF;
                if (epAddr == EP_IN_ADDR) {
                    onEndpointReset(EP_IN_DCI);
                } else if (epAddr == EP_OUT_ADDR) {
                    onEndpointReset(EP_OUT_DCI);
                }
                return EMPTY_BYTES;
            case 0x03: // SET_FEATURE
                return (!dirIn && wValue == 0) ? EMPTY_BYTES : null;
            default:
                return null;
        }
    }

    private byte[] getDescriptorLocked(int descType, int descIndex, int wLength) {
        if (descType == 0x01) { // DEVICE
            return truncate(deviceDesc, wLength);
        }
        if (descType == 0x02) { // CONFIGURATION
            return truncate(CONFIG_DESC, wLength);
        }
        if (descType == 0x06) { // DEVICE_QUALIFIER
            return truncate(DEVICE_QUALIFIER_DESC, wLength);
        }
        if (descType == 0x07) { // OTHER_SPEED_CONFIGURATION
            return truncate(OTHER_SPEED_CONFIG_DESC, wLength);
        }
        if (descType == 0x03) { // STRING
            switch (descIndex) {
                case 0:
                    return truncate(USB_STRING_LANG, wLength);
                case 1:
                    return truncate(USB_STRING_MANUFACTURER, wLength);
                case 2:
                    return truncate(productStringDesc, wLength);
                case 3:
                    return truncate(serialStringDesc, wLength);
                default:
                    // Index 0xEE (MS OS Descriptor) must STALL cleanly.
                    return null;
            }
        }
        return null;
    }

    // -------------------------------------------------------------------------
    // USB Bulk-Only Transport (EP1 OUT = DCI 2, EP2 IN = DCI 5)
    // -------------------------------------------------------------------------

    @Override
    public synchronized boolean isBulkInReady(int dci) {
        if (dci != EP_IN_DCI) {
            return false;
        }
        return phase == BotPhase.DATA_IN || phase == BotPhase.SEND_CSW;
    }

    @Override
    public synchronized boolean handleBulkOut(int dci, byte[] data, int offset, int length) {
        if (dci != EP_OUT_DCI || data == null || offset < 0 || length < 0 || offset > data.length
            || length > data.length - offset) {
            return false;
        }
        if (phase == BotPhase.WAIT_CBW) {
            return handleCbwLocked(data, offset, length);
        }
        if (phase == BotPhase.DATA_OUT) {
            int remaining = dataOutExpected - dataOutOffset;
            if (length > remaining) {
                // Host sent more OUT data than dCBWDataTransferLength (BOT Case 11/13): fail cleanly & STALL.
                prepareCswLocked(currentCbwTag, 0, CSW_STATUS_PHASE_ERROR);
                pendingCdb = null;
                dataOutBuf = EMPTY_BYTES;
                dataOutExpected = 0;
                dataOutOffset = 0;
                dataOutSkipOnly = false;
                phase = BotPhase.SEND_CSW;
                return false;
            }
            if (!dataOutSkipOnly && length > 0) {
                System.arraycopy(data, offset, dataOutBuf, dataOutOffset, length);
            }
            dataOutOffset += length;
            if (dataOutOffset >= dataOutExpected) {
                if (!dataOutSkipOnly) {
                    int status = executeDataOutCdbLocked(pendingCdb, pendingCbLen, dataOutBuf, dataOutExpected);
                    int residue = (status == CSW_STATUS_PASSED) ? 0 : dataOutExpected;
                    prepareCswLocked(currentCbwTag, residue, status);
                }
                pendingCdb = null;
                dataOutBuf = EMPTY_BYTES;
                phase = BotPhase.SEND_CSW;
            }
            return true;
        }
        // Unexpected Bulk OUT while waiting for Bulk IN -> BOT recovery / STALL.
        return false;
    }

    @Override
    public synchronized byte[] handleBulkIn(int dci, int maxLength) {
        if (dci != EP_IN_DCI || maxLength < 0) {
            return null;
        }
        if (phase == BotPhase.DATA_IN) {
            int avail = (dataInBuf != null) ? (dataInBuf.length - dataInOffset) : 0;
            if (avail <= 0) {
                dataInBuf = EMPTY_BYTES;
                dataInOffset = 0;
                phase = BotPhase.SEND_CSW;
                return EMPTY_BYTES;
            }
            int take = Math.min(maxLength, avail);
            byte[] slice = Arrays.copyOfRange(dataInBuf, dataInOffset, dataInOffset + take);
            dataInOffset += take;
            if (dataInOffset >= dataInBuf.length) {
                dataInBuf = EMPTY_BYTES;
                dataInOffset = 0;
                phase = BotPhase.SEND_CSW;
            }
            return slice;
        }
        if (phase == BotPhase.SEND_CSW) {
            byte[] resp = truncate(cswBuf, maxLength);
            phase = BotPhase.WAIT_CBW;
            completedCommands++;
            return resp;
        }
        return null;
    }

    private boolean handleCbwLocked(byte[] data, int offset, int length) {
        if (length != CBW_SIZE || getLe32(data, offset) != CBW_SIGNATURE) {
            return false;
        }
        int tag = getLe32(data, offset + 4);
        long expectedLong = getLe32(data, offset + 8) & 0xFFFF_FFFFL;
        int flags = data[offset + 12] & 0xFF;
        int lun = data[offset + 13] & 0x0F;
        int cbLen = data[offset + 14] & 0x1F;
        boolean dirIn = (flags & 0x80) != 0;

        byte[] cdb = new byte[16];
        int copyCbLen = Math.min(cbLen, 16);
        if (copyCbLen > 0) {
            System.arraycopy(data, offset + 15, cdb, 0, copyCbLen);
        }

        if (expectedLong > (long) MAX_TRANSFER_BYTES) {
            // Reject malicious/oversized transfer length immediately without allocating or waiting for 16 MiB.
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_INVALID_FIELD_IN_CDB, 0x00);
            prepareCswLocked(tag, MAX_TRANSFER_BYTES, CSW_STATUS_FAILED);
            phase = BotPhase.SEND_CSW;
            return false;
        }

        currentCbwTag = tag;
        currentExpectedLen = (int) expectedLong;

        if (lun != 0 || cbLen < 1 || cbLen > 16) {
            setSenseLocked(
                VirtioScsiDevice.SENSE_ILLEGAL_REQUEST,
                (lun != 0) ? VirtioScsiDevice.ASC_LUN_NOT_SUPPORTED : VirtioScsiDevice.ASC_INVALID_FIELD_IN_CDB,
                0x00);
            prepareCswLocked(tag, currentExpectedLen, CSW_STATUS_FAILED);
            if (currentExpectedLen == 0) {
                phase = BotPhase.SEND_CSW;
            } else if (dirIn) {
                dataInBuf = EMPTY_BYTES;
                dataInOffset = 0;
                phase = BotPhase.DATA_IN;
            } else {
                dataOutExpected = currentExpectedLen;
                dataOutOffset = 0;
                dataOutSkipOnly = true;
                phase = BotPhase.DATA_OUT;
            }
            return true;
        }

        if (currentExpectedLen == 0) {
            int status = executeNoDataCdbLocked(cdb, cbLen);
            prepareCswLocked(tag, 0, status);
            phase = BotPhase.SEND_CSW;
            return true;
        }

        if (dirIn) {
            byte[] payload = executeDataInCdbLocked(cdb, cbLen, currentExpectedLen);
            if (payload == null) {
                dataInBuf = EMPTY_BYTES;
                dataInOffset = 0;
                prepareCswLocked(tag, currentExpectedLen, CSW_STATUS_FAILED);
            } else {
                byte[] bounded = (payload.length > currentExpectedLen) ? Arrays.copyOf(payload, currentExpectedLen)
                    : payload;
                dataInBuf = bounded;
                dataInOffset = 0;
                int residue = currentExpectedLen - bounded.length;
                prepareCswLocked(tag, residue, CSW_STATUS_PASSED);
            }
            phase = BotPhase.DATA_IN;
            return true;
        }

        // Data-Out phase: collect payload bytes before executing SCSI write CDB
        pendingCdb = cdb;
        pendingCbLen = cbLen;
        dataOutExpected = currentExpectedLen;
        dataOutBuf = new byte[currentExpectedLen];
        dataOutOffset = 0;
        dataOutSkipOnly = false;
        phase = BotPhase.DATA_OUT;
        return true;
    }

    private void prepareCswLocked(int tag, int residue, int status) {
        putLe32(cswBuf, 0, CSW_SIGNATURE);
        putLe32(cswBuf, 4, tag);
        putLe32(cswBuf, 8, Math.max(0, residue));
        cswBuf[12] = (byte) (status & 0xFF);
    }

    // -------------------------------------------------------------------------
    // SCSI Command Execution (SPC-3 / SBC-3 / MMC-3)
    // -------------------------------------------------------------------------

    private boolean consumeUnitAttentionLocked() {
        if (unitAttentionAsc != 0) {
            setSenseLocked(VirtioScsiDevice.SENSE_UNIT_ATTENTION, unitAttentionAsc, unitAttentionAscq);
            unitAttentionAsc = 0;
            unitAttentionAscq = 0;
            return true;
        }
        return false;
    }

    private long getTotalBlocksLocked() {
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
        if (kind == VirtioScsiDevice.TargetKind.OPTICAL) {
            return (size + (long) (VirtioScsiDevice.SECTOR_SIZE_OPTICAL - 1))
                / (long) VirtioScsiDevice.SECTOR_SIZE_OPTICAL;
        }
        return size / (long) kind.sectorSize;
    }

    private boolean isReadOnlyLocked() {
        if (kind == VirtioScsiDevice.TargetKind.OPTICAL) {
            return true;
        }
        return backend != null && backend.isReadOnly();
    }

    private int executeNoDataCdbLocked(byte[] cdb, int cbLen) {
        int op = cdb[0] & 0xFF;
        switch (op) {
            case VirtioScsiDevice.CDB_TEST_UNIT_READY:
                if (consumeUnitAttentionLocked()) {
                    return CSW_STATUS_FAILED;
                }
                if (backend == null) {
                    setSenseLocked(VirtioScsiDevice.SENSE_NOT_READY, VirtioScsiDevice.ASC_MEDIUM_NOT_PRESENT, 0x00);
                    return CSW_STATUS_FAILED;
                }
                clearSenseLocked();
                return CSW_STATUS_PASSED;
            case VirtioScsiDevice.CDB_START_STOP_UNIT: {
                int loejStart = cdb[4] & 0x03;
                if (loejStart == 0x02 && kind.removable) {
                    // Guest requested media eject; clear sense cleanly.
                    preventRemoval = false;
                }
                clearSenseLocked();
                return CSW_STATUS_PASSED;
            }
            case VirtioScsiDevice.CDB_PREVENT_ALLOW_MEDIUM_REMOVAL:
                preventRemoval = (cdb[4] & 1) != 0;
                clearSenseLocked();
                return CSW_STATUS_PASSED;
            case VirtioScsiDevice.CDB_SYNCHRONIZE_CACHE_10:
            case VirtioScsiDevice.CDB_SYNCHRONIZE_CACHE_16:
                if (consumeUnitAttentionLocked()) {
                    return CSW_STATUS_FAILED;
                }
                if (backend == null) {
                    setSenseLocked(VirtioScsiDevice.SENSE_NOT_READY, VirtioScsiDevice.ASC_MEDIUM_NOT_PRESENT, 0x00);
                    return CSW_STATUS_FAILED;
                }
                if (!isReadOnlyLocked()) {
                    try {
                        backend.flush();
                    } catch (IOException e) {
                        setSenseLocked(VirtioScsiDevice.SENSE_MEDIUM_ERROR, VirtioScsiDevice.ASC_WRITE_ERROR, 0x00);
                        return CSW_STATUS_FAILED;
                    }
                }
                clearSenseLocked();
                return CSW_STATUS_PASSED;
            case VirtioScsiDevice.CDB_READ_10:
            case VirtioScsiDevice.CDB_READ_12:
            case VirtioScsiDevice.CDB_READ_16:
            case VirtioScsiDevice.CDB_WRITE_10:
            case VirtioScsiDevice.CDB_WRITE_12:
            case VirtioScsiDevice.CDB_WRITE_16:
                // Zero-length READ/WRITE is a valid no-op if media is present.
                if (consumeUnitAttentionLocked()) {
                    return CSW_STATUS_FAILED;
                }
                if (backend == null) {
                    setSenseLocked(VirtioScsiDevice.SENSE_NOT_READY, VirtioScsiDevice.ASC_MEDIUM_NOT_PRESENT, 0x00);
                    return CSW_STATUS_FAILED;
                }
                clearSenseLocked();
                return CSW_STATUS_PASSED;
            default:
                setSenseLocked(
                    VirtioScsiDevice.SENSE_ILLEGAL_REQUEST,
                    VirtioScsiDevice.ASC_INVALID_COMMAND_OPCODE,
                    0x00);
                return CSW_STATUS_FAILED;
        }
    }

    private byte[] executeDataInCdbLocked(byte[] cdb, int cbLen, int maxLen) {
        int op = cdb[0] & 0xFF;
        switch (op) {
            case VirtioScsiDevice.CDB_INQUIRY:
                return handleInquiryLocked(cdb, maxLen);
            case VirtioScsiDevice.CDB_REQUEST_SENSE:
                return handleRequestSenseLocked(maxLen);
            case VirtioScsiDevice.CDB_REPORT_LUNS: {
                byte[] out = new byte[16];
                putBe32(out, 0, 8); // 1 LUN (LUN 0 = 8 zero bytes)
                clearSenseLocked();
                return truncate(out, maxLen);
            }
            case VirtioScsiDevice.CDB_READ_CAPACITY_10: {
                if (consumeUnitAttentionLocked()) {
                    return null;
                }
                long totalBlocks = getTotalBlocksLocked();
                if (backend == null || totalBlocks <= 0L) {
                    setSenseLocked(VirtioScsiDevice.SENSE_NOT_READY, VirtioScsiDevice.ASC_MEDIUM_NOT_PRESENT, 0x00);
                    return null;
                }
                long lastLba = (totalBlocks > 0xFFFF_FFFFL) ? 0xFFFF_FFFFL : (totalBlocks - 1L);
                byte[] out = new byte[8];
                putBe32(out, 0, (int) lastLba);
                putBe32(out, 4, kind.sectorSize);
                clearSenseLocked();
                return truncate(out, maxLen);
            }
            case VirtioScsiDevice.CDB_SERVICE_ACTION_IN_16: {
                int sa = cdb[1] & 0x1F;
                if (sa != VirtioScsiDevice.CDB_SA_READ_CAPACITY_16) {
                    setSenseLocked(
                        VirtioScsiDevice.SENSE_ILLEGAL_REQUEST,
                        VirtioScsiDevice.ASC_INVALID_FIELD_IN_CDB,
                        0x00);
                    return null;
                }
                if (consumeUnitAttentionLocked()) {
                    return null;
                }
                long totalBlocks = getTotalBlocksLocked();
                if (backend == null || totalBlocks <= 0L) {
                    setSenseLocked(VirtioScsiDevice.SENSE_NOT_READY, VirtioScsiDevice.ASC_MEDIUM_NOT_PRESENT, 0x00);
                    return null;
                }
                byte[] out = new byte[32];
                putBe64(out, 0, totalBlocks - 1L);
                putBe32(out, 8, kind.sectorSize);
                clearSenseLocked();
                return truncate(out, maxLen);
            }
            case VirtioScsiDevice.CDB_READ_FORMAT_CAPACITIES: {
                long totalBlocks = getTotalBlocksLocked();
                byte[] out = new byte[12];
                out[3] = 8; // Capacity list length = 8
                long capBlocks = (totalBlocks > 0L) ? Math.min(totalBlocks, 0xFFFF_FFFFL) : 0L;
                putBe32(out, 4, (int) capBlocks);
                out[8] = (byte) ((backend != null && totalBlocks > 0L) ? 0x02 : 0x03);
                out[9] = (byte) ((kind.sectorSize >>> 16) & 0xFF);
                out[10] = (byte) ((kind.sectorSize >>> 8) & 0xFF);
                out[11] = (byte) (kind.sectorSize & 0xFF);
                clearSenseLocked();
                return truncate(out, maxLen);
            }
            case VirtioScsiDevice.CDB_MODE_SENSE_6:
                return handleModeSenseLocked(false, cdb[2] & 0x3F, maxLen);
            case VirtioScsiDevice.CDB_MODE_SENSE_10:
                return handleModeSenseLocked(true, cdb[2] & 0x3F, maxLen);
            case VirtioScsiDevice.CDB_READ_10: {
                long lba = getBe32(cdb, 2) & 0xFFFF_FFFFL;
                long blocks = getBe16(cdb, 7) & 0xFFFFL;
                return handleReadBlocksLocked(lba, blocks, maxLen);
            }
            case VirtioScsiDevice.CDB_READ_12: {
                long lba = getBe32(cdb, 2) & 0xFFFF_FFFFL;
                long blocks = getBe32(cdb, 6) & 0xFFFF_FFFFL;
                return handleReadBlocksLocked(lba, blocks, maxLen);
            }
            case VirtioScsiDevice.CDB_READ_16: {
                long lba = getBe64(cdb, 2);
                long blocks = getBe32(cdb, 10) & 0xFFFF_FFFFL;
                return handleReadBlocksLocked(lba, blocks, maxLen);
            }
            case VirtioScsiDevice.CDB_READ_TOC:
                return handleReadTocLocked(cdb, maxLen);
            case VirtioScsiDevice.CDB_GET_CONFIGURATION:
                return handleGetConfigurationLocked(maxLen);
            case VirtioScsiDevice.CDB_GET_EVENT_STATUS_NOTIFICATION:
                return handleGesnLocked(maxLen);
            default:
                setSenseLocked(
                    VirtioScsiDevice.SENSE_ILLEGAL_REQUEST,
                    VirtioScsiDevice.ASC_INVALID_COMMAND_OPCODE,
                    0x00);
                return null;
        }
    }

    private int executeDataOutCdbLocked(byte[] cdb, int cbLen, byte[] data, int length) {
        int op = cdb[0] & 0xFF;
        switch (op) {
            case VirtioScsiDevice.CDB_WRITE_10: {
                long lba = getBe32(cdb, 2) & 0xFFFF_FFFFL;
                long blocks = getBe16(cdb, 7) & 0xFFFFL;
                return handleWriteBlocksLocked(lba, blocks, data, length);
            }
            case VirtioScsiDevice.CDB_WRITE_12: {
                long lba = getBe32(cdb, 2) & 0xFFFF_FFFFL;
                long blocks = getBe32(cdb, 6) & 0xFFFF_FFFFL;
                return handleWriteBlocksLocked(lba, blocks, data, length);
            }
            case VirtioScsiDevice.CDB_WRITE_16: {
                long lba = getBe64(cdb, 2);
                long blocks = getBe32(cdb, 10) & 0xFFFF_FFFFL;
                return handleWriteBlocksLocked(lba, blocks, data, length);
            }
            case VirtioScsiDevice.CDB_MODE_SELECT_6:
            case VirtioScsiDevice.CDB_MODE_SELECT_10:
                clearSenseLocked();
                return CSW_STATUS_PASSED;
            default:
                setSenseLocked(
                    VirtioScsiDevice.SENSE_ILLEGAL_REQUEST,
                    VirtioScsiDevice.ASC_INVALID_COMMAND_OPCODE,
                    0x00);
                return CSW_STATUS_FAILED;
        }
    }

    private byte[] handleInquiryLocked(byte[] cdb, int maxLen) {
        boolean evpd = (cdb[1] & 0x01) != 0;
        int pageCode = cdb[2] & 0xFF;
        int allocLen = Math.min(maxLen, getBe16(cdb, 3) & 0xFFFF);
        if (allocLen == 0) {
            allocLen = Math.min(maxLen, cdb[4] & 0xFF);
        }
        if (allocLen <= 0) {
            allocLen = maxLen;
        }
        if (evpd) {
            if (pageCode == 0x00) {
                byte[] vpd = new byte[] { (byte) (kind.scsiDeviceType & 0x1F), 0x00, 0x00, 0x03, 0x00, (byte) 0x80,
                    (byte) 0x83 };
                return truncate(vpd, allocLen);
            }
            if (pageCode == 0x80) {
                byte[] sn = serialHex.getBytes(StandardCharsets.US_ASCII);
                byte[] vpd = new byte[4 + sn.length];
                vpd[0] = (byte) (kind.scsiDeviceType & 0x1F);
                vpd[1] = (byte) 0x80;
                vpd[3] = (byte) sn.length;
                System.arraycopy(sn, 0, vpd, 4, sn.length);
                return truncate(vpd, allocLen);
            }
            if (pageCode == 0x83) {
                byte[] idBytes = ("OC-RISCV " + serialHex).getBytes(StandardCharsets.US_ASCII);
                int descLen = 4 + idBytes.length;
                byte[] vpd = new byte[4 + descLen];
                vpd[0] = (byte) (kind.scsiDeviceType & 0x1F);
                vpd[1] = (byte) 0x83;
                vpd[2] = (byte) ((descLen >>> 8) & 0xFF);
                vpd[3] = (byte) (descLen & 0xFF);
                vpd[4] = 0x02; // Code set = ASCII
                vpd[5] = 0x01; // Association = LU, Identifier Type = T10 Vendor ID
                vpd[7] = (byte) idBytes.length;
                System.arraycopy(idBytes, 0, vpd, 8, idBytes.length);
                return truncate(vpd, allocLen);
            }
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_INVALID_FIELD_IN_CDB, 0x00);
            return null;
        }

        byte[] inq = new byte[36];
        inq[0] = (byte) (kind.scsiDeviceType & 0x1F);
        inq[1] = (byte) (kind.removable ? 0x80 : 0x00);
        inq[2] = 0x05; // SPC-3
        inq[3] = 0x02; // Response Data Format 2
        inq[4] = 31; // Additional length (36 - 5)
        copyPaddedAscii(inq, 8, "OC-RISCV", 8);
        copyPaddedAscii(inq, 16, productId, 16);
        copyPaddedAscii(inq, 32, "1.0 ", 4);
        return truncate(inq, allocLen);
    }

    private byte[] handleRequestSenseLocked(int maxLen) {
        int sk = senseKey;
        int asc = senseAsc;
        int ascq = senseAscq;
        if (sk == VirtioScsiDevice.SENSE_NO_SENSE && unitAttentionAsc != 0) {
            sk = VirtioScsiDevice.SENSE_UNIT_ATTENTION;
            asc = unitAttentionAsc;
            ascq = unitAttentionAscq;
            unitAttentionAsc = 0;
            unitAttentionAscq = 0;
        }
        clearSenseLocked();
        byte[] sense = new byte[FIXED_SENSE_LEN];
        sense[0] = 0x70; // Current errors, fixed format
        sense[2] = (byte) (sk & 0x0F);
        sense[7] = 10; // Additional sense length
        sense[12] = (byte) (asc & 0xFF);
        sense[13] = (byte) (ascq & 0xFF);
        return truncate(sense, maxLen);
    }

    private byte[] handleModeSenseLocked(boolean mode10, int pageCode, int maxLen) {
        if (consumeUnitAttentionLocked()) {
            return null;
        }
        boolean includeCaching = (pageCode == 0x08 || pageCode == 0x3F);
        boolean includeMm = (kind == VirtioScsiDevice.TargetKind.OPTICAL) && (pageCode == 0x2A || pageCode == 0x3F);
        int hdrLen = mode10 ? 8 : 4;
        int bodyLen = (includeCaching ? 20 : 0) + (includeMm ? 22 : 0);
        byte[] out = new byte[hdrLen + bodyLen];
        int devSpec = isReadOnlyLocked() ? 0x80 : 0x00;
        if (mode10) {
            int dataLen = out.length - 2;
            out[0] = (byte) ((dataLen >>> 8) & 0xFF);
            out[1] = (byte) (dataLen & 0xFF);
            out[3] = (byte) devSpec;
        } else {
            out[0] = (byte) ((out.length - 1) & 0xFF);
            out[2] = (byte) devSpec;
        }
        int pos = hdrLen;
        if (includeCaching) {
            out[pos] = 0x08; // Caching page
            out[pos + 1] = 0x12; // Length 18
            out[pos + 2] = 0x04; // WCE = 1
            pos += 20;
        }
        if (includeMm) {
            out[pos] = 0x2A; // MM Capabilities & Mechanical Status
            out[pos + 1] = 0x14; // Length 20
            out[pos + 2] = 0x0B; // Read CD-R/CD-RW/DVD-ROM
            out[pos + 6] = 0x29; // Lock + Eject + Tray
            out[pos + 8] = 0x05;
            out[pos + 9] = (byte) 0x80; // Max read speed
        }
        clearSenseLocked();
        return truncate(out, maxLen);
    }

    private byte[] handleReadBlocksLocked(long lba, long blocks, int maxLen) {
        if (consumeUnitAttentionLocked()) {
            return null;
        }
        if (backend == null) {
            setSenseLocked(VirtioScsiDevice.SENSE_NOT_READY, VirtioScsiDevice.ASC_MEDIUM_NOT_PRESENT, 0x00);
            return null;
        }
        if (blocks == 0L) {
            clearSenseLocked();
            return EMPTY_BYTES;
        }
        long totalBlocks = getTotalBlocksLocked();
        if (lba < 0L || blocks < 0L || lba > totalBlocks || blocks > totalBlocks - lba) {
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_LBA_OUT_OF_RANGE, 0x00);
            return null;
        }
        long byteLenLong = blocks * (long) kind.sectorSize;
        if (byteLenLong > (long) maxLen || byteLenLong > (long) MAX_TRANSFER_BYTES) {
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_INVALID_FIELD_IN_CDB, 0x00);
            return null;
        }
        int byteLen = (int) byteLenLong;
        byte[] buf = new byte[byteLen];
        long byteOff = lba * (long) kind.sectorSize;
        long backendSize = backend.getSizeBytes();
        int readable = (byteOff < backendSize) ? (int) Math.min((long) byteLen, backendSize - byteOff) : 0;
        try {
            if (readable > 0) {
                backend.read(byteOff, buf, 0, readable);
            }
        } catch (IOException e) {
            setSenseLocked(VirtioScsiDevice.SENSE_MEDIUM_ERROR, VirtioScsiDevice.ASC_UNRECOVERED_READ_ERROR, 0x00);
            return null;
        }
        readBytesTotal += byteLen;
        clearSenseLocked();
        return buf;
    }

    private int handleWriteBlocksLocked(long lba, long blocks, byte[] data, int length) {
        if (consumeUnitAttentionLocked()) {
            return CSW_STATUS_FAILED;
        }
        if (backend == null) {
            setSenseLocked(VirtioScsiDevice.SENSE_NOT_READY, VirtioScsiDevice.ASC_MEDIUM_NOT_PRESENT, 0x00);
            return CSW_STATUS_FAILED;
        }
        if (isReadOnlyLocked()) {
            setSenseLocked(VirtioScsiDevice.SENSE_DATA_PROTECT, VirtioScsiDevice.ASC_WRITE_PROTECTED, 0x00);
            return CSW_STATUS_FAILED;
        }
        if (blocks == 0L) {
            clearSenseLocked();
            return CSW_STATUS_PASSED;
        }
        long totalBlocks = getTotalBlocksLocked();
        if (lba < 0L || blocks < 0L || lba > totalBlocks || blocks > totalBlocks - lba) {
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_LBA_OUT_OF_RANGE, 0x00);
            return CSW_STATUS_FAILED;
        }
        long byteLenLong = blocks * (long) kind.sectorSize;
        if (byteLenLong > (long) length || byteLenLong > (long) MAX_TRANSFER_BYTES) {
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_INVALID_FIELD_IN_CDB, 0x00);
            return CSW_STATUS_FAILED;
        }
        int byteLen = (int) byteLenLong;
        long byteOff = lba * (long) kind.sectorSize;
        try {
            backend.write(byteOff, data, 0, byteLen);
        } catch (IOException e) {
            setSenseLocked(VirtioScsiDevice.SENSE_MEDIUM_ERROR, VirtioScsiDevice.ASC_WRITE_ERROR, 0x00);
            return CSW_STATUS_FAILED;
        }
        writeBytesTotal += byteLen;
        clearSenseLocked();
        return CSW_STATUS_PASSED;
    }

    private byte[] handleReadTocLocked(byte[] cdb, int maxLen) {
        if (kind != VirtioScsiDevice.TargetKind.OPTICAL) {
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_INVALID_COMMAND_OPCODE, 0x00);
            return null;
        }
        if (backend == null) {
            setSenseLocked(VirtioScsiDevice.SENSE_NOT_READY, VirtioScsiDevice.ASC_MEDIUM_NOT_PRESENT, 0x00);
            return null;
        }
        long blocks = getTotalBlocksLocked();
        byte[] toc = new byte[20];
        toc[0] = 0x00;
        toc[1] = 18; // Data length = 20 - 2
        toc[2] = 1; // First track
        toc[3] = 1; // Last track
        // Track 1 descriptor
        toc[5] = 0x14; // Data track
        toc[6] = 1; // Track 1
        // Lead-out descriptor (0xAA)
        toc[13] = 0x14;
        toc[14] = (byte) 0xAA;
        putBe32(toc, 16, (int) Math.min(blocks, 0xFFFF_FFFFL));
        clearSenseLocked();
        return truncate(toc, maxLen);
    }

    private byte[] handleGetConfigurationLocked(int maxLen) {
        if (kind != VirtioScsiDevice.TargetKind.OPTICAL) {
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_INVALID_COMMAND_OPCODE, 0x00);
            return null;
        }
        byte[] out = new byte[8];
        putBe32(out, 0, 4);
        int profile = (backend != null) ? 0x0008 : 0x0000; // CD-ROM profile when media loaded
        out[6] = (byte) ((profile >>> 8) & 0xFF);
        out[7] = (byte) (profile & 0xFF);
        clearSenseLocked();
        return truncate(out, maxLen);
    }

    private byte[] handleGesnLocked(int maxLen) {
        if (kind != VirtioScsiDevice.TargetKind.OPTICAL) {
            setSenseLocked(VirtioScsiDevice.SENSE_ILLEGAL_REQUEST, VirtioScsiDevice.ASC_INVALID_COMMAND_OPCODE, 0x00);
            return null;
        }
        byte[] out = new byte[8];
        out[1] = 6; // Event data length
        out[2] = 0x04; // Media class
        out[3] = 0x10; // Supported: Media
        out[4] = 0x00; // No change
        out[5] = (byte) (backend != null ? 0x02 : 0x00); // Media present bit
        clearSenseLocked();
        return truncate(out, maxLen);
    }

    // -------------------------------------------------------------------------
    // USB Descriptor & Binary Helpers
    // -------------------------------------------------------------------------

    private static byte[] buildDeviceDescriptor(int vid, int pid) {
        return new byte[] {
            18, // bLength
            0x01, // bDescriptorType = DEVICE
            0x00, 0x02, // bcdUSB = 2.00
            0x00, // bDeviceClass (interface)
            0x00, // bDeviceSubClass
            0x00, // bDeviceProtocol
            64, // bMaxPacketSize0
            (byte) (vid & 0xFF), (byte) ((vid >>> 8) & 0xFF),
            (byte) (pid & 0xFF), (byte) ((pid >>> 8) & 0xFF),
            0x00, 0x01, // bcdDevice = 1.00
            1, // iManufacturer
            2, // iProduct
            3, // iSerialNumber (required >= 12 hex chars per BOT §4.1.1)
            1 // bNumConfigurations
        };
    }

    private static byte[] buildConfigDescriptor(int descType, int bulkMps) {
        int totalLen = 9 + 9 + 7 + 7; // 32 bytes
        return new byte[] {
            // Configuration Descriptor (9 bytes)
            9, (byte) descType,
            (byte) (totalLen & 0xFF), (byte) ((totalLen >>> 8) & 0xFF),
            1, // bNumInterfaces
            1, // bConfigurationValue
            0, // iConfiguration
            (byte) 0xC0, // bmAttributes (Self-Powered)
            50, // bMaxPower (100 mA)
            // Interface Descriptor (9 bytes)
            9, 0x04,
            0, // bInterfaceNumber
            0, // bAlternateSetting
            2, // bNumEndpoints (Bulk OUT + Bulk IN)
            (byte) CLASS_MASS_STORAGE,
            (byte) SUBCLASS_SCSI,
            (byte) PROTOCOL_BOT,
            0, // iInterface
            // Endpoint 1 OUT (Bulk OUT, DCI 2)
            7, 0x05,
            (byte) EP_OUT_ADDR,
            0x02, // bmAttributes = Bulk
            (byte) (bulkMps & 0xFF), (byte) ((bulkMps >>> 8) & 0xFF),
            0, // bInterval
            // Endpoint 2 IN (Bulk IN, DCI 5)
            7, 0x05,
            (byte) EP_IN_ADDR,
            0x02, // bmAttributes = Bulk
            (byte) (bulkMps & 0xFF), (byte) ((bulkMps >>> 8) & 0xFF),
            0 // bInterval
        };
    }

    private static byte[] buildUsbStringDescriptor(String s) {
        int len = 2 + s.length() * 2;
        byte[] out = new byte[len];
        out[0] = (byte) len;
        out[1] = 0x03;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            out[2 + i * 2] = (byte) (c & 0xFF);
            out[2 + i * 2 + 1] = (byte) ((c >>> 8) & 0xFF);
        }
        return out;
    }

    /** Produces a valid >= 12-char uppercase hex USB BOT serial number per BOT spec §4.1.1. */
    private static String sanitizeHexSerial(String hint) {
        StringBuilder sb = new StringBuilder(16);
        if (hint != null) {
            String upper = hint.toUpperCase(Locale.ROOT);
            for (int i = 0; i < upper.length() && sb.length() < 16; i++) {
                char c = upper.charAt(i);
                if ((c >= '0' && c <= '9') || (c >= 'A' && c <= 'F')) {
                    sb.append(c);
                }
            }
        }
        if (sb.length() < 12) {
            String fallback = String.format(
                Locale.ROOT,
                "%08X%08X",
                hint != null ? hint.hashCode() : 0x0C21_5C00,
                0x5402_0001);
            for (int i = 0; i < fallback.length() && sb.length() < 12; i++) {
                sb.append(fallback.charAt(i));
            }
        }
        return sb.toString();
    }

    private static void copyPaddedAscii(byte[] dst, int off, String text, int len) {
        byte[] src = (text != null) ? text.getBytes(StandardCharsets.US_ASCII) : EMPTY_BYTES;
        for (int i = 0; i < len; i++) {
            dst[off + i] = (i < src.length && src[i] >= 0x20 && src[i] <= 0x7E) ? src[i] : (byte) ' ';
        }
    }

    private static byte[] truncate(byte[] src, int maxLen) {
        if (src == null || maxLen <= 0) {
            return EMPTY_BYTES;
        }
        if (src.length <= maxLen) {
            return src;
        }
        return Arrays.copyOf(src, maxLen);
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

    private static int getBe16(byte[] b, int off) {
        return ((b[off] & 0xFF) << 8) | (b[off + 1] & 0xFF);
    }

    private static int getBe32(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
            | ((b[off + 2] & 0xFF) << 8)
            | (b[off + 3] & 0xFF);
    }

    private static long getBe64(byte[] b, int off) {
        long hi = getBe32(b, off) & 0xFFFF_FFFFL;
        long lo = getBe32(b, off + 4) & 0xFFFF_FFFFL;
        return (hi << 32) | lo;
    }

    private static void putBe32(byte[] b, int off, int v) {
        b[off] = (byte) ((v >>> 24) & 0xFF);
        b[off + 1] = (byte) ((v >>> 16) & 0xFF);
        b[off + 2] = (byte) ((v >>> 8) & 0xFF);
        b[off + 3] = (byte) (v & 0xFF);
    }

    private static void putBe64(byte[] b, int off, long v) {
        putBe32(b, off, (int) (v >>> 32));
        putBe32(b, off + 4, (int) v);
    }
}
