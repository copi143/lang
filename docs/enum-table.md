# enum 数据表：设计草案

enum 是静态关联数据表：每个 variant 关联一组**编译期已知**的列数据，第一列 `name` 是主键。它表达“状态码、错误码、配置项、维表”这类所有数据在编译期完全确定的场景；载荷在运行时产生、逐成员类型不同的和类型改用 `variant` 关键字（接管现 `enum` 的 tagged union 语义）。两者正交，`Result` 与带载荷的选项类型永远属于 `variant`。

本文是设计草案，声明层已实现（语法、静态检查、行值与 match 复用 flat variant 通道）；列访问、`name` 类型与 `by_code` 反查尚未实现。语法以 `example.g4` 与 `Lang.g4` 为准。

## 当前状态

已实现：

- 声明语法：表头 `[name: enum, 列名: 类型 [标注], ...]` 与数据行；标注 `unique` / `repeatable` / `index` 以上下文关键字（NAME）承载，不占用全局关键字；行间逗号必需、末行可选。
- 静态检查：表头第一列强制 `name: enum`；`name` 列名保留；列重名、行重名、类型重名；`index` 要求唯一；默认 unique 的列间查重（`repeatable` 豁免）；列数与表头一致；列值必须是匹配类型的编译期字面量。
- 类型与值：表 enum 类型复用 `SemaType.Variant`；行注册为无载荷 `VariantSymbol`（tag 即行号），构造、传参、match 全链路复用 flat variant 通道（i32 表示），`LowerMatch` / `CoreLastUse` / `CoreUniq` / `Layout` 的变体收集已包含表行。
- 列访问与 `name` 类型：`e.name` 返回 `name`（NUL 结尾的静态字节，零分配、无所有权，绑定/传参不产生 retain/release）；`e.列名` 按列类型读取（标量直接 load，bool 按位存 i32）；`string` 列存静态 C 串，访问时经 `rt_str_from_cstr` 构造新值；`str(name)` 显式转换分配一次；`name` 与 `name`/`string` 的 `==`/`!=` 逐字节比较；`print(name)` 直接输出。`name` 是标量类型，可作局部绑定、参数与返回值；struct 字段与 Result 载荷暂显式拒绝。
- 静态布局：每个表生成只读全局常量行数组（`{ name, 列... }` 结构体），列访问为 GEP 常量偏移；示例 `examples/status.lang` 已纳入端到端与 ASan 验证。

尚未实现：`index` 反查（`by_code`）、列值的 `def` 常量引用（暂只接受字面量）、`variant` 侧 `.name` 成员。

Low 层状态：表 enum 列访问已下降——列值编译期已知，按行号 `LowSwitch` 分派到各行块写入结果槽；name 列是静态字节全局（零分配），string 列在行块内经 `rt_str_from_cstr` 构造新值（owned）；`name` 与 `name`/`string` 的比较走 `rt_cstr_eq` / `rt_cstr_eq_str`。`examples/status.lang` 已纳入双路径差分（16/16 全部对齐）。

## 示例

```text
enum HttpStatus {
  [name: enum, code: i32, message: string],
  [OK,         200, "OK"        ],
  [NotFound,   404, "Not Found" ],
}

enum ErrorKind {
  [name: enum, category: i32 repeatable, detail: string],
  [Timeout,    1, "read timed out" ],
  [Connect,    1, "connect timeout"],
}

act describe(status: HttpStatus) -> i32 {
  print(status.name)                       // name 类型,零分配
  print(": ")
  print(status.message)                    // 列访问,静态表寻址
  return status.code
}

act find(code: i32) -> Unit {
  print(HttpStatus.by_code(code) or NotFound)
}
```

## 语法

- 表头一行，声明所有列：`[name: enum, 列名: 类型 [标注], ...]`。第一列**强制**拼写为 `name: enum`，写其他名字报错；`name` 同时是保留列名，数据列不得使用。
- 数据列默认 `unique`:列值在行间不得重复，编译期查重。`repeatable` 显式放弃唯一保证。
- `index` 标注声明反查能力（见下节),要求该列 unique;`unique` 不隐含 `index`,两者解耦。默认唯一的成本为零，只是编译期断言。
- 数据行：`[variant 名， 列值， ...]`,行间逗号必需，末行逗号可选，与现有 enum 声明规则一致。列对齐排版是纯视觉的，语法只认逗号。
- 数据列类型第一版限标量、`string`、`name`;列值必须是编译期常量，允许引用 `def` 常量。

## 成员访问与 name 类型

