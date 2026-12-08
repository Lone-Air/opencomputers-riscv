#include "../common/oc_sdk.h"
#include "distros.h"

/*
 * Mini-Linux Live CD Kernel for OpenComputers RISC-V (RV64IMAC + Zicsr).
 * Linked at OC_KERNEL_BASE (0x80004000) and booted directly by 'EEPROM (RISC-V BIOS)'.
 * Supports Tier 1/2/3 GPU, 192 KiB RAM, read-only Optical Drives, and powered Optical Burners
 * (CD/DVD/EVD + server ISO burning).
 */

#define MAX_OPT_DRIVES 8
#define MAX_FS_DEVS    12
#define SCRATCH_OFFSET 0x7400ULL /* 29 KiB past OC_KERNEL_BASE (strictly above <=28 KiB image+bss) */
#define STACK_GUARD    0x2000ULL /* 8 KiB stack safety margin */

static uint64_t g_ram_base;
static uint64_t g_ram_size;
static char g_boot_fs[64];
static char g_gpu[64];
static char g_screen[64];
static int g_has_gpu;

static int64_t g_w = 50;
static int64_t g_h = 16;
static int64_t g_col = 1;
static int64_t g_row = 1;

static uint32_t g_boot_drives;
static uint32_t g_boot_burners;
static uint8_t g_args[512];
static uint8_t g_out[2304];

/* Freestanding memcpy/memset in case compiler lowers aggregate copy/zero. */
void *memcpy(void *dst, const void *src, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    const uint8_t *s = (const uint8_t *)src;
    for (size_t i = 0; i < n; i++) d[i] = s[i];
    return dst;
}

void *memset(void *dst, int v, size_t n) {
    uint8_t *d = (uint8_t *)dst;
    uint8_t b = (uint8_t)v;
    for (size_t i = 0; i < n; i++) d[i] = b;
    return dst;
}

static inline uint64_t read_csr_misa(void) {
    uint64_t v;
    __asm__ volatile ("csrr %0, 0x301" : "=r"(v));
    return v;
}

static inline uint64_t read_csr_mcycle(void) {
    uint64_t v;
    __asm__ volatile ("csrr %0, 0xB00" : "=r"(v));
    return v;
}

static inline uint64_t read_csr_minstret(void) {
    uint64_t v;
    __asm__ volatile ("csrr %0, 0xB02" : "=r"(v));
    return v;
}

static inline uint64_t read_sp(void) {
    uint64_t v;
    __asm__ volatile ("mv %0, sp" : "=r"(v));
    return v;
}

/* Non-inlined SDK wrappers keep RV64 code size compact under -Oz. */
__attribute__((noinline))
static int64_t ml_invoke(
    const char *addr, const char *method,
    const void *args, size_t args_len,
    void *out, size_t out_cap)
{
    return oc_invoke(addr, method, args, args_len, out, out_cap);
}

__attribute__((noinline))
static void ml_w_i64(oc_writer_t *w, int64_t v) {
    oc_w_i64(w, v);
}

__attribute__((noinline))
static void ml_w_cstr(oc_writer_t *w, const char *s) {
    oc_w_cstr(w, s);
}

__attribute__((noinline))
static int ml_r_cstr(oc_reader_t *r, char *dst, size_t cap) {
    return oc_r_cstr(r, dst, cap);
}

__attribute__((noinline))
static int ml_r_int(oc_reader_t *r, int64_t *out) {
    return oc_r_int(r, out);
}

static int k_starts_with(const char *s, const char *pfx) {
    while (*pfx) {
        if (*s++ != *pfx++) return 0;
    }
    return 1;
}

static const char *k_skip_ws(const char *s) {
    while (*s == ' ' || *s == '\t') s++;
    return s;
}

static void k_copy_trimmed(char *dst, size_t cap, const char *src) {
    src = k_skip_ws(src);
    size_t n = 0;
    while (src[n] && n + 1 < cap) {
        dst[n] = src[n];
        n++;
    }
    while (n > 0 && (dst[n - 1] == ' ' || dst[n - 1] == '\t')) n--;
    dst[n] = '\0';
}

static uint64_t k_parse_u64(const char *s) {
    uint64_t v = 0;
    s = k_skip_ws(s);
    while (*s >= '0' && *s <= '9') {
        v = v * 10 + (uint64_t)(*s - '0');
        s++;
    }
    return v;
}

static size_t k_u64_hex(uint64_t v, char *dst, int width) {
    static const char hex[] = "0123456789abcdef";
    dst[0] = '0';
    dst[1] = 'x';
    for (int i = 0; i < width; i++) {
        int shift = (width - 1 - i) * 4;
        dst[2 + i] = hex[(v >> shift) & 0xF];
    }
    dst[2 + width] = '\0';
    return (size_t)(2 + width);
}

static void k_copy_cstr(char *dst, size_t cap, const char *src) {
    if (cap == 0) return;
    size_t i = 0;
    if (src) {
        while (src[i] && i + 1 < cap) {
            dst[i] = src[i];
            i++;
        }
    }
    dst[i] = '\0';
}

static int oc_r_bool(oc_reader_t *r, int *out) {
    int tag = oc_r_peek(r);
    if (tag == OC_TAG_TRUE) {
        r->pos++;
        *out = 1;
        return 1;
    }
    if (tag == OC_TAG_FALSE) {
        r->pos++;
        *out = 0;
        return 1;
    }
    return 0;
}

static void wr_u32_le(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xFF);
    p[1] = (uint8_t)((v >> 8) & 0xFF);
    p[2] = (uint8_t)((v >> 16) & 0xFF);
    p[3] = (uint8_t)((v >> 24) & 0xFF);
}

/* --- GPU & Console --- */

__attribute__((noinline))
static void gpu_set_fg(int64_t rgb) {
    if (!g_has_gpu) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    ml_w_i64(&w, rgb);
    ml_invoke(g_gpu, "setForeground", g_args, w.pos, g_out, 32);
}

static void gpu_set_bg(int64_t rgb) {
    if (!g_has_gpu) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    ml_w_i64(&w, rgb);
    ml_invoke(g_gpu, "setBackground", g_args, w.pos, g_out, 32);
}

static void gpu_fill(int64_t x, int64_t y, int64_t wl, int64_t hl, const char *ch) {
    if (!g_has_gpu) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 5);
    ml_w_i64(&w, x);
    ml_w_i64(&w, y);
    ml_w_i64(&w, wl);
    ml_w_i64(&w, hl);
    ml_w_cstr(&w, ch);
    ml_invoke(g_gpu, "fill", g_args, w.pos, g_out, 32);
}

__attribute__((noinline))
static void gpu_set_str(int64_t x, int64_t y, const char *s, size_t len) {
    if (!g_has_gpu || len == 0) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 3);
    ml_w_i64(&w, x);
    ml_w_i64(&w, y);
    oc_w_str(&w, s, (uint32_t)len);
    ml_invoke(g_gpu, "set", g_args, w.pos, g_out, 32);
}

static void con_scroll(void) {
    if (!g_has_gpu) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 6);
    ml_w_i64(&w, 1);
    ml_w_i64(&w, 2);
    ml_w_i64(&w, g_w);
    ml_w_i64(&w, g_h - 1);
    ml_w_i64(&w, 0);
    ml_w_i64(&w, -1);
    ml_invoke(g_gpu, "copy", g_args, w.pos, g_out, 32);
    gpu_fill(1, g_h, g_w, 1, " ");
}

static void con_clear(void) {
    gpu_set_bg(0x000000);
    gpu_fill(1, 1, g_w, g_h, " ");
    g_col = 1;
    g_row = 1;
}

__attribute__((noinline))
static void con_newline(void) {
    g_col = 1;
    g_row++;
    if (g_row > g_h) {
        con_scroll();
        g_row = g_h;
    }
}

