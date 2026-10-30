package lang.core

import lang.ast.BindKind
import lang.ast.EnumDecl
import lang.ast.NamePattern
import lang.ast.ResultPattern
import lang.sema.isObjType
import java.util.IdentityHashMap
import kotlin.collections.ArrayDeque
import kotlin.collections.List
import kotlin.collections.MutableList
import kotlin.collections.MutableMap
import kotlin.collections.Set
import kotlin.collections.asReversed
import kotlin.collections.associateBy
import kotlin.collections.filterIsInstance
import kotlin.collections.flatMap
import kotlin.collections.forEach
import kotlin.collections.forEachIndexed
import kotlin.collections.getOrNull
import kotlin.collections.listOf
import kotlin.collections.map
import kotlin.collections.minusAssign
import kotlin.collections.mutableListOf
import kotlin.collections.mutableMapOf
import kotlin.collections.mutableSetOf
import kotlin.collections.plus
import kotlin.collections.plusAssign
import kotlin.collections.set
import kotlin.collections.toMutableSet
import kotlin.collections.toSet

/**
 * Core AST 上的末次使用分析。
 *
 * 两遍实现：
 *  1. 前向解析：按 Check 相同的作用域规则给每个绑定定义一个 id，记录每个使用的解析结果
 *  2. 后向活性：move 位点 = 对象类型的 CoreNameExpr，其绑定在此之后不再活跃
 *
 * 限制：循环体内不产生 move；源必须是本地绑定。
 */
class CoreLastUse(private val program: CoreProgram) {
    private val funDecls = program.functions.associateBy { it.decl.name }
    private val variantNames =
        program.decls.filterIsInstance<EnumDecl>().flatMap { it.variants.map { v -> v.name } }.toSet()

    private val useIds = IdentityHashMap<CoreNameExpr, Int>()
    private val lvIds = IdentityHashMap<CoreNameLValue, Int>()
    private val bindIds = IdentityHashMap<CoreBindStmt, Int>()
    private val forIds = IdentityHashMap<CoreForStmt, Int>()
    private val catchIds = IdentityHashMap<CoreCatchExpr, Int>()
    private val localIds = mutableSetOf<Int>()
    private val lambdaUses = IdentityHashMap<CoreLambdaExpr, List<Int>>()
    private val lambdaUseStack = ArrayDeque<MutableList<Int>>()

    private val scopes = ArrayDeque<MutableMap<String, Int>>()
    private var nextId = 0

    private val live = mutableSetOf<Int>()
    private val loopExits = ArrayDeque<Set<Int>>()
    private var loopDepth = 0

    fun analyze() {
        for (coreFun in program.functions) {
            resolveFun(coreFun)
            backwardFun(coreFun)
        }
    }

    // ----- 第一遍：前向解析名字到 id -----

    private fun define(name: String): Int {
        val id = nextId++
        scopes.last()[name] = id
        return id
    }

    private fun resolveFun(coreFun: CoreFunction) {
        scopes.clear()
        scopes.addLast(mutableMapOf())
        for (p in coreFun.decl.params) define(p.name)
        resolveBlock(coreFun.body)
        scopes.removeLast()
    }

    private fun resolveBlock(block: CoreBlock) {
        scopes.addLast(mutableMapOf())
        for (stmt in block.stmts) resolveStmt(stmt)
        scopes.removeLast()
    }

    private fun resolveLValue(lv: CoreLValue) {
        when (lv) {
            is CoreNameLValue -> lookup(lv.name)?.let { lvIds[lv] = it }
            is CoreFieldLValue -> resolveLValue(lv.receiver)
            is CoreIndexLValue -> {
                resolveLValue(lv.receiver)
                resolveExpr(lv.index)
            }

            is CoreDerefLValue -> resolveExpr(lv.expr)
        }
    }

