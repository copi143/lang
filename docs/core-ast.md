# Core AST 与去糖

## 目标

在 surface AST 和后端之间增加一层独立的核心 AST，避免后端直接理解全部源语言语法，同时保持现有用户诊断不变。

当前采用分阶段方案：先把函数体从 surface AST 中分离出来，去掉纯表达式包装，并让 LLVM 后端只消费由 Core 下降得到的 Low AST；`for`、`if` 表达式、`match`、`or` / `fail` 已经完成下降，lambda 仍是 Core 中保留的高层节点，下降阶段见 §未实施下降路径。

## 流程

当前编译路径：

```text
Source
  -> Parse（surface AST）
  -> Check（名字、类型、效果、lambda 捕获/逃逸、别名规则）
  -> Layout（surface，类型/声明级信息）
  -> Desugar（保留符号/类型/声明级信息；def 常量合成为零参 def 函数 def.const.<名>）
  -> CoreEval（def 的编译期求值：def 函数调用点与 def 常量引用点解释执行并替换为字面量；失败转诊断，定义即求值；详见下文）
  -> LowerFor（for -> while + 显式索引；循环体的递增放进 CoreWhileStmt.step，供 continue 跳转）
  -> Anf（let 规范化 / 值流显式化）
  -> LowerIf（if 表达式 -> MultiBranch + 临时变量）
  -> FlattenBranches（嵌套 MultiBranch -> 扁平 MultiBranch）
  -> LowerMatch（match -> CoreMultiBranch）
  -> LowerCatch（or / fail -> tag 检查 + CoreMultiBranch + CoreExitStmt(Fail)）
  -> Monomorphize（泛型模板 -> 实例体：深拷贝、类型替换、身份分派解析）
  -> CoreLastUse（Core 上的末次使用分析）
  -> CoreFailOrder（Core 上的失败回滚分析）
  -> CoreUniq（Core 上的唯一性数据流分析）
  -> CoreCheck（内部不变量）
  -> CoreToLow -> LowToLlvm（LLVM IR）
```

## 当前去糖边界

`src/core/CoreEval.kt` 实现 def 的编译期求值：位置在 Desugar 之后、结构下降（LowerIf/LowerMatch 等）之前——糖已脱而 If/Match 等结构还在原位，是解释的最佳形态。解释器的值域是**任意宽度整数（BigInteger 承载）**、浮点、bool、char 加 string 与数组（只读值语义，无所有权）：def 的纯度（val 参数、只调 def 与内建纯函数、无 act 副作）由 Check 保证，所有权机制完全不参与。语句支持绑定/赋值/表达式/return/if（语句与表达式位）/while 与 for-in（含 break/continue 与 step，循环上限 10 万轮；for-in 覆盖 range 计数、数组元素序、string 标量序三种形态）；match 支持 int/bool/char 字面量、范围、or 与通配；表达式支持算术/位/移位/比较/逻辑/cast（按类型宽度回绕，与运行时一致）、字符串拼接/比较、数组构造/下标/len，以及一张**内建纯函数表**（len/abs/min/max、concat/slice、substr/find/contains/starts_with/ends_with/upper/lower/trim、chr/codepoint/is_ascii、str），逐个与 rt 语义对齐（字符串内建按字节级、find 返回码点序；越界/代理区/非法 UTF-8 等障碍在 def 域点名而非 trap）。lambda/fail/变体模式等不在 def 求值域，诊断消息为「暂不支持」。def 定义即求值（eager）：未被引用的 def 常量错误（如编译期除零）同样暴露。求值失败（除零、递归超 64 层、非常量名字、值域障碍）按 `行:列: 未实现: def 编译期求值失败: ...` 报告并中止——不做部分折叠。双模式：实参全为编译期常量的调用折叠为字面量；含运行时值的调用点保留，按引用闭包（含 def 调 def 链）保留的 def 照常发射，只被编译期消费的 def 从 functions 删除。

