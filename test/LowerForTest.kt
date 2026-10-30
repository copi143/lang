package lang

import lang.core.CoreBindStmt
import lang.core.CoreScopeStmt
import lang.core.CoreWhileStmt
import kotlin.test.Test
import kotlin.test.assertTrue

/** for 下降成 CoreScopeStmt + CoreWhileStmt。 */
class LowerForTest {
    @Test
    fun rangeForBecomesScopedWhile() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var s = 0
                for i in 0..3 {
                    s = s + i
                }
                print(s)
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        assertTrue(scope.block.stmts.filterIsInstance<CoreBindStmt>().any { it.name == "i" })
        assertTrue(scope.block.stmts.any { it is CoreWhileStmt })
    }

    @Test
    fun forInBecomesScopedIndexedWhile() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var s = 0
                for ch in "ab" {
                    print(ch)
                    s = s + 1
                }
                print(s)
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        assertTrue(scope.block.stmts.filterIsInstance<CoreBindStmt>().any { it.name == "ch" })
        assertTrue(scope.block.stmts.any { it is CoreWhileStmt })
    }
}
