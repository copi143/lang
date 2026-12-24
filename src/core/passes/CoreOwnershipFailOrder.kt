package lumos.core.passes

import lumos.ast.*
import lumos.ast.core.*
import lumos.core.pipeline.projectRuntimeArguments
import lumos.sema.isObjType
import lumos.core.passes.CoreOwnership.Acc
import java.util.IdentityHashMap

/**
 * CoreOwnership 的失败回滚偏序投影（FailOrder）。
 *
 * 对每个返回 Result 且接收可写对象参数的 CoreFunction，判定写点与失败点
 * 的偏序：hasWrite（写 var 对象参数）/ hasFail / violation（写之后仍可能
 * 失败的路径）。Acc 与共享工具在宿主 [CoreOwnership] 上。
 */
/** 逐函数失败回滚计划：返回 Result 且接收可写对象参数的函数集。 */
internal fun CoreOwnership.failPlans(): Map<CoreFunction, Boolean> {
    val plans = IdentityHashMap<CoreFunction, Boolean>()
    for (coreFun in program.functions) {
        if (!coreNeedsFailPlan(coreFun, program.flat)) continue
        varObjParams =
            coreFun.params.filter { (it.kind == BindKind.Var || it.kind == BindKind.Inout) && it.type.isObjType && !isFlatSema(it.type) }
                .map { it.name }.toSet()
        val acc = Acc()
        failBlock(coreFun.body, acc)
        plans[coreFun] = acc.violation
    }
    return plans
}
// ------------------------------------------------------ 失败偏序遍历（FailOrder 投影）

internal fun CoreOwnership.failPlansMerge(dst: Acc, src: Acc, sequential: Boolean) {
    if (sequential && dst.hasWrite && src.hasFail) dst.violation = true
    dst.hasWrite = dst.hasWrite || src.hasWrite
    dst.hasFail = dst.hasFail || src.hasFail
    dst.violation = dst.violation || src.violation
}

internal fun CoreOwnership.failBlock(block: CoreBlock, acc: Acc) {
    for (stmt in block.stmts) failStmt(stmt, acc)
}

internal fun CoreOwnership.failStmt(stmt: CoreStmt, acc: Acc) {
    when (stmt) {
        is CoreBindStmt -> {
            val e = Acc()
            failExpr(stmt.value, e)
            failPlansMerge(acc, e, sequential = true)
        }

        is CoreAssignStmt -> {
            val e = Acc()
            failExpr(stmt.value, e)
            if (stmt.target is CoreIndexLValue) failExpr(stmt.target.index, e)
            failPlansMerge(acc, e, sequential = true)
            if (writesVarObjParam(stmt.target)) acc.hasWrite = true
        }

        is CoreExprStmt -> {
            val e = Acc()
            failExpr(stmt.expr, e)
            failPlansMerge(acc, e, sequential = true)
        }

        is CoreMultiBranch -> {
            var anyFail = false
            for (branch in stmt.branches) {
                val c = Acc()
                failExpr(branch.cond, c)
                failPlansMerge(acc, c, sequential = true)
                val b = Acc()
                failBlock(branch.block, b)
                if (b.hasFail) anyFail = true
                failPlansMerge(acc, b, sequential = false)
            }
            val e = Acc()
            stmt.elseBlock?.let { failBlock(it, e) }
            if (e.hasFail) anyFail = true
            if (acc.hasWrite && anyFail) acc.violation = true
            failPlansMerge(acc, e, sequential = false)
        }

        is CoreWhileStmt -> {
            val c = Acc()
            failExpr(stmt.cond, c)
            failPlansMerge(acc, c, sequential = true)
            val b = Acc()
            failBlock(stmt.body, b)
            stmt.step?.let { failBlock(it, b) }
            if (b.hasWrite && (b.hasFail || c.hasFail)) b.violation = true
            failPlansMerge(acc, b, sequential = true)
        }

        is CoreForStmt -> {
            val s = Acc()
            failExpr(stmt.start, s)
            stmt.end?.let { failExpr(it, s) }
            failPlansMerge(acc, s, sequential = true)
            val b = Acc()
            failBlock(stmt.body, b)
            if (b.hasWrite && b.hasFail) b.violation = true
            failPlansMerge(acc, b, sequential = true)
        }

        is CoreExitStmt -> {
            val e = Acc()
            stmt.value?.let {
                failExpr(it, e)
                if (it.type is SemaType.Or && stmt.target is CoreFrame.Function) e.hasFail = true
            }
            if (stmt.effect == ExitEffect.Fail) e.hasFail = true
            failPlansMerge(acc, e, sequential = true)
        }

        is CoreBreakStmt -> Unit
        is CoreContinueStmt -> Unit
        // 借用(Borrowed 格)只是 Uniq 投影的概念,本投影不维护 scopes(pinBorrowed 不适用)。
        is CoreScopeStmt -> failBlock(stmt.block, acc)
    }
}

