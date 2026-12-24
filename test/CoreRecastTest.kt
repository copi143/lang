package lumos

import lumos.ast.BinOp
import lumos.ast.NumArith
import lumos.ast.SemaType
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIntLit
import lumos.core.passes.CoreWalk
import lumos.core.passes.RecastOptimize
import lumos.entry.Compiler
import lumos.recast.core.VerifiedCoreRules
import lumos.shared.diag.Span
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** 构建期已验证规则进入 CorePipeline 后的结构与双后端行为测试。 */
class CoreRecastTest : LumosTest() {
    private val source = """
        fun addId(x: i32) -> i32 { return x + 0 }
        fun subId(x: u64) -> u64 { return x - 0 }
        fun mulId(x: i64) -> i64 { return x * 1 }
        fun double(x: i32) -> i32 { return x * 2 }
        fun doubleOdd(x: i24) -> i24 { return x * 2 }
        fun times16(x: i24) -> i24 { return x * 16 }
        fun halve(x: u64) -> u64 { return x / 2 }
        fun halveWide(x: u72) -> u72 { return x / 2 }
        fun divide16(x: u72) -> u72 { return x / 16 }
        fun floatId(x: f64) -> f64 { return x + 0.0 }
        act emit(x: i32) -> i32 {
            print(x)
            return x
        }
        act main -> i32 {
            print(addId(7))
            print(subId(8))
            print(mulId(9))
            print(emit(10) + 0)
            print(emit(11) * 1)
            print(double(-6))
            print(double(2147483647))
            print(doubleOdd(8388607))
            print(times16(524288))
            print(halve(9))
            print(halve(18446744073709551615))
            print(halveWide(1180591620717411303424))
            print(divide16(1180591620717411303439))
            return 0
        }
    """.trimIndent()

    @Test
    fun builtInRegistryIsPackagedWithoutRawProofInputs() {
        assertEquals(listOf(
            "int_add_zero", "int_sub_zero", "int_mul_one", "int_mul_two_shl_one", "uint_div_two_shr_one",
            "int_mul_pow2_shl", "uint_div_pow2_shr",
        ), VerifiedCoreRules.load().map { it.name })
        assertNull(javaClass.getResource("/recast/core/int-identities.lr"))
        assertTrue(javaClass.getResource("/META-INF/lumos/recast/verified-rules.bin") != null)
        assertEquals(
            1,
            javaClass.classLoader.getResources("META-INF/lumos/recast/verified-rules.bin").asSequence().count(),
        )
    }

    @Test
    fun integerIdentitiesAndStrengthReductionAreApplied() {
        val core = Compiler().lowerToCore(source)
        val add = core.functions.single { it.name == "addId" }
        val sub = core.functions.single { it.name == "subId" }
        val mul = core.functions.single { it.name == "mulId" }
        val double = core.functions.single { it.name == "double" }
        val doubleOdd = core.functions.single { it.name == "doubleOdd" }
        val times16 = core.functions.single { it.name == "times16" }
        val halve = core.functions.single { it.name == "halve" }
        val halveWide = core.functions.single { it.name == "halveWide" }
        val divide16 = core.functions.single { it.name == "divide16" }
        assertFalse(binaryOps(add).any { it == BinOp.Add })
        assertFalse(binaryOps(sub).any { it == BinOp.Sub })
        assertFalse(binaryOps(mul).any { it == BinOp.Mul })
        assertFalse(binaryOps(double).any { it == BinOp.Mul })
        assertTrue(binaryOps(double).any { it == BinOp.Shl })
        assertTrue(binaryOps(doubleOdd).any { it == BinOp.Shl })
        assertTrue(4.toBigInteger() in shiftAmounts(times16))
        assertFalse(binaryOps(halve).any { it == BinOp.Div })
        assertTrue(binaryOps(halve).any { it == BinOp.Shr })
        assertTrue(binaryOps(halveWide).any { it == BinOp.Shr })
        assertTrue(4.toBigInteger() in shiftAmounts(divide16))
    }

    @Test
    fun floatIdentityIsNotAnIntegerRuleMatch() {
        val core = Compiler().lowerToCore(source)
        val float = core.functions.single { it.name == "floatId" }
        assertTrue(binaryOps(float).any { it == BinOp.Add })
    }

    @Test
    fun equivalentRewritePreservesEffectsAndResultsOnBothBackends() {
        val expected = "7\n8\n9\n10\n10\n11\n11\n-12\n-2\n-2\n-8388608\n4\n9223372036854775807\n590295810358705651712\n73786976294838206464\n"
        val previous = System.getProperty("lang.opt.recast")
        try {
            System.clearProperty("lang.opt.recast")
            val on = runProgram(source)
            assertEquals(expected, on)
            assertEquals(expected, JvmTestSupport.run(source))

            System.setProperty("lang.opt.recast", "false")
            val off = runProgram(source)
            val offJvm = JvmTestSupport.run(source)
            assertEquals(expected, off)
            assertEquals(expected, offJvm)
            assertEquals(on, off)
        } finally {
            if (previous == null) System.clearProperty("lang.opt.recast") else System.setProperty("lang.opt.recast", previous)
        }
    }

