package lumos.low

/**
 * 表达式下降（FunctionLowering 扩展）：字面量 / 名字 / 算术比较 / 字段与下标 /
 * 调用（直调与闭包间接调用在 LowerCall）/ tag 与 payload / 类型转换 / 表 enum 列访问。
 * 入口 [lowerExpr]；所有权工具见 LowerOwnership.kt，内建见 LowerBuiltin.kt。
 */


import lumos.ast.*
import lumos.ast.core.*
import lumos.ast.low.*
import lumos.ast.standard.*
import lumos.sema.isObjType

internal fun CoreToLow.FunctionLowering.lowerExpr(expr: CoreExpr): LV = when (expr) {
    is CoreIntLit -> LV(LowConstInt(expr.value, ctx.requireInt(expr.type)), false)
    is CoreFloatLit -> LV(LowConstFloat(expr.value, ctx.requireFloat(expr.type)), false)
    is CoreBoolLit -> LV(LowConstInt(if (expr.value) 1L else 0L, LowI1), false)
    is CoreCharLit -> LV(LowConstInt(expr.value.toLong(), ctx.requireInt(expr.type)), false)

    is CoreZeroExpr -> LV(zeroValue(ctx.lowTypeOf(expr.type)), false)

    is CoreNameExpr -> lowerName(expr)

    is CoreUnaryMinus -> {
        val inner = lowerExpr(expr.inner)
        val type = ctx.lowTypeOf(expr.type)
        val result = builder.temp(type)
        builder.emit(LowBin(result, LowBinOp.Sub, zeroValue(type), inner.value))
        LV(result, false)
    }

    is CoreBinaryExpr -> lowerBinary(expr)
    is CoreBlockExpr -> lowerBlockValue(expr)
    is CoreFieldExpr -> lowerField(expr)
    is CoreIndexExpr -> lowerIndex(expr)
    is CoreCallExpr -> lowerCall(expr)
    is CoreNewExpr -> lowerNew(expr)
    is CoreArrayLit -> lowerArrayLit(expr)
    is CoreLambdaExpr -> lowerLambdaCreate(expr)
    is CoreStringLit -> lowerStringLit(expr)
    is CoreCastExpr -> lowerCast(expr)
    is CoreTagExpr -> lowerTag(expr)
    is CorePayloadExpr -> lowerPayload(expr)
    is CoreResultExpr -> lowerResult(expr)

    else -> error("CoreToLow: 暂不支持表达式 ${expr::class.simpleName}")
}


/** 运行时对象的构造：`CoreNewExpr`（struct）。字段语义直接取字段表达式类型。 */
internal fun CoreToLow.FunctionLowering.lowerNew(expr: CoreNewExpr): LV {
    val decl = ctx.structDecls.getValue(expr.typeName)
    val fieldSema = expr.fields.associate { (name, e) -> name to e.type }
    // 求值全部字段；obj 字段按值语义接管（owned 转移 / borrow retain）。
    val values = LinkedHashMap<String, LowValue>()
    val ownedFields = HashMap<String, Boolean>()
    for ((name, e) in expr.fields) {
        val v = lowerExpr(e)
        values[name] = v.value
        ownedFields[name] = v.owned && isObj(fieldSema.getValue(name))
        // 不在此 retain：对象字段经 set_slot_obj 内部 retain 完成接管。
    }
    val id = ctx.structIds.getValue(expr.typeName)
    val hasObj = decl.fields.any { isObj(fieldSema[it.name] ?: SemaType.Unit) }
    val obj: LowValue = if (!hasObj) {
        val t = builder.temp(objPtr)
        callRt(
            t, "rt_new_record",
            listOf(
                LowConstInt(id.toLong(), LowI32),
                LowConstInt(decl.fields.size.toLong(), LowI32),
            ),
        )
    } else {
        var mask = 0
        decl.fields.forEachIndexed { i, f ->
            if (isObj(fieldSema[f.name] ?: SemaType.Unit)) mask = mask or (1 shl i)
        }
        val t = builder.temp(objPtr)
        callRt(
            t, "rt_new_mixed",
            listOf(
                LowConstInt(id.toLong(), LowI32),
                LowConstInt(decl.fields.size.toLong(), LowI32),
                LowConstInt(mask.toLong(), LowI32),
            ),
        )
    }
    decl.fields.forEachIndexed { i, f ->
        var v = values[f.name] ?: zeroValue(LowI32)
        val fs = fieldSema[f.name] ?: SemaType.Unit
        if (fs == SemaType.Bool) {
            // bool 字段按 i32 槽存储:入槽前统一到 i32(record 槽恒 4 字节)。
            v = if (v is LowConstInt) LowConstInt(v.value, LowI32) else {
                val w = builder.temp(LowI32)
                builder.emit(LowCast(w, v, LowI32, LowCastKind.ZExt))
                w
            }
        }
        if (isObj(fs)) {
            // set_slot_obj 内部 retain 新值即完成接管；
            // owned 临时（构造 / move）转移后归还多余的一份。
            callRt(null, "rt_set_slot_obj", listOf(obj, LowConstInt(i.toLong(), LowI32), v))
            if (ownedFields[f.name] == true) release(v, objPtr)
        } else if (hasObj) {
            callRt(null, "rt_set_slot_i32", listOf(obj, LowConstInt(i.toLong(), LowI32), v))
        } else {
            // 纯标量 record 是紧凑 i32 布局，走 i32_field 系列。
            callRt(null, "rt_set_i32_field", listOf(obj, LowConstInt(i.toLong(), LowI32), v))
        }
    }
    return LV(obj, true)
}

/** 数组字面量下降：先按书写顺序求值全部元素（标量 copy），后分配并逐槽写入——
 *  元素求值失败时数组尚未分配，失败路径零泄漏。 */
internal fun CoreToLow.FunctionLowering.lowerArrayLit(expr: CoreArrayLit): LV {
    val elem = (expr.type as? SemaType.Array)?.elem ?: SemaType.I32
    val elemTy = ctx.lowTypeOf(elem)
    val elemBytes = ctx.arrayElemBytes(elem).toLong()
    return if (ctx.isObjElem(elem)) lowerObjArrayLit(expr, elem) else {
        val values = expr.elements.map { lowerExpr(it).value }
        val arr = builder.temp(LowType.Ptr(elemTy))
        callRt(
            arr, "rt_new_array",
            listOf(LowConstInt(expr.elements.size.toLong(), LowI32), LowConstInt(elemBytes, LowI32)),
        )
        values.forEachIndexed { i, v ->
            val slot = builder.temp(LowType.Ptr(elemTy))
            callRt(
                slot, "rt_array_slot",
                listOf(arr, LowConstInt(i.toLong(), LowI32), LowConstInt(elemBytes, LowI32)),
            )
            builder.emit(LowStore(slot, v))
        }
        LV(arr, true)
    }
}

