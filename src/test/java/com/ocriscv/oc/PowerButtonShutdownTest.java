package com.ocriscv.oc;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.lang.annotation.Annotation;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.world.World;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.audio.AudioHostChannel;
import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.display.IScreenT4Host;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.net.NetAccessPolicy;
import com.ocriscv.net.UserModeNetStack;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.VirtioBlockDevice;
import com.ocriscv.platform.VirtioMultiportConsoleBase;
import com.ocriscv.platform.VirtioNetDevice;
import com.ocriscv.platform.VirtioOcBridgeDevice;
import com.ocriscv.platform.VirtioSoundDevice;
import com.ocriscv.storage.UefiNvramStore;

import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.Context;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;
import li.cil.oc.api.network.Visibility;

/**
 * End-to-end regression suite verifying zero main-thread hangs, zero AB-BA deadlocks, zero
 * surviving {@code oc-riscv-hart-*} daemon threads, and zero uncaught thread exceptions when
 * powering off Case/Rack RISC-V VMs under OpenComputers's exact
 * {@code synchronized(machine) -> synchronized(machine.state)} lock protocol (RC1–RC5).
 */
public class PowerButtonShutdownTest {

    private static final long RAM_BASE = RamMemory.RAM_BASE;
    private static final int RAM_16M = 16 * 1024 * 1024;
    /** Generous CI margin (target < 50 ms) that still fails deterministically on any 1s-5s deadlock. */
    private static final long MAX_SHUTDOWN_MILLIS = 250L;
    private static final long MAX_SAVE_MILLIS = 250L;

    private File tempDir;
    private File snapshotDir;
    private File nvramDir;

    private boolean savedNativeAccel;
    private boolean savedNativeJit;
    private boolean savedUnlimited;
    private int savedMaxSliceMillis;
    private int savedMaxRamMiB;
    private int savedSmpHarts;
    private boolean savedDecoupled;
    private boolean savedServerTickFlush;
    private int savedUefiBootTimeout;

    private Thread.UncaughtExceptionHandler prevUncaughtHandler;
    private final CopyOnWriteArrayList<Throwable> uncaughtHartExceptions = new CopyOnWriteArrayList<Throwable>();

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_power_button_test")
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
        savedSmpHarts = OcRiscVConfig.smpHarts;
        savedDecoupled = OcRiscVConfig.enableDecoupledVcpuThread;
        savedServerTickFlush = RiscVArchitecture.isServerTickConsoleFlushActive();
        savedUefiBootTimeout = OcRiscVConfig.uefiBootTimeoutSeconds;

        RiscVArchitecture.setServerTickConsoleFlushActive(true);
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = 50;
        OcRiscVConfig.maxRamMiB = 512;
        OcRiscVConfig.smpHarts = 0;
        OcRiscVConfig.enableDecoupledVcpuThread = true;
        OcRiscVConfig.uefiBootTimeoutSeconds = 0;

