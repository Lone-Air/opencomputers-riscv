package com.ocriscv.cpu;

/**
 * Low-level JNI bridge to the native C11 RV64GC CPU, Sv39 MMU/TLB, and sparse 64 KiB paged RAM engine.
 *
 * <p>
 * Every native method symbol maps to {@code Java_com_ocriscv_cpu_NativeCpuBridge_<name>} in the
 * compiled native library loaded by {@link NativeLoader}.
 */
public final class NativeCpuBridge {

    // Execution exit codes returned by runSlice() and stored in outMeta[OUT_EXIT_CODE].
    public static final int EXIT_BUDGET = 0;
    public static final int EXIT_ECALL = 1;
    public static final int EXIT_SBI_ECALL = 2;
    public static final int EXIT_WFI = 3;
    public static final int EXIT_UNHANDLED_TRAP = 4;
    public static final int EXIT_MMIO_READ = 5;
    public static final int EXIT_MMIO_WRITE = 6;

    // Fixed length and element indices for the csrs[33] state synchronization array.
    public static final int CSR_ARRAY_LEN = 33;
    public static final int CSR_IDX_PC = 0;
    public static final int CSR_IDX_PRIVILEGE = 1;
    public static final int CSR_IDX_HOST_SBI_ENABLED = 2;
    public static final int CSR_IDX_RES_VALID = 3;
    public static final int CSR_IDX_RES_ADDR = 4;
    public static final int CSR_IDX_PENDING_ECALL_LEN = 5;
    public static final int CSR_IDX_MSTATUS = 6;
    public static final int CSR_IDX_MISA = 7;
    public static final int CSR_IDX_MEDELEG = 8;
    public static final int CSR_IDX_MIDELEG = 9;
    public static final int CSR_IDX_MIE = 10;
    public static final int CSR_IDX_MTVEC = 11;
    public static final int CSR_IDX_MCOUNTEREN = 12;
    public static final int CSR_IDX_MSCRATCH = 13;
    public static final int CSR_IDX_MEPC = 14;
    public static final int CSR_IDX_MCAUSE = 15;
    public static final int CSR_IDX_MTVAL = 16;
    public static final int CSR_IDX_MIP = 17;
    public static final int CSR_IDX_MCYCLE = 18;
    public static final int CSR_IDX_MINSTRET = 19;
    public static final int CSR_IDX_STVEC = 20;
    public static final int CSR_IDX_SCOUNTEREN = 21;
    public static final int CSR_IDX_SSCRATCH = 22;
    public static final int CSR_IDX_SEPC = 23;
    public static final int CSR_IDX_SCAUSE = 24;
    public static final int CSR_IDX_STVAL = 25;
    public static final int CSR_IDX_SATP = 26;
    public static final int CSR_IDX_FCSR = 27;
    public static final int CSR_IDX_TIME_VALUE = 28;
    public static final int CSR_IDX_VSTART = 29;
    public static final int CSR_IDX_VCSR = 30;
    public static final int CSR_IDX_VL = 31;
    public static final int CSR_IDX_VTYPE = 32;

    // Fixed length and element indices for clintParams[6] passed to runSlice().
    public static final int CLINT_PARAMS_LEN = 6;
    public static final int CLINT_IDX_MTIME = 0;
    public static final int CLINT_IDX_MTIMECMP = 1;
    public static final int CLINT_IDX_STIMECMP = 2;
    public static final int CLINT_IDX_SBI_TIMER_ARMED = 3;
    public static final int CLINT_IDX_MSIP = 4;
    public static final int CLINT_IDX_TICKS_PER_256_INSNS = 5;

    // Fixed length and element indices for outMeta[8] populated by runSlice().
    public static final int OUT_META_LEN = 8;
    public static final int OUT_IDX_EXIT_CODE = 0;
    public static final int OUT_IDX_STEPS_EXECUTED = 1;
    public static final int OUT_IDX_TRAP_CAUSE = 2;
    public static final int OUT_IDX_TRAP_TVAL = 3;
    public static final int OUT_IDX_MMIO_PHYS_ADDR = 4;
    public static final int OUT_IDX_MMIO_WIDTH = 5;
    public static final int OUT_IDX_MMIO_WRITE_VAL = 6;
    public static final int OUT_IDX_NEW_MTIME = 7;

    // Maximum number of sparse 64 KiB PFlash read-array mirror slots (PFlash0 = 0, PFlash1 = 1).
    public static final int MAX_PFLASH_SLOTS = 2;

    private NativeCpuBridge() {}

    // Lifecycle & memory management
    public static native long create(long ramBase, long ramSize);

    public static native void destroy(long handle);

