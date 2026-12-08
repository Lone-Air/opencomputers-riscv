#include "../common/oc_sdk.h"

/*
 * OpenComputers RISC-V (RV64IMAC) BIOS Bootloader v1.0
 *
 * Compact RV64IMAC bootloader (< 4096 bytes) fitting inside a standard OC EEPROM.
 * Scans attached filesystems (real disks first, tmpfs last) for:
 *   /boot/kernel.elf, /boot/kernel.bin, /init.elf, /init.bin
 * Loads ELF64 or raw binary at >= 0x80004000 and transfers control to the kernel.
 */

typedef void (*kernel_entry_t)(
    uint64_t ram_base,
    uint64_t ram_size,
    const char *boot_fs,
    const char *gpu,
    const char *screen);

static int g_has_gpu;
static int64_t g_row;

__attribute__((noinline))
static int64_t b_invoke(const char *addr, const char *method, const void *args, size_t args_len, void *out, size_t cap) {
    return oc_invoke(addr, method, args, args_len, out, cap);
}

__attribute__((noinline))
static void b_w_i64(oc_writer_t *w, int64_t v) {
    oc_w_i64(w, v);
}

__attribute__((noinline))
static void b_w_cstr(oc_writer_t *w, const char *s) {
    oc_w_cstr(w, s);
}

__attribute__((noinline))
static int b_r_cstr(oc_reader_t *r, char *dst, size_t cap) {
    return oc_r_cstr(r, dst, cap);
}

__attribute__((noinline))
static void gpu_color(const char *gpu, const char *meth, int64_t rgb) {
    if (!g_has_gpu) return;
    uint8_t args[16], out[16];
    oc_writer_t w;
    oc_w_init(&w, args, sizeof(args), 1);
    b_w_i64(&w, rgb);
    b_invoke(gpu, meth, args, w.pos, out, sizeof(out));
}

__attribute__((noinline))
static void gpu_print(const char *gpu, const char *s) {
    if (!g_has_gpu) return;
    uint8_t args[128], out[16];
    oc_writer_t w;
    oc_w_init(&w, args, sizeof(args), 3);
    b_w_i64(&w, 1);
    b_w_i64(&w, g_row++);
    b_w_cstr(&w, s);
    b_invoke(gpu, "set", args, w.pos, out, sizeof(out));
}

__attribute__((noinline))
static int find_comp(const char *type, char *out_addr) {
    uint8_t buf[384];
    int64_t n = oc_component_list(type, k_strlen(type), 1, buf, sizeof(buf));
    if (n < 7 || buf[2] != OC_TAG_MAP || rd_u32(buf + 3) == 0) return 0;
    oc_reader_t r = { buf, 7, (size_t)n };
    return b_r_cstr(&r, out_addr, 64);
}

static int fs_exists(const char *fs, const char *path) {
    uint8_t args[64], out[16];
    oc_writer_t w;
    oc_w_init(&w, args, sizeof(args), 1);
    b_w_cstr(&w, path);
    int64_t n = b_invoke(fs, "exists", args, w.pos, out, sizeof(out));
    return (n >= 3 && out[2] == OC_TAG_TRUE);
}

static int64_t fs_load_file(const char *fs, const char *path, uint8_t *dst, size_t max_bytes) {
    uint8_t args[64], out[2100];
    oc_writer_t w;
    oc_w_init(&w, args, sizeof(args), 2);
    b_w_cstr(&w, path);
    b_w_cstr(&w, "r");
    int64_t n = b_invoke(fs, "open", args, w.pos, out, sizeof(out));
    if (n < 3) return -1;

    int is_ud = (out[2] == OC_TAG_USERDATA && n >= 7);
    int32_t ud = is_ud ? (int32_t)rd_u32(out + 3) : 0;
    int64_t ih = (!is_ud && out[2] == OC_TAG_INT64 && n >= 11) ? (int64_t)rd_u64(out + 3) : -1;
    if (!is_ud && ih < 0) return -1;

    size_t total = 0;
    for (;;) {
        oc_w_init(&w, args, sizeof(args), 2);
        if (is_ud) oc_w_userdata(&w, ud);
        else b_w_i64(&w, ih);
        b_w_i64(&w, 2048);
        int64_t rn = b_invoke(fs, "read", args, w.pos, out, sizeof(out));
        if (rn < 3 || out[2] == OC_TAG_NIL) break;
        oc_reader_t r = { out, 2, (size_t)rn };
        const char *chunk = 0;
        uint32_t clen = 0;
        if (!oc_r_str_ptr(&r, &chunk, &clen) || clen == 0) break;
        if (total + clen > max_bytes) {
            total = (size_t)-1;
            break;
        }
        k_memcpy(dst + total, chunk, clen);
        total += clen;
    }

    oc_w_init(&w, args, sizeof(args), 1);
    if (is_ud) oc_w_userdata(&w, ud);
    else b_w_i64(&w, ih);
    b_invoke(fs, "close", args, w.pos, out, 16);
    if (is_ud) oc_value_dispose(ud);

    return (total == (size_t)-1) ? -1 : (int64_t)total;
}

