package lumos.low

/**
 * 语句与控制流下降（FunctionLowering 扩展）：块 / 绑定 / 赋值 / while / 多分支、
 * LValue 寻址（字段与下标的槽地址）、本帧 return / fail 出口。非局部退出见
 * LowerNonLocal.kt。程序级状态经 `ctx` 访问。
 */


import lumos.ast.SemaType
import lumos.ast.core.*
import lumos.ast.low.*

internal fun CoreToLow.FunctionLowering.lowerBlock(block: CoreBlock, scoped: Boolean = true) {
    val depth = ownedScopes.size
    // 块级名字作用域：块内同名绑定（如 or e => e 的 arm 绑定遮蔽外层 e）
    // 不得外泄，退出块时恢复外层可见性。tailExpr 与 lambda body 同域的调用方
    // 传 scoped=false（tail 引用 body 内的 anf 临时）。
    val savedSlots = if (scoped) HashMap(slots) else null
    ownedScopes.addLast(mutableListOf())
    for (stmt in block.stmts) {
        if (builder.terminated()) break
        lowerStmt(stmt)
    }
    // 自己的帧仍在才由此处释放：break 的连锁释放可能已把本帧（连同更深的）弹掉，
    // 此时绝不能弹外层帧（否则循环体每轮误释放外层绑定）。
    if (!builder.terminated() && ownedScopes.size == depth + 1) {
        releaseFrame()
    }
    // 栈平衡：退出 / break 路径可能已释放并弹出更深的帧。
    while (ownedScopes.size > depth) ownedScopes.removeLast()
    if (savedSlots != null) {
        slots.clear()
        slots.putAll(savedSlots)
    }
}