    public static native void reset(long handle, long entryPc);

    public static native void clearRam(long handle);

    public static native void resizeRam(long handle, long newSize);

    public static native int getAllocatedPageCount(long handle);

    public static native void flushTlb(long handle);

    public static native void flushJitCache(long handle);

    // Direct physical RAM access
    public static native int readRamByte(long handle, long physAddr);

    public static native int readRam16(long handle, long physAddr);

    public static native int readRam32(long handle, long physAddr);

    public static native long readRam64(long handle, long physAddr);

    public static native void writeRam8(long handle, long physAddr, int val);

    public static native void writeRam16(long handle, long physAddr, int val);

    public static native void writeRam32(long handle, long physAddr, int val);

    public static native void writeRam64(long handle, long physAddr, long val);

    public static native boolean readRamBytes(long handle, long physAddr, byte[] dst, int dstOff, int len);

    public static native boolean writeRamBytes(long handle, long physAddr, byte[] src, int srcOff, int len);

    public static native boolean zeroRamBytes(long handle, long physAddr, int len);

    // CPU register / CSR state synchronization
    public static native void syncStateToNative(long handle, long[] regs, long[] fregs, long[] csrs);

    public static native void syncCpuRegsToNative(long handle, long[] regs, long[] fregs, long[] csrs);

    public static native void syncStateFromNative(long handle, long[] regs, long[] fregs, long[] csrs);

    public static native void syncVectorRegsToNative(long handle, long[] vregs);

    public static native void syncVectorRegsFromNative(long handle, long[] vregs);

    // Sparse RAM snapshot export / import
    public static native byte[] exportRamSparse(long handle);

    public static native void importRamSparse(long handle, byte[] blob);

    // Batch execution & MMIO / interrupt handoff
    public static native int runSlice(long handle, int maxSteps, long[] clintParams, long[] outMeta);

    public static native void completeMmio(long handle, long readValue, boolean fault, long faultCause, long faultTval);

    public static native void advancePcAfterEcall(long handle);

    public static native void setMip(long handle, long mip);

    // Dynamic binary translation (JIT) control & telemetry
    public static native void setJitEnabled(long handle, boolean enabled);

    public static native boolean isJitActive(long handle);

    public static native int getJitCompiledBlocks(long handle);

    public static native long getJitFlushCount(long handle);

    public static native long getJitExecSteps(long handle);

    public static native long getJitFallbackSteps(long handle);

    public static native long getJitVmExitSteps(long handle);

    // Native linear 32bpp VRAM aperture (zero JNI VM-exit framebuffer fast path)
    public static native void nativeConfigureVram(long handle, long base, int width, int height, int apertureBytes,
        boolean clearMemory);

    public static native void nativeWriteVramPixels(long handle, int[] srcPixels, boolean markDirty, boolean hasWrites);

    public static native int nativeReadVramWords(long handle, int wordOffset, int[] dst, int count);

    public static native boolean nativeDrainVramDirtyTiles(long handle, int[] dstPixels, long[] outDirtyBits);

    // Native sparse 64 KiB PFlash0/PFlash1 read-array mirror (zero VM-exit read & XIP)
    public static native void nativeConfigurePFlash(long handle, int slot, long base, long size,
        byte[] defaultFillPer64k);

    public static native void nativeSetPFlashArrayMode(long handle, int slot, boolean arrayMode);

    public static native void nativePatchPFlash(long handle, int slot, int offset, byte[] data, int dataOff, int len);

    public static native void nativeFillPFlash(long handle, int slot, int offset, int len, byte fillByte);

    public static void configurePFlash(long handle, int slot, long base, long size, byte[] defaultFillPer64k) {
        if (handle == 0L || !NativeLoader.isAvailable()) {
            return;
        }
        nativeConfigurePFlash(handle, slot, base, size, defaultFillPer64k);
    }

    public static void setPFlashArrayMode(long handle, int slot, boolean arrayMode) {
        if (handle == 0L || !NativeLoader.isAvailable()) {
            return;
        }
        nativeSetPFlashArrayMode(handle, slot, arrayMode);
    }

    public static void patchPFlash(long handle, int slot, int offset, byte[] data, int dataOff, int len) {
        if (handle == 0L || !NativeLoader.isAvailable()) {
            return;
        }
        nativePatchPFlash(handle, slot, offset, data, dataOff, len);
    }

    public static void fillPFlash(long handle, int slot, int offset, int len, byte fillByte) {
        if (handle == 0L || !NativeLoader.isAvailable()) {
            return;
        }
        nativeFillPFlash(handle, slot, offset, len, fillByte);
    }
}
