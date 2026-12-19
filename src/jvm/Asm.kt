package lumos.jvm

import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes

/** 值的 JVM 形态（按描述符的首字符判别）。 */
enum class K { INT, LONG, FLOAT, DOUBLE, REF, VOID }

fun kindOf(desc: String): K = when (desc[0]) {
    'V' -> K.VOID
    'I', 'Z', 'B', 'S', 'C' -> K.INT
    'J' -> K.LONG
    'F' -> K.FLOAT
    'D' -> K.DOUBLE
    else -> K.REF
}

/** long/double 在操作数栈上占两个槽。 */
fun isCat2(desc: String): Boolean = desc == "J" || desc == "D"

/** 局部变量槽分配器：按描述符的槽数推进。 */
class Locals {
    private var next = 0

    fun alloc(desc: String): Int {
        val at = next
        next += if (isCat2(desc)) 2 else 1
        return at
    }
}

object Asm {
    fun const(mv: MethodVisitor, v: Int) {
        when {
            v == -1 -> mv.visitInsn(Opcodes.ICONST_M1)
            v in 0..5 -> mv.visitInsn(Opcodes.ICONST_0 + v)
            v in Byte.MIN_VALUE..Byte.MAX_VALUE -> mv.visitIntInsn(Opcodes.BIPUSH, v)
            v in Short.MIN_VALUE..Short.MAX_VALUE -> mv.visitIntInsn(Opcodes.SIPUSH, v)
            else -> mv.visitLdcInsn(v)
        }
    }

    fun const(mv: MethodVisitor, v: Long) {
        when (v) {
            0L -> mv.visitInsn(Opcodes.LCONST_0)
            1L -> mv.visitInsn(Opcodes.LCONST_1)
            in Int.MIN_VALUE..Int.MAX_VALUE -> mv.visitLdcInsn(v)
            else -> mv.visitLdcInsn(v)
        }
    }

    fun load(mv: MethodVisitor, desc: String, idx: Int) {
        mv.visitVarInsn(
            when (desc[0]) {
                'J' -> Opcodes.LLOAD
                'D' -> Opcodes.DLOAD
                'F' -> Opcodes.FLOAD
                'I' -> Opcodes.ILOAD
                else -> Opcodes.ALOAD
            },
            idx,
        )
    }

    fun store(mv: MethodVisitor, desc: String, idx: Int) {
        mv.visitVarInsn(
            when (desc[0]) {
                'J' -> Opcodes.LSTORE
                'D' -> Opcodes.DSTORE
                'F' -> Opcodes.FSTORE
                'I' -> Opcodes.ISTORE
                else -> Opcodes.ASTORE
            },
            idx,
        )
    }

    fun pop(mv: MethodVisitor, desc: String) {
        mv.visitInsn(if (isCat2(desc)) Opcodes.POP2 else Opcodes.POP)
    }

    fun dup(mv: MethodVisitor, desc: String) {
        mv.visitInsn(if (isCat2(desc)) Opcodes.DUP2 else Opcodes.DUP)
    }

    fun ret(mv: MethodVisitor, desc: String) {
        mv.visitInsn(
            when (desc[0]) {
                'V' -> Opcodes.RETURN
                'I' -> Opcodes.IRETURN
                'J' -> Opcodes.LRETURN
                'F' -> Opcodes.FRETURN
                'D' -> Opcodes.DRETURN
                else -> Opcodes.ARETURN
            },
        )
    }

    /** 该描述符的零值：0 / 0.0 / null。 */
    fun zero(mv: MethodVisitor, desc: String) {
        when (desc[0]) {
            'I' -> mv.visitInsn(Opcodes.ICONST_0)
            'J' -> mv.visitInsn(Opcodes.LCONST_0)
            'F' -> mv.visitInsn(Opcodes.FCONST_0)
            'D' -> mv.visitInsn(Opcodes.DCONST_0)
            'V' -> Unit
            else -> mv.visitInsn(Opcodes.ACONST_NULL)
        }
    }

    /** 元素描述符 → 数组描述符。 */
    fun arrayDesc(elem: String): String = "[$elem"

    /** 新建数组：长度（int）在栈顶，弹出后压入数组引用。 */
    fun newArray(mv: MethodVisitor, elem: String) {
        when (elem) {
            "I" -> mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_INT)
            "J" -> mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_LONG)
            "F" -> mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_FLOAT)
            "D" -> mv.visitIntInsn(Opcodes.NEWARRAY, Opcodes.T_DOUBLE)
            else -> mv.visitTypeInsn(
                Opcodes.ANEWARRAY,
                if (elem.startsWith("L") && elem.endsWith(";")) elem.substring(1, elem.length - 1) else elem,
            )
        }
    }

    fun arrayLoad(mv: MethodVisitor, elem: String) {
        mv.visitInsn(
            when (elem) {
                "I" -> Opcodes.IALOAD
                "J" -> Opcodes.LALOAD
                "F" -> Opcodes.FALOAD
                "D" -> Opcodes.DALOAD
                else -> Opcodes.AALOAD
            },
        )
    }

    fun arrayStore(mv: MethodVisitor, elem: String) {
        mv.visitInsn(
            when (elem) {
                "I" -> Opcodes.IASTORE
                "J" -> Opcodes.LASTORE
                "F" -> Opcodes.FASTORE
                "D" -> Opcodes.DASTORE
                else -> Opcodes.AASTORE
            },
        )
    }

    /** 装箱：标量 → 包装类；引用原样。 */
    fun box(mv: MethodVisitor, desc: String) {
        when (desc) {
            "I" -> mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false)
            "J" -> mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Long", "valueOf", "(J)Ljava/lang/Long;", false)
            "F" -> mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false)
            "D" -> mv.visitMethodInsn(Opcodes.INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Doub" + "le;", false)
        }
    }

    /** 拆箱：栈顶是包装类引用（或已是目标引用）。 */
    fun unbox(mv: MethodVisitor, desc: String) {
        when (desc) {
            "I" -> {
                mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Integer")
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false)
            }
            "J" -> {
                mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Long")
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Long", "longValue", "()J", false)
            }
            "F" -> {
                mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Float")
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Float", "floatValue", "()F", false)
            }
            "D" -> {
                mv.visitTypeInsn(Opcodes.CHECKCAST, "java/lang/Double")
                mv.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false)
            }
            else -> if (desc != "Ljava/lang/Object;") checkcast(mv, desc)
        }
    }

    /** checkcast:操作数是内名(或数组描述符),这里接受描述符。 */
    fun checkcast(mv: MethodVisitor, desc: String) {
        val operand = if (desc.startsWith("L") && desc.endsWith(";")) desc.substring(1, desc.length - 1) else desc
        mv.visitTypeInsn(Opcodes.CHECKCAST, operand)
    }
}
