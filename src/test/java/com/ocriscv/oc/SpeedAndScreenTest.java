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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Queue;

import net.minecraft.item.ItemStack;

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

        // ESC[5n (Device Status) -> ESC[0n
        preboundBridge.feedOutput("\033[5n");
        assertEquals("\033[0n", drainUartRx(uart));

        // ESC[c and ESC[0c (Primary DA) -> ESC[?1;2c
        preboundBridge.feedOutput("\033[c");
        assertEquals("\033[?1;2c", drainUartRx(uart));
        preboundBridge.feedOutput("\033[0c");
        assertEquals("\033[?1;2c", drainUartRx(uart));

        // Secondary DA (ESC[>c) must NOT falsely trigger Primary DA!
        preboundBridge.feedOutput("\033[>c");
        assertEquals("", drainUartRx(uart));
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
