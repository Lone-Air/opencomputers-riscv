# liboc — OpenComputers RISC-V C11 SDK

Zero-dependency pure C11 library for unprivileged RISC-V Linux programs running on **OpenComputers RISC-V**:

- **`include/oc.h` (`OCB1`)** — OpenComputers World Bridge over VirtIO-Console multiport `"org.ocriscv.bridge"` (requires Tier 2 **OC World Bridge Card**, `ocriscv:card_oc_bridge`).
  - Full `OcValueCodec` typed value API (`oc_val_t`: nil, bool, int64, double, string, bytes, array, map, userdata handles).
  - Computer info, beep, power (shutdown/reboot), component discovery/methods/docs, direct & server-marshaled `oc_invoke` / `oc_invoke_v`, userdata value lifecycle, `oc_signal_pull` / `oc_signal_push`, async `oc_signal_subscribe` + `poll()` event loop, and redstone/modem wrappers.
- **`include/oc_gfx.h` (`OCG1`)** — Hardware 2D Graphics Accelerator over VirtIO-Console multiport `"org.ocriscv.gfx"` with optional root `/dev/mem` (`0x1000E000`) MMIO fallback (requires Tier 3 **RISC-V Graphics Accelerator Card**, `ocriscv:card_gfx_accel` + Tier 4 TrueColor Screen).
  - Double-buffered tear-free `oc_gfx_clear`, `oc_gfx_fill_rect` (with alpha blend), `oc_gfx_copy_rect`, `oc_gfx_draw_line`, `oc_gfx_blit_rgba`, `oc_gfx_draw_text`, `oc_gfx_set_cursor`, and `oc_gfx_present`.

## Quick Start in Alpine Linux (In-Game Floppy)

Craft the **OC-RISC-V C SDK (liboc)** loot floppy (`Floppy + Book`), insert it into a Disk Drive, and run:

```sh
apk add gcc musl-dev make
mkdir -p /mnt/sdk && mount /dev/vdb /mnt/sdk
cp -r /mnt/sdk ~/liboc && cd ~/liboc
make
```

## Included Examples

- `./examples/oc_ls [-m] [-d] [filter]` — Inspect computer stats, components, slots, methods & docs.
- `./examples/oc_invoke <type_or_addr> <method> [args...]` — Invoke any OC component method from the shell.
- `./examples/oc_redstone get|set|watch ...` — Control Redstone I/O and watch live `redstone_changed` events.
- `./examples/oc_events [filter]` — Stream all real-time OC signals via `oc_signal_subscribe()` + `poll()`.
- `./examples/oc_gfx_demo [--frames N]` — 20 FPS animated alpha-blended TrueColor 2D & hardware cursor demo.
