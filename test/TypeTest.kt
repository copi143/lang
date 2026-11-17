package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 类型与标量：字面量后缀、as 转换、比较提升与运算规则。 */
class TypeTest : LumosTest() {
    @Test
    fun printBoolWidensToI32() {
        // 回归:bool 不是 Bits,widenedForPrint 曾按原样透传 LowI1,
        // LowCheck 崩溃(期望 i32 实参)。表示统一:存储 i1,打印按 i32 加宽。
        runs(
            "act main -> i32 { print(true); val z = false == true; print(z); print(true && false); return 0 }",
            "1\n0\n0\n",
        )
    }

    @Test
    fun primitiveSuffixAndAs() {
        val src = """
            act main -> i32 {
                print(1'i64)
                print(1'i64 + 2'i64)
                print(3 as i64)
                print(1'u8)
                print(2.5)
                print(2.5'f64 + 0.5)
                val x: i64 = 4'i64
                print(x to i32)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n3\n3\n1\n2.5\n3\n4\n", runProgram(src))
    }

    @Test
    fun comparePromotesInts() {
        val src = """
            act main -> i32 {
                print(if 1 == 1'i64 { 1 } else { 0 })
                print(if 1'u8 < 2 { 1 } else { 0 })
                print(if 1'i64 > 0 { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n1\n1\n", runProgram(src))
    }

    @Test
    fun noImplicitWiden() {
        // 无后缀字面量按对侧适配(1 + 1'i64 的 1 成为 i64)——协同是显式字面量行为;
        // 待物化伪值同样按对侧凝固;具体类型变量(val a: i32)侧没有隐式提升。
        runs(
            """
            act main -> i32 {
                print((1 + 1'i64) to i32)
                return 0
            }
            """.trimIndent(),
            "2\n",
        )
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm(
                """
                act main -> i32 {
                    val a: i32 = 1
                    print((a + 1'i64) as i32)
                    return 0
                }
                """.trimIndent(),
            )
        }
        assertTrue(err.diagnostics.any { it.message.contains("同一数值类型") })
    }

    @Test
    fun boolLogicAndIfExpr() {
        val src = """
            act main() -> i32 {
                val x = if true && false { 1 } else { 0 }
                val y = if true || false { 1 } else { 0 }
                print(x)
                print(y)
                print(if 1 == 1 { 7 } else { 8 })
                return 0
            }
        """.trimIndent()
        assertEquals("0\n1\n7\n", runProgram(src))
    }

    @Test
    fun structContentEq() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                val a = Point#{ x: 1, y: 2 }
                val b = Point#{ x: 1, y: 2 }
                val c = Point#{ x: 3, y: 2 }
                print(if a == b { 1 } else { 0 })
                print(if a == c { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n0\n", runProgram(src))
    }

    @Test
    fun charNegationIsRejected() {
        assertDiagnostic("act main -> i32 { print(-'a) }", "该类型不能取负")
    }

    // ----- 类型名统一从标识符解析（词法不再有类型专词） -----

    @Test
    fun malformedNumericTypeNameIsNamedDiagnostic() {
        // 旧词法会把 i32x 撕成 INT_TYPE + NAME,产生意外的语法错误;现在点名诊断。
        assertDiagnostic(
            "act main -> i32 { val x: i32x = 1; return 0 }",
            "i32x",
        )
    }

    @Test
    fun builtinScalarTypeNamesResolveViaIdentifiers() {
        runs(
            """
            act main -> i32 {
                val b: bool = true
                print(if b { 1 } else { 0 })
                val c: char = 'z
                print(c)
                val s: string = "ok"
                print(s)
                return 0
            }
            """.trimIndent(),
            "1\nz\nok\n",
        )
    }

    @Test
    fun builtinTypeNamesAreSoftKeywords() {
        // bool/string/char 等不再是词法保留字,可作普通名字(类型位置仍解析为内建)。
        runs(
            """
            act main -> i32 {
                val string = "v"
                print(string)
                val bool = 2
                print(bool)
                return 0
            }
            """.trimIndent(),
            "v\n2\n",
        )
    }

    // ----- u8 无符号语义：比较谓词、除法、提升零扩展（intN/uintN 基建的行为锁定） -----

    @Test
    fun u8OrderingIsUnsigned() {
        runs(
            """
            act main -> i32 {
                val hi: u8 = 200'u8
                val lo: u8 = 100'u8
                print(if hi > lo { 1 } else { 0 })
                print(if hi < lo { 1 } else { 0 })
                print(if hi >= 200'u8 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n0\n1\n",
        )
    }

    @Test
    fun u8DivisionIsUnsigned() {
        runs(
            """
            act main -> i32 {
                val a: u8 = 200'u8
                val b: u8 = 3'u8
                print(a / b)
                print(b / a)
                return 0
            }
            """.trimIndent(),
            "66\n0\n",
        )
    }

    @Test
    fun u8PromotesZeroExtendedToI32() {
        runs(
            """
            act main -> i32 {
                val a: u8 = 250'u8
                print(a)
                print((a + 5'u8) as i32)
                print((a as i32) / 10)
                return 0
            }
            """.trimIndent(),
            "250\n255\n25\n",
        )
    }
}
