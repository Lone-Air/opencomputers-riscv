package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.util.ChatComponentTranslation;
import net.minecraft.util.IChatComponent;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.firmware.ElToritoGptScanner;
import com.ocriscv.firmware.Pe32PlusLoader;
import com.ocriscv.firmware.UefiConstants;
import com.ocriscv.optical.Iso9660FileSystem;
import com.ocriscv.optical.ReadOnlyFileSystem;
import com.ocriscv.platform.BochsDisplayPciDevice;
import com.ocriscv.platform.Edk2FirmwareAssets;
import com.ocriscv.platform.PFlashCfi01Device;
import com.ocriscv.platform.PciEcamHostBridge;
import com.ocriscv.platform.QemuFwCfgMmioDevice;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioGpuDevice;
import com.ocriscv.platform.VirtioPciBlockDevice;
import com.ocriscv.platform.VirtioScsiDevice;
import com.ocriscv.platform.XhciUsbPciDevice;
import com.ocriscv.storage.UefiNvramStore;
import com.ocriscv.storage.disk.GptImageRepair;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * End-to-end live verification suite executing genuine bundled TianoCore EDK II RISC-V 64 firmware
 * ({@code RISCV_VIRT_CODE.fd} + {@code RISCV_VIRT_VARS.fd}) inside {@link RiscVArchitecture} with
 * Native x86_64 TCG-JIT PFlash XIP acceleration:
 * <ol>
 * <li>Zero-disk 64 MiB EDK II boot -&gt; TianoCore Setup TUI ({@code UiApp}) + CFI01 NVRAM persistence</li>
 * <li>Real Alpine Linux 3.25 {@code .svhd} boot via EDK II -&gt; GRUB2 -&gt; Linux 7.3.8-lts -&gt;
 * {@code localhost login:}, NVRAM persistence across reboot, and clean {@code SBI SRST} shutdown/reboot</li>
 * <li>Real El Torito UEFI ISO boot through EDK II {@code VirtioScsiDxe} ({@code /dev/sr0})</li>
 * <li>Real EDK II {@code VirtioGpuDxe} GOP -&gt; T4 screen pixel rendering, UART keyboard routing during GOP,
 * {@code ExitBootServices} scanout reset, and {@code MODE_TEXT} gating</li>
 * <li>Full-stage live EDK II VM snapshot save &amp; restore (both Setup TUI / 0-disk and post-Linux) + CRC32 guard</li>
 * <li>EEPROM label, {@code < 64 MiB} RAM guard, one-shot {@code "reset-nvram"}, config options, and Analyzer labels</li>
 * </ol>
 */
