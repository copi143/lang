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
        // 泛型类型参数:符号化检查/推断期间解析为 Var(单态化时替换)。
        if (ast.args.isEmpty() && ast.name in genericTypeParams) return SemaType.Var(ast.name)
        // 类型名统一从标识符解析(词法无类型专词):内建查 BuiltinTypes 名录,
        // 用户类型查声明表——同一符号域,同名声明在 registerDecls 已按重复拒绝。
        BuiltinTypes.byName[ast.name]?.let { return it }
        when {
            ast.name == "Result" -> {
                if (ast.args.size != 2) {
                    diagnostics.error(Category.Result, ast.span, "Result 必须有两个类型参数 Result[T, E]")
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

            ast.name.firstOrNull() in setOf('i', 'u', 'f') && ast.args.isEmpty() -> {
                diagnostics.error(Category.Unimplemented, ast.span, numericWidthError(ast.name))
                SemaType.Error
            }

            // 泛型 struct 实例化:Box[i32] → 具体声明 Box$i32(字段已替换)。
            ast.args.isNotEmpty() && ast.name in genericStructs ->
                instantiateStructByAst(genericStructs.getValue(ast.name), ast.args, ast.span)

            ast.args.isNotEmpty() -> {
                diagnostics.error(Category.Unimplemented, ast.span, "类型 ${ast.name} 不接受类型实参(或尚未实现泛型)")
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
        if (inner is SemaType.Bits && inner.width > 128) {
            diagnostics.error(Category.Unimplemented, ast.span, "数组元素位宽 ${inner.width} 超过 rt 槽上限(128 位)")
            SemaType.Error
        } else if (inner !is SemaType.Error && !inner.isArrayElemAllowed) {
            diagnostics.error(Category.Unimplemented, ast.span, "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)")
            SemaType.Error
        } else {
            SemaType.Array(if (inner is SemaType.Error) SemaType.I32 else inner)
        }
    }

    is ArrayType -> {
        // 定长数组 [n]T:命名尺寸第一版不支持(需要常量折叠通道,后置)。
        val inner = resolveType(ast.inner)
        val n = ast.size.toIntOrNull()
        if (n == null) {
            diagnostics.error(Category.Unimplemented, ast.span, "定长数组的尺寸第一版仅支持整数字面量(命名常量后置)")
            SemaType.Error
        } else if (n <= 0) {
            diagnostics.error(Category.Type, ast.span, "定长数组的尺寸必须为正(得到 $n)")
            SemaType.Error
        } else if (inner is SemaType.Bits && inner.width > 128) {
            diagnostics.error(Category.Unimplemented, ast.span, "数组元素位宽 ${inner.width} 超过 rt 槽上限(128 位)")
            SemaType.Error
        } else if (inner !is SemaType.Error && !inner.isArrayElemAllowed) {
            diagnostics.error(Category.Unimplemented, ast.span, "数组元素只支持数值标量/bool/char 或对象(string/数组/struct/variant)")
            SemaType.Error
        } else {
            SemaType.Array(inner, n)
        }
    }

    is PtrType, is AddrType -> {
        diagnostics.error(Category.Unimplemented, ast.span, "指针/切片/Addr 第一版未实现")
        SemaType.Error
    }

    is ParenType -> resolveType(ast.inner, returnPosition)
    is OrType -> {
        if (!returnPosition) diagnostics.error(
            Category.Result, ast.span, "T or E 只能用于函数返回位置；存储结果请使用 Result[T, E]"
        )
        val ok = resolveType(ast.ok)
        val err = resolveType(ast.err)
        if (ok is SemaType.Mark || err is SemaType.Mark) {
            diagnostics.error(Category.Result, ast.span, "标记不能出现在 T or E 里")
            SemaType.Error
        } else SemaType.Or(ok, err)
    }
}

/** 数值后缀域(派生自 BuiltinTypes;'i64 的 i64 即类型名)。 */
internal val intSuffixes: List<String> = BuiltinTypes.numericNames.filter { !it.startsWith("f") }

/** 数值类型名 -> Bits(注册表派生;旧实现按名字形状算宽度,i032 会静默解析成 i32)。 */
internal fun Check.bitsTypeOf(name: String): SemaType.Bits? =
    BuiltinTypes.byName[name] as? SemaType.Bits

internal fun Check.numericWidthError(name: String): String {
    val kind = when (name.firstOrNull()) {
        'f' -> "浮点"
        'i' -> "有符号整数"
        'u' -> "无符号整数"
        else -> "数值类型"
    }
    // 整型任意宽度合法(i2..∞),此处实际只覆盖浮点非白名单与前导零等形态。
    val legal = if (name.firstOrNull() == 'f') "f32/f64" else "i2/i3/…(任意宽度,无前导零)"
    return "第一版${kind}宽度只支持 $legal：$name"
}

internal fun Check.typeNameOf(bits: SemaType.Bits): String =
    (if (bits.arith == NumArith.Unsigned) "u" else "i") + bits.width

internal fun Check.fitsInt(v: Long, bits: SemaType.Bits, wide: Boolean = false): Boolean =
    fitsLongInBits(v, bits, wide)

/**
 * Long 位模式能否放进目标整数域(ULong 解析使值域到 2^64-1):
 * - >64 位恒放;u64 任意位模式都放(负位模式是 ≥2^63 的正值);
 * - 无符号按位模式无符号比较;有符号按补码区间。
 */
internal fun fitsLongInBits(v: Long, bits: SemaType.Bits, wide: Boolean = false): Boolean = when {
    // wide(真值 ∈ [2^63, 2^64)):仅 >64 位有符号或 u64 放得下。
    wide -> bits.width > 64 ||
        (bits.arith == NumArith.Unsigned && bits.width == 64)
    bits.width > 64 -> true
    bits.arith == NumArith.Unsigned ->
        bits.width == 64 || v >= 0 && v.toULong() < (1UL shl bits.width)

    bits.arith == NumArith.Signed -> bits.width == 64 ||
        v in (-(1L shl (bits.width - 1))..(1L shl (bits.width - 1)) - 1)

    else -> true
}
