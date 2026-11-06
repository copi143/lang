package lumos

import kotlin.test.Test

/**
 * []T 数组泛化(第一版:标量元素 i32/i64/u8/f64/bool/char):
 * 声明/传参/返回、array(n) 期望推断、len、下标读写、for-in、==、struct 字段。
 */
class ArrayGenericTest : LumosTest() {

    @Test
    fun f64ArrayRoundTrip() {
        runs(
            """
            fun sum(xs: []f64) -> f64 {
                var t = 0.0
                for x in xs {
                    t = t + x
                }
                return t
            }
            act main -> i32 {
                var a: []f64 = array(3)
                a[0] = 1.5
                a[1] = 2.25
                a[2] = 0.25
                print(len(a))
                print(a[0] + a[1])
                print(sum(a))
                return 0
            }
            """.trimIndent(),
            "3\n3.75\n4\n",
        )
    }

    @Test
    fun i64AndU8Arrays() {
        runs(
            """
            act main -> i32 {
                var b: []u8 = array(2)
                b[0] = 200_u8
                b[1] = 57_u8
                print(b[0])
                print(b[1])
                var w: []i64 = array(2)
                w[0] = 5000000000_i64
                w[1] = w[0] + 1_i64
                print(w[1])
                return 0
            }
            """.trimIndent(),
            "200\n57\n5000000001\n",
        )
    }

