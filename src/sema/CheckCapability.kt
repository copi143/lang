package lumos.sema

import lumos.ast.CAPABILITY_DOMAINS
import lumos.ast.FunDecl
import lumos.ast.SemaType
import lumos.shared.diag.Category
import lumos.shared.diag.Span

/**
 * 能力域（docs/language-design.md §能力域与底层通道）：
 * ffi 声明强制域表态（`@normal`/`@rawmem` 恰好其一），lumos 函数的
 * `@rawmem` 是能力授予；调用方门禁按"危险是类型的属性"判定——
 * ffi 声明看声明域，lumos 函数看签名是否含 *T。
 */

/** 能力域注解名（`runtime` 是运行时协议族，独立通道，不在此列）。
 *  `syscall` 只对 lumos 函数/lambda 有意义（裸系统调用的授予），
 *  ffi 声明的域表态仍限 `@normal`/`@rawmem`（见 [validateFfiDomain]）。 */
internal val capabilityDomains = CAPABILITY_DOMAINS

/** 签名类型通道扫描：是否含 *T（无担保地址，受限极）。 */
internal fun containsAddr(t: SemaType): Boolean = when (t) {
    is SemaType.Addr -> true
    is SemaType.Ptr -> containsAddr(t.elem)
    is SemaType.Array -> containsAddr(t.elem)
    is SemaType.Mut -> containsAddr(t.elem)
    is SemaType.Or -> containsAddr(t.ok) || containsAddr(t.err)
    is SemaType.Map -> containsAddr(t.key) || containsAddr(t.value)
    is SemaType.Fun -> t.params.any(::containsAddr) || containsAddr(t.ret)
    else -> false
}

internal fun sigContainsAddr(params: List<SemaType>, ret: SemaType): Boolean =
    params.any(::containsAddr) || containsAddr(ret)

/** 声明的能力域注解读数（注解 ∩ 已知域）。 */
internal fun domainsOf(decl: FunDecl): Set<String> =
    decl.annotations.mapTo(mutableSetOf()) { it.name }.intersect(capabilityDomains)

/**
 * ffi 声明的域表态校验（注册符号时调用）：恰好一个域；
 * `@normal` 签名禁含 *T（开放通道的类型通道校验，防撒谎）。
 */
internal fun Check.validateFfiDomain(decl: FunDecl, params: List<SemaType>, ret: SemaType): Set<String> {
    if ("syscall" in domainsOf(decl)) {
        diagnostics.error(
            Category.Type, decl.span,
            "@syscall 只对 lumos 函数有意义（ffi 声明的域表态是 @normal/@rawmem）",
        )
    }
    val domains = domainsOf(decl) - "syscall"
    when (domains.size) {
        0 -> diagnostics.error(
            Category.Type, decl.span,
            "ffi 声明必须标注能力域：@normal（常规域可直呼）或 @rawmem（非托管内存通道）",
        )

        1 -> Unit
        else -> diagnostics.error(
            Category.Type, decl.span,
            "ffi 声明只能标注一个能力域（得到 ${domains.joinToString(", ") { "@$it" }}）",
        )
    }
    if ("normal" in domains && sigContainsAddr(params, ret)) {
        diagnostics.error(
            Category.Type, decl.span,
            "@normal 声明的签名不能含 *T（无担保通道）；请改标 @rawmem",
        )
    }
    return domains
}

/**
 * lumos 函数的域校验（checkFun 调用）：`@normal` 只对 ffi 声明有意义；
 * 签名含 *T 的函数必须标 `@rawmem`（危险是类型的属性——签名即承诺）。
 * 不透明外部类型不在此列:句柄上没有任何内存操作,不会被解引用。
 */
internal fun Check.validateFunDomain(decl: FunDecl, params: List<SemaType>, ret: SemaType) {
    val normal = decl.annotations.firstOrNull { it.name == "normal" }
    if (normal != null) {
        diagnostics.error(Category.Type, normal.span, "@normal 只对 ffi 声明有意义（lumos 函数无需开放表态）")
    }
    if (sigContainsAddr(params, ret) && "rawmem" !in domainsOf(decl)) {
        diagnostics.error(
            Category.Type, decl.span,
            "签名含 *T 的函数必须标注 @rawmem（*T 是无担保通道，受限极）",
        )
    }
}

/** 直呼/操作门禁：当前上下文没有 @rawmem 授予时点名。 */
internal fun Check.requireRawmem(span: Span, what: String) {
    if (!activeRawmem) {
        diagnostics.error(
            Category.Type, span,
            "$what 属于 @rawmem 能力域：请在所在函数（或 lambda）上标注 @rawmem",
        )
    }
}

/** 直呼门禁：当前上下文没有 @syscall 授予时点名。 */
internal fun Check.requireSyscall(span: Span, what: String) {
    if (!activeSyscall) {
        diagnostics.error(
            Category.Type, span,
            "$what 属于 @syscall 能力域：请在所在函数（或 lambda）上标注 @syscall",
        )
    }
}

/** 直呼门禁的判据：ffi 声明看声明域，lumos 函数看签名类型通道。 */
internal fun calleeRequiresRawmem(sym: lumos.ast.FunSymbol): Boolean =
    if (sym.isFfi) "rawmem" in sym.domains
    else sigContainsAddr(sym.type.params, sym.type.ret)
