package lumos

import lumos.entry.Compiler
import kotlin.test.*

/** 验证 CoreOwnership 唯一性投影在样本上的 skip/uniqueCalls 和唯一变体生成。 */
class CoreUniqTest {
    @Test
    fun localVarArrayWriteSkipsCowInNormalVariant() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                var a = array(2)
                a[0] = 7
                print(a[0])
                return 0
            }
            """.trimIndent(),
        )

        val main = core.functions.single { it.name == "main" }
        assertEquals(1, main.normal.skip.size)
        assertEquals(0, main.normal.uniqueCalls.size)
        assertNull(main.unique)
    }

    @Test
    fun varObjectParamGetsUniqueVariantAndUniqueCall() {
        val core = Compiler().lowerToCore(
            """
            fun fill(inout a: [i32]) {
                a[0] = 1
            }
            act main -> i32 {
                var a = array(2)
                fill(a)
                print(a[0])
                return 0
            }
            """.trimIndent(),
        )

        val fill = core.functions.single { it.name == "fill" }
        assertTrue(fill.normal.skip.isEmpty())
        val unique = assertNotNull(fill.unique)
        assertEquals(1, unique.skip.size)
        assertEquals(0, unique.uniqueCalls.size)

        val main = core.functions.single { it.name == "main" }
        assertEquals(1, main.normal.uniqueCalls.size)
    }
}
