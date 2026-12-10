package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 函数体恒 Unit:尾表达式不当返回值(其余位置的尾表达式照常是块的值)。
 * - 非 Unit 返回必须保证发散出口(显式 return/fail;循环与缺 else 的 if
 *   不构成出口兜底,与后端能力对齐)——此前的 CoreToLow 未终结断言与
 *   CoreVerifier 伪类型泄漏崩溃,前移为 Check 出口覆盖点名
 * - Unit 函数体的尾表达式按普通语句处理:纯叶子表达式报未使用值(顺带
 *   堵住语句位伪整数泄漏——裸字面量语句此前直达 CoreVerifier 崩溃)
 * - 函数体尾的效果检查(Result 丢弃/调用未使用)照常,只抑制纯叶子
 *   未使用点名(出口覆盖点名已涵盖,保持单条诊断)
 */
class FunBodyExitTest : LumosTest() {
    private fun diagnosticsOf(src: String): List<Diagnostic> {
        val c = Compiler()
        return try {
            c.emitLlvm(src.trimIndent(), "test.lm")
            c.warnings
        } catch (e: CompileError) {
            e.diagnostics
        }
    }

    @Test
    // 尾表达式不当返回值:单条出口覆盖点名(纯叶子未使用点名被抑制)。
    fun tailExprNotReturnValue() {
        val diags = diagnosticsOf("""
            fun f() -> i32 { 42 }
            act main { print(f()) }
        """)
        assertEquals(1, diags.size, "尾表达式应单条点名: $diags")
        assertTrue(diags[0].message.contains("尾表达式不是返回值"), diags.toString())
        assertEquals(Category.Type, diags[0].category)
    }

    @Test
    // 缺 return(尾语句是绑定):出口覆盖点名。
    fun missingReturnRejected() {
        val diags = diagnosticsOf("""
            act f() -> i32 { val x = 1 }
            act main { print(f()) }
        """)
        assertTrue(diags.any { it.message.contains("显式 return") }, diags.toString())
    }

    @Test
    // while true 落尾:循环不构成出口兜底(与后端能力对齐,此前是 CoreToLow 崩溃)。
    fun whileTrueEndRejected() {
        val diags = diagnosticsOf("""
            fun f() -> i32 { while true { return 1 } }
            act main { print(f()) }
        """)
        assertTrue(diags.any { it.message.contains("显式 return") }, diags.toString())
    }

    @Test
    // 缺 else 的 if 不构成出口兜底。
    fun ifWithoutElseEndRejected() {
        val diags = diagnosticsOf("""
            fun f(b: bool) -> i32 { if b { return 1 } }
            act main { print(f(true)) }
        """)
        assertTrue(diags.any { it.message.contains("显式 return") }, diags.toString())
    }

    @Test
    // Unit 函数体尾表达式:按普通语句,纯叶子报未使用值(堵伪整数泄漏)。
    fun unitFunTailLiteralUnused() {
        val diags = diagnosticsOf("act main { 42 }")
        assertEquals(1, diags.size, diags.toString())
        assertTrue(diags[0].message.contains("表达式结果未被使用"), diags.toString())
        assertEquals(Category.Effect, diags[0].category)
    }

    @Test
    // 语句位裸字面量(非尾部)同样点名——泄漏通道与位置无关。
    fun midBodyLiteralUnused() {
        val diags = diagnosticsOf("""
            act main { 42
                print(1) }
        """)
        assertTrue(diags.any { it.message.contains("表达式结果未被使用") }, diags.toString())
    }

    @Test
    // 函数体尾的效果检查不丢:调用未使用照常点名(出口覆盖是另一条)。
    fun tailCallUnusedStillReported() {
        val diags = diagnosticsOf("""
            fun bar() -> i32 { return 1 }
            act main -> i32 { bar() }
        """)
        assertTrue(diags.any { it.message.contains("函数调用结果未被使用") }, diags.toString())
        assertTrue(diags.any { it.message.contains("显式 return") }, diags.toString())
    }

    @Test
    // 双臂 if 发散:合法,不受影响。
    fun ifBothArmsReturnAccepted() = this run """
        fun f(b: bool) -> i32 {
            if b { return 1 } else { return 2 }
        }
        act main -> i32 {
            print(f(true))
            print(f(false))
            return 0
        }
    """ expect "1\n2\n"

    @Test
    // 回归守卫:别处的尾表达式照常是块的值(lambda/if 表达式/run 值化)。
    fun tailExprElsewhereIsValue() = this run """
        fun apply(f: fun() -> i32) -> i32 { return f() }
        act main -> i32 {
            print(apply { 42 })
            val x = if true { 1 } else { 2 }
            print(x)
            val y = run { 7 }
            print(y)
            return 0
        }
    """ expect "42\n1\n7\n"

    // ----- match 臂的发散出口:与 if 双臂同判 -----
    //
    // 此前 match 有两处缺口:臂类型统一只认 never(fail),不认 VoidNever
    // (臂尾 return/leave)——混合臂报"期望 VoidNever,实际 i32";出口覆盖
    // (blockAlwaysExits)不认 match——全臂 return 的合法函数被"末尾需要
    // 显式 return"误拒,此前更是 Desugar"跳转表达式出现在表达式位"崩溃。

