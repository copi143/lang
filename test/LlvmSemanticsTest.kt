package lang

import kotlin.test.Test
import kotlin.test.assertEquals

/** 默认 LLVM 后端的端到端语义覆盖，不依赖 C 后端作为期望值来源。 */
class LlvmSemanticsTest {
    private fun runs(src: String, expected: String) {
        assertEquals(expected, LlvmTestSupport.run(src))
    }

    @Test
    fun floatAndCharBuiltins() {
        runs(
            """
            act main -> i32 {
                print(2.5_f64 + 0.5)
                print(codepoint('A'))
                print(chr(20013))
                return 0
            }
            """.trimIndent(),
            "3\n65\n中\n",
        )
    }

    @Test
    fun recursionAndShortCircuit() {
        runs(
            """
            fun fact(n: i32) -> i32 {
                if n <= 1 { return 1 }
                return n * fact(n - 1)
            }
            fun dead() -> i32 { return 1 }
            act main -> i32 {
                print(fact(5))
                print(if false && dead() == 1 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "120\n0\n",
        )
    }

    @Test
    fun flatStructVarWriteback() {
        runs(
            """
            struct Point { x: i32 y: i32 }
            fun add(var p: Point, n: i32) {
                p.x = p.x + n
                p.y = p.y + n
            }
            act main -> i32 {
                var p = Point { x: 1, y: 2 }
                add(p, 10)
                print(p.x)
                print(p.y)
                return 0
            }
            """.trimIndent(),
            "11\n12\n",
        )
    }

    @Test
    fun mixedStructCopyOnWrite() {
        runs(
            """
            struct Box { n: i32 s: string }
            act main -> i32 {
                var a = Box { n: 1, s: "a" }
                var b = a
                b.s = "b"
                b.n = 2
                print(a.s)
                print(a.n)
                print(b.s)
                print(b.n)
                return 0
            }
            """.trimIndent(),
            "a\n1\nb\n2\n",
        )
    }

    @Test
    fun payloadEnumMatch() {
        runs(
            """
            enum Val { none, some(i32) }
            fun get(v: Val) -> i32 {
                return match v {
                    none => 0
                    some(x) => x
                }
            }
            act main -> i32 {
                print(get(some(42)))
                print(get(none))
                return 0
            }
            """.trimIndent(),
            "42\n0\n",
        )
    }

    @Test
    fun arrayCowAndForEachBreak() {
        runs(
            """
            act main -> i32 {
                var a = array(4)
                a[0] = 1
                a[1] = 2
                a[2] = 3
                a[3] = 4
                var b = a
                b[0] = 9
                var s = 0
                for x in a {
                    if x == 3 { break }
                    s = s + x
                }
                print(a[0])
                print(b[0])
                print(s)
                return 0
            }
            """.trimIndent(),
            "1\n9\n3\n",
        )
    }

    @Test
    fun resultWrapAndFail() {
        runs(
            """
            enum Err { bad }
            fun f(n: i32) -> i32 or Err {
                if n < 0 { fail bad }
                return n * 2
            }
            act main -> i32 {
                print(f(4) or -1)
                print(f(-1) or -1)
                val r = wrap f(3)
                print(r or -1)
                return 0
            }
            """.trimIndent(),
            "8\n-1\n6\n",
        )
    }

    @Test
    fun nestedClosureCapture() {
        runs(
            """
            act main -> i32 {
                val x = 10
                val f = { y: i32 ->
                    val g = { z: i32 -> x + y + z }
                    g(1)
                }
                print(f(2))
                return 0
            }
            """.trimIndent(),
            "13\n",
        )
    }

    @Test
    fun returnedLambdaKeepsCapture() {
        runs(
            """
            fun maker(n: i32) -> fun(i32) -> i32 {
                return { x: i32 -> n + x }
            }
            act main -> i32 {
                val f = maker(5)
                print(f(3))
                return 0
            }
            """.trimIndent(),
            "8\n",
        )
    }

    @Test
    fun nonLocalFailThroughForEach() {
        runs(
            """
            act forEach(xs: []i32, f: act(i32) -> Unit) -> Unit {
                var i = 0
                val n = len(xs)
                while i < n {
                    f(xs[i])
                    i = i + 1
                }
            }
            enum Err { bad }
            act check(xs: []i32) -> i32 or Err {
                forEach(xs, { n: i32 -> if n < 0 { fail bad } })
                return 0
            }
            act main -> i32 {
                var xs = array(3)
                xs[0] = 1
                xs[1] = -2
                xs[2] = 3
                print(check(xs) or -1)
                return 0
            }
            """.trimIndent(),
            "-1\n",
        )
    }

    @Test
    fun unicodeStringIndexAndBytes() {
        runs(
            """
            act main -> i32 {
                val s = "hé"
                print(len(s))
                print(s[1])
                print(len(bytes(s)))
                val t = "中"
                for ch in t {
                    print(codepoint(ch))
                }
                return 0
            }
            """.trimIndent(),
            "2\né\n3\n20013\n",
        )
    }

    @Test
    fun unitEarlyReturnStopsLoop() {
        runs(
            """
            act stopAt(n: i32) -> Unit {
                var i = 0
                while true {
                    if i == n { return }
                    i = i + 1
                }
            }
            act main -> i32 {
                stopAt(3)
                print(3)
                return 0
            }
            """.trimIndent(),
            "3\n",
        )
    }

    @Test
    fun shadowedVarParameterStillWritesBackParameter() {
        runs(
            """
            act set(var n: i32) -> Unit {
                n = 7
                if true {
                    val n = 99
                    return
                }
            }
            act main -> i32 {
                var n = 2
                set(n)
                print(n)
                return 0
            }
            """.trimIndent(),
            "7\n",
        )
    }

    @Test
    fun failableVarStringWritebackRollsBack() {
        runs(
            """
            struct Box { s: string }
            enum Err { bad }
            fun set(var b: Box) -> i32 or Err {
                b.s = "new"
                fail bad
            }
            act main -> i32 {
                var b = Box { s: "old" }
                print(set(b) or -1)
                print(b.s)
                return 0
            }
            """.trimIndent(),
            "-1\nold\n",
        )
    }
}
