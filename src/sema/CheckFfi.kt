package lumos.sema

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import kotlin.collections.*

/**
 * FFI 域检查（从 CheckDecl 迁出）：ffi struct 字段/视图的 C 可表示性、
 * ffi 函数签名的参数/返回域、内置运行时源的豁免判定。
 * 注册期的调用点见 CheckDecl.registerDecls / checkDecls。类壳见 Check.kt。
 */
/** 内置运行时源文件(rt_*.lm)：它们声明运行时外部符号(如 rt_put_ascii.lm 声明 lm_putc)
 *  是常态，豁免保留名检查；用户源文件的同类声明仍被点名。declFiles 存绝对路径，取末段判断。 */
internal fun isBuiltinRuntimeSource(file: String?): Boolean {
    if (file == null) return false
    val name = file.substringAfterLast('/')
    return name.startsWith("rt_") && name.endsWith(".lm")
}

/** ffi struct 字段域：C 可表示类型——恰为 8/16/32/64 位的整数、f32/f64、bool(_Bool)、
 *  嵌套 ffi struct、可生成隐式视图的普通 struct。char/string/name/数组/变体等托管或
 *  无 C 对应的类型不可用。 */
internal fun Check.ffiFieldOk(t: SemaType, span: Span): Boolean = when {
    t is SemaType.Bits && t.arith != NumArith.Float && t.width in FFI_C_INT_WIDTHS -> true
    t is SemaType.Bits && t.arith == NumArith.Float -> true // f32/f64
    t == SemaType.Bool -> true
    t is SemaType.FfiStruct -> true
    t is SemaType.Struct && ffiViewOk(t.name) -> true
    t is SemaType.Opaque -> true // 不透明外部类型:C 视图里是指针
    else -> {
        diagnostics.error(
            Category.Unimplemented, span,
            "ffi struct 字段须为 C 可表示类型(8/16/32/64 位整数、f32/f64、bool、指针、嵌套 struct)：$t",
        )
        false
    }
}

/** 普通 struct 的隐式 ffi 视图可用性：全部字段可 C 表示(递归)。无对象字段是前提
 *  (对象字段进入 rc 世界,不可埋入 C 内存)。 */
internal fun Check.ffiViewOk(name: String): Boolean {
    ffiViewCache[name]?.let { return it }
    if (name in ffiViewInProgress) return false
    ffiViewInProgress += name
    try {
        val sym = structs[name] ?: return false.also { ffiViewCache[name] = false }
        val ok = sym.fields.all { f ->
            val t = f.sema ?: return@all false
            when {
                t is SemaType.Bits && t.arith != NumArith.Float && t.width in FFI_C_INT_WIDTHS -> true
                t is SemaType.Bits -> true // f32/f64
                t == SemaType.Bool -> true
                t is SemaType.FfiStruct -> true
                t is SemaType.Struct -> ffiViewOk(t.name)
                t is SemaType.Opaque -> true // C 视图里是指针
                else -> false
            }
        }
        ffiViewCache[name] = ok
        return ok
    } finally {
        ffiViewInProgress -= name
    }
}

/** ffi struct 的嵌套普通 struct 字段视图校验（checkDecls 时所有 struct 字段已解析）。 */
internal fun Check.validateFfiStructViews(decl: FfiStructDecl) {
    for (f in decl.fields) {
        val t = f.sema ?: continue
        if (t is SemaType.Struct && !ffiViewOk(t.name)) {
            diagnostics.error(
                Category.Unimplemented, f.span,
                "ffi struct ${decl.name} 字段 ${f.name} 引用的 struct ${t.name} 无法生成 C 视图：${ffiViewBlocker(t.name) ?: "字段不可用 C 表示"}",
            )
        }
    }
}

/** 视图不可生成的首个阻塞字段（诊断定位用）。 */
internal fun Check.ffiViewBlocker(name: String): String? {
    val sym = structs[name] ?: return null
    for (f in sym.fields) {
        val t = f.sema ?: continue
        val ok = when {
            t is SemaType.Bits && t.arith != NumArith.Float && t.width in FFI_C_INT_WIDTHS -> true
            t is SemaType.Bits -> true
            t == SemaType.Bool -> true
            t is SemaType.FfiStruct -> true
            t is SemaType.Struct -> ffiViewOk(t.name)
            else -> false
        }
        if (!ok) return "字段 ${f.name} 类型 $t 不可用 C 表示"
    }
    return null
}

/** C 标量宽度域。 */
internal val FFI_C_INT_WIDTHS = setOf(8, 16, 32, 64)

/** ffi 函数名的 C 标识符域(名字直译为 C 符号,链接期不做任何转义)。 */
internal val C_IDENT_REGEX = Regex("[A-Za-z_][A-Za-z0-9_]*")

/** 类型树的任意位置是否含 Volatile 或 Atomic 实际访问视图。 */
internal fun containsVolatileType(ty: SemaType): Boolean = when (ty) {
    is SemaType.Ptr -> ty.atomic || ty.volatile || containsVolatileType(ty.elem)
    is SemaType.Addr -> containsVolatileType(ty.elem)
    is SemaType.Array -> containsVolatileType(ty.elem)
    is SemaType.Map -> containsVolatileType(ty.key) || containsVolatileType(ty.value)
    is SemaType.Mut -> containsVolatileType(ty.elem)
    is SemaType.Or -> containsVolatileType(ty.ok) || containsVolatileType(ty.err)
    is SemaType.Fun -> ty.params.any(::containsVolatileType) || containsVolatileType(ty.ret)
    else -> false
}

