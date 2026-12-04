package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diag
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 参数可变性前缀测试：
 * - rw: 可读写副本(成功写回/失败回滚)，BindKind.Inout
 * - var: 可重绑定局部(已有语义)，BindKind.Var
 * - val: 只读副本(默认)，显式书写输出冗余警告，BindKind.Val
 *
 * ro/wo 保留语法位置但 v1 未实现，应报编译错误。
 * def 函数只接受 val 参数。
 * 身份类型参数只收 val。
 */
class ParameterPrefixTest : LumosTest() {

    // ---------- rw 参数：写回与回滚 ----------

    @Test
    fun rwScalarWriteback() = this run """
    fun bump(rw n: i32) {
        n = n + 1
    }
    act main -> i32 {
        var x = 1
        bump(x)
        print(x)
        return 0
    }
    """ expect "2\n"

    @Test
    fun rwObjectWriteback() = this run """
    struct Point { x: i32, y: i32 }
    fun bump(rw p: Point) -> i32 {
        p.x = p.x + 1
        return p.x
    }
    act main -> i32 {
        var p = Point#{ x: 1, y: 2 }
        val n = bump(p)
        print(p.x)
        print(n)
        return 0
    }
    """ expect "2\n2\n"

    @Test
    fun rwFailRollback() = this run """
    struct Point { x: i32, y: i32 }
    variant Err {boom}
    fun bump(rw p: Point) -> i32 or Err {
        p.x = p.x + 1
        fail boom
    }
    act main -> i32 {
        var p = Point#{ x: 1, y: 2 }
        print(bump(p) or 0)
        print(p.x)
        return 0
    }
    """ expect "0\n1\n"

    // ---------- val 参数：只读，修改应报错 ----------

    @Test
    fun valParamCannotRebind() {
        this run """
        fun bump(val n: i32) {
            n = n + 1
        }
        act main -> i32 { return 0 }
        """ compile "val 参数不可重绑定"
    }

    @Test
    fun valPrefixRedundantWarns() {
        val c = Compiler()
        val diagnostics = try {
            c.emitLlvm("""
            fun bump(val n: i32) -> i32 { return n }
            act main -> i32 { return 0 }
            """.trimIndent(), "test.lm")
            c.warnings
        } catch (e: CompileError) {
            e.diagnostics
        }
        val hits = diagnostics.filter { it.message.contains("val 前缀冗余") }
        assertEquals(1, hits.size, diagnostics.joinToString("\n") { it.toString() })
        assertEquals(Severity.Warning, hits[0].severity)
    }

    // ---------- def 只接受 val 参数 ----------

    @Test
    fun defOnlyAcceptsValParam() {
        this run """
        def bump(rw n: i32) -> i32 { return n + 1 }
        act main -> i32 { return 0 }
        """ compile "def 只接受 val 参数"
    }

    @Test
    fun defOnlyAcceptsVarParam() {
        this run """
        def bump(var n: i32) -> i32 { return n + 1 }
        act main -> i32 { return 0 }
        """ compile "def 只接受 val 参数"
    }

    @Test
    fun defAcceptsValParam() = this run """
    def bump(val n: i32) -> i32 { return n + 1 }
    act main -> i32 {
        print(bump(5))
        return 0
    }
    """ expect "6\n"

    // ---------- 身份类型参数只收 val ----------

    @Test
    fun identityTypeOnlyVal() {
        this run """
        identity struct Cell { v: i32 }
        fun bump(rw c: Cell) -> i32 { return c.v }
        act main -> i32 { return 0 }
        """ compile "身份类型参数只收 val"
    }

    @Test
    fun identityTypeAcceptsVal() = this run """
        identity struct Cell { v: i32 }
        fun bump(val c: Cell) -> i32 { return c.v }
        act main -> i32 {
            var c = Cell#{ v: 5 }
            print(bump(c))
            return 0
        }
    """ expect "5\n"

    // ---------- ro/wo 未实现 ----------

    @Test
    fun roPrefixNotImplemented() {
        this run """
        fun bump(ro n: i32) -> i32 { return n }
        act main -> i32 { return 0 }
        """ compile "参数前缀 'ro' 在 v1 中未实现"
    }

    @Test
    fun woPrefixNotImplemented() {
        this run """
        fun bump(wo n: i32) -> i32 { return n }
        act main -> i32 { return 0 }
        """ compile "参数前缀 'wo' 在 v1 中未实现"
    }

    // ---------- var 作为参数前缀仍可用（兼容性） ----------

    @Test
    fun varParamStillWorks() = this run """
    fun bump(var n: i32) {
        n = n + 1
    }
    act main -> i32 {
        var x = 1
        bump(x)
        print(x)
        return 0
    }
    """ expect "2\n"

    // ---------- 无效前缀：当作 val 但报错 ----------

    @Test
    fun unknownPrefixWarns() {
        this run """
        fun bump(foo n: i32) -> i32 { return n }
        act main -> i32 { return 0 }
        """ compile "未知参数前缀 'foo'"
    }
}
