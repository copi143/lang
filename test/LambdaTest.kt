package lumos

import lumos.shared.diag.Category
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Lambda、函数值与 leave/非局部 return 的端到端测试。
 *
 * 覆盖：
 * - lambda 的类型推断、颜色推断与捕获快照
 * - 函数值存储、传参、返回、调用与 T or E 契约
 * - leave 的正常退出，以及 return/fail 跳出 lambda 的运行行为
 * - 对不安全位置（存储带非局部 return 的 lambda）的静态拒绝
 * - 尾随 lambda（lambda 的唯一语法位置）与 lambda 内建的值化通道
 */
class LambdaTest : LumosTest() {

    // ========== 基础语法与类型 ==========

    @Test
    fun lambdaNoParamReturnsInt() = this run "act main -> i32 { val f = lambda { -> 1 }; val r = f(); print(r); return 0 }" expect "1\n"

    @Test
    fun lambdaWithParams() = this run "act main -> i32 { val f = lambda { *x: i32, y: i32 -> x + y }; val r = f(3, 4); print(r); return 0 }" expect "7\n"

    @Test
    fun lambdaReturnTypeInferredFromTailExpr() = this run "act main -> i32 { val f = lambda { *x: i32 -> x + 1 }; val r = f(5); print(r); return 0 }" expect "6\n"

    @Test
    fun lambdaReturnTypeInferredFromLeave() = this run """
    act main -> i32 {
        val f = lambda { *x: i32 -> if x > 0 { leave x }; leave 0 }
        print(f(5))
        print(f(0))
        return 0
    }""" expect "5\n0\n"

    // 回归:lambda 返回地址(*T 是指针型的非对象值)且体内有 leave 时,调用点的结果不持引用;
    // 低层检查曾按「指针型结果」把它记成未释放的引用,在非局部退出的传播路径上误报泄漏。
    @Test
    fun lambdaReturningAddressWithLeave() = this run """
    @rawmem act main -> i32 {
        val a: *i32 = 123'i64 bitcast *i32
        val f = lambda { *x: i32 ->
            if x > 0 { leave a }
            a
        }
        print(f(1) bitcast i64)
        return 0
    }
    """ expect "123\n"

    @Test
    fun lambdaReturnTypeUnitWhenNoValue() = this run "act main -> i32 { val f = lambda { *x: i32 -> print(x) }; f(1); return 0 }" expect "1\n"

    @Test
    fun leaveWithoutValueOnlyForUnit() = this run """
    act main -> i32 {
        val f = lambda { *x: i32 -> if x > 0 { leave }; print(x) }
        f(1)
        f(0)
        return 0
    }""" expect "0\n"

    // ========== 颜色 ==========

    @Test
    fun lambdaColorInferredFromBodyPure() = this run "fun higher(f: fun(i32) -> i32) -> i32 { return f(1) }\nact main -> i32 { val r = higher { *x: i32 -> x + 1 }; print(r); return 0 }" expect "2\n"

    @Test
    fun lambdaColorInferredFromBodyEffect() = this run "act higher(f: act(i32) -> i32) -> i32 { return f(1) }\nact main -> i32 { val r = higher { *x: i32 -> print(x)\n x }; print(r); return 0 }" expect "1\n1\n"

    @Test
    fun lambdaCannotBeStoredAsActWhenContextExpectsFun() {
        val d = this run "fun higher(f: fun(i32) -> i32) -> i32 { return f(1) }\nact main -> i32 { val r = higher { *x: i32 -> print(x)\n x }; return 0 }" compileDiagnostic "fun 不能调用 act"
        assertEquals(Category.Effect, d.category)
    }

    @Test
    fun funValueCanBePromotedToActPosition() = this run """
    act take(f: act(i32) -> i32) -> i32 { return f(1) }
    act main -> i32 {
        val f: fun(i32) -> i32 = lambda { *x: i32 -> x + 1 }
        val r = take(f)
        print(r)
        return 0
    }""" expect "2\n"

    // ========== 捕获规则 ==========

    @Test
    fun lambdaCanCaptureVal() = this run "act main -> i32 { val x = 10; val f = lambda { *y: i32 -> x + y }; val r = f(5); print(r); return 0 }" expect "15\n"

    @Test
    fun lambdaCannotCaptureVar() {
        val d = this run "act main -> i32 { var x = 10; val f = lambda { *y: i32 -> x + y }; val r = f(5); print(r); return 0 }" compileDiagnostic "lambda 只能捕获 val 绑定"
        assertEquals(Category.Unimplemented, d.category)
    }

