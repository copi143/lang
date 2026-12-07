package lumos

import lumos.entry.Compiler
import lumos.pipeline.Phase
import lumos.pipeline.Scheduler
import lumos.shared.diag.DiagnosticBag
import lumos.ast.FunDecl
import lumos.standard.parse.Load
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import lumos.shared.diag.CompileError

/**
 * 需求驱动管线账本(docs/pipeline.md 切片 1):节点阶段记账、体级依赖边
 * 与环判定(灰 ≠ 必环——签名级需求放行,体级/值级需求打到栈上节点才是环)。
 */
class DemandTest {

    @Test
    fun ledgerTracksPhasesAndCallEdges() {
        val c = Compiler()
        c.emitLlvm(
            """
            fun helper(n: i32) -> i32 { return n + 1 }
            act main -> i32 { print(helper(1)); return 0 }
            """.trimIndent(),
        )
        val s = c.scheduler
        assertNotNull(s)
        // 检查档根 = 全部用户声明:体检查后两声明都过 BodyChecked。
        for ((d, st) in s.nodes) {
            assertTrue(st.phase >= Phase.BodyChecked, "${d.name} 应达 BodyChecked,实际 ${st.phase}")
        }
        // 体级依赖边:main 的体调用 helper。
        val edges = s.deps.entries.flatMap { (from, tos) -> tos.map { "${from.name}→${it.name}" } }
        assertContains(edges, "main→helper")
    }

    @Test
    fun cycleOnStackDemandRejected() {
        val diag = DiagnosticBag()
        val s = Scheduler(diag)
        val program = Load.load("def a() -> i32 = b()\ndef b() -> i32 = a()", "cycle.lm", diag)
        val decls = program.decls.filterIsInstance<FunDecl>()
        // a 为 DefEvaled 入栈,栈上又需 a 的 DefEvaled(值循环)→ 点名。
        s.enter(decls[0], Phase.DefEvaled)
        s.ensure(decls[0], Phase.DefEvaled, "def 值求值")
        val e = assertFailsWith<CompileError> { diag.check() }
        assertContains(e.message!!, "循环")
    }

    @Test
    fun signatureDemandOnGrayNodeAllowed() {
        val diag = DiagnosticBag()
        val s = Scheduler(diag)
        val program = Load.load("def a() -> i32 = b()\ndef b() -> i32 = a()", "cycle.lm", diag)
        val decls = program.decls.filterIsInstance<FunDecl>()
        // a 为 BodyChecked 入栈(处理中),签名级需求(Registered < serving)
        // 放行——运行时互递归合法。
        s.enter(decls[0], Phase.BodyChecked)
        s.ensure(decls[0], Phase.Registered, "调用点签名")
        diag.check()
    }
}
