#ifndef OC_SDK_H
#define OC_SDK_H

#include <stdint.h>
#include <stddef.h>

#define OC_RAM_BASE       0x80000000ULL
#define OC_KERNEL_BASE    0x80004000ULL
#define OC_BOOT_FS_ADDR   0x80003E00ULL
#define OC_BOOT_GPU_ADDR  0x80003E60ULL
#define OC_BOOT_SCR_ADDR  0x80003EC0ULL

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
} oc_ret_t;

static inline oc_ret_t oc_ecall(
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
    oc_ret_t r = { (int64_t)a0, (int64_t)a1 };
    return r;
}

static inline size_t k_strlen(const char *s) {
    size_t n = 0;
    while (s && s[n]) n++;
    return n;
}

static inline int k_streq(const char *a, const char *b) {
    while (*a && *b) {
        if (*a != *b) return 0;
        a++;
        b++;
    }
    return *a == *b;
}

static inline void k_memcpy(void *dst, const void *src, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    for (size_t i = 0; i < n; i++) d[i] = s[i];
}

static inline void k_memset(void *dst, uint8_t v, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    for (size_t i = 0; i < n; i++) d[i] = v;
}

static inline uint16_t rd_u16(const uint8_t *p) {
    return (uint16_t)p[0] | ((uint16_t)p[1] << 8);
}

static inline uint32_t rd_u32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

static inline uint64_t rd_u64(const uint8_t *p) {
    return (uint64_t)rd_u32(p) | ((uint64_t)rd_u32(p + 4) << 32);
}

static inline void oc_shutdown(int reboot) {
    oc_ecall(SYS_SHUTDOWN, (uint64_t)reboot, 0, 0, 0, 0, 0);
}

static inline void oc_crash(const char *msg) {
    oc_ecall(SYS_CRASH, (uint64_t)(uintptr_t)msg, k_strlen(msg), 0, 0, 0, 0);
}

static inline void oc_beep(uint16_t freq, uint16_t dur_ms) {
    oc_ecall(SYS_BEEP, freq, dur_ms, 0, 0, 0, 0);
}

static inline void oc_beep_pattern(const char *pat) {
    oc_ecall(SYS_BEEP_PATTERN, (uint64_t)(uintptr_t)pat, k_strlen(pat), 0, 0, 0, 0);
}

static inline int64_t oc_pull_signal(int64_t timeout, void *out, size_t cap) {
    return oc_ecall(SYS_PULL_SIGNAL, (uint64_t)timeout, (uint64_t)(uintptr_t)out, cap, 0, 0, 0).a0;
}

static inline int64_t oc_component_list(const char *filter, size_t flen, int exact, void *out, size_t cap) {
    return oc_ecall(SYS_COMPONENT_LIST, (uint64_t)(uintptr_t)filter, flen, (uint64_t)exact,
                    (uint64_t)(uintptr_t)out, cap, 0).a0;
}

static inline int64_t oc_invoke(
    const char *addr, const char *method,
    const void *args, size_t args_len,
    void *out, size_t out_cap)
{
    oc_invoke_req_t req;
    req.addr_ptr = (uint64_t)(uintptr_t)addr;
    req.addr_len = k_strlen(addr);
    req.method_ptr = (uint64_t)(uintptr_t)method;
    req.method_len = k_strlen(method);
    req.args_ptr = (uint64_t)(uintptr_t)args;
    req.args_len = args_len;
    req.out_ptr = (uint64_t)(uintptr_t)out;
    req.out_cap = out_cap;
    return oc_ecall(SYS_COMPONENT_INVOKE, (uint64_t)(uintptr_t)&req, 0, 0, 0, 0, 0).a0;
}

static inline void oc_value_dispose(int32_t handle) {
    oc_ecall(SYS_VALUE_DISPOSE, (uint64_t)(int64_t)handle, 0, 0, 0, 0, 0);
}

/* Writer */
typedef struct {
    uint8_t *buf;
    size_t pos;
    size_t cap;
} oc_writer_t;

static inline void oc_w_init(oc_writer_t *w, uint8_t *buf, size_t cap, uint16_t count) {
    w->buf = buf;
    w->pos = 0;
    w->cap = cap;
    if (cap >= 2) {
        buf[0] = (uint8_t)(count & 0xFF);
        buf[1] = (uint8_t)((count >> 8) & 0xFF);
        w->pos = 2;
    }
}

static inline void oc_w_i64(oc_writer_t *w, int64_t v) {
    if (w->pos + 9 > w->cap) return;
    w->buf[w->pos++] = OC_TAG_INT64;
    for (int i = 0; i < 8; i++) w->buf[w->pos++] = (uint8_t)(((uint64_t)v >> (8 * i)) & 0xFF);
}

static inline void oc_w_userdata(oc_writer_t *w, int32_t handle) {
    if (w->pos + 5 > w->cap) return;
    w->buf[w->pos++] = OC_TAG_USERDATA;
    uint32_t u = (uint32_t)handle;
    w->buf[w->pos++] = (uint8_t)(u & 0xFF);
    w->buf[w->pos++] = (uint8_t)((u >> 8) & 0xFF);
    w->buf[w->pos++] = (uint8_t)((u >> 16) & 0xFF);
    w->buf[w->pos++] = (uint8_t)((u >> 24) & 0xFF);
}