__attribute__((noinline))
static void con_write(const char *s, size_t len) {
    char clean[164];
    size_t i = 0;
    while (i < len) {
        if (s[i] == '\r') {
            i++;
            continue;
        }
        if (s[i] == '\n') {
            con_newline();
            i++;
            continue;
        }
        size_t avail = (size_t)(g_w - g_col + 1);
        if (avail > sizeof(clean)) avail = sizeof(clean);
        size_t out_n = 0;
        while (i < len && out_n < avail && s[i] != '\n' && s[i] != '\r') {
            unsigned char c = (unsigned char)s[i++];
            if (c == '\t') {
                clean[out_n++] = ' ';
                if (out_n < avail) clean[out_n++] = ' ';
            } else if (c >= 32 && c <= 126) {
                clean[out_n++] = (char)c;
            } else {
                clean[out_n++] = '.';
            }
        }
        if (out_n > 0) {
            gpu_set_str(g_col, g_row, clean, out_n);
            g_col += (int64_t)out_n;
        }
        if (g_col > g_w) {
            con_newline();
        }
    }
}

__attribute__((noinline))
static void con_puts(const char *s) {
    con_write(s, k_strlen(s));
}

__attribute__((noinline))
static void con_println(const char *s) {
    con_puts(s);
    con_newline();
}

__attribute__((noinline))
static void con_put_u64(uint64_t v) {
    char buf[24];
    size_t n = k_u64_to_str(v, buf);
    con_write(buf, n);
}

static void con_put_u64_pad2(uint64_t v) {
    if (v < 10) con_puts("0");
    con_put_u64(v);
}

static void con_put_hex(uint64_t v, int width) {
    char buf[20];
    size_t n = k_u64_hex(v, buf, width);
    con_write(buf, n);
}

static void con_put_short_addr(const char *addr) {
    size_t n = k_strlen(addr);
    if (n > 8) n = 8;
    con_write(addr, n);
}

__attribute__((noinline))
static void con_put_size(uint64_t bytes, int verbose) {
    if (bytes >= 1000000000ULL) {
        if ((bytes & ((1ULL << 30) - 1ULL)) == 0) {
            con_put_u64(bytes >> 30);
        } else {
            uint64_t t = (bytes + 50000000ULL) / 100000000ULL;
            con_put_u64(t / 10ULL);
            if (t % 10ULL) {
                con_puts(".");
                con_put_u64(t % 10ULL);
            }
        }
        con_puts(verbose ? " GB" : "G");
    } else if (bytes >= (1ULL << 20)) {
        uint64_t t = (bytes * 10ULL + (1ULL << 19)) / (1ULL << 20);
        con_put_u64(t / 10ULL);
        if (t % 10ULL) {
            con_puts(".");
            con_put_u64(t % 10ULL);
        }
        con_puts(verbose ? " MB" : "M");
    } else if (bytes >= 1024ULL) {
        con_put_u64(bytes >> 10);
        con_puts(verbose ? " KB" : "K");
    } else {
        con_put_u64(bytes);
        con_puts(verbose ? " B" : "B");
    }
}

/* --- Scratch Memory Region --- */

static int get_scratch_region(uint64_t *start_out, uint64_t *len_out) {
    uint64_t start = OC_KERNEL_BASE + SCRATCH_OFFSET;
    uint64_t ram_end = g_ram_base + g_ram_size;
    uint64_t sp = read_sp();
    uint64_t top = (sp < ram_end) ? sp : ram_end;
    if (top <= start + STACK_GUARD) return 0;
    *start_out = start;
    *len_out = (top - STACK_GUARD) - start;
    return 1;
}

/* --- Filesystem Helpers --- */

static int fs_exists(const char *fs, const char *path) {
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    ml_w_cstr(&w, path);
    int64_t n = ml_invoke(fs, "exists", g_args, w.pos, g_out, 32);
    return (n >= 3 && g_out[2] == OC_TAG_TRUE);
}

static int fs_open_read(const char *fs, const char *path, int *is_ud, int32_t *ud, int64_t *ih) {
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 2);
    ml_w_cstr(&w, path);
    ml_w_cstr(&w, "r");
    int64_t n = ml_invoke(fs, "open", g_args, w.pos, g_out, 64);
    if (n < 3) return 0;

    oc_reader_t r;
    oc_r_init(&r, g_out, (size_t)n);
    int tag = oc_r_peek(&r);
    if (tag == OC_TAG_USERDATA && r.pos + 5 <= r.len) {
        *is_ud = 1;
        *ud = (int32_t)rd_u32(r.buf + r.pos + 1);
        *ih = 0;
        return 1;
    }
    if (tag == OC_TAG_INT64 || tag == OC_TAG_DOUBLE) {
        *is_ud = 0;
        *ud = 0;
        return ml_r_int(&r, ih);
    }
    return 0;
}

static void fs_close_handle(const char *fs, int is_ud, int32_t ud, int64_t ih) {
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    if (is_ud) oc_w_userdata(&w, ud);
    else ml_w_i64(&w, ih);
    ml_invoke(fs, "close", g_args, w.pos, g_out, 32);
    if (is_ud) oc_value_dispose(ud);
}

static int comp_get_str(const char *addr, const char *method, char *dst, size_t cap) {
    dst[0] = '\0';
    int64_t n = ml_invoke(addr, method, 0, 0, g_out, 256);
    if (n < 3) return 0;
    oc_reader_t r;
    oc_r_init(&r, g_out, (size_t)n);
    return ml_r_cstr(&r, dst, cap);
}

static int comp_get_bool(const char *addr, const char *method, int fallback) {
    int64_t n = ml_invoke(addr, method, 0, 0, g_out, 32);
    if (n < 3) return fallback;
    oc_reader_t r;
    oc_r_init(&r, g_out, (size_t)n);
    int v = fallback;
    oc_r_bool(&r, &v);
    return v;
}

static int64_t comp_get_i64(const char *addr, const char *method, int64_t fallback) {
    int64_t n = ml_invoke(addr, method, 0, 0, g_out, 32);
    if (n < 3) return fallback;
    oc_reader_t r;
    oc_r_init(&r, g_out, (size_t)n);
    int64_t v = fallback;
    ml_r_int(&r, &v);
    return v;
}

static int parse_bool_err(int64_t n, int *ok_out, char *err_buf, size_t err_cap) {
    err_buf[0] = '\0';
    *ok_out = 0;
    if (n < 0) {
        k_copy_cstr(err_buf, err_cap, "component invoke error");
        return 0;
    }
    if (n < 3) {
        k_copy_cstr(err_buf, err_cap, "empty response");
        return 0;
    }
    oc_reader_t r;
    uint16_t cnt = oc_r_init(&r, g_out, (size_t)n);
    if (cnt == 0) return 0;
    int b = 0;
    if (oc_r_bool(&r, &b)) {
        *ok_out = b;
        if (cnt >= 2) {
            ml_r_cstr(&r, err_buf, err_cap);
        }
        return 1;
    }
    if (oc_r_peek(&r) == OC_TAG_NIL) {
        r.pos++;
        if (cnt >= 2) ml_r_cstr(&r, err_buf, err_cap);
        return 1;
    }
    return 0;
}

/* --- Optical Drive & Burner Subsystem --- */

typedef struct {
    char addr[40];
    int is_burner;
    int empty;
    int read_only;
    int finalized;
    int burning;
    int64_t burn_pct;
    int64_t energy;
    int64_t energy_max;
    int64_t used;
    int64_t cap;
    char media[16];
    char label[48];
    char iso[64];
    char fs_addr[40];
} opt_drive_t;

static int is_media_rw(const char *m) {
    return k_streq(m, "cdrw") || k_streq(m, "dvdrw") || k_streq(m, "evdrw");
}

static int is_media_r(const char *m) {
    return k_streq(m, "cdr") || k_streq(m, "dvdr") || k_streq(m, "evdr");
}

static int list_components_by_type(const char *type, char addrs[][40], int max_items) {
    int64_t n = oc_component_list(type, k_strlen(type), 1, g_out, sizeof(g_out));
    if (n < 7 || g_out[2] != OC_TAG_MAP) return 0;
    uint32_t entries = rd_u32(g_out + 3);
    oc_reader_t r = { g_out, 7, (size_t)n };
    int count = 0;
    for (uint32_t i = 0; i < entries && count < max_items; i++) {
        char dummy[32];
        if (!ml_r_cstr(&r, addrs[count], 40)) break;
        if (!ml_r_cstr(&r, dummy, sizeof(dummy))) break;
        count++;
    }
    return count;
}

