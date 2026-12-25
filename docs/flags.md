# 位标志与多状态字段（flags）

**当前状态：设计阶段。**

本文记录 `O_*` 这类系统调用 flags 的未选择方案。当前实现中 `resources/std/src/sys.lm` 将 `O_RDONLY`、`O_WRONLY`、`O_CREAT` 等声明为 `pub val ...: i32`，`open`/`openat` 的 `flags` 参数类型为 `i32`；编译器未实现 flags 类型。本文只记录候选路线与未决项，代码未落地。

与 [enum 数据表](enum-table.md)、[联合类型](union.md) 的分工：`enum` 表承担编译期静态行数据，`variant` 承担带标签和类型，flags 需要独立的名义位标志类型。

## 问题

`O_*` 包含三类语义：

- 独立位：`O_CREAT`、`O_TRUNC`、`O_APPEND`、`O_CLOEXEC` 等，可按位或组合。
- 互斥多状态字段：`O_RDONLY=0`、`O_WRONLY=1`、`O_RDWR=2` 属于 `O_ACCMODE=3` 这个 2 位字段的三个状态；`O_WRONLY` 与 `O_RDONLY` 互斥。
- 组合常量与掩码：`O_SYNC = O_DSYNC | __O_SYNC`、`O_TMPFILE = O_DIRECTORY | __O_TMPFILE`；`O_ACCMODE` 是字段掩码。

纯 bitmask 类型表达独立位，无法表达互斥字段；`O_RDONLY=0` 使“零值 flag”与“无 flags”混淆。`variant` 的 tag 与穷尽性模型表达有限标签，无法表达任意位组合。

## 候选路线 A：拆分语义类型

- 独立位采用 `@flags enum` 表：行是常量，`bits` 列是编译期常量表达式；类型是名义位标志。
- 互斥字段采用现有 `enum` 表表达有限状态，例如 `AccessMode` 的 `O_RDONLY`、`O_WRONLY`、`O_RDWR`，`bits` 列给出原始编码；`match` 穷尽。
- 组合采用 struct `OpenOptions { access: AccessMode, flags: OpenFlags }`；syscall 边界用 `rawBits` 打包，解码时用 `O_ACCMODE` 掩码并拒绝非法值 3。
- `O_ACCMODE` 保留为 raw 解码掩码，不进入 `OpenFlags` 表。
- `OpenFlags` 支持 `|`、`&`、`^`、`!`、`==`、`!=`、`.bits`、`fromBits`；拒绝算术、排序、移位、`print`、`match`。
- 类型层候选：`SemaType.Bits` 增加 `nominal: String?` 字段，flags 使用 `Bits(width, bitwise=true, shift=false, arith=NumArith.None, nominal=...)`；或新增 `SemaType.Flags(name, width)`。前者复用现有按位下降，后者类型边界更显式。

```lumos
pub enum AccessMode {
  [name: enum, bits: u8],
  [O_RDONLY, 0],
  [O_WRONLY, 1],
  [O_RDWR,   2],
}

@flags
pub enum OpenFlags {
  [name: enum, bits: u32],
  [NONE, 0],
  [O_CREAT,   64],
  [O_TRUNC,   512],
  [O_APPEND,  1024],
  [O_CLOEXEC, 524288],
  [O_DSYNC,   4096],
  [O_SYNC,    O_DSYNC | 1048576],
}

pub val O_ACCMODE: u32 = 3

pub struct OpenOptions {
  access: AccessMode,
  flags: OpenFlags,
}

pub fun rawBits(o: OpenOptions) -> u32 {
  return (o.access.bits to u32) | o.flags.bits
}
```

## 候选路线 B：单一 flags 类型 + 字段分组

- `@flags enum` 增加 `@field(name, mask)` 分组，组内行是互斥字段值。
- `OpenFlags.O_WRONLY | OpenFlags.O_CREAT` 合法；同字段两个值组合在编译期报错。
- `flags.access` 返回字段类型；`O_ACCMODE` 由字段掩码生成或保留为 raw 常量。
- 优点：单一类型、接近 C 位域；代价：字段声明、冲突检查、字段访问、默认值、打包规则进入类型系统，第一版复杂度高。

```lumos
@flags
pub enum OpenFlags {
  [name: enum, bits: u32],
  [O_CREAT, 64],
  [O_TRUNC, 512],

  @field(access, mask = 3) {
    [O_RDONLY, 0],
    [O_WRONLY, 1],
    [O_RDWR,   2],
  }
}
```

## 未选择方案

- 主路线：路线 A（拆分 `AccessMode`、`OpenFlags`、`OpenOptions`）与路线 B（`@flags` 内 `@field` 分组）。路线 A 改动较小、语义边界清晰；路线 B 单一类型表达更强、类型系统复杂度更高。
- 类型表示：路线 A，`SemaType.Bits` 增加 `nominal` 字段；路线 B，新增 `SemaType.Flags(name, width)`。前者复用现有按位运算与 Low 层整数表示；后者所有 `when (SemaType)` 与 Core/Low 映射显式分支。
- `bits` 列宽度：路线 A，第一版允许 `u8/u16/u32/u64`；路线 B，只允许 `u32`。`std.sys` 采用 `u32`，FFI 边界显式转换。
- 辅助判断：路线 A，提供内建 `hasAll(flags, mask)` 与 `hasAny(flags, mask)`；路线 B，只提供运算符，由调用方写 `(flags & mask) == mask` 与 `(flags & mask) != 0`。
- 零掩码处理：路线 A，编译期已知为零的 `hasAll` 掩码报错；路线 B，`hasAll` 对零掩码返回 true 并在文档说明。
- `O_ACCMODE` 归属：路线 A，保留为 raw 解码 `u32` 常量；路线 B，由 `@field` 生成字段掩码。
- `std.sys` API：路线 A，`open(path, opts: OpenOptions, mode: i32)`；路线 B，`open(path, access: AccessMode, flags: OpenFlags, mode: i32)`。

## 实现状态

未实施。当前 `resources/std/src/sys.lm` 保持 `pub val O_*: i32` 与 `open/openat(flags: i32)`；`src/ast/SemaType.kt` 的 `SemaType.Bits` 仅保留 `NumArith.None` 预留接口；`src/sema/CheckDecl.kt` 的 `validateTypeAnnotations` 对所有类型注解报未实施。主路线裁决后，再补充语法、类型检查、下降、`std.sys` 适配与测试。
