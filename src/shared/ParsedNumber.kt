package lumos.shared

/** 带失败通道的解析结果(字符字面量等仍用；数字字面量见 [lumos.shared.num.NumLit])。 */
sealed interface ParsedNumber<out T> {
    data class Ok<out T>(val value: T) : ParsedNumber<T>
    data class Invalid(val reason: String) : ParsedNumber<Nothing>
}
