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
 * var-never-written(ALI-001,默认 Warning):var 绑定在其作用域内从未被写入
 * (赋值目标根/inout 实参/pin 取址都算写)——可声明为 val。
 * 级别可经 --lint var-never-written=error|warning|ignore 调整。
 */
class VarNeverWrittenTest {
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

    private fun ali001(ds: List<Diagnostic>) = ds.filter { it.code == Diag.VarNeverWritten.code }

    /** 用户场景:var x = foo();var y = x;y.bar() —— x 从未被写,y 经 inout 实参被写。 */
    private val aliasSrc = """
        fun bump(var n: i32) { n = n + 1 }
        act main() -> i32 {
            var x = 1
            var y = x
            bump(y)
            print(x)
            print(y)
            return 0
        }
    """

    @Test
    fun unwrittenVarWarnsByDefault() {
        val ds = diagnosticsOf(aliasSrc)
        val hits = ali001(ds)
        assertEquals(1, hits.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Warning, hits[0].severity)
        assertEquals(Category.Alias, hits[0].category)
        assertTrue(hits[0].message.contains("'x'"), hits[0].message)
    }

    @Test
    fun ignoreLevelSilences() {
        val ds = diagnosticsOf(aliasSrc, LintSettings().with("var-never-written", LintLevel.Ignore)!!)
        assertTrue(ali001(ds).isEmpty(), ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun errorLevelBreaksCompile() {
        val ds = diagnosticsOf(aliasSrc, LintSettings().with("var-never-written", LintLevel.Error)!!)
        val hits = ali001(ds)
        assertEquals(1, hits.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Error, hits[0].severity)
    }

    @Test
    fun assignedVarNotFlagged() {
        val ds = diagnosticsOf(
            """
            act main() -> i32 {
                var x = 1
                x = 2
                print(x)
                return 0
            }
            """,
        )
        assertTrue(ali001(ds).isEmpty(), ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun valBindingNotFlagged() {
        val ds = diagnosticsOf(
            """
            act main() -> i32 {
                val x = 1
                print(x)
                return 0
            }
            """,
        )
        assertTrue(ali001(ds).isEmpty(), ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun inoutArgCountsAsWrite() {
        val ds = diagnosticsOf(
            """
            fun bump(var n: i32) { n = n + 1 }
            act main() -> i32 {
                var y = 1
                bump(y)
                print(y)
                return 0
            }
            """,
        )
        assertTrue(ali001(ds).isEmpty(), ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun fieldWriteCountsAsWrite() {
        val ds = diagnosticsOf(
            """
            struct S { f: i32 }
            act main() -> i32 {
                var s = S#{ f: 0 }
                s.f = 1
                print(s.f)
                return 0
            }
            """,
        )
        assertTrue(ali001(ds).isEmpty(), ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun forLoopVarNotFlagged() {
        val ds = diagnosticsOf(
            """
            act main() -> i32 {
                for i in 0..3 {
                    print(i)
                }
                return 0
            }
            """,
        )
        assertTrue(ali001(ds).isEmpty(), ds.joinToString("\n") { it.toString() })
    }

    @Test
    fun slugRegistered() {
        assertEquals(Diag.VarNeverWritten.slug, Diag.bySlug("var-never-written")?.slug)
        assertEquals("ALI-001", Diag.VarNeverWritten.code)
    }
}
