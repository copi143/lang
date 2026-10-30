package lang

import lang.ast.BinOp
import lang.core.CoreBinaryExpr
import lang.core.CoreBindStmt
import lang.core.CoreBlockExpr
import lang.core.CoreCallExpr
import lang.core.CoreExitStmt
import lang.core.CoreNameExpr
import lang.core.CoreWhileStmt
import lang.core.ExitEffect
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A-normal form：复合表达式拆成临时绑定，短路和循环条件保持原有求值时机。 */
class AnfTest {
    @Test
    fun nestedCallArgumentsBecomeAtomic() {
        val core = Compiler().lowerToCore(
            """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            fun inc(x: i32) -> i32 { return x + 1 }
            act main -> i32 {
                print(add(inc(1), inc(2)))
                return 0
            }
            """.trimIndent(),
        )

        val addFun = core.functions.single { it.decl.name == "add" }
        val addReturn = assertIs<CoreExitStmt>(addFun.body.stmts.last())
        assertIs<CoreNameExpr>(addReturn.value)
        assertEquals(ExitEffect.Success, addReturn.effect)

        val main = core.functions.single { it.decl.name == "main" }
        val callValues = main.body.stmts
            .filterIsInstance<CoreBindStmt>()
            .mapNotNull { it.value as? CoreCallExpr }
        val addCall = callValues.single { (it.callee as? CoreNameExpr)?.name == "add" }
        assertTrue(addCall.args.all { it is CoreNameExpr })
        assertTrue(callValues.any { (it.callee as? CoreNameExpr)?.name == "inc" })
    }

    @Test
    fun shortCircuitRightSideStaysConditional() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var a = array(1)
                var i = 0
                while i < len(a) && a[i] == 1 {
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val loop = main.body.stmts.filterIsInstance<CoreWhileStmt>().single()
        val condBlock = assertIs<CoreBlockExpr>(loop.cond)
        val and = condBlock.block.stmts
            .filterIsInstance<CoreBindStmt>()
            .mapNotNull { it.value as? CoreBinaryExpr }
            .single { it.op == BinOp.And }
        assertIs<CoreBlockExpr>(and.right)
    }

    @Test
    fun loopConditionIsNotHoistedOutOfLoop() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var i = 0
                while i < 3 {
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val loop = main.body.stmts.filterIsInstance<CoreWhileStmt>().single()
        assertIs<CoreBlockExpr>(loop.cond)
    }
}
