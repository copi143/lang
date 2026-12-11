package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 闭包捕获的 env 布局（EnvCaptureLayout）：env 是 8 字节槽的栅格，聚合（Result、
 * 动态界视图）按字段拆开逐槽存放，128 位标量占 2 槽；带引用语义载荷的 Result 捕获
 * 由 env 持有一份引用（构造点按 tag retain、drop 按同一 tag 释放）。
 *
 * 此前捕获值整体写入「一个」槽：Result / 128 位整数 / 动态界视图溢进邻槽与 env 之外
 * （后写的捕获覆盖它的字段，载荷指针读到 env 之外的堆垃圾）；栈闭包则按「捕获序号 ×
 * 结构体大小」寻址，第二个捕获起写到 env 块之外。捕获顺序还取自 IdentityHashMap 的
 * 迭代序——同一 JVM 内每次编译都不同。
 */
class ClosureCaptureTest : LumosTest() {

    /** Result[string, E] 的构造与按分支取值。 */
    private val resultHelpers = """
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
    """

    @Test
    // Result {tag, ok, err} 夹在两个 string 捕获之间:三个字段各在自己的槽里。
    fun resultCaptureKeepsItsFields() {
        this run """
        $resultHelpers
        act main() -> i32 {
            val a = "aaaa"
            val r = (f(0) as Result)
            val c = "cccccc"
            val g = lambda { -> probe(r) + len(a) + len(c) }
            print(g())
            return 0
        }
        """ expect "14\n"
    }

    @Test
    fun resultCaptureReadsBothBranches() {
        this run """
        $resultHelpers
        act main() -> i32 {
            val ok = (f(1) as Result)
            val err = (f(0) as Result)
            val g = lambda { *k: i32 -> probe(if k == 0 { ok } else { err }) }
            print(g(0))
            print(g(1))
            print(g(0))
            return 0
        }
        """ expect "2\n4\n2\n"
    }

    @Test
    // 载荷全是纯值的 Result:env 不持有引用,闭包不配 drop 函数。
    fun valueOnlyResultCaptureNeedsNoDrop() {
        val src = """
        variant Code { bad, worse }
        fun f(k: i32) -> i32 or Code {
            if k == 0 { fail Code.worse }
            return k
        }
        fun code(r: Result[i32, Code]) -> i32 {
            return match r {
                Result.ok(b) => b
                Result.err(e) => -7
            }
        }
        act main() -> i32 {
            val a = 1
            val r = (f(0) as Result)
            val c = 2
            val g = lambda { -> code(r) + a + c }
            print(g())
            return 0
        }
        """
        this run src expect "-4\n"
        val ir = Compiler().emitLlvm(src, "test.lm")
        assertEquals(false, "fn_drop" in ir, "纯值载荷的 Result 捕获不需要 drop 函数")
    }

    @Test
    // 闭包经返回值活得比被捕获的绑定久:env 持有载荷引用,绑定出作用域后仍然有效。
    fun capturedResultOutlivesItsBinding() {
        this run """
        $resultHelpers
        act make(k: i32) -> fun() -> i32 {
            val r = (f(k) as Result)
            return lambda { -> probe(r) }
        }
        act main() -> i32 {
            val g = make(0)
            print(g())
            val h = make(1)
            print(h())
            print(g())
            return 0
        }
        """ expect "4\n2\n4\n"
    }

    @Test
    // 内层 lambda 经外层 lambda 的 env 再捕获 Result。
    fun resultCapturePassesThroughNestedLambda() {
        this run """
        $resultHelpers
        act make(k: i32) -> fun() -> fun() -> i32 {
            val r = (f(k) as Result)
            val m = 3
            return lambda { -> lambda { -> probe(r) * m } }
        }
        act main() -> i32 {
            val outer = make(0)
            val inner = outer()
            print(inner())
            return 0
        }
        """ expect "12\n"
    }

    @Test
    // 循环里每轮新建的闭包捕获本轮的 Result。
    fun resultCapturePerIteration() {
        this run """
        $resultHelpers
        act main() -> i32 {
            var i = 0
            var acc = 0
            while i < 50 {
                val k = i
                val r = (f(k - k / 2 * 2) as Result)
                val g = lambda { -> probe(r) }
                acc = acc + g()
                i = i + 1
            }
            print(acc)
            return 0
        }
        """ expect "150\n"
    }

