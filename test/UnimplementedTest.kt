package lumos

import kotlin.test.Test

/** 未实现：核心子集的能力限制类报错（Result 字段布局等）。 */
class UnimplementedTest : LumosTest() {
    @Test
    fun resultFieldLayoutIsRejected() {
        // 带附带的类型错误也会一起报告；这里只关心布局限制这条
        assertDiagnostic(
            "variant Err { boom }\nstruct Box { r: i32 or Err }\nact main -> i32 { return 0 }",
            "Result 字段布局尚未实现",
        )
    }
}
