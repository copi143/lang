# enum 数据表

**当前状态：已实现。** enum 是静态关联数据表：每个 variant 关联一组**编译期已知**的列数据，第一列 `name` 是主键。它表达「状态码、错误码、配置项、维表」这类所有数据在编译期完全确定的场景；载荷在运行时产生、逐成员类型不同的和类型用 `variant` 关键字；`enum` 关键字专属表形态。两者正交，`Result` 与带载荷的选项类型永远属于 `variant`。

语法、静态检查、行值、列访问均已实现；`by_code` 反查与 `def` 常量列值属于范围之外的条目。语法以 `LumosParser.g4`/`LumosLexer.g4` 为准。

## 当前状态

已实现：

- 声明语法：表头 `[name: enum, 列名: 类型 [标注], ...]` 与数据行；标注 `unique` / `repeatable` / `index` 以上下文关键字（NAME）承载，不占用全局关键字；行间逗号必需；尾逗号由布局规则裁决——单行书写禁止，多行书写必须(见下)。
- 静态检查：表头第一列强制 `name: enum`；`name` 列名保留；列重名、行重名、类型重名；`index` 要求唯一；默认 unique 的列间查重（`repeatable` 豁免）；列数与表头一致；列值必须是匹配类型的编译期字面量。
- 类型与值：表 enum 类型复用 `SemaType.Variant`；行注册为无载荷 `VariantSymbol`（tag 即行号），构造、传参、match 全链路复用 flat variant 通道（i32 表示），`LowerMatch` / `CoreLastUse` / `CoreUniq` / `Layout` 的变体收集已包含表行。
- 列访问：`e.name` 返回 `string`（静态字符串 Obj 后备，零分配共享——与字符串字面量同一通道，见 docs/object-model.md 静态对象哨兵）；普通 variant 同样支持 `.name`（变体名，同一静态后备通道：flat 值本身即 tag，boxed 读槽 0 tag 后按 LowSwitch 分派）；`e.列名` 按列类型读取（标量直接 load，bool 按位存 i32）；`string` 列存静态 C 串，访问时经 `rt_str_from_cstr` 构造新值；`str(string)` 恒等直通。曾经的独立 `name` 类型已退役并入 `string`（别名已到期删除，类型位 `name` 按未定义点名）——表示黑盒化后零分配由静态后备规则承担，不再需要一个暴露存储机制的类型。
- 静态布局：每个表生成只读全局常量行数组（`{ name, 列... }` 结构体），列访问为 GEP 常量偏移；示例 `examples/status.lm` 已纳入端到端与 ASan 验证。

范围之外：`index` 反查（`by_code`）、`def` 常量列值（列值限定为字面量）、`variant` 侧 `.name` 成员。路线见 §未选择方案。

Low 层状态：表 enum 列访问已下降——列值编译期已知，按行号 `LowSwitch` 分派到各行块写入结果槽；name 列是静态字符串 Obj 全局（零分配共享），string 列在行块内经 `rt_str_from_cstr` 构造新值（owned）；`.name` 与 string 的比较走 string 内容比较通道。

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
  print(status.name)                       // string,静态后备零分配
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
- 数据列默认 `unique`:列值在行间不得重复，编译期查重。`repeatable` 显式声明无唯一保证。
- `index` 标注声明反查能力（见下节),要求该列 unique;`unique` 不隐含 `index`,两者解耦。默认唯一的成本为零，只是编译期断言。
- 数据行：`[variant 名, 列值, ...]`,行间逗号必需。**布局规则**(variant 成员、enum 表头、enum 行同规)：列表区域出现任何换行(包括只是开/收括号另起一行)即多行书写，**必须以尾逗号收束**；全部同一行则**禁止尾逗号**。文法保持换行不敏感，规则由解析后的布局检查(LayoutCheck)用 token 行号裁决。列对齐排版是纯视觉的，语法只认逗号。
- 数据列类型第一版限 `i32`/`i64`/`u8`/`f64`/`bool`/`char`/`string`；列值限定为匹配类型的编译期字面量。

## 成员访问

`e.name` 是所有 enum 实例的固定成员，返回 variant 名称的 `string` 值——静态字符串 Obj 后备（与字符串字面量同一通道），不分配、不参与引用计数，retain/release 经静态哨兵 no-op。

```text
status.name              // string:静态后备,零分配共享
str(status.name)         // string -> string,恒等直通
status.name == "OK"      // string 内容比较
status.name == other.name // 同上
"code: " + status.name   // string 拼接直接可用
```

`.name` 的设计覆盖 `variant` 类型（调试与日志的一致需求，同样零成本）；实现状态：表 enum 已落地，`variant` 侧属于范围之外的条目（§未选择方案）。`variant` 没有列概念，`.name` 是其唯一隐式成员。

