#!/usr/bin/env python3
"""py_gfx_demo.py - Animated TrueColor 2D demo using pure-Python oc_gfx (OCG1).

Requires Tier 3 RISC-V Graphics Accelerator Card + Tier 4 TrueColor Screen.
Zero third-party libraries and zero C compiler required!

Usage:
  python3 py_gfx_demo.py [--frames N]
"""

import math
import os
import sys
import time

try:
    import oc_gfx
except ImportError:
    sys.path.insert(
        0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "python"))
    )
    import oc_gfx


def make_cursor_16():
    art = [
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
        "................",
    ]
    pixels = []
    for y, row in enumerate(art):
        for x, ch in enumerate(row):
            if ch == "X":
                pixels.append(oc_gfx.argb(255, 255, 255, 255))
            elif x > 0 and row[x - 1] == "X" and x < y < 11:
                pixels.append(oc_gfx.argb(240, 30, 200, 255))
            else:
                pixels.append(0)
    return pixels


def main():
    max_frames = 0
    args = sys.argv[1:]
    i = 0
    while i < len(args):
        if args[i] == "--frames" and i + 1 < len(args):
            max_frames = int(args[i + 1])
            i += 2
        elif args[i] in ("-h", "--help"):
            print("Usage: %s [--frames N]" % sys.argv[0])
            return 0
        else:
            i += 1

    with oc_gfx.Gfx.open() as g:
        info = g.info()
        w, h = info.width, info.height
        print(
            "Connected to OC-RV GFX (%dx%d, caps=0x%02x, turbo=%s)"
            % (w, h, info.caps, "ON" if info.turbo_mode else "OFF")
        )
        g.set_cursor(True, w // 2, h // 2, 16, 16, 0, 0, make_cursor_16())

        boxes = [
            [w * 0.15, h * 0.22, 6.0, 4.0, 120, 80, oc_gfx.argb(175, 240, 75, 95)],
            [w * 0.55, h * 0.30, -5.0, 5.5, 140, 90, oc_gfx.argb(165, 50, 215, 135)],
            [w * 0.35, h * 0.55, 7.0, -4.5, 110, 110, oc_gfx.argb(175, 70, 145, 255)],
        ]

        t0 = time.monotonic()
        frame = 0
        last_dirty = 0
        last_skip = 0
        try:
            while max_frames <= 0 or frame < max_frames:
                ft0 = time.monotonic()
                t = ft0 - t0

                g.clear(oc_gfx.rgb(14, 18, 30))
                g.fill_rect(0, 0, w, 44, oc_gfx.rgb(24, 34, 58), False)
                g.draw_line(0, 44, w - 1, 44, oc_gfx.rgb(60, 140, 220), False)

                cx, cy = w // 2, h // 2 + 16
                rad = min(w, h) // 3
                for k in range(12):
                    ang = t * 0.9 + k * (math.pi / 6.0)
                    x1 = cx + int(math.cos(ang) * rad)
                    y1 = cy + int(math.sin(ang) * rad)
                    g.draw_line(cx, cy, x1, y1, oc_gfx.argb(115, 90, 200, 255), True)

                for b in boxes:
                    b[0] += b[2]
                    b[1] += b[3]
                    if b[0] < 8 or b[0] + b[4] > w - 8:
                        b[2] = -b[2]
                        b[0] = max(8.0, min(b[0], w - 8 - b[4]))
                    if b[1] < 52 or b[1] + b[5] > h - 24:
                        b[3] = -b[3]
                        b[1] = max(52.0, min(b[1], h - 24 - b[5]))
                    g.fill_rect(int(b[0]), int(b[1]), b[4], b[5], b[6], True)

                hud = "OC-RISC-V PYTHON GFX  |  %dx%d  |  dirty=%d  skip=%d  |  frame=%d" % (
                    w,
                    h,
                    last_dirty,
                    last_skip,
                    frame,
                )
                g.draw_text(12, 14, hud, fg=oc_gfx.rgb(235, 245, 255), bg=0, scale=1)

                cur_x = cx + int(math.cos(t * 1.3) * (w // 4))
                cur_y = cy + int(math.sin(t * 1.9) * (h // 4))
                g.set_cursor(True, cur_x, cur_y)

                pres = g.present(vsync=True)
                last_dirty = pres.dirty_tiles_flipped
                last_skip = pres.skipped_tiles
                frame += 1

                elapsed = time.monotonic() - ft0
                if elapsed < 0.05:
                    time.sleep(0.05 - elapsed)
        except KeyboardInterrupt:
            pass
        finally:
            g.set_cursor(False, 0, 0)
        print("Rendered %d frame(s)." % frame)
    return 0


if __name__ == "__main__":
    sys.exit(main())
