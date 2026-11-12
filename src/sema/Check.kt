package lumos.sema

import lumos.builtin.BuiltinTree
import lumos.builtin.BuiltinTypes
import lumos.ast.*
import lumos.ast.standard.*
import lumos.diag.Category
import lumos.diag.DiagnosticBag
import lumos.diag.Span
import java.util.*
import kotlin.collections.*

/**
 * Surface 语义检查(名字/类型/效果/错误处理/别名/字符)。
 *
 * [check] 分三个相位:[registerDecls] 声明注册(重复名、变体载荷域) →
 * [inferConstTypes] 顶层 val 类型推导 → [checkDecls] 声明体检查(struct 字段域、
 * 函数体、常量初值)。本类按层拆成同包扩展文件:声明 CheckDecl.kt、
 * 语句 CheckStmt.kt、表达式 CheckExpr.kt、调用 CheckCall.kt、类型解析 CheckType.kt;
 * 状态字段、相位驱动与作用域/符号管道留在本文件。
 */
/** 内建函数名录(符号本体;BuiltinTree 是根,Check.functions 里的是预导入别名物化)。 */
internal val builtinFuncSymbols: Map<String, BuiltinSymbol> by lazy {
    val m = mutableMapOf<String, BuiltinSymbol>()
    m["print"] = BuiltinSymbol(
    "print",
    SemaType.Fun(listOf(SemaType.I32), SemaType.Unit, Color.Act),
    )
    m["array"] = BuiltinSymbol(
    "array",
    SemaType.Fun(listOf(SemaType.I32), SemaType.Array(SemaType.I32), Color.Fun),
    )
    m["len"] = BuiltinSymbol(
    "len",
    SemaType.Fun(listOf(SemaType.Array(SemaType.I32)), SemaType.I32, Color.Fun),
    )
    m["codepoint"] = BuiltinSymbol(
    "codepoint",
    SemaType.Fun(listOf(SemaType.Char), SemaType.I32, Color.Fun),
    )
    m["chr"] = BuiltinSymbol(
    "chr",
    SemaType.Fun(listOf(SemaType.I32), SemaType.Char, Color.Fun),
    )
    for ((n, sig) in listOf(
    "abs" to SemaType.Fun(listOf(SemaType.I32), SemaType.I32, Color.Fun),
    "min" to SemaType.Fun(listOf(SemaType.I32, SemaType.I32), SemaType.I32, Color.Fun),
    "max" to SemaType.Fun(listOf(SemaType.I32, SemaType.I32), SemaType.I32, Color.Fun),
    "substr" to SemaType.Fun(listOf(SemaType.Str, SemaType.I32, SemaType.I32), SemaType.Str, Color.Fun),
    "upper" to SemaType.Fun(listOf(SemaType.Str), SemaType.Str, Color.Fun),
    "lower" to SemaType.Fun(listOf(SemaType.Str), SemaType.Str, Color.Fun),
    "trim" to SemaType.Fun(listOf(SemaType.Str), SemaType.Str, Color.Fun),
    "starts_with" to SemaType.Fun(listOf(SemaType.Str, SemaType.Str), SemaType.Bool, Color.Fun),
    "ends_with" to SemaType.Fun(listOf(SemaType.Str, SemaType.Str), SemaType.Bool, Color.Fun),
    "push" to SemaType.Fun(
    listOf(SemaType.Array(SemaType.I32), SemaType.I32),
    SemaType.Array(SemaType.I32), Color.Fun,
    ),
    "find" to SemaType.Fun(listOf(SemaType.Str, SemaType.Str), SemaType.I32, Color.Fun),
    "contains" to SemaType.Fun(listOf(SemaType.Str, SemaType.Str), SemaType.Bool, Color.Fun),
    "slice" to SemaType.Fun(
    listOf(SemaType.Array(SemaType.I32), SemaType.I32, SemaType.I32),
    SemaType.Array(SemaType.I32), Color.Fun,
    ),
    "parse" to SemaType.Fun(listOf(SemaType.Str), SemaType.I32, Color.Fun),
    "concat" to SemaType.Fun(
    listOf(SemaType.Array(SemaType.I32), SemaType.Array(SemaType.I32)),
    SemaType.Array(SemaType.I32), Color.Fun,
    ),
    )) {
    m[n] = BuiltinSymbol(n, sig as SemaType.Fun)
    }
    m["bytes"] = BuiltinSymbol(
    "bytes",
    SemaType.Fun(listOf(SemaType.Str), SemaType.Array(SemaType.I32), Color.Fun),
    )
    m["str"] = BuiltinSymbol(
    "str",
    SemaType.Fun(listOf(SemaType.Char), SemaType.Str, Color.Fun),
    )
    m["is_ascii"] = BuiltinSymbol(
    "is_ascii",
    SemaType.Fun(listOf(SemaType.Char), SemaType.Bool, Color.Fun),
    )
    m
}

