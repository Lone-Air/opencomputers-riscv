package com.ocriscv.cpu;

import java.util.List;

import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.MmioDevice;
import com.ocriscv.platform.PhysicalBus;
import com.ocriscv.platform.PlicDevice;
import com.ocriscv.platform.SysconDevice;

/**
 * Manages the lifetime of a single native {@code rv64_cpu_t} execution context and bridges
 * batch instruction execution, state synchronization, CLINT/PLIC interrupts, and Java MMIO
 * device accesses between {@link NativeCpuBridge} and {@link RiscVCpu}.
 */
public final class NativeExecutionSession implements AutoCloseable {

    /**
     * Summary of a batched native execution slice returned by
     * {@link NativeExecutionSession#runBatch(RiscVCpu, MemoryBus, ClintDevice, PlicDevice, int, long)}.
     */
    public static final class SliceResult {

        public final int exitCode;
        public final int stepsExecuted;
        public final long trapCause;
        public final long trapTval;

        public SliceResult(int exitCode, int stepsExecuted, long trapCause, long trapTval) {
            this.exitCode = exitCode;
            this.stepsExecuted = stepsExecuted;
            this.trapCause = trapCause;
            this.trapTval = trapTval;
        }

        public int getExitCode() {
            return exitCode;
        }

        public int getStepsExecuted() {
            return stepsExecuted;
        }

        public long getTrapCause() {
            return trapCause;
        }

        public long getTrapTval() {
            return trapTval;
        }
    }

    private final Object vramLock = new Object();
    private volatile long handle;

    // Reusable per-session scratch arrays to avoid heap allocation in hot execution slices.
    private final long[] regsBuf = new long[32];
    private final long[] fregsBuf = new long[32];
    private final long[] csrsBuf = new long[NativeCpuBridge.CSR_ARRAY_LEN];
    private final long[] clintParams = new long[NativeCpuBridge.CLINT_PARAMS_LEN];
    private final long[] outMeta = new long[NativeCpuBridge.OUT_META_LEN];

    public NativeExecutionSession(long ramBase, long ramSize) {
        if (!NativeLoader.isAvailable()) {
            throw new IllegalStateException("Native RV64GC JNI library is not available");
        }
        if (ramSize < 0L) {
            throw new IllegalArgumentException("RAM size must be non-negative: " + ramSize);
        }
        long created = NativeCpuBridge.create(ramBase, ramSize);
        if (created == 0L) {
            throw new IllegalStateException("Failed to allocate native RV64GC context (ramSize=" + ramSize + ")");
        }
        this.handle = created;
    }

    public long getHandle() {
        return handle;
    }

    public boolean isOpen() {
        return handle != 0L;
    }

    @Override
    public synchronized void close() {
        synchronized (vramLock) {
            if (handle != 0L) {
                long h = handle;
                handle = 0L;
                NativeCpuBridge.destroy(h);
            }
        }
    }

    @Override
    protected void finalize() throws Throwable {
        try {
            close();
        } finally {
            super.finalize();
        }
    }

    private long requireOpenHandle() {
        long h = this.handle;
        if (h == 0L) {
            throw new IllegalStateException("NativeExecutionSession is closed");
        }
        return h;
    }

    public void reset(long entryPc) {
        NativeCpuBridge.reset(requireOpenHandle(), entryPc);
    }

    public void flushTlb() {
        NativeCpuBridge.flushTlb(requireOpenHandle());
    }

    public void advancePcAfterEcall() {
        NativeCpuBridge.advancePcAfterEcall(requireOpenHandle());
    }

    public void setMip(long mip) {
        NativeCpuBridge.setMip(requireOpenHandle(), mip);
    }

    public void setJitEnabled(boolean enabled) {
        NativeCpuBridge.setJitEnabled(requireOpenHandle(), enabled);
    }

    public boolean isJitActive() {
        return NativeCpuBridge.isJitActive(requireOpenHandle());
    }

    public int getJitCompiledBlocks() {
        return NativeCpuBridge.getJitCompiledBlocks(requireOpenHandle());
    }

    public long getJitFlushCount() {
        return NativeCpuBridge.getJitFlushCount(requireOpenHandle());
    }

    public long getJitExecSteps() {
        return NativeCpuBridge.getJitExecSteps(requireOpenHandle());
    }

    public long getJitFallbackSteps() {
        return NativeCpuBridge.getJitFallbackSteps(requireOpenHandle());
    }

