# 运行时对象模型与所有权

**当前状态：已实现。** 后端当前以引用计数 + copy-on-write 落地托管对象（语言语义见
language-design.md「内存与优化边界」；那是实现策略，本文描述**当前实现的事实**，
给读代码与改代码的人一张地图，防止跨层漂移）。layout 常量以
`resources/runtime/rt.c` 与 `src/low/` 为准。

## 对象头

```c
typedef struct Obj { int32_t rc, type_id, payload_size, flags; char payload[]; } Obj;
```

- `rc` 引用计数，`rt_retain`/`rt_release` 增减，归零经 `rt_free_obj` 递归释放。
  **静态对象哨兵**：`rc == INT32_MAX`（`RT_RC_STATIC`）的对象是编译期常量，
  驻留只读全局区，生存期与进程等同；`rt_retain`/`rt_release` 对其一律
  no-op，永不进入释放路径。当前唯一的静态对象是**字符串字面量**——字面量
  求值不分配，直接引用全局 Obj（所有权层照旧按 owned 记账，哨兵兜底）。
- `type_id`：**struct/variant 声明共享 0..N 顺序编号**（含编译器注入的
  `CastErr`/`ParseErr`，恒为 0/1）；数组=2、字符串=3、闭包=4、对象数组=5、
  Map 键盒=7、Map 表=8。注意用户声明与内建形态**共享同一数字空间**——编号撞上
  2..5 的用户类型与内建形态同 id，运行时判定一律看 `flags`（`slot_ptr` 不能按
  `type_id==5` 判对象数组）。
- `flags` 决定 payload 的解释方式，是槽定址与深比较的唯一依据。

## 五种存储形态

| flags | 常量 | payload 布局 | 使用者 |
|---|---|---|---|
| BLOB | `RT_BLOB` 0 | 平铺字节 | 标量数组（type 2）、字符串（3）、**纯标量 record struct**、**record variant**、Map 键盒（type 7，24 字节） |
| REFS | `RT_REFS` 1 | 裸 `Obj*` 槽×N（无头） | 对象元素数组（type 5） |
| MIXED | `RT_MIXED` 2 | 8 字节头（低 4 位掩码）+ N×8 字节槽 | 含对象字段的 struct；**MIXED variant** |
| CLOSURE | `RT_CLOSURE` 3 | `fn`/`env`/`drop_env` | 闭包 |
| MAP | `RT_MAP` 5 | 头 `{ value_is_obj, count, capacity, value_bytes }` + N×24 字节条目 `{ Obj* key; u64 v[2] }` | `Map[K, V]` 哈希表（type 8）：键盒化，值槽 16 字节（容纳 i128；对象值槽存 `Obj*`），开放寻址、无删除 |

- record struct：纯标量字段，字段按声明序 + 自然对齐排布，槽为字段真实宽度（任意 2..65536 位整型、`f32`/`f64`、`char`、`bool` 按 i32 槽约定、
- ffi struct 内联 C 字节），
- 读写经 `rt_field_slot` + 显式对齐的类型化 load/store。
- 纯标量 record 不留 MIXED 头，payload 大小精确到字段排布。
- MIXED struct：任一字段是对象（string/数组/struct/variant/闭包）即整体
  MIXED；掩码位 i = 槽 i 是 `Obj*`。对象字段的固定槽序读写内联为 GEP + load/store
  （写路径展开为读旧值、retain 新值、写槽、release 旧值）；构造与部分批量路径仍走
  `rt_slot_obj` / `rt_set_slot_obj`。标量字段与 record struct 同款，经
  `rt_field_slot` + 类型化 load/store 访问真实宽度。
- 释放/克隆/深比较都按 flags 分派：REFS 逐槽递归；MIXED 按**本对象**的掩码
  逐槽处理；CLOSURE 经 `drop_env` 清环境（克隆=共享 retain，绝不 memcpy）；
  MAP 逐条目释放键与对象值（克隆按键值逐槽 retain）。

### flat variant 的纯值嵌入

flat variant（无载荷，值即 i32 tag；含表 enum 行号）不是 rt 对象。它作为
**变体载荷 / struct 字段 / 数组元素**嵌入时按标量处理：

