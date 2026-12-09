package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 禁止使用门控(SemaType.Void):while/for 的表达式形态产出 Void 标记,
 * 任何形式的使用(绑定/运算/实参/print 等)经 expr() 主分派的门控点名——
 * "循环是语句:只执行,不产出可使用的值"。点名后凝固为 Error,外层传播
 * (括号分组/运算/调用)走 Error 容忍通道:单次点名、零级联。
 * 语句形态(whileStmt/forStmt,语句备选在前恒赢)不受影响,照常执行。
 * 例外:`while true { }`(恒真且体内无 break)永不完成,产出 VoidNever——
 * 值位容忍,按块表达式下降。
 */
class LoopValueTest : LumosTest() {
    @Test
    // val 绑定消费循环值:门控点名(不再是语法错误——拒绝从语法期推后到管线检查)。
    fun bindRejected() {
        val d = this run "act main -> i32 { val x = while true { break }; return 0 }" compileDiagnostic "禁止使用"
        assertEquals(Category.Type, d.category)
    }

    @Test
    // 算术消费(经括号分组传播):单次点名,零级联——分组/二元运算不再追加噪音。
    fun arithmeticRejectedNoCascade() {
        val result: Result = this run "act main -> i32 { val x = 1 + (while true { break }); return 0 }"
        assertTrue(result is Result.Compile)
        val diags = result.exception.diagnostics
        assertEquals(1, diags.size, "门控应单次点名、零级联")
        assertTrue(diags[0].message.contains("禁止使用"))
        assertEquals(Category.Type, diags[0].category)
    }

    @Test
    // 实参消费(print):门控点名,print 的类型检查不级联。
    fun printArgRejected() {
        val d = this run "act main -> i32 { print(while true { break }); return 0 }" compileDiagnostic "禁止使用"
        assertEquals(Category.Type, d.category)
    }

    @Test
    // for 区间迭代的表达式形态:同样产出 Void 被门控。
    fun forRangeRejected() {
        val d = this run "act main -> i32 { val x = for i in 0..3 { print(i) }; return 0 }" compileDiagnostic "禁止使用"
        assertEquals(Category.Type, d.category)
    }

    @Test
    // for 数组迭代的表达式形态:元素绑定/体检查照常,产出 Void 被门控。
    fun forArrayRejected() {
        val d = this run "act main -> i32 { val xs = #[1, 2, 3]; val y = for x in xs { print(x) }; return 0 }" compileDiagnostic "禁止使用"
        assertEquals(Category.Type, d.category)
    }

    @Test
    // 控制测试:while 语句形态(语句备选恒赢)不受影响,照常执行。
    fun whileStatementFormRuns() = this run """
        act main -> i32 {
            var i = 0
            while i < 3 {
                i += 1
            }
            print(i)
            return 0
        }
    """ expect "3\n"

    @Test
    // 控制测试:for 语句形态(区间+数组)照常执行。
    fun forStatementFormRuns() = this run """
        act main -> i32 {
            for j in 0..2 { print(j) }
            for x in #[7, 8] { print(x) }
            return 0
        }
    """ expect "0\n1\n7\n8\n"

    @Test
    // `while true { }` 作值(类型 VoidNever——永不完成):Check 放行,按块表达式
    // 下降(此前是 Desugar 的 void-gate-miss 内部错误)。f 不被调用(调用即不返回),
    // 只断言链接通过。
    fun trueLoopAsValueCompiles() {
        val r = this link """
            fun f() -> i32 {
                val x: []i32 = while true { }
                return len(x)
            }
            act main -> i32 { return 0 }
        """
        assertTrue(r is LumosTest.Result.Run, r.msg)
        assertEquals(0, r.code, r.msg)
    }

    @Test
    fun testCaseCountGuard() {
        // 用例数核对(见 LumosTest.assertTestCaseCount):新增测试必须同步 +1。
        assertTestCaseCount(9)
    }
}
