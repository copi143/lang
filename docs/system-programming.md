# 系统级编程：目标环境与编译断言

**当前状态：开发阶段。** `arch` 目标声明（§2，amd64/arm64/ia32/thumbv7m 子集）、
`ffi val` 导出常量与 `@section` 段放置（§7.1）、
`@symbol`/带体 ffi 保留（§7.2）、`syscall` 裸系统调用（§7.3，x86_64）、
`&f` 函数地址与链接期常量（§7.4）、`Volatile[T]` 标量与定长标量内存访问（§7.5）、`Atomic[T]` 默认 SeqCst 操作（§7.6）已实现；其余为设计定稿，未实施。
本文定义 lumos 支持固件、内核、驱动等系统级编程的目标声明（`arch`/`env`）、
编译结果断言（`[assert]`）、环境原语契约、分配器推导与内建/标准库边界。
清单文件的总体规范见 [项目清单规范](manifest.md)；`@mem` 分级与 NoHeap 验证
见 [内存契约](mem.md)；依赖别名与全局根见 [名字体系](name-system.md)。

## 1. 设计原则

| 原则 | 说明 |
|---|---|
| 断言而非开关 | `[assert]` 段的声明永远是「编译结果未使用某能力」的验收；编译器按推导结果编译，断言在链接前核对，违反即报错 |
| std 是普通库 | 标准库经 `[deps]` 声明依赖，无隐式链接、无特权机制；声明依赖而非声明不依赖 |
| 内建最小化 | 编译器必须亲自生成代码、或 lumos 语言表达能力之外的设施留在内建；其余设施出库 |
| 推导优于声明 | 分配器依赖等属性由编译器从入口点推导；清单声明承担断言与归因，不承担开启或裁剪 |
| 环境即符号清单 | 目标环境的差异收敛为一组 `lm_*` 原语符号的提供方；库代码经既有 `ffi` 机制引用这些符号 |

## 2. 目标声明：arch 与 env

**当前状态：部分实现。** `arch` 与 `env` 两键均已落地：清单键与 CLI
`--arch`/`--env` 声明目标，缺省取宿主；CLI 另有 `--mode fast|full`
（缺省 full）选择代码生成档——fast 把降下/求值/发射收缩为外部可达
闭包（入口/ffi 导出面/`@section` 保留段/取地址面沿依赖边闭出来），死
代码不进产物，体检查与诊断两模式同面（[编译管线](pipeline.md) §4/§6.4）。
组合登记表见下（arch 键收 `amd64`、`arm64`（64 位小端）与 `ia32`、
`thumbv7m`（32 位小端，指针 4 字节）四项），未登记的组合在清单解析/CLI
解析期点名，设计定稿而链接通道未实施的组合（musl/ucrt/kernel 系）单独
点名「未实施」。
托管堆引用槽的宽度随目标（MIXED 槽与 Obj 头恒 8 字节，见 rt.c）；闭包 env 槽
在所有目标上统一 8 字节（访问对齐不超过 `min(8, 指针宽度)`，见 [Low-level AST](low-level-ast.md)「闭包转换方案」）；IR→C 边界的长度参数在 C 侧钉 64 位（`lm_usize_t`），IR
签名保持目标无关。架构无关的 IR 发射（ffi、`@section`、`&f`、中断表）
随目标走；架构相关内建按目标点名拒绝（`syscall` 见 §7.3）。跨架构
二进制经交叉工具链链接（`clang --target` + 目标 sysroot，rt.o 与内置
运行时按目标交叉编译、缓存按 arch×env 分槽），运行经 qemu 用户态
模拟（测试基建 `crossRun`，模拟器缺席即跳过）。入口点与链接通道随
env 三分（见下）。libc 数据全局（`stdout`）以 `extern_weak` 声明强制
GOT 间接访问——ELF 上强 external 声明被静态推断为 dso_local（复制
重定位 ABI 假设），aarch64 PIE 没有复制重定位兜底。

清单顶层两个键声明目标，合起来决定 LLVM target triple：

```toml
arch = "amd64"          # 硬件架构
env  = "linux+glibc"    # 软件环境:<os>+<runtime>
env  = "none"           # 无 OS(裸机):无 OS 即无 runtime,不带 + 段
```

- `arch` 决定指针宽度、字节序、`@repr` 布局规则、`usize` 宽度与原子操作宽度。
  取值集合：`amd64`、`arm64`、`ia32`、`thumbv7m`、`riscv64`、`riscv32`。
- `env` 两种形态：单值 `none`（裸机；没有 OS 就没有 runtime），或
  `<os>+<runtime>`。`os` 取值 `linux`、`windows`、`unknown`；`runtime`
  取值 `glibc`、`musl`、`ucrt`、`syscall`、`kernel`。
- `os = "unknown"` 表示编译器不特定识别目标 OS（自研内核、小众 OS
  等）：`unknown+syscall` 是合理环境——程序自供 `_start`、按目标平台
  的 syscall ABI 裸调，链接无 libc；`unknown` 与 libc 系 runtime 的
  组合无意义（libc 端口依赖具体 OS），不予登记。
- 编译器在清单解析阶段拒绝未登记的组合，诊断点名该组合与已登记组合表。
- 缺省：`arch` 与 `env` 缺省取宿主机，产物与今天的默认行为一致。

组合登记表（arch 键收 `amd64`/`arm64`/`ia32`/`thumbv7m` 四项；已实施
组合声明即生效，设计定稿而通道未实施的组合声明即点名「未实施」）：

| arch | env | target triple | `lm_*` 提供方 |
|---|---|---|---|
| amd64 | linux+glibc | x86_64-unknown-linux-gnu | libc |
| arm64 | linux+glibc | aarch64-unknown-linux-gnu | libc |
| ia32 | linux+glibc | i686-linux-gnu | libc |
| amd64 | linux+musl | x86_64-unknown-linux-musl | musl |
| amd64 | linux+syscall | x86_64-unknown-linux-gnu，`-static -nostdlib` | rt 自备（裸 syscall） |
| amd64 | linux+kernel | x86_64-unknown-none | 用户提供（kmalloc 等） |
| arm64 | linux+kernel | aarch64-unknown-none | 用户提供 |
| amd64 | unknown+syscall | x86_64-unknown-none，静态 | rt 自备（裸 syscall；libc 头走 shim） |
| amd64 | windows+ucrt | x86_64-pc-windows-msvc | ucrt |
| thumbv7m | none | thumbv7m-none-eabi（Cortex-M3，软浮点） | rt 自备（USART1 + 静态池） |

