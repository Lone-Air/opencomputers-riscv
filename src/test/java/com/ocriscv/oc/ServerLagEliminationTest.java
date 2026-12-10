package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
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
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.CompressedStreamTools;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.platform.SparseDiskBlockBackend;

import li.cil.oc.api.fs.Handle;
import li.cil.oc.api.fs.Mode;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Forensic regression tests verifying that Minecraft server-wide freezes during RISC-V VM
 * operation and 45-second world autosaves are completely eliminated:
 * <ol>
 * <li>Large dirty guest Linux RAM (200+ MiB) never dumps into chunk NBT on {@code save()}.</li>
 * <li>Legacy oversized Linux NBT chunks skip slow inflation and cold-boot cleanly.</li>
 * <li>Small M-mode / RAM-only VMs (&lt;= 2 MiB allocated) retain lossless inline NBT persistence.</li>
 * <li>Sparse {@code .svhd} autosave flushes are non-blocking even in {@code STRICT} mode.</li>
 * <li>Cooperative autosave yield and bounded slices keep {@code synchronized(machine)} waits
 * strictly bounded under concurrent Server-Thread + OC-Worker-Thread contention.</li>
 * <li>Host disk I/O during {@code LINUX_BOOT_SCAN} is offloaded off {@code runSynchronized()}.</li>
 * </ol>
 */
public class ServerLagEliminationTest {

