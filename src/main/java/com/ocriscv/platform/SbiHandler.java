package com.ocriscv.platform;

import com.ocriscv.cpu.CsrFile;
import com.ocriscv.cpu.Mmu;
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

    public SbiHandler(ClintDevice clint, Uart16550Device uart) {
        this.clint = clint;
        this.uart = uart;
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
     * modern extensions), advances PC past the {@code ECALL}, and returns the resulting host action.
     */
    public Action handle(RiscVCpu cpu) {
        long eid = cpu.getReg(RiscVCpu.REG_A7);
        long fid = cpu.getReg(RiscVCpu.REG_A6);
        long a0 = cpu.getReg(RiscVCpu.REG_A0);
        long a1 = cpu.getReg(RiscVCpu.REG_A1);
        long a2 = cpu.getReg(RiscVCpu.REG_A2);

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
        } else if (eid == EID_LEGACY_REMOTE_FENCE_I || eid == EID_LEGACY_REMOTE_SFENCE_VMA
            || eid == EID_LEGACY_REMOTE_SFENCE_VMA_ASID) {
                cpu.flushTlb();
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
                handleRfnc(cpu, fid);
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
            setReturn(cpu, SBI_SUCCESS, SBI_SPEC_VERSION_1_0);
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

    private void handleRfnc(RiscVCpu cpu, long fid) {
        if (fid >= 0L && fid <= 6L) {
            cpu.flushTlb();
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
            if (a2 != 0L || a0 < 0L || a0 > Integer.MAX_VALUE) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                return;
            }
            int len = (int) a0;
            if (len == 0) {
                setReturn(cpu, SBI_SUCCESS, 0L);
                return;
            }
            RamMemory ram = cpu.getRam();
            try {
                byte[] data = ram.readBytes(a1, len);
                if (uart != null) {
                    for (int i = 0; i < data.length; i++) {
                        uart.writeTxByte(data[i] & 0xFF);
                    }
                }
                setReturn(cpu, SBI_SUCCESS, len);
            } catch (TrapException e) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
            }
        } else if (fid == 1L) {
            // sbi_debug_console_read(num_bytes, base_addr_lo, base_addr_hi)
            if (a2 != 0L || a0 < 0L || a0 > Integer.MAX_VALUE) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                return;
            }
            int maxLen = (int) a0;
            if (maxLen == 0) {
                setReturn(cpu, SBI_SUCCESS, 0L);
                return;
            }
            RamMemory ram = cpu.getRam();
            long offset = a1 - ram.getBaseAddress();
            if (offset < 0L || offset > ram.getSizeBytes() - (long) maxLen) {
                setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                return;
            }
            int readCount = 0;
            if (uart != null) {
                byte[] buf = new byte[maxLen];
                while (readCount < maxLen) {
                    int ch = uart.pollRxByte();
                    if (ch < 0) {
                        break;
                    }
                    buf[readCount++] = (byte) ch;
                }
                if (readCount > 0) {
                    try {
                        ram.writeBytes(a1, buf, 0, readCount);
                    } catch (TrapException e) {
                        setReturn(cpu, SBI_ERR_INVALID_ADDRESS, 0L);
                        return;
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