class Check(internal val diagnostics: DiagnosticBag) {

    internal val structs = mutableMapOf<String, StructSymbol>()
    internal val variantTypes = mutableMapOf<String, VariantTypeSymbol>()
    internal val enumTables = mutableMapOf<String, EnumDecl>()
    internal val marks = mutableMapOf<String, MarkSymbol>()
    internal val variants = mutableMapOf<String, VariantSymbol>()
    internal val functions = mutableMapOf<String, Symbol>()

    // ---- 契约层(§15):身份集合的注册、类型能力集与实现名录 ----
    /** 契约名 → 声明(v1 无命名空间;命名空间落地时键升为段列表路径)。 */
    internal val contracts = mutableMapOf<String, ContractDecl>()
    /** 契约名 → 集合计算后的身份全集(自身 ∪ 依赖;SC 别名等价自然收敛)。 */
    internal val contractSets = mutableMapOf<String, Set<ContractIdentity>>()
    /** 类型 → 能力集(该类型实现的身份;同名双身份可共存,方法式调用时点名)。 */
    internal val capabilitySets = mutableMapOf<SemaType, MutableSet<ContractIdentity>>()
    /** 身份 → (接收者类型 → 实现 FunSymbol)。限定式调用按首实参类型取实现。 */
    internal val impls = mutableMapOf<ContractIdentity, MutableMap<SemaType, FunSymbol>>()
    /** 契约签名解析中(Self 只在该上下文解析为占位类型)。 */
    internal var resolvingContractSig = false

    /** 全体能力函数名(方法式调用预过滤;registerImpl 维护)。 */
    internal val capabilityNames = mutableSetOf<String>()

    /** 泛型函数约束(函数名 → 参数名 → 需求集身份;符号化检查与实例化判定共用)。 */
    internal val genericFunConstraints = mutableMapOf<String, Map<String, Set<ContractIdentity>>>()
    internal val constants = mutableMapOf<String, ConstSymbol>()
    internal val scopes = ArrayDeque<MutableMap<String, Symbol>>()
    internal var currentColor = Color.Fun
    internal var currentFun: FunDecl? = null
    internal var currentReturn: SemaType = SemaType.Unit
    internal var loopDepth = 0

    /** 当前函数/lambda 内处于作用域的循环标签（与 loopDepth 同层，未命名循环为 null）。 */
    internal val loopLabels = ArrayDeque<String?>()
    internal val unusedResults = IdentityHashMap<Symbol, Span>()


    internal val lambdaCtxs = ArrayDeque<LambdaCtx>()


    internal val argumentAccess = ArrayDeque<Access>()

    /** 待物化绑定:伪类型(int/uint)符号 → 绑定值表达式;物化引擎见 CheckExpr.kt。
     *  身份键:LocalSymbol 是 data class 且物化会改 type(参与 hashCode),
     *  值键会在改型后错位 miss。 */
    internal val pendingInts = IdentityHashMap<Symbol, StandardExpr>()

    /** 符号 → 捕获它的 Capture 记录(伪值物化时同步回写捕获类型);身份键同理。 */
    internal val capturesOf = IdentityHashMap<Symbol, MutableList<Capture>>()

