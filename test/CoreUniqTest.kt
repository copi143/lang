package lang

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 验证 CoreUniq 在样本上的 skip/uniqueCalls 和唯一变体生成。 */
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

        val main = core.functions.single { it.decl.name == "main" }
        assertEquals(1, main.normal.skip.size)
        assertEquals(0, main.normal.uniqueCalls.size)
        assertNull(main.unique)
    }

    @Test
    fun varObjectParamGetsUniqueVariantAndUniqueCall() {
        val core = Compiler().lowerToCore(
            """
            fun fill(var a: []i32) {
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

        val fill = core.functions.single { it.decl.name == "fill" }
        assertTrue(fill.normal.skip.isEmpty())
        val unique = assertNotNull(fill.unique)
        assertEquals(1, unique.skip.size)
        assertEquals(0, unique.uniqueCalls.size)

        val main = core.functions.single { it.decl.name == "main" }
        assertEquals(1, main.normal.uniqueCalls.size)
    }
}