static int64_t comp_get_progress(const char *addr) {
    int64_t n = ml_invoke(addr, "getBurnProgress", 0, 0, g_out, 32);
    if (n < 3) return 0;
    oc_reader_t r;
    oc_r_init(&r, g_out, (size_t)n);
    if (oc_r_peek(&r) == OC_TAG_DOUBLE && r.pos + 9 <= r.len) {
        uint64_t bits = rd_u64(r.buf + r.pos + 1);
        int exp = (int)((bits >> 52) & 0x7FF) - 1023;
        if (exp < 0) {
            if (exp < -10) return 0;
            uint64_t frac = (bits & 0x000FFFFFFFFFFFFFULL) | 0x0010000000000000ULL;
            return (int64_t)((frac * 100ULL) >> (52 - exp));
        }
    }
    int64_t v = 0;
    ml_r_int(&r, &v);
    if (v < 0) v = 0;
    if (v > 100) v = 100;
    return v;
}

__attribute__((noinline))
static void query_optical_dev(const char *addr, int is_burner, opt_drive_t *d) {
    k_memset(d, 0, sizeof(*d));
    k_copy_cstr(d->addr, sizeof(d->addr), addr);
    d->is_burner = is_burner;
    d->empty = comp_get_bool(addr, "isEmpty", 0);
    comp_get_str(addr, "getMediaType", d->media, sizeof(d->media));
    comp_get_str(addr, "getLabel", d->label, sizeof(d->label));
    comp_get_str(addr, "getIsoName", d->iso, sizeof(d->iso));
    d->read_only = comp_get_bool(addr, "isReadOnly", 1);
    d->finalized = comp_get_bool(addr, "isFinalized", 0);
    d->used = comp_get_i64(addr, "getUsed", 0);
    d->cap = comp_get_i64(addr, "getCapacity", 0);
    comp_get_str(addr, "getFilesystemAddress", d->fs_addr, sizeof(d->fs_addr));
    if (!d->media[0] || k_streq(d->media, "none")) d->empty = 1;
    if (is_burner) {
        int64_t en = ml_invoke(addr, "getEnergy", 0, 0, g_out, 64);
        if (en >= 11) {
            oc_reader_t r;
            if (oc_r_init(&r, g_out, (size_t)en) >= 2) {
                ml_r_int(&r, &d->energy);
                ml_r_int(&r, &d->energy_max);
            }
        }
        d->burning = comp_get_bool(addr, "isBurning", 0);
        if (d->burning) d->burn_pct = comp_get_progress(addr);
    }
}

/*
 * Find an optical_burner for a write/burn/iso operation.
 * mode: 0 = burn, 1 = erase, 2 = finalize, 3 = isolist (any burner), 4 = burniso, 5 = burnclone
 */
__attribute__((noinline))
static int find_target_burner(int mode, char *out_addr) {
    char addrs[MAX_OPT_DRIVES][40];
    int n = list_components_by_type("optical_burner", addrs, MAX_OPT_DRIVES);
    if (n == 0) {
        char drv_addrs[MAX_OPT_DRIVES][40];
        if (list_components_by_type("optical_drive", drv_addrs, MAX_OPT_DRIVES) > 0) {
            con_println("No optical_burner found (optical_drive is read-only; attach a powered Optical Burner)");
        } else {
            con_println("Error: no optical_burner found (attach a powered Optical Burner).");
        }
        return 0;
    }

    if (mode == 3) {
        k_copy_cstr(out_addr, 40, addrs[0]);
        return 1;
    }

    int first_loaded = -1;
    int any_burning = 0;
    for (int i = 0; i < n; i++) {
        opt_drive_t d;
        query_optical_dev(addrs[i], 1, &d);
        if (d.empty) continue;
        if (first_loaded < 0) first_loaded = i;
        if (d.burning) {
            any_burning = 1;
            continue;
        }
        if ((mode == 0 || mode == 5) && !d.read_only) {
            k_copy_cstr(out_addr, 40, d.addr);
            return 1;
        }
        if (mode == 1 && is_media_rw(d.media)) {
            k_copy_cstr(out_addr, 40, d.addr);
            return 1;
        }
        if (mode == 2 && is_media_r(d.media) && !d.finalized) {
            k_copy_cstr(out_addr, 40, d.addr);
            return 1;
        }
        if (mode == 4 && (!d.read_only || is_media_rw(d.media))) {
            k_copy_cstr(out_addr, 40, d.addr);
            return 1;
        }
    }

    if (first_loaded < 0) {
        con_println("Error: no disc inserted in optical_burner.");
        return 0;
    }
    if (mode == 5) {
        con_println(any_burning
            ? "Error: optical_burner is busy burning."
            : "Error: no writable disc in optical_burner (disc is read-only).");
        return 0;
    }
    /* Fall back to loaded burner so optical_burner reports its exact reason (e.g. disc is read-only / busy). */
    k_copy_cstr(out_addr, 40, addrs[first_loaded]);
    return 1;
}

/* --- Built-in Shell Commands --- */

static void cmd_dmesg(int full) {
    gpu_set_fg(DISTRO_COLOR_PRIMARY);
    con_println(DISTRO_BANNER);
    gpu_set_fg(0xCCCCCC);

    con_puts("[    0.000000] CPU: RV64IMAC+Zicsr MISA=");
    con_put_hex(read_csr_misa(), 16);
    con_newline();

    con_puts("[    0.000000] Memory: ");
    con_put_u64(g_ram_size >> 10);
    con_puts("K @ ");
    con_put_hex(g_ram_base, 8);
    con_newline();

    con_puts("[    0.000000] Console: ");
    if (g_has_gpu) {
        con_puts("OC GPU ");
        con_put_u64((uint64_t)g_w);
        con_puts("x");
        con_put_u64((uint64_t)g_h);
    } else {
        con_puts("headless");
    }
    con_newline();

    con_puts("[    0.000000] VFS: root on ");
    if (g_boot_fs[0]) con_put_short_addr(g_boot_fs);
    else con_puts("(none)");
    con_puts(" (drives=");
    con_put_u64(g_boot_drives);
    con_puts(", burners=");
    con_put_u64(g_boot_burners);
    con_println(")");

    if (full) {
        oc_ret_t up = oc_ecall(SYS_UPTIME, 0, 0, 0, 0, 0, 0);
        uint64_t ms = (uint64_t)up.a0;
        con_puts("[");
        con_put_u64(ms / 1000);
        con_puts(".");
        uint64_t frac = ms % 1000;
        if (frac < 100) con_puts("0");
        if (frac < 10) con_puts("0");
        con_put_u64(frac);
        con_puts("] init: ");
        con_puts(DISTRO_NAME);
        con_puts(" ready (ret=");
        con_put_u64(read_csr_minstret());
        con_println(")");
    }
    gpu_set_fg(0xFFFFFF);
}

static void cmd_uname(const char *arg) {
    char opt[16];
    k_copy_trimmed(opt, sizeof(opt), arg);
    if (!opt[0] || k_streq(opt, "-s")) {
        con_println("Linux");
    } else if (k_streq(opt, "-r")) {
        con_println(DISTRO_KERNEL_VER);
    } else if (k_streq(opt, "-m")) {
        con_println("riscv64");
    } else if (k_streq(opt, "-n")) {
        con_println(DISTRO_HOST);
    } else if (k_streq(opt, "-a")) {
        con_puts("Linux " DISTRO_HOST " " DISTRO_KERNEL_VER " #1 RV64IMAC+Zicsr riscv64 " DISTRO_UNAME_OS);
        con_newline();
    } else {
        con_println("Usage: uname [-a|-s|-r|-n|-m]");
    }
}

