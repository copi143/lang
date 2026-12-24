package lumos.core.lowering

import lumos.ast.*
import lumos.ast.core.*
import lumos.standard.ast.*
import lumos.ast.low.*
import lumos.shared.num.IeeeFormat

/**
 * 表 enum 列访问的下降（FunctionLowering 扩展）：列值编译期已知，
 *  按行号 `LowSwitch` 分派到行块写入结果槽；name 列是静态字符串 Obj
 * （零分配共享），string 列在行块内构造新值（owned）。
 */

/**
 * 表 enum 列访问：列值编译期已知，按行号 `LowSwitch` 分派到各行块写入结果槽。
 * name 列是静态字符串 Obj（零分配共享）；string 列在行块内构造新值（owned）。
 */
internal fun CoreToLow.FunctionLowering.lowerTableColumn(expr: CoreFieldExpr, tableName: String): LV {
    val table = ctx.enumTables.getValue(tableName)
    val isName = expr.field == "name"
    val colIndex = if (isName) -1 else table.columns.indexOfFirst { it.name == expr.field }
    if (!isName && colIndex < 0) {
        error("CoreToLow: 表 $tableName 没有列 ${expr.field}")
    }
    val sema: SemaType = if (isName) SemaType.Str
    else table.columns[colIndex].sema ?: SemaType.I32
    val colTy = ctx.lowTypeOf(sema)
    val recv = lowerExpr(expr.receiver).value
    val slot = builder.alloca(colTy, "col")
    val end = builder.newLabel("col.end")
    // default 块写零值：行号不匹配任何行（如空表 / 非法 tag）时不读未初始化槽。
    val fallback = builder.newLabel("col.default")
    // 先在当前块终结 switch，再生成各行块（顺序不可颠倒）。
    val caseLabels = List(table.rows.size) { i ->
        i.toLong() to builder.newLabel("col.$i")
    }
    builder.terminate(LowSwitch(recv, caseLabels, fallback))
    builder.position(fallback)
    builder.emit(LowStore(slot, zeroValue(colTy)))
    builder.terminate(LowBr(end, emptyList()))
    caseLabels.forEachIndexed { i, (_, lbl) ->
        builder.position(lbl)
        builder.emit(
            LowStore(slot, tableCellValue(table, table.rows[i], expr.field, colIndex, sema)),
        )
        builder.terminate(LowBr(end, emptyList()))
    }
    builder.position(end)
    val t = builder.temp(colTy)
    builder.emit(LowLoad(t, slot, colTy))
    return LV(t, sema == SemaType.Str)
}

/** 行的列值：标量为常量，name 列是静态字符串 Obj（零分配共享），
 *  string 列经字符串全局构造新值。 */
internal fun CoreToLow.FunctionLowering.tableCellValue(
    table: EnumDecl,
    row: TableRowDecl,
    field: String,
    colIndex: Int,
    sema: SemaType,
): LowValue {
    fun internString(value: String): LowValue {
        val g = ctx.stringGlobals.getOrPut(value) { ".str.${ctx.stringCounter++}" }
        return LowGlobalRef(g, LowType.Ptr(null))
    }
    if (field == "name") {
        // 行名:静态字符串 Obj(rc 哨兵),与字符串字面量同一通道。
        val g = ctx.stringObjGlobals.getOrPut(row.name) { ".str.obj.${ctx.stringCounter++}" }
        return LowGlobalRef(g, LowType.Ptr(null))
    }
    return when (val v = row.values[colIndex]) {
        is IntLit -> {
            val t = ctx.lowTypeOf(sema) as? LowType.Int ?: LowI32
            if (v.value.bitLength() <= 64) LowConstInt(v.value.toLong(), t) else LowConstWide(v.value, t)
        }
        is BoolLit -> LowConstInt(if (v.value) 1L else 0L, if (sema == SemaType.Bool) LowI1 else LowI32)
        is TriboolLit -> LowConstInt(v.value.code.toLong(), LowI32)
        is NameExpr -> LowConstInt(
            when (v.name) {
                "true" -> 1L
                "false" -> 0L
                "unknown" -> 2L
                else -> error("CoreToLow: 表列值 ${v.name} 不是 tribool 字面量")
            },
            LowI32,
        )
        is CharLit -> LowConstInt(v.value.toLong(), LowI32)
        is FloatLit -> {
            val t = ctx.lowTypeOf(sema) as? LowType.Float ?: LowF64
            LowConstFloat(v.value.materialize(IeeeFormat.fromWidth(t.width)), t)
        }
        is StringLit -> {
            val g = internString(v.value)
            val t = builder.temp(objPtr)
            callRt(t, "rt_str_from_cstr", listOf(g))
            t
        }

        else -> error("CoreToLow: 表列值必须是编译期字面量")
    }
}