/** 对象元素数组:rt_new_obj_array 分配,元素经 rt_set_slot_obj 入槽(retain 进槽,
 *  owned 临时归还多余一份),读出即拥有独立引用。 */
internal fun CoreToLow.FunctionLowering.lowerObjArrayLit(expr: CoreArrayLit, elem: SemaType): LV {
    val elemTy = ctx.lowTypeOf(elem)
    val lowered = expr.elements.map { lowerExpr(it) }
    val arr = builder.temp(LowType.Ptr(elemTy))
    callRt(arr, "rt_new_obj_array", listOf(LowConstInt(expr.elements.size.toLong(), LowI32)))
    lowered.forEachIndexed { i, lv ->
        callRt(null, "rt_set_slot_obj", listOf(arr, LowConstInt(i.toLong(), LowI32), lv.value))
        if (lv.owned) release(lv.value, objPtr)
    }
    return LV(arr, true)
}


internal fun CoreToLow.FunctionLowering.lowerBlockValue(expr: CoreBlockExpr): LV {
    // 块值绑定（如短路右侧的 anf）只在求值路径执行，使用独立帧，
    // 避免把未初始化的登记留到外层帧尾释放。
    val depth = ownedScopes.size
    ownedScopes.addLast(mutableListOf())
    val stmts = expr.block.stmts
    var result: LV = LV(LowUnitValue, false)
    for ((i, stmt) in stmts.withIndex()) {
        if (builder.terminated()) {
            result = LV(LowUnitValue, false)
            break
        }
        val isTailValue = i == stmts.lastIndex && stmt is CoreExprStmt && stmt.expr.type != SemaType.Unit
        if (isTailValue) {
            // 只有最后一条非 Unit 表达式语句是块值。块尾帧即将释放局部绑定，
            // borrow 的尾值必须先接管一份引用才能存活出块（owned 转移给外层）。
            val tail = lowerExpr(stmt.expr)
            result = LV(takeOwnership(tail, stmt.expr.type), true)
        } else if (stmt is CoreExprStmt) {
            dropOwnedTemp(lowerExpr(stmt.expr), stmt.expr.type)
        } else {
            lowerStmt(stmt)
        }
    }
    if (!builder.terminated()) {
        releaseFrame()
    }
    while (ownedScopes.size > depth) ownedScopes.removeLast()
    return result
}


/**
 * 表 enum 列访问：列值编译期已知，按行号 `LowSwitch` 分派到各行块写入结果槽。
 * name 列是静态字节（零分配）；string 列在行块内构造新值（owned）。
 */
internal fun CoreToLow.FunctionLowering.lowerTableColumn(expr: CoreFieldExpr, tableName: String): LV {
    val table = ctx.enumTables.getValue(tableName)
    val isName = expr.field == "name"
    val colIndex = if (isName) -1 else table.columns.indexOfFirst { it.name == expr.field }
    if (!isName && colIndex < 0) {
        error("CoreToLow: 表 $tableName 没有列 ${expr.field}")
    }
    val sema: SemaType = if (isName) SemaType.Name
    else table.columns[colIndex].sema ?: SemaType.I32
    val colTy = ctx.lowTypeOf(sema)
    val recv = lowerExpr(expr.receiver).value
    val slot = builder.alloca(colTy, "col")
    val end = builder.newLabel("col.end")
    // default 块写零值：行号不匹配任何行（如空表 / 非法 tag）时不读未初始化槽。
    val fallback = builder.newLabel("col.default")
    // 先在当前块终结 switch，再生成各行块（顺序不可颠倒）。
    val caseLabels = table.rows.mapIndexed { i, _ ->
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


/** 行的列值：标量为常量，name / string 列经字符串全局，string 列构造新值。 */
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
    if (field == "name") return internString(row.name)
    return when (val v = row.values[colIndex]) {
        is IntLit -> LowConstInt(v.value, ctx.lowTypeOf(sema) as? LowType.Int ?: LowI32)
        is BoolLit -> LowConstInt(if (v.value) 1L else 0L, if (sema == SemaType.Bool) LowI1 else LowI32)
        is CharLit -> LowConstInt(v.value.toLong(), LowI32)
        is FloatLit -> LowConstFloat(v.value, ctx.lowTypeOf(sema) as? LowType.Float ?: LowF64)
        is StringLit -> {
            val g = internString(v.value)
            val t = builder.temp(objPtr)
            callRt(t, "rt_str_from_cstr", listOf(g))
            t
        }

        else -> error("CoreToLow: 表列值必须是编译期字面量")
    }
}


internal fun CoreToLow.FunctionLowering.lowerField(expr: CoreFieldExpr): LV {
    val recvTy = expr.receiver.type
    if (recvTy is SemaType.Variant && recvTy.name in ctx.enumTables) {
        return lowerTableColumn(expr, recvTy.name)
    }
    val structName = (recvTy as? SemaType.Struct)?.name ?: error("CoreToLow: 字段接收者不是 struct")
    val index = ctx.structFieldIndex[structName]?.get(expr.field)
        ?: error("CoreToLow: struct $structName 没有字段 ${expr.field}")
    val recv = lowerExpr(expr.receiver)
    val out = if (isObj(expr.type)) {
        // obj 字段读取是借用。
        val t = builder.temp(objPtr)
        callRt(t, "rt_slot_obj", listOf(recv.value, LowConstInt(index.toLong(), LowI32)))
        LV(t, false)
    } else if (expr.type == SemaType.Bool) {
        // bool 字段按 i32 槽存储,读出截到 i1。
        val fn = if (structIsMixed(structName)) "rt_slot_i32" else "rt_i32_field"
        val raw = builder.temp(LowI32)
        callRt(raw, fn, listOf(recv.value, LowConstInt(index.toLong(), LowI32)))
        val b = builder.temp(LowI1)
        builder.emit(LowCast(b, raw, LowI1, LowCastKind.Trunc))
        LV(b, false)
    } else {
        val fn = if (structIsMixed(structName)) "rt_slot_i32" else "rt_i32_field"
        val t = builder.temp(LowI32)
        callRt(t, fn, listOf(recv.value, LowConstInt(index.toLong(), LowI32)))
        LV(t, false)
    }
    borrowReceiver(recv, expr.receiver.type)
    return out
}


/**
 * 下标读取：数组走 rt_array_slot（边界检查）+ 类型化 load，string 走 rt_str_at（标量序）。
 */
internal fun CoreToLow.FunctionLowering.lowerIndex(expr: CoreIndexExpr): LV {
    val recvTy = expr.receiver.type
    if (recvTy !is SemaType.Array && recvTy != SemaType.Str) {
        error("CoreToLow: 暂不支持该下标表达式")
    }
    val recv = lowerExpr(expr.receiver)
    val index = lowerExpr(expr.index).value
    if (recvTy is SemaType.Array) {
        val elem = recvTy.elem
        val elemTy = ctx.lowTypeOf(elem)
        // 对象元素:槽读出 Obj*,retain 一份作为独立引用(数组仍持有)。
        if (ctx.isObjElem(elem)) {
            val loaded = builder.temp(LowType.Ptr(null))
            callRt(loaded, "rt_slot_obj", listOf(recv.value, index))
            callRt(null, "rt_retain", listOf(loaded))
            borrowReceiver(recv, recvTy)
            return LV(loaded, true)
        }
        val slot = builder.temp(LowType.Ptr(elemTy))
        callRt(slot, "rt_array_slot", listOf(recv.value, index, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32)))
        val t = builder.temp(elemTy)
        builder.emit(LowLoad(t, slot, elemTy))
        borrowReceiver(recv, recvTy)
        return LV(t, false)
    }
    val t = builder.temp(LowI32)
    callRt(t, "rt_str_at", listOf(recv.value, index))
    borrowReceiver(recv, recvTy)
    return LV(t, false)
}