入口点与链接通道随 env 三分：

- **`none`（裸机）**：入口 = 内置向量表/启动代码（资源
  `baremetal/arm/thumbv7m_vectors.S`），启动代码清 `.bss`、拷 `.data`
  后调 `main`，返回后 WFI 停机；链接 `-nostdlib` + 布局链接脚本。
- **libc 系（glibc/musl/ucrt）**：入口 = crt → C `main`，常规链接；
  与其余通道一样按函数/数据分段并启用 `-Wl,--gc-sections`，只保留程序
  实际引用的 rt 与内置 `.lm` 运行时函数。
- **`syscall`**：入口 = rt 的 `lm_start.c`（naked `_start`：`call main`
  → `exit_group`，返回值即退出码）；链接 `-static -nostdlib
  -Wl,--gc-sections`，rt 与生成代码全程零 libc 依赖（未引用的 rt /
  内置 `.lm` 函数由逐函数分段裁掉）。

### 2.1 条件编译：`%%manifest` 路径与 `@when`

**当前状态：已实现。** 登记事实（arch/env）作为编译期已知量向源码开放：

- **`%%manifest.*` 路径**：清单根路径，值位直译为编译期字符串（与
  `%%logic.*` 同机制）。仅两个字段——`%%manifest.arch`（登记键，如
  `"amd64"`）与 `%%manifest.env`（声明形态，如 `"linux+syscall"`、
  `"none"`）。**不做自动导入**：裸名（如裸写 `arch`）点名拒绝，必须写
  完整路径；根之外的字段（更深路径、未提供字段）点名拒绝。def 域直接
  消费——`def word_bits() -> i32 { return if %%manifest.arch == "ia32" { 32 } else { 64 } }`。
- **`@when(条件)`**：声明级条件编译，单声明与声明组（`@when(条件) { … }`，
  与 `@section` 组形态同构，块头条件并入块内每个声明）两种形态。条件是
  清单根路径与字符串字面量的等值比较（`==`/`!=`），`&&`/`||` 组合，
  可括号分组——判据封闭于登记事实，条件之外的表达式形态不合法。
  **剪枝在 Check 入口**：目标在编译期固定，未选中的分支整体剪除，不参与
  后续任何检查——分支内「目标不存在的形态」不产生诊断（无 FPU 目标的
  f64 路径、无 libc 环境的 libc 专属代码等照常书写）。多个 `@when`
  （块头 + 声明级叠加）取与。v1 块内收 fun/act/ffi/顶层 val（与能力域
  块同面），struct 等类型声明级门控随后。

**注解实参的统一文法（与调用实参同形）**：括号内是值实参（表达式，
按序）在前、命名实参（`name = 表达式`）在后——与调用点实参列表同一
产生式。注解实参在 Check 折常量（字面量、`%%` 路径、拼接、比较、逻辑
运算）并**就地字面化**，各注解按种类核对（`@section`/`@symbol` 要
字符串、`@mem` 要字符串、`@when` 要布尔）；`@env([val|var] t: T)` 的绑定是形参
声明不是值，保留独立形态。命名实参的值经预导入常量解析（`sealed =
true` 的 `true` = `%%logic.true`）。

**注解实参的 def 直呼**（[编译管线](pipeline.md) §6 纵切片 2 已落地）：
被调须是用户 def 函数，实参按序在常量域求值并按形参名绑定；被调体由
调度器**按需拉过体检查后受限解释**——注解求值点早于全量体检查，这是
第一处跨阶段拉取。求值域：多语句体（return 出口、val 绑定、if/else、
while/for 双界半开区间、break/continue、10 万轮上限）、if 表达式、
顶层常量引用（值随引用递归求值，缓存防重）、全比较与整数算术/位运算
（除零点名）；var/mut 绑定与赋值、match、带标签循环、浮点暂未及
（点名；与 CoreEval 解释域对齐——两条通道语义一致是约束，收敛为单一
求值端点是终局）。def 值互指（`def a() = b()` 且 `def b() = a()`）是
编译期循环，点名拒绝；运行时互递归不受影响。

```lumos
// 版本段名:多语句 + if 表达式 + 顶层常量引用,全部在 Check 折常量
val Version = "1.4"
def segment(patch: i32) -> string {
    val base = ".v" + Version
    if patch > 0 { return base + ".p" }
    return base
}
@section(segment(2), sealed = true) ffi val Magic: u32 = h'12345678
```

```lumos
// 动态段名:拼接与 def 调用在 Check 折常量(被调体按需求值)
def release() -> string = "1.4.2"
@section(".boot." + release(), sealed = true) ffi val Magic: u32 = h'12345678

// 级别是字符串实参(迁移自裸名 @mem(local))
@mem("local") fun read_input() -> [u8] { ... }
```

**调用点命名实参**：`add(b = 20, a = 22)`——位置实参在前、命名实参在
后；名字 = 被调函数形参名，绑定后实参表按形参序重写为纯位置形态
（下降层与 arity 检查零改动）。赋值是语句不是表达式，实参位 NAME 后
跟 `=` 无歧义地判为命名实参。命名实参后不得跟位置实参；未知/重复
形参点名。

```lumos
// 同名双变体:按目标剪枝取一,另一变体完全不存在
@when(%%manifest.arch == "thumbv7m")
act uart_isr() { ... }

@when(%%manifest.arch != "thumbv7m")
act uart_isr() { ... }

// 组:裸机与 syscall 通道共用的 freestanding 面
@when(%%manifest.env == "none" || %%manifest.env == "linux+syscall") {
    fun ring_put(b: u8) { ... }
    val ring_cap: u64 = 256
}
```

## 3. 环境原语契约

### 3.1 原语清单

