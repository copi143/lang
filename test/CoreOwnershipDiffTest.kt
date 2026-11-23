package lumos

import lumos.ast.core.*
import lumos.core.passes.CoreFailOrder
import lumos.core.passes.CoreOwnership
import lumos.core.passes.CoreUniq
import lumos.core.passes.OldCoreLastUse
import lumos.core.pipeline.CoreForm
import lumos.core.pipeline.CorePassRunner
import lumos.core.pipeline.CorePassStep
import lumos.core.pipeline.CoreVerifier
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 期 2（docs/ownership.md §9）：统一所有权分析的差分测试。
 *
 * 在同一份 Core 程序上分别运行旧三分析（CoreFailOrder + CoreUniq，move 位
 * 由 CoreLastUse 预置）与新的 CoreOwnership，逐函数比对三个投影：
 * - 失败回滚计划（failPlanViolation）；
 * - 唯一性格的普通变体与唯一变体（skip 集合 / uniqueCalls 集合，按节点
 *   身份与源码位置双重锁定）。
 *
 * 语料 = examples/ 全部 + 覆盖所有权关键路径的内联程序（COW / var 写回 /
 * Result / match / 循环 / lambda / 非局部退出 / identity / 泛型）。
 */
class CoreOwnershipDiffTest {
    private fun coreOf(src: String, fileName: String): CoreProgram {
        val c = lumos.entry.Compiler()
        return c.lowerToCore(src, fileName)
    }

