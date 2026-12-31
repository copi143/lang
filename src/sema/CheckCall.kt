package lumos.sema

import lumos.builtin.BuiltinTree
import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span
import lumos.shared.target.Arch
import kotlin.collections.*

/**
 * 调用检查：分派([call])与直接调用/函数值调用/变体构造/内建调用;
 * 简单内建的签名表([simpleBuiltinSigs])。类壳与相位驱动见 Check.kt。
 */

/** 调用实参求值:逐实参分层效果计数;≥2 个含副作用的实参并列 → 兄弟效果警告
 *  (一行一个效果:先 val 绑定各效果再传参;单效果实参/管道嵌套不点名)。 */
internal fun Check.evalCallArgs(args: List<StandardExpr>, span: Span) {
    // probeEffects 内已完成完整检查(诊断/类型回填随此行发生),不得再跑第二遍——
    // 否则实参内的错误会重复上报、pendingEnvCalls 等副作用通道双写。
    val counts = args.map { arg -> probeEffects { expr(arg) }.second }
    if (counts.count { it >= 1 } >= 2) {
        warnSiblingEffects(span, "同一调用并列了 ${counts.sum()} 个副作用实参,建议一行一个:先 val 绑定各效果再传参")
    }
}

internal fun Check.call(expr: CallExpr, allowImmediate: Boolean, expected: SemaType? = null): SemaType {
    val direct = unwrapGroup(expr.callee)
    if (direct is GlobalPathExpr) {
        val internal = globalResolve(direct.segments)
        if (internal == null) {
            val shown = direct.segments.joinToString(".")
            diagnostics.error(
                Category.Name, direct.span,
                if (currentRoot().isEmpty()) ":: 路径需要清单依赖(当前文件无 [deps] 归属):$shown"
                else globalPathMessage(direct.segments),
            )
            evalCallArgs(expr.args, expr.span)
            return SemaType.Error
        }
        val sym = functions[internal]
        if (sym !is FunSymbol) {
            diagnostics.error(Category.Name, direct.span, ":: 路径不是函数:${direct.segments.joinToString(".")}")
            evalCallArgs(expr.args, expr.span)
            return SemaType.Error
        }
        expr.callee = NameExpr(internal, direct.span).also {
            it.symbol = sym
            it.type = sym.type
        }
        if (sym is FunSymbol) bindNamedArgs(sym.name, sym, expr)
        return directCall(internal, sym, expr, expr.args, allowImmediate)
    }
    if (direct is BuiltinPathExpr) {
        // 内建根路径调用：树解析回裸名，走既有内建管线(符号本体在函数名录)。
        // 树持符号本体:%% 路径恒指内建,不受用户 shadow 影响——名录物化面与
        // prelude 直连面(@runtime(%%path) 的普通函数)合并查询。
        val sym: Symbol? = BuiltinTree.funcs[direct.segments]
            ?: lumos.builtin.BuiltinPrelude.pathFuns[direct.segments]
        if (sym == null) {
            diagnostics.error(
                Category.Name, direct.span,
                "%% 路径不存在:${direct.segments.joinToString(".")}(内建树见 docs/name-system.md)",
            )
            evalCallArgs(expr.args, expr.span)
            return SemaType.Error
        }
        expr.callee = NameExpr((sym as? FunSymbol)?.coreName ?: sym.name, direct.span).also {
            it.symbol = sym
            it.type = sym.type
        }
        if (sym is FunSymbol) bindNamedArgs(sym.name, sym, expr)
        return when (sym) {
            is BuiltinSymbol -> builtinCall(sym.name, expr, expr.args, expected)
            is FunSymbol -> directCall(sym.name, sym, expr, expr.args, allowImmediate)
            else -> {
                evalCallArgs(expr.args, expr.span)
                SemaType.Error
            }
        }
    }
    if (direct is NameExpr) {
        // 静默探查先行:lookup 内部会报"未定义",泛型路由要先于它。
        val sym = if (lookupQuiet(direct.name) != null) lookup(direct.name, direct.span) else null
        if (sym == null) {
            val g = genericFuns[direct.name]
            if (g != null) return genericCall(g, expr, expr.args, allowImmediate, expected)
            reportUndefined(direct.span, direct.name, "名字")
            evalCallArgs(expr.args, expr.span)
            return SemaType.Error
        }
        direct.symbol = sym
        if (sym is VariantSymbol) {
            if ((variants[sym.name]?.size ?: 0) > 1) {
                // 跨类型同名:裸名歧义,限定名是唯一消歧路径。
                diagnostics.error(
                    Category.Name, expr.span,
                    "变体成员 ${sym.name} 同名于多个类型,请用限定名:${sym.variantTypeName}.${sym.name}(载荷)",
                )
            } else {
                // 裸名构造:限定名(Type.member)是规范形态,裸名进入限制过渡期。
                diagnostics.warning(
                    Category.Name, expr.span,
                    "变体成员的裸名引用计划受限,建议限定名:${sym.variantTypeName}.${sym.name}(载荷)",
                )
            }
        }
        // 名字统一到符号名(内部名):glob/短名引用与符号名分派一致在 Check 消化。
        if (sym is FunSymbol && direct.name != sym.name) {
            expr.callee = NameExpr(sym.name, direct.span).also {
                it.symbol = sym
                it.type = sym.type
            }
        }
        if (sym is FunSymbol) bindNamedArgs(sym.name, sym, expr)
        return when (sym) {
            is BuiltinSymbol -> builtinCall(sym.name, expr, expr.args, expected)
            is VariantSymbol -> variantCall(sym, expr, expr.args)
            is FunSymbol -> directCall(sym.name, sym, expr, expr.args, allowImmediate)
            is LocalSymbol, is ParamSymbol -> {
                val ty = expr(direct)
                if (ty is SemaType.Fun) functionValueCall(expr, ty, expr.args, allowImmediate)
                else {
                    diagnostics.error(Category.Name, expr.span, "${sym.name} 不是函数")
                    evalCallArgs(expr.args, expr.span)
                    SemaType.Error
                }
            }

            else -> {
                diagnostics.error(Category.Name, expr.span, "${direct.name} 不是函数")
                evalCallArgs(expr.args, expr.span)
                SemaType.Error
            }
        }
    }
    if (direct is FieldExpr) {
        // 类型成员限定式:Type.member(args) —— Result 构造器(builtin)与变体构造。
        // receiver 是类型名(类型符号或 Result,无值/函数绑定遮蔽)时接管;
        // 否则落回模块别名/契约/UFCS 路径。
        val recvName = (direct.receiver as? NameExpr)?.name
        val recvSym = recvName?.let { lookupQuiet(it) }
        if (recvName != null && isQualifiedTypeName(recvName, recvSym)) {
            val typeName = (recvSym as? VariantTypeSymbol)?.name ?: recvName
            typeQualifiedCall(typeName, direct.field, expr, expected)?.let { return it }
        }
        // 模块别名限定式:util.f(x) —— util 是当前文件的导入别名且无值名遮蔽。
        if (recvName != null && fileImport(recvName) != null) {
            return moduleQualifiedCall(recvName, direct.field, expr, allowImmediate, expected)
        }
        // 契约限定式调用:A.foo(recv, …) —— A 是契约名且无值名遮蔽(§15.5 身份路径直取)。
        if (contracts.isNotEmpty()) {
            val recvName = direct.receiver as? NameExpr
            if (recvName != null && lookupQuiet(recvName.name) == null) {
                val cdecl = contracts[recvName.name]
                if (cdecl != null) return qualifiedContractCall(cdecl, direct.field, expr, allowImmediate, expected)
            }
        }
        // 契约方法式调用:接收者能力集解析(§15.5:命中必须唯一;碰撞指向限定式)。
        // 预过滤:字段名命中某能力名才走(无契约的程序零行为变化;miss 回落原 UFCS 路径,
        // 接收者可能被求值两次——求值副作用幂等,重复安全)。
        val inConstrainedGeneric = currentFun?.let { genericFunConstraints.containsKey(it.name) } == true
        if (capabilitySets.isNotEmpty() && capabilityNames.contains(direct.field) || inConstrainedGeneric) {
            var recvTy = expr(direct.receiver)
            // 约束类型参数的接收者:T 的能力集 = 约束需求集(符号化分派)。
            if (recvTy is SemaType.Var && inConstrainedGeneric) {
                val demand = genericFunConstraints.getValue(currentFun!!.name)[recvTy.name]
                if (demand != null) {
                    val hits = demand.filter { it.funName == direct.field }
                    if (hits.isNotEmpty()) {
                        // 同名多身份:方法式走需求集的默认身份(唯一身份,或 default 行指定/沿
                        // 依赖传递而来);没有默认 = 一个都不选,点名去写限定式。
                        val identity = if (hits.size == 1) {
                            hits.single()
                        } else {
                            genericFunDefaults[currentFun!!.name]?.get(recvTy.name)?.get(direct.field)
                        }
                        if (identity == null) {
                            diagnostics.error(
                                Category.Name, expr.span,
                                "${recvTy.name} 的需求集内 ${direct.field} 有 ${hits.size} 个身份(${hits.joinToString(", ")}),方法式调用无法消歧:请用限定式(契约.函数),或用 default 为契约指定默认",
                            )
                            evalCallArgs(expr.args, expr.span)
                            return SemaType.Error
                        }
                        if (identity.selfParamIndex() != 0) {
                            diagnostics.error(
                                Category.Name, expr.span,
                                "能力集内 ${direct.field} 的 Self 不在接收者位,方法式调用不可用,请用限定式(契约.函数)",
                            )
                            evalCallArgs(expr.args, expr.span)
                            return SemaType.Error
                        }
                        return symbolicDispatchCall(
                            identity, recvTy, expr,
                            listOf(direct.receiver) + expr.args, allowImmediate,
                        )
                    }
                }
            }
            // 伪类型接收者按值域梯子凝固后再查能力集(3.show() → i32 的能力)。
            if (recvTy is SemaType.PseudoInt) {
                val target = ladderOf(recvTy.value, recvTy.sign)
                materializeExpr(direct.receiver, target)
                recvTy = target
            }
            val named = (capabilitySets[recvTy] ?: emptySet()).filter { it.funName == direct.field }
            // 方法式只属于接收者形态(Self 在首参数位);其他形态点名指向限定式。
            val hits = named.filter { it.selfParamIndex() == 0 }
            if (named.isNotEmpty() && hits.isEmpty()) {
                diagnostics.error(
                    Category.Name, expr.span,
                    "能力集内 ${direct.field} 的 Self 不在接收者位,方法式调用不可用,请用限定式(契约.函数)",
                )
                evalCallArgs(expr.args, expr.span)
                return SemaType.Error
            }
            if (hits.isNotEmpty()) {
                val distinct = hits.toSet()
                if (distinct.size > 1) {
                    diagnostics.error(
                        Category.Name, expr.span,
                        "能力集内 ${direct.field} 有 ${distinct.size} 个身份(${distinct.joinToString(", ") { it.toString() }}),方法式调用无法消歧,请用限定式(契约.函数)",
                    )
                    evalCallArgs(expr.args, expr.span)
                    return SemaType.Error
                }
                val identity = distinct.single()
                val impl = impls[identity]?.get(recvTy)
                if (impl == null) {
                    diagnostics.error(Category.Name, expr.span, "内部一致性:${TypeDisplay.type(recvTy)} 的能力身份缺实现")
                    evalCallArgs(expr.args, expr.span)
                    return SemaType.Error
                }
                expr.callee = NameExpr(impl.name, direct.fieldSpan ?: expr.callee.span).also { it.symbol = impl }
                expr.args = listOf(direct.receiver) + expr.args
                return directCall(impl.name, impl, expr, expr.args, allowImmediate)
            }
        }
        // 成员调用仍是 UFCS 语法糖；函数值字段留待成员/字段调用规则明确。
        val g = genericFuns[direct.field]
        if (g != null) return genericCall(g, expr, listOf(direct.receiver) + expr.args, allowImmediate, expected)
        val sym = lookupQuiet(direct.field)
        if (sym is FunSymbol) {
            // 重写 callee 为(内部)名:下降层按名索引,短名/内部名分派统一在 Check 消化。
            expr.callee = NameExpr(sym.name, direct.fieldSpan ?: expr.callee.span).also {
                it.symbol = sym
                it.type = sym.type
            }
            expr.args = listOf(direct.receiver) + expr.args
            return directCall(sym.name, sym, expr, expr.args, allowImmediate)
        }
        if (sym is BuiltinSymbol) {
            return builtinCall(sym.name, expr, listOf(direct.receiver) + expr.args, expected)
        }
        if (sym != null) {
            diagnostics.error(Category.Name, expr.span, "${direct.field} 不是函数")
            expr(direct.receiver)
            evalCallArgs(expr.args, expr.span)
            return SemaType.Error
        }
        // f 不是全局名字：receiver.f(…) 的 f 可能是函数值字段（闭包），
        // 按函数值调用；否则维持“未定义的名字”。
        val calleeTy = expr(direct)
        evalCallArgs(expr.args, expr.span)
        if (calleeTy is SemaType.Fun) {
            return functionValueCall(expr, calleeTy, expr.args, allowImmediate)
        }
        if (calleeTy != SemaType.Error) {
            diagnostics.error(Category.Name, expr.span, "${direct.field} 不是函数")
        }
        return SemaType.Error
    }
    val calleeTy = expr(expr.callee)
    if (calleeTy is SemaType.Fun) return functionValueCall(expr, calleeTy, expr.args, allowImmediate)
    diagnostics.error(Category.Syntax, expr.span, "只能调用函数、函数值或 receiver.f(…)")
    evalCallArgs(expr.args, expr.span)
    return SemaType.Error
}

