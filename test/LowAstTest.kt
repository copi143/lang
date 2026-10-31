package lang

import lang.low.CoreToLow
import lang.low.LowAlloca
import lang.low.LowBin
import lang.low.LowCondBr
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
