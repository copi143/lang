package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import kotlin.collections.*

/**
 * 表 enum（数据表声明）检查（从 CheckDecl 迁出）：列域、行值域与行间
 * 唯一性；行注册为无载荷 VariantSymbol，tag 即行号，复用 flat variant
 * 通道。类壳见 Check.kt。
 */
/** 表 enum 的合法列类型；name 类型随列访问一起实现。 */
private val tableColumnTypes = setOf(
    SemaType.I32, SemaType.I64, SemaType.U8, SemaType.F64,
    SemaType.Bool, SemaType.Tribool, SemaType.Char, SemaType.Str,
)

/** 表 enum 声明检查；行注册为无载荷 VariantSymbol，tag 即行号，复用 flat variant 通道。 */
internal fun Check.checkEnumTable(decl: EnumDecl) {
    if (decl.columns.any { it.name == "name" }) {
        diagnostics.error(Category.Name, decl.span, "name 列由 variant 名称保留")
    }
    val seenColumns = mutableSetOf<String>()
    for (col in decl.columns) {
        if (!seenColumns.add(col.name)) {
            diagnostics.error(Category.Name, col.span, "重复的列 ${col.name}")
        }
        if (col.index && col.repeatable) {
            diagnostics.error(Category.Name, col.span, "index 列必须唯一")
        }
        val colSema = resolveType(col.type)
        col.sema = colSema
        if (colSema !in tableColumnTypes) {
            diagnostics.error(Category.Unimplemented, col.span, "列类型第一版只支持标量和 string")
        }
    }
    val rowNames = mutableSetOf<String>()
    decl.rows.forEachIndexed { i, row ->
        // 同表行名不可重复;跨类型同名合法(限定名消歧)。
        if (!rowNames.add(row.name)) diagnostics.error(Category.Name, row.span, "重复的行 ${row.name}")
        variants.getOrPut(row.name) { mutableListOf() }.add(VariantSymbol(row.name, decl.name, i, payload = null))
        if (row.values.size != decl.columns.size) {
            diagnostics.error(Category.Type, row.span, "行 ${row.name} 的列数与表头不一致")
            return@forEachIndexed
        }
        decl.columns.indices.forEach { j -> checkColumnValue(row, decl.columns[j], row.values[j]) }
    }
    checkColumnUniqueness(decl)
    enumTables[decl.name] = decl
}

internal fun Check.checkColumnValue(row: TableRowDecl, col: TableColumnDecl, value: Expr) {
    val ty = resolveType(col.type)
    val ok = when (value) {
        is IntLit -> ty == SemaType.I32 || ty == SemaType.I64 || ty == SemaType.U8
        is FloatLit -> {
            val actual = floatLitType(value, expected = ty)
            value.type = actual
            actual == ty
        }
        is BoolLit -> ty == SemaType.Bool || ty == SemaType.Tribool
        is TriboolLit -> ty == SemaType.Tribool
        is NameExpr -> ty == SemaType.Tribool && value.name in setOf("true", "false", "unknown")
        is CharLit -> ty == SemaType.Char
        is StringLit -> ty == SemaType.Str
        else -> false
    }
    if (!ok) {
        diagnostics.error(Category.Type, value.span, "列 ${col.name} 的值必须是匹配类型的编译期字面量")
    }
}

/** 默认唯一的列在行间查重；repeatable 列跳过。 */
internal fun Check.checkColumnUniqueness(decl: EnumDecl) {
    for ((j, col) in decl.columns.withIndex()) {
        if (col.repeatable) continue
        val seen = mutableMapOf<Any, Span>()
        for (row in decl.rows) {
            if (row.values.size != decl.columns.size) continue
            val key = literalKey(row.values[j]) ?: continue
            if (seen.put(key, row.span) != null) {
                diagnostics.error(Category.Type, row.span, "列 ${col.name} 默认唯一：行 ${row.name} 与前面的行重复")
            }
        }
    }
}

internal fun Check.literalKey(value: Expr): Any? = when (value) {
    is IntLit -> value.value
    is FloatLit -> value.value
    is BoolLit -> value.value
    is TriboolLit -> value.value.label
    is NameExpr -> when (value.name) {
        "true" -> true
        "false" -> false
        "unknown" -> "unknown"
        else -> null
    }
    is CharLit -> value.value
    is StringLit -> value.value
    else -> null
}