static void cmd_free(void) {
    oc_ret_t mi = oc_ecall(SYS_MEMORY_INFO, 0, 0, 0, 0, 0, 0);
    oc_ret_t en = oc_ecall(SYS_ENERGY, 0, 0, 0, 0, 0, 0);
    uint64_t total = (mi.a0 > 0) ? (uint64_t)mi.a0 : g_ram_size;
    uint64_t resv = (OC_KERNEL_BASE - g_ram_base) + SCRATCH_OFFSET;
    uint64_t free_b = (total > resv) ? (total - resv) : 0;
    uint64_t s_start = 0, s_len = 0;
    int has_s = get_scratch_region(&s_start, &s_len);

    con_println("        total    used    free");
    con_puts("Mem:  ");
    con_put_u64(total >> 10);
    con_puts(" KiB  ");
    con_put_u64(resv >> 10);
    con_puts(" KiB  ");
    con_put_u64(free_b >> 10);
    con_println(" KiB");

    if (has_s) {
        con_puts("Scratch: ");
        con_put_u64(s_len >> 10);
        con_puts(" KiB @ ");
        con_put_hex(s_start, 8);
        con_newline();
    }
    con_puts("Energy:  ");
    con_put_u64((uint64_t)en.a0);
    con_puts(" / ");
    con_put_u64((uint64_t)en.a1);
    con_newline();
}

static void cmd_uptime(void) {
    oc_ret_t up = oc_ecall(SYS_UPTIME, 0, 0, 0, 0, 0, 0);
    uint64_t sec = (uint64_t)up.a0 / 1000;
    uint64_t hrs = sec / 3600;
    uint64_t mins = (sec % 3600) / 60;
    uint64_t secs = sec % 60;

    con_puts("up ");
    con_put_u64_pad2(hrs);
    con_puts(":");
    con_put_u64_pad2(mins);
    con_puts(":");
    con_put_u64_pad2(secs);
    con_puts(" (");
    con_put_u64(sec);
    con_puts("s), world=");
    con_put_u64((uint64_t)up.a1);
    con_newline();

    con_puts("insns=");
    con_put_u64(read_csr_minstret());
    con_puts(", cycles=");
    con_put_u64(read_csr_mcycle());
    con_newline();
}

__attribute__((noinline))
static void cmd_ls(const char *arg) {
    if (!g_boot_fs[0]) {
        con_println("ls: no boot filesystem");
        return;
    }
    char dir[96];
    k_copy_trimmed(dir, sizeof(dir), arg);
    if (!dir[0]) {
        dir[0] = '/';
        dir[1] = '\0';
    }

    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    ml_w_cstr(&w, dir);
    int64_t n = ml_invoke(g_boot_fs, "list", g_args, w.pos, g_out, sizeof(g_out));
    if (n < 7 || g_out[2] != OC_TAG_ARRAY) {
        con_puts("ls: cannot list ");
        con_println(dir);
        return;
    }
    uint32_t count = rd_u32(g_out + 3);
    oc_reader_t r = { g_out, 7, (size_t)n };
    for (uint32_t i = 0; i < count; i++) {
        char entry[96];
        if (!ml_r_cstr(&r, entry, sizeof(entry))) break;
        size_t el = k_strlen(entry);
        if (el > 0 && entry[el - 1] == '/') gpu_set_fg(DISTRO_COLOR_PRIMARY);
        con_puts("  ");
        con_println(entry);
        gpu_set_fg(0xFFFFFF);
    }
}

__attribute__((noinline))
static void cmd_cat(const char *arg) {
    if (!g_boot_fs[0]) {
        con_println("cat: no boot filesystem");
        return;
    }
    char path[96];
    k_copy_trimmed(path, sizeof(path), arg);
    if (!path[0]) {
        con_println("Usage: cat <file>");
        return;
    }

    int is_ud = 0;
    int32_t ud = 0;
    int64_t ih = 0;
    if (!fs_open_read(g_boot_fs, path, &is_ud, &ud, &ih)) {
        con_puts("cat: cannot open ");
        con_println(path);
        return;
    }

    int ends_nl = 1;
    oc_writer_t w;
    for (;;) {
        oc_w_init(&w, g_args, sizeof(g_args), 2);
        if (is_ud) oc_w_userdata(&w, ud);
        else ml_w_i64(&w, ih);
        ml_w_i64(&w, 1024);
        int64_t rn = ml_invoke(g_boot_fs, "read", g_args, w.pos, g_out, sizeof(g_out));
        if (rn < 3 || g_out[2] == OC_TAG_NIL) break;
        oc_reader_t r;
        oc_r_init(&r, g_out, (size_t)rn);
        const char *chunk = 0;
        uint32_t clen = 0;
        if (!oc_r_str_ptr(&r, &chunk, &clen) || clen == 0) break;
        con_write(chunk, clen);
        ends_nl = (chunk[clen - 1] == '\n');
    }

    fs_close_handle(g_boot_fs, is_ud, ud, ih);
    if (!ends_nl) con_newline();
}

__attribute__((noinline))
static void cmd_lsdev(void) {
    int64_t n = oc_component_list(0, 0, 0, g_out, sizeof(g_out));
    if (n < 7 || g_out[2] != OC_TAG_MAP) {
        con_println("(no components)");
        return;
    }
    uint32_t entries = rd_u32(g_out + 3);
    oc_reader_t r = { g_out, 7, (size_t)n };
    for (uint32_t i = 0; i < entries; i++) {
        char addr[48], type[24];
        if (!ml_r_cstr(&r, addr, sizeof(addr))) break;
        if (!ml_r_cstr(&r, type, sizeof(type))) break;
        con_puts("  ");
        con_puts(type);
        size_t tl = k_strlen(type);
        while (tl < 14) { con_puts(" "); tl++; }
        con_put_short_addr(addr);
        con_newline();
    }
}

static void print_opt_blk_row(const char *pfx, int idx, const opt_drive_t *d) {
    con_puts(pfx);
    con_put_u64((uint64_t)idx);
    con_puts("    ");
    if (d->empty) {
        con_println("empty  0B/0B      -  (no disc)");
        return;
    }
    con_puts(d->media);
    size_t ml = k_strlen(d->media);
    while (ml < 7) { con_puts(" "); ml++; }
    con_put_size(d->used > 0 ? (uint64_t)d->used : 0, 0);
    con_puts("/");
    con_put_size(d->cap > 0 ? (uint64_t)d->cap : 0, 0);
    con_puts(d->read_only ? " RO " : " RW ");
    if (d->label[0]) con_println(d->label);
    else if (d->iso[0]) con_println(d->iso);
    else con_println("-");
}

__attribute__((noinline))
static void cmd_lsblk(void) {
    char tmp_addr[48];
    tmp_addr[0] = '\0';
    int64_t tn = oc_ecall(SYS_TMP_ADDRESS, (uint64_t)(uintptr_t)tmp_addr, sizeof(tmp_addr) - 1, 0, 0, 0, 0).a0;
    if (tn > 0) tmp_addr[tn] = '\0';

    char fs_addrs[MAX_FS_DEVS][40];
    int fn = list_components_by_type("filesystem", fs_addrs, MAX_FS_DEVS);
    con_println("NAME   TYPE   USED/SIZE RO LABEL");
    for (int i = 0; i < fn; i++) {
        char label[32];
        comp_get_str(fs_addrs[i], "getLabel", label, sizeof(label));
        int ro = comp_get_bool(fs_addrs[i], "isReadOnly", 0);
        int64_t used = comp_get_i64(fs_addrs[i], "spaceUsed", 0);
        int64_t cap = comp_get_i64(fs_addrs[i], "spaceTotal", 0);

        con_puts("fs");
        con_put_u64((uint64_t)i);
        con_puts("    ");
        if (g_boot_fs[0] && k_streq(fs_addrs[i], g_boot_fs)) con_puts("boot   ");
        else if (tmp_addr[0] && k_streq(fs_addrs[i], tmp_addr)) con_puts("tmpfs  ");
        else con_puts("disk   ");

        con_put_size(used > 0 ? (uint64_t)used : 0, 0);
        con_puts("/");
        con_put_size(cap > 0 ? (uint64_t)cap : 0, 0);
        con_puts(ro ? " RO " : " RW ");
        con_println(label[0] ? label : "-");
    }

    char opt_addrs[MAX_OPT_DRIVES][40];
    int on = list_components_by_type("optical_drive", opt_addrs, MAX_OPT_DRIVES);
    for (int i = 0; i < on; i++) {
        opt_drive_t d;
        query_optical_dev(opt_addrs[i], 0, &d);
        print_opt_blk_row("sr", i, &d);
    }

    char brn_addrs[MAX_OPT_DRIVES][40];
    int bn = list_components_by_type("optical_burner", brn_addrs, MAX_OPT_DRIVES);
    for (int i = 0; i < bn; i++) {
        opt_drive_t d;
        query_optical_dev(brn_addrs[i], 1, &d);
        print_opt_blk_row("br", i, &d);
    }

    if (fn == 0 && on == 0 && bn == 0) con_println("(no storage devices)");
}