    public long getJitVmExitSteps() {
        return NativeCpuBridge.getJitVmExitSteps(requireOpenHandle());
    }

    /**
     * Configures (or disables when {@code base == 0 || width <= 0 || height <= 0}) the native
     * linear 32bpp VRAM aperture for zero-VM-exit framebuffer reads and writes.
     */
    public void configureVram(long base, int width, int height) {
        synchronized (vramLock) {
            long h = this.handle;
            if (h != 0L) {
                NativeCpuBridge.nativeConfigureVram(h, base, width, height);
            }
        }
    }

    /**
     * Copies Java pixel data into the active native VRAM aperture (or clears native VRAM to zero
     * when {@code srcPixels == null}), updating dirty bits and write flag cleanly.
     */
    public void writeVramPixels(int[] srcPixels, boolean markDirty, boolean hasWrites) {
        synchronized (vramLock) {
            long h = this.handle;
            if (h != 0L) {
                NativeCpuBridge.nativeWriteVramPixels(h, srcPixels, markDirty, hasWrites);
            }
        }
    }

    /**
     * Atomically drains dirty {@code 32x32} tiles from native VRAM into {@code dstPixels} and
     * records their bitset words into {@code outDirtyBits} in one bulk JNI call.
     *
     * @return {@code true} if guest pixel writes have occurred in native VRAM
     */
    public boolean drainVramDirtyTiles(int[] dstPixels, long[] outDirtyBits) {
        synchronized (vramLock) {
            long h = this.handle;
            if (h == 0L) {
                return false;
            }
            return NativeCpuBridge.nativeDrainVramDirtyTiles(h, dstPixels, outDirtyBits);
        }
    }

    private void packCpuState(RiscVCpu cpu) {
        regsBuf[0] = 0L;
        for (int i = 1; i < 32; i++) {
            regsBuf[i] = cpu.getReg(i);
        }

        FpUnit fp = cpu.getFpUnit();
        for (int i = 0; i < 32; i++) {
            fregsBuf[i] = fp.getRawReg(i);
        }

        CsrFile csrs = cpu.getCsrs();
        csrsBuf[NativeCpuBridge.CSR_IDX_PC] = cpu.getPc();
        csrsBuf[NativeCpuBridge.CSR_IDX_PRIVILEGE] = cpu.getPrivilege();
        csrsBuf[NativeCpuBridge.CSR_IDX_HOST_SBI_ENABLED] = cpu.isHostSbiEnabled() ? 1L : 0L;
        csrsBuf[NativeCpuBridge.CSR_IDX_RES_VALID] = cpu.isReservationValid() ? 1L : 0L;
        csrsBuf[NativeCpuBridge.CSR_IDX_RES_ADDR] = cpu.getReservationAddr();
        csrsBuf[NativeCpuBridge.CSR_IDX_PENDING_ECALL_LEN] = cpu.getPendingEcallLength();
        csrsBuf[NativeCpuBridge.CSR_IDX_MSTATUS] = csrs.getMstatus();
        csrsBuf[NativeCpuBridge.CSR_IDX_MISA] = csrs.getMisa();
        csrsBuf[NativeCpuBridge.CSR_IDX_MEDELEG] = csrs.getMedeleg();
        csrsBuf[NativeCpuBridge.CSR_IDX_MIDELEG] = csrs.getMideleg();
        csrsBuf[NativeCpuBridge.CSR_IDX_MIE] = csrs.getMie();
        csrsBuf[NativeCpuBridge.CSR_IDX_MTVEC] = csrs.getMtvec();
        csrsBuf[NativeCpuBridge.CSR_IDX_MCOUNTEREN] = csrs.getMcounteren();
        csrsBuf[NativeCpuBridge.CSR_IDX_MSCRATCH] = csrs.getMscratch();
        csrsBuf[NativeCpuBridge.CSR_IDX_MEPC] = csrs.getMepc();
        csrsBuf[NativeCpuBridge.CSR_IDX_MCAUSE] = csrs.getMcause();
        csrsBuf[NativeCpuBridge.CSR_IDX_MTVAL] = csrs.getMtval();
        csrsBuf[NativeCpuBridge.CSR_IDX_MIP] = csrs.getMip();
        csrsBuf[NativeCpuBridge.CSR_IDX_MCYCLE] = csrs.getMcycle();
        csrsBuf[NativeCpuBridge.CSR_IDX_MINSTRET] = csrs.getMinstret();
        csrsBuf[NativeCpuBridge.CSR_IDX_STVEC] = csrs.getStvec();
        csrsBuf[NativeCpuBridge.CSR_IDX_SCOUNTEREN] = csrs.getScounteren();
        csrsBuf[NativeCpuBridge.CSR_IDX_SSCRATCH] = csrs.getSscratch();
        csrsBuf[NativeCpuBridge.CSR_IDX_SEPC] = csrs.getSepc();
        csrsBuf[NativeCpuBridge.CSR_IDX_SCAUSE] = csrs.getScause();
        csrsBuf[NativeCpuBridge.CSR_IDX_STVAL] = csrs.getStval();
        csrsBuf[NativeCpuBridge.CSR_IDX_SATP] = csrs.getSatp();
        csrsBuf[NativeCpuBridge.CSR_IDX_FCSR] = csrs.getFcsr() & 0xFFL;
        csrsBuf[NativeCpuBridge.CSR_IDX_TIME_VALUE] = csrs.getTimeValue();
    }

