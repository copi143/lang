package lang

import lang.core.CoreMultiBranch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** 连续 if / else if / else 合并成 CoreMultiBranch。 */
class MultiBranchTest {
    @Test
    fun ifElseChainBecomesMultiBranch() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var x = 0
                if x == 1 {
                    print(1)
                } else if x == 2 {
                    print(2)
                } else {
                    print(3)
                }
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.decl.name == "main" }
        val multi = main.body.stmts.filterIsInstance<CoreMultiBranch>().single()
        assertEquals(2, multi.branches.size)
        assertNotNull(multi.elseBlock)
    }
}
