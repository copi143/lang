package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 统一绑定块(lambda 与 block 的语法合并,统一模型的 parser 侧终点):
 * 花括号的唯一语法形态(braceBlock),全部位置同一种解析,语义由绑定结构决定——
 * - 块位(if/while/for/函数体/or/match 臂)参数哨兵拒绝(braceBlockGate),
 *   容错绑定继续体检查(零"未定义名字"级联)
 * - 空参数哨兵({ -> } ≡ { })是冗余箭头 lint(SYN-004,可调 error|warning|ignore)
 * - 裸块拒绝按形态分情:带参数是 lambda 意图(lambda 内建通道),纯块是 run 意图
 */
class BraceMergeTest {
    private fun diagnosticsOf(src: String, lint: LintSettings = LintSettings()): List<Diagnostic> {
        val c = Compiler(lint)
        return try {
            c.emitLlvm(src.trimIndent(), "test.lm")
            // 警告不抛错:从 Compiler 收集(错误经 CompileError.diagnostics)。
            c.warnings
        } catch (e: CompileError) {
            e.diagnostics
        }
    }

    @Test
    // lambda 位:{ -> } 警告,代码照常运行。
    fun lambdaArrowWarns() {
        val warns = diagnosticsOf("""
            fun apply(f: fun() -> i32) -> i32 { return f() }
            act main -> i32 {
                val a = apply { -> 42 }
                print(a)
                return 0
            }
        """)
        assertTrue(warns.any { it.message.contains("冗余") }, warns.toString())
    }

    @Test
    // 块位:if 块的空参数哨兵同样警告(统一门)。
    fun blockArrowWarns() {
        val warns = diagnosticsOf("""
            act main -> i32 {
                val c = true
                if c { -> print(1) }
                return 0
            }
        """)
        assertTrue(warns.any { it.message.contains("冗余") }, warns.toString())
    }

    @Test
    // run 位:asInlineBlock 透传 hasArrow,run { -> } 经块位门警告。
    fun runArrowWarns() {
        val warns = diagnosticsOf("""
            act main -> i32 {
                run { -> print(1) }
                return 0
            }
        """)
        assertTrue(warns.any { it.message.contains("冗余") }, warns.toString())
    }

    @Test
    // 无箭头无警告;带参数(-> 是必要分隔)无警告。
    fun noArrowNoWarning() {
        val warns = diagnosticsOf("""
            fun apply(f: fun() -> i32, g: fun(i32) -> i32) -> i32 { return f() + g(1) }
            act main -> i32 {
                val a = apply({ 42 }, { it })
                print(a)
                return 0
            }
        """)
        assertTrue(warns.none { it.message.contains("冗余") }, warns.toString())
    }

    @Test
    // 可调 error:{ -> } 升级为编译拒绝。
    fun arrowLevelError() {
        val diags = diagnosticsOf(
            "act main -> i32 { run { -> print(1) } ; return 0 }",
            LintSettings(mapOf("redundant-arrow" to LintLevel.Error)),
        )
        assertTrue(diags.any { it.message.contains("冗余") }, diags.toString())
    }

    @Test
    // 可调 ignore:{ -> } 无警告。
    fun arrowLevelIgnore() {
        val warns = diagnosticsOf(
            "act main -> i32 { run { -> print(1) } ; return 0 }",
            LintSettings(mapOf("redundant-arrow" to LintLevel.Ignore)),
        )
        assertTrue(warns.none { it.message.contains("冗余") }, warns.toString())
    }

    @Test
    // 块位参数拒绝:单条点名,容错绑定让体检查零级联(print(x) 不报未定义)。
    fun blockParamsRejectedNoCascade() {
        val diags = diagnosticsOf("""
            act main -> i32 {
                val c = true
                if c { x: i32 -> print(x) }
                return 0
            }
        """)
        assertEquals(1, diags.size, "参数拒绝应单条点名、零级联: $diags")
        assertTrue(diags[0].message.contains("块不接受参数"))
        assertEquals(Category.Syntax, diags[0].category)
    }

    @Test
    // 函数体参数哨兵拒绝(fnBody 统一走 braceBlockGate)。
    fun funBodyParamsRejected() {
        val diags = diagnosticsOf("fun f() -> i32 { x: i32 -> x }\nact main -> i32 { return 0 }")
        assertTrue(diags.any { it.message.contains("块不接受参数") }, diags.toString())
    }

    @Test
    // 裸块 lambda 意图分情:点名 lambda 内建通道,容错绑定零级联(y + 1 不报未定义)。
    fun bareLambdaIntentNoCascade() {
        val diags = diagnosticsOf("act main -> i32 { val x = { y: i32 -> y + 1 }; return 0 }")
        assertEquals(1, diags.size, "lambda 意图应单条点名、零级联: $diags")
        assertTrue(diags[0].message.contains("只允许出现在调用尾部"))
    }
}
