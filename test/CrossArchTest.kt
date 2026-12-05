package lumos

import lumos.core.lowering.CoreToLow
import lumos.entry.Compiler
import lumos.entry.Manifest
import lumos.low.LowCheck
import lumos.low.LowToLlvm
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs
import lumos.shared.target.Arch
import lumos.shared.target.Target
import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * 跨架构编译(docs/system-programming.md §2 的首批落地子集):
 * - `arch` 声明(清单键 / `--arch` / Compiler target)决定模块三元组与 datalayout;
 * - 架构无关的 IR 发射(ffi、@section、&f、中断表)随目标走;
 * - 架构相关内建(syscall)按目标点名拒绝,其他架构变体留扩展位;
 * - 跨架构只到 IR/对象,二进制链接依赖宿主工具链,点名拒绝。
 */
class CrossArchTest : LumosTest() {
    private val arm64 = Target.byKey("arm64")!!
    private val amd64 = Target.byKey("amd64")!!

    private fun ir(src: String, target: Target): String =
        Compiler(target = target).emitLlvm(src.trimIndent(), "test.lm")

    // ---- 目标声明与 IR 发射 ----

    @Test
    fun arm64TripleAndDataLayout() {
        val ir = ir("act main -> i32 { return 0 }", arm64)
        assertTrue("target triple = \"aarch64-unknown-linux-gnu\"" in ir, "三元组:\n$ir")
        // aarch64 的 datalayout 与 x86_64 不同(行内可直接读出目标)。
        val layout = ir.lineSequence().first { it.startsWith("target datalayout") }
        assertTrue("n32:64-S128" in layout, "aarch64 datalayout:$layout")
    }

    @Test
    fun explicitHostArchKeepsHostBehavior() {
        // 显式 --arch amd64 与缺省宿主同物(登记表规范三元组)。
        val ir = ir("act main -> i32 { return 0 }", amd64)
        assertTrue("target triple = \"x86_64-unknown-linux-gnu\"" in ir, "三元组:\n$ir")
    }

    @Test
    fun archIndependentFeaturesFollowTarget() {
        // ffi/@section/&f/中断表是架构无关面:同一源码在 arm64 下照常成形。
        val ir = ir(
            """
            @normal ffi act reset_handler() { return }
            @normal ffi act timer_handler() { return }
            @section(".vectors", sealed = true) ffi val Vectors: [2]Addr[act()] = #[&reset_handler, &timer_handler]
            act main -> i32 { return 0 }
            """,
            arm64,
        )
        assertTrue("target triple = \"aarch64-unknown-linux-gnu\"" in ir, "三元组:\n$ir")
        assertTrue(
            "@Vectors = constant [2 x ptr] [ptr @reset_handler, ptr @timer_handler], section \".vectors\"" in ir,
            "中断表:\n$ir",
        )
    }

    @Test
    fun arm64ObjectEmission() {
        // 对象发射经 LLVM TargetMachine:AArch64 后端已初始化,交叉对象可产。
        val src = "act main -> i32 { return 40 + 2 }"
        val low = CoreToLow().lower(Compiler(target = arm64).lowerToCore(src, "test.lm"))
        LowCheck(low).check()
        val obj = Files.createTempFile("lumos-arm64", ".o")
        try {
            LowToLlvm(low, target = arm64).emitObject(obj, 0)
            assertTrue(Files.size(obj) > 0, "对象文件为空")
        } finally {
            Files.deleteIfExists(obj)
        }
    }

    // ---- 架构相关内建的点名拒绝 ----

    @Test
    fun syscallRejectedOnArm64() {
        val e = assertFailsWith<CompileError> {
            ir(
                """
                @syscall act main -> i32 {
                    val r = syscall(1, 0, 0, 0)
                    return 0
                }
                """,
                arm64,
            )
        }
        assertTrue(
            e.diagnostics.any { "只支持 amd64 目标" in it.message },
            "诊断应点名架构,实际:${e.diagnostics.map { it.message }}",
        )
    }

    @Test
    fun syscallOkOnExplicitAmd64() {
        val ir = ir(
            """
            @syscall act main -> i32 {
                val r = syscall(1, 0, 0, 0)
                return 0
            }
            """,
            amd64,
        )
        assertTrue("""asm sideeffect "syscall"""" in ir, "x86_64 inline asm:\n$ir")
    }

    // ---- 登记校验 ----

    @Test
    fun unregisteredArchKeyRejected() {
        assertNull(Target.byKey("riscv64"))
        assertEquals("未登记的 arch「riscv64」;已登记:amd64、arm64", Target.unregisteredMessage("riscv64"))
        assertEquals(listOf("amd64", "arm64"), Arch.registered)
    }

    @Test
    fun manifestArchKey() {
        val m = loadManifest(
            """
            src = "main.lm"
            arch = "arm64"
            """,
        )
        assertEquals("arm64", m.arch)
    }

    @Test
    fun manifestArchUnregisteredRejected() {
        loadManifestErr(
            """
            src = "main.lm"
            arch = "riscv64"
            """,
            "未登记的 arch「riscv64」",
        )
    }

    @Test
    fun manifestEnvKeyRejected() {
        loadManifestErr(
            """
            src = "main.lm"
            env = "linux+glibc"
            """,
            "env 键未实施",
        )
    }

    // ---- 跨架构二进制拒绝 ----

    @Test
    fun crossBinaryRejected() {
        val e = assertFailsWith<CompileError> {
            Compiler(target = arm64).compileToBinary(
                java.nio.file.Path.of("dummy.lm"),
                java.nio.file.Path.of("dummy-out"),
            )
        }
        assertTrue(
            e.diagnostics.any { "--emit-llvm" in it.message && "arm64" in it.message },
            "诊断应点名目标与出路,实际:${e.diagnostics.map { it.message }}",
        )
    }

    // ---- 清单 harness(与 ManifestTest 同形) ----

    private fun loadManifest(text: String): Manifest {
        val d = TempDirs.create("lumos-cross-arch")
        d.resolve("main.lm").writeText("act main() -> i32 { return 0 }")
        val f = d.resolve(Manifest.FILE_NAME)
        f.writeText(text.trimIndent())
        val errs = mutableListOf<String>()
        val m = Manifest.load(f, error = { errs += it })
        assertTrue(errs.isEmpty(), errs.joinToString("\n"))
        return assertNotNull(m)
    }

    private fun loadManifestErr(text: String, expect: String) {
        val d = TempDirs.create("lumos-cross-arch")
        d.resolve("main.lm").writeText("act main() -> i32 { return 0 }")
        val f = d.resolve(Manifest.FILE_NAME)
        f.writeText(text.trimIndent())
        val errs = mutableListOf<String>()
        val m = Manifest.load(f, error = { errs += it })
        assertNull(m)
        assertTrue(errs.any { expect in it }, "错误应含「$expect」,实际:$errs")
    }
}
