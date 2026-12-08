#ifndef OC_RISCV_ABI_H
#define OC_RISCV_ABI_H

#include <stdint.h>
#include <stddef.h>

/* ABI version passed in a2 on boot */
#define OC_ABI_VERSION 1

/* Syscall numbers (a7) */
#define SYS_SHUTDOWN          0x00
#define SYS_CRASH             0x01
#define SYS_SLEEP             0x02
#define SYS_UPTIME            0x03
#define SYS_MEMORY_INFO       0x04
#define SYS_ADDRESS           0x05
#define SYS_TMP_ADDRESS       0x06
#define SYS_BEEP              0x07
#define SYS_BEEP_PATTERN      0x08
#define SYS_ENERGY            0x09
#define SYS_DEBUG_LOG         0x0A

#define SYS_PULL_SIGNAL       0x10
#define SYS_PUSH_SIGNAL       0x11

#define SYS_COMPONENT_LIST    0x20
#define SYS_COMPONENT_TYPE    0x21
#define SYS_COMPONENT_SLOT    0x22
#define SYS_COMPONENT_METHODS 0x23
#define SYS_COMPONENT_DOC     0x24
#define SYS_COMPONENT_INVOKE  0x25
#define SYS_VALUE_INVOKE      0x26
#define SYS_RESULT_READ       0x27
#define SYS_VALUE_DISPOSE     0x28
#define SYS_VALUE_METHODS     0x29

/* Error codes */
#define OC_OK                    0
#define OC_ERR_INVALID_SYSCALL  -1
#define OC_ERR_INVALID_ARG      -2
#define OC_ERR_FAULT            -3
#define OC_ERR_BUFFER_TOO_SMALL -4
#define OC_ERR_NO_SUCH_COMP     -5
#define OC_ERR_NO_SUCH_METHOD   -6
#define OC_ERR_CALL_FAILED      -7
#define OC_ERR_NO_SIGNAL        -8
#define OC_ERR_QUEUE_FULL       -9
#define OC_ERR_INVALID_HANDLE  -10

/* OcValueCodec tags */
#define OC_TAG_NIL      0x00
#define OC_TAG_FALSE    0x01
#define OC_TAG_TRUE     0x02
#define OC_TAG_INT64    0x03
#define OC_TAG_DOUBLE   0x04
#define OC_TAG_STRING   0x05
#define OC_TAG_BYTES    0x06
#define OC_TAG_MAP      0x07
#define OC_TAG_ARRAY    0x08
#define OC_TAG_USERDATA 0x09

typedef struct {
    uint64_t addr_ptr;
    uint64_t addr_len;
    uint64_t method_ptr;
    uint64_t method_len;
    uint64_t args_ptr;
    uint64_t args_len;
    uint64_t out_ptr;
    uint64_t out_cap;
} oc_invoke_req_t;

typedef struct {
    int64_t a0;
    int64_t a1;
} oc_ecall_ret_t;

static inline oc_ecall_ret_t oc_ecall(
    uint64_t num,
    uint64_t arg0, uint64_t arg1, uint64_t arg2,
    uint64_t arg3, uint64_t arg4, uint64_t arg5)
{
    register uint64_t a0 __asm__("a0") = arg0;
    register uint64_t a1 __asm__("a1") = arg1;
    register uint64_t a2 __asm__("a2") = arg2;
    register uint64_t a3 __asm__("a3") = arg3;
    register uint64_t a4 __asm__("a4") = arg4;
    register uint64_t a5 __asm__("a5") = arg5;
    register uint64_t a7 __asm__("a7") = num;
    __asm__ volatile ("ecall"
        : "+r"(a0), "+r"(a1)
        : "r"(a2), "r"(a3), "r"(a4), "r"(a5), "r"(a7)
        : "memory");
    oc_ecall_ret_t r = { (int64_t)a0, (int64_t)a1 };
    return r;
}

static inline void oc_shutdown(int reboot) {
    oc_ecall(SYS_SHUTDOWN, (uint64_t)reboot, 0, 0, 0, 0, 0);
}

static inline void oc_beep(uint16_t freq, uint16_t duration_ms) {
    oc_ecall(SYS_BEEP, freq, duration_ms, 0, 0, 0, 0);
}

static inline void oc_sleep(int64_t ticks) {
    oc_ecall(SYS_SLEEP, (uint64_t)ticks, 0, 0, 0, 0, 0);
}

static inline int64_t oc_pull_signal(int64_t timeout_ticks, void *out_buf, size_t out_cap) {
    return oc_ecall(SYS_PULL_SIGNAL, (uint64_t)timeout_ticks, (uint64_t)(uintptr_t)out_buf, out_cap, 0, 0, 0).a0;
}

static inline int64_t oc_component_list(const char *filter, size_t filter_len, int exact, void *out_buf, size_t out_cap) {
    return oc_ecall(SYS_COMPONENT_LIST, (uint64_t)(uintptr_t)filter, filter_len, (uint64_t)exact,
                    (uint64_t)(uintptr_t)out_buf, out_cap, 0).a0;
}

static inline int64_t oc_component_invoke(
    const char *addr, size_t addr_len,
    const char *method, size_t method_len,
    const void *args, size_t args_len,
    void *out_buf, size_t out_cap)
{
    oc_invoke_req_t req;
    req.addr_ptr = (uint64_t)(uintptr_t)addr;
    req.addr_len = addr_len;
    req.method_ptr = (uint64_t)(uintptr_t)method;
    req.method_len = method_len;
    req.args_ptr = (uint64_t)(uintptr_t)args;
    req.args_len = args_len;
    req.out_ptr = (uint64_t)(uintptr_t)out_buf;
    req.out_cap = out_cap;
    return oc_ecall(SYS_COMPONENT_INVOKE, (uint64_t)(uintptr_t)&req, 0, 0, 0, 0, 0).a0;
}

/* Minimal OcValueCodec writer helpers */
typedef struct {
    uint8_t *buf;
    size_t pos;
    size_t cap;
} oc_writer_t;

static inline void oc_writer_init(oc_writer_t *w, uint8_t *buf, size_t cap, uint16_t count) {
    w->buf = buf;
    w->pos = 0;
    w->cap = cap;
    if (cap >= 2) {
        buf[0] = (uint8_t)(count & 0xFF);
        buf[1] = (uint8_t)((count >> 8) & 0xFF);
        w->pos = 2;
    }
}

static inline void oc_write_i64(oc_writer_t *w, int64_t v) {
    if (w->pos + 9 > w->cap) return;
    w->buf[w->pos++] = OC_TAG_INT64;
    for (int i = 0; i < 8; i++) {
        w->buf[w->pos++] = (uint8_t)(((uint64_t)v >> (8 * i)) & 0xFF);
    }
}

static inline void oc_write_str(oc_writer_t *w, const char *s, uint32_t len) {
    if (w->pos + 5 + len > w->cap) return;
    w->buf[w->pos++] = OC_TAG_STRING;
    w->buf[w->pos++] = (uint8_t)(len & 0xFF);
    w->buf[w->pos++] = (uint8_t)((len >> 8) & 0xFF);
    w->buf[w->pos++] = (uint8_t)((len >> 16) & 0xFF);
    w->buf[w->pos++] = (uint8_t)((len >> 24) & 0xFF);
    for (uint32_t i = 0; i < len; i++) {
        w->buf[w->pos++] = (uint8_t)s[i];
    }
}

#endif /* OC_RISCV_ABI_H */
