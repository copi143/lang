package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.Tag

/**
 * 用 AddressSanitizer 检查 LLVM 后端生成代码的内存安全。
 *
 * 当前环境的 clang 没有安装 ASan 运行时，因此使用以下流程：
 * 1. `opt -passes=asan` 对生成的 .ll 插桩；
 * 2. clang 把插桩后的 IR 编译为目标文件；
 * 3. gcc 编译 rt.c，并提供 ASan 运行时完成链接。
 *
 * 缺少 opt/clang/gcc 或 gcc ASan 运行时则跳过，避免把可选工具链缺失当成代码失败。
 */
@Tag("heavy")
class LlvmSanitizerTest {
    private fun runs(src: String, expected: String) {
        assertEquals(expected, runUnderAsan(src))
    }

    @Test
    fun examplesRunCleanUnderAsan() {
        requireSanitizerToolchain()
        val files = Files.list(Path.of("examples")).use {
            it.filter { p -> p.toString().endsWith(".lm") }.toList()
        }
        check(files.isNotEmpty())
        for (file in files.sorted()) {
            runUnderAsan(file.toFile().readText(), file.toString())
        }
    }

    @Test
    fun cowAndFailableVarRollback() {
        runs(
            """
            struct Box {s: string, n: i32}
            variant Err {bad}
            fun set(rw b: Box) -> i32 or Err {
                b.s = "new"
                fail bad
            }
            act main -> i32 {
                var i = 0
                while i < 5 {
                    var a = Box#{ s: "a", n: i }
                    var b = a
                    b.s = "b"
                    b.n = i + 1
                    print(a.s)
                    print(a.n)
                    print(b.s)
                    print(b.n)
                    print(set(b) or -1)
                    print(b.s)
                    val r = set(a) as Result
                    print(r or -1)
                    print(a.s)
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
            buildString {
                repeat(5) { i ->
                    append("a\n$i\nb\n${i + 1}\n-1\nb\n-1\na\n")
                }
            },
        )
    }

    @Test
    fun flatVariantEmbedIsMemoryClean() {
        runs(
            """
            variant Color {red, green, blue}
            variant Opt {some(Color), none}
            struct Pixel {c: Color, n: i32}

            act main -> i32 {
                var i = 0
                var total = 0
                while i < 500 {
                    val o = some(if i % 2 == 0 { red } else { green })
                    total = total + match o { some(x) => if x == green { 1 } else { 0 } none => 0 }
                    val p = Pixel#{ c: blue, n: i }
                    total = total + p.n % 2
                    val a = #[red, green, blue]
                    total = total + if a[i % 3] == green { 1 } else { 0 }
                    i = i + 1
                }
                print(if total >= 0 { total } else { -1 })
                return 0
            }
            """.trimIndent(),
            "${(0 until 500).sumOf { i -> (if (i % 2 != 0) 1 else 0) + (i % 2) + (if ((i % 3) == 1) 1 else 0) }}\n",
        )
    }

    @Test
    fun nonLocalReturnAndFailCleanup() {
        runs(
            """
            struct Box {s: string}
            variant Err {bad}
            act run(f: act() -> unit) -> unit { f() }
            act keep(b: Box) -> i32 {
                val local = b.s
                run { -> if len(local) > 0 { return len(local) } }
                return 0
            }
            act seek(b: Box) -> i32 or Err {
                run { -> if len(b.s) > 0 { fail bad } }
                return 0
            }
            act main -> i32 {
                var i = 0
                while i < 5 {
                    var b = Box#{ s: "hello" }
                    print(keep(b))
                    print(seek(b) or -1)
                    print(b.s)
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
            "5\n-1\nhello\n".repeat(5),
        )
    }

    @Test
    fun objectBuiltinsLifetime() {
        runs(
            """
            struct P {
                x: i32,
            }
            act main -> i32 {
                val a = #["x", "yy"]
                val b = push(a, "zzz")
                print(len(b))
                val c = concat(a, b)
                print(len(c))
                val d = slice(c, 1, 2)
                print(d[0])
                val ps = #[P#{ x: 1 }]
                val ps2 = push(ps, P#{ x: 2 })
                print(ps2[1].x)
                print(len(slice(ps2, 0, 1)))
                print(substr(concat(b, b)[1], 1, 1))
                return 0
            }
            """.trimIndent(),
            "3\n5\nyy\n2\n1\ny\n",
        )
    }

    @Test
    fun variantPayloadLifetime() {
        runs(
            """
            variant Msg {
                text(string),
                count(i64),
            }
            fun tag(m: Msg) -> i32 {
                return match m {
                    text(s) => len(s)
                    count(c) => (c to i32)
                }
            }
            act main -> i32 {
                var m = text("hello")
                print(tag(m))
                m = count(42)
                print(tag(m))
                val a = text("abc")
                val b = a
                print(if a == b { 1 } else { 0 })
                print(tag(text("x")))
                return 0
            }
            """.trimIndent(),
            "5\n42\n1\n1\n",
        )
    }

    @Test
    fun closureArraysLifetime() {
        runs(
            """
            fun make(k: i32) -> fun(i32) -> i32 {
                return lambda { *n: i32 -> n * k }
            }
            act main -> i32 {
                var fs: [fun(i32) -> i32] = array(2)
                fs[0] = make(2)
                fs[1] = make(10)
                print(fs[0](21))
                print(fs[1](21))
                var more = #[make(3), make(4)]
                var t = 0
                for f in more {
                    t = t + f(5)
                }
                print(t)
                return 0
            }
            """.trimIndent(),
            "42\n210\n35\n",
        )
    }

    @Test
    fun objectArraysLifetime() {
        runs(
            """
            struct P {
                x: i32,
            }
            variant Err {bad}
            fun pick(a: [P]) -> i32 or Err {
                return a[0].x
            }
            act main -> i32 {
                var xs: [string] = array(2)
                xs[0] = "hello"
                xs[1] = "world"
                var ys = #[P#{ x: 1 }, P#{ x: 2 }]
                var zs = ys
                zs[0] = P#{ x: 9 }
                val r = pick(ys) as Result
                print(r or -1)
                print(if ys == zs { 1 } else { 0 })
                print(xs[0] + xs[1])
                return 0
            }
            """.trimIndent(),
            "1\n0\nhelloworld\n",
        )
    }

    @Test
    fun resultOrFallbackAndMatch() {
        runs(
            """
            fun text(n: i32) -> string or string {
                if n < 0 { fail "bad" }
                return "ok"
            }
            act main -> i32 {
                var i = 0
                while i < 5 {
                    print(text(if i < 3 { i } else { -1 }) or "fallback")
                    val w = text(i) as Result
                    print(w or "x")
                    print(match w {
                        Result.ok(s) => s
                        Result.err(e) => e
                    })
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
            buildString {
                repeat(3) { append("ok\nok\nok\n") }
                repeat(2) { append("fallback\nok\nok\n") }
            },
        )
    }

    @Test
    fun orBindingAndFailPropagation() {
        runs(
            """
            fun text(n: i32) -> string or string {
                if n < 0 { fail "bad" }
                return "ok"
            }
            fun outer(n: i32) -> string or string {
                val s = text(n) or fail
                return s
            }
            act main -> i32 {
                print(text(-1) or e)
                print(outer(0) or "x")
                print(outer(-1) or "y")
                return 0
            }
            """.trimIndent(),
            "bad\nok\ny\n",
        )
    }

    @Test
    fun closureCaptureCleanup() {
        runs(
            """
            fun maker(n: i32) -> fun(i32) -> i32 {
                return lambda { *x: i32 -> n + x }
            }
            fun apply(f: fun(i32) -> i32, x: i32) -> i32 {
                return f(x)
            }
            act main -> i32 {
                var i = 0
                while i < 5 {
                    val f = maker(i)
                    print(apply(f, 1))
                    val g = lambda { *y: i32 -> f(y) + 1 }
                    print(g(2))
                    val h = lambda { *z: i32 -> val k = lambda { *w: i32 -> f(z) + w } ; k(3) }
                    print(h(4))
                    i = i + 1
                }
                return 0
            }
            """.trimIndent(),
            buildString {
                repeat(5) { i -> append("${i + 1}\n${i + 3}\n${i + 7}\n") }
            },
        )
    }

    @Test
    fun failPathsWithObjectErrorsAreCleanUnderAsan() = runs(
        """
        fun text(n: i32) -> string or string {
            if n < 0 { fail "bad" }
            return "ok"
        }
        act run(f: act() -> unit) -> unit { f() }
        act viaLambdaFail() -> string or string {
            run { -> if true { fail "lambda-bad" } }
            return "ok"
        }
        fun viaOrFail(n: i32) -> string or string {
            val s = text(n) or fail
            return s
        }
        act main -> i32 {
            print(viaLambdaFail() or e)
            print(viaOrFail(-1) or e)
            print(viaOrFail(0) or e)
            return 0
        }
        """.trimIndent(),
        "lambda-bad\nbad\nok\n",
    )

    @Test
    fun nestedOrResultOwnershipIsCleanUnderAsan() = runs(
        """
        fun left() -> Result[string, string] { return "left" }
        fun right() -> Result[string, string] { return "right" }
        fun bad() -> Result[string, string] { fail "bad" }
        act main -> i32 {
            val r = left() or right()
            print(r or e)
            print((left() or right()) or e)
            print((bad() or right()) or e)
            return 0
        }
        """.trimIndent(),
        "left\nleft\nright\n",
    )

    // or 处理链的链站(立即处理型调用,持有型载荷):透传环的中间 Result、链上未处理错误
    // 存入 T or E 局部、fun/act 的 return 透传与末尾兜底路径的所有权都由 ASan 兜底。
    @Test
    fun orChainStationsAreCleanUnderAsan() = runs(
        """
        fun text(n: i32) -> string or string {
            if n < 0 { fail "bad" }
            return "good"
        }
        fun pick(n: i32) -> string or string { return text(n) or text(n + 1) }
        act pickAct(n: i32) -> string or string { return text(n) or text(n + 1) }
        act main -> i32 {
            print(text(1) or text(2) or "fallback")
            print(text(-1) or text(-1) or "fallback")
            print(pick(0) or e)
            print(pick(-2) or e)
            print(pickAct(0) or e)
            print(pickAct(-2) or e)
            // 未收束的链经 as Result 保存(持有型载荷),存下的 Result 再接着处理。
            val saved = (text(-1) or text(-1)) as Result
            print(saved or "fallback")
            print(saved or e)
            return 0
        }
        """.trimIndent(),
        "good\nfallback\ngood\nbad\ngood\nbad\nfallback\nbad\n",
    )

    // 联合类型:成员值加宽(持有型载荷 string/数组)、子联合重标记、按类型拆分绑定、
    // 错误联合(自动传播/or fail 的失败值加宽、链尾取联合)的所有权都由 ASan 兜底。
    @Test
    fun unionWideningIsCleanUnderAsan() = runs(
        """
        variant E1 {one}
        variant E2 {two}
        variant E3 {three}
        fun text(n: i32) -> i32 or E1 {
            if n < 0 { fail one }
            return n
        }
        fun num(n: i32) -> i32 or E2 {
            if n < 0 { fail two }
            return n + 10
        }
        fun both(n: i32) -> i32 or (E1 | E2) {
            val s = text(n)
            return num(n)
        }
        fun pick(n: i32) -> i32 or (E1 | E2) { return text(n) or num(n) }
        fun widen(n: i32) -> i32 or (E1 | E2 | E3) { return pick(n) }
        fun owned(n: i32) -> i32 or (string | E2) {
            if n == 0 { fail "boom" }
            if n < 0 { fail two }
            return n
        }
        fun kind(v: (string | [i32])) -> i32 {
            return match v {
                s: string => len(s)
                xs: [i32] => xs[0]
            }
        }
        fun kind3(v: (string | [i32] | bool)) -> i32 {
            return match v {
                s: string => len(s)
                _: [i32] => 0
                x: bool => if x { 1 } else { 2 }
            }
        }
        act main -> i32 {
            val a: (string | [i32]) = "hello"
            val b: (string | [i32]) = array(3)
            print(kind(a))
            print(kind(b))
            val c: (string | [i32] | bool) = a
            val d: (string | [i32] | bool) = true
            print(kind3(c))
            print(kind3(d))
            print(both(1) or -1)
            print(both(-1) or match e {
                x: E1 => match x { one => -2 }
                _: E2 => -3
            })
            print(pick(-1) or match e {
                x: E1 => match x { one => -2 }
                y: E2 => match y { two => -3 }
            })
            print(widen(-1) or match e {
                _: E1 => -2
                _: E2 => -3
                z: E3 => match z { three => -4 }
            })
            // 过滤处理块:持有型错误载荷(string 成员)在重抛/收窄/绑定的各条路径上的所有权。
            print(owned(7) or { *e: string -> len(e) } or { *e: E2 -> -3 } or -5)
            print(owned(0) or { *e: string -> len(e) } or { *e: E2 -> -3 } or -5)
            print(owned(-1) or { *e: string -> len(e) } or { *e: E2 -> -3 } or -5)
            // 未收束的链经 as Result 保存(持有型错误载荷),存下的 Result 再接着处理。
            val kept = (owned(0) or { *e: E2 -> 8 }) as Result
            print(match kept {
                Result.ok(v) => v
                Result.err(msg) => len(msg)
            })
            val kept2 = (owned(-1) or { *e: string -> 9 }) as Result
            print(kept2 or -6)
            return 0
        }
        """.trimIndent(),
        "5\n0\n5\n1\n11\n-2\n-3\n-3\n7\n4\n-3\n4\n-6\n",
    )

    @Test
    fun matchPayloadOwnershipIsCleanUnderAsan() = runs(
        """
        variant Opt {some(i32), none}
        fun f() -> string or string { return "hi" }
        fun g() -> i32 { return match some(2) { some(x) => x none => 0 } }
        fun h(r: Result[string, string]) -> string {
            return match r {
                Result.ok(x) => x
                Result.err(e) => e
            }
        }
        fun h2(r: Result[string, string]) -> string {
            val x = match r { all => all }
            return x or e
        }
        act main -> i32 {
            val s = match (f() as Result) {
                Result.ok(x) => x
                Result.err(e) => e
            }
            print(s)
            print(g())
            val t = match "yo" { x => x }
            print(t)
            print(h(f() as Result))
            print(h2(f() as Result))
            return 0
        }
        """.trimIndent(),
        "hi\n2\nyo\nhi\nhi\n",
    )

    /** 闭包作为一等对象的所有权链：var 别名与覆写、failable 的 inout 克隆（曾 double-free env）、struct fun 字段的 COW 与析构。 */
    @Test
    fun closureOwnershipIsCleanUnderAsan() {
        runs(
            """
            variant Err {bad}
            fun pick(rw g: fun (i32) -> i32, x: i32) -> i32 or Err {
                if x < 0 { fail bad }
                return g(x)
            }
            act main -> i32 {
                val k = 5
                var g = lambda { *x: i32 -> x + k }
                var h = g
                h = lambda { *x: i32 -> x * k }
                print(h(5))
                print(pick(g, 3) or -1)
                val r = pick(g, -1) as Result
                print(r or -2)
                print(g(1))
                return 0
            }
            """.trimIndent(),
            "25\n8\n-2\n6\n",
        )
    }

    @Test
    fun closureFieldStructCowAndDropIsCleanUnderAsan() = runs(
        """
        struct Box {f: fun (i32) -> i32, n: i32}
        act main -> i32 {
            val k = 5
            val g = lambda { *x: i32 -> x + k }
            val b = Box#{ f: g, n: 1 }
            var c = b
            c.n = 2
            print(b.n)
            print(c.n)
            var i = 0
            while i < 3 {
                val d = Box#{ f: g, n: i }
                print(d.n)
                i = i + 1
            }
            return 0
        }
        """.trimIndent(),
        "1\n2\n0\n1\n2\n",
    )

    /** 立即调用的 lambda（用后即释）与函数值字段调用（borrow 期间 receiver 存活）在循环中也无泄漏。 */
    @Test
    fun immediateLambdaCallAndFieldCallAreCleanUnderAsan() = runs(
        """
        struct Box {f: fun (i32) -> i32}
        act main -> i32 {
            var i = 0
            while i < 4 {
                val k = i
                print(lambda { *x: i32 -> x + k }(10))
                val b = Box#{ f: lambda { *x: i32 -> x * k } }
                print(b.f(3))
                i = i + 1
            }
            return 0
        }
        """.trimIndent(),
        "10\n0\n11\n3\n12\n6\n13\n9\n",
    )

    /** 各元素尺寸（1/4/8 字节）数组的分配、COW、struct 字段持有与释放全链路。 */
    @Test
    fun genericArraysOfEveryElemSizeAreCleanUnderAsan() = runs(
        """
        struct Row {xs: [f64], flags: [bool]}
        fun make(n: i32) -> [f64] {
            var a: [f64] = array(n)
            var i = 0
            while i < n {
                a[i] = (i as f64) / 2.0
                i = i + 1
            }
            return a
        }
        act main -> i32 {
            var i = 0
            while i < 5 {
                val a = make(4)
                var b = a
                b[0] = 9.5
                print(a[0])
                var w: [i64] = array(2)
                w[0] = 1'i64
                var small: [u8] = array(2)
                small[0] = 7'u8
                var f: [bool] = array(2)
                f[0] = true
                var row = Row#{ xs: array(3), flags: array(3) }
                row.xs[0] = 0.25
                print(w[0] + (small[0] as i64))
                i = i + 1
            }
            return 0
        }
        """.trimIndent(),
        "0\n8\n".repeat(5),
    )

    /** 16 字节元素（i128）数组与编译器生成的宽整数打印函数在循环中也无泄漏。 */
    @Test
    fun i128ArraysAndGeneratedPrintersAreCleanUnderAsan() = runs(
        """
        act main -> i32 {
            var t = 0
            var k = 0
            while k < 3 {
                var a: [i128] = array(2)
                a[0] = 1'i128
                var i = 0
                while i < 70 {
                    a[0] = a[0] * 3'i128
                    i = i + 1
                }
                print(a[0])
                var u: u128 = 1'u128
                i = 0
                while i < 110 {
                    u = u * 2'u128
                    i = i + 1
                }
                print(u)
                t = t + 1
                k = k + 1
            }
            print(t)
            return 0
        }
        """.trimIndent(),
        "2503155504993241601315571986085849\n1298074214633706907132624082305024\n".repeat(3) + "3\n",
    )

    /** continue / 带标签跳转时，循环体内的 owned 绑定必须在跳转前释放（否则泄漏或 double-free）。 */
    @Test
    fun continueReleasesLoopOwnedBindingsUnderAsan() = runs(
        """
        struct Box {s: string, n: i32}
        act main -> i32 {
            var i = 0
            while i < 5 {
                var b = Box#{ s: "x", n: i }
                if i == 2 {
                    i = i + 1
                    continue
                }
                print(b.s)
                print(b.n)
                i = i + 1
            }
            var s = 0
            outer@for j in 0..5 {
                var t = "y"
                if j == 3 { continue@outer }
                print(t)
                s = s + 1
            }
            print(s)
            return 0
        }
        """.trimIndent(),
        "x\n0\nx\n1\nx\n3\nx\n4\ny\ny\ny\ny\n4\n",
    )

    /** break 在条件分支里时，非跳转路径仍要在块尾释放循环体内的 owned 绑定。 */
    @Test
    fun breakInsideBranchReleasesLoopOwnedBindingsUnderAsan() = runs(
        """
        struct Box {s: string, n: i32}
        act main -> i32 {
            var i = 0
            while i < 5 {
                var b = Box#{ s: "z", n: i }
                if i == 3 { break }
                print(b.s)
                i = i + 1
            }
            print(i)
            return 0
        }
        """.trimIndent(),
        "z\nz\nz\n3\n",
    )

    /** 跨 lambda leave：目标 lambda 的本地 owned 绑定必须在退出时释放，且返回值不泄漏。 */
    @Test
    fun crossLambdaLeaveReleasesUnderAsan() = runs(
        """
        struct Box {s: string, n: i32}
        act run(f: act() -> unit) -> unit { f() }
        act main -> i32 {
            val outer = lambda L@{ ->
                var local = Box#{ s: "inner", n: 1 }
                print(local.n)
                run { -> leave@L "result" }
                "tail"
            }
            print(outer())
            return 0
        }
        """.trimIndent(),
        "1\nresult\n",
    )

    private fun requireSanitizerToolchain() {
        assumeTrue(commandExists("opt"), "需要 `opt` 执行 LLVM AddressSanitizer pass")
        assumeTrue(commandExists("clang"), "需要 `clang` 编译插桩后的 IR")
        assumeTrue(commandExists("gcc"), "需要 `gcc` 提供 AddressSanitizer 运行时")
        assumeTrue(gccHasAsanRuntime(), "gcc 未提供 libasan 运行时")
    }

    private fun commandExists(name: String): Boolean = runCatching {
        val process = ProcessBuilder(name, "--version").redirectErrorStream(true).start()
        process.inputStream.readBytes()
        process.waitFor() == 0
    }.getOrDefault(false)

    private fun gccHasAsanRuntime(): Boolean = runCatching {
        val process = ProcessBuilder("gcc", "-print-file-name=libasan.so").redirectErrorStream(true).start()
        val name = process.inputStream.readBytes().decodeToString().trim()
        process.waitFor() == 0 && name != "libasan.so" && Path.of(name).toFile().isFile
    }.getOrDefault(false)

    private fun runUnderAsan(src: String, fileName: String = "test.lm"): String {
        requireSanitizerToolchain()
        val dir = TempDirs.create("lumos-llvm-asan")
        try {
            val irFile = dir.resolve("out.ll")
            val asanIrFile = dir.resolve("out.asan.ll")
            val objFile = dir.resolve("out.o")
            val rtSrcs = LlvmTestSupport.writeRtSources(dir)
            val bin = dir.resolve("out")

            irFile.toFile().writeText(Compiler().emitLlvm(src, fileName))

            exec(
                "opt", "-passes=asan", "-S", irFile.toString(), "-o", asanIrFile.toString(),
            )
            exec(
                "clang", "-std=c11", "-O0", "-g", "-Wno-override-module",
                "-c", asanIrFile.toString(), "-o", objFile.toString(),
            )
            // rt 运行时逐 TU 编译(全部插桩;RtSources 与对象级链接同一清单)。
            val rtObjs = rtSrcs.map { c ->
                val o = c.resolveSibling(c.fileName.toString().removeSuffix(".c") + ".o")
                exec(
                    "gcc", "-std=c11", "-O0", "-g", "-fno-omit-frame-pointer", "-fsanitize=address",
                    "-I", dir.toString(), "-c", c.toString(), "-o", o.toString(),
                )
                o
            }
            // .lm 内置运行时以对象级链接(未插桩;其函数只做简单转发)。
            exec(
                listOf("gcc", "-fsanitize=address", "-o", bin.toString()) +
                    listOf(objFile.toString()) + rtObjs.map { it.toString() } +
                    Compiler().cachedBuiltinObjects().map { it.toString() },
            )

            val builder = ProcessBuilder(bin.toString()).redirectErrorStream(true)
            builder.environment()["ASAN_OPTIONS"] = "detect_leaks=1:halt_on_error=1"
            builder.environment()["LSAN_OPTIONS"] = "exitcode=23"
            val process = builder.start()
            val out = process.inputStream.readBytes().decodeToString()
            val code = process.waitFor()
            check(code == 0) {
                "ASan run failed (exit $code):\n$out\n${asanIrFile.toFile().readText()}"
            }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun exec(vararg cmd: String) {
        val process = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "${cmd.joinToString(" ")} failed:\n$out" }
    }

    private fun exec(cmd: List<String>) {
        val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = process.inputStream.readBytes().decodeToString()
        check(process.waitFor() == 0) { "${cmd.joinToString(" ")} failed:\n$out" }
    }

    @Test
    fun nonLocalLoopJumpCleanup() {
        runs(
            """
            struct Box {s: string}
            fun mk(s: string) -> Box { return Box#{ s: s } }
            act each(xs: [i32], f: act(i32) -> unit) { for x in xs { f(x) } }
            act mid(f: act(i32) -> unit) -> unit {
                val m = mk("mid")
                each(#[1, 0, 2]) { *x ->
                    val t = mk("inner")
                    f(x)
                    print(len(t.s) + len(m.s))
                }
            }
            act main -> i32 {
                var i = 0
                while i < 200 {
                    i = i + 1
                    val ii = i
                    val b = mk("iter")
                    mid { *x ->
                        val c = mk("cb")
                        if x == 0 { continue }
                        if ii == 200 { break }
                        print(len(b.s) + len(c.s))
                    }
                }
                print(i)
                return 0
            }
            """.trimIndent(),
            // i = 1..199:x = 1 打印 6 后回 mid 打印 8;x = 0 的 continue 丢弃 t/m/b/c。i = 200 的 x = 1 直接 break。
            "6\n8\n".repeat(199) + "200\n",
        )
    }

    @Test
    fun closureCaptureLayoutCleanup() {
        runs(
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
                val g = lambda { -> ((probe(r) + len(s)) as i64) + n + ((big >> 64'i32) to i64) }
                return g
            }
            act main() -> i32 {
                var i = 0
                var acc = 0'i64
                while i < 200 {
                    val k = i
                    val big = (k as i128) << 64'i32
                    val g = make(k - k / 2 * 2, 7'i64, big)
                    acc = acc + g()
                    i = i + 1
                }
                print(acc)
                return 0
            }
            """.trimIndent(),
            // 每轮 g() = probe(偶数轮 4 / 奇数轮 2) + 4 + 7 + k。
            "22700\n",
        )
    }

    @Test
    fun volatileWholeBlockSnapshotIsCleanUnderAsan() {
        runs(
            """
            @rawmem act main -> i32 {
                val source: [i32, 4] = i32#[0, 1, 2, 3]
                val physical = view(source, 4)
                val block = physical bitcast Volatile[[i32, 4]]
                val snapshot = block[]
                block[] = snapshot
                print(snapshot[2])
                return 0
            }
            """.trimIndent(),
            "2\n",
        )
    }
}