/**
 * builtinCall 的检查签名:位置实参类型 + 返回类型 + 元数报错的角色提示。
 * 只收录类型完全固定的内建;元素类型随实参流动的(concat/push/slice)、
 * 期望驱动的(array)、同型数值约束的(abs/min/max)与域检查的(print/str/len)
 * 在 [builtinCheckHandlers] 表驱动分派。名字解析/LSP 展示用的注册表在 [check] 开头,
 * 两表按名字对齐。
 *
 * 签名用 DSL 字符串声明并解析（格式：`name(param1, param2, ...) -> ret [// hint]`，
 * 类型：char/i32/bool/str/array(T)/or(A,B)/variant(Name)）。
 */
private val BUILTIN_SIGS_DSL = """
    |codepoint(char) -> i32
    |chr(i32) -> char
    |is_ascii(char) -> bool
    |bytes(str) -> array(i32)
    |substr(str, i32, i32) -> str // （string, start, len）
    |parse(str) -> or(i32, variant(ParseErr))
""".trimMargin()

/** 将 DSL 字符串解析为内建签名表。 */
private fun parseBuiltinSigs(dsl: String): Map<String, Triple<List<SemaType>, SemaType, String>> =
    dsl.lines()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("//") }
        .associate { line ->
            // 分离 hint（// 后面的内容，用于元数不匹配时的提示）
            val (sigPart, hint) = line.split("//", limit = 2).let { parts ->
                parts[0].trim() to if (parts.size > 1) parts[1].trim() else ""
            }
            // name(params) -> ret
            val (lhs, rhs) = sigPart.split("->", limit = 2)
            val name = lhs.substringBefore('(').trim()
            val paramsDecl = lhs.substringAfter('(').substringBeforeLast(')').trim()
            val retType = semaTypeOf(rhs.trim())
            val params = if (paramsDecl.isEmpty()) emptyList() else splitTopLevel(paramsDecl, ',').map { semaTypeOf(it.trim()) }
            name to Triple(params, retType, hint)
        }

