package lumos.builtin

/**
 * 内建错误 variant 名录——编译器注入的错误类型单一事实源:
 * Check 的声明注入、%% 树的 `types.err.*` 路径、sema/lowering 的错误值构造
 * 全部派生自此(名字拼写不再散落字符串)。
 *
 * 错误 variant 是**单变体、无载荷**(tag 值即变体,flat 单变体的错误载荷即
 * 行号常量 0):形状由 [variant] 定。名字按保留名处理(用户同名声明被
 * 重复检查拦截);裸名可 shadow-free 直用,真身经 `%%types.err.*` 恒可达。
 */
object BuiltinErrors {
    const val CAST = "CastErr"
    const val PARSE = "ParseErr"
    const val MAP = "MapErr"

    data class Decl(
        val name: String,
        /** 单变体名(错误值即 tag,无载荷)。 */
        val variant: String,
        val doc: String,
    )

    val all: List<Decl> = listOf(
        Decl(CAST, "overflow", "as? 的可失败转换溢出(x as? T → T or CastErr)"),
        Decl(PARSE, "invalid", "严格十进制解析失败(text.parse → i32 or ParseErr)"),
        Decl(MAP, "missing", "Map 读下标键缺失(m[k] → V or MapErr)"),
    )

    /** %%types.err.* 的名字域(树路径派生;保留名拦截的用户面)。 */
    val names: Set<String> = all.map { it.name }.toSet()
}
