package lumos

import lumos.entry.Compiler
import lumos.ast.core.CoreMultiBranch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** 连续 if / else if / else 合并成 CoreMultiBranch。 */
class MultiBranchTest : LumosTest() {
    @Test
    fun ifElseChainRuntime() {
        runs(
            """
            act main -> i32 {
                var i = 1
                while i <= 4 {
                    if i == 1 {
                        print("one")
                    } else if i == 2 {
                        print("two")
                    } else if i == 3 {
                        print("three")
                    } else {
                        print("other")
                    }
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
            "one\ntwo\nthree\nother\n",
        )
    }

    @Test
    fun elseBlockBindingsStayVisibleToNestedIf() {
        runs(
            """
            act main -> i32 {
                if false {
                    print(1)
                } else {
                    val x = 7
                    if true { print(x) }
                }
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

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

        val main = core.functions.single { it.name == "main" }
        val multi = main.body.stmts.filterIsInstance<CoreMultiBranch>().single()
        assertEquals(2, multi.branches.size)
        assertNotNull(multi.elseBlock)
    }
}
