package lumos.shared.emit

import lumos.shared.num.IeeeValue
import org.lwjgl.PointerBuffer
import org.lwjgl.llvm.*
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path

/**
 * LWJGL 的 LLVM 绑定在静态初始化时会一次性解析全部 C API 符号。
 * 3.3.6 的绑定仍引用 LLVM 19 的 X86 MMX 入口，LLVM 20+ 已移除该符号，
 * 因此这里固定查找系统 LLVM 19；可用 -Dlang.llvm.lib=... 覆盖。
 */
object LlvmSupport {
    private var loaded = false

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        if (System.getProperty("org.lwjgl.llvm.libname") == null) {
            val configured = System.getProperty("lumos.llvm.lib") ?: System.getenv("LANG_LLVM_LIB")
            val candidates = listOfNotNull(
                configured,
                "/usr/lib/x86_64-linux-gnu/libLLVM-19.so",
                "/usr/lib/llvm-19/lib/libLLVM-19.so",
                "/usr/lib/x86_64-linux-gnu/libLLVM.so.19.1",
                "/usr/local/lib/libLLVM-19.so",
            )
            val found = candidates.firstOrNull { Files.isRegularFile(Path.of(it)) }
            if (found != null) {
                System.setProperty("org.lwjgl.llvm.libname", found)
            } else {
                System.setProperty("org.lwjgl.llvm.libname", "LLVM-19")
            }
        }
        try {
            LLVMTargetX86.LLVMInitializeX86TargetInfo()
            LLVMTargetX86.LLVMInitializeX86Target()
            LLVMTargetX86.LLVMInitializeX86TargetMC()
            LLVMTargetX86.LLVMInitializeX86AsmPrinter()
            // inline asm(裸 syscall)需要 asm parser;缺它 MC 层直接 LLVM ERROR 中止。
            LLVMTargetX86.LLVMInitializeX86AsmParser()
            // 跨架构(已登记的非宿主目标):AArch64 的 IR/对象发射;
            // asm parser 留到 syscall 的 aarch64 变体落地时开。
            LLVMTargetAArch64.LLVMInitializeAArch64TargetInfo()
            LLVMTargetAArch64.LLVMInitializeAArch64Target()
            LLVMTargetAArch64.LLVMInitializeAArch64TargetMC()
            LLVMTargetAArch64.LLVMInitializeAArch64AsmPrinter()
            // 32 位目标:ARM(thumbv7m,裸机 cortex-m3);asm parser 供内联 asm 用。
            LLVMTargetARM.LLVMInitializeARMTargetInfo()
            LLVMTargetARM.LLVMInitializeARMTarget()
            LLVMTargetARM.LLVMInitializeARMTargetMC()
            LLVMTargetARM.LLVMInitializeARMAsmPrinter()
            LLVMTargetARM.LLVMInitializeARMAsmParser()
            // 触发一次绑定类初始化，尽早给出可读错误。
            LLVMCore.LLVMGetGlobalContext()
        } catch (e: Throwable) {
            throw IllegalStateException(
                "无法加载 LLVM 19 运行库；请安装 libLLVM-19，或用 -Dlang.llvm.lib=/path/to/libLLVM-19.so 指定",
                e,
            )
        }
        loaded = true
    }
}

