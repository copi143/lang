package lumos.low

import lumos.ast.low.*
import lumos.shared.emit.LlvmModule
import lumos.shared.emit.LlvmPred
import lumos.shared.target.Arch
import lumos.shared.num.IeeeFormat
import lumos.shared.num.IeeeValue
import java.math.BigInteger
import org.lwjgl.llvm.LLVMCore
import java.nio.file.Path

private fun llvmOrdering(ordering: LowAtomicOrdering): Int = when (ordering) {
    LowAtomicOrdering.Relaxed -> LLVMCore.LLVMAtomicOrderingMonotonic
    LowAtomicOrdering.Acquire -> LLVMCore.LLVMAtomicOrderingAcquire
    LowAtomicOrdering.Release -> LLVMCore.LLVMAtomicOrderingRelease
    LowAtomicOrdering.AcqRel -> LLVMCore.LLVMAtomicOrderingAcquireRelease
    LowAtomicOrdering.SeqCst -> LLVMCore.LLVMAtomicOrderingSequentiallyConsistent
}

private fun llvmRmwOp(op: LowAtomicRmwOp): Int = when (op) {
    LowAtomicRmwOp.Xchg -> LLVMCore.LLVMAtomicRMWBinOpXchg
    LowAtomicRmwOp.Add -> LLVMCore.LLVMAtomicRMWBinOpAdd
    LowAtomicRmwOp.Sub -> LLVMCore.LLVMAtomicRMWBinOpSub
}

/**
 * Low-level AST -> LLVM IR 的机械翻译。
 *
 * 只做翻译，不做语义决策：类型映射（`LowType.Ptr` 一律 opaque 指针）、指令与终结符直译、
 * 运行时函数按 `LowFuncRef` 携带的签名声明。约定：
 * - 所有用户级函数（含 lambda / adapter / drop）统一 `fn_` 前缀，由生成的 C `main` 包装调用；
 * - alloca 统一提升到 entry 块（循环内 alloca 不随迭代增长栈）；
 * - env 布局：8 字节槽的栅格，`LowEnvLoad` / `LowEnvStore` 按 `槽号 × 8` 的字节偏移寻址；
 *   超过 8 字节的捕获值由下降层拆成逐槽的单元；env 槽的访问对齐不超过槽栅格的保证
 *   对齐 min(8, 指针宽度)（[envAlign]）；
 * - `LowGep` 的单索引即字段索引（作用于 `LowType.Result` 等聚合的地址）。
 */