**当前状态：builtin 依赖面已收敛（步 3/4 完成）。** 运行时（rt.c 与内建
.lm）按 `env = "linux+syscall"` 的依赖面实现：分配经 `lm_alloc`/`lm_free`
（TLSF），输出/终止经 `lm_write`/`lm_panic`（裸 write + exit_group(134)），
内存调用 memcpy/memmove/memset/memcmp/strlen 由 `lm_string.c` 自备标准名符号，
整数、字符与 f64 打印走 `rt_print_*.lm`（**纯 Lumos 实现**，逐字符 `lm_putc`：
`rt_print_int.lm` 十进制、`rt_print_char.lm` UTF-8 编码、`rt_print_f64.lm` %g
六位有效数字；无 malloc/无格式化缓冲——裸机通道全可用；f64 归一带累计舍入，
末位可能差 1，精确舍入为后续目标）；syscall 经裸指令包装（x86_64/aarch64；rt 侧
`lm_platform.h` 另备 i386 的 `int $0x80` 五寄存器形态，mmap 走
`old_mmap`(90) 单指针形态——i386 的第 6 参寄存器被 PIC 基址与帧指针
占用）。裸机（`thumbv7m`）的输出/终止原语由编译器内置提供：
`lm_write`/`lm_putc` 直写 USART1（PA9，115200 8N1，`lm_io_stm32.c`，
qemu `stm32vldiscovery` 与真板串口字节一致），`lm_panic` 打印后 WFI
停机；分配器经 `LM_ALLOC_STATIC_POOL` 把链接脚本划定的静态池喂给
同一个 TLSF（默认 2 KiB，`LM_ALLOC_STATIC_POOL_BYTES` 编译期指定）。
rt 运行时对象的
未定义符号仅剩 TU 间互引（lm_*/tlsf_*）。**步 5 已落地
（amd64 的 syscall 通道）**：`linux+syscall`/`unknown+syscall` 的产物
经 `-static -nostdlib -Wl,--gc-sections` 链接，入口为 rt 的
`lm_start.c`（naked `_start`：`call main` → `exit_group`），全程零
libc；libc 系通道按设计经 crt 进入（其依赖面就是 libc）。清单 `env`
键已落地：装载/CLI 解析期登记表校验，arch×env 组合决定 triple 与
入口/链接通道（§2）。分层约定：**builtin 依赖面**（rt.c/builtin 调
什么）与 **产物链接面**（链接器链什么）均已按通道收敛到本节原语清单。

编译器与运行时需要的全部外部设施收敛为一份符号清单；每个 `env` 定义每个
符号的提供方（系统库、用户提供、编译器内建通用实现三者之一）：

| 原语 | 语义 | libc 系 env | syscall / kernel / none |
|---|---|---|---|
| `lm_alloc` / `lm_free` | 堆分配与释放 | malloc/free | 用户提供或编译器内建通用实现 |
| `lm_panic` | `fail` 兜底与运行时内部错误，noreturn | 已由运行时自备：stderr 写 `rt: <msg>` + exit_group(134)（128+SIGABRT 同数值，无 core dump） | thumbv7m 已由运行时自备：打印后 WFI 停机；其余用户提供 |
| `lm_write` | 标准输出终点 | 已由运行时自备：裸 write 全量循环（短写/EINTR 重试） | thumbv7m 已由运行时自备：USART1 直写；其余用户提供 |
| `lm_dbgmsg` | 调试输出通道 | stderr | 用户提供（串口、日志缓冲） |
| memcpy / memset / memmove / memcmp / strlen | 编译器自身生成的内存调用（LLVM 合成按标准名引用） | 已由 `lm_string.c` 自备标准名符号（朴素字节循环，`no_builtin` + `-fno-builtin` 防自递归） | 编译器内建通用实现或用户提供 |

**`lm_alloc` 的编译器内建通用实现选型定稿：TLSF**（BSD-3 许可证，
池式两级隔离匹配，分配/释放 O(1) 有界）。分配器管理调用方喂入的
内存池，池来源按 env 分派：`linux+syscall` 用裸 `mmap` 拉页做池
增长，`kernel`/`none` 喂 kmalloc 区或链接脚本划定的静态区，分配器
代码在三个 env 下零改动。选型理由与落选方案见 §8。**当前状态：
已实现。** vendor sysprog21/tlsf-bsd（`resources/runtime/tlsf.c`，
登记见 `VENDORED.md`）；`linux+syscall` 的池实现是多区结构（独立
TLSF 实例，1 MiB 起 ×4 几何增长，裸 `mmap`/`munmap` 经
`lm_platform.h` 的 x86_64/aarch64 包装）——地址空间零预留，
`ulimit -v` 受限环境兼容；`lm_free` 按区间归属路由。生成代码的
闭包 env 分配（`lm_calloc`）与 rt.c 的释放同属本分配面，跨分配器
指针对是 UB。按请求量定大小的区（进程的第一次分配，或请求超过上一区
的 4 倍时）按 TLSF 取整后的块大小留余量：取整粒度最坏比请求多出约
1/32，只留固定余量时装不下为之建区的那次请求。覆盖测试：
`test/backend/RtArenaTest.kt`。

### 3.2 引用机制

- 库代码经既有 `ffi` 声明引用原语符号，无新增机制：

```lumos
@normal ffi act lm_write(ptr: *[u8, 1], len: u64)
```

- 「用户提供」的符号由用户在任意编译单元以带体 ffi 函数定义（导出定义
  设定为保留，见 §7.2）；链接前审计核对符号清单完备性，缺失时点名缺失
  符号与该 env 的提供方约定。
- 入口约定（已实现的通道见 §2）：libc 系 env 由 crt0 进入 `main`；`syscall` 的入口
  由 rt 的 `lm_start.c` 提供（naked `_start`：`call main` → `exit_group`）；裸机
  `none` 由内置向量表/启动代码进入 `main`；`kernel` 环境的入口由用户以
  `@symbol("_start")` 的带体 ffi 等形式定义（该通道未实施）。

## 4. 分配器推导

分配器依赖是推导结果；推导规则：

```text
needs_alloc(program) = ∃ entry ∈ entries：
    entry 的调用闭包包含不满足 @mem("local") 的函数
entries = { main } ∪ { 带体 ffi 导出符号 } ∪ { env 约定的入口 }
```

- 闭包内全部函数满足 `@mem("local")` 或更严级别时，该入口贡献零分配需求。
- `needs_alloc = false` 时，RC 运行时与 `lm_alloc` 均不进入链接；`@mem`
  检查已保证该闭包内构造不出托管对象。
