package lumos

import kotlin.test.Test

/**
 * variant 可能性集合的全链路追踪（[lumos.sema.FunReturnFlow] + [lumos.sema.ValueFlow]）：
 * - 跨函数返回值（前向调用、自递归、互递归、函数内局部 var/循环、带载荷变体、非局部 return）；
 * - T or E / Result 的 ok 与 err 载荷变体集合（fail、or fail、自动失败传播、as Result、match 载荷）；
 * - 循环内改写的 variant 变量（有限构造器集合不动点、while 退出收窄、break/inout/遮蔽可靠性边界）；
 * - val 别名双向同步收窄；
 * - 非身份 struct / 元组字段里的 variant（构造、字段更新、字段比较细化、模式解构；identity struct 绝不追踪）；
 * - 局部 lambda 返回值集合与空 variant（`match e {}`）。
 */
class VariantSetFlowTest : LumosTest() {

    private val decls = """
        variant Color {
            red,
            green,
            blue,
        }
        variant State {
            init,
            mid,
            running,
            done,
        }
        variant Opt {
            none,
            some(i32),
        }
        variant Err {
            notFound,
            io,
            timeout,
        }
        struct Box {
            c: Color,
            n: i32,
        }
        identity struct IBox {
            c: Color,
        }
    """

    // ========== 1. 跨函数返回值集合（前向调用 / 递归 / 局部 var / 载荷变体） ==========

