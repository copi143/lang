package lumos

import kotlin.test.Test

/**
 * true/false 软关键字化(TRUE/FALSE 专词退役):
 * - 表达式位走完整名字解析:内建常量(预导入别名 true/false = %%logic.true/false),
 *   用户同名顶层声明 shadow,引用点由 CoreEval/CoreToLow 直译为字面量;
 * - 模式位恒为 bool 字面量(与 3 是整数字面量拼写同理,值引用不进入模式语法);
 * - %%logic.* 是审计路径,值不进 %% 调用位(与"内建不作值"同律)。
 */
class BuiltinValuesTest : LumosTest() {
    @Test
    // 表达式位:内建常量解析为 bool;def 域与运行期引用都直译字面量。
    fun builtinValuesResolve() = this run """
    def yes() -> bool = true
    fun not(b: bool) -> bool = b == false
    act main() -> i32 {
        val a: bool = true
        val b = false
        print(a == true)
        print(b == false)
        print(yes())
        print(not(a))
        return 0
    }
    """ expect "1\n1\n1\n0\n"

    @Test
    // 用户同名顶层声明 shadow:表达式位的 true 是用户常量,模式位仍是 bool 字面量。
    fun userShadowExpressionsOnly() = this run """
    val true = 7
    act main() -> i32 {
        print(true)
        val flag = false
        print(match flag {
            true => 1
            false => 0
        })
        return 0
    }
    """ expect "7\n0\n"

    @Test
    // 模式位恒为字面量:未 shadow 时 bool 覆盖检查照常(穷尽性不回退)。
    fun patternsStayLiteral() = this run """
    fun flag(b: bool) -> i32 = match b {
        true => 10
        false => 20
    }
    act main() -> i32 {
        print(flag(true))
        print(flag(false))
        return 0
    }
    """ expect "10\n20\n"

    @Test
    // or 模式与守卫中的 true/false 照常;lambda 捕获位是常量引用(无需捕获)。
    fun orPatternsAndLambdas() = this run """
    fun pick(b: bool) -> i32 = match b {
        true | false => 5
    }
    act main() -> i32 {
        val f = lambda { -> true }
        print(pick(f()))
        val n = if true { 3 } else { 9 }
        print(n)
        return 0
    }
    """ expect "5\n3\n"

    @Test
    // 值路径放开:%%logic.* 表达式位可用,直译字面量(与裸名 true/false 同构)。
    fun builtinValuePathWorks() = this run """
    act main() -> i32 {
        val a = %%logic.true
        val b = %%logic.false
        print(if a { 1 } else { 0 })
        print(if b { 1 } else { 0 })
        return 0
    }
    """ expect "1\n0\n"

    @Test
    // shadow 语义:用户同名声明覆盖裸名,%% 路径恒指真身(与类型/函数一致)。
    fun builtinValuePathIgnoresShadow() = this run """
    def true() -> i32 = 7
    act main() -> i32 {
        print(true())
        print(if %%logic.true { 1 } else { 0 })
        return 0
    }
    """ expect "7\n1\n"

    @Test
    // 内建函数不作值(需运行时实体);不存在路径点名。
    fun builtinFuncPathStillNotValue() {
        this compile """
        act main() -> i32 {
            val f = %%text.len
            return 0
        }
        """ compile "%% 路径只在类型位与调用位可用"
        this compile """
        act main() -> i32 {
            val a = %%logic.truthy
            return 0
        }
        """ compile "%% 路径不存在:logic.truthy"
    }
}
