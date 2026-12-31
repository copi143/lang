package lumos.core.passes

import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.StructDecl
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBlockExpr
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFieldExpr
import lumos.ast.core.CoreFieldLValue
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIndexLValue
import lumos.ast.core.CoreLambdaExpr
import lumos.ast.core.CoreLValue
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.shared.identitySet

/**
 * 无头函数版本候选分析（纯读）：identity struct 与 fun 闭包参数的无头布局版本。
 *
 * 栈化后的对象没有 16 字节 Obj 头；把它借给用户函数时，被调必须有无头版本
 * （`f$raw`：参数是裸 payload 指针，字段访问/闭包拆解走无头布局）。本分析按
 * 函数求「唯一无头参数」的使用安全集：
 * - identity struct 参数允许：字段读/写、`same`、纯丢弃、Val 转名、转发给另一个
 *   无头候选的对应参数；禁止返回/存储/捕获/var/其它调用。
 * - fun 参数允许：在当前帧同步间接调用（callee 位）与纯丢弃、Val 转名；禁止
 *   存储/转发/捕获/其它使用（与 StackifyLambda 的 CALL/DROPPED 画像一致）。
 *
 * 安全性是单调的：先假定所有候选都安全，再逐轮剔除有越界使用的函数，直到
 * 不动点。被剔除函数的调用点随之变为逃逸/不可栈化（EscapeAnalysis、Stackify、
 * StackifyLambda 与 Versionize 共用本分析，结论不会分叉）。v1 只支持函数恰有
 * 一个无头参数；多参数函数保守不进候选。
 */
internal class IdentityRawAnalysis(private val program: CoreProgram) {

    private data class Candidate(val idxs: List<Int>, val identity: Set<Int>)

    val identityNames: Set<String> = program.decls
        .filterIsInstance<StructDecl>()
        .filter { it.identity }
        .mapTo(mutableSetOf()) { it.name }

    private val functionByName: Map<String, CoreFunction> = program.functions.associateBy { it.name }

    private val candidateParams: Map<String, Candidate> = buildMap {
        for (fn in program.functions) {
            if (fn.isFfi || fn.memStack || fn.memRegion || '$' in fn.name) continue
            val idxs = fn.params.indices.filter { isHeaderlessType(fn.params[it].type) }
            if (idxs.isNotEmpty() && idxs.all { fn.params[it].kind == BindKind.Val }) {
                val identity = idxs.filterTo(mutableSetOf()) { isIdentityStruct(fn.params[it].type) }
                put(fn.name, Candidate(idxs, identity))
            }
        }
    }

    private val safe: Map<String, List<Int>> by lazy {
        val live = mutableSetOf<Pair<String, Int>>()
        candidateParams.forEach { (name, cand) -> cand.idxs.forEach { live += name to it } }
        var changed = true
        while (changed) {
            changed = false
            val remove = mutableListOf<Pair<String, Int>>()
            for ((name, idx) in live) {
                val fn = functionByName.getValue(name)
                val cand = candidateParams.getValue(name)
                val ok = if (idx in cand.identity) identityParamSafe(fn, idx, live)
                else funParamSafe(fn, idx, live)
                if (!ok) remove += name to idx
            }
            if (remove.isNotEmpty()) {
                live.removeAll(remove.toSet())
                changed = true
            }
        }
        candidateParams.mapValues { (name, cand) -> cand.idxs.filter { (name to it) in live } }
            .filterValues { it.isNotEmpty() }
    }

    fun isIdentityStruct(type: SemaType?): Boolean =
        (type as? SemaType.Struct)?.name in identityNames

    fun isHeaderlessType(type: SemaType?): Boolean =
        isIdentityStruct(type) || type is SemaType.Fun

    /** 无头候选（全部安全候选）:函数名 → 安全的无头参数下标列表。 */
    fun safeRawParams(): Map<String, List<Int>> = safe

    fun rawParamIndices(fnName: String): List<Int> = safe[fnName] ?: emptyList()

    fun isRawParam(fnName: String, idx: Int): Boolean = idx in rawParamIndices(fnName)

    fun isIdentityRawParam(fnName: String, idx: Int): Boolean =
        isRawParam(fnName, idx) && idx in candidateParams[fnName]?.identity.orEmpty()

    fun isFunRawParam(fnName: String, idx: Int): Boolean =
        isRawParam(fnName, idx) && idx !in candidateParams[fnName]?.identity.orEmpty()