    @Test
    fun crossFunctionForwardAndRecursiveReturnSets() {
        this run """
        $decls
        // 前向调用：warm 声明在 caller 之后，仍能拿到 {red, green}。
        fun caller(c: bool) -> i32 {
            return match warm(c) {
                Color.red => 1
                Color.green => 2
            }
        }
        fun warm(c: bool) -> Color {
            if c { return Color.red }
            return Color.green
        }
        fun countdown(n: i32) -> Color {
            if n <= 0 { return Color.red }
            return countdown(n - 1)
        }
        fun evenCol(n: i32) -> Color {
            if n <= 0 { return Color.red }
            return oddCol(n - 1)
        }
        fun oddCol(n: i32) -> Color {
            if n <= 0 { return Color.green }
            return evenCol(n - 1)
        }
        fun loopCallee(n: i32) -> Color {
            var res = Color.red
            for i in 0..n {
                if i == 1 { res = Color.green }
            }
            return res
        }
        fun alwaysSome(x: i32) -> Opt {
            return Opt.some(x + 1)
        }
        act main -> i32 {
            print(caller(true))
            print(caller(false))
            print(match countdown(3) { Color.red => 10 })
            print(match evenCol(3) { Color.red => 1 Color.green => 2 })
            print(match loopCallee(3) { Color.red => 1 Color.green => 2 })
            print(match alwaysSome(41) { Opt.some(v) => v })
            return 0
        }
        """ expect "1\n2\n10\n2\n2\n42\n"

        // 漏掉 warm 可能返回的 green 必须拒绝。
        this run """
        $decls
        fun warm(c: bool) -> Color {
            if c { return Color.red }
            return Color.green
        }
        fun bad(c: bool) -> i32 {
            return match warm(c) {
                Color.red => 1
            }
        }
        act main -> i32 { print(bad(false)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 green"
    }

    // 可靠性红线：被调函数内嵌套 lambda 的非局部 return 与同名形参（遮蔽变体成员名）均不得漏判。
    @Test
    fun crossFunctionNonLocalReturnAndParamShadowAreSound() {
        this run """
        $decls
        fun apply(f: fun() -> unit) { f() }
        fun sneaky(c: bool) -> Color {
            apply {
                if c { return Color.blue }
            }
            return Color.red
        }
        fun bad(c: bool) -> i32 {
            return match sneaky(c) {
                Color.red => 1
            }
        }
        act main -> i32 { print(bad(true)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 blue"

        // 形参名恰好叫 red（与 Color.red 同名）：不得把 return red 误当成构造器 Color.red。
        this run """
        $decls
        fun passthrough(red: Color) -> Color {
            return red
        }
        fun bad(c: Color) -> i32 {
            return match passthrough(c) {
                Color.red => 1
            }
        }
        act main -> i32 { print(bad(Color.blue)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 green、blue"
    }

    // ========== 2. T or E / Result 的 ok 与 err 变体集合 ==========

    @Test
    fun resultAndOrPayloadVariantSets() {
        this run """
        $decls
        fun get(ok: bool) -> Color or Err {
            if !ok { fail Err.notFound }
            return Color.red
        }
        fun step1(ok: bool) -> i32 or Err {
            if !ok { fail Err.notFound }
            return 1
        }
        fun step2(a: bool, b: bool) -> Color or Err {
            val _ = step1(a) or fail
            if !b { fail Err.io }
            return Color.green
        }
        fun autoChain(a: bool, b: bool) -> Color or Err {
            val c = get(a)
            if !b { fail Err.io }
            return c
        }
        fun alwaysOk() -> Color or Err {
            return Color.red
        }
        fun testDirect(ok: bool) -> i32 {
            val c = get(ok) or {
                return match e {
                    Err.notFound => -1
                }
            }
            return match c {
                Color.red => 10
            }
        }
        fun testAsResult(ok: bool) -> i32 {
            val r = get(ok) as Result
            return match r {
                Result.ok(c) => match c {
                    Color.red => 20
                }
                Result.err(err) => match err {
                    Err.notFound => -2
                }
            }
        }
        fun testMergedResult(c: bool) -> i32 {
            val r: Result[Color, Err] = if c { Result.ok(Color.red) } else { Result.err(Err.io) }
            return match r {
                Result.ok(col) => match col {
                    Color.red => 30
                }
                Result.err(err) => match err {
                    Err.io => -3
                }
            }
        }
        fun testChains(a: bool, b: bool) -> i32 {
            val c1 = step2(a, b) or {
                return match e {
                    Err.notFound => 101
                    Err.io => 102
                }
            }
            val c2 = autoChain(a, b) or {
                return match e {
                    Err.notFound => 201
                    Err.io => 202
                }
            }
            val c3 = match (alwaysOk() as Result) {
                Result.ok(x) => match x {
                    Color.red => 300
                }
            }
            return c3 + match c1 { Color.green => 1 } + match c2 { Color.red => 2 }
        }
        act main -> i32 {
            print(testDirect(true))
            print(testDirect(false))
            print(testAsResult(true))
            print(testAsResult(false))
            print(testMergedResult(true))
            print(testMergedResult(false))
            print(testChains(true, true))
            print(testChains(false, true))
            print(testChains(true, false))
            return 0
        }
        """ expect "10\n-1\n20\n-2\n30\n-3\n303\n101\n102\n"

        // 可靠性红线：自动失败传播从 get 带来的 Err.notFound 不能被漏掉。
        this run """
        $decls
        fun get(ok: bool) -> Color or Err {
            if !ok { fail Err.notFound }
            return Color.red
        }
        fun autoChain(a: bool, b: bool) -> Color or Err {
            val c = get(a)
            if !b { fail Err.io }
            return c
        }
        fun bad(a: bool) -> i32 {
            val _ = autoChain(a, true) or {
                return match e {
                    Err.io => 2
                }
            }
            return 0
        }
        act main -> i32 { print(bad(false)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 notFound"
    }

    // ========== 3. 循环内改写的 variant 变量（有限集不动点） ==========

    @Test
    fun loopMutatedVariantFixedPointAndSoundness() {
        this run """
        $decls
        fun basicLoop(n: i32) -> i32 {
            var s = State.init
            for i in 0..n {
                if i == 1 { s = State.running }
            }
            return match s {
                State.init => 1
                State.running => 2
            }
        }
        fun chainedLoop(n: i32) -> i32 {
            var a = State.init
            var b = State.mid
            var i = 0
            while i < n {
                a = b
                b = State.running
                i += 1
            }
            return match a {
                State.init => 10
                State.mid => 20
                State.running => 30
            }
        }
        fun whileExitNarrows(n: i32) -> i32 {
            var s = State.init
            var i = 0
            while s == State.init {
                i += 1
                if i >= n { s = State.running }
            }
            // 无 break 且循环不变量为 {init, running}，退出条件 s != init 收窄到 {running}。
            return match s {
                State.running => i
            }
        }
        act main -> i32 {
            print(basicLoop(0))
            print(basicLoop(3))
            print(chainedLoop(0))
            print(chainedLoop(1))
            print(chainedLoop(2))
            print(whileExitNarrows(4))
            return 0
        }
        """ expect "1\n2\n10\n20\n30\n4\n"

        // 带 break 时退出条件不成立：s 仍可能是 init，漏掉 init 必须拒绝。
        this run """
        $decls
        fun badBreak(b: bool) -> i32 {
            var s = State.init
            while s == State.init {
                if b { break }
                s = State.running
            }
            return match s {
                State.running => 1
            }
        }
        act main -> i32 { print(badBreak(true)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 init"

        // 循环内经同名形参（running）赋值未知变体：不得把形参误当成 State.running。
        this run """
        $decls
        fun badShadowParam(running: State, n: i32) -> i32 {
            var s = State.init
            for i in 0..n {
                s = running
            }
            return match s {
                State.init => 1
                State.running => 2
            }
        }
        act main -> i32 { print(badShadowParam(State.done, 1)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 mid、done"

        // 循环内经 inout 参数改写：必须保守退回全集。
        this run """
        $decls
        act finish(inout s: State) { s = State.done }
        act badRw(n: i32) -> i32 {
            var s = State.init
            for i in 0..n {
                finish(s)
            }
            return match s {
                State.init => 1
                State.running => 2
            }
        }
        act main -> i32 { print(badRw(1)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 mid、done"
    }

    // ========== 4. val 别名同步收窄 ==========

    @Test
    fun valAliasSynchronizedNarrowing() {
        this run """
        $decls
        fun forward(x: Color) -> i32 {
            val y = x
            val z = y
            if x == Color.red { return 0 }
            return match z {
                Color.green => 1
                Color.blue => 2
            }
        }
        fun backward(x: Color) -> i32 {
            val y = x
            if y == Color.blue { return 0 }
            return match x {
                Color.red => 10
                Color.green => 20
            }
        }
        act main -> i32 {
            print(forward(Color.green))
            print(backward(Color.red))
            return 0
        }
        """ expect "1\n10\n"

        // var 不是不可变别名：改写 y 后与 x 解耦，不得误认为 y 已收窄。
        this run """
        $decls
        fun badVarCopy(x: Color) -> i32 {
            var y = x
            if x == Color.red { return 0 }
            y = Color.red
            return match y {
                Color.green => 1
                Color.blue => 2
            }
        }
        act main -> i32 { print(badVarCopy(Color.green)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 red"
    }

    // ========== 5. 非身份 struct / 元组字段与身份 struct 红线 ==========

    @Test
    fun structAndTupleFieldVariantDomains() {
        this run """
        $decls
        fun fromCtor() -> i32 {
            val b = Box#{ c: Color.red, n: 1 }
            return match b.c {
                Color.red => 10
            }
        }
        fun fieldUpdate(flag: bool) -> i32 {
            var b = Box#{ c: Color.red, n: 1 }
            if flag { b.c = Color.green }
            return match b.c {
                Color.red => 1
                Color.green => 2
            }
        }
        fun fieldCompareNarrow(b: Box) -> i32 {
            if b.c == Color.red { return 0 }
            return match b.c {
                Color.green => 11
                Color.blue => 12
            }
        }
        fun tupleAndPattern() -> i32 {
            val t = (Color.red, Color.green)
            val b = Box#{ c: Color.blue, n: 7 }
            val a = match t.v1 { Color.red => 1 } + match t.v2 { Color.green => 2 }
            val c = match b {
                Box#{ c: col, n: _ } => match col {
                    Color.blue => 30
                }
            }
            return a + c
        }
        act main -> i32 {
            print(fromCtor())
            print(fieldUpdate(false))
            print(fieldUpdate(true))
            print(fieldCompareNarrow(Box#{ c: Color.blue, n: 0 }))
            print(tupleAndPattern())
            return 0
        }
        """ expect "10\n1\n2\n12\n33\n"

        // 可靠性红线：identity struct 是共享引用，字段可经别名被改写，绝不追踪。
        this run """
        $decls
        act poison(b: IBox) { b.c = Color.blue }
        act main -> i32 {
            val b = IBox#{ c: Color.red }
            poison(b)
            print(match b.c {
                Color.red => 1
            })
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 green、blue"

        // 循环内写非身份 struct 字段必须令字段域失效。
        this run """
        $decls
        fun badLoopField(n: i32) -> i32 {
            var b = Box#{ c: Color.red, n: 0 }
            for i in 0..n {
                b.c = Color.blue
            }
            return match b.c {
                Color.red => 1
            }
        }
        act main -> i32 { print(badLoopField(1)); return 0 }
        """ compile "match 表达式需要穷尽:未覆盖 green、blue"
    }

    // ========== 6. 局部 lambda 返回值集合与空 variant ==========

    @Test
    fun localLambdaReturnSetAndEmptyVariant() {
        this run """
        $decls
        variant Empty {}
        fun elim(e: Empty) -> i32 {
            return match e {}
        }
        fun viaLambda(c: bool) -> i32 {
            val f = lambda {
                if c { leave Color.red }
                Color.green
            }
            return match f() {
                Color.red => 10
                Color.green => 20
            }
        }
        act main -> i32 {
            print(viaLambda(true))
            print(viaLambda(false))
            return 0
        }
        """ expect "10\n20\n"
    }
}
