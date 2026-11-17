package lumos

import lumos.entry.Compiler
import kotlin.test.Test

/** 未实现：核心子集的能力限制类报错（def 函数、变体载荷、Result 字段布局等）。 */
class UnimplementedTest : LumosTest() {
    @Test
    fun variantPayloadAcceptsWideBits() {
        // >64 位载荷与其它数值宽度平等(MIXED 多单元槽)。
        Compiler().emitLlvm(
            "variant V { huge(i128) tiny(i72) }\nact main -> i32 { val a = huge(5) ; val b = tiny(6) ; return 0 }",
        )
    }

    @Test
    fun resultFieldLayoutIsRejected() {
        // 带附带的类型错误也会一起报告；这里只关心布局限制这条
        assertDiagnostic(
            "variant Err { boom }\nstruct Box { r: i32 or Err }\nact main -> i32 { return 0 }",
            "Result 字段布局尚未实现",
        )
    }
}
