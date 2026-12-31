package lumos

import lumos.ast.BinOp
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreTrapExpr
import lumos.core.passes.CoreWalk
import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Severity
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diag
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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

    @Test
    fun checkedRequiresEnablesBodyProof() {
        val src = """
            @checked
            @requires(a >= 0 && b >= 0 && a <= 100 && b <= 100)
            fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 {
                print(add(3, 4))
                print(add(100, 100))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // trap 恰好 1 个 = @requires 的入口检查;函数体 a + b 被前提证明,无 overflow 检查。
        assertEquals(1, trapCount(core.functions.single { it.name == "add" }), "requires 前提应使函数体可证")
        val expected = "7\n200\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedRequiresViolatedTrapsOnBothBackends() {
        for ((source, message) in listOf(
            // 前提在入口被验证:违反即 trap,体内运算不执行
            // (前提收窄后 a + 2147483547 ∈ [2147483547, 2147483647] 可证,体内无检查)
            """
            @checked
            @requires(a >= 0 && a <= 100)
            fun add(a: i32) -> i32 { return a + 2147483547 }
            act main -> i32 { print(add(101)); return 0 }
            """ to "requires violated",
            // 一元负号的前提:x >= 0 时 -x 只有 0 越界,requires 排除后可证
            """
            @checked
            @requires(a >= 0)
            fun neg(a: i32) -> i32 { return -a }
            act main -> i32 { print(neg(0 - 1)); return 0 }
            """ to "requires violated",
        )) {
            val src = source.trimIndent()
            this runProc src trap message
            val jvm = JvmTestSupport.runRaw(src)
            assertTrue(jvm.code != 0, "$message should trap on JVM")
            assertTrue(message in jvm.merged, "$message on JVM: ${jvm.merged}")
        }
    }

    @Test
    fun checkedRequiresMultipleClausesCompose() {
        val src = """
            @checked
            @requires(a >= 0)
            @requires(a <= 100)
            fun f(a: i32) -> i32 { return a * 2 }
            act main -> i32 { print(f(50)); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // trap 恰好 2 个 = 两条 @requires 的入口检查;函数体 a * 2 被组合前提证明。
        assertEquals(2, trapCount(core.functions.single { it.name == "f" }))
        assertEquals("100\n", runProgram(src))
        assertEquals("100\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedRequiresPlacementAndTypeAreValidated() {
        this run """
            @requires(x >= 0)
            fun f(x: i32) -> i32 { return x }
        """.trimIndent() compile "@requires 只能与 @checked 搭配使用"
        this run """
            @checked
            @requires(x >= 0)
            def g(x: i32) -> i32 { return x }
        """.trimIndent() compile "@requires 目前只支持 @checked 的 fun/act 语言内函数"
        this run """
            @checked
            @requires(x)
            fun h(x: i32) -> i32 { return x }
        """.trimIndent() compile "@requires 的条件必须是 Bool"
        this run """
            @checked
            @requires(y >= 0)
            fun k(x: i32) -> i32 { return x }
        """.trimIndent() compile "未定义"
    }

    @Test
    fun contractConditionsBindParamsAsVal() {
        // @requires/@ensures 条件内参数按 val 绑定:传给 inout/var 形参被现有可写绑定检查拒绝
        val bump = "fun bump(inout x: i32) -> i32 { x = x + 1; return x }"
        this run """
            $bump
            @checked
            @requires(bump(x) >= 0)
            fun f(inout x: i32) -> i32 { return x }
        """.trimIndent() compile "inout 实参必须是可写绑定"
        this run """
            $bump
            @checked
            @ensures(bump(x) >= 0)
            fun f(inout x: i32) -> i32 { return x }
        """.trimIndent() compile "inout 实参必须是可写绑定"
        // 纯条件照常通过,函数体内 inout 参数仍可写
        val ok = """
            $bump
            @checked
            @requires(x >= 0)
            @ensures(result >= x)
            fun f(inout x: i32) -> i32 { x = bump(x); return x }
            act main -> i32 { var v = 1; print(f(v)); return 0 }
        """.trimIndent()
        assertEquals("2\n", runProgram(ok))
        assertEquals("2\n", JvmTestSupport.run(ok))
    }

    @Test
    fun contractConditionsAreCheckedAsFunContext() {
        // 契约条件当作 fun 体内的表达式检查:所属函数是 act 时也一样,条件里的 act 调用、身份对象
        // 写入按效果规则拒绝——条件在入口/出口检查时求值,副作用会真的发生
        val noise = "act noise(x: i32) -> i32 { print(x); return x }"
        this run """
            $noise
            @checked
            @requires(noise(x) >= 0)
            act f(x: i32) -> i32 { return x }
        """.trimIndent() compile "契约条件只读(按 fun 语境检查):不能调用 act（noise）"
        this run """
            $noise
            @checked
            @ensures(noise(result) >= 0)
            act f(x: i32) -> i32 { return x }
        """.trimIndent() compile "契约条件只读(按 fun 语境检查):不能调用 act（noise）"
        // 经 mut 盒:把参数盒传给改写它的 act
        this run """
            act bumpBox(b: mut[i32]) { b[] = b[] + 1 }
            @checked
            @requires((run { -> bumpBox(b); b[] }) >= 0)
            act f(b: mut[i32]) -> i32 { return b[] }
        """.trimIndent() compile "契约条件只读(按 fun 语境检查):不能调用 act（bumpBox）"
        // 条件里直接写参数盒的内容
        this run """
            @checked
            @requires((run { -> b[] = 5; true }))
            act f(b: mut[i32]) -> i32 { return b[] }
        """.trimIndent() compile "契约条件只读(按 fun 语境检查):不能写身份对象"
        // 纯条件照常通过:act 的契约条件可以调用 fun 与 def;函数体内的效果规则不变
        val ok = """
            fun pure(x: i32) -> i32 { return x * 2 }
            def limit() -> i32 = 100
            act noise(x: i32) -> i32 { print(x); return x }
            @checked
            @requires(pure(x) >= 0 && x < limit())
            @ensures(result >= x)
            act f(x: i32) -> i32 {
                noise(x)
                return x + 1
            }
            act main -> i32 { print(f(3)); return 0 }
        """.trimIndent()
        assertEquals("3\n4\n", runProgram(ok))
        assertEquals("3\n4\n", JvmTestSupport.run(ok))
    }

    @Test
    fun checkedEnsuresPropagatesFactsToCaller() {
        val src = """
            @checked
            @ensures(result >= 0 && result <= 100)
            fun bounded(x: i32) -> i32 {
                if x >= 0 && x <= 100 { return x }
                return 0
            }
            @checked
            fun caller(x: i32) -> i32 {
                val b = bounded(x)
                return b * 2
            }
            act main -> i32 {
                print(caller(50))
                print(caller(0 - 5))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // caller 的 b * 2 被 ensures 契约证明:无检查。bounded 每个成功出口 1 条验证。
        assertEquals(0, trapCount(core.functions.single { it.name == "caller" }), "ensures 契约应使调用点可证")
        assertEquals(2, trapCount(core.functions.single { it.name == "bounded" }))
        val expected = "100\n0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedEnsuresViolatedTrapsOnBothBackends() {
        for ((source, message) in listOf(
            // 单出口:返回值违反后置条件
            """
            @checked
            @ensures(result >= 0)
            fun broken(x: i32) -> i32 { return x }
            act main -> i32 { print(broken(0 - 5)); return 0 }
            """ to "ensures violated",
            // 多出口:第二处 return 违反(契约对每个成功出口验证)
            """
            @checked
            @ensures(result >= 0)
            fun bad(x: i32) -> i32 {
                if x > 0 { return x }
                return x
            }
            act main -> i32 { print(bad(0 - 1)); return 0 }
            """ to "ensures violated",
        )) {
            val src = source.trimIndent()
            this runProc src trap message
            val jvm = JvmTestSupport.runRaw(src)
            assertTrue(jvm.code != 0, "$message should trap on JVM")
            assertTrue(message in jvm.merged, "$message on JVM: ${jvm.merged}")
        }
    }

    @Test
    fun checkedEnsuresPlacementAndTypeAreValidated() {
        this run """
            @ensures(result >= 0)
            fun f(x: i32) -> i32 { return x }
        """.trimIndent() compile "@ensures 只能与 @checked 搭配使用"
        this run """
            @checked
            @ensures(result)
            fun g(x: i32) -> i32 { return x }
        """.trimIndent() compile "@ensures 的条件必须是 Bool"
    }

    @Test
    fun checkedInductionFactsEnableLoopProof() {
        val src = """
            @checked
            fun fill(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    for i in 0..n {
                        b[i] = i * 2
                    }
                }
                return b[3]
            }
            @checked
            fun fillWhile(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i * 2
                        i = i + n
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(fill(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                print(fillWhile(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // for 形态:下标与 i * 2 都被归纳事实证明,零检查;
        // while 形态步长是参数 n(值域 [0, 10] 可证非负、块内未改写),同样自动归纳。
        assertEquals(0, trapCount(core.functions.single { it.name == "fill" }), "for 循环应被归纳事实证明")
        assertEquals(0, trapCount(core.functions.single { it.name == "fillWhile" }), "命名步长应被自动归纳")
        val expected = "6\n0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedInductionFactsRequireUnmodifiedLoopVariable() {
        val src = """
            @checked
            fun rewritten(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    for i in 0..n {
                        i = i + 5
                        b[i] = 1
                    }
                }
                return 0
            }
            act main -> i32 { print(rewritten(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 2)); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 循环变量被体内改写:归纳失效,a[i] 下标不 proven(运行时检查保留)。
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "rewritten" }.body)
        assertTrue(proven.isNotEmpty() && proven.any { !it }, "改写循环变量后归纳事实应失效")
        assertEquals("0\n", runProgram(src))
        assertEquals("0\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedInductionLoopsRunOnBothBackends() {
        val src = """
            @checked
            fun sumTo(n: i32) -> i32 {
                var total = 0
                for i in 0..n {
                    total = total + i + 1
                }
                return total
            }
            act main -> i32 { print(sumTo(10)); print(sumTo(0)); return 0 }
        """.trimIndent()
        val expected = "55\n0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedAssertActsAsLoopInvariant() {
        val src = """
            @checked
            fun fillAssert(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        assert i >= 0 && i < 10
                        b[i] = i * 2
                        i = i + 1
                    }
                }
                return b[3]
            }
            @checked
            fun fillWhile(a: [i32, 10], n: i32) -> i32 {
                var b = a
                var k = opaqueStep()
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i * 2
                        i = i + k
                    }
                }
                return b[3]
            }
            fun opaqueStep() -> i32 { return 4 }
            act main -> i32 {
                print(fillAssert(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                print(fillWhile(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // assert 条件事实让下标与算术可证:仅剩 assert 自身的 trap;
        // 无 assert 的 while 形态:步长来自不透明调用(值域不可证非负),归纳
        // 不识别,下标不可证(运行时边界检查保留),乘法检查照插。
        assertEquals(1, trapCount(core.functions.single { it.name == "fillAssert" }), "assert 事实应消除循环内检查")
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "fillAssert" }.body)
        assertTrue(proven.all { it }, "assert 后下标应在界可证: $proven")
        val withoutAssert = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) withoutAssert += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "fillWhile" }.body)
        assertTrue(withoutAssert.any { !it }, "无 assert 的 while 下标应保守保留运行时检查")
        val expected = "6\n0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedAssertViolationTrapsOnBothBackends() {
        val src = """
            @checked
            fun bad(x: i32) -> i32 { assert x > 0; return x }
            act main -> i32 { print(bad(0 - 1)); return 0 }
        """.trimIndent()
        this runProc src trap "assertion failed"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "assertion should trap on JVM")
        assertTrue("assertion failed" in jvm.merged, "assertion on JVM: ${jvm.merged}")
    }

    @Test
    fun checkedAssertNarrowsFactsOutsideLoops() {
        val src = """
            @checked
            fun narrowed(x: i32) -> i32 {
                assert x >= 0 && x <= 100
                return x * 2
            }
            act main -> i32 { print(narrowed(5)); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        assertEquals(1, trapCount(core.functions.single { it.name == "narrowed" }), "assert 后 x * 2 应可证")
        assertEquals("10\n", runProgram(src))
        assertEquals("10\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedValFactsSurviveLoopWidening() {
        val src = """
            @checked
            fun fillVal(a: [i32, 10], n: i32) -> i32 {
                var b = a
                val limit = 10
                if n >= 0 && n <= limit {
                    var i = 0
                    while i < n {
                        assert i >= 0 && i < limit
                        b[i] = i * 2
                        i = i + 1
                    }
                }
                return b[3]
            }
            @checked
            fun fillVar(a: [i32, 10], n: i32) -> i32 {
                var b = a
                var limit = unknownCap()
                if n >= 0 && n <= limit {
                    var i = 0
                    while i < n {
                        assert i >= 0 && i < limit
                        b[i] = i * 2
                        i = i + 1
                    }
                }
                return b[3]
            }
        fun unknownCap() -> i32 { return 10 }
        act main -> i32 {
            print(fillVal(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
            print(fillVar(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
            return 0
        }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // val 边界:limit 事实跨宽化保留,assert 收窄生效——仅 assert 自身 1 个 trap,下标全 proven;
        // var 边界:limit 被写后事实宽化,收窄失效——乘法检查与运行时边界检查保留。
        // (从未被写的 var 由既有 effectivelyVal 优化降级为 val,同 val 行为。)
        assertEquals(1, trapCount(core.functions.single { it.name == "fillVal" }), "val 边界的不变量应可收窄")
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "fillVal" }.body)
        assertTrue(proven.all { it }, "val 边界下标应在界可证: $proven")
        assertTrue(trapCount(core.functions.single { it.name == "fillVar" }) > 1, "var 边界应保守保留检查")
        val expected = "6\n6\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedWhileTrailingIncrementIsAutoInduced() {
        val src = """
            @checked
            fun fill(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i * 2
                        i = i + 1
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(fill(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 通用 while 的末尾自增被自动归纳:无需 assert/for,下标与算术零检查
        assertEquals(0, trapCount(core.functions.single { it.name == "fill" }), "while 末尾自增应被自动归纳")
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "fill" }.body)
        assertTrue(proven.isNotEmpty() && proven.all { it }, "自动归纳下标应在界可证: $proven")
        assertEquals("6\n", runProgram(src))
        assertEquals("6\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedWhileNegativeStartMultiplicationIsNotInduced() {
        val src = """
            @checked
            fun negDoubling(a: [i32, 10], n: i32) -> i32 {
                var b = a
                var i = 0 - 1
                while i < n {
                    b[i] = i
                    i = i * 2
                }
                return b[3]
            }
            act main -> i32 { print(negDoubling(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4)); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 负初值的乘法更新:负值翻倍更负,单调前提不成立,不识别(保守),下标保留运行时检查
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "negDoubling" }.body)
        assertTrue(proven.any { !it }, "负初值乘法不应被归纳: $proven")
        this runProc src trap "index out of bounds"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "negative index should trap on JVM")
        assertTrue("index out of bounds" in jvm.merged, "negative index on JVM: ${jvm.merged}")
    }

    @Test
    fun checkedMultiplicativeAndDivisiveLoopsAreInduced() {
        val src = """
            @checked
            fun doubling(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 1
                    while i < n {
                        b[i] = i
                        i = i * 2
                    }
                }
                return b[3]
            }
            @checked
            fun halving(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n > 0 && n <= 10 {
                    var i = n
                    while i > 0 {
                        b[i - 1] = i
                        i = i / 2
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(doubling(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                print(halving(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 8))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 乘法(非负初值)与除法(正条件下界)的更新都满足单调前提:归纳覆盖
        for (name in listOf("doubling", "halving")) {
            assertEquals(0, trapCount(core.functions.single { it.name == name }), "$name 应被归纳证明")
            val proven = mutableListOf<Boolean>()
            object : CoreWalk() {
                override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                    if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                    super.walkLValue(lvalue)
                }
            }.walkBlock(core.functions.single { it.name == name }.body)
            assertTrue(proven.isNotEmpty() && proven.all { it }, "$name 下标应在界可证: $proven")
        }
        val expected = "0\n4\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedInductionCoversArbitraryStepAndBranch() {
        val src = """
            @checked
            fun stepTwo(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i * 2
                        i = i + 2
                    }
                }
                return b[1]
            }
            @checked
            fun branchInc(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i
                        if i > 2 { i = i + 1 }
                        i = i + 1
                    }
                }
                return b[1]
            }
            act main -> i32 {
                print(stepTwo(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                print(branchInc(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 步长 2 与分支内自增都保持单调不减:归纳覆盖。branchInc 的 b[i] = i 在
        // 自增之前,使用归纳区间;自增后的出口合并会把 i 并到 [1, 10],其后若有
        // 下标使用则正确地保守不证。
        for (name in listOf("stepTwo", "branchInc")) {
            assertEquals(0, trapCount(core.functions.single { it.name == name }), "$name 应被归纳证明")
            val proven = mutableListOf<Boolean>()
            object : CoreWalk() {
                override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                    if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                    super.walkLValue(lvalue)
                }
            }.walkBlock(core.functions.single { it.name == name }.body)
            assertTrue(proven.isNotEmpty() && proven.all { it }, "$name 下标应在界可证: $proven")
        }
        val expected = "0\n1\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedDescendingLoopIsAutoInduced() {
        val src = """
            @checked
            fun countdown(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n > 0 && n <= 10 {
                    var i = n
                    while i > 0 {
                        b[i - 1] = i
                        i = i - 1
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(countdown(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 减形态(Gt + Sub):i ∈ [1, n] → i - 1 ∈ [0, 9],下标在界可证、减法免检查
        assertEquals(0, trapCount(core.functions.single { it.name == "countdown" }), "递减循环应被归纳证明")
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "countdown" }.body)
        assertTrue(proven.isNotEmpty() && proven.all { it }, "递减归纳下标应在界可证: $proven")
        assertEquals("4\n", runProgram(src))
        assertEquals("4\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedRequiresWithLenPredicateProvesParameterIndex() {
        val src = """
            @checked
            @requires(i >= 0 && i < len(a))
            fun get(a: [i32, 10], i: i32) -> i32 { return a[i] }
            @checked
            fun bounded(k: i32) -> i32 {
                var v = array(k)
                if k > 0 && k <= 10 {
                    var j = 0
                    while j < len(v) {
                        assert j >= 0 && j < len(v)
                        v[j] = j
                        j = j + 1
                    }
                }
                return v[3]
            }
            act main -> i32 {
                print(get(#[1, 2, 3, 4, 5, 6, 7, 8, 9, 10], 3))
                print(bounded(8))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // len 谓词参与收窄:get 的参数下标被 requires 证明——
        // 恰 1 个 trap 即 @requires 的入口检查,a[i] 无运行时边界检查;
        // bounded 的 len(v) 事实来自 array(k) 的参数区间,配合 assert 可证。
        assertEquals(1, trapCount(core.functions.single { it.name == "get" }), "仅剩 requires 入口检查,参数下标应可证")
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreIndexExpr) proven += expr.boundsProven
                super.walkExpr(expr)
            }
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "get" }.body)
        assertTrue(proven.isNotEmpty() && proven.all { it }, "len 谓词下标应在界可证: $proven")
        val expected = "4\n3\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedRequiresLenPredicateEnablesTrustedVersion() {
        val src = """
            @checked
            @requires(i >= 0 && i < len(xs))
            fun get(xs: [i32], i: i32) -> i32 { return xs[i] }
            act main -> i32 {
                val v = array(8)
                val idx = 3
                print(get(v, idx))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 版本化判定把 @requires 的参数区间(经 len = k 收出的 i ∈ [0, k-1])
        // 作为前提传给 BoundsProve——动态数组参数的下标在 trusted 副本内免检查
        val trusted = core.functions.singleOrNull { it.name == "get\$trusted0" }
        assertTrue(trusted != null, "requires + LEN_CONST 实参应触发 trusted 版本化")
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreIndexExpr && (expr.receiver as? lumos.ast.core.CoreNameExpr)?.name == "xs") {
                    proven += expr.boundsProven
                }
                super.walkExpr(expr)
            }
        }.walkBlock(trusted!!.body)
        assertTrue(proven.isNotEmpty() && proven.all { it }, "trusted 副本的下标应被 requires 区间证明: $proven")
        // 原版函数保持运行时边界检查(非 trusted 调用方语义不变)
        val originalProven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreIndexExpr && (expr.receiver as? lumos.ast.core.CoreNameExpr)?.name == "xs") {
                    originalProven += expr.boundsProven
                }
                super.walkExpr(expr)
            }
        }.walkBlock(core.functions.single { it.name == "get" }.body)
        assertTrue(originalProven.any { !it }, "原版函数应保守保留运行时检查")
        assertEquals("0\n", runProgram(src))
        assertEquals("0\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedTrustedVersionStillValidatesRequires() {
        val src = """
            @checked
            @requires(i >= 0 && i < len(xs))
            fun get(xs: [i32], i: i32) -> i32 { return xs[i] }
            act main -> i32 {
                val v = array(8)
                val bad = 9
                print(get(v, bad))
                return 0
            }
        """.trimIndent()
        // trusted 副本继承 requires 入口检查(随 CheckedArithmetic 重写后的体拷贝):
        // 违反即 trap,与版本化免检查的边界检查互补
        this runProc src trap "requires violated"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "trusted 副本应在 JVM 上验证 requires")
        assertTrue("requires violated" in jvm.merged, "trusted 副本的 requires 验证: ${jvm.merged}")
    }

    @Test
    fun checkedActSupportsOverflowTraps() {
        val src = """
            @checked
            act tryAdd(x: i32) -> i32 {
                return x + 1
            }
            act main -> i32 {
                print(tryAdd(2147483647))
                return 0
            }
        """.trimIndent()
        // @checked 承诺 fun/act 语言内函数:act 与 fun 同一管线,溢出 trap 行为一致
        this runProc src trap "Add overflow"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "checked act 应在 JVM 上 trap")
        val safeSrc = """
            @checked
            act tryAdd(x: i32) -> i32 {
                return x + 1
            }
            act main -> i32 {
                print(tryAdd(41))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(safeSrc)
        assertEquals(1, trapCount(core.functions.single { it.name == "tryAdd" }), "act 的未证明运算保留检查")
        assertEquals("42\n", runProgram(safeSrc))
    }

    @Test
    fun checkedRequiresAndEnsuresComposeOnRecursion() {
        val src = """
            @checked
            @requires(n >= 0 && n <= 100)
            @ensures(result >= 0 && result <= n * n)
            fun squareSum(n: i32) -> i32 {
                if n == 0 { return 0 }
                val rest = squareSum(n - 1)
                return rest + n * 2 - 1
            }
            act main -> i32 {
                print(squareSum(3))
                print(squareSum(0))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        val fn = core.functions.single { it.name == "squareSum" }
        // 恰 3 个 trap:requires 入口检查 1 个 + 每个成功出口的 ensures 验证 2 个;
        // 递归调用的 ensures 事实收窄 rest,后续算术免溢出检查。
        assertEquals(3, trapCount(fn), "requires 入口 + ensures 出口应各就各位")
        // 数学闭环:1 + 3 + 5 = 9(平方和),递归调用点由 ensures 传播事实
        val expected = "9\n0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun recastRulesSkipCheckedFunctions() {
        val src = """
            fun wrapMul(x: i32) -> i32 { return x * 2 }
            @checked
            fun checkedMul(x: i32) -> i32 { return x * 2 }
            act main -> i32 {
                print(wrapMul(21))
                print(checkedMul(21))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // Recast 的 wrap 规则只作用于非 checked 函数:x * 2 → x << 1;
        // @checked 函数保持 Mul(其检查插入基于 Add/Sub/Mul 形态,重写会脱节)。
        fun shape(name: String): String {
            val ops = mutableListOf<String>()
            object : CoreWalk() {
                override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                    if (expr is lumos.ast.core.CoreBinaryExpr && expr.op in listOf(BinOp.Mul, BinOp.Shl)) {
                        ops += expr.op.name
                    }
                    super.walkExpr(expr)
                }
            }.walkBlock(core.functions.single { it.name == name }.body)
            return ops.joinToString(",")
        }
        assertEquals("Shl", shape("wrapMul"), "wrap 函数应被 Recast 优化为移位")
        assertEquals("Mul", shape("checkedMul"), "@checked 函数应保持乘法形态(Recast 跳过)")
        assertEquals("42\n42\n", runProgram(src))
        assertEquals("42\n42\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedContractDispatchPropagatesEnsures() {
        // 单层直调:实现函数的 @ensures 事实传播到调用点——实参收窄后
        // m ∈ [0, 100],m - a ⊆ i32 免溢出检查;无 ensures 的实现与泛型转发
        // (跨两层需中间函数自带 @ensures)都保守插检查。
        val src = """
            contract Max {
                max(a: Self, b: Self) -> Self
                bare(a: Self, b: Self) -> Self
            }
            @checked
            @ensures(result >= 0 && result >= a && result >= b)
            fun Max.max(a: i32, b: i32) -> i32 {
                if a >= b { return a }
                return b
            }
            @checked
            fun Max.bare(a: i32, b: i32) -> i32 {
                if a >= b { return a }
                return b
            }
            @checked
            fun viaGeneric[T: Max](a: T, b: T) -> T {
                return a.max(b)
            }
            @checked
            fun useMax(a: i32, b: i32) -> i32 {
                if a >= 0 && a <= 100 && b >= 0 && b <= 100 {
                    val m = a.max(b)
                    return m - a
                }
                return 0
            }
            @checked
            fun useBare(a: i32, b: i32) -> i32 {
                if a >= 0 && a <= 100 && b >= 0 && b <= 100 {
                    val m = a.bare(b)
                    return m - a
                }
                return 0
            }
            @checked
            fun useViaGeneric(a: i32, b: i32) -> i32 {
                if a >= 0 && a <= 100 && b >= 0 && b <= 100 {
                    val m = viaGeneric(a, b)
                    return m - a
                }
                return 0
            }
            act main -> i32 {
                print(useMax(3, 7))
                print(useBare(3, 7))
                print(useViaGeneric(3, 7))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // useMax:契约 ensures 传播,m - a 免检查;
        // useBare / useViaGeneric:无契约事实,m 事实全域,保守插检查(各 1 个)。
        assertEquals(0, trapCount(core.functions.single { it.name == "useMax" }), "契约 ensures 应传播到调用点")
        assertEquals(1, trapCount(core.functions.single { it.name == "useBare" }), "无 ensures 的实现应保守插检查")
        assertEquals(1, trapCount(core.functions.single { it.name == "useViaGeneric" }), "跨两层转发需中间函数自带 ensures")
        val expected = "4\n4\n4\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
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
    fun checkedMutArrayBoundsWithMemoryFlow() {
        val src = """
            @checked
            fun mutBox() -> i32 {
                val x = mut(1)
                x[] = 42
                return x[]
            }
            act main -> i32 {
                print(mutBox())
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // @checked mut 盒:MemoryFlow 已初始化事实应被 CheckedArithmetic 读取(currentInitializedBoxes 非空)
        val mutBoxFn = core.functions.singleOrNull { it.name == "mutBox" }
        assertTrue(mutBoxFn != null, "mutBox 函数应存在")
        assertEquals("42\n", runProgram(src))
        assertEquals("42\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedWhileInvariantSyntax() {
        val src = """
            @checked
            fun fillInvariant(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n invariant(i >= 0 && i < 10) {
                        b[i] = i * 2
                        i = i + 1
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(fillInvariant(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        val fillFn = core.functions.singleOrNull { it.name == "fillInvariant" }
        assertTrue(fillFn != null, "fillInvariant 函数应存在")
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreIndexExpr) proven += expr.boundsProven
                super.walkExpr(expr)
            }
        }.walkBlock(fillFn!!.body)
        // invariant 循环不变量(i >= 0 && i < 10) narrow 进循环体环境,下标在界可证;
        // 归纳验证(入口保持 + 体执行保持)证明通过,体首运行时 assert 被消除。
        assertTrue(proven.isNotEmpty() && proven.all { it }, "invariant 循环不变量应使下标在界可证: $proven")
        val assertTraps = mutableListOf<String>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreTrapExpr) assertTraps += expr.message
                super.walkExpr(expr)
            }
        }.walkBlock(fillFn!!.body)
        assertTrue("assertion failed" !in assertTraps, "可证明的 invariant 应被归纳验证并消除运行时 assert: $assertTraps")
        assertEquals("6\n", runProgram(src))
        assertEquals("6\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedMultiLayerEnsuresPropagation() {
        val src = """
            @checked
            @ensures(result >= a && result >= b)
            fun bar(a: i32, b: i32) -> i32 {
                if a >= b { return a }
                return b
            }
            @checked
            @ensures(result >= a && result >= b)
            fun foo(a: i32, b: i32) -> i32 {
                return bar(a, b)
            }
            @checked
            fun useFoo(a: i32, b: i32) -> i32 {
                if a >= 0 && a <= 100 && b >= 0 && b <= 100 {
                    val m = foo(a, b)
                    return m - a
                }
                return 0
            }
            act main -> i32 {
                print(useFoo(3, 7))
                print(useFoo(100, 0))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // foo 有 @ensures(result >= a && result >= b)，useFoo 调用 foo 时 m >= a 可证，
        // m - a 免检查；bar 的 ensures 先传播到 foo，foo 的 ensures 再传播到 useFoo。
        assertEquals(0, trapCount(core.functions.single { it.name == "useFoo" }), "中间函数自带 ensures 时外层调用应免检查")
        val expected = "4\n0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedNestedLoopInduction() {
        val src = """
            @checked
            fun nestedSum(n: i32) -> i32 {
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        i = i + 1
                        var j = 0
                        while j < i {
                            j = j + 1
                        }
                    }
                }
                return 0
            }
            act main -> i32 {
                print(nestedSum(5))
                print(nestedSum(0))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 嵌套循环:外层 i 归纳事实在条件检查时有效，i = i + 1 在体首免检查；
        // 内层 j 归纳事实保留外层 i 的范围，j = j + 1 亦免检查；nestedSum 零 trap
        assertEquals(0, trapCount(core.functions.single { it.name == "nestedSum" }), "嵌套循环归纳事实栈应使循环变量自增免检查")
        val expected = "0\n0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedWhileProvableNamedStepIsInduced() {
        val src = """
            @checked
            fun fillNamedStep(a: [i32, 10], n: i32, step: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 && step >= 1 && step <= 4 {
                    var i = 0
                    while i < n {
                        b[i] = i * 2
                        i = i + step
                    }
                }
                return b[3]
            }
            @checked
            fun countdownStep(a: [i32, 10], n: i32, step: i32) -> i32 {
                var b = a
                if n > 0 && n <= 10 && step >= 1 && step <= 2 {
                    var i = n
                    while i > 0 {
                        b[i - 1] = i
                        i = i - step
                    }
                }
                return b[3]
            }
            @checked
            fun unstableStep(a: [i32, 10], n: i32) -> i32 {
                var b = a
                var k = 1
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i
                        if k > 4 { k = k + 1 }
                        i = i + k
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(fillNamedStep(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4, 1))
                print(countdownStep(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 8, 2))
                print(unstableStep(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 命名步长(参数值域可证非负/正、块内未绑定未改写):增(Add)减(Sub)
        // 两形态都自动归纳,下标与算术零检查
        for (name in listOf("fillNamedStep", "countdownStep")) {
            assertEquals(0, trapCount(core.functions.single { it.name == name }), "$name 命名步长应被归纳")
            val proven = mutableListOf<Boolean>()
            object : CoreWalk() {
                override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                    if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                    super.walkLValue(lvalue)
                }
            }.walkBlock(core.functions.single { it.name == name }.body)
            assertTrue(proven.isNotEmpty() && proven.all { it }, "$name 下标应在界可证: $proven")
        }
        // 步长操作数在块内被改写(即使该分支运行时不执行):值跨迭代不恒定,
        // 单调性不可证,归纳不识别,下标保守保留运行时检查
        val unstable = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) unstable += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "unstableStep" }.body)
        assertTrue(unstable.isNotEmpty() && unstable.any { !it }, "步长被体内改写不应被归纳: $unstable")
        val expected = "6\n4\n3\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedWhileInlineStepExpressionIsInduced() {
        val src = """
            @checked
            fun fillExprStep(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 2 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i * 2
                        i = i + (n - 2)
                    }
                }
                return b[3]
            }
            @checked
            fun exprStepRewritten(a: [i32, 10], n: i32) -> i32 {
                var b = a
                var k = 2
                if n >= 2 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i
                        if k > 8 { k = k + 1 }
                        i = i + (k - 1)
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(fillExprStep(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                print(exprStepRewritten(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 内联步长表达式(n - 2,n ∈ [2, 10] ⇒ 值域 [0, 8] 可证非负,ANF 临时
        // 绑定递归解析):自动归纳,下标与算术零检查
        assertEquals(0, trapCount(core.functions.single { it.name == "fillExprStep" }), "内联步长表达式应被归纳")
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "fillExprStep" }.body)
        assertTrue(proven.isNotEmpty() && proven.all { it }, "fillExprStep 下标应在界可证: $proven")
        // 步长表达式内的名字在块内被改写(即使该分支运行时不执行):跨迭代
        // 恒定性不可证,归纳不识别,下标保守保留运行时检查
        val unstable = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) unstable += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "exprStepRewritten" }.body)
        assertTrue(unstable.isNotEmpty() && unstable.any { !it }, "步长表达式名字被体内改写不应被归纳: $unstable")
        val expected = "0\n3\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedWhileInclusiveBoundsAreInduced() {
        val src = """
            @checked
            fun fillLe(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n < 10 {
                    var i = 0
                    while i <= n {
                        b[i] = i * 2
                        i = i + 1
                    }
                }
                return b[3]
            }
            @checked
            fun countdownGe(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n > 0 && n <= 10 {
                    var i = n
                    while i >= 1 {
                        b[i - 1] = i
                        i = i - 1
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(fillLe(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                print(countdownGe(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 非严格边界(≤/≥)条件 + 单调更新:归纳区间 [初值, 条件界](端点不
        // 收缩一格),增/减两形态零检查、下标在界可证
        for (name in listOf("fillLe", "countdownGe")) {
            assertEquals(0, trapCount(core.functions.single { it.name == name }), "$name 非严格边界应被归纳证明")
            val proven = mutableListOf<Boolean>()
            object : CoreWalk() {
                override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                    if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                    super.walkLValue(lvalue)
                }
            }.walkBlock(core.functions.single { it.name == name }.body)
            assertTrue(proven.isNotEmpty() && proven.all { it }, "$name 下标应在界可证: $proven")
        }
        val expected = "6\n4\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedInductionRejectsUnstableBound() {
        val src = """
            @checked
            fun unstableBound(src: [i32, 4]) -> i32 {
                var b = src
                var n = 1
                var i = 0
                while i < n {
                    b[i] = i
                    n = n + 2
                    i = i + 1
                }
                return b[0]
            }
            act main -> i32 { print(unstableBound(#[0, 0, 0, 0])); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 条件界 n 在体内被改写(沿更新方向无界增长):循环前的值域事实跨迭代
        // 失效(n 从 1 涨到 9,i 随之越过 3),归纳必须失效——否则陈旧事实
        // i ∈ [0, 0] 会消除 b[i] 的边界检查,造成越界写。
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "unstableBound" }.body)
        assertTrue(proven.isNotEmpty() && proven.any { !it }, "条件界被体内改写时归纳应失效: $proven")
        // 运行时行为:检查保留,i 涨到 4 时越界 trap
        this runProc src trap "index out of bounds"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "不稳定界的越界应在 JVM 上 trap")
    }

    @Test
    fun checkedWhileFlippedConditionIsInduced() {
        val src = """
            @checked
            fun fillFlipped(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while n > i {
                        b[i] = i * 2
                        i = i + 1
                    }
                }
                return b[3]
            }
            @checked
            fun countdownFlipped(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n > 0 && n <= 10 {
                    var i = n
                    while 0 < i {
                        b[i - 1] = i
                        i = i - 1
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(fillFlipped(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                print(countdownFlipped(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 循环变量在条件右侧(n > i ≡ i < n、0 < i ≡ i > 0,比较符等价翻向):
        // 增/减两形态同样自动归纳,下标与算术零检查
        for (name in listOf("fillFlipped", "countdownFlipped")) {
            assertEquals(0, trapCount(core.functions.single { it.name == name }), "$name 翻向条件应被归纳证明")
            val proven = mutableListOf<Boolean>()
            object : CoreWalk() {
                override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                    if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                    super.walkLValue(lvalue)
                }
            }.walkBlock(core.functions.single { it.name == name }.body)
            assertTrue(proven.isNotEmpty() && proven.all { it }, "$name 下标应在界可证: $proven")
        }
        val expected = "6\n4\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedInductionRejectsCallWriteback() {
        val src = """
            fun flip(inout x: i32) { x = 0 - x }
            @checked
            fun unstableFlip(a: [i32, 4], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 4 {
                    var i = 0
                    while i < n {
                        b[i] = i
                        i = i + 1
                        flip(i)
                    }
                }
                return b[0]
            }
            act main -> i32 { print(unstableFlip(#[1, 2, 3, 4], 4)); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 循环变量被调用写回(flip(i) → i = -i):单调性被任意跳跃破坏,归纳
        // 必须失效——下标检查保留,第二轮 i = -1 越界 trap。
        // (修复前:陈旧事实 i ∈ [0, 3] 消除检查,b[-1] 越界写且循环永不终止)
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "unstableFlip" }.body)
        assertTrue(proven.isNotEmpty() && proven.any { !it }, "循环变量被调用写回应使归纳失效: $proven")
        this runProc src trap "index out of bounds"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "调用写回越界应在 JVM 上 trap")
    }

    @Test
    fun checkedInductionRejectsCallWritebackBound() {
        val src = """
            fun bump(inout x: i32) { x = x + 2 }
            @checked
            fun unstableBoundCall(a: [i32, 4]) -> i32 {
                var b = a
                var n = 1
                var i = 0
                while i < n {
                    b[i] = i
                    i = i + 1
                    bump(n)
                }
                return b[0]
            }
            act main -> i32 { print(unstableBoundCall(#[1, 2, 3, 4])); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 条件界 n 被调用写回(bump(n) → n += 2):循环前的界事实跨迭代失效
        // (n 从 1 涨到 9,i 随之越过 3),归纳失效,下标检查保留——i = 4 越界
        // trap。(修复前:陈旧事实 i ∈ [0, 0] 消除检查,越界写且循环永不终止)
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "unstableBoundCall" }.body)
        assertTrue(proven.isNotEmpty() && proven.any { !it }, "条件界被调用写回应使归纳失效: $proven")
        this runProc src trap "index out of bounds"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "条件界写回越界应在 JVM 上 trap")
    }

    @Test
    fun checkedInductionRejectsCallWritebackStep() {
        val src = """
            fun flip(inout x: i32) { x = 0 - x }
            @checked
            fun unstableStepWriteback(a: [i32, 10], n: i32) -> i32 {
                var b = a
                var k = 1
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        b[i] = i
                        flip(k)
                        i = i + k
                    }
                }
                return b[3]
            }
            act main -> i32 { print(unstableStepWriteback(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4)); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 步长操作数 k 被调用写回(flip(k) → k 交替 ±1):跨迭代不恒定,
        // 归纳失效,下标检查保留——第二轮 i = -1 越界 trap。
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "unstableStepWriteback" }.body)
        assertTrue(proven.isNotEmpty() && proven.any { !it }, "步长被调用写回应使归纳失效: $proven")
        this runProc src trap "index out of bounds"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "步长写回越界应在 JVM 上 trap")
    }

    @Test
    fun checkedNestedLoopOuterVariableStep() {
        val src = """
            @checked
            fun gridWalk(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n {
                        var j = 0
                        while j < i {
                            b[j] = i
                            j = j + i
                        }
                        i = i + 1
                    }
                }
                return b[0]
            }
            act main -> i32 {
                print(gridWalk(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                print(gridWalk(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 0))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 嵌套循环 + 外层循环变量作内层步长:外层归纳事实在内层环境恢复
        // (i ∈ [0, 9]),步长下界 0 ≥ 0 且内层块未改写 i(内层执行期间恒定,
        // sound)→ 内层归纳成立,j + i ∈ [0, 17] 免溢出、b[j] 下标在界可证,
        // 全函数零检查。
        assertEquals(0, trapCount(core.functions.single { it.name == "gridWalk" }), "嵌套 + 外变量步长应全被归纳证明")
        val expected = "3\n0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedCallWritebackInvalidatesFacts() {
        val src = """
            fun flip(inout x: i32) { x = 0 - x }
            @checked
            fun straightWriteback(a: [i32, 4]) -> i32 {
                var k = 1
                if k >= 0 && k <= 3 {
                    flip(k)
                    return a[k]
                }
                return 0
            }
            act main -> i32 { print(straightWriteback(#[10, 20, 30, 40])); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 直线流(非循环)的调用写回:flip(k) → k = -1,调用点必须失效 k 的
        // 事实,a[k] 下标检查保留——越界 trap。(修复前:陈旧事实 k ∈ [1, 1]
        // 消除检查,a[-1] 越界读读到 0 且无 trap——CLI 探针实证)
        val flags = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreIndexExpr) flags += expr.boundsProven
                super.walkExpr(expr)
            }

            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) flags += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "straightWriteback" }.body)
        assertTrue(flags.isNotEmpty() && flags.any { !it }, "写回应失效事实并保留下标检查: $flags")
        this runProc src trap "index out of bounds"
        val jvm = JvmTestSupport.runRaw(src)
        assertTrue(jvm.code != 0, "直线流写回越界应在 JVM 上 trap")
    }

    @Test
    fun checkedNonMonotonicConvergingUpdateIsProven() {
        val src = """
            @checked
            fun boundedLoop(a: [i32, 10]) -> i32 {
                var b = a
                var t = 0
                var i = 0
                while i < 10 {
                    b[i] = t
                    if t > 100 { t = 0 } else { t = t + 1 }
                    i = i + 1
                }
                return b[0]
            }
            act main -> i32 {
                print(boundedLoop(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0]))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 非单调但有界的更新(t 分支重置 + 自增,单变量多更新并集):单调画像
        // 因含非单调子更新(t = 0)识别失败,但区间不动点收敛证明 t ∈ [0, 101]、
        // i ∈ [0, 9]——a[i] 下标在界、t 累加免溢出、全函数零检查。
        assertEquals(0, trapCount(core.functions.single { it.name == "boundedLoop" }), "分支重置更新应被区间不动点证明")
        val expected = "0\n"
        assertEquals(expected, runProgram(src))
        assertEquals(expected, JvmTestSupport.run(src))
    }

    @Test
    fun checkedUnprovableInvariantKeepsRuntimeAssert() {
        val src = """
            @checked
            fun fillUnproven(a: [i32, 10], n: i32) -> i32 {
                var b = a
                if n >= 0 && n <= 10 {
                    var i = 0
                    while i < n invariant(i < 5) {
                        b[i] = i * 2
                        i = i + 1
                    }
                }
                return b[3]
            }
            act main -> i32 {
                print(fillUnproven(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0], 4))
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        val fillFn = core.functions.singleOrNull { it.name == "fillUnproven" }
        assertTrue(fillFn != null, "fillUnproven 函数应存在")
        // invariant(i < 5) 在循环内被破坏(i 到 5 即越界):归纳验证失败,运行时
        // assert 保留——未证明不是失败证明,语义不变。
        val assertTraps = mutableListOf<String>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreTrapExpr) assertTraps += expr.message
                super.walkExpr(expr)
            }
        }.walkBlock(fillFn!!.body)
        assertTrue("assertion failed" in assertTraps, "不可证明的 invariant 应保留运行时 assert: $assertTraps")
        assertEquals("6\n", runProgram(src))
        assertEquals("6\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedInvariantOnlyProvesBoundaryComparisons() {
        // 不可由区间判定的 invariant 必须保留运行时 assert:
        // 算术比较的右端没有有限界(n 未知)。
        val src = """
            @checked
            fun arithUnknown(n: i32) -> i32 {
                var i = 0
                while i < 10 invariant(i + 1 > n) { i = i + 1 }
                return i
            }
            @checked
            fun unboundedBound(n: i32) -> i32 {
                var i = 0
                while i < 10 invariant(i < n) { i = i + 1 }
                return i
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        for (name in listOf("arithUnknown", "unboundedBound")) {
            val fn = core.functions.single { it.name == name }
            val traps = mutableListOf<String>()
            object : CoreWalk() {
                override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                    if (expr is CoreTrapExpr) traps += expr.message
                    super.walkExpr(expr)
                }
            }.walkBlock(fn.body)
            assertTrue("assertion failed" in traps, "$name 的不可证 invariant 必须保留运行时 assert: $traps")
        }
        // 可由区间判定为恒假的 invariant(常量 false、算术比较与入口值域不相交)是证出为假:
        // 编译期点名,不再进入运行期。
        this run """
            @checked
            fun constFalse() -> i32 {
                var i = 0
                while i < 3 invariant(false) { i = i + 1 }
                return i
            }
        """.trimIndent() compile "证出为假:循环不变量在入口必然不成立(条件是常量 false)"
        this run """
            @checked
            fun exprInvariant() -> i32 {
                var i = 0
                while i < 3 invariant(i + 1 > 100) { i = i + 1 }
                return i
            }
        """.trimIndent() compile "证出为假:循环不变量在入口必然不成立(比较 > 恒不成立(左值域 [1, 1],右值域 [100, 100]))"
    }
    @Test
    fun checkedEnsuresMapsCalleeParamsToCallArgs() {
        // 调用点传播必须把被调形参名映射到实参:调用方同名局部 `a` 不能被
        // 被调 @ensures 误收窄。两个方向都由证出为假的值域坐实:
        // - caller:r 的值域取自实参 1(不是调用方的 a = 5),r + 2147483647 = 2147483648;
        // - caller2:调用方 a 的值域 [2147483600, 2147483600] 未被 bounded 的契约触碰,
        //   a + 100 = 2147483700。
        val src = """
            @checked
            @ensures(result >= a && result <= a)
            fun id(a: i32) -> i32 { return a }
            @checked
            fun caller() -> i32 {
                val a = 5
                val r = id(1)
                return r + 2147483647
            }
            @checked
            @ensures(result >= a)
            fun bounded(a: i32) -> i32 {
                if a < 0 { return 0 }
                return a
            }
            @checked
            fun caller2() -> i32 {
                val a = 2147483600
                val r = bounded(1)
                return a + 100
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val diagnostics = assertFailsWith<CompileError> { Compiler().lowerToCore(src) }.diagnostics
        val messages = diagnostics.joinToString { it.message }
        assertTrue(diagnostics.any { "结果值域 [2147483648, 2147483648]" in it.message }, messages)
        assertTrue(diagnostics.any { "结果值域 [2147483700, 2147483700]" in it.message }, messages)

        // 加数值域未知时证不出为假:溢出检查保留,运行期 trap
        val callSrc = """
            fun maxI32() -> i32 { return 2147483647 }
            @checked
            @ensures(result >= a && result <= a)
            fun id(a: i32) -> i32 { return a }
            @checked
            fun caller() -> i32 {
                val a = 5
                val r = id(1)
                return r + maxI32()
            }
            act main -> i32 { print(caller()); return 0 }
        """.trimIndent()
        this runProc callSrc trap "Add overflow"
    }
    @Test
    fun checkedBranchElseConditionRewrittenFromEntryEnv() {
        // 第二分支条件重写必须从上一分支的 fallthrough 环境出发:否则第一分支
        // 内 assert 的收窄(a > -100)会泄漏到 else if 的 a*a 证明,错误消除
        // Mul overflow 检查。
        val src = """
            @checked
            fun f(a: i32) -> i32 {
                if a < 0 {
                    assert a > -100
                } else if a * a > 0 {
                    return 1
                }
                return 0
            }
            act main -> i32 {
                print(f(2147483647))
                return 0
            }
        """.trimIndent()
        this runProc src trap "Mul overflow"
    }

    @Test
    fun checkedLoopExitResetsReboundArrayLengthAndConditionFacts() {
        // 循环内重绑数组后,循环后的数组长度事实必须以入口为准并清除被重绑
        // 名字的长度/值域事实:不能保留 `arr = array(5)` 的长度事实误证 arr[3]
        // 在界;也不能把循环条件 `n < 10` 当循环后的普适事实。
        val src = """
            @checked
            fun f(c: bool) -> i32 {
                var arr = array(2)
                while c {
                    arr = array(5)
                    break
                }
                return arr[3]
            }
            @checked
            fun g(n: i32) -> i32 {
                while n < 10 { break }
                return n + 100
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        val g = core.functions.single { it.name == "g" }
        assertTrue(trapCount(g) > 0, "循环后 n + 100 必须保留溢出检查")
        val arrSrc = """
            @checked
            fun f(c: bool) -> i32 {
                var arr = array(2)
                while c {
                    arr = array(5)
                    break
                }
                return arr[3]
            }
            act main -> i32 { print(f(false)); return 0 }
        """.trimIndent()
        this runProc arrSrc trap "index out of bounds"
    }

    @Test
    fun checkedShadowedLocalDoesNotReplaceOuterRangeFact() {
        // 作用域/分支/run 块内同名影子绑定不得覆盖外层同名变量的值域事实。
        // 外层 x 的值域 [2147483647, 2147483647] 在块退出后恢复:x + 1 的结果值域是
        // [2147483648, 2147483648],编译器把它证出为假(若被影子的 0 覆盖,值域会是
        // [1, 1] 并被证明安全、不报任何诊断)——错误信息里的值域即外层事实被恢复的证据。
        val src = """
            @checked
            fun scopeShadow() -> i32 {
                var x = 2147483647
                val y = run {
                    val x = 0
                    x
                }
                return x + 1
            }
            @checked
            fun branchShadow(c: bool) -> i32 {
                var x = 2147483647
                if c {
                    val x = 0
                } else {
                    val x = 0
                }
                return x + 1
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val diagnostics = assertFailsWith<CompileError> { Compiler().lowerToCore(src) }.diagnostics
        assertEquals(2, diagnostics.size, diagnostics.joinToString { it.message })
        for (diagnostic in diagnostics) {
            assertTrue("结果值域 [2147483648, 2147483648]" in diagnostic.message, diagnostic.message)
        }

        // 初值来自调用(值域未知)时既证明不了也证不出为假:溢出检查必须保留,运行期 trap。
        val opaque = """
            fun maxI32() -> i32 { return 2147483647 }
            @checked
            fun scopeShadow() -> i32 {
                var x = maxI32()
                val y = run {
                    val x = 0
                    x
                }
                return x + 1
            }
            @checked
            fun branchShadow(c: bool) -> i32 {
                var x = maxI32()
                if c {
                    val x = 0
                } else {
                    val x = 0
                }
                return x + 1
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(opaque)
        for (name in listOf("scopeShadow", "branchShadow")) {
            assertTrue(trapCount(core.functions.single { it.name == name }) > 0, "$name 的 x + 1 必须保留溢出检查")
        }
        val runSrc = """
            fun maxI32() -> i32 { return 2147483647 }
            @checked
            fun scopeShadow() -> i32 {
                var x = maxI32()
                val y = run {
                    val x = 0
                    x
                }
                return x + 1
            }
            act main -> i32 { print(scopeShadow()); return 0 }
        """.trimIndent()
        this runProc runSrc trap "Add overflow"
    }
    @Test
    fun checkedStaleBooleanConditionInvalidatedOnRebind() {
        // val old = x < 5 保存的条件事实在 x 重绑后失效:`if old` 不能用来把
        // 当前 x 收窄成 [.., 4],否则 x=10 的下标/算术检查会被错误消除。
        val src = """
            @checked
            fun get(a: [i32, 5], c: bool) -> i32 {
                var x = 0
                val old = x < 5
                x = if c { 2 } else { 10 }
                if old {
                    return a[x]
                }
                return 0
            }
            @checked
            fun arith(c: bool) -> i32 {
                var x = 0
                val old = x < 5
                x = if c { 2 } else { 2147483640 }
                if old {
                    return x + 100
                }
                return 0
            }
            act main -> i32 {
                print(get(#[1, 2, 3, 4, 5], false))
                return 0
            }
        """.trimIndent()
        this runProc src trap "index out of bounds"
        val core = Compiler().lowerToCore(src.substringBefore("act main").trimEnd() + "\nact main -> i32 { return 0 }\n")
        assertTrue(trapCount(core.functions.single { it.name == "arith" }) > 0, "x + 100 必须保留溢出检查")
    }

    @Test
    fun checkedInvariantCallWritebackAndShadowRejected() {
        // invariant 模拟必须看到调用写回与作用域影子:否则循环体把 x 改大后
        // 仍按旧事实判定 invariant 成立,断言被错误消除。
        val sources = listOf(
            """
            fun inc(inout x: i32) { x = x + 1 }
            @checked
            fun f() -> i32 {
                var x = 0
                while x < 3 invariant(x < 2) {
                    inc(x)
                }
                return 0
            }
            act main -> i32 { print(f()); return 0 }
            """,
            """
            fun inc(inout x: i32) -> i32 { x = x + 1; return x }
            @checked
            fun f() -> i32 {
                var x = 0
                while x < 3 invariant(x < 2) {
                    val y = inc(x)
                }
                return 0
            }
            act main -> i32 { print(f()); return 0 }
            """,
            """
            @checked
            fun f() -> i32 {
                var x = 0
                var i = 0
                while i < 2 invariant(x < 5) {
                    x = 10
                    val x = 0
                    i = i + 1
                }
                return 0
            }
            act main -> i32 { print(f()); return 0 }
            """,
        )
        for (src in sources) {
            this runProc src.trimIndent() trap "assertion failed"
        }
    }

    @Test
    fun checkedBranchConditionWritebackInvalidatesNarrowing() {
        // else-if 条件调用写回 x=10 后,条件为真分支里 x 不再是 [.., 4]。
        val src = """
            fun bump(inout x: i32) -> bool { x = 10; return true }
            @checked
            fun f(a: [i32, 5], c: bool) -> i32 {
                var x = 0
                if c {
                    return 0
                } else if bump(x) {
                    return a[x]
                }
                return 0
            }
            act main -> i32 { print(f(#[1, 2, 3, 4, 5], false)); return 0 }
        """.trimIndent()
        this runProc src trap "index out of bounds"
    }

    @Test
    fun checkedLoopAndMergeStaleFactsRejected() {
        // 循环体/循环条件/分支合流后的数组长度与条件事实必须随写回失效。
        val sources = listOf(
            """
            @checked
            fun f() -> i32 {
                var arr = array(5)
                var i = 0
                var s = 0
                while i < 2 {
                    s = s + arr[4]
                    arr = array(2)
                    i = i + 1
                }
                return s
            }
            act main -> i32 { print(f()); return 0 }
            """,
            """
            fun flip(inout x: i32) -> bool { x = 10; return true }
            @checked
            fun f(a: [i32, 5]) -> i32 {
                var x = 0
                val old = x >= 0 && x < 5
                while flip(x) {
                    if old { return a[x] }
                }
                return 0
            }
            act main -> i32 { print(f(#[1, 2, 3, 4, 5])); return 0 }
            """,
            """
            fun shrink(inout arr: [i32]) { arr = array(2) }
            @checked
            fun f(c: bool) -> i32 {
                var arr = array(5)
                if c { shrink(arr) }
                return arr[4]
            }
            act main -> i32 { print(f(true)); return 0 }
            """,
        )
        for (src in sources) {
            this runProc src.trimIndent() trap "index out of bounds"
        }
    }

    @Test
    fun checkedStaleConditionAfterCallAndShadowRejected() {
        // 保存的布尔条件在调用写回或同名影子绑定后失效,不能继续收窄当前 x:
        // 运行期越界,运行时检查必须还在。
        val sources = listOf(
            """
            fun flip(inout x: i32) { x = 10 }
            @checked
            fun f(a: [i32, 5]) -> i32 {
                var x = 0
                val old = x >= 0 && x < 5
                flip(x)
                if old { return a[x] }
                return 0
            }
            act main -> i32 { print(f(#[1, 2, 3, 4, 5])); return 0 }
            """,
            """
            @checked
            fun f(a: [i32, 5], v: i32, c: bool) -> i32 {
                var x = 0
                val old = x >= 0 && x < 5
                if c {
                    val x = v
                    if old { return a[x] }
                }
                return 0
            }
            act main -> i32 { print(f(#[1, 2, 3, 4, 5], 10, true)); return 0 }
            """,
            """
            @checked
            fun f(a: [i32, 5], v: i32) -> i32 {
                var x = 0
                val old = x >= 0 && x < 5
                val y = run {
                    val x = v
                    if old { a[x] } else { 0 }
                }
                return y
            }
            act main -> i32 { print(f(#[1, 2, 3, 4, 5], 10)); return 0 }
            """,
        )
        for (src in sources) {
            this runProc src.trimIndent() trap "index out of bounds"
        }
        // 块内先赋值再被同名影子遮蔽:退出块后外层 x 的值域恢复为 [10, 10](不是影子的 0),
        // a[x] 必然越界——错误信息里的下标值域即「赋值事实恢复、影子不泄漏」的证据。
        this run """
            @checked
            fun f(a: [i32, 5]) -> i32 {
                var x = 0
                run {
                    x = 10
                    val x = 0
                }
                return a[x]
            }
        """.trimIndent() compile "证出为假:下标必然越界(下标值域 [10, 10],合法下标 [0, 4],数组长度 5)"
    }
    @Test
    fun checkedEnsuresNotAppliedToShadowingLocalLambda() {
        // 调用点按名字查到全局 f 的 @ensures 时,不能套到同名局部 lambda 的返回值上。
        val src = """
            @checked
            @ensures(result <= 0)
            fun f(x: i32) -> i32 { return 0 - x }
            @checked
            fun caller() -> i32 {
                val f = lambda { *x: i32 -> 1 }
                val r = f(1)
                return r + 2147483647
            }
            act main -> i32 { print(caller()); return 0 }
        """.trimIndent()
        this runProc src trap "Add overflow"
        val core = Compiler().lowerToCore(src.substringBefore("act main").trimEnd() + "\nact main -> i32 { return 0 }\n")
        assertTrue(trapCount(core.functions.single { it.name == "caller" }) > 0, "局部 lambda 调用后的 r + 2147483647 必须保留溢出检查")
    }

    @Test
    fun checkedConvergedRangesProveNonMonotonicLoop() {
        // 非单调但有界更新(i = 10 - i):归纳画像拒绝,区间不动点收敛应证明
        // body 执行点 i 恒为 0,从而消除 b[i] 边界检查与 10 - i 溢出检查。
        val src = """
            @checked
            fun f(a: [i32, 10]) -> i32 {
                var b = a
                var i = 0
                while i < 10 {
                    b[i] = i
                    i = 10 - i
                }
                return b[0]
            }
            act main -> i32 { print(f(#[0, 0, 0, 0, 0, 0, 0, 0, 0, 0])); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        assertEquals(0, trapCount(core.functions.single { it.name == "f" }), "非单调但有界循环应由区间不动点证明")
        assertEquals("0\n", runProgram(src))
        assertEquals("0\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedInvariantRejectsUnreachableContinueState() {
        // continue 之后的不可达赋值不得覆盖真实回边状态,否则 invariant 会被
        // 错误证明并删除运行时 assert。
        val src = """
            @checked
            fun f() -> i32 {
                var i = 0
                var first = true
                var n = 0
                while i < 20 invariant(i < 5) {
                    i = 10
                    if first {
                        first = false
                        continue
                    }
                    i = 0
                    n = n + 1
                    if n >= 2 { return 0 }
                }
                return 0
            }
            act main -> i32 { print(f()); return 0 }
        """.trimIndent()
        this runProc src trap "assertion failed"
        val core = Compiler().lowerToCore(src)
        assertTrue(trapCount(core.functions.single { it.name == "f" }) > 0, "含 continue 的 invariant 不可证明时必须保留运行时 assert")
    }

    @Test
    fun checkedInvariantRejectsConditionCallWriteback() {
        // 循环条件里的调用写回每轮都会改变变量,invariant 证明必须保守保留 assert。
        val src = """
            fun flip(inout x: i32) -> bool { x = 10; return true }
            @checked
            fun f() -> i32 {
                var x = 0
                while flip(x) && x < 20 invariant(x < 5) {
                }
                return 0
            }
            act main -> i32 { print(f()); return 0 }
        """.trimIndent()
        this runProc src trap "assertion failed"
        val core = Compiler().lowerToCore(src)
        assertTrue(trapCount(core.functions.single { it.name == "f" }) > 0, "循环条件写回时 invariant 必须保留运行时 assert")
    }

    @Test
    fun checkedMutBoxCallInvalidatesArrayLength() {
        // mut 盒实参即使形参是 Val,被调方也能写盒内容(把数组换短);
        // 调用后盒的数组长度事实必须失效,不能消除 box[4] 的边界检查。
        val sources = listOf(
            """
            act shrink(p: mut[[i32]]) { p[] = array(2) }
            @checked
            act f() -> i32 {
                var box = mut(array(5))
                shrink(box)
                return box[4]
            }
            act main -> i32 { print(f()); return 0 }
            """,
            """
            act shrink(p: mut[[i32]]) { p[] = array(2) }
            @checked
            act f() -> i32 {
                var box = mut(array(5))
                val alias = box
                shrink(alias)
                return box[4]
            }
            act main -> i32 { print(f()); return 0 }
            """,
        )
        for (src in sources) {
            this runProc src.trimIndent() trap "index out of bounds"
            val core = Compiler().lowerToCore(src.trimIndent())
            val proven = mutableListOf<Boolean>()
            object : CoreWalk() {
                override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                    if (expr is lumos.ast.core.CoreIndexExpr) proven += expr.boundsProven
                    super.walkExpr(expr)
                }
                override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                    if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                    super.walkLValue(lvalue)
                }
            }.walkBlock(core.functions.single { it.name == "f" }.body)
            assertTrue(proven.isNotEmpty() && proven.any { !it }, "mut 盒调用后数组长度事实必须失效: $proven")
        }
    }

    @Test
    fun checkedRefutedAssertionIsCompileError() {
        // 收窄后的值域与断言条件完全不相交:到达断言的每次执行都必然失败
        val diagnostic = this run """
            @checked
            fun f(x: i32) -> i32 {
                if x > 10 {
                    assert x < 5
                    return 1
                }
                return 0
            }
        """.trimIndent() compileDiagnostic "证出为假:断言必然失败"
        assertEquals("TYP-005", diagnostic.code)
        assertEquals(Category.Type, diagnostic.category)
        assertEquals(Severity.Error, diagnostic.severity)
        assertTrue("左值域 [11, 2147483647]" in diagnostic.message, diagnostic.message)
        assertTrue("右值域 [5, 5]" in diagnostic.message, diagnostic.message)
        // 常量为假的条件同样证出为假
        this run """
            @checked
            fun f() -> i32 {
                assert 1 > 2
                return 0
            }
        """.trimIndent() compile "证出为假:断言必然失败"
    }

    @Test
    fun checkedRefutationNeedsNonEmptyOverlappingFacts() {
        // 空值域(不可达路径)不判定证出为假:断言按 unreachable-assert 单独提示(默认 Warning),
        // 断言照常保留,程序可编译运行
        val unreachable = """
            @checked
            fun f(x: i32) -> i32 {
                if x > 10 {
                    if x < 5 {
                        assert x > 100
                        return 1
                    }
                }
                return 0
            }
            act main -> i32 { print(f(20)); return 0 }
        """.trimIndent()
        val compiler = Compiler()
        val core = compiler.lowerToCore(unreachable)
        assertTrue(compiler.warnings.none { it.code == "TYP-005" }, compiler.warnings.joinToString { it.message })
        val warning = compiler.warnings.single { it.code == "TYP-006" }
        assertEquals(Severity.Warning, warning.severity)
        assertEquals(LintLevel.Warning, Diag.bySlug("unreachable-assert")?.default)
        assertTrue(trapCount(core.functions.single { it.name == "f" }) > 0, "不可达路径上的断言照常保留")
        assertEquals("0\n", runProgram(unreachable))
        assertEquals("0\n", JvmTestSupport.run(unreachable))
        // 提级为 error:按不可达断言拒绝,不混入 checked-refuted
        val strict = LintSettings(mapOf("unreachable-assert" to LintLevel.Error))
        val diagnostic = assertFailsWith<CompileError> { Compiler(lint = strict).lowerToCore(unreachable) }
            .diagnostics.single { it.code == "TYP-006" }
        assertEquals(Severity.Error, diagnostic.severity)
    }

    @Test
    fun unreachableAssertIsSeparateLint() {
        // 不可达路径上的断言(含常量假断言、常量假分支):按 unreachable-assert 提示,不混入 checked-refuted
        val constFalse = """
            @checked
            fun f(x: i32) -> i32 {
                if x > 10 {
                    if x < 5 {
                        assert 1 > 2
                        return 1
                    }
                }
                return 0
            }
        """.trimIndent()
        val falseBranch = """
            @checked
            fun f() -> i32 {
                if false {
                    assert 1 > 2
                    return 1
                }
                return 0
            }
        """.trimIndent()
        for (src in listOf(constFalse, falseBranch)) {
            val compiler = Compiler()
            val core = compiler.lowerToCore(src.trimIndent())
            val warning = compiler.warnings.single { it.code == "TYP-006" }
            assertEquals(Severity.Warning, warning.severity)
            assertTrue("证出为假" !in warning.message, warning.message)
            assertTrue("死代码" in warning.message, warning.message)
            assertTrue(compiler.warnings.none { it.code == "TYP-005" }, compiler.warnings.joinToString { it.message })
            assertTrue(trapCount(core.functions.single { it.name == "f" }) > 0, "断言的运行时检查必须保留")
        }
        // 提级为 error:编译失败
        val strict = assertFailsWith<CompileError> {
            Compiler(lint = LintSettings(mapOf("unreachable-assert" to LintLevel.Error))).lowerToCore(constFalse)
        }.diagnostics.single { it.code == "TYP-006" }
        assertEquals(Severity.Error, strict.severity)
        // 忽略:不出提示
        val ignored = Compiler(lint = LintSettings(mapOf("unreachable-assert" to LintLevel.Ignore)))
        ignored.lowerToCore(constFalse)
        assertTrue(ignored.warnings.none { it.code == "TYP-006" })
    }

    @Test
    fun unreachableIndexIsDeadCodeNotOutOfBounds() {
        val src = """
            @checked
            fun f(x: i32, a: [i32, 4]) -> i32 {
                if x > 10 {
                    if x < 5 {
                        return a[7]
                    }
                }
                return 0
            }
        """.trimIndent()
        val compiler = Compiler()
        val core = compiler.lowerToCore(src)
        assertTrue(compiler.warnings.none { it.code == "TYP-005" }, compiler.warnings.joinToString { it.message })
        val warning = compiler.warnings.single { it.code == "TYP-007" }
        assertEquals(Severity.Warning, warning.severity)
        assertTrue("死代码" in warning.message, warning.message)
        assertTrue("不判定越界" in warning.message, warning.message)
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreIndexExpr) proven += expr.boundsProven
                super.walkExpr(expr)
            }

            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == "f" }.body)
        assertTrue(proven.isNotEmpty() && proven.any { !it }, "不可达路径下标不得被证明在界: $proven")
        val ignored = Compiler(lint = LintSettings(mapOf("unreachable-code" to LintLevel.Ignore)))
        ignored.lowerToCore(src)
        assertTrue(ignored.warnings.none { it.code == "TYP-007" })
    }

    @Test
    fun checkedRefutedIndexIsCompileError() {
        val diagnostic = this run """
            @checked
            fun g(a: [i32, 4]) -> i32 { return a[7] }
        """.trimIndent() compileDiagnostic "证出为假:下标必然越界"
        assertTrue("下标值域 [7, 7]" in diagnostic.message, diagnostic.message)
        assertTrue("合法下标 [0, 3]" in diagnostic.message, diagnostic.message)
        assertTrue("数组长度 4" in diagnostic.message, diagnostic.message)
        this run """
            @checked
            fun g() -> i32 {
                var a: [i32, 4] = #[1, 2, 3, 4]
                a[0 - 2] = 9
                return a[0]
            }
        """.trimIndent() compile "证出为假:下标必然越界"
    }

    @Test
    fun checkedRefutedDynamicIndexIsCompileError() {
        // 动态数组的长度上界来自长度事实:array(k) 的 k 值域、数组字面量、分支出口的并集。
        // 下标与 [0, 上界) 不相交即证出为假;长度恰为上界时写「数组长度 N」,只有上界时写「至多 N」。
        for ((src, message) in listOf(
            """
            @checked
            fun f() -> i32 {
                val a = #[1, 2, 3]
                return a[3]
            }
            """ to "下标必然越界(下标值域 [3, 3],合法下标 [0, 2],数组长度 3)",
            """
            @checked
            fun f() -> i32 {
                val a = array(2)
                return a[4]
            }
            """ to "下标必然越界(下标值域 [4, 4],合法下标 [0, 1],数组长度 2)",
            """
            @checked
            fun g(n: i32) -> i32 {
                val a = array(n)
                return a[0 - 1]
            }
            """ to "下标必然越界(下标值域 [-1, -1],合法下标 [0, 2147483646],数组长度至多 2147483647)",
            """
            @checked
            fun g(c: bool) -> i32 {
                var a = array(5)
                if c { a = array(2) }
                return a[5]
            }
            """ to "下标必然越界(下标值域 [5, 5],合法下标 [0, 4],数组长度至多 5)",
            """
            @checked
            fun f() -> i32 {
                val a = array(0)
                return a[0]
            }
            """ to "下标必然越界(下标值域 [0, 0],合法下标 不存在,数组长度 0)",
        )) {
            this run src.trimIndent() compile message
        }
    }

    @Test
    fun checkedDynamicIndexWithStraddlingOrGrownLengthIsNotRefuted() {
        // 长度只有上界、下标可能落在 [下界, 上界) 之内:未证明,保留运行时检查
        val straddle = """
            @checked
            fun g(c: bool) -> i32 {
                var a = array(5)
                if c { a = array(2) }
                return a[4]
            }
            act main -> i32 { print(g(false)); return 0 }
        """.trimIndent()
        assertEquals("0\n", runProgram(straddle))
        this runProc straddle.replace("g(false)", "g(true)") trap "index out of bounds"
        // 盒内容替换变长:旧长度的上界已随替换失效,不得按 [0, 2) 误报
        val grown = """
            @checked
            act f() -> i32 {
                var box = mut(array(2))
                box[] = array(5)
                box[4] = 9
                return box[4]
            }
            act main -> i32 { print(f()); return 0 }
        """.trimIndent()
        assertEquals("9\n", runProgram(grown))
        assertEquals("9\n", JvmTestSupport.run(grown))
        // 证出为假是 @checked 的规则:未标注的函数照常编译,运行期 trap
        val plain = """
            fun f() -> i32 {
                val a = #[1, 2, 3]
                return a[3]
            }
            act main -> i32 { print(f()); return 0 }
        """.trimIndent()
        this runProc plain trap "index out of bounds"
    }

    @Test
    fun checkedRefutedArithmeticChecksAreCompileErrors() {
        for ((source, message) in listOf(
            """
            @checked
            fun f(x: i32) -> i32 {
                if x > 2147483640 { return x + 100 }
                return 0
            }
            """ to "运算必然溢出 i32(结果值域 [2147483741, 2147483747])",
            """
            @checked
            fun f(x: i32) -> u8 {
                if x > 300 { return x to u8 }
                return 0
            }
            """ to "转型必然越界(值域 [301, 2147483647],目标 u8 的值域 [0, 255])",
            """
            @checked
            fun f(k: i32) -> i32 {
                if k > 40 { return 1 << k }
                return 0
            }
            """ to "移位量必然越界(值域 [41, 2147483647],合法范围 [0, 31])",
            """
            @checked
            fun f(x: i32) -> i32 {
                if x > 1000000000 { return x << 4 }
                return 0
            }
            """ to "左移必然溢出 i32(结果值域 [16000000016, 34359738352])",
            """
            @checked
            fun f(x: i32, y: i32) -> i32 {
                if x == 0 - 2147483647 - 1 && y == 0 - 1 { return x / y }
                return 0
            }
            """ to "除法或取余必然溢出 i32(左操作数必然是 -2147483648,右操作数必然是 -1)",
            """
            @checked
            fun f(x: i32) -> i32 {
                if x == 0 - 2147483647 - 1 { return -x }
                return 0
            }
            """ to "取负必然溢出 i32(操作数必然是 -2147483648)",
        )) {
            this run source.trimIndent() compile message
        }
    }

    @Test
    fun checkedRefutedContractsAreCompileErrors() {
        this run """
            @checked
            @requires(x > 0)
            @requires(x < 0)
            fun f(x: i32) -> i32 { return x }
        """.trimIndent() compile "证出为假:@requires 的前置条件在入口必然不满足"
        // 负分支的出口:返回值值域 [MIN, -1] 与 result > 0 不相交
        this run """
            @checked
            @ensures(result > 0)
            fun f(x: i32) -> i32 {
                if x < 0 { return x }
                return 1
            }
        """.trimIndent() compile "证出为假:@ensures 的后置条件在这个出口必然不满足"
        // 入口 i = 0,循环条件收窄后值域 [0, 0],与 i > 15 不相交
        this run """
            @checked
            fun f() -> i32 {
                var i = 0
                while i < 10 invariant(i > 15) { i = i + 1 }
                return i
            }
        """.trimIndent() compile "证出为假:循环不变量在入口必然不成立"
    }

    @Test
    fun checkedRefutedLevelFollowsLint() {
        val src = """
            @checked
            fun f(x: i32) -> i32 {
                if x > 10 {
                    assert x < 5
                    return 1
                }
                return 0
            }
        """.trimIndent()
        // 降为警告:编译通过,诊断经 Compiler.warnings 交出,运行时检查保留
        val warned = Compiler(lint = LintSettings(mapOf("checked-refuted" to LintLevel.Warning)))
        val core = warned.lowerToCore(src)
        assertTrue(trapCount(core.functions.single { it.name == "f" }) > 0, "降级后断言的运行时检查必须保留")
        val warning = warned.warnings.single { it.code == "TYP-005" }
        assertEquals(Severity.Warning, warning.severity)
        // 忽略:既不报错也不出警告
        val ignored = Compiler(lint = LintSettings(mapOf("checked-refuted" to LintLevel.Ignore)))
        ignored.lowerToCore(src)
        assertTrue(ignored.warnings.none { it.code == "TYP-005" })
    }

    /** [fnName] 函数体里全部下标节点(读与写)的 boundsProven,按出现顺序。 */
    private fun indexProofs(core: lumos.ast.core.CoreProgram, fnName: String): List<Boolean> {
        val proven = mutableListOf<Boolean>()
        object : CoreWalk() {
            override fun walkExpr(expr: lumos.ast.core.CoreExpr) {
                if (expr is lumos.ast.core.CoreIndexExpr) proven += expr.boundsProven
                super.walkExpr(expr)
            }

            override fun walkLValue(lvalue: lumos.ast.core.CoreLValue) {
                if (lvalue is lumos.ast.core.CoreIndexLValue) proven += lvalue.boundsProven
                super.walkLValue(lvalue)
            }
        }.walkBlock(core.functions.single { it.name == fnName }.body)
        return proven
    }

    @Test
    fun checkedMutBoxLengthFactsDieOnContentReplacement() {
        // 盒内数组的整体替换写(直接、经别名、在分支或循环里、经 lambda 捕获)之后,旧长度事实
        // 必须失效:否则 box[4] 会被误证在界、边界检查被消除,读到越界内存。
        for (src in listOf(
            // 直接替换
            """
            @checked
            act f() -> i32 {
                var box = mut(array(5))
                box[] = array(2)
                return box[4]
            }
            act main -> i32 { print(f()); return 0 }
            """,
            // 经别名替换
            """
            @checked
            act f() -> i32 {
                var box = mut(array(5))
                val alias = box
                alias[] = array(2)
                return box[4]
            }
            act main -> i32 { print(f()); return 0 }
            """,
            // 分支内替换,合并后读取
            """
            @checked
            act f(c: bool) -> i32 {
                var box = mut(array(5))
                if c { box[] = array(2) }
                return box[4]
            }
            act main -> i32 { print(f(true)); return 0 }
            """,
            // 循环尾部替换,循环后读取
            """
            @checked
            act f() -> i32 {
                var box = mut(array(8))
                var i = 0
                while i < 4 {
                    box[] = array(i + 1)
                    i = i + 1
                }
                return box[7]
            }
            act main -> i32 { print(f()); return 0 }
            """,
            // 循环体首读取、尾部替换:第二轮起读到的是更短的数组
            """
            @checked
            act f() -> i32 {
                var box = mut(array(8))
                var i = 0
                var acc = 0
                while i < 4 {
                    acc = acc + box[7]
                    box[] = array(i + 1)
                    i = i + 1
                }
                return acc
            }
            act main -> i32 { print(f()); return 0 }
            """,
            // lambda 捕获的盒被闭包替换
            """
            @checked
            act f() -> i32 {
                val box = mut(array(5))
                val g = lambda { ->
                    box[] = array(2)
                }
                g()
                return box[4]
            }
            act main -> i32 { print(f()); return 0 }
            """,
            // 闭包经参数转手后被调用
            """
            act run(h: act() -> unit) { h() }
            @checked
            act f() -> i32 {
                val box = mut(array(5))
                val g = lambda { ->
                    box[] = array(2)
                }
                run(g)
                return box[4]
            }
            act main -> i32 { print(f()); return 0 }
            """,
        )) {
            val body = src.trimIndent()
            assertTrue(indexProofs(Compiler().lowerToCore(body), "f").none { it }, "替换后的下标不得被证明在界")
            this runProc body trap "index out of bounds"
        }
    }

    @Test
    fun checkedMutBoxLengthFactsSurviveWhenUntouched() {
        // 盒只做元素读写、未被整体替换:长度事实仍可用于证明在界,检查照常消除
        val src = """
            @checked
            act f() -> i32 {
                val box = mut(array(5))
                box[2] = 9
                return box[2]
            }
            act main -> i32 { print(f()); return 0 }
        """.trimIndent()
        assertEquals(listOf(true, true), indexProofs(Compiler().lowerToCore(src), "f"))
        assertEquals("9\n", runProgram(src))
    }

    @Test
    fun checkedBuiltinCallsAreTransparentToMutBoxFacts() {
        // 内建(print/len/abs/array 等)没有写回,也不替换盒内容:不丢盒的长度与值域事实。
        // 回归:修复盒内数组整体替换的漏洞时,内建曾被「非具名函数一律可能改盒」兜了进去,
        // 两次读之间的 print 让第二次读失去证明。
        val src = """
            @checked
            act f() -> i32 {
                val box = mut(array(5))
                val x = box[2]
                print(x)
                print(1)
                val y = abs(x)
                val l = len(#[1, 2])
                val a = array(3)
                return box[2] + box[1] + x + y + l + len(a) - x - y - l - len(a)
            }
            act main -> i32 { print(f()); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        assertEquals(listOf(true, true, true), indexProofs(core, "f"))
        // 输出依次是 print(x)、print(1) 与 main 里的 print(f());f 的返回值里其余各项相消
        assertEquals("0\n1\n0\n", runProgram(src))
        assertEquals("0\n1\n0\n", JvmTestSupport.run(src))
    }

    @Test
    fun checkedBuiltinCallsInLoopsKeepInductionFacts() {
        // 循环体里的内建调用不改动盒,循环归纳照常:初值非负被保持,i to u8 可证。
        // 回归:此前含内建调用的循环被整体判为「改动盒」,inductionFact/convergedRanges 放弃。
        for (body in listOf("print(i)", "val l = len(#[1, 2])", "val y = abs(i)")) {
            val src = """
                @checked
                act g() -> i32 {
                    var i = 0
                    var last = 0
                    while i < 200 {
                        $body
                        val b = i to u8
                        last = i + 0
                        i = i + 1
                    }
                    return last
                }
                act main -> i32 { print(g()); return 0 }
            """.trimIndent()
            val core = Compiler().lowerToCore(src)
            assertEquals(0, trapCount(core.functions.single { it.name == "g" }), "循环体里的 `$body` 不应让归纳失效")
            // print(i) 那一组每轮多打印一行
            val expected = (if (body == "print(i)") (0 until 200).joinToString("") { "$it\n" } else "") + "199\n"
            assertEquals(expected, runProgram(src))
        }
    }

    @Test
    fun checkedBuiltinReadingBoxContentIsTransparent() {
        // 内建读到的是盒里的数组值(box[] 解引用读出,按值传递),不是盒本身:对盒事实透明。
        // 内建的签名里没有 mut 盒形参,实参携带盒的分支由上面的 mayCarryBox 检查兜底。
        val src = """
            @checked
            act f() -> i32 {
                val box = mut(array(5))
                val x = box[2]
                print(len(box[]))
                return box[2] + box[1] + x - x
            }
            act main -> i32 { print(f()); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // box[] 是解引用读出的数组值(不携带盒):内建调用对盒事实透明
        assertEquals(listOf(true, true, true), indexProofs(core, "f"))
    }

    @Test
    fun checkedRefutedNestedCheckInContractConditionIsCompileError() {
        // 契约条件不经过 Anf 拍平:内层运算带检查时,外层运算的前置语句非空。
        // 回归:此前 proves* 排在 `pre.isNotEmpty()` 之后短路,外层「移位量必然越界」
        // 只留运行时检查、不报 TYP-005;同一个表达式写在函数体里(经 Anf 拍平)照常报错。
        for (contract in listOf("@requires(((y * 2) << 40) == 0)", "@ensures(result == ((y * 2) << 40))")) {
            val diagnostic = this run """
                @checked
                $contract
                fun f(y: i32) -> i32 { return y }
                act main -> i32 { print(f(1)); return 0 }
            """.trimIndent() compileDiagnostic "证出为假:移位量必然越界(值域 [40, 40],合法范围 [0, 31])"
            assertEquals("TYP-005", diagnostic.code)
            assertEquals(Severity.Error, diagnostic.severity)
        }
        // 对照:移位量在界,外层未证明——不报错,内层与外层的运行时检查都保留
        val src = """
            @checked
            @requires(((y * 2) << 1) == 0)
            fun f(y: i32) -> i32 { return y }
            act main -> i32 { print(f(0)); return 0 }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        // 4 个 trap = 入口检查 + y * 2 的溢出检查 + 左移的移位量检查与丢位检查
        assertEquals(4, trapCount(core.functions.single { it.name == "f" }))
        this run src expect "0\n"
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(86)
}
