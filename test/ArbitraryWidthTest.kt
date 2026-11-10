package lumos

import kotlin.test.Test

/** 任意宽度整数(i2..∞):表层不设上限,合法化与打印下沉 LLVM(rt 槽 2 的幂对齐)。 */
class ArbitraryWidthTest : LumosTest() {
    @Test
    fun subByteAndOddWidthArithmetic() {
        runs(
            """
            act main -> i32 {
                val a: i24 = 100000
                val b: i24 = 7
                print(a + b)
                print(a * 2'i24)
                val flags: u2 = 3'u2
                print(flags)
                return 0
            }
            """.trimIndent(),
            "100007\n200000\n3\n",
        )
    }

    @Test
    fun wideBeyondI64() {
        // i72:超过 i64 的宽度,打印走按需生成的 __print_bits72。
        runs(
            "act main -> i32 { val wide: i72 = 5'i72 ; print(wide + 1'i72) ; return 0 }",
            "6\n",
        )
    }

    @Test
    fun oddWidthArraysRoundSlotsUp() {
        // i12 → 2 字节槽、i24 → 4 字节槽(2 的幂对齐);len/索引照常。
        runs(
            """
            act main -> i32 {
                val a: [3]i12 = #[1, 2, 3]
                print(a[0] as i32)
                print(a[2] as i32)
                print(len(a))
                val b: [3]i24 = #[10, 20, 30]
                print(b[1] as i32)
                return 0
            }
            """.trimIndent(),
            "1\n3\n3\n20\n",
        )
    }

    @Test
    fun literalSuffixAdaptsToAnyWidth() {
        runs(
            """
            act main -> i32 {
                val x: u3 = 5
                print(x)
                val y: i40 = 1000000000
                print(y + y)
                return 0
            }
            """.trimIndent(),
            "5\n2000000000\n",
        )
    }

    @Test
    fun boundaries() {
        // i1/u1 拒(bool 域);f31 拒(浮点仍限 32/64);数组元素 >128 位拒(rt 槽上限)。
        assertDiagnostic("act main -> i32 { val x: i1 = 1 ; return 0 }", "宽度只支持")
        assertDiagnostic("act main -> i32 { val x: f31 = 1.0 ; return 0 }", "第一版浮点宽度只支持 f32/f64")
        assertDiagnostic("act main -> i32 { val a: [2]i200 = #[1, 2] ; return 0 }", "超过 rt 槽上限")
    }
}