- `needs_alloc = true` 时，`lm_alloc` 按 §3 的 env 提供方解析。
- 函数值与间接调用按其可达目标集合的并集取最宽级别，保守纳入推导。
- 编译器在审计阶段输出每个入口点的推导结论（`main: no-alloc`），
  供诊断与归因使用。

## 5. [assert] 断言段

### 5.1 语法

```toml
arch = "arm64"
env  = "linux+kernel"

[assert]
alloc  = "none"     # 断言编译结果未使用分配函数
dbgmsg = "none"     # 断言编译结果未使用调试输出函数
```

- 键与内建原语组一一对应；值为 `"default"`（不断言）或 `"none"`
  （断言零使用）。值域只含断言含义。
- 每个键缺省为 `"default"`；省略整个 `[assert]` 段等价于全部缺省。
- 值永远承担验收职责；能力的可用性由 env 与内建名录决定，断言段
  在编译过程中对行为的影响为零。

### 5.2 审计语义

- 审计 pass 位于 Core→Low 之后、链接之前；RC 引用与分配调用在下降
  完成后完全确定。
- 对每个值为 `"none"` 的键，审计检查产物对对应原语符号组（含编译器
  生成路径，如 RC 运行时对 `lm_alloc` 的引用）的引用为零。
- 违反断言产生 error，诊断给出从入口点到引用点的调用路径归因：

```text
error: 断言 alloc = "none" 失败
  --> lumos.toml: [assert] alloc
  = 入口 main 经 parse_args -> split 引入 lm_alloc 引用（src/args.lm:17）
```

- 断言成立时审计静默通过；`dbgmsg = "none"` 的归因路径同样点名到
  调用 `lm_dbgmsg` 的源码位置（例如 std 日志模块的调用方）。

### 5.3 后续扩展条目

以下断言键遵循同一模式（一组符号 + 一个键 + 审计 pass 一条检查），
当前版本明确排除、尚未排期：

- `float = "none"`：内核态浮点禁令，审计产物中的浮点指令与软浮点运行时引用
- `atomic = "none"`：单核目标的原子原语零使用断言
- `thread = "none"`、`net = "none"`：对应 std 能力面的原语引用断言

## 6. 内建与标准库的边界

### 6.1 划分规则

留在内建的设施满足两个条件之一：编译器必须亲自生成其代码；lumos 语言
表达能力覆盖不了它。已入内建名录的设施保留在内建（`print`、text/num/array 等函数
只有内建这一份实现），std 只承载内建之外的标准设施。

| 留在内建 | std 或普通库 |
|---|---|
| RC 运行时（编译器生成其调用） | `format`（经 `ffi` 调 `lm_write`） |
| `print`、text/num/array 等已入内建名录的函数 | 字符串格式化、IO 包装 |
| `*T`、volatile 读写、`@mem`/`@rawmem` 检查 | 集合、算法 |
| `Result`/`or`/`fail`/`check` 机制 | 日志（经 `ffi` 调 `lm_dbgmsg`） |
| 算术、比较、内存原语调用 | 文件、线程、网络（libc 系 env 专属） |
| `ffi` 机制本身 | — |

### 6.2 std 的分发与声明

- std 是普通依赖，经 `[deps]` 声明（语法见 [项目清单规范](manifest.md) §4）：

```toml
[deps]
std = "default"          # 随编译器分发的版本
# std = "0.4"            # 指定版本（随 registry 落地）
# std = { path = "../std" }  # 本地目录
```

- `"default"` 解析到随编译器分发的 `resources/std` 包（打包进编译器资源），版本与编译器锁定；
  当前模块：`std.sys`（Linux x86_64 syscall 封装，按 `%%manifest.arch` 门控）、
  `std.io`（fd 字符串读写）、`std.fs`（文件与目录）、`std.time`（时钟与睡眠）、
  `std.text`（文本处理）、`std.math`（整数数学）、`std.collections`（动态整数列表与数组算法）、
  `std.path`（纯路径操作）、`std.fmt`（标量格式化）、`std.random`（确定性伪随机数）。
  `std.io`/`std.fs`/`std.time` 依赖 `std.sys`，同样按 `%%manifest.arch == "amd64"` 门控；
  其余模块为纯 Lumos 代码。
- 程序不声明 std 即零 std；无 std 的程序照常使用内建与 `@mem` 分级。
- 当前 `std.sys` 封装 `syscall` 内建：提供 `raw`、`isError`/`errnoOf`/`errorCode`、
  `SysError.errno(code)`，以及 `read`/`write`/`open`/`openat`/`close`、
  `mmap`/`munmap`、`getpid`/`getuid` 等进程与身份查询、`nanosleep`/`clock_gettime`/
  `getrandom`、`socket`/`bind`/`listen`/`accept`/`connect`、`rmdir`/`rename`/`lseek`/
  `ftruncate` 等常用调用；
  失败统一翻译为 `SysError`，成功返回原始结果值。封装按 `%%manifest.arch == "amd64"`
  门控（与 `syscall` 内建当前支持范围一致）。
- 依赖引用审计：声明的依赖在装载闭包中零符号引用时，审计报 warning
  并点名清单位置；解析到未声明依赖的全局根前缀时，诊断提示在
  `[deps]` 中补充对应条目。

### 6.3 std 的库内分层

std 按原语依赖分三层组织；分层是库代码的约定，编译器无感知（当前包为扁平模块，
已包含上述模块；三层是后续目录整理约定）：

```text
std/
├── core/    # 仅依赖 lm_alloc：string 操作、集合、算法、format
├── io/      # 依赖 lm_write：print 等
└── os/      # 文件、线程、网络；ffi 到 OS 服务
```

内核态程序引用 `std.os` 时，链接前审计点名 `lm_open` 等符号不在该 env
契约中；环境适合性由符号清单推导得出，std 源码不含条件编译设施。

## 7. 底层设施

本节登记与目标平台直接互动的设施。适用范围逐行标注：**全 env**
的设施在所有环境可用——用户态程序与库同样有合理需求（链接器
集合、段内数据面、符号别名、回调注册等），语法本身难以误用，
滥用代价由程序员承担；**kernel·none** 的设施语义由特权态定义
（物理地址、CPU 中断门），仅在 `runtime` 为 `kernel` 的 env 与
`none` 下进入内建名录，其他 env 下使用产生点名诊断。

