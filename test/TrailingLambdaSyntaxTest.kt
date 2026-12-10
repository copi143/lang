package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 尾随 lambda 的语法位置:后缀运算符——结合优先级高于一切二元运算符,可跟在任意后缀
 * 运算符之后;带参写法以 `*` 起头。控制结构头部的表达式链(if/while/for/match/with)
 * 不含尾随 lambda:花括号静态地绑定到控制结构,lambda 进头部要加括号。
 */
class TrailingLambdaSyntaxTest : LumosTest() {

    private val each = """
        fun each(xs: []i32, f: fun(i32) -> i32) -> i32 { return f(xs[0]) }
        fun k1(f: fun() -> i32) -> i32 { return f() }
    """.trimIndent()

    @Test
    // 结合优先级:先与前面的名字/调用结合成调用,再参与二元运算。
    fun lambdaBindsTighterThanBinaryOperators() = this run """
        fun k1(f: fun() -> i32) -> i32 { return f() }
        act main -> i32 {
            print(2 + k1 { 3 } * 4)
            print((2 + k1 { 3 }) * 4)
            print(10 - k1 { 1 } - k1 { 2 })
            print(-k1 { 4 } + 10)
            print(1 + k1 { 5 } * k1 { 2 })
            return 0
        }
    """ expect "14\n20\n7\n6\n11\n"

    @Test
    // 二元链在文法里压平、由构建器按优先级表左折叠:各层的结合次序与写阶梯时一致。
    fun binaryPrecedenceIsPreserved() = this run """
        act main -> i32 {
            print(1 + 2 * 3)
            print(8 / 2 / 2)
            print(1 + 16 >> 1 + 1)
            print(1 << 1 + 1)
            print(1 <<~ 1)
            print(4 ~>> 1)
            print(1 | 2 ^ 3 & 6)
            print((1 | 2) ^ 3 & 6)
            print(1 + 2 * 3 == 7)
            print(1 < 2 == (3 > 2))
            print(true || false && false)
            print(false && true || true)
            print(5 % 3 * 2)
            return 0
        }
    """ expect "7\n2\n4\n4\n2\n2\n1\n1\n1\n1\n1\n1\n4\n"

    @Test
    // 可跟在任意后缀运算符之后:函数名、调用实参表、下标、成员访问;可带标签前缀。
    fun lambdaMayFollowAnyPostfixOperator() = this run """
        fun k1(f: fun() -> i32) -> i32 { return f() }
        struct Box { f: fun(fun() -> i32) -> i32 }
        act main -> i32 {
            val fs = #[k1, k1]
            val b = Box#{ f: k1 }
            print(k1 { 1 })
            print(k1() { 2 })
            print(fs[1] { 3 })
            print(b.f { 4 })
            print(k1 lbl@ { 5 })
            return 0
        }
    """ expect "1\n2\n3\n4\n5\n"

    @Test
    // 参数表的布局:`*` 是 `{` 之后第一个有效记号,其间的换行与参数表内的换行都随意。
    fun paramListLayoutIsFree() = this run """
        $each
        fun apply2(f: fun(i32, i32) -> i32) -> i32 { return f(1, 2) }
        act main -> i32 {
            print(each(#[1]) { *x: i32 -> x })
            print(each(#[2]) { *x -> x })
            print(each(#[3]) {
                *x: i32 ->
                x
            })
            print(each(#[4]) { *x
                ->
                x
            })
            print(apply2 { *a: i32,
                           b: i32 ->
                a + b
            })
            return 0
        }
    """ expect "1\n2\n3\n4\n3\n"

    @Test
    // lambda 进头部要加括号(括号里是自由表达式):`if (f { … }) > 0 { … }`。
    fun parenthesizedLambdaInHeadExpression() = this run """
        $each
        act main -> i32 {
            if (k1 { 1 }) > 0 { print(100) } else { print(200) }
            while (k1 { 0 }) > 0 { print(0) }
            return 0
        }
    """ expect "100\n"

    @Test
    // 不加括号:头部的花括号绑定到控制结构,`k1` 自己是头部的表达式(函数值不是条件)。
    fun unparenthesizedLambdaInHeadExpressionIsRejected() {
        val d = this run """
            $each
            act main -> i32 {
                if k1 { -> 1 } { print(1) }
                return 0
            }
        """ compileDiagnostic "期望 Bool"
        assertEquals(Category.Type, d.category)
    }

    @Test
    // 块位(控制结构的块、函数体)不接受带参写法——带参 lambda 只跟在后缀运算符之后。
    fun paramLambdaInBlockPositionIsRejected() {
        for (src in listOf(
            "act main -> i32 {\n    if true { *x: i32 -> x }\n    return 0\n}",
            "fun g() { *x: i32 -> x }\nact main -> i32 { return 0 }",
        )) {
            val d = this run src compileDiagnostic "块不接受参数"
            assertEquals(Category.Syntax, d.category)
        }
    }

    @Test
    // 带参必须写 `*`(不写的话 `{ x` 既是参数表的开头又是语句的开头):报点落在箭头/
    // 类型冒号上。
    fun paramListRequiresStar() {
        val d = this run """
            $each
            act main -> i32 {
                print(each(#[1]) { x -> x })
                return 0
            }
        """ compileDiagnostic "mismatched input '->'"
        assertEquals(Category.Syntax, d.category)
        assertEquals(5, d.span.line, d.message)
        assertTrue(d.message.startsWith("mismatched input '->'"), d.message)

        val typed = this run """
            $each
            act main -> i32 {
                print(each(#[1]) { x: i32 -> x })
                return 0
            }
        """ compileDiagnostic "mismatched input ':'"
        assertEquals(5, typed.span.line, typed.message)
    }

    @Test
    // cast 结果、字面量、括号后面跟 lambda:语法放行(后缀运算符,合成零参调用),由类型
    // 检查拒绝。
    fun lambdaAfterCastOrLiteralIsRejectedByTypeCheck() {
        for (callee in listOf("id(1) as i32", "1")) {
            val d = this run """
                fun id(x: i32) -> i32 { return x }
                act main -> i32 {
                    print($callee { 9 })
                    return 0
                }
            """ compileDiagnostic "只能调用函数、函数值或 receiver.f(…)"
            assertEquals(Category.Syntax, d.category, callee)
        }
    }

    @Test
    // 参数表是严格列表:至少一个参数,无尾逗号,之后必须有 `->`。
    fun paramListIsAStrictList() {
        for (lambda in listOf("{ * -> 1 }", "{ *x: i32 }", "{ *x: i32, -> x }")) {
            val r: Result = this run """
                $each
                act main -> i32 {
                    print(each(#[1]) $lambda)
                    return 0
                }
            """
            assertTrue(r is Result.Compile, lambda + " 应被拒绝:" + r.msg)
            assertTrue(
                r.exception.diagnostics.any { it.severity == lumos.shared.diag.Severity.Error && it.category == Category.Syntax },
                lambda,
            )
        }
    }
}
