# Core AST 与去糖

**当前状态：已实现。** lambda 下降与 CFG 阶段处理处于未实施状态，见文末「未实施下降路径」。

## 目标

在 surface AST 和后端之间增加一层独立的核心 AST，避免后端直接理解全部源语言语法，同时保持现有用户诊断不变。

当前采用分阶段方案：先把函数体从 surface AST 中分离出来，去掉纯表达式包装，并让 LLVM 后端只消费由 Core 下降得到的 Low AST。
`for`、`if` 表达式、`match`、`or` / `fail` 已经完成下降，lambda 仍是 Core 中保留的高层节点，下降阶段见 §未实施下降路径。

## 流程

当前编译路径：

```text
Source
  -> Parse（surface AST）
  -> Check（名字、类型、效果、lambda 捕获/逃逸、别名规则）
  -> Layout（surface，类型/声明级信息）
  -> Desugar（保留符号/类型/声明级信息；def 常量合成为零参 def 函数 def.const.<名>；struct/mark 静态成员常量 `val A.a` 合成为 def.const.<owner>.<成员>）
  -> CoreEval（def 的编译期求值：def 函数调用点与 def 常量引用点解释执行并替换为字面量；失败转诊断，定义即求值；详见下文）
  -> LowerFor（for -> while + 显式索引；循环体的递增放进 CoreWhileStmt.step，供 continue 跳转）
  -> BoundsProve（归纳循环的 len/常量事实追踪 + 分支守卫 `i < len(a)` + Check/ValueFlow 区间接入，给可证在界的下标置 boundsProven；标记型 pass）
  -> Anf（let 规范化 / 值流显式化）
  -> LowerIf（if 表达式 -> MultiBranch + 临时变量）
  -> FlattenBranches（嵌套 MultiBranch -> 扁平 MultiBranch）
  -> LowerMatch（match -> CoreMultiBranch）
  -> LowerCatch（or / fail -> tag 检查 + CoreMultiBranch + CoreExitStmt(Fail)）
  -> Monomorphize（泛型模板 -> 实例体：深拷贝、类型替换、身份分派解析）
  -> RecastOptimize（构建期已证明的内建等价规则，见 docs/recast.md）
  -> DivisionByZeroGuard（全部函数的整数除法/取模：除数为 0 即 trap，rt: division by zero；
     须在 CheckedArithmetic 之前——它的乘法溢出检测用自带短路保护的回除）
  -> CheckedArithmetic（@checked 局部值域与数组下标证明及检查消除，见 docs/checked-arithmetic.md）
  -> FfiPermissionCheck（ffi 调用点的 @notAlias 实参按 AliasFlow 别名组检查，见 docs/pointer-safety.md §3.2）
  -> FieldWriteFusion（盒内值元素续写的三语句下降产物融合为单字段写）
  -> EscapeAnalysis（值 struct 构造点的逃逸判定与小对象分层，结果写入 CoreProgram.stackPlaced；Stackify 据此放行带对象字段 struct 与 identity struct 的无头栈化）
  -> Stackify / CallGraph / StackifyLambda / Versionize（栈化决策、调用事实、版本化决策（含 identity/fun 无头版本 f$raw）；形态保持 Monomorphic）
  -> MemoryFlow（盒初始化数据流验证，见 docs/pointer-safety.md §3.1）
  -> SlotResolve / NoHeap（绑定身份、@mem 契约验证）
  -> CoreLastUse（Core 上的末次使用分析）
  -> CoreFailOrder（Core 上的失败回滚分析）
  -> CoreUniq（Core 上的唯一性数据流分析；输出边界验证最终 Analyzed）
  -> CoreToLow -> LowCheck -> LowToLlvm（LLVM IR）
```

从 `LowerFor` 到 `CoreUniq` 的步骤由 `CorePipeline` 统一驱动。
每个 pass 声明输入/输出 `CoreForm`，`CorePassRunner` 在 pass 前后运行 `CoreVerifier`，并检查相邻 pass 的输出形态与下一 pass 的输入形态完全一致。
因此“某 pass 之后允许出现什么节点”现在是可执行契约，而不是只存在于注释中的顺序约定。

## 当前去糖边界

