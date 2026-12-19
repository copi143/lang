package lumos.jvm

import lumos.ast.BindKind
import lumos.ast.EnumDecl
import lumos.ast.JvmBinding
import lumos.ast.SemaType
import lumos.ast.StructDecl
import lumos.ast.VariantTypeDecl
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFrame
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreLambdaExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.core.passes.CoreWalk
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Opcodes.*
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor

/**
 * lumos → JVM 字节码后端的编排：从完全下降的 CoreProgram（`Compiler().lowerToCore` 的返回值，
 * 即 LLVM 路径交给 CoreToLow 的那一刻）生成一组类。
 *
 * 产物的形态：
 * - `Lm/Program`：全部顶层函数都是它的静态方法（Core 名字经 [methodName] 映射）；链接期常量是
 *   静态字段；lumos 的 `main` 另有一个 JVM 入口 `main(String[])`；
 * - `Lm/S_<name>`：每个 struct（含元组、泛型实例）一个类，字段按声明序；带 `lm$clone`（浅拷贝）
 *   与 `lm$eq`（逐字段值相等）；
 * - `Lm/V_<name>`：每个非 flat 的变体类型一个类：`tag` + 载荷联合槽（`i`/`d`/`o`）；
 * - `Lm/Lambda_<n>`：每个 lambda 一个类，实现按签名生成的函数类型接口 `Fn$…`；
 * - `Lm/A_<fn>`：具名函数作值时的适配器（单例）。
 *
 * 语句与表达式的生成在 [BodyGen]。
 */