static void print_opt_info(const char *pfx, int idx, const opt_drive_t *d) {
    gpu_set_fg(DISTRO_COLOR_PRIMARY);
    con_puts(pfx);
    con_put_u64((uint64_t)idx);
    con_puts(" [");
    con_put_short_addr(d->addr);
    con_puts(d->is_burner ? "] optical_burner" : "] optical_drive (RO)");
    if (g_boot_fs[0] && d->fs_addr[0] && k_streq(d->fs_addr, g_boot_fs)) {
        con_puts(" (BOOT)");
    }
    con_newline();
    gpu_set_fg(0xFFFFFF);

    if (d->is_burner) {
        con_puts("  Power:  ");
        con_put_u64(d->energy > 0 ? (uint64_t)d->energy : 0);
        con_puts(" / ");
        con_put_u64(d->energy_max > 0 ? (uint64_t)d->energy_max : 0);
        con_puts(" OC  State: ");
        if (d->burning) {
            con_puts("Burning ");
            con_put_u64(d->burn_pct > 0 ? (uint64_t)d->burn_pct : 0);
            con_println("%");
        } else {
            con_println("Idle");
        }
    }

    if (d->empty) {
        con_println("  Status: Empty (no disc)");
        return;
    }
    con_puts("  Media:  ");
    con_puts(d->media);
    con_puts("  Label: ");
    con_println(d->label[0] ? d->label : "(none)");

    if (d->iso[0]) {
        con_puts("  ISO:    ");
        con_println(d->iso);
    }

    con_puts("  Mode:   ");
    con_puts(d->read_only ? "Read-Only" : "Writable");
    con_puts("  Finalized: ");
    con_println(d->finalized ? "yes" : "no");

    con_puts("  Space:  ");
    con_put_size(d->used > 0 ? (uint64_t)d->used : 0, 1);
    con_puts(" / ");
    con_put_size(d->cap > 0 ? (uint64_t)d->cap : 0, 1);
    con_newline();
}

__attribute__((noinline))
static void cmd_cdinfo(void) {
    char drv_addrs[MAX_OPT_DRIVES][40];
    int nd = list_components_by_type("optical_drive", drv_addrs, MAX_OPT_DRIVES);
    char brn_addrs[MAX_OPT_DRIVES][40];
    int nb = list_components_by_type("optical_burner", brn_addrs, MAX_OPT_DRIVES);
    if (nd == 0 && nb == 0) {
        con_println("cdinfo: no optical_drive or optical_burner connected.");
        return;
    }

    for (int i = 0; i < nd; i++) {
        opt_drive_t d;
        query_optical_dev(drv_addrs[i], 0, &d);
        print_opt_info("sr", i, &d);
    }
    for (int i = 0; i < nb; i++) {
        opt_drive_t d;
        query_optical_dev(brn_addrs[i], 1, &d);
        print_opt_info("br", i, &d);
    }
}

static void print_iso_row(const char *name, int64_t size) {
    con_puts("  ");
    con_puts(name);
    size_t nl = k_strlen(name);
    while (nl < 22) { con_puts(" "); nl++; }
    if (size >= 0) {
        con_puts(" ");
        con_put_size((uint64_t)size, 1);
    }
    con_newline();
}

__attribute__((noinline))
static void cmd_isolist(void) {
    char burner[40];
    if (!find_target_burner(3, burner)) return;

    int64_t n = ml_invoke(burner, "listServerIsos", 0, 0, g_out, sizeof(g_out));
    if (n < 7) {
        con_println("isolist: failed to query server ISOs.");
        return;
    }
    oc_reader_t r;
    oc_r_init(&r, g_out, (size_t)n);
    int tag = oc_r_peek(&r);
    if (tag != OC_TAG_MAP && tag != OC_TAG_ARRAY) {
        con_println("isolist: unexpected response.");
        return;
    }
    r.pos++;
    if (r.pos + 4 > r.len) {
        con_println("isolist: truncated response.");
        return;
    }
    uint32_t count = rd_u32(r.buf + r.pos);
    r.pos += 4;

    if (count == 0) {
        con_println("No server ISO images found (config/ocriscv/isos/).");
        return;
    }

    gpu_set_fg(DISTRO_COLOR_PRIMARY);
    con_puts("Server ISOs [");
    con_put_short_addr(burner);
    con_println("]:");
    gpu_set_fg(0xFFFFFF);

    uint32_t shown = 0;
    if (tag == OC_TAG_MAP) {
        for (uint32_t i = 0; i < count; i++) {
            char name[64];
            if (!ml_r_cstr(&r, name, sizeof(name))) break;
            int64_t sz = -1;
            if (!ml_r_int(&r, &sz)) {
                if (!oc_r_skip(&r)) break;
            }
            print_iso_row(name, sz);
            shown++;
        }
    } else {
        for (uint32_t i = 0; i < count; i++) {
            int etag = oc_r_peek(&r);
            if (etag == OC_TAG_MAP) {
                r.pos++;
                if (r.pos + 4 > r.len) break;
                uint32_t kvs = rd_u32(r.buf + r.pos);
                r.pos += 4;
                char name[64];
                name[0] = '\0';
                int64_t sz = -1;
                for (uint32_t k = 0; k < kvs; k++) {
                    char key[24];
                    if (!ml_r_cstr(&r, key, sizeof(key))) break;
                    if (k_streq(key, "name")) {
                        if (!ml_r_cstr(&r, name, sizeof(name))) {
                            if (!oc_r_skip(&r)) break;
                        }
                    } else if (k_streq(key, "size") || k_streq(key, "sizeBytes")) {
                        if (!ml_r_int(&r, &sz)) {
                            if (!oc_r_skip(&r)) break;
                        }
                    } else {
                        if (!oc_r_skip(&r)) break;
                    }
                }
                if (name[0]) {
                    print_iso_row(name, sz);
                    shown++;
                }
            } else if (etag == OC_TAG_STRING || etag == OC_TAG_BYTES) {
                char name[64];
                if (!ml_r_cstr(&r, name, sizeof(name))) break;
                print_iso_row(name, -1);
                shown++;
            } else {
                if (!oc_r_skip(&r)) break;
            }
        }
    }
    if (shown == 0) {
        con_println("No server ISO images found (config/ocriscv/isos/).");
    }
}

__attribute__((noinline))
static void cmd_burniso(const char *arg) {
    char iso[96];
    k_copy_trimmed(iso, sizeof(iso), arg);
    if (!iso[0]) {
        con_println("Usage: burniso <filename>");
        return;
    }

    char burner[40];
    if (!find_target_burner(4, burner)) return;

    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    ml_w_cstr(&w, iso);
    int64_t n = ml_invoke(burner, "burnServerIso", g_args, w.pos, g_out, sizeof(g_out));

    int ok = 0;
    char msg[96];
    parse_bool_err(n, &ok, msg, sizeof(msg));
    if (ok) {
        gpu_set_fg(DISTRO_COLOR_PRIMARY);
        con_puts("Burning ISO ");
        con_puts(iso);
        con_puts(" [");
        con_put_short_addr(burner);
        con_puts("]");
        if (msg[0]) {
            con_puts(": ");
            con_puts(msg);
        }
        con_newline();
        gpu_set_fg(0xFFFFFF);
        con_println("Run 'cdinfo' to check burn progress.");
    } else {
        con_puts("burniso: failed: ");
        con_println(msg[0] ? msg : "unknown error");
    }
}

