package com.ocriscv.oc;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.ElfLoader;
import com.ocriscv.cpu.NativeCpuBridge;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.NativeLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;
import com.ocriscv.optical.ItemOpticalDisc;
import com.ocriscv.optical.ServerIsoRegistry;
import com.ocriscv.optical.TileEntityOpticalBurner;
import com.ocriscv.optical.TileEntityOpticalDrive;
import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SbiHandler;
import com.ocriscv.platform.SysconDevice;
import com.ocriscv.platform.Uart16550Device;
import com.ocriscv.platform.VirtioBlockDevice;

import li.cil.oc.api.Driver;
import li.cil.oc.api.driver.Item;
import li.cil.oc.api.driver.item.Memory;
import li.cil.oc.api.machine.Architecture;
import li.cil.oc.api.machine.Callback;
import li.cil.oc.api.machine.ExecutionResult;
import li.cil.oc.api.machine.LimitReachedException;
import li.cil.oc.api.machine.Machine;
import li.cil.oc.api.machine.Signal;
import li.cil.oc.api.machine.Value;
import li.cil.oc.api.network.Component;
import li.cil.oc.api.network.Connector;
import li.cil.oc.api.network.Node;

/**
 * OpenComputers {@link Architecture} implementation running a pure-Java 64-bit RISC-V (RV64GC) CPU
 * supporting both the M-mode OpenComputers ECALL syscall ABI and full Supervisor-mode RISC-V Linux
 * (Sv39 MMU, RV64F/D, Host SBI v1.0, QEMU-{@code virt} MMIO devices, and VT100/ANSI GPU console).
 */
@Architecture.Name(RiscVArchitecture.ARCHITECTURE_NAME)
public class RiscVArchitecture implements Architecture, OcValueCodec.ValueHandleRegistry {

    public static final String ARCHITECTURE_NAME = "RISC-V (RV64GC)";
    public static final String LINUX_BOOT_MAGIC_STRING = "OCLINUX1";

    private static final byte[] LINUX_BOOT_MAGIC = LINUX_BOOT_MAGIC_STRING.getBytes(StandardCharsets.US_ASCII);
    private static final String NBT_ROOT = "ocRiscV";
    private static final int MAX_STRING_ARG_LEN = 64 * 1024;
    private static final int MAX_INVOKE_ARGS_LEN = 256 * 1024;
    private static final int MAX_CMDLINE_LEN = 4096;
    private static final int MAX_MEMORY_ROOTFS_BYTES = 32 * 1024 * 1024;
    private static final int OC_READ_CHUNK_BYTES = 64 * 1024;
    /** Maximum auto-attached VirtIO-Blk slots (IRQs 1..8, avoiding PLIC collision with UART IRQ 10). */
    private static final int MAX_VIRTIO_BLK_DEVICES = VirtioBlockDevice.MAX_SLOTS;

    /** 50 ms per Minecraft tick at 10 MHz CLINT timebase = 500,000 ticks. */
    private static final long CLINT_TICKS_PER_MC_TICK = 500_000L;
    private static final int CLINT_SYNC_INTERVAL_INSNS = 256;

    private static final String[] LINUX_KERNEL_PATHS = new String[] { "/boot/Image", "/boot/Image.gz", "/Image",
        "/Image.gz", "/boot/vmlinux", "/boot/vmlinux.gz", "/boot/vmlinuz", "/casper/vmlinuz" };

    private static final String[] LINUX_INITRD_PATHS = new String[] { "/boot/initramfs.cpio.gz", "/boot/initrd.img",
        "/boot/initrd", "/initrd.img", "/initramfs.cpio.gz", "/initramfs.cpio" };

    private static final String[] LINUX_ROOTFS_PATHS = new String[] { "/boot/rootfs.ext2", "/boot/rootfs.img",
        "/rootfs.img" };

    private final Machine machine;

    private RiscVCpu cpu;
    private NativeExecutionSession nativeSession;
    private PhysicalBus physicalBus;
    private SysconDevice syscon;
    private ClintDevice clint;
    private PlicDevice plic;
    private Uart16550Device uart;
    private SbiHandler sbiHandler;
    private OcConsoleBridge consoleBridge;
    private final List<VirtioBlockDevice> virtioBlocks = new ArrayList<VirtioBlockDevice>();

    private int memoryBytes;
    private boolean initialized;
    private boolean linuxMode;

    private PendingSync pendingSync;

    private boolean waitingForSignal;
    private long waitDeadlineWorldTime;
    private long waitOutPtr;
    private long waitOutCap;
    private Signal bufferedSignal;

    private byte[] pendingOverflowResult;

    private final Map<Integer, Value> valueHandles = new HashMap<Integer, Value>();
    private int nextValueHandleId = 1;

    public RiscVArchitecture(Machine machine) {
        this.machine = machine;
    }

    @Override
    public boolean isInitialized() {
        return initialized;
    }

    @Override
    public boolean recomputeMemory(Iterable<ItemStack> components) {
        int computed = computeMemoryBytes(components);
        this.memoryBytes = computed;
        if (cpu != null && computed > 0) {
            cpu.getRam()
                .resize(computed);
        }
        return computed >= OcRiscVConfig.minRamBytes;
    }

    /**
     * Computes installed RAM in bytes from the machine's inventory components.
     * Protected so unit tests can override memory calculation without initializing Forge item drivers.
     */
    protected int computeMemoryBytes(Iterable<ItemStack> components) {
        if (components == null) {
            return 0;
        }
        double total = 0.0;
        for (ItemStack stack : components) {
            if (stack != null) {
                Item driver = Driver.driverFor(stack);
                if (driver instanceof Memory) {
                    total += ((Memory) driver).amount(stack) * 1024.0;
                }
            }
        }
        if (total <= 0.0) {
            return 0;
        }
        if (total > OcRiscVConfig.maxRamBytes) {
            return OcRiscVConfig.maxRamBytes;
        }
        return (int) total;
    }

    public boolean isLinuxMode() {
        return linuxMode;
    }

    public RiscVCpu getCpu() {
        return cpu;
    }

    public OcConsoleBridge getConsoleBridge() {
        return consoleBridge;
    }

    public Uart16550Device getUart() {
        return uart;
    }

    public int getVirtioBlockCount() {
        return virtioBlocks.size();
    }

    public boolean isNativeAccelerated() {
        return nativeSession != null && nativeSession.isOpen();
    }

    public boolean isNativeJitActive() {
        return nativeSession != null && nativeSession.isOpen() && nativeSession.isJitActive();
    }

    private void closeNativeSession() {
        if (cpu != null && cpu.getRam() != null) {
            cpu.getRam()
                .detachNativeHandle();
        }
        if (nativeSession != null) {
            nativeSession.close();
            nativeSession = null;
        }
    }

    private void syncCpuToNativeIfActive() {
        if (nativeSession != null && nativeSession.isOpen() && cpu != null) {
            nativeSession.pushCpuStateToNative(cpu);
        }
    }

    private void initPlatform(RamMemory ram) {
        closeNativeSession();
        closeVirtioBlocks();
        if (OcRiscVConfig.enableNativeAccelerator && NativeLoader.isAvailable()) {
            NativeExecutionSession session = null;
            try {
                session = new NativeExecutionSession(ram.getBaseAddress(), ram.getSize());
                session.setJitEnabled(OcRiscVConfig.enableNativeJit);
                ram.attachNativeHandle(session.getHandle());
                this.nativeSession = session;
            } catch (Throwable t) {
                if (session != null) {
                    session.close();
                }
                OcRiscVMod.LOG
                    .warn("Failed to initialize native RV64GC session; falling back to pure Java: {}", t.toString());
                this.nativeSession = null;
            }
        }
        this.physicalBus = new PhysicalBus(ram);
        this.syscon = new SysconDevice();
        this.clint = new ClintDevice();
        this.plic = new PlicDevice();
        this.uart = new Uart16550Device(plic);
        this.sbiHandler = new SbiHandler(clint, uart);
        this.consoleBridge = new OcConsoleBridge();
        registerCoreDevices();
        this.cpu = new RiscVCpu(physicalBus);
        this.clint.attachCsrs(cpu.getCsrs());
        this.linuxMode = false;
        syncCpuToNativeIfActive();
    }

    private void registerCoreDevices() {
        if (physicalBus == null) {
            return;
        }
        physicalBus.clearDevices();
        physicalBus.registerDevice(syscon);
        physicalBus.registerDevice(clint);
        physicalBus.registerDevice(plic);
        physicalBus.registerDevice(uart);
    }

    private void closeVirtioBlocks() {
        for (int i = 0; i < virtioBlocks.size(); i++) {
            VirtioBlockDevice dev = virtioBlocks.get(i);
            if (dev != null && dev.getBackend() != null) {
                try {
                    dev.getBackend()
                        .close();
                } catch (IOException ignored) {}
            }
        }
        virtioBlocks.clear();
        if (physicalBus != null && syscon != null) {
            registerCoreDevices();
        }
    }

