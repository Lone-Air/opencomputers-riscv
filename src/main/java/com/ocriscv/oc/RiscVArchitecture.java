package com.ocriscv.oc;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;

import com.ocriscv.OcRiscVConfig;
import com.ocriscv.OcRiscVMod;
import com.ocriscv.cpu.ElfLoader;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;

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
 * OpenComputers {@link Architecture} implementation running a pure-Java 64-bit RISC-V (RV64IMAC + Zicsr) CPU
 * with an ECALL syscall ABI for OpenComputers components, signals, and machine management.
 */
@Architecture.Name(RiscVArchitecture.ARCHITECTURE_NAME)
public class RiscVArchitecture implements Architecture, OcValueCodec.ValueHandleRegistry {

    public static final String ARCHITECTURE_NAME = "RISC-V (RV64IMAC)";

    private static final String NBT_ROOT = "ocRiscV";
    private static final int MAX_STRING_ARG_LEN = 64 * 1024;
    private static final int MAX_INVOKE_ARGS_LEN = 256 * 1024;

    private final Machine machine;

    private RiscVCpu cpu;
    private int memoryBytes;
    private boolean initialized;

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
        RamMemory ram = new RamMemory(RamMemory.RAM_BASE, memoryBytes);
        this.cpu = new RiscVCpu(ram);
        this.initialized = false;
        this.pendingSync = null;
        this.waitingForSignal = false;
        this.bufferedSignal = null;
        this.pendingOverflowResult = null;
        return true;
    }

    @Override
    public void close() {
        disposeAllValues();
        this.cpu = null;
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

        cpu.getCsrs()
            .setTimeValue((long) (machine.upTime() * 1000.0));

        // 1. Handle return from a synchronized server-thread call.
        if (isSynchronizedReturn) {
            PendingSync completed = this.pendingSync;
            this.pendingSync = null;
            if (completed != null) {
                if (completed.kind == PendingSync.Kind.BOOT_EEPROM) {
                    ExecutionResult bootErr = finishBootFromEeprom(completed);
                    if (bootErr != null) {
                        return bootErr;
                    }
                } else {
                    finishInvokeResult(completed.result, completed.error, completed.outPtr, completed.outCap);
                    cpu.advancePcAfterEcall();
                }
            }
        } else if (!initialized) {
            // 2. First run: locate an attached EEPROM and fetch its contents on the server thread.
            String eepromAddr = findEepromAddress();
            if (eepromAddr == null) {
                return new ExecutionResult.Error("no bootable EEPROM found");
            }
            this.pendingSync = PendingSync.bootEeprom(eepromAddr);
            return new ExecutionResult.SynchronizedCall();
        } else if (waitingForSignal) {
            // 3. Resume a blocking SYS_PULL_SIGNAL syscall.
            ExecutionResult sleepAgain = resumePullSignalWait();
            if (sleepAgain != null) {
                return sleepAgain;
            }
        }

        // 4. Execute a slice of RV64IMAC instructions.
        int sliceBudget = Math.max(1000, OcRiscVConfig.instructionsPerTickSlice);
        for (int i = 0; i < sliceBudget; i++) {
            RiscVCpu.StepOutcome outcome = cpu.step();
            switch (outcome) {
                case CONTINUE:
                    break;
                case WFI:
                    return new ExecutionResult.Sleep(1);
                case UNHANDLED_TRAP: {
                    TrapException trap = cpu.getLastUnhandledTrap();
                    String detail = (trap != null) ? String.format(
                        "RISC-V trap (%s) at pc=0x%016x tval=0x%016x",
                        TrapException.causeName(trap.getCauseCode()),
                        cpu.getPc(),
                        trap.getTval()) : "RISC-V unhandled trap";
                    return new ExecutionResult.Error(detail);
                }
                case ECALL: {
                    ExecutionResult yieldResult = handleEcall();
                    if (yieldResult != null) {
                        return yieldResult;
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

    private String findEepromAddress() {
        Map<String, String> components = machine.components();
        if (components == null) {
            return null;
        }
        synchronized (components) {
            for (Map.Entry<String, String> entry : components.entrySet()) {
                if ("eeprom".equals(entry.getValue())) {
                    return entry.getKey();
                }
            }
        }
        return null;
    }

    private ExecutionResult finishBootFromEeprom(PendingSync completed) {
        if (completed.error != null) {
            return new ExecutionResult.Error("failed to read EEPROM: " + errorMessage(completed.error));
        }
        if (completed.result == null || completed.result.length == 0 || completed.result[0] == null) {
            return new ExecutionResult.Error("EEPROM is empty");
        }

        byte[] image;
        Object raw = completed.result[0];
        if (raw instanceof byte[]) {
            image = (byte[]) raw;
        } else if (raw instanceof String) {
            // Preserve raw 8-bit bytes if an EEPROM returned ISO-8859-1 string data.
            image = ((String) raw).getBytes(StandardCharsets.ISO_8859_1);
        } else {
            return new ExecutionResult.Error(
                "unsupported EEPROM data type: " + raw.getClass()
                    .getSimpleName());
        }

        if (image.length == 0) {
            return new ExecutionResult.Error("EEPROM is empty");
        }

        try {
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
            this.initialized = true;
            return null;
        } catch (IllegalArgumentException e) {
            return new ExecutionResult.Error("boot image error: " + e.getMessage());
        }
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

        cpu.setReg(RiscVCpu.REG_A0, SyscallNumbers.ERR_INVALID_SYSCALL);
        cpu.advancePcAfterEcall();
        return null;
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
            cpu = new RiscVCpu(new RamMemory(RamMemory.RAM_BASE, memoryBytes));
        }
        if (cpu == null) {
            return;
        }

        initialized = tag.getBoolean("initialized");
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
    }

    private static final class PendingSync {

        enum Kind {
            BOOT_EEPROM,
            COMPONENT_INVOKE,
            VALUE_INVOKE
        }

        final Kind kind;
        final String address;
        final Value value;
        final String method;
        final Object[] args;
        final long outPtr;
        final long outCap;

        Object[] result;
        Throwable error;

        private PendingSync(Kind kind, String address, Value value, String method, Object[] args, long outPtr,
            long outCap) {
            this.kind = kind;
            this.address = address;
            this.value = value;
            this.method = method;
            this.args = args;
            this.outPtr = outPtr;
            this.outCap = outCap;
        }

        static PendingSync bootEeprom(String eepromAddr) {
            return new PendingSync(Kind.BOOT_EEPROM, eepromAddr, null, "get", new Object[0], 0L, 0L);
        }

        static PendingSync componentInvoke(String addr, String method, Object[] args, long outPtr, long outCap) {
            return new PendingSync(Kind.COMPONENT_INVOKE, addr, null, method, args, outPtr, outCap);
        }

        static PendingSync valueInvoke(Value val, String method, Object[] args, long outPtr, long outCap) {
            return new PendingSync(Kind.VALUE_INVOKE, null, val, method, args, outPtr, outCap);
        }
    }
}
