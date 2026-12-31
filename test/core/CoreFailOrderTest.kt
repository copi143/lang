package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** 验证 CoreOwnership 失败回滚投影在样本上的 violation。 */
class CoreFailOrderTest {
    @Test
    fun writeThenFailIsViolation() {
        val core = Compiler().lowerToCore(
            """
            struct Cursor {
                s: string,
                p: i32,
            }
            variant Err {bad}
            fun badWrite(inout c: Cursor) -> i32 or Err {
                c.p = 1
                fail bad
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        assertEquals(true, core.functions.single { it.name == "badWrite" }.failPlanViolation)
    }

    @Test
    fun writeThenSuccessIsNotViolation() {
        val core = Compiler().lowerToCore(
            """
            struct Cursor {
                s: string,
                p: i32,
            }
            variant Err {bad}
            fun ok(inout c: Cursor) -> i32 or Err {
                c.p = 1
                return 0
            }
            fun none(inout c: Cursor) -> i32 or Err {
                return 0
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        assertEquals(false, core.functions.single { it.name == "ok" }.failPlanViolation)
        assertEquals(false, core.functions.single { it.name == "none" }.failPlanViolation)
    }

    @Test
    fun passingVarObjectParamCountsAsWrite() {
        val core = Compiler().lowerToCore(
            """
            struct Cursor {
                s: string,
                p: i32,
            }
            variant Err {bad}
            fun inner(inout c: Cursor) -> i32 or Err {
                c.p = 1
                return 0
            }
            fun outer(inout c: Cursor) -> i32 or Err {
                inner(c) or 0
                fail bad
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        assertEquals(false, core.functions.single { it.name == "inner" }.failPlanViolation)
        assertEquals(true, core.functions.single { it.name == "outer" }.failPlanViolation)
    }

    @Test
    fun functionsWithoutVarObjectParamHaveNoPlan() {
        val core = Compiler().lowerToCore(
            """
            struct Cursor {
                s: string,
                p: i32,
            }
            variant Err {bad}
            fun noParam() -> i32 or Err {
                fail bad
            }
            fun plain(c: Cursor) -> i32 {
                return 0
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        assertNull(core.functions.single { it.name == "noParam" }.failPlanViolation)
        assertNull(core.functions.single { it.name == "plain" }.failPlanViolation)
    }
}
