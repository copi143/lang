package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import kotlin.test.Test

/**
 * `&[T, N]` 视图的动态界:N 是运行期值(构造位捕获/ffi 长度参数链接),
 * 构造一刻按值冻结——类型永远静态,界是运行期元数据,瘦/胖指针是实现选择。
 *
 * 规则:
 * - 构造门禁:`addr bitcast &[T, size]` 捕获 i32 绑定当前值,负界运行期 trap;
 * - 越界分担:可证明越界(下标与界同源且不可变)编译期点名,其余 rt_ptr_slot 运行期 trap;
 * - ffi 链接:`&[T, n]` 的界与签名内 i32 长度参数同值,ABI 是瘦指针加独立参数;
 *   实参界 < 长度参数即违约(编译期可证点名,否则边界 trap);
 * - 动态界视图是值语义的非拥有句柄:不取全体 x[](界不是托管数组长度)。
 */
class DynViewTest : LumosTest() {
    /** C 辅助:静态缓冲区与 ffi 双侧契约函数。 */
    private val helperC = """
        #include <stdint.h>
        #include <stdlib.h>
        int32_t g_buf[4] = {0, 0, 0, 0};
        int32_t* test_buf(void) { return g_buf; }
        int32_t g_seq[8] = {1, 2, 3, 4, 5, 6, 7, 8};
        int32_t* take_buf(int32_t n) { return g_seq; }
        void fill_buf(int32_t* buf, int32_t n, int32_t v) {
            for (int32_t i = 0; i < n; i++) buf[i] = v;
        }
        unsigned char g_bytes[4] = {10, 20, 30, 40};
        unsigned char* bytes_buf(void) { return g_bytes; }
        void* my_alloc(int32_t size) { return malloc((size_t)size); }
        void my_free(void* p, int32_t n) { (void)n; free(p); }
        void my_free_bare(void* p) { free(p); }
        int32_t sum_buf(unsigned char* buf, int32_t n) {
            int32_t s = 0;
            for (int32_t i = 0; i < n; i++) s += buf[i];
            return s;
        }
    """.trimIndent()