    @Test
    fun lambdaCannotAssignOuterVar() {
        // 赋值目标位曾绕开捕获登记(lookup 不过 scopeIndex)→ CoreToLow
        // "未知赋值目标"ICE。现与读取位同律走 noteCapture,干净点名。
        val d = this run "act main -> i32 { var x = 10; val f = lambda { -> x = 20 }; f(); return 0 }" compileDiagnostic "lambda 只能捕获 val 绑定"
        assertEquals(Category.Unimplemented, d.category)
    }

    @Test
    fun lambdaCannotWriteThroughOuterArray() {
        // 下标/字段接收者位同理(lvalueType 的 NameLValue 也登记捕获)。
        this run "act main -> i32 { var xs = array(2); val f = lambda { -> xs[0] = 9 }; f(); print(xs[0]); return 0 }" compileDiagnostic "lambda 只能捕获 val 绑定"
    }

    @Test
    fun lambdaCapturesIdentityBox() {
        // 身份盒捕获:闭包写穿共享盒(mut 绑定退役后的招牌用例)。
        this run """
        act main -> i32 {
            val n = mut(0)
            val inc = lambda { -> n[] = n[] + 1 }
            inc()
            inc()
            print(n[])
            return 0
        }""" expect "2\n"
    }

    @Test
    fun lambdaCapturedValIsSnapshot() {
        // 捕获会让外层对象变为共享；对 var 别名写字段必须 COW，快照保持为 1。
        this run """
        struct S {x: i32}
        act main -> i32 {
            val s = S#{ x: 1 }
            val f = lambda { -> s.x }
            var t = s
            t.x = 2
            print(f())
            return 0
        }""" expect "1\n"
    }

    @Test
    fun nestedLambdaCapturesAcrossFrames() = this run """
    act main -> i32 {
        val x = 10
        val f = lambda { *y: i32 -> val g = lambda { *z: i32 -> x + y + z }; g(1) }
        print(f(2))
        return 0
    }""" expect "13\n"

    @Test
    fun lambdaCanCaptureFunctionValue() = this run """
    fun add1(x: i32) -> i32 { return x + 1 }
    act main -> i32 {
        val g = add1
        val f = lambda { *x: i32 -> g(x) + 1 }
        print(f(1))
        return 0
    }""" expect "3\n"

    // ========== 函数值使用 ==========

    @Test
    fun lambdaCanBeStoredInVal() = this run "act main -> i32 { val f = lambda { *x: i32 -> x + 1 }; val g = f; val r = g(5); print(r); return 0 }" expect "6\n"

    @Test
    fun lambdaCanBePassedAsArgument() = this run "fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }\nact main -> i32 { val r = apply(lambda { *x: i32 -> x * 2 }, 5); print(r); return 0 }" expect "10\n"

    @Test
    fun lambdaCanBeReturned() = this run "fun maker() -> fun(i32) -> i32 { return lambda { *x: i32 -> x + 1 } }\nact main -> i32 { val f = maker(); val r = f(3); print(r); return 0 }" expect "4\n"

    @Test
    fun returnedLambdaKeepsCaptureAlive() = this run "fun maker(n: i32) -> fun(i32) -> i32 { return lambda { *x: i32 -> n + x } }\nact main -> i32 { val f = maker(5); val r = f(3); print(r); return 0 }" expect "8\n"

    @Test
    fun lambdaCanBeStoredInStructField() = this run """
    struct Holder {f: fun(i32) -> i32}
    act main -> i32 {
        val h = Holder#{ f: lambda { *x: i32 -> x + 1 } }
        val g = h.f
        print(g(4))
        return 0
    }""" expect "5\n"

    @Test
    fun namedFunctionCanBeUsedAsFunctionValue() = this run """
    fun add1(x: i32) -> i32 { return x + 1 }
    fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }
    act main -> i32 {
        val r = apply(add1, 5)
        print(r)
        return 0
    }""" expect "6\n"

    @Test
    fun namedFunctionValueCanBeStoredAndCalled() = this run """
    fun add1(x: i32) -> i32 { return x + 1 }
    act main -> i32 {
        val f = add1
        val r = f(10)
        print(r)
        return 0
    }""" expect "11\n"