internal fun CoreToLow.FunctionLowering.lowerName(expr: CoreNameExpr): LV {
    val symbol: Symbol? = expr.symbol
    if (symbol is FunSymbol) {
        // 值上下文的具名函数：经适配器闭包统一到 (env, params...) ABI。
        val adapter = adapterFor(expr.name)
        val t = builder.temp(LowType.Ptr(null))
        builder.emit(LowClosureCreate(t, adapter, emptyList(), null))
        return LV(t, true)
    }
    if (symbol is BuiltinSymbol) {
        error("CoreToLow: 内建函数 ${expr.name} 只能出现在调用位置")
    }
    if (symbol is VariantSymbol) {
        // flat variant（含表 enum 行）的值就是行号 tag；boxed 是 rt record 对象。
        if (symbol.variantTypeName in ctx.flatVariants) {
            return LV(LowConstInt(symbol.tag.toLong(), LowI32), false)
        }
        return LV(boxedVariant(symbol.variantTypeName, symbol.tag, payload = null), true)
    }
    if (symbol is ConstSymbol) {
        // def 常量：只支持整型字面量值，直接折叠。
        val v = symbol.value
        if (v is IntLit) {
            val t = ctx.lowTypeOf(symbol.type) as? LowType.Int ?: LowI32
            return LV(LowConstInt(v.value, t), false)
        }
        error("CoreToLow: def 常量 ${expr.name} 的值暂只支持整型字面量")
    }
    val slot = slots[expr.name]
    if (slot == null) {
        // void 绑定不建槽；引用它的表达式类型也是 Unit（CoreCheck 已保证自洽）。
        if (ctx.isVoidType(expr.type)) return LV(LowUnitValue, false)
        error("CoreToLow: 未知绑定 ${expr.name}")
    }
    val type = ctx.lowTypeOf(expr.type)
    val result = builder.temp(type)
    builder.emit(LowLoad(result, slot, type))
    if (expr.move) {
        // 末次使用：源槽清空，引用随之转移。
        builder.emit(LowStore(slot, LowConstNull(type)))
        return LV(result, true)
    }
    return LV(result, false)
}


