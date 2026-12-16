# OpenComputers RISC-V (`ocriscv`)

**English** | [简体中文](README_zh.md)

[![Build](https://github.com/fQwQf/opencomputers-riscv/actions/workflows/build.yml/badge.svg)](https://github.com/fQwQf/opencomputers-riscv/actions/workflows/build.yml)
[![Release](https://img.shields.io/badge/GitHub-Releases-blue.svg)](https://github.com/fQwQf/opencomputers-riscv/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.7.10%20(Forge%20%2F%20GTNH)-brightgreen.svg)](https://github.com/fQwQf/opencomputers-riscv)
[![License: MIT](https://img.shields.io/badge/license-MIT-yellow.svg)](LICENSE)

**OpenComputers RISC-V** turns OpenComputers computers and server racks in Minecraft 1.7.10 into genuine 64-bit RISC-V (`RV64GCV` + `Sv39` + `MTTCG SMP` + `x86-64 / AArch64 TCG-JIT`) virtual machines capable of booting real Linux distributions (Alpine, Debian, etc.) and LiberNT via genuine TianoCore EDK II UEFI — complete with multi-block 24-bit TrueColor displays, full-duplex virtual audio, multi-cable OC-interop networking, optical/HDD/RAID storage, and an OpenComputers world-interaction bridge.


---
This fork of [Lone-Air/opencomputers-riscv](https://github.com/Lone-Air/opencomputers-riscv) adds native Linux AArch64 support. Download `ocriscv-jars` from a successful [Actions run](https://github.com/fQwQf/opencomputers-riscv/actions/workflows/build.yml), unzip it and install `ocriscv-<version>.jar` in `mods/`. Skip the `-dev`, `-sources` and `-api` files. One mod JAR contains all three native libraries.


## Features & Highlights

### CPU & Virtualization Engine
- **Complete 64-bit RISC-V ISA**: `RV64IMAFDCV` (full `314/314` RVV 1.0 vector operations) + `Zba`/`Zbb`/`Zbs` bit manipulation + `Sv39` 3-level MMU + M/S/U privilege modes + Host SBI v1.0.
- **QEMU `virt`-Compatible Hardware Platform**: SiFive CLINT, PLIC, NS16550A UART, SiFive Syscon, Goldfish RTC, PCIe ECAM + VirtIO-PCI 1.0, USB xHCI (HID & Mass Storage), and automatic FDT (`.dtb`) generation with boot entropy.
- **1–8 Hart MTTCG SMP**: Symmetric multi-core RISC-V execution on decoupled background vCPU daemon threads with sub-millisecond `WFI` wakeup and zero server main-thread lock contention.
- **Native acceleration** on Linux x86-64, Linux AArch64 and Windows x86-64 supports both the C11 interpreter and JIT. If the native library cannot load, the emulator uses Java.
- **Live Analyzer Telemetry**: Right-click any RISC-V Computer Case, Server Rack, or Network Conduit with an OpenComputers Analyzer to inspect execution mode (TCG JIT / C / Java), live MIPS, duty cycle, JIT stats, network IP/MAC, audio endpoints, and conduit wiring.
- **Zero-Lag Persistence & World Protection**:
  - 45-second autosaves write `< 20 KiB` of chunk NBT without dumping guest RAM.
  - Crash-safe external atomic VM snapshots (`<world>/ocriscv/snapshots/<uuid>.ocsnap`) preserve live VMs across server restarts and chunk unloads.
  - Automatic Anvil `.mca` region compactor safely reclaims bloated legacy dead sectors on server startup and shutdown.

### Firmware & Booting
| Item | Recipe / Access | Description |
|---|---|---|
| **EEPROM (EDK II UEFI)** | Any OC EEPROM + Redstone Repeater | Genuine TianoCore EDK II `RISCV_VIRT` UEFI firmware (`>= 64 MiB` RAM). Supports `F2`/`ESC` Setup & Boot Manager, persistent CFI01 NVRAM (`<world>/ocriscv/uefi_vars/`), GOP graphics, and zero-HDD boot. Write `"reset-nvram"` to EEPROM data to factory-reset NVRAM. |
| **EEPROM (RISC-V Linux)** | OC EEPROM + Compass | Fast built-in lightweight UEFI / El Torito / GPT / MBR / GRUB2 / Linux EFI-stub & direct kernel bootloader (`OCLINUX1`). |
| **EEPROM (RISC-V BIOS)** | OC EEPROM + Redstone Torch | Lightweight M-mode RV64IMAC bootloader for bare-metal binaries and built-in Live CDs. |
| **RiscOS (RISC-V)** | OC Floppy + Redstone Torch | Bootable native RV64IMAC mini-OS floppy with interactive shell (`help`, `info`, `ls`, `cat`, `lsdev`, `reboot`, `shutdown`). |

### Display, Graphics & Remote Control
- **Tier 4 TrueColor Screen (`ocriscv:screen_t4`)**:
  - 24-bit per-pixel multi-block display up to `8×6` blocks / `1920×1200` (all 12 orientations with connected side/back textures) — fully compatible with **Angelica OpenGL & Vulkan**.
  - Exposes VirtIO-GPU 2D (live hot-resize & hardware cursor), Bochs VBE, Linux `/dev/fb0`, UEFI GOP, and split VirtIO-Input keyboard & absolute mouse/tablet.
  - Zero-copy direct swapchain in singleplayer; adaptive multiplayer streaming combining lossless Stream V3 and native pure-C11 **H.264 Stream V4**.
  - Full host-to-VM clipboard paste, interactive `Auto / Text / Pixel` mode & resolution controls, and VMware/QEMU-style **VM Input Capture** passthrough with configurable release hotkey (`Right Ctrl` / `Ctrl+Alt`) and `Ctrl+Alt+Del` button.
- **RISC-V Graphics Accelerator Card (Tier 3) (`ocriscv:card_gfx_accel`)**: Unlocks Turbo T4 streaming (up to 12 packets/tick), hardware 2D blitter/DMA (`0x1000E000`), and the unprivileged Linux `org.ocriscv.gfx` acceleration channel.
- **Smart Terminal (`ocriscv:smart_terminal`) & Smart Terminal Server (`ocriscv:smart_terminal_server`)**: Wireless handheld Tier 4 TrueColor display and keyboard. Pair with a rack-mounted Smart Terminal Server (up to 4 paired terminals) or directly with any Tier 4 Screen (`Shift+Right-Click`) for simultaneous, non-blocking remote mirroring alongside physical displays.

### Full-Duplex Virtual Audio
- **RISC-V Sound Card (Tier 2) (`ocriscv:card_sound`)**: Full-duplex 48 kHz virtual audio with an 8-tap Kaiser polyphase resampler and selectable hardware modes (Right-Click in air to cycle, reboot VM to apply):
  - `Auto (UAC 1.0 / VirtIO-Sound)`
  - `USB Audio 1.0 (xHCI Port 3)`
  - `VirtIO-Sound (MMIO)`
  - `PCI Intel AC'97 (8086:2415)`
  - `PCI Intel HD Audio (8086:2668)`
  - `ISA Sound Blaster 16 (DSP 4.05)`
- **Audio Peripherals**:
  - **Audio Speaker (`ocriscv:speaker`)**: Directional 3D spatialized speaker configurable via the OC `riscv_speaker` component (`volume`, `maxRange`, `muted`).
  - **Portable Speaker (`ocriscv:portable_speaker`)**: Wireless wearable speaker that plays directly from your inventory or Baubles slot without needing to be held.
  - **Stereo Headphones (`ocriscv:headphones`) & Boom-Mic Headset (`ocriscv:headset`)**: Private wireless stereo playback (plus push-to-toggle boom microphone on the Headset). Works held, equipped in the **Helmet armor slot**, or in optional **Baubles / Baubles-Expanded** slots.
  - **Studio Microphone (`ocriscv:microphone`)**: Standalone directional room microphone capturing opt-in push-to-talk players with smooth 3D distance attenuation.
- **Low-Latency Transport**: Zero-copy direct ring-buffer passthrough in singleplayer; pure-C11 RFC 6716 **Opus** (with IMA-ADPCM fallback) streaming in multiplayer.

### Networking
- **VirtIO-Net + OC Internet Card NAT**: Automatically attaches `eth0` when an OpenComputers Internet Card is present and allowed by OC config — providing non-blocking user-mode NAT (`10.0.2.0/24`, gateway/DHCP/DNS `10.0.2.2`, ARP/DHCP/DNS/TCP/UDP/ICMP), plus optional in-game VM↔VM L2 Ethernet LAN (`10.0.0.0/8`) and VM↔OC-Lua modem bridge.
- **Multi-Cable & Multi-Jack Network Conduit**:
  - **Patch Cable (`ocriscv:network_cable`)**: Up to **8 independent isolated dyeable cables** inside a single `ocriscv:network_conduit` block, with smart crosshair turning, same-block bridges, and closed rings.
  - **Network Jack (`ocriscv:network_jack`)**: Up to **24 component-isolated RJ45 jacks** per block (4 per face) — bridge network traffic across Cases, Racks, Switches, and Relays without sharing OpenComputers component limits.
  - **Wire Cutter (`ocriscv:wire_cutter`)**: Precision tool for cutting, splitting, bridging, and opening/closing same-block cable rings with red/green visual previews.

### Storage & Optical Ecosystem
- **High-Capacity HDDs & OC RAID**: 9 sparse `.svhd` Hard Disk Drives (`ocriscv:large_hdd`: `128 MB`, `256 MB`, `512 MB`, `1 GB`, `4 GB`, `8 GB`, `16 GB`, `32 GB`, `64 GB`) with full 64-bit addressing (up to `256 GiB` sparse disks) and native **OpenComputers RAID** support up to **`192 GB`** (`3×64 GB`).
- **High-Capacity Memory**: 6 Memory sticks (`ocriscv:large_memory`: `16 MB`, `32 MB`, `64 MB`, `128 MB`, `256 MB`, `512 MB`) backed by 64-bit demand-paged sparse RAM (untouched pages use zero host RAM).
- **Hot-Plug Block & Optical Bus**: VirtIO-Blk for boot HDDs (`/dev/vd*`) + VirtIO-SCSI & xHCI USB Mass Storage for live hot-plugging of optical drives (`/dev/sr*`), bidirectional VFAT OC floppies, and external HDDs (`/dev/sd*`).
- **Optical Storage Machines**:
  - **Optical Disc Drive (`ocriscv:optical_drive`)**: Read-only drive for booting and mounting CD/DVD/EVD discs.
  - **Optical Disc Burner (`ocriscv:optical_burner`)**: Powered laser burner supporting real Linux `/dev/srX` MMC-3/5 burning & erasing (`xorriso`, `growisofs`, `wodim`, or bundled `oc-burn`), GUI server ISO burning, and RISC-V custom disc authoring.
  - **Optical Disc Maker (`ocriscv:disc_maker`)**: Powered disc fabricator producing all 9 media types (**CD** `700 MB`, **DVD** `4.7 GB`, **EVD** `8.5 GB` × `ROM` / `-R` / `-RW`) plus 3 built-in bootable Live CDs (`Alpine-RV 3.20`, `TinyCore-RV 15`, `Debian-RV 12`), with full **GTNH NEI Unofficial** recipe and catalyst integration.
- **Data Downloader (`ocriscv:data_downloader`)**: Streams 8 virtual disk formats from `config/ocriscv/disks/` onto Large HDDs or connected OC RAIDs with sparse zero-skipping and crash-safe atomic commits:
  - `.svhd`, `.raw` / `.img`, `.img.gz` / `.raw.gz`, `.qcow2`, `.vhd`, `.vhdx`, `.vmdk`, `.vdi`.
- **Hard Drive Data Eraser (`ocriscv:data_eraser`)**: Powered magnetic wiper (`100 OC` per wipe) that cleanly erases OC HDDs (T1–T3 and Large) or OC RAIDs and frees world-save `.svhd` files while protecting disks mounted by running VMs.

### OpenComputers World Bridge & SDK
- **OC World Bridge Card (Tier 2) (`ocriscv:card_oc_bridge`)**: Exposes OpenComputers components (Redstone I/O, Transposers, Geolyzers, Holograms, Modems, etc.) and live signals to Linux via the `org.ocriscv.bridge` multiport channel (`OCB1`, up to `1 MiB` frames, non-blocking `BridgeContext`, full `Value` userdata support).
- **OC-RISC-V SDK Floppy (`ocriscv:floppy_liboc_sdk`)**: Craft with `OC Floppy + Book`, mount in Linux, and run `sh /mnt/sdk/install.sh` to install:
  - Pure-Python 3 stdlib `oc` and `oc_gfx` modules (zero C compiler required),
  - C11 `liboc.so` / `liboc.a` shared & static library (`pkg-config` ready),
  - `oc-burn` zero-dependency SCSI disc burning CLI, `setup-console.sh`, and 11 ready-to-run examples.

---

## Requirements & Compatibility

| Component | Requirement | Notes |
|---|---|---|
| **Minecraft** | `1.7.10` | Forge `10.13.4.1614` / GTNH `2.7+` / `2.9+` |
| **OpenComputers** | **Required** | GTNH OpenComputers `1.13.3+` |
| **Java Runtime** | Java 8 or Java 17–25 | Compiled to Java 8 bytecode; fully compatible with `lwjgl3ify` |
| **Baubles / Baubles-Expanded** | Optional | Enables equipping Headphones, Headset, and Portable Speaker in Baubles slots |
| **NotEnoughItems (GTNH Unofficial)** | Optional | Adds Optical Disc Maker recipes, built-in Live CD presets, and catalyst lookup |
| **Angelica** | Optional | Full OpenGL & Vulkan compatibility for Tier 4 TrueColor Screen rendering |

> All optional integrations are zero hard dependency — `ocriscv` runs cleanly with only Forge and OpenComputers installed.

### Enabling JIT on Linux ARM64

Run a little-endian AArch64 JVM on the server or singleplayer instance hosting the world. The bundled ARMv8-A library requires glibc 2.27 or later. The guest ISA remains RV64GCV.

| Mode in `config/ocriscv.cfg` | `enableNativeAccelerator` | `enableNativeJit` |
|---|---|---|
| JIT (default) | `true` | `true` |
| C interpreter | `true` | `false` |
| Java interpreter | `false` | Either |

Check the active mode with the OC Analyzer. If it reports Java, check the JVM architecture and whether the JVM temporary directory permits loading shared libraries. If it reports C with JIT enabled, check whether the host permits executable memfd mappings.

---

## Quick Start Guide

### 1. Installation & Switching to RISC-V
1. Place `ocriscv-1.0.0.jar` into your `mods/` folder (alongside OpenComputers).
2. Craft or obtain any vanilla OpenComputers CPU (Tier 1–3 or Creative), hold it in your hand, and **Shift+Right-Click** to switch its architecture to **`RISC-V (RV64GC)`**.
3. Insert the CPU, RAM (`64 MB–512 MB` recommended for Linux/EDK II), a GPU, a Hard Disk Drive, and an EEPROM into a Computer Case or Server Rack, then attach a Screen and Keyboard.

### 2. Booting a Linux ISO or Virtual Disk Image

**Option A — Boot & Install from a `riscv64` Linux ISO**
1. Copy a standard `riscv64` `.iso` image (e.g., Alpine Linux or Debian `riscv64`) into `config/ocriscv/isos/` on the server (or local instance).
2. Power an **Optical Disc Maker**, select the `.iso`, and press it onto a read-only `CD-ROM` / `DVD-ROM` / `EVD-ROM` (or burn it to a `-R`/`-RW` disc in an **Optical Disc Burner**).
3. Place the disc into a connected **Optical Disc Drive**, insert **`EEPROM (EDK II UEFI)`** (or **`EEPROM (RISC-V Linux)`**) and a Large HDD (`512 MB – 64 GB`), and power on the computer.
4. With `EEPROM (EDK II UEFI)`, press **`F2`** or **`ESC`** during POST to open the TianoCore UEFI Setup / Boot Manager. After installing Linux to `/dev/vda`, eject the ISO and reboot to boot directly from the HDD.

**Option B — Flash a Pre-Built Virtual Disk Image**
1. Place a virtual disk image (`.svhd`, `.raw`, `.img`, `.img.gz`, `.qcow2`, `.vhd`, `.vhdx`, `.vmdk`, or `.vdi`) into `config/ocriscv/disks/`.
2. Connect a **Data Downloader** to OC power, insert a Large HDD (or click `<`/`>` to select a connected OC RAID), pick the image, and click **Download**.
3. Move the flashed HDD into your RISC-V computer (with `EEPROM (EDK II UEFI)` or `EEPROM (RISC-V Linux)`) and boot.

### 3. Audio, Networking, Smart Terminal & World Bridge SDK
- **Audio**: Install a **RISC-V Sound Card** (Right-Click in air before inserting to pick `Auto`, `USB Audio 1.0`, `VirtIO-Sound`, `PCI AC'97`, `PCI HDA`, or `ISA SB16`). Connect an **Audio Speaker** / **Studio Microphone**, or **Shift+Right-Click** the Case/Rack/Speaker with **Headphones**, **Boom-Mic Headset**, or **Portable Speaker** to pair (Right-Click air to toggle power; `M` or Shift+Right-Click air to toggle Headset boom mic).
- **Networking**: Insert an OpenComputers **Internet Card** for `eth0` NAT internet access, and wire computers together with **Patch Cables**, **Network Jacks**, and OC Switches/Relays for isolated multi-lane networking and VM↔VM LAN.
- **Smart Terminal**: Mount a **Smart Terminal Server** in an OC Server Rack (wired to a RISC-V Server) and Right-Click its slot with a **Smart Terminal** — or **Shift+Right-Click** any Tier 4 Screen — then Right-Click air to open the wireless TrueColor console from up to 64 blocks away.
- **OC World Bridge & SDK**: Install an **OC World Bridge Card**, insert the crafted **OC-RISC-V SDK** floppy into a Disk Drive, and run inside Linux:
  ```sh
  mkdir -p /mnt/sdk && mount /dev/sda /mnt/sdk
  apk add python3            # or gcc musl-dev make for C11 liboc.so
  sh /mnt/sdk/install.sh
  ```
  ```python
  import oc

  oc.component.redstone.setOutput(oc.sides.top, 15)
  with oc.component.transposer.getAllStacks(oc.sides.north) as stacks:
      for item in stacks:
          if item:
              print(item["name"], item["size"])
  ```

---

## Configuration & Custom Recipes

### `config/ocriscv.cfg`
Key server/client options under `general`:

| Option | Default | Range / Values | Description |
|---|---|---|---|
| `unlimitedExecutionSpeed` | `true` | `true` / `false` | Run at full native/JIT speed bounded only by cooperative `maxSliceMillis` slices |
| `maxSliceMillis` | `40` | `5..500` ms | Wall-clock cooperative CPU slice duration |
| `maxRamMiB` | `1024` | `1..16384` MiB | Maximum guest RAM per VM (up to `16 GiB`, demand-paged) |
| `smpHarts` | `0` | `0..8` | MTTCG SMP vCPUs (`0` = auto up to 4 on T3/Creative; `1` = single-hart fast path) |
| `enableDecoupledVcpuThread` | `true` | `true` / `false` | Run Linux/EDK II harts on dedicated background daemon threads |
| `enableNativeAccelerator` / `enableNativeJit` | `true` / `true` | `true` / `false` | Enable bundled C11 JNI engine and x86-64 / AArch64 TCG-JIT |
| `defaultUefiEngine` | `builtin` | `builtin` / `edk2` | Default UEFI engine for `EEPROM (RISC-V Linux)` (`EEPROM (EDK II UEFI)` always uses EDK II) |
| `uefiBootTimeoutSeconds` | `3` | `0..30` s | TianoCore EDK II boot menu countdown (`fw_cfg` `etc/boot-menu-wait`) |
| `t4ScreenMaxWidth` / `t4ScreenMaxHeight` | `8` / `6` | `1..16` blocks | Maximum Tier 4 TrueColor Screen multiblock dimensions |
| `screenT4VideoCodec` / `screenT4H264Qp` | `auto` / `26` | `auto`/`h264`/`stream_v3`, QP `10..42` | Multiplayer T4 streaming video codec & H.264 quality |
| `vmInputReleaseKey` | `BOTH` | `BOTH`, `RCTRL`, `CTRL_ALT`, `RALT`, `SCROLL` | Hotkey to release VM Input Capture back to Minecraft |
| `audioHeadphoneRange` / `smartTerminalRange` | `64` / `64` | `8..256` blocks | Maximum wireless range for audio wearables and Smart Terminals |
| `audioOpusStereoBitrateKbps` / `audioOpusMonoBitrateKbps` | `96` / `64` | `16..256` kbps | Multiplayer RFC 6716 Opus audio bitrates |
| `diskFlushMode` | `COALESCED` | `COALESCED` / `STRICT` | `.svhd` flush strategy (~250 ms coalesced sync vs strict sync per barrier) |
| `enableCustomRecipes` | `true` | `true` / `false` | Load/generate `config/ocriscv/recipes.json` |
| `enableAutoRegionCompaction` | `true` | `true` / `false` | Compact bloated Anvil `.mca` region files on startup/stop (`regionCompactionMinDeadMiB=8`, `regionCompactionMinDeadPercent=50`) |

### Custom Crafting Recipes (`config/ocriscv/recipes.json`)
On first launch, `ocriscv` generates `config/ocriscv/recipes.json` containing all **40 built-in crafting recipes** across 8 categories (EEPROMs & floppies, optical & storage machines, display/GPU/bridge cards, 9 HDDs, 6 Memory modules, networking, audio devices, and Smart Terminal).

Modpack authors and server admins can customize patterns, ingredients, output counts, or disable individual recipes with `"enabled": false` without modifying the mod JAR. Supported item tokens:
- `minecraft:item[:meta]` or `modid:item[:meta]` (`*` wildcard meta on ingredients)
- `ore:oreDictName` (OreDictionary ingredients)
- `oc:ocItemName` (OpenComputers items)
- Special stacks: `ocriscv:eeprom_bios`, `ocriscv:eeprom_linux`, `ocriscv:eeprom_edk2`, `ocriscv:floppy_riscos`, `ocriscv:floppy_liboc_sdk`
- Fallback chains with `|`, e.g. `"oc:chip2|ore:ingotGold|minecraft:gold_ingot"`

Delete `config/ocriscv/recipes.json` to regenerate defaults, or set `enableCustomRecipes=false` in `config/ocriscv.cfg` to ignore it.

---

## Building from Source

### Prerequisites
- **JDK 17 / 21 / 25** (`.java-version` uses JDK 25; Jabel compiles mod classes to Java 8 bytecode for Minecraft 1.7.10).
- *(Optional, only if modifying C/JIT/codec sources)* **GCC** (Linux x86-64 / AArch64) and/or **MinGW-w64** (`x86_64-w64-mingw32-gcc`) for Windows x86-64. Prebuilt native libraries are already bundled under `src/main/resources/assets/ocriscv/natives/`.

### Build Commands
```bash
# Build the mod JAR (output in build/libs/)
./gradlew build

# Run unit tests
./gradlew test

# Optional: rebuild native JNI libraries (TCG-JIT, C11 interpreter, H.264, Opus)
make -C native linux
make -C native windows
# Linux AArch64 can also be cross-compiled with aarch64-linux-gnu-gcc
make -C native linux-aarch64 verify-aarch64
# Run locally on Linux x86-64 or AArch64 with JDK headers
make -C native test-jit
```

### Continuous integration

[Build and Release](https://github.com/fQwQf/opencomputers-riscv/actions/workflows/build.yml) compiles each library on its target host. Both Linux jobs run `make -C native test-jit` to compare JIT execution against the C interpreter on identical instruction streams. The packaging job compares JNI exports across all three builds, runs Gradle checks and verifies each library in the final JAR byte for byte against its CI artifact. Tag pushes also publish JARs and SHA-256 checksums.

---

## License & Third-Party Notices

- **OpenComputers RISC-V** is licensed under the **MIT License** — see [LICENSE](LICENSE).
- **TianoCore EDK II (`RISCV_VIRT`) Firmware**: The bundled `RISCV_VIRT_CODE.fd.gz` and `RISCV_VIRT_VARS.fd.gz` images in `src/main/resources/assets/ocriscv/roms/edk2/` are distributed under the **BSD-2-Clause-Patent** license (see [`src/main/resources/assets/ocriscv/roms/edk2/LICENSE.txt`](src/main/resources/assets/ocriscv/roms/edk2/LICENSE.txt)).
- **Native Codecs**: The bundled RFC 6716 Opus (`native/src/ocriscv_opus.c`) and H.264 Constrained Baseline (`native/src/ocriscv_h264.c`) encoders/decoders are clean-room pure-C11 implementations with zero external library dependencies.
