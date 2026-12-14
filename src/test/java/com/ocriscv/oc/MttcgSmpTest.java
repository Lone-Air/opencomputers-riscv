package com.ocriscv.oc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.display.IScreenT4Host;
import com.ocriscv.display.ScreenT4Buffer;
import com.ocriscv.display.ScreenT4DirectSwapchain;
import com.ocriscv.display.TileEntityScreenT4;
import com.ocriscv.platform.BochsDisplayPciDevice;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.DeviceTreeBuilder;
import com.ocriscv.platform.FramebufferDevice;
import com.ocriscv.platform.PciEcamHostBridge;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.QemuFwCfgMmioDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SparseDiskBlockBackend;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.XhciUsbPciDevice;
import com.ocriscv.storage.UefiNvramStore;

import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.MachineHost;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Environment;
import li.cil.oc.api.network.Message;
import li.cil.oc.api.network.Network;
import li.cil.oc.api.network.Node;

/**
 * Comprehensive verification suite for Wave 2:
 * <ol>
 * <li>4-hart concurrent RV64A ({@code LR}/{@code SC}, {@code AMOADD}, {@code AMOSWAP},
 * {@code AMOAND}/{@code AMOOR}/{@code AMOXOR}/{@code AMOMIN}/{@code AMOMAX}) + {@code mhartid}
 * + {@code FENCE} stress test with {@code jitFallbackSteps == 0}</li>
 * <li>4-hart SBI v2.0 {@code HSM} ({@code hart_start}/{@code hart_stop}/{@code hart_get_status})
 * + {@code sPI} IPI wakeup + {@code RFNC} ({@code remote_fence_i}/{@code remote_sfence_vma})
 * + cross-hart SMC self-modifying code invalidation</li>
 * <li>Multi-hart {@link ClintDevice}, {@link PlicDevice}, {@link DeviceTreeBuilder}, and
 * {@link QemuFwCfgMmioDevice}</li>
 * <li>Snapshot v3 4-hart save/restore + v2 1-hart backward compatibility</li>
 * <li>Decoupled background vCPU daemon mode + sub-ms WFI wakeup + zero daemon thread leaks</li>
 * <li>Singleplayer Tier 4 direct swapchain retention across pixel&lt;-&gt;text transitions and
 * zero-remote-viewer {@link ScreenT4Buffer} copy bypass</li>
 * </ol>
 */
public class MttcgSmpTest {

    private static final File REAL_ALPINE_SVHD = new File("/root/mcmods/7b30549a-af11-44cd-af8c-33ccc52d484d.svhd");
    private static final File REAL_LIBERNT_SVHD = new File("/root/mcmods/LiberNT.svhd");
    private static final long RAM_BASE = RamMemory.RAM_BASE;
    private static final int RAM_16M = 16 * 1024 * 1024;
    private static final int RAM_64M = 64 * 1024 * 1024;
    private static final int RAM_256M = 256 * 1024 * 1024;
    private static final int RAM_512M = 512 * 1024 * 1024;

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

    @Before
    public void setUp() throws Exception {
        tempDir = Files.createTempDirectory("ocriscv_mttcg_smp_test")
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

        RiscVArchitecture.setServerTickConsoleFlushActive(false);
        OcRiscVConfig.enableNativeAccelerator = true;
        OcRiscVConfig.enableNativeJit = true;
        OcRiscVConfig.unlimitedExecutionSpeed = true;
        OcRiscVConfig.maxSliceMillis = 50;
        OcRiscVConfig.maxRamMiB = 512;
        OcRiscVConfig.smpHarts = 0;
        OcRiscVConfig.enableDecoupledVcpuThread = true;
        OcRiscVConfig.uefiBootTimeoutSeconds = 0;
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
        OcRiscVConfig.smpHarts = savedSmpHarts;
        OcRiscVConfig.enableDecoupledVcpuThread = savedDecoupled;
        OcRiscVConfig.uefiBootTimeoutSeconds = savedUefiBootTimeout;
        deleteDir(tempDir);
    }

    // -------------------------------------------------------------------------
    // Test 1: 4-Hart Concurrent RV64A (LR/SC + AMO* + FENCE + mhartid) Stress
    // -------------------------------------------------------------------------

    @Test
    public void testFourHartConcurrentAtomicsLrScAndAmoStress() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        final int numHarts = 4;
        final int itersPerHart = 25_000;
        final int lockItersPerHart = 8_000;

        // Shared RAM data layout at RAM_BASE + 0x10000:
        // +0x00: lr_sc_counter (u64)
        // +0x08: amoadd_d_counter (u64)
        // +0x10: amoadd_w_counter (u32)
        // +0x18: spinlock_word (u64)
        // +0x20: critical_counter (u64, non-atomic increment inside spinlock)
        // +0x28: amoor_mask (u64)
        // +0x30: amoand_mask (u64, initialized to -1)
        // +0x38: amoxor_acc (u64)
        // +0x40: amomin_val (s64, initialized to Long.MAX_VALUE)
        // +0x48: amomax_val (s64, initialized to Long.MIN_VALUE)
        // +0x50: amominu_val (u64, initialized to -1)
        // +0x58: amomaxu_val (u64, initialized to 0)
        // +0x60: mhartid_seen[0..3] (u64 each, offset 0x60 + 8*h)
        // +0x80: start_barrier (u64, all 4 harts wait until == 4)
        final long dataBase = RAM_BASE + 0x1_0000L;
        final long codeBase = RAM_BASE + 0x2000L;

        Asm asm = new Asm(codeBase);
        // x10 (a0) = dataBase, x11 (a1) = itersPerHart, x12 (a2) = lockItersPerHart
        // x13 (a3) = mhartid (read via csrr x13, mhartid)
        asm.csrrs(13, CsrFile.CSR_MHARTID, 0);
        // Record mhartid_seen[h] = h + 0x100
        asm.slli(5, 13, 3); // t0 = h * 8
        asm.addi(6, 10, 0x60); // t1 = dataBase + 0x60
        asm.add(6, 6, 5);
        asm.addi(7, 13, 0x100); // t2 = h + 0x100
        asm.sd(7, 6, 0);

        // Rendezvous barrier so all 4 harts hammer the exact same cache lines concurrently!
        asm.addi(6, 10, 0x80); // t1 = &start_barrier
        asm.addi(5, 0, 1);
        asm.amoaddD(0, 6, 5);
        int barrierLoop = asm.pc();
        asm.ld(7, 6, 0);
        asm.addi(5, 0, numHarts);
        asm.blt(7, 5, barrierLoop);

        // 1. LR.D / SC.D atomic increment loop (itersPerHart times)
        asm.mv(5, 11); // t0 = itersPerHart
        int lrLoop = asm.pc();
        asm.lrD(6, 10); // t1 = *lr_sc_counter
        asm.addi(6, 6, 1);
        asm.scD(7, 10, 6); // t2 = sc status (0=ok)
        asm.bne(7, 0, lrLoop);
        asm.addi(5, 5, -1);
        asm.bne(5, 0, lrLoop);

        // 2. AMOADD.D + AMOADD.W loop (itersPerHart times)
        asm.mv(5, 11); // t0 = itersPerHart
        asm.addi(6, 10, 0x08); // t1 = &amoadd_d
        asm.addi(7, 10, 0x10); // t2 = &amoadd_w
        asm.addi(28, 0, 1); // t3 = 1
        int amoAddLoop = asm.pc();
        asm.amoaddD(0, 6, 28);
        asm.amoaddW(0, 7, 28);
        asm.addi(5, 5, -1);
        asm.bne(5, 0, amoAddLoop);

        // 3. AMOSWAP.D spinlock protecting non-atomic LD/ADDI/SD critical section + FENCE rw,rw
        asm.mv(5, 12); // t0 = lockItersPerHart
        asm.addi(6, 10, 0x18); // t1 = &spinlock
        asm.addi(7, 10, 0x20); // t2 = &critical_counter
        asm.addi(28, 0, 1); // t3 = 1
        int lockOuter = asm.pc();
        int lockAcquire = asm.pc();
        asm.amoswapD(29, 6, 28); // t4 = swap(&spinlock, 1)
        asm.bne(29, 0, lockAcquire);
        asm.fence(0xF, 0xF);
        asm.ld(30, 7, 0);
        asm.addi(30, 30, 1);
        asm.sd(30, 7, 0);
        asm.fence(0xF, 0xF);
        asm.amoswapD(0, 6, 0); // release lock
        asm.addi(5, 5, -1);
        asm.bne(5, 0, lockOuter);

        // 4. AMOOR / AMOAND / AMOXOR / AMOMIN / AMOMAX / AMOMINU / AMOMAXU per hart
        // bit = 1 << (h * 4 + 1)
        asm.slli(5, 13, 2); // t0 = h * 4
        asm.addi(5, 5, 1);
        asm.addi(28, 0, 1);
        asm.sll(28, 28, 5); // t3 = 1 << (h*4+1)
        asm.addi(6, 10, 0x28);
        asm.amoorD(0, 6, 28); // amoor_mask |= bit
        asm.xori(29, 28, -1); // ~bit
        asm.addi(6, 10, 0x30);
        asm.amoandD(0, 6, 29); // amoand_mask &= ~bit
        asm.addi(6, 10, 0x38);
        asm.amoxorD(0, 6, 28); // amoxor_acc ^= bit

        // signed value = (h - 2) * 100 -> h=0:-200, h=1:-100, h=2:0, h=3:100
        asm.addi(5, 13, -2);
        asm.addi(28, 0, 100);
        asm.mul(5, 5, 28);
        asm.addi(6, 10, 0x40);
        asm.amominD(0, 6, 5);
        asm.addi(6, 10, 0x48);
        asm.amomaxD(0, 6, 5);

        // unsigned value = (h + 1) * 50 -> 50, 100, 150, 200
        asm.addi(5, 13, 1);
        asm.addi(28, 0, 50);
        asm.mul(5, 5, 28);
        asm.addi(6, 10, 0x50);
        asm.amominuD(0, 6, 5);
        asm.addi(6, 10, 0x58);
        asm.amomaxuD(0, 6, 5);

        // Done: ECALL exits batch cleanly
        asm.ecall();

