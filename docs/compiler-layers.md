# 编译器分层

**当前状态：已实现。** 独立的 Full AST（宏/DSL 展开层）与 lambda 下降处于未实施状态，见文末「降级边界」。

## 目标

把“语法扩展 / 语法糖 / 语言核心语义 / 平台相关细节”拆到不同 AST 层，让每层只承担一种职责，便于单独测试、分析和替换后端。

目标流水线：

```text
Full AST
  -> Standard AST
  -> Core AST
  -> Low-level AST
  -> LLVM IR
```

当前实现已落地 Standard AST（parse 直接产出的前端 AST,`lumos.ast.standard`）、Core AST 与 Low-level AST；
LLVM 后端只消费 Low，经 `CoreToLow -> LowCheck -> LowToLlvm` 生成 IR；
JVM 字节码后端直接消费完全下降的 Core（`lumos.jvm` 的 `JvmBackend`，见 [JVM 字节码后端](jvm-backend.md)）；
独立的 Full AST（宏/DSL 展开层）处于未实施状态；DSL 词已作为它的入口形态落地——词法、文法与建树时的展开（内嵌处理器），见 [DSL 词](dsl.md)。

## 包结构与分层约定

数据与操作分离：

- 三层 IR 的**节点定义**统一放在 `lumos.ast` 子树（`lumos.ast.standard` / `lumos.ast.core` / `lumos.ast.low`，目录 `src/ast/...`）。
- 对 IR 的**变换与分析**放在顶层包。
- `lumos.project`（`src/project/`）是项目层：清单模型（`Manifest`）、依赖图与类型化项目语境（`ProjectGraph`/`ProjectContext`）、`ProjectLoader`（单次依赖遍历、path 依赖、全局根与预导入配置）；`lumos.project.loader` 依赖 `lumos.standard.parse` 装载源码，`lumos.standard.parse` 只依赖 `lumos.project` 的模型类型，避免与 `entry` 层倒置。
- `lumos.standard`（`src/standard/`）是前端：`parse` 把文法构造成前端 AST 并装载 `use` 闭包，`lowering` 负责去糖（`Desugar`）与 def 编译期求值（`CoreEval`）。
- `lumos.core` 分三处：`lumos.core.passes`（`src/core/passes/`）为 Core 上的 pass，`lumos.core.lowering`（`src/core/lowering/`）为 Core→Low 下降，`lumos.core.pipeline`（`src/core/pipeline/`）为 pass 编排与形态契约验证。
- `lumos.low`（`src/low/`）为 Low 层验证（`LowCheck`）、Low→LLVM 翻译（`LowToLlvm`）与 ffi ABI 分类（`FfiAbi`）。
- `lumos.jvm`（`src/jvm/`）为 JVM 字节码后端：`JvmBackend` 编排、`BodyGen` 生成方法体、`JvmArtifact` 落盘，`rt/`（`lumos.jvm.rt`）是产物的运行时类；它消费 Core，与 `lumos.core.lowering` 起点相同（见 [JVM 字节码后端](jvm-backend.md)）。
- `lumos.shared.emit`（`src/shared/emit/`）是 LLVM C API 封装（`LlvmSupport`、`LlvmJit`）与运行时源清单（`RtSources`），LowToLlvm 与测试共用。
- 跨层共享的词汇（`SemaType`、`TypeAst` 族、`Symbol` 族、声明族、转换分类）在 `lumos.ast` 根部。
- 按类别分文件：
  - `Shared.kt` 词汇枚举。
  - `TypeAst.kt`。
  - `SemaType.kt`。
  - `Symbol.kt`。
  - `SharedDecl.kt`。
  - `Pattern.kt`。
  - `Conversion.kt`。
  - `ConversionKind.kt`。
- 编译器内建的名录与 `%%` 树在 `lumos.builtin`（`BuiltinTypes` / `BuiltinFuncs` / `BuiltinTree`），sema/low/lsp 只消费它们。
- 调用检查与下降行为仍留在 sema/low。

## 各层职责

### Full AST

- 承载标准语法、宏、DSL 等扩展语法。
- 宏展开、DSL 语法引入发生在这里或其后的展开阶段。
- 允许出现未解析名字、未展开宏、平台扩展标记。
- 保留源位置和宏展开来源信息，供下游诊断使用。

### Standard AST