static uint64_t load_elf64(const uint8_t *elf, size_t len, uint64_t ram_end) {
    if (len < 64 || elf[4] != 2 || elf[5] != 1 || rd_u16(elf + 18) != 243) return 0;
    uint64_t entry = rd_u64(elf + 24);
    uint64_t phoff = rd_u64(elf + 32);
    uint16_t phent = rd_u16(elf + 54);
    uint16_t phnum = rd_u16(elf + 56);
    for (uint16_t i = 0; i < phnum; i++) {
        uint64_t off = phoff + (uint64_t)i * phent;
        if (off + 56 > len) return 0;
        const uint8_t *ph = elf + off;
        if (rd_u32(ph) != 1) continue;
        uint64_t p_off = rd_u64(ph + 8);
        uint64_t target = rd_u64(ph + 24);
        if (!target) target = rd_u64(ph + 16);
        uint64_t fsz = rd_u64(ph + 32);
        uint64_t msz = rd_u64(ph + 40);
        if (target < OC_KERNEL_BASE || target + msz > ram_end || p_off + fsz > len || msz < fsz) return 0;
        k_memcpy((void *)(uintptr_t)target, elf + p_off, (size_t)fsz);
        k_memset((void *)(uintptr_t)(target + fsz), 0, (size_t)(msz - fsz));
    }
    return entry;
}

static uint64_t try_boot_fs(const char *fs, uint64_t ram_base, uint64_t ram_size, const char *gpu) {
    static const char *const paths[4] = {
        "/boot/kernel.elf",
        "/boot/kernel.bin",
        "/init.elf",
        "/init.bin"
    };
    uint64_t ram_end = ram_base + ram_size;
    uint64_t max_img = (ram_size > 0x6000) ? (ram_size - 0x6000) : 0;

    for (int i = 0; i < 4; i++) {
        if (!fs_exists(fs, paths[i])) continue;
        gpu_print(gpu, paths[i]);

        uint8_t *dst = (uint8_t *)(uintptr_t)OC_KERNEL_BASE;
        size_t cap = (size_t)max_img;
        if ((i == 0 || i == 2) && max_img >= 0x8000) {
            cap = (size_t)(max_img / 2);
            dst = (uint8_t *)(uintptr_t)(OC_KERNEL_BASE + cap);
        }

        int64_t sz = fs_load_file(fs, paths[i], dst, cap);
        if (sz <= 0) continue;

        if (sz >= 64 && dst[0] == 0x7F && dst[1] == 'E' && dst[2] == 'L' && dst[3] == 'F') {
            uint64_t entry = load_elf64(dst, (size_t)sz, ram_end - 0x1000);
            if (entry >= OC_KERNEL_BASE && entry < ram_end) return entry;
        } else {
            if (dst != (uint8_t *)(uintptr_t)OC_KERNEL_BASE) {
                k_memcpy((void *)(uintptr_t)OC_KERNEL_BASE, dst, (size_t)sz);
            }
            return OC_KERNEL_BASE;
        }
    }
    return 0;
}

