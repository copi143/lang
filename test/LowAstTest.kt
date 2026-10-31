package lang

import lang.low.CoreToLow
import lang.low.LowAlloca
import lang.low.LowBin
import lang.low.LowCondBr
import lang.low.LowI1
import lang.low.LowI32
import lang.low.LowInt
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
