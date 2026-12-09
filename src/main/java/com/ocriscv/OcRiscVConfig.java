package com.ocriscv;

import java.io.File;

import net.minecraftforge.common.config.Configuration;
import net.minecraftforge.common.config.Property;

/**
 * Forge configuration for OpenComputers RISC-V.
 */
public final class OcRiscVConfig {

    public static final int CURRENT_CONFIG_VERSION = 2;
    public static final int LEGACY_DEFAULT_MAX_RAM_BYTES = 16 * 1024 * 1024;
    public static final int DEFAULT_MAX_RAM_BYTES = 1024 * 1024 * 1024;

    private static final int DEFAULT_INSTRUCTIONS_PER_TICK_SLICE = 50000;
    private static final int DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE = 1_000_000;
    private static final int DEFAULT_MIN_RAM_BYTES = 64 * 1024;
    private static final int DEFAULT_MAX_VALUE_HANDLES = 256;

    public static int configVersion = CURRENT_CONFIG_VERSION;
    public static int instructionsPerTickSlice = DEFAULT_INSTRUCTIONS_PER_TICK_SLICE;
    public static int linuxInstructionsPerTickSlice = DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE;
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
            2_000_000,
            "Maximum RV64 instructions executed per OpenComputers worker slice before yielding.");

        linuxInstructionsPerTickSlice = cfg.getInt(
            "linuxInstructionsPerTickSlice",
            Configuration.CATEGORY_GENERAL,
            DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            10_000,
            20_000_000,
            "Maximum RV64GC instructions executed per OpenComputers worker slice in Linux mode.");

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
            if (maxRamBytes == LEGACY_DEFAULT_MAX_RAM_BYTES) {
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
