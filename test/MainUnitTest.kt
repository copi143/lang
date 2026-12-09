package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * main 允许返回 unit:act main(无注解)与 act main -> unit 两形态合法——
 * ABI 壳(LowToLlvm.emitMainWrapper)调用后固定返回 0;进程出口码是 ABI 语义,
 * 不是源码级隐式 return 0:-> i32 的 main 缺 return 仍拒绝(Check 出口覆盖点名——
 * 函数体恒 Unit,尾表达式不是返回值;此前的 CoreToLow 终结断言兜底已前移)。
 * unit main 里 return 带值被拒(期望 Unit 的既有检查)。
 */
class MainUnitTest : LumosTest() {
    @Test
    // 无返回注解的 act main:自然落尾,照常运行。
    fun bareUnitMain() = this run """
        act main {
            print(1)
        }
    """ expect "1\n"

    @Test
    // 显式 -> unit:return(无值)合法。
    fun explicitUnitMain() = this run """
        act main -> unit {
            print(1)
            return
        }
    """ expect "1\n"

    @Test
    // unit main 里 return 带值:期望 Unit 的既有检查点名。
    fun unitMainReturnValueRejected() {
        val d = this run "act main -> unit { return 1 }" compileDiagnostic "期望"
        assertEquals(Category.Type, d.category)
    }

    @Test
    // 控制:-> i32 的 main 缺 return 仍拒绝(不实现隐式 return 0)——
    // CoreToLow 的块终结检查兜底(现状为内部异常形态)。
    fun i32MainMissingReturnStillRejected() {
        // 拒绝通道已从后端兜底(CoreToLow 未终结断言)前移到 Check 出口覆盖点名——
        // 现在是干净的编译诊断(Result.Compile),不再是泛型异常(Result.Error)。
        val result: Result = this run "act main -> i32 { print(1) }"
        assertTrue(result is Result.Compile, "-> i32 main 缺 return 应被拒绝: ${result.msg}")
        assertTrue(result.exception.message?.contains("显式 return") == true)
    }

    @Test
    // 控制:-> i32 的 main 显式 return 照常。
    fun i32MainUnaffected() = this run """
        act main -> i32 {
            print(1)
            return 0
        }
    """ expect "1\n"

    @Test
    fun testCaseCountGuard() {
        // 用例数核对(见 LumosTest.assertTestCaseCount):新增测试必须同步 +1。
        assertTestCaseCount(6)
    }
}
