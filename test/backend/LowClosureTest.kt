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
        // 创建点：本帧调用的 lambda 走无头栈闭包（F1c）——[fn, env,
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
        assertTrue(cs.none { it?.startsWith("rt_closure_") == true }, "闭包 fn/env 应内联拆解:$cs")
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

    // Result 捕获:{tag, ok, err} 逐字段落槽(3 槽),其后的捕获顺延;构造点按 tag
    // retain 有效载荷,drop 按同一 tag 释放。
    @Test
    fun resultCaptureIsLaidOutPerFieldWithOwnedPayload() {
        val fns = lower(
            """
            variant E { bad(string) }
            act f(k: i32) -> string or E {
                if k == 0 { fail E.bad("boom") }
                return "ok"
            }
            fun probe(r: Result[string, E]) -> i32 {
                return match r {
                    Result.ok(b) => len(b)
                    Result.err(e) => -1
                }
            }
            act main() -> i32 {
                val r = (f(0) as Result)
                val s = "tail"
                val g = lambda { -> probe(r) + len(s) }
                print(g())
                return 0
            }
            """.trimIndent(),
        )
        val main = fns.single { it.name == "main" }
        val create = main.blocks.flatMap { it.instructions }.filterIsInstance<LowClosureCreate>().single()
        val ptr = LowType.Ptr(null)
        assertEquals(4, create.envSlots, "Result 占 3 槽 + string 占 1 槽")
        assertEquals(listOf(0, 1, 2, 3), create.captures.map { it.slot })
        assertEquals(listOf(LowI32, ptr, ptr, ptr), create.captures.map { it.type })
        assertTrue(create.dropFn != null, "带引用载荷的 Result 捕获需要 drop 函数")
        // lambda 体按同样的槽位逐字段重组。
        val body = fns.single { it.isClosureBody }
        assertEquals(listOf(0, 1, 2, 3), body.blocks.flatMap { it.instructions }.filterIsInstance<LowEnvLoad>().map { it.index })
        // drop:tag 三分支(ok / err 各释放一个载荷字段)+ 末尾释放 string。
        val drop = fns.single { it.name.startsWith("drop.") }
        assertEquals(4, drop.blocks.size)
        assertEquals(3, drop.blocks.flatMap { it.instructions }.count { it is LowRelease })
    }

    // 128 位捕获占连续 2 槽:捕获顺序是首个使用点的顺序(a 在条件里先出现,占 0 号槽),
    // 128 位捕获自 1 号槽起占 2 槽——env 共 3 槽。
    @Test
    fun wideScalarCaptureSpansTwoSlots() {
        val fns = lower(
            """
            act main() -> i32 {
                val big = 5'i128 << 100'i32
                val a = "aaaa"
                val g = lambda { -> if len(a) == 4 { big } else { 0'i128 } }
                print((g() >> 100'i32) to i64)
                return 0
            }
            """.trimIndent(),
        )
        val main = fns.single { it.name == "main" }
        val create = main.blocks.flatMap { it.instructions }.filterIsInstance<LowClosureCreate>().single()
        assertEquals(3, create.envSlots)
        assertEquals(listOf(0, 1), create.captures.map { it.slot })
        assertEquals(listOf(LowType.Ptr(null), LowType.Int(128)), create.captures.map { it.type })
    }

    // 栈闭包的 env 是 8 字节槽栅格:每个捕获写在自己的槽(此前按「序号 × 结构体大小」
    // 寻址,第二个捕获起写到块外)。
    @Test
    fun stackClosureEnvIsASlotGrid() {
        val fns = lower(
            """
            act main() -> i32 {
                val k = 3'i64
                val m = 5'i64
                val f = lambda { *x: i64 -> x * k + m }
                print(f(7'i64))
                return 0
            }
            """.trimIndent(),
        )
        val main = fns.single { it.name == "main" }
        val envAlloca = main.blocks.flatMap { it.instructions }.filterIsInstance<LowAlloca>().single { it.name == "env.stk" }
        assertEquals(LowType.Struct("env\$stk", listOf(LowI64, LowI64)), envAlloca.type)
        val byteOffsets = main.blocks.flatMap { it.instructions }.filterIsInstance<LowGep>()
            .filter { it.byteIndexed }
            .mapNotNull { (it.indices.single() as? LowConstInt)?.value }
        assertTrue(byteOffsets.containsAll(listOf(0L, 8L)), "两个捕获应分别写入字节偏移 0 与 8:$byteOffsets")
    }
}