/** 按顶层逗号分割（忽略括号内的逗号，如 or(i32, variant(ParseErr))）。 */
private fun splitTopLevel(s: String, delim: Char): List<String> {
    val parts = mutableListOf<String>()
    var depth = 0
    var last = 0
    for (i in s.indices) {
        when (s[i]) {
            '(' -> depth++
            ')' -> depth--
            delim -> if (depth == 0) { parts.add(s.substring(last, i).trim()); last = i + 1 }
        }
    }
    parts.add(s.substring(last).trim())
    return parts
}

/** 类型字符串 → SemaType：char/i32/bool/str/array(T)/or(A,B)/variant(Name)。 */
private fun semaTypeOf(t: String): SemaType {
    val trimmed = t.trim()
    return when {
        trimmed == "char" -> SemaType.Char
        trimmed == "i32" -> SemaType.I32
        trimmed == "bool" -> SemaType.Bool
        trimmed == "tribool" -> SemaType.Tribool
        trimmed == "str" -> SemaType.Str
        trimmed.startsWith("array(") && trimmed.endsWith(")") -> {
            val inner = trimmed.substringAfter('(').substringBeforeLast(')')
            SemaType.Array(semaTypeOf(inner))
        }
        trimmed.startsWith("or(") && trimmed.endsWith(")") -> {
            val inner = trimmed.substringAfter('(').substringBeforeLast(')')
            val parts = splitTopLevel(inner, ',')
            if (parts.size != 2) error("BuiltinSigs DSL: or 需要 2 个类型参数: $trimmed")
            SemaType.Or(semaTypeOf(parts[0]), semaTypeOf(parts[1]))
        }
        trimmed.startsWith("variant(") && trimmed.endsWith(")") -> {
            val name = trimmed.substringAfter('(').substringBeforeLast(')').trim()
            SemaType.Variant(name)
        }
        else -> error("BuiltinSigs DSL: 未知类型 $trimmed")
    }
}

/** 内建函数签名表：由 DSL 字符串解析生成。 */
private val simpleBuiltinSigs: Map<String, Triple<List<SemaType>, SemaType, String>> = parseBuiltinSigs(BUILTIN_SIGS_DSL)

