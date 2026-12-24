package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.core.pipeline.projectRuntimeArguments
import lumos.sema.isObjType

/**
 * CoreOwnership 的末次使用投影（LastUse）：move 位分析。
 *
 * 两遍遍历：前向把名字解析为绑定 id（luResolve*），后向活性分析
 * （luStmtB/luExprB/luCallB）在末次使用点上置 CoreNameExpr.move——
 * 供 Uniq 投影与 lowering 的引用转移使用。ANF 别名表（anfAliasMap）
 * 把 move 决策回写到用户可见的源名。状态在宿主 [CoreOwnership] 上。
 */
// ------------------------------------------------------ 末次使用（LastUse 投影）

internal fun CoreOwnership.analyzeLastUse() {
    for (coreFun in program.functions) {
        luResolveFun(coreFun)
        luBackwardFun(coreFun)
    }
    if (dumpOwnership) {
        for (d in decisions) println("[OWNERSHIP] ${d.stage} | ${d.kind} | ${d.name} | ${d.reason} @ ${d.spanText}")
    }
}

// ----- 第一遍：前向解析名字到 id -----

internal fun CoreOwnership.luResolveFun(coreFun: CoreFunction) {
    // id 来自 SlotResolve(管线位:Versionize 之后、本 pass 之前):本遍只把
    // 身份收进 LastUse 的侧表,不再自建作用域栈——同一套词法解析只写一份
    // (旧实现与 SlotResolve 各写一遍,影子绑定/捕获/mark 的规则各自演化)。
    // 注意:SlotResolve 的 id 是**每函数**从 0 分配(旧实现的计数器跨函数
    // 递增,全局唯一)——值键状态(localIds)因此必须按函数重置,否则函数 A
    // 的 bind id 0 会撞上函数 B 的 param id 0(param 使用点被误判本地绑定
    // → move 位 → core-local-move 违宪)。
    localIds.clear()
    luResolveBlock(coreFun.body)
}

internal fun CoreOwnership.luResolveBlock(block: CoreBlock) {
    for (stmt in block.stmts) luResolveStmt(stmt)
}

internal fun CoreOwnership.luResolveLValue(lv: CoreLValue) {
    when (lv) {
        is CoreNameLValue -> lv.slotId?.let { lvIds[lv] = it }
        is CoreFieldLValue -> luResolveLValue(lv.receiver)
        is CoreIndexLValue -> {
            luResolveLValue(lv.receiver)
            luResolveExpr(lv.index)
        }

        is CoreDerefLValue -> luResolveExpr(lv.expr)
    }
}

internal fun CoreOwnership.luResolveStmt(stmt: CoreStmt) {
    when (stmt) {
        is CoreBindStmt -> {
            luResolveExpr(stmt.value)
            // SlotResolve 的身份;borrowed(match 载荷)绑定不参与释放。
            stmt.slotId?.let { id ->
                bindIds[stmt] = id
                if (stmt.owned) localIds += id
            }
        }

        is CoreAssignStmt -> {
            luResolveLValue(stmt.target)
            luResolveExpr(stmt.value)
        }

        is CoreExprStmt -> luResolveExpr(stmt.expr)
        is CoreMultiBranch -> {
            stmt.branches.forEach { luResolveExpr(it.cond); luResolveBlock(it.block) }
            stmt.elseBlock?.let { luResolveBlock(it) }
        }

        is CoreWhileStmt -> {
            luResolveExpr(stmt.cond)
            luResolveBlock(stmt.body)
            stmt.step?.let { luResolveBlock(it) }
        }

        is CoreForStmt -> {
            luResolveExpr(stmt.start)
            stmt.end?.let { luResolveExpr(it) }
            forIds[stmt] = stmt.loopVarSlotId
            luResolveBlock(stmt.body)
        }

        is CoreExitStmt -> stmt.value?.let { luResolveExpr(it) }
        is CoreBreakStmt -> Unit
        is CoreContinueStmt -> Unit
        is CoreScopeStmt -> luResolveBlock(stmt.block)
    }
}

internal fun CoreOwnership.luRecordUse(id: Int) {
    for (list in lambdaUseStack) if (id !in list) list += id
}

