package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** --lint <slug>=<level> 的测试快捷构造。 */
private fun lintOf(vararg rules: Pair<String, String>): LintSettings {
    var s = LintSettings()
    for ((slug, level) in rules) {
        s = s.with(slug, LintLevel.valueOf(level.replaceFirstChar { c -> c.uppercaseChar() })) ?: LintSettings()
    }
    return s
}

/**
 * 遮蔽语义与纪律:内层作用域遮蔽外层是词法作用域的正确语义(所有层内层
 * 优先);Core 层曾按名字回查全局函数表投影实参——局部函数值遮蔽同名全局
 * 函数时签名无关,抛 InternalCompilerError(回归锁定)。遮蔽 lint 三条
 * 默认全关,--lint shadow-* 开。
 */
class ShadowTest : LumosTest() {

    @Test
    fun shadowedFunValueParamDoesNotCrash() {
        // 形参 cb(fun()->i32) 遮蔽全局同名函数(签名不同)——间接调用,
        // 不按全局函数投影;两签名共存编译通过。
        val src = """
            fun cb(x: i32) -> i32 { return x + 1 }
            fun f(cb: fun() -> i32) -> i32 { return cb() }
            act main -> i32 { return 0 }
        """.trimIndent()
        val ir = Compiler().emitLlvm(src)
        assertTrue(ir.contains("fn_cb"), "全局函数照常定义")
        assertTrue(ir.contains("fn_f"), "含函数值形参的函数照常定义")
    }

    /** lint 是可调诊断(Warning 级不中止编译):跑完读警告。 */
    private fun warningsOf(src: String, lint: LintSettings): List<Diagnostic> {
        val c = Compiler(lint = lint)
        c.emitLlvm(src)
        return c.warnings
    }

    @Test
    fun shadowLintsOffByDefault() {
        val src = """
            fun helper() -> i32 { return 1 }
            val K: i32 = 5
            fun outer() -> i32 {
                val helper = 2
                if true {
                    val K = 9
                    return K
                }
                return helper
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val ws = warningsOf(src, LintSettings())
        assertEquals(0, ws.count { it.code.orEmpty().startsWith("NAM-00") }, "默认全关:不报遮蔽")
    }

    @Test
    fun shadowLintsReportWhenEnabled() {
        val src = """
            fun helper() -> i32 { return 1 }
            val K: i32 = 5
            fun outer() -> i32 {
                val helper = 2
                if true {
                    val K = 9
                    return K
                }
                return helper
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        // 逐条开关验证分类:helper 遮蔽全局函数(NAM-002)、块内 K 遮蔽全局
        // 常量(NAM-002);换内层遮蔽外层局部的形态验证 NAM-003。
        val global = warningsOf(src, lintOf("shadow-global" to "warning"))
        assertEquals(2, global.count { it.code == "NAM-002" }, "两处遮蔽全局")

        val localSrc = """
            fun outer() -> i32 {
                val v = 1
                if true {
                    val v = 2
                    return v
                }
                return v
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val local = warningsOf(localSrc, lintOf("shadow-local" to "warning"))
        assertEquals(1, local.count { it.code == "NAM-003" }, "块内遮蔽外层局部")

        val builtinSrc = """
            fun outer() -> i32 {
                val print = 3
                return print
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val builtin = warningsOf(builtinSrc, lintOf("shadow-builtin" to "warning"))
        assertEquals(1, builtin.count { it.code == "NAM-001" }, "遮蔽内建名")
    }

    @Test
    fun innerShadowWinsInValueSemantics() {
        // 内层遮蔽外层=同名覆盖:块内读内层值,块外恢复外层值(词法作用域)。
        val src = """
            fun outer() -> i32 {
                val v = 1
                val inner = if true { val v = 2; v * 10 } else { 0 }
                return v + inner
            }
            act main -> i32 { print(outer()); return 0 }
        """.trimIndent()
        val out = runProgram(src)
        assertTrue(out.contains("21"), "块外 v=1 + 块内 v=2*10=20")
        assertFalse(out.contains("12"), "块内绑定不得泄漏到块外(否则 2+10=12)")
    }
}
