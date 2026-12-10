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
    private String savedDiskFlushMode;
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
        savedDiskFlushMode = OcRiscVConfig.diskFlushMode;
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
        OcRiscVConfig.diskFlushMode = savedDiskFlushMode;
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
    public void testLegacyUnversionedConfigMigrates16MiBMaxRamAndLinuxSliceToV4() throws Exception {
        File cfgFile = new File(tempDir, "ocriscv.cfg");
        writeText(
            cfgFile,
            "# Configuration file\n\ngeneral {\n" + "    I:maxRamBytes=16777216\n"
                + "    I:linuxInstructionsPerTickSlice=1000000\n"
                + "    B:unlimitedExecutionSpeed=false\n"
                + "    I:maxSliceMillis=40\n"
                + "    I:minRamBytes=65536\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
        assertEquals(OcRiscVConfig.DISK_FLUSH_MODE_COALESCED, OcRiscVConfig.diskFlushMode);

        String saved = readText(cfgFile);
        assertTrue("Expected migrated maxRamBytes=1073741824:\n" + saved, saved.contains("I:maxRamBytes=1073741824"));
        assertTrue(
            "Expected migrated linuxInstructionsPerTickSlice=20000000:\n" + saved,
            saved.contains("I:linuxInstructionsPerTickSlice=20000000"));
        assertTrue(
            "Expected migrated unlimitedExecutionSpeed=true:\n" + saved,
            saved.contains("B:unlimitedExecutionSpeed=true"));
        assertTrue("Expected maxSliceMillis=40:\n" + saved, saved.contains("I:maxSliceMillis=40"));
        assertTrue("Expected persisted configVersion=5:\n" + saved, saved.contains("I:configVersion=5"));

        // Re-synchronizing after migration keeps 1 GiB, 20M slice, unlimited=true, 40ms, and version 5.
        OcRiscVConfig.synchronizeConfiguration(cfgFile);
        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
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
        assertTrue("Expected persisted configVersion=5:\n" + saved, saved.contains("I:configVersion=5"));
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

        assertEquals(5, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.LEGACY_DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
    }

    @Test
    public void testVersion3MigrationPreservesCustomSliceAndVersion4Migrates150MsTo40Ms() throws Exception {
        File v3Custom = new File(tempDir, "v3_custom.cfg");
        writeText(
            v3Custom,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=3\n"
                + "    I:linuxInstructionsPerTickSlice=1000000\n"
                + "    B:unlimitedExecutionSpeed=false\n"
                + "    I:maxSliceMillis=80\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(v3Custom);
        assertEquals(5, OcRiscVConfig.configVersion);
        // v3 explicit 1M slice is preserved (not migrated since readConfigVersion >= 3).
        assertEquals(
            OcRiscVConfig.LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        // Untouched v3 default unlimitedExecutionSpeed=false migrates to true, while custom maxSliceMillis=80 stays!
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(80, OcRiscVConfig.maxSliceMillis);

        // Untouched v4 default maxSliceMillis=150 migrates to 40ms in v5, while explicit overrides stay!
        File v4DefaultSlice = new File(tempDir, "v4_default_slice.cfg");
        writeText(
            v4DefaultSlice,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=4\n"
                + "    B:unlimitedExecutionSpeed=false\n"
                + "    I:maxSliceMillis=150\n"
                + "    S:diskFlushMode=STRICT\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(v4DefaultSlice);
        assertEquals(5, OcRiscVConfig.configVersion);
        assertEquals(false, OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
        assertEquals(OcRiscVConfig.DISK_FLUSH_MODE_STRICT, OcRiscVConfig.diskFlushMode);
        assertTrue(OcRiscVConfig.isStrictDiskFlushMode());
        String migratedV4 = readText(v4DefaultSlice);
        assertTrue(migratedV4.contains("I:maxSliceMillis=40"));
        assertTrue(migratedV4.contains("I:configVersion=5"));

        // Explicit v5 override (maxSliceMillis=150 set intentionally in v5) MUST be preserved!
        File v5Explicit = new File(tempDir, "v5_explicit.cfg");
        writeText(
            v5Explicit,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=5\n" + "    I:maxSliceMillis=150\n" + "}\n");
        OcRiscVConfig.synchronizeConfiguration(v5Explicit);
        assertEquals(5, OcRiscVConfig.configVersion);
        assertEquals(150, OcRiscVConfig.maxSliceMillis);
    }

    @Test
    public void testFreshConfigFileInitializesVersion5DefaultsAndRaisedCaps() throws Exception {
        File cfgFile = new File(tempDir, "fresh_ocriscv.cfg");
        OcRiscVConfig.maxRamBytes = OcRiscVConfig.LEGACY_DEFAULT_MAX_RAM_BYTES;
        OcRiscVConfig.linuxInstructionsPerTickSlice = OcRiscVConfig.LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE;
        OcRiscVConfig.unlimitedExecutionSpeed = false;
        OcRiscVConfig.maxSliceMillis = OcRiscVConfig.LEGACY_V4_DEFAULT_MAX_SLICE_MILLIS;
        OcRiscVConfig.diskFlushMode = OcRiscVConfig.DISK_FLUSH_MODE_STRICT;

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
        assertEquals(OcRiscVConfig.DISK_FLUSH_MODE_COALESCED, OcRiscVConfig.diskFlushMode);
        String saved = readText(cfgFile);
        assertTrue(saved.contains("I:configVersion=5"));
        assertTrue(saved.contains("I:maxRamBytes=1073741824"));
        assertTrue(saved.contains("I:linuxInstructionsPerTickSlice=20000000"));
        assertTrue(saved.contains("B:unlimitedExecutionSpeed=true"));
        assertTrue(saved.contains("I:maxSliceMillis=40"));
        assertTrue(saved.contains("S:diskFlushMode=COALESCED"));

        // Verify raised caps, maxSliceMillis bounds, and invalid diskFlushMode normalization.
        File highCaps = new File(tempDir, "high_caps.cfg");
        writeText(
            highCaps,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=5\n"
                + "    I:instructionsPerTickSlice=100000000\n"
                + "    I:linuxInstructionsPerTickSlice=1000000000\n"
                + "    B:unlimitedExecutionSpeed=true\n"
                + "    I:maxSliceMillis=250\n"
                + "    S:diskFlushMode=INVALID_MODE\n"
                + "}\n");
        OcRiscVConfig.synchronizeConfiguration(highCaps);
        assertEquals(100_000_000, OcRiscVConfig.instructionsPerTickSlice);
        assertEquals(1_000_000_000, OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(250, OcRiscVConfig.maxSliceMillis);
        assertEquals(OcRiscVConfig.DISK_FLUSH_MODE_COALESCED, OcRiscVConfig.diskFlushMode);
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
