package lumos

import kotlin.test.Test

/**
 * 循环标签与 continue：
 * - `name@for` / `name@while` 给循环命名；
 * - `break@name` / `continue@name` 跳到指定外层循环；
 * - 无标签 break / continue 仍作用最内层循环；
 * - continue 在 for 里跳 step（递增不会被跳过，不会死循环）；
 * - 嵌套同名标签、未知标签、循环外跳转、跨 lambda 跳转都报错。
 */
class LoopLabelTest : LumosTest() {

    @Test
    fun unlabeledContinueInWhile() {
        runs(
            """
            act main -> i32 {
                var i = 0
                var s = 0
                while i < 5 {
                    i = i + 1
                    if i == 3 { continue }
                    s = s + i
                }
                print(s)
                return 0
            }
            """.trimIndent(),
            "12\n", // 1 + 2 + 4 + 5
        )
    }

    @Test
    fun continueInForDoesNotSkipStep() {
        // 若 continue 跳到 cond 而跳过递增，这里会死循环/结果错误。
        runs(
            """
            act main -> i32 {
                for i in 0..4 {
                    if i == 1 { continue }
                    print(i)
                }
                return 0
            }
            """.trimIndent(),
            "0\n2\n3\n",
        )
    }

    @Test
    fun continueInForInDoesNotSkipIndex() {
        // for-in 的索引递增同样在 step：continue 后必须仍能前进。
        runs(
            """
            act main -> i32 {
                for ch in "abcd" {
                    if ch == 'b { continue }
                    print(ch)
                }
                return 0
            }
            """.trimIndent(),
            "a\nc\nd\n",
        )
    }

    @Test
    fun breakOutOfOuterFor() {
        runs(
            """
            act main -> i32 {
                var found = -1
                outer@for i in 0..5 {
                    for j in 0..5 {
                        if i * j == 6 {
                            found = i * 10 + j
                            break@outer
                        }
                    }
                }
                print(found)
                return 0
            }
            """.trimIndent(),
            "23\n", // i=2, j=3
        )
    }

    @Test
    fun continueOuterFor() {
        runs(
            """
            act main -> i32 {
                var s = 0
                outer@for i in 0..4 {
                    for j in 0..4 {
                        if j == 2 { continue@outer }
                        s = s + 1
                    }
                }
                print(s)
                return 0
            }
            """.trimIndent(),
            "8\n", // 每个 i 只有 j=0,1 计数
        )
    }

    @Test
    fun breakOutOfOuterWhile() {
        runs(
            """
            act main -> i32 {
                var i = 0
                var s = 0
                outer@while i < 5 {
                    var j = 0
                    while j < 5 {
                        if i + j == 4 { break@outer }
                        s = s + 1
                        j = j + 1
                    }
                    i = i + 1
                }
                print(i)
                print(s)
                return 0
            }
            """.trimIndent(),
            "0\n4\n",
        )
    }

    @Test
    fun continueOuterWhile() {
        runs(
            """
            act main -> i32 {
                var i = 0
                var s = 0
                outer@while i < 4 {
                    i = i + 1
                    if i == 2 { continue@outer }
                    s = s + i
                }
                print(s)
                return 0
            }
            """.trimIndent(),
            "8\n", // 1 + 3 + 4
        )
    }

    @Test
    fun siblingLoopsMayReuseLabel() {
        runs(
            """
            act main -> i32 {
                var s = 0
                a@for i in 0..2 { s = s + 1 }
                a@for j in 0..3 { s = s + 1 }
                print(s)
                return 0
            }
            """.trimIndent(),
            "5\n",
        )
    }

    @Test
    fun duplicateNestedLabelRejected() {
        assertDiagnostic(
            """
            act main -> i32 {
                outer@for i in 0..2 {
                    outer@for j in 0..2 { }
                }
                return 0
            }
            """.trimIndent(),
            "标签 outer 已在当前作用域内",
        )
    }

    @Test
    fun unknownLabelRejected() {
        assertDiagnostic(
            "act main -> i32 { break@nope ; return 0 }",
            "找不到可跳转的循环标签 nope",
        )
        assertDiagnostic(
            "act main -> i32 { continue@nope ; return 0 }",
            "找不到可跳转的循环标签 nope",
        )
    }

    @Test
    fun breakContinueOutsideLoopRejected() {
        assertDiagnostic("act main -> i32 { break ; return 0 }", "break 只能用在循环里")
        assertDiagnostic("act main -> i32 { continue ; return 0 }", "continue 只能用在循环里")
    }

    @Test
    fun jumpAcrossLambdaRejected() {
        assertDiagnostic(
            """
            act main -> i32 {
                while true {
                    val f = { -> break }
                    return 0
                }
            }
            """.trimIndent(),
            "break 只能用在循环里",
        )
        assertDiagnostic(
            """
            act main -> i32 {
                outer@while true {
                    val f = { -> break@outer }
                    return 0
                }
            }
            """.trimIndent(),
            "找不到可跳转的循环标签 outer",
        )
    }
}