`e.name` 是所有 enum 实例的固定成员，返回 variant 名称的 `name` 类型值。`name` 是静态字符串类型：指向编译期字节区，不分配、不复制、不参与引用计数；与 `char`(标量）、`string`(托管对象）构成三层模型，各付各的成本。

```text
status.name              // name:零分配,常量 variant 时整体常量折叠
str(status.name)         // name -> string,显式转换,分配一次
status.name == "OK"      // name 与 string 字面量按字节比较,无分配
status.name == other.name // name 与 name 比较
"code: " + str(status.name)  // 拼接要求先转 string
```

设计上 `.name` 同样承诺给 `variant` 类型（调试与日志的一致需求，同样零成本),实现分批：表 enum 先行。`variant` 没有列概念，`.name` 是其唯一隐式成员。

其余数据列经 `e.列名` 读取：静态全局表加行索引寻址，不进入所有权系统，无可写形式。

## 反查

`index` 标注为该列生成反查：

```text
HttpStatus.by_code(404)   // -> HttpStatus or NotFound
```

命中返回对应 variant,未命中落入错误分支，复用 `T or E` 契约。第一版 index 列必须 unique;非唯一索引返回集合、组合索引不做（见“明确不做”）。

## 静态规则

- 第一列必须是 `name: enum`;数据列重名或使用 `name` 报错。
- variant 名唯一性沿用现有规则：跨 enum 全局唯一，重复报“重复的变体”。
- 默认 unique:列值重复是编译错误；`repeatable` 列不受此检查。
- `index` 标注要求该列 unique,否则报错。
- 表是封闭的：行只能在声明处给出，`use` 不追加行；enum 名查重沿用现有类型命名空间。
- `match` 按 variant 匹配，列值不参与模式。
- 列值必须可编译期求值：标量/字符串字面量、`def` 常量；引用运行时值报错。
- 表 enum 的 variant 不带载荷；`variant` 声明的成员不携带列。两种声明形式不混用。

## 运行时行为

- variant 的运行时表示是隐式连续 `i32` 行号，与现有 flat enum 布局一致；表 enum 实例就是一个整数。
- 列数据存于只读静态区，按行索引寻址；`e.name` 与 `e.列名` 均为常量偏移访问，无运行时查表。
- 反查由编译期生成的静态查找结构承担（排序数组或静态哈希),只读、无分配。
- scrutinee 是常量 variant 时，列访问与比较整体常量折叠。

## 内存与 Low 层表示

- 实例：`LowI32` 行号，与 flat enum 同一表示，无 boxed 形式。
- 列数据：`LowGlobal` 只读结构体数组（每行一个结构体),启用当前空置的 `LowModule.globals`;`e.列名` 下降为对全局表的 `LowGep` + `LowLoad`。
- `name` 列：指向静态字节区的指针；Low 层不产生 `LowRetain` / `LowRelease`,所有权分析（见 [Low-level AST 草案](low-level-ast.md)）跳过该类型。
- 反查：静态 `LowGlobal` 查找表加一个生成的查找函数。

相比 boxed enum(运行时对象、经运行时函数读 tag/载荷),表 enum 全程无堆分配、无引用计数，ASan 天然干净。

## 实现顺序

1. 关键字迁移先行：`enum` 声明整体改名 `variant`,纯重命名，不依赖本表设计落地；examples、测试、文档一次切换。
2. 语法与 sema:表头/行解析、unique/repeatable/index 检查、列访问类型化、`name` 类型与 `str` 转换。
3. 反查生成与 `T or E` 契约对接。
4. Low 层下降：`LowGlobal` 基建与路线图 P1(字符串全局常量）合流；`e.name` 常量折叠。
5. `variant` 侧 `.name` 成员补齐。

## 明确不做（第一版)

- 组合唯一、非唯一 index 及其集合返回。
- 列值参与 match 模式。
- 动态行、跨模块追加行、运行时查询语言。
- 列类型的任意表达式求值（仅字面量与 `def` 常量）。
- `variant` 与表列的混合声明。

## 待决问题

- 行数访问的写法：`len(HttpStatus)`、`HttpStatus.count` 或不提供。
- 反查函数命名：`by_code` / `from_code` / 其他。
- `name` 类型是否推广到其他静态名（函数名、字段名、模块名）。
- 表 enum 与规划中 SDL 的统一：本表是否作为 SDL 的第一个内建特例。
- 列类型是否允许嵌套表 enum(行号引用),以及 `name` 列之外的保留列名是否会出现。

## 验证计划

- 语法：表头强制拼写、行间/末行逗号、对齐排版、`repeatable`/`index` 标注解析。
- 诊断：数据列重名、`name` 列名占用、unique 冲突、`index` 修饰非 unique 列、非 const 列值。
- 语义：`e.name` 类型与常量折叠、`str` 转换分配一次、`by_code` 命中/未命中与 `or` 衔接、match 按 variant。
- 后端：静态区无写路径（ASan/全局只读段）、列访问 IR 为常量偏移 GEP。

与现有文档的关系：分层位置见 [编译器分层](compiler-layers.md);char/string 模型见 [字符与字符串操作](char-ops.md);`T or E` 契约见 [Result 使用说明](result.md);`variant` 迁移需同步 [语言设计](language-design.md) 与 [语法核心修订提案](core-revision.md）。