internal fun CoreOwnership.luResolveExpr(e: CoreExpr) {
    when (e) {
        is CoreMapLit -> e.entries.forEach { luResolveExpr(it.first); luResolveExpr(it.second) }
        is CoreNameExpr -> e.slotId?.let { id ->
            useIds[e] = id
            luRecordUse(id)
        }

        is CoreDispatchCall -> e.args.forEach(::luResolveExpr)

        is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreTriboolLit, is CoreCharLit, is CoreStringLit,
        is CoreZeroExpr, is CoreFnAddrExpr, is CoreTrapExpr -> Unit
        is CoreMutNewExpr -> luResolveExpr(e.value)

        is CoreTagExpr -> luResolveExpr(e.value)
        is CorePayloadExpr -> luResolveExpr(e.value)
        is CoreResultExpr -> e.args.forEach(::luResolveExpr)
        is CoreUnaryMinus -> luResolveExpr(e.inner)
        is CoreCastExpr -> {
            luResolveExpr(e.inner)
            e.dynBound?.let(::luResolveExpr)
        }
        is CoreBinaryExpr -> {
            luResolveExpr(e.left)
            luResolveExpr(e.right)
        }

        is CoreFieldExpr -> luResolveExpr(e.receiver)
        is CoreIndexExpr -> {
            luResolveExpr(e.receiver)
            luResolveExpr(e.index)
        }

        is CoreDerefExpr -> luResolveExpr(e.receiver)

        is CoreNewExpr -> e.fields.forEach { luResolveExpr(it.second) }
        is CoreArrayLit -> e.elements.forEach { luResolveExpr(it) }
        is CoreCallExpr -> {
            when (val c = e.callee) {
                is CoreNameExpr -> c.slotId?.let { id ->
                    useIds[c] = id
                    luRecordUse(id)
                }

                is CoreFieldExpr -> luResolveExpr(c.receiver)
                else -> luResolveExpr(c)
            }
            e.args.forEach(::luResolveExpr)
        }

        is CoreIfExpr -> {
            luResolveExpr(e.cond)
            luResolveBlock(e.thenBlock)
            e.elseBlock?.let { luResolveBlock(it) }
        }

        is CoreBlockExpr -> luResolveBlock(e.block)
        is CoreMatchExpr -> {
            // LowerMatch 之后不该有 match;防御性分支保持形态可解(模式名由
            // SlotResolve 分配身份,见其 resolveExpr 的 match 处理)。
            luResolveExpr(e.scrutinee)
            for (arm in e.arms) {
                arm.guard?.let { luResolveExpr(it) }
                luResolveExpr(arm.result)
            }
        }

        is CoreCatchExpr -> error("CoreOwnership LastUse: CoreCatchExpr 应已由 LowerCatch 下降")
        is CoreFailExpr -> error("CoreOwnership LastUse: CoreFailExpr 应已由 LowerCatch 下降")
        is CoreLambdaExpr -> {
            // 形参/捕获身份由 SlotResolve 解析(lambdaParamSlotIds/CoreCapture
            // .slotId——捕获解析到**外层**绑定,体内引用同 id)。使用点记录
            // 发生在 luResolveExpr 的名字分支(与旧实现的词法查找同效),
            // 不在此处全量预登记(预登记会把未引用的形参/捕获也算成使用)。
            val uses = mutableListOf<Int>()
            lambdaUseStack.addLast(uses)
            luResolveBlock(e.body)
            e.tailExpr?.let { luResolveExpr(it) }
            lambdaUseStack.removeLast()
            lambdaUses[e] = uses
        }
    }
}

// ----- 第二遍：后向活性 -----

internal fun CoreOwnership.luBackwardFun(coreFun: CoreFunction) {
    luRecording = true
    live.clear()
    loopExits.clear()
    loopDepth = 0
    anfAliases = anfAliasMap(coreFun.body)
    luStmts(coreFun.body.stmts)
    anfAliases = emptyMap()
}

