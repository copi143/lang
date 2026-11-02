package lang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 唯一性与移动：独占判定引发的 COW 省略、move 与所有权的 LLVM IR 证据。 */
class UniquenessTest : LangTest() {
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
        val ir = Compiler().emitLlvmViaCore(src)
        val main = ir.substringAfter("define i32 @fn_main()")
        assertTrue("@rt_cow" !in main)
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
        val ir = Compiler().emitLlvmViaCore(src)
        val main = ir.substringAfter("define i32 @fn_main()")
        assertEquals(2, occurrences(main, "@rt_cow"))
        assertEquals("1\n9\n", runProgram(src))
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
        val ir = Compiler().emitLlvmViaCore(src)
        val main = ir.substringAfter("define i32 @fn_main()")
        assertTrue("store ptr null, ptr %v.a" in ir)
        assertTrue("@rt_retain(ptr %v.a" !in ir)
        assertTrue("@rt_cow" !in main)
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("store ptr null, ptr %v.a" !in ir)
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
        val ir = Compiler().emitLlvmViaCore(src)
        val mk = ir.substringAfter("define ptr @fn_mk()")
        assertTrue("store ptr null, ptr %v.a" in mk)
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
        val ir = Compiler().emitLlvmViaCore(src)
        val main = ir.substringAfter("define i32 @fn_main()")
        assertTrue("store ptr null, ptr %v.b" in main)
        assertTrue("@rt_cow" !in main)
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("store ptr null, ptr %v.xs" !in ir)
        assertEquals("7\n", runProgram(src))
    }

    @Test
    fun paramNotMoved() {
        val src = """
            variant Err { boom }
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("store ptr null, ptr %v.p" !in ir)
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("store ptr null, ptr %v.a" in ir)
        assertEquals("4\n", runProgram(src))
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("@fn_set0_uq" in ir)
        assertTrue("call void @fn_set0_uq(ptr %v.a)" in ir)
        val uq = ir.substringAfter("define void @fn_set0_uq(").substringBefore("\n}")
        assertTrue("@rt_cow" !in uq)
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
        val ir = Compiler().emitLlvmViaCore(src)
        val main = ir.substringAfter("define i32 @fn_main()")
        assertTrue("call void @fn_set0(ptr %v.a)" in main)
        assertTrue("@fn_set0_uq" !in main)
        assertEquals("0\n1\n", runProgram(src))
    }

}
