package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * SemaType.Bits(width, bitwise, shift, arith) 能力集表示下的宽度书写:
 * 整数 {8,16,32,64} 的 i/u 两系与浮点 {32,64} 端到端行为(声明、算术、比较、
 * 提升、数组、print)。f31/i48 等宽度点名拒绝。
 */
class BitsWidthTest : LumosTest() {

    @Test
    fun u16ArithmeticComparisonAndDivision() {
        runs(
            """
            act main -> i32 {
                var u: u16 = 60000_u16
                print(u)
                print(u / 1000_u16)
                print(if u > 50000_u16 { 1 } else { 0 })
                print(if u < 50000_u16 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "60000\n60\n1\n0\n",
        )
    }

    @Test
    fun i16SignedNegativeValues() {
        runs(
            """
            act main -> i32 {
                val i: i16 = -300_i16
                print(i)
                print(-i)
                print(i / 3_i16)
                return 0
            }
            """.trimIndent(),
            "-300\n300\n-100\n",
        )
    }

    @Test
    fun f32ArithmeticIsFloat32() {
        runs(
            """
            act main -> i32 {
                val f: f32 = 2.5_f32
                print(f * 2.0_f32)
                print(0.5_f32 + 0.25_f32)
                print(if 1.5_f32 < 2.5_f32 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "5\n0.75\n1\n",
        )
    }

    @Test
    fun f32ArrayAndWidening() {
        runs(
            """
            act main -> i32 {
                var a: []f32 = array(2)
                a[0] = 1.5_f32
                a[1] = 0.25_f32
                print(a[0] + a[1])
                print((a[0] as f64) + 0.25)
                print(len(a))
                return 0
            }
            """.trimIndent(),
            "1.75\n1.75\n2\n",
        )
    }

    @Test
    fun u32AndU64Widths() {
        runs(
            """
            act main -> i32 {
                val a: u32 = 4000000000_u32
                print(a / 1000000000_u32)
                val b: u64 = 10000000000_u64
                print(b / 1000000000_u64)
                return 0
            }
            """.trimIndent(),
            "4\n10\n",
        )
    }

    @Test
    fun mixedWidthCompareAlignsToWider() {
        runs(
            """
            act main -> i32 {
                val u: u8 = 200_u8
                print(if u < 1000 { 1 } else { 0 })
                val i: i64 = -1_i64
                print(if i < 1_i64 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n1\n",
        )
    }

    @Test
    fun illegalWidthsAreRejectedByName() {
        assertDiagnostic(
            "act main -> i32 { val x: f31 = 1.0_f31 return 0 }",
            "第一版浮点宽度只支持 f32/f64：f31",
        )
        assertDiagnostic(
            "act main -> i32 { val x: i48 = 1 return 0 }",
            "第一版有符号整数宽度只支持",
        )
        assertDiagnostic(
            "act main -> i32 { val x: u256 = 1 return 0 }",
            "第一版无符号整数宽度只支持",
        )
    }

    @Test
    fun negativeOnUnsignedIsRejected() {
        assertDiagnostic(
            "act main -> i32 { val x: u16 = -1_u16 return 0 }",
            "该类型不能取负",
        )
    }

    // ----- i128/u128：>64 位走编译器生成的 __print_bits 系列（递归除 10） -----

    @Test
    fun u128PowersAndPrint() {
        runs(
            """
            act main -> i32 {
                var v: u128 = 1_u128
                var i = 0
                while i < 100 {
                    v = v * 2_u128
                    i = i + 1
                }
                print(v)
                print(v / 4_u128)
                return 0
            }
            """.trimIndent(),
            "1267650600228229401496703205376\n316912650057057350374175801344\n",
        )
    }

    @Test
    fun i128NegativeArithmeticAndPrint() {
        runs(
            """
            act main -> i32 {
                var w: i128 = 1_i128
                var i = 0
                while i < 40 {
                    w = w * 2_i128
                    i = i + 1
                }
                print(-w)
                print(w / 1000000000000_i128)
                print(if w > 1000000000000_i128 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "-1099511627776\n1\n1\n",
        )
    }

    @Test
    fun i128ArrayElements() {
        runs(
            """
            act main -> i32 {
                var a: []i128 = array(2)
                a[0] = 1_i128
                var i = 0
                while i < 80 {
                    a[0] = a[0] * 2_i128
                    i = i + 1
                }
                a[1] = a[0] + 1_i128
                print(a[1])
                print(len(a))
                return 0
            }
            """.trimIndent(),
            "1208925819614629174706177\n2\n",
        )
    }
}
