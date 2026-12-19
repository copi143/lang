package lumos.jvm

import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Opcodes.*

/**
 * 字节码栈深一致性检查（后端自检用）。ASM 的 COMPUTE_FRAMES 遇到汇合点栈深不一致只会抛一个
 * 数组越界，看不出是哪条指令；这里按线性顺序重放每个方法的指令效果，检查两件事：
 * - 每条指令需要的操作数都在栈上；
 * - 每个跳转目标处，各条路径的栈深一致。
 * 报出第一处问题（按「第几条指令」定位，附近期指令的助记符）。只看栈的槽数，不看类型——
 * 类型问题由 JVM 的 verifier 报。
 */
object StackDepthCheck {
    /** 调试:-Dlumos.jvm.traceStack=true 逐条打印栈深变化(与 javap -c 对照)。 */
    private val TRACE = System.getProperty("lumos.jvm.traceStack") == "true"

    private val NAMES = (
        "nop aconst_null iconst_m1 iconst_0 iconst_1 iconst_2 iconst_3 iconst_4 iconst_5 lconst_0 lconst_1 " +
            "fconst_0 fconst_1 fconst_2 dconst_0 dconst_1 bipush sipush ldc ldc_w ldc2_w iload lload fload dload aload " +
            "iload_0 iload_1 iload_2 iload_3 lload_0 lload_1 lload_2 lload_3 fload_0 fload_1 fload_2 fload_3 " +
            "dload_0 dload_1 dload_2 dload_3 aload_0 aload_1 aload_2 aload_3 " +
            "iaload laload faload daload aaload baload caload saload istore lstore fstore dstore astore " +
            "istore_0 istore_1 istore_2 istore_3 lstore_0 lstore_1 lstore_2 lstore_3 fstore_0 fstore_1 fstore_2 fstore_3 " +
            "dstore_0 dstore_1 dstore_2 dstore_3 astore_0 astore_1 astore_2 astore_3 " +
            "iastore lastore fastore dastore aastore bastore castore sastore pop pop2 dup dup_x1 dup_x2 dup2 dup2_x1 dup2_x2 swap " +
            "iadd ladd fadd dadd isub lsub fsub dsub imul lmul fmul dmul idiv ldiv fdiv ddiv irem lrem frem drem " +
            "ineg lneg fneg dneg ishl lshl ishr lshr iushr lushr iand land ior lor ixor lxor iinc " +
            "i2l i2f i2d l2i l2f l2d f2i f2l f2d d2i d2l d2f i2b i2c i2s lcmp fcmpl fcmpg dcmpl dcmpg " +
            "ifeq ifne iflt ifge ifgt ifle if_icmpeq if_icmpne if_icmplt if_icmpge if_icmpgt if_icmple if_acmpeq if_acmpne " +
            "goto jsr ret tableswitch lookupswitch ireturn lreturn freturn dreturn areturn return " +
            "getstatic putstatic getfield putfield invokevirtual invokespecial invokestatic invokeinterface invokedynamic " +
            "new newarray anewarray arraylength athrow checkcast instanceof monitorenter monitorexit wide " +
            "multianewarray ifnull ifnonnull goto_w jsr_w"
        ).split(' ')

    private fun name(op: Int) = NAMES.getOrNull(op)?.takeIf { it.isNotEmpty() } ?: "#$op"

    /** 返回 null 表示每个方法都自洽；否则是第一处问题的描述。 */
    fun check(className: String, bytes: ByteArray): String? {
        var problem: String? = null
        ClassReader(bytes).accept(object : ClassVisitor(ASM9) {
            override fun visitMethod(
                access: Int,
                name: String,
                descriptor: String,
                signature: String?,
                exceptions: Array<out String>?,
            ): MethodVisitor = Checker("$className.$name$descriptor").also { c -> c.onProblem = { if (problem == null) problem = it } }
        }, 0)
        return problem
    }

    /** 一条指令的栈效果:[needs] 是它要弹出的槽数,[delta] 是执行后栈深的净变化。 */
    private class Eff(val needs: Int, val delta: Int)

    private class Checker(private val owner: String) : MethodVisitor(ASM9) {
        var onProblem: (String) -> Unit = {}

        private var depth = 0
        private var reachable = true
        private var done = false
        private var count = 0
        private var last = "…"
        private val recent = ArrayDeque<String>()
        private val targetDepths = HashMap<Label, Int>()

        private fun fail(what: String) {
            if (done) return
            done = true
            onProblem("$owner 第 $count 条指令(`$last`)$what;近期指令:${recent.joinToString(" ")}")
        }

        private fun step(n: String) {
            count++
            last = n
            recent.addLast(n)
            if (recent.size > 8) recent.removeFirst()
        }

        private fun effect(n: String, eff: Eff) {
            step(n)
            if (!reachable || done) return
            if (depth < eff.needs) fail(" 需要 ${eff.needs} 个操作数,栈上只有 $depth 个")
            depth += eff.delta
            if (TRACE) println("$owner #$count $n → 栈深 $depth")
        }