- 变体载荷 → record 形态（i32 槽），不进 MIXED 对象掩码；
- struct 字段 → 按标量槽排布（flat struct 可含 flat variant 字段）；
- 数组元素 → 标量数组（BLOB）。

### 表示决策的代码落点

「类型是否引用语义」（决定 rc / 对象掩码 / MIXED vs record）的唯一判定是
`CoreToLow.isObjSema`（含 Mut、按 `flatVariants` 排除 flat variant）；
sema 的 `isObjType` 是无上下文的粗判定（Check 期 Layout 未跑）。**将来
的装箱清理 pass**（把无引用语义的装箱降级）应只改 `isObjSema` 及其输入
（`flatVariants`/`variantMixed`/`structMixed` 的 derive），不必再扫散点——
lowering 侧的 `isObjElem`、`boxedVariant` 的 `hasObj`、`readMixedPayload`、
`scalarSlotShape` 等已全部收敛到该单点。

## 非托管 ffi struct

`ffi struct` 值不是 rt 对象：它在当前帧分配、按 C 布局（声明序 + 自然对齐）排布，
没有 `Obj` 头与引用计数。绑定/赋值按值语义逐字节复制；可内联进托管 struct
（纯 C 字节，克隆按整块复制）；不能从普通函数返回、不能被 lambda 捕获
（帧内存指针不可逃逸，Check 点名拒绝），C 返回结构经 `ffi fun` 调用点物化。
普通 struct 与同布局 ffi struct 之间按隐式视图逐字段转换；`==` 不开放。

## 不透明外部类型

`opaque Name` 的值是一个指针宽度的外来标记：没有 `Obj` 头，引用计数、克隆、深比较与释放都不经手，
分配与释放由外部承担（C 的 `fclose`、Java 的 GC）。表示与裸地址 `*T` 同路（`lowTypeOf` 得
`LowType.Ptr(null)`，`isObjSema` 为 false）：

- 作数组元素时是标量数组（BLOB）里的指针宽度槽，未赋值的元素是零值，即空句柄；
- 作 struct 字段时是标量字段（record struct 仍可全标量），随隐式 C 视图过 FFI 时是 `Name *`；
- 作变体载荷时占 MIXED 的一个槽，按目标指针宽度整值存取（窄标量的 4 字节通道留给窄标量）；
- 以它为返回值的调用，`LowCall.resultOwned` 为 false，`LowCheck` 的引用账目跳过该结果。

类型系统里它是独立的一类（`SemaType.Opaque`）。对象域的判定分两种：`isObjType` 不带程序上下文（泛型
实例的域归约、`isObjTypeish` 使用它），`isObjSema` 带程序上下文。独立的种类让两者一致地把它排除在外；
挂在 `SemaType.Struct` 上的标记只对后一种可见。

## 槽定址（易错点）

`slot_ptr(o, i)`：REFS 基址 0（裸槽），槽距是指针宽度（`sizeof(Obj *)`，与 `rt_new_obj_array`
的分配、`rt_obj_array_get/set` 的定址同一约定）；其余基址 8（跳过 MIXED 掩码头），槽距是 8 字节单元。
**判断依据是 flags**。所有 `rt_slot_*` / `rt_set_slot_*` 共用
这一定址；新增持有槽的形态必须同时考虑两种基址与两种槽距。编译器内联的等价物
（`LowToLlvm.emitSlotObjAddr`）必须与之一致——此前两边对 REFS 都用 8 字节步长，64 位上
恰等于指针宽度，ia32 上对象数组的字面量构造写到 payload 之外、带检查的动态下标读到错位数据
（`test/backend/CrossArchTest.kt` 的 `objectArraysUseOneSlotStrideOnEveryArch`）。struct 标量字段改用
`rt_field_slot(o, byte_offset)` 按布局偏移取地址，不经过槽序。

## 变体的两种形态

类型级判定（`CoreToLow.variantMixed`）：全部载荷为 无/i32/bool → **record**
（旧布局，BLOB，tag 在 4 字节槽 0、载荷在槽 1）；否则 → **MIXED**
（槽 0 tag、槽 1 起为载荷；≤64 位载荷占 1 个 8 字节单元，>64 位标量按 8 字节栅格占多个单元）。判定看 AST 载荷书写形态（`ParenType`
包裹的 `i32` 也判 MIXED，存储更宽但语义一致，非 bug）。同一变体类型的
构造（`boxedVariant`）、tag 读（`lowerTag`）、载荷读（`lowerPayload`）、
深比较全部按同一集合分派——**改判定必须四处同步**。

