package lang.sema

import lang.ast.*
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
import kotlin.collections.emptyMap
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

/*
 * 唯一性数据流分析：对每个函数体内的对象绑定跟踪 Uniq/Shared，
 * 字段/下标写入点若根绑定可证唯一（rc 必为 1），记入 skipCow，
 * CEmitter 在这些点省略 rt_cow。
 *
 * 保守规则（只降精度，不降正确性）：
 *  - val/var b = a：两者都 Shared，本绑定死亡也不恢复（move 分析是下一步）
 *  - 对象被存入结构体字段、传给返回对象或带 var/mut 对象参数的调用 → Shared
 *  - for-in 迭代表达式在循环期间 Shared（运行时会额外持有一份临时引用）
 *  - 循环体按单调格做两遍扫描：第一遍的 skip 判定在状态升高后撤销重判
 */
class Uniq(
    private val program: Program,
    private val moves: Set<NameExpr> = emptySet(),
    private val failPlans: Map<FunDecl, FailOrder.Plan> = emptyMap(),
    private val flat: Set<String> = emptySet(),
) {
    private enum class State { Uniq, Shared }

    class FnAnalysis(
        val skip: Set<AssignStmt>,
        val uniqueCalls: Set<CallExpr>,
    )

    class Result(
        val normal: Map<FunDecl, FnAnalysis>,
        val unique: Map<FunDecl, FnAnalysis>,
    )

    private val funDecls = program.decls.filterIsInstance<FunDecl>().associateBy { it.name }
    private val variantNames = program.decls.filterIsInstance<EnumDecl>()
        .flatMap { it.variants.map { v -> v.name } }.toSet()
    private val markNames = program.decls.filterIsInstance<MarkDecl>().map { it.name }.toSet()
    private val scopes = ArrayDeque<MutableMap<String, State>>()
    private val breaks = ArrayDeque<MutableList<Map<String, State>>>()

    private var skip = Collections.newSetFromMap(IdentityHashMap<AssignStmt, Boolean>())
    private var uniqueCalls = Collections.newSetFromMap(IdentityHashMap<CallExpr, Boolean>())

    fun analyze(): Result {
        val normal = IdentityHashMap<FunDecl, FnAnalysis>()
        val unique = IdentityHashMap<FunDecl, FnAnalysis>()
        for (decl in funDecls.values) {
            normal[decl] = analyzeVariant(decl, varParamsUnique = false)
            if (needsUniqueVariant(decl)) {
                unique[decl] = analyzeVariant(decl, varParamsUnique = true)
            }
        }
        return Result(normal, unique)
    }

    // flat struct 是纯值，无 rc，不属于对象世界
    private fun isTrackable(ast: TypeAst?): Boolean =
        isObjAst(ast, markNames) && (unwrapTypeAst(ast) as? NamedType)?.name !in flat

    // 非 failable 收 var 对象参数的函数直接克隆；
    // failable 只有在「写之后不会失败」（无回滚压力）时才克隆唯一版本
    private fun needsUniqueVariant(decl: FunDecl): Boolean {
        val hasVarObj = decl.params.any { it.kind == BindKind.Var && isTrackable(it.type) }
        if (!hasVarObj) return false
        if (resultParts(decl.returnType) == null) return true
        return failPlans[decl]?.violation == false
    }

    // 普通变体里 failable 的 var 对象参数：violation → 入口 rt_clone（天然唯一）；
    // 否则入口 rt_retain（共享计数以保失败时原对象不动）
    private fun cloneAtEntry(decl: FunDecl): Boolean =
        failPlans[decl]?.violation != false

    private fun analyzeVariant(decl: FunDecl, varParamsUnique: Boolean): FnAnalysis {
        skip = Collections.newSetFromMap(IdentityHashMap())
        uniqueCalls = Collections.newSetFromMap(IdentityHashMap())
        analyzeFun(decl, varParamsUnique)
        return FnAnalysis(skip, uniqueCalls)
    }

    private fun analyzeFun(decl: FunDecl, varParamsUnique: Boolean) {
        val failable = resultParts(decl.returnType) != null
        scopes.clear()
        scopes.addLast(mutableMapOf())
        for (p in decl.params) {
            if (!isTrackable(p.type)) continue
            val st = if (p.kind == BindKind.Var &&
                (varParamsUnique || (failable && cloneAtEntry(decl)))
            ) State.Uniq else State.Shared
            scopes.last()[p.name] = st
        }
        block(decl.body)
        scopes.clear()
    }

    // ----- 状态工具 -----

    private fun moved(e: Expr): NameExpr? = unwrapName(e)?.takeIf { it in moves }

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

    private fun block(block: Block) {
        scopes.addLast(mutableMapOf())
        for (stmt in block.stmts) stmt(stmt)
        scopes.removeLast()
    }

    private fun stmt(stmt: Stmt) {
        when (stmt) {
            is BindStmt -> {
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

            is AssignStmt -> assign(stmt)
            is ExprStmt -> expr(stmt.expr)
            is IfStmt -> {
                expr(stmt.cond)
                val base = snapshot()
                block(stmt.thenBlock)
                val thenState = snapshot()
                restore(base)
                if (stmt.elseBlock != null) block(stmt.elseBlock)
                val elseState = if (stmt.elseBlock != null) snapshot() else base
                restore(join(thenState, elseState))
            }

            is WhileStmt -> {
                expr(stmt.cond)
                loopBody(stmt.body)
            }

            is ForStmt -> {
                val prov = expr(stmt.start)
                stmt.end?.let { expr(it) }
                if (stmt.end == null && isObjType(stmt.start.type)) {
                    val mv = moved(stmt.start)
                    if (mv != null) delete(mv.name)
                    else prov?.forEach(::markShared)
                }
                loopBody(stmt.body)
            }

            is ReturnStmt -> stmt.value?.let {
                expr(it)
                moved(it)?.let { mv -> delete(mv.name) }
            }

            is BreakStmt -> breaks.lastOrNull()?.add(snapshot())
            is UnsupportedStmt -> Unit
        }
    }

    private fun loopBody(body: Block) {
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

    private fun assign(stmt: AssignStmt) {
        when (val t = stmt.target) {
            is NameLValue -> {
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

            is FieldLValue -> {
                writePoint(stmt, t)
                val prov = expr(stmt.value)
                if (isObjType(stmt.value.type)) {
                    val mv = moved(stmt.value)
                    if (mv != null) delete(mv.name)
                    else prov?.forEach(::markShared)
                }
            }

            is IndexLValue -> {
                writePoint(stmt, t)
                expr(t.index)
                expr(stmt.value)
            }

            is DerefLValue -> expr(stmt.value)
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

    private fun writePoint(stmt: AssignStmt, target: LValue) {
        val root = when (target) {
            is FieldLValue -> rootName(target)
            is IndexLValue -> rootName(target)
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

    private fun rootName(lv: LValue): NameLValue? = when (lv) {
        is NameLValue -> lv
        is FieldLValue -> rootName(lv.receiver)
        is IndexLValue -> rootName(lv.receiver)
        else -> null
    }

    // ----- 表达式（返回 prov） -----

    private fun expr(e: Expr): Set<String>? = when (e) {
        is IntLit, is FloatLit, is BoolLit, is CharLit -> emptySet()
        is StringLit -> emptySet()
        is UnsupportedExpr -> emptySet()
        is NameExpr -> when {
            e.name in variantNames -> emptySet()
            isObjType(e.type) -> setOf(e.name)
            else -> emptySet()
        }

        is GroupExpr -> expr(e.inner)
        is WrapExpr -> expr(e.inner)
        is ResultExpr -> {
            for (arg in e.args) {
                val prov = expr(arg)
                val mv = moved(arg)
                if (mv != null) delete(mv.name) else prov?.forEach(::markShared)
            }
            emptySet()
        }

        is UnaryMinus -> {
            expr(e.inner)
            emptySet()
        }

        is CastExpr -> {
            expr(e.inner)
            emptySet()
        }

        is BinaryExpr -> {
            expr(e.left)
            expr(e.right)
            emptySet()
        }

        is FieldExpr -> {
            expr(e.receiver)
            null
        }

        is IndexExpr -> {
            expr(e.receiver)
            expr(e.index)
            emptySet()
        }

        is NewExpr -> {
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

        is CallExpr -> call(e)
        is IfExpr -> ifExpr(e)
        is BlockExpr -> blockProv(e.block)
        is MatchExpr -> matchExpr(e)
        is CatchExpr -> catchExpr(e)
        is FailExpr -> {
            e.value?.let { expr(it) }
            emptySet()
        }
    }

    private fun ifExpr(e: IfExpr): Set<String>? {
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

    private fun blockProv(block: Block): Set<String>? {
        scopes.addLast(mutableMapOf())
        val last = block.stmts.lastOrNull()
        for (stmt in block.stmts.dropLast(1)) stmt(stmt)
        val prov = when (last) {
            null -> emptySet()
            is ExprStmt -> expr(last.expr)
            else -> {
                stmt(last)
                emptySet()
            }
        }
        scopes.removeLast()
        return prov
    }

    private fun matchExpr(e: MatchExpr): Set<String>? {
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

    private fun catchExpr(e: CatchExpr): Set<String>? {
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

    private fun call(e: CallExpr): Set<String>? {
        val (name, args) = when (val c = e.callee) {
            is NameExpr -> c.name to e.args
            is FieldExpr -> c.field to (listOf(c.receiver) + e.args)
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
        val retObj = isObjAst(fn.returnType, markNames) || resultParts(fn.returnType) != null
        val hasVarMutObjParam = fn.params.any { it.kind != BindKind.Val && isObjAst(it.type, markNames) }
        // 所有 var 对象实参都可证唯一 → 可调用被调方的唯一变体
        if (needsUniqueVariant(fn) && fn.params.withIndex().all { (i, p) ->
                p.kind != BindKind.Var || !isObjAst(p.type, markNames) ||
                        unwrapName(
                            args.getOrNull(i) ?: return@all false
                        )?.let { stateOf(it.name) == State.Uniq } == true
            }
        ) {
            uniqueCalls.add(e)
        }
        val result = mutableSetOf<String>()
        var unknown = false
        fn.params.forEachIndexed { i, p ->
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
                        val a = unwrapName(args[i])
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
