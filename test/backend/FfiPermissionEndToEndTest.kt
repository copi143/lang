package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * FFI 指针权限(阶段 2)端到端:权限是静态签名契约,不改变代码生成——
 * 带 @readable/@writable/@notAlias 的 ffi 声明照常编译链接运行,行为一致。
 */
class FfiPermissionEndToEndTest {
    /** C 辅助:读/写指针参数,验证权限注解不影响 ABI 与行为。 */
    private val helperC = """
        #include <stdint.h>
        int32_t buf_read(const int32_t* p, int32_t n) {
            int32_t s = 0;
            for (int32_t i = 0; i < n; i++) s += p[i];
            return s;
        }
        int32_t buf_write(int32_t* p, int32_t n) {
            for (int32_t i = 0; i < n; i++) p[i] = p[i] * 2;
            return n;
        }
        int32_t buf_sum2(const int32_t* p, const int32_t* q, int32_t n) {
            int32_t s = 0;
            for (int32_t i = 0; i < n; i++) s += p[i] + q[i];
            return s;
        }
    """.trimIndent()

    private fun runWithHelper(src: String): String {
        val dir = TempDirs.create("lumos-ffi-perm-test")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            irFile.toFile().writeText(Compiler().emitLlvm(src, "test.lm"))
            val rt = LlvmTestSupport.writeRtSources(dir)
            val helper = dir.resolve("helper.c")
            helper.toFile().writeText(helperC)
            val clang = ProcessBuilder(
                listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                    "-I", dir.toString(), "-o", bin.toString(), irFile.toString(), helper.toString()) + rt.map { it.toString() } +
                    LlvmTestSupport.builtinObjects.map { it.toString() },
            ).redirectErrorStream(true).start()
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            val code = process.waitFor()
            check(code == 0) { "program failed (exit $code):\n$out\n${irFile.toFile().readText()}" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun readablePermissionRuns() {
        val out = runWithHelper(
            """
            @normal ffi fun buf_read(@readable p: &[i32, 4], n: i32) -> i32
            @rawmem act main -> i32 {
                val buf = view(#[10, 20, 30, 40], 4)
                print(buf_read(buf, 4))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("100\n", out)
    }

    @Test
    fun writablePermissionRuns() {
        val out = runWithHelper(
            """
            @normal ffi fun buf_write(@writable p: &[i32, 4], n: i32) -> i32
            @rawmem act main -> i32 {
                var buf = view(#[10, 20, 30, 40], 4)
                print(buf_write(buf, 4))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("4\n", out)
    }

    @Test
    fun notAliasPermissionRuns() {
        val out = runWithHelper(
            """
            @normal ffi fun buf_sum2(@notAlias p: &[i32, 4], q: &[i32, 4], n: i32) -> i32
            @rawmem act main -> i32 {
                val a = view(#[1, 2, 3, 4], 4)
                val b = view(#[10, 20, 30, 40], 4)
                print(buf_sum2(a, b, 4))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("110\n", out)
    }
}
