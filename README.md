# OpenComputers RISC-V (`ocriscv`)

面向 **Minecraft 1.7.10（GTNH 非官方版 OpenComputers）** 的纯 Java **64 位 RISC-V（RV64IMAC + Zicsr）** CPU 架构扩展 Mod，参考 [OpenComputers Custom Architectures 教程](https://ocdoc.cil.li/tutorial:modding_architecture) 实现。

## 核心特性

- **纯 Java RV64IMAC + Zicsr 仿真器**：零原生库依赖，编译为 Java 8 字节码，兼容 GTNH 1.7.10（Java 8 及 lwjgl3ify Java 17/21/25）。
  - `RV64I`：完整 64 位整数与 32 位字操作指令（`*W`、`LD`/`SD`/`LWU` 等）
  - `RV64M`：乘除法及精确 128 位高位乘法（`MULH`/`MULHSU`/`MULHU`）与 RISC-V 除零/溢出语义
  - `RV64A`：`LR.W/SC.W`、`LR.D/SC.D` 与全部 32/64 位 `AMO*` 原子操作
  - `RV64C`：完整 16 位压缩指令扩展（含 `C.LD`/`C.SD`/`C.LDSP`/`C.SDSP`/`C.ADDIW`/`C.ADDW`/`C.SUBW`）
  - `Zicsr`：机器态 CSR 指令（`CSRRW/S/C` 及立即数变体）、`mtvec` 异常向量、`MRET`、`WFI`、`EBREAK`、`ECALL`
- **无缝接入原版 OC CPU**：在 `FMLInitializationEvent` 中通过 `li.cil.oc.api.Machine.add(RiscVArchitecture.class)` 注册，游戏中**手持任意原版 OC CPU 潜行右键**即可切换为 `RISC-V (RV64IMAC)` 架构。
- **双格式 EEPROM 启动**：开机自动读取安装的 OC `eeprom` 组件，同时支持标准 **ELF64 RISC-V 可执行文件** 与 **原始 Flat Binary**（加载基址 `0x80000000`）。
- **ECALL 系统调用 ABI**：完整覆盖组件枚举/方法查询/直接与主线程同步调用（自动处理 `Callback.direct()` 与 `LimitReachedException`）、信号收发（含阻塞休眠唤醒）、`Value` userdata 句柄管理、蜂鸣器、内存/能量/时间查询与关机重启。
- **完整 NBT 持久化**：支持区块卸载与世界保存时通过 zlib 压缩持久化 RAM、通用寄存器、PC、CSR 与信号等待状态。

## 构建与测试

```bash
./gradlew test build
```

构建产物位于 `build/libs/`。将其放入 GTNH 客户端/服务端的 `mods/` 目录（需要安装 GTNH 版 `OpenComputers`）。

## 启动约定（Guest ABI）

- **物理内存布局**：`RAM_BASE = 0x80000000`，大小等于计算机内安装的 OC 内存条总容量（默认最小 `64 KiB`，最大 `16 MiB`，可在 `config/ocriscv.cfg` 调整）。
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

## 编写并烧录 RISC-V EEPROM 示例

参见 `examples/` 目录（包含 `oc_abi.h`、`hello_gpu.c`、`link.ld`、`Makefile`）：

```bash
cd examples
make
```

在游戏中的 Lua 电脑上可使用 OpenOS 将 `hello_gpu.bin`（或 `hello_gpu.elf`）写入 EEPROM（`eeprom.set(data)`），然后将该 EEPROM 与切换为 `RISC-V (RV64IMAC)` 的 CPU 装入机箱开机即可运行。
