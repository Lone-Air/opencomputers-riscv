package com.ocriscv.oc;

/**
 * ECALL syscall numbers (passed in {@code a7} / {@code x17}) and error codes (returned in {@code a0} / {@code x10}).
 */
public final class SyscallNumbers {

    public static final long ABI_VERSION = 1L;

    // Return / error codes
    public static final long ERR_OK = 0L;
    public static final long ERR_INVALID_SYSCALL = -1L;
    public static final long ERR_INVALID_ARG = -2L;
    public static final long ERR_FAULT = -3L;
    public static final long ERR_BUFFER_TOO_SMALL = -4L;
    public static final long ERR_NO_SUCH_COMPONENT = -5L;
    public static final long ERR_NO_SUCH_METHOD = -6L;
    public static final long ERR_CALL_FAILED = -7L;
    public static final long ERR_NO_SIGNAL = -8L;
    public static final long ERR_QUEUE_FULL = -9L;
    public static final long ERR_INVALID_HANDLE = -10L;

    // Computer / Machine syscalls (0x00 - 0x0F)
    public static final long SYS_SHUTDOWN = 0x00L;
    public static final long SYS_CRASH = 0x01L;
    public static final long SYS_SLEEP = 0x02L;
    public static final long SYS_UPTIME = 0x03L;
    public static final long SYS_MEMORY_INFO = 0x04L;
    public static final long SYS_ADDRESS = 0x05L;
    public static final long SYS_TMP_ADDRESS = 0x06L;
    public static final long SYS_BEEP = 0x07L;
    public static final long SYS_BEEP_PATTERN = 0x08L;
    public static final long SYS_ENERGY = 0x09L;
    public static final long SYS_DEBUG_LOG = 0x0AL;

    // Signal syscalls (0x10 - 0x1F)
    public static final long SYS_PULL_SIGNAL = 0x10L;
    public static final long SYS_PUSH_SIGNAL = 0x11L;

    // Component & Userdata Value syscalls (0x20 - 0x2F)
    public static final long SYS_COMPONENT_LIST = 0x20L;
    public static final long SYS_COMPONENT_TYPE = 0x21L;
    public static final long SYS_COMPONENT_SLOT = 0x22L;
    public static final long SYS_COMPONENT_METHODS = 0x23L;
    public static final long SYS_COMPONENT_DOC = 0x24L;
    public static final long SYS_COMPONENT_INVOKE = 0x25L;
    public static final long SYS_VALUE_INVOKE = 0x26L;
    public static final long SYS_RESULT_READ = 0x27L;
    public static final long SYS_VALUE_DISPOSE = 0x28L;
    public static final long SYS_VALUE_METHODS = 0x29L;

    // Linux Supervisor-mode boot syscall (0x30)
    public static final long SYS_BOOT_LINUX = 0x30L;

    private SyscallNumbers() {}
}
