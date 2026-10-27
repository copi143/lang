package lang

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * LLVM 后端非局部 return/fail 的清理与写回语义。
 *
 * C 对照后端仍用 setjmp/longjmp，跳过目标帧已进入作用域的清理与写回；
 * 这些用例只验证默认 LLVM 后端的显式传播实现。
 */
class LlvmNonLocalExitTest {
    private fun runLlvm(src: String): String {
        val dir = Files.createTempDirectory("langc-nl")
        try {
            val srcFile = dir.resolve("test.lang")
            srcFile.toFile().writeText(src)
            val bin = dir.resolve("out")
            Compiler().compileToBinary(srcFile, bin, Backend.LLVM)
            val run = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = run.inputStream.readBytes().decodeToString()
            val code = run.waitFor()
            check(code == 0) { "program failed (exit $code):\n$out" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun nonLocalReturnCommitsObjectVarWriteback() {
        val src = """
            struct Point { x: i32 name: string }
            enum Err { boom }
            act run(f: act() -> Unit) -> Unit { f() }
            act bump(var p: Point) -> i32 or Err {
                p.x = p.x + 10
                p.name = "b"
                val n = p.x
                run({ -> return n })
                return 0
            }
            act main -> i32 {
                var p = Point { x: 1, name: "a" }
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
            struct Point { x: i32 name: string }
            enum Err { boom }
            act run(f: act() -> Unit) -> Unit { f() }
            act bump(var p: Point) -> i32 or Err {
                val local = p.name
                p.x = p.x + 10
                p.name = "b"
                run({ -> if len(local) > 0 { fail boom } })
                return 0
            }
            act main -> i32 {
                var p = Point { x: 1, name: "a" }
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
            struct Box { text: string }
            act run(f: act() -> Unit) -> Unit { f() }
            act keep(b: Box) -> i32 {
                val local = b.text
                run({ -> return len(local) })
                return 0
            }
            act main -> i32 {
                var b = Box { text: "hello" }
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
            struct P { x: i32 }
            act mid(var q: P, f: act() -> Unit) -> Unit {
                q.x = 100
                f()
            }
            act outer(var p: P) -> i32 {
                mid(p, { -> return 5 })
                return 0
            }
            act main -> i32 {
                var p = P { x: 1 }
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
            enum Err { boom }
            act run(f: act() -> Unit) -> Unit { f() }
            act bump(var n: i32) -> i32 or Err {
                n = n + 10
                val v = n
                run({ -> return v })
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
            act run(f: act() -> Unit) -> Unit { f() }
            act bump(var n: i32) -> Unit {
                n = n + 10
                run({ -> return })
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
}
