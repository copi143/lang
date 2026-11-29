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
        val f = { -> true }
        print(pick(f()))
        val n = if true { 3 } else { 9 }
        print(n)
        return 0
    }
    """ expect "5\n3\n"

    @Test
    // 值不进 %% 调用位(与内建函数同律):%%logic.true 不是表达式。
    fun builtinPathNotValue() = this compile """
    act main() -> i32 {
        val a = %%logic.true
        return 0
    }
    """ compile "%% 路径只在类型位与调用位可用"
}
