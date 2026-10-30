package lang.core

import lang.ast.*
import lang.sema.isObjAst
import lang.sema.isObjType
import lang.sema.resultParts
import lang.sema.unwrapTypeAst
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.collections.ArrayDeque
import kotlin.collections.HashMap
import kotlin.collections.Map
import kotlin.collections.MutableList
import kotlin.collections.MutableMap
import kotlin.collections.Set
import kotlin.collections.all
import kotlin.collections.any
import kotlin.collections.asReversed
import kotlin.collections.associateBy
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.contains
import kotlin.collections.dropLast
import kotlin.collections.emptySet
import kotlin.collections.filterIsInstance
import kotlin.collections.flatMap
import kotlin.collections.forEach
import kotlin.collections.forEachIndexed
import kotlin.collections.getOrNull
import kotlin.collections.iterator
import kotlin.collections.lastOrNull
import kotlin.collections.listOf
import kotlin.collections.map
import kotlin.collections.mutableListOf
import kotlin.collections.mutableMapOf
import kotlin.collections.mutableSetOf
import kotlin.collections.plus
import kotlin.collections.plusAssign
import kotlin.collections.set
import kotlin.collections.setOf
import kotlin.collections.toMutableMap
import kotlin.collections.toSet
import kotlin.collections.withIndex

/**
 * Core AST 上的唯一性数据流分析。
 *
 * 对每个 CoreFunction 分别分析普通变体和唯一变体，产生基于 Core 节点身份的
 * skip / uniqueCalls 集合。move 判定来自 CoreLastUse 写好的 CoreNameExpr.move。
 */
class CoreUniq(private val program: CoreProgram) {
    private enum class State { Uniq, Shared }

    class Result(
        val normal: Map<CoreFunction, CoreFnAnalysis>,
        val unique: Map<CoreFunction, CoreFnAnalysis>,
    )

    private val funDecls = program.functions.associateBy { it.decl.name }
    private val variantNames = program.decls.filterIsInstance<EnumDecl>()
        .flatMap { it.variants.map { v -> v.name } }.toSet()
    private val markNames = program.decls.filterIsInstance<MarkDecl>().map { it.name }.toSet()
    private val scopes = ArrayDeque<MutableMap<String, State>>()
    private val breaks = ArrayDeque<MutableList<Map<String, State>>>()

    private var skip = Collections.newSetFromMap(IdentityHashMap<CoreAssignStmt, Boolean>())
    private var uniqueCalls = Collections.newSetFromMap(IdentityHashMap<CoreCallExpr, Boolean>())

    fun analyze(): Result {
        val normal = IdentityHashMap<CoreFunction, CoreFnAnalysis>()
        val unique = IdentityHashMap<CoreFunction, CoreFnAnalysis>()
        for (coreFun in program.functions) {
            normal[coreFun] = analyzeVariant(coreFun, varParamsUnique = false)
            if (needsUniqueVariant(coreFun)) {
                unique[coreFun] = analyzeVariant(coreFun, varParamsUnique = true)
            }
        }
        return Result(normal, unique)
    }

    // flat struct 是纯值，无 rc，不属于对象世界
    private fun isTrackable(ast: TypeAst?): Boolean =
        isObjAst(ast, markNames) && (unwrapTypeAst(ast) as? NamedType)?.name !in program.flat

    // 非 failable 收 var 对象参数的函数直接克隆；
    // failable 只有在「写之后不会失败」（无回滚压力）时才克隆唯一版本
    private fun needsUniqueVariant(coreFun: CoreFunction): Boolean {
        val hasVarObj = coreFun.decl.params.any { it.kind == BindKind.Var && isTrackable(it.type) }
        if (!hasVarObj) return false
        if (resultParts(coreFun.decl.returnType) == null) return true
        return coreFun.failPlanViolation == false
    }

    // 普通变体里 failable 的 var 对象参数：violation → 入口 rt_clone（天然唯一）；
    // 否则入口 rt_retain（共享计数以保失败时原对象不动）
    private fun cloneAtEntry(coreFun: CoreFunction): Boolean =
        coreFun.failPlanViolation != false

    private fun analyzeVariant(coreFun: CoreFunction, varParamsUnique: Boolean): CoreFnAnalysis {
        skip = Collections.newSetFromMap(IdentityHashMap())
        uniqueCalls = Collections.newSetFromMap(IdentityHashMap())
        analyzeFun(coreFun, varParamsUnique)
        return CoreFnAnalysis(skip, uniqueCalls)
    }

