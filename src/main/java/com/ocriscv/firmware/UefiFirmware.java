package com.ocriscv.firmware;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.zip.CRC32;

import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.oc.OcConsoleBridge;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioNetDevice;

/**
 * Minimal real RISC-V 64-bit UEFI 2.10 Boot Services firmware executing unmodified PE32+
 * {@code /EFI/BOOT/BOOTRISCV64.EFI} bootloaders (such as GRUB2, systemd-boot, and Linux PE32+ EFI
 * stubs) natively on {@link RiscVCpu} (both Pure Java and Native C11 / TCG-JIT v2).
 *
 * <p>
 * Every UEFI Boot Service, Runtime Service, and Protocol method is exposed via an 8-byte
 * {@code ecall; ret} trampoline stub in a reserved firmware page. Dispatched by PC before
 * {@code SbiHandler}, all 8 RV64 ABI argument registers ({@code a0..a7}) and the guest stack arrive
 * untouched (including variadic {@code InstallMultipleProtocolInterfaces}).
 */
public final class UefiFirmware {

    public static final String DEFAULT_BOOT_EFI_PATH = "/EFI/BOOT/BOOTRISCV64.EFI";

    /** Minimum RAM required for firmware tables + GRUB2 + Linux kernel (16 MiB). */
    public static final long MIN_UEFI_RAM_BYTES = 16L * 1024L * 1024L;
    /** Recommended minimum RAM for UEFI GRUB2 + Linux kernels before emitting a low-RAM warning (64 MiB). */
    public static final long RECOMMENDED_UEFI_RAM_BYTES = 64L * 1024L * 1024L;

    private static final long LOW_RESERVED_BYTES = 2L * 1024L * 1024L; // 0x80000000..0x80200000 (OpenSBI convention)
    private static final long FIRMWARE_RESERVE_BYTES = 1024L * 1024L; // Top 1 MiB for stubs, tables, FDT, initial stack
    private static final long STUB_PAGE_OFFSET = 0x00000L;
    private static final long DATA_AREA_OFFSET = 0x01000L;
    private static final long DATA_AREA_LIMIT = 0x40000L;
    private static final long FDT_AREA_OFFSET = 0x40000L;
    private static final long STACK_AREA_OFFSET = 0x80000L;
    private static final int STUB_STRIDE = 8; // 4B ecall + 4B ret
    private static final int MAX_CONFIG_TABLES = 32;
    private static final int MAX_BOOT_EFI_BYTES = 32 * 1024 * 1024;
    public static final int DEFAULT_CONSOLE_COLS = 80;
    public static final int DEFAULT_CONSOLE_ROWS = 25;

    private static final int INSN_ECALL = 0x0000_0073;
    private static final int INSN_RET = 0x0000_8067;

    private static final int CSR_SATP = 0x180;
    private static final int CSR_MEDELEG = 0x302;
    private static final int CSR_MIDELEG = 0x303;
    private static final int CSR_MCOUNTEREN = 0x306;
    private static final long SMODE_MEDELEG = 0xB1FFL;
    private static final long SMODE_MIDELEG = (1L << 1) | (1L << 5) | (1L << 9);
    private static final long SMODE_MCOUNTEREN = 0x7L;

    // Trampoline service IDs
    private static final int SVC_UNSUPPORTED = 0;
    private static final int SVC_IMAGE_RETURN = 1;

    // Boot Services (indices 10..53 map 1:1 to BS slots 0..43)
    private static final int SVC_BS_BASE = 10;
    private static final int SVC_BS_RAISE_TPL = SVC_BS_BASE + 0;
    private static final int SVC_BS_RESTORE_TPL = SVC_BS_BASE + 1;
    private static final int SVC_BS_ALLOCATE_PAGES = SVC_BS_BASE + 2;
    private static final int SVC_BS_FREE_PAGES = SVC_BS_BASE + 3;
    private static final int SVC_BS_GET_MEMORY_MAP = SVC_BS_BASE + 4;
    private static final int SVC_BS_ALLOCATE_POOL = SVC_BS_BASE + 5;
    private static final int SVC_BS_FREE_POOL = SVC_BS_BASE + 6;
    private static final int SVC_BS_CREATE_EVENT = SVC_BS_BASE + 7;
    private static final int SVC_BS_SET_TIMER = SVC_BS_BASE + 8;
    private static final int SVC_BS_WAIT_FOR_EVENT = SVC_BS_BASE + 9;
    private static final int SVC_BS_SIGNAL_EVENT = SVC_BS_BASE + 10;
    private static final int SVC_BS_CLOSE_EVENT = SVC_BS_BASE + 11;
    private static final int SVC_BS_CHECK_EVENT = SVC_BS_BASE + 12;
    private static final int SVC_BS_INSTALL_PROTOCOL = SVC_BS_BASE + 13;
    private static final int SVC_BS_REINSTALL_PROTOCOL = SVC_BS_BASE + 14;
    private static final int SVC_BS_UNINSTALL_PROTOCOL = SVC_BS_BASE + 15;
    private static final int SVC_BS_HANDLE_PROTOCOL = SVC_BS_BASE + 16;
    private static final int SVC_BS_RESERVED = SVC_BS_BASE + 17;
    private static final int SVC_BS_REGISTER_PROTOCOL_NOTIFY = SVC_BS_BASE + 18;
    private static final int SVC_BS_LOCATE_HANDLE = SVC_BS_BASE + 19;
    private static final int SVC_BS_LOCATE_DEVICE_PATH = SVC_BS_BASE + 20;
    private static final int SVC_BS_INSTALL_CONFIG_TABLE = SVC_BS_BASE + 21;
    private static final int SVC_BS_LOAD_IMAGE = SVC_BS_BASE + 22;
    private static final int SVC_BS_START_IMAGE = SVC_BS_BASE + 23;
    private static final int SVC_BS_EXIT = SVC_BS_BASE + 24;
    private static final int SVC_BS_UNLOAD_IMAGE = SVC_BS_BASE + 25;
    private static final int SVC_BS_EXIT_BOOT_SERVICES = SVC_BS_BASE + 26;
    private static final int SVC_BS_GET_NEXT_MONOTONIC = SVC_BS_BASE + 27;
    private static final int SVC_BS_STALL = SVC_BS_BASE + 28;
    private static final int SVC_BS_SET_WATCHDOG = SVC_BS_BASE + 29;
    private static final int SVC_BS_CONNECT_CONTROLLER = SVC_BS_BASE + 30;
    private static final int SVC_BS_DISCONNECT_CONTROLLER = SVC_BS_BASE + 31;
    private static final int SVC_BS_OPEN_PROTOCOL = SVC_BS_BASE + 32;
    private static final int SVC_BS_CLOSE_PROTOCOL = SVC_BS_BASE + 33;
    private static final int SVC_BS_OPEN_PROTOCOL_INFO = SVC_BS_BASE + 34;
    private static final int SVC_BS_PROTOCOLS_PER_HANDLE = SVC_BS_BASE + 35;
    private static final int SVC_BS_LOCATE_HANDLE_BUFFER = SVC_BS_BASE + 36;
    private static final int SVC_BS_LOCATE_PROTOCOL = SVC_BS_BASE + 37;
    private static final int SVC_BS_INSTALL_MULTI_PROTOCOL = SVC_BS_BASE + 38;
    private static final int SVC_BS_UNINSTALL_MULTI_PROTOCOL = SVC_BS_BASE + 39;
    private static final int SVC_BS_CALCULATE_CRC32 = SVC_BS_BASE + 40;
    private static final int SVC_BS_COPY_MEM = SVC_BS_BASE + 41;
    private static final int SVC_BS_SET_MEM = SVC_BS_BASE + 42;
    private static final int SVC_BS_CREATE_EVENT_EX = SVC_BS_BASE + 43;

    // Runtime Services (indices 60..73 map 1:1 to RS slots 0..13)
    private static final int SVC_RS_BASE = 60;
    private static final int SVC_RS_GET_TIME = SVC_RS_BASE + 0;
    private static final int SVC_RS_SET_TIME = SVC_RS_BASE + 1;
    private static final int SVC_RS_GET_WAKEUP_TIME = SVC_RS_BASE + 2;
    private static final int SVC_RS_SET_WAKEUP_TIME = SVC_RS_BASE + 3;
    private static final int SVC_RS_SET_VIRTUAL_ADDRESS_MAP = SVC_RS_BASE + 4;
    private static final int SVC_RS_CONVERT_POINTER = SVC_RS_BASE + 5;
    private static final int SVC_RS_GET_VARIABLE = SVC_RS_BASE + 6;
    private static final int SVC_RS_GET_NEXT_VAR_NAME = SVC_RS_BASE + 7;
    private static final int SVC_RS_SET_VARIABLE = SVC_RS_BASE + 8;
    private static final int SVC_RS_GET_NEXT_HIGH_MONO = SVC_RS_BASE + 9;
    private static final int SVC_RS_RESET_SYSTEM = SVC_RS_BASE + 10;
    private static final int SVC_RS_UPDATE_CAPSULE = SVC_RS_BASE + 11;
    private static final int SVC_RS_QUERY_CAPSULE_CAPS = SVC_RS_BASE + 12;
    private static final int SVC_RS_QUERY_VAR_INFO = SVC_RS_BASE + 13;

    // Protocol methods (80..119)
    private static final int SVC_CONOUT_RESET = 80;
    private static final int SVC_CONOUT_OUTPUT_STRING = 81;
    private static final int SVC_CONOUT_TEST_STRING = 82;
    private static final int SVC_CONOUT_QUERY_MODE = 83;
    private static final int SVC_CONOUT_SET_MODE = 84;
    private static final int SVC_CONOUT_SET_ATTRIBUTE = 85;
    private static final int SVC_CONOUT_CLEAR_SCREEN = 86;
    private static final int SVC_CONOUT_SET_CURSOR_POS = 87;
    private static final int SVC_CONOUT_ENABLE_CURSOR = 88;

    private static final int SVC_CONIN_RESET = 90;
    private static final int SVC_CONIN_READ_KEY = 91;
    private static final int SVC_CONINEX_RESET = 92;
    private static final int SVC_CONINEX_READ_KEY_EX = 93;
    private static final int SVC_CONINEX_SET_STATE = 94;
    private static final int SVC_CONINEX_REG_NOTIFY = 95;
    private static final int SVC_CONINEX_UNREG_NOTIFY = 96;

    private static final int SVC_BLKIO_RESET = 100;
    private static final int SVC_BLKIO_READ_BLOCKS = 101;
    private static final int SVC_BLKIO_WRITE_BLOCKS = 102;
    private static final int SVC_BLKIO_FLUSH_BLOCKS = 103;

    private static final int SVC_RISCV_GET_BOOT_HARTID = 110;
    private static final int SVC_RNG_GET_INFO = 111;
    private static final int SVC_RNG_GET_RNG = 112;

    private static final int SVC_GOP_QUERY_MODE = 115;
    private static final int SVC_GOP_SET_MODE = 116;
    private static final int SVC_GOP_BLT = 117;

    private static final int MAX_SERVICE_ID = 128;
    private static final int MAX_RNG_REQUEST_BYTES = 16 * 1024 * 1024;
    private static final SecureRandom RNG = new SecureRandom();

    /** Result of executing a UEFI firmware hypercall. */
    public enum Action {
        CONTINUE,
        YIELD_WFI,
        SHUTDOWN,
        REBOOT,
        IMAGE_EXITED
    }

    /** Description of an attached virtual block or SCSI drive exposed to UEFI BlockIO and Linux. */
    public static final class DriveDescriptor {

        public final int slotIndex;
        public final VirtioBlockDevice.BlockBackend backend;
        public final boolean cdrom;
        public final boolean floppy;
        public final boolean scsi;
        public final int scsiTarget;
        public final String label;

        public DriveDescriptor(int slotIndex, VirtioBlockDevice.BlockBackend backend, boolean cdrom, String label) {
            this(slotIndex, backend, cdrom, false, false, -1, label);
        }

        public DriveDescriptor(int slotIndex, VirtioBlockDevice.BlockBackend backend, boolean cdrom, boolean floppy,
            String label) {
            this(slotIndex, backend, cdrom, floppy, false, -1, label);
        }

        private DriveDescriptor(int slotIndex, VirtioBlockDevice.BlockBackend backend, boolean cdrom, boolean floppy,
            boolean scsi, int scsiTarget, String label) {
            this.slotIndex = slotIndex;
            this.backend = backend;
            this.cdrom = cdrom;
            this.floppy = floppy;
            this.scsi = scsi;
            this.scsiTarget = scsiTarget;
            this.label = (label != null && !label.isEmpty()) ? label : (cdrom ? "CD-ROM" : (floppy ? "Floppy" : "HDD"));
        }

        /**
         * Creates a UEFI {@link DriveDescriptor} backed by a {@code VirtioScsiDevice} target
         * (optical CD-ROM, removable OC floppy, or hotplug HDD) using a non-colliding UEFI device
         * path slot index ({@code VirtioBlockDevice.MAX_SLOTS + scsiTarget}).
         */
        public static DriveDescriptor scsi(int scsiTarget, VirtioBlockDevice.BlockBackend backend, boolean cdrom,
            boolean floppy, String label) {
            return new DriveDescriptor(
                VirtioBlockDevice.MAX_SLOTS + Math.max(0, scsiTarget),
                backend,
                cdrom,
                floppy,
                true,
                scsiTarget,
                label);
        }
    }

    /** Result of discovering a bootable UEFI application on the virtual storage bus. */
    public static final class BootCandidate {

        public final DriveDescriptor drive;
        public final ElToritoGptScanner.ScanResult scan;
        public final ElToritoGptScanner.PartitionInfo espPartition;
        public final byte[] efiImageBytes;
        public final String efiPath;

        BootCandidate(DriveDescriptor drive, ElToritoGptScanner.ScanResult scan,
            ElToritoGptScanner.PartitionInfo espPartition, byte[] efiImageBytes, String efiPath) {
            this.drive = drive;
            this.scan = scan;
            this.espPartition = espPartition;
            this.efiImageBytes = efiImageBytes;
            this.efiPath = efiPath;
        }
    }

    /**
     * Creates a standalone {@link BootCandidate} from an in-memory RV64 PE32+ EFI image (for unit
     * tests and direct EFI application execution).
     */
    public static BootCandidate createStandaloneBootCandidate(byte[] efiImageBytes, String efiPath) {
        if (efiImageBytes == null || !Pe32PlusLoader.isRiscV64Pe(efiImageBytes)) {
            throw new IllegalArgumentException("Expected a valid RV64 PE32+ EFI image");
        }
        String path = (efiPath != null && !efiPath.isEmpty()) ? efiPath : DEFAULT_BOOT_EFI_PATH;
        DriveDescriptor dummyDrive = new DriveDescriptor(0, null, false, "Memory");
        return new BootCandidate(dummyDrive, null, null, efiImageBytes, path);
    }

    private static final class MemRegion {

        long start; // byte addr, page aligned
        long pages;
        int type;

        MemRegion(long start, long pages, int type) {
            this.start = start;
            this.pages = pages;
            this.type = type;
        }

        long end() {
            return start + pages * UefiConstants.PAGE_SIZE;
        }
    }

    private static final class PoolAlloc {

        final long addr;
        final long pages;
        final boolean pageBacked;

        PoolAlloc(long addr, long pages, boolean pageBacked) {
            this.addr = addr;
            this.pages = pages;
            this.pageBacked = pageBacked;
        }
    }

    private static final class BlockIoEntry {

        final long handle;
        final long protocolAddr;
        final long mediaAddr;
        final long devicePathAddr;
        final byte[] devicePathBytes;
        final VirtioBlockDevice.BlockBackend backend;
        final int mediaId;
        final int blockSize;
        final long lastBlock;
        final boolean logicalPartition;

        BlockIoEntry(long handle, long protocolAddr, long mediaAddr, long devicePathAddr, byte[] devicePathBytes,
            VirtioBlockDevice.BlockBackend backend, int mediaId, int blockSize, long lastBlock,
            boolean logicalPartition) {
            this.handle = handle;
            this.protocolAddr = protocolAddr;
            this.mediaAddr = mediaAddr;
            this.devicePathAddr = devicePathAddr;
            this.devicePathBytes = devicePathBytes;
            this.backend = backend;
            this.mediaId = mediaId;
            this.blockSize = blockSize;
            this.lastBlock = lastBlock;
            this.logicalPartition = logicalPartition;
        }
    }

    private static final class LoadedImageEntry {

        final long handle;
        final long loadedImageAddr;
        final long imageBase;
        final long imageSize;
        final long entryPc;
        final long allocPages;

        LoadedImageEntry(long handle, long loadedImageAddr, long imageBase, long imageSize, long entryPc,
            long allocPages) {
            this.handle = handle;
            this.loadedImageAddr = loadedImageAddr;
            this.imageBase = imageBase;
            this.imageSize = imageSize;
            this.entryPc = entryPc;
            this.allocPages = allocPages;
        }
    }

    private static final class EventEntry {

        final long id;
        final int type;
        final long notifyFn;
        final long notifyCtx;
        boolean signaled;
        int timerMode;
        long timerPeriodTicks;
        long timerDeadlineTicks;
        boolean isWaitForKey;

        EventEntry(long id, int type, long notifyFn, long notifyCtx) {
            this.id = id;
            this.type = type;
            this.notifyFn = notifyFn;
            this.notifyCtx = notifyCtx;
        }
    }

    private static final class StartImageFrame {

        final long returnPc;
        final long savedSp;
        final long[] savedS = new long[12]; // s0..s11 (x8, x9, x18..x27)
        final long exitDataSizePtr;
        final long exitDataPtr;
        final long imageHandle;

        StartImageFrame(long returnPc, long savedSp, long exitDataSizePtr, long exitDataPtr, long imageHandle) {
            this.returnPc = returnPc;
            this.savedSp = savedSp;
            this.exitDataSizePtr = exitDataSizePtr;
            this.exitDataPtr = exitDataPtr;
            this.imageHandle = imageHandle;
        }
    }

    private static final class KeyStroke {

        final int scanCode;
        final int unicodeChar;

        KeyStroke(int scanCode, int unicodeChar) {
            this.scanCode = scanCode;
            this.unicodeChar = unicodeChar;
        }
    }

    private final RamMemory ram;
    private final ClintDevice clint;
    private final Uart16550Device uart;
    private final long ramBase;
    private final long ramSize;
    private final long installedRamBytes;
    private final long ramEnd;
    private final boolean virtioNetEnabled;
    private final byte[] virtioNetMac;
    private final FramebufferDevice framebuffer;
    private final boolean exposeGop;
    private final boolean virtioInputEnabled;
    private final boolean virtioGpuEnabled;
    private final boolean fdtGfxAccelEnabled;
    private final boolean fdtOcBridgeEnabled;
    private final boolean fdtVirtioScsiEnabled;
    private final boolean fdtVirtioSoundEnabled;
    private final boolean fdtIsaSb16Enabled;
    private int fdtBlkCount;
    private boolean fdtVirtioConsoleEnabled;

    private final List<int[]> gopModes = new ArrayList<int[]>();
    private int gopCurrentMode;

    private final long firmwareBase;
    private final long stubBase;
    private final long stubEnd;
    private long dataCursor;
    private final long dataEnd;
    private final long fdtBase;
    private final long initialStackTop;

    private long systemTableAddr;
    private long bootServicesAddr;
    private long runtimeServicesAddr;
    private long configTableAddr;
    private long conOutAddr;
    private long conOutModeAddr;
    private long conInAddr;
    private long conInExAddr;
    private long waitForKeyEventId;
    private long riscvBootProtoAddr;
    private long rngProtoAddr;
    private long gopProtoAddr;
    private long gopModeAddr;
    private long gopModeInfoAddr;

    private volatile boolean bootServicesExited;
    private boolean virtualAddressMapSet;
    private long runtimeVirtualOffset;
    private long currentTpl = 4L; // TPL_APPLICATION
    private long monotonicCount = 1L;
    private long memoryMapKey = 1L;
    private long nextHandleId = 0x1000L;
    private long nextEventId = 0x2000L;

