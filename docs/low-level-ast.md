# Low-level AST

**当前状态：已实现。** Low-level AST 位于 Core AST 与 LLVM IR 之间，是后端的唯一发射路径：

```text
Core AST -> CoreToLow -> LowCheck -> LowToLlvm -> LLVM IR
```

## 组成

- `src/ast/low/`（`lumos.ast.low`）按节点类别分四个文件：`LowType.kt`（类型/运算与谓词枚举）、
  `LowValue.kt`（操作数值）、`LowAst.kt`（模块/函数/基本块/指令）、`LowTerminator.kt`（终结符）。
  节点清单见文末。
- `src/core/lowering/`（`lumos.core.lowering`）：Core -> Low 的下降，按职责分十二个文件——
  `CoreToLow.kt`（程序级状态、`rtSigs` 运行时签名表、`NlScan` 非局部扫描、lower 骨架、
  `FunctionLowering` 壳与工厂、Builder、类型工具）；
  `LowerExpr.kt` / `LowerOwnership.kt` / `LowerControl.kt` / `LowerNonLocal.kt` /
  `LowerLambda.kt` / `LowerBuiltin.kt` / `LowerVariant.kt`（变体构造与 tag/载荷读写、
  两形态 boxed 布局）/ `LowerTable.kt`（表 enum 列访问）/ `LowerFfi.kt`（ffi struct 值模型
  与跨边界装填）/ `LowerInlineAccess.kt`（字段与 tag 读写的布局透明内联）/ `LowerStackify.kt`
  （栈化槽的构造与寻址；带对象字段的记录另含帧尾的逐字段释放）（均以
  `fun CoreToLow.FunctionLowering.xxx` 扩展承载；扩展访问 outer 成员经壳内转发层，构造嵌套下降实例经
  `newLambdaLowering` / `newAdapterLowering` 工厂）。
- `src/low/FfiAbi.kt`：ffi ABI 分类与展开计划——SysV x86-64（amd64，arm64 暂复用）、i386 cdecl、AAPCS soft（thumbv7m）三套目标 ABI 的参数/返回分类。
- `src/low/LowCheck.kt`：模块验证器——块与标签完整性、跳转参数个数、SSA 唯一定义与
  use 有定义、操作数类型一致（`LowType.Ptr(null)` 为指针通配；通配也穿得过一层指针——泛型
  对象域擦除后形参 `[AnyObj]` 与调用点的 `[Pair]` 同布局，但不等于标量数组 `[i32]`）、返回值与签名一致；指令与
  终结符遍历穷尽 `when`（新增节点由编译器强制补验证）。
- `src/low/LowToLlvm.kt`：Low -> LLVM IR 的机械翻译——类型映射（`LowType.Ptr` 一律 opaque
  指针）、指令直译、运行时函数按 `LowFuncRef` 携带的签名声明、alloca 统一提升到
  entry、用户函数统一 `fn_` 前缀并由生成的 C `main` 包装、env 是 8 字节槽的栅格并按
  `槽号 × 8` 的字节偏移寻址（占多槽的 128 位值按 align 8 访问）、rt 调用实参整型宽度自适应（i1/i8 -> i32）、宽整数打印按需生成
  `__print_bits{N}_{s|u}`（递归 `udiv 10` 核心，生成先于函数体并登记 `rtFns`）。
- 测试：`LowAstTest`（结构）/ `LowCheckTest`（拒绝非法结构）/ `LowOwnershipTest`
  （所有权路径）/ `LowClosureTest`（闭包转换）/ `LowEndToEndTest`（编译运行断言期望
  输出）/ `LowAuditRegressionTest`（审查回归）。

## 下降能力

- **控制流**：`CoreMultiBranch` -> 基本块 + `LowCondBr`；
- `while` 循环、`break` / `continue` -> `LowBr`（`continue` 跳 step 或 cond，跳转前按作用域释放循环体内 owned 绑定，但不弹栈，避免其它路径漏释放）；
  `&&` / `||` 短路块（结果经 alloca 槽跨块）；表 enum 列访问按行号 `LowSwitch` 分派
  （name 列是静态字节全局零分配，string 列在行块内构造新值，default 写零值防御块）。
