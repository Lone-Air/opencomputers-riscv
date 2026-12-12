package com.ocriscv.platform;

import java.util.List;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.MemoryBus;
import com.ocriscv.cpu.Mmu;
import com.ocriscv.cpu.NativeExecutionSession;
import com.ocriscv.cpu.RamMemory;
import com.ocriscv.cpu.RiscVCpu;
import com.ocriscv.cpu.TrapException;

/**
 * Host Supervisor Binary Interface (SBI v1.0 + Legacy v0.1 + DBCN) handler for direct S-mode
 * RISC-V Linux execution without requiring a separate M-mode OpenSBI binary.
 */
public final class SbiHandler {

    public enum Action {
        CONTINUE,
        SHUTDOWN,
        REBOOT
    }

    /** Kind of remote fence requested by the most recent {@link #handle} invocation. */
    public enum FenceKind {
        NONE,
        FENCE_I,
        SFENCE_VMA
    }

    /** Maximum chunk buffer allocated on JVM heap for a single SBI DBCN transfer. */
    public static final int DBCN_CHUNK_BYTES = 4096;

    /** Maximum byte count transferred per single SBI DBCN call (callers loop on returned count). */
    public static final int DBCN_MAX_CALL_BYTES = 64 * 1024;

    // Standard SBI error codes
    public static final long SBI_SUCCESS = 0L;
    public static final long SBI_ERR_FAILED = -1L;
    public static final long SBI_ERR_NOT_SUPPORTED = -2L;
    public static final long SBI_ERR_INVALID_PARAM = -3L;
    public static final long SBI_ERR_DENIED = -4L;
    public static final long SBI_ERR_INVALID_ADDRESS = -5L;
    public static final long SBI_ERR_ALREADY_AVAILABLE = -6L;
    public static final long SBI_ERR_ALREADY_STARTED = -7L;
    public static final long SBI_ERR_ALREADY_STOPPED = -8L;

    // SBI spec & implementation identity
    public static final long SBI_SPEC_VERSION_1_0 = 0x0100_0000L;
    public static final long SBI_SPEC_VERSION_2_0 = 0x0200_0000L;
    public static final long SBI_SPEC_VERSION = SBI_SPEC_VERSION_2_0;
    public static final long SBI_IMPL_ID = 0x4F43_5256L; // "OCRV"
    public static final long SBI_IMPL_VERSION = 0x0001_0000L;

    // Legacy Extension IDs (v0.1)
    public static final long EID_LEGACY_SET_TIMER = 0x00L;
    public static final long EID_LEGACY_CONSOLE_PUTCHAR = 0x01L;
    public static final long EID_LEGACY_CONSOLE_GETCHAR = 0x02L;
    public static final long EID_LEGACY_CLEAR_IPI = 0x03L;
    public static final long EID_LEGACY_SEND_IPI = 0x04L;
    public static final long EID_LEGACY_REMOTE_FENCE_I = 0x05L;
    public static final long EID_LEGACY_REMOTE_SFENCE_VMA = 0x06L;
    public static final long EID_LEGACY_REMOTE_SFENCE_VMA_ASID = 0x07L;
    public static final long EID_LEGACY_SHUTDOWN = 0x08L;

    // Standard Extension IDs (v0.2 / v1.0 / v2.0)
    public static final long EID_BASE = 0x10L;
    public static final long EID_TIME = 0x5449_4D45L; // "TIME"
    public static final long EID_SPI = 0x0073_5049L; // "sPI"
    public static final long EID_RFNC = 0x5246_4E43L; // "RFNC"
    public static final long EID_HSM = 0x0048_534DL; // "HSM"
    public static final long EID_SRST = 0x5352_5354L; // "SRST"
    public static final long EID_DBCN = 0x4442_434EL; // "DBCN"

    // SRST reset types
    public static final long SRST_TYPE_SHUTDOWN = 0L;
    public static final long SRST_TYPE_COLD_REBOOT = 1L;
    public static final long SRST_TYPE_WARM_REBOOT = 2L;

    // HSM hart states
    public static final long HSM_STATE_STARTED = 0L;

