package lang.sema

import lang.ast.*
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.collections.*

/*
 * 末次使用分析：找出可以 move（偷指针而非 retain）的 NameExpr 位点。
 *
 * 两遍实现：
 *  1. 前向解析：按 Check 相同的作用域规则给每个绑定定义一个 id，记录每个使用的解析结果
 *  2. 后向活性：move 位点 = 对象类型的 NameExpr，其绑定在此之后不再活跃
 *
 * 限制（保证正确性）：
 *  - 循环体内不产生 move（回边会让「最后一次」在下一轮迭代失效）
 *  - 源必须是本地绑定（BindStmt / catch errBind），不能是参数：
 *    参数是借用的，且 var/mut 对象参数的写回依赖 v_p 不被置空
 *  - match 臂绑定不建模（本版载荷只有 i32），最坏情况是把使用归到外层同名绑定，
 *    只会让活性偏大、move 偏少，不会出错
 */
class LastUse(private val program: Program) {
    private val moves = Collections.newSetFromMap(IdentityHashMap<NameExpr, Boolean>())
    private val funDecls = program.decls.filterIsInstance<FunDecl>().associateBy { it.name }
    private val variantNames =
        program.decls.filterIsInstance<EnumDecl>().flatMap { it.variants.map { v -> v.name } }.toSet()
    private val markNames = program.decls.filterIsInstance<MarkDecl>().map { it.name }.toSet()

    private val useIds = IdentityHashMap<NameExpr, Int>()
    private val lvIds = IdentityHashMap<NameLValue, Int>()
    private val bindIds = IdentityHashMap<BindStmt, Int>()
    private val forIds = IdentityHashMap<ForStmt, Int>()
    private val catchIds = IdentityHashMap<CatchExpr, Int>()
    private val localIds = mutableSetOf<Int>()
    private val lambdaUses = IdentityHashMap<LambdaExpr, List<Int>>()
    private val lambdaUseStack = ArrayDeque<MutableList<Int>>()

    private val scopes = ArrayDeque<MutableMap<String, Int>>()
    private var nextId = 0

    private val live = mutableSetOf<Int>()
    private val loopExits = ArrayDeque<Set<Int>>()
    private var loopDepth = 0

    fun analyze(): Set<NameExpr> {
        for (decl in program.decls.filterIsInstance<FunDecl>()) {
            resolveFun(decl)
            backwardFun(decl)
        }
        return moves
    }

    // ----- 第一遍：前向解析名字到 id -----

    private fun define(name: String): Int {
        val id = nextId++
        scopes.last()[name] = id
        return id
    }

    private fun resolveFun(decl: FunDecl) {
        scopes.clear()
        scopes.addLast(mutableMapOf())
        for (p in decl.params) define(p.name)
        resolveBlock(decl.body)
        scopes.removeLast()
    }

    private fun resolveBlock(block: Block) {
        scopes.addLast(mutableMapOf())
        for (stmt in block.stmts) resolveStmt(stmt)
        scopes.removeLast()
    }

    private fun resolveLValue(lv: LValue) {
        when (lv) {
            is NameLValue -> lookup(lv.name)?.let { lvIds[lv] = it }
            is FieldLValue -> resolveLValue(lv.receiver)
            is IndexLValue -> {
                resolveLValue(lv.receiver)
                resolveExpr(lv.index)
            }

            is DerefLValue -> resolveExpr(lv.expr)
        }
    }

    private fun resolveStmt(stmt: Stmt) {
        when (stmt) {
            is BindStmt -> {
                resolveExpr(stmt.value)
                bindIds[stmt] = define(stmt.name).also { localIds += it }
            }

            is AssignStmt -> {
                resolveLValue(stmt.target)
                resolveExpr(stmt.value)
            }

            is ExprStmt -> resolveExpr(stmt.expr)
            is IfStmt -> {
                resolveExpr(stmt.cond)
                resolveBlock(stmt.thenBlock)
                stmt.elseBlock?.let { resolveBlock(it) }
            }

            is WhileStmt -> {
                resolveExpr(stmt.cond)
                resolveBlock(stmt.body)
            }

            is ForStmt -> {
                resolveExpr(stmt.start)
                stmt.end?.let { resolveExpr(it) }
                scopes.addLast(mutableMapOf())
                forIds[stmt] = define(stmt.name)
                resolveBlock(stmt.body)
                scopes.removeLast()
            }

            is ReturnStmt -> stmt.value?.let { resolveExpr(it) }
            is LeaveStmt -> stmt.value?.let { resolveExpr(it) }
            is BreakStmt -> Unit
            is UnsupportedStmt -> Unit
        }
    }