`src/standard/lowering/CoreEval.kt` 实现 def 的编译期求值。

位置在 Desugar 之后、结构下降（LowerIf/LowerMatch 等）之前——糖已脱而 If/Match 等结构还在原位，是解释的最佳形态。

解释器的值域是**任意宽度整数（BigInteger 承载）**、**带格式的 IEEE 位模式浮点（`IeeeValue`）**、bool、char 加 string 与数组（只读值语义，无所有权）。
浮点覆盖 f16/f32/f64/f128、次正规数、NaN、Inf 与 signed zero；有限四则先按精确有理数计算，再按源格式逐操作舍入，不经过宿主 `Double`。

`int` / `sint` / `uint` 由独立的阶段整数值承载：算术不回绕，`uint` 每次产生结果时检查非负。
`as/to` 物化在实际编译期值已知后执行；`as` 先检查目标域，`to` 才回绕。
`&&` / `||` 在解释器内短路，右侧只在需要时求值。

def 的纯度（val 参数、只调 def 与内建纯函数、无 act 副作）由 Check 保证，所有权机制完全不参与。

语句支持绑定/赋值/表达式/return/if（语句与表达式位）/while 与 for-in（含 break/continue 与 step，循环上限 10 万轮）。
for-in 覆盖 range 计数、数组元素序、string 标量序三种形态。

match 支持 int/bool/char 字面量、范围、or 与通配。

表达式支持算术/位/移位/比较/逻辑/cast（整数按类型宽度回绕；浮点按格式舍入、浮→整向零截断并饱和，均与运行时一致）、字符串拼接/比较、数组构造/下标/len。
以及一张**内建纯函数表**：
len/abs/min/max、concat/slice、substr/find/contains/starts_with/ends_with/upper/lower/trim、chr/codepoint/is_ascii、str。
逐个与 rt 语义对齐（字符串内建按 Unicode 标量计数：`len`、`s[i]`、`substr` 的 `start`/`len` 同律，`find` 返回标量序；越界/代理区/非法 UTF-8 等障碍在 def 域点名而非 trap）。

lambda/fail/变体模式等不在 def 求值域，诊断消息为「暂不支持」。

def 定义即求值（eager）：未被引用的 def 常量错误（如编译期除零）同样暴露。

求值失败（除零、递归超 64 层、非常量名字、值域障碍）按 `文件:行:列: 未实现: def 编译期求值失败: ...` 报告并中止——不做部分折叠。

双模式：实参全为编译期常量的调用折叠为字面量；含运行时值的调用点保留，按引用闭包（含 def 调 def 链）保留的 def 照常发射，只被编译期消费的 def 从 functions 删除。

签名含 `int/sint/uint` 的 def 不进入双模式：其实参无法求值时是源码诊断，定义体仅在实际调用时解释，函数最终无条件删除。
CoreEval 结束后递归扫描表达式、函数签名、函数值引用及导出/链接期常量；任何阶段类型或编译期专用函数残留都在进入 native/JVM 后端前转为诊断，不依赖 `-Xverify`。

`src/core/passes/Monomorphize.kt` 在 LowerCatch 之后、Core 分析之前展开泛型：按调用点收集实例化键，深拷贝模板函数体并替换类型参数（对象域共享同一 `Obj` 特化体，标量域逐类型生成）。
分别重映射函数帧与 lambda 帧、同步改写 lambda 的词法退出目标，解析契约身份分派并生成修饰名；
名字节点的符号类型一并替换（局部 / 参数 / 内建符号——LowerFor 为泛型数组上的 `for x in xs`
合成的 `len` 调用带模板类型的内建符号，不替换则实例体的符号仍含类型变量）。
模板本身从最终 program 删除。

泛型实例化遵循以下边界规则：

