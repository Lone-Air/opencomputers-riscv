package com.ocriscv.firmware;

import java.util.Arrays;

/**
 * Standard UEFI 2.10 constants, status codes, memory types, GUIDs, and 64-bit (RV64 LP64D) structure
 * offsets used by {@link UefiFirmware}.
 */
public final class UefiConstants {

    private UefiConstants() {}

    public static final long PAGE_SIZE = 4096L;
    public static final int UEFI_REVISION = 0x0002_0064; // UEFI 2.10

    // Table signatures
    public static final long EFI_SYSTEM_TABLE_SIGNATURE = 0x5453_5953_2049_4249L; // "IBI SYST"
    public static final long EFI_BOOT_SERVICES_SIGNATURE = 0x5652_4553_544F_4F42L; // "BOOTSERV"
    public static final long EFI_RUNTIME_SERVICES_SIGNATURE = 0x5652_4553_544E_5552L; // "RUNTSERV"

    // Standard EFI_STATUS codes (64-bit, high bit set for errors)
    public static final long EFI_ERR_BIT = 1L << 63;
    public static final long EFI_SUCCESS = 0L;
    public static final long EFI_LOAD_ERROR = EFI_ERR_BIT | 1L;
    public static final long EFI_INVALID_PARAMETER = EFI_ERR_BIT | 2L;
    public static final long EFI_UNSUPPORTED = EFI_ERR_BIT | 3L;
    public static final long EFI_BAD_BUFFER_SIZE = EFI_ERR_BIT | 4L;
    public static final long EFI_BUFFER_TOO_SMALL = EFI_ERR_BIT | 5L;
    public static final long EFI_NOT_READY = EFI_ERR_BIT | 6L;
    public static final long EFI_DEVICE_ERROR = EFI_ERR_BIT | 7L;
    public static final long EFI_WRITE_PROTECTED = EFI_ERR_BIT | 8L;
    public static final long EFI_OUT_OF_RESOURCES = EFI_ERR_BIT | 9L;
    public static final long EFI_NOT_FOUND = EFI_ERR_BIT | 14L;
    public static final long EFI_ACCESS_DENIED = EFI_ERR_BIT | 15L;
    public static final long EFI_ALREADY_STARTED = EFI_ERR_BIT | 20L;
    public static final long EFI_ABORTED = EFI_ERR_BIT | 21L;

    // EFI_ALLOCATE_TYPE
    public static final int ALLOCATE_ANY_PAGES = 0;
    public static final int ALLOCATE_MAX_ADDRESS = 1;
    public static final int ALLOCATE_ADDRESS = 2;

    // EFI_MEMORY_TYPE
    public static final int EFI_RESERVED_MEMORY_TYPE = 0;
    public static final int EFI_LOADER_CODE = 1;
    public static final int EFI_LOADER_DATA = 2;
    public static final int EFI_BOOT_SERVICES_CODE = 3;
    public static final int EFI_BOOT_SERVICES_DATA = 4;
    public static final int EFI_RUNTIME_SERVICES_CODE = 5;
    public static final int EFI_RUNTIME_SERVICES_DATA = 6;
    public static final int EFI_CONVENTIONAL_MEMORY = 7;
    public static final int EFI_UNUSABLE_MEMORY = 8;
    public static final int EFI_ACPI_RECLAIM_MEMORY = 9;
    public static final int EFI_ACPI_MEMORY_NVS = 10;
    public static final int EFI_MEMORY_MAPPED_IO = 11;
    public static final int EFI_MAX_MEMORY_TYPE = 15;

    // EFI_MEMORY_DESCRIPTOR attributes & sizing (matches EDK2/OVMF 48-byte descriptor)
    public static final long EFI_MEMORY_WB = 0x0000_0000_0000_0008L;
    public static final long EFI_MEMORY_RUNTIME = 0x8000_0000_0000_0000L;
    public static final int EFI_MEMORY_DESCRIPTOR_SIZE = 48;
    public static final int EFI_MEMORY_DESCRIPTOR_VERSION = 1;

    // EFI_LOCATE_SEARCH_TYPE
    public static final int LOCATE_ALL_HANDLES = 0;
    public static final int LOCATE_BY_REGISTER_NOTIFY = 1;
    public static final int LOCATE_BY_PROTOCOL = 2;

    // EFI_TIMER_DELAY
    public static final int TIMER_CANCEL = 0;
    public static final int TIMER_PERIODIC = 1;
    public static final int TIMER_RELATIVE = 2;

    // EFI_EVENT types
    public static final int EVT_TIMER = 0x8000_0000;
    public static final int EVT_NOTIFY_WAIT = 0x0000_0100;
    public static final int EVT_NOTIFY_SIGNAL = 0x0000_0200;