| 设施 | 一句话语义 | 适用范围 | 状态 |
|---|---|---|---|
| `@repr(C)` / `@repr(packed)` / `@align` | 确定的字段布局 | 全 env | 未实施 |
| `@addr` 全局映射 | 编译期固定地址的 MMIO 视图 | kernel·none | 未实施 |
| volatile 读写 | `Volatile[T]` 非拥有视图；Low→LLVM 生成 `load/store volatile` | 全 env | 已实现（标量与定长标量内存，§7.5） |
| 内联 asm | LLVM inline asm 透传 | 全 env | 未实施 |
| `@naked` | 无 prologue/epilogue 的函数体 | kernel·none | 未实施 |
| `@interrupt` | interrupt 调用约定 | kernel·none | 未实施 |
| `@section` | 段放置（纯放置修饰，ffi val/函数用） | 全 env | 部分实现（§7.1） |
| `arch` | 目标架构声明（清单键 / `--arch`） | 全 env | 已实现，amd64/arm64/ia32/thumbv7m（§2） |
| `@symbol` | ffi 外部符号名覆盖；带体 ffi 保留 | 全 env | 已实现（§7.2） |
| `@readable`/`@writable`/`@notAlias` | ffi 指针形参的权限契约：只读、可写、不与其他实参别名 | 全 env | 已实现（§7.7） |
| `syscall` | 裸系统调用（`@syscall` 能力授予） | 全 env，arch 门另计 | 已实现，x86_64（§7.3） |
| `&f` | 函数地址、链接期常量（中断表） | 全 env | 已实现（§7.4） |
| 原子操作 | `Atomic[T]` 默认 SeqCst 的 load/store/fetch_add | 全 env，按目标原子宽度 | 部分实现（§7.6） |
| 显式 ordering 与 fence | LLVM atomic ordering 参数和 fence 指令 | 全 env | 未实施 |

### 7.1 `ffi val` 导出常量与 `@section` 段放置

**当前状态：部分实现。** 顶层 `ffi val` 常量已实现（导出 + 保留 +
可选段放置）；`@section` 修饰函数未实施；导入常量（外部定义、
lumos 引用）未实施。

```lumos
ffi val BootMagic: u32 = h'12345678

@section(".fwcfg", sealed = true) {
    ffi val UartBaud: u32 = 115200
    ffi val IrqTable: [u32, 4] = #[h'10, h'14, h'18, h'1c]
}
```

语义：

- **`ffi val` 承担导出与保留**：常量实体化为外部符号（`constant`
  只读，external linkage），登记进 `llvm.used`；消费方在模块外，
  模块内可达性不代表活性。符号名取声明名，`@symbol("c_name")`
  覆盖；生效外部名与 ffi 函数同表查重，libc 保留符号同纪律拦截。
- **`@section` 只改段**：放置修饰，不含保留；只修饰 ffi val
  （普通 `@section val` 的全局无人引用、放置无意义，Check 点名
  拒绝）。段名匹配 `[A-Za-z0-9._-]+`；命名参数现有 `sealed`
  （取 `true`/`false` 裸名）。
- 引用点仍是编译期内联，与无注解常量同语义；全局是产物的数据面，
  供链接脚本、加载器与调试器消费。
- 支持的类型：整型（任意宽度）、浮点、`bool`、`char`、`string`
  （string 落静态 Obj 全局）与定长数组（标量元素，可嵌套；整体落
  `[N x T]` 常量初始化式）。动态数组（`[T]`）、string 元素数组与
  struct 的常量初始化通道未实施，Check 点名拒绝。
- 初始化式是 CoreEval 求值结果的字面量；求值失败（除零等）照常中止。

sealed 语义：

- 注解的**站点**按来源确定：声明级注解自成一站；块头注解以块为站
  （`Modifier.origin` 记块 span，同块声明共享）。
- `sealed = true` 的站点封闭该段：其他站点的任何贡献（含再次 sealed）
  在贡献点报错并指明封闭点位置。
- 块是 sealed 的一次贡献：上例 `.fwcfg` 由块整体封闭，块内
  `UartBaud`/`ConsoleTx` 不互斥；块外再向 `.fwcfg` 添加常量即报错。
- 未 sealed 的段是开放的：多个站点可自由向同一段添加内容。
- 封闭性检查是全程序一遍（跨 `use` 闭包），位于 checkDecls 之后。

注解的块形式通则：

- 块语法（`@x { ... }`）对所有注解开放，AstBuilder 不按注解名拦截；
  块注解置 `origin`（块 span）后并入块内每个声明。
- 块适配性由各注解的校验按 `origin` 裁决：能力域（`@normal`/`@rawmem`）
  与 `@mem` 支持块（语义即批量并入）；`@section` 支持块（见 sealed）；
  其余注解来自块头时报「注解 @x 不支持块形式」。
- 块内声明必须能携带注解：fun/act/ffi 与顶层 val 之外的结构
  （struct/enum/契约等）在 AstBuilder 降级为 UnsupportedDecl。

实现通路：`constDecl`（`FFI? VAL`，`LumosParser.g4`）→ `DefConstDecl.isFfi`
与 `modifiers` → `CoreProgram.exportedConsts`（Desugar 登记、CoreEval 回填
字面量）→ `LowGlobal.exported`/`section`（CoreToLow 实体化）→
`LlvmModule.setSection` / `addUsed`（LowToLlvm）。
覆盖测试：`test/backend/SectionTest.kt`、`examples/no-manifest/memory-ffi/section.lm`。

### 7.2 `@symbol`：外部符号名与带体 ffi 保留

**当前状态：已实现。**

```lumos
@normal @symbol("_start") ffi fun entry() -> i32 { return 0 }
```

语义：

- ffi 函数的外部符号名默认取声明名（直译，无 `fn_` 前缀）；
  `@symbol("c_name")` 覆盖该名，lumos 层的名字（调用点、名录、诊断）
  不受影响。导入（无体 `declare`）与导出（带体 `define`）共用同一通道。
- `@symbol` 只对 ffi 函数合法；单个、字符串参数、合法 C 标识符；
  与 libc 保留符号冲突点名拒绝。生效外部名（`@symbol` 参数 ?: 声明名）
  全程序唯一，重复点名。
