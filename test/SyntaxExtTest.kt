package lumos

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 语法扩充批次一:% 取模、! 逻辑非、科学计数法字面量,
 * match 模式扩充(bool/char 字面量、范围、or)。
 */
class SyntaxExtTest : LumosTest() {
    // ----- % 取模 -----

    @Test
    fun moduloSignedAndUnsigned() {
        // 余数符号性跟随除法:无符号走 URem,有符号走 SRem。
        runs(
            """
            act main -> i32 {
                print(7 % 3); print(-7 % 3); print(7'u8 % 3'u8)
                val a: i64 = 100
                print(a % 7)
                return 0
            }
            """.trimIndent(),
            "1\n-1\n1\n2\n",
        )
    }

    @Test
    fun moduloRejectsFloat() {
        assertDiagnostic("act main -> i32 { val x = 1.5 % 0.5 ; return 0 }", "取模(%)仅支持整数")
    }

    @Test
    fun moduloJoinsLiteralCooperation() {
        // 无后缀字面量按对侧类型协同:a_i64 % 2 的 2 是 i64。
        runs(
            "fun f(a: i64) -> i64 { return a % 2 } act main -> i32 { print(f(9)); return 0 }",
            "1\n",
        )
    }

    // ----- ! 逻辑非 -----

    @Test
    fun logicalNotOnBool() {
        runs(
            """
            act main -> i32 {
                val b = 1 == 2
                print(if !b { 1 } else { 0 })
                print(if !(1 == 1) && !false { 1 } else { 2 })
                print(if !!true { 3 } else { 4 })
                return 0
            }
            """.trimIndent(),
            "1\n2\n3\n",
        )
    }

    @Test
    fun logicalNotRejectsNonBool() {
        assertDiagnostic("act main -> i32 { val x = !1 ; return 0 }", "逻辑非(!)只能作用于 bool")
    }

    // ----- 科学计数法 -----

    @Test
    fun scientificNotationLiterals() {
        // p/n 即指数标记(正/负),+/- 在字面量内无特判恒为运算符。
        runs(
            """
            act main -> i32 {
                print(1.5p3); print(1.5n3); print(1p5); print(2.5p3'f32); print(2p0)
                print(1 - 3)
                return 0
            }
            """.trimIndent(),
            "1500\n0.0015\n100000\n2500\n2\n-2\n",
        )
    }

    @Test
    fun scientificNotationShapesAreNamed() {
        // e 形态点名给迁移提示;大写整词识别后点名;指数缺数字点名。
        assertDiagnostic("act main -> i32 { val x = 1e5 ; return 0 }", "指数请用 p/n 形态")
        assertDiagnostic("act main -> i32 { val x = 1.5P3 ; return 0 }", "指数请用小写 p(已识别为 1500.0)")
        assertDiagnostic("act main -> i32 { val x = 1.5p ; return 0 }", "指数 p 之后必须是数字")
    }

    // ----- 构造标记不可拆 -----

    @Test
    fun sharpConstructorsAreSingleTokens() {
        // #[ 与 #{ 是单记号(与 :: => 一致),内部空格按游离 '#' 点名。
        assertDiagnostic("act main -> i32 { val a = # [1, 2] ; return 0 }", "构造标记 #[ (数组)与 #{ (struct)中间不能有空格")
        assertDiagnostic("act main -> i32 { val p = P # { x: 1 } ; return 0 }", "中间不能有空格")
    }

    // ----- f' 位形态浮点 -----

    @Test
    fun floatByBitPattern() {
        // 位模式直译(与值语义的 456'f32 / h'def'f32 互补);宽度由位数决定。
        runs(
            """
            act main -> i32 {
                print(f'3F800000)
                print(f'BFC00000)
                print(f'3F80_0000)
                print(f'4000000000000000)
                val x: f64 = f'C000000000000000
                print(x)
                return 0
            }
            """.trimIndent(),
            "1\n-1.5\n1\n2\n-2\n",
        )
    }

    @Test
    fun floatBitPatternShapesAreNamed() {
        assertDiagnostic("act main -> i32 { val x = f'3F80 ; return 0 }", "f' 形态要求 8 位(f32)或 16 位(f64)")
        assertDiagnostic("act main -> i32 { val x = f'3F800000'f32 ; return 0 }", "f' 形态不接受类型后缀")
        assertDiagnostic("act main -> i32 { val x = F'3F800000 ; return 0 }", "前缀请用小写 f'(已识别为 1.0)")
    }

    @Test
    fun floatBitPatternInDefEval() {
        runs(
            """
            def one() -> f32 { return f'3F800000 }
            act main -> i32 { print(one()); return 0 }
            """.trimIndent(),
            "1\n",
        )
    }

    @Test
    fun scientificNotationInDefEval() {
        // def 域编译期求值同样支持指数。
        runs(
            """
            def half() -> f64 { return 5n1 }
            act main -> i32 { print(half()); return 0 }
            """.trimIndent(),
            "0.5\n",
        )
    }

    // ----- match 模式扩充 -----

    @Test
    fun boolAndCharLiteralPatterns() {
        runs(
            """
            act main -> i32 {
                val b = 1 == 2
                val r = match b { true => 10 false => 20 }
                val c = match 'A { 'A => 1 'B => 2 _ => 3 }
                val k = match \'42 { \'42 => 7 _ => 8 }
                print(r); print(c); print(k)
                return 0
            }
            """.trimIndent(),
            "20\n1\n7\n",
        )
    }

    @Test
    fun boolMatchMustCoverBothArms() {
        assertDiagnostic(
            "act main -> i32 { val x = match true { true => 1 } ; return 0 }",
            "bool match 必须覆盖 true 和 false",
        )
    }

    @Test
    fun rangePatternIsHalfOpen() {
        // 上界开区间,与 for 的 start..end 一致:1..5 命中 1..4。
        runs(
            """
            act main -> i32 {
                val a = match 4 { 1..5 => 100 _ => 200 }
                val b = match 5 { 1..5 => 100 _ => 200 }
                print(a); print(b)
                return 0
            }
            """.trimIndent(),
            "100\n200\n",
        )
    }

    @Test
    fun rangePatternRejectsInvertedBounds() {
        assertDiagnostic(
            "act main -> i32 { val x = match 3 { 5..1 => 1 _ => 0 } ; return 0 }",
            "范围模式上界必须大于下界",
        )
    }

    @Test
    fun orPatternCoversAlternatives() {
        runs(
            """
            variant Shape { circle(i32) none square(i32) }
            act main -> i32 {
                val h = match 7 { 1..5 | 7 => 300 _ => 400 }
                val v = match square(3) { circle(_) | square(_) => 9 none => 0 }
                print(h); print(v)
                return 0
            }
            """.trimIndent(),
            "300\n9\n",
        )
    }

    @Test
    fun orPatternRejectsPayloadBinding() {
        assertDiagnostic(
            "variant Opt { some(i32) none } act main -> i32 { val x = match some(1) { some(n) | none => n _ => 0 } ; return 0 }",
            "or 模式分支不能绑定载荷",
        )
    }

    @Test
    fun orPatternRejectsCapturingAlternative() {
        // 绑定的存在性无法在各分支间对齐,or 分支只允许条件形态。
        assertDiagnostic(
            "act main -> i32 { val x = match 3 { 1 | n => n _ => 0 } ; return 0 }",
            "or 模式分支不能绑定变量",
        )
    }
}