/** 特判内建的检查处理器表:按函数名分派，消除 when(name) 字符串特判。 */
/** same(a, b):身份同一性。两实参须是同一身份类型(mut[T]/identity struct)。 */
internal fun Check.sameCall(expr: CallExpr, args: List<StandardExpr>): SemaType {
    if (args.size != 2) {
        diagnostics.error(Category.Type, expr.span, "same 期望 2 个参数(a, b)")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    val l = expr(args[0])
    val r = expr(args[1])
    if (!identityType(l)) {
        diagnostics.error(
            Category.Type, args[0].span,
            "same 只比较身份类型(mut[T]、identity struct 或不透明类型);值类型请用 ==",
        )
        return SemaType.Error
    }
    if (l != r) {
        expect(args[1].span, l, r)
        return SemaType.Error
    }
    return SemaType.Bool
}

private val builtinCheckHandlers: Map<String, (Check, CallExpr, List<StandardExpr>, SemaType?) -> SemaType> = mapOf(
    "print" to { checker, expr, args, _ -> checker.printCall(expr, args) },
    "array" to { checker, expr, args, expected -> checker.arrayCall(expr, args, expected) },
    "abs" to { checker, expr, args, expected -> checker.absMinMaxCall("abs", expr, args, expected) },
    "min" to { checker, expr, args, expected -> checker.absMinMaxCall("min", expr, args, expected) },
    "max" to { checker, expr, args, expected -> checker.absMinMaxCall("max", expr, args, expected) },
    "concat" to { checker, expr, args, _ -> checker.arrayOpCall("concat", expr, args) },
    "push" to { checker, expr, args, _ -> checker.arrayOpCall("push", expr, args) },
    "slice" to { checker, expr, args, _ -> checker.arrayOpCall("slice", expr, args) },
    "str" to { checker, expr, args, _ -> checker.strCall(expr, args) },
    "len" to { checker, expr, args, _ -> checker.lenCall(expr, args) },
    "keys" to { checker, expr, args, _ -> checker.keysCall(expr, args) },
    "has" to { checker, expr, args, _ -> checker.hasCall(expr, args) },
    "same" to { checker, expr, args, _ -> checker.sameCall(expr, args) },
    "view" to { checker, expr, args, _ -> checker.viewCall(expr, args) },
    "load" to { checker, expr, args, _ -> checker.atomicCall("load", expr, args) },
    "store" to { checker, expr, args, _ -> checker.atomicCall("store", expr, args) },
    "exchange" to { checker, expr, args, _ -> checker.atomicCall("exchange", expr, args) },
    "fetch_add" to { checker, expr, args, _ -> checker.atomicCall("fetch_add", expr, args) },
    "fetch_sub" to { checker, expr, args, _ -> checker.atomicCall("fetch_sub", expr, args) },
    "lambda" to { checker, expr, args, expected -> checker.lambdaValueCall(expr, args, expected) },
    "run" to { checker, expr, args, expected -> checker.runCall(expr, args, expected) },
    "syscall" to { checker, expr, args, _ -> checker.syscallCall(expr, args) },
)

/**
 * syscall(n, a0..a5):裸系统调用。1~7 个 u64 实参(号 + ≤6 个寄存器实参),
 * 返回原始 rax(u64;负区间即 -errno,翻译留给用户)。@syscall 能力授予门禁。
 */
internal fun Check.syscallCall(expr: CallExpr, args: List<StandardExpr>): SemaType {
    requireSyscall(expr.span, "syscall 内建")
    recordStatementEffect(expr.span, site = expr)
    // 架构门禁:发射只有 x86_64 inline asm 一版;aarch64 的 svc #0 变体留扩展位。
    if (target.arch != Arch.Amd64) {
        diagnostics.error(
            Category.Unimplemented, expr.span,
            "syscall 内建当前只支持 amd64 目标(当前目标: ${target.arch.key})",
        )
        args.forEach { expr(it) }
        return SemaType.Error
    }
    val u64 = SemaType.Bits(64, bitwise = true, shift = true, arith = NumArith.Unsigned)
    if (args.isEmpty() || args.size > 7) {
        diagnostics.error(Category.Type, expr.span, "syscall 期望 1~7 个参数(调用号 + 0~6 个实参)")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    args.forEach { a -> expect(a.span, u64, expr(a, expected = u64)) }
    return u64
}

internal fun Check.builtinCall(
    name: String,
    expr: CallExpr,
    args: List<StandardExpr>,
    expected: SemaType? = null
): SemaType {
    // 简单内建:元数 + 逐参期望类型全部表驱动。
    simpleBuiltinSigs[name]?.let { (params, ret, hint) ->
        if (args.size != params.size) {
            diagnostics.error(Category.Type, expr.span, "$name 期望 ${params.size} 个参数$hint")
            args.forEach { expr(it) }
            return SemaType.Error
        }
        args.zip(params).forEach { (a, p) -> expect(a.span, p, expr(a, expected = p)) }
        return ret
    }
    // 特判内建:表驱动分派
    builtinCheckHandlers[name]?.let { handler ->
        return handler(this, expr, args, expected)
    }
    // 未知内建
    args.forEach { expr(it) }
    return SemaType.Error
}

/** 裸 vararg 尾实参:必须是 C 提升后形态(i32/i64/u32/u64/f64/指针);字面量物化 i32。 */
internal fun Check.checkBareVarargArg(arg: StandardExpr) {
    val t = expr(arg, expected = SemaType.I32)
    if (t is SemaType.PseudoInt) {
        arg.type = settlePseudo(t) { ty -> materializeExpr(arg, ty) }
        return
    }
    if (containsVolatileType(t)) {
        diagnostics.error(
            Category.Type, arg.span,
            "裸 vararg 尾实参的类型树不得包含 Volatile(实际 ${TypeDisplay.type(t)})",
        )
        return
    }
    val ok = when (t) {
        is SemaType.Bits -> t.width == 32 || t.width == 64 ||
            (t.arith == NumArith.Float && t.width == 64)
        is SemaType.Addr, is SemaType.Ptr -> true
        else -> false
    }
    if (!ok) {
        diagnostics.error(
            Category.Type, arg.span,
            "裸 vararg 尾实参须为 i32/u32/i64/u64/f64 或指针(已是 C 默认实参提升后形态);窄型请显式加宽,字符串/对象不可直传(实际 ${TypeDisplay.type(t)})",
        )
    }
}

/** print 是 act:参数限数值(非仅按位)/string/char/name/bool。 */
internal fun Check.printCall(expr: CallExpr, args: List<StandardExpr>): SemaType {
    noteActEffect(expr.span, "fun 不能调用 act（print）", site = expr)
    if (args.size != 1) diagnostics.error(Category.Type, expr.span, "print 期望 1 个参数")
    else {
        val t0 = expr(args[0])
        // 整型伪值按值域梯子凝固后再进打印通道。
        val t = if (t0 is SemaType.PseudoInt) {
            val target = ladderOf(t0.value, t0.sign)
            materializeExpr(args[0], target)
            target
        } else t0
        when (t) {
            is SemaType.Or -> diagnostics.error(Category.Result, args[0].span, "必须用 or 处理错误")
            is SemaType.Bits if t.arith == NumArith.None ->
                diagnostics.error(Category.Type, args[0].span, "仅按位类型没有值语义,不能 print")

            // 允许域:数值(非 None)/string/char/bool;Error 是上游已报的透传。
            is SemaType.Bits, SemaType.Str, SemaType.Char, SemaType.Error, SemaType.Bool, SemaType.Tribool -> {}

            is SemaType.Opaque -> diagnostics.error(
                Category.Type, args[0].span,
                "不透明类型 ${t.name.sourceName()} 不能 print:它是外部对象,lumos 看不到内部",
            )

            else -> diagnostics.error(Category.Type, expr.args[0].span, "print 不支持该类型")
        }
    }
    return SemaType.Unit
}

/** array(n):期望类型是数组时按期望元素零值分配;无期望时默认 [i32]。 */
internal fun Check.arrayCall(expr: CallExpr, args: List<StandardExpr>, expected: SemaType?): SemaType {
    if (args.size != 1) diagnostics.error(Category.Type, expr.span, "array 期望 1 个参数")
    else expect(args[0].span, SemaType.I32, expr(args[0], expected = SemaType.I32))
    val elem = (expected as? SemaType.Array)?.elem?.takeIf { it.isArrayElemAllowed } ?: SemaType.I32
    return SemaType.Array(elem)
}

/** abs/min/max:全参数同一数值类型(期望透传给字面量适配)。 */
internal fun Check.absMinMaxCall(name: String, expr: CallExpr, args: List<StandardExpr>, expected: SemaType?): SemaType {
    if (args.size != if (name == "abs") 1 else 2) {
        diagnostics.error(Category.Type, expr.span, "$name 期望 ${if (name == "abs") 1 else 2} 个参数")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    val ts = mutableListOf<SemaType>()
    args.forEachIndexed { i, e ->
        val hint = when {
            i > 0 -> ts[0].takeIf { it is SemaType.Bits || it is SemaType.PhaseInt }
            else -> expected?.takeIf { it is SemaType.Bits || it is SemaType.PhaseInt }
        }
        val t = expr(e, expected = hint)
        ts += t
    }
    val common = ts.firstOrNull { it is SemaType.PhaseInt }
        ?: ts[0].takeIf { it is SemaType.Bits && it.arith != NumArith.Float }
    for (i in ts.indices) {
        val pseudo = ts[i] as? SemaType.PseudoInt ?: continue
        when (common) {
            is SemaType.PhaseInt -> {
                materializePhaseExpr(args[i], common)
                ts[i] = common
            }

            is SemaType.Bits -> {
                materializeExpr(args[i], common)
                ts[i] = common
            }

            else -> {
                val target = ladderOf(pseudo.value, pseudo.sign)
                materializeExpr(args[i], target)
                ts[i] = target
            }
        }
    }
    val t0 = ts[0]
    if ((t0 !is SemaType.Bits || t0.arith == NumArith.None) && t0 !is SemaType.PhaseInt) {
        diagnostics.error(Category.Type, args[0].span, "$name 只支持数值类型")
        return SemaType.Error
    }
    if (ts.size == 2 && ts[1] != t0) {
        diagnostics.error(Category.Type, args[1].span, "$name 两边必须是同一数值类型（$t0 与 ${ts[1]}）")
    }
    return t0
}

/** concat/push/slice 共用形态:首参数组,元素类型向结果与(如有)第二参传播。 */
internal fun Check.arrayOpCall(name: String, expr: CallExpr, args: List<StandardExpr>): SemaType {
    val want = if (name == "concat") 2 else if (name == "push") 2 else 3
    if (args.size != want) {
        diagnostics.error(Category.Type, expr.span, "$name 期望 $want 个参数")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    val l = expr(args[0])
    if (l !is SemaType.Array) {
        diagnostics.error(Category.Type, args[0].span, "$name 第一参数必须是数组")
        return SemaType.Error
    }
    if (name == "push" && l.size != null) {
        diagnostics.error(Category.Type, args[0].span, "定长数组(长度 ${l.size})不支持 push——长度是编译期不变量")
        return SemaType.Error
    }
    if (name == "concat") {
        val r = expr(args[1])
        if (r !is SemaType.Array || r.elem != l.elem) {
            diagnostics.error(Category.Type, expr.span, "concat 两边必须是同一元素类型的数组")
            return SemaType.Error
        }
    }
    if (name == "push") expect(args[1].span, l.elem, expr(args[1], expected = l.elem))
    if (name == "slice") {
        expect(args[1].span, SemaType.I32, expr(args[1], expected = SemaType.I32))
        expect(args[2].span, SemaType.I32, expr(args[2], expected = SemaType.I32))
    }
    return SemaType.Array(l.elem)
}

/** str:char/[i32] 到 string 的构造;string 恒等直通。 */
internal fun Check.strCall(expr: CallExpr, args: List<StandardExpr>): SemaType {
    if (args.size != 1) {
        diagnostics.error(Category.Type, expr.span, "str 期望 1 个参数")
    } else {
        val t = expr(args[0])
        if (t != SemaType.Char && t != SemaType.Array(SemaType.I32) && t != SemaType.Str && t != SemaType.Error) {
            diagnostics.error(Category.Type, args[0].span, "str 只接受 char、[i32] 或 string")
        }
    }
    return SemaType.Str
}

/** len:数组元素个数或 string 长度。 */
internal fun Check.lenCall(expr: CallExpr, args: List<StandardExpr>): SemaType {
    if (args.size != 1) diagnostics.error(Category.Type, expr.span, "len 期望 1 个参数")
    else {
        val t = expr(args[0])
        if (t !is SemaType.Array && t != SemaType.Str && t != SemaType.Error && t !is SemaType.Map) {
            diagnostics.error(Category.Type, args[0].span, "len 只支持数组、string 或 Map")
        }
    }
    return SemaType.I32
}

/** keys(m):元组容器的键数组([K];无序,文档化)。 */
internal fun Check.keysCall(expr: CallExpr, args: List<StandardExpr>): SemaType {
    if (args.size != 1) {
        diagnostics.error(Category.Type, expr.span, "keys 期望 1 个参数")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    val t = expr(args[0])
    if (t !is SemaType.Map) {
        diagnostics.error(
            Category.Type, args[0].span,
            "keys 只支持 Map(得到 ${TypeDisplay.type(t)})",
        )
        return SemaType.Error
    }
    return SemaType.Array(t.key)
}

/** has(m, k):成员判定(纯读)。 */
internal fun Check.viewCall(expr: CallExpr, args: List<StandardExpr>): SemaType {
    if (args.size != 2) {
        diagnostics.error(Category.Type, expr.span, "view 期望 2 个参数(xs, n)")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    // 物化是物理层操作 → @rawmem 能力域门禁(array-semantics.md §2)。
    requireRawmem(expr.span, "view 物化(进入物理连续契约)")
    val src = expr(args[0])
    if (src !is SemaType.Array || src.dynBound != null) {
        diagnostics.error(
            Category.Type, args[0].span,
            "view 只接受托管数组(逻辑序列;得到 ${TypeDisplay.type(src)})",
        )
        return SemaType.Error
    }
    // 定长数组:界编译期已知——静态界视图(瘦指针)。
    // 动态数组:界取实参 n 的运行期值(动态界胖视图)。
    val n = expr(args[1], expected = SemaType.I32)
    if (n != SemaType.I32 && n != SemaType.Error) {
        expect(args[1].span, SemaType.I32, n)
        return SemaType.Error
    }
    val boundTy: SemaType.Array = if (src.size != null) {
        // 定长数组:静态界视图(瘦指针,无运行期元数据)。
        SemaType.Array(src.elem, src.size)
    } else {
        // 动态数组:物化时界取实参 n 的求值值冻结(DynBound.View)。
        SemaType.Array(src.elem, null, DynBound.View)
    }
    return SemaType.Ptr(boundTy)
}
internal fun Check.hasCall(expr: CallExpr, args: List<StandardExpr>): SemaType {
    if (args.size != 2) {
        diagnostics.error(Category.Type, expr.span, "has 期望 2 个参数(m, k)")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    val m = expr(args[0])
    if (m !is SemaType.Map) {
        diagnostics.error(
            Category.Type, args[0].span,
            "has 只支持 Map(得到 ${TypeDisplay.type(m)})",
        )
        return SemaType.Error
    }
    expect(args[1].span, m.key, expr(args[1], expected = m.key))
    return SemaType.Bool
}

/**
 * lambda(f):lambda 值的恒等通道。lambda 只允许出现在调用尾部(语法层),
 * 经此内建绑定/传递到值位:`val f = lambda { x: i32 -> x + 1 }`。
 * 实参限函数值类型,返回原类型(含颜色与契约)。
 */
internal fun Check.lambdaValueCall(expr: CallExpr, args: List<StandardExpr>, expected: SemaType?): SemaType {
    if (args.size != 1) {
        diagnostics.error(Category.Type, expr.span, "lambda 期望 1 个参数(lambda 表达式)")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    // 期望是联合时按唯一的函数类型成员检查内层 lambda;外层调用节点随后由 expr() 尾部加宽到联合。
    val t = expr(args[0], expected = lambdaExpected(expected, args[0]))
    if (t !is SemaType.Fun && t != SemaType.Error) {
        diagnostics.error(
            Category.Type, args[0].span,
            "lambda 的实参必须是 lambda 表达式或函数值(得到 ${TypeDisplay.type(t)})",
        )
        return SemaType.Error
    }
    return t
}

/** run { }:立即求值的块通道(统一模型的内联块形态)。
 *  实参必须是无参、无注解/标签的尾随 lambda;体按普通块检查(不建 lambda 帧)——
 *  var 直接读写外层槽、return/break/continue/leave 透明穿透;Desugar 发 CoreBlockExpr。 */
internal fun Check.runCall(expr: CallExpr, args: List<StandardExpr>, expected: SemaType?): SemaType {
    if (args.size != 1) {
        diagnostics.error(Category.Type, expr.span, "run 期望恰一个尾随 lambda(run { ... })")
        args.forEach { expr(it) }
        return SemaType.Error
    }
    val lambda = args[0] as? LambdaExpr
    if (lambda == null) {
        diagnostics.error(Category.Type, args[0].span, "run 的实参必须是尾随 lambda(run { ... })")
        expr(args[0])
        return SemaType.Error
    }
    // 形态拒绝(参数/标签/注解)后不检查体——参数未绑定,体检查只产生级联噪音。
    var rejected = false
    if (lambda.params.isNotEmpty()) {
        diagnostics.error(Category.Syntax, lambda.span, "run 的块不接受参数(run 立即求值,无参数绑定)")
        rejected = true
    }
    if (lambda.label != null) {
        diagnostics.error(Category.Syntax, lambda.span, "run 的块不接受标签(leave 透明穿透到外层 lambda)")
        rejected = true
    }
    if (lambda.annotations.isNotEmpty()) {
        diagnostics.error(Category.Syntax, lambda.span, "run 的块不接受注解(能力继承自外层函数)")
        rejected = true
    }
    if (rejected) return SemaType.Error
    // 体按内联块视图检查(不建 lambda 帧):与 if/while 体同一 blockValue 路径——
    // 透明控制流、var 直访外层槽、尾表达式为值、发散结尾 Never。
    val inlineBlock = lambda.asInlineBlock()
    val ty = blockValue(inlineBlock, expected)
    // 伪类型尾在通道内凝固(与 lambda 尾同一规则),不外泄给调用方
    // (否则绑定会把 run 调用本身送去物化,点名"无法物化")。
    val settled = if (ty is SemaType.PseudoInt) {
        settlePseudo(ty) { t -> materializeExpr(lambda.tailExpr!!, t) }
    } else ty
    val dom = blockValueDomain(inlineBlock)
    if (dom != null) exprDomains[expr] = dom else exprDomains.remove(expr)
    val fdom = blockFieldDomain(inlineBlock)
    if (fdom != null) exprFieldDomains[expr] = fdom else exprFieldDomains.remove(expr)
    val pdom = blockPayloadDomain(inlineBlock)
    if (pdom != null) exprPayloads[expr] = pdom else exprPayloads.remove(expr)
    return settled
}

internal fun Check.variantCall(sym: VariantSymbol, expr: CallExpr, args: List<StandardExpr>): SemaType {
    if (expr.callee is FieldExpr) {
        diagnostics.error(Category.Name, expr.span, "${sym.name} 不是函数")
        return SemaType.Error
    }
    if (sym.payload == null) {
        diagnostics.error(Category.Name, expr.span, "${sym.name} 没有载荷")
        return SemaType.Error
    }
    if (args.size != 1) {
        diagnostics.error(Category.Type, expr.span, "${sym.name} 需要 1 个参数")
        return SemaType.Error
    }
    expect(args[0].span, sym.payload, expr(args[0], expected = sym.payload))
    return SemaType.Variant(sym.variantTypeName)
}

/**
 * 命名实参绑定(docs/system-programming.md §2.1):位置实参在前、命名实参
 * (name = expr)在后;名字 = 被调函数形参名。绑定后实参表按形参序重写为
 * 纯位置形态——下降层与既有 arity 检查(数量/缺失)零改动。
 */
private fun Check.bindNamedArgs(name: String, sym: FunSymbol, expr: CallExpr) {
    val named = expr.args.filterIsInstance<lumos.standard.ast.NamedArgExpr>()
    if (named.isEmpty()) return
    val firstNamed = expr.args.indexOfFirst { it is lumos.standard.ast.NamedArgExpr }
    val positional = expr.args.take(firstNamed)
    // 位置实参不得出现在命名实参之后;同名形参不得重复传参。
    if (expr.args.drop(firstNamed).any { it !is NamedArgExpr }) {
        diagnostics.error(Category.Syntax, expr.span, "命名实参后不能跟位置实参:${name}(...)")
        return
    }
    named.groupBy { it.name }.filterValues { it.size > 1 }.forEach { (n, _) ->
        diagnostics.error(Category.Syntax, expr.span, "形参 $n 重复传参:${name}(...)")
    }
    val paramNames = funParamNames[sym.name]
    if (paramNames == null) {
        diagnostics.error(
            Category.Syntax, expr.span,
            "$name 的形参名不可用,不接受命名实参(内建/协议通道按位置传参)",
        )
        return
    }
    val bound = named.associateBy { it.name }
    bound.forEach { (n, arg) ->
        if (n !in paramNames) {
            diagnostics.error(
                Category.Name, arg.span,
                "$name 没有形参 $n(形参:${paramNames.joinToString(", ")})",
            )
        }
    }
    if (bound.keys.any { it !in paramNames }) return // 避免未知形参的级联误报
    // 按形参序重写:位置参依序占位,命名参按名字落位;未提供的形参交给既有
    // arity 检查(实参少于形参)点名。
    val slots = linkedMapOf<Int, StandardExpr>()
    positional.forEachIndexed { i, e -> slots[i] = e }
    bound.forEach { (n, arg) -> paramNames.indexOf(n).takeIf { it >= 0 }?.let { slots[it] = arg.value } }
    expr.args = slots.entries.sortedBy { it.key }.map { it.value }
}

internal fun Check.directCall(
    name: String,
    sym: FunSymbol,
    expr: CallExpr,
    args: List<StandardExpr>,
    allowImmediate: Boolean,
): SemaType {
    bindNamedArgs(name, sym, expr)
    val fn = sym.type
    // prelude 直连函数:调用点重写为 Core/Low 内部名(与契约实现的 mangled 同款)。
    sym.coreName?.let { cn ->
        val calleeName = (expr.callee as? NameExpr)?.name
        if (calleeName != null && calleeName != cn) {
            expr.callee = NameExpr(cn, expr.callee.span).also { it.symbol = sym; it.type = sym.type }
        }
    }
    if (fn.color == Color.Act) noteActEffect(expr.span, "fun 不能调用 act（$name）", site = expr)
    // prelude 直连函数(@runtime(%%path),纯 Lumos 实现)视同 def 域可调——
    // 无 act 副作用,def 求值器可解释执行其函数体(编译期求值能力与内建时代一致)。
    val preludeDirect = sym.declFile?.startsWith("runtime://") == true
    if (currentColor == Color.Def && fn.color != Color.Def && !preludeDirect) {
        diagnostics.error(Category.Effect, expr.span, "def 只能调用 def 函数（$name 是 ${labelOf(fn.color)}）")
    }
    // env 调用边记录:依赖推导与提供方解析在全部体检查后(inferEnvDeps/resolveEnvCalls)。
    pendingEnvCalls += PendingEnvCall(expr, sym, currentFun, envWithStack.toList(), lambdaCtxs.isNotEmpty(), expr.span)
    // 体级依赖边(调度器账本;增量重编译预留):直接调用即被调节点被引用。
    // 常量初值语境的调用(def 求值面)归到常量声明名下。
    scheduler?.edge(currentFun ?: currentConstDecl, sym.decl)
    // 能力域直呼门禁:ffi 声明看声明域(@rawmem),lumos 函数看签名类型通道(含 *T)。
    if (calleeRequiresRawmem(sym)) {
        requireRawmem(expr.span, "调用 ${if (sym.isFfi) "@rawmem 声明" else "签名含 *T 的函数"} $name")
    }
    val autoFailGated =
        immediateUseGate(expr, fn.immediate, fn.ret as? SemaType.Or, allowImmediate, expr.span)
    if (sym.isVariadic) {
        // vararg ffi:固定前缀逐个期望;尾实参按形态(同型 expect / 裸提升白域)。
        if (args.size < fn.params.size) {
            diagnostics.error(Category.Type, expr.span, "$name 期望至少 ${fn.params.size} 个参数")
        }
        val tail = args.drop(fn.params.size)
        val tailTy = sym.variadicTail
        if (tailTy != null) {
            tail.forEach { expect(it.span, tailTy, expr(it, expected = tailTy)) }
        } else {
            tail.forEach { checkBareVarargArg(it) }
        }
    } else if (args.size != fn.params.size) {
        diagnostics.error(Category.Type, expr.span, "$name 期望 ${fn.params.size} 个参数")
    }
    val kinds = sym.paramKinds
    val previous = Access()
    // 实参兄弟效果计数(与 zip 对齐;循环后统一做并列检测)。
    val argEffectCounts = mutableListOf<Int>()
    // ffi 指针实参收集(表达式 + 该参数是否 @notAlias):循环后统一做别名比对——
    // notAlias 实参不得与其它指针实参别名(符号相等即别名,保守精确)。
    val ptrArgs = mutableListOf<Pair<StandardExpr, Boolean>>()
    args.zip(fn.params.zip(kinds)).forEachIndexed { argIndex, (arg, pk) ->
        val (paramTy, paramKind) = pk
        val access = Access()
        argumentAccess.addLast(access)
        val dynViewArr = paramTy.viewArray
        val paramIsView = dynViewArr != null && (paramTy is SemaType.Ptr || paramTy is SemaType.Addr)
        if (sym.isFfi && paramIsView) {
            // ffi 视图参数(静态界/动态界):接受同通道(&[T, n]↔&[T, n] / Addr↔Addr)
            // 同元素的任意界实参(动态界/静态界互认);担保降级(&[T, n]→*[T, n])
            // 必须显式 bitcast;界与长度参数的适配由编译期可证点名 + 运行期 trap 分担。
            val (argTy, eff) = probeEffects { expr(arg) }
            argEffectCounts += eff
            // 存储中立纪律:裸托管数组(非视图)不得跨 FFI——点名物化。
            if (argTy is SemaType.Array && argTy.dynBound == null) {
                diagnostics.error(
                    Category.Type, arg.span,
                    "托管数组(${TypeDisplay.type(argTy)})不得直接跨 FFI(逻辑层不承诺物理连续):先 view(数组, n) 物化成 [[n]${TypeDisplay.type(argTy.elem)}] 视图再传",
                )
            } else {
                val argArr = argTy.viewArray
                val sameLane = (paramTy is SemaType.Ptr && argTy is SemaType.Ptr &&
                    paramTy.volatile == argTy.volatile && paramTy.atomic == argTy.atomic) ||
                    (paramTy is SemaType.Addr && argTy is SemaType.Addr)
                if (argArr == null || argArr.elem != dynViewArr!!.elem || !sameLane) {
                    expect(arg.span, paramTy, argTy)
                } else {
                    checkDynViewFit(dynViewArr, argArr, args, arg.span)
                }
            }
        } else {
            val (argTy, eff) = probeEffects { expr(arg, expected = paramTy) }
            argEffectCounts += eff
            expect(arg.span, paramTy, argTy)
        }
        argumentAccess.removeLast()
        // ffi 指针权限契约(阶段 2,调用点匹配):@writable 要求实参可写绑定;
        // @notAlias 实参收集到 [ptrArgs],循环后统一做别名比对。
        if (sym.isFfi && (paramTy is SemaType.Ptr || paramTy is SemaType.Addr)) {
            val ffiDecl = sym.decl as? FunDecl
            val perms = ffiDecl?.params?.getOrNull(argIndex)?.annotations
                ?.filter { it.name in PERMISSION_ANNOTATIONS }
                ?.map { it.name }
                ?.toSet()
                ?: emptySet()
            ptrArgs += arg to ("notAlias" in perms)
            if ("writable" in perms) {
                var name = arg
                while (name is GroupExpr) name = name.inner
                val symbol = (name as? NameExpr)?.symbol
                val writable = when (symbol) {
                    is LocalSymbol -> symbol.kind != BindKind.Val
                    is ParamSymbol -> symbol.kind != BindKind.Val
                    else -> false
                }
                if (!writable) {
                    val shown = (name as? NameExpr)?.name ?: arg.toString()
                    diagnostics.error(
                        Category.Alias, arg.span,
                        "@writable 实参必须是可写绑定($shown 是 val/常量,被调方会写入其指向的数据)",
                    )
                }
            }
        }
        if (paramKind == BindKind.Inout) {
            var name = arg
            while (name is GroupExpr) name = name.inner
            if (name !is NameExpr) diagnostics.error(Category.Alias, arg.span, "inout 参数必须是变量名")
            else {
                val symbol = name.symbol
                val writable = when (symbol) {
                    is LocalSymbol -> symbol.kind != BindKind.Val
                    is ParamSymbol -> symbol.kind != BindKind.Val
                    else -> false
                }
                if (!writable) diagnostics.error(
                    Category.Alias, arg.span, "inout 实参必须是可写绑定，不能传入 val 或常量"
                )
                // pin 作用域内禁止将 pinned 变量传给 inout 参数(写回要求地址稳定)。
                if (symbol != null && symbol in pinned) {
                    diagnostics.error(
                        Category.Alias, arg.span,
                        "pin 作用域内禁止将 '${name.name}' 传给 inout 参数：地址必须保持稳定"
                    )
                }
                if (symbol != null) {
                    access.writes.add(symbol)
                    argumentAccess.forEach { it.writes.add(symbol) }
                    // inout 写回路径:var 绑定经此被写,豁免 var-never-written 警告
                    writtenSymbols += symbol
                    invalidateSymbolFlow(symbol)
                }
            }
        }
        if (access.reads.any { it in previous.writes } || access.writes.any { it in previous.reads || it in previous.writes }) {
            diagnostics.error(
                Category.Alias, arg.span, "调用实参存在重叠读写：同一绑定不能在多个实参中同时读写或写回"
            )
        }
        previous.reads.addAll(access.reads)
        previous.writes.addAll(access.writes)
    }
    // @notAlias 别名比对:notAlias 实参的符号不得与其它指针实参的符号相同——
    // 同符号即别名(保守精确,同变量必是别名);非名字实参(表达式)视为未知,
    // 不判(不误报)。
    val notAliasArgs = ptrArgs.filter { it.second }
    if (notAliasArgs.isNotEmpty()) {
        val symbolCounts = HashMap<Symbol, Int>()
        val symbolNames = HashMap<Symbol, String>()
        for ((arg, _) in ptrArgs) {
            var name = arg
            while (name is GroupExpr) name = name.inner
            val symbol = (name as? NameExpr)?.symbol ?: continue
            symbolCounts[symbol] = (symbolCounts[symbol] ?: 0) + 1
            symbolNames.putIfAbsent(symbol, (name as NameExpr).name)
        }
        for ((arg, _) in notAliasArgs) {
            var name = arg
            while (name is GroupExpr) name = name.inner
            val symbol = (name as? NameExpr)?.symbol ?: continue
            val count = symbolCounts[symbol] ?: continue
            if (count > 1) {
                diagnostics.error(
                    Category.Alias, arg.span,
                    "@notAlias 实参 ${(name as NameExpr).name} 与其他指针实参别名(同一变量出现 $count 次),违反别名性权限",
                )
            }
        }
    }
    // 实参兄弟效果:≥2 个含副作用的实参并列 → 建议一行一个(先 val 绑定再传参)。
    if (argEffectCounts.count { it >= 1 } >= 2) {
        warnSiblingEffects(expr.span, "同一调用并列了 ${argEffectCounts.sum()} 个副作用实参,建议一行一个:先 val 绑定各效果再传参")
    }
    // 自动失败传播生效时,调用呈现为成功类型(ok);标记的 or 类型留在 autoFail 供 Desugar。
    return autoFailGated ?: fn.ret
}

/**
 * ffi `&[T, n]` 实参的编译期适配分析:实参视图的界(静态界可知)与长度参数
 * 的实参值(字面量可知)都可证明时,违约(界 < 长度或负长度)编译期点名;
 * 否则交给下降层在调用边界发运行期 trap。
 */
private fun Check.checkDynViewFit(
    paramArr: SemaType.Array,
    argArr: SemaType.Array,
    args: List<StandardExpr>,
    span: Span,
) {
    val bound = paramArr.dynBound as? DynBound.Ffi ?: return
    val nLit = (args.getOrNull(bound.index) as? IntLit)?.value?.toInt() ?: return
    if (nLit < 0) {
        diagnostics.error(Category.Type, span, "长度参数 ${bound.name} 不能为负(得到 $nLit)")
        return
    }
    val k = argArr.size ?: return
    if (k < nLit) {
        diagnostics.error(
            Category.Type, span,
            "实参视图的界 $k 小于长度参数 ${bound.name} = $nLit(ffi 契约要求视图至少 ${bound.name} 个元素)",
        )
    }
}

internal fun Check.functionValueCall(
    expr: CallExpr, fn: SemaType.Fun, args: List<StandardExpr>, allowImmediate: Boolean
): SemaType {
    if (fn.color == Color.Act) noteActEffect(expr.span, "fun 不能调用 act（函数值）", site = expr)
    if (currentColor == Color.Def && fn.color != Color.Def) {
        diagnostics.error(Category.Effect, expr.span, "def 只能调用 def 函数（函数值是 ${labelOf(fn.color)}）")
    }
    val autoFailGated =
        immediateUseGate(expr, fn.immediate, fn.ret as? SemaType.Or, allowImmediate, expr.span)
    if (args.size != fn.params.size) {
        diagnostics.error(Category.Type, expr.span, "函数值期望 ${fn.params.size} 个参数")
    }
    args.zip(fn.params).forEach { (arg, paramTy) ->
        expect(arg.span, paramTy, expr(arg, expected = paramTy))
    }
    return autoFailGated ?: fn.ret
}

/** 剥掉括号层(GroupExpr),得到承载实际操作的节点。 */
internal fun unwrapGroup(expr: StandardExpr): StandardExpr = if (expr is GroupExpr) unwrapGroup(expr.inner) else expr

/**
 * receiver 名是否可作为限定名的类型段:变体/表类型(lookupQuiet 的兜底链
 * 含类型表,类型名解析得到 VariantTypeSymbol),或未解析时的 Result(builtin
 * 走 resolveType 专用分支,不在符号表)与表 enum 类型(enumTables 不在兜底链)。
 * 值/函数绑定遮蔽时返回 false——限定名让位给普通字段/调用路径。
 */
internal fun Check.isQualifiedTypeName(name: String, sym: Symbol?): Boolean =
    sym is VariantTypeSymbol || (sym == null && (name == "Result" || name in enumTables))

/**
 * 类型成员限定调用:Type.member(args)。
 *
 * - `Result`(builtin 树的参数化内建):ok/err 构造器走 [resultExpr]
 *   (期望类型给构造上下文);
 * - 用户 variant/enum 表类型:成员按全局变体表解析(限定消歧——成员的
 *   variantTypeName 必须就是该类型),callee 重写为裸名+符号,复用
 *   [variantCall] 路径;
 * - 返回 null 表示 receiver 不是可限定的类型名(调用方落回模块别名/
 *   契约/UFCS 路径)。receiver 无值绑定遮蔽由调用方保证(lookupQuiet 探查)。
 */
internal fun Check.typeQualifiedCall(
    typeName: String,
    member: String,
    call: CallExpr,
    expected: SemaType?,
): SemaType? {
    if (typeName == "Result") {
        if (member !in setOf("ok", "err")) {
            diagnostics.error(Category.Name, call.span, "Result 的构造器是 ok/err,没有 $member")
            call.args.forEach { expr(it) }
            return SemaType.Error
        }
        // callee 语义由 resultCtor 标记承载(Desugar → CoreResultExpr);
        // 检查逻辑复用 resultExpr(临时节点仅为取其管线)。
        call.resultCtor = member
        return resultExpr(ResultExpr("Result", member, call.args, call.span), expected)
    }
    variantTypes[typeName] ?: enumTables[typeName] ?: return null
    val sym = variantOf(typeName, member)
    if (sym == null) {
        diagnostics.error(Category.Name, call.span, "变体 $typeName 没有成员 $member")
        call.args.forEach { expr(it) }
        return SemaType.Error
    }
    // callee 重写为成员裸名(携带符号):后续按既有符号分派处理(variantCall)。
    call.callee = NameExpr(sym.name, call.span).also { it.symbol = sym }
    return variantCall(sym, call, call.args)
}

/**
 * 类型成员限定值引用:Type.member(非调用位)。
 *
 * 无载荷变体/表行成员 → 重写为名字引用(与模块常量 alias.E 同款的
 * asNameRef 机制,Desugar 按名产出);有载荷成员与 Result 构造器点名
 * "构造须调用"。返回 null 表示 receiver 不是类型名(落回字段访问路径)。
 */
internal fun Check.typeMemberRef(expr: FieldExpr, typeName: String): SemaType? {
    if (typeName == "Result") {
        diagnostics.error(Category.Name, expr.span, "Result.${expr.field} 是构造器,需要调用:Result.${expr.field}(载荷)")
        return SemaType.Error
    }
    variantTypes[typeName] ?: enumTables[typeName] ?: return null
    val sym = variantOf(typeName, expr.field)
    if (sym == null) {
        diagnostics.error(Category.Name, expr.span, "$typeName 没有成员 ${expr.field}")
        return SemaType.Error
    }
    if (sym.payload != null) {
        diagnostics.error(
            Category.Name, expr.span,
            "${typeName}.${sym.name} 带载荷,构造须调用:${typeName}.${sym.name}(载荷)",
        )
        return SemaType.Error
    }
    // 重写为名字引用:receiver 承载成员名与符号,fieldSpan 供悬停/跳转。
    expr.receiver = NameExpr(sym.name, expr.fieldSpan ?: expr.span).also {
        it.symbol = sym
        it.type = sym.type
    }
    expr.asNameRef = true
    return sym.type
}

/** 限定的静态成员 owner:receiver 是 `alias.T`(模块别名成员)且解析到可持有静态成员的
 *  类型时,返回其内部名;其余返回 null(调用方落回字段访问路径)。值名遮蔽别名时不算
 *  (与 `alias.E` 常量访问同一判定)。`::dep.A.a` 是整条路径折成的单个 [GlobalPathExpr],
 *  由表达式分派里的 [staticPathRef] 处理。 */
internal fun Check.qualifiedStaticOwner(receiver: StandardExpr): String? {
    if (receiver !is FieldExpr) return null
    val alias = (receiver.receiver as? NameExpr)?.name ?: return null
    if (lookupQuiet(alias) != null || fileImport(alias) == null) return null
    return (moduleMember(fileImport(alias)!!, receiver.field) as? ModuleMember.Visible)?.internal
        ?.takeIf { isStaticOwner(it) }
}

/** `::dep.A.a`:全局根路径的静态成员形态——前面的段是类型([ownerInternal]),末段是成员。
 *  引用重写为名字引用(与 [staticMemberRef] 同款,挂在 [GlobalPathExpr.replacement] 上)。 */
internal fun Check.staticPathRef(expr: GlobalPathExpr, ownerInternal: String): SemaType {
    val member = expr.segments.last()
    val sym = staticMembers[ownerInternal]?.get(member)
    if (sym == null) {
        diagnostics.error(Category.Name, expr.span, "${ownerInternal.sourceName()} 没有静态成员 $member")
        return SemaType.Error
    }
    if (!staticMemberVisible(sym)) {
        diagnostics.error(Category.Name, expr.span, staticAccessMessage(ownerInternal.sourceName(), member, sym))
        return SemaType.Error
    }
    val carrier = NameExpr(member, expr.span).also {
        it.symbol = sym
        it.type = sym.type
    }
    expr.replacement = FieldExpr(carrier, member, expr.span).also { it.asNameRef = true }
    return constRefType(carrier, sym)
}

/**
 * 静态成员访问:`A.a` / `lib.A.a`([ownerInternal] 是 owner 的内部名;`::dep.A.a` 见
 *  [staticPathRef])。
 *
 * 成员挂在 owner 的静态成员表([Check.staticMembers]),与实例字段分表。引用重写为
 * 名字引用(receiver 承载成员名与常量符号,Desugar 按名产出 `def.const.<owner>.<成员>`),
 * 类型与纪律经 [constRefType]——与顶层常量引用同一条路(链接期分级/前向引用/依赖边)。
 * 可见性按声明处的三级别取舍(docs/name-system.md §8.1):同文件恒可见;跨文件
 * `pub` 可见、包内可见须同包、`prv` 不可见。
 */
internal fun Check.staticMemberRef(expr: FieldExpr, ownerInternal: String): SemaType {
    val owner = ownerInternal.sourceName()
    val sym = staticMembers[ownerInternal]?.get(expr.field)
    if (sym == null) {
        diagnostics.error(Category.Name, expr.span, "$owner 没有静态成员 ${expr.field}")
        return SemaType.Error
    }
    if (!staticMemberVisible(sym)) {
        diagnostics.error(Category.Name, expr.span, staticAccessMessage(owner, expr.field, sym))
        return SemaType.Error
    }
    // 重写为名字引用:receiver 承载成员名与符号,fieldSpan 供悬停/跳转。
    val carrier = NameExpr(expr.field, expr.fieldSpan ?: expr.span).also {
        it.symbol = sym
        it.type = sym.type
    }
    expr.receiver = carrier
    expr.asNameRef = true
    return constRefType(carrier, sym)
}

/** 仅供 as Result 判断操作数是否真的是立即处理型调用。 */
internal fun Check.immediateCall(expr: StandardExpr): Boolean {
    val call = unwrapGroup(expr) as? CallExpr ?: return false
    val fnTy = when (val callee = unwrapGroup(call.callee)) {
        is NameExpr -> lookupQuiet(callee.name)?.type as? SemaType.Fun
        is FieldExpr -> lookupQuiet(callee.field)?.type as? SemaType.Fun
        else -> null
    }
    return fnTy?.immediate == true
}