`src/core/Monomorphize.kt` 在 LowerCatch 之后、Core 分析之前展开泛型：按调用点收集实例化键，深拷贝模板函数体并替换类型参数（对象域共享同一 `Obj` 特化体，标量域逐类型生成），解析契约身份分派，生成修饰名；模板本身从最终 program 删除。实例体同样接受 LastUse / FailOrder / Uniq / CoreCheck 检查。

`src/core/Desugar.kt` 当前做以下转换：

- `GroupExpr` -> 内部表达式
- `WrapExpr` -> 内部表达式（类型检查已经完成，运行时无需额外节点）
- 函数体从 surface `Block` 转成 `CoreBlock`
- surface `if` 语句直接转成 `CoreMultiBranch`，Core 中不再存在独立的 `CoreIfStmt`
- 顶层函数声明、struct/variant/const/mark 声明继续复用 surface 声明和类型节点
- lambda 的颜色、返回类型和函数类型复制到 `CoreLambdaExpr`；捕获转成显式 `CoreCapture`，并分配稳定 `frameId`，同时记录 `exitTarget` 和 `inlinePolicy`

`src/core/LowerFor.kt` 把 `for` 下降成 `CoreScopeStmt` + `CoreWhileStmt`：

- 范围循环：求值一次起止值，循环变量自增。
- for-in：求值一次迭代对象和长度，用下标读取元素。
- 循环变量和临时值放在 `CoreScopeStmt` 中，不会泄漏到外层作用域。

`src/core/Anf.kt` 做 A-normal form / let 规范化：把函数调用实参、二元/一元运算数、字段/下标基址都拆成显式临时绑定，让求值顺序和值流可见。`&&` / `||` 的右侧保持条件求值，`while` 条件每轮重新求值，不会被错误地提升到循环外。

`src/core/LowerIf.kt` 把表达式形式的 `if` 下降成 `CoreZeroExpr` 初始化 + `CoreMultiBranch`，并在分支尾部写入临时变量；`CoreCheck` 会拒绝残留的 `CoreIfExpr`。

`src/core/Desugar.kt` / `src/core/LowerIf.kt` 直接生成 `CoreMultiBranch`；`src/core/FlattenBranches.kt` 只负责把嵌套的多分支链合并成扁平的 `CoreMultiBranch`：

```kotlin
data class CoreBranch(val cond: CoreExpr, val block: CoreBlock, val span: Span)
data class CoreMultiBranch(val branches: List<CoreBranch>, val elseBlock: CoreBlock?, val span: Span)
```

`match` 也下降成同一个节点；`CoreToLow` 按分支顺序生成 `LowCondBr` 链（表 enum 列访问已用 `LowSwitch`，match 的 tag 链仍是 `br` 链）。Core 中不再有独立的 `CoreIfStmt` 节点。

`src/core/LowerMatch.kt` 把 `match` 下降成 `CoreMultiBranch`：

- 新增 `CoreTagExpr` / `CorePayloadExpr` 表示 tag 和载荷读取；只有存在 tag 模式时才生成 tag 临时变量。
- scrutinee 放在 `CoreScopeStmt` 中，退出时释放。
- 模式绑定使用 `owned=false` 的借用绑定，避免重复释放；`CoreLastUse` 不会把借用绑定或其源标记为 move。
- 每个 arm 变成一条 `CoreBranch`：条件是对 tag 的比较，块内先做模式绑定，再写入结果临时变量。
- `CoreCheck` 会拒绝残留的 `CoreMatchExpr`。

`src/core/LowerCatch.kt` 把 `or` / `fail` 下降成显式 Result 检查：

- `left or right` 先生成带作用域的 scrutinee 临时变量，再用 `CoreTagExpr` 判断 err tag，err 分支执行右侧或失败，ok 分支把成功载荷写入结果临时变量。
- `or e => right` 的 `e` 是 `owned=false` 的借用绑定；`or fail` 直接把左侧错误载荷交给 `CoreExitStmt(Fail)`，失败出口在 emitter 中统一处理局部返回和非局部帧。
- `f() or g()` 的结果仍是 Result：ok 分支保留左侧 Result 的完整所有权，不拆出成功载荷。
- `fail` 从表达式下降成带目标帧的 `CoreExitStmt(Fail)`；普通 `fail e`、ANF 产生的失败临时绑定以及 `return fail e` 都会在最终 Core 中变成失败出口。`CoreCheck` 会拒绝残留的 `CoreCatchExpr` / `CoreFailExpr`。
- `return` / `leave` / `fail` 已统一为带 `CoreFrame` 的 `CoreExitStmt`，退出目标由符号帧标识，`Return` / `Leave` 的区分已并入该表示；更完整的分层说明见 [编译器分层](compiler-layers.md)。

