package lang.sema

import lang.ast.*
import java.util.*

/*
 * 失败回滚分析：对每个返回 T or E 的 fun，判定 var 对象参数的写点与失败点的偏序。
 *
 *   hasWrite  = 是否写 var 对象参数（含把参数传给其它函数的 var/mut 对象参数）
 *   violation = 是否存在「写之后仍可能失败」的路径
 *
 * 失败点：FailExpr、return 一个 T or E 值。
 * 同一语句内 RHS 的 fail 不算违规（emitter 先求值后写入，失败时写入未发生）。
 *
 * 决策：violation → 入口 rt_clone（失败丢副本）；否则入口 rt_retain + 按需分裂。
 */
class FailOrder(private val program: Program, private val flat: Set<String> = emptySet()) {
    class Plan(val hasWrite: Boolean, val violation: Boolean)

    private class Acc {
        var hasWrite = false
        var hasFail = false
        var violation = false
    }

    private val funDecls = program.decls.filterIsInstance<FunDecl>().associateBy { it.name }
    private val markNames = program.decls.filterIsInstance<MarkDecl>().map { it.name }.toSet()

    private fun isFlat(ast: TypeAst?): Boolean =
        (unwrapTypeAst(ast) as? NamedType)?.name in flat

    private var varObjParams = setOf<String>()

    fun analyze(): Map<FunDecl, Plan> {
        val plans = IdentityHashMap<FunDecl, Plan>()
        for (decl in program.decls.filterIsInstance<FunDecl>()) {
            if (resultParts(decl.returnType) == null) continue
            varObjParams = decl.params
                .filter { it.kind == BindKind.Var && isObjAst(it.type, markNames) && !isFlat(it.type) }
                .map { it.name }.toSet()
            if (varObjParams.isEmpty()) continue
            val acc = Acc()
            block(decl.body, acc)
            plans[decl] = Plan(acc.hasWrite, acc.violation)
        }
        return plans
    }

    private fun merge(dst: Acc, src: Acc, sequential: Boolean) {
        if (sequential && dst.hasWrite && src.hasFail) dst.violation = true
        dst.hasWrite = dst.hasWrite || src.hasWrite
        dst.hasFail = dst.hasFail || src.hasFail
        dst.violation = dst.violation || src.violation
    }

    private fun block(block: Block, acc: Acc) {
        for (stmt in block.stmts) stmt(stmt, acc)
    }

    private fun stmt(stmt: Stmt, acc: Acc) {
        when (stmt) {
            is BindStmt -> {
                val e = Acc()
                expr(stmt.value, e)
                merge(acc, e, sequential = true)
            }

            is AssignStmt -> {
                val e = Acc()
                expr(stmt.value, e)
                if (stmt.target is IndexLValue) expr(stmt.target.index, e)
                merge(acc, e, sequential = true)
                if (writesVarObjParam(stmt.target)) acc.hasWrite = true
            }

            is ExprStmt -> {
                val e = Acc()
                expr(stmt.expr, e)
                merge(acc, e, sequential = true)
            }

            is IfStmt -> {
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

            is WhileStmt -> {
                val c = Acc()
                expr(stmt.cond, c)
                merge(acc, c, sequential = true)
                val b = Acc()
                block(stmt.body, b)
                if (b.hasWrite && (b.hasFail || c.hasFail)) b.violation = true
                merge(acc, b, sequential = true)
            }

            is ForStmt -> {
                val s = Acc()
                expr(stmt.start, s)
                stmt.end?.let { expr(it, s) }
                merge(acc, s, sequential = true)
                val b = Acc()
                block(stmt.body, b)
                if (b.hasWrite && b.hasFail) b.violation = true
                merge(acc, b, sequential = true)
            }

            is ReturnStmt -> {
                val e = Acc()
                stmt.value?.let {
                    expr(it, e)
                    if (it.type is SemaType.Or) e.hasFail = true
                }
                merge(acc, e, sequential = true)
            }

            is BreakStmt -> Unit
            is LeaveStmt -> { stmt.value?.let { expr(it, acc) } }
            is UnsupportedStmt -> Unit
        }
    }

    private fun writesVarObjParam(target: LValue): Boolean {
        val root = when (target) {
            is NameLValue -> target
            is FieldLValue -> rootName(target)
            is IndexLValue -> rootName(target)
            else -> null
        } ?: return false
        return root.name in varObjParams
    }

    private fun rootName(lv: LValue): NameLValue? = when (lv) {
        is NameLValue -> lv
        is FieldLValue -> rootName(lv.receiver)
        is IndexLValue -> rootName(lv.receiver)
        else -> null
    }

    private fun expr(e: Expr, acc: Acc) {
        when (e) {
            is FailExpr -> {
                e.value?.let { expr(it, acc) }
                acc.hasFail = true
            }

            is IntLit, is FloatLit, is BoolLit, is CharLit, is StringLit, is NameExpr, is UnsupportedExpr -> Unit
            is GroupExpr -> expr(e.inner, acc)
            is WrapExpr -> expr(e.inner, acc)
            is ResultExpr -> e.args.forEach { expr(it, acc) }
            is UnaryMinus -> expr(e.inner, acc)
            is CastExpr -> expr(e.inner, acc)
            is BinaryExpr -> {
                expr(e.left, acc)
                expr(e.right, acc)
            }

            is FieldExpr -> expr(e.receiver, acc)
            is IndexExpr -> {
                expr(e.receiver, acc)
                expr(e.index, acc)
            }

            is NewExpr -> e.fields.forEach { expr(it.second, acc) }
            is CallExpr -> call(e, acc)
            is IfExpr -> {
                expr(e.cond, acc)
                block(e.thenBlock, acc)
                e.elseBlock?.let { block(it, acc) }
            }

            is BlockExpr -> block(e.block, acc)
            is LambdaExpr -> { e.body.stmts.forEach { stmt(it, acc) }; e.tailExpr?.let { expr(it, acc) } }
            is MatchExpr -> {
                expr(e.scrutinee, acc)
                e.arms.forEach { expr(it.result, acc) }
            }

            is CatchExpr -> {
                expr(e.left, acc)
                expr(e.right, acc)
            }
        }
    }

    private fun call(e: CallExpr, acc: Acc) {
        val (name, args) = when (val c = e.callee) {
            is NameExpr -> c.name to e.args
            is FieldExpr -> c.field to (listOf(c.receiver) + e.args)
            else -> {
                e.args.forEach { expr(it, acc) }
                return
            }
        }
        args.forEach { expr(it, acc) }
        val fn = funDecls[name] ?: return
        // 把 var 对象参数传给其它函数的 var/mut 对象参数 = 对它的写
        fn.params.forEachIndexed { i, p ->
            if (i >= args.size || p.kind == BindKind.Val || !isObjAst(
                    p.type,
                    markNames
                ) || isFlat(p.type)
            ) return@forEachIndexed
            val a = unwrapName(args[i])
            if (a != null && a.name in varObjParams) acc.hasWrite = true
        }
    }
}