    /**
     * Copies integer registers, floating-point registers, PC, privilege state, and CSRs from
     * the Java {@link RiscVCpu} into the native execution context and flushes both the native
     * TLB and the TCG-JIT code cache (use at boot, reset, ExitBootServices, or RAM reloads).
     */
    public void pushCpuStateToNative(RiscVCpu cpu) {
        long h = requireOpenHandle();
        if (cpu == null) {
            throw new IllegalArgumentException("cpu must not be null");
        }
        packCpuState(cpu);
        NativeCpuBridge.syncStateToNative(h, regsBuf, fregsBuf, csrsBuf);
    }

    /**
     * Lightweight sync copying integer registers, floating-point registers, PC, privilege state,
     * reservation state, and CSRs into the native execution context WITHOUT flushing the TCG-JIT
     * code cache (only flushes the native TLB if {@code satp} changed).
     */
    public void pushCpuRegsToNative(RiscVCpu cpu) {
        long h = requireOpenHandle();
        if (cpu == null) {
            throw new IllegalArgumentException("cpu must not be null");
        }
        packCpuState(cpu);
        NativeCpuBridge.syncCpuRegsToNative(h, regsBuf, fregsBuf, csrsBuf);
    }

    /**
     * Copies integer registers, floating-point registers, PC, privilege state, and CSRs from
     * the native execution context back into the Java {@link RiscVCpu}.
     */
    public void pullCpuStateFromNative(RiscVCpu cpu) {
        long h = requireOpenHandle();
        if (cpu == null) {
            throw new IllegalArgumentException("cpu must not be null");
        }

        NativeCpuBridge.syncStateFromNative(h, regsBuf, fregsBuf, csrsBuf);

        for (int i = 1; i < 32; i++) {
            cpu.setReg(i, regsBuf[i]);
        }

        FpUnit fp = cpu.getFpUnit();
        for (int i = 0; i < 32; i++) {
            fp.setRawReg(i, fregsBuf[i]);
        }

        cpu.setPc(csrsBuf[NativeCpuBridge.CSR_IDX_PC]);

        int priv = (int) csrsBuf[NativeCpuBridge.CSR_IDX_PRIVILEGE];
        if (priv == RiscVCpu.PRIV_U || priv == RiscVCpu.PRIV_S || priv == RiscVCpu.PRIV_M) {
            cpu.setPrivilege(priv);
        }

        cpu.setHostSbiEnabledRaw(csrsBuf[NativeCpuBridge.CSR_IDX_HOST_SBI_ENABLED] != 0L);
        cpu.setReservation(csrsBuf[NativeCpuBridge.CSR_IDX_RES_VALID] != 0L, csrsBuf[NativeCpuBridge.CSR_IDX_RES_ADDR]);
        cpu.setPendingEcallLength((int) csrsBuf[NativeCpuBridge.CSR_IDX_PENDING_ECALL_LEN]);

        CsrFile csrs = cpu.getCsrs();
        csrs.setMstatus(csrsBuf[NativeCpuBridge.CSR_IDX_MSTATUS]);
        csrs.setMisa(csrsBuf[NativeCpuBridge.CSR_IDX_MISA]);
        csrs.setMedeleg(csrsBuf[NativeCpuBridge.CSR_IDX_MEDELEG]);
        csrs.setMideleg(csrsBuf[NativeCpuBridge.CSR_IDX_MIDELEG]);
        csrs.setMie(csrsBuf[NativeCpuBridge.CSR_IDX_MIE]);
        csrs.setMtvec(csrsBuf[NativeCpuBridge.CSR_IDX_MTVEC]);
        csrs.setMcounteren(csrsBuf[NativeCpuBridge.CSR_IDX_MCOUNTEREN]);
        csrs.setMscratch(csrsBuf[NativeCpuBridge.CSR_IDX_MSCRATCH]);
        csrs.setMepc(csrsBuf[NativeCpuBridge.CSR_IDX_MEPC]);
        csrs.setMcause(csrsBuf[NativeCpuBridge.CSR_IDX_MCAUSE]);
        csrs.setMtval(csrsBuf[NativeCpuBridge.CSR_IDX_MTVAL]);
        csrs.setMip(csrsBuf[NativeCpuBridge.CSR_IDX_MIP]);
        csrs.setMcycle(csrsBuf[NativeCpuBridge.CSR_IDX_MCYCLE]);
        csrs.setMinstret(csrsBuf[NativeCpuBridge.CSR_IDX_MINSTRET]);
        csrs.setStvec(csrsBuf[NativeCpuBridge.CSR_IDX_STVEC]);
        csrs.setScounteren(csrsBuf[NativeCpuBridge.CSR_IDX_SCOUNTEREN]);
        csrs.setSscratch(csrsBuf[NativeCpuBridge.CSR_IDX_SSCRATCH]);
        csrs.setSepc(csrsBuf[NativeCpuBridge.CSR_IDX_SEPC]);
        csrs.setScause(csrsBuf[NativeCpuBridge.CSR_IDX_SCAUSE]);
        csrs.setStval(csrsBuf[NativeCpuBridge.CSR_IDX_STVAL]);
        csrs.setSatp(csrsBuf[NativeCpuBridge.CSR_IDX_SATP]);
        csrs.setFcsrRaw((int) (csrsBuf[NativeCpuBridge.CSR_IDX_FCSR] & 0xFFL));
        csrs.setTimeValue(csrsBuf[NativeCpuBridge.CSR_IDX_TIME_VALUE]);

        cpu.flushTlb();
    }

