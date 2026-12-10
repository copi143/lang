package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import kotlin.test.assertFailsWith
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 错误处理：T or E 契约、or/fail 的运行结果与编译规则。 */
class ErrorHandlingTest : LumosTest() {
    @Test
    fun errorOrCatch() = this run """
    variant Err {boom}
    fun f(n: i32) -> i32 or Err {
        if n == 0 {
            fail boom
        }
        return n + 1
    }
    act main() -> i32 {
        print(f(0) or -1)
        print(f(2) or -1)
        return 0
    }
    """ expect "-1\n3\n"

    @Test
    fun actMustCatchError() {
        val src = """
            variant Err {boom}
            fun f() -> i32 or Err { fail boom }
            act main() -> i32 {
                print(f())
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("必须用 or 处理错误") })
    }

    @Test
    fun orOnBoolIsError() {
        this run """
        act main() -> i32 {
            val x = true or false
            return 0
        }
        """ compile "or 只能用于 T or E"
    }

    @Test
    fun orBindError() = this run """
    variant Err {boom, other}
    fun f(n: i32) -> i32 or Err {
        if n == 0 { fail boom }
        if n == 1 { fail other }
        return n
    }
    fun code(e: Err) -> i32 {
        return match e {
            boom => -1
            other => -2
        }
    }
    act main -> i32 {
        print(f(2) or code(e))
        print(f(0) or code(e))
        print(f(1) or code(e))
        return 0
    }
    """ expect "2\n-1\n-2\n"

    @Test
    fun orFailPropagates() = this run """
    variant Err {boom, other}
    fun f(n: i32) -> i32 or Err {
        if n == 0 { fail boom }
        return n
    }
    fun g(n: i32) -> i32 or Err {
        val x = f(n) or fail
        return x + 1
    }
    fun rethrow(n: i32) -> i32 or Err {
        val x = f(n) or fail other
        return x
    }
    act main -> i32 {
        print(g(2) or -1)
        print(g(0) or -1)
        print(f(2) or f(3) or -1)
        print(f(0) or f(3) or -1)
        print(f(0) or { -2 })
        print(rethrow(0) or -1)
        return 0
    }
    """ expect "3\n-1\n2\n3\n-2\n-1\n"

    @Test
    fun bareFailMustFollowOr() {
        val src = """
            variant Err {boom}
            fun f() -> i32 or Err { fail }
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("裸 fail") })
    }

    @Test
    fun resultConstructorRequiresContext() {
        val d = this run "act main -> i32 { val r = Result.ok(1) }" compileDiagnostic "Result 构造需要"
        assertEquals(Category.Result, d.category)
    }

    @Test
    // fun 自动失败传播(签名即授权):非消费位 or 值自动 or fail;
    // return 位同样传播;显式 or/or e(隐式绑定) 不受影响。
    fun autoFailPropagatesInFun() = this run """
    variant VmErr { Empty, BadOp }
    fun pop(n: i32) -> i32 or VmErr {
        if n < 0 { fail Empty }
        return n * 2
    }
    fun applyTwice(x: i32) -> i32 or VmErr {
        val y = pop(x)
        val z = pop(y) + 1
        return pop(z)
    }
    fun noReturn() -> i32 or VmErr {
        return pop(-3)
    }
    act main -> i32 {
        print(applyTwice(2) or -1)
        print(noReturn() or -9)
        print(applyTwice(2) or -7)
        return 0
    }
    """ expect "18\n-9\n18\n"

    @Test
    fun autoFailErrMismatchNamed() {
        val d = this run """
        variant A { A1 }
        variant B { B1 }
        fun f() -> i32 or A { fail A1 }
        fun g() -> i32 or B {
            val x = f()
            return x
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ compileDiagnostic "错误类型不匹配"
        assertEquals(Category.Result, d.category)
    }

    @Test
    fun noAutoFailDisablesAutoPropagation() {
        val d = this run """
        variant A { A1 }
        fun f() -> i32 or A { fail A1 }
        @noautofail
        fun g() -> i32 or A {
            val x = f()
            return x
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ compileDiagnostic "@noautofail 已禁用自动失败传播"
        assertEquals(Category.Result, d.category)
    }

    @Test
    fun noAutoFailOnActRejected() {
        val d = this run """
        variant A { A1 }
        @noautofail
        act g() -> i32 or A { fail A1 }
        act main -> i32 { print(g() or -1); return 0 }
        """ compileDiagnostic "@noautofail 仅对 fun 有意义"
        assertEquals(Category.Syntax, d.category)
    }

    @Test
    // act 不享受自动传播:显式 or fail 照常,裸调用点名(维持现行显式纪律)。
    fun actKeepsExplicitPropagation() {
        this run """
        variant A { A1 }
        fun f() -> i32 or A { fail A1 }
        act g() -> i32 or A {
            val x = f() or fail
            return x
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ expect "-1\n"
        this run """
        variant A { A1 }
        fun f() -> i32 or A { fail A1 }
        act g() -> i32 or A {
            val x = f()
            return x
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ compile "必须立即使用 or"
    }

    @Test
    // lambda 边界不穿越:fun 的自动传播不进 lambda 体(显式参数避免期望推断干扰)。
    fun lambdaBoundaryNotCrossed() {
        val d = this run """
        variant A { A1 }
        fun f(n: i32) -> i32 or A { fail A1 }
        fun g() -> i32 or A {
            val h = lambda { *n: i32 -> f(n) }
            return h(1)
        }
        act main -> i32 { print(g() or -1); return 0 }
        """ compileDiagnostic "必须立即使用 or"
        assertEquals(Category.Result, d.category)
    }

    @Test
    // 旧显式绑定 or name => 退役:形状保留,Check 点名迁移。
    fun oldExplicitBindRejected() {
        val d = this run """
        variant Err { boom }
        fun f() -> i32 or Err { fail boom }
        act main -> i32 {
            print(f() or e => -1)
            return 0
        }
        """ compileDiagnostic "已改为隐式 e"
        assertEquals(Category.Result, d.category)
    }

    @Test
    // or 右侧为块:多语句错误处理器,隐式 e 在块作用域可见;块值 = 末语句。
    fun orBlockRightHandSide() = this run """
    variant Err { boom }
    fun code(e: Err) -> i32 {
        if e == boom { return 42 }
        return 0
    }
    fun f(n: i32) -> i32 or Err {
        if n == 0 { fail boom }
        return n
    }
    act main -> i32 {
        print(f(0) or {
            val c = code(e)
            print(c)
            c + 1
        })
        print(f(5) or { 0 })
        return 0
    }
    """ expect "42\n43\n5\n"

    @Test
    // 嵌套 catch 的隐式 e 指最内层:内层遮蔽外层,内层 catch 作用域结束后外层 e 恢复可见。
    fun implicitENestedInnermost() = this run """
    variant E1 { x }
    variant E2 { y }
    fun f() -> i32 or E1 { fail x }
    fun g() -> i32 or E2 { fail y }
    fun tag1(e: E1) -> i32 = 10
    fun tag2(e: E2) -> i32 = 20
    act main -> i32 {
        print(f() or {
            val t = g() or tag2(e)
            tag1(e) + t
        })
        return 0
    }
    """ expect "30\n"

    @Test
    // or fail e 用隐式绑定的 e 替换错误后传播。
    fun orFailReplacesErrorWithImplicitE() = this run """
    variant Err { boom }
    variant Other { oops }
    fun f() -> i32 or Err { fail boom }
    fun g() -> i32 or Other {
        return f() or fail oops
    }
    act main -> i32 {
        print(g() or -1)
        return 0
    }
    """ expect "-1\n"
}