- **带体 ffi 函数设定为保留**：定义登记进 `llvm.used`——消费方在模块外
  （其它语言、加载器、链接脚本），模块内可达性不代表活性。无体 ffi
  是声明，不占产物空间，不参与保留。带体 ffi 函数与 `ffi val` 导出常量登记进**同一个**
  `llvm.used` 数组：模块内该全局只能有一个——再登记一次时 LLVM 会把新数组自动改名
  （`llvm.used.1`），改名后不再是特殊全局，其中的条目随之失去保留作用，被 `--gc-sections`
  裁掉（两者并存的模块里，导出常量曾整段消失）。
- 保留机制与前节同源：语言不设独立的「保留」注解——带体 ffi 的身份
  即导出定义，保留随之成立。

实现通路：`FunDecl.externName`（`src/ast/SharedDecl.kt`）→
`validateSymbolAnnotation` + `ffiExternNames` 查重（`src/sema/CheckDecl.kt`）
→ `CoreFunction.externName` → `LowFunction.externName` →
LowToLlvm 命名覆盖与 `LlvmModule.addUsed`。
覆盖测试：`test/backend/FfiSymbolTest.kt`。

### 7.3 `syscall`：裸系统调用

**当前状态：已实现（x86_64）。**

```lumos
@syscall act lm_write(fd: u64, buf: u64, len: u64) -> u64 {
    return syscall(1, fd, buf, len)
}
```

语义：

- `syscall(n, a0, …, a5)` 是变长内建：1~7 个 `u64` 实参（调用号 +
  ≤6 个寄存器实参），返回原始 `rax`（`u64`）。错误在内核 ABI 的
  负区间（`-4095..-1` 即 `-errno`），翻译为用户级错误类型由包装者
  承担——裸原语不解释返回值。
- **`@syscall` 能力授予**：调用点所在函数（或 lambda）必须标
  `@syscall`，与 `@rawmem` 同一授予/门禁通道（函数、lambda 继承与
  自授予、块形式）。签名全是 `u64`，「危险是类型的属性」覆盖不了
  特权指令，故独立开域；`@syscall` 只对 lumos 函数有意义，ffi
  声明的域表态仍是 `@normal`/`@rawmem`。
- 颜色轴正交：`syscall` 是 act 内建（效果经由内核发生），包装函数
  按自身效果选 `fun`/`act`——上例 `lm_write` 标 act。
- 发射为 x86_64 inline asm：号在 `rax`，实参依序
  `rdi/rsi/rdx/r10/r8/r9`，破坏 `rcx`/`r11` 并保守声明内存效果。
  架构门禁在 Check：目标非 amd64 时点名拒绝（`arch` 键已落地，§2）；
  aarch64 的 `svc #0`/`x8`/`x0-x5` 变体留扩展位。
- 该内建是 §3.2 中 `linux+syscall`、`unknown+syscall`、`kernel`
  与 `none` 环境的用户提供方实现 `lm_write`/`lm_alloc`/`lm_panic`
  的手段；def 编译期语境不可求值，照常中止。

实现通路：内建名录 `sys.syscall`（`src/builtin/BuiltinFuncs.kt`）→
`syscallCall` 特判检查 + `activeSyscall` 授予（`src/sema/CheckCall.kt`、
`src/sema/CheckCapability.kt`）→ `LowSyscall`（`src/ast/low/LowAst.kt`）→
LowToLlvm `emitSyscall` 经 `LlvmModule.inlineAsm` 发 `LLVMGetInlineAsm`
（X86 AsmParser 随目标初始化登记）。
覆盖测试：`test/stdlib/SyscallTest.kt`。

### 7.4 `&f`：函数地址与链接期常量

**当前状态：已实现。**

```lumos
@normal ffi act timer_handler() { return }

@section(".vectors", sealed = true) {
    ffi val VectorTable: [*act(), 3] = #[&reset_handler, &timer_handler, &uart_handler]
}
```

语义：

- **类型对偶**：函数地址的类型是 `*fun(...)`（无担保通道），
  有担保函数指针是 `&fun(...)`（经 bitcast 从地址获得，与值通道的
  `*T`/`&T` 同构）。`&f` 限 ffi 函数（带体/无体；普通函数的
  ABI 含隐式环境参数，地址无外部语义，`@runtime` 协议符号同拒），
  免能力授予——受控入口，读出/调用须再经 bitcast 的 `@rawmem` 通道。
- **顶层 val 分级**：初值在编译期可求值的 val 是编译期常量（def
  可用、引用点内联，现状不变）；初值含 `&f`（或引用其他链接期
  常量）的 val 是**链接期常量**——实体化为全局（`constant` 只读），
  引用点 load，def 域点名拒绝（编译期不可求值）。链接期性沿引用
  传播（`val B = A` 的 B 同档）。初值形状限常量表达式（`&f`、字面量、
  数组组合、链接期常量引用）；运行期成分（调用等）点名，全局运行期
  初始化通道未实施。
- **中断表形态**：`ffi val` + `@section` 的定长地址数组落裸
  `[N x ptr]` 布局（无托管对象头），C/汇编/硬件按 ABI 消费；lumos
  侧引用限下标直达（GEP 元素，无对象头寻址），整体引用点名拒绝
  （托管数组布局不兼容）。数组必须定长；链接期数组常量的元素类型
  规则与 ffi val 常量一致，`*T` 元素（8 字节非托管槽）随本通道
  放开。`@symbol` 改名的函数按覆盖名入表。
- def 语境拦截两级：`&f` 直写（`def` 域不可求值）与链接期常量
  引用（def 域不能引用）都点名。
- 优先级注记：`&` 比 `as`/`to`/`bitcast` 低——`&f bitcast u64`
  须写 `(&f) bitcast u64`，Check 对 CastExpr 操作数点名引导。