internal fun CoreToLow.FunctionLowering.lowerBinary(expr: CoreBinaryExpr): LV = when (expr.op) {
    BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div,
    BinOp.BitAnd, BinOp.BitOr, BinOp.BitXor, BinOp.Shl, BinOp.Shr,
        -> {
        if (expr.type == SemaType.Str) {
            // 字符串拼接（仅 +）。
            if (expr.op != BinOp.Add) error("CoreToLow: string 只支持 + 拼接")
            val a = lowerExpr(expr.left)
            val b = lowerExpr(expr.right)
            val t = builder.temp(objPtr)
            callRt(t, "rt_str_cat", listOf(a.value, b.value))
            if (a.owned) release(a.value, objPtr)
            if (b.owned) release(b.value, objPtr)
            return LV(t, true)
        }
        val type = ctx.lowTypeOf(expr.type)
        if (expr.op == BinOp.Shl || expr.op == BinOp.Shr) {
            // 移位:LLVM 要求移位量与操作数同宽;移位量恒 i32,按左操作数宽度 Trunc/ZExt/SExt。
            // 越界移位量(>= 宽度)是 LLVM poison,与除零同为第一版未防护项。
            val amountTy = type
            val raw = lowerExpr(expr.right).value
            val width = (amountTy as LowType.Int).width
            val amount = when {
                width == 32 -> raw
                width < 32 -> builder.temp(amountTy).also {
                    builder.emit(LowCast(it, raw, amountTy, LowCastKind.Trunc))
                }

                isUnsignedInt(expr.type) -> builder.temp(amountTy).also {
                    builder.emit(LowCast(it, raw, amountTy, LowCastKind.ZExt))
                }

                else -> builder.temp(amountTy).also {
                    builder.emit(LowCast(it, raw, amountTy, LowCastKind.SExt))
                }
            }
            val op = when {
                expr.op == BinOp.Shl -> LowBinOp.Shl
                isUnsignedInt(expr.type) -> LowBinOp.LShr
                else -> LowBinOp.AShr
            }
            val result = builder.temp(type)
            builder.emit(LowBin(result, op, lowerExpr(expr.left).value, amount))
            return LV(result, false)
        }
        val op = when (expr.op) {
            BinOp.Add -> LowBinOp.Add
            BinOp.Sub -> LowBinOp.Sub
            BinOp.Mul -> LowBinOp.Mul
            // 除法按操作数符号性:无符号整型(如 u8)必须 UDiv,否则按补码解释出错误商。
            BinOp.Div -> if (isUnsignedInt(expr.type)) LowBinOp.UDiv else LowBinOp.SDiv
            BinOp.BitAnd -> LowBinOp.And
            BinOp.BitOr -> LowBinOp.Or
            BinOp.BitXor -> LowBinOp.Xor
            else -> error("CoreToLow: 未知二元运算 ${expr.op}")
        }
        val result = builder.temp(type)
        builder.emit(LowBin(result, op, lowerExpr(expr.left).value, lowerExpr(expr.right).value))
        LV(result, false)
    }

    BinOp.Eq, BinOp.Ne -> {
        val lt = expr.left.type
        val rt = expr.right.type
        // name 与 name / string 的比较走静态字节比较。
        val nameCmp =
            (lt == SemaType.Name && rt == SemaType.Name) ||
                (lt == SemaType.Name && rt == SemaType.Str) || (lt == SemaType.Str && rt == SemaType.Name)
        // 对象内容比较（string / 数组 / boxed variant）走运行时逐字节比较。
        val objCmp =
            !nameCmp &&
                (lt == SemaType.Str || lt is SemaType.Array ||
                    (lt is SemaType.Variant && lt.name !in ctx.flatVariants) || lt is SemaType.Struct)
        if (nameCmp || objCmp) {
            val a = lowerExpr(expr.left)
            val b = lowerExpr(expr.right)
            val eq: LowValue = when {
                lt == SemaType.Name && rt == SemaType.Name -> callRt(
                    builder.temp(LowI32), "rt_cstr_eq", listOf(a.value, b.value)
                )

                lt == SemaType.Name -> callRt(builder.temp(LowI32), "rt_cstr_eq_str", listOf(a.value, b.value))

                rt == SemaType.Name -> callRt(builder.temp(LowI32), "rt_cstr_eq_str", listOf(b.value, a.value))

                lt is SemaType.Struct -> structEq(a.value, b.value, lt.name)

                lt is SemaType.Array && ctx.isObjElem(lt.elem) ->
                    callRt(builder.temp(LowI32), "rt_obj_array_eq", listOf(a.value, b.value))

                lt is SemaType.Variant && lt.name in ctx.variantMixed ->
                    callRt(builder.temp(LowI32), "rt_deep_eq", listOf(a.value, b.value))

                else -> callRt(builder.temp(LowI32), "rt_array_eq", listOf(a.value, b.value))
            }
            // 用毕释放（owned 临时在比较完成后归还）。
            if (a.owned) release(a.value, ctx.lowTypeOf(lt))
            if (b.owned) release(b.value, ctx.lowTypeOf(rt))
            val result = builder.temp(LowI1)
            val pred = if (expr.op == BinOp.Eq) LowCmpPred.Ne else LowCmpPred.Eq
            builder.emit(LowCmp(result, pred, eq, ctx.zeroI32))
            LV(result, false)
        } else {
            val a = lowerExpr(expr.left)
            val b = lowerExpr(expr.right)
            val promo = promoteCompare(expr.left.type, expr.right.type)
            val lv = promo?.let { convertNumeric(a.value, expr.left.type, it) } ?: a.value
            val rv = promo?.let { convertNumeric(b.value, expr.right.type, it) } ?: b.value
            val pred = if (expr.op == BinOp.Eq) LowCmpPred.Eq else LowCmpPred.Ne
            val result = builder.temp(LowI1)
            builder.emit(LowCmp(result, pred, lv, rv))
            LV(result, false)
        }
    }

    BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> {
        val a = lowerExpr(expr.left)
        val b = lowerExpr(expr.right)
        val promo = promoteCompare(expr.left.type, expr.right.type)
        val lv = promo?.let { convertNumeric(a.value, expr.left.type, it) } ?: a.value
        val rv = promo?.let { convertNumeric(b.value, expr.right.type, it) } ?: b.value
        // 谓词按提升后的目标类型选符号性:同型 u8 等窄无符号不提升,必须用 Ult/Ugt。
        val unsigned = promo != null && isUnsignedInt(promo)
        val pred = when (expr.op) {
            BinOp.Lt -> if (unsigned) LowCmpPred.Ult else LowCmpPred.Slt
            BinOp.Le -> if (unsigned) LowCmpPred.Ule else LowCmpPred.Sle
            BinOp.Gt -> if (unsigned) LowCmpPred.Ugt else LowCmpPred.Sgt
            else -> if (unsigned) LowCmpPred.Uge else LowCmpPred.Sge
        }
        val result = builder.temp(LowI1)
        builder.emit(LowCmp(result, pred, lv, rv))
        LV(result, false)
    }

    BinOp.And, BinOp.Or -> lowerShortCircuit(expr)
}


/** 支持 UFCS 形态（recv.f()）的内建。 */
private val ufsBuiltins = setOf("len", "print", "chr", "bytes", "codepoint")

/** 数值操作数按比较提升类型对齐（共享的 promoteCompare 决定目标；u8 无符号 zext）。 */
internal fun CoreToLow.FunctionLowering.convertNumeric(
    v: LowValue,
    from: SemaType,
    to: SemaType,
): LowValue {
    if (from == to) return v
    val fromTy = ctx.lowTypeOf(from)
    val toTy = ctx.lowTypeOf(to)
    if (fromTy == toTy) return v
    val kind = when {
        fromTy is LowType.Int && toTy is LowType.Int -> if (fromTy.width < toTy.width) {
            if (isUnsignedInt(from)) LowCastKind.ZExt else LowCastKind.SExt
        } else {
            LowCastKind.Trunc
        }

        fromTy is LowType.Int && toTy is LowType.Float -> if (isUnsignedInt(from)) LowCastKind.UIToFP else LowCastKind.SIToFP

        fromTy is LowType.Float && toTy is LowType.Float -> if (fromTy.width < toTy.width) LowCastKind.FpExt else LowCastKind.FpTrunc

        else -> error("CoreToLow: 不支持的比较提升 $from -> $to")
    }
    val result = builder.temp(toTy)
    builder.emit(LowCast(result, v, toTy, kind))
    return result
}

/** struct 内容相等：逐槽比较——obj 槽递归 rt_deep_eq（深比较矩阵见 docs/object-model.md），
 *  标量槽读 i32 后 icmp，按位与聚合。 */
