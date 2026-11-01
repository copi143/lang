package lang

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

/** LLVM IR 结构级回归：默认后端生成的关键约定。 */
class LlvmIrTest {
    private fun ir(src: String): String = Compiler().emitLlvmViaCore(src)

    @Test
    fun unitFunctionUsesVoidReturn() {
        val out = ir(
            """
            act f() -> Unit { print(1) }
            act main -> i32 {
                f()
                return 0
            }
            """.trimIndent(),
        )
        assertTrue("define void @fn_f()" in out, out)
    }

    @Test
    fun lambdaUsesClosureAbi() {
        val out = ir(
            """
            act main -> i32 {
                val f = { x: i32 -> x + 1 }
                print(f(2))
                return 0
            }
            """.trimIndent(),
        )
        assertTrue("define i32 @lambda_0(ptr %0, i32 %1)" in out, out)
        assertTrue("@rt_new_closure" in out, out)
        assertTrue("call.indirect" in out, out)
    }

    @Test
    fun nonLocalExitUsesExplicitPropagation() {
        val out = ir(
            """
            act run(f: act() -> Unit) -> Unit { f() }
            act outer() -> i32 {
                run({ -> return 1 })
                return 0
            }
            act main -> i32 {
                print(outer())
                return 0
            }
            """.trimIndent(),
        )
        assertTrue("NlRet_fn_outer" in out, out)
        assertTrue("@rt_nl_pending" in out, out)
        assertTrue("setjmp" !in out, out)
        assertTrue("longjmp" !in out, out)
    }

    @Test
    fun flatStructAvoidsBoxing() {
        val out = ir(
            """
            struct Point { x: i32 y: i32 }
            act main -> i32 {
                var p = Point { x: 1, y: 2 }
                p.x = 3
                print(p.x + p.y)
                return 0
            }
            """.trimIndent(),
        )
        val main = out.substringAfter("define i32 @fn_main").substringBefore("\n}")
        assertTrue("%Flat_P" in main, main)
        assertTrue("@rt_new_record" !in main, main)
    }

    @Test
    fun allExamplesProduceVerifiedIr() {
        val files = Files.list(Path.of("examples")).use {
            it.filter { p -> p.toString().endsWith(".lang") }.toList()
        }
        check(files.isNotEmpty())
        for (file in files.sorted()) {
            val out = Compiler().emitLlvmViaCore(file.toFile().readText(), file.toString())
            assertTrue("define " in out, "example ${file.fileName} 没有生成函数")
        }
    }
}
