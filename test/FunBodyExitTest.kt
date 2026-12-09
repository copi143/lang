package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 函数体恒 Unit:尾表达式不当返回值(其余位置的尾表达式照常是块的值)。
 * - 非 Unit 返回必须保证发散出口(显式 return/fail;循环与缺 else 的 if
 *   不构成出口兜底,与后端能力对齐)——此前的 CoreToLow 未终结断言与
 *   CoreVerifier 伪类型泄漏崩溃,前移为 Check 出口覆盖点名
 * - Unit 函数体的尾表达式按普通语句处理:纯叶子表达式报未使用值(顺带
 *   堵住语句位伪整数泄漏——裸字面量语句此前直达 CoreVerifier 崩溃)
 * - 函数体尾的效果检查(Result 丢弃/调用未使用)照常,只抑制纯叶子
 *   未使用点名(出口覆盖点名已涵盖,保持单条诊断)
 */
class FunBodyExitTest : LumosTest() {
    private fun diagnosticsOf(src: String): List<Diagnostic> {
        val c = Compiler()
        return try {
            c.emitLlvm(src.trimIndent(), "test.lm")
            c.warnings
        } catch (e: CompileError) {
            e.diagnostics
        }
    }

    @Test
    // 尾表达式不当返回值:单条出口覆盖点名(纯叶子未使用点名被抑制)。
    fun tailExprNotReturnValue() {
        val diags = diagnosticsOf("""
            fun f() -> i32 { 42 }
            act main { print(f()) }
        """)
        assertEquals(1, diags.size, "尾表达式应单条点名: $diags")
        assertTrue(diags[0].message.contains("尾表达式不是返回值"), diags.toString())
        assertEquals(Category.Type, diags[0].category)
    }

    @Test
    // 缺 return(尾语句是绑定):出口覆盖点名。
    fun missingReturnRejected() {
        val diags = diagnosticsOf("""
            act f() -> i32 { val x = 1 }
            act main { print(f()) }
        """)
        assertTrue(diags.any { it.message.contains("显式 return") }, diags.toString())
    }

    @Test
    // while true 落尾:循环不构成出口兜底(与后端能力对齐,此前是 CoreToLow 崩溃)。
    fun whileTrueEndRejected() {
        val diags = diagnosticsOf("""
            fun f() -> i32 { while true { return 1 } }
            act main { print(f()) }
        """)
        assertTrue(diags.any { it.message.contains("显式 return") }, diags.toString())
    }

    @Test
    // 缺 else 的 if 不构成出口兜底。
    fun ifWithoutElseEndRejected() {
        val diags = diagnosticsOf("""
            fun f(b: bool) -> i32 { if b { return 1 } }
            act main { print(f(true)) }
        """)
        assertTrue(diags.any { it.message.contains("显式 return") }, diags.toString())
    }

    @Test
    // Unit 函数体尾表达式:按普通语句,纯叶子报未使用值(堵伪整数泄漏)。
    fun unitFunTailLiteralUnused() {
        val diags = diagnosticsOf("act main { 42 }")
        assertEquals(1, diags.size, diags.toString())
        assertTrue(diags[0].message.contains("表达式结果未被使用"), diags.toString())
        assertEquals(Category.Effect, diags[0].category)
    }

    @Test
    // 语句位裸字面量(非尾部)同样点名——泄漏通道与位置无关。
    fun midBodyLiteralUnused() {
        val diags = diagnosticsOf("""
            act main { 42
                print(1) }
        """)
        assertTrue(diags.any { it.message.contains("表达式结果未被使用") }, diags.toString())
    }

    @Test
    // 函数体尾的效果检查不丢:调用未使用照常点名(出口覆盖是另一条)。
    fun tailCallUnusedStillReported() {
        val diags = diagnosticsOf("""
            fun bar() -> i32 { return 1 }
            act main -> i32 { bar() }
        """)
        assertTrue(diags.any { it.message.contains("函数调用结果未被使用") }, diags.toString())
        assertTrue(diags.any { it.message.contains("显式 return") }, diags.toString())
    }

    @Test
    // 双臂 if 发散:合法,不受影响。
    fun ifBothArmsReturnAccepted() = this run """
        fun f(b: bool) -> i32 {
            if b { return 1 } else { return 2 }
        }
        act main -> i32 {
            print(f(true))
            print(f(false))
            return 0
        }
    """ expect "1\n2\n"

    @Test
    // 回归守卫:别处的尾表达式照常是块的值(lambda/if 表达式/run 值化)。
    fun tailExprElsewhereIsValue() = this run """
        fun apply(f: fun() -> i32) -> i32 { return f() }
        act main -> i32 {
            print(apply { 42 })
            val x = if true { 1 } else { 2 }
            print(x)
            val y = run { 7 }
            print(y)
            return 0
        }
    """ expect "42\n1\n7\n"
}