__attribute__((noinline))
static void cmd_burn(const char *arg) {
    arg = k_skip_ws(arg);
    if (!*arg) {
        con_println("Usage: burn <path> <text>");
        return;
    }

    char path[96];
    size_t pl = 0;
    while (arg[pl] && arg[pl] != ' ' && arg[pl] != '\t' && pl + 1 < sizeof(path)) {
        path[pl] = arg[pl];
        pl++;
    }
    path[pl] = '\0';

    const char *text = k_skip_ws(arg + pl);
    if (!path[0] || !*text) {
        con_println("Usage: burn <path> <text>");
        return;
    }

    char drive[40];
    if (!find_target_burner(0, drive)) return;

    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 2);
    ml_w_cstr(&w, path);
    ml_w_cstr(&w, text);
    int64_t n = ml_invoke(drive, "burnFile", g_args, w.pos, g_out, sizeof(g_out));

    int ok = 0;
    char err[96];
    parse_bool_err(n, &ok, err, sizeof(err));
    if (ok) {
        gpu_set_fg(DISTRO_COLOR_PRIMARY);
        con_puts("Burned ");
        con_put_u64(k_strlen(text));
        con_puts(" B -> ");
        con_puts(path);
        con_puts(" [");
        con_put_short_addr(drive);
        con_println("]");
        gpu_set_fg(0xFFFFFF);
    } else {
        con_puts("burn: failed: ");
        con_println(err[0] ? err : "unknown error");
    }
}

static int burn_clone_file(const char *drive, const char *path, uint8_t *scratch, size_t scratch_cap, size_t *out_bytes) {
    int is_ud = 0;
    int32_t ud = 0;
    int64_t ih = 0;
    if (!fs_open_read(g_boot_fs, path, &is_ud, &ud, &ih)) {
        con_puts("  [SKIP] ");
        con_println(path);
        return 0;
    }

    size_t plen = k_strlen(path);
    /* Build oc_invoke tuple in-place: u16(2) + STRING(path) + BYTES(data) */
    size_t hdr = 2 + 5 + plen + 5;
    if (hdr >= scratch_cap) {
        fs_close_handle(g_boot_fs, is_ud, ud, ih);
        con_println("  [ERR] scratch too small");
        return -1;
    }

    scratch[0] = 2;
    scratch[1] = 0;
    scratch[2] = OC_TAG_STRING;
    wr_u32_le(scratch + 3, (uint32_t)plen);
    k_memcpy(scratch + 7, path, plen);
    size_t btag_off = 7 + plen;
    scratch[btag_off] = OC_TAG_BYTES;
    size_t blen_off = btag_off + 1;
    size_t data_off = blen_off + 4;
    size_t max_data = scratch_cap - data_off;

    size_t total = 0;
    int overflow = 0;
    oc_writer_t w;
    for (;;) {
        oc_w_init(&w, g_args, sizeof(g_args), 2);
        if (is_ud) oc_w_userdata(&w, ud);
        else ml_w_i64(&w, ih);
        ml_w_i64(&w, 2048);
        int64_t rn = ml_invoke(g_boot_fs, "read", g_args, w.pos, g_out, sizeof(g_out));
        if (rn < 3 || g_out[2] == OC_TAG_NIL) break;
        oc_reader_t r;
        oc_r_init(&r, g_out, (size_t)rn);
        const char *chunk = 0;
        uint32_t clen = 0;
        if (!oc_r_str_ptr(&r, &chunk, &clen) || clen == 0) break;
        if (total + clen > max_data) {
            overflow = 1;
            break;
        }
        k_memcpy(scratch + data_off + total, chunk, clen);
        total += clen;
    }
    fs_close_handle(g_boot_fs, is_ud, ud, ih);

    if (overflow) {
        con_puts("  [ERR] too large: ");
        con_println(path);
        return -1;
    }

    wr_u32_le(scratch + blen_off, (uint32_t)total);
    int64_t bn = ml_invoke(drive, "burnFile", scratch, data_off + total, g_out, sizeof(g_out));
    int ok = 0;
    char err[96];
    parse_bool_err(bn, &ok, err, sizeof(err));
    if (!ok) {
        con_puts("  [ERR] ");
        con_puts(path);
        con_puts(": ");
        con_println(err[0] ? err : "burnFile failed");
        return -1;
    }

    con_puts("  [OK] ");
    con_puts(path);
    con_puts(" (");
    con_put_u64(total);
    con_println(" B)");
    *out_bytes += total;
    return 1;
}

__attribute__((noinline))
static void cmd_burnclone(void) {
    if (!g_boot_fs[0]) {
        con_println("burnclone: no boot filesystem.");
        return;
    }
    char drive[40];
    if (!find_target_burner(5, drive)) return;

    uint64_t s_start = 0, s_len = 0;
    if (!get_scratch_region(&s_start, &s_len) || s_len < 32768) {
        con_println("burnclone: insufficient free RAM (need >=192 KiB).");
        return;
    }

    static const char *const req_files[4] = {
        "/boot/kernel.bin",
        "/etc/os-release",
        "/etc/motd",
        "/README.txt"
    };
    static const char *const opt_files[4] = {
        "/etc/hostname",
        "/etc/passwd",
        "/etc/fstab",
        "/etc/debian_version"
    };

    con_puts("Cloning " DISTRO_SHORT " -> [");
    con_put_short_addr(drive);
    con_println("]...");

    uint8_t *scratch = (uint8_t *)(uintptr_t)s_start;
    size_t total_bytes = 0;
    int files_ok = 0;

    for (int i = 0; i < 4; i++) {
        int rc = burn_clone_file(drive, req_files[i], scratch, (size_t)s_len, &total_bytes);
        if (rc < 0) return;
        if (rc > 0) files_ok++;
    }
    for (int i = 0; i < 4; i++) {
        if (!fs_exists(g_boot_fs, opt_files[i])) continue;
        int rc = burn_clone_file(drive, opt_files[i], scratch, (size_t)s_len, &total_bytes);
        if (rc < 0) return;
        if (rc > 0) files_ok++;
    }

    /* Set a friendly disc label (best-effort). */
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    ml_w_cstr(&w, DISTRO_LABEL);
    ml_invoke(drive, "setLabel", g_args, w.pos, g_out, 32);

    gpu_set_fg(DISTRO_COLOR_PRIMARY);
    con_puts("Clone complete: ");
    con_put_u64((uint64_t)files_ok);
    con_puts(" files, ");
    con_put_u64(total_bytes);
    con_println(" B. Bootable!");
    gpu_set_fg(0xFFFFFF);
    oc_beep(1568, 90);
}

static void cmd_erase(void) {
    char drive[40];
    if (!find_target_burner(1, drive)) return;

    int64_t n = ml_invoke(drive, "erase", 0, 0, g_out, sizeof(g_out));
    int ok = 0;
    char err[96];
    parse_bool_err(n, &ok, err, sizeof(err));
    if (ok) {
        gpu_set_fg(DISTRO_COLOR_PRIMARY);
        con_puts("Erased RW disc in [");
        con_put_short_addr(drive);
        con_println("].");
        gpu_set_fg(0xFFFFFF);
    } else {
        con_puts("erase: failed: ");
        con_println(err[0] ? err : "unknown error");
    }
}

static void cmd_finalize(void) {
    char drive[40];
    if (!find_target_burner(2, drive)) return;

    int64_t n = ml_invoke(drive, "finalizeDisc", 0, 0, g_out, sizeof(g_out));
    int ok = 0;
    char err[96];
    parse_bool_err(n, &ok, err, sizeof(err));
    if (ok) {
        gpu_set_fg(DISTRO_COLOR_PRIMARY);
        con_puts("Finalized disc in [");
        con_put_short_addr(drive);
        con_println("] (now read-only).");
        gpu_set_fg(0xFFFFFF);
    } else {
        con_puts("finalize: failed: ");
        con_println(err[0] ? err : "unknown error");
    }
}

