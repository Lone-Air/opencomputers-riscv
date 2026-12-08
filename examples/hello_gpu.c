#include "oc_abi.h"

static uint32_t rd_u32(const uint8_t *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

/* Extracts the first component address from a SYS_COMPONENT_LIST response buffer. */
static size_t first_component_addr(const char *type, size_t type_len, char *addr_out, size_t addr_cap) {
    uint8_t buf[512];
    int64_t n = oc_component_list(type, type_len, 1, buf, sizeof(buf));
    /* Format: [u16 count=1][TAG_MAP][u32 entries][TAG_STRING][u32 key_len][key_bytes]... */
    if (n < 12 || buf[2] != OC_TAG_MAP) return 0;
    uint32_t entries = rd_u32(buf + 3);
    if (entries == 0 || buf[7] != OC_TAG_STRING) return 0;
    uint32_t klen = rd_u32(buf + 8);
    if (klen > addr_cap || 12 + klen > (uint32_t)n) return 0;
    for (uint32_t i = 0; i < klen; i++) {
        addr_out[i] = (char)buf[12 + i];
    }
    return klen;
}

__attribute__((section(".text.start")))
void _start(uint64_t ram_base, uint64_t ram_size, uint64_t abi_version) {
    (void)ram_base;
    (void)ram_size;
    (void)abi_version;

    oc_beep(880, 120);

    char gpu[64], screen[64];
    size_t gpu_len = first_component_addr("gpu", 3, gpu, sizeof(gpu));
    size_t scr_len = first_component_addr("screen", 6, screen, sizeof(screen));

    if (gpu_len > 0 && scr_len > 0) {
        uint8_t args[256], out[256];
        oc_writer_t w;

        /* gpu.bind(screen) */
        oc_writer_init(&w, args, sizeof(args), 1);
        oc_write_str(&w, screen, (uint32_t)scr_len);
        oc_component_invoke(gpu, gpu_len, "bind", 4, args, w.pos, out, sizeof(out));

        /* gpu.set(1, 1, "Hello from OpenComputers RV64IMAC!") */
        const char msg[] = "Hello from OpenComputers RV64IMAC!";
        oc_writer_init(&w, args, sizeof(args), 3);
        oc_write_i64(&w, 1);
        oc_write_i64(&w, 1);
        oc_write_str(&w, msg, (uint32_t)(sizeof(msg) - 1));
        oc_component_invoke(gpu, gpu_len, "set", 3, args, w.pos, out, sizeof(out));
    }

    /* Wait for any signal (e.g., key press), then shut down cleanly */
    uint8_t sig_buf[256];
    oc_pull_signal(-1, sig_buf, sizeof(sig_buf));
    oc_shutdown(0);
    for (;;) {}
}