    // Console dimensions, cursor & ANSI escape state
    private int consoleCols = DEFAULT_CONSOLE_COLS;
    private int consoleRows = DEFAULT_CONSOLE_ROWS;
    private int cursorCol;
    private int cursorRow;
    private int consoleAttr = 0x07;
    private boolean cursorVisible = true;
    private final Queue<KeyStroke> keyQueue = new ArrayDeque<KeyStroke>();
    private final ByteArrayOutputStream escBuf = new ByteArrayOutputStream(8);
    private boolean inEscSeq;

    // Memory map & pool allocator
    private final List<MemRegion> memRegions = new ArrayList<MemRegion>();
    private final Map<Long, PoolAlloc> poolAllocs = new HashMap<Long, PoolAlloc>();
    private long smallPoolPageAddr;
    private int smallPoolPageOffset;

    // Handle / Protocol database & configuration tables
    private final Map<Long, LinkedHashMap<UefiConstants.Guid, Long>> handles = new LinkedHashMap<Long, LinkedHashMap<UefiConstants.Guid, Long>>();
    private final LinkedHashMap<UefiConstants.Guid, Long> configTables = new LinkedHashMap<UefiConstants.Guid, Long>();
    private final Map<Long, BlockIoEntry> blockIoByProto = new HashMap<Long, BlockIoEntry>();
    private final Map<Long, LoadedImageEntry> loadedImages = new HashMap<Long, LoadedImageEntry>();
    private final Map<Long, EventEntry> events = new HashMap<Long, EventEntry>();
    private final List<StartImageFrame> callStack = new ArrayList<StartImageFrame>();

    private UefiFirmware(RamMemory ram, ClintDevice clint, Uart16550Device uart, long installedRamBytes,
        int consoleCols, int consoleRows, boolean virtioNetEnabled, byte[] virtioNetMac, FramebufferDevice framebuffer,
        boolean virtioInputEnabled, boolean virtioGpuEnabled, boolean exposeGop) {
        this.ram = ram;
        this.clint = clint;
        this.uart = uart;
        this.ramBase = ram.getBaseAddress();
        this.ramSize = ram.getSizeBytes();
        this.installedRamBytes = Math.max(this.ramSize, installedRamBytes);
        this.ramEnd = ramBase + ramSize;
        this.virtioNetEnabled = virtioNetEnabled;
        this.virtioNetMac = (virtioNetMac != null && virtioNetMac.length == 6) ? Arrays.copyOf(virtioNetMac, 6) : null;
        this.framebuffer = framebuffer;
        this.exposeGop = (framebuffer != null && exposeGop);
        this.virtioInputEnabled = virtioInputEnabled;
        this.virtioGpuEnabled = virtioGpuEnabled;
        this.fdtGfxAccelEnabled = DeviceTreeBuilder.isThreadDefaultGfxAccel();
        this.fdtOcBridgeEnabled = DeviceTreeBuilder.isThreadDefaultOcBridge();
        this.fdtVirtioScsiEnabled = DeviceTreeBuilder.isThreadDefaultVirtioScsi();
        this.fdtVirtioSoundEnabled = DeviceTreeBuilder.isThreadDefaultVirtioSound();
        this.fdtIsaSb16Enabled = DeviceTreeBuilder.isThreadDefaultIsaSb16();
        this.firmwareBase = alignDown(ramEnd - FIRMWARE_RESERVE_BYTES, UefiConstants.PAGE_SIZE);
        this.stubBase = firmwareBase + STUB_PAGE_OFFSET;
        this.stubEnd = stubBase + (long) MAX_SERVICE_ID * STUB_STRIDE;
        this.dataCursor = firmwareBase + DATA_AREA_OFFSET;
        this.dataEnd = firmwareBase + DATA_AREA_LIMIT;
        this.fdtBase = firmwareBase + FDT_AREA_OFFSET;
        this.initialStackTop = alignDown(ramEnd - 16L, 16L);
        this.consoleCols = clampConsoleDim(consoleCols, DEFAULT_CONSOLE_COLS, OcConsoleBridge.MAX_WIDTH);
        this.consoleRows = clampConsoleDim(consoleRows, DEFAULT_CONSOLE_ROWS, OcConsoleBridge.MAX_HEIGHT);
    }

    /**
     * Scans all attached virtual drives in order (CD-ROMs and HDDs) for a bootable UEFI ESP containing
     * {@code /EFI/BOOT/BOOTRISCV64.EFI}. Returns the first match or {@code null} if no drive is UEFI-bootable.
     */
    public static BootCandidate findBootableEfi(List<DriveDescriptor> drives) {
        if (drives == null || drives.isEmpty()) {
            return null;
        }
        for (int i = 0; i < drives.size(); i++) {
            DriveDescriptor d = drives.get(i);
            if (d == null || d.backend == null || d.floppy) {
                continue;
            }
            try {
                ElToritoGptScanner.ScanResult scan = ElToritoGptScanner.scan(d.backend);
                if (scan.preferredEsp == null) {
                    continue;
                }
                ElToritoGptScanner.PartitionInfo esp = scan.preferredEsp;
                ElToritoGptScanner.SliceBlockBackend slice = new ElToritoGptScanner.SliceBlockBackend(
                    d.backend,
                    esp.byteOffset,
                    esp.byteLength,
                    true);
                FatEspReader fat = FatEspReader.open(slice);
                if (fat == null) {
                    continue;
                }
                byte[] efiBytes = fat.readFile(DEFAULT_BOOT_EFI_PATH, MAX_BOOT_EFI_BYTES);
                if (efiBytes != null && Pe32PlusLoader.isRiscV64Pe(efiBytes)) {
                    return new BootCandidate(d, scan, esp, efiBytes, DEFAULT_BOOT_EFI_PATH);
                }
            } catch (IOException ignored) {
                // Move on to next drive cleanly.
            }
        }
        return null;
    }

    /**
     * Initializes the UEFI firmware environment in guest RAM, emits the VM POST banner, loads the
     * discovered {@code BOOTRISCV64.EFI} PE32+ image, and configures {@code cpu} to begin executing
     * the UEFI bootloader natively in S-mode.
     */
    public static UefiFirmware boot(BootCandidate bootCandidate, List<DriveDescriptor> allDrives, RiscVCpu cpu,
        ClintDevice clint, Uart16550Device uart) {
        long activeRam = (cpu != null && cpu.getRam() != null) ? cpu.getRam()
            .getSizeBytes() : 0L;
        return boot(bootCandidate, allDrives, cpu, clint, uart, activeRam);
    }

    /**
     * Initializes the UEFI firmware environment in guest RAM, emits the VM POST banner (including
     * RAM clamping and low-RAM warnings if applicable), loads the discovered {@code BOOTRISCV64.EFI}
     * PE32+ image, and configures {@code cpu} to begin executing the UEFI bootloader natively in S-mode.
     */
    public static UefiFirmware boot(BootCandidate bootCandidate, List<DriveDescriptor> allDrives, RiscVCpu cpu,
        ClintDevice clint, Uart16550Device uart, long installedRamBytes) {
        return boot(
            bootCandidate,
            allDrives,
            cpu,
            clint,
            uart,
            installedRamBytes,
            DEFAULT_CONSOLE_COLS,
            DEFAULT_CONSOLE_ROWS);
    }

    /**
     * Initializes the UEFI firmware environment in guest RAM with live OpenComputers screen
     * dimensions propagated to {@code EFI_SIMPLE_TEXT_OUTPUT_PROTOCOL}.
     */
    public static UefiFirmware boot(BootCandidate bootCandidate, List<DriveDescriptor> allDrives, RiscVCpu cpu,
        ClintDevice clint, Uart16550Device uart, long installedRamBytes, int consoleCols, int consoleRows) {
        return boot(
            bootCandidate,
            allDrives,
            cpu,
            clint,
            uart,
            installedRamBytes,
            consoleCols,
            consoleRows,
            false,
            null);
    }

    /**
     * Initializes the UEFI firmware environment in guest RAM with live OpenComputers screen
     * dimensions and optional {@link VirtioNetDevice} FDT/POST banner advertisement.
     */
    public static UefiFirmware boot(BootCandidate bootCandidate, List<DriveDescriptor> allDrives, RiscVCpu cpu,
        ClintDevice clint, Uart16550Device uart, long installedRamBytes, int consoleCols, int consoleRows,
        boolean virtioNetEnabled, byte[] virtioNetMac) {
        return boot(
            bootCandidate,
            allDrives,
            cpu,
            clint,
            uart,
            installedRamBytes,
            consoleCols,
            consoleRows,
            virtioNetEnabled,
            virtioNetMac,
            null,
            false);
    }

    /**
     * Initializes the UEFI firmware environment in guest RAM with optional {@link VirtioNetDevice},
     * {@link FramebufferDevice} (exposing {@code EFI_GRAPHICS_OUTPUT_PROTOCOL} and DTB
     * {@code simple-framebuffer}), and {@link com.ocriscv.platform.VirtioInputDevice}.
     */
    public static UefiFirmware boot(BootCandidate bootCandidate, List<DriveDescriptor> allDrives, RiscVCpu cpu,
        ClintDevice clint, Uart16550Device uart, long installedRamBytes, int consoleCols, int consoleRows,
        boolean virtioNetEnabled, byte[] virtioNetMac, FramebufferDevice framebuffer, boolean virtioInputEnabled) {
        return boot(
            bootCandidate,
            allDrives,
            cpu,
            clint,
            uart,
            installedRamBytes,
            consoleCols,
            consoleRows,
            virtioNetEnabled,
            virtioNetMac,
            framebuffer,
            virtioInputEnabled,
            false);
    }

    /**
     * Initializes the UEFI firmware environment in guest RAM with optional {@link VirtioNetDevice},
     * {@link FramebufferDevice} (exposing multi-mode {@code EFI_GRAPHICS_OUTPUT_PROTOCOL} and DTB
     * {@code simple-framebuffer}), {@link com.ocriscv.platform.VirtioInputDevice}, and
     * {@link com.ocriscv.platform.VirtioGpuDevice}.
     */
    public static UefiFirmware boot(BootCandidate bootCandidate, List<DriveDescriptor> allDrives, RiscVCpu cpu,
        ClintDevice clint, Uart16550Device uart, long installedRamBytes, int consoleCols, int consoleRows,
        boolean virtioNetEnabled, byte[] virtioNetMac, FramebufferDevice framebuffer, boolean virtioInputEnabled,
        boolean virtioGpuEnabled) {
        return boot(
            bootCandidate,
            allDrives,
            cpu,
            clint,
            uart,
            installedRamBytes,
            consoleCols,
            consoleRows,
            virtioNetEnabled,
            virtioNetMac,
            framebuffer,
            virtioInputEnabled,
            virtioGpuEnabled,
            framebuffer != null);
    }

    /**
     * Initializes the UEFI firmware environment in guest RAM with explicit control over whether
     * {@code EFI_GRAPHICS_OUTPUT_PROTOCOL} (GOP) is exposed to UEFI bootloaders. When
     * {@code framebuffer != null} and {@code exposeGop == false}, DTB {@code simple-framebuffer}
     * remains advertised for Linux {@code /dev/fb0} while bootloaders such as GRUB fall back
     * cleanly to {@code EFI_SIMPLE_TEXT_OUTPUT_PROTOCOL} ({@code ConOut}).
     */
    public static UefiFirmware boot(BootCandidate bootCandidate, List<DriveDescriptor> allDrives, RiscVCpu cpu,
        ClintDevice clint, Uart16550Device uart, long installedRamBytes, int consoleCols, int consoleRows,
        boolean virtioNetEnabled, byte[] virtioNetMac, FramebufferDevice framebuffer, boolean virtioInputEnabled,
        boolean virtioGpuEnabled, boolean exposeGop) {
        if (bootCandidate == null || cpu == null || cpu.getRam() == null) {
            throw new IllegalArgumentException("BootCandidate and initialized RiscVCpu are required");
        }
        RamMemory ram = cpu.getRam();
        if (ram.getSizeBytes() < MIN_UEFI_RAM_BYTES) {
            throw new IllegalArgumentException(
                String.format(
                    "UEFI firmware requires at least %d MiB RAM (installed: %d MiB)",
                    MIN_UEFI_RAM_BYTES / (1024L * 1024L),
                    Math.max(1L, ram.getSizeBytes() / (1024L * 1024L))));
        }

        UefiFirmware fw = new UefiFirmware(
            ram,
            clint,
            uart,
            installedRamBytes,
            consoleCols,
            consoleRows,
            virtioNetEnabled,
            virtioNetMac,
            framebuffer,
            virtioInputEnabled,
            virtioGpuEnabled,
            exposeGop);
        try {
            fw.initializeAndLoad(bootCandidate, allDrives, cpu);
        } catch (TrapException e) {
            throw new IllegalArgumentException("Failed to initialize UEFI firmware in RAM: " + e.getMessage(), e);
        }
        return fw;
    }

    public int getConsoleCols() {
        return consoleCols;
    }

    public int getConsoleRows() {
        return consoleRows;
    }

    /**
     * Updates the live console geometry reported by {@code EFI_SIMPLE_TEXT_OUTPUT_PROTOCOL}
     * ({@code QueryMode} and {@code Mode}) when the attached OpenComputers screen is bound or resized.
     */
    public void setConsoleSize(int cols, int rows) {
        int nextCols = clampConsoleDim(cols, consoleCols, OcConsoleBridge.MAX_WIDTH);
        int nextRows = clampConsoleDim(rows, consoleRows, OcConsoleBridge.MAX_HEIGHT);
        if (nextCols == this.consoleCols && nextRows == this.consoleRows) {
            return;
        }
        this.consoleCols = nextCols;
        this.consoleRows = nextRows;
        this.cursorCol = Math.max(0, Math.min(this.consoleCols - 1, this.cursorCol));
        this.cursorRow = Math.max(0, Math.min(this.consoleRows - 1, this.cursorRow));
        if (!bootServicesExited && conOutModeAddr != 0L) {
            try {
                syncConOutMode();
            } catch (TrapException ignored) {}
        }
    }

    private static int clampConsoleDim(int value, int fallback, int max) {
        if (value <= 0) {
            return fallback;
        }
        return Math.max(1, Math.min(max, value));
    }

    public boolean isBootServicesExited() {
        return bootServicesExited;
    }

    public boolean isVirtualAddressMapSet() {
        return virtualAddressMapSet;
    }

    public long getRuntimeVirtualOffset() {
        return runtimeVirtualOffset;
    }

    public long getSystemTableAddr() {
        return systemTableAddr;
    }

    public long getRuntimeServicesAddr() {
        return runtimeServicesAddr;
    }

    /**
     * Saves UEFI Runtime Services state after {@code ExitBootServices()} so Linux {@code efivars},
     * {@code SetVirtualAddressMap}, and {@code ResetSystem} continue working seamlessly after VM
     * snapshot restore.
     */
    public void saveRuntimeState(NBTTagCompound nbt) {
        if (nbt == null) {
            return;
        }
        nbt.setBoolean("bootServicesExited", bootServicesExited);
        nbt.setBoolean("virtualAddressMapSet", virtualAddressMapSet);
        nbt.setLong("runtimeVirtualOffset", runtimeVirtualOffset);
        nbt.setLong("systemTableAddr", systemTableAddr);
        nbt.setLong("runtimeServicesAddr", runtimeServicesAddr);
        nbt.setLong("monotonicCount", monotonicCount);
        nbt.setInteger("consoleCols", consoleCols);
        nbt.setInteger("consoleRows", consoleRows);
    }

    /**
     * Restores a post-{@code ExitBootServices()} {@link UefiFirmware} instance capable of servicing
     * UEFI Runtime Services hypercalls ({@code SetVirtualAddressMap}, {@code GetVariable},
     * {@code ResetSystem}, etc.) from a resumed Linux VM snapshot.
     */
    public static UefiFirmware restoreRuntimeState(NBTTagCompound nbt, RamMemory ram, ClintDevice clint,
        Uart16550Device uart, long installedRamBytes, FramebufferDevice framebuffer, boolean virtioNetEnabled,
        byte[] virtioNetMac, boolean virtioInputEnabled) {
        return restoreRuntimeState(
            nbt,
            ram,
            clint,
            uart,
            installedRamBytes,
            framebuffer,
            virtioNetEnabled,
            virtioNetMac,
            virtioInputEnabled,
            false);
    }

    public static UefiFirmware restoreRuntimeState(NBTTagCompound nbt, RamMemory ram, ClintDevice clint,
        Uart16550Device uart, long installedRamBytes, FramebufferDevice framebuffer, boolean virtioNetEnabled,
        byte[] virtioNetMac, boolean virtioInputEnabled, boolean virtioGpuEnabled) {
        if (nbt == null || ram == null || !nbt.getBoolean("bootServicesExited")) {
            return null;
        }
        int cols = nbt.hasKey("consoleCols") ? nbt.getInteger("consoleCols") : DEFAULT_CONSOLE_COLS;
        int rows = nbt.hasKey("consoleRows") ? nbt.getInteger("consoleRows") : DEFAULT_CONSOLE_ROWS;
        UefiFirmware fw = new UefiFirmware(
            ram,
            clint,
            uart,
            installedRamBytes,
            cols,
            rows,
            virtioNetEnabled,
            virtioNetMac,
            framebuffer,
            virtioInputEnabled,
            virtioGpuEnabled,
            false);
        fw.bootServicesExited = true;
        fw.virtualAddressMapSet = nbt.getBoolean("virtualAddressMapSet");
        fw.runtimeVirtualOffset = nbt.getLong("runtimeVirtualOffset");
        fw.systemTableAddr = nbt.getLong("systemTableAddr");
        fw.runtimeServicesAddr = nbt.getLong("runtimeServicesAddr");
        fw.monotonicCount = nbt.hasKey("monotonicCount") ? nbt.getLong("monotonicCount") : 1L;
        return fw;
    }

    public long getStubBase() {
        return stubBase;
    }

    /**
     * Returns {@code true} if {@code pc} lies inside this firmware's UEFI trampoline stub page
     * (either physical before {@code ExitBootServices}, or virtual after {@code SetVirtualAddressMap}).
     */
    public boolean isStubPc(long pc) {
        if (!bootServicesExited && pc >= stubBase && pc < stubEnd) {
            return true;
        }
        if (virtualAddressMapSet) {
            long virtBase = stubBase + runtimeVirtualOffset;
            long virtEnd = stubEnd + runtimeVirtualOffset;
            return pc >= virtBase && pc < virtEnd;
        }
        // Allow Runtime Services calls even if SetVirtualAddressMap was not called (physical identity).
        if (bootServicesExited && pc >= stubBase && pc < stubEnd) {
            int svc = (int) ((pc - stubBase) / STUB_STRIDE);
            return svc >= SVC_RS_BASE && svc < SVC_RS_BASE + 14;
        }
        return false;
    }