    private fun recordUse(id: Int) {
        for (list in lambdaUseStack) if (id !in list) list += id
    }

    private fun resolveExpr(e: Expr) {
        when (e) {
            is NameExpr -> lookup(e.name)?.let { id ->
                useIds[e] = id
                recordUse(id)
            }
            is IntLit, is FloatLit, is BoolLit, is CharLit, is StringLit, is UnsupportedExpr -> Unit
            is GroupExpr -> resolveExpr(e.inner)
            is WrapExpr -> resolveExpr(e.inner)
            is ResultExpr -> e.args.forEach(::resolveExpr)
            is UnaryMinus -> resolveExpr(e.inner)
            is CastExpr -> resolveExpr(e.inner)
            is BinaryExpr -> {
                resolveExpr(e.left)
                resolveExpr(e.right)
            }

            is FieldExpr -> resolveExpr(e.receiver)
            is IndexExpr -> {
                resolveExpr(e.receiver)
                resolveExpr(e.index)
            }

            is NewExpr -> e.fields.forEach { resolveExpr(it.second) }
            is CallExpr -> {
                when (val c = e.callee) {
                    is NameExpr -> lookup(c.name)?.let { id ->
                        useIds[c] = id
                        recordUse(id)
                    }

                    is FieldExpr -> resolveExpr(c.receiver)
                    else -> resolveExpr(c)
                }
                e.args.forEach { resolveExpr(it) }
            }

            is IfExpr -> {
                resolveExpr(e.cond)
                resolveBlock(e.thenBlock)
                e.elseBlock?.let { resolveBlock(it) }
            }

            is BlockExpr -> resolveBlock(e.block)
            is MatchExpr -> {
                resolveExpr(e.scrutinee)
                for (arm in e.arms) {
                    scopes.addLast(mutableMapOf())
                    val pat = arm.pattern
                    if (pat is ResultPattern && pat.inner is NamePattern) define(pat.inner.name)
                    if (pat is NamePattern) {
                        define(pat.name)
                        (pat.inner as? NamePattern)?.let { define(it.name) }
                    }
                    resolveExpr(arm.result)
                    scopes.removeLast()
                }
            }

            is CatchExpr -> {
                resolveExpr(e.left)
                scopes.addLast(mutableMapOf())
                if (e.errBind != null) {
                    catchIds[e] = define(e.errBind).also { localIds += it }
                }
                resolveExpr(e.right)
                scopes.removeLast()
            }

            is FailExpr -> e.value?.let { resolveExpr(it) }
            is LambdaExpr -> {
                val uses = mutableListOf<Int>()
                lambdaUseStack.addLast(uses)
                scopes.addLast(mutableMapOf())
                for ((name, _) in e.params) define(name)
                resolveBlock(e.body)
                e.tailExpr?.let { resolveExpr(it) }
                scopes.removeLast()
                lambdaUseStack.removeLast()
                lambdaUses[e] = uses
            }
        }
    }

    private fun lookup(name: String): Int? {
        for (s in scopes.asReversed()) s[name]?.let { return it }
        return null
    }

    // ----- 第二遍：后向活性 -----

    private fun backwardFun(decl: FunDecl) {
        live.clear()
        loopExits.clear()
        loopDepth = 0
        stmts(decl.body.stmts)
    }

    private fun stmts(list: List<Stmt>) {
        for (stmt in list.asReversed()) stmtB(stmt)
    }

    private fun moveCheck(e: Expr) {
        if (loopDepth > 0) return
        val n = unwrapName(e) ?: return
        if (!isObjType(n.type)) return
        val id = useIds[n] ?: return
        if (id !in localIds) return
        if (id !in live) moves += n
    }

