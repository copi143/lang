package lumos

import kotlin.test.Test

/**
 * 语法扩充批次一:% 取模、! 逻辑非、科学计数法字面量,
 * match 模式扩充(bool/char 字面量、范围、or)。
 */
class SyntaxExtTest : LumosTest() {
    // ----- % 取模 -----

    // 余数符号性跟随除法:无符号走 URem,有符号走 SRem。
    @Test
    fun moduloSignedAndUnsigned() = this run """
    act main -> i32 {
        print(7 % 3); print(-7 % 3); print(7'u8 % 3'u8)
        val a: i64 = 100
        print(a % 7)
        return 0
    }
    """ expect "1\n-1\n1\n2\n"

    @Test
    fun moduloRejectsFloat() = this run "act main -> i32 { val x = 1.5 % 0.5 ; return 0 }" compile "取模(%)仅支持整数"

    // 无后缀字面量按对侧类型协同:a_i64 % 2 的 2 是 i64。
    @Test
    fun moduloJoinsLiteralCooperation() = this run "fun f(a: i64) -> i64 { return a % 2 } act main -> i32 { print(f(9)); return 0 }" expect "1\n"

    // ----- ! 逻辑非 -----

    @Test
    fun logicalNotOnBool() = this run """
    act main -> i32 {
        val b = 1 == 2
        print(if !b { 1 } else { 0 })
        print(if !(1 == 1) && !false { 1 } else { 2 })
        print(if !!true { 3 } else { 4 })
        return 0
    }
    """ expect "1\n2\n3\n"

    // 一元 ! 只接受 bool 与整数；字符串 / 浮点拒绝，且条件位写 !1 仍被 bool 期望拦截。
    @Test
    fun unaryNotRejectsNonBoolNonInt() {
        this run "act main -> i32 { val x = !\"a\" ; return 0 }" compile "一元 ! 只支持 bool（逻辑非）或支持按位的整数（按位非）"
        this run "act main -> i32 { if !1 { print(1) } ; return 0 }" compile "类型不匹配"
    }

    // ----- bool 是命题类型(防混淆) -----

    // bool 位于数值域之外:C/Java 里 bool 可参与按位/算术,这里必须拒绝——
    // 防止其它语言背景的程序员把 true/false 当 1/0 直接参与数值运算。
    @Test
    fun boolPropositionRejectsBitwiseAndArithmetic() {
        this run "act main -> i32 { val b = true & false ; return 0 }" compile "按位运算两边必须是同一支持按位的整数类型"
        this run "act main -> i32 { val b = true + 1 ; return 0 }" compile "运算两边必须是同一数值类型"
        this run "act main -> i32 { val b = false as i32 ; return 0 }" compile "只能在数值类型之间转换"
    }

    // ----- 科学计数法 -----

    // p/n 即指数标记(正/负),+/- 在字面量内无特判恒为运算符。
    @Test
    fun scientificNotationLiterals() = this run """
    act main -> i32 {
        print(1.5p3); print(1.5n3); print(1p5); print(2.5p3'f32); print(2p0)
        print(1 - 3)
        return 0
    }
    """ expect "1500\n0.0015\n100000\n2500\n2\n-2\n"

    @Test
    fun scientificNotationShapesAreNamed() {
        // e 形态点名给迁移提示;大写整词识别后点名;指数缺数字点名。
        this run "act main -> i32 { val x = 1e5 ; return 0 }" compile "指数请用 p/n 形态"
        this run "act main -> i32 { val x = 1.5P3 ; return 0 }" compile "指数请用小写 p(已识别为 1500.0)"
        this run "act main -> i32 { val x = 1.5p ; return 0 }" compile "指数 p 之后必须是数字"
    }

    // ----- 构造标记不可拆 -----