__attribute__((noinline))
static void cmd_eject(const char *arg) {
    char drv_addrs[MAX_OPT_DRIVES][40];
    int nd = list_components_by_type("optical_drive", drv_addrs, MAX_OPT_DRIVES);
    char brn_addrs[MAX_OPT_DRIVES][40];
    int nb = list_components_by_type("optical_burner", brn_addrs, MAX_OPT_DRIVES);
    if (nd == 0 && nb == 0) {
        con_println("eject: no optical_drive or optical_burner connected.");
        return;
    }

    const char *target_addr = 0;
    const char *target_pfx = "sr";
    int target_idx = 0;

    arg = k_skip_ws(arg);
    if (k_starts_with(arg, "br") && arg[2] >= '0' && arg[2] <= '9') {
        int idx = (int)k_parse_u64(arg + 2);
        if (idx >= 0 && idx < nb) {
            target_addr = brn_addrs[idx];
            target_pfx = "br";
            target_idx = idx;
        } else {
            con_println("eject: invalid burner index.");
            return;
        }
    } else if (k_starts_with(arg, "sr") && arg[2] >= '0' && arg[2] <= '9') {
        int idx = (int)k_parse_u64(arg + 2);
        if (idx >= 0 && idx < nd) {
            target_addr = drv_addrs[idx];
            target_pfx = "sr";
            target_idx = idx;
        } else {
            con_println("eject: invalid drive index.");
            return;
        }
    } else if (*arg >= '0' && *arg <= '9') {
        int idx = (int)k_parse_u64(arg);
        if (idx >= 0 && idx < nd) {
            target_addr = drv_addrs[idx];
            target_pfx = "sr";
            target_idx = idx;
        } else if (idx >= nd && idx < nd + nb) {
            target_addr = brn_addrs[idx - nd];
            target_pfx = "br";
            target_idx = idx - nd;
        } else {
            con_println("eject: invalid device index.");
            return;
        }
    } else if (*arg) {
        con_println("Usage: eject [srN|brN|idx]");
        return;
    } else {
        const char *fallback_addr = 0;
        const char *fallback_pfx = "br";
        int fallback_idx = 0;
        /* Prefer non-boot loaded optical_burner first, then non-boot optical_drive. */
        for (int i = 0; i < nb && !target_addr; i++) {
            opt_drive_t d;
            query_optical_dev(brn_addrs[i], 1, &d);
            if (d.empty) continue;
            if (!fallback_addr) { fallback_addr = brn_addrs[i]; fallback_pfx = "br"; fallback_idx = i; }
            if (!g_boot_fs[0] || !d.fs_addr[0] || !k_streq(d.fs_addr, g_boot_fs)) {
                target_addr = brn_addrs[i];
                target_pfx = "br";
                target_idx = i;
            }
        }
        for (int i = 0; i < nd && !target_addr; i++) {
            opt_drive_t d;
            query_optical_dev(drv_addrs[i], 0, &d);
            if (d.empty) continue;
            if (!fallback_addr) { fallback_addr = drv_addrs[i]; fallback_pfx = "sr"; fallback_idx = i; }
            if (!g_boot_fs[0] || !d.fs_addr[0] || !k_streq(d.fs_addr, g_boot_fs)) {
                target_addr = drv_addrs[i];
                target_pfx = "sr";
                target_idx = i;
            }
        }
        if (!target_addr) {
            target_addr = fallback_addr;
            target_pfx = fallback_pfx;
            target_idx = fallback_idx;
        }
    }

    if (!target_addr) {
        con_println("eject: all optical drives and burners are empty.");
        return;
    }

    int64_t rn = ml_invoke(target_addr, "eject", 0, 0, g_out, sizeof(g_out));
    int ok = 0;
    char err[96];
    parse_bool_err(rn, &ok, err, sizeof(err));
    if (ok) {
        con_puts("Ejected disc from ");
        con_puts(target_pfx);
        con_put_u64((uint64_t)target_idx);
        con_puts(" [");
        con_put_short_addr(target_addr);
        con_println("].");
    } else {
        con_puts("eject: failed: ");
        con_println(err[0] ? err : "drive empty");
    }
}

__attribute__((noinline))
static void cmd_neofetch(void) {
    oc_ret_t up = oc_ecall(SYS_UPTIME, 0, 0, 0, 0, 0, 0);
    uint64_t misa = read_csr_misa();
    char addrs[MAX_OPT_DRIVES][40];
    int ndrv = list_components_by_type("optical_drive", addrs, MAX_OPT_DRIVES);
    int nbrn = list_components_by_type("optical_burner", addrs, MAX_OPT_DRIVES);

    for (int i = 0; i < 7; i++) {
        gpu_set_fg(DISTRO_COLOR_PRIMARY);
        con_puts(DISTRO_LOGO[i]);
        gpu_set_fg(DISTRO_COLOR_ACCENT);
        switch (i) {
            case 0:
                con_puts(DISTRO_NAME);
                break;
            case 1:
                con_puts("Kernel: ");
                gpu_set_fg(0xFFFFFF);
                con_puts(DISTRO_KERNEL_VER);
                break;
            case 2:
                con_puts("Arch:   ");
                gpu_set_fg(0xFFFFFF);
                con_puts("RV64IMAC+Zicsr");
                break;
            case 3:
                con_puts("MISA:   ");
                gpu_set_fg(0xFFFFFF);
                con_put_hex(misa, 16);
                break;
            case 4:
                con_puts("RAM:    ");
                gpu_set_fg(0xFFFFFF);
                con_put_u64(g_ram_size >> 10);
                con_puts(" KiB");
                break;
            case 5:
                con_puts("Uptime: ");
                gpu_set_fg(0xFFFFFF);
                con_put_u64((uint64_t)up.a0 / 1000);
                con_puts("s");
                break;
            case 6:
                con_puts("GPU:    ");
                gpu_set_fg(0xFFFFFF);
                con_put_u64((uint64_t)g_w);
                con_puts("x");
                con_put_u64((uint64_t)g_h);
                con_puts("  CD:");
                con_put_u64((uint64_t)ndrv);
                con_puts(" BR:");
                con_put_u64((uint64_t)nbrn);
                break;
            default:
                break;
        }
        con_newline();
    }
    gpu_set_fg(0xFFFFFF);
}

__attribute__((noinline))
static void cmd_memtest(void) {
    uint64_t s_start = 0, s_len = 0;
    if (!get_scratch_region(&s_start, &s_len) || s_len < 1024) {
        con_println("memtest: insufficient scratch RAM.");
        return;
    }
    uint64_t test_bytes = (s_len > 32768ULL) ? 32768ULL : (s_len & ~7ULL);
    size_t words = (size_t)(test_bytes / 8ULL);
    volatile uint64_t *buf = (volatile uint64_t *)(uintptr_t)s_start;

    con_puts("memtest: ");
    con_put_u64(test_bytes >> 10);
    con_puts(" KiB @ ");
    con_put_hex(s_start, 8);
    con_puts("..");
    con_put_hex(s_start + test_bytes, 8);
    con_newline();

    uint64_t c0 = read_csr_mcycle();
    uint64_t errs = 0;

    static const uint64_t pats[2] = { 0x55AA55AA55AA55AAULL, 0xAA55AA55AA55AA55ULL };
    for (int p = 0; p < 2; p++) {
        uint64_t pat = pats[p];
        for (size_t i = 0; i < words; i++) buf[i] = pat;
        for (size_t i = 0; i < words; i++) {
            if (buf[i] != pat) errs++;
        }
    }
    for (size_t i = 0; i < words; i++) {
        buf[i] = (uint64_t)(uintptr_t)&buf[i] ^ 0xA5A5A5A55A5A5A5AULL;
    }
    for (size_t i = 0; i < words; i++) {
        uint64_t expect = (uint64_t)(uintptr_t)&buf[i] ^ 0xA5A5A5A55A5A5A5AULL;
        if (buf[i] != expect) errs++;
    }
    for (size_t i = 0; i < words; i++) buf[i] = 0;

    uint64_t cyc = read_csr_mcycle() - c0;
    gpu_set_fg(errs == 0 ? DISTRO_COLOR_PRIMARY : 0xFF5555);
    con_puts(errs == 0 ? "PASS: " : "FAIL: ");
    gpu_set_fg(0xFFFFFF);
    con_put_u64(errs);
    con_puts(" errors, 3 passes (");
    con_put_u64(cyc);
    con_println(" cycles)");
}

