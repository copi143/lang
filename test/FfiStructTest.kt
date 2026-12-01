package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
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
        typedef struct { float a; float b; } F2;
        float f2_sum(F2 s) { return s.a + s.b; }
        typedef struct { int64_t i; double d; } Mix;
        double mix_d(Mix m) { return m.d; }
        Mix mix_make(int64_t i, double d) { Mix r = {i, d}; return r; }
        typedef struct { uint8_t f; int32_t n; } Bs;
        int32_t bs_get(Bs b) { return b.f * 100 + b.n; }
        typedef struct { int64_t a; int64_t b; } P2;
        int64_t p2_sum4(P2 x, P2 y, P2 z, P2 w) { return x.a+x.b+y.a+y.b+z.a+z.b+w.a+w.b; }
        typedef struct { int32_t x; } Inner;
        typedef struct { int32_t a; Inner in; int32_t b; } Outer;
        int32_t outer_sum(Outer o) { return o.a + o.in.x + o.b; }
        typedef struct { int8_t a; int8_t b; int8_t c; int64_t d; } Pad;
        int64_t pad_get(Pad p) { return p.d * 1000 + p.a * 100 + p.b * 10 + p.c; }
        typedef struct { int64_t v; } Q;
        int64_t pad_then_q(Pad p, Q q) { return p.d * 10000 + q.v; }
        typedef struct { int32_t i; float f; } IF;
        int32_t if_get(IF s) { return s.i * 10 + (int)s.f; }
    """.trimIndent()

    /** 编译 lumos IR + rt.c + C 辅助并运行。 */
    private fun runWithHelper(src: String): String {
        val dir = TempDirs.create("lumos-ffi-test")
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
            ffi struct Pt {x: i32, y: i32}
            @normal ffi fun pt_sum(p: Pt) -> i32
            @normal ffi fun pt_swap(p: Pt) -> Pt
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
            struct Rec {x: i32, y: i32}
            @normal ffi fun rec_sum(r: Rec) -> i32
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
            ffi struct Triple {a: i64, b: i64, c: i64}
            @normal ffi fun triple_third(s: Triple) -> i64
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
            ffi struct Triple {a: i64, b: i64, c: i64}
            @normal ffi fun triple_make(a: i64, b: i64, c: i64) -> Triple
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
            ffi struct Pt {x: i32, y: i32}
            @normal ffi fun pt_sum(p: Pt) -> i32
            struct Holder {tag: i32, pt: Pt}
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

    @Test
    fun twoFloatChunksLoadAsInt() {
        // 两个 f32 同处一个 8 字节块:SSE 块以 i64 位模式装载(loadAsInt 路径)。
        val out = runWithHelper(
            """
            ffi struct F2 {a: f32, b: f32}
            @normal ffi fun f2_sum(s: F2) -> f32
            act main -> i32 {
                print(f2_sum(F2#{ a: 1.5'f32, b: 2.25'f32 }))
                print(f2_sum(F2#{ a: 0.0'f32, b: 0.0'f32 }))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("3.75\n0\n", out)
    }

    @Test
    fun mixedIntFloatChunksAndRegisterReturn() {
        // {i64, f64}:INTEGER+SSE 双块;16 字节返回走双块寄存器返回(非 sret)。
        val out = runWithHelper(
            """
            ffi struct Mix {i: i64, d: f64}
            @normal ffi fun mix_d(m: Mix) -> f64
            @normal ffi fun mix_make(i: i64, d: f64) -> Mix
            act main -> i32 {
                print(mix_d(Mix#{ i: 7, d: 2.5 }))
                val m = mix_make(41, 0.5)
                print(m.i)
                print(m.d)
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("2.5\n41\n0.5\n", out)
    }

    @Test
    fun boolFieldInFfiStruct() {
        // bool 叶子:1 字节 i8 截断装载;与后随 i32 的自然对齐 padding。
        val out = runWithHelper(
            """
            ffi struct Bs {f: bool, n: i32}
            @normal ffi fun bs_get(b: Bs) -> i32
            act main -> i32 {
                print(bs_get(Bs#{ f: true, n: 7 }))
                print(bs_get(Bs#{ f: false, n: 7 }))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("107\n7\n", out)
    }

    @Test
    fun registerExhaustionFallsBackToByval() {
        // 4 个 16 字节结构 = 8 个 INTEGER 块 > 6 个整数寄存器:超出部分走 MEMORY。
        val out = runWithHelper(
            """
            ffi struct P2 {a: i64, b: i64}
            @normal ffi fun p2_sum4(x: P2, y: P2, z: P2, w: P2) -> i64
            act main -> i32 {
                print(p2_sum4(P2#{ a: 1, b: 2 }, P2#{ a: 4, b: 8 }, P2#{ a: 16, b: 32 }, P2#{ a: 64, b: 128 }))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("255\n", out)
    }

    @Test
    fun nestedFfiStructLeaves() {
        // 嵌套 ffi struct:叶子递归展开;12 字节跨两个块的偏移。
        val out = runWithHelper(
            """
            ffi struct Inner {x: i32}
            ffi struct Outer {a: i32, inner: Inner, b: i32}
            @normal ffi fun outer_sum(o: Outer) -> i32
            act main -> i32 {
                print(outer_sum(Outer#{ a: 1, inner: Inner#{ x: 10 }, b: 100 }))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("111\n", out)
    }

    @Test
    fun mixedIntFloatInSameChunkIsIntegerClass() {
        // {i32, f32} 同处一个 8 字节块:SysV 规则混合块归 INTEGER 类(进通用寄存器);
        // 误判为 SSE 会把值放进 XMM,C 从 GPR 读到垃圾。
        val out = runWithHelper(
            """
            ffi struct IF {i: i32, f: f32}
            @normal ffi fun if_get(s: IF) -> i32
            act main -> i32 {
                print(if_get(IF#{ i: 3, f: 2.5'f32 }))
                print(if_get(IF#{ i: 0 - 1, f: 0.0'f32 }))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("32\n-10\n", out)
    }

    @Test
    fun paddingChangesChunkClassification() {
        // {i8, i8, i8, i64}:C 布局 i64 落在偏移 8(填充 5 字节),结构 16 字节两块,
        // i64 进第二个整数寄存器;丢失字段对齐会把整体压成 7 字节单块,d 读到错误寄存器。
        val out = runWithHelper(
            """
            ffi struct Pad {a: i8, b: i8, c: i8, d: i64}
            @normal ffi fun pad_get(p: Pad) -> i64
            act main -> i32 {
                print(pad_get(Pad#{ a: 1, b: 2, c: 3, d: 4 }))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("4123\n", out)
    }

    @Test
    fun paddedStructFollowedByAnotherArg() {
        // 填充结构后还有聚合实参:宽度虚报会让 LLVM 合法化多占寄存器,
        // 后续实参整体错位(回归:字段对齐丢失时 q 读到 Pad 的尾字节)。
        val out = runWithHelper(
            """
            ffi struct Pad {a: i8, b: i8, c: i8, d: i64}
            ffi struct Q {v: i64}
            @normal ffi fun pad_then_q(p: Pad, q: Q) -> i64
            act main -> i32 {
                print(pad_then_q(Pad#{ a: 1, b: 2, c: 3, d: 4 }, Q#{ v: 7 }))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("40007\n", out)
    }

    @Test
    fun ffiStructFieldReadAndWriteThroughValue() {
        // 物化值的字段读/写:lvalueSemaType 的 FfiStruct 分派。
        val out = runWithHelper(
            """
            ffi struct Mix {i: i64, d: f64}
            @normal ffi fun mix_make(i: i64, d: f64) -> Mix
            act main -> i32 {
                var m = mix_make(1, 1.5)
                print(m.i)
                m.i = 9
                print(m.i)
                print(m.d)
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("1\n9\n1.5\n", out)
    }
}