    // EFI_RESET_TYPE
    public static final int EFI_RESET_COLD = 0;
    public static final int EFI_RESET_WARM = 1;
    public static final int EFI_RESET_SHUTDOWN = 2;

    // Struct sizes (64-bit)
    public static final int SIZEOF_SYSTEM_TABLE = 120;
    public static final int SIZEOF_BOOT_SERVICES = 376;
    public static final int SIZEOF_RUNTIME_SERVICES = 136;
    public static final int SIZEOF_LOADED_IMAGE = 96;
    public static final int SIZEOF_SIMPLE_TEXT_OUTPUT = 80;
    public static final int SIZEOF_SIMPLE_TEXT_OUTPUT_MODE = 24;
    public static final int SIZEOF_SIMPLE_TEXT_INPUT = 24;
    public static final int SIZEOF_SIMPLE_TEXT_INPUT_EX = 48;
    public static final int SIZEOF_BLOCK_IO = 48;
    public static final int SIZEOF_BLOCK_IO_MEDIA = 32;
    public static final int SIZEOF_RISCV_BOOT_PROTOCOL = 16;
    public static final int SIZEOF_RNG_PROTOCOL = 16;
    public static final int SIZEOF_GRAPHICS_OUTPUT = 32;
    public static final int SIZEOF_GRAPHICS_OUTPUT_MODE = 40;
    public static final int SIZEOF_GRAPHICS_OUTPUT_MODE_INFO = 36;
    public static final int SIZEOF_CONFIG_TABLE_ENTRY = 24;

    // EFI_GRAPHICS_PIXEL_FORMAT & EFI_GRAPHICS_OUTPUT_BLT_OPERATION
    public static final int PIXEL_RGB_RESERVED_8BIT_PER_COLOR = 0;
    public static final int PIXEL_BGR_RESERVED_8BIT_PER_COLOR = 1;
    public static final int BLT_VIDEO_FILL = 0;
    public static final int BLT_VIDEO_TO_BLT_BUFFER = 1;
    public static final int BLT_BUFFER_TO_VIDEO = 2;
    public static final int BLT_VIDEO_TO_VIDEO = 3;

    // EFI_LOADED_IMAGE_PROTOCOL offsets
    public static final int LI_OFF_REVISION = 0x00;
    public static final int LI_OFF_PARENT_HANDLE = 0x08;
    public static final int LI_OFF_SYSTEM_TABLE = 0x10;
    public static final int LI_OFF_DEVICE_HANDLE = 0x18;
    public static final int LI_OFF_FILE_PATH = 0x20;
    public static final int LI_OFF_LOAD_OPTIONS_SIZE = 0x30;
    public static final int LI_OFF_LOAD_OPTIONS = 0x38;
    public static final int LI_OFF_IMAGE_BASE = 0x40;
    public static final int LI_OFF_IMAGE_SIZE = 0x48;
    public static final int LI_OFF_IMAGE_CODE_TYPE = 0x50;
    public static final int LI_OFF_IMAGE_DATA_TYPE = 0x54;
    public static final int LI_OFF_UNLOAD = 0x58;

    // Well-known UEFI GUIDs (16-byte mixed-endian binary form)
    public static final Guid GUID_LOADED_IMAGE = Guid.parse("5b1b31a1-9562-11d2-8e3f-00a0c969723b");
    public static final Guid GUID_LOADED_IMAGE_DEVICE_PATH = Guid.parse("bc62157e-3e33-4fec-9920-2d3b36d750df");
    public static final Guid GUID_DEVICE_PATH = Guid.parse("09576e91-6d3f-11d2-8e39-00a0c969723b");
    public static final Guid GUID_BLOCK_IO = Guid.parse("964e5b21-6459-11d2-8e39-00a0c969723b");
    public static final Guid GUID_SIMPLE_TEXT_INPUT = Guid.parse("387477c1-69c7-11d2-8e39-00a0c969723b");
    public static final Guid GUID_SIMPLE_TEXT_INPUT_EX = Guid.parse("dd9e7534-7762-4698-8c14-f58517a625aa");
    public static final Guid GUID_SIMPLE_TEXT_OUTPUT = Guid.parse("387477c2-69c7-11d2-8e39-00a0c969723b");
    public static final Guid GUID_GRAPHICS_OUTPUT = Guid.parse("9042a9de-23dc-4a38-96fb-7aded080516a");
    public static final Guid GUID_DTB_TABLE = Guid.parse("b1b621d5-f19c-41a5-830b-d9152c69aae0");
    public static final Guid GUID_RISCV_EFI_BOOT = Guid.parse("ccd15fec-6f73-4eec-8395-3e69e4b940bf");
    public static final Guid GUID_RNG_PROTOCOL = Guid.parse("3152bca5-eade-433d-862e-c01cdc291f44");
    public static final Guid GUID_RNG_ALGORITHM_RAW = Guid.parse("e43176d7-b6e8-4827-b784-7ffdc4b68561");
    public static final Guid GUID_LOAD_FILE2 = Guid.parse("4006c0c1-fcb3-403e-996d-4a6c8724e06d");
    public static final Guid GUID_LINUX_INITRD_MEDIA = Guid.parse("5568e427-68fc-4f3d-ac74-ca555231cc68");
    public static final Guid GUID_GLOBAL_VARIABLE = Guid.parse("8be4df61-93ca-11d2-aa0d-00e098032b8c");
    public static final Guid GUID_OC_VIRTIO_DISK_VENDOR = Guid.parse("0c524953-4356-4d4d-89ab-0123456789ab");

