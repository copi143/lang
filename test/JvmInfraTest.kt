package lumos

import lumos.jvm.ClassSink
import lumos.jvm.GeneratedRunner
import org.objectweb.asm.Opcodes.ACC_PUBLIC
import org.objectweb.asm.Opcodes.ACC_STATIC
import org.objectweb.asm.Opcodes.INVOKESTATIC
import org.objectweb.asm.Opcodes.RETURN
import kotlin.test.Test
import kotlin.test.assertEquals

/** JVM 字节码后端的基础设施：生成、装载、运行（栈帧由 ASM 计算）。 */
class JvmInfraTest {
    @Test
    fun generatesLoadsAndRuns() {
        val sink = ClassSink()
        sink.define("T\$Main") {
            val m = visitMethod(ACC_PUBLIC or ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null)
            m.visitCode()
            m.visitLdcInsn("hello")
            m.visitMethodInsn(INVOKESTATIC, "lumos/jvm/rt/Rt", "printStr", "(Ljava/lang/String;)V", false)
            m.visitInsn(RETURN)
            m.visitMaxs(0, 0)
            m.visitEnd()
        }
        val r = GeneratedRunner.run(sink.toMap(), "T\$Main")
        assertEquals("hello\n", r.output)
        assertEquals(0, r.code)
    }
}
