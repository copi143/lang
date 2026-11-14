package lumos

import kotlin.test.Test

/** 任意宽度整数(i2..∞):表层不设上限，合法化与打印下沉 LLVM(rt 槽 2 的幂对齐)。 */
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
        // i72:超过 i64 的宽度，打印走按需生成的 __print_bits72。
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
    fun doublingLadderAndWideLiterals() {
        // 梯子自 32 翻倍:超 i63 的无后缀值 → i128;[2^63, 2^64) 的 u 后缀 → u64。
        runs(
            """
            act main -> i32 {
                print(9999999999999999999)
                print(9223372036854775808)
                print(18446744073709551615'u)
                val x: u64 = 9223372036854775808
                print(x)
                return 0
            }
            """.trimIndent(),
            "9999999999999999999\n9223372036854775808\n18446744073709551615\n9223372036854775808\n",
        )
    }

    @Test
    fun wideLiteralWithFiniteSuffixChecked() {
        // [2^63, 2^64) 的值带有限后缀:u64 放得下;i64 点名(位模式不得静默当负数)。
        runs("act main -> i32 { val x = 18446744073709551615'u64 ; print(x) ; return 0 }", "18446744073709551615\n")
        assertDiagnostic(
            "act main -> i32 { val x = 9223372036854775808'i64 ; return 0 }",
            "字面量 9223372036854775808 超出 i64 值域",
        )
        // 契约翻转:1e20 > 2^64-1 现已合法(任意精度解析,梯子落 i128)。
        runs("act main -> i32 { val x = 99999999999999999999 ; print(x) ; return 0 }", "99999999999999999999\n")
    }

    @Test
    fun bigIntegerLiteralsEndToEnd() {
        // 任意精度字面量(L2):>2^64-1 合法;梯子落位;负值/无符/任意宽发射全路径精确。
        runs(
            """
            act main -> i32 {
                print(1267650600228229401496703205376)
                print(2 * 1267650600228229401496703205376)
                val b: i200 = 10000000000000000000000000000000000000000000000000000000000
                print(b)
                val a: i128 = -1267650600228229401496703205376
                print(a)
                val u = 170141183460469231731687303715884105727'u
                print(u)
                val w: u128 = 340282366920938463463374607431768211455
                print(w)
                return 0
            }
            """.trimIndent(),
            "1267650600228229401496703205376\n2535301200456458802993406410752\n" +
                "10000000000000000000000000000000000000000000000000000000000\n" +
                "-1267650600228229401496703205376\n" +
                "170141183460469231731687303715884105727\n" +
                "340282366920938463463374607431768211455\n",
        )
    }

    @Test
    fun boundaries() {
        // i1/u1 拒(bool 域);f31 拒(浮点仍限 32/64);>65536 位拒(位宽域上限)。
        assertDiagnostic("act main -> i32 { val x: i1 = 1 ; return 0 }", "宽度须在")
        assertDiagnostic("act main -> i32 { val x: f31 = 1.0 ; return 0 }", "浮点宽度须在")
        assertDiagnostic(
            "act main -> i32 { val x: i65537 = 1 ; return 0 }",
            "宽度须在",
        )
    }

    @Test
    fun wideArrayElementsBeyond128() {
        // >128 位元素数组与其它宽度平等(i256 → 32 字节槽)。
        runs(
            """
            act main -> i32 {
                val a: [2]i200 = #[1, 2]
                print(a[0] to i32)
                print(a[1] to i32)
                return 0
            }
            """.trimIndent(),
            "1\n2\n",
        )
    }
}
