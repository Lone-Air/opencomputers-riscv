/*
 * oc_gfx_demo - Animated 20 FPS TrueColor 2D double-buffered alpha-blended demo
 * with procedural RGBA sprite blitting, live FPS HUD, and hardware ARGB cursor
 * on OpenComputers RISC-V Tier 4 Screen + Graphics Accelerator Card.
 *
 * Usage:
 *   oc_gfx_demo [--frames N] [--mmio]
 */
#define _POSIX_C_SOURCE 200809L

#include "oc_gfx.h"

#include <math.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

static volatile sig_atomic_t g_running = 1;

static void on_stop(int sig) {
    (void)sig;
    g_running = 0;
}

static double now_sec(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static void sleep_ms(int ms) {
    if (ms <= 0) return;
    struct timespec req;
    req.tv_sec = ms / 1000;
    req.tv_nsec = (long)(ms % 1000) * 1000000L;
    nanosleep(&req, NULL);
}

static void build_orb_sprite_rgba(uint8_t *rgba, int size) {
    double half = (double)size * 0.5;
    for (int y = 0; y < size; y++) {
        for (int x = 0; x < size; x++) {
            double dx = ((double)x + 0.5 - half) / half;
            double dy = ((double)y + 0.5 - half) / half;
            double r2 = dx * dx + dy * dy;
            uint8_t *p = &rgba[(y * size + x) * 4];
            if (r2 >= 1.0) {
                p[0] = 0; p[1] = 0; p[2] = 0; p[3] = 0;
            } else {
                double dist = sqrt(r2);
                double glow = 1.0 - dist;
                double spec = exp(-((dx + 0.35) * (dx + 0.35) + (dy + 0.35) * (dy + 0.35)) * 6.0);
                double red = 40.0 + 180.0 * glow + 160.0 * spec;
                double grn = 150.0 + 105.0 * glow + 120.0 * spec;
                double blu = 220.0 + 35.0 * glow + 80.0 * spec;
                double alp = (dist < 0.75) ? 255.0 : ((1.0 - dist) / 0.25) * 255.0;
                p[0] = (uint8_t)(red > 255.0 ? 255.0 : red);
                p[1] = (uint8_t)(grn > 255.0 ? 255.0 : grn);
                p[2] = (uint8_t)(blu > 255.0 ? 255.0 : blu);
                p[3] = (uint8_t)(alp > 255.0 ? 255.0 : alp);
            }
        }
    }
}

static void build_arrow_cursor(uint32_t pixels[16 * 16]) {
    static const char *art[16] = {
        "X...............",
        "XX..............",
        "X.X.............",
        "X..X............",
        "X...X...........",
        "X....X..........",
        "X.....X.........",
        "X......X........",
        "X.......X.......",
        "X....XXXXX......",
        "X..X..X.........",
        "X.X...X.........",
        "XX.....X........",
        "X......X........",
        "........X.......",
        "................"
    };
    for (int y = 0; y < 16; y++) {
        for (int x = 0; x < 16; x++) {
            char ch = art[y][x];
            if (ch == 'X') {
                pixels[y * 16 + x] = OC_ARGB(255, 255, 255, 255);
            } else if (x > 0 && art[y][x - 1] == 'X' && x < y && y < 11) {
                pixels[y * 16 + x] = OC_ARGB(240, 20, 190, 255);
            } else {
                pixels[y * 16 + x] = 0u;
            }
        }
    }
}

typedef struct {
    double x, y, vx, vy;
    int w, h;
    uint32_t color;
} box_t;

int main(int argc, char **argv) {
    int max_frames = 0;
    bool use_mmio = false;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--frames") == 0 && i + 1 < argc) {
            max_frames = atoi(argv[++i]);
        } else if (strcmp(argv[i], "--mmio") == 0) {
            use_mmio = true;
        } else if (strcmp(argv[i], "-h") == 0 || strcmp(argv[i], "--help") == 0) {
            printf("Usage: %s [--frames N] [--mmio]\n", argv[0]);
            return 0;
        }
    }

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_stop;
    sigaction(SIGINT, &sa, NULL);
    sigaction(SIGTERM, &sa, NULL);

    oc_gfx_t *gfx = use_mmio ? oc_gfx_open_mmio() : oc_gfx_open();
    if (!gfx) {
        fprintf(stderr, "Failed to open OC Graphics Accelerator (%s). Is the Tier 3 Graphics Accelerator Card installed?\n",
                use_mmio ? "MMIO 0x1000E000" : OC_GFX_PORT_NAME);
        return 1;
    }

    oc_gfx_info_t info;
    if (oc_gfx_get_info(gfx, &info) != OC_GFX_OK) {
        fprintf(stderr, "oc_gfx_get_info failed.\n");
        oc_gfx_close(gfx);
        return 1;
    }
    int W = (int)info.width;
    int H = (int)info.height;
    printf("Connected to OC-RV GFX (%dx%d, caps=0x%02x, turbo=%s, mode=%s)\n",
           W, H, info.caps, info.turbo_mode ? "ON" : "OFF",
           oc_gfx_is_mmio(gfx) ? "MMIO" : "VirtIO");

    uint8_t orb_rgba[48 * 48 * 4];
    build_orb_sprite_rgba(orb_rgba, 48);

    uint32_t cursor_pix[16 * 16];
    build_arrow_cursor(cursor_pix);
    if (!oc_gfx_is_mmio(gfx)) {
        (void)oc_gfx_set_cursor(gfx, true, W / 2, H / 2, 16u, 16u, 0, 0, cursor_pix);
    }

    box_t boxes[4] = {
        { W * 0.15, H * 0.20,  6.0,  4.0, 120, 80, OC_ARGB(170, 240,  70,  90) },
        { W * 0.55, H * 0.30, -5.0,  5.5, 140, 90, OC_ARGB(165,  50, 210, 130) },
        { W * 0.35, H * 0.55,  7.0, -4.5, 110, 110, OC_ARGB(175,  70, 140, 255) },
        { W * 0.70, H * 0.60, -6.5, -5.0, 130, 75, OC_ARGB(160, 250, 195,  55) }
    };

    double t_start = now_sec();
    double fps_window_start = t_start;
    int fps_window_frames = 0;
    double measured_fps = 20.0;
    uint32_t last_dirty = 0u;
    uint32_t last_skipped = 0u;
    int frame = 0;

    while (g_running && (max_frames <= 0 || frame < max_frames)) {
        double frame_t0 = now_sec();
        double t = frame_t0 - t_start;

        /* 1. Clear backdrop + subtle horizontal gradient header band */
        (void)oc_gfx_clear(gfx, OC_RGB(14, 18, 30));
        (void)oc_gfx_fill_rect(gfx, 0, 0, W, 44, OC_RGB(24, 34, 58), false);
        (void)oc_gfx_draw_line(gfx, 0, 44, W - 1, 44, OC_RGB(60, 140, 220), false);

        /* 2. Animated geometric accent lines */
        int cx = W / 2;
        int cy = H / 2 + 16;
        int rad = (W < H ? W : H) / 3;
        for (int k = 0; k < 12; k++) {
            double ang = t * 0.9 + (double)k * (3.14159265 / 6.0);
            int x1 = cx + (int)(cos(ang) * (double)rad);
            int y1 = cy + (int)(sin(ang) * (double)rad);
            (void)oc_gfx_draw_line(gfx, cx, cy, x1, y1, OC_ARGB(110, 90, 200, 255), true);
        }

        /* 3. Bouncing alpha-blended translucent cards */
        for (int i = 0; i < 4; i++) {
            boxes[i].x += boxes[i].vx;
            boxes[i].y += boxes[i].vy;
            if (boxes[i].x < 8.0) { boxes[i].x = 8.0; boxes[i].vx = -boxes[i].vx; }
            if (boxes[i].x + boxes[i].w > W - 8) { boxes[i].x = (double)(W - 8 - boxes[i].w); boxes[i].vx = -boxes[i].vx; }
            if (boxes[i].y < 52.0) { boxes[i].y = 52.0; boxes[i].vy = -boxes[i].vy; }
            if (boxes[i].y + boxes[i].h > H - 48) { boxes[i].y = (double)(H - 48 - boxes[i].h); boxes[i].vy = -boxes[i].vy; }
            (void)oc_gfx_fill_rect(gfx, (int32_t)boxes[i].x, (int32_t)boxes[i].y,
                                   boxes[i].w, boxes[i].h, boxes[i].color, true);
        }

        /* 4. Alpha-blended glowing orb sprite via BLIT_RGBA + COPY_RECT thumbnail */
        if (!oc_gfx_is_mmio(gfx)) {
            int ox = cx + (int)(cos(t * 2.1) * (double)(rad * 0.7)) - 24;
            int oy = cy + (int)(sin(t * 1.6) * (double)(rad * 0.5)) - 24;
            (void)oc_gfx_blit_rgba(gfx, ox, oy, 48, 48, 48u * 4u, OC_GFX_FMT_RGBA8888,
                                   orb_rgba, sizeof(orb_rgba));
            if (W >= 256 && H >= 160) {
                (void)oc_gfx_copy_rect(gfx, ox, oy, W - 64, H - 64, 48, 48);
            }

            /* 5. Live HUD text & orbiting hardware ARGB cursor */
            char hud[160];
            snprintf(hud, sizeof(hud),
                     "OC-RISC-V GFX ACCEL  |  %dx%d  |  %.1f FPS  |  dirty=%u  skip=%u  |  frame=%d",
                     W, H, measured_fps, last_dirty, last_skipped, frame);
            (void)oc_gfx_draw_text(gfx, 12, 14, OC_RGB(235, 245, 255), 0u, 1u, hud);

            int cur_x = cx + (int)(cos(t * 1.3) * (double)(W / 4));
            int cur_y = cy + (int)(sin(t * 1.9) * (double)(H / 4));
            (void)oc_gfx_set_cursor(gfx, true, cur_x, cur_y, 0u, 0u, 0, 0, NULL);
        }

        /* 6. Tear-free double-buffered flip with tile hash diffing */
        oc_gfx_present_result_t pres;
        if (oc_gfx_present(gfx, true, &pres) != OC_GFX_OK) {
            fprintf(stderr, "oc_gfx_present failed at frame %d\n", frame);
            break;
        }
        last_dirty = pres.dirty_tiles_flipped;
        last_skipped = pres.skipped_tiles;

        frame++;
        fps_window_frames++;
        double now = now_sec();
        if (now - fps_window_start >= 0.5) {
            measured_fps = (double)fps_window_frames / (now - fps_window_start);
            fps_window_start = now;
            fps_window_frames = 0;
        }

        /* Target 20 FPS (50 ms/frame matching Minecraft server tick cadence) */
        double elapsed_ms = (now - frame_t0) * 1000.0;
        if (elapsed_ms < 50.0) {
            sleep_ms((int)(50.0 - elapsed_ms));
        }
    }

    if (!oc_gfx_is_mmio(gfx)) {
        (void)oc_gfx_set_cursor(gfx, false, 0, 0, 0u, 0u, 0, 0, NULL);
    }
    oc_gfx_close(gfx);
    printf("Rendered %d frame(s).\n", frame);
    return 0;
}
