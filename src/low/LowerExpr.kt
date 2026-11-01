package lang.low

import lang.ast.ActType
import lang.ast.AddrType
import lang.ast.ArrayType
import lang.ast.BinOp
import lang.ast.BindKind
import lang.ast.LocalSymbol
import lang.ast.BuiltinType
import lang.ast.BuiltinSymbol
import lang.ast.Color
import lang.ast.ConstSymbol
import lang.ast.EnumDecl
import lang.ast.FunSymbol
import lang.ast.FunType
import lang.ast.NamedType
import lang.ast.OrType
import lang.ast.ParenType
import lang.ast.PtrType
import lang.ast.SemaType
import lang.ast.SliceType
import lang.ast.StructDecl
import lang.ast.TableRowDecl
import lang.ast.Symbol
import lang.ast.TypeAst
import lang.ast.VariantSymbol
import lang.ast.VariantTypeDecl
import lang.core.CoreAssignStmt
import lang.core.CoreBinaryExpr
import lang.core.CoreBindStmt
import lang.core.CoreBlock
import lang.core.CoreBlockExpr
import lang.core.CoreBoolLit
import lang.core.CoreBreakStmt
import lang.core.CoreCallExpr
import lang.core.CoreCastExpr
import lang.core.CoreCharLit
import lang.core.CoreExitStmt
import lang.core.CoreDerefLValue
import lang.core.CoreExpr
import lang.core.CoreExprStmt
import lang.core.CoreFieldExpr
import lang.core.CoreFieldLValue
import lang.core.CoreFloatLit
import lang.core.CoreForStmt
import lang.core.CoreFunction
import lang.core.CoreIndexExpr
import lang.core.CoreIndexLValue
import lang.core.CoreIntLit
import lang.core.CoreMatchExpr
import lang.core.CoreCatchExpr
import lang.core.CoreIfExpr
import lang.core.CoreLambdaExpr
import lang.core.CoreLValue
import lang.core.CoreMultiBranch
import lang.core.CoreNameExpr
import lang.core.CoreNameLValue
import lang.core.CoreNewExpr
import lang.core.CoreProgram
import lang.core.CorePayloadExpr
import lang.core.CoreResultExpr
import lang.core.CoreScopeStmt
import lang.core.CoreStmt
import lang.core.CoreStringLit
import lang.core.CoreTagExpr
import lang.core.CoreUnaryMinus
import lang.core.CoreWalk
import lang.core.CoreWhileStmt
import lang.core.CoreZeroExpr
import lang.core.ExitEffect
import lang.core.CoreFrameRef
import lang.core.FunctionFrame
import lang.core.InlinePolicy
import lang.core.LambdaFrame

    internal fun CoreToLow.FunctionLowering.lowerExpr(expr: CoreExpr): LV = when (expr) {
        is CoreIntLit -> LV(LowConstInt(expr.value, requireInt(expr.type)), false)
        is CoreFloatLit -> LV(LowConstFloat(expr.value, requireFloat(expr.type)), false)
        is CoreBoolLit -> LV(LowConstInt(if (expr.value) 1L else 0L, LowI1), false)
        is CoreCharLit -> LV(LowConstInt(expr.value.toLong(), requireInt(expr.type)), false)

        is CoreZeroExpr -> LV(zeroValue(lowTypeOf(expr.type)), false)

        is CoreNameExpr -> lowerName(expr)

        is CoreUnaryMinus -> {
            val inner = lowerExpr(expr.inner)
            val type = lowTypeOf(expr.type)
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
        val decl = structDecls.getValue(expr.typeName)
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
        val id = structIds.getValue(expr.typeName)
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
            val v = values[f.name] ?: zeroValue(LowI32)
            val fs = fieldSema[f.name] ?: SemaType.Unit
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
                // 只有最后一条非 Unit 表达式语句是块值。
                result = lowerExpr(stmt.expr)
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
        val table = enumTables.getValue(tableName)
        val isName = expr.field == "name"
        val colIndex = if (isName) -1 else table.columns.indexOfFirst { it.name == expr.field }
        if (!isName && colIndex < 0) {
            error("CoreToLow: 表 $tableName 没有列 ${expr.field}")
        }
        val sema: SemaType = if (isName) SemaType.Name
        else semaOfTypeAst(table.columns[colIndex].type) ?: SemaType.I32
        val colTy = lowTypeOf(sema)
        val recv = lowerExpr(expr.receiver).value
        val slot = builder.alloca(colTy, "col")
        val end = builder.newLabel("col.end")
        // 先在当前块终结 switch，再生成各行块（顺序不可颠倒）。
        val caseLabels = table.rows.mapIndexed { i, _ ->
            i.toLong() to builder.newLabel("col.$i")
        }
        builder.terminate(LowSwitch(recv, caseLabels, end))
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
            val g = stringGlobals.getOrPut(value) { ".str.${stringCounter++}" }
            return LowGlobalRef(g, LowPtr(null))
        }
        if (field == "name") return internString(row.name)
        val v = row.values[colIndex]
        return when (v) {
            is lang.ast.IntLit -> LowConstInt(v.value, lowTypeOf(sema) as? LowInt ?: LowI32)
            is lang.ast.BoolLit -> LowConstInt(if (v.value) 1L else 0L, if (sema == SemaType.Bool) LowI1 else LowI32)
            is lang.ast.CharLit -> LowConstInt(v.value.toLong(), LowI32)
            is lang.ast.FloatLit -> LowConstFloat(v.value, lowTypeOf(sema) as? LowFloat ?: LowF64)
            is lang.ast.StringLit -> {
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
        if (recvTy is SemaType.Variant && recvTy.name in enumTables) {
            return lowerTableColumn(expr, recvTy.name)
        }
        val structName = (recvTy as? SemaType.Struct)?.name
            ?: error("CoreToLow: 字段接收者不是 struct")
        val index = structFieldIndex[structName]?.get(expr.field)
            ?: error("CoreToLow: struct $structName 没有字段 ${expr.field}")
        val recv = lowerExpr(expr.receiver)
        val out = if (isObj(expr.type)) {
            // obj 字段读取是借用。
            val t = builder.temp(objPtr)
            callRt(t, "rt_slot_obj", listOf(recv.value, LowConstInt(index.toLong(), LowI32)))
            LV(t, false)
        } else {
            val fn = if (structIsMixed(structName)) "rt_slot_i32" else "rt_i32_field"
            val t = builder.temp(LowI32)
            callRt(t, fn, listOf(recv.value, LowConstInt(index.toLong(), LowI32)))
            LV(t, false)
        }
        borrowReceiver(recv, expr.receiver.type)
        return out
    }


    /** 下标读取：数组走 rt_i32_at（边界检查），string 走 rt_str_at（标量序）。 */
    internal fun CoreToLow.FunctionLowering.lowerIndex(expr: CoreIndexExpr): LV {
        val recvTy = expr.receiver.type
        if (recvTy != SemaType.ArrayI32 && recvTy != SemaType.Str) {
            error("CoreToLow: 暂不支持该下标表达式")
        }
        val recv = lowerExpr(expr.receiver)
        val index = lowerExpr(expr.index).value
        val fn = if (recvTy == SemaType.ArrayI32) "rt_i32_at" else "rt_str_at"
        val t = builder.temp(LowI32)
        callRt(t, fn, listOf(recv.value, index))
        borrowReceiver(recv, recvTy)
        return LV(t, false)
    }


    internal fun CoreToLow.FunctionLowering.lowerName(expr: CoreNameExpr): LV {
        val symbol: Symbol? = expr.symbol
        if (symbol is FunSymbol) {
            // 值上下文的具名函数：经适配器闭包统一到 (env, params...) ABI。
            val adapter = adapterFor(expr.name)
            val t = builder.temp(LowPtr(null))
            builder.emit(LowClosureCreate(t, adapter, emptyList(), null))
            return LV(t, true)
        }
        if (symbol is BuiltinSymbol) {
            error("CoreToLow: 内建函数 ${expr.name} 只能出现在调用位置")
        }
        if (symbol is VariantSymbol) {
            // flat variant（含表 enum 行）的值就是行号 tag；boxed 是 rt record 对象。
            if (symbol.variantTypeName in flatVariants) {
                return LV(LowConstInt(symbol.tag.toLong(), LowI32), false)
            }
            return LV(boxedVariant(symbol.variantTypeName, symbol.tag, payload = null), true)
        }
        if (symbol is ConstSymbol) {
            // def 常量：只支持整型字面量值，直接折叠。
            val v = symbol.value
            if (v is lang.ast.IntLit) {
                val t = lowTypeOf(symbol.type) as? LowInt ?: LowI32
                return LV(LowConstInt(v.value, t), false)
            }
            error("CoreToLow: def 常量 ${expr.name} 的值暂只支持整型字面量")
        }
        val slot = slots[expr.name]
        if (slot == null) {
            // void 绑定不建槽；引用它的表达式类型也是 Unit（CoreCheck 已保证自洽）。
            if (isVoidType(expr.type)) return LV(LowUnitValue, false)
            error("CoreToLow: 未知绑定 ${expr.name}")
        }
        val type = lowTypeOf(expr.type)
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
        BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div -> {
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
            val type = lowTypeOf(expr.type)
            val op = when (expr.op) {
                BinOp.Add -> LowBinOp.Add
                BinOp.Sub -> LowBinOp.Sub
                BinOp.Mul -> LowBinOp.Mul
                else -> LowBinOp.SDiv
            }
            val result = builder.temp(type)
            builder.emit(LowBin(result, op, lowerExpr(expr.left).value, lowerExpr(expr.right).value))
            LV(result, false)
        }

        BinOp.Eq, BinOp.Ne -> {
            val lt = expr.left.type
            val rt = expr.right.type
            // name 与 name / string 的比较走静态字节比较。
            val nameCmp = (lt == SemaType.Name && rt == SemaType.Name) ||
                (lt == SemaType.Name && rt == SemaType.Str) ||
                (lt == SemaType.Str && rt == SemaType.Name)
            // 对象内容比较（string / 数组 / boxed variant）走运行时逐字节比较。
            val objCmp = !nameCmp && (lt == SemaType.Str || lt == SemaType.ArrayI32 ||
                (lt is SemaType.Variant && lt.name !in flatVariants))
            if (nameCmp || objCmp) {
                val a = lowerExpr(expr.left)
                val b = lowerExpr(expr.right)
                val eq = builder.temp(LowI32)
                when {
                    lt == SemaType.Name && rt == SemaType.Name ->
                        callRt(eq, "rt_cstr_eq", listOf(a.value, b.value))

                    lt == SemaType.Name ->
                        callRt(eq, "rt_cstr_eq_str", listOf(a.value, b.value))

                    rt == SemaType.Name ->
                        callRt(eq, "rt_cstr_eq_str", listOf(b.value, a.value))

                    else ->
                        callRt(eq, "rt_i32_array_eq", listOf(a.value, b.value))
                }
                // 用毕释放（owned 临时在比较完成后归还）。
                if (a.owned) release(a.value, lowTypeOf(lt))
                if (b.owned) release(b.value, lowTypeOf(rt))
                val result = builder.temp(LowI1)
                val pred = if (expr.op == BinOp.Eq) LowCmpPred.Ne else LowCmpPred.Eq
                builder.emit(LowCmp(result, pred, eq, zeroI32))
                LV(result, false)
            } else {
                val pred = if (expr.op == BinOp.Eq) LowCmpPred.Eq else LowCmpPred.Ne
                val result = builder.temp(LowI1)
                builder.emit(LowCmp(result, pred, lowerExpr(expr.left).value, lowerExpr(expr.right).value))
                LV(result, false)
            }
        }

        BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> {
            val pred = when (expr.op) {
                BinOp.Lt -> LowCmpPred.Slt
                BinOp.Le -> LowCmpPred.Sle
                BinOp.Gt -> LowCmpPred.Sgt
                else -> LowCmpPred.Sge
            }
            val result = builder.temp(LowI1)
            builder.emit(LowCmp(result, pred, lowerExpr(expr.left).value, lowerExpr(expr.right).value))
            LV(result, false)
        }

        BinOp.And, BinOp.Or -> lowerShortCircuit(expr)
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
            return lowerBuiltin(callee.name, expr)
        }
        if (callee != null && callee.symbol is VariantSymbol) {
            // 带载荷构造：`some(v)`。载荷第一版为 i32 / bool（Check 保证）。
            val sym = callee.symbol as VariantSymbol
            if (sym.variantTypeName in flatVariants) {
                error("CoreToLow: flat variant 不接受载荷调用")
            }
            if (expr.args.size != 1) {
                error("CoreToLow: variant 构造期望 1 个载荷，实际 ${expr.args.size}")
            }
            val arg = lowerExpr(expr.args.single())
            var pv = arg.value
            if (expr.args.single().type == SemaType.Bool) {
                val z = builder.temp(LowI32)
                builder.emit(LowCast(z, pv, LowI32, LowCastKind.ZExt))
                pv = z
            }
            return LV(boxedVariant(sym.variantTypeName, sym.tag, pv), true)
        }
        // UFCS：recv.f(a) = f(recv, a)，callee 是字段表达式且字段名命中具名函数。
        if (expr.callee is CoreFieldExpr) {
            val field = expr.callee as CoreFieldExpr
            if (sigs.containsKey(field.field)) {
                val first = sigs.getValue(field.field).params.firstOrNull()
                // inout 首参：直接取绑定槽地址，绝不求值接收者（move 会清空槽）。
                val recvValue = if (first != null && first.ownership == Ownership.Inout) {
                    val name = (field.receiver as? CoreNameExpr)?.name
                        ?: error("CoreToLow: inout 接收者必须是绑定")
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
        val fnSema = expr.callee.type as? SemaType.Fun
            ?: error("CoreToLow: 被调者不是函数：${expr.callee.type}")
        val closure = lowerExpr(expr.callee)
        val argVs = expr.args.map { lowerExpr(it) }
        val fnT = builder.temp(LowPtr(null))
        callRt(fnT, "rt_closure_fn", listOf(closure.value))
        val envT = builder.temp(LowPtr(null))
        callRt(envT, "rt_closure_env", listOf(closure.value))
        val retTy = lowTypeOf(fnSema.ret).takeUnless { it == LowI32 && fnSema.ret == SemaType.Unit }
        val result = retTy?.let { builder.temp(it) }
        builder.emit(
            LowCallIndirect(
                result = result,
                fn = fnT,
                env = envT,
                args = argVs.map { it.value },
            ),
        )
        val pend = argVs.zip(expr.args.map { it.type })
            .filter { it.first.owned && !isVoidType(it.second) }
            .map { it.first.value to it.second }
        propagationCheck(pend)
        for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
        if (closure.owned && fnSema != SemaType.Unit) {
            release(closure.value, LowPtr(null))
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
        val argValues = args.mapIndexed { i, arg ->
            if (i == 0 && recvValue != null) {
                val recv = lowerExpr(arg)
                if (recv.owned && !isVoidType(arg.type)) pend += recv.value to arg.type
                recvValue
            } else {
                val p = sig.params.getOrNull(i)
                if (p != null && p.ownership == Ownership.Inout) {
                    val nameExpr = arg as? CoreNameExpr
                        ?: error("CoreToLow: var/mut 实参必须是绑定")
                    slots[nameExpr.name]
                        ?: error("CoreToLow: 未知绑定 ${nameExpr.name}")
                } else {
                    val v = lowerExpr(arg)
                    if (v.owned && !isVoidType(arg.type)) pend += v.value to arg.type
                    v.value
                }
            }
        }
        val result = sig.ret?.let { builder.temp(it) }
        builder.emit(
            LowCall(
                result = result,
                callee = LowFuncRef(fnName, LowFunc(sig.params.map { it.type }, sig.ret)),
                args = argValues,
            ),
        )
        propagationCheck(pend)
        for ((v, sema) in pend) dropOwnedTemp(LV(v, true), sema)
        return LV(result ?: LowUnitValue, result != null)
    }


    /** 数值转换；同宽同型直接透传。u8 无符号，其余整数有符号。 */
    internal fun CoreToLow.FunctionLowering.lowerCast(expr: CoreCastExpr): LV {
        val inner = lowerExpr(expr.inner)
        val from = lowTypeOf(expr.inner.type)
        val to = lowTypeOf(expr.type)
        if (from == to) return inner
        val kind = when {
            from is LowInt && to is LowInt ->
                if (from.width < to.width) {
                    if (expr.inner.type == SemaType.U8) LowCastKind.ZExt else LowCastKind.SExt
                } else {
                    LowCastKind.Trunc
                }

            from is LowInt && to is LowFloat ->
                if (expr.inner.type == SemaType.U8) LowCastKind.UIToFP else LowCastKind.SIToFP

            from is LowFloat && to is LowInt ->
                if (expr.type == SemaType.U8) LowCastKind.FPToUI else LowCastKind.FPToSI

            else -> error("CoreToLow: 不支持的转换 ${expr.inner.type} -> ${expr.type}")
        }
        val result = builder.temp(to)
        builder.emit(LowCast(result, inner.value, to, kind))
        return LV(result, false)
    }


    /** 字符串字面量：字节进只读全局，求值时经 rt_new_str 构造托管对象。 */
    internal fun CoreToLow.FunctionLowering.lowerStringLit(expr: CoreStringLit): LV {
        val globalName = stringGlobals.getOrPut(expr.value) { ".str.${stringCounter++}" }
        val byteLen = expr.value.encodeToByteArray().size
        val result = builder.temp(LowPtr(null))
        builder.emit(
            LowCall(
                result,
                LowFuncRef("rt_new_str", LowFunc(listOf(LowPtr(null), LowI32), LowPtr(null))),
                listOf(LowGlobalRef(globalName, LowPtr(null)), LowConstInt(byteLen.toLong(), LowI32)),
            ),
        )
        return LV(result, true)
    }


    /** tag 读取：Result 读结构体字段 0；flat variant（含表 enum）的值本身就是 tag，直接透传。 */
    internal fun CoreToLow.FunctionLowering.lowerTag(expr: CoreTagExpr): LV {
        val scrutType = expr.value.type
        if (scrutType is SemaType.Or) {
            val value = lowerExpr(expr.value)
            val resultType = lowTypeOf(scrutType)
            val addr = addressOf(value.value, resultType)
            val tagPtr = builder.temp(LowPtr(LowI32))
            builder.emit(LowGep(tagPtr, addr, listOf(zeroI32)))
            val tag = builder.temp(LowI32)
            builder.emit(LowLoad(tag, tagPtr, LowI32))
            if (value.owned) releaseResult(value.value, resultType as LowResult, scrutType)
            return LV(tag, false)
        }
        if (scrutType is SemaType.Variant && scrutType.name in flatVariants) {
            return lowerExpr(expr.value)
        }
        if (scrutType is SemaType.Variant) {
            // boxed variant：tag 在槽 0。
            val v = lowerExpr(expr.value)
            val t = builder.temp(LowI32)
            callRt(
                t, "rt_i32_field",
                listOf(v.value, zeroI32),
            )
            borrowReceiver(v, scrutType)
            return LV(t, false)
        }
        error("CoreToLow: 暂不支持该 tag 读取")
    }


    /** 载荷读取：Result 按 ok（字段 1）/ err（字段 2）取值；boxed variant 的载荷在槽 1。 */
    internal fun CoreToLow.FunctionLowering.lowerPayload(expr: CorePayloadExpr): LV {
        val scrutType = expr.value.type
        if (scrutType is SemaType.Or && expr.ok != null) {
            val value = lowerExpr(expr.value)
            val resultType = lowTypeOf(scrutType)
            val addr = addressOf(value.value, resultType)
            val fieldTy = lowTypeOf(expr.type)
            val fieldIndex = if (expr.ok) 1L else 2L
            val fieldPtr = builder.temp(LowPtr(fieldTy))
            builder.emit(LowGep(fieldPtr, addr, listOf(LowConstInt(fieldIndex, LowI32))))
            val payload = builder.temp(fieldTy)
            builder.emit(LowLoad(payload, fieldPtr, fieldTy))
            if (value.owned) releaseResult(value.value, resultType as LowResult, scrutType)
            return LV(payload, false)
        }
        if (scrutType is SemaType.Variant && expr.ok == null && scrutType.name !in flatVariants) {
            // boxed variant：载荷在槽 1，按 i32 读，bool 载荷截到 i1。
            val v = lowerExpr(expr.value)
            val raw = builder.temp(LowI32)
            callRt(
                raw, "rt_i32_field",
                listOf(v.value, oneI32),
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
        val resultType = lowTypeOf(expr.type) as? LowResult
            ?: error("CoreToLow: Result 构造器的类型不是 LowResult: ${expr.type}")
        val payload = expr.args.single()
        val lv = if (isVoidType(payload.type)) null else lowerExpr(payload)
        val result = buildResult(resultType, expr.variant == "ok", lv, payload.type)
        // 构造出的 Result 拥有载荷引用（转移或 retain 的一份），交给消费方。
        return LV(result, true)
    }


    /**
     * boxed variant 构造：`rt_new_record(id, n)` + 槽 0 写 tag、槽 1 写载荷
     * （与 emit 层布局对齐，载荷恒按 i32 槽存储）。
     */
    internal fun CoreToLow.FunctionLowering.boxedVariant(typeName: String, tag: Int, payload: LowValue?): LowValue {
        val id = structIds[typeName]
            ?: error("CoreToLow: 未知 variant 类型 $typeName")
        val slots = variantSlotCount.getValue(typeName)
        val obj = builder.temp(objPtr)
        callRt(
            obj, "rt_new_record",
            listOf(LowConstInt(id.toLong(), LowI32), LowConstInt(slots.toLong(), LowI32)),
        )
        callRt(
            null, "rt_set_i32_field",
            listOf(obj, zeroI32, LowConstInt(tag.toLong(), LowI32)),
        )
        if (payload != null) {
            callRt(
                null, "rt_set_i32_field",
                listOf(obj, oneI32, payload),
            )
        }
        return obj
    }


    /** struct 是否含对象槽（决定槽读写的 rt 函数族）。 */
    internal fun CoreToLow.FunctionLowering.structIsMixed(name: String): Boolean =
        structMixedCache.getOrPut(name) {
            val decl = structDecls.getValue(name)
            decl.fields.any { f -> semaOfTypeAst(f.type)?.let { isObj(it) } == true }
        }
