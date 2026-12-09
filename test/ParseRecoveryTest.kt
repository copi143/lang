package lumos

import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 解析错误恢复下的诊断:错误恢复产出的残缺树(没有 braceBody 的空 braceBlock
 * 等)必须落为诊断,不能是编译器异常——此前块内声明(嵌套函数/局部类型)在
 * LayoutCheck 空指针崩溃,用户看到的是 Java 堆栈。
 */
class ParseRecoveryTest : LumosTest() {

    @Test
    // 局部函数:首条点名意图(声明不能出现在块内 + lambda 替代写法)。
    fun nestedFunIsDiagnosedWithLambdaHint() {
        val d = this run """
            fun outer(x: i32) -> i32 {
                fun helper(y: i32) -> i32 { return y * 2 }
                return helper(x)
            }
            act main -> i32 { return 0 }
        """ compileDiagnostic "声明不能出现在块内"
        assertEquals(Category.Syntax, d.category)
        assertTrue(d.message.contains("'fun'"), d.message)
        assertTrue(d.message.contains("lambda"), d.message)
    }

    @Test
    // 同一 token 上 ANTLR 连报两种错误(no viable alternative + missing '}'):
    // 块内声明按位置去重,只点名一次。
    fun declInBlockReportedOncePerPosition() {
        val result: Result = this run """
            act main -> i32 {
                if true {
                    def k() -> i32 { return 1 }
                }
                return 0
            }
        """
        assertTrue(result is Result.Compile, result.msg)
        val hits = result.exception.diagnostics.filter { it.message.contains("声明不能出现在块内") }
        assertEquals(1, hits.size, result.exception.diagnostics.toString())
    }

    @Test
    // 各种植入位置(函数体/表达式体函数/lambda 体/if·while 体/else 之后)与
    // 各类声明关键字:全部是诊断,不是编译器异常。
    fun declInEveryBlockPositionIsDiagnosed() {
        val cases = listOf(
            "act main -> i32 {\n    fun helper(y: i32) -> i32 = y * 2\n    return helper(1)\n}" to "'fun'",
            "act main -> i32 {\n    val f = lambda { n: i32 ->\n        fun g() -> i32 { return 1 }\n        n + g()\n    }\n    return 0\n}" to "'fun'",
            "act main -> i32 { while true { fun g() {} } return 0 }" to "'fun'",
            "act main -> i32 {\n    if true { print(1) } else fun g() -> i32 { return 1 }\n    return 0\n}" to "'fun'",
            "act main -> i32 {\n    act g() { print(1) }\n    return 0\n}" to "'act'",
            "act main -> i32 {\n    def k() -> i32 { return 1 }\n    return 0\n}" to "'def'",
            "struct S {\n    v: i32,\n}\nfun f() -> i32 {\n    struct T {}\n    return 0\n}\nact main -> i32 { return 0 }" to "'struct'",
            "act main -> i32 {\n    variant V { a }\n    return 0\n}" to "'variant'",
            "act main -> i32 {\n    use x = \"y.lm\"\n    return 0\n}" to "'use'",
        )
        for ((src, keyword) in cases) {
            val result: Result = this run src
            assertTrue(result is Result.Compile, "块内声明 $keyword 应是诊断而非编译器异常:\n${result.msg}")
            assertTrue(
                result.exception.diagnostics.any { it.message.contains("声明不能出现在块内:$keyword") },
                result.msg,
            )
        }
    }

    @Test
    // 同一缺陷的其它触发面:`if {` 缺条件同样产出空 braceBlock——照常是诊断。
    fun ifWithoutConditionIsDiagnosed() {
        val result: Result = this run "act main -> i32 { if { return 1 } }"
        assertTrue(result is Result.Compile, result.msg)
    }

    @Test
    // LSP 的 lenient 通道:残缺树照常过布局检查与构建(单条声明降级为
    // UnsupportedDecl),不抛异常;块内声明的点名照常发布。
    fun lenientParseSurvivesDeclInBlock() {
        val src = """
            fun outer(x: i32) -> i32 {
                fun helper(y: i32) -> i32 { return y * 2 }
                return helper(x)
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val bag = DiagnosticBag()
        lumos.standard.parse.Parse.parse(src, "test.lm", bag, lenient = true)
        assertTrue(bag.all.any { it.message.contains("声明不能出现在块内") }, bag.all.toString())
    }
}