    /**
     * Optional cooperative yield predicate polled between MMIO exits inside {@link #runBatch} so
     * heavy MMIO/VirtIO bursts cannot overrun a slice deadline or ignore server autosave/pause signals.
     */
    public interface YieldCheck {

        boolean shouldYield();
    }

    /**
     * Executes up to {@code maxSteps} instructions natively, servicing any MMIO reads/writes against
     * {@code bus}, synchronizing CLINT {@code mtime} and PLIC interrupt pending bits, and pulling
     * up-to-date CPU registers and CSRs back into {@code cpu} before returning.
     */
    public SliceResult runBatch(RiscVCpu cpu, MemoryBus bus, ClintDevice clint, PlicDevice plic, int maxSteps,
        long ticksPer256Insns) {
        return runBatch(cpu, bus, clint, plic, findSyscon(bus), maxSteps, ticksPer256Insns, 0L, null);
    }

    /**
     * Executes up to {@code maxSteps} instructions natively with an explicit {@link SysconDevice}
     * handle for immediate shutdown/reboot detection after MMIO stores.
     */
    public SliceResult runBatch(RiscVCpu cpu, MemoryBus bus, ClintDevice clint, PlicDevice plic, SysconDevice syscon,
        int maxSteps, long ticksPer256Insns) {
        return runBatch(cpu, bus, clint, plic, syscon, maxSteps, ticksPer256Insns, 0L, null);
    }

