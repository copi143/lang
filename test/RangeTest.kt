package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.LocalSymbol
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBlockExpr
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreParam
import lumos.proof.range.Range
import lumos.proof.range.RangeEnvironment
import lumos.shared.diag.Span
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RangeTest {
    @Test
    fun intersectionDetectsEmptyRange() {
        val a = Range.singleton(BigInteger.ONE)
        val b = Range.singleton(BigInteger.TWO)
        assertTrue(a.intersect(b).isEmpty)
        assertTrue(Range.EMPTY.isEmpty)
        assertFalse(a.isEmpty)
    }

    @Test
    fun signedAndUnsignedDomainsUseArbitraryPrecision() {
        val signed = Range.ofBits(SemaType.Bits(24, bitwise = true, shift = true, arith = NumArith.Signed))
        assertEquals(Range(BoundForTest.finite(-8388608), BoundForTest.finite(8388607)), signed)
        val unsigned = Range.ofBits(SemaType.Bits(72, bitwise = true, shift = true, arith = NumArith.Unsigned))
        assertEquals(BigInteger.ONE.shiftLeft(72).dec(), (unsigned.upper as lumos.proof.range.Bound.Finite).value)
    }

    @Test
    fun arithmeticAndSubsetChecksAreConservative() {
        val x = Range(BoundForTest.finite(10), BoundForTest.finite(20))
        val y = Range(BoundForTest.finite(-3), BoundForTest.finite(4))
        assertEquals(Range(BoundForTest.finite(7), BoundForTest.finite(24)), x.add(y))
        assertEquals(Range(BoundForTest.finite(6), BoundForTest.finite(23)), x.sub(y))
        assertEquals(Range(BoundForTest.finite(-60), BoundForTest.finite(80)), x.mul(y))
        assertTrue(Range.singleton(BigInteger.TEN).isSubsetOf(Range.ofBits(SemaType.I32)))
        assertFalse(Range.singleton(BigInteger.valueOf(Int.MAX_VALUE.toLong() + 1)).isSubsetOf(Range.ofBits(SemaType.I32)))
    }

    @Test
    fun violationModelUsesActualBoundary() {
        val range = Range.singleton(BigInteger.valueOf(Int.MAX_VALUE.toLong() + 1))
        assertEquals(BigInteger.valueOf(2147483648), range.firstViolationOf(SemaType.I32))
    }

    @Test
    fun narrowConditionBlockShadowDoesNotLeakOuterFact() {
        // 条件块内同名影子绑定只约束块内局部,不能把外层 x 收窄成 [0, 4]。
        val span = Span.none
        val x = CoreNameExpr("x", LocalSymbol("x", SemaType.I32, BindKind.Var), SemaType.I32, move = false, span)
        val zero = CoreIntLit(BigInteger.ZERO, null, SemaType.I32, span)
        val five = CoreIntLit(BigInteger.valueOf(5), null, SemaType.I32, span)
        val cond = CoreBinaryExpr(lumos.ast.BinOp.Lt, x, five, SemaType.Bool, span)
        val block = CoreBlock(
            listOf(
                CoreBindStmt(BindKind.Val, "x", zero, span),
                CoreExprStmt(cond, span),
            ),
            span,
        )
        val fn = CoreFunction(
            name = "f",
            color = Color.Fun,
            params = listOf(CoreParam("x", SemaType.I32, BindKind.Var)),
            retType = SemaType.I32,
            body = CoreBlock(emptyList(), span),
            frameId = 0,
        )
        val env = RangeEnvironment.initial(fn)
        val narrowed = env.narrow(CoreBlockExpr(block, SemaType.Bool, span), truth = true)
        assertEquals(RangeEnvironment.fullRange(SemaType.I32), narrowed["x"]?.range, "外层 x 不应被条件块内影子绑定收窄")
    }
}

private object BoundForTest {
    fun finite(value: Long): lumos.proof.range.Bound.Finite = lumos.proof.range.Bound.Finite(BigInteger.valueOf(value))
}
