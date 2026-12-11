#!/usr/bin/env python3
"""py_ls.py - List OpenComputers computer info, components, slots, methods & docs.

Usage:
  python3 py_ls.py [-m] [-d] [type_filter]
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


def main():
    show_methods = False
    show_docs = False
    filt = None

    for arg in sys.argv[1:]:
        if arg == "-m":
            show_methods = True
        elif arg == "-d":
            show_methods = True
            show_docs = True
        elif arg in ("-h", "--help"):
            print("Usage: %s [-m] [-d] [type_filter]" % sys.argv[0])
            return 0
        else:
            filt = arg

    with oc.connect() as bridge:
        info = bridge.computer.info()
        print("Computer : %s" % (info.get("address") or "(none)"))
        print("TmpFS    : %s" % (info.get("tmpAddress") or "(none)"))
        print(
            "Uptime   : %.2f s  (worldTime: %d)"
            % (info.get("uptime", 0.0), info.get("worldTime", 0))
        )
        print(
            "Energy   : %.1f / %.1f"
            % (info.get("energy", 0.0), info.get("maxEnergy", 0.0))
        )
        print(
            "Memory   : %d / %d KiB free"
            % (info.get("freeMemory", 0) // 1024, info.get("totalMemory", 0) // 1024)
        )
        users = info.get("users") or []
        if users:
            print("Users    : %s" % " ".join(users))
        print()

        comps = bridge.component.list(filter=filt)
        print("%-20s  %-36s  %s" % ("TYPE", "ADDRESS", "SLOT"))
        print("%-20s  %-36s  %s" % ("-" * 20, "-" * 36, "-" * 4))
        for addr, ctype in comps.items():
            slot = bridge.component.slot(addr)
            print("%-20s  %-36s  %d" % (ctype, addr, slot))
            if show_methods:
                methods = bridge.component.methods(addr)
                for mname, meta in sorted(methods.items()):
                    flags = ["direct" if meta.get("direct") else "sync"]
                    if meta.get("getter"):
                        flags.append("get")
                    if meta.get("setter"):
                        flags.append("set")
                    line = "    %-24s [%s]" % (mname, ",".join(flags))
                    if show_docs and meta.get("doc"):
                        line += "  %s" % meta["doc"]
                    print(line)
        print("\nTotal: %d component(s)" % len(comps))
    return 0


if __name__ == "__main__":
    sys.exit(main())
