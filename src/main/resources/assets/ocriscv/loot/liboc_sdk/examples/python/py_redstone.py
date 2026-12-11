#!/usr/bin/env python3
"""py_redstone.py - Control OC Redstone (analog, bundled, wireless) and watch live signals.

Usage:
  python3 py_redstone.py get [side]
  python3 py_redstone.py set <side> <0..15>
  python3 py_redstone.py bundled-get <side> <color>
  python3 py_redstone.py bundled-set <side> <color> <0..255>
  python3 py_redstone.py watch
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


def parse_side(token):
    if token.isdigit():
        idx = int(token)
        if 0 <= idx <= 5:
            return idx
        raise ValueError("side index must be 0..5")
    if token.lower() in oc.sides:
        return oc.sides[token.lower()]
    raise ValueError("unknown side: %r" % token)


def parse_color(token):
    if token.isdigit():
        idx = int(token)
        if 0 <= idx <= 15:
            return idx
        raise ValueError("color index must be 0..15")
    if token.lower() in oc.colors:
        return oc.colors[token.lower()]
    raise ValueError("unknown color: %r" % token)


def main():
    if len(sys.argv) < 2 or sys.argv[1] in ("-h", "--help"):
        print(__doc__.strip())
        return 0

    cmd = sys.argv[1]
    with oc.connect() as bridge:
        rs = bridge.component.redstone
        if cmd == "get":
            if len(sys.argv) >= 3:
                side = parse_side(sys.argv[2])
                print(
                    "side %d (%-6s): input=%2d  output=%2d"
                    % (side, oc.sides[side], rs.getInput(side), rs.getOutput(side))
                )
            else:
                inputs = rs.getInput()
                outputs = rs.getOutput()
                print("Redstone component: %s" % rs.address)
                for side in range(6):
                    in_v = inputs.get(side, 0) if isinstance(inputs, dict) else 0
                    out_v = outputs.get(side, 0) if isinstance(outputs, dict) else 0
                    print(
                        "  %d (%-6s): input=%2d  output=%2d"
                        % (side, oc.sides[side], in_v, out_v)
                    )
        elif cmd == "set":
            side = parse_side(sys.argv[2])
            level = int(sys.argv[3])
            prev = rs.setOutput(side, level)
            print("side %d (%s): output %s -> %d" % (side, oc.sides[side], prev, level))
        elif cmd == "bundled-get":
            side = parse_side(sys.argv[2])
            color = parse_color(sys.argv[3])
            val = rs.getBundledInput(side, color)
            print(
                "bundled side %d (%s) color %d (%s): input=%d"
                % (side, oc.sides[side], color, oc.colors[color], val)
            )
        elif cmd == "bundled-set":
            side = parse_side(sys.argv[2])
            color = parse_color(sys.argv[3])
            level = int(sys.argv[4])
            prev = rs.setBundledOutput(side, color, level)
            print(
                "bundled side %d (%s) color %d (%s): output %s -> %d"
                % (side, oc.sides[side], color, oc.colors[color], prev, level)
            )
        elif cmd == "watch":
            print("Watching redstone_changed on %s (Ctrl+C to stop)..." % rs.address)
            try:
                for ev in bridge.event.stream("redstone_changed"):
                    src = ev.args[0] if len(ev.args) > 0 else "?"
                    side = ev.args[1] if len(ev.args) > 1 else -1
                    old_v = ev.args[2] if len(ev.args) > 2 else 0
                    new_v = ev.args[3] if len(ev.args) > 3 else 0
                    print(
                        "redstone_changed [%s] side %s (%s): %s -> %s"
                        % (src, side, oc.sides.name(side), old_v, new_v),
                        flush=True,
                    )
            except KeyboardInterrupt:
                pass
        else:
            print("Unknown subcommand: %s" % cmd, file=sys.stderr)
            return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