    @Test
    fun sharpConstructorsAreSingleTokens() {
        // #[ 与 #{ 是单记号(与 :: => 一致),内部空格按游离 '#' 点名。
        this run "act main -> i32 { val a = # [1, 2] ; return 0 }" compile "构造标记 #[ (数组)与 #{ (struct)中间不能有空格"
        this run "act main -> i32 { val p = P # { x: 1 } ; return 0 }" compile "中间不能有空格"
    }

    // ----- f' 位形态浮点 -----

    // 位模式直译(与值语义的 456'f32 / h'def'f32 互补);宽度由位数决定。
    @Test
    fun floatByBitPattern() = this run """
    act main -> i32 {
        print(f'3F800000)
        print(f'BFC00000)
        print(f'3F80_0000)
        print(f'4000000000000000)
        val x: f64 = f'C000000000000000
        print(x)
        return 0
    }
    """ expect "1\n-1.5\n1\n2\n-2\n"

    @Test
    fun floatBitPatternShapesAreNamed() {
        this run "act main -> i32 { val x = f'3F80 ; return 0 }" compile "f' 形态要求 8 位(f32)或 16 位(f64)"
        this run "act main -> i32 { val x = f'3F800000'f32 ; return 0 }" compile "f' 形态不接受类型后缀"
        this run "act main -> i32 { val x = F'3F800000 ; return 0 }" compile "前缀请用小写 f'(已识别为位模式 0x3f800000)"
    }

    @Test
    fun floatBitPatternInDefEval() = this run """
    def one() -> f32 { return f'3F800000 }
    act main -> i32 { print(one()); return 0 }
    """ expect "1\n"

    // def 域编译期求值同样支持指数。
    @Test
    fun scientificNotationInDefEval() = this run """
    def half() -> f64 { return 5n1 }
    act main -> i32 { print(half()); return 0 }
    """ expect "0.5\n"

    // ----- match 模式扩充 -----

    @Test
    fun boolAndCharLiteralPatterns() = this run """
    act main -> i32 {
        val b = 1 == 2
        val r = match b { true => 10 false => 20 }
        val c = match 'A { 'A => 1 'B => 2 _ => 3 }
        val k = match \'42 { \'42 => 7 _ => 8 }
        print(r); print(c); print(k)
        return 0
    }
    """ expect "20\n1\n7\n"

    @Test
    fun boolMatchMustCoverBothArms() = this run "fun f(b: bool) -> i32 { return match b { true => 1 } }\nact main -> i32 { print(f(true)); return 0 }" compile "bool match 必须覆盖 true 和 false"

    // 上界开区间,与 for 的 start..end 一致:1..5 命中 1..4。
    @Test
    fun rangePatternIsHalfOpen() = this run """
    act main -> i32 {
        val a = match 4 { 1..5 => 100 _ => 200 }
        val b = match 5 { 1..5 => 100 _ => 200 }
        print(a); print(b)
        return 0
    }
    """ expect "100\n200\n"

    @Test
    fun rangePatternRejectsInvertedBounds() = this run "act main -> i32 { val x = match 3 { 5..1 => 1 _ => 0 } ; return 0 }" compile "范围模式上界必须大于下界"

    @Test
    fun orPatternCoversAlternatives() = this run """
    variant Shape {circle(i32), none, square(i32)}
    act main -> i32 {
        val h = match 7 { 1..5 | 7 => 300 _ => 400 }
        val v = match square(3) { circle(_) | square(_) => 9 none => 0 }
        print(h); print(v)
        return 0
    }
    """ expect "300\n9\n"

    @Test
    fun orPatternRejectsPayloadBinding() = this run "variant Opt {some(i32), none} act main -> i32 { val x = match some(1) { some(n) | none => n _ => 0 } ; return 0 }" compile "or 模式分支不能绑定载荷"

    // 绑定的存在性无法在各分支间对齐,or 分支只允许条件形态。
    @Test
    fun orPatternRejectsCapturingAlternative() = this run "act main -> i32 { val x = match 3 { 1 | n => n _ => 0 } ; return 0 }" compile "or 模式分支不能绑定变量"
}
