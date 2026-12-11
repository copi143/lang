package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import lumos.entry.Compiler

/**
 * 循环标签与 continue：
 * - `name@for` / `name@while` 给循环命名；
 * - `break@name` / `continue@name` 跳到指定外层循环；
 * - 无标签 break / continue 仍作用最内层循环；
 * - continue 在 for 里跳 step（递增不会被跳过，不会死循环）；
 * - 嵌套同名标签、未知标签、循环外跳转都报错；
 * - lambda 不是跳转边界：lambda 里的 break/continue 指向词法上最近的循环（哪怕循环在
 *   lambda 外、隔任意层 lambda），具名函数才是硬边界；位置纪律见 LambdaTest。
 */
class LoopLabelTest : LumosTest() {

    @Test
    fun unlabeledContinueInWhile() = this run """
    act main -> i32 {
        var i = 0
        var s = 0
        while i < 5 {
            i = i + 1
            if i == 3 { continue }
            s = s + i
        }
        print(s)
        return 0
    }
    """ expect "12\n" // 1 + 2 + 4 + 5

    @Test
    // 若 continue 跳到 cond 而跳过递增，这里会死循环/结果错误。
    fun continueInForDoesNotSkipStep() = this run """
    act main -> i32 {
        for i in 0..4 {
            if i == 1 { continue }
            print(i)
        }
        return 0
    }
    """ expect "0\n2\n3\n"

    @Test
    // for-in 的索引递增同样在 step：continue 后必须仍能前进。
    fun continueInForInDoesNotSkipIndex() = this run """
    act main -> i32 {
        for ch in "abcd" {
            if ch == 'b { continue }
            print(ch)
        }
        return 0
    }
    """ expect "a\nc\nd\n"

    @Test
    fun breakOutOfOuterFor() = this run """
    act main -> i32 {
        var found = -1
        outer@for i in 0..5 {
            for j in 0..5 {
                if i * j == 6 {
                    found = i * 10 + j
                    break@outer
                }
            }
        }
        print(found)
        return 0
    }
    """ expect "23\n" // i=2, j=3

    @Test
    fun continueOuterFor() = this run """
    act main -> i32 {
        var s = 0
        outer@for i in 0..4 {
            for j in 0..4 {
                if j == 2 { continue@outer }
                s = s + 1
            }
        }
        print(s)
        return 0
    }
    """ expect "8\n" // 每个 i 只有 j=0,1 计数

    @Test
    fun breakOutOfOuterWhile() = this run """
    act main -> i32 {
        var i = 0
        var s = 0
        outer@while i < 5 {
            var j = 0
            while j < 5 {
                if i + j == 4 { break@outer }
                s = s + 1
                j = j + 1
            }
            i = i + 1
        }
        print(i)
        print(s)
        return 0
    }
    """ expect "0\n4\n"

    @Test
    fun continueOuterWhile() = this run """
    act main -> i32 {
        var i = 0
        var s = 0
        outer@while i < 4 {
            i = i + 1
            if i == 2 { continue@outer }
            s = s + i
        }
        print(s)
        return 0
    }
    """ expect "8\n" // 1 + 3 + 4

    @Test
    fun siblingLoopsMayReuseLabel() = this run """
    act main -> i32 {
        var s = 0
        a@for i in 0..2 { s = s + 1 }
        a@for j in 0..3 { s = s + 1 }
        print(s)
        return 0
    }
    """ expect "5\n"

    @Test
    fun duplicateNestedLabelRejected() = this run """
    act main -> i32 {
        outer@for i in 0..2 {
            outer@for j in 0..2 { }
        }
        return 0
    }
    """ compile "标签 outer 已在当前作用域内"

    @Test
    fun unknownLabelRejected() {
        this run "act main -> i32 { break@nope ; return 0 }" compile "找不到可跳转的循环标签 nope"
        this run "act main -> i32 { continue@nope ; return 0 }" compile "找不到可跳转的循环标签 nope"
    }

    @Test
    fun breakContinueOutsideLoopRejected() {
        this run "act main -> i32 { break ; return 0 }" compile "break 只能用在循环里"
        this run "act main -> i32 { continue ; return 0 }" compile "continue 只能用在循环里"
    }

