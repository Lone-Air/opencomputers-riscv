package com.ocriscv;

import java.io.File;

import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

/**
 * Forge configuration for OpenComputers RISC-V.
 */
public final class OcRiscVConfig {

    public static final int CURRENT_CONFIG_VERSION = 3;
    public static final int LEGACY_DEFAULT_MAX_RAM_BYTES = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_RAM_BYTES = 1024 * 1024 * 1024;
    public static final int LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE = 1_000_000;
    public static final int DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE = 20_000_000;
    public static final int DEFAULT_MAX_SLICE_MILLIS = 40;
    public static final int MIN_SLICE_MILLIS = 5;
    public static final int MAX_SLICE_MILLIS = 500;

    private static final int DEFAULT_INSTRUCTIONS_PER_TICK_SLICE = 50000;
    private static final int DEFAULT_MIN_RAM_BYTES = 64 * 1024;
    private static final int DEFAULT_MAX_VALUE_HANDLES = 256;

    public static int configVersion = CURRENT_CONFIG_VERSION;
    public static int instructionsPerTickSlice = DEFAULT_INSTRUCTIONS_PER_TICK_SLICE;
    public static int linuxInstructionsPerTickSlice = DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE;
    public static boolean unlimitedExecutionSpeed = false;
    public static int maxSliceMillis = DEFAULT_MAX_SLICE_MILLIS;
    public static int maxRamBytes = DEFAULT_MAX_RAM_BYTES;
    public static int minRamBytes = DEFAULT_MIN_RAM_BYTES;
    public static int maxValueHandles = DEFAULT_MAX_VALUE_HANDLES;
    public static boolean enableDebugLogging = false;
    public static boolean enableNativeAccelerator = true;
    public static boolean enableNativeJit = true;

    private OcRiscVConfig() {}

    public static void synchronizeConfiguration(File configFile) {
        Configuration cfg = new Configuration(configFile);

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
            false,
            "If true, disables the per-tick instruction cap so the RISC-V CPU runs at full host/JIT speed bounded only by cooperative maxSliceMillis yield slices.");

        maxSliceMillis = cfg.getInt(
            "maxSliceMillis",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MAX_SLICE_MILLIS,
            MIN_SLICE_MILLIS,
            MAX_SLICE_MILLIS,
            "Maximum wall-clock milliseconds per cooperative CPU execution slice before yielding for screen refresh, keyboard signals, and server shutdown.");

        maxRamBytes = cfg.getInt(
            "maxRamBytes",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_MAX_RAM_BYTES,
            64 * 1024,
            1536 * 1024 * 1024,
            "Maximum guest RAM in bytes allocated to a single RISC-V computer.");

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
            "Enable QEMU TCG-style x86_64 dynamic binary translation (JIT) inside the JNI native accelerator (requires enableNativeAccelerator=true).");

        boolean migrated = false;
        if (readConfigVersion < CURRENT_CONFIG_VERSION) {
            if (readConfigVersion < 2 && maxRamBytes == LEGACY_DEFAULT_MAX_RAM_BYTES) {
                maxRamBytes = DEFAULT_MAX_RAM_BYTES;
                Property maxRamProp = cfg.getCategory(Configuration.CATEGORY_GENERAL)
                    .get("maxRamBytes");
                if (maxRamProp != null) {
                    maxRamProp.set(DEFAULT_MAX_RAM_BYTES);
                }
                OcRiscVMod.LOG.info(
                    "Migrated legacy ocriscv.cfg maxRamBytes from {} (16 MiB) to {} (1024 MiB) for UEFI/Linux compatibility.",
                    LEGACY_DEFAULT_MAX_RAM_BYTES,
                    DEFAULT_MAX_RAM_BYTES);
            }
            if (readConfigVersion < 3
                && linuxInstructionsPerTickSlice == LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE) {
                linuxInstructionsPerTickSlice = DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE;
                Property linuxSliceProp = cfg.getCategory(Configuration.CATEGORY_GENERAL)
                    .get("linuxInstructionsPerTickSlice");
                if (linuxSliceProp != null) {
                    linuxSliceProp.set(DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE);
                }
                OcRiscVMod.LOG.info(
                    "Migrated legacy ocriscv.cfg linuxInstructionsPerTickSlice from {} to {} for smooth native/JIT Linux performance.",
                    LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
                    DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE);
            }
            Property versionProp = cfg.getCategory(Configuration.CATEGORY_GENERAL)
                .get("configVersion");
            if (versionProp != null) {
                versionProp.set(CURRENT_CONFIG_VERSION);
            }
            configVersion = CURRENT_CONFIG_VERSION;
            migrated = true;
        } else {
            configVersion = readConfigVersion;
        }

        if (migrated || cfg.hasChanged()) {
            cfg.save();
        }
    }
}
