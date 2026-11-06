package lumos

import kotlin.test.Test

/**
 * 数值与集合内建:abs / min / max(同型数值,无符比较按无符语义)、
 * substr(越界 trap)、concat(标量与对象数组拼接,元素逐份引用)。
 */
class BuiltinOpsTest : LumosTest() {

    @Test
    fun absMinMaxMatrix() {
        runs(
            """
            act main -> i32 {
                print(abs(-5))
                print(abs(5))
                print(if abs(-2.5) == 2.5 { 1 } else { 0 })
                print(min(-1, 1))
                print(max(-1, 1))
                print(max(1_i64, 2_i64) to i32)
                print(min(200_u8, 0_u8) as i32)
                print(if min(1.5, 0.25) == 0.25 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "5\n5\n1\n-1\n1\n2\n0\n1\n",
        )
    }

    @Test
    fun substringWorksAndTrapsOutOfBounds() {
        runs(
            """
            act main -> i32 {
                print(substr("hello, world", 7, 5))
                print(len(substr("abc", 0, 3)))
                print(substr("abc", 1, 0))
                return 0
            }
            """.trimIndent(),
            "world\n3\n\n",
        )
        expectTrap(
            "act main -> i32 { print(substr(\"abc\", 2, 5)) ; return 0 }",
            "substring bounds",
        )
    }

    @Test
    fun concatScalarAndObjectArrays() {
        runs(
            """
            act main -> i32 {
                val xs = concat(#[1, 2], #[3, 4])
                print(len(xs))
                print(xs[0] + xs[3])
                val ss = concat(#["a", "b"], #["c"])
                print(ss[2])
                print(len(ss))
                print(if concat(#["x"], #["x"]) == #["x", "x"] { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "4\n5\nc\n3\n1\n",
        )
    }

    @Test
    fun mixedTypesAreRejected() {
        assertDiagnostic(
            "act main -> i32 { val x = min(1, 2_i64) ; return 0 }",
            "同一数值类型",
        )
        assertDiagnostic(
            "act main -> i32 { val x = abs(\"s\") ; return 0 }",
            "abs 只支持数值类型",
        )
        assertDiagnostic(
            "act main -> i32 { val x = concat(#[1], #[\"a\"]) ; return 0 }",
            "同一元素类型",
        )
    }
}