    private final ClintDevice clint;
    private final Uart16550Device uart;
    private FenceKind lastFenceKind = FenceKind.NONE;

    public SbiHandler(ClintDevice clint, Uart16550Device uart) {
        this.clint = clint;
        this.uart = uart;
    }

    public FenceKind getLastFenceKind() {
        return lastFenceKind;
    }

    public FenceKind consumeLastFenceKind() {
        FenceKind kind = this.lastFenceKind;
        this.lastFenceKind = FenceKind.NONE;
        return kind;
    }

    public static boolean isSupportedExtension(long eid) {
        if (eid >= EID_LEGACY_SET_TIMER && eid <= EID_LEGACY_SHUTDOWN) {
            return true;
        }
        return eid == EID_BASE || eid == EID_TIME
            || eid == EID_SPI
            || eid == EID_RFNC
            || eid == EID_HSM
            || eid == EID_SRST
            || eid == EID_DBCN;
    }

    /**
     * Handles an S-mode SBI {@code ECALL}, sets return registers ({@code a0}, and {@code a1} for
     * modern extensions), advances PC past the {@code ECALL}, propagates remote fences to any
     * attached native backend, and returns the resulting host action.
     */
    public Action handle(RiscVCpu cpu) {
        return handle(cpu, null);
    }

    /**
     * Handles an S-mode SBI {@code ECALL} and propagates {@code REMOTE_FENCE_I} /
     * {@code REMOTE_SFENCE_VMA*} flushes to {@code nativeSession} (or to {@code cpu.getRam()}'s
     * attached native context when {@code nativeSession == null}).
     */
    public Action handle(RiscVCpu cpu, NativeExecutionSession nativeSession) {
        long eid = cpu.getReg(RiscVCpu.REG_A7);
        long fid = cpu.getReg(RiscVCpu.REG_A6);
        long a0 = cpu.getReg(RiscVCpu.REG_A0);
        long a1 = cpu.getReg(RiscVCpu.REG_A1);
        long a2 = cpu.getReg(RiscVCpu.REG_A2);

        this.lastFenceKind = FenceKind.NONE;
        Action action = Action.CONTINUE;

        if (eid == EID_LEGACY_SET_TIMER) {
            if (clint != null) {
                clint.setSbiTimer(a0, cpu.getCsrs());
            }
            cpu.setReg(RiscVCpu.REG_A0, SBI_SUCCESS);
        } else if (eid == EID_LEGACY_CONSOLE_PUTCHAR) {
            if (uart != null) {
                uart.writeTxByte((int) (a0 & 0xFFL));
            }
            cpu.setReg(RiscVCpu.REG_A0, SBI_SUCCESS);
        } else if (eid == EID_LEGACY_CONSOLE_GETCHAR) {
            int ch = uart != null ? uart.pollRxByte() : -1;
            cpu.setReg(RiscVCpu.REG_A0, ch);
        } else if (eid == EID_LEGACY_CLEAR_IPI) {
            if (clint != null) {
                clint.setSbiIpi(false, cpu.getCsrs());
            }
            cpu.setReg(RiscVCpu.REG_A0, SBI_SUCCESS);
        } else if (eid == EID_LEGACY_SEND_IPI) {
            handleLegacySendIpi(cpu, a0);
            cpu.setReg(RiscVCpu.REG_A0, SBI_SUCCESS);
        } else if (eid == EID_LEGACY_REMOTE_FENCE_I) {
            cpu.flushTlb();
            this.lastFenceKind = FenceKind.FENCE_I;
            applyNativeFence(cpu, nativeSession, FenceKind.FENCE_I);
            cpu.setReg(RiscVCpu.REG_A0, SBI_SUCCESS);
        } else if (eid == EID_LEGACY_REMOTE_SFENCE_VMA || eid == EID_LEGACY_REMOTE_SFENCE_VMA_ASID) {
            cpu.flushTlb();
            this.lastFenceKind = FenceKind.SFENCE_VMA;
            applyNativeFence(cpu, nativeSession, FenceKind.SFENCE_VMA);
            cpu.setReg(RiscVCpu.REG_A0, SBI_SUCCESS);
        } else if (eid == EID_LEGACY_SHUTDOWN) {
            cpu.setReg(RiscVCpu.REG_A0, SBI_SUCCESS);
            action = Action.SHUTDOWN;
        } else if (eid == EID_BASE) {
            handleBase(cpu, fid, a0);
        } else if (eid == EID_TIME) {
            handleTime(cpu, fid, a0);
        } else if (eid == EID_SPI) {
            handleSpi(cpu, fid, a0, a1);
        } else if (eid == EID_RFNC) {
            handleRfnc(cpu, fid, nativeSession);
        } else if (eid == EID_HSM) {
            action = handleHsm(cpu, fid, a0);
        } else if (eid == EID_SRST) {
            action = handleSrst(cpu, fid, a0);
        } else if (eid == EID_DBCN) {
            handleDbcn(cpu, fid, a0, a1, a2);
        } else {
            setReturn(cpu, SBI_ERR_NOT_SUPPORTED, 0L);
        }

        cpu.advancePcAfterEcall();
        return action;
    }

