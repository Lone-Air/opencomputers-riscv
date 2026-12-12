# liboc — OpenComputers RISC-V C11 & Python 3 SDK (v0.15.1)

Zero-dependency **pure C11** (`liboc.so.1` / `liboc.a`) and **pure Python 3 stdlib** (`oc` / `oc_gfx`) SDK for unprivileged RISC-V Linux programs running on **OpenComputers RISC-V**:

- **OC World Bridge (`OCB1`, up to 1 MiB payload)** over VirtIO-Console multiport `"org.ocriscv.bridge"` (requires Tier 2 **OC World Bridge Card**, `ocriscv:card_oc_bridge`):
  - Full `OcValueCodec` typed values (`nil`, `bool`, `int64`, `double`, `string`, `bytes`, `array`, `map`, `userdata` handles, `NBTTagCompound`).
  - Full official OC world-block compatibility: non-locking `BridgeContext` (pausing callbacks like `redstone.setOutput`, `hologram.setRaw`, `transposer.transferFluid` never freeze Linux), full `Value` userdata protocol (`call` / `apply` / `unapply` / `doc` / `invoke` / `methods` / `dispose`, supporting `ItemStackArrayValue` & GTNH AE2 `NetworkContents`), 1-based table normalization for arrays while preserving 0-based side/color maps, `oc.sides` / `oc.colors` constants, blocking `signal_pull`, and real-time `0x8022` async signal streaming.
- **2D Graphics Accelerator (`OCG1`)** over VirtIO-Console multiport `"org.ocriscv.gfx"` (with optional root `/dev/mem` MMIO fallback in C; requires Tier 3 **RISC-V Graphics Accelerator Card**, `ocriscv:card_gfx_accel` + Tier 4 TrueColor Screen):
  - Double-buffered tear-free `clear`, `fill_rect` (with alpha blend), `copy_rect`, `draw_line`, `blit`, `draw_text`, `set_cursor`, and `present`.

## Quick Start in Alpine Linux (In-Game Floppy)

Craft the **OC-RISC-V SDK (liboc)** loot floppy (`Floppy + Book`), insert it into a Disk Drive (exposed as a VirtIO-SCSI block device such as `/dev/sda` — check `lsblk`), and mount it:

```sh
mkdir -p /mnt/sdk && mount /dev/sda /mnt/sdk
```

### Option A — Instant Pure-Python 3 SDK (Zero C Compiler Required!)

```sh
apk add python3
sh /mnt/sdk/install.sh
python3 /mnt/sdk/examples/python/py_ls.py -m
```

```python
import oc

rs = oc.component.redstone
rs.setOutput(oc.sides.top, 15)

with oc.component.transposer.getAllStacks(oc.sides.north) as stacks:
    for stack in stacks:
        if stack:
            print(stack["name"], stack["size"])
```

### Option B — C11 Shared Library (`liboc.so.1`) & Static Library (`liboc.a`)

```sh
apk add gcc musl-dev make
sh /mnt/sdk/install.sh              # builds & installs liboc.so.1, liboc.a, headers, liboc.pc (+ Python if installed)
```

Or build in a writable copy:

```sh
cp -r /mnt/sdk ~/liboc && cd ~/liboc
make shared static examples-shared # or `make` for static examples
sudo make install                  # PREFIX=/usr/local
```

Compile your own C programs dynamically against `liboc.so`:

```sh
gcc -O2 my_app.c -loc -o my_app
# or via pkg-config:
gcc -O2 my_app.c $(pkg-config --cflags --libs liboc) -o my_app
```

## Migrating Existing Alpine `/dev/ttyS0` Disks to `/dev/hvc0` (`setup-console.sh`)

Fresh Alpine Linux installs booted from the UEFI Live ISO (v0.14.1+) automatically boot on VirtIO-Console `/dev/hvc0` with exact hardware `TIOCGWINSZ` (e.g. `200×75` / `160×50`) and live `SIGWINCH` resize support before `tmux`/`ncurses` starts.

If you have an **existing `.svhd` disk** installed on `/dev/ttyS0` (where `tmux` starts with an `80×23` pane inside a full-width status bar), run the included idempotent helper from the mounted SDK floppy as root and reboot:

```sh
sh /mnt/sdk/setup-console.sh
reboot
```

It updates `/etc/inittab` (`hvc0` getty with `xterm-256color`), adds `hvc0` to `/etc/securetty`, configures `console=ttyS0 console=hvc0` (and ensures `virtio_console` in `modules=`) in `/etc/default/grub`, runs `grub-mkconfig -o /boot/grub/grub.cfg` when present, and installs `/etc/profile.d/oc-resize.sh` as a safe `/dev/ttyS0` fallback.

