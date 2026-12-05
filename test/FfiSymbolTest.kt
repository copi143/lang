package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `@symbol("c_name")` 外部符号名覆盖与带体 ffi 的保留语义：
 * - 无注解 ffi:符号名 = 声明名(直译);
 * - `@symbol` 覆盖外部符号名,导入(无体 declare)与导出(带体 define)同一通道,
 *   lumos 层的名字(调用点、名录)不变;
 * - 带体 ffi 函数设定为保留:登记进 llvm.used(消费方在模块外)。
 */
class FfiSymbolTest : LumosTest() {
    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun rejects(src: String, expect: String) {
        val e = kotlin.test.assertFailsWith<CompileError> { ir(src) }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}",
        )
    }

    @Test
    fun bodiedFfiIsExportedAndRetained() {
        val ir = ir(
            """
            @normal ffi fun c_double(x: i32) -> i32 { return x + x }
            act main -> i32 {
                print(c_double(21))
                return 0
            }
            """
        )
        assertTrue(Regex("""define i32 @c_double\(i32""").containsMatchIn(ir), "带体 ffi 应按 C 名 define:\n$ir")
        val used = ir.lineSequence().firstOrNull { it.contains("@llvm.used") }
        assertTrue(used != null && "@c_double" in used, "used 数组应收 @c_double:$used")
    }

    @Test
    fun bodiedFfiRunsEndToEnd() {
        val out = LlvmTestSupport.jitRun(
            """
            @normal ffi fun c_double(x: i32) -> i32 { return x + x }
            act main -> i32 {
                print(c_double(21))
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        assertEquals("42\n", out)
    }

    @Test
    fun symbolRenamesImport() {
        val ir = ir(
            """
            @normal @symbol("c_abs") ffi fun my_abs(x: i32) -> i32
            act main -> i32 { return my_abs(0 - 3) }
            """
        )
        assertTrue("declare i32 @c_abs(i32)" in ir, "声明应用覆盖名:\n$ir")
        assertTrue(Regex("""call i32 @c_abs\(""").containsMatchIn(ir), "调用应指向覆盖名:\n$ir")
        assertTrue("@my_abs" !in ir && "fn_my_abs" !in ir, "lumos 名不应出现在符号面:\n$ir")
    }

    @Test
    fun symbolRenamesExport() {
        val ir = ir(
            """
            @normal @symbol("dbl") ffi fun c_double(x: i32) -> i32 { return x + x }
            act main -> i32 {
                print(c_double(21))
                return 0
            }
            """
        )
        assertTrue(Regex("""define i32 @dbl\(i32""").containsMatchIn(ir), "define 应用覆盖名:\n$ir")
        val used = ir.lineSequence().first { it.contains("@llvm.used") }
        assertTrue("@dbl" in used, "used 应收覆盖名:$used")
    }

    @Test
    fun symbolOnPlainFunRejected() {
        rejects(
            """
            @symbol("foo") fun f() -> i32 { return 1 }
            act main -> i32 { return 0 }
            """,
            "@symbol 只对 ffi 函数有意义",
        )
    }

    @Test
    fun symbolBadIdentifierRejected() {
        rejects(
            """
            @normal @symbol("not c") ffi fun f(x: i32) -> i32
            act main -> i32 { return 0 }
            """,
            "必须是合法 C 标识符",
        )
    }

    @Test
    fun symbolMissingArgRejected() {
        rejects(
            """
            @normal @symbol ffi fun f(x: i32) -> i32
            act main -> i32 { return 0 }
            """,
            "@symbol 需要符号名字符串参数",
        )
    }

    @Test
    fun duplicateSymbolAnnotationRejected() {
        rejects(
            """
            @normal @symbol("a") @symbol("b") ffi fun f(x: i32) -> i32
            act main -> i32 { return 0 }
            """,
            "只能有一个 @symbol",
        )
    }

    @Test
    fun duplicateExternNameRejected() {
        rejects(
            """
            @normal ffi fun foo(x: i32) -> i32
            @normal @symbol("foo") ffi fun bar(x: i32) -> i32
            act main -> i32 { return 0 }
            """,
            "ffi 外部符号 foo 重复",
        )
    }

    @Test
    fun symbolLibcReservedRejected() {
        rejects(
            """
            @normal @symbol("puts") ffi fun my_puts(x: i32) -> i32
            act main -> i32 { return 0 }
            """,
            "libc 保留符号冲突",
        )
    }
}
