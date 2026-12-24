package lumos

import lumos.recast.core.CoreRuleSchema
import lumos.recast.core.ProofObligation
import lumos.recast.core.RuleExpr
import lumos.recast.core.RuleGuard
import lumos.recast.core.ShiftAmount
import lumos.recast.core.SimpleTheoremProver
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 参数化代数证明器的正向推导与反例拒绝测试。 */
class SimpleTheoremProverTest {
    @Test
    fun provesEveryCheckedInSchemaForSymbolicWidth() {
        for (schema in CoreRuleSchema.entries) {
            val proof = SimpleTheoremProver.prove(schema)
            assertEquals("parametric-algebra-v1", proof.engine)
            assertTrue("N ∈ [2, 65536]" in proof.assumptions)
            assertTrue(proof.assumptions.any { "字面量" in it })
            assertTrue(proof.steps.last().contains("qed"))
            assertTrue(proof.canonical.isNotEmpty())
        }
    }

    @Test
    fun multiplyTwoUsesModularPowerIdentityRatherThanConcreteWidth() {
        val proof = SimpleTheoremProver.prove(CoreRuleSchema.INT_MUL_TWO_SHL_ONE)
        assertEquals("(wrap[N] (* 2 x))", proof.canonical)
        assertTrue(proof.steps.any { "pow2" in it })
        assertTrue(proof.assumptions.any { "1 < N" in it })
    }

    @Test
    fun unsignedDivisionUsesFloorDivisionIdentity() {
        val proof = SimpleTheoremProver.prove(CoreRuleSchema.UINT_DIV_TWO_SHR_ONE)
        assertEquals("(floor-div x 2)", proof.canonical)
        assertTrue(proof.assumptions.any { "无符号" in it })
    }

    @Test
    fun normalizerKnowsMultiplicationIsCommutative() {
        val proof = SimpleTheoremProver.prove(
            match = RuleExpr.Binary("mul", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.TWO)),
            replacement = RuleExpr.Binary("mul", RuleExpr.Literal(BigInteger.TWO), RuleExpr.Meta("x")),
            guard = RuleGuard("integer", "x"),
        )
        assertEquals("(wrap[N] (* 2 x))", proof.canonical)
    }

    @Test
    fun powerOfTwoSchemasUseTheLog2InverseLaw() {
        val multiply = SimpleTheoremProver.prove(CoreRuleSchema.INT_MUL_POW2_SHL)
        assertEquals("(wrap[N] (* c x))", multiply.canonical)
        assertTrue(multiply.assumptions.any { "c = 2^k" in it })
        assertTrue(multiply.assumptions.any { "log2(c) < N" in it })
        val divide = SimpleTheoremProver.prove(CoreRuleSchema.UINT_DIV_POW2_SHR)
        assertEquals("(floor-div x c)", divide.canonical)

        assertFailsWith<IllegalArgumentException> {
            SimpleTheoremProver.prove(
                match = RuleExpr.Binary("mul", RuleExpr.Meta("x"), RuleExpr.Meta("c")),
                replacement = RuleExpr.Binary("shl", RuleExpr.Meta("x"), RuleExpr.Unary("log2", RuleExpr.Meta("c"))),
                guard = RuleGuard("integer", "x"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SimpleTheoremProver.prove(
                match = RuleExpr.Binary("mul", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.TWO)),
                replacement = RuleExpr.Binary("shl", RuleExpr.Meta("x"), RuleExpr.Unary("log2", RuleExpr.Literal(BigInteger.valueOf(4)))),
                guard = RuleGuard("integer", "x"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            SimpleTheoremProver.prove(
                match = RuleExpr.Binary("mul", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.TWO)),
                replacement = RuleExpr.Meta("x"),
                guards = listOf(RuleGuard("integer", "x"), RuleGuard("unsigned", "x")),
            )
        }
    }

    @Test
    fun obligationsAreStructuredAndSharedWithRuntimeSchemas() {
        for (schema in CoreRuleSchema.entries) {
            assertEquals(schema.obligations, SimpleTheoremProver.prove(schema).obligations)
        }
        val general = CoreRuleSchema.INT_MUL_POW2_SHL.obligations
        assertTrue(ProofObligation.PowerOfTwoConstant("c") in general)
        assertTrue(general.any { it is ProofObligation.ShiftBound && it.amount == ShiftAmount.Log2("c") })
        val exact = CoreRuleSchema.INT_MUL_TWO_SHL_ONE.obligations
        assertTrue(exact.any { it is ProofObligation.ShiftBound && it.amount == ShiftAmount.Literal(BigInteger.ONE) })
    }

    @Test
    fun certificateUsesTheActualShiftBound() {
        val proof = SimpleTheoremProver.prove(
            match = RuleExpr.Binary("mul", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.valueOf(4))),
            replacement = RuleExpr.Binary("shl", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.TWO)),
            guard = RuleGuard("integer", "x"),
        )
        assertEquals("(wrap[N] (* 4 x))", proof.canonical)
        assertTrue("移位量 2 满足 2 < N，不属于 poison" in proof.assumptions)
        assertTrue(proof.assumptions.none { "移位量 1" in it })
    }

    @Test
    fun wrongShiftAmountProducesDifferentNormalFormsAndIsRejected() {
        val error = assertFailsWith<IllegalArgumentException> {
            SimpleTheoremProver.prove(
                match = RuleExpr.Binary("mul", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.TWO)),
                replacement = RuleExpr.Binary("shl", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.TWO)),
                guard = RuleGuard("integer", "x"),
            )
        }
        assertTrue("正规形式不同" in error.message!!)
    }

    @Test
    fun signedDivisionIsOutsideTheUnsignedProofModel() {
        val error = assertFailsWith<IllegalArgumentException> {
            SimpleTheoremProver.prove(
                match = RuleExpr.Binary("div", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.TWO)),
                replacement = RuleExpr.Binary("shr", RuleExpr.Meta("x"), RuleExpr.Literal(BigInteger.ONE)),
                guard = RuleGuard("integer", "x"),
            )
        }
        assertTrue("无符号" in error.message!!)
    }

    @Test
    fun partialOperationCannotBeHiddenInsideAnIdentity() {
        val division = RuleExpr.Binary("div", RuleExpr.Meta("x"), RuleExpr.Meta("x"))
        val oneDivision = RuleExpr.Binary("div", RuleExpr.Literal(BigInteger.ONE), RuleExpr.Meta("x"))
        for ((match, replacement) in listOf(
            RuleExpr.Binary("sub", division, division) to RuleExpr.Literal(BigInteger.ZERO),
            RuleExpr.Binary("mul", RuleExpr.Literal(BigInteger.ZERO), RuleExpr.Meta("x")) to
                RuleExpr.Binary("mul", RuleExpr.Literal(BigInteger.ZERO), oneDivision),
        )) {
            val error = assertFailsWith<IllegalArgumentException> {
                SimpleTheoremProver.prove(match, replacement, RuleGuard("unsigned", "x"))
            }
            assertTrue("根部" in error.message!!)
        }
    }

    @Test
    fun unboundMetavariableIsRejected() {
        val error = assertFailsWith<IllegalArgumentException> {
            SimpleTheoremProver.prove(
                match = RuleExpr.Binary("add", RuleExpr.Meta("y"), RuleExpr.Literal(BigInteger.ZERO)),
                replacement = RuleExpr.Meta("y"),
                guard = RuleGuard("integer", "x"),
            )
        }
        assertTrue("未受 guard 约束" in error.message!!)
    }
}
