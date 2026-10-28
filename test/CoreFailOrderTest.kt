package lang

import lang.ast.FunDecl
import lang.diag.DiagnosticBag
import lang.parse.Load
import lang.sema.Check
import lang.sema.FailOrder
import lang.sema.Layout
import kotlin.test.Test
import kotlin.test.assertEquals

/** 验证 CoreFailOrder 与 surface FailOrder 在样本上给出一致的 violation。 */
class CoreFailOrderTest {
    private val samples = listOf(
        """
        struct Cursor { p: i32 }
        enum Err { bad }
        fun badWrite(var c: Cursor) -> i32 or Err {
            c.p = 1
            fail bad
        }
        act main -> i32 { return 0 }
        """.trimIndent(),
        """
        struct Cursor { p: i32 }
        enum Err { bad }
        fun ok(var c: Cursor) -> i32 or Err {
            c.p = 1
            return 0
        }
        act main -> i32 { return 0 }
        """.trimIndent(),
        """
        struct Cursor { p: i32 }
        enum Err { bad }
        fun none(var c: Cursor) -> i32 or Err {
            return 0
        }
        act main -> i32 { return 0 }
        """.trimIndent(),
        """
        struct Cursor { p: i32 }
        enum Err { bad }
        fun inner(var c: Cursor) -> i32 or Err {
            c.p = 1
            return 0
        }
        fun outer(var c: Cursor) -> i32 or Err {
            inner(c) or 0
            fail bad
        }
        act main -> i32 { return 0 }
        """.trimIndent(),
        """
        struct Cursor { p: i32 }
        enum Err { bad }
        fun noParam() -> i32 or Err {
            fail bad
        }
        fun plain(c: Cursor) -> i32 {
            return 0
        }
        act main -> i32 { return 0 }
        """.trimIndent(),
    )

    @Test
    fun coreFailOrderMatchesSurfaceOnSamples() {
        for (source in samples) {
            assertEquals(surfaceViolations(source), coreViolations(source), "fail-order mismatch for:\n$source")
        }
    }

    private fun surfaceViolations(source: String): Map<String, Boolean?> {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, "<core-failorder-test>", diagnostics)
        diagnostics.check()
        Check(diagnostics).check(program)
        diagnostics.check()
        val layout = Layout(program)
        val plans = FailOrder(program, layout.flat + layout.flatEnums).analyze()
        return program.decls.filterIsInstance<FunDecl>().associate { it.name to plans[it]?.violation }
    }

    private fun coreViolations(source: String): Map<String, Boolean?> =
        Compiler().lowerToCore(source).functions.associate { it.decl.name to it.failPlanViolation }
}
