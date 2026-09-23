package lang

import lang.diag.CompileError
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CompilerTest {
    @Test
    fun cowSplitsOnWrite() {
        val src = javaClass.getResource("/cow.lang")?.readText()
            ?: java.io.File("examples/cow.lang").readText()
        val out = runProgram(src)
        assertEquals("1\n10\n", out)
    }

    @Test
    fun funCannotCallPrint() {
        val src = """
            fun main() -> i32 {
                print(1)
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("fun 不能调用 act") })
    }

    @Test
    fun primitivesAreUnboxed() {
        val c = Compiler().emitC(java.io.File("examples/cow.lang").readText())
        assertTrue("rt_box_i32" !in c)
        assertTrue("rt_cow" in c)
        assertTrue("int32_t" in c)
        val fn = c.substringAfter("fn_main").substringBefore("\nint main")
        val afterReturn = fn.substringAfterLast("return 0;")
        assertTrue("rt_release" !in afterReturn)
    }

    @Test
    fun mutAliasesInPlace() {
        val out = runProgram(java.io.File("examples/mut.lang").readText())
        assertEquals("10\n10\n", out)
    }

    @Test
    fun mutCannotAliasWithLet() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                mut a = Point { x: 1, y: 2 }
                val b = a
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("mut 不能和 val/var 别名") })
    }

    @Test
    fun cowCannotBecomeMut() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                val a = Point { x: 1, y: 2 }
                mut b = a
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("不能把 COW 引用变成 mut") })
    }

    @Test
    fun funCannotUseMut() {
        val src = """
            struct Point { x: i32 y: i32 }
            fun f() -> i32 {
                mut a = Point { x: 1, y: 2 }
                return a.x
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("fun 里不能使用 mut") })
    }

    @Test
    fun valCannotWriteField() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                val a = Point { x: 1, y: 2 }
                a.x = 3
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("只读") })
    }

    @Test
    fun fibForEnumMatchDefConst() {
        val out = runProgram(java.io.File("examples/rich.lang").readText())
        assertEquals("45\n55\n7\n0\n1\n", out)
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
                val a = Point { x: 1, y: 2 }
                val b = Point { x: 1, y: 2 }
                val c = Point { x: 3, y: 2 }
                print(if a == b { 1 } else { 0 })
                print(if a == c { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n0\n", runProgram(src))
    }

    @Test
    fun errorOrCatch() {
        val src = """
            enum Err { boom }
            fun f(n: i32) -> i32 or Err {
                if n == 0 {
                    fail boom
                }
                return n + 1
            }
            act main() -> i32 {
                print(f(0) or -1)
                print(f(2) or -1)
                return 0
            }
        """.trimIndent()
        assertEquals("-1\n3\n", runProgram(src))
    }

    @Test
    fun actMustCatchError() {
        val src = """
            enum Err { boom }
            fun f() -> i32 or Err { fail boom }
            act main() -> i32 {
                print(f())
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("必须用 or 处理错误") })
    }

    @Test
    fun orOnBoolIsError() {
        val src = """
            act main() -> i32 {
                val x = true or false
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("or 只能用于 T or E") })
    }

    @Test
    fun funVarCopyFirstOnFail() {
        val src = """
            struct Point { x: i32 y: i32 }
            enum Err { boom }
            fun bump(var p: Point) -> i32 or Err {
                p.x = p.x + 1
                fail boom
            }
            act main() -> i32 {
                var p = Point { x: 1, y: 2 }
                val n = bump(p) or 0
                print(p.x)
                print(n)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n0\n", runProgram(src))
    }

    @Test
    fun funVarCopyFirstOnSuccess() {
        val src = """
            struct Point { x: i32 y: i32 }
            enum Err { boom }
            fun bump(var p: Point) -> i32 or Err {
                p.x = p.x + 1
                return p.x
            }
            act main() -> i32 {
                var p = Point { x: 1, y: 2 }
                val n = bump(p) or 0
                print(p.x)
                print(n)
                return 0
            }
        """.trimIndent()
        assertEquals("2\n2\n", runProgram(src))
    }

    @Test
    fun arrayCowOnWrite() {
        val src = """
            act main() -> i32 {
                var a = array(2)
                a[0] = 1
                a[1] = 2
                var b = a
                b[0] = 9
                print(a[0])
                print(b[0])
                print(len(a))
                return 0
            }
        """.trimIndent()
        assertEquals("1\n9\n2\n", runProgram(src))
    }

    @Test
    fun mutArrayAliases() {
        val src = """
            act main() -> i32 {
                mut a = array(1)
                a[0] = 1
                mut b = a
                b[0] = 5
                print(a[0])
                print(b[0])
                return 0
            }
        """.trimIndent()
        assertEquals("5\n5\n", runProgram(src))
    }

    @Test
    fun valCannotIndexAssign() {
        val src = """
            act main() -> i32 {
                val a = array(1)
                a[0] = 1
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("只读") })
    }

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
    fun listI32InUserCode() {
        val out = runProgram(java.io.File("examples/list.lang").readText())
        assertEquals("3\n10\n20\n30\n3\n4\n40\n", out)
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
    fun primitiveSuffixAndAs() {
        val src = """
            act main -> i32 {
                print(1_i64)
                print(1_i64 + 2_i64)
                print(3 as i64)
                print(1_u8)
                print(2.5)
                print(2.5_f64 + 0.5)
                val x: i64 = 4_i64
                print(x as i32)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n3\n3\n1\n2.5\n3\n4\n", runProgram(src))
    }

    @Test
    fun comparePromotesInts() {
        val src = """
            act main -> i32 {
                print(if 1 == 1_i64 { 1 } else { 0 })
                print(if 1_u8 < 2 { 1 } else { 0 })
                print(if 1_i64 > 0 { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n1\n1\n", runProgram(src))
    }

    @Test
    fun noImplicitWiden() {
        val src = """
            act main -> i32 {
                print(1 + 1_i64)
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("同一数值类型") })
    }

    @Test
    fun charTypeAndCodepoint() {
        val src = """
            act main -> i32 {
                val c: char = 'A'
                print(c)
                print(codepoint(c))
                print(if c == 'A' { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("A\n65\n1\n", runProgram(src))
    }

    @Test
    fun forInArrayAndString() {
        val out = runProgram(java.io.File("examples/walk.lang").readText())
        assertEquals("10\n20\n30\n60\n97\n98\n", out)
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
    fun stringCowOnWrite() {
        val src = """
            act main -> i32 {
                var a = "ab"
                var b = a
                b[0] = 120_u8
                print(a)
                print(b)
                return 0
            }
        """.trimIndent()
        assertEquals("ab\nxb\n", runProgram(src))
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
    fun matchI32() {
        val src = """
            fun f(n: i32) -> i32 {
                return match n {
                    0 => 1
                    _ => n
                }
            }
            act main() -> i32 {
                print(f(0))
                print(f(3))
                return 0
            }
        """.trimIndent()
        assertEquals("1\n3\n", runProgram(src))
    }

    @Test
    fun sortExample() {
        val out = runProgram(java.io.File("examples/sort.lang").readText())
        assertEquals("1\n1\n3\n4\n5\n", out)
    }

    @Test
    fun caesarExample() {
        val out = runProgram(java.io.File("examples/caesar.lang").readText())
        assertEquals("uryyb\nuryyb\naryyb\n", out)
    }

    @Test
    fun stackExample() {
        val out = runProgram(java.io.File("examples/stack.lang"))
        assertEquals("3\n2\n1\n1\n", out)
    }

    @Test
    fun orBindError() {
        val src = """
            enum Err { boom, other }
            fun f(n: i32) -> i32 or Err {
                if n == 0 { fail boom }
                if n == 1 { fail other }
                return n
            }
            fun code(e: Err) -> i32 {
                return match e {
                    boom => -1
                    other => -2
                }
            }
            act main -> i32 {
                print(f(2) or e => code(e))
                print(f(0) or e => code(e))
                print(f(1) or e => code(e))
                return 0
            }
        """.trimIndent()
        assertEquals("2\n-1\n-2\n", runProgram(src))
    }

    @Test
    fun varScalarWriteback() {
        val src = """
            fun bump(var n: i32) {
                n = n + 1
            }
            act main -> i32 {
                var x = 1
                bump(x)
                print(x)
                return 0
            }
        """.trimIndent()
        assertEquals("2\n", runProgram(src))
    }

    @Test
    fun breakInWhile() {
        val src = """
            act main -> i32 {
                var i = 0
                while i < 10 {
                    if i == 3 { break }
                    i = i + 1
                }
                print(i)
                return 0
            }
        """.trimIndent()
        assertEquals("3\n", runProgram(src))
    }

    @Test
    fun breakOutsideLoop() {
        val src = """
            act main -> i32 {
                break
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("break 只能用在循环里") })
    }

    @Test
    fun mutCannotShareArgWithVal() {
        val src = """
            struct Point { x: i32 y: i32 }
            act f(mut a: Point, b: Point) {}
            act main -> i32 {
                mut p = Point { x: 1, y: 2 }
                f(p, p)
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("mut 不能和 val/var 别名") })
    }

    @Test
    fun orFailPropagates() {
        val src = """
            enum Err { boom, other }
            fun f(n: i32) -> i32 or Err {
                if n == 0 { fail boom }
                return n
            }
            fun g(n: i32) -> i32 or Err {
                val x = f(n) or fail
                return x + 1
            }
            fun wrap(n: i32) -> i32 or Err {
                val x = f(n) or fail other
                return x
            }
            act main -> i32 {
                print(g(2) or -1)
                print(g(0) or -1)
                print(f(0) or f(3) or -1)
                print(f(0) or { -2 })
                print(wrap(0) or -1)
                return 0
            }
        """.trimIndent()
        assertEquals("3\n-1\n3\n-2\n-1\n", runProgram(src))
    }

    @Test
    fun bareFailMustFollowOr() {
        val src = """
            enum Err { boom }
            fun f() -> i32 or Err { fail }
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("裸 fail") })
    }

    @Test
    fun charEqU8() {
        val src = """
            act main -> i32 {
                print(if "A"[0] == 'A' { 1 } else { 0 })
                print(if "+"[0] == '+' { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n1\n", runProgram(src))
    }

    @Test
    fun sieveExample() {
        val out = runProgram(java.io.File("examples/sieve.lang").readText())
        assertEquals("2\n3\n5\n7\n11\n13\n17\n19\n", out)
    }

    @Test
    fun searchExample() {
        val out = runProgram(java.io.File("examples/search.lang").readText())
        assertEquals("3\n0\n4\n-1\n", out)
    }

    @Test
    fun palExample() {
        val out = runProgram(java.io.File("examples/pal.lang").readText())
        assertEquals("1\n0\n1\n1\n0\n", out)
    }

    @Test
    fun infixExample() {
        val out = runProgram(java.io.File("examples/infix.lang").readText())
        assertEquals("11\n14\n7\n5\n3\n2\n-1\n-1\n7\n", out)
    }

    @Test
    fun vmExample() {
        val out = runProgram(java.io.File("examples/vm.lang"))
        assertEquals("14\n7\n-1\n-1\n", out)
    }

    @Test
    fun rpnExample() {
        val out = runProgram(java.io.File("examples/rpn.lang"))
        assertEquals("14\n18\n5\n6\n-1\n-1\n-1\n7\n", out)
    }

    @Test
    fun charsExample() {
        val out = runProgram(java.io.File("examples/chars.lang").readText())
        assertEquals("A\nz\n65\n122\n1\n", out)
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
        dir.resolve("a.lang").toFile().writeText("""use "b.lang"
act main -> i32 { return 0 }
""")
        dir.resolve("b.lang").toFile().writeText("""use "a.lang"
""")
        val a = dir.resolve("a.lang")
        val err = assertFailsWith<CompileError> { Compiler().emitC(a.toFile().readText(), a.toString()) }
        assertTrue(err.diagnostics.any { it.message.contains("循环导入") })
    }

    private fun runProgram(file: java.io.File): String = runProgram(file.readText(), file.path)

    private fun runProgram(src: String, fileName: String = "test.lang"): String {
        val dir = Files.createTempDirectory("langc")
        val cFile = dir.resolve("out.c")
        val bin = dir.resolve("out")
        cFile.toFile().writeText(Compiler().emitC(src, fileName))
        val gcc = ProcessBuilder("gcc", "-std=c11", "-O0", "-o", bin.toString(), cFile.toString())
            .redirectErrorStream(true)
            .start()
        val gccOut = gcc.inputStream.readBytes().decodeToString()
        check(gcc.waitFor() == 0) { "gcc failed:\n$gccOut\n${cFile.toFile().readText()}" }
        val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        val out = run.inputStream.readBytes().decodeToString()
        check(run.waitFor() == 0) { "program failed:\n$out" }
        return out
    }
}
