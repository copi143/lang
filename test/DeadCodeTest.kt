package lumos

import lumos.shared.diag.Category
import kotlin.test.ExperimentalKotlinTestApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 静态死路与其后的死代码(compile fuzz 首轮即撞出的一族内部错误)。
 *
 * 判据:控制流一旦必然离开(全分支 return 的 if、链闭合的 match、恒真循环、
 * 体内即退出的 run 块、fail 出口),同块其后的语句不可达。此前下降层照常把死代码下降到
 * 不可达块,而 LowCheck 对不可达块间的 temp 使用一律判支配违规;发散类型
 * (never/VoidNever)的值落在带类型的槽位时,占位 i32 还会与槽类型错位。现在:
 * - 下降层:没有路径落到汇合块时立即 unreachable 收尾,同块后续语句不下降;
 *   值块内的语句终结后进入发散吞没态(当前语句余下指令丢弃);
 * - CoreVerifier:发散类型的条件/实参按定型规则(expect 位 ⊥ 全兼容)放行;
 * - LowerCatch:fail 出口之后的同块语句裁掉(绑定已不存在)。
 */
@OptIn(ExperimentalKotlinTestApi::class)
class DeadCodeTest : LumosTest() {

    private val each = """
        fun each(xs: []i32, f: fun(i32) -> i32) -> i32 {
            var s = 0
            var i = 0
            while i < len(xs) {
                s = s + f(xs[i])
                i = i + 1
            }
            return s
        }
    """.trimIndent()

    // ------------------------------------------------------------ 下降层

    @Test
    // 全分支 return 的 if 之后是静态死路:死代码里有跨块使用前面临时值的控制流,
    // 此前是 LowCheck"使用 temp 先于其定义"的支配违规。
    fun deadCodeAfterAllExitIfIsNotLowered() = this run """
        act f(k: i32) -> i32 {
            if k < 1 { return 1 } else { return 2 }
            val x = k + 1
            if x < 5 { print(x) }
            return 0
        }
        act main -> i32 {
            print(f(1))
            return 0
        }
    """ expect "2\n"

    @Test
    // 链闭合的 match(末臂条件恒真)之后同样是死路。
    fun deadCodeAfterClosingMatch() = this run """
        act f(k: i32) -> i32 {
            match k {
                _ => return 4
            }
            val x = k + 1
            if x < 5 { print(x) }
            return 0
        }
        act main -> i32 {
            print(f(1))
            return 0
        }
    """ expect "4\n"

    @Test
    // 条件是字面量 true 的 if:落空边静态不存在,其后是死路。
    fun deadCodeAfterConstantTrueIf() {
        val r = this run """
            act main -> i32 {
                val k = 1
                if true { return 6 }
                val x = k + 1
                if x < 5 { print(x) }
                return 0
            }
        """
        assertTrue(r is LumosTest.Result.Run) { r.msg }
        // 进程以返回值 6 结束、无输出。
        assertEquals(6, r.code) { r.msg }
        assertEquals("", r.output) { r.msg }
    }

    @Test
    // 恒真循环(条件恒真、体内无 break)的出口块没有可达前驱;带 break 时照常可达。
    fun trueLoopExitIsDeadUnlessBroken() {
        val r = this run """
            act f() -> i32 {
                while true { }
                val x = 1 + 1
                if x < 5 { print(x) }
                return 0
            }
            act main -> i32 {
                var n = 0
                outer@ while true {
                    while true {
                        n = n + 1
                        if n > 2 { break@outer }
                    }
                }
                print(n)
                return 0
            }
        """
        // f 未被调用;main 经标签 break 跳出双层恒真循环。
        r expect "3\n"
    }

    @Test
    // 值位 run 块体内即 return:绑定的槽与写回不可达(此前是 Builder"终结符之后
    // 不能再插入指令")。
    fun valueRunBlockThatAlwaysExits() = this run """
        act f() -> i32 {
            val x: i32 = run { return 1 }
            print(x)
            return 0
        }
        act g() -> i32 {
            val y = run { return 2 }
            return 0
        }
        act main -> i32 {
            print(f())
            print(g())
            return 0
        }
    """ expect "1\n2\n"