/** ANF 前向别名表:值名 → 绑定名(s = __anf$1 ⇒ __anf$1 解析到 s;move 决策回写源名供 hover)。 */
internal fun CoreOwnership.anfAliasMap(block: CoreBlock): Map<String, String> {
    val out = mutableMapOf<String, String>()
    fun walkStmts(list: List<CoreStmt>) {
        for (stmt in list) when (stmt) {
            is CoreBindStmt -> if (stmt.value is CoreNameExpr && stmt.name != stmt.value.name) {
                stmt.value.let { out[it.name] = stmt.name }
            }

            is CoreMultiBranch -> {
                stmt.branches.forEach { walkStmts(it.block.stmts) }
                stmt.elseBlock?.let { walkStmts(it.stmts) }
            }

            is CoreScopeStmt -> walkStmts(stmt.block.stmts)
            is CoreWhileStmt -> walkStmts(stmt.body.stmts)
            else -> Unit
        }
    }

    walkStmts(block.stmts)
    return out
}

/** 沿 ANF 别名链前向解析到用户可见的绑定名(临时链可多级)。 */
internal fun CoreOwnership.sourceNameOf(name: String): String {
    var cur = name
    var guard = 0
    while (cur in anfAliases && guard++ < 16) cur = anfAliases.getValue(cur)
    return cur
}

internal fun CoreOwnership.luStmts(list: List<CoreStmt>) {
    for (stmt in list.asReversed()) luStmtB(stmt)
}

internal fun CoreOwnership.luMoveCheck(e: CoreExpr) {
    // 第一遍(活性推进)不落位——见 luBackwardFun 的两遍法注释。
    if (!luRecording) return
    val n = unwrapCoreName(e) ?: return
    if (!n.type.isObjType) return
    val id = useIds[n] ?: return
    if (id !in localIds) return
    if (id !in live) {
        n.move = true
        // move 决策记录:hover 与 -Xdump-ownership 的数据源。
        // ANF 临时沿别名链回写源名(用户可悬停的名字)。
        val src = sourceNameOf(n.name)
        decisions += OwnershipDecision("LastUse", "move", src, "末次使用,move 位", n.span.toString())
    }
}

