# OpenComputers RISC-V (`ocriscv`)

面向 **Minecraft 1.7.10（GTNH 非官方版 OpenComputers）** 的纯 Java **64 位 RISC-V（RV64IMAC + Zicsr）** CPU 架构与存储扩展 Mod，参考 [OpenComputers Custom Architectures 教程](https://ocdoc.cil.li/tutorial:modding_architecture) 实现。

## 核心特性

- **纯 Java RV64IMAC + Zicsr 仿真器**：零原生库依赖，编译为 Java 8 字节码，兼容 GTNH 1.7.10（Java 8 及 lwjgl3ify Java 17/21/25）。
  - `RV64I`：完整 64 位整数与 32 位字操作指令（`*W`、`LD`/`SD`/`LWU` 等）
  - `RV64M`：乘除法及精确 128 位高位乘法（`MULH`/`MULHSU`/`MULHU`）与 RISC-V 除零/溢出语义
  - `RV64A`：`LR.W/SC.W`、`LR.D/SC.D` 与全部 32/64 位 `AMO*` 原子操作
  - `RV64C`：完整 16 位压缩指令扩展（含 `C.LD`/`C.SD`/`C.LDSP`/`C.SDSP`/`C.ADDIW`/`C.ADDW`/`C.SUBW`）
  - `Zicsr`：机器态 CSR 指令（`CSRRW/S/C` 及立即数变体）、`mtvec` 异常向量、`MRET`、`WFI`、`EBREAK`、`ECALL`
- **无缝接入原版 OC CPU**：在 `FMLInitializationEvent` 中通过 `li.cil.oc.api.Machine.add(RiscVArchitecture.class)` 注册，游戏中**手持任意原版 OC CPU 潜行右键**即可切换为 `RISC-V (RV64IMAC)` 架构。
- **内置 RISC-V BIOS 与默认 RiscOS 系统软盘**：
  - `EEPROM (RISC-V BIOS)`：内置 < 4 KiB 的原生 RV64IMAC 引导程序，自动绑定显卡与屏幕输出 POST 信息，扫描已挂载磁盘/光盘上的 `/boot/kernel.elf`、`/boot/kernel.bin`、`/init.elf`、`/init.bin` 加载启动；无启动盘时等待插盘或按键重试。支持创造/NEI 获取或使用 **空 EEPROM + 红石火把** 合成。
  - `RiscOS (RISC-V)` 可启动软盘：默认可选的原生 RV64IMAC 交互式微型操作系统（`/boot/kernel.bin`），支持 `help`、`info`（读取真实 `misa/mcycle/minstret` CSR）、`ls`、`cat`、`lsdev`、`beep`、`echo`、`clear`、`reboot`、`shutdown`。支持创造/NEI、软盘循环合成或使用 **空软盘 + 红石火把** 合成。
- **光驱（Optical Disc Drive）与光盘刻录/迁移**：
  - 独立方块 `光驱`（`optical_drive` 组件），支持自动化漏斗/管道存取（`ISidedInventory`）、比较器信号输出（插盘为 15，空盘为 0）、右键插盘、空手或潜行右键弹出。
  - 插盘后自动将光盘挂载为全网络可见（`Visibility.Network`）的 OpenComputers `filesystem` 组件，可直接作为 RISC-V BIOS 的启动介质。
  - 支持三种用户光盘介质：
    - **CD-ROM**：只读压制光盘。
    - **CD-R**（512 KiB）：可刻录光盘，支持通过 `optical_drive.burnFile(path, data)` 写入文件，并可通过 `finalizeDisc()` 封盘永久锁定为只读。
    - **CD-RW**（512 KiB）：可擦写光盘，支持反复 `burnFile` 与 `erase()` 擦除。
  - **便携式 NBT 归档**：CD-R / CD-RW 刻录的文件以 zlib 压缩格式直接存储在光盘物品自身的 NBT（`ocDiscArchive`）中，取出光盘带到另一台计算机、箱子或跨存档迁移时数据完整随行。
- **三款预制可启动 RISC-V Linux Live CD**：
  - **Alpine-RV 3.20 Live CD**（`CD-ROM + 青色染料`）：青白配色终端（`alpine-rv:~# `），精简 Alpine 风格 Live 环境。
  - **TinyCore-RV 15 Rescue CD**（`CD-ROM + 仙人掌绿`）：绿白配色救援光盘（`tc@tinycore-rv:~$ `），适合快速维护与光盘刻录。
  - **Debian-RV 12 Minimal Live CD**（`CD-ROM + 玫瑰红`）：红白配色 Debian 精简终端（`root@debian-rv:~# `）。
  - 全部三款 Live CD 均为真实编译的 RV64IMAC+Zicsr 原生内核（<= 24 KiB，兼容 192 KiB 内存与 T1/T2/T3 显卡），内置命令：`help`、`uname [-a]`、`dmesg`、`free`、`uptime`、`ls`、`cat`、`lsblk`/`lsdev`、`cdinfo`、`burn <path> <text>`、`burnclone`（将当前启动的 Live CD 内核与配置文件一键克隆刻录到另一张可写 CD-R/CD-RW 上以制作可迁移启动盘）、`erase`、`finalize`、`eject`、`neofetch`、`memtest`、`clear`、`echo`、`beep`、`reboot`、`poweroff`。
- **大容量 OpenComputers 硬盘（128 MB ～ 4 GB）**：
  - 提供 **128 MB**（Tier 1）、**256 MB / 512 MB**（Tier 2）、**1 GB / 4 GB**（Tier 3）五档硬盘，直接插入原版 OC 机箱、服务器、机器人、平板与 RAID 的 `Slot.HDD` 槽位。
  - 全链路使用 64 位 `long` 容量计算（`4 GB = 4,294,967,296 B` 无 32 位溢出），支持持久化 UUID 与卷标。
- **大容量 OpenComputers 内存条（16 MB ～ 512 MB）与按需分页稀疏内存**：
  - 提供 **16 MB / 32 MB**（Tier 1）、**64 MB / 128 MB**（Tier 2）、**256 MB / 512 MB**（Tier 3）六档内存条，直接插入原版 OC `Slot.Memory` 槽位。
  - `RamMemory` 采用 **64 KiB 稀疏按需分页（Demand-Paged）** 架构：即使装配 512 MB ～ 1 GB 内存，未触及页面零 JVM 堆占用，且 NBT 持久化仅压缩已分配页面（同时向后兼容旧版 `ramZlib` 存档），默认最大内存上限提升至 **1 GiB**（最高可在配置中调整至 **1.5 GiB**）。
- **双格式 EEPROM 启动 & Lua 脚本防误插提示**：开机自动读取安装的 OC `eeprom` 组件，支持 **ELF64 RISC-V** 与 **Raw Flat Binary**；若误插了默认 Lua BIOS 文本脚本，会直接给出清晰错误提示。
- **ECALL 系统调用 ABI**：完整覆盖组件枚举/方法查询/直接与主线程同步调用（自动处理 `Callback.direct()` 与 `LimitReachedException`）、信号收发（含阻塞休眠唤醒）、`Value` userdata 句柄管理、蜂鸣器、内存/能量/时间查询与关机重启。

## 构建与测试

```bash
./gradlew test build
```

构建产物位于 `build/libs/`。将其放入 GTNH 客户端/服务端的 `mods/` 目录（需要安装 GTNH 版 `OpenComputers`）。

## 光驱组件 API（`optical_drive`）

| 方法 | 类型 | 说明 |
|---|---|---|
| `isEmpty(): boolean` | direct | 是否未插入光盘 |
| `getMediaType(): string\|nil` | direct | 返回 `"cdrom"`、`"cdr"`、`"cdrw"` 或 `nil` |
| `getLabel(): string\|nil` | direct | 返回当前光盘卷标 |
| `setLabel(label: string): string` | sync | 设置可写光盘的卷标 |
| `isReadOnly(): boolean` | direct | 当前光盘是否只读（含已封盘 CD-R） |
| `isFinalized(): boolean` | direct | 当前光盘是否已封盘 |
| `getCapacity(): number` | direct | 返回总容量（字节） |
| `getUsed(): number` | direct | 返回已用空间（字节） |
| `getFilesystemAddress(): string\|nil` | direct | 返回挂载的 `filesystem` 组件地址 |
| `burnFile(path: string, data: string): boolean[, string]` | sync | 向可写 CD-R / CD-RW 刻录文件（自动创建父目录并写入物品 NBT） |
| `erase(): boolean[, string]` | sync | 擦除 CD-RW 上的全部文件 |
| `finalizeDisc(): boolean[, string]` | sync | 封盘 CD-R，将其永久锁定为只读 |
| `eject(): boolean` | sync | 从光驱正面弹出当前光盘 |

### 刻录与迁移示例

1. 将 **光驱 A** 放入 `Alpine-RV 3.20 Live CD`，**光驱 B** 放入空白 `CD-R` 或 `CD-RW`，与 RISC-V 计算机连入同一 OC 网络。
2. 开机自动从 Live CD 启动后，输入 `cdinfo` 查看光驱状态。
3. 输入 `burn /notes.txt hello risc-v` 刻录单个文件，或输入 `burnclone` 将当前可启动系统内核与配置直接克隆到空白光盘。
4. 若为 CD-R 且希望防止后续误修改，可执行 `finalize` 封盘；随后执行 `eject` 或右键取出光盘，插入另一台 RISC-V 计算机即可直接读取或引导启动！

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

## 游戏内快速上手

1. 手持任意 OpenComputers CPU **潜行右键**，将架构切换为 `RISC-V (RV64IMAC)`，装入机箱（同时装好内存、显卡、连接屏幕和键盘；如需大内存或大硬盘可直接使用本 Mod 提供的 `16 MB ~ 512 MB` 内存条与 `128 MB ~ 4 GB` 硬盘）。
2. 在机箱 EEPROM 槽放入 **`EEPROM (RISC-V BIOS)`**（创造模式/NEI 直接获取，或用 `空 EEPROM + 红石火把` 无序合成）。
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

在游戏中的 Lua 电脑上可使用 OpenOS 将 `hello_gpu.bin`（或 `hello_gpu.elf`）写入 EEPROM（`eeprom.set(data)`），然后将该 EEPROM 与切换为 `RISC-V (RV64IMAC)` 的 CPU 装入机箱开机即可运行。