实现通路：一元前缀 `AMP`（`headUnary`/`freeUnary`，`LumosParser.g4`）→ `FnAddrExpr` →
`fnAddrExpr`（范围/授予/def 门禁）与 `linked` 回填（`src/sema/`）→
`CoreFnAddrExpr` → `CoreProgram.exportedConsts`（链接期档）/
`linkedConsts`（internal 档，CoreEval 回填原体）→ `constInitOf`
符号引用与别名展开（CoreToLow）→ 全局 init 的函数符号常量与
下标直达 GEP（LowToLlvm）。
覆盖测试：`test/backend/FnAddrTest.kt`、`examples/no-manifest/memory-ffi/vectors.lm`；
`test/backend/SectionTest.kt` 的 `ffiValAndBodiedFfiShareOneUsedList` 与
`vectorsExampleKeepsExportedTable` 锁定带体 ffi 函数与 `ffi val` 登记进同一个 `llvm.used`，
且链接后符号仍在产物里（`nm`）。

## 7.5 `Volatile[T]`：volatile 内存视图

**当前状态：已实现。** `Volatile[T]` 是非拥有、有担保的内存视图；它复用 `&T` 的寿命规则，目标内存的分配与所有权由提供方承担。

第一版的内存域：

- `Volatile[T]` 的 `T` 为数值标量、`bool` 或 `char` 时，`v[]` 读取目标，`v[] = value` 写入目标，`v[0]` 与 `v[]` 同义。
- `T` 为定长标量数组 `[E, N]` 时，`v[i]` 读写元素，`v[]` 读写整个数组值。
- 元素访问保持各自粒度；整体 `v[]` 是一个显式块操作，编译器只在该操作内部选择物理访问宽度。
- 动态数组、托管对象、闭包和非定长内存属于第一版的范围之外。
- `Volatile[T]` 暂不作为 FFI 签名类型；外部代码的访问是否 volatile 由外部实现自行保证。

视图经既有指针通道构造，转换使用 `bitcast` 并遵守 `@rawmem` 门禁：

```lumos
@rawmem act write_status(addr: *u32, value: u32) {
    val status = addr bitcast Volatile[u32]
    val before = status[]       // load volatile i32
    status[] = value            // store volatile i32
}
```

`&T` 与 `Volatile[T]` 在目标类型相同且访问属性不同时可以经 `bitcast` 互转；`*T` 与 `Volatile[T]` 复用现有地址/视图转换通道。

效果与边界规则：

- volatile 读取与写入都是外部可观察效果，只在 `act` 语境执行；lambda 中的访问参与 `act` 颜色推断。
- 定长内存的常量越界下标由 Check 拒绝；其他下标经 `rt_ptr_slot` 在运行期检查。
- 复合赋值包含一次读取和一次写入，分别生成 volatile 访问。
- 每个标量或元素读写在 Low 中携带 `volatile = true`；整体块操作按确定的访问计划生成一条或多条 volatile 指令。
- 64 位目标的块访问计划允许最多 16 字节的 IR 访问，32 位目标允许最多 4 字节；无法一次完成时，访问按 2 的幂分块并从低地址向高地址执行。
- 同一目标、类型和对齐条件下，优化级别不改变访问计划；多个相邻源码操作也保持各自边界。
- 整块读取先完成全部源端 volatile 访问并生成普通托管值；整块写入先克隆独立的源值快照，再开始目标端写入。
- `v1[] = v2[]` 在任意源/目标重叠下都等价于「先完整读取 v2，再写入 v1」；写入中途失败时，已经完成的目标端 volatile 写入保留。

- volatile 的原子性、互斥、happens-before 与线程同步语义由原子操作、锁和内存序设施分别承担。

LLVM 负责保证 volatile 访问不被删除、合并或改写成普通访问；目标机器指令的数量与宽度仍由目标和 LLVM 合法化决定。

实现通路：`NamedType("Volatile")` → `SemaType.Ptr(elem, volatile = true)` → Check 的读写/效果/边界检查 → `LowLoad`/`LowStore` 的 volatile 标记 → `LLVMSetVolatile`。普通指针访问使用默认的 `volatile = false`。

覆盖测试：`test/backend/VolatileTest.kt`（IR 指令计数、C 侧真实内存读写、`-O2` 优化后运行、lambda、并行赋值、分块顺序与重叠复制）；`test/backend/VolatileFfiBoundaryTest.kt` 覆盖签名树与 FFI 适配；`test/backend/VolatileGenericBoundaryTest.kt` 覆盖实例化后的类型域复查；`test/backend/LlvmSanitizerTest.kt` 的 `volatileWholeBlockSnapshotIsCleanUnderAsan` 覆盖快照所有权；`test/core/IdentityAnalysisTest.kt` 将 volatile 视图保守归为 `Unknown`。

## 7.6 `Atomic[T]`：默认 SeqCst 的原子内存视图

**当前状态：部分实现。** `Atomic[T]` 是非拥有的原子标量视图，也是 `Volatile[T]` 的强化约束：每次操作保留实际访问语义，并增加原子性与内存序保证。

第一版支持：

- `T` 为 8、16、32 位有符号或无符号整数；64 位目标另支持 64 位整数。
- `a[] -> T`：SeqCst volatile 原子读取，等价于 `load(a)`。
- `a[] = value`：SeqCst volatile 原子写入，等价于 `store(a, value)`。
- `load(a) -> T` / `store(a, value)`：上述简写的显式命名形式。
- `exchange(a, value) -> T`：SeqCst volatile 原子交换，返回旧值。
- `fetch_add(a, delta) -> T`：SeqCst volatile 原子加法，返回修改前的旧值。
- `fetch_sub(a, delta) -> T`：SeqCst volatile 原子减法，返回修改前的旧值。
- 这些操作都属于 `act`；lambda 中的操作参与 `act` 颜色推断。

```lumos
@rawmem act bump(addr: *i32) -> i32 {
    val counter = addr bitcast Atomic[i32]
    counter[] = 1
    return fetch_add(counter, 2) // 返回旧值 1
}
```

视图经既有指针通道构造，转换使用 `bitcast` 并遵守 `@rawmem` 门禁。`Atomic[T]`、`Volatile[T]` 与普通 `&T` 之间的转换保持显式，泛型统一、实例化和 Core 验证同时比较 atomic/volatile 标志。

边界规则：

