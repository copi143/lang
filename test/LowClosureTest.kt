package lumos

import lumos.entry.Compiler
import lumos.ast.low.*
import lumos.core.lowering.CoreToLow
import lumos.low.LowCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** P3 闭包转换：lambda lifting、环境捕获、drop、函数值调用与具名函数值适配。 */
class LowClosureTest {
    private fun lower(src: String): List<LowFunction> {
        val low = CoreToLow().lower(Compiler().lowerToCore(src))
        LowCheck(low).check()
        return low.functions
    }

    private fun calls(f: LowFunction) =
        f.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
            .map { (it.callee as? LowFuncRef)?.name }

    @Test
    fun lambdaLiftsToClosureBodyWithEnvParam() {
        val fns = lower(
            """
            act main -> i32 {
                val k = 10
                val g = lambda { *x: i32 -> x + k }
                val y = g(5)
                return y
            }
            """.trimIndent(),
        )
        val lambda = fns.single { it.isClosureBody }
        assertEquals(listOf("env", "x"), lambda.params.map { it.name })
        // 捕获 k：entry 快照进本地槽。
        assertTrue(
            lambda.blocks.single().instructions.any { it is LowEnvLoad },
            "lambda 体内应经 EnvLoad 读取捕获",
        )
        // 创建点：本帧调用的 lambda 走栈闭包（F1c）——[i128 伪头, fn, env,
        // drop] 的 alloca + 字段直存，零 LowClosureCreate（堆闭包零分配）；
        // 标量捕获不需要 drop。
        val main = fns.single { it.name == "main" }
        val mainInsts = main.blocks.flatMap { it.instructions }
        assertTrue(
            mainInsts.none { it is LowClosureCreate },
            "本帧调用的 lambda 不应创建堆闭包",
        )
        assertTrue(
            mainInsts.any {
                it is LowAlloca && it.type is LowType.Struct &&
                        (it.type as LowType.Struct).name.startsWith("closure\$stk")
            },
            "栈化 lambda 应有栈闭包块",
        )
    }

    @Test
    fun objectCaptureRetainsAndGetsDropFunction() {
        val fns = lower(
            """
            act main -> i32 {
                val s = "cap"
                val w = lambda { -> len(s) }
                val n = w()
                return n
            }
            """.trimIndent(),
        )
        val main = fns.single { it.name == "main" }
        // 对象捕获：构造点 retain 一份，引用归 env。
        assertTrue(main.blocks.flatMap { it.instructions }.any { it is LowRetain })
        // drop 函数释放 env 中的对象捕获。
        val drop = fns.single { it.name.startsWith("drop.") }
        assertTrue(drop.blocks.single().instructions.any { it is LowEnvLoad })
        assertTrue(drop.blocks.single().instructions.any { it is LowRelease })
    }

    @Test
    fun functionValueCallSplitsClosureAndCallsIndirect() {
        val fns = lower(
            """
            act main -> i32 {
                val g = lambda { *x: i32 -> x * 2 }
                val y = g(21)
                return y
            }
            """.trimIndent(),
        )
        val main = fns.single { it.name == "main" }
        val cs = calls(main)
        assertTrue("rt_closure_fn" in cs)
        assertTrue("rt_closure_env" in cs)
        assertTrue(
            main.blocks.flatMap { it.instructions }.any { it is LowCallIndirect },
            "函数值调用应经 LowCallIndirect",
        )
    }

    @Test
    fun namedFunctionValueLiftsAdapterClosure() {
        val fns = lower(
            """
            fun twice(n: i32) -> i32 { return n * 2 }
            act main -> i32 {
                val f = twice
                val y = f(21)
                return y
            }
            """.trimIndent(),
        )
        val adapter = fns.single { it.name.startsWith("adapter.") }
        // 适配器转发调用具名函数。
        assertTrue("twice" in calls(adapter))
        val main = fns.single { it.name == "main" }
        assertTrue(main.blocks.flatMap { it.instructions }.any { it is LowClosureCreate })
    }

    @Test
    fun leaveLowersToLambdaFrameReturn() {
        val fns = lower(
            """
            act main -> i32 {
                val f = lambda { *x: i32 ->
                    if x < 0 { leave 0 }
                    x
                }
                val a = f(-1)
                val b = f(1)
                return a + b
            }
            """.trimIndent(),
        )
        val lambda = fns.single { it.isClosureBody }
        // leave 是 lambda 帧的提前返回：至少两个 return 终结（leave + 尾表达式）。
        assertTrue(lambda.blocks.count { it.terminator is LowReturn } >= 2)
    }

    @Test
    fun nestedLambdaCapturesThroughOuterEnv() {
        val fns = lower(
            """
            act main -> i32 {
                val k = 3
                val outer = lambda { *x: i32 ->
                    lambda { *y: i32 -> x + y + k }
                }
                val inner = outer(1)
                val z = inner(2)
                return z
            }
            """.trimIndent(),
        )
        val lambdas = fns.filter { it.isClosureBody }
        assertEquals(2, lambdas.size)
        // 内层 lambda 同时捕获外层参数 x 与 main 的 k。
        val inner = lambdas.single { it.params.map { it.name } == listOf("env", "y") }
        val envLoads = inner.blocks.single().instructions.filterIsInstance<LowEnvLoad>()
        assertEquals(2, envLoads.size)
    }
}
