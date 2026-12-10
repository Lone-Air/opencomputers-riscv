#define _POSIX_C_SOURCE 200809L

#include "oc_gfx.h"
#include "oc.h"

#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

/* MMIO register offsets matching GfxAccelDevice.java (0x1000_E000) */
#define MMIO_REG_MAGIC            0x000u
#define MMIO_REG_CAPS             0x008u
#define MMIO_REG_STATUS           0x00Cu
#define MMIO_REG_WIDTH            0x010u
#define MMIO_REG_HEIGHT           0x014u
#define MMIO_REG_FRAME_LO         0x018u
#define MMIO_REG_FRAME_HI         0x01Cu
#define MMIO_REG_LAST_ERROR       0x028u
#define MMIO_REG_LAST_DIRTY_TILES 0x02Cu
#define MMIO_REG_ARG0             0x030u
#define MMIO_REG_ARG1             0x034u
#define MMIO_REG_ARG2             0x038u
#define MMIO_REG_ARG3             0x03Cu
#define MMIO_REG_ARG4             0x040u
#define MMIO_REG_ARG5             0x044u
#define MMIO_REG_ARG6             0x048u
#define MMIO_REG_CMD              0x058u
#define MMIO_REG_TILES_SKIPPED    0x05Cu

#define MMIO_STATUS_TURBO         (1u << 2)

struct oc_gfx {
    int fd;
    bool close_on_free;
    bool is_mmio;
    volatile uint32_t *mmio;
    uint32_t next_seq;
    uint8_t *tx_buf;
    size_t tx_cap;
};

static uint16_t get_le16(const uint8_t *p) {
    return (uint16_t)((uint16_t)p[0] | ((uint16_t)p[1] << 8));
}

static uint32_t get_le32(const uint8_t *p) {
    return (uint32_t)p[0]
         | ((uint32_t)p[1] << 8)
         | ((uint32_t)p[2] << 16)
         | ((uint32_t)p[3] << 24);
}

static uint64_t get_le64(const uint8_t *p) {
    return (uint64_t)get_le32(p) | ((uint64_t)get_le32(p + 4) << 32);
}

static void put_le16(uint8_t *p, uint16_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
}

static void put_le32(uint8_t *p, uint32_t v) {
    p[0] = (uint8_t)(v & 0xFFu);
    p[1] = (uint8_t)((v >> 8) & 0xFFu);
    p[2] = (uint8_t)((v >> 16) & 0xFFu);
    p[3] = (uint8_t)((v >> 24) & 0xFFu);
}

static uint32_t mmio_read32(const oc_gfx_t *g, uint32_t off) {
    return g->mmio[off >> 2];
}

static void mmio_write32(oc_gfx_t *g, uint32_t off, uint32_t val) {
    g->mmio[off >> 2] = val;
}

static int gfx_write_all(int fd, const uint8_t *buf, size_t len) {
    size_t off = 0u;
    while (off < len) {
        ssize_t n = write(fd, buf + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return OC_GFX_ERR_IO;
        }
        if (n == 0) return OC_GFX_ERR_IO;
        off += (size_t)n;
    }
    return OC_GFX_OK;
}

static int gfx_read_exact(int fd, uint8_t *buf, size_t len) {
    size_t off = 0u;
    while (off < len) {
        ssize_t n = read(fd, buf + off, len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            return OC_GFX_ERR_IO;
        }
        if (n == 0) return OC_GFX_ERR_IO;
        off += (size_t)n;
    }
    return OC_GFX_OK;
}

static uint8_t *ensure_tx_buf(oc_gfx_t *g, size_t need) {
    if (need > g->tx_cap) {
        size_t next_cap = (g->tx_cap == 0u) ? 4096u : g->tx_cap;
        while (next_cap < need) {
            next_cap *= 2u;
        }
        uint8_t *grown = (uint8_t *)realloc(g->tx_buf, next_cap);
        if (!grown) return NULL;
        g->tx_buf = grown;
        g->tx_cap = next_cap;
    }
    return g->tx_buf;
}

