package lumos

import kotlin.test.Test

/**
 * 变体载荷扩展:MIXED 形态(类型级，载荷含非 i32/bool 时)——槽 0 tag,
 * 槽 1 载荷 8 字节(窄标量低 4 位、宽标量全 8、对象为 Obj*)。
 * 释放/克隆/COW 走 MIXED 机制,== 走 rt_deep_eq(string 载荷逐字比较)。
 */
class VariantPayloadTest : LumosTest() {

    @Test
    fun f32PayloadRoundTripsThroughBitPattern() {
        runs(
            """
            variant V {
                f(f32),
            }
            act main -> i32 {
                val x = match f(1.5'f32) {
                    f(v) => v
                }
                print(if x == 1.5'f32 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n",
        )
    }

    @Test
    fun widePayloadHighBitsParticipateInEquality() {
        runs(
            """
            variant W {
                w(i64),
            }
            act main -> i32 {
                print(if w(4294967296'i64) == w(8589934592'i64) { 1 } else { 0 })
                print(if w(7'i64) == w(7'i64) { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "0\n1\n",
        )
    }

    @Test
    fun mixedVariantAtCollidingTypeIdStaysConsistent() {
        // 回归:struct/variant 与内建形态共享 type_id 数字空间，用户第 4 个
        // 声明(含注入的 CastErr/ParseErr)恰为 5;按 type_id 判定槽基址会
        // 把掩码当槽位写掉(泄漏/克隆漏 retain/深比较错)。
        runs(
            """
            variant A { a }
            struct B2 { x: i32 }
            variant C { c(i32) }
            variant D { d(string) }
            act main -> i32 {
                print(match d("hi") { d(s) => s })
                print(if d("hi") == d("hi") { 1 } else { 0 })
                print(if d("a") == d("b") { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "hi\n1\n0\n",
        )
    }

    @Test
    fun mixedPayloadKindsConstructAndDestructure() {
        runs(
            """
            variant Msg {
                text(string),
                count(i64),
                flag(bool),
                ratio(f64),
            }
            act show(m: Msg) -> i32 {
                return match m {
                    text(s) => len(s)
                    count(c) => (c to i32)
                    flag(b) => if b { 1 } else { 0 }
                    ratio(r) => if r == 1.5 { 2 } else { 3 }
                }
            }
            act main -> i32 {
                print(show(text("hello")))
                print(show(count(10000000000)))
                print(show(flag(true)))
                print(show(flag(false)))
                print(show(ratio(1.5)))
                return 0
            }
            """.trimIndent(),
            "5\n1410065408\n1\n0\n2\n",
        )
    }

    @Test
    fun deepEqualityComparesPayloads() {
        runs(
            """
            variant Msg {
                text(string),
                count(i64),
            }
            act main -> i32 {
                val a = text("abc")
                val b = text("abc")
                val c = text("abd")
                print(if a == b { 1 } else { 0 })
                print(if a == c { 1 } else { 0 })
                print(if a == count(1) { 1 } else { 0 })
                print(if count(7) == count(7) { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n0\n0\n1\n",
        )
    }

    @Test
    fun nestedVariantPayload() {
        runs(
            """
            variant Msg {
                text(string),
            }
            variant Nest {
                inner(Msg),
                leaf(i32),
            }
            act main -> i32 {
                print(match inner(text("nested")) {
                    inner(m) => match m {
                        text(s) => len(s)
                        _ => 0
                    }
                    leaf(n) => n
                })
                return 0
            }
            """.trimIndent(),
            "6\n",
        )
    }

    @Test
    fun wideBitsPayloadRoundTrips() {
        // >64 位载荷与其它数值宽度平等(MIXED 多单元槽):构造后 match 取回真值。
        runs(
            """
            variant V {
                huge(i128),
                tiny(i72),
            }
            act main -> i32 {
                val a = huge(5)
                val b = tiny(6)
                print(match a {
                    huge(v) => v to i32
                    tiny(v) => 0
                })
                print(match b {
                    huge(v) => 0
                    tiny(v) => v to i32
                })
                return 0
            }
            """.trimIndent(),
            "5\n6\n",
        )
    }
}
