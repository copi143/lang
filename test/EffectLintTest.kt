package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diag
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 效果风格的可开关诊断(--lint <rule>=<level>,级别 error|warning|ignore):
 *
 * - short-circuit-effects(默认 Error):&&/|| 右操作数含副作用——条件副作用
 *   可能被短路跳过,语义意外类;必须写成 if 形态。
 * - sibling-effects(默认 Warning):同一值运算里并列组合多个副作用——可读性
 *   类;建议一行一个效果,先 val 绑定再组合。
 *
 * 豁免:管道嵌套(print(do_a()))、每路径单效果(if 分支互斥)、or 链(错误
 * 路径的条件性是契约中心)、纯调用组合、LHS 单独出现(fun/def 语境的 act
 * 效果已被"fun 不能调用 act"硬错覆盖,不重复点名)。
 */
class EffectLintTest {
    private fun diagnosticsOf(src: String, lint: LintSettings = LintSettings()): List<Diagnostic> {
        val c = Compiler(lint)
        return try {
            c.emitLlvmWithBuiltins(src.trimIndent(), "test.lm")
            // 警告不抛错:从 Compiler 收集(错误经 CompileError.diagnostics)。
            c.warnings
        } catch (e: CompileError) {
            e.diagnostics
        }
    }

    private val gateSrc = """
        act side() -> bool { return true }
        act main() -> i32 {
            val ok = side() && side()
            print(ok)
            return 0
        }
    """

    private val siblingSrc = """
        act read_a() -> i32 { return 1 }
        act read_b() -> i32 { return 2 }
        act main() -> i32 {
            val x = read_a() + read_b()
            print(x)
            return 0
        }
    """

    // ---- 短路门(默认 Error) ----

    @Test
    fun shortCircuitGateDefaultError() {
        val ds = diagnosticsOf(gateSrc)
        val gate = ds.filter { it.message.contains("短路跳过") }
        assertEquals(1, gate.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Error, gate[0].severity)
        assertEquals(Category.Effect, gate[0].category)
    }

    @Test
    fun shortCircuitGateWarningLevel() {
        val ds = diagnosticsOf(
            gateSrc,
            LintSettings().with("short-circuit-effect", LintLevel.Warning)!!,
        )
        val gate = ds.filter { it.message.contains("短路跳过") }
        assertEquals(1, gate.size)
        assertEquals(Severity.Warning, gate[0].severity)
    }

    @Test
    fun shortCircuitGateIgnore() {
        val ds = diagnosticsOf(
            gateSrc,
            LintSettings().with("short-circuit-effect", LintLevel.Ignore)!!,
        )
        assertTrue(ds.none { it.message.contains("短路跳过") }, ds.joinToString("\n") { it.toString() })
    }