    @Override
    public boolean initialize() {
        if (machine == null || machine.host() == null) {
            return false;
        }
        if (!recomputeMemory(
            machine.host()
                .internalComponents())) {
            return false;
        }

        disposeAllValues();
        initPlatform(new RamMemory(RamMemory.RAM_BASE, memoryBytes));
        this.initialized = false;
        this.pendingSync = null;
        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
        return true;
    }

    @Override
    public void close() {
        closeNativeSession();
        closeVirtioBlocks();
        disposeAllValues();
        this.cpu = null;
        this.physicalBus = null;
        this.syscon = null;
        this.clint = null;
        this.plic = null;
        this.uart = null;
        this.sbiHandler = null;
        this.consoleBridge = null;
        this.linuxMode = false;
        this.initialized = false;
        this.pendingSync = null;
        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
    }

    @Override
    public void onConnect() {
        // Boot image is fetched from the attached EEPROM component on first runThreaded().
    }

    @Override
    public void onSignal() {
        // OpenComputers wakes a sleeping machine automatically when a signal is queued.
    }

    @Override
    public void runSynchronized() {
        if (pendingSync == null) {
            return;
        }
        try {
            switch (pendingSync.kind) {
                case BOOT_EEPROM:
                    pendingSync.result = machine.invoke(pendingSync.address, "get", new Object[0]);
                    break;
                case LINUX_BOOT_SCAN:
                    pendingSync.linuxScan = performLinuxBootScan(pendingSync.address, pendingSync.cmdlineOverride);
                    break;
                case FLUSH_CONSOLE:
                    if (consoleBridge != null) {
                        consoleBridge.flushToGpu(machine, pendingSync.address, pendingSync.screenAddress);
                    }
                    break;
                case COMPONENT_INVOKE:
                    pendingSync.result = machine.invoke(pendingSync.address, pendingSync.method, pendingSync.args);
                    break;
                case VALUE_INVOKE:
                    pendingSync.result = machine.invoke(pendingSync.value, pendingSync.method, pendingSync.args);
                    break;
                default:
                    pendingSync.error = new IllegalStateException("Unknown sync call kind");
                    break;
            }
        } catch (Throwable t) {
            pendingSync.error = t;
        }
    }

    @Override
    public ExecutionResult runThreaded(boolean isSynchronizedReturn) {
        if (cpu == null) {
            return new ExecutionResult.Error("RISC-V CPU not initialized");
        }

        // 1. Handle return from a synchronized server-thread call.
        if (isSynchronizedReturn) {
            PendingSync completed = this.pendingSync;
            this.pendingSync = null;
            if (completed != null) {
                if (completed.kind == PendingSync.Kind.BOOT_EEPROM) {
                    ExecutionResult bootRes = finishBootFromEeprom(completed);
                    if (bootRes != null) {
                        return bootRes;
                    }
                } else if (completed.kind == PendingSync.Kind.LINUX_BOOT_SCAN) {
                    ExecutionResult bootRes = finishLinuxBootScan(completed);
                    if (bootRes != null) {
                        return bootRes;
                    }
                } else if (completed.kind == PendingSync.Kind.FLUSH_CONSOLE) {
                    if (completed.shutdownAfterFlush) {
                        return new ExecutionResult.Shutdown(completed.rebootAfterFlush);
                    }
                    if (completed.sleepAfterFlush) {
                        return new ExecutionResult.Sleep(1);
                    }
                } else {
                    finishInvokeResult(completed.result, completed.error, completed.outPtr, completed.outCap);
                    cpu.advancePcAfterEcall();
                }
            }
        } else if (!initialized) {
            // 2. First run: locate an attached EEPROM and fetch its contents on the server thread.
            String eepromAddr = findFirstComponentOfType("eeprom");
            if (eepromAddr == null) {
                return new ExecutionResult.Error("no bootable EEPROM found");
            }
            this.pendingSync = PendingSync.bootEeprom(eepromAddr);
            return new ExecutionResult.SynchronizedCall();
        } else if (!linuxMode && waitingForSignal) {
            // 3. Resume a blocking SYS_PULL_SIGNAL syscall (M-mode OC ABI).
            ExecutionResult sleepAgain = resumePullSignalWait();
            if (sleepAgain != null) {
                return sleepAgain;
            }
        }

        if (linuxMode) {
            return runLinuxSlice();
        }

        cpu.getCsrs()
            .setTimeValue((long) (machine.upTime() * 1000.0));

        if (nativeSession != null && nativeSession.isOpen()) {
            return runNativeMModeSlice();
        }

        // 4. Execute a slice of M-mode RV64GC instructions (preserving full RV64IMAC compatibility).
        int sliceBudget = Math.max(1000, OcRiscVConfig.instructionsPerTickSlice);
        for (int i = 0; i < sliceBudget; i++) {
            RiscVCpu.StepOutcome outcome = cpu.step();
            switch (outcome) {
                case CONTINUE:
                    break;
                case WFI:
                    return new ExecutionResult.Sleep(1);
                case UNHANDLED_TRAP: {
                    return unhandledTrapError();
                }
                case SBI_ECALL: {
                    SbiHandler.Action sbiAction = sbiHandler.handle(cpu);
                    if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                        return new ExecutionResult.Shutdown(false);
                    }
                    if (sbiAction == SbiHandler.Action.REBOOT) {
                        return new ExecutionResult.Shutdown(true);
                    }
                    break;
                }
                case ECALL: {
                    ExecutionResult yieldResult = handleEcall();
                    if (yieldResult != null) {
                        return yieldResult;
                    }
                    if (linuxMode) {
                        return runLinuxSlice();
                    }
                    break;
                }
                default:
                    return new ExecutionResult.Error("Unexpected CPU step outcome");
            }
        }

