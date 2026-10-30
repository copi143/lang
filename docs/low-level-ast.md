# Low-level AST 草案

## 目标

Low-level AST 位于 Core AST 和 LLVM IR 之间：

```text
Core AST -> Low-level AST -> LLVM IR
```

它应该是：

- 平台无关，但已经非常接近 LLVM IR；
- 控制流已经显式化成基本块、块参数和终结符；
- 闭包、环境、所有权、调用约定已经显式化；
- 不再包含 `for` / `if` / `match` / `or` / lambda 等语言级构造；
- 不包含宏、SDL、名字解析、类型推断等高层次信息。

LLVM emitter 应该只做机械翻译，不再做语义决策。

## 与 Core AST 的边界

Core AST 保留：

- 语言语义和已经确定的类型；
- 结构化分支 `CoreMultiBranch`；
- 带目标帧的退出 `CoreExitStmt`；
- 显式捕获的 lambda 元数据（`CoreCapture` / `frameId` / `inlinePolicy`）；
- 所有权和失败顺序分析结果。

Low-level AST 负责：

- 闭包转换 / lambda lifting；
- 环境结构体布局和访问；
- 基本块、块参数、终结符；
- `CoreExitStmt` 到显式控制流或传播逻辑的下降；
- 显式的 retain / release / clone / COW；
- 强制内联和跨帧退出的目标重写。

## 最小节点草案

下面只是第一版草案，目标是先把边界定清楚，不要求一次实现全部指令。

### 类型

```kotlin
sealed interface LowType
data object LowI1 : LowType
data object LowI8 : LowType
data object LowI32 : LowType
data object LowI64 : LowType
data object LowF64 : LowType
data class LowPtr(val pointee: LowType?) : LowType
data class LowStruct(val name: String, val fields: List<LowType>) : LowType
data class LowArray(val elem: LowType, val size: Int) : LowType
data class LowFunc(val params: List<LowType>, val ret: LowType?) : LowType
```

说明：

- 不在这里做 flat / boxed 选择，Core 阶段已经决定并写入类型描述。
- 指针没有 LLVM 那样的 pointee 类型要求，但草案仍保留可选 pointee 方便校验。

### 模块 / 函数 / 基本块

```kotlin
data class LowModule(
    val globals: List<LowGlobal>,
    val functions: List<LowFunction>,
)

data class LowFunction(
    val name: String,
    val params: List<LowParam>,
    val ret: LowType?,
    val frameId: Int?,          // 对应 Core 的函数帧或 lambda 帧
    val blocks: List<LowBlock>,
    val isClosureBody: Boolean,
)

data class LowParam(
    val name: String,
    val type: LowType,
    val ownership: Ownership,
)

enum class Ownership { Owned, Borrowed, Inout }

data class LowBlock(
    val label: String,
    val params: List<LowParam>, // SSA 块参数
    val instructions: List<LowInst>,
    val terminator: LowTerminator,
)
```

### 值 / 指令

值采用 SSA 表示，块参数代替 phi：

```kotlin
sealed interface LowValue
data class LowTemp(val id: Int, val type: LowType) : LowValue
data class LowParamRef(val index: Int, val type: LowType) : LowValue
data class LowConstInt(val value: Long, val type: LowType) : LowValue
data class LowConstFloat(val value: Double, val type: LowType) : LowValue
data class LowConstNull(val type: LowType) : LowValue
data object LowUnitValue : LowValue
```

指令：

```kotlin
sealed interface LowInst

/** 只在需要取地址、可变参数、var/mut 参数或环境字段时使用。 */
data class LowAlloca(val result: LowTemp, val type: LowType, val name: String?) : LowInst
data class LowLoad(val result: LowTemp, val ptr: LowValue, val type: LowType) : LowInst
data class LowStore(val ptr: LowValue, val value: LowValue) : LowInst
data class LowGep(val result: LowTemp, val base: LowValue, val indices: List<Int>) : LowInst

data class LowBin(val result: LowTemp, val op: LowBinOp, val left: LowValue, val right: LowValue) : LowInst
data class LowCmp(val result: LowTemp, val pred: LowCmpPred, val left: LowValue, val right: LowValue) : LowInst
data class LowCast(val result: LowTemp, val value: LowValue, val to: LowType) : LowInst
data class LowSelect(val result: LowTemp, val cond: LowValue, val thenValue: LowValue, val elseValue: LowValue) : LowInst

data class LowCall(
    val result: LowTemp?,
    val callee: LowValue,
    val args: List<LowValue>,
) : LowInst

data class LowCallIndirect(
    val result: LowTemp?,
    val fn: LowValue,
    val env: LowValue?,          // 闭包调用时的环境
    val args: List<LowValue>,
) : LowInst

/** 闭包创建：分配环境、保存捕获、写入函数指针和 drop 函数。 */
data class LowClosureCreate(
    val result: LowTemp,
    val fn: LowValue,
    val captures: List<LowCaptureStore>,
    val dropFn: LowValue?,
) : LowInst

data class LowCaptureStore(
    val value: LowValue,
    val type: LowType,
    val ownership: Ownership,
)

/** 环境读取 / 写入；闭包体内访问捕获或 nl 字段。 */
data class LowEnvLoad(val result: LowTemp, val env: LowValue, val index: Int, val type: LowType) : LowInst
data class LowEnvStore(val env: LowValue, val index: Int, val value: LowValue) : LowInst

data class LowRetain(val value: LowValue, val type: LowType) : LowInst
data class LowRelease(val value: LowValue, val type: LowType) : LowInst
data class LowClone(val result: LowTemp, val value: LowValue, val type: LowType) : LowInst
data class LowCow(val result: LowTemp, val ptr: LowValue, val type: LowType) : LowInst
```

