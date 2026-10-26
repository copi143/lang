package lang

import lang.diag.CompileError
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 名称与模块：UFCS、标记、use 装载与名称解析类报错。 */
class NameModuleTest : LangTest() {
    @Test
    fun ufcsIsSugar() {
        val src = """
            fun twice(x: i32) -> i32 { return x + x }
            act main -> i32 {
                print(3.twice())
                print(len("ab"))
                print("ab".len())
                return 0
            }
        """.trimIndent()
        assertEquals("6\n2\n2\n", runProgram(src))
    }

    @Test
    fun omitEmptyParamList() {
        val src = """
            fun answer -> i32 { return 42 }
            act main -> i32 {
                print(answer())
                return 0
            }
        """.trimIndent()
        assertEquals("42\n", runProgram(src))
    }

    @Test
    fun markIsCompileTimeOnly() {
        val src = """
            mark Read
            fun f(n: i32, r: Read) -> i32 { return n + 1 }
            act main -> i32 {
                val r = Read
                print(f(41, r))
                print(f(1, Read))
                return 0
            }
        """.trimIndent()
        assertEquals("42\n2\n", runProgram(src))
        val c = Compiler().emitC(src)
        assertTrue("Read" !in c.substringAfter("int32_t fn_f"))
    }

    @Test
    fun markMustBeVal() {
        val src = """
            mark Read
            act main -> i32 {
                var r = Read
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("标记只能用 val") })
    }

    @Test
    fun underscoreIsAName() {
        val src = """
            fun f(_: i32) -> i32 { return 1 }
            act main -> i32 {
                print(f(0))
                return 0
            }
        """.trimIndent()
        assertEquals("1\n", runProgram(src))
    }

    @Test
    fun useImportsDecls() {
        val src = """
            use "list.lang"
            act main -> i32 {
                var xs = ListI32 { buf: array(2), len: 0 }
                xs.push(7)
                print(xs.len)
                print(xs.buf[0])
                return 0
            }
        """.trimIndent()
        assertEquals("1\n7\n", runProgram(src, "examples/user.lang"))
    }

    @Test
    fun useMissingFile() {
        val src = """
            use "nope.lang"
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src, "examples/user.lang") }
        assertTrue(err.diagnostics.any { it.message.contains("找不到文件") })
    }

    @Test
    fun useCycle() {
        val dir = Files.createTempDirectory("languse")
        dir.resolve("a.lang").toFile().writeText(
            """use "b.lang"
act main -> i32 { return 0 }
"""
        )
        dir.resolve("b.lang").toFile().writeText(
            """use "a.lang"
"""
        )
        val a = dir.resolve("a.lang")
        val err = assertFailsWith<CompileError> { Compiler().emitC(a.toFile().readText(), a.toString()) }
        assertTrue(err.diagnostics.any { it.message.contains("循环导入") })
    }



    @Test
    fun duplicateStructIsRejected() {
        assertDiagnostic(
            "struct Point { x: i32 y: i32 }\nstruct Point { x: i32 }\nact main -> i32 { return 0 }",
            "重复的结构体 Point",
        )
    }

    @Test
    fun duplicateFunIsRejected() {
        assertDiagnostic(
            "fun f() -> i32 { return 1 }\nfun f() -> i32 { return 2 }\nact main -> i32 { print(f()) }",
            "重复的函数 f",
        )
    }

    @Test
    fun duplicateLocalNameIsRejected() {
        assertDiagnostic("act main -> i32 { val a = 1 val a = 2 print(a) }", "重复的名字 a")
    }

    @Test
    fun unknownStructIsRejected() {
        assertDiagnostic("act main -> i32 { val p = Nope { x: 1 } }", "未知结构体 Nope")
    }

    @Test
    fun structFieldNotFoundIsRejected() {
        assertDiagnostic(
            "struct Point { x: i32 y: i32 }\nact main -> i32 { val a = Point { x: 1, y: 2 } print(a.z) }",
            "Point 没有字段 z",
        )
    }

    @Test
    fun unknownVariantInMatchIsRejected() {
        assertDiagnostic(
            """enum Err { boom }
            fun f(e: Err) -> i32 {
                return match e {
                    boom => 1
                    nope(3) => 2
                    _ => 0
                }
            }
            act main -> i32 { }
            """.trimIndent(),
            "未知变体 nope",
        )
    }

    @Test
    fun patternNeedsPayloadBinding() {
        assertDiagnostic(
            """enum Val { none, some(i32) }
            fun f(v: Val) -> i32 {
                return match v {
                    none => 0
                    some => 2
                }
            }
            act main -> i32 { print(f(some(1))) }
            """.trimIndent(),
            "some 需要绑定载荷",
        )
    }
}