    private File tempDir;
    private boolean savedNativeAccel;
    private boolean savedNativeJit;
    private boolean savedUnlimited;
    private int savedMaxSliceMillis;
    private boolean savedServerTickFlush;

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_lag_test")
            .toFile();
        savedNativeAccel = OcRiscVConfig.enableNativeAccelerator;
        savedNativeJit = OcRiscVConfig.enableNativeJit;
        savedUnlimited = OcRiscVConfig.unlimitedExecutionSpeed;
        savedMaxSliceMillis = OcRiscVConfig.maxSliceMillis;
        savedServerTickFlush = RiscVArchitecture.isServerTickConsoleFlushActive();
        RiscVArchitecture.endAutosaveCooperativeYield();
    }

    @After
    public void tearDown() {
        RiscVArchitecture.endAutosaveCooperativeYield();
        RiscVArchitecture.setServerTickConsoleFlushActive(savedServerTickFlush);
        OcRiscVConfig.enableNativeAccelerator = savedNativeAccel;
        OcRiscVConfig.enableNativeJit = savedNativeJit;
        OcRiscVConfig.unlimitedExecutionSpeed = savedUnlimited;
        OcRiscVConfig.maxSliceMillis = savedMaxSliceMillis;
        deleteDir(tempDir);
    }

    @Test
    public void testLargeDirtyLinuxRamSaveIsInstantAndCompactWithoutDisturbingRunningVm() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;

        SimEnv env = new SimEnv(buildUartSpinLinuxImage());
        final int ramSize = 256 * 1024 * 1024; // 256 MiB guest RAM
        RiscVArchitecture arch = env.createArch(ramSize);
        assertTrue(arch.initialize());
        try {
            bootToLinuxMode(arch);
            assertTrue("VM must be in Linux mode", arch.isLinuxMode());

            // Fill 200 MiB of guest RAM with high-entropy pseudo-random pages (simulating Linux page cache).
            RamMemory ram = arch.getCpu()
                .getRam();
            byte[] pageData = new byte[RamMemory.PAGE_SIZE];
            Random rng = new Random(0x5A17_BEEFL);
            rng.nextBytes(pageData);
            int dirtyPages = 3200; // 3200 * 64 KiB = 200 MiB
            long startAddr = RamMemory.RAM_BASE + (16L * 1024L * 1024L);
            for (int p = 0; p < dirtyPages; p++) {
                pageData[0] = (byte) (p & 0xFF);
                pageData[1] = (byte) ((p >>> 8) & 0xFF);
                ram.writeBytes(startAddr + ((long) p << RamMemory.PAGE_SHIFT), pageData, 0, pageData.length);
            }
            assertTrue("Expected >= 200 MiB of allocated guest RAM pages", ram.getAllocatedPageCount() >= dirtyPages);

            // Resize console so we can verify console metadata still persists cleanly.
            arch.getConsoleBridge()
                .resize(120, 40);
            arch.getConsoleBridge()
                .feedOutput("ALPINE-LIVE-OK\r\n");

            // Measure server-thread save() latency and serialized NBT size!
            NBTTagCompound saved = new NBTTagCompound();
            long t0 = System.nanoTime();
            arch.save(saved);
            long saveMs = (System.nanoTime() - t0) / 1_000_000L;

            ByteArrayOutputStream nbtBytes = new ByteArrayOutputStream();
            CompressedStreamTools.write(saved, new DataOutputStream(nbtBytes));
            int serializedSize = nbtBytes.size();

            assertTrue(
                "Autosave with 200 MiB dirty Linux RAM must complete in < 50 ms on server thread, took " + saveMs
                    + " ms",
                saveMs < 50L);
            assertTrue(
                "Chunk NBT for 200 MiB Linux VM must stay compact (< 64 KiB), was " + serializedSize + " bytes",
                serializedSize < 64 * 1024);

            // Live running VM in memory MUST remain completely untouched!
            assertTrue("Live VM must remain initialized after save()", arch.isInitialized());
            assertTrue("Live VM must remain in linuxMode after save()", arch.isLinuxMode());
            assertEquals(
                "Live guest RAM contents must remain intact after save()",
                (byte) (42 & 0xFF),
                ram.read8(startAddr + (42L << RamMemory.PAGE_SHIFT)));

            // Reloading into a fresh architecture must be instant and trigger clean cold boot!
            RiscVArchitecture reloaded = env.createArch(ramSize);
            try {
                long loadT0 = System.nanoTime();
                reloaded.load(saved);
                long loadMs = (System.nanoTime() - loadT0) / 1_000_000L;

                assertTrue("Cold-boot NBT load must complete in < 50 ms, took " + loadMs + " ms", loadMs < 50L);
                assertFalse(
                    "Cold-boot reload must set initialized=false so EEPROM/UEFI/VirtIO re-attach",
                    reloaded.isInitialized());
                assertFalse("Cold-boot reload must set linuxMode=false before fresh boot", reloaded.isLinuxMode());
                assertEquals(
                    120,
                    reloaded.getConsoleBridge()
                        .getWidth());
                assertEquals(
                    40,
                    reloaded.getConsoleBridge()
                        .getHeight());

                // First runThreaded() after reload automatically boots cleanly from EEPROM!
                bootToLinuxMode(reloaded);
                assertTrue("Reloaded VM must cleanly cold-boot back into Linux mode", reloaded.isLinuxMode());
            } finally {
                reloaded.close();
            }
        } finally {
            arch.close();
        }
    }

    @Test
    public void testLegacyOversizedLinuxNbtLoadRescuesWithoutInflationStall() {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        SimEnv env = new SimEnv(buildUartSpinLinuxImage());
        RiscVArchitecture arch = env.createArch(32 * 1024 * 1024);
        assertTrue(arch.initialize());
        try {
            // Craft a legacy v0.9.0 NBT tag with linuxMode=true and an oversized (> 4 MiB) invalid zlib blob.
            // If load() attempted to inflate this blob it would stall/fail; our rescue guard must skip it in < 50 ms!
            NBTTagCompound root = new NBTTagCompound();
            NBTTagCompound tag = new NBTTagCompound();
            tag.setBoolean("initialized", true);
            tag.setBoolean("linuxMode", true);
            tag.setInteger("memoryBytes", 32 * 1024 * 1024);
            NBTTagCompound cpuTag = new NBTTagCompound();
            cpuTag.setInteger("ramSize", 32 * 1024 * 1024);
            cpuTag.setByteArray(
                "ramSparseZlib",
                new byte[RiscVArchitecture.MAX_LEGACY_LINUX_NBT_COMPRESSED_BYTES + 1024]);
            tag.setTag("cpu", cpuTag);
            NBTTagCompound consoleTag = new NBTTagCompound();
            OcConsoleBridge srcConsole = new OcConsoleBridge(100, 30);
            srcConsole.save(consoleTag);
            tag.setTag("console", consoleTag);
            root.setTag("ocRiscV", tag);

            long t0 = System.nanoTime();
            arch.load(root);
            long loadMs = (System.nanoTime() - t0) / 1_000_000L;

            assertTrue(
                "Legacy oversized Linux NBT rescue must complete in < 50 ms, took " + loadMs + " ms",
                loadMs < 50L);
            assertFalse("Rescued legacy VM must cold-boot cleanly", arch.isInitialized());
            assertFalse("Rescued legacy VM must reset linuxMode before clean boot", arch.isLinuxMode());
            assertEquals(
                100,
                arch.getConsoleBridge()
                    .getWidth());
            assertEquals(
                30,
                arch.getConsoleBridge()
                    .getHeight());
        } finally {
            arch.close();
        }
    }

    @Test
    public void testSmallRamMModeSaveLoadRemainsLossless() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        SimEnv env = new SimEnv(buildSimpleMModeLoop());
        RiscVArchitecture arch = env.createArch(256 * 1024);
        assertTrue(arch.initialize());
        try {
            ExecutionResult r1 = arch.runThreaded(false);
            assertTrue(r1 instanceof ExecutionResult.SynchronizedCall);
            arch.runSynchronized();
            ExecutionResult r2 = arch.runThreaded(true);
            assertTrue(r2 instanceof ExecutionResult.Sleep);

            arch.getCpu()
                .getRam()
                .write64(RamMemory.RAM_BASE + 0x1000L, 0xCAFE_BABE_1234_5678L);
            NBTTagCompound saved = new NBTTagCompound();
            arch.save(saved);

            RiscVArchitecture restored = env.createArch(256 * 1024);
            try {
                restored.load(saved);
                assertTrue("Small M-mode VM must stay initialized across save/load", restored.isInitialized());
                assertEquals(
                    0xCAFE_BABE_1234_5678L,
                    restored.getCpu()
                        .getRam()
                        .read64(RamMemory.RAM_BASE + 0x1000L));
            } finally {
                restored.close();
            }
        } finally {
            arch.close();
        }
    }

    @Test
    public void testSparseDiskAutosaveFlushAsyncNeverBlocksCallingThreadWithFdSync() throws Exception {
        File svhd = new File(tempDir, "autosave_test.svhd");
        SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhd, 64L * 1024L * 1024L, false);
        try {
            // Even when STRICT flush mode is enabled, flushAsync() (used by RiscVArchitecture.save)
            // must NEVER run synchronous FD.sync() on the calling Minecraft server thread!
            disk.setFlushModeOverride(OcRiscVConfig.DISK_FLUSH_MODE_STRICT);
            byte[] data = new byte[64 * 1024];
            for (int i = 0; i < data.length; i++) {
                data[i] = (byte) ((i * 31) ^ 0xA5);
            }
            for (int c = 0; c < 16; c++) {
                disk.write((long) c * 64L * 1024L, data, 0, data.length);
            }

            long syncNanosBefore = SparseDiskBlockBackend.getThreadDiskSyncNanos();
            long t0 = System.nanoTime();
            disk.flushAsync();
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            long syncNanosAfter = SparseDiskBlockBackend.getThreadDiskSyncNanos();

            assertEquals(
                "flushAsync() must execute ZERO synchronous FD.sync() calls on the server thread",
                syncNanosBefore,
                syncNanosAfter);
            assertTrue("flushAsync() must complete promptly (< 50 ms), took " + elapsedMs + " ms", elapsedMs < 50L);

            // Server stop / close still performs full durability sync and preserves written data!
            SparseDiskBlockBackend.flushAllCoalescedSyncs();
        } finally {
            disk.close();
        }

        SparseDiskBlockBackend reopened = new SparseDiskBlockBackend(svhd, 64L * 1024L * 1024L, true);
        try {
            byte[] readBack = new byte[16];
            reopened.read(0L, readBack, 0, readBack.length);
            for (int i = 0; i < readBack.length; i++) {
                assertEquals((byte) ((i * 31) ^ 0xA5), readBack[i]);
            }
        } finally {
            reopened.close();
        }
    }

    @Test
    public void testConcurrentServerThreadAutosaveAndKeystrokesHaveZeroMultiSecondStalls() throws Exception {
        OcRiscVConfig.enableNativeAccelerator = NativeLoader.isAvailable();
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = OcRiscVConfig.DEFAULT_MAX_SLICE_MILLIS; // 40 ms

        RiscVArchitecture.setServerTickConsoleFlushActive(true);
        final SimEnv env = new SimEnv(buildUartSpinLinuxImage());
        final RiscVArchitecture arch = env.createArch(128 * 1024 * 1024);
        assertTrue(arch.initialize());
        try {
            bootToLinuxMode(arch);

            // Dirty 64 MiB of guest RAM so save() exercises the fast path under real Linux memory pressure.
            RamMemory ram = arch.getCpu()
                .getRam();
            byte[] page = new byte[RamMemory.PAGE_SIZE];
            new Random(99L).nextBytes(page);
            for (int p = 0; p < 1024; p++) {
                ram.writeBytes(RamMemory.RAM_BASE + (8L * 1024L * 1024L) + ((long) p << RamMemory.PAGE_SHIFT), page);
            }

            final AtomicBoolean stopWorker = new AtomicBoolean(false);
            final AtomicReference<Throwable> workerError = new AtomicReference<Throwable>();
            final AtomicLong workerSlices = new AtomicLong(0L);

            // Simulated OpenComputers worker thread holding synchronized(machine) just like Machine.run()!
            Thread ocWorker = new Thread(new Runnable() {

                @Override
                public void run() {
                    try {
                        while (!stopWorker.get()) {
                            synchronized (env.machine) {
                                if (stopWorker.get()) {
                                    break;
                                }
                                arch.runThreaded(false);
                                workerSlices.incrementAndGet();
                            }
                            // Match OC's Settings.executionDelay (~10ms).
                            Thread.sleep(10L);
                        }
                    } catch (Throwable t) {
                        workerError.set(t);
                    }
                }
            }, "test-oc-worker");
            ocWorker.start();

            try {
                // Wait until worker has started executing slices.
                long waitStart = System.nanoTime();
                while (workerSlices.get() < 2L && (System.nanoTime() - waitStart) < 2_000_000_000L) {
                    Thread.sleep(5L);
                }
                assertTrue("OC worker should be actively executing slices", workerSlices.get() >= 2L);

                long maxTickMs = 0L;
                long maxAutosaveMs = 0L;

                // Simulate 12 server ticks with keyboard input, ServerTickEvent GPU flushes,
                // and 3 periodic Minecraft autosaves (with preemptive cooperative yield!).
                for (int tick = 0; tick < 12; tick++) {
                    long tickT0 = System.nanoTime();

                    // Player keystroke signal every tick (lock-free w.r.t. Machine.run()).
                    env.pushKeyDown('a' + (tick % 26), 30);

                    // ServerTickEvent GPU console flush.
                    env.worldTime++;
                    RiscVArchitecture.flushAllPendingConsolesOnServerThread();

                    // Simulate tick 899 -> 900 cooperative autosave every 4th tick.
                    if (tick == 3 || tick == 7 || tick == 10) {
                        RiscVArchitecture.beginAutosaveCooperativeYield(500_000_000L);
                        // Give the worker a brief window (like the 50ms gap between tick 899 END and tick 900 save).
                        Thread.sleep(20L);
                        long saveT0 = System.nanoTime();
                        NBTTagCompound saveNbt = new NBTTagCompound();
                        synchronized (env.machine) {
                            arch.save(saveNbt);
                        }
                        long saveElapsedMs = (System.nanoTime() - saveT0) / 1_000_000L;
                        RiscVArchitecture.endAutosaveCooperativeYield();
                        if (saveElapsedMs > maxAutosaveMs) {
                            maxAutosaveMs = saveElapsedMs;
                        }
                    }

                    long tickMs = (System.nanoTime() - tickT0) / 1_000_000L;
                    if (tickMs > maxTickMs) {
                        maxTickMs = tickMs;
                    }
                    Thread.sleep(15L);
                }

                assertTrue(
                    "Server-thread autosave under full VM load must stay < 50 ms, max was " + maxAutosaveMs + " ms",
                    maxAutosaveMs < 50L);
                assertTrue(
                    "Server-thread tick (keystrokes + GPU flush + autosave) must stay < 100 ms, max was " + maxTickMs
                        + " ms",
                    maxTickMs < 100L);
                assertTrue("No worker exceptions expected: " + workerError.get(), workerError.get() == null);
            } finally {
                stopWorker.set(true);
                RiscVArchitecture.endAutosaveCooperativeYield();
                ocWorker.join(2000L);
            }
        } finally {
            arch.close();
        }
    }

    @Test
    public void testDeferredLinuxBootScanAvoidsHostDiskIoOnServerThread() throws Exception {
        // Create a real host-backed direct filesystem with a kernel file and verify runSynchronized()
        // defers all host file reads to runThreaded(true) (the OC worker thread)!
        File hostFsDir = new File(tempDir, "oc_direct_fs");
        File bootDir = new File(hostFsDir, "boot");
        assertTrue(bootDir.mkdirs());
        byte[] kernelImg = buildUartSpinLinuxImage();
        try (FileOutputStream fos = new FileOutputStream(new File(bootDir, "Image"))) {
            fos.write(kernelImg);
        }

        final AtomicBoolean readCalledDuringSync = new AtomicBoolean(false);
        final AtomicBoolean inSyncPhase = new AtomicBoolean(false);
        DirectHostFileSystem directFs = new DirectHostFileSystem(hostFsDir, inSyncPhase, readCalledDuringSync);

        DirectFsSimEnv env = new DirectFsSimEnv(directFs);
        RiscVArchitecture arch = env.createArch(16 * 1024 * 1024);
        assertTrue(arch.initialize());
        try {
            // Step 1: read EEPROM ("OCLINUX1")
            ExecutionResult r1 = arch.runThreaded(false);
            assertTrue(r1 instanceof ExecutionResult.SynchronizedCall);
            arch.runSynchronized();

            // Step 2: request LINUX_BOOT_SCAN
            ExecutionResult r2 = arch.runThreaded(true);
            assertTrue(r2 instanceof ExecutionResult.SynchronizedCall);

            // Server thread executes runSynchronized(): must NOT read host files!
            inSyncPhase.set(true);
            long syncT0 = System.nanoTime();
            arch.runSynchronized();
            long syncMs = (System.nanoTime() - syncT0) / 1_000_000L;
            inSyncPhase.set(false);

            assertFalse(
                "LINUX_BOOT_SCAN on server thread must NOT perform host directFs file reads",
                readCalledDuringSync.get());
            assertTrue(
                "runSynchronized() boot metadata collection must be < 50 ms, took " + syncMs + " ms",
                syncMs < 50L);

            // OC worker thread completes the host file scan & boots Linux cleanly!
            ExecutionResult r3 = arch.runThreaded(true);
            String r3Desc = (r3 instanceof ExecutionResult.Error)
                ? ("Error(" + ((ExecutionResult.Error) r3).message + ")")
                : String.valueOf(r3);
            assertTrue(
                "Worker thread must complete deferred boot scan into Linux mode, got " + r3Desc,
                arch.isLinuxMode() && r3 instanceof ExecutionResult.Sleep);
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // Helpers & Minimal Simulation Harnesses
    // -------------------------------------------------------------------------

    private static void bootToLinuxMode(RiscVArchitecture arch) {
        ExecutionResult res = arch.runThreaded(false);
        for (int i = 0; i < 10 && !arch.isLinuxMode(); i++) {
            if (res instanceof ExecutionResult.SynchronizedCall) {
                arch.runSynchronized();
                res = arch.runThreaded(true);
            } else {
                res = arch.runThreaded(false);
            }
        }
    }

    private static byte[] buildUartSpinLinuxImage() {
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
        // 64: lui t0, 0x10000 (UART base)
        bb.putInt(64, 0x100002B7);
        // 68: addi t1, x0, 'X'
        bb.putInt(68, 0x05800313);
        // 72: addi t2, x0, 512
        bb.putInt(72, 0x20000393);
        // 76: addi t2, t2, -1
        bb.putInt(76, 0xFFF38393);
        // 80: bne t2, x0, -4
        bb.putInt(80, 0xFE039EE3);
        // 84: sb t1, 0(t0)
        bb.putInt(84, 0x00628023);
        // 88: jal x0, -16 (back to 72)
        bb.putInt(88, 0xFF1FF06F);
        return img;
    }

    private static byte[] buildSimpleMModeLoop() {
        byte[] img = new byte[16];
        ByteBuffer bb = ByteBuffer.wrap(img)
            .order(ByteOrder.LITTLE_ENDIAN);
        // 0: addi t0, t0, 1
        bb.putInt(0, 0x00128293);
        // 4: wfi
        bb.putInt(4, 0x10500073);
        // 8: jal x0, -8
        bb.putInt(8, 0xFF9FF06F);
        return img;
    }

    private static final class SimEnv {

        final byte[] eepromBytes;
        final Queue<Signal> signals = new ConcurrentLinkedQueue<Signal>();
        final Map<String, String> components = Collections.synchronizedMap(new HashMap<String, String>());
        final Machine machine;
        volatile long worldTime = 1L;
        volatile boolean running = true;
        volatile boolean paused;

        SimEnv(byte[] eepromBytes) {
            this.eepromBytes = eepromBytes;
            this.components.put("eeprom-1", "eeprom");
            this.components.put("gpu-1", "gpu");
            this.components.put("screen-1", "screen");

            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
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
                        String name = method.getName();
                        if ("host".equals(name)) {
                            return host;
                        }
                        if ("components".equals(name)) {
                            return components;
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.valueOf(running);
                        }
                        if ("isPaused".equals(name)) {
                            return Boolean.valueOf(paused);
                        }
                        if ("worldTime".equals(name)) {
                            return Long.valueOf(worldTime);
                        }
                        if ("upTime".equals(name)) {
                            return Double.valueOf(worldTime / 20.0);
                        }
                        if ("popSignal".equals(name)) {
                            return signals.poll();
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String mName = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr) && "get".equals(mName)) {
                                return new Object[] { SimEnv.this.eepromBytes };
                            }
                            if ("gpu-1".equals(addr)) {
                                if ("getResolution".equals(mName) || "getViewport".equals(mName)
                                    || "maxResolution".equals(mName)) {
                                    return new Object[] { Integer.valueOf(80), Integer.valueOf(25) };
                                }
                                if ("getScreen".equals(mName)) {
                                    return new Object[] { "screen-1" };
                                }
                                return new Object[] { Boolean.TRUE };
                            }
                        }
                        return null;
                    }
                });
        }

        void pushKeyDown(final int ch, final int code) {
            signals.add(new Signal() {

                @Override
                public String name() {
                    return "key_down";
                }

                @Override
                public Object[] args() {
                    return new Object[] { "kb-1", Integer.valueOf(ch), Integer.valueOf(code) };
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

    private static final class DirectFsSimEnv {

        final DirectHostFileSystem directFs;
        final Map<String, String> components = Collections.synchronizedMap(new HashMap<String, String>());
        final Machine machine;

        DirectFsSimEnv(final DirectHostFileSystem directFs) {
            this.directFs = directFs;
            this.components.put("eeprom-1", "eeprom");
            this.components.put("fs-1", "filesystem");

            final Component fsComp = (Component) Proxy.newProxyInstance(
                Component.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("host".equals(name)) {
                            return directFs;
                        }
                        if ("canBeSeenFrom".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("address".equals(name)) {
                            return "fs-1";
                        }
                        return null;
                    }
                });

            final Network network = (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("node".equals(method.getName()) && args != null
                            && args.length == 1
                            && "fs-1".equals(args[0])) {
                            return fsComp;
                        }
                        return null;
                    }
                });

            final Node selfNode = (Node) Proxy
                .newProxyInstance(Node.class.getClassLoader(), new Class<?>[] { Node.class }, new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("network".equals(method.getName())) {
                            return network;
                        }
                        return null;
                    }
                });

            final MachineHost host = (MachineHost) Proxy.newProxyInstance(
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
                        String name = method.getName();
                        if ("host".equals(name)) {
                            return host;
                        }
                        if ("node".equals(name)) {
                            return selfNode;
                        }
                        if ("components".equals(name)) {
                            return components;
                        }
                        if ("isRunning".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("isPaused".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("worldTime".equals(name)) {
                            return Long.valueOf(1L);
                        }
                        if ("upTime".equals(name)) {
                            return Double.valueOf(0.05);
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String mName = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr) && "get".equals(mName)) {
                                return new Object[] {
                                    RiscVArchitecture.LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII) };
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

    /** Minimal host-backed OC FileSystem recording whether any file I/O occurred during runSynchronized(). */
    public static final class DirectHostFileSystem
        implements li.cil.oc.api.fs.FileSystem, li.cil.oc.api.network.Environment {

        private final File rootDir;
        private final AtomicBoolean inSyncPhase;
        private final AtomicBoolean readCalledDuringSync;
        private final Map<Integer, java.io.RandomAccessFile> openHandles = new HashMap<Integer, java.io.RandomAccessFile>();
        private int nextFd = 1;

        DirectHostFileSystem(File rootDir, AtomicBoolean inSyncPhase, AtomicBoolean readCalledDuringSync) {
            this.rootDir = rootDir;
            this.inSyncPhase = inSyncPhase;
            this.readCalledDuringSync = readCalledDuringSync;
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
        public void onMessage(li.cil.oc.api.network.Message message) {}

        public File root() {
            return rootDir;
        }

        private File resolve(String path) {
            String rel = (path == null) ? "" : (path.startsWith("/") ? path.substring(1) : path);
            return new File(rootDir, rel);
        }

        private void recordIo() {
            if (inSyncPhase.get()) {
                readCalledDuringSync.set(true);
            }
        }

        @Override
        public boolean isReadOnly() {
            return true;
        }

        @Override
        public long spaceTotal() {
            return 0L;
        }

        @Override
        public long spaceUsed() {
            return 0L;
        }

        @Override
        public boolean exists(String path) {
            recordIo();
            return resolve(path).exists();
        }

        @Override
        public long size(String path) {
            recordIo();
            return resolve(path).length();
        }

        @Override
        public boolean isDirectory(String path) {
            recordIo();
            return resolve(path).isDirectory();
        }

        @Override
        public long lastModified(String path) {
            recordIo();
            return resolve(path).lastModified();
        }

        @Override
        public String[] list(String path) {
            recordIo();
            return resolve(path).list();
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
        public int open(String path, Mode mode) throws java.io.FileNotFoundException {
            recordIo();
            int fd = nextFd++;
            openHandles.put(Integer.valueOf(fd), new java.io.RandomAccessFile(resolve(path), "r"));
            return fd;
        }

        @Override
        public Handle getHandle(final int handle) {
            final java.io.RandomAccessFile raf = openHandles.get(Integer.valueOf(handle));
            if (raf == null) {
                return null;
            }
            return new Handle() {

                @Override
                public long position() {
                    try {
                        return raf.getFilePointer();
                    } catch (IOException e) {
                        return 0L;
                    }
                }

                @Override
                public long length() {
                    try {
                        return raf.length();
                    } catch (IOException e) {
                        return 0L;
                    }
                }

                @Override
                public void close() {
                    openHandles.remove(Integer.valueOf(handle));
                    try {
                        raf.close();
                    } catch (IOException ignored) {}
                }

                @Override
                public int read(byte[] into) throws IOException {
                    recordIo();
                    return raf.read(into);
                }

                @Override
                public long seek(long to) throws IOException {
                    raf.seek(to);
                    return raf.getFilePointer();
                }

                @Override
                public void write(byte[] value) throws IOException {
                    throw new IOException("read-only");
                }
            };
        }

        @Override
        public void close() {
            for (java.io.RandomAccessFile raf : openHandles.values()) {
                try {
                    raf.close();
                } catch (IOException ignored) {}
            }
            openHandles.clear();
        }

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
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
