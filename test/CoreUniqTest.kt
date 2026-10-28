package lang

import lang.ast.FunDecl
import lang.diag.DiagnosticBag
import lang.parse.Load
import lang.sema.Check
import lang.sema.FailOrder
import lang.sema.LastUse
import lang.sema.Layout
import lang.sema.Uniq
import kotlin.test.Test
import kotlin.test.assertEquals

/** 验证 CoreUniq 与 surface Uniq 在样本上给出一致的 skip/uniqueCalls 数量。 */
class CoreUniqTest {
    private data class Counts(
        val normalSkip: Int,
        val normalCalls: Int,
        val uniqueSkip: Int,
        val uniqueCalls: Int,
    )

    private val samples = listOf(
        """
        act main -> i32 {
            var a = array(2)
            a[0] = 7
            print(a[0])
            return 0
        }
        """.trimIndent(),
        """
        fun fill(var a: []i32) {
            a[0] = 1
        }
        act main -> i32 {
            var a = array(2)
            fill(a)
            print(a[0])
            return 0
        }
        """.trimIndent(),
        """
        fun fill(var a: []i32) -> i32 or string {
            a[0] = 1
            return a[0]
        }
        act main -> i32 {
            var a = array(2)
            var b = array(2)
            val x = fill(a) or 0
            fill(b) or 0
            print(x)
            print(a[0])
            print(b[0])
            return 0
        }
        """.trimIndent(),
    )

    @Test
    fun coreUniqMatchesSurfaceUniqOnSamples() {
        for (source in samples) {
            assertEquals(surfaceCounts(source), coreCounts(Compiler().lowerToCore(source)), "analysis mismatch for:\n$source")
        }
    }

    private fun surfaceCounts(source: String): Map<String, Counts> {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, "<core-uniq-test>", diagnostics)
        diagnostics.check()
        Check(diagnostics).check(program)
        diagnostics.check()
        val moves = LastUse(program).analyze()
        val layout = Layout(program)
        val valued = layout.flat + layout.flatEnums
        val failPlans = FailOrder(program, valued).analyze()
        val uniq = Uniq(program, moves, failPlans, valued).analyze()
        return program.decls.filterIsInstance<FunDecl>().associate { decl ->
            val normal = uniq.normal.getValue(decl)
            val unique = uniq.unique[decl]
            decl.name to Counts(
                normalSkip = normal.skip.size,
                normalCalls = normal.uniqueCalls.size,
                uniqueSkip = unique?.skip?.size ?: 0,
                uniqueCalls = unique?.uniqueCalls?.size ?: 0,
            )
        }
    }

    private fun coreCounts(program: lang.core.CoreProgram): Map<String, Counts> =
        program.functions.associate { funDecl ->
            val normal = funDecl.normal
            val unique = funDecl.unique
            funDecl.decl.name to Counts(
                normalSkip = normal.skip.size,
                normalCalls = normal.uniqueCalls.size,
                uniqueSkip = unique?.skip?.size ?: 0,
                uniqueCalls = unique?.uniqueCalls?.size ?: 0,
            )
        }
}