    /**
     * Handles an S-mode {@code ECALL} originating from a UEFI trampoline stub.
     */
    public Action handleEcall(RiscVCpu cpu) {
        long pc = cpu.getPc();
        long base = (virtualAddressMapSet && pc >= stubBase + runtimeVirtualOffset
            && pc < stubEnd + runtimeVirtualOffset) ? (stubBase + runtimeVirtualOffset) : stubBase;
        int svcId = (int) ((pc - base) / STUB_STRIDE);

        try {
            switch (svcId) {
                case SVC_IMAGE_RETURN:
                    return handleImageReturn(cpu, cpu.getReg(RiscVCpu.REG_A0));
                case SVC_BS_RAISE_TPL: {
                    long oldTpl = currentTpl;
                    currentTpl = cpu.getReg(RiscVCpu.REG_A0);
                    return retVal(cpu, oldTpl);
                }
                case SVC_BS_RESTORE_TPL:
                    currentTpl = cpu.getReg(RiscVCpu.REG_A0);
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_BS_ALLOCATE_PAGES:
                    return handleAllocatePages(cpu);
                case SVC_BS_FREE_PAGES:
                    return handleFreePages(cpu);
                case SVC_BS_GET_MEMORY_MAP:
                    return handleGetMemoryMap(cpu);
                case SVC_BS_ALLOCATE_POOL:
                    return handleAllocatePool(cpu);
                case SVC_BS_FREE_POOL:
                    return handleFreePool(cpu);
                case SVC_BS_CREATE_EVENT:
                    return handleCreateEvent(cpu, false);
                case SVC_BS_CREATE_EVENT_EX:
                    return handleCreateEvent(cpu, true);
                case SVC_BS_SET_TIMER:
                    return handleSetTimer(cpu);
                case SVC_BS_WAIT_FOR_EVENT:
                    return handleWaitForEvent(cpu);
                case SVC_BS_SIGNAL_EVENT:
                    return handleSignalEvent(cpu);
                case SVC_BS_CLOSE_EVENT:
                    return handleCloseEvent(cpu);
                case SVC_BS_CHECK_EVENT:
                    return handleCheckEvent(cpu);
                case SVC_BS_INSTALL_PROTOCOL:
                    return handleInstallProtocol(cpu);
                case SVC_BS_REINSTALL_PROTOCOL:
                    return handleReinstallProtocol(cpu);
                case SVC_BS_UNINSTALL_PROTOCOL:
                    return handleUninstallProtocol(cpu);
                case SVC_BS_HANDLE_PROTOCOL:
                    return handleHandleProtocol(cpu);
                case SVC_BS_REGISTER_PROTOCOL_NOTIFY:
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_BS_LOCATE_HANDLE:
                    return handleLocateHandle(cpu);
                case SVC_BS_LOCATE_DEVICE_PATH:
                    return handleLocateDevicePath(cpu);
                case SVC_BS_INSTALL_CONFIG_TABLE:
                    return handleInstallConfigTable(cpu);
                case SVC_BS_LOAD_IMAGE:
                    return handleLoadImage(cpu);
                case SVC_BS_START_IMAGE:
                    return handleStartImage(cpu);
                case SVC_BS_EXIT:
                    return handleExit(cpu);
                case SVC_BS_UNLOAD_IMAGE:
                    return handleUnloadImage(cpu);
                case SVC_BS_EXIT_BOOT_SERVICES:
                    return handleExitBootServices(cpu);
                case SVC_BS_GET_NEXT_MONOTONIC: {
                    long ptr = cpu.getReg(RiscVCpu.REG_A0);
                    if (ptr == 0L) return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
                    ram.write64(ptr, monotonicCount++);
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                }
                case SVC_BS_STALL: {
                    long micros = cpu.getReg(RiscVCpu.REG_A0);
                    if (clint != null && micros > 0L) {
                        clint.tick(Math.min(micros, 10_000_000L) * 10L, cpu.getCsrs());
                    }
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                }
                case SVC_BS_SET_WATCHDOG:
                case SVC_BS_CONNECT_CONTROLLER:
                case SVC_BS_DISCONNECT_CONTROLLER:
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_BS_OPEN_PROTOCOL:
                    return handleOpenProtocol(cpu);
                case SVC_BS_CLOSE_PROTOCOL:
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_BS_OPEN_PROTOCOL_INFO:
                    return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
                case SVC_BS_PROTOCOLS_PER_HANDLE:
                    return handleProtocolsPerHandle(cpu);
                case SVC_BS_LOCATE_HANDLE_BUFFER:
                    return handleLocateHandleBuffer(cpu);
                case SVC_BS_LOCATE_PROTOCOL:
                    return handleLocateProtocol(cpu);
                case SVC_BS_INSTALL_MULTI_PROTOCOL:
                    return handleInstallMultipleProtocols(cpu);
                case SVC_BS_UNINSTALL_MULTI_PROTOCOL:
                    return handleUninstallMultipleProtocols(cpu);
                case SVC_BS_CALCULATE_CRC32:
                    return handleCalculateCrc32(cpu);
                case SVC_BS_COPY_MEM:
                    return handleCopyMem(cpu);
                case SVC_BS_SET_MEM:
                    return handleSetMem(cpu);

                // Runtime Services
                case SVC_RS_GET_TIME:
                    return handleGetTime(cpu);
                case SVC_RS_SET_VIRTUAL_ADDRESS_MAP:
                    return handleSetVirtualAddressMap(cpu);
                case SVC_RS_GET_VARIABLE:
                case SVC_RS_GET_NEXT_VAR_NAME:
                    return retVal(cpu, UefiConstants.EFI_NOT_FOUND);
                case SVC_RS_SET_VARIABLE:
                    return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
                case SVC_RS_GET_NEXT_HIGH_MONO: {
                    if (bootServicesExited) {
                        return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
                    }
                    long ptr = cpu.getReg(RiscVCpu.REG_A0);
                    if (ptr != 0L) {
                        ram.write32(ptr, (int) (monotonicCount++));
                    }
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                }
                case SVC_RS_RESET_SYSTEM: {
                    int resetType = (int) cpu.getReg(RiscVCpu.REG_A0);
                    return (resetType == UefiConstants.EFI_RESET_SHUTDOWN) ? Action.SHUTDOWN : Action.REBOOT;
                }

                // Simple Text Output Protocol
                case SVC_CONOUT_RESET:
                    cursorCol = 0;
                    cursorRow = 0;
                    syncConOutMode();
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_CONOUT_OUTPUT_STRING:
                    return handleConOutOutputString(cpu);
                case SVC_CONOUT_TEST_STRING:
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_CONOUT_QUERY_MODE: {
                    long modeNum = cpu.getReg(RiscVCpu.REG_A1);
                    long colsPtr = cpu.getReg(RiscVCpu.REG_A2);
                    long rowsPtr = cpu.getReg(RiscVCpu.REG_A3);
                    if (modeNum != 0L) return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
                    if (colsPtr != 0L) ram.write64(colsPtr, consoleCols);
                    if (rowsPtr != 0L) ram.write64(rowsPtr, consoleRows);
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                }
                case SVC_CONOUT_SET_MODE:
                    if (cpu.getReg(RiscVCpu.REG_A1) != 0L) return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
                    emitClearScreen();
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_CONOUT_SET_ATTRIBUTE:
                    return handleConOutSetAttribute(cpu);
                case SVC_CONOUT_CLEAR_SCREEN:
                    emitClearScreen();
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_CONOUT_SET_CURSOR_POS: {
                    int col = (int) cpu.getReg(RiscVCpu.REG_A1);
                    int row = (int) cpu.getReg(RiscVCpu.REG_A2);
                    cursorCol = Math.max(0, Math.min(consoleCols - 1, col));
                    cursorRow = Math.max(0, Math.min(consoleRows - 1, row));
                    emitAnsi("\033[" + (cursorRow + 1) + ";" + (cursorCol + 1) + "H");
                    syncConOutMode();
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                }
                case SVC_CONOUT_ENABLE_CURSOR:
                    cursorVisible = cpu.getReg(RiscVCpu.REG_A1) != 0L;
                    emitAnsi(cursorVisible ? "\033[?25h" : "\033[?25l");
                    syncConOutMode();
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);

                // Simple Text Input & InputEx Protocols
                case SVC_CONIN_RESET:
                case SVC_CONINEX_RESET:
                    keyQueue.clear();
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_CONIN_READ_KEY:
                    return handleConInReadKey(cpu, false);
                case SVC_CONINEX_READ_KEY_EX:
                    return handleConInReadKey(cpu, true);
                case SVC_CONINEX_SET_STATE:
                case SVC_CONINEX_REG_NOTIFY:
                case SVC_CONINEX_UNREG_NOTIFY:
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);

                // Block IO Protocol
                case SVC_BLKIO_RESET:
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                case SVC_BLKIO_FLUSH_BLOCKS:
                    return handleBlockIoFlush(cpu);
                case SVC_BLKIO_READ_BLOCKS:
                    return handleBlockIoRead(cpu);
                case SVC_BLKIO_WRITE_BLOCKS:
                    return handleBlockIoWrite(cpu);

                // RISC-V EFI Boot Protocol
                case SVC_RISCV_GET_BOOT_HARTID: {
                    long hartPtr = cpu.getReg(RiscVCpu.REG_A1);
                    if (hartPtr == 0L) return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
                    ram.write64(hartPtr, 0L);
                    return retVal(cpu, UefiConstants.EFI_SUCCESS);
                }

                // EFI_RNG_PROTOCOL (UEFI 2.4+ boot-time cryptographic entropy for Linux EFI stub & KASLR)
                case SVC_RNG_GET_INFO:
                    return handleRngGetInfo(cpu);
                case SVC_RNG_GET_RNG:
                    return handleRngGetRng(cpu);

                // EFI_GRAPHICS_OUTPUT_PROTOCOL (Tier 4 TrueColor linear framebuffer)
                case SVC_GOP_QUERY_MODE:
                    return handleGopQueryMode(cpu);
                case SVC_GOP_SET_MODE:
                    return handleGopSetMode(cpu);
                case SVC_GOP_BLT:
                    return handleGopBlt(cpu);

                default:
                    return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
            }
        } catch (TrapException e) {
            return retVal(cpu, UefiConstants.EFI_DEVICE_ERROR);
        }
    }

    // -------------------------------------------------------------------------
    // Firmware initialization & VM POST
    // -------------------------------------------------------------------------

    private void initializeAndLoad(BootCandidate bootCandidate, List<DriveDescriptor> allDrives, RiscVCpu cpu)
        throws TrapException {
        ram.clear();

        // 1. Initialize UEFI physical memory map.
        long lowReservedEnd = Math.min(ramBase + LOW_RESERVED_BYTES, firmwareBase);
        if (lowReservedEnd > ramBase) {
            memRegions.add(
                new MemRegion(
                    ramBase,
                    (lowReservedEnd - ramBase) / UefiConstants.PAGE_SIZE,
                    UefiConstants.EFI_RESERVED_MEMORY_TYPE));
        }
        if (firmwareBase > lowReservedEnd) {
            memRegions.add(
                new MemRegion(
                    lowReservedEnd,
                    (firmwareBase - lowReservedEnd) / UefiConstants.PAGE_SIZE,
                    UefiConstants.EFI_CONVENTIONAL_MEMORY));
        }
        // Firmware trampoline stub page (RuntimeServicesCode)
        memRegions.add(new MemRegion(stubBase, 1L, UefiConstants.EFI_RUNTIME_SERVICES_CODE));
        // Firmware tables & runtime data
        memRegions.add(
            new MemRegion(
                firmwareBase + DATA_AREA_OFFSET,
                (DATA_AREA_LIMIT - DATA_AREA_OFFSET) / UefiConstants.PAGE_SIZE,
                UefiConstants.EFI_RUNTIME_SERVICES_DATA));
        // Initial FDT area
        memRegions.add(
            new MemRegion(
                fdtBase,
                (STACK_AREA_OFFSET - FDT_AREA_OFFSET) / UefiConstants.PAGE_SIZE,
                UefiConstants.EFI_ACPI_RECLAIM_MEMORY));
        // Initial UEFI stack
        memRegions.add(
            new MemRegion(
                firmwareBase + STACK_AREA_OFFSET,
                (ramEnd - (firmwareBase + STACK_AREA_OFFSET)) / UefiConstants.PAGE_SIZE,
                UefiConstants.EFI_BOOT_SERVICES_DATA));

        // 2. Write trampoline stubs (ecall; ret) for all service IDs.
        for (int i = 0; i < MAX_SERVICE_ID; i++) {
            long addr = stubAddr(i);
            ram.write32(addr, INSN_ECALL);
            ram.write32(addr + 4L, INSN_RET);
        }

        // 3. Build FDT (without bootargs/initrd — GRUB2 & Linux EFI stub populate them dynamically!).
        int blkCount = 0;
        if (allDrives != null) {
            for (int i = 0; i < allDrives.size(); i++) {
                DriveDescriptor d = allDrives.get(i);
                if (d != null && !d.scsi) {
                    blkCount++;
                }
            }
        }
        this.fdtBlkCount = blkCount;
        // Detect whether VirtIO-Console thread default was requested by caller.
        byte[] probeDtb = DeviceTreeBuilder.build(ramBase, ramSize, 0L, 0L, null, 0, false);
        this.fdtVirtioConsoleEnabled = new String(probeDtb, StandardCharsets.ISO_8859_1)
            .contains("virtio_mmio@1000b000");
        rebuildAndWriteFdt();
        configTables.put(UefiConstants.GUID_DTB_TABLE, Long.valueOf(fdtBase));

        // 4. Build Core Tables: BootServices, RuntimeServices, ConOut, ConIn, ConInEx, SystemTable.
        buildCoreTables();

        // 5. Register RISCV_EFI_BOOT_PROTOCOL and EFI_RNG_PROTOCOL handles.
        long riscvBootHandle = allocHandle();
        riscvBootProtoAddr = allocFirmwareData(UefiConstants.SIZEOF_RISCV_BOOT_PROTOCOL);
        ram.write64(riscvBootProtoAddr + 0x00L, 0x0001_0000L);
        ram.write64(riscvBootProtoAddr + 0x08L, stubAddr(SVC_RISCV_GET_BOOT_HARTID));
        installProtocolInternal(riscvBootHandle, UefiConstants.GUID_RISCV_EFI_BOOT, riscvBootProtoAddr);

        long rngHandle = allocHandle();
        rngProtoAddr = allocFirmwareData(UefiConstants.SIZEOF_RNG_PROTOCOL);
        ram.write64(rngProtoAddr + 0x00L, stubAddr(SVC_RNG_GET_INFO));
        ram.write64(rngProtoAddr + 0x08L, stubAddr(SVC_RNG_GET_RNG));
        installProtocolInternal(rngHandle, UefiConstants.GUID_RNG_PROTOCOL, rngProtoAddr);

        // 6. Register EFI_BLOCK_IO_PROTOCOL + EFI_DEVICE_PATH_PROTOCOL for every VirtIO drive & partition.
        long bootDeviceHandle = 0L;
        byte[] bootDevicePathBytes = null;
        if (allDrives != null) {
            for (int i = 0; i < allDrives.size(); i++) {
                DriveDescriptor drive = allDrives.get(i);
                if (drive == null || drive.backend == null) {
                    continue;
                }
                long matchedPart = registerDriveBlockIo(drive, bootCandidate);
                if (matchedPart != 0L && bootDeviceHandle == 0L) {
                    bootDeviceHandle = matchedPart;
                    BlockIoEntry ent = findBlockIoByHandle(matchedPart);
                    if (ent != null) {
                        bootDevicePathBytes = ent.devicePathBytes;
                    }
                }
            }
        }

        // 7. Print clean VM POST banner on the console.
        emitPostBanner(allDrives, bootCandidate);

        // 8. Load BOOTRISCV64.EFI into allocated EfiLoaderCode pages.
        Pe32PlusLoader.PeHeaderInfo peInfo = Pe32PlusLoader.inspect(bootCandidate.efiImageBytes);
        long imgPages = alignUp(peInfo.sizeOfImage, UefiConstants.PAGE_SIZE) / UefiConstants.PAGE_SIZE;
        long imgLoadAddr = allocatePagesInternal(
            UefiConstants.ALLOCATE_ANY_PAGES,
            UefiConstants.EFI_LOADER_CODE,
            imgPages,
            0L);
        if (imgLoadAddr == 0L) {
            throw new IllegalArgumentException("Insufficient RAM to load " + bootCandidate.efiPath);
        }
        Pe32PlusLoader.LoadedPe loaded = Pe32PlusLoader.load(bootCandidate.efiImageBytes, ram, imgLoadAddr);

        // 9. Create LoadedImage handle & protocols for BOOTRISCV64.EFI.
        long rootImageHandle = allocHandle();
        long loadedImageAddr = allocFirmwareData(UefiConstants.SIZEOF_LOADED_IMAGE);
        byte[] filePathNode = buildFilePathDevicePath(bootCandidate.efiPath.replace('/', '\\'));
        long filePathAddr = allocAndWriteBytes(filePathNode);

        ram.write32(loadedImageAddr + UefiConstants.LI_OFF_REVISION, 0x1000);
        ram.write64(loadedImageAddr + UefiConstants.LI_OFF_PARENT_HANDLE, 0L);
        ram.write64(loadedImageAddr + UefiConstants.LI_OFF_SYSTEM_TABLE, systemTableAddr);
        ram.write64(loadedImageAddr + UefiConstants.LI_OFF_DEVICE_HANDLE, bootDeviceHandle);
        ram.write64(loadedImageAddr + UefiConstants.LI_OFF_FILE_PATH, filePathAddr);
        ram.write32(loadedImageAddr + UefiConstants.LI_OFF_LOAD_OPTIONS_SIZE, 0);
        ram.write64(loadedImageAddr + UefiConstants.LI_OFF_LOAD_OPTIONS, 0L);
        ram.write64(loadedImageAddr + UefiConstants.LI_OFF_IMAGE_BASE, loaded.loadAddress);
        ram.write64(loadedImageAddr + UefiConstants.LI_OFF_IMAGE_SIZE, loaded.imageSize);
        ram.write32(loadedImageAddr + UefiConstants.LI_OFF_IMAGE_CODE_TYPE, UefiConstants.EFI_LOADER_CODE);
        ram.write32(loadedImageAddr + UefiConstants.LI_OFF_IMAGE_DATA_TYPE, UefiConstants.EFI_LOADER_DATA);
        ram.write64(loadedImageAddr + UefiConstants.LI_OFF_UNLOAD, 0L);

        installProtocolInternal(rootImageHandle, UefiConstants.GUID_LOADED_IMAGE, loadedImageAddr);

        if (bootDevicePathBytes != null) {
            byte[] fullDp = concatDevicePaths(bootDevicePathBytes, filePathNode);
            long fullDpAddr = allocAndWriteBytes(fullDp);
            installProtocolInternal(rootImageHandle, UefiConstants.GUID_LOADED_IMAGE_DEVICE_PATH, fullDpAddr);
        }

        loadedImages.put(
            Long.valueOf(rootImageHandle),
            new LoadedImageEntry(
                rootImageHandle,
                loadedImageAddr,
                loaded.loadAddress,
                loaded.imageSize,
                loaded.entryPc,
                imgPages));

        // 10. Configure CPU for RV64GCV Supervisor-mode UEFI entry: a0 = ImageHandle, a1 = SystemTable.
        cpu.reset(loaded.entryPc);
        CsrFile csrs = cpu.getCsrs();
        csrs.setMisa(CsrFile.MISA_RV64GCV);
        try {
            csrs.write(CSR_SATP, 0L, 0L);
            csrs.write(CSR_MEDELEG, SMODE_MEDELEG, 0L);
            csrs.write(CSR_MIDELEG, SMODE_MIDELEG, 0L);
            csrs.write(CSR_MCOUNTEREN, SMODE_MCOUNTEREN, 0L);
        } catch (TrapException ignored) {}
        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.setHostSbiEnabled(true);
        cpu.setReg(RiscVCpu.REG_SP, initialStackTop);
        cpu.setReg(RiscVCpu.REG_RA, stubAddr(SVC_IMAGE_RETURN));
        cpu.setReg(RiscVCpu.REG_A0, rootImageHandle);
        cpu.setReg(RiscVCpu.REG_A1, systemTableAddr);
        cpu.flushTlb();
    }

    private void buildCoreTables() throws TrapException {
        // Boot Services table
        bootServicesAddr = allocFirmwareData(UefiConstants.SIZEOF_BOOT_SERVICES);
        ram.write64(bootServicesAddr + 0x00L, UefiConstants.EFI_BOOT_SERVICES_SIGNATURE);
        ram.write32(bootServicesAddr + 0x08L, UefiConstants.UEFI_REVISION);
        ram.write32(bootServicesAddr + 0x0CL, UefiConstants.SIZEOF_BOOT_SERVICES);
        for (int i = 0; i < 44; i++) {
            ram.write64(bootServicesAddr + 0x18L + (long) i * 8L, stubAddr(SVC_BS_BASE + i));
        }
        updateTableCrc32(bootServicesAddr, UefiConstants.SIZEOF_BOOT_SERVICES);

        // Runtime Services table
        runtimeServicesAddr = allocFirmwareData(UefiConstants.SIZEOF_RUNTIME_SERVICES);
        ram.write64(runtimeServicesAddr + 0x00L, UefiConstants.EFI_RUNTIME_SERVICES_SIGNATURE);
        ram.write32(runtimeServicesAddr + 0x08L, UefiConstants.UEFI_REVISION);
        ram.write32(runtimeServicesAddr + 0x0CL, UefiConstants.SIZEOF_RUNTIME_SERVICES);
        for (int i = 0; i < 14; i++) {
            ram.write64(runtimeServicesAddr + 0x18L + (long) i * 8L, stubAddr(SVC_RS_BASE + i));
        }
        updateTableCrc32(runtimeServicesAddr, UefiConstants.SIZEOF_RUNTIME_SERVICES);

        // ConOut & Mode
        conOutModeAddr = allocFirmwareData(UefiConstants.SIZEOF_SIMPLE_TEXT_OUTPUT_MODE);
        syncConOutMode();

        conOutAddr = allocFirmwareData(UefiConstants.SIZEOF_SIMPLE_TEXT_OUTPUT);
        ram.write64(conOutAddr + 0x00L, stubAddr(SVC_CONOUT_RESET));
        ram.write64(conOutAddr + 0x08L, stubAddr(SVC_CONOUT_OUTPUT_STRING));
        ram.write64(conOutAddr + 0x10L, stubAddr(SVC_CONOUT_TEST_STRING));
        ram.write64(conOutAddr + 0x18L, stubAddr(SVC_CONOUT_QUERY_MODE));
        ram.write64(conOutAddr + 0x20L, stubAddr(SVC_CONOUT_SET_MODE));
        ram.write64(conOutAddr + 0x28L, stubAddr(SVC_CONOUT_SET_ATTRIBUTE));
        ram.write64(conOutAddr + 0x30L, stubAddr(SVC_CONOUT_CLEAR_SCREEN));
        ram.write64(conOutAddr + 0x38L, stubAddr(SVC_CONOUT_SET_CURSOR_POS));
        ram.write64(conOutAddr + 0x40L, stubAddr(SVC_CONOUT_ENABLE_CURSOR));
        ram.write64(conOutAddr + 0x48L, conOutModeAddr);

        // ConIn + WaitForKey event + ConInEx
        waitForKeyEventId = nextEventId++;
        EventEntry waitKeyEv = new EventEntry(waitForKeyEventId, UefiConstants.EVT_NOTIFY_WAIT, 0L, 0L);
        waitKeyEv.isWaitForKey = true;
        events.put(Long.valueOf(waitForKeyEventId), waitKeyEv);

        conInAddr = allocFirmwareData(UefiConstants.SIZEOF_SIMPLE_TEXT_INPUT);
        ram.write64(conInAddr + 0x00L, stubAddr(SVC_CONIN_RESET));
        ram.write64(conInAddr + 0x08L, stubAddr(SVC_CONIN_READ_KEY));
        ram.write64(conInAddr + 0x10L, waitForKeyEventId);

        conInExAddr = allocFirmwareData(UefiConstants.SIZEOF_SIMPLE_TEXT_INPUT_EX);
        ram.write64(conInExAddr + 0x00L, stubAddr(SVC_CONINEX_RESET));
        ram.write64(conInExAddr + 0x08L, stubAddr(SVC_CONINEX_READ_KEY_EX));
        ram.write64(conInExAddr + 0x10L, waitForKeyEventId);
        ram.write64(conInExAddr + 0x18L, stubAddr(SVC_CONINEX_SET_STATE));
        ram.write64(conInExAddr + 0x20L, stubAddr(SVC_CONINEX_REG_NOTIFY));
        ram.write64(conInExAddr + 0x28L, stubAddr(SVC_CONINEX_UNREG_NOTIFY));

        long conInHandle = allocHandle();
        installProtocolInternal(conInHandle, UefiConstants.GUID_SIMPLE_TEXT_INPUT, conInAddr);
        installProtocolInternal(conInHandle, UefiConstants.GUID_SIMPLE_TEXT_INPUT_EX, conInExAddr);

        long conOutHandle = allocHandle();
        installProtocolInternal(conOutHandle, UefiConstants.GUID_SIMPLE_TEXT_OUTPUT, conOutAddr);
        if (framebuffer != null) {
            if (exposeGop) {
                installGraphicsOutputProtocol(conOutHandle);
            } else {
                // Still reserve framebuffer MMIO window in the UEFI memory map for DTB simple-framebuffer.
                memRegions.add(
                    new MemRegion(
                        framebuffer.getBaseAddress(),
                        FramebufferDevice.MAX_SIZE / UefiConstants.PAGE_SIZE,
                        UefiConstants.EFI_MEMORY_MAPPED_IO));
            }
        }

        // Configuration table array
        configTableAddr = allocFirmwareData(MAX_CONFIG_TABLES * UefiConstants.SIZEOF_CONFIG_TABLE_ENTRY);

        // Firmware vendor UTF-16LE string
        long vendorAddr = allocAndWriteUtf16("OC-RISC-V UEFI");

        // System Table
        systemTableAddr = allocFirmwareData(UefiConstants.SIZEOF_SYSTEM_TABLE);
        ram.write64(systemTableAddr + 0x00L, UefiConstants.EFI_SYSTEM_TABLE_SIGNATURE);
        ram.write32(systemTableAddr + 0x08L, UefiConstants.UEFI_REVISION);
        ram.write32(systemTableAddr + 0x0CL, UefiConstants.SIZEOF_SYSTEM_TABLE);
        ram.write64(systemTableAddr + 0x18L, vendorAddr);
        ram.write32(systemTableAddr + 0x20L, 0x0001_0000);
        ram.write64(systemTableAddr + 0x28L, conInHandle);
        ram.write64(systemTableAddr + 0x30L, conInAddr);
        ram.write64(systemTableAddr + 0x38L, conOutHandle);
        ram.write64(systemTableAddr + 0x40L, conOutAddr);
        ram.write64(systemTableAddr + 0x48L, conOutHandle);
        ram.write64(systemTableAddr + 0x50L, conOutAddr);
        ram.write64(systemTableAddr + 0x58L, runtimeServicesAddr);
        ram.write64(systemTableAddr + 0x60L, bootServicesAddr);
        syncConfigTableToRam();
    }

    private long registerDriveBlockIo(DriveDescriptor drive, BootCandidate bootCandidate) throws TrapException {
        byte[] diskDp = buildDiskDevicePath(drive.slotIndex);
        int wholeBlockSize = VirtioBlockDevice.SECTOR_SIZE; // 512B matches VirtIO-Blk & GPT LBAs
        long wholeBlocks = drive.backend.getSizeBytes() / wholeBlockSize;
        long wholeLastBlock = Math.max(0L, wholeBlocks - 1L);

        registerBlockIoHandle(
            drive.backend,
            drive.slotIndex + 1,
            drive.cdrom || drive.floppy,
            false,
            drive.backend.isReadOnly(),
            wholeBlockSize,
            wholeLastBlock,
            diskDp);

        long matchedBootPartHandle = 0L;
        try {
            ElToritoGptScanner.ScanResult scan = ElToritoGptScanner.scan(drive.backend);
            boolean isBootDrive = (bootCandidate != null && bootCandidate.drive == drive);
            for (int i = 0; i < scan.partitions.size(); i++) {
                ElToritoGptScanner.PartitionInfo p = scan.partitions.get(i);
                byte[] partNode = buildPartitionDevicePathNode(p);
                byte[] partDp = concatDevicePaths(diskDp, partNode);
                int partBlockSize = p.lbaBlockSize;
                long sliceLen = p.byteLength;
                if (p.scheme == ElToritoGptScanner.PartitionScheme.EL_TORITO
                    && (sliceLen % (long) partBlockSize) != 0L) {
                    if ((sliceLen % (long) ElToritoGptScanner.SECTOR_512) == 0L) {
                        partBlockSize = ElToritoGptScanner.SECTOR_512;
                    } else {
                        long aligned2048 = p.lbaCount * (long) ElToritoGptScanner.SECTOR_2048;
                        long avail = drive.backend.getSizeBytes() - p.byteOffset;
                        if (aligned2048 > 0L && aligned2048 <= avail) {
                            sliceLen = aligned2048;
                        } else {
                            partBlockSize = ElToritoGptScanner.SECTOR_512;
                        }
                    }
                }
                ElToritoGptScanner.SliceBlockBackend slice = new ElToritoGptScanner.SliceBlockBackend(
                    drive.backend,
                    p.byteOffset,
                    sliceLen,
                    drive.backend.isReadOnly() || p.scheme == ElToritoGptScanner.PartitionScheme.EL_TORITO);
                long partBlocks = (sliceLen + (long) partBlockSize - 1L) / (long) partBlockSize;
                long partLastBlock = Math.max(0L, partBlocks - 1L);
                long partHandle = registerBlockIoHandle(
                    slice,
                    drive.slotIndex + 1,
                    drive.cdrom,
                    true,
                    slice.isReadOnly(),
                    partBlockSize,
                    partLastBlock,
                    partDp);
                if (isBootDrive && bootCandidate.espPartition != null
                    && p.byteOffset == bootCandidate.espPartition.byteOffset
                    && p.byteLength == bootCandidate.espPartition.byteLength) {
                    matchedBootPartHandle = partHandle;
                }
            }
        } catch (IOException ignored) {}
        return matchedBootPartHandle;
    }

    private long registerBlockIoHandle(VirtioBlockDevice.BlockBackend backend, int mediaId, boolean removable,
        boolean logicalPartition, boolean readOnly, int blockSize, long lastBlock, byte[] dpBytes)
        throws TrapException {
        long handle = allocHandle();
        long mediaAddr = allocFirmwareData(UefiConstants.SIZEOF_BLOCK_IO_MEDIA);
        ram.write32(mediaAddr + 0x00L, mediaId);
        ram.write8(mediaAddr + 0x04L, removable ? 1 : 0);
        ram.write8(mediaAddr + 0x05L, 1); // MediaPresent
        ram.write8(mediaAddr + 0x06L, logicalPartition ? 1 : 0);
        ram.write8(mediaAddr + 0x07L, readOnly ? 1 : 0);
        ram.write8(mediaAddr + 0x08L, 0); // WriteCaching
        ram.write32(mediaAddr + 0x0CL, blockSize);
        ram.write32(mediaAddr + 0x10L, 1); // IoAlign
        ram.write64(mediaAddr + 0x18L, lastBlock);

        long protoAddr = allocFirmwareData(UefiConstants.SIZEOF_BLOCK_IO);
        ram.write64(protoAddr + 0x00L, 0x0001_0000L);
        ram.write64(protoAddr + 0x08L, mediaAddr);
        ram.write64(protoAddr + 0x10L, stubAddr(SVC_BLKIO_RESET));
        ram.write64(protoAddr + 0x18L, stubAddr(SVC_BLKIO_READ_BLOCKS));
        ram.write64(protoAddr + 0x20L, stubAddr(SVC_BLKIO_WRITE_BLOCKS));
        ram.write64(protoAddr + 0x28L, stubAddr(SVC_BLKIO_FLUSH_BLOCKS));

        long dpAddr = allocAndWriteBytes(dpBytes);
        installProtocolInternal(handle, UefiConstants.GUID_BLOCK_IO, protoAddr);
        installProtocolInternal(handle, UefiConstants.GUID_DEVICE_PATH, dpAddr);

        blockIoByProto.put(
            Long.valueOf(protoAddr),
            new BlockIoEntry(
                handle,
                protoAddr,
                mediaAddr,
                dpAddr,
                dpBytes,
                backend,
                mediaId,
                blockSize,
                lastBlock,
                logicalPartition));
        return handle;
    }

    private void emitPostBanner(List<DriveDescriptor> allDrives, BootCandidate bootCandidate) {
        if (uart == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("OC-RISC-V UEFI Firmware v1.0 (RV64GC / VirtIO-MMIO)\r\n");
        long activeMiB = ramSize / (1024L * 1024L);
        sb.append("Memory : ")
            .append(activeMiB)
            .append(" MiB RAM @ 0x")
            .append(Long.toHexString(ramBase))
            .append("\r\n");
        if (installedRamBytes > ramSize) {
            sb.append("WARNING: Installed RAM (")
                .append(installedRamBytes / (1024L * 1024L))
                .append(" MiB) clamped to ")
                .append(activeMiB)
                .append(" MiB by config/ocriscv.cfg (maxRamMiB)\r\n");
        }
        if (ramSize < RECOMMENDED_UEFI_RAM_BYTES) {
            sb.append("WARNING: Only ")
                .append(activeMiB)
                .append(" MiB RAM available; UEFI GRUB/Linux typically needs >= 64-256 MiB RAM.\r\n");
        }
        if (allDrives != null) {
            for (int i = 0; i < allDrives.size(); i++) {
                DriveDescriptor d = allDrives.get(i);
                if (d == null || d.backend == null) {
                    continue;
                }
                long mb = Math.max(1L, d.backend.getSizeBytes() / (1024L * 1024L));
                String kind = d.cdrom ? "[CD-ROM] " : (d.floppy ? "[FLOPPY] " : "[HDD]    ");
                if (d.scsi) {
                    sb.append("SCSI")
                        .append(d.scsiTarget)
                        .append(": ");
                } else {
                    sb.append("VirtIO")
                        .append(d.slotIndex)
                        .append(": ");
                }
                sb.append(kind)
                    .append(d.label)
                    .append(" (")
                    .append(mb)
                    .append(" MiB")
                    .append(d.backend.isReadOnly() ? ", RO)\r\n" : ", RW)\r\n");
            }
        }
        if (virtioNetEnabled) {
            byte[] mac = (virtioNetMac != null && virtioNetMac.length == 6) ? virtioNetMac
                : VirtioNetDevice.DEFAULT_MAC;
            sb.append(
                String.format(
                    "VirtIO-Net: eth0 (MAC %02x:%02x:%02x:%02x:%02x:%02x, OC Internet Card)\r\n",
                    mac[0] & 0xFF,
                    mac[1] & 0xFF,
                    mac[2] & 0xFF,
                    mac[3] & 0xFF,
                    mac[4] & 0xFF,
                    mac[5] & 0xFF));
        }
        if (framebuffer != null) {
            sb.append("Display: [T4 Screen] ")
                .append(framebuffer.getWidth())
                .append('x')
                .append(framebuffer.getHeight())
                .append(" 24-bit TrueColor (simplefb / ")
                .append(exposeGop ? "UEFI GOP" : "UEFI ConOut");
            if (virtioInputEnabled) {
                sb.append(" + VirtIO-Input");
            }
            if (virtioGpuEnabled) {
                sb.append(" + VirtIO-GPU");
            }
            sb.append(")\r\n");
        }
        sb.append("Booting UEFI: ")
            .append(bootCandidate.drive.label)
            .append(" -> ")
            .append(bootCandidate.efiPath)
            .append(" ...\r\n");
        emitAnsi(sb.toString());
    }

    // -------------------------------------------------------------------------
    // Memory Services
    // -------------------------------------------------------------------------

    private Action handleAllocatePages(RiscVCpu cpu) throws TrapException {
        int allocType = (int) cpu.getReg(RiscVCpu.REG_A0);
        int memType = (int) cpu.getReg(RiscVCpu.REG_A1);
        long pages = cpu.getReg(RiscVCpu.REG_A2);
        long memPtr = cpu.getReg(RiscVCpu.REG_A3);
        if (memPtr == 0L || pages <= 0L || memType < 0 || memType >= UefiConstants.EFI_MAX_MEMORY_TYPE) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long reqAddr = ram.read64(memPtr);
        long allocated = allocatePagesInternal(allocType, memType, pages, reqAddr);
        if (allocated == 0L) {
            return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
        }
        ram.write64(memPtr, allocated);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleFreePages(RiscVCpu cpu) {
        long addr = cpu.getReg(RiscVCpu.REG_A0);
        long pages = cpu.getReg(RiscVCpu.REG_A1);
        if (pages <= 0L || (addr & (UefiConstants.PAGE_SIZE - 1L)) != 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        boolean ok = freePagesInternal(addr, pages);
        return retVal(cpu, ok ? UefiConstants.EFI_SUCCESS : UefiConstants.EFI_NOT_FOUND);
    }

    private Action handleGetMemoryMap(RiscVCpu cpu) throws TrapException {
        long mapSizePtr = cpu.getReg(RiscVCpu.REG_A0);
        long mapPtr = cpu.getReg(RiscVCpu.REG_A1);
        long mapKeyPtr = cpu.getReg(RiscVCpu.REG_A2);
        long descSizePtr = cpu.getReg(RiscVCpu.REG_A3);
        long descVerPtr = cpu.getReg(RiscVCpu.REG_A4);

        if (mapSizePtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        coalesceRegions();
        long required = (long) memRegions.size() * UefiConstants.EFI_MEMORY_DESCRIPTOR_SIZE;
        long provided = ram.read64(mapSizePtr);
        ram.write64(mapSizePtr, required);
        if (descSizePtr != 0L) {
            ram.write64(descSizePtr, UefiConstants.EFI_MEMORY_DESCRIPTOR_SIZE);
        }
        if (descVerPtr != 0L) {
            ram.write32(descVerPtr, UefiConstants.EFI_MEMORY_DESCRIPTOR_VERSION);
        }
        if (provided < required || mapPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_BUFFER_TOO_SMALL);
        }
        if (mapKeyPtr != 0L) {
            ram.write64(mapKeyPtr, memoryMapKey);
        }
        for (int i = 0; i < memRegions.size(); i++) {
            MemRegion r = memRegions.get(i);
            long off = mapPtr + (long) i * UefiConstants.EFI_MEMORY_DESCRIPTOR_SIZE;
            boolean isRuntime = (r.type == UefiConstants.EFI_RUNTIME_SERVICES_CODE
                || r.type == UefiConstants.EFI_RUNTIME_SERVICES_DATA);
            long attr = UefiConstants.EFI_MEMORY_WB | (isRuntime ? UefiConstants.EFI_MEMORY_RUNTIME : 0L);
            ram.write32(off + 0x00L, r.type);
            ram.write32(off + 0x04L, 0);
            ram.write64(off + 0x08L, r.start);
            ram.write64(off + 0x10L, r.start);
            ram.write64(off + 0x18L, r.pages);
            ram.write64(off + 0x20L, attr);
            ram.write64(off + 0x28L, 0L);
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleAllocatePool(RiscVCpu cpu) throws TrapException {
        int poolType = (int) cpu.getReg(RiscVCpu.REG_A0);
        long size = cpu.getReg(RiscVCpu.REG_A1);
        long bufPtr = cpu.getReg(RiscVCpu.REG_A2);
        if (bufPtr == 0L || size < 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long addr = allocatePoolInternal(poolType, Math.max(8L, size));
        if (addr == 0L) {
            return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
        }
        ram.write64(bufPtr, addr);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleFreePool(RiscVCpu cpu) {
        long addr = cpu.getReg(RiscVCpu.REG_A0);
        if (addr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        PoolAlloc alloc = poolAllocs.remove(Long.valueOf(addr));
        if (alloc == null) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        if (alloc.pageBacked) {
            freePagesInternal(alloc.addr, alloc.pages);
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private long allocatePoolInternal(int poolType, long size) {
        int memType = (poolType >= 0 && poolType < UefiConstants.EFI_MAX_MEMORY_TYPE) ? poolType
            : UefiConstants.EFI_BOOT_SERVICES_DATA;
        // Small pool bump-slab inside EfiBootServicesData pages for <= 1024B allocations.
        if (size <= 1024L && memType == UefiConstants.EFI_BOOT_SERVICES_DATA) {
            int aligned = (int) alignUp(size, 16L);
            if (smallPoolPageAddr == 0L || smallPoolPageOffset + aligned > 65536) {
                long slab = allocatePagesInternal(
                    UefiConstants.ALLOCATE_ANY_PAGES,
                    UefiConstants.EFI_BOOT_SERVICES_DATA,
                    16L,
                    0L);
                if (slab == 0L) {
                    return 0L;
                }
                smallPoolPageAddr = slab;
                smallPoolPageOffset = 0;
            }
            long addr = smallPoolPageAddr + smallPoolPageOffset;
            smallPoolPageOffset += aligned;
            poolAllocs.put(Long.valueOf(addr), new PoolAlloc(addr, 0L, false));
            return addr;
        }
        long pages = alignUp(size, UefiConstants.PAGE_SIZE) / UefiConstants.PAGE_SIZE;
        long addr = allocatePagesInternal(UefiConstants.ALLOCATE_ANY_PAGES, memType, pages, 0L);
        if (addr == 0L) {
            return 0L;
        }
        poolAllocs.put(Long.valueOf(addr), new PoolAlloc(addr, pages, true));
        return addr;
    }

    long allocatePagesInternal(int allocType, int memType, long pages, long reqAddr) {
        if (pages <= 0L) {
            return 0L;
        }
        long bytes = pages * UefiConstants.PAGE_SIZE;
        if (allocType == UefiConstants.ALLOCATE_ADDRESS) {
            if ((reqAddr & (UefiConstants.PAGE_SIZE - 1L)) != 0L) {
                return 0L;
            }
            for (int i = 0; i < memRegions.size(); i++) {
                MemRegion r = memRegions.get(i);
                if (r.type == UefiConstants.EFI_CONVENTIONAL_MEMORY && reqAddr >= r.start
                    && reqAddr + bytes <= r.end()) {
                    splitAndAssign(i, reqAddr, pages, memType);
                    return reqAddr;
                }
            }
            return 0L;
        }

        // Top-down search for ALLOCATE_ANY_PAGES and ALLOCATE_MAX_ADDRESS (keeps low 2 MiB-aligned region clean!).
        long maxEndExclusive = (allocType == UefiConstants.ALLOCATE_MAX_ADDRESS)
            ? alignDown(reqAddr + 1L, UefiConstants.PAGE_SIZE)
            : ramEnd;
        if (allocType == UefiConstants.ALLOCATE_MAX_ADDRESS && (reqAddr == -1L || reqAddr >= ramEnd - 1L)) {
            maxEndExclusive = ramEnd;
        }

        for (int i = memRegions.size() - 1; i >= 0; i--) {
            MemRegion r = memRegions.get(i);
            if (r.type != UefiConstants.EFI_CONVENTIONAL_MEMORY) {
                continue;
            }
            long availEnd = Math.min(r.end(), maxEndExclusive);
            if (availEnd - r.start >= bytes) {
                long chosenStart = availEnd - bytes;
                splitAndAssign(i, chosenStart, pages, memType);
                return chosenStart;
            }
        }
        return 0L;
    }

    private void splitAndAssign(int idx, long allocStart, long allocPages, int newType) {
        MemRegion r = memRegions.remove(idx);
        long allocEnd = allocStart + allocPages * UefiConstants.PAGE_SIZE;
        int insertAt = idx;
        if (allocStart > r.start) {
            memRegions
                .add(insertAt++, new MemRegion(r.start, (allocStart - r.start) / UefiConstants.PAGE_SIZE, r.type));
        }
        memRegions.add(insertAt++, new MemRegion(allocStart, allocPages, newType));
        if (allocEnd < r.end()) {
            memRegions.add(insertAt, new MemRegion(allocEnd, (r.end() - allocEnd) / UefiConstants.PAGE_SIZE, r.type));
        }
        memoryMapKey++;
        try {
            ram.zeroBytes(allocStart, (int) Math.min(allocPages * UefiConstants.PAGE_SIZE, Integer.MAX_VALUE));
        } catch (TrapException ignored) {}
    }

    private boolean freePagesInternal(long addr, long pages) {
        long end = addr + pages * UefiConstants.PAGE_SIZE;
        boolean changed = false;
        for (int i = 0; i < memRegions.size(); i++) {
            MemRegion r = memRegions.get(i);
            if (r.end() <= addr || r.start >= end) {
                continue;
            }
            if (r.type == UefiConstants.EFI_CONVENTIONAL_MEMORY || r.type == UefiConstants.EFI_RESERVED_MEMORY_TYPE
                || r.type == UefiConstants.EFI_RUNTIME_SERVICES_CODE
                || r.type == UefiConstants.EFI_RUNTIME_SERVICES_DATA) {
                continue;
            }
            long overlapStart = Math.max(r.start, addr);
            long overlapEnd = Math.min(r.end(), end);
            long overlapPages = (overlapEnd - overlapStart) / UefiConstants.PAGE_SIZE;
            if (overlapPages > 0L) {
                splitAndAssign(i, overlapStart, overlapPages, UefiConstants.EFI_CONVENTIONAL_MEMORY);
                changed = true;
            }
        }
        if (changed) {
            coalesceRegions();
        }
        return changed;
    }

    private void coalesceRegions() {
        Collections.sort(memRegions, new Comparator<MemRegion>() {

            @Override
            public int compare(MemRegion a, MemRegion b) {
                return Long.compareUnsigned(a.start, b.start);
            }
        });
        for (int i = 0; i + 1 < memRegions.size();) {
            MemRegion a = memRegions.get(i);
            MemRegion b = memRegions.get(i + 1);
            if (a.type == b.type && a.end() == b.start) {
                a.pages += b.pages;
                memRegions.remove(i + 1);
            } else {
                i++;
            }
        }
    }

    // -------------------------------------------------------------------------
    // Events & Timers
    // -------------------------------------------------------------------------

    private Action handleCreateEvent(RiscVCpu cpu, boolean extended) throws TrapException {
        int type = (int) cpu.getReg(RiscVCpu.REG_A0);
        long notifyFn = cpu.getReg(RiscVCpu.REG_A2);
        long notifyCtx = cpu.getReg(RiscVCpu.REG_A3);
        long eventPtr = extended ? cpu.getReg(RiscVCpu.REG_A5) : cpu.getReg(RiscVCpu.REG_A4);
        if (eventPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long id = nextEventId++;
        events.put(Long.valueOf(id), new EventEntry(id, type, notifyFn, notifyCtx));
        ram.write64(eventPtr, id);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleSetTimer(RiscVCpu cpu) {
        long eventId = cpu.getReg(RiscVCpu.REG_A0);
        int delayType = (int) cpu.getReg(RiscVCpu.REG_A1);
        long triggerTime100ns = cpu.getReg(RiscVCpu.REG_A2);
        EventEntry ev = events.get(Long.valueOf(eventId));
        if (ev == null) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long now = (clint != null) ? clint.getMtime() : 0L; // 10 MHz == 100 ns/tick!
        ev.timerMode = delayType;
        ev.signaled = false;
        if (delayType == UefiConstants.TIMER_CANCEL) {
            ev.timerDeadlineTicks = 0L;
            ev.timerPeriodTicks = 0L;
        } else if (delayType == UefiConstants.TIMER_PERIODIC) {
            ev.timerPeriodTicks = Math.max(1L, triggerTime100ns);
            ev.timerDeadlineTicks = now + ev.timerPeriodTicks;
        } else if (delayType == UefiConstants.TIMER_RELATIVE) {
            ev.timerPeriodTicks = 0L;
            ev.timerDeadlineTicks = now + Math.max(0L, triggerTime100ns);
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleSignalEvent(RiscVCpu cpu) {
        EventEntry ev = events.get(Long.valueOf(cpu.getReg(RiscVCpu.REG_A0)));
        if (ev == null) return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        ev.signaled = true;
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleCloseEvent(RiscVCpu cpu) {
        events.remove(Long.valueOf(cpu.getReg(RiscVCpu.REG_A0)));
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleCheckEvent(RiscVCpu cpu) {
        EventEntry ev = events.get(Long.valueOf(cpu.getReg(RiscVCpu.REG_A0)));
        if (ev == null) return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        if (pollEventSignaled(ev)) {
            ev.signaled = false;
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        }
        return retVal(cpu, UefiConstants.EFI_NOT_READY);
    }

    private Action handleWaitForEvent(RiscVCpu cpu) throws TrapException {
        long count = cpu.getReg(RiscVCpu.REG_A0);
        long eventsPtr = cpu.getReg(RiscVCpu.REG_A1);
        long indexPtr = cpu.getReg(RiscVCpu.REG_A2);
        if (count <= 0L || count > 64L || eventsPtr == 0L || indexPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        for (int i = 0; i < (int) count; i++) {
            long evId = ram.read64(eventsPtr + (long) i * 8L);
            EventEntry ev = events.get(Long.valueOf(evId));
            if (ev != null && pollEventSignaled(ev)) {
                ev.signaled = false;
                ram.write64(indexPtr, i);
                return retVal(cpu, UefiConstants.EFI_SUCCESS);
            }
        }
        // None ready yet: yield cleanly (do NOT advance PC past ecall) so the scheduler ticks CLINT,
        // flushes the OC GPU console, and drains keyboard signals before re-evaluating WaitForEvent!
        return Action.YIELD_WFI;
    }

    private boolean pollEventSignaled(EventEntry ev) {
        if (ev.isWaitForKey) {
            pumpUartRxToKeys();
            return !keyQueue.isEmpty();
        }
        if (ev.signaled) {
            return true;
        }
        if (ev.timerMode == UefiConstants.TIMER_RELATIVE || ev.timerMode == UefiConstants.TIMER_PERIODIC) {
            long now = (clint != null) ? clint.getMtime() : 0L;
            if (now >= ev.timerDeadlineTicks) {
                if (ev.timerMode == UefiConstants.TIMER_PERIODIC && ev.timerPeriodTicks > 0L) {
                    ev.timerDeadlineTicks = now + ev.timerPeriodTicks;
                } else {
                    ev.timerMode = UefiConstants.TIMER_CANCEL;
                }
                return true;
            }
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Handle & Protocol Database
    // -------------------------------------------------------------------------

    private long allocHandle() {
        long h = nextHandleId;
        nextHandleId += 8L;
        handles.put(Long.valueOf(h), new LinkedHashMap<UefiConstants.Guid, Long>());
        return h;
    }

    private void installProtocolInternal(long handle, UefiConstants.Guid guid, long ifaceAddr) {
        LinkedHashMap<UefiConstants.Guid, Long> map = handles.get(Long.valueOf(handle));
        if (map == null) {
            map = new LinkedHashMap<UefiConstants.Guid, Long>();
            handles.put(Long.valueOf(handle), map);
        }
        map.put(guid, Long.valueOf(ifaceAddr));
    }

    private Action handleInstallProtocol(RiscVCpu cpu) throws TrapException {
        long handlePtr = cpu.getReg(RiscVCpu.REG_A0);
        long guidPtr = cpu.getReg(RiscVCpu.REG_A1);
        long iface = cpu.getReg(RiscVCpu.REG_A3);
        if (handlePtr == 0L || guidPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        UefiConstants.Guid guid = readGuid(guidPtr);
        long handle = ram.read64(handlePtr);
        if (handle == 0L) {
            handle = allocHandle();
            ram.write64(handlePtr, handle);
        }
        installProtocolInternal(handle, guid, iface);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleReinstallProtocol(RiscVCpu cpu) throws TrapException {
        long handle = cpu.getReg(RiscVCpu.REG_A0);
        long guidPtr = cpu.getReg(RiscVCpu.REG_A1);
        long newIface = cpu.getReg(RiscVCpu.REG_A3);
        if (handle == 0L || guidPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        installProtocolInternal(handle, readGuid(guidPtr), newIface);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleUninstallProtocol(RiscVCpu cpu) throws TrapException {
        long handle = cpu.getReg(RiscVCpu.REG_A0);
        long guidPtr = cpu.getReg(RiscVCpu.REG_A1);
        LinkedHashMap<UefiConstants.Guid, Long> map = handles.get(Long.valueOf(handle));
        if (map == null || guidPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_NOT_FOUND);
        }
        UefiConstants.Guid guid = readGuid(guidPtr);
        if (map.remove(guid) == null) {
            return retVal(cpu, UefiConstants.EFI_NOT_FOUND);
        }
        if (map.isEmpty()) {
            handles.remove(Long.valueOf(handle));
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleInstallMultipleProtocols(RiscVCpu cpu) throws TrapException {
        long handlePtr = cpu.getReg(RiscVCpu.REG_A0);
        if (handlePtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long handle = ram.read64(handlePtr);
        if (handle == 0L) {
            handle = allocHandle();
            ram.write64(handlePtr, handle);
        }
        int argIdx = 1;
        while (argIdx < 64) {
            long guidPtr = readVarArg(cpu, argIdx++);
            if (guidPtr == 0L) {
                break;
            }
            long iface = readVarArg(cpu, argIdx++);
            installProtocolInternal(handle, readGuid(guidPtr), iface);
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleUninstallMultipleProtocols(RiscVCpu cpu) throws TrapException {
        long handle = cpu.getReg(RiscVCpu.REG_A0);
        LinkedHashMap<UefiConstants.Guid, Long> map = handles.get(Long.valueOf(handle));
        if (map == null) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        int argIdx = 1;
        while (argIdx < 64) {
            long guidPtr = readVarArg(cpu, argIdx++);
            if (guidPtr == 0L) {
                break;
            }
            argIdx++; // skip interface ptr
            map.remove(readGuid(guidPtr));
        }
        if (map.isEmpty()) {
            handles.remove(Long.valueOf(handle));
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleHandleProtocol(RiscVCpu cpu) throws TrapException {
        long handle = cpu.getReg(RiscVCpu.REG_A0);
        long guidPtr = cpu.getReg(RiscVCpu.REG_A1);
        long outPtr = cpu.getReg(RiscVCpu.REG_A2);
        return lookupProtocolOnHandle(cpu, handle, guidPtr, outPtr);
    }

    private Action handleOpenProtocol(RiscVCpu cpu) throws TrapException {
        long handle = cpu.getReg(RiscVCpu.REG_A0);
        long guidPtr = cpu.getReg(RiscVCpu.REG_A1);
        long outPtr = cpu.getReg(RiscVCpu.REG_A2);
        // EFI_OPEN_PROTOCOL_TEST_PROTOCOL (0x04) allows outPtr == 0.
        int attrs = (int) cpu.getReg(RiscVCpu.REG_A5);
        if (guidPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        LinkedHashMap<UefiConstants.Guid, Long> map = handles.get(Long.valueOf(handle));
        if (map == null) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        Long iface = map.get(readGuid(guidPtr));
        if (iface == null) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        if ((attrs & 0x04) == 0 && outPtr != 0L) {
            ram.write64(outPtr, iface.longValue());
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action lookupProtocolOnHandle(RiscVCpu cpu, long handle, long guidPtr, long outPtr) throws TrapException {
        if (guidPtr == 0L || outPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        LinkedHashMap<UefiConstants.Guid, Long> map = handles.get(Long.valueOf(handle));
        if (map == null) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        Long iface = map.get(readGuid(guidPtr));
        if (iface == null) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        ram.write64(outPtr, iface.longValue());
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleProtocolsPerHandle(RiscVCpu cpu) throws TrapException {
        long handle = cpu.getReg(RiscVCpu.REG_A0);
        long bufPtrPtr = cpu.getReg(RiscVCpu.REG_A1);
        long countPtr = cpu.getReg(RiscVCpu.REG_A2);
        LinkedHashMap<UefiConstants.Guid, Long> map = handles.get(Long.valueOf(handle));
        if (map == null || bufPtrPtr == 0L || countPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        int n = map.size();
        long arrayAddr = allocatePoolInternal(UefiConstants.EFI_BOOT_SERVICES_DATA, Math.max(8L, (long) n * 24L));
        if (arrayAddr == 0L) {
            return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
        }
        long guidDataBase = arrayAddr + (long) n * 8L;
        int idx = 0;
        for (UefiConstants.Guid g : map.keySet()) {
            long gAddr = guidDataBase + (long) idx * 16L;
            ram.writeBytes(gAddr, g.bytes);
            ram.write64(arrayAddr + (long) idx * 8L, gAddr);
            idx++;
        }
        ram.write64(bufPtrPtr, arrayAddr);
        ram.write64(countPtr, n);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private List<Long> findHandlesMatching(int searchType, long guidPtr) throws TrapException {
        List<Long> matches = new ArrayList<Long>();
        if (searchType == UefiConstants.LOCATE_ALL_HANDLES) {
            matches.addAll(handles.keySet());
        } else if (searchType == UefiConstants.LOCATE_BY_PROTOCOL) {
            if (guidPtr == 0L) {
                return matches;
            }
            UefiConstants.Guid target = readGuid(guidPtr);
            for (Map.Entry<Long, LinkedHashMap<UefiConstants.Guid, Long>> entry : handles.entrySet()) {
                if (entry.getValue()
                    .containsKey(target)) {
                    matches.add(entry.getKey());
                }
            }
        }
        return matches;
    }

    private Action handleLocateHandle(RiscVCpu cpu) throws TrapException {
        int searchType = (int) cpu.getReg(RiscVCpu.REG_A0);
        long guidPtr = cpu.getReg(RiscVCpu.REG_A1);
        long bufSizePtr = cpu.getReg(RiscVCpu.REG_A3);
        long bufPtr = cpu.getReg(RiscVCpu.REG_A4);
        if (bufSizePtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        List<Long> matches = findHandlesMatching(searchType, guidPtr);
        if (matches.isEmpty()) {
            ram.write64(bufSizePtr, 0L);
            return retVal(cpu, UefiConstants.EFI_NOT_FOUND);
        }
        long required = (long) matches.size() * 8L;
        long provided = ram.read64(bufSizePtr);
        ram.write64(bufSizePtr, required);
        if (provided < required || bufPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_BUFFER_TOO_SMALL);
        }
        for (int i = 0; i < matches.size(); i++) {
            ram.write64(
                bufPtr + (long) i * 8L,
                matches.get(i)
                    .longValue());
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleLocateHandleBuffer(RiscVCpu cpu) throws TrapException {
        int searchType = (int) cpu.getReg(RiscVCpu.REG_A0);
        long guidPtr = cpu.getReg(RiscVCpu.REG_A1);
        long countPtr = cpu.getReg(RiscVCpu.REG_A3);
        long bufPtrPtr = cpu.getReg(RiscVCpu.REG_A4);
        if (countPtr == 0L || bufPtrPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        List<Long> matches = findHandlesMatching(searchType, guidPtr);
        if (matches.isEmpty()) {
            ram.write64(countPtr, 0L);
            ram.write64(bufPtrPtr, 0L);
            return retVal(cpu, UefiConstants.EFI_NOT_FOUND);
        }
        long arrayAddr = allocatePoolInternal(UefiConstants.EFI_BOOT_SERVICES_DATA, (long) matches.size() * 8L);
        if (arrayAddr == 0L) {
            return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
        }
        for (int i = 0; i < matches.size(); i++) {
            ram.write64(
                arrayAddr + (long) i * 8L,
                matches.get(i)
                    .longValue());
        }
        ram.write64(countPtr, matches.size());
        ram.write64(bufPtrPtr, arrayAddr);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleLocateProtocol(RiscVCpu cpu) throws TrapException {
        long guidPtr = cpu.getReg(RiscVCpu.REG_A0);
        long outPtr = cpu.getReg(RiscVCpu.REG_A2);
        if (guidPtr == 0L || outPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        UefiConstants.Guid target = readGuid(guidPtr);
        for (LinkedHashMap<UefiConstants.Guid, Long> map : handles.values()) {
            Long iface = map.get(target);
            if (iface != null) {
                ram.write64(outPtr, iface.longValue());
                return retVal(cpu, UefiConstants.EFI_SUCCESS);
            }
        }
        ram.write64(outPtr, 0L);
        return retVal(cpu, UefiConstants.EFI_NOT_FOUND);
    }

    private Action handleLocateDevicePath(RiscVCpu cpu) throws TrapException {
        long guidPtr = cpu.getReg(RiscVCpu.REG_A0);
        long dpPtrPtr = cpu.getReg(RiscVCpu.REG_A1);
        long outHandlePtr = cpu.getReg(RiscVCpu.REG_A2);
        if (guidPtr == 0L || dpPtrPtr == 0L || outHandlePtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long dpAddr = ram.read64(dpPtrPtr);
        if (dpAddr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        UefiConstants.Guid target = readGuid(guidPtr);
        byte[] targetDp = readDevicePathPrefixBytes(dpAddr);

        long bestHandle = 0L;
        int bestMatchLen = -1;
        for (Map.Entry<Long, LinkedHashMap<UefiConstants.Guid, Long>> entry : handles.entrySet()) {
            LinkedHashMap<UefiConstants.Guid, Long> protoMap = entry.getValue();
            if (!protoMap.containsKey(target)) {
                continue;
            }
            Long handleDpAddr = protoMap.get(UefiConstants.GUID_DEVICE_PATH);
            if (handleDpAddr == null || handleDpAddr.longValue() == 0L) {
                continue;
            }
            byte[] candDp = readDevicePathPrefixBytes(handleDpAddr.longValue());
            if (candDp.length <= targetDp.length && candDp.length > bestMatchLen && startsWithBytes(targetDp, candDp)) {
                bestMatchLen = candDp.length;
                bestHandle = entry.getKey()
                    .longValue();
            }
        }
        if (bestHandle == 0L) {
            return retVal(cpu, UefiConstants.EFI_NOT_FOUND);
        }
        ram.write64(dpPtrPtr, dpAddr + bestMatchLen);
        ram.write64(outHandlePtr, bestHandle);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleInstallConfigTable(RiscVCpu cpu) throws TrapException {
        long guidPtr = cpu.getReg(RiscVCpu.REG_A0);
        long tablePtr = cpu.getReg(RiscVCpu.REG_A1);
        if (guidPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        UefiConstants.Guid guid = readGuid(guidPtr);
        if (tablePtr == 0L) {
            if (configTables.remove(guid) == null) {
                return retVal(cpu, UefiConstants.EFI_NOT_FOUND);
            }
        } else {
            if (!configTables.containsKey(guid) && configTables.size() >= MAX_CONFIG_TABLES) {
                return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
            }
            configTables.put(guid, Long.valueOf(tablePtr));
        }
        syncConfigTableToRam();
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private void syncConfigTableToRam() throws TrapException {
        int idx = 0;
        for (Map.Entry<UefiConstants.Guid, Long> entry : configTables.entrySet()) {
            long off = configTableAddr + (long) idx * UefiConstants.SIZEOF_CONFIG_TABLE_ENTRY;
            ram.writeBytes(off, entry.getKey().bytes);
            ram.write64(
                off + 16L,
                entry.getValue()
                    .longValue());
            idx++;
        }
        ram.write64(systemTableAddr + 0x68L, idx);
        ram.write64(systemTableAddr + 0x70L, configTableAddr);
        updateTableCrc32(systemTableAddr, UefiConstants.SIZEOF_SYSTEM_TABLE);
    }

    // -------------------------------------------------------------------------
    // Image Services: LoadImage / StartImage / Exit / UnloadImage / ExitBootServices
    // -------------------------------------------------------------------------

    private Action handleLoadImage(RiscVCpu cpu) throws TrapException {
        long parentHandle = cpu.getReg(RiscVCpu.REG_A1);
        long devPathPtr = cpu.getReg(RiscVCpu.REG_A2);
        long sourceBuf = cpu.getReg(RiscVCpu.REG_A3);
        long sourceSize = cpu.getReg(RiscVCpu.REG_A4);
        long outImageHandlePtr = cpu.getReg(RiscVCpu.REG_A5);

        if (outImageHandlePtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        if (sourceBuf == 0L || sourceSize <= 0L || sourceSize > ramSize) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }

        byte[] peBytes = ram.readBytes(sourceBuf, (int) sourceSize);
        if (!Pe32PlusLoader.isRiscV64Pe(peBytes)) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }

        Pe32PlusLoader.PeHeaderInfo peInfo;
        try {
            peInfo = Pe32PlusLoader.inspect(peBytes);
        } catch (IllegalArgumentException e) {
            return retVal(cpu, UefiConstants.EFI_LOAD_ERROR);
        }

        long pages = alignUp(peInfo.sizeOfImage, UefiConstants.PAGE_SIZE) / UefiConstants.PAGE_SIZE;
        long loadAddr = allocatePagesInternal(
            UefiConstants.ALLOCATE_ANY_PAGES,
            UefiConstants.EFI_LOADER_CODE,
            pages,
            0L);
        if (loadAddr == 0L) {
            return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
        }

        Pe32PlusLoader.LoadedPe loaded;
        try {
            loaded = Pe32PlusLoader.load(peBytes, ram, loadAddr);
        } catch (IllegalArgumentException e) {
            freePagesInternal(loadAddr, pages);
            return retVal(cpu, UefiConstants.EFI_LOAD_ERROR);
        }

        long childHandle = allocHandle();
        long liAddr = allocatePoolInternal(UefiConstants.EFI_BOOT_SERVICES_DATA, UefiConstants.SIZEOF_LOADED_IMAGE);
        if (liAddr == 0L) {
            freePagesInternal(loadAddr, pages);
            return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
        }
        ram.zeroBytes(liAddr, UefiConstants.SIZEOF_LOADED_IMAGE);
        ram.write32(liAddr + UefiConstants.LI_OFF_REVISION, 0x1000);
        ram.write64(liAddr + UefiConstants.LI_OFF_PARENT_HANDLE, parentHandle);
        ram.write64(liAddr + UefiConstants.LI_OFF_SYSTEM_TABLE, systemTableAddr);
        ram.write64(liAddr + UefiConstants.LI_OFF_DEVICE_HANDLE, 0L);
        ram.write64(liAddr + UefiConstants.LI_OFF_FILE_PATH, devPathPtr);
        ram.write64(liAddr + UefiConstants.LI_OFF_IMAGE_BASE, loaded.loadAddress);
        ram.write64(liAddr + UefiConstants.LI_OFF_IMAGE_SIZE, loaded.imageSize);
        ram.write32(liAddr + UefiConstants.LI_OFF_IMAGE_CODE_TYPE, UefiConstants.EFI_LOADER_CODE);
        ram.write32(liAddr + UefiConstants.LI_OFF_IMAGE_DATA_TYPE, UefiConstants.EFI_LOADER_DATA);

        installProtocolInternal(childHandle, UefiConstants.GUID_LOADED_IMAGE, liAddr);
        if (devPathPtr != 0L) {
            installProtocolInternal(childHandle, UefiConstants.GUID_LOADED_IMAGE_DEVICE_PATH, devPathPtr);
        }
        loadedImages.put(
            Long.valueOf(childHandle),
            new LoadedImageEntry(childHandle, liAddr, loaded.loadAddress, loaded.imageSize, loaded.entryPc, pages));

        ram.write64(outImageHandlePtr, childHandle);
        cpu.flushTlb();
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleStartImage(RiscVCpu cpu) {
        long imageHandle = cpu.getReg(RiscVCpu.REG_A0);
        long exitDataSizePtr = cpu.getReg(RiscVCpu.REG_A1);
        long exitDataPtr = cpu.getReg(RiscVCpu.REG_A2);
        LoadedImageEntry entry = loadedImages.get(Long.valueOf(imageHandle));
        if (entry == null) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }

        // For Live ISO boots (no root=), ensure console=hvc0 and virtio_console,virtio_scsi,sr_mod
        // are present in LoadOptions so fresh installs get /dev/hvc0 live sizing and /dev/sr0.
        maybePatchLiveIsoLoadOptions(entry);

        // Save caller frame (ra = caller return address, sp, callee-saved s0..s11).
        StartImageFrame frame = new StartImageFrame(
            cpu.getReg(RiscVCpu.REG_RA),
            cpu.getReg(RiscVCpu.REG_SP),
            exitDataSizePtr,
            exitDataPtr,
            imageHandle);
        saveCalleeRegs(cpu, frame.savedS);
        callStack.add(frame);

        // Jump straight into child PE32+ entry point (do NOT advance PC past ecall!).
        cpu.setReg(RiscVCpu.REG_A0, imageHandle);
        cpu.setReg(RiscVCpu.REG_A1, systemTableAddr);
        cpu.setReg(RiscVCpu.REG_RA, stubAddr(SVC_IMAGE_RETURN));
        cpu.setPc(entry.entryPc);
        cpu.flushTlb();
        return Action.CONTINUE;
    }

    private void maybePatchLiveIsoLoadOptions(LoadedImageEntry entry) {
        if (entry == null || entry.loadedImageAddr == 0L) {
            return;
        }
        try {
            int optsSize = ram.read32(entry.loadedImageAddr + UefiConstants.LI_OFF_LOAD_OPTIONS_SIZE);
            long optsPtr = ram.read64(entry.loadedImageAddr + UefiConstants.LI_OFF_LOAD_OPTIONS);
            if (optsPtr == 0L || optsSize < 2 || optsSize > 65536) {
                return;
            }
            int byteLen = optsSize & ~1;
            byte[] rawBytes = ram.readBytes(optsPtr, byteLen);
            int charCount = byteLen / 2;
            while (charCount > 0 && rawBytes[(charCount - 1) * 2] == 0 && rawBytes[(charCount - 1) * 2 + 1] == 0) {
                charCount--;
            }
            if (charCount == 0) {
                return;
            }
            StringBuilder sb = new StringBuilder(charCount);
            for (int i = 0; i < charCount; i++) {
                int ch = (rawBytes[i * 2] & 0xFF) | ((rawBytes[i * 2 + 1] & 0xFF) << 8);
                if (ch == 0) {
                    break;
                }
                sb.append((char) ch);
            }
            String original = sb.toString();
            String patched = patchLiveIsoLoadOptions(original, this.fdtVirtioConsoleEnabled);
            if (patched == null || patched.equals(original)) {
                return;
            }
            byte[] patchedUtf16 = new byte[(patched.length() + 1) * 2];
            for (int i = 0; i < patched.length(); i++) {
                char c = patched.charAt(i);
                patchedUtf16[i * 2] = (byte) (c & 0xFF);
                patchedUtf16[i * 2 + 1] = (byte) ((c >>> 8) & 0xFF);
            }
            long newPtr = allocatePoolInternal(UefiConstants.EFI_LOADER_DATA, patchedUtf16.length);
            if (newPtr == 0L) {
                return;
            }
            ram.writeBytes(newPtr, patchedUtf16);
            ram.write32(entry.loadedImageAddr + UefiConstants.LI_OFF_LOAD_OPTIONS_SIZE, patchedUtf16.length);
            ram.write64(entry.loadedImageAddr + UefiConstants.LI_OFF_LOAD_OPTIONS, newPtr);
        } catch (TrapException ignored) {
            // Invalid guest LoadOptions pointer; leave untouched.
        }
    }

    /**
     * Patches UEFI {@code LoadedImage.LoadOptions} for Live ISO Linux kernel boots (where GRUB2
     * passes Linux kernel args like {@code modules=} or {@code console=ttyS0}/{@code console=hvc0}
     * without {@code root=}): ensures {@code virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs}
     * are present in {@code modules=} and, when VirtIO-Console is exposed, keeps a built-in
     * {@code console=ttyS0} preceding {@code console=hvc0} ({@code console=ttyS0 console=hvc0}).
     * Keeping built-in {@code ttyS0} first guarantees {@code kernel_init_freeable()} opens
     * {@code /dev/console} (valid PID 1 fd 0/1/2 so Alpine initramfs {@code apk} post-install
     * scripts and recovery shells succeed and {@code setup-disk} writes a valid {@code --unit=0}),
     * while trailing {@code console=hvc0} selects VirtIO-Console for {@code switch_root -c /dev/hvc0}
     * and live {@code TIOCGWINSZ}/{@code SIGWINCH}. Leaves installed HDD command lines specifying
     * {@code root=} and non-Linux EFI options completely untouched.
     */
    public static String patchLiveIsoLoadOptions(String rawOptions) {
        return patchLiveIsoLoadOptions(rawOptions, true);
    }

    /**
     * Variant of {@link #patchLiveIsoLoadOptions(String)} gated on whether a VirtIO-Console
     * ({@code /dev/hvc0}) device is exposed in the guest DTB. When {@code virtioConsoleEnabled}
     * is {@code false}, {@code console=hvc0} is not injected so Linux continues using DTB
     * {@code /chosen/stdout-path} ({@code ttyS0}).
     */
    public static String patchLiveIsoLoadOptions(String rawOptions, boolean virtioConsoleEnabled) {
        if (rawOptions == null || rawOptions.isEmpty()) {
            return rawOptions;
        }
        List<String> tokens = splitWhitespaceTokens(rawOptions);
        if (tokens.isEmpty()) {
            return rawOptions;
        }

        boolean hasRoot = false;
        boolean hasModules = false;
        boolean hasConsoleTtyS0 = false;
        boolean hasConsoleHvc0 = false;
        int firstHvc0Idx = -1;
        int lastTtyS0Idx = -1;

        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (tok.startsWith("root=")) {
                hasRoot = true;
                break;
            }
            if (tok.startsWith("modules=")) {
                hasModules = true;
            }
            if (tok.startsWith("console=")) {
                if ("console=ttyS0".equals(tok) || tok.startsWith("console=ttyS0,")) {
                    hasConsoleTtyS0 = true;
                    lastTtyS0Idx = i;
                } else if ("console=hvc0".equals(tok) || tok.startsWith("console=hvc0,")) {
                    hasConsoleHvc0 = true;
                    if (firstHvc0Idx < 0) {
                        firstHvc0Idx = i;
                    }
                }
            }
        }

        if (hasRoot || (!hasModules && !hasConsoleTtyS0 && !hasConsoleHvc0)) {
            return rawOptions;
        }
        if (!virtioConsoleEnabled && !hasModules) {
            return rawOptions;
        }

        boolean changed = false;
        boolean reorderHvcAfterTtyS0 = virtioConsoleEnabled && hasConsoleHvc0
            && hasConsoleTtyS0
            && firstHvc0Idx < lastTtyS0Idx;
        List<String> deferredHvcTokens = reorderHvcAfterTtyS0 ? new ArrayList<String>(1) : null;
        boolean insertedTtyS0BeforeHvc = false;
        List<String> out = new ArrayList<String>(tokens.size() + 2);
        for (int i = 0; i < tokens.size(); i++) {
            String tok = tokens.get(i);
            if (tok.startsWith("modules=")) {
                String updated = ensureLiveIsoModules(tok);
                if (!updated.equals(tok)) {
                    changed = true;
                }
                out.add(updated);
            } else if (virtioConsoleEnabled && ("console=hvc0".equals(tok) || tok.startsWith("console=hvc0,"))) {
                if (reorderHvcAfterTtyS0) {
                    deferredHvcTokens.add(tok);
                    changed = true;
                } else {
                    if (!hasConsoleTtyS0 && !insertedTtyS0BeforeHvc) {
                        out.add("console=ttyS0");
                        insertedTtyS0BeforeHvc = true;
                        changed = true;
                    }
                    out.add(tok);
                }
            } else {
                out.add(tok);
            }
        }
        if (virtioConsoleEnabled) {
            if (reorderHvcAfterTtyS0) {
                for (int i = 0; i < deferredHvcTokens.size(); i++) {
                    out.add(deferredHvcTokens.get(i));
                }
            } else if (!hasConsoleHvc0) {
                if (!hasConsoleTtyS0) {
                    out.add("console=ttyS0");
                }
                out.add("console=hvc0");
                changed = true;
            }
        }
        if (!changed) {
            return rawOptions;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < out.size(); i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(out.get(i));
        }
        return sb.toString();
    }

    private static List<String> splitWhitespaceTokens(String input) {
        List<String> tokens = new ArrayList<String>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '"') {
                inQuotes = !inQuotes;
                cur.append(c);
            } else if (!inQuotes && Character.isWhitespace(c)) {
                if (cur.length() > 0) {
                    tokens.add(cur.toString());
                    cur.setLength(0);
                }
            } else {
                cur.append(c);
            }
        }
        if (cur.length() > 0) {
            tokens.add(cur.toString());
        }
        return tokens;
    }

    private static String ensureLiveIsoModules(String modulesArg) {
        String rawList = modulesArg.substring("modules=".length());
        String[] parts = rawList.split(",");
        Set<String> mods = new LinkedHashSet<String>();
        for (int i = 0; i < parts.length; i++) {
            String m = parts[i].trim();
            if (!m.isEmpty()) {
                mods.add(m);
            }
        }
        mods.add("virtio_mmio");
        mods.add("virtio_console");
        mods.add("virtio_scsi");
        mods.add("sr_mod");
        mods.add("isofs");

        StringBuilder sb = new StringBuilder("modules=");
        boolean first = true;
        for (String m : mods) {
            if (!first) {
                sb.append(',');
            }
            sb.append(m);
            first = false;
        }
        return sb.toString();
    }

    private Action handleExit(RiscVCpu cpu) throws TrapException {
        long exitStatus = cpu.getReg(RiscVCpu.REG_A1);
        long exitDataSize = cpu.getReg(RiscVCpu.REG_A2);
        long exitData = cpu.getReg(RiscVCpu.REG_A3);
        if (!callStack.isEmpty()) {
            StartImageFrame frame = callStack.get(callStack.size() - 1);
            if (frame.exitDataSizePtr != 0L) {
                ram.write64(frame.exitDataSizePtr, exitDataSize);
            }
            if (frame.exitDataPtr != 0L) {
                ram.write64(frame.exitDataPtr, exitData);
            }
        }
        return handleImageReturn(cpu, exitStatus);
    }

    private Action handleImageReturn(RiscVCpu cpu, long exitStatus) {
        if (callStack.isEmpty()) {
            return Action.IMAGE_EXITED;
        }
        StartImageFrame frame = callStack.remove(callStack.size() - 1);
        restoreCalleeRegs(cpu, frame.savedS);
        cpu.setReg(RiscVCpu.REG_SP, frame.savedSp);
        cpu.setReg(RiscVCpu.REG_A0, exitStatus);
        cpu.setPc(frame.returnPc);
        return Action.CONTINUE;
    }

    private Action handleUnloadImage(RiscVCpu cpu) {
        long imageHandle = cpu.getReg(RiscVCpu.REG_A0);
        LoadedImageEntry entry = loadedImages.remove(Long.valueOf(imageHandle));
        if (entry == null) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        freePagesInternal(entry.imageBase, entry.allocPages);
        handles.remove(Long.valueOf(imageHandle));
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleExitBootServices(RiscVCpu cpu) throws TrapException {
        long mapKey = cpu.getReg(RiscVCpu.REG_A1);
        if (mapKey != memoryMapKey) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        bootServicesExited = true;
        // Clear BootServices and console pointers in SystemTable per UEFI spec.
        ram.write64(systemTableAddr + 0x28L, 0L);
        ram.write64(systemTableAddr + 0x30L, 0L);
        ram.write64(systemTableAddr + 0x38L, 0L);
        ram.write64(systemTableAddr + 0x40L, 0L);
        ram.write64(systemTableAddr + 0x48L, 0L);
        ram.write64(systemTableAddr + 0x50L, 0L);
        ram.write64(systemTableAddr + 0x60L, 0L);
        updateTableCrc32(systemTableAddr, UefiConstants.SIZEOF_SYSTEM_TABLE);
        cpu.flushTlb();
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    // -------------------------------------------------------------------------
    // Utility Boot Services: CopyMem, SetMem, CalculateCrc32
    // -------------------------------------------------------------------------

    private Action handleCopyMem(RiscVCpu cpu) throws TrapException {
        long dst = cpu.getReg(RiscVCpu.REG_A0);
        long src = cpu.getReg(RiscVCpu.REG_A1);
        long len = cpu.getReg(RiscVCpu.REG_A2);
        if (len > 0L && dst != src && len <= ramSize) {
            byte[] buf = ram.readBytes(src, (int) len);
            ram.writeBytes(dst, buf);
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleSetMem(RiscVCpu cpu) throws TrapException {
        long dst = cpu.getReg(RiscVCpu.REG_A0);
        long len = cpu.getReg(RiscVCpu.REG_A1);
        byte val = (byte) (cpu.getReg(RiscVCpu.REG_A2) & 0xFFL);
        if (len > 0L && len <= ramSize) {
            if (val == 0) {
                ram.zeroBytes(dst, (int) len);
            } else {
                byte[] chunk = new byte[(int) Math.min(len, 65536L)];
                Arrays.fill(chunk, val);
                long remaining = len;
                long cur = dst;
                while (remaining > 0L) {
                    int n = (int) Math.min(remaining, chunk.length);
                    ram.writeBytes(cur, chunk, 0, n);
                    cur += n;
                    remaining -= n;
                }
            }
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleCalculateCrc32(RiscVCpu cpu) throws TrapException {
        long dataPtr = cpu.getReg(RiscVCpu.REG_A0);
        long len = cpu.getReg(RiscVCpu.REG_A1);
        long outPtr = cpu.getReg(RiscVCpu.REG_A2);
        if (dataPtr == 0L || outPtr == 0L || len <= 0L || len > ramSize) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        byte[] data = ram.readBytes(dataPtr, (int) len);
        CRC32 crc = new CRC32();
        crc.update(data);
        ram.write32(outPtr, (int) crc.getValue());
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    // -------------------------------------------------------------------------
    // Runtime Services
    // -------------------------------------------------------------------------

    private Action handleGetTime(RiscVCpu cpu) throws TrapException {
        if (bootServicesExited) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        long timePtr = cpu.getReg(RiscVCpu.REG_A0);
        if (timePtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        ram.zeroBytes(timePtr, 16);
        ram.write16(timePtr + 0L, 2026);
        ram.write8(timePtr + 2L, 12);
        ram.write8(timePtr + 3L, 9);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleSetVirtualAddressMap(RiscVCpu cpu) throws TrapException {
        long mapSize = cpu.getReg(RiscVCpu.REG_A0);
        long descSize = cpu.getReg(RiscVCpu.REG_A1);
        long mapPtr = cpu.getReg(RiscVCpu.REG_A3);
        if (descSize < 40L || mapSize < descSize || mapPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long count = mapSize / descSize;
        boolean foundCode = false;
        long codeVirtOff = 0L;
        boolean foundData = false;
        long dataVirtOff = 0L;

        for (long i = 0L; i < count; i++) {
            long off = mapPtr + i * descSize;
            long physStart = ram.read64(off + 0x08L);
            long virtStart = ram.read64(off + 0x10L);
            long numPages = ram.read64(off + 0x18L);
            long physEnd = physStart + numPages * UefiConstants.PAGE_SIZE;
            if (stubBase >= physStart && stubBase < physEnd) {
                codeVirtOff = virtStart - physStart;
                foundCode = true;
            }
            if (runtimeServicesAddr >= physStart && runtimeServicesAddr < physEnd) {
                dataVirtOff = virtStart - physStart;
                foundData = true;
            }
        }
        if (foundCode) {
            runtimeVirtualOffset = codeVirtOff;
            virtualAddressMapSet = true;
            for (int s = 0; s < 14; s++) {
                ram.write64(runtimeServicesAddr + 0x18L + (long) s * 8L, stubAddr(SVC_RS_BASE + s) + codeVirtOff);
            }
            updateTableCrc32(runtimeServicesAddr, UefiConstants.SIZEOF_RUNTIME_SERVICES);
        }
        if (foundData) {
            ram.write64(systemTableAddr + 0x58L, runtimeServicesAddr + dataVirtOff);
            updateTableCrc32(systemTableAddr, UefiConstants.SIZEOF_SYSTEM_TABLE);
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    // -------------------------------------------------------------------------
    // Block IO Protocol
    // -------------------------------------------------------------------------

    private Action handleBlockIoRead(RiscVCpu cpu) throws TrapException {
        long protoPtr = cpu.getReg(RiscVCpu.REG_A0);
        int mediaId = (int) cpu.getReg(RiscVCpu.REG_A1);
        long lba = cpu.getReg(RiscVCpu.REG_A2);
        long bufSize = cpu.getReg(RiscVCpu.REG_A3);
        long bufPtr = cpu.getReg(RiscVCpu.REG_A4);

        BlockIoEntry entry = blockIoByProto.get(Long.valueOf(protoPtr));
        if (entry == null || bufPtr == 0L || bufSize < 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        if (mediaId != entry.mediaId) {
            return retVal(cpu, UefiConstants.EFI_DEVICE_ERROR);
        }
        if (bufSize == 0L) {
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        }
        if ((bufSize % entry.blockSize) != 0L) {
            return retVal(cpu, UefiConstants.EFI_BAD_BUFFER_SIZE);
        }
        long backendBytes = entry.backend.getSizeBytes();
        long totalBlocks = (backendBytes + (long) entry.blockSize - 1L) / (long) entry.blockSize;
        long blockCount = bufSize / entry.blockSize;
        if (lba < 0L || lba > totalBlocks || blockCount > totalBlocks - lba) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long byteOff = lba * (long) entry.blockSize;
        try {
            byte[] tmp = new byte[(int) Math.min(bufSize, 256L * 1024L)];
            long rem = bufSize;
            long srcPos = byteOff;
            long dstPos = bufPtr;
            while (rem > 0L) {
                int chunk = (int) Math.min(rem, tmp.length);
                if (srcPos >= backendBytes) {
                    Arrays.fill(tmp, 0, chunk, (byte) 0);
                } else {
                    int readable = (int) Math.min((long) chunk, backendBytes - srcPos);
                    entry.backend.read(srcPos, tmp, 0, readable);
                    if (readable < chunk) {
                        Arrays.fill(tmp, readable, chunk, (byte) 0);
                    }
                }
                ram.writeBytes(dstPos, tmp, 0, chunk);
                srcPos += chunk;
                dstPos += chunk;
                rem -= chunk;
            }
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        } catch (IOException e) {
            return retVal(cpu, UefiConstants.EFI_DEVICE_ERROR);
        }
    }

    private Action handleBlockIoWrite(RiscVCpu cpu) throws TrapException {
        long protoPtr = cpu.getReg(RiscVCpu.REG_A0);
        int mediaId = (int) cpu.getReg(RiscVCpu.REG_A1);
        long lba = cpu.getReg(RiscVCpu.REG_A2);
        long bufSize = cpu.getReg(RiscVCpu.REG_A3);
        long bufPtr = cpu.getReg(RiscVCpu.REG_A4);

        BlockIoEntry entry = blockIoByProto.get(Long.valueOf(protoPtr));
        if (entry == null || bufPtr == 0L || bufSize < 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        if (entry.backend.isReadOnly()) {
            return retVal(cpu, UefiConstants.EFI_WRITE_PROTECTED);
        }
        if (mediaId != entry.mediaId) {
            return retVal(cpu, UefiConstants.EFI_DEVICE_ERROR);
        }
        if (bufSize == 0L) {
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        }
        if ((bufSize % entry.blockSize) != 0L) {
            return retVal(cpu, UefiConstants.EFI_BAD_BUFFER_SIZE);
        }
        long totalBlocks = entry.backend.getSizeBytes() / entry.blockSize;
        long blockCount = bufSize / entry.blockSize;
        if (lba < 0L || lba > totalBlocks || blockCount > totalBlocks - lba || bufSize > ramSize) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long byteOff = lba * (long) entry.blockSize;
        try {
            long rem = bufSize;
            long srcPos = bufPtr;
            long dstPos = byteOff;
            while (rem > 0L) {
                int chunk = (int) Math.min(rem, 256L * 1024L);
                byte[] data = ram.readBytes(srcPos, chunk);
                entry.backend.write(dstPos, data, 0, chunk);
                srcPos += chunk;
                dstPos += chunk;
                rem -= chunk;
            }
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        } catch (IOException e) {
            return retVal(cpu, UefiConstants.EFI_DEVICE_ERROR);
        }
    }

    private Action handleBlockIoFlush(RiscVCpu cpu) {
        long protoPtr = cpu.getReg(RiscVCpu.REG_A0);
        BlockIoEntry entry = blockIoByProto.get(Long.valueOf(protoPtr));
        if (entry == null) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        if (!entry.backend.isReadOnly()) {
            try {
                entry.backend.flush();
            } catch (IOException e) {
                return retVal(cpu, UefiConstants.EFI_DEVICE_ERROR);
            }
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    // -------------------------------------------------------------------------
    // Console Output & Input Protocols
    // -------------------------------------------------------------------------

    private Action handleConOutOutputString(RiscVCpu cpu) throws TrapException {
        long strPtr = cpu.getReg(RiscVCpu.REG_A1);
        if (strPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 65536; i++) {
            int ch = ram.read16(strPtr + (long) i * 2L) & 0xFFFF;
            if (ch == 0) {
                break;
            }
            char mapped = mapBoxDrawingChar(ch);
            sb.append(mapped);
            if (mapped == '\r') {
                cursorCol = 0;
            } else if (mapped == '\n') {
                cursorRow = Math.min(consoleRows - 1, cursorRow + 1);
            } else if (mapped == '\b') {
                cursorCol = Math.max(0, cursorCol - 1);
            } else if (mapped >= 0x20) {
                cursorCol++;
                if (cursorCol >= consoleCols) {
                    cursorCol = 0;
                    cursorRow = Math.min(consoleRows - 1, cursorRow + 1);
                }
            }
        }
        emitAnsi(sb.toString());
        syncConOutMode();
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleConOutSetAttribute(RiscVCpu cpu) throws TrapException {
        int attr = (int) (cpu.getReg(RiscVCpu.REG_A1) & 0x7FL);
        consoleAttr = attr;
        int fg = attr & 0x0F;
        int bg = (attr >>> 4) & 0x07;
        int[] efiToAnsiFg = new int[] { 30, 34, 32, 36, 31, 35, 33, 37, 90, 94, 92, 96, 91, 95, 93, 97 };
        int[] efiToAnsiBg = new int[] { 40, 44, 42, 46, 41, 45, 43, 47 };
        emitAnsi("\033[0;" + efiToAnsiFg[fg] + ";" + efiToAnsiBg[bg] + "m");
        syncConOutMode();
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private void emitClearScreen() throws TrapException {
        cursorCol = 0;
        cursorRow = 0;
        emitAnsi("\033[2J\033[H");
        syncConOutMode();
    }

    private void syncConOutMode() throws TrapException {
        if (conOutModeAddr == 0L) return;
        ram.write32(conOutModeAddr + 0x00L, 1); // MaxMode = 1
        ram.write32(conOutModeAddr + 0x04L, 0); // Mode = 0 (live OC consoleCols x consoleRows)
        ram.write32(conOutModeAddr + 0x08L, consoleAttr);
        ram.write32(conOutModeAddr + 0x0CL, cursorCol);
        ram.write32(conOutModeAddr + 0x10L, cursorRow);
        ram.write8(conOutModeAddr + 0x14L, cursorVisible ? 1 : 0);
    }

    private Action handleConInReadKey(RiscVCpu cpu, boolean extended) throws TrapException {
        long keyPtr = cpu.getReg(RiscVCpu.REG_A1);
        if (keyPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        pumpUartRxToKeys();
        KeyStroke ks = keyQueue.poll();
        if (ks == null) {
            return retVal(cpu, UefiConstants.EFI_NOT_READY);
        }
        ram.write16(keyPtr + 0L, ks.scanCode);
        ram.write16(keyPtr + 2L, ks.unicodeChar);
        if (extended) {
            ram.write32(keyPtr + 4L, 0); // KeyShiftState
            ram.write8(keyPtr + 8L, 0); // KeyToggleState
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private void pumpUartRxToKeys() {
        if (uart == null) {
            return;
        }
        int b;
        while ((b = uart.pollRxByte()) >= 0) {
            if (inEscSeq) {
                escBuf.write(b);
                byte[] seq = escBuf.toByteArray();
                if (seq.length == 1 && b != '[' && b != 'O') {
                    keyQueue.add(new KeyStroke(UefiConstants.SCAN_ESC, 0));
                    escBuf.reset();
                    if (b == 0x1B) {
                        inEscSeq = true;
                    } else {
                        inEscSeq = false;
                        pushPlainByte(b);
                    }
                } else if (seq.length == 2 && seq[0] == 'O') {
                    int scan = decodeSs3Final(b);
                    if (scan != 0) {
                        keyQueue.add(new KeyStroke(scan, 0));
                    }
                    inEscSeq = false;
                    escBuf.reset();
                } else if (seq[0] == '[' && seq.length >= 2 && b >= 0x40 && b <= 0x7E) {
                    int scan;
                    if (b == '~') {
                        scan = decodeCsiTilde(seq);
                    } else {
                        scan = decodeCsiFinal(b);
                    }
                    if (scan != 0) {
                        keyQueue.add(new KeyStroke(scan, 0));
                    }
                    inEscSeq = false;
                    escBuf.reset();
                } else if (seq.length >= 16) {
                    inEscSeq = false;
                    escBuf.reset();
                }
            } else if (b == 0x1B) {
                inEscSeq = true;
                escBuf.reset();
            } else {
                pushPlainByte(b);
            }
        }
        if (inEscSeq && escBuf.size() == 0) {
            // Standalone ESC key.
            keyQueue.add(new KeyStroke(UefiConstants.SCAN_ESC, 0));
            inEscSeq = false;
        }
    }

    private void pushPlainByte(int b) {
        if (b == '\n') {
            keyQueue.add(new KeyStroke(UefiConstants.SCAN_NULL, '\r'));
        } else if (b == 0x7F) {
            keyQueue.add(new KeyStroke(UefiConstants.SCAN_NULL, '\b'));
        } else {
            keyQueue.add(new KeyStroke(UefiConstants.SCAN_NULL, b & 0xFF));
        }
    }

    private static int decodeSs3Final(int b) {
        if (b == 'P') return UefiConstants.SCAN_F1;
        if (b == 'Q') return UefiConstants.SCAN_F2;
        if (b == 'R') return UefiConstants.SCAN_F3;
        if (b == 'S') return UefiConstants.SCAN_F4;
        return decodeCsiFinal(b);
    }

    private static int decodeCsiFinal(int b) {
        if (b == 'A') return UefiConstants.SCAN_UP;
        if (b == 'B') return UefiConstants.SCAN_DOWN;
        if (b == 'C') return UefiConstants.SCAN_RIGHT;
        if (b == 'D') return UefiConstants.SCAN_LEFT;
        if (b == 'H') return UefiConstants.SCAN_HOME;
        if (b == 'F') return UefiConstants.SCAN_END;
        if (b == 'P') return UefiConstants.SCAN_F1;
        if (b == 'Q') return UefiConstants.SCAN_F2;
        if (b == 'R') return UefiConstants.SCAN_F3;
        if (b == 'S') return UefiConstants.SCAN_F4;
        return 0;
    }

    private static int decodeCsiTilde(byte[] seq) {
        if (seq.length < 3 || seq[0] != '[') {
            return 0;
        }
        int code = 0;
        boolean sawDigit = false;
        for (int i = 1; i < seq.length - 1; i++) {
            int ch = seq[i] & 0xFF;
            if (ch == ';') {
                break;
            }
            if (ch < '0' || ch > '9') {
                return 0;
            }
            sawDigit = true;
            code = code * 10 + (ch - '0');
            if (code > 999) {
                return 0;
            }
        }
        if (!sawDigit) {
            return 0;
        }
        switch (code) {
            case 1:
            case 7:
                return UefiConstants.SCAN_HOME;
            case 2:
                return UefiConstants.SCAN_INSERT;
            case 3:
                return UefiConstants.SCAN_DELETE;
            case 4:
            case 8:
                return UefiConstants.SCAN_END;
            case 5:
                return UefiConstants.SCAN_PAGE_UP;
            case 6:
                return UefiConstants.SCAN_PAGE_DOWN;
            case 11:
                return UefiConstants.SCAN_F1;
            case 12:
                return UefiConstants.SCAN_F2;
            case 13:
                return UefiConstants.SCAN_F3;
            case 14:
                return UefiConstants.SCAN_F4;
            case 15:
                return UefiConstants.SCAN_F5;
            case 17:
                return UefiConstants.SCAN_F6;
            case 18:
                return UefiConstants.SCAN_F7;
            case 19:
                return UefiConstants.SCAN_F8;
            case 20:
                return UefiConstants.SCAN_F9;
            case 21:
                return UefiConstants.SCAN_F10;
            case 23:
                return UefiConstants.SCAN_F11;
            case 24:
                return UefiConstants.SCAN_F12;
            default:
                return 0;
        }
    }

    private static char mapBoxDrawingChar(int ch) {
        if (ch < 0x80) return (char) ch;
        switch (ch) {
            case 0x2500:
            case 0x2550:
                return '-';
            case 0x2502:
            case 0x2551:
                return '|';
            case 0x250C:
            case 0x2510:
            case 0x2514:
            case 0x2518:
            case 0x2554:
            case 0x2557:
            case 0x255A:
            case 0x255D:
                return '+';
            case 0x25B2:
                return '^';
            case 0x25BC:
                return 'v';
            default:
                return '?';
        }
    }

    private void emitAnsi(String s) {
        if (uart == null || s == null) return;
        byte[] bytes = s.getBytes(StandardCharsets.ISO_8859_1);
        for (int i = 0; i < bytes.length; i++) {
            uart.writeTxByte(bytes[i] & 0xFF);
        }
    }

    // -------------------------------------------------------------------------
    // Device Path & low-level helpers
    // -------------------------------------------------------------------------

    private static byte[] buildDiskDevicePath(int slotIndex) {
        // Hardware Vendor Device Path (Type=1, SubType=4, Len=24): 16B GUID + 4B slotIndex + 4B End node.
        byte[] out = new byte[24 + 4];
        out[0] = 0x01; // Hardware Device Path
        out[1] = 0x04; // Vendor
        out[2] = 24;
        out[3] = 0;
        System.arraycopy(UefiConstants.GUID_OC_VIRTIO_DISK_VENDOR.bytes, 0, out, 4, 16);
        out[20] = (byte) (slotIndex & 0xFF);
        out[21] = (byte) ((slotIndex >>> 8) & 0xFF);
        out[22] = (byte) ((slotIndex >>> 16) & 0xFF);
        out[23] = (byte) ((slotIndex >>> 24) & 0xFF);
        writeEndNode(out, 24);
        return out;
    }

    private static byte[] buildPartitionDevicePathNode(ElToritoGptScanner.PartitionInfo p) {
        if (p.scheme == ElToritoGptScanner.PartitionScheme.EL_TORITO) {
            byte[] out = new byte[24 + 4];
            out[0] = 0x04; // Media Device Path
            out[1] = 0x02; // CD-ROM
            out[2] = 24;
            out[3] = 0;
            putU32LE(out, 4, p.partitionNumber);
            putU64LE(out, 8, p.startLba);
            putU64LE(out, 16, p.lbaCount);
            writeEndNode(out, 24);
            return out;
        }
        // Media Hard Drive Device Path (Type=4, SubType=1, Len=42)
        byte[] out = new byte[42 + 4];
        out[0] = 0x04;
        out[1] = 0x01;
        out[2] = 42;
        out[3] = 0;
        putU32LE(out, 4, p.partitionNumber);
        putU64LE(out, 8, p.startLba);
        putU64LE(out, 16, p.lbaCount);
        if (p.scheme == ElToritoGptScanner.PartitionScheme.GPT && p.uniqueGuid != null) {
            System.arraycopy(p.uniqueGuid, 0, out, 24, 16);
            out[40] = 0x02; // GPT
            out[41] = 0x02; // GUID signature
        } else {
            putU32LE(out, 24, p.mbrSignature);
            out[40] = 0x01; // MBR
            out[41] = 0x01; // 32-bit MBR signature
        }
        writeEndNode(out, 42);
        return out;
    }

    private static byte[] buildFilePathDevicePath(String path) {
        int strBytes = (path.length() + 1) * 2;
        int nodeLen = 4 + strBytes;
        byte[] out = new byte[nodeLen + 4];
        out[0] = 0x04; // Media
        out[1] = 0x04; // File Path
        out[2] = (byte) (nodeLen & 0xFF);
        out[3] = (byte) ((nodeLen >>> 8) & 0xFF);
        for (int i = 0; i < path.length(); i++) {
            char c = path.charAt(i);
            out[4 + i * 2] = (byte) (c & 0xFF);
            out[4 + i * 2 + 1] = (byte) ((c >>> 8) & 0xFF);
        }
        writeEndNode(out, nodeLen);
        return out;
    }

    private static byte[] concatDevicePaths(byte[] firstWithEnd, byte[] secondWithEnd) {
        int firstLen = Math.max(0, firstWithEnd.length - 4);
        byte[] out = new byte[firstLen + secondWithEnd.length];
        System.arraycopy(firstWithEnd, 0, out, 0, firstLen);
        System.arraycopy(secondWithEnd, 0, out, firstLen, secondWithEnd.length);
        return out;
    }

    private static void writeEndNode(byte[] dst, int off) {
        dst[off] = 0x7F;
        dst[off + 1] = (byte) 0xFF;
        dst[off + 2] = 0x04;
        dst[off + 3] = 0x00;
    }

    private byte[] readDevicePathPrefixBytes(long dpAddr) throws TrapException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64);
        long pos = dpAddr;
        for (int guard = 0; guard < 64; guard++) {
            int type = ram.read8(pos) & 0xFF;
            int sub = ram.read8(pos + 1L) & 0xFF;
            int len = ram.read16(pos + 2L) & 0xFFFF;
            if (len < 4 || len > 1024) {
                break;
            }
            if (type == 0x7F && sub == 0xFF) {
                break;
            }
            byte[] node = ram.readBytes(pos, len);
            out.write(node, 0, node.length);
            pos += len;
        }
        return out.toByteArray();
    }

    private static boolean startsWithBytes(byte[] full, byte[] prefix) {
        if (prefix.length > full.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (full[i] != prefix[i]) return false;
        }
        return true;
    }

    private BlockIoEntry findBlockIoByHandle(long handle) {
        for (BlockIoEntry e : blockIoByProto.values()) {
            if (e.handle == handle) return e;
        }
        return null;
    }

    private long readVarArg(RiscVCpu cpu, int index) throws TrapException {
        if (index < 8) {
            return cpu.getReg(RiscVCpu.REG_A0 + index);
        }
        long sp = cpu.getReg(RiscVCpu.REG_SP);
        return ram.read64(sp + (long) (index - 8) * 8L);
    }

    private UefiConstants.Guid readGuid(long guidPtr) throws TrapException {
        return new UefiConstants.Guid(ram.readBytes(guidPtr, 16));
    }

    private Action handleRngGetInfo(RiscVCpu cpu) throws TrapException {
        long listSizePtr = cpu.getReg(RiscVCpu.REG_A1);
        long listPtr = cpu.getReg(RiscVCpu.REG_A2);
        if (listSizePtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long avail = ram.read64(listSizePtr);
        ram.write64(listSizePtr, 16L);
        if (Long.compareUnsigned(avail, 16L) < 0) {
            return retVal(cpu, UefiConstants.EFI_BUFFER_TOO_SMALL);
        }
        if (listPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        ram.writeBytes(listPtr, UefiConstants.GUID_RNG_ALGORITHM_RAW.bytes);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleRngGetRng(RiscVCpu cpu) throws TrapException {
        long algPtr = cpu.getReg(RiscVCpu.REG_A1);
        long len = cpu.getReg(RiscVCpu.REG_A2);
        long outPtr = cpu.getReg(RiscVCpu.REG_A3);
        if (len == 0L || outPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        if (Long.compareUnsigned(len, (long) MAX_RNG_REQUEST_BYTES) > 0) {
            return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
        }
        if (algPtr != 0L) {
            UefiConstants.Guid alg = readGuid(algPtr);
            if (!UefiConstants.GUID_RNG_ALGORITHM_RAW.equals(alg)) {
                return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
            }
        }
        byte[] entropy = new byte[(int) len];
        RNG.nextBytes(entropy);
        ram.writeBytes(outPtr, entropy);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private void rebuildAndWriteFdt() throws TrapException {
        long fbBase = (framebuffer != null) ? framebuffer.getBaseAddress() : 0L;
        int fbW = (framebuffer != null) ? framebuffer.getWidth() : 0;
        int fbH = (framebuffer != null) ? framebuffer.getHeight() : 0;
        boolean prevSound = DeviceTreeBuilder.isThreadDefaultVirtioSound();
        boolean prevSb16 = DeviceTreeBuilder.isThreadDefaultIsaSb16();
        DeviceTreeBuilder.setThreadDefaultVirtioSound(fdtVirtioSoundEnabled);
        DeviceTreeBuilder.setThreadDefaultIsaSb16(fdtIsaSb16Enabled);
        byte[] dtb;
        try {
            dtb = DeviceTreeBuilder.build(
                ramBase,
                ramSize,
                0L,
                0L,
                null,
                fdtBlkCount,
                virtioNetEnabled,
                fdtVirtioConsoleEnabled,
                fbBase,
                fbW,
                fbH,
                virtioInputEnabled,
                virtioGpuEnabled,
                fdtGfxAccelEnabled,
                fdtOcBridgeEnabled,
                fdtVirtioScsiEnabled);
        } finally {
            DeviceTreeBuilder.setThreadDefaultVirtioSound(prevSound);
            DeviceTreeBuilder.setThreadDefaultIsaSb16(prevSb16);
        }
        long maxFdtBytes = STACK_AREA_OFFSET - FDT_AREA_OFFSET;
        if (dtb.length <= maxFdtBytes) {
            ram.writeBytes(fdtBase, dtb);
        }
    }

    public long getFdtBase() {
        return fdtBase;
    }

    public boolean isGopExposed() {
        return exposeGop;
    }

    public int getGopModeCount() {
        return gopModes.size();
    }

    public int getGopCurrentMode() {
        return gopCurrentMode;
    }

    // -------------------------------------------------------------------------
    // EFI_GRAPHICS_OUTPUT_PROTOCOL (GOP) for Tier 4 TrueColor Framebuffer
    // -------------------------------------------------------------------------

    private void installGraphicsOutputProtocol(long targetHandle) throws TrapException {
        int fbW = framebuffer.getWidth();
        int fbH = framebuffer.getHeight();
        long fbSize = alignUp((long) fbW * (long) fbH * FramebufferDevice.BYTES_PER_PIXEL, UefiConstants.PAGE_SIZE);

        gopModes.clear();
        gopModes.add(new int[] { fbW, fbH });
        int[][] presets = ScreenT4Buffer.PRESETS;
        for (int i = 0; i < presets.length; i++) {
            int pw = presets[i][0];
            int ph = presets[i][1];
            if ((pw != fbW || ph != fbH)
                && (long) pw * (long) ph * FramebufferDevice.BYTES_PER_PIXEL <= FramebufferDevice.MAX_SIZE) {
                gopModes.add(new int[] { pw, ph });
            }
        }
        gopCurrentMode = 0;

        // Reserve the entire 16 MiB framebuffer MMIO window so GOP.SetMode() can switch to any
        // preset (up to 1920x1080) without invalidating the UEFI memory map.
        memRegions.add(
            new MemRegion(
                framebuffer.getBaseAddress(),
                FramebufferDevice.MAX_SIZE / UefiConstants.PAGE_SIZE,
                UefiConstants.EFI_MEMORY_MAPPED_IO));

        gopModeInfoAddr = allocFirmwareData(UefiConstants.SIZEOF_GRAPHICS_OUTPUT_MODE_INFO);
        writeGopModeInfo(gopModeInfoAddr, fbW, fbH);

        gopModeAddr = allocFirmwareData(UefiConstants.SIZEOF_GRAPHICS_OUTPUT_MODE);
        ram.write32(gopModeAddr + 0x00L, gopModes.size()); // MaxMode
        ram.write32(gopModeAddr + 0x04L, gopCurrentMode); // Mode = 0
        ram.write64(gopModeAddr + 0x08L, gopModeInfoAddr); // Info
        ram.write64(gopModeAddr + 0x10L, UefiConstants.SIZEOF_GRAPHICS_OUTPUT_MODE_INFO); // SizeOfInfo
        ram.write64(gopModeAddr + 0x18L, framebuffer.getBaseAddress()); // FrameBufferBase
        ram.write64(gopModeAddr + 0x20L, fbSize); // FrameBufferSize

        gopProtoAddr = allocFirmwareData(UefiConstants.SIZEOF_GRAPHICS_OUTPUT);
        ram.write64(gopProtoAddr + 0x00L, stubAddr(SVC_GOP_QUERY_MODE));
        ram.write64(gopProtoAddr + 0x08L, stubAddr(SVC_GOP_SET_MODE));
        ram.write64(gopProtoAddr + 0x10L, stubAddr(SVC_GOP_BLT));
        ram.write64(gopProtoAddr + 0x18L, gopModeAddr);

        installProtocolInternal(targetHandle, UefiConstants.GUID_GRAPHICS_OUTPUT, gopProtoAddr);
    }

    private void writeGopModeInfo(long addr, int fbW, int fbH) throws TrapException {
        ram.write32(addr + 0x00L, 0); // Version
        ram.write32(addr + 0x04L, fbW); // HorizontalResolution
        ram.write32(addr + 0x08L, fbH); // VerticalResolution
        ram.write32(addr + 0x0CL, UefiConstants.PIXEL_BGR_RESERVED_8BIT_PER_COLOR); // PixelFormat (x8r8g8b8)
        ram.write32(addr + 0x10L, 0); // PixelInformation.RedMask
        ram.write32(addr + 0x14L, 0); // GreenMask
        ram.write32(addr + 0x18L, 0); // BlueMask
        ram.write32(addr + 0x1CL, 0); // ReservedMask
        ram.write32(addr + 0x20L, fbW); // PixelsPerScanLine
    }

    private Action handleGopQueryMode(RiscVCpu cpu) throws TrapException {
        if (!exposeGop || framebuffer == null) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        int modeNumber = (int) cpu.getReg(RiscVCpu.REG_A1);
        long sizeOfInfoPtr = cpu.getReg(RiscVCpu.REG_A2);
        long infoPtrPtr = cpu.getReg(RiscVCpu.REG_A3);
        if (modeNumber < 0 || modeNumber >= gopModes.size() || sizeOfInfoPtr == 0L || infoPtrPtr == 0L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        long infoAddr = allocatePoolInternal(
            UefiConstants.EFI_BOOT_SERVICES_DATA,
            UefiConstants.SIZEOF_GRAPHICS_OUTPUT_MODE_INFO);
        if (infoAddr == 0L) {
            return retVal(cpu, UefiConstants.EFI_OUT_OF_RESOURCES);
        }
        int[] dims = gopModes.get(modeNumber);
        writeGopModeInfo(infoAddr, dims[0], dims[1]);
        ram.write64(sizeOfInfoPtr, UefiConstants.SIZEOF_GRAPHICS_OUTPUT_MODE_INFO);
        ram.write64(infoPtrPtr, infoAddr);
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleGopSetMode(RiscVCpu cpu) throws TrapException {
        if (!exposeGop || framebuffer == null) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        int modeNumber = (int) cpu.getReg(RiscVCpu.REG_A1);
        if (modeNumber < 0 || modeNumber >= gopModes.size()) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        int[] dims = gopModes.get(modeNumber);
        int newW = dims[0];
        int newH = dims[1];
        if (framebuffer.getWidth() != newW || framebuffer.getHeight() != newH) {
            framebuffer.configure(newW, newH);
        }
        framebuffer.fillRect(0, 0, newW, newH, 0x000000);
        gopCurrentMode = modeNumber;
        long fbSize = alignUp((long) newW * (long) newH * FramebufferDevice.BYTES_PER_PIXEL, UefiConstants.PAGE_SIZE);
        writeGopModeInfo(gopModeInfoAddr, newW, newH);
        ram.write32(gopModeAddr + 0x04L, gopCurrentMode);
        ram.write64(gopModeAddr + 0x20L, fbSize);
        if (!bootServicesExited) {
            rebuildAndWriteFdt();
        }
        return retVal(cpu, UefiConstants.EFI_SUCCESS);
    }

    private Action handleGopBlt(RiscVCpu cpu) throws TrapException {
        if (!exposeGop || framebuffer == null) {
            return retVal(cpu, UefiConstants.EFI_UNSUPPORTED);
        }
        long bltBuffer = cpu.getReg(RiscVCpu.REG_A1);
        long opLong = cpu.getReg(RiscVCpu.REG_A2);
        long srcXLong = cpu.getReg(RiscVCpu.REG_A3);
        long srcYLong = cpu.getReg(RiscVCpu.REG_A4);
        long dstXLong = cpu.getReg(RiscVCpu.REG_A5);
        long dstYLong = cpu.getReg(RiscVCpu.REG_A6);
        long widthLong = cpu.getReg(RiscVCpu.REG_A7);
        long sp = cpu.getReg(RiscVCpu.REG_SP);
        long heightLong = ram.read64(sp);
        long delta = ram.read64(sp + 8L);

        if (opLong < 0L || opLong > 3L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        int op = (int) opLong;

        int fbW = framebuffer.getWidth();
        int fbH = framebuffer.getHeight();
        long fbWLong = fbW;
        long fbHLong = fbH;

        if (widthLong < 0L || heightLong < 0L || widthLong > fbWLong || heightLong > fbHLong) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        if (widthLong == 0L || heightLong == 0L) {
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        }
        if (delta < 0L || delta > 64L * 1024L * 1024L) {
            return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
        }
        int width = (int) widthLong;
        int height = (int) heightLong;
        long rowStrideBytes = (delta == 0L) ? ((long) width * 4L) : delta;

        if (op == UefiConstants.BLT_VIDEO_FILL) {
            if (bltBuffer == 0L || dstXLong < 0L
                || dstYLong < 0L
                || dstXLong > fbWLong - widthLong
                || dstYLong > fbHLong - heightLong) {
                return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
            }
            int pixel = ram.read32(bltBuffer);
            framebuffer.fillRect((int) dstXLong, (int) dstYLong, width, height, pixel & 0x00FF_FFFF);
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        }

        if (op == UefiConstants.BLT_BUFFER_TO_VIDEO) {
            if (bltBuffer == 0L || srcXLong < 0L
                || srcYLong < 0L
                || srcXLong > 0x00FF_FFFFL
                || srcYLong > 0x00FF_FFFFL
                || dstXLong < 0L
                || dstYLong < 0L
                || dstXLong > fbWLong - widthLong
                || dstYLong > fbHLong - heightLong) {
                return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
            }
            framebuffer.snapshotVramToJava();
            int dstX = (int) dstXLong;
            int dstY = (int) dstYLong;
            for (int r = 0; r < height; r++) {
                long srcRowAddr = bltBuffer + (srcYLong + r) * rowStrideBytes + srcXLong * 4L;
                long dstRowOff = ((long) (dstY + r) * fbWLong + (long) dstX) * 4L;
                for (int c = 0; c < width; c++) {
                    int pixel = ram.read32(srcRowAddr + (long) c * 4L);
                    framebuffer.write32(dstRowOff + (long) c * 4L, pixel);
                }
            }
            framebuffer.syncJavaToNativeVram();
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        }

        if (op == UefiConstants.BLT_VIDEO_TO_BLT_BUFFER) {
            if (bltBuffer == 0L || srcXLong < 0L
                || srcYLong < 0L
                || srcXLong > fbWLong - widthLong
                || srcYLong > fbHLong - heightLong
                || dstXLong < 0L
                || dstYLong < 0L
                || dstXLong > 0x00FF_FFFFL
                || dstYLong > 0x00FF_FFFFL) {
                return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
            }
            framebuffer.snapshotVramToJava();
            int srcX = (int) srcXLong;
            int srcY = (int) srcYLong;
            for (int r = 0; r < height; r++) {
                long srcRowOff = ((long) (srcY + r) * fbWLong + (long) srcX) * 4L;
                long dstRowAddr = bltBuffer + (dstYLong + r) * rowStrideBytes + dstXLong * 4L;
                for (int c = 0; c < width; c++) {
                    int pixel = framebuffer.read32(srcRowOff + (long) c * 4L);
                    ram.write32(dstRowAddr + (long) c * 4L, pixel);
                }
            }
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        }

        if (op == UefiConstants.BLT_VIDEO_TO_VIDEO) {
            if (srcXLong < 0L || srcYLong < 0L
                || dstXLong < 0L
                || dstYLong < 0L
                || srcXLong > fbWLong - widthLong
                || srcYLong > fbHLong - heightLong
                || dstXLong > fbWLong - widthLong
                || dstYLong > fbHLong - heightLong) {
                return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
            }
            framebuffer.snapshotVramToJava();
            int srcX = (int) srcXLong;
            int srcY = (int) srcYLong;
            int dstX = (int) dstXLong;
            int dstY = (int) dstYLong;
            int[] tmp = new int[width * height];
            for (int r = 0; r < height; r++) {
                long srcRowOff = ((long) (srcY + r) * fbWLong + (long) srcX) * 4L;
                int base = r * width;
                for (int c = 0; c < width; c++) {
                    tmp[base + c] = framebuffer.read32(srcRowOff + (long) c * 4L);
                }
            }
            for (int r = 0; r < height; r++) {
                long dstRowOff = ((long) (dstY + r) * fbWLong + (long) dstX) * 4L;
                int base = r * width;
                for (int c = 0; c < width; c++) {
                    framebuffer.write32(dstRowOff + (long) c * 4L, tmp[base + c]);
                }
            }
            framebuffer.syncJavaToNativeVram();
            return retVal(cpu, UefiConstants.EFI_SUCCESS);
        }

        return retVal(cpu, UefiConstants.EFI_INVALID_PARAMETER);
    }

    private long stubAddr(int serviceId) {
        return stubBase + (long) serviceId * STUB_STRIDE;
    }

    private long allocFirmwareData(int size) throws TrapException {
        long aligned = alignUp(dataCursor, 8L);
        if (aligned + size > dataEnd) {
            throw new IllegalArgumentException("Firmware static data region exhausted");
        }
        dataCursor = aligned + size;
        ram.zeroBytes(aligned, size);
        return aligned;
    }

    private long allocAndWriteBytes(byte[] bytes) throws TrapException {
        long addr = allocFirmwareData(bytes.length);
        ram.writeBytes(addr, bytes);
        return addr;
    }

    private long allocAndWriteUtf16(String text) throws TrapException {
        byte[] buf = new byte[(text.length() + 1) * 2];
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            buf[i * 2] = (byte) (c & 0xFF);
            buf[i * 2 + 1] = (byte) ((c >>> 8) & 0xFF);
        }
        return allocAndWriteBytes(buf);
    }

    private void updateTableCrc32(long tableAddr, int headerSize) throws TrapException {
        ram.write32(tableAddr + 0x10L, 0);
        byte[] raw = ram.readBytes(tableAddr, headerSize);
        CRC32 crc = new CRC32();
        crc.update(raw);
        ram.write32(tableAddr + 0x10L, (int) crc.getValue());
    }

    private Action retVal(RiscVCpu cpu, long status) {
        cpu.setReg(RiscVCpu.REG_A0, status);
        cpu.advancePcAfterEcall();
        return Action.CONTINUE;
    }

    private static void saveCalleeRegs(RiscVCpu cpu, long[] dst) {
        dst[0] = cpu.getReg(8); // s0
        dst[1] = cpu.getReg(9); // s1
        for (int i = 0; i < 10; i++) {
            dst[2 + i] = cpu.getReg(18 + i); // s2..s11
        }
    }

    private static void restoreCalleeRegs(RiscVCpu cpu, long[] src) {
        cpu.setReg(8, src[0]);
        cpu.setReg(9, src[1]);
        for (int i = 0; i < 10; i++) {
            cpu.setReg(18 + i, src[2 + i]);
        }
    }

    private static long alignUp(long v, long a) {
        return (v + a - 1L) & ~(a - 1L);
    }

    private static long alignDown(long v, long a) {
        return v & ~(a - 1L);
    }

    private static void putU32LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putU64LE(byte[] dst, int off, long v) {
        putU32LE(dst, off, (int) v);
        putU32LE(dst, off + 4, (int) (v >>> 32));
    }
}