static int send_ocg1_frame(oc_gfx_t *g, uint16_t opcode, const uint8_t *payload, size_t plen, uint32_t *out_seq) {
    if (plen > OCG1_MAX_PAYLOAD) {
        return OC_GFX_ERR_TOO_LARGE;
    }
    uint32_t seq = g->next_seq++;
    if (seq == 0u) {
        seq = g->next_seq++;
    }
    if (out_seq) {
        *out_seq = seq;
    }
    size_t total = OCG1_HEADER_BYTES + plen;
    uint8_t *buf = ensure_tx_buf(g, total);
    if (!buf) {
        return OC_GFX_ERR_NOMEM;
    }
    put_le32(buf + 0, OCG1_MAGIC);
    put_le16(buf + 4, OCG1_VERSION);
    put_le16(buf + 6, opcode);
    put_le32(buf + 8, seq);
    put_le32(buf + 12, (uint32_t)plen);
    if (plen > 0u && payload != NULL) {
        memcpy(buf + OCG1_HEADER_BYTES, payload, plen);
    }
    return gfx_write_all(g->fd, buf, total);
}

static int read_ocg1_reply(oc_gfx_t *g, uint16_t expected_op, uint32_t expected_seq,
                           uint8_t *out_payload, size_t payload_cap, size_t *out_plen) {
    uint8_t hdr[OCG1_HEADER_BYTES];
    int rc = gfx_read_exact(g->fd, hdr, sizeof(hdr));
    if (rc != OC_GFX_OK) {
        return rc;
    }
    uint32_t magic = get_le32(hdr + 0);
    uint16_t version = get_le16(hdr + 4);
    uint16_t opcode = get_le16(hdr + 6);
    uint32_t seq = get_le32(hdr + 8);
    uint32_t plen = get_le32(hdr + 12);

    if (magic != OCG1_MAGIC || version != OCG1_VERSION ||
        opcode != (uint16_t)((expected_op & OC_GFX_OPCODE_MASK) | OC_GFX_FLAG_REPLY) ||
        seq != expected_seq || plen > payload_cap) {
        /* Drain any remaining bytes up to a reasonable bound on mismatch */
        return OC_GFX_ERR_PROTO;
    }
    if (plen > 0u) {
        rc = gfx_read_exact(g->fd, out_payload, plen);
        if (rc != OC_GFX_OK) {
            return rc;
        }
    }
    if (out_plen) {
        *out_plen = plen;
    }
    return OC_GFX_OK;
}

/* -------------------------------------------------------------------------
 * Lifecycle
 * ------------------------------------------------------------------------- */

oc_gfx_t *oc_gfx_open_fd(int fd, bool close_on_free) {
    if (fd < 0) return NULL;
    oc_gfx_t *g = (oc_gfx_t *)calloc(1u, sizeof(oc_gfx_t));
    if (!g) return NULL;
    g->fd = fd;
    g->close_on_free = close_on_free;
    g->next_seq = 1u;
    return g;
}

oc_gfx_t *oc_gfx_open_path(const char *dev_path) {
    if (!dev_path || !dev_path[0]) return NULL;
    int fd = open(dev_path, O_RDWR | O_CLOEXEC);
    if (fd < 0) return NULL;
    oc_gfx_t *g = oc_gfx_open_fd(fd, true);
    if (!g) close(fd);
    return g;
}

oc_gfx_t *oc_gfx_open(void) {
    char dev_path[256];
    if (oc_find_virtio_port(OC_GFX_PORT_NAME, dev_path, sizeof(dev_path)) != OC_OK) {
        return NULL;
    }
    return oc_gfx_open_path(dev_path);
}

oc_gfx_t *oc_gfx_open_mmio(void) {
    int fd = open("/dev/mem", O_RDWR | O_SYNC | O_CLOEXEC);
    if (fd < 0) {
        return NULL;
    }
    void *mapped = mmap(NULL, OC_GFX_MMIO_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED,
                        fd, (off_t)OC_GFX_MMIO_BASE);
    if (mapped == MAP_FAILED) {
        close(fd);
        return NULL;
    }
    volatile uint32_t *regs = (volatile uint32_t *)mapped;
    if (regs[MMIO_REG_MAGIC >> 2] != OCG1_MAGIC) {
        munmap(mapped, OC_GFX_MMIO_SIZE);
        close(fd);
        return NULL;
    }
    oc_gfx_t *g = (oc_gfx_t *)calloc(1u, sizeof(oc_gfx_t));
    if (!g) {
        munmap(mapped, OC_GFX_MMIO_SIZE);
        close(fd);
        return NULL;
    }
    g->fd = fd;
    g->close_on_free = true;
    g->is_mmio = true;
    g->mmio = regs;
    g->next_seq = 1u;
    return g;
}

