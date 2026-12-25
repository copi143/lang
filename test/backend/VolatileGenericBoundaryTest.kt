package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 泛型替换后的复合类型仍须满足普通类型的数组元素域。 */
class VolatileGenericBoundaryTest : LumosTest() {
    @Test
    fun volatileArrayElementInstantiationIsAUserDiagnostic() {
        val src = """
            fun singleton[T](x: T) -> [T] { return #[x] }
            @rawmem act main -> i32 {
                val cell = 0'u64 bitcast *i32 bitcast Volatile[i32]
                val cells = singleton(cell)
                return 0
            }
        """.trimIndent()

        val error = assertFailsWith<CompileError> { Compiler().emitLlvm(src, "test.lm") }
        val diagnostic = error.diagnostics.firstOrNull { "数组元素" in it.message }
        assertTrue(diagnostic != null, "应报告非法数组元素，实际：${error.diagnostics.map { it.message }}")
        assertTrue("Volatile[i32]" in diagnostic.message, diagnostic.message)
        assertEquals(src.lines().indexOfFirst { "singleton(cell)" in it } + 1, diagnostic.span.line)
        assertTrue(diagnostic.span.length > 0, "实例化诊断应携带调用点 span：${diagnostic.span}")
    }

    @Test
    fun legalSingletonInstancesStillCompileAndRun() = this run """
        fun singleton[T](x: T) -> [T] { return #[x] }
        act main -> i32 {
            print(singleton(41)[0])
            print(singleton("ok")[0])
            return 0
        }
    """ expect "41\nok\n"
}
