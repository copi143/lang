package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import lumos.shared.diag.CompileError

/** 声明层逗号列表的布局规范化：单行禁尾逗号、多行(含收括号另起一行)必尾逗号。 */
class LayoutTest : LumosTest() {
    private val main = "act main -> i32 { return 0 }"

    @Test
    fun multilineVariantRequiresTrailingComma() {
        val d = assertDiagnostic(
            """
            variant Err {
                bad
                timeout
            }
            $main
            """.trimIndent(),
            "多行书写时必须以尾逗号结束",
        )
        assertTrue(d.message.contains("variant 成员"))
    }

    @Test
    fun multilineVariantWithTrailingCommaCompiles() {
        Compiler().emitLlvm(
            """
            variant Err {
                bad,
                timeout,
            }
            $main
            """.trimIndent(),
        )
    }

    @Test
    fun singleLineVariantRejectsTrailingComma() {
        assertDiagnostic(
            """
            variant Err { bad, timeout, }
            $main
            """.trimIndent(),
            "单行书写时不能有尾逗号",
        )
    }

    @Test
    fun singleLineVariantWithoutTrailingCommaCompiles() {
        Compiler().emitLlvm("variant Err { bad, timeout } $main")
    }

    @Test
    fun braceOnOwnLineCountsAsMultiline() {
        // 元素全在一行、但收括号另起一行：仍属多行书写，必须尾逗号。
        val d = assertDiagnostic(
            """
            variant Err { bad, timeout
            }
            $main
            """.trimIndent(),
            "必须以尾逗号结束",
        )
        assertTrue(d.message.contains("variant 成员"))
    }

    @Test
    fun openBraceOnOwnLineAlsoCountsAsMultiline() {
        // 开括号另起一行同样算多行书写——"区域出现任何换行"即多行。
        assertDiagnostic(
            """
            variant Err {
                bad }
            $main
            """.trimIndent(),
            "多行书写时必须以尾逗号结束",
        )
    }

    @Test
    fun multilineEnumRowsRequireTrailingComma() {
        val d = assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1],
              [B, 2]
            }
            $main
            """.trimIndent(),
            "必须以尾逗号结束",
        )
        assertTrue(d.message.contains("enum 行"))
    }

    @Test
    fun multilineEnumHeaderRequiresTrailingComma() {
        assertDiagnostic(
            """
            enum E {
              [name: enum,
               code: i32],
              [A, 1],
            }
            $main
            """.trimIndent(),
            "多行书写时必须以尾逗号结束",
        )
    }

    @Test
    fun singleLineEnumHeaderRejectsTrailingComma() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32,],
              [A, 1],
            }
            $main
            """.trimIndent(),
            "单行书写时不能有尾逗号",
        )
    }

    @Test
    fun multilineEnumWithAllTrailingCommasCompiles() {
        Compiler().emitLlvm(
            """
            enum E {
              [name: enum,
               code: i32,],
              [A, 1],
            }
            $main
            """.trimIndent(),
        )
    }

    @Test
    fun singleLineEnumWithoutTrailingCommasCompiles() {
        Compiler().emitLlvm(
            "enum E { [name: enum, code: i32], [A, 1] } $main",
        )
    }

    @Test
    fun emptyListsAreExempt() {
        Compiler().emitLlvm("variant Err { }\n$main")
    }

    // ----- 表达式换行:括号外换行即中断,括号内任意换行 -----

    @Test
    fun expressionBreaksAtNewlineOutsideBrackets() {
        // val c = a + 后换行:读到 a + 即不完整,点名提示用括号包裹。
        assertDiagnostic(
            """
            act main -> i32 {
                val a = 1
                val b = 2
                val c = a +
                        b
                return 0
            }
            """.trimIndent(),
            "表达式在换行处被中断",
        )
    }

    @Test
    fun leadingOperatorOnNextLineIsRejected() {
        // val c = a 读到 a 即完整;下一行 + b 不是合法语句。
        assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                act main -> i32 {
                    val a = 1
                    val b = 2
                    val c = a
                            + b
                    return 0
                }
                """.trimIndent(),
            )
        }
    }

    @Test
    fun parenthesizedExpressionSpansLinesFreely() {
        Compiler().emitLlvm(
            """
            act main -> i32 {
                val a = 1
                val b = 2
                val c = (a
                        + b)
                print(c)
                return 0
            }
            """.trimIndent(),
        )
    }

    @Test
    fun callAndIndexArgumentsSpanLinesInsideBrackets() {
        Compiler().emitLlvm(
            """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 {
                var xs = array(2)
                xs[0] = add(1,
                            2)
                xs[1 +
                     0] = 5
                print(xs[0] + xs[1])
                return 0
            }
            """.trimIndent(),
        )
    }

    @Test
    fun structLiteralFieldsSpanLines() {
        Compiler().emitLlvm(
            """
            struct Point { x: i32
                y: i32 }
            act main -> i32 {
                val p = Point#{
                    x: 1,
                    y: 2,
                }
                print(p.x + p.y)
                return 0
            }
            """.trimIndent(),
        )
    }

    @Test
    fun allNumericFieldsRoundTrip() {
        // 所有数值类型(i2..u65536 / f32/f64)与 char/bool 平等合法作 struct 字段:
        // 构造、写入、读取走完整流程(Check→Layout→Core→Low,含 LowCheck)。
        // 字段按真实宽度自然对齐存储，任意宽度构造/写入/读取三路径类型一致。
        Compiler().emitLlvm(
            """
            struct All {
                a: i8
                b: i16
                c: i32
                d: i64
                e: i128
                f: u8
                g: u16
                h: u32
                i: u64
                j: u128
                w: i24
                v: i72
                x: u256
                fa: f32
                fb: f64
            }
            act main -> i32 {
                var s = All#{ a: -1, b: 2, c: 3, d: 4, e: 5, f: 6, g: 7, h: 8, i: 9, j: 10, w: 100, v: 200, x: 300, fa: 1.5'f32, fb: 2.5 }
                s.b = 9
                s.d = 44
                val r1 = s.a
                val r2 = s.b
                val r3 = s.c
                val r4 = s.d
                val r5 = s.e
                val r6 = s.f
                val r7 = s.g
                val r8 = s.h
                val r9 = s.i
                val r10 = s.j
                val r11 = s.w
                val r12 = s.v
                val r13 = s.x
                val r14 = s.fa
                val r15 = s.fb
                return 0
            }
            """.trimIndent(),
        )
    }

    @Test
    fun wideGenericInstanceField() {
        // 泛型实例 T=i64 / T=f64 / T=i72 与普通 struct 字段同规则。
        Compiler().emitLlvm(
            """
            struct Box[T] { item: T }
            act main -> i32 {
                val b = Box[i64]#{ item: 5 }
                val c = Box[f64]#{ item: 1.5 }
                val d = Box[i72]#{ item: 7 }
                val r1 = b.item
                val r2 = c.item
                val r3 = d.item
                return 0
            }
            """.trimIndent(),
        )
    }
}
