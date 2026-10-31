package lang

import lang.low.CoreToLow
import lang.low.LowI1
import lang.low.LowI32
import lang.low.LowInt
import lang.low.LowUnreachable
import lang.low.LowVector
import lang.low.Ownership
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Low-level AST 骨架和 CoreToLow 的最小结构测试。 */
class LowAstTest {
    @Test
    fun coreToLowBuildsFunctionSignatures() {
        val core = Compiler().lowerToCore(
            """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 {
                print(add(1, 2))
                return 0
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
        assertIs<LowUnreachable>(add.blocks.single().terminator)

        val frameIds = low.functions.mapNotNull { it.frameId }
        assertEquals(2, frameIds.distinct().size)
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