- 当前的前端 AST 就是 Standard AST（`lumos.ast.standard`，由 parse 直接构造）；它已去掉词法层细节，但仍保留核心语法糖。
- 只保留核心语法和显式语法糖，不再包含宏和 DSL 扩展。
- 用户可见的名字、类型、效果、别名、逃逸等检查在这里完成。
- 纯表达式包装（括号分组、`as Result`）在进入 Core AST 前由 `Desugar` 去掉；`for`、表达式形式的 `if`、`match`、`or`/`fail` 进入 Core 后由 Core pass 逐步下降。
- 控制流仍保留语言级结构；宏级或平台扩展级构造已在本层之前处理完毕。

### Core AST

- 语言核心语义的最小集；节点集合在整个 Core 下降过程中保持稳定。
- 进入 Core 时仍可能暂时保留 `for`、表达式 `if`、`match`、`or` / `fail` 等语言级结构；它们由 Core pass 逐步下降，最终形态不含这些结构。
- 不包含宏、DSL、平台细节；名字和类型已经确定，所有表达式都带最终 `SemaType`。
- 控制流按阶段显式化：分支统一到 `CoreMultiBranch`，退出统一到 `CoreExitStmt`，再下降成 CFG。
- 只保留语言语义需要的信息，例如失败顺序、唯一性、所有权所需的结构。
- 泛型函数模板在结构下降完成后由 `Monomorphize` 展开：深拷贝函数体并替换类型参数、函数帧 / lambda 帧与退出目标，按实例生成具体函数；嵌套调用按目标模板的复合形参结构推导实例域，同键递归调用由预登记占位终止。
- 泛型 struct 则更早在 Check 阶段完成实例化注入（生成字段已替换的具体声明）。
- `MONOMORPHIC` 契约检查可执行函数及其 Core 表达式；泛型 struct 模板仍可作为声明留在 `program.decls`，不属于执行体契约范围。
- 最终 `Analyzed` 验证直接发生在 `CoreUniq` 的输出边界（`CorePassRunner` 对每一步在执行前后各验证一次，CLI 的 `-Xno-verify` 关闭）。具体约束由分阶段 `CoreVerifier` 统一实现，不承担用户可见诊断。

### Core 层内形态与阶段契约

Core 层不是一次性的“大爆炸”转换。`CoreForm` 在同一套 Core AST 节点上描述逐阶段收紧的结构约束：

```text
Surface -> ForLowered -> Anf -> IfLowered -> FlatBranches
        -> MatchLowered -> Structured -> Monomorphic -> Analyzed
```

每个 pass 都声明输入形态和输出形态，由 `CorePassRunner` 在执行前后调用 `CoreVerifier`：

| Pass | 输入形态 | 输出形态 |
| --- | --- | --- |
| `LowerFor` | `Surface` | `ForLowered` |
| `BoundsProve` | `ForLowered` | `ForLowered` |
| `Anf` | `ForLowered` | `Anf` |
| `LowerIf` | `Anf` | `IfLowered` |
| `FlattenBranches` | `IfLowered` | `FlatBranches` |
| `LowerMatch` | `FlatBranches` | `MatchLowered` |
| `LowerCatch` | `MatchLowered` | `Structured` |
| `Monomorphize` | `Structured` | `Monomorphic` |
| `RecastOptimize` / `CheckedArithmetic` / `DivisionByZeroGuard` / `FfiPermissionCheck` / `FieldWriteFusion` / `EscapeAnalysis` / `Stackify` / `CallGraph` / `StackifyLambda` / `Versionize` / `MemoryFlow` / `SlotResolve` / `NoHeap` | `Monomorphic` | `Monomorphic` |
| `CoreLastUse` / `CoreFailOrder` | `Monomorphic` | `Monomorphic` |
| `CoreUniq` | `Monomorphic` | `Analyzed` |

形态不变（`Monomorphic` → `Monomorphic`）的 pass 分三类。标记型或分析型：`BoundsProve` 给可证在界的下标置 `boundsProven`，`Stackify`/`StackifyLambda` 做无头栈化决策，`CallGraph` 采集调用事实，`Versionize` 做版本化决策（含 identity/fun 无头版本 `f$raw`），`SlotResolve` 发绑定身份，`EscapeAnalysis` 记录不逃逸的小对象构造点（`Stackify` 据此放行带对象字段 struct 与 identity struct 的无头栈化），`NoHeap` 验证 `@mem` 契约（违规抛 `CompileError`）。改写函数体的：`RecastOptimize` 应用构建期已证明的内建等价规则，`CheckedArithmetic` 为 `@checked` 函数插入运行时检查并消除可证的检查，`DivisionByZeroGuard` 为全部函数的整数除法/取模插入除零 trap（除数是非零字面量时免检），`FieldWriteFusion` 把盒内值元素续写融合为单字段写。只做验证的：`FfiPermissionCheck` 检查 ffi 调用点的 `@notAlias` 实参（违例抛 `CompileError`），`MemoryFlow` 验证盒初始化不变量（违例抛 `InternalCompilerError`）。各 pass 的语义见对应专题文档。