    @Test
    fun namedFunctionValueInsideLoweredBranches() = this run """
    fun add1(x: i32) -> i32 { return x + 1 }
    fun add2(x: i32) -> i32 { return x + 2 }
    act main -> i32 {
        val f = if true { add1 } else { add2 }
        val g = match 0 { _ => add2 }
        print(f(4))
        print(g(4))
        return 0
    }""" expect "5\n6\n"

    @Test
    fun multipleNamedFunctionValues() = this run """
    fun add1(x: i32) -> i32 { return x + 1 }
    fun mul2(x: i32) -> i32 { return x * 2 }
    fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }
    act main -> i32 {
        val r1 = apply(add1, 5)
        val r2 = apply(mul2, 5)
        print(r1)
        print(r2)
        return 0
    }""" expect "6\n10\n"

    @Test
    fun functionTypeSyntaxInValDeclaration() = this run """
    act main -> i32 {
        val f: fun(i32) -> i32 = lambda { *x: i32 -> x + 1 }
        val r = f(3)
        print(r)
        return 0
    }""" expect "4\n"

    @Test
    fun functionValueWithTOrEContract() = this run """
    variant Err {bad}
    fun safeDiv(x: i32, y: i32) -> i32 or Err {
        if y == 0 { fail bad }
        return x / y
    }
    act main -> i32 {
        val f = safeDiv
        val r = f(10, 2) or 0
        print(r)
        return 0
    }""" expect "5\n"

    @Test
    fun functionValuesCannotBeCompared() {
        val d = this run "act main -> i32 { val f = lambda { -> 1 }; val g = lambda { -> 2 }; val b = f == g; return 0 }" compileDiagnostic "该类型不能用 == 比较内容"
        assertEquals(Category.Type, d.category)
    }

    @Test
    fun lambdaCalledImmediatelyReturnsValue() = this run "act main -> i32 { val r = lambda { -> 1 }(); print(r); return 0 }" expect "1\n"

    @Test
    fun immediateLambdaCallWithCaptureAndParams() = this run """
    act main -> i32 {
        val k = 10
        print(lambda { *x: i32 -> x + k }(5))
        print(lambda { *x: i32, y: i32 -> x * y }(3, 4))
        print(lambda { -> lambda { *z: i32 -> z * 2 } }()(7))
        return 0
    }
    """ expect "15\n12\n14\n"

    @Test
    fun functionValueFieldCallSupportsRebindAndCow() = this run """
    struct Box {f: fun (i32) -> i32, n: i32}
    fun call(b: Box, x: i32) -> i32 { return b.f(x) }
    act main -> i32 {
        val k = 5
        val b = Box#{ f: lambda { *y: i32 -> y + k }, n: 1 }
        print(b.f(3))
        var c = b
        c.f = lambda { *y: i32 -> y * k }
        print(c.f(3))
        print(b.f(3))
        print(call(b, 10))
        print(call(c, 10))
        return 0
    }
    """ expect "8\n15\n8\n15\n50\n"

    @Test
    fun callingNonFunctionFieldIsRejected() = this run """
    struct Box {n: i32}
    act main -> i32 { val b = Box#{ n: 1 }; print(b.n(3)); return 0 }
    """ compile "n 不是函数"

    @Test
    fun nonLocalExitLambdaCannotBeCalledImmediately() {
        val d = this run "act main -> i32 { lambda { -> return 5 }(); return 0 }" compileDiagnostic "带非局部 return/fail 的 lambda"
        assertEquals(Category.Unimplemented, d.category)
    }

    // ========== leave ==========

    @Test
    fun leaveOnlyExitsLambda() = this run """
    fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }
    act main -> i32 {
        val f = lambda { *x: i32 -> if x > 0 { leave x }; 0 }
        print(apply(f, 7))
        print(f(0))
        return 0
    }""" expect "7\n0\n"

    @Test
    fun leaveOutsideLambdaRejected() {
        val d = this run "act main -> i32 { leave 1 }" compileDiagnostic "leave 只能用在 lambda 里"
        assertEquals(Category.Syntax, d.category)
    }

    // ========== 非局部 return / fail ==========