MIXED 载荷槽的五种形态（构造与读取对称）：

| 载荷 | 存放 | 构造 | 读取 |
|---|---|---|---|
| 对象（string/数组/struct/variant/闭包） | `Obj*` 全 8 字节 | `rt_set_slot_obj`（retain） | 固定槽内联 load + `rt_retain`（读出即独立引用） |
| 宽标量 i33..i64/u33..u64/f64 | 全 8 字节（f64 存位模式） | 布局透明化内联 8B store | 布局透明化内联 8B load（f64 BitCast 还原） |
| >64 位标量 | 单元 1 起，按 8 字节栅格占 1..k 单元 | `rt_field_slot` + 类型化 store（align 8） | `rt_field_slot` + 类型化 load（align 8） |
| 窄标量（≤32 位整）/bool/f32/char | 低 4 字节（f32 存位模式，高位恒 0） | 布局透明化内联 4B store | 布局透明化内联 4B load（按类型 Trunc/BitCast） |
| 裸地址 `*T` 与不透明外部类型（指针宽度的非对象值） | 按目标指针宽度整值（判据：`isObjSema` 为 false 且 `lowTypeOf` 是 `LowType.Ptr`） | 槽 1 地址 + 类型化 store（align = 指针宽度） | 槽 1 地址 + 类型化 load |

掩码按**本次构造的载荷是否为对象**置位（`boxedVariant`：对象载荷 mask=2，
标量载荷 mask=0），所以同类型不同变体的对象槽/标量槽在释放与深比较时各自
正确分派。窄标量只写 4 字节、其余字节保持 calloc 零——**同一对象不要对同一
槽混用 i32/i64 写入**，否则残留字节会让深比较失真。

## 数组元素的两类存储

- 标量元素（数值/bool/char）：BLOB 平铺，元素槽按**2 的幂字节**对齐
  （`arrayElemBytes`：i24 → 4 字节、i12 → 2 字节；bool 1 字节、char 4 字节），
  定址 `rt_array_slot`（带边界检查）。元素位宽 >128 位按 **8 字节栅格**取整存储（如 i129 → 24 字节槽），访问带显式对齐；rt 只接受 1/2/4 字节或 8 的倍数尺寸。
- 对象元素（string/嵌套数组/struct/variant/闭包）：REFS 裸槽数组，
  元素级引用追踪；源程序的动态下标读走 `rt_obj_array_get` + retain、写走
  `rt_obj_array_set`（两者带按数组长度的越界检查，与标量数组同语义），
  构造与运行时内部批量拷贝的常量下标走 `rt_slot_obj`/`rt_set_slot_obj`。
  判定入口 `isArrayElemAllowed`（sema 白名单，同时约束变体载荷域）与
  `ctx.isObjElem`（low 层）必须保持同一集合。

## 深比较矩阵（`==`）

| 类型 | 语义 | 实现 |
|---|---|---|
| 标量 / flat variant / name | 值相等 | icmp / strcmp |
| string / 标量数组 / record variant | 字节相等 | `rt_array_eq`（memcmp） |
| MIXED variant / 对象数组 / 擦除类型 `AnyObj` | 内容递归相等 | `rt_deep_eq`（按 flags/掩码递归） |
| struct（任意，含纯标量 record struct） | 逐字段：对象槽递归 `rt_deep_eq`、标量槽按布局类型化 load 后 icmp | `structEq` |
| 闭包 | 身份相等 | 指针比较 |
| Map | 键值集等价（与顺序无关） | `rt_map_eq` |

身份类型（identity struct、`mut[T]`）出现在任何深处都不可用 `==`：Check 按类型递归判定
（struct 看每个字段、variant 看每个载荷、Map 看键与值、数组看元素），深度嵌入的身份对象不会被按内容比较
（`test/sema/IdentityTest.kt` 的 `equalityRejectedOnIdentityNestedAtAnyDepth`）。
Map 的值逐个按内容比较（原生 `rt_map_eq`：按键到对方取值后 `rt_deep_eq`；JVM `Rt.valueEq` 的 Map 分支），
与插入顺序无关——此前两侧都比引用，值为数组、struct 的两个内容相同的 Map 判为不等
（`test/sema/MapTest.kt` 的 `mapEqualityComparesObjectValuesByContent`）。

