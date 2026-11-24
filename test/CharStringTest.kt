package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 字符与字符串：char 标量模型、UTF-8 不变量与运行时 trap。 */
class CharStringTest : LumosTest() {
    @Test
    fun charTypeAndCodepoint() {
        val src = """
            act main -> i32 {
                val c: char = 'A
                print(c)
                print(codepoint(c))
                print(if c == 'A { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("A\n65\n1\n", runProgram(src))
    }

    @Test
    fun stringLitPrintLenEqConcat() {
        val src = """
            act main -> i32 {
                val a = "hi"
                print(a)
                print(len(a))
                print(if a == "hi" { 1 } else { 0 })
                print("hel" + "lo")
                print("ab"[1] as i32)
                return 0
            }
        """.trimIndent()
        assertEquals("hi\n2\n1\nhello\n98\n", runProgram(src))
    }

    @Test
    fun charEqU8() {
        val src = """
            act main -> i32 {
                print(if "A"[0] == 'A { 1 } else { 0 })
                print(if "+"[0] == '+ { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n1\n", runProgram(src))
    }

    @Test
    fun bytesViewIsIndependentCopy() {
        val src = """
            act main -> i32 {
                var a = "hi"
                var b = a
                var bs = bytes(b)
                bs[0] = 120
                print(str(bs))
                print(a)
                print(len(a))
                return 0
            }
        """.trimIndent()
        assertEquals("xi\nhi\n2\n", runProgram(src))
    }

    @Test
    fun stringScalarSemantics() {
        val src = """
            act main -> i32 {
                val s = "abé中"
                print(len(s))
                for c in s {
                    print(codepoint(c))
                }
                print(len(bytes(s)))
                return 0
            }
        """.trimIndent()
        assertEquals("4\n97\n98\n233\n20013\n7\n", runProgram(src))
    }

    @Test
    fun bytesStrRoundTrip() {
        val src = """
            act main -> i32 {
                val s = "ab中é"
                var bs = bytes(s)
                print(len(bs))
                print(if str(bs) == s { 1 } else { 0 })
                bs[0] = 65
                print(str(bs))
                print(len(s))
                print(len(str('中)))
                return 0
            }
        """.trimIndent()
        assertEquals("7\n1\nAb中é\n4\n1\n", runProgram(src))
    }

    @Test
    fun chrConstructsAndValidatesScalar() {
        val src = """
            act main -> i32 {
                print(chr(20013))
                print(chr(65))
                print(if is_ascii(chr(65)) { 1 } else { 0 })
                print(if is_ascii(chr(20013)) { 1 } else { 0 })
                print(chr(0))
                return 0
            }
        """.trimIndent()
        assertEquals("中\nA\n1\n0\n\u0000\n", runProgram(src))
    }

    @Test
    fun chrTrapOnSurrogate() {
        val src = """
            act main -> i32 {
                val c = chr(55296)
                print(c)
                return 0
            }
        """.trimIndent()
        expectTrap(src, "invalid codepoint")
    }

    @Test
    fun strFromBytesTrapOnInvalidUtf8() {
        val src = """
            act main -> i32 {
                var bs = bytes("ab")
                bs[1] = 128
                print(str(bs))
                return 0
            }
        """.trimIndent()
        expectTrap(src, "invalid utf8")
    }

    @Test
    fun stringIndexWriteIsRejected() {
        val src = """
            act main -> i32 {
                var s = "ab"
                s[0] = 'c
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("string 不支持下标赋值") })
    }

    @Test
    fun strWrongArgTypeIsRejected() {
        val src = """
            act main -> i32 {
                print(str(1))
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("str 只接受 char、[]i32 或 name") })
    }

    @Test
    fun castToCharIsRejected() {
        val src = """
            act main -> i32 {
                val c = 65 as char
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("构造 char 请用 chr()") })
    }

    // ----- 前缀式字符字面量：'x（直接字符）与 \'xx（十六进制码点） -----

    @Test
    fun charLiteralDirectForms() {
        val src = """
            act main -> i32 {
                print(codepoint('A))
                print(codepoint('中))
                print(codepoint(''))
                print(codepoint('\))
                print(codepoint('😀))
                return 0
            }
        """.trimIndent()
        // 'A=65  '中=20013  ''=撇号39  '\=反斜杠92  '😀=128512
        assertEquals("65\n20013\n39\n92\n128512\n", runProgram(src))
    }

    @Test
    fun charLiteralSpaceIsAllowed() {
        // 空格允许直接书写（规范建议 \'20，此处锁定"词法不拒绝"的语义决策）。
        val src = """
            act main -> i32 {
                print(codepoint(' ))
                return 0
            }
        """.trimIndent()
        assertEquals("32\n", runProgram(src))
    }

    @Test
    fun charLiteralCodeForms() {
        val src = """
            act main -> i32 {
                print(codepoint(\'20))
                print(codepoint(\'09))
                print(codepoint(\'1F600))
                return 0
            }
        """.trimIndent()
        assertEquals("32\n9\n128512\n", runProgram(src))
    }

    @Test
    fun charLiteralCodeRejectsNonScalar() {
        val upper = """
            act main -> i32 { print(codepoint(\'110000)) ; return 0 }
        """.trimIndent()
        assertDiagnostic(upper, "超出 Unicode 上限")

        val surrogate = """
            act main -> i32 { print(codepoint(\'D800)) ; return 0 }
        """.trimIndent()
        assertDiagnostic(surrogate, "代理区")
    }

    @Test
    fun selfAssignWithAliasesKeepsValueAlive() {
        // 回归(LastUse):v0 = v0 的右值读是对旧值的使用;后向活性若先加读后杀死,
        // 读被写吞掉,val v2 = v0 被误判末次 move 清空槽位,后续 upper(v0) 撞 null。
        runs(
            """
            fun id[T](x: T) -> T = x
            def f(p0: i32) -> string {
                var v0 = "ab"
                var v1 = v0
                val v2 = v0
                v0 = v0
                return upper(v0)
            }
            act main() -> i32 {
                print(f(1'i32))
                print(f(id(1'i32)))
                return 0
            }
            """.trimIndent(),
            "AB\nAB\n",
        )
    }

    @Test
    fun selfAssignInLoopWithAllocatingCondition() {
        // 回归(赋值下降):名字赋值必须先 retain 新值再 release 旧值;
        // 反序时自赋值 release 即释放,循环条件里的字符串分配复用该内存 → UAF 崩溃。
        runs(
            """
            fun id[T](x: T) -> T = x
            def f(p0: i32) -> string {
                var v0 = "Hello"
                for i1 in 0..8 {
                    if starts_with("Hello", "He") {
                        v0 = v0
                    }
                }
                return v0
            }
            act main() -> i32 {
                print(f(4'i32))
                print(f(id(4'i32)))
                return 0
            }
            """.trimIndent(),
            "Hello\nHello\n",
        )
    }
}