    // Standard UEFI scan codes for ConIn
    public static final int SCAN_NULL = 0x00;
    public static final int SCAN_UP = 0x01;
    public static final int SCAN_DOWN = 0x02;
    public static final int SCAN_RIGHT = 0x03;
    public static final int SCAN_LEFT = 0x04;
    public static final int SCAN_HOME = 0x05;
    public static final int SCAN_END = 0x06;
    public static final int SCAN_INSERT = 0x07;
    public static final int SCAN_DELETE = 0x08;
    public static final int SCAN_PAGE_UP = 0x09;
    public static final int SCAN_PAGE_DOWN = 0x0A;
    public static final int SCAN_F1 = 0x0B;
    public static final int SCAN_F2 = 0x0C;
    public static final int SCAN_F3 = 0x0D;
    public static final int SCAN_F4 = 0x0E;
    public static final int SCAN_F5 = 0x0F;
    public static final int SCAN_F6 = 0x10;
    public static final int SCAN_F7 = 0x11;
    public static final int SCAN_F8 = 0x12;
    public static final int SCAN_F9 = 0x13;
    public static final int SCAN_F10 = 0x14;
    public static final int SCAN_F11 = 0x15;
    public static final int SCAN_F12 = 0x16;
    public static final int SCAN_ESC = 0x17;

    /**
     * Immutable value object for a 16-byte UEFI GUID (mixed-endian binary representation).
     */
    public static final class Guid {

        public final byte[] bytes;
        private final int hash;

        public Guid(byte[] raw16) {
            if (raw16 == null || raw16.length != 16) {
                throw new IllegalArgumentException("UEFI GUID must be exactly 16 bytes");
            }
            this.bytes = Arrays.copyOf(raw16, 16);
            this.hash = Arrays.hashCode(this.bytes);
        }

        public static Guid parse(String canonical) {
            String hex = canonical.replace("-", "");
            if (hex.length() != 32) {
                throw new IllegalArgumentException("Invalid GUID string: " + canonical);
            }
            byte[] b = new byte[16];
            // Data1 (u32 LE)
            b[0] = hexByte(hex, 6);
            b[1] = hexByte(hex, 4);
            b[2] = hexByte(hex, 2);
            b[3] = hexByte(hex, 0);
            // Data2 (u16 LE)
            b[4] = hexByte(hex, 10);
            b[5] = hexByte(hex, 8);
            // Data3 (u16 LE)
            b[6] = hexByte(hex, 14);
            b[7] = hexByte(hex, 12);
            // Data4 (8 bytes BE)
            for (int i = 0; i < 8; i++) {
                b[8 + i] = hexByte(hex, 16 + i * 2);
            }
            return new Guid(b);
        }

        private static byte hexByte(String hex, int idx) {
            return (byte) Integer.parseInt(hex.substring(idx, idx + 2), 16);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof Guid)) return false;
            return Arrays.equals(this.bytes, ((Guid) obj).bytes);
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public String toString() {
            return String.format(
                "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
                bytes[3] & 0xFF,
                bytes[2] & 0xFF,
                bytes[1] & 0xFF,
                bytes[0] & 0xFF,
                bytes[5] & 0xFF,
                bytes[4] & 0xFF,
                bytes[7] & 0xFF,
                bytes[6] & 0xFF,
                bytes[8] & 0xFF,
                bytes[9] & 0xFF,
                bytes[10] & 0xFF,
                bytes[11] & 0xFF,
                bytes[12] & 0xFF,
                bytes[13] & 0xFF,
                bytes[14] & 0xFF,
                bytes[15] & 0xFF);
        }
    }
}
