package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * FieldWriteFusion 字段写融合的验证:box[].x = e 三语句下降融合为单字段写,
 * 行为与整槽替换同构(输出一致)。COW 按字段语义保留(identity 直取槽,
 * 值对象槽 rt_cow_slot 保留旧值供代际句柄)。
 */
class FieldWriteFusionTest : LumosTest() {
    private fun countInMain(ir: String, pattern: String): Int {
        val idx = ir.indexOf("define i32 @fn_main")
        if (idx < 0) return 0
        val mainIr = ir.substring(idx, ir.indexOf("\n\ndefine ", idx).let { if (it < 0) ir.length else it })
        return Regex(pattern).findAll(mainIr).count()
    }

    @Test
    fun scalarFieldWritePreservesBehavior() {
        // 标量字段写:融合为单字段写,行为与三语句等价。
        val src = "struct P { x: i32, y: i32 }\nact main -> i32 {\n    val box = mut(P#{ x: 1, y: 2 })\n    box[].x = 99\n    print(box[].x)\n    print(box[].y)\n    return 0\n}\n"
        assertEquals("99\n2\n", runProgram(src))
    }

    @Test
    fun handleKeepsOldGeneration() {
        // 句柄读取:旧句柄见旧代际(COW 保留值语义)。
        val src = "struct P { x: i32, y: i32 }\nact main -> i32 {\n    val box = mut(P#{ x: 1, y: 2 })\n    val h = box[].x\n    box[].x = 99\n    print(h)\n    print(box[].x)\n    return 0\n}\n"
        assertEquals("1\n99\n", runProgram(src))
    }

    @Test
    fun userHandwrittenThreeStatementsNotFused() {
        // 用户手写的同形三语句不能融合：融合会删掉 t 绑定，使后续 t.v 悬空。
        // 仅 Desugar 生成的 `<rw@...>` 临时绑定允许融合。
        val src = "identity struct Q { v: i32 }\nact main -> i32 {\n    val box = mut(Q#{ v: 1 })\n    val t = box[]\n    t.v = 2\n    box[] = t\n    print(t.v)\n    return 0\n}\n"
        assertEquals("2\n", runProgram(src))
    }

    @Test
    fun objectFieldWritePreservesBehavior() {
        // 对象字段写:identity 字段直取槽对象,行为与整槽替换同构。
        val src = "identity struct Tag { v: i32 }\nstruct P { x: Tag, y: i32 }\nact main -> i32 {\n    val box = mut(P#{ x: Tag#{ v: 1 }, y: 2 })\n    box[].x = Tag#{ v: 99 }\n    print(box[].x.v)\n    print(box[].y)\n    return 0\n}\n"
        assertEquals("99\n2\n", runProgram(src))
        val ir = Compiler().emitLlvm(src, "test.lm")
        assertEquals(0, countInMain(ir, "rt_cow_slot"), "identity 字段写应直取槽对象无 COW")
    }
}
