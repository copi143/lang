package lang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 值布局：flat struct/variant 的拆箱条件与 LLVM IR 证据。 */
class LayoutTest : LangTest() {
    @Test
    fun primitivesAreUnboxed() {
        val ir = Compiler().emitLlvmViaCore(java.io.File("examples/cow.lang").readText())
        assertTrue("rt_box_i32" !in ir)
        assertTrue("@rt_cow" in ir)
        assertTrue("i32" in ir)
        val main = ir.substringAfter("define i32 @fn_main()").substringBefore("\n}")
        assertTrue("@rt_release" !in main)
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("%Flat_Point = type { i32, i32 }" in ir)
        val main = ir.substringAfter("define i32 @fn_main()").substringBefore("\n}")
        assertTrue("@rt_new_record" !in main)
        val move = ir.substringAfter("define void @fn_move(").substringBefore("\n}")
        assertTrue("@rt_retain" !in move)
        assertTrue("@rt_clone" !in move)
        assertTrue("@rt_cow" !in move)
        assertTrue("store %Flat_Point" in move)
        assertEquals("13\n11\n", runProgram(src))
    }

    @Test
    fun flatStructInOrReturn() {
        val src = """
            struct Point { x: i32 y: i32 }
            variant Err { boom }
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("%Flat_Point" in ir)
        assertTrue("%Res_" in ir)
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("%Flat_Inner" !in ir)
        assertTrue("%Flat_Outer" !in ir)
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("%Flat_Point" !in ir)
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("%Flat_Big" !in ir)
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
    fun flatVariantIsInt() {
        val src = """
            variant Op { add, sub }
            variant Err { boom }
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("@fn_apply(i32" in ir)
        assertTrue("@rt_new_record" !in ir.substringAfter("define %Res_0 @fn_apply").substringBefore("\n}"))
        assertEquals("11\n9\n", runProgram(src))
    }

    @Test
    fun payloadVariantStaysBoxed() {
        val src = """
            variant Val { none, some(i32) }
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
        val ir = Compiler().emitLlvmViaCore(src)
        assertTrue("@rt_new_record" in ir)
        assertEquals("42\n0\n", runProgram(src))
    }

}
