package com.ocriscv;

import java.io.File;

import net.minecraftforge.common.config.Configuration;

/**
 * Forge configuration for OpenComputers RISC-V.
 */
public final class OcRiscVConfig {

    public static int instructionsPerTickSlice = 50000;
    public static int linuxInstructionsPerTickSlice = 1_000_000;
    public static int maxRamBytes = 1024 * 1024 * 1024;
    public static int minRamBytes = 64 * 1024;
    public static int maxValueHandles = 256;
    public static boolean enableDebugLogging = false;
    public static boolean enableNativeAccelerator = true;
    public static boolean enableNativeJit = true;

    private OcRiscVConfig() {}

    public static void synchronizeConfiguration(File configFile) {
        Configuration cfg = new Configuration(configFile);

        instructionsPerTickSlice = cfg.getInt(
            "instructionsPerTickSlice",
            Configuration.CATEGORY_GENERAL,
            instructionsPerTickSlice,
            1000,
            2_000_000,
            "Maximum RV64 instructions executed per OpenComputers worker slice before yielding.");

        linuxInstructionsPerTickSlice = cfg.getInt(
            "linuxInstructionsPerTickSlice",
            Configuration.CATEGORY_GENERAL,
            linuxInstructionsPerTickSlice,
            10_000,
            20_000_000,
            "Maximum RV64GC instructions executed per OpenComputers worker slice in Linux mode.");

        maxRamBytes = cfg.getInt(
            "maxRamBytes",
            Configuration.CATEGORY_GENERAL,
            maxRamBytes,
            64 * 1024,
            1536 * 1024 * 1024,
            "Maximum guest RAM in bytes allocated to a single RISC-V computer.");

        minRamBytes = cfg.getInt(
            "minRamBytes",
            Configuration.CATEGORY_GENERAL,
            minRamBytes,
            4096,
            1024 * 1024,
            "Minimum guest RAM in bytes required to boot a RISC-V computer.");

        maxValueHandles = cfg.getInt(
            "maxValueHandles",
            Configuration.CATEGORY_GENERAL,
            maxValueHandles,
            16,
            4096,
            "Maximum number of live OpenComputers Value userdata handles per machine.");

        enableDebugLogging = cfg.getBoolean(
            "enableDebugLogging",
            Configuration.CATEGORY_GENERAL,
            enableDebugLogging,
            "If true, SYS_DEBUG_LOG syscalls write messages to the Minecraft server log.");

        enableNativeAccelerator = cfg.getBoolean(
            "enableNativeAccelerator",
            Configuration.CATEGORY_GENERAL,
            enableNativeAccelerator,
            "If true, uses the bundled native C11 JNI RV64GC accelerator when available (falls back to pure Java otherwise).");

        enableNativeJit = cfg.getBoolean(
            "enableNativeJit",
            Configuration.CATEGORY_GENERAL,
            enableNativeJit,
            "Enable QEMU TCG-style x86_64 dynamic binary translation (JIT) inside the JNI native accelerator (requires enableNativeAccelerator=true).");

        if (cfg.hasChanged()) {
            cfg.save();
        }
    }
}