public class Edk2UefiBootTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");
    private static final File REAL_LIBERNT_SVHD = new File("/root/mcmods/LiberNT.svhd");
    private static final int ISO_SECTOR = 2048;
    private static final int MAX_CHUNK_NBT_BYTES = 20 * 1024;
    private static final int RAM_64M = 64 * 1024 * 1024;
    private static final int RAM_256M = 256 * 1024 * 1024;

    private static final byte[] GUID_EFI_GOP = new byte[] { (byte) 0xDE, (byte) 0xA9, 0x42, (byte) 0x90, (byte) 0xDC,
        0x23, 0x38, 0x4A, (byte) 0x96, (byte) 0xFB, 0x7A, (byte) 0xDE, (byte) 0xD0, (byte) 0x80, 0x51, 0x6A };

    private File tempDir;
    private File snapshotDir;
    private File nvramDir;

    private boolean savedNativeAccel;
    private boolean savedNativeJit;
    private boolean savedUnlimited;
    private int savedMaxSliceMillis;
    private int savedMaxRamMiB;
    private boolean savedServerTickFlush;
    private String savedDefaultUefiEngine;
    private int savedUefiBootTimeoutSeconds;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_edk2_e2e_test")
            .toFile();
        snapshotDir = new File(new File(tempDir, "ocriscv"), "snapshots");
        nvramDir = new File(new File(tempDir, "ocriscv"), "uefi_vars");
        VmSnapshotStore.setSnapshotDirOverrideForTest(snapshotDir);
        UefiNvramStore.setNvramDirOverrideForTest(nvramDir);
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
        RiscVArchitecture.endAutosaveCooperativeYield();

        savedNativeAccel = OcRiscVConfig.enableNativeAccelerator;
        savedNativeJit = OcRiscVConfig.enableNativeJit;
        savedUnlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        savedMaxSliceMillis = OcRiscVConfig.maxSliceMillis;
        savedMaxRamMiB = OcRiscVConfig.maxRamMiB;
        savedServerTickFlush = RiscVArchitecture.isServerTickConsoleFlushActive();
        savedDefaultUefiEngine = OcRiscVConfig.defaultUefiEngine;
        savedUefiBootTimeoutSeconds = OcRiscVConfig.uefiBootTimeoutSeconds;

        RiscVArchitecture.setServerTickConsoleFlushActive(false);
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = 50;
        OcRiscVConfig.maxRamMiB = 512;
        OcRiscVConfig.defaultUefiEngine = OcRiscVConfig.UEFI_ENGINE_BUILTIN;
        OcRiscVConfig.uefiBootTimeoutSeconds = 1;
    }

    @After
    public void tearDown() {
        OcRiscVMod.setServerStoppingForTest(false);
        OcRiscVMod.setMinecraftServerTerminatingOverrideForTest(null);
        VmSnapshotStore.setSnapshotDirOverrideForTest(null);
        UefiNvramStore.setNvramDirOverrideForTest(null);
        RiscVArchitecture.endAutosaveCooperativeYield();
        RiscVArchitecture.setServerTickConsoleFlushActive(savedServerTickFlush);
        OcRiscVConfig.enableNativeAccelerator = savedNativeAccel;
        OcRiscVConfig.enableNativeJit = savedNativeJit;
        OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimited;
        OcRiscVConfig.maxSliceMillis = savedMaxSliceMillis;
        OcRiscVConfig.maxRamMiB = savedMaxRamMiB;
        OcRiscVConfig.defaultUefiEngine = savedDefaultUefiEngine;
        OcRiscVConfig.uefiBootTimeoutSeconds = savedUefiBootTimeoutSeconds;
        deleteDir(tempDir);
    }

    // -------------------------------------------------------------------------
    // Test 1: Zero-Disk EDK II Boot -> TianoCore Setup TUI (UiApp) & Persistent NVRAM
    // -------------------------------------------------------------------------

    @Test
    public void testZeroDiskEdk2BootIntoSetupTuiAndPersistentNvram() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());
        assertTrue("Bundled EDK II firmware assets must be present", Edk2FirmwareAssets.isAvailable());

        OcRiscVConfig.uefiBootTimeoutSeconds = 2;
        String machineUuid = "vm-edk2-diskless-" + shortUuid();
        Edk2SimEnv env = new Edk2SimEnv(machineUuid, edk2Magic());
        RiscVArchitecture arch = env.createArch(RAM_64M);
        assertTrue(arch.initialize());

        long bootStartNanos = System.nanoTime();
        try {
            bootArch(arch);
            assertTrue("Must enter linuxMode for EDK II", arch.isLinuxMode());
            assertTrue("Must enter edk2Mode", arch.isEdk2Mode());
            assertTrue("Must report EDK II pre-OS active", arch.isEdk2PreOsActive());
            assertTrue("isUefiActive must be true during EDK II pre-OS", arch.isUefiActive());
            assertEquals("Expected 0 VirtIO-Blk disks for 0-disk boot", 0, arch.getVirtioBlockCount());
            assertNotNull("PFlash0 must be mounted", arch.getPFlash0());
            assertNotNull("PFlash1 must be mounted", arch.getPFlash1());
            assertNotNull("QemuFwCfg must be mounted", arch.getFwCfg());
            assertNotNull("GoldfishRtc must be mounted", arch.getGoldfishRtc());
            assertEquals(2000, arch.getFwCfg().getBootMenuWaitMs());
            assertTrue("Native TCG-JIT must be active", arch.isNativeJitActive());

            StringBuilder serialLog = new StringBuilder();
            boolean sawEdk2Banner = false;
            boolean injectedSetupKey = false;
            boolean reachedSetupTui = false;
            long setupReachMs = -1L;

            long deadline = System.nanoTime() + 30_000_000_000L;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnce(arch);
                assertNoErrorOrShutdown("0-disk EDK II Setup boot", res, serialLog, arch);
                appendConsoleAndScreen(arch, serialLog);
                String combined = serialLog.toString() + "\n" + arch.getConsoleBridge().getScreenText();

                if (!sawEdk2Banner && (combined.contains("RISC-V EDK2") || combined.contains("TianoCore")
                    || combined.contains("BdsDxe"))) {
                    sawEdk2Banner = true;
                }
                if (!injectedSetupKey && (combined.contains("Press ESCAPE")
                    || combined.contains("Start boot option")
                    || combined.contains("seconds to skip")
                    || (System.nanoTime() - bootStartNanos) > 1_500_000_000L)) {
                    // Send ESC (\x1b) over UART to enter TianoCore Setup TUI (UiApp).
                    pushUartBytes(arch.getUart(), new byte[] { 0x1B });
                    injectedSetupKey = true;
                }
                if (combined.contains("Boot Manager") && combined.contains("Device Manager")
                    && combined.contains("Boot Maintenance Manager")) {
                    reachedSetupTui = true;
                    setupReachMs = (System.nanoTime() - bootStartNanos) / 1_000_000L;
                    break;
                }
            }

            String finalScreen = arch.getConsoleBridge().getScreenText();
            assertTrue("Expected RISC-V EDK2 firmware banner on serial console", sawEdk2Banner);
            assertTrue(
                "0-disk EDK II must reach TianoCore Setup TUI (UiApp). pc=0x"
                    + Long.toHexString(arch.getCpu().getPc())
                    + " satp=0x"
                    + Long.toHexString(arch.getCpu().getCsrs().getSatp())
                    + " pf1Dirty="
                    + arch.getPFlash1().isDirty()
                    + " jitSteps="
                    + arch.getNativeSession().getJitExecSteps()
                    + " fbSteps="
                    + arch.getNativeSession().getJitFallbackSteps()
                    + "\nNon-blank rows:\n"
                    + nonBlankLines(finalScreen),
                reachedSetupTui);

            // Verify real CFI01 NVRAM writes occurred (Boot0000, PlatformLang, Timeout, etc.)
            PFlashCfi01Device pf1 = arch.getPFlash1();
            assertTrue("EDK II must have written UEFI variables to PFlash1 via CFI01", pf1.isDirty());
            assertTrue("PFlash1 must contain 'Boot0000' UTF-16LE variable", pflashContainsUtf16(pf1, "Boot0000"));
            assertTrue(
                "PFlash1 must contain 'PlatformLang' UTF-16LE variable",
                pflashContainsUtf16(pf1, "PlatformLang"));
            assertTrue("PFlash1 must contain 'Timeout' UTF-16LE variable", pflashContainsUtf16(pf1, "Timeout"));
            long nvramCrcBeforeFlush = pf1.computeCrc32();

            // Verify Analyzer reports EDK II UEFI during low-VA pre-OS (even with Sv39 enabled by CpuDxeRiscV64!).
            assertTrue("isEdk2PreOsActive must stay true even after CpuDxe enables Sv39", arch.isEdk2PreOsActive());
            RiscVArchitecture.ExecutionDiagnostics diag = arch.getExecutionDiagnostics();
            assertTrue("Diagnostics must flag edk2Mode", diag.isEdk2Mode());
            assertTrue("Diagnostics must flag uefiActive during Setup TUI", diag.isUefiActive());
            ChatComponentTranslation runtimeLine = RiscVAnalyzerHandler.formatRuntimeLine(-1, diag);
            assertEquals(
                "chat.ocriscv.analyzer.guest.edk2_uefi",
                ((ChatComponentTranslation) runtimeLine.getFormatArgs()[0]).getKey());

            // Assert zero TCG-JIT interpreter fallback steps!
            NativeExecutionSession ns = arch.getNativeSession();
            long jitSteps = ns.getJitExecSteps();
            long fbSteps = ns.getJitFallbackSteps();
            assertTrue("Expected significant TCG-JIT executed steps, got " + jitSteps, jitSteps > 100_000L);
            assertEquals("TCG-JIT fallback steps MUST be 0 on real EDK II boot!", 0L, fbSteps);

            // Persist NVRAM synchronously and verify .vars file reloads bit-identically!
            assertTrue("flushUefiNvram(true) must persist dirty NVRAM", arch.flushUefiNvram(true));
            assertFalse("PFlash1 dirty flag must clear after flush", pf1.isDirty());
            File varsFile = arch.getEdk2NvramFile();
            assertNotNull("NVRAM file path must be resolved", varsFile);
            assertTrue("Persisted .vars file must exist at " + varsFile, varsFile.isFile());
            assertTrue(
                "Sparse .vars file should be compact (< 64 KiB), got " + varsFile.length(),
                varsFile.length() > 64L && varsFile.length() < 64 * 1024L);

            PFlashCfi01Device reloaded = Edk2FirmwareAssets.createPristineVarsFlashDevice();
            assertEquals(UefiNvramStore.LoadResult.LOADED_EXISTING, UefiNvramStore.loadOrInit(varsFile, reloaded));
            assertEquals("Reloaded NVRAM CRC32 must match live PFlash1", nvramCrcBeforeFlush, reloaded.computeCrc32());

            System.out.printf(
                Locale.ROOT,
                "[EDK2-Test1] 0-disk 64M -> UiApp Setup TUI in %d ms | jitSteps=%d | jitFallbackSteps=%d | varsFile=%d B%n",
                setupReachMs,
                jitSteps,
                fbSteps,
                varsFile.length());
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test 2: Real Alpine 3.25 .svhd via Real EDK II -> GRUB2 -> Linux 7.3.8-lts -> localhost login:
    //         + NVRAM Persistence Across Reboot + Clean SBI SRST Reboot/Shutdown
    // -------------------------------------------------------------------------

    @Test
    public void testRealAlpineSvhdBootViaEdk2ToLoginAndRebootNvramPersistence() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd required at " + REAL_ALPINE_SVHD, REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        OcRiscVConfig.uefiBootTimeoutSeconds = 0;
        String hddAddr = "hdd-edk2-alpine-" + shortUuid();
        String machineUuid = "vm-edk2-alpine-" + shortUuid();

        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File tmpSvhd = new File(disksDir, hddAddr + ".svhd");
        // Copy real Alpine .svhd into isolated /tmp/ directory (NEVER mutate original!).
        Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);

        long diskCapacity;
        try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(tmpSvhd, 512L * 1024L * 1024L, true)) {
            diskCapacity = probe.getSizeBytes();
        }

        long boot1Ms;
        long boot1JitSteps;
        long boot1FbSteps;
        long nvramCrcAfterBoot1;
        File varsFile;

        // Boot 1: Real EDK II -> GRUB2 -> Linux 7.3.8-lts -> localhost login: -> SBI SRST reboot!
        Edk2SimEnv env1 = new Edk2SimEnv(machineUuid, edk2Magic());
        env1.addHostFilesystem(hddAddr, ocHddDir, diskCapacity, "alpine-edk2");
        RiscVArchitecture arch1 = env1.createArch(RAM_256M);
        assertTrue(arch1.initialize());
        try {
            long t0 = System.nanoTime();
            bootArch(arch1);
            assertTrue(arch1.isEdk2Mode());
            assertTrue(arch1.isEdk2PreOsActive());
            assertEquals(1, arch1.getVirtioBlockCount());

            StringBuilder log1 = new StringBuilder();
            boolean sawGrub = false;
            boolean sentGrubEnter = false;
            boolean sawLinuxKernel = false;
            boolean sawLogin = false;
            boolean cleanSbiReboot = false;
            boolean sawPreOsAnalyzer = false;
            boot1Ms = -1L;

            long deadline = System.nanoTime() + 90_000_000_000L;
            OcRiscVConfig.maxSliceMillis = 10;
            while (System.nanoTime() < deadline) {
                if (arch1.isEdk2OsEntered()) {
                    OcRiscVConfig.maxSliceMillis = 50;
                }
                ExecutionResult res = stepOnce(arch1);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "EDK II Alpine Boot 1 errored: " + ((ExecutionResult.Error) res).message
                            + "\nLog:\n"
                            + tail(log1, 2000));
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    ExecutionResult.Shutdown sh = (ExecutionResult.Shutdown) res;
                    assertTrue("Expected clean SBI SRST reboot (reboot=true)", sh.reboot);
                    cleanSbiReboot = true;
                    break;
                }
                appendConsoleAndScreen(arch1, log1);
                String text = log1.toString();
                String screen = arch1.getConsoleBridge().getScreenText();

                if (!sawPreOsAnalyzer && arch1.isEdk2PreOsActive()) {
                    ChatComponentTranslation l = RiscVAnalyzerHandler
                        .formatRuntimeLine(-1, arch1.getExecutionDiagnostics());
                    assertEquals(
                        "chat.ocriscv.analyzer.guest.edk2_uefi",
                        ((ChatComponentTranslation) l.getFormatArgs()[0]).getKey());
                    sawPreOsAnalyzer = true;
                }

                if (!sawGrub && (text.contains("GNU GRUB") || screen.contains("GNU GRUB")
                    || text.contains("Loading Linux") || screen.contains("Loading Linux"))) {
                    sawGrub = true;
                }
                if (sawGrub && !sentGrubEnter && arch1.isEdk2PreOsActive()) {
                    // Press Enter in GRUB menu to boot default Alpine 7.3.8-lts immediately.
                    pushUartBytes(arch1.getUart(), "\r".getBytes(StandardCharsets.US_ASCII));
                    sentGrubEnter = true;
                }
                if (!sawLinuxKernel && (text.contains("Linux version") || text.contains("Kernel 7.3.8")
                    || arch1.isEdk2OsEntered())) {
                    sawLinuxKernel = true;
                }
                if (!sawLogin && (text.contains("localhost login:") || screen.contains("localhost login:"))) {
                    sawLogin = true;
                    boot1Ms = (System.nanoTime() - t0) / 1_000_000L;
                    // Alpine's root disk must be driven by Linux virtio_pci (1af4:1042 @ 00:01.0) via ECAM.
                    PciEcamHostBridge pciHost = arch1.getPciHost();
                    assertNotNull("EDK II mode must expose HDDs on the PCIe host bridge", pciHost);
                    VirtioPciBlockDevice vpci = (VirtioPciBlockDevice) pciHost
                        .getDevice(1);
                    assertNotNull("Alpine HDD must sit at PCI 00:01.0", vpci);
                    assertTrue("Linux must enable PCI memory decode", vpci.isMemoryDecodeEnabled());
                    long bar = vpci.getBarAddress(VirtioPciBlockDevice.BAR_INDEX);
                    assertTrue(
                        "BAR4 must be assigned inside the 0x4000_0000 window: 0x" + Long.toHexString(bar),
                        bar >= 0x4000_0000L && bar < 0x5000_0000L);
                    assertEquals(
                        "Linux virtio_blk must reach DRIVER_OK | FEATURES_OK | DRIVER | ACK",
                        0x0F,
                        vpci.getCore()
                            .getDeviceStatus() & 0x0F);
                    // Verify PCI USB xHCI (1b36:000d @ 00:0A.0) coexists cleanly with Alpine Linux (0 undecoded MMIO)
                    XhciUsbPciDevice alpineXhci = arch1.getXhciUsb();
                    assertNotNull("EDK II mode must attach XhciUsbPciDevice at 00:0A.0", alpineXhci);
                    long xhciBar0 = alpineXhci.getBarAddress(XhciUsbPciDevice.BAR_INDEX);
                    assertTrue(
                        "xHCI BAR0 must be assigned inside 0x4000_0000 window: 0x" + Long.toHexString(xhciBar0),
                        xhciBar0 >= 0x4000_0000L && xhciBar0 < 0x5000_0000L);
                    assertEquals("Zero undecoded PCI MMIO accesses expected", 0L, pciHost.getUndecodedMmioAccesses());
                    assertEquals("Zero spurious xHCI keyboard reports on Alpine boot", 0L,
                        alpineXhci.getKeyboardCompletedReports());
                    assertEquals("Zero spurious xHCI tablet reports on Alpine boot", 0L,
                        alpineXhci.getTabletCompletedReports());
                    // Verify Analyzer now reports Linux (EDK II UEFI)!
                    assertTrue("edk2OsEntered must be true at localhost login:", arch1.isEdk2OsEntered());
                    assertFalse("isEdk2PreOsActive must be false at localhost login:", arch1.isEdk2PreOsActive());
                    ChatComponentTranslation l = RiscVAnalyzerHandler
                        .formatRuntimeLine(-1, arch1.getExecutionDiagnostics());
                    assertEquals(
                        "chat.ocriscv.analyzer.guest.linux_edk2",
                        ((ChatComponentTranslation) l.getFormatArgs()[0]).getKey());
                    break;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch1.getClint().tick(250_000L, arch1.getCpu().getCsrs());
                }
            }
            OcRiscVConfig.maxSliceMillis = 50;

            assertTrue("Expected GRUB2 launched by EDK II:\n" + tail(log1, 2000), sawGrub);
            assertTrue("Expected Linux kernel booted by GRUB2:\n" + tail(log1, 2000), sawLinuxKernel);
            assertTrue("Expected Alpine 'localhost login:' prompt:\n" + tail(log1, 2000), sawLogin);
            assertTrue("Expected pre-OS Analyzer check to run", sawPreOsAnalyzer);
            assertTrue(
                "Expected Alpine Linux 3.25 / Kernel 7.3.8 banner:\n" + tail(log1, 2000),
                log1.toString().contains("Alpine Linux 3.25") && log1.toString().contains("7.3.8"));

            boot1JitSteps = arch1.getNativeSession().getJitExecSteps();
            boot1FbSteps = arch1.getNativeSession().getJitFallbackSteps();
            assertEquals("TCG-JIT fallback steps MUST be 0 during full EDK II -> Alpine boot!", 0L, boot1FbSteps);

            varsFile = arch1.getEdk2NvramFile();
            assertNotNull(varsFile);
            if (!cleanSbiReboot) {
                arch1.flushUefiNvram(true);
            }
            assertTrue("NVRAM .vars file must be persisted after Boot 1", varsFile.isFile());
            nvramCrcAfterBoot1 = arch1.getPFlash1().computeCrc32();
            assertTrue("Boot 1 NVRAM must contain BootOrder", pflashContainsUtf16(arch1.getPFlash1(), "BootOrder"));

            System.out.printf(
                Locale.ROOT,
                "[EDK2-Test2] Real Alpine .svhd -> EDK II -> GRUB2 -> Linux 7.3.8-lts -> localhost login: in %d ms | jitSteps=%d | jitFallbackSteps=%d%n",
                boot1Ms,
                boot1JitSteps,
                boot1FbSteps);
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
            arch1.close();
        }

        // Boot 2: Verify persisted NVRAM loads bit-for-bit, enter GRUB CLI -> 'reboot' -> clean SBI SRST reboot!
        Edk2SimEnv env2 = new Edk2SimEnv(machineUuid, edk2Magic());
        env2.addHostFilesystem(hddAddr, ocHddDir, diskCapacity, "alpine-edk2");
        RiscVArchitecture arch2 = env2.createArch(RAM_256M);
        assertTrue(arch2.initialize());
        try {
            bootArch(arch2);
            assertEquals(
                "Boot 2 must load persisted NVRAM from Boot 1 bit-for-bit!",
                nvramCrcAfterBoot1,
                arch2.getPFlash1().computeCrc32());

            StringBuilder log2 = new StringBuilder();
            boolean sentGrubC = false;
            boolean sentReboot = false;
            boolean cleanSbiReboot = false;
            OcRiscVConfig.maxSliceMillis = 10;
            long deadline2 = System.nanoTime() + 45_000_000_000L;
            while (System.nanoTime() < deadline2) {
                ExecutionResult res = stepOnce(arch2);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError("Boot 2 errored: " + ((ExecutionResult.Error) res).message);
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    assertTrue("Expected clean SBI SRST reboot (reboot=true)", ((ExecutionResult.Shutdown) res).reboot);
                    cleanSbiReboot = true;
                    break;
                }
                appendConsoleAndScreen(arch2, log2);
                String text = log2.toString();
                String screen = arch2.getConsoleBridge().getScreenText();
                if (!sentGrubC && (text.contains("GNU GRUB") || screen.contains("GNU GRUB"))) {
                    pushUartBytes(arch2.getUart(), "c".getBytes(StandardCharsets.US_ASCII));
                    sentGrubC = true;
                }
                if (sentGrubC && !sentReboot && (text.contains("grub>") || screen.contains("grub>"))) {
                    // GRUB 'reboot' invokes UEFI RuntimeServices->ResetSystem(EfiResetCold/Warm) -> EDK II SBI SRST!
                    pushUartBytes(arch2.getUart(), "reboot\r".getBytes(StandardCharsets.US_ASCII));
                    sentReboot = true;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch2.getClint().tick(250_000L, arch2.getCpu().getCsrs());
                }
            }
            OcRiscVConfig.maxSliceMillis = 50;
            assertTrue(
                "Expected clean SBI SRST reboot from GRUB reboot via EDK II ResetSystemRuntimeDxe:\n"
                    + nonBlankLines(arch2.getConsoleBridge().getScreenText()),
                cleanSbiReboot);
            assertEquals(
                "Boot 2 TCG-JIT fallback steps MUST be 0!",
                0L,
                arch2.getNativeSession().getJitFallbackSteps());
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
            arch2.close();
        }

        // Boot 3 (post-reboot): Verify persisted NVRAM loads cleanly, GRUB CLI -> 'halt' -> clean SBI SRST shutdown!
        Edk2SimEnv env3 = new Edk2SimEnv(machineUuid, edk2Magic());
        env3.addHostFilesystem(hddAddr, ocHddDir, diskCapacity, "alpine-edk2");
        RiscVArchitecture arch3 = env3.createArch(RAM_256M);
        assertTrue(arch3.initialize());
        try {
            bootArch(arch3);
            assertTrue("Boot 3 NVRAM must preserve BootOrder across reboot",
                pflashContainsUtf16(arch3.getPFlash1(), "BootOrder"));

            StringBuilder log3 = new StringBuilder();
            boolean sentGrubC = false;
            boolean sentHalt = false;
            boolean cleanSbiShutdown = false;
            OcRiscVConfig.maxSliceMillis = 10;
            long deadline3 = System.nanoTime() + 45_000_000_000L;
            while (System.nanoTime() < deadline3) {
                ExecutionResult res = stepOnce(arch3);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError("Boot 3 errored: " + ((ExecutionResult.Error) res).message);
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    assertFalse(
                        "Expected clean SBI SRST shutdown (reboot=false)",
                        ((ExecutionResult.Shutdown) res).reboot);
                    cleanSbiShutdown = true;
                    break;
                }
                appendConsoleAndScreen(arch3, log3);
                String text = log3.toString();
                String screen = arch3.getConsoleBridge().getScreenText();
                if (!sentGrubC && (text.contains("GNU GRUB") || screen.contains("GNU GRUB"))) {
                    pushUartBytes(arch3.getUart(), "c".getBytes(StandardCharsets.US_ASCII));
                    sentGrubC = true;
                }
                if (sentGrubC && !sentHalt && (text.contains("grub>") || screen.contains("grub>"))) {
                    // GRUB 'halt' invokes UEFI RuntimeServices->ResetSystem(EfiResetShutdown) -> EDK II SBI SRST!
                    pushUartBytes(arch3.getUart(), "halt\r".getBytes(StandardCharsets.US_ASCII));
                    sentHalt = true;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch3.getClint().tick(250_000L, arch3.getCpu().getCsrs());
                }
            }
            OcRiscVConfig.maxSliceMillis = 50;
            assertTrue(
                "Expected clean SBI SRST shutdown from GRUB halt via EDK II ResetSystemRuntimeDxe:\n"
                    + nonBlankLines(arch3.getConsoleBridge().getScreenText()),
                cleanSbiShutdown);
            assertEquals(
                "Boot 3 TCG-JIT fallback steps MUST be 0!",
                0L,
                arch3.getNativeSession().getJitFallbackSteps());
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
            arch3.close();
            if (tmpSvhd.exists()) {
                tmpSvhd.delete();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Test 3: Real El Torito UEFI ISO Boot via Real EDK II VirtioScsiDxe (/dev/sr0)
    // -------------------------------------------------------------------------

    @Test
    public void testRealElToritoUefiIsoBootViaEdk2VirtioScsi() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());
        OcRiscVConfig.uefiBootTimeoutSeconds = 0;

        byte[] efiApp = buildElToritoIsoTestAppPe();
        byte[] fat12Esp = buildCompliantFat12Esp("BOOTRISCV64.EFI", efiApp);
        byte[] isoBytes = buildCompliantElToritoIso(fat12Esp);

        File isoFile = new File(tempDir, "edk2_eltorito_test.iso");
        writeFile(isoFile, isoBytes);

        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        Edk2SimEnv env = new Edk2SimEnv("vm-edk2-iso-" + shortUuid(), edk2Magic());
        env.addFilesystem("iso-fs-1", new ReadOnlyFileSystem(isoFs), "EDK2-ISO");
        RiscVArchitecture arch = env.createArch(RAM_64M);
        assertTrue(arch.initialize());
        try {
            long t0 = System.nanoTime();
            bootArch(arch);
            assertTrue(arch.isEdk2Mode());
            assertEquals("Expected 0 VirtIO-Blk HDDs (ISO is on VirtIO-SCSI)", 0, arch.getVirtioBlockCount());
            assertNotNull("VirtioScsiDevice must be attached", arch.getVirtioScsi());
            assertNotNull(
                "El Torito ISO must be attached at SCSI optical target 0",
                arch.getVirtioScsi().getBackend(VirtioScsiDevice.OPTICAL_TARGET_START));

            StringBuilder log = new StringBuilder();
            boolean cleanShutdown = false;
            long deadline = System.nanoTime() + 45_000_000_000L;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnce(arch);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "EDK II El Torito ISO boot errored: " + ((ExecutionResult.Error) res).message
                            + "\nLog:\n"
                            + tail(log, 2000));
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    assertFalse("Expected shutdown (reboot=false)", ((ExecutionResult.Shutdown) res).reboot);
                    cleanShutdown = true;
                    break;
                }
                appendConsoleAndScreen(arch, log);
            }
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            String allText = log.toString() + "\n" + arch.getConsoleBridge().getScreenText();
            assertTrue(
                "EDK II VirtioScsiDxe must discover & execute El Torito BOOTRISCV64.EFI and print marker:\n"
                    + tail(new StringBuilder(allText), 2000),
                allText.contains("EDK2-ELTORITO-ISO-OK"));
            assertTrue("EFI app ResetSystem(EfiResetShutdown) must trigger clean SBI SRST shutdown", cleanShutdown);
            assertEquals(
                "TCG-JIT fallback steps MUST be 0 on El Torito ISO boot!",
                0L,
                arch.getNativeSession().getJitFallbackSteps());

            System.out.printf(
                Locale.ROOT,
                "[EDK2-Test3] El Torito ISO via VirtioScsiDxe -> BOOTRISCV64.EFI -> SBI SRST shutdown in %d ms | jitSteps=%d | jitFallbackSteps=%d%n",
                elapsedMs,
                arch.getNativeSession().getJitExecSteps(),
                arch.getNativeSession().getJitFallbackSteps());
        } finally {
            arch.close();
            isoFs.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test 4: Real EDK II VirtioGpuDxe GOP -> T4 Screen Pixel Rendering & ExitBootServices Reset
    // -------------------------------------------------------------------------

    @Test
    public void testEdk2VirtioGpuGopT4RenderingKeyboardRoutingAndExitBootServicesReset() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());
        OcRiscVConfig.uefiBootTimeoutSeconds = 0;

        byte[] gopApp = buildGopExitBootServicesAppPe();
        byte[] fat12Esp = buildCompliantFat12Esp("BOOTRISCV64.EFI", gopApp);
        byte[] isoBytes = buildCompliantElToritoIso(fat12Esp);
        File isoFile = new File(tempDir, "edk2_gop_test.iso");
        writeFile(isoFile, isoBytes);

        // Part A: T4 in MODE_AUTO -> VirtioGpuDxe GOP paints pixels -> T4 keyboard routes to UART -> ExitBootServices resets scanout!
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        screenT4.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_AUTO);
        Edk2SimEnv env = new Edk2SimEnv("vm-edk2-gop-" + shortUuid(), edk2Magic());
        env.addFilesystem("iso-gop-1", new ReadOnlyFileSystem(isoFs), "EDK2-GOP");
        env.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
        env.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);

        RiscVArchitecture arch = env.createArch(RAM_64M);
        assertTrue(arch.initialize());
        try {
            long t0 = System.nanoTime();
            bootArch(arch);
            assertTrue(arch.isEdk2Mode());
            assertNotNull("VirtioGpuDevice must be attached for T4 MODE_AUTO", arch.getVirtioGpu());
            assertFalse("fw_cfg nographic must be false when T4 GOP is active", arch.getFwCfg().isNographic());
            assertNotNull("T4 input listener must be bound", screenT4.getInputListener());

            StringBuilder log = new StringBuilder();
            boolean verifiedGopPixels = false;
            boolean sentContinueKeyViaT4 = false;
            boolean sawPostEbs = false;
            boolean cleanShutdown = false;

            long deadline = System.nanoTime() + 30_000_000_000L;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnce(arch);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "EDK II GOP test errored: " + ((ExecutionResult.Error) res).message
                            + "\nLog:\n"
                            + nonBlankLines(arch.getConsoleBridge().getScreenText()));
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    cleanShutdown = true;
                    break;
                }
                appendConsoleAndScreen(arch, log);
                arch.syncT4DisplayOnServerThread();

                String allText = log.toString() + "\n" + arch.getConsoleBridge().getScreenText();
                if (!verifiedGopPixels && allText.contains("EDK2-GOP-BLT-OK")) {
                    VirtioGpuDevice vgpu = arch.getVirtioGpu();
                    BochsDisplayPciDevice bochs = arch.getBochsDisplay();
                    assertTrue("VirtioGpuDxe must configure an active 2D scanout", vgpu.hasActiveScanout());
                    boolean gopVisible = vgpu.hasVisibleScanoutContent()
                        || (bochs != null && bochs.isDisplayEnabled() && arch.getFramebuffer() != null
                            && arch.getFramebuffer().hasPixelWrites());
                    assertTrue("EDK II GOP (QemuVideoDxe or VirtioGpuDxe) must flush visible non-blank pixels", gopVisible);

                    arch.syncT4DisplayOnServerThread();
                    int nonBlack = countNonBlackPixels(screenT4.getBuffer());
                    assertTrue(
                        "T4 ScreenT4Buffer must contain non-blank GOP pixels painted by EDK II (nonBlack="
                            + nonBlack
                            + ")",
                        nonBlack > 1000);
                    // Verify our exact 0xFF4020 orange-red GOP->Blt fill rectangle reached ScreenT4Buffer!
                    assertTrue(
                        "Expected orange-red 0xFF4020 GOP Blt pixel in ScreenT4Buffer",
                        screenContainsColorApprox(screenT4.getBuffer(), 0xFF, 0x40, 0x20));

                    // Verify T4 keyboard input during EDK II GOP routes to UART (0x1000_0000), NOT VirtIO-Input or xHCI!
                    assertTrue("Must still be in EDK II pre-OS while GOP app waits", arch.isEdk2PreOsActive());
                    assertFalse("VirtIO-Input has no EDK II driver", arch.getVirtioInput().isDriverReady());
                    int rxBefore = arch.getUart().getRxCount();
                    long xhciKbdBefore = arch.getXhciUsb().getKeyboardCompletedReports();
                    screenT4.getInputListener().onKeyEvent(34, 34, 'g', true, 0); // LWJGL KEY_G = 34
                    assertTrue(
                        "T4 keyboard press during EDK II GOP MUST enqueue into UART RX!",
                        arch.getUart().getRxCount() > rxBefore);
                    assertEquals(
                        "T4 keyboard during EDK II pre-OS MUST NOT duplicate into xHCI HID keyboard!",
                        0,
                        arch.getXhciUsb().getPendingKeyboardReportCount());
                    assertEquals(
                        "T4 keyboard during EDK II pre-OS MUST NOT complete xHCI HID keyboard reports!",
                        xhciKbdBefore,
                        arch.getXhciUsb().getKeyboardCompletedReports());
                    verifiedGopPixels = true;
                    sentContinueKeyViaT4 = true;
                }

                if (sentContinueKeyViaT4 && !sawPostEbs && allText.contains("EDK2-POST-EBS-OK")) {
                    sawPostEbs = true;
                    // VirtioGpuDxe's EVT_SIGNAL_EXIT_BOOT_SERVICES callback resets VirtioGpuDevice cleanly!
                    VirtioGpuDevice vgpu = arch.getVirtioGpu();
                    assertFalse(
                        "VirtioGpuDxe ExitBootServices must reset active firmware scanout",
                        vgpu.hasActiveScanout());
                    assertFalse(
                        "VirtioGpuDxe ExitBootServices must clear scanoutHasVisiblePixels",
                        vgpu.hasVisibleScanoutContent());
                    // Syncing T4 MODE_AUTO must now snap back cleanly to OcConsoleBridge text!
                    arch.syncT4DisplayOnServerThread();
                    if (arch.getFramebuffer() != null) {
                        assertFalse(
                            "Pre-OS EDK II GOP pixel-writes flag must be cleared on ExitBootServices",
                            arch.getFramebuffer().hasPixelWrites());
                    }
                    // Let app finish into SBI SRST shutdown (or send 'q' if waiting).
                    pushUartBytes(arch.getUart(), "q".getBytes(StandardCharsets.US_ASCII));
                }
            }

            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            assertTrue("Expected GOP Blt pixel verification:\n" + tail(log, 2000), verifiedGopPixels);
            assertTrue(
                "Expected T4 keyboard -> UART -> EDK II ConIn -> ExitBootServices completion:\n" + tail(log, 2000),
                sawPostEbs);
            assertTrue("Expected clean SBI SRST shutdown after ExitBootServices", cleanShutdown);
            assertEquals("TCG-JIT fallback steps MUST be 0!", 0L, arch.getNativeSession().getJitFallbackSteps());

            System.out.printf(
                Locale.ROOT,
                "[EDK2-Test4] VirtioGpuDxe GOP -> T4 pixels + T4 kbd->UART + ExitBootServices reset in %d ms | jitSteps=%d | jitFallbackSteps=%d%n",
                elapsedMs,
                arch.getNativeSession().getJitExecSteps(),
                arch.getNativeSession().getJitFallbackSteps());
        } finally {
            arch.close();
            isoFs.close();
        }

        // Part B: T4 in MODE_TEXT -> VirtioGpu exposure gated off so EDK II stays cleanly on serial VT100+!
        Iso9660FileSystem isoFsText = new Iso9660FileSystem(isoFile);
        TileEntityScreenT4 screenT4Text = new TileEntityScreenT4();
        screenT4Text.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_TEXT);
        Edk2SimEnv envText = new Edk2SimEnv("vm-edk2-text-" + shortUuid(), edk2Magic());
        envText.addFilesystem("iso-text-1", new ReadOnlyFileSystem(isoFsText), "EDK2-TEXT");
        envText.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
        envText.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4Text);

        RiscVArchitecture archText = envText.createArch(RAM_64M);
        assertTrue(archText.initialize());
        try {
            bootArch(archText);
            assertTrue(archText.isEdk2Mode());
            assertTrue("fw_cfg nographic must be true in T4 MODE_TEXT", archText.getFwCfg().isNographic());
            StringBuilder logText = new StringBuilder();
            long deadlineText = System.nanoTime() + 30_000_000_000L;
            boolean sawNoGop = false;
            while (System.nanoTime() < deadlineText) {
                ExecutionResult res = stepOnce(archText);
                appendConsoleAndScreen(archText, logText);
                String allText = logText.toString() + "\n" + archText.getConsoleBridge().getScreenText();
                if (allText.contains("EDK2-NO-GOP")) {
                    sawNoGop = true;
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    break;
                }
                assertNoErrorOrShutdown("T4 MODE_TEXT EDK II", res, logText, archText);
                if (sawNoGop) {
                    break;
                }
            }
            assertTrue(
                "In T4 MODE_TEXT, VirtioGpu must NOT be exposed to EDK II (LocateProtocol(GOP) must fail):\n"
                    + nonBlankLines(archText.getConsoleBridge().getScreenText()),
                sawNoGop);
            assertFalse(
                "VirtioGpu must remain inactive in T4 MODE_TEXT",
                archText.getVirtioGpu().hasActiveScanout());
        } finally {
            archText.close();
            isoFsText.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test 5: Real EDK II Live Snapshot Save & Restore (Setup TUI 0-Disk + Post-Linux + CRC32 Guard)
    // -------------------------------------------------------------------------

    @Test
    public void testEdk2LiveSnapshotSaveRestoreSetupTuiAndPostLinux() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        // --- 5A: 0-Disk EDK II Setup TUI Live Snapshot -> Teardown -> Fresh Restore + Continuation ---
        OcRiscVConfig.uefiBootTimeoutSeconds = 2;
        String setupUuid = "vm-edk2-snap-tui-" + shortUuid();
        NBTTagCompound tuiSnapNbt = new NBTTagCompound();
        long tuiNvramCrc;
        int preSnapConsoleW;
        int preSnapConsoleH;
        boolean preSnapGuestResized;
        File tuiSnapFile = new File(snapshotDir, setupUuid + ".ocsnap");

        TileEntityScreenT4 screenT4Pre = new TileEntityScreenT4();
        screenT4Pre.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_TEXT);
        screenT4Pre.getBuffer().setResolution(640, 480); // 80x30 physical text grid vs EDK II 240x56 XTWINOPS 8 virtual buffer
        Edk2SimEnv envTui1 = new Edk2SimEnv(setupUuid, edk2Magic());
        envTui1.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
        envTui1.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4Pre);
        RiscVArchitecture tuiArch1 = envTui1.createArch(RAM_64M);
        assertTrue(tuiArch1.initialize());
        try {
            bootArch(tuiArch1);
            assertTrue("0-disk EDK II VM must be eligible for external snapshot save at any stage",
                tuiArch1.isEligibleForExternalSnapshotSave());

            StringBuilder log1 = new StringBuilder();
            boolean injectedKey = false;
            boolean inSetup = false;
            long deadline = System.nanoTime() + 30_000_000_000L;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnce(tuiArch1);
                assertNoErrorOrShutdown("Setup TUI pre-snap", res, log1, tuiArch1);
                appendConsoleAndScreen(tuiArch1, log1);
                String combined = log1.toString() + "\n" + tuiArch1.getConsoleBridge().getScreenText();
                if (!injectedKey && combined.contains("Press ESCAPE")) {
                    pushUartBytes(tuiArch1.getUart(), new byte[] { 0x1B });
                    injectedKey = true;
                }
                if (combined.contains("Boot Manager") && combined.contains("Device Manager")
                    && combined.contains("Boot Maintenance Manager")) {
                    inSetup = true;
                    break;
                }
            }
            assertTrue(
                "Must reach Setup TUI before snapshot:\n" + nonBlankLines(tuiArch1.getConsoleBridge().getScreenText()),
                inSetup);
            tuiNvramCrc = tuiArch1.getPFlash1().computeCrc32();
            preSnapConsoleW = tuiArch1.getConsoleBridge().getWidth();
            preSnapConsoleH = tuiArch1.getConsoleBridge().getHeight();
            preSnapGuestResized = tuiArch1.getConsoleBridge().isGuestWindowResized();
            assertTrue("EDK II Setup TUI must have applied XTWINOPS 8 virtual resize", preSnapGuestResized);
            assertTrue(
                "EDK II Setup TUI virtual console width must exceed physical 80 cols, got " + preSnapConsoleW,
                preSnapConsoleW > 80);

            // Verify static EDK II Setup TUI does NOT trigger 20 Hz full-frame T4 repaints!
            tuiArch1.syncT4DisplayOnServerThread();
            assertFalse(
                "Static XTWINOPS 8 EDK II screen must NOT repaint every server tick on T4",
                tuiArch1.syncT4DisplayOnServerThread());

            OcRiscVMod.setServerStoppingForTest(true);
            tuiArch1.save(tuiSnapNbt);
            OcRiscVMod.setServerStoppingForTest(false);

            int nbtBytes = serializedNbtSize(tuiSnapNbt);
            assertTrue("EDK II snapshot chunk NBT must be < 20 KiB, got " + nbtBytes, nbtBytes < MAX_CHUNK_NBT_BYTES);
            assertTrue("External .ocsnap file must be created for 0-disk EDK II VM", tuiSnapFile.isFile());
        } finally {
            tuiArch1.close();
        }

        // Restore 0-disk Setup TUI snapshot into a brand-new RiscVArchitecture with live T4 screen!
        TileEntityScreenT4 screenT4Post = new TileEntityScreenT4();
        screenT4Post.getBuffer().setDisplayMode(ScreenT4Buffer.MODE_TEXT);
        screenT4Post.getBuffer().setResolution(640, 480);
        Edk2SimEnv envTui2 = new Edk2SimEnv(setupUuid, edk2Magic());
        envTui2.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
        envTui2.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4Post);
        RiscVArchitecture tuiArch2 = envTui2.createArch(RAM_64M);
        assertTrue(tuiArch2.initialize());
        try {
            tuiArch2.load(tuiSnapNbt);
            tuiArch2.onConnect();

            assertTrue("Restored EDK II Setup VM must stay initialized (no cold reboot!)", tuiArch2.isInitialized());
            assertTrue("Restored VM must stay in edk2Mode", tuiArch2.isEdk2Mode());
            assertTrue("Restored Setup TUI VM must stay in pre-OS", tuiArch2.isEdk2PreOsActive());
            assertTrue(
                "Restored Setup TUI must preserve allowGuestWindowResize=true",
                tuiArch2.getConsoleBridge().isAllowGuestWindowResize());
            assertTrue(
                "Restored Setup TUI must preserve guestWindowResized=true across syncLiveConsoleResolutionOnServerThread",
                tuiArch2.getConsoleBridge().isGuestWindowResized());
            assertEquals(
                "Restored Setup TUI must preserve virtual console width instead of cropping to 80",
                preSnapConsoleW,
                tuiArch2.getConsoleBridge().getWidth());
            assertEquals(
                "Restored Setup TUI must preserve virtual console height instead of cropping to physical rows",
                preSnapConsoleH,
                tuiArch2.getConsoleBridge().getHeight());
            assertEquals(
                "Restored Setup TUI physicalWidth must track live T4 text columns",
                screenT4Post.getBuffer().getTextColumns(),
                tuiArch2.getConsoleBridge().getPhysicalWidth());
            assertEquals(
                "Restored Setup TUI physicalHeight must track live T4 text rows",
                screenT4Post.getBuffer().getTextRows(),
                tuiArch2.getConsoleBridge().getPhysicalHeight());
            // Verify static restored Setup TUI also avoids 20 Hz full-frame T4 repaint floods!
            tuiArch2.syncT4DisplayOnServerThread();
            assertFalse(
                "Restored static XTWINOPS 8 EDK II screen must NOT repaint every server tick on T4",
                tuiArch2.syncT4DisplayOnServerThread());
            assertNotNull("Restored PFlash0 must exist", tuiArch2.getPFlash0());
            assertNotNull("Restored PFlash1 must exist", tuiArch2.getPFlash1());
            assertNotNull("Restored QemuFwCfg must exist", tuiArch2.getFwCfg());
            assertNotNull("Restored GoldfishRtc must exist", tuiArch2.getGoldfishRtc());
            assertEquals("Restored PFlash1 NVRAM CRC32 must match pre-snapshot!", tuiNvramCrc,
                tuiArch2.getPFlash1().computeCrc32());
            assertFalse(".ocsnap must be consumed on restore", tuiSnapFile.exists());

            // Inject Down Arrow + Enter into restored Setup TUI to verify live continuation!
            String screenBeforeKey = tuiArch2.getConsoleBridge().getScreenText();
            pushUartBytes(tuiArch2.getUart(), "\u001B[B\r".getBytes(StandardCharsets.US_ASCII));
            StringBuilder postRestoreLog = new StringBuilder();
            long resDeadline = System.nanoTime() + 10_000_000_000L;
            boolean responded = false;
            while (System.nanoTime() < resDeadline) {
                ExecutionResult res = stepOnce(tuiArch2);
                assertNoErrorOrShutdown("Setup TUI post-restore", res, postRestoreLog, tuiArch2);
                appendConsoleAndScreen(tuiArch2, postRestoreLog);
                String screenNow = tuiArch2.getConsoleBridge().getScreenText();
                if (!screenNow.equals(screenBeforeKey)) {
                    responded = true;
                    break;
                }
            }
            assertTrue("Restored Setup TUI must respond to live UART keystrokes!", responded);
            assertEquals(
                "Restored Setup TUI TCG-JIT fallback steps MUST be 0!",
                0L,
                tuiArch2.getNativeSession().getJitFallbackSteps());
            System.out.printf(
                Locale.ROOT,
                "[EDK2-Test5A] 0-disk Setup TUI live snapshot/restore OK | jitSteps=%d | jitFallbackSteps=%d%n",
                tuiArch2.getNativeSession().getJitExecSteps(),
                tuiArch2.getNativeSession().getJitFallbackSteps());

            // Verify EDK II firmware CRC32 mismatch safely rejects snapshot & falls back to cold boot!
            String badCrcUuid = "vm-edk2-badcrc-" + shortUuid();
            File badSnapFile = new File(snapshotDir, badCrcUuid + ".ocsnap");
            String badSnapId = VmSnapshotStore.newSnapshotId();
            NBTTagCompound badMeta = new NBTTagCompound();
            badMeta.setBoolean("initialized", true);
            badMeta.setBoolean("linuxMode", true);
            badMeta.setBoolean(VmSnapshotStore.NBT_EDK2_MODE, true);
            badMeta.setLong(
                VmSnapshotStore.NBT_EDK2_FIRMWARE_CRC32,
                Edk2FirmwareAssets.getCodeFirmwareCrc32() ^ 0xDEAD_BEEFL);
            VmSnapshotStore.writeSnapshot(
                badSnapFile,
                badSnapId,
                tuiArch2.getCpu().getRam(),
                badMeta,
                null,
                null,
                Collections.<VmSnapshotStore.InlineBlockPayload>emptyList());
            NBTTagCompound badRoot = new NBTTagCompound();
            NBTTagCompound badPtr = new NBTTagCompound();
            badPtr.setLong("memoryBytesLong", RAM_64M);
            badPtr.setInteger("memoryBytes", RAM_64M);
            badPtr.setString("extSnapId", badSnapId);
            badPtr.setString("extSnapFile", badSnapFile.getName());
            badRoot.setTag("ocRiscV", badPtr);

            Edk2SimEnv envBadCrc = new Edk2SimEnv(badCrcUuid, edk2Magic());
            RiscVArchitecture badCrcArch = envBadCrc.createArch(RAM_64M);
            assertTrue(badCrcArch.initialize());
            try {
                badCrcArch.load(badRoot);
                badCrcArch.onConnect();
                assertFalse("Mismatched firmware CRC32 snapshot MUST be rejected (initialized=false -> cold boot)",
                    badCrcArch.isInitialized());
                assertFalse("Rejected snapshot must not leave edk2Mode half-enabled", badCrcArch.isEdk2Mode());
                assertFalse("Rejected .ocsnap must be deleted cleanly", badSnapFile.exists());
            } finally {
                badCrcArch.close();
            }
        } finally {
            tuiArch2.close();
        }

        // --- 5B: Post-Linux Live Snapshot & Restore on Real Alpine .svhd ---
        Assume.assumeTrue("Real Alpine .svhd required at " + REAL_ALPINE_SVHD, REAL_ALPINE_SVHD.isFile());
        OcRiscVConfig.uefiBootTimeoutSeconds = 0;

        String hddAddr = "hdd-edk2-snap-" + shortUuid();
        String linuxUuid = "vm-edk2-snap-linux-" + shortUuid();
        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File tmpSvhd = new File(disksDir, hddAddr + ".svhd");
        Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);

        long diskCapacity;
        try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(tmpSvhd, 512L * 1024L * 1024L, true)) {
            diskCapacity = probe.getSizeBytes();
        }

        NBTTagCompound linuxSnapNbt = new NBTTagCompound();
        long linuxNvramCrc;
        try {
            Edk2SimEnv envL1 = new Edk2SimEnv(linuxUuid, edk2Magic());
            envL1.addHostFilesystem(hddAddr, ocHddDir, diskCapacity, "alpine-snap");
            RiscVArchitecture lArch1 = envL1.createArch(RAM_256M);
            assertTrue(lArch1.initialize());
            try {
                bootArch(lArch1);
                StringBuilder log = new StringBuilder();
                boolean sentGrubC = false;
                boolean sentGrubBoot = false;
                boolean sentPreSnap = false;
                boolean preSnapDone = false;
                long deadline = System.nanoTime() + 60_000_000_000L;
                OcRiscVConfig.maxSliceMillis = 10;
                while (System.nanoTime() < deadline) {
                    if (lArch1.isEdk2OsEntered()) {
                        OcRiscVConfig.maxSliceMillis = 50;
                    }
                    ExecutionResult res = stepOnce(lArch1);
                    assertNoErrorOrShutdown("EDK II Linux pre-snap", res, log, lArch1);
                    appendConsoleAndScreen(lArch1, log);
                    String text = log.toString();
                    String screen = lArch1.getConsoleBridge().getScreenText();
                    if (!sentGrubC && lArch1.isEdk2PreOsActive()
                        && (text.contains("GNU GRUB") || screen.contains("GNU GRUB"))) {
                        pushUartBytes(lArch1.getUart(), "c".getBytes(StandardCharsets.US_ASCII));
                        sentGrubC = true;
                    }
                    if (sentGrubC && !sentGrubBoot && lArch1.isEdk2PreOsActive()
                        && (text.contains("grub>") || screen.contains("grub>"))) {
                        String cmd = "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                            + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                            + "modules=sd-mod,usb-storage,ext4 rootfstype=ext4 console=ttyS0,9600 init=/bin/sh\r"
                            + "initrd /boot/initramfs-lts\r"
                            + "boot\r";
                        pushUartBytes(lArch1.getUart(), cmd.getBytes(StandardCharsets.US_ASCII));
                        sentGrubBoot = true;
                    }
                    if (lArch1.isEdk2OsEntered() && !sentPreSnap
                        && (text.contains("/ #") || text.contains("can't access tty"))) {
                        pushUartBytes(
                            lArch1.getUart(),
                            ("mount -t tmpfs tmpfs /tmp 2>/dev/null; echo EDK2_RAM_ALIVE_4242 > /tmp/edk2_snap_ok && "
                                + "cat /tmp/edk2_snap_ok && echo EDK2_PRE_SNAP_\"\"DONE\n")
                                    .getBytes(StandardCharsets.US_ASCII));
                        sentPreSnap = true;
                    }
                    if (sentPreSnap && text.contains("EDK2_PRE_SNAP_DONE")) {
                        preSnapDone = true;
                        break;
                    }
                    if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                        lArch1.getClint().tick(250_000L, lArch1.getCpu().getCsrs());
                    }
                }
                assertTrue("Linux shell must create RAM marker before snapshot:\n" + tail(log, 2000), preSnapDone);
                linuxNvramCrc = lArch1.getPFlash1().computeCrc32();

                OcRiscVMod.setServerStoppingForTest(true);
                lArch1.save(linuxSnapNbt);
                OcRiscVMod.setServerStoppingForTest(false);
            } finally {
                OcRiscVConfig.maxSliceMillis = 50;
                lArch1.close();
            }

            // Restore into fresh RiscVArchitecture and verify RAM marker survives without reboot!
            Edk2SimEnv envL2 = new Edk2SimEnv(linuxUuid, edk2Magic());
            envL2.addHostFilesystem(hddAddr, ocHddDir, diskCapacity, "alpine-snap");
            RiscVArchitecture lArch2 = envL2.createArch(RAM_256M);
            assertTrue(lArch2.initialize());
            try {
                lArch2.load(linuxSnapNbt);
                lArch2.onConnect();

                assertTrue("Post-Linux restored EDK II VM must stay initialized", lArch2.isInitialized());
                assertTrue("Restored VM must stay in edk2Mode", lArch2.isEdk2Mode());
                assertTrue("Restored post-Linux VM must preserve edk2OsEntered=true", lArch2.isEdk2OsEntered());
                assertFalse("Restored post-Linux VM must NOT revert to pre-OS", lArch2.isEdk2PreOsActive());
                assertEquals("Restored post-Linux NVRAM CRC32 must match", linuxNvramCrc,
                    lArch2.getPFlash1().computeCrc32());

                pushUartBytes(
                    lArch2.getUart(),
                    "cat /tmp/edk2_snap_ok && echo EDK2_POST_SNAP_\"\"VERIFIED\n".getBytes(StandardCharsets.US_ASCII));
                StringBuilder log2 = new StringBuilder();
                boolean verified = false;
                long deadline2 = System.nanoTime() + 20_000_000_000L;
                while (System.nanoTime() < deadline2) {
                    ExecutionResult res = stepOnce(lArch2);
                    assertNoErrorOrShutdown("EDK II Linux post-restore", res, log2, lArch2);
                    appendConsoleAndScreen(lArch2, log2);
                    if (log2.toString().contains("EDK2_RAM_ALIVE_4242")
                        && log2.toString().contains("EDK2_POST_SNAP_VERIFIED")) {
                        verified = true;
                        break;
                    }
                    if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                        lArch2.getClint().tick(250_000L, lArch2.getCpu().getCsrs());
                    }
                }
                assertTrue("RAM-only /tmp/edk2_snap_ok must survive EDK II snapshot restore:\n" + tail(log2, 1500),
                    verified);
                assertEquals(
                    "Restored post-Linux EDK II TCG-JIT fallback steps MUST be 0!",
                    0L,
                    lArch2.getNativeSession().getJitFallbackSteps());
                System.out.printf(
                    Locale.ROOT,
                    "[EDK2-Test5B] Post-Linux EDK II live snapshot/restore OK | jitSteps=%d | jitFallbackSteps=%d%n",
                    lArch2.getNativeSession().getJitExecSteps(),
                    lArch2.getNativeSession().getJitFallbackSteps());
            } finally {
                lArch2.close();
            }
        } finally {
            if (tmpSvhd.exists()) {
                tmpSvhd.delete();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Test 6: EEPROM Label, Low-RAM Guard, One-Shot "reset-nvram", Config & Analyzer Labels
    // -------------------------------------------------------------------------

    @Test
    public void testEepromLabelLowRamResetNvramConfigAndAnalyzerLabels() throws Exception {
        // 1. Exact 20-char EEPROM label (within OpenComputers' 24-char limit).
        assertEquals("EEPROM (EDK II UEFI)", OcRiscVMod.EDK2_UEFI_EEPROM_NAME);
        assertEquals(20, OcRiscVMod.EDK2_UEFI_EEPROM_NAME.length());
        assertEquals("OCEDK2V1", RiscVArchitecture.EDK2_BOOT_MAGIC_STRING);

        // 2. Config clamping & defaults (KEEP CURRENT_CONFIG_VERSION == 6!).
        assertEquals(6, OcRiscVConfig.CURRENT_CONFIG_VERSION);
        assertEquals("builtin", OcRiscVConfig.normalizeUefiEngine(null));
        assertEquals("builtin", OcRiscVConfig.normalizeUefiEngine("unknown"));
        assertEquals("edk2", OcRiscVConfig.normalizeUefiEngine("EDK2"));
        OcRiscVConfig.uefiBootTimeoutSeconds = -5;
        assertEquals(0, OcRiscVConfig.getUefiBootTimeoutMillis());
        OcRiscVConfig.uefiBootTimeoutSeconds = 99;
        assertEquals(30_000, OcRiscVConfig.getUefiBootTimeoutMillis());
        OcRiscVConfig.uefiBootTimeoutSeconds = 3;
        assertEquals(3_000, OcRiscVConfig.getUefiBootTimeoutMillis());

        // 3. Low RAM (< 64 MiB) must fail cleanly with explicit error message.
        Edk2SimEnv lowRamEnv = new Edk2SimEnv("vm-edk2-lowram-" + shortUuid(), edk2Magic());
        RiscVArchitecture lowRamArch = lowRamEnv.createArch(32 * 1024 * 1024);
        assertTrue(lowRamArch.initialize());
        try {
            ExecutionResult r1 = lowRamArch.runThreaded(false);
            assertTrue(r1 instanceof ExecutionResult.SynchronizedCall);
            lowRamArch.runSynchronized();
            ExecutionResult r2 = lowRamArch.runThreaded(true);
            assertTrue("Expected ExecutionResult.Error on 32 MiB RAM, got " + r2, r2 instanceof ExecutionResult.Error);
            String msg = ((ExecutionResult.Error) r2).message;
            assertTrue("Error must mention 64 MiB minimum, got: " + msg, msg.contains("64 MiB"));
            assertTrue("Error must report installed 32 MiB, got: " + msg, msg.contains("32 MiB"));
        } finally {
            lowRamArch.close();
        }

        // 4. One-shot "reset-nvram" EEPROM data directive resets PFlash1 to pristine & clears EEPROM data!
        String resetUuid = "vm-edk2-reset-" + shortUuid();
        File resetVarsFile = new File(nvramDir, UefiNvramStore.buildNvramFileName(resetUuid));
        PFlashCfi01Device seeded = Edk2FirmwareAssets.createPristineVarsFlashDevice();
        long pristineCrc = seeded.computeCrc32();
        // Mutate a byte in VARS region (NOR 0xFF -> 0x5A) and save to .vars on disk.
        seeded.write32(0x1000L, 0x0040_0040);
        seeded.write32(0x1000L, 0x5A5A_5A5A);
        seeded.write32(0x1000L, 0x00FF_00FF);
        long mutatedCrc = seeded.computeCrc32();
        assertTrue("Mutated NVRAM must differ from pristine", mutatedCrc != pristineCrc);
        UefiNvramStore.saveAtomic(resetVarsFile, seeded);

        Edk2SimEnv resetEnv = new Edk2SimEnv(resetUuid, edk2Magic());
        resetEnv.setEepromData("reset-nvram".getBytes(StandardCharsets.UTF_8));
        RiscVArchitecture resetArch = resetEnv.createArch(RAM_64M);
        assertTrue(resetArch.initialize());
        try {
            bootArch(resetArch);
            assertTrue(resetArch.isEdk2Mode());
            assertEquals("reset-nvram must restore PFlash1 to pristine template", pristineCrc,
                resetArch.getPFlash1().computeCrc32());
            assertEquals("One-shot reset-nvram must clear EEPROM data!", 0, resetEnv.getEepromData().length);
            // Verify .vars on disk was also updated to pristine.
            PFlashCfi01Device checkDisk = Edk2FirmwareAssets.createPristineVarsFlashDevice();
            assertEquals(UefiNvramStore.LoadResult.LOADED_EXISTING, UefiNvramStore.loadOrInit(resetVarsFile, checkDisk));
            assertEquals("Persisted .vars file must now match pristine template", pristineCrc, checkDisk.computeCrc32());
        } finally {
            resetArch.close();
        }

        // 5. Opt-in defaultUefiEngine = "edk2" upgrades "OCLINUX1" when RAM >= 64 MiB and UEFI media present,
        //    and falls back to built-in UEFI when RAM < 64 MiB.
        byte[] isoBytes = buildCompliantElToritoIso(buildCompliantFat12Esp("BOOTRISCV64.EFI", buildElToritoIsoTestAppPe()));
        File isoFile = new File(tempDir, "edk2_optin_test.iso");
        writeFile(isoFile, isoBytes);
        OcRiscVConfig.defaultUefiEngine = OcRiscVConfig.UEFI_ENGINE_EDK2;
        OcRiscVConfig.uefiBootTimeoutSeconds = 5;

        Iso9660FileSystem isoFs64 = new Iso9660FileSystem(isoFile);
        Edk2SimEnv optIn64Env = new Edk2SimEnv("vm-optin-64-" + shortUuid(),
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        optIn64Env.addFilesystem("iso-optin-64", new ReadOnlyFileSystem(isoFs64), "OPTIN");
        RiscVArchitecture optIn64Arch = optIn64Env.createArch(RAM_64M);
        assertTrue(optIn64Arch.initialize());
        try {
            bootArch(optIn64Arch);
            assertTrue("OCLINUX1 with defaultUefiEngine=edk2 + 64M + UEFI media must upgrade to EDK II",
                optIn64Arch.isEdk2Mode());
            assertEquals(5_000, optIn64Arch.getFwCfg().getBootMenuWaitMs());
        } finally {
            optIn64Arch.close();
            isoFs64.close();
        }

        Iso9660FileSystem isoFs32 = new Iso9660FileSystem(isoFile);
        Edk2SimEnv optIn32Env = new Edk2SimEnv("vm-optin-32-" + shortUuid(),
            RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
        optIn32Env.addFilesystem("iso-optin-32", new ReadOnlyFileSystem(isoFs32), "OPTIN32");
        RiscVArchitecture optIn32Arch = optIn32Env.createArch(32 * 1024 * 1024);
        assertTrue(optIn32Arch.initialize());
        try {
            bootArchAllowShutdown(optIn32Arch);
            assertFalse("OCLINUX1 with < 64M must fall back to built-in UEFI instead of failing",
                optIn32Arch.isEdk2Mode());
            assertNotNull("Built-in UefiFirmware must be active on 32M fallback", optIn32Arch.getUefiFirmware());
            assertFalse(
                "Non-EDK2 built-in UEFI VM must keep allowGuestWindowResize=false",
                optIn32Arch.getConsoleBridge().isAllowGuestWindowResize());
        } finally {
            optIn32Arch.close();
            isoFs32.close();
        }

        // 6. Analyzer labels: EDK II UEFI (pre-OS low-VA) vs Linux (EDK II UEFI) (high-half VA)
        //    + verify existing ExecutionDiagnostics constructors stay intact!
        RiscVArchitecture.ExecutionDiagnostics preOsDiag = new RiscVArchitecture.ExecutionDiagnostics(
            RiscVArchitecture.ExecutionMode.TCG_JIT,
            null,
            true,
            true,
            true,
            1200.0,
            95.0,
            500_000L,
            500_000L,
            0L,
            50L,
            128,
            1L);
        RiscVArchitecture.ExecutionDiagnostics postOsDiag = new RiscVArchitecture.ExecutionDiagnostics(
            RiscVArchitecture.ExecutionMode.TCG_JIT,
            null,
            true,
            false,
            true,
            1400.0,
            90.0,
            5_000_000L,
            5_000_000L,
            0L,
            200L,
            1024,
            2L);
        ChatComponentTranslation preLine = RiscVAnalyzerHandler.formatRuntimeLine(-1, preOsDiag);
        ChatComponentTranslation postLine = RiscVAnalyzerHandler.formatRuntimeLine(-1, postOsDiag);
        assertEquals(
            "chat.ocriscv.analyzer.guest.edk2_uefi",
            ((ChatComponentTranslation) preLine.getFormatArgs()[0]).getKey());
        assertEquals(
            "chat.ocriscv.analyzer.guest.linux_edk2",
            ((ChatComponentTranslation) postLine.getFormatArgs()[0]).getKey());

        // Verify Analyzer collects live EDK II machine messages properly.
        List<IChatComponent> legacyMsgs = RiscVAnalyzerHandler.buildDiagnosticMessages(null);
        assertEquals(0, legacyMsgs.size());
    }

    // -------------------------------------------------------------------------
    // Test 7 (Bug #1): 8-Entry LiberNT-Style 4 GiB GPT (Corrupt Primary + Valid Backup at 4 GiB EOF
    //                  + Missing PMBR) Flashed onto 8 GiB .svhd -> GptImageRepair -> Live EDK II Boot!
    // -------------------------------------------------------------------------

    @Test
    public void testLiveEdk2BootRepairedLiberNt8Entry4GiBOn8GiBSvhd() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());
        assertTrue("Bundled EDK II firmware assets must be present", Edk2FirmwareAssets.isAvailable());

        OcRiscVConfig.uefiBootTimeoutSeconds = 0;
        final long size4G = 4L * 1024L * 1024L * 1024L;
        final long size8G = 8L * 1024L * 1024L * 1024L;
        final long lastLba4G = size4G / 512L - 1L; // 8,388,607
        final long lastLba8G = size8G / 512L - 1L; // 16,777,215

        String hddAddr = "hdd-edk2-libernt-" + shortUuid();
        String machineUuid = "vm-edk2-libernt-" + shortUuid();

        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File svhdFile = new File(disksDir, hddAddr + ".svhd");

        byte[] efiApp = buildBannerShutdownAppPe("EDK2-GPT-REPAIR-8ENTRY-OK\r\n");

        // Build exact info2.png / bug11.png worst-case 4 GiB 8-entry LiberNT GPT image inside an 8 GiB .svhd:
        // - /dev/vda1 2048..4095, /dev/vda2 4096..12287, /dev/vda3 16384..147455 (FAT32 ESP), /dev/vda4 147456..8388607
        // - Corrupted Primary GPT Header CRC at LBA 1 (TEST 1C / bug11.png!)
        // - Valid Backup GPT at old 4 GiB EOF (8388607)
        // - All-zero LBA 0 (missing 0xEE Protective MBR!)
        try (SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdFile, size8G, false, 16)) {
            writeLiberNt8Entry4GiBImageWithFat32Esp(disk, size4G, efiApp);
            // Corrupt Primary Header CRC at LBA 1 and wipe LBA 0 completely (no PMBR).
            byte[] lba1 = new byte[512];
            disk.read(512L, lba1, 0, 512);
            lba1[16] ^= (byte) 0xFF;
            disk.write(512L, lba1, 0, 512);
            disk.write(0L, new byte[512], 0, 512);

            // Mode A post-download repair must recover Primary from 4 GiB Backup, relocate Backup to 8 GiB EOF,
            // set LastUsableLBA = 16,777,212, and synthesize a valid 0xEE Protective MBR!
            GptImageRepair.RepairResult rep = GptImageRepair.repairAfterDownload(disk, size4G);
            assertTrue("Expected Mode A GPT repair to succeed", rep.repaired);
            assertTrue("Expected Backup-to-Primary recovery", rep.recoveredPrimaryFromBackup);
            assertTrue("Expected Protective MBR synthesis", rep.synthesizedProtectiveMbr);
            assertEquals(lastLba4G, rep.oldAlternateLba);
            assertEquals(lastLba8G, rep.newAlternateLba);
            assertEquals(16777212L, rep.newLastUsableLba);
            assertEquals("Expected valid 4-partition GPT after repair", 4, ElToritoGptScanner.scan(disk).partitions.size());
            assertNotNull("Expected FAT32 ESP at /dev/vda3", ElToritoGptScanner.scan(disk).preferredEsp);
            disk.flushSync();
        }

        // Now boot real bundled TianoCore EDK II firmware against the repaired 8 GiB .svhd!
        Edk2SimEnv env = new Edk2SimEnv(machineUuid, edk2Magic());
        env.addHostFilesystem(hddAddr, ocHddDir, size8G, "libernt-8g");
        RiscVArchitecture arch = env.createArch(RAM_64M);
        assertTrue(arch.initialize());
        try {
            long t0 = System.nanoTime();
            bootArch(arch);
            assertTrue(arch.isEdk2Mode());
            assertEquals(1, arch.getVirtioBlockCount());
            assertEquals(size8G, arch.getVirtioBlock(0).getBackend().getSizeBytes());

            StringBuilder log = new StringBuilder();
            boolean sawBanner = false;
            boolean cleanShutdown = false;
            long deadline = System.nanoTime() + 45_000_000_000L;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnce(arch);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "EDK II repaired GPT boot errored: " + ((ExecutionResult.Error) res).message
                            + "\nLog:\n"
                            + tail(log, 2000));
                }
                appendConsoleAndScreen(arch, log);
                String combined = log.toString() + "\n" + arch.getConsoleBridge().getScreenText();
                if (!sawBanner && combined.contains("EDK2-GPT-REPAIR-8ENTRY-OK")) {
                    sawBanner = true;
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    assertFalse("Expected clean shutdown (reboot=false)", ((ExecutionResult.Shutdown) res).reboot);
                    cleanShutdown = true;
                    break;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint().tick(250_000L, arch.getCpu().getCsrs());
                }
            }

            assertTrue("Expected EDK II to boot BOOTRISCV64.EFI from repaired 8-entry GPT FAT32 ESP!\nLog:\n"
                + tail(log, 2000), sawBanner);
            assertTrue("Expected clean EFI_RESET_SHUTDOWN from BOOTRISCV64.EFI", cleanShutdown);
            assertFalse(
                "Must NOT fail to load UEFI boot device:\n" + tail(log, 2000),
                log.toString().contains("BdsDxe: failed to load"));
            assertEquals(
                "TCG-JIT fallback steps MUST be 0!",
                0L,
                arch.getNativeSession().getJitFallbackSteps());

            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            System.out.printf(
                Locale.ROOT,
                "[EDK2-Test7-Bug1] Repaired 8-entry LiberNT 4G-in-8G GPT -> EDK II -> BOOTRISCV64.EFI in %d ms | jitFallbackSteps=0%n",
                elapsedMs);
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test 8 (Bug #2): Multi-HDD Deterministic Bay Ordering (Bay 0 Alpine + Bay 1 8 GiB HDD with
    //                  Lower UUID in Unsorted HashMap) + Persisted NVRAM -> Zero BdsDxe Boot Errors!
    // -------------------------------------------------------------------------

    @Test
    public void testLiveEdk2MultiHddBayOrderPreservesAlpineBootDiskAndPersistedNvram() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd required at " + REAL_ALPINE_SVHD, REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        OcRiscVConfig.uefiBootTimeoutSeconds = 0;
        // Intentionally pick Bay 0 UUID ("ffff0000-...") that sorts AFTER Bay 1 UUID ("0000aaaa-...")!
        final String bay0AlpineUuid = "ffff0000-0000-4000-8000-000000000001";
        final String bay1DataUuid = "0000aaaa-0000-4000-8000-000000000002";
        final String machineUuid = "vm-edk2-multihdd-" + shortUuid();
        final long size8G = 8L * 1024L * 1024L * 1024L;

        File ocBay0Dir = new File(new File(tempDir, "opencomputers"), bay0AlpineUuid);
        File ocBay1Dir = new File(new File(tempDir, "opencomputers"), bay1DataUuid);
        assertTrue(ocBay0Dir.mkdirs());
        assertTrue(ocBay1Dir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());

        // Copy real Alpine .svhd into isolated /tmp/ directory (NEVER mutate original!).
        File bay0Svhd = new File(disksDir, bay0AlpineUuid + ".svhd");
        Files.copy(REAL_ALPINE_SVHD.toPath(), bay0Svhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
        long alpineCapacity;
        try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(bay0Svhd, 512L * 1024L * 1024L, true)) {
            alpineCapacity = probe.getSizeBytes();
        }

        // Create a second 8 GiB HDD in Bay 1 (empty sparse disk).
        File bay1Svhd = new File(disksDir, bay1DataUuid + ".svhd");
        try (SparseDiskBlockBackend second = new SparseDiskBlockBackend(bay1Svhd, size8G, false, 8)) {
            second.flushSync();
        }

        Item dummyItem = new Item();
        ItemStack bay0Stack = createMockOcHddStack(dummyItem, bay0AlpineUuid);
        ItemStack bay1Stack = createMockOcHddStack(dummyItem, bay1DataUuid);

        // Phase 1: Single-HDD Alpine boot to populate persistent EDK II NVRAM (Boot0001 -> slot 0 / 0x10001000).
        Edk2SimEnv env1 = new Edk2SimEnv(machineUuid, edk2Magic());
        env1.useUnsortedHashMapForComponents();
        env1.addInternalComponent(bay0Stack);
        env1.addHostFilesystem(bay0AlpineUuid, ocBay0Dir, alpineCapacity, "alpine-bay0");
        RiscVArchitecture arch1 = env1.createArch(RAM_256M);
        assertTrue(arch1.initialize());
        try {
            bootArch(arch1);
            assertEquals(1, arch1.getVirtioBlockCount());
            StringBuilder log1 = new StringBuilder();
            boolean sawGrub1 = false;
            OcRiscVConfig.maxSliceMillis = 10;
            long deadline1 = System.nanoTime() + 45_000_000_000L;
            while (System.nanoTime() < deadline1) {
                ExecutionResult res = stepOnce(arch1);
                assertNoErrorOrShutdown("Multi-HDD Phase 1", res, log1, arch1);
                appendConsoleAndScreen(arch1, log1);
                String combined = log1.toString() + "\n" + arch1.getConsoleBridge().getScreenText();
                if (combined.contains("GNU GRUB") || combined.contains("Loading Linux")) {
                    sawGrub1 = true;
                    break;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch1.getClint().tick(250_000L, arch1.getCpu().getCsrs());
                }
            }
            assertTrue("Phase 1 must reach Alpine GRUB2 and persist NVRAM:\n" + tail(log1, 1500), sawGrub1);
            assertTrue("Phase 1 must flush EDK II NVRAM", arch1.flushUefiNvram(true));
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
            arch1.close();
        }

        // Phase 2: Insert 8 GiB Bay 1 HDD (with lexicographically smaller UUID "0000aaaa-...") into the same machine!
        // Put Bay 1 into component map BEFORE Bay 0 AND use unsorted HashMap to stress ordering.
        Edk2SimEnv env2 = new Edk2SimEnv(machineUuid, edk2Magic());
        env2.useUnsortedHashMapForComponents();
        env2.addInternalComponent(bay0Stack);
        env2.addInternalComponent(bay1Stack);
        env2.addHostFilesystem(bay1DataUuid, ocBay1Dir, size8G, "data-bay1");
        env2.addHostFilesystem(bay0AlpineUuid, ocBay0Dir, alpineCapacity, "alpine-bay0");

        RiscVArchitecture arch2 = env2.createArch(RAM_256M);
        assertTrue(arch2.initialize());
        try {
            long t0 = System.nanoTime();
            bootArch(arch2);
            assertEquals("Expected 2 VirtIO-Blk HDDs attached", 2, arch2.getVirtioBlockCount());
            assertEquals(
                "Bay 0 Alpine HDD MUST stay at VirtIO-Blk slot 0 (0x10001000)!",
                alpineCapacity,
                arch2.getVirtioBlock(0).getBackend().getSizeBytes());
            assertEquals(
                "Bay 1 8 GiB HDD MUST stay at VirtIO-Blk slot 1 (0x10002000)!",
                size8G,
                arch2.getVirtioBlock(1).getBackend().getSizeBytes());

            StringBuilder log2 = new StringBuilder();
            boolean sawGrub2 = false;
            boolean sentEnter = false;
            boolean sawLinux = false;
            OcRiscVConfig.maxSliceMillis = 10;
            long deadline2 = System.nanoTime() + 60_000_000_000L;
            while (System.nanoTime() < deadline2) {
                if (arch2.isEdk2OsEntered()) {
                    OcRiscVConfig.maxSliceMillis = 50;
                }
                ExecutionResult res = stepOnce(arch2);
                assertNoErrorOrShutdown("Multi-HDD Phase 2", res, log2, arch2);
                appendConsoleAndScreen(arch2, log2);
                String combined = log2.toString() + "\n" + arch2.getConsoleBridge().getScreenText();
                if (!sawGrub2 && (combined.contains("GNU GRUB") || combined.contains("Loading Linux"))) {
                    sawGrub2 = true;
                }
                if (sawGrub2 && !sentEnter && arch2.isEdk2PreOsActive()) {
                    pushUartBytes(arch2.getUart(), "\r".getBytes(StandardCharsets.US_ASCII));
                    sentEnter = true;
                }
                if (combined.contains("Linux version") || arch2.isEdk2OsEntered()) {
                    sawLinux = true;
                    break;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch2.getClint().tick(250_000L, arch2.getCpu().getCsrs());
                }
            }
            OcRiscVConfig.maxSliceMillis = 50;

            String fullLog = log2.toString();
            assertTrue("Phase 2 must boot Alpine GRUB2 cleanly from Bay 0:\n" + tail(log2, 2000), sawGrub2);
            assertTrue("Phase 2 must launch Alpine Linux kernel cleanly:\n" + tail(log2, 2000), sawLinux);
            assertFalse(
                "Multi-HDD boot with Bay 0 Alpine MUST emit ZERO 'BdsDxe: failed to load' messages!\n" + tail(log2, 2000),
                fullLog.contains("BdsDxe: failed to load"));
            assertEquals(
                "TCG-JIT fallback steps MUST be 0!",
                0L,
                arch2.getNativeSession().getJitFallbackSteps());

            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            System.out.printf(
                Locale.ROOT,
                "[EDK2-Test8-Bug2] 2-HDD Bay0=Alpine + Bay1=8G (lower UUID) + persisted NVRAM -> Linux in %d ms | 0 BdsDxe errors | jitFallbackSteps=0%n",
                elapsedMs);
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
            arch2.close();
        }
    }

    // -------------------------------------------------------------------------
    // Real RV64 PE32+ EFI Applications & Spec-Compliant FAT12 / FAT32 / El Torito Builders
    // -------------------------------------------------------------------------

    // -------------------------------------------------------------------------
    // Live LiberNT (NT 10 RISC-V) probe via EDK II + PCIe ECAM + VirtIO-PCI block (opt-in diagnostic)
    // -------------------------------------------------------------------------

    /**
     * Opt-in long-running live probe ({@code OCRISCV_LIBERNT_LIVE=1}): boots a /tmp copy of
     * {@code /root/mcmods/LiberNT.svhd} through EDK II with the boot disk on VirtIO-PCI
     * ({@code 1af4:1042} at {@code 00:01.0}) plus a VirtIO-GPU T4 screen, logging UART output,
     * PCI/VirtIO progress and T4 snapshots to {@code OCRISCV_LIBERNT_OUT} (default: temp dir).
     */
    @Test
    public void testLiveLiberNtSvhdBootViaEdk2VirtioPci() throws Exception {
        Assume.assumeTrue("Opt-in: set OCRISCV_LIBERNT_LIVE=1", "1".equals(System.getenv("OCRISCV_LIBERNT_LIVE")));
        Assume.assumeTrue("LiberNT .svhd required at " + REAL_LIBERNT_SVHD, REAL_LIBERNT_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());
        String outEnv = System.getenv("OCRISCV_LIBERNT_OUT");
        File outDir = (outEnv != null && !outEnv.isEmpty()) ? new File(outEnv) : tempDir;
        assertTrue(outDir.isDirectory() || outDir.mkdirs());
        String secEnv = System.getenv("OCRISCV_LIBERNT_SECONDS");
        long budgetSec = (secEnv != null && !secEnv.isEmpty()) ? Long.parseLong(secEnv) : 600L;
        String ramEnv = System.getenv("OCRISCV_LIBERNT_RAM_MIB");
        int ramMiB = (ramEnv != null && !ramEnv.isEmpty()) ? Integer.parseInt(ramEnv) : 512;
        OcRiscVConfig.maxRamMiB = Math.max(OcRiscVConfig.maxRamMiB, ramMiB);
        OcRiscVConfig.uefiBootTimeoutSeconds = 0;

        String hddAddr = "hdd-libernt-" + shortUuid();
        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.mkdirs());
        File tmpSvhd = new File(disksDir, hddAddr + ".svhd");
        File uartLog = new File(outDir, "libernt_uart.log");
        File progressLog = new File(outDir, "libernt_progress.log");
        StringBuilder progress = new StringBuilder();
        RiscVArchitecture arch = null;
        try {
            // Copy LiberNT .svhd into isolated /tmp/ directory (NEVER mutate original!).
            Files.copy(REAL_LIBERNT_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            long capacity;
            try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(tmpSvhd, 512L * 1024L * 1024L, true)) {
                capacity = probe.getSizeBytes();
            }
            TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
            screenT4.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_AUTO);
            screenT4.getBuffer()
                .setResolution(1024, 768);
            Edk2SimEnv env = new Edk2SimEnv("vm-libernt-" + shortUuid(), edk2Magic());
            env.addHostFilesystem(hddAddr, ocHddDir, capacity, "libernt");
            env.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
            env.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);
            arch = env.createArch(ramMiB * 1024 * 1024);
            assertTrue(arch.initialize());
            bootArch(arch);
            assertTrue(arch.isEdk2Mode());
            assertEquals(1, arch.getVirtioBlockCount());
            PciEcamHostBridge pci = arch.getPciHost();
            assertNotNull("EDK II mode must attach the PCIe host bridge", pci);
            VirtioPciBlockDevice vpci = (VirtioPciBlockDevice) pci
                .getDevice(1);
            assertNotNull(vpci);
            BochsDisplayPciDevice bochs = arch.getBochsDisplay();
            assertNotNull("EDK II mode with T4 MODE_AUTO must attach BochsDisplayPciDevice", bochs);
            XhciUsbPciDevice xhci = arch.getXhciUsb();
            assertNotNull("EDK II mode must attach XhciUsbPciDevice at 00:0A.0", xhci);
            progress.append(String.format(Locale.ROOT, "capacity=%d ramMiB=%d%n", capacity, ramMiB));

            long t0 = System.nanoTime();
            long deadline = t0 + budgetSec * 1_000_000_000L;
            long nextDump = t0;
            int dumpIdx = 0;
            StringBuilder uart = new StringBuilder();
            String lastScreenText = "";
            String lastPhase = "";
            boolean osEntered = false;
            int enterKicks = 0;
            boolean interactionOptIn = "1".equals(System.getenv("OCRISCV_LIBERNT_INTERACT"));
            int interactStage = 0;
            long interactNextNanos = 0L;
            int[] beforePixels = null;
            int[] movedPixels = null;
            int movedDiffPixels = 0;
            int clickedDiffPixels = 0;
            int keyedDiffPixels = 0;
            OcRiscVConfig.maxSliceMillis = 20;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnce(arch);
                if (res instanceof ExecutionResult.Error) {
                    progress.append("ERROR: ")
                        .append(((ExecutionResult.Error) res).message)
                        .append('\n');
                    break;
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    progress.append("SHUTDOWN reboot=")
                        .append(((ExecutionResult.Shutdown) res).reboot)
                        .append('\n');
                    break;
                }
                if (!osEntered && arch.isEdk2OsEntered()) {
                    osEntered = true;
                    progress.append(String.format(Locale.ROOT, "[%6d ms] OS entered (high-VA)%n", ms(t0)));
                }
                String screen = arch.getConsoleBridge()
                    .getScreenText();
                if (!screen.equals(lastScreenText)) {
                    appendNewScreenLines(lastScreenText, screen, uart);
                    lastScreenText = screen;
                }
                if (arch.isEdk2PreOsActive() && enterKicks < 3
                    && (screen.contains("Press any key") || screen.contains("Windows Boot Manager")
                        || screen.contains("Choose an operating system"))) {
                    pushUartBytes(arch.getUart(), "\r".getBytes(StandardCharsets.US_ASCII));
                    enterKicks++;
                }
                if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                    arch.getClint()
                        .tick(osEntered ? 50_000L : 250_000L, arch.getCpu()
                            .getCsrs());
                }
                String phase = String.format(
                    Locale.ROOT,
                    "bar4=0x%x cmd=0x%x vstatus=0x%x reqs=%d intxLine=%d undecoded=%d bochs=0x%x/0x%x:%dx%d(sets=%d,os=%s,on=%s,unblk=%s) xhci=0x%x(run=%s,cmds=%d,rst=%d,kbd=%s/%d/%d,tab=%s/%d/%d,irq=%d)",
                    vpci.getBarAddress(VirtioPciBlockDevice.BAR_INDEX),
                    vpci.getCommand(),
                    vpci.getCore()
                        .getDeviceStatus(),
                    vpci.getCore()
                        .getCompletedRequests() / 1000L * 1000L,
                    vpci.getInterruptLine(),
                    pci.getUndecodedMmioAccesses(),
                    bochs.getBarAddress(BochsDisplayPciDevice.BAR_VRAM),
                    bochs.getBarAddress(BochsDisplayPciDevice.BAR_MMIO),
                    bochs.getActiveWidth(),
                    bochs.getActiveHeight(),
                    bochs.getModeSetCount(),
                    bochs.isOsModeSet(),
                    bochs.isDisplayEnabled(),
                    bochs.isUnblanked(),
                    xhci.getBarAddress(XhciUsbPciDevice.BAR_INDEX),
                    xhci.isRunning(),
                    xhci.getCommandsProcessed(),
                    xhci.getPortResets(),
                    xhci.isKeyboardReady(),
                    xhci.getKeyboardControlTransfers(),
                    xhci.getKeyboardCompletedReports(),
                    xhci.isTabletReady(),
                    xhci.getTabletControlTransfers(),
                    xhci.getTabletCompletedReports(),
                    xhci.getIrqRaises());
                if (!phase.equals(lastPhase)) {
                    progress.append(String.format(Locale.ROOT, "[%6d ms] %s%n", ms(t0), phase));
                    lastPhase = phase;
                }
                long nowNanos = System.nanoTime();
                if (interactionOptIn && osEntered) {
                    if (interactStage == 0 && xhci.isKeyboardReady() && xhci.isTabletReady()
                        && uart.toString().contains("Storage expansion offered")) {
                        arch.syncT4DisplayOnServerThread();
                        int nonBlack = countNonBlackPixels(screenT4.getBuffer());
                        if (nonBlack > 120_000) {
                            interactStage = 1;
                            interactNextNanos = nowNanos + 5_000_000_000L;
                            progress.append(String.format(
                                Locale.ROOT,
                                "[%6d ms] INTERACT stage 1: desktop + OOBE + xHCI HID ready (nonBlack=%d), settling 5s%n",
                                ms(t0),
                                nonBlack));
                        }
                    } else if (interactStage == 1 && nowNanos >= interactNextNanos) {
                        arch.syncT4DisplayOnServerThread();
                        beforePixels = snapshotT4Pixels(screenT4.getBuffer());
                        writeT4Png(screenT4.getBuffer(), new File(outDir, "libernt_xhci_before.png"));
                        // Step A: Move cursor to "Not now" radio button (382, 330) & left-click via T4 -> xHCI Tablet
                        screenT4.getInputListener()
                            .onMouseMove(382, 330, 1024, 768, -1, 0);
                        interactStage = 2;
                        interactNextNanos = nowNanos + 2_000_000_000L;
                        progress.append(String.format(
                            Locale.ROOT,
                            "[%6d ms] INTERACT stage 2: moved mouse -> 'Not now' (382, 330)%n",
                            ms(t0)));
                    } else if (interactStage == 2 && nowNanos >= interactNextNanos) {
                        arch.syncT4DisplayOnServerThread();
                        movedPixels = snapshotT4Pixels(screenT4.getBuffer());
                        movedDiffPixels = countDiffPixels(beforePixels, movedPixels);
                        writeT4Png(screenT4.getBuffer(), new File(outDir, "libernt_xhci_moved.png"));
                        screenT4.getInputListener()
                            .onMouseButton(0, true, 382, 330, 1024, 768, 0);
                        interactStage = 3;
                        interactNextNanos = nowNanos + 600_000_000L;
                        progress.append(String.format(
                            Locale.ROOT,
                            "[%6d ms] INTERACT stage 3: movedDiff=%d, LMB down @ (382, 330)%n",
                            ms(t0),
                            movedDiffPixels));
                    } else if (interactStage == 3 && nowNanos >= interactNextNanos) {
                        screenT4.getInputListener()
                            .onMouseButton(0, false, 382, 330, 1024, 768, 0);
                        screenT4.getInputListener()
                            .onMouseScroll(1, 382, 330, 1024, 768, 0);
                        interactStage = 4;
                        interactNextNanos = nowNanos + 3_000_000_000L;
                        progress.append(String.format(
                            Locale.ROOT,
                            "[%6d ms] INTERACT stage 4: LMB up + wheel @ (382, 330)%n",
                            ms(t0)));
                    } else if (interactStage == 4 && nowNanos >= interactNextNanos) {
                        arch.syncT4DisplayOnServerThread();
                        writeT4Png(screenT4.getBuffer(), new File(outDir, "libernt_xhci_notnow.png"));
                        // Step B: Move cursor to Start button (24, 748) & click to open Start Menu!
                        screenT4.getInputListener()
                            .onMouseMove(24, 748, 1024, 768, -1, 0);
                        screenT4.getInputListener()
                            .onMouseButton(0, true, 24, 748, 1024, 768, 0);
                        interactStage = 5;
                        interactNextNanos = nowNanos + 600_000_000L;
                        progress.append(String.format(
                            Locale.ROOT,
                            "[%6d ms] INTERACT stage 5: moved & LMB down @ Start (24, 748)%n",
                            ms(t0)));
                    } else if (interactStage == 5 && nowNanos >= interactNextNanos) {
                        screenT4.getInputListener()
                            .onMouseButton(0, false, 24, 748, 1024, 768, 0);
                        interactStage = 6;
                        interactNextNanos = nowNanos + 4_000_000_000L;
                        progress.append(String.format(
                            Locale.ROOT,
                            "[%6d ms] INTERACT stage 6: LMB up @ Start (24, 748)%n",
                            ms(t0)));
                    } else if (interactStage == 6 && nowNanos >= interactNextNanos) {
                        arch.syncT4DisplayOnServerThread();
                        int[] clickedPixels = snapshotT4Pixels(screenT4.getBuffer());
                        clickedDiffPixels = countDiffPixels(beforePixels, clickedPixels);
                        writeT4Png(screenT4.getBuffer(), new File(outDir, "libernt_xhci_click_proof.png"));
                        // Step C: Send real keyboard input via T4 -> xHCI USB Keyboard ('cmd')!
                        screenT4.getInputListener()
                            .onKeyEvent(46, 46, 'c', true, 0);
                        screenT4.getInputListener()
                            .onKeyEvent(46, 46, 'c', false, 0);
                        screenT4.getInputListener()
                            .onKeyEvent(50, 50, 'm', true, 0);
                        screenT4.getInputListener()
                            .onKeyEvent(50, 50, 'm', false, 0);
                        screenT4.getInputListener()
                            .onKeyEvent(32, 32, 'd', true, 0);
                        screenT4.getInputListener()
                            .onKeyEvent(32, 32, 'd', false, 0);
                        interactStage = 7;
                        interactNextNanos = nowNanos + 4_000_000_000L;
                        progress.append(String.format(
                            Locale.ROOT,
                            "[%6d ms] INTERACT stage 7: clickedDiff=%d, sent keyboard 'cmd'%n",
                            ms(t0),
                            clickedDiffPixels));
                    } else if (interactStage == 7 && nowNanos >= interactNextNanos) {
                        arch.syncT4DisplayOnServerThread();
                        int[] keyedPixels = snapshotT4Pixels(screenT4.getBuffer());
                        keyedDiffPixels = countDiffPixels(beforePixels, keyedPixels);
                        writeT4Png(screenT4.getBuffer(), new File(outDir, "libernt_xhci_after_key.png"));
                        progress.append(String.format(
                            Locale.ROOT,
                            "[%6d ms] INTERACT stage 8 DONE: movedDiff=%d clickedDiff=%d keyedDiff=%d kbdRep=%d tabRep=%d%n",
                            ms(t0),
                            movedDiffPixels,
                            clickedDiffPixels,
                            keyedDiffPixels,
                            xhci.getKeyboardCompletedReports(),
                            xhci.getTabletCompletedReports()));
                        interactStage = 8;
                        break;
                    }
                }
                if (nowNanos >= nextDump) {
                    nextDump = nowNanos + 10_000_000_000L;
                    arch.syncT4DisplayOnServerThread();
                    writeT4Png(
                        screenT4.getBuffer(),
                        new File(outDir, String.format(Locale.ROOT, "libernt_t4_%02d.png", dumpIdx)));
                    writeFile(
                        new File(outDir, String.format(Locale.ROOT, "libernt_screen_%02d.txt", dumpIdx)),
                        screen.getBytes(StandardCharsets.UTF_8));
                    dumpIdx++;
                    writeFile(uartLog, uart.toString().getBytes(StandardCharsets.UTF_8));
                    writeFile(progressLog, progress.toString().getBytes(StandardCharsets.UTF_8));
                }
            }
            arch.syncT4DisplayOnServerThread();
            writeT4Png(screenT4.getBuffer(), new File(outDir, "libernt_t4_final.png"));
            writeFile(
                new File(outDir, "libernt_screen_final.txt"),
                arch.getConsoleBridge()
                    .getScreenText()
                    .getBytes(StandardCharsets.UTF_8));
            NativeExecutionSession ns = arch.getNativeSession();
            progress.append(String.format(
                Locale.ROOT,
                "END [%d ms] pc=0x%x priv=%d satp=0x%x jitSteps=%d jitFallbackSteps=%d reqs=%d osEntered=%s xhciKbdRep=%d xhciTabRep=%d%n",
                ms(t0),
                arch.getCpu()
                    .getPc(),
                arch.getCpu()
                    .getPrivilege(),
                arch.getCpu()
                    .getCsrs()
                    .getSatp(),
                ns != null ? ns.getJitExecSteps() : -1L,
                ns != null ? ns.getJitFallbackSteps() : -1L,
                vpci.getCore()
                    .getCompletedRequests(),
                osEntered,
                xhci.getKeyboardCompletedReports(),
                xhci.getTabletCompletedReports()));
            writeFile(uartLog, uart.toString().getBytes(StandardCharsets.ISO_8859_1));
            writeFile(progressLog, progress.toString().getBytes(StandardCharsets.UTF_8));
            assertEquals(
                "TCG-JIT fallback steps MUST be 0 during LiberNT boot!",
                0L,
                ns != null ? ns.getJitFallbackSteps() : -1L);
            assertEquals("Zero undecoded PCI MMIO accesses expected", 0L, pci.getUndecodedMmioAccesses());
            if (interactionOptIn) {
                assertTrue("xHCI Keyboard must be enumerated and configured by LiberNT", xhci.isKeyboardReady());
                assertTrue("xHCI Tablet must be enumerated and configured by LiberNT", xhci.isTabletReady());
                assertTrue("Expected completed xHCI Tablet reports > 0", xhci.getTabletCompletedReports() > 0L);
                assertTrue("Expected completed xHCI Keyboard reports > 0", xhci.getKeyboardCompletedReports() > 0L);
                assertTrue("Expected framebuffer pixels to change after live click (diff=" + clickedDiffPixels + ")",
                    clickedDiffPixels > 500);
            }
            System.out.println("[LiberNT-Live] " + progress);
        } finally {
            OcRiscVConfig.maxSliceMillis = 50;
            if (arch != null) {
                arch.close();
            }
            if (tmpSvhd.exists() && !tmpSvhd.delete()) {
                tmpSvhd.deleteOnExit();
            }
        }
    }

    private static long ms(long t0) {
        return (System.nanoTime() - t0) / 1_000_000L;
    }

    private static int[] snapshotT4Pixels(ScreenT4Buffer buf) {
        int w = buf.getWidth();
        int h = buf.getHeight();
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                out[y * w + x] = buf.getPixel(x, y);
            }
        }
        return out;
    }

    private static int countDiffPixels(int[] a, int[] b) {
        if (a == null || b == null) {
            return 0;
        }
        int n = Math.min(a.length, b.length);
        int diff = 0;
        for (int i = 0; i < n; i++) {
            if ((a[i] & 0x00FF_FFFF) != (b[i] & 0x00FF_FFFF)) {
                diff++;
            }
        }
        return diff;
    }

    private static void appendNewScreenLines(String prevScreen, String curScreen, StringBuilder out) {
        String[] prev = prevScreen.isEmpty() ? new String[0] : prevScreen.split("\n", -1);
        String[] cur = curScreen.split("\n", -1);
        String lastPrevNonBlank = "";
        for (int i = prev.length - 1; i >= 0; i--) {
            String t = prev[i].trim();
            if (!t.isEmpty()) {
                lastPrevNonBlank = t;
                break;
            }
        }
        int start = 0;
        if (!lastPrevNonBlank.isEmpty()) {
            for (int i = cur.length - 1; i >= 0; i--) {
                if (cur[i].trim().equals(lastPrevNonBlank)) {
                    start = i + 1;
                    break;
                }
            }
        }
        for (int i = start; i < cur.length; i++) {
            String t = cur[i].trim();
            if (!t.isEmpty()) {
                out.append(t).append('\n');
            }
        }
    }

    private static void writeT4Png(ScreenT4Buffer buf, File out) throws IOException {
        int w = buf.getWidth();
        int h = buf.getHeight();
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                img.setRGB(x, y, buf.getPixel(x, y) & 0x00FF_FFFF);
            }
        }
        ImageIO.write(img, "png", out);
    }

    private static byte[] buildElToritoIsoTestAppPe() {
        return buildBannerShutdownAppPe("EDK2-ELTORITO-ISO-OK\r\n");
    }

    /**
     * Builds a real RV64 PE32+ UEFI application for TianoCore EDK II that prints {@code banner} via
     * {@code ConOut->OutputString} and then calls {@code RuntimeServices->ResetSystem(EfiResetShutdown)}
     * (triggering {@code ResetSystemRuntimeDxe} -&gt; {@code SBI SRST} shutdown).
     */
    private static byte[] buildBannerShutdownAppPe(String banner) {
        byte[] data = new byte[4096];
        writeUtf16(data, 0x000, banner);

        RvAsm a = new RvAsm();
        a.mv(8, 10); // s0 = ImageHandle
        a.mv(9, 11); // s1 = SystemTable
        a.ld(19, 9, 0x58); // s3 = SystemTable->RuntimeServices
        a.ld(20, 9, 0x40); // s4 = SystemTable->ConOut

        emitLoadDataBase(a, 21); // s5 = .data base (RVA 0x2000)

        // ConOut->OutputString(ConOut, banner)
        a.mv(10, 20);
        a.addi(11, 21, 0x000);
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);

        // RuntimeServices->ResetSystem(EFI_RESET_SHUTDOWN=2, 0, 0, NULL)
        a.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 0, 0);
        a.ld(5, 19, 0x68);
        a.jalr(1, 5, 0);

        a.emit(0x0000_006F); // j .
        return buildCompliantPe32Plus(a.toBytes(), data);
    }

    /**
     * Builds a real RV64 PE32+ UEFI application for TianoCore EDK II that:
     * <ol>
     * <li>Locates {@code EFI_GRAPHICS_OUTPUT_PROTOCOL}; if absent (e.g. {@code MODE_TEXT}), prints
     * {@code "EDK2-NO-GOP\r\n"} and shuts down cleanly.</li>
     * <li>Calls {@code GOP->Blt(EfiBltVideoFill)} to paint a 128x96 {@code 0xFF4020} rectangle.</li>
     * <li>Prints {@code "EDK2-GOP-BLT-OK\r\n"} and waits for a keystroke via {@code ConIn->ReadKeyStroke}.</li>
     * <li>Calls {@code BS->GetMemoryMap} + {@code BS->ExitBootServices}.</li>
     * <li>Writes {@code "EDK2-POST-EBS-OK\r\n"} directly to NS16550A UART ({@code 0x1000_0000}), waits
     * for {@code 'q'} on UART RX, and calls SBI SRST shutdown ({@code EID=0x53525354, FID=0}).</li>
     * </ol>
     */
    private static byte[] buildGopExitBootServicesAppPe() {
        // .data layout (RVA 0x2000, size 20480 bytes):
        // +0x000: UTF-16LE "EDK2-GOP-BLT-OK\r\n"
        // +0x040: UTF-16LE "EDK2-NO-GOP\r\n"
        // +0x080: GUID_EFI_GOP (16 bytes)
        // +0x090: EFI_GRAPHICS_OUTPUT_BLT_PIXEL { Blue=0x20, Green=0x40, Red=0xFF, Reserved=0x00 }
        // +0x0A0: scratch: gopPtr(+0), inputKey(+8), mapSize(+16), mapKey(+24), descSize(+32), descVer(+40)
        // +0x0E0: ASCII "EDK2-POST-EBS-OK\r\n\0"
        // +0x1000..0x4FFF: 16 KiB memory map buffer
        byte[] data = new byte[20480];
        writeUtf16(data, 0x000, "EDK2-GOP-BLT-OK\r\n");
        writeUtf16(data, 0x040, "EDK2-NO-GOP\r\n");
        System.arraycopy(GUID_EFI_GOP, 0, data, 0x080, 16);
        data[0x090] = 0x20; // Blue
        data[0x091] = 0x40; // Green
        data[0x092] = (byte) 0xFF; // Red
        data[0x093] = 0x00; // Reserved
        byte[] postEbsAscii = "EDK2-POST-EBS-OK\r\n".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(postEbsAscii, 0, data, 0x0E0, postEbsAscii.length);

        RvAsm a = new RvAsm();
        // s0=x8 ImageHandle, s1=x9 SystemTable, s2=x18 BS, s3=x19 RS, s4=x20 ConOut, s5=x21 .data, s6=x22 ConIn, s7=x23 GOP
        a.mv(8, 10);
        a.mv(9, 11);
        a.ld(18, 9, 0x60); // BS
        a.ld(19, 9, 0x58); // RS
        a.ld(20, 9, 0x40); // ConOut
        a.ld(22, 9, 0x30); // ConIn
        emitLoadDataBase(a, 21);

        // 1. BS->LocateProtocol(&GUID_EFI_GOP, NULL, &gopPtr)
        a.addi(10, 21, 0x080);
        a.addi(11, 0, 0);
        a.addi(12, 21, 0x0A0);
        a.ld(5, 18, 0x140); // LocateProtocol
        a.jalr(1, 5, 0);

        // If a0 != 0 -> branch to noGop
        int brNoGop = a.size();
        a.emit(0); // placeholder bne a0, x0, noGop

        // 2. GOP->Blt(gop, &bltPixel, EfiBltVideoFill=0, 0, 0, 16, 16, 128, 96, 0)
        // Note: RISC-V64 ABI passes args 0..7 in a0..a7, args 8..9 on stack [sp+0], [sp+8]!
        a.ld(23, 21, 0x0A0); // s7 = gop
        a.addi(2, 2, -32); // allocate 32 bytes on stack (16-byte aligned)
        a.addi(6, 0, 96);
        a.sd(6, 2, 0); // arg8: Height = 96
        a.sd(0, 2, 8); // arg9: Delta = 0
        a.mv(10, 23); // a0 = gop
        a.addi(11, 21, 0x090); // a1 = &bltPixel
        a.addi(12, 0, 0); // a2 = EfiBltVideoFill
        a.addi(13, 0, 0); // a3 = SrcX
        a.addi(14, 0, 0); // a4 = SrcY
        a.addi(15, 0, 16); // a5 = DstX
        a.addi(16, 0, 16); // a6 = DstY
        a.addi(17, 0, 128); // a7 = Width
        a.ld(5, 23, 0x10); // gop->Blt (offset 0x10: QueryMode=0, SetMode=8, Blt=16)
        a.jalr(1, 5, 0);
        a.addi(2, 2, 32);

        // 3. ConOut->OutputString(ConOut, L"EDK2-GOP-BLT-OK\r\n")
        a.mv(10, 20);
        a.addi(11, 21, 0x000);
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);

        // 4. Poll ConIn->ReadKeyStroke(ConIn, &inputKey) until EFI_SUCCESS (a0 == 0)
        int keyLoop = a.size();
        a.mv(10, 22);
        a.addi(11, 21, 0x0A8);
        a.ld(5, 22, 0x08); // ConIn->ReadKeyStroke
        a.jalr(1, 5, 0);
        a.bne(10, 0, keyLoop - a.size());

        // 5. BS->GetMemoryMap(&mapSize, mapBuf, &mapKey, &descSize, &descVer) + BS->ExitBootServices
        //    mapBuf = s5 + 0x1000, mapSize = 16384
        int ebsLoop = a.size();
        a.lui(6, 0x4000); // t1 = 16384
        a.sd(6, 21, 0x0B0); // mapSize = 16384
        a.addi(10, 21, 0x0B0);
        a.lui(11, 0x1000);
        a.add(11, 21, 11); // a1 = s5 + 0x1000
        a.addi(12, 21, 0x0B8); // &mapKey
        a.addi(13, 21, 0x0C0); // &descSize
        a.addi(14, 21, 0x0C8); // &descVer
        a.ld(5, 18, 0x38); // BS->GetMemoryMap
        a.jalr(1, 5, 0);

        a.mv(10, 8); // ImageHandle
        a.ld(11, 21, 0x0B8); // mapKey
        a.ld(5, 18, 0xE8); // BS->ExitBootServices
        a.jalr(1, 5, 0);
        a.bne(10, 0, ebsLoop - a.size());

        // 6. Post-ExitBootServices: write "EDK2-POST-EBS-OK\r\n" directly to UART 0x1000_0000
        a.lui(24, 0x1000_0000); // s8 = 0x1000_0000 (UART)
        a.addi(25, 21, 0x0E0); // s9 = ASCII ptr
        int txLoop = a.size();
        a.lbu(6, 25, 0); // t1 = *ptr
        int brTxDone = a.size();
        a.emit(0); // beq t1, x0, txDone
        a.sb(6, 24, 0); // UART THR = t1
        a.addi(25, 25, 1);
        a.jal(0, txLoop - a.size());

        int txDone = a.size();
        a.patchBeq(brTxDone, 6, 0, txDone - brTxDone);

        // Wait for any byte on UART RX (LSR bit 0 at 0x1000_0005)
        int rxWait = a.size();
        a.lbu(6, 24, 5);
        a.andi(6, 6, 1);
        a.beq(6, 0, rxWait - a.size());
        a.lbu(6, 24, 0);

        // 7. Call SBI SRST SHUTDOWN (EID=0x53525354, FID=0, a0=0, a1=0)
        a.lui(17, 0x53525000);
        a.addi(17, 17, 0x354); // a7 = 0x53525354 ("SRST")
        a.addi(16, 0, 0); // a6 = 0
        a.addi(10, 0, 0); // a0 = SHUTDOWN
        a.addi(11, 0, 0); // a1 = NO_REASON
        a.emit(0x0000_0073); // ecall
        a.emit(0x0000_006F); // j .

        // noGop:
        int noGop = a.size();
        a.patchBne(brNoGop, 10, 0, noGop - brNoGop);
        a.mv(10, 20);
        a.addi(11, 21, 0x040); // L"EDK2-NO-GOP\r\n"
        a.ld(5, 20, 0x08);
        a.jalr(1, 5, 0);
        a.addi(10, 0, UefiConstants.EFI_RESET_SHUTDOWN);
        a.addi(11, 0, 0);
        a.addi(12, 0, 0);
        a.addi(13, 0, 0);
        a.ld(5, 19, 0x68);
        a.jalr(1, 5, 0);
        a.emit(0x0000_006F);

        return buildCompliantPe32Plus(a.toBytes(), data);
    }

    private static void emitLoadDataBase(RvAsm a, int rd) {
        int auipcPos = a.size();
        int dataRel = 0x1000 - auipcPos; // .data RVA (0x2000) - (.text RVA 0x1000 + auipcPos)
        int hi = (dataRel + 0x800) & ~0xFFF;
        int lo = dataRel - hi;
        a.auipc(rd, hi);
        a.addi(rd, rd, lo);
    }

    private static byte[] buildCompliantPe32Plus(byte[] textBytes, byte[] dataBytes) {
        int headersSize = 0x1000;
        int textRva = 0x1000;
        int textRawSize = alignUp(Math.max(16, textBytes.length), 0x1000);
        int dataRva = textRva + textRawSize;
        int dataRawSize = alignUp(Math.max(16, dataBytes.length), 0x1000);
        int relocRva = dataRva + dataRawSize;
        // Minimal valid empty base relocation block (VirtualAddress=0x1000, SizeOfBlock=8, 0 entries)
        byte[] relocBuf = new byte[8];
        putU32LE(relocBuf, 0, textRva);
        putU32LE(relocBuf, 4, 8);
        int relocRawSize = 0x1000;
        int totalSize = headersSize + textRawSize + dataRawSize + relocRawSize;

        byte[] pe = new byte[totalSize];
        pe[0] = 'M';
        pe[1] = 'Z';
        int peOff = 0x40;
        putU32LE(pe, 0x3C, peOff);

        pe[peOff] = 'P';
        pe[peOff + 1] = 'E';
        putU16LE(pe, peOff + 4, Pe32PlusLoader.IMAGE_FILE_MACHINE_RISCV64);
        putU16LE(pe, peOff + 6, 3); // .text, .data, .reloc
        int optSize = 112 + 16 * 8;
        putU16LE(pe, peOff + 20, optSize);
        putU16LE(pe, peOff + 22, 0x022E); // EXECUTABLE | LINE_NUMS | LOCAL_SYMS | LARGE_ADDR | DEBUG_STRIPPED

        int opt = peOff + 24;
        putU16LE(pe, opt + 0, Pe32PlusLoader.PE32_PLUS_MAGIC);
        putU32LE(pe, opt + 4, textRawSize); // SizeOfCode
        putU32LE(pe, opt + 8, dataRawSize + relocRawSize); // SizeOfInitializedData
        putU32LE(pe, opt + 16, textRva); // AddressOfEntryPoint
        putU32LE(pe, opt + 20, textRva); // BaseOfCode
        putU64LE(pe, opt + 24, 0L); // ImageBase
        putU32LE(pe, opt + 32, 0x1000); // SectionAlignment
        putU32LE(pe, opt + 36, 0x200); // FileAlignment
        putU32LE(pe, opt + 56, totalSize); // SizeOfImage
        putU32LE(pe, opt + 60, headersSize); // SizeOfHeaders
        putU16LE(pe, opt + 68, Pe32PlusLoader.SUBSYSTEM_EFI_APPLICATION);
        putU32LE(pe, opt + 108, 16); // NumberOfRvaAndSizes
        // DataDirectory[5] = Base Relocation Table
        putU32LE(pe, opt + 112 + 5 * 8, relocRva);
        putU32LE(pe, opt + 112 + 5 * 8 + 4, relocBuf.length);

        int sec = opt + optSize;
        writeSectionHeader(pe, sec, ".text", textBytes.length, textRva, textRawSize, textRva, 0x6000_0020);
        writeSectionHeader(pe, sec + 40, ".data", dataBytes.length, dataRva, dataRawSize, dataRva, 0xC000_0040);
        writeSectionHeader(pe, sec + 80, ".reloc", relocBuf.length, relocRva, relocRawSize, relocRva, 0x4200_0040);

        System.arraycopy(textBytes, 0, pe, textRva, textBytes.length);
        System.arraycopy(dataBytes, 0, pe, dataRva, dataBytes.length);
        System.arraycopy(relocBuf, 0, pe, relocRva, relocBuf.length);
        return pe;
    }

    private static void writeSectionHeader(byte[] pe, int off, String name, int vSize, int vAddr, int rawSize,
        int rawPtr, int characteristics) {
        byte[] nb = name.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(nb, 0, pe, off, Math.min(8, nb.length));
        putU32LE(pe, off + 8, vSize);
        putU32LE(pe, off + 12, vAddr);
        putU32LE(pe, off + 16, rawSize);
        putU32LE(pe, off + 20, rawPtr);
        putU32LE(pe, off + 36, characteristics);
    }

    /**
     * Builds a spec-compliant FAT12 ESP image with valid BPB, {@code .} and {@code ..} entries, and
     * exact VFAT LFN 8.3 short-name checksum required by genuine TianoCore EDK II {@code FatDxe}.
     */
    private static byte[] buildCompliantFat12Esp(String efiFileName, byte[] efiData) {
        int bps = 512;
        int fileClusters = Math.max(1, (efiData.length + bps - 1) / bps);
        int totalSectors = Math.max(288, alignUp(32 + fileClusters + 16, 4));
        int spf = 2; // 2 sectors per FAT (1024 B = up to 682 FAT12 entries)
        int rootEnts = 64;
        int rootSectors = (rootEnts * 32) / bps; // 4
        int fatOff = 1 * bps;
        int rootOff = (1 + 2 * spf) * bps;
        int dataOff = rootOff + rootSectors * bps;
        byte[] img = new byte[totalSectors * bps];

        // BPB (MSDOS5.0 FAT12)
        img[0] = (byte) 0xEB;
        img[1] = 0x3C;
        img[2] = (byte) 0x90;
        writeAscii(img, 3, "MSDOS5.0");
        putU16LE(img, 11, bps);
        img[13] = 1; // sectors per cluster
        putU16LE(img, 14, 1); // reserved sectors
        img[16] = 2; // 2 FATs
        putU16LE(img, 17, rootEnts);
        putU16LE(img, 19, totalSectors);
        img[21] = (byte) 0xF8;
        putU16LE(img, 22, spf);
        putU16LE(img, 24, 32); // sectors per track
        putU16LE(img, 26, 2); // heads
        img[36] = (byte) 0x80; // drive num
        img[38] = 0x29; // extended boot sig
        putU32LE(img, 39, 0x1234_5678); // volume serial
        writeAscii(img, 43, "EDK2_ESP   ");
        writeAscii(img, 54, "FAT12   ");
        img[510] = 0x55;
        img[511] = (byte) 0xAA;

        // FAT12 chains
        setFat12(img, fatOff, 0, 0xFF8);
        setFat12(img, fatOff, 1, 0xFFF);
        setFat12(img, fatOff, 2, 0xFFF); // /EFI
        setFat12(img, fatOff, 3, 0xFFF); // /EFI/BOOT
        for (int i = 0; i < fileClusters; i++) {
            int cur = 4 + i;
            int next = (i + 1 < fileClusters) ? (cur + 1) : 0xFFF;
            setFat12(img, fatOff, cur, next);
        }
        System.arraycopy(img, fatOff, img, fatOff + spf * bps, spf * bps);

        // Root dir -> "EFI" (cluster 2)
        writeShortDirEntry(img, rootOff, "EFI        ", 0x10, 2, 0);

        // /EFI dir (cluster 2) -> ".", "..", "BOOT" (cluster 3)
        int efiDirOff = dataOff + (2 - 2) * bps;
        writeShortDirEntry(img, efiDirOff, ".          ", 0x10, 2, 0);
        writeShortDirEntry(img, efiDirOff + 32, "..         ", 0x10, 0, 0);
        writeShortDirEntry(img, efiDirOff + 64, "BOOT       ", 0x10, 3, 0);

        // /EFI/BOOT dir (cluster 3) -> ".", "..", VFAT LFN + SFN with EXACT checksum!
        int bootDirOff = dataOff + (3 - 2) * bps;
        writeShortDirEntry(img, bootDirOff, ".          ", 0x10, 3, 0);
        writeShortDirEntry(img, bootDirOff + 32, "..         ", 0x10, 2, 0);
        String sfn = "BOOTRI~1EFI";
        int checksum = fatLfnChecksum(sfn);
        int sfnOff = writeLfnEntries(img, bootDirOff + 64, efiFileName, checksum);
        writeShortDirEntry(img, sfnOff, sfn, 0x20, 4, efiData.length);

        // File payload at cluster 4
        int fileOff = dataOff + (4 - 2) * bps;
        System.arraycopy(efiData, 0, img, fileOff, efiData.length);
        return img;
    }

    /**
     * Builds a spec-compliant ISO 9660 + El Torito (Platform {@code 0xEF} with valid 16-bit
     * Validation Entry checksum) bootable CD-ROM image recognized by genuine TianoCore EDK II
     * {@code PartitionDxe}.
     */
    private static byte[] buildCompliantElToritoIso(byte[] fat12Esp) throws IOException {
        int espLba2048 = 24;
        int espSectors2048 = (fat12Esp.length + ISO_SECTOR - 1) / ISO_SECTOR;
        int totalSectors2048 = espLba2048 + espSectors2048 + 8;
        byte[] iso = new byte[totalSectors2048 * ISO_SECTOR];

        // ISO 9660 Primary Volume Descriptor at Sector 16
        int pvd = 16 * ISO_SECTOR;
        iso[pvd] = 1;
        writeAscii(iso, pvd + 1, "CD001");
        iso[pvd + 6] = 1;
        writeAscii(iso, pvd + 40, "EDK2_ELTORITO_ISO               ");
        putU32LE(iso, pvd + 80, totalSectors2048);
        putU32BE(iso, pvd + 84, totalSectors2048);
        putU16LE(iso, pvd + 120, 1);
        putU16BE(iso, pvd + 122, 1);
        putU16LE(iso, pvd + 124, 1);
        putU16BE(iso, pvd + 126, 1);
        putU16LE(iso, pvd + 128, ISO_SECTOR);
        putU16BE(iso, pvd + 130, ISO_SECTOR);
        // Root Directory Record at +156 (sector 20)
        iso[pvd + 156] = 34;
        putU32LE(iso, pvd + 156 + 2, 20);
        putU32BE(iso, pvd + 156 + 6, 20);
        putU32LE(iso, pvd + 156 + 10, ISO_SECTOR);
        putU32BE(iso, pvd + 156 + 14, ISO_SECTOR);
        iso[pvd + 156 + 25] = 0x02;
        putU16LE(iso, pvd + 156 + 28, 1);
        putU16BE(iso, pvd + 156 + 30, 1);
        iso[pvd + 156 + 32] = 1;

        // El Torito Boot Record Volume Descriptor at Sector 17 (Catalog at LBA 21)
        int brvd = 17 * ISO_SECTOR;
        iso[brvd] = 0;
        writeAscii(iso, brvd + 1, "CD001");
        iso[brvd + 6] = 1;
        writeAscii(iso, brvd + 7, "EL TORITO SPECIFICATION");
        putU32LE(iso, brvd + 71, 21);

        // Volume Descriptor Set Terminator at Sector 18
        int term = 18 * ISO_SECTOR;
        iso[term] = (byte) 0xFF;
        writeAscii(iso, term + 1, "CD001");
        iso[term + 6] = 1;

        // Minimal ISO 9660 root directory at Sector 20 ("." and "..")
        int rdir = 20 * ISO_SECTOR;
        iso[rdir] = 34;
        putU32LE(iso, rdir + 2, 20);
        putU32BE(iso, rdir + 6, 20);
        putU32LE(iso, rdir + 10, ISO_SECTOR);
        putU32BE(iso, rdir + 14, ISO_SECTOR);
        iso[rdir + 25] = 0x02;
        putU16LE(iso, rdir + 28, 1);
        putU16BE(iso, rdir + 30, 1);
        iso[rdir + 32] = 1;
        iso[rdir + 33] = 0;

        iso[rdir + 34] = 34;
        putU32LE(iso, rdir + 34 + 2, 20);
        putU32BE(iso, rdir + 34 + 6, 20);
        putU32LE(iso, rdir + 34 + 10, ISO_SECTOR);
        putU32BE(iso, rdir + 34 + 14, ISO_SECTOR);
        iso[rdir + 34 + 25] = 0x02;
        putU16LE(iso, rdir + 34 + 28, 1);
        putU16BE(iso, rdir + 34 + 30, 1);
        iso[rdir + 34 + 32] = 1;
        iso[rdir + 34 + 33] = 1;

        // El Torito Boot Catalog at Sector 21
        int cat = 21 * ISO_SECTOR;
        iso[cat] = 0x01; // Header ID = 1 (Validation Entry)
        iso[cat + 1] = (byte) 0xEF; // Platform ID = 0xEF (EFI)
        iso[cat + 30] = 0x55;
        iso[cat + 31] = (byte) 0xAA;
        // Compute exact 16-bit Validation Entry checksum so sum(u16[0..15]) == 0 (mod 65536)!
        int sum = 0;
        for (int i = 0; i < 32; i += 2) {
            if (i == 28) {
                continue;
            }
            sum += (iso[cat + i] & 0xFF) | ((iso[cat + i + 1] & 0xFF) << 8);
        }
        int csum = (-sum) & 0xFFFF;
        putU16LE(iso, cat + 28, csum);

        // Initial/Default Entry at +32 (Bootable, No Emulation, EFI System Partition)
        iso[cat + 32] = (byte) 0x88; // Bootable
        iso[cat + 32 + 1] = 0x00; // No emulation
        putU16LE(iso, cat + 32 + 6, fat12Esp.length / 512); // Sector Count (in 512B virtual sectors)
        putU32LE(iso, cat + 32 + 8, espLba2048); // Load RBA (2048B CD sector)

        // Copy FAT12 ESP at Sector 24
        System.arraycopy(fat12Esp, 0, iso, espLba2048 * ISO_SECTOR, fat12Esp.length);

        // Verify our own scanner also recognizes it cleanly.
        ElToritoGptScanner.ScanResult scan = ElToritoGptScanner.scan(
            new com.ocriscv.platform.VirtioBlockDevice.MemoryBlockBackend(iso, true));
        assertNotNull("El Torito ESP must be valid", scan.elToritoEsp);
        return iso;
    }

    /**
     * Writes a 4 GiB 8-entry LiberNT-style GPT image into {@code disk} with a real FAT32 EFI System
     * Partition at {@code /dev/vda3} ({@code 16384..147455}, 64 MiB) containing
     * {@code /EFI/BOOT/BOOTRISCV64.EFI}.
     */
    private static void writeLiberNt8Entry4GiBImageWithFat32Esp(SparseDiskBlockBackend disk, long imageSizeBytes,
        byte[] efiData) throws IOException {
        final int bps = 512;
        final long imgLastLba = imageSizeBytes / bps - 1L; // 8,388,607
        final int numEntries = 8;
        final int entrySize = 128;
        final long entrySectors = 2L;
        final long backupTblLba = imgLastLba - entrySectors; // 8,388,605
        final long lastUsableLba = backupTblLba - 1L; // 8,388,604

        byte[] linuxType = new byte[] { (byte) 0xAF, 0x3D, (byte) 0xC6, 0x0F, (byte) 0x83, (byte) 0x84, 0x72, 0x47,
            (byte) 0x8E, 0x79, 0x3D, 0x69, (byte) 0xD8, 0x47, 0x7D, (byte) 0xE4 };
        long[][] ranges = new long[][] { { 2048L, 4095L }, { 4096L, 12287L }, { 16384L, 147455L },
            { 147456L, 8388607L } };
        byte[][] types = new byte[][] { linuxType, linuxType, ElToritoGptScanner.GPT_ESP_TYPE_GUID, linuxType };

        byte[] entries = new byte[numEntries * entrySize];
        for (int i = 0; i < ranges.length; i++) {
            int off = i * entrySize;
            System.arraycopy(types[i], 0, entries, off, 16);
            entries[off + 16] = (byte) (0x30 + i);
            entries[off + 31] = (byte) (0x90 + i);
            putU64LE(entries, off + 32, ranges[i][0]);
            putU64LE(entries, off + 40, ranges[i][1]);
        }
        CRC32 arrCrcObj = new CRC32();
        arrCrcObj.update(entries);
        int arrCrc = (int) arrCrcObj.getValue();

        byte[] diskGuid = new byte[] { 0x51, 0x52, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x5B, 0x5C, 0x5D,
            0x5E, 0x5F, 0x60 };
        byte[] primaryHdr = buildTestGptHeader(1L, imgLastLba, 34L, lastUsableLba, diskGuid, 2L, numEntries, entrySize,
            arrCrc);
        byte[] backupHdr = buildTestGptHeader(imgLastLba, 1L, 34L, lastUsableLba, diskGuid, backupTblLba, numEntries,
            entrySize, arrCrc);

        disk.write(bps, primaryHdr, 0, bps);
        disk.write(2L * bps, entries, 0, entries.length);
        disk.write(backupTblLba * bps, entries, 0, entries.length);
        disk.write(imgLastLba * bps, backupHdr, 0, bps);

        // Populate a spec-compliant 64 MiB FAT32 filesystem at /dev/vda3 (LBA 16384..147455).
        long espBase = 16384L * bps;
        int totalSectors = 131072; // 64 MiB
        int reserved = 32;
        int fatSz32 = 1024;
        int dataStartSector = reserved + 2 * fatSz32; // 2080 -> 128,992 clusters (> 65,525 => FAT32!)

        byte[] bpb = new byte[bps];
        bpb[0] = (byte) 0xEB;
        bpb[1] = 0x58;
        bpb[2] = (byte) 0x90;
        writeAscii(bpb, 3, "MSDOS5.0");
        putU16LE(bpb, 11, bps);
        bpb[13] = 1; // 1 sector/cluster
        putU16LE(bpb, 14, reserved);
        bpb[16] = 2; // 2 FATs
        bpb[21] = (byte) 0xF8;
        putU16LE(bpb, 24, 63);
        putU16LE(bpb, 26, 255);
        putU32LE(bpb, 28, 16384);
        putU32LE(bpb, 32, totalSectors);
        putU32LE(bpb, 36, fatSz32);
        putU32LE(bpb, 44, 2); // RootCluster = 2
        putU16LE(bpb, 48, 1); // FSInfo = sector 1
        putU16LE(bpb, 50, 6); // BackupBootSector = sector 6
        bpb[64] = (byte) 0x80;
        bpb[66] = 0x29;
        putU32LE(bpb, 67, 0x2026_1212);
        writeAscii(bpb, 71, "LIBERNT_ESP");
        writeAscii(bpb, 82, "FAT32   ");
        bpb[510] = 0x55;
        bpb[511] = (byte) 0xAA;
        disk.write(espBase, bpb, 0, bps);
        disk.write(espBase + 6L * bps, bpb, 0, bps);

        byte[] fsInfo = new byte[bps];
        putU32LE(fsInfo, 0, 0x4161_5252);
        putU32LE(fsInfo, 484, 0x6141_7272);
        putU32LE(fsInfo, 488, 0xFFFF_FFFF);
        putU32LE(fsInfo, 492, 0xFFFF_FFFF);
        fsInfo[510] = 0x55;
        fsInfo[511] = (byte) 0xAA;
        disk.write(espBase + bps, fsInfo, 0, bps);

        int fileClusters = (efiData.length + bps - 1) / bps;
        int fatBytes = alignUp((5 + fileClusters + 2) * 4, bps);
        byte[] fatHead = new byte[fatBytes];
        putU32LE(fatHead, 0, 0x0FFF_FFF8);
        putU32LE(fatHead, 4, 0x0FFF_FFFF);
        putU32LE(fatHead, 8, 0x0FFF_FFFF); // cluster 2: /
        putU32LE(fatHead, 12, 0x0FFF_FFFF); // cluster 3: /EFI
        putU32LE(fatHead, 16, 0x0FFF_FFFF); // cluster 4: /EFI/BOOT
        for (int i = 0; i < fileClusters; i++) {
            int cur = 5 + i;
            int next = (i + 1 < fileClusters) ? (cur + 1) : 0x0FFF_FFFF;
            putU32LE(fatHead, cur * 4, next);
        }
        disk.write(espBase + (long) reserved * bps, fatHead, 0, fatHead.length);
        disk.write(espBase + (long) (reserved + fatSz32) * bps, fatHead, 0, fatHead.length);

        // Cluster 2: Root dir -> EFI (cluster 3)
        byte[] rootDir = new byte[bps];
        writeShortDirEntry(rootDir, 0, "EFI        ", 0x10, 3, 0);
        disk.write(espBase + (long) dataStartSector * bps, rootDir, 0, bps);

        // Cluster 3: /EFI -> ., .., BOOT (cluster 4)
        byte[] efiDir = new byte[bps];
        writeShortDirEntry(efiDir, 0, ".          ", 0x10, 3, 0);
        writeShortDirEntry(efiDir, 32, "..         ", 0x10, 0, 0);
        writeShortDirEntry(efiDir, 64, "BOOT       ", 0x10, 4, 0);
        disk.write(espBase + (long) (dataStartSector + 1) * bps, efiDir, 0, bps);

        // Cluster 4: /EFI/BOOT -> ., .., BOOTRISCV64.EFI (cluster 5)
        byte[] bootDir = new byte[bps];
        writeShortDirEntry(bootDir, 0, ".          ", 0x10, 4, 0);
        writeShortDirEntry(bootDir, 32, "..         ", 0x10, 3, 0);
        String sfn = "BOOTRI~1EFI";
        int sfnOff = writeLfnEntries(bootDir, 64, "BOOTRISCV64.EFI", fatLfnChecksum(sfn));
        writeShortDirEntry(bootDir, sfnOff, sfn, 0x20, 5, efiData.length);
        disk.write(espBase + (long) (dataStartSector + 2) * bps, bootDir, 0, bps);

        // Cluster 5..: BOOTRISCV64.EFI payload
        byte[] paddedEfi = new byte[fileClusters * bps];
        System.arraycopy(efiData, 0, paddedEfi, 0, efiData.length);
        disk.write(espBase + (long) (dataStartSector + 3) * bps, paddedEfi, 0, paddedEfi.length);
    }

    private static byte[] buildTestGptHeader(long myLba, long altLba, long firstUsable, long lastUsable,
        byte[] diskGuid, long partEntryLba, int numEntries, int entrySize, int entryCrc) {
        byte[] hdr = new byte[512];
        writeAscii(hdr, 0, "EFI PART");
        putU32LE(hdr, 8, 0x0001_0000);
        putU32LE(hdr, 12, 92);
        putU64LE(hdr, 24, myLba);
        putU64LE(hdr, 32, altLba);
        putU64LE(hdr, 40, firstUsable);
        putU64LE(hdr, 48, lastUsable);
        System.arraycopy(diskGuid, 0, hdr, 56, 16);
        putU64LE(hdr, 72, partEntryLba);
        putU32LE(hdr, 80, numEntries);
        putU32LE(hdr, 84, entrySize);
        putU32LE(hdr, 88, entryCrc);
        CRC32 crc = new CRC32();
        crc.update(hdr, 0, 92);
        putU32LE(hdr, 16, (int) crc.getValue());
        return hdr;
    }

    private static ItemStack createMockOcHddStack(Item item, String uuid) {
        ItemStack stack = new ItemStack(item);
        NBTTagCompound root = new NBTTagCompound();
        NBTTagCompound data = new NBTTagCompound();
        NBTTagCompound node = new NBTTagCompound();
        node.setString("address", uuid);
        data.setTag("node", node);
        root.setTag("oc:data", data);
        stack.setTagCompound(root);
        return stack;
    }

    // -------------------------------------------------------------------------
    // Helpers & Minimal OC Harness
    // -------------------------------------------------------------------------

    private static byte[] edk2Magic() {
        return RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
    }

    private static String shortUuid() {
        return UUID.randomUUID()
            .toString()
            .substring(0, 8);
    }

    private static void bootArch(RiscVArchitecture arch) {
        for (int i = 0; i < 16 && !arch.isInitialized(); i++) {
            ExecutionResult res = stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot failed: " + ((ExecutionResult.Error) res).message);
            }
            if (res instanceof ExecutionResult.Shutdown) {
                throw new AssertionError("Unexpected shutdown during boot");
            }
        }
        assertTrue("Architecture must be initialized after boot handshake", arch.isInitialized());
    }

    private static void bootArchAllowShutdown(RiscVArchitecture arch) {
        for (int i = 0; i < 16 && !arch.isInitialized(); i++) {
            ExecutionResult res = stepOnce(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("Boot failed: " + ((ExecutionResult.Error) res).message);
            }
            if (res instanceof ExecutionResult.Shutdown) {
                break;
            }
        }
        assertTrue("Architecture must be initialized after boot handshake", arch.isInitialized());
    }

    private static ExecutionResult stepOnce(RiscVArchitecture arch) {
        ExecutionResult res = arch.runThreaded(false);
        int guard = 0;
        while (res instanceof ExecutionResult.SynchronizedCall && guard++ < 8) {
            arch.runSynchronized();
            res = arch.runThreaded(true);
        }
        return res;
    }

    private static void assertNoErrorOrShutdown(String phase, ExecutionResult res, StringBuilder log,
        RiscVArchitecture arch) {
        if (res instanceof ExecutionResult.Error) {
            throw new AssertionError(
                phase + " errored: "
                    + ((ExecutionResult.Error) res).message
                    + "\nScreen:\n"
                    + arch.getConsoleBridge().getScreenText()
                    + "\nLog:\n"
                    + tail(log, 1500));
        }
        if (res instanceof ExecutionResult.Shutdown) {
            throw new AssertionError(
                phase + " unexpectedly shut down (reboot="
                    + ((ExecutionResult.Shutdown) res).reboot
                    + ")\nScreen:\n"
                    + arch.getConsoleBridge().getScreenText()
                    + "\nLog:\n"
                    + tail(log, 1500));
        }
    }

    private static void appendConsoleAndScreen(RiscVArchitecture arch, StringBuilder log) {
        Uart16550Device uart = arch.getUart();
        if (uart != null && uart.hasTxData()) {
            byte[] tx = uart.drainTxBytes();
            if (tx.length > 0) {
                log.append(new String(tx, StandardCharsets.ISO_8859_1));
                arch.getConsoleBridge().feedOutput(tx, uart);
            }
        }
        if (arch.getConsoleBridge() != null) {
            String screen = arch.getConsoleBridge().getScreenText();
            if (screen != null && !screen.isEmpty()) {
                int len = log.length();
                int slen = screen.length();
                if (len < slen || !log.substring(len - slen).equals(screen)) {
                    log.append('\n').append(screen);
                }
            }
        }
    }

    private static void pushUartBytes(Uart16550Device uart, byte[] bytes) {
        if (uart != null && bytes != null) {
            uart.pushRxBytes(bytes);
        }
    }

    private static boolean pflashContainsUtf16(PFlashCfi01Device flash, String needle) {
        byte[] pat = needle.getBytes(StandardCharsets.UTF_16LE);
        int scanLen = 256 * 1024; // Block 0 authenticated VarStore
        byte[] buf = new byte[scanLen];
        flash.readRawBytes(0, buf, 0, scanLen);
        outer: for (int i = 0; i <= buf.length - pat.length; i++) {
            for (int j = 0; j < pat.length; j++) {
                if (buf[i + j] != pat[j]) {
                    continue outer;
                }
            }
            return true;
        }
        return false;
    }

    private static int countNonBlackPixels(ScreenT4Buffer buf) {
        int count = 0;
        int w = buf.getWidth();
        int h = buf.getHeight();
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                if ((buf.getPixel(x, y) & 0x00FF_FFFF) != 0) {
                    count++;
                }
            }
        }
        return count;
    }

    private static boolean screenContainsColorApprox(ScreenT4Buffer buf, int r, int g, int b) {
        int w = buf.getWidth();
        int h = buf.getHeight();
        for (int y = 0; y < h; y += 2) {
            for (int x = 0; x < w; x += 2) {
                int rgb = buf.getPixel(x, y);
                int pr = (rgb >>> 16) & 0xFF;
                int pg = (rgb >>> 8) & 0xFF;
                int pb = rgb & 0xFF;
                if (Math.abs(pr - r) <= 8 && Math.abs(pg - g) <= 8 && Math.abs(pb - b) <= 8) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int serializedNbtSize(NBTTagCompound tag) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        CompressedStreamTools.write(tag, new DataOutputStream(baos));
        return baos.size();
    }

    private static String nonBlankLines(String screen) {
        if (screen == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        String[] lines = screen.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (!trimmed.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(i).append(':').append(trimmed);
            }
        }
        return sb.toString();
    }

    private static String tail(StringBuilder sb, int maxChars) {
        if (sb == null) {
            return "";
        }
        int len = sb.length();
        return (len <= maxChars) ? sb.toString() : sb.substring(len - maxChars);
    }

    private static void writeFile(File file, byte[] bytes) throws IOException {
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(bytes);
        }
    }

    private static int alignUp(int v, int align) {
        return (v + align - 1) & ~(align - 1);
    }

    private static void writeUtf16(byte[] dst, int off, String s) {
        for (int i = 0; i < s.length(); i++) {
            putU16LE(dst, off + i * 2, s.charAt(i));
        }
        putU16LE(dst, off + s.length() * 2, 0);
    }

    private static void writeAscii(byte[] dst, int off, String s) {
        byte[] b = s.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(b, 0, dst, off, b.length);
    }

    private static void putU16LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
    }

    private static void putU16BE(byte[] dst, int off, int v) {
        dst[off] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 1] = (byte) (v & 0xFF);
    }

    private static void putU32LE(byte[] dst, int off, int v) {
        dst[off] = (byte) (v & 0xFF);
        dst[off + 1] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putU32BE(byte[] dst, int off, int v) {
        dst[off] = (byte) ((v >>> 24) & 0xFF);
        dst[off + 1] = (byte) ((v >>> 16) & 0xFF);
        dst[off + 2] = (byte) ((v >>> 8) & 0xFF);
        dst[off + 3] = (byte) (v & 0xFF);
    }

    private static void putU64LE(byte[] dst, int off, long v) {
        putU32LE(dst, off, (int) v);
        putU32LE(dst, off + 4, (int) (v >>> 32));
    }

    private static void setFat12(byte[] img, int fatOff, int cluster, int value) {
        int o = fatOff + (cluster * 3) / 2;
        if ((cluster & 1) == 0) {
            img[o] = (byte) (value & 0xFF);
            img[o + 1] = (byte) ((img[o + 1] & 0xF0) | ((value >>> 8) & 0x0F));
        } else {
            img[o] = (byte) ((img[o] & 0x0F) | ((value << 4) & 0xF0));
            img[o + 1] = (byte) ((value >>> 4) & 0xFF);
        }
    }

    private static int fatLfnChecksum(String sfn11) {
        byte[] b = sfn11.getBytes(StandardCharsets.US_ASCII);
        int sum = 0;
        for (int i = 0; i < 11; i++) {
            sum = (((sum & 1) != 0 ? 0x80 : 0) + (sum >>> 1) + (b[i] & 0xFF)) & 0xFF;
        }
        return sum;
    }

    private static void writeShortDirEntry(byte[] img, int off, String name11, int attr, int cluster, int size) {
        byte[] nb = name11.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(nb, 0, img, off, 11);
        img[off + 11] = (byte) attr;
        putU16LE(img, off + 26, cluster & 0xFFFF);
        putU32LE(img, off + 28, size);
    }

    private static int writeLfnEntries(byte[] img, int off, String name, int checksum) {
        int numSlots = Math.max(1, (name.length() + 12) / 13);
        int curOff = off;
        for (int slot = numSlots; slot >= 1; slot--) {
            int order = (slot == numSlots) ? (0x40 | slot) : slot;
            int start = (slot - 1) * 13;
            String chunk = (start < name.length()) ? name.substring(start, Math.min(name.length(), start + 13)) : "";
            img[curOff] = (byte) order;
            img[curOff + 11] = 0x0F;
            img[curOff + 13] = (byte) checksum;
            int[] charOffs = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };
            for (int i = 0; i < charOffs.length; i++) {
                int val;
                if (i < chunk.length()) {
                    val = chunk.charAt(i);
                } else if (i == chunk.length()) {
                    val = 0x0000;
                } else {
                    val = 0xFFFF;
                }
                putU16LE(img, curOff + charOffs[i], val);
            }
            curOff += 32;
        }
        return curOff;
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

    /** Minimal RV64I assembler for synthetic PE32+ EFI test binaries. */
    private static final class RvAsm {

        private int[] words = new int[256];
        private int count;

        int size() {
            return count * 4;
        }

        void emit(int insn) {
            if (count == words.length) {
                words = Arrays.copyOf(words, words.length * 2);
            }
            words[count++] = insn;
        }

        void mv(int rd, int rs1) {
            addi(rd, rs1, 0);
        }

        void lui(int rd, int imm) {
            emit((imm & 0xFFFF_F000) | (rd << 7) | 0x37);
        }

        void auipc(int rd, int imm) {
            emit((imm & 0xFFFF_F000) | (rd << 7) | 0x17);
        }

        void addi(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x13);
        }

        void andi(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (7 << 12) | (rd << 7) | 0x13);
        }

        void add(int rd, int rs1, int rs2) {
            emit((rs2 << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x33);
        }

        void lbu(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (4 << 12) | (rd << 7) | 0x03);
        }

        void ld(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (3 << 12) | (rd << 7) | 0x03);
        }

        void sb(int rs2, int rs1, int imm) {
            emit((((imm >>> 5) & 0x7F) << 25) | (rs2 << 20) | (rs1 << 15) | (0 << 12) | ((imm & 0x1F) << 7) | 0x23);
        }

        void sd(int rs2, int rs1, int imm) {
            emit((((imm >>> 5) & 0x7F) << 25) | (rs2 << 20) | (rs1 << 15) | (3 << 12) | ((imm & 0x1F) << 7) | 0x23);
        }

        void jalr(int rd, int rs1, int imm) {
            emit(((imm & 0xFFF) << 20) | (rs1 << 15) | (0 << 12) | (rd << 7) | 0x67);
        }

        void jal(int rd, int offset) {
            int imm20 = (offset >>> 20) & 1;
            int imm10_1 = (offset >>> 1) & 0x3FF;
            int imm11 = (offset >>> 11) & 1;
            int imm19_12 = (offset >>> 12) & 0xFF;
            emit((imm20 << 31) | (imm10_1 << 21) | (imm11 << 20) | (imm19_12 << 12) | (rd << 7) | 0x6F);
        }

        void beq(int rs1, int rs2, int offset) {
            emit(encodeBranch(0, rs1, rs2, offset));
        }

        void bne(int rs1, int rs2, int offset) {
            emit(encodeBranch(1, rs1, rs2, offset));
        }

        void patchBeq(int byteOff, int rs1, int rs2, int offset) {
            words[byteOff / 4] = encodeBranch(0, rs1, rs2, offset);
        }

        void patchBne(int byteOff, int rs1, int rs2, int offset) {
            words[byteOff / 4] = encodeBranch(1, rs1, rs2, offset);
        }

        private static int encodeBranch(int f3, int rs1, int rs2, int offset) {
            int b12 = (offset >>> 12) & 1;
            int b11 = (offset >>> 11) & 1;
            int b10_5 = (offset >>> 5) & 0x3F;
            int b4_1 = (offset >>> 1) & 0xF;
            return (b12 << 31) | (b10_5 << 25) | (rs2 << 20) | (rs1 << 15) | (f3 << 12) | (b4_1 << 8) | (b11 << 7)
                | 0x63;
        }

        byte[] toBytes() {
            byte[] out = new byte[count * 4];
            for (int i = 0; i < count; i++) {
                putU32LE(out, i * 4, words[i]);
            }
            return out;
        }
    }

    /** Minimal OpenComputers Machine/Component harness supporting EEPROM data, filesystems, and T4 screens. */
    private static final class Edk2SimEnv {

        private final String machineUuid;
        private final byte[] eepromBytes;
        private byte[] eepromData = new byte[0];
        private Map<String, String> componentTypes = new LinkedHashMap<String, String>();
        private final Map<String, Component> componentsByAddr = new LinkedHashMap<String, Component>();
        private final List<ItemStack> internalStacks = new ArrayList<ItemStack>();
        private final Network network;
        private final Node machineNode;
        private final MachineHost host;
        private final Machine machine;

        Edk2SimEnv(String machineUuid, byte[] eepromBytes) {
            this.machineUuid = machineUuid;
            this.eepromBytes = eepromBytes;
            this.componentTypes.put("eeprom-1", "eeprom");

            this.network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("node".equals(name) && args != null && args.length == 1) {
                            return componentsByAddr.get(String.valueOf(args[0]));
                        }
                        if ("nodes".equals(name)) {
                            return componentsByAddr.values();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.machineNode = (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Node.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("address".equals(name)) {
                            return Edk2SimEnv.this.machineUuid;
                        }
                        if ("network".equals(name)) {
                            return network;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) {
                            return internalStacks;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("host".equals(name)) {
                            return host;
                        }
                        if ("node".equals(name)) {
                            return machineNode;
                        }
                        if ("components".equals(name)) {
                            return componentTypes;
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("isPaused".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String mName = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr)) {
                                if ("get".equals(mName)) {
                                    return new Object[] { Edk2SimEnv.this.eepromBytes };
                                }
                                if ("getData".equals(mName)) {
                                    return new Object[] { Edk2SimEnv.this.eepromData };
                                }
                                if ("setData".equals(mName) && args.length >= 3 && args[2] instanceof Object[]) {
                                    Object[] callArgs = (Object[]) args[2];
                                    if (callArgs.length == 0 || callArgs[0] == null) {
                                        Edk2SimEnv.this.eepromData = new byte[0];
                                    } else if (callArgs[0] instanceof byte[]) {
                                        Edk2SimEnv.this.eepromData = (byte[]) callArgs[0];
                                    } else {
                                        Edk2SimEnv.this.eepromData = String.valueOf(callArgs[0])
                                            .getBytes(StandardCharsets.UTF_8);
                                    }
                                    return new Object[0];
                                }
                            }
                            if ("getLabel".equals(mName)) {
                                return new Object[] { addr };
                            }
                            return new Object[0];
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        void setEepromData(byte[] data) {
            this.eepromData = (data != null) ? data : new byte[0];
        }

        void useUnsortedHashMapForComponents() {
            this.componentTypes = new HashMap<String, String>(this.componentTypes);
        }

        void addInternalComponent(ItemStack stack) {
            if (stack != null) {
                this.internalStacks.add(stack);
            }
        }

        byte[] getEepromData() {
            return this.eepromData;
        }

        void addHostFilesystem(String addr, File hostRootDir, long capacityBytes, String label) {
            addFilesystem(addr, new HostDirOcFs(hostRootDir, capacityBytes), label);
        }

        void addFilesystem(String addr, FileSystem fs, String label) {
            addGenericComponent(addr, "filesystem", new FsHostWrapper(fs, label));
        }

        void addGenericComponent(final String addr, final String typeName, final Object hostObj) {
            Component comp = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("address".equals(name)) {
                            return addr;
                        }
                        if ("name".equals(name)) {
                            return typeName;
                        }
                        if ("host".equals(name)) {
                            return hostObj;
                        }
                        if ("canBeSeenFrom".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("network".equals(name)) {
                            return network;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
            componentTypes.put(addr, typeName);
            componentsByAddr.put(addr, comp);
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> components) {
                    return ramBytes;
                }
            };
        }

        private static Object defaultReturn(Class<?> type) {
            if (type == boolean.class) return Boolean.FALSE;
            if (type == int.class) return Integer.valueOf(0);
            if (type == long.class) return Long.valueOf(0L);
            if (type == double.class) return Double.valueOf(0.0);
            if (type == float.class) return Float.valueOf(0.0f);
            return null;
        }
    }

    /** Minimal OC {@link Environment} stub for mock components (e.g. GPU). */
    public static final class DummyEnvironment implements Environment {

        @Override
        public Node node() {
            return null;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}
    }

    /** Wrapper exposing {@code fileSystem()} so {@link RiscVArchitecture} unwraps direct OC filesystems. */
    public static final class FsHostWrapper implements Environment {

        private final FileSystem fs;
        private final String label;

        FsHostWrapper(FileSystem fs, String label) {
            this.fs = fs;
            this.label = label;
        }

        public FileSystem fileSystem() {
            return fs;
        }

        public String getLabel() {
            return label;
        }

        @Override
        public Node node() {
            return null;
        }

        @Override
        public void onConnect(Node node) {}

        @Override
        public void onDisconnect(Node node) {}

        @Override
        public void onMessage(Message message) {}
    }

    /** Host-directory-backed OC {@link FileSystem} stub exposing {@code fileRoot()} for {@code .svhd} HDDs. */
    public static final class HostDirOcFs implements FileSystem {

        private final File rootDir;
        private final long capacity;

        HostDirOcFs(File rootDir, long capacity) {
            this.rootDir = rootDir;
            this.capacity = capacity;
        }

        public File fileRoot() {
            return rootDir;
        }

        @Override
        public boolean isReadOnly() {
            return false;
        }

        @Override
        public long spaceTotal() {
            return capacity;
        }

        @Override
        public long spaceUsed() {
            return 0L;
        }

        @Override
        public boolean exists(String path) {
            return new File(rootDir, path).exists();
        }

        @Override
        public long size(String path) {
            File f = new File(rootDir, path);
            return f.isFile() ? f.length() : 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            return new File(rootDir, path).isDirectory();
        }

        @Override
        public long lastModified(String path) {
            return new File(rootDir, path).lastModified();
        }

        @Override
        public String[] list(String path) {
            File f = new File(rootDir, path);
            String[] names = f.list();
            return names != null ? names : new String[0];
        }

        @Override
        public boolean delete(String path) {
            return false;
        }

        @Override
        public boolean makeDirectory(String path) {
            return false;
        }

        @Override
        public boolean rename(String from, String to) {
            return false;
        }

        @Override
        public boolean setLastModified(String path, long time) {
            return false;
        }

        @Override
        public int open(String path, Mode mode) {
            return -1;
        }

        @Override
        public Handle getHandle(int handle) {
            return null;
        }

        @Override
        public void close() {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    @Test
    public void testEdk2GopToOsTransitionClearsStaleFirmwareConsoleText() throws Exception {
        Assume.assumeTrue("Native library required for EDK II GOP handoff test", NativeLoader.isAvailable());
        Assume.assumeTrue("EDK II firmware required", Edk2FirmwareAssets.isAvailable());
        OcRiscVConfig.uefiBootTimeoutSeconds = 0;

        byte[] gopApp = buildGopExitBootServicesAppPe();
        byte[] fat12Esp = buildCompliantFat12Esp("BOOTRISCV64.EFI", gopApp);
        byte[] isoBytes = buildCompliantElToritoIso(fat12Esp);
        File isoFile = new File(tempDir, "edk2_gop_clear_test.iso");
        writeFile(isoFile, isoBytes);

        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        Edk2SimEnv env = new Edk2SimEnv("vm-edk2-gop-clear-" + shortUuid(), edk2Magic());
        TileEntityScreenT4 screenT4 = new TileEntityScreenT4();
        screenT4.getBuffer()
            .setDisplayMode(ScreenT4Buffer.MODE_AUTO);
        env.addFilesystem("iso-gop-clear-1", new ReadOnlyFileSystem(isoFs), "EDK2-GOP");
        env.addGenericComponent("gpu-1", "gpu", new DummyEnvironment());
        env.addGenericComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);
        RiscVArchitecture arch = env.createArch(RAM_64M);
        try {
            assertTrue(arch.initialize());
            bootArch(arch);
            long deadline = System.nanoTime() + 25_000_000_000L;
            boolean sawVisibleGop = false;
            while (System.nanoTime() < deadline) {
                stepOnce(arch);
                arch.syncT4DisplayOnServerThread();
                VirtioGpuDevice gpu = arch.getVirtioGpu();
                BochsDisplayPciDevice bochs = arch.getBochsDisplay();
                if ((gpu != null && gpu.hasVisibleScanoutContent())
                    || (bochs != null && bochs.isDisplayEnabled() && arch.getFramebuffer() != null
                        && arch.getFramebuffer().hasPixelWrites())) {
                    sawVisibleGop = true;
                    break;
                }
            }
            assertTrue("EDK II GOP (QemuVideoDxe or VirtioGpuDxe) must present visible scanout on T4", sawVisibleGop);
            assertTrue("Still in EDK II pre-OS prior to kernel jump", arch.isEdk2PreOsActive());

            // Inject stale pre-OS BdsDxe warning line into OcConsoleBridge (UART stream)
            arch.getConsoleBridge()
                .feedOutput("BdsDxe: failed to load Boot0001 \"UEFI Misc Device\": Not Found\r\n");
            assertTrue(
                arch.getConsoleBridge()
                    .getScreenText()
                    .contains("BdsDxe: failed to load Boot0001"));

            // Simulate one-way OS kernel takeover (high-VA PC >= 0xFFFF_FF...)
            arch.getCpu()
                .setPc(0xFFFF_FFFF_8000_0000L);
            arch.syncT4DisplayOnServerThread();

            assertFalse("OS entry must clear edk2PreOsActive", arch.isEdk2PreOsActive());
            assertFalse(
                "VirtIO-GPU firmware scanout must be reset on OS entry",
                arch.getVirtioGpu()
                    .hasActiveScanout());
            assertFalse(
                "Stale pre-OS BdsDxe text MUST be cleared from OcConsoleBridge on GOP->OS handoff",
                arch.getConsoleBridge()
                    .getScreenText()
                    .contains("BdsDxe"));
        } finally {
            arch.close();
        }
    }
}