    @Test
    // 嵌套 &&:内层门已点名的效果不再触发外层门(每效果至多诊断一次)。
    fun nestedShortCircuitReportsOnce() {
        val ds = diagnosticsOf(
            """
            act side() -> bool { return true }
            fun pure_a() -> bool { return true }
            fun pure_b() -> bool { return false }
            act main() -> i32 {
                val ok = pure_a() && (pure_b() && side())
                print(ok)
                return 0
            }
            """,
        )
        assertEquals(1, ds.count { it.message.contains("短路跳过") }, ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun lhsActAloneNotFlagged() {
        val ds = diagnosticsOf(
            """
            act side() -> bool { return true }
            fun pure() -> bool { return false }
            act main() -> i32 {
                val ok = side() && pure()
                print(ok)
                return 0
            }
            """,
        )
        assertTrue(ds.none { it.category == Category.Effect }, ds.joinToString("\n") { it.toString() })
    }

    @Test
    // fun 语境:act 效果已被"fun 不能调用 act"硬错覆盖,短路门不重复点名。
    fun funContextNoDuplicateGate() {
        val ds = diagnosticsOf(
            """
            act side() -> bool { return true }
            fun probe() -> bool { return side() && side() }
            act main() -> i32 { return 0 }
            """,
        )
        assertTrue(ds.any { it.message.contains("fun 不能调用 act") }, ds.joinToString("\n") { it.toString() })
        assertTrue(ds.none { it.message.contains("短路跳过") }, ds.joinToString("\n") { it.toString() })
    }

    // ---- 兄弟效果(默认 Warning) ----

    @Test
    fun siblingDefaultWarning() {
        val ds = diagnosticsOf(siblingSrc)
        val sib = ds.filter { it.message.contains("建议一行一个") }
        assertEquals(1, sib.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Warning, sib[0].severity)
        assertEquals(Category.Effect, sib[0].category)
    }

    @Test
    fun siblingErrorLevel() {
        val ds = diagnosticsOf(
            siblingSrc,
            LintSettings().with("sibling-effect", LintLevel.Error)!!,
        )
        val sib = ds.filter { it.message.contains("建议一行一个") }
        assertEquals(1, sib.size)
        assertEquals(Severity.Error, sib[0].severity)
    }

    @Test
    fun siblingIgnore() {
        val ds = diagnosticsOf(
            siblingSrc,
            LintSettings().with("sibling-effect", LintLevel.Ignore)!!,
        )
        assertTrue(ds.none { it.message.contains("建议一行一个") })
    }

    @Test
    // 每行至多一条:四效果链只点名一次(行级去重)。
    fun siblingDedupPerLine() {
        val ds = diagnosticsOf(
            """
            act r1() -> i32 { return 1 }
            act r2() -> i32 { return 2 }
            act r3() -> i32 { return 3 }
            act r4() -> i32 { return 4 }
            act main() -> i32 {
                val x = r1() + r2() + r3() + r4()
                print(x)
                return 0
            }
            """,
        )
        assertEquals(1, ds.count { it.message.contains("建议一行一个") }, ds.joinToString("\n") { it.toString() })
    }

    @Test
    // 调用实参并列:两个副作用实参 → 兄弟效果警告。
    fun siblingCallArgs() {
        val ds = diagnosticsOf(
            """
            act read_a() -> i32 { return 1 }
            act read_b() -> i32 { return 2 }
            act transfer(a: i32, b: i32) -> i32 { return a + b }
            act main() -> i32 {
                val x = transfer(read_a(), read_b())
                print(x)
                return 0
            }
            """,
        )
        assertEquals(1, ds.count { it.message.contains("并列了 2 个副作用实参") }, ds.joinToString("\n") { it.toString() })
    }

    // ---- 豁免形态(默认设置下全部干净) ----

    @Test
    fun pipelineNotFlagged() {
        val ds = diagnosticsOf(
            """
            act read_line() -> string { return "hi" }
            act main() -> i32 {
                print(read_line())
                return 0
            }
            """,
        )
        assertTrue(ds.none { it.category == Category.Effect }, ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun orFallbackNotFlagged() {
        val ds = diagnosticsOf(
            """
            variant E { neg }
            act log(e: E) { print("failed") }
            fun might_fail(n: i32) -> i32 or E {
                if n < 0 { fail E.neg }
                return n
            }
            act main() -> i32 {
                val v = might_fail(-1) or e => { log(e); 0 }
                print(v)
                return 0
            }
            """,
        )
        assertTrue(ds.none { it.category == Category.Effect }, ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun ifBranchesNotFlagged() {
        val ds = diagnosticsOf(
            """
            act branch_a() -> i32 { return 1 }
            act branch_b() -> i32 { return 2 }
            act main() -> i32 {
                val c = true
                val x = if c { branch_a() } else { branch_b() }
                print(x)
                return 0
            }
            """,
        )
        assertTrue(ds.none { it.category == Category.Effect }, ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun pureCompositionNotFlagged() {
        val ds = diagnosticsOf(
            """
            fun len_a() -> i32 { return 3 }
            fun len_b() -> i32 { return 4 }
            act main() -> i32 {
                val x = len_a() + len_b()
                print(x)
                return 0
            }
            """,
        )
        assertTrue(ds.none { it.category == Category.Effect }, ds.joinToString("\n") { it.toString() })
    }

    // ---- 开关解析与编号 ----

    @Test
    fun lintSettingsParsing() {
        assertEquals(LintLevel.Error, LintSettings.parseLevel("error"))
        assertEquals(LintLevel.Warning, LintSettings.parseLevel("warning"))
        assertEquals(LintLevel.Ignore, LintSettings.parseLevel("ignore"))
        assertEquals(null, LintSettings.parseLevel("off"))
        val s = LintSettings().with("sibling-effect", LintLevel.Error)
        assertEquals(LintLevel.Error, s?.levelOf(Diag.SiblingEffect))
        // 未覆盖的 slug 用注册表默认
        assertEquals(LintLevel.Error, s?.levelOf(Diag.ShortCircuitEffect))
        assertEquals(null, LintSettings().with("unknown-rule", LintLevel.Error))
    }

    @Test
    // 编号注册表:严重度中性的 大类助记-序号 形态;诊断透传编号。
    fun diagCodes() {
        assertEquals("EFF-001", Diag.ShortCircuitEffect.code)
        assertEquals("EFF-002", Diag.SiblingEffect.code)
        assertEquals("SYN-003", Diag.LayoutTrailingComma.code)
        assertEquals(Diag.ShortCircuitEffect.slug, Diag.bySlug("short-circuit-effect")?.slug)
        val ds = diagnosticsOf(siblingSrc)
        val sib = ds.first { it.message.contains("建议一行一个") }
        assertEquals("EFF-002", sib.code)
        assertTrue(sib.toString().contains("[EFF-002]"), sib.toString())
    }

    // ---- 布局与分隔(格式强制可调,默认 Error;SYN-001~003) ----

    private val layoutSrc = """
        variant Err {
            bad,
            timeout
        }
        act main -> i32 { return 0 }
    """

    @Test
    fun layoutTrailingCommaDefaultError() {
        val ds = diagnosticsOf(layoutSrc)
        val lay = ds.filter { it.code == "SYN-003" }
        assertEquals(1, lay.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Error, lay[0].severity)
        assertTrue(lay[0].message.contains("尾逗号"))
    }

    @Test
    fun layoutTrailingCommaWarningLevel() {
        val ds = diagnosticsOf(
            layoutSrc,
            LintSettings().with("layout-trailing-comma", LintLevel.Warning)!!,
        )
        val lay = ds.filter { it.code == "SYN-003" }
        assertEquals(1, lay.size)
        assertEquals(Severity.Warning, lay[0].severity)
    }

    @Test
    fun layoutTrailingCommaIgnore() {
        // Ignore:布局诊断不报告,AST 合法,编译照常产出。
        val ds = diagnosticsOf(
            layoutSrc,
            LintSettings().with("layout-trailing-comma", LintLevel.Ignore)!!,
        )
        assertTrue(ds.none { it.code == "SYN-003" }, ds.joinToString("\n") { it.toString() })
    }

    @Test
    // 规则独立开关:关掉尾逗号不影响分隔纪律的默认报错。
    fun layoutRulesIndependent() {
        val ds = diagnosticsOf(
            """
            variant Err {
                bad
                timeout
            }
            act main -> i32 { return 0 }
            """,
            LintSettings().with("layout-trailing-comma", LintLevel.Ignore)!!,
        )
        // 成员间无逗号 → layout-member-separator(SYN-002)仍报错
        assertTrue(ds.any { it.code == "SYN-002" && it.message.contains("必须用逗号分隔") }, ds.joinToString("\n") { it.toString() })
        assertTrue(ds.none { it.code == "SYN-003" })
    }
}