    @Test
    fun noMatchReturnsTheOriginalProgram() {
        val core = Compiler().lowerToCore("act main -> i32 { return 0 }")
        assertSame(core, RecastOptimize(core).lower())
    }

    @Test
    fun runtimeRuleRejectsTypesOutsideTheProofDomain() {
        val rule = VerifiedCoreRules.load().single { it.name == "int_add_zero" }
        fun binary(result: SemaType, left: SemaType, right: SemaType): Pair<CoreBinaryExpr, CoreIntLit> {
            val leftExpr = CoreIntLit(BigInteger.ONE, null, left, Span.none)
            val rightExpr = CoreIntLit(BigInteger.ZERO, null, right, Span.none)
            return CoreBinaryExpr(BinOp.Add, leftExpr, rightExpr, result, Span.none) to leftExpr
        }

        val valid = binary(SemaType.I32, SemaType.I32, SemaType.I32)
        assertSame(valid.second, rule.rewrite(valid.first))
        assertNull(rule.rewrite(binary(SemaType.F64, SemaType.I32, SemaType.I32).first))
        assertNull(rule.rewrite(binary(SemaType.I32, SemaType.I64, SemaType.I32).first))
        assertNull(rule.rewrite(binary(SemaType.I32, SemaType.I32, SemaType.I64).first))
        for (type in listOf(
            SemaType.Bits(32, bitwise = true, shift = true, arith = NumArith.None),
            SemaType.Bits(0, bitwise = true, shift = true, arith = NumArith.Signed),
            SemaType.Bits(1, bitwise = true, shift = true, arith = NumArith.Signed),
            SemaType.Bits(65537, bitwise = true, shift = true, arith = NumArith.Signed),
        )) {
            assertNull(rule.rewrite(binary(type, type, type).first))
        }
    }

    @Test
    fun strengthReductionRequiresShiftCapabilityAndInRangeWidth() {
        val rule = VerifiedCoreRules.load().single { it.name == "int_mul_two_shl_one" }
        fun binary(type: SemaType): CoreBinaryExpr {
            val left = CoreIntLit(BigInteger.valueOf(3), null, type, Span.none)
            val right = CoreIntLit(BigInteger.TWO, null, type, Span.none)
            return CoreBinaryExpr(BinOp.Mul, left, right, type, Span.none)
        }

        val valid = binary(SemaType.I32)
        val shifted = rule.rewrite(valid) as CoreBinaryExpr
        assertEquals(BinOp.Shl, shifted.op)
        assertSame(valid.left, shifted.left)
        assertEquals(BigInteger.ONE, (shifted.right as CoreIntLit).value)

        assertNull(rule.rewrite(binary(SemaType.Bits(2, bitwise = true, shift = true, arith = NumArith.Signed))))
        val unsignedTwo = SemaType.Bits(2, bitwise = true, shift = true, arith = NumArith.Unsigned)
        assertTrue(rule.rewrite(binary(unsignedTwo)) is CoreBinaryExpr)
        assertNull(rule.rewrite(binary(SemaType.F64)))
        for (type in listOf(
            SemaType.Bits(32, bitwise = true, shift = false, arith = NumArith.Signed),
            SemaType.Bits(1, bitwise = true, shift = true, arith = NumArith.Signed),
        )) {
            assertNull(rule.rewrite(binary(type)))
        }
    }

    @Test
    fun unsignedDivisionStrengthReductionRejectsSignedAndInvalidShiftTypes() {
        val rule = VerifiedCoreRules.load().single { it.name == "uint_div_two_shr_one" }
        fun binary(type: SemaType): CoreBinaryExpr {
            val left = CoreIntLit(BigInteger.valueOf(9), null, type, Span.none)
            val right = CoreIntLit(BigInteger.TWO, null, type, Span.none)
            return CoreBinaryExpr(BinOp.Div, left, right, type, Span.none)
        }

        val shifted = rule.rewrite(binary(SemaType.USIZE)) as CoreBinaryExpr
        assertEquals(BinOp.Shr, shifted.op)
        assertEquals(BigInteger.ONE, (shifted.right as CoreIntLit).value)
        assertNull(rule.rewrite(binary(SemaType.I32)))
        for (type in listOf(
            SemaType.Bits(64, bitwise = true, shift = false, arith = NumArith.Unsigned),
            SemaType.Bits(1, bitwise = true, shift = true, arith = NumArith.Unsigned),
        )) {
            assertNull(rule.rewrite(binary(type)))
        }
    }

