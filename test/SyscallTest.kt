package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `syscall` 裸系统调用内建（docs/system-programming.md §7.3）：
 * - 变长 1~7 个 u64 实参（调用号 + ≤6 个寄存器实参），返回原始 rax（u64）；
 * - `@syscall` 能力授予门禁（函数/lambda/块形式），与 @rawmem 同通道；
 * - 发射为 x86_64 inline asm（rax/rdi/rsi/rdx/r10/r8/r9，破坏 rcx/r11）。
 */
class SyscallTest : LumosTest() {
    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun rejects(src: String, expect: String) {
        val e = kotlin.test.assertFailsWith<CompileError> { ir(src) }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}",
        )
    }

    // ---- 发射 ----

    @Test
    fun numberOnlyEmitsInlineAsm() {
        val ir = ir(
            """
            @syscall act main -> i32 {
                val pid = syscall(39)
                print(pid >= 1)
                return 0
            }
            """
        )
        assertTrue(
            """call i64 asm sideeffect "syscall", "={rax},{rax},~{rcx},~{r11},~{memory}"(i64 39)""" in ir,
            "纯调用号应只绑 rax:\n$ir",
        )
    }

    @Test
    fun fullArgsBindAllRegisters() {
        val ir = ir(
            """
            @syscall act main -> i32 {
                val r = syscall(1, 2, 3, 4, 5, 6, 7)
                print(r)
                return 0
            }
            """
        )
        assertTrue(
            """"={rax},{rax},{rdi},{rsi},{rdx},{r10},{r8},{r9},~{rcx},~{r11},~{memory}"""" in ir,
            "六实参应绑满寄存器:\n$ir",
        )
    }

    @Test
    fun getpidRunsEndToEnd() {
        val out = LlvmTestSupport.jitRun(
            """
            @syscall act main -> i32 {
                val pid = syscall(39)
                print(pid >= 1)
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        assertEquals("1\n", out)
    }

    @Test
    fun u64VariableArgAccepted() {
        val out = LlvmTestSupport.jitRun(
            """
            @syscall act main -> i32 {
                val nr: u64 = 39
                print(syscall(nr) >= 1)
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        assertEquals("1\n", out)
    }

    // ---- 能力门 ----

    @Test
    fun missingGrantRejected() {
        rejects(
            """
            act main -> i32 {
                print(syscall(39))
                return 0
            }
            """,
            "属于 @syscall 能力域",
        )
    }

    @Test
    fun lambdaInheritsGrant() {
        val out = LlvmTestSupport.jitRun(
            """
            @syscall act main -> i32 {
                val f = lambda { -> syscall(39) }
                print(f() >= 1)
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        assertEquals("1\n", out)
    }

    @Test
    fun lambdaInPlainFunNeedsOwnGrant() {
        rejects(
            """
            act main -> i32 {
                val f = lambda { -> syscall(39) }
                return 0
            }
            """,
            "属于 @syscall 能力域",
        )
    }

    @Test
    fun lambdaSelfGrant() {
        val out = LlvmTestSupport.jitRun(
            """
            act main -> i32 {
                val f = lambda @syscall { -> syscall(39) }
                print(f() >= 1)
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        assertEquals("1\n", out)
    }

    @Test
    fun blockGrantCoversDecls() {
        val out = LlvmTestSupport.jitRun(
            """
            @syscall {
                act get_pid() -> u64 { return syscall(39) }
            }
            act main -> i32 {
                print(get_pid() >= 1)
                return 0
            }
            """.trimIndent(),
            "test.lm",
        )
        assertEquals("1\n", out)
    }

    // ---- 诊断 ----

    @Test
    fun zeroArgsRejected() {
        rejects(
            """
            @syscall act main -> i32 {
                print(syscall())
                return 0
            }
            """,
            "syscall 期望 1~7 个参数",
        )
    }

    @Test
    fun eightArgsRejected() {
        rejects(
            """
            @syscall act main -> i32 {
                print(syscall(1, 2, 3, 4, 5, 6, 7, 8))
                return 0
            }
            """,
            "syscall 期望 1~7 个参数",
        )
    }

    @Test
    fun nonU64ArgRejected() {
        rejects(
            """
            @syscall act main -> i32 {
                print(syscall(39, "x"))
                return 0
            }
            """,
            "类型不匹配",
        )
    }

    @Test
    fun syscallOnFfiRejected() {
        rejects(
            """
            @syscall ffi fun foo(x: i32) -> i32
            act main -> i32 { return 0 }
            """,
            "@syscall 只对 lumos 函数有意义",
        )
    }
}