internal fun CoreOwnership.luStmtB(stmt: CoreStmt) {
    when (stmt) {
        is CoreBindStmt -> {
            if (stmt.owned) luMoveCheck(stmt.value)
            luExprB(stmt.value)
            bindIds[stmt]?.let { live -= it }
        }

        is CoreAssignStmt -> luAssignB(stmt)
        is CoreExprStmt -> luExprB(stmt.expr)
        is CoreMultiBranch -> {
            val after = live.toSet()
            val acc = after.toMutableSet()
            stmt.elseBlock?.let {
                live.clear()
                live += after
                luStmts(it.stmts)
                acc += live
            }
            for (branch in stmt.branches.asReversed()) {
                live.clear()
                live += after
                luStmts(branch.block.stmts)
                acc += live
            }
            live.clear()
            live += acc
            for (branch in stmt.branches.asReversed()) luExprB(branch.cond)
        }

        is CoreWhileStmt -> {
            val after = live.toSet()
            loopExits.addLast(stmt.label to after)
            loopDepth++
            val savedRecording = luRecording
            luRecording = false
            // 循环头活性 head = after ∪ F(head)(F = 逆序走一遍 cond→step→body 的活性传递):
            // 出口边经条件回到 after,所以**每一轮**的入口状态都要并回 after。体内"先改写、
            // 后读取"的绑定会在体内被写杀死——只在首轮以 after 起步的话,从第二轮起它就不在
            // 循环头活性里,收敛后的记录遍历里体内 kill 之后的读取点看不到出口活性,循环后
            // 还要用的值被误判末次使用(按 move 清空槽:循环后 len/传参即 rt: null obj,
            // print 静默打出空;def fuzz 种子 1875 逮住)。
            var head = after
            do {
                val prev = head
                live.clear()
                live += head
                // 逆序：cond -> step -> body（源顺序 body -> step -> cond）。
                luExprB(stmt.cond)
                stmt.step?.let { luStmts(it.stmts) }
                luStmts(stmt.body.stmts)
                head = live.toSet() + after
            } while (head != prev)
            // 收敛后记录一遍:同一条遍历确定性复现(入口状态即收敛的循环头活性),此时每个
            // 使用点看到的活性都是收敛值——move 位只在这里落钉。取代"循环内一律不 move"
            // (活性的不动点早期迭代尚不全,只写不清的位不能在那时落钉;但收敛后循环内
            // 每迭代临时值的接管 retain/release 冗余对可以消,S4)。
            luRecording = savedRecording
            live.clear()
            live += head
            luExprB(stmt.cond)
            // 留给循环之前语句的状态 = 循环入口活性 = 循环头活性 ∪ 条件的读:零次迭代时
            // 循环后用到的是循环前的原值,条件的首次求值读的也是原值——循环前的使用点
            // 看不到它们就会把原值移走。
            val beforeLoop = live.toSet()
            stmt.step?.let { luStmts(it.stmts) }
            luStmts(stmt.body.stmts)
            live.clear()
            live += beforeLoop
            loopDepth--
            loopExits.removeLast()
        }

        is CoreForStmt -> {
            val after = live.toSet()
            loopExits.addLast(stmt.label to after)
            loopDepth++
            val savedRecording = luRecording
            luRecording = false
            // 同 CoreWhileStmt:循环头活性 = after ∪ F(head),每轮入口并回 after。
            var head = after
            do {
                val prev = head
                live.clear()
                live += head
                luStmts(stmt.body.stmts)
                head = live.toSet() + after
            } while (head != prev)
            luRecording = savedRecording
            live.clear()
            live += head
            luStmts(stmt.body.stmts)
            loopDepth--
            loopExits.removeLast()
            // 留给循环之前语句的状态:循环头活性(零次迭代路径)去掉循环变量(每轮迭代重新绑定)。
            live.clear()
            live += head
            forIds[stmt]?.let { live -= it }
            stmt.end?.let { luExprB(it) }
            if (stmt.end == null) luMoveCheck(stmt.start)
            luExprB(stmt.start)
        }

        is CoreExitStmt -> {
            if (stmt.effect == ExitEffect.Success) stmt.value?.let { luMoveCheck(it) }
            live.clear()
            stmt.value?.let { luExprB(it) }
        }

        is CoreBreakStmt -> {
            val target = if (stmt.label == null) loopExits.lastOrNull()
            else loopExits.lastOrNull { it.first == stmt.label }
            if (target != null) {
                live.clear()
                live += target.second
            }
        }

        // continue 不退出循环：其活性就是循环头活性，而当前点已在循环内（活动集为循环头估计）。
        is CoreContinueStmt -> Unit

        // 借用(Borrowed 格)只是 Uniq 投影的概念,本投影不维护 scopes(pinBorrowed 不适用)。
        is CoreScopeStmt -> luStmts(stmt.block.stmts)
    }
}

internal fun CoreOwnership.luAssignB(stmt: CoreAssignStmt) {
    when (val t = stmt.target) {
        is CoreNameLValue -> {
            luMoveCheck(stmt.value)
            // 先杀死目标绑定再加入 RHS 的读:自赋值(v = v)的右值读是对
            // 旧值的使用,必须先移除绑定 id 再加回,否则读被写吞掉,
            // 更早的读会被误判为末次使用(move)而清空槽位。
            lvIds[t]?.let { live -= it }
            luExprB(stmt.value)
        }

        is CoreFieldLValue -> {
            luMoveCheck(stmt.value)
            luExprB(stmt.value)
            luLvalueUseB(t.receiver)
        }

        is CoreIndexLValue -> {
            luExprB(stmt.value)
            luExprB(t.index)
            luLvalueUseB(t.receiver)
        }

        is CoreDerefLValue -> {
            luExprB(stmt.value)
            luExprB(t.expr)
        }
    }
}

internal fun CoreOwnership.luLvalueUseB(lv: CoreLValue) {
    when (lv) {
        is CoreNameLValue -> lvIds[lv]?.let { live += it }
        is CoreFieldLValue -> luLvalueUseB(lv.receiver)
        is CoreIndexLValue -> {
            luExprB(lv.index)
            luLvalueUseB(lv.receiver)
        }

        is CoreDerefLValue -> luExprB(lv.expr)
    }
}

