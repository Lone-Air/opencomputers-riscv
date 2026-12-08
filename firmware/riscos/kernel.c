#include "../common/oc_sdk.h"

/*
 * RiscOS v1.0 - Default freestanding RV64IMAC + Zicsr operating system for OpenComputers.
 * Linked at OC_KERNEL_BASE (0x80004000) and booted by 'EEPROM (RISC-V BIOS)'.
 */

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

static uint8_t g_args[512];
static uint8_t g_out[2304];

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

static size_t k_u64_hex(uint64_t v, char *dst) {
    static const char hex[] = "0123456789ABCDEF";
    dst[0] = '0';
    dst[1] = 'x';
    for (int i = 0; i < 16; i++) {
        dst[2 + i] = hex[(v >> (60 - 4 * i)) & 0xF];
    }
    dst[18] = '\0';
    return 18;
}

static int k_starts_with(const char *s, const char *pfx) {
    while (*pfx) {
        if (*s++ != *pfx++) return 0;
    }
    return 1;
}

static uint64_t k_parse_u64(const char *s) {
    uint64_t v = 0;
    while (*s == ' ') s++;
    while (*s >= '0' && *s <= '9') {
        v = v * 10 + (uint64_t)(*s - '0');
        s++;
    }
    return v;
}

static void gpu_set_fg(int64_t rgb) {
    if (!g_has_gpu) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    oc_w_i64(&w, rgb);
    oc_invoke(g_gpu, "setForeground", g_args, w.pos, g_out, 32);
}

static void gpu_set_bg(int64_t rgb) {
    if (!g_has_gpu) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    oc_w_i64(&w, rgb);
    oc_invoke(g_gpu, "setBackground", g_args, w.pos, g_out, 32);
}

static void gpu_fill(int64_t x, int64_t y, int64_t w_len, int64_t h_len, const char *ch) {
    if (!g_has_gpu) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 5);
    oc_w_i64(&w, x);
    oc_w_i64(&w, y);
    oc_w_i64(&w, w_len);
    oc_w_i64(&w, h_len);
    oc_w_cstr(&w, ch);
    oc_invoke(g_gpu, "fill", g_args, w.pos, g_out, 32);
}

static void gpu_set_str(int64_t x, int64_t y, const char *s, size_t len) {
    if (!g_has_gpu || len == 0) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 3);
    oc_w_i64(&w, x);
    oc_w_i64(&w, y);
    oc_w_str(&w, s, (uint32_t)len);
    oc_invoke(g_gpu, "set", g_args, w.pos, g_out, 32);
}

static void con_scroll(void) {
    if (!g_has_gpu) return;
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 6);
    oc_w_i64(&w, 1);
    oc_w_i64(&w, 2);
    oc_w_i64(&w, g_w);
    oc_w_i64(&w, g_h - 1);
    oc_w_i64(&w, 0);
    oc_w_i64(&w, -1);
    oc_invoke(g_gpu, "copy", g_args, w.pos, g_out, 32);
    gpu_fill(1, g_h, g_w, 1, " ");
}

static void con_clear(void) {
    gpu_set_bg(0x000000);
    gpu_fill(1, 1, g_w, g_h, " ");
    g_col = 1;
    g_row = 1;
}

static void con_newline(void) {
    g_col = 1;
    g_row++;
    if (g_row > g_h) {
        con_scroll();
        g_row = g_h;
    }
}

static void con_write(const char *s, size_t len) {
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
        size_t chunk = 0;
        while (i + chunk < len && chunk < avail && s[i + chunk] != '\n' && s[i + chunk] != '\r') {
            chunk++;
        }
        if (chunk > 0) {
            gpu_set_str(g_col, g_row, s + i, chunk);
            g_col += (int64_t)chunk;
            i += chunk;
        }
        if (g_col > g_w) {
            con_newline();
        }
    }
}

static void con_puts(const char *s) {
    con_write(s, k_strlen(s));
}

static void con_println(const char *s) {
    con_puts(s);
    con_newline();
}

static void con_put_u64(uint64_t v) {
    char buf[24];
    size_t n = k_u64_to_str(v, buf);
    con_write(buf, n);
}

