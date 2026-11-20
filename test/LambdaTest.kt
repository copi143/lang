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
 */
class LambdaTest : LumosTest() {

    // ========== 基础语法与类型 ==========

    @Test
    fun lambdaNoParamReturnsInt() {
        runs(
            "act main -> i32 { val f = { -> 1 }; val r = f(); print(r); return 0 }",
            "1\n",
        )
    }

    @Test
    fun lambdaWithParams() {
        runs(
            "act main -> i32 { val f = { x: i32, y: i32 -> x + y }; val r = f(3, 4); print(r); return 0 }",
            "7\n",
        )
    }

    @Test
    fun lambdaReturnTypeInferredFromTailExpr() {
        runs(
            "act main -> i32 { val f = { x: i32 -> x + 1 }; val r = f(5); print(r); return 0 }",
            "6\n",
        )
    }

    @Test
    fun lambdaReturnTypeInferredFromLeave() {
        runs(
            "act main -> i32 {\n    val f = { x: i32 -> if x > 0 { leave x }; leave 0 }\n" +
                    "    print(f(5))\n" +
                    "    print(f(0))\n" +
                    "    return 0\n" +
                    "}",
            "5\n0\n",
        )
    }

    @Test
    fun lambdaReturnTypeUnitWhenNoValue() {
        runs(
            "act main -> i32 { val f = { x: i32 -> print(x) }; f(1); return 0 }",
            "1\n",
        )
    }

    @Test
    fun leaveWithoutValueOnlyForUnit() {
        runs(
            "act main -> i32 {\n    val f = { x: i32 -> if x > 0 { leave }; print(x) }\n" +
                    "    f(1)\n" +
                    "    f(0)\n" +
                    "    return 0\n" +
                    "}",
            "0\n",
        )
    }

    // ========== 颜色 ==========

    @Test
    fun lambdaColorInferredFromBodyPure() {
        runs(
            "fun higher(f: fun(i32) -> i32) -> i32 { return f(1) }\nact main -> i32 { val r = higher({ x: i32 -> x + 1 }); print(r); return 0 }",
            "2\n",
        )
    }

    @Test
    fun lambdaColorInferredFromBodyEffect() {
        runs(
            "act higher(f: act(i32) -> i32) -> i32 { return f(1) }\nact main -> i32 { val r = higher({ x: i32 -> print(x)\n x }); print(r); return 0 }",
            "1\n1\n",
        )
    }

    @Test
    fun lambdaCannotBeStoredAsActWhenContextExpectsFun() {
        val d = assertDiagnostic(
            "fun higher(f: fun(i32) -> i32) -> i32 { return f(1) }\nact main -> i32 { val r = higher({ x: i32 -> print(x)\n x }); return 0 }",
            "fun 不能调用 act",
        )
        assertEquals(Category.Effect, d.category)
    }

    @Test
    fun funValueCanBePromotedToActPosition() {
        runs(
            "act take(f: act(i32) -> i32) -> i32 { return f(1) }\n" +
                    "act main -> i32 {\n" +
                    "    val f: fun(i32) -> i32 = { x: i32 -> x + 1 }\n" +
                    "    val r = take(f)\n" +
                    "    print(r)\n" +
                    "    return 0\n" +
                    "}",
            "2\n",
        )
    }

    // ========== 捕获规则 ==========

    @Test
    fun lambdaCanCaptureVal() {
        runs(
            "act main -> i32 { val x = 10; val f = { y: i32 -> x + y }; val r = f(5); print(r); return 0 }",
            "15\n",
        )
    }

    @Test
    fun lambdaCannotCaptureVar() {
        val d = assertDiagnostic(
            "act main -> i32 { var x = 10; val f = { y: i32 -> x + y }; val r = f(5); print(r); return 0 }",
            "lambda 只能捕获 val 绑定",
        )
        assertEquals(Category.Unimplemented, d.category)
    }

    @Test
    fun lambdaCapturesIdentityBox() {
        // 身份盒捕获:闭包写穿共享盒(mut 绑定退役后的招牌用例)。
        runs(
            "act main -> i32 {\n" +
                    "    val n = mut(0)\n" +
                    "    val inc = { -> n[] = n[] + 1 }\n" +
                    "    inc()\n" +
                    "    inc()\n" +
                    "    print(n[])\n" +
                    "    return 0\n" +
                    "}",
            "2\n",
        )
    }

