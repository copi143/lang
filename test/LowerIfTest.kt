package lang

import lang.ast.BindKind
import lang.core.CoreAssignStmt
import lang.core.CoreBindStmt
import lang.core.CoreMultiBranch
import lang.core.CoreNameLValue
import lang.core.CoreZeroExpr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** if 表达式下降成零初始化临时变量 + CoreMultiBranch。 */
class LowerIfTest {
    @Test
    fun ifExpressionBecomesStatementAndTemp() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val x = if 1 < 2 { 10 } else { 20 }
                print(x)
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val zeroBind = main.body.stmts
            .filterIsInstance<CoreBindStmt>()
            .single { it.value is CoreZeroExpr }
        assertEquals(BindKind.Var, zeroBind.kind)

        val multi = main.body.stmts.filterIsInstance<CoreMultiBranch>().single()
        val thenTarget = assertIs<CoreNameLValue>(
            assertIs<CoreAssignStmt>(multi.branches.single().block.stmts.last()).target,
        )
        val elseTarget = assertIs<CoreNameLValue>(
            assertIs<CoreAssignStmt>(multi.elseBlock!!.stmts.last()).target,
        )
        assertEquals(zeroBind.name, thenTarget.name)
        assertEquals(zeroBind.name, elseTarget.name)
    }
}
