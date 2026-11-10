package lumos

import kotlin.test.Test

/** 定长数组 [n]T:编译期定长不变量 + 托管数组表示(与 []T 同构,COW 值语义)。 */
class FixedArrayTest : LumosTest() {
    @Test
    fun declarationIndexingAndLenFolding() {
        runs(
            """
            act main -> i32 {
                var a: [3]i32 = #[1, 2, 3]
                print(len(a))
                print(a[0] + a[2])
                a[1] = 20
                print(a[1])
                return 0
            }
            """.trimIndent(),
            "3\n4\n20\n",
        )
    }

    @Test
    fun forInAndNested() {
        runs(
            """
            act main -> i32 {
                val a: [3]i32 = #[1, 2, 3]
                var s = 0
                for v in a { s = s + v }
                print(s)
                val m: [2][2]i32 = #[#[1, 2], #[3, 4]]
                print(m[1][0])
                return 0
            }
            """.trimIndent(),
            "6\n3\n",
        )
    }

    @Test
    fun equalityWithDynamicLiteralComparesContent() {
        runs(
            """
            act main -> i32 {
                val a: [3]i32 = #[1, 2, 3]
                if a == #[1, 2, 3] { print(1) } else { print(0) }
                if a == #[1, 2] { print(2) } else { print(3) }
                return 0
            }
            """.trimIndent(),
            "1\n3\n",
        )
    }

    @Test
    fun countMismatchIsNamed() {
        assertDiagnostic(
            "act main -> i32 { val a: [3]i32 = #[1, 2] ; return 0 }",
            "定长数组期望 3 个元素,字面量提供了 2 个",
        )
        assertDiagnostic(
            "act main -> i32 { val a: [2]i32 = #[1, 2, 3] ; return 0 }",
            "定长数组期望 2 个元素,字面量提供了 3 个",
        )
    }

    @Test
    fun namedSizeAndNonPositiveRejected() {
        assertDiagnostic(
            "val N: i32 = 3\nact main -> i32 { val a: [N]i32 = #[1, 2, 3] ; return 0 }",
            "定长数组的尺寸第一版仅支持整数字面量",
        )
        assertDiagnostic(
            "act main -> i32 { val a: [0]i32 = #[] ; return 0 }",
            "定长数组的尺寸必须为正",
        )
    }

    @Test
    fun pushRejectedSliceConcatProduceDynamic() {
        assertDiagnostic(
            "act main -> i32 { var a: [3]i32 = #[1, 2, 3] ; val b = push(a, 4) ; return 0 }",
            "定长数组(长度 3)不支持 push",
        )
        runs(
            """
            act main -> i32 {
                val a: [3]i32 = #[1, 2, 3]
                val mid = slice(a, 1, 2)
                print(len(mid)); print(mid[0])
                val joined = concat(a, a)
                print(len(joined))
                return 0
            }
            """.trimIndent(),
            "2\n2\n6\n",
        )
    }

    @Test
    fun objectElementFixedArrays() {
        runs(
            """
            act main -> i32 {
                val names: [2]string = #["ab", "cd"]
                print(len(names[1]))
                return 0
            }
            """.trimIndent(),
            "2\n",
        )
    }

    @Test
    fun genericsComposeWithFixedArrays() {
        runs(
            """
            fun sum3[T](a: [3]T) -> i32 { return 0 }
            fun first[T](a: [3]T, d: T) -> T { return if len(a) > 0 { a[0] } else { d } }
            act main -> i32 {
                val a: [3]i32 = #[7, 8, 9]
                print(first(a, -1))
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun defDomainComposes() {
        runs(
            """
            val Nums: [3]i32 = #[10, 20, 30]
            def total() -> i32 {
                var s = 0
                var i = 0
                while i < 3 { s = s + Nums[i] ; i = i + 1 }
                return s
            }
            act main -> i32 { print(total()) ; return 0 }
            """.trimIndent(),
            "60\n",
        )
    }
}
