package com.ocriscv;

import java.io.File;

import net.minecraftforge.common.config.ConfigCategory;
import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

/**
 * Forge configuration for OpenComputers RISC-V.
 */
public final class OcRiscVConfig {

    public static final int CURRENT_CONFIG_VERSION = 6;
    public static final int LEGACY_DEFAULT_MAX_RAM_BYTES = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_RAM_BYTES = 1024 * 1024 * 1024;
    public static final int MIN_MAX_RAM_MIB = 1;
    public static final int MAX_MAX_RAM_MIB = 16384;
    public static final int DEFAULT_MAX_RAM_MIB = 1024;
    public static final int LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE = 1_000_000;
    public static final int DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE = 20_000_000;
    public static final int LEGACY_DEFAULT_MAX_SLICE_MILLIS = 40;
    public static final int LEGACY_V4_DEFAULT_MAX_SLICE_MILLIS = 150;
    public static final int DEFAULT_MAX_SLICE_MILLIS = 40;
    public static final int MIN_SLICE_MILLIS = 5;
    public static final int MAX_SLICE_MILLIS = 500;
    public static final boolean DEFAULT_UNLIMITED_EXECUTION_SPEED = true;
    public static final String DISK_FLUSH_MODE_COALESCED = "COALESCED";
    public static final String DISK_FLUSH_MODE_STRICT = "STRICT";
    public static final String DEFAULT_DISK_FLUSH_MODE = DISK_FLUSH_MODE_COALESCED;

    public static final String UEFI_ENGINE_BUILTIN = "builtin";
    public static final String UEFI_ENGINE_EDK2 = "edk2";
    public static final String DEFAULT_UEFI_ENGINE = UEFI_ENGINE_BUILTIN;
    public static final int DEFAULT_UEFI_BOOT_TIMEOUT_SECONDS = 3;
    public static final int MIN_UEFI_BOOT_TIMEOUT_SECONDS = 0;
    public static final int MAX_UEFI_BOOT_TIMEOUT_SECONDS = 30;
    public static final int DEFAULT_SMP_HARTS = 0;
    public static final int MIN_SMP_HARTS = 0;
    public static final int MAX_SMP_HARTS = 8;

    public static final int DEFAULT_T4_SCREEN_MAX_WIDTH = 8;
    public static final int DEFAULT_T4_SCREEN_MAX_HEIGHT = 6;
    public static final int MIN_T4_SCREEN_MAX_DIM = 1;
    public static final int MAX_T4_SCREEN_MAX_DIM = 16;
    public static final int DEFAULT_T4_PIXELS_PER_BLOCK = 512;
    public static final int MIN_T4_PIXELS_PER_BLOCK = 128;
    public static final int MAX_T4_PIXELS_PER_BLOCK = 1920;

    public static final String SCREEN_T4_CODEC_AUTO = "auto";
    public static final String SCREEN_T4_CODEC_H264 = "h264";
    public static final String SCREEN_T4_CODEC_STREAM_V3 = "stream_v3";
    public static final String DEFAULT_SCREEN_T4_VIDEO_CODEC = SCREEN_T4_CODEC_AUTO;
    public static final int DEFAULT_SCREEN_T4_H264_QP = 26;
    public static final int MIN_SCREEN_T4_H264_QP = 10;
    public static final int MAX_SCREEN_T4_H264_QP = 42;
    public static final int DEFAULT_SCREEN_T4_H264_KEYFRAME_INTERVAL = 60;
    public static final int MIN_SCREEN_T4_H264_KEYFRAME_INTERVAL = 1;
    public static final int MAX_SCREEN_T4_H264_KEYFRAME_INTERVAL = 300;

    public static final String VM_INPUT_RELEASE_BOTH = "BOTH";
    public static final String VM_INPUT_RELEASE_RCTRL = "RCTRL";
    public static final String VM_INPUT_RELEASE_CTRL_ALT = "CTRL_ALT";
    public static final String VM_INPUT_RELEASE_RALT = "RALT";
    public static final String VM_INPUT_RELEASE_SCROLL = "SCROLL";
    public static final String DEFAULT_VM_INPUT_RELEASE_KEY = VM_INPUT_RELEASE_BOTH;
    public static final boolean DEFAULT_VM_INPUT_AUTO_CAPTURE_ON_CLICK = true;
    public static final double DEFAULT_VM_INPUT_MOUSE_SENSITIVITY = 1.0D;
    public static final double MIN_VM_INPUT_MOUSE_SENSITIVITY = 0.1D;
    public static final double MAX_VM_INPUT_MOUSE_SENSITIVITY = 4.0D;

    public static final boolean DEFAULT_ENABLE_IN_GAME_VIRTUAL_LAN = true;
    public static final int DEFAULT_VIRTUAL_LAN_OC_PORT = 65022;
    public static final int MIN_VIRTUAL_LAN_OC_PORT = 1;
    public static final int MAX_VIRTUAL_LAN_OC_PORT = 65535;
    public static final int DEFAULT_MAX_LAN_PACKETS_PER_TICK = 64;
    public static final int MIN_MAX_LAN_PACKETS_PER_TICK = 1;
    public static final int MAX_MAX_LAN_PACKETS_PER_TICK = 512;
    public static final int DEFAULT_MAX_LAN_BROADCAST_PER_SEC = 64;
    public static final int MIN_MAX_LAN_BROADCAST_PER_SEC = 1;
    public static final int MAX_MAX_LAN_BROADCAST_PER_SEC = 1024;

