/*
 * liboc - OpenComputers RISC-V Graphics Accelerator 2D C11 SDK (OCG1 Protocol)
 *
 * Pure C11, zero external dependencies (POSIX + Linux).
 * Auto-discovers /dev/vport* named "org.ocriscv.gfx" (VirtIO-Gfx at 0x1000F000, IRQ 16),
 * with optional root /dev/mem MMIO fallback at 0x1000E000 (GfxAccelDevice, IRQ 15).
 */
#ifndef OCRISCV_OC_GFX_H
#define OCRISCV_OC_GFX_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* OCG1 Wire Protocol Constants (exact match to VirtioGfxChannelDevice & GfxAccelDevice) */
#define OC_GFX_PORT_NAME        "org.ocriscv.gfx"
#define OC_GFX_MMIO_BASE        0x1000E000ULL
#define OC_GFX_MMIO_SIZE        0x1000u
#define OCG1_MAGIC              0x3147434Fu /* 'O','C','G','1' LE */
#define OCG1_VERSION            1u
#define OCG1_HEADER_BYTES       16u
#define OCG1_MAX_PAYLOAD        (4u * 1024u * 1024u)
#define OCG1_MAX_CURSOR_SIZE    64u
#define OCG1_MAX_TEXT_BYTES     4096u

#define OC_GFX_FLAG_WANT_REPLY  0x4000u
#define OC_GFX_FLAG_REPLY       0x8000u
#define OC_GFX_OPCODE_MASK      0x3FFFu

/* OCG1 Opcodes */
#define OC_GFX_OP_GET_INFO      0x0001u
#define OC_GFX_OP_CLEAR         0x0002u
#define OC_GFX_OP_FILL_RECT     0x0003u
#define OC_GFX_OP_COPY_RECT     0x0004u
#define OC_GFX_OP_DRAW_LINE     0x0005u
#define OC_GFX_OP_BLIT_RGBA     0x0006u
#define OC_GFX_OP_DRAW_TEXT     0x0007u
#define OC_GFX_OP_SET_CURSOR    0x0008u
#define OC_GFX_OP_PRESENT       0x0009u

/* Hardware capability bitmask */
#define OC_GFX_CAP_2D_ACCEL      (1u << 0)
#define OC_GFX_CAP_DOUBLE_BUFFER (1u << 1)
#define OC_GFX_CAP_ALPHA_BLEND   (1u << 2)
#define OC_GFX_CAP_HW_CURSOR     (1u << 3)
#define OC_GFX_CAP_TEXT_8X16     (1u << 4)
#define OC_GFX_CAP_TURBO_STREAM  (1u << 5)
#define OC_GFX_CAP_DMA_BLIT      (1u << 6)

/* Pixel formats for oc_gfx_blit_rgba() */
typedef enum {
    OC_GFX_FMT_XRGB8888 = 0, /* LE [B, G, R, X] */
    OC_GFX_FMT_ARGB8888 = 1, /* LE [B, G, R, A] (alpha blended) */
    OC_GFX_FMT_RGBA8888 = 2, /* bytes [R, G, B, A] (alpha blended) */
    OC_GFX_FMT_RGBX8888 = 3, /* bytes [R, G, B, X] */
    OC_GFX_FMT_RGB565   = 4, /* LE u16 R5G6B5 */
    OC_GFX_FMT_RGB24    = 5  /* bytes [R, G, B] */
} oc_gfx_format_t;

/* Status / error codes */
#define OC_GFX_OK              0
#define OC_GFX_ERR_INVALID_OP -1
#define OC_GFX_ERR_BAD_DATA   -2
#define OC_GFX_ERR_RANGE      -3
#define OC_GFX_ERR_TOO_LARGE  -4
#define OC_GFX_ERR_DMA_FAULT  -5
#define OC_GFX_ERR_IO         -10
#define OC_GFX_ERR_PROTO      -11
#define OC_GFX_ERR_NOMEM      -12
#define OC_GFX_ERR_UNSUP      -13

/* Helper macro to pack 0xAARRGGBB color */
#define OC_ARGB(a, r, g, b) \
    ((((uint32_t)(a) & 0xFFu) << 24) | (((uint32_t)(r) & 0xFFu) << 16) | \
     (((uint32_t)(g) & 0xFFu) << 8)  | ((uint32_t)(b) & 0xFFu))
#define OC_RGB(r, g, b) OC_ARGB(0xFFu, (r), (g), (b))

typedef struct oc_gfx oc_gfx_t;

typedef struct {
    uint32_t width;
    uint32_t height;
    uint32_t caps;
    uint64_t frame_count;
    bool turbo_mode;
} oc_gfx_info_t;

typedef struct {
    uint64_t frame_count;
    uint32_t dirty_tiles_flipped;
    uint32_t skipped_tiles;
} oc_gfx_present_result_t;

/* Connection lifecycle */
oc_gfx_t *oc_gfx_open(void);
oc_gfx_t *oc_gfx_open_path(const char *dev_path);
oc_gfx_t *oc_gfx_open_fd(int fd, bool close_on_free);
oc_gfx_t *oc_gfx_open_mmio(void);
void oc_gfx_close(oc_gfx_t *g);
int oc_gfx_fd(const oc_gfx_t *g);
bool oc_gfx_is_mmio(const oc_gfx_t *g);

/* 2D Accelerated Drawing Primitives */
int oc_gfx_get_info(oc_gfx_t *g, oc_gfx_info_t *out);
int oc_gfx_clear(oc_gfx_t *g, uint32_t argb);
int oc_gfx_fill_rect(oc_gfx_t *g, int32_t x, int32_t y, int32_t w, int32_t h,
                     uint32_t argb, bool alpha_blend);
int oc_gfx_copy_rect(oc_gfx_t *g, int32_t src_x, int32_t src_y,
                     int32_t dst_x, int32_t dst_y, int32_t w, int32_t h);
int oc_gfx_draw_line(oc_gfx_t *g, int32_t x0, int32_t y0, int32_t x1, int32_t y1,
                     uint32_t argb, bool alpha_blend);
int oc_gfx_blit_rgba(oc_gfx_t *g, int32_t dst_x, int32_t dst_y, int32_t w, int32_t h,
                     uint32_t stride, oc_gfx_format_t format,
                     const void *pixels, size_t pixel_bytes);
int oc_gfx_draw_text(oc_gfx_t *g, int32_t x, int32_t y,
                     uint32_t fg_rgb, uint32_t bg_argb, uint32_t scale, const char *text);
int oc_gfx_set_cursor(oc_gfx_t *g, bool visible, int32_t x, int32_t y,
                      uint32_t w, uint32_t h, int32_t hot_x, int32_t hot_y,
                      const uint32_t *argb_pixels);
int oc_gfx_present(oc_gfx_t *g, bool vsync, oc_gfx_present_result_t *out);

#ifdef __cplusplus
}
#endif

#endif /* OCRISCV_OC_GFX_H */
