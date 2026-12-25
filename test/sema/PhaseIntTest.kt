package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import lumos.entry.Compiler

/** int/sint/uint 编译期整数与编译期专用 def。 */
class PhaseIntTest : LumosTest() {
    @Test
    fun phaseDefComputesRecursively() = this run """
    def fact(n: uint) -> uint = if n <= 1 { 1 } else { n * fact(n - 1) }
    def negate(x: sint) -> sint = -x
    val Top: uint = fact(6)
    act main() -> i32 {
        print(fact(10) as i64)
        print(negate(5) as i32)
        print(Top as i32)
        return 0
    }
    """ expect "3628800\n-5\n720\n"

    @Test
    fun intermediateValuesHaveArbitraryPrecision() = this run """
    def big() -> uint = 340282366920938463463374607431768211456
    def square(x: uint) -> uint = x * x
    act main() -> i32 {
        print(big() as u256)
        print(square(big()) as u512)
        print(square(big()) to u256)
        return 0
    }
    """ expect "340282366920938463463374607431768211456\n" +
        "115792089237316195423570985008687907853269984665640564039457584007913129639936\n0\n"

    @Test
    fun materializationChecksValuePreservation() {
        this run "def f() -> uint = 256\nact main() -> i32 { print(f() as u8) ; return 0 }" compile "as 不能保值物化"
        this run "def f() -> uint = 0 - 1\nact main() -> i32 { return 0 }" compile "uint"
    }

    @Test
    fun runtimeArgumentsCannotFallBack() {
        this run """
        def scale(n: uint, x: i32) -> i32 { return x + (n as i32) }
        fun runtime(x: i32) -> i32 { return scale(2, x) }
        act main() -> i32 { print(runtime(3)) ; return 0 }
        """ compile "不能回退到运行时调用"
    }

    @Test
    fun phaseValuesCannotEscapeIntoRuntimeDeclarations() {
        this run "fun bad(x: int) -> i32 { return 0 }\nact main() -> i32 { return 0 }" compile "只能用于 def 签名"
        this run "act main() -> i32 { val x: int = 1 ; return 0 }" compile "不能存入运行时"
        this run "def f(x: int) -> int = x\nact main() -> i32 { val g = f ; return 0 }" compile "只能直接调用"
    }

    @Test
    fun intAndUintOperationsStayExact() = this run """
    def sum(a: int, b: int) -> int = a + b
    def dec(x: uint) -> uint = x - 1
    def bits(x: sint) -> sint = (!x) & 255
    act main() -> i32 {
        print(sum(2, -3) as i32)
        print(dec(2) as u32)
        print(bits(0) as i32)
        return 0
    }
    """ expect "-1\n1\n255\n"

    @Test
    fun uintUnderflowIsACompileTimeError() {
        this run "def dec(x: uint) -> uint = x - 1\nact main() -> i32 { print(dec(0) as u32) ; return 0 }" compile "uint 运算产生负数"
    }

    @Test
    fun inferredAndLocalPhaseBindingsAreRejectedOutsidePhaseDef() {
        this run "def f() -> int = 1\nact main() -> i32 { val x = f() ; return 0 }" compile "不能存入运行时"
        this run "def f() -> i32 { val x: int = 1 ; return x as i32 }\nact main() -> i32 { return 0 }" compile "普通双模式 def"
    }

    @Test
    fun annotationsUseTheSamePhaseSemantics() {
        this run """
        def positive(x: uint) -> bool = x > 0
        def one() -> int = 1
        def materialized() -> i32 = one() as i32
        @when(positive(1) && materialized() == 1)
        act main() -> i32 { print("ok") ; return 0 }
        """ expect "ok\n"
        this run """
        def zero() -> uint = 0
        def bad() -> uint = zero() - 1
        @when(bad() < 0)
        act main() -> i32 { return 0 }
        """ compile "uint 运算产生负数"
    }

    @Test
    fun annotationsRejectImplicitPhaseBoundaryCrossings() {
        this run """
        def big() -> int = 256
        def impossible(x: u8) -> bool = x == 256
        @when(impossible(big()))
        act main() -> i32 { return 0 }
        """ compile "形参 x 与实参种类不匹配"
        this run """
        def positive(x: uint) -> bool = x > 0
        @when(positive(1'i32))
        act main() -> i32 { return 0 }
        """ compile "形参 x 与实参种类不匹配"
        this run """
        def fixed(x: i32) -> i32 = x
        def isOne(x: int) -> bool = x == 1
        @when(isOne(fixed(1)))
        act main() -> i32 { return 0 }
        """ compile "形参 x 与实参种类不匹配"
    }