    public static final int DEFAULT_AUDIO_HEADPHONE_RANGE = 64;
    public static final int MIN_AUDIO_HEADPHONE_RANGE = 8;
    public static final int MAX_AUDIO_HEADPHONE_RANGE = 256;
    public static final int DEFAULT_SMART_TERMINAL_RANGE = 64;
    public static final int MIN_SMART_TERMINAL_RANGE = 8;
    public static final int MAX_SMART_TERMINAL_RANGE = 256;
    public static final int DEFAULT_AUDIO_OPUS_STEREO_BITRATE_KBPS = 96;
    public static final int DEFAULT_AUDIO_OPUS_MONO_BITRATE_KBPS = 64;
    public static final int MIN_AUDIO_OPUS_BITRATE_KBPS = 16;
    public static final int MAX_AUDIO_OPUS_BITRATE_KBPS = 256;
    public static final boolean DEFAULT_ENABLE_CUSTOM_RECIPES = true;

    public static final boolean DEFAULT_ENABLE_AUTO_REGION_COMPACTION = true;
    public static final int DEFAULT_REGION_COMPACTION_MIN_DEAD_MIB = 8;
    public static final int MIN_REGION_COMPACTION_MIN_DEAD_MIB = 1;
    public static final int MAX_REGION_COMPACTION_MIN_DEAD_MIB = 1024;
    public static final int DEFAULT_REGION_COMPACTION_MIN_DEAD_PERCENT = 50;
    public static final int MIN_REGION_COMPACTION_MIN_DEAD_PERCENT = 10;
    public static final int MAX_REGION_COMPACTION_MIN_DEAD_PERCENT = 99;

    private static final int DEFAULT_INSTRUCTIONS_PER_TICK_SLICE = 50000;
    private static final int DEFAULT_MIN_RAM_BYTES = 64 * 1024;
    private static final int DEFAULT_MAX_VALUE_HANDLES = 256;

    public static int configVersion = CURRENT_CONFIG_VERSION;
    public static int instructionsPerTickSlice = DEFAULT_INSTRUCTIONS_PER_TICK_SLICE;
    public static int linuxInstructionsPerTickSlice = DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE;
    public static boolean unlimitedExecutionSpeed = DEFAULT_UNLIMITED_EXECUTION_SPEED;
    public static int maxSliceMillis = DEFAULT_MAX_SLICE_MILLIS;
    public static String diskFlushMode = DEFAULT_DISK_FLUSH_MODE;
    public static int maxRamMiB = DEFAULT_MAX_RAM_MIB;
    /**
     * Legacy signed 32-bit byte mirror of {@link #maxRamMiB} (clamped to {@link Integer#MAX_VALUE})
     * kept for backward compatibility with existing callers and tests. Prefer {@link #getMaxRamBytes()}.
     */
    public static int maxRamBytes = DEFAULT_MAX_RAM_BYTES;
    private static int syncedMaxRamBytes = DEFAULT_MAX_RAM_BYTES;
    public static int minRamBytes = DEFAULT_MIN_RAM_BYTES;
    public static int maxValueHandles = DEFAULT_MAX_VALUE_HANDLES;
    public static boolean enableDebugLogging = false;
    public static boolean enableNativeAccelerator = true;
    public static boolean enableNativeJit = true;
    /**
     * Number of symmetric RISC-V harts (vCPUs) for MTTCG SMP execution: {@code 0} = automatic
     * ({@code clamp(availableProcessors / 2, 1, 4)} for T3/T4 CPUs; T1=1, T2=min(2, auto)), or
     * explicit {@code 1..8} override ({@code 1} preserves the zero-overhead single-hart fast path).
     */
    public static int smpHarts = DEFAULT_SMP_HARTS;
    /**
     * When {@code true} (default), Linux/EDK II vCPU harts run on dedicated background daemon
     * threads decoupled from OpenComputers' 20-TPS {@code runThreaded()} loop with sub-millisecond
     * {@code WFI} wakeup and zero {@code synchronized(machine)} server-thread contention.
     */
    public static boolean enableDecoupledVcpuThread = true;
    /**
     * When {@code true} (default), EDK II UEFI mode exposes HDDs as VirtIO-PCI modern block devices
     * behind a QEMU-{@code virt} generic PCIe host bridge (required by Windows/NT-family guests);
     * when {@code false}, HDDs stay on legacy VirtIO-MMIO.
     */
    public static boolean edk2VirtioPciBlock = true;
    public static int t4ScreenMaxWidth = DEFAULT_T4_SCREEN_MAX_WIDTH;
    public static int t4ScreenMaxHeight = DEFAULT_T4_SCREEN_MAX_HEIGHT;
    public static int t4PixelsPerBlock = DEFAULT_T4_PIXELS_PER_BLOCK;
    public static String screenT4VideoCodec = DEFAULT_SCREEN_T4_VIDEO_CODEC;
    public static int screenT4H264Qp = DEFAULT_SCREEN_T4_H264_QP;
    public static int screenT4H264KeyframeInterval = DEFAULT_SCREEN_T4_H264_KEYFRAME_INTERVAL;
    public static boolean screenT4ForceNetworkCodecInSingleplayer = false;
    public static String defaultUefiEngine = DEFAULT_UEFI_ENGINE;
    public static int uefiBootTimeoutSeconds = DEFAULT_UEFI_BOOT_TIMEOUT_SECONDS;
    public static String vmInputReleaseKey = DEFAULT_VM_INPUT_RELEASE_KEY;
    public static boolean vmInputAutoCaptureOnClick = DEFAULT_VM_INPUT_AUTO_CAPTURE_ON_CLICK;
    public static double vmInputMouseSensitivity = DEFAULT_VM_INPUT_MOUSE_SENSITIVITY;
    public static boolean enableInGameVirtualLan = DEFAULT_ENABLE_IN_GAME_VIRTUAL_LAN;
    public static int virtualLanOcPort = DEFAULT_VIRTUAL_LAN_OC_PORT;
    public static int maxLanPacketsPerTick = DEFAULT_MAX_LAN_PACKETS_PER_TICK;
    public static int maxLanBroadcastPerSec = DEFAULT_MAX_LAN_BROADCAST_PER_SEC;
    public static int audioHeadphoneRange = DEFAULT_AUDIO_HEADPHONE_RANGE;
    public static int smartTerminalRange = DEFAULT_SMART_TERMINAL_RANGE;
    public static int audioOpusStereoBitrateKbps = DEFAULT_AUDIO_OPUS_STEREO_BITRATE_KBPS;
    public static int audioOpusMonoBitrateKbps = DEFAULT_AUDIO_OPUS_MONO_BITRATE_KBPS;
    public static boolean audioForceNetworkCodecInSingleplayer = false;
    public static boolean enableCustomRecipes = DEFAULT_ENABLE_CUSTOM_RECIPES;
    public static boolean enableAutoRegionCompaction = DEFAULT_ENABLE_AUTO_REGION_COMPACTION;
    public static int regionCompactionMinDeadMiB = DEFAULT_REGION_COMPACTION_MIN_DEAD_MIB;
    public static int regionCompactionMinDeadPercent = DEFAULT_REGION_COMPACTION_MIN_DEAD_PERCENT;