    @Test
    // 短路右侧是体内即退出的 run 块:右侧块终结后汇合块照常(短路边是它的前驱)。
    fun shortCircuitRightSideThatExits() = this run """
        act f(k: i32) -> i32 {
            val ok = k > 5 && (run { return 5 })
            print(if ok { 1 } else { 0 })
            return k
        }
        act main -> i32 {
            print(f(1))
            print(f(9))
            return 0
        }
    """ expect "0\n1\n5\n"

    // --------------------------------------------- 发散类型的值位(⊥)

    @Test
    // 全分支跳转的 if(类型 VoidNever)落在带类型的槽位:位置不可达,值永不出现。
    fun divergingValueInTypedSlots() = this run """$each
        act f(k: i32) -> i32 {
            val xs: []i32 = if k < 1 { return 1 } else { return 2 }
            var ys: []i32 = #[3]
            ys = if k < 1 { return 3 } else { return 4 }
            val z: f64 = if k < 1 { return 5 } else { return 6 }
            val b: bool = if k < 1 { return 7 } else { return 8 }
            if k < 5 {
                print(each(ys, lambda { *p: i32 -> p }) + (if z > 0.0 { 1 } else { 0 }) + (if b { 1 } else { 0 }))
            }
            return 9
        }
        act main -> i32 {
            print(f(1))
            print(f(0))
            return 0
        }
    """ expect "2\n1\n"

    @Test
    // 发散类型作调用实参与 if/while 条件(Check 的定型规则:expect 位 ⊥ 与任何
    // 期望类型兼容;此前是 CoreVerifier"实参类型不一致"/"条件类型应为 bool")。
    fun divergingValueAsArgumentAndCondition() = this run """$each
        act f(k: i32) -> i32 {
            print(each(if k < 1 { return 10 } else { return 20 }, lambda { *p: i32 -> p }))
            return 1
        }
        act g(k: i32) -> i32 {
            if (if k < 1 { return 30 } else { return 40 }) { print(0) }
            return 2
        }
        act h(k: i32) -> i32 {
            while (if k < 1 { return 50 } else { return 60 }) { print(0) }
            return 3
        }
        act main -> i32 {
            print(f(1))
            print(g(1))
            print(h(1))
            return 0
        }
    """ expect "20\n40\n60\n"

    @Test
    // 无类型的发散绑定再当值使用(FunBodyExitTest 的值位吸收同款,这里槽位类型
    // 不是 i32):死代码不下降,槽类型错位无从发生。
    fun divergingBindingUsedAsValueInDeadCode() = this run """$each
        act f(k: i32) -> i32 {
            val x = if k < 1 { return 1 } else { return 2 }
            print(each(x, lambda { *p: i32 -> p }))
            return 0
        }
        act main -> i32 {
            print(f(1))
            return 0
        }
    """ expect "2\n"

    // ----------------------------------------------------- fail 出口

    @Test
    // 绑定值是 fail:bind 被出口取代,其后对绑定的引用不可达(LowerCatch 裁掉;
    // 此前是 SlotResolve"值名字无可见绑定")。
    fun failBindingThenUseOfTheBinding() = this run """
        fun g(k: i32) -> i32 or string {
            val xs: []i32 = fail "neg"
            return len(xs)
        }
        act main -> i32 {
            print(g(1) or 7)
            return 0
        }
    """ expect "7\n"

    // ------------------------------------------- lambda 尾值是体内即退出的 run 块

    @Test
    // lambda 的尾值是 run 块(体内带语句):ANF 把它绑定成体内临时(非原子),尾只剩名字
    // 引用;块值永不出现,lambda 收尾照常(此前是验证器 core-anf-atomic"lambda 尾表达式
    // 仍是复合表达式")。
    fun lambdaTailRunBlockThatExits() {
        val r = this run """
            act main -> i32 {
                val f = lambda { ->
                    run { -> leave 7 }
                }
                val g = lambda { ->
                    val k = 8
                    run { -> leave k }
                }
                print(f())
                print(g())
                return 0
            }
        """
        assertTrue(r is LumosTest.Result.Run) { r.msg }
        assertEquals("7\n8\n", r.output) { r.msg }
    }
}
