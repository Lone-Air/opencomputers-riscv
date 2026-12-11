#!/usr/bin/env python3
"""py_transposer.py - Inspect chest inventories via Transposer / Inventory Controller.

Demonstrates OpenComputers ValueProxy userdata iteration (__iter__ -> OP_VALUE_CALL),
indexing (__getitem__ -> OP_VALUE_APPLY), and automatic handle disposal ('with').

Usage:
  python3 py_transposer.py [side]
  python3 py_transposer.py transfer <src_side> <dst_side> [count] [src_slot] [dst_slot]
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
        return int(token)
    return oc.sides[token.lower()]


def main():
    if len(sys.argv) >= 2 and sys.argv[1] in ("-h", "--help"):
        print(__doc__.strip())
        return 0

    with oc.connect() as bridge:
        if bridge.component.is_available("transposer"):
            inv = bridge.component.transposer
        else:
            inv = bridge.component.inventory_controller

        if len(sys.argv) >= 4 and sys.argv[1] == "transfer":
            src_side = parse_side(sys.argv[2])
            dst_side = parse_side(sys.argv[3])
            args = [src_side, dst_side]
            for extra in sys.argv[4:7]:
                args.append(int(extra))
            moved = inv.transferItem(*args)
            print("Transferred %s item(s) (%s -> %s)" % (moved, oc.sides[src_side], oc.sides[dst_side]))
            return 0

        side = parse_side(sys.argv[1]) if len(sys.argv) >= 2 else oc.sides.top
        name = inv.getInventoryName(side)
        size = inv.getInventorySize(side)
        print("Inventory on %s (%d): %s (%s slots)" % (oc.sides[side], side, name, size))

        with inv.getAllStacks(side) as stacks:
            total_slots = stacks["n"]
            print("Streaming %s slot(s) via ValueProxy:" % total_slots)
            non_empty = 0
            for slot_idx, item in enumerate(stacks, start=1):
                if isinstance(item, dict) and item:
                    non_empty += 1
                    print(
                        "  [%2d] %s:%s x%s  (%s)"
                        % (
                            slot_idx,
                            item.get("name", "?"),
                            item.get("damage", 0),
                            item.get("size", 0),
                            item.get("label", ""),
                        )
                    )
            print("Non-empty slots: %d" % non_empty)
    return 0


if __name__ == "__main__":
    sys.exit(main())