    private OcRiscVConfig() {}

    /**
     * Returns the effective maximum guest RAM in bytes as a 64-bit {@code long}
     * (supporting up to {@link #MAX_MAX_RAM_MIB} MiB = 16 GiB without 32-bit overflow).
     */
    public static long getMaxRamBytes() {
        if (maxRamBytes != syncedMaxRamBytes) {
            return Math.max(0L, (long) maxRamBytes);
        }
        long clampedMiB = Math.max(MIN_MAX_RAM_MIB, Math.min(MAX_MAX_RAM_MIB, maxRamMiB));
        return clampedMiB * 1024L * 1024L;
    }

    /**
     * Updates {@link #maxRamMiB} and synchronizes the legacy {@link #maxRamBytes} mirror.
     */
    public static void setMaxRamMiB(int mib) {
        int clamped = Math.max(MIN_MAX_RAM_MIB, Math.min(MAX_MAX_RAM_MIB, mib));
        maxRamMiB = clamped;
        long bytes = (long) clamped * 1024L * 1024L;
        maxRamBytes = (int) Math.min(bytes, (long) Integer.MAX_VALUE);
        syncedMaxRamBytes = maxRamBytes;
    }

    public static boolean isStrictDiskFlushMode() {
        return DISK_FLUSH_MODE_STRICT.equalsIgnoreCase(diskFlushMode);
    }

    public static String normalizeDiskFlushMode(String raw) {
        if (DISK_FLUSH_MODE_STRICT.equalsIgnoreCase(raw)) {
            return DISK_FLUSH_MODE_STRICT;
        }
        return DISK_FLUSH_MODE_COALESCED;
    }

    public static String normalizeUefiEngine(String raw) {
        if (UEFI_ENGINE_EDK2.equalsIgnoreCase(raw)) {
            return UEFI_ENGINE_EDK2;
        }
        return UEFI_ENGINE_BUILTIN;
    }

    public static boolean isEdk2DefaultUefiEngine() {
        return UEFI_ENGINE_EDK2.equalsIgnoreCase(defaultUefiEngine);
    }

    public static int getUefiBootTimeoutSecondsClamped() {
        return Math.max(
            MIN_UEFI_BOOT_TIMEOUT_SECONDS,
            Math.min(MAX_UEFI_BOOT_TIMEOUT_SECONDS, uefiBootTimeoutSeconds));
    }

    public static int getUefiBootTimeoutMillis() {
        return getUefiBootTimeoutSecondsClamped() * 1000;
    }

    public static String normalizeScreenT4VideoCodec(String raw) {
        if (SCREEN_T4_CODEC_H264.equalsIgnoreCase(raw)) {
            return SCREEN_T4_CODEC_H264;
        }
        if (SCREEN_T4_CODEC_STREAM_V3.equalsIgnoreCase(raw)) {
            return SCREEN_T4_CODEC_STREAM_V3;
        }
        return SCREEN_T4_CODEC_AUTO;
    }

