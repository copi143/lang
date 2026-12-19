package lumos

import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreTrapExpr
import lumos.core.passes.CoreWalk
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CheckedArithmeticTest : LumosTest() {
    private val safeSource = """
        @checked
        fun safeInc(x: i32) -> i32 {
            if x < 2147483647 { return x + 1 }
            return x
        }
        @checked
        fun safeAdd(x: i32, y: i32) -> i32 {
            if x >= 0 && y >= 0 && x <= 100 && y <= 100 { return x + y }
            return 0
        }
        @checked
        fun safeUnsigned(x: u8) -> u8 {
            if x < 255 { return x + 1 }
            return x
        }
        @checked
        fun safeOddWidth(x: i24) -> i24 {
            if x < 8388607 { return x + 1 }
            return x
        }
        act main -> i32 {
            print(safeInc(4))
            print(safeInc(2147483647))
            print(safeAdd(5, 6))
            print(safeUnsigned(3))
            print(safeUnsigned(255))
            print(safeOddWidth(41))
            print(safeOddWidth(8388607))
            return 0
        }
    """.trimIndent()

    @Test
    fun checkedSafeOperationsHaveNoTrapAndRunOnBothBackends() {
        val expected = "5\n2147483647\n11\n4\n255\n42\n8388607\n"
        val core = Compiler().lowerToCore(safeSource)
        for (name in listOf("safeInc", "safeAdd", "safeUnsigned", "safeOddWidth")) {
            assertEquals(0, trapCount(core.functions.single { it.name == name }))
        }
        assertEquals(expected, runProgram(safeSource))
        assertEquals(expected, JvmTestSupport.run(safeSource))
    }

    @Test
    fun checkedOverflowTrapsOnBothBackends() {
        for ((source, message) in listOf(
            """
            @checked
            fun f(x: i32) -> i32 { return x + 1 }
            act main -> i32 { print(f(2147483647)); return 0 }
            """ to "Add overflow",
            """
            @checked
            fun f(x: i32, y: i32) -> i32 { return x * y }
            act main -> i32 { print(f(50000, 50000)); return 0 }
            """ to "Mul overflow",
            """
            @checked
            fun f(x: i32) -> i32 { return x - 1 }
            act main -> i32 { print(f(-2147483647 - 1)); return 0 }
            """ to "Sub overflow",
        )) {
            val src = source.trimIndent()
            this runProc src trap message
            val jvm = JvmTestSupport.runRaw(src)
            assertTrue(jvm.code != 0, "$message should trap on JVM")
            assertTrue(message in jvm.merged, "$message on JVM: ${jvm.merged}")
        }
    }

    @Test
    fun rawWrapFunctionsRemainUnchanged() {
        val src = """
            fun rawInc(x: i32) -> i32 { return x + 1 }
            act main -> i32 { print(rawInc(2147483647)); return 0 }
        """.trimIndent()
        assertEquals("-2147483648\n", runProgram(src))
        assertEquals("-2147483648\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedStructureMatchesProof() {
        val src = """
            @checked
            fun safe(x: i32) -> i32 {
                if x < 2147483647 { return x + 1 }
                return x
            }
            @checked
            fun unsafe(x: i32) -> i32 { return x + 1 }
            act main -> i32 { return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        assertEquals(0, trapCount(core.functions.single { it.name == "safe" }))
        assertTrue(trapCount(core.functions.single { it.name == "unsafe" }) > 0)
    }

    @Test
    fun checkedOnlyHandlesIntegerOperations() {
        val src = """
            @checked
            fun f(x: f64) -> f64 { return x + 1.0 }
            act main -> i32 { print(f(1.5)); return 0 }
        """.trimIndent()
        assertEquals("2.5\n", runProgram(src))
        assertEquals("2.5\n", JvmTestSupport.run(src))
        val core = Compiler().lowerToCore(src)
        assertEquals(0, trapCount(core.functions.single { it.name == "f" }))
    }

    @Test
    fun checkedAnnotationRejectsDefAndFfi() {
        this run "@checked def f(x: i32) -> i32 { return x + 1 }" compile "@checked 目前只支持 fun/act 语言内函数"
        this run "@checked @normal ffi fun f(x: i32) -> i32" compile "@checked 目前只支持 fun/act 语言内函数"
    }

    @Test
    fun checkedLambdaIsRejected() {
        this run "fun f() { val g = lambda @checked { *x: i32 -> x + 1 } }" compile "@checked 目前只支持 fun/act 声明，暂不支持 lambda"
    }

    @Test
    fun checkedExtendedOpsRunOnBothBackends() {
        val src = """
            fun minI32() -> i32 { return -2147483647 - 1 }
            @checked
            fun neg(x: i32) -> i32 { return -x }
            @checked
            fun div2(x: i32) -> i32 { return x / 2 }
            @checked
            fun divm(x: i32, y: i32) -> i32 { return x / y }
            @checked
            fun modm(x: i32, y: i32) -> i32 { return x % y }
            @checked
            fun shl(x: i32, k: i32) -> i32 { return x << k }
            @checked
            fun shr(x: i32, k: i32) -> i32 { return x >> k }
            @checked
            fun toU8(x: i32) -> u8 { return x to u8 }
            @checked
            fun widen(x: u8) -> u32 { return x as u32 }
            act main -> i32 {
                print(neg(-5))
                print(div2(7))
                print(divm(7, 2))
                print(modm(7, 3))
                print(shl(1, 30))
                print(shr(16, 2))
                print(shr(minI32(), 31))
                print(toU8(100))
                print(widen(255))
                return 0
            }
        """.trimIndent()
        val expected = "5\n3\n3\n1\n1073741824\n4\n-1\n100\n255\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedExtendedOpsProvenSafeHaveNoTrap() {
        val src = """
            @checked
            fun safeShl(x: i32) -> i32 {
                if x >= 0 && x < 1000 { return x << 10 }
                return 0
            }
            @checked
            fun safeShr(x: i32, k: i32) -> i32 {
                if k >= 0 && k < 32 { return x >> k }
                return 0
            }
            @checked
            fun safeCast(x: i32) -> u8 {
                if x >= 0 && x <= 255 { return x to u8 }
                return 0
            }
            @checked
            fun widen(x: u8) -> u32 { return x as u32 }
            @checked
            fun safeDiv(x: i32) -> i32 { return x / 2 }
            @checked
            fun safeNeg(x: i32) -> i32 {
                if x > -2147483647 - 1 { return -x }
                return 0
            }
            act main -> i32 {
                print(safeShl(999))
                print(safeShr(16, 2))
                print(safeShr(16, 99))
                print(safeCast(255))
                print(safeCast(300))
                print(widen(255))
                print(safeDiv(7))
                print(safeNeg(-5))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        for (name in listOf("safeShl", "safeShr", "safeCast", "widen", "safeDiv", "safeNeg")) {
            assertEquals(0, trapCount(core.functions.single { it.name == name }), "$name 应被证明安全")
        }
        val expected = "1022976\n4\n0\n255\n0\n255\n3\n5\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedExtendedOverflowTrapsOnBothBackends() {
        for ((source, message) in listOf(
            """
            @checked
            fun f(x: i32) -> u8 { return x to u8 }
            act main -> i32 { print(f(300)); return 0 }
            """ to "Cast overflow",
            """
            @checked
            fun f(x: i32) -> u32 { return x bitcast u32 }
            act main -> i32 { print(f(-1)); return 0 }
            """ to "Cast overflow",
            """
            @checked
            fun f(x: u32) -> i32 { return x bitcast i32 }
            act main -> i32 { print(f(2147483648)); return 0 }
            """ to "Cast overflow",
            """
            @checked
            fun f(x: i32, k: i32) -> i32 { return x << k }
            act main -> i32 { print(f(1, 31)); return 0 }
            """ to "Shl overflow",
            """
            @checked
            fun f(x: u8) -> u8 { return x << 4 }
            act main -> i32 { print(f(255)); return 0 }
            """ to "Shl overflow",
            """
            @checked
            fun f(x: i32, k: i32) -> i32 { return x << k }
            act main -> i32 { print(f(1, 32)); return 0 }
            """ to "shift amount out of range",
            """
            @checked
            fun f(x: i32, k: i32) -> i32 { return x >> k }
            act main -> i32 { print(f(1, -1)); return 0 }
            """ to "shift amount out of range",
            """
            fun minI32() -> i32 { return -2147483647 - 1 }
            @checked
            fun f(x: i32, y: i32) -> i32 { return x / y }
            act main -> i32 { print(f(minI32(), -1)); return 0 }
            """ to "Div overflow",
            """
            fun minI32() -> i32 { return -2147483647 - 1 }
            @checked
            fun f(x: i32, y: i32) -> i32 { return x % y }
            act main -> i32 { print(f(minI32(), -1)); return 0 }
            """ to "Mod overflow",
            """
            fun minI32() -> i32 { return -2147483647 - 1 }
            @checked
            fun f(x: i32) -> i32 { return -x }
            act main -> i32 { print(f(minI32())); return 0 }
            """ to "Negation overflow",
        )) {
            val src = source.trimIndent()
            this runProc src trap message
            val jvm = JvmTestSupport.runRaw(src)
            assertTrue(jvm.code != 0, "$message should trap on JVM")
            assertTrue(message in jvm.merged, "$message on JVM: ${jvm.merged}")
        }
    }

    private fun trapCount(function: CoreFunction): Int {
        var count = 0
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is CoreTrapExpr) count++
                super.walkExpr(expr)
            }
        }.walkBlock(function.body)
        return count
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(11)
}
