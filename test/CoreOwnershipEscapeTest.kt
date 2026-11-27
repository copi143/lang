package lumos

import lumos.ast.core.CoreProgram
import lumos.core.passes.CoreOwnership
import lumos.entry.Compiler
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * FFI 逃逸标记（esc/own/end）与逃逸窗口配对的决策链测试（docs/ownership.md §7）。
 *
 * 统一分析 CoreOwnership.analyze() 未接入主管线（管线只用 analyzeLastUse 投影），
 * 逃逸窗口分支只能经测试直接驱动到达；决策链由 -Dlang.dump.ownership 输出，
 * 这里以系统属性 + stdout 捕获断言。
 *
 * 注意：escapeMarker 是类型同一性的一部分（Addr[i8] own ≠ Addr[i8] esc），
 * 带标记的值只能由同标记的 ffi 返回位引入——测试程序据此构造。
 */
class CoreOwnershipEscapeTest {

    /** 编译 + 运行统一分析，捕获决策链（[OWNERSHIP] 行）。 */
    private fun decisionsOf(src: String): List<String> {
        val core: CoreProgram = Compiler().lowerToCore(src, "test.lm")
        System.setProperty("lang.dump.ownership", "true")
        val buf = ByteArrayOutputStream()
        val old = System.out
        System.setOut(PrintStream(buf))
        try {
            CoreOwnership(core).analyze()
        } finally {
            System.setOut(old)
            System.clearProperty("lang.dump.ownership")
        }
        return buf.toString().lines().filter { it.startsWith("[OWNERSHIP]") }
    }

    private fun List<String>.hasKind(kind: String, fragment: String? = null): Boolean =
        any { it.contains("| $kind |") && (fragment == null || it.contains(fragment)) }

    @Test
    fun escParamOpensWindowAndLeakWarns() {
        val log = decisionsOf(
            """
            @rawmem ffi act c_src() -> Addr[i8] esc
            @rawmem ffi act c_take(p: Addr[i8] esc)
            @rawmem act main -> i32 {
                c_take(c_src())
                return 0
            }
            """.trimIndent(),
        )
        assertTrue(log.hasKind("escape_open", "esc 逃逸窗口打开 -> c_take"), log.joinToString("\n"))
        // 无 end 调用:函数尾窗口未闭合 -> 设计性泄漏警告
        assertTrue(log.hasKind("escape_leak", "逃逸窗口未闭合"), log.joinToString("\n"))
    }

    @Test
    fun namedArgWindowTracksVarName() {
        val log = decisionsOf(
            """
            @rawmem ffi act c_src() -> Addr[i8] esc
            @rawmem ffi act c_take(p: Addr[i8] esc)
            @rawmem act main -> i32 {
                val p = c_src()
                c_take(p)
                return 0
            }
            """.trimIndent(),
        )
        assertTrue(log.hasKind("escape_open", "| p |"), log.joinToString("\n"))
    }

    @Test
    fun ownReturnRecordsEscape() {
        val log = decisionsOf(
            """
            @rawmem ffi act c_own() -> Addr[i8] own
            @rawmem act main -> i32 {
                val o = c_own()
                return 0
            }
            """.trimIndent(),
        )
        assertTrue(log.hasKind("escape_ret", "返回值带 own 标记"), log.joinToString("\n"))
    }

    @Test
    fun endReturnWithoutOpenWindowIsUnmatched() {
        val log = decisionsOf(
            """
            @rawmem ffi act c_end() -> Addr[i8] end
            @rawmem act main -> i32 {
                val e = c_end()
                return 0
            }
            """.trimIndent(),
        )
        assertTrue(log.hasKind("escape_end_unmatched", "end 标记但无匹配的打开窗口"), log.joinToString("\n"))
    }

    @Test
    fun sameCalleeEndClosesWindow() {
        // 现实现的配对规则:end 返回标记关闭「同一 callee」最近未闭合的窗口。
        val log = decisionsOf(
            """
            @rawmem ffi act c_src() -> Addr[i8] esc
            @rawmem ffi act c_io(p: Addr[i8] esc) -> Addr[i8] end
            @rawmem act main -> i32 {
                val r = c_io(c_src())
                return 0
            }
            """.trimIndent(),
        )
        assertTrue(log.hasKind("escape_open", "-> c_io"), log.joinToString("\n"))
        assertTrue(log.hasKind("escape_close", "<- c_io"), log.joinToString("\n"))
        assertFalse(log.hasKind("escape_leak"), log.joinToString("\n"))
    }

    @Test
    fun ownParamOpensWindow() {
        val log = decisionsOf(
            """
            @rawmem ffi act c_src() -> Addr[i8] own
            @rawmem ffi act c_take(p: Addr[i8] own)
            @rawmem act main -> i32 {
                c_take(c_src())
                return 0
            }
            """.trimIndent(),
        )
        assertTrue(log.hasKind("escape_open", "own 逃逸窗口打开 -> c_take"), log.joinToString("\n"))
        assertTrue(log.hasKind("escape_leak"), log.joinToString("\n"))
    }

    @Test
    fun identitySelfReferenceWarns() {
        val log = decisionsOf(
            """
            identity struct Node {next: Node}
            act main -> i32 { return 0 }
            """.trimIndent(),
        )
        assertTrue(log.hasKind("ref_cycle", "identity struct Node 字段 next 直接引用自身"), log.joinToString("\n"))
    }
}
