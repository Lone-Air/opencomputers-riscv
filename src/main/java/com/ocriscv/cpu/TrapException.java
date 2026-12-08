package com.ocriscv.cpu;

/**
 * Represents a synchronous RISC-V trap (exception) raised during instruction fetch, decode, or execution.
 */
public final class TrapException extends Exception {

    private static final long serialVersionUID = 1L;

    public static final long CAUSE_INSN_MISALIGNED = 0L;
    public static final long CAUSE_INSN_ACCESS_FAULT = 1L;
    public static final long CAUSE_ILLEGAL_INSN = 2L;
    public static final long CAUSE_BREAKPOINT = 3L;
    public static final long CAUSE_LOAD_MISALIGNED = 4L;
    public static final long CAUSE_LOAD_ACCESS_FAULT = 5L;
    public static final long CAUSE_STORE_MISALIGNED = 6L;
    public static final long CAUSE_STORE_ACCESS_FAULT = 7L;
    public static final long CAUSE_ECALL_M = 11L;

    private final long cause;
    private final long tval;

    public TrapException(long cause, long tval, String message) {
        super(message);
        this.cause = cause;
        this.tval = tval;
    }

    public long getCauseCode() {
        return cause;
    }

    public long getTval() {
        return tval;
    }

    public static String causeName(long cause) {
        if (cause == CAUSE_INSN_MISALIGNED) return "instruction address misaligned";
        if (cause == CAUSE_INSN_ACCESS_FAULT) return "instruction access fault";
        if (cause == CAUSE_ILLEGAL_INSN) return "illegal instruction";
        if (cause == CAUSE_BREAKPOINT) return "breakpoint";
        if (cause == CAUSE_LOAD_MISALIGNED) return "load address misaligned";
        if (cause == CAUSE_LOAD_ACCESS_FAULT) return "load access fault";
        if (cause == CAUSE_STORE_MISALIGNED) return "store/AMO address misaligned";
        if (cause == CAUSE_STORE_ACCESS_FAULT) return "store/AMO access fault";
        if (cause == CAUSE_ECALL_M) return "environment call from M-mode";
        return "trap #" + cause;
    }
}
