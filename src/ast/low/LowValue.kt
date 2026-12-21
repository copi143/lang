package lumos.ast.low

import lumos.shared.num.IeeeValue

sealed interface LowValue

data class LowTemp(val id: Int, val type: LowType) : LowValue
data class LowParamRef(val index: Int, val type: LowType) : LowValue

/** 第一版只覆盖 width <= 64。 */
data class LowConstInt(val value: Long, val type: LowType.Int) : LowValue
data class LowConstFloat(val value: IeeeValue, val type: LowType.Float) : LowValue {
    init {
        require(value.format.width == type.width) { "浮点常量格式 ${value.format.width} 与 Low 类型 ${type.width} 不一致" }
    }
}

/** width > 64 的常量预留；bits 低位在前。 */
data class LowConstWide(val value: java.math.BigInteger, val type: LowType.Int) : LowValue

data class LowConstNull(val type: LowType) : LowValue

/** 直接函数引用；用于 LowCall 的 callee。 */
data class LowFuncRef(val name: String, val type: LowType.Func) : LowValue

/** 全局变量引用；字符串字节全局等。 */
data class LowGlobalRef(val name: String, val type: LowType) : LowValue

/** 全局字符串字节；仅用作 LowGlobal.init。 */
data class LowConstString(val value: String) : LowValue

/** 静态字符串 Obj(rc 哨兵的编译期常量对象);仅用作 LowGlobal.init。 */
data class LowConstStrObj(val value: String) : LowValue

/** 常量数组初始化式(元素为标量常量或嵌套数组);仅用作 LowGlobal.init。 */
data class LowConstArray(val elems: List<LowValue>) : LowValue

/** 常量向量初始化式(元素为标量常量);仅用作 LowGlobal.init。 */
data class LowConstVector(val elems: List<LowValue>) : LowValue

data object LowUnitValue : LowValue

/**
 * 各值形态自带类型字段的单点读取；新增形态只改这里。
 *
 * [LowConstString]、[LowConstStrObj] 与 [LowUnitValue] 不自带类型字段,返回 null——
 * 具体类型由使用方按上下文补齐(检查器放行任意,发射器给 ABI 形态)。
 */
val LowValue.selfType: LowType?
    get() = when (this) {
        is LowTemp -> type
        is LowParamRef -> type
        is LowConstInt -> type
        is LowConstFloat -> type
        is LowConstWide -> type
        is LowConstNull -> type
        is LowFuncRef -> type
        is LowGlobalRef -> type
        is LowConstString -> null
        is LowConstStrObj -> null
        is LowConstArray -> null
        is LowConstVector -> null
        LowUnitValue -> null
    }
