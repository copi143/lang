package lumos

import kotlin.test.Test

/**
 * 路径敏感的值域细化与 var 自动 val 化（[lumos.sema.ValueFlow]）。
 *
 * 覆盖三类能力与关键可靠性边界：
 * 1. 比较与逻辑条件后的隐式版本收窄（if 早返回、then/else、&& / || / !、break / continue、
 *    变量与字面量双向比较、变量间比较、char / bool / 变体、派生 val 与 lambda 捕获）；
 * 2. var 在无循环直线与分支流里的自动 val 化（未改写、复合赋值链、算术/位运算、分支汇合、
 *    clamp、并行赋值），以及进入循环 / inout 实参 / pin / 未知赋值后的保守失效；
 * 3. 可靠性红线（条件内副作用改写、match 臂/守卫改写、载荷变体的 !=、整数溢出、带 break
 *    的 while、循环体写 for 循环变量、混合宽度比较、无约束取模的负余数）。
 */
class ValueFlowTest : LumosTest() {

    private val decls = """
        variant V {
            m10,
            m11,
        }
        variant Opt {
            none,
            some(i32),
        }
        variant E { bad }
    """

    // ========== 1. 路径敏感的范围细化 ==========

    // 早返回守卫之后与 then 分支内部都按比较结果收窄（val 与形参通用）。
    @Test
    fun guardReturnAndThenBranchNarrowing() {
        this run """
        fun pickVal(c: bool) -> i32 {
            val x = if c { 1 } else { 7 }
            if x < 5 {
                return match x {
                    1 => 10
                }
            }
            return match x {
                7 => 70
            }
        }
        fun pickParam(x: i32) -> i32 {
            if x < 5 { return 0 }
            if x > 7 { return 0 }
            return match x {
                5 => 50
                6 => 60
                7 => 70
            }
        }
        fun literalOnLeft(x: i32) -> i32 {
            if 5 > x { return 0 }
            if 7 < x { return 0 }
            return match x {
                5..8 => x
            }
        }
        act main -> i32 {
            print(pickVal(true))
            print(pickVal(false))
            print(pickParam(3))
            print(pickParam(6))
            print(pickParam(9))
            print(literalOnLeft(7))
            return 0
        }
        """ expect "10\n70\n0\n60\n0\n7\n"
    }

    // 组合条件：|| 早返回、!(a && b) 早返回、相等 || 进 then、!= 排除单点。
    @Test
    fun logicalConditionNarrowing() {
        this run """
        fun orGuard(x: i32) -> i32 {
            if x < 5 || x > 7 { return 0 }
            return match x {
                5 => 50
                6 => 60
                7 => 70
            }
        }
        fun notAndGuard(x: i32) -> i32 {
            if !(x >= 5 && x <= 7) { return 0 }
            return match x {
                5..8 => x * 10
            }
        }
        fun eqOrInsideThen(x: i32) -> i32 {
            if x == 1 || x == 3 {
                return match x {
                    1 => 10
                    3 => 30
                }
            }
            return 0
        }
        fun neGuard(c: bool) -> i32 {
            val x = if c { 1 } else { 7 }
            if x != 1 { return 0 }
            return match x {
                1 => 10
            }
        }
        act main -> i32 {
            print(orGuard(6))
            print(notAndGuard(5))
            print(eqOrInsideThen(3))
            print(neGuard(true))
            print(neGuard(false))
            return 0
        }
        """ expect "60\n50\n30\n10\n0\n"
    }

