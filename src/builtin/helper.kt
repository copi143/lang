package lumos.builtin

/**
 * 点分路径 → 段列表（内建树的静态路径使用）。
 *
 * 只服务编译期常量：空串、空段（如 `a..b` / `a.`）都属于名录书写错误，
 * 必须当场点名而不是带着空段继续查表（否则路径会静默变成另一个键）。
 */
internal fun path(dotted: String): List<String> {
    val segments = dotted.split('.')
    require(segments.none { it.isEmpty() }) { "非法内建路径（含空段）：\"$dotted\"" }
    return segments
}