        // Yield back to OpenComputers scheduler cleanly for the next tick.
        return new ExecutionResult.Sleep(0);
    }

    private ExecutionResult runNativeMModeSlice() {
        int remaining = Math.max(1000, OcRiscVConfig.instructionsPerTickSlice);
        nativeSession.pushCpuStateToNative(cpu);

        while (remaining > 0) {
            NativeExecutionSession.SliceResult res = nativeSession
                .runBatch(cpu, physicalBus, null, null, null, remaining, 0L);
            remaining -= res.stepsExecuted;

            switch (res.exitCode) {
                case NativeCpuBridge.EXIT_BUDGET:
                    return new ExecutionResult.Sleep(0);
                case NativeCpuBridge.EXIT_WFI:
                    return new ExecutionResult.Sleep(1);
                case NativeCpuBridge.EXIT_UNHANDLED_TRAP:
                    return unhandledTrapError();
                case NativeCpuBridge.EXIT_SBI_ECALL: {
                    SbiHandler.Action sbiAction = sbiHandler.handle(cpu);
                    if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                        return new ExecutionResult.Shutdown(false);
                    }
                    if (sbiAction == SbiHandler.Action.REBOOT) {
                        return new ExecutionResult.Shutdown(true);
                    }
                    nativeSession.pushCpuStateToNative(cpu);
                    remaining--;
                    break;
                }
                case NativeCpuBridge.EXIT_ECALL: {
                    ExecutionResult yieldResult = handleEcall();
                    if (yieldResult != null) {
                        return yieldResult;
                    }
                    if (linuxMode) {
                        return runLinuxSlice();
                    }
                    nativeSession.pushCpuStateToNative(cpu);
                    remaining--;
                    break;
                }
                default:
                    return new ExecutionResult.Error("Unexpected native CPU exit code: " + res.exitCode);
            }
        }

        return new ExecutionResult.Sleep(0);
    }

    private ExecutionResult runLinuxSlice() {
        if (nativeSession != null && nativeSession.isOpen()) {
            return runNativeLinuxSlice();
        }
        drainLinuxSignals();

        int sliceBudget = Math.max(10_000, OcRiscVConfig.linuxInstructionsPerTickSlice);
        long clintStep = Math.max(1L, (CLINT_TICKS_PER_MC_TICK * CLINT_SYNC_INTERVAL_INSNS) / sliceBudget);
        long clintAccumulated = 0L;

        for (int i = 0; i < sliceBudget; i++) {
            if (i > 0 && (i & (CLINT_SYNC_INTERVAL_INSNS - 1)) == 0) {
                clint.tick(clintStep, cpu.getCsrs());
                clintAccumulated += clintStep;
                plic.updateCsrs(cpu.getCsrs());
            }

            RiscVCpu.StepOutcome outcome = cpu.step();

            int sysconAction = syscon.getRequestedAction();
            if (sysconAction != SysconDevice.ACTION_NONE) {
                syscon.clearRequestedAction();
                boolean reboot = (sysconAction == SysconDevice.ACTION_REBOOT);
                return finishLinuxShutdown(reboot);
            }

            switch (outcome) {
                case CONTINUE:
                    break;
                case SBI_ECALL: {
                    SbiHandler.Action sbiAction = sbiHandler.handle(cpu);
                    if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                        return finishLinuxShutdown(false);
                    }
                    if (sbiAction == SbiHandler.Action.REBOOT) {
                        return finishLinuxShutdown(true);
                    }
                    break;
                }
                case ECALL: {
                    ExecutionResult yieldResult = handleEcall();
                    if (yieldResult != null) {
                        return yieldResult;
                    }
                    break;
                }
                case WFI: {
                    long rem = Math.max(1L, CLINT_TICKS_PER_MC_TICK - clintAccumulated);
                    clint.tick(rem, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    ExecutionResult flushRes = finishLinuxSlice(true);
                    if (flushRes != null) {
                        return flushRes;
                    }
                    return new ExecutionResult.Sleep(1);
                }
                case UNHANDLED_TRAP: {
                    drainUartToConsole();
                    return unhandledTrapError();
                }
                default:
                    return new ExecutionResult.Error("Unexpected CPU step outcome");
            }
        }

        long rem = CLINT_TICKS_PER_MC_TICK - clintAccumulated;
        if (rem > 0L) {
            clint.tick(rem, cpu.getCsrs());
        }
        plic.updateCsrs(cpu.getCsrs());

        ExecutionResult flushRes = finishLinuxSlice(false);
        if (flushRes != null) {
            return flushRes;
        }
        return new ExecutionResult.Sleep(0);
    }

    private ExecutionResult runNativeLinuxSlice() {
        drainLinuxSignals();

        int sliceBudget = Math.max(10_000, OcRiscVConfig.linuxInstructionsPerTickSlice);
        long clintStep = Math.max(1L, (CLINT_TICKS_PER_MC_TICK * CLINT_SYNC_INTERVAL_INSNS) / sliceBudget);
        long startMtime = clint.getMtime();

        nativeSession.pushCpuStateToNative(cpu);

        int remaining = sliceBudget;
        while (remaining > 0) {
            NativeExecutionSession.SliceResult res = nativeSession
                .runBatch(cpu, physicalBus, clint, plic, syscon, remaining, clintStep);
            remaining -= res.stepsExecuted;

            int sysconAction = syscon.getRequestedAction();
            if (sysconAction != SysconDevice.ACTION_NONE) {
                syscon.clearRequestedAction();
                boolean reboot = (sysconAction == SysconDevice.ACTION_REBOOT);
                return finishLinuxShutdown(reboot);
            }

            switch (res.exitCode) {
                case NativeCpuBridge.EXIT_BUDGET:
                    remaining = 0;
                    break;
                case NativeCpuBridge.EXIT_SBI_ECALL: {
                    SbiHandler.Action sbiAction = sbiHandler.handle(cpu);
                    if (sbiAction == SbiHandler.Action.SHUTDOWN) {
                        return finishLinuxShutdown(false);
                    }
                    if (sbiAction == SbiHandler.Action.REBOOT) {
                        return finishLinuxShutdown(true);
                    }
                    nativeSession.pushCpuStateToNative(cpu);
                    remaining--;
                    break;
                }
                case NativeCpuBridge.EXIT_ECALL: {
                    ExecutionResult yieldResult = handleEcall();
                    if (yieldResult != null) {
                        return yieldResult;
                    }
                    nativeSession.pushCpuStateToNative(cpu);
                    remaining--;
                    break;
                }
                case NativeCpuBridge.EXIT_WFI: {
                    long elapsed = clint.getMtime() - startMtime;
                    long rem = Math.max(1L, CLINT_TICKS_PER_MC_TICK - Math.max(0L, elapsed));
                    clint.tick(rem, cpu.getCsrs());
                    plic.updateCsrs(cpu.getCsrs());
                    ExecutionResult flushRes = finishLinuxSlice(true);
                    if (flushRes != null) {
                        return flushRes;
                    }
                    return new ExecutionResult.Sleep(1);
                }
                case NativeCpuBridge.EXIT_UNHANDLED_TRAP: {
                    drainUartToConsole();
                    return unhandledTrapError();
                }
                default:
                    return new ExecutionResult.Error("Unexpected native CPU exit code: " + res.exitCode);
            }
        }

        long elapsed = clint.getMtime() - startMtime;
        long rem = CLINT_TICKS_PER_MC_TICK - Math.max(0L, elapsed);
        if (rem > 0L) {
            clint.tick(rem, cpu.getCsrs());
        }
        plic.updateCsrs(cpu.getCsrs());

        ExecutionResult flushRes = finishLinuxSlice(false);
        if (flushRes != null) {
            return flushRes;
        }
        return new ExecutionResult.Sleep(0);
    }

    private ExecutionResult finishLinuxShutdown(boolean reboot) {
        drainUartToConsole();
        if (consoleBridge != null && consoleBridge.hasDirtyRows()) {
            String gpuAddr = findFirstComponentOfType("gpu");
            if (gpuAddr != null) {
                String screenAddr = findFirstComponentOfType("screen");
                this.pendingSync = PendingSync.flushConsoleForShutdown(gpuAddr, screenAddr, reboot);
                return new ExecutionResult.SynchronizedCall();
            }
        }
        return new ExecutionResult.Shutdown(reboot);
    }

    private ExecutionResult finishLinuxSlice(boolean sleepAfterFlush) {
        drainUartToConsole();
        if (consoleBridge != null && consoleBridge.shouldFlush(machine.worldTime())) {
            String gpuAddr = findFirstComponentOfType("gpu");
            if (gpuAddr != null) {
                String screenAddr = findFirstComponentOfType("screen");
                this.pendingSync = PendingSync.flushConsole(gpuAddr, screenAddr, sleepAfterFlush);
                return new ExecutionResult.SynchronizedCall();
            }
        }
        return null;
    }

    private void drainUartToConsole() {
        if (uart == null || consoleBridge == null) {
            return;
        }
        if (uart.hasTxData()) {
            byte[] tx = uart.drainTxBytes();
            if (tx.length > 0) {
                consoleBridge.feedOutput(tx);
            }
        }
        if (consoleBridge.consumeBell()) {
            try {
                machine.beep((short) 880, (short) 80);
            } catch (Throwable ignored) {}
        }
    }

    private void drainLinuxSignals() {
        if (uart == null || consoleBridge == null) {
            return;
        }
        boolean pushedAny = false;
        Signal sig;
        while ((sig = machine.popSignal()) != null) {
            String name = sig.name();
            Object[] args = sig.args();
            if ("key_down".equals(name) && args != null && args.length >= 3) {
                int charCode = toIntArg(args[1]);
                int keyCode = toIntArg(args[2]);
                consoleBridge.feedKeyDown(uart, charCode, keyCode);
                pushedAny = true;
            } else if ("clipboard".equals(name) && args != null && args.length >= 2 && args[1] != null) {
                consoleBridge.feedClipboard(uart, String.valueOf(args[1]));
                pushedAny = true;
            }
        }
        if (pushedAny && plic != null) {
            plic.updateCsrs(cpu.getCsrs());
        }
    }

    private static int toIntArg(Object arg) {
        if (arg instanceof Number) {
            return ((Number) arg).intValue();
        }
        if (arg instanceof Character) {
            return ((Character) arg).charValue();
        }
        return 0;
    }

    private ExecutionResult unhandledTrapError() {
        TrapException trap = cpu.getLastUnhandledTrap();
        String detail = (trap != null) ? String.format(
            "RISC-V trap (%s) at pc=0x%016x tval=0x%016x",
            TrapException.causeName(trap.getCauseCode()),
            cpu.getPc(),
            trap.getTval()) : "RISC-V unhandled trap";
        return new ExecutionResult.Error(detail);
    }

    private String findFirstComponentOfType(String wantedType) {
        Map<String, String> components = machine.components();
        if (components == null) {
            return null;
        }
        synchronized (components) {
            for (Map.Entry<String, String> entry : components.entrySet()) {
                if (wantedType.equals(entry.getValue())) {
                    return entry.getKey();
                }
            }
        }
        return null;
    }

    private List<String> findComponentsOfType(String wantedType) {
        List<String> result = new ArrayList<String>();
        Map<String, String> components = machine.components();
        if (components == null) {
            return result;
        }
        synchronized (components) {
            for (Map.Entry<String, String> entry : components.entrySet()) {
                if (wantedType.equals(entry.getValue())) {
                    result.add(entry.getKey());
                }
            }
        }
        return result;
    }

    private static boolean startsWithLinuxBootMagic(byte[] image) {
        if (image == null || image.length < LINUX_BOOT_MAGIC.length) {
            return false;
        }
        for (int i = 0; i < LINUX_BOOT_MAGIC.length; i++) {
            if (image[i] != LINUX_BOOT_MAGIC[i]) {
                return false;
            }
        }
        return true;
    }

    private ExecutionResult finishBootFromEeprom(PendingSync completed) {
        if (completed.error != null) {
            return new ExecutionResult.Error("failed to read EEPROM: " + errorMessage(completed.error));
        }
        if (completed.result == null || completed.result.length == 0 || completed.result[0] == null) {
            return new ExecutionResult.Error("EEPROM is empty");
        }

        byte[] image = toBytes(completed.result[0]);
        if (image == null) {
            return new ExecutionResult.Error(
                "unsupported EEPROM data type: " + completed.result[0].getClass()
                    .getSimpleName());
        }
        if (image.length == 0) {
            return new ExecutionResult.Error("EEPROM is empty");
        }

        // Path B: EEPROM (RISC-V Linux Boot) magic "OCLINUX1" -> scan attached disks/optical drives on server thread.
        if (startsWithLinuxBootMagic(image)) {
            String extraCmdline = null;
            if (image.length > LINUX_BOOT_MAGIC.length) {
                String tail = new String(
                    image,
                    LINUX_BOOT_MAGIC.length,
                    image.length - LINUX_BOOT_MAGIC.length,
                    StandardCharsets.UTF_8).trim();
                if (!tail.isEmpty()) {
                    extraCmdline = tail;
                }
            }
            this.pendingSync = PendingSync.linuxBootScan(completed.address, extraCmdline);
            return new ExecutionResult.SynchronizedCall();
        }

        // Path A: Direct RISC-V Linux Image / Image.gz stored directly in EEPROM.
        boolean recognizedLinux = false;
        try {
            byte[] maybeUnzipped = LinuxBootLoader.isGzipped(image) ? LinuxBootLoader.maybeGunzip(
                image,
                cpu.getRam()
                    .getSize())
                : image;
            if (LinuxBootLoader.isLinuxImage(maybeUnzipped)) {
                recognizedLinux = true;
                activateLinuxBoot(
                    new LinuxBootLoader.BootConfig(maybeUnzipped, null, null, 0),
                    Collections.<VirtioBlockDevice.BlockBackend>emptyList());
                return null;
            }
        } catch (IllegalArgumentException e) {
            if (recognizedLinux || LinuxBootLoader.isGzipped(image)) {
                return new ExecutionResult.Error("Linux boot image error: " + e.getMessage());
            }
        }

        // Standard M-mode BIOS / ELF64 / Raw binary boot path (100% backward-compatible).
        try {
            closeVirtioBlocks();
            this.linuxMode = false;
            cpu.getRam()
                .clear();
            long entryPc = ElfLoader.load(image, cpu.getRam());
            cpu.reset(entryPc);
            cpu.setReg(
                RiscVCpu.REG_SP,
                RamMemory.RAM_BASE + (long) cpu.getRam()
                    .getSize());
            cpu.setReg(RiscVCpu.REG_A0, RamMemory.RAM_BASE);
            cpu.setReg(
                RiscVCpu.REG_A1,
                (long) cpu.getRam()
                    .getSize());
            cpu.setReg(RiscVCpu.REG_A2, SyscallNumbers.ABI_VERSION);
            syncCpuToNativeIfActive();
            this.initialized = true;
            return null;
        } catch (IllegalArgumentException e) {
            return new ExecutionResult.Error("boot image error: " + e.getMessage());
        }
    }

    private LinuxScanResult performLinuxBootScan(String eepromAddr, String eepromCmdline) {
        List<String> allFs = findComponentsOfType("filesystem");
        String tmpAddr = machine.tmpAddress();
        List<String> orderedFs = new ArrayList<String>(allFs.size());
        for (int i = 0; i < allFs.size(); i++) {
            String fs = allFs.get(i);
            if (tmpAddr == null || !tmpAddr.equals(fs)) {
                orderedFs.add(fs);
            }
        }
        if (tmpAddr != null && allFs.contains(tmpAddr)) {
            orderedFs.add(tmpAddr);
        }

        int ramLimit = Math.max(
            1024 * 1024,
            cpu.getRam()
                .getSize());
        byte[] kernelBytes = null;
        String bootFsAddr = null;

        outer: for (int i = 0; i < orderedFs.size(); i++) {
            String fsAddr = orderedFs.get(i);
            for (int k = 0; k < LINUX_KERNEL_PATHS.length; k++) {
                byte[] candidate = readOcFile(fsAddr, LINUX_KERNEL_PATHS[k], ramLimit);
                if (candidate != null && candidate.length > 0) {
                    kernelBytes = candidate;
                    bootFsAddr = fsAddr;
                    break outer;
                }
            }
        }

        if (kernelBytes == null) {
            throw new IllegalStateException("no Linux kernel found (/boot/Image, /boot/Image.gz, /boot/vmlinux)");
        }

        // Order filesystems with bootFsAddr first for initrd, cmdline, and rootfs lookup.
        List<String> searchFs = new ArrayList<String>(orderedFs.size());
        if (bootFsAddr != null) {
            searchFs.add(bootFsAddr);
        }
        for (int i = 0; i < orderedFs.size(); i++) {
            String fs = orderedFs.get(i);
            if (!fs.equals(bootFsAddr)) {
                searchFs.add(fs);
            }
        }

        byte[] initrdBytes = null;
        initrdSearch: for (int i = 0; i < searchFs.size(); i++) {
            String fsAddr = searchFs.get(i);
            for (int k = 0; k < LINUX_INITRD_PATHS.length; k++) {
                byte[] candidate = readOcFile(fsAddr, LINUX_INITRD_PATHS[k], ramLimit);
                if (candidate != null && candidate.length > 0) {
                    initrdBytes = candidate;
                    break initrdSearch;
                }
            }
        }

        String cmdline = null;
        for (int i = 0; i < searchFs.size(); i++) {
            byte[] cmdBytes = readOcFile(searchFs.get(i), "/boot/cmdline.txt", MAX_CMDLINE_LEN);
            if (cmdBytes != null && cmdBytes.length > 0) {
                String text = new String(cmdBytes, StandardCharsets.UTF_8).trim();
                if (!text.isEmpty()) {
                    cmdline = text;
                    break;
                }
            }
        }
        if (cmdline == null && eepromCmdline != null && !eepromCmdline.isEmpty()) {
            cmdline = eepromCmdline;
        }
        if (cmdline == null && eepromAddr != null) {
            try {
                Object[] dataRes = machine.invoke(eepromAddr, "getData", new Object[0]);
                if (dataRes != null && dataRes.length > 0 && dataRes[0] != null) {
                    byte[] dataBytes = toBytes(dataRes[0]);
                    if (dataBytes != null && dataBytes.length > 0) {
                        String text = new String(dataBytes, StandardCharsets.UTF_8).trim();
                        if (!text.isEmpty()) {
                            cmdline = text;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        List<VirtioBlockDevice.BlockBackend> backends = new ArrayList<VirtioBlockDevice.BlockBackend>();
        try {
            // Auto-attach inserted optical ISO images as read-only VirtIO-Blk devices.
            attachOpticalIsoBackends(backends, "optical_drive");
            attachOpticalIsoBackends(backends, "optical_burner");

            // Auto-attach rootfs disk images (/boot/rootfs.ext2, /boot/rootfs.img, /rootfs.img).
            for (int i = 0; i < searchFs.size() && backends.size() < MAX_VIRTIO_BLK_DEVICES; i++) {
                String fsAddr = searchFs.get(i);
                for (int r = 0; r < LINUX_ROOTFS_PATHS.length && backends.size() < MAX_VIRTIO_BLK_DEVICES; r++) {
                    byte[] rootfs = readOcFile(fsAddr, LINUX_ROOTFS_PATHS[r], MAX_MEMORY_ROOTFS_BYTES);
                    if (rootfs != null && rootfs.length >= VirtioBlockDevice.SECTOR_SIZE) {
                        backends.add(new VirtioBlockDevice.MemoryBlockBackend(rootfs, false));
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            closeBackendsQuietly(backends);
            throw new IllegalStateException("failed to attach VirtIO block devices: " + errorMessage(t), t);
        }

        return new LinuxScanResult(kernelBytes, initrdBytes, cmdline, backends);
    }

    private void attachOpticalIsoBackends(List<VirtioBlockDevice.BlockBackend> backends, String componentType) {
        List<String> addrs = findComponentsOfType(componentType);
        for (int i = 0; i < addrs.size() && backends.size() < MAX_VIRTIO_BLK_DEVICES; i++) {
            Component comp = findVisibleComponent(addrs.get(i));
            if (comp == null || comp.host() == null) {
                continue;
            }
            ItemStack disc = null;
            if (comp.host() instanceof TileEntityOpticalDrive) {
                disc = ((TileEntityOpticalDrive) comp.host()).getStackInSlot(0);
            } else if (comp.host() instanceof TileEntityOpticalBurner) {
                disc = ((TileEntityOpticalBurner) comp.host()).getStackInSlot(0);
            }
            if (disc == null) {
                continue;
            }
            String isoName = ItemOpticalDisc.getIsoName(disc);
            if (isoName == null) {
                continue;
            }
            File isoFile = ServerIsoRegistry.resolveIso(isoName);
            if (isoFile != null && isoFile.isFile() && isoFile.length() >= VirtioBlockDevice.SECTOR_SIZE) {
                try {
                    backends.add(new VirtioBlockDevice.FileBlockBackend(isoFile, true));
                } catch (IOException ignored) {}
            }
        }
    }

    private byte[] readOcFile(String fsAddr, String path, int maxBytes) {
        try {
            Object[] existsRes = machine.invoke(fsAddr, "exists", new Object[] { path });
            if (existsRes == null || existsRes.length == 0 || !Boolean.TRUE.equals(existsRes[0])) {
                return null;
            }
            Object[] openRes = machine.invoke(fsAddr, "open", new Object[] { path, "r" });
            if (openRes == null || openRes.length == 0 || openRes[0] == null) {
                return null;
            }
            Object handle = openRes[0];
            ByteArrayOutputStream out = new ByteArrayOutputStream(4096);
            try {
                while (true) {
                    Object[] readRes = machine
                        .invoke(fsAddr, "read", new Object[] { handle, Integer.valueOf(OC_READ_CHUNK_BYTES) });
                    if (readRes == null || readRes.length == 0 || readRes[0] == null) {
                        break;
                    }
                    byte[] chunk = toBytes(readRes[0]);
                    if (chunk == null || chunk.length == 0) {
                        break;
                    }
                    if (out.size() + chunk.length > maxBytes) {
                        return null;
                    }
                    out.write(chunk, 0, chunk.length);
                }
            } finally {
                try {
                    machine.invoke(fsAddr, "close", new Object[] { handle });
                } catch (Throwable ignored) {}
            }
            return out.toByteArray();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private ExecutionResult finishLinuxBootScan(PendingSync completed) {
        if (completed.error != null) {
            if (completed.linuxScan != null) {
                closeBackendsQuietly(completed.linuxScan.backends);
            }
            return new ExecutionResult.Error(errorMessage(completed.error));
        }
        LinuxScanResult scan = completed.linuxScan;
        if (scan == null || scan.kernelBytes == null || scan.kernelBytes.length == 0) {
            return new ExecutionResult.Error("no Linux kernel found (/boot/Image, /boot/Image.gz, /boot/vmlinux)");
        }
        try {
            LinuxBootLoader.BootConfig cfg = new LinuxBootLoader.BootConfig(
                scan.kernelBytes,
                scan.initrdBytes,
                scan.cmdline,
                scan.backends.size());
            activateLinuxBoot(cfg, scan.backends);
            return null;
        } catch (IllegalArgumentException e) {
            closeBackendsQuietly(scan.backends);
            return new ExecutionResult.Error("Linux boot error: " + e.getMessage());
        }
    }

    private void activateLinuxBoot(LinuxBootLoader.BootConfig cfg, List<VirtioBlockDevice.BlockBackend> newBackends) {
        if (newBackends != null) {
            closeVirtioBlocks();
            for (int i = 0; i < newBackends.size(); i++) {
                VirtioBlockDevice dev = new VirtioBlockDevice(i, cpu.getRam(), plic, newBackends.get(i));
                virtioBlocks.add(dev);
                physicalBus.registerDevice(dev);
            }
        }
        syscon.reset();
        clint.reset();
        plic.reset();
        uart.reset();
        consoleBridge.reset();

        LinuxBootLoader.loadLinux(cfg, cpu);
        clint.attachCsrs(cpu.getCsrs());
        plic.updateCsrs(cpu.getCsrs());
        syncCpuToNativeIfActive();

        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
        this.linuxMode = true;
        this.initialized = true;
    }

    private static void closeBackendsQuietly(List<VirtioBlockDevice.BlockBackend> backends) {
        if (backends == null) {
            return;
        }
        for (int i = 0; i < backends.size(); i++) {
            VirtioBlockDevice.BlockBackend b = backends.get(i);
            if (b != null) {
                try {
                    b.close();
                } catch (IOException ignored) {}
            }
        }
    }

    private static byte[] toBytes(Object raw) {
        if (raw instanceof byte[]) {
            return (byte[]) raw;
        }
        if (raw instanceof String) {
            return ((String) raw).getBytes(StandardCharsets.ISO_8859_1);
        }
        return null;
    }

    private ExecutionResult handleEcall() {
        long sysno = cpu.getReg(RiscVCpu.REG_A7);
        long a0 = cpu.getReg(RiscVCpu.REG_A0);
        long a1 = cpu.getReg(RiscVCpu.REG_A1);
        long a2 = cpu.getReg(RiscVCpu.REG_A2);
        long a3 = cpu.getReg(RiscVCpu.REG_A3);
        long a4 = cpu.getReg(RiscVCpu.REG_A4);
        long a5 = cpu.getReg(RiscVCpu.REG_A5);

        if (sysno == SyscallNumbers.SYS_SHUTDOWN) {
            cpu.advancePcAfterEcall();
            return new ExecutionResult.Shutdown(a0 != 0L);
        }
        if (sysno == SyscallNumbers.SYS_CRASH) {
            String msg;
            try {
                msg = (a1 > 0L) ? readGuestString(a0, a1) : "crash requested by guest";
            } catch (TrapException e) {
                msg = "crash requested by guest (unreadable message)";
            }
            cpu.advancePcAfterEcall();
            return new ExecutionResult.Error(msg);
        }
        if (sysno == SyscallNumbers.SYS_SLEEP) {
            int ticks = (a0 <= 0L) ? 0 : (int) Math.min(a0, Integer.MAX_VALUE);
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            cpu.advancePcAfterEcall();
            return new ExecutionResult.Sleep(ticks);
        }
        if (sysno == SyscallNumbers.SYS_UPTIME) {
            cpu.setReg(RiscVCpu.REG_A0, (long) (machine.upTime() * 1000.0));
            cpu.setReg(RiscVCpu.REG_A1, machine.worldTime());
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_MEMORY_INFO) {
            cpu.setReg(
                RiscVCpu.REG_A0,
                (long) cpu.getRam()
                    .getSize());
            cpu.setReg(
                RiscVCpu.REG_A1,
                cpu.getRam()
                    .getBaseAddress());
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_ADDRESS) {
            Node node = machine.node();
            String addr = (node != null) ? node.address() : null;
            if (addr == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
            } else {
                writeGuestBytesResult(addr.getBytes(StandardCharsets.UTF_8), a0, a1);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_TMP_ADDRESS) {
            String tmp = machine.tmpAddress();
            if (tmp == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
            } else {
                writeGuestBytesResult(tmp.getBytes(StandardCharsets.UTF_8), a0, a1);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_BEEP) {
            short freq = (short) Math.max(20L, Math.min(2000L, a0));
            short dur = (short) Math.max(10L, Math.min(5000L, a1));
            machine.beep(freq, dur);
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_BEEP_PATTERN) {
            try {
                String pattern = readGuestString(a0, a1);
                if (pattern.length() > 64) {
                    pattern = pattern.substring(0, 64);
                }
                machine.beep(pattern);
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            } catch (TrapException e) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_ENERGY) {
            Node node = machine.node();
            if (node instanceof Connector) {
                Connector conn = (Connector) node;
                cpu.setReg(RiscVCpu.REG_A0, (long) conn.globalBuffer());
                cpu.setReg(RiscVCpu.REG_A1, (long) conn.globalBufferSize());
            } else {
                cpu.setReg(RiscVCpu.REG_A0, 0L);
                cpu.setReg(RiscVCpu.REG_A1, 0L);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_DEBUG_LOG) {
            try {
                String msg = readGuestString(a0, a1);
                if (OcRiscVConfig.enableDebugLogging) {
                    OcRiscVMod.LOG.info("[RISC-V] {}", msg);
                }
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            } catch (TrapException e) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_PULL_SIGNAL) {
            return handlePullSignal(a0, a1, a2);
        }
        if (sysno == SyscallNumbers.SYS_PUSH_SIGNAL) {
            handlePushSignal(a0, a1, a2, a3);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_LIST) {
            handleComponentList(a0, a1, a2, a3, a4);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_TYPE) {
            handleComponentType(a0, a1, a2, a3);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_SLOT) {
            handleComponentSlot(a0, a1);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_METHODS) {
            handleComponentMethods(a0, a1, a2, a3);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_DOC) {
            handleComponentDoc(a0, a1, a2, a3, a4, a5);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_COMPONENT_INVOKE) {
            return handleComponentInvoke(a0);
        }
        if (sysno == SyscallNumbers.SYS_VALUE_INVOKE) {
            return handleValueInvoke((int) a0, a1, a2, a3);
        }
        if (sysno == SyscallNumbers.SYS_RESULT_READ) {
            if (pendingOverflowResult == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            } else {
                byte[] buf = pendingOverflowResult;
                long rc = writeGuestBytesResult(buf, a0, a1);
                if (rc >= 0L) {
                    pendingOverflowResult = null;
                    bufferedSignal = null;
                }
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_VALUE_DISPOSE) {
            Value removed = valueHandles.remove((int) a0);
            if (removed == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_HANDLE);
            } else {
                try {
                    removed.dispose(machine);
                } catch (Throwable ignored) {}
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_OK);
            }
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_VALUE_METHODS) {
            handleValueMethods((int) a0, a1, a2);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (sysno == SyscallNumbers.SYS_BOOT_LINUX) {
            return handleBootLinuxSyscall(a0);
        }

        cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_SYSCALL);
        cpu.advancePcAfterEcall();
        return null;
    }

    /**
     * {@code SYS_BOOT_LINUX(a0 = &oc_linux_boot_req)}.
     *
     * <pre>
     * struct oc_linux_boot_req {
     *     uint64_t kernel_ptr;
     *     uint64_t kernel_len;
     *     uint64_t initrd_ptr;
     *     uint64_t initrd_len;
     *     uint64_t cmdline_ptr;
     *     uint64_t cmdline_len;
     * };
     * </pre>
     */
    private ExecutionResult handleBootLinuxSyscall(long reqPtr) {
        try {
            RamMemory ram = cpu.getRam();
            long kernelPtr = ram.read64(reqPtr);
            long kernelLen = ram.read64(reqPtr + 8L);
            long initrdPtr = ram.read64(reqPtr + 16L);
            long initrdLen = ram.read64(reqPtr + 24L);
            long cmdlinePtr = ram.read64(reqPtr + 32L);
            long cmdlineLen = ram.read64(reqPtr + 40L);

            if (kernelLen <= 0L || kernelLen > ram.getSize()
                || initrdLen < 0L
                || initrdLen > ram.getSize()
                || cmdlineLen < 0L
                || cmdlineLen > MAX_CMDLINE_LEN) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
                cpu.advancePcAfterEcall();
                return null;
            }

            byte[] kernelBytes = ram.readBytes(kernelPtr, (int) kernelLen);
            byte[] initrdBytes = (initrdPtr != 0L && initrdLen > 0L) ? ram.readBytes(initrdPtr, (int) initrdLen) : null;
            String cmdline = (cmdlinePtr != 0L && cmdlineLen > 0L) ? readGuestString(cmdlinePtr, cmdlineLen) : null;

            LinuxBootLoader.BootConfig cfg = new LinuxBootLoader.BootConfig(
                kernelBytes,
                initrdBytes,
                cmdline,
                virtioBlocks.size());
            activateLinuxBoot(cfg, null);
            return null;
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            cpu.advancePcAfterEcall();
            return null;
        } catch (IllegalArgumentException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            cpu.advancePcAfterEcall();
            return null;
        }
    }

    private ExecutionResult handlePullSignal(long timeoutTicks, long outPtr, long outCap) {
        Signal sig = (bufferedSignal != null) ? bufferedSignal : machine.popSignal();
        if (sig != null) {
            deliverSignal(sig, outPtr, outCap);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (timeoutTicks == 0L) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SIGNAL);
            cpu.advancePcAfterEcall();
            return null;
        }

        waitingForSignal = true;
        waitOutPtr = outPtr;
        waitOutCap = outCap;
        if (timeoutTicks < 0L) {
            waitDeadlineWorldTime = Long.MAX_VALUE;
            return new ExecutionResult.Sleep(Integer.MAX_VALUE);
        }
        waitDeadlineWorldTime = machine.worldTime() + timeoutTicks;
        int sleepTicks = (int) Math.min(timeoutTicks, Integer.MAX_VALUE);
        return new ExecutionResult.Sleep(sleepTicks);
    }

    private ExecutionResult resumePullSignalWait() {
        Signal sig = (bufferedSignal != null) ? bufferedSignal : machine.popSignal();
        if (sig != null) {
            waitingForSignal = false;
            deliverSignal(sig, waitOutPtr, waitOutCap);
            cpu.advancePcAfterEcall();
            return null;
        }
        if (waitDeadlineWorldTime == Long.MAX_VALUE) {
            return new ExecutionResult.Sleep(Integer.MAX_VALUE);
        }
        long remaining = waitDeadlineWorldTime - machine.worldTime();
        if (remaining <= 0L) {
            waitingForSignal = false;
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SIGNAL);
            cpu.advancePcAfterEcall();
            return null;
        }
        return new ExecutionResult.Sleep((int) Math.min(remaining, Integer.MAX_VALUE));
    }

    private void deliverSignal(Signal sig, long outPtr, long outCap) {
        Object[] rawArgs = sig.args();
        int argLen = (rawArgs == null) ? 0 : rawArgs.length;
        Object[] tuple = new Object[1 + argLen];
        tuple[0] = sig.name();
        if (argLen > 0) {
            System.arraycopy(rawArgs, 0, tuple, 1, argLen);
        }
        byte[] encoded = OcValueCodec.encodeTuple(tuple, this);
        long rc = writeGuestBytesResult(encoded, outPtr, outCap);
        if (rc >= 0L) {
            bufferedSignal = null;
        } else if (rc == SyscallNumbers.ERR_BUFFER_TOO_SMALL) {
            bufferedSignal = sig;
        }
    }

    private void handlePushSignal(long namePtr, long nameLen, long argsPtr, long argsLen) {
        try {
            String name = readGuestString(namePtr, nameLen);
            Object[] args;
            if (argsLen > 0L) {
                if (argsLen > MAX_INVOKE_ARGS_LEN) {
                    cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
                    return;
                }
                byte[] argBytes = cpu.getRam()
                    .readBytes(argsPtr, (int) argsLen);
                args = OcValueCodec.decodeTuple(argBytes, this);
            } else {
                args = new Object[0];
            }
            boolean queued = machine.signal(name, args);
            cpu.setReg(RiscVCpu.REG_A0, queued ? SyscallNumbers.ERR_OK : SyscallNumbers.ERR_QUEUE_FULL);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        } catch (IllegalArgumentException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
        }
    }

    private void handleComponentList(long filterPtr, long filterLen, long exactFlag, long outPtr, long outCap) {
        try {
            String filter = (filterLen > 0L) ? readGuestString(filterPtr, filterLen) : null;
            boolean exact = exactFlag != 0L;
            Map<String, String> components = machine.components();
            Map<String, String> filtered = new LinkedHashMap<String, String>();
            if (components != null) {
                synchronized (components) {
                    for (Map.Entry<String, String> entry : components.entrySet()) {
                        String type = entry.getValue();
                        if (filter == null || (exact ? filter.equals(type) : (type != null && type.contains(filter)))) {
                            filtered.put(entry.getKey(), type);
                        }
                    }
                }
            }
            byte[] encoded = OcValueCodec.encodeSingle(filtered, this);
            writeGuestBytesResult(encoded, outPtr, outCap);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    private void handleComponentType(long addrPtr, long addrLen, long outPtr, long outCap) {
        try {
            String addr = readGuestString(addrPtr, addrLen);
            Map<String, String> components = machine.components();
            String type = null;
            if (components != null) {
                synchronized (components) {
                    type = components.get(addr);
                }
            }
            if (type == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                return;
            }
            writeGuestBytesResult(type.getBytes(StandardCharsets.UTF_8), outPtr, outCap);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    private void handleComponentSlot(long addrPtr, long addrLen) {
        try {
            String addr = readGuestString(addrPtr, addrLen);
            Map<String, String> components = machine.components();
            boolean exists = false;
            if (components != null) {
                synchronized (components) {
                    exists = components.containsKey(addr);
                }
            }
            if (!exists) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                return;
            }
            cpu.setReg(
                RiscVCpu.REG_A0,
                (long) machine.host()
                    .componentSlot(addr));
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    private void handleComponentMethods(long addrPtr, long addrLen, long outPtr, long outCap) {
        try {
            String addr = readGuestString(addrPtr, addrLen);
            Component comp = findVisibleComponent(addr);
            if (comp == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                return;
            }
            Map<String, Callback> methods = machine.methods(comp.host());
            writeMethodsMap(methods, outPtr, outCap);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    private void handleValueMethods(int handleId, long outPtr, long outCap) {
        Value val = valueHandles.get(handleId);
        if (val == null) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_HANDLE);
            return;
        }
        Map<String, Callback> methods = machine.methods(val);
        writeMethodsMap(methods, outPtr, outCap);
    }

    private void writeMethodsMap(Map<String, Callback> methods, long outPtr, long outCap) {
        Map<String, Integer> encodedMap = new LinkedHashMap<String, Integer>();
        if (methods != null) {
            for (Map.Entry<String, Callback> entry : methods.entrySet()) {
                Callback cb = entry.getValue();
                int flags = 0;
                if (cb != null) {
                    if (cb.direct()) flags |= 1;
                    if (cb.getter()) flags |= 2;
                    if (cb.setter()) flags |= 4;
                }
                encodedMap.put(entry.getKey(), Integer.valueOf(flags));
            }
        }
        byte[] encoded = OcValueCodec.encodeSingle(encodedMap, this);
        writeGuestBytesResult(encoded, outPtr, outCap);
    }

    private void handleComponentDoc(long addrPtr, long addrLen, long methodPtr, long methodLen, long outPtr,
        long outCap) {
        try {
            String addr = readGuestString(addrPtr, addrLen);
            String method = readGuestString(methodPtr, methodLen);
            Component comp = findVisibleComponent(addr);
            if (comp == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                return;
            }
            Map<String, Callback> methods = machine.methods(comp.host());
            Callback cb = (methods != null) ? methods.get(method) : null;
            if (cb == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_METHOD);
                return;
            }
            String doc = (cb.doc() != null) ? cb.doc() : "";
            writeGuestBytesResult(doc.getBytes(StandardCharsets.UTF_8), outPtr, outCap);
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
        }
    }

    /**
     * {@code SYS_COMPONENT_INVOKE(a0 = &oc_invoke_req)}.
     *
     * <pre>
     * struct oc_invoke_req {
     *     uint64_t addr_ptr;
     *     uint64_t addr_len;
     *     uint64_t method_ptr;
     *     uint64_t method_len;
     *     uint64_t args_ptr;
     *     uint64_t args_len;
     *     uint64_t out_ptr;
     *     uint64_t out_cap;
     * };
     * </pre>
     */
    private ExecutionResult handleComponentInvoke(long reqPtr) {
        try {
            RamMemory ram = cpu.getRam();
            long addrPtr = ram.read64(reqPtr);
            long addrLen = ram.read64(reqPtr + 8L);
            long methodPtr = ram.read64(reqPtr + 16L);
            long methodLen = ram.read64(reqPtr + 24L);
            long argsPtr = ram.read64(reqPtr + 32L);
            long argsLen = ram.read64(reqPtr + 40L);
            long outPtr = ram.read64(reqPtr + 48L);
            long outCap = ram.read64(reqPtr + 56L);

            String addr = readGuestString(addrPtr, addrLen);
            String method = readGuestString(methodPtr, methodLen);
            Object[] args = decodeGuestArgs(argsPtr, argsLen);

            Component comp = findVisibleComponent(addr);
            if (comp == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_COMPONENT);
                cpu.advancePcAfterEcall();
                return null;
            }
            Map<String, Callback> methods = machine.methods(comp.host());
            Callback cb = (methods != null) ? methods.get(method) : null;
            if (cb == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_METHOD);
                cpu.advancePcAfterEcall();
                return null;
            }

            if (cb.direct()) {
                try {
                    Object[] result = machine.invoke(addr, method, args);
                    finishInvokeResult(result, null, outPtr, outCap);
                    cpu.advancePcAfterEcall();
                    return null;
                } catch (LimitReachedException limit) {
                    // Direct call budget exhausted for this tick; fall back to synchronized call.
                } catch (Throwable t) {
                    finishInvokeResult(null, t, outPtr, outCap);
                    cpu.advancePcAfterEcall();
                    return null;
                }
            }

            this.pendingSync = PendingSync.componentInvoke(addr, method, args, outPtr, outCap);
            return new ExecutionResult.SynchronizedCall();
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            cpu.advancePcAfterEcall();
            return null;
        } catch (IllegalArgumentException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            cpu.advancePcAfterEcall();
            return null;
        }
    }

    /**
     * {@code SYS_VALUE_INVOKE(a0 = handleId, a1 = methodPtr, a2 = methodLen, a3 = &oc_io_desc)}.
     *
     * <pre>
     * struct oc_io_desc {
     *     uint64_t args_ptr;
     *     uint64_t args_len;
     *     uint64_t out_ptr;
     *     uint64_t out_cap;
     * };
     * </pre>
     */
    private ExecutionResult handleValueInvoke(int handleId, long methodPtr, long methodLen, long ioDescPtr) {
        Value val = valueHandles.get(handleId);
        if (val == null) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_HANDLE);
            cpu.advancePcAfterEcall();
            return null;
        }
        try {
            RamMemory ram = cpu.getRam();
            String method = readGuestString(methodPtr, methodLen);
            long argsPtr = ram.read64(ioDescPtr);
            long argsLen = ram.read64(ioDescPtr + 8L);
            long outPtr = ram.read64(ioDescPtr + 16L);
            long outCap = ram.read64(ioDescPtr + 24L);

            Object[] args = decodeGuestArgs(argsPtr, argsLen);

            Map<String, Callback> methods = machine.methods(val);
            Callback cb = (methods != null) ? methods.get(method) : null;
            if (cb == null) {
                cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_NO_SUCH_METHOD);
                cpu.advancePcAfterEcall();
                return null;
            }

            if (cb.direct()) {
                try {
                    Object[] result = machine.invoke(val, method, args);
                    finishInvokeResult(result, null, outPtr, outCap);
                    cpu.advancePcAfterEcall();
                    return null;
                } catch (LimitReachedException limit) {
                    // Fall back to synchronized call on server thread.
                } catch (Throwable t) {
                    finishInvokeResult(null, t, outPtr, outCap);
                    cpu.advancePcAfterEcall();
                    return null;
                }
            }

            this.pendingSync = PendingSync.valueInvoke(val, method, args, outPtr, outCap);
            return new ExecutionResult.SynchronizedCall();
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            cpu.advancePcAfterEcall();
            return null;
        } catch (IllegalArgumentException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            cpu.advancePcAfterEcall();
            return null;
        }
    }

    private void finishInvokeResult(Object[] result, Throwable error, long outPtr, long outCap) {
        if (error != null) {
            byte[] msgBytes = errorMessage(error).getBytes(StandardCharsets.UTF_8);
            if (outPtr != 0L && outCap > 0L) {
                int copyLen = (int) Math.min(msgBytes.length, outCap);
                try {
                    cpu.getRam()
                        .writeBytes(outPtr, msgBytes, 0, copyLen);
                } catch (TrapException ignored) {}
            }
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_CALL_FAILED);
            cpu.setReg(RiscVCpu.REG_A1, (long) msgBytes.length);
            return;
        }

        byte[] encoded = OcValueCodec.encodeTuple(result, this);
        writeGuestBytesResult(encoded, outPtr, outCap);
    }

    private Object[] decodeGuestArgs(long argsPtr, long argsLen) throws TrapException {
        if (argsLen < 0L || argsLen > MAX_INVOKE_ARGS_LEN) {
            throw new IllegalArgumentException("Invalid args length: " + argsLen);
        }
        if (argsLen == 0L) {
            return new Object[0];
        }
        byte[] raw = cpu.getRam()
            .readBytes(argsPtr, (int) argsLen);
        return OcValueCodec.decodeTuple(raw, this);
    }

    private String readGuestString(long ptr, long len) throws TrapException {
        if (len < 0L || len > MAX_STRING_ARG_LEN) {
            throw new TrapException(TrapException.CAUSE_LOAD_ACCESS_FAULT, ptr, "Invalid guest string length: " + len);
        }
        if (len == 0L) {
            return "";
        }
        byte[] bytes = cpu.getRam()
            .readBytes(ptr, (int) len);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private long writeGuestBytesResult(byte[] payload, long outPtr, long outCap) {
        if (outCap < 0L) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_ARG);
            return SyscallNumbers.ERR_INVALID_ARG;
        }
        if ((long) payload.length > outCap) {
            pendingOverflowResult = payload;
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_BUFFER_TOO_SMALL);
            cpu.setReg(RiscVCpu.REG_A1, (long) payload.length);
            return SyscallNumbers.ERR_BUFFER_TOO_SMALL;
        }
        try {
            if (payload.length > 0) {
                cpu.getRam()
                    .writeBytes(outPtr, payload);
            }
            cpu.setReg(RiscVCpu.REG_A0, (long) payload.length);
            return (long) payload.length;
        } catch (TrapException e) {
            cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_FAULT);
            return SyscallNumbers.ERR_FAULT;
        }
    }

    private Component findVisibleComponent(String address) {
        Node self = machine.node();
        if (self == null || self.network() == null || address == null) {
            return null;
        }
        Node target = self.network()
            .node(address);
        if (target instanceof Component) {
            Component comp = (Component) target;
            if (comp.canBeSeenFrom(self) || comp == self) {
                return comp;
            }
        }
        return null;
    }

    private static String errorMessage(Throwable t) {
        if (t == null) return "unknown error";
        if (t.getMessage() != null && !t.getMessage()
            .isEmpty()) {
            return t.getMessage();
        }
        return t.getClass()
            .getSimpleName();
    }

    @Override
    public int registerValue(Value value) {
        if (value == null || valueHandles.size() >= OcRiscVConfig.maxValueHandles) {
            return -1;
        }
        int id = nextValueHandleId++;
        valueHandles.put(Integer.valueOf(id), value);
        return id;
    }

    @Override
    public Value resolveValue(int handleId) {
        return valueHandles.get(Integer.valueOf(handleId));
    }

    private void disposeAllValues() {
        for (Value v : valueHandles.values()) {
            try {
                v.dispose(machine);
            } catch (Throwable ignored) {}
        }
        valueHandles.clear();
        nextValueHandleId = 1;
    }

    @Override
    public void save(NBTTagCompound nbt) {
        if (cpu == null) {
            return;
        }
        NBTTagCompound tag = new NBTTagCompound();
        tag.setBoolean("initialized", initialized);
        tag.setBoolean("linuxMode", linuxMode);
        tag.setInteger("memoryBytes", memoryBytes);
        tag.setBoolean("waitingForSignal", waitingForSignal);
        tag.setLong("waitDeadline", waitDeadlineWorldTime);
        tag.setLong("waitOutPtr", waitOutPtr);
        tag.setLong("waitOutCap", waitOutCap);
        if (pendingOverflowResult != null) {
            tag.setByteArray("pendingOverflow", pendingOverflowResult);
        }

        NBTTagCompound cpuTag = new NBTTagCompound();
        cpu.save(cpuTag);
        tag.setTag("cpu", cpuTag);

        if (syscon != null) {
            NBTTagCompound sysconTag = new NBTTagCompound();
            syscon.save(sysconTag);
            tag.setTag("syscon", sysconTag);
        }
        if (clint != null) {
            NBTTagCompound clintTag = new NBTTagCompound();
            clint.save(clintTag);
            tag.setTag("clint", clintTag);
        }
        if (plic != null) {
            NBTTagCompound plicTag = new NBTTagCompound();
            plic.save(plicTag);
            tag.setTag("plic", plicTag);
        }
        if (uart != null) {
            NBTTagCompound uartTag = new NBTTagCompound();
            uart.save(uartTag);
            tag.setTag("uart", uartTag);
        }
        if (consoleBridge != null) {
            NBTTagCompound consoleTag = new NBTTagCompound();
            consoleBridge.save(consoleTag);
            tag.setTag("console", consoleTag);
        }

        nbt.setTag(NBT_ROOT, tag);
    }

    @Override
    public void load(NBTTagCompound nbt) {
        if (!nbt.hasKey(NBT_ROOT)) {
            return;
        }
        NBTTagCompound tag = nbt.getCompoundTag(NBT_ROOT);
        int savedMem = tag.getInteger("memoryBytes");
        if (cpu == null && savedMem > 0) {
            memoryBytes = Math.min(savedMem, OcRiscVConfig.maxRamBytes);
            initPlatform(new RamMemory(RamMemory.RAM_BASE, memoryBytes));
        }
        if (cpu == null) {
            return;
        }

        initialized = tag.getBoolean("initialized");
        linuxMode = tag.getBoolean("linuxMode");
        waitingForSignal = tag.getBoolean("waitingForSignal");
        waitDeadlineWorldTime = tag.getLong("waitDeadline");
        waitOutPtr = tag.getLong("waitOutPtr");
        waitOutCap = tag.getLong("waitOutCap");
        pendingOverflowResult = tag.hasKey("pendingOverflow") ? tag.getByteArray("pendingOverflow") : null;
        pendingSync = null;
        bufferedSignal = null;

        if (tag.hasKey("cpu")) {
            cpu.load(tag.getCompoundTag("cpu"));
        }
        if (syscon != null && tag.hasKey("syscon")) {
            syscon.load(tag.getCompoundTag("syscon"));
        }
        if (clint != null && tag.hasKey("clint")) {
            clint.load(tag.getCompoundTag("clint"));
            clint.attachCsrs(cpu.getCsrs());
        }
        if (plic != null && tag.hasKey("plic")) {
            plic.load(tag.getCompoundTag("plic"));
            plic.updateCsrs(cpu.getCsrs());
        }
        if (uart != null && tag.hasKey("uart")) {
            uart.load(tag.getCompoundTag("uart"));
        }
        if (consoleBridge != null && tag.hasKey("console")) {
            consoleBridge.load(tag.getCompoundTag("console"));
        }
        if (nativeSession != null && nativeSession.isOpen()) {
            nativeSession.setJitEnabled(OcRiscVConfig.enableNativeJit);
        }
        syncCpuToNativeIfActive();
    }

    private static final class LinuxScanResult {

        final byte[] kernelBytes;
        final byte[] initrdBytes;
        final String cmdline;
        final List<VirtioBlockDevice.BlockBackend> backends;

        LinuxScanResult(byte[] kernelBytes, byte[] initrdBytes, String cmdline,
            List<VirtioBlockDevice.BlockBackend> backends) {
            this.kernelBytes = kernelBytes;
            this.initrdBytes = initrdBytes;
            this.cmdline = cmdline;
            this.backends = backends;
        }
    }

    private static final class PendingSync {

        enum Kind {
            BOOT_EEPROM,
            LINUX_BOOT_SCAN,
            FLUSH_CONSOLE,
            COMPONENT_INVOKE,
            VALUE_INVOKE
        }

        final Kind kind;
        final String address;
        final String screenAddress;
        final String cmdlineOverride;
        final Value value;
        final String method;
        final Object[] args;
        final long outPtr;
        final long outCap;
        final boolean sleepAfterFlush;
        final boolean shutdownAfterFlush;
        final boolean rebootAfterFlush;

        Object[] result;
        LinuxScanResult linuxScan;
        Throwable error;

        private PendingSync(Kind kind, String address, String screenAddress, String cmdlineOverride, Value value,
            String method, Object[] args, long outPtr, long outCap, boolean sleepAfterFlush, boolean shutdownAfterFlush,
            boolean rebootAfterFlush) {
            this.kind = kind;
            this.address = address;
            this.screenAddress = screenAddress;
            this.cmdlineOverride = cmdlineOverride;
            this.value = value;
            this.method = method;
            this.args = args;
            this.outPtr = outPtr;
            this.outCap = outCap;
            this.sleepAfterFlush = sleepAfterFlush;
            this.shutdownAfterFlush = shutdownAfterFlush;
            this.rebootAfterFlush = rebootAfterFlush;
        }

        static PendingSync bootEeprom(String eepromAddr) {
            return new PendingSync(
                Kind.BOOT_EEPROM,
                eepromAddr,
                null,
                null,
                null,
                "get",
                new Object[0],
                0L,
                0L,
                false,
                false,
                false);
        }

        static PendingSync linuxBootScan(String eepromAddr, String cmdlineOverride) {
            return new PendingSync(
                Kind.LINUX_BOOT_SCAN,
                eepromAddr,
                null,
                cmdlineOverride,
                null,
                null,
                null,
                0L,
                0L,
                false,
                false,
                false);
        }

        static PendingSync flushConsole(String gpuAddr, String screenAddr, boolean sleepAfterFlush) {
            return new PendingSync(
                Kind.FLUSH_CONSOLE,
                gpuAddr,
                screenAddr,
                null,
                null,
                null,
                null,
                0L,
                0L,
                sleepAfterFlush,
                false,
                false);
        }

        static PendingSync flushConsoleForShutdown(String gpuAddr, String screenAddr, boolean reboot) {
            return new PendingSync(
                Kind.FLUSH_CONSOLE,
                gpuAddr,
                screenAddr,
                null,
                null,
                null,
                null,
                0L,
                0L,
                false,
                true,
                reboot);
        }

        static PendingSync componentInvoke(String addr, String method, Object[] args, long outPtr, long outCap) {
            return new PendingSync(
                Kind.COMPONENT_INVOKE,
                addr,
                null,
                null,
                null,
                method,
                args,
                outPtr,
                outCap,
                false,
                false,
                false);
        }

        static PendingSync valueInvoke(Value val, String method, Object[] args, long outPtr, long outCap) {
            return new PendingSync(
                Kind.VALUE_INVOKE,
                null,
                null,
                null,
                val,
                method,
                args,
                outPtr,
                outCap,
                false,
                false,
                false);
        }
    }
}
