package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * lambda 无箭头形态(D 阶段落地):`->` 从强制哨兵降级为参数哨兵——
 * 空参可省略(`{ ... }`,体同 block 形状,it 隐式参数可用),带参数必须写。
 * 歧义消解:headExpr/freeExpr 双抽象 + postfixOp 尾随 lambda 的 braceAllowed
 * 谓词——if/while/for/match 头部(同一 headExpr)的花括号绑定到控制结构,
 * 括号/实参表等嵌套语境(同一 freeExpr)恢复尾随 lambda("lambda 条件需加括号")。
 */
class LambdaNoArrowTest : LumosTest() {
    @Test
    // 空参无箭头尾随 lambda:体即值,经调用尾部通道。
    fun emptyParamNoArrow() = this run """
        fun apply(f: fun() -> i32) -> i32 { return f() }
        act main -> i32 {
            val r = apply { 42 }
            print(r)
            return 0
        }
    """ expect "42\n"

    @Test
    // it 隐式参数无箭头:经 lambda 内建通道(值位),期望函数类型推导。
    fun implicitItNoArrow() = this run """
        fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }
        act main -> i32 {
            val r = apply(lambda { it * 2 }, 5)
            print(r)
            return 0
        }
    """ expect "10\n"

    @Test
    // `{ -> }` ≡ `{ }` 等价:带箭头空参与无箭头同语义。
    fun arrowEmptyEquivalent() = this run """
        fun apply(f: fun() -> i32) -> i32 { return f() }
        act main -> i32 {
            val a = apply { -> 1 }
            val b = apply { 2 }
            print(a)
            print(b)
            return 0
        }
    """ expect "1\n2\n"

    @Test
    // 头部消解:if/while/for/match 头部的花括号绑定到控制结构(默认解读正确)。
    fun headBraceBindsToControl() = this run """
        act main -> i32 {
            val a = true
            if a { print(1) }
            var i = 0
            while i < 3 { i += 1 }
            print(i)
            for j in 0..2 { print(j) }
            val m = match 1 {
                1 => 10
                _ => 0
            }
            print(m)
            return 0
        }
    """ expect "1\n3\n0\n1\n10\n"

    @Test
    // 括号恢复(freeExpr):lambda 进头部需加括号("lambda 条件需加括号"的声明式实现)。
    fun parenRestoresLambda() = this run """
        fun f(cb: fun() -> i32) -> bool { return cb() > 0 }
        act main -> i32 {
            if (f { 1 }) { print(1) }
            if (f { 0 }) { print(2) }
            return 0
        }
    """ expect "1\n"

    @Test
    // 实参表恢复(freeExpr):argList 内尾随 lambda 在头部语境照常。
    fun argListRestoresLambda() = this run """
        fun f(cb: fun() -> i32) -> bool { return cb() > 0 }
        fun g(x: bool) -> bool { return x }
        act main -> i32 {
            if g(f { 1 }) { print(1) }
            return 0
        }
    """ expect "1\n"

    @Test
    // run 通道兑现搁置条款:run { ... } 无箭头立即可用(处理器本就要求无参数)。
    fun runNoArrow() = this run """
        act main -> i32 {
            run { print(1) }
            val x = run { 5 }
            print(x)
            return 0
        }
    """ expect "1\n5\n"

    @Test
    // 参数哨兵:无箭头带参数被拒绝(-> 分隔参数与体):报在体的收括号处(那里只接受语句/换行)。
    fun paramWithoutArrowRejected() {
        val d = this run "fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }\nact main -> i32 { val r = apply({ x: i32 }, 5); return 0 }" compileDiagnostic "mismatched input '}'"
        assertEquals(Category.Syntax, d.category)
    }

    @Test
    fun testCaseCountGuard() {
        // 用例数核对(见 LumosTest.assertTestCaseCount):新增测试必须同步 +1。
        assertTestCaseCount(9)
    }
}
