# 函数版本化与上下文敏感 ABI

**当前状态：部分实现。** flat 版本、无头版本（`f$raw`）、常量版本与边界可信版本已实现
（`Versionize` 决策 + `CoreToLow` 执行，契约由 `CoreVerifier` 验证）；uniq 并轨与代价模型驱动
的版本预算调度未实施。**unique 版本家族（未实施）**：`inout`
形参的写在被调内按值域语义发 `rt_cow`——调用方唯一时 rt 内部直通
（仅不透明调用开销），共享时是语义必需物；彻底消除需要把调用点的唯一性
证明传进被调（unique 版本 + 实参引用转移），与 flat/raw/const/trusted 并列
的候选（`test/regression/RcDumbCodeTest.kt` 锁现状语义：局部唯一写已跳过、共享写
保留、var 穿写行为正确）。`@mem` 契约对版本化的约束（L1 强制 flat、L2 约束
驱动 flat）见 [mem.md](mem.md)；栈化（版本的实参侧前提）见
`src/core/passes/Stackify.kt`。

## 1. 范围

本文回答两个问题：

1. **版本的种类与触发**——同一个函数按调用上下文分裂出哪些 ABI 形态，
   各自的候选条件与语义等价性来源；
2. **分派机制**——调用点如何绑定到版本、CoreVerifier 如何守住标记的
   单一事实源。

核心原则：**决策在 Core 层（`Versionize` pass，标记型——不改树结构），
执行在 Low 层（`CoreToLow` 产生版本函数），等价性由构造保证**。原版
函数恒保留（不匹配任何版本的调用点/递归边走原版）。

## 2. flat 版本（已实现）

struct 参数按字段拆标量传递——**装箱点变分派点**。

- 候选（收益驱动）：可拆全标量 struct 参数（≤4 字段、非
  identity/ffi），**多聚合全拆**——每个聚合位独立满足候选条件，签名
  膨胀由每聚合 ≤4 字段控制；其余参数全标量全 Val；该参数使用画像 ⊆
  {FIELD_READ, DROPPED}（`CallFacts`）；存在任一可拆位实参为栈化名的
  调用点（消除该位的 escapeBox 装箱是硬收益；其余位的"读字段传值"
  与原版"传句柄 + 被调内读字段"成本持平）；函数体无 lambda、非 ffi、
  非编译器生成名；
- 执行：`f$flat` 的签名按字段展开，prologue 把字段参数组装成 struct
  的栈化栈槽（P1a/P2 机制整体复用），**体下降零改写**——等价性来源
  是字段值拷贝；
- `@mem("stack")`（L1）：签名强制 flat 是唯一 ABI 形态，多聚合参数全拆，
  所有调用点（任意实参形态）分派（见 mem.md §3）。

## 3. 无头版本（f$raw，已实现）

栈化的 identity struct 与 fun 闭包没有对象头；把它们借给用户函数时，被调必须有
不需要对象头的版本——**参数是裸 payload/闭包指针，体内字段偏移从 0 起，槽访问与
闭包拆解走 `rt_slot_obj_raw`/`rt_set_slot_obj_raw`/`rt_cow_slot_raw`/
`rt_closure_fn_raw`/`rt_closure_env_raw`**。

- 候选（纯读安全集，`IdentityRawAnalysis`）：identity struct 参数允许字段读/写、
  `same`、纯丢弃、`Val` 转名、转发给另一个无头候选的对应参数；fun 参数允许
  当前帧同步间接调用（callee 位）、纯丢弃、`Val` 转名、转发给另一个无头候选
  的 fun 参数位；禁止返回/存储/捕获/`var`/其它使用。函数内可同时有多个无头
  参数位；不安全参数位逐轮从不动点剔除，其调用点随之按逃逸处理；
- 决策（`Versionize.decideRaw`）：从各函数内传给安全无头参数位的栈化名种子
  出发，沿已选 `f$raw` 版本的 raw 参数（含 `Val` 别名）传播；按调用点实际出现
  的无头实参集合生成版本（同一函数的不同无头参数子集各一个版本），普通堆对象
  调用不产生版本、仍走原版；