    @Test
    fun charArrayAndEquality() {
        runs(
            """
            fun fill(n: i32) -> []char {
                var a: []char = array(n)
                var i = 0
                while i < n {
                    a[i] = chr(65 + i)
                    i = i + 1
                }
                return a
            }
            act main -> i32 {
                val a = fill(3)
                val b = fill(3)
                val c = fill(4)
                print(a[0])
                print(a[2])
                print(if a == b { 1 } else { 0 })
                print(if a == c { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "A\nC\n1\n0\n",
        )
    }

    @Test
    fun boolArrayAsFlags() {
        runs(
            """
            act main -> i32 {
                var f: []bool = array(3)
                print(if f[0] { 1 } else { 0 })
                f[1] = true
                print(if f[1] { 1 } else { 0 })
                print(len(f))
                return 0
            }
            """.trimIndent(),
            "0\n1\n3\n",
        )
    }

    @Test
    fun arrayFieldInStruct() {
        runs(
            """
            struct Row { xs: []f64 n: i32 }
            fun total(r: Row) -> f64 {
                var t = 0.0
                var i = 0
                while i < r.n {
                    t = t + r.xs[i]
                    i = i + 1
                }
                return t
            }
            act main -> i32 {
                var r = Row#{ xs: array(2), n: 2 }
                r.xs[0] = 1.5
                r.xs[1] = 2.5
                print(total(r))
                return 0
            }
            """.trimIndent(),
            "4\n",
        )
    }

    @Test
    fun arrayAsReturnValueAndCopyOnWrite() {
        runs(
            """
            fun make(n: i32) -> []i64 {
                var a: []i64 = array(n)
                var i = 0
                while i < n {
                    a[i] = ((i + 1) * 10) as i64
                    i = i + 1
                }
                return a
            }
            act main -> i32 {
                val a = make(3)
                var b = a
                b[0] = 999_i64
                print(a[0])
                print(b[0])
                print(if a == b { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "10\n999\n0\n",
        )
    }

    @Test
    fun forInOverF64Array() {
        runs(
            """
            act main -> i32 {
                var a: []f64 = array(4)
                a[0] = 0.5
                a[1] = 1.5
                a[2] = 2.5
                a[3] = 3.5
                var t = 0.0
                for x in a {
                    t = t + x
                }
                print(t)
                return 0
            }
            """.trimIndent(),
            "8\n",
        )
    }

    @Test
    fun objectElementsWorkWithAllocation() {
        runs(
            """
            struct S {
                n: i32
            }
            act main -> i32 {
                var a: []string = array(2)
                a[0] = "x"
                print(len(a))
                print(a[0])
                var b: []S = array(1)
                b[0] = S#{ n: 7 }
                print(b[0].n)
                return 0
            }
            """.trimIndent(),
            "2\nx\n7\n",
        )
        // 闭包数组:存储、下标直调、传参遍历逐个调用。
        runs(
            """
            fun applyAll(fs: []fun(i32) -> i32, x: i32) -> i32 {
                var t = 0
                for f in fs {
                    t = t + f(x)
                }
                return t
            }
            act main -> i32 {
                val fs = #[{ n: i32 -> n }, { n: i32 -> n * 3 }, { n: i32 -> n + 100 }]
                print(fs[0](21))
                print(applyAll(fs, 5))
                return 0
            }
            """.trimIndent(),
            "21\n125\n",
        )
    }

    @Test
    fun i32ArrayRemainsDefaultWithoutExpectation() {
        // 无期望时 array(n) 默认 []i32:既有代码(sieve 等)不受影响。
        runs(
            """
            act main -> i32 {
                var a = array(3)
                a[0] = 7
                print(a[0])
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    // ----- 数组字面量 #[...]:自动推断 > 上下文期望 > 显式标注 -----

    @Test
    fun arrayLitInfersElementFromFirstElement() {
        runs(
            """
            fun sum(xs: []i32) -> i32 {
                var t = 0
                for x in xs {
                    t = t + x
                }
                return t
            }
            act main -> i32 {
                val a = #[1, 2, 3]
                print(len(a))
                print(a[2])
                print(sum(a))
                return 0
            }
            """.trimIndent(),
            "3\n3\n6\n",
        )
    }

    @Test
    fun arrayLitUsesContextExpectation() {
        runs(
            """
            fun sum(xs: []f64) -> f64 {
                var t = 0.0
                for x in xs {
                    t = t + x
                }
                return t
            }
            act main -> i32 {
                print(sum(#[1.5, 2.25]))
                return 0
            }
            """.trimIndent(),
            "3.75\n",
        )
    }

    @Test
    fun arrayLitAcceptsExplicitAnnotation() {
        runs(
            """
            act main -> i32 {
                val a = i64#[10_i64, 20_i64, 30_i64]
                print((a[0] + a[2]) to i32)
                val empty = bool#[true, false]
                print(if empty[0] { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "40\n1\n",
        )
    }

    @Test
    fun emptyArrayLitNeedsAnnotationOrExpectation() {
        runs(
            """
            fun take(xs: []i32) -> i32 { return len(xs) }
            act main -> i32 {
                print(take(#[]))
                return 0
            }
            """.trimIndent(),
            "0\n",
        )
        assertDiagnostic(
            "act main -> i32 { val a = #[] ; return 0 }",
            "空数组字面量无法推断元素类型",
        )
    }

    @Test
    fun arrayLitRejectsMismatchedElementsAndNonScalarAnnotation() {
        assertDiagnostic(
            "act main -> i32 { val a = #[1, 2_i64] ; return 0 }",
            "类型不匹配",
        )
        runs(
            "act main -> i32 { val a = string#[\"x\", \"yy\"] ; print(len(a)) ; print(a[1]) ; return 0 }",
            "2\nyy\n",
        )
    }

    @Test
    fun arrayLitElementsEvaluateLeftToRight() {
        runs(
            """
            act bump(n: i32) -> i32 {
                print(n)
                return n * 10
            }
            act main -> i32 {
                val a = #[bump(1), bump(2), bump(3)]
                print(a[0] + a[1] + a[2])
                return 0
            }
            """.trimIndent(),
            "1\n2\n3\n60\n",
        )
    }

    @Test
    fun arrayLitSpansLinesInsideBrackets() {
        runs(
            """
            act main -> i32 {
                val a = #[1,
                         2,
                         3]
                print(a[0] + a[2])
                return 0
            }
            """.trimIndent(),
            "4\n",
        )
    }

    @Test
    fun structLiteralUsesSharpBraceForm() {
        runs(
            """
            struct Point {
                x: i32
                y: i32
            }
            act main -> i32 {
                val p = Point#{ x: 3, y: 4 }
                print(p.x + p.y)
                val q = Point#{
                    x: 10,
                    y: 20,
                }
                print(q.x * q.y)
                return 0
            }
            """.trimIndent(),
            "7\n200\n",
        )
    }

    @Test
    fun plainBraceStructLiteralIsRejected() {
        // 旧形式已移除:NAME { 是语法错误,提示走 #。
        assertDiagnostic(
            """
            struct S { n: i32 }
            act main -> i32 { val s = S { n: 1 } ; return 0 }
            """.trimIndent(),
            "mismatched",
        )
    }
}