        uncaughtHartExceptions.clear();
        prevUncaughtHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {

            @Override
            public void uncaughtException(Thread t, Throwable e) {
                if (t != null && t.getName() != null && t.getName()
                    .startsWith("oc-riscv-hart-")) {
                    uncaughtHartExceptions.add(e);
                }
                if (prevUncaughtHandler != null) {
                    prevUncaughtHandler.uncaughtException(t, e);
                }
            }
        });
    }

    @After
    public void tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(prevUncaughtHandler);
        SparseDiskBlockBackend.flushAllCoalescedSyncs();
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
        OcRiscVConfig.smpHarts = savedSmpHarts;
        OcRiscVConfig.enableDecoupledVcpuThread = savedDecoupled;
        OcRiscVConfig.uefiBootTimeoutSeconds = savedUefiBootTimeout;
        deleteDir(tempDir);
    }

    // -------------------------------------------------------------------------
    // Test 1: Tight Heavy CPU TCG-JIT Loop (1-Hart & 4-Hart SMP MTTCG)
    // -------------------------------------------------------------------------

    @Test
    public void testTightHeavyCpuJitLoopShutdown1HartAnd4HartSmp() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        // 1A: 1-Hart tight self-loop + chained-TB arithmetic loop (direct RC3 verification, NO pre-tick)
        runHeavyJitShutdownScenario(1, false);

        // 1B: 1-Hart tight self-loop + chained-TB loop WITH EventPriority.HIGH pre-tick early stop hint (RC4)
        runHeavyJitShutdownScenario(1, true);

        // 1C: 4-Hart SMP MTTCG tight infinite JIT arithmetic/branch loop on ALL 4 harts concurrently
        runHeavyJitShutdownScenario(4, false);
    }

    private void runHeavyJitShutdownScenario(int numHarts, boolean usePreTickHint) throws Exception {
        LockFidelityOcMachine oc = new LockFidelityOcMachine("vm-jit-" + numHarts + "h-" + shortUuid());
        RiscVArchitecture arch = oc.createArch(RAM_16M);
        arch.setSmpHartsForTest(numHarts);
        arch.setDecoupledCpuModeForTest(true);
        assertTrue(arch.initialize());

        try {
            final long codeBase = RAM_BASE + 0x2000L;
            final long secondaryBase = RAM_BASE + 0x3000L;
            final long chainBlockB = RAM_BASE + 0x4000L;
            final long counterBase = RAM_BASE + 0x1_0000L;

            // Secondary / shared heavy loop: tight arithmetic self-loop + chained-TB cross-page bounce!
            Asm workerAsm = new Asm(secondaryBase);
            // a0 = hartId (passed by SBI HSM for secondary, or 0 for hart 0)
            workerAsm.slli(5, 10, 3); // t0 = hartId * 8
            workerAsm.liU32(6, counterBase);
            workerAsm.add(6, 6, 5); // t1 = &counter[hartId]
            workerAsm.liU32(28, chainBlockB); // t3 = chainBlockB
            workerAsm.addi(7, 0, 0); // t2 = acc
            int outerLoop = workerAsm.pc();
            // Inner tight self-loop (64 iterations per outer step)
            workerAsm.addi(29, 0, 64); // t4 = 64
            int innerSelfLoop = workerAsm.pc();
            workerAsm.addi(7, 7, 3);
            workerAsm.xor(7, 7, 29);
            workerAsm.addi(29, 29, -1);
            workerAsm.bne(29, 0, innerSelfLoop);
            // Store progress counter and chain to second code page (exercises chained-TB prologue check!)
            workerAsm.sd(7, 6, 0);
            workerAsm.jalr(1, 28, 0); // call chainBlockB
            workerAsm.jal(0, outerLoop);

            Asm blockBAsm = new Asm(chainBlockB);
            blockBAsm.addi(7, 7, 7);
            blockBAsm.addi(7, 7, 11);
            blockBAsm.jalr(0, 1, 0); // return

            Asm hart0Asm = new Asm(codeBase);
            // Start secondary harts 1..(numHarts-1) via SBI HSM (EID=0x48534D, FID=0)
            for (int h = 1; h < numHarts; h++) {
                hart0Asm.liU32(17, 0x48534DL); // a7 = SBI_EXT_HSM
                hart0Asm.addi(16, 0, 0); // a6 = HART_START
                hart0Asm.addi(10, 0, h); // a0 = hartid
                hart0Asm.liU32(11, secondaryBase); // a1 = start_addr
                hart0Asm.addi(12, 0, h); // a2 = opaque (becomes secondary a1; also set a0=h via opaque below)
                hart0Asm.ecall();
            }
            // Jump hart 0 straight into the same heavy self-loop + chained-TB loop with a0 = 0
            hart0Asm.addi(10, 0, 0);
            hart0Asm.liU32(5, secondaryBase);
            hart0Asm.jalr(0, 5, 0);

            RamMemory ram = arch.getCpu()
                .getRam();
            ram.writeBytes(codeBase, hart0Asm.toBytes(), 0, hart0Asm.toBytes().length);
            ram.writeBytes(secondaryBase, workerAsm.toBytes(), 0, workerAsm.toBytes().length);
            ram.writeBytes(chainBlockB, blockBAsm.toBytes(), 0, blockBAsm.toBytes().length);
            configureSModeLinuxHart0(arch, codeBase);

            ExecutionResult res = arch.runThreaded(false);
            assertTrue(res instanceof ExecutionResult.Sleep);

            // Wait until ALL harts are actively spinning in native TCG-JIT!
            long waitDeadline = System.nanoTime() + 3_000_000_000L;
            boolean allSpinning = false;
            while (System.nanoTime() < waitDeadline) {
                allSpinning = true;
                for (int h = 0; h < numHarts; h++) {
                    if (ram.read64(counterBase + (long) h * 8L) == 0L) {
                        allSpinning = false;
                        break;
                    }
                }
                if (allSpinning) {
                    break;
                }
                Thread.sleep(2L);
            }
            assertTrue("All " + numHarts + " harts must be actively running in TCG-JIT", allSpinning);

            // Power button click + Machine.close() under Real-OC synchronized(machine) -> synchronized(state)!
            long closeMs = oc.powerOffAndCloseUnderOcLocks(arch, usePreTickHint);
            assertTrue(
                "Heavy JIT (" + numHarts
                    + " harts, preTick="
                    + usePreTickHint
                    + ") close() took "
                    + closeMs
                    + " ms (limit "
                    + MAX_SHUTDOWN_MILLIS
                    + " ms)",
                closeMs < MAX_SHUTDOWN_MILLIS);
        } finally {
            if (arch.getCpu() != null) {
                oc.powerOffAndCloseUnderOcLocks(arch, false);
            }
        }

        assertZeroHartThreadsAlive();
        assertZeroUncaughtHartExceptions();
        oc.assertZeroForbiddenHartLockCalls();
    }

    // -------------------------------------------------------------------------
    // Test 2: WFI Idle Hammer (4-Hart & 8-Hart SMP, 20 Back-to-Back Cycles — RC1 Repro)
    // -------------------------------------------------------------------------

    @Test
    public void testWfiIdleHammer4HartAnd8HartSmp20Cycles() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        for (int cycle = 0; cycle < 20; cycle++) {
            int numHarts = (cycle % 2 == 0) ? 4 : 8;
            LockFidelityOcMachine oc = new LockFidelityOcMachine("vm-wfi-c" + cycle + "-" + shortUuid());
            // Attach a bound classic screen + keyboard so drainLinuxSignals -> isAllowedClassicKeyboardSignal is also hammered!
            oc.addMockComponent("scr-classic", "screen", new DummyEnvironment());
            oc.addMockComponent("kbd-classic", "keyboard", new DummyEnvironment());

            RiscVArchitecture arch = oc.createArch(RAM_16M);
            arch.setSmpHartsForTest(numHarts);
            arch.setDecoupledCpuModeForTest(true);
            assertTrue(arch.initialize());

            try {
                final long codeBase = RAM_BASE + 0x2000L;
                final long secondaryWfi = RAM_BASE + 0x3000L;
                final long readyFlags = RAM_BASE + 0x1_0000L;

                // Secondary hart: write readyFlags[hartId] = 1, then hammer WFI loop!
                Asm secAsm = new Asm(secondaryWfi);
                secAsm.slli(5, 10, 3);
                secAsm.liU32(6, readyFlags);
                secAsm.add(6, 6, 5);
                secAsm.addi(7, 0, 1);
                secAsm.sd(7, 6, 0);
                int secLoop = secAsm.pc();
                secAsm.wfi();
                secAsm.jal(0, secLoop);

                // Hart 0: start all secondary harts, mark ready[0]=1, then hammer WFI loop!
                Asm h0Asm = new Asm(codeBase);
                for (int h = 1; h < numHarts; h++) {
                    h0Asm.liU32(17, 0x48534DL);
                    h0Asm.addi(16, 0, 0);
                    h0Asm.addi(10, 0, h);
                    h0Asm.liU32(11, secondaryWfi);
                    h0Asm.addi(12, 0, h);
                    h0Asm.ecall();
                }
                h0Asm.liU32(6, readyFlags);
                h0Asm.addi(7, 0, 1);
                h0Asm.sd(7, 6, 0);
                int h0Loop = h0Asm.pc();
                h0Asm.wfi();
                h0Asm.jal(0, h0Loop);

                RamMemory ram = arch.getCpu()
                    .getRam();
                ram.writeBytes(codeBase, h0Asm.toBytes(), 0, h0Asm.toBytes().length);
                ram.writeBytes(secondaryWfi, secAsm.toBytes(), 0, secAsm.toBytes().length);
                configureSModeLinuxHart0(arch, codeBase);

                // Simulate a bound classic screen + dirty keyboard cache to exercise RC2 keyboard filter on Hart 0
                setBoundClassicScreenForTest(arch, "scr-classic");

                assertTrue(arch.runThreaded(false) instanceof ExecutionResult.Sleep);

                // Wait until all harts have booted and entered WFI
                long deadline = System.nanoTime() + 3_000_000_000L;
                boolean allReady = false;
                while (System.nanoTime() < deadline) {
                    allReady = true;
                    for (int h = 0; h < numHarts; h++) {
                        if (ram.read64(readyFlags + (long) h * 8L) == 0L) {
                            allReady = false;
                            break;
                        }
                    }
                    if (allReady) {
                        break;
                    }
                    Thread.sleep(1L);
                }
                assertTrue("Cycle " + cycle + ": all " + numHarts + " harts must enter WFI", allReady);

                // Queue classic key_down signals right before power-off so Hart 0 processes drainLinuxSignals()
                for (int k = 0; k < 4; k++) {
                    oc.pushSignalDirect("key_down", "kbd-classic", Integer.valueOf('a' + k), Integer.valueOf(30));
                }
                // Let WFI harts cycle across 2 ms WFI_MAX_PARK_NANOS wakes
                Thread.sleep(8L);

                // Trigger power-button stop + close() under Real-OC locks WITHOUT pre-tick hint!
                long closeMs = oc.powerOffAndCloseUnderOcLocks(arch, false);
                assertTrue(
                    "WFI hammer cycle " + cycle
                        + " ("
                        + numHarts
                        + " harts) close() took "
                        + closeMs
                        + " ms (limit "
                        + MAX_SHUTDOWN_MILLIS
                        + " ms)",
                    closeMs < MAX_SHUTDOWN_MILLIS);
            } finally {
                if (arch.getCpu() != null) {
                    oc.powerOffAndCloseUnderOcLocks(arch, false);
                }
            }

            assertZeroHartThreadsAlive();
            assertZeroUncaughtHartExceptions();
            oc.assertZeroForbiddenHartLockCalls();
        }
    }

    // -------------------------------------------------------------------------
    // Test 3: Active Audio + T4 Direct Display + VirtIO-Net + Dirty .svhd Disk (RC5)
    // -------------------------------------------------------------------------

    @Test
    public void testActiveAudioDisplayNetAndDirtySvhdDiskFastShutdownAndReopenIntegrity() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        File svhdFile = new File(tempDir, "dirty_poweroff_test.svhd");
        final long diskSize = 32L * 1024L * 1024L; // 32 MiB sparse disk
        final int numDirtyChunks = 64; // 64 * 64 KiB = 4 MiB dirty cached data!
        SparseDiskBlockBackend disk = new SparseDiskBlockBackend(svhdFile, diskSize, false);
        byte[] writeBuf = new byte[4096];
        for (int c = 0; c < numDirtyChunks; c++) {
            long off = (long) c * (long) SparseDiskBlockBackend.DEFAULT_CHUNK_SIZE;
            Arrays.fill(writeBuf, (byte) ((c * 37 + 11) & 0xFF));
            writeBuf[0] = (byte) (c & 0xFF);
            writeBuf[1] = (byte) 0xA5;
            writeBuf[4095] = (byte) ((c ^ 0x5A) & 0xFF);
            disk.write(off, writeBuf, 0, writeBuf.length);
        }
        assertTrue("Disk must be dirty before power-off", disk.isDirty());

        LockFidelityOcMachine oc = new LockFidelityOcMachine("vm-periph-" + shortUuid());
        RiscVArchitecture arch = oc.createArch(RAM_16M);
        arch.setSmpHartsForTest(2);
        arch.setDecoupledCpuModeForTest(true);
        assertTrue(arch.initialize());

        final ScreenT4DirectSwapchain swapchain = new ScreenT4DirectSwapchain();
        final AudioHostChannel audioChannel = new AudioHostChannel();

        try {
            RamMemory ram = arch.getCpu()
                .getRam();
            PlicDevice plic = getField(arch, "plic", PlicDevice.class);
            PhysicalBus bus = getField(arch, "physicalBus", PhysicalBus.class);

            // 1. Attach dirty .svhd as VirtIO-Blk slot 0
            VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, disk);
            bus.registerDevice(vblk);
            @SuppressWarnings("unchecked")
            List<VirtioBlockDevice> blkList = getField(arch, "virtioBlocks", List.class);
            blkList.add(vblk);

            // 2. Attach active VirtIO-Sound streaming PCM audio
            audioChannel.setPlaybackActive(true);
            short[] pcm = new short[AudioHostChannel.PACKET_FRAME_SAMPLES * 2];
            for (int i = 0; i < pcm.length; i++) {
                pcm[i] = (short) ((i & 1) == 0 ? 1200 : -1200);
            }
            audioChannel.writePlaybackFrames48kStereo(pcm, 0, AudioHostChannel.PACKET_FRAME_SAMPLES);
            VirtioSoundDevice vsnd = new VirtioSoundDevice(ram, plic, audioChannel);
            bus.registerDevice(vsnd);
            setField(arch, "audioHostChannel", audioChannel);
            setField(arch, "virtioSoundDevice", vsnd);

            // 3. Attach active T4 direct display swapchain + dirty framebuffer
            FramebufferDevice fb = new FramebufferDevice(64, 64);
            fb.write32(0x100L, 0x00FF_55AA);
            swapchain.publishFrame(new int[64 * 64], 64, 64, 0, 63);
            assertTrue("Swapchain must be active before power-off", swapchain.isActive());
            TileEntityScreenT4 mockT4 = new TileEntityScreenT4() {

                @Override
                public TileEntityScreenT4 getOrigin() {
                    return this;
                }

                @Override
                public boolean isUnloadedOrInvalid() {
                    return false;
                }

                @Override
                public ScreenT4DirectSwapchain getDirectSwapchain() {
                    return swapchain;
                }

                @Override
                public boolean isDirectSwapchainActive() {
                    return swapchain.isActive();
                }

                @Override
                public void deactivateDirectSwapchain() {
                    swapchain.deactivate();
                }
            };
            setField(arch, "framebuffer", fb);
            setField(arch, "attachedScreenT4", mockT4);
            setField(arch, "activeScreenT4Hosts", Collections.<IScreenT4Host>singletonList(mockT4));
            setField(arch, "activeDirectSwapchains", new ScreenT4DirectSwapchain[] { swapchain });
            setField(arch, "activeDirectBackend", Integer.valueOf(2));

            // 4. Attach active VirtIO-Net + UserModeNetStack
            NetAccessPolicy allowNone = new NetAccessPolicy() {

                @Override
                public boolean isTcpAllowed(InetAddress addr, int port) {
                    return false;
                }

                @Override
                public boolean isUdpAllowed(InetAddress addr, int port) {
                    return false;
                }

                @Override
                public boolean isDnsAllowed(String hostname) {
                    return false;
                }
            };
            UserModeNetStack netStack = new UserModeNetStack(allowNone);
            VirtioNetDevice vnet = new VirtioNetDevice(ram, plic, netStack, netStack.getGuestMac());
            vnet.initLinkUp(true);
            bus.registerDevice(vnet);
            setField(arch, "virtioNet", vnet);

            // Boot 2-hart workload spinning + WFI
            final long codeBase = RAM_BASE + 0x2000L;
            final long secBase = RAM_BASE + 0x3000L;
            final long spinFlag = RAM_BASE + 0x1_0000L;

            Asm secAsm = new Asm(secBase);
            secAsm.liU32(5, spinFlag + 8L);
            secAsm.addi(6, 0, 1);
            secAsm.sd(6, 5, 0);
            int secLoop = secAsm.pc();
            secAsm.wfi();
            secAsm.jal(0, secLoop);

            Asm h0Asm = new Asm(codeBase);
            h0Asm.liU32(17, 0x48534DL);
            h0Asm.addi(16, 0, 0);
            h0Asm.addi(10, 0, 1);
            h0Asm.liU32(11, secBase);
            h0Asm.addi(12, 0, 1);
            h0Asm.ecall();
            h0Asm.liU32(5, spinFlag);
            h0Asm.addi(6, 0, 0);
            int h0Loop = h0Asm.pc();
            h0Asm.addi(6, 6, 1);
            h0Asm.sd(6, 5, 0);
            h0Asm.jal(0, h0Loop);

            ram.writeBytes(codeBase, h0Asm.toBytes(), 0, h0Asm.toBytes().length);
            ram.writeBytes(secBase, secAsm.toBytes(), 0, secAsm.toBytes().length);
            configureSModeLinuxHart0(arch, codeBase);

            assertTrue(arch.runThreaded(false) instanceof ExecutionResult.Sleep);
            long waitEnd = System.nanoTime() + 3_000_000_000L;
            while (System.nanoTime() < waitEnd
                && (ram.read64(spinFlag) == 0L || ram.read64(spinFlag + 8L) == 0L)) {
                Thread.sleep(2L);
            }
            assertTrue("Both harts must be active", ram.read64(spinFlag) > 0L && ram.read64(spinFlag + 8L) > 0L);

            // User power-button stop (!isServerStopping) -> fast non-blocking disk closeAsync + full detach!
            assertFalse(OcRiscVMod.isServerStopping());
            long closeMs = oc.powerOffAndCloseUnderOcLocks(arch, false);
            assertTrue(
                "Active audio+display+net+dirty-disk close() took " + closeMs
                    + " ms (limit "
                    + MAX_SHUTDOWN_MILLIS
                    + " ms)",
                closeMs < MAX_SHUTDOWN_MILLIS);

            assertFalse("T4 direct swapchain must be deactivated on user power-off", swapchain.isActive());
            assertTrue("AudioHostChannel must be closed on power-off", audioChannel.isClosed());
        } finally {
            if (arch.getCpu() != null) {
                oc.powerOffAndCloseUnderOcLocks(arch, false);
            }
        }

        assertZeroHartThreadsAlive();
        assertZeroUncaughtHartExceptions();
        oc.assertZeroForbiddenHartLockCalls();

        // Immediately reopen the EXACT same .svhd file (exercises awaitPendingAsyncClose reopen coordination!)
        SparseDiskBlockBackend reopened = new SparseDiskBlockBackend(svhdFile, diskSize, false);
        try {
            byte[] readBuf = new byte[4096];
            byte[] expected = new byte[4096];
            for (int c = 0; c < numDirtyChunks; c++) {
                long off = (long) c * (long) SparseDiskBlockBackend.DEFAULT_CHUNK_SIZE;
                Arrays.fill(expected, (byte) ((c * 37 + 11) & 0xFF));
                expected[0] = (byte) (c & 0xFF);
                expected[1] = (byte) 0xA5;
                expected[4095] = (byte) ((c ^ 0x5A) & 0xFF);
                reopened.read(off, readBuf, 0, readBuf.length);
                assertArrayEquals("Dirty chunk " + c + " must survive async close + immediate reopen intact", expected,
                    readBuf);
            }
        } finally {
            reopened.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test 4: Active OC World Bridge Concurrent Hammer (Direct Repro of RC2)
    // -------------------------------------------------------------------------

    @Test
    public void testActiveOcWorldBridgeConcurrentHammerShutdown() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        LockFidelityOcMachine oc = new LockFidelityOcMachine("vm-bridge-" + shortUuid());

        final AtomicInteger directStatusCalls = new AtomicInteger(0);
        final AtomicInteger directSignalCallbackAttempts = new AtomicInteger(0);
        final AtomicInteger directSignalServerExecutions = new AtomicInteger(0);
        final AtomicInteger proxyInvokeServerExecutions = new AtomicInteger(0);

        final Map<String, Callback> concreteMethods = new LinkedHashMap<String, Callback>();
        concreteMethods.put("checkStatus", mockCallback(true, false, false, "checkStatus"));
        concreteMethods.put("emitSignal", mockCallback(true, false, false, "emitSignal"));
        final Environment concreteHost = new DummyEnvironment();
        final Component concreteComp = new ConcreteTestComponent("comp-real", "bridge_test", concreteHost,
            concreteMethods) {

            @Override
            public Object[] invoke(String method, Context context, Object... args) {
                if ("checkStatus".equals(method)) {
                    boolean running = context.isRunning();
                    boolean paused = context.isPaused();
                    directStatusCalls.incrementAndGet();
                    return new Object[] { Boolean.valueOf(running), Boolean.valueOf(paused) };
                }
                if ("emitSignal".equals(method)) {
                    directSignalCallbackAttempts.incrementAndGet();
                    // On direct off-thread BridgeContext, context.signal() throws LimitReachedException ->
                    // deferred cleanly to server thread without EVER locking machine.state on a hart thread!
                    boolean ok = context.signal("from_direct_cb", Integer.valueOf(42));
                    directSignalServerExecutions.incrementAndGet();
                    return new Object[] { Boolean.valueOf(ok) };
                }
                throw new IllegalArgumentException("unknown method: " + method);
            }
        };
        oc.addConcreteComponent("comp-real", "bridge_test", concreteComp, concreteHost, concreteMethods);

        final Map<String, Callback> proxyMethods = new LinkedHashMap<String, Callback>();
        proxyMethods.put("pingProxy", mockCallback(true, false, false, "pingProxy"));
        final Environment proxyHost = new DummyEnvironment();
        oc.addProxyComponent("comp-proxy", "proxy_test", proxyHost, proxyMethods, new ProxyInvokeHandler() {

            @Override
            public Object[] handle(String method, Object[] args) {
                proxyInvokeServerExecutions.incrementAndGet();
                return new Object[] { "proxy-ok" };
            }
        });

        RiscVArchitecture arch = oc.createArch(RAM_16M);
        arch.setSmpHartsForTest(1);
        arch.setDecoupledCpuModeForTest(true);
        assertTrue(arch.initialize());

        try {
            RamMemory ram = arch.getCpu()
                .getRam();
            PlicDevice plic = getField(arch, "plic", PlicDevice.class);
            PhysicalBus bus = getField(arch, "physicalBus", PhysicalBus.class);

            Method createHost = RiscVArchitecture.class.getDeclaredMethod("createOcBridgeHost");
            createHost.setAccessible(true);
            VirtioOcBridgeDevice.BridgeHost bhost = (VirtioOcBridgeDevice.BridgeHost) createHost.invoke(arch);
            VirtioOcBridgeDevice bridge = new VirtioOcBridgeDevice(ram, plic, bhost);
            bridge.setInitialPortAvailable(true);
            setField(arch, "virtioOcBridge", bridge);
            bus.registerDevice(bridge);

            // Prepare VirtIO-Console queues in guest RAM + open port 0
            final long qBase = RAM_BASE + 0x10_0000L;
            final long qPortRxDesc = qBase + 0x0000L;
            final long qPortTxDesc = qBase + 0x2000L;
            final long qCtrlRxDesc = qBase + 0x4000L;
            final long qCtrlTxDesc = qBase + 0x6000L;
            final long ctrlTxBuf = qBase + 0x8000L;
            final long ctrlRxBuf = qBase + 0x9000L;
            final long portRxBuf = qBase + 0xA000L;

            setupVirtQueue(ram, bridge, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qPortRxDesc, 16);
            setupVirtQueue(ram, bridge, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qPortTxDesc, 16);
            setupVirtQueue(ram, bridge, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qCtrlRxDesc, 4);
            setupVirtQueue(ram, bridge, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qCtrlTxDesc, 4);
            postWritableDesc(ram, qCtrlRxDesc, 4, 0, ctrlRxBuf, 256);
            for (int i = 0; i < 16; i++) {
                postWritableDesc(ram, qPortRxDesc, 16, i, portRxBuf + (long) i * 256L, 256);
            }
            bridge.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
            bridge.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);

            // Send DEVICE_READY + PORT_READY + PORT_OPEN=1 on control queue
            int ctrlIdx = 0;
            ctrlIdx = sendCtrlMsg(ram, bridge, qCtrlTxDesc, 4, ctrlTxBuf, ctrlIdx, 0, 0, 1);
            ctrlIdx = sendCtrlMsg(ram, bridge, qCtrlTxDesc, 4, ctrlTxBuf, ctrlIdx, 0, 3, 1);
            sendCtrlMsg(ram, bridge, qCtrlTxDesc, 4, ctrlTxBuf, ctrlIdx, 0, 6, 1);
            assertTrue("Bridge port 0 must be open", bridge.isGuestPortOpen());

            // Pre-encode 4 OCB1 request frames in guest RAM:
            // Frame 0: OP_COMPONENT_INVOKE("comp-real", "checkStatus") -> lock-free BridgeContext isRunning/isPaused
            // Frame 1: OP_COMPONENT_INVOKE("comp-real", "emitSignal")  -> direct BridgeContext.signal -> deferred!
            // Frame 2: OP_SIGNAL_PUSH("guest_push", [123])             -> queued to server thread!
            // Frame 3: OP_COMPONENT_INVOKE("comp-proxy", "pingProxy")  -> Proxy fallback -> deferred!
            byte[] f0 = VirtioOcBridgeDevice.buildRequestFrame(
                VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                1,
                OcValueCodec.encodeTuple(new Object[] { "comp-real", "checkStatus", new Object[0] }, null));
            byte[] f1 = VirtioOcBridgeDevice.buildRequestFrame(
                VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                2,
                OcValueCodec.encodeTuple(new Object[] { "comp-real", "emitSignal", new Object[0] }, null));
            byte[] f2 = VirtioOcBridgeDevice.buildRequestFrame(
                VirtioOcBridgeDevice.OP_SIGNAL_PUSH,
                3,
                OcValueCodec.encodeTuple(new Object[] { "guest_push", new Object[] { Integer.valueOf(123) } }, null));
            byte[] f3 = VirtioOcBridgeDevice.buildRequestFrame(
                VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                4,
                OcValueCodec.encodeTuple(new Object[] { "comp-proxy", "pingProxy", new Object[0] }, null));

            // Concatenate all 4 frames into a single guest TX buffer so every MMIO notify executes all 4 on Hart 0!
            byte[] batchFrames = new byte[f0.length + f1.length + f2.length + f3.length];
            int pos = 0;
            System.arraycopy(f0, 0, batchFrames, pos, f0.length);
            pos += f0.length;
            System.arraycopy(f1, 0, batchFrames, pos, f1.length);
            pos += f1.length;
            System.arraycopy(f2, 0, batchFrames, pos, f2.length);
            pos += f2.length;
            System.arraycopy(f3, 0, batchFrames, pos, f3.length);

            final long txBufAddr = qBase + 0x1_0000L;
            ram.writeBytes(txBufAddr, batchFrames, 0, batchFrames.length);
            // Pre-populate TX ring descriptors 0..15 all pointing to batchFrames!
            final long txAvailAddr = qPortTxDesc + 16L * 16L;
            for (int d = 0; d < 16; d++) {
                long dOff = qPortTxDesc + (long) d * 16L;
                ram.write64(dOff, txBufAddr);
                ram.write32(dOff + 8L, batchFrames.length);
                ram.write16(dOff + 12L, 0);
                ram.write16(dOff + 14L, 0);
                ram.write16(txAvailAddr + 4L + (long) d * 2L, d);
            }

            // Guest RISC-V code on Hart 0: continuously advances TX avail.idx and kicks REG_QUEUE_NOTIFY(QUEUE_PORT0_TX)!
            // Also recycles RX avail.idx so RX queue stays drained.
            final long codeBase = RAM_BASE + 0x2000L;
            final long iterCounter = RAM_BASE + 0x1_2000L;
            final long rxAvailAddr = qPortRxDesc + 16L * 16L;
            Asm asm = new Asm(codeBase);
            asm.liU32(5, txAvailAddr + 2L); // t0 = &txAvail.idx
            asm.liU32(6, VirtioOcBridgeDevice.BASE_ADDR + VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY); // t1 = notify
            asm.liU32(7, iterCounter); // t2 = &iterCounter
            asm.liU32(28, rxAvailAddr + 2L); // t3 = &rxAvail.idx
            asm.addi(29, 0, 1); // t4 = availIdx (1, 2, 3...)
            asm.addi(30, 0, 16); // t5 = rxAvailIdx (starts at 16)
            asm.addi(31, 0, VirtioMultiportConsoleBase.QUEUE_PORT0_TX); // t6 = 1
            int hammerLoop = asm.pc();
            asm.sh(29, 5, 0); // txAvail.idx = t4
            asm.sw(31, 6, 0); // MMIO notify QUEUE_PORT0_TX -> Hart 0 runs all 4 RPCs!
            asm.addi(29, 29, 1);
            asm.addi(30, 30, 4);
            asm.sh(30, 28, 0); // advance rxAvail.idx
            asm.sw(0, 6, 0); // MMIO notify QUEUE_PORT0_RX
            asm.sd(29, 7, 0); // store iteration count
            asm.jal(0, hammerLoop);

            ram.writeBytes(codeBase, asm.toBytes(), 0, asm.toBytes().length);
            configureSModeLinuxHart0(arch, codeBase);

            assertTrue(arch.runThreaded(false) instanceof ExecutionResult.Sleep);

            // Phase A: Let Hart 0 hammer bridge + drain server calls once to verify deferred calls execute on server thread!
            long waitEnd = System.nanoTime() + 3_000_000_000L;
            while (System.nanoTime() < waitEnd
                && (directStatusCalls.get() < 5 || bridge.getPendingServerCallCount() == 0)) {
                Thread.sleep(2L);
            }
            assertTrue("Direct lock-free checkStatus must execute on Hart 0", directStatusCalls.get() >= 5);
            assertTrue(
                "Direct emitSignal must have attempted off-thread and deferred cleanly",
                directSignalCallbackAttempts.get() >= 1);
            assertTrue("Bridge must have queued server-thread calls", bridge.getPendingServerCallCount() >= 1);

            // Drain on server thread -> OP_SIGNAL_PUSH, deferred emitSignal, and deferred proxy call execute cleanly!
            int drained = bridge.drainServerThreadCalls(32, 0L, false);
            assertTrue("Server thread drain must execute deferred bridge calls", drained >= 3);
            assertTrue("OP_SIGNAL_PUSH must deliver signal on server thread", oc.pushedSignals.size() >= 1);
            assertTrue(
                "Deferred BridgeContext.signal() callback must succeed on server thread",
                directSignalServerExecutions.get() >= 1);
            assertTrue(
                "Deferred Proxy component invoke must succeed on server thread",
                proxyInvokeServerExecutions.get() >= 1);

            // Phase B: Let Hart 0 hammer bridge continuously, then click power-off under Real-OC locks!
            Thread.sleep(10L);
            long closeMs = oc.powerOffAndCloseUnderOcLocks(arch, false);
            assertTrue(
                "Active OC World Bridge hammer close() took " + closeMs
                    + " ms (limit "
                    + MAX_SHUTDOWN_MILLIS
                    + " ms)",
                closeMs < MAX_SHUTDOWN_MILLIS);
        } finally {
            if (arch.getCpu() != null) {
                oc.powerOffAndCloseUnderOcLocks(arch, false);
            }
        }

        assertZeroHartThreadsAlive();
        assertZeroUncaughtHartExceptions();
        oc.assertZeroForbiddenHartLockCalls();
    }

    // -------------------------------------------------------------------------
    // Test 5: Machine.save() (pauseAllHarts()) Under OC Locks + Active SMP RFENCE
    // -------------------------------------------------------------------------

    @Test
    public void testMachineSavePauseAllHartsUnderOcLocksWithActiveSmpRfence() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        LockFidelityOcMachine oc = new LockFidelityOcMachine("vm-save-rfence-" + shortUuid());
        RiscVArchitecture arch = oc.createArch(RAM_16M);
        arch.setSmpHartsForTest(4);
        arch.setDecoupledCpuModeForTest(true);
        assertTrue(arch.initialize());

        try {
            final long codeBase = RAM_BASE + 0x2000L;
            final long rfenceWorkerBase = RAM_BASE + 0x3000L;
            final long wfiWorkerBase = RAM_BASE + 0x4000L;
            final long progressBase = RAM_BASE + 0x1_0000L;

            // Hart 1: hammers SBI_REMOTE_SFENCE_VMA (EID=0x52464E43, FID=1) targeting all 4 harts!
            Asm rfAsm = new Asm(rfenceWorkerBase);
            rfAsm.liU32(5, progressBase + 8L); // &rfenceCount[1]
            rfAsm.addi(6, 0, 0);
            int rfLoop = rfAsm.pc();
            rfAsm.liU32(17, 0x5246_4E43L); // SBI_EXT_RFNC
            rfAsm.addi(16, 0, 1); // SBI_EXT_RFNC_REMOTE_SFENCE_VMA
            rfAsm.addi(10, 0, 0xF); // hart_mask = all 4 harts
            rfAsm.addi(11, 0, 0); // hart_mask_base = 0
            rfAsm.addi(12, 0, 0); // start_addr = 0
            rfAsm.addi(13, 0, -1); // size = -1 (full)
            rfAsm.ecall();
            rfAsm.addi(6, 6, 1);
            rfAsm.sd(6, 5, 0);
            rfAsm.jal(0, rfLoop);

            // Harts 2 & 3: mix arithmetic + WFI so pauseAllHarts hits both WFI-parked & spinning harts!
            Asm wfiAsm = new Asm(wfiWorkerBase);
            wfiAsm.slli(5, 10, 3);
            wfiAsm.liU32(6, progressBase);
            wfiAsm.add(6, 6, 5);
            wfiAsm.addi(7, 0, 0);
            int wfiLoop = wfiAsm.pc();
            wfiAsm.addi(7, 7, 1);
            wfiAsm.sd(7, 6, 0);
            wfiAsm.wfi();
            wfiAsm.jal(0, wfiLoop);

            // Hart 0: starts Harts 1, 2, 3 then ALSO hammers SBI_REMOTE_SFENCE_VMA continuously!
            Asm h0Asm = new Asm(codeBase);
            // Hart 1 -> rfenceWorkerBase
            h0Asm.liU32(17, 0x48534DL);
            h0Asm.addi(16, 0, 0);
            h0Asm.addi(10, 0, 1);
            h0Asm.liU32(11, rfenceWorkerBase);
            h0Asm.addi(12, 0, 1);
            h0Asm.ecall();
            // Harts 2 & 3 -> wfiWorkerBase
            for (int h = 2; h < 4; h++) {
                h0Asm.liU32(17, 0x48534DL);
                h0Asm.addi(16, 0, 0);
                h0Asm.addi(10, 0, h);
                h0Asm.liU32(11, wfiWorkerBase);
                h0Asm.addi(12, 0, h);
                h0Asm.ecall();
            }
            h0Asm.liU32(5, progressBase); // &rfenceCount[0]
            h0Asm.addi(6, 0, 0);
            int h0RfLoop = h0Asm.pc();
            h0Asm.liU32(17, 0x5246_4E43L);
            h0Asm.addi(16, 0, 1);
            h0Asm.addi(10, 0, 0xF);
            h0Asm.addi(11, 0, 0);
            h0Asm.addi(12, 0, 0);
            h0Asm.addi(13, 0, -1);
            h0Asm.ecall();
            h0Asm.addi(6, 6, 1);
            h0Asm.sd(6, 5, 0);
            h0Asm.jal(0, h0RfLoop);

            RamMemory ram = arch.getCpu()
                .getRam();
            ram.writeBytes(codeBase, h0Asm.toBytes(), 0, h0Asm.toBytes().length);
            ram.writeBytes(rfenceWorkerBase, rfAsm.toBytes(), 0, rfAsm.toBytes().length);
            ram.writeBytes(wfiWorkerBase, wfiAsm.toBytes(), 0, wfiAsm.toBytes().length);
            configureSModeLinuxHart0(arch, codeBase);

            assertTrue(arch.runThreaded(false) instanceof ExecutionResult.Sleep);

            // Wait until all 4 harts are actively executing RFENCE / WFI!
            long waitEnd = System.nanoTime() + 3_000_000_000L;
            while (System.nanoTime() < waitEnd
                && (ram.read64(progressBase) < 5L || ram.read64(progressBase + 8L) < 5L
                    || ram.read64(progressBase + 16L) == 0L
                    || ram.read64(progressBase + 24L) == 0L)) {
                Thread.sleep(2L);
            }
            assertTrue("Hart 0 RFENCE loop must be running", ram.read64(progressBase) >= 5L);
            assertTrue("Hart 1 RFENCE loop must be running", ram.read64(progressBase + 8L) >= 5L);

            // Run 10 back-to-back Machine.save() (pauseAllHarts -> resumeAllHarts) under Real-OC locks!
            for (int s = 0; s < 10; s++) {
                long beforeCount = ram.read64(progressBase);
                long saveMs = oc.saveUnderOcLocks(arch, new NBTTagCompound());
                assertTrue(
                    "Save cycle " + s + " under OC locks + active SMP RFENCE took " + saveMs
                        + " ms (limit "
                        + MAX_SAVE_MILLIS
                        + " ms)",
                    saveMs < MAX_SAVE_MILLIS);
                // Verify harts cleanly resumed and continued executing RFENCEs after save()!
                long resumeEnd = System.nanoTime() + 2_000_000_000L;
                while (System.nanoTime() < resumeEnd && ram.read64(progressBase) <= beforeCount) {
                    Thread.sleep(1L);
                }
                assertTrue(
                    "Harts must resume RFENCE progress after save cycle " + s,
                    ram.read64(progressBase) > beforeCount);
            }

            long closeMs = oc.powerOffAndCloseUnderOcLocks(arch, false);
            assertTrue(
                "Final close() after SMP RFENCE + save stress took " + closeMs
                    + " ms (limit "
                    + MAX_SHUTDOWN_MILLIS
                    + " ms)",
                closeMs < MAX_SHUTDOWN_MILLIS);
        } finally {
            if (arch.getCpu() != null) {
                oc.powerOffAndCloseUnderOcLocks(arch, false);
            }
        }

        assertZeroHartThreadsAlive();
        assertZeroUncaughtHartExceptions();
        oc.assertZeroForbiddenHartLockCalls();
    }

    // -------------------------------------------------------------------------
    // Test 6: Rapid Power-Off -> Immediate Power-On Reboot Stress (10x Cycles)
    // -------------------------------------------------------------------------

    @Test
    public void testRapidPowerOffImmediatePowerOnRebootStress10Cycles() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        File sharedSvhd = new File(tempDir, "rapid_reboot_stress.svhd");
        final long diskSize = 8L * 1024L * 1024L;

        LockFidelityOcMachine oc = new LockFidelityOcMachine("vm-reboot-" + shortUuid());
        RiscVArchitecture arch = oc.createArch(RAM_16M);
        arch.setSmpHartsForTest(4);
        arch.setDecoupledCpuModeForTest(true);

        byte[] readSector = new byte[512];
        byte[] writeSector = new byte[512];

        for (int cycle = 0; cycle < 10; cycle++) {
            oc.startUnderOcLock();
            assertTrue("Cycle " + cycle + " initialize() must succeed", arch.initialize());
            try {
                // Reopen the EXACT same .svhd file immediately after the previous cycle's closeAsync()!
                SparseDiskBlockBackend disk = new SparseDiskBlockBackend(sharedSvhd, diskSize, false);
                if (cycle > 0) {
                    disk.read(0L, readSector, 0, 512);
                    assertEquals(
                        "Previous cycle's marker must persist across rapid power-off -> power-on",
                        (byte) (0x30 + cycle - 1),
                        readSector[0]);
                    assertEquals((byte) 0xCC, readSector[511]);
                }
                Arrays.fill(writeSector, (byte) (0x30 + cycle));
                writeSector[511] = (byte) 0xCC;
                disk.write(0L, writeSector, 0, 512);

                RamMemory ram = arch.getCpu()
                    .getRam();
                PlicDevice plic = getField(arch, "plic", PlicDevice.class);
                PhysicalBus bus = getField(arch, "physicalBus", PhysicalBus.class);
                VirtioBlockDevice vblk = new VirtioBlockDevice(0, ram, plic, disk);
                bus.registerDevice(vblk);
                @SuppressWarnings("unchecked")
                List<VirtioBlockDevice> blkList = getField(arch, "virtioBlocks", List.class);
                blkList.add(vblk);

                final long codeBase = RAM_BASE + 0x2000L;
                final long secBase = RAM_BASE + 0x3000L;
                final long counterBase = RAM_BASE + 0x1_0000L;

                Asm secAsm = new Asm(secBase);
                secAsm.slli(5, 10, 3);
                secAsm.liU32(6, counterBase);
                secAsm.add(6, 6, 5);
                secAsm.addi(7, 0, 0);
                int secLoop = secAsm.pc();
                secAsm.addi(7, 7, 1);
                secAsm.sd(7, 6, 0);
                secAsm.wfi();
                secAsm.jal(0, secLoop);

                Asm h0Asm = new Asm(codeBase);
                for (int h = 1; h < 4; h++) {
                    h0Asm.liU32(17, 0x48534DL);
                    h0Asm.addi(16, 0, 0);
                    h0Asm.addi(10, 0, h);
                    h0Asm.liU32(11, secBase);
                    h0Asm.addi(12, 0, h);
                    h0Asm.ecall();
                }
                h0Asm.liU32(6, counterBase);
                h0Asm.addi(7, 0, 0);
                int h0Loop = h0Asm.pc();
                h0Asm.addi(7, 7, 1);
                h0Asm.sd(7, 6, 0);
                h0Asm.jal(0, h0Loop);

                ram.writeBytes(codeBase, h0Asm.toBytes(), 0, h0Asm.toBytes().length);
                ram.writeBytes(secBase, secAsm.toBytes(), 0, secAsm.toBytes().length);
                configureSModeLinuxHart0(arch, codeBase);

                assertTrue(arch.runThreaded(false) instanceof ExecutionResult.Sleep);

                long waitEnd = System.nanoTime() + 3_000_000_000L;
                boolean allUp = false;
                while (System.nanoTime() < waitEnd) {
                    allUp = true;
                    for (int h = 0; h < 4; h++) {
                        if (ram.read64(counterBase + (long) h * 8L) == 0L) {
                            allUp = false;
                            break;
                        }
                    }
                    if (allUp) {
                        break;
                    }
                    Thread.sleep(1L);
                }
                assertTrue("Cycle " + cycle + ": all 4 harts must start cleanly on reboot", allUp);

                // Rapid power-off under Real-OC locks, immediately looping into next cycle's power-on!
                long closeMs = oc.powerOffAndCloseUnderOcLocks(arch, (cycle % 2) == 1);
                assertTrue(
                    "Rapid reboot cycle " + cycle + " close() took " + closeMs
                        + " ms (limit "
                        + MAX_SHUTDOWN_MILLIS
                        + " ms)",
                    closeMs < MAX_SHUTDOWN_MILLIS);
            } finally {
                if (arch.getCpu() != null) {
                    oc.powerOffAndCloseUnderOcLocks(arch, false);
                }
            }

            assertZeroHartThreadsAlive();
            assertZeroUncaughtHartExceptions();
            oc.assertZeroForbiddenHartLockCalls();
        }

        // Final integrity check on the last cycle's marker
        SparseDiskBlockBackend finalCheck = new SparseDiskBlockBackend(sharedSvhd, diskSize, true);
        try {
            finalCheck.read(0L, readSector, 0, 512);
            assertEquals((byte) (0x30 + 9), readSector[0]);
            assertEquals((byte) 0xCC, readSector[511]);
        } finally {
            finalCheck.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test 7: Concrete OC Machine / MachineHost @Callback(direct = true) isRunning() Hammer
    // -------------------------------------------------------------------------

    @Test
    public void testConcreteMachineAndMachineHostDirectIsRunningConcurrentShutdown() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        final LockFidelityOcMachine oc = new LockFidelityOcMachine("vm-concrete-mach-" + shortUuid());

        final AtomicInteger machineIsRunningServerCalls = new AtomicInteger(0);
        final AtomicInteger machineHostIsRunningServerCalls = new AtomicInteger(0);

        // 1. Non-Proxy concrete Component matching real OC Machine.node() (type="computer", host()=Machine)
        // whose @Callback(direct = true) isRunning() directly locks synchronized(machine.state), bypassing Context!
        final Map<String, Callback> computerMethods = new LinkedHashMap<String, Callback>();
        computerMethods.put("isRunning", mockCallback(true, false, false, "isRunning"));
        final Component concreteMachineComp = new ConcreteTestComponent(oc.machineUuid, "computer", oc.machine,
            oc.network, computerMethods) {

            @Override
            public Object[] invoke(String method, Context context, Object... args) {
                if ("isRunning".equals(method)) {
                    boolean running = oc.machine.isRunning();
                    machineIsRunningServerCalls.incrementAndGet();
                    return new Object[] { Boolean.valueOf(running) };
                }
                throw new IllegalArgumentException("unknown method: " + method);
            }
        };
        assertFalse(
            "Concrete Machine component must not be a Java Proxy",
            Proxy.isProxyClass(concreteMachineComp.getClass()));
        assertTrue("Concrete Machine component host must implement Machine", concreteMachineComp.host() instanceof Machine);
        oc.setConcreteMachineComponent(concreteMachineComp, computerMethods);

        // 2. Non-Proxy concrete Component matching real OC Microcontroller / RobotProxy (host() instanceof MachineHost)
        // whose @Callback(direct = true) isRunning() directly locks synchronized(state), bypassing Context!
        final String mcuAddr = "mcu-peer-" + shortUuid();
        final Map<String, Callback> mcuMethods = new LinkedHashMap<String, Callback>();
        mcuMethods.put("isRunning", mockCallback(true, false, false, "isRunning"));
        final ConcreteMachineHostEnv mcuHost = new ConcreteMachineHostEnv(oc.machine);
        final Component concreteMcuComp = new ConcreteTestComponent(mcuAddr, "microcontroller", mcuHost, oc.network,
            mcuMethods) {

            @Override
            public Object[] invoke(String method, Context context, Object... args) {
                if ("isRunning".equals(method)) {
                    oc.recordIfCalledFromHartThread("microcontroller.isRunning");
                    boolean running;
                    synchronized (oc.stateMonitor) {
                        running = oc.state != LockFidelityOcMachine.STATE_STOPPED
                            && oc.state != LockFidelityOcMachine.STATE_STOPPING;
                    }
                    machineHostIsRunningServerCalls.incrementAndGet();
                    return new Object[] { Boolean.valueOf(running) };
                }
                throw new IllegalArgumentException("unknown method: " + method);
            }
        };
        assertFalse(
            "Concrete MachineHost component must not be a Java Proxy",
            Proxy.isProxyClass(concreteMcuComp.getClass()));
        assertTrue(
            "Concrete MachineHost component host must implement MachineHost",
            concreteMcuComp.host() instanceof MachineHost);
        oc.addConcreteComponent(mcuAddr, "microcontroller", concreteMcuComp, mcuHost, mcuMethods);

        RiscVArchitecture arch = oc.createArch(RAM_16M);
        arch.setSmpHartsForTest(1);
        arch.setDecoupledCpuModeForTest(true);
        assertTrue(arch.initialize());

        try {
            RamMemory ram = arch.getCpu()
                .getRam();
            PlicDevice plic = getField(arch, "plic", PlicDevice.class);
            PhysicalBus bus = getField(arch, "physicalBus", PhysicalBus.class);

            Method createHost = RiscVArchitecture.class.getDeclaredMethod("createOcBridgeHost");
            createHost.setAccessible(true);
            VirtioOcBridgeDevice.BridgeHost bhost = (VirtioOcBridgeDevice.BridgeHost) createHost.invoke(arch);
            VirtioOcBridgeDevice bridge = new VirtioOcBridgeDevice(ram, plic, bhost);
            bridge.setInitialPortAvailable(true);
            setField(arch, "virtioOcBridge", bridge);
            bus.registerDevice(bridge);

            // Set up VirtIO-Console queues + open port 0
            final long qBase = RAM_BASE + 0x10_0000L;
            final long qPortRxDesc = qBase + 0x0000L;
            final long qPortTxDesc = qBase + 0x2000L;
            final long qCtrlRxDesc = qBase + 0x4000L;
            final long qCtrlTxDesc = qBase + 0x6000L;
            final long ctrlTxBuf = qBase + 0x8000L;
            final long ctrlRxBuf = qBase + 0x9000L;
            final long portRxBuf = qBase + 0xA000L;

            setupVirtQueue(ram, bridge, VirtioMultiportConsoleBase.QUEUE_PORT0_RX, qPortRxDesc, 16);
            setupVirtQueue(ram, bridge, VirtioMultiportConsoleBase.QUEUE_PORT0_TX, qPortTxDesc, 16);
            setupVirtQueue(ram, bridge, VirtioMultiportConsoleBase.QUEUE_CTRL_RX, qCtrlRxDesc, 4);
            setupVirtQueue(ram, bridge, VirtioMultiportConsoleBase.QUEUE_CTRL_TX, qCtrlTxDesc, 4);
            postWritableDesc(ram, qCtrlRxDesc, 4, 0, ctrlRxBuf, 256);
            for (int i = 0; i < 16; i++) {
                postWritableDesc(ram, qPortRxDesc, 16, i, portRxBuf + (long) i * 256L, 256);
            }
            bridge.write32(VirtioMultiportConsoleBase.REG_STATUS, VirtioMultiportConsoleBase.VIRTIO_CONFIG_S_DRIVER_OK);
            bridge.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_RX);

            int ctrlIdx = 0;
            ctrlIdx = sendCtrlMsg(ram, bridge, qCtrlTxDesc, 4, ctrlTxBuf, ctrlIdx, 0, 0, 1);
            ctrlIdx = sendCtrlMsg(ram, bridge, qCtrlTxDesc, 4, ctrlTxBuf, ctrlIdx, 0, 3, 1);
            sendCtrlMsg(ram, bridge, qCtrlTxDesc, 4, ctrlTxBuf, ctrlIdx, 0, 6, 1);
            assertTrue("Bridge port 0 must be open", bridge.isGuestPortOpen());

            // Pre-encode BOTH concrete Machine & MachineHost @Callback(direct = true) isRunning() requests
            byte[] fComputer = VirtioOcBridgeDevice.buildRequestFrame(
                VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                1,
                OcValueCodec.encodeTuple(new Object[] { oc.machineUuid, "isRunning", new Object[0] }, null));
            byte[] fMcu = VirtioOcBridgeDevice.buildRequestFrame(
                VirtioOcBridgeDevice.OP_COMPONENT_INVOKE,
                2,
                OcValueCodec.encodeTuple(new Object[] { mcuAddr, "isRunning", new Object[0] }, null));
            byte[] batchFrames = new byte[fComputer.length + fMcu.length];
            System.arraycopy(fComputer, 0, batchFrames, 0, fComputer.length);
            System.arraycopy(fMcu, 0, batchFrames, fComputer.length, fMcu.length);

            final long txBufAddr = qBase + 0x1_0000L;
            ram.writeBytes(txBufAddr, batchFrames, 0, batchFrames.length);
            final long txAvailAddr = qPortTxDesc + 16L * 16L;
            for (int d = 0; d < 16; d++) {
                long dOff = qPortTxDesc + (long) d * 16L;
                ram.write64(dOff, txBufAddr);
                ram.write32(dOff + 8L, batchFrames.length);
                ram.write16(dOff + 12L, 0);
                ram.write16(dOff + 14L, 0);
                ram.write16(txAvailAddr + 4L + (long) d * 2L, d);
            }

            // Guest RISC-V code on Hart 0: continuously hammers OP_COMPONENT_INVOKE(computer/mcu, "isRunning")!
            final long codeBase = RAM_BASE + 0x2000L;
            final long iterCounter = RAM_BASE + 0x1_2000L;
            final long rxAvailAddr = qPortRxDesc + 16L * 16L;
            Asm asm = new Asm(codeBase);
            asm.liU32(5, txAvailAddr + 2L);
            asm.liU32(6, VirtioOcBridgeDevice.BASE_ADDR + VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY);
            asm.liU32(7, iterCounter);
            asm.liU32(28, rxAvailAddr + 2L);
            asm.addi(29, 0, 1);
            asm.addi(30, 0, 16);
            asm.addi(31, 0, VirtioMultiportConsoleBase.QUEUE_PORT0_TX);
            int hammerLoop = asm.pc();
            asm.sh(29, 5, 0);
            asm.sw(31, 6, 0);
            asm.addi(29, 29, 1);
            asm.addi(30, 30, 2);
            asm.sh(30, 28, 0);
            asm.sw(0, 6, 0);
            asm.sd(29, 7, 0);
            asm.jal(0, hammerLoop);

            ram.writeBytes(codeBase, asm.toBytes(), 0, asm.toBytes().length);
            configureSModeLinuxHart0(arch, codeBase);

            assertTrue(arch.runThreaded(false) instanceof ExecutionResult.Sleep);

            // Phase A: Verify concrete Machine & MachineHost direct invokes defer via LimitReachedException on Hart 0!
            long waitEnd = System.nanoTime() + 3_000_000_000L;
            while (System.nanoTime() < waitEnd
                && (bridge.getLimitRetries() < 8L || bridge.getPendingServerCallCount() < 2)) {
                Thread.sleep(2L);
            }
            assertTrue(
                "Hart 0 must defer concrete Machine/MachineHost direct callbacks via LimitReachedException",
                bridge.getLimitRetries() >= 8L);
            assertEquals(
                "Concrete Machine/MachineHost callbacks must NEVER run directly on a hart daemon thread",
                0L,
                bridge.getDirectCalls());
            assertEquals(0, machineIsRunningServerCalls.get());
            assertEquals(0, machineHostIsRunningServerCalls.get());
            oc.assertZeroForbiddenHartLockCalls();

            // Drain deferred calls on server thread -> BOTH computer.isRunning and mcu.isRunning succeed cleanly!
            int drained = bridge.drainServerThreadCalls(32, 0L, false);
            assertTrue("Server thread drain must execute deferred computer/mcu isRunning calls", drained >= 2);
            assertTrue("Deferred concrete Machine.isRunning must execute on server thread",
                machineIsRunningServerCalls.get() >= 1);
            assertTrue("Deferred concrete MachineHost.isRunning must execute on server thread",
                machineHostIsRunningServerCalls.get() >= 1);
            oc.assertZeroForbiddenHartLockCalls();

            // Phase B: Hammer concurrently with Machine.save() AND Machine.close() under synchronized(machine)->synchronized(state)!
            for (int s = 0; s < 3; s++) {
                Thread.sleep(5L);
                long saveMs = oc.saveUnderOcLocks(arch, new NBTTagCompound());
                assertTrue(
                    "Machine.save() during concrete Machine/MachineHost isRunning hammer took " + saveMs
                        + " ms (limit "
                        + MAX_SAVE_MILLIS
                        + " ms)",
                    saveMs < MAX_SAVE_MILLIS);
            }
            Thread.sleep(10L);
            long closeMs = oc.powerOffAndCloseUnderOcLocks(arch, false);
            assertTrue(
                "Machine.close() during concrete Machine/MachineHost isRunning hammer took " + closeMs
                    + " ms (limit "
                    + MAX_SHUTDOWN_MILLIS
                    + " ms)",
                closeMs < MAX_SHUTDOWN_MILLIS);
        } finally {
            if (arch.getCpu() != null) {
                oc.powerOffAndCloseUnderOcLocks(arch, false);
            }
        }

        assertZeroHartThreadsAlive();
        assertZeroUncaughtHartExceptions();
        oc.assertZeroForbiddenHartLockCalls();
    }

    // -------------------------------------------------------------------------
    // Real-OC-Lock-Fidelity Machine Harness (Matches Machine.scala Bytecode 1:1)
    // -------------------------------------------------------------------------

    private interface ProxyInvokeHandler {

        Object[] handle(String method, Object[] args);
    }

    private static final class LockFidelityOcMachine {

        private static final int STATE_STOPPED = 0;
        private static final int STATE_RUNNING = 1;
        private static final int STATE_PAUSED = 2;
        private static final int STATE_STOPPING = 3;

        final String machineUuid;
        final Object stateMonitor = new Object();
        final Object signalsMonitor = new Object();
        int state = STATE_RUNNING;

        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Node> nodes = new HashMap<String, Node>();
        final Map<Object, Map<String, Callback>> methodsByHost = new HashMap<Object, Map<String, Callback>>();
        final Map<String, ProxyInvokeHandler> proxyHandlers = new HashMap<String, ProxyInvokeHandler>();
        final Deque<Signal> signalQueue = new ArrayDeque<Signal>();
        final CopyOnWriteArrayList<Signal> pushedSignals = new CopyOnWriteArrayList<Signal>();
        final CopyOnWriteArrayList<String> forbiddenHartLockCalls = new CopyOnWriteArrayList<String>();
        final AtomicLong worldTime = new AtomicLong(1000L);

        final Network network;
        Node machineNode;
        final MachineHost host;
        final Machine machine;

        LockFidelityOcMachine(String machineUuid) {
            this.machineUuid = machineUuid;
            this.network = createNetworkProxy();
            this.machineNode = createNodeProxy(machineUuid, "computer", null);
            this.host = createHostProxy();
            this.machine = createMachineProxy();
        }

        void setConcreteMachineComponent(Component comp, Map<String, Callback> methods) {
            this.machineNode = comp;
            components.put(machineUuid, "computer");
            nodes.put(machineUuid, comp);
            methodsByHost.put(machine, methods);
        }

        void addMockComponent(String addr, String type, Environment env) {
            components.put(addr, type);
            nodes.put(addr, createNodeProxy(addr, type, env));
        }

        void addConcreteComponent(String addr, String type, Component comp, Environment env,
            Map<String, Callback> methods) {
            components.put(addr, type);
            nodes.put(addr, comp);
            methodsByHost.put(env, methods);
        }

        void addProxyComponent(String addr, String type, Environment env, Map<String, Callback> methods,
            ProxyInvokeHandler handler) {
            components.put(addr, type);
            nodes.put(addr, createNodeProxy(addr, type, env));
            methodsByHost.put(env, methods);
            proxyHandlers.put(addr, handler);
        }

        void pushSignalDirect(String name, Object... args) {
            synchronized (signalsMonitor) {
                signalQueue.addLast(createSignal(name, args));
            }
        }

        void startUnderOcLock() {
            synchronized (stateMonitor) {
                state = STATE_RUNNING;
            }
        }

        /**
         * Reproduces OpenComputers Case/Rack power-button teardown 1-for-1:
         * {@code Machine.stop()} -> optional HIGH-priority server tick hint ->
         * {@code synchronized(machine) { synchronized(machine.state) { arch.close(); } }}.
         */
        long powerOffAndCloseUnderOcLocks(RiscVArchitecture arch, boolean fireHighPriorityPreTick) {
            machine.stop();
            if (fireHighPriorityPreTick) {
                RiscVArchitecture.preTickActiveArchitecturesOnServerThread();
            }
            long t0 = System.nanoTime();
            synchronized (machine) {
                synchronized (stateMonitor) {
                    state = STATE_STOPPED;
                    arch.close();
                }
            }
            return (System.nanoTime() - t0) / 1_000_000L;
        }

        /**
         * Reproduces OpenComputers {@code Machine.save()} 1-for-1:
         * {@code synchronized(machine) { synchronized(machine.state) { arch.save(nbt); } }}.
         */
        long saveUnderOcLocks(RiscVArchitecture arch, NBTTagCompound nbt) {
            long t0 = System.nanoTime();
            synchronized (machine) {
                synchronized (stateMonitor) {
                    arch.save(nbt);
                }
            }
            return (System.nanoTime() - t0) / 1_000_000L;
        }

        void assertZeroForbiddenHartLockCalls() {
            assertTrue(
                "Decoupled hart thread MUST NEVER acquire synchronized(machine) / synchronized(machine.state), saw: "
                    + forbiddenHartLockCalls,
                forbiddenHartLockCalls.isEmpty());
        }

        private void recordIfCalledFromHartThread(String methodName) {
            Thread t = Thread.currentThread();
            if (t != null && t.getName() != null && t.getName()
                .startsWith("oc-riscv-hart-")) {
                forbiddenHartLockCalls.add(t.getName() + " -> Machine." + methodName + "()");
            }
        }

        RiscVArchitecture createArch(final int ramBytes) {
            return new RiscVArchitecture(machine) {

                @Override
                protected long computeInstalledMemoryBytes(Iterable<ItemStack> comps) {
                    return ramBytes;
                }
            };
        }

        private Node createNodeProxy(final String addr, final String type, final Environment env) {
            return (Node) Proxy.newProxyInstance(
                Node.class.getClassLoader(),
                new Class<?>[] { Component.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("address".equals(name)) {
                            return addr;
                        }
                        if ("name".equals(name)) {
                            return type;
                        }
                        if ("host".equals(name)) {
                            return env;
                        }
                        if ("network".equals(name)) {
                            return network;
                        }
                        if ("canBeSeenFrom".equals(name)) {
                            return Boolean.TRUE;
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        private Network createNetworkProxy() {
            return (Network) Proxy.newProxyInstance(
                Network.class.getClassLoader(),
                new Class<?>[] { Network.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("node".equals(name) && args != null && args.length == 1) {
                            return nodes.get(String.valueOf(args[0]));
                        }
                        if ("nodes".equals(name)) {
                            return nodes.values();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        private MachineHost createHostProxy() {
            return (MachineHost) Proxy.newProxyInstance(
                MachineHost.class.getClassLoader(),
                new Class<?>[] { MachineHost.class },
                new InvocationHandler() {

                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        String name = method.getName();
                        if ("internalComponents".equals(name)) {
                            return Collections.<ItemStack>emptyList();
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        private Machine createMachineProxy() {
            return (Machine) Proxy.newProxyInstance(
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
                            return components;
                        }
                        if ("upTime".equals(name)) {
                            return Double.valueOf(10.0D);
                        }
                        if ("worldTime".equals(name)) {
                            return Long.valueOf(worldTime.incrementAndGet());
                        }
                        if ("users".equals(name)) {
                            return new String[0];
                        }
                        if ("canInteract".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("consumeCallBudget".equals(name)) {
                            return null;
                        }
                        if ("beep".equals(name)) {
                            return null;
                        }
                        if ("methods".equals(name) && args != null && args.length == 1) {
                            Map<String, Callback> m = methodsByHost.get(args[0]);
                            return (m != null) ? m : Collections.<String, Callback>emptyMap();
                        }
                        if ("popSignal".equals(name)) {
                            synchronized (signalsMonitor) {
                                return signalQueue.pollFirst();
                            }
                        }
                        // --- Real OC Machine.scala lock-acquiring methods (ALL lock stateMonitor / machine) ---
                        if ("isRunning".equals(name)) {
                            recordIfCalledFromHartThread("isRunning");
                            synchronized (stateMonitor) {
                                return Boolean.valueOf(state != STATE_STOPPED && state != STATE_STOPPING);
                            }
                        }
                        if ("isPaused".equals(name)) {
                            recordIfCalledFromHartThread("isPaused");
                            synchronized (stateMonitor) {
                                return Boolean.valueOf(state == STATE_PAUSED);
                            }
                        }
                        if ("start".equals(name)) {
                            recordIfCalledFromHartThread("start");
                            synchronized (stateMonitor) {
                                state = STATE_RUNNING;
                                return Boolean.TRUE;
                            }
                        }
                        if ("stop".equals(name)) {
                            recordIfCalledFromHartThread("stop");
                            synchronized (stateMonitor) {
                                state = STATE_STOPPING;
                                return Boolean.TRUE;
                            }
                        }
                        if ("pause".equals(name)) {
                            recordIfCalledFromHartThread("pause");
                            synchronized (proxy) {
                                synchronized (stateMonitor) {
                                    return Boolean.TRUE;
                                }
                            }
                        }
                        if ("signal".equals(name) && args != null && args.length >= 1) {
                            recordIfCalledFromHartThread("signal");
                            synchronized (stateMonitor) {
                                String sigName = String.valueOf(args[0]);
                                Object[] sigArgs = (args.length >= 2 && args[1] instanceof Object[])
                                    ? (Object[]) args[1]
                                    : new Object[0];
                                Signal sig = createSignal(sigName, sigArgs);
                                synchronized (signalsMonitor) {
                                    signalQueue.addLast(sig);
                                }
                                pushedSignals.add(sig);
                                return Boolean.TRUE;
                            }
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            recordIfCalledFromHartThread("invoke");
                            // Matches worst-case pausing OC component callbacks (e.g. TextBuffer.getKeyboards)!
                            synchronized (proxy) {
                                synchronized (stateMonitor) {
                                    String addr = String.valueOf(args[0]);
                                    String fn = String.valueOf(args[1]);
                                    Object[] callArgs = (args.length >= 3 && args[2] instanceof Object[])
                                        ? (Object[]) args[2]
                                        : new Object[0];
                                    if ("getKeyboards".equals(fn)) {
                                        return new Object[] { new Object[] { "kbd-classic" } };
                                    }
                                    ProxyInvokeHandler h = proxyHandlers.get(addr);
                                    if (h != null) {
                                        return h.handle(fn, callArgs);
                                    }
                                    return new Object[0];
                                }
                            }
                        }
                        return defaultReturn(method.getReturnType());
                    }
                });
        }

        private static Signal createSignal(final String name, final Object[] args) {
            return new Signal() {

                @Override
                public String name() {
                    return name;
                }

                @Override
                public Object[] args() {
                    return (args != null) ? args : new Object[0];
                }
            };
        }

        private static Object defaultReturn(Class<?> rt) {
            if (rt == boolean.class) {
                return Boolean.FALSE;
            }
            if (rt == int.class) {
                return Integer.valueOf(0);
            }
            if (rt == long.class) {
                return Long.valueOf(0L);
            }
            if (rt == double.class) {
                return Double.valueOf(0.0D);
            }
            return null;
        }
    }

    private static final class DummyEnvironment implements Environment {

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

    private static final class ConcreteMachineHostEnv implements Environment, MachineHost {

        private final Machine ownerMachine;

        ConcreteMachineHostEnv(Machine ownerMachine) {
            this.ownerMachine = ownerMachine;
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
        public Machine machine() {
            return ownerMachine;
        }

        @Override
        public Iterable<ItemStack> internalComponents() {
            return Collections.<ItemStack>emptyList();
        }

        @Override
        public int componentSlot(String address) {
            return -1;
        }

        @Override
        public void onMachineConnect(Node node) {}

        @Override
        public void onMachineDisconnect(Node node) {}

        @Override
        public World world() {
            return null;
        }

        @Override
        public double xPosition() {
            return 0.0D;
        }

        @Override
        public double yPosition() {
            return 0.0D;
        }

        @Override
        public double zPosition() {
            return 0.0D;
        }

        @Override
        public void markChanged() {}
    }

    private abstract static class ConcreteTestComponent implements Component {

        private final String addr;
        private final String name;
        private final Environment host;
        private final Network network;
        private final Map<String, Callback> methods;

        ConcreteTestComponent(String addr, String name, Environment host, Map<String, Callback> methods) {
            this(addr, name, host, null, methods);
        }

        ConcreteTestComponent(String addr, String name, Environment host, Network network,
            Map<String, Callback> methods) {
            this.addr = addr;
            this.name = name;
            this.host = host;
            this.network = network;
            this.methods = methods;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Visibility visibility() {
            return Visibility.Network;
        }

        @Override
        public void setVisibility(Visibility value) {}

        @Override
        public boolean canBeSeenFrom(Node other) {
            return true;
        }

        @Override
        public Collection<String> methods() {
            return methods.keySet();
        }

        @Override
        public Callback annotation(String method) {
            return methods.get(method);
        }

        @Override
        public Environment host() {
            return host;
        }

        @Override
        public Visibility reachability() {
            return Visibility.Network;
        }

        @Override
        public String address() {
            return addr;
        }

        @Override
        public Network network() {
            return network;
        }

        @Override
        public boolean isNeighborOf(Node other) {
            return false;
        }

        @Override
        public boolean canBeReachedFrom(Node other) {
            return true;
        }

        @Override
        public Iterable<Node> reachableNodes() {
            return Collections.<Node>emptyList();
        }

        @Override
        public Iterable<Node> neighbors() {
            return Collections.<Node>emptyList();
        }

        @Override
        public void remove() {}

        @Override
        public void connect(Node node) {}

        @Override
        public void disconnect(Node node) {}

        @Override
        public void sendToAddress(String target, String name, Object... data) {}

        @Override
        public void sendToNeighbors(String name, Object... data) {}

        @Override
        public void sendToReachable(String name, Object... data) {}

        @Override
        public void sendToVisible(String name, Object... data) {}

        @Override
        public void load(NBTTagCompound nbt) {}

        @Override
        public void save(NBTTagCompound nbt) {}
    }

    private static Callback mockCallback(final boolean direct, final boolean getter, final boolean setter,
        final String doc) {
        return new Callback() {

            @Override
            public Class<? extends Annotation> annotationType() {
                return Callback.class;
            }

            @Override
            public String value() {
                return "";
            }

            @Override
            public boolean direct() {
                return direct;
            }

            @Override
            public int limit() {
                return Integer.MAX_VALUE;
            }

            @Override
            public String doc() {
                return doc;
            }

            @Override
            public boolean getter() {
                return getter;
            }

            @Override
            public boolean setter() {
                return setter;
            }
        };
    }

    // -------------------------------------------------------------------------
    // VirtIO-Console Queue Setup & Reflection / Assertion Helpers
    // -------------------------------------------------------------------------

    private static void setupVirtQueue(RamMemory ram, VirtioMultiportConsoleBase dev, int qIdx, long descAddr,
        int num) throws Exception {
        long availAddr = descAddr + (long) num * 16L;
        long usedAddr = availAddr + 6L + (long) num * 2L;
        usedAddr = (usedAddr + 3L) & ~3L;
        ram.write16(availAddr, 0);
        ram.write16(availAddr + 2L, 0);
        ram.write16(usedAddr, 0);
        ram.write16(usedAddr + 2L, 0);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_SEL, qIdx);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NUM, num);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DESC_LOW, (int) descAddr);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DESC_HIGH, (int) (descAddr >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DRIVER_LOW, (int) availAddr);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DRIVER_HIGH, (int) (availAddr >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DEVICE_LOW, (int) usedAddr);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_DEVICE_HIGH, (int) (usedAddr >>> 32));
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_READY, 1);
    }

    private static void postWritableDesc(RamMemory ram, long descAddr, int num, int slot, long bufAddr, int len)
        throws Exception {
        long dOff = descAddr + (long) slot * 16L;
        ram.write64(dOff, bufAddr);
        ram.write32(dOff + 8L, len);
        ram.write16(dOff + 12L, VirtioMultiportConsoleBase.VRING_DESC_F_WRITE);
        ram.write16(dOff + 14L, 0);
        long availAddr = descAddr + (long) num * 16L;
        int curIdx = ram.read16(availAddr + 2L) & 0xFFFF;
        ram.write16(availAddr + 4L + (long) (curIdx % num) * 2L, slot);
        ram.write16(availAddr + 2L, (curIdx + 1) & 0xFFFF);
    }

    private static int sendCtrlMsg(RamMemory ram, VirtioMultiportConsoleBase dev, long descAddr, int num, long bufAddr,
        int idx, int portId, int event, int value) throws Exception {
        byte[] msg = VirtioMultiportConsoleBase.buildCtrlMsg(portId, event, value, null);
        int slot = idx % num;
        ram.writeBytes(bufAddr, msg, 0, msg.length);
        long dOff = descAddr + (long) slot * 16L;
        ram.write64(dOff, bufAddr);
        ram.write32(dOff + 8L, msg.length);
        ram.write16(dOff + 12L, 0);
        ram.write16(dOff + 14L, 0);
        long availAddr = descAddr + (long) num * 16L;
        ram.write16(availAddr + 4L + (long) slot * 2L, slot);
        ram.write16(availAddr + 2L, (idx + 1) & 0xFFFF);
        dev.write32(VirtioMultiportConsoleBase.REG_QUEUE_NOTIFY, VirtioMultiportConsoleBase.QUEUE_CTRL_TX);
        return idx + 1;
    }

    private static void setBoundClassicScreenForTest(RiscVArchitecture arch, String screenAddr) throws Exception {
        OcConsoleBridge bridge = getField(arch, "consoleBridge", OcConsoleBridge.class);
        assertNotNull(bridge);
        Field fBound = OcConsoleBridge.class.getDeclaredField("boundScreenAddr");
        fBound.setAccessible(true);
        fBound.set(bridge, screenAddr);
        setField(arch, "boundScreenKeyboardsDirty", Boolean.TRUE);
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object obj, String fieldName, Class<T> type) throws Exception {
        Field f = obj.getClass()
            .getSuperclass()
            .getDeclaredField(fieldName);
        f.setAccessible(true);
        return (T) f.get(obj);
    }

    private static void setField(Object obj, String fieldName, Object val) throws Exception {
        Field f = obj.getClass()
            .getSuperclass()
            .getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(obj, val);
    }

    private static void configureSModeLinuxHart0(RiscVArchitecture arch, long entryPc) throws Exception {
        RiscVCpu cpu = arch.getCpu();
        cpu.reset(entryPc);
        cpu.setPrivilege(RiscVCpu.PRIV_S);
        cpu.setHostSbiEnabled(true);
        CsrFile csrs = cpu.getCsrs();
        csrs.setHartId(0);
        csrs.setMisa(CsrFile.MISA_RV64GCV);
        csrs.setSatp(0L);
        csrs.setMstatus(0x8000_000A_0000_6000L);
        csrs.setMie(0L);
        csrs.setMip(0L);
        csrs.setScounteren(0x2L);
        csrs.setMcounteren(0x7L);
        csrs.setMedeleg(0xB1FFL);
        csrs.setMideleg(CsrFile.MIP_SSIP | CsrFile.MIP_STIP | CsrFile.MIP_SEIP);

        setField(arch, "initialized", Boolean.TRUE);
        setField(arch, "linuxMode", Boolean.TRUE);

        Method syncAll = RiscVArchitecture.class.getDeclaredMethod("syncAllHartsToNativeIfActive");
        syncAll.setAccessible(true);
        syncAll.invoke(arch);
    }

    private static void assertZeroHartThreadsAlive() {
        Map<Thread, StackTraceElement[]> all = Thread.getAllStackTraces();
        List<String> leaked = new ArrayList<String>();
        for (Thread t : all.keySet()) {
            if (t != null && t.isAlive() && t.getName() != null && t.getName()
                .startsWith("oc-riscv-hart-")) {
                leaked.add(t.getName());
            }
        }
        assertTrue("Leaked vCPU daemon threads still alive after close(): " + leaked, leaked.isEmpty());
    }

    private void assertZeroUncaughtHartExceptions() {
        assertTrue(
            "Uncaught exceptions on oc-riscv-hart-* threads: " + uncaughtHartExceptions,
            uncaughtHartExceptions.isEmpty());
    }

    private static String shortUuid() {
        return UUID.randomUUID()
            .toString()
            .substring(0, 8);
    }

    private static void deleteDir(File dir) {
        if (dir == null || !dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteDir(c);
            }
        }
        dir.delete();
    }

    // -------------------------------------------------------------------------
    // Minimal RV64I Assembler Helper for Deterministic Test Kernels
    // -------------------------------------------------------------------------

    private static final class Asm {

        private final List<Integer> words = new ArrayList<Integer>();
        private final long basePc;

        Asm(long basePc) {
            this.basePc = basePc;
        }

        int pc() {
            return (int) (basePc + (long) words.size() * 4L);
        }

        void emit(int insn) {
            words.add(Integer.valueOf(insn));
        }

        byte[] toBytes() {
            ByteBuffer bb = ByteBuffer.allocate(words.size() * 4)
                .order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < words.size(); i++) {
                bb.putInt(
                    words.get(i)
                        .intValue());
            }
            return bb.array();
        }

        private void emitR(int funct7, int rs2, int rs1, int funct3, int rd, int opcode) {
            emit(
                ((funct7 & 0x7F) << 25) | ((rs2 & 31) << 20)
                    | ((rs1 & 31) << 15)
                    | ((funct3 & 7) << 12)
                    | ((rd & 31) << 7)
                    | (opcode & 0x7F));
        }

        private void emitI(int imm12, int rs1, int funct3, int rd, int opcode) {
            emit(
                ((imm12 & 0xFFF) << 20) | ((rs1 & 31) << 15) | ((funct3 & 7) << 12) | ((rd & 31) << 7) | (opcode & 0x7F));
        }

        private void emitS(int imm12, int rs2, int rs1, int funct3, int opcode) {
            int lo = imm12 & 0x1F;
            int hi = (imm12 >>> 5) & 0x7F;
            emit(
                (hi << 25) | ((rs2 & 31) << 20) | ((rs1 & 31) << 15) | ((funct3 & 7) << 12) | (lo << 7) | (opcode & 0x7F));
        }

        private void emitB(int targetPc, int rs2, int rs1, int funct3) {
            int off = targetPc - pc();
            int b12 = (off >>> 12) & 1;
            int b11 = (off >>> 11) & 1;
            int b10_5 = (off >>> 5) & 0x3F;
            int b4_1 = (off >>> 1) & 0xF;
            emit(
                (b12 << 31) | (b10_5 << 25)
                    | ((rs2 & 31) << 20)
                    | ((rs1 & 31) << 15)
                    | ((funct3 & 7) << 12)
                    | (b4_1 << 8)
                    | (b11 << 7)
                    | 0x63);
        }

        void lui(int rd, int imm20) {
            emit(((imm20 & 0xFFFFF) << 12) | ((rd & 31) << 7) | 0x37);
        }

        void addi(int rd, int rs1, int imm12) {
            emitI(imm12, rs1, 0, rd, 0x13);
        }

        void add(int rd, int rs1, int rs2) {
            emitR(0, rs2, rs1, 0, rd, 0x33);
        }

        void xor(int rd, int rs1, int rs2) {
            emitR(0, rs2, rs1, 4, rd, 0x33);
        }

        void slli(int rd, int rs1, int shamt) {
            emitI(shamt & 63, rs1, 1, rd, 0x13);
        }

        void liU32(int rd, long addr32) {
            int v = (int) addr32;
            int hi = (v + 0x800) >>> 12;
            int lo = v - (hi << 12);
            lui(rd, hi);
            if (lo != 0) {
                addi(rd, rd, lo);
            }
            if (v < 0) {
                // Zero-extend 32-bit unsigned address above 0x8000_0000
                slli(rd, rd, 32);
                emitI(32, rd, 5, rd, 0x13); // srli rd, rd, 32
            }
        }

        void sh(int rs2, int rs1, int imm12) {
            emitS(imm12, rs2, rs1, 1, 0x23);
        }

        void sw(int rs2, int rs1, int imm12) {
            emitS(imm12, rs2, rs1, 2, 0x23);
        }

        void sd(int rs2, int rs1, int imm12) {
            emitS(imm12, rs2, rs1, 3, 0x23);
        }

        void bne(int rs1, int rs2, int targetPc) {
            emitB(targetPc, rs2, rs1, 1);
        }

        void jal(int rd, int targetPc) {
            int off = targetPc - pc();
            int b20 = (off >>> 20) & 1;
            int b10_1 = (off >>> 1) & 0x3FF;
            int b11 = (off >>> 11) & 1;
            int b19_12 = (off >>> 12) & 0xFF;
            emit((b20 << 31) | (b10_1 << 21) | (b11 << 20) | (b19_12 << 12) | ((rd & 31) << 7) | 0x6F);
        }

        void jalr(int rd, int rs1, int imm12) {
            emitI(imm12, rs1, 0, rd, 0x67);
        }

        void ecall() {
            emit(0x0000_0073);
        }

        void wfi() {
            emit(0x1050_0073);
        }
    }
}