    @Test
    fun returnInLambdaTargetsEnclosingFunction() = this run """
    act forEach(xs: [i32], f: act(i32) -> unit) -> unit {
        var i = 0
        val n = len(xs)
        while i < n { f(xs[i])
     i = i + 1 }
    }
    variant Err {not_found}
    act seek(xs: [i32], want: i32) -> i32 or Err {
        forEach(xs) { *n: i32 -> if n == want { return n } }
        fail not_found
    }
    act main -> i32 {
        var xs = array(3)
        xs[0] = 1
        xs[1] = 2
        xs[2] = 3
        print(seek(xs, 2) or -1)
        print(seek(xs, 9) or -1)
        return 0
    }""" expect "2\n-1\n"

    @Test
    fun failInLambdaTargetsEnclosingFunction() = this run """
    act forEach(xs: [i32], f: act(i32) -> unit) -> unit {
        var i = 0
        val n = len(xs)
        while i < n { f(xs[i])
     i = i + 1 }
    }
    variant Err {bad}
    act check(xs: [i32]) -> i32 or Err {
        forEach(xs) { *n: i32 -> if n < 0 { fail bad } }
        return 0
    }
    act main -> i32 {
        var xs = array(3)
        xs[0] = -1
        xs[1] = 2
        xs[2] = 3
        print(check(xs) or -1)
        return 0
    }""" expect "-1\n"

    @Test
    fun nonLocalReturnPropagatesThroughNestedLambdas() = this run """
    act forEach(xs: [i32], f: act(i32) -> unit) -> unit {
        var i = 0
        val n = len(xs)
        while i < n { f(xs[i])
     i = i + 1 }
    }
    act once(f: act() -> unit) -> unit { f() }
    variant Err {not_found}
    act seek(xs: [i32], want: i32) -> i32 or Err {
        once { -> forEach(xs) { *n: i32 -> if n == want { return n } } }
        fail not_found
    }
    act main -> i32 {
        var xs = array(3)
        xs[0] = 1
        xs[1] = 2
        xs[2] = 3
        print(seek(xs, 2) or -1)
        print(seek(xs, 9) or -1)
        return 0
    }""" expect "2\n-1\n"

