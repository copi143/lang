package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 诊断：类别与严重级别标注。 */
class DiagnosticTest : LumosTest() {
    @Test
    fun diagnosticsCarryCategoryAndSeverity() {
        fun diagOf(src: String, contains: String): Diagnostic {
            val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
            return err.diagnostics.first { it.message.contains(contains) }
        }

        assertEquals(
            Category.Type,
            diagOf("act main -> i32 { val x = \"a\" + 1 }", "类型不匹配").category,
        )
        assertEquals(
            Category.Result,
            diagOf("act main -> i32 { val r = Result::ok(1) }", "Result 构造需要").category,
        )
        assertEquals(
            Category.Effect,
            diagOf(
                "fun bar() -> i32 { return 1 } act main -> i32 { bar() }",
                "函数调用结果未被使用",
            ).category,
        )
        assertEquals(
            Category.Alias,
            diagOf("act main -> i32 { val a = 1 ; a = 2 }", "val 绑定不可重绑定").category,
        )
        assertEquals(
            Category.Name,
            diagOf("act main -> i32 { print(y) }", "未定义的名字").category,
        )
        assertEquals(
            Category.Char,
            diagOf("act main -> i32 { var s = \"ab\" ; s[0] = 'c }", "string 不支持下标赋值").category,
        )
        assertEquals(
            Category.Syntax,
            diagOf("act main -> i32 { break }", "break 只能用在循环里").category,
        )
        assertEquals(
            Category.Type,
            diagOf("struct S[T] { x: i32 } act main -> i32 { return 0 }", "泛型参数 T 未使用").category,
        )
        // 错误诊断的输出格式带类别标签
        val d = diagOf("act main -> i32 { var s = \"ab\" ; s[0] = 'c }", "string 不支持下标赋值")
        assertTrue(d.toString().contains(": 字符: "))
        assertEquals(Severity.Error, d.severity)
    }

}