    private fun stmtB(stmt: Stmt) {
        when (stmt) {
            is BindStmt -> {
                moveCheck(stmt.value)
                exprB(stmt.value)
                bindIds[stmt]?.let { live -= it }
            }

            is AssignStmt -> assignB(stmt)
            is ExprStmt -> exprB(stmt.expr)
            is IfStmt -> {
                val after = live.toSet()
                stmts(stmt.thenBlock.stmts)
                val thenLive = live.toSet()
                live.clear()
                live += after
                if (stmt.elseBlock != null) stmts(stmt.elseBlock.stmts)
                live += thenLive
                exprB(stmt.cond)
            }

            is WhileStmt -> {
                val after = live.toSet()
                loopExits.addLast(after)
                loopDepth++
                do {
                    val prev = live.toSet()
                    stmts(stmt.body.stmts)
                    exprB(stmt.cond)
                } while (live.toSet() != prev)
                loopDepth--
                loopExits.removeLast()
            }

            is ForStmt -> {
                val after = live.toSet()
                loopExits.addLast(after)
                loopDepth++
                do {
                    val prev = live.toSet()
                    stmts(stmt.body.stmts)
                } while (live.toSet() != prev)
                loopDepth--
                loopExits.removeLast()
                forIds[stmt]?.let { live -= it }
                stmt.end?.let { exprB(it) }
                if (stmt.end == null) moveCheck(stmt.start)
                exprB(stmt.start)
            }

            is ReturnStmt -> {
                stmt.value?.let { moveCheck(it) }
                live.clear()
                stmt.value?.let { exprB(it) }
            }

            is LeaveStmt -> {
                stmt.value?.let { moveCheck(it) }
                live.clear()
                stmt.value?.let { exprB(it) }
            }

            is BreakStmt -> {
                live.clear()
                live += loopExits.last()
            }

            is UnsupportedStmt -> Unit
        }
    }

    private fun assignB(stmt: AssignStmt) {
        when (val t = stmt.target) {
            is NameLValue -> {
                moveCheck(stmt.value)
                exprB(stmt.value)
                lvIds[t]?.let { live -= it }
            }

            is FieldLValue -> {
                moveCheck(stmt.value)
                exprB(stmt.value)
                lvalueUseB(t.receiver)
            }

            is IndexLValue -> {
                exprB(stmt.value)
                exprB(t.index)
                lvalueUseB(t.receiver)
            }

            is DerefLValue -> {
                exprB(stmt.value)
                exprB(t.expr)
            }
        }
    }

    private fun lvalueUseB(lv: LValue) {
        when (lv) {
            is NameLValue -> lvIds[lv]?.let { live += it }
            is FieldLValue -> lvalueUseB(lv.receiver)
            is IndexLValue -> {
                exprB(lv.index)
                lvalueUseB(lv.receiver)
            }

            is DerefLValue -> exprB(lv.expr)
        }
    }

    private fun collectNameExprs(expr: Expr, allNameExprs: MutableList<NameExpr>) {
        when (expr) {
            is NameExpr -> allNameExprs.add(expr)
            is BinaryExpr -> { collectNameExprs(expr.left, allNameExprs); collectNameExprs(expr.right, allNameExprs) }
            is UnaryMinus -> collectNameExprs(expr.inner, allNameExprs)
            is CastExpr -> collectNameExprs(expr.inner, allNameExprs)
            is FieldExpr -> collectNameExprs(expr.receiver, allNameExprs)
            is IndexExpr -> { collectNameExprs(expr.receiver, allNameExprs); collectNameExprs(expr.index, allNameExprs) }
            is CallExpr -> { expr.args.forEach { collectNameExprs(it, allNameExprs) }; if (expr.callee is NameExpr) allNameExprs.add(expr.callee) else if (expr.callee is Expr) collectNameExprs(expr.callee, allNameExprs) }
            is NewExpr -> expr.fields.forEach { collectNameExprs(it.second, allNameExprs) }
            is MatchExpr -> { collectNameExprs(expr.scrutinee, allNameExprs); expr.arms.forEach { collectNameExprs(it.result, allNameExprs) } }
            is CatchExpr -> { collectNameExprs(expr.left, allNameExprs); collectNameExprs(expr.right, allNameExprs) }
            is IfExpr -> { collectNameExprs(expr.cond, allNameExprs); collectBlockNameExprs(expr.thenBlock, allNameExprs); expr.elseBlock?.let { collectBlockNameExprs(it, allNameExprs) } }
            is BlockExpr -> expr.block.stmts.forEach { collectStmtNameExprs(it, allNameExprs) }
            is LambdaExpr -> { expr.body.stmts.forEach { collectStmtNameExprs(it, allNameExprs) }; expr.tailExpr?.let { collectNameExprs(it, allNameExprs) } }
            is ResultExpr -> expr.args.forEach { collectNameExprs(it, allNameExprs) }
            is WrapExpr -> collectNameExprs(expr.inner, allNameExprs)
            is FailExpr -> expr.value?.let { collectNameExprs(it, allNameExprs) }
            is GroupExpr -> collectNameExprs(expr.inner, allNameExprs)
            else -> Unit
        }
    }

    private fun collectLValueNameExprs(lv: LValue, allNameExprs: MutableList<NameExpr>) {
        when (lv) {
            is NameLValue -> { }
            is FieldLValue -> collectLValueNameExprs(lv.receiver, allNameExprs)
            is IndexLValue -> { collectLValueNameExprs(lv.receiver, allNameExprs); collectNameExprs(lv.index, allNameExprs) }
            is DerefLValue -> collectNameExprs(lv.expr, allNameExprs)
        }
    }