    public static int getScreenT4H264QpClamped() {
        return Math.max(MIN_SCREEN_T4_H264_QP, Math.min(MAX_SCREEN_T4_H264_QP, screenT4H264Qp));
    }

    public static int getScreenT4H264KeyframeIntervalClamped() {
        return Math.max(
            MIN_SCREEN_T4_H264_KEYFRAME_INTERVAL,
            Math.min(MAX_SCREEN_T4_H264_KEYFRAME_INTERVAL, screenT4H264KeyframeInterval));
    }

    public static String normalizeVmInputReleaseKey(String raw) {
        if (raw == null) {
            return DEFAULT_VM_INPUT_RELEASE_KEY;
        }
        String trimmed = raw.trim();
        if (VM_INPUT_RELEASE_RCTRL.equalsIgnoreCase(trimmed)) {
            return VM_INPUT_RELEASE_RCTRL;
        }
        if (VM_INPUT_RELEASE_CTRL_ALT.equalsIgnoreCase(trimmed)) {
            return VM_INPUT_RELEASE_CTRL_ALT;
        }
        if (VM_INPUT_RELEASE_RALT.equalsIgnoreCase(trimmed)) {
            return VM_INPUT_RELEASE_RALT;
        }
        if (VM_INPUT_RELEASE_SCROLL.equalsIgnoreCase(trimmed)) {
            return VM_INPUT_RELEASE_SCROLL;
        }
        return VM_INPUT_RELEASE_BOTH;
    }

    public static double clampVmInputMouseSensitivity(double raw) {
        if (Double.isNaN(raw) || Double.isInfinite(raw)) {
            return DEFAULT_VM_INPUT_MOUSE_SENSITIVITY;
        }
        return Math.max(MIN_VM_INPUT_MOUSE_SENSITIVITY, Math.min(MAX_VM_INPUT_MOUSE_SENSITIVITY, raw));
    }

    public static double getVmInputMouseSensitivityClamped() {
        return clampVmInputMouseSensitivity(vmInputMouseSensitivity);
    }

    public static int getVirtualLanOcPortClamped() {
        return Math.max(MIN_VIRTUAL_LAN_OC_PORT, Math.min(MAX_VIRTUAL_LAN_OC_PORT, virtualLanOcPort));
    }

    public static int getMaxLanPacketsPerTickClamped() {
        return Math.max(MIN_MAX_LAN_PACKETS_PER_TICK, Math.min(MAX_MAX_LAN_PACKETS_PER_TICK, maxLanPacketsPerTick));
    }

    public static int getMaxLanBroadcastPerSecClamped() {
        return Math.max(MIN_MAX_LAN_BROADCAST_PER_SEC, Math.min(MAX_MAX_LAN_BROADCAST_PER_SEC, maxLanBroadcastPerSec));
    }

    public static int getAudioHeadphoneRangeClamped() {
        return Math.max(MIN_AUDIO_HEADPHONE_RANGE, Math.min(MAX_AUDIO_HEADPHONE_RANGE, audioHeadphoneRange));
    }

    public static int getSmartTerminalRangeClamped() {
        return Math.max(MIN_SMART_TERMINAL_RANGE, Math.min(MAX_SMART_TERMINAL_RANGE, smartTerminalRange));
    }

    public static int getAudioOpusStereoBitrateBps() {
        int kbps = Math
            .max(MIN_AUDIO_OPUS_BITRATE_KBPS, Math.min(MAX_AUDIO_OPUS_BITRATE_KBPS, audioOpusStereoBitrateKbps));
        return kbps * 1000;
    }

    public static int getAudioOpusMonoBitrateBps() {
        int kbps = Math
            .max(MIN_AUDIO_OPUS_BITRATE_KBPS, Math.min(MAX_AUDIO_OPUS_BITRATE_KBPS, audioOpusMonoBitrateKbps));
        return kbps * 1000;
    }

    public static int getRegionCompactionMinDeadMiBClamped() {
        return Math.max(
            MIN_REGION_COMPACTION_MIN_DEAD_MIB,
            Math.min(MAX_REGION_COMPACTION_MIN_DEAD_MIB, regionCompactionMinDeadMiB));
    }

    public static int getRegionCompactionMinDeadPercentClamped() {
        return Math.max(
            MIN_REGION_COMPACTION_MIN_DEAD_PERCENT,
            Math.min(MAX_REGION_COMPACTION_MIN_DEAD_PERCENT, regionCompactionMinDeadPercent));
    }

    /**
     * Resolves the effective MTTCG SMP hart count ({@code 1..8}) for a computer with OpenComputers
     * CPU tier {@code cpuTier} ({@code 0} = Tier 1 -> 1 hart, {@code 1} = Tier 2 -> up to 2 harts,
     * {@code >= 2} or {@code < 0} unknown/test -> full configured count).
     */
    public static int resolveSmpHarts(int cpuTier) {
        int requested = smpHarts;
        int base;
        if (requested <= 0) {
            base = Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
        } else {
            base = Math.max(1, Math.min(MAX_SMP_HARTS, requested));
        }
        if (cpuTier == 0) {
            return 1;
        }
        if (cpuTier == 1) {
            return Math.min(2, base);
        }
        return base;
    }

