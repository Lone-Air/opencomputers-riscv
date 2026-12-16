# OpenComputers RISC-V (`ocriscv`)

[English](README.md) | **简体中文**

[![Build](https://github.com/fQwQf/opencomputers-riscv/actions/workflows/build.yml/badge.svg)](https://github.com/fQwQf/opencomputers-riscv/actions/workflows/build.yml)
[![Release](https://img.shields.io/badge/GitHub-Releases-blue.svg)](https://github.com/fQwQf/opencomputers-riscv/releases)
[![Minecraft](https://img.shields.io/badge/Minecraft-1.7.10%20(Forge%20%2F%20GTNH)-brightgreen.svg)](https://github.com/fQwQf/opencomputers-riscv)
[![License: MIT](https://img.shields.io/badge/license-MIT-yellow.svg)](LICENSE)

**OpenComputers RISC-V** 将 Minecraft 1.7.10 中的 OpenComputers 电脑与服务器机架升级为真正的 64 位 RISC-V（`RV64GCV` + `Sv39` + `MTTCG SMP` + `x86-64 / AArch64 TCG-JIT`）虚拟机，支持通过正版 TianoCore EDK II UEFI 引导真实 Linux 发行版（Alpine、Debian 等）与 LiberNT，并提供多方块 24 位真彩色显示屏、全双工虚拟音频、多路 OC 互通网络、光学/大容量硬盘/RAID 存储生态以及 OpenComputers 世界交互桥接。


---
此分支基于 [Lone-Air/opencomputers-riscv](https://github.com/Lone-Air/opencomputers-riscv)，增加了 Linux AArch64 原生加速。打开 [Actions](https://github.com/fQwQf/opencomputers-riscv/actions/workflows/build.yml)，选择成功的构建，下载并解压 `ocriscv-jars`，将 `ocriscv-<版本>.jar` 放入 `mods/`。跳过 `-dev`、`-sources` 和 `-api` 包。同一份 Mod JAR 包含三个平台的库。


## 核心特性

### CPU 与虚拟化引擎
- **完整 64 位 RISC-V 指令集**：完整覆盖 `RV64IMAFDCV`（`314/314` 条 RVV 1.0 向量指令）+ `Zba`/`Zbb`/`Zbs` 位操作扩展 + `Sv39` 三级页表 MMU + M/S/U 特权级 + Host SBI v1.0。
- **QEMU `virt` 兼容硬件平台**：内置 SiFive CLINT、PLIC、NS16550A 串口、SiFive Syscon、Goldfish RTC、PCIe ECAM + VirtIO-PCI 1.0、USB xHCI（HID 与大容量存储）以及带启动熵种子的二进制设备树（`.dtb`）自动生成器。
- **1–8 核 MTTCG SMP**：对称多核 RISC-V 虚拟机运行在独立后台 vCPU 守护线程上，具备亚毫秒级 `WFI` 唤醒能力，零服务器主线程锁争用。
- **原生加速**：Linux x86-64、Linux AArch64 和 Windows x86-64 均支持 C11 解释器与 JIT。无法加载本机库时自动使用 Java 解释器。
- **OpenComputers 分析器实时遥测**：使用 OC 分析器右键任意 RISC-V 电脑机箱、服务器机架或多路网络线槽，即可实时查看执行模式（TCG JIT / C / Java）、MIPS、占空比、JIT 统计、网络 IP/MAC、音频外设与线槽连接状态。
- **零卡顿持久化与存档保护**：
  - 45 秒常规自动存档不向区块 NBT 倾倒客户机内存，仅写入 `< 20 KiB` 轻量元数据。
  - 关服与区块卸载时生成断电安全的外部原子虚拟机快照（`<世界存档>/ocriscv/snapshots/<uuid>.ocsnap`），重启后无缝续跑。
  - 内置 Anvil `.mca` 区域文件自动压缩器，在开服加载前与关服后安全回收历史残留死扇区空间。

### 固件与系统引导
| 物品 | 合成 / 获取 | 说明 |
|---|---|---|
| **EEPROM (EDK II UEFI)** | 任意 OC EEPROM + 红石中继器 | 内嵌正版 TianoCore EDK II `RISCV_VIRT` UEFI 固件（最低 `64 MiB` 内存）。支持 `F2`/`ESC` Setup 与启动管理器、持久化 CFI01 NVRAM（`<世界存档>/ocriscv/uefi_vars/`）、GOP 图形输出及零硬盘启动。向 EEPROM 数据区写入 `"reset-nvram"` 并重启即可恢复出厂 NVRAM。 |
| **EEPROM (RISC-V Linux)** | OC EEPROM + 指南针 | 高速内置轻量级 UEFI / El Torito / GPT / MBR / GRUB2 / Linux EFI Stub 与内核直启固件（`OCLINUX1`）。 |
| **EEPROM (RISC-V BIOS)** | OC EEPROM + 红石火把 | 轻量 M-mode RV64IMAC 引导器，用于裸机内核与内置 Live CD。 |
| **RiscOS (RISC-V)** | OC 软盘 + 红石火把 | 可启动原生 RV64IMAC 微型系统软盘，内置交互式终端（`help`、`info`、`ls`、`cat`、`lsdev`、`reboot`、`shutdown`）。 |

### 显示、图形加速与远程终端
- **T4 真彩色像素显示屏（`ocriscv:screen_t4`）**：
  - 支持最高 `8×6` 方块 / `1920×1200` 的 24 位真彩色多方块拼接大屏（全 12 朝向无缝拼接侧面/背面连接纹理 CTM），全面兼容 **Angelica OpenGL 与 Vulkan**。
  - 提供 VirtIO-GPU 2D（实时热缩放与硬件光标）、Bochs VBE、Linux `/dev/fb0`、UEFI GOP 以及独立拆分式 VirtIO-Input 键盘与绝对坐标鼠标/数位板。
  - 单人模式采用同 JVM 零拷贝直通交换链；多人模式自适应融合无损 Stream V3 与原生纯 C11 **H.264 Stream V4** 推流。
  - 支持宿主机剪贴板粘贴、`自动 / 文本 / 像素` 模式与分辨率实时切换，以及类似 VMware/QEMU 的 **VM 输入捕获穿透**（可配置释放热键 `右 Ctrl` / `Ctrl+Alt`，内置 `Ctrl+Alt+Del` 按钮）。
- **RISC-V 图形加速卡（三级）（`ocriscv:card_gfx_accel`）**：解锁 Turbo T4 高速推流（最高 12 包/刻）、硬件 2D 光栅/DMA 引擎（`0x1000E000`）与非特权 Linux `org.ocriscv.gfx` 加速通道。
- **智能终端（`ocriscv:smart_terminal`）与智能终端服务器（`ocriscv:smart_terminal_server`）**：手持无线 T4 真彩色显示屏与键盘。可与服务器机架中的智能终端服务器配对（最多绑定 4 台终端），或直接潜行右键绑定至实体 T4 显示屏，实现与实体屏幕同时在线的非阻塞远程镜像控制。

### 全双工虚拟音频
- **RISC-V 声卡（二级）（`ocriscv:card_sound`）**：48 kHz 全双工虚拟音频，内置 8 抽头 Kaiser 多相重采样器，手持对空右键即可切换硬件模式（重启虚拟机生效）：
  - `自动（UAC 1.0 / VirtIO-Sound）`
  - `USB 音频 1.0（xHCI 端口 3）`
  - `VirtIO-Sound（MMIO）`
  - `PCI Intel AC'97（8086:2415）`
  - `PCI Intel HD Audio（8086:2668）`
  - `ISA Sound Blaster 16（DSP 4.05）`
- **音频外设**：
  - **音箱（`ocriscv:speaker`）**：定向 3D 空间音效音箱，可通过 OC `riscv_speaker` 组件调节音量、范围与静音。
  - **随身音响（`ocriscv:portable_speaker`）**：无线便携外放音箱，放入背包或饰品栏开启电源即可播放，无需手持。
  - **普通耳机（`ocriscv:headphones`）与耳麦耳机（`ocriscv:headset`）**：私密无线立体声播放（耳麦额外附带可开关语音麦克风），手持、佩戴在**头盔装备栏**或可选 **Baubles / Baubles-Expanded** 饰品栏均可生效。
  - **独立麦克风（`ocriscv:microphone`）**：定向桌面/房间麦克风，按 3D 平滑距离衰减拾取附近按下说话键的玩家语音。
- **低延迟传输**：单人模式走零拷贝环形缓冲区直通；多人模式使用纯 C11 RFC 6716 **Opus**（自动回退 IMA-ADPCM）压缩推流。

### 网络与多路布线
- **VirtIO-Net + OC 因特网卡 NAT**：接入 OpenComputers 因特网卡且配置允许联网时自动挂载 `eth0`，提供非阻塞用户态 NAT（`10.0.2.0/24`、网关/DHCP/DNS `10.0.2.2`，支持 ARP/DHCP/DNS/TCP/UDP/ICMP 并遵循 OC 联网访问策略），同时支持游戏内 VM↔VM 二层以太网虚拟局域网（`10.0.0.0/8`）及 VM↔OC-Lua 调制解调器桥接。
- **多路网络线槽与组件隔离网口**：
  - **网线（`ocriscv:network_cable`）**：单个多路网络线槽（`ocriscv:network_conduit`）内可容纳多达 **8 根互不串线的独立可染色网线**，支持按准星智能转向、同格跨面桥接与闭合环形。
  - **网口（`ocriscv:network_jack`）**：单格最多安装 **24 个组件隔离型 RJ45 网口**（每面 4 个），在机箱、机柜、OC 交换机与中继器之间桥接网络数据包的同时彻底隔离 OC 组件数量上限。
  - **剪线钳（`ocriscv:wire_cutter`）**：精密网络工具，配合红/绿实时预览精准剪断、拆分、桥接或开合同格网线环路。

### 存储与光学介质生态
- **大容量硬盘与 OC RAID**：9 档稀疏 `.svhd` 大容量硬盘（`ocriscv:large_hdd`：`128 MB`、`256 MB`、`512 MB`、`1 GB`、`4 GB`、`8 GB`、`16 GB`、`32 GB`、`64 GB`），全链路 64 位寻址（最高支持 `256 GiB` 稀疏磁盘），原生兼容 **OpenComputers RAID** 最高 **`192 GB`**（`3×64 GB`）。
- **大容量内存**：6 档内存条（`ocriscv:large_memory`：`16 MB`、`32 MB`、`64 MB`、`128 MB`、`256 MB`、`512 MB`），底层为 64 位按需分页稀疏内存（未触及页面零宿主机内存占用）。
- **热插拔存储总线**：引导硬盘挂载于 VirtIO-Blk（`/dev/vd*`），光驱（`/dev/sr*`）、双向 VFAT 同步的 OC 软盘与外置硬盘通过 VirtIO-SCSI 与 xHCI USB 大容量存储支持运行时热插拔与热换盘。
- **三方块光学存储设备**：
  - **光驱（`ocriscv:optical_drive`）**：只读光驱，用于读取与引导 CD/DVD/EVD 光盘。
  - **光盘刻录机（`ocriscv:optical_burner`）**：通电激光刻录机，支持真实 Linux `/dev/srX` MMC-3/5 刻录与擦除（`xorriso`、`growisofs`、`wodim` 或内置 `oc-burn`）、GUI 服务器 ISO 刻录及 RISC-V 自定义数据刻录。
  - **光盘制造机（`ocriscv:disc_maker`）**：通电光盘压制机，支持制造全 9 种规格介质（**CD** `700 MB`、**DVD** `4.7 GB`、**EVD** `8.5 GB` × `ROM` / `-R` / `-RW`）与 3 款内置可启动 Live CD（`Alpine-RV 3.20`、`TinyCore-RV 15`、`Debian-RV 12`），完整集成 **GTNH NEI Unofficial** 配方与设备催化查询。
- **数据下载器（`ocriscv:data_downloader`）**：将 `config/ocriscv/disks/` 中的 8 种虚拟硬盘镜像以稀疏跳零 + 原子提交方式刷写至大容量硬盘或同网 OC RAID：
  - `.svhd`、`.raw` / `.img`、`.img.gz` / `.raw.gz`、`.qcow2`、`.vhd`、`.vhdx`、`.vmdk`、`.vdi`。
- **硬盘数据销毁器（`ocriscv:data_eraser`）**：通电磁消器（每次 `100 OC`），彻底清空 OC 硬盘（原版 T1–T3 与大容量硬盘）或 OC RAID 并释放存档中的 `.svhd` 磁盘空间，同时自动拦截运行中虚拟机正在占用的磁盘。

### OpenComputers 世界桥接与 SDK
- **OC 世界桥接卡（二级）（`ocriscv:card_oc_bridge`）**：通过 `org.ocriscv.bridge` 多端口通道（`OCB1` 协议、单帧上限 `1 MiB`、非阻塞 `BridgeContext`、完整 `Value` userdata 协议）向 Linux 开放红石 I/O、转运器、地质扫描仪、全息投影仪、调制解调器等全部 OC 世界组件与实时信号。
- **OC-RISC-V SDK 软盘（`ocriscv:floppy_liboc_sdk`）**：使用 `空软盘 + 书` 合成，在 Linux 挂载后执行 `sh /mnt/sdk/install.sh` 即可安装：
  - 零 C 编译器依赖的纯 Python 3 标准库 `oc` 与 `oc_gfx` 模块，
  - 纯 C11 `liboc.so` / `liboc.a` 共享库与静态库（含 `pkg-config` 配置），
  - 零依赖 SCSI 刻录工具 `oc-burn`、`setup-console.sh` 与 11 个开箱即用示例程序。

---

## 环境要求与兼容性

| 组件 | 要求 | 说明 |
|---|---|---|
| **Minecraft** | `1.7.10` | Forge `10.13.4.1614` / GTNH `2.7+` / `2.9+` |
| **OpenComputers** | **必需** | GTNH OpenComputers `1.13.3+` |
| **Java 运行时** | Java 8 或 Java 17–25 | 编译为 Java 8 字节码，完整支持 `lwjgl3ify` |
| **Baubles / Baubles-Expanded** | 可选 | 允许将普通耳机、耳麦耳机与随身音响佩戴在饰品栏 |
| **NotEnoughItems (GTNH 非官方版)** | 可选 | 提供光盘制造机全配方、内置 Live CD 预设与设备催化查询 |
| **Angelica** | 可选 | 完整兼容 Angelica OpenGL 与 Vulkan 的 T4 真彩色大屏渲染 |

> 所有可选联动均为零硬依赖——仅安装 Forge 与 OpenComputers 即可正常运行全部核心功能。

### 在 Linux ARM64 上启用 JIT

在运行世界的服务器或单人游戏实例上使用小端 AArch64 JVM。内置 ARMv8-A 库需要 glibc 2.27 或更高版本。宿主机架构改变后，客户机仍运行 RV64GCV。

| `config/ocriscv.cfg` 中的模式 | `enableNativeAccelerator` | `enableNativeJit` |
|---|---|---|
| JIT（默认） | `true` | `true` |
| C 解释器 | `true` | `false` |
| Java 解释器 | `false` | 任意 |

用 OC 分析器检查实际执行模式。若显示 Java，请检查 JVM 架构及 JVM 临时目录是否允许加载共享库。若开启 JIT 后仍显示 C，请检查系统是否允许对 memfd 创建可执行映射。

---

## 快速上手指南

### 1. 安装与切换 RISC-V 架构
1. 将 `ocriscv-1.0.0.jar` 放入 Minecraft 的 `mods/` 目录（与 OpenComputers 一起安装）。
2. 手持任意原版 OpenComputers CPU（一级至三级或创造模式）**潜行右键**，将其架构切换为 **`RISC-V (RV64GC)`**。
3. 在电脑机箱或服务器机架中装入 CPU、内存（Linux/EDK II 建议 `64 MB–512 MB`）、显卡、硬盘与 EEPROM，并连接屏幕与键盘。

### 2. 引导 Linux ISO 或虚拟硬盘镜像

**方式 A — 通过 `riscv64` Linux ISO 启动与安装**
1. 将标准 `riscv64` `.iso` 镜像（如 Alpine Linux 或 Debian `riscv64`）放入服务端（或本地存档实例）的 `config/ocriscv/isos/` 目录。
2. 为 **光盘制造机** 接入 OC 电力，选中该 `.iso` 压制为只读 `CD-ROM` / `DVD-ROM` / `EVD-ROM`（或在 **光盘刻录机** 中刻录至 `-R`/`-RW` 光盘）。
3. 将光盘放入相连的 **光驱**，在机箱装入 **`EEPROM (EDK II UEFI)`**（或 **`EEPROM (RISC-V Linux)`**）与大容量硬盘（`512 MB – 64 GB`），开机即可启动。
4. 使用 `EEPROM (EDK II UEFI)` 时，可在开机自检倒计时期间按 **`F2`** 或 **`ESC`** 进入 TianoCore UEFI Setup / 启动管理器；将系统安装至 `/dev/vda` 并弹出光盘重启后，即可直接从硬盘启动。

**方式 B — 刷写现成虚拟硬盘镜像**
1. 将虚拟硬盘镜像（`.svhd`、`.raw`、`.img`、`.img.gz`、`.qcow2`、`.vhd`、`.vhdx`、`.vmdk` 或 `.vdi`）放入 `config/ocriscv/disks/`。
2. 为 **数据下载器** 接入 OC 电力，放入大容量硬盘（或点击 `<`/`>` 选择同网 OC RAID），选中镜像后点击 **开始下载**。
3. 将刷写完成的硬盘装入 RISC-V 电脑（搭配 `EEPROM (EDK II UEFI)` 或 `EEPROM (RISC-V Linux)`）即可直接启动。

### 3. 音频、网络、智能终端与世界桥接 SDK
- **音频**：插入 **RISC-V 声卡**（装机前手持对空右键可在 `自动`、`USB 音频 1.0`、`VirtIO-Sound`、`PCI AC'97`、`PCI HDA`、`ISA SB16` 间切换）。连接 **音箱** / **独立麦克风**，或手持 **普通耳机** / **耳麦耳机** / **随身音响** **潜行右键** 机箱/机柜/音箱配对（对空右键开关电源；按 `M` 键或潜行对空右键开关耳麦麦克风）。
- **网络**：插入 OC **因特网卡** 即可在 Linux 内使用 `eth0` NAT 联网；使用 **网线**、**网口** 搭配 OC 交换机/中继器可搭建组件隔离的多路网络与游戏内 VM↔VM 局域网。
- **智能终端**：将 **智能终端服务器** 装入 OC 服务器机架（连线至 RISC-V 服务器）并持 **智能终端** 右键槽位配对——或直接 **潜行右键** 任意 T4 显示屏配对——随后对空右键即可在 64 格无线范围内打开真彩色远程终端。
- **OC 世界桥接与 SDK**：插入 **OC 世界桥接卡**，将合成好的 **OC-RISC-V SDK** 软盘放入软驱，在 Linux 内执行：
  ```sh
  mkdir -p /mnt/sdk && mount /dev/sda /mnt/sdk
  apk add python3            # 或安装 gcc musl-dev make 以编译 C11 liboc.so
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

## 配置与自定义配方

### `config/ocriscv.cfg`
`general` 分类下的主要配置项：

| 配置项 | 默认值 | 范围 / 可选值 | 说明 |
|---|---|---|---|
| `unlimitedExecutionSpeed` | `true` | `true` / `false` | 开启后以完整原生/JIT 速度运行，仅受 `maxSliceMillis` 协作时间片约束 |
| `maxSliceMillis` | `40` | `5..500` ms | 单次协作式 CPU 执行时间片上限 |
| `maxRamMiB` | `1024` | `1..16384` MiB | 单台虚拟机最大内存上限（最高 `16 GiB`，按需分页） |
| `smpHarts` | `0` | `0..8` | MTTCG SMP 虚拟核心数（`0` = T3/创造自动最多 4 核；`1` = 单核快路径） |
| `enableDecoupledVcpuThread` | `true` | `true` / `false` | 在独立后台守护线程上运行 Linux/EDK II vCPU 核心 |
| `enableNativeAccelerator` / `enableNativeJit` | `true` / `true` | `true` / `false` | 启用内置 C11 JNI 加速引擎与 x86-64 / AArch64 TCG-JIT |
| `defaultUefiEngine` | `builtin` | `builtin` / `edk2` | `EEPROM (RISC-V Linux)` 的默认 UEFI 引擎（`EEPROM (EDK II UEFI)` 始终使用 EDK II） |
| `uefiBootTimeoutSeconds` | `3` | `0..30` 秒 | TianoCore EDK II 启动菜单等待倒计时（`fw_cfg` `etc/boot-menu-wait`） |
| `t4ScreenMaxWidth` / `t4ScreenMaxHeight` | `8` / `6` | `1..16` 格 | T4 真彩色多方块显示屏最大宽/高限制 |
| `screenT4VideoCodec` / `screenT4H264Qp` | `auto` / `26` | `auto`/`h264`/`stream_v3`，QP `10..42` | 多人模式 T4 推流编码器与 H.264 画质参数 |
| `vmInputReleaseKey` | `BOTH` | `BOTH`、`RCTRL`、`CTRL_ALT`、`RALT`、`SCROLL` | 退出 T4 屏幕 VM 输入捕获的快捷键 |
| `audioHeadphoneRange` / `smartTerminalRange` | `64` / `64` | `8..256` 格 | 无线音频穿戴设备与智能终端的最大连接距离 |
| `audioOpusStereoBitrateKbps` / `audioOpusMonoBitrateKbps` | `96` / `64` | `16..256` kbps | 多人模式 RFC 6716 Opus 立体声/单声道码率 |
| `diskFlushMode` | `COALESCED` | `COALESCED` / `STRICT` | `.svhd` 刷盘策略（约 250 ms 后台合并同步，或每次屏障严格同步） |
| `enableCustomRecipes` | `true` | `true` / `false` | 启用并自动生成 `config/ocriscv/recipes.json` |
| `enableAutoRegionCompaction` | `true` | `true` / `false` | 在开服/关服时自动压缩膨胀的 Anvil `.mca` 区域文件（`regionCompactionMinDeadMiB=8`，`regionCompactionMinDeadPercent=50`） |

### 自定义合成配方（`config/ocriscv/recipes.json`）
首次启动时，`ocriscv` 会自动生成包含全部 **40 个默认合成配方**（覆盖 EEPROM/软盘、光学与存储设备、显示/加速/桥接卡、9 档硬盘、6 档内存、网络、音频与智能终端共 8 大类）的 `config/ocriscv/recipes.json`。

整合包作者与服主无需修改 Mod JAR 即可直接调整合成形状、材料、产出数量或通过 `"enabled": false` 禁用单个配方。支持的物品语法包括：
- `minecraft:item[:meta]` 或 `modid:item[:meta]`（材料支持 `*` 通配 metadata）
- `ore:oreDictName`（矿物词典材料）
- `oc:ocItemName`（OpenComputers 物品）
- 特殊预设栈：`ocriscv:eeprom_bios`、`ocriscv:eeprom_linux`、`ocriscv:eeprom_edk2`、`ocriscv:floppy_riscos`、`ocriscv:floppy_liboc_sdk`
- 使用 `|` 编写回退链，例如 `"oc:chip2|ore:ingotGold|minecraft:gold_ingot"`

删除 `config/ocriscv/recipes.json` 可重新生成默认配方；在 `config/ocriscv.cfg` 中将 `enableCustomRecipes` 设为 `false` 可跳过该文件。

---

## 从源码构建

### 构建环境
- **JDK 17 / 21 / 25**（`.java-version` 指定 JDK 25；通过 Jabel 编译为兼容 Minecraft 1.7.10 的 Java 8 字节码）。
- *（可选，仅在修改 C/JIT/编解码器源码时需要）* **GCC**（Linux x86-64 / AArch64）及/或 **MinGW-w64**（`x86_64-w64-mingw32-gcc`，用于交叉编译 Windows x86-64）。仓库已在 `src/main/resources/assets/ocriscv/natives/` 中预置可直接使用的原生库。

### 构建命令
```bash
# 构建 Mod JAR（输出位于 build/libs/）
./gradlew build

# 运行单元测试
./gradlew test

# 可选：重新编译原生 JNI 加速库（TCG-JIT、C11 解释器、H.264、Opus）
make -C native linux
make -C native windows
# 可用 aarch64-linux-gnu-gcc 交叉编译 Linux AArch64 版本
make -C native linux-aarch64 verify-aarch64
# 在有 JDK 头文件的 Linux x86-64 或 AArch64 主机上运行
make -C native test-jit
```

### 持续集成

[Build and Release](https://github.com/fQwQf/opencomputers-riscv/actions/workflows/build.yml) 分别在 Linux x86-64、Linux ARM64 和 Windows x86-64 上编译原生库。两个 Linux 任务都运行 `make -C native test-jit`，用相同的指令序列对比 JIT 与 C 解释器的执行结果。打包任务比对三套 JNI 导出符号，运行 Gradle 检查，并逐字节核对成品 JAR 中的三个库。推送标签时另行发布 JAR 和 SHA-256 校验值。

---

## 许可证与第三方声明

- **OpenComputers RISC-V** 基于 **MIT 许可证**开源 —— 详见 [LICENSE](LICENSE)。
- **TianoCore EDK II (`RISCV_VIRT`) 固件**：位于 `src/main/resources/assets/ocriscv/roms/edk2/` 的预编译 `RISCV_VIRT_CODE.fd.gz` 与 `RISCV_VIRT_VARS.fd.gz` 基于 **BSD-2-Clause-Patent** 许可证分发（详见 [`src/main/resources/assets/ocriscv/roms/edk2/LICENSE.txt`](src/main/resources/assets/ocriscv/roms/edk2/LICENSE.txt)）。
- **原生音视频编解码器**：内置 RFC 6716 Opus（`native/src/ocriscv_opus.c`）与 H.264 Constrained Baseline（`native/src/ocriscv_h264.c`）编解码器均为零外部库依赖的洁净室纯 C11 实现。