static void cmd_help(void) {
    gpu_set_fg(DISTRO_COLOR_PRIMARY);
    con_println(DISTRO_SHORT " commands:");
    gpu_set_fg(0xFFFFFF);
    con_println("  help, clear, echo <txt>, beep [hz]");
    con_println("  uname [-a], dmesg, free, uptime");
    con_println("  ls [dir], cat <file>, lsblk, lsdev");
    con_println("  neofetch, memtest, reboot, poweroff");
    gpu_set_fg(DISTRO_COLOR_ACCENT);
    con_println("Optical drive / burner:");
    gpu_set_fg(0xFFFFFF);
    con_println("  cdinfo             Drives & burners");
    con_println("  isolist            List server ISOs");
    con_println("  burniso <file>     Burn server ISO");
    con_println("  burn <path> <txt>  Burn file to disc");
    con_println("  burnclone          Clone Live CD");
    con_println("  erase              Erase RW disc");
    con_println("  finalize           Lock -R disc RO");
    con_println("  eject [dev]        Eject disc");
}

/* --- Line Input & Command Dispatch --- */

static size_t con_readline(char *buf, size_t max_len) {
    size_t len = 0;
    buf[0] = '\0';
    gpu_set_str(g_col, g_row, "_", 1);

    uint8_t sig[256];
    for (;;) {
        int64_t sn = oc_pull_signal(-1, sig, sizeof(sig));
        if (sn < 3) continue;

        oc_reader_t r;
        uint16_t cnt = oc_r_init(&r, sig, (size_t)sn);
        if (cnt < 4) continue;

        char sname[32];
        if (!ml_r_cstr(&r, sname, sizeof(sname))) continue;
        if (!k_streq(sname, "key_down")) continue;

        if (!oc_r_skip(&r)) continue;

        int64_t ch = 0, code = 0;
        if (!ml_r_int(&r, &ch)) continue;
        if (!ml_r_int(&r, &code)) continue;

        if (ch == 13 || ch == 10 || code == 28) {
            gpu_set_str(g_col, g_row, " ", 1);
            con_newline();
            buf[len] = '\0';
            return len;
        }
        if (ch == 8 || code == 14) {
            if (len > 0) {
                gpu_set_str(g_col, g_row, " ", 1);
                len--;
                if (g_col > 1) {
                    g_col--;
                } else if (g_row > 1) {
                    g_row--;
                    g_col = g_w;
                }
                gpu_set_str(g_col, g_row, "_", 1);
            }
            continue;
        }
        if (ch == 12) {
            con_clear();
            gpu_set_fg(DISTRO_COLOR_PRIMARY);
            con_puts(DISTRO_PROMPT);
            gpu_set_fg(0xFFFFFF);
            con_write(buf, len);
            gpu_set_str(g_col, g_row, "_", 1);
            continue;
        }
        if (ch >= 32 && ch <= 126 && len + 1 < max_len) {
            char c = (char)ch;
            buf[len++] = c;
            gpu_set_str(g_col, g_row, &c, 1);
            g_col++;
            if (g_col > g_w) con_newline();
            gpu_set_str(g_col, g_row, "_", 1);
        }
    }
}

__attribute__((noinline))
static void dispatch_cmd(const char *line) {
    line = k_skip_ws(line);
    if (!*line) return;

    if (k_streq(line, "help") || k_streq(line, "?")) {
        cmd_help();
    } else if (k_streq(line, "uname")) {
        cmd_uname("");
    } else if (k_starts_with(line, "uname ")) {
        cmd_uname(line + 6);
    } else if (k_streq(line, "dmesg")) {
        cmd_dmesg(1);
    } else if (k_streq(line, "free")) {
        cmd_free();
    } else if (k_streq(line, "uptime")) {
        cmd_uptime();
    } else if (k_streq(line, "ls")) {
        cmd_ls("/");
    } else if (k_starts_with(line, "ls ")) {
        cmd_ls(line + 3);
    } else if (k_streq(line, "cat")) {
        cmd_cat("");
    } else if (k_starts_with(line, "cat ")) {
        cmd_cat(line + 4);
    } else if (k_streq(line, "lsblk")) {
        cmd_lsblk();
    } else if (k_streq(line, "lsdev")) {
        cmd_lsdev();
    } else if (k_streq(line, "cdinfo")) {
        cmd_cdinfo();
    } else if (k_streq(line, "isolist")) {
        cmd_isolist();
    } else if (k_streq(line, "burniso")) {
        cmd_burniso("");
    } else if (k_starts_with(line, "burniso ")) {
        cmd_burniso(line + 8);
    } else if (k_streq(line, "burn")) {
        cmd_burn("");
    } else if (k_starts_with(line, "burn ")) {
        cmd_burn(line + 5);
    } else if (k_streq(line, "burnclone")) {
        cmd_burnclone();
    } else if (k_streq(line, "erase")) {
        cmd_erase();
    } else if (k_streq(line, "finalize")) {
        cmd_finalize();
    } else if (k_streq(line, "eject")) {
        cmd_eject("");
    } else if (k_starts_with(line, "eject ")) {
        cmd_eject(line + 6);
    } else if (k_streq(line, "neofetch")) {
        cmd_neofetch();
    } else if (k_streq(line, "memtest")) {
        cmd_memtest();
    } else if (k_streq(line, "clear")) {
        con_clear();
    } else if (k_streq(line, "echo")) {
        con_newline();
    } else if (k_starts_with(line, "echo ")) {
        con_println(line + 5);
    } else if (k_streq(line, "beep")) {
        oc_beep(880, 120);
    } else if (k_starts_with(line, "beep ")) {
        uint64_t freq = k_parse_u64(line + 5);
        if (freq < 20) freq = 880;
        if (freq > 2000) freq = 2000;
        oc_beep((uint16_t)freq, 120);
    } else if (k_streq(line, "reboot")) {
        con_println("Rebooting...");
        oc_shutdown(1);
    } else if (k_streq(line, "poweroff") || k_streq(line, "shutdown") || k_streq(line, "halt")) {
        con_println("System halted.");
        oc_shutdown(0);
    } else {
        con_puts("sh: ");
        con_puts(line);
        con_println(": not found (type 'help')");
    }
}

__attribute__((section(".text.start")))
void _start(uint64_t ram_base, uint64_t ram_size, const char *boot_fs, const char *gpu, const char *screen) {
    g_ram_base = ram_base;
    g_ram_size = ram_size;
    g_boot_fs[0] = g_gpu[0] = g_screen[0] = '\0';
    g_has_gpu = 0;

    if (boot_fs && boot_fs[0]) k_copy_cstr(g_boot_fs, sizeof(g_boot_fs), boot_fs);
    if (gpu && gpu[0] && screen && screen[0]) {
        k_copy_cstr(g_gpu, sizeof(g_gpu), gpu);
        k_copy_cstr(g_screen, sizeof(g_screen), screen);
        g_has_gpu = 1;
    }

    if (g_has_gpu) {
        int64_t rn = ml_invoke(g_gpu, "getResolution", 0, 0, g_out, 64);
        if (rn >= 11) {
            oc_reader_t r;
            if (oc_r_init(&r, g_out, (size_t)rn) >= 2) {
                int64_t w = 50, h = 16;
                if (ml_r_int(&r, &w) && ml_r_int(&r, &h) && w >= 16 && h >= 8) {
                    g_w = w;
                    g_h = h;
                }
            }
        }
    }

    char drives[MAX_OPT_DRIVES][40];
    g_boot_drives = (uint32_t)list_components_by_type("optical_drive", drives, MAX_OPT_DRIVES);
    g_boot_burners = (uint32_t)list_components_by_type("optical_burner", drives, MAX_OPT_DRIVES);

    if (g_has_gpu) {
        con_clear();
        cmd_dmesg(0);
        con_newline();
        if (g_boot_fs[0] && fs_exists(g_boot_fs, "/etc/motd")) {
            cmd_cat("/etc/motd");
        }
    }

    oc_beep(DISTRO_BEEP_FREQ, 75);

    char line[160];
    for (;;) {
        gpu_set_fg(DISTRO_COLOR_PRIMARY);
        con_puts(DISTRO_PROMPT);
        gpu_set_fg(0xFFFFFF);
        con_readline(line, sizeof(line));
        dispatch_cmd(line);
    }
}