    private fun analyzeFun(coreFun: CoreFunction, varParamsUnique: Boolean) {
        val failable = resultParts(coreFun.decl.returnType) != null
        scopes.clear()
        scopes.addLast(mutableMapOf())
        for (p in coreFun.decl.params) {
            if (!isTrackable(p.type)) continue
            val st = if (p.kind == BindKind.Var &&
                (varParamsUnique || (failable && cloneAtEntry(coreFun)))
            ) State.Uniq else State.Shared
            scopes.last()[p.name] = st
        }
        block(coreFun.body)
        scopes.clear()
    }

    // ----- 状态工具 -----

    private fun unwrapCoreName(e: CoreExpr): CoreNameExpr? = when (e) {
        is CoreNameExpr -> e
        else -> null
    }

    private fun moved(e: CoreExpr): CoreNameExpr? = unwrapCoreName(e)?.takeIf { it.move }

    private fun delete(name: String) {
        for (s in scopes.asReversed()) {
            if (s.remove(name) != null) return
        }
    }

    private fun stateOf(name: String): State? {
        for (s in scopes.asReversed()) s[name]?.let { return it }
        return null
    }

    private fun markShared(name: String) {
        for (s in scopes.asReversed()) {
            if (name in s) {
                s[name] = State.Shared
                return
            }
        }
    }

    private fun snapshot(): Map<String, State> {
        val m = HashMap<String, State>()
        for (s in scopes) m.putAll(s)
        return m
    }

    private fun restore(snap: Map<String, State>) {
        for (s in scopes) for (k in s.keys) snap[k]?.let { s[k] = it }
    }

    private fun join(a: Map<String, State>, b: Map<String, State>): Map<String, State> {
        val m = a.toMutableMap()
        for ((k, v) in b) if (v == State.Shared) m[k] = State.Shared
        return m
    }

    private fun raisedSince(entry: Map<String, State>): Boolean {
        val cur = snapshot()
        return entry.any { (k, v) -> v == State.Uniq && cur[k] == State.Shared }
    }

    // prov：表达式结果可能别名的局部绑定集合；null = 来源未知（视为 Shared）
    private fun stateFromProv(prov: Set<String>?): State = when {
        prov == null -> State.Shared
        prov.isEmpty() -> State.Uniq
        else -> {
            prov.forEach(::markShared)
            State.Shared
        }
    }

    // ----- 语句 -----

    private fun block(block: CoreBlock) {
        scopes.addLast(mutableMapOf())
        for (stmt in block.stmts) stmt(stmt)
        scopes.removeLast()
    }

    private fun stmt(stmt: CoreStmt) {
        when (stmt) {
            is CoreBindStmt -> {
                val prov = expr(stmt.value)
                if (isObjType(stmt.value.type)) {
                    val mv = moved(stmt.value)
                    if (mv != null) {
                        // move：新绑定继承源的状态，源死亡
                        scopes.last()[stmt.name] = stateOf(mv.name) ?: State.Uniq
                        delete(mv.name)
                    } else {
                        scopes.last()[stmt.name] = stateFromProv(prov)
                    }
                }
            }

            is CoreAssignStmt -> assign(stmt)
            is CoreExprStmt -> expr(stmt.expr)
            is CoreIfStmt -> {
                expr(stmt.cond)
                val base = snapshot()
                block(stmt.thenBlock)
                val thenState = snapshot()
                restore(base)
                if (stmt.elseBlock != null) block(stmt.elseBlock)
                val elseState = if (stmt.elseBlock != null) snapshot() else base
                restore(join(thenState, elseState))
            }

            is CoreMultiBranch -> {
                var base = snapshot()
                var joined: Map<String, State>? = null
                for (branch in stmt.branches) {
                    restore(base)
                    expr(branch.cond)
                    val afterCond = snapshot()
                    restore(afterCond)
                    block(branch.block)
                    val branchState = snapshot()
                    joined = if (joined == null) branchState else join(joined, branchState)
                    base = afterCond
                }
                restore(base)
                if (stmt.elseBlock != null) block(stmt.elseBlock)
                val elseState = if (stmt.elseBlock != null) snapshot() else base
                restore(joined?.let { join(it, elseState) } ?: elseState)
            }

            is CoreWhileStmt -> {
                expr(stmt.cond)
                loopBody(stmt.body)
            }

            is CoreForStmt -> {
                val prov = expr(stmt.start)
                stmt.end?.let { expr(it) }
                if (stmt.end == null && isObjType(stmt.start.type)) {
                    val mv = moved(stmt.start)
                    if (mv != null) delete(mv.name)
                    else prov?.forEach(::markShared)
                }
                loopBody(stmt.body)
            }

            is CoreReturnStmt -> stmt.value?.let {
                expr(it)
                moved(it)?.let { mv -> delete(mv.name) }
            }

            is CoreLeaveStmt -> {
                stmt.value?.let { expr(it) }
            }

            is CoreBreakStmt -> breaks.lastOrNull()?.add(snapshot())
            is CoreScopeStmt -> block(stmt.block)
        }
    }

