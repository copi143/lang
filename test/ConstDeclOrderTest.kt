package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 顶层常量的声明序:省略类型的顶层 val 按声明序推导类型——引用点仍是占位
 * (类型未回填)的更晚声明/自身常量是前向引用,此前静默携带 Error 类型,拖到
 * CoreVerifier 才以"内部编译错误 [Desugar/core-resolved-type] 函数
 * def.const.A 的返回类型 仍带 Error 类型"现形。
 */
class ConstDeclOrderTest : LumosTest() {

    @Test
    // 前向引用:引用点单条点名(不是内部错误)。
    fun forwardRefToUntypedConstIsDiagnosed() {
        val result: Result = this run """
            val A = B + 1
            val B = 2
            act main -> i32 {
                print(A)
                return 0
            }
        """
        assertTrue(result is Result.Compile, result.msg)
        val hits = result.exception.diagnostics.filter { it.message.contains("常量 B 在引用点尚未声明") }
        assertEquals(1, hits.size, result.exception.diagnostics.toString())
        assertEquals(Category.Name, hits[0].category)
    }

    @Test
    // 自引用:同一通道点名。
    fun selfRefIsDiagnosed() {
        val result: Result = this run "val A = A + 1\nact main -> i32 { print(A) \n return 0 }"
        assertTrue(result is Result.Compile, result.msg)
        assertTrue(
            result.exception.diagnostics.any { it.message.contains("常量 A 在引用点尚未声明") },
            result.msg,
        )
    }

    @Test
    // 不受影响的形态:先声明后引用;引用更晚的**带类型标注**常量(注册期类型
    // 已知,不是占位);带类型标注的常量引用更晚的省略类型常量(初值在全部
    // 推导完成后检查)。
    fun legitConstOrdersStillWork() = this run """
        val B = 2
        val A = B + 1
        val C = D + 10
        val D: i32 = 5
        val E: i32 = F * 2
        val F = 7
        act main -> i32 {
            print(A)
            print(C)
            print(E)
            return 0
        }
    """ expect "3\n15\n14\n"
}