- 模板体中的嵌套调用按目标模板的形参结构推导类型变量；类型变量可以嵌在数组、`Result`、函数、指针等复合类型中。外层模板的变量只替换实参和实际返回类型，不会误套到目标模板自己的同名变量上。
- 实例化先登记同键签名占位，再复制函数体；递归泛型调用会命中占位，不会再次实例化同一键而无限展开。
- 调用点保留完整的源级签名与实参，包括 mark 参数。
- Core 实例体和 Low 调用按同一规则擦除运行时 mark 参数。
- 类型变量本身绑定为 mark 时，也会在实例边界被擦除；若实例返回类型本身也是 mark，则同样不生成运行时返回槽。
- `CoreFunction.sourceParams` 保留源级形参位置，`params` 只保存运行时形参。
- LastUse / FailOrder / Uniq 必须先经统一投影把源级实参对齐到运行时形参，不能直接复用同一数组下标。
- 投影漂移由 verifier 以 `core-call-arg-projection` 不变量拒绝。
- 泛型约束的需求集元数据保留到单态化阶段；模板层绑定仍含 `Var` 时不提前判定，具体类型确定后重新校验实现集是否覆盖需求集。若当前模板把类型变量传给受约束的泛型参数，需求会沿模板调用传递，避免经外层泛型包装绕过约束。
- 未受约束的对象域实例在运行时使用 `AnyObj`，但调用表达式的结果类型仍恢复为调用点的具体对象类型；实例符号的运行时签名与调用点类型视图各自明确。

调用点使用实例的具体参数类型、参数种类与 `T or E` 的 `immediate` 契约；实例体同样接受 LastUse / FailOrder / Uniq 及最终 `Analyzed` 检查。

`src/standard/lowering/Desugar.kt` 当前做以下转换：

- `GroupExpr` -> 内部表达式
- `WrapExpr` -> 内部表达式（类型检查已经完成，运行时无需额外节点）
- 函数体从 surface `Block` 转成 `CoreBlock`
- surface `if` 语句直接转成 `CoreMultiBranch`，Core 中不再存在独立的 `CoreIfStmt`
- 顶层函数声明、struct/variant/const/mark 声明继续复用 surface 声明和类型节点
- lambda 的颜色、返回类型和函数类型复制到 `CoreLambdaExpr`；捕获转成显式 `CoreCapture`，并分配稳定 `frameId`，同时记录 `exitTarget` 和 `inlinePolicy`
- `CoreFunction.immediate` 保留 `T or E` 必须立即处理与可存储普通 `Result` 的区别，不能只从擦平后的 `SemaType.Or` 反推
- `assert cond` 下降为 `CoreMultiBranch`：条件为真的一臂为空，另一臂是 `CoreTrapExpr("assertion failed")`；后端把它生成为 trap
- `while cond invariant(inv) { … }` 把 `inv` 存入 `CoreWhileStmt.invariant`，并在循环体顶部插入同一条 `assert`；`@checked` 上下文里归纳验证通过后，`CheckedArithmetic` 删除这条断言
- 盒内值元素的续写（`box[].x = e`）下降为读改写三语句：`val t = box[]`、`t.x = e`、`box[] = t`（临时名形如 `<rw@…>`，Check 已置 `readModifyWrite`）；其后的 `FieldWriteFusion` 把这三语句融合为单字段写
- 作用域内从未被写入（无赋值 / 无 `inout` 实参 / 无 `pin`）的普通 `var` 绑定由 Check 标记 `effectivelyVal`，Desugar 降级为 `BindKind.Val`，让 `Stackify` / `StackifyLambda` / `BoundsProve` / `NoHeap` 直接受益
- Check/ValueFlow 证明的整数半开区间 `[lo, hi)` 经 `provenRange` / `indexRange` / `startRange` / `endRange` 透传到 Core（`LowerFor` 与 `Monomorphize` 同步保留），由 `BoundsProve`（含 `Versionize` F3-D 可信版本判定）消费以消除定长数组、`array(k)`、数组字面量及非负起点归纳循环的边界检查（循环/分支/下标子式重绑与 `inout` 实参均保守失效）

`src/core/passes/LowerFor.kt` 把 `for` 下降成 `CoreScopeStmt` + `CoreWhileStmt`：

- 范围循环：求值一次起止值，循环变量自增。
- for-in：求值一次迭代对象和长度，用下标读取元素。
- 循环变量和临时值放在 `CoreScopeStmt` 中，不会泄漏到外层作用域。

`src/core/passes/Anf.kt` 做 A-normal form / let 规范化：把函数调用实参、二元/一元运算数、字段/下标基址都拆成显式临时绑定，让求值顺序和值流可见。
`&&` / `||` 的右侧保持条件求值，`while` 条件每轮重新求值，不会被错误地提升到循环外。

