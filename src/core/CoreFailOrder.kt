package lang.core

import lang.ast.BindKind
import lang.ast.MarkDecl
import lang.ast.NamedType
import lang.ast.SemaType
import lang.ast.TypeAst
import lang.sema.isObjAst
import lang.sema.resultParts
import lang.sema.unwrapTypeAst
import java.util.IdentityHashMap

/**
 * Core AST 上的失败回滚分析。
 *
 * 对每个返回 T or E 且带 var 对象参数的 CoreFunction，判定写点与失败点的偏序：
 *   hasWrite  = 是否写 var 对象参数（含把参数传给其它函数的 var/mut 对象参数）
 *   violation = 是否存在「写之后仍可能失败」的路径
 */
class CoreFailOrder(private val program: CoreProgram) {
    private class Acc {
        var hasWrite = false
        var hasFail = false
        var violation = false
    }

    private val funDecls = program.functions.associateBy { it.decl.name }
    private val markNames = program.decls.filterIsInstance<MarkDecl>().map { it.name }.toSet()

    private fun isFlat(ast: TypeAst?): Boolean =
        (unwrapTypeAst(ast) as? NamedType)?.name in program.flat

    private var varObjParams = setOf<String>()

    /** 返回每个 failable 且带 var 对象参数的函数的 violation。 */
    fun analyze(): Map<CoreFunction, Boolean> {
        val plans = IdentityHashMap<CoreFunction, Boolean>()
        for (coreFun in program.functions) {
            if (resultParts(coreFun.decl.returnType) == null) continue
            varObjParams = coreFun.decl.params
                .filter { it.kind == BindKind.Var && isObjAst(it.type, markNames) && !isFlat(it.type) }
                .map { it.name }.toSet()
            if (varObjParams.isEmpty()) continue
            val acc = Acc()
            block(coreFun.body, acc)
            plans[coreFun] = acc.violation
        }
        return plans
    }

    private fun merge(dst: Acc, src: Acc, sequential: Boolean) {
        if (sequential && dst.hasWrite && src.hasFail) dst.violation = true
        dst.hasWrite = dst.hasWrite || src.hasWrite
        dst.hasFail = dst.hasFail || src.hasFail
        dst.violation = dst.violation || src.violation
    }

    private fun block(block: CoreBlock, acc: Acc) {
        for (stmt in block.stmts) stmt(stmt, acc)
    }

    private fun stmt(stmt: CoreStmt, acc: Acc) {
        when (stmt) {
            is CoreBindStmt -> {
                val e = Acc()
                expr(stmt.value, e)
                merge(acc, e, sequential = true)
            }

            is CoreAssignStmt -> {
                val e = Acc()
                expr(stmt.value, e)
                if (stmt.target is CoreIndexLValue) expr(stmt.target.index, e)
                merge(acc, e, sequential = true)
                if (writesVarObjParam(stmt.target)) acc.hasWrite = true
            }

            is CoreExprStmt -> {
                val e = Acc()
                expr(stmt.expr, e)
                merge(acc, e, sequential = true)
            }

            is CoreIfStmt -> {
                val c = Acc()
                expr(stmt.cond, c)
                merge(acc, c, sequential = true)
                val t = Acc()
                block(stmt.thenBlock, t)
                val el = Acc()
                stmt.elseBlock?.let { block(it, el) }
                if (acc.hasWrite && (t.hasFail || el.hasFail)) acc.violation = true
                merge(acc, t, sequential = false)
                merge(acc, el, sequential = false)
            }

            is CoreMultiBranch -> {
                var anyFail = false
                for (branch in stmt.branches) {
                    val c = Acc()
                    expr(branch.cond, c)
                    merge(acc, c, sequential = true)
                    val b = Acc()
                    block(branch.block, b)
                    if (b.hasFail) anyFail = true
                    merge(acc, b, sequential = false)
                }
                val e = Acc()
                stmt.elseBlock?.let { block(it, e) }
                if (e.hasFail) anyFail = true
                if (acc.hasWrite && anyFail) acc.violation = true
                merge(acc, e, sequential = false)
            }

            is CoreWhileStmt -> {
                val c = Acc()
                expr(stmt.cond, c)
                merge(acc, c, sequential = true)
                val b = Acc()
                block(stmt.body, b)
                if (b.hasWrite && (b.hasFail || c.hasFail)) b.violation = true
                merge(acc, b, sequential = true)
            }

            is CoreForStmt -> {
                val s = Acc()
                expr(stmt.start, s)
                stmt.end?.let { expr(it, s) }
                merge(acc, s, sequential = true)
                val b = Acc()
                block(stmt.body, b)
                if (b.hasWrite && b.hasFail) b.violation = true
                merge(acc, b, sequential = true)
            }

            is CoreReturnStmt -> {
                val e = Acc()
                stmt.value?.let {
                    expr(it, e)
                    if (it.type is SemaType.Or) e.hasFail = true
                }
                merge(acc, e, sequential = true)
            }

            is CoreBreakStmt -> Unit
            is CoreLeaveStmt -> { stmt.value?.let { expr(it, acc) } }
            is CoreScopeStmt -> block(stmt.block, acc)
        }
    }