    /** 投影快照：可断言的可比较形态。 */
    /** 清空全部 move 位：边效应只写不清，差分前必须重置，保证新旧各自净判定。 */
    private fun resetMoves(core: CoreProgram) {
        object : lumos.core.passes.CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr) expr.move = false
                super.walkExpr(expr)
            }
        }.also { w -> core.functions.forEach { w.walkBlock(it.body) } }
    }

    private data class Snap(
        val failPlan: Map<String, Boolean?>,
        val normalSkip: Map<String, Set<String>>,
        val normalCalls: Map<String, Set<String>>,
        val uniqueSkip: Map<String, Set<String>>,
        val uniqueCalls: Map<String, Set<String>>,
        val movedUses: Map<String, Set<String>>,
    )

    /** 后向活性遍的 move 位投影：按函数收集 move=true 使用点（名字@位置）。 */
    private fun movedUses(core: CoreProgram): Map<String, Set<String>> {
        val out = HashMap<String, Set<String>>()
        for (fn in core.functions) {
            val set = mutableSetOf<String>()
            object : lumos.core.passes.CoreWalk() {
                override fun walkExpr(expr: CoreExpr) {
                    if (expr is CoreNameExpr && expr.move) {
                        set += "${expr.name}@${expr.span.line}:${expr.span.col}"
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
            out[fn.name] = set
        }
        return out
    }

    private fun CoreAssignStmt.key(): String = "${target.javaClass.simpleName}@${span.line}:${span.col}"
    private fun CoreCallExpr.key(): String = "${callee.javaClass.simpleName}@${span.line}:${span.col}"

    private fun snapOfOld(core: CoreProgram): Snap {
        resetMoves(core)
        OldCoreLastUse(core).analyze()
        val fail = CoreFailOrder(core).analyze()
        val uniq = CoreUniq(core).analyze()
        return Snap(
            failPlan = core.functions.associate { it.name to fail[it] },
            normalSkip = core.functions.associate { fn ->
                fn.name to (uniq.normal[fn]?.skip?.map { it.key() }?.toSet() ?: emptySet())
            },
            normalCalls = core.functions.associate { fn ->
                fn.name to (uniq.normal[fn]?.uniqueCalls?.map { it.key() }?.toSet() ?: emptySet())
            },
            uniqueSkip = core.functions.associate { fn ->
                fn.name to (uniq.unique[fn]?.skip?.map { it.key() }?.toSet() ?: emptySet())
            },
            uniqueCalls = core.functions.associate { fn ->
                fn.name to (uniq.unique[fn]?.uniqueCalls?.map { it.key() }?.toSet() ?: emptySet())
            },
            movedUses = movedUses(core),
        )
    }

    private fun snapOfNew(core: CoreProgram): Snap {
        resetMoves(core)
        val own = CoreOwnership(core).analyze()
        return Snap(
            failPlan = core.functions.associate { it.name to own.failPlans[it] },
            normalSkip = core.functions.associate { fn ->
                fn.name to (own.normal[fn]?.skip?.map { it.key() }?.toSet() ?: emptySet())
            },
            normalCalls = core.functions.associate { fn ->
                fn.name to (own.normal[fn]?.uniqueCalls?.map { it.key() }?.toSet() ?: emptySet())
            },
            uniqueSkip = core.functions.associate { fn ->
                fn.name to (own.unique[fn]?.skip?.map { it.key() }?.toSet() ?: emptySet())
            },
            uniqueCalls = core.functions.associate { fn ->
                fn.name to (own.unique[fn]?.uniqueCalls?.map { it.key() }?.toSet() ?: emptySet())
            },
            movedUses = movedUses(core),
        )
    }

    private fun assertSame(src: String, label: String, fileName: String = "<src>") {
        // 两份独立编译：move 位等边效应互不污染。
        val a = snapOfOld(coreOf(src, fileName))
        val b = snapOfNew(coreOf(src, fileName))
        assertEquals(a.failPlan, b.failPlan, "$label: 失败回滚计划")
        assertEquals(a.normalSkip, b.normalSkip, "$label: 普通变体 skip")
        assertEquals(a.normalCalls, b.normalCalls, "$label: 普通变体 uniqueCalls")
        assertEquals(a.uniqueSkip, b.uniqueSkip, "$label: 唯一变体 skip")
        assertEquals(a.uniqueCalls, b.uniqueCalls, "$label: 唯一变体 uniqueCalls")
        assertEquals(a.movedUses, b.movedUses, "$label: LastUse move 位")
    }

    @Test
    fun examplesProjectionsMatch() {
        val dir = java.io.File("examples")
        val files = dir.listFiles { f -> f.name.endsWith(".lm") }?.sortedBy { it.name }
            ?: error("examples 目录为空")
        for (f in files) assertSame(f.readText(), "examples/${f.name}", f.path)
    }

    @Test
    fun inlineProjectionsMatch() {
        val cases = listOf(
            "cow-writeback" to """
                struct Box { s: string n: i32 }
                fun set(var b: Box) -> i32 { b.n = 5
                    return b.n }
                act main -> i32 { var b = Box#{ s: "a", n: 1 }
                    print(set(b))
                    return 0 }
            """.trimIndent(),
            "fail-rollback" to """
                struct Box { s: string n: i32 }
                fun set(var b: Box) -> i32 or string { b.n = 5
                    fail "e" }
                act main -> i32 { var b = Box#{ s: "a", n: 1 }
                    print(set(b) or -1)
                    return 0 }
            """.trimIndent(),
            "fail-after-write" to """
                struct Box { s: string n: i32 }
                fun set(var b: Box) -> i32 or string { b.n = 5
                    val x = get() or -1
                    return x }
                fun get() -> i32 or string { fail "boom" }
                act main -> i32 { var b = Box#{ s: "a", n: 1 }
                    print(set(b) or -1)
                    return 0 }
            """.trimIndent(),
            "match-and-loops" to """
                variant V { a(i32) b(i32) }
                fun pick(v: V) -> i32 {
                    var i = 0
                    while i < 3 {
                        val r = match v { a(n) => n b(m) => m }
                        if r > 1 { i = i + 2
                            continue }
                        i = i + 1
                    }
                    return i }
                act main -> i32 { print(pick(a(2)))
                    return 0 }
            """.trimIndent(),
            "lambda-and-nonlocal" to """
                act each(xs: []i32, f: fun(i32) -> Unit) {
                    var i = 0
                    while i < len(xs) { f(xs[i])
                        i = i + 1 } }
                act lookup(xs: []i32, want: i32) -> i32 {
                    each(xs, { n: i32 -> if n == want { return want } })
                    return -1 }
                act main -> i32 { var a = array(2)
                    a[0] = 3
                    a[1] = 7
                    print(lookup(a, 7))
                    return 0 }
            """.trimIndent(),
            "identity-and-cow" to """
                identity struct Ref { v: i32 }
                struct Plain { r: Ref n: i32 }
                fun bump(var p: Plain) -> i32 { p.n = p.n + 1
                    return p.n }
                act main -> i32 { var p = Plain#{ r: Ref#{ v: 1 }, n: 0 }
                    print(bump(p))
                    val q = p
                    print(q.n)
                    return 0 }
            """.trimIndent(),
            "generic-and-unique-call" to """
                fun twice(var acc: []i32, v: i32) -> i32 { acc[0] = v
                    return acc[0] }
                act main -> i32 { var a = array(1)
                    print(twice(a, 9))
                    print(a[0])
                    return 0 }
            """.trimIndent(),
        )
        for ((label, src) in cases) assertSame(src, label)
    }
}