        private fun target(l: Label) {
            if (!reachable || done) return
            val known = targetDepths[l]
            if (known == null) {
                targetDepths[l] = depth
                if (TRACE) println("$owner #$count 记录目标 L${System.identityHashCode(l) % 10000} 栈深 $depth")
            } else if (known != depth) fail(" 处跳转目标的栈深 $depth 与此前到达它的路径($known)不一致")
        }

        override fun visitTryCatchBlock(start: Label, end: Label, handler: Label, type: String?) {
            // 异常处理器的入口栈上恰好是异常对象。
            targetDepths[handler] = 1
        }

        override fun visitLabel(label: Label) {
            if (done) return
            val known = targetDepths[label]
            if (!reachable) {
                // 上一条是无条件转移/返回:这个标签只能经跳转到达,栈深以跳转处记录的为准。
                if (known != null) {
                    depth = known
                    reachable = true
                    if (TRACE) println("$owner #$count 经跳转进入 L${System.identityHashCode(label) % 10000} 栈深 $depth")
                }
                return
            }
            if (known == null) {
                targetDepths[label] = depth
                if (TRACE) println("$owner #$count 落标签 L${System.identityHashCode(label) % 10000} 栈深 $depth")
            } else if (known != depth) fail(" 处落标签时栈深 $depth 与跳到这里的路径($known)不一致")
        }

        override fun visitInsn(opcode: Int) {
            if (opcode == GOTO || opcode == RETURN || opcode == RET || opcode == ATHROW || opcode in IRETURN..ARETURN) {
                val n = name(opcode)
                if (opcode == ATHROW || opcode in IRETURN..ARETURN) {
                    val wide = opcode == LRETURN || opcode == DRETURN
                    effect(n, Eff(if (opcode == ATHROW || !wide) 1 else 2, if (opcode == ATHROW) -1 else if (wide) -2 else -1))
                } else {
                    step(n)
                }
                if (!done) reachable = false
                return
            }
            effect(name(opcode), insnEffect(opcode))
        }

        private fun insnEffect(op: Int): Eff = when (op) {
            NOP, GOTO -> Eff(0, 0)
            ACONST_NULL -> Eff(0, 1)
            in ICONST_M1..ICONST_5, in FCONST_0..FCONST_2 -> Eff(0, 1)
            in LCONST_0..LCONST_1, in DCONST_0..DCONST_1 -> Eff(0, 2)
            in 26..45 -> Eff(0, if (op in 30..41) 2 else 1) // iload_n/lload_n/fload_n/dload_n/aload_n(Opcodes 里没有这些短形式常量)
            in IALOAD..SALOAD -> if (op == LALOAD || op == DALOAD) Eff(2, 0) else Eff(2, -1)
            in 59..78 -> Eff(if (op in 63..74) 2 else 1, if (op in 63..74) -2 else -1) // istore_n/lstore_n/fstore_n/dstore_n/astore_n
            in IASTORE..ASTORE -> Eff(3, -3)
            in LASTORE..DASTORE -> Eff(4, -4)
            POP -> Eff(1, -1)
            POP2 -> Eff(2, -2)
            DUP -> Eff(1, 1)
            DUP_X1 -> Eff(2, 1)
            DUP_X2 -> Eff(3, 1)
            DUP2 -> Eff(2, 2)
            DUP2_X1 -> Eff(3, 2)
            DUP2_X2 -> Eff(4, 2)
            SWAP -> Eff(2, 0)
            in IADD..DREM -> if ((op - IADD) % 4 == 1 || (op - IADD) % 4 == 3) Eff(4, 0) else Eff(2, -1)
            in INEG..DNEG -> if ((op - INEG) % 2 == 1) Eff(2, 0) else Eff(1, 0)
            in ISHL..LUSHR -> Eff(if ((op - ISHL) % 2 == 1) 3 else 2, -1)
            in IAND..LXOR -> if ((op - IAND) % 2 == 1) Eff(4, 0) else Eff(2, -1)
            IINC -> Eff(0, 0)
            I2L, I2D -> Eff(1, 1)
            I2F, I2B, I2C, I2S -> Eff(1, 0)
            L2D -> Eff(2, 0)
            L2I, L2F -> Eff(2, -1)
            F2I -> Eff(1, 0)
            F2L, F2D -> Eff(1, 1)
            D2L -> Eff(2, 0)
            D2I, D2F -> Eff(2, -1)
            LCMP, DCMPL, DCMPG -> Eff(4, -2)
            FCMPL, FCMPG -> Eff(2, -1)
            IFEQ, IFNE, IFLT, IFGE, IFGT, IFLE, IFNULL, IFNONNULL -> Eff(1, -1)
            IF_ICMPEQ, IF_ICMPNE, IF_ICMPLT, IF_ICMPGE, IF_ICMPGT, IF_ICMPLE, IF_ACMPEQ, IF_ACMPNE -> Eff(2, -2)
            TABLESWITCH, LOOKUPSWITCH -> Eff(1, -1)
            ARRAYLENGTH, CHECKCAST, INSTANCEOF -> Eff(1, 0)
            MONITORENTER, MONITOREXIT -> Eff(1, -1)
            else -> Eff(0, 0)
        }