    private fun resolveStmt(stmt: CoreStmt) {
        when (stmt) {
            is CoreBindStmt -> {
                resolveExpr(stmt.value)
                bindIds[stmt] = define(stmt.name).also { if (stmt.owned) localIds += it }
            }

            is CoreAssignStmt -> {
                resolveLValue(stmt.target)
                resolveExpr(stmt.value)
            }

            is CoreExprStmt -> resolveExpr(stmt.expr)
            is CoreIfStmt -> {
                resolveExpr(stmt.cond)
                resolveBlock(stmt.thenBlock)
                stmt.elseBlock?.let { resolveBlock(it) }
            }

            is CoreMultiBranch -> {
                stmt.branches.forEach { resolveExpr(it.cond); resolveBlock(it.block) }
                stmt.elseBlock?.let { resolveBlock(it) }
            }

            is CoreWhileStmt -> {
                resolveExpr(stmt.cond)
                resolveBlock(stmt.body)
            }

            is CoreForStmt -> {
                resolveExpr(stmt.start)
                stmt.end?.let { resolveExpr(it) }
                scopes.addLast(mutableMapOf())
                forIds[stmt] = define(stmt.name)
                resolveBlock(stmt.body)
                scopes.removeLast()
            }

            is CoreReturnStmt -> stmt.value?.let { resolveExpr(it) }
            is CoreLeaveStmt -> stmt.value?.let { resolveExpr(it) }
            is CoreBreakStmt -> Unit
            is CoreScopeStmt -> resolveBlock(stmt.block)
        }
    }

    private fun recordUse(id: Int) {
        for (list in lambdaUseStack) if (id !in list) list += id
    }