internal fun CoreToLow.FunctionLowering.structEq(
    l: LowValue,
    r: LowValue,
    structName: String,
): LowValue {
    val decl = ctx.structDecls.getValue(structName)
    val mixed = structIsMixed(structName)
    val getI32 = if (mixed) "rt_slot_i32" else "rt_i32_field"
    val getObj = "rt_slot_obj"
    var acc: LowValue? = null
    decl.fields.forEachIndexed { i, field ->
        val fSema = field.sema
        val isObjField = fSema != null && isObj(fSema)
        val one: LowValue = if (isObjField) {
            val ls = builder.temp(objPtr)
            callRt(ls, getObj, listOf(l, LowConstInt(i.toLong(), LowI32)))
            val rs = builder.temp(objPtr)
            callRt(rs, getObj, listOf(r, LowConstInt(i.toLong(), LowI32)))
            val eq = builder.temp(LowI32)
            // 深比较:字段可能是 string(BLOB memcmp)/对象数组(逐槽递归)/
            // MIXED struct/variant(按掩码递归)/闭包(身份)——rt_deep_eq 统一分派。
            // 不能用 rt_array_eq:那是对 payload 的平铺 memcmp,含指针槽的类型
            // 会退化成指针比较,内容相等的不同对象被误判不等。
            callRt(eq, "rt_deep_eq", listOf(ls, rs))
            eq
        } else {
            val ls = builder.temp(LowI32)
            callRt(ls, getI32, listOf(l, LowConstInt(i.toLong(), LowI32)))
            val rs = builder.temp(LowI32)
            callRt(rs, getI32, listOf(r, LowConstInt(i.toLong(), LowI32)))
            val b = builder.temp(LowI1)
            builder.emit(LowCmp(b, LowCmpPred.Eq, ls, rs))
            val w = builder.temp(LowI32)
            builder.emit(LowCast(w, b, LowI32, LowCastKind.ZExt))
            w
        }
        acc = if (acc == null) one else {
            val and = builder.temp(LowI32)
            builder.emit(LowBin(and, LowBinOp.And, acc, one))
            and
        }
    }
    return acc ?: ctx.oneI32
}

/** && / || 短路：结果经 alloca 槽跨块传递；左假（and）/左真（or）跳过右求值。 */
internal fun CoreToLow.FunctionLowering.lowerShortCircuit(expr: CoreBinaryExpr): LV {
    val isAnd = expr.op == BinOp.And
    val slot = builder.alloca(LowI1, "short")
    builder.emit(LowStore(slot, LowConstInt(if (isAnd) 0L else 1L, LowI1)))
    val evalRight = builder.newLabel(if (isAnd) "and.right" else "or.right")
    val end = builder.newLabel("short.end")
    val left = lowerExpr(expr.left)
    if (isAnd) {
        builder.terminate(LowCondBr(left.value, evalRight, emptyList(), end, emptyList()))
    } else {
        builder.terminate(LowCondBr(left.value, end, emptyList(), evalRight, emptyList()))
    }
    builder.position(evalRight)
    val right = lowerExpr(expr.right)
    builder.emit(LowStore(slot, right.value))
    builder.terminate(LowBr(end, emptyList()))
    builder.position(end)
    val result = builder.temp(LowI1)
    builder.emit(LowLoad(result, slot, LowI1))
    return LV(result, false)
}


internal fun CoreToLow.FunctionLowering.lowerCall(expr: CoreCallExpr): LV {
    val callee = expr.callee as? CoreNameExpr
    if (callee != null && callee.symbol is BuiltinSymbol) {
        return lowerBuiltin(callee.name, expr.args, expr)
    }
    if (callee != null && callee.symbol is VariantSymbol) {
        // 带载荷构造：`some(v)`。载荷域见 Check（≤64 位标量/bool/char/对象）。
        val sym = callee.symbol
        if (sym.variantTypeName in ctx.flatVariants) {
            error("CoreToLow: flat variant 不接受载荷调用")
        }
        if (expr.args.size != 1) {
            error("CoreToLow: variant 构造期望 1 个载荷，实际 ${expr.args.size}")
        }
        val argSema = expr.args.single().type
        val arg = lowerExpr(expr.args.single())
        var pv = arg.value
        // MIXED 形态的 8 字节槽按载荷类型解释;浮点按位模式入槽,
        // 窄整数/bool 提升到存储宽度。
        if (sym.variantTypeName in ctx.variantMixed) {
            if (argSema is SemaType.Bits && argSema.arith == lumos.ast.NumArith.Float) {
                // 浮点载荷存位模式:f64→i64 全 8 字节、f32→i32 低 4 字节。
                val slotTy = if (argSema.width == 64) LowI64 else LowI32
                val bits = builder.temp(slotTy)
                builder.emit(LowCast(bits, pv, slotTy, LowCastKind.BitCast))
                pv = bits
            } else if ((argSema is SemaType.Bits && argSema.width <= 32) || argSema == SemaType.Bool) {
                val w = builder.temp(LowI32)
                builder.emit(LowCast(w, pv, LowI32, if (argSema == SemaType.Bool || (argSema as? SemaType.Bits)?.arith == lumos.ast.NumArith.Unsigned) LowCastKind.ZExt else LowCastKind.SExt))
                pv = w
            }
            if (arg.owned && isObjType(argSema)) {
                // owned 临时转移进槽(set_slot_obj retain 一份),归还多余的一份。
                return LV(boxedVariant(sym.variantTypeName, sym.tag, pv, argSema).also { release(pv, objPtr) }, true)
            }
            return LV(boxedVariant(sym.variantTypeName, sym.tag, pv, argSema), true)
        }
        if (argSema == SemaType.Bool) {
            val z = builder.temp(LowI32)
            builder.emit(LowCast(z, pv, LowI32, LowCastKind.ZExt))
            pv = z
        }
        return LV(boxedVariant(sym.variantTypeName, sym.tag, pv), true)
    }
    // UFCS：recv.f(a) = f(recv, a)，callee 是字段表达式且字段名命中具名函数或内建。
    if (expr.callee is CoreFieldExpr) {
        val field = expr.callee
        if (field.field in ufsBuiltins) {
            return lowerBuiltin(field.field, listOf(field.receiver) + expr.args, expr)
        }
        if (sigs.containsKey(field.field)) {
            val first = sigs.getValue(field.field).params.firstOrNull()
            // inout 首参：直接取绑定槽地址，绝不求值接收者（move 会清空槽）。
            val recvValue = if (first != null && first.ownership == Ownership.Inout) {
                val name = (field.receiver as? CoreNameExpr)?.name ?: error("CoreToLow: inout 接收者必须是绑定")
                slots.getValue(name)
            } else {
                lowerExpr(field.receiver).value
            }
            return lowerNamedCall(field.field, listOf(field.receiver) + expr.args, recvValue)
        }
    }
    if (callee != null && callee.symbol is FunSymbol && sigs.containsKey(callee.name)) {
        return lowerNamedCall(callee.name, expr.args)
    }
    // 函数值调用：闭包对象经运行时拆出 fn / env 后间接调用。
    val fnSema = expr.callee.type as? SemaType.Fun ?: error("CoreToLow: 被调者不是函数：${expr.callee.type}")
    val closure = lowerExpr(expr.callee)
    val argVs = expr.args.map { lowerExpr(it) }
    val fnT = builder.temp(LowType.Ptr(null))
    callRt(fnT, "rt_closure_fn", listOf(closure.value))
    val envT = builder.temp(LowType.Ptr(null))
    callRt(envT, "rt_closure_env", listOf(closure.value))
    val retTy = ctx.lowTypeOf(fnSema.ret).takeUnless { it == LowI32 && fnSema.ret == SemaType.Unit }
    val result = retTy?.let { builder.temp(it) }
    builder.emit(
        LowCallIndirect(
            result = result,
            fn = fnT,
            env = envT,
            args = argVs.map { it.value },
        ),
    )
    val pend = argVs.zip(expr.args.map { it.type }).filter { it.first.owned && !ctx.isVoidType(it.second) }
        .map { it.first.value to it.second }
    propagationCheck(pend)
    for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
    if (closure.owned) {
        release(closure.value, LowType.Ptr(null))
    }
    return LV(result ?: LowUnitValue, result != null)
}