class JvmBackend(
    val program: CoreProgram,
    private val sink: ClassSink = ClassSink(),
    fileModules: Collection<lumos.standard.parse.FileModule> = emptyList(),
) {
    private val fileModules = fileModules.toList()

    /** 文件 → 生成单元(包与程序类):按各文件头的 @jvmPackage 划分,没写的留在默认单元 Lm/Program。 */
    val units = JvmUnits.of(fileModules)
    val types = JvmTypes(program, units)
    val structs: Map<String, StructDecl> =
        program.decls.filterIsInstance<StructDecl>().filter { it.genericParams.isEmpty() }.associateBy { it.name }
    val variants: Map<String, VariantTypeDecl> = program.decls.filterIsInstance<VariantTypeDecl>().associateBy { it.name }
    val enums: Map<String, EnumDecl> = program.decls.filterIsInstance<EnumDecl>().associateBy { it.name }
    val functions: Map<String, CoreFunction> = program.functions.associateBy { it.name }

    /** 需要分配「帧标记」的具名函数（体内有带非局部退出的 lambda）与循环（被跨 lambda 的 break/continue 指向）。 */
    val nlTargets = HashSet<Int>()
    val loopTargets = HashSet<Int>()

    /** 被跨 lambda 的 `leave@label` 指向的 lambda（帧 id）：lambda 对象本身充当标记，它的 call 里装处理器。 */
    val lambdaTargets = HashSet<Int>()

    /** lambda 帧 id → 它要转发的更外层 lambda 引用（体内的 lambda 从更深处 leave 到那个外层 lambda 时要用）。 */
    val lambdaForwards = HashMap<Int, LinkedHashSet<Int>>()

    /** 帧 id → lambda（取目标 lambda 的返回类型）。 */
    val lambdasByFrame = HashMap<Int, CoreLambdaExpr>()

    fun lambdaForwardList(frameId: Int): List<Int> = lambdaForwards[frameId]?.toList() ?: emptyList()

    private val usedMethods = HashSet<String>()
    private val methodNames = HashMap<String, String>()
    private val fnInterfaces = HashMap<String, String>()
    private val adapters = HashMap<String, String>()
    private val deferred = ArrayList<() -> Unit>()
    private var lambdaCounter = 0

    /** 各单元的程序类(类名 → writer):第一次往某单元放东西时才建。 */
    private val programClasses = LinkedHashMap<String, ClassWriter>()

    private fun programClassOf(unit: JvmUnit): ClassWriter =
        programClasses.getOrPut(unit.programClass) { sink.writer(ACC_PUBLIC, unit.programClass) }

    /** JVM 入口类(lumos 的 main 所在文件的单元的程序类;没有 main 时是默认单元的)。 */
    val entryClass: String get() = units.ofName("main").programClass

    /**
     * 生成全部类。ASM 在汇合点栈深不一致时只会抛数组越界/负长度,这里换成指出类、方法与指令的
     * 自检报告([StackDepthCheck])——否则这类生成 bug 无从下手。
     */
    fun generate(): Map<String, ByteArray> = generateOutput().classes

    /** 生成全部类,并给出 JVM 入口类(入口文件写了 @jvmPackage 时它不在 Lm 包)。 */
    fun generateOutput(): JvmOutput = try {
        JvmOutput(generateClasses(), entryClass)
    } catch (e: RuntimeException) {
        if (e !is IndexOutOfBoundsException && e !is NegativeArraySizeException) throw e
        if (e.stackTrace.none { it.className == "org.objectweb.asm.Frame" }) throw e
        throw IllegalStateException("JVM 后端生成了栈深不一致的字节码:${diagnoseStackDepths()}", e)
    }

    private fun diagnoseStackDepths(): String {
        val classes = try {
            JvmBackend(program, ClassSink(debugNoFrames = true), fileModules).generateClasses()
        } catch (e: Throwable) {
            return "(自检也失败:${e::class.simpleName}: ${e.message})"
        }
        return classes.entries.sortedBy { it.key }.firstNotNullOfOrNull { (name, bytes) -> StackDepthCheck.check(name, bytes) }
            ?: "(栈深检查没有发现问题:可能是局部变量槽上的类型冲突)"
    }

    private fun generateClasses(): Map<String, ByteArray> {
        // ffi val 导出常量的引用点虽然编译期内联,但它的语义是把符号实体化到产物的数据面
        // (供链接脚本、加载器消费);JVM 产物里没有数据面,不能当成「碰巧输出一致」而放行。
        program.exportedConsts.firstOrNull()?.let {
            throw JvmUnsupported("ffi val 导出常量 `${it.name}`(外部符号,JVM 产物里没有数据面)")
        }
        preScan()
        for ((name, d) in structs) genStructClass(name, d)
        for ((name, v) in variants) if (!types.isFlatVariant(name)) genVariantClass(name, v)
        for (fn in program.functions) {
            // ffi 函数在原生上是外部 C 符号;JVM 上按 @jvmStatic/@jvmMethod/@jvmNew 的绑定生成为对 Java 方法的转发。
            // 没有绑定的明确拒绝,不能静默跳过(否则调用点指向不存在的方法)。
            if (fn.isFfi) {
                val binding = fn.jvmBinding
                if (binding == null) {
                    val what = if (fn.body.stmts.isEmpty()) {
                        "外部 C 符号声明,JVM 上没有对应实现;给它写 @jvmStatic/@jvmMethod/@jvmNew 即可绑定到 Java 方法"
                    } else {
                        "带体的 ffi 函数,是导出给 C 的定义;JVM 产物没有对应的导出通道"
                    }
                    throw JvmUnsupported("ffi 函数 `${fn.name}`($what)")
                }
                genJvmBinding(fn, binding)
                continue
            }
            if (fn.genericParams.isNotEmpty()) continue
            genFunction(fn)
        }
        genLinkedConsts()
        genMain()
        var guard = 0
        while (deferred.isNotEmpty()) {
            check(guard++ < 100000) { "JvmBackend: lambda 生成不收敛" }
            deferred.removeAt(0).invoke()
        }
        for ((name, w) in programClasses) sink.put(name, w)
        return sink.toMap()
    }

    /** 收集需要帧标记的函数与循环：lambda 里的非局部 return/fail 指向所在具名函数，Exit 到循环即跨 lambda。 */
    private fun preScan() {
        val lambdaStack = ArrayList<Int>()
        val walker = object : CoreWalk() {
            override fun walkExpr(e: CoreExpr) {
                if (e is CoreLambdaExpr) {
                    lambdasByFrame[e.frameId] = e
                    if (e.hasNonLocalExit) (e.exitTarget as? CoreFrame.Function)?.let { nlTargets += it.frameId }
                    lambdaStack += e.frameId
                    try {
                        super.walkExpr(e)
                    } finally {
                        lambdaStack.removeAt(lambdaStack.size - 1)
                    }
                    return
                }
                super.walkExpr(e)
            }

            override fun walkStmt(s: CoreStmt) {
                when (val t = (s as? lumos.ast.core.CoreExitStmt)?.target) {
                    is CoreFrame.Loop -> loopTargets += t.loopId
                    is CoreFrame.Lambda -> {
                        // 跨 lambda 的 leave:目标 lambda 装处理器;从目标之上到退出点之间的每一层 lambda
                        // 都要转发目标 lambda 的引用(创建更深的 lambda 时经构造器传下去)。
                        lambdaTargets += t.frameId
                        val owner = lambdaStack.indexOf(t.frameId)
                        if (owner >= 0) {
                            for (i in owner + 1 until lambdaStack.size) lambdaForwards.getOrPut(lambdaStack[i]) { LinkedHashSet() } += t.frameId
                        }
                    }
                    else -> {}
                }
                super.walkStmt(s)
            }
        }
        for (fn in program.functions) walker.walkBlock(fn.body)
    }

    // ---------- 命名 ----------

    /** Core 函数名 → 程序类的静态方法名。 */
    fun methodName(coreName: String): String = methodNames.getOrPut(coreName) {
        var name = "lm_" + ClassNames.sanitize(coreName)
        var n = 2
        while (!usedMethods.add(name)) name = "lm_" + ClassNames.sanitize(coreName) + "_" + n++
        name
    }

    fun fieldName(struct: String, field: String): String = types.names.assign("f:$struct.$field", "f_")

    private fun structField(struct: String, field: String): String = fieldName(struct, field)

    /** 没有这个字段(或不是 struct)时为 null。 */
    fun fieldTypeOpt(struct: String, field: String): SemaType? =
        structs[struct]?.fields?.firstOrNull { it.name == field }?.sema

    /** lambda 类的构造器描述符:捕获…[, 目标函数帧][, 转发的循环标记…]。 */
    /** 构造器实参:捕获、宿主函数的帧标记、转发的循环标记。帧标记无条件携带:lambda 自身没有非局部退出、
     *  但体内更深的 lambda 有(嵌套 lambda 的 return/fail 指向更外层的函数),要经它转发。 */
    fun lambdaCtorDesc(l: CoreLambdaExpr): String =
        "(" + l.captures.joinToString("") { types.desc(it.type) } + OBJ +
            l.forwardLoops.joinToString("") { OBJ } +
            lambdaForwardList(l.frameId).joinToString("") { OBJ } + ")V"

    fun fieldDesc(struct: String, field: String): String = types.desc(fieldType(struct, field))

    fun fieldType(struct: String, field: String): SemaType {
        val f = structs[struct]?.fields?.firstOrNull { it.name == field }
            ?: throw JvmUnsupported("struct `$struct` 没有字段 `$field`")
        return f.sema ?: throw JvmUnsupported("struct `$struct` 的字段 `$field` 没有类型")
    }

    fun isIdentityStruct(t: SemaType): Boolean = t is SemaType.Struct && structs[t.name]?.identity == true

    // ---------- struct / 变体类 ----------

    private fun genStructClass(name: String, d: StructDecl) {
        val internal = types.structInternal(name)
        sink.define(internal, interfaces = arrayOf(EQ)) {
            for (f in d.fields) {
                visitField(ACC_PUBLIC, structField(name, f.name), fieldDesc(name, f.name), null, null).visitEnd()
            }
            // 无参构造器:字段由构造点的 putfield 直接写入(零值由 JVM 保证);new 出来的对象
            // 必须经过 <init> 才能被 verifier 当作已初始化。
            visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).also {
                it.visitCode()
                it.visitVarInsn(ALOAD, 0)
                it.visitMethodInsn(INVOKESPECIAL, OBJECT_CLASS, "<init>", "()V", false)
                it.visitInsn(RETURN)
                it.visitMaxs(0, 0)
                it.visitEnd()
            }
            val self = "L$internal;"
            val c = visitMethod(ACC_PUBLIC, "lm\$clone", "()$self", null, null)
            c.visitCode()
            c.visitTypeInsn(NEW, internal)
            c.visitInsn(DUP)
            c.visitMethodInsn(INVOKESPECIAL, internal, "<init>", "()V", false)
            for (f in d.fields) {
                val fd = fieldDesc(name, f.name)
                c.visitInsn(DUP)
                c.visitVarInsn(ALOAD, 0)
                c.visitFieldInsn(GETFIELD, internal, structField(name, f.name), fd)
                c.visitFieldInsn(PUTFIELD, internal, structField(name, f.name), fd)
            }
            c.visitInsn(ARETURN)
            c.visitMaxs(0, 0)
            c.visitEnd()

            val m = visitMethod(ACC_PUBLIC, "lm\$eq", "(Ljava/lang/Object;)Z", null, null)
            m.visitCode()
            m.visitVarInsn(ALOAD, 1)
            m.visitTypeInsn(INSTANCEOF, internal)
            val bad = Label()
            m.visitJumpInsn(IFEQ, bad)
            for (f in d.fields) {
                val fd = fieldDesc(name, f.name)
                m.visitVarInsn(ALOAD, 0)
                m.visitFieldInsn(GETFIELD, internal, structField(name, f.name), fd)
                m.visitVarInsn(ALOAD, 1)
                m.visitTypeInsn(CHECKCAST, internal)
                m.visitFieldInsn(GETFIELD, internal, structField(name, f.name), fd)
                eqBranch(m, fieldType(name, f.name), bad)
            }
            m.visitInsn(Opcodes.ICONST_1)
            m.visitInsn(IRETURN)
            m.visitLabel(bad)
            m.visitInsn(Opcodes.ICONST_0)
            m.visitInsn(IRETURN)
            m.visitMaxs(0, 0)
            m.visitEnd()
        }
    }

    /**
     * 栈上两个 [type] 类型的值：相等则继续，不等跳到 [bad]。整数/浮点按值；引用交给 [Rt.valueEq]
     * （同一引用直接相等——与原生 memcmp 的结果一致）。
     */
    fun eqBranch(m: MethodVisitor, type: SemaType, bad: Label) {
        when (types.desc(type)) {
            "I" -> m.visitJumpInsn(Opcodes.IF_ICMPNE, bad)
            "J" -> {
                m.visitInsn(Opcodes.LCMP)
                m.visitJumpInsn(Opcodes.IFNE, bad)
            }
            "F" -> {
                m.visitInsn(Opcodes.FCMPL)
                m.visitJumpInsn(Opcodes.IFNE, bad)
            }
            "D" -> {
                m.visitInsn(Opcodes.DCMPL)
                m.visitJumpInsn(Opcodes.IFNE, bad)
            }
            BIG -> {
                m.visitMethodInsn(Opcodes.INVOKEVIRTUAL, BIG_CLASS, "equals", "(Ljava/lang/Object;)Z", false)
                m.visitJumpInsn(IFEQ, bad)
            }
            else -> {
                m.visitMethodInsn(INVOKESTATIC, RT, "valueEq", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false)
                m.visitJumpInsn(IFEQ, bad)
            }
        }
    }

    private fun genVariantClass(name: String, v: VariantTypeDecl) {
        val internal = types.variantInternal(name)
        sink.define(internal, interfaces = arrayOf(EQ)) {
            visitField(ACC_PUBLIC, "tag", "I", null, null).visitEnd()
            visitField(ACC_PUBLIC, "i", "J", null, null).visitEnd()
            visitField(ACC_PUBLIC, "d", "D", null, null).visitEnd()
            visitField(ACC_PUBLIC, "o", OBJ, null, null).visitEnd()
            visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).also {
                it.visitCode()
                it.visitVarInsn(ALOAD, 0)
                it.visitMethodInsn(INVOKESPECIAL, OBJECT_CLASS, "<init>", "()V", false)
                it.visitInsn(RETURN)
                it.visitMaxs(0, 0)
                it.visitEnd()
            }
            val c = visitMethod(ACC_PUBLIC, "lm\$clone", "()L$internal;", null, null)
            c.visitCode()
            c.visitTypeInsn(NEW, internal)
            c.visitInsn(DUP)
            c.visitMethodInsn(INVOKESPECIAL, internal, "<init>", "()V", false)
            for ((f, fd) in listOf("tag" to "I", "i" to "J", "d" to "D", "o" to OBJ)) {
                c.visitInsn(DUP)
                c.visitVarInsn(ALOAD, 0)
                c.visitFieldInsn(GETFIELD, internal, f, fd)
                c.visitFieldInsn(PUTFIELD, internal, f, fd)
            }
            c.visitInsn(ARETURN)
            c.visitMaxs(0, 0)
            c.visitEnd()
            val m = visitMethod(ACC_PUBLIC, "lm\$eq", "(Ljava/lang/Object;)Z", null, null)
            m.visitCode()
            m.visitVarInsn(ALOAD, 1)
            m.visitTypeInsn(INSTANCEOF, internal)
            val bad = Label()
            m.visitJumpInsn(IFEQ, bad)
            // 槽总是整体清零（无载荷的成员三个槽都是零），所以不按 tag 区分也能比较。
            for ((f, fd) in listOf("tag" to "I", "i" to "J", "d" to "D")) {
                m.visitVarInsn(ALOAD, 0)
                m.visitFieldInsn(GETFIELD, internal, f, fd)
                m.visitVarInsn(ALOAD, 1)
                ccheck(m, internal)
                m.visitFieldInsn(GETFIELD, internal, f, fd)
                when (fd) {
                    "I" -> m.visitJumpInsn(Opcodes.IF_ICMPNE, bad)
                    "J" -> {
                        m.visitInsn(Opcodes.LCMP)
                        m.visitJumpInsn(Opcodes.IFNE, bad)
                    }
                    else -> {
                        m.visitInsn(Opcodes.DCMPL)
                        m.visitJumpInsn(Opcodes.IFNE, bad)
                    }
                }
            }
            m.visitVarInsn(ALOAD, 0)
            m.visitFieldInsn(GETFIELD, internal, "o", OBJ)
            m.visitVarInsn(ALOAD, 1)
            ccheck(m, internal)
            m.visitFieldInsn(GETFIELD, internal, "o", OBJ)
            m.visitMethodInsn(INVOKESTATIC, RT, "valueEq", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false)
            m.visitJumpInsn(IFEQ, bad)
            m.visitInsn(Opcodes.ICONST_1)
            m.visitInsn(IRETURN)
            m.visitLabel(bad)
            m.visitInsn(Opcodes.ICONST_0)
            m.visitInsn(IRETURN)
            m.visitMaxs(0, 0)
            m.visitEnd()
        }
    }

    private fun ccheck(m: MethodVisitor, internal: String) = m.visitTypeInsn(CHECKCAST, internal)

    // ---------- 函数 ----------

    private fun genFunction(fn: CoreFunction) {
        // env 隐式依赖在 Core 里已经是追加的 var 参数与调用点的隐式实参(与 rw 同一套写回 ABI),无需特殊处理。
        // 函数进它所在文件的单元的程序类;体内的 lambda 类也落在那个单元。
        val unit = units.ofName(fn.name)
        val mv = programClassOf(unit).visitMethod(
            // public:lambda 类与适配器类(*Lambda_*、*A_*)要跨类调用这些方法,别的文件单元也经它直呼。
            ACC_PUBLIC or ACC_STATIC, methodName(fn.name), types.methodDesc(fn.params, fn.retType), null, null,
        )
        BodyGen(this, null, mv, fn, null, unit).generateFunction()
    }

    /** ffi 声明的 JVM 绑定:函数照常是所在单元的程序类上的 public static lm_<名字>,方法体是一条转发。 */
    private fun genJvmBinding(fn: CoreFunction, binding: JvmBinding) {
        val mv = programClassOf(units.ofName(fn.name)).visitMethod(
            ACC_PUBLIC or ACC_STATIC, methodName(fn.name), types.methodDesc(fn.params, fn.retType), null, null,
        )
        JvmBindingGen(types, mv, fn, binding).generate()
    }

    private fun genLinkedConsts() {
        val consts = program.linkedConsts
        if (consts.isEmpty()) return
        val programClass = programClassOf(units.default)
        for (c in consts) {
            programClass.visitField(ACC_STATIC, "C_" + ClassNames.sanitize(c.name), types.desc(c.type), null, null).visitEnd()
        }
        val mv = programClass.visitMethod(ACC_STATIC, "<clinit>", "()V", null, null)
        BodyGen(this, null, mv, null, null).generateClinit(consts)
    }

    /** JVM 入口：调用 lumos 的 `main`，返回值作退出码；trap 按 rt 的方式报告（退出码 134）。 */
    private fun genMain() {
        val main = functions["main"] ?: return
        // 入口跟着 main 所在的文件单元(入口文件写了 @jvmPackage 时,main(String[]) 在它的包里)。
        val unit = units.ofName(main.name)
        val mv = programClassOf(unit).visitMethod(ACC_PUBLIC or ACC_STATIC, "main", "([Ljava/lang/String;)V", null, null)
        mv.visitCode()
        val start = Label()
        val handler = Label()
        val nullHandler = Label()
        val boundsHandler = Label()
        mv.visitTryCatchBlock(start, handler, handler, "lumos/jvm/rt/Trap")
        // 兜底:生成的代码对空对象取字段/长度/调方法时 JVM 抛 NullPointerException,越过已省略的边界
        // 检查时抛数组越界——按 rt 的口径报告成同样的 trap(原生 rt 在这些位置 die("null obj") /
        // die("index out of bounds"))。受保护区间止于 handler 标签,不含各处理器自身。
        mv.visitTryCatchBlock(start, handler, nullHandler, "java/lang/NullPointerException")
        mv.visitTryCatchBlock(start, handler, boundsHandler, "java/lang/ArrayIndexOutOfBoundsException")
        mv.visitLabel(start)
        val ret = main.retType
        mv.visitMethodInsn(INVOKESTATIC, unit.programClass, methodName(main.name), types.methodDesc(main.params, ret), false)
        when (types.retDesc(ret)) {
            "V" -> mv.visitInsn(Opcodes.ICONST_0)
            "I" -> Unit
            "J" -> mv.visitInsn(Opcodes.L2I)
            else -> {
                Asm.pop(mv, types.retDesc(ret))
                mv.visitInsn(Opcodes.ICONST_0)
            }
        }
        mv.visitMethodInsn(INVOKESTATIC, RT, "finish", "(I)V", false)
        mv.visitInsn(RETURN)
        mv.visitLabel(handler)
        mv.visitVarInsn(ASTORE, 1)
        mv.visitVarInsn(ALOAD, 1)
        mv.visitMethodInsn(INVOKESTATIC, RT, "reportTrap", "(Llumos/jvm/rt/Trap;)V", false)
        mv.visitInsn(RETURN)
        for ((label, message) in listOf(nullHandler to "null obj", boundsHandler to "index out of bounds")) {
            mv.visitLabel(label)
            mv.visitInsn(Opcodes.POP)
            mv.visitTypeInsn(Opcodes.NEW, "lumos/jvm/rt/Trap")
            mv.visitInsn(Opcodes.DUP)
            mv.visitLdcInsn(message)
            mv.visitMethodInsn(Opcodes.INVOKESPECIAL, "lumos/jvm/rt/Trap", "<init>", "(Ljava/lang/String;)V", false)
            mv.visitMethodInsn(INVOKESTATIC, RT, "reportTrap", "(Llumos/jvm/rt/Trap;)V", false)
            mv.visitInsn(Opcodes.RETURN)
        }
        mv.visitMaxs(0, 0)
        mv.visitEnd()
    }

    // ---------- 函数值 ----------

    /** 函数类型 → 接口内名（按签名描述符去重），首次用到时生成接口类。 */
    fun fnInterface(signature: String): String = fnInterfaces.getOrPut(signature) {
        // 键与 JvmTypes.desc(函数类型) 用的是同一个签名:两边必须解析到同一个接口。
        val internal = types.names.assign(signature, "lumos/jvm/rt/Fn\$")
        sink.define(internal, access = ACC_ABSTRACT or ACC_INTERFACE) {
            visitMethod(ACC_PUBLIC or ACC_ABSTRACT, "call", signature, null, null).visitEnd()
        }
        internal
    }

    /** 压入具名函数的函数值：适配器单例（接口类型引用）。 */
    fun adapterRef(mv: MethodVisitor, fnName: String, funType: SemaType.Fun) {
        val callee = functions[fnName] ?: throw JvmUnsupported("函数 `$fnName` 没有 JVM 实现（ffi 或运行时模块）")
        if (callee.params.any { it.writesBack() }) throw JvmUnsupported("带 rw/var 参数的函数 `$fnName` 不能作为值")
        // 带 env 依赖的函数作值同样不可(它有隐式的 var 参数,见上)。
        val signature = types.funSignature(funType)
        val iface = fnInterface(signature)
        val internal = adapters.getOrPut(fnName) {
            // 适配器进被包装函数所在文件的单元。
            val name = types.names.assign("a:$fnName", units.ofName(callee.name).prefix + "A_")
            deferred += { genAdapter(name, iface, signature, callee) }
            name
        }
        mv.visitFieldInsn(GETSTATIC, internal, "INSTANCE", "L$internal;")
    }

    private fun genAdapter(internal: String, iface: String, signature: String, callee: CoreFunction) {
        sink.define(internal, interfaces = arrayOf(iface)) {
            visitField(ACC_PUBLIC or ACC_STATIC or ACC_FINAL, "INSTANCE", "L$internal;", null, null).visitEnd()
            visitMethod(ACC_PUBLIC, "<init>", "()V", null, null).also {
                it.visitCode()
                it.visitVarInsn(ALOAD, 0)
                it.visitMethodInsn(INVOKESPECIAL, OBJECT_CLASS, "<init>", "()V", false)
                it.visitInsn(RETURN)
                it.visitMaxs(0, 0)
                it.visitEnd()
            }
            val m = visitMethod(ACC_PUBLIC, "call", signature, null, null)
            m.visitCode()
            var idx = 1
            for (p in callee.params) {
                val d = types.paramSlot(p)
                if (d.isEmpty()) continue
                // 接口签名里对象域参数是擦除后的 Object:这里换回形参的具体类型。
                val slot = types.sigSlot(p.type)
                Asm.load(m, slot, idx)
                if (slot != d) Asm.checkcast(m, d)
                idx += if (isCat2(slot)) 2 else 1
            }
            m.visitMethodInsn(
                INVOKESTATIC, units.ofName(callee.name).programClass, methodName(callee.name),
                types.methodDesc(callee.params, callee.retType), false,
            )
            Asm.ret(m, signature.substringAfterLast(')'))
            m.visitMaxs(0, 0)
            m.visitEnd()
            visitMethod(ACC_STATIC, "<clinit>", "()V", null, null).also {
                it.visitCode()
                it.visitTypeInsn(NEW, internal)
                it.visitInsn(DUP)
                it.visitMethodInsn(INVOKESPECIAL, internal, "<init>", "()V", false)
                it.visitFieldInsn(PUTSTATIC, internal, "INSTANCE", "L$internal;")
                it.visitInsn(RETURN)
                it.visitMaxs(0, 0)
                it.visitEnd()
            }
        }
    }

    /** 为 lambda 分配类名并登记延后生成；返回内名。lambda 类落在创建它的函数所在文件的单元。 */
    fun newLambda(l: CoreLambdaExpr, unit: JvmUnit): String {
        val internal = types.names.assign("lambda:${lambdaCounter++}", unit.prefix + "Lambda_")
        deferred += { genLambda(internal, l, unit) }
        return internal
    }

    private fun genLambda(internal: String, l: CoreLambdaExpr, unit: JvmUnit) {
        val funType = l.inferredFunType ?: throw JvmUnsupported("lambda 没有函数类型")
        val signature = types.funSignature(funType)
        val iface = fnInterface(signature)
        val captureFields = l.captures.mapIndexed { i, _ -> "c$i" }
        val ctorDesc = lambdaCtorDesc(l)
        sink.define(internal, interfaces = arrayOf(iface)) {
            l.captures.forEachIndexed { i, c -> visitField(ACC_PUBLIC, "c$i", types.desc(c.type), null, null).visitEnd() }
            visitField(ACC_PUBLIC, "frame", OBJ, null, null).visitEnd()
            l.forwardLoops.indices.forEach { visitField(ACC_PUBLIC, "loop$it", OBJ, null, null).visitEnd() }
            lambdaForwardList(l.frameId).indices.forEach { visitField(ACC_PUBLIC, "l$it", OBJ, null, null).visitEnd() }
            visitMethod(ACC_PUBLIC, "<init>", ctorDesc, null, null).also {
                it.visitCode()
                it.visitVarInsn(ALOAD, 0)
                it.visitMethodInsn(INVOKESPECIAL, OBJECT_CLASS, "<init>", "()V", false)
                var idx = 1
                // 开头的 aload_0 已被 Object.<init> 消费:每次 putfield 前都要重新压 this。
                for ((i, c) in l.captures.withIndex()) {
                    val d = types.desc(c.type)
                    it.visitVarInsn(ALOAD, 0)
                    Asm.load(it, d, idx)
                    idx += if (isCat2(d)) 2 else 1
                    it.visitFieldInsn(PUTFIELD, internal, captureFields[i], d)
                }
                run {
                    it.visitVarInsn(ALOAD, 0)
                    Asm.load(it, OBJ, idx++)
                    it.visitFieldInsn(PUTFIELD, internal, "frame", OBJ)
                }
                l.forwardLoops.indices.forEach { k ->
                    it.visitVarInsn(ALOAD, 0)
                    Asm.load(it, OBJ, idx++)
                    it.visitFieldInsn(PUTFIELD, internal, "loop$k", OBJ)
                }
                lambdaForwardList(l.frameId).indices.forEach { k ->
                    it.visitVarInsn(ALOAD, 0)
                    Asm.load(it, OBJ, idx++)
                    it.visitFieldInsn(PUTFIELD, internal, "l$k", OBJ)
                }
                it.visitInsn(RETURN)
                it.visitMaxs(0, 0)
                it.visitEnd()
            }
            val m = visitMethod(ACC_PUBLIC, "call", signature, null, null)
            BodyGen(this@JvmBackend, internal, m, null, l, unit).generateLambda()
        }
    }

    /** 非局部退出目标的函数（按帧 id）。 */
    fun functionByFrame(frameId: Int): CoreFunction? = program.functions.firstOrNull { it.frameId == frameId }
}
