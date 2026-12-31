package lumos.jvm

import lumos.ast.BinOp
import lumos.ast.BindKind
import lumos.ast.BuiltinSymbol
import lumos.ast.ConstSymbol
import lumos.ast.ConversionKind
import lumos.ast.MarkSymbol
import lumos.ast.SemaType
import lumos.ast.VariantSymbol
import lumos.ast.core.CoreArrayLit
import lumos.ast.core.CoreAssignStmt
import lumos.ast.core.CoreBinaryExpr
import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreBlockExpr
import lumos.ast.core.CoreBreakStmt
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreCastExpr
import lumos.ast.core.CoreContinueStmt
import lumos.ast.core.CoreDerefExpr
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreExitStmt
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFieldExpr
import lumos.ast.core.CoreFieldLValue
import lumos.ast.core.CoreFnAddrExpr
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIndexExpr
import lumos.ast.core.CoreIndexLValue
import lumos.ast.core.CoreLambdaExpr
import lumos.ast.core.CoreLValue
import lumos.ast.core.CoreMapLit
import lumos.ast.core.CoreMultiBranch
import lumos.ast.core.CoreMutNewExpr
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreNewExpr
import lumos.ast.core.CorePayloadExpr
import lumos.ast.core.CoreResultExpr
import lumos.ast.core.CoreScopeStmt
import lumos.ast.core.CoreStmt
import lumos.ast.core.CoreTagExpr
import lumos.ast.core.CoreTrapExpr
import lumos.ast.core.CoreUnaryMinus
import lumos.ast.core.CoreWhileStmt
import lumos.ast.core.ExitEffect
import lumos.ast.core.LinkedConst
import lumos.ast.isUnsignedInt
import lumos.shared.num.FloatLiteral
import lumos.shared.num.IeeeFormat
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes.*

/**
 * 一个方法体的生成：具名函数（程序类的静态方法）、lambda（lambda 类的 call）、`<clinit>` 三种。
 *
 * 变量按 SlotResolve 分配的 slotId 定位（没有 slotId 时退回按名字）；lambda 体里的捕获不在本帧，
 * 经 `this` 的字段读取（lambda 的 captures 与 lambda 类的字段一一对应）。
 *
 * 值语义：变异点按 CoreUniq 的结论决定是否复制——`fn.normal.skip` 里的赋值已证明独占，直接改；
 * 其余赋值沿左值路径复制每一级值对象（struct/数组/Map 的浅拷贝并写回），别名保持旧值。
 */
