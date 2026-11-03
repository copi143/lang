package lumos

import kotlin.test.Test

/** 未实现：核心子集的能力限制类报错（def 函数、变体载荷、Result 字段布局等）。 */
class UnimplementedTest : LumosTest() {
    @Test
    fun defFunctionIsRejected() {
        assertDiagnostic(
            "def f(n: i32) -> i32 { return n }\nact main -> i32 { print(f(1)) }",
            "def 函数第一版未实现",
        )
    }

    @Test
    fun variantPayloadLimitedToI32AndBool() {
        assertDiagnostic(
            "variant V { half(f64) }\nact main -> i32 { return 0 }",
            "变体载荷第一版只支持 i32/bool",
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
