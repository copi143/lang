package lang

import lang.core.CoreBindStmt
import lang.core.CoreMultiBranch
import lang.core.CorePayloadExpr
import lang.core.CoreScopeStmt
import lang.core.CoreTagExpr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** match 下降成 CoreMultiBranch，并生成 tag/载荷绑定。 */
class MatchLowerTest {
    @Test
    fun flatVariantMatchBecomesMultiBranch() {
        val core = Compiler().lowerToCore(
            """
            variant Op { add, sub }
            act main -> i32 {
                val x = match add {
                    add => 1
                    sub => 2
                    _ => 3
                }
                print(x)
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        val multi = scope.block.stmts.filterIsInstance<CoreMultiBranch>().single()
        assertEquals(3, multi.branches.size)
        assertTrue(scope.block.stmts.filterIsInstance<CoreBindStmt>().any { it.value is CoreTagExpr })
    }

    @Test
    fun resultMatchBindsPayloadAsBorrowed() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or string { return n }
            act main -> i32 {
                print(match (wrap f(1)) {
                    Result::ok(x) => x
                    Result::err(e) => 0
                })
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val scope = main.body.stmts.filterIsInstance<CoreScopeStmt>().single()
        val multi = scope.block.stmts.filterIsInstance<CoreMultiBranch>().single()
        val payloadBinds = multi.branches
            .flatMap { it.block.stmts.filterIsInstance<CoreBindStmt>() }
            .filter { it.value is CorePayloadExpr }
        assertTrue(payloadBinds.isNotEmpty())
        assertTrue(payloadBinds.all { !it.owned })
    }
}