    private static void applyNativeFence(RiscVCpu cpu, NativeExecutionSession nativeSession, FenceKind fence) {
        if (fence == FenceKind.NONE) {
            return;
        }
        if (nativeSession != null && nativeSession.isOpen()) {
            if (fence == FenceKind.FENCE_I) {
                nativeSession.flushJitCache();
                nativeSession.flushTlb();
            } else {
                nativeSession.flushTlb();
            }
            return;
        }
        RamMemory ram = (cpu != null) ? cpu.getRam() : null;
        if (ram != null && ram.isNativeBacked()) {
            if (fence == FenceKind.FENCE_I) {
                ram.flushNativeJitCache();
                ram.flushNativeTlb();
            } else {
                ram.flushNativeTlb();
            }
        }
    }

    private void handleLegacySendIpi(RiscVCpu cpu, long hartMaskPtr) {
        if (clint == null || hartMaskPtr == 0L) {
            return;
        }
        try {
            long pa = cpu.getMmu()
                .translate(hartMaskPtr, Mmu.AccessType.LOAD, CsrFile.PRIV_S, cpu.getCsrs(), cpu.getBus());
            long mask = cpu.getBus()
                .read64(pa);
            if ((mask & 1L) != 0L) {
                clint.setSbiIpi(true, cpu.getCsrs());
            }
        } catch (TrapException ignored) {
            // Invalid hart mask pointer; ignore cleanly.
        }
    }

    private void handleBase(RiscVCpu cpu, long fid, long a0) {
        if (fid == 0L) {
            setReturn(cpu, SBI_SUCCESS, SBI_SPEC_VERSION);
        } else if (fid == 1L) {
            setReturn(cpu, SBI_SUCCESS, SBI_IMPL_ID);
        } else if (fid == 2L) {
            setReturn(cpu, SBI_SUCCESS, SBI_IMPL_VERSION);
        } else if (fid == 3L) {
            setReturn(cpu, SBI_SUCCESS, isSupportedExtension(a0) ? 1L : 0L);
        } else if (fid == 4L) {
            setReturn(cpu, SBI_SUCCESS, readMachineCsr(cpu, CsrFile.CSR_MVENDORID));
        } else if (fid == 5L) {
            setReturn(cpu, SBI_SUCCESS, readMachineCsr(cpu, CsrFile.CSR_MARCHID));
        } else if (fid == 6L) {
            setReturn(cpu, SBI_SUCCESS, readMachineCsr(cpu, CsrFile.CSR_MIMPID));
        } else {
            setReturn(cpu, SBI_ERR_NOT_SUPPORTED, 0L);
        }
    }

    private void handleTime(RiscVCpu cpu, long fid, long stimeValue) {
        if (fid == 0L) {
            if (clint != null) {
                clint.setSbiTimer(stimeValue, cpu.getCsrs());
            }
            setReturn(cpu, SBI_SUCCESS, 0L);
        } else {
            setReturn(cpu, SBI_ERR_NOT_SUPPORTED, 0L);
        }
    }

