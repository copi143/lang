package lumos

import lumos.entry.Compiler
import lumos.ast.core.InlinePolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `@inline` 修饰：解析并记录为 InlinePolicy.ForceInline；
 * 强制内联尚未实现，Check 发出警告（不阻断编译），核策略已贯通到 Core。
 */
class InlineModifierTest : LumosTest() {

    @Test
    fun inlineSetsFunctionPolicy() {
        val compiler = Compiler()
        val core = compiler.lowerToCore(
            """
            @inline fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 { print(add(2, 3)); return 0 }
            """.trimIndent(),
        )
        val add = core.functions.single { it.name == "add" }
        assertEquals(InlinePolicy.ForceInline, add.inlinePolicy)
        // 未标注的函数保持 Normal。
        val main = core.functions.single { it.name == "main" }
        assertEquals(InlinePolicy.Normal, main.inlinePolicy)
    }

    @Test
    fun inlineEmitsWarning() {
        val compiler = Compiler()
        compiler.lowerToCore(
            """
            @inline fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue(
            compiler.warnings.any { it.message.contains("强制内联尚未实现") },
            "expected a warning about unimplemented inlining, got ${compiler.warnings}",
        )
    }

    @Test
    fun inlineStillCompilesAndRuns() {
        runs(
            """
            @inline fun add(a: i32, b: i32) -> i32 { return a + b }
            @inline fun twice(a: i32) -> i32 { return add(a, a) }
            act main -> i32 {
                print(add(2, 3))
                print(twice(4))
                return 0
            }
            """.trimIndent(),
            "5\n8\n",
        )
    }

    @Test
    fun inlineOnLambdaEmitsWarning() {
        val compiler = Compiler()
        compiler.lowerToCore(
            """
            act main -> i32 {
                val f = @inline { x: i32 -> x + 1 }
                print(f(1))
                return 0
            }
            """.trimIndent(),
        )
        assertTrue(compiler.warnings.any { it.message.contains("强制内联尚未实现") })
    }

    @Test
    fun unknownModifierRejected() {
        assertDiagnostic(
            "@foo fun f() -> i32 { return 0 }\nact main -> i32 { return 0 }",
            "未知的修饰 @foo",
        )
    }
}
