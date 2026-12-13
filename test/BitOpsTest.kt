package lumos

import kotlin.test.Test

/**
 * 按位/移位运算(全符号形式:& | ^ ! << >>):
 * 能力位检查(浮点 bitwise/shift 关闭)、同型要求、移位量恒 i32、
 * 符号性移位(有符号 AShr/无符号 LShr)、C 式优先级(移位低于加减高于比较,& > ^ > |)。
 */
class BitOpsTest : LumosTest() {

    @Test
    fun bitwiseTruthTableOnI32() = this run """
    act main -> i32 {
        print(12 & 10)
        print(12 | 10)
        print(12 ^ 10)
        print(!5)
        print(!0)
        return 0
    }
    """ expect "8\n14\n6\n-6\n-1\n"

    @Test
    fun shiftsFollowSignOfOperand() = this run """
    act main -> i32 {
        print(1 << 4)
        print(-16 >> 2)
        print(240'u8 >> 2)
        print((!240'u8 as i32) & 255)
        return 0
    }
    """ expect "16\n-4\n60\n15\n"

    @Test
    // 移位量恒 i32,按左操作数宽度截断/扩展;i64 << 40 不丢高位。
    fun wideShiftsTruncateOrExtendAmount() = this run """
    act main -> i32 {
        val big = 1'i64 << 40
        print((big >> 40) to i32)
        print(((1'i64 << 34) >> 33) to i32)
        val b = 64'u8 << 1
        print(b as i32)
        print((128'u8 << 1) as i32)
        return 0
    }
    """ expect "1\n2\n128\n0\n"

    @Test
    fun precedenceMatchesC() = this run // 移位低于加减;& > ^ > |;按位层在 == 与 && 之间。
            """
            act main -> i32 {
                print(1 << 2 + 3)
                print(7 & 3 | 8 ^ 2)
                print(if (4 & 2) == 0 { 1 } else { 0 })
                print(if (1 | 0) == 1 && (false == false) { 1 } else { 0 })
                return 0
            }
            """ expect "32\n11\n1\n1\n"

    @Test
    fun shiftsInsideSubscriptsAndGenericsUnharmed() = this run """
    variant E {bad}
    fun inner() -> Result[i32, E] { return Result.ok(3) }
    fun outer() -> Result[Result[i32, E], E] { return Result.ok(inner()) }
    fun show(r: Result[Result[i32, E], E]) -> i32 or E {
        return (r or fail) or -1
    }
    act main -> i32 {
        var xs = array(3)
        xs[1 << 1] = 5
        print(xs[2])
        print(show(outer()) or -1)
        return 0
    }
    """ expect "5\n3\n"

    @Test
    fun floatOperandsAreRejected() {
        this run "act main -> i32 { val x = 1.5 & 1.0 ; return 0 }" compile "按位运算两边必须是同一支持按位的整数类型"
        this run "act main -> i32 { val x = 1.0 << 1 ; return 0 }" compile "该类型不支持移位"
        this run "act main -> i32 { val x = !1.5 ; return 0 }" compile "一元 ! 只支持 bool（逻辑非）或支持按位的整数（按位非）"
        // 一元 `~` 已释放，不再是按位非运算符。
        this run "act main -> i32 { val x = ~1 ; return 0 }" compile "extraneous input '~'"
    }

    @Test
    fun rotateSemanticsAndBounds() = this run """
    act main -> i32 {
        print(h'DEADBEEF'u64 <<~ 8)
        print(h'8000000000000000'u64 ~>> 1)
        print((h'DEADBEEF'u64 <<~ 56) & 255)
        print((h'DEADBEEF'u64 <<~ 0) == h'DEADBEEF'u64)
        print((h'80000001'u32 ~>> 1) == h'C0000000'u32)
        return 0
    }
    """ expect "956397711104\n4611686018427387904\n190\n1\n1\n"

    @Test
    fun mixedWidthsAreRejected() {
        // 无后缀字面量按对侧适配(1 成为 i64);变量侧不参与协同,仍拒绝。
        this run "act main -> i32 { val x = 1 & 2'i64 ; print(x to i32) ; return 0 }" expect "0\n"
        // 待物化伪值现在参与物化(val a = 1 的 a 凝固为 i64);契约:
        // 具体类型的变量侧仍不提升。
        this run "act main -> i32 { val a = 1 ; val x = a & 2'i64 ; print(x) ; return 0 }" expect "0\n"
        this run "act main -> i32 { val a: i32 = 1 ; val x = a & 2'i64 ; return 0 }" compile "按位运算混合宽度"
        this run "act main -> i32 { val x = 1 << 2'i64 ; return 0 }" compile "类型不匹配"
    }

    @Test
    // 按位非(!x)在无符号类型上:去糖是 `x ^ 全 1`（2^w-1），同时支持期望类型向下传递（val z: u8 = !0）。
    fun bitwiseNotOnUnsignedTypes() = this run """
        fun inv(x: u8) -> u8 { return !x }
        act main -> i32 {
            val x: u8 = 3'u8
            val z: u8 = !0
            print((!0'u8) as i32)
            print((!x) as i32)
            print((!240'u8) as i32)
            print(inv(5'u8) as i32)
            print((!0'u32) as i64)
            print((!1'u16) as i32)
            print(z as i32)
            return 0
        }
    """ expect "255\n252\n15\n250\n4294967295\n65534\n255\n"
}
