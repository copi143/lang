package lumos

import kotlin.test.Test

/** 任意宽度整数(i2..∞):表层不设上限，合法化与打印下沉 LLVM(rt 槽 2 的幂对齐)。 */
class ArbitraryWidthTest : LumosTest() {
    @Test
    fun subByteAndOddWidthArithmetic() = this run """
    act main -> i32 {
        val a: i24 = 100000
        val b: i24 = 7
        print(a + b)
        print(a * 2'i24)
        val flags: u2 = 3'u2
        print(flags)
        return 0
    }
    """ expect "100007\n200000\n3\n"

    // i72:超过 i64 的宽度，打印走按需生成的 __print_bits72。
    @Test
    fun wideBeyondI64() = this run "act main -> i32 { val wide: i72 = 5'i72 ; print(wide + 1'i72) ; return 0 }" expect "6\n"

    // i12 → 2 字节槽、i24 → 4 字节槽(2 的幂对齐);len/索引照常。
    @Test
    fun oddWidthArraysRoundSlotsUp() = this run """
    act main -> i32 {
        val a: [i12, 3] = #[1, 2, 3]
        print(a[0] as i32)
        print(a[2] as i32)
        print(len(a))
        val b: [i24, 3] = #[10, 20, 30]
        print(b[1] as i32)
        return 0
    }
    """ expect "1\n3\n3\n20\n"

    @Test
    fun literalSuffixAdaptsToAnyWidth() = this run """
    act main -> i32 {
        val x: u3 = 5
        print(x)
        val y: i40 = 1000000000
        print(y + y)
        return 0
    }
    """ expect "5\n2000000000\n"

    // 梯子自 32 翻倍:超 i63 的无后缀值 → i128;[2^63, 2^64) 的 u 后缀 → u64。
    @Test
    fun doublingLadderAndWideLiterals() = this run """
    act main -> i32 {
        print(9999999999999999999)
        print(9223372036854775808)
        print(18446744073709551615'u)
        val x: u64 = 9223372036854775808
        print(x)
        return 0
    }
    """ expect "9999999999999999999\n9223372036854775808\n18446744073709551615\n9223372036854775808\n"

    // print 的通道路由:目标函数的参数宽度必须与实参侧扩展后的宽度一致。此前 u32 落进 i32 通道
    // (4294967295 打印成 -1),33..63 位的无符号被选到期望原宽的 __print_bits{N}_u 而实参已扩展到
    // i64——调用处 LowCheck 内部错误(期望 Int(48),实际 Int(64))。
    @Test
    fun unsignedPrintChannels() {
        this run """
        act main -> i32 {
            val a = 4294967295'u32
            val b = 2147483648'u32
            val c = 2147483647'u32
            val d = 65535'u16
            val e = 255'u8
            print(a)
            print(b)
            print(c)
            print(d)
            print(e)
            print(8589934591'u33)
            print(16777215'u40)
            print(4294967295'u48)
            print(9223372036854775807'u63)
            print(140737488355327'i48)
            print(-140737488355327'i48)
            return 0
        }
        """ expect "4294967295\n2147483648\n2147483647\n65535\n255\n8589934591\n16777215\n4294967295\n9223372036854775807\n140737488355327\n-140737488355327\n"
    }

    @Test
    fun wideLiteralWithFiniteSuffixChecked() {
        // [2^63, 2^64) 的值带有限后缀:u64 放得下;i64 点名(位模式不得静默当负数)。
        this run "act main -> i32 { val x = 18446744073709551615'u64 ; print(x) ; return 0 }" expect "18446744073709551615\n"
        this run "act main -> i32 { val x = 9223372036854775808'i64 ; return 0 }" compile "字面量 9223372036854775808 超出 i64 值域"
        // 契约翻转:1e20 > 2^64-1 现已合法(任意精度解析,梯子落 i128)。
        this run "act main -> i32 { val x = 99999999999999999999 ; print(x) ; return 0 }" expect "99999999999999999999\n"
    }

    // 任意精度字面量(L2):>2^64-1 合法;梯子落位;负值/无符/任意宽发射全路径精确。
    @Test
    fun bigIntegerLiteralsEndToEnd() = this run """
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
    """ expect """
        1267650600228229401496703205376
        2535301200456458802993406410752
        10000000000000000000000000000000000000000000000000000000000
        -1267650600228229401496703205376
        170141183460469231731687303715884105727
        340282366920938463463374607431768211455
    """.trimIndent() + "\n"

    @Test
    fun boundaries() {
        this run "act main -> i32 { val x: i1 = 1 ; return 0 }" compile "有符号整数 宽度须在"
        this run "act main -> i32 { val x: f31 = 1.0 ; return 0 }" compile "浮点 宽度须在"
        this run "act main -> i32 { val x: i65537 = 1 ; return 0 }" compile "有符号整数 宽度须在"
    }

    // >128 位元素数组与其它宽度平等(i256 → 32 字节槽)。
    @Test
    fun wideArrayElementsBeyond128() = this run """
    act main -> i32 {
        val a: [i200, 2] = #[1, 2]
        print(a[0] to i32)
        print(a[1] to i32)
        return 0
    }
    """ expect "1\n2\n"
}
