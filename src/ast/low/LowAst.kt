package lumos.ast.low

/**
 * Low-level AST：平台无关、接近 LLVM IR 的中间表示。
 *
 * 当前只是骨架：类型、基本块、值、指令和终结符先定下来，真正的 Core -> Low
 * 下降会逐步补齐。设计说明见 docs/low-level-ast.md。
 */

// ------------------------------------------------------- module / function

data class LowModule(
    val globals: List<LowGlobal>,
    val functions: List<LowFunction>,
)

data class LowGlobal(
    val name: String,
    val type: LowType,
    val init: LowValue?,
    /** 输出段名(`@section`):非 null 时全局放置到该段(纯放置,不含保留)。 */
    val section: String? = null,
    /** `ffi val` 导出:external linkage、符号名直译并登记进 llvm.used。 */
    val exported: Boolean = false,
    /** 只读数据面(constant 标记):链接期常量等编译期定死初值的全局。 */
    val constant: Boolean = false,
)

data class LowFunction(
    val name: String,
    val params: List<LowParam>,
    val ret: LowType?,
    /** 对应 Core 的具名函数帧或 lambda 帧。 */
    val frameId: Int?,
    val blocks: List<LowBlock>,
    val isClosureBody: Boolean,
    /** ffi 外部函数:名字直译 LLVM,不加 `fn_` 前缀,无函数体则仅生成声明。 */
    val isFfi: Boolean = false,
    /** vararg(仅 ffi):declare 与调用点都按 vararg 函数类型发出。 */
    val isVariadic: Boolean = false,
    /** @runtime 协议函数:符号直译(与 ffi 同名纪律,但非导出——模块内直呼)。 */
    val isRuntime: Boolean = false,
    /** `@symbol("c_name")` 的外部符号名:非 null 时覆盖 fn_/直译命名。 */
    val externName: String? = null,
)

data class LowParam(
    val name: String,
    val type: LowType,
    val ownership: Ownership,
    /** ffi byval 内存传递(LLVM byval 属性,类型取 type 的 pointee)。 */
    val byval: Boolean = false,
    /** ffi sret 隐藏返回指针(首参)。 */
    val sret: Boolean = false,
)

enum class Ownership { Owned, Borrowed, Inout }

data class LowBlock(
    val label: String,
    val params: List<LowParam>,
    val instructions: List<LowInst>,
    val terminator: LowTerminator,
)

// ------------------------------------------------------------ instructions

sealed interface LowInst

/** 只在需要取地址、可变参数（var）或环境字段时使用。 */
data class LowAlloca(val result: LowTemp, val type: LowType, val name: String?) : LowInst
enum class LowAtomicOrdering { Relaxed, Acquire, Release, AcqRel, SeqCst }
enum class LowAtomicRmwOp { Xchg, Add, Sub }

data class LowLoad(
    val result: LowTemp,
    val ptr: LowValue,
    val type: LowType,
    val align: Int? = null,
    /** volatile 访问：禁止 LLVM 消除、合并或把该访问改成普通 load。 */
    val volatile: Boolean = false,
    /** 非空时为原子 load；Atomic 继承 Volatile，故调用方同时设置 volatile。 */
    val atomic: LowAtomicOrdering? = null,
) : LowInst

data class LowStore(
    val ptr: LowValue,
    val value: LowValue,
    val align: Int? = null,
    /** volatile 访问：禁止 LLVM 消除、合并或把该访问改成普通 store。 */
    val volatile: Boolean = false,
    /** 非空时为原子 store；Atomic 继承 Volatile，故调用方同时设置 volatile。 */
    val atomic: LowAtomicOrdering? = null,
) : LowInst

data class LowAtomicRmw(
    val result: LowTemp,
    val op: LowAtomicRmwOp,
    val ptr: LowValue,
    val value: LowValue,
    val ordering: LowAtomicOrdering = LowAtomicOrdering.SeqCst,
    val volatile: Boolean = true,
) : LowInst
/** 聚合寻址:byteIndexed=false 字段索引(structGep);true 按元素字节寻址(通用 GEP)。 */
data class LowGep(
    val result: LowTemp,
    val base: LowValue,
    val indices: List<LowValue>,
    val byteIndexed: Boolean = false,
) : LowInst