class LowToLlvm(
    private val module: LowModule,
    private val skipSimpleRuntime: Boolean = false,
    jitContext: Long = 0L,
    /** 编译目标(默认宿主);决定模块三元组与 datalayout,架构相关发射读它。 */
    private val target: lumos.shared.target.Target = lumos.shared.target.Target.host(),
) {
    private val m = LlvmModule(
        "lang_low", jitContext, target.tripleOverride, target.arch.cpu,
        // 分段只服务对象文件链接的 --gc-sections;MCJIT 进程内执行不按段回收,
        // 且带段函数在 MCJIT 下会让闭包函数指针解析异常(lambda 用例实测崩溃)。
        target.sectioned && jitContext == 0L, target.bareMetal,
    )

    /** 用户级函数：Low 名 -> (LLVM 函数, LLVM 类型)。 */
    private val llvmFns = mutableMapOf<String, Pair<Long, Long>>()
    private val rtFns = mutableMapOf<String, Pair<Long, Long>>()
    private val globalValues = mutableMapOf<String, Long>()

    /** 构建模块并在其生命周期内导出:文本(IR 检查/测试/--emit-llvm)或对象文件(生产链接)。 */
    private fun <T> buildAndExport(export: (LlvmModule) -> T): T = m.use { m ->
        // 函数声明先于全局:链接期常量(&f)的初始化式经 llvmFns 解析函数符号。
        declareUserFunctions()
        emitGlobals()
        // 简易运行时：打印、浮点绝对值、C 字符串比较等，直接生成 IR 定义，不再依赖 rt.c。
        // .lm 内嵌运行时编译时跳过，避免与 .lm 中已实现的函数重复定义。
        if (!skipSimpleRuntime) generateSimpleRuntime()
        // 宽整数打印函数先于函数体生成并登记，调用点经 rtFns 复用(避免同名重复声明)。
        generateBitsPrinters()
        for (fn in module.functions) emitFunction(fn)
        emitMainWrapper()
        val err = m.verify()
        if (err != null) error("LowToLlvm: LLVM IR 校验失败:\n$err\n\n${m.text()}")
        export(m)
    }

    /** 导出为 LLVM IR 文本。 */
    fun emit(): String = buildAndExport { it.text() }

    /**
     * 分离原始 module 句柄返回(MCJIT/LLVMLinkModules2 用;所有权移交调用方——
     * 其余 builder/targetData/context 句柄已随 buildAndExport 的 use{} 释放)。
     * MCJIT 在宿主进程内执行,只接受宿主目标。
     */
    fun emitRawModule(): Long {
        check(target.isHost) { "MCJIT 只支持宿主目标(本模块目标: ${target.arch.key})" }
        return buildAndExport { it.detachModule() }
    }

    /** 进程内直接发射对象文件;返回模块文本(keep/调试用)。 */
    fun emitObject(path: Path, optLevel: Int): String = buildAndExport { m ->
        m.emitObject(path, optLevel)
        m.text()
    }

    /**
     * 宽整数（>64 位）打印按需生成：CoreToLow 对超出 rt 通道的宽度发出
     * `__print_bits{N}_{s|u}` 调用，此处扫描模块按名生成定义。
     *
     * u 版：递归 udiv 10，余数用 `v - q*10`（避免 URem 原语）；
     * s 版：负数输出 '-' 后转 u 版，结尾补 '\n'（与 rt_print_iN 的换行一致）。
     * 数字位经 rt_put_ascii 输出。
     */
    private fun generateBitsPrinters() {
        val wanted =
            module.functions.asSequence().flatMap { it.blocks.asSequence() }.flatMap { it.instructions.asSequence() }
                .filterIsInstance<LowCall>().mapNotNull { (it.callee as? LowFuncRef)?.name }
                .filter { it.startsWith("__print_bits") }.toSet()
        for (name in wanted) generateBitsPrinter(name)
    }

    private val generatedBitsPrinters = mutableSetOf<String>()

    /**
     * 生成形态（数字位经 rt_put_ascii 输出,与 rt_print_iN 的换行一致）:
     * - `__print_bits{N}_uc`：递归核心,只输出数字位（余数用 `v - q*10`,避免 URem 原语）;
     * - `__print_bits{N}_u`：入口 = core + '\\n';
     * - `__print_bits{N}_s`：入口 = 可选 '-' + core + '\\n'。
     */
    private fun generateBitsPrinter(name: String) {
        if (name in generatedBitsPrinters) return
        generatedBitsPrinters += name
        val match =
            Regex("__print_bits(\\d+)_(s|uc?)").matchEntire(name) ?: error("LowToLlvm: 无法解析宽整数打印函数名 $name")
        val width = match.groupValues[1].toInt()
        val kind = match.groupValues[2]
        val iN = m.intType(width)
        val fnTy = m.typeFunction(m.void, listOf(iN))
        val putAsciiTy = m.typeFunction(m.void, listOf(m.i32))
        // 同名重复 addFunction 会被 LLVM 自动改名(.1),经 rtFns 复用同一声明。
        val putAscii = rtFns.getOrPut("rt_put_ascii") { m.addFunction("rt_put_ascii", putAsciiTy) to putAsciiTy }.first
        val newline = { m.call(putAsciiTy, putAscii, listOf(m.constInt(m.i32, '\n'.code.toLong()))) }

        if (kind == "uc") {
            val fn = m.addFunction(name, fnTy)
            m.markFunctionSectioned(fn, name)
            rtFns[name] = fn to fnTy
            val param = LLVMCore.LLVMGetFirstParam(fn)
            val entry = m.appendBlock(fn, "entry")
            val rec = m.appendBlock(fn, "rec")
            val last = m.appendBlock(fn, "last")
            m.positionAtEnd(entry)
            val ten = m.constInt(iN, 10)
            val q = m.intUDiv(param, ten, "q")
            val q10 = m.intMul(q, ten, "q10")
            val r = m.intSub(param, q10, "r")
            val q0 = m.icmp(LlvmPred.IntEq, q, m.constInt(iN, 0), "q0")
            m.condBr(q0, last, rec)
            m.positionAtEnd(rec)
            m.call(fnTy, fn, listOf(q))
            m.br(last)
            m.positionAtEnd(last)
            val r32 = m.trunc(r, m.i32, "r32")
            val c = m.intAdd(r32, m.constInt(m.i32, '0'.code.toLong()), "c")
            m.call(putAsciiTy, putAscii, listOf(c))
            m.retVoid()
            return
        }

        generateBitsPrinter("__print_bits${width}_uc")
        val core = rtFns.getValue("__print_bits${width}_uc").first
        val fn = m.addFunction(name, fnTy)
        m.markFunctionSectioned(fn, name)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        if (kind == "s") {
            val entry = m.appendBlock(fn, "entry")
            val minus = m.appendBlock(fn, "minus")
            val digits = m.appendBlock(fn, "digits")
            m.positionAtEnd(entry)
            val zero = m.constInt(iN, 0)
            val neg = m.icmp(LlvmPred.IntSlt, param, zero, "neg")
            val negV = m.intSub(zero, param, "negv")
            val abs = m.select(neg, negV, param, "abs")
            m.condBr(neg, minus, digits)
            m.positionAtEnd(minus)
            m.call(putAsciiTy, putAscii, listOf(m.constInt(m.i32, '-'.code.toLong())))
            m.br(digits)
            m.positionAtEnd(digits)
            m.call(fnTy, core, listOf(abs))
            newline()
            m.retVoid()
        } else {
            val entry = m.appendBlock(fn, "entry")
            m.positionAtEnd(entry)
            m.call(fnTy, core, listOf(param))
            newline()
            m.retVoid()
        }
    }

    // ------------------------------------------------------------------ types

    private fun lowType(t: LowType): Long = when (t) {
        is LowType.Int -> when (t.width) {
            1 -> m.i1
            8 -> m.i8
            16 -> m.i16
            32 -> m.i32
            64 -> m.i64
            else -> m.intType(t.width)
        }

        is LowType.Float -> when (t.width) {
            16 -> m.f16
            32 -> m.f32
            64 -> m.f64
            128 -> m.f128
            else -> error("LowToLlvm: 不支持的浮点宽度 ${t.width}(浮点梯为 16/32/64/128)")
        }

        is LowType.Ptr -> m.ptr // opaque；pointee 仅用于校验
        is LowType.Result -> m.structType(listOf(m.i32, lowType(t.ok), lowType(t.err)))
        is LowType.Func -> m.typeFunction(t.ret?.let { lowType(it) } ?: m.void, t.params.map { lowType(it) }, vararg = t.vararg)
        is LowType.Struct -> m.structType(t.fields.map { lowType(it) }) // 仅作 pointee/校验用
        is LowType.Array -> m.arrayType(lowType(t.elem), t.size)
        is LowType.Vector -> m.vecType(lowType(t.elem), t.lanes)
    }

    // --------------------------------------------------------------- preamble

    /** 全局常量初始化式的递归构建（数组嵌套;标量直译）。 */
    private fun constValueOf(t: LowType, v: LowValue): Long = when (v) {
        is LowConstInt -> m.constInt(lowType(t), v.value)
        is LowConstWide -> m.constIntBig(lowType(t), v.value)
        is LowConstFloat -> m.constFloat(lowType(t), v.value)
        is LowConstArray -> {
            val elemT = (t as? LowType.Array)?.elem
                ?: error("LowToLlvm: 数组常量初始化式的类型不是 Array: $t")
            m.constArray(lowType(elemT), v.elems.map { constValueOf(elemT, it) })
        }
        is LowConstVector -> {
            val vecT = t as? LowType.Vector
                ?: error("LowToLlvm: 向量常量初始化式的类型不是 Vector: $t")
            val llvmElemTy = lowType(vecT.elem)
            m.constVector(llvmElemTy, v.elems.map { constValueOf(vecT.elem, it) })
        }
        // 函数地址(&f):符号常量直接作初始化式元素(declareUserFunctions 已先跑)。
        is LowFuncRef -> llvmFns[v.name]?.first
            ?: error("LowToLlvm: 常量初始化式的函数地址 ${v.name} 不在符号表")
        else -> error("LowToLlvm: 不支持的常量初始化 ${v::class.simpleName}")
    }

    private fun emitGlobals() {
        // 导出全局(ffi val)登记进 llvm.used——保留的唯一来源是 ffi 导出身份;
        // @section 只改段。链接侧 --gc-sections 由用户 KEEP() 兜底。
        val retained = mutableListOf<Long>()
        for (g in module.globals) {
            val llvmGlobal = when (val init = g.init) {
                is LowConstString -> m.addCstringGlobal(init.value, g.name)

                is LowConstStrObj -> m.addStaticStrObjGlobal(init.value, g.name, internal = !g.exported)

                is LowConstInt -> {
                    val ty = lowType(g.type)
                    m.addGlobal(g.name, ty, m.constInt(ty, init.value), internal = !g.exported)
                }

                is LowConstWide -> {
                    val ty = lowType(g.type)
                    m.addGlobal(g.name, ty, m.constIntBig(ty, init.value), internal = !g.exported)
                }

                is LowConstFloat -> {
                    val ty = lowType(g.type)
                    m.addGlobal(g.name, ty, m.constFloat(ty, init.value), internal = !g.exported)
                }

                is LowConstArray -> {
                    val ty = lowType(g.type)
                    m.addGlobal(g.name, ty, constValueOf(g.type, init), internal = !g.exported)
                }

                is LowConstVector -> {
                    val ty = lowType(g.type)
                    m.addGlobal(g.name, ty, constValueOf(g.type, init), internal = !g.exported)
                }

                // 函数地址(&f)标量位:函数符号即初始化式(declareUserFunctions 已先跑)。
                is LowFuncRef -> {
                    val fn = llvmFns[init.name]?.first
                        ?: error("LowToLlvm: 全局 ${g.name} 的函数地址 ${init.name} 不在符号表")
                    m.addGlobal(g.name, lowType(g.type), fn, internal = !g.exported)
                }

                null -> {
                    // 零初始化全局（如非局部退出的 pending 标记）。
                    val ty = lowType(g.type)
                    m.addGlobal(g.name, ty, m.constInt(ty, 0))
                }

                else -> error("LowToLlvm: 不支持的全局初始化 ${init::class.simpleName}")
            }
            globalValues[g.name] = llvmGlobal
            if (g.section != null) {
                m.setSection(llvmGlobal, g.section)
            }
            if (g.exported || g.constant) {
                // 只读数据面:标记 constant(导出常量/链接期常量)。
                m.setGlobalConstant(llvmGlobal)
            }
            if (g.exported) {
                // 导出常量保留(消费方在模块外,模块内可达性不代表活性)。
                retained += llvmGlobal
            }
        }
        if (retained.isNotEmpty()) m.addUsed(retained)
    }

    private fun declareUserFunctions() {
        for (fn in module.functions) {
            val ty = m.typeFunction(
                fn.ret?.let { lowType(it) } ?: m.void,
                fn.params.map { lowType(it.type) },
                vararg = fn.isVariadic,
            )
            // ffi 外部函数名字直译 LLVM，不加 `fn_` 前缀；普通函数加 `fn_` 前缀。
            // @runtime 协议函数同直译(callRt 按名直呼;非导出,模块内符号)。
            // @symbol("c_name") 覆盖全部命名规则(导入/导出同一通道)。
            val llvmName = fn.externName ?: if (fn.isFfi || fn.isRuntime) fn.name else "fn_${fn.name}"
            val llvmFn = m.addFunction(llvmName, ty) to ty
            if (fn.blocks.isNotEmpty()) m.markFunctionSectioned(llvmFn.first, llvmName)
            llvmFns[fn.name] = llvmFn
            if (fn.isFfi) applyFfiParamAttributes(llvmFn.first, fn)
        }
        // 带体 ffi 函数(导出定义)设定为保留:无人引用也不得删除——
        // 消费方在模块外(其它语言/加载器),模块内可达性不代表活性。
        val exported = module.functions.filter { it.isFfi && it.blocks.isNotEmpty() }
        if (exported.isNotEmpty()) {
            m.addUsed(exported.map { llvmFns.getValue(it.name).first })
        }
    }

    /** 翻译中遇到的运行时函数按引用签名声明。 */
    private fun rtFunction(name: String, type: LowType.Func): Pair<Long, Long> = rtFns.getOrPut(name) {
        val ty = lowType(type)
        m.addFunction(name, ty) to ty
    }

    /** ffi 参数属性表:byval(结构内存传参)/sret(隐藏返回指针)参数的 (参数下标, 属性)
     *  列表,类型取 pointee;声明位与调用点共用(LLVM 按调用点属性降低,两处必须一致)。 */
    private fun ffiParamAttrs(lowFn: LowFunction): List<Pair<Int, Long>> =
        lowFn.params.mapIndexedNotNull { i, p ->
            val pointee = (p.type as? LowType.Ptr)?.pointee ?: return@mapIndexedNotNull null
            if (!p.byval && !p.sret) return@mapIndexedNotNull null
            val kindName = if (p.sret) "sret" else "byval"
            val kind = LLVMCore.LLVMGetEnumAttributeKindForName(kindName)
            i + 1 to LLVMCore.LLVMCreateTypeAttribute(m.context, kind, lowType(pointee))
        }

    /** ffi 函数声明的参数属性。 */
    private fun applyFfiParamAttributes(llvmFn: Long, lowFn: LowFunction) {
        for ((i, attr) in ffiParamAttrs(lowFn)) LLVMCore.LLVMAddAttributeAtIndex(llvmFn, i, attr)
    }

    /** ffi 调用点的同名参数属性(与声明一致)。 */
    private fun applyFfiCallSiteAttributes(call: Long, lowFn: LowFunction) {
        for ((i, attr) in ffiParamAttrs(lowFn)) LLVMCore.LLVMAddCallSiteAttribute(call, i, attr)
    }

    private fun emitMainWrapper() {
        val main = module.functions.firstOrNull { it.name == "main" } ?: return
        if (main.params.isNotEmpty() || main.ret != null && main.ret != LowI32) return
        val ty = m.typeFunction(m.i32, emptyList())
        val fn = m.addFunction("main", ty)
        m.markFunctionSectioned(fn, "main")
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val (userFn, userTy) = llvmFns.getValue("main")
        if (main.ret == null) {
            // main 返回 unit:ABI 壳调用后固定返回 0——进程出口码是 ABI 语义,
            // 不是源码级隐式 return 0(-> i32 的 main 缺 return 仍点名拒绝)。
            m.call(userTy, userFn, emptyList())
            m.ret(m.constInt(m.i32, 0))
        } else {
            val r = m.call(userTy, userFn, emptyList(), "rc")
            m.ret(r)
        }
    }

    /** 生成简易运行时函数的 IR 定义：仅剩 `rt_print_str`（需读 Obj 头/payload）。
     * 按模块实际引用按需生成（与 generateBitsPrinters 同纪律）——未用到的
     * 包装不进入模块；其余打印族已在 `resources/runtime/rt_print_*.lm` 实现。 */
    private fun generateSimpleRuntime() {
        val called = module.functions.asSequence()
            .flatMap { it.blocks.asSequence() }
            .flatMap { it.instructions.asSequence() }
            .flatMap { inst ->
                when (inst) {
                    is LowCall -> listOfNotNull((inst.callee as? LowFuncRef)?.name)
                    is LowRetain -> listOf("rt_retain")
                    is LowRelease -> listOf("rt_release")
                    is LowCow -> listOf("rt_cow")
                    else -> emptyList()
                }
            }
            .toSet()

        // rt_print_str: void (Obj*) - 空指针 lm_panic("null obj");否则 lm_write(1, payload, size) + lm_putc('\n')
        if ("rt_print_str" in called) generatePrintStr("rt_print_str")
        generateInlineRuntime(called)
    }

    // ------------------------------------------------------ inline runtime helpers
    //
    // 热路径运行时小函数在模块内生成 internal 定义，由 LLVM 优化管线内联/折叠；
    // 名字与 rt.c 的导出符号相同，但 internal 链接只作用于本模块（ELF 局部符号
    // 与 rt.o 的全局符号同名不冲突），文本 IR 中的 @rt_* 调用形态保持不变。
    // 冷路径（真正释放对象、克隆共享对象）回调 rt.c 的 lm_*_slow 包装，保持与
    // 运行时逐条一致的释放/克隆语义；空指针/越界仍经 lm_panic 以原错误串终止。

    private val inlineRtDeps: Map<String, List<String>> = mapOf(
        "rt_set_slot_obj" to listOf("rt_retain", "rt_release"),
        "rt_set_slot_obj_raw" to listOf("rt_retain", "rt_release"),
        "rt_obj_array_set" to listOf("rt_retain", "rt_release"),
        "rt_release" to listOf("lm_release_slow"),
        "rt_cow" to listOf("lm_cow_slow"),
        "rt_cow_slot" to listOf("lm_cow_slot_slow"),
        "rt_cow_slot_raw" to listOf("lm_cow_slot_raw_slow"),
        "rt_map_cow" to listOf("lm_map_cow_slow"),
        "rt_str_len" to listOf("lm_str_len_slow"),
    )

    private val inlineRtTypes: Map<String, LowType.Func> = mapOf(
        "rt_retain" to LowType.Func(listOf(LowType.Ptr(null)), LowType.Ptr(null)),
        "rt_release" to LowType.Func(listOf(LowType.Ptr(null)), null),
        "rt_cow" to LowType.Func(listOf(LowType.Ptr(null)), LowType.Ptr(null)),
        "rt_len_es" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowI32),
        "rt_array_slot" to LowType.Func(listOf(LowType.Ptr(null), LowI32, LowI32), LowType.Ptr(null)),
        "rt_ptr_slot" to LowType.Func(listOf(LowType.Ptr(null), LowI32, LowI32, LowI32), LowType.Ptr(null)),
        "rt_field_slot" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null)),
        "rt_slot_obj" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null)),
        "rt_set_slot_obj" to LowType.Func(listOf(LowType.Ptr(null), LowI32, LowType.Ptr(null)), null),
        "rt_slot_obj_raw" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null)),
        "rt_set_slot_obj_raw" to LowType.Func(listOf(LowType.Ptr(null), LowI32, LowType.Ptr(null)), null),
        "rt_obj_array_get" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null)),
        "rt_obj_array_set" to LowType.Func(listOf(LowType.Ptr(null), LowI32, LowType.Ptr(null)), null),
        "rt_cow_slot" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null)),
        "rt_cow_slot_raw" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null)),
        "rt_map_cow" to LowType.Func(listOf(LowType.Ptr(null)), LowType.Ptr(null)),
        "rt_map_len" to LowType.Func(listOf(LowType.Ptr(null)), LowI32),
        "rt_str_len" to LowType.Func(listOf(LowType.Ptr(null)), LowI32),
        // 外部包装声明也在此登记，避免与内联定义重名；实际调用由 helper 体发出。
        "lm_release_slow" to LowType.Func(listOf(LowType.Ptr(null)), null),
        "lm_cow_slow" to LowType.Func(listOf(LowType.Ptr(null)), LowType.Ptr(null)),
        "lm_cow_slot_slow" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null)),
        "lm_cow_slot_raw_slow" to LowType.Func(listOf(LowType.Ptr(null), LowI32), LowType.Ptr(null)),
        "lm_map_cow_slow" to LowType.Func(listOf(LowType.Ptr(null)), LowType.Ptr(null)),
        "lm_str_len_slow" to LowType.Func(listOf(LowType.Ptr(null)), LowI32),
    )

    private val inlineRtExternalWrappers = setOf(
        "lm_release_slow", "lm_cow_slow", "lm_cow_slot_slow",
        "lm_cow_slot_raw_slow", "lm_map_cow_slow", "lm_str_len_slow",
    )

    private val panicMsgGlobals = mutableMapOf<String, Long>()
    private var panicMsgCounter = 0

    private fun panicMsgGlobal(msg: String): Long = panicMsgGlobals.getOrPut(msg) {
        m.addCstringGlobal(msg, ".rt.msg.${panicMsgCounter++}")
    }

    private fun panicFn(): Pair<Long, Long> =
        rtFns.getOrPut("lm_panic") {
            val ty = m.typeFunction(m.void, listOf(m.ptr))
            m.addFunction("lm_panic", ty) to ty
        }

    /** 在当前块尾发出致命终止：call lm_panic + unreachable。 */
    private fun emitRuntimePanic(msg: String) {
        val (fn, ty) = panicFn()
        m.call(ty, fn, listOf(panicMsgGlobal(msg)))
        m.unreachable()
    }

    private fun ptrAlign(): Int = target.arch.pointerBytes

    private fun objFieldPtr(obj: Long, offset: Long, name: String = ""): Long =
        m.gep(m.i8, obj, listOf(m.constInt(m.i64, offset)), name)

    private fun loadI32(ptr: Long, name: String = ""): Long = m.load(m.i32, ptr, name, align = 4)
    private fun storeI32(value: Long, ptr: Long) {
        m.store(value, ptr, align = 4)
    }

    private fun loadPtr(ptr: Long, name: String = ""): Long =
        m.load(m.ptr, ptr, name, align = ptrAlign())

    private fun storePtr(value: Long, ptr: Long) {
        m.store(value, ptr, align = ptrAlign())
    }

    private fun callInlineHelper(name: String, args: List<Long>, hint: String = ""): Long {
        val (fn, ty) = rtFns.getValue(name)
        return m.call(ty, fn, args, hint)
    }

    private fun generateInlineRuntime(called: Set<String>) {
        val needed = mutableSetOf<String>()
        fun need(name: String) {
            if (!needed.add(name)) return
            if (name in inlineRtTypes && name !in inlineRtExternalWrappers) {
                inlineRtDeps[name]?.forEach(::need)
            }
        }
        called.filter { it in inlineRtTypes && it !in inlineRtExternalWrappers }.forEach(::need)
        if (needed.isEmpty()) return

        // 先建全部函数壳并登记 rtFns，helper 体内可互相引用；外部包装只声明不生成体。
        for (name in needed) {
            val type = inlineRtTypes.getValue(name)
            val fnTy = lowType(type)
            val fn = m.addFunction(name, fnTy)
            if (name in inlineRtExternalWrappers) {
                rtFns[name] = fn to fnTy
            } else {
                LLVMCore.LLVMSetLinkage(fn, LLVMCore.LLVMInternalLinkage)
                m.markFunctionSectioned(fn, name)
                rtFns[name] = fn to fnTy
            }
        }
        for (name in needed) {
            if (name in inlineRtExternalWrappers) continue
            val (fn, _) = rtFns.getValue(name)
            generateInlineRuntimeBody(name, fn)
        }
    }

    /** helper 的公共形状：Obj 头四字段偏移（与 rt.c 的 Obj/_Static_assert 锁定）。 */
    private val objRcOffset = 0L
    private val objPayloadSizeOffset = 8L
    private val objFlagsOffset = 12L
    private val objPayloadOffset = 16L
    private val rtRefsFlag = 1L
    private val rcStatic = 0x7FFFFFFFL
    private val rcRegion = 0x7FFFFFFEL

    private fun emitNullCheckOrPanic(o: Long, fn: Long, msg: String, contName: String): Long {
        val bad = m.appendBlock(fn, "bad")
        val cont = m.appendBlock(fn, contName)
        val isNull = m.icmp(LlvmPred.IntEq, o, m.constNull(m.ptr), "isnull")
        m.condBr(isNull, bad, cont)
        m.positionAtEnd(bad)
        emitRuntimePanic(msg)
        m.positionAtEnd(cont)
        return cont
    }

    /** 计算 slot_ptr(o, i) 的地址:flags==RT_REFS(对象数组)无掩码头、槽距是指针宽度
     *  (与 emitObjArrayChecks 同一约定);否则 MIXED 的 payload+8 起、8 字节单元。
     *  与 rt.c 的 slot_ptr 保持一致——此前对两种对象都用 8 字节步长,ia32 上对象数组的
     *  构造与带检查的动态下标读写分叉。 */
    private fun emitSlotObjAddr(o: Long, i: Long, name: String = "slot"): Long {
        val flags = loadI32(objFieldPtr(o, objFlagsOffset), "flags")
        val isRefs = m.icmp(LlvmPred.IntEq, flags, m.constInt(m.i32, rtRefsFlag), "isrefs")
        val base = m.select(isRefs, m.constInt(m.i64, 0), m.constInt(m.i64, 8), "base")
        val idx64 = m.sext(i, m.i64, "i64")
        val step = m.select(isRefs, m.constInt(m.i64, ptrAlign().toLong()), m.constInt(m.i64, 8), "step")
        val idx = m.intMul(idx64, step, "idx")
        val off = m.intAdd(idx, base, "off")
        val total = m.intAdd(off, m.constInt(m.i64, objPayloadOffset), "total")
        return m.gep(m.i8, o, listOf(total), name)
    }

    /** 计算 raw 无头槽地址 base + i*8（无空指针检查由调用方做）。 */
    private fun emitRawSlotAddr(base: Long, i: Long, name: String = "raw.slot"): Long {
        val idx64 = m.sext(i, m.i64, "i64")
        val off = m.intMul(idx64, m.constInt(m.i64, 8), "off")
        return m.gep(m.i8, base, listOf(off), name)
    }

    private fun emitBoundsCheck(i: Long, n: Long, fn: Long, contName: String) {
        val bad = m.appendBlock(fn, "oob")
        val cont = m.appendBlock(fn, contName)
        val neg = m.icmp(LlvmPred.IntSlt, i, m.constInt(m.i32, 0), "neg")
        val ge = m.icmp(LlvmPred.IntSge, i, n, "ge")
        val oob = m.intOr(neg, ge, "oob")
        m.condBr(oob, bad, cont)
        m.positionAtEnd(bad)
        emitRuntimePanic("index out of bounds")
        m.positionAtEnd(cont)
    }

    private fun emitIntParamCheck(v: Long, fn: Long, msg: String, contName: String) {
        val bad = m.appendBlock(fn, "bad")
        val cont = m.appendBlock(fn, contName)
        val ok = m.icmp(LlvmPred.IntSgt, v, m.constInt(m.i32, 0), "positive")
        m.condBr(ok, cont, bad)
        m.positionAtEnd(bad)
        emitRuntimePanic(msg)
        m.positionAtEnd(cont)
    }

    private fun generateInlineRuntimeBody(name: String, fn: Long) {
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        when (name) {
            "rt_retain" -> generateRetain(fn, entry)
            "rt_release" -> generateRelease(fn, entry)
            "rt_cow" -> generateCow(fn, entry)
            "rt_len_es" -> generateLenEs(fn, entry)
            "rt_array_slot" -> generateArraySlot(fn, entry)
            "rt_ptr_slot" -> generatePtrSlot(fn, entry)
            "rt_field_slot" -> generateFieldSlot(fn, entry)
            "rt_slot_obj" -> generateSlotObj(fn, entry)
            "rt_set_slot_obj" -> generateSetSlotObj(fn, entry)
            "rt_slot_obj_raw" -> generateSlotObjRaw(fn, entry)
            "rt_set_slot_obj_raw" -> generateSetSlotObjRaw(fn, entry)
            "rt_obj_array_get" -> generateObjArrayGet(fn, entry)
            "rt_obj_array_set" -> generateObjArraySet(fn, entry)
            "rt_cow_slot" -> generateCowSlot(fn, entry)
            "rt_cow_slot_raw" -> generateCowSlotRaw(fn, entry)
            "rt_map_cow" -> generateMapCow(fn, entry)
            "rt_map_len" -> generateMapLen(fn, entry)
            "rt_str_len" -> generateStrLen(fn, entry)
            else -> error("LowToLlvm: 未知内联运行时 helper $name")
        }
    }

    private fun generateRetain(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val check = m.appendBlock(fn, "check")
        val inc = m.appendBlock(fn, "inc")
        val done = m.appendBlock(fn, "done")
        val isNull = m.icmp(LlvmPred.IntEq, o, m.constNull(m.ptr), "isnull")
        m.condBr(isNull, done, check)
        m.positionAtEnd(check)
        val rc = loadI32(objFieldPtr(o, objRcOffset), "rc")
        val isStatic = m.icmp(LlvmPred.IntEq, rc, m.constInt(m.i32, rcStatic), "isstatic")
        val isRegion = m.icmp(LlvmPred.IntEq, rc, m.constInt(m.i32, rcRegion), "isregion")
        val skip = m.intOr(isStatic, isRegion, "rcskip")
        m.condBr(skip, done, inc)
        m.positionAtEnd(inc)
        storeI32(m.intAdd(rc, m.constInt(m.i32, 1), "rc1"), objFieldPtr(o, objRcOffset))
        m.br(done)
        m.positionAtEnd(done)
        m.ret(o)
    }

    private fun generateRelease(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val check = m.appendBlock(fn, "check")
        val decide = m.appendBlock(fn, "decide")
        val fast = m.appendBlock(fn, "fast")
        val slow = m.appendBlock(fn, "slow")
        val done = m.appendBlock(fn, "done")
        val isNull = m.icmp(LlvmPred.IntEq, o, m.constNull(m.ptr), "isnull")
        m.condBr(isNull, done, check)
        m.positionAtEnd(check)
        val rc = loadI32(objFieldPtr(o, objRcOffset), "rc")
        val isStatic = m.icmp(LlvmPred.IntEq, rc, m.constInt(m.i32, rcStatic), "isstatic")
        val isRegion = m.icmp(LlvmPred.IntEq, rc, m.constInt(m.i32, rcRegion), "isregion")
        val skip = m.intOr(isStatic, isRegion, "rcskip")
        m.condBr(skip, done, decide)
        m.positionAtEnd(decide)
        val gt1 = m.icmp(LlvmPred.IntSgt, rc, m.constInt(m.i32, 1), "gt1")
        m.condBr(gt1, fast, slow)
        m.positionAtEnd(fast)
        storeI32(m.intSub(rc, m.constInt(m.i32, 1), "rc1"), objFieldPtr(o, objRcOffset))
        m.br(done)
        m.positionAtEnd(slow)
        callInlineHelper("lm_release_slow", listOf(o))
        m.br(done)
        m.positionAtEnd(done)
        m.retVoid()
    }

    private fun generateCow(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val bad = m.appendBlock(fn, "bad")
        val check = m.appendBlock(fn, "check")
        val fast = m.appendBlock(fn, "fast")
        val slow = m.appendBlock(fn, "slow")
        val isNull = m.icmp(LlvmPred.IntEq, o, m.constNull(m.ptr), "isnull")
        m.condBr(isNull, bad, check)
        m.positionAtEnd(bad)
        emitRuntimePanic("cow null")
        m.positionAtEnd(check)
        val rc = loadI32(objFieldPtr(o, objRcOffset), "rc")
        val uniq = m.icmp(LlvmPred.IntEq, rc, m.constInt(m.i32, 1), "uniq")
        m.condBr(uniq, fast, slow)
        m.positionAtEnd(fast)
        m.ret(o)
        m.positionAtEnd(slow)
        m.ret(callInlineHelper("lm_cow_slow", listOf(o), "cow.slow"))
    }

    private fun generateLenEs(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val es = m.param(fn, 1)
        emitNullCheckOrPanic(o, fn, "null obj", "check.es")
        emitIntParamCheck(es, fn, "bad elem size", "body")
        val ps = loadI32(objFieldPtr(o, objPayloadSizeOffset), "payload_size")
        m.ret(m.intDiv(ps, es, "len"))
    }

    private fun generateArraySlot(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val i = m.param(fn, 1)
        val es = m.param(fn, 2)
        emitNullCheckOrPanic(o, fn, "null obj", "check.es")
        emitIntParamCheck(es, fn, "bad elem size", "body")
        val ps = loadI32(objFieldPtr(o, objPayloadSizeOffset), "payload_size")
        val n = m.intDiv(ps, es, "n")
        emitBoundsCheck(i, n, fn, "ok")
        val i64 = m.sext(i, m.i64, "i64")
        val es64 = m.sext(es, m.i64, "es64")
        val off = m.intMul(i64, es64, "off")
        val payload = objFieldPtr(o, objPayloadOffset, "payload")
        m.ret(m.gep(m.i8, payload, listOf(off), "slot"))
    }

    private fun generatePtrSlot(fn: Long, entry: Long) {
        val base = m.param(fn, 0)
        val i = m.param(fn, 1)
        val n = m.param(fn, 2)
        val es = m.param(fn, 3)
        emitBoundsCheck(i, n, fn, "ok")
        val i64 = m.sext(i, m.i64, "i64")
        val es64 = m.sext(es, m.i64, "es64")
        val off = m.intMul(i64, es64, "off")
        m.ret(m.gep(m.i8, base, listOf(off), "slot"))
    }

    private fun generateFieldSlot(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val off32 = m.param(fn, 1)
        emitNullCheckOrPanic(o, fn, "null obj", "body")
        val off64 = m.sext(off32, m.i64, "off64")
        val payload = objFieldPtr(o, objPayloadOffset, "payload")
        m.ret(m.gep(m.i8, payload, listOf(off64), "field"))
    }

    private fun generateSlotObj(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val i = m.param(fn, 1)
        emitNullCheckOrPanic(o, fn, "null obj", "body")
        val slot = emitSlotObjAddr(o, i)
        m.ret(loadPtr(slot, "v"))
    }

    private fun generateSetSlotObj(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val i = m.param(fn, 1)
        val v = m.param(fn, 2)
        emitNullCheckOrPanic(o, fn, "null obj", "body")
        val slot = emitSlotObjAddr(o, i)
        val old = loadPtr(slot, "old")
        callInlineHelper("rt_retain", listOf(v), "retain")
        storePtr(v, slot)
        callInlineHelper("rt_release", listOf(old), "release")
        m.retVoid()
    }

    private fun generateSlotObjRaw(fn: Long, entry: Long) {
        val base = m.param(fn, 0)
        val i = m.param(fn, 1)
        emitNullCheckOrPanic(base, fn, "null raw obj", "body")
        val slot = emitRawSlotAddr(base, i)
        m.ret(loadPtr(slot, "v"))
    }

    private fun generateSetSlotObjRaw(fn: Long, entry: Long) {
        val base = m.param(fn, 0)
        val i = m.param(fn, 1)
        val v = m.param(fn, 2)
        emitNullCheckOrPanic(base, fn, "null raw obj", "body")
        val slot = emitRawSlotAddr(base, i)
        val old = loadPtr(slot, "old")
        callInlineHelper("rt_retain", listOf(v), "retain")
        storePtr(v, slot)
        callInlineHelper("rt_release", listOf(old), "release")
        m.retVoid()
    }

    private fun emitObjArrayChecks(fn: Long, entry: Long, o: Long, i: Long): Long {
        emitNullCheckOrPanic(o, fn, "null obj", "check.flags")
        val flags = loadI32(objFieldPtr(o, objFlagsOffset), "flags")
        val okFlags = m.icmp(LlvmPred.IntEq, flags, m.constInt(m.i32, rtRefsFlag), "isrefs")
        val bad = m.appendBlock(fn, "bad.flags")
        val body = m.appendBlock(fn, "body")
        m.condBr(okFlags, body, bad)
        m.positionAtEnd(bad)
        emitRuntimePanic("bad obj array")
        m.positionAtEnd(body)
        val ps = loadI32(objFieldPtr(o, objPayloadSizeOffset), "payload_size")
        val n = m.intDiv(ps, m.constInt(m.i32, ptrAlign().toLong()), "n")
        emitBoundsCheck(i, n, fn, "ok")
        val i64 = m.sext(i, m.i64, "i64")
        val off = m.intMul(i64, m.constInt(m.i64, ptrAlign().toLong()), "off")
        val payload = objFieldPtr(o, objPayloadOffset, "payload")
        return m.gep(m.i8, payload, listOf(off), "slot")
    }

    private fun generateObjArrayGet(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val i = m.param(fn, 1)
        val slot = emitObjArrayChecks(fn, entry, o, i)
        m.ret(loadPtr(slot, "v"))
    }

    private fun generateObjArraySet(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val i = m.param(fn, 1)
        val v = m.param(fn, 2)
        val slot = emitObjArrayChecks(fn, entry, o, i)
        val old = loadPtr(slot, "old")
        callInlineHelper("rt_retain", listOf(v), "retain")
        storePtr(v, slot)
        callInlineHelper("rt_release", listOf(old), "release")
        m.retVoid()
    }

    private fun generateCowSlot(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val i = m.param(fn, 1)
        emitNullCheckOrPanic(o, fn, "null obj", "body")
        val slot = emitSlotObjAddr(o, i)
        val cur = loadPtr(slot, "cur")
        val isNull = m.icmp(LlvmPred.IntEq, cur, m.constNull(m.ptr), "cur.null")
        val bad = m.appendBlock(fn, "bad.cow")
        val checkRc = m.appendBlock(fn, "check.rc")
        m.condBr(isNull, bad, checkRc)
        m.positionAtEnd(bad)
        emitRuntimePanic("cow null slot")
        m.positionAtEnd(checkRc)
        val rc = loadI32(objFieldPtr(cur, objRcOffset), "rc")
        val uniq = m.icmp(LlvmPred.IntEq, rc, m.constInt(m.i32, 1), "uniq")
        val fast = m.appendBlock(fn, "fast")
        val slow = m.appendBlock(fn, "slow")
        m.condBr(uniq, fast, slow)
        m.positionAtEnd(fast)
        m.ret(cur)
        m.positionAtEnd(slow)
        m.ret(callInlineHelper("lm_cow_slot_slow", listOf(o, i), "cow.slow"))
    }

    private fun generateCowSlotRaw(fn: Long, entry: Long) {
        val base = m.param(fn, 0)
        val i = m.param(fn, 1)
        emitNullCheckOrPanic(base, fn, "null raw obj", "body")
        val slot = emitRawSlotAddr(base, i)
        val cur = loadPtr(slot, "cur")
        val isNull = m.icmp(LlvmPred.IntEq, cur, m.constNull(m.ptr), "cur.null")
        val bad = m.appendBlock(fn, "bad.cow")
        val checkRc = m.appendBlock(fn, "check.rc")
        m.condBr(isNull, bad, checkRc)
        m.positionAtEnd(bad)
        emitRuntimePanic("cow null slot")
        m.positionAtEnd(checkRc)
        val rc = loadI32(objFieldPtr(cur, objRcOffset), "rc")
        val uniq = m.icmp(LlvmPred.IntEq, rc, m.constInt(m.i32, 1), "uniq")
        val fast = m.appendBlock(fn, "fast")
        val slow = m.appendBlock(fn, "slow")
        m.condBr(uniq, fast, slow)
        m.positionAtEnd(fast)
        m.ret(cur)
        m.positionAtEnd(slow)
        m.ret(callInlineHelper("lm_cow_slot_raw_slow", listOf(base, i), "cow.slow"))
    }

    private fun generateMapCow(fn: Long, entry: Long) {
        val map = m.param(fn, 0)
        emitNullCheckOrPanic(map, fn, "null map", "check")
        val rc = loadI32(objFieldPtr(map, objRcOffset), "rc")
        val le1 = m.icmp(LlvmPred.IntSle, rc, m.constInt(m.i32, 1), "le1")
        val fast = m.appendBlock(fn, "fast")
        val slow = m.appendBlock(fn, "slow")
        m.condBr(le1, fast, slow)
        m.positionAtEnd(fast)
        m.ret(map)
        m.positionAtEnd(slow)
        m.ret(callInlineHelper("lm_map_cow_slow", listOf(map), "cow.slow"))
    }

    private fun generateMapLen(fn: Long, entry: Long) {
        val map = m.param(fn, 0)
        emitNullCheckOrPanic(map, fn, "null map", "body")
        // Map 表头: payload + 4 为 count（MAP_OFF_COUNT=4，Obj 头后偏移 16）。
        val countPtr = objFieldPtr(map, objPayloadOffset + 4, "count.ptr")
        m.ret(loadI32(countPtr, "count"))
    }

    /** 字符串长度：ASCII 快路径逐字节计数；遇非 ASCII 字节回退运行时完整
     * UTF-8 校验/计数（返回整串长度，结果与 rt_str_len 完全一致）。 */
    private fun generateStrLen(fn: Long, entry: Long) {
        val o = m.param(fn, 0)
        val payloadBlock = emitNullCheckOrPanic(o, fn, "null obj", "payload")
        val ps = loadI32(objFieldPtr(o, objPayloadSizeOffset), "payload_size")
        val ps64 = m.sext(ps, m.i64, "ps64")
        val payload = objFieldPtr(o, objPayloadOffset, "payload.ptr")
        val loop = m.appendBlock(fn, "loop")
        val body = m.appendBlock(fn, "body")
        val cont = m.appendBlock(fn, "cont")
        val slow = m.appendBlock(fn, "slow")
        val done = m.appendBlock(fn, "done")
        m.br(loop)

        m.positionAtEnd(loop)
        val idx = m.phi(m.i64, "idx")
        val cnt = m.phi(m.i32, "cnt")
        val more = m.icmp(LlvmPred.IntSlt, idx, ps64, "more")
        m.condBr(more, body, done)

        m.positionAtEnd(body)
        val bytePtr = m.gep(m.i8, payload, listOf(idx), "byte.ptr")
        val byte = m.load(m.i8, bytePtr, "byte", align = 1)
        val ascii = m.icmp(LlvmPred.IntUlt, byte, m.constInt(m.i8, 0x80), "ascii")
        m.condBr(ascii, cont, slow)

        m.positionAtEnd(cont)
        val idxNext = m.intAdd(idx, m.constInt(m.i64, 1), "idx.next")
        val cntNext = m.intAdd(cnt, m.constInt(m.i32, 1), "cnt.next")
        m.addIncoming(idx, listOf(m.constInt(m.i64, 0), idxNext), listOf(payloadBlock, cont))
        m.addIncoming(cnt, listOf(m.constInt(m.i32, 0), cntNext), listOf(payloadBlock, cont))
        m.br(loop)

        m.positionAtEnd(slow)
        m.ret(callInlineHelper("lm_str_len_slow", listOf(o), "str.len.slow"))

        m.positionAtEnd(done)
        m.ret(cnt)
    }

    /** rt_print_str: Obj* -> 空指针即 lm_panic("null obj")(与 rt_str_len 等 Obj 入口同律);
     *  否则 lm_write(1, payload, size) + lm_putc('\n')。 */
    private fun generatePrintStr(name: String) {
        val objPtr = m.ptr
        val fnTy = m.typeFunction(m.void, listOf(objPtr))
        val fn = m.addFunction(name, fnTy)
        m.markFunctionSectioned(fn, name)
        rtFns[name] = fn to fnTy
        val obj = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        val nullobj = m.appendBlock(fn, "nullobj")
        val body = m.appendBlock(fn, "print")
        m.positionAtEnd(entry)
        // 空指针不是任何合法的 string 值(被 move 清空或未赋值的槽):与其余 Obj 入口一样点名
        // trap。这里曾经静默返回——连换行都不写,被误 move 清空的槽经 print 完全不可见,而同一
        // 个值做 len/传参早已是 rt: null obj(def fuzz 种子 1875 的差分正是这样漏网的)。
        val isNull = m.icmp(LlvmPred.IntEq, obj, m.constNull(objPtr), "isnull")
        m.condBr(isNull, nullobj, body)

        m.positionAtEnd(nullobj)
        val panicTy = m.typeFunction(m.void, listOf(m.ptr))
        val lmPanic = rtFns.getOrPut("lm_panic") { m.addFunction("lm_panic", panicTy) to panicTy }.first
        m.call(panicTy, lmPanic, listOf(m.addCstringGlobal("null obj", ".rt.print.nullobj")))
        m.unreachable()

        m.positionAtEnd(body)
        // Obj 布局: { i32 rc, i32 type_id, i32 payload_size, i32 flags, [0 x i8] payload }
        val payloadSizePtr = m.gep(m.i8, obj, listOf(m.constInt(m.i64, 8)), "payload_size_ptr")
        val payloadSize = m.load(m.i32, payloadSizePtr, "payload_size")
        val payloadSize64 = m.zext(payloadSize, m.i64, "sz64")
        val payloadPtr = m.gep(m.i8, obj, listOf(m.constInt(m.i64, 16)), "payload_ptr")
        val writeTy = m.typeFunction(m.i64, listOf(m.i32, m.ptr, m.i64))
        val write = rtFns.getOrPut("lm_write") { m.addFunction("lm_write", writeTy) to writeTy }.first
        m.call(writeTy, write, listOf(m.constInt(m.i32, 1), payloadPtr, payloadSize64))
        val putcTy = m.typeFunction(m.void, listOf(m.i32))
        val putc = rtFns.getOrPut("lm_putc") { m.addFunction("lm_putc", putcTy) to putcTy }.first
        m.call(putcTy, putc, listOf(m.constInt(m.i32, 10)))
        m.retVoid()
    }

    // -------------------------------------------------------------- functions

    private fun emitFunction(fn: LowFunction) {
        val (llvmFn, _) = llvmFns.getValue(fn.name)
        val blocks = fn.blocks.associate { b -> b.label to m.appendBlock(llvmFn, b.label) }
        if (fn.blocks.isNotEmpty()) {
            // alloca 一律插到 entry 最前（dummy 锚点之前），永不落在终结符后。
            val entry = blocks.getValue(fn.blocks.first().label)
            m.positionAtEnd(entry)
            val dummy = m.allocaHere(m.i8, "entry.dummy")
            m.positionBefore(entry, dummy)
        }
        val s = FunctionState(llvmFn, fn)
        for (b in fn.blocks) {
            m.positionAtEnd(blocks.getValue(b.label))
            s.currentLabel = b.label
            for (inst in b.instructions) s.emitInst(inst)
            s.emitTerminator(b.terminator, blocks)
        }
    }

    private inner class FunctionState(private val llvmFn: Long, private val fn: LowFunction) {
        val temps = mutableMapOf<Int, Long>()
        var currentLabel: String = ""

        // ------------------------------------------------------------------ 值

        fun value(v: LowValue): Long = when (v) {
            is LowTemp -> temps[v.id] ?: error("LowToLlvm: ${fn.name}@$currentLabel 使用了未定义的 temp %${v.id}")
            is LowParamRef -> m.param(llvmFn, v.index)
            is LowConstInt -> m.constInt(lowType(v.type), v.value)
            is LowConstFloat -> m.constFloat(lowType(v.type), v.value)

            is LowConstNull -> m.constNull(lowType(v.type))
            is LowConstString -> error("LowToLlvm: 字符串常量只出现在全局初始化")
            is LowConstStrObj -> error("LowToLlvm: 字符串常量只出现在全局初始化")
            is LowConstArray -> error("LowToLlvm: 数组常量只出现在全局初始化")
            is LowConstVector -> error("LowToLlvm: 向量常量只出现在全局初始化")
            is LowGlobalRef -> globalValues[v.name] ?: error("LowToLlvm: 未知全局 ${v.name}")
            is LowConstWide -> {
                // 负值先化为 2^w 无符号位模式,再按小端 64 位 limb 拼装常量。
                val w = v.type.width
                val pattern = if (v.value.signum() < 0) v.value.add(java.math.BigInteger.ONE.shiftLeft(w)) else v.value
                m.constIntBig(lowType(v.type), pattern)
            }
            LowUnitValue -> m.constInt(m.i32, 0)
            is LowFuncRef -> llvmFns[v.name]?.first ?: rtFunction(v.name, v.type).first
        }

        /** 字符串与 unit 不自带类型(见 [selfType]):发射器给出 ABI 形态。 */
        fun typeOf(v: LowValue): LowType = when (v) {
            is LowConstString -> LowType.Ptr(null)
            is LowConstStrObj -> LowType.Ptr(null)
            is LowConstVector -> v.selfType
                ?: error("LowToLlvm: 向量常量缺少类型信息")
            LowUnitValue -> LowI32
            else -> v.selfType!!
        }

        // --------------------------------------------------------------- 指令

        fun emitInst(inst: LowInst) {
            when (inst) {
                is LowAlloca -> temps[inst.result.id] = m.alloca(lowType(inst.type), inst.name ?: "")

                is LowLoad -> temps[inst.result.id] = m.load(
                    lowType(inst.type), value(inst.ptr), align = inst.align, volatile = inst.volatile,
                    atomicOrdering = inst.atomic?.let(::llvmOrdering),
                )

                is LowStore -> m.store(
                    value(inst.value), value(inst.ptr), align = inst.align, volatile = inst.volatile,
                    atomicOrdering = inst.atomic?.let(::llvmOrdering),
                )

                is LowAtomicRmw -> temps[inst.result.id] = m.atomicRmw(
                    llvmRmwOp(inst.op), value(inst.ptr), value(inst.value),
                    llvmOrdering(inst.ordering), inst.volatile,
                )

                is LowGep -> emitGep(inst)

                is LowBin -> temps[inst.result.id] = intBin(inst)

                is LowFNeg -> temps[inst.result.id] = m.fNeg(value(inst.value), "fneg")

                is LowCmp -> emitCmp(inst)

                is LowCast -> temps[inst.result.id] = emitCast(inst)

                is LowSelect -> temps[inst.result.id] =
                    m.select(value(inst.cond), value(inst.thenValue), value(inst.elseValue), "sel")

                is LowCall -> {
                    val (callee, fnTy) = calleeOf(inst.callee)
                    val lowSig = (inst.callee as LowFuncRef).type
                    val args = adaptArgs(lowSig, inst.args)
                    val result = m.call(fnTy, callee, args, "call")
                    // ffi 函数的 byval/sret 需在调用点重复声明(与函数声明属性一致)。
                    val calleeLow = module.functions.firstOrNull { it.name == inst.callee.name && it.isFfi }
                    if (calleeLow != null) applyFfiCallSiteAttributes(result, calleeLow)
                    inst.result?.let { temps[it.id] = result }
                }

                is LowCallIndirect -> emitCallIndirect(inst)

                is LowSyscall -> temps[inst.result.id] = emitSyscall(inst)

                is LowClosureCreate -> temps[inst.result.id] = emitClosureCreate(inst)

                is LowEnvLoad -> {
                    val slot = envSlot(inst.env, inst.index)
                    temps[inst.result.id] = m.load(lowType(inst.type), slot, align = envAlign(inst.type))
                }

                is LowEnvStore -> {
                    val slot = envSlot(inst.env, inst.index)
                    m.store(value(inst.value), slot, envAlign(typeOf(inst.value)))
                }

                is LowRetain -> {
                    val (fn, ty) = rtFunction("rt_retain", LowType.Func(listOf(LowType.Ptr(null)), LowType.Ptr(null)))
                    m.call(ty, fn, listOf(value(inst.value)))
                }

                is LowRelease -> {
                    val (fn, ty) = rtFunction("rt_release", LowType.Func(listOf(LowType.Ptr(null)), null))
                    m.call(ty, fn, listOf(value(inst.value)))
                }

                is LowClone -> {
                    val (fn, ty) = rtFunction("rt_clone", LowType.Func(listOf(LowType.Ptr(null)), LowType.Ptr(null)))
                    temps[inst.result.id] = m.call(ty, fn, listOf(value(inst.value)), "clone")
                }

                is LowCow -> {
                    val (fn, ty) = rtFunction("rt_cow", LowType.Func(listOf(LowType.Ptr(null)), LowType.Ptr(null)))
                    temps[inst.result.id] = m.call(ty, fn, listOf(value(inst.ptr)), "cow")
                }

                // 向量族：LLVM 指令对向量类型自动逐车道操作，无需专用 intrinsic。
                is LowVectorBin -> temps[inst.result.id] = vecBin(inst)

                is LowVectorCmp -> temps[inst.result.id] = vecCmp(inst)

                is LowVectorSelect -> temps[inst.result.id] =
                    m.select(value(inst.cond), value(inst.thenValue), value(inst.elseValue), "vsel")

                is LowVectorSplat -> {
                    val vecTy = lowType(inst.type)
                    temps[inst.result.id] = m.splatVector(value(inst.scalar), vecTy, inst.type.lanes, "vsplat")
                }

                is LowVectorExtract -> temps[inst.result.id] =
                    m.extractElement(value(inst.vector), inst.index, "vext")

                is LowVectorInsert -> temps[inst.result.id] =
                    m.insertElement(value(inst.vector), value(inst.scalar), inst.index, "vins")

                is LowVectorShuffle -> {
                    val mask = inst.mask.map { if (it < 0) -1L else it.toLong() }
                    temps[inst.result.id] = m.shuffleVector(
                        value(inst.left), value(inst.right), mask, "vshuf"
                    )
                }

                is LowVectorReduce -> temps[inst.result.id] = vecReduce(inst)

                is LowVectorCast -> temps[inst.result.id] = vecCast(inst)
            }
        }

        /** 单索引 gep:字段索引;base 指向 LowType.Result 等聚合。 */
        private fun emitGep(inst: LowGep) {
            // opaque 指针在 byteIndexed 下按 i8 字节寻址(Obj payload 的布局透明化访问);
            // 结构索引(structGep)必须有显式 pointee。
            val pointee = (typeOf(inst.base) as? LowType.Ptr)?.pointee
                ?: if (inst.byteIndexed) LowI8 else error("LowToLlvm: gep 基址没有 pointee")
            temps[inst.result.id] = if (inst.byteIndexed) {
                // 元素字节寻址(通用 GEP):索引按 pointee 元素大小缩放。
                m.gep(lowType(pointee), value(inst.base), inst.indices.map { value(it) })
            } else {
                val index = (inst.indices.single() as LowConstInt).value
                m.structGep(lowType(pointee), value(inst.base), index.toInt())
            }
        }

        /** 浮点操作数走 fcmp,整数走 icmp(按 LowType 分派,句柄只作转换)。 */
        private fun emitCmp(inst: LowCmp) {
            val lt = typeOf(inst.left)
            val pred = cmpPred(inst.pred, isFloat = lt is LowType.Float)
            temps[inst.result.id] =
                if (lt is LowType.Float) m.fcmp(pred, value(inst.left), value(inst.right), "cmp")
                else m.icmp(pred, value(inst.left), value(inst.right), "cmp")
        }

        private fun emitCast(inst: LowCast): Long {
            val from = value(inst.value)
            val to = lowType(inst.to)
            return when (inst.kind) {
                LowCastKind.Trunc -> m.trunc(from, to, "cast")
                LowCastKind.ZExt -> m.zext(from, to, "cast")
                LowCastKind.SExt -> m.sext(from, to, "cast")
                LowCastKind.BitCast -> m.bitcast(from, to, "cast")
                LowCastKind.PtrToInt -> m.ptrToInt(from, to, "cast")
                LowCastKind.IntToPtr -> m.intToPtr(from, to, "cast")
                LowCastKind.SIToFP -> m.siToFp(from, to, "cast")
                LowCastKind.UIToFP -> m.uiToFp(from, to, "cast")
                LowCastKind.FPToSI, LowCastKind.FPToUI -> emitSaturatingFpToInt(inst, from)
                LowCastKind.FpExt -> canonicalFloat(m.fpExt(from, to, "cast"), inst.to as LowType.Float)
                LowCastKind.FpTrunc -> canonicalFloat(m.fpTrunc(from, to, "cast"), inst.to as LowType.Float)
            }
        }

        /** 浮→整：向零截断、越界/Inf 饱和、NaN→0；所有整数宽度共用，不产生 poison。 */
        private fun emitSaturatingFpToInt(inst: LowCast, from: Long): Long {
            val source = typeOf(inst.value) as? LowType.Float
                ?: error("LowToLlvm: ${inst.kind} 的源类型不是浮点")
            val target = inst.to as? LowType.Int
                ?: error("LowToLlvm: ${inst.kind} 的目标类型不是整数")
            val unsigned = inst.kind == LowCastKind.FPToUI
            val sourceLlvm = lowType(source)
            val targetLlvm = lowType(target)
            val modulus = BigInteger.ONE.shiftLeft(target.width)
            val upper = BigInteger.ONE.shiftLeft(if (unsigned) target.width else target.width - 1)
            val min = if (unsigned) BigInteger.ZERO else upper.negate()
            val max = upper.subtract(BigInteger.ONE)

            fun intConst(value: BigInteger): Long = m.constIntBig(targetLlvm, value.mod(modulus))
            fun floatConst(value: BigInteger): Long = m.constFloat(
                sourceLlvm,
                IeeeValue.fromInteger(IeeeFormat.fromWidth(source.width), value),
            )

            val raw = if (unsigned) m.fpToUi(from, targetLlvm, "fp.raw") else m.fpToSi(from, targetLlvm, "fp.raw")
            // 排他上界 2^k 可避免把 INT_MAX 近似为浮点后的边界误判。
            val below = if (unsigned) {
                m.fcmp(LlvmPred.Folt, from, floatConst(BigInteger.ZERO), "fp.below")
            } else {
                m.fcmp(LlvmPred.Fole, from, floatConst(min), "fp.below")
            }
            val above = m.fcmp(LlvmPred.Foge, from, floatConst(upper), "fp.above")
            val low = m.select(below, intConst(min), raw, "fp.low")
            val clamped = m.select(above, intConst(max), low, "fp.high")
            val notNaN = m.fcmp(LlvmPred.Foeq, from, from, "fp.not.nan")
            // select 不传播未选臂的 poison：越界/Inf/NaN 时裸 fptosi/fptoui 的结果被屏蔽。
            return m.select(notNaN, clamped, intConst(BigInteger.ZERO), "fp.sat")
        }

        /** 间接调用:env 作 0 号实参(无 env 填 null),其余实参按 Low 类型后接。 */
        private fun emitCallIndirect(inst: LowCallIndirect) {
            val fnTy = m.typeFunction(
                inst.result?.let { lowType(it.type) } ?: m.void,
                listOf(m.ptr) + inst.args.map { lowType(typeOf(it)) },
            )
            val result = m.call(
                fnTy, value(inst.fn),
                listOf(inst.env?.let { value(it) } ?: m.constNull(m.ptr)) + inst.args.map { value(it) },
                "icall",
            )
            inst.result?.let { temps[it.id] = result }
        }

        /**
         * 裸系统调用的架构相关发射。x86_64 linux:号码在 rax,实参依序
         * rdi/rsi/rdx/r10/r8/r9;syscall 指令破坏 rcx/r11,内存效果保守声明。
         */
        private fun emitSyscall(inst: LowSyscall): Long {
            // 保险丝:Check(syscallCall)按目标架构点名拒绝,到此处即编译器事故。
            check(target.arch == Arch.Amd64 && m.triple.startsWith("x86_64")) {
                "syscall 内建当前只支持 amd64 目标(本模块目标: ${m.triple})"
            }
            val argRegs = listOf("{rdi}", "{rsi}", "{rdx}", "{r10}", "{r8}", "{r9}")
            val inputs = argRegs.take(inst.args.size - 1)
            val constraints = (listOf("={rax}", "{rax}") + inputs + listOf("~{rcx}", "~{r11}", "~{memory}"))
                .joinToString(",")
            val fnTy = m.typeFunction(m.i64, List(inst.args.size) { m.i64 })
            val asm = m.inlineAsm(fnTy, "syscall", constraints)
            return m.call(fnTy, asm, inst.args.map { value(it) }, "syscall")
        }

        /** 算术/格式转换的 NaN 结果统一为正 quiet-NaN，原始位字面量与 bitcast 不经此通道。 */
        private fun canonicalFloat(value: Long, type: LowType.Float): Long {
            val notNaN = m.fcmp(LlvmPred.Foeq, value, value, "f.not.nan")
            val canonical = m.constFloat(lowType(type), IeeeValue.quietNaN(IeeeFormat.fromWidth(type.width)))
            return m.select(notNaN, value, canonical, "f.canonical")
        }

        private fun intBin(inst: LowBin): Long {
            val l = value(inst.left)
            val r = value(inst.right)
            // 浮点操作数走浮点指令族（LowBinOp 不区分，按类型分派）。
            val isFloat = typeOf(inst.left) is LowType.Float
            if (isFloat) {
                val raw = when (inst.op) {
                    LowBinOp.Add -> m.fAdd(l, r, "bin")
                    LowBinOp.Sub -> m.fSub(l, r, "bin")
                    LowBinOp.Mul -> m.fMul(l, r, "bin")
                    LowBinOp.SDiv, LowBinOp.UDiv -> m.fDiv(l, r, "bin")
                    else -> error("LowToLlvm: 浮点不支持 ${inst.op}")
                }
                return canonicalFloat(raw, typeOf(inst.left) as LowType.Float)
            }
            return when (inst.op) {
                LowBinOp.Add -> m.intAdd(l, r, "bin")
                LowBinOp.Sub -> m.intSub(l, r, "bin")
                LowBinOp.Mul -> m.intMul(l, r, "bin")
                LowBinOp.SDiv -> m.intDiv(l, r, "bin")
                LowBinOp.UDiv -> m.intUDiv(l, r, "bin")
                LowBinOp.SRem -> m.intRem(l, r, "bin")
                LowBinOp.URem -> m.intURem(l, r, "bin")
                LowBinOp.Shl -> m.intShl(l, r, "bin")
                LowBinOp.LShr -> m.intLShr(l, r, "bin")
                LowBinOp.AShr -> m.intAShr(l, r, "bin")
                LowBinOp.And -> m.intAnd(l, r, "bin")
                LowBinOp.Or -> m.intOr(l, r, "bin")
                LowBinOp.Xor -> m.intXor(l, r, "bin")
                LowBinOp.FShl, LowBinOp.FShr -> {
                    // 循环移位:rotl = fshl(x, x, n) / rotr = fshr(x, x, n)。
                    // intrinsic 按结果类型宽度命名(llvm.fshl.i64 等),声明
                    // 即可用(LLVM codegen 内联——裸机/libc 通道零依赖)。
                    val tyRef = LLVMCore.LLVMTypeOf(l)
                    val width = LLVMCore.LLVMGetIntTypeWidth(tyRef)
                    val intrinsic = if (inst.op == LowBinOp.FShl) "llvm.fshl" else "llvm.fshr"
                    val fnTy = m.typeFunction(tyRef, listOf(tyRef, tyRef, tyRef))
                    val fn = rtFns.getOrPut("$intrinsic.i$width") { m.addFunction("$intrinsic.i$width", fnTy) to fnTy }.first
                    m.call(fnTy, fn, listOf(l, l, r))
                }
            }
        }

        /** 向量逐车道二元运算：LLVM 指令对向量自动逐元素操作，只需区分浮点/整数元素。 */
        private fun vecBin(inst: LowVectorBin): Long {
            val l = value(inst.left)
            val r = value(inst.right)
            val elemTy = inst.type.elem
            val isFloat = elemTy is LowType.Float
            val raw = if (isFloat) {
                when (inst.op) {
                    LowBinOp.Add -> m.fAdd(l, r, "vbin")
                    LowBinOp.Sub -> m.fSub(l, r, "vbin")
                    LowBinOp.Mul -> m.fMul(l, r, "vbin")
                    LowBinOp.SDiv, LowBinOp.UDiv -> m.fDiv(l, r, "vbin")
                    else -> error("LowToLlvm: 浮点向量不支持 ${inst.op}")
                }
            } else {
                when (inst.op) {
                    LowBinOp.Add -> m.intAdd(l, r, "vbin")
                    LowBinOp.Sub -> m.intSub(l, r, "vbin")
                    LowBinOp.Mul -> m.intMul(l, r, "vbin")
                    LowBinOp.SDiv -> m.intDiv(l, r, "vbin")
                    LowBinOp.UDiv -> m.intUDiv(l, r, "vbin")
                    LowBinOp.SRem -> m.intRem(l, r, "vbin")
                    LowBinOp.URem -> m.intURem(l, r, "vbin")
                    LowBinOp.Shl -> m.intShl(l, r, "vbin")
                    LowBinOp.LShr -> m.intLShr(l, r, "vbin")
                    LowBinOp.AShr -> m.intAShr(l, r, "vbin")
                    LowBinOp.And -> m.intAnd(l, r, "vbin")
                    LowBinOp.Or -> m.intOr(l, r, "vbin")
                    LowBinOp.Xor -> m.intXor(l, r, "vbin")
                    LowBinOp.FShl, LowBinOp.FShr -> {
                        val elem = inst.type.elem as? LowType.Int
                            ?: error("LowToLlvm: 向量循环移位要求整数元素")
                        val vecTy = LLVMCore.LLVMTypeOf(l)
                        val intrinsic = if (inst.op == LowBinOp.FShl) "llvm.fshl" else "llvm.fshr"
                        // intrinsic 按重载类型命名:标量 llvm.fshl.i32,向量 llvm.fshl.v4i32。
                        val suffix = "v${inst.type.lanes}i${elem.width}"
                        val fnTy = m.typeFunction(vecTy, listOf(vecTy, vecTy, vecTy))
                        val fn = rtFns.getOrPut("$intrinsic.$suffix") {
                            m.addFunction("$intrinsic.$suffix", fnTy) to fnTy
                        }.first
                        m.call(fnTy, fn, listOf(l, l, r))
                    }
                    else -> error("LowToLlvm: 整数向量不支持 ${inst.op}")
                }
            }
            return if (isFloat) canonicalFloat(raw, elemTy as LowType.Float) else raw
        }

        /** 向量逐车道比较：LLVM cmp 对向量自动逐元素操作。 */
        private fun vecCmp(inst: LowVectorCmp): Long {
            val l = value(inst.left)
            val r = value(inst.right)
            // inst.type 是结果掩码向量(i1),浮点判定必须看操作数元素类型。
            val elemTy = (inst.left.selfType as? LowType.Vector)?.elem
                ?: error("LowToLlvm: 向量比较的操作数缺少向量类型")
            val isFloat = elemTy is LowType.Float
            val pred = cmpPred(inst.pred, isFloat = isFloat)
            return if (isFloat) m.fcmp(pred, l, r, "vcmp")
            else m.icmp(pred, l, r, "vcmp")
        }

        /** 向量归约：按车道顺序提取并累加/累乘等。 */
        private fun vecReduce(inst: LowVectorReduce): Long {
            val vec = value(inst.vector)
            val vecTy = inst.vector.selfType
                ?: error("LowToLlvm: 向量归约的操作数缺少类型信息")
            val vectorTy = vecTy as? LowType.Vector
                ?: error("LowToLlvm: 向量归约的操作数不是向量类型")
            val elemTy = vectorTy.elem
            val lanes = vectorTy.lanes
            if (lanes == 0) error("LowToLlvm: 空向量归约")
            var acc = m.extractElement(vec, 0, "vred")
            val isFloat = elemTy is LowType.Float
            for (i in 1 until lanes) {
                val elem = m.extractElement(vec, i, "vred")
                acc = when (inst.kind) {
                    LowVectorReduceKind.Add -> if (isFloat) m.fAdd(acc, elem, "vred") else m.intAdd(acc, elem, "vred")
                    LowVectorReduceKind.Mul -> if (isFloat) m.fMul(acc, elem, "vred") else m.intMul(acc, elem, "vred")
                    LowVectorReduceKind.And -> m.intAnd(acc, elem, "vred")
                    LowVectorReduceKind.Or -> m.intOr(acc, elem, "vred")
                    LowVectorReduceKind.Xor -> m.intXor(acc, elem, "vred")
                    LowVectorReduceKind.Min, LowVectorReduceKind.Max -> {
                        val pred = if (inst.kind == LowVectorReduceKind.Min) {
                            if (isFloat) LlvmPred.Folt else LlvmPred.IntSlt
                        } else {
                            if (isFloat) LlvmPred.Fogt else LlvmPred.IntSgt
                        }
                        val cond = if (isFloat) m.fcmp(pred, elem, acc, "vred") else m.icmp(pred, elem, acc, "vred")
                        m.select(cond, elem, acc, "vred")
                    }
                }
            }
            return acc
        }

        /** 向量转型：元素类型变化时逐车道提取/转型/插回；位宽相同则直接 bitcast。 */
        private fun vecCast(inst: LowVectorCast): Long {
            val from = value(inst.value)
            val fromTy = inst.from
            val toTy = inst.to
            val fromElem = fromTy.elem
            val toElem = toTy.elem
            // 位宽相同且车道数相同：直接 bitcast
            if (fromElem.effectiveBits == toElem.effectiveBits && fromTy.lanes == toTy.lanes) {
                return m.bitcast(from, lowType(toTy), "vcast")
            }
            // 否则逐车道转型：extract → scalar cast → insert
            val resultTy = lowType(toTy)
            val undef = m.constNull(resultTy) // 用零初始化再插入(LLVM 无 undef 常量)
            var result = undef
            for (i in 0 until minOf(fromTy.lanes, toTy.lanes)) {
                val elem = m.extractElement(from, i, "vcast")
                val casted = when (inst.kind) {
                    LowCastKind.Trunc -> m.trunc(elem, lowType(toElem), "vcast")
                    LowCastKind.ZExt -> m.zext(elem, lowType(toElem), "vcast")
                    LowCastKind.SExt -> m.sext(elem, lowType(toElem), "vcast")
                    LowCastKind.BitCast -> m.bitcast(elem, lowType(toElem), "vcast")
                    LowCastKind.SIToFP -> m.siToFp(elem, lowType(toElem), "vcast")
                    LowCastKind.UIToFP -> m.uiToFp(elem, lowType(toElem), "vcast")
                    LowCastKind.FPToSI -> m.fpToSi(elem, lowType(toElem as LowType.Int), "vcast")
                    LowCastKind.FPToUI -> m.fpToUi(elem, lowType(toElem as LowType.Int), "vcast")
                    LowCastKind.FpExt -> canonicalFloat(m.fpExt(elem, lowType(toElem), "vcast"), toElem as LowType.Float)
                    LowCastKind.FpTrunc -> canonicalFloat(m.fpTrunc(elem, lowType(toElem), "vcast"), toElem as LowType.Float)
                    LowCastKind.PtrToInt, LowCastKind.IntToPtr -> error("LowToLlvm: 向量不支持 ${inst.kind}")
                    else -> error("LowToLlvm: 向量不支持 ${inst.kind}")
                }
                result = m.insertElement(result, casted, i, "vcast")
            }
            return result
        }

        private fun cmpPred(pred: LowCmpPred, isFloat: Boolean): Int = if (isFloat) {
            when (pred) {
                LowCmpPred.Eq -> LlvmPred.Foeq
                LowCmpPred.Ne -> LlvmPred.Fune
                LowCmpPred.Slt, LowCmpPred.Ult -> LlvmPred.Folt
                LowCmpPred.Sle, LowCmpPred.Ule -> LlvmPred.Fole
                LowCmpPred.Sgt, LowCmpPred.Ugt -> LlvmPred.Fogt
                LowCmpPred.Sge, LowCmpPred.Uge -> LlvmPred.Foge
            }
        } else {
            when (pred) {
                LowCmpPred.Eq -> LlvmPred.IntEq
                LowCmpPred.Ne -> LlvmPred.IntNe
                LowCmpPred.Slt -> LlvmPred.IntSlt
                LowCmpPred.Sle -> LlvmPred.IntSle
                LowCmpPred.Sgt -> LlvmPred.IntSgt
                LowCmpPred.Sge -> LlvmPred.IntSge
                LowCmpPred.Ult -> LlvmPred.IntUlt
                LowCmpPred.Ule -> LlvmPred.IntUle
                LowCmpPred.Ugt -> LlvmPred.IntUgt
                LowCmpPred.Uge -> LlvmPred.IntUge
            }
        }

        private fun calleeOf(callee: LowValue): Pair<Long, Long> = when (callee) {
            is LowFuncRef -> llvmFns[callee.name] ?: rtFunction(callee.name, callee.type)
            else -> error("LowToLlvm: 被调者必须是函数引用")
        }

        /** 整型值按目标宽度适配(扩展 zext / 截断 trunc;非整型或同宽透传)。i1(bool) 统一 zext。 */
        private fun adaptIntWidth(v: Long, valTy: LowType, targetTy: LowType, name: String): Long {
            if (targetTy !is LowType.Int || valTy !is LowType.Int) return v
            return when {
                targetTy.width == valTy.width -> v
                targetTy.width > valTy.width -> m.zext(v, lowType(targetTy), name)
                else -> m.trunc(v, lowType(targetTy), name)
            }
        }

        /** rt/ffi 调用的整型实参按签名宽度适配。 */
        private fun adaptArgs(sig: LowType.Func, args: List<LowValue>): List<Long> = args.mapIndexed { i, a ->
            val paramTy = sig.params.getOrNull(i) ?: return@mapIndexed value(a)
            adaptIntWidth(value(a), typeOf(a), paramTy, "arg")
        }

        /** env 捕获槽:统一 8 字节/槽(与 rt.c MIXED 槽同哲学,与指针宽度无关),
         *  按字节偏移寻址。i64 捕获在 32 位目标下也占整槽——槽宽取指针宽度
         *  会让 8 字节 store 溢入邻槽(ia32 实测闭包捕获错值)。 */
        private fun envSlot(env: LowValue, index: Int): Long =
            m.gep(m.i8, value(env), listOf(m.constInt(m.i64, index * 8L)), "env.slot")

        /**
         * env 槽的访问对齐:槽栅格只保证 min(8, 指针宽度) 的对齐——堆 env 来自 lm_calloc
         * (tlsf:64 位 8 字节、32 位 4 字节),栈 env 块同此。自然对齐更高的访问(64 位上的
         * i128,32 位上的 i64 / f64 / i128)显式降对齐,不让 LLVM 按类型的 ABI 对齐生成
         * 对齐敏感的访问;其余用类型默认对齐。
         */
        private fun envAlign(type: LowType): Int? {
            val guarantee = minOf(8, target.arch.pointerBytes)
            val natural = m.alignOf(lowType(type))
            return if (natural > guarantee) guarantee else null
        }

        private fun emitClosureCreate(inst: LowClosureCreate): Long {
            val size = m.constInt(m.i64, inst.envSlots * 8L)
            // env 分配与 rt.c 的释放(lm_free(c->env))同属 lm 分配面——
            // 跨分配器指针对(MPI 两边各管各的堆)是 UB。
            val calloc = rtFunction(
                "lm_calloc",
                LowType.Func(listOf(LowI64, LowI64), LowType.Ptr(null)),
            )
            val env = m.call(calloc.second, calloc.first, listOf(m.constInt(m.i64, 1), size), "env")
            inst.captures.forEach { cap ->
                val slot = m.gep(m.i8, env, listOf(m.constInt(m.i64, cap.slot * 8L)), "cap")
                m.store(value(cap.value), slot, envAlign(cap.type))
            }
            val newClosure = rtFunction(
                "rt_new_closure",
                LowType.Func(listOf(LowType.Ptr(null), LowType.Ptr(null), LowType.Ptr(null)), LowType.Ptr(null)),
            )
            val fn = value(inst.fn)
            val drop = inst.dropFn?.let { value(it) } ?: m.constNull(m.ptr)
            return m.call(
                newClosure.second, newClosure.first,
                listOf(fn, env, drop),
                "closure",
            )
        }

        // --------------------------------------------------------------- 终结符

        fun emitTerminator(term: LowTerminator, blocks: Map<String, Long>) {
            when (term) {
                is LowBr -> m.br(blocks.getValue(term.dest))
                is LowCondBr -> m.condBr(
                    value(term.cond), blocks.getValue(term.thenBlock), blocks.getValue(term.elseBlock)
                )

                is LowSwitch -> {
                    val sw = m.switch(value(term.value), blocks.getValue(term.default), term.cases.size)
                    for ((tag, lbl) in term.cases) {
                        m.addCase(sw, m.constInt(m.i32, tag), blocks.getValue(lbl))
                    }
                }

                is LowReturn -> {
                    val v = term.value
                    if (v == null || fn.ret == null) m.retVoid()
                    else m.ret(adaptReturn(v))
                }

                is LowUnreachable -> m.unreachable()
            }
        }

        private fun adaptReturn(v: LowValue): Long {
            val retTy = fn.ret ?: return value(v)
            return adaptIntWidth(value(v), typeOf(v), retTy, "ret")
        }
    }
}