`src/core/passes/LowerIf.kt` 把表达式形式的 `if` 下降成 `CoreZeroExpr` 初始化 + `CoreMultiBranch`，并在分支尾部写入临时变量。
最终 `Analyzed` 契约会拒绝残留的 `CoreIfExpr`。

`src/standard/lowering/Desugar.kt` / `src/core/passes/LowerIf.kt` 直接生成 `CoreMultiBranch`。
`src/core/passes/FlattenBranches.kt` 只负责把嵌套的多分支链合并成扁平的 `CoreMultiBranch`：

```kotlin
data class CoreBranch(val cond: CoreExpr, val block: CoreBlock, val span: Span)
data class CoreMultiBranch(val branches: List<CoreBranch>, val elseBlock: CoreBlock?, val span: Span)
```

`match` 也下降成同一个节点；`CoreToLow` 按分支顺序生成 `LowCondBr` 链（表 enum 列访问已用 `LowSwitch`，match 的 tag 链仍是 `br` 链）。
Core 中不再有独立的 `CoreIfStmt` 节点。

`src/core/passes/LowerMatch.kt` 把 `match` 下降成 `CoreMultiBranch`：

- 新增 `CoreTagExpr` / `CorePayloadExpr` 表示 tag 和载荷读取；只有存在 tag 模式时才生成 tag 临时变量。
- scrutinee 放在 `CoreScopeStmt` 中，退出时释放。
- 模式绑定使用 `owned=false` 的借用绑定，避免重复释放；`CoreLastUse` 不会把借用绑定或其源标记为 move。
- 每个 arm 变成一条 `CoreBranch`：条件是对 tag 的比较，块内先做模式绑定，再写入结果临时变量。
- 链闭合取 Check 的穷尽性判定（`CoreMatchExpr.exhaustive`：末臂无守卫，且到此已覆盖 scrutinee
  的全部静态可能性）。闭合时末臂条件恒真、落空边是常量假边——全臂发散的 match 之后是静态死路。
  判定只有 Check 一处（它看得到值的来源），下降层不重复推导。
- 最终 `Analyzed` 契约会拒绝残留的 `CoreMatchExpr`。

`src/core/passes/LowerCatch.kt` 把 `or` / `fail` 下降成显式 Result 检查：

- `left or right` 先生成带作用域的 scrutinee 临时变量，再用 `CoreTagExpr` 判断 err tag，err 分支执行右侧或失败，ok 分支把成功载荷写入结果临时变量。
- `or right` 的隐式错误绑定 `e` 是 `owned=false` 的借用绑定；`or fail` 直接把左侧错误载荷交给 `CoreExitStmt(Fail)`，失败出口在 emitter 中统一处理局部返回和非局部帧。
- `f() or g()` 的结果仍是 Result：ok 分支保留左侧 Result 的完整所有权，不拆出成功载荷。
- `fail` 从表达式下降成带目标帧的 `CoreExitStmt(Fail)`；普通 `fail e`、ANF 产生的失败临时绑定以及 `return fail e` 都会在最终 Core 中变成失败出口。
- 最终 `Analyzed` 契约会拒绝残留的 `CoreCatchExpr` / `CoreFailExpr`。
- `return` / `leave` / `fail` 已统一为带 `CoreFrame` 的 `CoreExitStmt`，退出目标由符号帧标识；跨 lambda 的 `break` / `continue` 同样走 `CoreExitStmt`（目标是 `CoreFrame.Loop(loopId)`，效果 `Break` / `Continue`，循环由程序内唯一的 `CoreWhileStmt.loopId` 标识——Desugar 按函数体重编号 Check 的循环 id，预导入与用户程序各自编号也不撞号），局部的仍是 `CoreBreakStmt` / `CoreContinueStmt`。
- `Return` / `Leave` 的区分已并入该表示；更完整的分层说明见 [编译器分层](compiler-layers.md)。

`src/core/passes/CoreOwnership.kt` 承载全部三个分析（各投影的实现分别在 `CoreOwnershipLastUse.kt`、`CoreOwnershipFailOrder.kt`、`CoreOwnershipUniq.kt`）：

