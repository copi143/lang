package lumos.sema

import lumos.ast.NumArith
import lumos.ast.SemaType

/**
 * 内建根的名称树(%% 前缀路径的解析目标;docs/name-system.md §4)。
 *
 * 树形归置:类型在 `%%types.*`(num/logic/text/name/err),原语函数在
 * `%%num`/`%%text`/`%%array`/`%%io`。函数树只登记**路径 → 裸名**,符号本体
 * 仍在 Check 的函数名录(单一注册源);类型树从 [BuiltinTypes] 派生,
 * `%%` 路径恒指向编译器内嵌物——不可替换、不可 shadow。
 */
object BuiltinTree {

    /** 类型路径 → SemaType(数值族按名生成:types.num.i72 等任意宽度可达)。 */
    val types: Map<List<String>, SemaType> by lazy {
        val m = mutableMapOf<List<String>, SemaType>()
        for ((name, sema) in BuiltinTypes.byName) {
            val path = when {
                sema is SemaType.Bits -> listOf("types", "num", name)
                sema == SemaType.Bool -> listOf("types", "logic", "bool")
                sema == SemaType.Char -> listOf("types", "text", "char")
                sema == SemaType.Str -> listOf("types", "text", "string")
                sema == SemaType.Name -> listOf("types", "name")
                else -> null
            } ?: continue
            m[path] = sema
        }
        // 错误变体(as?/parse 的内建错误类型;注入为普通 variant)。
        m[listOf("types", "err", "CastErr")] = SemaType.Variant("CastErr")
        m[listOf("types", "err", "ParseErr")] = SemaType.Variant("ParseErr")
        m
    }

    /** 类型路径解析(生成式:types.num.iN/uN 按名生成,与 BuiltinTypes.byName 同源)。 */
    fun typeAt(segments: List<String>): SemaType? =
        types[segments] ?: run {
            // 任意宽度:%%types.num.i72 之类按名生成。
            if (segments.size == 3 && segments[0] == "types" && segments[1] == "num") {
                BuiltinTypes.byName[segments[2]]
            } else null
        }

    /** 函数路径 → 符号本体(树是根:恒可达,不受用户 shadow 影响)。 */
    val funcs: Map<List<String>, lumos.ast.BuiltinSymbol> = buildMap {
        val byBare = builtinFuncSymbols
        for (n in listOf("abs", "min", "max")) put(listOf("num", n), byBare.getValue(n))
        for (n in listOf(
            "len", "substr", "find", "contains", "starts_with", "ends_with",
            "upper", "lower", "trim", "chr", "codepoint", "is_ascii", "str", "bytes", "parse",
        )) put(listOf("text", n), byBare.getValue(n))
        for (n in listOf("array", "push", "concat", "slice")) put(listOf("array", n), byBare.getValue(n))
        put(listOf("io", "print"), byBare.getValue("print"))
    }

    /** 默认预导入的文档化形态(裸名 → 内建路径;期 1 裸名行为等价于既有名录)。 */
    val defaultPrelude: Map<String, List<String>> by lazy {
        buildMap {
            for ((path, sema) in types) {
                when (sema) {
                    SemaType.Bool -> put("bool", path)
                    SemaType.Char -> put("char", path)
                    SemaType.Str -> put("string", path)
                    SemaType.Name -> put("name", path)
                    // 浮点的裸名是 fNN(尾段统一登记),不占 i/u 名位。
                    is SemaType.Bits -> if (sema.arith != NumArith.Float) put(
                        (if (sema.arith == NumArith.Unsigned) "u" else "i") + sema.width,
                        path,
                    )
                    else -> {}
                }
            }
            put("f32", listOf("types", "num", "f32"))
            put("f64", listOf("types", "num", "f64"))
            funcs.forEach { (path, sym) -> put(sym.name, path) }
        }
    }
}
