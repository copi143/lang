package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 裸块拒绝(统一模型):花括号必须绑定到语法结构——函数体/调用尾/if/while/or/match
 * 各就各位,裸 `{ ... }`(值位或语句级)点名拒绝,立即求值块走 run { -> ... }。
 * - `val x = { }` 与语句级裸块:点名(Syntax),体照常检查,节点凝固 Error 防级联
 * - or 右侧块(隐式 e 的作用域)与 match 臂结果块:绑定到结构,豁免
 * - unit 字面量 `()`(bare=false 的既有编码)不受影响
 */
class BareBlockTest : LumosTest() {
    @Test
    // 值位裸块(val 绑定 RHS)被拒绝,消息给出 run 出口。
    fun bareBlockValueRejected() {
        val d = this run "act main -> i32 { val x = { 5 }; return 0 }" compileDiagnostic "花括号必须绑定到语法结构"
        assertEquals(Category.Syntax, d.category)
    }

    @Test
    // 语句级裸块被拒绝(同一门,ExprStmt→primary.block 路径)。
    fun bareBlockStatementRejected() {
        val d = this run "act main -> i32 { { print(1) }; return 0 }" compileDiagnostic "花括号必须绑定到语法结构"
        assertEquals(Category.Syntax, d.category)
    }

    @Test
    // 分组隔层的裸块仍算裸块(只有直达 primary.block 的绑定结构获豁免)。
    fun groupedBareBlockStillRejected() {
        val d = this run "act main -> i32 { val x = ({ 5 }); return 0 }" compileDiagnostic "花括号必须绑定到语法结构"
        assertEquals(Category.Syntax, d.category)
    }

    @Test
    // 绑定结构豁免控制:or 右侧块(隐式 e)与 match 臂结果块不受影响。
    fun boundBlocksExempt() = this run """
        variant Err { boom }
        fun f(n: i32) -> i32 or Err {
            if n == 0 { fail Err.boom }
            return n
        }
        act main -> i32 {
            print(f(0) or { -2 })
            val x = match 1 {
                1 => { 10 }
                _ => 0
            }
            print(x)
            return 0
        }
    """ expect "-2\n10\n"

    @Test
    // unit 字面量 `()` 不受影响(bare=false 的既有编码)。
    fun unitLiteralUnaffected() = this run """
        act main -> i32 {
            val u: unit = ()
            print(1)
            return 0
        }
    """ expect "1\n"

    @Test
    // run 通道是裸块的迁移出口(消息指向的形态可用)。
    fun runIsTheMigrationExit() = this run """
        act main -> i32 {
            val x = run { -> 5 }
            run { -> print(x) }
            return 0
        }
    """ expect "5\n"

    @Test
    fun testCaseCountGuard() {
        // 用例数核对(见 LumosTest.assertTestCaseCount):新增测试必须同步 +1。
        assertTestCaseCount(7)
    }
}
