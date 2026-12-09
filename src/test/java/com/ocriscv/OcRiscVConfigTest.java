package com.ocriscv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import cpw.mods.fml.relauncher.FMLInjectionData;

public class OcRiscVConfigTest {

    private File tempDir;
    private File savedMinecraftHome;
    private int savedConfigVersion;
    private int savedMaxRamBytes;
    private int savedMinRamBytes;
    private int savedInstructionsPerTickSlice;
    private int savedLinuxInstructionsPerTickSlice;
    private boolean savedUnlimitedExecutionSpeed;
    private int savedMaxSliceMillis;
    private int savedMaxValueHandles;
    private boolean savedDebugLogging;
    private boolean savedNativeAccelerator;
    private boolean savedNativeJit;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_cfg_test")
            .toFile();
        Field homeField = FMLInjectionData.class.getDeclaredField("minecraftHome");
        homeField.setAccessible(true);
        savedMinecraftHome = (File) homeField.get(null);
        homeField.set(null, tempDir);
        savedConfigVersion = OcRiscVConfig.configVersion;
        savedMaxRamBytes = OcRiscVConfig.maxRamBytes;
        savedMinRamBytes = OcRiscVConfig.minRamBytes;
        savedInstructionsPerTickSlice = OcRiscVConfig.instructionsPerTickSlice;
        savedLinuxInstructionsPerTickSlice = OcRiscVConfig.linuxInstructionsPerTickSlice;
        savedUnlimitedExecutionSpeed = OcRiscVConfig.unlimitedExecutionSpeed;
        savedMaxSliceMillis = OcRiscVConfig.maxSliceMillis;
        savedMaxValueHandles = OcRiscVConfig.maxValueHandles;
        savedDebugLogging = OcRiscVConfig.enableDebugLogging;
        savedNativeAccelerator = OcRiscVConfig.enableNativeAccelerator;
        savedNativeJit = OcRiscVConfig.enableNativeJit;
    }

    @After
    public void tearDown() throws Exception {
        OcRiscVConfig.configVersion = savedConfigVersion;
        OcRiscVConfig.maxRamBytes = savedMaxRamBytes;
        OcRiscVConfig.minRamBytes = savedMinRamBytes;
        OcRiscVConfig.instructionsPerTickSlice = savedInstructionsPerTickSlice;
        OcRiscVConfig.linuxInstructionsPerTickSlice = savedLinuxInstructionsPerTickSlice;
        OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimitedExecutionSpeed;
        OcRiscVConfig.maxSliceMillis = savedMaxSliceMillis;
        OcRiscVConfig.maxValueHandles = savedMaxValueHandles;
        OcRiscVConfig.enableDebugLogging = savedDebugLogging;
        OcRiscVConfig.enableNativeAccelerator = savedNativeAccelerator;
        OcRiscVConfig.enableNativeJit = savedNativeJit;
        Field homeField = FMLInjectionData.class.getDeclaredField("minecraftHome");
        homeField.setAccessible(true);
        homeField.set(null, savedMinecraftHome);
        deleteDir(tempDir);
    }

    @Test
    public void testLegacyUnversionedConfigMigrates16MiBMaxRamAndLinuxSliceToV3() throws Exception {
        File cfgFile = new File(tempDir, "ocriscv.cfg");
        writeText(
            cfgFile,
            "# Configuration file\n\ngeneral {\n" + "    I:maxRamBytes=16777216\n"
                + "    I:linuxInstructionsPerTickSlice=1000000\n"
                + "    I:minRamBytes=65536\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);

        String saved = readText(cfgFile);
        assertTrue("Expected migrated maxRamBytes=1073741824:\n" + saved, saved.contains("I:maxRamBytes=1073741824"));
        assertTrue(
            "Expected migrated linuxInstructionsPerTickSlice=20000000:\n" + saved,
            saved.contains("I:linuxInstructionsPerTickSlice=20000000"));
        assertTrue("Expected persisted configVersion=3:\n" + saved, saved.contains("I:configVersion=3"));

        // Re-synchronizing after migration keeps 1 GiB, 20M slice, and version 3.
        OcRiscVConfig.synchronizeConfiguration(cfgFile);
        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
    }

    @Test
    public void testLegacyUnversionedConfigPreservesCustomMaxRamBytes() throws Exception {
        File cfgFile = new File(tempDir, "ocriscv.cfg");
        int custom512MiB = 512 * 1024 * 1024;
        writeText(cfgFile, "# Configuration file\n\ngeneral {\n" + "    I:maxRamBytes=" + custom512MiB + "\n" + "}\n");

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(custom512MiB, OcRiscVConfig.maxRamBytes);

        String saved = readText(cfgFile);
        assertTrue("Expected custom maxRamBytes preserved:\n" + saved, saved.contains("I:maxRamBytes=" + custom512MiB));
        assertTrue("Expected persisted configVersion=3:\n" + saved, saved.contains("I:configVersion=3"));
    }

    @Test
    public void testVersion2ConfigPreservesExplicit16MiBMaxRamAndMigratesLegacyLinuxSlice() throws Exception {
        File cfgFile = new File(tempDir, "ocriscv.cfg");
        writeText(
            cfgFile,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=2\n"
                + "    I:maxRamBytes=16777216\n"
                + "    I:linuxInstructionsPerTickSlice=1000000\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(3, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.LEGACY_DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
    }

    @Test
    public void testVersion2ConfigPreservesCustomLinuxSliceAndVersion3PreservesExplicit1M() throws Exception {
        File v2Custom = new File(tempDir, "v2_custom.cfg");
        writeText(
            v2Custom,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=2\n"
                + "    I:linuxInstructionsPerTickSlice=5000000\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(v2Custom);
        assertEquals(3, OcRiscVConfig.configVersion);
        assertEquals(5_000_000, OcRiscVConfig.linuxInstructionsPerTickSlice);

        File v3Explicit = new File(tempDir, "v3_explicit.cfg");
        writeText(
            v3Explicit,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=3\n"
                + "    I:linuxInstructionsPerTickSlice=1000000\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(v3Explicit);
        assertEquals(3, OcRiscVConfig.configVersion);
        assertEquals(
            OcRiscVConfig.LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
    }

    @Test
    public void testFreshConfigFileInitializesVersion3DefaultsAndRaisedCaps() throws Exception {
        File cfgFile = new File(tempDir, "fresh_ocriscv.cfg");
        OcRiscVConfig.maxRamBytes = OcRiscVConfig.LEGACY_DEFAULT_MAX_RAM_BYTES;
        OcRiscVConfig.linuxInstructionsPerTickSlice = OcRiscVConfig.LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE;

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertEquals(false, OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
        String saved = readText(cfgFile);
        assertTrue(saved.contains("I:configVersion=3"));
        assertTrue(saved.contains("I:maxRamBytes=1073741824"));
        assertTrue(saved.contains("I:linuxInstructionsPerTickSlice=20000000"));
        assertTrue(saved.contains("B:unlimitedExecutionSpeed=false"));
        assertTrue(saved.contains("I:maxSliceMillis=40"));

        // Verify raised caps & unlimitedExecutionSpeed / maxSliceMillis bounds.
        File highCaps = new File(tempDir, "high_caps.cfg");
        writeText(
            highCaps,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=3\n"
                + "    I:instructionsPerTickSlice=100000000\n"
                + "    I:linuxInstructionsPerTickSlice=1000000000\n"
                + "    B:unlimitedExecutionSpeed=true\n"
                + "    I:maxSliceMillis=120\n"
                + "}\n");
        OcRiscVConfig.synchronizeConfiguration(highCaps);
        assertEquals(100_000_000, OcRiscVConfig.instructionsPerTickSlice);
        assertEquals(1_000_000_000, OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(120, OcRiscVConfig.maxSliceMillis);
    }

    private static void writeText(File file, String content) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String readText(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isDirectory()) {
                    deleteDir(c);
                } else {
                    c.delete();
                }
            }
        }
        dir.delete();
    }
}
