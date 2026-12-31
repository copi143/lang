package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import lumos.shared.fs.TempDirs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * @mem("region")（L3 内存契约）：函数域替代栈——进入时 bump region、
 * 退出整体释放（释放位置词法确定）。体内一切 rt_alloc 族的堆分配自动
 * 进 region（rt 层 current region 分派，含 rt 内部构造 str_cat/push 等）；
 * region 对象的 rc 是哨兵（release no-op），逃逸即悬垂——NoHeap 编译期
 * 验证拦截：标量可浅拷贝的逃逸位经 rt_region_materialize 物化到堆。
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
            @mem("region")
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
            @mem("region")
            fun sumBig(n: i32) -> i32 {
                var xs = array(n)
                var i = 0
                while i < n { xs[i] = i * 2 ; i = i + 1 }
                var s = 0
                i = 0
                while i < n { s = s + xs[i] ; i = i + 1 }
                return s
            }
            @mem("region")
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
            @mem("region")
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
            @mem("region")
            fun make(n: i32) -> [i32] {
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
    fun regionConstructionPassedToFunIsMaterialized() {
        // 标量元素数组可安全浅拷贝:region 数组传给语言函数时物化到堆,
        // 被调拿到 heap 副本,生存期独立于 region 帧。
        run(
            """
            fun take(a: [i32]) -> i32 { return a[0] }
            @mem("region")
            fun f(n: i32) -> i32 {
                var xs = array(n)
                xs[0] = n
                return take(xs)
            }
            act main -> i32 {
                print(f(8))
                return 0
            }
            """
        ) expect "8\n"
        // IR 级断言:逃逸位的 region 数组必须真正物化(rt_region_materialize)。
        // 此前 NoHeap 写入 program 的 regionMaterializePositions 从未被 CoreToLow
        // 接收,该调用恒不发射——region 数组跨函数域传参即悬垂。修复:CoreToLow.lower
        // 显式接收该集合(见 CoreToLow.kt)。
        val body = ir(
            """
            fun take(a: [i32]) -> i32 { return a[0] }
            @mem("region")
            fun f(n: i32) -> i32 {
                var xs = array(n)
                xs[0] = n
                return take(xs)
            }
            act main -> i32 { print(f(8)) ; return 0 }
            """
        ).substringAfter("fn_f").substringBefore("\n}")
        assertTrue("rt_region_materialize" in body, "region 数组传给语言函数必须物化:$body")
    }

    @Test
    fun regionArrayZeroInitialized() {
        // region 分配必须与堆路径的 calloc 同语义(零初始化):部分写/读
        // 未写槽——脏内存曾因用例全写满被掩盖(benchmark 驱动的发现)。
        run(
            """
            @mem("region")
            fun peek(n: i32) -> i32 {
                var a: [i32] = array(4)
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
            fun each(xs: [i32], f: fun(i32) -> i32) -> i32 {
                var s = 0
                var i = 0
                while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
                return s
            }
            @mem("region")
            fun firstBig(xs: [i32], k: i32) -> i32 {
                return each(xs) { *n: i32 -> if n > k { return n } ; 0 }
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
            fun each(xs: [i32], f: fun(i32) -> i32) -> i32 {
                var s = 0
                var i = 0
                while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
                return s
            }
            @mem("region")
            fun firstBig(xs: [i32], k: i32) -> i32 {
                return each(xs) { *n: i32 -> if n > k { return n } ; 0 }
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
            fun each(xs: [i32], f: fun(i32) -> i32) -> i32 {
                var s = 0
                var i = 0
                while i < len(xs) { s = s + f(xs[i]) ; i = i + 1 }
                return s
            }
            @mem("region")
            fun firstBig(xs: [i32], k: i32) -> i32 {
                var big = array(20000)
                big[0] = xs[0]
                return each(xs) { *n: i32 -> if n > k { return n } ; 0 } + big[0]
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
            @mem("region")
            fun leakStr(inout out: [string], tag: string) -> i32 {
                var s = "X" + tag + "Y"
                out[0] = s
                return 1
            }
            act main -> i32 {
                var out: [string] = array(1)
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
            @mem("region")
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
        // 差分:@mem("region") 标注 vs 同逻辑无标注——可观察行为一致。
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
            runProgram(src("@mem(\"region\")")),
            runProgram(src("")),
            "region 标注与无标注的可观察行为必须一致",
        )
    }

    @Test
    fun regionLoopCarriedRebindStoredExternallyIsRejected() {
        // P2-L3 逃逸缺口(实测静默损坏):本地 var 在循环内重绑为 region 字符
        // 串、逃逸位在循环顶(文本上先于重绑)——早期实现的逃逸遍历是单趟
        // 顺序访问,使用点看到的 ctorNames 还没有该名字 → 漏检。第二次调用
        // 后 out[0] 从 "XfirstY" 变 "XsecondY"(region 释放 → chunk 入池
        // → 复用覆写,与 leakStr 同形态的 use-after-free-by-pool)。修复:
        // may-region 前向数据流(循环头不动点)让重绑事实在回边上闭合。
        rejects(
            """
            @mem("region")
            fun fill(inout out: [string], tag: string) -> i32 {
                var s = ""
                var i = 0
                while i < 2 {
                    out[0] = s
                    s = "X" + tag + "Y"
                    i = i + 1
                }
                return 0
            }
            act main -> i32 {
                var out: [string] = array(1)
                print(fill(out, "first"))
                print(out[0])
                print(fill(out, "second"))
                print(out[0])
                return 0
            }
            """,
            "逃逸出函数域",
        )
    }

    @Test
    fun regionArrayElementReadStoredExternallyIsRejected() {
        // P2-L3 逃逸缺口(实测静默损坏,同族):从 region 数组**读出元素**再
        // 存进外部容器——旧分析只跟踪名字(ctorNames),元素读出的值不是
        // 名字,整个够不着(out[0] 读到覆写值)。修复:may-region 是值层面
        // 的谓词,下标/字段/解引用读出按接收者的事实 + 结果类型定型。
        rejects(
            """
            @mem("region")
            fun leakElem(inout out: [string], tag: string) -> i32 {
                var xs: [string] = array(2)
                xs[0] = "X" + tag + "Y"
                out[0] = xs[0]
                return 1
            }
            act main -> i32 {
                var out: [string] = array(1)
                print(leakElem(out, "first"))
                print(out[0])
                return 0
            }
            """,
            "逃逸出函数域",
        )
    }

    @Test
    fun regionArrayElementReadPassedToFunIsRejected() {
        // 同族第三形态:region 数组元素读出后作为语言函数实参——被调可能
        // 存储(v1 无法证明只读),旧分析对非名字值同样够不着。
        rejects(
            """
            fun helper(s: string) -> i32 { return len(s) }
            @mem("region")
            fun leakArg(tag: string) -> i32 {
                var xs: [string] = array(2)
                xs[0] = "X" + tag + "Y"
                return helper(xs[0])
            }
            act main -> i32 {
                print(leakArg("first"))
                return 0
            }
            """,
            "逃逸出函数域",
        )
    }

    @Test
    fun regionTaintedContainerPassedToFunIsRejected() {
        // 容器污染穿透:region 值写入本地容器(元素写 hold 污染),容器再传给
        // 语言函数——被调留存即悬垂。污名随 may-flow 传播。
        rejects(
            """
            fun takeArr(a: [string]) -> i32 { return len(a) }
            @mem("region")
            fun f(tag: string) -> i32 {
                var v: [string] = array(1)
                v[0] = "X" + tag + "Y"
                return takeArr(v)
            }
            act main -> i32 { print(f("ab")) ; return 0 }
            """,
            "逃逸出函数域",
        )
    }

    @Test
    fun regionShadowedLocalBindDoesNotTaintOuterName() {
        // 反向锁(不误伤):分支内 var 影子绑定是**新槽**,外层同名绑定的
        // 入口态必须在块出口回归——否则外层(形参副本,非 region)被误判
        // 逃逸。早期的 LenFlow 用同法治长度事实;may-flow 的块出口恢复
        // 管 be/holdBind,taint(穿透写)不可擦。
        this run """
            @mem("region")
            fun f(tag: string, inout out: [string]) -> i32 {
                var s = tag
                if tag == "a" { var s = "A" + tag }
                out[0] = s
                return 1
            }
            act main -> i32 {
                var out: [string] = array(1)
                print(f("a", out))
                print(out[0])
                return 0
            }
        """ expect "1\na\n"
    }

    @Test
    fun regionLoopConditionalRebindWithWhitelistedUseIsNotEscape() {
        // 反向锁(不误伤):循环内条件重绑 region 字符串、使用位全在白名单
        // (二元运算读 + len)——构造性传递而非逃逸,不得误伤(与
        // regionLocalRebindOfConcatIsNotEscape 同向,补条件重绑形状)。
        this run """
            @mem("region")
            fun f(tag: string) -> i32 {
                var s = ""
                var i = 0
                while i < 3 {
                    if i == 2 { s = "Z" + tag }
                    i = i + 1
                }
                return len(s)
            }
            act main -> i32 { print(f("ab")) ; return 0 }
        """ expect "3\n"
    }

    @Test
    fun regionFactsCloseLoopCarriedRebindBeforeEscapeCheck() {
        // 事实层单测(#2 拆分的直接收益):may-region 事实表必须在回边不动点
        // 后,把循环内重绑的名字放进**循环体首语句**的入口事实——当年
        // "循环携带逃逸"漏检正是这一格为空(使用点先于重绑被访问)。此断言
        // 不依赖任何可观察损坏,直接在事实层抓合并规则。
        // 无 @mem("region")——lowerToCore 跑全管道(含 NoHeap 验证会先抛诊断);
        // 事实层测试要的是 escape check 之前的树(NoHeap 只验证不改结构)。
        val src = """
            fun fill(inout out: [string], tag: string) -> i32 {
                var s = ""
                var i = 0
                while i < 2 {
                    out[0] = s
                    s = "X" + tag + "Y"
                    i = i + 1
                }
                return 0
            }
        """.trimIndent()
        val program = lumos.entry.Compiler().lowerToCore(src)
        val fn = program.functions.first { it.name.contains("fill") }
        val table = lumos.core.passes.NoHeap(program).regionFacts(program, fn)
        // 循环体首语句 = out[0] = s(赋值);事实表按节点身份键,按 slotId 键。
        val loop = collectWhile(fn.body)
        val firstStmt = loop.body.stmts.first()
        val facts = table[firstStmt] ?: error("事实表缺少循环体首语句")
        // s 的绑定在循环体内(s = "X" + tag + "Y")——回边不动点后其 slot
        // 必须是 be;直接重绑而非穿透写(holdTaint 不入)。
        val sBind = collectWhile(fn.body).body.stmts
            .filterIsInstance<lumos.ast.core.CoreBindStmt>()
            .firstOrNull()
        val iBind = fn.body.stmts.filterIsInstance<lumos.ast.core.CoreBindStmt>()
            .firstOrNull { it.name == "i" }
        check(sBind != null && iBind != null) { "未找到 s/i 绑定" }
        assertTrue(sBind.slotId!! in facts.be, "回边不动点后循环首句应见 s 的 slot 是 region 值:$facts")
        assertTrue(sBind.slotId!! !in facts.holdTaint, "s 是直接重绑而非穿透写:$facts")
        assertTrue(iBind.slotId!! !in facts.be, "i 不应有 region 事实:$facts")
    }

    @Test
    fun regionFactsTaintLandsOnTheSlotThatWasWritten() {
        // 穿透写污染按 slot 归属:分支内影子绑定被元素写污染,**不得**波及
        // 外层同名绑定——名字键事实正是分不清这个(旧实现的误报源)。槽身份
        // 让内层 bind 是独立实体,污染落在被写的那个 slot 上。
        val src = """
            fun f(tag: string) -> i32 {
                var s: [string] = array(1)
                if tag == "a" { var s: [string] = array(1)
                    s[0] = "X" + tag }
                return len(s[0])
            }
        """.trimIndent()
        val program = lumos.entry.Compiler().lowerToCore(src)
        val fn = program.functions.single { it.name == "f" }
        val table = lumos.core.passes.NoHeap(program).regionFacts(program, fn)
        val binds = collectBinds(fn.body).filter { it.name == "s" }
        assertEquals(2, binds.size, "外层 s 与分支内影子 s 各一个绑定")
        // 文档序:先出现的是外层绑定,分支内的是影子(span 行号不可靠——
        // 源码串的前导换行会让行号平移,曾据此选错绑定)。
        val outer = binds.first()
        val inner = binds.last()
        // 任一语句入口事实里:内层 slot 应带 holdTaint(被元素写污染),
        // 外层 slot 不得带(它的元素从未被写 region 值)。
        val anyTainted = table.values.any { inner.slotId!! in it.holdTaint }
        val outerTainted = table.values.any { outer.slotId!! in it.holdTaint }
        assertTrue(anyTainted, "影子绑定的元素写必须污染它自己的 slot")
        assertTrue(!outerTainted, "外层绑定不得被影子绑定的写入污染(名字键实现的旧误报)")
    }

    @Test
    fun regionMultipleMaterializePositionsAllMaterialized() {
        // 回归:物化位置集合曾用 data class 哈希的 LinkedHashSet,CoreOwnershipLastUse
        // 改写 CoreNameExpr.move 后 hashCode 变化,集合大小 >=2 时 contains 恒 false,
        // rt_region_materialize 不发射 → 外部容器拿到悬垂 region 指针。
        val src = """
            @mem("region")
            fun fill(inout out: [[i32]], n: i32) -> i32 {
                var xs = array(n)
                xs[0] = n
                var ys = array(n)
                ys[0] = n + 1
                out[0] = xs
                out[1] = ys
                return 0
            }
            act main -> i32 {
                var out: [[i32]] = array(2)
                fill(out, 4)
                print(out[0][0])
                print(out[1][0])
                return 0
            }
        """.trimIndent()
        run(src) expect "4\n5\n"
        val body = ir(src).substringAfter("fn_fill").substringBefore("\n}")
        val count = Regex("call .*@rt_region_materialize").findAll(body).count()
        assertTrue(count >= 2, "两个物化位点都应发射 rt_region_materialize(实际 $count):$body")
    }

    @Test
    fun regionNestedArrayEscapeIsRejected() {
        // 回归:isShallowCopySafe 曾对 Array 递归,嵌套数组被判可浅拷贝;
        // rt_region_materialize 只 memcpy 外层,内层指针仍指向 region → 悬垂。
        rejects(
            """
            fun take(a: [[i32]]) -> i32 { return a[0][0] }
            @mem("region")
            fun f(n: i32) -> i32 {
                var xs: [[i32]] = array(1)
                xs[0] = array(n)
                return take(xs)
            }
            act main -> i32 { print(f(4)) ; return 0 }
            """,
            "浅拷贝不安全",
        )
    }

    private fun collectBinds(block: lumos.ast.core.CoreBlock): List<lumos.ast.core.CoreBindStmt> {
        val out = mutableListOf<lumos.ast.core.CoreBindStmt>()
        object : lumos.core.passes.CoreWalk() {
            override fun walkStmt(stmt: lumos.ast.core.CoreStmt) {
                if (stmt is lumos.ast.core.CoreBindStmt) out += stmt
                super.walkStmt(stmt)
            }
        }.walkBlock(block)
        return out
    }

    /** 取函数体内第一个 while 语句(测试辅助)。 */
    private fun collectWhile(block: lumos.ast.core.CoreBlock): lumos.ast.core.CoreWhileStmt {
        var found: lumos.ast.core.CoreWhileStmt? = null
        object : lumos.core.passes.CoreWalk() {
            override fun walkStmt(stmt: lumos.ast.core.CoreStmt) {
                if (stmt is lumos.ast.core.CoreWhileStmt && found == null) found = stmt
                super.walkStmt(stmt)
            }
        }.walkBlock(block)
        return found ?: error("未找到 while 语句")
    }

    @Test
    fun testCaseCountGuard() {
        // 用例数核对(见 LumosTest.assertTestCaseCount):本类新增测试必须同步
        // +1——被误嵌进上一个方法体的局部函数不会被 JUnit 发现(曾让两个
        // map_grow 回归"绿"而从未执行,BUILD SUCCESSFUL 是假象)。
        assertTestCaseCount(23)
    }
}

