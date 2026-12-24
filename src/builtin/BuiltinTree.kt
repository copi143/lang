package lumos.builtin

import lumos.ast.BuiltinSymbol
import lumos.ast.NumArith
import lumos.ast.SemaType

/**
 * 内建根的名称树(%% 前缀路径的解析目标;docs/name-system.md §4)。
 *
 * 树形归置：类型在 `%%types.*`(num/logic/text/name/err),原语函数在
 * `%%num`/`%%text`/`%%array`/`%%io`。函数树只登记**路径 → 裸名**,符号本体
 * 仍在 Check 的函数名录(单一注册源);类型树从 [BuiltinTypes] 派生,
 * `%%` 路径恒指向编译器内嵌物——不可替换、不可 shadow。
 */
object BuiltinTree {

    /** 类型路径 → SemaType(数值族按名生成:types.num.i72 等任意宽度可达)。 */
    val types: Map<List<String>, SemaType> by lazy {
        val m = mutableMapOf<List<String>, SemaType>()
        for ((name, sema) in BuiltinTypes.byName) {
            val segments = when (sema) {
                is SemaType.Bits, is SemaType.PhaseInt -> path("types.num.$name")
                SemaType.Bool -> path("types.logic.bool")
                SemaType.Tribool -> path("types.logic.tribool")
                SemaType.Char -> path("types.text.char")
                SemaType.Str -> path("types.text.string")
                SemaType.Unit -> path("types.unit")
                SemaType.Never -> path("types.never")
                else -> continue
            }
            m[segments] = sema
        }
        // 错误 variant(名录派生:%%types.err.* 全员可达,含 MapErr)。
        for (e in BuiltinErrors.all) m[path("types.err.${e.name}")] = SemaType.Variant(e.name)
        m
    }

    /** 类型路径解析(生成式:types.num.iN/uN 按名生成,与 BuiltinTypes.byName 同源)。 */
    fun typeAt(segments: List<String>): SemaType? = types[segments] ?: run {
        // 任意宽度：%%types.num.i72 之类按名生成。仅接受数值族，避免
        // %%types.num.bool / %%types.num.string 借道落到非数值类型（树的形状即语义）。
        if (segments.size == 3 && segments[0] == "types" && segments[1] == "num") {
            (BuiltinTypes.byName[segments[2]] as? SemaType.Bits)
        } else null
    }

    /** 函数路径 → 符号本体(树是根:恒可达,不受用户 shadow 影响;派生自 BuiltinFuncs)。 */
    val funcs: Map<List<String>, BuiltinSymbol> get() = BuiltinFuncs.treeFuncs

    /** 默认预导入的文档化形态(裸名 → 内建路径;期 1 裸名行为等价于既有名录)。 */
    val defaultPrelude: Map<String, List<String>> by lazy {
        buildMap {
            val taken = mutableSetOf<String>()
            fun alias(bare: String, target: List<String>) {
                require(taken.add(bare)) { "默认预导入裸名冲突：$bare -> $target" }
                put(bare, target)
            }

            for ((segments, sema) in types) {
                // 语义域类型(usize/isize)不占 i/u 名位:它们的裸名就是自己的名字
                // (u64 与 usize 是 64 位无符号的两种语义位,数值梯子只认 uNN)。
                val decl = BuiltinTypes.decls[segments.last()]
                when {
                    decl?.semanticDomain == true -> alias(decl.name, segments)
                    sema is SemaType.Bool -> alias("bool", segments)
                    sema == SemaType.Tribool -> alias("tribool", segments)
                    sema is SemaType.Char -> alias("char", segments)
                    sema is SemaType.Str -> alias("string", segments)
                    sema == SemaType.Unit -> alias("unit", segments)
                    sema == SemaType.Never -> alias("never", segments)
                    // 浮点的裸名是 fNN(尾段统一登记),不占 i/u 名位。
                    sema is SemaType.Bits -> if (sema.arith != NumArith.Float) alias(
                        (if (sema.arith == NumArith.Unsigned) "u" else "i") + sema.width,
                        segments,
                    )

                    else -> {}
                }
            }
            alias("f32", path("types.num.f32"))
            alias("f64", path("types.num.f64"))
            funcs.forEach { (segments, sym) -> alias(sym.name, segments) }
        }
    }
}