data class LowBin(val result: LowTemp, val op: LowBinOp, val left: LowValue, val right: LowValue) : LowInst
data class LowFNeg(val result: LowTemp, val value: LowValue) : LowInst
data class LowCmp(val result: LowTemp, val pred: LowCmpPred, val left: LowValue, val right: LowValue) : LowInst
data class LowCast(val result: LowTemp, val value: LowValue, val to: LowType, val kind: LowCastKind) : LowInst
data class LowSelect(
    val result: LowTemp,
    val cond: LowValue,
    val thenValue: LowValue,
    val elseValue: LowValue,
) : LowInst

/** [resultOwned]:指针型结果是否是需要释放的引用。按低层类型分不出来——裸地址 `*T`、不透明外部
 *  类型与 string/数组等对象同为 ptr——由下降层按语义类型填(false = 非对象的指针值,不进引用账目)。 */
data class LowCall(
    val result: LowTemp?,
    val callee: LowValue,
    val args: List<LowValue>,
    val resultOwned: Boolean = true,
) : LowInst

data class LowCallIndirect(
    val result: LowTemp?,
    val fn: LowValue,
    /** 闭包调用时的环境。 */
    val env: LowValue?,
    val args: List<LowValue>,
    /** 指针型结果是否是需要释放的引用(语义同 [LowCall.resultOwned])。 */
    val resultOwned: Boolean = true,
) : LowInst

/** 裸系统调用:args[0] 是调用号,其余是寄存器实参(≤6 个,均 64 位);
 *  架构相关发射(inline asm)在 LowToLlvm,当前只支持 x86_64。 */
data class LowSyscall(val result: LowTemp, val args: List<LowValue>) : LowInst

/**
 * 闭包创建：分配环境、保存捕获、写入函数指针和 drop 函数。env 是 8 字节槽的栅格，
 * 共 [envSlots] 槽：[captures] 的每一项写入各自的 [LowCaptureStore.slot] 号槽——
 * 捕获值按字段拆成 ≤ 8 字节的单元，一个捕获可以占多个槽（尾部捕获的槽数不计入
 * [captures] 的个数，故总槽数显式给出）。
 */
data class LowClosureCreate(
    val result: LowTemp,
    val fn: LowValue,
    val captures: List<LowCaptureStore>,
    val dropFn: LowValue?,
    val envSlots: Int = captures.size,
) : LowInst

/** 捕获的一个单元写入 env 的 [slot] 号槽：类型 ≤ 8 字节，或按 align 8 访问的 128 位标量。 */
data class LowCaptureStore(
    val value: LowValue,
    val type: LowType,
    val ownership: Ownership,
    val slot: Int,
)

/** 环境读取 / 写入；[index] 是 8 字节槽的槽号（闭包体内访问捕获或 nl 字段）。 */
data class LowEnvLoad(val result: LowTemp, val env: LowValue, val index: Int, val type: LowType) : LowInst
data class LowEnvStore(val env: LowValue, val index: Int, val value: LowValue) : LowInst

data class LowRetain(val value: LowValue, val type: LowType) : LowInst
data class LowRelease(val value: LowValue, val type: LowType) : LowInst
data class LowClone(val result: LowTemp, val value: LowValue, val type: LowType) : LowInst
data class LowCow(val result: LowTemp, val ptr: LowValue, val type: LowType) : LowInst

// ----------------------------------------------------------- vector ops

/** 逐元素算术；符号性仍在 op 里。 */
data class LowVectorBin(
    val result: LowTemp,
    val op: LowBinOp,
    val left: LowValue,
    val right: LowValue,
    val type: LowType.Vector,
) : LowInst

/** 逐元素比较，结果通常是 i1 向量掩码。 */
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

data class LowVectorReduce(
    val result: LowTemp,
    val vector: LowValue,
    val kind: LowVectorReduceKind,
) : LowInst

data class LowVectorCast(
    val result: LowTemp,
    val value: LowValue,
    val from: LowType.Vector,
    val to: LowType.Vector,
    val kind: LowCastKind,
) : LowInst