含指针的形态**不可**用 memcmp（对象数组/嵌套对象字段会退化成指针比较）；
MIXED 载荷的宽标量槽必须比全 8 字节（i64 载荷只有高位不同时低 4 字节看不出），
struct 标量字段按真实宽度比较。

标量浮点自身的 `==` / `!=` 使用 IEEE 规则；标量数组沿用上表的字节相等，因此数组内的正负零按不同位模式处理、相同 NaN 位模式可以相等。
struct 的标量浮点字段仍按类型化 IEEE 比较；`def` 的聚合判等按同一矩阵区分标量字段与对象槽，保持编译期和运行期一致。

## 所有权约定（lowering 层）

- `LV(value, owned)`：owned=true 表示调用方拿到**新引用**（构造产物、
  retain 过的读出、move 出的槽值），用完负责 release；owned=false 是借用，
  生存期由持有者保证，不得 release。
- 传参 borrow ABI：普通实参借用进被调方，owned 临时由**调用方**在调用后
  release；`inout` 参数传绑定槽地址（inout ABI），被调方入口克隆（可失败）或 retain、
  出口按失败/成功策略写回；`var` 参数是局部副本，入口持有引用并按 COW 隔离，不写回。
- 规则化模式（内建下降反复出现）：`rt_*_obj` 系内部 retain 新值 →
  owned 临时入槽后把多余的一份 release；终结块（terminate）之前先完成
  本块全部 release；跨基本块的值经 alloca 槽汇合（parse / as? 的
  ok/err 槽模式）。
- match 的对象载荷绑定 owned=true（接管读出的引用，出域释放）；标量载荷
  是拷贝、维持借用。

## 内建管线：同步点

新增/修改一个内建必须同步（名录已收拢到 `lumos.builtin.BuiltinFuncs`，不再有 Check 内的手工注册表）：

1. `lumos.builtin.BuiltinFuncs` 的一条 `Decl`（签名 + `%%` 树路径 + 可选的表驱动检查规格）——
   它是**单一事实源**；Check 的预导入符号物化、`%%` 树路径表、`builtinCall` 的简单签名表
   全部由它派生。调用检查/下降行为仍留在 sema/low。
2. `Check.builtinCall` 中非表驱动的检查分支（实参数/类型/期望类型透传、域检查）；
   类型完全固定的内建优先写进 `SimpleSpec`。
3. `LowerBuiltin` 的下降分支（owned 语义、释放顺序）。
4. `CoreToLow.rtSigs` 签名表（与 rt.c / 生成的运行时函数对照）；`rt_print_str` 与按需
   生成的 `__print_bits{N}_{s|u}` 由 `LowToLlvm` 直接生成，另有 `rt_fabs`、`rt_put_ascii`、
   `rt_print_bool`/`rt_print_tribool`/`rt_print_i32`/`rt_print_i64`/`rt_print_char` 与 f64
   打印（`lm_f64_g6`）以 `@runtime` 协议函数写在 `resources/runtime/rt_*.lm`——
   均不在 `rt.c` 中定义。
5. `rt.c` 的实现（trap 语义、retain/release 平衡）；若运行时函数已由 `LowToLlvm` 生成，
   则改在那里维护。

需要编译期可用的内建另要在 `CoreEval` 的 `builtinEvalHandlers` 表加处理器
（当前覆盖 len/abs/min/max、concat/slice/substr/find/contains、starts_with/ends_with、
upper/lower/trim、chr/codepoint/is_ascii、str），否则 def 内调用以
「def 求值不支持内建 X」点名拒绝。

## 范围边界（已定案，改动需另行决策）

