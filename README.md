# OpenComputers RISC-V (`ocriscv`)

面向 **Minecraft 1.7.10（GTNH 非官方版 OpenComputers）** 的纯 Java **64 位 RISC-V（RV64GC + Sv39 + SBI v1.0）** CPU 架构与存储扩展 Mod，既完整兼容 M-mode OpenComputers ECALL 固件（RISC-V BIOS / RiscOS / Live CD），也支持直接引导真实 **`riscv64` Linux 内核**，参考 [OpenComputers Custom Architectures 教程](https://ocdoc.cil.li/tutorial:modding_architecture) 实现。

## 核心特性

- **`v0.17.0` T4 Stream V3 高速流式图形管线 + 通电数据下载器（`ocriscv:data_downloader`）与 8 种主流虚拟硬盘镜像支持**：
  - **T4 Stream V3 异步流式推流管线（`ScreenT4StreamCodec` / `ScreenT4StreamExecutor` / `PacketScreenT4StreamChunk` & `Ack`）**：
    - 在 T4 真彩色显示屏上引入端到端流式帧编码与服务端异步编码线程池，自动识别高帧率动画/桌面视频与静态桌面画面，以分片流（Packet ID `9`/`10`）+ 客户端实时回执窗口流控（ACK）消除高分辨率（最高 `1920×1200`）场景下的主线程编码卡顿与网络拥塞，并保持客户端纹理增量上传零卡顿与服务端关服自动清理。
  - **通电数据下载器（`ocriscv:data_downloader` / `data_downloader` 组件）与 8 种纯 Java 虚拟硬盘镜像刷写**：
    - **一键刷写主流虚拟机镜像到 OC 大容量硬盘与 OC RAID 阵列**：将虚拟硬盘镜像放入服务端 `config/ocriscv/disks/` 目录，接入 OC 电网（`8000` OC 缓存，启动耗电 `200 OC`，运行 `20 OC/tick`，欠电自动暂停并在复电后无缝续传），插入任意 **OC 大容量硬盘（`128 MB ～ 64 GB`）** 或直接选择同网络 **OpenComputers RAID 阵列（最高 `3×64 GB = 192 GB`，无需占用本地硬盘槽）** 即可通过交互式 GUI（支持 `<`/`>` 切换目标、显示格式徽章、64 位虚拟容量与磁盘占用、绿/红容量适配标识、`VM Busy`/`Incomplete` 保护提示、实时进度条与 `MB/s` 速度）或 OC 组件 API 后台异步刷写至 `<世界存档>/ocriscv/disks/<uuid>.svhd`。
    - **纯 Java 8 零外部依赖原生解析 8 种虚拟硬盘格式（O(1) 稀疏跳过 + 严格安全校验）**：原生支持 **`.svhd`**（OC 稀疏磁盘）、**`.raw`/`.img`**（平铺镜像）、**`.img.gz`/`.raw.gz`**（GZIP 流式解压 + 实时防 Zip-Bomb 容量熔断）、**`.qcow2`**（v2/v3 标准/零簇与 bit-62 zlib 压缩簇）、**`.vhd`**（Fixed & Dynamic + 校验和 + 位图）、**`.vhdx`**（CRC32C Castagnoli 校验 + 交错 BAT + 脏日志拒绝）、**`.vmdk`**（`monolithicSparse`、`streamOptimized` zlib 压缩颗粒及安全同目录 `monolithicFlat`）与 **`.vdi`**（v1.1 Dynamic & Fixed），全格式保留目标 HDD 完整虚拟容量且输出保持高度稀疏，并严格拒绝所有外部父盘/差分盘、路径穿越与符号链接逃逸。
    - **原子提交与无损回滚**：下载期间严格锁定槽位与漏斗交互，先写入 `.svhd.downloading.<jobId>.tmp` 临时文件并 `FD.sync()`，完工瞬间在主线程原子替换目标 `.svhd` 并写入 HDD 持久 UUID、卷标与刷写镜像名（显示于硬盘物品 Tooltip）；若取消、破坏方块、卸载区块或关闭服务端，则立即中止工作线程并清理 `.tmp`，原有 `.svhd` 数据 100% 完好无损。
- **`v0.16.0` 真实 TianoCore EDK II (`RISCV_VIRT`) UEFI 固件、持久化 NVRAM 与 TCG-JIT PFlash XIP**：
  - **开箱即用真实 TianoCore EDK II UEFI（`EEPROM (EDK II UEFI)`，魔数 `OCEDK2V1`）**：
    - 随包内嵌经严格校验的正版 TianoCore EDK II RISC-V 64 固件（`RISCV_VIRT_CODE.fd.gz` + `RISCV_VIRT_VARS.fd.gz`，BSD-2-Clause-Patent 许可，全 VM 共享单份 ~1.5 MiB 稀疏只读代码镜像），完整仿真 QEMU `virt` 双槽 **CFI01 并行 NOR 闪存**（`PFlash0` `0x20000000` 32 MiB RO 代码 / `PFlash1` `0x22000000` 32 MiB RW 持久化 NVRAM）、**`qemu,fw-cfg-mmio`**（`0x10100000`，支持 DMA 与 `etc/boot-menu-wait`）及 **Goldfish RTC**（`0x00101000`，PLIC IRQ 19）。
    - **合成方式与内存要求**：在创造/NEI 直接获取，或在工作台以 **任意 OpenComputers EEPROM + 红石中继器（Redstone Repeater）** 无序合成（支持空白 EEPROM 或一键升级已有 Lua / RISC-V BIOS / RISC-V Linux EEPROM）。**最低内存要求 `64 MiB`**（未满 64 MiB 将给出明确提示；完整 Linux 发行版推荐 `128 MB ～ 512 MB`）。支持 **零硬盘启动** 直接进入 TianoCore Setup / Boot Manager！
    - **交互式 TianoCore Setup 菜单（`F2` / `ESC`）与持久化 UEFI NVRAM**：开机启动倒计时期间按 **`F2`** 或 **`ESC`** 进入完整 TianoCore UEFI Setup 界面（Boot Manager / Boot Maintenance Manager / Device Manager），支持管理启动项、修改 `BootOrder`/`Timeout` 等标准 UEFI 变量；所有 CFI01 写/擦操作按机器 UUID 原子持久化至 `<世界存档>/ocriscv/uefi_vars/<machineAddr>.vars`（~500 ms 合并刷盘，关机/重启/保存/区块卸载强制同步刷盘，损坏自动隔离 `.vars.corrupt` 并恢复出厂模板）。若需将某台电脑的 NVRAM 恢复出厂设置，仅需将 EEPROM 数据区写入一次性指令 **`reset-nvram`**（如 `eeprom.setData("reset-nvram")`）并重启，固件重置 NVRAM 后会自动清空该指令。
    - **原生 x86_64 TCG-JIT PFlash XIP 加速（`jit_fallback_steps == 0`）与全阶段外部快照**：原生 JNI/JIT 引擎直接将 `PFlash0`/`PFlash1` 读阵列模式以 64 KiB 稀疏镜像接入 SoftMMU 与 TCG-JIT（全速就地执行 XIP、0 解释器回退）；支持在 **任意阶段（POST / Setup 界面 / GRUB / Linux，含零硬盘）** 于关服或区块卸载时保存/恢复完整 `.ocsnap` 外部快照（内联原子保存稀疏 NVRAM 并校验固件 CRC32）。
    - **T4 真彩色 GOP 图形与经典 OC 屏幕无缝体验**：连接 **Tier 4 真彩色显示屏**（`Auto`/`Pixel` 模式 + 任意 OC 显卡）时，EDK II `VirtioGpuDxe` 自动启用图形化 UEFI GOP 输出并在 `ExitBootServices` / Linux 接管后自动复位回退至清晰终端，期间键盘输入始终无缝路由至串口（`F2`/`ESC`/方向键/GRUB 零障碍）；切换 T4 **`Text` 模式**或使用**经典 OC 屏幕**时自动屏蔽 VirtIO-GPU，全程以干净 VT100+ 串口渲染 TianoCore Setup 与 GRUB 菜单。OpenComputers 分析器（Analyzer）实时区分显示 **`EDK II UEFI`（`EDK II UEFI 固件`）** 与 **`Linux (EDK II UEFI)`**。
    - **配置项（`config/ocriscv.cfg` -> `general`）**：新增 `S:defaultUefiEngine=builtin`（设为 `edk2` 可在内存 `>= 64 MiB` 且检测到 UEFI 启动介质时自动为现有 `EEPROM (RISC-V Linux)` 启用 TianoCore EDK II；`EEPROM (EDK II UEFI)` 始终强制使用 EDK II）与 `I:uefiBootTimeoutSeconds=3`（`0..30` 秒，映射至 `fw_cfg` `etc/boot-menu-wait`）。
- **`v0.15.0` 真实 Linux SCSI MMC-3/5 光盘刻录机（`/dev/srX`）与 T4 多方块侧面/背面无缝拼接纹理（CTM）**：
  - **真实 Linux SCSI MMC-3/5 光盘刻录（`/dev/srX`，`xorriso` / `growisofs` / `wodim` / `oc-burn`）**：
    - `光盘刻录机`（`ocriscv:optical_burner`）在 SCSI 枚举中**优先排在只读光驱之前**，连接刻录机时始终自动分配 SCSI Target 0（`/dev/sr0`，`/sys/block/sr0/ro == 0`），而普通只读`光驱`（`ocriscv:optical_drive`）依次排在 `/dev/sr1` 及之后（继续严格锁定只读 `ro == 1`，空白盘也以只读空白介质可见，UEFI El Torito 仍扫描全部光驱）；Mode Page `0x2A` 声明 `CD-R`/`CD-RW`/`DVD-R`/`Test Write`，`GET_CONFIGURATION` 完整支持 `CD-R/RW`、`DVD-R/RW` 与 `BD-R/BD-RE`（8.5 GB `EVD-R`/`EVD-RW`）全 9 种介质 Profile。
    - 完整实现 `xorriso 1.5.8` / `libburn` 全套 MMC-3/5 刻录与擦除命令集：`MODE_SELECT_6/10` + Mode Page `0x01`/`0x05`（Packet/TAO/SAO/DAO + `Test Write` 模拟刻录）、`SEND_CUE_SHEET (0x5D)`、CD SAO 负预间隙 LBA（`-150..-1` 及跨 LBA 0 写入）、`READ_TOC (0x43)` ATIP Format `0x04`、`READ_DISC_INFORMATION (0x51)`、`READ_TRACK_INFORMATION (0x52)`、`READ_FORMAT_CAPACITIES (0x23)`、`RESERVE_TRACK (0x53)`、`SEND_OPC_INFORMATION (0x54)`、`READ_BUFFER_CAPACITY (0x5C)`、`GET_PERFORMANCE (0xAC)`、`SET_CD_SPEED (0xBB)`、`SET_STREAMING (0xB6)`、`READ_DISC_STRUCTURE (0xAD)`、`WRITE_10/12 (0x2A/0xAA)`、`SYNCHRONIZE_CACHE_10/16`（含 SAO/DAO 自动封盘）、`CLOSE_TRACK_SESSION (0x5B)`、`BLANK (0xA1)` 与 BD-RE `FORMAT_UNIT (0x04)`；刻录关闭或擦除后自动推送 `PARAM_CHANGE (0x2A/0x09)` 刷新内核容量与页缓存，刻录完毕立即可直接 `mount -t iso9660 /dev/sr0 /mnt`！
    - **存档级 UUID 持久化、跨光驱互通与线程安全 OC 供电联动**：刻录镜像按需延迟写入 `<世界存档>/ocriscv/burned_isos/<uuid>.iso`（空白盘零磁盘占用），刻录完成自动解析 ISO 9660 PVD 卷标并无缝挂载为只读 `Iso9660FileSystem`；取出后放入任意只读**光驱**或其他 RISC-V 电脑均可跨存档重启持续读取、挂载或直接通过 `UefiFirmware` El Torito 启动；工作线程零 MC 主线程触碰，按原子电力账本扣电（写入 `0.02 OC/扇区`，擦除/格式化 `100 OC`，欠电返回 `0x02/0x04/0x00`、GUI 占线返回 `0x02/0x04/0x07`），刻录期间自动点亮红色激光面板并锁定 GUI/漏斗取出，且不会触发伪媒体变更事件。
    - **OC 世界桥接卡兼容修复与离线零依赖 Python 刻录工具 `oc-burn` / `py_burn.py`**：修复 `TileEntityOpticalBurner.isRiscVCaller()` 识别 `VirtioOcBridgeDevice.BridgeContext`，使 Linux 下通过 `oc_bridge` 调用自定义刻录回调同样正常工作；`OC-RISC-V SDK` 软盘提供零依赖纯 Python 3 刻录工具 `python/py_burn.py`（同时保留 `examples/python/py_burn.py`），执行 `sh /mnt/sdk/install.sh` 或 `make install` 自动安装为全局可执行命令 **`oc-burn`** 与 **`py_burn.py`**（支持自动探测可写刻录机、省略设备路径如 `oc-burn info` / `oc-burn burn mydata.iso` / `oc-burn blank` 以及异常时列出全部 `/dev/sr*` 诊断信息，离线 Alpine 无需安装 `xorriso` 即可开箱刻录）。
  - **T4 真彩色多方块屏幕侧面与背面无缝连接纹理（CTM）**：
    - 新增 32 张 `16×16` 工业拉丝钢 + 金色边框衔接纹理（`screen_t4_back_ctm_0..15.png`、`screen_t4_side_<top|right|bottom|left>_0..3.png`），覆盖全部 12 态朝向（4 竖墙 / 4 地板 / 4 天花板）与任意多方块拼接尺寸，纯 `IIcon` 实现且 100% 兼容 Angelica OpenGL/Vulkan 与多线程区块网格构建。
- **`v0.14.2` 稳定性与安全全面加固（43 项核心修复）**：
  - **Alpine Live ISO 引导修复**：修复 `v0.14.1` 仅注入 `console=hvc0` 导致内置驱动缺席、PID 1 `/init` 关闭 `fd 0/1/2` 进而令 `apk-tools` `busybox.post-install` 失败并触发 `switch_root: can't execute '/sbin/init'` 内核恐慌的问题；UEFI Live ISO、`ALPINE_DEFAULT_BOOTARGS` 与 `setup-console.sh` 统一保留 `console=ttyS0 console=hvc0` + `virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs`，确保早期 `/dev/console` 可用且主终端与 `TIOCGWINSZ`/`SIGWINCH` 仍绑定 `/dev/hvc0`。
  - **原生 JIT / CPU / SBI / 跨线程 DMA 安全**：修复 Sv39 TLB 命中陈旧零页、服务端线程并发 DMA 与 `RamMemory.nativeHandle` 生命周期竞争（`VirtioScsiDevice` / `VirtioOcBridgeDevice` 改为无 RAM 访问入队并在工作线程 `poll()` 刷盘）、SBI `REMOTE_FENCE_I`/`REMOTE_SFENCE_VMA*` 原生刷新、`SFENCE.VMA` 跨 `satp` 大页失效、`NativeLoader` 初始化竞态、同分辨率 `FramebufferDevice` 原生 VRAM 清零、预分配越界校验与 RV64A 异常优先级/保留位对齐。
  - **UEFI / 存储 / VirtIO-SCSI / 快照**：补齐 SCSI 组件延迟快照恢复与重复 `save()` 快照指针保真、排除内置 Live CD 误挂载软盘、防止 `OcFloppyBlockBackend` 目录溢出误删宿主机文件、修复 `VirtioBlockDevice` `seg_max` 与 `VirtioScsiDevice` 异步事件、`OpticalDiscArchive` 仅改大小写重命名保护、UEFI `F1..F12`/SS3 按键与非 2048 字节对齐 El Torito ESP 尾扇区读取、`SparseDiskBlockBackend` 写回顺序与满槽无刷盘空转。
  - **T4 多方块显示 / 输入 / 终端 / GfxAccel**：重构 T4 区块卸载与多方块拓扑修复、对齐 64 格可视同步距离与可重试重同步、全量网络包主线程/渲染线程队列化、修正 `VirtioGfxChannelDevice` 退回 `MODE_AUTO` 与快照解析状态持久化、`GfxAccelDevice` 外部 `.ocsnap` 大帧缓冲完整保存、防按键卡死释放与跨平台 `Ctrl`/`Alt` 编码、扩大 UART/VirtIO-Console 缓冲并保证括号粘贴结束符原子送达、`OcConsoleBridge` 终端模式持久化、原子 `EV_SYN` 输入帧与黑边光标映射。
  - **VirtIO-Net / 用户态协议栈 / OC 世界桥接**：修复 `VirtioNetDevice` TX 描述符链 32 位长度溢出、`UserModeNetStack` TCP `-Integer.MIN_VALUE` 序列号溢出、入站 UDP 策略/对端校验与拔出因特网卡实时断连清理、`CLOSE_WAIT` 挂起缓冲数据与同时关闭防误发 `RST`、RFC 1122 零字节 TCP Keepalive 保活、`>1472 B` 入站 UDP RFC 791 IPv4 分片、`OcInternetAccessPolicy` IPv6 内嵌 IPv4 过滤与 DNS 规则前置拦截及统一 `NXDOMAIN` 防探测；修复 `VirtioOcBridgeDevice` 跨会话回复注入 TOCTOU、`Value` 引用计数安全释放、快照挂起等待/半包/中断调用恢复、RX 拥塞优先保障 RPC 回复与超 1 MiB 响应句柄回滚。
- **三档执行引擎 RV64GC + Sv39 仿真器（JNI x86_64 TCG-JIT v5 零回退 + JNI C11 解释器 + 纯 Java 自动回退）**：编译为 Java 8 字节码，兼容 GTNH 1.7.10（Java 8 及 lwjgl3ify Java 17/21/25），内置 **Linux x86_64（`.so`，最高仅依赖 `GLIBC_2.14`）** 与 **Windows x86_64（`.dll`，仅依赖系统 `KERNEL32.dll`/`msvcrt.dll`）** 零外部依赖原生加速库，默认启用 **QEMU TCG 风格零解释器回退 SoftMMU x86_64 动态二进制翻译器（`v0.12.0`）**（完整 RV64GC 指令集 100% 覆盖、统一 SysV/Win64 ABI C-Helper 跳板、单次 PTW Sv39 缺页直通、独立 1024 槽单指令子缓存消除 `BUDGET_LT_TB`；整数循环实测 **~14,700 MIPS / 119x vs Java**、Sv39 虚存访存 **~5,608 MIPS / 71.8x vs Java**、RV64D FMA3 浮点 **~2,447 MIPS / 988x vs Java**、SSE2 `FCVT` + 非 RNE 浮点转换 **~1,926 MIPS / 19.5x vs Java**；真实 Alpine Linux 3.25 `riscv64` 完整 UEFI + OpenRC 启动至 `login:` 仅 **Linux `7.26 s` (`1,012 MIPS`) / Win11 `6.52 s` (`1,125 MIPS`)**，**`jit_fallback_steps == 0`（`100.00%` TCG 执行）**，不可消除的宿主机 MMIO/SBI/WFI 边界单独记为 `VM-exit`）；在非 x86_64 平台或手动关闭配置项时无缝回退 JNI C 解释器或纯 Java 解释器，且跨后端 NBT 存档完全互通。
  - `RV64I` / `RV64M` / `RV64A` / `RV64C`：完整 64 位整数、乘除法（含精确 128 位高位乘法）、`LR/SC` 与全部 `AMO*` 原子指令、16 位压缩指令（含 `C.FLD`/`C.FSD`/`C.FLDSP`/`C.FSDSP`）
  - `RV64F` / `RV64D`：完整单/双精度 IEEE 754 浮点单元（含 NaN-boxing、精确 FMA、舍入/饱和转换、`FCLASS`、`fcsr`/`frm`/`fflags` 及 `mstatus.FS` 脏位追踪）
  - **M/S/U 特权级 + Sv39 MMU**：完整 Machine / Supervisor / User 三态特权级、`medeleg`/`mideleg` 异常与中断委派、Sv39 三级页表（4 KiB / 2 MiB / 1 GiB 大页 + 4096 项直映软件 TLB + 精准单页 `SFENCE.VMA` 失效）、`SRET`/`MRET`/`WFI`
  - **QEMU `virt` 兼容硬件平台 + Host SBI v1.0 + FDT `.dtb` 生成器**：内置 SiFive CLINT（精确 10 MHz 墙钟时间基准，与指令预算解耦）、PLIC（31 路外部中断）、NS16550A 串口（`ttyS0`，`0x10000000` IRQ 10）、SiFive Syscon（`0x00100000` 关机/重启）、Modern VirtIO-MMIO v2 块设备（`0x10001000..0x10008000` IRQ `1..8`，引导硬盘 `/dev/vda`..）、**Modern VirtIO-MMIO v2 SCSI 控制器（`v0.14.0`，`0x10010000` IRQ `17`，统一挂载光驱/刻录机 `/dev/srX`、OC 软盘 `/dev/sdX` 与热插拔外置硬盘）**、**Modern VirtIO-MMIO v2 网卡 + 纯 Java 用户态 NAT 网络协议栈（`0x10009000` IRQ 9，`eth0`）**、Host SBI v1.0（Base/TIME/sPI/RFNC/HSM/SRST/DBCN + Legacy v0.1）与纯 Java 二进制设备树（`.dtb`）构建器（内置 `/chosen/rng-seed` 512 位启动熵种子，并配合 UEFI `EFI_RNG_PROTOCOL` 让 Linux 在 `t=0` 瞬时完成 `crng init done`，消除 OpenRC / `sshd` 等服务的 `getrandom()` 熵阻塞）
  - **VirtIO-Net 虚拟网卡（严格依赖 OpenComputers 网卡组件）**：仅当计算机连入 OpenComputers **因特网卡（`internet` 组件）** 且 OC 配置允许联网时自动挂载 `virtio-net`（`0x10009000`，PLIC IRQ 9，虚拟局域网 `10.0.2.0/24`、网关/DHCP/DNS `10.0.2.2`、租约 `10.0.2.15`），并在**世界重载 / 服务端重启（NBT `load()` + `onConnect()`）时自动重建挂载并恢复 VirtQueue 环路状态**；内置非阻塞 ARP、DHCP（DORA）、**跨平台加固 ICMP（网关与外部主机异步 `ping`：Windows 自动适配 Java 8 与防火墙回退 `ping.exe` 并校验多语言 `TTL=`、Linux/macOS 兼容 BusyBox 标志与 `isReachable()` 回退、策略拦截回包 Type 3 Code 13、TTL 超时回包 Type 11 Code 0）**、异步守护线程 DNS 转发及显式 IPv4 NIO `Selector` TCP/UDP NAT 代理，并完整遵循 OC 的 `internetAccessAllowed`、`tcpEnabled`/`httpEnabled` 及主机/IP 过滤规则；未插 OC 因特网卡时默认离线不暴露网卡设备
  - **T4 多方块真彩色逐像素帧缓冲显示屏（`v0.12.0`，`ocriscv:screen_t4` / `screen_t4` 组件 + 最高 `1920×1200` + `VirtIO-GPU` 实时热缩放 + 多模式 UEFI GOP + Angelica OpenGL/Vulkan 全兼容）**：
    - 支持 OpenComputers 风格**多方块矩形拼接**（默认最大 `8×6`，可在 `config/ocriscv.cfg` 配置）与全部 **12 态朝向**（4 竖直墙面 + 4 地板朝上 + 4 天花板朝下，完全兼容 `v0.10`/`v0.11` 存档）；仅由左下角 `origin` 分配像素缓冲并对外暴露单一 `screen_t4` OC 组件（从方块零显存浪费、任意方块仍可连接 OC 线缆与右键打开大屏），原点左/下迁移时无缝继承运行中的 VM 与监听；拼接大屏无缝隐藏内部边框并由 `origin` 单次连续绘制整面大屏与完整渲染包围盒（零视锥误裁剪、全 12 朝向严格右手 CCW 绕序，全面兼容 **Angelica OpenGL / Angelica Vulkan / Iris / LWJGL3ify**）。
    - **智能多方块自适应高分辨率（最高 `1920×1200`，16 像素对齐）**：默认开启 `t4AutoRes`——单方块 `1×1` 默认 **`1280×960`**（让 Alpine Linux `TER16x32` 字体开箱即得标准 `80×30` 控制台、`8×16` 文本模式 `160×60`，彻底消除旧版 `640×480` 下 `40×15` 字体过大/截断问题），多方块 `W×H` 按精确纵横比自动缩放（如 `2×1` → `1600×800`、`3×2` → `1536×1024`、`4×3` → `1600×1200`、`4×2` → `1920×960`、`5×3` → `1920×1152`、`8×5` → `1920×1200`）；`Deflate BEST_SPEED` 分片包严格 `<= 24 KiB`，打开 GUI 时提升至最高 4+4 包/tick 流畅推流 1080p。
    - 交互式大屏 GUI 新增紧凑工具栏 **`Mode`（`Auto / Text / Pixel`）** 与 **`Res`（`Auto / 640×480 .. 1920×1080`）** 实时切换按钮（服务端按完整多方块 AABB 校验玩家交互距离），并继续保留完整键盘/ESC 穿透、逐像素鼠标/拖拽/滚轮与锐利/平滑滤镜切换。
    - **T4 GPU 强依赖、全模式 GRUB 显示、关机黑屏与多终端输入隔离（`v0.13.0`～`v0.14.1`）**：
      - **T4 显卡强校验与关机自动黑屏（`v0.14.0`～`v0.14.1`）**：与原版 OC 屏幕保持一致，驱动 T4 显示屏必须安装任意 OC 显卡（`gpu` 独显 T1–T3/创造显卡/APU 或 `riscv_gpu` 图形加速卡），覆盖开机引导、运行期热插拔与快照恢复；移除最后一块显卡或电脑真实关机/重启/断电/崩溃/拆毁时立即清空 T4 帧缓冲为纯黑并快速推流刷新（区块卸载与关服快照期间则无损保留画面，Lua/M-mode `screen_t4` 亦响应 `computer.stopped` 清屏）。
      - **全模式 T4 GRUB 显示、严格输入隔离与线程安全鼠标（`v0.14.0`～`v0.14.1`）**：`MODE_TEXT` 下 UEFI 隐藏 GOP（保留 DTB `simple-framebuffer`）让 GRUB 自动回退 `ConOut` 文本菜单；`MODE_AUTO` 在 UEFI 期间自动展示图形化 GRUB `gfxterm` 并在 `ExitBootServices()` 瞬间切回 `OcConsoleBridge`，彻底杜绝 Linux `simpledrm`/`fbcon` 文本写入劫持终端鼠标，进入 Linux 后仅在 `GfxAccelDevice` 或 `VirtIO-GPU` 呈现可见像素帧时切换像素模式；`MODE_PIXEL` 在 `console` 模式 GRUB 未写帧缓冲前同样保留 `ConOut` 可见。T4 `Auto`/`Text` 模式与经典 OC 屏幕支持完整 X10/Normal、SGR `?1006`、URXVT `?1015` 鼠标/拖拽/滚轮与 `DECRQM`（`tmux` / `nano -m` / `htop`）；T4 `Pixel` 模式采用 **QEMU 风格双设备拆分 `VirtIO-Input`**——独立键盘（`/dev/input/event0`，IRQ `11`）+ 独立绝对坐标数位板/鼠标（`/dev/input/event1`，IRQ `18`，面向 Xorg `xf86-input-libinput` + `eudev`、Wayland、SDL2 或 `gpm -t evdev`，内核 `fbcon`/`tty1` 不消费 `evdev` 鼠标），并将 Netty IO 线程与原生 JIT 引擎的 VirtQueue/CSR 写入完全隔离为无竞争工作线程投递。
      - **T4 键盘强校验**：需在 T4 多方块任意外侧附着原版 OC 键盘（`keyboard`）方可输入字符（未接键盘时 GUI 显示 `[无键盘]` 徽章与闪烁红字提示，服务端同步拒绝键盘输入包，鼠标/滚轮与 `ESC` 关窗不受影响）。
    - 连接至 RISC-V 电脑（含显卡）时自动暴露 **`0x50000000`（16 MiB `x8r8g8b8` 线性帧缓冲，分辨率变更时无损等比缩放）**、**多模式 UEFI `EFI_GRAPHICS_OUTPUT_PROTOCOL`（GOP `QueryMode`/`SetMode` 实时重配帧缓冲并修补 FDT `simple-framebuffer`）**、**Modern VirtIO-MMIO v2 2D `virtio-gpu`（`0x1000C000`，PLIC IRQ 13，`device_id=16`，支持 O(1) 散列表 DMA、64×64 硬件光标、`VIRTIO_GPU_EVENT_DISPLAY` 实时热缩放中断及快照持久化）**、**拆分式 Modern VirtIO-MMIO v2 `virtio-input` 键盘（`0x1000A000`，IRQ 11）与鼠标/数位板（`0x10011000`，IRQ 18）**，并在屏幕分辨率动态变化时同步更新 `OcConsoleBridge`、UEFI `ConOut`、`VirtIO-Console`（触发 `/dev/hvc0` `SIGWINCH`）、`VirtIO-GPU` 与 OC `screen_resized` 信号。
  - **Tier 3 RISC-V 图形加速卡（`v0.13.0`，`ocriscv:card_gfx_accel` / `riscv_gpu` 组件）与高速 T4 显示管线**：
    - **原生零 VM-Exit VRAM 光圈 + `ScreenT4Buffer` v2 + `Phase.START` 推流**：TCG-JIT / JNI 引擎原生直通 `0x50000000` 帧缓冲并自动追踪脏图块位图（`1280×960` 全帧写入实测 **`47.81 ms`** vs 旧版 MMIO `266.12 ms`，**5.6x～8.6x 提速、0 VM-Exit**）；`ScreenT4Buffer` v2 零分配编解码（线协议 `0x02` 支持 `SOLID`/`RLE`/`RAW`/`COPY_TILE`/`RGB565_FAST` 与空闲无损细化，实测桌面 UI **降包 12.3x、CPU 编码提速 2.6x**），并在 `ServerTickEvent.Phase.START` 提前同步消除 1-tick 画面延迟。
    - **硬件 2D 加速与 Turbo T4**：在 T3 机箱/服务器插入 **RISC-V 图形加速卡**（合成：`金锭 + 钻石 + 红石 + T3 芯片 + T3 显卡`）即可解锁 Turbo T4 高速流式推流（GUI 最高 `12` 包/tick、自适应 RGB565 快动编码）、硬件 2D 光栅/DMA 引擎（`0x1000E000`，PLIC IRQ 15）与非特权 Linux 加速通道 **`org.ocriscv.gfx`**（`0x1000F000`，PLIC IRQ 16，`OCG1` 协议，支持清屏、矩形填充/拷贝、画线、多格式 Blit、文本渲染、硬件光标与 `PRESENT`）。
  - **Tier 2 OC 世界桥接卡（`v0.13.0`～`v0.14.0`，`ocriscv:card_oc_bridge` / `oc_bridge` 组件）、全官方 OC 世界方块兼容与 C11 `liboc.so` / 纯 Python 3 `oc` SDK**：
    - **全官方 OC 世界方块零冻结直连（`v0.14.0`）**：在 T2/T3 机箱或服务器机架插入 **OC 世界桥接卡**（合成：`金锭 + 末影珍珠 + 铁锭 + T2 芯片 + T1 红石卡`），Linux 自动识别 Multiport VirtIO-Console 通道 **`org.ocriscv.bridge`**（`0x1000D000`，PLIC IRQ 14，`OCB1` 协议单帧上限提升至 **`1 MiB`**），内置非阻塞 `BridgeContext`（将 `pause()` 转为零锁空操作，彻底消除 `redstone.setOutput`/`setBundledOutput`/`setWireless*`、`transposer.transferFluid`、`hologram.setRaw`、`eeprom.set`、`piston.push` 等全部 26 个暂停型官方 OC 回调导致的 MC 主线程锁等待与 Linux 虚拟机冻结），完整支持 `Value` userdata 协议（`OP_VALUE_CALL`/`APPLY`/`UNAPPLY`/`DOC` + `Registry.convert`，开箱兼容 `ItemStackArrayValue` 与 GTNH AE2 `NetworkContents` 懒迭代）、嵌套数组自动转 1-based Lua 表同时完整保留 0-based `sides`/`colors` 整型键映射、`NBTTagCompound` 原生信号编码与负数 `timeout_ms` 阻塞等待信号。
    - **内置 C11 共享库 + 纯 Python 3 开发套件软盘（`OC-RISC-V SDK (liboc + Python)`）**：使用 **空软盘 + 书** 合成（源码位于 `sdk/liboc/`），以 VirtIO-SCSI VFAT 软盘（如 `/dev/sda`）挂载至 `/mnt/sdk` 后一行命令 `sh /mnt/sdk/install.sh` 即可安装：
      - **纯 Python 3 标准库包 `oc` 与 `oc_gfx`（零 C 编译器依赖！）**：只需 `apk add python3 && sh /mnt/sdk/install.sh`，提供 OC Lua 风格 `oc.sides`、`oc.colors`、`oc.component.redstone`/`transposer`/`geolyzer`/`hologram`、`ValueProxy`（迭代/索引/`with` 自动释放）、`oc.computer`、`oc.event.pull/stream`、`oc_gfx.Gfx` 与 5 个 Python 示例（`py_ls.py`、`py_redstone.py`、`py_transposer.py`、`py_geolyzer.py`、`py_gfx_demo.py`）。
      - **纯 C11 共享库 `liboc.so.1`/`liboc.so` + 静态库 `liboc.a` + `liboc.pc`**：支持 `make shared static examples-shared install`（`gcc app.c -loc`），完整覆盖全部 `sides.lua`/`colors.lua` 常量、`oc_map_find_int`、`oc_invoke_v` `'y'` 二进制字节、`oc_value_call/apply/unapply/doc`、捆绑/无线/比较器红石封装、`oc_gfx` 与 5 个 C 示例。
  - **VT100/ANSI & `ncurses`/`tmux` 深度终端兼容 + `VirtIO-Console`（`/dev/hvc0`）硬件窗口尺寸**：
    - 完整支持备用屏幕缓冲区（`ESC[?1049h/l`）、DEC 制表符（`ESC(0`/`ESC)0`/`SO`/`SI`）、256 色与 24 位真彩色 SGR（兼容分号 `38;2;r;g;b` 与 ITU T.416 冒号 `38:2::r:g:b`）、`REP`/`ICH`/`DCH`/`ECH`/`CHA`/`VPA`/`DECSTBM`（保护底部状态栏不被 `gpu.copy()` 破坏）、`DECCKM`/`DECOM`/`DECAWM`、零泄漏 `DCS`/`OSC`/`APC` 解析，以及零延迟即时回复 `DA1`/`DA2`/`XTVERSION`/`DECRQM`/`ESC[?996n`（暗色主题 `\033[?997;1n`）/`OSC 10&11`/`ESC[16t`/`ESC[18t`/`ESC[6n]`。
    - 内置 **Modern VirtIO-MMIO v2 `virtio-console`（`0x1000B000`，PLIC IRQ 12，`/dev/hvc0`）**，支持 `VIRTIO_CONSOLE_F_SIZE` 硬件终端尺寸同步（并在 `DRIVER_OK` 瞬间发送一次配置中断兼容 `<= 6.12` 内核）；Alpine Live ISO 启动参数自动确保 `console=ttyS0 console=hvc0`（前置内置 `ttyS0` 保障早期 `/dev/console` 有效，末位 `hvc0` 作为主控制台）并补齐 `virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs`，确保新安装的 Alpine 系统在 `tmux` 启动前即具备精确 `TIOCGWINSZ`（`200×75` / `160×50`）与实时 `SIGWINCH`；已有旧版 `/dev/ttyS0` `.svhd` 硬盘可通过 SDK 软盘内置脚本 **`sh /mnt/sdk/setup-console.sh`** 一键幂等迁移至 `/dev/hvc0` + `xterm-256color`。
  - **服务端零卡顿与外部原子虚拟机快照（`v0.10.0`～`v0.11.0`，Config v5）**：
    - **45 秒（900 tick）常规自动存档零卡顿（`< 5 ms`，`< 20 KiB` 区块 NBT）**：常规自动存档永不向区块 NBT 倾倒大内存 Linux RAM，仅写入 `< 20 KiB` 轻量元数据并调用 `SparseDiskBlockBackend.flushAsync()` 异步刷盘；900 tick 自动存档前主动协作让出 `synchronized(machine)` 锁，且默认 `maxSliceMillis=40 ms`（`< 1 tick`），引导盘扫描 I/O 移出主线程至 OC 工作线程。
    - **关服与区块卸载完整外部原子快照（`<世界存档>/ocriscv/snapshots/<uuid>.ocsnap`）**：服务端关闭（`FMLServerStoppingEvent` / 关服钩子）或电脑所在区块卸载（`ChunkEvent.Unload`）时，先同步刷盘全部虚拟磁盘（`flushVirtioBlocks(true)`），再以 64 KiB 逐页流式压缩（`Deflater.BEST_SPEED`、零大堆分配）+ CRC32 校验 + `FD.sync()` + 原子 `Files.move` 完整保存全部非零 RAM、CPU/FPR/CSR、CLINT/PLIC/UART/Syscon、VirtIO-Console/Net/Input、T4 帧缓冲、UEFI Runtime Services 及所有 VirtIO-Blk 槽位状态与磁盘指纹，而区块 NBT 仍仅保留 `< 20 KiB` 快照指针。
    - **重启无损续跑与防 Kernel Panic 冷启动兜底**：重启加载时自动校验魔数、版本、`snapshotId`、CRC32、内存容量及全部虚拟磁盘指纹并平滑重置 CLINT 墙钟基准，无需重启直接从关服瞬间恢复运行（恢复成功后立即消耗删除 `.ocsnap`，防止后续硬崩溃重放旧快照）；遇到宿主机硬断电、快照损坏、内存增减或磁盘被外部修改时，自动安全回退至干净冷启动，彻底消除重启恢复时的 Kernel Panic。
  - **VT100/ANSI 终端桥接与解耦异步 GPU 渲染（`OcConsoleBridge` + `ServerTickEvent` + UEFI `QueryMode`）**：开机（含硬盘 UEFI/直启、重启与世界重载）自动切回屏幕缓冲区、绑定显卡并同步所连 OC 显卡/屏幕实际分辨率与可视视口（`getResolution`/`getViewport`，兼容 T1/T2/T3 及多方块拼接大屏），实时响应 `screen_resized` 并同步更新 UEFI `EFI_SIMPLE_TEXT_OUTPUT_PROTOCOL` `QueryMode`/`Mode`；Linux/UEFI 运行期采用线程安全脏行快照在 Forge `ServerTickEvent (Phase.END)` 主线程独立刷新（最高 20 FPS），彻底消除 `SynchronizedCall` 主线程等待卡顿与 `EXIT_WFI` 双 tick 停顿，同时内置 `gpu.copy()` 全屏滚屏快路径（滚屏由 25～50 次 `gpu.set` 降至 1 次 `gpu.copy` + 1～2 次 `gpu.set`）并停止逐帧重复查询分辨率；零延迟即时响应 BusyBox `resize` 与标准 VT100/xterm 终端查询（`ESC 7`/`8`、`ESC[r`、`ESC[6n`、`ESC[?6n`、`ESC[14t`/`18t`/`19t`、`ESC[5n`、`ESC[c`/`ESC[>c`），并将 OC 键盘与剪贴板输入转发至 UART RX
- **无缝接入原版 OC CPU**：在 `FMLInitializationEvent` 中通过 `li.cil.oc.api.Machine.add(RiscVArchitecture.class)` 注册，游戏中**手持任意原版 OC CPU 潜行右键**即可切换为 `RISC-V (RV64GC)` 架构。
- **内置 RISC-V BIOS、Linux 引导 EEPROM 与默认 RiscOS 系统软盘**：
  - `EEPROM (RISC-V BIOS)`：内置 < 4 KiB 的原生 RV64IMAC 引导程序，自动绑定显卡与屏幕输出 POST 信息，扫描已挂载磁盘/光盘上的 `/boot/kernel.elf`、`/boot/kernel.bin`、`/init.elf`、`/init.bin` 加载启动；无启动盘时等待插盘或按键重试。支持创造/NEI 获取或使用 **空 EEPROM + 红石火把** 合成。
  - `EEPROM (RISC-V Linux)`：内置 `OCLINUX1` 引导头，模拟真实虚拟机固件（类似 QEMU + OVMF/EDK2 + VirtIO-Blk）：
    - **真实虚拟机 UEFI 引导主路径**：自动枚举光驱/刻录机中的原始 `.iso`（只读 `VIRTIO_BLK_F_RO`）、**全部已安装的 OpenComputers 托管硬盘**（原版 OC T1/T2/T3 硬盘与本 Mod 的 `128 MB ~ 4 GB` 大容量硬盘，自动按 UUID 挂载为持久化 64 KiB 分块稀疏磁盘 `.svhd`）、**非托管原生块硬盘（`drive` 组件）**以及旧版显式镜像（`virtio-disk.img`/`disk.img`/`rootfs.img`），统一暴露为多槽位 **VirtIO-MMIO v2 块设备**（`0x10001000..0x10008000`，PLIC IRQ `1..8`，`/dev/vda`..`/dev/vdh`）；直接从原始块设备扇区解析 **El Torito（Sector 17，Platform `0xEF`）/ GPT / MBR** 与 **FAT12/16/32 ESP**，优先从可引导光盘启动、无光盘时自动从已安装系统的 UEFI 硬盘（`/EFI/BOOT/BOOTRISCV64.EFI`）启动，原生运行未经修改的 **GNU GRUB 2** 与 Linux PE32+ EFI Stub，在 OC 屏幕上直接呈现真实 GRUB 交互菜单并引导 Linux 内核！
    - **非 UEFI 镜像无缝回退**：对于不含 UEFI ESP 的精简磁盘或 Buildroot 镜像，自动解析 `grub.cfg`/`extlinux.conf` 或动态扫描 `/boot/` 中的 `vmlinuz*`（含 gzip 与 `CONFIG_EFI_ZBOOT` `"zimg"` 容器）、`Image*`、`vmlinux*` 与配套 `initramfs*`/`initrd*` 直启内核。支持创造/NEI 获取或使用 **空 EEPROM + 指南针** 合成。
  - `EEPROM (EDK II UEFI)`：内置 `OCEDK2V1` 引导头，直接运行正版 **TianoCore EDK II RISC-V 64 UEFI 固件**（`>= 64 MiB` 内存，支持零硬盘启动、`F2`/`ESC` Setup 菜单、持久化 `.vars` NVRAM、一次性 `"reset-nvram"` 重置、VirtIO-GPU GOP 与全阶段 `.ocsnap` 快照）。支持创造/NEI 获取或使用 **任意 OC EEPROM + 红石中继器** 合成。
  - `RiscOS (RISC-V)` 可启动软盘：默认可选的原生 RV64IMAC 交互式微型操作系统（`/boot/kernel.bin`），支持 `help`、`info`（读取真实 `misa/mcycle/minstret` CSR）、`ls`、`cat`、`lsdev`、`beep`、`echo`、`clear`、`reboot`、`shutdown`。支持创造/NEI、软盘循环合成或使用 **空软盘 + 红石火把** 合成。
- **三方块光学存储生态：光驱（只读）、通电光盘刻录机与通电光盘制造机（`v0.13.0`，CD / DVD / EVD + 服务端 ISO 9660 ROM 压制）**：
  - **`光驱`（`ocriscv:optical_drive` / `optical_drive` 组件，严格只读）**：支持漏斗/管道自动化（`ISidedInventory`）、比较器输出（插盘为 15，空盘为 0）、右键插盘、空手或潜行右键弹出。插盘后将光盘以只读方式挂载为全网络可见（`Visibility.Network`）的 OpenComputers `filesystem` 组件，用于读取数据与 UEFI/Linux 引导启动，**不允许刻录或修改**。
  - **`光盘制造机`（`ocriscv:disc_maker` / `disc_maker` 组件，需接入 OC 电力，`v0.13.0` 新增）**：
    - **全新光盘获取途径**：取代原全部 12 个工作台直合光盘配方（创造模式物品栏保留不变）；光盘制造机自身由 `铁锭 + 活塞 + 玻璃板 + T1 芯片 + 电容` 合成（零光盘前置循环依赖），内置 `6000` OC 能量缓存、3 个互不重叠的专属原料槽（槽 0 基板 / 槽 1 介质层 / 槽 2 镀膜层，自带半透明虚影配方提示与绿/红数量统计，支持 Shift-Click 与漏斗/管道零配置分拣）与 1 个仅允许提取的成品槽（槽 3），支持比较器输出（`15` 成品就绪 / `7` 压制中 / `0` 空闲）、NBT 断点续压与低电自动暂停（保留进度与原料，完工瞬间原子扣料，取消零损耗）。
    - **严格 ROM 镜像压制与空白可写盘制造**：
      - **`ROM` 模式**：必须选择三款内置可启动 Live CD（`builtin:alpine_rv` / `builtin:tinycore_rv` / `builtin:debian_rv`，自动锁定 CD 规格）或服务端 `config/ocriscv/isos/` 中的 `.iso` 镜像（GUI 点击任意镜像自动切换至 `ROM` 并选定最小适配规格 `CD → DVD → EVD`，服务端严格校验路径穿越与容量上限），直接压制出永久只读的 `CD-ROM` / `DVD-ROM` / `EVD-ROM` 或 Live CD（刻录机严格拒绝二次刻录/擦除/封盘，放入光驱即可 O(1) 内存挂载 ISO 9660 文件系统并用于 UEFI/Linux 引导）。
      - **`-R` / `-RW` 模式**：服务端严格忽略任何镜像参数，仅制造空白可写光盘，供后续在光盘刻录机中刻录自定义数据或 ISO。
  - **`光盘刻录机`（`ocriscv:optical_burner` / `optical_burner` 组件，需接入 OC 电力）**：内置 `4000` OC 能量缓存（通过 OC 线缆 / 电源转换器 / 电容供电），拥有三种前面板状态灯（空置 / 已插盘 / 激光刻录中）与交互式 GUI：
    - **真实 Linux SCSI `/dev/srX` (MMC-3/5) 刻录与擦除（`v0.15.0` 新增）**：将空白 `-R`/`-RW` 光盘直接暴露为可写 SCSI 光盘刻录机，支持在 RISC-V Linux 内直接使用 `xorriso`、`growisofs`、`wodim` 或 SDK 内置零依赖 `py_burn.py` 实时流式刻录 ISO 9660/UDF/可启动镜像、模拟刻录（`Test Write`）、封盘（`-R`）及擦除/格式化（`-RW`），数据持久化至 `<世界存档>/ocriscv/burned_isos/<uuid>.iso`，放入任意光驱即可跨机读取、挂载或 UEFI 引导。
    - **GUI 直接通电刻录服务端 `.iso` 镜像**：将任意标准 ISO 9660（支持 Joliet UTF-16BE / Rock Ridge 长文件名 / 多 Extent）镜像文件放入服务端 `config/ocriscv/isos/` 目录，右键打开刻录机 GUI 选择镜像并点击 `Burn ISO` 即可耗电刻录到已有可写 `-R`/`-RW` 光盘（自动校验容量，支持 `Erase RW` 擦除与 `Finalize` 封盘，严格拒绝修改 ROM 盘），也可通过任意 OC 电脑调用 `optical_burner.burnServerIso(name)` 触发。
    - **RISC-V 专属自定义内容刻录**：`burnFile`、`appendFile`、`deleteFile`、`mkdir`、`setLabel`、`erase`、`finalizeDisc` 等自定义刻录接口**仅允许运行 `RISC-V (RV64GC)` 架构的计算机调用**且消耗 OC 能量。
  - **9 种真实容量光盘介质、制造机配方与存档级 UUID 持久化**：
    - 写入存档的自定义光盘文件采用流式持久化存储于 `<世界存档>/ocriscv_discs/<uuid>/` 目录（光盘物品 NBT 仅保存元数据与 UUID，杜绝大文件撑爆物品 NBT；测试/无存档上下文自动回退 512 KiB 压缩 NBT 并自动迁移旧存档）。

| 规格（真实容量） | 模式 | 槽 0（基板） | 槽 1（介质层） | 槽 2（镀膜层） | OC 耗电 | 耗时 | 产出 |
|---|---|---|---|---|---|---|---|
| **CD** (`700 MB` / `734,003,200 B`) | **ROM** | `4× 玻璃板` | `1× 铁锭` | *(无)* | `400 OC` (`20/t`) | `20t` (1.0s) | 压制 `CD-ROM` / 3 款 Live CD |
| **CD** (`700 MB`) | **-R** | `3× 玻璃板` | `1× 金锭` | `1× 红石` | `600 OC` (`20/t`) | `30t` (1.5s) | 空白 `CD-R`（可封盘） |
| **CD** (`700 MB`) | **-RW** | `3× 玻璃板` | `1× 钻石` | `1× 红石` | `800 OC` (`20/t`) | `40t` (2.0s) | 空白 `CD-RW`（可反复擦写） |
| **DVD** (`4.7 GB` / `4,700,000,000 B`) | **ROM** | `4× 玻璃板` | `2× 铁锭` | `4× 青金石` | `1000 OC` (`25/t`) | `40t` (2.0s) | 压制 `DVD-ROM` (ISO) |
| **DVD** (`4.7 GB`) | **-R** | `4× 玻璃板` | `2× 金锭` | `4× 青金石` | `1250 OC` (`25/t`) | `50t` (2.5s) | 空白 `DVD-R`（可封盘） |
| **DVD** (`4.7 GB`) | **-RW** | `4× 玻璃板` | `2× 钻石` | `4× 青金石` | `1500 OC` (`25/t`) | `60t` (3.0s) | 空白 `DVD-RW`（可反复擦写） |
| **EVD** (`8.5 GB` / `8,500,000,000 B`) | **ROM** | `6× 玻璃板` | `2× 铁锭` | `2× 烈焰粉` | `1800 OC` (`30/t`) | `60t` (3.0s) | 压制 `EVD-ROM` (ISO) |
| **EVD** (`8.5 GB`) | **-R** | `6× 玻璃板` | `2× 金锭` | `2× 绿宝石` | `2400 OC` (`30/t`) | `80t` (4.0s) | 空白 `EVD-R`（可封盘） |
| **EVD** (`8.5 GB`) | **-RW** | `6× 玻璃板` | `2× 钻石` | `2× 绿宝石` | `3000 OC` (`30/t`) | `100t` (5.0s) | 空白 `EVD-RW`（可反复擦写） |

- **三款预制可启动 RISC-V Linux Live CD（在光盘制造机中选择内置 ROM 预设压制）**：
  - **Alpine-RV 3.20 Live CD**（`builtin:alpine_rv`）：青白配色终端（`alpine-rv:~# `），精简 Alpine 风格 Live 环境。
  - **TinyCore-RV 15 Rescue CD**（`builtin:tinycore_rv`）：绿白配色救援光盘（`tc@tinycore-rv:~$ `），适合快速维护与光盘刻录。
  - **Debian-RV 12 Minimal Live CD**（`builtin:debian_rv`）：红白配色 Debian 精简终端（`root@debian-rv:~# `）。
  - 全部三款 Live CD 均为真实编译的 RV64IMAC+Zicsr 原生内核（<= 28 KiB，兼容 192 KiB 内存与 T1/T2/T3 显卡），内置命令：`help`、`uname [-a]`、`dmesg`、`free`、`uptime`、`ls`、`cat`、`lsblk`/`lsdev`、`cdinfo`（同时展示只读 `optical_drive` 与通电 `optical_burner` 状态/能量/进度/ISO 名）、`isolist`（列出服务端 `config/ocriscv/isos/` 可刻录镜像及大小）、`burniso <filename>`（命令行触发通电 ISO 刻录）、`burn <path> <text>`、`burnclone`（将当前启动的 Live CD 内核与配置克隆到刻录机中的可写 CD/DVD/EVD 光盘）、`erase`、`finalize`、`eject`、`neofetch`、`memtest`、`clear`、`echo`、`beep`、`reboot`、`poweroff`。
- **大容量 OpenComputers 硬盘（128 MB ～ 64 GB）与 OpenComputers RAID（最高 192 GB）原生兼容**：
  - 提供 **128 MB**（Tier 1）、**256 MB / 512 MB**（Tier 2）、**1 GB / 4 GB / 8 GB / 16 GB / 32 GB / 64 GB**（Tier 3）九档硬盘，直接插入原版 OC 机箱、服务器、机器人、平板与 RAID 的 `Slot.HDD` 槽位。
  - 全链路使用 64 位 `long` 容量计算（最高支持 **256 GiB** 稀疏虚拟磁盘，完整绕过 OpenComputers 1.13.3 `Raid` 对 `>= 4 GB` 硬盘的 `l2i` 32 位截断 Bug，原生支持 `3×64 GB = 192 GB` 同构/混插 RAID 阵列引导与热插拔挂载），支持持久化 UUID 与卷标。
  - **双向并发安全保护**：禁止数据下载器覆盖已被运行中 RISC-V VM 挂载的硬盘或 RAID（启动与原子提交前双重校验），同时阻止多台数据下载器并发写入同一目标 UUID、并在下载中途 RAID 断网或拔盘时立即取消并清理 `.tmp`。
  - **RISC-V VM 模式全硬盘与 RAID 自动挂载（`/dev/vd*`）**：
    - **托管 OC 硬盘与 OC RAID（`filesystem` 组件）**：所有容量 `>= 1 MiB` 的可写宿主机存档硬盘及同网 3/3 OpenComputers RAID（含原版 OC T1/T2/T3 1/2/4 MB 硬盘与本 Mod `128 MB ～ 64 GB` 大容量硬盘，最高 `192 GB` RAID，正确兼容 GTNH OC `BufferedFileSystem.fileRoot()` 与 `ReadWriteFileSystem.root()`）无需手动放置 `.img` 文件，开机会自动按持久 UUID 在 `<世界存档>/ocriscv/disks/<uuid>.svhd` 分配并挂载为可读写 **VirtIO-Blk** 硬盘；换插到其他电脑或搬移 RAID 方块自动携带全部系统与数据，且不污染 OC Lua 文件列表或 `Capacity` 统计。自动排除易失 `tmpfs`、只读光盘/战利品软盘及 `< 1 MiB` 软盘。
    - **非托管 OC 硬盘（`drive` 组件，如扳手切换为 Unmanaged 模式的硬盘）**：自动直连其底层扇区数据与锁定只读状态暴露为 VirtIO-Blk 设备，支持 `VIRTIO_BLK_T_FLUSH` 与世界保存时持久刷盘。
    - **高速断电安全稀疏虚拟磁盘（`SparseDiskBlockBackend` / `.svhd`）**：采用两级 L1/L2 + 64 KiB 按需分配块与全零块自动回收设计，内置 **16 MiB（256 × 64 KiB）LRU 块缓存**（按块精确追踪非零字节计数，消除部分写零的 64 KiB 回读放大与热点 ext4 元数据系统调用）及脏页合并异步 `FD.sync()`（`diskFlushMode=COALESCED`，约每 250 ms 后台合并刷盘，`close()` / 世界保存 / 关机重启始终强制同步 `FD.sync()`；亦支持 `STRICT` 模式），即使在 4 GB 硬盘上执行 GPT 分区也仅占用 **< 256 KiB** 宿主机空间，跨 Windows NTFS / Linux / macOS 兼具高 IOPS 与完全二进制兼容；同时完全向后兼容已有 `/virtio-disk.img`、`/disk.img`、`/rootfs.img` 原始镜像。
    - **统一 `VirtIO-SCSI` 存储热插拔与热换盘（`v0.14.0`，`0x10010000` IRQ 17）**：
      - **光驱 / 光盘刻录机（SCSI Target `0..7` → `/dev/sr0..7`，MMC-3 `TYPE_ROM` 2048 B 扇区）**：支持不关机实时插盘、换盘与弹出（自动推送 `UNIT_ATTENTION` 与 `eventq` 媒体变更事件），亦支持在 Linux 内执行 `eject /dev/sr0` 直接弹出游戏内光驱/刻录机中的光盘。
      - **OpenComputers 软盘热换盘（`OcFloppyBlockBackend`，SCSI Target `8..15` → `/dev/sdX`，FAT16 + VFAT 长文件名双向同步）**：插入机箱或外置软驱的任意 OC 软盘（含只读战利品软盘如 `RiscOS`/`liboc` SDK 及玩家可写 `< 1 MiB` 软盘）暴露为可移除 SCSI 磁盘，在 Linux 内直接 `mount /dev/sda /mnt` 读写并支持不关机热换软盘与 `eject` 弹出，可写软盘在 `sync`/`umount`/换盘/关机时自动将变更双向同步回 OC 软盘文件系统。
      - **外置硬盘动态热插拔（SCSI Target `16..23` → `/dev/sdX`）**：系统引导硬盘继续稳定挂载于 `VirtIO-Blk`（`/dev/vda..`）确保 `root=/dev/vda` 零破坏，运行期在 OC 网络热接/拔出额外硬盘或软驱时自动通过 SCSI `TRANSPORT_RESET` 动态创建/移除 `/dev/sdX`，无需重启 VM。
    - **真实光盘安装 -> 硬盘直启闭环**：同时插入安装 ISO 光盘（`/dev/sr0`）与空白 OC 硬盘（`/dev/vda`）时，UEFI POST 优先从 SCSI CD-ROM 的 El Torito ESP 引导并自动为 Live ISO 确保 `console=ttyS0 console=hvc0` 与 `virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs`（保持已安装硬盘 `root=` 启动参数零修改）；将系统安装至 `/dev/vda` 并弹出光盘重启后，UEFI 固件自动从硬盘的 GPT/MBR ESP 直接引导已安装的 RISC-V Linux！
- **大容量 OpenComputers 内存条（16 MB ～ 512 MB）与 64 位按需分页稀疏内存**：
  - 提供 **16 MB / 32 MB**（Tier 1）、**64 MB / 128 MB**（Tier 2）、**256 MB / 512 MB**（Tier 3）六档内存条，直接插入原版 OC `Slot.Memory` 槽位。
  - `RamMemory` 与原生 JNI/JIT 引擎全链路升级为 **64 位 `long` 内存寻址 + 64 KiB 稀疏按需分页（Demand-Paged）**：未触及页面零 JVM/宿主机内存占用，且 NBT 持久化仅压缩已分配页面；支持在 `config/ocriscv.cfg` 中通过 **`I:maxRamMiB`** 自由调整单台 VM 最大支持内存（默认 **`1024` = 1 GiB**，可配范围 **`1` ～ `16384` MiB [16 GiB]**，Config v6 自动迁移旧版 `maxRamBytes` 配置）。
- **双格式 EEPROM 启动 & Lua 脚本防误插提示**：开机自动读取安装的 OC `eeprom` 组件，支持 **ELF64 RISC-V** 与 **Raw Flat Binary**；若误插了默认 Lua BIOS 文本脚本，会直接给出清晰错误提示。
- **ECALL 系统调用 ABI**：完整覆盖组件枚举/方法查询/直接与主线程同步调用（自动处理 `Callback.direct()` 与 `LimitReachedException`）、信号收发（含阻塞休眠唤醒）、`Value` userdata 句柄管理、蜂鸣器、内存/能量/时间查询与关机重启。

## 原生 JNI 加速与 QEMU TCG 风格 x86_64 JIT 引擎（Linux & Windows x86_64）

- **三档执行架构（自动选择与无感回退）**：
  1. **JNI x86_64 TCG-JIT 零回退引擎（`v0.12.0` 默认，`enableNativeAccelerator=true`, `enableNativeJit=true`）**：基于 QEMU TCG + SoftMMU 第一性原理构建的零解释器回退动态二进制翻译器（零信号处理器、100% JVM 安全、**`jit_fallback_steps == 0`**）：
     - **三组直映 SoftMMU + 零开销 SMC / `LR/SC` 守卫 + 单次 PTW 慢路径直通**：16 字节紧凑直映 `tlb_r`/`tlb_w[4096]`（U-mode / S-mode `SUM=0` / S-mode `SUM=1` 三组独立页表快表，`ECALL`/`SRET`/`MRET` 切换零 TLB 清空），任意宽度 `1/2/4/8 B` 访存（含页内非对齐）仅需 **8 条 x86_64 指令**单次比较直达宿主机 RAM；SMC 代码页与 `LR/SC` 保留位通过 tag bit-0 慢路径位实现正常写零额外指令开销；统一 **SysV AMD64 + Win64 ABI 安全 C-Helper 跳板**直接处理跨 4K 访存、`MPRV=1`、SMC、单次页表遍历（消除双重 PTW）Sv39 缺页、`MMIO`/`SBI`/`WFI` 宿主机 VM-Exit，以及所有合法/非法指令陷阱。
     - **100% RV64GC ISA 覆盖与独立单指令子缓存（零 `BUDGET_LT_TB` 回退）**：全面内联 SSE2 `FCVT.S.D`/`FCVT.D.S`/`FCVT.{S,D}.{W,WU,L,LU}` 与全 5 种浮点舍入模式（`RNE`/`RTZ`/`RDN`/`RUP`/`RMM` + 动态 `frm`）、`MRET` 与 `EBREAK`，并通过强类型 C Helper 精准复用原生 `execute_op_fp`/`execute_fma`/`execute_csr`（含实时 `mcycle`/`minstret`/`time` CLINT 同步）；在 `code_buf` 尾部预留独立 **1024 槽 / 256 KiB 单指令 TB 子缓存（`TB_FLAG_SINGLE_STEP`）**与编译溢出 `max_insns=1` 重试，在零主路径开销下保持 100% 精确 `maxSteps` 与 256 指令 CLINT 边界。
     - **VA 无关物理 PC 缓存与 SATP 标记 L1 跳转缓存**：64 MiB 按需分页可执行代码缓冲 + 131,072 项物理 PC 链式 TB 哈希表（仅以 `(pa_pc, flags)` 索引，经 `cur_va_page` 与 `CONST_PCREL` 实现完全 VA 无关编译，彻底消除 `fork`/`exec` ASLR 重编译与代码缓冲刷新）+ 16,384 项 `(va_gen << 32) | satp_id` 标记 L1 跳转缓存与 4096 桶代码页过滤器；单 TB 最高 96 条指令、**7 槽 GPR (`r9/r10/r11/rsi/rdi/rbp/r15`)** + 3 槽双精度 FP (`xmm3..xmm5`) 动态寄存器分配、自循环预头固定、常量传播与宏融合（`LUI+ADDI`/`AUIPC+ADDI`/`ZF` 复用/`SLLI+ADD -> LEA`）、同页 `JAL` 跟踪内联、跨 4 KiB 页边界 `0xFFE` 指令完整编译，运行时 `CPUID` 启用 `BMI2` 与 `AVX/FMA3`。
  2. **JNI C11 解释器（`enableNativeAccelerator=true`, `enableNativeJit=false`）**：完整 RV64GC + Sv39 纯 C11 解释执行（当手动关闭 JIT 或宿主机禁用可执行内存时自动接管）。
  3. **纯 Java RV64GC 解释器（`enableNativeAccelerator=false` 或非 x86_64 平台自动回退）**：`NativeLoader` 在不支持的操作系统/CPU 架构或加载失败时自动静默回退，永不崩溃。三档引擎的 NBT 存档格式（含稀疏分页内存 `ramSparseZlib`）完全互通。
- **游戏内分析器实时诊断（OpenComputers Analyzer）**：对正在运行的 RISC-V 电脑机箱、服务器机架、微控制器、机器人（潜行右键）或无人机（右键）使用原版 OC **分析器（Analyzer）**，会在保留 OC 原有信息的同时额外输出当前执行引擎（`TCG (JIT)` / `C 解释器 (JNI)` / `Java 解释器`，非 JIT 时附带回退原因）、Guest 状态（`Linux` / `Linux / UEFI` / `M-mode BIOS`）、**真实活跃 CPU `MIPS`（自动过滤 `< 100k` 指令的空闲 WFI 唤醒毛刺并剔除同步刷盘停顿）与有效 OC 调度占空比（`Duty %`）**，以及 TCG-JIT 模式下的 **JIT 命中率（`100.0%`）/ 回退指令数（`0`）/ 宿主机 `VM-exit` 次数 / 已编译 TB 数 / 缓存刷新次数**，便于直观排查真实 JIT 算力与 OC 调度利用率。
- **开箱即用的跨平台原生库**：Mod JAR 内已随包附带零第三方运行库依赖的编译产物：
  - Linux x86_64：`/assets/ocriscv/natives/linux-x86_64/libocriscv_native.so`（动态符号版本上限 `GLIBC_2.14`，兼容所有主流与老旧 Linux 发行版）
  - Windows x86_64：`/assets/ocriscv/natives/windows-x86_64/ocriscv_native.dll`（仅导入系统 `KERNEL32.dll` 与 `msvcrt.dll`，无需 VC++ 运行库）
  - **配置开关（`config/ocriscv.cfg` -> `general`，Config v6 自动迁移）**：
    - `I:maxRamMiB=1024`（范围 `1` ～ `16384`，默认 `1024` = **1 GiB**，最高支持 **16 GiB**）：单台 RISC-V 虚拟机允许分配的最大内存上限（单位 MiB，自动迁移旧版 `maxRamBytes` 自定义值）。
    - `B:enableNativeAccelerator=true`：启用随包原生 C11 JNI 加速器（设为 `false` 强制使用纯 Java 引擎）。
    - `B:enableNativeJit=true`：在原生 JNI 加速器内部启用 QEMU TCG 风格 x86_64 动态二进制翻译（需开启 `enableNativeAccelerator=true`）。
    - `B:unlimitedExecutionSpeed=true`（v4+ 默认开启）：解除每 tick 指令数上限，仅受 `maxSliceMillis` 协作让出时间片与实时暂停/停机检测保护，满速释放 TCG-JIT 性能。
    - `I:maxSliceMillis=40`（范围 `5` ～ `500`，v5 默认 `40 ms` 自动迁移，低于单个 50 ms 服务端 tick）：避免 `synchronized(machine)` 长时间阻塞主线程，同时配合 900-tick 自动存档前协作让出保持极低服务端延迟；CLINT 10 MHz 定时器已与指令预算完全解耦。
  - `S:diskFlushMode=COALESCED`（可选 `COALESCED` / `STRICT`）：控制 `.svhd` 虚拟硬盘响应 guest `VIRTIO_BLK_T_FLUSH` 的刷盘策略；默认 `COALESCED` 在后台守护线程合并 `FD.sync()`（约 250 ms/次），并在 `close()`、世界保存与关机/重启时强制同步 `FD.sync()`；`STRICT` 为每次屏障同步 `FD.sync()`。
  - `I:linuxInstructionsPerTickSlice=20000000`（范围 `10,000` ～ `1,000,000,000`，`unlimitedExecutionSpeed=false` 时生效）：Linux 模式单 tick 指令预算。
  - `I:instructionsPerTickSlice=50000`（范围 `1,000` ～ `100,000,000`，`unlimitedExecutionSpeed=false` 时生效）：M-mode 固件/BIOS 单 tick 指令预算。
  - `I:t4ScreenMaxWidth=8` / `I:t4ScreenMaxHeight=6`（范围 `1` ～ `16`）：T4 多方块屏幕允许的最大拼接宽高方块数。
  - `I:t4PixelsPerBlock=512`（范围 `128` ～ `1920`）：T4 多方块自动分辨率的基础像素/方块缩放系数（上限 `1920×1200`）。
  - `S:defaultUefiEngine=builtin`（可选 `builtin` / `edk2`）：控制 `EEPROM (RISC-V Linux)`（`OCLINUX1`）在内存 `>= 64 MiB` 且存在 UEFI 引导介质时默认使用的 UEFI 引擎（`builtin` 为内置高速 HLE UEFI，`edk2` 为正版 TianoCore EDK II UEFI；`EEPROM (EDK II UEFI)` 始终使用 EDK II）。
  - `I:uefiBootTimeoutSeconds=3`（范围 `0` ～ `30`，默认 `3`）：通过 `fw_cfg` `etc/boot-menu-wait` 暴露给 TianoCore EDK II 的启动菜单等待秒数。
- **实测三方多负载对比基准（`v0.12.0` TCG-JIT 零回退引擎，3 引擎位级精确一致）**：

| 测试负载 | 纯 Java 解释器 | JNI C11 解释器 | JNI x86_64 TCG-JIT (`v0.12.0`) | 相对纯 Java 加速 | 实测说明 |
|---|---|---|---|---|---|
| **20M 整数 ALU 循环** | `162.22 ms` (`123.3 MIPS`) | `81.75 ms` (`244.7 MIPS`) | **`1.36 ms` (`14,702.3 MIPS`)** | **`119.25x`** | `60.10x` vs JNI 解释器，`0` 回退 |
| **10M Sv39 虚存 `ld`/`sd` 循环** | `127.94 ms` (`78.2 MIPS`) | `68.35 ms` (`146.3 MIPS`) | **`1.78 ms` (`5,608.5 MIPS`)** | **`71.75x`** | SoftMMU 单次比较，`0` 回退 |
| **10M RV64D 浮点/FMA3 循环** | `4,035.92 ms` (`2.5 MIPS`) | `63.97 ms` (`156.3 MIPS`) | **`4.09 ms` (`2,446.8 MIPS`)** | **`987.53x`** | `15.65x` vs JNI 解释器，`0` 回退 |
| **9M SSE2 `FCVT` + 非 RNE 浮点循环** | `91.20 ms` (`98.7 MIPS`) | `51.54 ms` (`174.6 MIPS`) | **`4.67 ms` (`1,926.3 MIPS`)** | **`19.52x`** | `11.03x` vs JNI 解释器（Win11 `1,921.4 MIPS` / `19.44x`），`0` 回退 |
| **5M `JALR` 间接调用/返回** | `39.90 ms` (`125.3 MIPS`) | `21.56 ms` (`231.9 MIPS`) | **`4.08 ms` (`1,224.7 MIPS`)** | **`9.77x`** | SATP 标记 L1 + VA 无关 `cur_va_page` 调度 |
| **真实 Alpine Linux 3.25 UEFI + OpenRC 启动至 `login:`** | — | — | **Linux `7.256 s` (`1,011.9 MIPS`) / Win11 `6.522 s` (`1,125.3 MIPS`)** | — | **`jit_fallback_steps == 0`（`100.00%` JIT！）**、仅 `1` 次刷新，`~122k` VM-Exit |
| **OC 20 TPS 模拟启动（`RiscVArchitecture`）** | — | — | **`8.708 s`（Wall `1,314.9 MIPS`, Duty `83.0%`）** | — | `gpuCopy=15`、Linux 阶段 `0` 次同步刷盘停顿 |
| **重度用户态负载（`80×true` + `tar\|gz` + `gunzip\|sha256` + `find\|xargs sha256`）** | — | — | **Linux `0.497 s` (`1,147.2 MIPS`) / Win11 `0.478 s` (`1,195.2 MIPS`)** | — | `0` 次刷新，较 v3 (`1.59 s`) 提速 **3.3x** |
| **Ext4 读写 + 50×`fsync`（Win11 NTFS `COALESCED` vs `STRICT`）** | — | — | **`0.251 s` (`463.7 MIPS`) vs `0.493 s` (`229.0 MIPS`)** | — | Windows NTFS 下 **2.0x** 提速（`0` vs `103` 次刷盘阻塞） |

- **重新编译原生库**：源码位于 `native/`（含 `ocriscv_native.{h,c}` 与 `ocriscv_jit.{h,c}`），可通过以下命令重新编译：

```bash
make -C native
```

## 构建与测试

```bash
./gradlew test build
```

构建产物位于 `build/libs/`。将其放入 GTNH 客户端/服务端的 `mods/` 目录（需要安装 GTNH 版 `OpenComputers`）。

## 光驱（`optical_drive`）、光盘制造机（`disc_maker`）与刻录机（`optical_burner`）组件 API

### 只读光驱（`optical_drive`）

普通光驱仅用于读取与引导光盘；所有写入方法均返回 `(false, "optical drive is read-only; use an Optical Burner")`。

| 方法 | 类型 | 说明 |
|---|---|---|
| `isEmpty(): boolean` | direct | 是否未插入光盘 |
| `getMediaType(): string\|nil` | direct | 返回 `"cdrom"`/`"cdr"`/`"cdrw"`/`"dvdrom"`/`"dvdr"`/`"dvdrw"`/`"evdrom"`/`"evdr"`/`"evdrw"` 或 `nil` |
| `getLabel(): string\|nil` | direct | 返回当前光盘卷标 |
| `getIsoName(): string\|nil` | direct | 返回已刻录的服务端 `.iso` 文件名，若无则返回 `nil` |
| `isReadOnly(): boolean` | direct | 恒为 `true`（只读光驱） |
| `isFinalized(): boolean` | direct | 当前光盘是否已封盘 |
| `getCapacity(): number` | direct | 返回总容量（64 位字节，700 MB / 4.7 GB / 8.5 GB） |
| `getUsed(): number` | direct | 返回已用空间（字节） |
| `getFilesystemAddress(): string\|nil` | direct | 返回挂载的只读 `filesystem` 组件地址 |
| `eject(): boolean` | sync | 从光驱正面弹出当前光盘 |

### 通电光盘制造机（`disc_maker`）

需连接 OC 电网（`6000` OC 能量缓存）。用于压制带服务端 `.iso` / 内置 Live CD 的只读 ROM 光盘或制造空白可写 `-R`/`-RW` 光盘；输入槽 `0..2` 接受对应原料（支持 OreDictionary），输出槽 `3` 仅支持提取。

| 方法 | 类型 | 说明 |
|---|---|---|
| `isBusy(): boolean` | direct | 返回当前是否正在压制（含低电暂停状态） |
| `getProgress(): number, number, number, boolean` | direct | 返回进度百分比（`0..100`）、已完成 tick、总 tick 与是否低电暂停 |
| `getEnergy(): number, number, number` | direct | 返回 `localBuffer, localBufferSize, globalBuffer` |
| `getStatus(): string` | direct | 返回当前人类可读状态信息 |
| `listImages(): table` | direct | 返回可用 ROM 镜像表（3 款 `builtin:*` Live CD 与服务端 `.iso` 文件名 → 字节数，内置镜像为 `0`） |
| `makeDisc(format: string, mode: string[, imageId: string]): boolean, string` | sync | 发起制造任务：`format` 为 `"cd"`/`"dvd"`/`"evd"`，`mode` 为 `"rom"`/`"r"`/`"rw"`；`rom` 必须指定有效且适配容量的 `imageId`，`r`/`rw` 严格忽略 `imageId` 产出空白盘 |
| `cancel(): boolean, string` | sync | 取消当前任务，不损耗任何已放入的原材料 |

### 通电光盘刻录机（`optical_burner`）

需连接 OC 电网（4000 能量缓存）。服务端 ISO 刻录可通过 GUI 或任意 OC 电脑调用；自定义文件刻录/擦除/封盘仅允许 **RISC-V (`RiscVArchitecture`)** 系统调用。

| 方法 | 类型 | 权限 / 耗电 | 说明 |
|---|---|---|---|
| `isEmpty()` / `getMediaType()` / `getLabel()` / `getIsoName()` | direct | 无限制 | 查询光盘介质、卷标与服务端 ISO 文件名 |
| `isReadOnly()` / `isFinalized()` / `getCapacity()` / `getUsed()` / `getFilesystemAddress()` | direct | 无限制 | 查询光盘只读状态、容量与挂载的只读文件系统地址 |
| `getEnergy(): number, number, number` | direct | 无限制 | 返回 `localBuffer, localBufferSize, globalBuffer` |
| `isBurning(): boolean` / `getBurnProgress(): number` | direct | 无限制 | 查询当前是否正在刻录 ISO 及百分比进度（0～100） |
| `listServerIsos(): table` | direct | 无限制 | 返回服务端 `config/ocriscv/isos/` 中可用镜像映射 `filename -> sizeBytes` |
| `burnServerIso(name: string): boolean, string` | sync | 需通电（启动检查 200，40 tick 共 1000） | 启动服务端 `.iso` 刻录（自动校验容量，`-R` 完成后自动封盘） |
| `burnFile(path: string, data: string): boolean[, string]` | sync | **仅 RISC-V** + 耗电 | 向可写 CD/DVD/EVD 刻录文件（持久化至存档 UUID 目录） |
| `appendFile(path: string, data: string): boolean[, string]` | sync | **仅 RISC-V** + 耗电 | 向可写光盘上的文件追加内容 |
| `deleteFile(path: string): boolean[, string]` | sync | **仅 RISC-V** + 耗电 | 删除可写光盘上的文件或目录 |
| `mkdir(path: string): boolean[, string]` | sync | **仅 RISC-V** + 耗电 | 创建目录 |
| `setLabel(label: string): boolean[, string]` | sync | **仅 RISC-V** + 耗电 | 设置可写光盘卷标 |
| `erase(): boolean[, string]` | sync | **仅 RISC-V** + 耗电（GUI 可直接擦除） | 擦除 CD-RW / DVD-RW / EVD-RW 上的全部文件与 ISO 引用 |
| `finalizeDisc(): boolean[, string]` | sync | **仅 RISC-V** + 耗电（GUI 可直接封盘） | 封盘 CD-R / DVD-R / EVD-R，永久锁定为只读 |
| `eject(): boolean[, string]` | sync | 刻录中禁用 | 从刻录机正面弹出当前光盘 |

### 服务端 ISO 压制、刻录与自定义刻录示例

1. **服务端 ISO 镜像直接压制 ROM 光盘（推荐，光盘制造机）**：
   - 将 `.iso` 镜像（例如 `alpine-standard-*-riscv64.iso` 或自定义 ISO 9660 镜像）放入服务端目录 `config/ocriscv/isos/`。
   - 将 **光盘制造机** 接入 OC 电网，右键打开 GUI，点击列表中的目标 `.iso`（自动切换为 `ROM` 模式并选定最小适配规格 `CD`/`DVD`/`EVD`），按槽位虚影放入对应原料并点击 `Make`（或通过 OC 电脑调用 `disc_maker.makeDisc("dvd", "rom", "alpine.iso")`）。
   - 压制完成的 `CD-ROM`/`DVD-ROM`/`EVD-ROM` 为永久只读介质（刻录机禁止修改），直接放入只读 **光驱** 即可 O(1) 内存挂载 ISO 9660 文件系统或启动 UEFI/Linux！
2. **空白可写盘制造与服务端 ISO 刻录（光盘制造机 + 光盘刻录机）**：
   - 先在 **光盘制造机** 切换 `-R` 或 `-RW` 模式制造空白可写光盘；
   - 再将空白光盘放入通电的 **光盘刻录机**，右键打开 GUI 选择 `.iso` 点击 `Burn ISO`，或在 RISC-V 终端执行 `isolist` 与 `burniso <filename>`。
3. **RISC-V 自定义内容刻录与克隆**：
   - 在 **光盘制造机** 压制 `Alpine-RV 3.20 Live CD` 并放入 **光驱**，另造一张空白 `CD-R`/`DVD-R`/`EVD-RW` 放入通电的 **光盘刻录机**，连入同一 RISC-V 计算机的 OC 网络。
   - 开机后执行 `cdinfo` 查看光驱与刻录机能量/状态，输入 `burn /notes.txt hello risc-v` 刻录单个文件，或输入 `burnclone` 将当前可启动系统克隆到空白光盘；随后 `finalize` 封盘并 `eject` 取出即可带到其他 RISC-V 计算机启动。

### 通电数据下载器（`data_downloader`）与 8 种虚拟硬盘镜像格式

**数据下载器**（`ocriscv:data_downloader`，合成：上行 `铁锭 + T2 芯片 + 铁锭`、中行 `漏斗 + T1 硬盘 + 漏斗`、下行 `铁锭 + 电容 + 铁锭`）需接入 OC 电网（`8000` OC 能量缓存），可将服务端 `config/ocriscv/disks/` 目录下的主流虚拟硬盘镜像流式转换并原子写入 **OC 大容量硬盘（`128 MB ～ 64 GB`）** 或同网络 **OpenComputers RAID 阵列（最高 `3×64 GB = 192 GB`）** 的持久化稀疏虚拟磁盘（`<世界存档>/ocriscv/disks/<uuid>.svhd`），刷写完毕后直接插入/连接至 RISC-V 电脑机箱或服务器即可通过 VirtIO-Blk（`/dev/vda`）引导或通过 VirtIO-SCSI 热挂载。

| 格式扩展名 | 徽章 | 支持特性与安全限制 |
|---|---|---|
| `.svhd` | `SVHD` | 原生 `OCSVHD1` v1 稀疏镜像，L1/L2 越界校验，O(1) 稀疏跳过 |
| `.raw` / `.img` | `RAW` | 平铺原始镜像，按 64 KiB 分块跳过全零区 |
| `.img.gz` / `.raw.gz` | `GZ` | 流式 `GZIPInputStream` 解压，实时防 Zip-Bomb（超出目标硬盘容量立即熔断） |
| `.qcow2` | `QCOW2` | v2/v3 标准簇、零簇与 bit-62 zlib 压缩簇；拒绝 `backing_file`、加密及不兼容 v3 扩展（`corrupt`/`external_data_file`/`zstd`/`extended_l2`） |
| `.vhd` | `VHD` | `conectix` 尾块校验和，支持 Fixed (`2`) & Dynamic (`3` `cxsparse` + BAT + 位图)；拒绝 Differencing (`4`) |
| `.vhdx` | `VHDX` | CRC32C Castagnoli 校验最高序号头、Region/Metadata 表与交错 BAT；拒绝未重放脏日志与 `HasParent` 差分盘 |
| `.vmdk` | `VMDK` | `KDMV` `monolithicSparse` / `streamOptimized`（zlib 压缩颗粒 + 尾头回退）及同目录单 Extent `monolithicFlat`（自动隐藏 `-flat.vmdk`）；拒绝 `parentFileNameHint` 与路径穿越 |
| `.vdi` | `VDI` | VirtualBox v1.1 Dynamic (`1`) & Fixed (`2`)，O(1) 跳过 `FREE`/`ZERO` 块；拒绝 Undo (`3`) / Diff (`4`) 与父盘 UUID |

**`data_downloader` OC 组件 API**：

| 方法 | 说明 |
|---|---|
| `listImages(): table` | 列出 `config/ocriscv/disks/` 下全部有效/无效镜像及其 `name`、`format`、`virtualSize`、`fileSize`、`exactSize`、`valid` |
| `listTargets(): table` | 列出全部可用刷写目标（本地槽位 HDD 与同网连接的 OpenComputers RAID 阵列，含 `id`、`type`、`ready`、`filledSlots`、`capacity`、`label`、`x/y/z`、`inUseByVm`） |
| `getStatus(): table` | 返回当前下载状态（`busy`、`paused`、`state`、`status`、`image`、`targetId`、`targetType`、`progress`、`processedBytes`、`totalBytes`、`writtenBytes`、`speedBytesPerSec`、`energy`、`maxEnergy`、`hasHdd`、`hddCapacity`、`hddLabel`、`hddImage`、`raidCount`） |
| `startDownload(name: string[, targetId: string]): boolean, string` | 启动异步镜像下载（省略 `targetId` 或传 `""`/`"local"` 刷写本地 HDD；传入 RAID UUID 直接刷写同网 RAID；启动扣电 `200 OC`，运行 `20 OC/tick`，欠电自动暂停并保留进度） |
| `cancel(): boolean, string` | 取消当前下载，立即清理 `.tmp` 并保持目标原有 `.svhd` 完好无损 |

## 启动约定（Guest ABI）

- **物理内存布局**：`RAM_BASE = 0x80000000`，大小等于计算机内安装的 OC 内存条总容量（默认最小 `64 KiB`，最大 `1 GiB`，最高可配置 `16 GiB`，可在 `config/ocriscv.cfg` 调整）。
- **入口寄存器状态**：
  - `pc`：ELF64 `e_entry` 或 Raw Binary 的 `0x80000000`
  - `sp (x2)`：`RAM_BASE + ramSize`
  - `a0 (x10)`：`RAM_BASE`
  - `a1 (x11)`：`ramSize`（字节）
  - `a2 (x12)`：`ABI_VERSION`（当前为 `1`）

## ECALL 系统调用表

系统调用号放在 `a7 (x17)`，参数放在 `a0..a5`，返回值在 `a0`（负数表示错误码），辅助返回值在 `a1`。

| 编号 (`a7`) | 名称 | 参数 | 说明 |
|---|---|---|---|
| `0x00` | `SYS_SHUTDOWN` | `a0=reboot` | 关机（`0`）或重启（非 `0`） |
| `0x01` | `SYS_CRASH` | `a0=msgPtr, a1=msgLen` | 触发 OC 机器崩溃并在分析器显示消息 |
| `0x02` | `SYS_SLEEP` | `a0=ticks` | 休眠指定 tick（有信号时提前唤醒） |
| `0x03` | `SYS_UPTIME` | - | 返回 `a0=uptimeMs`, `a1=worldTimeTicks` |
| `0x04` | `SYS_MEMORY_INFO` | - | 返回 `a0=ramSize`, `a1=RAM_BASE` |
| `0x05` | `SYS_ADDRESS` | `a0=outPtr, a1=outCap` | 获取计算机自身节点地址 |
| `0x06` | `SYS_TMP_ADDRESS` | `a0=outPtr, a1=outCap` | 获取 tmpfs 地址 |
| `0x07` | `SYS_BEEP` | `a0=freqHz, a1=durMs` | 播放蜂鸣音 |
| `0x08` | `SYS_BEEP_PATTERN` | `a0=patPtr, a1=patLen` | 播放点划蜂鸣码 |
| `0x09` | `SYS_ENERGY` | - | 返回 `a0=globalBuffer`, `a1=globalBufferSize` |
| `0x0A` | `SYS_DEBUG_LOG` | `a0=msgPtr, a1=msgLen` | 输出调试日志（需在配置中开启） |
| `0x10` | `SYS_PULL_SIGNAL` | `a0=timeoutTicks, a1=outPtr, a2=outCap` | 拉取信号（`0` 非阻塞，`<0` 永久等待） |
| `0x11` | `SYS_PUSH_SIGNAL` | `a0=namePtr, a1=nameLen, a2=argsPtr, a3=argsLen` | 向自身推送信号 |
| `0x20` | `SYS_COMPONENT_LIST` | `a0=filterPtr, a1=filterLen, a2=exact, a3=outPtr, a4=outCap` | 列出可见组件（返回 `MAP`） |
| `0x21` | `SYS_COMPONENT_TYPE` | `a0=addrPtr, a1=addrLen, a2=outPtr, a3=outCap` | 查询组件类型名 |
| `0x22` | `SYS_COMPONENT_SLOT` | `a0=addrPtr, a1=addrLen` | 查询组件所在槽位 |
| `0x23` | `SYS_COMPONENT_METHODS` | `a0=addrPtr, a1=addrLen, a2=outPtr, a3=outCap` | 列出组件方法及标志位（`direct/getter/setter`） |
| `0x24` | `SYS_COMPONENT_DOC` | `a0=addrPtr, a1=addrLen, a2=mPtr, a3=mLen, a4=outPtr, a5=outCap` | 查询方法文档 |
| `0x25` | `SYS_COMPONENT_INVOKE` | `a0=&oc_invoke_req_t` | 调用组件方法（自动处理直接/同步调用） |
| `0x26` | `SYS_VALUE_INVOKE` | `a0=handle, a1=mPtr, a2=mLen, a3=&oc_io_desc_t` | 调用 `Value` userdata 方法 |
| `0x27` | `SYS_RESULT_READ` | `a0=outPtr, a1=outCap` | 读取上次因缓冲区过小（`-4`）缓存的结果 |
| `0x28` | `SYS_VALUE_DISPOSE` | `a0=handle` | 释放 `Value` userdata 句柄 |
| `0x29` | `SYS_VALUE_METHODS` | `a0=handle, a1=outPtr, a2=outCap` | 列出 `Value` userdata 方法 |
| `0x30` | `SYS_BOOT_LINUX` | `a0=&oc_linux_boot_req_t` | 从自定义 M-mode 引导器直接加载 Linux `Image`/`ELF64` 并切换至 S-mode + Host SBI |

## 启动真实 `riscv64` Linux 系统

本 Mod 提供完整的 **QEMU `virt` 兼容 RV64GC 平台**（Sv39 MMU + RV64F/D + Host SBI v1.0 + CLINT/PLIC/NS16550A/VirtIO-Blk/Syscon + 自动生成 FDT `.dtb`），可直接引导标准 `riscv64` Linux 内核（如 Buildroot、Alpine Linux、Debian `riscv64`）：

1. **硬件配置建议**：
   - CPU 切换为 `RISC-V (RV64GC)`；
   - 装配 **128 MB ～ 512 MB** 本 Mod 提供的按需分页大容量内存条（UEFI 固件最低 16 MB，官方 Alpine/Debian `riscv64` ISO 推荐 256 MB ～ 512 MB）；
   - 安装显卡、屏幕与键盘（UEFI `ConOut`/`ConIn` 与 Linux `ttyS0` 自动同步 OC 屏幕实际分辨率与 `screen_resized` 事件）；
   - （可选联网）插入 OpenComputers **因特网卡（Internet Card）** 并确保 OC 配置允许联网，系统将自动挂载 `VirtIO-Net`（`eth0`，`10.0.2.15/24`，网关/DNS `10.0.2.2`，支持 `udhcpc`/`dhclient`/`ping`/`dig`/`ntp`/`apk`/`wget`/`curl`）；
   - 机箱 EEPROM 槽放入 **`EEPROM (RISC-V Linux)`**（合成：`空 EEPROM + 指南针`）或 **`EEPROM (EDK II UEFI)`**（真实 TianoCore EDK II 固件，最低 `64 MiB` 内存，支持 `F2`/`ESC` Setup、持久化 NVRAM 与零硬盘启动；合成：`任意 OC EEPROM + 红石中继器`）。
2. **准备内核与镜像（任选其一）**：
   - **方式一（标准 UEFI 光盘 ISO + OC 硬盘 — 真实虚拟机引导与安装）**：将官方 `riscv64` Linux `.iso`（如 `alpine-standard-*-riscv64.iso`）放入服务端 `config/ocriscv/isos/`，使用 **光盘制造机** 直接压制为只读 `CD-ROM`/`DVD-ROM`/`EVD-ROM`（或刻录至 `-R`/`-RW`）后插入光驱，并在机箱插入任意 OC 硬盘（推荐本 Mod 的 `512 MB ~ 4 GB` 硬盘）。内置 RISC-V64 UEFI 固件会自动将光盘挂载为 VirtIO-SCSI `/dev/sr0`（RO）、OC 硬盘挂载为 VirtIO-Blk `/dev/vda`（RW，持久化至 `<世界存档>/ocriscv/disks/<uuid>.svhd`），按 El Torito / GPT 找到 FAT ESP 并原生运行 **`/EFI/BOOT/BOOTRISCV64.EFI`**（自动为 Live ISO 确保 `console=ttyS0 console=hvc0` 与 `virtio_mmio,virtio_console,virtio_scsi,sr_mod,isofs`）；将系统安装至 `/dev/vda` 并弹出光盘后，下次开机自动从硬盘 UEFI ESP 启动。
   - **终端、鼠标与已有硬盘迁移建议（Linux Guest，v0.14.2）**：
     - 全新安装的 Alpine Linux 自动以 `/dev/hvc0` 启动并具备原生硬件 `TIOCGWINSZ` 与实时 `SIGWINCH`；已有旧版 `/dev/ttyS0` `.svhd` 硬盘挂载 SDK 软盘后执行 **`sh /mnt/sdk/setup-console.sh && reboot`** 即可一键迁移至 `/dev/hvc0` + `xterm-256color`（同时安装安全的 `/etc/profile.d/oc-resize.sh` 兜底脚本）。
     - 在 `hvc0` / `ttyS0` 终端使用 `tmux`（`~/.tmux.conf` 加入 `set -g mouse on`）、`nano -m` 或 `htop` 鼠标时，请保持 T4 为 **`Auto` 或 `Text` 模式**（T4 **`Pixel` 模式** 将鼠标事件以 Linux `evdev` `/dev/input/event1` 投递给 Xorg `xf86-input-libinput` + `eudev` / Wayland / SDL2 / `gpm -t evdev`，内核 `fbcon` `tty1` 不处理 `evdev` 鼠标）；同时请确保机箱已安装任意 OC 显卡（`gpu` 或 `riscv_gpu`）。
   - **方式二（OC 硬盘显式镜像 / 非 UEFI 镜像回退）**：在硬盘放入持久化虚拟磁盘镜像（`/virtio-disk.img`、`/disk.img`、`/boot/rootfs.img`）或直接放入 `/boot/vmlinuz-*` / `/boot/Image(.gz)`（支持 gzip 与 EFI `zimg` 容器）、可选 `initramfs*`/`initrd*` 与 `/boot/cmdline.txt` 直接引导。
3. **默认内核启动参数**：
   - 存在 initrd 且未提供 `/boot/cmdline.txt` 时默认：`console=ttyS0 earlycon=sbi rdinit=/init`
   - 无 initrd 且未提供 `/boot/cmdline.txt` 时默认：`console=ttyS0 earlycon=sbi root=/dev/vda rw`
   - 可在 `config/ocriscv.cfg` 中调整 `maxRamMiB`（默认 `1024` = 1 GiB，最高 `16384` MiB = 16 GiB）、`unlimitedExecutionSpeed`（默认 `true`）、`maxSliceMillis`（默认 `40` ms）、`diskFlushMode`（默认 `COALESCED`）与 `linuxInstructionsPerTickSlice`（默认 `20000000`，最高 `1000000000`）以按需调节 VM 最大内存、Linux 性能上限、磁盘刷盘策略与服务器 TPS 占用。

## 游戏内快速上手

1. 手持任意 OpenComputers CPU **潜行右键**，将架构切换为 `RISC-V (RV64GC)`，装入机箱（同时装好内存、显卡、连接屏幕和键盘；如需大内存或大硬盘可直接使用本 Mod 提供的 `16 MB ~ 512 MB` 内存条与 `128 MB ~ 4 GB` 硬盘）。
2. 在机箱 EEPROM 槽放入 **`EEPROM (RISC-V BIOS)`**（用于 RiscOS / Live CD，合成：`空 EEPROM + 红石火把`）或 **`EEPROM (RISC-V Linux)`**（用于真实 `riscv64` Linux / UEFI ISO，合成：`空 EEPROM + 指南针`）。
3. 选择以下任一启动介质：
   - 在机箱软驱槽或外置磁盘驱动器放入 **`RiscOS (RISC-V)`** 软盘；或
   - 在与机箱相连的 **光驱** 中放入由 **光盘制造机** 压制的 **`Alpine-RV 3.20`** / **`TinyCore-RV 15`** / **`Debian-RV 12`** Live CD 或服务端 `.iso` ROM 光盘。
4. 开机后 BIOS 将自动加载 `/boot/kernel.bin` 并进入交互式终端。

## BIOS 引导协议与固件重新编译

- BIOS 位于 `firmware/bios/bios.c`，RiscOS 内核位于 `firmware/riscos/kernel.c`，三款 Linux Live CD 内核源码位于 `firmware/linux_cd/`，均可通过 `clang --target=riscv64-unknown-elf` 与 `tools/rv64link.py` 重新编译（`make -C firmware` / `make -C firmware/linux_cd`）。
- BIOS 扫描真实磁盘/光盘（优先于 `tmpfs`）中的 `/boot/kernel.elf`、`/boot/kernel.bin`、`/init.elf`、`/init.bin`，将原始 `.bin` 加载到 `0x80004000`（ELF64 按 `PT_LOAD` 段地址加载，要求 `>= 0x80004000`），并按以下寄存器约定跳转进入内核入口：
  - `a0`: `ram_base` (`0x80000000`)
  - `a1`: `ram_size`（字节）
  - `a2`: `boot_fs`（指向启动磁盘 OC 地址的以 `\0` 结尾字符串）
  - `a3`: `gpu`（指向已绑定显卡地址字符串，无显卡为 `0`）
  - `a4`: `screen`（指向屏幕地址字符串，无屏幕为 `0`）

## 编写并烧录自定义 RISC-V EEPROM 示例

参见 `examples/` 目录（包含 `oc_abi.h`、`hello_gpu.c`、`link.ld`、`Makefile`）：

```bash
cd examples
make
```

在游戏中的 Lua 电脑上可使用 OpenOS 将 `hello_gpu.bin`（或 `hello_gpu.elf`）写入 EEPROM（`eeprom.set(data)`），然后将该 EEPROM 与切换为 `RISC-V (RV64GC)` 的 CPU 装入机箱开机即可运行。
