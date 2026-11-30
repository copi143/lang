package lumos

import lumos.ast.core.*
import lumos.core.passes.CoreOwnership
import lumos.core.passes.CoreWalk
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 统一所有权分析（CoreOwnership）的投影一致性测试。
 *
 * 在同一份 Core 程序上比对两条执行路径的投影：
 * - 管线分步调用（CorePipeline 的 CoreLastUse / CoreFailOrder / CoreUniq 三步，
 *   产物写在函数节点与 AST move 位上）；
 * - 合并入口 CoreOwnership.analyze()（一次执行全部投影，测试与独立使用）。
 * 两者必须给出相同的失败回滚计划与末次使用 move 位。
 *
 * 语料 = examples/ 全部 + 覆盖所有权关键路径的内联程序（COW / var 写回 /
 * Result / match / 循环 / lambda / 非局部退出 / identity / 泛型）。
 * 内联用例的失败回滚计划另以写死期望值锁定（绝对快照）。
 */
class CoreOwnershipDiffTest {
    private fun coreOf(src: String, fileName: String): CoreProgram {
        val c = lumos.entry.Compiler()
        return c.lowerToCore(src, fileName)
    }

    /** 投影快照：可断言的可比较形态。 */
    private data class Snap(
        val failPlan: Map<String, Boolean?>,
        val movedUses: Map<String, Set<String>>,
    )

    /** 后向活性遍的 move 位投影：按函数收集 move=true 使用点（名字@位置）。 */
    private fun movedUses(core: CoreProgram): Map<String, Set<String>> {
        val out = HashMap<String, Set<String>>()
        for (fn in core.functions.filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }) {
            val set = mutableSetOf<String>()
            object : CoreWalk() {
                override fun walkExpr(expr: CoreExpr) {
                    if (expr is CoreNameExpr && expr.move) {
                        set += "${expr.name}@${expr.span}"
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
            out[fn.name] = set
        }
        return out
    }

    /** 清空全部 move 位：边效应只写不清，重算前必须重置，保证净判定。 */
    private fun resetMoves(core: CoreProgram) {
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreNameExpr) expr.move = false
                super.walkExpr(expr)
            }
        }.also { w -> core.functions.forEach { w.walkBlock(it.body) } }
    }

    /** 管线分步调用路径的快照（生产路径，lowerToCore 已执行三步分析）。 */
    private fun snapOfPipeline(core: CoreProgram): Snap = Snap(
        failPlan = core.functions.filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }
            .associate { it.name to it.failPlanViolation },
        movedUses = movedUses(core),
    )

    /** 合并入口路径的快照：重置边效应后由 analyze() 一次执行全部投影。 */
    private fun snapOfMerged(core: CoreProgram): Snap {
        resetMoves(core)
        val own = CoreOwnership(core).analyze()
        return Snap(
            failPlan = core.functions
                .filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }
                .associate { it.name to own.failPlans[it] },
            movedUses = movedUses(core),
        )
    }

    private fun assertSame(src: String, label: String, fileName: String = "<src>") {
        // 两份独立编译：move 位等边效应互不污染。
        val a = snapOfPipeline(coreOf(src, fileName))
        val b = snapOfMerged(coreOf(src, fileName))
        assertEquals(a.failPlan, b.failPlan, "$label: 失败回滚计划")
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
                struct Box {s: string, n: i32}
                fun set(var b: Box) -> i32 { b.n = 5
                    return b.n }
                act main -> i32 { var b = Box#{ s: "a", n: 1 }
                    print(set(b))
                    return 0 }
            """.trimIndent(),
            "fail-rollback" to """
                struct Box {s: string, n: i32}
                fun set(var b: Box) -> i32 or string { b.n = 5
                    fail "e" }
                act main -> i32 { var b = Box#{ s: "a", n: 1 }
                    print(set(b) or -1)
                    return 0 }
            """.trimIndent(),
            "fail-after-write" to """
                struct Box {s: string, n: i32}
                fun set(var b: Box) -> i32 or string { b.n = 5
                    val x = get() or -1
                    return x }
                fun get() -> i32 or string { fail "boom" }
                act main -> i32 { var b = Box#{ s: "a", n: 1 }
                    print(set(b) or -1)
                    return 0 }
            """.trimIndent(),
            "match-and-loops" to """
                variant V {a(i32), b(i32)}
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
                act each(xs: []i32, f: fun(i32) -> unit) {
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
                identity struct Ref {v: i32}
                struct Plain {r: Ref, n: i32}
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

    /** 失败回滚计划的绝对快照：写死期望值，锁定语义不随实现漂移。 */
    @Test
    fun inlineFailPlanSnapshots() {
        val failAfterWrite = """
            struct Box {s: string, n: i32}
            fun set(var b: Box) -> i32 or string { b.n = 5
                fail "e" }
            act main -> i32 { var b = Box#{ s: "a", n: 1 }
                print(set(b) or -1)
                return 0 }
        """.trimIndent()
        assertEquals(
            mapOf("set" to true, "main" to null),
            coreOf(failAfterWrite, "<src>").functions
                .filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }
                .associate { it.name to it.failPlanViolation },
        )

        val writeThenIndirectFail = """
            struct Box {s: string, n: i32}
            fun set(var b: Box) -> i32 or string { b.n = 5
                val x = get() or -1
                return x }
            fun get() -> i32 or string { fail "boom" }
            act main -> i32 { var b = Box#{ s: "a", n: 1 }
                print(set(b) or -1)
                return 0 }
        """.trimIndent()
        // get 的失败被 `or -1` 就地吞掉，set 无失败出口：写后不会失败，无 violation。
        assertEquals(
            mapOf("set" to false, "get" to null, "main" to null),
            coreOf(writeThenIndirectFail, "<src>").functions
                .filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }
                .associate { it.name to it.failPlanViolation },
        )
    }
}