形态由两类约束组成：

- `CoreFeature`：当前形态不得再出现的语言级节点，例如 `FOR`、`IF_EXPR`、`MATCH`、`CATCH`、`FAIL`。
- `CoreProperty`：当前形态必须满足的结构性质，例如 `ANF`、`FLAT_BRANCHES`、`MONOMORPHIC`、`ANALYZED`。

契约失败抛出 `InternalCompilerError`，并携带阶段名、稳定的不变量名、源码位置和详情。
阶段名采用 `before <pass>` / `after <pass>`。
因此 pass 顺序漂移会在紧邻边界处暴露，而不是拖到 LLVM emitter 才成为难以定位的 IR 错误。
`CorePassRunner` 还会在执行前检查相邻 pass 的输出形态与下一 pass 的输入形态完全一致。
用户程序错误仍由 surface `Check` 以普通诊断报告。

`Analyzed` 不再通过“默认空结果”猜测分析是否执行。每个 `CoreFunction` 都携带 `CoreAnalysisState`，分别标记 LastUse / FailOrder / Uniq 已完成。
FailOrder 的适用函数必须有回滚计划结果，Uniq 的普通 / 唯一变体结果也必须与适用条件一致。
分析结果缺项统一转换为带稳定不变量名的 `InternalCompilerError`。

两个阶段性例外是显式建模的：

- `LowerMatch` 会生成范围、or 等模式条件，所以 `MatchLowered` 不再要求继承 `ANF` 的操作数原子约束。
- `FlattenBranches` 遇到 else 前缀中的用户可见绑定时会保留嵌套 `CoreMultiBranch` 以维持作用域；该例外不会放宽其他分支条件与结构约束。

### 泛型实例化边界

泛型 lowering 同时维护源级调用签名与运行时实例签名，二者不能混为一层：

- 调用点保留完整参数列表和 mark 实参；Core 实例体与 Low 调用按同一规则擦除 mark 参数。类型变量自身绑定为 mark 时，也使用这条擦除规则；mark 返回类型不生成运行时返回槽。
- Core 函数同时保留源级形参与运行时形参；LastUse / FailOrder / Uniq 通过统一投影对齐实参与形参，mark 参数不会让后续参数错位。
- 对象域实例的运行时参数和返回槽使用 `AnyObj`，但调用表达式的类型仍保留调用点的具体对象类型，因此不会把对象域降级泄漏到源级类型视图。
- 实例化先登记同键占位，再复制模板体，保证递归泛型调用只产生一个实例。
- 嵌套泛型调用以目标模板的形参结构为准；数组、`Result`、函数、指针等复合位置都参与统一，外层模板变量不会覆盖目标模板自己的类型变量。
- 泛型约束的需求集保留到单态化阶段，具体类型确定后重新校验；需求还会沿嵌套泛型调用传递，不能通过未约束的外层模板绕过约束。

### Low-level AST

节点草案和下降方案见 [Low-level AST](low-level-ast.md)；下降产物的运行时
对象布局（存储形态、槽定址、深比较、所有权约定）见 [运行时对象模型](object-model.md)。

- 平台无关、接近 LLVM IR 的简化表示。
- 任意宽度 `iN` / `uN` 以 `LowInt(width)` + 操作符号性表示；向量以 `LowVector(elem, lanes)` 作为一等类型保留。
- 控制流已经变成基本块、块参数和终结符；没有语言级分支、退出目标、语法糖。
- 显式表达内存所有权、引用计数、COW、调用约定和布局结果。
- 不包含宏、DSL、名字解析、类型推断等高层次信息。
- 目标是可以有多个后端从这里生成机器相关 IR。

### LLVM IR

- 由 Low-level AST 机械翻译得到。
- LLVM emitter 不再做语义决策，只负责节点到指令的映射和必要的 ABI 细节。

## Core AST 中的退出与帧

Core AST 统一记录“退出到哪个帧”，`return@label` 与跨多层退出共用该表示：