    // 局部 val 的 lambda 只要在绑定所在帧被直接调用,目标帧必然存活:非局部 return 合法。
    @Test
    fun localValLambdaWithNonLocalReturnCanBeCalled() {
        this run """
        act pick() -> i32 {
            val f = lambda { *x: i32 -> return x }
            f(41)
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ expect "41\n"
    }

    @Test
    fun localValLambdaWithNonLocalReturnRejectedWhenPassedAway() {
        val d = this run """
        act keep(cb: act(act(i32) -> unit) -> unit, f: act(i32) -> unit) { cb(f) }
        act just(f: act(i32) -> unit) { f(0) }
        act main -> i32 {
            val f = lambda { *x: i32 -> return x }
            keep(just, f)
            return 0
        }
        """ compileDiagnostic "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数，或绑定到只被直接调用的局部 val"
        assertEquals(Category.Unimplemented, d.category)
        this run """
        act keep(cb: act(act(i32) -> unit) -> unit, f: act(i32) -> unit) { cb(f) }
        act just(f: act(i32) -> unit) { f(0) }
        act main -> i32 {
            val f = lambda { *x: i32 -> return x }
            keep(just, f)
            return 0
        }
        """ compile "绑定到局部 val f 的 lambda 带非局部 return/fail：这个名字只能被直接调用"
    }

    // ========== 局部 val 的位置纪律(只被直接调用) ==========

    // 绑定到局部 val 的 lambda 可在绑定所在帧直接调用,也可在同样不会逃逸的嵌套 lambda 里调用。
    @Test
    fun localValLambdaMayJumpOutOfEnclosingLoop() {
        this run """
        act each(xs: [i32], f: act(i32) -> unit) { for x in xs { f(x) } }
        act main -> i32 {
            var i = 0
            while i < 3 {
                i = i + 1
                val stop = lambda { *x: i32 -> if x == 0 { break } }
                each(#[1, 0, 2]) { *x ->
                    print(x)
                    stop(x)
                }
                print(100 + i)
            }
            return 0
        }
        """ expect "1\n0\n"
    }

    // 两个局部 val 串成链:go 在同帧直接调用,stop 只在 go 的 lambda 里直接调用——逐层判定。
    @Test
    fun localValLambdaChainMayJump() {
        this run """
        act main -> i32 {
            var i = 0
            while i < 3 {
                i = i + 1
                val stop = lambda { *x: i32 ->
                    print(x)
                    if x == 0 { break }
                }
                val go = lambda { -> stop(0) }
                go()
                print(100 + i)
            }
            return 0
        }
        """ expect "0\n"
    }

    // 目标循环在更外层的 lambda 体里时,那个外层 lambda 自己可以逃逸(循环帧随它存活)。
    @Test
    fun storedLambdaLoopCallbackMayJump() {
        this run """
        act each(xs: [i32], f: act(i32) -> unit) { for x in xs { f(x) } }
        act keep(cb: act(act() -> unit) -> unit, g: act() -> unit) { cb(g) }
        act run0(g: act() -> unit) { g() }
        act main -> i32 {
            keep(run0) { ->
                for k in 0..2 {
                    val kk = k
                    each(#[9, 0, 7]) { *x ->
                        if x == 0 && kk == 1 { break }
                        print(x)
                    }
                    print(100 + kk)
                }
                print(99)
            }
            return 0
        }
        """ expect "9\n0\n7\n100\n9\n99\n" // k = 0 不跳(9 0 7 100),k = 1 的 x = 0 跳出 for,处理器继续到 99
    }

    // run { } 是内联块(与外层同帧):不构成 lambda 链层,里面的回调仍可非局部 return。
    @Test
    fun runBlockIsTransparentForPositionCheck() {
        this run """
        act each(xs: [i32], f: act(i32) -> unit) { for x in xs { f(x) } }
        act pick() -> i32 {
            print(1)
            run {
                each(#[2, 0]) { *x ->
                    if x == 0 { return 5 }
                    print(x)
                }
            }
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ expect "1\n2\n5\n"
    }

    // 名字被传走:lambda 可能在目标循环结束后被调用——拒绝,并点名那处使用。
    @Test
    fun localValJumpLambdaRejectedWhenPassedAway() {
        val src = """
        act keep(cb: act(act(i32) -> unit) -> unit, f: act(i32) -> unit) { cb(f) }
        act just(f: act(i32) -> unit) { f(0) }
        act main -> i32 {
            var i = 0
            while i < 2 {
                i = i + 1
                val stop = lambda { *x: i32 -> if x == 0 { break } }
                keep(just, stop)
            }
            return 0
        }"""
        val d = this run src compileDiagnostic "带跨 lambda break/continue 的 lambda 只能直接传给不会保存该回调的具名函数，或绑定到只被直接调用的局部 val"
        assertEquals(Category.Unimplemented, d.category)
        this run src compile "绑定到局部 val stop 的 lambda 带跨 lambda break/continue：这个名字只能被直接调用"
    }

    // 绑定到 var 不算安全位置:变量可被改写,不满足「只被直接调用」。
    @Test
    fun varBoundJumpLambdaRejected() {
        this run """
        act main -> i32 {
            var i = 0
            while i < 2 {
                i = i + 1
                var f: act(i32) -> unit = lambda { *x: i32 -> if x == 0 { break } }
                f(0)
            }
            return 0
        }
        """ compile "带跨 lambda break/continue 的 lambda 只能直接传给不会保存该回调的具名函数，或绑定到只被直接调用的局部 val"
    }

    @Test
    fun localValJumpLambdaRejectedWhenAliased() {
        this run """
        act main -> i32 {
            var i = 0
            while i < 2 {
                i = i + 1
                val stop = lambda { *x: i32 -> if x == 0 { break } }
                val alias = stop
                alias(0)
            }
            return 0
        }
        """ compile "绑定到局部 val stop 的 lambda 带跨 lambda break/continue：这个名字只能被直接调用"
    }

    // 直接调用发生在一个会逃逸的嵌套 lambda 里:那次调用可能在目标循环结束后才发生。
    @Test
    fun localValJumpLambdaRejectedWhenCalledInsideEscapingLambda() {
        this run """
        act keep(cb: act(act() -> unit) -> unit, g: act() -> unit) { cb(g) }
        act run0(g: act() -> unit) { g() }
        act main -> i32 {
            var i = 0
            while i < 2 {
                i = i + 1
                val stop = lambda { *x: i32 -> if x == 0 { break } }
                keep(run0) { -> stop(0) }
            }
            return 0
        }
        """ compile "绑定到局部 val stop 的 lambda 带跨 lambda break/continue：这个名字只能被直接调用"
    }

    // ========== 回调的转交(具名函数之间) ==========

    // 形参被原样转交给另一个具名函数的形参,而那个形参同样只被同步调用:合法。
    @Test
    fun callbackForwardedToNamedFunctionAccepted() {
        this run """
        act helper(f: act(i32) -> unit) { f(1) }
        act via(f: act(i32) -> unit) { helper(f) }
        act pick() -> i32 {
            via { *x -> if x == 1 { return 7 } }
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ expect "7\n"
    }

    // 沿转交图判定:多级转交、自递归与互递归的转交,只要没有直接保存就安全。
    @Test
    fun callbackForwardingFollowsTheForwardGraph() {
        this run """
        act c(f: act() -> unit, n: i32) {
            if n > 0 {
                c(f, n - 1)
            } else {
                f()
            }
        }
        act b(f: act() -> unit) { c(f, 2) }
        act a(f: act() -> unit) { b(f) }
        act ping(n: i32, f: act() -> unit) {
            if n == 0 {
                f()
            } else {
                pong(n - 1, f)
            }
        }
        act pong(n: i32, f: act() -> unit) { ping(n, f) }
        act pick() -> i32 {
            a { -> return 9 }
            return 0
        }
        act pick2() -> i32 {
            ping(3) { -> return 5 }
            return 0
        }
        act main -> i32 {
            print(pick())
            print(pick2())
            return 0
        }
        """ expect "9\n5\n"
    }

    // 转交的回调同样可以做跨 lambda 的循环跳转。
    @Test
    fun forwardedCallbackMayJumpOutOfEnclosingLoop() {
        this run """
        act helper(f: act(i32) -> unit) { f(0) }
        act via(f: act(i32) -> unit) { helper(f) }
        act main -> i32 {
            var i = 0
            while i < 3 {
                i = i + 1
                via { *x -> if x == 0 { break } }
                print(900)
            }
            print(i)
            return 0
        }
        """ expect "1\n"
    }

    // 转交函数体内的调用用命名实参书写:检查后实参表按形参序归位,下标即形参位。
    @Test
    fun forwardedCallbackWithNamedArgumentsInForwarder() {
        this run """
        act helper(f: act(i32) -> unit, n: i32) { f(n) }
        act via(n: i32, f: act(i32) -> unit) { helper(n = n + 1, f = f) }
        act pick() -> i32 {
            via(3) { *x -> if x == 4 { return x } }
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ expect "4\n"
    }

    // 形参位各自判定:0 号形参会被返回出去、1 号形参只被转交给同步调用的 helper,
    // 尾随 lambda 落在 1 号——合法。
    @Test
    fun forwardingIsJudgedPerParameter() {
        this run """
        act helper(f: act() -> unit) { f() }
        act leak(f: act() -> unit) -> act() -> unit { return f }
        act via(f: act() -> unit, g: act() -> unit) {
            val kept = leak(f)
            helper(g)
        }
        act noop() -> unit { }
        act pick() -> i32 {
            via(noop) { -> return 6 }
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ expect "6\n"
    }

    // 转交链的末端把回调返回出去:整条链都不安全。
    @Test
    fun callbackForwardedToStoringFunctionRejected() {
        this run """
        act leak(f: act() -> unit) -> act() -> unit { return f }
        act via(f: act() -> unit) { leak(f) }
        act pick() -> i32 {
            via { -> return 3 }
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ compile "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数"
    }

    // while invariant 里的 lambda 同样受非局部退出位置检查约束。
    @Test
    fun nonLocalLambdaInsideWhileInvariantRejected() {
        this run """
        act keep(f: act() -> unit) -> bool {
            val b = f
            return true
        }
        act pick(x: i32) -> i32 {
            while x < 10 invariant(keep(lambda { -> return 3 })) {
                x = x + 1
            }
            return 0
        }
        act main -> i32 {
            print(pick(0))
            return 0
        }
        """ compile "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数"
    }

    // 转交给间接被调方(函数值形参 cb):被调方未知,按逃逸处理。
    @Test
    fun callbackForwardedToIndirectCalleeRejected() {
        this run """
        act just(f: act() -> unit) { f() }
        act via(cb: act(act() -> unit) -> unit, f: act() -> unit) { cb(f) }
        act pick() -> i32 {
            via(just) { -> return 3 }
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ compile "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数"
    }

    // 尾随 lambda 落在 1 号形参,经 via 转交给 leak:按实参下标找到逃逸的转交目标。
    @Test
    fun trailingCallbackForwardedToStoringFunctionRejected() {
        this run """
        act leak(f: act() -> unit) -> act() -> unit { return f }
        act via(n: i32, f: act() -> unit) { leak(f) }
        act pick() -> i32 {
            via(1) { -> return 3 }
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ compile "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数"
    }

    // 自递归的转交在末端保存回调:直接逃逸沿转交环传播到起点。
    @Test
    fun recursiveForwardingThatStoresAtBaseCaseRejected() {
        this run """
        act leak(f: act() -> unit) -> act() -> unit { return f }
        act c(n: i32, f: act() -> unit) {
            if n > 0 {
                c(n - 1, f)
            } else {
                val kept = leak(f)
                kept()
            }
        }
        act pick() -> i32 {
            c(2) { -> return 3 }
            return 0
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ compile "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数"
    }

    // 逃逸扫描:形参经返回值离开函数,同样算保存了回调。
    @Test
    fun callbackReturnedByCalleeRejected() {
        val d = this run """
        fun leak(g: act() -> unit) -> act() -> unit { return g }
        act main -> i32 {
            val g = leak { -> return 1 }
            return 0
        }
        """ compileDiagnostic "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数"
        assertEquals(Category.Unimplemented, d.category)
    }

    @Test
    fun nonLocalReturnLambdaRejectedWhenCallbackEscapes() {
        val d = this run """
        struct Holder {f: fun() -> i32}
        fun store(h: Holder, f: fun() -> i32) -> unit { h.f = f }
        act main -> i32 {
            val h = Holder#{ f: lambda { -> 0 } }
            store(h) { -> return 1 }
            return 0
        }""" compileDiagnostic "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数"
        assertEquals(Category.Unimplemented, d.category)
    }

    // ========== 尾随 lambda 与 lambda 内建 ==========

    @Test
    fun trailingLambdaWithParens() = this run """
    fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
    act main -> i32 {
        val r = twice(3) { *x: i32 -> x + 1 }
        print(r)
        return 0
    }""" expect "5\n"

    @Test
    fun trailingLambdaWithoutParens() = this run """
    fun one(f: fun() -> i32) -> i32 { return f() }
    act main -> i32 {
        val r = one { -> 42 }
        print(r)
        return 0
    }""" expect "42\n"

    @Test
    fun trailingLambdaMultilineBody() = this run """
    fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
    act main -> i32 {
        val r = twice(3) { *x: i32 ->
            val y = x + 1
            y
        }
        print(r)
        return 0
    }""" expect "5\n"

    @Test
    fun lambdaBuiltinRejectsNonFunction() {
        val d = this run "act main -> i32 { val x = lambda(1); return 0 }" compileDiagnostic "lambda 的实参必须是 lambda 表达式或函数值"
        assertEquals(Category.Type, d.category)
    }

    @Test
    fun lambdaBuiltinArityRejected() {
        val d = this run "act main -> i32 { val f = lambda(); return 0 }" compileDiagnostic "lambda 期望 1 个参数"
        assertEquals(Category.Type, d.category)
    }

    @Test
    fun lambdaBuiltinAcceptsNamedFunctionValue() = this run """
    fun add1(x: i32) -> i32 { return x + 1 }
    act main -> i32 {
        val f = lambda(add1)
        print(f(1))
        return 0
    }""" expect "2\n"

    @Test
    fun lambdaBuiltinFullPathReachable() = this run """
    act main -> i32 {
        val f = %%lambda.lambda { *y: i32 -> y + 1 }
        print(f(1))
        return 0
    }""" expect "2\n"

    @Test
    fun lambdaInValPositionRejected() {
        // 统一绑定块后:值位 lambda 经"lambda 意图"点名(parser 不再单独拒绝)。
        val d = this run "act main -> i32 { val x = { *y: i32 -> y + 1 }; return 0 }" compileDiagnostic "只允许出现在调用尾部"
        assertEquals(Category.Syntax, d.category)
    }

    @Test
    fun lambdaInsideCallParensRejected() {
        // 统一绑定块后:括号内 lambda 意图经裸块门点名(lambda 只允许调用尾部)。
        val d = this run """
        fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }
        act main -> i32 {
            val r = apply({ *x: i32 -> x * 2 }, 5)
            return 0
        }""" compileDiagnostic "只允许出现在调用尾部"
        assertEquals(Category.Syntax, d.category)
    }

    // ========== 隐式参数绑定 it ==========

    @Test
    fun implicitItSingleParam() = this run """
    fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
    act main -> i32 {
        print(twice(3) { -> it + 1 })
        return 0
    }""" expect "5\n"

    @Test
    fun implicitItUnusedParamStillValid() = this run """
    fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
    act main -> i32 {
        print(twice(3) { -> 10 })
        return 0
    }""" expect "10\n"

    @Test
    fun implicitItTupleTwoParams() = this run """
    fun add2(f: fun(i32, i32) -> i32) -> i32 { return f(3, 4) }
    act main -> i32 {
        print(add2 { -> it.v1 + it.v2 })
        return 0
    }""" expect "7\n"

    @Test
    fun implicitItDestructure() = this run """
    fun add2(f: fun(i32, i32) -> i32) -> i32 { return f(3, 4) }
    act main -> i32 {
        print(add2 { -> val (a, b) = it
 a * b })
        return 0
    }""" expect "12\n"

    @Test
    fun implicitItNestedShadowing() = this run """
    fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
    act main -> i32 {
        print(twice(3) { ->
            val r = twice(it) { -> it * 2 }
            r + it
        })
        return 0
    }""" expect "75\n"

    @Test
    fun implicitItCapturedByNestedLambda() = this run """
    fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
    act main -> i32 {
        print(twice(3) { ->
            val addIt = lambda { *y: i32 -> y + it }
            addIt(10)
        })
        return 0
    }""" expect "23\n"

    @Test
    fun implicitItValueChannelWithAnnotation() = this run """
    act main -> i32 {
        val f: fun(i32) -> i32 = lambda { -> it + 1 }
        print(f(5))
        return 0
    }""" expect "6\n"

    @Test
    fun implicitItRejectedWithoutExpected() {
        val d = this run "act main -> i32 { val f = lambda { -> it + 1 }; return 0 }" compileDiagnostic "lambda 的隐式参数 it 不可用"
        assertEquals(Category.Name, d.category)
    }

    @Test
    fun implicitItRejectedZeroParamExpected() {
        val d = this run """
        fun one(f: fun() -> i32) -> i32 { return f() }
        act main -> i32 {
            print(one { -> it })
            return 0
        }""" compileDiagnostic "lambda 的隐式参数 it 不可用"
        assertEquals(Category.Name, d.category)
    }

    @Test
    fun implicitItRejectedWithExplicitParams() {
        val d = this run """
        fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
        act main -> i32 {
            print(twice(3) { *x: i32 -> it })
            return 0
        }""" compileDiagnostic "lambda 的隐式参数 it 不可用"
        assertEquals(Category.Name, d.category)
    }

    // ========== 参数类型推导(显式参数省略类型) ==========

    @Test
    fun namedParamTypeElision() = this run """
    fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
    act main -> i32 {
        print(twice(3) { *x -> x + 1 })
        return 0
    }""" expect "5\n"

    @Test
    fun namedParamTypeElisionMulti() = this run """
    fun add2(f: fun(i32, i32) -> i32) -> i32 { return f(3, 4) }
    act main -> i32 {
        print(add2 { *x, y -> x + y })
        return 0
    }""" expect "7\n"

    @Test
    fun namedParamTypeElisionMixed() = this run """
    fun add2(f: fun(i32, i32) -> i32) -> i32 { return f(3, 4) }
    act main -> i32 {
        print(add2 { *x, y: i32 -> x + y })
        print(add2 { *x: i32, y -> x * y })
        return 0
    }""" expect "7\n12\n"

    @Test
    fun namedParamTypeElisionMultilineBody() = this run """
    fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
    act main -> i32 {
        val r = twice(3) { *x ->
            val y = x + 1
            y * 2
        }
        print(r)
        return 0
    }""" expect "18\n"

    @Test
    fun namedParamTypeElisionRejectedWithoutExpected() {
        val d = this run "act main -> i32 { val f = lambda { *x -> x + 1 }; return 0 }" compileDiagnostic "参数 x 省略类型时期望函数类型未提供可推导的类型"
        assertEquals(Category.Type, d.category)
    }

    @Test
    fun namedParamTypeElisionRejectedArityMismatch() {
        val d = this run """
        fun one(f: fun() -> i32) -> i32 { return f() }
        act main -> i32 {
            print(one { *x -> x })
            return 0
        }""" compileDiagnostic "参数 x 省略类型时期望函数类型未提供可推导的类型"
        assertEquals(Category.Type, d.category)
    }
}
