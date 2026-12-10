package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.firmware.UefiFirmware;
import com.ocriscv.optical.Iso9660FileSystem;
import com.ocriscv.optical.ReadOnlyFileSystem;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.Uart16550Device;

import li.cil.oc.api.fs.FileSystem;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.LimitReachedException;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Unit tests for v0.8.2 execution speed, wall-clock CLINT decoupling, cooperative wall-clock slice
 * yielding, dynamic OC screen resolution detection, live {@code screen_resized} propagation,
 * VT100/ANSI terminal query replies, and live UEFI {@code ConOut->QueryMode} sizing.
 */
public class SpeedAndScreenTest {

    private int savedLinuxSlice;
    private int savedMModeSlice;
    private boolean savedUnlimited;
    private int savedMaxSliceMillis;
    private boolean savedNative;
    private File tempDir;

    @Before
    public void setUp() throws IOException {
        savedLinuxSlice = OcRiscVConfig.linuxInstructionsPerTickSlice;
        savedMModeSlice = OcRiscVConfig.instructionsPerTickSlice;
        savedUnlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        savedMaxSliceMillis = OcRiscVConfig.maxSliceMillis;
        savedNative = OcRiscVConfig.enableNativeAccelerator;
        tempDir = Files.createTempDirectory("ocriscv_speed_screen_test")
            .toFile();
    }

    @After
    public void tearDown() {
        OcRiscVConfig.linuxInstructionsPerTickSlice = savedLinuxSlice;
        OcRiscVConfig.instructionsPerTickSlice = savedMModeSlice;
        OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimited;
        OcRiscVConfig.maxSliceMillis = savedMaxSliceMillis;
        OcRiscVConfig.enableNativeAccelerator = savedNative;
        deleteDir(tempDir);
    }

    // -------------------------------------------------------------------------
    // 1. CLINT 10 MHz wall-clock decoupling & budget independence
    // -------------------------------------------------------------------------

    @Test
    public void testClintWallClockReconcileExact10MHzAndMonotonicFloor() {
        ClintDevice clint = new ClintDevice();
        CsrFile csrs = new CsrFile();
        clint.attachCsrs(csrs);

        // Anchor at t = 1_000_000 ns with monotonic floor 1 tick.
        long t = 1_000_000L;
        clint.reconcileWallClock(t, 0L, 1L, csrs);
        assertEquals(1L, clint.getMtime());

        // Advance 10 ms (10_000_000 ns = 100_000 ticks at 10 MHz) with 1_024 in-chunk ticks already applied.
        clint.tick(1_024L, csrs);
        t += 10_000_000L;
        clint.reconcileWallClock(t, 1_024L, 1L, csrs);
        assertEquals(100_001L, clint.getMtime());

        // Sub-100ns remainder carrying: 40 + 40 + 40 = 120 ns => 1 tick, 20 ns remainder.
        long baseMtime = clint.getMtime();
        t += 40L;
        clint.reconcileWallClock(t, 0L, 0L, csrs);
        assertEquals(baseMtime, clint.getMtime());
        t += 40L;
        clint.reconcileWallClock(t, 0L, 0L, csrs);
        assertEquals(baseMtime, clint.getMtime());
        t += 40L;
        clint.reconcileWallClock(t, 0L, 0L, csrs);
        assertEquals(baseMtime + 1L, clint.getMtime());

        // Overshoot debt absorption: in-chunk applied 1000 ticks when only 200 wall ticks elapsed,
        // then 1000 wall ticks elapse -> net extra should be only 200 ticks so total stays 10 MHz!
        long mBeforeOvershoot = clint.getMtime();
        clint.tick(1_000L, csrs);
        t += 20_000L; // 200 wall ticks
        clint.reconcileWallClock(t, 1_000L, 1L, csrs);
        assertEquals(mBeforeOvershoot + 1_000L, clint.getMtime());
        t += 100_000L; // 1_000 wall ticks (800 pays debt, 200 net applied)
        clint.reconcileWallClock(t, 0L, 0L, csrs);
        assertEquals(mBeforeOvershoot + 1_200L, clint.getMtime());
    }

    @Test
    public void testRiscVArchitectureClintRateIndependentOfBudgetAndCooperativeYield() {
        byte[] spinKernel = buildSpinLinuxImage();
        byte[] wfiKernel = buildWfiLinuxImage();

        // Compare CLINT mtime progression over ~25 ms wall time for small (10k) vs huge (500M) vs unlimited.
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.maxSliceMillis = 15;

        OcRiscVConfig.unlimitedExecutionSpeed = false;
        OcRiscVConfig.linuxInstructionsPerTickSlice = 10_000;
        long mtimePerMsSmall = measureClintTicksPerMs(spinKernel, 30L);

        OcRiscVConfig.unlimitedExecutionSpeed = false;
        OcRiscVConfig.linuxInstructionsPerTickSlice = 500_000_000;
        long mtimePerMsHuge = measureClintTicksPerMs(spinKernel, 30L);

        OcRiscVConfig.unlimitedExecutionSpeed = true;
        long mtimePerMsUnlimited = measureClintTicksPerMs(spinKernel, 30L);

        // 10 MHz = 10_000 ticks/ms. Allow generous scheduling margin [4_000, 25_000] ticks/ms while
        // proving huge/unlimited budgets do NOT suffer inverse clintStep slowdown!
        assertTrue(
            "Small budget CLINT rate out of 10 MHz range: " + mtimePerMsSmall + " ticks/ms",
            mtimePerMsSmall >= 4_000L && mtimePerMsSmall <= 25_000L);
        assertTrue(
            "Huge budget CLINT rate suffered inverse slowdown: " + mtimePerMsHuge + " ticks/ms",
            mtimePerMsHuge >= 4_000L && mtimePerMsHuge <= 25_000L);
        assertTrue(
            "Unlimited speed CLINT rate out of 10 MHz range: " + mtimePerMsUnlimited + " ticks/ms",
            mtimePerMsUnlimited >= 4_000L && mtimePerMsUnlimited <= 25_000L);

        // Verify cooperative wall-clock yield in unlimited mode: a single slice returns Sleep(0)
        // promptly around maxSliceMillis (never hanging for seconds!).
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = 15;
        SimpleSimEnv spinEnv = new SimpleSimEnv(spinKernel, 80, 25, false);
        RiscVArchitecture spinArch = spinEnv.createArch(16 * 1024 * 1024);
        assertTrue(spinArch.initialize());
        try {
            bootToLinuxMode(spinArch);
            long t0 = System.nanoTime();
            ExecutionResult res = spinArch.runThreaded(false);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                spinArch.runSynchronized();
                t0 = System.nanoTime();
                res = spinArch.runThreaded(true);
                elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            }
            assertTrue(
                "Expected cooperative Sleep(0) in unlimited mode, got " + res,
                res instanceof ExecutionResult.Sleep);
            assertEquals("Active unlimited slice must yield Sleep(0)", 0, ((ExecutionResult.Sleep) res).ticks);
            assertTrue(
                "Cooperative slice must be bounded near maxSliceMillis, took " + elapsedMs + " ms",
                elapsedMs < 250L);
        } finally {
            spinArch.close();
        }