internal fun CoreOwnership.luExprB(e: CoreExpr) {
    when (e) {
        is CoreMapLit -> e.entries.forEach { luExprB(it.first); luExprB(it.second) }
        is CoreNameExpr -> useIds[e]?.let { live += it }
        is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreTriboolLit, is CoreCharLit, is CoreStringLit,
        is CoreZeroExpr, is CoreFnAddrExpr, is CoreTrapExpr -> Unit

        is CoreTagExpr -> luExprB(e.value)
        is CorePayloadExpr -> luExprB(e.value)
        is CoreMutNewExpr -> luExprB(e.value)
        is CoreResultExpr -> e.args.forEach {
            luMoveCheck(it)
            luExprB(it)
        }

        is CoreUnaryMinus -> luExprB(e.inner)
        is CoreCastExpr -> {
            luExprB(e.inner)
            e.dynBound?.let(::luExprB)
        }
        is CoreBinaryExpr -> {
            luExprB(e.left)
            luExprB(e.right)
        }

        is CoreFieldExpr -> luExprB(e.receiver)
        is CoreIndexExpr -> {
            luExprB(e.receiver)
            luExprB(e.index)
        }

        is CoreDerefExpr -> {
            // 借用只是 Uniq 投影的概念,本投影不维护 scopes(markDerefBorrowed 不适用)。
            luExprB(e.receiver)
        }

        is CoreNewExpr -> e.fields.forEach {
            luMoveCheck(it.second)
            luExprB(it.second)
        }

        is CoreArrayLit -> e.elements.forEach {
            luMoveCheck(it)
            luExprB(it)
        }

        is CoreCallExpr -> luCallB(e)
        is CoreDispatchCall -> e.args.forEach { luExprB(it) }
        is CoreIfExpr -> {
            val after = live.toSet()
            luBlockB(e.thenBlock)
            val thenLive = live.toSet()
            live.clear()
            live += after
            if (e.elseBlock != null) luBlockB(e.elseBlock)
            live += thenLive
            luExprB(e.cond)
        }

        is CoreBlockExpr -> luBlockB(e.block)
        is CoreLambdaExpr -> {
            lambdaUses[e]?.let { live += it }
        }

        is CoreMatchExpr -> {
            val after = live.toSet()
            val acc = mutableSetOf<Int>()
            for (arm in e.arms) {
                live.clear()
                live += after
                arm.guard?.let { luExprB(it) }
                luExprB(arm.result)
                acc += live
            }
            live.clear()
            live += acc
            luExprB(e.scrutinee)
        }

        is CoreCatchExpr -> error("CoreOwnership LastUse: CoreCatchExpr 应已由 LowerCatch 下降")
        is CoreFailExpr -> error("CoreOwnership LastUse: CoreFailExpr 应已由 LowerCatch 下降")
    }
}

internal fun CoreOwnership.luBlockB(block: CoreBlock) = luStmts(block.stmts)

internal fun CoreOwnership.luCallB(e: CoreCallExpr) {
    (e.callee as? CoreNameExpr)?.let { n -> useIds[n]?.let { live += it } }
    val (name, args, fromSlot) = callTargetOf(e) ?: run {
        e.args.forEach { luExprB(it) }
        return
    }
    if (fromSlot) {
        // 间接调用(callee 是局部槽的函数值):实参逐个处理,不按全局函数
        // 投影——名字可能遮蔽同名全局函数(签名无关,见 CallTarget.fromSlot)。
        args.forEach {
            luMoveCheck(it)
            luExprB(it)
        }
        return
    }
    when (name) {
        // same 是纯读借用:不 move(实参不消费),走下方的借用路径。
        "print", "len", "codepoint", "array" -> {
            args.forEach {
                luMoveCheck(it)
                luExprB(it)
            }
            return
        }
    }
    if (name in variantNames) {
        args.forEach { luExprB(it) }
        return
    }
    val fn = funDecls[name]
    if (fn == null) {
        args.forEach { luExprB(it) }
        return
    }
    projectRuntimeArguments(fn, args, "CoreLastUse").asReversed().forEach { runtimeArg ->
        // 后向活性:实参逆序处理——后面的实参先把活性加进 live,前面的
        // 同名实参才不会被误判为末次使用而 move(dot(s, s) 的第一个 s)。
        if (runtimeArg.param.kind == BindKind.Val) luMoveCheck(runtimeArg.expr)
        luExprB(runtimeArg.expr)
    }
}
