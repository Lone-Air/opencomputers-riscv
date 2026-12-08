package com.ocriscv.cpu;

/**
 * Represents a synchronous RISC-V trap (exception) or interrupt descriptor.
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
    public static final long CAUSE_ECALL_U = 8L;
    public static final long CAUSE_ECALL_S = 9L;
    public static final long CAUSE_ECALL_M = 11L;
    public static final long CAUSE_INSN_PAGE_FAULT = 12L;
    public static final long CAUSE_LOAD_PAGE_FAULT = 13L;
    public static final long CAUSE_STORE_PAGE_FAULT = 15L;

    public static final long INTERRUPT_BIT = 1L << 63;
    public static final long IRQ_S_SOFT = 1L;
    public static final long IRQ_M_SOFT = 3L;
    public static final long IRQ_S_TIMER = 5L;
    public static final long IRQ_M_TIMER = 7L;
    public static final long IRQ_S_EXT = 9L;
    public static final long IRQ_M_EXT = 11L;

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
        if ((cause & INTERRUPT_BIT) != 0L) {
            long irq = cause & ~INTERRUPT_BIT;
            if (irq == IRQ_S_SOFT) return "supervisor software interrupt";
            if (irq == IRQ_M_SOFT) return "machine software interrupt";
            if (irq == IRQ_S_TIMER) return "supervisor timer interrupt";
            if (irq == IRQ_M_TIMER) return "machine timer interrupt";
            if (irq == IRQ_S_EXT) return "supervisor external interrupt";
            if (irq == IRQ_M_EXT) return "machine external interrupt";
            return "interrupt #" + irq;
        }
        if (cause == CAUSE_INSN_MISALIGNED) return "instruction address misaligned";
        if (cause == CAUSE_INSN_ACCESS_FAULT) return "instruction access fault";
        if (cause == CAUSE_ILLEGAL_INSN) return "illegal instruction";
        if (cause == CAUSE_BREAKPOINT) return "breakpoint";
        if (cause == CAUSE_LOAD_MISALIGNED) return "load address misaligned";
        if (cause == CAUSE_LOAD_ACCESS_FAULT) return "load access fault";
        if (cause == CAUSE_STORE_MISALIGNED) return "store/AMO address misaligned";
        if (cause == CAUSE_STORE_ACCESS_FAULT) return "store/AMO access fault";
        if (cause == CAUSE_ECALL_U) return "environment call from U-mode";
        if (cause == CAUSE_ECALL_S) return "environment call from S-mode";
        if (cause == CAUSE_ECALL_M) return "environment call from M-mode";
        if (cause == CAUSE_INSN_PAGE_FAULT) return "instruction page fault";
        if (cause == CAUSE_LOAD_PAGE_FAULT) return "load page fault";
        if (cause == CAUSE_STORE_PAGE_FAULT) return "store/AMO page fault";
        return "trap #" + cause;
    }
}