void oc_gfx_close(oc_gfx_t *g) {
    if (!g) return;
    if (g->is_mmio && g->mmio) {
        munmap((void *)(uintptr_t)g->mmio, OC_GFX_MMIO_SIZE);
    }
    if (g->close_on_free && g->fd >= 0) {
        close(g->fd);
    }
    free(g->tx_buf);
    free(g);
}

int oc_gfx_fd(const oc_gfx_t *g) {
    return (g && !g->is_mmio) ? g->fd : -1;
}

bool oc_gfx_is_mmio(const oc_gfx_t *g) {
    return g ? g->is_mmio : false;
}

/* -------------------------------------------------------------------------
 * 2D Accelerated Operations
 * ------------------------------------------------------------------------- */

int oc_gfx_get_info(oc_gfx_t *g, oc_gfx_info_t *out) {
    if (!g || !out) return OC_GFX_ERR_BAD_DATA;
    memset(out, 0, sizeof(*out));
    if (g->is_mmio) {
        out->width = mmio_read32(g, MMIO_REG_WIDTH);
        out->height = mmio_read32(g, MMIO_REG_HEIGHT);
        out->caps = mmio_read32(g, MMIO_REG_CAPS);
        uint64_t lo = (uint64_t)mmio_read32(g, MMIO_REG_FRAME_LO);
        uint64_t hi = (uint64_t)mmio_read32(g, MMIO_REG_FRAME_HI);
        out->frame_count = lo | (hi << 32);
        out->turbo_mode = (mmio_read32(g, MMIO_REG_STATUS) & MMIO_STATUS_TURBO) != 0u;
        return OC_GFX_OK;
    }

    uint32_t seq = 0u;
    int rc = send_ocg1_frame(g, OC_GFX_OP_GET_INFO, NULL, 0u, &seq);
    if (rc != OC_GFX_OK) return rc;

    uint8_t reply[32];
    size_t rlen = 0u;
    rc = read_ocg1_reply(g, OC_GFX_OP_GET_INFO, seq, reply, sizeof(reply), &rlen);
    if (rc != OC_GFX_OK) return rc;
    if (rlen < 28u) return OC_GFX_ERR_PROTO;

    int32_t status = (int32_t)get_le32(reply + 0);
    if (status != 0) return status;
    out->width = get_le32(reply + 4);
    out->height = get_le32(reply + 8);
    out->caps = get_le32(reply + 12);
    out->frame_count = get_le64(reply + 16);
    out->turbo_mode = get_le32(reply + 24) != 0u;
    return OC_GFX_OK;
}

int oc_gfx_clear(oc_gfx_t *g, uint32_t argb) {
    if (!g) return OC_GFX_ERR_BAD_DATA;
    if (g->is_mmio) {
        mmio_write32(g, MMIO_REG_ARG0, argb);
        mmio_write32(g, MMIO_REG_CMD, OC_GFX_OP_CLEAR);
        return (int32_t)mmio_read32(g, MMIO_REG_LAST_ERROR);
    }
    uint8_t pay[4];
    put_le32(pay, argb);
    return send_ocg1_frame(g, OC_GFX_OP_CLEAR, pay, sizeof(pay), NULL);
}