- `analyzeLastUse()`（管线步骤 `CoreLastUse`）执行末次使用分析，把 move 位点写到 `CoreNameExpr.move`。
- `failPlansOf()`（管线步骤 `CoreFailOrder`）执行失败回滚分析，填充 `CoreFunction.failPlanViolation`。
- `analyzeUniq()`（管线步骤 `CoreUniq`）最后执行唯一性数据流分析，填充 `CoreFunction.normal` / `unique` 的 `skip` 和 `uniqueCalls`。

三个分析统一使用“源级实参 → 运行时形参”的投影，mark 实参不会造成后续形参错位。

每个函数另带 `CoreAnalysisState`，显式记录 LastUse / FailOrder / Uniq 是否完成；默认空分析集只表示“没有优化点”，不再兼作“尚未执行”。

FailOrder / Uniq 的结果缺项或多余项都会转换为稳定不变量名的 `InternalCompilerError`。

`CoreBlockExpr` 由条件求值承载（`&&` / `||` 右侧、`while` 条件等）；lambda 是高层 Core 节点。
lambda 下降与 CFG 阶段处理这两个节点，`CoreBlockExpr` 在该阶段结束时移除。

## Core 形态契约与 verifier

`src/core/pipeline/CoreForm.kt` 描述 Core 层内逐步收紧的正常形态：

```text
Surface -> ForLowered -> Anf -> IfLowered -> FlatBranches
        -> MatchLowered -> Structured -> Monomorphic -> Analyzed
```

这些形态不引入新的 AST 节点类型，而是在同一棵 `CoreProgram` 上声明约束：

- `CoreFeature` 表示形态不得再出现的语言级结构，如 `FOR`、`IF_EXPR`、`MATCH`、`CATCH`、`FAIL`。
- `CoreProperty` 表示形态必须已经满足的结构性质，如 `ANF`、`FLAT_BRANCHES`、`MONOMORPHIC`、`ANALYZED`。

`src/core/pipeline/CoreVerifier.kt` 是约束的唯一实现。它检查所有形态共有的基础不变量，包括：

- 顶层声明中不再包含 surface `FunDecl`，函数名与帧 id 不重复；
- `CoreNameExpr` / `CoreNameLValue` 都已完成符号解析，move 位点只引用本地绑定；
- `slotsResolved` 后（SlotResolve 已跑）：`core-slot-resolution`——每个值
  绑定有函数内唯一 slotId，Local/Param 使用点解析到已定义绑定（mark 参数
  与非值名字为 null；LowerCatch 丢掉发散 bind 后的不可达使用点为负数幻影
  id）；lambda 形参 id 数与形参个数一致，捕获解析到本函数已定义的绑定；
- 表达式、参数、返回类型和 lambda 元数据不残留 `SemaType.Error` / `SemaType.PseudoInt`；
- `CoreMultiBranch` / `CoreWhileStmt` 的条件类型为 `bool`；
- 源级形参滤除 mark 后与运行时形参逐项一致，调用实参投影不会漂移；
- `CoreExitStmt` / `CoreFailExpr` 指向存在且属于当前词法作用域的函数帧、lambda 帧或循环帧（循环须词法上包住退出点）；
- lambda 已有推断后的函数类型，捕获项类型完整；
- `CoreFnAnalysis` 的 `skip` / `uniqueCalls` 只引用当前函数体内的节点。

性质检查按形态启用：

- `ANF` 检查运算、调用、构造、字段、下标、解引用等操作的原子操作数。
- 包括 `CoreDerefExpr.receiver`、`CoreIndexLValue.index`、`CoreDerefLValue.expr`。
- 而不是笼统禁止所有复合表达式；高层控制结构在对应 pass 下降前仍合法。
- 高层控制结构在对应 pass 下降前仍合法。
- `FLAT_BRANCHES` 检查可安全扁平化的 else 尾部多分支。若 else 前缀包含用户可见绑定，`FlattenBranches` 会为维持作用域而保留嵌套结构，验证器显式允许这一例外。
- `MONOMORPHIC` 检查可执行函数及其 Core 表达式的签名、符号和 lambda 元数据中不再存在 `Var`、`Self` 等占位类型，不残留 `CoreDispatchCall`。
- 并核对具体调用签名、参数种类、实参类型与返回类型。
- 泛型 struct 模板仍可留在声明区，不属于该执行体契约。
- `ANALYZED` 检查三个分析 pass 都有显式完成状态，FailOrder / Uniq 结果与适用条件一致，且分析节点身份仍对应当前函数体。