    @Test
    fun lambdaCapturedValIsSnapshot() {
        // 捕获会让外层对象变为共享；对 var 别名写字段必须 COW，快照保持为 1。
        runs(
            "struct S { x: i32 }\n" +
                    "act main -> i32 {\n" +
                    "    val s = S#{ x: 1 }\n" +
                    "    val f = { -> s.x }\n" +
                    "    var t = s\n" +
                    "    t.x = 2\n" +
                    "    print(f())\n" +
                    "    return 0\n" +
                    "}",
            "1\n",
        )
    }

    @Test
    fun nestedLambdaCapturesAcrossFrames() {
        runs(
            "act main -> i32 {\n" +
                    "    val x = 10\n" +
                    "    val f = { y: i32 -> val g = { z: i32 -> x + y + z }; g(1) }\n" +
                    "    print(f(2))\n" +
                    "    return 0\n" +
                    "}",
            "13\n",
        )
    }

    @Test
    fun lambdaCanCaptureFunctionValue() {
        runs(
            "fun add1(x: i32) -> i32 { return x + 1 }\n" +
                    "act main -> i32 {\n" +
                    "    val g = add1\n" +
                    "    val f = { x: i32 -> g(x) + 1 }\n" +
                    "    print(f(1))\n" +
                    "    return 0\n" +
                    "}",
            "3\n",
        )
    }

    // ========== 函数值使用 ==========

    @Test
    fun lambdaCanBeStoredInVal() {
        runs(
            "act main -> i32 { val f = { x: i32 -> x + 1 }; val g = f; val r = g(5); print(r); return 0 }",
            "6\n",
        )
    }

    @Test
    fun lambdaCanBePassedAsArgument() {
        runs(
            "fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }\nact main -> i32 { val r = apply({ x: i32 -> x * 2 }, 5); print(r); return 0 }",
            "10\n",
        )
    }

    @Test
    fun lambdaCanBeReturned() {
        runs(
            "fun maker() -> fun(i32) -> i32 { return { x: i32 -> x + 1 } }\nact main -> i32 { val f = maker(); val r = f(3); print(r); return 0 }",
            "4\n",
        )
    }

    @Test
    fun returnedLambdaKeepsCaptureAlive() {
        runs(
            "fun maker(n: i32) -> fun(i32) -> i32 { return { x: i32 -> n + x } }\nact main -> i32 { val f = maker(5); val r = f(3); print(r); return 0 }",
            "8\n",
        )
    }

    @Test
    fun lambdaCanBeStoredInStructField() {
        runs(
            "struct Holder { f: fun(i32) -> i32 }\n" +
                    "act main -> i32 {\n" +
                    "    val h = Holder#{ f: { x: i32 -> x + 1 } }\n" +
                    "    val g = h.f\n" +
                    "    print(g(4))\n" +
                    "    return 0\n" +
                    "}",
            "5\n",
        )
    }

    @Test
    fun namedFunctionCanBeUsedAsFunctionValue() {
        runs(
            "fun add1(x: i32) -> i32 { return x + 1 }\n" +
                    "fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }\n" +
                    "act main -> i32 {\n" +
                    "    val r = apply(add1, 5)\n" +
                    "    print(r)\n" +
                    "    return 0\n" +
                    "}",
            "6\n",
        )
    }

    @Test
    fun namedFunctionValueCanBeStoredAndCalled() {
        runs(
            "fun add1(x: i32) -> i32 { return x + 1 }\n" +
                    "act main -> i32 {\n" +
                    "    val f = add1\n" +
                    "    val r = f(10)\n" +
                    "    print(r)\n" +
                    "    return 0\n" +
                    "}",
            "11\n",
        )
    }

    @Test
    fun namedFunctionValueInsideLoweredBranches() {
        runs(
            "fun add1(x: i32) -> i32 { return x + 1 }\n" +
                    "fun add2(x: i32) -> i32 { return x + 2 }\n" +
                    "act main -> i32 {\n" +
                    "    val f = if true { add1 } else { add2 }\n" +
                    "    val g = match 0 { _ => add2 }\n" +
                    "    print(f(4))\n" +
                    "    print(g(4))\n" +
                    "    return 0\n" +
                    "}",
            "5\n6\n",
        )
    }