    private fun resolveExpr(e: CoreExpr) {
        when (e) {
            is CoreNameExpr -> lookup(e.name)?.let { id ->
                useIds[e] = id
                recordUse(id)
            }

            is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit, is CoreStringLit,
            is CoreZeroExpr -> Unit

            is CoreTagExpr -> resolveExpr(e.value)
            is CorePayloadExpr -> resolveExpr(e.value)
            is CoreResultExpr -> e.args.forEach(::resolveExpr)
            is CoreUnaryMinus -> resolveExpr(e.inner)
            is CoreCastExpr -> resolveExpr(e.inner)
            is CoreBinaryExpr -> {
                resolveExpr(e.left)
                resolveExpr(e.right)
            }

            is CoreFieldExpr -> resolveExpr(e.receiver)
            is CoreIndexExpr -> {
                resolveExpr(e.receiver)
                resolveExpr(e.index)
            }

            is CoreNewExpr -> e.fields.forEach { resolveExpr(it.second) }
            is CoreCallExpr -> {
                when (val c = e.callee) {
                    is CoreNameExpr -> lookup(c.name)?.let { id ->
                        useIds[c] = id
                        recordUse(id)
                    }

                    is CoreFieldExpr -> resolveExpr(c.receiver)
                    else -> resolveExpr(c)
                }
                e.args.forEach(::resolveExpr)
            }

            is CoreIfExpr -> {
                resolveExpr(e.cond)
                resolveBlock(e.thenBlock)
                e.elseBlock?.let { resolveBlock(it) }
            }

            is CoreBlockExpr -> resolveBlock(e.block)
            is CoreMatchExpr -> {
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

            is CoreCatchExpr -> {
                resolveExpr(e.left)
                scopes.addLast(mutableMapOf())
                if (e.errBind != null) {
                    catchIds[e] = define(e.errBind).also { localIds += it }
                }
                resolveExpr(e.right)
                scopes.removeLast()
            }

            is CoreFailExpr -> e.value?.let { resolveExpr(it) }
            is CoreLambdaExpr -> {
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

    private fun backwardFun(coreFun: CoreFunction) {
        live.clear()
        loopExits.clear()
        loopDepth = 0
        stmts(coreFun.body.stmts)
    }

    private fun stmts(list: List<CoreStmt>) {
        for (stmt in list.asReversed()) stmtB(stmt)
    }

    private fun unwrapCoreName(e: CoreExpr): CoreNameExpr? = when (e) {
        is CoreNameExpr -> e
        else -> null
    }

    private fun moveCheck(e: CoreExpr) {
        if (loopDepth > 0) return
        val n = unwrapCoreName(e) ?: return
        if (!isObjType(n.type)) return
        val id = useIds[n] ?: return
        if (id !in localIds) return
        if (id !in live) n.move = true
    }

    private fun stmtB(stmt: CoreStmt) {
        when (stmt) {
            is CoreBindStmt -> {
                if (stmt.owned) moveCheck(stmt.value)
                exprB(stmt.value)
                bindIds[stmt]?.let { live -= it }
            }

            is CoreAssignStmt -> assignB(stmt)
            is CoreExprStmt -> exprB(stmt.expr)
            is CoreIfStmt -> {
                val after = live.toSet()
                stmts(stmt.thenBlock.stmts)
                val thenLive = live.toSet()
                live.clear()
                live += after
                if (stmt.elseBlock != null) stmts(stmt.elseBlock.stmts)
                live += thenLive
                exprB(stmt.cond)
            }

            is CoreMultiBranch -> {
                val after = live.toSet()
                val acc = after.toMutableSet()
                stmt.elseBlock?.let {
                    live.clear()
                    live += after
                    stmts(it.stmts)
                    acc += live
                }
                for (branch in stmt.branches.asReversed()) {
                    live.clear()
                    live += after
                    stmts(branch.block.stmts)
                    acc += live
                }
                live.clear()
                live += acc
                for (branch in stmt.branches.asReversed()) exprB(branch.cond)
            }

            is CoreWhileStmt -> {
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

            is CoreForStmt -> {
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

            is CoreReturnStmt -> {
                stmt.value?.let { moveCheck(it) }
                live.clear()
                stmt.value?.let { exprB(it) }
            }

            is CoreLeaveStmt -> {
                stmt.value?.let { moveCheck(it) }
                live.clear()
                stmt.value?.let { exprB(it) }
            }

            is CoreBreakStmt -> {
                live.clear()
                live += loopExits.last()
            }

            is CoreScopeStmt -> stmts(stmt.block.stmts)
        }
    }

    private fun assignB(stmt: CoreAssignStmt) {
        when (val t = stmt.target) {
            is CoreNameLValue -> {
                moveCheck(stmt.value)
                exprB(stmt.value)
                lvIds[t]?.let { live -= it }
            }

            is CoreFieldLValue -> {
                moveCheck(stmt.value)
                exprB(stmt.value)
                lvalueUseB(t.receiver)
            }

            is CoreIndexLValue -> {
                exprB(stmt.value)
                exprB(t.index)
                lvalueUseB(t.receiver)
            }

            is CoreDerefLValue -> {
                exprB(stmt.value)
                exprB(t.expr)
            }
        }
    }

    private fun lvalueUseB(lv: CoreLValue) {
        when (lv) {
            is CoreNameLValue -> lvIds[lv]?.let { live += it }
            is CoreFieldLValue -> lvalueUseB(lv.receiver)
            is CoreIndexLValue -> {
                exprB(lv.index)
                lvalueUseB(lv.receiver)
            }

            is CoreDerefLValue -> exprB(lv.expr)
        }
    }

    private fun exprB(e: CoreExpr) {
        when (e) {
            is CoreNameExpr -> useIds[e]?.let { live += it }
            is CoreIntLit, is CoreFloatLit, is CoreBoolLit, is CoreCharLit, is CoreStringLit,
            is CoreZeroExpr -> Unit

            is CoreTagExpr -> exprB(e.value)
            is CorePayloadExpr -> exprB(e.value)
            is CoreResultExpr -> e.args.forEach {
                moveCheck(it)
                exprB(it)
            }

            is CoreUnaryMinus -> exprB(e.inner)
            is CoreCastExpr -> exprB(e.inner)
            is CoreBinaryExpr -> {
                exprB(e.left)
                exprB(e.right)
            }

            is CoreFieldExpr -> exprB(e.receiver)
            is CoreIndexExpr -> {
                exprB(e.receiver)
                exprB(e.index)
            }

            is CoreNewExpr -> e.fields.forEach {
                moveCheck(it.second)
                exprB(it.second)
            }

            is CoreCallExpr -> callB(e)
            is CoreIfExpr -> {
                val after = live.toSet()
                blockB(e.thenBlock)
                val thenLive = live.toSet()
                live.clear()
                live += after
                if (e.elseBlock != null) blockB(e.elseBlock)
                live += thenLive
                exprB(e.cond)
            }

            is CoreBlockExpr -> blockB(e.block)
            is CoreLambdaExpr -> {
                lambdaUses[e]?.let { live += it }
            }

            is CoreMatchExpr -> {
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

            is CoreCatchExpr -> {
                val after = live.toSet()
                exprB(e.right)
                catchIds[e]?.let { live -= it }
                live += after
                exprB(e.left)
            }

            is CoreFailExpr -> {
                live.clear()
                e.value?.let { exprB(it) }
            }
        }
    }

    private fun blockB(block: CoreBlock) = stmts(block.stmts)

    private fun callB(e: CoreCallExpr) {
        val (name, args) = when (val c = e.callee) {
            is CoreNameExpr -> {
                useIds[c]?.let { live += it }
                c.name to e.args
            }

            is CoreFieldExpr -> c.field to (listOf(c.receiver) + e.args)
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
            val p = fn?.decl?.params?.getOrNull(i)
            if (p != null && p.kind == BindKind.Val) moveCheck(arg)
            exprB(arg)
        }
    }
}
