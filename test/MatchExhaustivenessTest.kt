package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * match 的穷尽性判定：按 scrutinee 的**静态可能性集合**判定覆盖，而不是类型的全部成员
 * （MatchDomain）。值来源看得清时（构造器字面量、不可变 val 的初值、分支汇合、顶层常量）
 * 只需覆盖真正可能的那些值；看不清时退回类型的全部成员。
 *
 * 任何位置（值位与语句位）的 match 都必须穷尽；语句位不处理剩余情况时显式写 `_ => ()`。
 * 此前变体 / 整数 / struct 的 match 完全不检查覆盖：当值用而不命中时，带着未初始化的结果继续执行。
 */
class MatchExhaustivenessTest : LumosTest() {

    private val decls = """
        variant V {
            m10,
            m11,
        }
        variant E { bad }
        struct S {
            a: bool,
        }
        struct P {
            x: i32,
            y: i32,
        }
    """

    // ========== 不穷尽的 match 不能当值用 ==========

    @Test
    // 此前编译通过,运行期没有任何臂命中,x 是未初始化的对象(段错误)。
    fun nonExhaustiveMatchCannotProduceValue() {
        this run """
        $decls
        fun g() -> bool {
            var x = (match V.m11 {
                V.m10 => S#{ a: true }
            })
            return x.a
        }
        act main -> i32 {
            print(g())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 m11"
    }

    @Test
    fun unknownSourceFallsBackToAllMembers() {
        this run """
        $decls
        fun g(v: V) -> i32 {
            return match v {
                V.m10 => 1
            }
        }
        act main -> i32 {
            print(g(V.m10))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 m11"
        // 来源看不清:覆盖全部成员,或用兜底分支。
        this run """
        $decls
        fun g(v: V) -> i32 {
            return match v {
                V.m10 => 1
                V.m11 => 2
            }
        }
        fun h(v: V) -> i32 {
            return match v {
                V.m10 => 1
                _ => 2
            }
        }
        act main -> i32 {
            print(g(V.m10) + g(V.m11))
            print(h(V.m10) + h(V.m11))
            return 0
        }
        """ expect "3\n3\n"
    }

    @Test
    // 语句位的 match 同样必须穷尽：漏掉变体成员直接拒绝，刻意跳过剩余情况显式写 `_ => ()`。
    fun statementPositionMatchMustAlsoBeExhaustive() {
        this run """
        $decls
        act g(v: V) -> i32 {
            match v {
                V.m10 => print(10)
            }
            return 0
        }
        act main -> i32 {
            print(g(V.m11))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 m11(补全分支或用 _ => () 兜底)"
        this run """
        $decls
        act g(v: V) -> i32 {
            match v {
                V.m10 => print(10)
                _ => ()
            }
            return 0
        }
        act main -> i32 {
            print(g(V.m11))
            print(g(V.m10))
            return 0
        }
        """ expect "0\n10\n0\n"
    }

    @Test
    // 末臂带守卫不算闭合:守卫可能失败,控制流仍会落到 match 之后。
    fun guardedLastArmDoesNotCloseTheChain() {
        this run """
        $decls
        fun g() -> i32 {
            val v = V.m10
            return match v {
                V.m10 if false => 1
                V.m11 => 2
            }
        }
        act main -> i32 {
            print(g())
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 m10"
    }

    @Test
    // struct 的可驳模式(字段直比)同样需要兜底分支。
    fun refutableStructPatternNeedsCatchAll() {
        this run """
        $decls
        fun g(p: P) -> i32 {
            return match p {
                P#{ x: 0, y: 0 } => 1
            }
        }
        act main -> i32 {
            print(g(P#{ x: 0, y: 0 }))
            return 0
        }
        """ compile "match 表达式需要穷尽:缺少兜底分支"
        // 全通配的 struct 模式不可驳。
        this run """
        $decls
        fun g(p: P) -> i32 {
            return match p {
                P#{ x: _, y: _ } => p.y
            }
        }
        act main -> i32 {
            print(g(P#{ x: 0, y: 7 }))
            return 0
        }
        """ expect "7\n"
    }

    // ========== 按 scrutinee 的可能性集合判定 ==========

    @Test
    // 字面量 scrutinee 的可能性就是它自己:单臂 match 穷尽。
    fun literalScrutineeIsItsOwnPossibilitySet() {
        this run """
        $decls
        fun g() -> bool {
            val x = (match V.m11 {
                V.m11 => S#{ a: true }
            })
            return x.a
        }
        act main -> i32 {
            print(g())
            return 0
        }
        """ expect "1\n"
    }

    @Test
    // 不可变 val 的可能性取自初值:if 的两支合并。
    fun valInitialiserBranchesMerge() {
        this run """
        $decls
        fun g(c: bool) -> i32 {
            val v = if c { V.m10 } else { V.m11 }
            return match v {
                V.m10 => 1
                V.m11 => 2
            }
        }
        act main -> i32 {
            print(g(true))
            print(g(false))
            return 0
        }
        """ expect "1\n2\n"
    }

    @Test
    // var 在条件分支里被改写后汇合为 {m10, m11}:漏掉 m11 仍拒绝。
    fun mutableBindingIsNotInferred() {
        this run """
        $decls
        fun g(c: bool) -> i32 {
            var v = V.m10
            if c { v = V.m11 }
            return match v {
                V.m10 => 1
            }
        }
        act main -> i32 {
            print(g(false))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 m11"
    }

    @Test
    // run { } 内联块、穷尽的 match 作值、顶层常量:来源沿这些形态传递。
    fun runBlockMatchValueAndTopLevelConst() {
        this run """
        $decls
        val K = 3
        val B = true
        fun g(c: bool) -> i32 {
            val w = run { V.m10 }
            val v = match c {
                true => V.m10
                false => V.m11
            }
            return match w {
                V.m10 => match v {
                    V.m10 => K
                    V.m11 => 7
                }
            }
        }
        fun h() -> i32 {
            return match B {
                true => 1
            }
        }
        fun k() -> i32 {
            return match K {
                3 => 30
            }
        }
        act main -> i32 {
            print(g(true))
            print(g(false))
            print(h())
            print(k())
            return 0
        }
        """ expect "3\n7\n1\n30\n"
    }

    @Test
    // i32 / char 用区间表示:字面量与范围模式都参与覆盖。不带后缀的整数字面量(val k = 3)
    // 是伪类型,绑定时的取值同样记下。
    fun integerAndCharDomains() {
        this run """
        $decls
        fun g(c: bool) -> i32 {
            val k = if c { 1 } else { 7 }
            return match k {
                1..4 => 10
                5..9 => 20
            }
        }
        fun h(c: bool) -> i32 {
            val ch = if c { 'a } else { 'z }
            return match ch {
                'a => 1
                'z => 2
            }
        }
        fun one() -> i32 {
            return match 1 {
                1 => 10
            }
        }
        act main -> i32 {
            print(g(true))
            print(g(false))
            print(h(true))
            print(h(false))
            print(one())
            return 0
        }
        """ expect "10\n20\n1\n2\n10\n"
        // 来源看不清:点名未覆盖的取值,或统称其余取值。
        this run """
        $decls
        fun g(k: i32) -> i32 {
            return match k {
                3 => 30
                5..9 => 50
            }
        }
        act main -> i32 {
            print(g(3))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖其余取值"
        this run """
        $decls
        fun g(c: bool) -> i32 {
            val k = if c { 3 } else { 7 }
            return match k {
                3 => 30
            }
        }
        act main -> i32 {
            print(g(true))
            return 0
        }
        """ compile "match 表达式需要穷尽:未覆盖 7"
    }

    @Test
    // Result / bool 的字面量 scrutinee 同理;来源看不清时维持既有纪律。
    fun boolAndResultLiteralScrutinee() {
        this run """
        $decls
        fun g() -> i32 {
            return match true {
                true => 1
            }
        }
        fun h() -> i32 {
            val r: Result[i32, E] = Result.ok(2)
            return match r {
                Result.ok(v) => v
            }
        }
        act main -> i32 {
            print(g())
            print(h())
            return 0
        }
        """ expect "1\n2\n"
        this run """
        $decls
        fun g(b: bool) -> i32 {
            return match b {
                true => 1
            }
        }
        act main -> i32 {
            print(g(true))
            return 0
        }
        """ compile "bool match 必须覆盖 true 和 false:未覆盖 false"
    }

    @Test
    // 旧检查只看「无守卫的臂里出现过 ok 和 err」,不看顺序:守卫失败时同样落到零值。
    fun resultCoverageCountsOrderAndGuards() {
        this run """
        $decls
        fun g(r: Result[i32, E]) -> i32 {
            return match r {
                Result.err(e) => 0
                Result.ok(v) if v > 0 => 1
            }
        }
        act main -> i32 {
            print(g(Result.ok(-1)))
            return 0
        }
        """ compile "Result match 必须覆盖 ok 和 err:未覆盖 ok"
    }

    // ========== Check 与下降层共用同一结论 ==========

    @Test
    // 按可能性穷尽的全发散 match:控制流落不到 match 之后,可以直接作函数尾。
    fun exhaustiveByPossibilityWithAllArmsExiting() {
        this run """
        $decls
        fun pick() -> i32 {
            val v = V.m10
            match v {
                V.m10 => return 1
                V.m11 => return 2
            }
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ expect "1\n"
    }

    @Test
    // 不可达的臂不会执行:不参与出口覆盖。
    fun unreachableArmDoesNotCountForExitCoverage() {
        this run """
        $decls
        act pick() -> i32 {
            val v = V.m10
            match v {
                V.m10 => return 1
                V.m11 => print(11)
            }
            return 5
        }
        act main -> i32 {
            print(pick())
            return 0
        }
        """ expect "1\n"
    }

    // ========== 不可达的臂:可调 lint(TYP-002) ==========

    @Test
    fun unreachableArmIsAnAdjustableLint() {
        val src = """
            $decls
            fun g(v: V) -> i32 {
                return match v {
                    V.m10 => 1
                    _ => 2
                    V.m11 => 3
                }
            }
            fun h() -> i32 {
                val v = V.m11
                match v {
                    V.m10 => ()
                    V.m11 => ()
                }
                return 0
            }
            act main -> i32 {
                print(g(V.m10) + h())
                return 0
            }
        """.trimIndent()
        // 默认是警告:编译照常。
        val compiler = Compiler()
        compiler.emitLlvm(src, "test.lm")
        val warnings = compiler.warnings.map { it.message }.filter { "match 分支不可达" in it }
        assertEquals(
            listOf("match 分支不可达:前面的分支已覆盖全部情况", "match 分支不可达:scrutinee 只可能是 m11"),
            warnings,
        )
        // 调成 error 即拒绝。
        val lint = LintSettings(mapOf("unreachable-match-arm" to LintLevel.Error))
        val error = assertFailsWith<CompileError> { Compiler(lint).emitLlvm(src, "test.lm") }
        assertTrue(error.diagnostics.any { "scrutinee 只可能是 m11" in it.message })
        // 调成 ignore 则不发射。
        val quiet = Compiler(LintSettings(mapOf("unreachable-match-arm" to LintLevel.Ignore)))
        quiet.emitLlvm(src, "test.lm")
        assertTrue(quiet.warnings.none { "match 分支不可达" in it.message })
    }
}