    private void handleSpi(RiscVCpu cpu, long fid, long hartMask, long hartMaskBase) {
        if (fid == 0L) {
            if (clint != null && (hartMaskBase == -1L || (hartMaskBase == 0L && (hartMask & 1L) != 0L))) {
                clint.setSbiIpi(true, cpu.getCsrs());
            }
            setReturn(cpu, SBI_SUCCESS, 0L);
        } else {
            setReturn(cpu, SBI_ERR_NOT_SUPPORTED, 0L);
        }
    }

    private void handleRfnc(RiscVCpu cpu, long fid, NativeExecutionSession nativeSession) {
        if (fid == 0L) {
            cpu.flushTlb();
            this.lastFenceKind = FenceKind.FENCE_I;
            applyNativeFence(cpu, nativeSession, FenceKind.FENCE_I);
            setReturn(cpu, SBI_SUCCESS, 0L);
        } else if (fid >= 1L && fid <= 6L) {
            cpu.flushTlb();
            this.lastFenceKind = FenceKind.SFENCE_VMA;
            applyNativeFence(cpu, nativeSession, FenceKind.SFENCE_VMA);
            setReturn(cpu, SBI_SUCCESS, 0L);
        } else {
            setReturn(cpu, SBI_ERR_NOT_SUPPORTED, 0L);
        }
    }

    private Action handleHsm(RiscVCpu cpu, long fid, long hartId) {
        if (fid == 0L) {
            // sbi_hart_start
            if (hartId == 0L) {
                setReturn(cpu, SBI_ERR_ALREADY_AVAILABLE, 0L);
            } else {
                setReturn(cpu, SBI_ERR_INVALID_PARAM, 0L);
            }
            return Action.CONTINUE;
        }
        if (fid == 1L) {
            // sbi_hart_stop
            setReturn(cpu, SBI_SUCCESS, 0L);
            return Action.SHUTDOWN;
        }
        if (fid == 2L) {
            // sbi_hart_get_status
            if (hartId == 0L) {
                setReturn(cpu, SBI_SUCCESS, HSM_STATE_STARTED);
            } else {
                setReturn(cpu, SBI_ERR_INVALID_PARAM, 0L);
            }
            return Action.CONTINUE;
        }
        if (fid == 3L) {
            // sbi_hart_suspend (non-retentive/retentive no-op wake)
            setReturn(cpu, SBI_SUCCESS, 0L);
            return Action.CONTINUE;
        }
        setReturn(cpu, SBI_ERR_NOT_SUPPORTED, 0L);
        return Action.CONTINUE;
    }

    private Action handleSrst(RiscVCpu cpu, long fid, long resetType) {
        if (fid != 0L) {
            setReturn(cpu, SBI_ERR_NOT_SUPPORTED, 0L);
            return Action.CONTINUE;
        }
        if (resetType == SRST_TYPE_SHUTDOWN) {
            setReturn(cpu, SBI_SUCCESS, 0L);
            return Action.SHUTDOWN;
        }
        if (resetType == SRST_TYPE_COLD_REBOOT || resetType == SRST_TYPE_WARM_REBOOT) {
            setReturn(cpu, SBI_SUCCESS, 0L);
            return Action.REBOOT;
        }
        setReturn(cpu, SBI_ERR_INVALID_PARAM, 0L);
        return Action.CONTINUE;
    }