        RamMemory ram = new RamMemory(RAM_BASE, RAM_16M);
        try (NativeExecutionSession session = new NativeExecutionSession(RAM_BASE, RAM_16M, numHarts)) {
            session.setJitEnabled(true);
            assertTrue("Native TCG-JIT must be active for SMP atomic test", session.isJitActive());
            ram.attachNativeSession(session);

            byte[] prog = asm.toBytes();
            ram.writeBytes(codeBase, prog, 0, prog.length);
            ram.write64(dataBase + 0x30L, -1L); // amoand_mask = all 1s
            ram.write64(dataBase + 0x40L, Long.MAX_VALUE); // amomin
            ram.write64(dataBase + 0x48L, Long.MIN_VALUE); // amomax
            ram.write64(dataBase + 0x50L, -1L); // amominu = max u64
            ram.write64(dataBase + 0x58L, 0L); // amomaxu = 0

            final PhysicalBus bus = new PhysicalBus(ram);
            final ClintDevice clint = new ClintDevice(numHarts);
            final PlicDevice plic = new PlicDevice(numHarts);
            final SysconDevice syscon = new SysconDevice();
            bus.registerDevice(syscon);
            bus.registerDevice(clint);
            bus.registerDevice(plic);

            final RiscVCpu[] harts = new RiscVCpu[numHarts];
            for (int h = 0; h < numHarts; h++) {
                harts[h] = new RiscVCpu(bus);
                harts[h].reset(codeBase);
                harts[h].setPrivilege(RiscVCpu.PRIV_M);
                harts[h].setReg(10, dataBase);
                harts[h].setReg(11, itersPerHart);
                harts[h].setReg(12, lockItersPerHart);
                harts[h].getCsrs()
                    .setHartId(h);
                harts[h].getCsrs()
                    .setMisa(CsrFile.MISA_RV64GCV);
                session.pushHartStateToNative(h, harts[h]);
                session.setHartState(h, NativeCpuBridge.HART_STATE_STARTED);
            }

            final CountDownLatch go = new CountDownLatch(1);
            final CountDownLatch done = new CountDownLatch(numHarts);
            final AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            Thread[] workers = new Thread[numHarts];
            for (int h = 0; h < numHarts; h++) {
                final int hid = h;
                workers[h] = new Thread(new Runnable() {

                    @Override
                    public void run() {
                        try {
                            go.await();
                            long deadline = System.nanoTime() + 15_000_000_000L;
                            while (System.nanoTime() < deadline) {
                                NativeExecutionSession.SliceResult res = session.runHartBatch(
                                    hid,
                                    harts[hid],
                                    bus,
                                    clint,
                                    plic,
                                    syscon,
                                    2_000_000,
                                    NativeCpuBridge.CLINT_TICKS_WALLCLOCK,
                                    0L,
                                    null,
                                    false);
                                if (res.exitCode == NativeCpuBridge.EXIT_ECALL) {
                                    return;
                                }
                                if (res.exitCode != NativeCpuBridge.EXIT_BUDGET) {
                                    throw new AssertionError("Unexpected exit on hart " + hid + ": " + res.exitCode);
                                }
                            }
                            throw new AssertionError("Hart " + hid + " timed out");
                        } catch (Throwable t) {
                            failure.compareAndSet(null, t);
                        } finally {
                            done.countDown();
                        }
                    }
                }, "test-atomic-hart-" + hid);
                workers[h].setDaemon(true);
                workers[h].start();
            }

            go.countDown();
            assertTrue("All 4 atomic stress harts must complete within 15s", done.await(15, TimeUnit.SECONDS));
            for (Thread w : workers) {
                w.join(2000L);
            }
            if (failure.get() != null) {
                throw new AssertionError("Atomic stress worker failed", failure.get());
            }

            long expectedMask = (1L << 1) | (1L << 5) | (1L << 9) | (1L << 13);
            assertEquals("LR.D/SC.D lost updates detected!", (long) numHarts * itersPerHart, ram.read64(dataBase));
            assertEquals(
                "AMOADD.D lost updates detected!",
                (long) numHarts * itersPerHart,
                ram.read64(dataBase + 0x08L));
            assertEquals(
                "AMOADD.W lost updates detected!",
                numHarts * itersPerHart,
                ram.read32(dataBase + 0x10L));
            assertEquals("Spinlock must be released", 0L, ram.read64(dataBase + 0x18L));
            assertEquals(
                "AMOSWAP spinlock mutual exclusion / FENCE violated!",
                (long) numHarts * lockItersPerHart,
                ram.read64(dataBase + 0x20L));
            assertEquals("AMOOR.D mismatch", expectedMask, ram.read64(dataBase + 0x28L));
            assertEquals("AMOAND.D mismatch", ~expectedMask, ram.read64(dataBase + 0x30L));
            assertEquals("AMOXOR.D mismatch", expectedMask, ram.read64(dataBase + 0x38L));
            assertEquals("AMOMIN.D mismatch", -200L, ram.read64(dataBase + 0x40L));
            assertEquals("AMOMAX.D mismatch", 100L, ram.read64(dataBase + 0x48L));
            assertEquals("AMOMINU.D mismatch", 50L, ram.read64(dataBase + 0x50L));
            assertEquals("AMOMAXU.D mismatch", 200L, ram.read64(dataBase + 0x58L));
            for (int h = 0; h < numHarts; h++) {
                assertEquals(
                    "mhartid CSR mismatch on hart " + h,
                    (long) h + 0x100L,
                    ram.read64(dataBase + 0x60L + (long) h * 8L));
            }
            assertEquals(
                "Expected zero C-interpreter fallback steps across all 4 harts!",
                0L,
                session.getJitFallbackSteps());
            assertTrue("Expected positive JIT steps", session.getJitExecSteps() > 0L);
        }
    }

    // -------------------------------------------------------------------------
    // Test 2: 4-Hart SBI v2.0 HSM + sPI IPI + RFNC + Cross-Hart SMC Invalidation
    // -------------------------------------------------------------------------

    @Test
    public void testFourHartSbiHsmSpiRfenceAndCrossHartSmc() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        SimEnv env = new SimEnv("vm-smp-sbi-" + shortUuid());
        RiscVArchitecture arch = env.createArch(RAM_16M);
        arch.setSmpHartsForTest(4);
        arch.setDecoupledCpuModeForTest(true);
        assertTrue(arch.initialize());
        try {
            assertEquals(4, arch.getNumHarts());
            RamMemory ram = arch.getCpu()
                .getRam();

            // Guest memory layout:
            // 0x8000_2000: hart 0 program (S-mode)
            // 0x8000_3000: secondary hart entry (S-mode)
            // 0x8000_4000: secondary hart S-mode trap handler (handles SSIP IPI)
            // 0x8000_5000: SMC target function (initially `addi a0, x0, 0x111; ret`, patched by hart 0 to `0x222`)
            // 0x8001_0000: shared mailbox:
            //   +0x00: ready_count (u64, secondary harts increment after enabling SSIE)
            //   +0x08: ipi_count (u64, secondary trap handler increments on SSIP)
            //   +0x10: smc_ready_flag (u64, secondary harts increment after calling foo() -> 0x111)
            //   +0x18: smc_go_flag (u64, hart 0 sets to 1 after patching foo() + SBI RFENCE_I)
            //   +0x20: smc_new_seen (u64, secondary harts increment after calling foo() -> 0x222)
            //   +0x28: opaque_seen[0..3] (u64 * 4, offset +0x28 + 8*h)
            //   +0x48: hsm_err_flag (u64, non-zero if any SBI assertion failed in guest)
            //   +0x50: status_before_start[1..3] (u64 * 3)
            //   +0x68: status_after_stop[1..3] (u64 * 3)
            final long h0Pc = RAM_BASE + 0x2000L;
            final long secPc = RAM_BASE + 0x3000L;
            final long trapPc = RAM_BASE + 0x4000L;
            final long smcPc = RAM_BASE + 0x5000L;
            final long mb = RAM_BASE + 0x1_0000L;

            // --- SMC target function at 0x8000_5000 ---
            Asm smcAsm = new Asm(smcPc);
            smcAsm.addi(10, 0, 0x111); // a0 = 0x111
            smcAsm.jalr(0, 1, 0); // ret
            byte[] smcBytes = smcAsm.toBytes();
            ram.writeBytes(smcPc, smcBytes, 0, smcBytes.length);
            int patchedAddi = encodeI(0x222, 0, 0, 10, 0x13); // addi a0, x0, 0x222

            // --- S-mode Trap Handler at 0x8000_4000 ---
            // sscratch holds `mb`. Checks scause == 0x8000_0000_0000_0001 (SSIP), clears SIP.SSIP,
            // atomically increments mb+0x08 (ipi_count), and SRET!
            Asm trapAsm = new Asm(trapPc);
            trapAsm.csrrs(28, CsrFile.CSR_SSCRATCH, 0); // t3 = mb
            trapAsm.csrrs(29, CsrFile.CSR_SCAUSE, 0); // t4 = scause
            trapAsm.addi(30, 0, 1);
            trapAsm.csrrc(0, CsrFile.CSR_SIP, 30); // clear SIP.SSIP (bit 1 = 0x2; use imm=2 below!)
            // Actually SIP_SSIP is bit 1 (value 2):
            trapAsm.addi(30, 0, 2);
            trapAsm.csrrc(0, CsrFile.CSR_SIP, 30); // clear SIP.SSIP
            trapAsm.addi(28, 28, 0x08);
            trapAsm.addi(30, 0, 1);
            trapAsm.amoaddD(0, 28, 30); // ipi_count++
            trapAsm.sret();
            byte[] trapBytes = trapAsm.toBytes();
            ram.writeBytes(trapPc, trapBytes, 0, trapBytes.length);

            // --- Secondary Hart Program at 0x8000_3000 ---
            // Entry: a0 = hartId, a1 = opaque (0xCAFE0000 | hartId)
            Asm secAsm = new Asm(secPc);
            secAsm.li32(18, (int) mb); // s2 = mb (zero-extend? No, 0x8001_0000 sign-extends! Use slli/lui!)
            // Build 64-bit unsigned address cleanly using a helper!
            secAsm = new Asm(secPc);
            secAsm.liU32(18, mb); // s2 = mb
            secAsm.liU32(19, trapPc); // s3 = trapPc
            secAsm.liU32(20, smcPc); // s4 = smcPc
            // Store opaque into mb + 0x28 + hartId * 8
            secAsm.slli(5, 10, 3);
            secAsm.addi(6, 18, 0x28);
            secAsm.add(6, 6, 5);
            secAsm.sd(11, 6, 0);
            // Set stvec = trapPc, sscratch = mb
            secAsm.csrrw(0, CsrFile.CSR_STVEC, 19);
            secAsm.csrrw(0, CsrFile.CSR_SSCRATCH, 18);
            // Enable SIE.SSIE (bit 1 = 2) and SSTATUS.SIE (bit 1 = 2)
            secAsm.addi(5, 0, 2);
            secAsm.csrrs(0, CsrFile.CSR_SIE, 5);
            secAsm.csrrs(0, CsrFile.CSR_SSTATUS, 5);
            // Signal ready_count++
            secAsm.addi(5, 0, 1);
            secAsm.amoaddD(0, 18, 5);
            // WFI loop until ipi_count >= 3 (every secondary hart received its IPI!)
            int waitIpi = secAsm.pc();
            secAsm.ld(6, 18, 0x08);
            secAsm.addi(7, 0, 3);
            int gotAllIpis = secAsm.pc() + 12; // skip wfi + j
            secAsm.bge(6, 7, gotAllIpis);
            secAsm.wfi();
            secAsm.jal(0, waitIpi);
            // Call smcPc (0x111) 16 times to guarantee it is JIT-compiled into this hart's private cache!
            secAsm.addi(21, 0, 16);
            int warmSmc = secAsm.pc();
            secAsm.jalr(1, 20, 0); // a0 = foo()
            secAsm.addi(6, 0, 0x111);
            int okWarm = secAsm.pc() + 12;
            secAsm.beq(10, 6, okWarm);
            secAsm.addi(7, 0, 1);
            secAsm.sd(7, 18, 0x48); // hsm_err_flag = 1
            secAsm.addi(21, 21, -1);
            secAsm.bne(21, 0, warmSmc);
            // Increment smc_ready_flag (mb + 0x10)
            secAsm.addi(6, 18, 0x10);
            secAsm.addi(5, 0, 1);
            secAsm.amoaddD(0, 6, 5);
            // Spin until smc_go_flag (mb + 0x18) != 0 (also keeps hart active during Hart 0's patch + RFENCE!)
            int waitSmcGo = secAsm.pc();
            secAsm.ld(6, 18, 0x18);
            secAsm.beq(6, 0, waitSmcGo);
            // Now call foo() again -> MUST return 0x222 (proving cross-hart SMC + RFENCE_I!)
            secAsm.jalr(1, 20, 0);
            secAsm.addi(6, 0, 0x222);
            int smcMatched = secAsm.pc() + 12;
            secAsm.beq(10, 6, smcMatched);
            secAsm.addi(7, 0, 2);
            secAsm.sd(7, 18, 0x48); // hsm_err_flag = 2 (stale code!)
            // Increment smc_new_seen (mb + 0x20)
            secAsm.addi(6, 18, 0x20);
            secAsm.addi(5, 0, 1);
            secAsm.amoaddD(0, 6, 5);
            // Call SBI HSM hart_stop (EID=0x48534D, FID=1)
            secAsm.liU32(17, SbiHandler.EID_HSM);
            secAsm.addi(16, 0, 1);
            secAsm.ecall();
            int deadLoop = secAsm.pc();
            secAsm.wfi();
            secAsm.jal(0, deadLoop);
            byte[] secBytes = secAsm.toBytes();
            ram.writeBytes(secPc, secBytes, 0, secBytes.length);

            // --- Hart 0 Coordinator Program at 0x8000_2000 ---
            Asm h0Asm = new Asm(h0Pc);
            h0Asm.liU32(18, mb); // s2 = mb
            h0Asm.liU32(19, secPc); // s3 = secPc
            h0Asm.liU32(20, smcPc); // s4 = smcPc

            // 1. Check hart_get_status(1..3) == STOPPED (1) and record to mb+0x50..0x60
            for (int h = 1; h < 4; h++) {
                h0Asm.addi(10, 0, h);
                h0Asm.liU32(17, SbiHandler.EID_HSM);
                h0Asm.addi(16, 0, 2); // FID 2 = hart_get_status
                h0Asm.ecall();
                h0Asm.sd(11, 18, 0x50 + (h - 1) * 8);
            }

            // 2. Start harts 1..3 via SBI HSM hart_start(h, secPc, 0xCAFE0000 | h)
            for (int h = 1; h < 4; h++) {
                h0Asm.addi(10, 0, h);
                h0Asm.mv(11, 19);
                h0Asm.liU32(12, 0xCAFE_0000L | h);
                h0Asm.liU32(17, SbiHandler.EID_HSM);
                h0Asm.addi(16, 0, 0); // FID 0 = hart_start
                h0Asm.ecall();
            }

            // 3. Wait until ready_count == 3
            int waitReady = h0Asm.pc();
            h0Asm.ld(5, 18, 0x00);
            h0Asm.addi(6, 0, 3);
            h0Asm.blt(5, 6, waitReady);

            // 4. Send IPI to harts 1..3 via SBI sPI (EID=0x735049, FID=0, mask=0b1110, base=0)
            h0Asm.addi(10, 0, 0x0E);
            h0Asm.addi(11, 0, 0);
            h0Asm.liU32(17, SbiHandler.EID_SPI);
            h0Asm.addi(16, 0, 0);
            h0Asm.ecall();

            // 5. Wait until all 3 secondary harts warmed their JIT cache (smc_ready_flag == 3)
            int waitSmcReady = h0Asm.pc();
            h0Asm.ld(5, 18, 0x10);
            h0Asm.addi(6, 0, 3);
            h0Asm.blt(5, 6, waitSmcReady);

            // 6. Patch smcPc instruction word in guest RAM + execute SBI RFNC remote_fence_i + remote_sfence_vma!
            h0Asm.liU32(5, patchedAddi & 0xFFFF_FFFFL);
            h0Asm.sw(5, 20, 0);
            h0Asm.fence(0xF, 0xF);
            // SBI RFNC remote_fence_i (EID=0x52464E43, FID=0, mask=0x0E, base=0)
            h0Asm.addi(10, 0, 0x0E);
            h0Asm.addi(11, 0, 0);
            h0Asm.liU32(17, SbiHandler.EID_RFNC);
            h0Asm.addi(16, 0, 0);
            h0Asm.ecall();
            // SBI RFNC remote_sfence_vma (EID=0x52464E43, FID=1, mask=0x0E, base=0, start=0, size=-1)
            h0Asm.addi(10, 0, 0x0E);
            h0Asm.addi(11, 0, 0);
            h0Asm.addi(12, 0, 0);
            h0Asm.addi(13, 0, -1);
            h0Asm.liU32(17, SbiHandler.EID_RFNC);
            h0Asm.addi(16, 0, 1);
            h0Asm.ecall();

            // 7. Release secondary harts (smc_go_flag = 1)
            h0Asm.addi(5, 0, 1);
            h0Asm.sd(5, 18, 0x18);

            // 8. Wait until all 3 secondary harts observed patched code (smc_new_seen == 3)
            int waitSmcSeen = h0Asm.pc();
            h0Asm.ld(5, 18, 0x20);
            h0Asm.addi(6, 0, 3);
            h0Asm.blt(5, 6, waitSmcSeen);

            // 9. Wait until all 3 secondary harts report HSM_STATE_STOPPED (1)
            for (int h = 1; h < 4; h++) {
                int waitStopped = h0Asm.pc();
                h0Asm.addi(10, 0, h);
                h0Asm.liU32(17, SbiHandler.EID_HSM);
                h0Asm.addi(16, 0, 2);
                h0Asm.ecall();
                h0Asm.addi(6, 0, (int) SbiHandler.HSM_STATE_STOPPED);
                h0Asm.bne(11, 6, waitStopped);
                h0Asm.sd(11, 18, 0x68 + (h - 1) * 8);
            }

            // 10. Clean SBI SRST shutdown (EID=0x53525354, FID=0, type=0, reason=0)
            h0Asm.addi(10, 0, 0);
            h0Asm.addi(11, 0, 0);
            h0Asm.liU32(17, SbiHandler.EID_SRST);
            h0Asm.addi(16, 0, 0);
            h0Asm.ecall();
            byte[] h0Bytes = h0Asm.toBytes();
            ram.writeBytes(h0Pc, h0Bytes, 0, h0Bytes.length);

            configureSModeLinuxHart0(arch, h0Pc);

            // Drive lightweight coordinator ticks (simulating 20 TPS MC ticks) until clean SBI shutdown!
            long deadline = System.nanoTime() + 15_000_000_000L;
            boolean sawShutdown = false;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = arch.runThreaded(false);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError("SMP SBI test errored: " + ((ExecutionResult.Error) res).message);
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    assertFalse("Expected shutdown (reboot=false)", ((ExecutionResult.Shutdown) res).reboot);
                    sawShutdown = true;
                    break;
                }
                Thread.sleep(5L);
            }
            assertTrue("Expected 4-hart SBI HSM/sPI/RFNC/SMC program to finish with SBI SRST shutdown", sawShutdown);

            assertEquals("Guest reported HSM/SMC failure flag!", 0L, ram.read64(mb + 0x48L));
            assertEquals("All 3 secondary harts must become ready", 3L, ram.read64(mb + 0x00L));
            assertEquals("All 3 secondary harts must receive SSIP IPI", 3L, ram.read64(mb + 0x08L));
            assertEquals("All 3 secondary harts must warm JIT on 0x111", 3L, ram.read64(mb + 0x10L));
            assertEquals("All 3 secondary harts must execute patched 0x222", 3L, ram.read64(mb + 0x20L));
            for (int h = 1; h < 4; h++) {
                assertEquals(
                    "Opaque arg mismatch on hart " + h,
                    0xCAFE_0000L | h,
                    ram.read64(mb + 0x28L + (long) h * 8L));
                assertEquals(
                    "Initial HSM status for hart " + h,
                    SbiHandler.HSM_STATE_STOPPED,
                    ram.read64(mb + 0x50L + (long) (h - 1) * 8L));
                assertEquals(
                    "Post-stop HSM status for hart " + h,
                    SbiHandler.HSM_STATE_STOPPED,
                    ram.read64(mb + 0x68L + (long) (h - 1) * 8L));
                assertEquals(NativeCpuBridge.HART_STATE_STOPPED, arch.getHartState(h));
            }
            assertEquals(
                "Expected zero C-interpreter fallback steps!",
                0L,
                arch.getExecutionDiagnostics()
                    .getJitFallbackSteps());
        } finally {
            arch.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test 3: Multi-Hart ClintDevice, PlicDevice, DeviceTreeBuilder & FwCfg
    // -------------------------------------------------------------------------

    @Test
    public void testMultiHartClintPlicDtbAndFwCfg() throws Exception {
        // 3A. Multi-hart CLINT (4 harts)
        ClintDevice clint = new ClintDevice(4);
        assertEquals(4, clint.getNumHarts());
        CsrFile[] csrs = new CsrFile[4];
        for (int h = 0; h < 4; h++) {
            csrs[h] = new CsrFile();
            csrs[h].setHartId(h);
            assertEquals(h, csrs[h].read(CsrFile.CSR_MHARTID, 0L));
            clint.attachHartCsrs(h, csrs[h]);
        }
        final int[] wokenCount = new int[4];
        clint.setHartWakeListener(new ClintDevice.HartWakeListener() {

            @Override
            public void onHartIrq(int hartId, long setMipBits, long clearMipBits) {
                if (setMipBits != 0L) {
                    wokenCount[hartId]++;
                }
            }
        });
        clint.write32(ClintDevice.MSIP_OFFSET + 8L, 1); // hart 2 MSIP
        assertEquals(0, clint.getMsip(0));
        assertEquals(0, clint.getMsip(1));
        assertEquals(1, clint.getMsip(2));
        assertEquals(0, clint.getMsip(3));
        assertEquals(1, wokenCount[2]);
        assertTrue((csrs[2].getMip() & CsrFile.MIP_MSIP) != 0L);
        assertEquals(0L, csrs[1].getMip() & CsrFile.MIP_MSIP);

        clint.write64(ClintDevice.MTIMECMP_OFFSET + 3L * 8L, 50_000L);
        assertEquals(5_000_000L, clint.nextDeadlineNanos(3, 10_000_000L));
        clint.tick(50_000L, csrs[0]);
        assertTrue((csrs[3].getMip() & CsrFile.MIP_MTIP) != 0L);
        assertEquals(0L, clint.nextDeadlineNanos(3, 10_000_000L));

        NBTTagCompound clintNbt = new NBTTagCompound();
        clint.save(clintNbt);
        ClintDevice clint2 = new ClintDevice(4);
        clint2.load(clintNbt);
        assertEquals(1, clint2.getMsip(2));
        assertEquals(50_000L, clint2.getMtimecmp(3));
        assertEquals(50_000L, clint2.getMtime());

        // 3B. Multi-hart PLIC (4 harts = 8 contexts)
        PlicDevice plic = new PlicDevice(4);
        assertEquals(4, plic.getNumHarts());
        assertEquals(8, plic.getNumContexts());
        final int[] plicWoken = new int[4];
        plic.setHartWakeListener(new PlicDevice.HartWakeListener() {

            @Override
            public void onHartIrq(int hartId, long setMipBits, long clearMipBits) {
                if (setMipBits != 0L) {
                    plicWoken[hartId]++;
                }
            }
        });
        // Enable IRQ 10 on hart 2 S-mode (context 2*2 + 1 = 5), priority = 3, threshold = 0
        plic.write32(10L * 4L, 3);
        plic.write32(0x002000L + 5L * 0x80L, 1 << 10);
        plic.write32(0x200000L + 5L * 0x1000L, 0);
        plic.setIrqLevel(10, true);
        assertEquals(0L, plic.getPendingMipBitsForHart(0));
        assertEquals(0L, plic.getPendingMipBitsForHart(1));
        assertEquals(CsrFile.MIP_SEIP, plic.getPendingMipBitsForHart(2));
        assertEquals(0L, plic.getPendingMipBitsForHart(3));
        assertTrue("Hart 2 must be woken by PLIC IRQ 10", plicWoken[2] >= 1);
        assertEquals(0, plicWoken[0]);
        int claimed = plic.read32(0x200000L + 5L * 0x1000L + 4L);
        assertEquals(10, claimed);
        assertEquals(0L, plic.getPendingMipBitsForHart(2));
        plic.setIrqLevel(10, false);
        plic.write32(0x200000L + 5L * 0x1000L + 4L, claimed);

        NBTTagCompound plicNbt = new NBTTagCompound();
        plic.save(plicNbt);
        PlicDevice plic2 = new PlicDevice(4);
        plic2.load(plicNbt);
        assertEquals(3, plic2.read32(10L * 4L));
        assertEquals(1 << 10, plic2.read32(0x002000L + 5L * 0x80L));

        // 3C. Multi-hart DTB (1-hart vs 4-hart)
        byte[] dtb1 = DeviceTreeBuilder.build(
            new DeviceTreeBuilder.Config(RAM_BASE, RAM_64M).setEdk2Mode(true)
                .setNumHarts(1));
        byte[] dtb4 = DeviceTreeBuilder.build(
            new DeviceTreeBuilder.Config(RAM_BASE, RAM_64M).setEdk2Mode(true)
                .setNumHarts(4));
        String s1 = new String(dtb1, StandardCharsets.ISO_8859_1);
        String s4 = new String(dtb4, StandardCharsets.ISO_8859_1);
        assertTrue(s1.contains("cpu@0"));
        assertFalse(s1.contains("cpu@1"));
        assertFalse(s1.contains("cpu-map"));
        assertTrue(s4.contains("cpu@0"));
        assertTrue(s4.contains("cpu@1"));
        assertTrue(s4.contains("cpu@2"));
        assertTrue(s4.contains("cpu@3"));
        assertTrue(s4.contains("cpu-map"));
        assertTrue(s4.contains("cluster0"));
        assertTrue(s4.contains("core3"));

        // 3D. QemuFwCfgMmioDevice NB_CPUS & MAX_CPUS
        RamMemory ram = new RamMemory(RAM_BASE, 1024 * 1024);
        QemuFwCfgMmioDevice fwCfg = new QemuFwCfgMmioDevice(ram, 0, false);
        fwCfg.setNumHarts(4);
        assertEquals(4, readFwCfgLe16(fwCfg, QemuFwCfgMmioDevice.FW_CFG_NB_CPUS));
        assertEquals(4, readFwCfgLe16(fwCfg, QemuFwCfgMmioDevice.FW_CFG_MAX_CPUS));
        NBTTagCompound fwNbt = fwCfg.saveState();
        QemuFwCfgMmioDevice fwCfg2 = new QemuFwCfgMmioDevice(ram, 0, false);
        fwCfg2.loadState(fwNbt);
        assertEquals(4, fwCfg2.getNumHarts());
        assertEquals(4, readFwCfgLe16(fwCfg2, QemuFwCfgMmioDevice.FW_CFG_NB_CPUS));
        assertEquals(4, readFwCfgLe16(fwCfg2, QemuFwCfgMmioDevice.FW_CFG_MAX_CPUS));
    }

    // -------------------------------------------------------------------------
    // Test 4: Snapshot v3 4-Hart Save/Restore + v2 1-Hart Backward Compatibility
    // -------------------------------------------------------------------------

    @Test
    public void testSnapshotV3FourHartRoundTripAndV2BackwardCompat() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        // --- Part 4A: 4-Hart Snapshot v3 Round-Trip ---
        String vmId = "vm-snap-v3-" + shortUuid();
        final long loopPc = RAM_BASE + 0x2000L;
        final long secPc = RAM_BASE + 0x3000L;
        final long cntAddr = RAM_BASE + 0x1_0000L;

        Asm h0Asm = new Asm(loopPc);
        // Hart 0 starts hart 1 via SBI HSM, then loops incrementing cntAddr
        h0Asm.addi(10, 0, 1);
        h0Asm.liU32(11, secPc);
        h0Asm.liU32(12, 0x1234_5678L);
        h0Asm.liU32(17, SbiHandler.EID_HSM);
        h0Asm.addi(16, 0, 0);
        h0Asm.ecall();
        h0Asm.liU32(18, cntAddr);
        h0Asm.liU32(25, 0xDEAD_BEEFL); // marker in s9 (x25)
        int h0Spin = h0Asm.pc();
        h0Asm.addi(5, 0, 1);
        h0Asm.amoaddD(0, 18, 5);
        h0Asm.wfi();
        h0Asm.jal(0, h0Spin);

        Asm h1Asm = new Asm(secPc);
        h1Asm.liU32(18, cntAddr + 8L);
        h1Asm.liU32(26, 0xBEEF_CAFEL); // marker in s10 (x26)
        int h1Spin = h1Asm.pc();
        h1Asm.addi(5, 0, 1);
        h1Asm.amoaddD(0, 18, 5);
        h1Asm.wfi();
        h1Asm.jal(0, h1Spin);

        NBTTagCompound savedRoot = new NBTTagCompound();
        SimEnv env1 = new SimEnv(vmId);
        RiscVArchitecture arch1 = env1.createArch(RAM_16M);
        arch1.setSmpHartsForTest(4);
        arch1.setDecoupledCpuModeForTest(true);
        assertTrue(arch1.initialize());
        try {
            RamMemory ram1 = arch1.getCpu()
                .getRam();
            ram1.writeBytes(loopPc, h0Asm.toBytes(), 0, h0Asm.toBytes().length);
            ram1.writeBytes(secPc, h1Asm.toBytes(), 0, h1Asm.toBytes().length);
            configureSModeLinuxHart0(arch1, loopPc);

            long deadline = System.nanoTime() + 5_000_000_000L;
            while (System.nanoTime() < deadline) {
                arch1.runThreaded(false);
                if (arch1.getHartState(1) == NativeCpuBridge.HART_STATE_STARTED && ram1.read64(cntAddr + 8L) > 0L) {
                    break;
                }
                Thread.sleep(5L);
            }
            assertEquals(NativeCpuBridge.HART_STATE_STARTED, arch1.getHartState(1));
            assertTrue("Hart 1 must have executed before snapshot", ram1.read64(cntAddr + 8L) > 0L);

            arch1.markPendingUnloadSnapshot();
            arch1.save(savedRoot);
        } finally {
            arch1.close();
        }
        assertZeroHartThreadsAlive();

        // Restore into a fresh architecture configured for 1 hart initially -> must auto-upgrade to 4 harts!
        SimEnv env2 = new SimEnv(vmId);
        RiscVArchitecture arch2 = env2.createArch(RAM_16M);
        arch2.setSmpHartsForTest(1);
        arch2.setDecoupledCpuModeForTest(true);
        assertTrue(arch2.initialize());
        try {
            arch2.load(savedRoot);
            assertEquals("Restored VM must match snapshot numHarts=4", 4, arch2.getNumHarts());
            assertEquals(NativeCpuBridge.HART_STATE_STARTED, arch2.getHartState(0));
            assertEquals(NativeCpuBridge.HART_STATE_STARTED, arch2.getHartState(1));
            assertEquals(NativeCpuBridge.HART_STATE_STOPPED, arch2.getHartState(2));
            assertEquals(NativeCpuBridge.HART_STATE_STOPPED, arch2.getHartState(3));
            assertEquals(0xDEAD_BEEFL & 0xFFFF_FFFFL, arch2.getHartCpu(0).getReg(25) & 0xFFFF_FFFFL);
            assertEquals(0xBEEF_CAFEL & 0xFFFF_FFFFL, arch2.getHartCpu(1).getReg(26) & 0xFFFF_FFFFL);
            assertEquals(1L, arch2.getHartCpu(1).getCsrs().read(CsrFile.CSR_MHARTID, 0L));
            assertEquals(3L, arch2.getHartCpu(3).getCsrs().read(CsrFile.CSR_MHARTID, 0L));

            // Verify restored hart 1 resumes live execution cleanly!
            long beforeH1 = arch2.getCpu()
                .getRam()
                .read64(cntAddr + 8L);
            arch2.runThreaded(false);
            // Send IPI via CLINT MSIP to wake both harts from WFI
            arch2.getClint()
                .setSbiIpi(1, true, arch2.getHartCpu(1).getCsrs());
            long resumeDeadline = System.nanoTime() + 3_000_000_000L;
            while (System.nanoTime() < resumeDeadline) {
                arch2.getClint()
                    .setSbiIpi(1, true, arch2.getHartCpu(1).getCsrs());
                if (arch2.getCpu()
                    .getRam()
                    .read64(cntAddr + 8L) > beforeH1) {
                    break;
                }
                Thread.sleep(5L);
            }
            assertTrue(
                "Restored hart 1 must continue executing after Snapshot v3 restore",
                arch2.getCpu()
                    .getRam()
                    .read64(cntAddr + 8L) > beforeH1);
        } finally {
            arch2.close();
        }
        assertZeroHartThreadsAlive();

        // --- Part 4B: Legacy v2 (1-Hart) Snapshot Backward Compatibility ---
        String v2VmId = "vm-snap-v2-" + shortUuid();
        NBTTagCompound v2Meta = new NBTTagCompound();
        SimEnv envV2Src = new SimEnv(v2VmId);
        RiscVArchitecture src = envV2Src.createArch(RAM_16M);
        src.setSmpHartsForTest(1);
        assertTrue(src.initialize());
        File v2SnapFile = new File(snapshotDir, v2VmId + ".ocsnap");
        String v2SnapId;
        try {
            RamMemory srcRam = src.getCpu()
                .getRam();
            srcRam.write64(RAM_BASE + 0x4000L, 0x1122_3344_5566_7788L);
            src.getCpu()
                .reset(RAM_BASE + 0x2000L);
            src.getCpu()
                .setReg(27, 0xABCD_1234L);
            NBTTagCompound cpuTag = new NBTTagCompound();
            src.getCpu()
                .saveStateWithoutRam(cpuTag);
            v2Meta.setBoolean("initialized", true);
            v2Meta.setBoolean("linuxMode", true);
            v2Meta.setTag("cpu", cpuTag);
            // Explicitly omit NBT_SNAPSHOT_FORMAT_VERSION, NBT_NUM_HARTS, and NBT_HARTS_LIST (pure v2!)
            assertFalse(v2Meta.hasKey(VmSnapshotStore.NBT_NUM_HARTS));
            assertFalse(v2Meta.hasKey(VmSnapshotStore.NBT_HARTS_LIST));
            String snapUuid = UUID.randomUUID()
                .toString();
            VmSnapshotStore.SnapshotWriteResult wr = VmSnapshotStore.writeSnapshot(
                v2SnapFile,
                snapUuid,
                srcRam,
                v2Meta,
                null,
                Collections.<VmSnapshotStore.InlineBlockPayload>emptyList());
            v2SnapId = wr.snapshotId;
        } finally {
            src.close();
        }

        NBTTagCompound v2Pointer = new NBTTagCompound();
        NBTTagCompound v2Root = new NBTTagCompound();
        v2Root.setInteger("memoryBytes", RAM_16M);
        v2Root.setLong("memoryBytesLong", RAM_16M);
        v2Root.setBoolean("initialized", false);
        v2Root.setBoolean("linuxMode", false);
        v2Root.setBoolean("coldBootOnReload", false);
        v2Root.setString("extSnapId", v2SnapId);
        v2Root.setString("extSnapFile", v2SnapFile.getName());
        v2Pointer.setTag("ocRiscV", v2Root);

        SimEnv envV2Dst = new SimEnv(v2VmId);
        RiscVArchitecture dst = envV2Dst.createArch(RAM_16M);
        dst.setSmpHartsForTest(4); // starts 4-hart, must seamlessly restore legacy 1-hart v2 snapshot!
        assertTrue(dst.initialize());
        try {
            dst.load(v2Pointer);
            assertEquals("Legacy v2 snapshot must restore cleanly as 1-hart", 1, dst.getNumHarts());
            assertTrue(dst.isInitialized());
            assertTrue(dst.isLinuxMode());
            assertEquals(0xABCD_1234L, dst.getCpu().getReg(27));
            assertEquals(
                0x1122_3344_5566_7788L,
                dst.getCpu()
                    .getRam()
                    .read64(RAM_BASE + 0x4000L));
        } finally {
            dst.close();
        }
    }

    // -------------------------------------------------------------------------
    // Test 5: Decoupled vCPU Daemon Mode + Sub-ms WFI Wakeup + Zero Thread Leak
    // -------------------------------------------------------------------------

    @Test
    public void testDecoupledVcpuSubMsWfiWakeupAndZeroThreadLeak() throws Exception {
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        SimEnv env = new SimEnv("vm-wfi-wake-" + shortUuid());
        RiscVArchitecture arch = env.createArch(RAM_16M);
        arch.setSmpHartsForTest(1);
        arch.setDecoupledCpuModeForTest(true);
        assertTrue(arch.initialize());

        try {
            final long codeBase = RAM_BASE + 0x2000L;
            final long trapBase = RAM_BASE + 0x3000L;
            final long uartBase = Uart16550Device.BASE_ADDR;
            final long plicBase = PlicDevice.BASE_ADDR;

            // S-mode guest:
            // 1. Enables UART RX IRQ (IER=1) & PLIC IRQ 10 for hart 0 S-mode (ctx 1)
            // 2. Enables SIE.SEIE (1<<9) + SSTATUS.SIE (1<<1)
            // 3. Loops on WFI; when woken by UART RX IRQ, reads RBR and echoes char + 1 to THR!
            Asm trapAsm = new Asm(trapBase);
            trapAsm.liU32(28, plicBase + 0x201004L); // ctx 1 claim/complete
            trapAsm.lw(29, 28, 0); // claim IRQ
            trapAsm.liU32(30, uartBase);
            trapAsm.lbu(31, 30, 0); // read RBR
            trapAsm.addi(31, 31, 1); // echo + 1
            trapAsm.sb(31, 30, 0); // write THR
            trapAsm.sw(29, 28, 0); // complete IRQ
            trapAsm.sret();

            Asm mainAsm = new Asm(codeBase);
            mainAsm.liU32(5, trapBase);
            mainAsm.csrrw(0, CsrFile.CSR_STVEC, 5);
            // PLIC priority[10] = 1
            mainAsm.liU32(5, plicBase + 10L * 4L);
            mainAsm.addi(6, 0, 1);
            mainAsm.sw(6, 5, 0);
            // PLIC enable[ctx 1] |= (1<<10)
            mainAsm.liU32(5, plicBase + 0x2080L);
            mainAsm.addi(6, 0, 1 << 10);
            mainAsm.sw(6, 5, 0);
            // PLIC threshold[ctx 1] = 0
            mainAsm.liU32(5, plicBase + 0x201000L);
            mainAsm.sw(0, 5, 0);
            // UART IER = 1 (RDA interrupt)
            mainAsm.liU32(5, uartBase);
            mainAsm.addi(6, 0, 1);
            mainAsm.sb(6, 5, 1);
            // SIE = SEIE (0x200), SSTATUS |= SIE (2)
            mainAsm.addi(6, 0, 0x200);
            mainAsm.csrrs(0, CsrFile.CSR_SIE, 6);
            mainAsm.addi(6, 0, 2);
            mainAsm.csrrs(0, CsrFile.CSR_SSTATUS, 6);
            // Signal ready by writing 'R' to UART THR
            mainAsm.addi(6, 0, 'R');
            mainAsm.sb(6, 5, 0);
            int wfiLoop = mainAsm.pc();
            mainAsm.wfi();
            mainAsm.jal(0, wfiLoop);

            RamMemory ram = arch.getCpu()
                .getRam();
            ram.writeBytes(codeBase, mainAsm.toBytes(), 0, mainAsm.toBytes().length);
            ram.writeBytes(trapBase, trapAsm.toBytes(), 0, trapAsm.toBytes().length);
            configureSModeLinuxHart0(arch, codeBase);

            final ByteArrayOutputStream captured = new ByteArrayOutputStream();
            final CountDownLatch readyLatch = new CountDownLatch(1);
            final CountDownLatch echoLatch = new CountDownLatch(1);
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (captured) {
                        captured.write(bytes, 0, bytes.length);
                        for (int i = 0; i < bytes.length; i++) {
                            if (bytes[i] == 'R') {
                                readyLatch.countDown();
                            } else if (bytes[i] == 'B') {
                                echoLatch.countDown();
                            }
                        }
                    }
                }
            });

            // Coordinator runThreaded() MUST return Sleep(1) immediately without blocking!
            long coordT0 = System.nanoTime();
            ExecutionResult res = arch.runThreaded(false);
            long coordUs = (System.nanoTime() - coordT0) / 1000L;
            assertTrue("Decoupled coordinator must return Sleep(1)", res instanceof ExecutionResult.Sleep);
            assertEquals(1, ((ExecutionResult.Sleep) res).ticks);
            assertTrue("Coordinator must not block (took " + coordUs + " us)", coordUs < 25_000L);
            assertTrue(arch.isDecoupledCpuModeActive());

            assertTrue("Guest must emit 'R' and enter WFI", readyLatch.await(3, TimeUnit.SECONDS));
            // Let guest settle deeply into WFI park!
            Thread.sleep(20L);

            // Inject UART RX byte 'A' without calling runThreaded() at all!
            // Guest MUST wake immediately via PLIC HartWakeListener + unparkHart(0) and echo 'B' in < 10 ms!
            long wakeT0 = System.nanoTime();
            arch.getUart()
                .pushRxBytes(new byte[] { 'A' });
            assertTrue("WFI-parked vCPU must wake and echo 'B'", echoLatch.await(2, TimeUnit.SECONDS));
            long wakeUs = (System.nanoTime() - wakeT0) / 1000L;
            assertTrue(
                "Expected sub-15ms WFI wakeup latency (eliminating 50ms tick lag), got " + wakeUs + " us",
                wakeUs < 15_000L);
        } finally {
            arch.close();
        }
        assertZeroHartThreadsAlive();
    }

    // -------------------------------------------------------------------------
    // Test 6: Singleplayer Direct Swapchain Text Retention & Zero-Remote Skip
    // -------------------------------------------------------------------------

    @Test
    public void testSingleplayerDirectSwapchainTextRetentionAndZeroRemoteSkip() throws Exception {
        final ScreenT4DirectSwapchain swapchain = new ScreenT4DirectSwapchain();
        final boolean[] fakeRemoteViewers = new boolean[] { false };
        final int[] deactivateCalls = new int[] { 0 };

        TileEntityScreenT4 singleplayerScreen = new TileEntityScreenT4() {

            @Override
            public TileEntityScreenT4 getOrigin() {
                return this;
            }

            @Override
            public boolean isUnloadedOrInvalid() {
                return false;
            }

            @Override
            protected boolean isIntegratedServerSingleplayer() {
                return true;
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
            public boolean hasRemoteNetworkViewers() {
                return fakeRemoteViewers[0];
            }

            @Override
            public void deactivateDirectSwapchain() {
                deactivateCalls[0]++;
                swapchain.deactivate();
            }
        };

        SimEnv env = new SimEnv("vm-t4-direct-" + shortUuid());
        env.addComponent("gpu-1", "gpu", new DummyEnvironment());
        env.addComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, singleplayerScreen);
        RiscVArchitecture arch = env.createArch(RAM_16M);
        arch.setSmpHartsForTest(1);
        arch.setDecoupledCpuModeForTest(false);
        assertTrue(arch.initialize());
        try {
            // Configure linuxMode + attach T4 display devices
            final long codeBase = RAM_BASE + 0x2000L;
            Asm idleAsm = new Asm(codeBase);
            idleAsm.wfi();
            idleAsm.jal(0, (int) codeBase);
            arch.getCpu()
                .getRam()
                .writeBytes(codeBase, idleAsm.toBytes(), 0, idleAsm.toBytes().length);

            // Attach T4 framebuffer & direct listeners via reflection or package helper
            Method attachT4 = RiscVArchitecture.class.getDeclaredMethod("attachScreenT4Display", IScreenT4Host.class);
            attachT4.setAccessible(true);
            attachT4.invoke(arch, singleplayerScreen);
            configureSModeLinuxHart0(arch, codeBase);

            // 1. Start in Text Mode: directSwapchain MUST activate & stay active (NEVER deactivated!)
            singleplayerScreen.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_TEXT);
            arch.getConsoleBridge()
                .feedOutput("Alpine 3.25 SMP Direct Swapchain!\r\n");
            assertTrue(arch.syncT4DisplayOnServerThread());
            assertTrue("Text mode MUST keep direct swapchain active", swapchain.isActive());
            assertEquals("Text mode must NEVER call deactivateDirectSwapchain()", 0, deactivateCalls[0]);
            long textFrameSeq = swapchain.getPublishedFrameSeq();
            assertTrue("Text frame must be published to direct swapchain", textFrameSeq > 0L);

            // 2. Switch to Pixel Mode (FramebufferDevice) with ZERO remote viewers:
            //    Direct swapchain publishes pixels, while ScreenT4Buffer pixel copy is SKIPPED!
            FramebufferDevice fb = arch.getFramebuffer();
            assertNotNull(fb);
            singleplayerScreen.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_PIXEL);
            fb.write32(0, 0x00FF2244); // top-left pixel
            int beforePixel0 = singleplayerScreen.getBuffer()
                .getPixel(0, 0);
            arch.syncT4DisplayOnServerThread();
            assertTrue("Pixel mode must keep direct swapchain active", swapchain.isActive());
            assertTrue(
                "Pixel frame must publish to direct swapchain",
                swapchain.getPublishedFrameSeq() > textFrameSeq);
            // Write a second pixel with direct swapchain ALREADY active and zero remote viewers ->
            // ScreenT4Buffer must NOT receive the redundant copy!
            fb.write32(4, 0x0011CC33);
            long seqBeforeSecond = swapchain.getPublishedFrameSeq();
            arch.syncT4DisplayOnServerThread();
            assertTrue(swapchain.getPublishedFrameSeq() > seqBeforeSecond);
            assertEquals(
                "Zero remote viewers must skip redundant ScreenT4Buffer copy",
                beforePixel0,
                singleplayerScreen.getBuffer()
                    .getPixel(0, 0));

            // 3. When a remote network viewer joins, ScreenT4Buffer MUST be synced cleanly!
            fakeRemoteViewers[0] = true;
            arch.syncT4DisplayOnServerThread();
            assertEquals(
                0x00FF2244,
                singleplayerScreen.getBuffer()
                    .getPixel(0, 0) & 0x00FF_FFFF);
            assertEquals(
                0x0011CC33,
                singleplayerScreen.getBuffer()
                    .getPixel(1, 0) & 0x00FF_FFFF);

            // 4. Switch BACK from Pixel Mode -> Text Mode:
            //    MUST NOT call deactivateDirectSwapchain()! Swapchain stays active seamlessly!
            fakeRemoteViewers[0] = false;
            singleplayerScreen.getBuffer()
                .setDisplayMode(ScreenT4Buffer.MODE_TEXT);
            long seqBeforeReturn = swapchain.getPublishedFrameSeq();
            arch.getConsoleBridge()
                .feedOutput("Back in Text Mode!\r\n");
            arch.syncT4DisplayOnServerThread();
            assertTrue("Switching Pixel -> Text must keep direct swapchain active!", swapchain.isActive());
            assertEquals("Switching Pixel -> Text must NOT call deactivateDirectSwapchain()", 0, deactivateCalls[0]);
            assertTrue(
                "Text mode return must publish fresh frame directly to swapchain",
                swapchain.getPublishedFrameSeq() > seqBeforeReturn);
        } finally {
            arch.close();
        }
        assertFalse("close() MUST deactivate direct swapchain", swapchain.isActive());
    }

    // -------------------------------------------------------------------------
    // Test 7: LIVE 4-Hart Alpine Linux 3.25 Boot, nproc == 4 & Parallel Scaling
    // -------------------------------------------------------------------------

    private static final class AlpineBenchResult {

        long bootMs;
        long parallelWorkMs;
        int nproc;
        long jitExecSteps;
        long jitFallbackSteps;
        boolean sawSmpFour;
    }

    @Test
    public void testLiveFourHartAlpineLinuxSmpAndScaling() throws Exception {
        Assume.assumeTrue("Real Alpine .svhd required at " + REAL_ALPINE_SVHD, REAL_ALPINE_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        // Phase A: Full default Alpine 3.25 OpenRC boot on 4 harts -> localhost login:
        AlpineBenchResult full4 = runAlpineFullBoot(4);
        // Phase B: 4-hart vs 1-hart interactive shell (nproc + 4-worker parallel SHA-256 scaling)
        AlpineBenchResult shell4 = runAlpineParallelBench(4);
        AlpineBenchResult shell1 = runAlpineParallelBench(1);

        double speedup = (shell4.parallelWorkMs > 0L)
            ? ((double) shell1.parallelWorkMs / (double) shell4.parallelWorkMs)
            : 0.0D;
        System.out.printf(
            Locale.ROOT,
            "[ALPINE-SMP-PROOF] 4-hart full OpenRC boot -> localhost login: %dms (smp4=%s fallback=%d jitSteps=%d)%n",
            full4.bootMs,
            full4.sawSmpFour,
            full4.jitFallbackSteps,
            full4.jitExecSteps);
        System.out.printf(
            Locale.ROOT,
            "[ALPINE-SMP-SCALING] 1-hart: shellBoot=%dms work=%dms nproc=%d fallback=%d | 4-hart: shellBoot=%dms work=%dms nproc=%d fallback=%d | parallelSpeedup=%.2fx%n",
            shell1.bootMs,
            shell1.parallelWorkMs,
            shell1.nproc,
            shell1.jitFallbackSteps,
            shell4.bootMs,
            shell4.parallelWorkMs,
            shell4.nproc,
            shell4.jitFallbackSteps,
            speedup);

        assertTrue("4-hart Alpine OpenRC boot must start all 4 harts via SBI HSM", full4.sawSmpFour);
        assertEquals("4-hart Alpine OpenRC boot must have zero JIT fallback steps", 0L, full4.jitFallbackSteps);
        assertTrue("4-hart Alpine shell boot must log 'SMP: Total of 4 processors activated'", shell4.sawSmpFour);
        assertEquals("4-hart Alpine nproc must equal 4", 4, shell4.nproc);
        assertEquals("1-hart Alpine nproc must equal 1", 1, shell1.nproc);
        assertEquals("4-hart Alpine scaling must have zero JIT fallback steps", 0L, shell4.jitFallbackSteps);
        assertEquals("1-hart Alpine scaling must have zero JIT fallback steps", 0L, shell1.jitFallbackSteps);
        assertTrue(
            String.format(
                Locale.ROOT,
                "Expected strong multi-core speedup on 4-hart parallel workload (>= 2.2x), got %.2fx (1h=%dms vs 4h=%dms)",
                speedup,
                shell1.parallelWorkMs,
                shell4.parallelWorkMs),
            speedup >= 2.2D);
        assertZeroHartThreadsAlive();
    }

    private AlpineBenchResult runAlpineFullBoot(int numHarts) throws Exception {
        String hddAddr = "hdd-smp-alpine-full-" + numHarts + "h-" + shortUuid();
        String machineUuid = "vm-smp-alpine-full-" + numHarts + "h-" + shortUuid();
        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.isDirectory() || disksDir.mkdirs());
        File tmpSvhd = new File(disksDir, hddAddr + ".svhd");
        RiscVArchitecture arch = null;
        try {
            Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            long diskCapacity;
            try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(tmpSvhd, 512L * 1024L * 1024L, true)) {
                diskCapacity = probe.getSizeBytes();
            }
            SimEnv env = new SimEnv(
                machineUuid,
                RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
            env.addComponent(
                hddAddr,
                "filesystem",
                new Edk2UefiBootTest.FsHostWrapper(new Edk2UefiBootTest.HostDirOcFs(ocHddDir, diskCapacity), "alpine"));
            arch = env.createArch(RAM_256M);
            arch.setSmpHartsForTest(numHarts);
            arch.setDecoupledCpuModeForTest(true);
            assertTrue(arch.initialize());
            assertEquals(numHarts, arch.getNumHarts());

            final StringBuilder serialLog = new StringBuilder();
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (serialLog) {
                        serialLog.append(new String(bytes, StandardCharsets.ISO_8859_1));
                    }
                }
            });

            long t0 = System.nanoTime();
            bootEdk2Arch(arch);
            assertTrue(arch.isEdk2Mode());
            assertTrue(arch.isDecoupledCpuModeActive());

            boolean sentGrubEnter = false;
            boolean sawLogin = false;
            boolean sawSmpFour = false;
            long bootMs = -1L;

            long deadline = System.nanoTime() + 90_000_000_000L;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnceArch(arch);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "Alpine full " + numHarts + "-hart errored: " + ((ExecutionResult.Error) res).message
                            + "\nTail:\n"
                            + tailString(serialLog, 2000));
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    break;
                }
                String text;
                synchronized (serialLog) {
                    text = serialLog.toString();
                }
                String screen = arch.getConsoleBridge()
                    .getScreenText();
                if (!sawSmpFour && (text.contains("SMP: Total of 4 processors activated")
                    || text.contains("Brought up 1 node, 4 CPUs")
                    || text.contains("Brought up 4 CPUs"))) {
                    sawSmpFour = true;
                }
                if (!sentGrubEnter && arch.isEdk2PreOsActive()
                    && (text.contains("GNU GRUB") || screen.contains("GNU GRUB")
                        || text.contains("Loading Linux") || screen.contains("Loading Linux"))) {
                    arch.getUart()
                        .pushRxBytes("\r".getBytes(StandardCharsets.US_ASCII));
                    sentGrubEnter = true;
                }
                if (!sawLogin && (text.contains("localhost login:") || screen.contains("localhost login:"))) {
                    sawLogin = true;
                    bootMs = (System.nanoTime() - t0) / 1_000_000L;
                    if (!sawSmpFour && numHarts >= 4) {
                        boolean all4Started = true;
                        for (int h = 0; h < 4; h++) {
                            if (arch.getHartState(h) != NativeCpuBridge.HART_STATE_STARTED) {
                                all4Started = false;
                                break;
                            }
                        }
                        sawSmpFour = all4Started;
                    }
                    break;
                }
                Thread.sleep(10L);
            }

            assertTrue(
                "Alpine full " + numHarts + "-hart did not reach login!\nTail:\n" + tailString(serialLog, 2000),
                sawLogin);
            RiscVArchitecture.ExecutionDiagnostics diag = arch.getExecutionDiagnostics();
            AlpineBenchResult out = new AlpineBenchResult();
            out.bootMs = bootMs;
            out.jitExecSteps = diag.getJitExecSteps();
            out.jitFallbackSteps = diag.getJitFallbackSteps();
            out.sawSmpFour = sawSmpFour;
            return out;
        } finally {
            if (arch != null) {
                arch.close();
            }
            if (tmpSvhd.exists()) {
                tmpSvhd.delete();
            }
        }
    }

    private AlpineBenchResult runAlpineParallelBench(int numHarts) throws Exception {
        String hddAddr = "hdd-smp-alpine-" + numHarts + "h-" + shortUuid();
        String machineUuid = "vm-smp-alpine-" + numHarts + "h-" + shortUuid();
        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.isDirectory() || disksDir.mkdirs());
        File tmpSvhd = new File(disksDir, hddAddr + ".svhd");
        RiscVArchitecture arch = null;
        try {
            // Copy real Alpine .svhd into isolated /tmp/ directory (NEVER mutate original!).
            Files.copy(REAL_ALPINE_SVHD.toPath(), tmpSvhd.toPath(), StandardCopyOption.REPLACE_EXISTING);
            long diskCapacity;
            try (SparseDiskBlockBackend probe = new SparseDiskBlockBackend(tmpSvhd, 512L * 1024L * 1024L, true)) {
                diskCapacity = probe.getSizeBytes();
            }
            SimEnv env = new SimEnv(
                machineUuid,
                RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
            env.addComponent(
                hddAddr,
                "filesystem",
                new Edk2UefiBootTest.FsHostWrapper(new Edk2UefiBootTest.HostDirOcFs(ocHddDir, diskCapacity), "alpine"));
            arch = env.createArch(RAM_256M);
            arch.setSmpHartsForTest(numHarts);
            arch.setDecoupledCpuModeForTest(true);
            assertTrue(arch.initialize());
            assertEquals(numHarts, arch.getNumHarts());

            final StringBuilder serialLog = new StringBuilder();
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (serialLog) {
                        serialLog.append(new String(bytes, StandardCharsets.ISO_8859_1));
                    }
                }
            });

            long t0 = System.nanoTime();
            bootEdk2Arch(arch);
            assertTrue(arch.isEdk2Mode());
            assertTrue(arch.isDecoupledCpuModeActive());

            boolean sentGrubC = false;
            boolean sentGrubBoot = false;
            boolean sawShell = false;
            boolean sentWorkload = false;
            boolean sawWorkStart = false;
            long bootMs = -1L;
            long workStartNanos = 0L;
            long workMs = -1L;
            int detectedNproc = -1;
            boolean sawSmpFour = false;

            long deadline = System.nanoTime() + 90_000_000_000L;
            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnceArch(arch);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "Alpine " + numHarts + "-hart errored: " + ((ExecutionResult.Error) res).message
                            + "\nTail:\n"
                            + tailString(serialLog, 2000));
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    break;
                }
                String text;
                synchronized (serialLog) {
                    text = serialLog.toString();
                }
                String screen = arch.getConsoleBridge()
                    .getScreenText();
                if (!sawSmpFour && (text.contains("SMP: Total of 4 processors activated")
                    || text.contains("Brought up 1 node, 4 CPUs")
                    || text.contains("Brought up 4 CPUs"))) {
                    sawSmpFour = true;
                }
                if (!sentGrubC && arch.isEdk2PreOsActive()
                    && (text.contains("GNU GRUB") || screen.contains("GNU GRUB"))) {
                    arch.getUart()
                        .pushRxBytes("c".getBytes(StandardCharsets.US_ASCII));
                    sentGrubC = true;
                }
                if (sentGrubC && !sentGrubBoot && (text.contains("grub>") || screen.contains("grub>"))) {
                    String grubCmd = "search --no-floppy --fs-uuid --set=root ed24ff46-f545-4663-91f4-476ab59ca905\r"
                        + "linux /boot/vmlinuz-lts root=UUID=ed24ff46-f545-4663-91f4-476ab59ca905 rw "
                        + "modules=sd-mod,usb-storage,ext4 rootfstype=ext4 console=ttyS0,115200 init=/bin/sh\r"
                        + "initrd /boot/initramfs-lts\r"
                        + "boot\r";
                    arch.getUart()
                        .pushRxBytes(grubCmd.getBytes(StandardCharsets.US_ASCII));
                    sentGrubBoot = true;
                }
                if (arch.isEdk2OsEntered() && !sawShell
                    && (text.contains("/ #") || screen.contains("/ #") || text.contains("can't access tty"))) {
                    sawShell = true;
                    bootMs = (System.nanoTime() - t0) / 1_000_000L;
                }
                if (sawShell && !sentWorkload) {
                    String cmd = "mount -t proc proc /proc 2>/dev/null; mount -t sysfs sys /sys 2>/dev/null; "
                        + "mount -t devtmpfs dev /dev 2>/dev/null; "
                        + "dmesg | grep -iE 'smp:|brought up|processors'; "
                        + "echo NPROC''_VAL=$(nproc); echo WORK''_BEGIN; "
                        + "for n in 1 2 3 4; do (dd if=/dev/zero bs=1M count=64 2>/dev/null | sha256sum >/dev/null) & done; "
                        + "wait; echo WORK''_END\n";
                    arch.getUart()
                        .pushRxBytes(cmd.getBytes(StandardCharsets.US_ASCII));
                    sentWorkload = true;
                }
                if (sentWorkload && !sawWorkStart && text.contains("WORK_BEGIN")) {
                    sawWorkStart = true;
                    workStartNanos = System.nanoTime();
                }
                if (sawWorkStart && workMs < 0L && text.contains("WORK_END")) {
                    workMs = (System.nanoTime() - workStartNanos) / 1_000_000L;
                    int npIdx = text.lastIndexOf("NPROC_VAL=");
                    if (npIdx >= 0) {
                        String after = text.substring(npIdx + "NPROC_VAL=".length())
                            .trim();
                        int nl = 0;
                        while (nl < after.length() && Character.isDigit(after.charAt(nl))) {
                            nl++;
                        }
                        if (nl > 0) {
                            detectedNproc = Integer.parseInt(after.substring(0, nl));
                        }
                    }
                    break;
                }
                Thread.sleep(10L);
            }

            assertTrue(
                "Alpine " + numHarts + "-hart did not reach /bin/sh!\nTail:\n" + tailString(serialLog, 2000),
                sawShell);
            assertTrue(
                "Alpine " + numHarts + "-hart parallel workload did not complete!\nTail:\n"
                    + tailString(serialLog, 2000),
                workMs >= 0L);

            RiscVArchitecture.ExecutionDiagnostics diag = arch.getExecutionDiagnostics();
            AlpineBenchResult out = new AlpineBenchResult();
            out.bootMs = bootMs;
            out.parallelWorkMs = workMs;
            out.nproc = detectedNproc;
            out.jitExecSteps = diag.getJitExecSteps();
            out.jitFallbackSteps = diag.getJitFallbackSteps();
            out.sawSmpFour = sawSmpFour;
            return out;
        } finally {
            if (arch != null) {
                arch.close();
            }
            if (tmpSvhd.exists()) {
                tmpSvhd.delete();
            }
        }
    }

    // -------------------------------------------------------------------------
    // Test 8: LIVE 4-Hart LiberNT Proof (4 Processors Online + Aero + xHCI)
    // -------------------------------------------------------------------------

    private static final class LiberNtBenchResult {

        long desktopMs;
        long totalMs;
        boolean sawFourProcessorsOnline;
        boolean sawBsod;
        int nonBlackPixels;
        int movedDiffPixels;
        int clickedDiffPixels;
        int keyedDiffPixels;
        long kbdReports;
        long tabReports;
        long jitExecSteps;
        long jitFallbackSteps;
        long jitFlushCount;
        int jitCompiledBlocks;
    }

    @Test
    public void testLiveFourHartLiberNtSmpAeroAndXhci() throws Exception {
        Assume.assumeTrue("Opt-in: set OCRISCV_LIBERNT_LIVE=1", "1".equals(System.getenv("OCRISCV_LIBERNT_LIVE")));
        Assume.assumeTrue("LiberNT .svhd required at " + REAL_LIBERNT_SVHD, REAL_LIBERNT_SVHD.isFile());
        Assume.assumeTrue("Native TCG-JIT library required", NativeLoader.isAvailable());

        LiberNtBenchResult run4 = runLiberNtBench(4, true);
        LiberNtBenchResult run1 = runLiberNtBench(1, false);

        double bootSpeedup = (run4.desktopMs > 0L && run1.desktopMs > 0L)
            ? ((double) run1.desktopMs / (double) run4.desktopMs)
            : 0.0D;
        System.out.printf(
            Locale.ROOT,
            "[LIBERNT-SMP-PROOF] 1-hart desktop=%dms flushes=%d tbs=%d steps=%d fallback=%d | 4-hart desktop=%dms flushes=%d tbs=%d steps=%d fallback=%d (speedup=%.2fx) | 4procs=%s bsod=%s nonBlack=%d moved=%d clicked=%d keyed=%d kbdRep=%d tabRep=%d%n",
            run1.desktopMs,
            run1.jitFlushCount,
            run1.jitCompiledBlocks,
            run1.jitExecSteps,
            run1.jitFallbackSteps,
            run4.desktopMs,
            run4.jitFlushCount,
            run4.jitCompiledBlocks,
            run4.jitExecSteps,
            run4.jitFallbackSteps,
            bootSpeedup,
            run4.sawFourProcessorsOnline,
            run4.sawBsod,
            run4.nonBlackPixels,
            run4.movedDiffPixels,
            run4.clickedDiffPixels,
            run4.keyedDiffPixels,
            run4.kbdReports,
            run4.tabReports);

        assertTrue("ntoskrnl.exe must report 'RISC-V: 4 processors online'", run4.sawFourProcessorsOnline);
        assertFalse("LiberNT 4-hart must have ZERO BSOD", run4.sawBsod);
        assertTrue("LiberNT 4-hart must reach 1024x768 Aero Desktop", run4.desktopMs > 0L);
        assertTrue("Expected rich Aero Desktop pixels (> 120,000), got " + run4.nonBlackPixels,
            run4.nonBlackPixels > 120_000);
        assertTrue("Expected xHCI tablet reports > 0", run4.tabReports > 0L);
        assertTrue("Expected xHCI keyboard reports > 0", run4.kbdReports > 0L);
        assertTrue("Expected visible UI change from xHCI click/type",
            run4.movedDiffPixels > 0 || run4.clickedDiffPixels > 0 || run4.keyedDiffPixels > 0);
        assertEquals("LiberNT 4-hart must have zero JIT fallback steps", 0L, run4.jitFallbackSteps);
        assertEquals("LiberNT 1-hart must have zero JIT fallback steps", 0L, run1.jitFallbackSteps);
        assertZeroHartThreadsAlive();
    }

    private LiberNtBenchResult runLiberNtBench(int numHarts, boolean doInteract) throws Exception {
        String hddAddr = "hdd-smp-libernt-" + numHarts + "h-" + shortUuid();
        String machineUuid = "vm-smp-libernt-" + numHarts + "h-" + shortUuid();
        File ocHddDir = new File(new File(tempDir, "opencomputers"), hddAddr);
        assertTrue(ocHddDir.mkdirs());
        File disksDir = new File(new File(tempDir, "ocriscv"), "disks");
        assertTrue(disksDir.isDirectory() || disksDir.mkdirs());
        File tmpSvhd = new File(disksDir, hddAddr + ".svhd");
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

            SimEnv env = new SimEnv(
                machineUuid,
                RiscVArchitecture.EDK2_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII));
            env.addComponent(
                hddAddr,
                "filesystem",
                new Edk2UefiBootTest.FsHostWrapper(new Edk2UefiBootTest.HostDirOcFs(ocHddDir, capacity), "libernt"));
            env.addComponent("gpu-1", "gpu", new DummyEnvironment());
            env.addComponent("screen-t4-1", TileEntityScreenT4.COMPONENT_NAME, screenT4);
            arch = env.createArch(RAM_512M);
            arch.setSmpHartsForTest(numHarts);
            arch.setDecoupledCpuModeForTest(true);
            assertTrue(arch.initialize());
            assertEquals(numHarts, arch.getNumHarts());

            final StringBuilder serialLog = new StringBuilder();
            arch.setUartTxObserverForTest(new RiscVArchitecture.UartTxObserver() {

                @Override
                public void onUartTx(byte[] bytes) {
                    synchronized (serialLog) {
                        serialLog.append(new String(bytes, StandardCharsets.ISO_8859_1));
                    }
                }
            });

            long t0 = System.nanoTime();
            bootEdk2Arch(arch);
            assertTrue(arch.isEdk2Mode());
            PciEcamHostBridge pci = arch.getPciHost();
            assertNotNull(pci);
            BochsDisplayPciDevice bochs = arch.getBochsDisplay();
            assertNotNull(bochs);
            XhciUsbPciDevice xhci = arch.getXhciUsb();
            assertNotNull(xhci);

            long deadline = t0 + 240_000_000_000L;
            int enterKicks = 0;
            long desktopMs = -1L;
            int desktopNonBlack = 0;
            boolean sawFourProcs = false;
            boolean sawBsod = false;
            int interactStage = 0;
            long interactNextNanos = 0L;
            int[] beforePixels = null;
            int movedDiff = 0;
            int clickedDiff = 0;
            int keyedDiff = 0;

            while (System.nanoTime() < deadline) {
                ExecutionResult res = stepOnceArch(arch);
                if (res instanceof ExecutionResult.Error) {
                    throw new AssertionError(
                        "LiberNT " + numHarts + "-hart errored: " + ((ExecutionResult.Error) res).message
                            + "\nTail:\n"
                            + tailString(serialLog, 2000));
                }
                if (res instanceof ExecutionResult.Shutdown) {
                    throw new AssertionError(
                        "LiberNT " + numHarts + "-hart shut down unexpectedly!\nTail:\n"
                            + tailString(serialLog, 2000));
                }
                String text;
                synchronized (serialLog) {
                    text = serialLog.toString();
                }
                String screen = arch.getConsoleBridge()
                    .getScreenText();
                if (!sawFourProcs && (text.contains("RISC-V: 4 processors online")
                    || text.contains("4 processors online"))) {
                    sawFourProcs = true;
                }
                if (!sawBsod && (text.contains("BUGCHECK") || text.contains("*** STOP:")
                    || text.contains("KeBugCheck"))) {
                    sawBsod = true;
                    break;
                }
                if (arch.isEdk2PreOsActive() && enterKicks < 3
                    && (screen.contains("Press any key") || screen.contains("Windows Boot Manager")
                        || screen.contains("Choose an operating system"))) {
                    arch.getUart()
                        .pushRxBytes("\r".getBytes(StandardCharsets.US_ASCII));
                    enterKicks++;
                }

                long now = System.nanoTime();
                if (arch.isEdk2OsEntered()) {
                    arch.syncT4DisplayOnServerThread();
                    if (desktopMs < 0L && bochs.isDisplayEnabled() && bochs.getActiveWidth() == 1024
                        && bochs.getActiveHeight() == 768
                        && xhci.isKeyboardReady()
                        && xhci.isTabletReady()
                        && text.contains("Storage expansion offered")) {
                        int nb = countNonBlackPixelsSampled(screenT4.getBuffer());
                        if (nb > 120_000) {
                            desktopMs = (now - t0) / 1_000_000L;
                            desktopNonBlack = nb;
                            if (!doInteract) {
                                break;
                            }
                            interactStage = 1;
                            interactNextNanos = now + 2_000_000_000L;
                        }
                    } else if (doInteract && interactStage == 1 && now >= interactNextNanos) {
                        beforePixels = snapshotBufferPixels(screenT4.getBuffer());
                        screenT4.getInputListener()
                            .onMouseMove(382, 330, 1024, 768, -1, 0);
                        interactStage = 2;
                        interactNextNanos = now + 1_500_000_000L;
                    } else if (doInteract && interactStage == 2 && now >= interactNextNanos) {
                        movedDiff = diffPixels(beforePixels, snapshotBufferPixels(screenT4.getBuffer()));
                        screenT4.getInputListener()
                            .onMouseButton(0, true, 382, 330, 1024, 768, 0);
                        interactStage = 3;
                        interactNextNanos = now + 400_000_000L;
                    } else if (doInteract && interactStage == 3 && now >= interactNextNanos) {
                        screenT4.getInputListener()
                            .onMouseButton(0, false, 382, 330, 1024, 768, 0);
                        screenT4.getInputListener()
                            .onMouseMove(24, 748, 1024, 768, -1, 0);
                        screenT4.getInputListener()
                            .onMouseButton(0, true, 24, 748, 1024, 768, 0);
                        interactStage = 4;
                        interactNextNanos = now + 400_000_000L;
                    } else if (doInteract && interactStage == 4 && now >= interactNextNanos) {
                        screenT4.getInputListener()
                            .onMouseButton(0, false, 24, 748, 1024, 768, 0);
                        interactStage = 5;
                        interactNextNanos = now + 2_000_000_000L;
                    } else if (doInteract && interactStage == 5 && now >= interactNextNanos) {
                        clickedDiff = diffPixels(beforePixels, snapshotBufferPixels(screenT4.getBuffer()));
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
                        interactStage = 6;
                        interactNextNanos = now + 2_000_000_000L;
                    } else if (doInteract && interactStage == 6 && now >= interactNextNanos) {
                        keyedDiff = diffPixels(beforePixels, snapshotBufferPixels(screenT4.getBuffer()));
                        break;
                    }
                }
                Thread.sleep(25L);
            }

            RiscVArchitecture.ExecutionDiagnostics diag = arch.getExecutionDiagnostics();
            LiberNtBenchResult out = new LiberNtBenchResult();
            out.desktopMs = desktopMs;
            out.totalMs = (System.nanoTime() - t0) / 1_000_000L;
            out.sawFourProcessorsOnline = sawFourProcs;
            out.sawBsod = sawBsod;
            out.nonBlackPixels = desktopNonBlack;
            out.movedDiffPixels = movedDiff;
            out.clickedDiffPixels = clickedDiff;
            out.keyedDiffPixels = keyedDiff;
            out.kbdReports = xhci.getKeyboardCompletedReports();
            out.tabReports = xhci.getTabletCompletedReports();
            out.jitExecSteps = diag.getJitExecSteps();
            out.jitFallbackSteps = diag.getJitFallbackSteps();
            out.jitFlushCount = diag.getJitFlushCount();
            out.jitCompiledBlocks = diag.getJitTbCount();
            return out;
        } finally {
            if (arch != null) {
                arch.close();
            }
            if (tmpSvhd.exists()) {
                tmpSvhd.delete();
            }
        }
    }

    private static void bootEdk2Arch(RiscVArchitecture arch) {
        for (int i = 0; i < 16 && !arch.isInitialized(); i++) {
            ExecutionResult res = stepOnceArch(arch);
            if (res instanceof ExecutionResult.Error) {
                throw new AssertionError("EDK2 boot failed: " + ((ExecutionResult.Error) res).message);
            }
            if (res instanceof ExecutionResult.Shutdown) {
                throw new AssertionError("Unexpected shutdown during EDK2 boot");
            }
        }
        assertTrue("Architecture must initialize after EDK2 handshake", arch.isInitialized());
    }

    private static ExecutionResult stepOnceArch(RiscVArchitecture arch) {
        ExecutionResult res = arch.runThreaded(false);
        int guard = 0;
        while (res instanceof ExecutionResult.SynchronizedCall && guard++ < 8) {
            arch.runSynchronized();
            res = arch.runThreaded(true);
        }
        return res;
    }

    private static String tailString(StringBuilder sb, int maxChars) {
        synchronized (sb) {
            int len = sb.length();
            return (len <= maxChars) ? sb.toString() : sb.substring(len - maxChars);
        }
    }

    private static int countNonBlackPixelsSampled(ScreenT4Buffer buf) {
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

    private static int[] snapshotBufferPixels(ScreenT4Buffer buf) {
        int w = buf.getWidth();
        int h = buf.getHeight();
        int[] out = new int[w * h];
        for (int y = 0; y < h; y++) {
            int rowOff = y * w;
            for (int x = 0; x < w; x++) {
                out[rowOff + x] = buf.getPixel(x, y) & 0x00FF_FFFF;
            }
        }
        return out;
    }

    private static int diffPixels(int[] a, int[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0;
        }
        int diff = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != b[i]) {
                diff++;
            }
        }
        return diff;
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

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

        java.lang.reflect.Field fInit = RiscVArchitecture.class.getDeclaredField("initialized");
        fInit.setAccessible(true);
        fInit.setBoolean(arch, true);
        java.lang.reflect.Field fLinux = RiscVArchitecture.class.getDeclaredField("linuxMode");
        fLinux.setAccessible(true);
        fLinux.setBoolean(arch, true);

        Method syncAll = RiscVArchitecture.class.getDeclaredMethod("syncAllHartsToNativeIfActive");
        syncAll.setAccessible(true);
        syncAll.invoke(arch);
    }

    private static int readFwCfgLe16(QemuFwCfgMmioDevice fwCfg, int selector) {
        // Selector register is big-endian 16-bit on LE bus at offset 0x08
        int swapped = ((selector & 0xFF) << 8) | ((selector >>> 8) & 0xFF);
        fwCfg.write16(QemuFwCfgMmioDevice.REG_SELECTOR, swapped);
        int lo = fwCfg.read8(QemuFwCfgMmioDevice.REG_DATA) & 0xFF;
        int hi = fwCfg.read8(QemuFwCfgMmioDevice.REG_DATA) & 0xFF;
        return lo | (hi << 8);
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

    // Minimal RV64IMAC assembler helper for deterministic multi-hart test kernels
    private static int encodeI(int imm12, int rs1, int funct3, int rd, int opcode) {
        return ((imm12 & 0xFFF) << 20) | ((rs1 & 31) << 15) | ((funct3 & 7) << 12) | ((rd & 31) << 7)
            | (opcode & 0x7F);
    }

    private static final class Asm {

        private final long basePc;
        private final List<Integer> insns = new ArrayList<Integer>();

        Asm(long basePc) {
            this.basePc = basePc;
        }

        int pc() {
            return (int) (basePc + (long) insns.size() * 4L);
        }

        private void emit(int word) {
            insns.add(Integer.valueOf(word));
        }

        byte[] toBytes() {
            ByteBuffer bb = ByteBuffer.allocate(insns.size() * 4)
                .order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < insns.size(); i++) {
                bb.putInt(insns.get(i)
                    .intValue());
            }
            return bb.array();
        }

        private void emitR(int funct7, int rs2, int rs1, int funct3, int rd, int op) {
            emit(((funct7 & 0x7F) << 25) | ((rs2 & 31) << 20) | ((rs1 & 31) << 15) | ((funct3 & 7) << 12)
                | ((rd & 31) << 7) | (op & 0x7F));
        }

        private void emitI(int imm12, int rs1, int funct3, int rd, int op) {
            emit(encodeI(imm12, rs1, funct3, rd, op));
        }

        private void emitS(int imm12, int rs2, int rs1, int funct3, int op) {
            int hi = (imm12 >> 5) & 0x7F;
            int lo = imm12 & 0x1F;
            emit((hi << 25) | ((rs2 & 31) << 20) | ((rs1 & 31) << 15) | ((funct3 & 7) << 12) | (lo << 7)
                | (op & 0x7F));
        }

        private void emitB(int targetPc, int rs2, int rs1, int funct3) {
            int off = targetPc - pc();
            int b12 = (off >> 12) & 1;
            int b10_5 = (off >> 5) & 0x3F;
            int b4_1 = (off >> 1) & 0xF;
            int b11 = (off >> 11) & 1;
            emit((b12 << 31) | (b10_5 << 25) | ((rs2 & 31) << 20) | ((rs1 & 31) << 15) | ((funct3 & 7) << 12)
                | (b4_1 << 8) | (b11 << 7) | 0x63);
        }

        private void emitU(int imm20, int rd, int op) {
            emit((imm20 << 12) | ((rd & 31) << 7) | (op & 0x7F));
        }

        void lui(int rd, int imm20) {
            emitU(imm20, rd, 0x37);
        }

        void addi(int rd, int rs1, int imm) {
            emitI(imm, rs1, 0, rd, 0x13);
        }

        void xori(int rd, int rs1, int imm) {
            emitI(imm, rs1, 4, rd, 0x13);
        }

        void slli(int rd, int rs1, int shamt) {
            emitI(shamt & 63, rs1, 1, rd, 0x13);
        }

        void srli(int rd, int rs1, int shamt) {
            emitI(shamt & 63, rs1, 5, rd, 0x13);
        }

        void mv(int rd, int rs1) {
            addi(rd, rs1, 0);
        }

        void li32(int rd, int val) {
            int hi = (val + 0x800) >>> 12;
            int lo = val - (hi << 12);
            lui(rd, hi);
            addi(rd, rd, lo);
        }

        /** Loads an unsigned 32-bit physical address (0x0000_0000 .. 0xFFFF_FFFF) zero-extended into rd. */
        void liU32(int rd, long val) {
            li32(rd, (int) val);
            if ((val & 0x8000_0000L) != 0L) {
                slli(rd, rd, 32);
                srli(rd, rd, 32);
            }
        }

        void add(int rd, int rs1, int rs2) {
            emitR(0x00, rs2, rs1, 0, rd, 0x33);
        }

        void sll(int rd, int rs1, int rs2) {
            emitR(0x00, rs2, rs1, 1, rd, 0x33);
        }

        void mul(int rd, int rs1, int rs2) {
            emitR(0x01, rs2, rs1, 0, rd, 0x33);
        }

        void lbu(int rd, int rs1, int off) {
            emitI(off, rs1, 4, rd, 0x03);
        }

        void lw(int rd, int rs1, int off) {
            emitI(off, rs1, 2, rd, 0x03);
        }

        void ld(int rd, int rs1, int off) {
            emitI(off, rs1, 3, rd, 0x03);
        }

        void sb(int rs2, int rs1, int off) {
            emitS(off, rs2, rs1, 0, 0x23);
        }

        void sw(int rs2, int rs1, int off) {
            emitS(off, rs2, rs1, 2, 0x23);
        }

        void sd(int rs2, int rs1, int off) {
            emitS(off, rs2, rs1, 3, 0x23);
        }

        void beq(int rs1, int rs2, int targetPc) {
            emitB(targetPc, rs2, rs1, 0);
        }

        void bne(int rs1, int rs2, int targetPc) {
            emitB(targetPc, rs2, rs1, 1);
        }

        void blt(int rs1, int rs2, int targetPc) {
            emitB(targetPc, rs2, rs1, 4);
        }

        void bge(int rs1, int rs2, int targetPc) {
            emitB(targetPc, rs2, rs1, 5);
        }

        void jal(int rd, int targetPc) {
            int off = targetPc - pc();
            int b20 = (off >> 20) & 1;
            int b10_1 = (off >> 1) & 0x3FF;
            int b11 = (off >> 11) & 1;
            int b19_12 = (off >> 12) & 0xFF;
            emit((b20 << 31) | (b10_1 << 21) | (b11 << 20) | (b19_12 << 12) | ((rd & 31) << 7) | 0x6F);
        }

        void jalr(int rd, int rs1, int off) {
            emitI(off, rs1, 0, rd, 0x67);
        }

        void fence(int pred, int succ) {
            emit((((pred & 0xF) << 4) | (succ & 0xF)) << 20 | 0x0F);
        }

        void lrD(int rd, int rs1) {
            emitR((0x02 << 2) | 3, 0, rs1, 3, rd, 0x2F);
        }

        void scD(int rd, int rs1, int rs2) {
            emitR((0x03 << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amoswapD(int rd, int rs1, int rs2) {
            emitR((0x01 << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amoaddD(int rd, int rs1, int rs2) {
            emitR((0x00 << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amoaddW(int rd, int rs1, int rs2) {
            emitR((0x00 << 2) | 3, rs2, rs1, 2, rd, 0x2F);
        }

        void amoxorD(int rd, int rs1, int rs2) {
            emitR((0x04 << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amoandD(int rd, int rs1, int rs2) {
            emitR((0x0C << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amoorD(int rd, int rs1, int rs2) {
            emitR((0x08 << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amominD(int rd, int rs1, int rs2) {
            emitR((0x10 << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amomaxD(int rd, int rs1, int rs2) {
            emitR((0x14 << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amominuD(int rd, int rs1, int rs2) {
            emitR((0x18 << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void amomaxuD(int rd, int rs1, int rs2) {
            emitR((0x1C << 2) | 3, rs2, rs1, 3, rd, 0x2F);
        }

        void csrrw(int rd, int csr, int rs1) {
            emitI(csr, rs1, 1, rd, 0x73);
        }

        void csrrs(int rd, int csr, int rs1) {
            emitI(csr, rs1, 2, rd, 0x73);
        }

        void csrrc(int rd, int csr, int rs1) {
            emitI(csr, rs1, 3, rd, 0x73);
        }

        void ecall() {
            emit(0x0000_0073);
        }

        void wfi() {
            emit(0x1050_0073);
        }

        void sret() {
            emit(0x1020_0073);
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

    private static final class SimEnv {

        final String machineUuid;
        final byte[] eepromBytes;
        byte[] eepromData = new byte[0];
        final Map<String, String> components = new LinkedHashMap<String, String>();
        final Map<String, Node> nodes = new HashMap<String, Node>();
        final Node machineNode;
        final Network network;
        final MachineHost host;
        final Machine machine;

        SimEnv(String machineUuid) {
            this(machineUuid, new byte[0]);
        }

        SimEnv(String machineUuid, byte[] eepromBytes) {
            this.machineUuid = machineUuid;
            this.eepromBytes = (eepromBytes != null) ? eepromBytes : new byte[0];
            this.network = createNetworkProxy();
            this.machineNode = createNodeProxy(machineUuid, "computer", null);
            this.host = createHostProxy();
            this.machine = createMachineProxy();
            if (this.eepromBytes.length > 0) {
                addComponent("eeprom-1", "eeprom", new DummyEnvironment());
            }
        }

        void addComponent(String addr, String type, Environment env) {
            components.put(addr, type);
            nodes.put(addr, createNodeProxy(addr, type, env));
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
                        if ("isRunning".equals(name)) {
                            return Boolean.TRUE;
                        }
                        if ("isPaused".equals(name)) {
                            return Boolean.FALSE;
                        }
                        if ("upTime".equals(name)) {
                            return Double.valueOf(1.0D);
                        }
                        if ("worldTime".equals(name)) {
                            return Long.valueOf(100L);
                        }
                        if ("popSignal".equals(name)) {
                            return null;
                        }
                        if ("invoke".equals(name) && args != null && args.length >= 2) {
                            String addr = String.valueOf(args[0]);
                            String mName = String.valueOf(args[1]);
                            if ("eeprom-1".equals(addr)) {
                                if ("get".equals(mName)) {
                                    return new Object[] { SimEnv.this.eepromBytes };
                                }
                                if ("getData".equals(mName)) {
                                    return new Object[] { SimEnv.this.eepromData };
                                }
                                if ("setData".equals(mName) && args.length >= 3 && args[2] instanceof Object[]) {
                                    Object[] callArgs = (Object[]) args[2];
                                    if (callArgs.length == 0 || callArgs[0] == null) {
                                        SimEnv.this.eepromData = new byte[0];
                                    } else if (callArgs[0] instanceof byte[]) {
                                        SimEnv.this.eepromData = (byte[]) callArgs[0];
                                    } else {
                                        SimEnv.this.eepromData = String.valueOf(callArgs[0])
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
}