第一版可以先只支持一部分，例如：

- `Alloca` / `Load` / `Store` / `Gep`
- `Call` / `CallIndirect`
- `ClosureCreate` / `EnvLoad`
- `Retain` / `Release`
- 常量、算术、比较、分支

### 终结符

```kotlin
sealed interface LowTerminator

data class LowBr(val dest: String, val args: List<LowValue>) : LowTerminator
data class LowCondBr(
    val cond: LowValue,
    val thenBlock: String,
    val thenArgs: List<LowValue>,
    val elseBlock: String,
    val elseArgs: List<LowValue>,
) : LowTerminator

data class LowSwitch(
    val value: LowValue,
    val cases: List<Pair<Long, String>>,
    val default: String,
) : LowTerminator

data class LowReturn(val value: LowValue?) : LowTerminator
data object LowUnreachable : LowTerminator
```

约束：

- 每个 `LowBlock` 必须以终结符结束。
- 正常控制流的分支必须显式传块参数。
- 不允许隐式 fallthrough。

## 闭包转换方案

Core 中的：

```kotlin
data class CoreLambdaExpr(
    val frameId: Int,
    val captures: List<CoreCapture>,
    val exitTarget: FunctionFrame?,
    val hasNonLocalExit: Boolean,
    val inlinePolicy: InlinePolicy,
    ...
)
```

在 Core -> Low-level 阶段会变成：

1. 一个独立的低层函数：
   ```text
   lambda_7(env: ptr, x: i32) -> i32
   ```
2. 一个环境结构体：
   ```text
   LambdaEnv_7 {
     nl: ptr?,        // 有非局部退出时才有
     cap_n: i32,
     cap_s: ptr,
     ...
   }
   ```
3. 调用点：
   - `ClosureCreate` 分配环境并 retain 捕获对象；
   - `CallIndirect` 或 `ClosureCall` 传环境调用。

`exitTarget` 和 `hasNonLocalExit` 决定是否在环境中放入 `nl` 字段，以及非局部退出时写哪个目标帧。

## `CoreExitStmt` 的下降

Core 中退出是：

```kotlin
CoreExitStmt(target: CoreFrameRef, effect: ExitEffect, value)
```

到 Low-level 时有两条路：

### 未内联

- 目标是当前具名函数：
  - `Success` -> `RETURN value` 或返回 Result；
  - `Fail` -> 构造 `Result::err` 后 `RETURN`。
- 目标是最近具名函数，但当前在 lambda 内：
  - 写目标帧的 `pending` / `value` / `ok`；
  - `RETURN` 当前 lambda 的零值；
  - 调用点检查 pending 并沿调用链传播。
- 目标是当前 lambda：
  - `Success` -> 返回当前 lambda 的返回值；
  - `Fail` -> 目前不合法。

### 强制内联 / 跨 lambda 返回

在 CFG 层有一个 `InlineLambda` pass：

- 复制 lambda 体基本块；
- 分配新的块标签；
- 把 `leave` 的目标改成调用点的 continuation 块；
- 把指向被内联帧的 `return` / `fail` 改成对目标 exit block 的 `LowBr`；
- 如果目标帧没有被内联，仍然走非局部传播。

`InlinePolicy.ForceInline` 的 lambda 必须内联，否则报错。

## 所有权与清理

Core 的 `CoreLastUse` / `CoreUniq` / `CoreFailOrder` 已经把：

- move 位点
- skip 的 COW 点
- unique 调用
- 失败回滚压力

写入 Core 节点。Core -> Low-level 阶段把它们变成显式的：

- `LowRetain`
- `LowRelease`
- `LowClone`
- `LowCow`
- 失败路径上的 release / 写回

这样 LLVM emitter 只需要按顺序翻译。

## 迁移策略

不建议一次性重写 emitter。推荐分阶段：

1. 先定义 Low-level AST 和 `CoreToLow` pass 的接口。
2. 优先下降已经稳定的部分：
   - 标量和基本运算；
   - `CoreMultiBranch` -> 基本块；
   - `CoreExitStmt` -> 终结符 / 传播。
3. 再下降闭包：
   - `ClosureCreate` / 环境布局 / `CallIndirect`；
   - 非局部出口帧。
4. 然后添加 `InlineLambda` pass。
5. 最后新增 `LowToLlvm` emitter，替换现有直接消费 Core 的 emitter。
6. 在完全等价前，保留现有 emitter 作为回退路径。

## 待决问题

- 值表示：是否全面 SSA + 块参数，还是仅对地址无关值使用 SSA，其余走 alloca。
- `var` / `mut` 参数：Low-level 是否用显式指针参数，还是保留 inout 标记到 emitter。
- 闭包对象表示：继续使用运行时 `RT_CLOSURE`，还是在 Low-level 直接展开为 `{ fn, env, drop }` 结构体。
- 非局部退出的传播：是保留全局 pending 标志，还是改成每帧显式返回状态。
- `InlineLambda` 放在 CFG 之后是否足够处理跨多层退出，还是需要在 Core 层先做部分帧消除。
- 是否允许 Low-level 仍然调用运行时函数（`rt_retain` / `rt_release` 等），还是全部展开成显式原语。
