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
    public void testLegacyUnversionedConfigMigrates16MiBMaxRamTo1GiB() throws Exception {
        File cfgFile = new File(tempDir, "ocriscv.cfg");
        writeText(
            cfgFile,
            "# Configuration file\n\ngeneral {\n" + "    I:maxRamBytes=16777216\n"
                + "    I:minRamBytes=65536\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);

        String saved = readText(cfgFile);
        assertTrue("Expected migrated maxRamBytes=1073741824:\n" + saved, saved.contains("I:maxRamBytes=1073741824"));
        assertTrue("Expected persisted configVersion=2:\n" + saved, saved.contains("I:configVersion=2"));

        // Re-synchronizing after migration keeps 1 GiB and version 2.
        OcRiscVConfig.synchronizeConfiguration(cfgFile);
        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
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
        assertTrue("Expected persisted configVersion=2:\n" + saved, saved.contains("I:configVersion=2"));
    }

    @Test
    public void testVersion2ConfigPreservesExplicit16MiBMaxRamBytes() throws Exception {
        File cfgFile = new File(tempDir, "ocriscv.cfg");
        writeText(
            cfgFile,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=2\n" + "    I:maxRamBytes=16777216\n" + "}\n");

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(2, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.LEGACY_DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
    }

    @Test
    public void testFreshConfigFileInitializesVersion2And1GiBMaxRam() throws Exception {
        File cfgFile = new File(tempDir, "fresh_ocriscv.cfg");
        OcRiscVConfig.maxRamBytes = OcRiscVConfig.LEGACY_DEFAULT_MAX_RAM_BYTES;

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        String saved = readText(cfgFile);
        assertTrue(saved.contains("I:configVersion=2"));
        assertTrue(saved.contains("I:maxRamBytes=1073741824"));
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