__attribute__((section(".text.start")))
void _start(uint64_t ram_base, uint64_t ram_size, uint64_t abi_version) {
    (void)abi_version;

    oc_beep(1000, 60);

    char *boot_fs = (char *)(uintptr_t)OC_BOOT_FS_ADDR;
    char *gpu = (char *)(uintptr_t)OC_BOOT_GPU_ADDR;
    char *screen = (char *)(uintptr_t)OC_BOOT_SCR_ADDR;
    boot_fs[0] = gpu[0] = screen[0] = '\0';
    g_has_gpu = 0;
    g_row = 1;

    if (find_comp("gpu", gpu) && find_comp("screen", screen)) {
        uint8_t args[96], out[32];
        oc_writer_t w;
        oc_w_init(&w, args, sizeof(args), 1);
        b_w_cstr(&w, screen);
        b_invoke(gpu, "bind", args, w.pos, out, sizeof(out));
        g_has_gpu = 1;

        gpu_color(gpu, "setBackground", 0x000000);
        gpu_color(gpu, "setForeground", 0x55FFFF);
        oc_w_init(&w, args, sizeof(args), 5);
        b_w_i64(&w, 1);
        b_w_i64(&w, 1);
        b_w_i64(&w, 160);
        b_w_i64(&w, 50);
        b_w_cstr(&w, " ");
        b_invoke(gpu, "fill", args, w.pos, out, sizeof(out));

        gpu_print(gpu, "OpenComputers RISC-V (RV64IMAC) BIOS v1.0");
        gpu_color(gpu, "setForeground", 0xFFFFFF);
    }

    char tmp_addr[64];
    tmp_addr[0] = '\0';
    int64_t tn = oc_ecall(SYS_TMP_ADDRESS, (uint64_t)(uintptr_t)tmp_addr, 63, 0, 0, 0, 0).a0;
    if (tn > 0) tmp_addr[tn] = '\0';

    for (;;) {
        gpu_print(gpu, "Scanning filesystems...");
        uint8_t list_buf[1024];
        int64_t ln = oc_component_list("filesystem", 10, 1, list_buf, sizeof(list_buf));
        if (ln >= 7 && list_buf[2] == OC_TAG_MAP) {
            uint32_t entries = rd_u32(list_buf + 3);
            for (int pass = 0; pass < 2; pass++) {
                oc_reader_t r = { list_buf, 7, (size_t)ln };
                for (uint32_t i = 0; i < entries; i++) {
                    char fs_addr[64];
                    char dummy[16];
                    if (!b_r_cstr(&r, fs_addr, sizeof(fs_addr))) break;
                    if (!b_r_cstr(&r, dummy, sizeof(dummy))) break;
                    int is_tmp = (tmp_addr[0] && k_streq(fs_addr, tmp_addr));
                    if ((pass == 0 && is_tmp) || (pass == 1 && !is_tmp)) continue;

                    uint64_t entry = try_boot_fs(fs_addr, ram_base, ram_size, gpu);
                    if (entry) {
                        k_memcpy(boot_fs, fs_addr, k_strlen(fs_addr) + 1);
                        kernel_entry_t fn = (kernel_entry_t)(uintptr_t)entry;
                        fn(ram_base, ram_size, boot_fs, g_has_gpu ? gpu : 0, g_has_gpu ? screen : 0);
                        oc_shutdown(0);
                        for (;;) {}
                    }
                }
            }
        }

        if (!g_has_gpu) {
            oc_crash("no bootable RISC-V disk found");
            for (;;) {}
        }

        oc_beep_pattern("-.-");
        gpu_color(gpu, "setForeground", 0xFF5555);
        gpu_print(gpu, "No bootable RISC-V image found!");
        gpu_color(gpu, "setForeground", 0xCCCCCC);
        gpu_print(gpu, "Insert 'RiscOS (RISC-V)' floppy (/boot/kernel.bin)");
        gpu_print(gpu, "Press any key or insert disk to retry...");

        uint8_t sig[192];
        for (;;) {
            int64_t sn = oc_pull_signal(-1, sig, sizeof(sig));
            if (sn < 3) continue;
            oc_reader_t sr = { sig, 2, (size_t)sn };
            char sname[32];
            if (b_r_cstr(&sr, sname, sizeof(sname))) {
                if (k_streq(sname, "key_down") || k_streq(sname, "component_added")) break;
            }
        }
        g_row = 2;
        gpu_color(gpu, "setForeground", 0xFFFFFF);
    }
}
