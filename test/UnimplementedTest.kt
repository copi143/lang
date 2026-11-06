package lumos

import kotlin.test.Test

/** 未实现：核心子集的能力限制类报错（def 函数、变体载荷、Result 字段布局等）。 */
class UnimplementedTest : LumosTest() {
    @Test
    fun variantPayloadRejectsWideBits() {
        // >64 位宽度仍拒;f64/string 等载荷已支持(见 VariantPayloadTest)。
        assertDiagnostic(
            "variant V { huge(i128) }\nact main -> i32 { return 0 }",
            "变体载荷第一版不支持超过 64 位的宽度",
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