- 执行（`CoreToLow`）：`CoreProgram.rawFuns` 记录函数名 → `RawVersion` 列表；
  每个版本的 raw 参数签名换成 opaque 指针，`runRaw` 把对应绑定标成无头；体内
  字段访问、MIXED 槽读写/COW、闭包拆解与调用点分派全部按无头通道下降；
- 分派：`lowerNamedCall` 根据实参中哪些无头类型位确实拿到无头句柄，匹配
  `indices` 完全相同的 `f$raw` 版本；无头实参集合与任何版本不匹配是编译期错误
  （判定与执行必须同源）。

## 4. 边界可信版本（已实现）

调用方长度事实的被调免检查版本：实参是 `array(k)` 构造且被调该
（数组）参数位的**下标全部可证 < k** 时，生成 `f$trusted` 版本——
消除跨函数的冗余边界检查（调用方知道长度、被调却每次带检查）。

- 候选（决策侧，纯读）：被调有数组参数位；调用方**长度事实流**
  （`LenFlow`，结构化的前向数据流——见 §4.1）把实参名追
 到 `array(k)` 构造（bind/assign/转名链；不可证 → 无事实）；
  **在函数体副本上**跑 `BoundsProve.proveWith`（带入 `参数名 → k`
  的长度事实——常量下标、UpToConst 循环由此可证），该参数全部下标
  proven 才生成；
- 执行（同 ABI 签名）：版本函数体是副本（Index 节点的 boundsProven
  已置位，`TrustedCopy` 搬运标记并改指 fresh frameId——退出目标
  同步重写）；调用点实参照常传，分派到 `f$trusted` 后下标免检查
  （内联 GEP）；
- 等价性由构造保证：下标在编译期已证 < k，运行期检查是同一命题的
  重言式；不可证（如 `xs[5]` 配 `array(2)`）不生成版本，运行期
  检查照常 trap——安全边界由“全部可证”判据守住。

与 flat/无头/常量版本同属“一函数一套版本机制”，四者互斥（v1 不叠加）。

另一条进入判定的前提来自 `@checked` 函数的 `@requires` 前置条件：
`Versionize.requiresRanges` 在注入了版本化长度事实（数组参数 → 调用方实参的 `k`）
的环境里逐条收窄前置条件，两端有限的区间作为参数区间前提传给
`BoundsProve.proveWith`（如 `@requires(i < len(xs))` 收出 `i` 的下标区间）；
运行时的入口检查验证前置条件，前提成立的路径上免检查由此成立。可信副本取自
`CheckedArithmetic` 重写之后的函数体（它在管线里先于 `Versionize`），溢出检查与
入口验证随体继承。见 [Checked Arithmetic](checked-arithmetic.md) §4。

**候选排除：函数体含 lambda 不生成 trusted 版本**——判定载体是函数体
副本（`TrustedCopy` 逐节点拷贝），lambda 的 frameId（NL 帧标识、CoreVerifier
的 `core-unique-lambda-frame` 不变量）原样保留会撞帧 id 重复（ICE）；remap
牵连 NL 连线（`nlInfo`/`lambdaForward` 均按 frameId 索引），v1 排除（与
flat 的“函数体无 lambda”同纪律）。

### 4.1 长度事实流：合流不误证（流安全）

顺序遍历快照会误证（早期实现的真实漏洞，全部以"免检越界"收尾，
`test/regression/TrustedFlowSafetyTest.kt` 锁定）：分支合流点保留**后遍历分支**
的长度、循环回边被忽略（第二轮迭代用首轮的事实）、分支内**影子绑定**
（`if c { var xs = array(9) }`——外层 xs 不受影响）的事实泄漏出作用域、
inout 重绑后事实未失效（实测 `rebind(xs)` 传播到调用方）。

`LenFlow` 的纪律（Core 是结构化控制流，不需要 CFG）：