    private fun writesVarObjParam(target: CoreLValue): Boolean {
        val root = when (target) {
            is CoreNameLValue -> target
            is CoreFieldLValue -> rootName(target)
            is CoreIndexLValue -> rootName(target)
            else -> null
        } ?: return false
        return root.name in varObjParams
    }

    private fun rootName(lv: CoreLValue): CoreNameLValue? = when (lv) {
        is CoreNameLValue -> lv
        is CoreFieldLValue -> rootName(lv.receiver)
        is CoreIndexLValue -> rootName(lv.receiver)
        else -> null
    }

    private fun unwrapCoreName(e: CoreExpr): CoreNameExpr? = when (e) {
        is CoreNameExpr -> e
        else -> null
    }

    private fun expr(e: CoreExpr, acc: Acc) {
        when (e) {
            is CoreFailExpr -> {
                e.value?.let { expr(it, acc) }
                acc.hasFail = true
            }

            is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit,
            is CoreStringLit, is CoreNameExpr, is CoreZeroExpr -> Unit

            is CoreTagExpr -> expr(e.value, acc)
            is CorePayloadExpr -> expr(e.value, acc)

            is CoreResultExpr -> e.args.forEach { expr(it, acc) }
            is CoreUnaryMinus -> expr(e.inner, acc)
            is CoreCastExpr -> expr(e.inner, acc)
            is CoreBinaryExpr -> {
                expr(e.left, acc)
                expr(e.right, acc)
            }

            is CoreFieldExpr -> expr(e.receiver, acc)
            is CoreIndexExpr -> {
                expr(e.receiver, acc)
                expr(e.index, acc)
            }

            is CoreNewExpr -> e.fields.forEach { expr(it.second, acc) }
            is CoreCallExpr -> call(e, acc)
            is CoreIfExpr -> {
                expr(e.cond, acc)
                block(e.thenBlock, acc)
                e.elseBlock?.let { block(it, acc) }
            }

            is CoreBlockExpr -> block(e.block, acc)
            is CoreLambdaExpr -> {
                e.body.stmts.forEach { stmt(it, acc) }
                e.tailExpr?.let { expr(it, acc) }
            }

            is CoreMatchExpr -> {
                expr(e.scrutinee, acc)
                e.arms.forEach { expr(it.result, acc) }
            }

            is CoreCatchExpr -> {
                expr(e.left, acc)
                expr(e.right, acc)
            }
        }
    }

    private fun call(e: CoreCallExpr, acc: Acc) {
        val (name, args) = when (val c = e.callee) {
            is CoreNameExpr -> c.name to e.args
            is CoreFieldExpr -> c.field to (listOf(c.receiver) + e.args)
            else -> {
                e.args.forEach { expr(it, acc) }
                return
            }
        }
        args.forEach { expr(it, acc) }
        val fn = funDecls[name] ?: return
        // 把 var 对象参数传给其它函数的 var/mut 对象参数 = 对它的写
        fn.decl.params.forEachIndexed { i, p ->
            if (i >= args.size || p.kind == BindKind.Val || !isObjAst(
                    p.type,
                    markNames
                ) || isFlat(p.type)
            ) return@forEachIndexed
            val a = unwrapCoreName(args[i])
            if (a != null && a.name in varObjParams) acc.hasWrite = true
        }
    }
}
