package lumos.ast.low

/**
 * Low-level AST：平台无关、接近 LLVM IR 的中间表示。
 *
 * 当前只是骨架：类型、基本块、值、指令和终结符先定下来，真正的 Core -> Low
 * 下降会逐步补齐。设计说明见 docs/low-level-ast.md。
 */

// ------------------------------------------------------------------ types

sealed interface LowType {
    /**
     * 有效 bit 数：类型值本身需要多少位表示，不含 ABI 对齐和填充。
     *
     * - 标量取声明宽度；指针按当前后端的 64 位目标计；
     * - struct / array / vector 递归累加字段、元素；
     * - Result 按 `{ i32 tag, ok, err }` 布局累加；
     * - 函数类型不是可存储值，计 0；可伸缩向量按 vscale=1 计下界。
     */
    val effectiveBits: kotlin.Int
        get() = when (this) {
            is Int -> width
            is Float -> width
            is Ptr -> 64
            is Struct -> fields.sumOf { it.effectiveBits }
            is Array -> elem.effectiveBits * size
            is Func -> 0
            is Result -> 32 + ok.effectiveBits + err.effectiveBits
            is Vector -> elem.effectiveBits * lanes
        }

    /** 任意宽度标量整数；符号性在操作/比较/转换里。 */
    data class Int(val width: kotlin.Int) : LowType

    /** 任意宽度浮点。 */
    data class Float(val width: kotlin.Int) : LowType

    data class Ptr(val pointee: LowType? = null) : LowType

    data class Struct(val name: String, val fields: List<LowType>) : LowType
    data class Array(val elem: LowType, val size: kotlin.Int) : LowType
    data class Func(val params: List<LowType>, val ret: LowType?) : LowType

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

data class LowIntLayout(val storageBytes: Int, val align: Int)

enum class Signedness { Signed, Unsigned }

enum class LowBinOp {
    Add, Sub, Mul, SDiv, UDiv, SRem, URem, Shl, LShr, AShr, And, Or, Xor,
}

enum class LowCmpPred {
    Eq, Ne, Slt, Sle, Sgt, Sge, Ult, Ule, Ugt, Uge,
}

enum class LowCastKind {
    Trunc, ZExt, SExt, BitCast, SIToFP, UIToFP, FPToSI, FPToUI, FpExt, FpTrunc,
}

enum class LowVectorReduceKind { Add, Mul, Min, Max, And, Or, Xor }

// ------------------------------------------------------- module / function

data class LowModule(
    val globals: List<LowGlobal>,
    val functions: List<LowFunction>,
)

data class LowGlobal(
    val name: String,
    val type: LowType,
    val init: LowValue?,
)

data class LowFunction(
    val name: String,
    val params: List<LowParam>,
    val ret: LowType?,
    /** 对应 Core 的具名函数帧或 lambda 帧。 */
    val frameId: Int?,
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
    val params: List<LowParam>,
    val instructions: List<LowInst>,
    val terminator: LowTerminator,
)

// ------------------------------------------------------------------ values

sealed interface LowValue

data class LowTemp(val id: Int, val type: LowType) : LowValue
data class LowParamRef(val index: Int, val type: LowType) : LowValue

/** 第一版只覆盖 width <= 64。 */
data class LowConstInt(val value: Long, val type: LowType.Int) : LowValue
data class LowConstFloat(val value: Double, val type: LowType.Float) : LowValue

/** width > 64 的常量预留；bits 低位在前。 */
data class LowConstWide(val bits: List<Int>, val type: LowType.Int) : LowValue

data class LowConstNull(val type: LowType) : LowValue

/** 直接函数引用；用于 LowCall 的 callee。 */
data class LowFuncRef(val name: String, val type: LowType.Func) : LowValue

/** 全局变量引用；字符串字节全局等。 */
data class LowGlobalRef(val name: String, val type: LowType) : LowValue

/** 全局字符串字节；仅用作 LowGlobal.init。 */
data class LowConstString(val value: String) : LowValue

data object LowUnitValue : LowValue

// ------------------------------------------------------------ instructions

sealed interface LowInst

/** 只在需要取地址、可变参数、var/mut 参数或环境字段时使用。 */
data class LowAlloca(val result: LowTemp, val type: LowType, val name: String?) : LowInst
data class LowLoad(
    val result: LowTemp,
    val ptr: LowValue,
    val type: LowType,
    val align: Int? = null,
) : LowInst

data class LowStore(val ptr: LowValue, val value: LowValue, val align: Int? = null) : LowInst
data class LowGep(val result: LowTemp, val base: LowValue, val indices: List<LowValue>) : LowInst

data class LowBin(val result: LowTemp, val op: LowBinOp, val left: LowValue, val right: LowValue) : LowInst
data class LowCmp(val result: LowTemp, val pred: LowCmpPred, val left: LowValue, val right: LowValue) : LowInst
data class LowCast(val result: LowTemp, val value: LowValue, val to: LowType, val kind: LowCastKind) : LowInst
data class LowSelect(
    val result: LowTemp,
    val cond: LowValue,
    val thenValue: LowValue,
    val elseValue: LowValue,
) : LowInst

data class LowCall(
    val result: LowTemp?,
    val callee: LowValue,
    val args: List<LowValue>,
) : LowInst

data class LowCallIndirect(
    val result: LowTemp?,
    val fn: LowValue,
    /** 闭包调用时的环境。 */
    val env: LowValue?,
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

// ------------------------------------------------------------ terminators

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
