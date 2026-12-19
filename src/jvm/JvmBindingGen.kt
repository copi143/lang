package lumos.jvm

import lumos.ast.JvmBinding
import lumos.ast.JvmBindingKind
import lumos.ast.SemaType
import lumos.ast.core.CoreFunction
import lumos.ast.isUnsignedInt
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*

/**
 * ffi 声明的 JVM 绑定：把 lumos 函数生成为对 Java 方法的转发。
 *
 * 函数本身与普通函数同一个外形（所在单元的程序类上的 `public static lm_<名字>`，lumos 侧的描述符），
 * 所以调用点、函数值、适配器、跨单元调用都不用知道它是绑定。方法体只有一条调用加边界上的换算：
 *
 * - 参数：描述符是 `C` 的 `char` 参数先过 [Rt.checkBmp]（lumos 的 char 是 Unicode 标量，Java 的 char
 *   只有 16 位；描述符是 `I` 的是 Java 的码点形参，按 int 原样传）；其余类型在两个后端上的表示本来
 *   就是同一个 JVM 形态，原样传入。
 * - 返回：`i128`/`u128` 经 [Rt.bigNorm] 回到 lumos 的值域；`string` 与不透明类型经 [Rt.nonNull]（null 转 trap）。
 * - Java 方法抛出的 `Exception` 转成 trap（[Rt.trapOf]）：报 `rt: <类名>: <消息>`、退出码 134，
 *   与原生后端的 trap 同一出口。`Error`（缺类、内存耗尽、栈溢出）不拦，按 JVM 的默认方式带栈退出。
 *
 * 描述符与签名的对应关系、类型的支持域都已在 Check 核对（`sema.CheckJvmBinding`），这里不再判断。
 */
internal class JvmBindingGen(
    private val types: JvmTypes,
    private val mv: MethodVisitor,
    private val fn: CoreFunction,
    private val b: JvmBinding,
) {
    /** 一个形参在 JVM 方法上的位置：局部序号与槽形态（long/double 占两个位）。 */
    private class Slot(val index: Int, val desc: String)

    private val target = "Java 方法 `${b.owner.replace('/', '.')}.${b.name}`"

    fun generate() {
        mv.visitCode()
        // 形参的位置与普通函数同一布局：绑定只收 val 参数，没有写回单元；mark 参数不占位。
        var next = 0
        val slots = fn.params.map { p ->
            val d = types.paramSlot(p)
            if (d.isEmpty()) {
                null
            } else {
                Slot(next, d).also { next += if (d == "J" || d == "D") 2 else 1 }
            }
        }
        val caught = next
        val start = Label()
        val handler = Label()
        mv.visitTryCatchBlock(start, handler, handler, "java/lang/Exception")
        mv.visitLabel(start)
        when (b.kind) {
            JvmBindingKind.Static -> {
                load(slots, 0)
                mv.visitMethodInsn(INVOKESTATIC, b.owner, b.name, b.descriptor, false)
            }

            JvmBindingKind.Method -> {
                // 第一个形参是接收者。
                load(slots, 0)
                mv.visitMethodInsn(
                    if (b.viaInterface) INVOKEINTERFACE else INVOKEVIRTUAL, b.owner, b.name, b.descriptor, b.viaInterface,
                )
            }

            JvmBindingKind.New -> {
                mv.visitTypeInsn(NEW, b.owner)
                mv.visitInsn(DUP)
                load(slots, 0)
                mv.visitMethodInsn(INVOKESPECIAL, b.owner, "<init>", b.descriptor, false)
            }
        }
        convertReturn()
        mv.visitLabel(handler)
        mv.visitVarInsn(ASTORE, caught)
        mv.visitVarInsn(ALOAD, caught)
        mv.visitMethodInsn(INVOKESTATIC, RT, "trapOf", "(Ljava/lang/Throwable;)$TRAP", false)
        mv.visitInsn(ATHROW)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /**
     * 从第 [from] 个形参起依次压栈。[from] 是 0 时包含接收者（实例方法）：接收者不占描述符的参数位，
     * 描述符参数与第 1 个起的形参对齐。
     */
    private fun load(slots: List<Slot?>, from: Int) {
        val receiver = if (b.kind == JvmBindingKind.Method) 1 else 0
        for (i in from..slots.lastIndex) {
            val slot = slots[i] ?: continue
            Asm.load(mv, slot.desc, slot.index)
            if (i >= receiver && fn.params[i].type == SemaType.Char && b.paramDescs[i - receiver] == "C") {
                callRt("checkBmp", "(I)I")
            }
        }
    }

    /** 栈顶是 Java 方法的返回值（构造器是新对象）：换算到 lumos 的表示并返回。 */
    private fun convertReturn() {
        val ret = fn.retType
        when (val d = types.retDesc(ret)) {
            "V" -> mv.visitInsn(RETURN)
            "I" -> mv.visitInsn(IRETURN)
            "J" -> mv.visitInsn(LRETURN)
            "F" -> mv.visitInsn(FRETURN)
            "D" -> mv.visitInsn(DRETURN)
            BIG -> {
                val t = ret as SemaType.Bits
                Asm.const(mv, t.width)
                Asm.const(mv, if (t.isUnsignedInt) 0 else 1)
                callRt("bigNorm", "(Ljava/math/BigInteger;IZ)Ljava/math/BigInteger;")
                mv.visitInsn(ARETURN)
            }

            else -> {
                mv.visitLdcInsn(target)
                callRt("nonNull", "(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;")
                Asm.checkcast(mv, d)
                mv.visitInsn(ARETURN)
            }
        }
    }

    private fun callRt(name: String, desc: String) = mv.visitMethodInsn(INVOKESTATIC, RT, name, desc, false)

    private companion object {
        const val TRAP = "Llumos/jvm/rt/Trap;"
    }
}
