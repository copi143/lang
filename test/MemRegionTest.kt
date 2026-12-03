package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * @mem(region)（L3 内存契约）：函数域替代栈——进入时 bump region、
 * 退出整体释放（释放位置词法确定）。体内一切 rt_alloc 族的堆分配自动
 * 进 region（rt 层 current region 分派，含 rt 内部构造 str_cat/push 等）；
 * region 对象的 rc 是哨兵（release no-op），逃逸即悬垂——NoHeap 编译期
 * 验证拦截（v1 无物化，逃逸直接点名）。
 */
class MemRegionTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun rejects(src: String, expect: String) {
        val e = assertFailsWith<CompileError> { ir(src) }
        assertTrue(
            e.diagnostics.any { expect in it.message },
            "诊断应含「$expect」,实际:${e.diagnostics.map { it.message }}"
        )
    }

    @Test
    fun regionFunctionAllocatesIntoRegion() {
        // 典型闭环:region 内构造数组 → 下标读写 → 求和 → 返回标量。
        val ir = ir(
            """
            @mem(region)
            fun sumBig(n: i32) -> i32 {
                var xs = array(n)
                var i = 0
                while i < n { xs[i] = i * 2 ; i = i + 1 }
                var s = 0
                i = 0
                while i < n { s = s + xs[i] ; i = i + 1 }
                return s
            }
            act main -> i32 {
                print(sumBig(1000))
                return 0
            }
            """
        )
        // prologue 装配 region(new + push);数组分配照常发 rt_new_array
        // (rt_alloc 见 current region 走 bump——rt 层分派,编译器零路由)。
        val body = ir.substringAfter("define i32 @\"fn_sumBig\"").substringBefore("\n}")
        assertTrue("rt_region_new" in body, "region 函数的 prologue 应装配 bump 区:$body")
        assertTrue("rt_region_push" in body, "region 函数的 prologue 应 push 为 current:$body")
    }

    @Test
    fun regionFunctionBehaves() {
        run(
            """
            @mem(region)
            fun sumBig(n: i32) -> i32 {
                var xs = array(n)
                var i = 0
                while i < n { xs[i] = i * 2 ; i = i + 1 }
                var s = 0
                i = 0
                while i < n { s = s + xs[i] ; i = i + 1 }
                return s
            }
            @mem(region)
            fun concatTag(name: string, n: i32) -> i32 {
                var s = ""
                var i = 0
                while i < n { s = s + name ; i = i + 1 }
                return len(s)
            }
            act main -> i32 {
                print(sumBig(1000))
                print(concatTag("ab", 5))
                return 0
            }
            """
        ) expect "999000\n10\n"
    }

    @Test
    fun regionRecursiveEachLayerOwnsRegion() {
        // 递归每层一个 region(prologue 各自 new/push,退出 pop/free 配对)。
        run(
            """
            @mem(region)
            fun build(n: i32) -> i32 {
                var xs = array(n)
                xs[0] = n
                if n <= 1 { return xs[0] }
                return xs[0] + build(n - 1)
            }
            act main -> i32 {
                print(build(10))
                return 0
            }
            """
        ) expect "55\n"
    }

    @Test
    fun regionConstructionMustNotEscape() {
        // region 对象返回 = 悬垂(对象生存期 = 函数域)——返回限标量。
        rejects(
            """
            @mem(region)
            fun make(n: i32) -> []i32 {
                return array(n)
            }
            act main -> i32 {
                print(len(make(4)))
                return 0
            }
            """,
            "返回类型必须标量",
        )
    }

    @Test
    fun regionConstructionPassedToFunIsRejected() {
        // 构造值传给语言函数 = 可能被存储(v1 无法证明被调只读)——保守点名。
        rejects(
            """
            fun take(a: []i32) -> i32 { return a[0] }
            @mem(region)
            fun f(n: i32) -> i32 {
                var xs = array(n)
                xs[0] = n
                return take(xs)
            }
            act main -> i32 {
                print(f(8))
                return 0
            }
            """,
            "逃逸出函数域",
        )
    }

    @Test
    fun regionArrayZeroInitialized() {
        // region 分配必须与堆路径的 calloc 同语义(零初始化):部分写/读
        // 未写槽——脏内存曾因用例全写满被掩盖(benchmark 驱动的发现)。
        run(
            """
            @mem(region)
            fun peek(n: i32) -> i32 {
                var a: []i32 = array(4)
                a[0] = 7
                return a[1] + a[2] + a[3]
            }
            act main -> i32 {
                print(peek(4))
                return 0
            }
            """
        ) expect "0\n"
    }

    @Test
    fun regionLambdaNlTeardownBehaves() {
        // P0-3:region 函数内 lambda 非局部 return(NL 上抛)——传播检查
        // 的 own 分支接管退出,必须照常拆解 region(pop+free);重复调用
        // 观测+泄漏回归见 regionLambdaNlTeardownDoesNotLeak。
        run(
            """
            fun each(xs: []i32, f: fun(i32) -> i32) -> i32 {
                var s = 0
                var i = 0
                while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
                return s
            }
            @mem(region)
            fun firstBig(xs: []i32, k: i32) -> i32 {
                return each(xs, { n: i32 -> if n > k { return n } ; 0 })
            }
            act main -> i32 {
                var a = array(4)
                a[0] = 3 ; a[1] = 9 ; a[2] = 5 ; a[3] = 11
                print(firstBig(a, 4))
                print(firstBig(a, 4))
                return 0
            }
            """
        ) expect "9\n9\n"
    }

    @Test
    fun regionLambdaNlTeardownOnEveryExitPath() {
        // 结构锁:own(NL 命中)/outer(NL 上抛)/正常三条退出路径都发
        // pop+free——漏一条,该路径的区域对象就悬空或泄漏。
        val ir = ir(
            """
            fun each(xs: []i32, f: fun(i32) -> i32) -> i32 {
                var s = 0
                var i = 0
                while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
                return s
            }
            @mem(region)
            fun firstBig(xs: []i32, k: i32) -> i32 {
                return each(xs, { n: i32 -> if n > k { return n } ; 0 })
            }
            act main -> i32 {
                var a = array(4)
                a[0] = 3 ; a[1] = 9 ; a[2] = 5 ; a[3] = 11
                print(firstBig(a, 4))
                return 0
            }
            """
        )
        val body = ir.substringAfter("fn_firstBig").substringBefore("\n}")
        val pops = Regex("@rt_region_pop").findAll(body).count()
        assertTrue(pops >= 3, "own/outer/正常退出路径都应拆解 region,实际 $pops 处:$body")
    }

    @Test
    fun regionLambdaNlTeardownDoesNotLeak() {
        // P0-3 泄漏回归(rt 侧):region 链内的标准块**全部**还池,而
        // region_new 每次只取一块——池不封顶时,链内"非首块"的标准块
        // (本例:超大数组之后的闭包分配新开一块)每次调用净增 64KB,
        // 2 万次即 1.3GB。RT_REGION_POOL_MAX 封顶修复;地址空间封顶
        // 300MB 让泄漏现形(修复前必 OOM abort)。闭包对象改走堆
        // (rt_new_closure 绕开 region)——env 的 calloc 与 rc 账目
        // 回归正常释放路径。
        val src = """
            fun each(xs: []i32, f: fun(i32) -> i32) -> i32 {
                var s = 0
                var i = 0
                while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
                return s
            }
            @mem(region)
            fun firstBig(xs: []i32, k: i32) -> i32 {
                var big = array(20000)
                big[0] = xs[0]
                return each(xs, { n: i32 -> if n > k { return n } ; 0 }) + big[0]
            }
            act main -> i32 {
                var a = array(4)
                a[0] = 3 ; a[1] = 9 ; a[2] = 5 ; a[3] = 11
                var i = 0
                var s = 0
                while i < 20000 { s = s + firstBig(a, 4) ; i = i + 1 }
                print(s)
                return 0
            }
        """.trimIndent()
        val dir = TempDirs.create("region-leak-")
        try {
            val irFile = dir.resolve("out.ll")
            irFile.toFile().writeText(Compiler().emitLlvm(src, "test.lm"))
            val bin = dir.resolve("out")
            val clangLog = dir.resolve("clang.log")
            val clang = ProcessBuilder(
                listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                    "-o", bin.toString(), irFile.toString()) +
                    LlvmTestSupport.linkObjects.map { it.toString() },
            ).redirectErrorStream(true).redirectOutput(clangLog.toFile()).start()
            check(clang.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) { "clang 超时" }
            check(clang.exitValue() == 0) { "clang failed:\n${clangLog.toFile().readText()}" }
            val runLog = dir.resolve("run.log")
            // bash -c 'ulimit -v …; exec "$0"' bin:$0 = 二进制路径。
            val run = ProcessBuilder(
                listOf("bash", "-c", "ulimit -v 300000; exec \"$0\"", bin.toString()),
            ).redirectErrorStream(true).redirectOutput(runLog.toFile()).start()
            check(run.waitFor(60, java.util.concurrent.TimeUnit.SECONDS)) { "程序超时(死循环?)" }
            val out = runLog.toFile().readText()
            check(run.exitValue() == 0) { "region 对象/块泄漏?(exit ${run.exitValue()}):\n$out" }
            assertEquals("180000\n", out)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun regionConcatStringStoredExternallyIsRejected() {
        // P1-L3 逃逸缺口(实测静默损坏):region 内拼接的字符串(rt 层
        // str_cat 的新鲜 region 对象)经 var 形参元素写存进调用方数组——
        // isAllocatingCtor 原本不认 Str 的 + 运算符( CoreBinaryExpr
        // 形态,非 concat 内建调用节点),构造名漏网 → region 释放后
        // chunk 复用,外部引用看到被覆写的值(第二次调用后 out[0] 从
        // "XfirstY" 变 "XsecondY")。修复:Str Add 计入分配类构造 +
        // 赋值逃逸判定区分本地重绑/外部容器。
        rejects(
            """
            @mem(region)
            fun leakStr(var out: []string, tag: string) -> i32 {
                var s = "X" + tag + "Y"
                out[0] = s
                return 1
            }
            act main -> i32 {
                var out: []string = array(1)
                leakStr(out, "first")
                print(out[0])
                return 0
            }
            """,
            "逃逸出函数域",
        )
    }

    @Test
    fun regionLocalRebindOfConcatIsNotEscape() {
        // 反向对照:本地重绑(s = s + name,ANF 临时经赋值写回本地槽)是
        // 帧内行为——传递构造性而非逃逸,不得误伤。
        run(
            """
            @mem(region)
            fun concatTag(name: string, n: i32) -> i32 {
                var s = ""
                var i = 0
                while i < n { s = s + name ; i = i + 1 }
                return len(s)
            }
            act main -> i32 {
                print(concatTag("ab", 5))
                return 0
            }
            """
        ) expect "10\n"
    }

    @Test
    fun regionOnOffSameBehavior() {
        // 差分:@mem(region) 标注 vs 同逻辑无标注——可观察行为一致。
        val src = { anno: String ->
            """
            $anno
            fun sumBig(n: i32) -> i32 {
                var xs = array(n)
                var i = 0
                while i < n { xs[i] = i * 2 ; i = i + 1 }
                var s = 0
                i = 0
                while i < n { s = s + xs[i] ; i = i + 1 }
                return s
            }
            act main -> i32 {
                print(sumBig(1000))
                return 0
            }
            """.trimIndent()
        }
        assertEquals(
            runProgram(src("@mem(region)")),
            runProgram(src("")),
            "region 标注与无标注的可观察行为必须一致",
        )
    }
}
