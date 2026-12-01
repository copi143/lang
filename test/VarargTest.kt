package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import kotlin.test.Test

/**
 * ffi vararg(仅 ffi 声明;语言内函数元数恒定):
 * - `...: T` 同型尾参:0..n 个,全部 T(expect 精确匹配;字面量经期望物化)
 * - 裸 `...`:尾实参须已是 C 默认实参提升后形态(i32/u32/i64/u64/f64/指针),
 *   字面量物化 i32;窄型/bool/char/字符串/对象点名拒绝
 * - vararg ffi 函数只能直接调用(不能作为函数值)
 * - 逃逸纪律照常;printf 族因 libc 保留符号需经自定义包装名
 */
class VarargTest : LumosTest() {
    /** C 辅助:stdarg 读取(真实 C ABI 的最终判据)。 */
    private val helperC = """
        #include <stdarg.h>
        #include <stdint.h>
        int64_t sum_i64(int32_t count, ...) {
            va_list ap; va_start(ap, count);
            int64_t s = 0;
            for (int32_t i = 0; i < count; i++) s += va_arg(ap, int64_t);
            va_end(ap);
            return s;
        }
        int32_t mixed(int32_t flag, ...) {
            va_list ap; va_start(ap, flag);
            int32_t d = va_arg(ap, int32_t);
            double f = va_arg(ap, double);
            va_end(ap);
            return d + (int32_t)f;
        }
    """.trimIndent()

    private fun runWithHelper(src: String): String {
        val dir = TempDirs.create("lumos-va-test")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            irFile.toFile().writeText(Compiler().emitLlvm(src, "test.lm"))
            val rt = dir.resolve("rt.c")
            rt.toFile().writeText(Compiler::class.java.getResource("/runtime/rt.c")!!.readText())
            val helper = dir.resolve("helper.c")
            helper.toFile().writeText(helperC)
            val clang = ProcessBuilder(
                // clang 驱动接受混合输入:编译 .ll/rt.c/helper.c 并链接对象级 .lm 内置运行时。
                listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                    "-o", bin.toString(), irFile.toString(), rt.toString(), helper.toString()) +
                    LlvmTestSupport.builtinObjects.map { it.toString() },
            ).redirectErrorStream(true).start()
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            check(process.waitFor() == 0) { "run failed:\n$out" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun typedTailSums() {
        val out = runWithHelper(
            """
            @normal ffi act sum_i64(count: i32, ...: i64) -> i64
            act main() -> i32 {
                print(sum_i64(3, 10'i64, 20'i64, 30'i64))
                print(sum_i64(0))
                print(sum_i64(2, 5'i64, 6'i64))
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("60\n0\n11\n", out)
    }

    @Test
    fun bareTailMixedArgs() {
        // 裸 vararg:异构实参(字面量物化 i32;浮点字面量即 f64)。
        val out = runWithHelper(
            """
            @normal ffi act mixed(flag: i32, ...) -> i32
            act main() -> i32 {
                print(mixed(0, 5, 2.5))
                print(mixed(0, 100, -50.75))
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("7\n50\n", out)
    }

    @Test
    fun typedTailRejectsMismatch() = this run """
        @normal ffi act sum_i64(count: i32, ...: i64) -> i64
        act main() -> i32 {
            val n: i8 = 3
            print(sum_i64(1, n))
            return 0
        }
    """ compile "类型不匹配"

    @Test
    fun bareTailRejectsNarrowAndObjects() {
        this run """
            @normal ffi act mixed(flag: i32, ...) -> i32
            act main() -> i32 {
                val n: i8 = 3
                print(mixed(0, n))
                return 0
            }
        """ compile "裸 vararg 尾实参须为"
        this run """
            @normal ffi act mixed(flag: i32, ...) -> i32
            act main() -> i32 {
                print(mixed(0, "str"))
                return 0
            }
        """ compile "字符串/对象不可直传"
    }

    @Test
    fun nonFfiVariadicRejected() = this run """
        fun f(a: i32, ...) -> i32 { return a }
        act main() -> i32 { return 0 }
    """ compile "vararg 尾位只在 ffi 声明中合法"

    @Test
    fun tooFewArgsRejected() = this run """
        @normal ffi act sum_i64(count: i32, ...: i64) -> i64
        act main() -> i32 {
            print(sum_i64())
            return 0
        }
    """ compile "期望至少"
}