    /** 泛型函数名录(名 → 声明);调用走 genericCall 推断通道,不进普通函数表。 */
    internal val genericFuns = LinkedHashMap<String, FunDecl>()

    /** 泛型 struct 模板名录(名 → 声明);实例化见 GenericStruct.kt。 */
    internal val genericStructs = LinkedHashMap<String, StructDecl>()

    /** struct 实例化声明(修饰名 → 具体声明);check() 末尾并入 program.decls。 */
    internal val structInstantiations = LinkedHashMap<String, StructDecl>()

    /** 具体实例化登记(修饰名 → 绑定);符号化体检查之外,单态化通道消费。 */
    internal val genericInstantiations = LinkedHashMap<String, Pair<FunDecl, List<SemaType>>>()

    /** 正在符号化检查的泛型声明的类型参数名(resolveType 把它们解析为 Var)。 */
    internal var genericTypeParams: Set<String> = emptySet()

    /** 最近一次泛型调用的期望通道是否绑定了此前未定的类型参数(同型 as 警告豁免依据)。 */
    internal var lastGenericExpectBound = false


    fun check(p: Program): Program {
        fileModules = @Suppress("UNCHECKED_CAST") (p.fileModules as? Map<String, lumos.parse.FileModule>)
            ?: emptyMap()
        // 注入 CastErr(as? 的错误类型;保留名,用户同名声明会被重复检查拦截)。
        val program = p.copy(
            decls = listOf<Decl>(
                VariantTypeDecl(
                    "CastErr",
                    listOf(VariantDecl("overflow", null, Span.none)),
                    Span.none
                ),
                VariantTypeDecl(
                    "ParseErr",
                    listOf(VariantDecl("invalid", null, Span.none)),
                    Span.none
                ),
            ) + p.decls
        )
        // 预导入物化:内建符号进函数名录(用户同名声明 = shadow 覆盖,
        // 真内建经 %% 路径恒可达——符号本体在 builtinFuncSymbols/BuiltinTree)。
        functions.putAll(builtinFuncSymbols)
        // 名录派生回填:UFCS 下降分派的单一名录(见 BuiltinRegistry)。
        BuiltinRegistry.reset(functions.filterValues { it is BuiltinSymbol }.keys)
        // as? 的内建错误类型(保留名):注入为普通 variant,走全部既有管道
        // (flat 判定、or/fail/match、Result 下降)。
        registerDecls(program)
        inferConstTypes(program)
        checkDecls(program)
        validateNonLocalReturns(program)
        // 类型表暴露给消费方(LSP 类型名悬停/跳转)。
        program.typeSymbols.putAll(BuiltinTypes.symbols())
        program.typeSymbols.putAll(structs)
        program.typeSymbols.putAll(variantTypes)
        program.typeSymbols.putAll(marks)
        // 泛型 struct 实例化声明并入:Layout/下降按具体声明工作。
        return if (structInstantiations.isEmpty()) program
        else program.copy(decls = program.decls + structInstantiations.values.toList())
    }

    internal fun checkFun(decl: FunDecl) {
        validateAnnotations(decl.annotations)
        currentColor = decl.color
        currentFun = decl
        currentReturn = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
        push()
        for (p in decl.params) {
            if (decl.color == Color.Fun && p.kind == BindKind.Mut) {
                diagnostics.error(Category.Effect, p.span, "fun 不能接收 mut")
            }
            if (decl.color == Color.Def && p.kind != BindKind.Val) {
                diagnostics.error(Category.Effect, p.span, "def 只接受 val 参数")
            }
            val pty = resolveType(p.type)
            if (p.kind == BindKind.Mut && pty is SemaType.Or) {
                diagnostics.error(Category.Result, p.span, "Result 不支持 mut 别名")
            }
            requireMarkVal(p.kind, pty, p.span)
            define(ParamSymbol(p.name, pty, p.kind), p.span)
        }
        block(decl.body)
        // 函数体末尾兜底:未接触具体类型的整型伪值按值域梯子凝固
        // (Core/Low 永远见不到伪类型)。
        materializePending()
        pop()
        currentFun = null
    }