- 标量读写使用 `a[]` 或等价的 `load`/`store`；RMW 使用 `exchange`/`fetch_add`/`fetch_sub`。不提供下标或普通复合赋值通道，避免把 RMW 展开成非原子的读写对。
- `a[] = a[] + 1` 是一次原子读加一次原子写，整体不是 RMW；默认触发 `statement-effect` 警告。需要原子递增时使用 `fetch_add(a, 1)`，需要显式可交错读改写时拆成两个语句。
- 浮点、`bool`、数组、托管对象和超出目标宽度的整数属于第一版范围之外。
- Atomic 不采用 Volatile 的块拆分策略；`exchange` 与 `fetch_*` 始终是一条原子 RMW。
- `Atomic[T]` 暂不作为 FFI 签名类型，嵌套在签名类型树或裸 vararg 中同样被拒绝。
- `Relaxed`、Acquire、Release、AcqRel、显式 ordering、compare-exchange 和 fence 属于后续扩展条目。
- 原子操作不使多字段事务原子化；多字段不变量由互斥锁等事务边界承担。

实现通路：`NamedType("Atomic")` → `SemaType.Ptr(elem, volatile = true, atomic = true)` → `CheckAtomic` 或 `a[]` 读写检查 → `LowerBuiltin` → `LowLoad`/`LowStore` 的 SeqCst 原子标记或 `LowAtomicRmw` → LLVM `seq_cst` + `volatile`。`LowerExpr`/`LowerControl` 的 `a[]` 形式直接复用 `lowerAtomicLoad`/`lowerAtomicStore`，不存在另一套访问语义。LowCheck 验证原子访问同时保留 volatile，并检查 RMW 的整数类型与指针目标。

覆盖测试：`test/backend/AtomicTest.kt` 覆盖 IR、运行行为、旧值语义、lambda、操作域、目标宽度、泛型标志和 FFI 边界；`test/core/IdentityAnalysisTest.kt` 将 Atomic 视图保守归为 `Unknown`。

## 7.7 `@readable` / `@writable` / `@notAlias`：ffi 指针形参的权限契约

**当前状态：已实现。**

权限注解写在 ffi 声明的参数位，陈述被调方如何访问指针实参指向的数据。权限是静态的签名契约：编译器据此检查声明与调用点，代码生成与没有注解时相同。

```lumos
// 被调方只读 src、可写 dst;两个实参互不别名。
@rawmem ffi act copy(@readable @notAlias src: *[u8, n], @writable @notAlias dst: *[u8, n], n: i32)
```

- **位置**：权限只对 ffi 声明的指针形参（`&T` 或 `*T`）有意义。lumos 函数的参数、非指针形参与返回位上的权限注解被点名拒绝；返回值的有效期由逃逸标记表达（见[所有权语义](ownership.md) §7）。注解不带实参。
- **`@readable`**：被调方只读实参指向的数据；调用点对实参没有额外要求。
- **`@writable`**：被调方可写实参指向的数据，隐含只读；与 `@readable` 互斥。调用点的实参须是可写绑定（`var` 绑定，或 `var`/`inout` 形参），`val` 绑定、常量与非名字表达式被拒绝。
- **`@notAlias`**：实参在本次调用中不与其他指针实参别名。检查分两层：检查层按符号判定，同一个绑定出现在两个指针实参位即拒绝；`FfiPermissionCheck` pass 在 Core 上用 `AliasFlow` 的别名组判定，`val b = a` 一类的别名链使 `a` 与 `b` 同组，组重叠即拒绝。每次求值产生新对象的指针表达式（`mut(v)` 构造、`view(...)`）与其余实参互不别名；其余非名字表达式按重叠判定。
- **与逃逸标记的组合**：`@readable`/`@writable` 与逃逸标记正交，可写在同一个形参上；`@notAlias` 与 `@esc`/`@own` 冲突——实参逃逸后被调方可长期留存它，「本调用点不与其它实参别名」无法跨调用维持，点名拒绝，借用语义用 `@borrow` 表达。
- **作用范围**：`FfiPermissionCheck` 作用于全部函数，与 `@checked` 无关（权限是内存安全性质）。

实现通路：`PERMISSION_ANNOTATIONS` → `validateFfiPermissionMarkers`（`src/sema/CheckDecl.kt`）→ 调用点匹配（`directCall`，`src/sema/CheckCall.kt`）→ `FfiPermissionCheck`（`src/core/passes/FfiPermissionCheck.kt`，消费 `AliasFlow` 事实）。证明方向的定位与后续阶段见[指针与别名安全](pointer-safety.md) §3.2。

覆盖测试：`test/backend/FfiPermissionTest.kt`（注解的位置、类型、互斥、调用点匹配与逃逸组合）、`test/backend/FfiPermissionCheckTest.kt`（别名组的重叠判定）、`test/backend/FfiPermissionEndToEndTest.kt`（权限不改变代码生成与运行行为）。

## 8. 未选择方案

- **prelude 形态**。路线 A：无隐式 prelude，`use std.io` 显式导入，规则与
  普通库完全统一；路线 B：通用 prelude 机制，库清单声明 `prelude` 字段，
  编译器对声明了该依赖的模块自动引入，机制不专属 std。
- **ffi 入口的托管对象边界**。带体 ffi 函数签名含托管对象类型时（当前
  ffi 类型域已排除大部分，边界随 `@repr` 落地复评），入口边界的 RC
  析构责任归属：路线 A：编译器生成入口包装，按调用约定接管或拒绝；
  路线 B：点名拒绝，导出签名限定 `@repr(C)` 数据。
- **env 组合的开放度**。路线 A：编译器内置已登记组合表，未登记组合报错
  （本文 §2 的定稿写法）；路线 B：开放 `env = { os = "…", runtime = "…" }`
  自定义组合，契约清单由用户文件提供，编译器只做符号核对。
- **std 版本解析与 registry**。与 [项目清单规范](manifest.md) §10 的
  registry 条目合并裁决。
- **内建分配器选型（已定稿 TLSF，见 §3.1）**。候选：dlmalloc（公共
  领域、通用负载碎片率成熟；约 6k 行围绕 sbrk 传统设计，池来源抽象
  与 §3 的 env 分派错位）；mimalloc/rpmalloc（面向多线程吞吐，C11
  原子依赖重，与「无依赖」目标相反）；musl mallocng（设计上不供
  独立提取）；自写极简分配器（无第三方代码，正确性验证成本自担）。
  TLSF 的池式接口与 `lm_alloc` 契约逐字对应，O(1) 有界同时覆盖
  实时/嵌入式语境，BSD-3 署名义务经 vendor 附带 LICENSE 满足。