`LowerMatch` 生成的模式条件可能包含范围或 or 运算，并不保持 ANF 的操作数原子保证。
因此 `MatchLowered` 显式移除该性质，后续 `Structured` / `Monomorphic` / `Analyzed` 也不重新引入它。

`src/core/pipeline/CorePipeline.kt` 把 pass、输入形态和输出形态组合为 `CorePassStep`。`CorePassRunner` 对每一步执行：

```text
verify(inputForm, "before <pass>")
run pass
verify(outputForm, "after <pass>")
```

契约失败会抛出 `InternalCompilerError`；它携带阶段名、稳定的不变量名、源码位置和详情，表示编译器内部不变量被破坏，不是用户程序诊断。名字、类型、错误处理和别名错误仍由 surface `Check` 报出。

默认编译路径在 `CoreUniq` 的输出边界完成最终 `CoreForm.Analyzed` 验证，没有额外的兼容入口；测试可直接调用 `CoreVerifier(program).verify(CoreForm.Analyzed, ...)` 对最终 Core 主动验证一次。

## 未实施下降路径

1. 把 lambda 下降成闭包转换、环境布局和非局部出口传播；捕获信息和目标帧已经在 Core 中显式化（当前闭包转换发生在 CoreToLow）。
2. 引入 CFG，并移除条件上下文中的 `CoreBlockExpr`。

## 测试

- `test/core/CoreAstTest.kt`：验证表达式包装被去掉、lambda 元数据保留、声明和函数体分离、CoreLastUse 的 move 判定、CoreVerifier 能拒绝未解析名字。
- `test/core/AnfTest.kt`：验证嵌套调用参数被拆成原子、`&&` 右侧保持条件求值、`while` 条件不被提升到循环外。
- `test/core/LowerIfTest.kt`：验证 `if` 表达式下降成零初始化临时变量 + `CoreMultiBranch`。
- `test/core/LowerForTest.kt`：验证范围 for 和 for-in 下降成 `CoreScopeStmt` + `CoreWhileStmt`。
- `test/syntax/MultiBranchTest.kt`：验证连续 `if / else if / else` 合并成 `CoreMultiBranch`。
- `test/core/MatchLowerTest.kt`：验证 `match` 下降成 `CoreMultiBranch`，并生成 tag 和借用载荷绑定。
- `test/core/LowerCatchTest.kt`：验证 `or` 下降成 err tag 检查、`or fail` 重抛错误载荷，以及 `fail` 变成 `CoreExitStmt(Fail)`。
- `test/core/CoreLastUseTest.kt`、`test/core/CoreFailOrderTest.kt`、`test/core/CoreUniqTest.kt`：
  在样本上断言 move 数量、violation、`skip` / `uniqueCalls`。
- 和唯一变体生成。
- 显式 mark 与 `T = mark` 的擦除不会造成运行时实参错位。
- `test/core/CorePipelineTest.kt`：验证 pass 输出违反形态契约、相邻形态不连续、三个分析完成标记分别缺失、FailOrder / Uniq 结果缺项或多余。
- 非法帧词法归属、损坏的具体调用签名、残留身份分派与 ANF 复合操作数时，verifier 会以稳定不变量名拒绝。
- `test/sema/GenericTest.kt`：验证泛型实例的数组、`Result`、函数与指针复合形参推导、同键递归占位。
- 显式 mark 与 `T = mark` 的边界擦除、对象域共享体及调用点具体类型恢复，以及泛型模板内 lambda 帧和词法退出目标的重映射。
- `test/sema/ContractTest.kt`：验证嵌套泛型调用在具体化后重新校验约束需求，且需求可沿未约束的外层模板传递，不能绕过契约能力检查。
- 现有 LLVM 语义、IR、非局部出口、示例和 ASan 测试覆盖 Core -> LLVM 的端到端行为。
