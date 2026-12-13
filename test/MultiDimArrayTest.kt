package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.LintLevel
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** 多维数组 [T, N, M, ...]:类型与下标都在前端归一到既有嵌套数组。 */
class MultiDimArrayTest : LumosTest() {
    @Test
    fun compactTypeAndBothIndexForms() = this run """
    act main -> i32 {
        val a: [i32, 2, 3] = #[#[1, 2, 3], #[4, 5, 6]]
        print(a[0][1])
        print(a[1][2])
        print(a[1, 2])
        print(len(a)); print(len(a[0]))
        val b: [i32, 2, 2, 2] = #[#[#[1, 2], #[3, 4]], #[#[5, 6], #[7, 8]]]
        print(b[1, 0, 1])
        print(b[0][1][0])
        return 0
    }
    """ expect "2\n6\n6\n2\n3\n6\n3\n"

    private fun diagnosticsOf(type: String, lint: LintSettings = LintSettings()): List<Diagnostic> {
        val src = """
        act main -> i32 {
            val a: $type = #[#[1, 2], #[3, 4]]
            print(a[0][0])
            return 0
        }
        """.trimIndent()
        val compiler = Compiler(lint)
        return try {
            compiler.emitLlvm(src, "test.lm")
            compiler.warnings
        } catch (e: CompileError) {
            e.diagnostics
        }
    }

    @Test
    fun explicitNestedTypeDefaultsToWarning() {
        val ds = diagnosticsOf("[[i32, 2], 2]")
        val lint = ds.filter { it.code == "SYN-005" }
        assertEquals(1, lint.size, ds.joinToString("\n") { it.toString() })
        assertEquals(Severity.Warning, lint.single().severity)
        assertTrue(lint.single().message.contains("[T, N, M]"))
    }

    @Test
    fun compactAndOneDimensionalTypesDoNotWarn() {
        for (type in listOf("[i32, 2]", "[i32, 2, 2]", "[i32, 2, 2, 2]")) {
            val ds = diagnosticsOf(type)
            assertTrue(ds.none { it.code == "SYN-005" }, "$type: " + ds.joinToString("\n") { it.toString() })
        }
    }

    @Test
    fun nestedTypeLintCanBeIgnoredOrPromoted() {
        val ignored = diagnosticsOf(
            "[[i32, 2], 2]",
            LintSettings().with("nested-array-type", LintLevel.Ignore)!!,
        )
        assertTrue(ignored.none { it.code == "SYN-005" })

        val errors = diagnosticsOf(
            "[[i32, 2], 2]",
            LintSettings().with("nested-array-type", LintLevel.Error)!!,
        )
        val lint = errors.filter { it.code == "SYN-005" }
        assertEquals(1, lint.size, errors.joinToString("\n") { it.toString() })
        assertEquals(Severity.Error, lint.single().severity)
    }
}