- **T4 Mouse Mode Note**: Use **T4 `Auto` or `Text` mode** for terminal mouse (`tmux` with `set -g mouse on`, `nano -m`, `htop`). **T4 `Pixel` mode** routes pointer events directly to Linux `evdev` `/dev/input/event1` (for Xorg `xf86-input-libinput` + `eudev`, Wayland, SDL2, or `gpm -t evdev -m /dev/input/event1`), which kernel `fbcon` (`tty1`) does not consume.

## Included C Examples (`examples/`)

- `oc_ls [-m] [-d] [filter]` — Inspect computer stats, components, slots, methods & docs.
- `oc_invoke <type_or_addr> <method> [args...]` — Invoke any OC component method from the shell.
- `oc_redstone get|set|watch ...` — Control Redstone I/O and watch live `redstone_changed` events.
- `oc_events [filter]` — Stream all real-time OC signals via `oc_signal_subscribe()` + `poll()`.
- `oc_gfx_demo [--frames N]` — 20 FPS animated alpha-blended TrueColor 2D & hardware cursor demo.

## Included Python 3 Examples (`examples/python/`)

- `py_ls.py [-m] [-d] [filter]` — Computer info, components, slots, methods & docs.
- `py_redstone.py get|set|bundled-get|bundled-set|watch ...` — Analog & bundled Redstone + live stream.
- `py_transposer.py [side]` — Stream inventories with `ValueProxy` (`with` auto-dispose, iteration & indexing).
- `py_geolyzer.py [x z y w d]` — Scan nearby blocks and draw an ASCII hardness slice.
- `py_gfx_demo.py [--frames N]` — Pure-Python TrueColor 2D animated demo via `oc_gfx.Gfx`.
- `py_burn.py` (`python/py_burn.py`, `examples/python/py_burn.py`, installed as `oc-burn` & `py_burn.py` in `$PREFIX/bin`) — Zero-dependency pure-Python 3 Linux `SG_IO` optical disc burner with automatic `/dev/sr*` burner detection (list drives, inspect drive/disc, burn `.iso`, Test Write `--test`, finalize, and erase `-RW` without installing `xorriso`).

## Burning Real Optical Discs from Linux (`/dev/sr0`, MMC-3/5)

Connect an **Optical Disc Burner** (`ocriscv:optical_burner`, supplied with OC power) with a blank `CD-R`/`CD-RW`/`DVD-R`/`DVD-RW`/`EVD-R`/`EVD-RW` disc. Connected Optical Disc Burners always enumerate first at SCSI Target 0 (`/dev/sr0`, `/sys/block/sr0/ro == 0`), while standard read-only **Optical Drives** (`ocriscv:optical_drive`) follow (`/dev/sr1`, `ro == 1`).

### Option 1 — Zero-Dependency Built-In `oc-burn` / `py_burn.py` (Works Offline!)

Running `sh /mnt/sdk/install.sh` (or `make install`) installs executable `oc-burn` and `py_burn.py` directly into `/usr/local/bin/` (and both are also available directly on the SDK floppy at `/mnt/sdk/python/py_burn.py` and `/mnt/sdk/examples/python/py_burn.py`). Omitting the device path automatically selects the first writable Optical Disc Burner:

```sh
oc-burn list
oc-burn info
oc-burn burn my_backup.iso                 # auto-detects burner (or: oc-burn burn /dev/sr0 my_backup.iso)
oc-burn burn my_backup.iso --blank         # auto-erase a non-blank -RW disc before burning
mount -t iso9660 /dev/sr0 /mnt && ls /mnt
# Rewritable (-RW) discs can be erased and reused:
umount /mnt && oc-burn blank               # or: python3 /mnt/sdk/python/py_burn.py blank /dev/sr0
```

### Option 2 — Standard Linux Tools (`xorriso`, `growisofs`, `wodim`)

```sh
apk add xorriso
# Build & burn an ISO 9660 directory directly onto CD/DVD/EVD (TAO or DAO/SAO):
xorriso -as cdrecord -v dev=/dev/sr0 -dao my_image.iso
# Or author + burn on the fly:
xorriso -dev /dev/sr0 -blank as_needed -volid MY_DISC -map /path/to/files / -commit
mount -t iso9660 /dev/sr0 /mnt
# Inspect CD-R/CD-RW ATIP or blank rewritable media directly:
xorriso -as cdrecord -atip dev=/dev/sr0
xorriso -dev /dev/sr0 -blank as_needed
# DVD/EVD burning with growisofs or CD burning with wodim also work natively:
growisofs -dvd-compat -Z /dev/sr0=my_image.iso
wodim dev=/dev/sr0 -v -dao my_image.iso
```

Burned discs persist across world saves in `<worldSave>/ocriscv/burned_isos/<uuid>.iso` and can be moved into any read-only **Optical Drive** or another computer for Linux `/dev/srX`, OpenComputers Lua/BIOS `Iso9660FileSystem`, or UEFI El Torito booting.
