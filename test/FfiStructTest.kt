package lumos

import lumos.entry.Compiler
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * ffi struct 端到端:真实 C 辅助函数按 SysV ABI 收发结构——
 * 与 clang 编译的 C 代码互操作即 ABI 兼容的最终判据。
 */
class FfiStructTest {
    /** C 辅助:结构传参/返回各形态(寄存器块、byval、sret)。 */
    private val helperC = """
        #include <stdint.h>
        typedef struct { int32_t x; int32_t y; } Pt;
        typedef struct { int64_t a; int64_t b; int64_t c; } Triple;
        int32_t pt_sum(Pt p) { return p.x + p.y; }
        Pt pt_swap(Pt p) { Pt r; r.x = p.y; r.y = p.x; return r; }
        int64_t triple_third(Triple s) { return s.c; }
        Triple triple_make(int64_t a, int64_t b, int64_t c) { Triple r = {a, b, c}; return r; }
        int32_t rec_sum(Pt p) { return p.x * 10 + p.y; }
    """.trimIndent()

    /** 编译 lumos IR + rt.c + C 辅助并运行。 */
    private fun runWithHelper(src: String): String {
        val dir = Files.createTempDirectory("lumos-ffi-test")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            irFile.toFile().writeText(Compiler().emitLlvmWithBuiltins(src, "test.lm"))
            val rt = dir.resolve("rt.c")
            rt.toFile().writeText(Compiler::class.java.getResource("/runtime/rt.c")!!.readText())
            val helper = dir.resolve("helper.c")
            helper.toFile().writeText(helperC)
            val clang = ProcessBuilder(
                "clang", "-std=c11", "-O0", "-Wno-override-module",
                "-o", bin.toString(), irFile.toString(), rt.toString(), helper.toString(),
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
    fun ffiStructByValueRoundTrip() {
        // ≤16 字节结构:单 INTEGER 块按 C ABI 进寄存器;C 返回结构物化回 lumos 值。
        val out = runWithHelper(
            """
            ffi struct Pt { x: i32 y: i32 }
            ffi fun pt_sum(p: Pt) -> i32
            ffi fun pt_swap(p: Pt) -> Pt
            act main -> i32 {
                val p = Pt#{ x: 10, y: 32 }
                print(pt_sum(p))
                val q = pt_swap(p)
                print(q.x)
                print(q.y)
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("42\n32\n10\n", out)
    }

    @Test
    fun normalStructImplicitViewCrossesFfi() {
        // 普通 struct 经隐式 ffi 视图跨边界(字段纯 C 宽度,视图自动生成);
        // C 侧按 x*10+y 计算以验证字段顺序与值,变异后重调验证写回。
        val out = runWithHelper(
            """
            struct Rec { x: i32 y: i32 }
            ffi fun rec_sum(r: Rec) -> i32
            act main -> i32 {
                var r = Rec#{ x: 3, y: 4 }
                print(rec_sum(r))
                r.x = 30
                print(rec_sum(r))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("34\n304\n", out)
    }

    @Test
    fun byvalStructOver16Bytes() {
        // >16 字节结构走 byval 内存传递(SysV MEMORY 类)。
        val out = runWithHelper(
            """
            ffi struct Triple { a: i64 b: i64 c: i64 }
            ffi fun triple_third(s: Triple) -> i64
            act main -> i32 {
                val t = Triple#{ a: 100, b: 200, c: 300 }
                print(triple_third(t))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("300\n", out)
    }

    @Test
    fun sretReturnOver16Bytes() {
        // C 返回 >16 字节结构走 sret,物化回 lumos 值。
        val out = runWithHelper(
            """
            ffi struct Triple { a: i64 b: i64 c: i64 }
            ffi fun triple_make(a: i64, b: i64, c: i64) -> Triple
            act main -> i32 {
                val t = triple_make(11, 22, 33)
                print(t.a)
                print(t.b)
                print(t.c)
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("11\n22\n33\n", out)
    }

    @Test
    fun ffiStructEmbeddedInManagedStruct() {
        // ffi struct 内联进托管 struct:字段为纯 C 字节(克隆/比较/释放天然正确)。
        val out = runWithHelper(
            """
            ffi struct Pt { x: i32 y: i32 }
            ffi fun pt_sum(p: Pt) -> i32
            struct Holder { tag: i32 pt: Pt }
            act main -> i32 {
                var h = Holder#{ tag: 1, pt: Pt#{ x: 5, y: 6 } }
                print(pt_sum(h.pt))
                h.pt = Pt#{ x: 40, y: 2 }
                print(pt_sum(h.pt))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("11\n42\n", out)
    }
}