    public static void synchronizeConfiguration(File configFile) {
        Configuration cfg = new Configuration(configFile);
        ConfigCategory general = cfg.getCategory(Configuration.CATEGORY_GENERAL);
        boolean hadMaxRamMiB = general.containsKey("maxRamMiB");
        Property legacyMaxRamProp = general.get("maxRamBytes");

        int readConfigVersion = cfg.getInt(
            "configVersion",
            Configuration.CATEGORY_GENERAL,
            1,
            1,
            Integer.MAX_VALUE,
            "Internal configuration schema version used for automatic setting migrations.");

        instructionsPerTickSlice = cfg.getInt(
            "instructionsPerTickSlice",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_INSTRUCTIONS_PER_TICK_SLICE,
            1000,
            100_000_000,
            "Maximum RV64 instructions executed per OpenComputers worker slice before yielding.");

        linuxInstructionsPerTickSlice = cfg.getInt(
            "linuxInstructionsPerTickSlice",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            10_000,
            1_000_000_000,
            "Maximum RV64GC instructions executed per OpenComputers worker slice in Linux mode.");

        unlimitedExecutionSpeed = cfg.getBoolean(
            "unlimitedExecutionSpeed",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_UNLIMITED_EXECUTION_SPEED,
            "If true, disables the per-tick instruction cap so the RISC-V CPU runs at full host/JIT speed bounded only by cooperative maxSliceMillis yield slices.");

        maxSliceMillis = cfg.getInt(
            "maxSliceMillis",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MAX_SLICE_MILLIS,
            MIN_SLICE_MILLIS,
            MAX_SLICE_MILLIS,
            "Maximum wall-clock milliseconds per cooperative CPU execution slice before yielding for OC scheduling and server shutdown.");

        String rawFlushMode = cfg.getString(
            "diskFlushMode",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_DISK_FLUSH_MODE,
            "Sparse virtual disk (.svhd) durability mode for guest VIRTIO_BLK_T_FLUSH barriers: COALESCED (coalesced background FD.sync every ~250ms, synchronous FD.sync on close/save/shutdown) or STRICT (synchronous FD.sync on every guest flush).",
            new String[] { DISK_FLUSH_MODE_COALESCED, DISK_FLUSH_MODE_STRICT });
        diskFlushMode = normalizeDiskFlushMode(rawFlushMode);

        maxRamMiB = cfg.getInt(
            "maxRamMiB",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MAX_RAM_MIB,
            MIN_MAX_RAM_MIB,
            MAX_MAX_RAM_MIB,
            "Maximum guest RAM in MiB allocated to a single RISC-V VM (default: 1024 = 1 GiB).");

        minRamBytes = cfg.getInt(
            "minRamBytes",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MIN_RAM_BYTES,
            4096,
            1024 * 1024,
            "Minimum guest RAM in bytes required to boot a RISC-V computer.");

        maxValueHandles = cfg.getInt(
            "maxValueHandles",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MAX_VALUE_HANDLES,
            16,
            4096,
            "Maximum number of live OpenComputers Value userdata handles per machine.");

        enableDebugLogging = cfg.getBoolean(
            "enableDebugLogging",
            Configuration.CATEGORY_GENERAL,
            false,
            "If true, SYS_DEBUG_LOG syscalls write messages to the Minecraft server log.");

        enableNativeAccelerator = cfg.getBoolean(
            "enableNativeAccelerator",
            Configuration.CATEGORY_GENERAL,
            true,
            "If true, uses the bundled native C11 JNI RV64GC accelerator when available (falls back to pure Java otherwise).");

        enableNativeJit = cfg.getBoolean(
            "enableNativeJit",
            Configuration.CATEGORY_GENERAL,
            true,
            "Enable QEMU TCG-style x86-64 or AArch64 dynamic binary translation (JIT) inside the JNI native accelerator (requires enableNativeAccelerator=true).");

        smpHarts = cfg.getInt(
            "smpHarts",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_SMP_HARTS,
            MIN_SMP_HARTS,
            MAX_SMP_HARTS,
            "Number of symmetric RISC-V MTTCG SMP harts (vCPUs): 0 = auto (clamp(hostCores/2, 1..4) for T3/Creative CPUs; T1=1, T2<=2), or 1..8 explicit override (1 = single-hart fast path).");

        enableDecoupledVcpuThread = cfg.getBoolean(
            "enableDecoupledVcpuThread",
            Configuration.CATEGORY_GENERAL,
            true,
            "If true, runs Linux/EDK II RISC-V vCPU harts on dedicated background daemon threads with sub-millisecond WFI wakeup, eliminating 20-TPS runThreaded() and Machine monitor latency.");

        edk2VirtioPciBlock = cfg.getBoolean(
            "edk2VirtioPciBlock",
            Configuration.CATEGORY_GENERAL,
            true,
            "If true, EDK II UEFI mode attaches HDDs as VirtIO-PCI 1.0 block devices (1af4:1042) on a QEMU-virt PCIe ECAM host bridge (needed by Windows/NT-family guests); if false, HDDs use legacy VirtIO-MMIO.");

        t4ScreenMaxWidth = cfg.getInt(
            "t4ScreenMaxWidth",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_T4_SCREEN_MAX_WIDTH,
            MIN_T4_SCREEN_MAX_DIM,
            MAX_T4_SCREEN_MAX_DIM,
            "Maximum horizontal block width of a Tier 4 TrueColor Screen multiblock (default: 8).");

        t4ScreenMaxHeight = cfg.getInt(
            "t4ScreenMaxHeight",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_T4_SCREEN_MAX_HEIGHT,
            MIN_T4_SCREEN_MAX_DIM,
            MAX_T4_SCREEN_MAX_DIM,
            "Maximum vertical block height of a Tier 4 TrueColor Screen multiblock (default: 6).");

        t4PixelsPerBlock = cfg.getInt(
            "t4PixelsPerBlock",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_T4_PIXELS_PER_BLOCK,
            MIN_T4_PIXELS_PER_BLOCK,
            MAX_T4_PIXELS_PER_BLOCK,
            "Target base pixels per block for Tier 4 Screen multiblock auto-resolution scaling (clamped to <= 1920x1200, default: 512).");

        String rawScreenT4Codec = cfg.getString(
            "screenT4VideoCodec",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_SCREEN_T4_VIDEO_CODEC,
            "Tier 4 Screen network streaming video codec: 'auto' (lossless Stream V3 for small static edits <5% dirty, native H.264 Annex-B for scrolling TTY/motion >=5% dirty with idle lossless settle), 'h264' (always native H.264 when negotiated), or 'stream_v3' (pure Java lossless/RGB565 Stream V3).",
            new String[] { SCREEN_T4_CODEC_AUTO, SCREEN_T4_CODEC_H264, SCREEN_T4_CODEC_STREAM_V3 });
        screenT4VideoCodec = normalizeScreenT4VideoCodec(rawScreenT4Codec);

        screenT4H264Qp = cfg.getInt(
            "screenT4H264Qp",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_SCREEN_T4_H264_QP,
            MIN_SCREEN_T4_H264_QP,
            MAX_SCREEN_T4_H264_QP,
            "Quantization parameter (QP) for Tier 4 Screen native H.264 Constrained Baseline encoder (10=near-lossless..42=lowest bitrate, default: 26).");

        screenT4H264KeyframeInterval = cfg.getInt(
            "screenT4H264KeyframeInterval",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_SCREEN_T4_H264_KEYFRAME_INTERVAL,
            MIN_SCREEN_T4_H264_KEYFRAME_INTERVAL,
            MAX_SCREEN_T4_H264_KEYFRAME_INTERVAL,
            "Maximum frames between IDR keyframes for Tier 4 Screen native H.264 streaming (1..300, default: 60).");

        screenT4ForceNetworkCodecInSingleplayer = cfg.getBoolean(
            "screenT4ForceNetworkCodecInSingleplayer",
            Configuration.CATEGORY_GENERAL,
            false,
            "If true, disables the zero-copy same-JVM singleplayer direct swapchain bypass and forces networked Stream V3/H.264 encoding in singleplayer (useful for testing/benchmarking the network codec).");

        String rawUefiEngine = cfg.getString(
            "defaultUefiEngine",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_UEFI_ENGINE,
            "Default UEFI firmware engine for EEPROM (RISC-V Linux) ('OCLINUX1') when RAM >= 64 MiB and UEFI media is present: 'builtin' (default fast HLE UEFI) or 'edk2' (opt-in TianoCore EDK II UEFI). EEPROM (EDK II UEFI) ('OCEDK2V1') always uses TianoCore EDK II.",
            new String[] { UEFI_ENGINE_BUILTIN, UEFI_ENGINE_EDK2 });
        defaultUefiEngine = normalizeUefiEngine(rawUefiEngine);

        uefiBootTimeoutSeconds = cfg.getInt(
            "uefiBootTimeoutSeconds",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_UEFI_BOOT_TIMEOUT_SECONDS,
            MIN_UEFI_BOOT_TIMEOUT_SECONDS,
            MAX_UEFI_BOOT_TIMEOUT_SECONDS,
            "Boot menu wait timeout in seconds exposed to TianoCore EDK II UEFI via fw_cfg etc/boot-menu-wait (0..30, default: 3).");

        String rawReleaseKey = cfg.getString(
            "vmInputReleaseKey",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_VM_INPUT_RELEASE_KEY,
            "Hotkey that releases Tier 4 Screen VM input capture back to Minecraft: BOTH (Right Ctrl or Left Ctrl+Left Alt, default), RCTRL (Right Ctrl only), CTRL_ALT (Left Ctrl+Left Alt only), RALT (Right Alt only), or SCROLL (Scroll Lock only).",
            new String[] { VM_INPUT_RELEASE_BOTH, VM_INPUT_RELEASE_RCTRL, VM_INPUT_RELEASE_CTRL_ALT,
                VM_INPUT_RELEASE_RALT, VM_INPUT_RELEASE_SCROLL });
        vmInputReleaseKey = normalizeVmInputReleaseKey(rawReleaseKey);

        vmInputAutoCaptureOnClick = cfg.getBoolean(
            "vmInputAutoCaptureOnClick",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_VM_INPUT_AUTO_CAPTURE_ON_CLICK,
            "If true, left-clicking inside the Tier 4 Screen viewport automatically enters VM input capture (like VMware/VirtualBox/QEMU). If false, capture is entered manually via the Capture button or Right Ctrl+G.");

        Property sensProp = cfg.get(
            Configuration.CATEGORY_GENERAL,
            "vmInputMouseSensitivity",
            DEFAULT_VM_INPUT_MOUSE_SENSITIVITY,
            "Grabbed mouse pointer sensitivity multiplier inside Tier 4 Screen VM input capture (0.1..4.0, default: 1.0).",
            MIN_VM_INPUT_MOUSE_SENSITIVITY,
            MAX_VM_INPUT_MOUSE_SENSITIVITY);
        vmInputMouseSensitivity = clampVmInputMouseSensitivity(sensProp.getDouble(DEFAULT_VM_INPUT_MOUSE_SENSITIVITY));

        enableInGameVirtualLan = cfg.getBoolean(
            "enableInGameVirtualLan",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_ENABLE_IN_GAME_VIRTUAL_LAN,
            "If true, RISC-V VMs with an OpenComputers Internet Card attach a zero-slot private OC network endpoint for in-game VM<->VM L2 Ethernet LAN (10.0.0.0/8) and VM<->OC-Lua modem bridge (10.0.2.3 / oc-modem.oc) over Patch Cables, Jacks, Switches, and Relays.");

        virtualLanOcPort = cfg.getInt(
            "virtualLanOcPort",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_VIRTUAL_LAN_OC_PORT,
            MIN_VIRTUAL_LAN_OC_PORT,
            MAX_VIRTUAL_LAN_OC_PORT,
            "OpenComputers network packet port used to encapsulate in-game VM<->VM raw L2 Ethernet II frames (1..65535, default: 65022).");

        maxLanPacketsPerTick = cfg.getInt(
            "maxLanPacketsPerTick",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MAX_LAN_PACKETS_PER_TICK,
            MIN_MAX_LAN_PACKETS_PER_TICK,
            MAX_MAX_LAN_PACKETS_PER_TICK,
            "Maximum outbound in-game virtual LAN / OC modem packets drained per VM per Minecraft server tick (1..512, default: 64).");

        maxLanBroadcastPerSec = cfg.getInt(
            "maxLanBroadcastPerSec",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MAX_LAN_BROADCAST_PER_SEC,
            MIN_MAX_LAN_BROADCAST_PER_SEC,
            MAX_MAX_LAN_BROADCAST_PER_SEC,
            "Maximum L2 broadcast/flood frames per VM per second allowed onto the in-game OC virtual LAN (broadcast storm cap, 1..1024, default: 64).");

        audioHeadphoneRange = cfg.getInt(
            "audioHeadphoneRange",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_AUDIO_HEADPHONE_RANGE,
            MIN_AUDIO_HEADPHONE_RANGE,
            MAX_AUDIO_HEADPHONE_RANGE,
            "Maximum wireless distance in blocks for private stereo Headphones and Boom-Mic Headset playback/capture (8..256, default: 64).");

        smartTerminalRange = cfg.getInt(
            "smartTerminalRange",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_SMART_TERMINAL_RANGE,
            MIN_SMART_TERMINAL_RANGE,
            MAX_SMART_TERMINAL_RANGE,
            "Default wireless distance in blocks for handheld Smart Terminal connections to Smart Terminal Servers and Tier 4 Screens (8..256, default: 64).");

        audioOpusStereoBitrateKbps = cfg.getInt(
            "audioOpusStereoBitrateKbps",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_AUDIO_OPUS_STEREO_BITRATE_KBPS,
            MIN_AUDIO_OPUS_BITRATE_KBPS,
            MAX_AUDIO_OPUS_BITRATE_KBPS,
            "Target RFC 6716 Opus CELT bitrate in kbps for multiplayer stereo Headphones/Headset audio streams (16..256, default: 96).");

        audioOpusMonoBitrateKbps = cfg.getInt(
            "audioOpusMonoBitrateKbps",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_AUDIO_OPUS_MONO_BITRATE_KBPS,
            MIN_AUDIO_OPUS_BITRATE_KBPS,
            MAX_AUDIO_OPUS_BITRATE_KBPS,
            "Target RFC 6716 Opus CELT bitrate in kbps for multiplayer mono 3D Speaker and Microphone audio streams (16..256, default: 64).");

        audioForceNetworkCodecInSingleplayer = cfg.getBoolean(
            "audioForceNetworkCodecInSingleplayer",
            Configuration.CATEGORY_GENERAL,
            false,
            "If true, disables the zero-copy same-JVM singleplayer direct audio ring buffer bypass and forces networked Opus/ADPCM encoding in singleplayer (useful for testing/benchmarking).");

        enableCustomRecipes = cfg.getBoolean(
            "enableCustomRecipes",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_ENABLE_CUSTOM_RECIPES,
            "If true, loads crafting recipes from config/ocriscv/recipes.json (auto-generating the file with all default recipes on first launch). If false, registers built-in default recipes directly.");

        enableAutoRegionCompaction = cfg.getBoolean(
            "enableAutoRegionCompaction",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_ENABLE_AUTO_REGION_COMPACTION,
            "If true, automatically compacts bloated Anvil .mca region files (e.g. leftover dead trailing sectors from legacy oversized chunks) safely on server startup (before world load) and server stop.");

        regionCompactionMinDeadMiB = cfg.getInt(
            "regionCompactionMinDeadMiB",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_REGION_COMPACTION_MIN_DEAD_MIB,
            MIN_REGION_COMPACTION_MIN_DEAD_MIB,
            MAX_REGION_COMPACTION_MIN_DEAD_MIB,
            "Minimum reclaimable dead bytes (in MiB) in an Anvil .mca region file before automatic compaction runs (1..1024, default: 8).");

        regionCompactionMinDeadPercent = cfg.getInt(
            "regionCompactionMinDeadPercent",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_REGION_COMPACTION_MIN_DEAD_PERCENT,
            MIN_REGION_COMPACTION_MIN_DEAD_PERCENT,
            MAX_REGION_COMPACTION_MIN_DEAD_PERCENT,
            "Minimum percentage of dead/unreferenced space in an Anvil .mca region file before automatic compaction runs (10..99, default: 50).");

        boolean migrated = false;
        if (readConfigVersion < CURRENT_CONFIG_VERSION) {
            if (readConfigVersion < 6 && legacyMaxRamProp != null) {
                int legacyBytes = legacyMaxRamProp.getInt(DEFAULT_MAX_RAM_BYTES);
                if (!hadMaxRamMiB) {
                    if (readConfigVersion < 2 && legacyBytes == LEGACY_DEFAULT_MAX_RAM_BYTES) {
                        maxRamMiB = DEFAULT_MAX_RAM_MIB;
                        OcRiscVMod.LOG.info(
                            "Migrated legacy ocriscv.cfg maxRamBytes={} (16 MiB) to maxRamMiB={} (1 GiB) for UEFI/Linux compatibility.",
                            LEGACY_DEFAULT_MAX_RAM_BYTES,
                            DEFAULT_MAX_RAM_MIB);
                    } else if (legacyBytes >= 64 * 1024 && legacyBytes != DEFAULT_MAX_RAM_BYTES) {
                        int migratedMiB = (int) Math.max(
                            MIN_MAX_RAM_MIB,
                            Math.min(MAX_MAX_RAM_MIB, ((long) legacyBytes + (1024L * 1024L) - 1L) / (1024L * 1024L)));
                        maxRamMiB = migratedMiB;
                        OcRiscVMod.LOG
                            .info("Migrated ocriscv.cfg maxRamBytes={} to maxRamMiB={} MiB.", legacyBytes, migratedMiB);
                    } else {
                        maxRamMiB = DEFAULT_MAX_RAM_MIB;
                    }
                    Property maxRamMiBProp = general.get("maxRamMiB");
                    if (maxRamMiBProp != null) {
                        maxRamMiBProp.set(maxRamMiB);
                    }
                }
                general.remove("maxRamBytes");
            }
            if (readConfigVersion < 3
                && linuxInstructionsPerTickSlice == LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE) {
                linuxInstructionsPerTickSlice = DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE;
                Property linuxSliceProp = general.get("linuxInstructionsPerTickSlice");
                if (linuxSliceProp != null) {
                    linuxSliceProp.set(DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE);
                }
                OcRiscVMod.LOG.info(
                    "Migrated legacy ocriscv.cfg linuxInstructionsPerTickSlice from {} to {} for smooth native/JIT Linux performance.",
                    LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
                    DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE);
            }
            if (readConfigVersion < 4) {
                if (!unlimitedExecutionSpeed) {
                    unlimitedExecutionSpeed = DEFAULT_UNLIMITED_EXECUTION_SPEED;
                    Property unlimitedProp = general.get("unlimitedExecutionSpeed");
                    if (unlimitedProp != null) {
                        unlimitedProp.set(DEFAULT_UNLIMITED_EXECUTION_SPEED);
                    }
                    OcRiscVMod.LOG.info(
                        "Migrated legacy ocriscv.cfg unlimitedExecutionSpeed from false to true for full OC CPU duty cycle.");
                }
            }
            if (readConfigVersion < 5 && maxSliceMillis == LEGACY_V4_DEFAULT_MAX_SLICE_MILLIS) {
                maxSliceMillis = DEFAULT_MAX_SLICE_MILLIS;
                Property sliceMsProp = general.get("maxSliceMillis");
                if (sliceMsProp != null) {
                    sliceMsProp.set(DEFAULT_MAX_SLICE_MILLIS);
                }
                OcRiscVMod.LOG.info(
                    "Migrated v4 ocriscv.cfg maxSliceMillis from {} ms to {} ms to keep Minecraft server-thread Machine monitor latency under 1 tick.",
                    LEGACY_V4_DEFAULT_MAX_SLICE_MILLIS,
                    DEFAULT_MAX_SLICE_MILLIS);
            }
            Property versionProp = general.get("configVersion");
            if (versionProp != null) {
                versionProp.set(CURRENT_CONFIG_VERSION);
            }
            configVersion = CURRENT_CONFIG_VERSION;
            migrated = true;
        } else {
            configVersion = readConfigVersion;
        }

        long resolvedBytes = (long) Math.max(MIN_MAX_RAM_MIB, Math.min(MAX_MAX_RAM_MIB, maxRamMiB)) * 1024L * 1024L;
        maxRamBytes = (int) Math.min(resolvedBytes, (long) Integer.MAX_VALUE);
        syncedMaxRamBytes = maxRamBytes;

        if (migrated || cfg.hasChanged()) {
            cfg.save();
        }
    }
}