static void cmd_cat(const char *path) {
    if (!g_boot_fs[0]) {
        con_println("cat: no boot filesystem");
        return;
    }
    if (!path || !path[0]) {
        con_println("Usage: cat <path>");
        return;
    }

    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 2);
    oc_w_cstr(&w, path);
    oc_w_cstr(&w, "r");
    int64_t n = oc_invoke(g_boot_fs, "open", g_args, w.pos, g_out, sizeof(g_out));
    if (n < 3) {
        con_puts("cat: cannot open ");
        con_println(path);
        return;
    }

    oc_reader_t r;
    oc_r_init(&r, g_out, (size_t)n);
    int tag = oc_r_peek(&r);
    int is_ud = 0;
    int32_t ud = 0;
    int64_t ih = 0;
    if (tag == OC_TAG_USERDATA && r.pos + 5 <= r.len) {
        is_ud = 1;
        ud = (int32_t)rd_u32(r.buf + r.pos + 1);
    } else if (tag == OC_TAG_INT64) {
        oc_r_int(&r, &ih);
    } else {
        con_puts("cat: not found: ");
        con_println(path);
        return;
    }

    int ends_nl = 1;
    for (;;) {
        oc_w_init(&w, g_args, sizeof(g_args), 2);
        if (is_ud) oc_w_userdata(&w, ud);
        else oc_w_i64(&w, ih);
        oc_w_i64(&w, 1024);
        int64_t rn = oc_invoke(g_boot_fs, "read", g_args, w.pos, g_out, sizeof(g_out));
        if (rn < 3 || g_out[2] == OC_TAG_NIL) break;
        oc_r_init(&r, g_out, (size_t)rn);
        const char *chunk = 0;
        uint32_t clen = 0;
        if (!oc_r_str_ptr(&r, &chunk, &clen) || clen == 0) break;
        con_write(chunk, clen);
        ends_nl = (chunk[clen - 1] == '\n');
    }

    oc_w_init(&w, g_args, sizeof(g_args), 1);
    if (is_ud) oc_w_userdata(&w, ud);
    else oc_w_i64(&w, ih);
    oc_invoke(g_boot_fs, "close", g_args, w.pos, g_out, 32);
    if (is_ud) oc_value_dispose(ud);

    if (!ends_nl) con_newline();
}

static void cmd_ls(const char *path) {
    if (!g_boot_fs[0]) {
        con_println("ls: no boot filesystem");
        return;
    }
    const char *dir = (path && path[0]) ? path : "/";
    oc_writer_t w;
    oc_w_init(&w, g_args, sizeof(g_args), 1);
    oc_w_cstr(&w, dir);
    int64_t n = oc_invoke(g_boot_fs, "list", g_args, w.pos, g_out, sizeof(g_out));
    if (n < 7 || g_out[2] != OC_TAG_ARRAY) {
        con_puts("ls: cannot list ");
        con_println(dir);
        return;
    }
    uint32_t count = rd_u32(g_out + 3);
    oc_reader_t r = { g_out, 7, (size_t)n };
    for (uint32_t i = 0; i < count; i++) {
        char entry[128];
        if (!oc_r_cstr(&r, entry, sizeof(entry))) break;
        con_puts("  ");
        con_println(entry);
    }
}

static void cmd_lsdev(void) {
    int64_t n = oc_component_list(0, 0, 0, g_out, sizeof(g_out));
    if (n < 7 || g_out[2] != OC_TAG_MAP) {
        con_println("(no components)");
        return;
    }
    uint32_t entries = rd_u32(g_out + 3);
    oc_reader_t r = { g_out, 7, (size_t)n };
    for (uint32_t i = 0; i < entries; i++) {
        char addr[64], type[32];
        if (!oc_r_cstr(&r, addr, sizeof(addr))) break;
        if (!oc_r_cstr(&r, type, sizeof(type))) break;
        con_puts("  ");
        con_puts(type);
        size_t tl = k_strlen(type);
        while (tl < 14) { con_puts(" "); tl++; }
        con_println(addr);
    }
}

static void cmd_info(void) {
    char hex[20];
    oc_ret_t up = oc_ecall(SYS_UPTIME, 0, 0, 0, 0, 0, 0);
    oc_ret_t en = oc_ecall(SYS_ENERGY, 0, 0, 0, 0, 0, 0);

    con_println("OS:       RiscOS v1.0 (OpenComputers RV64IMAC)");
    con_puts("MISA:     ");
    k_u64_hex(read_csr_misa(), hex);
    con_println(hex);
    con_puts("RAM:      ");
    con_put_u64(g_ram_size >> 10);
    con_puts(" KiB @ ");
    k_u64_hex(g_ram_base, hex);
    con_println(hex);
    con_puts("Retired:  ");
    con_put_u64(read_csr_minstret());
    con_puts(" insns (cycles=");
    con_put_u64(read_csr_mcycle());
    con_println(")");
    con_puts("Uptime:   ");
    con_put_u64((uint64_t)up.a0 / 1000);
    con_puts(" s (worldTime=");
    con_put_u64((uint64_t)up.a1);
    con_println(")");
    con_puts("Energy:   ");
    con_put_u64((uint64_t)en.a0);
    con_puts(" / ");
    con_put_u64((uint64_t)en.a1);
    con_newline();
    con_puts("Boot FS:  ");
    con_println(g_boot_fs[0] ? g_boot_fs : "(none)");
}