- 变体载荷：数值标量（任意宽度）、`bool`、`tribool`、`char`、不透明外部类型与裸地址 `*T`（后两者按指针宽度整值占 MIXED 的一个槽），以及对象（string/数组/struct/variant/闭包）；
- ffi struct、`name`、`Result` 载荷点名拒绝。
- **flat variant（无载荷纯值）作载荷/字段/数组元素时按标量嵌入**：值即 i32 tag，走 record i32 槽 / flat struct 标量槽 / 标量数组，不进 MIXED 对象掩码，无 rc 动作（深比较 memcmp 天然正确）。
- `name`/`Result`/mark 字段：Check 点名拒绝（字段域尚未实现）。
- 浮点、ffi struct 与任意宽度整数可作普通 struct 标量字段；
- 泛型 struct 实例化接受数值类型、`char`、`bool` 与对象字段（ffi struct、`name`、`Result` 暂不接受）。
- 数组元素域与变体载荷域同源（`isArrayElemAllowed`）：数值标量、`bool`、`char` 与对象；ffi struct 不作为元素。flat variant 按标量元素处理。
- 移位量 ≥ 位宽为底层 poison；`u64` 打印已走按需生成的 `__print_bits64_u`，不再受 i63 精度限制。
- 闭包与闭包载荷的 `==` 是身份比较。
- `CoreEval`（def 求值）值域：**任意宽度整数（BigInteger）**、浮点、bool、char、string、
  数组；字符串 len/下标按码点序，与运行时一致。

## 值对象 per-use-site 堆表示优化（设计分析）

**问题**：值 struct（普通 struct）当前统一以 rt 对象表示（引用计数；payload 按
`isObjSema` 类型级分 MIXED/BLOB）。用户提出：若**身份对象**保持统一运行时对象结构，
值对象能否按**每处使用需求**优化堆上表示——即同一值类型在不同使用点可有不同表示，
由编译期静态选择而非运行时统一。

**现状基础（已存在，可复用）**：
- `flatStructs`/`flatVariants`（F3）：flat variant 已按标量嵌入（非 rt 对象）；
- `flatFuns`（Versionize F3 v1）：同签名函数按调用上下文分裂 flat 版本（struct 参数
  拆字段传递）——**per-use-site 表示选择的雏形已存在于函数边界**；
- `isObjSema` 是表示决策的唯一落点（rc/掩码/MIXED vs record），改判定须同步
  variantMixed/flatVariants/数组元素域等全部消费点（文档前述）。

**per-use-site 优化空间**：不逃逸的值 struct 可免堆对象化（栈上/inline），逃逸处物化。
三档方案：

| 档 | 内容 | 成本 | 收益 | 风险 |
|---|---|---|---|---|
| A 逃逸分析 + 免装箱 | 值 struct 构造后不逃逸（未存盒/未返回/未入数组/未捕获）即栈上平铺，免 `rt_new_record`/rc | 逃逸分析 pass（点集传播）+ 下降适配 | 中等：常见临时值免堆分配 | 需证明不逃逸；别名纪律（值拷贝）保证安全 |
| B 使用点 ABI 表示 | 同一 struct 在不同调用点按需 flat/boxed 传递（承接 flatFuns 扩展到更广） | 调用点适配（拆/装字段）+ 代价模型 | 高：热路径免装箱 | 需 F4 代价模型扩展 |
| C 运行时多表示 | 对象带表示标签，读写分派 | 低（现有 MIXED 掩码机制扩展） | 低：运行时仍黑盒 | 违背"减少运行时黑盒"目标 |

**推荐路线**：档 A（逃逸分析免装箱）契合"减少运行时黑盒"——把"是否堆对象化"从
运行时默认提升为编译期证明。`flatFuns` 提供调用边界先例，`isObjSema` 是改造落点
（免装箱形态的 struct 不再走引用语义路径）。实现分两步：逃逸分析 pass（栈化值 struct
判定）→ 下降适配（构造/字段访问/深比较/释放按免装箱形态）。测试沿用行为基线
（`MemorySafetyBaselineTest`）+ 新增免装箱 IR 断言（无 `rt_new_record`/`rt_release`）。

