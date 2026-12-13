package lumos

import lumos.entry.Compiler
import lumos.ast.core.CoreMultiBranch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** 连续 if / else if / else 合并成 CoreMultiBranch。 */
class MultiBranchTest : LumosTest() {
    @Test
    fun ifElseChainRuntime() = this run """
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
    """ expect "one\ntwo\nthree\nother\n"

    @Test
    fun elseBlockBindingsStayVisibleToNestedIf() = this run """
    act main -> i32 {
        if false {
            print(1)
        } else {
            val x = 7
            if true { print(x) }
        }
        return 0
    }
    """ expect "7\n"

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

    @Test
    fun mixedIfElseChainBecomesMultiBranch() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var x = 0
                if x == 1, print(1) else if x == 2 { print(2) } else print(3)
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        val multi = main.body.stmts.filterIsInstance<CoreMultiBranch>().single()
        assertEquals(2, multi.branches.size)
        assertNotNull(multi.elseBlock)
    }

    @Test
    // 值位 else-if 链:`else if` 在语法树里是 else { <if 语句> },臂尾的 if 同样按表达式
    // 下降——此前按语句位下降,后续臂的值无人接,取到后续臂时得到零值。
    fun elseIfChainAsValue() = this run """
        fun rate(n: i32) -> i32 {
            val x = if n > 10 { 3 } else if n > 5 { 2 } else { 1 }
            return x
        }
        act main -> i32 {
            print(rate(20))
            print(rate(7))
            print(rate(1))
            return 0
        }
    """ expect "3\n2\n1\n"
}
