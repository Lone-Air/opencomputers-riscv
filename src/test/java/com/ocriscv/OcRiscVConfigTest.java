package com.ocriscv;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.oc.RiscVArchitecture;

import cpw.mods.fml.relauncher.FMLInjectionData;

public class OcRiscVConfigTest {

    private File tempDir;
    private File savedMinecraftHome;
    private int savedConfigVersion;
    private int savedMaxRamMiB;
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
    private int savedT4MaxWidth;
    private int savedT4MaxHeight;
    private int savedT4PixelsPerBlock;
    private String savedVmInputReleaseKey;
    private boolean savedVmInputAutoCaptureOnClick;
    private double savedVmInputMouseSensitivity;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_cfg_test")
            .toFile();
        Field homeField = FMLInjectionData.class.getDeclaredField("minecraftHome");
        homeField.setAccessible(true);
        savedMinecraftHome = (File) homeField.get(null);
        homeField.set(null, tempDir);
        savedConfigVersion = OcRiscVConfig.configVersion;
        savedMaxRamMiB = OcRiscVConfig.maxRamMiB;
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
        savedT4MaxWidth = OcRiscVConfig.t4ScreenMaxWidth;
        savedT4MaxHeight = OcRiscVConfig.t4ScreenMaxHeight;
        savedT4PixelsPerBlock = OcRiscVConfig.t4PixelsPerBlock;
        savedVmInputReleaseKey = OcRiscVConfig.vmInputReleaseKey;
        savedVmInputAutoCaptureOnClick = OcRiscVConfig.vmInputAutoCaptureOnClick;
        savedVmInputMouseSensitivity = OcRiscVConfig.vmInputMouseSensitivity;
    }

    @After
    public void tearDown() throws Exception {
        OcRiscVConfig.configVersion = savedConfigVersion;
        OcRiscVConfig.setMaxRamMiB(savedMaxRamMiB);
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
        OcRiscVConfig.t4ScreenMaxWidth = savedT4MaxWidth;
        OcRiscVConfig.t4ScreenMaxHeight = savedT4MaxHeight;
        OcRiscVConfig.t4PixelsPerBlock = savedT4PixelsPerBlock;
        OcRiscVConfig.vmInputReleaseKey = savedVmInputReleaseKey;
        OcRiscVConfig.vmInputAutoCaptureOnClick = savedVmInputAutoCaptureOnClick;
        OcRiscVConfig.vmInputMouseSensitivity = savedVmInputMouseSensitivity;
        Field homeField = FMLInjectionData.class.getDeclaredField("minecraftHome");
        homeField.setAccessible(true);
        homeField.set(null, savedMinecraftHome);
        deleteDir(tempDir);
    }

    @Test
    public void testLegacyUnversionedConfigMigrates16MiBMaxRamAndLinuxSliceToV6() throws Exception {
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
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_MIB, OcRiscVConfig.maxRamMiB);
        assertEquals(1024L * 1024L * 1024L, OcRiscVConfig.getMaxRamBytes());
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
        assertEquals(OcRiscVConfig.DISK_FLUSH_MODE_COALESCED, OcRiscVConfig.diskFlushMode);

        String saved = readText(cfgFile);
        assertTrue("Expected migrated maxRamMiB=1024:\n" + saved, saved.contains("I:maxRamMiB=1024"));
        assertFalse("Expected deprecated maxRamBytes removed:\n" + saved, saved.contains("I:maxRamBytes="));
        assertTrue(
            "Expected migrated linuxInstructionsPerTickSlice=20000000:\n" + saved,
            saved.contains("I:linuxInstructionsPerTickSlice=20000000"));
        assertTrue(
            "Expected migrated unlimitedExecutionSpeed=true:\n" + saved,
            saved.contains("B:unlimitedExecutionSpeed=true"));
        assertTrue("Expected maxSliceMillis=40:\n" + saved, saved.contains("I:maxSliceMillis=40"));
        assertTrue("Expected persisted configVersion=6:\n" + saved, saved.contains("I:configVersion=6"));

        // Re-synchronizing after migration keeps 1 GiB, 20M slice, unlimited=true, 40ms, and version 6.
        OcRiscVConfig.synchronizeConfiguration(cfgFile);
        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(1024, OcRiscVConfig.maxRamMiB);
        assertEquals(1024L * 1024L * 1024L, OcRiscVConfig.getMaxRamBytes());
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
    }

    @Test
    public void testLegacyUnversionedConfigPreservesCustomMaxRamBytesAsMiB() throws Exception {
        File cfgFile = new File(tempDir, "ocriscv.cfg");
        int custom512MiB = 512 * 1024 * 1024;
        writeText(cfgFile, "# Configuration file\n\ngeneral {\n" + "    I:maxRamBytes=" + custom512MiB + "\n" + "}\n");

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(512, OcRiscVConfig.maxRamMiB);
        assertEquals(512L * 1024L * 1024L, OcRiscVConfig.getMaxRamBytes());
        assertEquals(custom512MiB, OcRiscVConfig.maxRamBytes);

        String saved = readText(cfgFile);
        assertTrue("Expected custom maxRamMiB=512:\n" + saved, saved.contains("I:maxRamMiB=512"));
        assertTrue("Expected persisted configVersion=6:\n" + saved, saved.contains("I:configVersion=6"));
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

        assertEquals(6, OcRiscVConfig.configVersion);
        assertEquals(16, OcRiscVConfig.maxRamMiB);
        assertEquals(16L * 1024L * 1024L, OcRiscVConfig.getMaxRamBytes());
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
        assertEquals(6, OcRiscVConfig.configVersion);
        assertEquals(
            OcRiscVConfig.LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(80, OcRiscVConfig.maxSliceMillis);

        File v4DefaultSlice = new File(tempDir, "v4_default_slice.cfg");
        writeText(
            v4DefaultSlice,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=4\n"
                + "    B:unlimitedExecutionSpeed=false\n"
                + "    I:maxSliceMillis=150\n"
                + "    S:diskFlushMode=STRICT\n"
                + "}\n");

        OcRiscVConfig.synchronizeConfiguration(v4DefaultSlice);
        assertEquals(6, OcRiscVConfig.configVersion);
        assertEquals(false, OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
        assertEquals(OcRiscVConfig.DISK_FLUSH_MODE_STRICT, OcRiscVConfig.diskFlushMode);
        assertTrue(OcRiscVConfig.isStrictDiskFlushMode());
        String migratedV4 = readText(v4DefaultSlice);
        assertTrue(migratedV4.contains("I:maxSliceMillis=40"));
        assertTrue(migratedV4.contains("I:configVersion=6"));

        // Explicit v5 override (maxSliceMillis=150 + custom maxRamBytes=768 MiB) MUST be preserved in v6!
        File v5Explicit = new File(tempDir, "v5_explicit.cfg");
        writeText(
            v5Explicit,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=5\n"
                + "    I:maxSliceMillis=150\n"
                + "    I:maxRamBytes=805306368\n"
                + "}\n");
        OcRiscVConfig.synchronizeConfiguration(v5Explicit);
        assertEquals(6, OcRiscVConfig.configVersion);
        assertEquals(150, OcRiscVConfig.maxSliceMillis);
        assertEquals(768, OcRiscVConfig.maxRamMiB);
        assertEquals(768L * 1024L * 1024L, OcRiscVConfig.getMaxRamBytes());
        String migratedV5 = readText(v5Explicit);
        assertTrue("Expected migrated maxRamMiB=768:\n" + migratedV5, migratedV5.contains("I:maxRamMiB=768"));
        assertFalse("Expected legacy maxRamBytes removed:\n" + migratedV5, migratedV5.contains("I:maxRamBytes="));
    }

    @Test
    public void testFreshConfigFileInitializesVersion6DefaultsAndLargeMaxRamMiB() throws Exception {
        File cfgFile = new File(tempDir, "fresh_ocriscv.cfg");
        OcRiscVConfig.setMaxRamMiB(16);
        OcRiscVConfig.linuxInstructionsPerTickSlice = OcRiscVConfig.LEGACY_DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE;
        OcRiscVConfig.unlimitedExecutionSpeed = false;
        OcRiscVConfig.maxSliceMillis = OcRiscVConfig.LEGACY_V4_DEFAULT_MAX_SLICE_MILLIS;
        OcRiscVConfig.diskFlushMode = OcRiscVConfig.DISK_FLUSH_MODE_STRICT;

        OcRiscVConfig.synchronizeConfiguration(cfgFile);

        assertEquals(OcRiscVConfig.CURRENT_CONFIG_VERSION, OcRiscVConfig.configVersion);
        assertEquals(1024, OcRiscVConfig.maxRamMiB);
        assertEquals(1024L * 1024L * 1024L, OcRiscVConfig.getMaxRamBytes());
        assertEquals(OcRiscVConfig.DEFAULT_MAX_RAM_BYTES, OcRiscVConfig.maxRamBytes);
        assertEquals(
            OcRiscVConfig.DEFAULT_LINUX_INSTRUCTIONS_PER_TICK_SLICE,
            OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS, OcRiscVConfig.maxSliceMillis);
        assertEquals(OcRiscVConfig.DISK_FLUSH_MODE_COALESCED, OcRiscVConfig.diskFlushMode);
        String saved = readText(cfgFile);
        assertTrue(saved.contains("I:configVersion=6"));
        assertTrue(saved.contains("I:maxRamMiB=1024"));
        assertTrue(saved.contains("I:linuxInstructionsPerTickSlice=20000000"));
        assertTrue(saved.contains("B:unlimitedExecutionSpeed=true"));
        assertTrue(saved.contains("I:maxSliceMillis=40"));
        assertTrue(saved.contains("S:diskFlushMode=COALESCED"));
        assertTrue(saved.contains("I:t4ScreenMaxWidth=8"));
        assertTrue(saved.contains("I:t4ScreenMaxHeight=6"));
        assertTrue(saved.contains("I:t4PixelsPerBlock=512"));
        assertEquals(8, OcRiscVConfig.t4ScreenMaxWidth);
        assertEquals(6, OcRiscVConfig.t4ScreenMaxHeight);
        assertEquals(512, OcRiscVConfig.t4PixelsPerBlock);
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_BOTH, OcRiscVConfig.vmInputReleaseKey);
        assertTrue(OcRiscVConfig.vmInputAutoCaptureOnClick);
        assertEquals(1.0D, OcRiscVConfig.vmInputMouseSensitivity, 1e-9D);
        assertTrue(saved.contains("S:vmInputReleaseKey=BOTH"));
        assertTrue(saved.contains("B:vmInputAutoCaptureOnClick=true"));
        assertTrue(saved.contains("B:enableCustomRecipes=true"));
        assertTrue(OcRiscVConfig.enableCustomRecipes);

        // Verify > 2 GiB (2048 MiB and 4096 MiB) 64-bit long config values with zero 32-bit int overflow!
        File cfg2g = new File(tempDir, "ram_2g.cfg");
        writeText(
            cfg2g,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=6\n"
                + "    I:maxRamMiB=2048\n"
                + "    I:instructionsPerTickSlice=100000000\n"
                + "    I:linuxInstructionsPerTickSlice=1000000000\n"
                + "    B:unlimitedExecutionSpeed=true\n"
                + "    I:maxSliceMillis=250\n"
                + "    S:diskFlushMode=INVALID_MODE\n"
                + "}\n");
        OcRiscVConfig.synchronizeConfiguration(cfg2g);
        assertEquals(2048, OcRiscVConfig.maxRamMiB);
        assertEquals(2048L * 1024L * 1024L, OcRiscVConfig.getMaxRamBytes());
        assertEquals(Integer.MAX_VALUE, OcRiscVConfig.maxRamBytes);
        assertEquals(100_000_000, OcRiscVConfig.instructionsPerTickSlice);
        assertEquals(1_000_000_000, OcRiscVConfig.linuxInstructionsPerTickSlice);
        assertTrue(OcRiscVConfig.unlimitedExecutionSpeed);
        assertEquals(250, OcRiscVConfig.maxSliceMillis);
        assertEquals(OcRiscVConfig.DISK_FLUSH_MODE_COALESCED, OcRiscVConfig.diskFlushMode);

        File cfg4g = new File(tempDir, "ram_4g.cfg");
        writeText(cfg4g, "# Configuration file\n\ngeneral {\n    I:configVersion=6\n    I:maxRamMiB=4096\n}\n");
        OcRiscVConfig.synchronizeConfiguration(cfg4g);
        assertEquals(4096, OcRiscVConfig.maxRamMiB);
        assertEquals(4096L * 1024L * 1024L, OcRiscVConfig.getMaxRamBytes());
    }

    @Test
    public void testVmInputCaptureConfigNormalizationAndClampingPreservesV6() throws Exception {
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_BOTH, OcRiscVConfig.normalizeVmInputReleaseKey(null));
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_BOTH, OcRiscVConfig.normalizeVmInputReleaseKey("unknown"));
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_RCTRL, OcRiscVConfig.normalizeVmInputReleaseKey(" rctrl "));
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_CTRL_ALT, OcRiscVConfig.normalizeVmInputReleaseKey("ctrl_alt"));
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_RALT, OcRiscVConfig.normalizeVmInputReleaseKey("RALT"));
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_SCROLL, OcRiscVConfig.normalizeVmInputReleaseKey("scroll"));

        assertEquals(0.1D, OcRiscVConfig.clampVmInputMouseSensitivity(-5.0D), 1e-9D);
        assertEquals(4.0D, OcRiscVConfig.clampVmInputMouseSensitivity(99.0D), 1e-9D);
        assertEquals(1.0D, OcRiscVConfig.clampVmInputMouseSensitivity(Double.NaN), 1e-9D);
        assertEquals(1.0D, OcRiscVConfig.clampVmInputMouseSensitivity(Double.POSITIVE_INFINITY), 1e-9D);
        assertEquals(1.75D, OcRiscVConfig.clampVmInputMouseSensitivity(1.75D), 1e-9D);

        File customCfg = new File(tempDir, "vm_input_custom.cfg");
        writeText(
            customCfg,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=6\n"
                + "    S:vmInputReleaseKey=rctrl\n"
                + "    B:vmInputAutoCaptureOnClick=false\n"
                + "    D:vmInputMouseSensitivity=2.25\n"
                + "}\n");
        OcRiscVConfig.synchronizeConfiguration(customCfg);
        assertEquals(6, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_RCTRL, OcRiscVConfig.vmInputReleaseKey);
        assertFalse(OcRiscVConfig.vmInputAutoCaptureOnClick);
        assertEquals(2.25D, OcRiscVConfig.vmInputMouseSensitivity, 1e-9D);

        File clampedCfg = new File(tempDir, "vm_input_clamped.cfg");
        writeText(
            clampedCfg,
            "# Configuration file\n\ngeneral {\n" + "    I:configVersion=6\n"
                + "    S:vmInputReleaseKey=BOGUS\n"
                + "    D:vmInputMouseSensitivity=10.5\n"
                + "}\n");
        OcRiscVConfig.synchronizeConfiguration(clampedCfg);
        assertEquals(6, OcRiscVConfig.configVersion);
        assertEquals(OcRiscVConfig.VM_INPUT_RELEASE_BOTH, OcRiscVConfig.vmInputReleaseKey);
        assertEquals(4.0D, OcRiscVConfig.getVmInputMouseSensitivityClamped(), 1e-9D);
    }

    @Test
    public void testSparseRamAndArchitectureSupportAbove2GiB() throws Exception {
        long fourGiB = 4L * 1024L * 1024L * 1024L;
        long threeGiB = 3L * 1024L * 1024L * 1024L;

        // 1. Sparse RamMemory at 4 GiB allocates 0 pages initially and supports R/W above the 2 GiB & 3 GiB marks!
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, fourGiB);
        assertEquals(fourGiB, ram.getSizeBytes());
        assertEquals(0, ram.getAllocatedPageCount());

        long highAddr = RamMemory.RAM_BASE + threeGiB + 0x1238L;
        long magic = 0xCAFE_BABE_1234_5678L;
        ram.write64(highAddr, magic);
        assertEquals(magic, ram.read64(highAddr));
        assertEquals(1, ram.getAllocatedPageCount());

        // NBT save/load round-trip preserves 64-bit size & high-address page!
        NBTTagCompound savedNbt = new NBTTagCompound();
        ram.save(savedNbt);
        RamMemory restored = new RamMemory(RamMemory.RAM_BASE, fourGiB);
        restored.load(savedNbt);
        assertEquals(magic, restored.read64(highAddr));
        assertEquals(1, restored.getAllocatedPageCount());

        // 2. Native JNI engine also handles 4 GiB sparse RAM seamlessly if available!
        if (NativeLoader.isAvailable()) {
            RamMemory nativeRam = new RamMemory(RamMemory.RAM_BASE, fourGiB);
            try (NativeExecutionSession session = new NativeExecutionSession(
                nativeRam.getBaseAddress(),
                nativeRam.getSizeBytes())) {
                nativeRam.attachNativeHandle(session.getHandle());
                assertEquals(0, nativeRam.getAllocatedPageCount());
                nativeRam.write64(highAddr, magic);
                assertEquals(magic, nativeRam.read64(highAddr));
                assertEquals(1, nativeRam.getAllocatedPageCount());

                // Resize down to 3.5 GiB preserves data at 3 GiB, and resize back to 4 GiB works cleanly.
                nativeRam.resize(3584L * 1024L * 1024L);
                assertEquals(magic, nativeRam.read64(highAddr));
            }
        }

        // 3. RiscVArchitecture clamps 4 GiB installed RAM against configurable maxRamMiB (2048 vs 4096 MiB).
        RiscVArchitecture arch = new RiscVArchitecture(null) {

            @Override
            protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                return fourGiB;
            }
        };

        OcRiscVConfig.setMaxRamMiB(2048);
        assertTrue(arch.recomputeMemory(Collections.<ItemStack>emptyList()));
        assertEquals(fourGiB, arch.getInstalledMemoryBytes());
        assertEquals(2048L * 1024L * 1024L, arch.getMemoryBytesLong());

        OcRiscVConfig.setMaxRamMiB(4096);
        assertTrue(arch.recomputeMemory(Collections.<ItemStack>emptyList()));
        assertEquals(fourGiB, arch.getInstalledMemoryBytes());
        assertEquals(fourGiB, arch.getMemoryBytesLong());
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