int oc_gfx_fill_rect(oc_gfx_t *g, int32_t x, int32_t y, int32_t w, int32_t h,
                     uint32_t argb, bool alpha_blend) {
    if (!g) return OC_GFX_ERR_BAD_DATA;
    if (g->is_mmio) {
        mmio_write32(g, MMIO_REG_ARG0, (uint32_t)x);
        mmio_write32(g, MMIO_REG_ARG1, (uint32_t)y);
        mmio_write32(g, MMIO_REG_ARG2, (uint32_t)w);
        mmio_write32(g, MMIO_REG_ARG3, (uint32_t)h);
        mmio_write32(g, MMIO_REG_ARG4, argb);
        mmio_write32(g, MMIO_REG_ARG5, alpha_blend ? 1u : 0u);
        mmio_write32(g, MMIO_REG_CMD, OC_GFX_OP_FILL_RECT);
        return (int32_t)mmio_read32(g, MMIO_REG_LAST_ERROR);
    }
    uint8_t pay[24];
    put_le32(pay + 0, (uint32_t)x);
    put_le32(pay + 4, (uint32_t)y);
    put_le32(pay + 8, (uint32_t)w);
    put_le32(pay + 12, (uint32_t)h);
    put_le32(pay + 16, argb);
    put_le32(pay + 20, alpha_blend ? 1u : 0u);
    return send_ocg1_frame(g, OC_GFX_OP_FILL_RECT, pay, sizeof(pay), NULL);
}

int oc_gfx_copy_rect(oc_gfx_t *g, int32_t src_x, int32_t src_y,
                     int32_t dst_x, int32_t dst_y, int32_t w, int32_t h) {
    if (!g) return OC_GFX_ERR_BAD_DATA;
    if (g->is_mmio) {
        mmio_write32(g, MMIO_REG_ARG0, (uint32_t)src_x);
        mmio_write32(g, MMIO_REG_ARG1, (uint32_t)src_y);
        mmio_write32(g, MMIO_REG_ARG2, (uint32_t)dst_x);
        mmio_write32(g, MMIO_REG_ARG3, (uint32_t)dst_y);
        mmio_write32(g, MMIO_REG_ARG4, (uint32_t)w);
        mmio_write32(g, MMIO_REG_ARG5, (uint32_t)h);
        mmio_write32(g, MMIO_REG_CMD, OC_GFX_OP_COPY_RECT);
        return (int32_t)mmio_read32(g, MMIO_REG_LAST_ERROR);
    }
    uint8_t pay[24];
    put_le32(pay + 0, (uint32_t)src_x);
    put_le32(pay + 4, (uint32_t)src_y);
    put_le32(pay + 8, (uint32_t)dst_x);
    put_le32(pay + 12, (uint32_t)dst_y);
    put_le32(pay + 16, (uint32_t)w);
    put_le32(pay + 20, (uint32_t)h);
    return send_ocg1_frame(g, OC_GFX_OP_COPY_RECT, pay, sizeof(pay), NULL);
}

int oc_gfx_draw_line(oc_gfx_t *g, int32_t x0, int32_t y0, int32_t x1, int32_t y1,
                     uint32_t argb, bool alpha_blend) {
    if (!g) return OC_GFX_ERR_BAD_DATA;
    if (g->is_mmio) {
        mmio_write32(g, MMIO_REG_ARG0, (uint32_t)x0);
        mmio_write32(g, MMIO_REG_ARG1, (uint32_t)y0);
        mmio_write32(g, MMIO_REG_ARG2, (uint32_t)x1);
        mmio_write32(g, MMIO_REG_ARG3, (uint32_t)y1);
        mmio_write32(g, MMIO_REG_ARG4, argb);
        mmio_write32(g, MMIO_REG_ARG5, alpha_blend ? 1u : 0u);
        mmio_write32(g, MMIO_REG_CMD, OC_GFX_OP_DRAW_LINE);
        return (int32_t)mmio_read32(g, MMIO_REG_LAST_ERROR);
    }
    uint8_t pay[24];
    put_le32(pay + 0, (uint32_t)x0);
    put_le32(pay + 4, (uint32_t)y0);
    put_le32(pay + 8, (uint32_t)x1);
    put_le32(pay + 12, (uint32_t)y1);
    put_le32(pay + 16, argb);
    put_le32(pay + 20, alpha_blend ? 1u : 0u);
    return send_ocg1_frame(g, OC_GFX_OP_DRAW_LINE, pay, sizeof(pay), NULL);
}

