package lumos

import kotlin.test.Test

/** 函数表达式体:`= expr` 严格展开为 `{ return expr }`(AstBuilder 合成，下游零改动)。 */
class ExprBodyTest : LumosTest() {
    @Test
    fun allColorsAndContractImpls() {
        // fun/act/def/契约实现四种声明位全部接受表达式体。
        this run """
        contract Show {
            show(a: Self) -> string
        }
        struct Point { x: i32 y: i32 }
        fun Show.show(a: Point) -> string = "pt"
        fun add(a: i32, b: i32) -> i32 = a + b
        def double(x: i32) -> i32 = x * 2
        fun mainBody() -> i32 = act_helper()
        fun act_helper() -> i32 = 7
        act main() -> i32 {
            val p = Point#{ x: 1, y: 2 }
            print(p.show())
            print(add(1, 2))
            print(double(21))
            print(mainBody())
            return 0
        }
        """ expect "pt\n3\n42\n7\n"
    }

    @Test
    fun exprBodyWithOrReturn() = this run """
    fun make(s: string) -> string or CastErr = s
    act main() -> i32 {
        val v = make("ok") or "fallback"
        print(v)
        return 0
    }
    """ expect "ok\n"

    @Test
    fun exprBodyUnitReturn() = this run """
    fun nop() = ()
    act main() -> i32 {
        val u = nop()
        print("done")
        return 0
    }
    """ expect "done\n"

    @Test
    fun genericFunAndPseudoAdaptation() {
        // 泛型函数表达式体:伪类型/梯子物化照常工作。
        this run """
        fun id[T](x: T) -> T = x
        fun fortyTwo() -> i32 = 42
        act main() -> i32 {
            print(id(5))
            print(id("hey"))
            print(fortyTwo())
            return 0
        }
        """ expect "5\nhey\n42\n"
    }
}
