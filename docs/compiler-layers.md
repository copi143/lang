# 编译器分层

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

当前实现已落地 Standard AST(parse 直接产出的前端 AST,`lumos.ast.standard`)、Core AST 与 Low-level AST(LLVM 后端只消费 Low,经 `CoreToLow -> LowCheck -> LowToLlvm` 生成 IR);独立的 Full AST(宏/SDL 展开层)尚未开始。

## 包结构与分层约定

数据与操作分离：三层 IR 的**节点定义**统一放在 `lumos.ast` 子树（`lumos.ast.standard` / `lumos.ast.core` / `lumos.ast.low`，目录 `src/ast/...`）；对 IR 的**变换与分析**放在顶层包（`lumos.core` 为 Core 上的 pass，`lumos.low` 为 Core→Low 下降与 Low 翻译，`lumos.emit` 仅剩 `LlvmSupport`（LLVM C API 封装，LowToLlvm 共用；直接消费 Core 的旧 emitter 已随 Low 路径切换退役））。跨层共享的词汇（`SemaType`、`TypeAst` 族、`Symbol` 族、声明族、转换分类）在 `lumos.ast` 根部，按类别分文件（`Shared.kt` 词汇枚举 / `TypeAst.kt` / `SemaType.kt` / `Symbol.kt` / `SharedDecl.kt` / `Pattern.kt` / `Conversion.kt` / `ConversionKind.kt`）。编译器内建的名录与 `%%` 树在 `lumos.builtin`（`BuiltinTypes` / `BuiltinFuncs` / `BuiltinTree`），sema/low/lsp 只消费它们；调用检查与下降行为仍留在 sema/low。

## 各层职责

### Full AST

- 承载标准语法、宏、SDL 等扩展语法。
- 宏展开、SDL 语法引入发生在这里或其后的展开阶段。
- 允许出现未解析名字、未展开宏、平台扩展标记。
- 必须保留源位置和宏展开来源信息，供后续诊断使用。

### Standard AST

- 当前的前端 AST 就是 Standard AST（`lumos.ast.standard`，由 parse 直接构造）；它已去掉词法层细节，但仍保留核心语法糖。
- 只保留核心语法和显式语法糖，不再包含宏和 SDL 扩展。
- 用户可见的名字、类型、效果、别名、逃逸等检查在这里完成。
- 语法糖在进入 Core AST 前被去掉，例如 `for`、表达式形式的 `if`、`match`、`or`、`wrap`。
- 不保证控制流已经完全显式化，但不再包含宏级或平台扩展级构造。

### Core AST

- 语言核心语义的最小集。
- 没有语法糖、宏、SDL、平台细节。
- 名字和类型已经确定；所有表达式都带最终 `SemaType`。
- 控制流逐渐显式化：分支统一到 `CoreMultiBranch`，退出统一到 `CoreExitStmt`，后续再下降成 CFG。
- 只保留语言语义需要的信息，例如失败顺序、唯一性、所有权所需的结构。
- 泛型函数模板在结构下降完成后由 `Monomorphize` 展开：深拷贝函数体并替换类型参数，按实例生成具体函数；泛型 struct 则更早在 Check 阶段完成实例化注入（生成字段已替换的具体声明），实例体随后同样接受 LastUse / FailOrder / Uniq / CoreCheck 的全套检查。
- `CoreCheck` 只验证内部不变量，不承担用户可见诊断。

### Low-level AST

节点草案和下降方案见 [Low-level AST](low-level-ast.md)；下降产物的运行时
对象布局（存储形态、槽定址、深比较、所有权约定）见 [运行时对象模型](object-model.md)。

- 平台无关、接近 LLVM IR 的简化表示。
- 任意宽度 `iN` / `uN` 以 `LowInt(width)` + 操作符号性表示；向量以 `LowVector(elem, lanes)` 作为一等类型预留。
- 控制流已经变成基本块、块参数和终结符；没有语言级分支、退出目标、语法糖。
- 显式表达内存所有权、引用计数、COW、调用约定和布局结果。
- 不包含宏、SDL、名字解析、类型推断等高层次信息。
- 目标是可以有多个后端从这里生成机器相关 IR。

### LLVM IR

- 由 Low-level AST 机械翻译得到。
- LLVM emitter 不再做语义决策，只负责节点到指令的映射和必要的 ABI 细节。

## Core AST 中的退出与帧

为了以后支持类似 Kotlin 的 `return@label` 或跨多层退出，Core AST 不区分 `return` 和 `leave`，而是记录“退出到哪个帧”：

```kotlin
sealed interface CoreFrameRef
data class FunctionFrame(val frameId: Int) : CoreFrameRef
data class LambdaFrame(val frameId: Int) : CoreFrameRef

enum class ExitEffect { Success, Fail }

data class CoreExitStmt(
    val target: CoreFrameRef,
    val effect: ExitEffect,
    val value: CoreExpr?,
    override val span: Span,
) : CoreStmt
```

映射关系：

- `leave` -> `LambdaFrame(当前 lambda)`，`Success`
- `return` -> `FunctionFrame(当前词法具名函数)`，`Success`
- `fail` -> `FunctionFrame(当前词法具名函数)`，`Fail`
- `return fail e` -> 在 LowerCatch 中转换为 `Fail`

这样早期 pass 只处理一个 `CoreExitStmt`，不需要为某个“只在后期才出现的退出语句”补 `error(...)` 分支。
以后增加多层退出时，只需要把标签解析成 `CoreFrame`，Core AST 结构不必再扩大。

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
- `CoreFunction.inlinePolicy` / `CoreLambdaExpr.inlinePolicy` 承载 `@inline` 来源的强制内联策略；默认 `Normal`。真正的内联（`InlineLambda`）尚未实现，Check 对 `@inline` 发警告，Core -> Low 仍按普通调用 / 闭包下降。

闭包环境布局、调用 ABI、环境分配和跨帧传播仍然属于 Core -> Low-level 的职责，不放进 Core。

## 降级边界

当前已实现的核心降级：

```text
Standard-like surface AST
  -> Check
  -> Desugar
  -> CoreEval
  -> LowerFor
  -> Anf
  -> LowerIf
  -> FlattenBranches
  -> LowerMatch
  -> LowerCatch
  -> Monomorphize
  -> CoreLastUse / CoreFailOrder / CoreUniq
  -> CoreCheck
  -> CoreToLow -> LowToLlvm
```

后续计划：

1. lambda 下降：把 lambda 从 Core 的高层节点下降成显式闭包转换与目标帧（当前闭包转换发生在 CoreToLow）。
2. Full AST：宏与 SDL 的展开、卫生作用域和诊断来源（Standard AST 已实现，Full AST 尚未开始）。