/**
 * 具名函数调用（含 UFCS）。inout 位传绑定槽地址（不求值）；普通位按 borrow ABI，
 * owned 临时在调用完成后释放（Result 走分支释放）。`recvValue` 为 UFCS 预求值的接收者。
 */
internal fun CoreToLow.FunctionLowering.lowerNamedCall(
    fnName: String,
    args: List<CoreExpr>,
    recvValue: LowValue? = null,
): LV {
    val sig = sigs.getValue(fnName)
    val pend = mutableListOf<Pair<LowValue, SemaType>>()
    // mark 实参编译期擦除（签名已滤，实参同步滤）。
    val args = args.filterNot { it.type is SemaType.Mark }
    val argValues = args.mapIndexed { i, arg ->
        if (i == 0 && recvValue != null) {
            val recv = lowerExpr(arg)
            if (recv.owned && !ctx.isVoidType(arg.type)) pend += recv.value to arg.type
            recvValue
        } else {
            val p = sig.params.getOrNull(i)
            if (p != null && p.ownership == Ownership.Inout) {
                val nameExpr = arg as? CoreNameExpr ?: error("CoreToLow: var/mut 实参必须是绑定")
                slots[nameExpr.name] ?: error("CoreToLow: 未知绑定 ${nameExpr.name}")
            } else {
                val v = lowerExpr(arg)
                if (v.owned && !ctx.isVoidType(arg.type)) pend += v.value to arg.type
                v.value
            }
        }
    }
    val result = sig.ret?.let { builder.temp(it) }
    builder.emit(
        LowCall(
            result = result,
            callee = LowFuncRef(fnName, LowType.Func(sig.params.map { it.type }, sig.ret)),
            args = argValues,
        ),
    )
    propagationCheck(pend)
    for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
    return LV(result ?: LowUnitValue, result != null)
}


/** 数值转换；同宽同型直接透传,扩展/舍入按类型的 arith 能力分派。 */
internal fun CoreToLow.FunctionLowering.lowerCast(expr: CoreCastExpr): LV {
    if (expr.fallible) return lowerFallibleCast(expr)
    val inner = lowerExpr(expr.inner)
    val from = ctx.lowTypeOf(expr.inner.type)
    val to = ctx.lowTypeOf(expr.type)
    if (from == to) return inner
    val kind = when {
        from is LowType.Int && to is LowType.Int -> if (from.width < to.width) {
            if (isUnsignedInt(expr.inner.type)) LowCastKind.ZExt else LowCastKind.SExt
        } else {
            LowCastKind.Trunc
        }

        from is LowType.Int && to is LowType.Float -> if (isUnsignedInt(expr.inner.type)) LowCastKind.UIToFP else LowCastKind.SIToFP

        from is LowType.Float && to is LowType.Int -> if (isUnsignedInt(expr.type)) LowCastKind.FPToUI else LowCastKind.FPToSI

        from is LowType.Float && to is LowType.Float -> if (from.width < to.width) LowCastKind.FpExt else LowCastKind.FpTrunc

        else -> error("CoreToLow: 不支持的转换 ${expr.inner.type} -> ${expr.type}")
    }
    val result = builder.temp(to)
    builder.emit(LowCast(result, inner.value, to, kind))
    return LV(result, false)
}


/** 值域(数学值,Long 表示;宽度 ≤64 由 Check 与字面量域保证)。 */
private data class IntRange_(val min: Long, val max: Long)

private fun rangeOf(width: Int, unsigned: Boolean): IntRange_ = when {
    unsigned -> IntRange_(0L, if (width >= 64) -1L /* 全 1 位模式 */ else (1L shl width) - 1)
    width == 64 -> IntRange_(Long.MIN_VALUE, Long.MAX_VALUE)
    else -> IntRange_(-(1L shl (width - 1)), (1L shl (width - 1)) - 1)
}

/**
 * `x as? T`(可失败值保持):值域检查 + 成功路径转换 + 失败路径构造 `T or CastErr`
 * 的错误值(CastErr 是 flat 单变体,载荷即 tag 常量)。检查在源宽度类型下比较
 * (可失败当量必是收缩或符号受限扩展,目标域数学值落在源域内);结果经槽汇合。
 */
