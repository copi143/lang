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

    /** 生成简易运行时函数的 IR 定义：打印系列。
     * 按模块实际引用按需生成（与 generateBitsPrinters 同纪律）——未用到的
     * 打印包装不进入模块，也不会把 lm_print_f64→Ryu 链带进产物。
     * rt_put_ascii / rt_print_bool / rt_fabs 已迁移到 .lm，不在此处生成。 */
    private fun generateSimpleRuntime() {
        val called = module.functions.asSequence()
            .flatMap { it.blocks.asSequence() }
            .flatMap { it.instructions.asSequence() }
            .filterIsInstance<LowCall>()
            .mapNotNull { (it.callee as? LowFuncRef)?.name }
            .toSet()

        // 1) rt_print_i32: void (i32) - sext 后 lm_print_i64
        if ("rt_print_i32" in called) generatePrintViaLm("rt_print_i32", m.i32, "lm_print_i64")

        // 2) rt_print_i64: void (i64) - lm_print_i64
        if ("rt_print_i64" in called) generatePrintViaLm("rt_print_i64", m.i64, "lm_print_i64")

        // 3) rt_print_f64: void (double) - lm_print_f64(%g 兼容,默认精度 6)
        if ("rt_print_f64" in called) generatePrintViaLm("rt_print_f64", m.f64, "lm_print_f64")

        // 5) rt_print_char: void (i32 codepoint) - UTF-8 编码后写入
        if ("rt_print_char" in called) generatePrintChar("rt_print_char")

        // 6) rt_print_str: void (Obj*) - 空指针 lm_panic("null obj");否则 lm_write(1, payload, size) + lm_putc('\n')
        if ("rt_print_str" in called) generatePrintStr("rt_print_str")
    }

    /** rt_print_i32/i64/f64:参数(i32 先 sext)转发 lm_print_* 原语(rt 运行时 C 侧,
     *  linux+syscall 裸 write,无 stdio 中介);声明经 rtFns 复用。 */
    private fun generatePrintViaLm(name: String, argTy: Long, callee: String) {
        val fnTy = m.typeFunction(m.void, listOf(argTy))
        val fn = m.addFunction(name, fnTy)
        m.markFunctionSectioned(fn, name)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val calleeArgTy = if (callee == "lm_print_f64") m.f64 else m.i64
        val calleeTy = m.typeFunction(m.void, listOf(calleeArgTy))
        val calleeFn = rtFns.getOrPut(callee) { m.addFunction(callee, calleeTy) to calleeTy }
        val arg = if (argTy == m.i32) m.sext(param, m.i64, "widen") else param
        m.call(calleeTy, calleeFn.first, listOf(arg))
        m.retVoid()
    }

    /** rt_print_char: codepoint -> UTF-8 编码 -> lm_putc 序列 + lm_putc('\n')。 */
    private fun generatePrintChar(name: String) {
        val fnTy = m.typeFunction(m.void, listOf(m.i32))
        val fn = m.addFunction(name, fnTy)
        m.markFunctionSectioned(fn, name)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)

        val putcTy = m.typeFunction(m.void, listOf(m.i32))
        val putc = rtFns.getOrPut("lm_putc") { m.addFunction("lm_putc", putcTy) to putcTy }.first
        val cp = param

        // UTF-8 编码逻辑：
        // cp < 0x80: 1 字节
        // cp < 0x800: 2 字节
        // cp < 0x10000: 3 字节
        // else: 4 字节

        val lt128 = m.icmp(LlvmPred.IntUlt, cp, m.constInt(m.i32, 0x80), "lt128")
        val lt800 = m.icmp(LlvmPred.IntUlt, cp, m.constInt(m.i32, 0x800), "lt800")
        val lt10000 = m.icmp(LlvmPred.IntUlt, cp, m.constInt(m.i32, 0x10000), "lt10000")

        val enc1 = m.appendBlock(fn, "enc1")
        val check2 = m.appendBlock(fn, "check2")
        val enc2 = m.appendBlock(fn, "enc2")
        val check3 = m.appendBlock(fn, "check3")
        val enc3 = m.appendBlock(fn, "enc3")
        val enc4 = m.appendBlock(fn, "enc4")
        val cont = m.appendBlock(fn, "cont")

        // cp < 128 -> 1 字节
        m.condBr(lt128, enc1, check2)

        // 1 字节: lm_putc(cp); lm_putc('\n')
        m.positionAtEnd(enc1)
        m.call(putcTy, putc, listOf(cp))
        m.call(putcTy, putc, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        // cp < 0x800 -> 2 字节
        m.positionAtEnd(check2)
        m.condBr(lt800, enc2, check3)

        // 2 字节: 0xC0 | (cp >> 6), 0x80 | (cp & 0x3F)
        m.positionAtEnd(enc2)
        val b1_2 = m.intOr(m.constInt(m.i32, 0xC0), m.intLShr(cp, m.constInt(m.i32, 6)), "b1_2")
        val b2_2 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(cp, m.constInt(m.i32, 0x3F)), "b2_2")
        m.call(putcTy, putc, listOf(b1_2))
        m.call(putcTy, putc, listOf(b2_2))
        m.call(putcTy, putc, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        // cp < 0x10000 -> 3 字节
        m.positionAtEnd(check3)
        m.condBr(lt10000, enc3, enc4)

        // 3 字节: 0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 0x3F), 0x80 | (cp & 0x3F)
        m.positionAtEnd(enc3)
        val b1_3 = m.intOr(m.constInt(m.i32, 0xE0), m.intLShr(cp, m.constInt(m.i32, 12)), "b1_3")
        val b2_3 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(m.intLShr(cp, m.constInt(m.i32, 6)), m.constInt(m.i32, 0x3F)), "b2_3")
        val b3_3 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(cp, m.constInt(m.i32, 0x3F)), "b3_3")
        m.call(putcTy, putc, listOf(b1_3))
        m.call(putcTy, putc, listOf(b2_3))
        m.call(putcTy, putc, listOf(b3_3))
        m.call(putcTy, putc, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        // 4 字节: 0xF0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3F), 0x80 | ((cp >> 6) & 0x3F), 0x80 | (cp & 0x3F)
        m.positionAtEnd(enc4)
        val b1_4 = m.intOr(m.constInt(m.i32, 0xF0), m.intLShr(cp, m.constInt(m.i32, 18)), "b1_4")
        val b2_4 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(m.intLShr(cp, m.constInt(m.i32, 12)), m.constInt(m.i32, 0x3F)), "b2_4")
        val b3_4 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(m.intLShr(cp, m.constInt(m.i32, 6)), m.constInt(m.i32, 0x3F)), "b3_4")
        val b4_4 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(cp, m.constInt(m.i32, 0x3F)), "b4_4")
        m.call(putcTy, putc, listOf(b1_4))
        m.call(putcTy, putc, listOf(b2_4))
        m.call(putcTy, putc, listOf(b3_4))
        m.call(putcTy, putc, listOf(b4_4))
        m.call(putcTy, putc, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        m.positionAtEnd(cont)
        m.retVoid()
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