        override fun visitVarInsn(opcode: Int, `var`: Int) = effect(
            "${name(opcode)} ${`var`}",
            when (opcode) {
                ILOAD, FLOAD, ALOAD -> Eff(0, 1)
                LLOAD, DLOAD -> Eff(0, 2)
                ISTORE, FSTORE, ASTORE -> Eff(1, -1)
                LSTORE, DSTORE -> Eff(2, -2)
                else -> Eff(0, 0)
            },
        )

        override fun visitIntInsn(opcode: Int, operand: Int) = effect("${name(opcode)} $operand", Eff(if (opcode == NEWARRAY) 1 else 0, 1))

        override fun visitTypeInsn(opcode: Int, type: String?) = effect(
            "${name(opcode)} ${type?.substringAfterLast('/')}",
            when (opcode) {
                CHECKCAST -> Eff(1, 0)
                INSTANCEOF -> Eff(1, 0)
                ANEWARRAY -> Eff(1, 1)
                else -> Eff(0, 1)
            },
        )

        override fun visitLdcInsn(value: Any?) = effect("ldc ${value.toString().take(12)}", Eff(0, if (value is Long || value is Double) 2 else 1))

        override fun visitIincInsn(`var`: Int, increment: Int) = effect("iinc ${`var`} $increment", Eff(0, 0))

        override fun visitMultiANewArrayInsn(descriptor: String?, numDimensions: Int) = effect("multianewarray", Eff(numDimensions, 1))

        override fun visitFieldInsn(opcode: Int, owner: String, name: String, descriptor: String) {
            val ret = retSlots(descriptor)
            val eff = when (opcode) {
                GETSTATIC -> Eff(0, ret)
                PUTSTATIC -> Eff(ret, -ret)
                GETFIELD -> Eff(1, ret - 1)
                else -> Eff(1 + ret, -ret - 1)
            }
            effect("${name(opcode)} ${owner.substringAfterLast('/')}.$name", eff)
        }

        override fun visitMethodInsn(opcode: Int, owner: String, name: String, descriptor: String, isInterface: Boolean) {
            // 实例方法的实参里还有接收者 this。
            val args = argSlots(descriptor) + if (opcode == INVOKESTATIC) 0 else 1
            effect("${name(opcode)} ${owner.substringAfterLast('/')}.$name", Eff(args, retSlots(descriptor) - args))
        }

        override fun visitInvokeDynamicInsn(name: String?, descriptor: String?, bootstrapMethodHandle: org.objectweb.asm.Handle?, vararg bootstrapMethodArguments: Any?) {
            val args = argSlots(descriptor!!)
            effect("invokedynamic $name", Eff(args, retSlots(descriptor) - args))
        }

        override fun visitJumpInsn(opcode: Int, label: Label?) {
            label ?: return
            if (opcode == GOTO || opcode == JSR) {
                effect(name(opcode), Eff(if (opcode == JSR) 0 else 0, if (opcode == JSR) 1 else 0))
                target(label)
                if (!done) reachable = false
                return
            }
            val one = opcode in IFEQ..IFLE || opcode == IFNULL || opcode == IFNONNULL
            effect(name(opcode), Eff(if (one) 1 else 2, if (one) -1 else -2))
            target(label)
        }

        override fun visitTableSwitchInsn(min: Int, max: Int, dflt: Label?, vararg labels: Label?) {
            effect("tableswitch", Eff(1, -1))
            (listOfNotNull(dflt) + labels.filterNotNull()).forEach { target(it) }
            if (!done) reachable = false
        }

        override fun visitLookupSwitchInsn(dflt: Label?, keys: IntArray?, vararg labels: Label?) {
            effect("lookupswitch", Eff(1, -1))
            (listOfNotNull(dflt) + labels.filterNotNull()).forEach { target(it) }
            if (!done) reachable = false
        }
    }

    private fun retSlots(descriptor: String): Int {
        val ret = descriptor.substringAfter(')')
        return when {
            ret == "V" -> 0
            ret.startsWith("J") || ret.startsWith("D") -> 2
            else -> 1
        }
    }

    private fun argSlots(descriptor: String): Int {
        var slots = 0
        var i = 1
        while (descriptor[i] != ')') {
            when (descriptor[i]) {
                'J', 'D' -> { slots += 2; i++ }
                'L' -> { slots++; i = descriptor.indexOf(';', i) + 1 }
                '[' -> {
                    slots++
                    while (descriptor[i] == '[') i++
                    if (descriptor[i] == 'L') i = descriptor.indexOf(';', i) + 1 else i++
                }
                else -> { slots++; i++ }
            }
        }
        return slots
    }
}
