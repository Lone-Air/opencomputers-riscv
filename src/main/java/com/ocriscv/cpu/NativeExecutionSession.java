package com.ocriscv.cpu;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

import com.ocriscv.platform.ClintDevice;
import com.ocriscv.platform.MmioDevice;
import com.ocriscv.platform.PFlashCfi01Device;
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

    /**
     * Shared native handle lifetime guard synchronizing concurrent JNI readers/writers (such as
     * {@link RamMemory} and VRAM drains) against {@link #close()} / {@link NativeCpuBridge#destroy(long)}.
     *
     * <p>
     * Lock hierarchy: {@code handleGuard.lock} is strictly outer to {@code vramLock}. Readers hold
     * {@code handleGuard.lock.readLock()} around each native call; {@link #close()} acquires
     * {@code handleGuard.lock.writeLock()} before zeroing {@link #handle} and freeing the native context.
     */
    static final class HandleGuard {

        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        volatile long handle;

        HandleGuard(long handle) {
            this.handle = handle;
        }
    }

    private static final ConcurrentHashMap<Long, HandleGuard> ACTIVE_GUARDS = new ConcurrentHashMap<Long, HandleGuard>();

    static HandleGuard lookupGuard(long handle) {
        return handle == 0L ? null : ACTIVE_GUARDS.get(Long.valueOf(handle));
    }

    private final Object vramLock = new Object();
    private final Object pflashLock = new Object();
    private final PFlashCfi01Device[] attachedPFlash = new PFlashCfi01Device[NativeCpuBridge.MAX_PFLASH_SLOTS];
    private final PFlashCfi01Device.PFlashMirrorListener[] attachedPFlashListeners = new PFlashCfi01Device.PFlashMirrorListener[NativeCpuBridge.MAX_PFLASH_SLOTS];
    private final HandleGuard handleGuard;
    private final int numHarts;

    private static final class HartScratch {

        final long[] regsBuf = new long[32];
        final long[] fregsBuf = new long[32];
        final long[] vregsBuf = new long[VectorUnit.VREG_LONGS];
        final long[] csrsBuf = new long[NativeCpuBridge.CSR_ARRAY_LEN];
        final long[] clintParams = new long[NativeCpuBridge.CLINT_PARAMS_LEN];
        final long[] outMeta = new long[NativeCpuBridge.OUT_META_LEN];
    }

    // Per-hart reusable scratch buffers so concurrent MTTCG hart threads have zero allocation and zero contention.
    private final HartScratch[] hartScratch;

    public NativeExecutionSession(long ramBase, long ramSize) {
        this(ramBase, ramSize, 1);
    }

    public NativeExecutionSession(long ramBase, long ramSize, int numHarts) {
        if (!NativeLoader.isAvailable()) {
            throw new IllegalStateException("Native RV64GC JNI library is not available");
        }
        if (ramSize < 0L) {
            throw new IllegalArgumentException("RAM size must be non-negative: " + ramSize);
        }
        int clampedHarts = Math.max(1, Math.min(NativeCpuBridge.MAX_HARTS, numHarts));
        long created = (clampedHarts == 1) ? NativeCpuBridge.create(ramBase, ramSize)
            : NativeCpuBridge.createMachine(ramBase, ramSize, clampedHarts);
        if (created == 0L) {
            throw new IllegalStateException(
                "Failed to allocate native RV64GC context (ramSize=" + ramSize + ", harts=" + clampedHarts + ")");
        }
        this.numHarts = clampedHarts;
        this.hartScratch = new HartScratch[clampedHarts];
        for (int h = 0; h < clampedHarts; h++) {
            this.hartScratch[h] = new HartScratch();
        }
        this.handleGuard = new HandleGuard(created);
        ACTIVE_GUARDS.put(Long.valueOf(created), this.handleGuard);
    }

    public int getNumHarts() {
        return numHarts;
    }

    private void validateHartId(int hartId) {
        if (hartId < 0 || hartId >= numHarts) {
            throw new IllegalArgumentException("hartId out of range [0.." + (numHarts - 1) + "]: " + hartId);
        }
    }

    HandleGuard getHandleGuard() {
        return handleGuard;
    }

    public long getHandle() {
        return handleGuard.handle;
    }

    public boolean isOpen() {
        return handleGuard.handle != 0L;
    }

    @Override
    public void close() {
        // Fast-path safety net: unconditionally assert RV_EXIT_FLAG_STOP on every hart BEFORE
        // waiting on writeLock() so any hart inside runHartSlice() exits within microseconds.
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            if (h != 0L) {
                for (int hart = 0; hart < numHarts; hart++) {
                    NativeCpuBridge.setHartAsyncFlags(h, hart, NativeCpuBridge.EXIT_FLAG_STOP);
                }
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
        handleGuard.lock.writeLock()
            .lock();
        try {
            synchronized (pflashLock) {
                for (int s = 0; s < NativeCpuBridge.MAX_PFLASH_SLOTS; s++) {
                    detachPFlashListenerLocked(s);
                }
            }
            synchronized (vramLock) {
                long h = handleGuard.handle;
                if (h != 0L) {
                    handleGuard.handle = 0L;
                    ACTIVE_GUARDS.remove(Long.valueOf(h));
                    NativeCpuBridge.destroy(h);
                }
            }
        } finally {
            handleGuard.lock.writeLock()
                .unlock();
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

    private long requireOpenHandleLocked() {
        long h = handleGuard.handle;
        if (h == 0L) {
            throw new IllegalStateException("NativeExecutionSession is closed");
        }
        return h;
    }

    public void reset(long entryPc) {
        resetHart(0, entryPc);
    }

    public void resetHart(int hartId, long entryPc) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            NativeCpuBridge.resetHart(requireOpenHandleLocked(), hartId, entryPc);
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void flushTlb() {
        flushHartTlb(0);
    }

    public void flushHartTlb(int hartId) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            NativeCpuBridge.flushHartTlb(requireOpenHandleLocked(), hartId);
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Flushes the native TCG-JIT translation cache and virtual-address jump cache without
     * resetting JIT telemetry counters (used by SBI {@code REMOTE_FENCE_I}).
     */
    public void flushJitCache() {
        flushHartJitCache(0);
    }

    public void flushHartJitCache(int hartId) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            NativeCpuBridge.flushHartJitCache(requireOpenHandleLocked(), hartId);
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void advancePcAfterEcall() {
        advanceHartPcAfterEcall(0);
    }

    public void advanceHartPcAfterEcall(int hartId) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            NativeCpuBridge.advanceHartPcAfterEcall(requireOpenHandleLocked(), hartId);
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void setMip(long mip) {
        setHartMip(0, mip);
    }

    public void setHartMip(int hartId, long mip) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            if (h != 0L) {
                NativeCpuBridge.setHartMip(h, hartId, mip);
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void updateHartMipBits(int hartId, long setBits, long clearBits) {
        if (hartId < 0 || hartId >= numHarts || (setBits == 0L && clearBits == 0L)) {
            return;
        }
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            if (h != 0L) {
                NativeCpuBridge.updateHartMipBits(h, hartId, setBits, clearBits);
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public long getHartMip(int hartId) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            return h != 0L ? NativeCpuBridge.getHartMip(h, hartId) : 0L;
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void setHartState(int hartId, int state) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            if (h != 0L) {
                NativeCpuBridge.setHartState(h, hartId, state);
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public int getHartState(int hartId) {
        if (hartId < 0 || hartId >= numHarts) {
            return NativeCpuBridge.HART_STATE_STOPPED;
        }
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            return h != 0L ? NativeCpuBridge.getHartState(h, hartId) : NativeCpuBridge.HART_STATE_STOPPED;
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void setHartAsyncFlags(int hartId, int flags) {
        if (hartId < 0 || hartId >= numHarts || flags == 0) {
            return;
        }
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            if (h != 0L) {
                NativeCpuBridge.setHartAsyncFlags(h, hartId, flags);
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void clearHartAsyncFlags(int hartId, int flags) {
        if (hartId < 0 || hartId >= numHarts || flags == 0) {
            return;
        }
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            if (h != 0L) {
                NativeCpuBridge.clearHartAsyncFlags(h, hartId, flags);
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public int getHartAsyncFlags(int hartId) {
        if (hartId < 0 || hartId >= numHarts) {
            return 0;
        }
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            return h != 0L ? NativeCpuBridge.getHartAsyncFlags(h, hartId) : 0;
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public boolean pollHartAsyncSelf(int hartId) {
        if (hartId < 0 || hartId >= numHarts) {
            return false;
        }
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            return h != 0L && NativeCpuBridge.pollHartAsyncSelf(h, hartId);
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public boolean hasHartPendingWakeupIrq(int hartId) {
        if (hartId < 0 || hartId >= numHarts) {
            return false;
        }
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            return h != 0L && NativeCpuBridge.hasHartPendingWakeupIrq(h, hartId);
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public long enqueueHartRfence(int hartId, int mask, long va, long size) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            return h != 0L ? NativeCpuBridge.enqueueHartRfence(h, hartId, mask, va, size) : 0L;
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public long getHartRfenceAckSeq(int hartId) {
        validateHartId(hartId);
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            return h != 0L ? NativeCpuBridge.getHartRfenceAckSeq(h, hartId) : 0L;
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void syncMachineClintAnchor(long anchorMtime, boolean liveWallclock) {
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            if (h != 0L) {
                NativeCpuBridge.syncMachineClintAnchor(h, anchorMtime, liveWallclock);
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public long getMachineLiveMtime() {
        handleGuard.lock.readLock()
            .lock();
        try {
            long h = handleGuard.handle;
            return h != 0L ? NativeCpuBridge.getMachineLiveMtime(h) : -1L;
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public void setJitEnabled(boolean enabled) {
        handleGuard.lock.readLock()
            .lock();
        try {
            NativeCpuBridge.setJitEnabled(requireOpenHandleLocked(), enabled);
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public boolean isJitActive() {
        handleGuard.lock.readLock()
            .lock();
        try {
            return NativeCpuBridge.isJitActive(requireOpenHandleLocked());
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public int getJitCompiledBlocks() {
        handleGuard.lock.readLock()
            .lock();
        try {
            return NativeCpuBridge.getJitCompiledBlocks(requireOpenHandleLocked());
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public long getJitFlushCount() {
        handleGuard.lock.readLock()
            .lock();
        try {
            return NativeCpuBridge.getJitFlushCount(requireOpenHandleLocked());
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public long getJitExecSteps() {
        handleGuard.lock.readLock()
            .lock();
        try {
            return NativeCpuBridge.getJitExecSteps(requireOpenHandleLocked());
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public long getJitFallbackSteps() {
        handleGuard.lock.readLock()
            .lock();
        try {
            return NativeCpuBridge.getJitFallbackSteps(requireOpenHandleLocked());
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    public long getJitVmExitSteps() {
        handleGuard.lock.readLock()
            .lock();
        try {
            return NativeCpuBridge.getJitVmExitSteps(requireOpenHandleLocked());
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Configures (or disables when {@code base == 0 || width <= 0 || height <= 0}) the native
     * linear 32bpp VRAM aperture for zero-VM-exit framebuffer reads and writes.
     */
    public void configureVram(long base, int width, int height) {
        configureVram(base, width, height, 0, true);
    }

    /**
     * Configures the native linear 32bpp VRAM aperture with an optional larger backing size
     * {@code apertureBytes} (up to 16 MiB) for PCI display offscreen VRAM surfaces beyond the active
     * {@code width x height} scanout.
     */
    public void configureVram(long base, int width, int height, int apertureBytes, boolean clearMemory) {
        handleGuard.lock.readLock()
            .lock();
        try {
            synchronized (vramLock) {
                long h = handleGuard.handle;
                if (h != 0L) {
                    NativeCpuBridge.nativeConfigureVram(h, base, width, height, apertureBytes, clearMemory);
                }
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Configures an optional second physical VRAM aperture alias (e.g., DTB {@code 0x5000_0000}
     * alongside Bochs PCI BAR0 {@code 0x4000_0000}) sharing the same native pixel buffer, or passes
     * {@code 0L} to disable the alias.
     */
    public void configureVramAlias(long aliasBase) {
        handleGuard.lock.readLock()
            .lock();
        try {
            synchronized (vramLock) {
                long h = handleGuard.handle;
                if (h != 0L) {
                    NativeCpuBridge.nativeConfigureVramAlias(h, aliasBase);
                }
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Reads and pixel-swizzles a 2D scatter-gather rectangle directly out of native guest RAM in
     * ONE JNI crossing under ONE shared {@code handleGuard} read lock.
     *
     * @return {@code true} if the native fast path serviced the read, {@code false} if caller should
     *         fall back to Java-side {@link RamMemory#readBytes}
     */
    public static boolean readScatterGatherRect(RamMemory ram, long[] segAddrs, int[] segLens, int segCount,
        long srcOffsetBytes, int rowStrideBytes, int widthPx, int heightPx, int format, int[] dstPixels, int dstOffset,
        int dstStride) {
        if (ram == null || !ram.isNativeBacked() || srcOffsetBytes < 0L || srcOffsetBytes > (long) Integer.MAX_VALUE) {
            return false;
        }
        long h = ram.getNativeHandle();
        HandleGuard guard = lookupGuard(h);
        if (guard == null) {
            return false;
        }
        guard.lock.readLock()
            .lock();
        try {
            long live = guard.handle;
            if (live == 0L || live != h) {
                return false;
            }
            return NativeCpuBridge.nativeReadScatterGatherRect(
                live,
                segAddrs,
                segLens,
                segCount,
                (int) srcOffsetBytes,
                rowStrideBytes,
                widthPx,
                heightPx,
                format,
                dstPixels,
                dstOffset,
                dstStride);
        } finally {
            guard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Copies Java pixel data into the active native VRAM aperture (or clears native VRAM to zero
     * when {@code srcPixels == null}), updating dirty bits and write flag cleanly.
     */
    public void writeVramPixels(int[] srcPixels, boolean markDirty, boolean hasWrites) {
        handleGuard.lock.readLock()
            .lock();
        try {
            synchronized (vramLock) {
                long h = handleGuard.handle;
                if (h != 0L) {
                    NativeCpuBridge.nativeWriteVramPixels(h, srcPixels, markDirty, hasWrites);
                }
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Reads up to {@code count} 32-bit words from the native VRAM aperture starting at
     * {@code wordOffset} (including offscreen PCI VRAM beyond the active scanout).
     */
    public int readVramWords(int wordOffset, int[] dst, int count) {
        handleGuard.lock.readLock()
            .lock();
        try {
            synchronized (vramLock) {
                long h = handleGuard.handle;
                if (h == 0L) {
                    return 0;
                }
                return NativeCpuBridge.nativeReadVramWords(h, wordOffset, dst, count);
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Atomically drains dirty {@code 32x32} tiles from native VRAM into {@code dstPixels} and
     * records their bitset words into {@code outDirtyBits} in one bulk JNI call.
     *
     * @return {@code true} if guest pixel writes have occurred in native VRAM
     */
    public boolean drainVramDirtyTiles(int[] dstPixels, long[] outDirtyBits) {
        handleGuard.lock.readLock()
            .lock();
        try {
            synchronized (vramLock) {
                long h = handleGuard.handle;
                if (h == 0L) {
                    return false;
                }
                return NativeCpuBridge.nativeDrainVramDirtyTiles(h, dstPixels, outDirtyBits);
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    /**
     * Attaches a {@link PFlashCfi01Device} to native read-array mirror slot {@code slot}
     * ({@code 0} = PFlash0 firmware ROM, {@code 1} = PFlash1 NVRAM), populating sparse 64 KiB
     * chunks and registering a {@link PFlashCfi01Device.PFlashMirrorListener} to keep the native
     * SoftMMU and TCG-JIT coherent across CFI mode switches, erases, and writes.
     */
    public void attachPFlash(final int slot, PFlashCfi01Device device) {
        validatePFlashSlot(slot);
        if (device == null) {
            detachPFlash(slot);
            return;
        }
        if (!NativeLoader.isAvailable()) {
            return;
        }
        // Strict lock order: device monitor -> handleGuard.lock -> pflashLock (prevents AB-BA deadlock).
        synchronized (device) {
            int sizeBytes = device.getSizeBytes();
            int numChunks = sizeBytes >>> 16;
            byte[] defaultFills = new byte[numChunks];
            for (int c = 0; c < numChunks; c++) {
                int firstPage = c * PFlashCfi01Device.PAGES_PER_64K;
                boolean uniform = device.isPageUniform(firstPage);
                byte fill = uniform ? device.readRawByte(firstPage << PFlashCfi01Device.PAGE_SHIFT) : (byte) 0xFF;
                if (uniform) {
                    for (int k = 1; k < PFlashCfi01Device.PAGES_PER_64K; k++) {
                        int p = firstPage + k;
                        if (!device.isPageUniform(p) || device.readRawByte(p << PFlashCfi01Device.PAGE_SHIFT) != fill) {
                            uniform = false;
                            break;
                        }
                    }
                }
                defaultFills[c] = uniform ? fill : (byte) 0xFF;
            }
            boolean initialArrayMode = device.isArrayMode();

            handleGuard.lock.readLock()
                .lock();
            try {
                synchronized (pflashLock) {
                    final long h = handleGuard.handle;
                    if (h == 0L) {
                        return;
                    }
                    detachPFlashListenerLocked(slot);
                    NativeCpuBridge.configurePFlash(h, slot, device.getBaseAddress(), sizeBytes, defaultFills);
                    device.visit64kChunks(new PFlashCfi01Device.Page64kVisitor() {

                        @Override
                        public void visitChunk64k(int chunkIndex, int offset, boolean uniform, byte fillByte,
                            byte[] data) {
                            if (!uniform && data != null) {
                                NativeCpuBridge.patchPFlash(h, slot, offset, data, 0, data.length);
                            }
                        }
                    });
                    if (!initialArrayMode) {
                        NativeCpuBridge.setPFlashArrayMode(h, slot, false);
                    }
                    PFlashCfi01Device.PFlashMirrorListener listener = createPFlashMirrorListener(slot);
                    attachedPFlash[slot] = device;
                    attachedPFlashListeners[slot] = listener;
                    device.setMirrorListener(listener);
                }
            } finally {
                handleGuard.lock.readLock()
                    .unlock();
            }
        }
    }

    /**
     * Detaches any {@link PFlashCfi01Device} from native mirror slot {@code slot}, clears its
     * mirror listener, and releases the native slot backing chunks.
     */
    public void detachPFlash(int slot) {
        validatePFlashSlot(slot);
        handleGuard.lock.readLock()
            .lock();
        try {
            synchronized (pflashLock) {
                detachPFlashListenerLocked(slot);
                long h = handleGuard.handle;
                if (h != 0L) {
                    NativeCpuBridge.configurePFlash(h, slot, 0L, 0L, null);
                }
            }
        } finally {
            handleGuard.lock.readLock()
                .unlock();
        }
    }

    private static void validatePFlashSlot(int slot) {
        if (slot < 0 || slot >= NativeCpuBridge.MAX_PFLASH_SLOTS) {
            throw new IllegalArgumentException(
                "PFlash slot out of range [0.." + (NativeCpuBridge.MAX_PFLASH_SLOTS - 1) + "]: " + slot);
        }
    }

    private void detachPFlashListenerLocked(int slot) {
        PFlashCfi01Device prev = attachedPFlash[slot];
        PFlashCfi01Device.PFlashMirrorListener prevListener = attachedPFlashListeners[slot];
        attachedPFlash[slot] = null;
        attachedPFlashListeners[slot] = null;
        if (prev != null && prev.getMirrorListener() == prevListener) {
            prev.setMirrorListener(null);
        }
    }

    private PFlashCfi01Device.PFlashMirrorListener createPFlashMirrorListener(final int slot) {
        return new PFlashCfi01Device.PFlashMirrorListener() {

            @Override
            public void onArrayModeChanged(boolean arrayMode) {
                handleGuard.lock.readLock()
                    .lock();
                try {
                    synchronized (pflashLock) {
                        long h = handleGuard.handle;
                        if (h != 0L && attachedPFlashListeners[slot] == this) {
                            NativeCpuBridge.setPFlashArrayMode(h, slot, arrayMode);
                        }
                    }
                } finally {
                    handleGuard.lock.readLock()
                        .unlock();
                }
            }

            @Override
            public void onBytesModified(int offset, byte[] data) {
                if (data == null || data.length == 0) {
                    return;
                }
                handleGuard.lock.readLock()
                    .lock();
                try {
                    synchronized (pflashLock) {
                        long h = handleGuard.handle;
                        if (h != 0L && attachedPFlashListeners[slot] == this) {
                            NativeCpuBridge.patchPFlash(h, slot, offset, data, 0, data.length);
                        }
                    }
                } finally {
                    handleGuard.lock.readLock()
                        .unlock();
                }
            }

            @Override
            public void onRangeFilled(int offset, int len, byte fillByte) {
                if (len <= 0) {
                    return;
                }
                handleGuard.lock.readLock()
                    .lock();
                try {
                    synchronized (pflashLock) {
                        long h = handleGuard.handle;
                        if (h != 0L && attachedPFlashListeners[slot] == this) {
                            NativeCpuBridge.fillPFlash(h, slot, offset, len, fillByte);
                        }
                    }
                } finally {
                    handleGuard.lock.readLock()
                        .unlock();
                }
            }
        };
    }

    private static void packCpuState(RiscVCpu cpu, HartScratch sc) {
        long[] regsBuf = sc.regsBuf;
        long[] fregsBuf = sc.fregsBuf;
        long[] vregsBuf = sc.vregsBuf;
        long[] csrsBuf = sc.csrsBuf;

        regsBuf[0] = 0L;
        for (int i = 1; i < 32; i++) {
            regsBuf[i] = cpu.getReg(i);
        }

        FpUnit fp = cpu.getFpUnit();
        for (int i = 0; i < 32; i++) {
            fregsBuf[i] = fp.getRawReg(i);
        }

        VectorUnit vec = cpu.getVectorUnit();
        for (int i = 0; i < VectorUnit.VREG_LONGS; i++) {
            vregsBuf[i] = vec.getRawLong(i);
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
        csrsBuf[NativeCpuBridge.CSR_IDX_VSTART] = csrs.getVstart();
        csrsBuf[NativeCpuBridge.CSR_IDX_VCSR] = csrs.getVcsr() & 0x7L;
        csrsBuf[NativeCpuBridge.CSR_IDX_VL] = csrs.getVl();
        csrsBuf[NativeCpuBridge.CSR_IDX_VTYPE] = csrs.getVtype();
    }

    /**
     * Copies integer registers, floating-point registers, PC, privilege state, and CSRs from
     * the Java {@link RiscVCpu} into the native execution context and flushes both the native
     * TLB and the TCG-JIT code cache (use at boot, reset, ExitBootServices, or RAM reloads).
     */
    public void pushCpuStateToNative(RiscVCpu cpu) {
        pushHartStateToNative(0, cpu);
    }

    public void pushHartStateToNative(int hartId, RiscVCpu cpu) {
        validateHartId(hartId);
        if (cpu == null) {
            throw new IllegalArgumentException("cpu must not be null");
        }
        HartScratch sc = hartScratch[hartId];
        synchronized (sc) {
            handleGuard.lock.readLock()
                .lock();
            try {
                long h = requireOpenHandleLocked();
                packCpuState(cpu, sc);
                NativeCpuBridge.syncHartStateToNative(h, hartId, sc.regsBuf, sc.fregsBuf, sc.csrsBuf);
                NativeCpuBridge.syncHartVectorRegsToNative(h, hartId, sc.vregsBuf);
            } finally {
                handleGuard.lock.readLock()
                    .unlock();
            }
        }
    }

    /**
     * Lightweight sync copying integer registers, floating-point registers, PC, privilege state,
     * reservation state, and CSRs into the native execution context WITHOUT flushing the TCG-JIT
     * code cache (only flushes the native TLB if {@code satp} changed).
     */
    public void pushCpuRegsToNative(RiscVCpu cpu) {
        pushHartCpuRegsToNative(0, cpu);
    }

    public void pushHartCpuRegsToNative(int hartId, RiscVCpu cpu) {
        validateHartId(hartId);
        if (cpu == null) {
            throw new IllegalArgumentException("cpu must not be null");
        }
        HartScratch sc = hartScratch[hartId];
        synchronized (sc) {
            handleGuard.lock.readLock()
                .lock();
            try {
                long h = requireOpenHandleLocked();
                packCpuState(cpu, sc);
                NativeCpuBridge.syncHartCpuRegsToNative(h, hartId, sc.regsBuf, sc.fregsBuf, sc.csrsBuf);
                NativeCpuBridge.syncHartVectorRegsToNative(h, hartId, sc.vregsBuf);
            } finally {
                handleGuard.lock.readLock()
                    .unlock();
            }
        }
    }

    /**
     * Copies integer registers, floating-point registers, PC, privilege state, and CSRs from
     * the native execution context back into the Java {@link RiscVCpu}.
     */
    public void pullCpuStateFromNative(RiscVCpu cpu) {
        pullHartStateFromNative(0, cpu);
    }

    public void pullHartStateFromNative(int hartId, RiscVCpu cpu) {
        validateHartId(hartId);
        if (cpu == null) {
            throw new IllegalArgumentException("cpu must not be null");
        }
        HartScratch sc = hartScratch[hartId];
        synchronized (sc) {
            handleGuard.lock.readLock()
                .lock();
            try {
                long h = requireOpenHandleLocked();
                NativeCpuBridge.syncHartStateFromNative(h, hartId, sc.regsBuf, sc.fregsBuf, sc.csrsBuf);
                NativeCpuBridge.syncHartVectorRegsFromNative(h, hartId, sc.vregsBuf);
            } finally {
                handleGuard.lock.readLock()
                    .unlock();
            }

            long[] regsBuf = sc.regsBuf;
            long[] fregsBuf = sc.fregsBuf;
            long[] vregsBuf = sc.vregsBuf;
            long[] csrsBuf = sc.csrsBuf;

            for (int i = 1; i < 32; i++) {
                cpu.setReg(i, regsBuf[i]);
            }

            FpUnit fp = cpu.getFpUnit();
            for (int i = 0; i < 32; i++) {
                fp.setRawReg(i, fregsBuf[i]);
            }

            VectorUnit vec = cpu.getVectorUnit();
            for (int i = 0; i < VectorUnit.VREG_LONGS; i++) {
                vec.setRawLong(i, vregsBuf[i]);
            }

            cpu.setPc(csrsBuf[NativeCpuBridge.CSR_IDX_PC]);

            int priv = (int) csrsBuf[NativeCpuBridge.CSR_IDX_PRIVILEGE];
            if (priv == RiscVCpu.PRIV_U || priv == RiscVCpu.PRIV_S || priv == RiscVCpu.PRIV_M) {
                cpu.setPrivilege(priv);
            }

            cpu.setHostSbiEnabledRaw(csrsBuf[NativeCpuBridge.CSR_IDX_HOST_SBI_ENABLED] != 0L);
            cpu.setReservation(
                csrsBuf[NativeCpuBridge.CSR_IDX_RES_VALID] != 0L,
                csrsBuf[NativeCpuBridge.CSR_IDX_RES_ADDR]);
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
            csrs.setVstartRaw(csrsBuf[NativeCpuBridge.CSR_IDX_VSTART]);
            csrs.setVcsrRaw((int) (csrsBuf[NativeCpuBridge.CSR_IDX_VCSR] & 0x7L));
            csrs.setVl(csrsBuf[NativeCpuBridge.CSR_IDX_VL]);
            csrs.setVtype(csrsBuf[NativeCpuBridge.CSR_IDX_VTYPE]);

            cpu.flushTlb();
        }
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
        return runHartBatch(0, cpu, bus, clint, plic, syscon, maxSteps, ticksPer256Insns, deadlineNanos, yieldCheck, true);
    }

    /**
     * Executes up to {@code maxSteps} instructions natively on {@code hartId}, servicing any MMIO
     * reads/writes against {@code bus}, synchronizing CLINT and PLIC interrupt pending bits
     * atomically, and pulling CPU registers back into {@code cpu} only when needed (always on
     * ECALL/SBI/trap, or on budget/WFI when {@code pullOnBudgetExit} is {@code true}).
     */
    public SliceResult runHartBatch(int hartId, RiscVCpu cpu, MemoryBus bus, ClintDevice clint, PlicDevice plic,
        SysconDevice syscon, int maxSteps, long ticksPer256Insns, long deadlineNanos, YieldCheck yieldCheck,
        boolean pullOnBudgetExit) {
        validateHartId(hartId);
        if (!isOpen()) {
            throw new IllegalStateException("NativeExecutionSession is closed");
        }
        if (cpu == null) {
            throw new IllegalArgumentException("cpu must not be null");
        }
        if (bus == null) {
            throw new IllegalArgumentException("bus must not be null");
        }
        if (maxSteps <= 0) {
            return new SliceResult(NativeCpuBridge.EXIT_BUDGET, 0, 0L, 0L);
        }

        final HartScratch sc = hartScratch[hartId];
        final long[] clintParams = sc.clintParams;
        final long[] outMeta = sc.outMeta;
        final CsrFile csrs = cpu.getCsrs();
        final boolean atomicMipMode = (numHarts > 1) || !pullOnBudgetExit;

        if (atomicMipMode) {
            // Preserve native atomic SSIP/IPI bits; only reconcile PLIC MEIP/SEIP bits before entry.
            if (plic != null) {
                long plicPending = plic.getPendingMipBitsForHart(hartId);
                long plicClear = (CsrFile.MIP_MEIP | CsrFile.MIP_SEIP) & ~plicPending;
                updateHartMipBits(hartId, plicPending, plicClear);
            }
        } else {
            if (clint != null) {
                clint.tickHart(hartId, 0L, csrs);
            }
            if (plic != null) {
                plic.updateHartCsrs(hartId, csrs);
            }
            setHartMip(hartId, csrs.getMip());
        }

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
                clintParams[NativeCpuBridge.CLINT_IDX_MTIMECMP] = clint.getMtimecmp(hartId);
                clintParams[NativeCpuBridge.CLINT_IDX_STIMECMP] = clint.getStimecmp(hartId);
                clintParams[NativeCpuBridge.CLINT_IDX_SBI_TIMER_ARMED] = clint.isSbiTimerArmed(hartId) ? 1L : 0L;
                clintParams[NativeCpuBridge.CLINT_IDX_MSIP] = clint.getMsip(hartId) & 1L;
                clintParams[NativeCpuBridge.CLINT_IDX_TICKS_PER_256_INSNS] = (ticksPer256Insns
                    == NativeCpuBridge.CLINT_TICKS_WALLCLOCK) ? NativeCpuBridge.CLINT_TICKS_WALLCLOCK
                        : Math.max(0L, ticksPer256Insns);
                activeClintParams = clintParams;
            }

            int exitCode;
            handleGuard.lock.readLock()
                .lock();
            try {
                long h = handleGuard.handle;
                if (h == 0L) {
                    finalExitCode = NativeCpuBridge.EXIT_BUDGET;
                    break;
                }
                exitCode = NativeCpuBridge.runHartSlice(h, hartId, remaining, activeClintParams, outMeta);
            } finally {
                handleGuard.lock.readLock()
                    .unlock();
            }
            int sliceSteps = (int) outMeta[NativeCpuBridge.OUT_IDX_STEPS_EXECUTED];
            if (sliceSteps < 0) {
                sliceSteps = 0;
            }
            totalSteps += sliceSteps;
            remaining -= sliceSteps;

            if (exitCode == NativeCpuBridge.EXIT_MMIO_READ || exitCode == NativeCpuBridge.EXIT_MMIO_WRITE) {
                if (atomicMipMode) {
                    if (clint != null) {
                        clint.syncMtimeFloor(outMeta[NativeCpuBridge.OUT_IDX_NEW_MTIME]);
                    }
                } else {
                    csrs.setMip(outMeta[NativeCpuBridge.OUT_IDX_MIP]);
                    if (clint != null) {
                        syncClintMtime(hartId, clint, outMeta[NativeCpuBridge.OUT_IDX_NEW_MTIME], csrs);
                    }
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

                boolean unhandledFault;
                if (atomicMipMode) {
                    if (plic != null) {
                        long plicPending = plic.getPendingMipBitsForHart(hartId);
                        long plicClear = (CsrFile.MIP_MEIP | CsrFile.MIP_SEIP) & ~plicPending;
                        updateHartMipBits(hartId, plicPending, plicClear);
                    }
                    handleGuard.lock.readLock()
                        .lock();
                    try {
                        long h = handleGuard.handle;
                        if (h == 0L) {
                            finalExitCode = NativeCpuBridge.EXIT_BUDGET;
                            break;
                        }
                        unhandledFault = NativeCpuBridge
                            .completeHartMmio(h, hartId, readValue, fault, faultCause, faultTval);
                    } finally {
                        handleGuard.lock.readLock()
                            .unlock();
                    }
                } else {
                    if (clint != null) {
                        clint.tickHart(hartId, 0L, csrs);
                    }
                    if (plic != null) {
                        plic.updateHartCsrs(hartId, csrs);
                    }
                    handleGuard.lock.readLock()
                        .lock();
                    try {
                        long h = handleGuard.handle;
                        if (h == 0L) {
                            finalExitCode = NativeCpuBridge.EXIT_BUDGET;
                            break;
                        }
                        unhandledFault = NativeCpuBridge.completeHartMmioWithMip(
                            h,
                            hartId,
                            csrs.getMip(),
                            readValue,
                            fault,
                            faultCause,
                            faultTval);
                    } finally {
                        handleGuard.lock.readLock()
                            .unlock();
                    }
                }

                totalSteps++;
                remaining--;
                mmioExitCount++;

                if (unhandledFault) {
                    finalExitCode = NativeCpuBridge.EXIT_UNHANDLED_TRAP;
                    finalTrapCause = faultCause;
                    finalTrapTval = faultTval;
                    break;
                }

                if (syscon != null && syscon.getRequestedAction() != SysconDevice.ACTION_NONE) {
                    finalExitCode = NativeCpuBridge.EXIT_BUDGET;
                    break;
                }

                if ((getHartAsyncFlags(hartId)
                    & (NativeCpuBridge.EXIT_FLAG_PAUSE | NativeCpuBridge.EXIT_FLAG_STOP)) != 0) {
                    finalExitCode = NativeCpuBridge.EXIT_BUDGET;
                    break;
                }

                // Check wall-clock deadline and cooperative yield periodically on MMIO bursts
                // (every 16 MMIO ops, or on every VirtIO-MMIO/VirtIO-PCI BAR/GfxAccel/SCSI/Tablet access) so heavy disk/gfx
                // I/O cannot overrun maxSliceMillis or stall server autosave/pause.
                if ((mmioExitCount & 15) == 0 || (mmioAddr >= 0x1000_1000L && mmioAddr < 0x1002_0000L)
                    || (mmioAddr >= 0x4000_0000L && mmioAddr < 0x5000_0000L)) {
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

        boolean mustPull = pullOnBudgetExit || finalExitCode == NativeCpuBridge.EXIT_ECALL
            || finalExitCode == NativeCpuBridge.EXIT_SBI_ECALL
            || finalExitCode == NativeCpuBridge.EXIT_UNHANDLED_TRAP;

        if (mustPull && isOpen()) {
            pullHartStateFromNative(hartId, cpu);
        }

        if (finalExitCode == NativeCpuBridge.EXIT_UNHANDLED_TRAP) {
            cpu.setLastUnhandledTrap(
                new TrapException(finalTrapCause, finalTrapTval, TrapException.causeName(finalTrapCause)));
        } else if (mustPull) {
            cpu.setLastUnhandledTrap(null);
        }

        if (needPostSyncClint && clint != null) {
            if (atomicMipMode) {
                clint.syncMtimeFloor(postSyncMtime);
            } else {
                syncClintMtime(hartId, clint, postSyncMtime, csrs);
            }
        }
        if (!atomicMipMode) {
            if (plic != null) {
                plic.updateHartCsrs(hartId, csrs);
            }
            setHartMip(hartId, csrs.getMip());
        } else if (plic != null) {
            long plicPending = plic.getPendingMipBitsForHart(hartId);
            long plicClear = (CsrFile.MIP_MEIP | CsrFile.MIP_SEIP) & ~plicPending;
            updateHartMipBits(hartId, plicPending, plicClear);
        }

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

    private static void syncClintMtime(int hartId, ClintDevice clint, long newMtime, CsrFile csrs) {
        long delta = newMtime - clint.getMtime();
        if (delta >= 0L) {
            clint.tickHart(hartId, delta, csrs);
        } else {
            clint.write64(ClintDevice.MTIME_OFFSET, newMtime);
            clint.tickHart(hartId, 0L, csrs);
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
}