    @Test
    fun multipleNamedFunctionValues() {
        runs(
            "fun add1(x: i32) -> i32 { return x + 1 }\n" +
                    "fun mul2(x: i32) -> i32 { return x * 2 }\n" +
                    "fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }\n" +
                    "act main -> i32 {\n" +
                    "    val r1 = apply(add1, 5)\n" +
                    "    val r2 = apply(mul2, 5)\n" +
                    "    print(r1)\n" +
                    "    print(r2)\n" +
                    "    return 0\n" +
                    "}",
            "6\n10\n",
        )
    }

    @Test
    fun functionTypeSyntaxInValDeclaration() {
        runs(
            "act main -> i32 {\n" +
                    "    val f: fun(i32) -> i32 = { x: i32 -> x + 1 }\n" +
                    "    val r = f(3)\n" +
                    "    print(r)\n" +
                    "    return 0\n" +
                    "}",
            "4\n",
        )
    }

    @Test
    fun functionValueWithTOrEContract() {
        runs(
            "variant Err { bad }\n" +
                    "fun safeDiv(x: i32, y: i32) -> i32 or Err {\n" +
                    "    if y == 0 { fail bad }\n" +
                    "    return x / y\n" +
                    "}\n" +
                    "act main -> i32 {\n" +
                    "    val f = safeDiv\n" +
                    "    val r = f(10, 2) or 0\n" +
                    "    print(r)\n" +
                    "    return 0\n" +
                    "}",
            "5\n",
        )
    }

    @Test
    fun functionValuesCannotBeCompared() {
        val d = assertDiagnostic(
            "act main -> i32 { val f = { -> 1 }; val g = { -> 2 }; val b = f == g; return 0 }",
            "该类型不能用 == 比较内容",
        )
        assertEquals(Category.Type, d.category)
    }

    @Test
    fun lambdaCalledImmediatelyReturnsValue() {
        runs(
            "act main -> i32 { val r = { -> 1 }(); print(r); return 0 }",
            "1\n",
        )
    }

    @Test
    fun immediateLambdaCallWithCaptureAndParams() {
        runs(
            """
            act main -> i32 {
                val k = 10
                print({ x: i32 -> x + k }(5))
                print({ x: i32, y: i32 -> x * y }(3, 4))
                print({ -> { z: i32 -> z * 2 } }()(7))
                return 0
            }
            """.trimIndent(),
            "15\n12\n14\n",
        )
    }

    @Test
    fun functionValueFieldCallSupportsRebindAndCow() {
        runs(
            """
            struct Box { f: fun (i32) -> i32 n: i32 }
            fun call(b: Box, x: i32) -> i32 { return b.f(x) }
            act main -> i32 {
                val k = 5
                val b = Box#{ f: { y: i32 -> y + k }, n: 1 }
                print(b.f(3))
                var c = b
                c.f = { y: i32 -> y * k }
                print(c.f(3))
                print(b.f(3))
                print(call(b, 10))
                print(call(c, 10))
                return 0
            }
            """.trimIndent(),
            "8\n15\n8\n15\n50\n",
        )
    }

    @Test
    fun callingNonFunctionFieldIsRejected() {
        assertDiagnostic(
            """
            struct Box { n: i32 }
            act main -> i32 { val b = Box#{ n: 1 }; print(b.n(3)); return 0 }
            """.trimIndent(),
            "n 不是函数",
        )
    }

    @Test
    fun nonLocalExitLambdaCannotBeCalledImmediately() {
        val d = assertDiagnostic(
            "act main -> i32 { { -> return 5 }(); return 0 }",
            "带非局部 return/fail 的 lambda",
        )
        assertEquals(Category.Unimplemented, d.category)
    }

    // ========== leave ==========

    @Test
    fun leaveOnlyExitsLambda() {
        runs(
            "fun apply(f: fun(i32) -> i32, x: i32) -> i32 { return f(x) }\n" +
                    "act main -> i32 {\n" +
                    "    val f = { x: i32 -> if x > 0 { leave x }; 0 }\n" +
                    "    print(apply(f, 7))\n" +
                    "    print(f(0))\n" +
                    "    return 0\n" +
                    "}",
            "7\n0\n",
        )
    }