    /**
     * Executes up to {@code maxSteps} instructions natively with an explicit {@link SysconDevice}
     * handle, optional monotonic {@code deadlineNanos} ({@link System#nanoTime()}), and optional
     * {@link YieldCheck} evaluated after MMIO exits so MMIO/VirtIO bursts remain strictly bounded.
     */
    public SliceResult runBatch(RiscVCpu cpu, MemoryBus bus, ClintDevice clint, PlicDevice plic, SysconDevice syscon,
        int maxSteps, long ticksPer256Insns, long deadlineNanos, YieldCheck yieldCheck) {
        long h = requireOpenHandle();
        if (cpu == null) {
            throw new IllegalArgumentException("cpu must not be null");
        }
        if (bus == null) {
            throw new IllegalArgumentException("bus must not be null");
        }
        if (maxSteps <= 0) {
            return new SliceResult(NativeCpuBridge.EXIT_BUDGET, 0, 0L, 0L);
        }

        CsrFile csrs = cpu.getCsrs();
        if (clint != null) {
            clint.tick(0L, csrs);
        }
        if (plic != null) {
            plic.updateCsrs(csrs);
        }
        NativeCpuBridge.setMip(h, csrs.getMip());

        int remaining = maxSteps;
        int totalSteps = 0;
        int finalExitCode = NativeCpuBridge.EXIT_BUDGET;
        long finalTrapCause = 0L;
        long finalTrapTval = 0L;
        boolean needPostSyncClint = false;
        long postSyncMtime = 0L;
        int mmioExitCount = 0;

        while (remaining > 0) {
            long[] activeClintParams = null;
            if (clint != null) {
                clintParams[NativeCpuBridge.CLINT_IDX_MTIME] = clint.getMtime();
                clintParams[NativeCpuBridge.CLINT_IDX_MTIMECMP] = clint.getMtimecmp();
                clintParams[NativeCpuBridge.CLINT_IDX_STIMECMP] = clint.getStimecmp();
                clintParams[NativeCpuBridge.CLINT_IDX_SBI_TIMER_ARMED] = clint.isSbiTimerArmed() ? 1L : 0L;
                clintParams[NativeCpuBridge.CLINT_IDX_MSIP] = clint.getMsip() & 1L;
                clintParams[NativeCpuBridge.CLINT_IDX_TICKS_PER_256_INSNS] = Math.max(0L, ticksPer256Insns);
                activeClintParams = clintParams;
            }

            int exitCode = NativeCpuBridge.runSlice(h, remaining, activeClintParams, outMeta);
            int sliceSteps = (int) outMeta[NativeCpuBridge.OUT_IDX_STEPS_EXECUTED];
            if (sliceSteps < 0) {
                sliceSteps = 0;
            }
            totalSteps += sliceSteps;
            remaining -= sliceSteps;

            if (exitCode == NativeCpuBridge.EXIT_MMIO_READ || exitCode == NativeCpuBridge.EXIT_MMIO_WRITE) {
                // Pull native CSR snapshot so software CSR_SIP/CSR_MIP writes made during runSlice are preserved
                // and trap delegation/vector state is available if the MMIO access faults.
                NativeCpuBridge.syncStateFromNative(h, regsBuf, fregsBuf, csrsBuf);
                csrs.setMip(csrsBuf[NativeCpuBridge.CSR_IDX_MIP]);

                if (clint != null) {
                    syncClintMtime(clint, outMeta[NativeCpuBridge.OUT_IDX_NEW_MTIME], csrs);
                }

                long mmioAddr = outMeta[NativeCpuBridge.OUT_IDX_MMIO_PHYS_ADDR];
                int mmioWidth = (int) outMeta[NativeCpuBridge.OUT_IDX_MMIO_WIDTH];
                long mmioWriteVal = outMeta[NativeCpuBridge.OUT_IDX_MMIO_WRITE_VAL];

                long readValue = 0L;
                boolean fault = false;
                long faultCause = 0L;
                long faultTval = 0L;

                try {
                    if (exitCode == NativeCpuBridge.EXIT_MMIO_READ) {
                        readValue = performMmioRead(bus, mmioAddr, mmioWidth);
                    } else {
                        performMmioWrite(bus, mmioAddr, mmioWidth, mmioWriteVal);
                    }
                } catch (TrapException trap) {
                    fault = true;
                    faultCause = trap.getCauseCode();
                    faultTval = trap.getTval();
                }

                if (clint != null) {
                    clint.tick(0L, csrs);
                }
                if (plic != null) {
                    plic.updateCsrs(csrs);
                }
                NativeCpuBridge.setMip(h, csrs.getMip());
                NativeCpuBridge.completeMmio(h, readValue, fault, faultCause, faultTval);

                totalSteps++;
                remaining--;
                mmioExitCount++;

                if (fault && isUnhandledSyncTrap(csrsBuf, faultCause)) {
                    finalExitCode = NativeCpuBridge.EXIT_UNHANDLED_TRAP;
                    finalTrapCause = faultCause;
                    finalTrapTval = faultTval;
                    break;
                }

                if (syscon != null && syscon.getRequestedAction() != SysconDevice.ACTION_NONE) {
                    finalExitCode = NativeCpuBridge.EXIT_BUDGET;
                    break;
                }

                // Check wall-clock deadline and cooperative yield periodically on MMIO bursts
                // (every 16 MMIO ops, or on every VirtIO/GfxAccel/SCSI/Tablet MMIO access) so heavy disk/console/gfx
                // I/O cannot overrun maxSliceMillis or stall server autosave/pause.
                if ((mmioExitCount & 15) == 0 || (mmioAddr >= 0x1000_1000L && mmioAddr < 0x1002_0000L)) {
                    if ((deadlineNanos != 0L && System.nanoTime() - deadlineNanos >= 0L)
                        || (yieldCheck != null && yieldCheck.shouldYield())) {
                        finalExitCode = NativeCpuBridge.EXIT_BUDGET;
                        break;
                    }
                }
            } else {
                finalExitCode = exitCode;
                finalTrapCause = outMeta[NativeCpuBridge.OUT_IDX_TRAP_CAUSE];
                finalTrapTval = outMeta[NativeCpuBridge.OUT_IDX_TRAP_TVAL];
                if (clint != null) {
                    needPostSyncClint = true;
                    postSyncMtime = outMeta[NativeCpuBridge.OUT_IDX_NEW_MTIME];
                }
                break;
            }
        }

        pullCpuStateFromNative(cpu);

        if (finalExitCode == NativeCpuBridge.EXIT_UNHANDLED_TRAP) {
            cpu.setLastUnhandledTrap(
                new TrapException(finalTrapCause, finalTrapTval, TrapException.causeName(finalTrapCause)));
        } else {
            cpu.setLastUnhandledTrap(null);
        }

        if (needPostSyncClint && clint != null) {
            syncClintMtime(clint, postSyncMtime, csrs);
        }
        if (plic != null) {
            plic.updateCsrs(csrs);
        }
        NativeCpuBridge.setMip(h, csrs.getMip());

        return new SliceResult(finalExitCode, totalSteps, finalTrapCause, finalTrapTval);
    }