    @Test
    // 全臂发散的 match 落函数尾:合法。末臂必中(通配/绑定名),或 scrutinee
    // 是 bool/Result(覆盖检查已保证穷尽)——控制流落不到 match 之后。
    fun matchAllArmsExitAccepted() = this run """
        variant E {bad}
        fun byInt(x: i32) -> i32 {
            match x {
                0 | 1 => return 10
                2 => return 20
                _ => return 30
            }
        }
        fun byBool(b: bool) -> i32 {
            match b {
                true => return 1
                false => return 2
            }
        }
        fun byResult(s: string) -> i32 {
            match parse(s) {
                Result.ok(v) => return v
                Result.err(_) => return -1
            }
        }
        fun allFail(x: i32) -> i32 or E {
            match x {
                _ => fail E.bad
            }
        }
        act main -> i32 {
            print(byInt(1))
            print(byInt(2))
            print(byInt(7))
            print(byBool(true))
            print(byBool(false))
            print(byResult("12"))
            print(byResult("x"))
            print(allFail(3) or -5)
            return 0
        }
    """ expect "10\n20\n30\n1\n2\n12\n-1\n-5\n"

    @Test
    // 落空的 match 不构成出口兜底:末臂带守卫,或无必中的末臂。
    fun matchMayFallThroughEndRejected() {
        val guarded = diagnosticsOf("""
            fun f(x: i32) -> i32 {
                match x {
                    0 => return 1
                    _ if x > 5 => return 2
                }
            }
            act main -> i32 { print(f(9))
                return 0 }
        """)
        assertTrue(guarded.any { it.message.contains("显式 return") }, guarded.toString())

        val noCatchAll = diagnosticsOf("""
            fun f(x: i32) -> i32 {
                match x {
                    0 => return 1
                }
            }
            act main -> i32 { print(f(0))
                return 0 }
        """)
        assertTrue(noCatchAll.any { it.message.contains("显式 return") }, noCatchAll.toString())
    }

    @Test
    // 守卫臂在前:模式未中与守卫失败两条路径都续试到必中末臂——整体发散。
    fun matchGuardedArmBeforeClosingArm() = this run """
        fun f(x: i32) -> i32 {
            match x {
                0 if x >= 0 => return 1
                1 => return 2
                _ => return 3
            }
        }
        act main -> i32 {
            print(f(0))
            print(f(1))
            print(f(5))
            return 0
        }
    """ expect "1\n2\n3\n"

    @Test
    // 混合臂:跳转臂(never 类)不参与统一,match 的类型取其余臂(⊥ ∪ T = T)。
    fun matchJumpArmUnifiesWithValueArms() = this run """
        fun direct(x: i32) -> i32 {
            val y = match x {
                0 => return 0
                _ => 1
            }
            return y
        }
        fun blockForm(x: i32) -> i32 {
            val y = match x {
                0 => { return 0 }
                _ => 1
            }
            return y
        }
        fun jumpLast(x: i32) -> i32 {
            val y = match x {
                0 => 1
                _ => return 5
            }
            return y
        }
        fun nestedIf(x: i32) -> i32 {
            val y = match x {
                _ => if x > 0 { return 1 } else { return 2 }
            }
            return y
        }
        variant E {bad}
        fun failArm(x: i32) -> i32 or E {
            val y = match x {
                0 => fail E.bad
                _ => x + 1
            }
            return y
        }
        act main -> i32 {
            print(direct(1))
            print(direct(0))
            print(blockForm(1))
            print(blockForm(0))
            print(jumpLast(0))
            print(jumpLast(3))
            print(nestedIf(5))
            print(nestedIf(-5))
            print(failArm(0) or -1)
            print(failArm(4) or -1)
            return 0
        }
    """ expect "1\n0\n1\n0\n1\n5\n1\n2\n-1\n5\n"

    @Test
    // 循环跳转臂:break/continue 臂同样是发散臂,退出的是循环而不是函数。
    fun matchBreakContinueArms() = this run """
        fun sumUntilZero(xs: []i32) -> i32 {
            var s = 0
            for x in xs {
                match x {
                    0 => break
                    _ => { s = s + x }
                }
            }
            return s
        }
        fun sumSkippingOne(xs: []i32) -> i32 {
            var s = 0
            for x in xs {
                match x {
                    1 => continue
                    _ => { s = s + x }
                }
            }
            return s
        }
        act main -> i32 {
            print(sumUntilZero(#[1, 2, 0, 4]))
            print(sumSkippingOne(#[1, 2, 1, 4]))
            return 0
        }
    """ expect "3\n6\n"

    @Test
    // lambda 尾:全臂 leave 的 match 是发散出口,不进返回类型合并。
    fun matchAllArmsLeaveInLambdaTail() = this run """
        act main -> i32 {
            val f = lambda { *x: i32 -> match x {
                0 => leave 7
                _ => leave 8
            } }
            print(f(0))
            print(f(3))
            return 0
        }
    """ expect "7\n8\n"

    @Test
    // 全分支跳转的复合表达式(if/match,类型 VoidNever)被当值使用:位置不可达,
    // 与 ⊥ 同例吸收——此前 VoidNever 到达下降层即内部错误(lowTypeOf 断言)。
    fun divergingCompositeAsValueIsAbsorbed() = this run """
        fun byIf(b: bool) -> i32 {
            val y = if b { return 1 } else { return 2 }
            return y
        }
        fun byMatch(x: i32) -> i32 {
            val y = match x {
                0 => return 1
                _ => return 2
            }
            return y
        }
        act main -> i32 {
            print(byIf(true))
            print(byMatch(5))
            return 0
        }
    """ expect "1\n2\n"
}
