package lumos

import lumos.core.lowering.CoreToLow
import lumos.entry.Compiler
import lumos.project.Manifest
import lumos.low.LowCheck
import lumos.low.LowToLlvm
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs
import lumos.shared.target.Arch
import lumos.shared.target.Target
import org.junit.jupiter.api.Assumptions.assumeTrue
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
 * - 跨架构二进制经交叉工具链(clang --target + 目标 sysroot)链接,
 *   运行经 qemu 用户态模拟(缺席即跳过)。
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
            @section(".vectors", sealed = true) ffi val Vectors: [*act(), 2] = #[&reset_handler, &timer_handler]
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
        assertEquals("未登记的 arch「riscv64」;已登记:amd64、arm64、ia32、thumbv7m", Target.unregisteredMessage("riscv64"))
        assertEquals(listOf("amd64", "arm64", "ia32", "thumbv7m"), Arch.registered)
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
    fun manifestEnvKeyAcceptedAsReference() {
        // env 键受理为参照:解析存储,不诊断、不改变产物(env 轴未实施)。
        val m = loadManifest(
            """
            src = "main.lm"
            env = "linux+syscall"
            """,
        )
        assertEquals("linux+syscall", m.env)
    }

    // ---- 跨架构二进制(交叉链接 + qemu 运行) ----

    @Test
    fun crossBinaryProducesAarch64Elf() {
        // 交叉链接依赖目标 sysroot(Debian 交叉包布局):需要 /usr/aarch64-linux-gnu
        // 且其中含 include/ 头文件目录,缺席任一即跳过。
        val sysroot = java.nio.file.Path.of("/usr/aarch64-linux-gnu")
        assumeTrue(Files.isDirectory(sysroot), "需要 aarch64 交叉工具链目录")
        assumeTrue(Files.isDirectory(sysroot.resolve("include")), "需要 aarch64 目标头文件(include/)")
        val d = TempDirs.create("lumos-cross-arch")
        val src = d.resolve("main.lm")
        src.writeText("act main() -> i32 { return 0 }")
        val bin = d.resolve("out")
        Compiler(target = arm64).compileToBinary(src, bin)
        val bytes = Files.readAllBytes(bin)
        // ELF magic + e_machine(偏移 18,小端 u16):0xB7 = AArch64。
        assertEquals(0x7f, bytes[0].toInt() and 0xFF)
        assertEquals('E'.code, bytes[1].toInt())
        assertEquals(0xB7, bytes[18].toInt() and 0xFF, "e_machine 应为 AArch64(0xB7)")
        assertEquals(0x00, bytes[19].toInt() and 0xFF)
    }

    @Test
    fun arm64EndToEndViaQemu() {
        assumeTrue(LlvmTestSupport.qemuFor(Arch.Arm64) != null, "需要 qemu-aarch64 用户态模拟")
        val out = LlvmTestSupport.crossRun(
            """
            act main -> i32 {
                print(40 + 2)
                print("arm64")
                return 0
            }
            """.trimIndent(),
            arm64,
        )
        assumeTrue(out != null, "需要 qemu-aarch64 用户态模拟")
        assertEquals("42\narm64\n", out)
    }

    @Test
    fun arm64AllocatorViaQemu() {
        // lm_alloc(TLSF 池 + aarch64 裸 mmap/svc #0 包装)的运行期行为:
        // 分配密集的字符串/数组/闭包环境在 aarch64 上照常工作。
        assumeTrue(LlvmTestSupport.qemuFor(Arch.Arm64) != null, "需要 qemu-aarch64 用户态模拟")
        val out = LlvmTestSupport.crossRun(
            """
            act each(xs: [i32], f: fun(i32) -> unit) {
                var i = 0
                while i < len(xs) {
                    f(xs[i])
                    i = i + 1
                }
            }
            act main -> i32 {
                var s = ""
                for i in 0..200 {
                    s = s + "abcdefgh"
                }
                print(len(s))
                val a = array(100000)
                var acc = 0
                var i = 0
                while i < len(a) {
                    acc = acc + a[i]
                    i = i + 1
                }
                print(len(a) + acc)
                return 0
            }
            """.trimIndent(),
            arm64,
        )
        assumeTrue(out != null, "需要 qemu-aarch64 用户态模拟")
        assertEquals("1600\n100000\n", out)
    }

    @Test
    fun arm64VectorsViaQemu() {
        // 架构无关面(中断表/&f/链接期常量)在 aarch64 上的运行期行为。
        assumeTrue(LlvmTestSupport.qemuFor(Arch.Arm64) != null, "需要 qemu-aarch64 用户态模拟")
        val out = LlvmTestSupport.crossRun(
            """
            @normal ffi act h0() { return }
            @normal ffi act h1() { return }
            ffi val T: [*act(), 2] = #[&h0, &h1]
            @rawmem act main -> i32 {
                print(T[0] bitcast u64 != 0)
                print(T[0] bitcast u64 != T[1] bitcast u64)
                return 0
            }
            """.trimIndent(),
            arm64,
        )
        assumeTrue(out != null, "需要 qemu-aarch64 用户态模拟")
        assertEquals("1\n1\n", out)
    }

    // ---- 32 位目标(ia32/thumbv7m) ----

    private val ia32 = Target.byKey("ia32")!!
    private val thumbv7m = Target.byKey("thumbv7m")!!

    @Test
    fun ia32TripleAndPointerWidth() {
        val ir = ir("act main -> i32 { return 0 }", ia32)
        assertTrue("target triple = \"i686-linux-gnu\"" in ir, "三元组:\n$ir")
        val layout = ir.lineSequence().first { it.startsWith("target datalayout") }
        assertTrue("p:32:32" in layout, "ia32 datalayout 指针 32 位:$layout")
    }

    @Test
    fun ia32CrossRunViaQemu() {
        assumeTrue(LlvmTestSupport.qemuFor(Arch.Ia32) != null, "需要 qemu-i386 用户态模拟")
        val out = LlvmTestSupport.crossRun(
            """
            act main -> i32 {
                print(40 + 2)
                print("ia32")
                return 0
            }
            """.trimIndent(),
            ia32,
        )
        assumeTrue(out != null, "需要 qemu-i386 用户态模拟")
        assertEquals("42\nia32\n", out)
    }

    // 对象数组的两条定址通道必须同一槽距:字面量构造与「已证明在界」的下标走槽通道
    // (rt_set_slot_obj / rt_slot_obj),带检查的动态下标、克隆、拼接、释放遍历走对象数组通道。
    // 此前槽通道硬编码 8 字节、对象数组通道按指针宽度——64 位上相等,ia32 上构造第二个元素
    // 就写到 payload 之外,读取又按 4 字节步长取到错位数据(SIGSEGV)。同一份程序在三个架构上跑。
    @Test
    fun objectArraysUseOneSlotStrideOnEveryArch() {
        val src = """
        struct P { a: i32, b: i32 }
        fun pick(ss: [string], i: i32) -> string { return ss[i] }
        act main -> i32 {
            val ss: [string] = #["a", "bb", "ccc"]
            print(ss[1])
            print(ss[2])
            print(len(ss))
            val ps = #[P#{ a: 1, b: 2 }, P#{ a: 3, b: 4 }]
            print(ps[1].a + ps[0].b)
            var i = 0
            while i < len(ss) {
                print(pick(ss, i))
                i = i + 1
            }
            val n = concat(ss, #["d"])
            print(len(n))
            print(n[3])
            val copy = ss
            print(copy[0])
            return 0
        }
        """.trimIndent()
        val expected = "bb\nccc\n3\n5\na\nbb\nccc\n4\nd\na\n"
        assertEquals(expected, LlvmTestSupport.crossRun(src, amd64), "amd64")
        for ((target, qemu) in listOf(ia32 to "qemu-i386", arm64 to "qemu-aarch64")) {
            assumeTrue(LlvmTestSupport.qemuFor(target.arch) != null, "需要 $qemu")
            assertEquals(expected, LlvmTestSupport.crossRun(src, target), target.arch.key)
        }
    }

    @Test
    fun ia32HeapAndI64CaptureViaQemu() {
        // 32 位指针槽 + i64 捕获槽回归:env 槽是统一 8 字节(i64 store 不得
        // 溢入邻槽),lm_calloc 的 IR i64 实参经宽度钉死的 C 面接收。
        assumeTrue(LlvmTestSupport.qemuFor(Arch.Ia32) != null, "需要 qemu-i386 用户态模拟")
        val out = LlvmTestSupport.crossRun(
            """
            fun maker(n: i64) -> fun(i64) -> i64 {
                val start = n
                val step = 1000
                return lambda { *x: i64 -> start * step + x }
            }
            act main -> i32 {
                var xs = array(64)
                xs[63] = 7
                print(len(xs))
                print(xs[63])
                val f = maker(100)
                print(f(1))
                val g = maker(-7)
                print(g(3))
                return 0
            }
            """.trimIndent(),
            ia32,
        )
        assumeTrue(out != null, "需要 qemu-i386 用户态模拟")
        assertEquals("64\n7\n100001\n-6997\n", out)
    }

    /** 捕获布局全形态:同帧调用的栈闭包(i128 + 两个 i64)与堆闭包(Result 载荷所有权 + i64 + i128)。 */
    private val captureLayoutCase = """
        variant E { bad(string) }
        act f(k: i32) -> string or E {
            if k == 0 { fail E.bad("boom") }
            return "ok"
        }
        fun elen(e: E) -> i32 {
            return match e {
                E.bad(s) => len(s)
            }
        }
        fun probe(r: Result[string, E]) -> i32 {
            return match r {
                Result.ok(b) => len(b)
                Result.err(e) => elen(e)
            }
        }
        act make(k: i32, n: i64, big: i128) -> fun() -> i64 {
            val r = (f(k) as Result)
            val s = "tail"
            return lambda { -> ((probe(r) + len(s)) as i64) + n + ((big >> 100'i32) to i64) }
        }
        act main -> i32 {
            val big = 5'i128 << 100'i32
            val a = 7'i64
            val b = 11'i64
            val h = lambda { *x: i128 -> x + big + (a as i128) + (b as i128) }
            print((h(1'i128) >> 100'i32) to i64)
            val g = make(0, 3'i64, big)
            print(g())
            print(a + b)
            return 0
        }
    """

    @Test
    fun ia32CaptureLayoutViaQemu() {
        // 捕获布局回归(32 位):栈闭包块的字段按 4 字节指针排列(此前 drop 字段写到块外,
        // 同帧调用即段错误或踩坏相邻栈槽);env 是 8 字节槽栅格——Result 逐字段落槽
        // (4 字节指针各占一槽)、128 位捕获占 2 槽。
        assumeTrue(LlvmTestSupport.qemuFor(Arch.Ia32) != null, "需要 qemu-i386 用户态模拟")
        val out = LlvmTestSupport.crossRun(captureLayoutCase, ia32)
        assumeTrue(out != null, "需要 qemu-i386 用户态模拟")
        assertEquals("5\n16\n18\n", out)
    }

    @Test
    fun ia32EnvSlotAccessStaysWithinPointerAlignment() {
        // lm_calloc 在 32 位只保证 4 字节对齐:env 槽上超过指针宽度的访问显式降对齐。
        val ir = ir(captureLayoutCase, ia32)
        assertTrue(
            Regex("""store i128 %\S+, ptr %cap\d*, align 4""").containsMatchIn(ir),
            "128 位捕获写入 env 应按 align 4:\n$ir",
        )
        assertTrue(
            Regex("""load i128, ptr %env\.slot\d*, align 4""").containsMatchIn(ir),
            "128 位捕获从 env 读取应按 align 4:\n$ir",
        )
    }

    @Test
    fun ia32SyscallAllocatorViaQemu() {
        // i386 系统调用面:int 0x80 五寄存器形态 + old_mmap 单指针形态。
        assumeTrue(LlvmTestSupport.qemuFor(Arch.Ia32) != null, "需要 qemu-i386 用户态模拟")
        val out = LlvmTestSupport.crossRun(
            """
            act main -> i32 {
                var s = ""
                for i in 0..100 {
                    s = s + "xyz"
                }
                print(len(s))
                val a = array(10000)
                print(len(a))
                return 0
            }
            """.trimIndent(),
            ia32,
        )
        assumeTrue(out != null, "需要 qemu-i386 用户态模拟")
        assertEquals("300\n10000\n", out)
    }

    @Test
    fun thumbv7mTripleAndBareMetalLayout() {
        val ir = ir("act main -> i32 { return 0 }", thumbv7m)
        assertTrue("target triple = \"thumbv7m-none-eabi\"" in ir, "三元组:\n$ir")
        val layout = ir.lineSequence().first { it.startsWith("target datalayout") }
        assertTrue("p:32:32" in layout, "thumbv7m datalayout 指针 32 位:$layout")
    }

    @Test
    fun thumbv7mEndToEndViaQemuSystem() {
        // 裸机端到端:向量表/启动代码 + USART1 输出,固件 WFI 停机(无退出码),
        // 输出按超时收割(qemu-system 或 arm-none-eabi-gcc 缺席即跳过)。
        val out = LlvmTestSupport.bareMetalRun(
            """
            act main -> i32 {
                print("lumos m3")
                var a: i64 = 0
                var b: i64 = 1
                var i = 0
                while i < 10 {
                    print(a)
                    val t = a + b
                    a = b
                    b = t
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
            thumbv7m,
        )
        assumeTrue(out != null, "需要 qemu-system-arm 与 arm-none-eabi-gcc")
        val text = out ?: return
        assertTrue("lumos m3" in text, "USART1 输出:\n$text")
        assertTrue("\n0\n1\n1\n2\n3\n5\n8\n13\n21\n34\n" in text, "Fibonacci 输出:\n$text")
    }

    @Test
    fun thumbv7mHeapAndClosureViaQemuSystem() {
        // 裸机堆面:LM_ALLOC_STATIC_POOL(2KiB 静态池)喂 TLSF + 闭包 env
        // 8 字节槽。
        val out = LlvmTestSupport.bareMetalRun(
            """
            fun maker(n: i64) -> fun(i64) -> i64 {
                val start = n
                val step = 1000
                return lambda { *x: i64 -> start * step + x }
            }
            act main -> i32 {
                var m = array(8)
                var i = 0
                while i < 8 {
                    m[i] = i * i
                    i = i + 1
                }
                print(m[5])
                val f = maker(100)
                print(f(1))
                return 0
            }
            """.trimIndent(),
            thumbv7m,
        )
        assumeTrue(out != null, "需要 qemu-system-arm 与 arm-none-eabi-gcc")
        val text = out ?: return
        assertTrue("25\n100001\n" in text, "堆与闭包输出:\n$text")
    }

    @Test
    fun thumbv7mCaptureLayoutViaQemuSystem() {
        // 裸机 32 位:同帧调用的栈闭包(128 位 + i64 捕获)与带 Result 载荷的堆闭包。
        // 不做 128 位运行期移位(避免拖入 compiler-rt),不打印 f64。
        val out = LlvmTestSupport.bareMetalRun(
            """
            variant E { bad(string) }
            act f(k: i32) -> string or E {
                if k == 0 { fail E.bad("boom") }
                return "ok"
            }
            fun elen(e: E) -> i32 {
                return match e {
                    E.bad(s) => len(s)
                }
            }
            fun probe(r: Result[string, E]) -> i32 {
                return match r {
                    Result.ok(b) => len(b)
                    Result.err(e) => elen(e)
                }
            }
            act make(k: i32, n: i64, big: i128) -> fun() -> i64 {
                val r = (f(k) as Result)
                val s = "tail"
                return lambda { -> ((probe(r) + len(s)) as i64) + n + (big to i64) }
            }
            act main -> i32 {
                val big = 100000'i128
                val a = 7'i64
                val b = 11'i64
                val h = lambda { *x: i128 -> (x + big + (a as i128) + (b as i128)) to i64 }
                print(h(1'i128))
                val g = make(0, 3'i64, big)
                print(g())
                print(a + b)
                return 0
            }
            """.trimIndent(),
            thumbv7m,
        )
        assumeTrue(out != null, "需要 qemu-system-arm 与 arm-none-eabi-gcc")
        val text = out ?: return
        assertTrue("100019\n100011\n18\n" in text, "捕获布局输出:\n$text")
    }

    // ---- env 轴(登记表 + 入口通道) ----

    @Test
    fun envRegistrationMatrix() {
        // 已实施组合 → 登记表 triple;缺省 env:thumbv7m→none,其余→linux+glibc。
        assertEquals("x86_64-unknown-linux-gnu", Target.resolve("amd64", "linux+glibc") { }!!.tripleOverride)
        assertEquals("x86_64-unknown-linux-gnu", Target.resolve("amd64", "linux+syscall") { }!!.tripleOverride)
        assertEquals("x86_64-unknown-none", Target.resolve("amd64", "unknown+syscall") { }!!.tripleOverride)
        assertEquals("thumbv7m-none-eabi", Target.byKey("thumbv7m")!!.tripleOverride)
        assertEquals(lumos.shared.target.EnvSpec.NONE, Target.byKey("thumbv7m")!!.env)
        assertEquals("linux+glibc", Target.byKey("amd64")!!.env.key())

        // 未登记组合点名该 arch 已登记的 env;设计未实施与未登记区分。
        val comboErr = mutableListOf<String>()
        Target.resolve("thumbv7m", "linux+glibc", comboErr::add)
        assertEquals(
            "未登记的组合 arch「thumbv7m」× env「linux+glibc」;该 arch 已登记的 env:none",
            comboErr.single(),
        )
        val muslErr = mutableListOf<String>()
        Target.resolve("amd64", "linux+musl", muslErr::add)
        assertEquals("组合 arch「amd64」× env「linux+musl」设计已定稿,链接通道未实施", muslErr.single())

        // env 形态非法(缺 runtime 段/未知取值)。
        val formErr = mutableListOf<String>()
        Target.resolve("amd64", "plan9+syscall", formErr::add)
        assertTrue("env 形态非法" in formErr.single(), formErr.joinToString("\n"))
        val formErr2 = mutableListOf<String>()
        Target.resolve("amd64", "linux", formErr2::add)
        assertTrue("env 形态非法" in formErr2.single(), formErr2.joinToString("\n"))
    }

    @Test
    fun manifestEnvKeyValidated() {
        // 清单 env 键:合法组合受理;未登记组合在装载期点名。
        val ok = loadManifest(
            """
            arch = "amd64"
            env = "linux+syscall"
            src = "main.lm"
            """.trimIndent(),
        )
        assertEquals("linux+syscall", ok!!.env)
        loadManifestErr(
            """
            arch = "thumbv7m"
            env = "linux+glibc"
            src = "main.lm"
            """.trimIndent(),
            "未登记的组合 arch「thumbv7m」× env「linux+glibc」",
        )
    }

    @Test
    fun syscallEntryRunsNatively() {
        // linux+syscall:入口 = lm_start 的 _start(call main → exit_group),
        // -static -nostdlib 链接;print 走裸 write,main 返回值即进程退出码。
        val (out, code) = LlvmTestSupport.runWithExitCode(
            """
            act main -> i32 {
                print(40 + 2)
                print("syscall")
                return 7
            }
            """.trimIndent(),
            Target.resolve("amd64", "linux+syscall") { }!!,
        )!!
        assertEquals("42\nsyscall\n", out)
        assertEquals(7, code)
    }

    @Test
    fun unknownSyscallEntryRunsNatively() {
        // unknown+syscall:triple x86_64-unknown-none(rt C 面的 libc 头走 shim),
        // 产物同为静态无 libc ELF,原生运行。
        val (out, code) = LlvmTestSupport.runWithExitCode(
            """
            act main -> i32 {
                print("unknown")
                return 3
            }
            """.trimIndent(),
            Target.resolve("amd64", "unknown+syscall") { }!!,
        )!!
        assertEquals("unknown\n", out)
        assertEquals(3, code)
    }

    // ---- @when 条件编译 + %%manifest 路径 ----

    @Test
    fun whenSelectsVariantAndManifestFoldsInDef() {
        // 同名双变体按目标剪枝取一;def 域经 %%manifest 完整路径拿登记事实
        // (不做自动导入);%%manifest.env 折叠为编译期字符串。
        val compiler = Compiler(target = Target.resolve("amd64", "linux+syscall") { }!!)
        val out = LlvmTestSupport.runWithExitCode(
            """
            def desc() -> string = %%manifest.arch + "/" + %%manifest.env

            @when(%%manifest.arch == "thumbv7m")
            act note() { print("m3") }

            @when(%%manifest.arch != "thumbv7m")
            act note() { print("hosted") }

            @when(%%manifest.env == "linux+syscall" || %%manifest.env == "none") {
                act bare() { print("freestanding") }
            }

            @when(%%manifest.env == "linux+glibc")
            act libc() { print("libc") }

            act main -> i32 {
                print(desc())
                note()
                bare()
                return 0
            }
            """.trimIndent(),
            compiler.target,
        )!!
        assertEquals("amd64/linux+syscall\nhosted\nfreestanding\n", out.first)
        assertEquals(0, out.second)
    }

    @Test
    fun whenPrunedBranchDiagnosticsExempt() {
        // 剪枝语义:未选中分支整体不存在——分支内"目标不存在的形态"
        // (如无 FPU 目标的 f64 运算)不产生任何诊断。
        val out = LlvmTestSupport.runWithExitCode(
            """
            @when(%%manifest.arch == "thumbv7m")
            fun soft_only() -> f64 { return 1.5 + 2.25 }

            @when(%%manifest.arch != "thumbv7m")
            fun soft_only() -> f64 { return 3.75 }

            act main -> i32 {
                print(soft_only())
                return 0
            }
            """.trimIndent(),
            Target.byKey("amd64")!!,
        )!!
        assertEquals("3.75\n", out.first)
        assertEquals(0, out.second)
    }

    @Test
    fun whenConditionVocabularyClosed() {
        // 判据封闭:裸名点名(不做自动导入),未知清单字段点名。
        val bare = assertFailsWith<lumos.shared.diag.CompileError> {
            Compiler().lowerToCore(
                """
                @when(arch == "amd64")
                act main -> i32 { return 0 }
                """.trimIndent(),
            )
        }
        assertTrue(
            "须写完整路径 %%manifest" in bare.message!!,
            "裸名判据应点名完整路径:${bare.message}",
        )
        val unknown = assertFailsWith<lumos.shared.diag.CompileError> {
            Compiler().lowerToCore(
                """
                val x = %%manifest.name
                act main -> i32 { return 0 }
                """.trimIndent(),
            )
        }
        assertTrue("仅提供 arch 与 env" in unknown.message!!, unknown.message)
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