    @Test
    fun annotationRemainderMatchesCoreEval() = this run """
    def neg5() -> sint = 0 - 5
    def rem5() -> sint = neg5() % 3
    def neg3() -> sint = 0 - 3
    def remNegativeDivisor() -> sint = 5 % neg3()
    @when(rem5() == 0 - 2 && remNegativeDivisor() == 2)
    act main() -> i32 { print("ok") ; return 0 }
    """ expect "ok\n"

    @Test
    fun phaseDefShortCircuitsBeforeEvaluatingRightSide() = this run """
    def shortCircuit(n: uint) -> bool = n == 0 || 1 / n > 0
    act main() -> i32 {
        print(if shortCircuit(0) { 1 } else { 0 })
        return 0
    }
    """ expect "1\n"

    @Test
    fun branchesInferPhaseTypeRegardlessOfArmOrder() = this run """
    def one() -> int = 1
    def chooseIf(c: bool) -> int {
        val x = if c { one() } else { 2 }
        return x
    }
    def chooseMatch(c: bool) -> int {
        val x = match c {
            true => 2
            false => one()
        }
        return x
    }
    act main() -> i32 {
        print(chooseIf(false) as i32)
        print(chooseMatch(false) as i32)
        return 0
    }
    """ expect "2\n1\n"

    @Test
    fun unreachableMatchTailKeepsOriginalPseudoIntBehavior() = this run """
    fun choose(c: bool) -> i32 {
        val x = match c {
            true => {
                return 7
                1
            }
            false => 2
        }
        return x
    }
    act main() -> i32 { print(choose(false)) ; return 0 }
    """ expect "2\n"

    @Test
    fun phaseBuiltinsStayInThePhaseDomain() = this run """
    def magnitude(x: sint) -> sint = abs(x)
    def smallest(a: uint, b: uint) -> uint = min(a, b)
    def largest(a: sint, b: sint) -> sint = max(a, b)
    def smallestFirst(a: uint) -> uint {
        val x = min(1, a)
        return x
    }
    act main() -> i32 {
        print(magnitude(-3) as i32)
        print(smallest(8, 4) as u32)
        print(largest(-8, 4) as i32)
        print(smallestFirst(4) as u32)
        return 0
    }
    """ expect "3\n4\n4\n1\n"

    @Test
    fun lambdaAndGenericTemplatesCannotHidePhaseTypes() {
        this run "act main() -> i32 { val f = lambda { *x: int -> 1 } ; return 0 }" compile "lambda/函数值不能携带编译期整数"
        this run "struct Box[T] { value: T, n: int }\nact main() -> i32 { return 0 }" compile "泛型 struct 模板字段不能包含编译期整数"
    }

    @Test
    fun genericAndCompositeEscapeRoutesAreRejected() {
        this run """
        fun id[T](x: T) -> T = x
        def f() -> int = 1
        act main() -> i32 { print(id(f()) as i32) ; return 0 }
        """ compile "不能作为泛型类型实参"
        this run "struct Box[T] { x: T }\nact main() -> i32 { val b: Box[int] = Box[int]#{ x: 1 } ; return 0 }" compile "泛型 struct"
        this run "def f(x: Result[int, i32]) -> i32 = 0\nact main() -> i32 { return 0 }" compile "Result 不能存储编译期整数"
        this run "ffi fun f(x: int) -> i32\nact main() -> i32 { return 0 }" compile "运行时 ABI"
    }

    @Test
    fun phaseDefIsEliminatedOnNativeAndJvm() {
        val src = """
        def phaseOnly(x: uint) -> uint = x * 2
        act main() -> i32 { print(phaseOnly(21) as i32) ; return 0 }
        """.trimIndent()
        assertEquals("42\n", runProgram(src))
        assertEquals("42\n", JvmTestSupport.run(src))
        assertFalse("fn_phaseOnly" in Compiler().emitLlvm(src))
    }

    @Test
    fun ordinaryDefKeepsDualMode() = this run """
    def inc(x: i32) -> i32 = x + 1
    fun runtime(x: i32) -> i32 = inc(x)
    act main() -> i32 {
        print(inc(1))
        print(runtime(4))
        return 0
    }
    """ expect "2\n5\n"
}
