package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.Severity
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 参数可变性前缀测试：
 * - x / val: 只读副本（默认），BindKind.Val
 * - var: 函数内可重绑定的局部副本，不写回调用方，BindKind.Var
 * - inout: 可读写副本（成功写回/失败回滚），BindKind.Inout
 *
 * 旧前缀 rw 已移除；ro/wo 保留语法位置但 v1 未实现，应报编译错误。
 * def 函数只接受 val 参数；身份类型参数只收 val。
 */
class ParameterPrefixTest : LumosTest() {

    // ---------- inout 参数：写回与回滚 ----------

    @Test
    fun inoutScalarWriteback() = this run """
    fun bump(inout n: i32) {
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
    fun inoutObjectWriteback() = this run """
    struct Point { x: i32, y: i32 }
    fun bump(inout p: Point) -> i32 {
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
    fun inoutFailRollback() = this run """
    struct Point { x: i32, y: i32 }
    variant Err {boom}
    fun bump(inout p: Point) -> i32 or Err {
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

    @Test
    fun inoutRequiresWritableBinding() {
        this run """
        fun bump(inout n: i32) {
            n = n + 1
        }
        act main -> i32 {
            val x = 1
            bump(x)
            return 0
        }
        """ compile "inout 实参必须是可写绑定"
    }

    @Test
    fun inoutParamFunctionValueRejected() {
        this run """
        fun bump(inout n: i32) -> i32 {
            n = n + 1
            return n
        }
        act main -> i32 {
            val f = bump
            return 0
        }
        """ compile "带 inout 参数的函数不能作为函数值"
    }

    @Test
    fun rwPrefixRejected() {
        this run """
        fun bump(rw n: i32) {
            n = n + 1
        }
        act main -> i32 { return 0 }
        """ compile "未知参数前缀 'rw'"
    }

    // ---------- var 参数：局部副本，不写回 ----------

    @Test
    fun varParamScalarLocalCopy() = this run """
    fun bump(var n: i32) -> i32 {
        n = n + 1
        return n
    }
    act main -> i32 {
        var x = 1
        val y = 4
        print(bump(x))
        print(x)
        print(bump(y))
        print(y)
        print(bump(7))
        return 0
    }
    """ expect "2\n1\n5\n4\n8\n"

    @Test
    fun varParamObjectMutationIsolated() = this run """
    struct Point { x: i32, y: i32 }
    fun bump(var p: Point) -> i32 {
        p.x = p.x + 1
        return p.x
    }
    act main -> i32 {
        var p = Point#{ x: 1, y: 2 }
        val q = p
        print(bump(p))
        print(p.x)
        print(q.x)
        return 0
    }
    """ expect "2\n1\n1\n"

    @Test
    fun varParamRebindIsolated() = this run """
    struct Point { x: i32, y: i32 }
    fun reset(var p: Point) -> i32 {
        p = Point#{ x: 10, y: 20 }
        return p.x
    }
    act main -> i32 {
        var p = Point#{ x: 1, y: 2 }
        print(reset(p))
        print(p.x)
        return 0
    }
    """ expect "10\n1\n"

    @Test
    fun varParamFailableFailureIsolated() = this run """
    struct Point { x: i32, y: i32 }
    variant Err {boom}
    fun bump(var p: Point) -> i32 or Err {
        p.x = 9
        fail boom
    }
    act main -> i32 {
        var p = Point#{ x: 1, y: 2 }
        print(bump(p) or 0)
        print(p.x)
        return 0
    }
    """ expect "0\n1\n"

    @Test
    fun varParamCanBePassedToInout() = this run """
    fun inc(inout n: i32) {
        n = n + 1
    }
    fun local(var n: i32) -> i32 {
        inc(n)
        return n
    }
    act main -> i32 {
        print(local(5))
        return 0
    }
    """ expect "6\n"

    @Test
    fun varParamFunctionValueAllowed() = this run """
    fun bump(var n: i32) -> i32 {
        n = n + 1
        return n
    }
    act main -> i32 {
        val f = bump
        print(f(4))
        return 0
    }
    """ expect "5\n"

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
    fun defOnlyAcceptsInoutParam() {
        this run """
        def bump(inout n: i32) -> i32 { return n + 1 }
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

    // ffi 声明按 C ABI 传值:inout 的「槽地址」ABI 是本地函数的约定。此前 Check 放行——
    // 整数参数调用时编译器崩溃(LowCheck: 期望 i32,实际 Ptr),指针参数编译通过,但传给 C 的是
    // 槽地址(atoi(inout s: string) 对 "12" 返回 0)。带体与无体声明同一规则。
    @Test
    fun ffiDeclarationRejectsInoutParam() {
        val decls = listOf(
            "@normal ffi fun abs(inout x: i32) -> i32",
            "@normal ffi fun atoi(inout s: string) -> i32",
            "@normal ffi fun f(inout x: i32) -> i32 { return x + 1 }",
        )
        for (decl in decls) {
            this run "$decl\nact main -> i32 { return 0 }" compile "ffi 声明的参数不能用 inout"
        }
        // 对照:var 前缀按值传入;本地函数的 inout 不受影响。
        this run "@normal ffi fun abs(var x: i32) -> i32\nact main -> i32 { print(abs(-5)) ; return 0 }" expect "5\n"
        this run "fun bump(inout x: i32) -> i32 { x = x + 1 ; return x }\nact main -> i32 { var v = 1 ; print(bump(v)) ; print(v) ; return 0 }" expect "2\n2\n"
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
        fun bump(inout c: Cell) -> i32 { return c.v }
        act main -> i32 { return 0 }
        """ compile "身份类型参数只收 val"
    }

    @Test
    fun identityTypeRejectsVar() {
        this run """
        identity struct Cell { v: i32 }
        fun bump(var c: Cell) -> i32 { return c.v }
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

    // ---------- 无效前缀：当作 val 但报错 ----------

    @Test
    fun unknownPrefixWarns() {
        this run """
        fun bump(foo n: i32) -> i32 { return n }
        act main -> i32 { return 0 }
        """ compile "未知参数前缀 'foo'"
    }
}