    /** 函数内从给定 raw 参数（及其 Val 别名）可达的名字集；用于调用点判定。 */
    fun headerlessNames(fn: CoreFunction, paramIdxs: Collection<Int>): Set<String> {
        val names = paramIdxs.mapTo(mutableSetOf()) { fn.params[it].name }
        var grew = true
        while (grew) {
            grew = false
            object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    if (stmt is CoreBindStmt && stmt.kind == BindKind.Val) {
                        val v = stmt.value as? CoreNameExpr
                        if (v != null && v.name in names && stmt.name !in names) {
                            names += stmt.name
                            grew = true
                        }
                    }
                    super.walkStmt(stmt)
                }
            }.walkBlock(fn.body)
        }
        return names
    }

    // ----- 参数使用安全性 -----

    private fun bindCounts(fn: CoreFunction): Map<String, Int> {
        val counts = HashMap<String, Int>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt) counts[stmt.name] = (counts[stmt.name] ?: 0) + 1
                super.walkStmt(stmt)
            }
        }.walkBlock(fn.body)
        return counts
    }

    /** 参数名 + Val 别名闭包；参数被局部绑定遮蔽时返回 null（保守拒绝）。 */
    private fun aliasNames(fn: CoreFunction, paramName: String, counts: Map<String, Int>): Set<String>? {
        if ((counts[paramName] ?: 0) > 0) return null
        val names = mutableSetOf(paramName)
        var grew = true
        while (grew) {
            grew = false
            object : CoreWalk() {
                override fun walkStmt(stmt: CoreStmt) {
                    if (stmt is CoreBindStmt && stmt.kind == BindKind.Val &&
                        (counts[stmt.name] ?: 0) == 1
                    ) {
                        val v = stmt.value as? CoreNameExpr
                        if (v != null && v.name in names && stmt.name !in names) {
                            names += stmt.name
                            grew = true
                        }
                    }
                    super.walkStmt(stmt)
                }
            }.walkBlock(fn.body)
        }
        return names
    }

    private fun collectUses(fn: CoreFunction, names: Set<String>): MutableSet<CoreNameExpr> {
        val uses = identitySet<CoreNameExpr>()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr && expr.name in names) uses.add(expr)
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
        return uses
    }

    private fun identityRawAt(fnName: String, idx: Int, live: Set<Pair<String, Int>>): Boolean =
        (fnName to idx) in live && idx in candidateParams[fnName]?.identity.orEmpty()

    private fun identityParamSafe(fn: CoreFunction, paramIdx: Int, live: Set<Pair<String, Int>>): Boolean {
        val counts = bindCounts(fn)
        val names = aliasNames(fn, fn.params[paramIdx].name, counts) ?: return false
        val uses = collectUses(fn, names)
        val exempted = identitySet<CoreNameExpr>()
        var ok = true
        var lambdaDepth = 0

        fun exempt(e: CoreExpr) {
            if (lambdaDepth == 0 && e is CoreNameExpr && e in uses) exempted.add(e)
        }

        object : CoreWalk() {
            private fun walkFieldLValueRoot(lv: CoreLValue) {
                when (lv) {
                    is CoreNameLValue -> Unit // 字段写接收者（名字本身在 lvalue 里，非 CoreNameExpr）
                    is CoreFieldLValue -> walkFieldLValueRoot(lv.receiver)
                    is CoreIndexLValue -> {
                        walkFieldLValueRoot(lv.receiver)
                        walkExpr(lv.index)
                    }
                    is CoreDerefLValue -> walkExpr(lv.expr)
                }
            }

            override fun walkStmt(stmt: CoreStmt) {
                when (stmt) {
                    is CoreExprStmt -> {
                        // 纯丢弃：直接名字表达式语句不消费对象。
                        if (stmt.expr is CoreNameExpr && stmt.expr in uses) {
                            exempted.add(stmt.expr)
                            return
                        }
                    }

                    is CoreBindStmt -> {
                        if (stmt.kind == BindKind.Val && stmt.name in names) {
                            val v = stmt.value as? CoreNameExpr
                            if (v != null && v.name in names) exempt(v)
                            else ok = false // 同名别名形态异常/遮蔽
                        }
                    }

                    is CoreAssignStmt -> {
                        val v = stmt.value as? CoreNameExpr
                        if (v != null && v.name in names) ok = false // 赋值右侧转移
                    }

                    else -> Unit
                }
                super.walkStmt(stmt)
            }

            override fun walkLValue(lv: CoreLValue) {
                when (lv) {
                    is CoreFieldLValue -> walkFieldLValueRoot(lv.receiver)
                    is CoreNameLValue -> if (lv.name in names) ok = false // 直接写参数绑定
                    is CoreIndexLValue -> {
                        walkLValue(lv.receiver)
                        walkExpr(lv.index)
                    }
                    is CoreDerefLValue -> walkExpr(lv.expr)
                }
            }

            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) {
                    if (expr.captures.any { it.name in names }) ok = false
                    lambdaDepth++
                    try {
                        walkBlock(expr.body)
                        expr.tailExpr?.let(::walkExpr)
                    } finally {
                        lambdaDepth--
                    }
                    return
                }
                when (expr) {
                    is CoreBlockExpr -> {
                        val stmts = expr.block.stmts
                        for ((i, st) in stmts.withIndex()) {
                            val tail = i == stmts.lastIndex && st is CoreExprStmt && st.expr.type != SemaType.Unit
                            if (tail) walkExpr(st.expr) else walkStmt(st)
                        }
                        return
                    }

                    is CoreFieldExpr -> {
                        if (lambdaDepth == 0 && expr.receiver is CoreNameExpr &&
                            expr.receiver in uses
                        ) {
                            exempt(expr.receiver)
                        }
                        super.walkExpr(expr)
                        return
                    }

                    is CoreCallExpr -> {
                        val callee = expr.callee as? CoreNameExpr
                        if (lambdaDepth == 0 && callee?.name == "same" && callee.symbol is BuiltinSymbol) {
                            expr.args.forEach { exempt(it) }
                        } else if (lambdaDepth == 0) {
                            val calleeName = (callee?.symbol as? FunSymbol)?.name
                            if (calleeName != null) {
                                expr.args.forEachIndexed { i, arg ->
                                    if (arg is CoreNameExpr && arg in uses &&
                                        identityRawAt(calleeName, i, live)
                                    ) exempt(arg)
                                }
                            }
                        }
                        super.walkExpr(expr)
                        return
                    }

                    is CoreNameExpr -> if (expr in uses && expr !in exempted) {
                        ok = false
                    }

                    else -> Unit
                }
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
        return ok
    }

    private fun funRawAt(fnName: String, idx: Int, live: Set<Pair<String, Int>>): Boolean =
        (fnName to idx) in live && idx !in candidateParams[fnName]?.identity.orEmpty()

    private fun funParamSafe(fn: CoreFunction, paramIdx: Int, live: Set<Pair<String, Int>>): Boolean {
        val counts = bindCounts(fn)
        val names = aliasNames(fn, fn.params[paramIdx].name, counts) ?: return false
        val uses = collectUses(fn, names)
        val exempted = identitySet<CoreNameExpr>()
        var ok = true
        var lambdaDepth = 0

        fun exempt(e: CoreExpr) {
            if (lambdaDepth == 0 && e is CoreNameExpr && e in uses) exempted.add(e)
        }

        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                when (stmt) {
                    is CoreExprStmt -> {
                        if (stmt.expr is CoreNameExpr && stmt.expr in uses) {
                            exempted.add(stmt.expr)
                            return
                        }
                    }

                    is CoreBindStmt -> {
                        if (stmt.kind == BindKind.Val && stmt.name in names) {
                            val v = stmt.value as? CoreNameExpr
                            if (v != null && v.name in names) exempt(v)
                            else ok = false
                        }
                    }

                    is CoreAssignStmt -> {
                        val v = stmt.value as? CoreNameExpr
                        if (v != null && v.name in names) ok = false
                    }

                    else -> Unit
                }
                super.walkStmt(stmt)
            }

            override fun walkLValue(lv: CoreLValue) {
                when (lv) {
                    is CoreNameLValue -> if (lv.name in names) ok = false
                    is CoreFieldLValue -> walkLValue(lv.receiver)
                    is CoreIndexLValue -> {
                        walkLValue(lv.receiver)
                        walkExpr(lv.index)
                    }
                    is CoreDerefLValue -> walkExpr(lv.expr)
                }
            }

            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreLambdaExpr) {
                    if (expr.captures.any { it.name in names }) ok = false
                    lambdaDepth++
                    try {
                        walkBlock(expr.body)
                        expr.tailExpr?.let(::walkExpr)
                    } finally {
                        lambdaDepth--
                    }
                    return
                }
                when (expr) {
                    is CoreBlockExpr -> {
                        val stmts = expr.block.stmts
                        for ((i, st) in stmts.withIndex()) {
                            val tail = i == stmts.lastIndex && st is CoreExprStmt && st.expr.type != SemaType.Unit
                            if (tail) walkExpr(st.expr) else walkStmt(st)
                        }
                        return
                    }

                    is CoreCallExpr -> {
                        val callee = expr.callee as? CoreNameExpr
                        if (lambdaDepth == 0 && callee != null && callee in uses) {
                            // 同步间接调用 callee 位：fun 参数作为闭包句柄使用。
                            exempt(callee)
                            expr.args.forEach(::walkExpr)
                            return
                        }
                        if (lambdaDepth == 0) {
                            val calleeName = (callee?.symbol as? FunSymbol)?.name
                            if (calleeName != null) {
                                // 转发给有对应无头 fun 参数位的被调（同步链）。
                                expr.args.forEachIndexed { i, arg ->
                                    if (arg is CoreNameExpr && arg in uses &&
                                        funRawAt(calleeName, i, live)
                                    ) exempt(arg)
                                }
                            }
                        }
                        super.walkExpr(expr)
                        return
                    }

                    is CoreNameExpr -> if (expr in uses && expr !in exempted) {
                        ok = false
                    }

                    else -> Unit
                }
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
        return ok
    }
}