    private fun loopBody(body: CoreBlock) {
        breaks.addLast(mutableListOf())
        val entry = snapshot()
        val skipBefore = skip.toSet()
        val callsBefore = uniqueCalls.toSet()
        block(body)
        if (raisedSince(entry)) {
            skip.retainAll(skipBefore)
            uniqueCalls.retainAll(callsBefore)
            restore(join(entry, snapshot()))
            block(body)
        }
        var exit = entry
        for (b in breaks.removeLast()) exit = join(exit, b)
        restore(exit)
    }

    private fun assign(stmt: CoreAssignStmt) {
        when (val t = stmt.target) {
            is CoreNameLValue -> {
                val prov = expr(stmt.value)
                if (isObjType(stmt.value.type)) {
                    val mv = moved(stmt.value)
                    if (mv != null) {
                        setState(t.name, stateOf(mv.name) ?: State.Uniq)
                        delete(mv.name)
                    } else {
                        setState(t.name, stateFromProv(prov))
                    }
                }
            }

            is CoreFieldLValue -> {
                writePoint(stmt, t)
                val prov = expr(stmt.value)
                if (isObjType(stmt.value.type)) {
                    val mv = moved(stmt.value)
                    if (mv != null) delete(mv.name)
                    else prov?.forEach(::markShared)
                }
            }

            is CoreIndexLValue -> {
                writePoint(stmt, t)
                expr(t.index)
                expr(stmt.value)
            }

            is CoreDerefLValue -> expr(stmt.value)
        }
    }

    private fun setState(name: String, st: State) {
        for (s in scopes.asReversed()) {
            if (name in s) {
                s[name] = st
                return
            }
        }
    }

    private fun writePoint(stmt: CoreAssignStmt, target: CoreLValue) {
        val root = when (target) {
            is CoreFieldLValue -> rootName(target)
            is CoreIndexLValue -> rootName(target)
            else -> return
        } ?: return
        val kind = when (val s = root.symbol) {
            is LocalSymbol -> s.kind
            is ParamSymbol -> s.kind
            else -> BindKind.Val
        }
        if (kind != BindKind.Var) return
        if (stateOf(root.name) == State.Uniq) skip.add(stmt)
    }

    private fun rootName(lv: CoreLValue): CoreNameLValue? = when (lv) {
        is CoreNameLValue -> lv
        is CoreFieldLValue -> rootName(lv.receiver)
        is CoreIndexLValue -> rootName(lv.receiver)
        else -> null
    }

    // ----- 表达式（返回 prov） -----

    private fun expr(e: CoreExpr): Set<String>? = when (e) {
        is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit -> emptySet()
        is CoreStringLit -> emptySet()
        is CoreZeroExpr -> emptySet()

        is CoreTagExpr -> {
            expr(e.value)
            emptySet()
        }

        is CorePayloadExpr -> {
            expr(e.value)
            if (isObjType(e.type)) null else emptySet()
        }

        is CoreNameExpr -> when {
            e.name in variantNames -> emptySet()
            isObjType(e.type) -> setOf(e.name)
            else -> emptySet()
        }

        is CoreResultExpr -> {
            for (arg in e.args) {
                val prov = expr(arg)
                val mv = moved(arg)
                if (mv != null) delete(mv.name) else prov?.forEach(::markShared)
            }
            emptySet()
        }

        is CoreUnaryMinus -> {
            expr(e.inner)
            emptySet()
        }

        is CoreCastExpr -> {
            expr(e.inner)
            emptySet()
        }

        is CoreBinaryExpr -> {
            expr(e.left)
            expr(e.right)
            emptySet()
        }

        is CoreFieldExpr -> {
            expr(e.receiver)
            null
        }

        is CoreIndexExpr -> {
            expr(e.receiver)
            expr(e.index)
            emptySet()
        }

        is CoreNewExpr -> {
            for ((_, v) in e.fields) {
                val prov = expr(v)
                if (isObjType(v.type)) {
                    val mv = moved(v)
                    if (mv != null) delete(mv.name)
                    else prov?.forEach(::markShared)
                }
            }
            emptySet()
        }

        is CoreCallExpr -> call(e)
        is CoreIfExpr -> ifExpr(e)
        is CoreBlockExpr -> blockProv(e.block)
        is CoreLambdaExpr -> {
            // 捕获快照让外层绑定与闭包共享；lambda 体稍后执行，不参与当前函数的到点状态。
            e.captures.forEach { markShared(it.name) }
            emptySet()
        }

        is CoreMatchExpr -> matchExpr(e)
        is CoreCatchExpr -> catchExpr(e)
        is CoreFailExpr -> {
            e.value?.let { expr(it) }
            emptySet()
        }
    }