    internal fun block(block: Block) {
        push()
        for (stmt in block.stmts) stmt(stmt)
        pop()
    }

    internal fun define(symbol: Symbol, span: Span) {
        symbol.declSpan = span
        val scope = scopes.last()
        if (symbol.name in scope) diagnostics.error(Category.Name, span, "重复的名字 ${symbol.name}")
        scope[symbol.name] = symbol
    }

    internal fun push() = scopes.addLast(mutableMapOf())

    internal fun pop() {
        for (symbol in scopes.removeLast().values) {
            unusedResults.remove(symbol)?.let {
                diagnostics.error(Category.Result, it, "未使用的 Result，请处理、返回或传递结果")
            }
        }
    }

    internal fun lookup(name: String, span: Span): Symbol? {
        val found = lookupScoped(name, span) ?: return null
        return found.first
    }

    internal fun lookupQuiet(name: String): Symbol? {
        for (scope in scopes.asReversed()) scope[name]?.let { return it }
        return fileSymbol(name) ?: functions[name] ?: constants[name] ?: variants[name]
        ?: marks[name] ?: structs[name] ?: variantTypes[name]
    }

    // ---- 文件根语境(名字体系期 2:多文件装载的文件短名/别名/归属) ----
    internal var fileModules: Map<String, lumos.parse.FileModule> = emptyMap()
    internal var currentFileKey: String? = null
    internal var savedFileKey: String? = null

    /** 裸名 → 当前文件的符号:显式短名表 → 通导层 → 内部名 → 平面表。 */
    internal fun fileSymbol(name: String): Symbol? {
        val fm = currentFileKey?.let { fileModules[it] } ?: return null
        val explicit = fm.shortNames[name]
        val internal = explicit ?: fm.globNames[name].let { g ->
            when (g) {
                null -> null
                lumos.parse.FileModule.GLOB_CONFLICT -> return lumos.ast.GlobConflictSymbol
                else -> g
            }
        } ?: return null
        return functions[internal] ?: constants[internal] ?: variants[internal] ?: marks[internal]
        ?: structs[internal] ?: variantTypes[internal]
    }

    /** 当前文件的导入别名 → 目标模块;非别名返回 null。 */
    internal fun fileImport(alias: String): lumos.parse.FileModule? =
        currentFileKey?.let { k -> fileModules[k]?.imports?.get(alias)?.let { fileModules[it] } }

    /** 内部名的归属文件键(mN$x 按 N 找装载文件;入口名归入口)。 */
    internal fun ownerFileOf(name: String): String? {
        val entry = fileModules.values.firstOrNull { it.isEntry } ?: return null
        if (!name.startsWith('m')) return entry.path
        val dollar = name.indexOf('$')
        if (dollar <= 1) return entry.path
        val idx = name.substring(1, dollar).toIntOrNull() ?: return entry.path
        return fileModules.values.firstOrNull { it.index == idx }?.path
    }

    /** 同时返回找到符号的作用域层数（0 = 最外层）；用于识别 lambda 捕获。 */
    internal fun lookupScoped(name: String, span: Span): Pair<Symbol, Int>? {
        val indices = scopes.indices.reversed()
        for (i in indices) {
            scopes[i][name]?.let { return it to i }
        }
        // 文件根:显式短名表(含私有)→ 通导层;通导冲突在使用点点名。
        fileSymbol(name)?.let {
            if (it === lumos.ast.GlobConflictSymbol) {
                diagnostics.error(
                    Category.Name, span,
                    "名称 $name 来自多个通配导入,请用限定式(别名.成员)",
                )
                return null
            }
            return it to -1
        }
        functions[name]?.let { return it to -1 }
        constants[name]?.let { return it to -1 }
        variants[name]?.let { return it to -1 }
        marks[name]?.let { return it to -1 }
        structs[name]?.let { return it to -1 }
        variantTypes[name]?.let { return it to -1 }
        diagnostics.error(Category.Name, span, "未定义的名字 $name")
        return null
    }

