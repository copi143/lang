package lumos

import lumos.builtin.BuiltinTypes
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 浮点梯(f 梯):LLVM 原生浮点集 {16,32,64,128} 全梯平等——类型解析、后缀、
 * 算术、打印(f64 精度通道)全链;任意宽度浮点不可行(LLVM 浮点集封闭),
 * 梯外宽度点名拒绝。同时锁 名录生成化 的派生一致性(布局白名单逐一对应)。
 */
class FloatLadderTest : LumosTest() {
    @Test
    // f16/f128 全链:类型解析、后缀、算术、打印(经 f64 通道,%g 形态)。
    fun floatLadderWorksEndToEnd() = this run """
    act main() -> i32 {
        val a: f16 = 1.5'f16
        val b: f128 = 2.25'f128
        print(a)
        print(b)
        print(a + a)
        print(b * b)
        return 0
    }
    """ expect "1.5\n2.25\n3\n5.0625\n"

    @Test
    // %%types.num.f16 / %%types.num.f128 路径可达(树从名录生成)。
    fun floatLadderPathsResolve() = this run """
    act main() -> i32 {
        val a: %%types.num.f16 = 1.5
        val b: %%types.num.f128 = 2.5
        print(a + a)
        print(b)
        return 0
    }
    """ expect "3\n2.5\n"

    @Test
    // 梯内浮点互转:扩展(值保持)用 as,收缩(规范化)用 to——转换体系纪律。
    fun floatConversionsAcrossLadder() = this run """
    act main() -> i32 {
        val a = 1.5'f32 to f16
        val b = 2.5'f16 as f128
        val c = 3.5'f128 to f64
        print(a)
        print(b)
        print(c)
        return 0
    }
    """ expect "1.5\n2.5\n3.5\n"

    @Test
    fun widthsOutsideLadderAreRejected() {
        this run "act main -> i32 { val x: f31 = 1.0'f31 ; return 0 }" compile "浮点宽度须在 f16/f32/f64/f128 内：f31"
        this run "act main -> i32 { val x: f8 = 1.0'f8 ; return 0 }" compile "浮点宽度须在 f16/f32/f64/f128 内：f8"
    }

    @Test
    // 整数后缀本就走 byName 全梯:'i72 合法(与类型名 i72 同源)。
    fun arbitraryWidthIntSuffix() = this run """
    act main() -> i32 {
        val a: i72 = 1'i72
        print(a)
        return 0
    }
    """ expect "1\n"

    @Test
    // 生成化回归:布局白名单与生成前名单逐一对应(i128/u128/f16/f32 不开)。
    fun layoutScalarsSurviveGeneration() {
        assertEquals(
            setOf("i8", "i16", "i32", "i64", "u8", "u16", "u32", "u64", "f64", "bool", "char", "usize", "isize"),
            BuiltinTypes.layoutScalars,
        )
    }
}
