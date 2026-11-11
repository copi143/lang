package lumos.ast.low

sealed interface LowValue

data class LowTemp(val id: Int, val type: LowType) : LowValue
data class LowParamRef(val index: Int, val type: LowType) : LowValue

/** 第一版只覆盖 width <= 64。 */
data class LowConstInt(val value: Long, val type: LowType.Int) : LowValue
data class LowConstFloat(val value: Double, val type: LowType.Float) : LowValue

/** width > 64 的常量预留；bits 低位在前。 */
data class LowConstWide(val value: java.math.BigInteger, val type: LowType.Int) : LowValue

data class LowConstNull(val type: LowType) : LowValue

/** 直接函数引用；用于 LowCall 的 callee。 */
data class LowFuncRef(val name: String, val type: LowType.Func) : LowValue

/** 全局变量引用；字符串字节全局等。 */
data class LowGlobalRef(val name: String, val type: LowType) : LowValue

/** 全局字符串字节；仅用作 LowGlobal.init。 */
data class LowConstString(val value: String) : LowValue

data object LowUnitValue : LowValue