    @Test
    fun jumpInLambdaOutsideAnyLoopRejected() {
        this run "act main -> i32 { val f = lambda { -> break }; return 0 }" compile "break 只能用在循环里"
        this run "act main -> i32 { val f = lambda { -> continue }; return 0 }" compile "continue 只能用在循环里"
    }

    @Test
    fun unknownLabelInsideLambdaRejected() {
        this run """
        act main -> i32 {
            var i = 0
            while i < 1 {
                val f = lambda { -> break@nope }
                i = i + 1
            }
            return 0
        }
        """ compile "找不到可跳转的循环标签 nope"
    }

    @Test
    // 标签表跨 lambda 可见:lambda 里的循环不能与外层（lambda 之外的）循环同名。
    fun labelInsideLambdaCannotShadowOuterLoopLabel() {
        this run """
        act main -> i32 {
            var i = 0
            outer@while i < 1 {
                val f = lambda { -> outer@while true { break } }
                i = i + 1
            }
            return 0
        }
        """ compile "标签 outer 已在当前作用域内"
    }

    // ========== 跨 lambda 的循环跳转 ==========

    @Test
    fun breakAcrossLambdaStopsOuterLoop() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            var i = 0
            while i < 3 {
                i = i + 1
                each(#[1, 0, 2]) { *x ->
                    print(x)
                    if x == 0 { break }
                }
                print(100 + i)
            }
            return 0
        }
        """ expect "1\n0\n" // break 跳出的是 main 的 while（不是 each 的 for）
    }

    @Test
    fun continueAcrossLambdaRestartsOuterLoop() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            var i = 0
            while i < 3 {
                i = i + 1
                val ii = i
                each(#[1, 0, 2]) { *x ->
                    if x == 0 { continue }
                    print(ii * 10 + x)
                }
                print(900 + ii)
            }
            return 0
        }
        """ expect "11\n21\n31\n" // continue 回到 main 的 while 条件：每个 x = 2 与所有 9xx 都被跳过
    }

    @Test
    fun labeledBreakAcrossLambdaExitsOuterLoop() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            outer@while true {
                for k in 0..3 {
                    val kk = k
                    each(#[1, 0]) { *x ->
                        if x == 0 { break@outer }
                        print(kk * 10 + x)
                    }
                }
            }
            print(777)
            return 0
        }
        """ expect "1\n777\n"
    }

    @Test
    fun labeledContinueAcrossLambdaSkipsOuterBody() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            var i = 0
            outer@while i < 2 {
                i = i + 1
                val ii = i
                for k in 0..2 {
                    val kk = k
                    each(#[1, 0]) { *x ->
                        if x == 0 { continue@outer }
                        print(ii * 10 + kk + x)
                    }
                    print(900 + kk)
                }
                print(800 + ii)
            }
            return 0
        }
        """ expect "11\n21\n" // 内层 for 的其余轮次与 900/800 都被跳过
    }

    @Test
    fun breakAcrossTwoLambdaLevels() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act twice(f: act(i32) -> unit) {
            f(1)
            f(2)
        }
        act main -> i32 {
            outer@while true {
                for k in 0..3 {
                    val kk = k
                    twice { *n ->
                        each(#[5, 0]) { *x ->
                            if x == 0 { break@outer }
                            print(kk * 100 + n * 10 + x)
                        }
                    }
                }
            }
            print(777)
            return 0
        }
        """ expect "15\n777\n"
    }

    @Test
    fun continueAcrossThreeLambdaLevels() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act twice(f: act(i32) -> unit) {
            f(1)
            f(2)
        }
        act main -> i32 {
            var i = 0
            while i < 3 {
                i = i + 1
                val ii = i
                each(#[1]) { *a ->
                    twice { *b ->
                        each(#[5, 0]) { *c ->
                            if c == 0 { continue }
                            print(ii * 100 + a * 10 + b + c)
                        }
                    }
                }
                print(7)
            }
            return 0
        }
        """ expect "116\n216\n316\n" // continue 落到最外层 while：twice 的第二次调用与 7 都不发生
    }

    @Test
    // 目标循环在更外层的 lambda 体里:控制帧由该 lambda 持有,内层 lambda 经 env 转发指针。
    fun breakTargetsLoopInsideEnclosingLambda() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act apply3(f: act(i32) -> unit) { f(3) }
        act main -> i32 {
            apply3 { *n ->
                for k in 0..3 {
                    val kk = k
                    each(#[1, 0, 2]) { *x ->
                        if x == 0 { break }
                        print(kk * 10 + n + x)
                    }
                }
                print(500 + n)
            }
            return 0
        }
        """ expect "4\n503\n"
    }

    @Test
    // 发散性:恒真循环被 lambda 里的 break 指向时可以结束,其后的代码可达。
    fun whileTrueTerminatesOnLambdaBreak() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            var i = 0
            while true {
                i = i + 1
                val ii = i
                each(#[0, 9]) { *x ->
                    if ii == 2 { break }
                    print(x)
                }
            }
            print(88)
            return 0
        }
        """ expect "0\n9\n88\n"
    }

    @Test
    // 跨 lambda 的 break/continue 同样受位置纪律约束:回调被保存即拒绝。
    // ( lambda 一旦可以在目标循环结束后被调用,跳转就会落空。)
    fun jumpAcrossEscapingLambdaRejected() {
        this run """
        act keep(cb: act(act(i32) -> unit) -> unit, f: act(i32) -> unit) { cb(f) }
        act just(f: act(i32) -> unit) { f(0) }
        act main -> i32 {
            var i = 0
            while i < 2 {
                i = i + 1
                keep(just) { *x -> if x == 0 { continue } }
            }
            return 0
        }
        """ compile "带跨 lambda break/continue 的 lambda 只能直接传给不会保存该回调的具名函数，或绑定到只被直接调用的局部 val"
    }

    @Test
    // for 里的跨 lambda continue 落到 step:递增照常发生(跳到条件会死循环)。
    fun continueAcrossLambdaInForRunsStep() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            for i in 0..5 {
                val ii = i
                each(#[0]) { *x -> if ii < 3 { continue } }
                print(ii)
            }
            return 0
        }
        """ expect "3\n4\n" // 0..5 上界开:i 取 0..4
    }

    @Test
    // 同一帧里的内外两个循环各持一个控制帧:接力检查由内向外命中各自的循环。
    fun nestedLoopsEachTargetedAcrossLambda() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            var i = 0
            outer@while i < 3 {
                i = i + 1
                val ii = i
                for k in 0..3 {
                    val kk = k
                    each(#[0, 1]) { *x ->
                        if x == 0 {
                            if ii == 3 { break@outer }
                            break
                        }
                        print(ii * 10 + kk)
                    }
                    print(700 + kk)
                }
                print(800 + ii)
            }
            return 0
        }
        """ expect "801\n802\n" // 前两轮跳出内层 for,第三轮从同一回调跳出外层 while
    }

    @Test
    // 一个 lambda 同时指向两个外围循环:两个控制帧指针都经 env 转发。
    fun oneLambdaMayTargetTwoEnclosingLoops() {
        this run """
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            var i = 0
            outer@while i < 3 {
                i = i + 1
                val ii = i
                for k in 0..3 {
                    val kk = k
                    each(#[0, 1]) { *x ->
                        if x == 1 {
                            if ii == 3 { break@outer }
                        } else {
                            if kk == 1 { break }
                            print(ii * 10 + kk)
                        }
                    }
                    print(500 + kk)
                }
                print(800 + ii)
            }
            return 0
        }
        """ expect "10\n500\n801\n20\n500\n802\n30\n"
    }

    @Test
    // 循环帧 id 在 Core 层程序内唯一:用户程序的循环与预导入库的循环不撞号——
    // 否则库里恰好同号的循环会白拿控制帧与接力分支(全程序恰有一个控制帧)。
    fun onlyTargetedLoopGetsControlFrame() {
        val ir = Compiler().emitLlvm(
            """
            act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
            act main -> i32 {
                var i = 0
                while i < 2 {
                    i = i + 1
                    each(#[0]) { *x -> if x == 0 { break } }
                }
                return 0
            }
            """.trimIndent(),
        )
        assertEquals(1, Regex("""%loop\.ctl\d* = alloca""").findAll(ir).count())
    }
}