    @Test
    // 与跨 lambda 的循环跳转共存:env = 循环控制帧指针槽 + Result 的三个槽。
    fun resultCaptureAlongsideLoopControlSlot() {
        this run """
        $resultHelpers
        act each(xs: []i32, f: act(i32) -> unit) { for x in xs { f(x) } }
        act pick() -> i32 {
            val r = (f(0) as Result)
            var i = 0
            while i < 3 {
                i = i + 1
                each(#[1, 0, 2]) { *x ->
                    if probe(r) == 4 && x == 0 { break }
                    print(x)
                }
                print(900 + i)
            }
            return probe(r)
        }
        act main() -> i32 {
            print(pick())
            return 0
        }
        """ expect "1\n4\n"
    }

    @Test
    // 与非局部 return 的目标帧指针槽共存。
    fun resultCaptureAlongsideNonLocalExitSlot() {
        this run """
        $resultHelpers
        act run(f: act() -> unit) -> unit { f() }
        act pick() -> i32 {
            val r = (f(0) as Result)
            run { -> if probe(r) == 4 { return probe(r) } }
            return 0
        }
        act main() -> i32 {
            print(pick())
            return 0
        }
        """ expect "4\n"
    }

    @Test
    // 128 位整数占 2 槽:后面的捕获不再覆盖它的高半部分(堆闭包)。
    fun wideScalarCaptureDoesNotClobberNeighbours() {
        this run """
        act main() -> i32 {
            val big = 5'i128 << 100'i32
            val a = "aaaa"
            val g = lambda { -> if len(a) == 4 { big } else { 0'i128 } }
            print((g() >> 100'i32) to i64)
            print(len(a))
            return 0
        }
        """ expect "5\n4\n"
    }

    @Test
    // 栈闭包(全部标量捕获):多个捕获各在自己的槽里。
    fun stackClosureLaysOutEachCaptureInItsOwnSlot() {
        this run """
        act main() -> i32 {
            val k = 3'i64
            val m = 5'i64
            val f = lambda { *x: i64 -> x * k + m }
            print(f(7'i64))
            return 0
        }
        """ expect "26\n"
        this run """
        act main() -> i32 {
            val big = 5'i128 << 100'i32
            val n = 7'i64
            val f = lambda { *x: i128 -> x + big + (n as i128) }
            print((f(1'i128) >> 100'i32) to i64)
            print(n)
            return 0
        }
        """ expect "5\n7\n"
        this run """
        act main() -> i32 {
            val a = 1'i64
            val b = 2.5
            val c = 3
            val d = 4'u8
            val f = lambda { *x: i32 -> (x + c + (d as i32)) * (a to i32) + ((b * 2.0) to i32) }
            print(f(10))
            print(a)
            print(b)
            return 0
        }
        """ expect "22\n1\n2.5\n"
    }

    @Test
    // 动态界视图是 {addr, len} 胖指针:按两个字段落槽,地址与界都不被相邻捕获覆盖。
    fun dynamicViewCaptureKeepsAddressAndBound() {
        this run """
        @rawmem act main -> i32 {
            var xs = array(4)
            xs[0] = 10
            xs[1] = 20
            xs[2] = 30
            xs[3] = 40
            val v = view(xs, 4)
            val k = 100
            val g = lambda { -> v[1] + v[2] + k }
            print(g())
            print(k)
            return 0
        }
        """ expect "150\n100\n"
    }

    @Test
    fun mixedWideCaptures() {
        this run """
        $resultHelpers
        act main() -> i32 {
            val s = "abcdefgh"
            val big = 5'i128 << 100'i32
            val r = (f(0) as Result)
            val n = 7'i64
            val r2 = (f(1) as Result)
            val k = 11
            val h = lambda {
                -> probe(r) + probe(r2) + k + len(s) + ((n + (k as i64) + ((big >> 100'i32) to i64)) to i32)
            }
            print(h())
            return 0
        }
        """ expect "48\n"
    }

    @Test
    // 捕获顺序 = 首个使用点的顺序:同一 JVM 内重复编译产物逐字节相同
    // (此前取自 IdentityHashMap 的迭代序,每次编译都不同)。
    fun captureOrderIsDeterministic() {
        val src = """
        act main() -> i32 {
            val a = 1
            val b = 2
            val c = 3
            val d = 4
            val e = 5
            val f6 = 6
            val g7 = 7
            val h8 = 8
            val apply = lambda { *x: i32 -> h8 + g7 + f6 + e + d + c + b + a + x }
            var fs: [](act(i32) -> i32) = array(2)
            fs[0] = apply
            print(fs[0](100))
            return 0
        }
        """.trimIndent()
        this run src expect "136\n"
        val first = Compiler().emitLlvm(src, "test.lm")
        repeat(4) { assertEquals(first, Compiler().emitLlvm(src, "test.lm")) }
    }
}
