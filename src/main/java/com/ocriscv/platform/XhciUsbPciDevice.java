package com.ocriscv.platform;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;

import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;

import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.TrapException;

/**
 * QEMU-compatible PCI USB 3.0 xHCI Host Controller ({@code PCI\VEN_1B36&DEV_000D&CC_0C0330})
 * with built-in virtual USB HID devices and dynamic hot-plug USB root-hub ports:
 * <ul>
 * <li><b>Port 1</b> (USB 2.0 Full-Speed): Virtual USB HID Boot Keyboard ({@code VID=0x0627},
 * {@code PID=0x0001}, 8-byte boot keyboard report on EP1 IN).</li>
 * <li><b>Port 2</b> (USB 2.0 Full-Speed): Virtual USB HID Absolute Tablet Mouse
 * ({@code VID=0x0627}, {@code PID=0x0002}, 6-byte QEMU-style absolute {@code 0..32767} + wheel
 * report on EP1 IN).</li>
 * <li><b>Port 3</b> (USB 2.0 Full-Speed): Reserved empty placeholder for v0.22.0 UAC 1.0 Audio.</li>
 * <li><b>Ports 4..11</b> (USB 2.0 High-Speed): 8 dynamic hot-plug USB Mass Storage Bulk-Only
 * Transport ({@link UsbMassStorageDevice}) ports.</li>
 * <li><b>Ports 12..13</b> (USB 3.0 SuperSpeed): Empty root-hub ports (completing the standard dual
 * USB 2.0 / USB 3.0 Supported Protocol Extended Capability topology expected by Windows/LiberNT
 * {@code usbxhci.sys}, Linux {@code xhci_pci}, and TianoCore EDK II {@code XhciDxe}).</li>
 * </ul>
 *
 * <p>
 * Pure server/common Java with zero Minecraft client or LWJGL class imports. Uses an internal
 * {@code stateLock} strictly ordered outside {@link PciDevice}/{@link PciEcamHostBridge} locks so
 * INTx updates can never invert lock ordering.
 */
public final class XhciUsbPciDevice extends PciDevice {

    // -------------------------------------------------------------------------
    // PCI Identity & BAR0 layout (QEMU qemu-xhci)
    // -------------------------------------------------------------------------

    public static final int VENDOR_ID = 0x1B36;
    public static final int DEVICE_ID = 0x000D;
    public static final int REVISION_ID = 0x01;
    /** Serial Bus Controller / USB Controller / xHCI ({@code CC_0C0330}). */
    public static final int CLASS_CODE = 0x0C_03_30;
    public static final int SUBSYSTEM_VENDOR_ID = 0x1AF4;
    public static final int SUBSYSTEM_ID = 0x1100;
    public static final int INTERRUPT_PIN_INTA = 1;

    /** Default bus-0 PCI slot ({@code 00:0A.0}), immediately after {@link BochsDisplayPciDevice} ({@code 00:09.0}). */
    public static final int DEFAULT_PCI_SLOT = 10;

    public static final int BAR_INDEX = 0;
    public static final int BAR_SIZE = 0x4000; // 16 KiB

    /** PCI config Serial Bus Release Number (xHCI 1.0 §5.2.4, USB 3.0 = 0x30). */
    public static final int PCI_REG_SBRN = 0x60;
    /** PCI config Frame Length Adjustment (default 0x20). */
    public static final int PCI_REG_FLADJ = 0x61;

    // -------------------------------------------------------------------------
    // xHCI 1.0 MMIO Register Offsets (BAR0)
    // -------------------------------------------------------------------------

    public static final int CAP_BASE = 0x0000;
    public static final int CAP_LENGTH = 0x40;
    public static final int HCI_VERSION = 0x0100;
    public static final int EXT_CAP_OFFSET = 0x0020;

    public static final int CAP_CAPLENGTH_HCIVERSION = 0x0000;
    public static final int CAP_HCSPARAMS1 = 0x0004;
    public static final int CAP_HCSPARAMS2 = 0x0008;
    public static final int CAP_HCSPARAMS3 = 0x000C;
    public static final int CAP_HCCPARAMS1 = 0x0010;
    public static final int CAP_DBOFF = 0x0014;
    public static final int CAP_RTSOFF = 0x0018;
    public static final int CAP_HCCPARAMS2 = 0x001C;

    public static final int OP_BASE = CAP_LENGTH; // 0x0040
    public static final int OP_USBCMD = OP_BASE + 0x00;
    public static final int OP_USBSTS = OP_BASE + 0x04;
    public static final int OP_PAGESIZE = OP_BASE + 0x08;
    public static final int OP_DNCTRL = OP_BASE + 0x14;
    public static final int OP_CRCR_LO = OP_BASE + 0x18;
    public static final int OP_CRCR_HI = OP_BASE + 0x1C;
    public static final int OP_DCBAAP_LO = OP_BASE + 0x30;
    public static final int OP_DCBAAP_HI = OP_BASE + 0x34;
    public static final int OP_CONFIG = OP_BASE + 0x38;
    public static final int OP_PORTS_BASE = OP_BASE + 0x400; // 0x0440
    public static final int PORT_REG_STRIDE = 0x10;

    public static final int RT_BASE = 0x1000;
    public static final int RT_MFINDEX = RT_BASE + 0x00;
    public static final int RT_IR0_BASE = RT_BASE + 0x20; // 0x1020
    public static final int RT_IR0_IMAN = RT_IR0_BASE + 0x00;
    public static final int RT_IR0_IMOD = RT_IR0_BASE + 0x04;
    public static final int RT_IR0_ERSTSZ = RT_IR0_BASE + 0x08;
    public static final int RT_IR0_ERSTBA_LO = RT_IR0_BASE + 0x10;
    public static final int RT_IR0_ERSTBA_HI = RT_IR0_BASE + 0x14;
    public static final int RT_IR0_ERDP_LO = RT_IR0_BASE + 0x18;
    public static final int RT_IR0_ERDP_HI = RT_IR0_BASE + 0x1C;

    public static final int DB_BASE = 0x2000;

    // -------------------------------------------------------------------------
    // Controller Topology & Register Bit Definitions
    // -------------------------------------------------------------------------

    public static final int MAX_SLOTS = 16;
    public static final int MAX_INTRS = 1;
    public static final int USB2_PORT_OFFSET = 1;
    public static final int USB2_PORT_COUNT = 11;
    public static final int USB3_PORT_OFFSET = 12;
    public static final int USB3_PORT_COUNT = 2;
    public static final int MAX_PORTS = USB2_PORT_COUNT + USB3_PORT_COUNT; // 13
    public static final int MAX_DCI = 31;

    /** Root hub port 1 (1-based): Virtual USB HID Boot Keyboard. */
    public static final int PORT_KEYBOARD = 1;
    /** Root hub port 2 (1-based): Virtual USB HID Absolute Tablet Mouse. */
    public static final int PORT_TABLET = 2;
    /** Root hub port 3 (1-based): Virtual UAC 1.0 Full-Duplex USB Audio ({@link UsbAudioDevice}). */
    public static final int PORT_AUDIO = 3;
    /** Legacy alias for {@link #PORT_AUDIO}. */
    public static final int PORT_AUDIO_RESERVED = PORT_AUDIO;
    /** Root hub ports 4..11 (1-based): 8 hot-plug USB Mass Storage BOT ports. */
    public static final int STORAGE_PORT_START = 4;
    public static final int STORAGE_PORT_END = 11;
    public static final int MAX_STORAGE_PORTS = STORAGE_PORT_END - STORAGE_PORT_START + 1;

    // xHCI Endpoint Context EP Type encodings (xHCI 1.0 Table 57)
    public static final int EP_TYPE_ISOCH_OUT = 1;
    public static final int EP_TYPE_BULK_OUT = 2;
    public static final int EP_TYPE_INTR_OUT = 3;
    public static final int EP_TYPE_CONTROL = 4;
    public static final int EP_TYPE_ISOCH_IN = 5;
    public static final int EP_TYPE_BULK_IN = 6;
    public static final int EP_TYPE_INTR_IN = 7;

    // USBCMD bits
    public static final int USBCMD_RS = 1 << 0;
    public static final int USBCMD_HCRST = 1 << 1;
    public static final int USBCMD_INTE = 1 << 2;
    public static final int USBCMD_HSEE = 1 << 3;
    public static final int USBCMD_CSS = 1 << 8;
    public static final int USBCMD_CRS = 1 << 9;
    public static final int USBCMD_EWE = 1 << 10;
    public static final int USBCMD_EU3S = 1 << 11;
    private static final int USBCMD_STORED_MASK = USBCMD_RS | USBCMD_INTE | USBCMD_HSEE | USBCMD_EWE | USBCMD_EU3S;

    // USBSTS bits
    public static final int USBSTS_HCH = 1 << 0;
    public static final int USBSTS_HSE = 1 << 2;
    public static final int USBSTS_EINT = 1 << 3;
    public static final int USBSTS_PCD = 1 << 4;
    public static final int USBSTS_SRE = 1 << 10;
    public static final int USBSTS_CNR = 1 << 11;
    private static final int USBSTS_RW1C_MASK = USBSTS_HSE | USBSTS_EINT | USBSTS_PCD | USBSTS_SRE;

    // CRCR bits
    public static final int CRCR_RCS = 1 << 0;
    public static final int CRCR_CS = 1 << 1;
    public static final int CRCR_CA = 1 << 2;
    public static final int CRCR_CRR = 1 << 3;

    // PORTSC bits
    public static final int PORTSC_CCS = 1 << 0;
    public static final int PORTSC_PED = 1 << 1;
    public static final int PORTSC_PR = 1 << 4;
    public static final int PORTSC_PLS_SHIFT = 5;
    public static final int PORTSC_PLS_MASK = 0xF << PORTSC_PLS_SHIFT;
    public static final int PORTSC_PP = 1 << 9;
    public static final int PORTSC_SPEED_SHIFT = 10;
    public static final int PORTSC_PIC_SHIFT = 14;
    public static final int PORTSC_PIC_MASK = 0x3 << PORTSC_PIC_SHIFT;
    public static final int PORTSC_LWS = 1 << 16;
    public static final int PORTSC_CSC = 1 << 17;
    public static final int PORTSC_PEC = 1 << 18;
    public static final int PORTSC_WRC = 1 << 19;
    public static final int PORTSC_OCC = 1 << 20;
    public static final int PORTSC_PRC = 1 << 21;
    public static final int PORTSC_PLC = 1 << 22;
    public static final int PORTSC_CEC = 1 << 23;
    public static final int PORTSC_CHANGE_MASK = PORTSC_CSC | PORTSC_PEC
        | PORTSC_WRC
        | PORTSC_OCC
        | PORTSC_PRC
        | PORTSC_PLC
        | PORTSC_CEC;
    public static final int PORTSC_WAKE_MASK = (1 << 25) | (1 << 26) | (1 << 27);

    public static final int PLS_U0 = 0;
    public static final int PLS_U3 = 3;
    public static final int PLS_DISABLED = 4;
    public static final int PLS_RXDETECT = 5;
    public static final int PLS_POLLING = 7;
    public static final int PLS_RESUME = 15;

    public static final int SPEED_FULL = 1;
    public static final int SPEED_LOW = 2;
    public static final int SPEED_HIGH = 3;
    public static final int SPEED_SUPER = 4;

    // IMAN / ERDP bits
    public static final int IMAN_IP = 1 << 0;
    public static final int IMAN_IE = 1 << 1;
    public static final int ERDP_EHB = 1 << 3;
    private static final int DEFAULT_IMOD = 0x0000_0FA0; // 4000 * 250 ns = 1 ms

    // TRB types (xHCI 1.0 Table 131)
    public static final int TRB_NORMAL = 1;
    public static final int TRB_SETUP = 2;
    public static final int TRB_DATA = 3;
    public static final int TRB_STATUS = 4;
    public static final int TRB_ISOCH = 5;
    public static final int TRB_LINK = 6;
    public static final int TRB_EVENT_DATA = 7;
    public static final int TRB_NOOP = 8;

    public static final int CMD_ENABLE_SLOT = 9;
    public static final int CMD_DISABLE_SLOT = 10;
    public static final int CMD_ADDRESS_DEVICE = 11;
    public static final int CMD_CONFIGURE_ENDPOINT = 12;
    public static final int CMD_EVALUATE_CONTEXT = 13;
    public static final int CMD_RESET_ENDPOINT = 14;
    public static final int CMD_STOP_ENDPOINT = 15;
    public static final int CMD_SET_TR_DEQUEUE = 16;
    public static final int CMD_RESET_DEVICE = 17;
    public static final int CMD_FORCE_HEADER = 22;
    public static final int CMD_NOOP = 23;

    public static final int EVT_TRANSFER = 32;
    public static final int EVT_COMMAND_COMPLETION = 33;
    public static final int EVT_PORT_STATUS_CHANGE = 34;

    // TRB control flags
    public static final int TRB_CYCLE = 1 << 0;
    public static final int TRB_TC = 1 << 1;
    public static final int TRB_ISP = 1 << 2;
    public static final int TRB_ED = 1 << 2;
    public static final int TRB_CHAIN = 1 << 4;
    public static final int TRB_IOC = 1 << 5;
    public static final int TRB_IDT = 1 << 6;
    public static final int TRB_BSR = 1 << 9;
    public static final int TRB_DC = 1 << 9;
    public static final int TRB_ISOCH_SIA = 1 << 31;

    /** Real-time xHCI microframe period (125 us = 8 microframes per 1 ms USB frame). */
    public static final long MICROFRAME_NANOS = 125_000L;
    /** Real-time USB 2.0 Full-Speed Isochronous frame interval (1.000 ms). */
    public static final long ISOCH_FRAME_NANOS = 1_000_000L;
    /** Maximum Isochronous frames processed in a normal {@link #poll()} burst (8 ms). */
    public static final int MAX_ISOCH_BURST_FRAMES = 8;
    /** Bounded Isochronous catch-up ceiling when lag accumulates across a tick (50 ms = 1 MC tick). */
    public static final int MAX_ISOCH_CATCHUP_FRAMES = 50;

    /** Monotonic nanosecond clock abstraction (injectable for deterministic unit tests). */
    public interface NanoClock {

        long nanoTime();
    }

    private static final NanoClock SYSTEM_NANO_CLOCK = new NanoClock() {

        @Override
        public long nanoTime() {
            return System.nanoTime();
        }
    };

    // Completion codes (xHCI 1.0 Table 130)
    public static final int COMP_SUCCESS = 1;
    public static final int COMP_USB_TRANSACTION_ERROR = 4;
    public static final int COMP_TRB_ERROR = 5;
    public static final int COMP_STALL_ERROR = 6;
    public static final int COMP_NO_SLOTS_ERROR = 9;
    public static final int COMP_SLOT_NOT_ENABLED_ERROR = 11;
    public static final int COMP_EP_NOT_ENABLED_ERROR = 12;
    public static final int COMP_SHORT_PACKET = 13;
    public static final int COMP_PARAMETER_ERROR = 17;
    public static final int COMP_CONTEXT_STATE_ERROR = 19;
    public static final int COMP_COMMAND_RING_STOPPED = 24;
    public static final int COMP_COMMAND_ABORTED = 25;
    public static final int COMP_STOPPED = 26;
    public static final int COMP_STOPPED_LENGTH_INVALID = 27;

    // Slot & Endpoint states
    public static final int SLOT_DISABLED = 0;
    public static final int SLOT_DEFAULT = 1;
    public static final int SLOT_ADDRESSED = 2;
    public static final int SLOT_CONFIGURED = 3;

    public static final int EP_DISABLED = 0;
    public static final int EP_RUNNING = 1;
    public static final int EP_HALTED = 2;
    public static final int EP_STOPPED = 3;
    public static final int EP_ERROR = 4;

    // Virtual USB HID device constants
    public static final int USB_VID = 0x0627;
    public static final int USB_PID_KEYBOARD = 0x0001;
    public static final int USB_PID_TABLET = 0x0002;
    public static final int KBD_REPORT_SIZE = 8;
    public static final int TABLET_REPORT_SIZE = 6;
    public static final int ABS_MIN = 0;
    public static final int ABS_MAX = 32767;
    public static final int HID_EP1_IN_DCI = 3;

    private static final int MAX_PENDING_REPORTS = 64;
    private static final int MAX_RING_STEPS = 256;
    private static final int MAX_BULK_TD_SEGS = 256;
    private static final int MAX_BULK_TRANSFER_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ISOCH_TD_SEGS = 32;
    private static final int MAX_ISOCH_TRANSFER_BYTES = 65536;
    private static final int MAX_LINK_HOPS = 32;
    private static final int MAX_ERST_SEGMENTS = 128;
    private static final byte[] EMPTY_BYTES = new byte[0];

    // Standard USB descriptors
    private static final byte[] USB_STRING_LANG = new byte[] { 4, 0x03, 0x09, 0x04 };
    private static final byte[] USB_STRING_MANUFACTURER = buildUsbStringDescriptor("OC-RISCV");
    private static final byte[] USB_STRING_KBD_PRODUCT = buildUsbStringDescriptor("USB HID Keyboard");
    private static final byte[] USB_STRING_KBD_SERIAL = buildUsbStringDescriptor("0001");
    private static final byte[] USB_STRING_TABLET_PRODUCT = buildUsbStringDescriptor("USB HID Tablet");
    private static final byte[] USB_STRING_TABLET_SERIAL = buildUsbStringDescriptor("0002");

    private static final byte[] KBD_DEVICE_DESC = buildDeviceDescriptor(USB_VID, USB_PID_KEYBOARD);
    private static final byte[] TABLET_DEVICE_DESC = buildDeviceDescriptor(USB_VID, USB_PID_TABLET);

    /** Standard USB HID 1.11 Appendix B.1 Boot Keyboard Report Descriptor (64 bytes, 8-byte IN report). */
    public static final byte[] KBD_REPORT_DESC = new byte[] {
        0x05, 0x01, // Usage Page (Generic Desktop)
        0x09, 0x06, // Usage (Keyboard)
        (byte) 0xA1, 0x01, // Collection (Application)
        0x75, 0x01, //   Report Size (1)
        (byte) 0x95, 0x08, //   Report Count (8)
        0x05, 0x07, //   Usage Page (Key Codes)
        0x19, (byte) 0xE0, //   Usage Minimum (Left Control)
        0x29, (byte) 0xE7, //   Usage Maximum (Right GUI)
        0x15, 0x00, //   Logical Minimum (0)
        0x25, 0x01, //   Logical Maximum (1)
        (byte) 0x81, 0x02, //   Input (Data, Variable, Absolute) - Modifier byte
        (byte) 0x95, 0x01, //   Report Count (1)
        0x75, 0x08, //   Report Size (8)
        (byte) 0x81, 0x01, //   Input (Constant) - Reserved byte
        (byte) 0x95, 0x05, //   Report Count (5)
        0x75, 0x01, //   Report Size (1)
        0x05, 0x08, //   Usage Page (LEDs)
        0x19, 0x01, //   Usage Minimum (Num Lock)
        0x29, 0x05, //   Usage Maximum (Kana)
        (byte) 0x91, 0x02, //   Output (Data, Variable, Absolute) - LED report
        (byte) 0x95, 0x01, //   Report Count (1)
        0x75, 0x03, //   Report Size (3)
        (byte) 0x91, 0x01, //   Output (Constant) - LED padding
        (byte) 0x95, 0x06, //   Report Count (6)
        0x75, 0x08, //   Report Size (8)
        0x15, 0x00, //   Logical Minimum (0)
        0x26, (byte) 0xFF, 0x00, //   Logical Maximum (255, signed 16-bit)
        0x05, 0x07, //   Usage Page (Key Codes)
        0x19, 0x00, //   Usage Minimum (0)
        0x29, (byte) 0xFF, //   Usage Maximum (255)
        (byte) 0x81, 0x00, //   Input (Data, Array) - 6 key slots
        (byte) 0xC0 // End Collection
    };

    /** QEMU-compatible USB HID Absolute Tablet Report Descriptor (74 bytes, 6-byte IN report). */
    public static final byte[] TABLET_REPORT_DESC = new byte[] {
        0x05, 0x01, // Usage Page (Generic Desktop)
        0x09, 0x02, // Usage (Mouse)
        (byte) 0xA1, 0x01, // Collection (Application)
        0x09, 0x01, //   Usage (Pointer)
        (byte) 0xA1, 0x00, //   Collection (Physical)
        0x05, 0x09, //     Usage Page (Button)
        0x19, 0x01, //     Usage Minimum (Button 1 = Left)
        0x29, 0x05, //     Usage Maximum (Button 5 = Extra/Forward)
        0x15, 0x00, //     Logical Minimum (0)
        0x25, 0x01, //     Logical Maximum (1)
        (byte) 0x95, 0x05, //     Report Count (5)
        0x75, 0x01, //     Report Size (1)
        (byte) 0x81, 0x02, //     Input (Data, Variable, Absolute) - Buttons 1..5
        (byte) 0x95, 0x01, //     Report Count (1)
        0x75, 0x03, //     Report Size (3)
        (byte) 0x81, 0x01, //     Input (Constant) - 3-bit padding
        0x05, 0x01, //     Usage Page (Generic Desktop)
        0x09, 0x30, //     Usage (X)
        0x09, 0x31, //     Usage (Y)
        0x15, 0x00, //     Logical Minimum (0)
        0x26, (byte) 0xFF, 0x7F, //     Logical Maximum (32767)
        0x35, 0x00, //     Physical Minimum (0)
        0x46, (byte) 0xFF, 0x7F, //     Physical Maximum (32767)
        0x75, 0x10, //     Report Size (16)
        (byte) 0x95, 0x02, //     Report Count (2)
        (byte) 0x81, 0x02, //     Input (Data, Variable, Absolute) - X, Y (le16 each)
        0x05, 0x01, //     Usage Page (Generic Desktop)
        0x09, 0x38, //     Usage (Wheel)
        0x15, (byte) 0x81, //     Logical Minimum (-127)
        0x25, 0x7F, //     Logical Maximum (+127)
        0x35, 0x00, //     Physical Minimum (0)
        0x45, 0x00, //     Physical Maximum (0)
        0x75, 0x08, //     Report Size (8)
        (byte) 0x95, 0x01, //     Report Count (1)
        (byte) 0x81, 0x06, //     Input (Data, Variable, Relative) - Wheel (s8)
        (byte) 0xC0, //   End Collection (Physical)
        (byte) 0xC0 // End Collection (Application)
    };

