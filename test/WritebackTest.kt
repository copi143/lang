package lang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 写回与失败：var 实参的写回语义（普通/可失败函数两套策略）。 */
class WritebackTest : LangTest() {
    @Test
    fun funVarCopyFirstOnFail() {
        val src = """
            struct Point { x: i32 y: i32 }
            variant Err { boom }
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
            variant Err { boom }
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
    fun failableFunVarParamSkipsCow() {
        val src = """
            struct Point { x: i32 y: i32 }
            variant Err { boom }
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("@fn_bump_uq" !in ir)
        val body = ir.substringAfter("define %Res_0 @fn_bump(").substringBefore("\n}")
        assertTrue("store %Flat_Point" in body)
        assertTrue("@rt_clone" !in body)
        assertTrue("@rt_cow" !in body)
        assertTrue("store %Flat_Point %wb, ptr %0" in body)
        assertEquals("2\n3\n", runProgram(src))
    }

    @Test
    fun failableFlatVarParamRollbackOnFail() {
        val src = """
            struct Point { x: i32 y: i32 }
            variant Err { boom }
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
        val ir = Compiler().emitLlvmViaCore(src)
        val body = ir.substringAfter("define %Res_0 @fn_bump(").substringBefore("\n}")
        assertTrue("store %Flat_Point" in body)
        assertEquals("0\n1\n", runProgram(src))
    }

    @Test
    fun failableWriteThenFailKeepsClone() {
        val src = """
            struct Point { x: i32 y: i32 s: string }
            variant Err { boom }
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("@fn_bump_uq" !in ir)
        val body = ir.substringAfter("define %Res_0 @fn_bump(").substringBefore("\n}")
        assertTrue("@rt_clone" in body)
        assertEquals("0\n1\n", runProgram(src))
    }

    @Test
    fun failableFailBeforeWriteDropsClone() {
        val src = """
            struct Point { x: i32 y: i32 }
            variant Err { boom }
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
        val ir = Compiler().emitLlvmViaCore(src)
        val body = ir.substringAfter("define %Res_0 @fn_bump(").substringBefore("\n}")
        assertTrue("store %Flat_Point" in body)
        assertTrue("@rt_clone" !in body)
        assertEquals("-1\n1\n7\n7\n", runProgram(src))
    }

    @Test
    fun failableNoWriteDropsClone() {
        val src = """
            struct Point { x: i32 y: i32 }
            variant Err { boom }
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
        val ir = Compiler().emitLlvmViaCore(src)
        val main = ir.substringAfter("define i32 @fn_main()")
        assertTrue("@rt_cow" !in main)
        val set0 = ir.substringAfter("define void @fn_set0(").substringBefore("\n}")
        assertEquals(1, occurrences(set0, "@rt_cow"))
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
        val ir = Compiler().emitLlvmViaCore(src)
        val main = ir.substringAfter("define i32 @fn_main()")
        assertEquals(1, occurrences(main, "@rt_cow"))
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
        val ir = Compiler().emitLlvmViaCore(src)
        val main = ir.substringAfter("define i32 @fn_main()")
        assertEquals(1, occurrences(main, "@rt_cow"))
        assertEquals("0\n7\n", runProgram(src))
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

}