    // char、bool 与无载荷变体的比较细化；带载荷变体 == 进 then 可收窄、!= 不得排除该成员。
    @Test
    fun charBoolAndVariantConditionNarrowing() {
        this run """
        $decls
        fun pickChar(ch: char) -> i32 {
            if ch < 'a || ch > 'c { return 0 }
            return match ch {
                'a => 1
                'b => 2
                'c => 3
            }
        }
        fun pickBool(b: bool) -> i32 {
            if b {
                return match b {
                    true => 1
                }
            }
            return match b {
                false => 2
            }
        }
        fun pickNotBool(b: bool) -> i32 {
            if !b { return 2 }
            return match b {
                true => 1
            }
        }
        fun pickUnitVariant(v: V) -> i32 {
            if v == V.m10 { return 10 }
            return match v {
                V.m11 => 11
            }
        }
        fun pickOptNone(o: Opt) -> i32 {
            if o == Opt.none { return 0 }
            return match o {
                Opt.some(v) => v
            }
        }
        fun pickOptSomeThen(o: Opt) -> i32 {
            if o == Opt.some(7) {
                return match o {
                    Opt.some(v) => v
                }
            }
            return 0
        }
        act main -> i32 {
            print(pickChar('b))
            print(pickBool(true))
            print(pickBool(false))
            print(pickNotBool(true))
            print(pickUnitVariant(V.m11))
            print(pickOptNone(Opt.some(42)))
            print(pickOptSomeThen(Opt.some(7)))
            return 0
        }
        """ expect "2\n1\n2\n1\n11\n42\n7\n"

        // 可靠性红线：Opt.some 带载荷，o != Opt.some(1) 时 o 仍可能是 Opt.some(2)，不能排除 some。
        this run """
        $decls
        fun badOpt(o: Opt) -> i32 {
            if o == Opt.some(1) { return 0 }
            return match o {
                Opt.none => 1
            }
        }
        act main -> i32 {
            print(badOpt(Opt.some(2)))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 some"
    }

    // 细化后派生的 val 与捕获它的 lambda 继承收窄后的范围；break / continue 也构成不落尾路径。
    @Test
    fun derivedValLambdaCaptureAndLoopContinue() {
        this run """
        fun derived(x: i32) -> i32 {
            if x < 1 || x > 2 { return 0 }
            val y = x
            val f = lambda {
                match x {
                    1 => 10
                    2 => 20
                }
            }
            return f() + match y {
                1 => 1
                2 => 2
            }
        }
        fun sumSmall(xs: [i32]) -> i32 {
            var s = 0
            for x in xs {
                if x < 0 || x > 2 { continue }
                s += match x {
                    0 => 1
                    1 => 2
                    2 => 3
                }
            }
            return s
        }
        act main -> i32 {
            print(derived(2))
            print(sumSmall(#[-1, 0, 1, 2, 9]))
            return 0
        }
        """ expect "22\n6\n"
    }

    // 变量间比较与无 else 但 then 不发散的边界检查。
    @Test
    fun varToVarCompareAndNonExitingThen() {
        this run """
        fun boundedByVar(c: bool, x: i32) -> i32 {
            val hi = if c { 3 } else { 5 }
            if x < 0 || x >= hi { return 0 }
            return match x {
                0..5 => x
            }
        }
        act main -> i32 {
            print(boundedByVar(false, 4))
            print(boundedByVar(true, 4))
            return 0
        }
        """ expect "4\n0\n"

        // 上界可能取到 5，只覆盖 0..3 必须报未覆盖 3..5。
        this run """
        fun badBound(c: bool, x: i32) -> i32 {
            val hi = if c { 3 } else { 5 }
            if x < 0 || x >= hi { return 0 }
            return match x {
                0..3 => x
            }
        }
        act main -> i32 {
            print(badBound(false, 4))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 3..5"

        // then 不发散且无 else：之后仍可能落入 < 5。
        this run """
        act badNonExit(x: i32) -> i32 {
            if x < 5 { print(x) }
            if x > 7 { return 0 }
            return match x {
                5..8 => x
            }
        }
        act main -> i32 {
            print(badNonExit(1))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"
    }

    // ========== 2. var 自动 val 化（直线 / 算术 / 分支 / clamp） ==========

    // 未改写的 var 与无循环算术操作流（var x = 1; x += 1; x *= 2）。
    @Test
    fun varStraightLineAndCompoundArithmetic() {
        this run """
        fun untouched() -> i32 {
            var x = 3
            return match x {
                3 => 30
            }
        }
        fun chain() -> i32 {
            var x = 1
            x += 1
            x *= 2
            return match x {
                4 => 40
            }
        }
        fun moreOps() -> i32 {
            var x = 10
            x -= 3
            x /= 2
            x = -x
            x += 10
            return match x {
                7 => 17
            }
        }
        fun swapTuple() -> i32 {
            var a = 1
            var b = 2
            (a, b) = (b, a)
            return match a {
                2 => match b {
                    1 => 21
                }
            }
        }
        act main -> i32 {
            print(untouched())
            print(chain())
            print(moreOps())
            print(swapTuple())
            return 0
        }
        """ expect "30\n40\n17\n21\n"
    }

    // var 在分支里改写后自动汇合；clamp 惯用形态自动收口到目标区间；var 形参收窄后算术传播。
    @Test
    fun varBranchMergeClampAndParamArithmetic() {
        this run """
        fun branch(c: bool) -> i32 {
            var x = 1
            if c { x += 2 }
            return match x {
                1 => 10
                3 => 30
            }
        }
        fun clamp(x0: i32) -> i32 {
            var x = x0
            if x < 0 { x = 0 }
            if x > 2 { x = 2 }
            return match x {
                0 => 10
                1 => 20
                2 => 30
            }
        }
        fun scaleParam(var x: i32) -> i32 {
            if x < 1 || x > 3 { return 0 }
            x *= 2
            return match x {
                2..7 => x
            }
        }
        act main -> i32 {
            print(branch(true))
            print(branch(false))
            print(clamp(-5))
            print(clamp(1))
            print(clamp(99))
            var p = 3
            print(scaleParam(p))
            return 0
        }
        """ expect "30\n10\n10\n20\n30\n6\n"

        // 分支改写后漏掉其中一个值必须拒绝。
        this run """
        fun badBranch(c: bool) -> i32 {
            var x = 1
            if c { x += 2 }
            return match x {
                1 => 10
            }
        }
        act main -> i32 {
            print(badBranch(true))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 3"
    }

    // ========== 3. match 臂/守卫细化、取模/掩码、for 范围、catch 汇合 ==========

    // match 守卫收窄、非穷尽早返回 match 收窄、模式捕获变量收窄。
    @Test
    fun matchArmGuardAndFallthroughNarrowing() {
        this run """
        $decls
        fun guardNarrow(x: i32) -> i32 {
            return match x {
                n if n >= 0 && n < 3 => match n {
                    0 => 10
                    1 => 20
                    2 => 30
                }
                _ => 0
            }
        }
        fun partialMatchGuard(v: V) -> i32 {
            match v {
                V.m10 => return 10
                _ => ()
            }
            return match v {
                V.m11 => 11
            }
        }
        fun captureRemainder(c: bool) -> i32 {
            val x = if c { 1 } else { 2 }
            return match x {
                1 => 10
                n => match n {
                    2 => 20
                }
            }
        }
        act main -> i32 {
            print(guardNarrow(2))
            print(guardNarrow(9))
            print(partialMatchGuard(V.m11))
            print(captureRemainder(false))
            return 0
        }
        """ expect "30\n0\n11\n20\n"
    }

    // 取模与按位与掩码、for 范围与数组字面量、while 无 break 的退出条件、or 汇合。
    @Test
    fun moduloBitmaskForRangeWhileExitAndCatch() {
        this run """
        $decls
        fun parityNonNeg(x: i32) -> i32 {
            if x < 0 { return 0 }
            return match x % 2 {
                0 => 10
                1 => 20
            }
        }
        fun parityShifted(x: i32) -> i32 {
            // x % 2 的静态区间是 -1..2，加 1 移到 0..3，免兜底全覆盖。
            return match x % 2 + 1 {
                0 => 1
                1 => 2
                2 => 3
            }
        }
        fun mod4(x: i32) -> i32 {
            return match x & 3 {
                0 => 0
                1 => 1
                2 => 2
                3 => 3
            }
        }
        fun forLoops(xs: [i32]) -> i32 {
            var s = 0
            for i in 0..3 {
                s += match i {
                    0 => 1
                    1 => 2
                    2 => 3
                }
            }
            for i in 0..len(xs) {
                s += match i % 2 {
                    0 => 10
                    1 => 20
                }
            }
            for v in #[1, 2] {
                s += match v {
                    1 => 100
                    2 => 200
                }
            }
            return s
        }
        fun whileNoBreak(x0: i32) -> i32 {
            var x = x0
            while x < 5 {
                x += 1
            }
            if x > 7 { return 0 }
            return match x {
                5..8 => x
            }
        }
        fun mayFail(ok: bool) -> i32 or E {
            if !ok { fail E.bad }
            return 1
        }
        fun catchFlow(ok: bool) -> i32 {
            var x = 1
            val _ = mayFail(ok) or {
                x = 2
                0
            }
            return match x {
                1 => 10
                2 => 20
            }
        }
        fun catchExit(ok: bool) -> i32 {
            var x = 1
            val _ = mayFail(ok) or {
                x = 2
                return 99
            }
            return match x {
                1 => 10
            }
        }
        act main -> i32 {
            print(parityNonNeg(5))
            print(parityShifted(-3))
            print(mod4(-1))
            print(forLoops(#[7, 8, 9]))
            print(whileNoBreak(2))
            print(catchFlow(true))
            print(catchFlow(false))
            print(catchExit(true))
            print(catchExit(false))
            return 0
        }
        """ expect "20\n1\n3\n346\n5\n10\n20\n10\n99\n"

        // 无约束 x % 2 可能为 -1，漏掉必须拒绝。
        this run """
        fun badParity(x: i32) -> i32 {
            return match x % 2 {
                0 => 10
                1 => 20
            }
        }
        act main -> i32 {
            print(badParity(-3))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 -1"
    }

    // 循环体未改写的 var 在循环内外均保持值域；循环体改写的 var 必须失效。
    @Test
    fun loopInvariantVarKeptAndLoopMutatedVarInvalidated() {
        this run """
        fun keepInvariant(n: i32) -> i32 {
            var x = 1
            var s = 0
            var i = 0
            while i < n {
                s += match x {
                    1 => 10
                }
                i += 1
            }
            return s + match x {
                1 => 1
            }
        }
        act main -> i32 {
            print(keepInvariant(3))
            return 0
        }
        """ expect "31\n"

        // 循环体后半才改写 x：第二轮迭代时 match 读到的是 2，必须在入循环前就失效。
        this run """
        fun badLoopMutation(n: i32) -> i32 {
            var x = 1
            var s = 0
            var i = 0
            while i < n {
                s += match x {
                    1 => 10
                }
                x = 2
                i += 1
            }
            return s
        }
        act main -> i32 {
            print(badLoopMutation(2))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        // while 含 break 时，循环结束后不能假定条件为假（break 可能在 x < 5 时跳出）。
        this run """
        fun badWhileWithBreak(x0: i32, b: bool) -> i32 {
            var x = x0
            while x < 5 {
                if b { break }
                x += 1
            }
            if x > 7 { return 0 }
            return match x {
                5..8 => x
            }
        }
        act main -> i32 {
            print(badWhileWithBreak(1, true))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        // for 循环体内改写循环变量 i：不得假定 i 仍在 0..3 内。
        this run """
        fun badForMutatesLoopVar() -> i32 {
            var s = 0
            for i in 0..3 {
                s += match i {
                    0 => 1
                    1 => 2
                    2 => 3
                }
                i = -5
            }
            return s
        }
        act main -> i32 {
            print(badForMutatesLoopVar())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"
    }

    // ========== 4. 可靠性红线（inout / pin / 表达式内改写 / 溢出 / 混合宽度） ==========

    // inout 实参（直线 / 循环内 / UFCS / 泛型）与 pin 必须令值域失效。
    @Test
    fun rwArgAndPinInvalidateDomain() {
        this run """
        act bump(inout n: i32) { n = n + 1 }
        act main -> i32 {
            var x = 1
            bump(x)
            print(match x {
                1 => 10
            })
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        this run """
        act bump(inout n: i32) { n = n + 1 }
        act f(n: i32) -> i32 {
            var x = 1
            var i = 0
            while i < n {
                val k = match x {
                    1 => 10
                }
                print(k)
                x.bump()
                i += 1
            }
            return 0
        }
        act main -> i32 {
            print(f(2))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        this run """
        act reset[T](inout a: T, v: T) { a = v }
        act main -> i32 {
            var x = 1
            reset(x, 2)
            print(match x {
                1 => 10
            })
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        this run """
        act main -> i32 {
            var x = 1
            pin x {
                ()
            }
            print(match x {
                1 => 10
            })
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"
    }

    // 表达式求值顺序内的改写：&& 右侧、比较右侧、算术右侧、match 臂/守卫均不得读到错版本。
    @Test
    fun mutationInsideConditionBinaryAndMatchIsSound() {
        // && 右侧把 x 改成了 9，进入 then 时 x 是 9 而非 1。
        this run """
        fun f() -> i32 {
            var x = 1
            if (x == 1 && run { x = 9; true }) {
                return match x {
                    1 => 10
                }
            }
            return 0
        }
        act main -> i32 {
            print(f())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 9"

        // 比较右侧把左侧的 x 改成了 9：比较的是旧值 1，进入 then 时 x 已是 9。
        this run """
        fun f() -> i32 {
            var x = 1
            if (x == run { x = 9; 1 }) {
                return match x {
                    1 => 10
                }
            }
            return 0
        }
        act main -> i32 {
            print(f())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 9"

        // 算术左侧 x 在求值时是 1，右侧把 x 改成 9 后返回 2：和必须是 3 而非 11。
        this run """
        fun okSum() -> i32 {
            var x = 1
            val y = x + run { x = 9; 2 }
            return match y {
                3 => 30
            }
        }
        act main -> i32 {
            print(okSum())
            return 0
        }
        """ expect "30\n"

        this run """
        fun badSum() -> i32 {
            var x = 1
            val y = x + run { x = 9; 2 }
            return match y {
                11 => 110
            }
        }
        act main -> i32 {
            print(badSum())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 3"

        // match 臂体改写 scrutinee 变量不得反过来污染 scrutinee 的覆盖判定。
        this run """
        fun badArmMut() -> i32 {
            var x = 9
            return match x {
                1 => run { x = 1; 10 }
            }
        }
        act main -> i32 {
            print(badArmMut())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 9"

        // match 守卫改写 scrutinee 变量后，后续 `_ => ()` 臂里的 remaining 对应的是旧临时值，不得套到新变量上。
        this run """
        $decls
        fun badGuardMut(p: V) -> i32 {
            var v = p
            match v {
                _ if run { v = V.m10; false } => ()
                V.m10 => return 1
                _ => ()
            }
            return match v {
                V.m11 => 2
            }
        }
        act main -> i32 {
            print(badGuardMut(V.m11))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 m10"
    }

    // 整数溢出、无符号下溢与非保值异号比较：一律保守放弃缩窄。
    @Test
    fun overflowAndMixedSignCompareStayConservative() {
        this run """
        fun badOverflow() -> i32 {
            var x = 2147483647'i32
            x += 1
            return match x {
                2147483647 => 1
            }
        }
        act main -> i32 {
            print(badOverflow())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        this run """
        fun badNegMin() -> i32 {
            var x = -2147483648'i32
            val y = -x
            return match y {
                0 => 1
            }
        }
        act main -> i32 {
            print(badNegMin())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        // u8 下溢回绕到 255：不得继续当成有限值。
        this run """
        fun badU8Underflow() -> i32 {
            var x: u8 = 1
            x -= 2
            return match x {
                0 => 0
                1 => 1
            }
        }
        act main -> i32 { print(badU8Underflow()); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        // i8 溢出（127 + 1 = -128）：保守退回全 i8。
        this run """
        fun badI8Overflow() -> i32 {
            var x: i8 = 127
            x += 1
            return match x {
                127 => 1
            }
        }
        act main -> i32 { print(badI8Overflow()); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        // 同宽异号比较（i32 vs u32）：promoteCompare 提升到 i32 会把 >= 2^31 的 u32 重解释为负数，不得细化。
        this run """
        fun badMixedSign(x: i32, u: u32) -> i32 {
            if u < 5 { return 0 }
            if x < u { return 0 }
            return match x {
                0..10 => x
            }
        }
        act main -> i32 { print(badMixedSign(6, 5)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"

        // 负数与 u64 比较（-1 符号扩展成 u64::MAX，非保值）：不得细化。
        this run """
        fun badNegVsU64(x: u64) -> i32 {
            val m = -1'i32
            if x >= m { return 0 }
            return match x {
                0 => 0
            }
        }
        act main -> i32 { print(badNegVsU64(0)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"
    }

    // ========== 5. 任意宽度有符号 / 无符号整数范围判定 ==========

    // 窄无符号与有符号整数：u2 / u4 / u8 / i8 的全值域覆盖、上界 max+1 范围模式、无符号自动 >= 0、右移与按位非。
    @Test
    fun narrowSignedAndUnsignedIntegerDomains() {
        this run """
        fun onU2(x: u2) -> i32 {
            return match x {
                0 => 0
                1 => 1
                2 => 2
                3 => 3
            }
        }
        fun onU4(x: u4) -> i32 {
            return match x {
                0..8 => 10
                8..16 => 20
            }
        }
        fun splitU8(x: u8) -> i32 {
            // 上界开区间 128..256 合法且精确覆盖 128..=255。
            return match x {
                0..128 => 1
                128..256 => 2
            }
        }
        fun guardU8(x: u8) -> i32 {
            // u8 天然 >= 0，只需拦住上界 >= 3。
            if x >= 3 { return 0 }
            return match x {
                0 => 10
                1 => 20
                2 => 30
            }
        }
        fun modAndShiftU8(x: u8) -> i32 {
            // u8 非负：x % 3 天然是 0..3，x >> 6 天然是 0..4。
            val a = match x % 3 {
                0 => 1
                1 => 2
                2 => 3
            }
            val b = match x >> 6 {
                0 => 10
                1 => 20
                2 => 30
                3 => 40
            }
            return a + b
        }
        fun bitNotU8() -> i32 {
            var x: u8 = 0
            x = !x
            return match x {
                255 => 255
            }
        }
        fun guardI8(x: i8) -> i32 {
            if x < 0 { return -1 }
            return match x {
                0..128 => x as i32
            }
        }
        fun forU8Arr() -> i32 {
            var s = 0
            for v in #[1'u8, 2'u8] {
                s += match v {
                    1 => 10
                    2 => 20
                }
            }
            return s
        }
        act main -> i32 {
            print(onU2(3))
            print(onU4(15))
            print(splitU8(255))
            print(guardU8(2))
            print(modAndShiftU8(200))
            print(bitNotU8())
            print(guardI8(127))
            print(forU8Arr())
            return 0
        }
        """ expect "3\n20\n2\n30\n43\n255\n127\n30\n"

        // u8 字面量与范围模式越界点名（显示实际类型名 u8）。
        this run """
        fun badLit(x: u8) -> i32 {
            return match x {
                256 => 1
                _ => 0
            }
        }
        act main -> i32 { print(badLit(0)); return 0 }
        """ compile "模式字面量 256 超出 u8 值域"

        this run """
        fun badRange(x: u8) -> i32 {
            return match x {
                128..257 => 1
                _ => 0
            }
        }
        act main -> i32 { print(badRange(0)); return 0 }
        """ compile "模式范围端点超出 u8 值域(128..257)"
    }

    // 宽整数：i16 / u16 / u32 / i64 / u64 / i128 / u128 / u256 与大字面量自动判定范围。
    @Test
    fun wideIntegerDomains() {
        this run """
        fun bigI64() -> i32 {
            var x: i64 = 3000000000
            x *= 2
            return match x {
                6000000000 => 60
            }
        }
        fun guardU64(x: u64) -> i32 {
            if x >= 3 { return 0 }
            return match x {
                0 => 1
                1 => 2
                2 => 3
            }
        }
        fun maskU64(x: u64) -> i32 {
            return match x & 3 {
                0 => 10
                1 => 20
                2 => 30
                3 => 40
            }
        }
        fun bigU128(x: u128) -> i32 {
            val k: u128 = 100000000000000000000
            val a = match k {
                100000000000000000000 => 100
            }
            if x > 2 { return a }
            return a + match x {
                0 => 0
                1 => 1
                2 => 2
            }
        }
        fun guardI128(x: i128) -> i32 {
            if x < 10 || x > 12 { return 0 }
            return match x {
                10 => 10
                11 => 11
                12 => 12
            }
        }
        fun wideU256() -> i32 {
            val x: u256 = 2
            return match x {
                2 => 256
            }
        }
        fun crossWidthPreserving(x: i32) -> i32 {
            // i32 vs i64 严格保值：可细化 x。
            if x < 5'i64 || x > 7'i64 { return 0 }
            return match x {
                5..8 => x
            }
        }
        act main -> i32 {
            print(bigI64())
            print(guardU64(2))
            print(maskU64(7))
            print(bigU128(2))
            print(guardI128(11))
            print(wideU256())
            print(crossWidthPreserving(6))
            return 0
        }
        """ expect "60\n3\n40\n102\n11\n256\n6\n"
    }

    // 整数转换（as / to / as?）、struct 子模式宽整数字段与 def 编译期求值。
    @Test
    fun integerCastsStructSubPatternsAndDefEval() {
        this run """
        struct BytePair {
            a: u8,
            b: i64,
        }
        def pickU8(x: u8) -> i32 {
            if x >= 2'u8 { return 9 }
            return match x {
                0 => 10
                1 => 20
            }
        }
        fun widenFromU8(x: u8) -> i32 {
            // u8 as i32 继承 [0, 256)，无需再判 y < 0。
            val y = x as i32
            if y >= 3 { return 0 }
            return match y {
                0 => 1
                1 => 2
                2 => 3
            }
        }
        fun narrowInRange(x: i32) -> i32 {
            if x < 0 || x > 2 { return 0 }
            val b = x to u8
            return match b {
                0 => 10
                1 => 20
                2 => 30
            }
        }
        fun castAsQ(x: i32) -> i32 {
            if x < 0 || x > 2 { return 0 }
            val b = (x as? u8) or { return -1 }
            return match b {
                0 => 100
                1 => 200
                2 => 300
            }
        }
        fun matchStructField(p: BytePair) -> i32 {
            return match p {
                BytePair#{ a: 128..256, b: _ } => 1
                _ => 0
            }
        }
        act main -> i32 {
            print(pickU8(1))
            print(widenFromU8(2))
            print(narrowInRange(2))
            print(castAsQ(1))
            print(matchStructField(BytePair#{ a: 255, b: 0 }))
            print(matchStructField(BytePair#{ a: 10, b: 0 }))
            return 0
        }
        """ expect "20\n3\n30\n200\n1\n0\n"

        // to 发生截断（257 超出 u8 值域）时保守退回全 u8，不得误判穷尽。
        this run """
        fun badTrunc() -> i32 {
            val x: i32 = 257
            val b = x to u8
            return match b {
                1 => 10
            }
        }
        act main -> i32 { print(badTrunc()); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"
    }
}