    private static SysconDevice findSyscon(MemoryBus bus) {
        if (!(bus instanceof PhysicalBus)) {
            return null;
        }
        List<MmioDevice> devices = ((PhysicalBus) bus).getDevices();
        for (int i = 0; i < devices.size(); i++) {
            MmioDevice dev = devices.get(i);
            if (dev instanceof SysconDevice) {
                return (SysconDevice) dev;
            }
        }
        return null;
    }

    private static void syncClintMtime(ClintDevice clint, long newMtime, CsrFile csrs) {
        long delta = newMtime - clint.getMtime();
        if (delta >= 0L) {
            clint.tick(delta, csrs);
        } else {
            clint.write64(ClintDevice.MTIME_OFFSET, newMtime);
            clint.tick(0L, csrs);
        }
    }

    private static long performMmioRead(MemoryBus bus, long physAddr, int width) throws TrapException {
        switch (width) {
            case 1:
                return bus.read8(physAddr) & 0xFFL;
            case 2:
                return bus.read16(physAddr) & 0xFFFFL;
            case 4:
                return bus.read32(physAddr) & 0xFFFF_FFFFL;
            case 8:
                return bus.read64(physAddr);
            default:
                throw new TrapException(
                    TrapException.CAUSE_LOAD_ACCESS_FAULT,
                    physAddr,
                    String.format("Unsupported MMIO read width %d at 0x%016x", width, physAddr));
        }
    }

    private static void performMmioWrite(MemoryBus bus, long physAddr, int width, long value) throws TrapException {
        switch (width) {
            case 1:
                bus.write8(physAddr, (int) (value & 0xFFL));
                return;
            case 2:
                bus.write16(physAddr, (int) (value & 0xFFFFL));
                return;
            case 4:
                bus.write32(physAddr, (int) value);
                return;
            case 8:
                bus.write64(physAddr, value);
                return;
            default:
                throw new TrapException(
                    TrapException.CAUSE_STORE_ACCESS_FAULT,
                    physAddr,
                    String.format("Unsupported MMIO write width %d at 0x%016x", width, physAddr));
        }
    }

    private static boolean isUnhandledSyncTrap(long[] csrsSnapshot, long cause) {
        int priv = (int) csrsSnapshot[NativeCpuBridge.CSR_IDX_PRIVILEGE];
        boolean delegateToS = false;
        if (priv <= CsrFile.PRIV_S && cause >= 0L && cause < 64L) {
            long medeleg = csrsSnapshot[NativeCpuBridge.CSR_IDX_MEDELEG];
            delegateToS = ((medeleg >>> cause) & 1L) != 0L;
        }
        long tvec = delegateToS ? csrsSnapshot[NativeCpuBridge.CSR_IDX_STVEC]
            : csrsSnapshot[NativeCpuBridge.CSR_IDX_MTVEC];
        return tvec == 0L;
    }
}
