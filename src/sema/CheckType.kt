package lumos.sema

import lumos.ast.*
import lumos.ast.standard.*
import lumos.diag.Category
import java.util.*
import kotlin.collections.*

/**
 * 类型解析:TypeAst → SemaType([resolveType])与数值域助手
 * (宽度白名单/后缀表/值域/类型名)。类壳与相位驱动见 Check.kt。
 */

internal fun Check.resolveType(ast: TypeAst, returnPosition: Boolean = false): SemaType = when (ast) {
    is FunType -> {
        val params = ast.params.map { resolveType(it) }
        val ret = ast.ret?.let { resolveType(it) } ?: SemaType.Unit
        SemaType.Fun(params, ret, Color.Fun, ret is SemaType.Or)
    }

    is ActType -> {
        val params = ast.params.map { resolveType(it) }
        val ret = ast.ret?.let { resolveType(it) } ?: SemaType.Unit
        SemaType.Fun(params, ret, Color.Act, ret is SemaType.Or)
    }

    is NamedType -> {
        // 类型名统一从标识符解析（词法不再有类型专词）：数值书写(i8/u16/f32…)按宽度白名单映射。
        bitsTypeOf(ast.name)?.let { return it }
        when {
            ast.name == "bool" -> SemaType.Bool
            ast.name == "Unit" -> SemaType.Unit
            ast.name == "name" -> SemaType.Name
            ast.name == "Result" -> {
                if (ast.args.size != 2) {
                    diagnostics.error(Category.Result, ast.span, "Result 必须有两个类型参数 Result<T, E>")
                    SemaType.Error
                } else {
                    val ok = resolveType(ast.args[0])
                    val err = resolveType(ast.args[1])
                    if (ok is SemaType.Mark || err is SemaType.Mark) {
                        diagnostics.error(Category.Result, ast.span, "标记不能出现在 Result 里")
                        SemaType.Error
                    } else SemaType.Or(ok, err)
                }
            }

            ast.name == "char" -> SemaType.Char
            ast.name == "string" -> SemaType.Str
            ast.name.firstOrNull() in setOf('i', 'u', 'f') && ast.args.isEmpty() -> {
                diagnostics.error(Category.Unimplemented, ast.span, numericWidthError(ast.name))
                SemaType.Error
            }

            ast.args.isNotEmpty() -> {
                diagnostics.error(Category.Unimplemented, ast.span, "泛型第一版未实现")
                SemaType.Error
            }

            ast.name in structs -> SemaType.Struct(ast.name)
            ast.name in variantTypes -> SemaType.Variant(ast.name)
            ast.name in enumTables -> SemaType.Variant(ast.name)
            ast.name in marks -> SemaType.Mark(ast.name)
            else -> {
                diagnostics.error(Category.Name, ast.span, "未知类型 ${ast.name}")
                SemaType.Error
            }
        }
    }

    is SliceType -> {
        val inner = resolveType(ast.inner)
        if (inner !is SemaType.Error && !inner.isArrayElemAllowed) {
            diagnostics.error(Category.Unimplemented, ast.span, "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)")
            SemaType.Error
        } else {
            SemaType.Array(if (inner is SemaType.Error) SemaType.I32 else inner)
        }
    }

    is PtrType, is ArrayType, is AddrType -> {
        diagnostics.error(Category.Unimplemented, ast.span, "指针/切片/Addr 第一版未实现")
        SemaType.Error
    }

    is ParenType -> resolveType(ast.inner, returnPosition)
    is OrType -> {
        if (!returnPosition) diagnostics.error(
            Category.Result, ast.span, "T or E 只能用于函数返回位置；存储结果请使用 Result<T, E>"
        )
        val ok = resolveType(ast.ok)
        val err = resolveType(ast.err)
        if (ok is SemaType.Mark || err is SemaType.Mark) {
            diagnostics.error(Category.Result, ast.span, "标记不能出现在 T or E 里")
            SemaType.Error
        } else SemaType.Or(ok, err)
    }
}

/** 数值类型书写 -> Bits;整数宽度 {8,16,32,64,128}(i/u 两系;>64 位打印走生成的 __print_bits),浮点 {32,64}。 */
private val intWidths = setOf(8, 16, 32, 64, 128)

internal val intSuffixes = listOf("i8", "i16", "i32", "i64", "i128", "u8", "u16", "u32", "u64", "u128")

internal fun Check.bitsTypeOf(name: String): SemaType.Bits? {
    if (name.length < 2 || name.drop(1).any { !it.isDigit() }) return null
    val width = name.drop(1).toIntOrNull() ?: return null
    val arith = when (name.first()) {
        'i' -> NumArith.Signed
        'u' -> NumArith.Unsigned
        'f' -> NumArith.Float
        else -> return null
    }
    val legal = if (arith == NumArith.Float) width == 32 || width == 64 else width in intWidths
    if (!legal) return null
    return if (arith == NumArith.Float) {
        SemaType.Bits(width, bitwise = false, shift = false, arith = arith)
    } else {
        SemaType.Bits(width, bitwise = true, shift = true, arith = arith)
    }
}

internal fun Check.numericWidthError(name: String): String {
    val kind = when (name.firstOrNull()) {
        'f' -> "浮点"
        'i' -> "有符号整数"
        'u' -> "无符号整数"
        else -> "数值类型"
    }
    val legal = if (name.firstOrNull() == 'f') "f32/f64" else intSuffixes.joinToString("/")
    return "第一版${kind}宽度只支持 $legal：$name"
}

internal fun Check.typeNameOf(bits: SemaType.Bits): String =
    (if (bits.arith == NumArith.Unsigned) "u" else "i") + bits.width

internal fun Check.fitsInt(v: Long, bits: SemaType.Bits): Boolean = bits.width > 64 || when (bits.arith) {
    NumArith.Unsigned -> v >= 0 && (bits.width == 64 || v < (1L shl bits.width))
    NumArith.Signed -> when (bits.width) {
        64 -> true
        else -> v in (-(1L shl (bits.width - 1))..(1L shl (bits.width - 1)) - 1)
    }

    else -> true
}