internal fun CoreToLow.FunctionLowering.lowerFallibleCast(expr: CoreCastExpr): LV {
    val okSema = (expr.type as? SemaType.Or)?.ok ?: error("CoreToLow: as? 的类型不是 Or: ${expr.type}")
    val srcSema = expr.inner.type as? SemaType.Bits ?: error("CoreToLow: as? 源不是整数: ${expr.inner.type}")
    val dstSema = okSema as? SemaType.Bits ?: error("CoreToLow: as? 目标不是整数: $okSema")
    val srcTy = ctx.lowTypeOf(srcSema) as LowType.Int
    val dstTy = ctx.lowTypeOf(dstSema)
    val srcUnsigned = srcSema.arith == NumArith.Unsigned
    val srcRange = rangeOf(srcSema.width, srcUnsigned)
    val range = rangeOf(dstSema.width, dstSema.arith == NumArith.Unsigned)
    val maxV = if (dstSema.width >= 64 && range.max == -1L) -1L else range.max

    val v = lowerExpr(expr.inner).value
    val resultType = ctx.lowTypeOf(expr.type) as LowType.Result

    // 域检查(按源符号性选比较)。目标边界若超出源类型可表示域,该侧检查永真
    // 直接跳过——否则边界常量按源位模式表示会出错(如 u8 上界 255 在 i8 是 -1)。
    val pred = if (srcUnsigned) LowCmpPred.Ule else LowCmpPred.Sle
    val checks = mutableListOf<LowTemp>()
    if (range.min > srcRange.min) {
        val lo = builder.temp(LowI1)
        builder.emit(LowCmp(lo, pred, LowConstInt(range.min, srcTy), v))
        checks += lo
    }
    if (maxV < srcRange.max) {
        val hi = builder.temp(LowI1)
        builder.emit(LowCmp(hi, pred, v, LowConstInt(maxV, srcTy)))
        checks += hi
    }
    val inRange = when (checks.size) {
        0 -> LowConstInt(1, LowI1)
        1 -> checks[0]
        else -> builder.temp(LowI1).also { builder.emit(LowBin(it, LowBinOp.And, checks[0], checks[1])) }
    }

    val slot = builder.alloca(resultType, "asq.result")
    val okBB = builder.newLabel("asq.ok")
    val errBB = builder.newLabel("asq.err")
    val endBB = builder.newLabel("asq.end")
    builder.terminate(LowCondBr(inRange, okBB, emptyList(), errBB, emptyList()))

    builder.position(okBB)
    val conv = builder.temp(dstTy)
    builder.emit(LowCast(conv, v, dstTy, plainCastKind(srcSema, dstSema)))
    val okRes = buildResult(resultType, true, LV(conv, false), dstSema)
    builder.emit(LowStore(slot, okRes))
    builder.terminate(LowBr(endBB, emptyList()))

    builder.position(errBB)
    // CastErr 是 flat 单变体:错误载荷即行号常量 0(overflow)。
    val errRes = buildResult(resultType, false, LV(LowConstInt(0, LowI32), false), SemaType.Variant("CastErr"))
    builder.emit(LowStore(slot, errRes))
    builder.terminate(LowBr(endBB, emptyList()))

    builder.position(endBB)
    val result = builder.temp(resultType)
    builder.emit(LowLoad(result, slot, resultType))
    return LV(result, true)
}

/** 不可失败转换的指令选择(宽度与符号;与 lowerCast 的类型对规则一致)。 */
internal fun plainCastKind(src: SemaType.Bits, dst: SemaType.Bits): LowCastKind = when {
    src.width < dst.width -> if (src.arith == NumArith.Unsigned) LowCastKind.ZExt else LowCastKind.SExt

    src.width > dst.width -> LowCastKind.Trunc
    else -> LowCastKind.BitCast
}

/** 字符串字面量：字节进只读全局，求值时经 rt_new_str 构造托管对象。 */
internal fun CoreToLow.FunctionLowering.lowerStringLit(expr: CoreStringLit): LV {
    val globalName = ctx.stringGlobals.getOrPut(expr.value) { ".str.${ctx.stringCounter++}" }
    val byteLen = expr.value.encodeToByteArray().size
    val result = builder.temp(LowType.Ptr(null))
    builder.emit(
        LowCall(
            result,
            LowFuncRef("rt_new_str", LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null))),
            listOf(LowGlobalRef(globalName, LowType.Ptr(null)), LowConstInt(byteLen.toLong(), LowI32)),
        ),
    )
    return LV(result, true)
}


/** tag 读取：Result 读结构体字段 0；flat variant（含表 enum）的值本身就是 tag，直接透传。 */
internal fun CoreToLow.FunctionLowering.lowerTag(expr: CoreTagExpr): LV {
    val scrutType = expr.value.type
    if (scrutType is SemaType.Or) {
        val value = lowerExpr(expr.value)
        val resultType = ctx.lowTypeOf(scrutType)
        val addr = addressOf(value.value, resultType)
        val tagPtr = builder.temp(LowType.Ptr(LowI32))
        builder.emit(LowGep(tagPtr, addr, listOf(ctx.zeroI32)))
        val tag = builder.temp(LowI32)
        builder.emit(LowLoad(tag, tagPtr, LowI32))
        if (value.owned) releaseResult(value.value, resultType as LowType.Result, scrutType)
        return LV(tag, false)
    }
    if (scrutType is SemaType.Variant && scrutType.name in ctx.flatVariants) {
        return lowerExpr(expr.value)
    }
    if (scrutType is SemaType.Variant) {
        // boxed variant:tag 在槽 0(MIXED 形态经 rt_slot_i32,record 形态 rt_i32_field)。
        val v = lowerExpr(expr.value)
        val t = builder.temp(LowI32)
        if (scrutType.name in ctx.variantMixed) {
            callRt(t, "rt_slot_i32", listOf(v.value, ctx.zeroI32))
        } else {
            callRt(t, "rt_i32_field", listOf(v.value, ctx.zeroI32))
        }
        borrowReceiver(v, scrutType)
        return LV(t, false)
    }
    // 其余（i32 等 match scrut）：tag 就是值本身。
    return lowerExpr(expr.value)
}