**实现状态**：`EscapeAnalysis` pass（`src/core/passes/EscapeAnalysis.kt`）已挂载管线
（`Monomorphize` 之后）。它为每个以 `val` 绑定的值 struct 构造点判定是否逃逸：
名字出现在 mut 盒构造值、数组/Map 元素、调用与分派调用实参、`Result` 构造实参、struct 字段值、
赋值右侧、失败值、返回值、块尾值或 lambda 捕获中即判逃逸，`val q = p` 的别名链传递逃逸，
同名绑定带 `var` 声明也判逃逸。不逃逸的构造点按 payload 大小分层：估算不超过 64 字节的
记为栈上候选并写入 `CoreProgram.stackPlaced`，更大的记为堆上。

**逃逸分析结果的消费**：`stackPlaced` 由 `Stackify` 读取，是带对象字段的值 struct（MIXED 记录）
与 identity struct 进入栈化候选的必要条件。决定能否栈化的依据是 `Stackify` 的使用白名单：
MIXED 记录只允许字段读、纯丢弃与 `Val` 转名；`==`/`!=` 走 rt 深比较，需要真实的对象头，
按逃逸处理。**所有栈化形态都没有对象头（也没有伪头）**：槽是入口块的 `alloca`，纯标量
struct 为 `[字段]`，MIXED 记录为 `[字段]`（无 16B Obj 头、无 8B 掩码头，字段偏移整体前移 8），
variant 为 `[tag, payload...]`，消除后的 `mut[T]` 盒为 `[T]`，栈闭包为 `[fn, env, drop]`，
flat 版本参数槽同样是 `[字段]`；槽即对象本体，字段地址从槽基址 0 起按无头布局计算。
MIXED 记录登记为不透明句柄，对象字段读/写按无头固定偏移内联（读 GEP + load；
写 load 旧值 + retain 新值 + store + release 旧值），COW 仍走 `rt_cow_slot_raw`；对象字段的所有权与堆记录逐条对应——
借用的字段值 retain 一份由记录接管，owned 的字段值直接转移；释放时机与堆记录被 release 的
时机相同，即记录所属的词法帧的每条出口路径（块尾、`break`、`continue`、`return`、`fail`）上
逐字段 `rt_release` 一次，记录本体不释放。

非逃逸且不超过小对象阈值的 identity struct 也可栈化（只允许字段读写、`same`、纯丢弃、
`Val` 转名与传给有无头版本的被调，不做单逃逸装箱；别名共享同一无头栈槽）。**所有相关函数
都会生成不需要对象头的版本**：`IdentityRawAnalysis` 为 identity struct 参数与 fun 闭包参数
计算无头安全集（字段读写/`same`/丢弃/Val 转名/转发给另一个无头候选；fun 参数另允许帧内
同步间接调用），`Versionize` 按调用点实际出现的无头实参集合为被调生成对应的 `f$raw` 版本
（同一函数多个无头参数子集各一个版本），`CoreToLow` 把 raw 参数按裸指针传入并在体内走
无头字段偏移与闭包拆解（闭包 fn/env 按固定偏移内联 load）；调用点只在实参确实是
无头句柄时选择匹配的 `f$raw` 版本，普通堆对象调用仍走原版。`var` 绑定、逃逸的 identity
struct、超过阈值的记录与任何逃逸形态仍生成带标准 Obj 头的 rt 堆对象。档 A 的其余部分
（逃逸处物化、按使用点拆装字段）未实施。
覆盖测试：`test/core/EscapeAnalysisTest.kt`（分析集合的判定）、
`test/core/StackMixedRecordTest.kt`（判定与标记、每条出口路径的字段释放计数、开关两态、
`@mem("local")`）、`test/core/StackIdentityTest.kt`（非逃逸 identity 无头栈槽、无头内联访问、
`f$raw` 版本与逃逸回堆）、`test/core/StackLambdaTest.kt`（栈闭包无头布局与无头转发链）、
`test/regression/StackifyDiffTest.kt` 的 `mixed-record`、`mixed-record-loop`、
`identity-local` 与 `identity-mixed-local`。

**未选择方案**：

- 栈上 MIXED 记录写入盒内槽：`box[].x = e` 中 `e` 是带对象字段的值 struct 时，写回盒内
  需要把栈上记录物化成 rt 对象并逐字段 retain。
  路线 A：在写回点装箱，同全标量记录的单逃逸装箱（`boxStackSlot`），对象字段各 retain 一份；
  路线 B：维持现状，赋值右侧的名字按逃逸处理，记录留在堆上（当前行为）。