static inline void oc_w_str(oc_writer_t *w, const char *s, uint32_t len) {
    if (w->pos + 5 + len > w->cap) return;
    w->buf[w->pos++] = OC_TAG_STRING;
    w->buf[w->pos++] = (uint8_t)(len & 0xFF);
    w->buf[w->pos++] = (uint8_t)((len >> 8) & 0xFF);
    w->buf[w->pos++] = (uint8_t)((len >> 16) & 0xFF);
    w->buf[w->pos++] = (uint8_t)((len >> 24) & 0xFF);
    for (uint32_t i = 0; i < len; i++) w->buf[w->pos++] = (uint8_t)s[i];
}

static inline void oc_w_cstr(oc_writer_t *w, const char *s) {
    oc_w_str(w, s, (uint32_t)k_strlen(s));
}

/* Reader */
typedef struct {
    const uint8_t *buf;
    size_t pos;
    size_t len;
} oc_reader_t;

static inline uint16_t oc_r_init(oc_reader_t *r, const uint8_t *buf, size_t len) {
    r->buf = buf;
    r->pos = 0;
    r->len = len;
    if (len < 2) return 0;
    uint16_t c = rd_u16(buf);
    r->pos = 2;
    return c;
}

static inline int oc_r_peek(const oc_reader_t *r) {
    if (r->pos >= r->len) return -1;
    return r->buf[r->pos];
}

static inline int oc_r_skip(oc_reader_t *r);

static inline int oc_r_str_ptr(oc_reader_t *r, const char **out_ptr, uint32_t *out_len) {
    if (r->pos + 5 > r->len) return 0;
    uint8_t tag = r->buf[r->pos];
    if (tag != OC_TAG_STRING && tag != OC_TAG_BYTES) return 0;
    uint32_t slen = rd_u32(r->buf + r->pos + 1);
    if (r->pos + 5 + slen > r->len) return 0;
    *out_ptr = (const char *)(r->buf + r->pos + 5);
    *out_len = slen;
    r->pos += 5 + slen;
    return 1;
}

static inline int oc_r_cstr(oc_reader_t *r, char *dst, size_t cap) {
    const char *p = 0;
    uint32_t n = 0;
    if (!oc_r_str_ptr(r, &p, &n)) return 0;
    size_t c = (n < cap - 1) ? n : (cap - 1);
    k_memcpy(dst, p, c);
    dst[c] = '\0';
    return 1;
}

static inline int oc_r_int(oc_reader_t *r, int64_t *out) {
    if (r->pos >= r->len) return 0;
    uint8_t tag = r->buf[r->pos];
    if (tag == OC_TAG_INT64 && r->pos + 9 <= r->len) {
        *out = (int64_t)rd_u64(r->buf + r->pos + 1);
        r->pos += 9;
        return 1;
    }
    if (tag == OC_TAG_DOUBLE && r->pos + 9 <= r->len) {
        /* Integer extraction from IEEE-754 double without FPU (RV64IMAC) */
        uint64_t bits = rd_u64(r->buf + r->pos + 1);
        r->pos += 9;
        int sign = (int)(bits >> 63);
        int exp = (int)((bits >> 52) & 0x7FF) - 1023;
        uint64_t frac = (bits & 0x000FFFFFFFFFFFFFULL) | 0x0010000000000000ULL;
        int64_t val = 0;
        if (exp >= 0 && exp < 63) {
            if (exp >= 52) val = (int64_t)(frac << (exp - 52));
            else val = (int64_t)(frac >> (52 - exp));
            if (sign) val = -val;
        }
        *out = val;
        return 1;
    }
    return 0;
}

static inline int oc_r_skip(oc_reader_t *r) {
    if (r->pos >= r->len) return 0;
    uint8_t tag = r->buf[r->pos++];
    if (tag == OC_TAG_NIL || tag == OC_TAG_FALSE || tag == OC_TAG_TRUE) return 1;
    if (tag == OC_TAG_INT64 || tag == OC_TAG_DOUBLE) {
        if (r->pos + 8 > r->len) return 0;
        r->pos += 8;
        return 1;
    }
    if (tag == OC_TAG_USERDATA) {
        if (r->pos + 4 > r->len) return 0;
        r->pos += 4;
        return 1;
    }
    if (tag == OC_TAG_STRING || tag == OC_TAG_BYTES) {
        if (r->pos + 4 > r->len) return 0;
        uint32_t n = rd_u32(r->buf + r->pos);
        r->pos += 4;
        if (r->pos + n > r->len) return 0;
        r->pos += n;
        return 1;
    }
    if (tag == OC_TAG_MAP) {
        if (r->pos + 4 > r->len) return 0;
        uint32_t n = rd_u32(r->buf + r->pos);
        r->pos += 4;
        for (uint32_t i = 0; i < n; i++) {
            if (!oc_r_skip(r) || !oc_r_skip(r)) return 0;
        }
        return 1;
    }
    if (tag == OC_TAG_ARRAY) {
        if (r->pos + 4 > r->len) return 0;
        uint32_t n = rd_u32(r->buf + r->pos);
        r->pos += 4;
        for (uint32_t i = 0; i < n; i++) {
            if (!oc_r_skip(r)) return 0;
        }
        return 1;
    }
    return 0;
}

/* Format unsigned decimal integer into dst (returns length). */
static inline size_t k_u64_to_str(uint64_t v, char *dst) {
    char tmp[24];
    size_t n = 0;
    if (v == 0) {
        dst[0] = '0';
        dst[1] = '\0';
        return 1;
    }
    while (v > 0) {
        tmp[n++] = (char)('0' + (v % 10));
        v /= 10;
    }
    for (size_t i = 0; i < n; i++) dst[i] = tmp[n - 1 - i];
    dst[n] = '\0';
    return n;
}

#endif /* OC_SDK_H */