```kotlin
sealed interface CoreFrame {
    data class Function(val frameId: Int) : CoreFrame
    data class Lambda(val frameId: Int) : CoreFrame
    /** 跨 lambda 的 break/continue 的目标循环（loopId 即 CoreWhileStmt.loopId） */
    data class Loop(val loopId: Int) : CoreFrame
}

enum class ExitEffect { Success, Fail, Break, Continue }

data class CoreExitStmt(
    val target: CoreFrame,
    val effect: ExitEffect,
    val value: CoreExpr?,
    override val span: Span,
) : CoreStmt
```

映射关系：

- `leave` -> `CoreFrame.Lambda(当前 lambda)`，`Success`
- `return` -> `CoreFrame.Function(当前词法具名函数)`，`Success`
- `fail` -> `CoreFrame.Function(当前词法具名函数)`，`Fail`
- `return fail e` -> 在 LowerCatch 中转换为 `Fail`
- 跨 lambda 的 `break` / `continue` -> `CoreFrame.Loop(目标循环)`，`Break` / `Continue`（值恒为空）。局部的 `break` / `continue` 不带帧目标，仍是结构化的 `CoreBreakStmt` / `CoreContinueStmt`。

这样早期 pass 只处理一个 `CoreExitStmt`，无需为后期才出现的退出语句补 `error(...)` 分支。
验证器除检查目标帧存在外，还检查其词法归属：函数帧必须属于当前具名函数，lambda 帧必须属于当前词法链中的外层 lambda，循环帧必须是词法上包住退出点的循环（`CoreWhileStmt.loopId` / `CoreForStmt.loopId`，向上可以穿过任意层 lambda，不越具名函数）。
泛型实例化会分别重映射函数帧域与 lambda 帧域，并同步改写 `CoreLambdaExpr.exitTarget`，避免实例继续引用已删除的模板帧；循环帧 id 随循环节点原样复制。
多层退出落地时，把标签解析成 `CoreFrame` 即可，Core AST 结构保持不变。

## Core AST 中的闭包

Core 层已经显式化语义捕获：

```kotlin
enum class CaptureMode { Shared }

data class CoreCapture(
    val name: String,
    val type: SemaType,
    val mode: CaptureMode,
    val span: Span,
)

enum class InlinePolicy { Normal, ForceInline }
```

- 每个 lambda 有稳定 `frameId`；具名函数也有 `CoreFunction.frameId`。
- `CoreLambdaExpr.captures` 是显式的 `CoreCapture` 列表，不再复用 surface 的 `Capture` / `Symbol`。
- `CoreLambdaExpr.exitTarget` 记录最近的词法具名函数帧，供内层 lambda 逐层传递非局部退出目标。
- `CoreLambdaExpr.forwardLoops` 列出子树里的跨 lambda `break`/`continue` 需要经本 lambda 的 env 转发的目标循环（有序；由 Check 按「目标循环之后进入的 lambda」标注）。循环所在帧持有控制帧，中间 lambda 只转发它的指针。
- `CoreFunction.inlinePolicy` / `CoreLambdaExpr.inlinePolicy` 承载 `@inline` 来源的强制内联策略；默认 `Normal`。
- 真正的内联（`InlineLambda`）处于未实施状态，Check 对 `@inline` 发警告，Core -> Low 按普通调用 / 闭包下降。

闭包环境布局、调用 ABI、环境分配和跨帧传播属于 Core -> Low-level 的职责，不进入 Core。

## 降级边界

当前已实现的核心降级：

```text
Standard-like surface AST
  -> Check
  -> Desugar
  -> CoreEval
  -> CorePipeline
       -> LowerFor → BoundsProve → Anf → LowerIf → FlattenBranches
       -> LowerMatch → LowerCatch → Monomorphize
       -> RecastOptimize → DivisionByZeroGuard → CheckedArithmetic → FfiPermissionCheck → FieldWriteFusion → EscapeAnalysis
       -> Stackify → CallGraph → StackifyLambda → Versionize → MemoryFlow → SlotResolve → NoHeap
       -> CoreLastUse / CoreFailOrder / CoreUniq
           （CoreUniq 输出边界验证最终 Analyzed）
  -> CoreToLow -> LowCheck -> LowToLlvm        原生：LLVM IR
  -> JvmBackend                           JVM 字节码（--emit-jvm，见 jvm-backend.md）
```

未实施项与路线：

1. lambda 下降：把 lambda 从 Core 的高层节点下降成显式闭包转换与目标帧（当前闭包转换发生在 CoreToLow）。
2. Full AST：宏与 DSL 的展开、卫生作用域和诊断来源（Standard AST 已实现，Full AST 处于未实施状态）。