class BodyGen(
    private val be: JvmBackend,
    private val ownerName: String?,
    private val mv: MethodVisitor,
    private val fn: CoreFunction?,
    private val lambda: CoreLambdaExpr?,
    /** 本方法体所在文件的生成单元:体内创建的 lambda 类落在它那里(见 JvmUnits)。 */
    private val unit: JvmUnit = be.units.default,
) {
    private val types: JvmTypes get() = be.types
    private val locals = Locals()
    private val bySlot = HashMap<Int, Int>()
    private val byName = HashMap<String, Int>()
    private val slotTypes = HashMap<Int, SemaType>()
    private val nameTypes = HashMap<String, SemaType>()
    private val loopMarkers = HashMap<Int, Int>()

    /** lambda 帧 id → 持有该 lambda 对象引用的局部槽(当前 lambda 自己是槽 0,即 this)。 */
    private val lambdaRefs = HashMap<Int, Int>()

    private class LoopCtx(val label: String?, val loopId: Int?, val cont: Label, val end: Label)

    private val loops = ArrayDeque<LoopCtx>()
    private var frameLocal = -1
    private var terminated = false

    private class Inout(val cell: Int, val cellDesc: String, val work: Int, val workDesc: String)

    private class TryBlock(val start: Label, val end: Label, val handler: Label, val type: String)

    /**
     * 待登记的异常处理器。JVM 按异常表的条目顺序取第一个匹配项,所以嵌套时内层必须排在前面;
     * 而生成顺序是外层先登记(登记后才生成受保护的循环体/函数体),因此攒到这里,收尾时逆序发出。
     */
    private val tryBlocks = ArrayList<TryBlock>()

    private fun tryCatch(start: Label, end: Label, handler: Label, type: String) {
        tryBlocks += TryBlock(start, end, handler, type)
    }

    private fun emitTryCatches() {
        tryBlocks.asReversed().forEach { mv.visitTryCatchBlock(it.start, it.end, it.handler, it.type) }
    }

    private val inouts = ArrayList<Inout>()

    init {
        if (lambda != null) locals.alloc(OBJ) // this
    }

    // ================================================================== 入口

    fun generateFunction() {
        val f = fn!!
        mv.visitCode()
        // 先按 JVM 的参数布局把全部参数槽放好(工作副本不能插在参数之间),再逐个取出工作副本。
        val slots = f.params.map { p -> p to types.paramSlot(p) }
        val indices = slots.map { (_, slot) -> if (slot.isEmpty()) null else locals.alloc(slot) }
        val works = slots.map { (p, slot) ->
            if (slot.isEmpty() || !p.writesBack()) null else locals.alloc(workDesc(p.type))
        }
        for (i in slots.indices) {
            val (p, slot) = slots[i]
            val idx = indices[i]
            if (idx == null) {
                // mark 参数没有运行时表示:名字仍可解析(读它不占栈位),没有槽。
                if (p.type is SemaType.Mark) declare(p.slotId, p.name, -1, p.type)
                continue
            }
            val work = works[i]
            if (work != null) {
                // 事务性写回的单元:入口取出工作副本,成功出口写回,失败出口丢弃。
                Asm.load(mv, slot, idx)
                Asm.const(mv, 0)
                Asm.arrayLoad(mv, slot.substring(1))
                // 可失败函数在入口克隆值对象:体内怎么改都不碰调用方的对象,失败即丢弃
                // (与原生「被调方入口克隆 + COW 隔离」同律;身份 struct、mut 盒是共享句柄,不克隆)。
                if (f.retType is SemaType.Or && isValueObject(p.type)) cloneOp(p.type)
                Asm.store(mv, workDesc(p.type), work)
                declare(p.slotId, p.name, work, p.type)
                inouts += Inout(idx, slot, work, workDesc(p.type))
            } else {
                declare(p.slotId, p.name, idx, p.type)
            }
        }
        val retD = types.retDesc(f.retType)
        val handler = if (f.frameId in be.nlTargets) {
            frameLocal = locals.alloc(OBJ)
            mv.visitTypeInsn(NEW, OBJECT_CLASS)
            mv.visitInsn(DUP)
            mv.visitMethodInsn(INVOKESPECIAL, OBJECT_CLASS, "<init>", "()V", false)
            Asm.store(mv, OBJ, frameLocal)
            val start = Label()
            val h = Label()
            tryCatch(start, h, h, EXIT_CLASS)
            mv.visitLabel(start)
            h
        } else {
            null
        }
        block(f.body)
        if (!terminated) {
            commit()
            Asm.zero(mv, retD)
            Asm.ret(mv, retD)
        } else {
            unreachableTail()
        }
        if (handler != null) nlHandler(handler, f.retType, retD)
        emitTryCatches()
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** 帧标记的处理程序:lambda 里抛出的非局部退出在这里落到本帧（其它帧的原样放行）。 */
    private fun nlHandler(handler: Label, ret: SemaType?, retD: String) {
        mv.visitLabel(handler)
        val e = locals.alloc(EXIT)
        Asm.store(mv, EXIT, e)
        val rethrow = Label()
        val isFail = Label()
        val after = Label()
        Asm.load(mv, EXIT, e)
        mv.visitFieldInsn(GETFIELD, EXIT_CLASS, "target", OBJ)
        Asm.load(mv, OBJ, frameLocal)
        mv.visitJumpInsn(IF_ACMPNE, rethrow)
        Asm.load(mv, EXIT, e)
        mv.visitFieldInsn(GETFIELD, EXIT_CLASS, "kind", "I")
        Asm.const(mv, 2)
        mv.visitJumpInsn(IF_ICMPEQ, isFail)
        commit()
        mv.visitJumpInsn(GOTO, after)
        mv.visitLabel(isFail)
        mv.visitLabel(after)
        Asm.load(mv, EXIT, e)
        mv.visitFieldInsn(GETFIELD, EXIT_CLASS, "value", OBJ)
        unboxTo(ret)
        Asm.ret(mv, retD)
        mv.visitLabel(rethrow)
        Asm.load(mv, EXIT, e)
        mv.visitInsn(ATHROW)
    }

    fun generateLambda() {
        val l = lambda!!
        val runtimeParams = types.runtimeParams(l.inferredFunType ?: throw JvmUnsupported("lambda 没有函数类型"))
        val source = l.params.withIndex().filter { it.value.second !is SemaType.Mark }
        if (source.size != runtimeParams.size) throw JvmUnsupported("lambda 形参与函数类型不一致")
        mv.visitCode()
        var idx = 1
        for ((k, p) in source.withIndex()) {
            val declared = p.value.second
            val d = if (declared is SemaType.Unit) "I" else types.desc(declared)
            val slot = types.sigSlot(declared)
            val at = locals.alloc(d)
            if (slot != d) {
                // 接口签名里对象域参数是擦除后的 Object:入口换回 lambda 声明的具体类型。
                Asm.load(mv, slot, idx)
                Asm.checkcast(mv, d)
                Asm.store(mv, d, at)
            }
            idx += if (isCat2(d)) 2 else 1
            declare(l.lambdaParamSlotIds?.getOrNull(p.index), p.value.first, at, declared)
        }
        val retD = types.retDesc(l.inferredRetType)
        // 转发的目标具名函数帧标记;本 lambda 没有非局部退出时为 null。
        frameLocal = locals.alloc(OBJ)
        if (ownerName != null) {
            mv.visitVarInsn(ALOAD, 0)
            mv.visitFieldInsn(GETFIELD, ownerName, "frame", OBJ)
        } else {
            mv.visitInsn(ACONST_NULL)
        }
        Asm.store(mv, OBJ, frameLocal)
        for ((k, loopId) in l.forwardLoops.withIndex()) {
            val at = locals.alloc(OBJ)
            mv.visitVarInsn(ALOAD, 0)
            mv.visitFieldInsn(GETFIELD, ownerName, "loop$k", OBJ)
            Asm.store(mv, OBJ, at)
            loopMarkers[loopId] = at
        }
        // 更外层 lambda 的引用:体内更深的 lambda 从那里 leave 时要指向那个 lambda 对象。
        lambdaRefs[l.frameId] = 0
        for ((k, id) in be.lambdaForwardList(l.frameId).withIndex()) {
            val at = locals.alloc(OBJ)
            mv.visitVarInsn(ALOAD, 0)
            mv.visitFieldInsn(GETFIELD, ownerName, "l$k", OBJ)
            Asm.store(mv, OBJ, at)
            lambdaRefs[id] = at
        }
        // 被跨 lambda 的 leave 指向:本 lambda 对象就是标记,call 里接住指向自己的 Exit、以其携带的值返回。
        val handler = if (l.frameId in be.lambdaTargets) {
            val start = Label()
            val h = Label()
            tryCatch(start, h, h, EXIT_CLASS)
            mv.visitLabel(start)
            h
        } else {
            null
        }
        scoped { block(l.body) }
        if (!terminated) {
            val tail = l.tailExpr
            if (tail != null && tail.type !is SemaType.Unit) {
                expr(tail)
            } else {
                Asm.zero(mv, retD)
            }
            Asm.ret(mv, retD)
        } else {
            unreachableTail()
        }
        if (handler != null) lambdaHandler(handler, l.inferredRetType, retD)
        emitTryCatches()
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    /** lambda 的 leave 处理器:指向本 lambda 的 Exit 取出携带的值作为返回值;指向别的 lambda 的原样放行。 */
    private fun lambdaHandler(handler: Label, ret: SemaType, retD: String) {
        mv.visitLabel(handler)
        val e = locals.alloc(EXIT)
        Asm.store(mv, EXIT, e)
        val rethrow = Label()
        Asm.load(mv, EXIT, e)
        mv.visitFieldInsn(GETFIELD, EXIT_CLASS, "target", OBJ)
        mv.visitVarInsn(ALOAD, 0)
        mv.visitJumpInsn(IF_ACMPNE, rethrow)
        Asm.load(mv, EXIT, e)
        mv.visitFieldInsn(GETFIELD, EXIT_CLASS, "value", OBJ)
        unboxTo(ret)
        Asm.ret(mv, retD)
        mv.visitLabel(rethrow)
        Asm.load(mv, EXIT, e)
        mv.visitInsn(ATHROW)
    }

    /**
     * 已终止状态的收尾:末尾可能留着只被跳转指向、后面没有指令的标签(条件发散的循环、全臂退出的
     * match……),补一条不可达的抛出,verifier 才不会报「落出代码结尾」。
     */
    private fun unreachableTail() {
        mv.visitInsn(ACONST_NULL)
        mv.visitInsn(ATHROW)
    }

    fun generateClinit(consts: List<LinkedConst>) {
        mv.visitCode()
        for (c in consts) {
            val init = c.init ?: continue
            expr(init)
            convert(init.type, c.type)
            mv.visitFieldInsn(PUTSTATIC, PROGRAM_CLASS, "C_" + ClassNames.sanitize(c.name), types.desc(c.type))
        }
        mv.visitInsn(RETURN)
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    // ================================================================== 变量

    private fun workDesc(t: SemaType): String = if (t is SemaType.Unit) "I" else types.desc(t)

    private fun declare(slotId: Int?, name: String, idx: Int, type: SemaType) {
        if (slotId != null) {
            bySlot[slotId] = idx
            slotTypes[slotId] = type
        }
        byName[name] = idx
        nameTypes[name] = type
    }

    /** 本帧的局部槽;这个名字是 lambda 的捕获时返回 null。 */
    private fun localOf(slotId: Int?, name: String): Int? = (if (slotId != null) bySlot[slotId] else null) ?: byName[name]

    /** 当前 lambda 的捕获表里的下标(与 lambda 类的字段 `c<下标>` 一一对应);不是捕获时返回 -1。 */
    private fun captureIndex(slotId: Int?, name: String): Int =
        lambda?.captures?.indexOfFirst { c -> if (slotId != null && c.slotId != null) c.slotId == slotId else c.name == name } ?: -1

    private fun loadVar(slotId: Int?, name: String, type: SemaType) {
        val d = types.desc(type)
        val local = localOf(slotId, name)
        if (local != null) {
            Asm.load(mv, d, local)
            return
        }
        val cap = captureIndex(slotId, name)
        if (cap < 0) throw JvmUnsupported("变量 `$name` 在 lambda 里不可见(既不是局部也不是捕获)")
        mv.visitVarInsn(ALOAD, 0)
        mv.visitFieldInsn(GETFIELD, ownerName, "c$cap", d)
    }

    private fun varSlot(slotId: Int?, name: String): Int =
        (if (slotId != null) bySlot[slotId] else null) ?: byName[name]
        ?: throw JvmUnsupported("变量 `$name` 没有对应的槽")

    private fun tempStore(desc: String): Int {
        val at = locals.alloc(desc)
        Asm.store(mv, desc, at)
        return at
    }

    // ================================================================== 语句

    private fun block(b: CoreBlock) {
        for (s in b.stmts) {
            stmt(s)
            if (terminated) return
        }
    }

    private fun stmt(s: CoreStmt) {
        when (s) {
            is CoreBindStmt -> {
                val unit = s.value.type is SemaType.Unit
                val d = if (unit) "I" else types.desc(s.value.type)
                exprSlot(s.value)
                val at = locals.alloc(d)
                Asm.store(mv, d, at)
                declare(s.slotId, s.name, at, s.value.type)
            }
            is CoreAssignStmt -> store(s.target, s.value, cow = fn == null || s !in fn.normal.skip)
            is CoreExprStmt -> {
                expr(s.expr)
                if (terminated) return
                // 汇合点(回边、分支出口)要求各路径栈深一致:丢弃的值必须在这里弹掉。
                if (!isStackless(s.expr.type)) Asm.pop(mv, types.desc(s.expr.type))
            }
            is CoreScopeStmt -> scoped { block(s.block) }
            is CoreMultiBranch -> multiBranch(s)
            is CoreWhileStmt -> whileStmt(s)
            is CoreExitStmt -> exit(s)
            is CoreBreakStmt -> jump(s.label, end = true)
            is CoreContinueStmt -> jump(s.label, end = false)
            else -> throw JvmUnsupported("语句 ${s::class.simpleName}")
        }
    }

    /** 新词法作用域:按名字的退路表在出口恢复(有 slotId 的绑定不受影响)。 */
    private fun scoped(body: () -> Unit) {
        val savedNames = HashMap(byName)
        val savedTypes = HashMap(nameTypes)
        body()
        byName.clear()
        byName.putAll(savedNames)
        nameTypes.clear()
        nameTypes.putAll(savedTypes)
    }

    private fun multiBranch(s: CoreMultiBranch) {
        val end = Label()
        var reached = false
        var allTerminated = s.elseBlock != null
        for (br in s.branches) {
            val next = Label()
            terminated = false
            expr(br.cond)
            if (terminated) {
                // 条件恒退出(发散):其余分支、else 与同块后续语句都不可达,只剩此前各臂跳到 end 的路径。
                mv.visitLabel(end)
                terminated = allTerminated && !reached
                return
            }
            mv.visitJumpInsn(IFEQ, next)
            scoped { block(br.block) }
            if (!terminated) {
                mv.visitJumpInsn(GOTO, end)
                reached = true
            }
            allTerminated = allTerminated && terminated
            mv.visitLabel(next)
        }
        terminated = false
        s.elseBlock?.let { elseBlock ->
            scoped { block(elseBlock) }
            allTerminated = allTerminated && terminated
        }
        mv.visitLabel(end)
        terminated = allTerminated
    }

    private fun whileStmt(s: CoreWhileStmt) {
        val condLabel = Label()
        val cont = if (s.step != null) Label() else condLabel
        val end = Label()
        var marker = -1
        var start: Label? = null
        var handler: Label? = null
        if (s.loopId != null && s.loopId in be.loopTargets) {
            // 被跨 lambda 的 break/continue 指向的循环:分配标记,退出经 Exit 异常落到下面的处理程序。
            marker = locals.alloc(OBJ)
            mv.visitTypeInsn(NEW, OBJECT_CLASS)
            mv.visitInsn(DUP)
            mv.visitMethodInsn(INVOKESPECIAL, OBJECT_CLASS, "<init>", "()V", false)
            Asm.store(mv, OBJ, marker)
            loopMarkers[s.loopId] = marker
            start = Label()
            handler = Label()
            tryCatch(start, handler, handler, EXIT_CLASS)
        }
        mv.visitLabel(condLabel)
        terminated = false
        expr(s.cond)
        if (terminated) {
            // 条件恒退出(发散):循环体与其后都不可达。try/catch 的标签仍要落齐,区间内以 goto 隔开
            // 处理器的入口(处理器的入口栈上是 Exit,不能从空栈落进去)。
            start?.let {
                mv.visitLabel(it)
                mv.visitJumpInsn(GOTO, end)
                loopHandler(handler!!, marker, cont, end)
            }
            if (s.step != null) mv.visitLabel(cont)
            mv.visitLabel(end)
            terminated = true
            return
        }
        mv.visitJumpInsn(IFEQ, end)
        start?.let { mv.visitLabel(it) }
        loops.addLast(LoopCtx(s.label, s.loopId, cont, end))
        scoped { block(s.body) }
        loops.removeLast()
        s.step?.let { step ->
            mv.visitLabel(cont)
            // 汇合点:continue 跳到这里,循环体正常走完也落到这里。循环体末尾的终止状态(比如体内最后一个
            // 语句各臂都退出了)只说明「落空」这一条路径,不能带进步进块——否则步进块只生成第一条语句,
            // 循环变量的写回丢失,循环就不再终止。
            terminated = false
            scoped { block(step) }
        }
        mv.visitJumpInsn(GOTO, condLabel)
        handler?.let { loopHandler(it, marker, cont, end) }
        mv.visitLabel(end)
        terminated = false
    }

    /** 循环的处理程序:落在循环标记上的 Break/Continue 转成跳转;其它帧的原样放行。 */
    private fun loopHandler(handler: Label, marker: Int, cont: Label, end: Label) {
        mv.visitLabel(handler)
        val e = locals.alloc(EXIT)
        Asm.store(mv, EXIT, e)
        val rethrow = Label()
        val isBreak = Label()
        Asm.load(mv, EXIT, e)
        mv.visitFieldInsn(GETFIELD, EXIT_CLASS, "target", OBJ)
        Asm.load(mv, OBJ, marker)
        mv.visitJumpInsn(IF_ACMPNE, rethrow)
        Asm.load(mv, EXIT, e)
        mv.visitFieldInsn(GETFIELD, EXIT_CLASS, "kind", "I")
        Asm.const(mv, 3)
        mv.visitJumpInsn(IF_ICMPEQ, isBreak)
        mv.visitJumpInsn(GOTO, cont)
        mv.visitLabel(isBreak)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(rethrow)
        Asm.load(mv, EXIT, e)
        mv.visitInsn(ATHROW)
    }

    /** break/continue 的目标:带标签找同标签的循环,不带标签找最内层循环(不管它有没有标签)。 */
    private fun jump(label: String?, end: Boolean) {
        val loop = (if (label != null) loops.lastOrNull { it.label == label } else loops.lastOrNull())
            ?: throw JvmUnsupported("break/continue 找不到目标循环")
        mv.visitJumpInsn(GOTO, if (end) loop.end else loop.cont)
        terminated = true
    }

    // ================================================================== 退出

    private fun exit(s: CoreExitStmt) {
        when (val t = s.target) {
            is CoreFrame.Function -> {
                if (lambda == null && fn != null && t.frameId == fn.frameId) localReturn(s) else nonLocal(s)
            }
            is CoreFrame.Lambda -> {
                if (lambda != null && t.frameId == lambda.frameId) lambdaLeave(s) else nonLocal(s)
            }
            is CoreFrame.Loop -> {
                // 函数体内(值形式 if/match 的臂里下降出来的)break、continue 是本地跳转;lambda 里才要抛出。
                if (lambda == null) {
                    val loop = loops.lastOrNull { it.loopId == t.loopId }
                        ?: throw JvmUnsupported("break/continue 找不到目标循环")
                    mv.visitJumpInsn(GOTO, if (s.effect == ExitEffect.Break) loop.end else loop.cont)
                    terminated = true
                } else {
                    nonLocal(s)
                }
            }
        }
    }

    private fun localReturn(s: CoreExitStmt) {
        val ret = fn!!.retType
        when (s.effect) {
            ExitEffect.Success -> {
                if (ret is SemaType.Or) {
                    val v = s.value
                    when {
                        // `return`(不带值):成功载荷是 Unit。
                        v == null || isStackless(v.type) -> {
                            if (v != null) expr(v)
                            Asm.const(mv, 0)
                            resFrom(true, ret.ok)
                        }
                        // 值已经是同一 Result 类型时透传,否则包成 ok。
                        v.type is SemaType.Or -> expr(v)
                        else -> resultNew(true, v, ret)
                    }
                    commit()
                    Asm.ret(mv, RES)
                } else {
                    val v = s.value
                    if (v != null && !isStackless(v.type)) {
                        expr(v)
                        convert(v.type, ret ?: v.type)
                    }
                    commit()
                    Asm.ret(mv, types.retDesc(ret))
                }
            }
            ExitEffect.Fail -> {
                val o = ret as? SemaType.Or ?: throw JvmUnsupported("非 or 函数里的 fail")
                resultNew(false, s.value ?: throw JvmUnsupported("fail 没有值"), o)
                Asm.ret(mv, RES)
            }
            else -> throw JvmUnsupported("具名函数出口 ${s.effect}")
        }
        terminated = true
    }

    private fun lambdaLeave(s: CoreExitStmt) {
        val retD = types.retDesc(lambda!!.inferredRetType)
        val v = s.value
        if (v != null && v.type !is SemaType.Unit) expr(v) else Asm.zero(mv, retD)
        Asm.ret(mv, retD)
        terminated = true
    }

    /**
     * 非局部退出:抛出 Exit(种类, 目标帧标记, 已按目标函数返回类型打包的值)。目标函数返回
     * Result 时值是 Res,否则装箱;途经的帧不拦截。
     */
    private fun nonLocal(s: CoreExitStmt) {
        val effect = s.effect
        val kind = when (effect) {
            ExitEffect.Success -> 1
            ExitEffect.Fail -> 2
            ExitEffect.Break -> 3
            ExitEffect.Continue -> 4
        }
        mv.visitTypeInsn(NEW, EXIT_CLASS)
        mv.visitInsn(DUP)
        Asm.const(mv, kind)
        when (val t = s.target) {
            is CoreFrame.Function -> {
                if (frameLocal < 0) throw JvmUnsupported("非局部退出没有目标帧(函数 ${t.frameId})")
                Asm.load(mv, OBJ, frameLocal)
            }
            is CoreFrame.Loop -> {
                val m = loopMarkers[t.loopId] ?: throw JvmUnsupported("跨 lambda 的 break/continue 找不到循环标记")
                Asm.load(mv, OBJ, m)
            }
            is CoreFrame.Lambda -> {
                // 跨 lambda 的 leave@label:目标是那个 lambda 对象本身(经构造器转发进来的引用)。
                val m = lambdaRefs[t.frameId] ?: throw JvmUnsupported("跨 lambda 的 leave 找不到目标 lambda 的引用")
                Asm.load(mv, OBJ, m)
            }
            else -> throw JvmUnsupported("退出目标 $t")
        }
        if (effect == ExitEffect.Break || effect == ExitEffect.Continue) {
            mv.visitInsn(ACONST_NULL)
        } else {
            val v = s.value
            val ret = when (val target = s.target) {
                is CoreFrame.Function -> be.functionByFrame(target.frameId)?.retType
                is CoreFrame.Lambda -> be.lambdasByFrame[target.frameId]?.inferredRetType
                else -> null
            }
            if (ret is SemaType.Or) {
                // 与 localReturn 同一条规则:值已经是 Result 类型时透传,否则包成 ok;不带值的退出载荷是 Unit。
                when {
                    v == null || isStackless(v.type) -> {
                        if (v != null) expr(v)
                        Asm.const(mv, 0)
                        resFrom(effect == ExitEffect.Success, ret.ok)
                    }
                    v.type is SemaType.Or -> expr(v)
                    else -> resultNew(effect == ExitEffect.Success, v, ret)
                }
            } else if (v == null || isStackless(v.type)) {
                if (v != null) expr(v)
                mv.visitInsn(ACONST_NULL)
            } else {
                expr(v)
                Asm.box(mv, types.desc(v.type))
            }
        }
        mv.visitMethodInsn(INVOKESPECIAL, EXIT_CLASS, "<init>", "(ILjava/lang/Object;Ljava/lang/Object;)V", false)
        mv.visitInsn(ATHROW)
        terminated = true
    }

    /** inout 参数的写回:成功提交,失败丢弃。 */
    private fun commit() {
        for (io in inouts) {
            Asm.load(mv, io.cellDesc, io.cell)
            Asm.const(mv, 0)
            Asm.load(mv, io.workDesc, io.work)
            Asm.arrayStore(mv, io.cellDesc.substring(1))
        }
    }

    /** 栈上的 Object(非局部退出携带的值)→ 返回类型。 */
    private fun unboxTo(t: SemaType?) {
        if (t == null || isStackless(t)) {
            Asm.pop(mv, OBJ)
            return
        }
        val d = types.desc(t)
        when (d) {
            "I", "J", "F", "D", BIG -> Asm.unbox(mv, d)
            else -> Asm.checkcast(mv, d)
        }
        normalize(t)
    }

    // ================================================================== 表达式

    /** 浮点字面量按最终类型物化；f32/f64 直取 bits，f16/f128 沿用 JVM 的 F/D 承载。 */
    private fun pushFloat(value: FloatLiteral, type: SemaType) {
        val bits = type as? SemaType.Bits ?: throw JvmUnsupported("浮点常量类型 $type")
        val ieee = value.materialize(IeeeFormat.fromWidth(bits.width))
        when (bits.width) {
            16 -> mv.visitLdcInsn(
                when {
                    ieee.isNaN -> Float.NaN
                    ieee.isInfinite -> if (ieee.negative) Float.NEGATIVE_INFINITY else Float.POSITIVE_INFINITY
                    ieee.isZero -> if (ieee.negative) -0.0f else 0.0f
                    else -> ieee.toRational()!!.toFloat()
                },
            )

            32 -> mv.visitLdcInsn(Float.fromBits(ieee.bits.toInt()))
            64 -> mv.visitLdcInsn(Double.fromBits(ieee.bits.toLong()))
            128 -> mv.visitLdcInsn(
                when {
                    ieee.isNaN -> Double.NaN
                    ieee.isInfinite -> if (ieee.negative) Double.NEGATIVE_INFINITY else Double.POSITIVE_INFINITY
                    ieee.isZero -> if (ieee.negative) -0.0 else 0.0
                    else -> ieee.toRational()!!.toDouble()
                },
            )
        }
    }

    fun expr(e: CoreExpr) {
        when (e) {
            is lumos.ast.core.CoreIntLit -> pushInt(e.value, e.type)
            is lumos.ast.core.CoreFloatLit -> pushFloat(e.value, e.type)
            is lumos.ast.core.CoreBoolLit -> Asm.const(mv, if (e.value) 1 else 0)
            is lumos.ast.core.CoreTriboolLit -> Asm.const(mv, e.value.code)
            is lumos.ast.core.CoreCharLit -> Asm.const(mv, e.value)
            is lumos.ast.core.CoreStringLit -> mv.visitLdcInsn(e.value)
            is CoreTrapExpr -> {
                mv.visitLdcInsn(e.message)
                mv.visitMethodInsn(INVOKESTATIC, RT, "trap", "(Ljava/lang/String;)Ljava/lang/Void;", false)
                // Kotlin Nothing 在 JVM 上是 java.lang.Void；实际总抛 Trap，pop 仅用于栈深平衡。
                mv.visitInsn(POP)
                terminated = true
            }
            is lumos.ast.core.CoreZeroExpr -> if (!isStackless(e.type)) zeroOf(e.type)
            is CoreNameExpr -> name(e)
            is CoreBinaryExpr -> binary(e)
            is CoreUnaryMinus -> {
                expr(e.inner)
                when (types.desc(e.type)) {
                    "I" -> mv.visitInsn(INEG)
                    "J" -> mv.visitInsn(LNEG)
                    "F" -> mv.visitInsn(FNEG)
                    "D" -> mv.visitInsn(DNEG)
                    else -> {
                        bigMethod("negate", "()")
                        bigNorm(e.type)
                    }
                }
                normalize(e.type)
            }
            is CoreCastExpr -> cast(e)
            is CoreFieldExpr -> fieldRead(e)
            is CoreIndexExpr -> indexRead(e)
            is CoreDerefExpr -> derefRead(e)
            is CoreMutNewExpr -> mutNew(e.value)
            is CoreMapLit -> mapLit(e)
            is CoreCallExpr -> call(e)
            is CoreNewExpr -> newStruct(e)
            is CoreArrayLit -> arrayLit(e)
            is CoreTagExpr -> tagRead(e)
            is CorePayloadExpr -> payloadRead(e)
            is CoreResultExpr -> resultNew(e.variant == "ok", e.args.first(), e.type as SemaType.Or)
            is CoreLambdaExpr -> closure(e)
            is CoreBlockExpr -> blockValue(e.block, e.type)
            is CoreFnAddrExpr -> be.adapterRef(mv, e.fnName, e.type as SemaType.Fun)
            else -> throw JvmUnsupported("表达式 ${e::class.simpleName}")
        }
    }

    /**
     * 求值成恰占一个栈位的值。约定 Unit 类型的表达式经 [expr] 求值后不占栈位(void 调用、
     * 分支尾、读取 Unit 名字都是如此);要落到槽位、字段、元素、实参位置时用这个补哑元 0。
     */
    private fun exprSlot(e: CoreExpr) {
        expr(e)
        if (isStackless(e.type)) Asm.const(mv, 0)
    }

    private fun pushInt(v: java.math.BigInteger, t: SemaType) {
        when (types.desc(t)) {
            "I" -> Asm.const(mv, v.toInt())
            "J" -> Asm.const(mv, v.toLong())
            else -> {
                mv.visitLdcInsn(v.toString())
                callRt("big", "(Ljava/lang/String;)$BIG")
            }
        }
    }

    /** 零值:Result 的零值是 err 侧载荷为零的失败结果(与 zeroValue 同)。 */
    private fun zeroOf(t: SemaType) {
        when (val d = types.desc(t)) {
            "I", "J", "F", "D" -> Asm.zero(mv, d)
            RES -> callRt("resErrZero", "()$RES")
            BIG -> callRt("bigZero", "()$BIG")
            else -> mv.visitInsn(ACONST_NULL)
        }
    }

    private fun name(e: CoreNameExpr) {
        when (val sym = e.symbol) {
            is lumos.ast.FunSymbol -> be.adapterRef(mv, e.name, e.type as SemaType.Fun)
            is ConstSymbol -> {
                if (sym.linked) {
                    mv.visitFieldInsn(GETSTATIC, PROGRAM_CLASS, "C_" + ClassNames.sanitize(sym.name), types.desc(e.type))
                } else {
                    pushSurface(sym.value, e.type)
                }
            }
            is VariantSymbol -> {
                if (types.isFlatVariant(sym.variantTypeName)) Asm.const(mv, sym.tag)
                else newVariant(sym.variantTypeName, sym.tag, null, null)
            }
            is BuiltinSymbol -> throw JvmUnsupported("内建 `${e.name}` 作为值")
            is MarkSymbol -> Asm.const(mv, 0)
            else -> {
                if (e.type is SemaType.Fun && isNamedFunction(e)) {
                    be.adapterRef(mv, e.name, e.type as SemaType.Fun)
                } else if (isStackless(e.type)) {
                    // Unit/mark 不占栈位:槽里只有哑元 0,读它没有效果。
                } else {
                    loadVar(e.slotId, e.name, e.type)
                }
            }
        }
    }

    /** 常量的初值(surface 字面量):CoreEval 之后仍留着的常量引用只可能是字面量。 */
    private fun pushSurface(x: lumos.ast.Expr?, type: SemaType) {
        when (x) {
            is lumos.standard.ast.IntLit -> pushInt(x.value, type)
            is lumos.standard.ast.FloatLit -> pushFloat(x.value, type)
            is lumos.standard.ast.StringLit -> mv.visitLdcInsn(x.value)
            is lumos.standard.ast.BoolLit -> Asm.const(mv, if (x.value) 1 else 0)
            is lumos.standard.ast.TriboolLit -> Asm.const(mv, x.value.code)
            is lumos.standard.ast.CharLit -> Asm.const(mv, x.value)
            else -> throw JvmUnsupported("常量初值 ${x?.let { it::class.simpleName }}(编译期未折叠)")
        }
    }

    /** 块的值 = 末尾那条非 Unit 的表达式语句;没有就是零值。 */
    private fun blockValue(b: CoreBlock, type: SemaType) {
        val last = b.stmts.lastOrNull()
        var pushed = false
        for (s in b.stmts) {
            if (s === last && s is CoreExprStmt && !isStackless(s.expr.type)) {
                expr(s.expr)
                pushed = true
            } else {
                stmt(s)
            }
            if (terminated) return
        }
        if (!pushed && !isStackless(type)) zeroOf(type)
    }

    // ================================================================== 运算

    private fun binary(e: CoreBinaryExpr) {
        when (e.op) {
            BinOp.BoolAnd, BinOp.BoolOr -> {
                val end = Label()
                expr(e.left)
                if (terminated) return
                mv.visitInsn(DUP)
                mv.visitJumpInsn(if (e.op == BinOp.BoolAnd) IFEQ else IFNE, end)
                Asm.pop(mv, "I")
                expr(e.right)
                mv.visitLabel(end)
                // 右侧恒退出(run { return … })时短路路径仍然要续下去,表达式的值就是左侧:
                // 不能因为右侧把整个表达式当成已终止。
                terminated = false
            }
            BinOp.Eq, BinOp.Ne -> equality(e)
            BinOp.Lt, BinOp.Le, BinOp.Gt, BinOp.Ge -> compare(e)
            else -> arith(e)
        }
    }

    private fun isShift(op: BinOp) = op == BinOp.Shl || op == BinOp.Shr || op == BinOp.Rol || op == BinOp.Ror

    private fun arith(e: CoreBinaryExpr) {
        val r = e.type
        val op = e.op
        if (op == BinOp.Add && r is SemaType.Str) {
            expr(e.left)
            expr(e.right)
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "concat", "(Ljava/lang/String;)Ljava/lang/String;", false)
            return
        }
        val d = types.desc(r)
        val w = types.width(r) ?: 0
        val signed = !r.isUnsignedInt
        expr(e.left)
        convert(e.left.type, r)
        if (op == BinOp.Div || op == BinOp.Mod) {
            // 两侧都存进临时(保持从左到右求值);除零在除数上检查;按 a、b 的顺序压回。
            val a = tempStore(d)
            expr(e.right)
            convert(e.right.type, r)
            when (d) {
                "I" -> callRt("checkDiv", "(I)I")
                "J" -> callRt("checkDivL", "(J)J")
                BIG -> callRt("checkBig", "($BIG)$BIG")
            }
            val b = tempStore(d)
            Asm.load(mv, d, a)
            Asm.load(mv, d, b)
        } else {
            expr(e.right)
            if (isShift(op)) {
                convertToShiftAmount(e.right.type)
                // 窄宽度/宽整数的移位量按位宽取模。
                if (w < (if (d == "J") 64 else 32)) {
                    Asm.const(mv, w)
                    mv.visitInsn(IREM)
                }
            } else {
                convert(e.right.type, r)
            }
        }
        val narrow = d == "I" && w < 32 || d == "J" && w < 64
        // f16 用 float 承载(§5.1):运算在 float 精度下进行后必须舍回 f16 精度,
        // 否则 (2048.0'f16 + 1.0'f16) 在 float 下得 2049 而 f16 语义是 2048。
        val doF16 = r is SemaType.Bits && r.width == 16
        when (d) {
            "I" -> when (op) {
                BinOp.Add -> mv.visitInsn(IADD)
                BinOp.Sub -> mv.visitInsn(ISUB)
                BinOp.Mul -> mv.visitInsn(IMUL)
                BinOp.Div -> if (signed) mv.visitInsn(IDIV) else callRt("divU32", "(II)I")
                BinOp.Mod -> if (signed) mv.visitInsn(IREM) else callRt("remU32", "(II)I")
                BinOp.BitAnd -> mv.visitInsn(IAND)
                BinOp.BitOr -> mv.visitInsn(IOR)
                BinOp.BitXor -> mv.visitInsn(IXOR)
                BinOp.Shl -> mv.visitInsn(ISHL)
                BinOp.Shr -> mv.visitInsn(if (signed) ISHR else IUSHR)
                BinOp.Rol -> rot("I", w, narrow, signed, left = true)
                BinOp.Ror -> rot("I", w, narrow, signed, left = false)
                else -> throw JvmUnsupported("运算 $op")
            }
            "J" -> when (op) {
                BinOp.Add -> mv.visitInsn(LADD)
                BinOp.Sub -> mv.visitInsn(LSUB)
                BinOp.Mul -> mv.visitInsn(LMUL)
                BinOp.Div -> if (signed) mv.visitInsn(LDIV) else callRt("divU64", "(JJ)J")
                BinOp.Mod -> if (signed) mv.visitInsn(LREM) else callRt("remU64", "(JJ)J")
                BinOp.BitAnd -> mv.visitInsn(LAND)
                BinOp.BitOr -> mv.visitInsn(LOR)
                BinOp.BitXor -> mv.visitInsn(LXOR)
                BinOp.Shl -> mv.visitInsn(LSHL)
                BinOp.Shr -> mv.visitInsn(if (signed) LSHR else LUSHR)
                BinOp.Rol -> rot("J", w, narrow, signed, left = true)
                BinOp.Ror -> rot("J", w, narrow, signed, left = false)
                else -> throw JvmUnsupported("运算 $op")
            }
            "F" -> {
                // f16 用 float 承载(§5.1):运算在 float 精度下进行后必须舍回 f16 精度,
                // 否则 (2048.0'f16 + 1.0'f16) 在 float 下得 2049 而 f16 语义是 2048。
                val doF16 = r is SemaType.Bits && r.width == 16
                when (op) {
                    BinOp.Add -> { mv.visitInsn(FADD); callRt("canonF", "(F)F"); if (doF16) callRt("roundF16", "(F)F") }
                    BinOp.Sub -> { mv.visitInsn(FSUB); callRt("canonF", "(F)F"); if (doF16) callRt("roundF16", "(F)F") }
                    BinOp.Mul -> { mv.visitInsn(FMUL); callRt("canonF", "(F)F"); if (doF16) callRt("roundF16", "(F)F") }
                    BinOp.Div -> { mv.visitInsn(FDIV); callRt("canonF", "(F)F"); if (doF16) callRt("roundF16", "(F)F") }
                    BinOp.Mod -> { mv.visitInsn(FREM); callRt("canonF", "(F)F"); if (doF16) callRt("roundF16", "(F)F") }
                    else -> throw JvmUnsupported("浮点上的 $op")
                }
            }
            "D" -> when (op) {
                BinOp.Add -> { mv.visitInsn(DADD); callRt("canonD", "(D)D") }
                BinOp.Sub -> { mv.visitInsn(DSUB); callRt("canonD", "(D)D") }
                BinOp.Mul -> { mv.visitInsn(DMUL); callRt("canonD", "(D)D") }
                BinOp.Div -> { mv.visitInsn(DDIV); callRt("canonD", "(D)D") }
                BinOp.Mod -> { mv.visitInsn(DREM); callRt("canonD", "(D)D") }
                else -> throw JvmUnsupported("浮点上的 $op")
            }
            else -> when (op) {
                BinOp.Add -> bigMethod("add")
                BinOp.Sub -> bigMethod("subtract")
                BinOp.Mul -> bigMethod("multiply")
                BinOp.Div -> if (signed) bigMethod("divide") else bigUnsigned("bigDivUnsigned", w)
                BinOp.Mod -> if (signed) bigMethod("remainder") else bigUnsigned("bigRemUnsigned", w)
                BinOp.BitAnd -> bigMethod("and")
                BinOp.BitOr -> bigMethod("or")
                BinOp.BitXor -> bigMethod("xor")
                BinOp.Shl -> bigMethod("shiftLeft", "(I)")
                BinOp.Shr -> if (signed) bigMethod("shiftRight", "(I)") else bigShift("bigShrUnsigned", w)
                BinOp.Rol -> bigShift("bigRol", w)
                BinOp.Ror -> bigShift("bigRor", w)
                else -> throw JvmUnsupported("宽整数上的 $op")
            }
        }
        if (d == BIG) bigNorm(r) else normalize(r)
    }

    /** 循环移位:整字宽度用 JDK 的内建,窄宽度在低 w 位内旋转(栈上已有 v 与 n)。 */
    private fun rot(d: String, w: Int, narrow: Boolean, signed: Boolean, left: Boolean) {
        if (d == "I") {
            if (narrow) {
                Asm.const(mv, w)
                callRt(if (left) "rotl" else "rotr", "(III)I")
            } else {
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", if (left) "rotateLeft" else "rotateRight", "(II)I", false)
            }
        } else {
            if (narrow) {
                Asm.const(mv, w)
                callRt(if (left) "rotlL" else "rotrL", "(JII)J")
            } else {
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Long", if (left) "rotateLeft" else "rotateRight", "(JI)J", false)
            }
        }
    }

    private fun convertToShiftAmount(from: SemaType) {
        when (types.desc(from)) {
            "J" -> mv.visitInsn(L2I)
            BIG -> {
                callRt("bigToLong", "($BIG)J")
                mv.visitInsn(L2I)
            }
        }
    }

    /** BigInteger 的实例方法:[args] 是参数部分(含括号),返回类型固定是 BigInteger。 */
    private fun bigMethod(name: String, args: String = "($BIG)") {
        mv.visitMethodInsn(INVOKEVIRTUAL, BIG_CLASS, name, "$args$BIG", false)
    }

    private fun bigNorm(t: SemaType) {
        Asm.const(mv, types.width(t) ?: 0)
        Asm.const(mv, if (t.isUnsignedInt) 0 else 1)
        callRt("bigNorm", "(${BIG}IZ)$BIG")
    }

    private fun bigUnsigned(name: String, w: Int) {
        Asm.const(mv, w)
        callRt(name, "(${BIG}${BIG}I)$BIG")
    }

    private fun bigShift(name: String, w: Int) {
        Asm.const(mv, w)
        callRt(name, "(${BIG}II)$BIG")
    }

    private fun cmpOpcode(op: BinOp): Int = when (op) {
        BinOp.Lt -> IFLT
        BinOp.Le -> IFLE
        BinOp.Gt -> IFGT
        BinOp.Ge -> IFGE
        BinOp.Eq -> IFEQ
        else -> IFNE
    }

    private fun intCmpOpcode(op: Int): Int = when (op) {
        IFLT -> IF_ICMPLT
        IFLE -> IF_ICMPLE
        IFGT -> IF_ICMPGT
        IFGE -> IF_ICMPGE
        IFEQ -> IF_ICMPEQ
        else -> IF_ICMPNE
    }

    /** 比较时两侧提升到的类型:同为整数取宽的一侧,整浮混合取浮点一侧。 */
    private fun promote(a: SemaType, b: SemaType): SemaType {
        val fa = types.isFloat(a)
        val fb = types.isFloat(b)
        if (fa != fb) return if (fa) a else b
        val wa = types.width(a) ?: 32
        val wb = types.width(b) ?: 32
        return if (wa >= wb) a else b
    }

    private fun compare(e: CoreBinaryExpr) {
        val a = e.left.type
        val b = e.right.type
        val common = promote(a, b)
        exprSlot(e.left)
        convert(a, common)
        exprSlot(e.right)
        convert(b, common)
        val hit = Label()
        val end = Label()
        cmpJump(common, cmpOpcode(e.op), hit)
        Asm.const(mv, 0)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(hit)
        Asm.const(mv, 1)
        mv.visitLabel(end)
    }

    /** 栈上两个 t 类型的值:条件成立跳 [target]。 */
    private fun cmpJump(t: SemaType, op: Int, target: Label) {
        when (types.desc(t)) {
            "I" -> {
                if (t.isUnsignedInt) {
                    // 翻转符号位后按有符号比较。
                    Asm.const(mv, Int.MIN_VALUE)
                    mv.visitInsn(IXOR)
                    mv.visitInsn(SWAP)
                    Asm.const(mv, Int.MIN_VALUE)
                    mv.visitInsn(IXOR)
                    mv.visitInsn(SWAP)
                }
                mv.visitJumpInsn(intCmpOpcode(op), target)
            }
            "J" -> {
                if (t.isUnsignedInt) callRt("cmpU64", "(JJ)I") else mv.visitInsn(LCMP)
                mv.visitJumpInsn(op, target)
            }
            "F" -> {
                mv.visitInsn(if (op == IFLT || op == IFLE || op == IFEQ || op == IFNE) FCMPL else FCMPG)
                mv.visitJumpInsn(op, target)
            }
            "D" -> {
                mv.visitInsn(if (op == IFLT || op == IFLE || op == IFEQ || op == IFNE) DCMPL else DCMPG)
                mv.visitJumpInsn(op, target)
            }
            else -> {
                if (t.isUnsignedInt) {
                    Asm.const(mv, types.width(t) ?: 0)
                    callRt("bigCmpUnsigned", "(${BIG}${BIG}I)I")
                } else {
                    mv.visitMethodInsn(INVOKEVIRTUAL, BIG_CLASS, "compareTo", "($BIG)I", false)
                }
                mv.visitJumpInsn(op, target)
            }
        }
    }

    /** 栈上两个同形态的数值:相等为 1,否则 0。 */
    private fun numericEq(d: String) {
        val hit = Label()
        val end = Label()
        cmpJumpByDesc(d, IFEQ, hit)
        Asm.const(mv, 0)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(hit)
        Asm.const(mv, 1)
        mv.visitLabel(end)
    }

    private fun cmpJumpByDesc(d: String, op: Int, target: Label) {
        when (d) {
            "I" -> mv.visitJumpInsn(intCmpOpcode(op), target)
            "J" -> {
                mv.visitInsn(LCMP)
                mv.visitJumpInsn(op, target)
            }
            "F" -> {
                mv.visitInsn(FCMPL)
                mv.visitJumpInsn(op, target)
            }
            "D" -> {
                mv.visitInsn(DCMPL)
                mv.visitJumpInsn(op, target)
            }
            else -> {
                mv.visitMethodInsn(INVOKEVIRTUAL, BIG_CLASS, "compareTo", "($BIG)I", false)
                mv.visitJumpInsn(op, target)
            }
        }
    }

    private fun equality(e: CoreBinaryExpr) {
        val t = e.left.type
        val d = types.desc(t)
        if (d == "I" || d == "J" || d == "F" || d == "D" || d == BIG) {
            compare(e)
            return
        }
        if (t is SemaType.Mut || t is SemaType.Or || t is SemaType.Fun) throw JvmUnsupported("`==` 用在 $t 上")
        expr(e.left)
        expr(e.right)
        if (t is SemaType.Str) {
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false)
        } else {
            callRt("valueEq", "(Ljava/lang/Object;Ljava/lang/Object;)Z")
        }
        if (e.op == BinOp.Ne) {
            Asm.const(mv, 1)
            mv.visitInsn(IXOR)
        }
    }

    /** 按位宽/符号归一化(窄于一个 JVM 字的整数在运算后回到自己的域)。 */
    private fun normalize(t: SemaType) {
        if (t !is SemaType.Bits || t.arith == NumArithFloat) return
        val signed = !t.isUnsignedInt
        when (types.desc(t)) {
            "I" -> if (t.width < 32) {
                Asm.const(mv, t.width)
                callRt(if (signed) "sext" else "zext", "(II)I")
            }
            "J" -> if (t.width < 64) {
                Asm.const(mv, t.width)
                callRt(if (signed) "sextL" else "zextL", "(JI)J")
            }
        }
    }

    private val NumArithFloat get() = lumos.ast.NumArith.Float

    private fun isF16(t: SemaType): Boolean =
        t is SemaType.Bits && t.arith == NumArithFloat && t.width == 16

    /** 不占栈位的值:Unit 与 mark(mark 是只存在于类型层面的零尺寸值)。 */
    private fun isStackless(t: SemaType) = t is SemaType.Unit || t is SemaType.Mark

    /** 数值转换:栈上的 from 值 → to 值。 */
    private fun convert(from: SemaType, to: SemaType) {
        val a = types.desc(from)
        val b = types.desc(to)
        if (a == b) {
            if (a == "I" || a == "J") normalize(to)
            else if (a == "F" && isF16(to) && !isF16(from)) callRt("roundF16", "(F)F")
            return
        }
        val u = from.isUnsignedInt
        when {
            a == "I" && b == "J" -> {
                if (u) {
                    mv.visitInsn(I2L)
                    mv.visitLdcInsn(0xFFFFFFFFL)
                    mv.visitInsn(LAND)
                } else {
                    mv.visitInsn(I2L)
                }
                normalize(to)
            }
            a == "J" && b == "I" -> {
                mv.visitInsn(L2I)
                normalize(to)
            }
            a == "I" && (b == "F" || b == "D") -> {
                if (u) {
                    mv.visitInsn(I2L)
                    mv.visitLdcInsn(0xFFFFFFFFL)
                    mv.visitInsn(LAND)
                    mv.visitInsn(if (b == "F") L2F else L2D)
                } else {
                    mv.visitInsn(if (b == "F") I2F else I2D)
                }
                if (b == "F" && isF16(to)) callRt("roundF16", "(F)F")
            }
            a == "J" && (b == "F" || b == "D") -> {
                if (u) callRt(if (b == "F") "u64ToFloat" else "u64ToDouble", if (b == "F") "(J)F" else "(J)D")
                else mv.visitInsn(if (b == "F") L2F else L2D)
                if (b == "F" && isF16(to)) callRt("roundF16", "(F)F")
            }
            (a == "F" || a == "D") && b == "I" -> {
                // 向零截断并饱和到目标宽度(原生 emitSaturatingFpToInt 同语义):JVM 的 F2I/D2I
                // 只饱和到 int 域,窄于 32 位的目标(i8/i16/u8/u16)要按目标位宽 clamp。
                val w = types.width(to) ?: 32
                Asm.const(mv, w)
                Asm.const(mv, if (to.isUnsignedInt) 1 else 0)
                callRt(if (a == "F") "floatToSatInt" else "doubleToSatInt", if (a == "F") "(FIZ)I" else "(DIZ)I")
            }
            (a == "F" || a == "D") && b == "J" -> {
                val w = types.width(to) ?: 64
                Asm.const(mv, w)
                Asm.const(mv, if (to.isUnsignedInt) 1 else 0)
                callRt(if (a == "F") "floatToSatLong" else "doubleToSatLong", if (a == "F") "(FIZ)J" else "(DIZ)J")
            }
            a == "F" && b == "D" -> { mv.visitInsn(F2D); callRt("canonD", "(D)D") }
            a == "D" && b == "F" -> {
                if (isF16(to)) callRt("roundF16D", "(D)F")
                else { mv.visitInsn(D2F); callRt("canonF", "(F)F") }
            }
            a == "I" && b == BIG -> {
                mv.visitInsn(I2L)
                Asm.const(mv, if (u) 1 else 0)
                callRt("bigFromLong", "(JZ)$BIG")
            }
            a == "J" && b == BIG -> {
                Asm.const(mv, if (u) 1 else 0)
                callRt("bigFromLong", "(JZ)$BIG")
            }
            a == BIG && b == "I" -> {
                callRt("bigToLong", "($BIG)J")
                mv.visitInsn(L2I)
                normalize(to)
            }
            a == BIG && b == "J" -> {
                callRt("bigToLong", "($BIG)J")
                normalize(to)
            }
            a == BIG && b == "F" -> {
                callRt("bigToFloat", "($BIG)F")
                if (isF16(to)) callRt("roundF16", "(F)F")
            }
            a == BIG && b == "D" -> callRt("bigToDouble", "($BIG)D")
            (a == "F" || a == "D") && b == BIG -> {
                // 高精度浮点 → 宽整数:double 截断到 long 会丢精度(1p400'f128 to i128
                // 期望 i128 max)。用 BigDecimal 精确展开 + 饱和。
                val w = types.width(to) ?: 128
                Asm.const(mv, w)
                Asm.const(mv, if (to.isUnsignedInt) 1 else 0)
                callRt(if (a == "F") "floatToSatBig" else "doubleToSatBig", if (a == "F") "(FIZ)$BIG" else "(DIZ)$BIG")
            }
            a == OBJ && b != OBJ -> Asm.checkcast(mv, b)
        }
    }

    // ================================================================== 转换

    private fun cast(e: CoreCastExpr) {
        val from = e.inner.type
        val to = e.type
        if (e.fallible) {
            // 可失败转换:转过去再转回来,不变即在域内;否则 err(CastErr)。
            val target = (to as SemaType.Or).ok
            val fd = types.desc(from)
            val td = types.desc(target)
            expr(e.inner)
            val f = tempStore(fd)
            Asm.load(mv, fd, f)
            convert(from, target)
            val t = tempStore(td)
            Asm.load(mv, td, t)
            convert(target, from)
            Asm.load(mv, fd, f)
            numericEq(fd)
            val bad = Label()
            val end = Label()
            mv.visitJumpInsn(IFEQ, bad)
            Asm.load(mv, td, t)
            resFrom(true, target)
            mv.visitJumpInsn(GOTO, end)
            mv.visitLabel(bad)
            Asm.const(mv, 0)
            callStaticRes("errInt", "(I)$RES")
            mv.visitLabel(end)
            return
        }
        expr(e.inner)
        if (e.kind == ConversionKind.Reinterpretation) reinterpret(fd = types.desc(from), td = types.desc(to), from, to)
        else convert(from, to)
    }

    /** 位模式重解释(与 LLVM 的 bitcast 同):浮点 ↔ 同宽整数。 */
    private fun reinterpret(fd: String, td: String, from: SemaType, to: SemaType) {
        val widthOf: (SemaType) -> Int = { t -> (t as? SemaType.Bits)?.width ?: 0 }
        val fw = widthOf(from)
        val tw = widthOf(to)
        when {
            // 整数 ↔ 整数:位模式原样(同一 JVM 形态时什么都不做;跨宽度按源类型的符号/零扩展补位)。
            from is SemaType.Bits && to is SemaType.Bits && from.arith != NumArithFloat && to.arith != NumArithFloat -> {
                convert(from, to)
                return
            }
            fd == "F" && td == "I" && tw == 32 -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false)
            fd == "I" && td == "F" && fw == 32 -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false)
            fd == "D" && td == "J" && tw == 64 -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false)
            fd == "J" && td == "D" && fw == 64 -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false)
            fd == "F" && td == "J" -> {
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false)
                mv.visitInsn(I2L)
            }
            fd == "D" && td == "I" -> {
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false)
                mv.visitInsn(L2I)
            }
            else -> throw JvmUnsupported("位重解释 $from → $to")
        }
        normalize(to)
    }

    // ================================================================== 聚合的读

    private fun fieldRead(e: CoreFieldExpr) {
        val rt = e.receiver.type
        when {
            rt is SemaType.Struct -> {
                val internal = types.structInternal(rt.name)
                expr(e.receiver)
                if (e.type is SemaType.Unit) {
                    // Unit 字段里只有哑元 0:接收者照常求值(副作用),不压栈位。
                    Asm.pop(mv, OBJ)
                    return
                }
                val fd = be.fieldDesc(rt.name, e.field)
                mv.visitFieldInsn(GETFIELD, internal, be.fieldName(rt.name, e.field), fd)
                unerase(fd == OBJ, e.type)
            }
            rt is SemaType.Variant -> {
                expr(e.receiver)
                if (!types.isFlatVariant(rt.name)) mv.visitFieldInsn(GETFIELD, types.variantInternal(rt.name), "tag", "I")
                tableLookup(rt.name, e.field, e.type)
            }
            else -> throw JvmUnsupported("字段 `${e.field}`(接收者类型 $rt)")
        }
    }

    /** 变体的 `.name` 与 enum 表的列:按 tag 分派到编译期已知的常量。 */
    private fun tableLookup(typeName: String, field: String, resultType: SemaType) {
        val enum = be.enums[typeName]
        val values: List<lumos.ast.Expr?> = when {
            enum != null && field == "name" -> enum.rows.map { lumos.standard.ast.StringLit(it.name, it.span) }
            enum != null -> {
                val col = enum.columns.indexOfFirst { it.name == field }
                if (col < 0) throw JvmUnsupported("enum `$typeName` 没有列 `$field`")
                enum.rows.map { it.values.getOrNull(col) }
            }
            field == "name" -> be.variants[typeName]?.variants?.map { lumos.standard.ast.StringLit(it.name, it.span) }
                ?: throw JvmUnsupported("变体 `$typeName` 没有声明")
            else -> throw JvmUnsupported("变体 `$typeName` 的字段 `$field`")
        }
        val dflt = Label()
        val end = Label()
        val labels = Array(values.size) { Label() }
        mv.visitLookupSwitchInsn(dflt, IntArray(values.size) { it }, labels)
        for ((i, v) in values.withIndex()) {
            mv.visitLabel(labels[i])
            pushLiteral(v, resultType)
            mv.visitJumpInsn(GOTO, end)
        }
        mv.visitLabel(dflt)
        zeroOf(resultType)
        mv.visitLabel(end)
    }

    private fun pushLiteral(x: lumos.ast.Expr?, type: SemaType) {
        when (x) {
            is lumos.standard.ast.IntLit -> pushInt(x.value, type)
            is lumos.standard.ast.FloatLit -> pushFloat(x.value, type)
            is lumos.standard.ast.StringLit -> mv.visitLdcInsn(x.value)
            is lumos.standard.ast.BoolLit -> Asm.const(mv, if (x.value) 1 else 0)
            is lumos.standard.ast.TriboolLit -> Asm.const(mv, x.value.code)
            is lumos.standard.ast.NameExpr -> Asm.const(mv, when (x.name) {
                "true" -> 1
                "false" -> 0
                "unknown" -> 2
                else -> throw JvmUnsupported("enum 表的列值 ${x.name}")
            })
            is lumos.standard.ast.CharLit -> Asm.const(mv, x.value)
            null -> zeroOf(type)
            else -> throw JvmUnsupported("enum 表的列值 ${x::class.simpleName}")
        }
    }

    /** 数组下标检查:[arr, i] → [arr, i](越界 trap;定长数组同样检查,调用方按需跳过)。 */
    /** 这次下标访问能否免检:与原生同一条判定(已证明在界,或定长数组上的常量下标确实在界内)。 */
    private fun indexProven(proven: Boolean, arr: SemaType.Array, index: CoreExpr): Boolean =
        proven || lumos.core.lowering.constIndexProven(arr, index)

    private fun boundsCheck() {
        mv.visitInsn(DUP2)
        mv.visitInsn(SWAP)
        mv.visitInsn(ARRAYLENGTH)
        callRt("checkIndex", "(II)I")
        Asm.pop(mv, "I")
    }

    private fun indexRead(e: CoreIndexExpr) {
        val rt = e.receiver.type
        when {
            rt is SemaType.Array -> {
                val ed = types.desc(rt.elem)
                expr(e.receiver)
                expr(e.index)
                if (!indexProven(e.boundsProven, rt, e.index)) boundsCheck()
                // Unit 元素只有哑元 0:下标检查照常(越界要 trap),但不压栈位。
                if (rt.elem is SemaType.Unit) {
                    mv.visitInsn(POP2)
                } else {
                    Asm.arrayLoad(mv, ed)
                    unerase(!types.isPrimitive(ed), e.type)
                }
            }
            rt is SemaType.Str -> {
                expr(e.receiver)
                expr(e.index)
                callRt("cpAt", "(Ljava/lang/String;I)I")
            }
            rt is SemaType.Map -> {
                expr(e.receiver)
                expr(e.index)
                Asm.box(mv, types.desc(e.index.type))
                callRt("mapGet", "(Ljava/util/Map;${OBJ})${OBJ}")
                val v = (e.type as SemaType.Or).ok
                val vd = types.desc(v)
                val ok = Label()
                val end = Label()
                // [v?] → dup → ifnonnull ok → 未命中:[null] → pop → 0 → errInt → goto end;命中:[v] → 拆箱 → okInt。
                // 条件跳转会弹掉操作数,命中分支还要用它,所以先 dup。
                mv.visitInsn(DUP)
                mv.visitJumpInsn(IFNONNULL, ok)
                Asm.pop(mv, OBJ)
                Asm.const(mv, 0)
                callStaticRes("errInt", "(I)$RES")
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(ok)
                Asm.unbox(mv, vd)
                resFrom(true, v)
                mv.visitLabel(end)
            }
            rt is SemaType.Mut && rt.elem is SemaType.Array -> {
                // n[][i]:盒里是一个数组,按数组读。
                val arr = rt.elem as SemaType.Array
                val ed = types.desc(arr.elem)
                expr(e.receiver)
                mv.visitFieldInsn(GETFIELD, MUT_CLASS, "o", OBJ)
                Asm.checkcast(mv, types.desc(arr))
                expr(e.index)
                boundsCheck()
                Asm.arrayLoad(mv, ed)
                unerase(!types.isPrimitive(ed), e.type)
            }
            // box[i] 是 box[][i] 的简写:盒里是一个数组,按数组读。
            rt is SemaType.Mut && rt.elem is SemaType.Array -> {
                val arr = rt.elem as SemaType.Array
                val ed = types.desc(arr.elem)
                expr(e.receiver)
                mv.visitFieldInsn(GETFIELD, MUT_CLASS, "o", OBJ)
                Asm.checkcast(mv, types.desc(arr))
                expr(e.index)
                boundsCheck()
                Asm.arrayLoad(mv, ed)
                unerase(!types.isPrimitive(ed), e.type)
            }
            else -> throw JvmUnsupported("下标读(接收者类型 $rt)")
        }
    }

    private fun derefRead(e: CoreDerefExpr) {
        val rt = e.receiver.type as? SemaType.Mut ?: throw JvmUnsupported("解引用(类型 ${e.receiver.type})")
        expr(e.receiver)
        // 盒里只有哑元 0 的 Unit:接收者照常求值,不压栈位。
        if (rt.elem is SemaType.Unit) Asm.pop(mv, OBJ) else loadSlot(MUT_CLASS, rt.elem)
    }

    /** 从载荷联合槽读出 [type]:按类型选槽并换回原形态。 */
    private fun loadSlot(cls: String, type: SemaType) {
        when (val d = types.desc(type)) {
            "I" -> {
                mv.visitFieldInsn(GETFIELD, cls, "i", "J")
                mv.visitInsn(L2I)
                normalize(type)
            }
            "J" -> {
                mv.visitFieldInsn(GETFIELD, cls, "i", "J")
                normalize(type)
            }
            "F" -> {
                mv.visitFieldInsn(GETFIELD, cls, "d", "D")
                mv.visitInsn(D2F)
            }
            "D" -> mv.visitFieldInsn(GETFIELD, cls, "d", "D")
            else -> {
                mv.visitFieldInsn(GETFIELD, cls, "o", OBJ)
                Asm.checkcast(mv, d)
            }
        }
    }

    /** 把栈上的值(已是 [type] 的形态)存进载荷联合槽。 */
    private fun storeSlot(cls: String, type: SemaType) {
        when (types.desc(type)) {
            "I" -> {
                mv.visitInsn(I2L)
                mv.visitFieldInsn(PUTFIELD, cls, "i", "J")
            }
            "J" -> mv.visitFieldInsn(PUTFIELD, cls, "i", "J")
            "F" -> {
                mv.visitInsn(F2D)
                mv.visitFieldInsn(PUTFIELD, cls, "d", "D")
            }
            "D" -> mv.visitFieldInsn(PUTFIELD, cls, "d", "D")
            else -> mv.visitFieldInsn(PUTFIELD, cls, "o", OBJ)
        }
    }

    private fun tagRead(e: CoreTagExpr) {
        val vt = e.value.type
        expr(e.value)
        when {
            vt is SemaType.Or -> mv.visitFieldInsn(GETFIELD, RES_CLASS, "isOk", "Z")
            vt is SemaType.Variant && !types.isFlatVariant(vt.name) -> mv.visitFieldInsn(GETFIELD, types.variantInternal(vt.name), "tag", "I")
        }
    }

    private fun payloadRead(e: CorePayloadExpr) {
        val cls = if (e.ok != null) RES_CLASS else types.variantInternal((e.value.type as SemaType.Variant).name)
        expr(e.value)
        // 载荷是 Unit 时槽里只有哑元 0:不压栈位。
        if (e.type is SemaType.Unit) Asm.pop(mv, OBJ) else loadSlot(cls, e.type)
    }

    /** Result 的构造:值先转成声明的载荷类型,再按形态选工厂。 */
    private fun resultNew(isOk: Boolean, value: CoreExpr, resType: SemaType.Or) {
        val declared = if (isOk) resType.ok else resType.err
        exprSlot(value)
        convert(value.type, declared)
        resFrom(isOk, declared)
    }

    private fun resFrom(isOk: Boolean, payload: SemaType) {
        val side = if (isOk) "ok" else "err"
        when (types.desc(payload)) {
            "I" -> callStaticRes("${side}Int", "(I)$RES")
            "J" -> callStaticRes("${side}Long", "(J)$RES")
            "F" -> {
                mv.visitInsn(F2D)
                callStaticRes("${side}Double", "(D)$RES")
            }
            "D" -> callStaticRes("${side}Double", "(D)$RES")
            else -> callStaticRes("${side}Ref", "(${OBJ})$RES")
        }
    }

    private fun newVariant(typeName: String, tag: Int, payload: CoreExpr?, member: VariantSymbol?) {
        val internal = types.variantInternal(typeName)
        mv.visitTypeInsn(NEW, internal)
        mv.visitInsn(DUP)
        mv.visitMethodInsn(INVOKESPECIAL, internal, "<init>", "()V", false)
        mv.visitInsn(DUP)
        Asm.const(mv, tag)
        mv.visitFieldInsn(PUTFIELD, internal, "tag", "I")
        if (payload != null) {
            mv.visitInsn(DUP)
            val pt = be.variants[typeName]?.variants?.firstOrNull { member != null && it.name == member.name }?.semaPayload ?: payload.type
            expr(payload)
            convert(payload.type, pt)
            storeSlot(internal, pt)
        } else {
            // 无载荷:把对象补完整(构造器不设载荷槽,槽为零)。
        }
        // 三个载荷槽由对象初始化为零,这里不必显式清零。
    }

    private fun mutNew(value: CoreExpr) {
        // 构造器是 (long, double, Object):先把值存进临时,再按槽序压入。
        val unit = value.type is SemaType.Unit
        val vd = if (unit) "I" else types.desc(value.type)
        exprSlot(value)
        val v = tempStore(vd)
        mv.visitTypeInsn(NEW, MUT_CLASS)
        mv.visitInsn(DUP)
        when (vd) {
            "I" -> {
                Asm.load(mv, "I", v)
                mv.visitInsn(I2L)
                mv.visitInsn(DCONST_0)
                mv.visitInsn(ACONST_NULL)
            }
            "J" -> {
                Asm.load(mv, "J", v)
                mv.visitInsn(DCONST_0)
                mv.visitInsn(ACONST_NULL)
            }
            "F" -> {
                mv.visitInsn(LCONST_0)
                Asm.load(mv, "F", v)
                mv.visitInsn(F2D)
                mv.visitInsn(ACONST_NULL)
            }
            "D" -> {
                mv.visitInsn(LCONST_0)
                Asm.load(mv, "D", v)
                mv.visitInsn(ACONST_NULL)
            }
            else -> {
                mv.visitInsn(LCONST_0)
                mv.visitInsn(DCONST_0)
                Asm.load(mv, vd, v)
            }
        }
        mv.visitMethodInsn(INVOKESPECIAL, MUT_CLASS, "<init>", "(JDLjava/lang/Object;)V", false)
    }

    private fun mapLit(e: CoreMapLit) {
        mv.visitTypeInsn(NEW, MAP_CLASS)
        mv.visitInsn(DUP)
        mv.visitMethodInsn(INVOKESPECIAL, MAP_CLASS, "<init>", "()V", false)
        for ((k, v) in e.entries) {
            mv.visitInsn(DUP)
            expr(k)
            Asm.box(mv, types.desc(k.type))
            expr(v)
            Asm.box(mv, types.desc(v.type))
            mv.visitMethodInsn(INVOKEVIRTUAL, MAP_CLASS, "put", "(${OBJ}${OBJ})${OBJ}", false)
            Asm.pop(mv, OBJ)
        }
    }

    private fun newStruct(e: CoreNewExpr) {
        val internal = types.structInternal(e.typeName)
        mv.visitTypeInsn(NEW, internal)
        mv.visitInsn(DUP)
        mv.visitMethodInsn(INVOKESPECIAL, internal, "<init>", "()V", false)
        for ((f, v) in e.fields) {
            val ft = be.fieldType(e.typeName, f)
            mv.visitInsn(DUP)
            exprSlot(v)
            convert(v.type, ft)
            mv.visitFieldInsn(PUTFIELD, internal, be.fieldName(e.typeName, f), types.desc(ft))
        }
    }

    private fun arrayLit(e: CoreArrayLit) {
        val elem = (e.type as SemaType.Array).elem
        val ed = types.desc(elem)
        Asm.const(mv, e.elements.size)
        Asm.newArray(mv, ed)
        for ((i, x) in e.elements.withIndex()) {
            mv.visitInsn(DUP)
            Asm.const(mv, i)
            exprSlot(x)
            convert(x.type, elem)
            Asm.arrayStore(mv, ed)
        }
    }

    /** lambda 的构造:捕获按顺序拷进 env(快照),带上目标函数的帧标记与转发的循环标记。 */
    private fun closure(e: CoreLambdaExpr) {
        val internal = be.newLambda(e, unit)
        mv.visitTypeInsn(NEW, internal)
        mv.visitInsn(DUP)
        for (c in e.captures) loadVar(c.slotId, c.name, c.type)
        // 宿主函数的帧标记无条件带上(本函数没有标记时为 null):嵌套 lambda 的非局部退出经它转发。
        if (frameLocal >= 0) {
            Asm.load(mv, OBJ, frameLocal)
        } else {
            mv.visitInsn(ACONST_NULL)
        }
        for (loopId in e.forwardLoops) {
            val m = loopMarkers[loopId] ?: throw JvmUnsupported("lambda 转发的循环标记缺失")
            Asm.load(mv, OBJ, m)
        }
        for (id in be.lambdaForwardList(e.frameId)) {
            val m = lambdaRefs[id] ?: throw JvmUnsupported("lambda 转发的更外层 lambda 引用缺失")
            Asm.load(mv, OBJ, m)
        }
        mv.visitMethodInsn(INVOKESPECIAL, internal, "<init>", be.lambdaCtorDesc(e), false)
    }

    // ================================================================== 调用

    /**
     * 这个名字指的是顶层具名函数,而不是遮蔽了它的本帧绑定(参数、match 臂绑定的函数值、局部 val……)。
     * SlotResolve 之后凡属本帧绑定的使用点都带 slotId,顶层函数名没有。
     */
    private fun isNamedFunction(e: CoreNameExpr): Boolean =
        e.symbol is lumos.ast.FunSymbol || (e.slotId == null && be.functions.containsKey(e.name))

    private fun call(e: CoreCallExpr) {
        val callee = e.callee
        val sym = (callee as? CoreNameExpr)?.symbol
        when {
            callee is CoreNameExpr && sym is BuiltinSymbol -> builtin(callee.name, e.args, e.type)
            callee is CoreNameExpr && sym is VariantSymbol -> {
                if (types.isFlatVariant(sym.variantTypeName)) {
                    Asm.const(mv, sym.tag)
                } else {
                    newVariant(sym.variantTypeName, sym.tag, e.args.firstOrNull(), sym)
                }
            }
            callee is CoreNameExpr && isNamedFunction(callee) -> namedCall(callee.name, e.args, e.type)
            callee is CoreFieldExpr -> {
                val recv = callee.receiver.type
                val fieldIsFun = recv is SemaType.Struct && be.fieldTypeOpt(recv.name, callee.field) is SemaType.Fun
                when {
                    !fieldIsFun && lumos.ast.BuiltinRegistry.contains(callee.field) ->
                        builtin(callee.field, listOf(callee.receiver) + e.args, e.type)
                    fieldIsFun -> indirectCall(callee, callee.type as SemaType.Fun, e.args, e.type)
                    be.functions.containsKey(callee.field) -> namedCall(callee.field, listOf(callee.receiver) + e.args, e.type)
                    else -> throw JvmUnsupported("调用 `${callee.field}`(接收者类型 $recv)")
                }
            }
            callee.type is SemaType.Fun -> indirectCall(callee, callee.type as SemaType.Fun, e.args, e.type)
            else -> throw JvmUnsupported("调用(被调类型 ${callee.type})")
        }
    }

    /** 具名函数调用。inout 实参:求值后装进单元素数组传入;调用返回后成功才写回实参位置。 */
    private fun namedCall(fnName: String, args: List<CoreExpr>, result: SemaType? = null) {
        val callee = be.functions[fnName] ?: throw JvmUnsupported("函数 `$fnName` 没有 JVM 实现(ffi、运行时模块或未生成)")
        val params = if (callee.sourceParams.size == args.size) callee.sourceParams else callee.params
        if (params.size != args.size) throw JvmUnsupported("调用 `$fnName`:实参 ${args.size} 个,形参 ${params.size} 个")
        val cells = ArrayList<Triple<Int, String, CoreExpr>>()
        for (i in args.indices) {
            val p = params[i]
            if (p.type is SemaType.Mark) continue
            if (p.writesBack()) {
                val cd = types.paramSlot(p)
                val cell = locals.alloc(cd)
                Asm.const(mv, 1)
                Asm.newArray(mv, cd.substring(1))
                mv.visitInsn(DUP)
                Asm.const(mv, 0)
                exprSlot(args[i])
                convert(args[i].type, p.type)
                Asm.arrayStore(mv, cd.substring(1))
                Asm.store(mv, cd, cell)
                Asm.load(mv, cd, cell)
                cells += Triple(cell, cd, args[i])
            } else {
                exprSlot(args[i])
                convert(args[i].type, p.type)
            }
        }
        val rd = types.retDesc(callee.retType)
        // 目标函数在它所在文件的单元的程序类里(写了 @jvmPackage 的文件自成一类)。
        mv.visitMethodInsn(INVOKESTATIC, be.units.ofName(callee.name).programClass, be.methodName(fnName), types.methodDesc(callee.params, callee.retType), false)
        if (callee.retType != null && callee.retType !is SemaType.Unit && result != null && types.desc(callee.retType) != types.desc(result)) {
            convert(callee.retType, result)
        }
        if (cells.isNotEmpty()) {
            val skip = Label()
            val done = Label()
            val transactional = callee.retType is SemaType.Or
            if (transactional) {
                Asm.dup(mv, rd)
                mv.visitFieldInsn(GETFIELD, RES_CLASS, "isOk", "Z")
                mv.visitJumpInsn(IFEQ, skip)
            }
            for ((cell, cd, arg) in cells) {
                val wd = cd.substring(1)
                // 值先存进临时(写回位置可能是字段/下标,求值会用到栈)。
                Asm.load(mv, cd, cell)
                Asm.const(mv, 0)
                Asm.arrayLoad(mv, wd)
                val t = tempStore(wd)
                storeBack(arg, t, wd)
            }
            if (transactional) {
                mv.visitJumpInsn(GOTO, done)
                mv.visitLabel(skip)
                mv.visitLabel(done)
            }
        }
    }

    /** 把临时槽里的值写回 inout 实参的位置(名字、字段、下标、盒内容)。 */
    private fun storeBack(arg: CoreExpr, temp: Int, wd: String) {
        when (arg) {
            is CoreNameExpr -> {
                Asm.load(mv, wd, temp)
                Asm.store(mv, wd, varSlot(arg.slotId, arg.name))
            }
            is CoreFieldExpr -> {
                val st = arg.receiver.type as SemaType.Struct
                expr(arg.receiver)
                Asm.load(mv, wd, temp)
                mv.visitFieldInsn(PUTFIELD, types.structInternal(st.name), be.fieldName(st.name, arg.field), wd)
            }
            is CoreIndexExpr -> {
                val rt = arg.receiver.type as SemaType.Array
                expr(arg.receiver)
                expr(arg.index)
                boundsCheck()
                Asm.load(mv, wd, temp)
                Asm.arrayStore(mv, wd)
            }
            is CoreDerefExpr -> {
                expr(arg.receiver)
                Asm.load(mv, wd, temp)
                storeSlot(MUT_CLASS, (arg.type as? SemaType.Mut)?.elem ?: arg.type)
            }
            else -> throw JvmUnsupported("inout 实参 ${arg::class.simpleName}")
        }
    }

    /** 经函数值的调用:接口方法。mark 参数位不求值。 */
    private fun indirectCall(callee: CoreExpr, funType: SemaType.Fun, args: List<CoreExpr>, result: SemaType? = null) {
        if (funType.params.size != args.size) {
            throw JvmUnsupported("间接调用的实参数(${args.size})与函数类型(${funType.params.size})不一致")
        }
        expr(callee)
        for (i in args.indices) {
            val p = funType.params[i]
            if (p is SemaType.Mark) continue
            exprSlot(args[i])
            convert(args[i].type, p)
        }
        val sig = types.funSignature(funType)
        mv.visitMethodInsn(INVOKEINTERFACE, be.fnInterface(sig), "call", sig, true)
        if (sig.substringAfterLast(')') != "V") {
            // 接口按擦除形态返回对象域的值:先换回 Core 里这个调用点的返回类型。
            val rd = types.desc(funType.ret)
            if (types.sigSlot(funType.ret) != rd) Asm.checkcast(mv, rd)
            if (result != null && rd != types.desc(result)) convert(funType.ret, result)
        }
    }

    private fun builtin(name: String, args: List<CoreExpr>, res: SemaType) {
        when (name) {
            "print" -> genPrint(args[0])
            "len" -> when (val t = args[0].type) {
                is SemaType.Array ->
                    if (t.size != null) Asm.const(mv, t.size) else {
                        expr(args[0])
                        mv.visitInsn(ARRAYLENGTH)
                    }
                is SemaType.Str -> {
                    expr(args[0])
                    callRt("cpLen", "(Ljava/lang/String;)I")
                }
                is SemaType.Map -> {
                    expr(args[0])
                    mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "size", "()I", true)
                }
                else -> throw JvmUnsupported("len($t)")
            }
            "array" -> {
                expr(args[0])
                Asm.newArray(mv, types.desc((res as SemaType.Array).elem))
            }
            "codepoint" -> expr(args[0])
            "chr" -> {
                expr(args[0])
                callRt("chr", "(I)I")
            }
            "is_ascii" -> {
                val gt = Label()
                val end = Label()
                expr(args[0])
                Asm.const(mv, 0x7F)
                mv.visitJumpInsn(IF_ICMPGT, gt)
                Asm.const(mv, 1)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(gt)
                Asm.const(mv, 0)
                mv.visitLabel(end)
            }
            "abs" -> {
                expr(args[0])
                when (types.desc(res)) {
                    "I" -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "abs", "(I)I", false)
                    "J" -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "abs", "(J)J", false)
                    "F" -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "abs", "(F)F", false)
                    "D" -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "abs", "(D)D", false)
                    else -> {
                        bigMethod("abs")
                        bigNorm(res)
                    }
                }
                normalize(res)
            }
            "min", "max" -> minMax(args[0], args[1], res, max = name == "max")
            "substr" -> {
                for (a in args) expr(a)
                callRt("substr", "(Ljava/lang/String;II)Ljava/lang/String;")
            }
            "concat" -> concat(args[0], args[1])
            "push" -> push(args[0], args[1])
            "slice" -> slice(args[0], args[1], args[2])
            "gather" -> gather(args[0], args[1])
            "parse" -> {
                expr(args[0])
                callRt("parse", "(Ljava/lang/String;)$RES")
            }
            "bytes" -> {
                expr(args[0])
                callRt("bytesOf", "(Ljava/lang/String;)[I")
            }
            "str" -> when (val t = args[0].type) {
                is SemaType.Str -> expr(args[0])
                is SemaType.Char -> {
                    expr(args[0])
                    callRt("strFromChar", "(I)Ljava/lang/String;")
                }
                is SemaType.Array -> {
                    expr(args[0])
                    callRt("strFromBytes", "([I)Ljava/lang/String;")
                }
                else -> throw JvmUnsupported("str($t)")
            }
            "same" -> {
                val same = Label()
                val end = Label()
                expr(args[0])
                expr(args[1])
                mv.visitJumpInsn(IF_ACMPNE, same)
                Asm.const(mv, 1)
                mv.visitJumpInsn(GOTO, end)
                mv.visitLabel(same)
                Asm.const(mv, 0)
                mv.visitLabel(end)
            }
            "keys" -> {
                val kt = (args[0].type as SemaType.Map).key
                expr(args[0])
                callRt("mapKeys", "(Ljava/util/Map;)[Ljava/lang/Object;")
                when (types.desc(kt)) {
                    "I" -> callRt("toInts", "([Ljava/lang/Object;)[I")
                    "J" -> callRt("toLongs", "([Ljava/lang/Object;)[J")
                    // 其余键类型(字符串、struct……)是对象域:数组本来就是 Object[]。
                    else -> {}
                }
            }
            "has" -> {
                expr(args[0])
                expr(args[1])
                Asm.box(mv, types.desc(args[1].type))
                mv.visitMethodInsn(INVOKEINTERFACE, "java/util/Map", "containsKey", "(Ljava/lang/Object;)Z", true)
            }
            "lambda" -> expr(args[0])
            else -> throw JvmUnsupported("内建 `$name`(指针/原子/系统调用不在 JVM 表示内)")
        }
    }

    /** min = a < b ? a : b;max = a < b ? b : a(与原生的 select 同:NaN 时取 b)。 */
    private fun minMax(a: CoreExpr, b: CoreExpr, res: SemaType, max: Boolean) {
        val d = types.desc(res)
        expr(a)
        convert(a.type, res)
        val ta = tempStore(d)
        expr(b)
        convert(b.type, res)
        val tb = tempStore(d)
        val other = Label()
        val end = Label()
        Asm.load(mv, d, ta)
        Asm.load(mv, d, tb)
        cmpJump(res, IFLT, other)
        Asm.load(mv, d, if (max) ta else tb)
        mv.visitJumpInsn(GOTO, end)
        mv.visitLabel(other)
        Asm.load(mv, d, if (max) tb else ta)
        mv.visitLabel(end)
    }

    /**
     * `Arrays.copyOf`:源数组与新长度在栈上(源已是下方的签名形态)。引用数组的元素类型在签名里必须
     * 擦成 Object[](Java 泛型擦除后只有 `copyOf(Object[], int)`),结果再转回去;基本类型数组直接调。
     */
    private fun copyOf(d: String, erased: Boolean) {
        if (erased) {
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Arrays", "copyOf", "($OBJ_ARRAY" + "I)$OBJ_ARRAY", false)
            Asm.checkcast(mv, d)
        } else {
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Arrays", "copyOf", "(" + d + "I)" + d, false)
        }
    }

    /** 把栈顶的数组转成签名形态(引用数组 → Object[]);返回是否做了擦除。 */
    private fun eraseTop(d: String): Boolean {
        if (isRefArray(d)) Asm.checkcast(mv, OBJ_ARRAY)
        return isRefArray(d)
    }

    private fun isRefArray(d: String) = d.length < 2 || d[1] == 'L' || d[1] == '['

    private fun concat(a: CoreExpr, b: CoreExpr) {
        val d = types.desc(a.type)
        expr(a)
        val ta = tempStore(d)
        expr(b)
        val tb = tempStore(d)
        // copyOf(源 = a, 新长度 = a + b)
        Asm.load(mv, d, ta)
        val erased = eraseTop(d)
        Asm.load(mv, d, ta)
        mv.visitInsn(ARRAYLENGTH)
        Asm.load(mv, d, tb)
        mv.visitInsn(ARRAYLENGTH)
        mv.visitInsn(IADD)
        copyOf(d, erased)
        val tr = tempStore(d)
        Asm.load(mv, d, tb)
        Asm.const(mv, 0)
        Asm.load(mv, d, tr)
        Asm.load(mv, d, ta)
        mv.visitInsn(ARRAYLENGTH)
        Asm.load(mv, d, tb)
        mv.visitInsn(ARRAYLENGTH)
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/System", "arraycopy", "(${OBJ}I${OBJ}II)V", false)
        Asm.load(mv, d, tr)
    }

    private fun push(xs: CoreExpr, v: CoreExpr) {
        val d = types.desc(xs.type)
        val elem = (xs.type as SemaType.Array).elem
        expr(xs)
        val ta = tempStore(d)
        // copyOf(源 = xs, 新长度 = 旧长度 + 1)
        Asm.load(mv, d, ta)
        val erased = eraseTop(d)
        Asm.load(mv, d, ta)
        mv.visitInsn(ARRAYLENGTH)
        Asm.const(mv, 1)
        mv.visitInsn(IADD)
        copyOf(d, erased)
        val tr = tempStore(d)
        Asm.load(mv, d, tr)
        Asm.load(mv, d, ta)
        mv.visitInsn(ARRAYLENGTH)
        exprSlot(v)
        convert(v.type, elem)
        Asm.arrayStore(mv, d.substring(1))
        Asm.load(mv, d, tr)
    }

    /** `索引 ~> 数组`：索引先求值、数据后求值；基本数组与对象数组分派到 Rt.gather*。 */
    private fun gather(idx: CoreExpr, xs: CoreExpr) {
        val id = types.desc(idx.type)
        val d = types.desc(xs.type)
        expr(idx)
        val ti = tempStore(id)
        expr(xs)
        val tx = tempStore(d)
        Asm.load(mv, d, tx)
        Asm.load(mv, id, ti)
        when (d) {
            "[I" -> callRt("gatherInts", "([I[I)[I")
            "[J" -> callRt("gatherLongs", "([J[I)[J")
            "[F" -> callRt("gatherFloats", "([F[I)[F")
            "[D" -> callRt("gatherDoubles", "([D[I)[D")
            else -> callRt("gatherObjects", "($OBJ_ARRAY[I)$OBJ_ARRAY")
        }
    }

    private fun slice(xs: CoreExpr, start: CoreExpr, len: CoreExpr) {
        val d = types.desc(xs.type)
        expr(xs)
        val ta = tempStore(d)
        expr(start)
        val ts = tempStore("I")
        expr(len)
        val tl = tempStore("I")
        Asm.load(mv, d, ta)
        mv.visitInsn(ARRAYLENGTH)
        Asm.load(mv, "I", ts)
        Asm.load(mv, "I", tl)
        callRt("checkSlice", "(III)V")
        // copyOfRange(源, start, start + len):引用数组同样经 Object[](转换要在压下标之前做)。
        Asm.load(mv, d, ta)
        val ref = isRefArray(d)
        if (ref) Asm.checkcast(mv, OBJ_ARRAY)
        Asm.load(mv, "I", ts)
        Asm.load(mv, "I", ts)
        Asm.load(mv, "I", tl)
        mv.visitInsn(IADD)
        if (ref) {
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Arrays", "copyOfRange", "($OBJ_ARRAY" + "II)$OBJ_ARRAY", false)
            Asm.checkcast(mv, d)
        } else {
            mv.visitMethodInsn(INVOKESTATIC, "java/util/Arrays", "copyOfRange", "(" + d + "II)" + d, false)
        }
    }

    private fun genPrint(a: CoreExpr) {
        val t = a.type
        when {
            t is SemaType.Str -> {
                expr(a)
                callRt("printStr", "(Ljava/lang/String;)V")
            }
            t is SemaType.Char -> {
                expr(a)
                callRt("printChar", "(I)V")
            }
            t is SemaType.Bool -> {
                expr(a)
                callRt("printBool", "(I)V")
            }
            t is SemaType.Tribool -> {
                expr(a)
                callRt("printTribool", "(I)V")
            }
            t is SemaType.Bits && types.isFloat(t) -> {
                expr(a)
                if (types.desc(t) == "F") mv.visitInsn(F2D)
                callRt("printF64", "(D)V")
            }
            t is SemaType.Bits && t.width <= 32 -> {
                expr(a)
                if (t.isUnsignedInt && t.width == 32) callRt("printU32", "(I)V") else callRt("printI32", "(I)V")
            }
            t is SemaType.Bits && t.width <= 64 -> {
                expr(a)
                if (t.isUnsignedInt) callRt("printU64", "(J)V") else callRt("printI64", "(J)V")
            }
            t is SemaType.Bits -> {
                expr(a)
                callRt("printBig", "($BIG)V")
            }
            else -> throw JvmUnsupported("print($t)")
        }
    }

    // ================================================================== 赋值（变异点）

    /** 解引用的目标类型:只有 mut 盒能解引用(pin 得到的指针不在 JVM 表示内,明确拒绝而不是类型转换失败)。 */
    /**
     * 栈上是 mut 盒:取出盒内对象留在栈上。与原生 rt_cow_slot 同律——经盒变异值元素时复制并把副本
     * 写回盒,此前读出的快照保持旧值;身份对象与读取(非变异)直接取。
     */
    private fun unboxValueObject(et: SemaType, cow: Boolean) {
        val ed = types.desc(et)
        if (cow && isValueObject(et)) {
            // [box] → dup → [box, box] → o → [box, x] → clone → [box, c] → dup_x1 → [c, box, c]
            // → putfield(盒里换成副本) → [c]。
            mv.visitInsn(DUP)
            mv.visitFieldInsn(GETFIELD, MUT_CLASS, "o", OBJ)
            Asm.checkcast(mv, ed)
            cloneOp(et)
            mv.visitInsn(DUP_X1)
            mv.visitFieldInsn(PUTFIELD, MUT_CLASS, "o", OBJ)
        } else {
            mv.visitFieldInsn(GETFIELD, MUT_CLASS, "o", OBJ)
            Asm.checkcast(mv, ed)
        }
    }

    private fun mutElem(t: SemaType): SemaType.Mut =
        t as? SemaType.Mut ?: throw JvmUnsupported("解引用(类型 $t;pin/指针不在 JVM 表示内)")

    /**
     * 泛型擦除后的读出:槽/元素/字段的 JVM 形态是 Object(对象域共享一份 erased 代码,对象域的数组
     * 也一律是 Object[]),而这一处的 Core 类型可能更具体——换回具体类型,后续的取字段/调用才过得了
     * verifier。[erased] 为真表示读出位置在 JVM 上确实是 Object。
     */
    private fun unerase(erased: Boolean, type: SemaType) {
        if (!erased) return
        val d = types.desc(type)
        if (d != OBJ) Asm.checkcast(mv, d)
    }

    private fun isValueObject(t: SemaType): Boolean = when {
        t is SemaType.Struct -> !be.isIdentityStruct(t)
        t is SemaType.Array || t is SemaType.Map -> true
        else -> false
    }

    /** 浅拷贝栈上的值对象(struct/数组/Map),同类型的引用留在栈上。 */
    private fun cloneOp(t: SemaType) {
        val d = types.desc(t)
        when (t) {
            is SemaType.Struct -> {
                val internal = types.structInternal(t.name)
                mv.visitMethodInsn(INVOKEVIRTUAL, internal, "lm\$clone", "()$d", false)
            }
            is SemaType.Map -> callRt("cloneMap", "(Ljava/util/Map;)$MAP")
            is SemaType.Array -> {
                mv.visitMethodInsn(INVOKEVIRTUAL, d, "clone", "()${OBJ}", false)
                Asm.checkcast(mv, d)
            }
            else -> throw JvmUnsupported("复制 $t")
        }
    }

    private fun lvalueType(lv: CoreLValue): SemaType = when (lv) {
        is CoreNameLValue ->
            (if (lv.slotId != null) slotTypes[lv.slotId] else null) ?: nameTypes[lv.name]
            // lambda 里捕获的 val 绑定可以是字段/下标赋值的根(struct 的字段可写,数组元素可写)。
            ?: captureIndex(lv.slotId, lv.name).takeIf { it >= 0 }?.let { lambda!!.captures[it].type }
            ?: throw JvmUnsupported("赋值目标 `${lv.name}` 没有类型")
        is CoreFieldLValue -> be.fieldType((lvalueType(lv.receiver) as SemaType.Struct).name, lv.field)
        is CoreIndexLValue -> when (val rt = lvalueType(lv.receiver)) {
            is SemaType.Array -> rt.elem
            is SemaType.Mut -> (rt.elem as? SemaType.Array)?.elem ?: throw JvmUnsupported("下标($rt)")
            is SemaType.Map -> rt.value
            else -> throw JvmUnsupported("下标赋值($rt)")
        }
        is CoreDerefLValue -> mutElem(lv.expr.type).elem
    }

    /** 赋值 = 值语义覆盖;cow 为真时沿左值路径复制值对象。 */
    private fun store(lv: CoreLValue, value: CoreExpr, cow: Boolean) {
        when (lv) {
            is CoreNameLValue -> {
                val t = lvalueType(lv)
                val at = varSlot(lv.slotId, lv.name)
                exprSlot(value)
                convert(value.type, t)
                Asm.store(mv, types.desc(t), at)
            }
            is CoreFieldLValue -> {
                val st = lvalueType(lv.receiver) as SemaType.Struct
                val ft = be.fieldType(st.name, lv.field)
                varRoot(lv.receiver, cow)
                exprSlot(value)
                convert(value.type, ft)
                mv.visitFieldInsn(PUTFIELD, types.structInternal(st.name), be.fieldName(st.name, lv.field), types.desc(ft))
            }
            // 下标写:数组按元素写(盒内数组 `n[][i] = v` 经 varRoot 的解引用分支原位写,别名可见);
            // Map 是键值写。
            is CoreIndexLValue -> when (val rt = lvalueType(lv.receiver)) {
                is SemaType.Array -> {
                    val ed = types.desc(rt.elem)
                    varRoot(lv.receiver, cow)
                    expr(lv.index)
                    if (!indexProven(lv.boundsProven, rt, lv.index)) boundsCheck()
                    expr(value)
                    convert(value.type, rt.elem)
                    Asm.arrayStore(mv, ed)
                }
                is SemaType.Map -> {
                    varRoot(lv.receiver, cow)
                    expr(lv.index)
                    Asm.box(mv, types.desc(lv.index.type))
                    expr(value)
                    Asm.box(mv, types.desc(value.type))
                    mv.visitMethodInsn(INVOKEVIRTUAL, MAP_CLASS, "put", "(${OBJ}${OBJ})${OBJ}", false)
                    Asm.pop(mv, OBJ)
                }
                // box[i] = v:盒内数组的元素写。与原生同律——这个简写是「按别名直接写」:原位写,此前经 box[]
                // 读出的数组快照看得到(显式的 box[][i] = v 才经解引用走 COW)。
                is SemaType.Mut -> {
                    val arr = rt.elem as? SemaType.Array ?: throw JvmUnsupported("下标赋值($rt)")
                    val ed = types.desc(arr.elem)
                    varRoot(lv.receiver, false)
                    unboxValueObject(arr, false)
                    expr(lv.index)
                    boundsCheck()
                    exprSlot(value)
                    convert(value.type, arr.elem)
                    Asm.arrayStore(mv, ed)
                }
                else -> throw JvmUnsupported("下标赋值($rt)")
            }
            is CoreDerefLValue -> {
                val t = mutElem(lv.expr.type)
                expr(lv.expr)
                exprSlot(value)
                convert(value.type, t.elem)
                storeSlot(MUT_CLASS, t.elem)
            }
        }
    }

    /**
     * 左值路径上这一级所指的对象(已按需复制并写回上一级),留在栈上。
     * 与原生的 mutationBase 同律:根是 identity struct、或字段是身份类型时不复制;
     * 经 mut 盒时盒本身不换,盒内数组原位写、其余值元素经槽 COW。
     */
    private fun varRoot(lv: CoreLValue, cow: Boolean) {
        when (lv) {
            is CoreNameLValue -> {
                val t = lvalueType(lv)
                val d = types.desc(t)
                val local = localOf(lv.slotId, lv.name)
                if (local != null) {
                    Asm.load(mv, d, local)
                    if (cow && isValueObject(t)) {
                        // [x] → dup → [x, x] → clone → [x, c] → dup_x1 → [c, x, c] → store(变量换成副本)
                        // → [c, x] → pop → [c]:栈上留副本供后续写入。
                        mv.visitInsn(DUP)
                        cloneOp(t)
                        mv.visitInsn(DUP_X1)
                        Asm.store(mv, d, local)
                        Asm.pop(mv, d)
                    }
                } else {
                    // lambda 捕获的 val 绑定:值在 this 的字段里(捕获是创建 lambda 时的快照)。
                    // 变异同样按需复制,副本写回捕获字段。
                    val cap = captureIndex(lv.slotId, lv.name)
                    if (cap < 0) throw JvmUnsupported("赋值目标 `${lv.name}` 在 lambda 里不可见")
                    mv.visitVarInsn(ALOAD, 0)
                    mv.visitFieldInsn(GETFIELD, ownerName, "c$cap", d)
                    if (cow && isValueObject(t)) {
                        // [x] → dup → [x, x] → clone → [x, c] → dup_x1 → [c, x, c] → store tmp → [c, x]
                        // → pop → [c] → aload_0 → load tmp → putfield(捕获字段换成副本) → [c]。
                        mv.visitInsn(DUP)
                        cloneOp(t)
                        mv.visitInsn(DUP_X1)
                        val tmp = locals.alloc(d)
                        Asm.store(mv, d, tmp)
                        Asm.pop(mv, d)
                        mv.visitVarInsn(ALOAD, 0)
                        Asm.load(mv, d, tmp)
                        mv.visitFieldInsn(PUTFIELD, ownerName, "c$cap", d)
                    }
                }
            }
            is CoreFieldLValue -> {
                val st = lvalueType(lv.receiver) as SemaType.Struct
                val ft = be.fieldType(st.name, lv.field)
                val internal = types.structInternal(st.name)
                val fname = be.fieldName(st.name, lv.field)
                val fd = types.desc(ft)
                varRoot(lv.receiver, cow)
                if (cow && isValueObject(ft)) {
                    // rt_cow_slot:复制槽里的对象并把副本写回槽。
                    mv.visitInsn(DUP)
                    mv.visitFieldInsn(GETFIELD, internal, fname, fd)
                    cloneOp(ft)
                    mv.visitInsn(DUP_X1)
                    mv.visitFieldInsn(PUTFIELD, internal, fname, fd)
                } else {
                    mv.visitFieldInsn(GETFIELD, internal, fname, fd)
                }
            }
            is CoreIndexLValue -> {
                val recvT = lvalueType(lv.receiver)
                val rt = if (recvT is SemaType.Mut && recvT.elem is SemaType.Array) recvT.elem as SemaType.Array else recvT as SemaType.Array
                val ed = types.desc(rt.elem)
                varRoot(lv.receiver, if (recvT is SemaType.Mut) false else cow)
                if (recvT is SemaType.Mut) unboxValueObject(rt, false)
                expr(lv.index)
                if (!indexProven(lv.boundsProven, rt, lv.index)) boundsCheck()
                mv.visitInsn(DUP2)
                Asm.arrayLoad(mv, ed)
                cloneOp(rt.elem)
                mv.visitInsn(DUP_X2)
                Asm.arrayStore(mv, ed)
            }
            is CoreDerefLValue -> {
                val t = mutElem(lv.expr.type)
                expr(lv.expr)
                unboxValueObject(t.elem, cow)
            }
        }
    }

    // ================================================================== 小工具

    private fun callRt(name: String, desc: String) = mv.visitMethodInsn(INVOKESTATIC, RT, name, desc, false)

    private fun callStaticRes(name: String, desc: String) = mv.visitMethodInsn(INVOKESTATIC, RES_CLASS, name, desc, false)
}
