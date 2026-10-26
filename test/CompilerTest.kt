package lang

import lang.diag.Category
import lang.diag.CompileError
import lang.diag.Diagnostic
import lang.diag.Severity
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class CompilerTest {
    @Test
    fun cowSplitsOnWrite() {
        val src = javaClass.getResource("/cow.lang")?.readText() ?: java.io.File("examples/cow.lang").readText()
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
        assertEquals("10\n20\n30\n60\na\nb\n", out)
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
                print(len(str('中')))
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
                s[0] = 'c'
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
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
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("str 只接受 char 或 []i32") })
    }

    @Test
    fun diagnosticsCarryCategoryAndSeverity() {
        fun diagOf(src: String, contains: String): Diagnostic {
            val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
            return err.diagnostics.first { it.message.contains(contains) }
        }

        assertEquals(
            Category.Type,
            diagOf("act main -> i32 { val x = \"a\" + 1 }", "类型不匹配").category,
        )
        assertEquals(
            Category.Result,
            diagOf("act main -> i32 { val r = Result::ok(1) }", "Result 构造需要").category,
        )
        assertEquals(
            Category.Effect,
            diagOf(
                "fun bar() -> i32 { return 1 } act main -> i32 { bar() }",
                "函数调用结果未被使用",
            ).category,
        )
        assertEquals(
            Category.Alias,
            diagOf("act main -> i32 { val a = 1 a = 2 }", "val 绑定不可重绑定").category,
        )
        assertEquals(
            Category.Name,
            diagOf("act main -> i32 { print(y) }", "未定义的名字").category,
        )
        assertEquals(
            Category.Char,
            diagOf("act main -> i32 { var s = \"ab\" s[0] = 'c' }", "string 不支持下标赋值").category,
        )
        assertEquals(
            Category.Syntax,
            diagOf("act main -> i32 { break }", "break 只能用在循环里").category,
        )
        assertEquals(
            Category.Unimplemented,
            diagOf("fun g<T>(x: T) -> T { return x } act main -> i32 { }", "泛型第一版未实现").category,
        )
        // 错误诊断的输出格式带类别标签
        val d = diagOf("act main -> i32 { var s = \"ab\" s[0] = 'c' }", "string 不支持下标赋值")
        assertTrue(d.toString().contains(": 字符: "))
        assertEquals(Severity.Error, d.severity)
    }

    @Test
    fun castToCharIsRejected() {
        val src = """
            act main -> i32 {
                val c = 65 as char
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("构造 char 请用 chr()") })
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
        assertEquals("uryyb\nB\n", out)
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
            fun rethrow(n: i32) -> i32 or Err {
                val x = f(n) or fail other
                return x
            }
            act main -> i32 {
                print(g(2) or -1)
                print(g(0) or -1)
                print(f(0) or f(3) or -1)
                print(f(0) or { -2 })
                print(rethrow(0) or -1)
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
        assertEquals("A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n", out)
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
    fun uniqueWritesSkipCow() {
        val src = """
            act main() -> i32 {
                var a = array(3)
                a[0] = 1
                a[1] = 2
                a[2] = 3
                print(a[0] + a[1] + a[2])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_a = rt_cow" !in c)
        assertEquals("6\n", runProgram(src))
    }

    @Test
    fun sharedWritesKeepCow() {
        val src = """
            act main() -> i32 {
                var a = array(2)
                a[0] = 1
                var b = a
                b[0] = 9
                b[1] = 8
                print(a[0])
                print(b[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_a = rt_cow" !in c)
        assertEquals(2, occurrences(c, "v_b = rt_cow"))
        assertEquals("1\n9\n", runProgram(src))
    }

    @Test
    fun valAliasFlatCopies() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                var a = Point { x: 1, y: 2 }
                val b = a
                a.x = 3
                print(b.x)
                print(a.x)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("rt_cow" !in c.substringAfter("int32_t fn_main"))
        assertTrue("v_a.x = 3;" in c)
        assertEquals("1\n3\n", runProgram(src))
    }

    @Test
    fun failableFunVarParamSkipsCow() {
        val src = """
            struct Point { x: i32 y: i32 }
            enum Err { boom }
            fun bump(var p: Point) -> i32 or Err {
                p.x = p.x + 1
                p.y = p.y + 1
                return p.x
            }
            act main() -> i32 {
                var p = Point { x: 1, y: 2 }
                print(bump(p) or 0)
                print(p.y)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("fn_bump_uq" !in c)
        val body = c.substringAfter("Res_i32_i32 fn_bump(Point* p_p) {").substringBefore("\n}")
        assertTrue("Point v_p = *p_p;" in body)
        assertTrue("rt_clone" !in body)
        assertTrue("rt_cow" !in body)
        assertTrue("*p_p = v_p;" in body)
        assertEquals("2\n3\n", runProgram(src))
    }

    @Test
    fun failableFlatVarParamRollbackOnFail() {
        val src = """
            struct Point { x: i32 y: i32 }
            enum Err { boom }
            fun bump(var p: Point) -> i32 or Err {
                p.x = p.x + 1
                fail boom
            }
            act main() -> i32 {
                var p = Point { x: 1, y: 2 }
                print(bump(p) or 0)
                print(p.x)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        val body = c.substringAfter("Res_i32_i32 fn_bump(Point* p_p) {").substringBefore("\n}")
        assertTrue("Point v_p = *p_p;" in body)
        assertEquals("0\n1\n", runProgram(src))
    }

    @Test
    fun failableWriteThenFailKeepsClone() {
        val src = """
            struct Point { x: i32 y: i32 s: string }
            enum Err { boom }
            fun bump(var p: Point) -> i32 or Err {
                p.x = p.x + 1
                fail boom
            }
            act main() -> i32 {
                var p = Point { x: 1, y: 2, s: "a" }
                print(bump(p) or 0)
                print(p.x)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("fn_bump_uq" !in c)
        val body = c.substringAfter("Res_i32_i32 fn_bump(Obj** p_p) {").substringBefore("\n}")
        assertTrue("rt_clone" in body)
        assertEquals("0\n1\n", runProgram(src))
    }

    @Test
    fun failableFailBeforeWriteDropsClone() {
        val src = """
            struct Point { x: i32 y: i32 }
            enum Err { boom }
            fun bump(var p: Point, n: i32) -> i32 or Err {
                if n == 0 { fail boom }
                p.x = n
                return p.x
            }
            act main() -> i32 {
                var p = Point { x: 1, y: 2 }
                print(bump(p, 0) or -1)
                print(p.x)
                print(bump(p, 7) or -1)
                print(p.x)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        val body = c.substringAfter("Res_i32_i32 fn_bump(Point* p_p, int32_t v_n) {").substringBefore("\n}")
        assertTrue("Point v_p = *p_p;" in body)
        assertTrue("rt_clone" !in body)
        assertEquals("-1\n1\n7\n7\n", runProgram(src))
    }

    @Test
    fun failableNoWriteDropsClone() {
        val src = """
            struct Point { x: i32 y: i32 }
            enum Err { boom }
            fun readx(p: Point) -> i32 or Err {
                if p.x < 0 { fail boom }
                return p.x
            }
            act main() -> i32 {
                var p = Point { x: 1, y: 2 }
                print(readx(p) or -1)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n", runProgram(src))
    }

    @Test
    fun nonFailableVarParamKeepsCow() {
        val src = """
            fun set0(var a: []i32) {
                a[0] = 0
            }
            act main() -> i32 {
                var a = array(1)
                a[0] = 5
                set0(a)
                print(a[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_a = rt_cow" !in c.substringAfter("int main"))
        assertEquals(1, occurrences(c.substringBefore("int main"), "v_a = rt_cow"))
        assertEquals("0\n", runProgram(src))
    }

    @Test
    fun writeInsideForInKeepsCow() {
        val src = """
            act main() -> i32 {
                var a = array(2)
                a[0] = 1
                a[1] = 2
                var s = 0
                for x in a {
                    a[0] = 9
                    s = s + x
                }
                print(s)
                print(a[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertEquals(1, occurrences(c, "v_a = rt_cow"))
        assertEquals("3\n9\n", runProgram(src))
    }

    @Test
    fun escapedIntoStructKeepsCow() {
        val src = """
            struct Box { items: []i32 }
            act main() -> i32 {
                var a = array(1)
                val box = Box { items: a }
                a[0] = 7
                print(box.items[0])
                print(a[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertEquals(1, occurrences(c, "v_a = rt_cow"))
        assertEquals("0\n7\n", runProgram(src))
    }

    @Test
    fun lastUseBindMoves() {
        val src = """
            act main() -> i32 {
                var a = array(2)
                a[0] = 1
                var b = a
                b[1] = 5
                print(b[0] + b[1])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_a = 0;" in c)
        assertTrue("rt_retain(v_a)" !in c)
        assertTrue("v_b = rt_cow" !in c)
        assertEquals("6\n", runProgram(src))
    }

    @Test
    fun nonLastUseKeepsRetain() {
        val src = """
            act main() -> i32 {
                var a = array(1)
                a[0] = 1
                var b = a
                b[0] = 9
                print(a[0])
                print(b[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_a = 0;" !in c)
        assertEquals("1\n9\n", runProgram(src))
    }

    @Test
    fun returnMoves() {
        val src = """
            fun mk() -> []i32 {
                var a = array(2)
                a[0] = 7
                return a
            }
            act main() -> i32 {
                print(mk()[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_a = 0;" in c)
        assertEquals("7\n", runProgram(src))
    }

    @Test
    fun movedValArgKeepsResultUnique() {
        val src = """
            fun take(xs: []i32) -> []i32 {
                return xs
            }
            act main() -> i32 {
                var b = array(1)
                b[0] = 3
                var c = take(b)
                c[0] = 9
                print(c[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_b = 0;" in c)
        assertTrue("v_c = rt_cow" !in c)
        assertEquals("9\n", runProgram(src))
    }

    @Test
    fun loopBindNotMoved() {
        val src = """
            act main() -> i32 {
                var xs = array(1)
                xs[0] = 7
                var i = 0
                while i < 3 {
                    var b = xs
                    i = i + 1
                }
                print(xs[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_xs = 0;" !in c)
        assertEquals("7\n", runProgram(src))
    }

    @Test
    fun paramNotMoved() {
        val src = """
            enum Err { boom }
            fun f(var p: []i32) -> i32 or Err {
                var b = p
                b[0] = 1
                return b[0]
            }
            act main() -> i32 {
                var a = array(1)
                a[0] = 5
                print(f(a) or 0)
                print(a[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_p = 0;" !in c)
        assertEquals("1\n5\n", runProgram(src))
    }

    @Test
    fun movedIntoStructField() {
        val src = """
            struct Box { items: []i32 }
            act main() -> i32 {
                var a = array(1)
                a[0] = 4
                val box = Box { items: a }
                print(box.items[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("v_a = 0;" in c)
        assertEquals("4\n", runProgram(src))
    }

    @Test
    fun sharedArgThroughVarParam() {
        val src = """
            fun set0(var a: []i32) {
                a[0] = 0
            }
            act main() -> i32 {
                var a = array(1)
                a[0] = 1
                var b = a
                set0(b)
                set0(a)
                print(a[0])
                print(b[0])
                return 0
            }
        """.trimIndent()
        assertEquals("0\n0\n", runProgram(src))
    }

    @Test
    fun rebindVarObjParam() {
        val src = """
            fun reset(var a: []i32) {
                a = array(3)
                a[0] = 7
            }
            act main() -> i32 {
                var a = array(1)
                reset(a)
                print(len(a))
                print(a[0])
                return 0
            }
        """.trimIndent()
        assertEquals("3\n7\n", runProgram(src))
    }

    @Test
    fun uniqueVariantCalledWhenArgUnique() {
        val src = """
            fun set0(var a: []i32) {
                a[0] = 0
            }
            act main() -> i32 {
                var a = array(1)
                a[0] = 5
                set0(a)
                print(a[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("fn_set0_uq" in c)
        assertTrue("fn_set0_uq(&v_a);" in c)
        val uq = c.substringAfter("fn_set0_uq(Obj** p_a) {").substringBefore("\n}")
        assertTrue("rt_cow" !in uq)
        assertEquals("0\n", runProgram(src))
    }

    @Test
    fun normalVariantCalledWhenArgShared() {
        val src = """
            fun set0(var a: []i32) {
                a[0] = 0
            }
            act main() -> i32 {
                var a = array(1)
                a[0] = 1
                var b = a
                set0(a)
                print(a[0])
                print(b[0])
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("fn_set0(&v_a);" in c)
        assertEquals("0\n1\n", runProgram(src))
    }

    @Test
    fun flatStructHasNoRuntimeCalls() {
        val src = """
            struct Point { x: i32 y: i32 }
            fun move(var p: Point, dx: i32) {
                p.x = p.x + dx
            }
            fun sum(p: Point) -> i32 { return p.x + p.y }
            act main() -> i32 {
                var a = Point { x: 1, y: 2 }
                move(a, 10)
                print(sum(a))
                print(a.x)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("typedef struct Point {" in c)
        assertTrue("rt_new_record" !in c.substringAfter("int32_t fn_main(void) {"))
        val move = c.substringAfter("void fn_move(Point* p_p, int32_t v_dx) {").substringBefore("\n}")
        assertTrue("rt_retain" !in move)
        assertTrue("rt_clone" !in move)
        assertTrue("rt_cow" !in move)
        assertTrue("*p_p = v_p;" in move)
        assertEquals("13\n11\n", runProgram(src))
    }

    @Test
    fun flatStructInOrReturn() {
        val src = """
            struct Point { x: i32 y: i32 }
            enum Err { boom }
            fun mk(n: i32) -> Point or Err {
                if n < 0 { fail boom }
                return Point { x: n, y: n }
            }
            act main() -> i32 {
                val p = mk(3) or Point { x: 0, y: 0 }
                print(p.x + p.y)
                val q = mk(0 - 1) or Point { x: 9, y: 9 }
                print(q.x)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("Res_Point_i32" in c)
        assertEquals("6\n9\n", runProgram(src))
    }

    @Test
    fun nestedStructStaysBoxed() {
        val src = """
            struct Inner { x: i32 }
            struct Outer { i: Inner y: i32 }
            act main() -> i32 {
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("typedef struct Inner {" !in c)
        assertTrue("typedef struct Outer {" !in c)
    }

    @Test
    fun mutTouchedStructStaysBoxed() {
        val src = """
            struct Point { x: i32 y: i32 }
            act main() -> i32 {
                mut a = Point { x: 1, y: 2 }
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("typedef struct Point {" !in c)
    }

    @Test
    fun bigStructStaysBoxed() {
        val src = """
            struct Big { a: i32 b: i32 c: i32 d: i32 e: i32 f: i32 g: i32 h: i32 i: i32 }
            act main() -> i32 {
                var x = Big { a: 1, b: 2, c: 3, d: 4, e: 5, f: 6, g: 7, h: 8, i: 9 }
                print(x.i)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("typedef struct Big {" !in c)
        assertEquals("9\n", runProgram(src))
    }

    @Test
    fun flatStructEqAndReturn() {
        val src = """
            struct Point { x: i32 y: i32 }
            fun mk(a: i32) -> Point { return Point { x: a, y: a + 1 } }
            act main() -> i32 {
                val p = mk(1)
                val q = mk(1)
                print(if p == q { 1 } else { 0 })
                print(if p == mk(2) { 1 } else { 0 })
                return 0
            }
        """.trimIndent()
        assertEquals("1\n0\n", runProgram(src))
    }

    @Test
    fun flatEnumIsInt() {
        val src = """
            enum Op { add, sub }
            enum Err { boom }
            fun apply(op: Op, a: i32) -> i32 or Err {
                return match op {
                    add => a + 1
                    sub => a - 1
                    _ => 0
                }
            }
            act main() -> i32 {
                print(apply(add, 10) or 0)
                print(apply(sub, 10) or 0)
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("fn_apply(int32_t v_op, int32_t v_a)" in c)
        assertTrue("rt_new_record" !in c.substringAfter("Res_i32_i32 fn_apply"))
        assertEquals("11\n9\n", runProgram(src))
    }

    @Test
    fun payloadEnumStaysBoxed() {
        val src = """
            enum Val { none, some(i32) }
            fun get(v: Val) -> i32 {
                return match v {
                    none => 0
                    some(x) => x
                }
            }
            act main() -> i32 {
                print(get(some(42)))
                print(get(none))
                return 0
            }
        """.trimIndent()
        val c = Compiler().emitC(src)
        assertTrue("rt_new_record" in c)
        assertEquals("42\n0\n", runProgram(src))
    }

    private fun occurrences(s: String, sub: String): Int = s.split(sub).size - 1

    private fun runProgram(file: java.io.File): String = runProgram(file.readText(), file.path)

    private fun runProgram(src: String, fileName: String = "test.lang"): String {
        val dir = Files.createTempDirectory("langc")
        val cFile = dir.resolve("out.c")
        val bin = dir.resolve("out")
        cFile.toFile().writeText(Compiler().emitC(src, fileName))
        val gcc =
            ProcessBuilder("gcc", "-std=c11", "-O0", "-o", bin.toString(), cFile.toString()).redirectErrorStream(true)
                .start()
        val gccOut = gcc.inputStream.readBytes().decodeToString()
        check(gcc.waitFor() == 0) { "gcc failed:\n$gccOut\n${cFile.toFile().readText()}" }
        val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
        val out = run.inputStream.readBytes().decodeToString()
        check(run.waitFor() == 0) { "program failed:\n$out" }
        return out
    }

    // 运行时 trap 断言：die() 输出 "rt: <msg>" 且进程非零退出
    private fun expectTrap(src: String, expected: String) {
        val err = assertFailsWith<IllegalStateException> { runProgram(src) }
        assertTrue(err.message.orEmpty().contains("rt: $expected"))
    }

    @Test
    fun actCallAsStatementIsAllowed() {
        val src = """
            act foo() -> i32 {
                print(1)
                return 1
            }
            act main() -> i32 {
                foo()
                return 0
            }
        """.trimIndent()
        assertEquals("1\n", runProgram(src))
    }

    @Test
    fun funCallAsStatementIsRejected() {
        val src = """
            fun bar() -> i32 {
                return 1
            }
            act main() -> i32 {
                bar()
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("函数调用结果未被使用") })
    }

    @Test
    fun binaryExprAsStatementIsRejected() {
        val src = """
            act foo() -> i32 {
                print(1)
                return 1
            }
            act main() -> i32 {
                foo() + 1
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitC(src) }
        assertTrue(err.diagnostics.any { it.message.contains("表达式结果未被使用") })
    }

    @Test
    fun valAssignmentWithUnusedResultIsAllowed() {
        val src = """
            act foo() -> i32 {
                print(1)
                return 1
            }
            act main() -> i32 {
                val xxx = foo() + 1
                print(xxx)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n2\n", runProgram(src))
    }

}