/** 载荷读取：Result 按 ok（字段 1）/ err（字段 2）取值；boxed variant 的载荷在槽 1。 */
internal fun CoreToLow.FunctionLowering.lowerPayload(expr: CorePayloadExpr): LV {
    val scrutType = expr.value.type
    if (scrutType is SemaType.Or && expr.ok != null) {
        val value = lowerExpr(expr.value)
        val resultType = ctx.lowTypeOf(scrutType)
        val addr = addressOf(value.value, resultType)
        val fieldTy = ctx.lowTypeOf(expr.type)
        val fieldIndex = if (expr.ok) 1L else 2L
        val fieldPtr = builder.temp(LowType.Ptr(fieldTy))
        builder.emit(LowGep(fieldPtr, addr, listOf(LowConstInt(fieldIndex, LowI32))))
        val payload = builder.temp(fieldTy)
        builder.emit(LowLoad(payload, fieldPtr, fieldTy))
        if (value.owned) releaseResult(value.value, resultType as LowType.Result, scrutType)
        return LV(payload, false)
    }
    if (scrutType is SemaType.Variant && expr.ok == null && scrutType.name !in ctx.flatVariants) {
        val v = lowerExpr(expr.value)
        if (scrutType.name in ctx.variantMixed) {
            // MIXED 形态:槽 1 的 8 字节按载荷类型解释(窄低 4 位/宽全 8/对象 Obj*)。
            return when {
                isObjType(expr.type) -> {
                    val loaded = builder.temp(objPtr)
                    callRt(loaded, "rt_slot_obj", listOf(v.value, ctx.oneI32))
                    callRt(null, "rt_retain", listOf(loaded))
                    borrowReceiver(v, scrutType)
                    LV(loaded, true)
                }

                expr.type is SemaType.Bits && expr.type.width > 32 -> {
                    val w = builder.temp(LowI64)
                    callRt(w, "rt_slot_i64", listOf(v.value, ctx.oneI32))
                    borrowReceiver(v, scrutType)
                    val r = builder.temp(ctx.lowTypeOf(expr.type))
                    val kind = if (expr.type.arith == lumos.ast.NumArith.Float) LowCastKind.BitCast else LowCastKind.Trunc
                    builder.emit(LowCast(r, w, ctx.lowTypeOf(expr.type), kind))
                    LV(r, false)
                }

                expr.type is SemaType.Bits && expr.type.arith == lumos.ast.NumArith.Float -> {
                    // f32 载荷:位模式在槽低 4 字节,BitCast 还原。
                    val raw = builder.temp(LowI32)
                    callRt(raw, "rt_slot_i32", listOf(v.value, ctx.oneI32))
                    borrowReceiver(v, scrutType)
                    val r = builder.temp(ctx.lowTypeOf(expr.type))
                    builder.emit(LowCast(r, raw, ctx.lowTypeOf(expr.type), LowCastKind.BitCast))
                    LV(r, false)
                }

                else -> {
                    val raw = builder.temp(LowI32)
                    callRt(raw, "rt_slot_i32", listOf(v.value, ctx.oneI32))
                    borrowReceiver(v, scrutType)
                    when {
                        expr.type == SemaType.Bool -> {
                            val b = builder.temp(LowI1)
                            builder.emit(LowCast(b, raw, LowI1, LowCastKind.Trunc))
                            LV(b, false)
                        }

                        expr.type is SemaType.Bits && expr.type.width < 32 -> {
                            val r = builder.temp(ctx.lowTypeOf(expr.type))
                            builder.emit(LowCast(r, raw, ctx.lowTypeOf(expr.type), LowCastKind.Trunc))
                            LV(r, false)
                        }

                        else -> LV(raw, false)
                    }
                }
            }
        }
        // record 形态：载荷在槽 1，按 i32 读，bool 载荷截到 i1。
        val raw = builder.temp(LowI32)
        callRt(
            raw, "rt_i32_field",
            listOf(v.value, ctx.oneI32),
        )
        borrowReceiver(v, scrutType)
        if (expr.type == SemaType.Bool) {
            val b = builder.temp(LowI1)
            builder.emit(LowCast(b, raw, LowI1, LowCastKind.Trunc))
            return LV(b, false)
        }
        return LV(raw, false)
    }
    error("CoreToLow: 暂不支持该载荷读取")
}


/** `Result::ok(v)` / `Result::err(e)` 构造；复用 fail 出口的 buildResult。 */
internal fun CoreToLow.FunctionLowering.lowerResult(expr: CoreResultExpr): LV {
    if (expr.qualifier != "Result" || expr.args.size != 1) {
        error("CoreToLow: 暂不支持构造器 ${expr.qualifier}::${expr.variant}")
    }
    val resultType = ctx.lowTypeOf(expr.type) as? LowType.Result
        ?: error("CoreToLow: Result 构造器的类型不是 LowType.Result: ${expr.type}")
    val payload = expr.args.single()
    val lv = if (ctx.isVoidType(payload.type)) null else lowerExpr(payload)
    val result = buildResult(resultType, expr.variant == "ok", lv, payload.type)
    // 构造出的 Result 拥有载荷引用（转移或 retain 的一份），交给消费方。
    return LV(result, true)
}


/**
 * boxed variant 构造：`rt_new_record(id, n)` + 槽 0 写 tag、槽 1 写载荷
 * （载荷恒按 i32 槽存储）。
 */
internal fun CoreToLow.FunctionLowering.boxedVariant(
    typeName: String,
    tag: Int,
    payload: LowValue?,
    payloadType: SemaType? = null,
): LowValue {
    val id = ctx.structIds[typeName] ?: error("CoreToLow: 未知 variant 类型 $typeName")
    // MIXED 形态:槽 0 tag、槽 1 载荷(8 字节槽;释放/克隆/深比较走 MIXED 机制)。
    if (typeName in ctx.variantMixed) {
        val hasObj = payloadType != null && isObjType(payloadType)
        val obj = builder.temp(objPtr)
        callRt(obj, "rt_new_mixed", listOf(LowConstInt(id.toLong(), LowI32), LowConstInt(2, LowI32), LowConstInt(if (hasObj) 2 else 0, LowI32)))
        callRt(null, "rt_set_slot_i32", listOf(obj, ctx.zeroI32, LowConstInt(tag.toLong(), LowI32)))
        if (payload != null && payloadType != null) {
            when {
                hasObj -> callRt(null, "rt_set_slot_obj", listOf(obj, ctx.oneI32, payload))
                payloadType is SemaType.Bits && payloadType.width > 32 ->
                    callRt(null, "rt_set_slot_i64", listOf(obj, ctx.oneI32, payload))

                else -> callRt(null, "rt_set_slot_i32", listOf(obj, ctx.oneI32, payload))
            }
        }
        return obj
    }
    val slots = ctx.variantSlotCount.getValue(typeName)
    val obj = builder.temp(objPtr)
    callRt(
        obj, "rt_new_record",
        listOf(LowConstInt(id.toLong(), LowI32), LowConstInt(slots.toLong(), LowI32)),
    )
    callRt(
        null, "rt_set_i32_field",
        listOf(obj, ctx.zeroI32, LowConstInt(tag.toLong(), LowI32)),
    )
    if (payload != null) {
        callRt(
            null, "rt_set_i32_field",
            listOf(obj, ctx.oneI32, payload),
        )
    }
    return obj
}


/** struct 是否含对象槽（决定槽读写的 rt 函数族）。 */
internal fun CoreToLow.FunctionLowering.structIsMixed(name: String): Boolean = structMixedCache.getOrPut(name) {
    val decl = ctx.structDecls.getValue(name)
    decl.fields.any { f -> f.sema?.let { isObj(it) } == true }
}