/** 检查类型是否可用于 FFI 参数/返回值：支持整数(i1~i64/u1~u64)、浮点(f32/f64)、bool、Unit(作为返回值)、指针(&T 安全 / *T 原始)。ffi 返回不能是 &T，只能是 *T 或标量。 */
/** 类型在 C ABI 域外的原因(FFI 参数/返回值);可用返回 null。 */
internal fun cAbiProblem(ty: SemaType, isReturn: Boolean = false): String? {
    if (containsVolatileType(ty)) {
        return "Volatile[T]/Atomic[T] 是语言内实际访问视图，暂不作为 FFI 签名类型"
    }
    return when (ty) {
        SemaType.Unit, SemaType.Error -> null
        is SemaType.Bits -> if (ty.width <= 64) null else "ffi 不支持位宽超过 64 位的整数类型：i${ty.width}/u${ty.width}"
        // string 参数/返回放开:ABI 即 Obj*(与 struct 视图同级的指针形态)——
        // 接收方须是 rt 感知的(.lm 内嵌运行时或 rt.c),任意 libc 函数不认识它。
        // 普通 struct 走隐式视图(字段在 checkDecls 解析后校验);不透明外部类型是指针;Addr 是裸地址。
        SemaType.Bool, SemaType.Str, is SemaType.FfiStruct, is SemaType.Struct, is SemaType.Opaque, is SemaType.Addr -> null
        is SemaType.Ptr -> when {
            // 动态界视图 &[T, n]:界由签名内长度参数承载,ABI 是瘦指针,返回位合法。
            ty.elem is SemaType.Array && (ty.elem as SemaType.Array).dynBound != null -> null
            isReturn -> "ffi 返回不能是 &T，请改用 *T 或动态界视图 &[T, n]"
            else -> null
        }
        else -> "ffi 暂不支持类型：$ty"
    }
}

/** 检查类型是否可用于 FFI 参数/返回值：支持整数(i1~i64/u1~u64)、浮点(f32/f64)、bool、Unit(作为返回值)、指针
 *  (&T 安全 / *T 原始)、string、struct(隐式视图)、不透明外部类型。C ABI 域外的类型点名。 */
internal fun Check.ffiTypeOk(ty: SemaType, span: Span, isReturn: Boolean = false): Boolean {
    val problem = cAbiProblem(ty, isReturn) ?: return true
    diagnostics.error(Category.Unimplemented, span, problem)
    return false
}

/**
 * ffi 声明签名位的类型域核对,按目标后端分派:
 * - `Volatile[T]`/`Atomic[T]` 是语言内的实际访问视图,与后端无关,一律不进 ffi 签名;
 * - JVM 后端:其余类型不在注册期核对——带绑定注解的声明在 jvmBindingOf 按绑定逐项核对,没有绑定的
 *   声明由 JVM 后端点名拒绝(那里的消息指路怎么写绑定);
 * - 原生后端:按 C ABI 核对;声明带 JVM 绑定而类型在 C ABI 域外时,指明这个签名只能用于 JVM 绑定。
 */
internal fun Check.ffiTypeOkFor(decl: FunDecl, ty: SemaType, span: Span, isReturn: Boolean = false): Boolean {
    if (containsVolatileType(ty)) {
        diagnostics.error(Category.Unimplemented, span, "Volatile[T]/Atomic[T] 是语言内实际访问视图，暂不作为 FFI 签名类型")
        return false
    }
    if (backend == lumos.shared.target.Backend.Jvm) return true
    val problem = cAbiProblem(ty, isReturn) ?: return true
    if (decl.annotations.any { it.name in JVM_BINDING_ANNOTATIONS }) {
        diagnostics.error(
            Category.Type, span,
            "带 JVM 绑定的 ffi 声明在原生上仍是一个 C 符号声明,签名要过 C ABI 的域($problem);" +
                "只用 JVM 绑定的声明只能拿给 JVM 后端编译(--emit-jvm)",
        )
    } else {
        diagnostics.error(Category.Unimplemented, span, problem)
    }
    return false
}

/**
 * ffi 声明的参数不能用 inout:ffi 按 C ABI 传值,inout 的「槽地址」ABI 是本地函数的约定。
 * 此前 Check 放行,调用点却照 inout 实参规则传槽地址:整数参数与 ffi 签名类型不一致
 * (LowCheck 内部错误),指针参数两边恰好都是 ptr——把槽地址(Obj**)静默传给 C
 * (`atoi(inout s: string)` 对 "12" 返回 0)。带体与无体声明同一规则;需要 C 侧写回
 * 调用方变量时用指针类型 &T / *T。
 */
internal fun Check.rejectFfiInoutParam(decl: FunDecl, p: Param) {
    if (p.kind != BindKind.Inout) return
    // JVM 绑定绑的是 Java 方法,不按 C ABI:另有「参数只收 val」的更具体规则(jvmBindingOf),不重复报。
    if (!decl.hasBody && decl.annotations.any { it.name in JVM_BINDING_ANNOTATIONS }) return
    diagnostics.error(
        Category.Type, p.span,
        "ffi 声明的参数不能用 inout（按 C ABI 传值；需要 C 侧写回时请用指针类型 &T / *T）",
    )
}