    private void handleDbcn(RiscVCpu cpu, long fid, long a0, long a1, long a2) {
        if (fid == 0L) {
            // sbi_debug_console_write(num_bytes, base_addr_lo, base_addr_hi)
            if (a2 != 0L || a0 < 0L) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                return;
            }
            if (a0 == 0L) {
                setReturn(cpu, SBI_SUCCESS, 0L);
                return;
            }
            RamMemory ram = cpu.getRam();
            MemoryBus bus = cpu.getBus();
            boolean inRam = ram != null && isRangeWithin(a1, a0, ram.getBaseAddress(), ram.getSizeBytes());
            boolean inPFlash = !inRam && isRangeWithinPFlash(bus, a1, a0);
            if (!inRam && !inPFlash) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                return;
            }
            int toWrite = (int) Math.min(a0, (long) DBCN_MAX_CALL_BYTES);
            byte[] chunkBuf = new byte[Math.min(toWrite, DBCN_CHUNK_BYTES)];
            int written = 0;
            try {
                while (written < toWrite) {
                    int step = Math.min(chunkBuf.length, toWrite - written);
                    if (inRam) {
                        ram.readBytes(a1 + (long) written, chunkBuf, 0, step);
                    } else {
                        byte[] busChunk = bus.readBytes(a1 + (long) written, step);
                        System.arraycopy(busChunk, 0, chunkBuf, 0, step);
                    }
                    if (uart != null) {
                        for (int i = 0; i < step; i++) {
                            uart.writeTxByte(chunkBuf[i] & 0xFF);
                        }
                    }
                    written += step;
                }
                setReturn(cpu, SBI_SUCCESS, written);
            } catch (TrapException e) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
            }
        } else if (fid == 1L) {
            // sbi_debug_console_read(num_bytes, base_addr_lo, base_addr_hi)
            if (a2 != 0L || a0 < 0L) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                return;
            }
            if (a0 == 0L) {
                setReturn(cpu, SBI_SUCCESS, 0L);
                return;
            }
            RamMemory ram = cpu.getRam();
            long offset = a1 - ram.getBaseAddress();
            if (offset < 0L || a0 > ram.getSizeBytes() || offset > ram.getSizeBytes() - a0) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                return;
            }
            int maxRead = (int) Math.min(a0, (long) DBCN_MAX_CALL_BYTES);
            int readCount = 0;
            if (uart != null) {
                byte[] chunkBuf = new byte[Math.min(maxRead, DBCN_CHUNK_BYTES)];
                while (readCount < maxRead) {
                    int want = Math.min(chunkBuf.length, maxRead - readCount);
                    int got = 0;
                    while (got < want) {
                        int ch = uart.pollRxByte();
                        if (ch < 0) {
                            break;
                        }
                        chunkBuf[got++] = (byte) ch;
                    }
                    if (got == 0) {
                        break;
                    }
                    try {
                        ram.writeBytes(a1 + (long) readCount, chunkBuf, 0, got);
                    } catch (TrapException e) {
                        setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                        return;
                    }
                    readCount += got;
                    if (got < want) {
                        break;
                    }
                }
            }
            setReturn(cpu, SBI_SUCCESS, readCount);
        } else if (fid == 2L) {
            // sbi_debug_console_write_byte(byte)
            if (uart != null) {
                uart.writeTxByte((int) (a0 & 0xFFL));
            }
            setReturn(cpu, SBI_SUCCESS, 0L);
        } else {
            setReturn(cpu, SBI_ERR_NOT_SUPPORTED, 0L);
        }
    }

    private static boolean isRangeWithin(long addr, long len, long base, long size) {
        if (len < 0L || size <= 0L) {
            return false;
        }
        long offset = addr - base;
        return offset >= 0L && len <= size && offset <= size - len;
    }

    private static boolean isRangeWithinPFlash(MemoryBus bus, long addr, long len) {
        if (!(bus instanceof PhysicalBus)) {
            return false;
        }
        List<MmioDevice> devices = ((PhysicalBus) bus).getDevices();
        for (int i = 0; i < devices.size(); i++) {
            MmioDevice dev = devices.get(i);
            if (dev instanceof PFlashCfi01Device && isRangeWithin(addr, len, dev.getBaseAddress(), dev.getSize())) {
                return true;
            }
        }
        return false;
    }

    private static long readMachineCsr(RiscVCpu cpu, int csr) {
        try {
            return cpu.getCsrs()
                .read(csr, 0L);
        } catch (TrapException e) {
            return 0L;
        }
    }

    private static void setReturn(RiscVCpu cpu, long error, long value) {
        cpu.setReg(RiscVCpu.REG_A0, error);
        cpu.setReg(RiscVCpu.REG_A1, value);
    }
}