其余数据列经 `e.列名` 读取：静态全局表加行索引寻址，不进入所有权系统，无可写形式。

## 反查

`index` 标注为该列生成反查：

```text
HttpStatus.by_code(404)   // -> HttpStatus or NotFound
```

命中返回对应 variant,未命中落入错误分支，复用 `T or E` 契约。第一版 index 列限定 unique;集合返回的非唯一索引与组合索引不在范围内（见 §范围边界）。

## 静态规则

- 第一列必须是 `name: enum`;数据列重名或使用 `name` 报错。
- variant 成员名唯一性：同类型（表）内唯一；跨类型同名合法（限定名 `Type.member` 消歧，表达式位裸名歧义时点名）。
- 默认 unique:列值重复是编译错误；`repeatable` 列不受此检查。
- `index` 标注要求该列 unique,否则报错。
- 表是封闭的：行只能在声明处给出，`use` 不追加行；enum 名查重沿用现有类型命名空间。
- `match` 按 variant 匹配，列值不参与模式。
- 列值限定为匹配类型的字面量;运行时值与 `def` 常量引用不在第一版范围。
- 表 enum 的 variant 不带载荷；`variant` 声明的成员不携带列。两种声明形式不混用。

## 运行时行为

- variant 的运行时表示是隐式连续 `i32` 行号，与现有 flat enum 布局一致；表 enum 实例就是一个整数。
- 列数据存于只读静态区，按行索引寻址；`e.name` 与 `e.列名` 均为常量偏移访问，无运行时查表。
- 反查由编译期生成的静态查找结构承担（排序数组或静态哈希),只读、无分配。
- scrutinee 是常量 variant 时，列访问与比较整体常量折叠。

## 内存与 Low 层表示

- 实例：`LowI32` 行号，与 flat enum 同一表示，无 boxed 形式。
- 列数据：`LowGlobal` 只读结构体数组（每行一个结构体),启用当前空置的 `LowModule.globals`;`e.列名` 下降为对全局表的 `LowGep` + `LowLoad`。
- `name` 列：静态字符串 Obj（rc 哨兵常量对象），与字符串字面量同一通道；Low 层不产生 `LowRetain` / `LowRelease` 的有效动作（哨兵 no-op），所有权分析（见 [Low-level AST](low-level-ast.md)）按常规账目处理。
- 反查：静态 `LowGlobal` 查找表加一个生成的查找函数。

相比 boxed enum(运行时对象、经运行时函数读 tag/载荷),表 enum 全程无堆分配、无引用计数，ASan 天然干净。

## 范围边界（第一版）

- 唯一性覆盖单列；组合唯一与集合返回的非唯一 index 是后续扩展条目。
- match 模式覆盖行标识；列值不参与模式。
- 表在编译期固定；动态行、跨模块追加行与运行时查询语言是后续扩展条目。
- 列值形态是字面量；任意表达式求值与 `def` 常量引用是后续扩展条目。
- `variant` 声明与表列声明相互独立；同一构造内不混合两种声明。

## 未选择方案

- 行数访问的写法。路线 A，`len(HttpStatus)`；路线 B，`HttpStatus.count`；路线 C，不提供行数访问。
- 反查函数命名。路线 A，`by_code`；路线 B，`from_code`。
- `name` 类型的推广范围。~~路线 A，推广到函数名、字段名与模块名；路线 B，限定为表 enum 的 `name` 列。~~（已随 string 表示黑盒化作废：`name` 类型并入 `string`，零分配由静态后备承担；迁移别名已到期删除，类型位 `name` 按未定义点名。）
- 表 enum 与规划中 DSL 的统一。路线 A，本表作为 DSL 的第一个内建特例；路线 B，表 enum 与 DSL 独立演进。
- 列类型的嵌套能力。路线 A，允许嵌套表 enum 的行号引用；路线 B，列类型限定为标量列与 `string`。

## 验证计划

- 语法：表头强制拼写、尾逗号布局规则(单行禁/多行必)、`repeatable`/`index` 标注解析。
- 诊断：数据列重名、`name` 列名占用、unique 冲突、`index` 修饰非 unique 列、非 const 列值。
- 语义：`e.name` 静态后备零分配、`str` 恒等直通、`by_code` 命中/未命中与 `or` 衔接、match 按 variant。
- 后端：静态区无写路径（ASan/全局只读段）、列访问 IR 为常量偏移 GEP。

与现有文档的关系：分层位置见 [编译器分层](compiler-layers.md);char/string 模型见 [字符与字符串操作](char-ops.md);`T or E` 契约见 [Result 使用说明](result.md);`variant` 迁移需同步 [语言设计](language-design.md) 与 [语法核心修订提案](core-revision.md）。