    @Test
    fun leaveOutsideLambdaRejected() {
        val d = assertDiagnostic(
            "act main -> i32 { leave 1 }",
            "leave 只能用在 lambda 里",
        )
        assertEquals(Category.Syntax, d.category)
    }

    // ========== 非局部 return / fail ==========

    @Test
    fun returnInLambdaTargetsEnclosingFunction() {
        runs(
            "act forEach(xs: []i32, f: act(i32) -> Unit) -> Unit {\n" +
                    "    var i = 0\n" +
                    "    val n = len(xs)\n" +
                    "    while i < n { f(xs[i])\n i = i + 1 }\n" +
                    "}\n" +
                    "variant Err { not_found }\n" +
                    "act seek(xs: []i32, want: i32) -> i32 or Err {\n" +
                    "    forEach(xs, { n: i32 -> if n == want { return n } })\n" +
                    "    fail not_found\n" +
                    "}\n" +
                    "act main -> i32 {\n" +
                    "    var xs = array(3)\n" +
                    "    xs[0] = 1\n" +
                    "    xs[1] = 2\n" +
                    "    xs[2] = 3\n" +
                    "    print(seek(xs, 2) or -1)\n" +
                    "    print(seek(xs, 9) or -1)\n" +
                    "    return 0\n" +
                    "}",
            "2\n-1\n",
        )
    }

    @Test
    fun failInLambdaTargetsEnclosingFunction() {
        runs(
            "act forEach(xs: []i32, f: act(i32) -> Unit) -> Unit {\n" +
                    "    var i = 0\n" +
                    "    val n = len(xs)\n" +
                    "    while i < n { f(xs[i])\n i = i + 1 }\n" +
                    "}\n" +
                    "variant Err { bad }\n" +
                    "act check(xs: []i32) -> i32 or Err {\n" +
                    "    forEach(xs, { n: i32 -> if n < 0 { fail bad } })\n" +
                    "    return 0\n" +
                    "}\n" +
                    "act main -> i32 {\n" +
                    "    var xs = array(3)\n" +
                    "    xs[0] = -1\n" +
                    "    xs[1] = 2\n" +
                    "    xs[2] = 3\n" +
                    "    print(check(xs) or -1)\n" +
                    "    return 0\n" +
                    "}",
            "-1\n",
        )
    }

    @Test
    fun nonLocalReturnPropagatesThroughNestedLambdas() {
        runs(
            "act forEach(xs: []i32, f: act(i32) -> Unit) -> Unit {\n" +
                    "    var i = 0\n" +
                    "    val n = len(xs)\n" +
                    "    while i < n { f(xs[i])\n i = i + 1 }\n" +
                    "}\n" +
                    "act once(f: act() -> Unit) -> Unit { f() }\n" +
                    "variant Err { not_found }\n" +
                    "act seek(xs: []i32, want: i32) -> i32 or Err {\n" +
                    "    once({ -> forEach(xs, { n: i32 -> if n == want { return n } }) })\n" +
                    "    fail not_found\n" +
                    "}\n" +
                    "act main -> i32 {\n" +
                    "    var xs = array(3)\n" +
                    "    xs[0] = 1\n" +
                    "    xs[1] = 2\n" +
                    "    xs[2] = 3\n" +
                    "    print(seek(xs, 2) or -1)\n" +
                    "    print(seek(xs, 9) or -1)\n" +
                    "    return 0\n" +
                    "}",
            "2\n-1\n",
        )
    }

    @Test
    fun storedLambdaWithNonLocalReturnRejected() {
        val d = assertDiagnostic(
            "act main -> i32 { val f = { x: i32 -> return x }; return 0 }",
            "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数",
        )
        assertEquals(Category.Unimplemented, d.category)
    }

    @Test
    fun nonLocalReturnLambdaRejectedWhenCallbackEscapes() {
        val d = assertDiagnostic(
            "struct Holder { f: fun() -> i32 }\n" +
                    "fun store(h: Holder, f: fun() -> i32) -> Unit { h.f = f }\n" +
                    "act main -> i32 {\n" +
                    "    val h = Holder#{ f: { -> 0 } }\n" +
                    "    store(h, { -> return 1 })\n" +
                    "    return 0\n" +
                    "}",
            "带非局部 return/fail 的 lambda 只能直接传给不会保存该回调的具名函数",
        )
        assertEquals(Category.Unimplemented, d.category)
    }
}
