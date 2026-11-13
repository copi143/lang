package lumos.ast

/**
 * 类型转换的语义分类(六类;属性矩阵见 docs/conversions.md):
 *  - [ValuePreserving] 值保持:抽象值不变,来回还原(如 i8→i32、i32→f64);
 *  - [Canonicalizing] 规范化:可能改变值,但来回转换稳定(如 i32→i8 截断、f64→f32 舍入);
 *  - [Reinterpretation] 重解释:底层表示不变,抽象值可能变(如同宽 u32→i32);
 *  - [View] 视图:新对象持源引用并提供不同视图(数值域无生产者,预留);
 *  - [Unrestricted] 无保证:其余转换(预留)。
 */
enum class ConversionKind {
    ValuePreserving, Canonicalizing, Reinterpretation, View, Unrestricted;

    /** 人类可读标签 */
    val label: String
        get() = when (this) {
            ValuePreserving -> "值保持"
            Canonicalizing -> "规范化"
            Reinterpretation -> "重解释"
            View -> "视图"
            Unrestricted -> "无保证"
        }
}