`src/core/CoreLastUse.kt` 执行末次使用分析，把 move 位点写到 `CoreNameExpr.move`。`src/core/CoreFailOrder.kt` 执行失败回滚分析，填充 `CoreFunction.failPlanViolation`。`src/core/CoreUniq.kt` 最后执行唯一性数据流分析，填充 `CoreFunction.normal` / `unique` 的 `skip` 和 `uniqueCalls`。

`CoreBlockExpr` 由条件求值承载（`&&` / `||` 右侧、`while` 条件等）；lambda 是高层 Core 节点。lambda 下降与 CFG 阶段处理这两个节点，`CoreBlockExpr` 在该阶段结束时移除。

## CoreCheck

`src/core/CoreCheck.kt` 只检查内部不变量，不承担用户可见诊断：

- 顶层声明中不再包含 surface `FunDecl`
- 函数名不重复
- `CoreNameExpr` / `CoreNameLValue` 都已完成符号解析
- `CoreNameExpr.move` 只出现在本地绑定上
- Core 表达式不再带 `SemaType.Error`
- 不再残留 `CoreIfExpr` / `CoreForStmt` / `CoreMatchExpr` / `CoreCatchExpr` / `CoreFailExpr`（应分别由 `LowerIf` / `LowerFor` / `LowerMatch` / `LowerCatch` 处理）
- `CoreMultiBranch` 的分支条件必须是 `bool`，分支块合法
- lambda 已有推断后的函数类型
- `CoreFnAnalysis` 的 `skip` / `uniqueCalls` 只引用当前函数体内的 Core 节点

名字、类型、错误处理和别名错误仍由 surface `Check` 报出；CoreCheck 失败表示编译器内部去糖或映射有 bug。

## 未实施下降路径

1. 把 lambda 下降成闭包转换、环境布局和非局部出口传播；捕获信息和目标帧已经在 Core 中显式化（当前闭包转换发生在 CoreToLow）。
2. 引入 CFG，并移除条件上下文中的 `CoreBlockExpr`。

## 测试

- `test/CoreAstTest.kt`：验证表达式包装被去掉、lambda 元数据保留、声明和函数体分离、CoreLastUse 的 move 判定、CoreCheck 能拒绝未解析名字。
- `test/AnfTest.kt`：验证嵌套调用参数被拆成原子、`&&` 右侧保持条件求值、`while` 条件不被提升到循环外。
- `test/LowerIfTest.kt`：验证 `if` 表达式下降成零初始化临时变量 + `CoreMultiBranch`。
- `test/LowerForTest.kt`：验证范围 for 和 for-in 下降成 `CoreScopeStmt` + `CoreWhileStmt`。
- `test/MultiBranchTest.kt`：验证连续 `if / else if / else` 合并成 `CoreMultiBranch`。
- `test/MatchLowerTest.kt`：验证 `match` 下降成 `CoreMultiBranch`，并生成 tag 和借用载荷绑定。
- `test/LowerCatchTest.kt`：验证 `or` 下降成 err tag 检查、`or fail` 重抛错误载荷，以及 `fail` 变成 `CoreExitStmt(Fail)`。
- `test/CoreLastUseTest.kt` / `test/CoreFailOrderTest.kt` / `test/CoreUniqTest.kt`：在样本上断言 move 数量、violation、`skip` / `uniqueCalls` 和唯一变体生成。
- 现有 LLVM 语义、IR、非局部出口、示例和 ASan 测试覆盖 Core -> LLVM 的端到端行为。