    private static final byte[] KBD_CONFIG_DESC = buildConfigDescriptor(0x01, 0x01, KBD_REPORT_DESC.length, 8);
    private static final byte[] TABLET_CONFIG_DESC = buildConfigDescriptor(0x00, 0x00, TABLET_REPORT_DESC.length, 8);

    /** Linux {@code KEY_*} (input-event-codes.h) to USB HID Usage Page {@code 0x07} ID table. */
    private static final int[] LINUX_TO_HID_USAGE = buildLinuxToHidUsageTable();

    // -------------------------------------------------------------------------
    // Internal state structs
    // -------------------------------------------------------------------------

    private static final class HidDeviceState implements UsbDevice {

        final boolean tablet;
        int usbAddress;
        int configuration;
        int hidProtocol = 1;
        int hidIdle;
        int kbdLeds;
        boolean remoteWakeup;

        // Keyboard live state
        int modifierMask;
        final int[] pressedKeys = new int[6];
        int pressedKeyCount;

        // Tablet live state
        int buttons;
        int absX;
        int absY;

        final Deque<byte[]> pendingReports = new ArrayDeque<byte[]>(MAX_PENDING_REPORTS);
        long completedReports;
        long controlTransfers;

        HidDeviceState(boolean tablet) {
            this.tablet = tablet;
        }

        @Override
        public int getPortSpeed() {
            return SPEED_FULL;
        }

        @Override
        public void setUsbAddress(int usbAddress) {
            this.usbAddress = usbAddress & 0x7F;
        }

        @Override
        public int getUsbAddress() {
            return usbAddress;
        }

        @Override
        public void resetUsb(boolean clearHostLiveState) {
            usbAddress = 0;
            configuration = 0;
            hidProtocol = 1;
            hidIdle = 0;
            kbdLeds = 0;
            remoteWakeup = false;
            pendingReports.clear();
            if (clearHostLiveState) {
                modifierMask = 0;
                Arrays.fill(pressedKeys, 0);
                pressedKeyCount = 0;
                buttons = 0;
            }
        }

        byte[] buildCurrentReport(int wheelDelta) {
            if (tablet) {
                byte[] r = new byte[TABLET_REPORT_SIZE];
                r[0] = (byte) (buttons & 0x1F);
                r[1] = (byte) (absX & 0xFF);
                r[2] = (byte) ((absX >>> 8) & 0xFF);
                r[3] = (byte) (absY & 0xFF);
                r[4] = (byte) ((absY >>> 8) & 0xFF);
                int clampedWheel = Math.max(-127, Math.min(127, wheelDelta));
                r[5] = (byte) clampedWheel;
                return r;
            }
            byte[] r = new byte[KBD_REPORT_SIZE];
            r[0] = (byte) (modifierMask & 0xFF);
            r[1] = 0;
            for (int i = 0; i < 6; i++) {
                r[2 + i] = (byte) (pressedKeys[i] & 0xFF);
            }
            return r;
        }

        void enqueueReport(byte[] report, boolean coalesceTabletMove) {
            if (coalesceTabletMove && tablet && report.length == TABLET_REPORT_SIZE && report[5] == 0
                && !pendingReports.isEmpty()) {
                byte[] last = pendingReports.peekLast();
                if (last != null && last.length == TABLET_REPORT_SIZE && last[5] == 0 && last[0] == report[0]) {
                    last[1] = report[1];
                    last[2] = report[2];
                    last[3] = report[3];
                    last[4] = report[4];
                    return;
                }
            }
            while (pendingReports.size() >= MAX_PENDING_REPORTS) {
                pendingReports.pollFirst();
            }
            pendingReports.addLast(report);
        }

        boolean hasPendingReport() {
            return !pendingReports.isEmpty();
        }

        byte[] pollReport() {
            return pendingReports.pollFirst();
        }

        boolean isHidKeyPressed(int hidUsage) {
            if (hidUsage >= 0xE0 && hidUsage <= 0xE7) {
                return (modifierMask & (1 << (hidUsage - 0xE0))) != 0;
            }
            if (hidUsage <= 0 || hidUsage > 0xFF) {
                return false;
            }
            for (int i = 0; i < pressedKeyCount; i++) {
                if (pressedKeys[i] == hidUsage) {
                    return true;
                }
            }
            return false;
        }

        boolean updateKeyboardKey(int hidUsage, boolean pressed) {
            if (tablet || hidUsage <= 0 || hidUsage > 0xFF) {
                return false;
            }
            if (hidUsage >= 0xE0 && hidUsage <= 0xE7) {
                int bit = 1 << (hidUsage - 0xE0);
                int next = pressed ? (modifierMask | bit) : (modifierMask & ~bit);
                if (next == modifierMask) {
                    return false;
                }
                modifierMask = next;
                enqueueReport(buildCurrentReport(0), false);
                return true;
            }
            if (pressed) {
                for (int i = 0; i < pressedKeyCount; i++) {
                    if (pressedKeys[i] == hidUsage) {
                        return false;
                    }
                }
                if (pressedKeyCount < 6) {
                    pressedKeys[pressedKeyCount++] = hidUsage;
                } else {
                    // Roll oldest key slot forward on >6KRO overflow cleanly.
                    System.arraycopy(pressedKeys, 1, pressedKeys, 0, 5);
                    pressedKeys[5] = hidUsage;
                }
                enqueueReport(buildCurrentReport(0), false);
                return true;
            }
            int idx = -1;
            for (int i = 0; i < pressedKeyCount; i++) {
                if (pressedKeys[i] == hidUsage) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                return false;
            }
            for (int i = idx; i < pressedKeyCount - 1; i++) {
                pressedKeys[i] = pressedKeys[i + 1];
            }
            pressedKeys[--pressedKeyCount] = 0;
            enqueueReport(buildCurrentReport(0), false);
            return true;
        }

        int releaseAllKeyboardKeys() {
            if (tablet) {
                return 0;
            }
            int count = Integer.bitCount(modifierMask & 0xFF) + pressedKeyCount;
            if (count == 0) {
                return 0;
            }
            modifierMask = 0;
            Arrays.fill(pressedKeys, 0);
            pressedKeyCount = 0;
            enqueueReport(buildCurrentReport(0), false);
            return count;
        }

        @Override
        public boolean hasPendingInterruptIn(int dci) {
            return dci == HID_EP1_IN_DCI && hasPendingReport();
        }

        @Override
        public byte[] pollInterruptIn(int dci) {
            return (dci == HID_EP1_IN_DCI) ? pollReport() : null;
        }

        @Override
        public void onInterruptInCompleted(int dci) {
            if (dci == HID_EP1_IN_DCI) {
                completedReports++;
            }
        }

        /**
         * Processes a USB Chapter 9 or HID class control transfer on EP0.
         *
         * @return response byte array (empty for zero-length OUT/status transfers), or {@code null} to STALL
         */
        @Override
        public byte[] handleControlRequest(int bmRequestType, int bRequest, int wValue, int wIndex, int wLength,
            byte[] outData) {
            controlTransfers++;
            int type = (bmRequestType >>> 5) & 0x03;
            int recipient = bmRequestType & 0x1F;
            boolean dirIn = (bmRequestType & 0x80) != 0;

            if (type == 0) {
                // Standard USB Chapter 9 requests
                if (recipient == 0) {
                    return handleStandardDeviceRequest(dirIn, bRequest, wValue, wLength);
                }
                if (recipient == 1) {
                    return handleStandardInterfaceRequest(dirIn, bRequest, wValue, wIndex, wLength);
                }
                if (recipient == 2) {
                    return handleStandardEndpointRequest(dirIn, bRequest, wValue, wLength);
                }
                return null;
            }
            if (type == 1 && recipient == 1) {
                // USB HID Class Interface requests (0x21 / 0xA1)
                return handleHidClassRequest(dirIn, bRequest, wValue, wLength, outData);
            }
            return null;
        }

        private byte[] handleStandardDeviceRequest(boolean dirIn, int bRequest, int wValue, int wLength) {
            switch (bRequest) {
                case 0x00: // GET_STATUS
                    if (!dirIn) {
                        return null;
                    }
                    return truncate(new byte[] { (byte) (remoteWakeup ? 0x02 : 0x00), 0x00 }, wLength);
                case 0x01: // CLEAR_FEATURE
                    if (dirIn) {
                        return null;
                    }
                    if (wValue == 1) { // DEVICE_REMOTE_WAKEUP
                        remoteWakeup = false;
                        return EMPTY_BYTES;
                    }
                    return null;
                case 0x03: // SET_FEATURE
                    if (dirIn) {
                        return null;
                    }
                    if (wValue == 1) { // DEVICE_REMOTE_WAKEUP
                        remoteWakeup = true;
                        return EMPTY_BYTES;
                    }
                    return null;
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
                    return getDeviceOrStringDescriptor((wValue >>> 8) & 0xFF, wValue & 0xFF, wLength);
                case 0x08: // GET_CONFIGURATION
                    if (!dirIn) {
                        return null;
                    }
                    return truncate(new byte[] { (byte) (configuration & 0xFF) }, wLength);
                case 0x09: // SET_CONFIGURATION
                    if (dirIn) {
                        return null;
                    }
                    int cfg = wValue & 0xFF;
                    if (cfg != 0 && cfg != 1) {
                        return null;
                    }
                    configuration = cfg;
                    return EMPTY_BYTES;
                default:
                    return null;
            }
        }

        private byte[] handleStandardInterfaceRequest(boolean dirIn, int bRequest, int wValue, int wIndex,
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
                case 0x06: // GET_DESCRIPTOR (HID / Report)
                    if (!dirIn) {
                        return null;
                    }
                    int descType = (wValue >>> 8) & 0xFF;
                    if (descType == 0x21) { // HID descriptor (bytes 18..26 of config descriptor)
                        byte[] cfgDesc = tablet ? TABLET_CONFIG_DESC : KBD_CONFIG_DESC;
                        byte[] hidDesc = Arrays.copyOfRange(cfgDesc, 18, 27);
                        return truncate(hidDesc, wLength);
                    }
                    if (descType == 0x22) { // HID Report descriptor
                        return truncate(tablet ? TABLET_REPORT_DESC : KBD_REPORT_DESC, wLength);
                    }
                    return null;
                case 0x0A: // GET_INTERFACE
                    return dirIn ? truncate(new byte[] { 0x00 }, wLength) : null;
                case 0x0B: // SET_INTERFACE
                    return (!dirIn && wValue == 0) ? EMPTY_BYTES : null;
                default:
                    return null;
            }
        }

        private byte[] handleStandardEndpointRequest(boolean dirIn, int bRequest, int wValue, int wLength) {
            switch (bRequest) {
                case 0x00: // GET_STATUS
                    return dirIn ? truncate(new byte[] { 0x00, 0x00 }, wLength) : null;
                case 0x01: // CLEAR_FEATURE (ENDPOINT_HALT = 0)
                case 0x03: // SET_FEATURE
                    return (!dirIn && wValue == 0) ? EMPTY_BYTES : null;
                default:
                    return null;
            }
        }

        private byte[] handleHidClassRequest(boolean dirIn, int bRequest, int wValue, int wLength, byte[] outData) {
            switch (bRequest) {
                case 0x01: // GET_REPORT
                    if (!dirIn) {
                        return null;
                    }
                    return truncate(buildCurrentReport(0), wLength);
                case 0x02: // GET_IDLE
                    if (!dirIn) {
                        return null;
                    }
                    return truncate(new byte[] { (byte) (hidIdle & 0xFF) }, wLength);
                case 0x03: // GET_PROTOCOL
                    if (!dirIn) {
                        return null;
                    }
                    return truncate(new byte[] { (byte) (hidProtocol & 0xFF) }, wLength);
                case 0x09: // SET_REPORT (e.g. Keyboard LEDs)
                    if (dirIn) {
                        return null;
                    }
                    if (!tablet && outData != null && outData.length > 0) {
                        kbdLeds = outData[0] & 0xFF;
                    }
                    return EMPTY_BYTES;
                case 0x0A: // SET_IDLE
                    if (dirIn) {
                        return null;
                    }
                    hidIdle = (wValue >>> 8) & 0xFF;
                    return EMPTY_BYTES;
                case 0x0B: // SET_PROTOCOL
                    if (dirIn) {
                        return null;
                    }
                    hidProtocol = wValue & 0xFF;
                    return EMPTY_BYTES;
                default:
                    return null;
            }
        }

        private byte[] getDeviceOrStringDescriptor(int descType, int descIndex, int wLength) {
            if (descType == 0x01) { // DEVICE
                return truncate(tablet ? TABLET_DEVICE_DESC : KBD_DEVICE_DESC, wLength);
            }
            if (descType == 0x02) { // CONFIGURATION
                return truncate(tablet ? TABLET_CONFIG_DESC : KBD_CONFIG_DESC, wLength);
            }
            if (descType == 0x03) { // STRING
                switch (descIndex) {
                    case 0:
                        return truncate(USB_STRING_LANG, wLength);
                    case 1:
                        return truncate(USB_STRING_MANUFACTURER, wLength);
                    case 2:
                        return truncate(tablet ? USB_STRING_TABLET_PRODUCT : USB_STRING_KBD_PRODUCT, wLength);
                    case 3:
                        return truncate(tablet ? USB_STRING_TABLET_SERIAL : USB_STRING_KBD_SERIAL, wLength);
                    default:
                        // Notably index 0xEE (Microsoft OS descriptor) must STALL cleanly.
                        return null;
                }
            }
            // DEVICE_QUALIFIER (0x06), OTHER_SPEED_CONFIG (0x07), BOS (0x0F): STALL for USB 2.0 FS device.
            return null;
        }

        @Override
        public void save(NBTTagCompound tag) {
            tag.setInteger("addr", usbAddress);
            tag.setInteger("cfg", configuration);
            tag.setInteger("proto", hidProtocol);
            tag.setInteger("idle", hidIdle);
            tag.setInteger("leds", kbdLeds);
            tag.setBoolean("rwu", remoteWakeup);
            tag.setInteger("btns", buttons);
            tag.setInteger("x", absX);
            tag.setInteger("y", absY);
            if (!pendingReports.isEmpty()) {
                NBTTagList pendingList = new NBTTagList();
                int count = 0;
                for (byte[] rep : pendingReports) {
                    if (rep == null || count >= MAX_PENDING_REPORTS) {
                        continue;
                    }
                    NBTTagCompound rt = new NBTTagCompound();
                    rt.setByteArray("r", rep.clone());
                    pendingList.appendTag(rt);
                    count++;
                }
                tag.setTag("pending", pendingList);
            }
        }

