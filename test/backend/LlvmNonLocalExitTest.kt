package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * LLVM 后端非局部 return/fail 的清理与写回语义。
 *
 * 这些用例只验证 LLVM 后端的显式传播实现。
 */
class LlvmNonLocalExitTest {
    private fun runLlvm(src: String): String = LlvmTestSupport.jitRun(src)

    @Test
    fun nonLocalReturnCommitsObjectVarWriteback() {
        val src = """
            struct Point {x: i32, name: string}
            variant Err {boom}
            act run(f: act() -> unit) -> unit { f() }
            act bump(inout p: Point) -> i32 or Err {
                p.x = p.x + 10
                p.name = "b"
                val n = p.x
                run { -> return n }
                return 0
            }
            act main -> i32 {
                var p = Point#{ x: 1, name: "a" }
                print(bump(p) or -1)
                print(p.x)
                print(p.name)
                return 0
            }
        """.trimIndent()
        assertEquals("11\n11\nb\n", runLlvm(src))
    }

    @Test
    fun nonLocalFailRollsBackObjectVarWriteback() {
        val src = """
            struct Point {x: i32, name: string}
            variant Err {boom}
            act run(f: act() -> unit) -> unit { f() }
            act bump(inout p: Point) -> i32 or Err {
                val local = p.name
                p.x = p.x + 10
                p.name = "b"
                run { -> if len(local) > 0 { fail boom } }
                return 0
            }
            act main -> i32 {
                var p = Point#{ x: 1, name: "a" }
                print(bump(p) or -1)
                print(p.x)
                print(p.name)
                return 0
            }
        """.trimIndent()
        assertEquals("-1\n1\na\n", runLlvm(src))
    }

    @Test
    fun nonLocalExitCleansTargetAndLambdaLocals() {
        // local 同时被 lambda 捕获（环境持有一份）和 keep 的局部绑定持有；
        // 非局部退出后两边都应各释放一次，b.text 的别名仍然有效。
        val src = """
            struct Box {text: string}
            act run(f: act() -> unit) -> unit { f() }
            act keep(b: Box) -> i32 {
                val local = b.text
                run { -> return len(local) }
                return 0
            }
            act main -> i32 {
                var b = Box#{ text: "hello" }
                var i = 0
                while i < 3 {
                    print(keep(b))
                    i = i + 1
                }
                print(b.text)
                return 0
            }
        """.trimIndent()
        assertEquals("5\n5\n5\nhello\n", runLlvm(src))
    }

    @Test
    fun nonLocalExitDiscardsUnfinishedIntermediateVarWriteback() {
        // mid 被非局部退出展开，没有正常返回，因此它的 var 参数修改不提交。
        val src = """
            struct P {x: i32}
            act mid(inout q: P, f: act() -> unit) -> unit {
                q.x = 100
                f()
            }
            act outer(inout p: P) -> i32 {
                mid(p) { -> return 5 }
                return 0
            }
            act main -> i32 {
                var p = P#{ x: 1 }
                print(outer(p))
                print(p.x)
                return 0
            }
        """.trimIndent()
        assertEquals("5\n1\n", runLlvm(src))
    }

    @Test
    fun nonLocalReturnCommitsScalarVarWriteback() {
        val src = """
            variant Err {boom}
            act run(f: act() -> unit) -> unit { f() }
            act bump(inout n: i32) -> i32 or Err {
                n = n + 10
                val v = n
                run { -> return v }
                return 0
            }
            act main -> i32 {
                var x = 1
                print(bump(x) or -1)
                print(x)
                return 0
            }
        """.trimIndent()
        assertEquals("11\n11\n", runLlvm(src))
    }

    @Test
    fun nonLocalUnitReturnCommitsVarWriteback() {
        val src = """
            act run(f: act() -> unit) -> unit { f() }
            act bump(inout n: i32) -> unit {
                n = n + 10
                run { -> return }
            }
            act main -> i32 {
                var x = 1
                bump(x)
                print(x)
                return 0
            }
        """.trimIndent()
        assertEquals("11\n", runLlvm(src))
    }

    @Test
    fun loopJumpDiscardsUnfinishedIntermediateVarWriteback() {
        // 在 main 的循环里创建的回调经 mid 调用,其中的 break 展开 mid（与非局部 return
        // 同纪律）：mid 没有正常返回,它的 var 参数修改不提交。
        val src = """
            act mid(inout n: i32, f: act(i32) -> unit) -> unit {
                n = n + 10
                f(0)
                n = n + 100
            }
            act main -> i32 {
                var i = 0
                while i < 2 {
                    i = i + 1
                    mid(i) { *x -> if x == 0 { break } }
                }
                print(i)
                return 0
            }
        """.trimIndent()
        assertEquals("1\n", runLlvm(src))
    }

    @Test
    fun loopJumpContinueDiscardsUnfinishedIntermediateVarWriteback() {
        val src = """
            act mid(inout n: i32, f: act(i32) -> unit) -> unit {
                n = n + 10
                f(0)
                n = n + 100
            }
            act main -> i32 {
                var i = 0
                while i < 2 {
                    i = i + 1
                    mid(i) { *x -> if x == 0 { continue } }
                }
                print(i)
                return 0
            }
        """.trimIndent()
        assertEquals("2\n", runLlvm(src))
    }

    @Test
    fun loopJumpReleasesOwnedValuesAlongTheWay() {
        // 跳转路径上：lambda 帧里的 t、each 的 for 变量、循环体内的 b 各释放一次。
        val src = """
            struct Box {s: string}
            fun mk(s: string) -> Box { return Box#{ s: s } }
            act each(xs: [i32], f: act(i32) -> unit) { for x in xs { f(x) } }
            act main -> i32 {
                var i = 0
                while i < 50 {
                    i = i + 1
                    val b = mk("iter")
                    each(#[1, 0]) { *x ->
                        val t = mk("inner")
                        if x == 0 { break }
                        print(len(b.s) + len(t.s))
                    }
                }
                print(len(mk("after").s) + i)
                return 0
            }
        """.trimIndent()
        assertEquals("9\n6\n", runLlvm(src))
    }
}