- **Result 与变体**：`LowType.Result(ok, err)` 结构化表示；`or` / `match` 产物经
  `CoreTagExpr` / `CorePayloadExpr` -> GEP + Load；`Result.ok/err` 复用 `buildResult`；
  flat variant（含表 enum 行）的 tag 就是值本身；boxed variant 分 record
  （BLOB，槽 0 = tag、槽 1 = 载荷 i32）与 MIXED（槽 0 = tag、槽 1 起载荷，宽标量按 8 字节栅格占多单元）两形态，内容相等分别走 `rt_array_eq` / `rt_deep_eq`；
  struct 与 variant
  共享 rt 类型 id 空间。
- **对象与数组**：`CoreNewExpr` -> `rt_new_record` / `rt_new_mixed` + 槽写入；`CoreArrayLit`
  （数组字面量 `#[...]`）先按书写顺序求值全部元素、后 `rt_new_array` 分配并逐槽写入
  （元素求值失败时数组尚未分配，失败路径零泄漏）；对象元素数组（string/struct/variant/嵌套数组,type 5,RT_REFS 引用槽）经
  `rt_new_obj_array` 分配（retain 新值并释放旧值）,源程序的动态下标读/写走带越界检查的
  `rt_obj_array_get`/`rt_obj_array_set`（P0 安全基线,与标量数组同一 trap 语义）,构造与 rt 内部
  批量拷贝的常量下标仍走 `rt_slot_obj`/`rt_set_slot_obj`;克隆与释放走
  RT_REFS 逐槽机制,`==` 走 `rt_obj_array_eq`/`rt_deep_eq` 通用深比较（REFS 递归、MIXED 按掩码、
  BLOB memcmp、闭包按身份）;标量数组仍走 `rt_array_slot` 定址 + 类型化 load/store：元素槽字节数向上取整到
  2 的幂(i24→4、i12→2,≤128 位最大 16 字节);>128 位按 8 字节栅格取整(如 i129→24 字节),访问带显式对齐;边界检查内建;
  **P1 消除**:已证明在界的下标跳过检查直接定址(标量经 `arraySlotUnchecked` 字节 GEP,
  对象元素退回 `rt_slot_obj`/`rt_set_slot_obj`)——证明来源:for-in 下降给
  `xs'[i]` 打 `CoreIndexExpr.boundsProven`(i < len(xs') 由循环结构保证,
  freshName 与用户名字空间隔离),定长数组 `[T, n]` 的界内常量下标由 lowering
  就地判定(`constIndexProven`);
  **P2 归纳证明**(`BoundsProve` pass,LowerFor 与 Anf 之间):追踪 len/常量事实
  与 val 链,识别 `var i = init; while i < bound { ...; i = i + k }` 归纳循环
  (`<=` 界仅限常量/区间界——`i <= v` 收缩为 `i < v + 1`;`i <= len` 不蕴含 `i < len`,len 界拒绝 `<=`;bound 为非名字表达式时等价接受翻向形态 `while bound > i`;k 为 >= 0 字面量或循环域内未被重绑且值域可证 >= 0 的名字——常量/ValueFlow 区间下界/len 链,自增即 k = 1 特例;init >= 0 且 bound 追到 len(xs) 或常量 k、xs 循环域内无重绑、i 无旁写),
  给 body 内证明生效前缀中的 `xs[i]` 读/写就地置位;`for i in 0..len(xs)` 经
  LowerFor 下降后同构命中;`len` 快照与循环证明按绑定实例关联——名字在证明区间内
  被重绑(重绑一律先让旧事实失效,含别的名字里 `len` 的快照)或被内层同名声明遮蔽,
  证明不命中(覆盖测试:`test/core/CheckedBoundsTest.kt` 的
  `rebindAndShadowingInvalidateLenSnapshotsAndLoopProofs`);越界语义不变,
  未证明位保持 rt 检查;
  string 下标 `rt_str_at`、标量长度 `rt_str_len`。
- **struct 与 FFI**：普通 struct 的标量字段按声明序 + 自然对齐排布，槽为真实宽度
  （任意 2..65536 位整型、`f32`/`f64`、`char`、`bool` 按 i32 约定、ffi struct 内联 C 字节），
  经 `rt_field_slot` + 显式对齐的类型化 load/store 读写；含对象字段的 struct 走 MIXED 掩码槽。
  `ffi struct` 按 C 布局生成 `LowType.Struct`，普通 struct 与同布局 ffi struct 之间经隐式视图传参/返回，
  LLVM 侧以 byval/sret 属性传递；`ffi fun`/`ffi act` 名字直译（不加 `fn_` 前缀），
  `ffi` 调用与普通调用的整型实参按签名宽度适配。
- **指针与 pin**：`ptr[]` 下降为 `CoreDerefExpr` -> `LowLoad`（只接受 `&T`，`*T` 须先显式转换）；
  `pin x` / `pin x = expr` 内的 `x` 在 Check 改写引用类型为 `&T`，下降时名字直接取绑定槽地址而不加载，
  保证指针指向被钉对象的稳定存储。
- **所有权**（详见下节不变量）：owned 按值语义接管、borrow 走 `LowRetain`、
  `CoreLastUse` move 位点直接转移；变异点按需 `LowCow`（`CoreUniq` skip 命中即免
  复制）；`inout` 参数 inout ABI 传绑定槽地址（`LowType.Ptr(T)`），可失败 `inout` 对象
  参数入口 `LowClone`，成功提交 / 失败回滚按最外层 tag 决定；`var` 参数是局部副本，
  普通按值 ABI 传参，不写回。
- **闭包**：lambda lifting 成独立低层函数（`env` 在 0 号参数），统一 `(env, params...)`
  ABI；entry 把捕获经 `LowEnvLoad` 快照进本地槽，嵌套捕获沿 entry 快照传递；创建点
  `LowClosureCreate`（对象捕获与 Result 载荷 retain，带引用的 lambda 生成 `drop(env)`）。
  env 是 8 字节槽的栅格，捕获值按 `EnvCaptureLayout` 逐槽落位——Result / 动态界视图
  按字段拆开，128 位标量占 2 槽；堆闭包与栈闭包共用同一布局；
  `leave` 是 lambda 帧提前返回；函数值调用拆闭包后 `LowCallIndirect`；具名函数值经
  adapter 闭包转发（按函数名缓存）。
- **非局部退出**（显式传播模型）：模块级 `rt_nl_pending` 全局（无需求时零开销）；
  目标函数 entry 分配 NlRet 帧；闭包 env 前置 nl 槽，嵌套 lambda 沿 env 链传递目标
  帧指针；lambda 内 `return` / `fail` 打包写 NlRet、置 pending、按零值返回；每个调用
  点后检查——本帧命中则按 ok/err 提交或回滚 inout 并返回真实结果，否则归还引用、
  释放本地、按零值上抛。
- **跨 lambda 的 break/continue** 复用同一通道：被指向的循环在入口分配控制帧
  `{pending, kind}`（入口块栈槽），指针经各层 lambda 的 env 转发；lambda 内的跳转写
  控制帧、置 pending、按零值返回。调用点的接力检查先查本帧活动循环的控制帧（由内
  向外），命中则清标记、释放调用点临时与循环体内的 owned 绑定，跳到循环出口（break）
  或步进/条件（continue）；未命中再按上面的流程查退出帧。局部 `break`/`continue`
  仍是结构化跳转；没有被跨 lambda 指向的循环不分配控制帧，调用点也不生成这些分支。
- **按位/移位**：`&`/`|`/`^`/`!` 直译 LowBinOp（整数按位非 `!` 在 Desugar 展开为 `xor` 全 1 掩码——有符号类型取 `-1`、无符号类型取 `2^w-1`，零专属节点；循环移位走 `FShl`/`FShr`）；移位量恒
  i32，下降时按左操作数宽度 Trunc/ZExt/SExt 适配（LLVM 要求移位量与操作数同宽），`>>` 按符号性
  选 AShr/LShr。
- **内建**：`print`（≤32 位走 `rt_print_i32`、有符号 33..64 位走 `rt_print_i64`、
  u64 与 >64 位按需生成 `__print_bits{N}_{s|u}`）、`len` / `array` / `bytes` / `str` / `chr` /
  `codepoint` / `is_ascii`；UFCS 调用（含 inout 首参）；`def` 任意宽度整型常量折叠（BigInteger）。

## 所有权不变量

这些是下降必须维持的正确性规则（ASan/LSan 全量验证）：

- 字段 / 下标 / tag / 载荷读取对 owned（move）接收者**先读取后释放**；
- 调用点的 owned 临时释放是**调用点局部**登记；Result 按有效分支释放；
- UFCS 的 inout 首参**先判定再取槽地址**；
- `Result.ok/err` 构造返回 owned；borrow 的 Result 出块前 `retainResult`；
- 块值只有最后一条非 Unit 表达式语句是值，中间表达式值立即释放；
- match 载荷等借用绑定不接管引用；闭包是 rt 堆对象（`rt_clone` 对闭包即 retain 共享）；
- `Builder.finish`：Unit 返回的隐式 return 合法；未终结且从入口不可达的块是死块（可达性对常量条件分支只走必然执行的一侧；双臂 return 的 if 合并块、全臂发散的 match 之后等，含死块的下游），补 `LowUnreachable`；非 Unit 的可达未终结块断言失败（Check 出口覆盖已保证不存在）。

## 当前边界

- `CoreUniq` 的 uniqueCalls 调用特化未下降（skip 收敛后不再需要它维持正确性，属优化项）；
- 非局部传播路径丢弃中间帧 `inout` 写回；
- 向量族节点已定义，`LowCheck` 校验与 `LowToLlvm` 翻译已实现；Core→Low 下降尚未产生向量指令（覆盖测试：`test/backend/VectorLoweringTest.kt`）。`InlineLambda` pass（强制内联与块复制重写）处于未实施状态。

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
- 不包含宏、DSL、名字解析、类型推断等高层次信息。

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

## 节点清单

节点定义在 `src/ast/low/` 的四个文件（`LowType.kt` / `LowValue.kt` / `LowAst.kt` / `LowTerminator.kt`；
值形态另有 `LowFuncRef` / `LowGlobalRef` / `LowConstString` / `LowConstStrObj` / `LowConstArray`；向量族已定义、下降方待接入）。

### 类型

```kotlin
sealed interface LowType {
    /** 任意宽度标量整数；符号性在操作/比较/转换里，不在类型里。 */
    data class Int(val width: kotlin.Int) : LowType

    /** IEEE 754 格式：16/32/64/128 位。 */
    data class Float(val width: kotlin.Int) : LowType

    data class Ptr(val pointee: LowType? = null) : LowType

    data class Struct(val name: String, val fields: List<LowType>) : LowType
    data class Array(val elem: LowType, val size: kotlin.Int) : LowType
    /** vararg 位（仅 ffi declare/调用；实参照常列出，ABI 归 LLVM）。 */
    data class Func(val params: List<LowType>, val ret: LowType?, val vararg: Boolean = false) : LowType

    /** Result 的结构化表示：tag / ok / err 三个字段。 */
    data class Result(val ok: LowType, val err: LowType) : LowType

    /** 向量：iN*M 即 LowType.Vector(LowType.Int(N), M)。 */
    data class Vector(
        val elem: LowType,
        val lanes: kotlin.Int,
        /** 预留给 LLVM <vscale x M x T>。 */
        val scalable: Boolean = false,
    ) : LowType
}

val LowI1 = LowType.Int(1)
val LowI8 = LowType.Int(8)
val LowI32 = LowType.Int(32)
val LowI64 = LowType.Int(64)
val LowF32 = LowType.Float(32)
val LowF64 = LowType.Float(64)
```

`LowType.effectiveBits` 统计类型值本身所需的有效 bit 数，不含 ABI 对齐和填充：
标量取声明宽度，指针按当前后端的 64 位目标计，struct / array / vector 递归累加字段与
元素，`Result` 按 `{ i32 tag, ok, err }` 布局累加，函数类型按不可存储值计 0，
可伸缩向量按 vscale=1 计下界。

说明：

- 不在这里做 flat / boxed 选择，Core 阶段已经决定并写入类型描述。
- 指针没有 LLVM 那样的 pointee 类型要求，但草案仍保留可选 pointee 方便校验。
- `iN` / `uN` 的符号性不放在类型上，和 LLVM IR 一致；`Add` / `Sub` / `Mul` 这类不区分符号的操作不需要复制。
- `bool` 标量是 `LowI1`，掩码向量是 `LowType.Vector(LowI1, M)`。

### 整数符号性与操作

符号性枚举 `Signedness` 取自 `lumos.ast`，与 Core 层共用：

```kotlin
enum class LowBinOp {
    Add, Sub, Mul, SDiv, UDiv, SRem, URem, Shl, LShr, AShr, And, Or, Xor,
    /** 循环移位（LLVM fshl/fshr intrinsics）：移位量 mod 宽度，超界安全。 */
    FShl, FShr,
}

enum class LowCmpPred {
    Eq, Ne,
    Slt, Sle, Sgt, Sge,
    Ult, Ule, Ugt, Uge,
}

enum class LowCastKind {
    Trunc, ZExt, SExt, BitCast, PtrToInt, IntToPtr,
    SIToFP, UIToFP, FPToSI, FPToUI, FpExt, FpTrunc,
}
```

`FPToSI` / `FPToUI` 在发射层展开为边界比较与 `select`：有限值向零截断并饱和，NaN 转为 0，Inf 饱和到目标两端；
边界使用排他上界 `2^k`，避免 `INT_MAX` 经浮点近似后产生边界误判，未选中的裸 `fptosi/fptoui` poison 不向外传播。
浮点常量由 `IeeeValue` 保存精确位模式，经同宽整数常量加 `LLVMConstBitCast` 发射；`LowFNeg` 直接映射 `fneg`，`!=` 使用 unordered-not-equal。
算术与 `FpExt` / `FpTrunc` 的结果经 NaN 规范化，统一为正的 quiet-NaN，避免常量折叠改变 `bitcast` 可观察的载荷位。

布局和 ABI 提升由 `LowType.Int(width)` 推导，不写死在类型里：

```kotlin
data class LowIntLayout(
    val storageBytes: Int,
    val align: Int,
)
```

### 模块 / 函数 / 基本块

```kotlin
data class LowModule(
    val globals: List<LowGlobal>,
    val functions: List<LowFunction>,
)

data class LowGlobal(
    val name: String,
    val type: LowType,
    val init: LowValue?,
    val section: String? = null,   // 输出段名（@section）
    val exported: Boolean = false, // ffi val 导出：external linkage + llvm.used
    val constant: Boolean = false, // 只读数据面（链接期常量等）
)

data class LowFunction(
    val name: String,
    val params: List<LowParam>,
    val ret: LowType?,
    val frameId: Int?,               // 对应 Core 的函数帧或 lambda 帧
    val blocks: List<LowBlock>,
    val isClosureBody: Boolean,
    val isFfi: Boolean = false,      // 名字直译、不加 fn_ 前缀；无函数体则仅 declare
    val isVariadic: Boolean = false, // vararg（仅 ffi）
    val isRuntime: Boolean = false,  // @runtime 协议函数
    val externName: String? = null,  // @symbol("c_name") 覆盖外部符号名
)

data class LowParam(
    val name: String,
    val type: LowType,
    val ownership: Ownership,
    val byval: Boolean = false, // ffi byval 内存传递
    val sret: Boolean = false,  // ffi sret 隐藏返回指针（首参）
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

/** width <= 64 的整型常量。 */
data class LowConstInt(val value: Long, val type: LowType.Int) : LowValue
data class LowConstFloat(val value: IeeeValue, val type: LowType.Float) : LowValue

/** width > 64 的整型常量；任意精度整数。 */
data class LowConstWide(val value: java.math.BigInteger, val type: LowType.Int) : LowValue

data class LowConstNull(val type: LowType) : LowValue

/** 直接函数引用；用于 LowCall 的 callee。 */
data class LowFuncRef(val name: String, val type: LowType.Func) : LowValue

/** 全局变量引用；字符串字节全局等。 */
data class LowGlobalRef(val name: String, val type: LowType) : LowValue

/** 全局字符串字节；仅用作 LowGlobal.init。 */
data class LowConstString(val value: String) : LowValue

/** 静态字符串 Obj（rc 哨兵的编译期常量对象）；仅用作 LowGlobal.init。 */
data class LowConstStrObj(val value: String) : LowValue

/** 常量数组初始化式（元素为标量常量或嵌套数组）；仅用作 LowGlobal.init。 */
data class LowConstArray(val elems: List<LowValue>) : LowValue

data object LowUnitValue : LowValue
```

指令：

```kotlin
sealed interface LowInst

/** 只在需要取地址、可变局部（var）、或环境字段时使用。 */
data class LowAlloca(val result: LowTemp, val type: LowType, val name: String?) : LowInst
data class LowLoad(val result: LowTemp, val ptr: LowValue, val type: LowType, val align: Int? = null) : LowInst
data class LowStore(val ptr: LowValue, val value: LowValue, val align: Int? = null) : LowInst
data class LowGep(
    val result: LowTemp,
    val base: LowValue,
    val indices: List<LowValue>,
    val byteIndexed: Boolean = false, // false 字段索引（structGep）；true 按元素字节寻址
) : LowInst

data class LowBin(val result: LowTemp, val op: LowBinOp, val left: LowValue, val right: LowValue) : LowInst
data class LowCmp(val result: LowTemp, val pred: LowCmpPred, val left: LowValue, val right: LowValue) : LowInst
data class LowCast(val result: LowTemp, val value: LowValue, val to: LowType, val kind: LowCastKind) : LowInst
data class LowSelect(val result: LowTemp, val cond: LowValue, val thenValue: LowValue, val elseValue: LowValue) : LowInst

data class LowCall(
    val result: LowTemp?,
    val callee: LowValue,
    val args: List<LowValue>,
    val resultOwned: Boolean = true,   // 指针型结果是否是需要释放的引用(false = 非对象的指针值)
) : LowInst

data class LowCallIndirect(
    val result: LowTemp?,
    val fn: LowValue,
    val env: LowValue?,          // 闭包调用时的环境
    val args: List<LowValue>,
    val resultOwned: Boolean = true,   // 语义同 LowCall.resultOwned
) : LowInst

/** 裸系统调用：args[0] 是调用号，其余是寄存器实参（≤6 个，均 64 位）；架构相关发射在 LowToLlvm，当前只支持 x86_64。 */
data class LowSyscall(val result: LowTemp, val args: List<LowValue>) : LowInst

/** 闭包创建：分配环境（共 envSlots 个 8 字节槽）、保存捕获、写入函数指针和 drop 函数。 */
data class LowClosureCreate(
    val result: LowTemp,
    val fn: LowValue,
    val captures: List<LowCaptureStore>,
    val dropFn: LowValue?,
    val envSlots: Int = captures.size,
) : LowInst

/** 捕获的一个单元写入 env 的 slot 号槽（≤ 8 字节，或按 align 8 访问的 128 位标量）。 */
data class LowCaptureStore(
    val value: LowValue,
    val type: LowType,
    val ownership: Ownership,
    val slot: Int,
)

/** 环境读取 / 写入；闭包体内访问捕获或 nl 字段。 */
data class LowEnvLoad(val result: LowTemp, val env: LowValue, val index: Int, val type: LowType) : LowInst
data class LowEnvStore(val env: LowValue, val index: Int, val value: LowValue) : LowInst

data class LowRetain(val value: LowValue, val type: LowType) : LowInst
data class LowRelease(val value: LowValue, val type: LowType) : LowInst
data class LowClone(val result: LowTemp, val value: LowValue, val type: LowType) : LowInst
data class LowCow(val result: LowTemp, val ptr: LowValue, val type: LowType) : LowInst

/** 逐元素算术；符号性仍在 op 里。 */
data class LowVectorBin(
    val result: LowTemp,
    val op: LowBinOp,
    val left: LowValue,
    val right: LowValue,
    val type: LowType.Vector,
) : LowInst

/** 逐元素比较，结果类型是 i1 向量掩码。 */
data class LowVectorCmp(
    val result: LowTemp,
    val pred: LowCmpPred,
    val left: LowValue,
    val right: LowValue,
    val type: LowType.Vector,
) : LowInst

data class LowVectorSelect(
    val result: LowTemp,
    val cond: LowValue,
    val thenValue: LowValue,
    val elseValue: LowValue,
    val type: LowType.Vector,
) : LowInst

data class LowVectorSplat(
    val result: LowTemp,
    val scalar: LowValue,
    val type: LowType.Vector,
) : LowInst

data class LowVectorExtract(
    val result: LowTemp,
    val vector: LowValue,
    val index: Int,
) : LowInst

data class LowVectorInsert(
    val result: LowTemp,
    val vector: LowValue,
    val scalar: LowValue,
    val index: Int,
) : LowInst

data class LowVectorShuffle(
    val result: LowTemp,
    val left: LowValue,
    val right: LowValue,
    /** 负数可以表示 undef。 */
    val mask: List<Int>,
    val type: LowType.Vector,
) : LowInst

enum class LowVectorReduceKind { Add, Mul, Min, Max, And, Or, Xor }

data class LowVectorReduce(
    val result: LowTemp,
    val vector: LowValue,
    val kind: LowVectorReduceKind,
) : LowInst

data class LowVectorCast(
    val result: LowTemp,
    val value: LowValue,
    val from: LowVector,
    val to: LowVector,
    val kind: LowCastKind,
) : LowInst
```

向量内存访问直接复用带 `align` 的 `LowLoad` / `LowStore`。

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

## 向量类型策略

向量作为 Low-level 的一等值类型，目标是保留足够的语义给 LLVM 做本机 SIMD 选择：

- `iN*M` -> `LowType.Vector(LowType.Int(N), M)`。
- `f32*4` -> `LowType.Vector(LowF32, 4)`。
- 掩码 -> `LowType.Vector(LowI1, M)`。
- 指针向量使用 `LowType.Vector(LowType.Ptr(...), M)`；对象向量的所有权规则见 §未选择方案。
- `scalable` 预留给 LLVM 的 `<vscale x M x T>`，第一版固定 `lanes`。

分工：

- Standard / Core 负责向量语义、逐元素规则、splat、掩码、归约和 shuffle 的表达。
- Core -> Low 保留向量操作，不在下降阶段手工标量化。
- LLVM 负责本机 SIMD 选择；对不支持或不友好的宽度 / lane 数，先让 LLVM legalize。
- 本机宽度控制由 late `LegalizeVectors` pass 承担；类型系统保持目标无关。

## 闭包转换方案

Core 中的：

```kotlin
data class CoreLambdaExpr(
    val frameId: Int,
    val captures: List<CoreCapture>,
    val exitTarget: CoreFrame.Function?,
    val hasNonLocalExit: Boolean,
    val forwardLoops: List<Int>,   // 跨 lambda 的 break/continue 要转发的目标循环
    val inlinePolicy: InlinePolicy,
    ...
)
```

在 Core -> Low-level 阶段会变成：

1. 一个独立的低层函数：
   ```text
   lambda_7(env: ptr, x: i32) -> i32
   ```
2. 一个环境块——8 字节槽的栅格，而不是字段紧凑排列的结构体：
   ```text
   LambdaEnv_7 {
     slot 0:   nl?,        // 有非局部退出时才有
     ...:      转发的 lambda 退出帧指针 / 目标循环控制帧指针（每个目标一槽，排在 nl 之后、捕获之前）
     slot k:   tag         // Result 捕获 { tag, ok, err } 按字段拆开，各占一槽
     slot k+1: ok
     slot k+2: err
     slot k+3: cap_n       // 不超过 64 位的标量各占一槽
     slot k+4: cap_s
     slot k+5: cap_big     // 128 位标量占连续 2 槽
     slot k+6: (cap_big 高半部分)
     ...
   }
   ```
3. 调用点：
   - `ClosureCreate` 分配环境并 retain 捕获对象与 Result 的有效载荷（按 tag）；
   - `CallIndirect` 或 `ClosureCall` 传环境调用。

env 的捕获布局（`EnvCaptureLayout`，创建侧 / lambda 体 / drop 三处共用的唯一规则）：
叶子标量占 `ceil(位宽 / 64)` 个槽；聚合（`Result`、动态界视图这类 `{addr, len}`）按字段
拆开逐槽存放，字段本身是聚合则递归。布局只取决于类型形状，与目标 ABI 的聚合布局无关，
捕获顺序取首个使用点的顺序。捕获 `Result` 时环境持有其**有效载荷**的一份引用（构造点按
tag retain，闭包释放时 drop 按同一 tag 释放；载荷全是纯值的 Result 没有 rc 账目，也不配
drop 函数）。栈闭包（`env.stk`）是栈上的同一种槽栅格。

`exitTarget` 和 `hasNonLocalExit` 决定是否在环境中放入 `nl` 字段，以及非局部退出时写哪个目标帧；
`forwardLoops` 决定要转发哪些目标循环的控制帧指针（槽序即列表下标）。

## `CoreExitStmt` 的下降

Core 中退出是：

```kotlin
CoreExitStmt(target: CoreFrame, effect: ExitEffect, value)
```

到 Low-level 时有两条路：

### 未内联

- 目标是当前具名函数：
  - `Success` -> `RETURN value` 或返回 Result；
  - `Fail` -> 构造 `Result.err` 后 `RETURN`。
- 目标是最近具名函数，但当前在 lambda 内：
  - 写目标帧的 `pending` / `value` / `ok`；
  - `RETURN` 当前 lambda 的零值；
  - 调用点检查 pending 并沿调用链传播。
- 目标是当前 lambda：
  - `Success` -> 返回当前 lambda 的返回值；
  - `Fail` -> 目前不合法。
- 目标是循环帧（跨 lambda 的 `break` / `continue`）：
  - 写目标循环控制帧的 `pending` / `kind`（1 = break，2 = continue）；
  - 置模块 pending，`RETURN` 当前 lambda 的零值；
  - 调用点检查 pending：本帧有活动循环的控制帧命中则释放并跳到循环出口/步进，否则沿调用链继续传播。

### 强制内联 / 跨 lambda 返回

在 CFG 层有一个 `InlineLambda` pass：

- 复制 lambda 体基本块；
- 分配新的块标签；
- 把 `leave` 的目标改成调用点的 continuation 块；
- 把指向被内联帧的 `return` / `fail` 改成对目标 exit block 的 `LowBr`；
- 目标帧未参与内联时，退出走非局部传播。

`@inline` 会把函数 / lambda 记为 `InlinePolicy.ForceInline`。
`InlineLambda` pass 处于未实施状态；
Check 对 `@inline` 发警告（记为策略但本次未内联），`CoreToLow` 按普通调用 / 闭包下降。
该 pass 落地后，`ForceInline` 成为必须内联的硬约束。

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

## 未选择方案

- 向量 legalize 的归属。路线 A，完全交给 LLVM；路线 B，增加 late `LegalizeVectors` pass 处理本机宽度 / lane 数。
- 向量 ABI。路线 A，参数按寄存器传递，`align` 显式声明；路线 B，参数按内存传递，`align` 由布局推断。
- 对象 / 指针向量的所有权与引用计数语义。路线 A，第一版限定为标量向量，对象向量点名拒绝；路线 B，定义引用槽与 retain/release 规则后开放。
- `InlineLambda` 的阶段位置。路线 A，放在 CFG 之后，跨多层退出经非局部传播；路线 B，在 Core 层先做部分帧消除，再在 CFG 层内联。
