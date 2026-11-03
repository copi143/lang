package lumos

import kotlin.test.Test
import kotlin.test.assertTrue

/** 声明层逗号列表的布局规范化:单行禁尾逗号、多行(含收括号另起一行)必尾逗号。 */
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
        // 元素全在一行、但收括号另起一行:仍属多行书写,必须尾逗号。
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
}