    private fun ifExpr(e: CoreIfExpr): Set<String>? {
        expr(e.cond)
        val base = snapshot()
        val thenProv = blockProv(e.thenBlock)
        val thenState = snapshot()
        restore(base)
        val elseProv = if (e.elseBlock != null) blockProv(e.elseBlock) else emptySet()
        val elseState = if (e.elseBlock != null) snapshot() else base
        restore(join(thenState, elseState))
        return if (thenProv == null || elseProv == null) null else thenProv + elseProv
    }

    private fun blockProv(block: CoreBlock): Set<String>? {
        scopes.addLast(mutableMapOf())
        val last = block.stmts.lastOrNull()
        for (stmt in block.stmts.dropLast(1)) stmt(stmt)
        val prov = when (last) {
            null -> emptySet()
            is CoreExprStmt -> expr(last.expr)
            else -> {
                stmt(last)
                emptySet()
            }
        }
        scopes.removeLast()
        return prov
    }

    private fun matchExpr(e: CoreMatchExpr): Set<String>? {
        expr(e.scrutinee)
        val scrutObj = isObjType(e.scrutinee.type)
        var joined = snapshot()
        var prov: Set<String>? = emptySet()
        e.arms.forEachIndexed { i, arm ->
            if (i > 0) restore(joined)
            scopes.addLast(mutableMapOf())
            val pat = arm.pattern
            if (scrutObj && pat is NamePattern && pat.inner == null && pat.name !in variantNames) {
                scopes.last()[pat.name] = State.Shared
            }
            val p = expr(arm.result)
            scopes.removeLast()
            joined = join(joined, snapshot())
            prov = if (prov == null || p == null) null else prov + p
        }
        restore(joined)
        return prov
    }

    private fun catchExpr(e: CoreCatchExpr): Set<String>? {
        expr(e.left)
        val base = snapshot()
        scopes.addLast(mutableMapOf())
        val errBind = e.errBind
        if (errBind != null) scopes.last()[errBind] = State.Shared
        expr(e.right)
        scopes.removeLast()
        restore(join(base, snapshot()))
        return if (isObjType(e.type)) null else emptySet()
    }

    private fun call(e: CoreCallExpr): Set<String>? {
        val (name, args) = when (val c = e.callee) {
            is CoreNameExpr -> c.name to e.args
            is CoreFieldExpr -> c.field to (listOf(c.receiver) + e.args)
            else -> {
                e.args.forEach { expr(it) }
                return null
            }
        }
        when (name) {
            "print", "len", "codepoint", "array" -> {
                args.forEach { expr(it) }
                return emptySet()
            }
        }
        if (name in variantNames) {
            args.forEach { expr(it) }
            return emptySet()
        }
        val fn = funDecls[name] ?: run {
            args.forEach { expr(it) }
            return null
        }
        val provs = args.map { expr(it) }
        // Result 可持有对象实参；即使返回值本身不是 Obj*，也会产生共享。
        val retObj = isObjAst(fn.decl.returnType, markNames) || resultParts(fn.decl.returnType) != null
        val hasVarMutObjParam = fn.decl.params.any { it.kind != BindKind.Val && isObjAst(it.type, markNames) }
        // 所有 var 对象实参都可证唯一 → 可调用被调方的唯一变体
        if (needsUniqueVariant(fn) && fn.decl.params.withIndex().all { (i, p) ->
                p.kind != BindKind.Var || !isObjAst(p.type, markNames) ||
                        unwrapCoreName(
                            args.getOrNull(i) ?: return@all false
                        )?.let { stateOf(it.name) == State.Uniq } == true
            }
        ) {
            uniqueCalls.add(e)
        }
        val result = mutableSetOf<String>()
        var unknown = false
        fn.decl.params.forEachIndexed { i, p ->
            if (i >= args.size || !isObjAst(p.type, markNames)) return@forEachIndexed
            when (p.kind) {
                BindKind.Val -> {
                    val mv = moved(args[i])
                    if (mv != null) {
                        // move 实参：所有权随调用转移，源死亡，不构成别名
                        delete(mv.name)
                        return@forEachIndexed
                    }
                    if (retObj || hasVarMutObjParam) provs[i]?.forEach(::markShared)
                    if (retObj) {
                        val pr = provs[i]
                        if (pr == null) unknown = true else result += pr
                    }
                }

                else -> {
                    if (retObj) {
                        val a = unwrapCoreName(args[i])
                        if (a != null) {
                            result += a.name
                            markShared(a.name)
                        }
                    }
                }
            }
        }
        return when {
            !retObj -> emptySet()
            unknown -> null
            else -> result
        }
    }
}
