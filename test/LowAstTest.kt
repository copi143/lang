package lang

import lang.low.CoreToLow
import lang.low.LowAlloca
import lang.low.LowBin
import lang.low.LowCondBr
import lang.low.LowConstInt
import lang.low.LowGep
import lang.low.LowI1
import lang.low.LowI32
import lang.low.LowInt
import lang.low.LowLoad
import lang.low.LowResult
import lang.low.LowReturn
import lang.low.LowStore
import lang.low.LowVector
import lang.low.Ownership
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Low-level AST 骨架和 CoreToLow 的最小结构测试。 */
class LowAstTest {
    @Test
    fun coreToLowBuildsFunctionSignatures() {
        val core = Compiler().lowerToCore(
            """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 {
                return add(1, 2)
            }
            """.trimIndent(),
        )

        val low = CoreToLow().lower(core)
        assertEquals(listOf("add", "main"), low.functions.map { it.name })

        val add = low.functions.single { it.name == "add" }
        assertEquals(listOf(LowI32, LowI32), add.params.map { it.type })
        assertEquals(LowI32, add.ret)
        assertEquals(Ownership.Borrowed, add.params.single { it.name == "a" }.ownership)
        assertEquals(1, add.blocks.size)

        val entry = add.blocks.single()
        assertTrue(entry.instructions.any { it is LowAlloca })
        assertTrue(entry.instructions.any { it is LowStore })
        assertTrue(entry.instructions.any { it is LowBin })
        assertIs<LowReturn>(entry.terminator)

        val frameIds = low.functions.mapNotNull { it.frameId }
        assertEquals(2, frameIds.distinct().size)
    }

    @Test
    fun coreMultiBranchLowersToCondBr() {
        val core = Compiler().lowerToCore(
            """
            fun pick(n: i32) -> i32 {
                if n > 0 { return 1 }
                return 0
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = CoreToLow().lower(core)
        val pick = low.functions.single { it.name == "pick" }
        assertTrue(pick.blocks.size >= 3)
        assertTrue(pick.blocks.any { it.terminator is LowCondBr })
        assertTrue(pick.blocks.any { it.terminator is LowReturn })
    }

    @Test
    fun whileAndBreakLowerToBlocks() {
        val core = Compiler().lowerToCore(
            """
            fun sum(n: i32) -> i32 {
                var i = 0
                var s = 0
                while i < n {
                    s = s + i
                    i = i + 1
                }
                return s
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = CoreToLow().lower(core)
        val sum = low.functions.single { it.name == "sum" }
        assertTrue(sum.blocks.size >= 3)
        assertTrue(sum.blocks.any { it.terminator is LowCondBr })
        assertTrue(sum.blocks.any { it.terminator is lang.low.LowBr })
    }

    @Test
    fun fieldAndIndexUseGepAndLoad() {
        val core = Compiler().lowerToCore(
            """
            struct Box { n: i32 }
            fun get(b: Box) -> i32 { return b.n }
            fun first(xs: []i32) -> i32 { return xs[0] }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = CoreToLow().lower(core)
        val get = low.functions.single { it.name == "get" }
        assertTrue(get.blocks.flatMap { it.instructions }.any { it is LowGep })
        assertTrue(get.blocks.flatMap { it.instructions }.any { it is LowLoad })

        val first = low.functions.single { it.name == "first" }
        assertTrue(first.blocks.flatMap { it.instructions }.any { it is LowGep })
        assertTrue(first.blocks.flatMap { it.instructions }.any { it is LowLoad })
    }

    @Test
    fun failExitBuildsErrResult() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or i32 {
                if n < 0 { fail 7 }
                return n
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = CoreToLow().lower(core)
        val f = low.functions.single { it.name == "f" }
        val ret = assertIs<LowResult>(f.ret)
        assertEquals(LowI32, ret.ok)
        assertEquals(LowI32, ret.err)
        assertTrue(f.blocks.flatMap { it.instructions }.any { it is LowGep })
        assertTrue(f.blocks.flatMap { it.instructions }.any { it is LowStore })
    }

    @Test
    fun orLoweringReadsTagAndPayload() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or i32 {
                if n < 0 { fail 7 }
                return n
            }
            act main -> i32 {
                val x = f(3) or -1
                return x
            }
            """.trimIndent(),
        )

        val low = CoreToLow().lower(core)
        val main = low.functions.single { it.name == "main" }
        val insts = main.blocks.flatMap { it.instructions }
        // tag 读取与 payload 读取都是 GEP + load；错误分支走 CondBr。
        assertTrue(insts.filterIsInstance<LowGep>().size >= 2)
        assertTrue(insts.filterIsInstance<LowLoad>().size >= 2)
        assertTrue(main.blocks.any { it.terminator is LowCondBr })
    }

    @Test
    fun resultConstructorLowersToResultLayout() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val r: Result<i32, i32> = Result::ok(42)
                val y = r or -1
                return y
            }
            """.trimIndent(),
        )

        val low = CoreToLow().lower(core)
        val main = low.functions.single { it.name == "main" }
        val insts = main.blocks.flatMap { it.instructions }
        // 构造：alloca LowResult 槽 + 写 tag=1 的 store；读取：GEP + load。
        assertTrue(insts.any { it is LowAlloca && it.type is LowResult })
        assertTrue(insts.any { it is LowStore && (it.value as? LowConstInt)?.value == 1L })
        assertTrue(insts.any { it is LowGep })
    }

    @Test
    fun resultPassthroughReturnLowersDirectly() {
        val core = Compiler().lowerToCore(
            """
            fun g(n: i32) -> i32 or i32 {
                if n < 0 { fail 1 }
                return n
            }
            fun h(n: i32) -> Result<i32, i32> {
                return wrap g(n)
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = CoreToLow().lower(core)
        val h = low.functions.single { it.name == "h" }
        // 同类型 Result 的 return（wrap 透传）直接返回：无 tag 拆装，无 Result 构造。
        assertTrue(h.blocks.flatMap { it.instructions }.none { it is LowGep })
        assertTrue(h.blocks.all { it.terminator !is lang.low.LowUnreachable })
    }

    @Test
    fun vectorTypeIsFirstClassAndKeepsElementSignednessOut() {
        val i16x8 = LowVector(LowInt(16), 8)
        assertEquals(LowInt(16), i16x8.elem)
        assertEquals(8, i16x8.lanes)
        assertEquals(false, i16x8.scalable)

        val mask = LowVector(LowI1, 4)
        assertEquals(LowI1, mask.elem)
        assertEquals(4, mask.lanes)
    }
}