    internal fun expect(span: Span, expected: SemaType, actual: SemaType) {
        if (expected == SemaType.Error || actual == SemaType.Error) return
        if (actual is SemaType.Or && expected !is SemaType.Or) {
            diagnostics.error(Category.Result, span, "必须用 or 处理错误")
            return
        }
        if (expected == actual) return
        if (expected is SemaType.Fun && actual is SemaType.Fun) {
            if (expected.params == actual.params && expected.ret == actual.ret && expected.immediate == actual.immediate) {
                if (expected.color == Color.Act && actual.color == Color.Fun) return
                if (expected.color == Color.Fun && actual.color == Color.Act) {
                    diagnostics.error(Category.Effect, span, "fun 不能调用 act：act 函数值不能用于 fun 位置")
                    return
                }
            }
            diagnostics.error(Category.Type, span, "函数类型不匹配：期望 $expected，实际 $actual")
            return
        }
        diagnostics.error(Category.Type, span, "类型不匹配：期望 $expected，实际 $actual")
    }

    internal fun expectReturn(span: Span, actual: SemaType) {
        val expected = currentReturn
        if (expected is SemaType.Or && actual == expected.ok) return
        expect(span, expected, actual)
    }

    /**
     * act 效果的统一入口：在 lambda 体内只把该 lambda 提升为 act；
     * 在具名 fun 体内仍按颜色规则报错。
     */
    internal fun noteActEffect(span: Span, message: String) {
        val ctx = lambdaCtxs.lastOrNull()
        if (ctx != null) ctx.color = Color.Act
        else if (currentColor != Color.Act) diagnostics.error(Category.Effect, span, message)
    }

    internal fun labelOf(color: Color): String = when (color) {
        Color.Def -> "def"
        Color.Fun -> "fun"
        Color.Act -> "act"
    }

    internal fun noteCapture(sym: Symbol, scopeIndex: Int, span: Span) {
        if (sym !is LocalSymbol && sym !is ParamSymbol) return
        val innermost = lambdaCtxs.lastOrNull() ?: return
        if (scopeIndex >= innermost.baseScopeDepth) return
        val kind = if (sym is LocalSymbol) sym.kind else (sym as ParamSymbol).kind
        if (kind != BindKind.Val) {
            if (innermost.captures.values.none { it.symbol === sym }) {
                diagnostics.error(Category.Unimplemented, span, "lambda 只能捕获 val 绑定")
            }
            return
        }
        // 内层 lambda 捕获的绑定也必须沿所有外层 lambda 传递，否则闭包构造时拿不到值。
        for (ctx in lambdaCtxs) {
            if (scopeIndex < ctx.baseScopeDepth && ctx.captures.values.none { it.symbol === sym }) {
                val cap = Capture(sym.name, sym.type, false, sym, span)
                ctx.captures[sym] = cap
                capturesOf.getOrPut(sym) { mutableListOf() }.add(cap)
            }
        }
    }

}


/** lambda 检查上下文(leave/return 的目标与退出类型合并现场)。 */
internal class LambdaCtx(
    val expr: LambdaExpr,
    val baseScopeDepth: Int,
    val parent: LambdaCtx?,
    /** lambda 标签（`name@{ ... }`）；`leave@name` 据此定位。 */
    val label: String? = null,
    var color: Color = Color.Fun,
    var retType: SemaType? = null,
    var hasReturn: Boolean = false,
    var hasFail: Boolean = false,
    val captures: MutableMap<Symbol, Capture> = IdentityHashMap(),
)

/** 参数读写追踪(别名/逃逸分析的现场)。 */
internal class Access {
    val reads: MutableSet<Symbol> = Collections.newSetFromMap(IdentityHashMap())
    val writes: MutableSet<Symbol> = Collections.newSetFromMap(IdentityHashMap())
}
