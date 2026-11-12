package lumos.low

import lumos.ast.low.*
import lumos.emit.LlvmModule
import lumos.emit.LlvmPred
import org.lwjgl.llvm.LLVMCore

/**
 * Low-level AST -> LLVM IR 的机械翻译。
 *
 * 只做翻译，不做语义决策：类型映射（`LowType.Ptr` 一律 opaque 指针）、指令与终结符直译、
 * 运行时函数按 `LowFuncRef` 携带的签名声明。约定：
 * - 所有用户级函数（含 lambda / adapter / drop）统一 `fn_` 前缀，由生成的 C `main` 包装调用；
 * - alloca 统一提升到 entry 块（循环内 alloca 不随迭代增长栈）；
 * - env 布局：每捕获槽 8 字节，`LowEnvLoad` / `LowEnvStore` 按字节偏移寻址；
 * - `LowGep` 的单索引即字段索引（作用于 `LowType.Result` 等聚合的地址）。
 */
class LowToLlvm(private val module: LowModule) {
    private val m = LlvmModule("lang_low")

    /** 用户级函数：Low 名 -> (LLVM 函数, LLVM 类型)。 */
    private val llvmFns = mutableMapOf<String, Pair<Long, Long>>()
    private val rtFns = mutableMapOf<String, Pair<Long, Long>>()
    private val globalValues = mutableMapOf<String, Long>()

    fun emit(): String = m.use { m ->
        emitGlobals()
        declareUserFunctions()
        // 宽整数打印函数先于函数体生成并登记，调用点经 rtFns 复用(避免同名重复声明)。
        generateBitsPrinters()
        for (fn in module.functions) emitFunction(fn)
        emitMainWrapper()
        val err = m.verify()
        if (err != null) error("LowToLlvm: LLVM IR 校验失败:\n$err\n\n${m.text()}")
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
            32 -> m.f32
            64 -> m.f64
            else -> error("LowToLlvm: 不支持的浮点宽度 ${t.width}")
        }