    @Test
    fun powerOfTwoRulesComputeShiftAndRejectOtherConstants() {
        val multiply = VerifiedCoreRules.load().single { it.name == "int_mul_pow2_shl" }
        val divide = VerifiedCoreRules.load().single { it.name == "uint_div_pow2_shr" }
        fun binary(op: BinOp, constant: Long, type: SemaType): CoreBinaryExpr {
            val left = CoreIntLit(BigInteger.valueOf(5), null, type, Span.none)
            val right = CoreIntLit(BigInteger.valueOf(constant), null, type, Span.none)
            return CoreBinaryExpr(op, left, right, type, Span.none)
        }

        val by4 = multiply.rewrite(binary(BinOp.Mul, 4, SemaType.I32)) as CoreBinaryExpr
        assertEquals(BinOp.Shl, by4.op)
        assertEquals(BigInteger.TWO, (by4.right as CoreIntLit).value)
        val by16 = multiply.rewrite(binary(BinOp.Mul, 16, SemaType.I32)) as CoreBinaryExpr
        assertEquals(BigInteger.valueOf(4), (by16.right as CoreIntLit).value)
        val by2 = multiply.rewrite(binary(BinOp.Mul, 2, SemaType.I32)) as CoreBinaryExpr
        assertEquals(BigInteger.ONE, (by2.right as CoreIntLit).value)
        val signedI8 = SemaType.Bits(8, bitwise = true, shift = true, arith = NumArith.Signed)
        val signedMaxShift = multiply.rewrite(binary(BinOp.Mul, 64, signedI8)) as CoreBinaryExpr
        assertEquals(BigInteger.valueOf(6), (signedMaxShift.right as CoreIntLit).value)
        val unsignedMaxShift = divide.rewrite(binary(BinOp.Div, 128, SemaType.U8)) as CoreBinaryExpr
        assertEquals(BigInteger.valueOf(7), (unsignedMaxShift.right as CoreIntLit).value)
        val div16 = divide.rewrite(binary(BinOp.Div, 16, SemaType.USIZE)) as CoreBinaryExpr
        assertEquals(BinOp.Shr, div16.op)
        assertEquals(BigInteger.valueOf(4), (div16.right as CoreIntLit).value)

        for (constant in listOf(0L, 1L, 3L)) {
            assertNull(multiply.rewrite(binary(BinOp.Mul, constant, SemaType.I32)))
            assertNull(divide.rewrite(binary(BinOp.Div, constant, SemaType.USIZE)))
        }
        assertNull(multiply.rewrite(binary(BinOp.Mul, 4, SemaType.Bits(2, true, true, NumArith.Signed))))
        assertNull(multiply.rewrite(binary(BinOp.Mul, 4, SemaType.Bits(2, true, true, NumArith.Unsigned))))
        assertNull(divide.rewrite(binary(BinOp.Div, 4, SemaType.I32)))
        assertNull(divide.rewrite(binary(BinOp.Div, 4, SemaType.Bits(8, true, false, NumArith.Unsigned))))
        val mismatched = binary(BinOp.Div, 4, SemaType.USIZE).copy(
            right = CoreIntLit(BigInteger.valueOf(4), null, SemaType.I64, Span.none),
        )
        assertNull(divide.rewrite(mismatched))
    }

    @Test
    fun unchangedFunctionsKeepIdentityWhenAnotherFunctionChanges() {
        val src = """
            fun addId(x: i32) -> i32 { return x + 0 }
            fun plain(x: i32) -> i32 { return x + 1 }
            act main -> i32 { return addId(1) + plain(2) }
        """.trimIndent()
        val previous = System.getProperty("lang.opt.recast")
        val core = try {
            System.setProperty("lang.opt.recast", "false")
            Compiler().lowerToCore(src)
        } finally {
            if (previous == null) System.clearProperty("lang.opt.recast") else System.setProperty("lang.opt.recast", previous)
        }
        val optimized = RecastOptimize(core).lower()
        assertNotSame(
            core.functions.single { it.name == "addId" },
            optimized.functions.single { it.name == "addId" },
        )
        assertSame(core.functions.single { it.name == "plain" }, optimized.functions.single { it.name == "plain" })
        assertSame(core.functions.single { it.name == "main" }, optimized.functions.single { it.name == "main" })
    }

    private fun shiftAmounts(function: CoreFunction): List<BigInteger> {
        val out = mutableListOf<BigInteger>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is CoreBinaryExpr && expr.op in setOf(BinOp.Shl, BinOp.Shr)) {
                    (expr.right as? CoreIntLit)?.let { out += it.value }
                }
                super.walkExpr(expr)
            }
        }.walkBlock(function.body)
        return out
    }

    private fun binaryOps(function: CoreFunction): List<BinOp> {
        val out = mutableListOf<BinOp>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreBinaryExpr) out += expr.op
                super.walkExpr(expr)
            }
        }.walkBlock(function.body)
        return out
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(11)
}