internal fun CoreOwnership.writesVarObjParam(target: CoreLValue): Boolean = when (target) {
    is CoreNameLValue -> target
    is CoreFieldLValue -> rootName(target)
    is CoreIndexLValue -> rootName(target)
    else -> null
}?.let { it.name in varObjParams } ?: false

internal fun CoreOwnership.failExpr(e: CoreExpr, acc: Acc) {
    when (e) {
        is CoreFailExpr -> error("CoreOwnership FailOrder: CoreFailExpr 应已由 LowerCatch 下降")

        is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreTriboolLit, is CoreCharLit, is CoreStringLit, is CoreNameExpr, is CoreZeroExpr, is CoreFnAddrExpr, is CoreTrapExpr -> Unit
        is CoreMapLit -> e.entries.forEach { failExpr(it.first, acc); failExpr(it.second, acc) }
        is CoreMutNewExpr -> failExpr(e.value, acc)

        is CoreDispatchCall -> e.args.forEach { failExpr(it, acc) }

        is CoreTagExpr -> failExpr(e.value, acc)
        is CorePayloadExpr -> failExpr(e.value, acc)

        is CoreResultExpr -> e.args.forEach { failExpr(it, acc) }
        is CoreUnaryMinus -> failExpr(e.inner, acc)
        is CoreCastExpr -> {
            failExpr(e.inner, acc)
            e.dynBound?.let { failExpr(it, acc) }
        }
        is CoreBinaryExpr -> {
            failExpr(e.left, acc)
            failExpr(e.right, acc)
        }

        is CoreFieldExpr -> failExpr(e.receiver, acc)
        is CoreIndexExpr -> {
            failExpr(e.receiver, acc)
            failExpr(e.index, acc)
        }

        is CoreDerefExpr -> {
            // 借用只是 Uniq 投影的概念,本投影不维护 scopes(markDerefBorrowed 不适用)。
            failExpr(e.receiver, acc)
        }

        is CoreNewExpr -> e.fields.forEach { failExpr(it.second, acc) }
        is CoreArrayLit -> e.elements.forEach { failExpr(it, acc) }
        is CoreCallExpr -> failCall(e, acc)
        is CoreIfExpr -> {
            failExpr(e.cond, acc)
            failBlock(e.thenBlock, acc)
            e.elseBlock?.let { failBlock(it, acc) }
        }

        is CoreBlockExpr -> failBlock(e.block, acc)
        is CoreLambdaExpr -> {
            e.body.stmts.forEach { failStmt(it, acc) }
            e.tailExpr?.let { failExpr(it, acc) }
        }

        is CoreMatchExpr -> {
            failExpr(e.scrutinee, acc)
            e.arms.forEach { failExpr(it.result, acc) }
        }

        is CoreCatchExpr -> error("CoreOwnership FailOrder: CoreCatchExpr 应已由 LowerCatch 下降")
    }
}

internal fun CoreOwnership.failCall(e: CoreCallExpr, acc: Acc) {
    val (name, args, fromSlot) = callTargetOf(e) ?: run {
        e.args.forEach { failExpr(it, acc) }
        return
    }
    args.forEach { failExpr(it, acc) }
    if (fromSlot) return // 间接调用:实参已处理,不按全局函数投影(名字可能遮蔽同名全局函数)
    val fn = funDecls[name] ?: return
    val runtimeArgs = projectRuntimeArguments(fn, args, "CoreFailOrder")
    // 把 var 对象参数传给其它函数的 var/mut 对象参数 = 对它的写
    fn.params.forEachIndexed { i, p ->
        if (i >= runtimeArgs.size || p.kind == BindKind.Val || !p.type.isObjType || isFlatSema(p.type)) {
            return@forEachIndexed
        }
        val a = unwrapCoreName(runtimeArgs[i].expr)
        if (a != null && a.name in varObjParams) acc.hasWrite = true
    }

    // FFI 逃逸窗口处理（FailOrder 也需处理）
    handleFfiEscapeMarkers(fn, args, e.span.toString())
}
