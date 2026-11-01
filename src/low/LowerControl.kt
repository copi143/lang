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

    internal fun CoreToLow.FunctionLowering.lowerBlock(block: CoreBlock) {
        val depth = ownedScopes.size
        ownedScopes.addLast(mutableListOf())
        for (stmt in block.stmts) {
            if (builder.terminated()) break
            lowerStmt(stmt)
        }
        if (!builder.terminated()) {
            releaseFrame()
        }
        // 栈平衡：退出 / break 路径可能已释放并弹出更深的帧。
        while (ownedScopes.size > depth) ownedScopes.removeLast()
    }


    internal fun CoreToLow.FunctionLowering.lowerStmt(stmt: CoreStmt) {
        when (stmt) {
            is CoreBindStmt -> {
                // void 值也必须求值（调用副作用）；只是不需要槽位。
                val v = lowerExpr(stmt.value)
                if (!isVoidType(stmt.value.type)) {
                    val sema = stmt.value.type
                    // 借用绑定（match 载荷等）不接管引用：直接存值，不参与释放。
                    val value = if (stmt.owned) takeOwnership(v, sema) else v.value
                    val slot = builder.alloca(lowTypeOf(sema), stmt.name)
                    slots[stmt.name] = slot
                    if (stmt.owned && (isObj(sema) || sema is SemaType.Or)) {
                        ownedScopes.last() += Triple(stmt.name, lowTypeOf(sema), sema)
                    }
                    builder.emit(LowStore(slot, value))
                }
            }

            is CoreAssignStmt -> {
                when (val t = stmt.target) {
                    is CoreNameLValue -> {
                        val slot = slots[t.name]
                            ?: error("CoreToLow: 未知赋值目标 ${t.name}")
                        val v = lowerExpr(stmt.value)
                        val sema = stmt.value.type
                        if (isObj(sema)) {
                            // 值语义覆盖：先释放槽里的旧引用，再接管新值。
                            val ty = lowTypeOf(sema)
                            val old = builder.temp(ty)
                            builder.emit(LowLoad(old, slot, ty))
                            release(old, ty)
                            builder.emit(LowStore(slot, takeOwnership(v, sema)))
                        } else if (sema is SemaType.Or && lowTypeOf(sema) is LowResult) {
                            val ty = lowTypeOf(sema) as LowResult
                            val old = builder.temp(ty)
                            builder.emit(LowLoad(old, slot, ty))
                            releaseResult(old, ty, sema)
                            if (!v.owned) retainResult(v.value, ty, sema)
                            builder.emit(LowStore(slot, v.value))
                        } else {
                            builder.emit(LowStore(slot, v.value))
                        }
                    }

                    is CoreIndexLValue -> {
                        // 数组元素写：变异点，先按需 COW。
                        val arr = mutationBase(t.receiver, stmt)
                        val idx = lowerExpr(t.index).value
                        val v = lowerExpr(stmt.value).value
                        callRt(
                            null, "rt_i32_put",
                            listOf(arr, idx, v),
                        )
                    }

                    is CoreFieldLValue -> {
                        val fieldSema = fieldSemaOf(t.receiver, t.field)
                        val structName = structNameOf(t.receiver)
                            ?: error("CoreToLow: 字段接收者不是 struct")
                        val obj = mutationBase(t.receiver, stmt)
                        val index = fieldIndexOf(t.receiver, t.field)
                        if (isObj(fieldSema)) {
                            val v = lowerExpr(stmt.value)
                            callRt(
                                null, "rt_set_slot_obj",
                                listOf(obj, LowConstInt(index.toLong(), LowI32), v.value),
                            )
                            // set_slot_obj 内部 retain 即接管；owned 临时归还多余一份。
                            if (v.owned) release(v.value, lowTypeOf(fieldSema))
                        } else {
                            val v = lowerExpr(stmt.value).value
                            // mixed 对象用 8 字节槽系；纯标量 record 是紧凑 i32 布局。
                            val fn = if (structIsMixed(structName)) "rt_set_slot_i32" else "rt_set_i32_field"
                            callRt(
                                null, fn,
                                listOf(obj, LowConstInt(index.toLong(), LowI32), v),
                            )
                        }
                    }

                    is CoreDerefLValue -> {
                        val address = lowerExpr(t.expr).value
                        val v = lowerExpr(stmt.value)
                        builder.emit(LowStore(address, v.value))
                    }
                }
            }

            is CoreExprStmt -> {
                val v = lowerExpr(stmt.expr)
                dropOwnedTemp(v, stmt.expr.type)
            }

            is CoreMultiBranch -> lowerMulti(stmt)

            is CoreExitStmt -> lowerExit(stmt)

            is CoreScopeStmt -> lowerBlock(stmt.block)

            is CoreWhileStmt -> lowerWhile(stmt)

            is CoreBreakStmt -> {
                val (end, depth) = loopEnds.lastOrNull()
                    ?: error("CoreToLow: break 不在循环中")
                // 循环体内的 owned 绑定随跳出一并释放。
                while (ownedScopes.size > depth) releaseFrame()
                builder.terminate(LowBr(end, emptyList()))
            }

            is CoreForStmt -> error("CoreToLow: for 应已由 LowerFor 下降")
        }
    }


    internal fun CoreToLow.FunctionLowering.lowerWhile(stmt: CoreWhileStmt) {
        val condLabel = builder.newLabel("while.cond")
        val bodyLabel = builder.newLabel("while.body")
        val endLabel = builder.newLabel("while.end")

        builder.terminate(LowBr(condLabel, emptyList()))
        builder.position(condLabel)
        val cond = lowerExpr(stmt.cond)
        builder.terminate(LowCondBr(cond.value, bodyLabel, emptyList(), endLabel, emptyList()))

        builder.position(bodyLabel)
        loopEnds.addLast(endLabel to ownedScopes.size)
        lowerBlock(stmt.body)
        loopEnds.removeLast()
        if (!builder.terminated()) builder.terminate(LowBr(condLabel, emptyList()))

        builder.position(endLabel)
    }


    internal fun CoreToLow.FunctionLowering.lowerMulti(stmt: CoreMultiBranch) {
        val end = builder.newLabel("multi.end")
        var next = builder.currentLabel()

        for (branch in stmt.branches) {
            builder.position(next)
            val cond = lowerExpr(branch.cond).value
            val body = builder.newLabel("multi.body")
            val cont = builder.newLabel("multi.next")
            builder.terminate(LowCondBr(cond, body, emptyList(), cont, emptyList()))
            builder.position(body)
            lowerBlock(branch.block)
            if (!builder.terminated()) builder.terminate(LowBr(end, emptyList()))
            next = cont
        }

        builder.position(next)
        stmt.elseBlock?.let(::lowerBlock)
        if (!builder.terminated()) builder.terminate(LowBr(end, emptyList()))
        builder.position(end)
    }


    internal fun CoreToLow.FunctionLowering.lowerFieldAddr(lvalue: CoreFieldLValue): LowValue {
        val base = lowerLValueValue(lvalue.receiver)
        val fieldType = fieldTypeOf(lvalue)
        val index = fieldIndexOf(lvalue.receiver, lvalue.field)
        val ptr = builder.temp(LowPtr(fieldType))
        builder.emit(LowGep(ptr, base, listOf(LowConstInt(index.toLong(), LowI32))))
        return ptr
    }


    internal fun CoreToLow.FunctionLowering.lowerIndexAddr(lvalue: CoreIndexLValue): LowValue {
        val base = lowerLValueValue(lvalue.receiver)
        val index = lowerExpr(lvalue.index).value
        val elemType = elemTypeOf(lvalue.receiver)
        val ptr = builder.temp(LowPtr(elemType))
        builder.emit(LowGep(ptr, base, listOf(index)))
        return ptr
    }


    internal fun CoreToLow.FunctionLowering.lowerLValueValue(lvalue: CoreLValue): LowValue = when (lvalue) {
        is CoreNameLValue -> {
            val slot = slots[lvalue.name]
                ?: error("CoreToLow: 未知绑定 ${lvalue.name}")
            val type = lvalueType(lvalue)
            val loaded = builder.temp(type)
            builder.emit(LowLoad(loaded, slot, type))
            loaded
        }

        is CoreFieldLValue -> {
            val addr = lowerFieldAddr(lvalue)
            val type = fieldTypeOf(lvalue)
            val loaded = builder.temp(type)
            builder.emit(LowLoad(loaded, addr, type))
            loaded
        }

        is CoreDerefLValue -> lowerExpr(lvalue.expr).value

        is CoreIndexLValue -> lowerIndexAddr(lvalue)
    }


    internal fun CoreToLow.FunctionLowering.lvalueType(lvalue: CoreLValue): LowType = when (lvalue) {
        is CoreNameLValue -> lvalue.symbol?.type?.let(::lowTypeOf) ?: LowPtr(null)
        is CoreFieldLValue -> fieldTypeOf(lvalue)
        is CoreDerefLValue -> LowPtr(null)
        is CoreIndexLValue -> elemTypeOf(lvalue.receiver)
    }


    internal fun CoreToLow.FunctionLowering.fieldTypeOf(lvalue: CoreFieldLValue): LowType {
        val structName = structNameOf(lvalue.receiver) ?: error("CoreToLow: 字段接收者不是 struct")
        val index = structFieldIndex[structName]?.get(lvalue.field)
            ?: error("CoreToLow: struct $structName 没有字段 ${lvalue.field}")
        return structTypes.getValue(structName).fields[index]
    }


    internal fun CoreToLow.FunctionLowering.fieldIndexOf(receiver: CoreLValue, field: String): Int {
        val structName = structNameOf(receiver) ?: error("CoreToLow: 字段接收者不是 struct")
        return structFieldIndex[structName]?.get(field)
            ?: error("CoreToLow: struct $structName 没有字段 $field")
    }


    internal fun CoreToLow.FunctionLowering.structNameOf(lvalue: CoreLValue): String? = when (lvalue) {
        is CoreNameLValue -> (lvalue.symbol?.type as? SemaType.Struct)?.name
        is CoreFieldLValue -> null
        is CoreDerefLValue -> null
        is CoreIndexLValue -> null
    }


    internal fun CoreToLow.FunctionLowering.elemTypeOf(receiver: CoreLValue): LowType = when (receiver) {
        is CoreNameLValue -> {
            val type = receiver.symbol?.type
            if (type == SemaType.ArrayI32) LowI32
            else error("CoreToLow: 暂不支持该下标接收者")
        }

        else -> error("CoreToLow: 暂不支持该下标接收者")
    }


    internal fun CoreToLow.FunctionLowering.lowerExit(stmt: CoreExitStmt) {
        val target = stmt.target
        val isFunExit = target is FunctionFrame && coreFun != null && target.frameId == coreFun.frameId
        val isLambdaExit = target is LambdaFrame && lambdaCtx != null && target.frameId == lambdaCtx.expr.frameId
        if (!isFunExit && !isLambdaExit) {
            return lowerNonLocalExit(stmt, target)
        }
        commitInout(stmt.effect == ExitEffect.Success)
        val value = stmt.value
        val resultType = currentRet as? LowResult
        if (resultType != null) {
            val lv = if (value == null || isVoidType(value.type)) null else lowerExpr(value)
            // `return g()` 且 g 也返回同类型 Result 时，直接返回已有 Result。
            if (stmt.effect == ExitEffect.Success && lv != null && lowTypeOf(value!!.type) == resultType) {
                val orTy = value.type as? SemaType.Or
                if (!lv.owned && orTy != null) retainResult(lv.value, resultType, orTy)
                releaseAllOwned()
                builder.terminate(LowReturn(lv.value))
            } else {
                val ok = stmt.effect == ExitEffect.Success
                val payloadSema = if (value != null && !isVoidType(value.type)) value.type else null
                val result = buildResult(resultType, ok, lv, payloadSema)
                releaseAllOwned()
                builder.terminate(LowReturn(result))
            }
            return
        }
        if (stmt.effect != ExitEffect.Success) {
            error("CoreToLow: 非 Result 函数不能 fail")
        }
        if (value == null || isVoidType(value.type)) {
            releaseAllOwned()
            builder.terminate(LowReturn(null))
        } else {
            val lv = lowerExpr(value)
            // 返回 borrow 的对象值时拷贝一份；owned（move / 构造 / 调用）直接转移。
            if (!lv.owned && isObj(value.type)) retain(lv.value, lowTypeOf(value.type))
            releaseAllOwned()
            builder.terminate(LowReturn(lv.value))
        }
    }
