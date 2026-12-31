package lumos

import lumos.ast.core.CoreFunction
import lumos.entry.Compiler
import lumos.core.passes.Versionize
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * LenFlow 的**事实层**单测(与 NoHeap 的 regionFacts 同款):合并规则错了
 * 在事实表上现形,不必构造"免检越界"的运行期形态。
 *
 * 四个历史误证形态(b0c4c93)各有一条事实断言 + 一条正向对照:
 * 分支内影子绑定被交集杀、循环回边不动点杀旧事实、inout 调用后失效、
 * 两分支同长事实保留。
 */
class LenFlowFactsTest : LumosTest() {

    private fun toCore(src: String) = Compiler().lowerToCore(src)

    private fun funOf(program: lumos.ast.core.CoreProgram, pred: (CoreFunction) -> Boolean): CoreFunction =
        program.functions.first(pred)

    /** 取某条语句入口的事实(按节点身份;找不到即失败)。 */
    private fun factsAt(
        program: lumos.ast.core.CoreProgram,
        caller: CoreFunction,
        stmt: lumos.ast.core.CoreStmt,
    ): Map<String, java.math.BigInteger> {
        val table = Versionize(program).lenFactsOf(caller, caller)
        return table[stmt] ?: error("事实表缺少该语句:${stmt::class.simpleName}")
    }

    @Test
    fun branchShadowBindDoesNotLeakLengthFact() {
        // 形态 3(分支内影子绑定):if 体内 var xs = array(9) 是**影子**,
        // 合流点取交集——出口后外层 xs 不得带 9 的事实(带了就会给 nth
        // 的 xs[3] 开免检版本 → 越界无人拦)。
        val src = """
            fun nth(xs: [i32]) -> i32 { return xs[0] + xs[3] }
            act main -> i32 {
                var xs = array(2)
                var c = 1
                if c == 1 { var xs = array(9) }
                print(nth(xs))
                return 0
            }
        """.trimIndent()
        val program = toCore(src)
        val main = funOf(program) { it.name == "main" }
        val nthCall = main.body.stmts.first { it is lumos.ast.core.CoreExprStmt }
        val facts = factsAt(program, main, nthCall)
        assertTrue("xs" !in facts, "影子绑定的 9 不得泄漏到合流后(实际 facts=$facts)")
    }

    @Test
    fun loopBackEdgeKillsStaleLengthFact() {
        // 形态 2(循环回边):循环尾把 xs 重绑成 array(2),不动点必须让调用点
        // (循环体内)看不到首轮迭代的 array(4) 事实——否则第二轮 xs[3] 越界。
        val src = """
            fun nth(xs: [i32]) -> i32 { return xs[0] + xs[3] }
            fun rebind(inout xs: [i32], k: i32) -> i32 {
                xs = array(2)
                return k
            }
            act main -> i32 {
                var xs = array(4)
                var i = 0
                while i < 3 {
                    print(nth(xs))
                    rebind(xs, i)
                    i = i + 1
                }
                return 0
            }
        """.trimIndent()
        val program = toCore(src)
        val main = funOf(program) { it.name == "main" }
        // 循环体内的 nth 调用(第一条语句)入口事实:xs 不得带 4。
        val loop = main.body.stmts.first { it is lumos.ast.core.CoreWhileStmt }
        val bodyFirst = (loop as lumos.ast.core.CoreWhileStmt).body.stmts.first()
        val facts = factsAt(program, main, bodyFirst)
        assertTrue("xs" !in facts, "回边不动点必须杀掉旧事实(实际 facts=$facts)")
    }

    @Test
    fun inoutRebindInvalidatesFact() {
        // 形态 4(inout 重绑):xs 以 var 位传给 rebind(被调内 xs = array(2),
        // 实测传播到调用方)——调用后 lenOf[xs] 必须失效。
        val src = """
            fun nth(xs: [i32]) -> i32 { return xs[0] + xs[3] }
            fun rebind(inout xs: [i32], k: i32) -> i32 {
                xs = array(2)
                return k
            }
            act main -> i32 {
                var xs = array(4)
                rebind(xs, 1)
                print(nth(xs))
                return 0
            }
        """.trimIndent()
        val program = toCore(src)
        val main = funOf(program) { it.name == "main" }
        val nthCall = main.body.stmts.first { it is lumos.ast.core.CoreExprStmt }
        val facts = factsAt(program, main, nthCall)
        assertTrue("xs" !in facts, "inout 调用后 xs 的事实必须失效(实际 facts=$facts)")
    }

    @Test
    fun sameLengthBranchesKeepFact() {
        // 正向对照(收益侧不变):两分支同长(4/4)取交集后事实保留——调用点
        // 记到 LEN_CONST(4),trusted 版本照常生成。
        val src = """
            fun nth(xs: [i32]) -> i32 { return xs[0] + xs[3] }
            act main -> i32 {
                var xs = array(4)
                var c = 1
                if c == 1 { xs = array(4) } else { xs = array(4) }
                print(nth(xs))
                return 0
            }
        """.trimIndent()
        val program = toCore(src)
        val main = funOf(program) { it.name == "main" }
        val nthCall = main.body.stmts.first { it is lumos.ast.core.CoreExprStmt }
        val facts = factsAt(program, main, nthCall)
        assertEquals(java.math.BigInteger.valueOf(4), facts["xs"], "同长合流必须保留事实:$facts")
    }
}