internal fun CoreToLow.FunctionLowering.lowerStmt(stmt: CoreStmt) {
    when (stmt) {
        is CoreBindStmt -> {
            // void 值也必须求值（调用副作用）；只是不需要槽位。
            val v = lowerExpr(stmt.value)
            if (!ctx.isVoidType(stmt.value.type)) {
                val sema = stmt.value.type
                // 借用绑定（match 载荷等）不接管引用：直接存值，不参与释放。
                val value = if (stmt.owned) takeOwnership(v, sema) else v.value
                val slot = builder.alloca(ctx.lowTypeOf(sema), stmt.name)
                slots[stmt.name] = slot
                if (stmt.owned && (isObj(sema) || sema is SemaType.Or)) {
                    ownedScopes.last() += Triple(stmt.name, ctx.lowTypeOf(sema), sema)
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
                        val ty = ctx.lowTypeOf(sema)
                        val old = builder.temp(ty)
                        builder.emit(LowLoad(old, slot, ty))
                        release(old, ty)
                        builder.emit(LowStore(slot, takeOwnership(v, sema)))
                    } else if (sema is SemaType.Or && ctx.lowTypeOf(sema) is LowType.Result) {
                        val ty = ctx.lowTypeOf(sema) as LowType.Result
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
                    // 数组元素写：变异点，先按需 COW；对象元素经 rt_set_slot_obj
                    // (retain 新值并释放旧值),标量 rt_array_slot 定址后类型化 store。
                    val arr = mutationBase(t.receiver, stmt)
                    val idx = lowerExpr(t.index).value
                    val elem = arrayElemSemaOf(t.receiver)
                    if (ctx.isObjElem(elem)) {
                        val v = lowerExpr(stmt.value)
                        callRt(null, "rt_set_slot_obj", listOf(arr, idx, v.value))
                        if (v.owned) release(v.value, objPtr)
                    } else {
                        val elemTy = ctx.lowTypeOf(elem)
                        val slot = builder.temp(LowType.Ptr(elemTy))
                        callRt(
                            slot,
                            "rt_array_slot",
                            listOf(arr, idx, LowConstInt(ctx.arrayElemBytes(elem).toLong(), LowI32))
                        )
                        val v = lowerExpr(stmt.value).value
                        builder.emit(LowStore(slot, v))
                    }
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
                        if (v.owned) release(v.value, ctx.lowTypeOf(fieldSema))
                    } else {
                        var v = lowerExpr(stmt.value).value
                        // bool 字段按 i32 槽存储:与构造路径对称,入槽前统一到 i32。
                        if (fieldSema == SemaType.Bool) {
                            v = if (v is LowConstInt) LowConstInt(v.value, LowI32) else {
                                val w = builder.temp(LowI32)
                                builder.emit(LowCast(w, v, LowI32, LowCastKind.ZExt))
                                w
                            }
                        }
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
            val frame = findLoop(stmt.label) ?: error("CoreToLow: break 不在循环中")
            // 只在本路径释放循环体内的 owned 绑定，不弹栈（其它路径仍要走到块尾）。
            releaseScopesDownTo(frame.depth)
            builder.terminate(LowBr(frame.end, emptyList()))
        }

        is CoreContinueStmt -> {
            val frame = findLoop(stmt.label) ?: error("CoreToLow: continue 不在循环中")
            releaseScopesDownTo(frame.depth)
            builder.terminate(LowBr(frame.cont, emptyList()))
        }

        is CoreForStmt -> error("CoreToLow: for 应已由 LowerFor 下降")
    }
}

/** 由内到外找目标循环：无标签取最内层，有标签取最近的同名循环。 */
internal fun CoreToLow.FunctionLowering.findLoop(label: String?): LoopFrame? {
    if (label == null) return loopEnds.lastOrNull()
    for (i in loopEnds.indices.reversed()) if (loopEnds[i].label == label) return loopEnds[i]
    return null
}


internal fun CoreToLow.FunctionLowering.lowerWhile(stmt: CoreWhileStmt) {
    val condLabel = builder.newLabel("while.cond")
    val bodyLabel = builder.newLabel("while.body")
    val endLabel = builder.newLabel("while.end")
    val stepLabel = stmt.step?.let { builder.newLabel("while.step") }
    // continue 指向 step（for 的递增）或 cond。
    val contLabel = stepLabel ?: condLabel

    builder.terminate(LowBr(condLabel, emptyList()))
    builder.position(condLabel)
    val cond = lowerExpr(stmt.cond)
    builder.terminate(LowCondBr(cond.value, bodyLabel, emptyList(), endLabel, emptyList()))

    builder.position(bodyLabel)
    loopEnds.addLast(LoopFrame(stmt.label, endLabel, contLabel, ownedScopes.size))
    lowerBlock(stmt.body)
    loopEnds.removeLast()
    if (!builder.terminated()) builder.terminate(LowBr(contLabel, emptyList()))

    if (stepLabel != null) {
        builder.position(stepLabel)
        lowerBlock(stmt.step)
        if (!builder.terminated()) builder.terminate(LowBr(condLabel, emptyList()))
    }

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
    val ptr = builder.temp(LowType.Ptr(fieldType))
    builder.emit(LowGep(ptr, base, listOf(LowConstInt(index.toLong(), LowI32))))
    return ptr
}


internal fun CoreToLow.FunctionLowering.lowerIndexAddr(lvalue: CoreIndexLValue): LowValue {
    val base = lowerLValueValue(lvalue.receiver)
    val index = lowerExpr(lvalue.index).value
    val elemType = elemTypeOf(lvalue.receiver)
    val ptr = builder.temp(LowType.Ptr(elemType))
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
    is CoreNameLValue -> lvalue.symbol?.type?.let { ctx.lowTypeOf(it) } ?: LowType.Ptr(null)
    is CoreFieldLValue -> fieldTypeOf(lvalue)
    is CoreDerefLValue -> LowType.Ptr(null)
    is CoreIndexLValue -> elemTypeOf(lvalue.receiver)
}


internal fun CoreToLow.FunctionLowering.fieldTypeOf(lvalue: CoreFieldLValue): LowType {
    val structName = structNameOf(lvalue.receiver) ?: error("CoreToLow: 字段接收者不是 struct")
    val index = ctx.structFieldIndex[structName]?.get(lvalue.field)
        ?: error("CoreToLow: struct $structName 没有字段 ${lvalue.field}")
    return ctx.structTypes.getValue(structName).fields[index]
}


internal fun CoreToLow.FunctionLowering.fieldIndexOf(receiver: CoreLValue, field: String): Int {
    val structName = structNameOf(receiver) ?: error("CoreToLow: 字段接收者不是 struct")
    return ctx.structFieldIndex[structName]?.get(field)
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
        val type = receiver.symbol?.type as? SemaType.Array
            ?: error("CoreToLow: 暂不支持该下标接收者")
        ctx.lowTypeOf(type.elem)
    }

    else -> error("CoreToLow: 暂不支持该下标接收者")
}

/** 下标写的元素类型：绑定或字段链（xs.buf[i] = v 的 buf 字段）上的数组元素。 */
internal fun CoreToLow.FunctionLowering.arrayElemSemaOf(receiver: CoreLValue): SemaType =
    when (receiver) {
        is CoreNameLValue -> receiver.symbol?.type as? SemaType.Array
        is CoreFieldLValue -> fieldSemaOf(receiver.receiver, receiver.field) as? SemaType.Array
        else -> null
    }?.elem ?: error("CoreToLow: 下标接收者缺少数组类型（${receiver::class.simpleName}）")


internal fun CoreToLow.FunctionLowering.lowerExit(stmt: CoreExitStmt) {
    val target = stmt.target
    val isFunExit = target is CoreFrame.Function && coreFun != null && target.frameId == coreFun.frameId
    val isLambdaExit = target is CoreFrame.Lambda && lambdaCtx != null && target.frameId == lambdaCtx.expr.frameId
    if (!isFunExit && !isLambdaExit) {
        return lowerNonLocalExit(stmt, target)
    }
    val value = stmt.value
    val resultType = currentRet as? LowType.Result
    if (resultType != null) {
        val lv = if (value == null || ctx.isVoidType(value.type)) null else lowerExpr(value)
        // `return g()` 且 g 也返回同类型 Result 时，直接返回已有 Result；
        // 此时 var 写回按 Result 实际 tag 决定（err 回滚），不是按语句效果。
        if (stmt.effect == ExitEffect.Success && lv != null && ctx.lowTypeOf(value!!.type) == resultType) {
            val orTy = value.type as? SemaType.Or
            if (!lv.owned && orTy != null) retainResult(lv.value, resultType, orTy)
            // 无 inout 参数时写回是空操作：保持直接返回（无 tag 拆装的透传形态）。
            if (inoutParams.isEmpty()) {
                releaseAllOwned()
                builder.terminate(LowReturn(lv.value))
                return
            }
            val addr = addressOf(lv.value, resultType)
            val tagPtr = builder.temp(LowType.Ptr(LowI32))
            builder.emit(LowGep(tagPtr, addr, listOf(ctx.zeroI32)))
            val tag = builder.temp(LowI32)
            builder.emit(LowLoad(tag, tagPtr, LowI32))
            val cond = builder.temp(LowI1)
            builder.emit(LowCmp(cond, LowCmpPred.Eq, tag, ctx.oneI32))
            val okBB = builder.newLabel("exit.res.ok")
            val errBB = builder.newLabel("exit.res.err")
            builder.terminate(LowCondBr(cond, okBB, emptyList(), errBB, emptyList()))
            builder.position(okBB)
            commitInout(success = true)
            releaseAllOwned()
            builder.terminate(LowReturn(lv.value))
            builder.position(errBB)
            commitInout(success = false)
            releaseAllOwned()
            builder.terminate(LowReturn(lv.value))
            return
        }
        val ok = stmt.effect == ExitEffect.Success
        val payloadSema = if (value != null && !ctx.isVoidType(value.type)) value.type else null
        // 顺序：先接管（buildResult 对 borrow 载荷 retain）再释放本地帧，否则载荷 rc 归零。
        commitInout(ok)
        val result = buildResult(resultType, ok, lv, payloadSema)
        releaseAllOwned()
        builder.terminate(LowReturn(result))
        return
    }
    if (stmt.effect != ExitEffect.Success) {
        error("CoreToLow: 非 Result 函数不能 fail")
    }
    if (value == null || ctx.isVoidType(value.type)) {
        commitInout(success = true)
        releaseAllOwned()
        builder.terminate(LowReturn(null))
    } else {
        val lv = lowerExpr(value)
        // 返回 borrow 的对象值时拷贝一份；owned（move / 构造 / 调用）直接转移。
        if (!lv.owned && isObj(value.type)) retain(lv.value, ctx.lowTypeOf(value.type))
        commitInout(success = true)
        releaseAllOwned()
        builder.terminate(LowReturn(lv.value))
    }
}