class LlvmModule(
    moduleName: String,
    externalContext: Long = 0L,
    targetTriple: String? = null,
    cpu: String = "",
    /** 逐函数分段发射(--gc-sections 逐函数裁剪的前提,见 [addFunction])。 */
    val sectioned: Boolean = false,
    /** 静态重定位(裸机:无动态链接器填 GOT,PIC 通道没有着落)。 */
    val staticReloc: Boolean = false,
) : AutoCloseable {
    init {
        LlvmSupport.ensureLoaded()
    }

    private var closed = false
    /** JIT 共享 context(externalContext != 0)时不归本实例销毁;共享 context 由 LlvmJit 持有,
     *  使克隆的内置运行时模块与用户模块同 context(LLVMLinkModules2 的前提)。 */
    private val ownsContext = externalContext == 0L
    val context: Long = if (externalContext != 0L) externalContext else LLVMCore.LLVMContextCreate()
    private var module: Long = LLVMCore.LLVMModuleCreateWithNameInContext(moduleName, context)
    private val builder: Long = LLVMCore.LLVMCreateBuilderInContext(context)
    private val allocaBuilder: Long = LLVMCore.LLVMCreateBuilderInContext(context)
    private val targetData: Long = run {
        // 空 = 宿主默认三元组(历史行为);显式目标用登记表的规范三元组。
        val targetTriple = targetTriple ?: LLVMTargetMachine.LLVMGetDefaultTargetTriple()
        ?: throw IllegalStateException("LLVM 无法获取默认目标三元组")
        LLVMCore.LLVMSetTarget(module, targetTriple)
        val targetOut = PointerBuffer.allocateDirect(1)
        val errorOut = PointerBuffer.allocateDirect(1)
        if (LLVMTargetMachine.LLVMGetTargetFromTriple(targetTriple, targetOut, errorOut)) {
            val msg = errorOut.get(0).let { p ->
                if (p == 0L) "unknown target" else MemoryUtil.memUTF8(p)
            }
            throw IllegalStateException("LLVM 目标不可用: $msg")
        }
        val target = targetOut.get(0)
        val machine = LLVMTargetMachine.LLVMCreateTargetMachine(
            target,
            targetTriple,
            cpu,
            "",
            LLVMTargetMachine.LLVMCodeGenLevelNone,
            LLVMTargetMachine.LLVMRelocDefault,
            LLVMTargetMachine.LLVMCodeModelDefault,
        )
        val targetData = LLVMTargetMachine.LLVMCreateTargetDataLayout(machine)
        LLVMCore.LLVMSetDataLayout(module, LLVMTarget.LLVMCopyStringRepOfTargetData(targetData) ?: "")
        LLVMTargetMachine.LLVMDisposeTargetMachine(machine)
        targetData
    }

    val i1: Long = LLVMCore.LLVMInt1TypeInContext(context)
    val i8: Long = LLVMCore.LLVMInt8TypeInContext(context)
    val i16: Long = LLVMCore.LLVMInt16TypeInContext(context)
    val i32: Long = LLVMCore.LLVMInt32TypeInContext(context)
    val i64: Long = LLVMCore.LLVMInt64TypeInContext(context)
    val f16: Long = LLVMCore.LLVMHalfTypeInContext(context)
    val f32: Long = LLVMCore.LLVMFloatTypeInContext(context)
    val f64: Long = LLVMCore.LLVMDoubleTypeInContext(context)
    val f128: Long = LLVMCore.LLVMFP128TypeInContext(context)
    val ptr: Long = LLVMCore.LLVMPointerTypeInContext(context, 0)
    val void: Long = LLVMCore.LLVMVoidTypeInContext(context)

    fun typeArray(element: Long, count: Int): Long = LLVMCore.LLVMArrayType2(element, count.toLong())

    fun typeStruct(name: String, fields: List<Long>): Long {
        val st = LLVMCore.LLVMStructCreateNamed(context, name)
        setStructBody(st, fields)
        return st
    }

    fun setStructBody(st: Long, fields: List<Long>) {
        LLVMCore.LLVMStructSetBody(st, buffer(fields), false)
    }

    fun typeFunction(ret: Long, params: List<Long>, vararg: Boolean = false): Long =
        LLVMCore.LLVMFunctionType(ret, buffer(params), vararg)

    /** 新建 LLVM 函数(声明或待填体的定义)。分段不在此处设置:
     *  只有带体的定义才应进独立 .text 段(见 [markFunctionSectioned]),声明不得带段。 */
    fun addFunction(name: String, type: Long): Long = LLVMCore.LLVMAddFunction(module, name, type)

    /** 逐函数分段:让链接器 --gc-sections 能按函数裁剪带体定义。
     *  否则单文件模式下 prelude 与运行时包装整体落在一个 .text,
     *  任何一处被引用即全量进镜像(裸机 64K FLASH 装不下)。
     *  通道用显式段名(LLVMSetSection),不用 function-sections 函数属性——
     *  进程内 TargetMachine 与 llc 实测均忽略该属性,只有 clang 命令行旗标生效。 */
    fun markFunctionSectioned(fn: Long, name: String) {
        if (sectioned) LLVMCore.LLVMSetSection(fn, ".text.$name")
    }

    /** inline asm 值(ATT 方言、有副作用、不可 unwind);裸 syscall 等特权指令的通道。 */
    fun inlineAsm(fnType: Long, asm: String, constraints: String): Long = LLVMCore.LLVMGetInlineAsm(
        fnType, asm, constraints,
        /* hasSideEffects = */ true, /* isAlignStack = */ false,
        LLVMCore.LLVMInlineAsmDialectATT, /* canThrow = */ false,
    )

    fun namedFunction(name: String): Long = LLVMCore.LLVMGetNamedFunction(module, name)

    fun addGlobal(name: String, type: Long, initializer: Long?, internal: Boolean = true): Long {
        val g = LLVMCore.LLVMAddGlobal(module, type, name)
        if (internal) LLVMCore.LLVMSetLinkage(g, LLVMCore.LLVMInternalLinkage)
        if (initializer != null) LLVMCore.LLVMSetInitializer(g, initializer)
        return g
    }

    /** 全局/函数的输出段放置(`@section`)。 */
    fun setSection(global: Long, section: String) {
        LLVMCore.LLVMSetSection(global, section)
    }

    /**
     * 登记 llvm.compiler.used:appending 数组引用给定全局,阻止编译器
     * (GlobalDCE/LTO)删除它们——`@section` 的放置语义蕴含保留。
     * 链接器 --gc-sections 不在此列,由用户的链接脚本 KEEP() 承担。
     */
    fun addCompilerUsed(globals: List<Long>) = addUsedLike("llvm.compiler.used", globals)

    /**
     * 登记 llvm.used:带体 ffi 函数(导出定义)的保留——编译器与支持
     * no_dead_strip 的链接器都不得删除。
     */
    fun addUsed(globals: List<Long>) = addUsedLike("llvm.used", globals)

    /** llvm.used / llvm.compiler.used 已登记的条目:同名全局在模块里只能有一个。 */
    private val usedEntries = HashMap<String, MutableList<Long>>()

    private fun addUsedLike(name: String, globals: List<Long>) {
        if (globals.isEmpty()) return
        // LLVMAddGlobal 对重名会自动改名(`llvm.used` → `llvm.used.1`),改名后的数组不再是
        // 特殊全局,其中的条目随之失去保留作用:模块同时含带体 ffi 函数与 ffi val 导出时,
        // 两处各登记一次,导出常量被 --gc-sections 整段裁掉。这里把同名登记并成一个数组:
        // 先删旧的全局,再按全部条目重建(appending 数组的长度属于类型,改不了初始化器)。
        val entries = usedEntries.getOrPut(name) { mutableListOf() }
        if (entries.isNotEmpty()) LLVMCore.LLVMDeleteGlobal(LLVMCore.LLVMGetNamedGlobal(module, name))
        for (g in globals) if (g !in entries) entries += g
        val arrTy = LLVMCore.LLVMArrayType2(ptr, entries.size.toLong())
        val init = LLVMCore.LLVMConstArray2(ptr, buffer(entries))
        val g = LLVMCore.LLVMAddGlobal(module, arrTy, name)
        LLVMCore.LLVMSetLinkage(g, LLVMCore.LLVMAppendingLinkage)
        LLVMCore.LLVMSetSection(g, "llvm.metadata")
        LLVMCore.LLVMSetInitializer(g, init)
    }

    fun appendBlock(fn: Long, name: String): Long =
        LLVMCore.LLVMAppendBasicBlockInContext(context, fn, name)

    fun positionAtEnd(block: Long) {
        LLVMCore.LLVMPositionBuilderAtEnd(builder, block)
    }

    fun positionAllocaAtEnd(block: Long) {
        LLVMCore.LLVMPositionBuilderAtEnd(allocaBuilder, block)
    }

    fun positionBefore(block: Long, instruction: Long) {
        LLVMCore.LLVMPositionBuilderBefore(allocaBuilder, instruction)
    }

    fun currentBlock(): Long = LLVMCore.LLVMGetInsertBlock(builder)

    fun isTerminated(): Boolean {
        val b = currentBlock()
        return b != 0L && LLVMCore.LLVMGetBasicBlockTerminator(b) != 0L
    }

    fun alloca(type: Long, name: String = ""): Long =
        LLVMCore.LLVMBuildAlloca(allocaBuilder, type, name)

    fun allocaHere(type: Long, name: String = ""): Long =
        LLVMCore.LLVMBuildAlloca(builder, type, name)

    fun param(fn: Long, index: Int): Long = LLVMCore.LLVMGetParam(fn, index)

    /** align 非空时显式设置访问对齐（覆盖类型 ABI 对齐）——用于布局引擎给出的
     *  非 2 的幂宽度（i24/i72…）与超大宽度（>128 位）字段/元素访问。 */
    fun load(
        type: Long,
        pointer: Long,
        name: String = "",
        align: Int? = null,
        volatile: Boolean = false,
        atomicOrdering: Int? = null,
    ): Long {
        val l = LLVMCore.LLVMBuildLoad2(builder, type, pointer, name)
        if (align != null) LLVMCore.LLVMSetAlignment(l, align)
        if (volatile) LLVMCore.LLVMSetVolatile(l, true)
        if (atomicOrdering != null) LLVMCore.LLVMSetOrdering(l, atomicOrdering)
        return l
    }

    fun store(
        value: Long,
        pointer: Long,
        align: Int? = null,
        volatile: Boolean = false,
        atomicOrdering: Int? = null,
    ): Long {
        val s = LLVMCore.LLVMBuildStore(builder, value, pointer)
        if (align != null) LLVMCore.LLVMSetAlignment(s, align)
        if (volatile) LLVMCore.LLVMSetVolatile(s, true)
        if (atomicOrdering != null) LLVMCore.LLVMSetOrdering(s, atomicOrdering)
        return s
    }

    fun atomicRmw(op: Int, pointer: Long, value: Long, ordering: Int, volatile: Boolean = true): Long {
        val r = LLVMCore.LLVMBuildAtomicRMW(builder, op, pointer, value, ordering, false)
        if (volatile) LLVMCore.LLVMSetVolatile(r, true)
        return r
    }

    fun gep(type: Long, pointer: Long, indices: List<Long>, name: String = ""): Long =
        LLVMCore.LLVMBuildGEP2(builder, type, pointer, buffer(indices), name)

    fun structGep(type: Long, pointer: Long, index: Int, name: String = ""): Long =
        LLVMCore.LLVMBuildStructGEP2(builder, type, pointer, index, name)

    /** 字面结构体类型（匿名）；必须用模块 context（LWJGL 的无 context 版走全局 context）。 */
    fun structType(fields: List<Long>): Long =
        LLVMCore.LLVMStructTypeInContext(context, buffer(fields), false)

    /** 常量字面结构体。 */
    fun constStruct(values: List<Long>): Long =
        LLVMCore.LLVMConstStructInContext(context, buffer(values), false)

    /** 常量数组。 */
    fun constArray(elemType: Long, values: List<Long>): Long =
        LLVMCore.LLVMConstArray(elemType, buffer(values))

    fun arrayType(elem: Long, count: Int): Long = LLVMCore.LLVMArrayType(elem, count)

    fun setInitializer(g: Long, init: Long) {
        LLVMCore.LLVMSetInitializer(g, init)
    }

    fun setGlobalConstant(g: Long) {
        LLVMCore.LLVMSetGlobalConstant(g, true)
    }

    /** 不依赖 builder 位置的 C 字符串常量全局；返回句柄即 opaque ptr。 */
    fun addCstringGlobal(value: String, name: String): Long {
        val bytes = value.encodeToByteArray()
        val buf = MemoryUtil.memAlloc(bytes.size)
        try {
            buf.put(bytes).flip()
            val init = LLVMCore.LLVMConstStringInContext(context, buf, false)
            val g = LLVMCore.LLVMAddGlobal(module, LLVMCore.LLVMArrayType(i8, bytes.size + 1), name)
            LLVMCore.LLVMSetLinkage(g, LLVMCore.LLVMInternalLinkage)
            LLVMCore.LLVMSetInitializer(g, init)
            LLVMCore.LLVMSetGlobalConstant(g, true)
            return g
        } finally {
            MemoryUtil.memFree(buf)
        }
    }

    /** 静态字符串 Obj 全局：{ rc=INT32_MAX(静态哨兵), type_id=3(string),
     *  payload_size=字节数, flags=RT_BLOB } + 字节区，布局与 rt.c 的 Obj
     *  头部四 int32 一致；retain/release 经哨兵 no-op，零分配共享。 */
    fun addStaticStrObjGlobal(value: String, name: String, internal: Boolean = true): Long {
        val bytes = value.encodeToByteArray()
        val ty = structType(listOf(i32, i32, i32, i32, typeArray(i8, bytes.size)))
        val init = constStruct(
            listOf(
                constInt(i32, Int.MAX_VALUE.toLong()),
                constInt(i32, 3),
                constInt(i32, bytes.size.toLong()),
                constInt(i32, 0),
                constArray(i8, bytes.map { constInt(i8, it.toLong()) }),
            ),
        )
        val g = LLVMCore.LLVMAddGlobal(module, ty, name)
        if (internal) LLVMCore.LLVMSetLinkage(g, LLVMCore.LLVMInternalLinkage)
        LLVMCore.LLVMSetInitializer(g, init)
        LLVMCore.LLVMSetGlobalConstant(g, true)
        return g
    }

    fun call(fnType: Long, callee: Long, args: List<Long>, name: String = ""): Long {
        // void 返回值不能命名，否则 LLVM 校验会拒绝。
        val ret = LLVMCore.LLVMGetReturnType(fnType)
        val valueName = if (LLVMCore.LLVMGetTypeKind(ret) == LLVMCore.LLVMVoidTypeKind) "" else name
        return LLVMCore.LLVMBuildCall2(builder, fnType, callee, buffer(args), valueName)
    }

    fun br(target: Long): Long = LLVMCore.LLVMBuildBr(builder, target)

    fun switch(value: Long, defaultBlock: Long, caseCount: Int): Long =
        LLVMCore.LLVMBuildSwitch(builder, value, defaultBlock, caseCount)

    fun addCase(switch: Long, on: Long, dest: Long) {
        LLVMCore.LLVMAddCase(switch, on, dest)
    }

    fun condBr(cond: Long, thenBlock: Long, elseBlock: Long): Long =
        LLVMCore.LLVMBuildCondBr(builder, cond, thenBlock, elseBlock)

    fun ret(value: Long): Long = LLVMCore.LLVMBuildRet(builder, value)

    fun retVoid(): Long = LLVMCore.LLVMBuildRetVoid(builder)

    fun unreachable(): Long = LLVMCore.LLVMBuildUnreachable(builder)

    fun icmp(predicate: Int, left: Long, right: Long, name: String = ""): Long =
        LLVMCore.LLVMBuildICmp(builder, predicate, left, right, name)

    fun fcmp(predicate: Int, left: Long, right: Long, name: String = ""): Long =
        LLVMCore.LLVMBuildFCmp(builder, predicate, left, right, name)

    fun intAdd(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildAdd(builder, left, right, name)
    fun intSub(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildSub(builder, left, right, name)
    fun intMul(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildMul(builder, left, right, name)
    fun intDiv(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildSDiv(builder, left, right, name)
    fun intUDiv(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildUDiv(builder, left, right, name)
    fun intRem(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildSRem(builder, left, right, name)
    fun intURem(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildURem(builder, left, right, name)
    fun intAnd(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildAnd(builder, left, right, name)
    fun intOr(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildOr(builder, left, right, name)
    fun intXor(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildXor(builder, left, right, name)
    fun intShl(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildShl(builder, left, right, name)
    fun intLShr(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildLShr(builder, left, right, name)
    fun intAShr(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildAShr(builder, left, right, name)
    fun intNot(value: Long, name: String = "") = LLVMCore.LLVMBuildNot(builder, value, name)
    fun fAdd(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildFAdd(builder, left, right, name)
    fun fSub(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildFSub(builder, left, right, name)
    fun fMul(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildFMul(builder, left, right, name)
    fun fDiv(left: Long, right: Long, name: String = "") = LLVMCore.LLVMBuildFDiv(builder, left, right, name)
    fun fNeg(value: Long, name: String = "") = LLVMCore.LLVMBuildFNeg(builder, value, name)
    fun neg(value: Long, name: String = "") = LLVMCore.LLVMBuildNeg(builder, value, name)

    fun select(cond: Long, ifTrue: Long, ifFalse: Long, name: String = "") =
        LLVMCore.LLVMBuildSelect(builder, cond, ifTrue, ifFalse, name)

    fun phi(type: Long, name: String = ""): Long = LLVMCore.LLVMBuildPhi(builder, type, name)

    fun addIncoming(phi: Long, values: List<Long>, blocks: List<Long>) {
        require(values.size == blocks.size) { "phi incoming 值/块数量不一致" }
        val v = PointerBuffer.allocateDirect(values.size)
        for (x in values) v.put(x)
        v.flip()
        val b = PointerBuffer.allocateDirect(blocks.size)
        for (x in blocks) b.put(x)
        b.flip()
        LLVMCore.LLVMAddIncoming(phi, v, b)
    }

    fun zext(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildZExt(builder, value, to, name)
    fun sext(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildSExt(builder, value, to, name)
    fun trunc(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildTrunc(builder, value, to, name)
    fun bitcast(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildBitCast(builder, value, to, name)
    fun intToPtr(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildIntToPtr(builder, value, to, name)
    fun ptrToInt(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildPtrToInt(builder, value, to, name)
    fun siToFp(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildSIToFP(builder, value, to, name)
    fun uiToFp(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildUIToFP(builder, value, to, name)
    fun fpToSi(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildFPToSI(builder, value, to, name)
    fun fpToUi(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildFPToUI(builder, value, to, name)
    fun fpExt(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildFPExt(builder, value, to, name)
    fun fpTrunc(value: Long, to: Long, name: String = "") = LLVMCore.LLVMBuildFPTrunc(builder, value, to, name)

    fun extractValue(aggregate: Long, index: Int, name: String = "") =
        LLVMCore.LLVMBuildExtractValue(builder, aggregate, index, name)

    fun insertValue(aggregate: Long, value: Long, index: Int, name: String = "") =
        LLVMCore.LLVMBuildInsertValue(builder, aggregate, value, index, name)

    fun constInt(type: Long, value: Long): Long = LLVMCore.LLVMConstInt(type, value, false)

    /** 任意位宽整数常量:值须已是 [0, 2^w) 无符号位模式;小端 64 位 limb 经 ArbitraryPrecision 构造。 */
    fun constIntBig(type: Long, pattern: BigInteger): Long =
        MemoryStack.stackPush().use { st ->
            val ba = pattern.toByteArray() // 大端
            val n = (ba.size + 7) / 8
            val words = st.callocLong(n)
            for (i in 0 until n * 8) {
                val b = if (i < ba.size) ba[ba.size - 1 - i].toLong() and 0xFF else 0L
                words.put(i / 8, words.get(i / 8) or (b shl ((i % 8) * 8)))
            }
            LLVMCore.LLVMConstIntOfArbitraryPrecision(type, words)
        }
    /** 以目标格式的精确位模式构造浮点常量，避免经宿主 Double 丢失 f128/特殊值。 */
    fun constFloat(type: Long, value: IeeeValue): Long =
        LLVMCore.LLVMConstBitCast(constIntBig(intType(value.format.width), value.bits), type)
    fun constNull(type: Long): Long = LLVMCore.LLVMConstNull(type)
    fun intType(width: Int): Long = LLVMCore.LLVMIntTypeInContext(context, width)
    fun constTrue(): Long = constInt(i32, 1)
    fun constFalse(): Long = constInt(i32, 0)

    // --------------------------------------------------------------- 向量类型

    /** LLVM 向量类型 `<M x elemTy>`。 */
    fun vecType(elemType: Long, lanes: Int): Long =
        LLVMCore.LLVMVectorType(elemType, lanes)

    // --------------------------------------------------------------- 向量常量与元素操作

    /** 从标量常量列表构造向量常量。 */
    fun constVector(elemType: Long, elems: List<Long>): Long =
        LLVMCore.LLVMConstVector(buffer(elems))

    /** 向量中插入标量：<M x T> = insert_element(vec, scalar, index)。index 是 i32 常量值。 */
    fun insertElement(vec: Long, scalar: Long, index: Int, name: String = ""): Long =
        LLVMCore.LLVMBuildInsertElement(builder, vec, scalar, constInt(i32, index.toLong()), name)

    /** 向量中提取标量：T = extract_element(vec, index)。index 是 i32 常量值。 */
    fun extractElement(vec: Long, index: Int, name: String = ""): Long =
        LLVMCore.LLVMBuildExtractElement(builder, vec, constInt(i32, index.toLong()), name)

    /** 向量洗牌：<M x T> = shuffle_vector(vec1, vec2, mask)。mask 负数表示 undef。 */
    fun shuffleVector(vec1: Long, vec2: Long, mask: List<Long>, name: String = ""): Long {
        val maskVec = LLVMCore.LLVMConstVector(buffer(mask.map { constInt(i32, it) }))
        return LLVMCore.LLVMBuildShuffleVector(builder, vec1, vec2, maskVec, name)
    }

    /** 标量广播成向量：insertelement undef, scalar, 0 后 shufflevector 全 0 mask。 */
    fun splatVector(scalar: Long, vecType: Long, lanes: Int, name: String = ""): Long {
        val undef = LLVMCore.LLVMGetUndef(vecType)
        val ins = insertElement(undef, scalar, 0, "$name.ins")
        val mask = LLVMCore.LLVMConstVector(buffer(List(lanes) { constInt(i32, 0) }))
        return LLVMCore.LLVMBuildShuffleVector(builder, ins, undef, mask, name)
    }

    fun globalString(value: String, name: String = ""): Long =
        LLVMCore.LLVMBuildGlobalString(builder, value, name)

    fun sizeOf(type: Long): Long = LLVMTarget.LLVMABISizeOfType(targetData, type)
    fun alignOf(type: Long): Int = LLVMTarget.LLVMABIAlignmentOfType(targetData, type)

    fun verify(): String? {
        val out = PointerBuffer.allocateDirect(1)
        val broken = LLVMAnalysis.LLVMVerifyModule(module, LLVMAnalysis.LLVMReturnStatusAction, out)
        if (!broken) return null
        val p = out.get(0)
        if (p == 0L) return "LLVM 模块校验失败"
        val msg = MemoryUtil.memUTF8(p)
        LLVMCore.nLLVMDisposeMessage(p)
        return msg
    }

    fun text(): String = LLVMCore.LLVMPrintModuleToString(module)

    /** 模块的 target triple(对象发射时建 TargetMachine 用;架构相关发射的门禁读数)。 */
    val triple: String = LLVMCore.LLVMGetTarget(module)

    /**
     * 进程内直接发射对象文件:optLevel ≥ 1 时先用新 PM 执行 default<O级别>
     * 模块优化管线(mem2reg 等关键收益;legacy PassManagerBuilder 的 C API
     * 在 LLVM 19 中已删除),再用 TargetMachine 做代码生成。optLevel = 0
     * 不跑 IR pass,等价此前的 clang -O0 文本路径。
     */
    fun emitObject(path: Path, optLevel: Int) {
        val targetOut = PointerBuffer.allocateDirect(1)
        val errorOut = PointerBuffer.allocateDirect(1)
        if (LLVMTargetMachine.LLVMGetTargetFromTriple(triple, targetOut, errorOut)) {
            val msg = errorOut.get(0).let { p -> if (p == 0L) "unknown target" else MemoryUtil.memUTF8(p) }
            throw IllegalStateException("LLVM 目标不可用: $msg")
        }
        val level = when (optLevel) {
            0 -> LLVMTargetMachine.LLVMCodeGenLevelNone
            1 -> LLVMTargetMachine.LLVMCodeGenLevelLess
            2 -> LLVMTargetMachine.LLVMCodeGenLevelDefault
            else -> LLVMTargetMachine.LLVMCodeGenLevelAggressive
        }
        val machine = LLVMTargetMachine.LLVMCreateTargetMachine(
            targetOut.get(0), triple, "", "", level,
            // PIC 重定位:链接器默认产 PIE 可执行文件(rt.c 也是 -fPIE 编译),
            // static 模型会在引用 stdout 等全局符号时 R_X86_64_32S 冲突。
            // staticReloc(裸机):无动态链接器填 GOT,PIC 通道没有着落,用静态。
            if (staticReloc) LLVMTargetMachine.LLVMRelocStatic else LLVMTargetMachine.LLVMRelocPIC,
            LLVMTargetMachine.LLVMCodeModelDefault,
        )
        try {
            if (optLevel >= 1) {
                val opts = LLVMTransforms.LLVMCreatePassBuilderOptions()
                val err = try {
                    LLVMTransforms.LLVMRunPasses(module, "default<O$optLevel>", machine, opts)
                } finally {
                    LLVMTransforms.LLVMDisposePassBuilderOptions(opts)
                }
                if (err != 0L) {
                    val msg = MemoryUtil.memUTF8(LLVMError.nLLVMGetErrorMessage(err))
                    LLVMError.nLLVMDisposeErrorMessage(err)
                    error("LowToLlvm: 模块优化(default<O$optLevel>)失败: $msg")
                }
            }
            val failed = LLVMTargetMachine.LLVMTargetMachineEmitToFile(
                machine, module, path.toString(), LLVMTargetMachine.LLVMObjectFile, errorOut,
            )
            if (failed) {
                val msg = errorOut.get(0).let { p -> if (p == 0L) "unknown error" else MemoryUtil.memUTF8(p) }
                error("LowToLlvm: 对象发射失败: $msg")
            }
        } finally {
            LLVMTargetMachine.LLVMDisposeTargetMachine(machine)
        }
    }

    fun setValueName(value: Long, name: String) {
        if (name.isNotEmpty()) LLVMCore.LLVMSetValueName2(value, name)
    }

    override fun close() {
        if (closed) return
        closed = true
        LLVMCore.LLVMDisposeBuilder(builder)
        LLVMCore.LLVMDisposeBuilder(allocaBuilder)
        LLVMTarget.LLVMDisposeTargetData(targetData)
        if (module != 0L) LLVMCore.LLVMDisposeModule(module)
        if (ownsContext) LLVMCore.LLVMContextDispose(context)
    }

    /**
     * 分离 module 所有权:返回原始句柄,close() 不再释放它(builder/targetData 照常释放;
     * context 是否释放取决于 ownsContext)。用于把模块移交给 MCJIT
     * (ExecutionEngine 销毁时连带释放 module)或 LLVMLinkModules2。
     */
    fun detachModule(): Long {
        val h = module
        module = 0L
        return h
    }

    private fun buffer(values: List<Long>): PointerBuffer {
        val b = PointerBuffer.allocateDirect(maxOf(1, values.size))
        for (v in values) b.put(v)
        b.flip()
        return b
    }
}

// 常用整数/浮点比较谓词，避免在 emitter 中反复散落魔法数字。
@Suppress("ConstPropertyName")
object LlvmPred {
    const val IntEq = LLVMCore.LLVMIntEQ
    const val IntNe = LLVMCore.LLVMIntNE
    const val IntSlt = LLVMCore.LLVMIntSLT
    const val IntSle = LLVMCore.LLVMIntSLE
    const val IntSgt = LLVMCore.LLVMIntSGT
    const val IntSge = LLVMCore.LLVMIntSGE
    const val IntUlt = LLVMCore.LLVMIntULT
    const val IntUle = LLVMCore.LLVMIntULE
    const val IntUgt = LLVMCore.LLVMIntUGT
    const val IntUge = LLVMCore.LLVMIntUGE
    const val Foeq = LLVMCore.LLVMRealOEQ
    const val Fone = LLVMCore.LLVMRealONE
    const val Fune = LLVMCore.LLVMRealUNE
    const val Folt = LLVMCore.LLVMRealOLT
    const val Fole = LLVMCore.LLVMRealOLE
    const val Fogt = LLVMCore.LLVMRealOGT
    const val Foge = LLVMCore.LLVMRealOGE
    const val Flt = LLVMCore.LLVMRealOLT
    const val Fle = LLVMCore.LLVMRealOLE
    const val Fgt = LLVMCore.LLVMRealOGT
    const val Fge = LLVMCore.LLVMRealOGE
}