    /** 编译 + clang 链接 + 运行(helper.c 提供 C 侧),返回 stdout(失败则 check)。 */
    private fun runWithHelper(src: String, expectFail: Boolean = false): String {
        val dir = TempDirs.create("lumos-dynview-test")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            irFile.toFile().writeText(Compiler().emitLlvm(src, "test.lm"))
            val rt = LlvmTestSupport.writeRtSources(dir)
            val helper = dir.resolve("helper.c")
            helper.toFile().writeText(helperC)
            val clang = ProcessBuilder(
                // clang 驱动接受混合输入:编译 .ll/rt.c/helper.c 并链接对象级 .lm 内置运行时。
                listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                    "-I", dir.toString(), "-o", bin.toString(), irFile.toString(), helper.toString()) + rt.map { it.toString() } +
                    LlvmTestSupport.builtinObjects.map { it.toString() },
            ).redirectErrorStream(true).start()
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            if (!expectFail) check(process.waitFor() == 0) { "run failed:\n$out" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun dynViewReadWriteInBounds() {
        val out = runWithHelper(
            """
            @rawmem ffi fun test_buf() -> Addr[i32]
            @rawmem act main -> i32 {
                val size: i32 = 4
                val q = test_buf() bitcast &[i32, size]
                q[0] = 10
                q[1] = 20
                q[2] = q[0] + q[1]
                print(q[2])
                q[3] += 5
                print(q[3])
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("30\n5\n", out)
    }

    @Test
    fun dynViewProvableOobRejected() = this run """
        @rawmem ffi fun test_buf() -> Addr[i32]
        @rawmem act main -> i32 {
            val size: i32 = 4
            val q = test_buf() bitcast &[i32, size]
            print(q[size])
            return 0
        }
    """ compile "必然越界"

    @Test
    fun dynViewProvableOobRejectedWrite() = this run """
        @rawmem ffi fun test_buf() -> Addr[i32]
        @rawmem act main -> i32 {
            val size: i32 = 4
            val q = test_buf() bitcast &[i32, size]
            q[size] = 1
            return 0
        }
    """ compile "必然越界"

    @Test
    fun dynViewRuntimeOobTraps() {
        val out = runWithHelper(
            """
            @rawmem ffi fun test_buf() -> Addr[i32]
            @rawmem act main -> i32 {
                val size: i32 = 4
                val q = test_buf() bitcast &[i32, size]
                val i: i32 = 7
                print(q[i])
                return 0
            }
            """.trimIndent(),
            expectFail = true,
        )
        kotlin.test.assertTrue(out.contains("rt: index out of bounds"), out)
    }

    @Test
    fun dynViewNegativeBoundTraps() {
        val out = runWithHelper(
            """
            @rawmem ffi fun test_buf() -> Addr[i32]
            @rawmem act main -> i32 {
                val size: i32 = -1
                val q = test_buf() bitcast &[i32, size]
                return 0
            }
            """.trimIndent(),
            expectFail = true,
        )
        kotlin.test.assertTrue(out.contains("rt: negative view bound"), out)
    }

    @Test
    fun dynViewWholeReadRejected() = this run """
        @rawmem ffi fun test_buf() -> Addr[i32]
        @rawmem act main -> i32 {
            val size: i32 = 4
            val q = test_buf() bitcast &[i32, size]
            val whole = q[]
            return 0
        }
    """ compile "暂不支持取全体"

    @Test
    fun dynViewBoundMustBeI32() = this run """
        @rawmem ffi fun test_buf() -> Addr[i32]
        @rawmem act main -> i32 {
            val size: i64 = 4
            val q = test_buf() bitcast &[i32, size]
            return 0
        }
    """ compile "必须是 i32"

    @Test
    fun dynViewBareArrayRejected() = this run """
        @rawmem ffi fun test_buf() -> Addr[i32]
        @rawmem act main -> i32 {
            val size: i32 = 4
            val a = test_buf() bitcast [i32, size]
            return 0
        }
    """ compile "动态界只合法于"

    @Test
    fun dynViewDefConstIsStaticBound() {
        // 顶层 val 整数常量作静态界:与字面量同通道(编译期常量折叠)。
        val out = runWithHelper(
            """
            val N: i32 = 4
            @rawmem ffi fun test_buf() -> Addr[i32]
            @rawmem act main -> i32 {
                val q = test_buf() bitcast &[i32, N]
                q[0] = 5
                print(q[0])
                val whole: [i32, 4] = q[]
                print(len(whole))
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("5\n4\n", out)
    }

    @Test
    fun ffiDynViewParamFits() {
        val out = runWithHelper(
            """
            @rawmem ffi fun test_buf() -> Addr[i32]
            @normal ffi act fill_buf(buf: &[i32, n], n: i32, v: i32)
            @rawmem act main -> i32 {
                val q = test_buf() bitcast &[i32, 4]
                fill_buf(q, 3, 7)
                print(q[0])
                print(q[2])
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("7\n7\n", out)
    }

    @Test
    fun ffiDynViewParamProvableViolationRejected() = this run """
        @rawmem ffi fun test_buf() -> Addr[i32]
        @normal ffi act fill_buf(buf: &[i32, n], n: i32, v: i32)
        @rawmem act main -> i32 {
            val q = test_buf() bitcast &[i32, 4]
            fill_buf(q, 5, 7)
            return 0
        }
    """ compile "界 4 小于长度参数"

    @Test
    fun ffiDynViewParamRuntimeViolationTraps() {
        val out = runWithHelper(
            """
            @rawmem ffi fun test_buf() -> Addr[i32]
            @normal ffi act fill_buf(buf: &[i32, n], n: i32, v: i32)
            @rawmem act main -> i32 {
                val q = test_buf() bitcast &[i32, 4]
                val n: i32 = 5
                fill_buf(q, n, 7)
                return 0
            }
            """.trimIndent(),
            expectFail = true,
        )
        kotlin.test.assertTrue(out.contains("rt: ffi view bound shorter than length parameter"), out)
    }

    @Test
    fun ffiDynViewReturnConstructs() {
        val out = runWithHelper(
            """
            @normal ffi act take_buf(n: i32) -> &[i32, n]
            @rawmem act main -> i32 {
                val v = take_buf(4)
                print(v[0])
                print(v[3])
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("1\n4\n", out)
    }

    @Test
    fun ffiDynViewReturnNegativeTraps() {
        val out = runWithHelper(
            """
            @normal ffi act take_buf(n: i32) -> &[i32, n]
            act main -> i32 {
                val n: i32 = -2
                val v = take_buf(n)
                return 0
            }
            """.trimIndent(),
            expectFail = true,
        )
        kotlin.test.assertTrue(out.contains("rt: negative view bound"), out)
    }

    @Test
    fun ffiDynViewLengthParamMustBeI32() = this run """
        @normal ffi act fill_buf(buf: &[i32, n], n: i64, v: i32)
        act main -> i32 { return 0 }
    """ compile "必须是 i32"

    /** `Addr[[T, n]]` 程序员管理地址(承诺光谱的无担保极):与视图同一胖表示。 */
    @Test
    fun addrDynViewLifecycle() {
        val out = runWithHelper(
            """
            @rawmem ffi fun my_alloc(size: i32) -> Addr[[u8, size]]
            @rawmem ffi act my_free(p: Addr[[u8, n]], n: i32)
            @rawmem act main -> i32 {
                val size: i32 = 4
                val p = my_alloc(size)
                val q = p bitcast &[u8, size]
                q[0] = 65'u8
                q[1] = 66'u8
                print(q[0])
                print(q[1])
                val back = q bitcast Addr[[u8, size]]
                my_free(back, size)
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("65\n66\n", out)
    }

    @Test
    fun addrDynViewDowngradeToBareAddr() {
        val out = runWithHelper(
            """
            @rawmem ffi fun my_alloc(size: i32) -> Addr[[u8, size]]
            @rawmem ffi act my_free_bare(p: Addr[u8])
            @rawmem act main -> i32 {
                val size: i32 = 2
                val p = my_alloc(size)
                val q = p bitcast &[u8, size]
                q[0] = 7'u8
                print(q[0])
                val bare = q bitcast Addr[u8]
                my_free_bare(bare)
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("7\n", out)
    }

    @Test
    fun addrDynViewParamAbi() {
        val out = runWithHelper(
            """
            @rawmem ffi fun my_alloc(size: i32) -> Addr[[u8, size]]
            @rawmem ffi act sum_buf(buf: Addr[[u8, n]], n: i32) -> i32
            @rawmem ffi act my_free(p: Addr[[u8, n]], n: i32)
            @rawmem act main -> i32 {
                val size: i32 = 4
                val p = my_alloc(size)
                val q = p bitcast &[u8, size]
                q[0] = 1'u8
                q[1] = 2'u8
                q[2] = 3'u8
                q[3] = 4'u8
                val back = q bitcast Addr[[u8, size]]
                print(sum_buf(back, 3))
                my_free(back, size)
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("6\n", out)
    }

    @Test
    fun addrDynViewStaticBound() {
        val out = runWithHelper(
            """
            @rawmem ffi fun bytes_buf() -> Addr[u8]
            @rawmem act main -> i32 {
                val p = bytes_buf() bitcast Addr[[u8, 4]]
                val q = p bitcast &[u8, 4]
                print(q[0])
                print(q[3])
                return 0
            }
            """.trimIndent(),
        )
        kotlin.test.assertEquals("10\n40\n", out)
    }

    @Test
    fun addrDynViewProvableViolationRejected() = this run """
        @rawmem ffi fun bytes_buf() -> Addr[u8]
        @rawmem ffi act sum_buf(buf: Addr[[u8, n]], n: i32) -> i32
        @rawmem act main -> i32 {
            val p = bytes_buf() bitcast Addr[[u8, 4]]
            print(sum_buf(p, 5))
            return 0
        }
    """ compile "界 4 小于长度参数"

    @Test
    fun addrDynViewNegativeBoundTraps() {
        val out = runWithHelper(
            """
            @rawmem ffi fun bytes_buf() -> Addr[u8]
            @rawmem act main -> i32 {
                val size: i32 = -1
                val p = bytes_buf() bitcast Addr[[u8, size]]
                return 0
            }
            """.trimIndent(),
            expectFail = true,
        )
        kotlin.test.assertTrue(out.contains("rt: negative view bound"), out)
    }

    @Test
    fun addrDynViewMisplacedRejected() = this run """
        @rawmem ffi fun bytes_buf() -> Addr[u8]
        @rawmem act main -> i32 {
            val size: i32 = 4
            val a = bytes_buf() bitcast [u8, size]
            return 0
        }
    """ compile "动态界只合法于"

    @Test
    fun addrDynViewLaneMismatchRejected() = this run """
        @rawmem ffi fun bytes_buf() -> Addr[u8]
        @rawmem ffi act sum_buf(buf: Addr[[u8, n]], n: i32) -> i32
        @rawmem act main -> i32 {
            val size: i32 = 4
            val q = bytes_buf() bitcast &[u8, size]
            print(sum_buf(q, 2))
            return 0
        }
    """ compile "类型不匹配"
}
