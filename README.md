# OpenComputers RISC-V (`ocriscv`)

面向 **Minecraft 1.7.10（GTNH 非官方版 OpenComputers）** 的纯 Java **64 位 RISC-V（RV64GC + Sv39 + SBI v1.0）** CPU 架构与存储扩展 Mod，既完整兼容 M-mode OpenComputers ECALL 固件（RISC-V BIOS / RiscOS / Live CD），也支持直接引导真实 **`riscv64` Linux 内核**，参考 [OpenComputers Custom Architectures 教程](https://ocdoc.cil.li/tutorial:modding_architecture) 实现。

## 核心特性

- **三档执行引擎 RV64GC + Sv39 仿真器（JNI x86_64 TCG-JIT v3 + JNI C11 解释器 + 纯 Java 自动回退）**：编译为 Java 8 字节码，兼容 GTNH 1.7.10（Java 8 及 lwjgl3ify Java 17/21/25），内置 **Linux x86_64（`.so`，最高仅依赖 `GLIBC_2.14`）** 与 **Windows x86_64（`.dll`，仅依赖系统 `KERNEL32.dll`/`msvcrt.dll`）** 零外部依赖原生加速库，默认启用 **QEMU TCG 风格 x86_64 优化动态二进制翻译器（JIT v3）**（整数循环实测 **~15,300 MIPS / 123x vs Java**、Sv39 虚存访存 **~1,770 MIPS**、RV64D FMA3 浮点 **~2,220 MIPS / 889x vs Java**、间接 `JALR` 调用 **~2,160 MIPS**；真实 Alpine Linux 3.25 `riscv64` 完整 UEFI 启动至 `login:` 仅 **~13 秒**，真实 Linux 内核+用户态吞吐 **300 ～ 780 MIPS**，JIT 命中率 **99.994%**）；在非 x86_64 平台或手动关闭配置项时无缝回退 JNI C 解释器或纯 Java 解释器，且跨后端 NBT 存档完全互通。
  - `RV64I` / `RV64M` / `RV64A` / `RV64C`：完整 64 位整数、乘除法（含精确 128 位高位乘法）、`LR/SC` 与全部 `AMO*` 原子指令、16 位压缩指令（含 `C.FLD`/`C.FSD`/`C.FLDSP`/`C.FSDSP`）
  - `RV64F` / `RV64D`：完整单/双精度 IEEE 754 浮点单元（含 NaN-boxing、精确 FMA、舍入/饱和转换、`FCLASS`、`fcsr`/`frm`/`fflags` 及 `mstatus.FS` 脏位追踪）
  - **M/S/U 特权级 + Sv39 MMU**：完整 Machine / Supervisor / User 三态特权级、`medeleg`/`mideleg` 异常与中断委派、Sv39 三级页表（4 KiB / 2 MiB / 1 GiB 大页 + 4096 项直映软件 TLB + 精准单页 `SFENCE.VMA` 失效）、`SRET`/`MRET`/`WFI`
  - **QEMU `virt` 兼容硬件平台 + Host SBI v1.0 + FDT `.dtb` 生成器**：内置 SiFive CLINT（精确 10 MHz 墙钟时间基准，与指令预算解耦）、PLIC（31 路外部中断）、NS16550A 串口（`ttyS0`，`0x10000000` IRQ 10）、SiFive Syscon（`0x00100000` 关机/重启）、Modern VirtIO-MMIO v2 块设备（`0x10001000..0x10008000` IRQ `1..8`，`/dev/vda`..）、**Modern VirtIO-MMIO v2 网卡 + 纯 Java 用户态 NAT 网络协议栈（`0x10009000` IRQ 9，`eth0`）**、Host SBI v1.0（Base/TIME/sPI/RFNC/HSM/SRST/DBCN + Legacy v0.1）与纯 Java 二进制设备树（`.dtb`）构建器（内置 `/chosen/rng-seed` 512 位启动熵种子，并配合 UEFI `EFI_RNG_PROTOCOL` 让 Linux 在 `t=0` 瞬时完成 `crng init done`，消除 OpenRC / `sshd` 等服务的 `getrandom()` 熵阻塞）
  - **VirtIO-Net 虚拟网卡（严格依赖 OpenComputers 网卡组件）**：仅当计算机连入 OpenComputers **因特网卡（`internet` 组件）** 且 OC 配置允许联网时自动挂载 `virtio-net`（`0x10009000`，PLIC IRQ 9，虚拟局域网 `10.0.2.0/24`、网关/DHCP/DNS `10.0.2.2`、租约 `10.0.2.15`），并在**世界重载 / 服务端重启（NBT `load()` + `onConnect()`）时自动重建挂载并恢复 VirtQueue 环路状态**；内置非阻塞 ARP、DHCP（DORA）、**跨平台加固 ICMP（网关与外部主机异步 `ping`：Windows 自动适配 Java 8 与防火墙回退 `ping.exe` 并校验多语言 `TTL=`、Linux/macOS 兼容 BusyBox 标志与 `isReachable()` 回退、策略拦截回包 Type 3 Code 13、TTL 超时回包 Type 11 Code 0）**、异步守护线程 DNS 转发及显式 IPv4 NIO `Selector` TCP/UDP NAT 代理，并完整遵循 OC 的 `internetAccessAllowed`、`tcpEnabled`/`httpEnabled` 及主机/IP 过滤规则；未插 OC 因特网卡时默认离线不暴露网卡设备
  - **VT100/ANSI 终端桥接与 OC 屏幕自适应（`OcConsoleBridge` + UEFI `QueryMode`）**：开机（含硬盘 UEFI/直启、重启与世界重载）自动切回屏幕缓冲区、绑定显卡并同步所连 OC 显卡/屏幕实际分辨率与可视视口（`getResolution`/`getViewport`，兼容 T1/T2/T3 及多方块拼接大屏），实时响应 `screen_resized` 并同步更新 UEFI `EFI_SIMPLE_TEXT_OUTPUT_PROTOCOL` `QueryMode`/`Mode`；将 Linux `ttyS0` 串口输出实时解析为 16 色/256 色 ANSI 帧缓冲按脏行刷新，零延迟即时响应 BusyBox `resize` 与标准 VT100/xterm 终端查询（`ESC 7`/`8`、`ESC[r`、`ESC[6n`、`ESC[?6n`、`ESC[14t`/`18t`/`19t`、`ESC[5n`、`ESC[c`/`ESC[>c`），并将 OC 键盘（含方向键/Home/End/Delete/Ctrl+C/D）与剪贴板输入转发至 UART RX
- **无缝接入原版 OC CPU**：在 `FMLInitializationEvent` 中通过 `li.cil.oc.api.Machine.add(RiscVArchitecture.class)` 注册，游戏中**手持任意原版 OC CPU 潜行右键**即可切换为 `RISC-V (RV64GC)` 架构。
- **内置 RISC-V BIOS、Linux 引导 EEPROM 与默认 RiscOS 系统软盘**：
  - `EEPROM (RISC-V BIOS)`：内置 < 4 KiB 的原生 RV64IMAC 引导程序，自动绑定显卡与屏幕输出 POST 信息，扫描已挂载磁盘/光盘上的 `/boot/kernel.elf`、`/boot/kernel.bin`、`/init.elf`、`/init.bin` 加载启动；无启动盘时等待插盘或按键重试。支持创造/NEI 获取或使用 **空 EEPROM + 红石火把** 合成。
  - `EEPROM (RISC-V Linux)`：内置 `OCLINUX1` 引导头，模拟真实虚拟机固件（类似 QEMU + OVMF/EDK2 + VirtIO-Blk）：
    - **真实虚拟机 UEFI 引导主路径**：自动枚举光驱/刻录机中的原始 `.iso`（只读 `VIRTIO_BLK_F_RO`）、**全部已安装的 OpenComputers 托管硬盘**（原版 OC T1/T2/T3 硬盘与本 Mod 的 `128 MB ~ 4 GB` 大容量硬盘，自动按 UUID 挂载为持久化 64 KiB 分块稀疏磁盘 `.svhd`）、**非托管原生块硬盘（`drive` 组件）**以及旧版显式镜像（`virtio-disk.img`/`disk.img`/`rootfs.img`），统一暴露为多槽位 **VirtIO-MMIO v2 块设备**（`0x10001000..0x10008000`，PLIC IRQ `1..8`，`/dev/vda`..`/dev/vdh`）；直接从原始块设备扇区解析 **El Torito（Sector 17，Platform `0xEF`）/ GPT / MBR** 与 **FAT12/16/32 ESP**，优先从可引导光盘启动、无光盘时自动从已安装系统的 UEFI 硬盘（`/EFI/BOOT/BOOTRISCV64.EFI`）启动，原生运行未经修改的 **GNU GRUB 2** 与 Linux PE32+ EFI Stub，在 OC 屏幕上直接呈现真实 GRUB 交互菜单并引导 Linux 内核！
    - **非 UEFI 镜像无缝回退**：对于不含 UEFI ESP 的精简磁盘或 Buildroot 镜像，自动解析 `grub.cfg`/`extlinux.conf` 或动态扫描 `/boot/` 中的 `vmlinuz*`（含 gzip 与 `CONFIG_EFI_ZBOOT` `"zimg"` 容器）、`Image*`、`vmlinux*` 与配套 `initramfs*`/`initrd*` 直启内核。支持创造/NEI 获取或使用 **空 EEPROM + 指南针** 合成。
  - `RiscOS (RISC-V)` 可启动软盘：默认可选的原生 RV64IMAC 交互式微型操作系统（`/boot/kernel.bin`），支持 `help`、`info`（读取真实 `misa/mcycle/minstret` CSR）、`ls`、`cat`、`lsdev`、`beep`、`echo`、`clear`、`reboot`、`shutdown`。支持创造/NEI、软盘循环合成或使用 **空软盘 + 红石火把** 合成。
- **光驱（只读）与通电光盘刻录机（CD / DVD / EVD + 服务端 ISO 9660 镜像）**：
  - **`光驱`（`optical_drive` 组件，严格只读）**：支持漏斗/管道自动化（`ISidedInventory`）、比较器输出（插盘为 15，空盘为 0）、右键插盘、空手或潜行右键弹出。插盘后将光盘以只读方式挂载为全网络可见（`Visibility.Network`）的 OpenComputers `filesystem` 组件，用于读取数据与引导启动，**不允许刻录或修改**。
  - **`光盘刻录机`（`optical_burner` 组件，需接入 OC 电力）**：内置 `4000` OC 能量缓存（通过 OC 线缆 / 电源转换器 / 电容供电），拥有三种前面板状态灯（空置 / 已插盘 / 激光刻录中）与交互式 GUI：
    - **GUI 直接通电刻录服务端 `.iso` 镜像**：将任意标准 ISO 9660（支持 Joliet UTF-16BE / Rock Ridge 长文件名 / 多 Extent）镜像文件放入服务端 `config/ocriscv/isos/` 目录，右键打开刻录机 GUI 选择镜像并点击 `Burn ISO` 即可耗电刻录（自动校验光盘容量，支持 `Erase RW` 擦除与 `Finalize` 封盘），也可通过任意 OC 电脑调用 `optical_burner.burnServerIso(name)` 触发。
    - **RISC-V 专属自定义内容刻录**：`burnFile`、`appendFile`、`deleteFile`、`mkdir`、`setLabel`、`erase`、`finalizeDisc` 等自定义刻录接口**仅允许运行 `RISC-V (RV64GC)` 架构的计算机调用**且消耗 OC 能量。
  - **9 种真实容量光盘介质与存档级 UUID 持久化**：
    - 写入存档的自定义光盘文件采用流式持久化存储于 `<世界存档>/ocriscv_discs/<uuid>/` 目录（光盘物品 NBT 仅保存元数据与 UUID，杜绝大文件撑爆物品 NBT；测试/无存档上下文自动回退 512 KiB 压缩 NBT 并自动迁移旧存档）。

| 介质系列 | 只读压制盘（ROM） | 一次性刻录盘（-R，可封盘） | 可擦写光盘（-RW，可反复擦除） | 真实容量 |
|---|---|---|---|---|
| **CD** | `CD-ROM` | `CD-R` | `CD-RW` | **700 MB** (`734,003,200 B`) |
| **DVD** | `DVD-ROM` | `DVD-R` | `DVD-RW` | **4.7 GB** (`4,700,000,000 B`) |
| **EVD** | `EVD-ROM` | `EVD-R` | `EVD-RW` | **8.5 GB** (`8,500,000,000 B`) |

- **三款预制可启动 RISC-V Linux Live CD**：
  - **Alpine-RV 3.20 Live CD**（`CD-ROM + 青色染料`）：青白配色终端（`alpine-rv:~# `），精简 Alpine 风格 Live 环境。
  - **TinyCore-RV 15 Rescue CD**（`CD-ROM + 仙人掌绿`）：绿白配色救援光盘（`tc@tinycore-rv:~$ `），适合快速维护与光盘刻录。
  - **Debian-RV 12 Minimal Live CD**（`CD-ROM + 玫瑰红`）：红白配色 Debian 精简终端（`root@debian-rv:~# `）。
  - 全部三款 Live CD 均为真实编译的 RV64IMAC+Zicsr 原生内核（<= 28 KiB，兼容 192 KiB 内存与 T1/T2/T3 显卡），内置命令：`help`、`uname [-a]`、`dmesg`、`free`、`uptime`、`ls`、`cat`、`lsblk`/`lsdev`、`cdinfo`（同时展示只读 `optical_drive` 与通电 `optical_burner` 状态/能量/进度/ISO 名）、`isolist`（列出服务端 `config/ocriscv/isos/` 可刻录镜像及大小）、`burniso <filename>`（命令行触发通电 ISO 刻录）、`burn <path> <text>`、`burnclone`（将当前启动的 Live CD 内核与配置克隆到刻录机中的可写 CD/DVD/EVD 光盘）、`erase`、`finalize`、`eject`、`neofetch`、`memtest`、`clear`、`echo`、`beep`、`reboot`、`poweroff`。
- **大容量 OpenComputers 硬盘（128 MB ～ 4 GB）与 RISC-V VM 硬盘原生兼容**：
  - 提供 **128 MB**（Tier 1）、**256 MB / 512 MB**（Tier 2）、**1 GB / 4 GB**（Tier 3）五档硬盘，直接插入原版 OC 机箱、服务器、机器人、平板与 RAID 的 `Slot.HDD` 槽位。
  - 全链路使用 64 位 `long` 容量计算（`4 GB = 4,294,967,296 B` 无 32 位溢出），支持持久化 UUID 与卷标。
  - **RISC-V VM 模式全硬盘自动挂载（`/dev/vd*`）**：
    - **托管 OC 硬盘（`filesystem` 组件）**：所有容量 `>= 1 MiB` 的可写宿主机存档硬盘（含原版 OC T1/T2/T3 1/2/4 MB 硬盘与本 Mod 128 MB ～ 4 GB 大容量硬盘，正确兼容 GTNH OC `BufferedFileSystem.fileRoot()` 与 `ReadWriteFileSystem.root()`）无需手动放置 `.img` 文件，开机会自动按硬盘持久 UUID 在 `<世界存档>/ocriscv/disks/<uuid>.svhd` 分配并挂载为可读写 **VirtIO-Blk** 硬盘；换插到其他电脑自动携带全部系统与数据，且不污染 OC Lua 文件列表或 `Capacity` 统计。自动排除易失 `tmpfs`、只读光盘/战利品软盘及 `< 1 MiB` 软盘。
    - **非托管 OC 硬盘（`drive` 组件，如扳手切换为 Unmanaged 模式的硬盘）**：自动直连其底层扇区数据与锁定只读状态暴露为 VirtIO-Blk 设备，支持 `VIRTIO_BLK_T_FLUSH` 与世界保存时持久刷盘。
    - **防膨胀断电安全稀疏虚拟磁盘（`SparseDiskBlockBackend` / `.svhd`）**：采用两级 L1/L2 + 64 KiB 按需分配块与全零块自动回收设计，即使在 4 GB 硬盘上执行 GPT 分区（写入磁盘末尾 Backup GPT）也仅占用 **< 256 KiB** 宿主机空间，跨 Windows NTFS / Linux / macOS 零卡顿；同时完全向后兼容已有 `/virtio-disk.img`、`/disk.img`、`/rootfs.img` 原始镜像。
    - **真实光盘安装 -> 硬盘直启闭环**：同时插入安装 ISO 光盘与空白 OC 硬盘时，UEFI POST 会列出全部设备（如 `VirtIO0: [CD-ROM] ... (RO)` 与 `VirtIO1: [HDD] ... (512 MiB, RW)`），优先从光盘引导进入 Linux，在系统内直接对 `/dev/vdb` 分区、格式化、安装系统与 `/EFI/BOOT/BOOTRISCV64.EFI`；弹出光盘重启后，UEFI 固件自动从硬盘的 GPT/MBR ESP 直接引导已安装的 RISC-V Linux！
- **大容量 OpenComputers 内存条（16 MB ～ 512 MB）与按需分页稀疏内存**：
  - 提供 **16 MB / 32 MB**（Tier 1）、**64 MB / 128 MB**（Tier 2）、**256 MB / 512 MB**（Tier 3）六档内存条，直接插入原版 OC `Slot.Memory` 槽位。
  - `RamMemory` 采用 **64 KiB 稀疏按需分页（Demand-Paged）** 架构：即使装配 512 MB ～ 1 GB 内存，未触及页面零 JVM 堆占用，且 NBT 持久化仅压缩已分配页面（同时向后兼容旧版 `ramZlib` 存档），默认最大内存上限提升至 **1 GiB**（最高可在配置中调整至 **1.5 GiB**）。
- **双格式 EEPROM 启动 & Lua 脚本防误插提示**：开机自动读取安装的 OC `eeprom` 组件，支持 **ELF64 RISC-V** 与 **Raw Flat Binary**；若误插了默认 Lua BIOS 文本脚本，会直接给出清晰错误提示。
- **ECALL 系统调用 ABI**：完整覆盖组件枚举/方法查询/直接与主线程同步调用（自动处理 `Callback.direct()` 与 `LimitReachedException`）、信号收发（含阻塞休眠唤醒）、`Value` userdata 句柄管理、蜂鸣器、内存/能量/时间查询与关机重启。

## 原生 JNI 加速与 QEMU TCG 风格 x86_64 JIT 引擎（Linux & Windows x86_64）

- **三档执行架构（自动选择与无感回退）**：
  1. **JNI x86_64 TCG-JIT v3（默认，`enableNativeAccelerator=true`, `enableNativeJit=true`）**：内置 QEMU TCG 风格的现代优化动态二进制翻译器：
     - **零刷新物理 PC 缓存与 O(1) L1 虚拟跳转缓存**：64 MiB 按需分页可执行代码缓冲 + 131,072 项物理 PC 链式 TB 哈希表（`(pa_pc, va_pc, flags)` 跨 `SATP` 进程切换与 `SFENCE.VMA` 持久复用，彻底消除全量缓存刷新风暴）+ 16,384 项代数标记 L1 虚拟 PC 跳转缓存与 4096 桶代码页过滤器（数据页单 VA `SFENCE.VMA` 零 L1 失效）；同页静态分支直接 `jmp rel32` 链接，跨页分支与 `JALR`/`RET` 通过共享 `l1_lookup` 留在 x86_64 内部执行；4 KiB 物理页单页粒度定向 SMC 失效（`FENCE`/`FENCE.I` 零刷新内联）。
     - **全链路内联 Linux 热路径**：4096 项 Sv39 TLB + 大页追踪单 VA `SFENCE.VMA` + 共享 `tlb_refill` 跳板（Sv39 RAM TLB miss 直接在 x86_64 内部重填零回退）；跨 4 KiB 页边界 `0xFFE` 4 字节指令完整编译；内联 `SRET`、`SFENCE.VMA`、`CSR_TIME`、`sstatus` 全套读写（含精确 `SD`/`FS`/`SUM`/`MXR`/`SIE` 与中断即时触发）、`sie`/`sip`/`sepc`/`scause`/`stval`/`stvec`/`sscratch`/`mscratch` 以及 `res_valid!=0` 存储/AMO 保留位内联失效。
     - **双趟优化编译器与硬件指令加速**：单 TB 最高 96 条指令、5 槽 GPR (`r9/r10/r11/rsi/rdi`) + 3 槽双精度 FP (`xmm3..xmm5`) 动态寄存器分配、自循环预头固定、常量传播与宏融合（`LUI+ADDI`/`AUIPC+ADDI`/`ZF` 复用/`SLLI+ADD -> LEA`）、同页 `JAL` 跟踪内联、运行时 `CPUID` 启用 `BMI2` 与 `AVX/FMA3`、完整 `RV64IMAFDC` 含 SSE2/FMA3 浮点与精确 `fflags`/`mstatus.FS` 同步，以及 Linux SysV AMD64 / Windows Win64 双 ABI 跳板。
  2. **JNI C11 解释器（`enableNativeAccelerator=true`, `enableNativeJit=false`）**：完整 RV64GC + Sv39 纯 C11 解释执行，JIT 遇到特殊舍入模式/特权 CSR/MMIO/异常时也由该层无缝衔接。
  3. **纯 Java RV64GC 解释器（`enableNativeAccelerator=false` 或非 x86_64 平台自动回退）**：`NativeLoader` 在不支持的操作系统/CPU 架构或加载失败时自动静默回退，永不崩溃。三档引擎的 NBT 存档格式（含稀疏分页内存 `ramSparseZlib`）完全互通。
- **游戏内分析器实时诊断（OpenComputers Analyzer）**：对正在运行的 RISC-V 电脑机箱、服务器机架、微控制器、机器人（潜行右键）或无人机（右键）使用原版 OC **分析器（Analyzer）**，会在保留 OC 原有信息的同时额外输出当前执行引擎（`TCG (JIT)` / `C 解释器 (JNI)` / `Java 解释器`，非 JIT 时附带回退原因）、Guest 状态（`Linux` / `Linux / UEFI` / `M-mode BIOS`）、实时 `MIPS` 速率，以及 TCG-JIT 模式下的 **JIT 命中率 / 回退指令数 / 已编译 TB 数 / 缓存刷新次数**，便于直观排查是否存在 TCG 静默回退导致的性能下降。
- **开箱即用的跨平台原生库**：Mod JAR 内已随包附带零第三方运行库依赖的编译产物：
  - Linux x86_64：`/assets/ocriscv/natives/linux-x86_64/libocriscv_native.so`（动态符号版本上限 `GLIBC_2.14`，兼容所有主流与老旧 Linux 发行版）
  - Windows x86_64：`/assets/ocriscv/natives/windows-x86_64/ocriscv_native.dll`（仅导入系统 `KERNEL32.dll` 与 `msvcrt.dll`，无需 VC++ 运行库）
- **配置开关（`config/ocriscv.cfg` -> `general`，Config v3 自动迁移）**：
  - `B:enableNativeAccelerator=true`：启用随包原生 C11 JNI 加速器（设为 `false` 强制使用纯 Java 引擎）。
  - `B:enableNativeJit=true`：在原生 JNI 加速器内部启用 QEMU TCG 风格 x86_64 动态二进制翻译（JIT v3，需开启 `enableNativeAccelerator=true`）。
  - `B:unlimitedExecutionSpeed=false`：解除每 tick 指令数上限，仅受 `maxSliceMillis` 协作让出时间片保护（满速全核发挥 TCG-JIT v3 性能）。
  - `I:maxSliceMillis=40`（范围 `5` ～ `500`）：单次运行切片的最大墙钟毫秒数，配合分块协作让出避免卡顿与 MC 线程阻塞；同时 CLINT 10 MHz 定时器已与指令预算完全解耦，不会随预算提高变慢。
  - `I:linuxInstructionsPerTickSlice=20000000`（范围 `10,000` ～ `1,000,000,000`，旧版 v1/v2 默认 `1,000,000` 自动迁移至 `20,000,000`）：Linux 模式单 tick 指令预算；配合轻量级原生寄存器同步（消除常规 ECALL 不必要的 JIT 缓存清空），真实 Alpine/Debian `riscv64` UEFI 启动大幅提速。
  - `I:instructionsPerTickSlice=100000`（范围 `1,000` ～ `100,000,000`）：M-mode 固件/BIOS 单 tick 指令预算上限提升至 1 亿条。
- **实测三方多负载对比基准（`NativeCpuParityTest`，3 引擎位级精确一致）**：

| 测试负载 | 纯 Java 解释器 | JNI C11 解释器 | JNI x86_64 TCG-JIT v3 | 相对纯 Java 加速 | 相对 JNI 解释器加速 |
|---|---|---|---|---|---|
| **20M 整数 ALU 循环** | `160.99 ms` (`124.2 MIPS`) | `98.50 ms` (`203.1 MIPS`) | **`1.30 ms` (`15,338.8 MIPS`)** | **`123.47x`** | **`75.54x`** |
| **10M Sv39 虚存 `ld`/`sd` 循环** | `125.09 ms` (`79.9 MIPS`) | `65.26 ms` (`153.2 MIPS`) | **`5.64 ms` (`1,774.0 MIPS`)** | **`22.19x`** | **`11.58x`** |
| **10M RV64D 浮点/FMA3 循环** | `3,992.98 ms` (`2.5 MIPS`) | `77.94 ms` (`128.3 MIPS`) | **`4.49 ms` (`2,227.7 MIPS`)** | **`889.52x`** | **`17.36x`** |
| **5M `JALR` 间接调用/返回** | `40.05 ms` (`124.9 MIPS`) | `24.90 ms` (`200.8 MIPS`) | **`2.31 ms` (`2,164.9 MIPS`)** | **`17.34x`** | **`10.78x`** |
| **真实 Alpine Linux 3.25 UEFI 完整启动至 `login:`** | — | — | **`13.00 s` (`300 ~ 780 MIPS`, JIT `99.994%`, 仅 `18` 次缓存刷新)** | — | 较 JIT v2 真实 Linux 提速 **~10x–50x**，刷新降低 **99.99%** |

- **重新编译原生库**：源码位于 `native/`（含 `ocriscv_native.{h,c}` 与 `ocriscv_jit.{h,c}`），可通过以下命令重新编译：

```bash
make -C native
```

## 构建与测试

```bash
./gradlew test build
```

构建产物位于 `build/libs/`。将其放入 GTNH 客户端/服务端的 `mods/` 目录（需要安装 GTNH 版 `OpenComputers`）。

## 光驱（`optical_drive`）与刻录机（`optical_burner`）组件 API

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

### 服务端 ISO 刻录与自定义刻录示例

1. **服务端 ISO 镜像刻录（GUI 或命令行）**：
   - 将 `.iso` 镜像（例如 `alpine-riscv64.iso` 或自定义 ISO 9660 镜像）放入服务端目录 `config/ocriscv/isos/`。
   - 将 **光盘刻录机** 接入 OC 电网，右键打开 GUI，放入容量匹配的空白 `CD-R/RW`（700 MB）、`DVD-R/RW`（4.7 GB）或 `EVD-R/RW`（8.5 GB），选中 ISO 点击 `Burn ISO`；或在 RISC-V Linux 终端执行 `isolist` 与 `burniso <filename>`。
   - 刻录完成后取出光盘放入任意只读 **光驱**，即可挂载并通过纯 Java ISO 9660/Joliet/Rock Ridge 驱动零内存压力直接读取或启动！
2. **RISC-V 自定义内容刻录与克隆**：
   - 将 **光驱** 放入 `Alpine-RV 3.20 Live CD`，**光盘刻录机** 接入电源并放入空白 `CD-R`/`DVD-R`/`EVD-RW`，连入同一 RISC-V 计算机的 OC 网络。
   - 开机后执行 `cdinfo` 查看光驱与刻录机能量/状态，输入 `burn /notes.txt hello risc-v` 刻录单个文件，或输入 `burnclone` 将当前可启动系统克隆到空白光盘；随后 `finalize` 封盘并 `eject` 取出即可带到其他 RISC-V 计算机启动。

## 启动约定（Guest ABI）

- **物理内存布局**：`RAM_BASE = 0x80000000`，大小等于计算机内安装的 OC 内存条总容量（默认最小 `64 KiB`，最大 `1 GiB`，最高可配置 `1.5 GiB`，可在 `config/ocriscv.cfg` 调整）。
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
   - 机箱 EEPROM 槽放入 **`EEPROM (RISC-V Linux)`**（合成：`空 EEPROM + 指南针`）。
2. **准备内核与镜像（任选其一）**：
   - **方式一（标准 UEFI 光盘 ISO + OC 硬盘 — 真实虚拟机引导与安装）**：将官方 `riscv64` Linux `.iso`（如 `alpine-standard-*-riscv64.iso`）放入服务端 `config/ocriscv/isos/`，使用光盘刻录机刻录到 CD/DVD/EVD 后插入光驱，并在机箱插入任意 OC 硬盘（推荐本 Mod 的 `512 MB ~ 4 GB` 硬盘）。内置 RISC-V64 UEFI 固件会自动将光盘挂载为 `/dev/vda`（RO）、OC 硬盘挂载为 `/dev/vdb`（RW，持久化至 `<世界存档>/ocriscv/disks/<uuid>.svhd`），按 El Torito / GPT 找到 FAT ESP 并原生运行 **`/EFI/BOOT/BOOTRISCV64.EFI`**；将系统安装至 `/dev/vdb` 并弹出光盘后，下次开机自动从硬盘 UEFI ESP 启动。
   - **方式二（OC 硬盘显式镜像 / 非 UEFI 镜像回退）**：在硬盘放入持久化虚拟磁盘镜像（`/virtio-disk.img`、`/disk.img`、`/boot/rootfs.img`）或直接放入 `/boot/vmlinuz-*` / `/boot/Image(.gz)`（支持 gzip 与 EFI `zimg` 容器）、可选 `initramfs*`/`initrd*` 与 `/boot/cmdline.txt` 直接引导。
3. **默认内核启动参数**：
   - 存在 initrd 且未提供 `/boot/cmdline.txt` 时默认：`console=ttyS0 earlycon=sbi rdinit=/init`
   - 无 initrd 且未提供 `/boot/cmdline.txt` 时默认：`console=ttyS0 earlycon=sbi root=/dev/vda rw`
   - 可在 `config/ocriscv.cfg` 中调整 `linuxInstructionsPerTickSlice`（默认 `20000000`，最高 `1000000000`）、`unlimitedExecutionSpeed` 与 `maxSliceMillis`（默认 `40` ms）以按需调节 Linux 性能上限与服务器 TPS 占用。

## 游戏内快速上手

1. 手持任意 OpenComputers CPU **潜行右键**，将架构切换为 `RISC-V (RV64GC)`，装入机箱（同时装好内存、显卡、连接屏幕和键盘；如需大内存或大硬盘可直接使用本 Mod 提供的 `16 MB ~ 512 MB` 内存条与 `128 MB ~ 4 GB` 硬盘）。
2. 在机箱 EEPROM 槽放入 **`EEPROM (RISC-V BIOS)`**（用于 RiscOS / Live CD，合成：`空 EEPROM + 红石火把`）或 **`EEPROM (RISC-V Linux)`**（用于真实 `riscv64` Linux / UEFI ISO，合成：`空 EEPROM + 指南针`）。
3. 选择以下任一启动介质：
   - 在机箱软驱槽或外置磁盘驱动器放入 **`RiscOS (RISC-V)`** 软盘；或
   - 在与机箱相连的 **光驱** 中放入 **`Alpine-RV 3.20`** / **`TinyCore-RV 15`** / **`Debian-RV 12`** Live CD。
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
