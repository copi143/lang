package lumos

import lumos.shared.emit.LlvmModule
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LlvmSmokeTest {
    @Test
    fun buildsSimpleModule() {
        LlvmModule("smoke").use { m ->
            val mainTy = m.typeFunction(m.i32, emptyList())
            val main = m.addFunction("main", mainTy)
            val bb = m.appendBlock(main, "entry")
            m.positionAtEnd(bb)
            m.ret(m.constInt(m.i32, 0))
            assertNull(m.verify())
            assertTrue(m.text().contains("define i32 @main"))
        }
    }
}
