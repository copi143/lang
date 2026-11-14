package lumos

import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import lumos.diag.CompileError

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
    fun scalarIntFieldsUpTo32BitsRoundTrip() {
        // ≤32 位整数(i8/i16/i32/u8/u16/u32 及任意宽度 i24)均可作为 struct 标量字段：
        // 构造、写入、读取走完整流程(Check→Layout→Core→Low,含 LowCheck)。
        // 窄整经扩展入 i32 槽、读出截回，构造/写入/读取三路径都必须类型一致。
        Compiler().emitLlvm(
            """
            struct AllNarrow {
                a: i8
                b: i16
                c: i32
                f: u8
                g: u16
                h: u32
                w: i24
            }
            act main -> i32 {
                var s = AllNarrow#{ a: -1, b: 2, c: 3, f: 6, g: 7, h: 8, w: 100 }
                s.b = 9
                val r1 = s.a
                val r2 = s.b
                val r3 = s.c
                val r4 = s.f
                val r5 = s.g
                val r6 = s.h
                val r7 = s.w
                return 0
            }
            """.trimIndent(),
        )
    }

    @Test
    fun wideScalarFieldsRejected() {
        // >32 位整数存不进 4 字节标量槽(截断会静默丢数据),在字段域点名拒绝。
        val d = assertDiagnostic(
            """
            struct Big { x: i64 }
            act main -> i32 { return 0 }
            """.trimIndent(),
            "≤32 位整数",
        )
        assertTrue(d.message.contains("struct 标量字段"))
    }

    @Test
    fun wideGenericInstanceFieldRejected() {
        // 泛型实例 T=i64 同样被字段域拦截(与普通 struct 同款规则)。
        assertDiagnostic(
            """
            struct Box[T] { item: T }
            act main -> i32 {
                val b = Box[i64]#{ item: 5 }
                return 0
            }
            """.trimIndent(),
            "超出当前字段域",
        )
    }
}