| 构造 | 处理 |
|---|---|
| bind/assign 到 `array(k)`、名字转名 | 事实来源（下标/字段写不动长度） |
| if/else-if 链、match 臂、作用域/块出口 | **交集**合并：同名同值才留（两分支 4/2 → 失效；影子绑定出口与入口取交集，不泄漏） |
| while/for 循环 | 头状态取 entry∩体出∩步进 的**不动点**；调用点记录用收敛后的状态（不动点轮次静默记录） |
| 循环体内 break/continue | 退出状态整体失效（中间态无法静态合并，v1 保守；循环内调用仍正常记录） |
| 实参名位于被调 **`inout` 形参**位 | 该名字事实失效；未解析被调（跨模块）/分发调用 → 全部名字实参失效；内置调用（print/len/array…）全 Val 不失效 |
| lambda 体 | **独立根**（空事实进场）：捕获只读（lambda 只能捕获 val 绑定），外层事实在闭包调用时未必成立 |
| for 循环变量 | 体内遮蔽同名外层绑定（该名字无事实） |

不可证 = 不生成 = 安全；收益侧只损失少见形态（交集保留事实仍覆盖
直码、循环不变构造与两分支同长）。

## 5. 常量版本（已实现）

调用点实参是标量字面量（`CallFacts.ArgForm.CONST`）→ 按值生成
`f$const<k>` 版本——**实参位从 ABI 中删除，常量固化进被调 prologue**。

- 候选：实参是整数/浮点/bool/char 字面量（字符串与零值排除——rc 与
  未初始化语义不被标量 beta 归约覆盖），参数类型标量非 Unit，全 Val
  参数；非 ffi、非 `@mem`、不在 flat 计划内（**与 flat 互斥**——一个
  函数一套版本机制）；
- 参数位挑选：不同值种类数最少的位（同值合并收益最大），平局取序前；
- 执行：`f$const<k>` 的签名删常量参数位（调用点跳过该实参——省
  ABI），版本 prologue 把常量直存参数槽——**体内引用零改写**，常量
  折叠由 SROA 在 LLVM 层传播；等价性来源是常量进参数槽 = 实参进参数槽
  （beta 归约的降层形态）；
- 递归边：版本体内的自调用照常匹配版本（实参恒为常量时整条递归链
  走版本；否则走原版）。

## 6. 版本预算（F4 代价模型第一块）

每函数的常量版本数有硬上限（`CONST_VERSION_BUDGET = 2`）：同参数位
值种类超限截断，超出预算的调用点走原版。这是版本爆炸的防线，也是
F4 代价模型的第一块——后续把硬上限换成热度驱动的调度（调用点计数、
循环深度加权）时，预算语义保持"截断保序"不变。

## 7. 契约与验证

`CoreVerifier` 对版本标记执行单一事实源断言（判定器纯读，标记是判定
集的落地副本）：

| 违反形态 | 不变量名 | 诊断 |
|---|---|---|
| `stackSlot` 标记越出逃逸白名单 | `core-stackslot-local` | 栈化绑定的使用越出逃逸白名单 |
| `constCallee` 标记不在判定集/版本序号漂移 | `core-const-callee-local` | 常量版本调用点不在 Versionize 判定集内 |
| `trustedCallee` 标记不在判定集内 | `core-trusted-callee-local` | 边界可信调用点不在 Versionize 判定集内（实参非 array(k) 或下标不可证） |

差分测试（开关两态行为一致）锁定等价性：栈化用
`lang.opt.stackify=false`（`test/regression/StackifyDiffTest.kt`），常量/无头/可信
版本用 `lang.opt.constver=false`（关整个 Versionize——flat/无头/常量/可信四家族，
`test/core/ConstVersionTest.kt`、`test/regression/TrustedVersionTest.kt` 与
`test/regression/TrustedFlowSafetyTest.kt` 的差分组；关闭时栈化也不依赖无头版本，
identity/闭包传参按逃逸处理）。

## 8. 未选择方案

1. **常量参数保留在版本签名中**（传值但被调忽略）：拒绝了——ABI
   不收缩，传参成本照付，版本只剩体内折叠收益；删除参数位才是
   "上下文敏感 ABI"的完整含义。
2. **多参数位同时常量化**（版本 = 参数位组合）：暂缓——组合爆炸
   （位 × 值的笛卡尔积），v1 只挑一个位；待热度数据支撑预算调度后
   再开组合。
3. **常量版本与 flat 版本叠加**（同一函数既有拆字段又有常量特化）：
   暂缓——机制正交但计划纠缠（版本名/分派优先序/预算共享），留待
   F4 代价模型统一调度。