int oc_gfx_blit_rgba(oc_gfx_t *g, int32_t dst_x, int32_t dst_y, int32_t w, int32_t h,
                     uint32_t stride, oc_gfx_format_t format,
                     const void *pixels, size_t pixel_bytes) {
    if (!g || !pixels || w <= 0 || h <= 0) return OC_GFX_ERR_BAD_DATA;
    if (g->is_mmio) {
        /* Raw guest physical address DMA requires kernel/bare-metal PA; use VirtIO channel for userspace blits. */
        return OC_GFX_ERR_UNSUP;
    }
    if (pixel_bytes > OCG1_MAX_PAYLOAD - 24u) {
        return OC_GFX_ERR_TOO_LARGE;
    }
    size_t plen = 24u + pixel_bytes;
    size_t total = OCG1_HEADER_BYTES + plen;
    uint8_t *buf = ensure_tx_buf(g, total);
    if (!buf) return OC_GFX_ERR_NOMEM;

    uint32_t seq = g->next_seq++;
    if (seq == 0u) seq = g->next_seq++;
    put_le32(buf + 0, OCG1_MAGIC);
    put_le16(buf + 4, OCG1_VERSION);
    put_le16(buf + 6, OC_GFX_OP_BLIT_RGBA);
    put_le32(buf + 8, seq);
    put_le32(buf + 12, (uint32_t)plen);

    uint8_t *pay = buf + OCG1_HEADER_BYTES;
    put_le32(pay + 0, (uint32_t)dst_x);
    put_le32(pay + 4, (uint32_t)dst_y);
    put_le32(pay + 8, (uint32_t)w);
    put_le32(pay + 12, (uint32_t)h);
    put_le32(pay + 16, stride);
    put_le32(pay + 20, (uint32_t)format);
    if (pixel_bytes > 0u) {
        memcpy(pay + 24, pixels, pixel_bytes);
    }
    return gfx_write_all(g->fd, buf, total);
}

int oc_gfx_draw_text(oc_gfx_t *g, int32_t x, int32_t y,
                     uint32_t fg_rgb, uint32_t bg_argb, uint32_t scale, const char *text) {
    if (!g || !text) return OC_GFX_ERR_BAD_DATA;
    if (g->is_mmio) {
        return OC_GFX_ERR_UNSUP;
    }
    size_t tlen = strlen(text);
    if (tlen == 0u) return OC_GFX_OK;
    if (tlen > OCG1_MAX_TEXT_BYTES) {
        tlen = OCG1_MAX_TEXT_BYTES;
    }
    size_t plen = 20u + tlen;
    size_t total = OCG1_HEADER_BYTES + plen;
    uint8_t *buf = ensure_tx_buf(g, total);
    if (!buf) return OC_GFX_ERR_NOMEM;

    uint32_t seq = g->next_seq++;
    if (seq == 0u) seq = g->next_seq++;
    put_le32(buf + 0, OCG1_MAGIC);
    put_le16(buf + 4, OCG1_VERSION);
    put_le16(buf + 6, OC_GFX_OP_DRAW_TEXT);
    put_le32(buf + 8, seq);
    put_le32(buf + 12, (uint32_t)plen);

    uint8_t *pay = buf + OCG1_HEADER_BYTES;
    put_le32(pay + 0, (uint32_t)x);
    put_le32(pay + 4, (uint32_t)y);
    put_le32(pay + 8, fg_rgb);
    put_le32(pay + 12, bg_argb);
    put_le32(pay + 16, scale);
    memcpy(pay + 20, text, tlen);
    return gfx_write_all(g->fd, buf, total);
}

