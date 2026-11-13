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
class LowToLlvm(
    private val module: LowModule,
    private val skipSimpleRuntime: Boolean = false,
    private val builtinFfiFnNames: Set<String> = emptySet(),
    private val skipLibcDecl: Boolean = false,
) {
    private val m = LlvmModule("lang_low")

    /** 用户级函数：Low 名 -> (LLVM 函数, LLVM 类型)。 */
    private val llvmFns = mutableMapOf<String, Pair<Long, Long>>()
    private val rtFns = mutableMapOf<String, Pair<Long, Long>>()
    private val globalValues = mutableMapOf<String, Long>()

    /** libc 函数声明缓存：名 -> (LLVM 函数, LLVM 类型)。 */
    private val libcFns = mutableMapOf<String, Pair<Long, Long>>()

    fun emit(): String = m.use { m ->
        emitGlobals()
        // .lm 内嵌运行时编译时跳过 libc 声明，避免与主模块的 declareLibcFunctions() 重复。
        // libc 函数由主模块统一提供。
        if (!skipLibcDecl) declareLibcFunctions()
        declareUserFunctions()
        // 简易运行时：打印、浮点绝对值、C 字符串比较等，直接生成 IR 定义，不再依赖 rt.c。
        // .lm 内嵌运行时编译时跳过，避免与 .lm 中已实现的函数重复定义。
        if (!skipSimpleRuntime) generateSimpleRuntime()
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
            // ffi 外部函数名字直译 LLVM，不加 `fn_` 前缀；普通函数加 `fn_` 前缀。
            val llvmName = if (fn.isFfi) fn.name else "fn_${fn.name}"
            llvmFns[fn.name] = m.addFunction(llvmName, ty) to ty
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

    /** 声明 libc 函数：printf/puts/fwrite/putchar/strcmp/memcmp/strlen/malloc/free/memcpy/abort。 */
    private fun declareLibcFunctions() {
        // printf: i32 (i8*, ...) - 可变参数
        val printfTy = m.typeFunction(m.i32, listOf(m.ptr), vararg = true)
        libcFns["printf"] = m.addFunction("printf", printfTy) to printfTy

        // puts: i32 (i8*)
        val putsTy = m.typeFunction(m.i32, listOf(m.ptr))
        libcFns["puts"] = m.addFunction("puts", putsTy) to putsTy

        // fwrite: size_t (i8*, size_t, size_t, FILE*)
        val fwriteTy = m.typeFunction(m.i64, listOf(m.ptr, m.i64, m.i64, m.ptr))
        libcFns["fwrite"] = m.addFunction("fwrite", fwriteTy) to fwriteTy

        // putchar: i32 (i32)
        val putcharTy = m.typeFunction(m.i32, listOf(m.i32))
        libcFns["putchar"] = m.addFunction("putchar", putcharTy) to putcharTy

        // strcmp: i32 (i8*, i8*)
        val strcmpTy = m.typeFunction(m.i32, listOf(m.ptr, m.ptr))
        libcFns["strcmp"] = m.addFunction("strcmp", strcmpTy) to strcmpTy

        // memcmp: i32 (i8*, i8*, size_t)
        val memcmpTy = m.typeFunction(m.i32, listOf(m.ptr, m.ptr, m.i64))
        libcFns["memcmp"] = m.addFunction("memcmp", memcmpTy) to memcmpTy

        // strlen: size_t (i8*)
        val strlenTy = m.typeFunction(m.i64, listOf(m.ptr))
        libcFns["strlen"] = m.addFunction("strlen", strlenTy) to strlenTy

        // malloc: i8* (size_t)
        val mallocTy = m.typeFunction(m.ptr, listOf(m.i64))
        libcFns["malloc"] = m.addFunction("malloc", mallocTy) to mallocTy

        // free: void (i8*)
        val freeTy = m.typeFunction(m.void, listOf(m.ptr))
        libcFns["free"] = m.addFunction("free", freeTy) to freeTy

        // memcpy: i8* (i8*, i8*, size_t)
        val memcpyTy = m.typeFunction(m.ptr, listOf(m.ptr, m.ptr, m.i64))
        libcFns["memcpy"] = m.addFunction("memcpy", memcpyTy) to memcpyTy

        // abort: void ()
        val abortTy = m.typeFunction(m.void, emptyList())
        libcFns["abort"] = m.addFunction("abort", abortTy) to abortTy

        // stdout: FILE* - 外部全局变量（来自 libc）
        val stdoutTy = m.ptr
        val stdout = m.addGlobal("stdout", stdoutTy, null) // external global, no initializer
        LLVMCore.LLVMSetLinkage(stdout, LLVMCore.LLVMExternalLinkage)
        globalValues["stdout"] = stdout
    }

    /** 获取 libc 函数 (函数指针, 类型)。 */
    private fun libcFunction(name: String): Pair<Long, Long> = libcFns.getValue(name)

    /** 生成简易运行时函数的 IR 定义：打印系列、C 字符串比较、put_ascii。 */
    private fun generateSimpleRuntime() {
        // 1) rt_print_i32: void (i32)
        generatePrintInt("rt_print_i32", m.i32, "%d\n")

        // 2) rt_print_i64: void (i64)
        generatePrintInt("rt_print_i64", m.i64, "%lld\n")

        // 3) rt_print_f64: void (double)
        generatePrintFloat("rt_print_f64", m.f64)

        // 4) rt_print_bool: void (i32) - 0/1
        generatePrintBool("rt_print_bool")

        // 5) rt_print_char: void (i32 codepoint) - UTF-8 编码后写入
        generatePrintChar("rt_print_char")

        // 6) rt_print_str: void (Obj*) - payload 直接 fwrite
        generatePrintStr("rt_print_str")

        // 7) rt_print_cstr: void (i8*) - fputs - 已迁移到 resources/runtime/rt_print_cstr.lm

        // 8) rt_put_ascii: void (i32) - putchar
        generatePutAscii("rt_put_ascii")

        // 9) rt_fabs: double (double) - 已迁移到 resources/runtime/rt_fabs.lm

        // 10) rt_cstr_eq: i32 (i8*, i8*) - strcmp == 0
        generateCStrEq("rt_cstr_eq")

        // 11) rt_cstr_eq_str: i32 (i8*, Obj*) - strlen + memcmp
        generateCStrEqStr("rt_cstr_eq_str")
    }

    /** rt_print_i32 / rt_print_i64 通用生成。 */
    private fun generatePrintInt(name: String, intTy: Long, fmt: String) {
        val fnTy = m.typeFunction(m.void, listOf(intTy))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val fmtGlobal = m.addCstringGlobal(fmt, ".rt.fmt.${name}")
        val (printf, printfTy) = libcFunction("printf")
        m.call(printfTy, printf, listOf(fmtGlobal, param))
        m.retVoid()
    }

    /** rt_print_f64 生成。 */
    private fun generatePrintFloat(name: String, floatTy: Long) {
        val fnTy = m.typeFunction(m.void, listOf(floatTy))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val fmtGlobal = m.addCstringGlobal("%g\n", ".rt.fmt.f64")
        val (printf, printfTy) = libcFunction("printf")
        m.call(printfTy, printf, listOf(fmtGlobal, param))
        m.retVoid()
    }

    /** rt_print_bool 生成。 */
    private fun generatePrintBool(name: String) {
        val fnTy = m.typeFunction(m.void, listOf(m.i32))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        val thenB = m.appendBlock(fn, "then")
        val elseB = m.appendBlock(fn, "else")
        val cont = m.appendBlock(fn, "cont")
        m.positionAtEnd(entry)
        val cond = m.icmp(LlvmPred.IntNe, param, m.constInt(m.i32, 0), "cond")
        m.condBr(cond, thenB, elseB)
        m.positionAtEnd(thenB)
        val (puts, putsTy) = libcFunction("puts")
        val trueStr = m.addCstringGlobal("1", ".rt.str.true")
        m.call(putsTy, puts, listOf(trueStr))
        m.br(cont)
        m.positionAtEnd(elseB)
        val falseStr = m.addCstringGlobal("0", ".rt.str.false")
        m.call(putsTy, puts, listOf(falseStr))
        m.br(cont)
        m.positionAtEnd(cont)
        m.retVoid()
    }

    /** rt_print_char: codepoint -> UTF-8 编码 -> putchar 序列 + putchar('\n')。 */
    private fun generatePrintChar(name: String) {
        val fnTy = m.typeFunction(m.void, listOf(m.i32))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)

        val (putchar, putcharTy) = libcFunction("putchar")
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

        // 1 字节: putchar(cp); putchar('\n')
        m.positionAtEnd(enc1)
        m.call(putcharTy, putchar, listOf(cp))
        m.call(putcharTy, putchar, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        // cp < 0x800 -> 2 字节
        m.positionAtEnd(check2)
        m.condBr(lt800, enc2, check3)

        // 2 字节: 0xC0 | (cp >> 6), 0x80 | (cp & 0x3F)
        m.positionAtEnd(enc2)
        val b1_2 = m.intOr(m.constInt(m.i32, 0xC0), m.intLShr(cp, m.constInt(m.i32, 6)), "b1_2")
        val b2_2 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(cp, m.constInt(m.i32, 0x3F)), "b2_2")
        m.call(putcharTy, putchar, listOf(b1_2))
        m.call(putcharTy, putchar, listOf(b2_2))
        m.call(putcharTy, putchar, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        // cp < 0x10000 -> 3 字节
        m.positionAtEnd(check3)
        m.condBr(lt10000, enc3, enc4)

        // 3 字节: 0xE0 | (cp >> 12), 0x80 | ((cp >> 6) & 0x3F), 0x80 | (cp & 0x3F)
        m.positionAtEnd(enc3)
        val b1_3 = m.intOr(m.constInt(m.i32, 0xE0), m.intLShr(cp, m.constInt(m.i32, 12)), "b1_3")
        val b2_3 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(m.intLShr(cp, m.constInt(m.i32, 6)), m.constInt(m.i32, 0x3F)), "b2_3")
        val b3_3 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(cp, m.constInt(m.i32, 0x3F)), "b3_3")
        m.call(putcharTy, putchar, listOf(b1_3))
        m.call(putcharTy, putchar, listOf(b2_3))
        m.call(putcharTy, putchar, listOf(b3_3))
        m.call(putcharTy, putchar, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        // 4 字节: 0xF0 | (cp >> 18), 0x80 | ((cp >> 12) & 0x3F), 0x80 | ((cp >> 6) & 0x3F), 0x80 | (cp & 0x3F)
        m.positionAtEnd(enc4)
        val b1_4 = m.intOr(m.constInt(m.i32, 0xF0), m.intLShr(cp, m.constInt(m.i32, 18)), "b1_4")
        val b2_4 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(m.intLShr(cp, m.constInt(m.i32, 12)), m.constInt(m.i32, 0x3F)), "b2_4")
        val b3_4 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(m.intLShr(cp, m.constInt(m.i32, 6)), m.constInt(m.i32, 0x3F)), "b3_4")
        val b4_4 = m.intOr(m.constInt(m.i32, 0x80), m.intAnd(cp, m.constInt(m.i32, 0x3F)), "b4_4")
        m.call(putcharTy, putchar, listOf(b1_4))
        m.call(putcharTy, putchar, listOf(b2_4))
        m.call(putcharTy, putchar, listOf(b3_4))
        m.call(putcharTy, putchar, listOf(b4_4))
        m.call(putcharTy, putchar, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        m.positionAtEnd(cont)
        m.retVoid()
    }

    /** rt_print_str: Obj* -> fwrite(payload, 1, size, stdout) + putchar('\n')。 */
    private fun generatePrintStr(name: String) {
        val objPtr = m.ptr
        val fnTy = m.typeFunction(m.void, listOf(objPtr))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val obj = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        val nullCheck = m.appendBlock(fn, "nullcheck")
        val cont = m.appendBlock(fn, "cont")
        m.positionAtEnd(entry)
        val isNull = m.icmp(LlvmPred.IntEq, obj, m.constNull(objPtr), "isnull")
        m.condBr(isNull, cont, nullCheck)

        m.positionAtEnd(nullCheck)
        // Obj 布局: { i32 rc, i32 type_id, i32 payload_size, i32 flags, [0 x i8] payload }
        val payloadSizePtr = m.gep(m.i8, obj, listOf(m.constInt(m.i64, 8)), "payload_size_ptr")
        val payloadSize = m.load(m.i32, payloadSizePtr, "payload_size")
        val payloadSize64 = m.zext(payloadSize, m.i64, "sz64")
        val payloadPtr = m.gep(m.i8, obj, listOf(m.constInt(m.i64, 16)), "payload_ptr")
        val (fwrite, fwriteTy) = libcFunction("fwrite")
        // stdout 是外部全局变量，需先 load 获取 FILE*
        val stdoutGlobal = globalValues.getValue("stdout")
        val stdout = m.load(m.ptr, stdoutGlobal, "stdout")
        m.call(fwriteTy, fwrite, listOf(payloadPtr, m.constInt(m.i64, 1), payloadSize64, stdout))
        val (putchar, putcharTy) = libcFunction("putchar")
        m.call(putcharTy, putchar, listOf(m.constInt(m.i32, 10)))
        m.br(cont)

        m.positionAtEnd(cont)
        m.retVoid()
    }

    /** rt_print_cstr: i8* -> fputs + putchar('\n')。 */
    private fun generatePrintCStr(name: String) {
        val fnTy = m.typeFunction(m.void, listOf(m.ptr))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val cstr = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val (fputs, fputsTy) = libcFunction("puts") // 用 puts 替代 fputs+putchar('\n')
        m.call(fputsTy, fputs, listOf(cstr))
        m.retVoid()
    }

    /** rt_put_ascii: i32 -> putchar。 */
    private fun generatePutAscii(name: String) {
        val fnTy = m.typeFunction(m.void, listOf(m.i32))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val (putchar, putcharTy) = libcFunction("putchar")
        m.call(putcharTy, putchar, listOf(param))
        m.retVoid()
    }

    /** rt_fabs: double -> 手动实现 fabs (x < 0 ? -x : x)。 */
    private fun generateFabs(name: String) {
        val fnTy = m.typeFunction(m.f64, listOf(m.f64))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val param = LLVMCore.LLVMGetFirstParam(fn)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val zero = m.constReal(m.f64, 0.0)
        val cond = m.fcmp(LlvmPred.Folt, param, zero, "cond")
        val neg = m.fSub(zero, param, "neg")
        val result = m.select(cond, neg, param, "result")
        m.ret(result)
    }

    /** rt_cstr_eq: i8*, i8* -> strcmp == 0 ? 1 : 0。 */
    private fun generateCStrEq(name: String) {
        val fnTy = m.typeFunction(m.i32, listOf(m.ptr, m.ptr))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val a = LLVMCore.LLVMGetFirstParam(fn)
        val b = LLVMCore.LLVMGetParam(fn, 1)
        val entry = m.appendBlock(fn, "entry")
        m.positionAtEnd(entry)
        val (strcmp, strcmpTy) = libcFunction("strcmp")
        val cmp = m.call(strcmpTy, strcmp, listOf(a, b), "cmp")
        val isEq = m.icmp(LlvmPred.IntEq, cmp, m.constInt(m.i32, 0), "iseq")
        val one = m.constInt(m.i32, 1)
        val zero = m.constInt(m.i32, 0)
        val result = m.select(isEq, one, zero, "result")
        m.ret(result)
    }

    /** rt_cstr_eq_str: i8*, Obj* -> strlen(a) == payload_size && memcmp == 0。 */
    private fun generateCStrEqStr(name: String) {
        val fnTy = m.typeFunction(m.i32, listOf(m.ptr, m.ptr))
        val fn = m.addFunction(name, fnTy)
        rtFns[name] = fn to fnTy
        val cstr = LLVMCore.LLVMGetFirstParam(fn)
        val obj = LLVMCore.LLVMGetParam(fn, 1)
        val entry = m.appendBlock(fn, "entry")
        val cmpLen = m.appendBlock(fn, "cmplen")
        val cmpMem = m.appendBlock(fn, "cmpmem")
        val retTrue = m.appendBlock(fn, "rettrue")
        val retFalse = m.appendBlock(fn, "retfalse")
        m.positionAtEnd(entry)
        // null check
        val objPtrTy = m.ptr
        val objNull = m.icmp(LlvmPred.IntEq, obj, m.constNull(objPtrTy), "objnull")
        m.condBr(objNull, retFalse, cmpLen)

        m.positionAtEnd(cmpLen)
        // strlen(cstr)
        val (strlen, strlenTy) = libcFunction("strlen")
        val cstrLen = m.call(strlenTy, strlen, listOf(cstr), "cstrlen")
        // obj payload_size - 字节偏移 8
        val payloadSizePtr = m.gep(m.i8, obj, listOf(m.constInt(m.i64, 8)), "payload_size_ptr")
        val payloadSize = m.load(m.i32, payloadSizePtr, "payload_size")
        val payloadSize64 = m.zext(payloadSize, m.i64, "sz64")
        val lenEq = m.icmp(LlvmPred.IntEq, cstrLen, payloadSize64, "leneq")
        m.condBr(lenEq, cmpMem, retFalse)

        m.positionAtEnd(cmpMem)
        // payload - 字节偏移 16
        val payloadPtr = m.gep(m.i8, obj, listOf(m.constInt(m.i64, 16)), "payload_ptr")
        val (memcmp, memcmpTy) = libcFunction("memcmp")
        val cmp = m.call(memcmpTy, memcmp, listOf(cstr, payloadPtr, payloadSize64), "cmp")
        val memEq = m.icmp(LlvmPred.IntEq, cmp, m.constInt(m.i32, 0), "memeq")
        m.condBr(memEq, retTrue, retFalse)

        m.positionAtEnd(retTrue)
        m.ret(m.constInt(m.i32, 1))
        m.positionAtEnd(retFalse)
        m.ret(m.constInt(m.i32, 0))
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
                LowCastKind.PtrToInt -> m.ptrToInt(from, to, "cast")
                LowCastKind.IntToPtr -> m.intToPtr(from, to, "cast")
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

        /** rt/ffi 调用的整型实参按签名宽度适配（扩展用 zext，截断用 trunc）。i1(bool) 统一 zext。 */
        private fun adaptArgs(sig: LowType.Func, args: List<LowValue>): List<Long> = args.mapIndexed { i, a ->
            val v = value(a)
            val paramTy = sig.params.getOrNull(i) ?: return@mapIndexed v
            val valTy = typeOf(a)
            when {
                paramTy is LowType.Int && valTy is LowType.Int -> {
                    val pw = paramTy.width
                    val vw = valTy.width
                    when {
                        pw == vw -> v
                        pw > vw -> m.zext(v, lowType(paramTy), "arg")
                        else -> m.trunc(v, lowType(paramTy), "arg")
                    }
                }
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

        private fun adaptReturn(v: LowValue): Long {
            val result = value(v)
            val retTy = fn.ret ?: return result
            val valTy = typeOf(v)
            return when {
                retTy is LowType.Int && valTy is LowType.Int -> {
                    val rw = retTy.width
                    val vw = valTy.width
                    when {
                        rw == vw -> result
                        rw > vw -> m.zext(result, lowType(retTy), "ret")
                        else -> m.trunc(result, lowType(retTy), "ret")
                    }
                }
                else -> result
            }
        }
    }
}