    private fun collectStmtNameExprs(stmt: Stmt, allNameExprs: MutableList<NameExpr>) {
        when (stmt) {
            is ExprStmt -> collectNameExprs(stmt.expr, allNameExprs)
            is AssignStmt -> { collectNameExprs(stmt.value, allNameExprs); collectLValueNameExprs(stmt.target, allNameExprs) }
            is BindStmt -> collectNameExprs(stmt.value, allNameExprs)
            is IfStmt -> { collectNameExprs(stmt.cond, allNameExprs); collectBlockNameExprs(stmt.thenBlock, allNameExprs); stmt.elseBlock?.let { collectBlockNameExprs(it, allNameExprs) } }
            is WhileStmt -> { collectNameExprs(stmt.cond, allNameExprs); collectBlockNameExprs(stmt.body, allNameExprs) }
            is ForStmt -> { collectNameExprs(stmt.start, allNameExprs); stmt.end?.let { collectNameExprs(it, allNameExprs) }; collectBlockNameExprs(stmt.body, allNameExprs) }
            is ReturnStmt -> stmt.value?.let { collectNameExprs(it, allNameExprs) }
            is LeaveStmt -> stmt.value?.let { collectNameExprs(it, allNameExprs) }
            else -> Unit
        }
    }

    private fun collectBlockNameExprs(block: Block, allNameExprs: MutableList<NameExpr>) {
        block.stmts.forEach { collectStmtNameExprs(it, allNameExprs) }
    }

    private fun blockB(block: Block) = stmts(block.stmts)

    private fun exprB(e: Expr) {
        when (e) {
            is NameExpr -> useIds[e]?.let { live += it }
            is IntLit, is FloatLit, is BoolLit, is CharLit, is StringLit, is UnsupportedExpr -> Unit
            is GroupExpr -> exprB(e.inner)
            is WrapExpr -> exprB(e.inner)
            is ResultExpr -> e.args.forEach {
                moveCheck(it)
                exprB(it)
            }

            is UnaryMinus -> exprB(e.inner)
            is CastExpr -> exprB(e.inner)
            is BinaryExpr -> {
                exprB(e.left)
                exprB(e.right)
            }

            is FieldExpr -> exprB(e.receiver)
            is IndexExpr -> {
                exprB(e.receiver)
                exprB(e.index)
            }

            is NewExpr -> e.fields.forEach {
                moveCheck(it.second)
                exprB(it.second)
            }

            is CallExpr -> callB(e)
            is IfExpr -> {
                val after = live.toSet()
                blockB(e.thenBlock)
                val thenLive = live.toSet()
                live.clear()
                live += after
                if (e.elseBlock != null) blockB(e.elseBlock)
                live += thenLive
                exprB(e.cond)
            }

            is BlockExpr -> blockB(e.block)
            is LambdaExpr -> {
                // lambda 体在构造之后才执行；只把捕获值视为构造点读取，
                // 不把体内使用当作外层即时使用，也就不在体内产生 move。
                lambdaUses[e]?.let { live += it }
            }
            is MatchExpr -> {
                val after = live.toSet()
                val acc = mutableSetOf<Int>()
                for (arm in e.arms) {
                    live.clear()
                    live += after
                    exprB(arm.result)
                    acc += live
                }
                live.clear()
                live += acc
                exprB(e.scrutinee)
            }

            is CatchExpr -> {
                val after = live.toSet()
                exprB(e.right)
                catchIds[e]?.let { live -= it }
                live += after
                exprB(e.left)
            }

            is FailExpr -> {
                live.clear()
                e.value?.let { exprB(it) }
            }
        }
    }

    private fun callB(e: CallExpr) {
        val (name, args) = when (val c = e.callee) {
            is NameExpr -> {
                useIds[c]?.let { live += it }
                c.name to e.args
            }

            is FieldExpr -> c.field to (listOf(c.receiver) + e.args)
            else -> {
                e.args.forEach { exprB(it) }
                return
            }
        }
        when (name) {
            "print", "len", "codepoint", "array" -> {
                args.forEach {
                    moveCheck(it)
                    exprB(it)
                }
                return
            }
        }
        if (name in variantNames) {
            args.forEach { exprB(it) }
            return
        }
        val fn = funDecls[name]
        args.forEachIndexed { i, arg ->
            val p = fn?.params?.getOrNull(i)
            if (p != null && p.kind == BindKind.Val) moveCheck(arg)
            exprB(arg)
        }
    }
}
