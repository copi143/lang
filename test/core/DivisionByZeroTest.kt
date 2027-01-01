package lumos

import lumos.entry.Compiler
import lumos.shared.target.Target
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * 整数除法/取模的除零防护(DivisionByZeroGuard):除零定义为 trap,作用于全部函数。
 * 原生此前只靠硬件的除零故障;默认优化级别改为 -O2 后,可证的除零被折成 poison——
 * `10 / 0` 打印 1、退出码 0。`runProgram` 默认 -O0,`runWithExitCode` 取 Compiler 的
 * 默认优化级别(当前 -O2):两档都锁定。
 */
class DivisionByZeroTest : LumosTest() {

    private val trap = "rt: division by zero\n"

    /** 两档优化级别下都应 trap:先输出的内容保留,最后是 `rt: <消息>`,退出码 134。 */
    private fun assertTraps(src: String, label: String, message: String = trap, before: String = "") {
        // -O0:测试基建的显式档(runProgram 在程序非零退出时抛出,消息带退出码与输出)。
        val at0 = assertFailsWith<IllegalStateException> { runProgram(src, optLevel = 0) }
        assertTrue("exit 134" in at0.message.orEmpty(), "$label(-O0): ${at0.message}")
        assertTrue(at0.message.orEmpty().endsWith(before + message), "$label(-O0): ${at0.message}")
        // -O2:Compiler 的默认档,即用户实际拿到的配置。
        val (out, code) = LlvmTestSupport.runWithExitCode(src, target = Target.host()) ?: error("$label: 目标不可运行")
        assertEquals(134, code, "$label(-O2)")
        assertEquals(before + message, out, "$label(-O2)")
    }

    @Test
    fun divisionByZeroTrapsAtBothOptLevels() {
        // 除数在循环后恒为 0:优化器可证明——此前 -O2 下打印 1、退出码 0。
        assertTraps(
            """
            fun div(a: i32, b: i32) -> i32 { return a / b }
            act main -> i32 {
                var z = 5
                while z > 0 { z = z - 1 }
                print(div(10, z))
                return 0
            }
            """.trimIndent(),
            "除法",
        )
        assertTraps(
            """
            fun rem(a: i32, b: i32) -> i32 { return a % b }
            act main -> i32 {
                val z = len("ab") - 2
                print(rem(10, z))
                return 0
            }
            """.trimIndent(),
            "取模",
        )
    }

    @Test
    fun checkedFunctionStillTrapsOnZero() {
        // @checked 只负责 MIN / -1 溢出;除零同样 trap,且除零优先(MIN / 0 报除零)。
        assertTraps(
            """
            @checked fun div(a: i32, b: i32) -> i32 { return a / b }
            act main -> i32 {
                val min = -2147483647 - 1
                val z = len("ab") - 2
                print(div(min, z))
                return 0
            }
            """.trimIndent(),
            "@checked 除零",
        )
        // MIN / -1 的溢出检查保持原样。
        assertTraps(
            """
            @checked fun div(a: i32, b: i32) -> i32 { return a / b }
            act main -> i32 {
                val min = -2147483647 - 1
                print(div(min, 0 - 1))
                return 0
            }
            """.trimIndent(),
            "@checked MIN / -1",
            message = "rt: Div overflow\n",
        )
    }

    @Test
    fun operandsEvaluatedOnceInOrder() {
        val src = """
            act num(v: i32) -> i32 {
                print(v)
                return v
            }
            act main -> i32 {
                print(num(10) / num(2))
                print(num(10) / 2)
                print(10 / num(2))
                print(num(7) % num(4))
                val w = #[1, 2, 3]
                print(w[2] / num(2))
                return 0
            }
        """.trimIndent()
        // 每个实参只打印一次,先左后右。
        assertEquals("10\n2\n5\n10\n5\n2\n5\n7\n4\n3\n2\n1\n", runProgram(src, optLevel = 0), "-O0")
        LlvmTestSupport.runWithExitCode(src, target = Target.host())?.let { (out, code) ->
            assertEquals(0, code, "-O2")
            assertEquals("10\n2\n5\n10\n5\n2\n5\n7\n4\n3\n2\n1\n", out, "-O2")
        }
    }

    @Test
    fun nonZeroLiteralDivisorIsNotGuarded() {
        val ir = Compiler().emitLlvm(
            """
            fun f(a: i32) -> i32 { return a / 2 }
            fun g(a: i32) -> i32 { return a % 7 }
            fun k(a: i32, b: i32) -> i32 { return a / b }
            act main -> i32 {
                print(k(f(10), g(30)))
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        val f = LlvmText.function(ir, "fn_f")
        val g = LlvmText.function(ir, "fn_g")
        val k = LlvmText.function(ir, "fn_k")
        assertTrue("lm_panic" !in f && "lm_panic" !in g, "非零字面量除数不应插入检查:$f$g")
        assertTrue("lm_panic" in k, "变量除数应插入检查:$k")
    }

    @Test
    fun lambdaBodyAndWideTypesAreGuarded() {
        assertTraps(
            """
            act main -> i32 {
                val f = lambda { *x: i32 -> 10 / x }
                print(f(2))
                print(f(0))
                return 0
            }
            """.trimIndent(),
            "lambda 体",
            before = "5\n",
        )
        val cases = listOf(
            Triple("u8 除法", "fun k(a: u8, b: u8) -> u8 { return a / b }", "print(k(10'u8, 0'u8))"),
            Triple("i16 取模", "fun m(a: i16, b: i16) -> i16 { return a % b }", "print(m(10'i16, 0'i16))"),
            Triple("u64 除法", "fun n(a: u64, b: u64) -> u64 { return a / b }", "print(n(20'u64, 0'u64))"),
            Triple("i64 除法", "fun h(a: i64, b: i64) -> i64 { return a / b }", "print(h(9'i64, 0'i64) / 1)"),
        )
        for ((label, decl, call) in cases) {
            assertTraps("$decl\nact main -> i32 {\n    $call\n    return 0\n}", label)
        }
    }

    @Test
    fun defDomainKeepsCompileTimeDiagnostic() {
        // def 是编译期求值:除零仍由求值器点名,防护不介入。
        this run "def f(x: i32) -> i32 { return 10 / x }\nval k = f(0)\nact main -> i32 { return 0 }" compile "编译期除零"
    }
}