        @Override
        public void load(NBTTagCompound tag) {
            usbAddress = tag.getInteger("addr") & 0x7F;
            configuration = tag.getInteger("cfg") & 0xFF;
            hidProtocol = tag.hasKey("proto") ? (tag.getInteger("proto") & 0xFF) : 1;
            hidIdle = tag.getInteger("idle") & 0xFF;
            kbdLeds = tag.getInteger("leds") & 0xFF;
            remoteWakeup = tag.getBoolean("rwu");
            buttons = tag.getInteger("btns") & 0x1F;
            absX = clamp(tag.getInteger("x"), ABS_MIN, ABS_MAX);
            absY = clamp(tag.getInteger("y"), ABS_MIN, ABS_MAX);
            modifierMask = 0;
            Arrays.fill(pressedKeys, 0);
            pressedKeyCount = 0;
            pendingReports.clear();
            if (tag.hasKey("pending")) {
                NBTTagList pendingList = tag.getTagList("pending", 10);
                int expectedLen = tablet ? TABLET_REPORT_SIZE : KBD_REPORT_SIZE;
                int limit = Math.min(pendingList.tagCount(), MAX_PENDING_REPORTS);
                for (int i = 0; i < limit; i++) {
                    NBTTagCompound rt = pendingList.getCompoundTagAt(i);
                    if (rt != null && rt.hasKey("r")) {
                        byte[] rep = rt.getByteArray("r");
                        if (rep != null && rep.length == expectedLen) {
                            pendingReports.addLast(rep.clone());
                        }
                    }
                }
            }
        }
    }

    private static final class PortState {

        final int portId; // 1..MAX_PORTS
        final boolean usb3;
        UsbDevice device;

        boolean enabled;
        int pls;
        int pic;
        int changeBits;
        int wakeBits;
        int pmsc;
        int hlpmc;
        boolean pscEventSent;

        PortState(int portId, boolean usb3, UsbDevice device) {
            this.portId = portId;
            this.usb3 = usb3;
            this.device = device;
            reset(true);
        }

        void reset(boolean clearHostLiveState) {
            enabled = false;
            pic = 0;
            wakeBits = 0;
            pmsc = 0;
            hlpmc = 0;
            pscEventSent = false;
            if (device != null) {
                pls = usb3 ? PLS_U0 : PLS_POLLING;
                changeBits = PORTSC_CSC;
                device.resetUsb(clearHostLiveState);
            } else {
                pls = PLS_RXDETECT;
                changeBits = 0;
            }
        }

        int readPortsc() {
            int v = PORTSC_PP; // HCCPARAMS1.PPC=0 -> Port Power always on
            if (device != null) {
                v |= PORTSC_CCS;
                v |= ((device.getPortSpeed() & 0xF) << PORTSC_SPEED_SHIFT);
            }
            if (enabled) {
                v |= PORTSC_PED;
            }
            v |= (pls & 0xF) << PORTSC_PLS_SHIFT;
            v |= (pic & 0x3) << PORTSC_PIC_SHIFT;
            v |= (changeBits & PORTSC_CHANGE_MASK);
            v |= (wakeBits & PORTSC_WAKE_MASK);
            return v;
        }

        void save(NBTTagCompound tag) {
            tag.setBoolean("en", enabled);
            tag.setInteger("pls", pls);
            tag.setInteger("pic", pic);
            tag.setInteger("chg", changeBits);
            tag.setInteger("wake", wakeBits);
            tag.setInteger("pmsc", pmsc);
            tag.setInteger("hlpmc", hlpmc);
            tag.setBoolean("psc", pscEventSent);
        }

        void load(NBTTagCompound tag) {
            enabled = tag.getBoolean("en");
            pls = tag.getInteger("pls") & 0xF;
            pic = tag.getInteger("pic") & 0x3;
            changeBits = tag.getInteger("chg") & PORTSC_CHANGE_MASK;
            wakeBits = tag.getInteger("wake") & PORTSC_WAKE_MASK;
            pmsc = tag.getInteger("pmsc");
            hlpmc = tag.getInteger("hlpmc");
            pscEventSent = tag.getBoolean("psc");
        }
    }

    private static final class EndpointState {

        int state = EP_DISABLED;
        int epType;
        int maxPacketSize;
        long dequeueAddr;
        boolean cycle;
        long isochNextDueNanos;

        void reset() {
            state = EP_DISABLED;
            epType = 0;
            maxPacketSize = 0;
            dequeueAddr = 0L;
            cycle = false;
            isochNextDueNanos = 0L;
        }
    }

    private static final class SlotState {

        boolean enabled;
        int state = SLOT_DISABLED;
        int portId; // 1..4, or 0
        int usbAddress;
        long outputCtxAddr;
        final EndpointState[] eps = new EndpointState[MAX_DCI + 1];

        SlotState() {
            for (int i = 1; i <= MAX_DCI; i++) {
                eps[i] = new EndpointState();
            }
        }

        void reset() {
            enabled = false;
            state = SLOT_DISABLED;
            portId = 0;
            usbAddress = 0;
            outputCtxAddr = 0L;
            for (int i = 1; i <= MAX_DCI; i++) {
                eps[i].reset();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Controller fields
    // -------------------------------------------------------------------------

    private final RamMemory ram;
    private final Object stateLock = new Object();

    private final HidDeviceState kbdDevice = new HidDeviceState(false);
    private final HidDeviceState tabletDevice = new HidDeviceState(true);
    private final PortState[] ports = new PortState[MAX_PORTS];
    private final SlotState[] slots = new SlotState[MAX_SLOTS + 1];

    // Operational registers
    private int usbcmd;
    private int usbsts;
    private int dnctrl;
    private long cmdRingDequeue;
    private boolean cmdRingCycle;
    private boolean cmdRingRunning;
    private long dcbaap;
    private int configReg;

    // Runtime / Interrupter 0 registers
    private int iman;
    private int imod;
    private int erstsz;
    private long erstba;
    private long erdpAddr;
    private int erdpDesi;
    private boolean erdpEhb;
    private int eventSegIdx;
    private int eventEnqIdx;
    private boolean eventPcs;
    private long eventSegBase;
    private int eventSegSize;
    private boolean eventRingReady;

    // Diagnostics & monotonic timing
    private volatile NanoClock nanoClock = SYSTEM_NANO_CLOCK;
    private long runStartNanos = System.nanoTime();
    private long commandsProcessed;
    private long eventsPosted;
    private long portResets;
    private long irqRaises;
    private int mfindexCounter;
    private long isochOutCompleted;
    private long isochInCompleted;

    public XhciUsbPciDevice(RamMemory ram) {
        super(
            VENDOR_ID,
            DEVICE_ID,
            REVISION_ID,
            CLASS_CODE,
            SUBSYSTEM_VENDOR_ID,
            SUBSYSTEM_ID,
            INTERRUPT_PIN_INTA);
        if (ram == null) {
            throw new IllegalArgumentException("ram must not be null");
        }
        this.ram = ram;
        defineMemoryBar32(BAR_INDEX, BAR_SIZE);
        setConfigByte(PCI_REG_SBRN, 0x30); // USB 3.0
        setConfigByte(PCI_REG_FLADJ, 0x20); // 60000 bit-times
        freezeResetImage();

        ports[0] = new PortState(PORT_KEYBOARD, false, kbdDevice);
        ports[1] = new PortState(PORT_TABLET, false, tabletDevice);
        ports[2] = new PortState(PORT_AUDIO_RESERVED, false, null);
        for (int p = STORAGE_PORT_START; p <= STORAGE_PORT_END; p++) {
            ports[p - 1] = new PortState(p, false, null);
        }
        for (int p = USB3_PORT_OFFSET; p < USB3_PORT_OFFSET + USB3_PORT_COUNT; p++) {
            ports[p - 1] = new PortState(p, true, null);
        }
        for (int i = 1; i <= MAX_SLOTS; i++) {
            slots[i] = new SlotState();
        }
        synchronized (stateLock) {
            resetControllerLocked(true);
        }
    }

    // -------------------------------------------------------------------------
    // Public status & diagnostics API
    // -------------------------------------------------------------------------

    public boolean isRunning() {
        synchronized (stateLock) {
            return (usbcmd & USBCMD_RS) != 0;
        }
    }

    /** Alias of {@link #isRunning()} matching host hot-plug controller checks. */
    public boolean isControllerRunning() {
        return isRunning();
    }

    /**
     * Dynamically hot-attaches a {@link UsbDevice} (e.g. {@link UsbMassStorageDevice} on ports
     * {@code 4..11}, or future UAC 1.0 audio on port {@code 3}), setting {@code PORTSC_CCS | CSC}
     * and optionally posting a Port Status Change Event TRB immediately.
     *
     * <p>
     * Call with {@code emitEventNow = false} from the Minecraft server thread (letting
     * {@link #poll()} on the VM worker thread safely DMA the Event Ring TRB and assert INTx).
     */
    public boolean attachPortDevice(int portId, UsbDevice device, boolean emitEventNow) {
        if (device == null || portId < PORT_AUDIO_RESERVED || portId > MAX_PORTS) {
            return false;
        }
        boolean wantIntx = false;
        synchronized (stateLock) {
            PortState p = ports[portId - 1];
            p.device = device;
            device.resetUsb(false);
            p.enabled = false;
            p.pls = p.usb3 ? PLS_U0 : PLS_POLLING;
            p.changeBits |= PORTSC_CSC;
            p.pscEventSent = false;
            usbsts |= USBSTS_PCD;
            if (emitEventNow && (usbcmd & USBCMD_RS) != 0) {
                emitPortStatusChangeEventLocked(p);
                wantIntx = computeIntxAssertedLocked();
            }
        }
        if (emitEventNow) {
            setIntxAsserted(wantIntx);
        }
        return true;
    }

    /**
     * Dynamically hot-detaches any {@link UsbDevice} on {@code portId} ({@code 3..MAX_PORTS}),
     * clearing {@code PORTSC_CCS}/{@code PED}, transitioning {@code PLS -> RxDetect}, asserting
     * {@code PORTSC_CSC}, and optionally posting a Port Status Change Event TRB immediately.
     *
     * @return the detached device, or {@code null} if the port was already empty
     */
    public UsbDevice detachPortDevice(int portId, boolean emitEventNow) {
        if (portId < PORT_AUDIO_RESERVED || portId > MAX_PORTS) {
            return null;
        }
        UsbDevice prev;
        boolean wantIntx = false;
        synchronized (stateLock) {
            PortState p = ports[portId - 1];
            prev = p.device;
            if (prev == null) {
                return null;
            }
            p.device = null;
            p.enabled = false;
            p.pls = PLS_RXDETECT;
            p.changeBits |= PORTSC_CSC;
            p.pscEventSent = false;
            usbsts |= USBSTS_PCD;
            if (emitEventNow && (usbcmd & USBCMD_RS) != 0) {
                emitPortStatusChangeEventLocked(p);
                wantIntx = computeIntxAssertedLocked();
            }
        }
        if (emitEventNow) {
            setIntxAsserted(wantIntx);
        }
        return prev;
    }

    public UsbDevice getPortDevice(int portId) {
        if (portId < 1 || portId > MAX_PORTS) {
            return null;
        }
        synchronized (stateLock) {
            return ports[portId - 1].device;
        }
    }

    /** Overrides the monotonic nanosecond clock for deterministic unit tests. */
    public void setNanoClockForTest(NanoClock clock) {
        synchronized (stateLock) {
            this.nanoClock = (clock != null) ? clock : SYSTEM_NANO_CLOCK;
            this.runStartNanos = this.nanoClock.nanoTime() - ((long) (mfindexCounter & 0x3FFF) * MICROFRAME_NANOS);
            for (int s = 1; s <= MAX_SLOTS; s++) {
                SlotState sl = slots[s];
                for (int dci = 1; dci <= MAX_DCI; dci++) {
                    sl.eps[dci].isochNextDueNanos = 0L;
                }
            }
        }
    }

    /**
     * Attaches (or replaces) the virtual UAC 1.0 {@link UsbAudioDevice} on Root-Hub Port 3
     * ({@link #PORT_AUDIO}), gating Port 3 presence on Sound Card installation.
     */
    public boolean attachAudioDevice(UsbAudioDevice audioDevice, boolean emitEventNow) {
        if (audioDevice == null) {
            return false;
        }
        synchronized (stateLock) {
            if (ports[PORT_AUDIO - 1].device == audioDevice) {
                return true;
            }
        }
        return attachPortDevice(PORT_AUDIO, audioDevice, emitEventNow);
    }

    /**
     * Detaches the virtual UAC 1.0 {@link UsbAudioDevice} from Root-Hub Port 3 ({@link #PORT_AUDIO}).
     */
    public UsbAudioDevice detachAudioDevice(boolean emitEventNow) {
        UsbDevice prev = detachPortDevice(PORT_AUDIO, emitEventNow);
        return (prev instanceof UsbAudioDevice) ? (UsbAudioDevice) prev : null;
    }

    /** Returns the currently attached {@link UsbAudioDevice} on Port 3, or {@code null}. */
    public UsbAudioDevice getAudioDevice() {
        UsbDevice dev = getPortDevice(PORT_AUDIO);
        return (dev instanceof UsbAudioDevice) ? (UsbAudioDevice) dev : null;
    }

    /** Returns {@code true} when Port 3 has a {@link UsbAudioDevice} enumerated and configured by the guest. */
    public boolean isAudioReady() {
        synchronized (stateLock) {
            UsbDevice dev = ports[PORT_AUDIO - 1].device;
            if (!(dev instanceof UsbAudioDevice)) {
                return false;
            }
            if (((UsbAudioDevice) dev).isConfigured()) {
                return true;
            }
            for (int s = 1; s <= MAX_SLOTS; s++) {
                SlotState sl = slots[s];
                if (sl.enabled && sl.portId == PORT_AUDIO && sl.state == SLOT_CONFIGURED) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Returns {@code true} if any configured slot has a running Isochronous audio endpoint. */
    public boolean hasActiveIsochAudio() {
        synchronized (stateLock) {
            if ((usbcmd & USBCMD_RS) == 0) {
                return false;
            }
            UsbDevice dev = ports[PORT_AUDIO - 1].device;
            if (dev instanceof UsbAudioDevice) {
                UsbAudioDevice audio = (UsbAudioDevice) dev;
                if (audio.getPlaybackAlt() != 0 || audio.getCaptureAlt() != 0) {
                    return true;
                }
            }
            for (int s = 1; s <= MAX_SLOTS; s++) {
                SlotState sl = slots[s];
                if (!sl.enabled || sl.state != SLOT_CONFIGURED) {
                    continue;
                }
                for (int dci = 2; dci <= MAX_DCI; dci++) {
                    EndpointState ep = sl.eps[dci];
                    if (ep.state == EP_RUNNING
                        && (ep.epType == EP_TYPE_ISOCH_OUT || ep.epType == EP_TYPE_ISOCH_IN)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    /** Returns {@code true} if any configured slot has a running Isochronous endpoint with queued TDs. */
    public boolean hasPendingIsochTransfers() {
        synchronized (stateLock) {
            if ((usbcmd & USBCMD_RS) == 0) {
                return false;
            }
            for (int s = 1; s <= MAX_SLOTS; s++) {
                SlotState sl = slots[s];
                if (!sl.enabled || sl.state != SLOT_CONFIGURED) {
                    continue;
                }
                for (int dci = 2; dci <= MAX_DCI; dci++) {
                    EndpointState ep = sl.eps[dci];
                    if (ep.state == EP_RUNNING
                        && (ep.epType == EP_TYPE_ISOCH_OUT || ep.epType == EP_TYPE_ISOCH_IN)
                        && ep.isochNextDueNanos != 0L) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    public long getIsochOutCompleted() {
        synchronized (stateLock) {
            return isochOutCompleted;
        }
    }

    public long getIsochInCompleted() {
        synchronized (stateLock) {
            return isochInCompleted;
        }
    }

    public int findFreeStoragePort() {
        synchronized (stateLock) {
            for (int p = STORAGE_PORT_START; p <= STORAGE_PORT_END; p++) {
                if (ports[p - 1].device == null) {
                    return p;
                }
            }
            return -1;
        }
    }

    public boolean detachAllStorageDevices(boolean emitEventNow) {
        boolean detachedAny = false;
        boolean wantIntx = false;
        synchronized (stateLock) {
            for (int p = STORAGE_PORT_START; p <= STORAGE_PORT_END; p++) {
                PortState ps = ports[p - 1];
                if (ps.device != null) {
                    ps.device = null;
                    ps.enabled = false;
                    ps.pls = PLS_RXDETECT;
                    ps.changeBits |= PORTSC_CSC;
                    ps.pscEventSent = false;
                    usbsts |= USBSTS_PCD;
                    if (emitEventNow && (usbcmd & USBCMD_RS) != 0) {
                        emitPortStatusChangeEventLocked(ps);
                    }
                    detachedAny = true;
                }
            }
            if (emitEventNow) {
                wantIntx = computeIntxAssertedLocked();
            }
        }
        if (emitEventNow && detachedAny) {
            setIntxAsserted(wantIntx);
        }
        return detachedAny;
    }

    /** Returns {@code true} when the guest OS has configured Port 1 (USB HID Keyboard) EP1 IN. */
    public boolean isKeyboardReady() {
        synchronized (stateLock) {
            return findReadySlotForPortLocked(PORT_KEYBOARD) > 0;
        }
    }

    /** Returns {@code true} when the guest OS has configured Port 2 (USB HID Absolute Tablet) EP1 IN. */
    public boolean isTabletReady() {
        synchronized (stateLock) {
            return findReadySlotForPortLocked(PORT_TABLET) > 0;
        }
    }

    public boolean isLinuxKeyPressed(int linuxKeyCode) {
        int hid = linuxKeyToHidUsage(linuxKeyCode);
        if (hid == 0) {
            return false;
        }
        synchronized (stateLock) {
            return kbdDevice.isHidKeyPressed(hid);
        }
    }

    public int getPendingKeyboardReportCount() {
        synchronized (stateLock) {
            return kbdDevice.pendingReports.size();
        }
    }

    public int getPendingTabletReportCount() {
        synchronized (stateLock) {
            return tabletDevice.pendingReports.size();
        }
    }

    public long getCommandsProcessed() {
        synchronized (stateLock) {
            return commandsProcessed;
        }
    }

    public long getEventsPosted() {
        synchronized (stateLock) {
            return eventsPosted;
        }
    }

    public long getPortResets() {
        synchronized (stateLock) {
            return portResets;
        }
    }

    public long getKeyboardCompletedReports() {
        synchronized (stateLock) {
            return kbdDevice.completedReports;
        }
    }

    public long getTabletCompletedReports() {
        synchronized (stateLock) {
            return tabletDevice.completedReports;
        }
    }

    public long getKeyboardControlTransfers() {
        synchronized (stateLock) {
            return kbdDevice.controlTransfers;
        }
    }

    public long getTabletControlTransfers() {
        synchronized (stateLock) {
            return tabletDevice.controlTransfers;
        }
    }

    public int getKeyboardLeds() {
        synchronized (stateLock) {
            return kbdDevice.kbdLeds;
        }
    }

    public int getTabletAbsX() {
        synchronized (stateLock) {
            return tabletDevice.absX;
        }
    }

    public int getTabletAbsY() {
        synchronized (stateLock) {
            return tabletDevice.absY;
        }
    }

    public int getTabletButtons() {
        synchronized (stateLock) {
            return tabletDevice.buttons;
        }
    }

    public long getIrqRaises() {
        synchronized (stateLock) {
            return irqRaises;
        }
    }

    // -------------------------------------------------------------------------
    // Host-side input injection API (safe from Netty/server thread; no RAM DMA!)
    // -------------------------------------------------------------------------

    /**
     * Enqueues a keyboard press/release using a USB HID Usage Page {@code 0x07} code
     * ({@code 0x04..0xE7}). Call {@link #poll()} on the VM thread to deliver to guest RAM.
     */
    public boolean pushHidKey(int hidUsage, boolean pressed) {
        synchronized (stateLock) {
            return kbdDevice.updateKeyboardKey(hidUsage, pressed);
        }
    }

    /** Enqueues a keyboard press/release using a Linux {@code KEY_*} input event code. */
    public boolean pushLinuxKey(int linuxKeyCode, boolean pressed) {
        int hid = linuxKeyToHidUsage(linuxKeyCode);
        if (hid == 0) {
            return false;
        }
        return pushHidKey(hid, pressed);
    }

    /** Enqueues a keyboard press/release using an LWJGL 2 keyboard scan code (no LWJGL imports). */
    public boolean pushLwjglKey(int lwjglKeyCode, boolean pressed) {
        int hid = lwjglKeyToHidUsage(lwjglKeyCode);
        if (hid == 0) {
            return false;
        }
        return pushHidKey(hid, pressed);
    }

    /**
     * Synthesizes a US-QWERTY ASCII character press + release into USB HID Boot Keyboard reports.
     */
    public boolean pushAsciiChar(char ch) {
        int linuxKey = VirtioInputDevice.asciiToLinuxKeyCode(ch);
        if (linuxKey == 0) {
            return false;
        }
        int hid = linuxKeyToHidUsage(linuxKey);
        if (hid == 0) {
            return false;
        }
        boolean shift = VirtioInputDevice.asciiRequiresShift(ch);
        synchronized (stateLock) {
            if (shift) {
                kbdDevice.updateKeyboardKey(0xE1, true); // Left Shift
            }
            kbdDevice.updateKeyboardKey(hid, true);
            kbdDevice.updateKeyboardKey(hid, false);
            if (shift) {
                kbdDevice.updateKeyboardKey(0xE1, false);
            }
            return true;
        }
    }

    /** Releases every currently held keyboard key/modifier, emitting an all-up report if needed. */
    public int releaseAllPressedKeys() {
        synchronized (stateLock) {
            return kbdDevice.releaseAllKeyboardKeys();
        }
    }

    /** Enqueues an absolute tablet move in normalized {@code 0..32767} coordinates. */
    public void pushMouseMove(int normX, int normY) {
        int cx = clamp(normX, ABS_MIN, ABS_MAX);
        int cy = clamp(normY, ABS_MIN, ABS_MAX);
        synchronized (stateLock) {
            tabletDevice.absX = cx;
            tabletDevice.absY = cy;
            tabletDevice.enqueueReport(tabletDevice.buildCurrentReport(0), true);
        }
    }

    /** Converts pixel coordinates {@code (px, py)} within {@code width x height} to {@code 0..32767}. */
    public void pushMouseMovePixel(int px, int py, int screenWidth, int screenHeight) {
        int maxX = Math.max(1, screenWidth - 1);
        int maxY = Math.max(1, screenHeight - 1);
        int clampedPx = clamp(px, 0, maxX);
        int clampedPy = clamp(py, 0, maxY);
        int normX = (int) (((long) clampedPx * ABS_MAX) / maxX);
        int normY = (int) (((long) clampedPy * ABS_MAX) / maxY);
        pushMouseMove(normX, normY);
    }

    /**
     * Enqueues a mouse button state change ({@code button}: {@code 0=left, 1=right, 2=middle,
     * 3=side/back, 4=extra/forward}).
     */
    public void pushMouseButton(int button, boolean pressed) {
        if (button < 0 || button > 4) {
            return;
        }
        int bit = 1 << button;
        synchronized (stateLock) {
            if (pressed) {
                tabletDevice.buttons |= bit;
            } else {
                tabletDevice.buttons &= ~bit;
            }
            tabletDevice.enqueueReport(tabletDevice.buildCurrentReport(0), false);
        }
    }

    /** Releases every currently held tablet mouse button, emitting an all-up report if needed. */
    public int releaseAllMouseButtons() {
        synchronized (stateLock) {
            int held = tabletDevice.buttons & 0x1F;
            if (held == 0) {
                return 0;
            }
            int count = Integer.bitCount(held);
            tabletDevice.buttons = 0;
            tabletDevice.enqueueReport(tabletDevice.buildCurrentReport(0), false);
            return count;
        }
    }

    /** Enqueues a relative vertical scroll wheel report ({@code +1} up, {@code -1} down). */
    public void pushMouseWheel(int delta) {
        if (delta == 0) {
            return;
        }
        synchronized (stateLock) {
            tabletDevice.enqueueReport(tabletDevice.buildCurrentReport(delta), false);
        }
    }

    /**
     * Delivers any queued USB HID keyboard/tablet reports into parked EP1 IN Transfer Rings on the
     * VM execution thread and updates PCI INTx if events were posted.
     *
     * @return {@code true} if at least one HID report was completed to guest RAM
     */
    public boolean poll() {
        boolean deliveredAny = false;
        boolean wantIntx;
        synchronized (stateLock) {
            if ((usbcmd & USBCMD_RS) != 0) {
                // Deliver any deferred Port Status Change Events queued from server-thread hot-plug/unplug.
                for (int i = 0; i < MAX_PORTS; i++) {
                    PortState p = ports[i];
                    if ((p.changeBits & PORTSC_CHANGE_MASK) != 0 && !p.pscEventSent) {
                        emitPortStatusChangeEventLocked(p);
                        deliveredAny = true;
                    }
                }
                if (kbdDevice.hasPendingReport()) {
                    int kbdSlot = findReadySlotForPortLocked(PORT_KEYBOARD);
                    if (kbdSlot > 0 && processInterruptInLocked(kbdSlot, HID_EP1_IN_DCI)) {
                        deliveredAny = true;
                    }
                }
                if (tabletDevice.hasPendingReport()) {
                    int tabSlot = findReadySlotForPortLocked(PORT_TABLET);
                    if (tabSlot > 0 && processInterruptInLocked(tabSlot, HID_EP1_IN_DCI)) {
                        deliveredAny = true;
                    }
                }
                // Pace active Isochronous endpoints (e.g. Port 3 UAC 1.0 Playback OUT & Capture IN) at 1.000 ms/frame.
                long nowNanos = nanoClock.nanoTime();
                for (int s = 1; s <= MAX_SLOTS; s++) {
                    SlotState slot = slots[s];
                    if (!slot.enabled || slot.state != SLOT_CONFIGURED) {
                        continue;
                    }
                    for (int dci = 2; dci <= MAX_DCI; dci++) {
                        EndpointState ep = slot.eps[dci];
                        if (ep.state == EP_RUNNING
                            && (ep.epType == EP_TYPE_ISOCH_OUT || ep.epType == EP_TYPE_ISOCH_IN)) {
                            if (processIsochEndpointLocked(s, dci, nowNanos)) {
                                deliveredAny = true;
                            }
                        }
                    }
                }
            }
            wantIntx = computeIntxAssertedLocked();
        }
        setIntxAsserted(wantIntx);
        return deliveredAny;
    }

    // -------------------------------------------------------------------------
    // PCI lifecycle & BAR0 MMIO dispatch
    // -------------------------------------------------------------------------

    @Override
    public void reset() {
        super.reset();
        synchronized (stateLock) {
            resetControllerLocked(true);
        }
        setIntxAsserted(false);
    }

    private void resetControllerLocked(boolean clearHostLiveState) {
        usbcmd = 0;
        usbsts = USBSTS_HCH | USBSTS_PCD;
        dnctrl = 0;
        cmdRingDequeue = 0L;
        cmdRingCycle = false;
        cmdRingRunning = false;
        dcbaap = 0L;
        configReg = 0;

        iman = 0;
        imod = DEFAULT_IMOD;
        erstsz = 0;
        erstba = 0L;
        erdpAddr = 0L;
        erdpDesi = 0;
        erdpEhb = false;
        eventSegIdx = 0;
        eventEnqIdx = 0;
        eventPcs = true;
        eventSegBase = 0L;
        eventSegSize = 0;
        eventRingReady = false;
        mfindexCounter = 0;
        runStartNanos = nanoClock.nanoTime();

        for (int i = 0; i < MAX_PORTS; i++) {
            ports[i].reset(clearHostLiveState);
        }
        for (int i = 1; i <= MAX_SLOTS; i++) {
            slots[i].reset();
        }
    }

    private boolean computeIntxAssertedLocked() {
        return (usbcmd & USBCMD_INTE) != 0 && (iman & IMAN_IE) != 0 && (iman & IMAN_IP) != 0;
    }

    @Override
    protected long readBar(int bar, long offset, int width) {
        if (bar != BAR_INDEX || offset < 0L || offset + width > BAR_SIZE) {
            return allOnes(width);
        }
        synchronized (stateLock) {
            int off = (int) offset;
            if (width == 8 && (off & 7) == 0) {
                long lo = readDwordLocked(off) & 0xFFFF_FFFFL;
                long hi = readDwordLocked(off + 4) & 0xFFFF_FFFFL;
                return lo | (hi << 32);
            }
            if (width == 4 && (off & 3) == 0) {
                return readDwordLocked(off) & 0xFFFF_FFFFL;
            }
            long result = 0L;
            for (int i = 0; i < width; i++) {
                int addr = off + i;
                int dw = readDwordLocked(addr & ~3);
                int b = (dw >>> ((addr & 3) * 8)) & 0xFF;
                result |= (long) b << (i * 8);
            }
            return result;
        }
    }

    @Override
    protected void writeBar(int bar, long offset, int width, long value) {
        if (bar != BAR_INDEX || offset < 0L || offset + width > BAR_SIZE) {
            return;
        }
        boolean wantIntx;
        synchronized (stateLock) {
            int off = (int) offset;
            if (width == 8 && (off & 7) == 0) {
                writeQwordLocked(off, value);
            } else if (width == 4 && (off & 3) == 0) {
                writeDwordLocked(off, (int) value);
            } else if (width == 2 && (off & 1) == 0) {
                int aligned = off & ~3;
                int shift = (off & 2) * 8;
                int cur = readDwordLocked(aligned);
                int merged = (cur & ~(0xFFFF << shift)) | (((int) value & 0xFFFF) << shift);
                writeDwordLocked(aligned, merged);
            } else if (width == 1) {
                int aligned = off & ~3;
                int shift = (off & 3) * 8;
                int cur = readDwordLocked(aligned);
                int merged = (cur & ~(0xFF << shift)) | (((int) value & 0xFF) << shift);
                writeDwordLocked(aligned, merged);
            }
            wantIntx = computeIntxAssertedLocked();
        }
        setIntxAsserted(wantIntx);
    }

    // -------------------------------------------------------------------------
    // MMIO Register Read / Write
    // -------------------------------------------------------------------------

    private int readDwordLocked(int off) {
        // 1. Capability & Extended Capability Registers (0x0000..0x003F)
        if (off < OP_BASE) {
            switch (off) {
                case CAP_CAPLENGTH_HCIVERSION:
                    return (HCI_VERSION << 16) | CAP_LENGTH;
                case CAP_HCSPARAMS1:
                    return (MAX_PORTS << 24) | (MAX_INTRS << 8) | MAX_SLOTS;
                case CAP_HCSPARAMS2:
                    // IST=0x0, ERST Max=7 (up to 128 segments), Max Scratchpad Bufs=0
                    return 0x0000_0070;
                case CAP_HCSPARAMS3:
                    return 0x0000_0000;
                case CAP_HCCPARAMS1:
                    // AC64=1, CSZ=0 (32-byte contexts), PPC=0, MaxPSASize=0, xECP=0x0008 (0x0020)
                    return ((EXT_CAP_OFFSET >>> 2) << 16) | 0x0001;
                case CAP_DBOFF:
                    return DB_BASE;
                case CAP_RTSOFF:
                    return RT_BASE;
                case CAP_HCCPARAMS2:
                    return 0x0000_0000;
                // Extended Capability #1 at 0x0020: Supported Protocol USB 2.0 (Ports 1..11)
                case EXT_CAP_OFFSET:
                    // CapID=2, Next=4 dwords (+0x10 -> 0x0030), Minor=0x00, Major=0x02
                    return 0x0200_0402;
                case EXT_CAP_OFFSET + 0x04:
                    return 0x2042_5355; // "USB "
                case EXT_CAP_OFFSET + 0x08:
                    // Compatible Port Offset=1, Count=11, ProtocolDefined=0 (LS/FS/HS), PSIC=0
                    return (USB2_PORT_COUNT << 8) | USB2_PORT_OFFSET;
                case EXT_CAP_OFFSET + 0x0C:
                    return 0x0000_0000;
                // Extended Capability #2 at 0x0030: Supported Protocol USB 3.0 (Ports 12..13)
                case EXT_CAP_OFFSET + 0x10:
                    // CapID=2, Next=0 (end), Minor=0x00, Major=0x03
                    return 0x0300_0002;
                case EXT_CAP_OFFSET + 0x14:
                    return 0x2042_5355; // "USB "
                case EXT_CAP_OFFSET + 0x18:
                    // Compatible Port Offset=12, Count=2, ProtocolDefined=0, PSIC=0
                    return (USB3_PORT_COUNT << 8) | USB3_PORT_OFFSET;
                case EXT_CAP_OFFSET + 0x1C:
                    return 0x0000_0000;
                default:
                    return 0;
            }
        }

        // 2. Operational Registers (0x0040..0x04FF)
        if (off < RT_BASE) {
            if (off >= OP_PORTS_BASE && off < OP_PORTS_BASE + MAX_PORTS * PORT_REG_STRIDE) {
                int rel = off - OP_PORTS_BASE;
                int pIdx = rel / PORT_REG_STRIDE;
                int reg = rel % PORT_REG_STRIDE;
                PortState p = ports[pIdx];
                switch (reg) {
                    case 0x00:
                        return p.readPortsc();
                    case 0x04:
                        return p.pmsc;
                    case 0x08:
                        return 0; // PORTLI
                    case 0x0C:
                        return p.hlpmc;
                    default:
                        return 0;
                }
            }
            switch (off) {
                case OP_USBCMD:
                    return usbcmd;
                case OP_USBSTS:
                    return usbsts;
                case OP_PAGESIZE:
                    return 0x0000_0001; // 4 KiB
                case OP_DNCTRL:
                    return dnctrl;
                case OP_CRCR_LO:
                    // Per xHCI 1.0 §5.4.5, CRCP/RCS/CS/CA always read 0; only CRR (bit 3) reads back.
                    return cmdRingRunning ? CRCR_CRR : 0;
                case OP_CRCR_HI:
                    return 0;
                case OP_DCBAAP_LO:
                    return (int) dcbaap;
                case OP_DCBAAP_HI:
                    return (int) (dcbaap >>> 32);
                case OP_CONFIG:
                    return configReg;
                default:
                    return 0;
            }
        }

        // 3. Runtime Registers (0x1000..0x1FFF)
        if (off < DB_BASE) {
            switch (off) {
                case RT_MFINDEX:
                    return computeMfindexLocked();
                case RT_IR0_IMAN:
                    return iman;
                case RT_IR0_IMOD:
                    return imod;
                case RT_IR0_ERSTSZ:
                    return erstsz;
                case RT_IR0_ERSTBA_LO:
                    return (int) erstba;
                case RT_IR0_ERSTBA_HI:
                    return (int) (erstba >>> 32);
                case RT_IR0_ERDP_LO:
                    return ((int) erdpAddr & ~0xF) | (erdpEhb ? ERDP_EHB : 0) | (erdpDesi & 0x7);
                case RT_IR0_ERDP_HI:
                    return (int) (erdpAddr >>> 32);
                default:
                    return 0;
            }
        }

        // 4. Doorbell Registers (0x2000..0x2FFF) always read 0.
        return 0;
    }

    private void writeQwordLocked(int off, long val) {
        switch (off) {
            case OP_CRCR_LO:
                handleCrcrWriteLocked(val, true, true);
                return;
            case OP_DCBAAP_LO:
                dcbaap = val & ~0x3FL;
                return;
            case RT_IR0_ERSTBA_LO:
                erstba = val & ~0x3FL;
                initEventRingLocked();
                return;
            case RT_IR0_ERDP_LO:
                handleErdpWriteLocked(val, true, true);
                return;
            default:
                writeDwordLocked(off, (int) val);
                writeDwordLocked(off + 4, (int) (val >>> 32));
                return;
        }
    }

    private void writeDwordLocked(int off, int val) {
        // Capability registers are read-only.
        if (off < OP_BASE) {
            return;
        }

        // Operational Registers (0x0040..0x0FFF)
        if (off < RT_BASE) {
            if (off >= OP_PORTS_BASE && off < OP_PORTS_BASE + MAX_PORTS * PORT_REG_STRIDE) {
                int rel = off - OP_PORTS_BASE;
                int pIdx = rel / PORT_REG_STRIDE;
                int reg = rel % PORT_REG_STRIDE;
                writePortRegLocked(ports[pIdx], reg, val);
                return;
            }
            switch (off) {
                case OP_USBCMD:
                    writeUsbCmdLocked(val);
                    return;
                case OP_USBSTS:
                    usbsts &= ~(val & USBSTS_RW1C_MASK);
                    return;
                case OP_DNCTRL:
                    dnctrl = val & 0xFFFF;
                    return;
                case OP_CRCR_LO:
                    handleCrcrWriteLocked(val & 0xFFFF_FFFFL, true, false);
                    return;
                case OP_CRCR_HI:
                    handleCrcrWriteLocked((val & 0xFFFF_FFFFL) << 32, false, true);
                    return;
                case OP_DCBAAP_LO:
                    dcbaap = (dcbaap & 0xFFFF_FFFF_0000_0000L) | (val & 0xFFFF_FFC0L);
                    return;
                case OP_DCBAAP_HI:
                    dcbaap = (dcbaap & 0x0000_0000_FFFF_FFC0L) | ((val & 0xFFFF_FFFFL) << 32);
                    return;
                case OP_CONFIG:
                    int maxEn = Math.min(val & 0xFF, MAX_SLOTS);
                    configReg = (val & 0x0000_0300) | maxEn;
                    return;
                default:
                    return;
            }
        }

        // Runtime Registers (0x1000..0x1FFF)
        if (off < DB_BASE) {
            switch (off) {
                case RT_IR0_IMAN:
                    if ((val & IMAN_IP) != 0) {
                        iman &= ~IMAN_IP; // RW1C
                    }
                    if ((val & IMAN_IE) != 0) {
                        iman |= IMAN_IE;
                    } else {
                        iman &= ~IMAN_IE;
                    }
                    return;
                case RT_IR0_IMOD:
                    imod = val;
                    return;
                case RT_IR0_ERSTSZ:
                    erstsz = Math.min(val & 0xFFFF, MAX_ERST_SEGMENTS);
                    if (erstsz == 0) {
                        eventRingReady = false;
                    } else if (erstba != 0L && !eventRingReady) {
                        initEventRingLocked();
                    }
                    return;
                case RT_IR0_ERSTBA_LO:
                    erstba = (erstba & 0xFFFF_FFFF_0000_0000L) | (val & 0xFFFF_FFC0L);
                    initEventRingLocked();
                    return;
                case RT_IR0_ERSTBA_HI:
                    erstba = (erstba & 0x0000_0000_FFFF_FFC0L) | ((val & 0xFFFF_FFFFL) << 32);
                    initEventRingLocked();
                    return;
                case RT_IR0_ERDP_LO:
                    handleErdpWriteLocked(val & 0xFFFF_FFFFL, true, false);
                    return;
                case RT_IR0_ERDP_HI:
                    handleErdpWriteLocked((val & 0xFFFF_FFFFL) << 32, false, true);
                    return;
                default:
                    return;
            }
        }

        // Doorbell Registers (0x2000..0x2FFF)
        int dbIdx = (off - DB_BASE) >>> 2;
        if (dbIdx == 0) {
            processCommandRingLocked();
        } else if (dbIdx >= 1 && dbIdx <= MAX_SLOTS) {
            int dci = val & 0xFF;
            if (dci >= 1 && dci <= MAX_DCI) {
                processEndpointDoorbellLocked(dbIdx, dci);
            }
        }
    }

    private void writeUsbCmdLocked(int val) {
        if ((val & USBCMD_HCRST) != 0) {
            resetControllerLocked(true);
            return;
        }
        boolean wasRunning = (usbcmd & USBCMD_RS) != 0;
        usbcmd = val & USBCMD_STORED_MASK;
        boolean nowRunning = (usbcmd & USBCMD_RS) != 0;
        if (nowRunning) {
            usbsts &= ~USBSTS_HCH;
            if (!wasRunning) {
                runStartNanos = nanoClock.nanoTime() - ((long) (mfindexCounter & 0x3FFF) * MICROFRAME_NANOS);
                // On 0->1 Run transition, notify ports that already have pending Connect Status Change.
                for (int i = 0; i < MAX_PORTS; i++) {
                    PortState p = ports[i];
                    if ((p.changeBits & PORTSC_CHANGE_MASK) != 0 && !p.pscEventSent) {
                        emitPortStatusChangeEventLocked(p);
                    }
                }
            }
        } else {
            if (wasRunning) {
                mfindexCounter = computeMfindexLocked();
            }
            usbsts |= USBSTS_HCH;
            cmdRingRunning = false;
        }
    }

    private int computeMfindexLocked() {
        if ((usbcmd & USBCMD_RS) == 0) {
            return mfindexCounter & 0x3FFF;
        }
        long elapsed = nanoClock.nanoTime() - runStartNanos;
        if (elapsed < 0L) {
            elapsed = 0L;
        }
        int idx = (int) ((elapsed / MICROFRAME_NANOS) & 0x3FFFL);
        mfindexCounter = idx;
        return idx;
    }

    private void handleCrcrWriteLocked(long val, boolean hasLo, boolean hasHi) {
        if (hasLo && ((val & (CRCR_CS | CRCR_CA)) != 0L)) {
            boolean abort = (val & CRCR_CA) != 0L;
            if (cmdRingRunning) {
                cmdRingRunning = false;
                if (abort) {
                    postCommandCompletionLocked(cmdRingDequeue, COMP_COMMAND_ABORTED, 0);
                }
                postCommandCompletionLocked(cmdRingDequeue, COMP_COMMAND_RING_STOPPED, 0);
            }
            return;
        }
        if (cmdRingRunning) {
            // xHCI 1.0 §5.4.5: writes to CRCP/RCS are ignored while CRR == 1.
            return;
        }
        if (hasLo && hasHi) {
            cmdRingDequeue = val & ~0x3FL;
            cmdRingCycle = (val & CRCR_RCS) != 0L;
        } else if (hasLo) {
            cmdRingDequeue = (cmdRingDequeue & 0xFFFF_FFFF_0000_0000L) | (val & 0xFFFF_FFC0L);
            cmdRingCycle = (val & CRCR_RCS) != 0L;
        } else if (hasHi) {
            cmdRingDequeue = (cmdRingDequeue & 0x0000_0000_FFFF_FFC0L) | (val & 0xFFFF_FFFF_0000_0000L);
        }
    }

    private void handleErdpWriteLocked(long val, boolean hasLo, boolean hasHi) {
        boolean clearingEhb = false;
        if (hasLo && hasHi) {
            erdpDesi = (int) (val & 0x7L);
            erdpAddr = val & ~0xFL;
            clearingEhb = (val & ERDP_EHB) != 0L;
        } else if (hasLo) {
            erdpDesi = (int) (val & 0x7L);
            erdpAddr = (erdpAddr & 0xFFFF_FFFF_0000_0000L) | (val & 0xFFFF_FFF0L);
            clearingEhb = (val & ERDP_EHB) != 0L;
        } else if (hasHi) {
            erdpAddr = (erdpAddr & 0x0000_0000_FFFF_FFF0L) | (val & 0xFFFF_FFFF_0000_0000L);
        }
        if (clearingEhb) {
            erdpEhb = false;
            if (eventRingReady && (usbcmd & USBCMD_RS) != 0) {
                long curEnqAddr = eventSegBase + (long) eventEnqIdx * 16L;
                if (erdpAddr != curEnqAddr) {
                    // Unprocessed events remain in the ring: re-assert interrupt per xHCI §4.17.2.
                    iman |= IMAN_IP;
                    usbsts |= USBSTS_EINT;
                    erdpEhb = true;
                }
            }
        }
    }

    private void writePortRegLocked(PortState p, int reg, int val) {
        if (reg == 0x04) {
            p.pmsc = val;
            return;
        }
        if (reg == 0x0C) {
            p.hlpmc = val;
            return;
        }
        if (reg != 0x00) {
            return;
        }

        // 1. RW1C change bits (bits 23:17)
        if ((val & PORTSC_CHANGE_MASK) != 0) {
            p.changeBits &= ~(val & PORTSC_CHANGE_MASK);
            if (p.changeBits == 0) {
                p.pscEventSent = false;
            }
        }

        // 2. R/W indicator & wake control bits
        p.pic = (val & PORTSC_PIC_MASK) >>> PORTSC_PIC_SHIFT;
        p.wakeBits = val & PORTSC_WAKE_MASK;

        // 3. PED is RW1CS: writing 1 disables an enabled port
        if ((val & PORTSC_PED) != 0 && p.enabled) {
            p.enabled = false;
            p.pls = PLS_DISABLED;
        }

        // 4. LWS (Link State Write Strobe)
        if ((val & PORTSC_LWS) != 0) {
            int newPls = (val & PORTSC_PLS_MASK) >>> PORTSC_PLS_SHIFT;
            if (p.device != null) {
                if ((newPls == PLS_U0 || newPls == PLS_RESUME) && p.pls == PLS_U3) {
                    p.pls = PLS_U0;
                    p.changeBits |= PORTSC_PLC;
                    usbsts |= USBSTS_PCD;
                    emitPortStatusChangeEventLocked(p);
                } else if (newPls == PLS_U3 && p.enabled) {
                    p.pls = PLS_U3;
                } else if (newPls == PLS_U0 || newPls == PLS_DISABLED || newPls == PLS_RXDETECT) {
                    p.pls = newPls;
                }
            }
        }

        // 5. PR (Port Reset, RW1S): resets attached device, enables port in U0, sets PRC, emits PSC event
        if ((val & PORTSC_PR) != 0 && p.device != null) {
            p.device.resetUsb(true);
            p.enabled = true;
            p.pls = PLS_U0;
            p.changeBits |= PORTSC_PRC;
            p.pscEventSent = false;
            usbsts |= USBSTS_PCD;
            portResets++;
            emitPortStatusChangeEventLocked(p);
        }
    }

    // -------------------------------------------------------------------------
    // Event Ring (Interrupter 0)
    // -------------------------------------------------------------------------

    private void initEventRingLocked() {
        eventRingReady = false;
        eventSegIdx = 0;
        eventEnqIdx = 0;
        eventPcs = true;
        eventSegBase = 0L;
        eventSegSize = 0;
        if (erstsz <= 0 || erstba == 0L) {
            return;
        }
        if (loadEventSegmentLocked(0)) {
            eventRingReady = true;
        }
    }

    private boolean loadEventSegmentLocked(int segIdx) {
        if (segIdx < 0 || segIdx >= erstsz || erstba == 0L) {
            return false;
        }
        try {
            long entryAddr = erstba + (long) segIdx * 16L;
            long base = ram.read64(entryAddr) & ~0x3FL;
            int size = ram.read16(entryAddr + 8L) & 0xFFFF;
            if (base == 0L || size <= 0) {
                return false;
            }
            eventSegIdx = segIdx;
            eventSegBase = base;
            eventSegSize = size;
            return true;
        } catch (TrapException ignored) {
            return false;
        }
    }

    private void postEventTrbLocked(long param, int status, int controlNoCycle) {
        if (!eventRingReady || eventSegBase == 0L || eventSegSize <= 0) {
            return;
        }
        long trbAddr = eventSegBase + (long) eventEnqIdx * 16L;
        int ctrl = (controlNoCycle & ~TRB_CYCLE) | (eventPcs ? TRB_CYCLE : 0);
        try {
            ram.write64(trbAddr, param);
            ram.write32(trbAddr + 8L, status);
            ram.write32(trbAddr + 12L, ctrl);
        } catch (TrapException ignored) {
            return;
        }
        eventsPosted++;
        eventEnqIdx++;
        if (eventEnqIdx >= eventSegSize) {
            eventEnqIdx = 0;
            int nextSeg = eventSegIdx + 1;
            if (nextSeg >= erstsz) {
                nextSeg = 0;
                eventPcs = !eventPcs;
            }
            if (!loadEventSegmentLocked(nextSeg)) {
                eventRingReady = false;
                return;
            }
        }
        iman |= IMAN_IP;
        usbsts |= USBSTS_EINT;
        erdpEhb = true;
        if (computeIntxAssertedLocked()) {
            irqRaises++;
        }
    }

    private void emitPortStatusChangeEventLocked(PortState p) {
        if ((usbcmd & USBCMD_RS) == 0 || !eventRingReady || p.pscEventSent) {
            return;
        }
        p.pscEventSent = true;
        long param = ((long) (p.portId & 0xFF)) << 24;
        int status = COMP_SUCCESS << 24;
        int ctrl = EVT_PORT_STATUS_CHANGE << 10;
        postEventTrbLocked(param, status, ctrl);
    }

    private void postCommandCompletionLocked(long cmdTrbAddr, int compCode, int slotId) {
        long param = cmdTrbAddr & ~0xFL;
        int status = (compCode & 0xFF) << 24;
        int ctrl = ((slotId & 0xFF) << 24) | (EVT_COMMAND_COMPLETION << 10);
        postEventTrbLocked(param, status, ctrl);
    }

    private void postTransferEventLocked(int slotId, int dci, long pointerOrData, int compCode, int transferLen,
        boolean eventData) {
        int status = ((compCode & 0xFF) << 24) | (transferLen & 0x00FF_FFFF);
        int ctrl = ((slotId & 0xFF) << 24) | ((dci & 0x1F) << 16)
            | (EVT_TRANSFER << 10)
            | (eventData ? TRB_ED : 0);
        postEventTrbLocked(pointerOrData, status, ctrl);
    }

    // -------------------------------------------------------------------------
    // Command Ring Execution (DB[0])
    // -------------------------------------------------------------------------

    private void processCommandRingLocked() {
        if ((usbcmd & USBCMD_RS) == 0 || cmdRingDequeue == 0L) {
            return;
        }
        cmdRingRunning = true;
        int steps = 0;
        while (steps < MAX_RING_STEPS && cmdRingRunning && (usbcmd & USBCMD_RS) != 0) {
            long trbAddr = cmdRingDequeue;
            long param;
            int status;
            int ctrl;
            try {
                param = ram.read64(trbAddr);
                status = ram.read32(trbAddr + 8L);
                ctrl = ram.read32(trbAddr + 12L);
            } catch (TrapException ignored) {
                break;
            }
            boolean trbCycle = (ctrl & TRB_CYCLE) != 0;
            if (trbCycle != cmdRingCycle) {
                break;
            }
            int type = (ctrl >>> 10) & 0x3F;
            if (type == TRB_LINK) {
                long nextAddr = param & ~0xFL;
                if (nextAddr == 0L) {
                    cmdRingRunning = false;
                    break;
                }
                cmdRingDequeue = nextAddr;
                if ((ctrl & TRB_TC) != 0) {
                    cmdRingCycle = !cmdRingCycle;
                }
                steps++;
                continue;
            }
            cmdRingDequeue = trbAddr + 16L;
            executeCommandTrbLocked(trbAddr, type, param, status, ctrl);
            commandsProcessed++;
            steps++;
        }
    }

    private void executeCommandTrbLocked(long trbAddr, int type, long param, int status, int ctrl) {
        int slotId = (ctrl >>> 24) & 0xFF;
        switch (type) {
            case CMD_ENABLE_SLOT:
                cmdEnableSlotLocked(trbAddr);
                break;
            case CMD_DISABLE_SLOT:
                cmdDisableSlotLocked(trbAddr, slotId);
                break;
            case CMD_ADDRESS_DEVICE:
                cmdAddressDeviceLocked(trbAddr, slotId, param & ~0xFL, (ctrl & TRB_BSR) != 0);
                break;
            case CMD_CONFIGURE_ENDPOINT:
                cmdConfigureEndpointLocked(trbAddr, slotId, param & ~0xFL, (ctrl & TRB_DC) != 0);
                break;
            case CMD_EVALUATE_CONTEXT:
                cmdEvaluateContextLocked(trbAddr, slotId, param & ~0xFL);
                break;
            case CMD_RESET_ENDPOINT:
                cmdResetEndpointLocked(trbAddr, slotId, (ctrl >>> 16) & 0x1F);
                break;
            case CMD_STOP_ENDPOINT:
                cmdStopEndpointLocked(trbAddr, slotId, (ctrl >>> 16) & 0x1F);
                break;
            case CMD_SET_TR_DEQUEUE:
                cmdSetTrDequeueLocked(trbAddr, slotId, (ctrl >>> 16) & 0x1F, param);
                break;
            case CMD_RESET_DEVICE:
                cmdResetDeviceLocked(trbAddr, slotId);
                break;
            case CMD_FORCE_HEADER:
            case CMD_NOOP:
                postCommandCompletionLocked(trbAddr, COMP_SUCCESS, 0);
                break;
            default:
                postCommandCompletionLocked(trbAddr, COMP_TRB_ERROR, slotId);
                break;
        }
    }

    private void cmdEnableSlotLocked(long trbAddr) {
        int limit = configReg & 0xFF;
        if (limit <= 0 || limit > MAX_SLOTS) {
            limit = MAX_SLOTS;
        }
        for (int s = 1; s <= limit; s++) {
            if (!slots[s].enabled) {
                slots[s].reset();
                slots[s].enabled = true;
                slots[s].state = SLOT_DISABLED;
                postCommandCompletionLocked(trbAddr, COMP_SUCCESS, s);
                return;
            }
        }
        postCommandCompletionLocked(trbAddr, COMP_NO_SLOTS_ERROR, 0);
    }

    private void cmdDisableSlotLocked(long trbAddr, int slotId) {
        if (!isValidEnabledSlotLocked(slotId)) {
            postCommandCompletionLocked(trbAddr, COMP_SLOT_NOT_ENABLED_ERROR, slotId);
            return;
        }
        SlotState slot = slots[slotId];
        long outCtx = resolveOutputCtxAddrLocked(slotId);
        if (outCtx != 0L) {
            writeSlotStateToOutputLocked(outCtx, SLOT_DISABLED, 0);
            for (int dci = 1; dci <= MAX_DCI; dci++) {
                if (slot.eps[dci].state != EP_DISABLED) {
                    writeEpStateToOutputLocked(outCtx, dci, EP_DISABLED, 0L, false);
                }
            }
        }
        slot.reset();
        postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
    }

    private void cmdAddressDeviceLocked(long trbAddr, int slotId, long inputCtxAddr, boolean bsr) {
        if (!isValidEnabledSlotLocked(slotId)) {
            postCommandCompletionLocked(trbAddr, COMP_SLOT_NOT_ENABLED_ERROR, slotId);
            return;
        }
        long outCtx = resolveOutputCtxAddrLocked(slotId);
        if (inputCtxAddr == 0L || outCtx == 0L) {
            postCommandCompletionLocked(trbAddr, COMP_PARAMETER_ERROR, slotId);
            return;
        }
        try {
            // Read Input Slot Context (+0x20) & Input EP0 Context (+0x40)
            byte[] inSlot = ram.readBytes(inputCtxAddr + 0x20L, 32);
            byte[] inEp0 = ram.readBytes(inputCtxAddr + 0x40L, 32);
            int slotDw1 = getLe32(inSlot, 4);
            int rootPort = (slotDw1 >>> 16) & 0xFF;
            if (rootPort < 1 || rootPort > MAX_PORTS || ports[rootPort - 1].device == null) {
                postCommandCompletionLocked(trbAddr, COMP_USB_TRANSACTION_ERROR, slotId);
                return;
            }
            UsbDevice dev = ports[rootPort - 1].device;
            SlotState slot = slots[slotId];
            slot.portId = rootPort;
            slot.outputCtxAddr = outCtx;

            int newSlotState;
            int usbAddr;
            if (bsr) {
                newSlotState = SLOT_DEFAULT;
                usbAddr = 0;
            } else {
                newSlotState = SLOT_ADDRESSED;
                usbAddr = slotId;
                dev.setUsbAddress(usbAddr);
            }
            slot.state = newSlotState;
            slot.usbAddress = usbAddr;

            // Update Output Slot Context (clear old fields, copy input, set Slot State + USB Device Address)
            int slotDw3 = (getLe32(inSlot, 12) & 0x07FF_FF00) | (newSlotState << 27) | (usbAddr & 0xFF);
            putLe32(inSlot, 12, slotDw3);
            ram.writeBytes(outCtx, inSlot);

            // Configure EP0 (DCI 1) -> RUNNING
            EndpointState ep0 = slot.eps[1];
            int epDw0 = (getLe32(inEp0, 0) & ~0x7) | EP_RUNNING;
            int epDw1 = getLe32(inEp0, 4);
            long trDeq = getLe64(inEp0, 8);
            ep0.state = EP_RUNNING;
            ep0.epType = (epDw1 >>> 3) & 0x7;
            ep0.maxPacketSize = (epDw1 >>> 16) & 0xFFFF;
            ep0.dequeueAddr = trDeq & ~0xFL;
            ep0.cycle = (trDeq & 1L) != 0L;

            putLe32(inEp0, 0, epDw0);
            ram.writeBytes(outCtx + 0x20L, inEp0);
            postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
        } catch (TrapException ignored) {
            postCommandCompletionLocked(trbAddr, COMP_TRB_ERROR, slotId);
        }
    }

    private void cmdConfigureEndpointLocked(long trbAddr, int slotId, long inputCtxAddr, boolean deconfigure) {
        if (!isValidEnabledSlotLocked(slotId)) {
            postCommandCompletionLocked(trbAddr, COMP_SLOT_NOT_ENABLED_ERROR, slotId);
            return;
        }
        SlotState slot = slots[slotId];
        long outCtx = resolveOutputCtxAddrLocked(slotId);
        if (outCtx == 0L) {
            postCommandCompletionLocked(trbAddr, COMP_PARAMETER_ERROR, slotId);
            return;
        }
        try {
            if (deconfigure) {
                for (int dci = 2; dci <= MAX_DCI; dci++) {
                    slot.eps[dci].reset();
                    writeEpStateToOutputLocked(outCtx, dci, EP_DISABLED, 0L, false);
                }
                int slotDw0 = (ram.read32(outCtx) & 0x07FF_FFFF) | (1 << 27);
                ram.write32(outCtx, slotDw0);
                slot.state = SLOT_ADDRESSED;
                writeSlotStateToOutputLocked(outCtx, SLOT_ADDRESSED, slot.usbAddress);
                postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
                return;
            }
            if (inputCtxAddr == 0L) {
                postCommandCompletionLocked(trbAddr, COMP_PARAMETER_ERROR, slotId);
                return;
            }
            int dropFlags = ram.read32(inputCtxAddr);
            int addFlags = ram.read32(inputCtxAddr + 4L);

            for (int dci = 2; dci <= MAX_DCI; dci++) {
                boolean drop = (dropFlags & (1 << dci)) != 0;
                boolean add = (addFlags & (1 << dci)) != 0;
                if (drop && !add) {
                    slot.eps[dci].reset();
                    writeEpStateToOutputLocked(outCtx, dci, EP_DISABLED, 0L, false);
                }
                if (add) {
                    byte[] inEp = ram.readBytes(inputCtxAddr + 0x20L + (long) dci * 0x20L, 32);
                    int epDw0 = (getLe32(inEp, 0) & ~0x7) | EP_RUNNING;
                    int epDw1 = getLe32(inEp, 4);
                    long trDeq = getLe64(inEp, 8);
                    EndpointState ep = slot.eps[dci];
                    ep.state = EP_RUNNING;
                    ep.epType = (epDw1 >>> 3) & 0x7;
                    ep.maxPacketSize = (epDw1 >>> 16) & 0xFFFF;
                    ep.dequeueAddr = trDeq & ~0xFL;
                    ep.cycle = (trDeq & 1L) != 0L;
                    ep.isochNextDueNanos = 0L;
                    putLe32(inEp, 0, epDw0);
                    ram.writeBytes(outCtx + (long) dci * 0x20L, inEp);
                }
            }

            if ((addFlags & 1) != 0) {
                byte[] inSlot = ram.readBytes(inputCtxAddr + 0x20L, 32);
                int slotDw3 = (getLe32(inSlot, 12) & 0x07FF_FF00) | (SLOT_CONFIGURED << 27) | (slot.usbAddress & 0xFF);
                putLe32(inSlot, 12, slotDw3);
                ram.writeBytes(outCtx, inSlot);
            } else {
                writeSlotStateToOutputLocked(outCtx, SLOT_CONFIGURED, slot.usbAddress);
            }
            slot.state = SLOT_CONFIGURED;
            postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
        } catch (TrapException ignored) {
            postCommandCompletionLocked(trbAddr, COMP_TRB_ERROR, slotId);
        }
    }

    private void cmdEvaluateContextLocked(long trbAddr, int slotId, long inputCtxAddr) {
        if (!isValidEnabledSlotLocked(slotId)) {
            postCommandCompletionLocked(trbAddr, COMP_SLOT_NOT_ENABLED_ERROR, slotId);
            return;
        }
        SlotState slot = slots[slotId];
        long outCtx = resolveOutputCtxAddrLocked(slotId);
        if (inputCtxAddr == 0L || outCtx == 0L) {
            postCommandCompletionLocked(trbAddr, COMP_PARAMETER_ERROR, slotId);
            return;
        }
        try {
            int addFlags = ram.read32(inputCtxAddr + 4L);
            if ((addFlags & 1) != 0) {
                // Update Max Exit Latency (dw1[15:0]) & Interrupter Target (dw2[31:22])
                int inDw1 = ram.read32(inputCtxAddr + 0x24L);
                int outDw1 = (ram.read32(outCtx + 4L) & 0xFFFF_0000) | (inDw1 & 0xFFFF);
                ram.write32(outCtx + 4L, outDw1);
                int inDw2 = ram.read32(inputCtxAddr + 0x28L);
                int outDw2 = (ram.read32(outCtx + 8L) & 0x003F_FFFF) | (inDw2 & 0xFFC0_0000);
                ram.write32(outCtx + 8L, outDw2);
            }
            for (int dci = 1; dci <= MAX_DCI; dci++) {
                if ((addFlags & (1 << dci)) == 0) {
                    continue;
                }
                long inEpAddr = inputCtxAddr + 0x20L + (long) dci * 0x20L;
                long outEpAddr = outCtx + (long) dci * 0x20L;
                int inDw1 = ram.read32(inEpAddr + 4L);
                int outDw1 = (ram.read32(outEpAddr + 4L) & 0x0000_FFFF) | (inDw1 & 0xFFFF_0000);
                ram.write32(outEpAddr + 4L, outDw1);
                slot.eps[dci].maxPacketSize = (inDw1 >>> 16) & 0xFFFF;
                int inDw4 = ram.read32(inEpAddr + 16L);
                ram.write32(outEpAddr + 16L, inDw4);
            }
            postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
        } catch (TrapException ignored) {
            postCommandCompletionLocked(trbAddr, COMP_TRB_ERROR, slotId);
        }
    }

    private void cmdResetEndpointLocked(long trbAddr, int slotId, int dci) {
        if (!isValidEnabledSlotLocked(slotId) || dci < 1 || dci > MAX_DCI) {
            postCommandCompletionLocked(trbAddr, COMP_SLOT_NOT_ENABLED_ERROR, slotId);
            return;
        }
        SlotState slot = slots[slotId];
        EndpointState ep = slot.eps[dci];
        if (ep.state == EP_DISABLED) {
            postCommandCompletionLocked(trbAddr, COMP_EP_NOT_ENABLED_ERROR, slotId);
            return;
        }
        ep.state = EP_STOPPED;
        ep.isochNextDueNanos = 0L;
        UsbDevice dev = getDeviceForSlotLocked(slotId);
        if (dev != null) {
            dev.onEndpointReset(dci);
        }
        long outCtx = resolveOutputCtxAddrLocked(slotId);
        if (outCtx != 0L) {
            writeEpStateToOutputLocked(outCtx, dci, EP_STOPPED, ep.dequeueAddr, ep.cycle);
        }
        postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
    }

    private void cmdStopEndpointLocked(long trbAddr, int slotId, int dci) {
        if (!isValidEnabledSlotLocked(slotId) || dci < 1 || dci > MAX_DCI) {
            postCommandCompletionLocked(trbAddr, COMP_SLOT_NOT_ENABLED_ERROR, slotId);
            return;
        }
        SlotState slot = slots[slotId];
        EndpointState ep = slot.eps[dci];
        if (ep.state == EP_DISABLED) {
            postCommandCompletionLocked(trbAddr, COMP_EP_NOT_ENABLED_ERROR, slotId);
            return;
        }
        boolean wasRunning = (ep.state == EP_RUNNING);
        ep.state = EP_STOPPED;
        ep.isochNextDueNanos = 0L;
        if (wasRunning && advancePastLinksLocked(ep)) {
            long stoppedAddr = ep.dequeueAddr;
            try {
                int st = ram.read32(stoppedAddr + 8L);
                int c = ram.read32(stoppedAddr + 12L);
                int t = (c >>> 10) & 0x3F;
                boolean lenInvalid = (t == TRB_NOOP || t == TRB_EVENT_DATA);
                int comp = lenInvalid ? COMP_STOPPED_LENGTH_INVALID : COMP_STOPPED;
                int residual = lenInvalid ? 0 : (st & 0x1FFFF);
                postTransferEventLocked(slotId, dci, stoppedAddr, comp, residual, false);
            } catch (TrapException ignored) {}
        }
        UsbDevice dev = getDeviceForSlotLocked(slotId);
        if (dev != null) {
            dev.onEndpointReset(dci);
        }
        long outCtx = resolveOutputCtxAddrLocked(slotId);
        if (outCtx != 0L) {
            writeEpStateToOutputLocked(outCtx, dci, EP_STOPPED, ep.dequeueAddr, ep.cycle);
        }
        postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
    }

    private void cmdSetTrDequeueLocked(long trbAddr, int slotId, int dci, long param) {
        if (!isValidEnabledSlotLocked(slotId) || dci < 1 || dci > MAX_DCI) {
            postCommandCompletionLocked(trbAddr, COMP_SLOT_NOT_ENABLED_ERROR, slotId);
            return;
        }
        SlotState slot = slots[slotId];
        EndpointState ep = slot.eps[dci];
        if (ep.state == EP_DISABLED) {
            postCommandCompletionLocked(trbAddr, COMP_EP_NOT_ENABLED_ERROR, slotId);
            return;
        }
        ep.dequeueAddr = param & ~0xFL;
        ep.cycle = (param & 1L) != 0L;
        ep.isochNextDueNanos = 0L;
        long outCtx = resolveOutputCtxAddrLocked(slotId);
        if (outCtx != 0L) {
            writeEpStateToOutputLocked(outCtx, dci, ep.state, ep.dequeueAddr, ep.cycle);
        }
        postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
    }

    private void cmdResetDeviceLocked(long trbAddr, int slotId) {
        if (!isValidEnabledSlotLocked(slotId)) {
            postCommandCompletionLocked(trbAddr, COMP_SLOT_NOT_ENABLED_ERROR, slotId);
            return;
        }
        SlotState slot = slots[slotId];
        long outCtx = resolveOutputCtxAddrLocked(slotId);
        for (int dci = 2; dci <= MAX_DCI; dci++) {
            slot.eps[dci].reset();
            if (outCtx != 0L) {
                writeEpStateToOutputLocked(outCtx, dci, EP_DISABLED, 0L, false);
            }
        }
        slot.state = SLOT_DEFAULT;
        slot.usbAddress = 0;
        UsbDevice dev = getDeviceForSlotLocked(slotId);
        if (dev != null) {
            dev.resetUsb(false);
        }
        if (outCtx != 0L) {
            try {
                int slotDw0 = (ram.read32(outCtx) & 0x07FF_FFFF) | (1 << 27);
                ram.write32(outCtx, slotDw0);
            } catch (TrapException ignored) {}
            writeSlotStateToOutputLocked(outCtx, SLOT_DEFAULT, 0);
        }
        postCommandCompletionLocked(trbAddr, COMP_SUCCESS, slotId);
    }

    private boolean isValidEnabledSlotLocked(int slotId) {
        return slotId >= 1 && slotId <= MAX_SLOTS && slots[slotId].enabled;
    }

    private long resolveOutputCtxAddrLocked(int slotId) {
        if (dcbaap != 0L && slotId >= 1 && slotId <= MAX_SLOTS) {
            try {
                long addr = ram.read64(dcbaap + (long) slotId * 8L) & ~0x3FL;
                if (addr != 0L) {
                    slots[slotId].outputCtxAddr = addr;
                    return addr;
                }
            } catch (TrapException ignored) {}
        }
        return (slotId >= 1 && slotId <= MAX_SLOTS) ? slots[slotId].outputCtxAddr : 0L;
    }

    private void writeSlotStateToOutputLocked(long outCtx, int slotState, int usbAddr) {
        try {
            int dw3 = ram.read32(outCtx + 12L);
            dw3 = (dw3 & 0x07FF_FF00) | ((slotState & 0x1F) << 27) | (usbAddr & 0xFF);
            ram.write32(outCtx + 12L, dw3);
        } catch (TrapException ignored) {}
    }

    private void writeEpStateToOutputLocked(long outCtx, int dci, int epState, long deqAddr, boolean dcs) {
        try {
            long epOff = outCtx + (long) dci * 0x20L;
            int dw0 = (ram.read32(epOff) & ~0x7) | (epState & 0x7);
            ram.write32(epOff, dw0);
            ram.write64(epOff + 8L, (deqAddr & ~0xFL) | (dcs ? 1L : 0L));
        } catch (TrapException ignored) {}
    }

    private UsbDevice getDeviceForSlotLocked(int slotId) {
        if (!isValidEnabledSlotLocked(slotId)) {
            return null;
        }
        int portId = slots[slotId].portId;
        if (portId < 1 || portId > MAX_PORTS) {
            return null;
        }
        return ports[portId - 1].device;
    }

    private int findReadySlotForPortLocked(int portId) {
        if ((usbcmd & USBCMD_RS) == 0) {
            return 0;
        }
        for (int s = 1; s <= MAX_SLOTS; s++) {
            SlotState slot = slots[s];
            if (slot.enabled && slot.portId == portId && slot.state == SLOT_CONFIGURED) {
                EndpointState ep = slot.eps[HID_EP1_IN_DCI];
                if (ep.state == EP_RUNNING) {
                    return s;
                }
            }
        }
        return 0;
    }

    // -------------------------------------------------------------------------
    // Transfer Ring Execution (DB[slotId], EP0 Control & EP1 IN Interrupt)
    // -------------------------------------------------------------------------

    private void processEndpointDoorbellLocked(int slotId, int dci) {
        if ((usbcmd & USBCMD_RS) == 0 || !isValidEnabledSlotLocked(slotId)) {
            return;
        }
        SlotState slot = slots[slotId];
        EndpointState ep = slot.eps[dci];
        if (ep.state == EP_DISABLED || ep.state == EP_HALTED || ep.state == EP_ERROR) {
            return;
        }
        if (ep.state == EP_STOPPED) {
            ep.state = EP_RUNNING;
            long outCtx = resolveOutputCtxAddrLocked(slotId);
            if (outCtx != 0L) {
                writeEpStateToOutputLocked(outCtx, dci, EP_RUNNING, ep.dequeueAddr, ep.cycle);
            }
        }
        if (dci == 1 || ep.epType == EP_TYPE_CONTROL) {
            processControlRingLocked(slotId, ep);
        } else if (ep.epType == EP_TYPE_INTR_IN || (ep.epType == 0 && dci == HID_EP1_IN_DCI)) {
            processInterruptInLocked(slotId, dci);
        } else if (ep.epType == EP_TYPE_BULK_OUT) {
            processBulkOutLocked(slotId, dci);
        } else if (ep.epType == EP_TYPE_BULK_IN) {
            processBulkInLocked(slotId, dci);
        } else if (ep.epType == EP_TYPE_ISOCH_OUT || ep.epType == EP_TYPE_ISOCH_IN) {
            processIsochEndpointLocked(slotId, dci, nanoClock.nanoTime());
        }
    }

    /** Follows any Link TRBs at the head of {@code ep}'s ring; returns {@code true} if a non-Link TRB is ready. */
    private boolean advancePastLinksLocked(EndpointState ep) {
        if (ep.dequeueAddr == 0L) {
            return false;
        }
        for (int hops = 0; hops < MAX_LINK_HOPS; hops++) {
            long addr = ep.dequeueAddr;
            long param;
            int ctrl;
            try {
                param = ram.read64(addr);
                ctrl = ram.read32(addr + 12L);
            } catch (TrapException ignored) {
                return false;
            }
            if (((ctrl & TRB_CYCLE) != 0) != ep.cycle) {
                return false;
            }
            int type = (ctrl >>> 10) & 0x3F;
            if (type == TRB_LINK) {
                long nextAddr = param & ~0xFL;
                if (nextAddr == 0L) {
                    ep.dequeueAddr = 0L;
                    return false;
                }
                ep.dequeueAddr = nextAddr;
                if ((ctrl & TRB_TC) != 0) {
                    ep.cycle = !ep.cycle;
                }
                continue;
            }
            return true;
        }
        return false;
    }

    private void processControlRingLocked(int slotId, EndpointState ep) {
        UsbDevice dev = getDeviceForSlotLocked(slotId);
        int steps = 0;
        while (steps < MAX_RING_STEPS && ep.state == EP_RUNNING && advancePastLinksLocked(ep)) {
            steps++;
            long setupAddr = ep.dequeueAddr;
            long setupParam;
            int setupCtrl;
            try {
                setupParam = ram.read64(setupAddr);
                setupCtrl = ram.read32(setupAddr + 12L);
            } catch (TrapException ignored) {
                break;
            }
            int type = (setupCtrl >>> 10) & 0x3F;
            if (type == TRB_NOOP) {
                ep.dequeueAddr = setupAddr + 16L;
                if ((setupCtrl & TRB_IOC) != 0) {
                    postTransferEventLocked(slotId, 1, setupAddr, COMP_SUCCESS, 0, false);
                }
                continue;
            }
            if (type != TRB_SETUP) {
                ep.dequeueAddr = setupAddr + 16L;
                postTransferEventLocked(slotId, 1, setupAddr, COMP_TRB_ERROR, 0, false);
                continue;
            }

            // Decode 8-byte USB Setup packet (IDT=1 embeds packet in setupParam directly).
            byte[] setupPkt = new byte[8];
            if ((setupCtrl & TRB_IDT) != 0) {
                putLe64(setupPkt, 0, setupParam);
            } else {
                try {
                    ram.readBytes(setupParam, setupPkt, 0, 8);
                } catch (TrapException ignored) {
                    ep.dequeueAddr = setupAddr + 16L;
                    postTransferEventLocked(slotId, 1, setupAddr, COMP_TRB_ERROR, 0, false);
                    break;
                }
            }
            int bmRequestType = setupPkt[0] & 0xFF;
            int bRequest = setupPkt[1] & 0xFF;
            int wValue = getLe16(setupPkt, 2);
            int wIndex = getLe16(setupPkt, 4);
            int wLength = getLe16(setupPkt, 6);

            // Advance past Setup Stage TRB
            ep.dequeueAddr = setupAddr + 16L;

            // Optional Data Stage TRB (+ any chained Normal continuation TRBs and optional Event Data TRB)
            long[] dataTrbAddrs = new long[8];
            long[] dataBufAddrs = new long[8];
            int[] dataLens = new int[8];
            int[] dataCtrls = new int[8];
            int dataSegCount = 0;
            int totalDataLen = 0;
            boolean hasData = false;
            boolean dataDirIn = false;
            byte[] outData = null;
            boolean hasDataEventData = false;
            long dataEventParam = 0L;
            int dataEventCtrl = 0;

            if (advancePastLinksLocked(ep)) {
                long nextAddr = ep.dequeueAddr;
                try {
                    long np = ram.read64(nextAddr);
                    int ns = ram.read32(nextAddr + 8L);
                    int nc = ram.read32(nextAddr + 12L);
                    int nt = (nc >>> 10) & 0x3F;
                    if (nt == TRB_DATA) {
                        hasData = true;
                        dataDirIn = ((nc >>> 16) & 1) != 0;
                        dataTrbAddrs[0] = nextAddr;
                        dataBufAddrs[0] = np;
                        dataLens[0] = ns & 0x1FFFF;
                        dataCtrls[0] = nc;
                        dataSegCount = 1;
                        totalDataLen = dataLens[0];
                        ep.dequeueAddr = nextAddr + 16L;

                        boolean chained = (nc & TRB_CHAIN) != 0;
                        int chainSteps = 0;
                        while (chained && chainSteps < MAX_RING_STEPS && advancePastLinksLocked(ep)) {
                            chainSteps++;
                            long cAddr = ep.dequeueAddr;
                            long cp = ram.read64(cAddr);
                            int cs = ram.read32(cAddr + 8L);
                            int cc = ram.read32(cAddr + 12L);
                            int ct = (cc >>> 10) & 0x3F;
                            if (ct == TRB_NORMAL) {
                                if (dataSegCount < dataTrbAddrs.length) {
                                    dataTrbAddrs[dataSegCount] = cAddr;
                                    dataBufAddrs[dataSegCount] = cp;
                                    dataLens[dataSegCount] = cs & 0x1FFFF;
                                    dataCtrls[dataSegCount] = cc;
                                    totalDataLen += dataLens[dataSegCount];
                                    dataSegCount++;
                                }
                                ep.dequeueAddr = cAddr + 16L;
                                chained = (cc & TRB_CHAIN) != 0;
                            } else if (ct == TRB_EVENT_DATA) {
                                hasDataEventData = true;
                                dataEventParam = cp;
                                dataEventCtrl = cc;
                                ep.dequeueAddr = cAddr + 16L;
                                chained = (cc & TRB_CHAIN) != 0;
                            } else {
                                break;
                            }
                        }

                        if (!dataDirIn && totalDataLen > 0) {
                            int cappedOutLen = Math.min(totalDataLen, 65536);
                            outData = new byte[cappedOutLen];
                            int off = 0;
                            for (int i = 0; i < dataSegCount && off < cappedOutLen; i++) {
                                int segLen = Math.min(dataLens[i], cappedOutLen - off);
                                if (segLen <= 0) {
                                    continue;
                                }
                                if ((dataCtrls[i] & TRB_IDT) != 0) {
                                    byte[] imm = new byte[8];
                                    putLe64(imm, 0, dataBufAddrs[i]);
                                    System.arraycopy(imm, 0, outData, off, Math.min(segLen, 8));
                                } else {
                                    ram.readBytes(dataBufAddrs[i], outData, off, segLen);
                                }
                                off += segLen;
                            }
                        }
                    }
                } catch (TrapException ignored) {
                    break;
                }
            }

            // Status Stage TRB (+ optional chained Event Data TRB)
            long statusTrbAddr = 0L;
            int statusCtrl = 0;
            boolean hasStatus = false;
            long eventDataParam = 0L;
            int eventDataCtrl = 0;
            boolean hasEventData = false;

            if (advancePastLinksLocked(ep)) {
                long stAddr = ep.dequeueAddr;
                try {
                    int sc = ram.read32(stAddr + 12L);
                    int stType = (sc >>> 10) & 0x3F;
                    if (stType == TRB_STATUS) {
                        hasStatus = true;
                        statusTrbAddr = stAddr;
                        statusCtrl = sc;
                        ep.dequeueAddr = stAddr + 16L;
                        if ((sc & TRB_CHAIN) != 0 && advancePastLinksLocked(ep)) {
                            long edAddr = ep.dequeueAddr;
                            long edP = ram.read64(edAddr);
                            int edC = ram.read32(edAddr + 12L);
                            if (((edC >>> 10) & 0x3F) == TRB_EVENT_DATA) {
                                hasEventData = true;
                                eventDataParam = edP;
                                eventDataCtrl = edC;
                                ep.dequeueAddr = edAddr + 16L;
                            }
                        }
                    }
                } catch (TrapException ignored) {
                    break;
                }
            }

            // Dispatch USB control request to attached virtual USB device
            if (dev == null) {
                ep.state = EP_HALTED;
                long outCtx = resolveOutputCtxAddrLocked(slotId);
                if (outCtx != 0L) {
                    writeEpStateToOutputLocked(outCtx, 1, EP_HALTED, ep.dequeueAddr, ep.cycle);
                }
                long errTrb = hasData ? dataTrbAddrs[0] : (hasStatus ? statusTrbAddr : setupAddr);
                postTransferEventLocked(
                    slotId,
                    1,
                    errTrb,
                    COMP_USB_TRANSACTION_ERROR,
                    hasData ? totalDataLen : 0,
                    false);
                break;
            }
            byte[] response = dev.handleControlRequest(bmRequestType, bRequest, wValue, wIndex, wLength, outData);

            if (response == null) {
                // Device STALL: transition EP0 to HALTED and report COMP_STALL_ERROR per xHCI §4.10.2.1.
                ep.state = EP_HALTED;
                long outCtx = resolveOutputCtxAddrLocked(slotId);
                if (outCtx != 0L) {
                    writeEpStateToOutputLocked(outCtx, 1, EP_HALTED, ep.dequeueAddr, ep.cycle);
                }
                long errTrb = hasData ? dataTrbAddrs[0] : (hasStatus ? statusTrbAddr : setupAddr);
                postTransferEventLocked(slotId, 1, errTrb, COMP_STALL_ERROR, hasData ? totalDataLen : 0, false);
                break;
            }

            // Emit Setup Stage Transfer Event if guest requested IOC on Setup TRB (e.g. EDK II XhciDxe)
            if ((setupCtrl & TRB_IOC) != 0) {
                postTransferEventLocked(slotId, 1, setupAddr, COMP_SUCCESS, 0, false);
            }

            // DMA response bytes for IN Data Stage (supporting scatter-gather across page boundaries)
            int actualBytes = 0;
            boolean shortPacket = false;
            if (hasData && dataDirIn) {
                int respOff = 0;
                long shortTrbAddr = dataTrbAddrs[dataSegCount - 1];
                int shortTrbResidual = 0;
                int lastCtrl = dataCtrls[dataSegCount - 1];
                boolean firstShortRecorded = false;
                boolean dmaFailed = false;
                for (int i = 0; i < dataSegCount; i++) {
                    int segLen = dataLens[i];
                    int avail = response.length - respOff;
                    int copy = Math.min(segLen, avail);
                    if (copy > 0) {
                        try {
                            ram.writeBytes(dataBufAddrs[i], response, respOff, copy);
                        } catch (TrapException ignored) {
                            postTransferEventLocked(slotId, 1, dataTrbAddrs[i], COMP_TRB_ERROR, segLen, false);
                            dmaFailed = true;
                            break;
                        }
                        respOff += copy;
                        actualBytes += copy;
                    }
                    int segRes = segLen - copy;
                    if (segRes > 0 && !firstShortRecorded) {
                        firstShortRecorded = true;
                        shortPacket = true;
                        shortTrbAddr = dataTrbAddrs[i];
                        shortTrbResidual = segRes;
                        lastCtrl = dataCtrls[i];
                    }
                }
                if (dmaFailed) {
                    break;
                }
                if (shortPacket && (lastCtrl & (TRB_ISP | TRB_IOC)) != 0) {
                    postTransferEventLocked(slotId, 1, shortTrbAddr, COMP_SHORT_PACKET, shortTrbResidual, false);
                } else if (!shortPacket && (lastCtrl & TRB_IOC) != 0) {
                    postTransferEventLocked(slotId, 1, dataTrbAddrs[dataSegCount - 1], COMP_SUCCESS, 0, false);
                }
                if (hasDataEventData && (dataEventCtrl & TRB_IOC) != 0) {
                    int edCode = shortPacket ? COMP_SHORT_PACKET : COMP_SUCCESS;
                    postTransferEventLocked(slotId, 1, dataEventParam, edCode, actualBytes, true);
                }
            } else if (hasData && !dataDirIn) {
                actualBytes = totalDataLen;
                int lastCtrl = dataCtrls[dataSegCount - 1];
                if ((lastCtrl & TRB_IOC) != 0) {
                    postTransferEventLocked(slotId, 1, dataTrbAddrs[dataSegCount - 1], COMP_SUCCESS, 0, false);
                }
                if (hasDataEventData && (dataEventCtrl & TRB_IOC) != 0) {
                    postTransferEventLocked(slotId, 1, dataEventParam, COMP_SUCCESS, actualBytes, true);
                }
            }

            if (hasStatus && (statusCtrl & TRB_IOC) != 0) {
                postTransferEventLocked(slotId, 1, statusTrbAddr, COMP_SUCCESS, 0, false);
            }
            if (hasEventData && (eventDataCtrl & TRB_IOC) != 0) {
                int edCode = shortPacket ? COMP_SHORT_PACKET : COMP_SUCCESS;
                postTransferEventLocked(slotId, 1, eventDataParam, edCode, actualBytes, true);
            }
        }
    }

    /**
     * Completes parked Interrupt IN Transfer TRBs on {@code (slotId, dci)} whenever the attached
     * virtual USB HID device has queued reports. Leaves TRBs parked when no report is pending.
     */
    private boolean processInterruptInLocked(int slotId, int dci) {
        SlotState slot = slots[slotId];
        EndpointState ep = slot.eps[dci];
        UsbDevice dev = getDeviceForSlotLocked(slotId);
        if (dev == null || ep.state != EP_RUNNING) {
            return false;
        }
        boolean deliveredAny = false;
        int steps = 0;
        while (steps < MAX_RING_STEPS && ep.state == EP_RUNNING && advancePastLinksLocked(ep)) {
            long firstAddr = ep.dequeueAddr;
            int firstCtrl;
            try {
                firstCtrl = ram.read32(firstAddr + 12L);
            } catch (TrapException ignored) {
                break;
            }
            int type = (firstCtrl >>> 10) & 0x3F;
            if (type == TRB_NOOP) {
                ep.dequeueAddr = firstAddr + 16L;
                if ((firstCtrl & TRB_IOC) != 0) {
                    postTransferEventLocked(slotId, dci, firstAddr, COMP_SUCCESS, 0, false);
                }
                steps++;
                continue;
            }
            if (type != TRB_NORMAL) {
                ep.dequeueAddr = firstAddr + 16L;
                postTransferEventLocked(slotId, dci, firstAddr, COMP_TRB_ERROR, 0, false);
                steps++;
                continue;
            }

            // No queued Interrupt IN report yet -> leave Normal TRB parked on the ring (NAK/idle)!
            if (!dev.hasPendingInterruptIn(dci)) {
                break;
            }

            byte[] report = dev.pollInterruptIn(dci);
            if (report == null) {
                break;
            }

            // Execute this TD (one or more chained Normal TRBs + optional trailing Event Data TRB)
            int reportOff = 0;
            int totalRequested = 0;
            int totalWritten = 0;
            long eventTrbAddr = firstAddr;
            int eventTrbCtrl = firstCtrl;
            int eventResidual = 0;
            boolean firstShortRecorded = false;
            boolean hasEventData = false;
            long eventDataParam = 0L;
            int eventDataCtrl = 0;
            boolean dmaError = false;

            boolean inTd = true;
            int tdSegs = 0;
            while (inTd && tdSegs < 16 && advancePastLinksLocked(ep)) {
                tdSegs++;
                long trbAddr = ep.dequeueAddr;
                long param;
                int st;
                int ctrl;
                try {
                    param = ram.read64(trbAddr);
                    st = ram.read32(trbAddr + 8L);
                    ctrl = ram.read32(trbAddr + 12L);
                } catch (TrapException ignored) {
                    dmaError = true;
                    break;
                }
                int segType = (ctrl >>> 10) & 0x3F;
                ep.dequeueAddr = trbAddr + 16L;

                if (segType == TRB_EVENT_DATA) {
                    hasEventData = true;
                    eventDataParam = param;
                    eventDataCtrl = ctrl;
                    inTd = (ctrl & TRB_CHAIN) != 0;
                    continue;
                }
                if (segType == TRB_NOOP) {
                    inTd = (ctrl & TRB_CHAIN) != 0;
                    continue;
                }
                if (segType != TRB_NORMAL) {
                    eventTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }

                int reqLen = st & 0x1FFFF;
                totalRequested += reqLen;
                int avail = report.length - reportOff;
                int copy = Math.min(reqLen, avail);
                if (copy > 0) {
                    try {
                        ram.writeBytes(param, report, reportOff, copy);
                    } catch (TrapException ignored) {
                        eventTrbAddr = trbAddr;
                        dmaError = true;
                        break;
                    }
                    reportOff += copy;
                    totalWritten += copy;
                }
                int segRes = reqLen - copy;
                if (!firstShortRecorded) {
                    eventTrbAddr = trbAddr;
                    eventTrbCtrl = ctrl;
                    eventResidual = segRes;
                    if (segRes > 0) {
                        firstShortRecorded = true;
                    }
                }
                inTd = (ctrl & TRB_CHAIN) != 0;
            }

            if (dmaError) {
                postTransferEventLocked(slotId, dci, eventTrbAddr, COMP_TRB_ERROR, totalRequested - totalWritten,
                    false);
                break;
            }

            dev.onInterruptInCompleted(dci);
            deliveredAny = true;
            int totalResidual = totalRequested - totalWritten;
            boolean shortPkt = totalResidual > 0;
            int code = shortPkt ? COMP_SHORT_PACKET : COMP_SUCCESS;
            if ((eventTrbCtrl & TRB_IOC) != 0 || (shortPkt && (eventTrbCtrl & TRB_ISP) != 0)) {
                postTransferEventLocked(slotId, dci, eventTrbAddr, code, eventResidual, false);
            }
            if (hasEventData && (eventDataCtrl & TRB_IOC) != 0) {
                postTransferEventLocked(slotId, dci, eventDataParam, code, totalWritten, true);
            }
            steps++;
        }
        return deliveredAny;
    }

    /**
     * Executes Bulk OUT Transfer Descriptors on {@code (slotId, dci)} (e.g. USB Mass Storage BOT
     * CBWs and write data payloads), supporting multi-TRB scatter/gather and Event Data TRBs.
     */
    private void processBulkOutLocked(int slotId, int dci) {
        SlotState slot = slots[slotId];
        EndpointState ep = slot.eps[dci];
        UsbDevice dev = getDeviceForSlotLocked(slotId);
        int steps = 0;
        while (steps < MAX_RING_STEPS && ep.state == EP_RUNNING && advancePastLinksLocked(ep)) {
            long firstAddr = ep.dequeueAddr;
            int firstCtrl;
            try {
                firstCtrl = ram.read32(firstAddr + 12L);
            } catch (TrapException ignored) {
                break;
            }
            int firstType = (firstCtrl >>> 10) & 0x3F;
            if (firstType == TRB_NOOP) {
                ep.dequeueAddr = firstAddr + 16L;
                if ((firstCtrl & TRB_IOC) != 0) {
                    postTransferEventLocked(slotId, dci, firstAddr, COMP_SUCCESS, 0, false);
                }
                steps++;
                continue;
            }
            if (firstType != TRB_NORMAL) {
                ep.dequeueAddr = firstAddr + 16L;
                postTransferEventLocked(slotId, dci, firstAddr, COMP_TRB_ERROR, 0, false);
                steps++;
                continue;
            }

            long[] segAddrs = new long[MAX_BULK_TD_SEGS];
            long[] segBufs = new long[MAX_BULK_TD_SEGS];
            int[] segLens = new int[MAX_BULK_TD_SEGS];
            int[] segCtrls = new int[MAX_BULK_TD_SEGS];
            int segCount = 0;
            int totalLen = 0;
            boolean hasEventData = false;
            long eventDataParam = 0L;
            int eventDataCtrl = 0;
            boolean dmaError = false;
            long errTrbAddr = firstAddr;

            boolean inTd = true;
            int tdSegs = 0;
            while (inTd && tdSegs < MAX_BULK_TD_SEGS && advancePastLinksLocked(ep)) {
                tdSegs++;
                long trbAddr = ep.dequeueAddr;
                long param;
                int st;
                int ctrl;
                try {
                    param = ram.read64(trbAddr);
                    st = ram.read32(trbAddr + 8L);
                    ctrl = ram.read32(trbAddr + 12L);
                } catch (TrapException ignored) {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                int segType = (ctrl >>> 10) & 0x3F;
                ep.dequeueAddr = trbAddr + 16L;
                if (segType == TRB_EVENT_DATA) {
                    hasEventData = true;
                    eventDataParam = param;
                    eventDataCtrl = ctrl;
                    inTd = (ctrl & TRB_CHAIN) != 0;
                    continue;
                }
                if (segType == TRB_NOOP) {
                    inTd = (ctrl & TRB_CHAIN) != 0;
                    continue;
                }
                if (segType != TRB_NORMAL) {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                int len = st & 0x1FFFF;
                if (segCount < MAX_BULK_TD_SEGS && totalLen + len <= MAX_BULK_TRANSFER_BYTES) {
                    segAddrs[segCount] = trbAddr;
                    segBufs[segCount] = param;
                    segLens[segCount] = len;
                    segCtrls[segCount] = ctrl;
                    totalLen += len;
                    segCount++;
                } else {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                inTd = (ctrl & TRB_CHAIN) != 0;
            }

            if (inTd && !dmaError) {
                // Over-length (> MAX_BULK_TD_SEGS) or truncated chained TD: never execute a partial TD.
                errTrbAddr = (segCount > 0) ? segAddrs[segCount - 1] : firstAddr;
                dmaError = true;
            }

            if (dmaError || segCount == 0) {
                postTransferEventLocked(slotId, dci, errTrbAddr, COMP_TRB_ERROR, totalLen, false);
                break;
            }
            if (dev == null) {
                ep.state = EP_HALTED;
                long outCtx = resolveOutputCtxAddrLocked(slotId);
                if (outCtx != 0L) {
                    writeEpStateToOutputLocked(outCtx, dci, EP_HALTED, ep.dequeueAddr, ep.cycle);
                }
                postTransferEventLocked(slotId, dci, segAddrs[segCount - 1], COMP_USB_TRANSACTION_ERROR, totalLen,
                    false);
                break;
            }

            byte[] outBuf = (totalLen > 0) ? new byte[totalLen] : EMPTY_BYTES;
            int off = 0;
            for (int i = 0; i < segCount; i++) {
                int len = segLens[i];
                if (len <= 0) {
                    continue;
                }
                if ((segCtrls[i] & TRB_IDT) != 0) {
                    byte[] imm = new byte[8];
                    putLe64(imm, 0, segBufs[i]);
                    System.arraycopy(imm, 0, outBuf, off, Math.min(len, 8));
                } else {
                    try {
                        ram.readBytes(segBufs[i], outBuf, off, len);
                    } catch (TrapException ignored) {
                        errTrbAddr = segAddrs[i];
                        dmaError = true;
                        break;
                    }
                }
                off += len;
            }
            if (dmaError) {
                postTransferEventLocked(slotId, dci, errTrbAddr, COMP_TRB_ERROR, totalLen - off, false);
                break;
            }

            boolean ok = dev.handleBulkOut(dci, outBuf, 0, totalLen);
            if (!ok) {
                ep.state = EP_HALTED;
                long outCtx = resolveOutputCtxAddrLocked(slotId);
                if (outCtx != 0L) {
                    writeEpStateToOutputLocked(outCtx, dci, EP_HALTED, ep.dequeueAddr, ep.cycle);
                }
                postTransferEventLocked(slotId, dci, segAddrs[segCount - 1], COMP_STALL_ERROR, totalLen, false);
                break;
            }

            long lastTrbAddr = segAddrs[segCount - 1];
            int lastCtrl = segCtrls[segCount - 1];
            if ((lastCtrl & TRB_IOC) != 0) {
                postTransferEventLocked(slotId, dci, lastTrbAddr, COMP_SUCCESS, 0, false);
            }
            if (hasEventData && (eventDataCtrl & TRB_IOC) != 0) {
                postTransferEventLocked(slotId, dci, eventDataParam, COMP_SUCCESS, totalLen, true);
            }
            // If the host pipelined a parked Bulk IN TD on this slot (e.g. BOT Data-In or CSW),
            // kick it immediately now that Bulk OUT transitioned device phase.
            for (int epDci = 2; epDci <= MAX_DCI; epDci++) {
                EndpointState peer = slot.eps[epDci];
                if (peer.state == EP_RUNNING && peer.epType == EP_TYPE_BULK_IN && dev.isBulkInReady(epDci)) {
                    processBulkInLocked(slotId, epDci);
                }
            }
            steps++;
        }
    }

    /**
     * Executes Bulk IN Transfer Descriptors on {@code (slotId, dci)} (e.g. USB Mass Storage BOT
     * read data payloads and CSWs), supporting multi-TRB scatter/gather, Short Packets, and Event
     * Data TRBs.
     */
    private void processBulkInLocked(int slotId, int dci) {
        SlotState slot = slots[slotId];
        EndpointState ep = slot.eps[dci];
        UsbDevice dev = getDeviceForSlotLocked(slotId);
        int steps = 0;
        while (steps < MAX_RING_STEPS && ep.state == EP_RUNNING && advancePastLinksLocked(ep)) {
            long firstAddr = ep.dequeueAddr;
            int firstCtrl;
            try {
                firstCtrl = ram.read32(firstAddr + 12L);
            } catch (TrapException ignored) {
                break;
            }
            int firstType = (firstCtrl >>> 10) & 0x3F;
            if (firstType == TRB_NOOP) {
                ep.dequeueAddr = firstAddr + 16L;
                if ((firstCtrl & TRB_IOC) != 0) {
                    postTransferEventLocked(slotId, dci, firstAddr, COMP_SUCCESS, 0, false);
                }
                steps++;
                continue;
            }
            if (firstType != TRB_NORMAL) {
                ep.dequeueAddr = firstAddr + 16L;
                postTransferEventLocked(slotId, dci, firstAddr, COMP_TRB_ERROR, 0, false);
                steps++;
                continue;
            }
            if (dev != null && !dev.isBulkInReady(dci)) {
                break;
            }

            long[] segAddrs = new long[MAX_BULK_TD_SEGS];
            long[] segBufs = new long[MAX_BULK_TD_SEGS];
            int[] segLens = new int[MAX_BULK_TD_SEGS];
            int[] segCtrls = new int[MAX_BULK_TD_SEGS];
            int segCount = 0;
            int totalRequested = 0;
            boolean hasEventData = false;
            long eventDataParam = 0L;
            int eventDataCtrl = 0;
            boolean dmaError = false;
            long errTrbAddr = firstAddr;

            boolean inTd = true;
            int tdSegs = 0;
            while (inTd && tdSegs < MAX_BULK_TD_SEGS && advancePastLinksLocked(ep)) {
                tdSegs++;
                long trbAddr = ep.dequeueAddr;
                long param;
                int st;
                int ctrl;
                try {
                    param = ram.read64(trbAddr);
                    st = ram.read32(trbAddr + 8L);
                    ctrl = ram.read32(trbAddr + 12L);
                } catch (TrapException ignored) {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                int segType = (ctrl >>> 10) & 0x3F;
                ep.dequeueAddr = trbAddr + 16L;
                if (segType == TRB_EVENT_DATA) {
                    hasEventData = true;
                    eventDataParam = param;
                    eventDataCtrl = ctrl;
                    inTd = (ctrl & TRB_CHAIN) != 0;
                    continue;
                }
                if (segType == TRB_NOOP) {
                    inTd = (ctrl & TRB_CHAIN) != 0;
                    continue;
                }
                if (segType != TRB_NORMAL) {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                int len = st & 0x1FFFF;
                if (segCount < MAX_BULK_TD_SEGS && totalRequested + len <= MAX_BULK_TRANSFER_BYTES) {
                    segAddrs[segCount] = trbAddr;
                    segBufs[segCount] = param;
                    segLens[segCount] = len;
                    segCtrls[segCount] = ctrl;
                    totalRequested += len;
                    segCount++;
                } else {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                inTd = (ctrl & TRB_CHAIN) != 0;
            }

            if (inTd && !dmaError) {
                // Over-length (> MAX_BULK_TD_SEGS) or truncated chained TD: never execute a partial TD.
                errTrbAddr = (segCount > 0) ? segAddrs[segCount - 1] : firstAddr;
                dmaError = true;
            }

            if (dmaError || segCount == 0) {
                postTransferEventLocked(slotId, dci, errTrbAddr, COMP_TRB_ERROR, totalRequested, false);
                break;
            }
            if (dev == null) {
                ep.state = EP_HALTED;
                long outCtx = resolveOutputCtxAddrLocked(slotId);
                if (outCtx != 0L) {
                    writeEpStateToOutputLocked(outCtx, dci, EP_HALTED, ep.dequeueAddr, ep.cycle);
                }
                postTransferEventLocked(slotId, dci, segAddrs[0], COMP_USB_TRANSACTION_ERROR, totalRequested, false);
                break;
            }

            byte[] payload = dev.handleBulkIn(dci, totalRequested);
            if (payload == null) {
                ep.state = EP_HALTED;
                long outCtx = resolveOutputCtxAddrLocked(slotId);
                if (outCtx != 0L) {
                    writeEpStateToOutputLocked(outCtx, dci, EP_HALTED, ep.dequeueAddr, ep.cycle);
                }
                postTransferEventLocked(slotId, dci, segAddrs[0], COMP_STALL_ERROR, totalRequested, false);
                break;
            }

            int payloadOff = 0;
            int totalWritten = 0;
            long eventTrbAddr = segAddrs[segCount - 1];
            int eventTrbCtrl = segCtrls[segCount - 1];
            int eventResidual = 0;
            boolean firstShortRecorded = false;
            for (int i = 0; i < segCount; i++) {
                int reqLen = segLens[i];
                int avail = payload.length - payloadOff;
                int copy = Math.min(reqLen, avail);
                if (copy > 0) {
                    try {
                        ram.writeBytes(segBufs[i], payload, payloadOff, copy);
                    } catch (TrapException ignored) {
                        errTrbAddr = segAddrs[i];
                        dmaError = true;
                        break;
                    }
                    payloadOff += copy;
                    totalWritten += copy;
                }
                int segRes = reqLen - copy;
                if (!firstShortRecorded) {
                    eventTrbAddr = segAddrs[i];
                    eventTrbCtrl = segCtrls[i];
                    eventResidual = segRes;
                    if (segRes > 0) {
                        firstShortRecorded = true;
                    }
                }
            }
            if (dmaError) {
                postTransferEventLocked(slotId, dci, errTrbAddr, COMP_TRB_ERROR, totalRequested - totalWritten, false);
                break;
            }

            int totalResidual = totalRequested - totalWritten;
            boolean shortPkt = totalResidual > 0;
            int code = shortPkt ? COMP_SHORT_PACKET : COMP_SUCCESS;
            if ((eventTrbCtrl & TRB_IOC) != 0 || (shortPkt && (eventTrbCtrl & TRB_ISP) != 0)) {
                postTransferEventLocked(slotId, dci, eventTrbAddr, code, eventResidual, false);
            } else if (shortPkt && !hasEventData && (segCtrls[segCount - 1] & TRB_IOC) != 0) {
                // Per xHCI §4.10.1.1: if the short TRB had ISP=0 & IOC=0 but a later TRB in the TD
                // has IOC=1 (without Event Data), emit the short-packet completion on the IOC TRB.
                postTransferEventLocked(slotId, dci, segAddrs[segCount - 1], code, segLens[segCount - 1], false);
            }
            if (hasEventData && (eventDataCtrl & TRB_IOC) != 0) {
                postTransferEventLocked(slotId, dci, eventDataParam, code, totalWritten, true);
            }
            steps++;
        }
    }

    /**
     * Executes clock-paced Isochronous Transfer Descriptors ({@link #TRB_ISOCH} + optional chained
     * {@link #TRB_NORMAL} + optional trailing {@link #TRB_EVENT_DATA}) on {@code (slotId, dci)} at
     * real-time 1.000 ms USB frame intervals (max {@link #MAX_ISOCH_BURST_FRAMES} = 8 ms catch-up
     * burst per poll) strictly on the VM execution thread so native guest RAM is never raced.
     */
    private boolean processIsochEndpointLocked(int slotId, int dci, long nowNanos) {
        SlotState slot = slots[slotId];
        EndpointState ep = slot.eps[dci];
        UsbDevice dev = getDeviceForSlotLocked(slotId);
        if (ep.state != EP_RUNNING) {
            return false;
        }
        boolean isIn = (ep.epType == EP_TYPE_ISOCH_IN);
        long maxIdleLag = (long) MAX_ISOCH_CATCHUP_FRAMES * ISOCH_FRAME_NANOS;
        if (!advancePastLinksLocked(ep)) {
            // Keep active 1 ms frame deadline intact across brief sub-ms guest ISR refill gaps;
            // only clear back to 0L after prolonged idle > MAX_ISOCH_CATCHUP_FRAMES (50 ms).
            if (ep.isochNextDueNanos != 0L && (nowNanos - ep.isochNextDueNanos) > maxIdleLag) {
                ep.isochNextDueNanos = 0L;
            }
            return false;
        }
        if (ep.isochNextDueNanos == 0L || (nowNanos - ep.isochNextDueNanos) > maxIdleLag) {
            ep.isochNextDueNanos = nowNanos;
        }

        boolean deliveredAny = false;
        int framesProcessed = 0;
        int noopGuard = 0;
        // Cap isochronous catch-up completion to at most 4 ms per poll so vCPU pauses
        // (e.g. 45s autosave) never burst 50 ms in one shot and trigger guest ALSA XRUNs.
        int burstCap = 4;

        while (ep.state == EP_RUNNING && framesProcessed < burstCap && noopGuard < MAX_RING_STEPS
            && nowNanos >= ep.isochNextDueNanos) {
            if (!advancePastLinksLocked(ep)) {
                if (ep.isochNextDueNanos != 0L && (nowNanos - ep.isochNextDueNanos) > maxIdleLag) {
                    ep.isochNextDueNanos = 0L;
                }
                break;
            }
            long firstAddr = ep.dequeueAddr;
            int firstCtrl;
            try {
                firstCtrl = ram.read32(firstAddr + 12L);
            } catch (TrapException ignored) {
                break;
            }
            int firstType = (firstCtrl >>> 10) & 0x3F;
            if (firstType == TRB_NOOP) {
                ep.dequeueAddr = firstAddr + 16L;
                if ((firstCtrl & TRB_IOC) != 0) {
                    postTransferEventLocked(slotId, dci, firstAddr, COMP_SUCCESS, 0, false);
                }
                noopGuard++;
                continue;
            }
            if (firstType != TRB_ISOCH && firstType != TRB_NORMAL) {
                ep.dequeueAddr = firstAddr + 16L;
                postTransferEventLocked(slotId, dci, firstAddr, COMP_TRB_ERROR, 0, false);
                noopGuard++;
                continue;
            }

            // Honor SIA=0 explicit 11-bit FrameID scheduling (xHCI 1.0 §4.11.2.3), aligning to exact
            // MFINDEX 1 ms frame boundaries instead of drifting up to 0.99 ms past nowNanos.
            if (firstType == TRB_ISOCH && (firstCtrl & TRB_ISOCH_SIA) == 0) {
                int targetFrame = (firstCtrl >>> 20) & 0x7FF;
                long elapsed = nowNanos - runStartNanos;
                if (elapsed < 0L) {
                    elapsed = 0L;
                }
                mfindexCounter = (int) ((elapsed / MICROFRAME_NANOS) & 0x3FFFL);
                long totalFrames = elapsed / ISOCH_FRAME_NANOS;
                int curFrame = (int) (totalFrames & 0x7FFL);
                int delta = ((targetFrame - curFrame + 1024) & 0x7FF) - 1024;
                if (delta > 0 && delta < 512) {
                    ep.isochNextDueNanos = runStartNanos + (totalFrames + (long) delta) * ISOCH_FRAME_NANOS;
                    break;
                }
            }

            // Gather full Isoch TD: TRB_ISOCH + chained TRB_NORMAL + optional TRB_EVENT_DATA.
            long[] segAddrs = new long[MAX_ISOCH_TD_SEGS];
            long[] segBufs = new long[MAX_ISOCH_TD_SEGS];
            int[] segLens = new int[MAX_ISOCH_TD_SEGS];
            int[] segCtrls = new int[MAX_ISOCH_TD_SEGS];
            int segCount = 0;
            int totalLen = 0;
            boolean hasEventData = false;
            long eventDataParam = 0L;
            int eventDataCtrl = 0;
            boolean dmaError = false;
            long errTrbAddr = firstAddr;

            boolean inTd = true;
            int tdSegs = 0;
            while (inTd && tdSegs < MAX_ISOCH_TD_SEGS && advancePastLinksLocked(ep)) {
                tdSegs++;
                long trbAddr = ep.dequeueAddr;
                long param;
                int st;
                int ctrl;
                try {
                    param = ram.read64(trbAddr);
                    st = ram.read32(trbAddr + 8L);
                    ctrl = ram.read32(trbAddr + 12L);
                } catch (TrapException ignored) {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                int segType = (ctrl >>> 10) & 0x3F;
                ep.dequeueAddr = trbAddr + 16L;
                if (segType == TRB_EVENT_DATA) {
                    hasEventData = true;
                    eventDataParam = param;
                    eventDataCtrl = ctrl;
                    inTd = (ctrl & TRB_CHAIN) != 0;
                    continue;
                }
                if (segType == TRB_NOOP) {
                    inTd = (ctrl & TRB_CHAIN) != 0;
                    continue;
                }
                if (segType != TRB_ISOCH && segType != TRB_NORMAL) {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                int len = st & 0x1FFFF;
                if (segCount < MAX_ISOCH_TD_SEGS && totalLen + len <= MAX_ISOCH_TRANSFER_BYTES) {
                    segAddrs[segCount] = trbAddr;
                    segBufs[segCount] = param;
                    segLens[segCount] = len;
                    segCtrls[segCount] = ctrl;
                    totalLen += len;
                    segCount++;
                } else {
                    errTrbAddr = trbAddr;
                    dmaError = true;
                    break;
                }
                inTd = (ctrl & TRB_CHAIN) != 0;
            }

            if (inTd && !dmaError) {
                errTrbAddr = (segCount > 0) ? segAddrs[segCount - 1] : firstAddr;
                dmaError = true;
            }
            if (dmaError || segCount == 0) {
                postTransferEventLocked(slotId, dci, errTrbAddr, COMP_TRB_ERROR, totalLen, false);
                ep.isochNextDueNanos += ISOCH_FRAME_NANOS;
                framesProcessed++;
                deliveredAny = true;
                continue;
            }
            if (dev == null) {
                postTransferEventLocked(slotId, dci, segAddrs[0], COMP_USB_TRANSACTION_ERROR, totalLen, false);
                ep.isochNextDueNanos += ISOCH_FRAME_NANOS;
                framesProcessed++;
                deliveredAny = true;
                continue;
            }

            if (!isIn) {
                // Isochronous OUT (e.g. Playback EP2 OUT, DCI 4)
                byte[] outBuf = (totalLen > 0) ? new byte[totalLen] : EMPTY_BYTES;
                int off = 0;
                for (int i = 0; i < segCount; i++) {
                    int len = segLens[i];
                    if (len <= 0) {
                        continue;
                    }
                    if ((segCtrls[i] & TRB_IDT) != 0) {
                        byte[] imm = new byte[8];
                        putLe64(imm, 0, segBufs[i]);
                        System.arraycopy(imm, 0, outBuf, off, Math.min(len, 8));
                    } else {
                        try {
                            ram.readBytes(segBufs[i], outBuf, off, len);
                        } catch (TrapException ignored) {
                            errTrbAddr = segAddrs[i];
                            dmaError = true;
                            break;
                        }
                    }
                    off += len;
                }
                if (dmaError) {
                    postTransferEventLocked(slotId, dci, errTrbAddr, COMP_TRB_ERROR, totalLen - off, false);
                } else {
                    if (totalLen > 0) {
                        dev.handleIsochOut(dci, outBuf, 0, totalLen);
                    }
                    isochOutCompleted++;
                    long lastAddr = segAddrs[segCount - 1];
                    int lastCtrl = segCtrls[segCount - 1];
                    if ((lastCtrl & TRB_IOC) != 0) {
                        postTransferEventLocked(slotId, dci, lastAddr, COMP_SUCCESS, 0, false);
                    }
                    if (hasEventData && (eventDataCtrl & TRB_IOC) != 0) {
                        postTransferEventLocked(slotId, dci, eventDataParam, COMP_SUCCESS, totalLen, true);
                    }
                }
            } else {
                // Isochronous IN (e.g. Capture EP3 IN, DCI 7)
                byte[] payload = dev.handleIsochIn(dci, totalLen);
                if (payload == null) {
                    payload = EMPTY_BYTES;
                }
                int payloadOff = 0;
                int totalWritten = 0;
                long eventTrbAddr = segAddrs[segCount - 1];
                int eventTrbCtrl = segCtrls[segCount - 1];
                int eventResidual = 0;
                boolean firstShortRecorded = false;
                for (int i = 0; i < segCount; i++) {
                    int reqLen = segLens[i];
                    int avail = payload.length - payloadOff;
                    int copy = Math.min(reqLen, avail);
                    if (copy > 0) {
                        try {
                            ram.writeBytes(segBufs[i], payload, payloadOff, copy);
                        } catch (TrapException ignored) {
                            errTrbAddr = segAddrs[i];
                            dmaError = true;
                            break;
                        }
                        payloadOff += copy;
                        totalWritten += copy;
                    }
                    int segRes = reqLen - copy;
                    if (!firstShortRecorded) {
                        eventTrbAddr = segAddrs[i];
                        eventTrbCtrl = segCtrls[i];
                        eventResidual = segRes;
                        if (segRes > 0) {
                            firstShortRecorded = true;
                        }
                    }
                }
                if (dmaError) {
                    postTransferEventLocked(slotId, dci, errTrbAddr, COMP_TRB_ERROR, totalLen - totalWritten, false);
                } else {
                    isochInCompleted++;
                    int totalResidual = totalLen - totalWritten;
                    boolean shortPkt = totalResidual > 0;
                    int code = shortPkt ? COMP_SHORT_PACKET : COMP_SUCCESS;
                    if ((eventTrbCtrl & TRB_IOC) != 0 || (shortPkt && !hasEventData && (eventTrbCtrl & TRB_ISP) != 0)) {
                        postTransferEventLocked(slotId, dci, eventTrbAddr, code, eventResidual, false);
                    } else if (shortPkt && !hasEventData && (segCtrls[segCount - 1] & TRB_IOC) != 0) {
                        postTransferEventLocked(slotId, dci, segAddrs[segCount - 1], code, segLens[segCount - 1],
                            false);
                    }
                    if (hasEventData && (eventDataCtrl & TRB_IOC) != 0) {
                        postTransferEventLocked(slotId, dci, eventDataParam, code, totalWritten, true);
                    }
                }
            }

            ep.isochNextDueNanos += ISOCH_FRAME_NANOS;
            framesProcessed++;
            deliveredAny = true;
        }

        // Clamp stale lag after long pauses so catch-up bursts never exceed MAX_ISOCH_CATCHUP_FRAMES (50 ms).
        if (ep.isochNextDueNanos != 0L
            && (nowNanos - ep.isochNextDueNanos) > (long) MAX_ISOCH_CATCHUP_FRAMES * ISOCH_FRAME_NANOS) {
            ep.isochNextDueNanos = nowNanos;
        }
        return deliveredAny;
    }

    // -------------------------------------------------------------------------
    // Snapshot Persistence (VmSnapshotStore)
    // -------------------------------------------------------------------------

    @Override
    public void save(NBTTagCompound nbt) {
        savePciConfig(nbt);
        saveState(nbt);
    }

    @Override
    public void load(NBTTagCompound nbt) {
        loadPciConfig(nbt);
        loadState(nbt);
    }

    public void saveState(NBTTagCompound nbt) {
        synchronized (stateLock) {
            nbt.setInteger("xhciCmd", usbcmd);
            nbt.setInteger("xhciSts", usbsts);
            nbt.setInteger("xhciDnctrl", dnctrl);
            nbt.setLong("xhciCmdDeq", cmdRingDequeue);
            nbt.setBoolean("xhciCmdCyc", cmdRingCycle);
            nbt.setBoolean("xhciCmdRun", cmdRingRunning);
            nbt.setLong("xhciDcbaap", dcbaap);
            nbt.setInteger("xhciCfg", configReg);

            nbt.setInteger("xhciIman", iman);
            nbt.setInteger("xhciImod", imod);
            nbt.setInteger("xhciErstsz", erstsz);
            nbt.setLong("xhciErstba", erstba);
            nbt.setLong("xhciErdp", erdpAddr);
            nbt.setInteger("xhciErdpDesi", erdpDesi);
            nbt.setBoolean("xhciErdpEhb", erdpEhb);
            nbt.setInteger("xhciEvSeg", eventSegIdx);
            nbt.setInteger("xhciEvEnq", eventEnqIdx);
            nbt.setBoolean("xhciEvPcs", eventPcs);
            nbt.setLong("xhciEvBase", eventSegBase);
            nbt.setInteger("xhciEvSize", eventSegSize);
            nbt.setBoolean("xhciEvReady", eventRingReady);
            nbt.setInteger("xhciMfidx", computeMfindexLocked() & 0x3FFF);

            NBTTagCompound kbdTag = new NBTTagCompound();
            kbdDevice.save(kbdTag);
            nbt.setTag("xhciKbd", kbdTag);

            NBTTagCompound tabTag = new NBTTagCompound();
            tabletDevice.save(tabTag);
            nbt.setTag("xhciTab", tabTag);

            UsbDevice audioDev = ports[PORT_AUDIO - 1].device;
            if (audioDev instanceof UsbAudioDevice) {
                NBTTagCompound audioTag = new NBTTagCompound();
                audioDev.save(audioTag);
                nbt.setTag("xhciAudio", audioTag);
            }

            NBTTagList portList = new NBTTagList();
            for (int i = 0; i < MAX_PORTS; i++) {
                NBTTagCompound pt = new NBTTagCompound();
                ports[i].save(pt);
                portList.appendTag(pt);
            }
            nbt.setTag("xhciPorts", portList);

            NBTTagList slotList = new NBTTagList();
            for (int s = 1; s <= MAX_SLOTS; s++) {
                SlotState sl = slots[s];
                if (!sl.enabled) {
                    continue;
                }
                NBTTagCompound st = new NBTTagCompound();
                st.setInteger("id", s);
                st.setInteger("state", sl.state);
                st.setInteger("port", sl.portId);
                st.setInteger("addr", sl.usbAddress);
                st.setLong("outCtx", sl.outputCtxAddr);
                NBTTagList epList = new NBTTagList();
                for (int dci = 1; dci <= MAX_DCI; dci++) {
                    EndpointState ep = sl.eps[dci];
                    if (ep.state == EP_DISABLED) {
                        continue;
                    }
                    NBTTagCompound et = new NBTTagCompound();
                    et.setInteger("dci", dci);
                    et.setInteger("state", ep.state);
                    et.setInteger("type", ep.epType);
                    et.setInteger("mps", ep.maxPacketSize);
                    et.setLong("deq", ep.dequeueAddr);
                    et.setBoolean("cyc", ep.cycle);
                    epList.appendTag(et);
                }
                st.setTag("eps", epList);
                slotList.appendTag(st);
            }
            nbt.setTag("xhciSlots", slotList);
        }
    }

    public void loadState(NBTTagCompound nbt) {
        boolean wantIntx;
        synchronized (stateLock) {
            resetControllerLocked(true);
            if (nbt != null) {
                usbcmd = nbt.getInteger("xhciCmd") & USBCMD_STORED_MASK;
                usbsts = nbt.hasKey("xhciSts") ? nbt.getInteger("xhciSts") : USBSTS_HCH;
                dnctrl = nbt.getInteger("xhciDnctrl") & 0xFFFF;
                cmdRingDequeue = nbt.getLong("xhciCmdDeq") & ~0x3FL;
                cmdRingCycle = nbt.getBoolean("xhciCmdCyc");
                cmdRingRunning = nbt.getBoolean("xhciCmdRun");
                dcbaap = nbt.getLong("xhciDcbaap") & ~0x3FL;
                configReg = Math.min(nbt.getInteger("xhciCfg") & 0xFF, MAX_SLOTS);

                iman = nbt.getInteger("xhciIman") & (IMAN_IP | IMAN_IE);
                imod = nbt.hasKey("xhciImod") ? nbt.getInteger("xhciImod") : DEFAULT_IMOD;
                erstsz = Math.min(nbt.getInteger("xhciErstsz") & 0xFFFF, MAX_ERST_SEGMENTS);
                erstba = nbt.getLong("xhciErstba") & ~0x3FL;
                erdpAddr = nbt.getLong("xhciErdp") & ~0xFL;
                erdpDesi = nbt.getInteger("xhciErdpDesi") & 0x7;
                erdpEhb = nbt.getBoolean("xhciErdpEhb");
                eventSegBase = nbt.getLong("xhciEvBase") & ~0x3FL;
                eventSegSize = clamp(nbt.getInteger("xhciEvSize"), 0, 0xFFFF);
                eventSegIdx = (erstsz > 0) ? clamp(nbt.getInteger("xhciEvSeg"), 0, erstsz - 1) : 0;
                eventEnqIdx = (eventSegSize > 0) ? clamp(nbt.getInteger("xhciEvEnq"), 0, eventSegSize - 1) : 0;
                eventPcs = !nbt.hasKey("xhciEvPcs") || nbt.getBoolean("xhciEvPcs");
                eventRingReady = nbt.getBoolean("xhciEvReady") && erstsz > 0 && erstba != 0L && eventSegBase != 0L
                    && eventSegSize > 0;
                mfindexCounter = nbt.getInteger("xhciMfidx") & 0x3FFF;
                runStartNanos = nanoClock.nanoTime() - ((long) mfindexCounter * MICROFRAME_NANOS);

                if (nbt.hasKey("xhciKbd")) {
                    kbdDevice.load(nbt.getCompoundTag("xhciKbd"));
                }
                if (nbt.hasKey("xhciTab")) {
                    tabletDevice.load(nbt.getCompoundTag("xhciTab"));
                }
                if (nbt.hasKey("xhciAudio") && ports[PORT_AUDIO - 1].device instanceof UsbAudioDevice) {
                    ports[PORT_AUDIO - 1].device.load(nbt.getCompoundTag("xhciAudio"));
                }
                if (nbt.hasKey("xhciPorts")) {
                    NBTTagList portList = nbt.getTagList("xhciPorts", 10);
                    int n = Math.min(portList.tagCount(), MAX_PORTS);
                    for (int i = 0; i < n; i++) {
                        ports[i].load(portList.getCompoundTagAt(i));
                        if (ports[i].device == null) {
                            ports[i].reset(false);
                        }
                    }
                }
                if (nbt.hasKey("xhciSlots")) {
                    NBTTagList slotList = nbt.getTagList("xhciSlots", 10);
                    for (int i = 0; i < slotList.tagCount(); i++) {
                        NBTTagCompound st = slotList.getCompoundTagAt(i);
                        int id = st.getInteger("id");
                        if (id < 1 || id > MAX_SLOTS) {
                            continue;
                        }
                        SlotState sl = slots[id];
                        sl.enabled = true;
                        sl.state = st.getInteger("state") & 0x1F;
                        sl.portId = clamp(st.getInteger("port"), 0, MAX_PORTS);
                        sl.usbAddress = st.getInteger("addr") & 0x7F;
                        sl.outputCtxAddr = st.getLong("outCtx") & ~0x3FL;
                        if (st.hasKey("eps")) {
                            NBTTagList epList = st.getTagList("eps", 10);
                            for (int j = 0; j < epList.tagCount(); j++) {
                                NBTTagCompound et = epList.getCompoundTagAt(j);
                                int dci = et.getInteger("dci");
                                if (dci < 1 || dci > MAX_DCI) {
                                    continue;
                                }
                                EndpointState ep = sl.eps[dci];
                                ep.state = et.getInteger("state") & 0x7;
                                ep.epType = et.getInteger("type") & 0x7;
                                ep.maxPacketSize = et.getInteger("mps") & 0xFFFF;
                                ep.dequeueAddr = et.getLong("deq") & ~0xFL;
                                ep.cycle = et.getBoolean("cyc");
                            }
                        }
                    }
                }
            }
            wantIntx = computeIntxAssertedLocked();
        }
        setIntxAsserted(wantIntx);
    }

    // -------------------------------------------------------------------------
    // Linux evdev / LWJGL -> USB HID Usage ID (Page 0x07) translation
    // -------------------------------------------------------------------------

    /**
     * Converts a Linux {@code KEY_*} code ({@code input-event-codes.h}) to a USB HID Usage Page
     * {@code 0x07} Usage ID ({@code 0x04..0xE7}), or {@code 0} if unmapped.
     */
    public static int linuxKeyToHidUsage(int linuxKeyCode) {
        if (linuxKeyCode <= 0 || linuxKeyCode >= LINUX_TO_HID_USAGE.length) {
            return 0;
        }
        return LINUX_TO_HID_USAGE[linuxKeyCode];
    }

    /**
     * Converts an LWJGL 2 keyboard scan code to a USB HID Usage Page {@code 0x07} Usage ID
     * ({@code 0x04..0xE7}), or {@code 0} if unmapped. Zero LWJGL class imports.
     */
    public static int lwjglKeyToHidUsage(int lwjglKeyCode) {
        return linuxKeyToHidUsage(VirtioInputDevice.lwjglToLinuxKey(lwjglKeyCode));
    }

    private static int[] buildLinuxToHidUsageTable() {
        int[] map = new int[256];
        map[1] = 0x29; // KEY_ESC
        // Number row 1..9, 0
        for (int i = 0; i < 9; i++) {
            map[2 + i] = 0x1E + i;
        }
        map[11] = 0x27; // KEY_0
        map[12] = 0x2D; // KEY_MINUS
        map[13] = 0x2E; // KEY_EQUAL
        map[14] = 0x2A; // KEY_BACKSPACE
        map[15] = 0x2B; // KEY_TAB

        // QWERTY row 1
        map[16] = 0x14; // Q
        map[17] = 0x1A; // W
        map[18] = 0x08; // E
        map[19] = 0x15; // R
        map[20] = 0x17; // T
        map[21] = 0x1C; // Y
        map[22] = 0x18; // U
        map[23] = 0x0C; // I
        map[24] = 0x12; // O
        map[25] = 0x13; // P
        map[26] = 0x2F; // KEY_LEFTBRACE
        map[27] = 0x30; // KEY_RIGHTBRACE
        map[28] = 0x28; // KEY_ENTER
        map[29] = 0xE0; // KEY_LEFTCTRL

        // QWERTY row 2
        map[30] = 0x04; // A
        map[31] = 0x16; // S
        map[32] = 0x07; // D
        map[33] = 0x09; // F
        map[34] = 0x0A; // G
        map[35] = 0x0B; // H
        map[36] = 0x0D; // J
        map[37] = 0x0E; // K
        map[38] = 0x0F; // L
        map[39] = 0x33; // KEY_SEMICOLON
        map[40] = 0x34; // KEY_APOSTROPHE
        map[41] = 0x35; // KEY_GRAVE
        map[42] = 0xE1; // KEY_LEFTSHIFT
        map[43] = 0x31; // KEY_BACKSLASH

        // QWERTY row 3
        map[44] = 0x1D; // Z
        map[45] = 0x1B; // X
        map[46] = 0x06; // C
        map[47] = 0x19; // V
        map[48] = 0x05; // B
        map[49] = 0x11; // N
        map[50] = 0x10; // M
        map[51] = 0x36; // KEY_COMMA
        map[52] = 0x37; // KEY_DOT
        map[53] = 0x38; // KEY_SLASH
        map[54] = 0xE5; // KEY_RIGHTSHIFT
        map[55] = 0x55; // KEY_KPASTERISK
        map[56] = 0xE2; // KEY_LEFTALT
        map[57] = 0x2C; // KEY_SPACE
        map[58] = 0x39; // KEY_CAPSLOCK

        // F1..F10
        for (int i = 0; i < 10; i++) {
            map[59 + i] = 0x3A + i;
        }
        map[69] = 0x53; // KEY_NUMLOCK
        map[70] = 0x47; // KEY_SCROLLLOCK

        // Keypad
        map[71] = 0x5F; // KEY_KP7
        map[72] = 0x60; // KEY_KP8
        map[73] = 0x61; // KEY_KP9
        map[74] = 0x56; // KEY_KPMINUS
        map[75] = 0x5C; // KEY_KP4
        map[76] = 0x5D; // KEY_KP5
        map[77] = 0x5E; // KEY_KP6
        map[78] = 0x57; // KEY_KPPLUS
        map[79] = 0x59; // KEY_KP1
        map[80] = 0x5A; // KEY_KP2
        map[81] = 0x5B; // KEY_KP3
        map[82] = 0x62; // KEY_KP0
        map[83] = 0x63; // KEY_KPDOT
        map[86] = 0x64; // KEY_102ND
        map[87] = 0x44; // KEY_F11
        map[88] = 0x45; // KEY_F12

        // Extended keys
        map[96] = 0x58; // KEY_KPENTER
        map[97] = 0xE4; // KEY_RIGHTCTRL
        map[98] = 0x54; // KEY_KPSLASH
        map[99] = 0x46; // KEY_SYSRQ (PrintScreen)
        map[100] = 0xE6; // KEY_RIGHTALT
        map[102] = 0x4A; // KEY_HOME
        map[103] = 0x52; // KEY_UP
        map[104] = 0x4B; // KEY_PAGEUP
        map[105] = 0x50; // KEY_LEFT
        map[106] = 0x4F; // KEY_RIGHT
        map[107] = 0x4D; // KEY_END
        map[108] = 0x51; // KEY_DOWN
        map[109] = 0x4E; // KEY_PAGEDOWN
        map[110] = 0x49; // KEY_INSERT
        map[111] = 0x4C; // KEY_DELETE
        map[117] = 0x67; // KEY_KPEQUAL
        map[119] = 0x48; // KEY_PAUSE
        map[121] = 0x85; // KEY_KPCOMMA
        map[125] = 0xE3; // KEY_LEFTMETA (Left Win)
        map[126] = 0xE7; // KEY_RIGHTMETA (Right Win)
        map[127] = 0x65; // KEY_COMPOSE (Application/Menu)
        map[183] = 0x68; // KEY_F13
        map[184] = 0x69; // KEY_F14
        map[185] = 0x6A; // KEY_F15
        map[186] = 0x6B; // KEY_F16
        map[187] = 0x6C; // KEY_F17
        map[188] = 0x6D; // KEY_F18
        map[189] = 0x6E; // KEY_F19
        return map;
    }

    // -------------------------------------------------------------------------
    // Descriptor builders & binary helpers
    // -------------------------------------------------------------------------

    private static byte[] buildDeviceDescriptor(int vid, int pid) {
        return new byte[] {
            18, // bLength
            0x01, // bDescriptorType = DEVICE
            0x00, 0x02, // bcdUSB = 2.00
            0x00, // bDeviceClass (interface)
            0x00, // bDeviceSubClass
            0x00, // bDeviceProtocol
            64, // bMaxPacketSize0 (64 bytes, valid FS)
            (byte) (vid & 0xFF), (byte) ((vid >>> 8) & 0xFF),
            (byte) (pid & 0xFF), (byte) ((pid >>> 8) & 0xFF),
            0x00, 0x01, // bcdDevice = 1.00
            1, // iManufacturer
            2, // iProduct
            3, // iSerialNumber
            1 // bNumConfigurations
        };
    }

    private static byte[] buildConfigDescriptor(int ifaceSubClass, int ifaceProtocol, int reportDescLen,
        int epMaxPacket) {
        int totalLen = 9 + 9 + 9 + 7; // 34 bytes
        return new byte[] {
            // Configuration Descriptor (9 bytes)
            9, 0x02,
            (byte) (totalLen & 0xFF), (byte) ((totalLen >>> 8) & 0xFF),
            1, // bNumInterfaces
            1, // bConfigurationValue
            0, // iConfiguration
            (byte) 0xA0, // bmAttributes (Bus Powered + Remote Wakeup)
            50, // bMaxPower (100 mA)
            // Interface Descriptor (9 bytes)
            9, 0x04,
            0, // bInterfaceNumber
            0, // bAlternateSetting
            1, // bNumEndpoints
            0x03, // bInterfaceClass = HID
            (byte) ifaceSubClass,
            (byte) ifaceProtocol,
            0, // iInterface
            // HID Descriptor (9 bytes, at offset 18..26)
            9, 0x21,
            0x11, 0x01, // bcdHID = 1.11
            0x00, // bCountryCode
            1, // bNumDescriptors
            0x22, // bDescriptorType = Report
            (byte) (reportDescLen & 0xFF), (byte) ((reportDescLen >>> 8) & 0xFF),
            // Endpoint Descriptor (7 bytes, EP1 IN Interrupt)
            7, 0x05,
            (byte) 0x81, // bEndpointAddress = EP1 IN (DCI 3)
            0x03, // bmAttributes = Interrupt
            (byte) (epMaxPacket & 0xFF), (byte) ((epMaxPacket >>> 8) & 0xFF),
            10 // bInterval = 10 ms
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

    private static byte[] truncate(byte[] src, int maxLen) {
        if (maxLen <= 0) {
            return EMPTY_BYTES;
        }
        if (src.length <= maxLen) {
            return src;
        }
        return Arrays.copyOf(src, maxLen);
    }

    private static long getLe64(byte[] b, int off) {
        long lo = getLe32(b, off) & 0xFFFF_FFFFL;
        long hi = getLe32(b, off + 4) & 0xFFFF_FFFFL;
        return lo | (hi << 32);
    }

    private static void putLe64(byte[] b, int off, long v) {
        putLe32(b, off, (int) v);
        putLe32(b, off + 4, (int) (v >>> 32));
    }

    private static int clamp(int val, int min, int max) {
        if (val < min) {
            return min;
        }
        if (val > max) {
            return max;
        }
        return val;
    }
}