static void cmd_help(void) {
    con_println("RiscOS built-in commands:");
    con_println("  help              Show this help");
    con_println("  info / uname      Show RV64IMAC CPU, CSR & RAM info");
    con_println("  ls [dir]          List files on boot disk");
    con_println("  cat <file>        Print file contents");
    con_println("  lsdev             List connected OC components");
    con_println("  beep [freq]       Beep speaker (default 880 Hz)");
    con_println("  echo <text>       Print text");
    con_println("  clear             Clear screen");
    con_println("  reboot            Reboot computer");
    con_println("  shutdown          Power off computer");
}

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
        if (!oc_r_cstr(&r, sname, sizeof(sname))) continue;
        if (!k_streq(sname, "key_down")) continue;

        /* Skip keyboard address */
        if (!oc_r_skip(&r)) continue;

        int64_t ch = 0, code = 0;
        if (!oc_r_int(&r, &ch)) continue;
        if (!oc_r_int(&r, &code)) continue;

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
                if (g_col > 1) g_col--;
                gpu_set_str(g_col, g_row, "_", 1);
            }
            continue;
        }
        if (ch >= 32 && ch <= 126 && len + 1 < max_len) {
            char c = (char)ch;
            buf[len++] = c;
            gpu_set_str(g_col, g_row, &c, 1);
            g_col++;
            if (g_col > g_w) {
                con_newline();
            }
            gpu_set_str(g_col, g_row, "_", 1);
        }
    }
}

static void dispatch_cmd(const char *line) {
    while (*line == ' ') line++;
    if (!*line) return;

    if (k_streq(line, "help")) {
        cmd_help();
    } else if (k_streq(line, "info") || k_streq(line, "uname")) {
        cmd_info();
    } else if (k_streq(line, "clear")) {
        con_clear();
    } else if (k_streq(line, "lsdev") || k_streq(line, "components")) {
        cmd_lsdev();
    } else if (k_streq(line, "ls")) {
        cmd_ls("/");
    } else if (k_starts_with(line, "ls ")) {
        cmd_ls(line + 3);
    } else if (k_starts_with(line, "cat ")) {
        cmd_cat(line + 4);
    } else if (k_starts_with(line, "echo ")) {
        con_println(line + 5);
    } else if (k_streq(line, "beep")) {
        oc_beep(880, 120);
    } else if (k_starts_with(line, "beep ")) {
        uint64_t freq = k_parse_u64(line + 5);
        if (freq < 20) freq = 880;
        oc_beep((uint16_t)freq, 120);
    } else if (k_streq(line, "reboot")) {
        con_println("Rebooting...");
        oc_shutdown(1);
    } else if (k_streq(line, "shutdown") || k_streq(line, "halt")) {
        con_println("Shutting down...");
        oc_shutdown(0);
    } else {
        con_puts("Unknown command: ");
        con_puts(line);
        con_println(" (type 'help')");
    }
}

__attribute__((section(".text.start")))
void _start(uint64_t ram_base, uint64_t ram_size, const char *boot_fs, const char *gpu, const char *screen) {
    g_ram_base = ram_base;
    g_ram_size = ram_size;
    g_boot_fs[0] = g_gpu[0] = g_screen[0] = '\0';
    g_has_gpu = 0;

    if (boot_fs && boot_fs[0]) {
        size_t n = k_strlen(boot_fs);
        if (n >= sizeof(g_boot_fs)) n = sizeof(g_boot_fs) - 1;
        k_memcpy(g_boot_fs, boot_fs, n);
        g_boot_fs[n] = '\0';
    }
    if (gpu && gpu[0] && screen && screen[0]) {
        size_t gn = k_strlen(gpu);
        size_t sn = k_strlen(screen);
        if (gn >= sizeof(g_gpu)) gn = sizeof(g_gpu) - 1;
        if (sn >= sizeof(g_screen)) sn = sizeof(g_screen) - 1;
        k_memcpy(g_gpu, gpu, gn);
        g_gpu[gn] = '\0';
        k_memcpy(g_screen, screen, sn);
        g_screen[sn] = '\0';
        g_has_gpu = 1;
    }

    if (g_has_gpu) {
        int64_t rn = oc_invoke(g_gpu, "getResolution", 0, 0, g_out, 64);
        if (rn >= 11) {
            oc_reader_t r;
            if (oc_r_init(&r, g_out, (size_t)rn) >= 2) {
                int64_t w = 50, h = 16;
                if (oc_r_int(&r, &w) && oc_r_int(&r, &h) && w >= 16 && h >= 8) {
                    g_w = w;
                    g_h = h;
                }
            }
        }
        con_clear();
        gpu_set_fg(0x55FF55);
        con_println("=== RiscOS v1.0 (OpenComputers RV64IMAC) ===");
        gpu_set_fg(0xFFFFFF);
        cmd_cat("/etc/motd.txt");
        con_newline();
    }

    oc_beep(1320, 80);

    char line[128];
    for (;;) {
        gpu_set_fg(0x55FFFF);
        con_puts("riscos> ");
        gpu_set_fg(0xFFFFFF);
        con_readline(line, sizeof(line));
        dispatch_cmd(line);
    }
}
