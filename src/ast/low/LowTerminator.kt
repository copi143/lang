package lumos.ast.low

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
