package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * @mem("stack")（L1：纯栈值函数）的契约：
 * - 签名强制 flat（聚合参数拆标量——任意上下文可调，堆实参由调用侧
 *   读字段传值）；flat 是唯一 ABI 形态（无 Obj 版、不作函数值）。
 * - 函数体内零堆访问零分配（继承 L2 验证）——寄存器/栈封闭。
 */
class MemStackTest : LumosTest() {
    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun rejects(src: String, expect: String) {
        val e = kotlin.test.assertFailsWith<CompileError> { ir(src) }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}",
        )
    }

    @Test
    fun stackFunctionFromHeapAndStackCallers() {
        // L1 函数:任意上下文可调——堆实参(读字段传值)与栈化实参(直拆)同通道。
        val ir = ir(
            """
            struct Point { x: i32, y: i32 }
            @mem("stack")
            fun dot(a: Point, b: Point) -> i32 { return a.x * b.x + a.y * b.y }
            act main -> i32 {
                val s = Point#{ x: 1, y: 2 }
                print(dot(s, s))
                print(dot(Point#{ x: 3, y: 4 }, Point#{ x: 5, y: 6 }))
                return 0
            }
            """
        )
        // 唯一产物是 flat 版:签名按字段展开(i32,i32,i32,i32),无 Obj 版。
        assertTrue("\"fn_dot\$flat\"" in ir, "应有 fn_dot\$flat")
        assertTrue("define i32 @\"fn_dot\"(i32" !in ir, "无 Obj 版(fn_dot 只有 flat 形态)")
        // 体内零堆(flat 函数定义到下一个 define 为止)。
        val flatDef = ir.substringAfter("define i32 @\"fn_dot\$flat\"")
        val body = flatDef.substringBefore("\ndefine ")
        assertTrue(
            listOf("rt_new_", "rt_retain", "rt_release", "rt_slot_obj", "rt_cow").none { it in body },
            "dot\$flat 体内不应有堆/引用交互:$body",
        )
    }

    @Test
    fun heapReferenceParamRejected() {
        rejects(
            """
            @mem("stack")
            fun f(s: string) -> i32 { return len(s) }
            act main -> i32 { return 0 }
            """,
            "参数 s 是堆上引用类型",
        )
    }

    @Test
    fun nonScalarReturnRejected() {
        rejects(
            """
            struct Point { x: i32, y: i32 }
            @mem("stack")
            fun mk(x: i32) -> Point { return Point#{ x: x, y: 0 } }
            act main -> i32 { return 0 }
            """,
            "返回类型必须标量",
        )
    }

    @Test
    fun asFunctionValueRejected() {
        rejects(
            """
            struct Point { x: i32, y: i32 }
            @mem("stack")
            fun getx(p: Point) -> i32 { return p.x }
            act main -> i32 {
                val g = getx
                return g(Point#{ x: 1, y: 2 })
            }
            """,
            "不能作为函数值",
        )
    }

    @Test
    fun allocatingBodyRejected() {
        rejects(
            """
            @mem("stack")
            fun f() -> i32 {
                val xs = array(2)
                return xs[0]
            }
            act main -> i32 { return 0 }
            """,
            "内建 array 产生堆分配",
        )
    }

    @Test
    fun objFieldStructParamRejected() {
        // 含对象字段的 struct 参数不可拆——无法按值。
        rejects(
            """
            struct Box { s: string, n: i32 }
            @mem("stack")
            fun f(b: Box) -> i32 { return b.n }
            act main -> i32 { return 0 }
            """,
            "聚合参数 b 无法拆值传递",
        )
    }
}