        // Verify genuinely idle WFI yields Sleep(1) even when unlimitedExecutionSpeed = true.
        SimpleSimEnv wfiEnv = new SimpleSimEnv(wfiKernel, 80, 25, false);
        RiscVArchitecture wfiArch = wfiEnv.createArch(16 * 1024 * 1024);
        assertTrue(wfiArch.initialize());
        try {
            bootToLinuxMode(wfiArch);
            ExecutionResult res = runUntilSleep(wfiArch, 10);
            assertTrue("Expected Sleep(1) on idle WFI, got " + res, res instanceof ExecutionResult.Sleep);
            assertEquals("Idle WFI must yield Sleep(1)", 1, ((ExecutionResult.Sleep) res).ticks);
        } finally {
            wfiArch.close();
        }
    }

    private long measureClintTicksPerMs(byte[] spinKernel, long targetMs) {
        SimpleSimEnv env = new SimpleSimEnv(spinKernel, 80, 25, false);
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());
        try {
            bootToLinuxMode(arch);
            // Warm up 1 slice to anchor wall clock.
            ExecutionResult warm = arch.runThreaded(false);
            if (warm instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                arch.runThreaded(true);
            }
            long startMtime = arch.getClint()
                .getMtime();
            long startNanos = System.nanoTime();
            long endTarget = startNanos + targetMs * 1_000_000L;
            boolean syncRet = false;
            while (System.nanoTime() < endTarget) {
                ExecutionResult res = arch.runThreaded(syncRet);
                syncRet = false;
                if (res instanceof ExecutionResult.SynchronizedCall) {
                    arch.runSynchronized();
                    syncRet = true;
                } else if (res instanceof ExecutionResult.Sleep) {
                    assertEquals("Active spin loop must yield Sleep(0)", 0, ((ExecutionResult.Sleep) res).ticks);
                }
            }
            long elapsedNanos = Math.max(1L, System.nanoTime() - startNanos);
            long deltaMtime = arch.getClint()
                .getMtime() - startMtime;
            return (deltaMtime * 1_000_000L) / elapsedNanos;
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // 2. OcConsoleBridge dynamic resolution, screen_resized, & VT100 queries
    // -------------------------------------------------------------------------

    @Test
    public void testOcConsoleBridgeResolutionDetectionResizeAndVt100Queries() {
        // Test Tier 1 (50x16), Tier 2 (80x25), Tier 3 (160x50), custom (120x40), and maxResolution fallback.
        int[][] tiers = new int[][] { { 50, 16 }, { 80, 25 }, { 160, 50 }, { 120, 40 } };
        for (int i = 0; i < tiers.length; i++) {
            int w = tiers[i][0];
            int h = tiers[i][1];
            SimpleSimEnv env = new SimpleSimEnv(new byte[0], w, h, false);
            OcConsoleBridge bridge = new OcConsoleBridge();
            assertTrue(bridge.syncResolutionFromGpu(env.machine, "gpu-1", "screen-1"));
            assertEquals(w, bridge.getWidth());
            assertEquals(h, bridge.getHeight());
            assertTrue(bridge.isGpuBound());
        }

        // Prefer active bound screen returned by gpu.getScreen() without forcing bind() reset.
        SimpleSimEnv preboundEnv = new SimpleSimEnv(new byte[0], 132, 43, true);
        OcConsoleBridge preboundBridge = new OcConsoleBridge();
        assertTrue(preboundBridge.syncResolutionFromGpu(preboundEnv.machine, "gpu-1", "screen-fallback"));
        assertEquals("screen-active", preboundBridge.getBoundScreenAddress());
        assertEquals(132, preboundBridge.getWidth());
        assertEquals(43, preboundBridge.getHeight());
        assertFalse("Should not force gpu.bind() when active screen is already bound", preboundEnv.bindCalled);

        // Unrelated screen_resized is ignored; matching screen_resized updates dimensions cleanly.
        assertFalse(preboundBridge.handleScreenResized("screen-other", 50, 16));
        assertEquals(132, preboundBridge.getWidth());
        assertEquals(43, preboundBridge.getHeight());

        assertTrue(preboundBridge.handleScreenResized("screen-active", 160, 50));
        assertEquals(160, preboundBridge.getWidth());
        assertEquals(50, preboundBridge.getHeight());

        // VT100/ANSI query replies written directly into Uart16550Device RX:
        PlicDevice plic = new PlicDevice();
        Uart16550Device uart = new Uart16550Device(plic);
        preboundBridge.setReplyUart(uart);

        // Move cursor to (col=5, row=3) then run full BusyBox `resize` sequence:
        // ESC7 (save) + ESC[r (reset margins) + ESC[999;999H (bottom-right) + ESC[6n (CPR) + ESC8 (restore)
        preboundBridge.feedOutput("\033[4;6H");
        assertEquals(5, preboundBridge.getCursorX());
        assertEquals(3, preboundBridge.getCursorY());

        preboundBridge.feedOutput("\0337\033[r\033[999;999H\033[6n\0338");
        assertEquals("\033[50;160R", drainUartRx(uart));
        assertEquals(5, preboundBridge.getCursorX());
        assertEquals(3, preboundBridge.getCursorY());

        // ESC[18t (XTWINOPS text area size)
        preboundBridge.feedOutput("\033[18t");
        assertEquals("\033[8;50;160t", drainUartRx(uart));

        // Resize to Tier 1 (50x16) and verify ESC[999;999H + ESC[6n and ESC[18t reflect live size!
        assertTrue(preboundBridge.handleScreenResized("screen-active", 50, 16));
        preboundBridge.feedOutput("\033[999;999H\033[6n");
        assertEquals("\033[16;50R", drainUartRx(uart));
        preboundBridge.feedOutput("\033[18t");
        assertEquals("\033[8;16;50t", drainUartRx(uart));

        // ESC[14t (pixel size 8x16) and ESC[19t (screen size in chars)
        preboundBridge.feedOutput("\033[14t");
        assertEquals("\033[4;256;400t", drainUartRx(uart));
        preboundBridge.feedOutput("\033[19t");
        assertEquals("\033[9;16;50t", drainUartRx(uart));

        // ESC[?6n (DECXCPR) -> ESC[?row;colR
        preboundBridge.feedOutput("\033[?6n");
        assertEquals("\033[?16;50R", drainUartRx(uart));

        // ESC[5n (Device Status) -> ESC[0n
        preboundBridge.feedOutput("\033[5n");
        assertEquals("\033[0n", drainUartRx(uart));

        // ESC[c and ESC[0c (Primary DA) -> ESC[?62;22c (VT220 with ANSI color)
        preboundBridge.feedOutput("\033[c");
        assertEquals("\033[?62;22c", drainUartRx(uart));
        preboundBridge.feedOutput("\033[0c");
        assertEquals("\033[?62;22c", drainUartRx(uart));

        // Secondary DA (ESC[>c) replies with Secondary DA (xterm >= 95, NOT Primary DA!)
        preboundBridge.feedOutput("\033[>c");
        String da2 = drainUartRx(uart);
        assertEquals("\033[>0;95;0c", da2);
        assertFalse("Secondary DA must not return Primary DA", "\033[?62;22c".equals(da2));
    }

    @Test
    public void testFreshUnboundGpuBindViewportAndRetryResolutionSync() {
        // 1. Fresh GPU returns "no screen" until bind(screenAddr) is invoked (matching real GTNH OC GraphicsCard!).
        StrictBindGpuEnv freshEnv = new StrictBindGpuEnv(160, 50, 160, 50);
        OcConsoleBridge bridge = new OcConsoleBridge();
        assertTrue(bridge.syncResolutionFromGpu(freshEnv.machine, "gpu-1", "screen-1"));
        assertTrue("Fresh GPU must be bound before querying resolution", freshEnv.bound);
        assertEquals(160, bridge.getWidth());
        assertEquals(50, bridge.getHeight());
        assertTrue(bridge.isGpuBound());

        // 2. Viewport smaller than backing resolution (e.g., 120x40 viewport on 160x50 screen) uses visible viewport.
        StrictBindGpuEnv vpEnv = new StrictBindGpuEnv(160, 50, 120, 40);
        OcConsoleBridge vpBridge = new OcConsoleBridge();
        assertTrue(vpBridge.syncResolutionFromGpu(vpEnv.machine, "gpu-1", "screen-1"));
        assertEquals(120, vpBridge.getWidth());
        assertEquals(40, vpBridge.getHeight());

        // 3. When no screen is available during initial sync, gpuBound stays false so later flushToGpu retries!
        StrictBindGpuEnv delayedEnv = new StrictBindGpuEnv(160, 50, 160, 50);
        OcConsoleBridge delayedBridge = new OcConsoleBridge();
        assertFalse(delayedBridge.syncResolutionFromGpu(delayedEnv.machine, "gpu-1", null));
        assertFalse("gpuBound must remain false when resolution query failed", delayedBridge.isGpuBound());
        assertEquals(OcConsoleBridge.DEFAULT_WIDTH, delayedBridge.getWidth());
        assertEquals(OcConsoleBridge.DEFAULT_HEIGHT, delayedBridge.getHeight());

        // Once screen appears, flushToGpu binds and picks up live 160x50 resolution.
        delayedBridge.flushToGpu(delayedEnv.machine, "gpu-1", "screen-1");
        assertTrue(delayedBridge.isGpuBound());
        assertEquals(160, delayedBridge.getWidth());
        assertEquals(50, delayedBridge.getHeight());
    }

    @Test
    public void testHddUefiBootQueryModeMatchesLiveTier3AndTier1AndPreservesAcrossNbtLoadAndResize() throws Exception {
        byte[] efiApp = buildQueryModeUefiPe();
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        byte[] gptHdd = buildGptHddImage(fat12Esp);

        // Verify both Tier 3 (160x50) and Tier 1 (50x16) HDD UEFI boot with a fresh unbound GPU!
        int[][] cases = new int[][] { { 160, 50 }, { 50, 16 } };
        for (int c = 0; c < cases.length; c++) {
            int cols = cases[c][0];
            int rows = cases[c][1];

            File hddDir = new File(tempDir, "hdd_" + cols + "x" + rows);
            assertTrue(hddDir.mkdirs());
            File diskImg = new File(hddDir, "disk.img");
            try (FileOutputStream fos = new FileOutputStream(diskImg)) {
                fos.write(gptHdd);
            }

            OcRiscVConfig.enableNativeAccelerator = false;
            HddUefiScreenSimEnv env = new HddUefiScreenSimEnv(hddDir, cols, rows);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());
            try {
                ExecutionResult waitRes = runUntilSleep(arch, 60);
                String errDetail = (waitRes instanceof ExecutionResult.Error)
                    ? ((ExecutionResult.Error) waitRes).message
                    : String.valueOf(waitRes);
                assertTrue(
                    "Expected WFI Sleep(1) on HDD boot, got " + errDetail,
                    waitRes instanceof ExecutionResult.Sleep);
                assertTrue("Fresh GPU must be bound on HDD UEFI boot", env.gpuBound);
                assertEquals(
                    cols,
                    arch.getConsoleBridge()
                        .getWidth());
                assertEquals(
                    rows,
                    arch.getConsoleBridge()
                        .getHeight());

                UefiFirmware fw = arch.getUefiFirmware();
                assertNotNull("Expected UEFI firmware active for HDD boot", fw);
                assertEquals(cols, fw.getConsoleCols());
                assertEquals(rows, fw.getConsoleRows());

                RamMemory ram = arch.getCpu()
                    .getRam();
                assertEquals("HDD UEFI QueryMode(0) cols", (long) cols, ram.read64(0x8030_0000L));
                assertEquals("HDD UEFI QueryMode(0) rows", (long) rows, ram.read64(0x8030_0008L));

                // Verify BusyBox `resize` sequence written directly to UART TX replies immediately!
                OcConsoleBridge bridge = arch.getConsoleBridge();
                bridge.feedOutput("\033[3;5H");
                assertEquals(4, bridge.getCursorX());
                assertEquals(2, bridge.getCursorY());

                byte[] resizeSeq = "\0337\033[r\033[999;999H\033[6n\0338".getBytes(StandardCharsets.US_ASCII);
                for (int i = 0; i < resizeSeq.length; i++) {
                    arch.getUart()
                        .write8(Uart16550Device.REG_RBR_THR_DLL, resizeSeq[i] & 0xFF);
                }
                assertEquals(
                    "Immediate UART reply must report live OC screen dimensions",
                    "\033[" + rows + ";" + cols + "R",
                    drainUartRx(arch.getUart()));
                // Flush trailing ESC 8 to restore cursor
                bridge.feedOutput(
                    arch.getUart()
                        .drainTxBytes(),
                    arch.getUart());
                assertEquals(4, bridge.getCursorX());
                assertEquals(2, bridge.getCursorY());

                // Verify NBT save/load preserves real OC screen dimensions AND replyUart / txQueryListener wiring!
                NBTTagCompound saved = new NBTTagCompound();
                arch.save(saved);

                RiscVArchitecture restored = env.createArch(32 * 1024 * 1024);
                assertTrue(restored.initialize());
                try {
                    restored.load(saved);
                    assertEquals(
                        cols,
                        restored.getConsoleBridge()
                            .getWidth());
                    assertEquals(
                        rows,
                        restored.getConsoleBridge()
                            .getHeight());
                    assertNotNull(
                        "replyUart must remain wired after NBT load",
                        restored.getConsoleBridge()
                            .getReplyUart());

                    byte[] resizeProbe = "\0337\033[r\033[999;999H\033[6n\0338".getBytes(StandardCharsets.US_ASCII);
                    for (int i = 0; i < resizeProbe.length; i++) {
                        restored.getUart()
                            .write8(Uart16550Device.REG_RBR_THR_DLL, resizeProbe[i] & 0xFF);
                    }
                    assertEquals(
                        "Post-load immediate UART reply must preserve live OC screen dimensions",
                        "\033[" + rows + ";" + cols + "R",
                        drainUartRx(restored.getUart()));
                } finally {
                    restored.close();
                }

                // Finish cleanly after pushing wake key
                env.pushKeyDown(' ', 57);
                ExecutionResult stopRes = runUntilStop(arch, 60);
                assertTrue(
                    "Expected clean HDD UEFI shutdown, got " + stopRes,
                    stopRes instanceof ExecutionResult.Shutdown);
            } finally {
                arch.close();
            }
        }
    }

    // -------------------------------------------------------------------------
    // 3. End-to-end UEFI QueryMode & live screen_resized through RiscVArchitecture
    // -------------------------------------------------------------------------

    @Test
    public void testUefiQueryModeUsesLiveTier3ResolutionAndUpdatesOnScreenResized() throws Exception {
        // Build a synthetic RV64 PE32+ EFI app that:
        // 1) Calls ConOut->QueryMode(0, &cols, &rows) and writes (cols, rows) to scratch RAM 0x80300000
        // 2) Loops in WFI until a key arrives (giving the test a chance to send screen_resized)
        // 3) Calls ConOut->QueryMode(0, &cols2, &rows2) and writes (cols2, rows2) to 0x80300010
        // 4) Calls RS->ResetSystem(EfiResetShutdown)
        byte[] efiApp = buildQueryModeUefiPe();
        byte[] fat12Esp = buildMinimalFat12Esp("bootriscv64.efi", efiApp);
        byte[] isoBytes = buildHybridElToritoGptIso(fat12Esp);

        File isoFile = new File(tempDir, "uefi_res_test.iso");
        try (FileOutputStream fos = new FileOutputStream(isoFile)) {
            fos.write(isoBytes);
        }

        OcRiscVConfig.enableNativeAccelerator = false;
        Iso9660FileSystem isoFs = new Iso9660FileSystem(isoFile);
        try {
            ReadOnlyFileSystem roFs = new ReadOnlyFileSystem(isoFs);
            UefiScreenSimEnv env = new UefiScreenSimEnv(roFs, 160, 50);
            RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
            assertTrue(arch.initialize());

            // Boot and run until the EFI app hits WFI waiting for key/resize.
            ExecutionResult waitRes = runUntilSleep(arch, 60);
            assertTrue("Expected WFI Sleep(1), got " + waitRes, waitRes instanceof ExecutionResult.Sleep);
            assertEquals(1, ((ExecutionResult.Sleep) waitRes).ticks);

            assertEquals(
                160,
                arch.getConsoleBridge()
                    .getWidth());
            assertEquals(
                50,
                arch.getConsoleBridge()
                    .getHeight());
            UefiFirmware fw = arch.getUefiFirmware();
            assertNotNull(fw);
            assertEquals(160, fw.getConsoleCols());
            assertEquals(50, fw.getConsoleRows());

            RamMemory ram = arch.getCpu()
                .getRam();
            assertEquals("First UEFI QueryMode(0) cols must be 160", 160L, ram.read64(0x8030_0000L));
            assertEquals("First UEFI QueryMode(0) rows must be 50", 50L, ram.read64(0x8030_0008L));

            // Push live screen_resized(screen-1, 100, 35) + wake key!
            env.pushScreenResized("screen-1", 100, 35);
            env.pushKeyDown('x', 45);

            ExecutionResult stopRes = runUntilStop(arch, 60);
            assertTrue("Expected clean UEFI shutdown, got " + stopRes, stopRes instanceof ExecutionResult.Shutdown);
            assertEquals(
                100,
                arch.getConsoleBridge()
                    .getWidth());
            assertEquals(
                35,
                arch.getConsoleBridge()
                    .getHeight());
            assertEquals(100, fw.getConsoleCols());
            assertEquals(35, fw.getConsoleRows());
            assertEquals("Post-resize UEFI QueryMode(0) cols must be 100", 100L, ram.read64(0x8030_0010L));
            assertEquals("Post-resize UEFI QueryMode(0) rows must be 35", 35L, ram.read64(0x8030_0018L));

            arch.close();
        } finally {
            isoFs.close();
        }
    }

    // -------------------------------------------------------------------------
    // 4. Decoupled ServerTickEvent GPU flush, gpu.copy() scroll fast-path, & OC duty cycle
    // -------------------------------------------------------------------------

    @Test
    public void testGpuCopyScrollFastPathNoPerFlushResolutionPollingAndLimitRecovery() {
        final int w = 40;
        final int h = 10;
        RecordingGpuEnv gpuEnv = new RecordingGpuEnv(w, h);
        OcConsoleBridge bridge = new OcConsoleBridge();

        // Initial bind + fill 10 lines -> initial flush paints all 10 rows.
        assertTrue(bridge.syncResolutionFromGpu(gpuEnv.machine, "gpu-1", "screen-1"));
        assertEquals(w, bridge.getWidth());
        assertEquals(h, bridge.getHeight());
        for (int i = 0; i < h; i++) {
            if (i > 0) {
                bridge.feedOutput("\r\n");
            }
            bridge.feedOutput("LINE-" + i);
        }
        gpuEnv.worldTime = 1L;
        bridge.flushToGpu(gpuEnv.machine, "gpu-1", "screen-1");
        assertEquals("Initial flush must match screen text", bridge.getScreenText(), gpuEnv.renderScreen());

        // Reset counters and scroll up by 1 line (cursor visible -> 2 rows: old cursor row + new bottom row with 3
        // runs):
        // MUST emit 1 gpu.copy(1, 2, w, h-1, 0, -1), ZERO getResolution/getViewport calls, and <= 4 gpu.set calls!
        gpuEnv.resetCounts();
        bridge.feedOutput("\r\nLINE-10");
        gpuEnv.worldTime = 2L;
        bridge.flushToGpu(gpuEnv.machine, "gpu-1", "screen-1");
        assertEquals("No redundant getResolution() on steady-state flush", 0, gpuEnv.getResolutionCalls);
        assertEquals("No redundant getViewport() on steady-state flush", 0, gpuEnv.getViewportCalls);
        assertEquals("Single-line scroll must emit exactly 1 gpu.copy()", 1, gpuEnv.copyCalls);
        assertTrue(
            "Single-line scroll must emit <= 4 gpu.set() calls (old cursor row + 3 cursor-split runs), got "
                + gpuEnv.setCalls,
            gpuEnv.setCalls <= 4);
        assertEquals(
            "GPU framebuffer after 1-line gpu.copy scroll must match exact grid",
            bridge.getScreenText(),
            gpuEnv.renderScreen());

        // With cursor rendering off, a 1-line scroll emits literally 1 gpu.copy() + 1 gpu.set()!
        bridge.setRenderCursor(false);
        gpuEnv.worldTime = 3L;
        bridge.flushToGpu(gpuEnv.machine, "gpu-1", "screen-1");
        gpuEnv.resetCounts();
        bridge.feedOutput("\r\nLINE-10B");
        gpuEnv.worldTime = 4L;
        bridge.flushToGpu(gpuEnv.machine, "gpu-1", "screen-1");
        assertEquals("Cursor-off 1-line scroll must emit 1 gpu.copy()", 1, gpuEnv.copyCalls);
        assertEquals("Cursor-off 1-line scroll must emit exactly 1 gpu.set()", 1, gpuEnv.setCalls);
        assertEquals(
            "GPU framebuffer after cursor-off 1-line scroll must match exact grid",
            bridge.getScreenText(),
            gpuEnv.renderScreen());
        bridge.setRenderCursor(true);
        gpuEnv.worldTime = 5L;
        bridge.flushToGpu(gpuEnv.machine, "gpu-1", "screen-1");

        // Multi-line scroll (3 lines): emits 1 gpu.copy(1, 4, w, h-3, 0, -3) and <= 6 gpu.set calls!
        gpuEnv.resetCounts();
        bridge.feedOutput("\r\nLINE-11\r\nLINE-12\r\nLINE-13");
        gpuEnv.worldTime = 6L;
        bridge.flushToGpu(gpuEnv.machine, "gpu-1", "screen-1");
        assertEquals("3-line scroll must coalesce into 1 gpu.copy()", 1, gpuEnv.copyCalls);
        assertEquals("No redundant getResolution() on steady-state flush", 0, gpuEnv.getResolutionCalls);
        assertTrue(
            "3-line scroll must emit far fewer gpu.set calls than full repaint, got " + gpuEnv.setCalls,
            gpuEnv.setCalls <= 6);
        assertEquals(
            "GPU framebuffer after 3-line gpu.copy scroll must match exact grid",
            bridge.getScreenText(),
            gpuEnv.renderScreen());

        // LimitReachedException recovery: fail on the 1st gpu.set call, then succeed on next tick!
        gpuEnv.resetCounts();
        gpuEnv.failAfterSetCalls = 0; // throw LimitReachedException on 1st set
        bridge.feedOutput("\r\nLINE-14");
        gpuEnv.worldTime = 7L;
        bridge.flushToGpu(gpuEnv.machine, "gpu-1", "screen-1");
        assertTrue("Unflushed rows must remain dirty after LimitReachedException", bridge.hasDirtyRows());

        gpuEnv.failAfterSetCalls = -1;
        gpuEnv.worldTime = 8L;
        bridge.flushToGpu(gpuEnv.machine, "gpu-1", "screen-1");
        assertFalse("Dirty rows must clear after recovery tick", bridge.hasDirtyRows());
        assertEquals(
            "GPU framebuffer after LimitReachedException recovery must match exact grid",
            bridge.getScreenText(),
            gpuEnv.renderScreen());
    }

    @Test
    public void testDecoupledServerTickConsoleFlushZeroSyncCallsHighDutyCycleAndResponsivePause() {
        byte[] uartSpamKernel = buildUartSpamLinuxImage();
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = 60;

        boolean prevServerTickActive = RiscVArchitecture.isServerTickConsoleFlushActive();
        RiscVArchitecture.setServerTickConsoleFlushActive(true);
        DecoupledSchedulerEnv env = new DecoupledSchedulerEnv(uartSpamKernel, 80, 25);
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());
        try {
            bootToLinuxMode(arch);
            assertTrue(arch.isLinuxMode());

            // Simulate 4 slices with GTNH OC 12ms executionDelay + ServerTickEvent flushing GPU independently!
            int syncCallsDuringLinux = 0;
            long activeNanosTotal = 0L;
            long simStartNanos = System.nanoTime();
            for (int i = 0; i < 4; i++) {
                long s0 = System.nanoTime();
                ExecutionResult res = arch.runThreaded(false);
                long s1 = System.nanoTime();
                activeNanosTotal += (s1 - s0);
                if (res instanceof ExecutionResult.SynchronizedCall) {
                    syncCallsDuringLinux++;
                    arch.runSynchronized();
                } else {
                    assertTrue(
                        "Active Linux slice must return Sleep(0), got " + res,
                        res instanceof ExecutionResult.Sleep);
                    assertEquals(0, ((ExecutionResult.Sleep) res).ticks);
                }
                // Simulate ServerTickEvent (Phase.END) flushing dirty consoles on the server thread.
                env.worldTime++;
                RiscVArchitecture.flushAllPendingConsolesOnServerThread();
                // Simulate OC's 12ms executionDelay between slices.
                try {
                    Thread.sleep(12L);
                } catch (InterruptedException ignored) {}
            }
            long totalWallNanos = System.nanoTime() - simStartNanos;
            double dutyPct = (activeNanosTotal * 100.0) / (double) Math.max(1L, totalWallNanos);

            assertEquals("Zero SynchronizedCall GPU stalls during Linux runtime", 0, syncCallsDuringLinux);
            assertTrue("Decoupled ServerTickEvent must flush UART spam to GPU", env.gpuSetCalls > 0);
            assertTrue(
                "Expected high OC CPU duty cycle (>= 75% at 60ms slice / 12ms delay), got " + dutyPct + "%",
                dutyPct >= 75.0);

            // Verify cooperative pause responsiveness even with maxSliceMillis = 250ms:
            // setting machine.isPaused() = true from another thread after 15ms must break the slice quickly!
            OcRiscVConfig.maxSliceMillis = 250;
            final DecoupledSchedulerEnv envRef = env;
            Thread pauser = new Thread(new Runnable() {

                @Override
                public void run() {
                    try {
                        Thread.sleep(15L);
                    } catch (InterruptedException ignored) {}
                    envRef.paused = true;
                }
            });
            pauser.start();
            long p0 = System.nanoTime();
            ExecutionResult pauseRes = arch.runThreaded(false);
            long pauseElapsedMs = (System.nanoTime() - p0) / 1_000_000L;
            try {
                pauser.join(1000L);
            } catch (InterruptedException ignored) {}
            assertTrue("Paused slice must yield cleanly", pauseRes instanceof ExecutionResult.Sleep);
            assertTrue(
                "Paused slice must exit well before 250ms maxSliceMillis (took " + pauseElapsedMs + " ms)",
                pauseElapsedMs < 150L);
        } finally {
            RiscVArchitecture.setServerTickConsoleFlushActive(prevServerTickActive);
            arch.close();
        }
    }

    private static byte[] buildUartSpamLinuxImage() {
        // Minimal RISC-V Linux Image writing 'A' repeatedly to NS16550A THR (0x10000000) in a loop.
        byte[] img = new byte[128];
        ByteBuffer bb = ByteBuffer.wrap(img)
            .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, 0x0400_006F); // jal x0, +64
        bb.putLong(8, 0x0020_0000L);
        bb.putLong(16, img.length);
        System.arraycopy("RISCV\0\0\0".getBytes(StandardCharsets.US_ASCII), 0, img, 48, 8);
        img[56] = 'R';
        img[57] = 'S';
        img[58] = 'C';
        img[59] = 0x05;
        // 64: lui t0, 0x10000 (0x100002B7)
        // 68: addi t1, x0, 'A' (0x04100313)
        // 72: addi t2, x0, 1024 (spin inner loop so UART writes happen periodically, not every insn)
        // 76: addi t2, t2, -1
        // 80: bne t2, x0, -4
        // 84: sb t1, 0(t0) (0x00628023)
        // 88: jal x0, -16 (back to 72)
        bb.putInt(64, 0x1000_02B7);
        bb.putInt(68, encI(0x13, 6, 0, 0, 'A'));
        bb.putInt(72, encI(0x13, 7, 0, 0, 1024));
        bb.putInt(76, encI(0x13, 7, 0, 7, -1));
        bb.putInt(80, encB(1, 7, 0, -4));
        bb.putInt(84, (6 << 20) | (5 << 15) | (0 << 12) | 0x23); // sb t1, 0(t0)
        bb.putInt(88, encJ(0, -16));
        return img;
    }

    private static final class RecordingGpuEnv {

        final int width;
        final int height;
        final char[][] grid;
        final Machine machine;
        long worldTime = 1L;
        int getResolutionCalls;
        int getViewportCalls;
        int copyCalls;
        int setCalls;
        int failAfterSetCalls = -1;

        RecordingGpuEnv(final int width, final int height) {
            this.width = width;
            this.height = height;
            this.grid = new char[height][width];
            for (int y = 0; y < height; y++) {
                Arrays.fill(grid[y], ' ');
            }
            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                        String n = method.getName();
                        if ("worldTime".equals(n)) return Long.valueOf(worldTime);
                        if ("invoke".equals(n) && args != null && args.length == 3 && "gpu-1".equals(args[0])) {
                            String m = (String) args[1];
                            Object[] a = (Object[]) args[2];
                            if ("setActiveBuffer".equals(m) || "bind".equals(m)) {
                                return new Object[] { Boolean.TRUE };
                            }
                            if ("getScreen".equals(m)) {
                                return new Object[] { "screen-1" };
                            }
                            if ("getResolution".equals(m)) {
                                getResolutionCalls++;
                                return new Object[] { Integer.valueOf(width), Integer.valueOf(height) };
                            }
                            if ("getViewport".equals(m)) {
                                getViewportCalls++;
                                return new Object[] { Integer.valueOf(width), Integer.valueOf(height) };
                            }
                            if ("setForeground".equals(m) || "setBackground".equals(m)) {
                                return new Object[] { Integer.valueOf(0) };
                            }
                            if ("copy".equals(m)) {
                                copyCalls++;
                                int sx = ((Number) a[0]).intValue() - 1;
                                int sy = ((Number) a[1]).intValue() - 1;
                                int cw = ((Number) a[2]).intValue();
                                int ch = ((Number) a[3]).intValue();
                                int tx = ((Number) a[4]).intValue();
                                int ty = ((Number) a[5]).intValue();
                                char[][] tmp = new char[ch][cw];
                                for (int r = 0; r < ch; r++) {
                                    for (int c = 0; c < cw; c++) {
                                        if (sy + r >= 0 && sy + r < height && sx + c >= 0 && sx + c < width) {
                                            tmp[r][c] = grid[sy + r][sx + c];
                                        }
                                    }
                                }
                                for (int r = 0; r < ch; r++) {
                                    int dy = sy + r + ty;
                                    for (int c = 0; c < cw; c++) {
                                        int dx = sx + c + tx;
                                        if (dy >= 0 && dy < height && dx >= 0 && dx < width) {
                                            grid[dy][dx] = tmp[r][c];
                                        }
                                    }
                                }
                                return new Object[] { Boolean.TRUE };
                            }
                            if ("set".equals(m)) {
                                if (failAfterSetCalls >= 0 && setCalls >= failAfterSetCalls) {
                                    throw new LimitReachedException();
                                }
                                setCalls++;
                                int x = ((Number) a[0]).intValue() - 1;
                                int y = ((Number) a[1]).intValue() - 1;
                                String text = String.valueOf(a[2]);
                                if (y >= 0 && y < height) {
                                    for (int i = 0; i < text.length() && (x + i) < width; i++) {
                                        if (x + i >= 0) {
                                            grid[y][x + i] = text.charAt(i);
                                        }
                                    }
                                }
                                return new Object[] { Boolean.TRUE };
                            }
                        }
                        return null;
                    }
                });
        }

        void resetCounts() {
            getResolutionCalls = 0;
            getViewportCalls = 0;
            copyCalls = 0;
            setCalls = 0;
        }

        String renderScreen() {
            StringBuilder sb = new StringBuilder();
            for (int y = 0; y < height; y++) {
                if (y > 0) {
                    sb.append('\n');
                }
                sb.append(grid[y]);
            }
            return sb.toString();
        }
    }

    private static final class DecoupledSchedulerEnv {

        final byte[] eepromBytes;
        final int gpuW;
        final int gpuH;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final MachineHost host;
        final Machine machine;
        volatile boolean running = true;
        volatile boolean paused = false;
        volatile long worldTime = 1L;
        volatile int gpuSetCalls = 0;

        DecoupledSchedulerEnv(final byte[] eepromBytes, final int gpuW, final int gpuH) {
            this.eepromBytes = eepromBytes;
            this.gpuW = gpuW;
            this.gpuH = gpuH;
            this.components.put("eeprom-1", "eeprom");
            this.components.put("gpu-1", "gpu");
            this.components.put("screen-1", "screen");

            this.host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) {
                            return Collections.<ItemStack>emptyList();
                        }
                        return null;
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("components".equals(n)) return components;
                        if ("isRunning".equals(n)) return Boolean.valueOf(running);
                        if ("isPaused".equals(n)) return Boolean.valueOf(paused);
                        if ("upTime".equals(n)) return Double.valueOf(worldTime / 20.0);
                        if ("worldTime".equals(n)) return Long.valueOf(worldTime);
                        if ("popSignal".equals(n)) return null;
                        if ("invoke".equals(n) && args != null && args.length == 3) {
                            String addr = (String) args[0];
                            String m = (String) args[1];
                            if ("eeprom-1".equals(addr) && "get".equals(m)) {
                                return new Object[] { eepromBytes };
                            }
                            if ("gpu-1".equals(addr)) {
                                if ("bind".equals(m) || "setActiveBuffer".equals(m) || "copy".equals(m)) {
                                    return new Object[] { Boolean.TRUE };
                                }
                                if ("getScreen".equals(m)) {
                                    return new Object[] { "screen-1" };
                                }
                                if ("getResolution".equals(m) || "getViewport".equals(m)) {
                                    return new Object[] { Integer.valueOf(gpuW), Integer.valueOf(gpuH) };
                                }
                                if ("setForeground".equals(m) || "setBackground".equals(m)) {
                                    return new Object[] { Integer.valueOf(0) };
                                }
                                if ("set".equals(m)) {
                                    gpuSetCalls++;
                                    return new Object[] { Boolean.TRUE };
                                }
                            }
                        }
                        return null;
                    }
                });
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Minimal RV64 Linux/UEFI Images
    // -------------------------------------------------------------------------

    private static String drainUartRx(Uart16550Device uart) {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = uart.pollRxByte()) >= 0) {
            sb.append((char) b);
        }
        return sb.toString();
    }

    private static void bootToLinuxMode(RiscVArchitecture arch) {
        boolean syncRet = false;
        for (int i = 0; i < 10 && !arch.isLinuxMode(); i++) {
            ExecutionResult res = arch.runThreaded(syncRet);
            syncRet = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncRet = true;
            }
        }
        assertTrue("Expected architecture to enter Linux mode", arch.isLinuxMode());
    }

    private static ExecutionResult runUntilSleep(RiscVArchitecture arch, int maxSteps) {
        boolean syncRet = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncRet);
            syncRet = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncRet = true;
            } else if (res instanceof ExecutionResult.Sleep && ((ExecutionResult.Sleep) res).ticks > 0) {
                return res;
            } else if (!(res instanceof ExecutionResult.Sleep)) {
                return res;
            }
        }
        return new ExecutionResult.Error("timed out waiting for Sleep(1)");
    }

    private static ExecutionResult runUntilStop(RiscVArchitecture arch, int maxSteps) {
        boolean syncRet = false;
        for (int i = 0; i < maxSteps; i++) {
            ExecutionResult res = arch.runThreaded(syncRet);
            syncRet = false;
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                syncRet = true;
            } else if (!(res instanceof ExecutionResult.Sleep)) {
                return res;
            }
        }
        return new ExecutionResult.Error("timed out waiting for stop");
    }

    private static byte[] buildSpinLinuxImage() {
        // Minimal valid RISC-V Linux Image header (64 bytes):
        // offset 0: j +64 (0x0400006F)
        // offset 48: "RISCV\0\0\0", offset 56: "RSC\x05"
        // offset 64: addi x5, x5, 1; j -4 (tight infinite active spin)
        byte[] img = new byte[128];
        ByteBuffer bb = ByteBuffer.wrap(img)
            .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, 0x0400_006F); // jal x0, +64
        bb.putLong(8, 0x0020_0000L); // text_offset
        bb.putLong(16, img.length); // image_size
        System.arraycopy("RISCV\0\0\0".getBytes(StandardCharsets.US_ASCII), 0, img, 48, 8);
        img[56] = 'R';
        img[57] = 'S';
        img[58] = 'C';
        img[59] = 0x05;
        bb.putInt(64, (1 << 20) | (5 << 15) | (5 << 7) | 0x13); // addi x5, x5, 1
        bb.putInt(68, 0xFFDFF06F); // jal x0, -4
        return img;
    }

    private static byte[] buildWfiLinuxImage() {
        byte[] img = new byte[128];
        ByteBuffer bb = ByteBuffer.wrap(img)
            .order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(0, 0x0400_006F); // jal x0, +64
        bb.putLong(8, 0x0020_0000L);
        bb.putLong(16, img.length);
        System.arraycopy("RISCV\0\0\0".getBytes(StandardCharsets.US_ASCII), 0, img, 48, 8);
        img[56] = 'R';
        img[57] = 'S';
        img[58] = 'C';
        img[59] = 0x05;
        bb.putInt(64, 0x1050_0073); // wfi
        bb.putInt(68, 0xFFDFF06F); // jal x0, -4
        return img;
    }

    /**
     * Minimal RV64 PE32+ EFI application that calls {@code ConOut->QueryMode(0)} twice (before and
     * after waiting for a key via {@code ConIn->ReadKeyStroke} + {@code WFI}), stores both results
     * at {@code 0x80300000} and {@code 0x80300010}, and shuts down via {@code RS->ResetSystem}.
     */
    private static byte[] buildQueryModeUefiPe() {
        // Offsets in EFI_SYSTEM_TABLE: ConIn=0x30, ConOut=0x40, RuntimeServices=0x58
        // ConOut->QueryMode = +0x18; ConIn->ReadKeyStroke = +0x08; RS->ResetSystem = +0x68
        int[] insns = new int[48];
        int n = 0;
        // s0 (x8) = SystemTable (a1 = x11)
        insns[n++] = encI(0x13, 8, 0, 11, 0); // mv s0, a1
        // s1 (x9) = 0x0000_0000_8030_0000 (zero-extended from 32-bit LUI!)
        insns[n++] = (0x8030_0000) | (9 << 7) | 0x37; // lui s1, 0x80300 (sign-extended)
        insns[n++] = encI(0x13, 9, 1, 9, 32); // slli s1, s1, 32
        insns[n++] = encI(0x13, 9, 5, 9, 32); // srli s1, s1, 32
        // s2 (x18) = SystemTable->ConOut (ld s2, 0x40(s0))
        insns[n++] = encI(0x03, 18, 3, 8, 0x40);
        // 1) ConOut->QueryMode(ConOut, 0, s1+0, s1+8)
        insns[n++] = encI(0x13, 10, 0, 18, 0); // a0 = ConOut
        insns[n++] = encI(0x13, 11, 0, 0, 0); // a1 = 0
        insns[n++] = encI(0x13, 12, 0, 9, 0); // a2 = s1 + 0
        insns[n++] = encI(0x13, 13, 0, 9, 8); // a3 = s1 + 8
        insns[n++] = encI(0x03, 5, 3, 18, 0x18); // ld t0, 0x18(ConOut)
        insns[n++] = encI(0x67, 1, 0, 5, 0); // jalr ra, t0, 0

        // 2) Wait until ConIn->ReadKeyStroke(ConIn, s1+0x40) returns EFI_SUCCESS (0):
        // s3 (x19) = SystemTable->ConIn (ld s3, 0x30(s0))
        insns[n++] = encI(0x03, 19, 3, 8, 0x30);
        int loopIdx = n;
        insns[n++] = encI(0x13, 10, 0, 19, 0); // a0 = ConIn
        insns[n++] = encI(0x13, 11, 0, 9, 0x40); // a1 = s1 + 0x40
        insns[n++] = encI(0x03, 5, 3, 19, 0x08); // ld t0, 0x08(ConIn)
        insns[n++] = encI(0x67, 1, 0, 5, 0); // jalr ra, t0, 0
        insns[n++] = encB(0, 10, 0, 12); // beq a0, x0, +12 (got key -> skip wfi & j)
        insns[n++] = 0x1050_0073; // wfi
        int backRel = (loopIdx - n) * 4;
        insns[n++] = encJ(0, backRel); // j loop

        // 3) ConOut->QueryMode(ConOut, 0, s1+16, s1+24)
        insns[n++] = encI(0x13, 10, 0, 18, 0);
        insns[n++] = encI(0x13, 11, 0, 0, 0);
        insns[n++] = encI(0x13, 12, 0, 9, 0x10);
        insns[n++] = encI(0x13, 13, 0, 9, 0x18);
        insns[n++] = encI(0x03, 5, 3, 18, 0x18);
        insns[n++] = encI(0x67, 1, 0, 5, 0);

        // 4) RS->ResetSystem(EfiResetShutdown=2, 0, 0, 0)
        insns[n++] = encI(0x03, 6, 3, 8, 0x58); // ld t1, 0x58(s0) = RS
        insns[n++] = encI(0x13, 10, 0, 0, 2); // a0 = EfiResetShutdown
        insns[n++] = encI(0x13, 11, 0, 0, 0);
        insns[n++] = encI(0x13, 12, 0, 0, 0);
        insns[n++] = encI(0x13, 13, 0, 0, 0);
        insns[n++] = encI(0x03, 5, 3, 6, 0x68); // ld t0, 0x68(RS)
        insns[n++] = encI(0x67, 1, 0, 5, 0);

        byte[] text = new byte[n * 4];
        ByteBuffer bb = ByteBuffer.wrap(text)
            .order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < n; i++) {
            bb.putInt(insns[i]);
        }
        return buildSyntheticPe32Plus(0x10_0000L, text);
    }

    private static int encI(int op, int rd, int f3, int rs1, int imm) {
        return ((imm & 0xFFF) << 20) | (rs1 << 15) | (f3 << 12) | (rd << 7) | op;
    }

    private static int encB(int f3, int rs1, int rs2, int imm) {
        int b12 = (imm >>> 12) & 1;
        int b11 = (imm >>> 11) & 1;
        int b10_5 = (imm >>> 5) & 0x3F;
        int b4_1 = (imm >>> 1) & 0xF;
        return (b12 << 31) | (b10_5 << 25) | (rs2 << 20) | (rs1 << 15) | (f3 << 12) | (b4_1 << 8) | (b11 << 7) | 0x63;
    }

    private static int encJ(int rd, int imm) {
        int b20 = (imm >>> 20) & 1;
        int b10_1 = (imm >>> 1) & 0x3FF;
        int b11 = (imm >>> 11) & 1;
        int b19_12 = (imm >>> 12) & 0xFF;
        return (b20 << 31) | (b10_1 << 21) | (b11 << 20) | (b19_12 << 12) | (rd << 7) | 0x6F;
    }

    private static byte[] buildSyntheticPe32Plus(long imageBase, byte[] textCode) {
        int textRawSize = (textCode.length + 511) & ~511;
        byte[] pe = new byte[0x200 + textRawSize];
        ByteBuffer bb = ByteBuffer.wrap(pe)
            .order(ByteOrder.LITTLE_ENDIAN);
        pe[0] = 'M';
        pe[1] = 'Z';
        bb.putInt(0x3C, 0x80);
        int p = 0x80;
        pe[p] = 'P';
        pe[p + 1] = 'E';
        bb.putShort(p + 4, (short) 0x5064); // RISCV64
        bb.putShort(p + 6, (short) 1); // 1 section
        bb.putShort(p + 20, (short) 0xF0); // OptionalHeader size
        bb.putShort(p + 22, (short) 0x0022);
        int opt = p + 24;
        bb.putShort(opt, (short) 0x020B); // PE32+
        bb.putInt(opt + 16, 0x1000); // EntryPoint RVA
        bb.putLong(opt + 24, imageBase);
        bb.putInt(opt + 32, 0x1000); // SectionAlignment
        bb.putInt(opt + 36, 0x200); // FileAlignment
        bb.putInt(opt + 56, 0x2000); // SizeOfImage
        bb.putInt(opt + 60, 0x200); // SizeOfHeaders
        bb.putShort(opt + 68, (short) 10); // EFI_APPLICATION
        bb.putInt(opt + 108, 16);
        int sec = opt + 0xF0;
        System.arraycopy(".text".getBytes(StandardCharsets.US_ASCII), 0, pe, sec, 5);
        bb.putInt(sec + 8, textCode.length);
        bb.putInt(sec + 12, 0x1000);
        bb.putInt(sec + 16, textRawSize);
        bb.putInt(sec + 20, 0x200);
        bb.putInt(sec + 36, 0x6000_0020);
        System.arraycopy(textCode, 0, pe, 0x200, textCode.length);
        return pe;
    }

    private static byte[] buildMinimalFat12Esp(String efiFileName, byte[] payload) {
        int sectorSize = 512;
        int totalSectors = 256;
        byte[] img = new byte[totalSectors * sectorSize];
        ByteBuffer bb = ByteBuffer.wrap(img)
            .order(ByteOrder.LITTLE_ENDIAN);
        bb.putShort(11, (short) sectorSize);
        img[13] = 1;
        bb.putShort(14, (short) 1);
        img[16] = 1;
        bb.putShort(17, (short) 16);
        bb.putShort(19, (short) totalSectors);
        img[21] = (byte) 0xF8;
        bb.putShort(22, (short) 1);
        System.arraycopy("FAT12   ".getBytes(StandardCharsets.US_ASCII), 0, img, 54, 8);
        img[510] = 0x55;
        img[511] = (byte) 0xAA;

        int fatOff = 1 * sectorSize;
        int rootOff = 2 * sectorSize;
        int dataStartSector = 3;

        img[fatOff] = (byte) 0xF8;
        img[fatOff + 1] = (byte) 0xFF;
        img[fatOff + 2] = (byte) 0xFF;
        setFat12Entry(img, fatOff, 2, 0xFFF); // /EFI dir
        setFat12Entry(img, fatOff, 3, 0xFFF); // /EFI/BOOT dir

        int clusters = Math.max(1, (payload.length + sectorSize - 1) / sectorSize);
        for (int i = 0; i < clusters; i++) {
            int c = 4 + i;
            setFat12Entry(img, fatOff, c, (i + 1 < clusters) ? (c + 1) : 0xFFF);
        }

        writeFatDirEntry(img, rootOff, "EFI        ", 0x10, 2, 0);
        writeFatDirEntry(img, (dataStartSector + (2 - 2)) * sectorSize, "BOOT       ", 0x10, 3, 0);
        writeFatDirEntry(img, (dataStartSector + (3 - 2)) * sectorSize, "BOOTRI~1EFI", 0x20, 4, payload.length);
        // Add VFAT LFN entry for "bootriscv64.efi" before 8.3 entry
        int bootDirOff = (dataStartSector + (3 - 2)) * sectorSize;
        byte[] sfn = new byte[32];
        System.arraycopy(img, bootDirOff, sfn, 0, 32);
        byte checksum = 0;
        for (int i = 0; i < 11; i++) {
            checksum = (byte) (((checksum & 1) != 0 ? 0x80 : 0) + ((checksum & 0xFF) >>> 1) + (sfn[i] & 0xFF));
        }
        writeVfatLfnEntry(img, bootDirOff, 0x42, efiFileName, 13, checksum);
        writeVfatLfnEntry(img, bootDirOff + 32, 0x01, efiFileName, 0, checksum);
        System.arraycopy(sfn, 0, img, bootDirOff + 64, 32);

        System.arraycopy(payload, 0, img, (dataStartSector + (4 - 2)) * sectorSize, payload.length);
        return img;
    }

    private static void setFat12Entry(byte[] img, int fatOff, int cluster, int val) {
        int byteOff = fatOff + (cluster * 3) / 2;
        if ((cluster & 1) == 0) {
            img[byteOff] = (byte) (val & 0xFF);
            img[byteOff + 1] = (byte) ((img[byteOff + 1] & 0xF0) | ((val >>> 8) & 0x0F));
        } else {
            img[byteOff] = (byte) ((img[byteOff] & 0x0F) | ((val & 0x0F) << 4));
            img[byteOff + 1] = (byte) ((val >>> 4) & 0xFF);
        }
    }

    private static void writeFatDirEntry(byte[] img, int off, String name11, int attr, int firstCluster, int size) {
        System.arraycopy(name11.getBytes(StandardCharsets.US_ASCII), 0, img, off, 11);
        img[off + 11] = (byte) attr;
        ByteBuffer.wrap(img)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putShort(off + 26, (short) firstCluster)
            .putInt(off + 28, size);
    }

    private static void writeVfatLfnEntry(byte[] img, int off, int seq, String name, int startIdx, byte checksum) {
        img[off] = (byte) seq;
        img[off + 11] = 0x0F;
        img[off + 13] = checksum;
        int[] pos = new int[] { 1, 3, 5, 7, 9, 14, 16, 18, 20, 22, 24, 28, 30 };
        for (int i = 0; i < 13; i++) {
            int idx = startIdx + i;
            int ch = (idx < name.length()) ? name.charAt(idx) : (idx == name.length() ? 0x0000 : 0xFFFF);
            img[off + pos[i]] = (byte) (ch & 0xFF);
            img[off + pos[i] + 1] = (byte) ((ch >>> 8) & 0xFF);
        }
    }

    private static byte[] buildHybridElToritoGptIso(byte[] espBytes) {
        int isoSector = 2048;
        int espIsoSectors = (espBytes.length + isoSector - 1) / isoSector;
        int espStartIsoSector = 20;
        int totalIsoSectors = espStartIsoSector + espIsoSectors + 2;
        byte[] iso = new byte[totalIsoSectors * isoSector];
        ByteBuffer bb = ByteBuffer.wrap(iso)
            .order(ByteOrder.LITTLE_ENDIAN);

        // PVD at sector 16
        int pvd = 16 * isoSector;
        iso[pvd] = 1;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, iso, pvd + 1, 5);
        iso[pvd + 6] = 1;
        bb.putInt(pvd + 80, totalIsoSectors);
        bb.putShort(pvd + 128, (short) isoSector);
        // Root dir record at pvd + 156
        iso[pvd + 156] = 34;
        bb.putInt(pvd + 158, 19);
        bb.putInt(pvd + 166, isoSector);
        iso[pvd + 181] = 0x02;
        iso[pvd + 188] = 1;

        // El Torito Boot Record at sector 17 pointing to catalog at sector 18
        int br = 17 * isoSector;
        iso[br] = 0;
        System.arraycopy("CD001".getBytes(StandardCharsets.US_ASCII), 0, iso, br + 1, 5);
        iso[br + 6] = 1;
        System.arraycopy("EL TORITO SPECIFICATION".getBytes(StandardCharsets.US_ASCII), 0, iso, br + 7, 23);
        bb.putInt(br + 71, 18);

        // Boot Catalog at sector 18: Validation entry (platform 0xEF) + Initial/Default entry
        int cat = 18 * isoSector;
        iso[cat] = 0x01;
        iso[cat + 1] = (byte) 0xEF; // EFI platform
        iso[cat + 30] = 0x55;
        iso[cat + 31] = (byte) 0xAA;
        int sum = 0;
        for (int i = 0; i < 32; i += 2) {
            sum += bb.getShort(cat + i) & 0xFFFF;
        }
        bb.putShort(cat + 28, (short) ((-sum) & 0xFFFF));

        int entry = cat + 32;
        iso[entry] = (byte) 0x88; // Bootable
        bb.putShort(entry + 6, (short) (espBytes.length / 512)); // 512B sector count
        bb.putInt(entry + 8, espStartIsoSector);

        System.arraycopy(espBytes, 0, iso, espStartIsoSector * isoSector, espBytes.length);
        return iso;
    }

    /** Builds a raw 512B-sector GPT HDD image containing a single EFI System Partition with {@code espBytes}. */
    private static byte[] buildGptHddImage(byte[] espBytes) {
        int sectorSize = 512;
        int espStartLba = 34;
        int espSectors = (espBytes.length + sectorSize - 1) / sectorSize;
        int totalSectors = espStartLba + espSectors + 34;
        byte[] disk = new byte[totalSectors * sectorSize];
        ByteBuffer bb = ByteBuffer.wrap(disk)
            .order(ByteOrder.LITTLE_ENDIAN);

        // Protective MBR (LBA 0)
        int p0 = 446;
        disk[p0 + 4] = (byte) 0xEE;
        bb.putInt(p0 + 8, 1);
        bb.putInt(p0 + 12, totalSectors - 1);
        disk[510] = 0x55;
        disk[511] = (byte) 0xAA;

        // GPT Header (LBA 1)
        int hdr = sectorSize;
        System.arraycopy("EFI PART".getBytes(StandardCharsets.US_ASCII), 0, disk, hdr, 8);
        bb.putInt(hdr + 8, 0x0001_0000);
        bb.putInt(hdr + 12, 92);
        bb.putLong(hdr + 24, 1L); // MyLBA
        bb.putLong(hdr + 32, totalSectors - 1L); // AlternateLBA
        bb.putLong(hdr + 40, 34L); // FirstUsableLBA
        bb.putLong(hdr + 48, totalSectors - 34L); // LastUsableLBA
        bb.putLong(hdr + 72, 2L); // PartitionEntryLBA
        bb.putInt(hdr + 80, 128); // NumberOfPartitionEntries
        bb.putInt(hdr + 84, 128); // SizeOfPartitionEntry

        // GPT Partition Entry 0 (LBA 2): EFI System Partition GUID C12A7328-F81F-11D2-BA4B-00A0C93EC93B
        int ent = 2 * sectorSize;
        byte[] espTypeGuid = new byte[] { 0x28, 0x73, 0x2A, (byte) 0xC1, 0x1F, (byte) 0xF8, (byte) 0xD2, 0x11,
            (byte) 0xBA, 0x4B, 0x00, (byte) 0xA0, (byte) 0xC9, 0x3E, (byte) 0xC9, 0x3B };
        System.arraycopy(espTypeGuid, 0, disk, ent, 16);
        disk[ent + 16] = 0x42; // non-zero unique GUID
        bb.putLong(ent + 32, espStartLba);
        bb.putLong(ent + 40, espStartLba + espSectors - 1L);

        // Copy FAT12 ESP image
        System.arraycopy(espBytes, 0, disk, espStartLba * sectorSize, espBytes.length);
        return disk;
    }

    /** Mock OC Machine simulating real GTNH GraphicsCard: getResolution fails until bind(screen) is called. */
    private static final class StrictBindGpuEnv {

        final Machine machine;
        final int resW;
        final int resH;
        final int vpW;
        final int vpH;
        boolean bound;
        String boundScreen;
        int activeBuffer = 1; // intentionally non-zero to verify setActiveBuffer(0)

        StrictBindGpuEnv(int resW, int resH, int vpW, int vpH) {
            this.resW = resW;
            this.resH = resH;
            this.vpW = vpW;
            this.vpH = vpH;
            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("worldTime".equals(n)) return Long.valueOf(300L);
                        if ("invoke".equals(n) && args != null && args.length == 3 && "gpu-1".equals(args[0])) {
                            String cb = (String) args[1];
                            Object[] cbArgs = (Object[]) args[2];
                            if ("setActiveBuffer".equals(cb) && cbArgs.length >= 1 && cbArgs[0] instanceof Number) {
                                activeBuffer = ((Number) cbArgs[0]).intValue();
                                return new Object[] { Integer.valueOf(activeBuffer) };
                            }
                            if ("getScreen".equals(cb)) {
                                return bound ? new Object[] { boundScreen } : new Object[] { null, "no screen" };
                            }
                            if ("bind".equals(cb) && cbArgs.length >= 1 && cbArgs[0] instanceof String) {
                                bound = true;
                                boundScreen = (String) cbArgs[0];
                                return new Object[] { Boolean.TRUE };
                            }
                            if ("getResolution".equals(cb)) {
                                if (!bound || activeBuffer != 0) {
                                    return new Object[] { null, "no screen" };
                                }
                                return new Object[] { Integer.valueOf(StrictBindGpuEnv.this.resW),
                                    Integer.valueOf(StrictBindGpuEnv.this.resH) };
                            }
                            if ("getViewport".equals(cb)) {
                                if (!bound || activeBuffer != 0) {
                                    return new Object[] { null, "no screen" };
                                }
                                return new Object[] { Integer.valueOf(StrictBindGpuEnv.this.vpW),
                                    Integer.valueOf(StrictBindGpuEnv.this.vpH) };
                            }
                            if ("maxResolution".equals(cb)) {
                                if (!bound) {
                                    return new Object[] { null, "no screen" };
                                }
                                return new Object[] { Integer.valueOf(StrictBindGpuEnv.this.resW),
                                    Integer.valueOf(StrictBindGpuEnv.this.resH) };
                            }
                            return new Object[] { Boolean.TRUE };
                        }
                        return null;
                    }
                });
        }
    }

    /** Mock OC Machine with host-backed HDD filesystem (no CD-ROM) and strict-bind fresh GPU. */
    private static final class HddUefiScreenSimEnv {

        final Machine machine;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();
        final int gpuWidth;
        final int gpuHeight;
        boolean gpuBound;
        String boundScreen;
        long worldTime = 400L;

        HddUefiScreenSimEnv(final File hostHddDir, int gpuWidth, int gpuHeight) {
            this.gpuWidth = gpuWidth;
            this.gpuHeight = gpuHeight;
            components.put("eeprom-1", "eeprom");
            components.put("hdd-1", "filesystem");
            components.put("gpu-1", "gpu");
            components.put("screen-1", "screen");

            final FileSystem mockHddFs = (FileSystem) Proxy.newProxyInstance(
                FileSystem.class.getClassLoader(),
                new Class<?>[] { FileSystem.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("isReadOnly".equals(n)) return Boolean.FALSE;
                        if ("spaceTotal".equals(n)) return Long.valueOf(128L * 1024L * 1024L);
                        if ("exists".equals(n)) return Boolean.FALSE;
                        if ("list".equals(n)) return new String[0];
                        return null;
                    }
                });

            final HostDirFileSystemWrapper hddHostWithRoot = new HostDirFileSystemWrapper(mockHddFs, hostHddDir);

            final Component hddComp = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return hddHostWithRoot;
                        if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                        if ("address".equals(n)) return "hdd-1";
                        if ("name".equals(n)) return "filesystem";
                        return null;
                    }
                });

            final Network network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && "hdd-1".equals(args[0])) return hddComp;
                        return null;
                    }
                });

            final Node selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("network".equals(method.getName())) return network;
                        if ("address".equals(method.getName())) return "computer-hdd-uefi";
                        return null;
                    }
                });

            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) return Collections.<ItemStack>emptyList();
                        return Integer.valueOf(0);
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return selfNode;
                        if ("components".equals(n)) return components;
                        if ("upTime".equals(n)) return Double.valueOf(worldTime / 20.0);
                        if ("worldTime".equals(n)) return Long.valueOf(worldTime);
                        if ("popSignal".equals(n)) return signals.poll();
                        if ("methods".equals(n)) return Collections.<String, Callback>emptyMap();
                        if ("invoke".equals(n) && args.length == 3 && args[0] instanceof String) {
                            return invokeComp((String) args[0], (String) args[1], (Object[]) args[2]);
                        }
                        return null;
                    }
                });
        }

        private Object[] invokeComp(String addr, String method, Object[] args) {
            if ("eeprom-1".equals(addr) && "get".equals(method)) {
                return new Object[] { RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII) };
            }
            if ("gpu-1".equals(addr)) {
                if ("getScreen".equals(method)) {
                    return gpuBound ? new Object[] { boundScreen } : new Object[] { null, "no screen" };
                }
                if ("bind".equals(method) && args.length >= 1 && args[0] instanceof String) {
                    gpuBound = true;
                    boundScreen = (String) args[0];
                    return new Object[] { Boolean.TRUE };
                }
                if ("getResolution".equals(method)) {
                    if (!gpuBound) {
                        return new Object[] { null, "no screen" };
                    }
                    return new Object[] { Integer.valueOf(gpuWidth), Integer.valueOf(gpuHeight) };
                }
                if ("setForeground".equals(method) || "setBackground".equals(method) || "set".equals(method)) {
                    return new Object[] { Boolean.TRUE };
                }
            }
            return null;
        }

        void pushKeyDown(final int charCode, final int keyCode) {
            signals.add(new Signal() {

                @Override
                public String name() {
                    return "key_down";
                }

                @Override
                public Object[] args() {
                    return new Object[] { "kb-1", Integer.valueOf(charCode), Integer.valueOf(keyCode), "Tester" };
                }
            });
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }
    }

    /** Minimal FileSystem wrapper exposing {@code fileRoot()} like GTNH OC BufferedFileSystem. */
    public static final class HostDirFileSystemWrapper implements FileSystem, Environment {

        private final FileSystem delegate;
        private final File rootDir;

        HostDirFileSystemWrapper(FileSystem delegate, File rootDir) {
            this.delegate = delegate;
            this.rootDir = rootDir;
        }

        @SuppressWarnings("unused")
        public File fileRoot() {
            return rootDir;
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

        @Override
        public boolean isReadOnly() {
            return delegate.isReadOnly();
        }

        @Override
        public long spaceTotal() {
            return delegate.spaceTotal();
        }

        @Override
        public long spaceUsed() {
            return 0L;
        }

        @Override
        public boolean exists(String path) {
            return delegate.exists(path);
        }

        @Override
        public long size(String path) {
            return 0L;
        }

        @Override
        public boolean isDirectory(String path) {
            return false;
        }

        @Override
        public long lastModified(String path) {
            return 0L;
        }

        @Override
        public String[] list(String path) {
            return delegate.list(path);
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
        public int open(String path, li.cil.oc.api.fs.Mode mode) {
            return -1;
        }

        @Override
        public li.cil.oc.api.fs.Handle getHandle(int handle) {
            return null;
        }

        @Override
        public void close() {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) return;
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                if (c.isDirectory()) deleteDir(c);
                else c.delete();
            }
        }
        dir.delete();
    }

    /** Minimal mock OC Machine for direct Linux image & GPU resolution tests. */
    private static final class SimpleSimEnv {

        final Machine machine;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();
        final byte[] kernelImage;
        int gpuWidth;
        int gpuHeight;
        final boolean prebound;
        boolean bindCalled;
        long worldTime = 100L;

        SimpleSimEnv(byte[] kernelImage, int gpuWidth, int gpuHeight, boolean prebound) {
            this.kernelImage = kernelImage;
            this.gpuWidth = gpuWidth;
            this.gpuHeight = gpuHeight;
            this.prebound = prebound;
            components.put("eeprom-1", "eeprom");
            components.put("gpu-1", "gpu");
            components.put("screen-1", "screen");

            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) return Collections.<ItemStack>emptyList();
                        return Integer.valueOf(0);
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("components".equals(n)) return components;
                        if ("upTime".equals(n)) return Double.valueOf(worldTime / 20.0);
                        if ("worldTime".equals(n)) return Long.valueOf(worldTime);
                        if ("popSignal".equals(n)) return signals.poll();
                        if ("methods".equals(n)) return Collections.<String, Callback>emptyMap();
                        if ("invoke".equals(n) && args.length == 3 && args[0] instanceof String) {
                            return invokeComp((String) args[0], (String) args[1], (Object[]) args[2]);
                        }
                        return null;
                    }
                });
        }

        private Object[] invokeComp(String addr, String method, Object[] args) {
            if ("eeprom-1".equals(addr) && "get".equals(method)) {
                return new Object[] { kernelImage };
            }
            if ("gpu-1".equals(addr)) {
                if ("getScreen".equals(method)) {
                    return prebound ? new Object[] { "screen-active" } : new Object[] { null };
                }
                if ("bind".equals(method)) {
                    bindCalled = true;
                    return new Object[] { Boolean.TRUE };
                }
                if ("getResolution".equals(method)) {
                    return new Object[] { Integer.valueOf(gpuWidth), Integer.valueOf(gpuHeight) };
                }
                if ("maxResolution".equals(method)) {
                    return new Object[] { Integer.valueOf(gpuWidth), Integer.valueOf(gpuHeight) };
                }
                if ("setForeground".equals(method) || "setBackground".equals(method) || "set".equals(method)) {
                    return new Object[] { Boolean.TRUE };
                }
            }
            return null;
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }
    }

    /** Mock OC Machine exposing a real ISO FileSystem + resizable GPU/Screen for UEFI tests. */
    private static final class UefiScreenSimEnv {

        final Machine machine;
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Queue<Signal> signals = new ArrayDeque<Signal>();
        int gpuWidth;
        int gpuHeight;
        long worldTime = 200L;

        UefiScreenSimEnv(final FileSystem isoFs, int gpuWidth, int gpuHeight) {
            this.gpuWidth = gpuWidth;
            this.gpuHeight = gpuHeight;
            components.put("eeprom-1", "eeprom");
            components.put("fs-iso", "filesystem");
            components.put("gpu-1", "gpu");
            components.put("screen-1", "screen");

            final Environment fsHost = new Environment() {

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

                @SuppressWarnings("unused")
                public FileSystem fileSystem() {
                    return isoFs;
                }
            };

            final Component fsComp = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return fsHost;
                        if ("canBeSeenFrom".equals(n)) return Boolean.TRUE;
                        if ("address".equals(n)) return "fs-iso";
                        if ("name".equals(n)) return "filesystem";
                        return null;
                    }
                });

            final Network network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && "fs-iso".equals(args[0])) return fsComp;
                        return null;
                    }
                });

            final Node selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("network".equals(method.getName())) return network;
                        if ("address".equals(method.getName())) return "computer-uefi-res";
                        return null;
                    }
                });

            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("internalComponents".equals(method.getName())) return Collections.<ItemStack>emptyList();
                        return Integer.valueOf(0);
                    }
                });

            this.machine = (Machine) Proxy.newProxyInstance(
                Machine.class.getClassLoader(),
                new Class<?>[] { Machine.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String n = method.getName();
                        if ("host".equals(n)) return host;
                        if ("node".equals(n)) return selfNode;
                        if ("components".equals(n)) return components;
                        if ("upTime".equals(n)) return Double.valueOf(worldTime / 20.0);
                        if ("worldTime".equals(n)) return Long.valueOf(worldTime);
                        if ("popSignal".equals(n)) return signals.poll();
                        if ("methods".equals(n)) return Collections.<String, Callback>emptyMap();
                        if ("invoke".equals(n) && args.length == 3 && args[0] instanceof String) {
                            return invokeComp((String) args[0], (String) args[1], (Object[]) args[2]);
                        }
                        return null;
                    }
                });
        }

        private Object[] invokeComp(String addr, String method, Object[] args) {
            if ("eeprom-1".equals(addr) && "get".equals(method)) {
                return new Object[] { RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII) };
            }
            if ("gpu-1".equals(addr)) {
                if ("bind".equals(method)) return new Object[] { Boolean.TRUE };
                if ("getResolution".equals(method)) {
                    return new Object[] { Integer.valueOf(gpuWidth), Integer.valueOf(gpuHeight) };
                }
                if ("setForeground".equals(method) || "setBackground".equals(method) || "set".equals(method)) {
                    return new Object[] { Boolean.TRUE };
                }
            }
            return null;
        }

        void pushScreenResized(final String screenAddr, final int w, final int h) {
            this.gpuWidth = w;
            this.gpuHeight = h;
            signals.add(new Signal() {

                @Override
                public String name() {
                    return "screen_resized";
                }

                @Override
                public Object[] args() {
                    return new Object[] { screenAddr, Integer.valueOf(w), Integer.valueOf(h) };
                }
            });
        }

        void pushKeyDown(final int charCode, final int keyCode) {
            signals.add(new Signal() {

                @Override
                public String name() {
                    return "key_down";
                }

                @Override
                public Object[] args() {
                    return new Object[] { "kb-1", Integer.valueOf(charCode), Integer.valueOf(keyCode), "Tester" };
                }
            });
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected int computeMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }
    }
}
