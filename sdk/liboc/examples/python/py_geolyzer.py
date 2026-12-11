#!/usr/bin/env python3
"""py_geolyzer.py - Scan nearby blocks with an OC Geolyzer and draw an ASCII slice.

Usage:
  python3 py_geolyzer.py [x] [z] [y] [w] [d]
  Defaults: x=-4 z=-4 y=-1 w=8 d=8 (horizontal 8x8 slice one block below geolyzer)
"""

import os
import sys

try:
    import oc
except ImportError:
    sys.path.insert(
        0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "python"))
    )
    import oc


def hardness_char(h):
    if h is None or h <= 0.0:
        return "."
    if h < 1.0:
        return ":"
    if h < 2.5:
        return "+"
    if h < 5.0:
        return "#"
    return "@"


def main():
    if len(sys.argv) >= 2 and sys.argv[1] in ("-h", "--help"):
        print(__doc__.strip())
        return 0

    x = int(sys.argv[1]) if len(sys.argv) > 1 else -4
    z = int(sys.argv[2]) if len(sys.argv) > 2 else -4
    y = int(sys.argv[3]) if len(sys.argv) > 3 else -1
    w = int(sys.argv[4]) if len(sys.argv) > 4 else 8
    d = int(sys.argv[5]) if len(sys.argv) > 5 else 8

    with oc.connect() as bridge:
        geo = bridge.component.geolyzer
        data = geo.scan(x, z, y, w, d, 1, True)
        print("Geolyzer %s slice at x=%d..%d, z=%d..%d, y=%d:" % (geo.address, x, x + w - 1, z, z + d - 1, y))
        for dz in range(d):
            row = []
            for dx in range(w):
                idx = dz * w + dx
                val = data[idx] if isinstance(data, list) and idx < len(data) else 0.0
                row.append(hardness_char(val))
            print("  z=%+3d | %s" % (z + dz, " ".join(row)))
        print("Legend: . air  : soft(<1)  + medium(<2.5)  # stone/ore(<5)  @ dense(>=5)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