        is LowType.Ptr -> m.ptr // opaque；pointee 仅用于校验
        is LowType.Result -> m.structType(listOf(m.i32, lowType(t.ok), lowType(t.err)))
        is LowType.Func -> m.typeFunction(t.ret?.let { lowType(it) } ?: m.void, t.params.map { lowType(it) })
        is LowType.Struct -> m.structType(t.fields.map { lowType(it) }) // 仅作 pointee/校验用
        is LowType.Array -> m.arrayType(lowType(t.elem), t.size)
        is LowType.Vector -> error("LowToLlvm: 向量翻译未实现")
    }

    // --------------------------------------------------------------- preamble

    private fun emitGlobals() {
        for (g in module.globals) {
            when (val init = g.init) {
                is LowConstString -> globalValues[g.name] = m.addCstringGlobal(init.value, g.name)

                is LowConstInt -> {
                    val ty = lowType(g.type)
                    globalValues[g.name] = m.addGlobal(g.name, ty, m.constInt(ty, init.value))
                }

                null -> {
                    // 零初始化全局（如非局部退出的 pending 标记）。
                    val ty = lowType(g.type)
                    globalValues[g.name] = m.addGlobal(g.name, ty, m.constInt(ty, 0))
                }

                else -> error("LowToLlvm: 不支持的全局初始化 ${init::class.simpleName}")
            }
        }
    }

    private fun declareUserFunctions() {
        for (fn in module.functions) {
            val ty = m.typeFunction(fn.ret?.let { lowType(it) } ?: m.void, fn.params.map { lowType(it.type) })
            llvmFns[fn.name] = m.addFunction("fn_${fn.name}", ty) to ty
        }
    }

    /** 翻译中遇到的运行时函数按引用签名声明。 */
    private fun rtFunction(name: String, type: LowType.Func): Pair<Long, Long> = rtFns.getOrPut(name) {
        val ty = lowType(type)
        m.addFunction(name, ty) to ty
    }

    private fun emitMainWrapper() {
        val main = module.functions.firstOrNull { it.name == "main" } ?: return
        if (main.params.isNotEmpty() || main.ret != null && main.ret != LowI32) return
        val ty = m.typeFunction(m.i32, emptyList())
        val fn = m.addFunction("main", ty)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val (userFn, userTy) = llvmFns.getValue("main")
        val r = m.call(userTy, userFn, emptyList(), "rc")
        m.ret(r)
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
            is LowConstFloat -> if (lowType(v.type) == m.f64) m.constReal(v.value) else m.constReal(
                lowType(v.type), v.value
            )

            is LowConstNull -> m.constNull(lowType(v.type))
            is LowConstString -> error("LowToLlvm: 字符串常量只出现在全局初始化")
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

        fun typeOf(v: LowValue): LowType = when (v) {
            is LowTemp -> v.type
            is LowParamRef -> v.type
            is LowConstInt -> v.type
            is LowConstFloat -> v.type
            is LowConstNull -> v.type
            is LowFuncRef -> v.type
            is LowGlobalRef -> v.type
            is LowConstWide -> v.type
            is LowConstString -> LowType.Ptr(null)
            LowUnitValue -> LowI32
        }

        // --------------------------------------------------------------- 指令

        fun emitInst(inst: LowInst) {
            when (inst) {
                is LowAlloca -> temps[inst.result.id] = m.alloca(lowType(inst.type), inst.name ?: "")

                is LowLoad -> temps[inst.result.id] = m.load(lowType(inst.type), value(inst.ptr))

                is LowStore -> m.store(value(inst.value), value(inst.ptr))

                is LowGep -> emitGep(inst)

                is LowBin -> temps[inst.result.id] = intBin(inst)

                is LowCmp -> emitCmp(inst)

                is LowCast -> temps[inst.result.id] = emitCast(inst)

                is LowSelect -> temps[inst.result.id] =
                    m.select(value(inst.cond), value(inst.thenValue), value(inst.elseValue), "sel")

                is LowCall -> {
                    val (callee, fnTy) = calleeOf(inst.callee)
                    val lowSig = (inst.callee as LowFuncRef).type
                    val args = adaptArgs(lowSig, inst.args)
                    val result = m.call(fnTy, callee, args, "call")
                    inst.result?.let { temps[it.id] = result }
                }

                is LowCallIndirect -> emitCallIndirect(inst)

                is LowClosureCreate -> temps[inst.result.id] = emitClosureCreate(inst)

                is LowEnvLoad -> {
                    val slot = envSlot(inst.env, inst.index)
                    temps[inst.result.id] = m.load(lowType(inst.type), slot)
                }

                is LowEnvStore -> m.store(value(inst.value), envSlot(inst.env, inst.index))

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

                // 向量族尚未由 CoreToLow 产生。
                is LowVectorBin, is LowVectorCmp, is LowVectorSelect, is LowVectorSplat,
                is LowVectorExtract, is LowVectorInsert, is LowVectorShuffle,
                is LowVectorReduce, is LowVectorCast -> error(
                    "LowToLlvm: 向量翻译未实现"
                )
            }
        }

        /** 单索引 gep:字段索引;base 指向 LowType.Result 等聚合。 */
        private fun emitGep(inst: LowGep) {
            val pointee =
                (typeOf(inst.base) as? LowType.Ptr)?.pointee ?: error("LowToLlvm: gep 基址没有 pointee")
            val index = (inst.indices.single() as LowConstInt).value
            temps[inst.result.id] = m.structGep(lowType(pointee), value(inst.base), index.toInt())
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
                LowCastKind.SIToFP -> m.siToFp(from, to, "cast")
                LowCastKind.UIToFP -> m.uiToFp(from, to, "cast")
                LowCastKind.FPToSI -> m.fpToSi(from, to, "cast")
                LowCastKind.FPToUI -> m.fpToUi(from, to, "cast")
                LowCastKind.FpExt -> m.fpExt(from, to, "cast")
                LowCastKind.FpTrunc -> m.fpTrunc(from, to, "cast")
            }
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

        private fun intBin(inst: LowBin): Long {
            val l = value(inst.left)
            val r = value(inst.right)
            // 浮点操作数走浮点指令族（LowBinOp 不区分，按类型分派）。
            val isFloat = typeOf(inst.left) is LowType.Float
            if (isFloat) {
                return when (inst.op) {
                    LowBinOp.Add -> m.fAdd(l, r, "bin")
                    LowBinOp.Sub -> m.fSub(l, r, "bin")
                    LowBinOp.Mul -> m.fMul(l, r, "bin")
                    LowBinOp.SDiv, LowBinOp.UDiv -> m.fDiv(l, r, "bin")
                    else -> error("LowToLlvm: 浮点不支持 ${inst.op}")
                }
            }
            return when (inst.op) {
                LowBinOp.Add -> m.intAdd(l, r, "bin")
                LowBinOp.Sub -> m.intSub(l, r, "bin")
                LowBinOp.Mul -> m.intMul(l, r, "bin")
                LowBinOp.SDiv -> m.intDiv(l, r, "bin")
                LowBinOp.UDiv -> m.intUDiv(l, r, "bin")
                LowBinOp.SRem -> m.intRem(l, r, "bin")
                LowBinOp.URem -> m.intRem(l, r, "bin") // 语言暂无取模;URem 语义待其加入时接 LLVMBuildURem
                LowBinOp.Shl -> m.intShl(l, r, "bin")
                LowBinOp.LShr -> m.intLShr(l, r, "bin")
                LowBinOp.AShr -> m.intAShr(l, r, "bin")
                LowBinOp.And -> m.intAnd(l, r, "bin")
                LowBinOp.Or -> m.intOr(l, r, "bin")
                LowBinOp.Xor -> m.intXor(l, r, "bin")
            }
        }

        private fun cmpPred(pred: LowCmpPred, isFloat: Boolean): Int = if (isFloat) {
            when (pred) {
                LowCmpPred.Eq -> LlvmPred.Foeq
                LowCmpPred.Ne -> LlvmPred.Fone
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

        /** rt 调用的整型实参按签名宽度适配（i1 / i8 -> i32，i64 -> i32 截断）。 */
        private fun adaptArgs(sig: LowType.Func, args: List<LowValue>): List<Long> = args.mapIndexed { i, a ->
            val v = value(a)
            val paramTy = sig.params.getOrNull(i) ?: return@mapIndexed v
            val valTy = typeOf(a)
            when {
                paramTy == LowI32 && valTy == LowI1 -> m.zext(v, m.i32, "arg")
                paramTy == LowI32 && valTy == LowI8 -> m.zext(v, m.i32, "arg")
                paramTy == LowI32 && valTy == LowI64 -> m.trunc(v, m.i32, "arg")
                else -> v
            }
        }

        /** env 捕获槽：8 字节/槽，按字节偏移寻址。 */
        private fun envSlot(env: LowValue, index: Int): Long =
            m.gep(m.i8, value(env), listOf(m.constInt(m.i64, index * 8L)), "env.slot")

        private fun emitClosureCreate(inst: LowClosureCreate): Long {
            val size = m.constInt(m.i64, inst.captures.size * 8L)
            val calloc = rtFunction(
                "calloc",
                LowType.Func(listOf(LowI64, LowI64), LowType.Ptr(null)),
            )
            val env = m.call(calloc.second, calloc.first, listOf(m.constInt(m.i64, 1), size), "env")
            inst.captures.forEachIndexed { i, cap ->
                val slot = m.gep(m.i8, env, listOf(m.constInt(m.i64, i * 8L)), "cap")
                m.store(value(cap.value), slot)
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

        private fun adaptReturn(v: LowValue): Long = value(v)
    }
}