int oc_gfx_set_cursor(oc_gfx_t *g, bool visible, int32_t x, int32_t y,
                      uint32_t w, uint32_t h, int32_t hot_x, int32_t hot_y,
                      const uint32_t *argb_pixels) {
    if (!g) return OC_GFX_ERR_BAD_DATA;
    if (w > OCG1_MAX_CURSOR_SIZE || h > OCG1_MAX_CURSOR_SIZE) {
        return OC_GFX_ERR_RANGE;
    }
    if (g->is_mmio) {
        if (w > 0u && h > 0u) {
            return OC_GFX_ERR_UNSUP;
        }
        mmio_write32(g, MMIO_REG_ARG0, visible ? 1u : 0u);
        mmio_write32(g, MMIO_REG_ARG1, (uint32_t)x);
        mmio_write32(g, MMIO_REG_ARG2, (uint32_t)y);
        mmio_write32(g, MMIO_REG_ARG3, 0u);
        mmio_write32(g, MMIO_REG_ARG4, 0u);
        mmio_write32(g, MMIO_REG_ARG5, (uint32_t)hot_x);
        mmio_write32(g, MMIO_REG_ARG6, (uint32_t)hot_y);
        mmio_write32(g, MMIO_REG_CMD, OC_GFX_OP_SET_CURSOR);
        return (int32_t)mmio_read32(g, MMIO_REG_LAST_ERROR);
    }

    size_t pix_count = (w > 0u && h > 0u) ? ((size_t)w * (size_t)h) : 0u;
    if (pix_count > 0u && !argb_pixels) {
        return OC_GFX_ERR_BAD_DATA;
    }
    size_t plen = 28u + pix_count * 4u;
    size_t total = OCG1_HEADER_BYTES + plen;
    uint8_t *buf = ensure_tx_buf(g, total);
    if (!buf) return OC_GFX_ERR_NOMEM;

    uint32_t seq = g->next_seq++;
    if (seq == 0u) seq = g->next_seq++;
    put_le32(buf + 0, OCG1_MAGIC);
    put_le16(buf + 4, OCG1_VERSION);
    put_le16(buf + 6, OC_GFX_OP_SET_CURSOR);
    put_le32(buf + 8, seq);
    put_le32(buf + 12, (uint32_t)plen);

    uint8_t *pay = buf + OCG1_HEADER_BYTES;
    put_le32(pay + 0, visible ? 1u : 0u);
    put_le32(pay + 4, (uint32_t)x);
    put_le32(pay + 8, (uint32_t)y);
    put_le32(pay + 12, w);
    put_le32(pay + 16, h);
    put_le32(pay + 20, (uint32_t)hot_x);
    put_le32(pay + 24, (uint32_t)hot_y);
    for (size_t i = 0; i < pix_count; i++) {
        put_le32(pay + 28u + i * 4u, argb_pixels[i]);
    }
    return gfx_write_all(g->fd, buf, total);
}

int oc_gfx_present(oc_gfx_t *g, bool vsync, oc_gfx_present_result_t *out) {
    if (!g) return OC_GFX_ERR_BAD_DATA;
    if (out) memset(out, 0, sizeof(*out));
    if (g->is_mmio) {
        mmio_write32(g, MMIO_REG_ARG0, vsync ? 1u : 0u);
        mmio_write32(g, MMIO_REG_CMD, OC_GFX_OP_PRESENT);
        int32_t err = (int32_t)mmio_read32(g, MMIO_REG_LAST_ERROR);
        if (err != 0) return err;
        if (out) {
            uint64_t lo = (uint64_t)mmio_read32(g, MMIO_REG_FRAME_LO);
            uint64_t hi = (uint64_t)mmio_read32(g, MMIO_REG_FRAME_HI);
            out->frame_count = lo | (hi << 32);
            out->dirty_tiles_flipped = mmio_read32(g, MMIO_REG_LAST_DIRTY_TILES);
            out->skipped_tiles = mmio_read32(g, MMIO_REG_TILES_SKIPPED);
        }
        return OC_GFX_OK;
    }

    uint8_t pay[4];
    put_le32(pay, vsync ? 1u : 0u);
    uint32_t seq = 0u;
    int rc = send_ocg1_frame(g, OC_GFX_OP_PRESENT, pay, sizeof(pay), &seq);
    if (rc != OC_GFX_OK) return rc;

    uint8_t reply[24];
    size_t rlen = 0u;
    rc = read_ocg1_reply(g, OC_GFX_OP_PRESENT, seq, reply, sizeof(reply), &rlen);
    if (rc != OC_GFX_OK) return rc;
    if (rlen < 20u) return OC_GFX_ERR_PROTO;

    int32_t status = (int32_t)get_le32(reply + 0);
    if (status != 0) return status;
    if (out) {
        out->frame_count = get_le64(reply + 4);
        out->dirty_tiles_flipped = get_le32(reply + 12);
        out->skipped_tiles = get_le32(reply + 16);
    }
    return OC_GFX_OK;
}
