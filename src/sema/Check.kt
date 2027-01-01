package lumos.sema

import lumos.builtin.BuiltinTypes
import lumos.builtin.withSpan
import lumos.ast.*
import lumos.pipeline.Phase
import lumos.project.ProjectContext
import lumos.standard.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.CompileError
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintSettings
import lumos.shared.diag.LintLevel
import lumos.shared.diag.Severity
import lumos.shared.diag.Span
import java.util.*
import kotlin.collections.*
import lumos.shared.identitySet

/**
 * Surface 语义检查(名字/类型/效果/错误处理/别名/字符)。
 *
 * [check] 分三个相位:[registerDecls] 声明注册(重复名、变体载荷域) →
 * [inferConstTypes] 顶层 val 类型推导 → [checkDecls] 声明体检查(struct 字段域、
 * 函数体、常量初值)。本类按层拆成同包扩展文件：声明 CheckDecl.kt、
 * 语句 CheckStmt.kt、表达式 CheckExpr.kt、调用 CheckCall.kt、类型解析 CheckType.kt;
 * 状态字段、相位驱动与作用域/符号管道留在本文件。
 */
class Check(
    internal val diagnostics: DiagnosticBag,
    internal val lint: LintSettings = LintSettings(),
    /** 编译目标(默认宿主);架构相关内建(syscall)的门禁读数。 */
    internal val target: lumos.shared.target.Target = lumos.shared.target.Target.host(),
    /** 需求驱动调度器(账本/依赖边;null = 纯检查通道不建账,行为同旧)。 */
    internal val scheduler: lumos.pipeline.Scheduler? = null,
    /** 目标后端:ffi 声明的签名域按它核对(原生:C ABI;JVM:JVM 绑定)。默认原生。 */
    internal val backend: lumos.shared.target.Backend = lumos.shared.target.Backend.Native,
) {

    internal val structs = mutableMapOf<String, StructSymbol>()
    internal val pendingFloatLiterals = IdentityHashMap<FloatLit, String?>()

    /** 深层身份分析的顶层确定结果；递归中间结果不入缓存，见 IdentityAnalysis.kt。 */
    internal val identityAnalysisCache = mutableMapOf<SemaType, IdentityAnalysis>()

    companion object {
        /**
         * prelude 直连内建的惰性装载(幂等):parse + Check 一次,
         * `@runtime(%%path)` 的路径绑定注册进 [lumos.builtin.BuiltinPrelude.pathFuns]。
         * prelude 源是编译器资源——出错即编译器事故(发布前测试兜底),
         * 诊断不进用户输出。
         */
        /** prelude 装载锁:LSP 补全线程与后台诊断线程可能并发首次装载。 */
        private val preludeLock = Any()

        /** 装载进行中(防递归:ensurePrelude 内部的 Check 会再触发 check() 开头的本函数)。 */
        @Volatile
        private var loading = false

        private fun ensurePrelude() {
            if (lumos.builtin.BuiltinPrelude.loaded) return
            // 双检锁:并发首次装载只有一个线程执行,另一个等锁后见 loaded 即返
            // 回——否则 pathFuns 的读-改-写(CheckDecl 注册)非原子,decls 与
            // pathFuns 可能来自两次不同装载尝试(符号两套、与 Core 物化错位)。
            // loading 标志同时挡住装载内部 Check 的递归触发(同线程重入无死锁)。
            synchronized(preludeLock) {
                if (lumos.builtin.BuiltinPrelude.loaded || loading) return
                loading = true
                try {
                    ensurePreludeInner()
                } finally {
                    loading = false
                }
            }
        }

        private fun ensurePreludeInner() {
            // loaded 置位在全部成功之后:资源/parse/检查的中途异常允许下次重试
            // (loading 挡住装载内部 Check 的递归触发)。
            val src = Check::class.java.getResourceAsStream("/runtime/prelude_text.lm")
                ?.readBytes()?.toString(Charsets.UTF_8)
                ?: error("内建 prelude 资源缺失: /runtime/prelude_text.lm")
            val bag = DiagnosticBag()
            val program = try {
                lumos.standard.parse.Parse.parse(src, "runtime://prelude_text.lm", bag)
            } catch (e: CompileError) {
                error("内建 prelude 编译失败(编译器事故): ${e.message}")
            }
            if (bag.hasErrors) {
                error("内建 prelude 编译失败(编译器事故): ${bag.all.first().message}")
            }
            // declFile 标 runtime:// 来源:shadow 豁免与诊断归属依赖它
            // (prelude 会被 Check 两次——本处注册与用户 program 并入,符号一致)。
            for (d in program.decls) program.declFiles[d] = "runtime://prelude_text.lm"
            Check(bag).check(program)
            // prelude 自身的 sema 错误此前从不检查——失败也照样 loaded=true,
            // 装载退化为半初始化(pathFuns 空而 loaded 置位,永不再试)。
            if (bag.hasErrors) {
                error("内建 prelude 检查失败(编译器事故): ${bag.all.first().message}")
            }
            // 槽赋值在 Check 之后:check() 的 copy 会并入 BuiltinPrelude.decls,
            // 先赋值会让 prelude 声明在同一 program 里出现两份(重复注册)。
            lumos.builtin.BuiltinPrelude.decls = program.decls
            lumos.builtin.BuiltinPrelude.loaded = true
        }
    }

    internal val ffiStructs = mutableMapOf<String, FfiStructDecl>()

    /** ffi 外部符号名登记表(生效名 = @symbol 参数 ?: 声明名 → 首次出现 span),查重。 */
    internal val ffiExternNames = mutableMapOf<String, Span>()

    /** 普通 struct 的隐式 ffi 视图可用性（checkDecls 字段解析后判定并缓存）。 */
    internal val ffiViewCache = mutableMapOf<String, Boolean>()
    internal val ffiViewInProgress = mutableSetOf<String>()
    internal val variantTypes = mutableMapOf<String, VariantTypeSymbol>()
    internal val enumTables = mutableMapOf<String, EnumDecl>()
    internal val marks = mutableMapOf<String, MarkSymbol>()

    /** 不透明外部类型(`opaque Name`):内部名 → 符号(类型是 SemaType.Opaque,不是 struct)。 */
    internal val opaques = mutableMapOf<String, OpaqueSymbol>()

    /** 已绑定的外部名 → 首个使用它的声明,键是 (文件, 外部名):同一文件里一个外部名只绑一次。 */
    internal val opaqueExternOwners = HashMap<Pair<String?, String>, OpaqueDecl>()

    /**
     * 变体成员名 → 符号列表(跨类型同名多值;限定名消歧就位后全局唯一约束
     * 已放松——同类型内不可重名,跨类型合法)。裸名引用在多值时要求限定名。
     */
    internal val variants = mutableMapOf<String, MutableList<VariantSymbol>>()
    internal val functions = mutableMapOf<String, Symbol>()
    /** 函数名 → 形参名表(调用点命名实参的绑定依据;注册期回填)。 */
    internal val funParamNames = mutableMapOf<String, List<String>>()

    /** 按名取全局唯一的变体符号;跨类型同名(多值)返回 null——需限定名/按类型解析。 */
    internal fun uniqueVariant(name: String): VariantSymbol? =
        variants[name]?.takeIf { it.size == 1 }?.first()

    /** 按类型名+成员名取符号(限定名解析;限定消歧的唯一权威路径)。 */
    internal fun variantOf(typeName: String, member: String): VariantSymbol? =
        variants[member]?.find { it.variantTypeName == typeName }

    // ---- 契约层(§15):身份集合的注册、类型能力集与实现名录 ----
    /** 契约名 → 声明(v1 无命名空间;命名空间落地时键升为段列表路径)。 */
    internal val contracts = mutableMapOf<String, ContractDecl>()
    /** 契约名 → 集合计算后的身份全集(自身 ∪ 依赖;SC 别名等价自然收敛)。 */
    internal val contractSets = mutableMapOf<String, Set<ContractIdentity>>()
    /** 契约名 → 函数名 → 方法式默认身份(同名多身份时:default 行指定或沿依赖纯传递而来;
     *  没有记录 = 该名字不能方法式调用,用限定式)。 */
    internal val contractDefaults = mutableMapOf<String, Map<String, ContractIdentity>>()
    /** 类型 → 能力集(该类型实现的身份;同名双身份可共存,方法式调用时点名)。 */
    internal val capabilitySets = mutableMapOf<SemaType, MutableSet<ContractIdentity>>()
    /** 身份 → (接收者类型 → 实现 FunSymbol)。限定式调用按首实参类型取实现。 */
    internal val impls = mutableMapOf<ContractIdentity, MutableMap<SemaType, FunSymbol>>()
    /** 契约签名解析中(Self 只在该上下文解析为占位类型)。 */
    internal var resolvingContractSig = false

    /** `&[T, N]` 动态界解析语境:bitcast 构造位(cast 目标类型)内允许局部绑定捕获。 */
    internal var dynBoundValueScope = false

    /** ffi 签名解析语境:参数名 → 序号(`&[T, n]` 的界链接到长度参数)。 */
    internal var dynBoundParamScope: Map<String, Int>? = null

    /** 全体能力函数名(方法式调用预过滤;registerImpl 维护)。 */
    internal val capabilityNames = mutableSetOf<String>()

    /** 泛型函数约束(函数名 → 参数名 → 需求集身份;符号化检查与实例化判定共用)。 */
    internal val genericFunConstraints = mutableMapOf<String, Map<String, Set<ContractIdentity>>>()
    /** 泛型函数约束的方法式默认(函数名 → 参数名 → 函数名 → 身份):需求集是各约束契约
     *  的并集,默认口径同 [contractDefaults](见 demandDefaults)。 */
    internal val genericFunDefaults = mutableMapOf<String, Map<String, Map<String, ContractIdentity>>>()
    internal val constants = mutableMapOf<String, ConstSymbol>()
    internal val scopes = ArrayDeque<MutableMap<String, Symbol>>()
    internal var currentColor = Color.Fun
    internal var currentFun: FunDecl? = null

    /** 当前上下文的 @rawmem 授予（函数注解；lambda 在其上并集继承）。 */
    internal var activeRawmem = false
    /** 当前上下文是否持有 @syscall 授予(裸系统调用内建的门禁读数)。 */
    internal var activeSyscall = false
    /** 顶层 val 右侧的检查语境:`&f` 在此合法(触发链接期分级),def 域其余位置拒绝。 */
    internal var inConstInit = false
    /** 正在检查初值的常量声明(inConstInit 语境的归属;顶层 val 与静态成员常量):
     *  fnAddr/链接期引用点回填其 linked。 */
    internal var currentConstDecl: ConstDecl? = null
    /** 常量类型推导窗口(inferConstTypes 专属,finally 清空):正在推导的常量声明
     *  与各常量的声明序位——引用点仍是占位(类型未回填)且序位不更早的常量
     *  即前向/自引用(省略类型的常量按声明序推导)。 */
    internal var inferringConst: ConstDecl? = null
    /** 常量声明序位。按**身份**键:声明是深 data class,结构哈希覆盖整棵初值 AST——
     *  推导会就地改写初值(名字引用重写、类型回填),结构键在推导窗口内即失效。 */
    internal var constRanks: Map<ConstDecl, Int> = emptyMap()
    /** 下标接收位语境:链接期数组常量在此合法(其他引用位点名拒绝)。 */
    internal var linkedConstIndexCtx = false

    /** 第一轮字面化挂起的声明(注解含 def 调用;名录就绪后第二轮补折)。 */
    private val pendingAnnotatedDecls = mutableListOf<Decl>()

    /** 体检查带错的 def(注解求值禁入;错误已在历史里,增量判定对后续
     *  调用失效——第二次调用会拿不到增量而放行解释,产生次生噪音)。 */
    private val defEvalBlocked = identitySet<Decl>()

    /** 顶层常量的编译期值缓存(注解求值域;null = 求值失败已点名,不再重试)。 */
    private val defConstValCache = HashMap<String, ConstVal?>()

    /** env 遮蔽栈：(类型名, 槽名),内层在后(解析时反向找最近遮蔽)。 */
    internal val envWithStack = ArrayDeque<Pair<String, String>>()

    /** with 遮蔽槽的帧内唯一名计数。 */
    internal var envSlotCounter = 0

    /** env 注解级诊断/错误的去重集(块头注解并入多个声明时只报一次)。 */
    internal val reportedEnvAnnotationIssues = mutableSetOf<String>()

    /** 待验证的 env 类型(值语义/无身份;struct 字段 sema 在 checkDecls 后才就绪)。 */
    internal val pendingEnvValueTypes = linkedSetOf<PendingEnvValueType>()

    /** 体检查期间记录的直接调用边(env 推导与提供方解析的现场)。 */
    internal val pendingEnvCalls = mutableListOf<PendingEnvCall>()

    /** 函数值位的 FunSymbol 引用(env 依赖在推导收敛后点名——声明位与推断位全覆盖)。 */
    internal val pendingEnvFunValues = mutableListOf<Pair<FunSymbol, Span>>()
    internal var currentReturn: SemaType = SemaType.Unit

    /** 当前 fun 是否经 @noautofail 禁用自动失败传播(仅 fun 有意义,放置校验在 checkFun)。 */
    internal var currentNoAutoFail = false

    /** 词法上处于作用域的循环栈(未命名循环的 label 为 null):break/continue 的目标解析依据。
     *  lambda 不是循环跳转的边界——栈跨 lambda 可见,lambda 里的 break/continue 指向词法上
     *  最近的循环(具名函数才是硬边界),跨 lambda 时经控制帧通道(见 [LoopCtx] /
     *  LambdaExpr.forwardLoops)。 */
    internal val loopCtxs = ArrayDeque<LoopCtx>()

    /** 下一个循环帧 id([LoopCtx.id] 的分配器;本 Check 实例内唯一)。 */
    internal var nextLoopId = 0
    internal val unusedResults = IdentityHashMap<Symbol, Span>()

    /** lambda 隐式参数绑定 it 的符号登记与被使用集合(按实例身份;
     *  Desugar 据此为元数 ≥2 的 lambda 决定是否合成元组绑定)。 */
    internal val implicitItSymbols: MutableSet<Symbol> = identitySet()
    internal val implicitItUsed: MutableSet<Symbol> = identitySet()

    /** 当前处于 pin 作用域内的变量符号（按对象身份）：被 pin 的变量禁止 mut 赋值、移动、
     *  释放、传给 mut 函数、返回。按身份而非名字——内层同名新绑定不受外层 pin 影响。 */
    internal val pinned: MutableSet<Symbol> = identitySet()

    internal val lambdaCtxs = ArrayDeque<LambdaCtx>()

    /**
     * 立即处理型节点(Check 回填):返回 T or E 的立即处理型调用,以及由它起头且未收束的 or 链。
     * 它们的 T or E 值只能就地处理(见 [orValueDepth] 与 CheckExpr.orChain 的门禁)。
     */
    internal val immediateNodes = identitySet<StandardExpr>()

    /**
     * 正在检查「T or E 值的合法位置」的深度:return 的值、lambda 的出口值、as Result 的内侧、or 链
     * 内部(链首与各环)。立即处理型的未收束链只允许出现在这些位置——不能落变量、当实参或当语句
     * 丢弃(要保存须 as Result)。lambda 体是新语境(进入时清零)。
     */
    internal var orValueDepth = 0

    internal inline fun <T> inOrValuePosition(block: () -> T): T {
        orValueDepth++
        try {
            return block()
        } finally {
            orValueDepth--
        }
    }

    /** or 链正在检查的这一环若是调用(括号透明):登记为链站候选;见 [CatchStation]。 */
    internal var catchStation: CatchStation? = null

    /**
     * 正在检查的 or 带参块(`a or { *name -> … }`):参数即本环错误值的名字,由 orChain
     * 绑定——blockValue 对它跳过块位门(参数段在块位通常被拒)与容错绑定。求值完即清空。
     */
    internal var orErrParamBlock: Block? = null

    internal val argumentAccess = ArrayDeque<Access>()

    /** 待物化绑定:伪类型(int/uint)符号 → 绑定值表达式;物化引擎见 CheckExpr.kt。
     *  身份键:LocalSymbol 是 data class 且物化会改 type(参与 hashCode),
     *  值键会在改型后错位 miss。 */
    internal val pendingInts = IdentityHashMap<Symbol, StandardExpr>()

    /** 已发警告的键(同位只报一次)。 */
    internal val parenWarned = HashSet<String>()

    /**
     * 当前函数/lambda 体内声明的 var 局部绑定(体检查收尾时检查是否从未被写——
     * [VarNeverWritten]/ALI-001)。按体分层保存恢复:lambda 体结束先于外层函数体结束。
     */
    internal val varBindsToCheck = ArrayList<LocalSymbol>()

    /** 本编译单元内被写过的绑定(身份集;写路径:赋值目标根、inout 实参、pin 取址)。 */
    internal val writtenSymbols: MutableSet<Symbol> = identitySet()

    /** var 未写警告的去重键(泛型多次实例化/双遍检查不重复点名)。 */
    internal val varNeverWrittenWarned = HashSet<String>()

    /** 登记一条待检查的 var 局部绑定(for 循环变量/参数/env 不经此登记)。 */
    internal fun registerVarBinding(symbol: LocalSymbol) {
        if (symbol.kind == BindKind.Var) varBindsToCheck += symbol
    }

    /** 进入一个函数/lambda 体:挂起外层的待检列表。 */
    internal fun enterBodyVarScope(): List<LocalSymbol> {
        val saved = varBindsToCheck.toList()
        varBindsToCheck.clear()
        return saved
    }

    /** 离开一个函数/lambda 体:对本体声明的 var 绑定发"从未被写"诊断(可 --lint 调整)。 */
    internal fun exitBodyVarScope(saved: List<LocalSymbol>) {
        for (sym in varBindsToCheck) {
            if (sym in writtenSymbols) continue
            val sp = sym.declSpan
            if (sp.line == 0) continue // 无位置信息(Span.none)不点名
            val key = "${currentFileKey ?: ""}:${sp.line}:${sp.left}:${sym.name}"
            if (varNeverWrittenWarned.add(key)) {
                reportDiag(
                    Diag.VarNeverWritten, sp,
                    "var 绑定 '${sym.name}' 在作用域内从未被修改,可声明为 val",
                )
            }
        }
        varBindsToCheck.clear()
        varBindsToCheck.addAll(saved)
    }

    /** 符号 → 捕获它的 Capture 记录(伪值物化时同步回写捕获类型);身份键同理。 */
    internal val capturesOf = IdentityHashMap<Symbol, MutableList<Capture>>()

    /** 泛型函数名录(名 → 声明);调用走 genericCall 推断通道,不进普通函数表。 */
    internal val genericFuns = LinkedHashMap<String, FunDecl>()

    /** 泛型 struct 模板名录(名 → 声明);实例化见 GenericStruct.kt。 */
    internal val genericStructs = LinkedHashMap<String, StructDecl>()

    /** 静态成员常量名录:owner 内部名 → (成员名 → 常量符号)。与实例字段分表——
     *  struct 照常按字段构造实例;符号名见 [lumos.ast.ConstDecl.constName](`<owner>.<成员>`),
     *  即 def.const 合成体、导出常量与链接期全局的键。检查/求值与顶层 val 共用
     *  [lumos.ast.ConstDecl] 管线。 */
    internal val staticMembers = mutableMapOf<String, MutableMap<String, ConstSymbol>>()

    /** 常量声明对应的符号:顶层 val 查常量表,静态成员查 owner 的静态成员表;登记失败为 null。 */
    internal fun constSymbolOf(decl: ConstDecl): ConstSymbol? = when (decl) {
        is DefConstDecl -> constants[decl.name]
        is StaticValDecl -> staticMembers[decl.owner]?.get(decl.name)
    }

    /** 内部名是否是可持有静态成员的 owner(struct / mark / 泛型 struct 模板)。 */
    internal fun isStaticOwner(internal: String): Boolean =
        internal in structs || internal in marks || internal in genericStructs

    /**
     * 裸名 → 可持有静态成员的 owner 内部名(本文件声明、显式导入或通导到达的
     * struct / mark / 泛型 struct 模板)。值/函数绑定遮蔽时返回 null——限定让位
     * 给普通字段访问。泛型模板没有符号(实例化时才生成具体声明),按文件的裸名
     * 解析取内部名。
     */
    internal fun staticOwnerInternal(name: String): String? {
        val sym = lookupQuiet(name)
        when {
            sym is StructSymbol || sym is MarkSymbol -> return sym.name
            sym != null -> return null
        }
        val fm = currentFileKey?.let { fileModules[it] } ?: return name.takeIf { it in genericStructs }
        val internal = fm.shortNames[name]
            ?: fm.globalUses[name]?.let { globalResolve(it) }
            ?: globSymbolName(fm, name)?.takeIf { it != lumos.standard.parse.FileModule.GLOB_CONFLICT }
            ?: name
        return internal.takeIf { it in genericStructs }
    }

    /** struct 实例化声明(修饰名 → 具体声明);check() 末尾并入 program.decls。 */
    internal val structInstantiations = LinkedHashMap<String, StructDecl>()

    /** 联合类型的合成 variant 声明(规范名 → 声明);与 struct 实例化同通道并入 program.decls。 */
    internal val unionInstantiations = LinkedHashMap<String, VariantTypeDecl>()

    /** 具体实例化登记(修饰名 → 绑定);符号化体检查之外,单态化通道消费。 */
    internal val genericInstantiations = LinkedHashMap<String, Pair<FunDecl, List<SemaType>>>()

    /** 正在符号化检查的泛型声明的类型参数名(resolveType 把它们解析为 Var)。 */
    internal var genericTypeParams: Set<String> = emptySet()

    /** 最近一次泛型调用的期望通道是否绑定了此前未定的类型参数(同型 as 警告豁免依据)。 */
    internal var lastGenericExpectBound = false

    /** 可用于文件头的注解名:批量类(建树时并入各声明)与描述文件自身的 `lint`、`jvmPackage`。 */
    private val fileAnnotationNames = BATCH_ANNOTATIONS + setOf("lint", "jvmPackage")

    fun check(p: Program): Program {
        fileModules = p.fileModules ?: emptyMap()
        declFiles = p.declFiles
        project = p.project ?: ProjectContext.EMPTY
        // 文件头注解留在文件上的那部分在这里裁决(批量类已在建树时并入声明),@lint 登记为本文件的
        // 诊断级别——先于任何声明,诊断从第一条起就按所在文件的级别报出。
        for (fm in fileModules.values) registerFileAnnotations(fm.path, fm.annotations)
        // 具名 use :: 导入与清单 [prelude] 别名在声明处解析(文件引用、通配导入、pub use :: 转发
        // 已在装载期点名,这里是同一条纪律的另一半):目标不可达与是否被使用无关。
        for (fm in fileModules.values) validateGlobalUses(fm)
        validatePreludeAliases()
        // 注入内建错误 variant(名录派生;保留名,用户同名声明会被重复检查拦截)。
        val program = p.copy(
            decls = lumos.builtin.BuiltinErrors.all.map<lumos.builtin.BuiltinErrors.Decl, Decl> {
                VariantTypeDecl(
                    it.name,
                    listOf(VariantDecl(it.variant, null, Span.none)),
                    Span.none
                )
            } + p.decls
        ).let { seeded ->
            // @when 剪枝(docs/system-programming.md §2):目标在编译期固定,条件
            // 在此求值,未选中的分支整体剪除——后续检查与诊断都看不见它(分支内
            // 代码对目标完全不存在)。多个 @when(块头 + 声明级)取与。
            seeded.copy(
                decls = seeded.decls.filter { d ->
                    whenModifiersOf(d).all { m -> evalWhenCond(m.values.singleOrNull()) }
                },
            )
        }
        // 预导入物化:内建符号进函数名录(用户同名声明 = shadow 覆盖,
        // 真内建经 %% 路径恒可达——符号本体在 BuiltinFuncs/BuiltinTree)。
        functions.putAll(lumos.builtin.BuiltinFuncs.symbols)
        // prelude 直连内建(@runtime(%%path)):惰性装载一次,路径绑定注册进
        // BuiltinPrelude;裸名符号进名录(普通 FunSymbol——可 shadow/可作值)。
        ensurePrelude()
        functions.putAll(lumos.builtin.BuiltinPrelude.bareFuns)
        // 内建值(true/false)进常量名录(同样可 shadow;引用点 CoreEval 直译)。
        constants.putAll(lumos.builtin.BuiltinValues.symbols)
        // 名录派生回填:UFCS 下降分派的单一名录(见 BuiltinRegistry)。
        BuiltinRegistry.reset(functions.filterValues { it is BuiltinSymbol }.keys + lumos.builtin.BuiltinPrelude.names)
        // as? 的内建错误类型(保留名):注入为普通 variant,走全部既有管道
        // (flat 判定、or/fail/match、Result 下降)。
        // 注解实参就地字面化·第一轮:纯受限形态(字面量/%% 路径/拼接/比较/
        // 逻辑)在名录就绪前折掉——@symbol 的 ffi 函数外部名在 registerDecls
        // 内读取,须在此之前生效。含 def 调用的注解挂起,第二轮补折。
        for (d in program.decls) literalizeDecl(d, defOk = false)
        registerDecls(program)
        // 签名登记完成入账(RFC §6 切片 3):登记期有内在顺序依赖(类型声明
        // 先于引用它的签名、常量按声明序推导),v3 保持全量循环——按需化
        // 待依赖图建立(§5 引用点处理)。
        scheduler?.advanceAll(program.decls, Phase.Registered)
        // 第二轮(RFC §6 纵切片 2):名录与常量表就绪,def 调用按需求拉取
        // 求值后字面化;各消费点(@section 段名/@mem 级别/ffi val 符号名)
        // 按字面量直读。副本遍历:拉取路径会在折完被调时摘除挂起表条目。
        // 位置在 inferConstTypes 之后——def 求值体引用顶层常量时,名录的
        // 类型/值已推导完毕(按声明序回填)。
        inferConstTypes(program)
        for (d in pendingAnnotatedDecls.toList()) literalizeDecl(d, defOk = true)
        pendingAnnotatedDecls.clear()
        // @section/@symbol-val 的消费点从注册期挪出:值可为 def 调用,
        // 此刻字面化完成,校验与生效名查重按字面量直读。
        validateConstExports(program)
        // 跨函数闭域返回摘要（variant / bool / T or E）：在体检查之前求全程序最小不动点，
        // 保证调用方与被调方的声明顺序无关（前向调用、自递归、互递归一致）。
        computeFunReturnDomains(program)
        checkDecls(program)
        // env 类型值语义/无身份:须等 struct 字段 sema 全部解析后再判。
        validateEnvValueTypes()
        // 未写入的 var 降级为 Val（必须在全部体检查之后运行，writtenSymbols 已完整）。
        markUnwrittenVarsEffectivelyVal(program)
        // 浮点字面量可能被二元协同/期望适配重新定型，域诊断只在最终类型确定后进行。
        validateFloatLiterals()
        // sealed 段封闭性:全程序视图(跨文件),按注解站点(origin)归组。
        checkSealedSections(program)
        // env 依赖推导(传递闭包 fixpoint)与调用点提供方解析:
        // 依赖全部体检查记录的直接调用边,被调方后检查也能拿到最终依赖集。
        inferEnvDeps(program)
        resolveEnvCalls()
        validateNonLocalReturns(program)
        // 类型表暴露给消费方(LSP 类型名悬停/跳转)。
        program.typeSymbols.putAll(BuiltinTypes.symbols())
        program.typeSymbols.putAll(structs)
        program.typeSymbols.putAll(variantTypes)
        program.typeSymbols.putAll(marks)
        // 泛型 struct 实例化声明并入:Layout/下降按具体声明工作。
        // 联合类型的合成 variant 声明同通道并入(布局/构造/匹配按声明工作)。
        val synthesized = structInstantiations.values.toList() + unionInstantiations.values.toList()
        return if (synthesized.isEmpty()) program else program.copy(decls = program.decls + synthesized)
    }

    /** 语境快照:所有语境字段的写点应发生在 saveCtx 窗口内——窗口外
     *  赋值是泄漏(切片 3 的拉取路径可能从任意语境进入体检查)。 */
    internal fun saveCtx(): FunCtx = FunCtx(
        currentColor, currentFun, currentReturn, activeRawmem, activeSyscall,
        currentNoAutoFail, inConstInit, currentConstDecl, linkedConstIndexCtx, genericTypeParams,
    )

    internal fun restoreCtx(c: FunCtx) {
        currentColor = c.color
        currentFun = c.funDecl
        currentReturn = c.retType
        activeRawmem = c.rawmem
        activeSyscall = c.syscall
        currentNoAutoFail = c.noAutoFail
        inConstInit = c.constInit
        currentConstDecl = c.constDecl
        linkedConstIndexCtx = c.linkedConstIndexCtx
        genericTypeParams = c.genericParams
    }

    internal fun checkFun(decl: FunDecl) {
        validateAnnotations(decl.annotations)
        if (decl.annotations.any { it.name == "checked" } && (decl.isFfi || decl.color == Color.Def)) {
            diagnostics.error(Category.Unimplemented, decl.span, "@checked 目前只支持 fun/act 语言内函数")
        }
        // @requires/@ensures 契约:只与 @checked 搭配(否则既不检查也不传播,
        // 静默忽略违背 fail-closed);泛型暂不支持(单态化不重写注解表达式)。
        val requiresAnnotations = decl.annotations.filter { it.name == "requires" }
        val ensuresAnnotations = decl.annotations.filter { it.name == "ensures" }
        if (requiresAnnotations.isNotEmpty() || ensuresAnnotations.isNotEmpty()) {
            val names = (requiresAnnotations + ensuresAnnotations).joinToString("、") { "@${it.name}" }
            when {
                decl.isFfi || decl.color == Color.Def -> diagnostics.error(
                    Category.Unimplemented, decl.span,
                    "$names 目前只支持 @checked 的 fun/act 语言内函数",
                )
                decl.annotations.none { it.name == "checked" } -> diagnostics.error(
                    Category.Syntax, decl.span,
                    "$names 只能与 @checked 搭配使用",
                )
                decl.genericParams.isNotEmpty() -> diagnostics.error(
                    Category.Unimplemented, decl.span,
                    "$names 暂不支持泛型函数",
                )
            }
        }
        // 语境窗口(RFC 切片后拉取时序多样,窗口化保证恢复):全量快照、
        // finally 恢复——否则函数之后检查的 def 常量(fail/catch 判定)会
        // 读到上一个函数的返回类型;注解求值点拉取体检查时同理。
        val saved = saveCtx()
        val savedFlow = enterIsolatedFlow()
        try {
            currentColor = decl.color
            currentFun = decl
            currentReturn = decl.returnType?.let { resolveType(it, returnPosition = true) } ?: SemaType.Unit
            // 自动失败传播的禁用开关:仅 fun 有意义(act 保持显式 or fail,def 不涉及传播)。
            val noAutoFail = decl.annotations.firstOrNull { it.name == "noautofail" }
            if (noAutoFail != null && decl.color != Color.Fun) {
                diagnostics.error(
                    Category.Syntax, noAutoFail.span,
                    "@noautofail 仅对 fun 有意义——act 的失败传播保持显式 or fail,def 不涉及失败传播",
                )
            }
            currentNoAutoFail = noAutoFail != null
            // 能力授予:@rawmem 覆盖函数体全部通道操作(声明级与块级注解读并集,构建器已并入)。
            activeRawmem = "rawmem" in domainsOf(decl)
            activeSyscall = "syscall" in domainsOf(decl)
            // 域校验:ffi 的强制表态/一致性在符号注册时已完成;这里校验 lumos 侧
            // (@normal 误用、*T 签名必须 @rawmem)。签名取已解析位,避免重复解析。
            if (!decl.isFfi) {
                val params = decl.semaParams ?: decl.params.map { resolveType(it.type) }
                validateFunDomain(decl, params, currentReturn)
            }
            push()
            val savedVarBinds = enterBodyVarScope()
            val contractParams = mutableListOf<Pair<Param, SemaType>>()
            try {
                for (p in decl.params) {
                    if (decl.color == Color.Def && p.kind != BindKind.Val) {
                        diagnostics.error(Category.Effect, p.span, "def 只接受 val 参数")
                    }
                    // 带体 ffi 走 checkFun;无体声明在 checkDeclBody 注册签名处同一规则。
                    if (decl.isFfi) rejectFfiInoutParam(decl, p)
                    val pty = resolveType(p.type)
                    contractParams += p to pty
                    // 身份类型的参数边界:只收 val——传递即共享;
                    // var 的局部副本隔离对共享对象不成立;inout 的写回对共享对象也不成立。
                    if (identityType(pty) && p.kind != BindKind.Val) {
                        diagnostics.error(
                            Category.Alias, p.span,
                            "身份类型参数只收 val(${p.kind.label} 的副本语义对共享对象不成立)"
                        )
                    }
                    // ro/wo 保留语法位置但 v1 未实现
                    if (p.paramPrefix == "ro" || p.paramPrefix == "wo") {
                        diagnostics.error(
                            Category.Effect, p.span,
                            "参数前缀 '${p.paramPrefix}' 在 v1 中未实现"
                        )
                    }
                    // 未知前缀：当作 val 处理但报错（防止用户误写 inout/var/val）
                    if (p.paramPrefix != null && p.paramPrefix !in setOf("inout", "var", "val", "ro", "wo")) {
                        diagnostics.error(
                            Category.Syntax, p.span,
                            "未知参数前缀 '${p.paramPrefix}'"
                        )
                    }
                    requireMarkVal(p.kind, pty, p.span)
                    if (p.explicitVal) {
                        diagnostics.warning(
                            Category.Syntax, p.span,
                            "val 前缀冗余,参数默认即 val"
                        )
                    }
                    define(ParamSymbol(p.name, pty, p.kind), p.span)
                }
                // env 声明位(@env):隐式 inout 参数——体内可指名读写(t.seed = ...),
                // 更新经 inout ABI 在返回时提交给调用方槽;推断位匿名号源不可指名。
                for (dep in decl.envDeps) {
                    val bindName = dep.bindName ?: continue
                    define(ParamSymbol(bindName, dep.sema ?: SemaType.Struct(dep.typeName), BindKind.Inout), decl.span)
                }
                // 契约条件作用域:参数全部按 val 绑定——条件只读,不能把参数传给
                // inout 形参(现有可写绑定检查直接拒绝);独立作用域不影响函数体。
                // 条件当作 fun 体内的表达式检查(所属函数是 act 时也一样):调用 act、写身份
                // 对象、写指针目标都按 fun 的效果规则拒绝——条件在入口/出口检查时求值,
                // 里面的副作用会真的发生(改掉调用方的变量、打印、改掉参数盒的内容)。
                push()
                val savedColor = currentColor
                currentColor = Color.Fun
                inContractCondition = true
                try {
                    for ((p, pty) in contractParams) {
                        defineContractParam(ParamSymbol(p.name, pty, BindKind.Val), p.span)
                    }
                    for (dep in decl.envDeps) {
                        val bindName = dep.bindName ?: continue
                        defineContractParam(
                            ParamSymbol(bindName, dep.sema ?: SemaType.Struct(dep.typeName), BindKind.Val),
                            decl.span,
                        )
                    }
                    // @requires 条件在参数作用域内按 Bool 检查;回填给 Desugar
                    // 下降进 CoreFunction.requires(体内证明前提 + 入口运行时检查)。
                    decl.semaRequires = requiresAnnotations.mapNotNull { a ->
                        // 实参个数不对(空括号 `@requires()`、两个条件)已由 validateAnnotations 点名,
                        // 但流程不会在此停住——此前 single() 对空列表/多元素直接抛异常,已报的诊断
                        // 随 Java 堆栈一起丢失。形态不对的不进契约处理。
                        val cond = a.values.singleOrNull() as? StandardExpr ?: return@mapNotNull null
                        val type = expr(cond, expected = SemaType.Bool)
                        if (type != SemaType.Bool && type != SemaType.Error) {
                            diagnostics.error(
                                Category.Type, cond.span,
                                "@requires 的条件必须是 Bool,得到 $type",
                            )
                            null
                        } else {
                            cond
                        }
                    }
                    // @ensures 条件在「result: 返回类型」的独立作用域内按 Bool 检查
                    // (检查后立即 pop,不把 result 名字泄漏进函数体)。
                    if (ensuresAnnotations.isNotEmpty()) {
                        defineContractParam(ParamSymbol("result", currentReturn, BindKind.Val), decl.span)
                        decl.semaEnsures = ensuresAnnotations.mapNotNull { a ->
                            val cond = a.values.singleOrNull() as? StandardExpr ?: return@mapNotNull null
                            val type = expr(cond, expected = SemaType.Bool)
                            if (type != SemaType.Bool && type != SemaType.Error) {
                                diagnostics.error(
                                    Category.Type, cond.span,
                                    "@ensures 的条件必须是 Bool,得到 $type",
                                )
                                null
                            } else {
                                cond
                            }
                        }
                    }
                } finally {
                    inContractCondition = false
                    currentColor = savedColor
                    pop()
                }
                funBody(decl.body, currentReturn)
                // 函数体末尾兜底:未接触具体类型的整型伪值按值域梯子凝固
                // (Core/Low 永远见不到伪类型)。
                materializePending()
            } finally {
                exitBodyVarScope(savedVarBinds)
                pop()
            }
        } finally {
            exitIsolatedFlow(savedFlow)
            restoreCtx(saved)
        }
    }

    /** 统一绑定块的块位门:参数段(`*` 引出)在块位(if/while/for/函数体/or/match 臂)
     *  拒绝——{ *x: T -> ... } 只在 lambda 位有效;空参数哨兵({ -> })是冗余
     *  箭头 lint(可调 --lint redundant-arrow=error|warning|ignore)。
     *  返回 rejected:形态拒绝时调用方跳过体检查(参数未绑定,避免级联噪音)。 */
    internal fun braceBlockGate(block: Block): Boolean {
        var rejected = false
        if (block.params.isNotEmpty()) {
            diagnostics.error(
                Category.Syntax, block.span,
                "块不接受参数——带参 lambda({ *x: T -> ... })只能跟在函数名、调用等后缀运算符之后",
            )
            rejected = true
        }
        if (block.hasArrow && block.params.isEmpty()) {
            reportDiag(Diag.RedundantArrow, block.span, "空参数的 -> 冗余({ } 与 { -> } 等价)")
        }
        return rejected
    }

    internal fun block(block: Block) {
        val rejected = braceBlockGate(block)
        push()
        // 容错绑定:被拒绝的参数哨兵按声明类型入作用域——体检查按"假设 lambda
        // 合法"继续,避免"未定义的名字"级联,体内其余错误照常点名。
        if (rejected) bindBraceParams(block)
        for (stmt in block.stmts) stmt(stmt)
        pop()
    }

    /** 函数体检查:函数体恒 Unit——尾表达式不当返回值(其余位置的尾表达式照常
     *  是块的值)。非 Unit 返回必须保证发散出口(显式 return/fail;循环与缺
     *  else 的 if 不构成出口兜底,与后端能力对齐),否则点名——后端不再兜底
     *  崩溃(CoreToLow 未终结/CoreVerifier 伪类型泄漏)。 */
    internal fun funBody(body: Block, returnType: SemaType) {
        val rejected = braceBlockGate(body)
        push()
        if (rejected) bindBraceParams(body)
        val needsExit =
            returnType != SemaType.Unit && returnType != SemaType.Never && returnType != SemaType.Error
        body.stmts.forEachIndexed { i, s ->
            // 非 Unit 函数的尾表达式:不当返回值的点名由下方出口覆盖统一发出,
            // 纯叶子未使用点名抑制;其余语句检查(Result 丢弃/调用未使用)照常。
            if (needsExit && i == body.stmts.lastIndex && s is ExprStmt) {
                withStatementEffects(s.span, pipelineRoot = statementPipelineRoot(s)) {
                    exprStmt(s, resultValue = false, expected = null, suppressPureLeafUnused = true)
                }
            } else {
                stmt(s)
            }
        }
        pop()
        if (needsExit && !blockAlwaysExits(body)) {
            val tail = body.stmts.lastOrNull()
            val span = (tail as? ExprStmt)?.expr?.span ?: body.span
            diagnostics.error(
                Category.Type, span,
                "函数返回 $returnType,末尾需要显式 return(函数体恒 Unit,尾表达式不是返回值)",
            )
        }
    }

    /** 容错绑定:被拒绝的参数哨兵按声明类型入作用域(无类型记 Error)。 */
    internal fun bindBraceParams(block: Block) {
        block.params.forEach { (name, tyAst) ->
            define(LocalSymbol(name, tyAst?.let { resolveType(it) } ?: SemaType.Error, BindKind.Val), block.span)
        }
    }

    internal fun define(symbol: Symbol, span: Span) {
        symbol.declSpan = span
        val scope = scopes.last()
        if (symbol.name in scope) {
            diagnostics.error(Category.Name, span, "重复的名字 ${symbol.name}")
        } else {
            reportShadowing(symbol, span)
        }
        scope[symbol.name] = symbol
    }

    /** 契约条件(@requires/@ensures)检查期间为 true:条件按 fun 语境检查,效果错误的文案点明只读。 */
    private var inContractCondition = false

    /**
     * 效果门的错误文案。契约条件按 fun 语境检查,但所属函数可以是 act——此时「fun 不能…」
     * 会让人对不上号,改写成明说契约条件只读。
     */
    private fun effectError(span: Span, message: String) {
        if (inContractCondition) {
            diagnostics.error(Category.Effect, span, "契约条件只读(按 fun 语境检查):" + message.removePrefix("fun "))
        } else {
            diagnostics.error(Category.Effect, span, message)
        }
    }

    /** 契约条件作用域的参数绑定:按 val 写入当前作用域,不触发遮蔽 lint。 */
    private fun defineContractParam(symbol: Symbol, span: Span) {
        symbol.declSpan = span
        scopes.last()[symbol.name] = symbol
    }

    /**
     * 遮蔽检查(docs/language-design.md 遮蔽语义;默认全关,--lint shadow-* 开):
     * 内层定义对外层同名的覆盖——内层优先是词法作用域的正确语义,lint 只
     * 提示纪律。分类按被遮蔽者:外层局部(含 lambda 参数)→ shadow-local;
     * 内建/预导入 → shadow-builtin;全局函数/常量 → shadow-global。值名与
     * 类型名不同域(解析按使用位分派),不视为遮蔽。
     */
    private fun reportShadowing(symbol: Symbol, span: Span) {
        val name = symbol.name
        for (i in scopes.size - 2 downTo 0) {
            if (name in scopes[i]) {
                reportDiag(Diag.ShadowLocal, span, "$name 遮蔽外层同名局部绑定(内层优先;--lint shadow-local=ignore 关闭)")
                return
            }
        }
        val fnSym = functions[name]
        if (fnSym is BuiltinSymbol || fnSym?.declFile?.startsWith("runtime://") == true) {
            reportDiag(Diag.ShadowBuiltin, span, "$name 遮蔽内建/预导入名(作用域内裸名指向新绑定;--lint shadow-builtin=ignore 关闭)")
            return
        }
        if (fnSym != null || constants[name] != null) {
            reportDiag(Diag.ShadowGlobal, span, "$name 遮蔽全局同名声明(作用域内引用不再指全局;--lint shadow-global=ignore 关闭)")
        }
    }

    internal fun push() = scopes.addLast(mutableMapOf())

    internal fun pop() {
        for (symbol in scopes.removeLast().values) {
            valueDomains.remove(symbol)
            fieldDomains.remove(symbol)
            payloadDomains.remove(symbol)
            valAliases.remove(symbol)
            valLambdaRef.remove(symbol)
            unusedResults.remove(symbol)?.let {
                diagnostics.error(Category.Result, it, "未使用的 Result，请处理、返回或传递结果")
            }
        }
    }

    internal fun lookup(name: String, span: Span): Symbol? {
        val found = lookupScoped(name, span) ?: return null
        return found.first
    }

    /** 平面符号表的统一兜底查找链(functions → constants → variants → marks →
     *  structs → variantTypes → opaques);新增符号表只需改这一处。 */
    internal fun flatTableSymbol(name: String): Symbol? =
        functions[name] ?: constants[name] ?: variants[name]?.firstOrNull()
        ?: marks[name] ?: structs[name] ?: variantTypes[name] ?: opaques[name]

    internal fun lookupQuiet(name: String): Symbol? {
        for (scope in scopes.asReversed()) scope[name]?.let { return it }
        return fileSymbol(name) ?: flatTableSymbol(name)
    }

    // ---- 文件根语境(名字体系期 2:多文件装载的文件短名/别名/归属) ----
    internal var fileModules: Map<String, lumos.standard.parse.FileModule> = emptyMap()
    internal var currentFileKey: String? = null

    /** 声明 → 来源文件(check 入口捕获;调度器拉取路径的诊断归属——被调
     *  def 的体检查在注解求值点发生,文件栈此刻是调用方的)。 */
    internal var declFiles: Map<Decl, String> = emptyMap()

    /** 非局部 return/fail 位置检查的声明索引(validateNonLocalReturns 入口填充;
     *  实例字段而非文件级单例——LSP 并发编译各自持有 Check 实例)。 */
    internal var funDeclsByName: Map<String, FunDecl> = emptyMap()

    /** 当前路径上局部/形参绑定的静态可能性集合（按规范别名键；缺席 = 未知/全集），见 ValueFlow / MatchDomain。 */
    internal val valueDomains = IdentityHashMap<Symbol, Domain>()

    /** 非身份 struct / 元组局部/形参绑定的字段静态可能性集合（符号 → 字段名 → 域）。 */
    internal val fieldDomains = IdentityHashMap<Symbol, MutableMap<String, Domain>>()

    /** Result / T or E 局部/形参绑定的 ok / err 载荷静态可能性集合。 */
    internal val payloadDomains = IdentityHashMap<Symbol, PayloadDomains>()

    /** 不可变别名映射（val y = x → 共享同一规范根符号，双向同步路径细化）。 */
    internal val valAliases = IdentityHashMap<Symbol, Symbol>()

    /** 直接绑定到 lambda 字面量的局部 val（val f = lambda { ... }），调用点取其返回域。 */
    internal val valLambdaRef = IdentityHashMap<Symbol, LambdaExpr>()

    /** 表达式求值结束那一刻的静态可能性集合（避免后续副作用改写 valueDomains 后读到旧/错版本）。 */
    internal val exprDomains = IdentityHashMap<StandardExpr, Domain>()

    /** 表达式求值结束那一刻的字段静态域（非身份 struct / 元组）。 */
    internal val exprFieldDomains = IdentityHashMap<StandardExpr, Map<String, Domain>>()

    /** 表达式求值结束那一刻的 Result / T or E 载荷静态域。 */
    internal val exprPayloads = IdentityHashMap<StandardExpr, PayloadDomains>()

    /** 布尔表达式求值结束时，为真 / 为假两条路径上的 [FlowState] 快照。 */
    internal val condStates = IdentityHashMap<StandardExpr, CondStates>()

    /** 符号写入版本号（赋值 / inout 实参 / pin / 循环失效递增），用于识别同一表达式内发生的改写。 */
    internal val domainVersion = IdentityHashMap<Symbol, Int>()

    /** 跨函数闭域返回摘要（computeFunReturnDomains 在 checkDecls 之前填充）。 */
    internal val funReturnSummaries = IdentityHashMap<FunDecl, FunReturnSummary>()

    /** lambda 表达式的出口值静态可能性集合（tailExpr 与所有 leave 出口的并集）。 */
    internal val lambdaReturnDomains = IdentityHashMap<LambdaExpr, Domain>()

    /** 非局部退出的位置检查里,形参逃逸分析的记忆:形参位 → 使用事实 / 是否逃逸的结论
     *  (与 [funDeclsByName] 同生命周期,validateNonLocalReturns 入口清空)。 */
    internal val escapeFacts = HashMap<ParamKey, EscapeFacts>()
    internal val paramEscapesMemo = HashMap<ParamKey, Boolean>()

    // ---- 项目语境(清单模式:包图/全局根/预导入;纯文件模式为空语境) ----
    internal var project: ProjectContext = ProjectContext.EMPTY
    /** 顶层声明的内部名 → 声明(可见性 lint 由类型名回查声明;见 CheckVisibility.kt)。 */
    internal val declsByInternalName = mutableMapOf<String, Decl>()

    /** 当前文件的 [prelude] 配置(按清单归属;无清单 = 空)。 */
    internal fun currentPrelude(): lumos.project.Manifest.Prelude? =
        project.preludeFor(currentFileKey)

    /** 预导入别名注入(裸名 → :: 路径):清单配置的别名表。 */
    internal fun preludeAlias(name: String): List<String>? =
        currentPrelude()?.aliases?.get(name)

    /** 名字是否被清单的 [prelude] - 删除(默认名不可达)。 */
    internal fun preludeRemoved(name: String): Boolean =
        currentPrelude()?.removed?.contains(name) == true

    /**
     * 预导入错误规则(两阶段查询的末端:名字已注定未定义,规则只为选择报什么)。
     * 返回 null = 无规则命中(走通用未定义诊断+编辑距离建议)。
     */
    internal fun preludeErrorFor(name: String): String? =
        project.preludeErrorsFor(currentFileKey).firstOrNull { it.matches(name) }?.message

    /** 身份类型判定:mut[T] 盒、identity struct 或不透明外部类型(类型层的共享语义)。 */
    internal fun identityType(t: SemaType?): Boolean = when (t) {
        is SemaType.Opaque -> true
        is SemaType.Mut -> true
        is SemaType.Struct -> structs[t.name]?.identity == true
        else -> false
    }

    /** 身份写入的效果门:fun/def 不能写身份对象(外部可见的副作用)。 */
    /** FFI 指针域写门:原位写是外部可见副作用,与身份写同律(括号律 place 写位)。 */
    internal fun requireActForPtrWrite(span: lumos.shared.diag.Span, site: Any? = null) {
        recordStatementEffect(span, site = site)
        if (currentColor != Color.Act) {
            effectError(
                span,
                "fun 不能写指针目标(p[]/q[y] 原位写):写入是外部可见的副作用",
            )
        }
    }

    /** Volatile 读写都是外部可观察的内存效果；noteActEffect 同时负责 lambda 颜色推断。 */
    internal fun requireActForVolatileAccess(span: lumos.shared.diag.Span, what: String, site: Any? = null) {
        noteActEffect(span, "fun 不能执行 volatile $what（每次访问都是外部可观察的内存效果）", site = site)
    }

    internal fun requireActForIdentityWrite(
        span: lumos.shared.diag.Span,
        what: String,
        localBox: Boolean = false,
        site: Any? = null,
    ) {
        // 局部盒(fun/def 内创建)的写入对外不可见——不逃逸即纯,放行;
        // 共享身份对象(参数/act 来源)的写入是外部可见副作用,act 门。
        if (!localBox) recordStatementEffect(span, site = site)
        if (currentColor != Color.Act && !localBox) {
            effectError(span, "fun 不能写身份对象($what):写入是外部可见的副作用")
        }
    }

    /** 编辑距离(Levenshtein;建议"最接近"用)。 */
    internal fun editDistance(a: String, b: String): Int {
        val dp = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) dp[i][0] = i
        for (j in 1..b.length) dp[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length) {
            dp[i][j] = minOf(
                dp[i - 1][j] + 1,
                dp[i][j - 1] + 1,
                dp[i - 1][j - 1] + (if (a[i - 1] == b[j - 1]) 0 else 1),
            )
        }
        return dp[a.length][b.length]
    }

    /** 当前文件可见名集合(建议候选池:本文件顶层+use注入+通导+预导入默认;只收可解析名)。 */
    internal fun visibleNames(): Set<String> {
        val fm = currentFileKey?.let { fileModules[it] } ?: return emptySet()
        val names = mutableSetOf<String>()
        names += fm.shortNames.keys
        fm.globalUses.forEach { (alias, path) -> if (globalResolve(path) != null) names += alias }
        names += fm.globalModuleImports.keys
        names += fm.globNames.keys
        names += visibleGlobPackageNames(fm)
        currentPrelude()?.aliases?.forEach { (alias, path) -> if (globalResolve(path) != null) names += alias }
        lumos.builtin.BuiltinTree.defaultPrelude.keys.forEach {
            if (!preludeRemoved(it)) names += it
        }
        names += lumos.builtin.BuiltinPrelude.names
        return names
    }

    /** 未定义名字的完整诊断:错误规则优先,否则通用 + 编辑距离建议。 */
    internal fun reportUndefined(span: lumos.shared.diag.Span, name: String, what: String) {
        preludeErrorFor(name)?.let { msg ->
            diagnostics.error(Category.Name, span, "$what $name:$msg(未定义)")
            return
        }
        val candidates = visibleNames().asSequence().filter { it != name }
            .map { it to editDistance(name, it) }
            .filter { (_, d) -> d <= 2 }
            .sortedBy { (_, d) -> d }
            .take(3).map { (n, _) -> n }.toList()
        val hint = if (candidates.isEmpty()) "" else "(最接近:${candidates.joinToString(", ")})"
        diagnostics.error(Category.Name, span, "未定义的$what $name$hint")
    }

    /**
     * [fm] 的具名 `use ::` 导入逐条解析:指向模块的已由装载期登记为模块别名([FileModule.globalModuleImports]),
     * 其余按本文件清单的全局根解析;不可达的在 `use` 处报 `::` 路径不可达。
     */
    private fun validateGlobalUses(fm: lumos.standard.parse.FileModule) {
        if (fm.globalUseSpans.isEmpty()) return
        val savedFile = currentFileKey
        currentFileKey = fm.path
        try {
            for ((alias, span) in fm.globalUseSpans) {
                val path = fm.globalUses[alias] ?: continue
                if (alias !in fm.globalModuleImports && globalResolve(path) == null) {
                    diagnostics.error(Category.Name, span, globalDeclPathMessage(path), fileName = fm.path)
                }
            }
        } finally {
            currentFileKey = savedFile
        }
    }

    /** 清单 `[prelude]` 的别名逐条解析(每个包一次);不可达的点名——别名只是裸名到 `::` 路径的映射,规则同具名导入。 */
    private fun validatePreludeAliases() {
        val savedFile = currentFileKey
        try {
            for ((pkg, prelude) in project.packagePreludes) {
                // 全局根按包解析:取该包任一已装载文件定位清单语境。
                currentFileKey = project.filePackage.entries.firstOrNull { it.value == pkg }?.key ?: continue
                for ((alias, path) in prelude.aliases) {
                    if (globalResolve(path) == null) {
                        diagnostics.error(
                            Category.Name, Span.none,
                            "清单 [prelude] 的别名 $alias 不可达:" + declaredPathDetail(path),
                        )
                    }
                }
            }
        } finally {
            currentFileKey = savedFile
        }
    }

    /** 当前文件的清单 → 别名 → 模块。 */
    internal fun currentRoot(): Map<String, lumos.project.ModuleId> = project.rootsFor(currentFileKey)

    /**
     * 全局根路径解析(::alias.a.b):段[0] = 别名(当前清单),余段子模块导航,
     * 末段查导出面;返回内部名(null = 不可达,诊断由调用侧带 span 报)。
     */
    internal fun globalResolve(path: List<String>): String? {
        if (path.isEmpty()) return null
        val moduleKey = currentRoot()[path[0]]?.key ?: return null
        var module = fileModules[moduleKey] ?: return null
        for (i in 1 until path.size - 1) {
            val nextKey = module.submodules[path[i]] ?: return null
            module = fileModules[nextKey] ?: return null
        }
        return module.exports[path.last()]
    }

    /** 裸名 → 当前文件的符号:显式短名表 → 通导层 → 内部名 → 平面表。 */
    internal fun fileSymbol(name: String): Symbol? {
        val fm = currentFileKey?.let { fileModules[it] } ?: return null
        val explicit = fm.shortNames[name]
            ?: fm.globalUses[name]?.let { globalResolve(it) }
            ?: preludeAlias(name)?.let { globalResolve(it) }
        val internal = explicit ?: globSymbolName(fm, name).let { g ->
            when (g) {
                null -> null
                lumos.standard.parse.FileModule.GLOB_CONFLICT -> return lumos.ast.GlobConflictSymbol
                else -> g
            }
        } ?: return null
        // 清单 [prelude] - 删除的默认名:显式遮蔽(短名表)仍优先,此处只拦默认名。
        if (explicit == null && preludeRemoved(name)) return null
        return flatTableSymbol(internal)
    }

    /** 当前文件的导入别名 → 目标模块;非别名返回 null。 */
    internal fun fileImport(alias: String): lumos.standard.parse.FileModule? =
        currentFileKey?.let { k ->
            val fm = fileModules[k]
            fm?.imports?.get(alias)?.let { fileModules[it] }
                ?: fm?.globalModuleImports?.get(alias)?.let { fileModules[it] }
        }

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
        // 清单 [prelude] - 删除的默认名:平面表的内建条目不可达(显式声明优先,%% 恒可达)。
        if (preludeRemoved(name) && (functions[name] is BuiltinSymbol || name in lumos.builtin.BuiltinValues.names)) {
            reportUndefined(span, name, "名字")
            return null
        }
        flatTableSymbol(name)?.let { return it to -1 }
        reportUndefined(span, name, "名字")
        return null
    }

    internal fun expect(span: Span, expected: SemaType, actual: SemaType) {
        if (expected == SemaType.Error || actual == SemaType.Error) return
        // Void(禁止使用标记)与 Error 同例容忍:expr() 主分派的门控已点名,不级联。
        if (actual is SemaType.VoidUnit || actual is SemaType.VoidNever) return
        // never(⊥)在 expect 位与任何期望类型兼容——发散表达式(return/fail/
        // break/continue/leave)不求值产出,所在路径必然已离开。这是定型规则,
        // 不是子类型:类型构造器不协变(*never 不得隐式变成 *T)。
        if (actual == SemaType.Never || actual is SemaType.VoidNever) return
        if (actual is SemaType.Or && expected !is SemaType.Or) {
            diagnostics.error(Category.Result, span, "必须用 or 处理错误")
            return
        }
        if (expected == actual) return
        if (expected == SemaType.Bool && actual == SemaType.Tribool) {
            diagnostics.error(
                Category.Type, span,
                "tribool 不能直接作条件:请用 match 或 == true 收窄(unknown 不是 false)",
            )
            return
        }
        if (expected == SemaType.Tribool && actual == SemaType.Bool) {
            diagnostics.error(
                Category.Type, span,
                "bool 不能隐式转为 tribool:true/false 字面量可直接使用,变量请用 match 或显式构造",
            )
            return
        }
        if (expected is SemaType.Fun && actual is SemaType.Fun) {
            if (expected.params == actual.params && expected.ret == actual.ret && expected.immediate == actual.immediate) {
                // 颜色单调放宽：def ⊆ fun ⊆ act（更纯的函数值可传入更宽松的函数类型位）。
                if (actual.color.ordinal <= expected.color.ordinal) return
                if (expected.color == Color.Fun && actual.color == Color.Act) {
                    diagnostics.error(Category.Effect, span, "fun 不能调用 act：act 函数值不能用于 fun 位置")
                    return
                }
                if (expected.color == Color.Def) {
                    val actualLabel = labelOf(actual.color)
                    diagnostics.error(Category.Effect, span, "def 不能调用 $actualLabel：$actualLabel 函数值不能用于 def 位置")
                    return
                }
            }
            diagnostics.error(Category.Type, span, "函数类型不匹配：期望 $expected，实际 $actual")
            return
        }
        // 局部盒逃逸通道:fun/def 的 local 盒在返回/参数/字段等声明(non-local
        // mut[T])处类型不匹配——给一句比"类型不匹配"更可读的点名。
        if (expected is SemaType.Mut && !expected.local && actual is SemaType.Mut && actual.local) {
            diagnostics.error(
                Category.Type, span,
                "局部 mut 盒不可逃逸:返回/传参/存储需要共享身份对象(act 域)",
            )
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
    internal fun noteActEffect(
        span: Span,
        message: String,
        kind: StatementEffectKind = StatementEffectKind.Generic,
        atomicPlace: Any? = null,
        site: Any? = null,
    ) {
        // 效果探针:分层计数栈的栈顶累加(二元运算/调用实参各自统计子树效果数)。
        if (effectProbe.isNotEmpty()) effectProbe[effectProbe.size - 1] += 1
        recordStatementEffect(span, kind, atomicPlace, site)
        val ctx = lambdaCtxs.lastOrNull()
        if (ctx != null) ctx.color = Color.Act
        else if (currentColor != Color.Act) effectError(span, message)
    }

    /** 效果探针计数栈(noteActEffect 累加栈顶;probeEffects 压/弹并向上累加)。 */
    internal val effectProbe = mutableListOf<Int>()

    /** 语句级效果帧；嵌套语句独立结算，不向包含语句传播。 */
    internal val statementEffectFrames = mutableListOf<StatementEffectFrame>()

    /** 语句/管道效果诊断的双遍检查去重键。 */
    internal val statementEffectWarned = mutableSetOf<String>()

    /** 兄弟效果警告的行级去重键(双遍解析与嵌套组合不重复点名)。 */
    internal val siblingWarned = mutableSetOf<String>()

    /** 兄弟效果警告的公共发射:act 合法性门 + 行级去重 + 按 lint 级别上报。
     *  (三处调用:call 实参 / 值运算两侧 / directCall 实参。) */
    internal fun warnSiblingEffects(span: Span, message: String) {
        if (!actEffectsLegal) return
        val frame = statementEffectFrames.lastOrNull()
        frame?.nonLinear = true
        val key = "${currentFileKey ?: ""}:${span.line}"
        if (key in siblingWarned) {
            // 本行已有实际 sibling 诊断；保持既有去重，但 Ignore 不进入此集合。
            frame?.diagnosed = true
        } else if (reportDiag(Diag.SiblingEffect, span, message)) {
            siblingWarned += key
            frame?.diagnosed = true
        }
    }

    /** 当前语境下 act 效果是否合法(fun/def 语境的 act 效果已被硬错覆盖,不重复点名)。 */
    internal val actEffectsLegal: Boolean
        get() = lambdaCtxs.isNotEmpty() || currentColor == Color.Act

    /** 分层效果计数:块内的 act 效果数(弹出后向上累加,父级看到子树总量)。 */
    internal fun <T> probeEffects(block: () -> T): Pair<T, Int> {
        effectProbe.add(0)
        val r = block()
        val c = effectProbe.removeAt(effectProbe.size - 1)
        if (effectProbe.isNotEmpty()) effectProbe[effectProbe.size - 1] += c
        return r to c
    }

    /** immediate(返回 T or E)调用的使用位门。
     *  消费位(or 链首/as Result,allowImmediate)放行返回 null;非消费位按作用域裁决:
     *  - eligible 的 fun 作用域(返回 T or E、err 匹配、无 @noautofail):合成 or fail
     *    (标记 expr.autoFail,Desugar 发 CoreCatchExpr),返回成功类型 ok;
     *  - err 不匹配/@noautofail:针对性点名,返回 null(调用方照常返回 or 类型);
     *  - act/lambda/def/无 or 返回:维持泛型点名,返回 null。
     *  处理链的一环(这一环恰是调用,[CatchStation])不在此点名:与到此为止的链同 T 时透传
     *  (调用保持 or 类型——它接住了到此为止的错误,自己的错误继续向右);不同 E 仍按 fun 的
     *  自动传播规则裁决,都不成立时静默放行类型(由 orChain 定型)。 */
    internal fun Check.immediateUseGate(
        expr: CallExpr,
        immediate: Boolean,
        or: SemaType.Or?,
        allowImmediate: Boolean,
        span: Span,
    ): SemaType? {
        if (!immediate) {
            immediateNodes.remove(expr)
            return null
        }
        immediateNodes += expr
        if (allowImmediate) return null
        val ret = currentReturn as? SemaType.Or
        val station = catchStation
        if (station != null && station.call === expr && or != null) {
            if (or.ok == station.leftOr.ok && or.err == station.leftOr.err) return null
            // T 相同而 E 不同:fun 的返回 E 是包含该站 E 的联合时按既有自动传播规则处理
            // (失败值加宽成联合成员传出),否则透传——这一环接住到此为止的错误,自己的错误继续向右传。
            val funScope = currentColor == Color.Fun && lambdaCtxs.isEmpty() && ret != null
            if (funScope && !currentNoAutoFail && errWidensTo(or.err, ret.err)) {
                expr.autoFail = or
                return or.ok
            }
            return null
        }
        if (or != null && currentColor == Color.Fun && lambdaCtxs.isEmpty() && ret != null) {
            if (currentNoAutoFail) {
                diagnostics.error(
                    Category.Result, span,
                    "@noautofail 已禁用自动失败传播——请显式写 or fail(或 or/as Result 处理)",
                )
                return null
            }
            // err 匹配 = 相同,或签名的 E 是包含调用 E 的联合(失败值自动加宽)。
            if (errWidensTo(or.err, ret.err)) {
                expr.autoFail = or
                return or.ok
            }
            diagnostics.error(
                Category.Result, span,
                "错误类型不匹配:调用产生 T or ${or.err},当前 fun 返回 T or ${ret.err}——失败传播需要显式 or 处理",
            )
            return null
        }
        diagnostics.error(Category.Result, span, "返回 T or E 的调用必须立即使用 or 或 as Result")
        return null
    }

    /** 诊断规则发射:按 --lint 与所在文件的 @lint 解析生效级别(Ignore 不发射),编号随诊断透传。 */
    internal fun reportDiag(diag: Diag, span: Span, message: String): Boolean {
        val level = diagnostics.lintFor(lint).levelOf(diag)
        return when (level) {
            LintLevel.Ignore -> false
            LintLevel.Warning -> {
                diagnostics.warning(diag.category, span, message, code = diag.code); true
            }

            LintLevel.Error -> {
                diagnostics.error(diag.category, span, message, code = diag.code); true
            }
        }
    }

    /**
     * 文件头里描述文件自身的注解:建树后只剩 @lint 与 @jvmPackage 可能出现,其余点名拒绝。
     * `@lint("规则=级别", …)` 登记为本文件的诊断级别(多条合并,后写的覆盖先写的);
     * `@jvmPackage("com.acme.math")` 指定 JVM 后端把本文件生成的类放进哪个 Java 包,值留在
     * FileModule.annotations 上由后端读取,这里只核对形态。
     */
    private fun registerFileAnnotations(path: String, annotations: List<Modifier>) {
        var fileLint: LintSettings? = null
        var packageSeen = false
        for (a in annotations) {
            when (a.name) {
                "lint" -> fileLint = registerFileLint(a, path, fileLint)
                "jvmPackage" -> {
                    val lit = a.values.singleOrNull() as? StringLit
                    when {
                        a.args.isNotEmpty() || a.named.isNotEmpty() || a.values.size != 1 || lit == null ->
                            diagnostics.error(
                                Category.Syntax, a.span,
                                "注解 @jvmPackage 只接受一个包名字符串字面量(如 @jvmPackage(\"com.acme.math\"))",
                                fileName = path,
                            )
                        packageSeen ->
                            diagnostics.error(Category.Syntax, a.span, "注解 @jvmPackage 在同一文件只能出现一次", fileName = path)
                        else -> validateJvmPackage(lit.value, a, path)
                    }
                    packageSeen = true
                }
                else -> diagnostics.error(
                    Category.Syntax, a.span,
                    "注解 @${a.name} 不支持文件形式(可用于文件头的注解:${fileAnnotationNames.joinToString("、")})",
                    fileName = path,
                )
            }
        }
        fileLint?.let { diagnostics.setFileLint(path, it) }
    }

    /** `@lint` 的实参必须是 `"规则=级别"` 形态的字符串字面量,规则与级别都要认识;返回并入后的级别设置。 */
    private fun registerFileLint(a: Modifier, path: String, fileLint: LintSettings?): LintSettings? {
        val spec = "\"规则=级别\" 形态的字符串字面量(如 @lint(\"sibling-effect=error\"))"
        if (a.args.isNotEmpty() || a.named.isNotEmpty()) {
            diagnostics.error(Category.Syntax, a.span, "注解 @lint 只接受 $spec", fileName = path)
            return fileLint
        }
        if (a.values.isEmpty()) {
            diagnostics.error(Category.Syntax, a.span, "注解 @lint 至少给一条规则", fileName = path)
        }
        var acc = fileLint
        for (v in a.values) {
            val lit = v as? StringLit
            val (slug, levelText) = lit?.let { LintSettings.splitSpec(it.value) } ?: ("" to "")
            val level = LintSettings.parseLevel(levelText)
            when {
                lit == null || slug.isEmpty() ->
                    diagnostics.error(Category.Syntax, v.span, "注解 @lint 的实参必须是 $spec", fileName = path)
                Diag.bySlug(slug) == null ->
                    diagnostics.error(
                        Category.Syntax, v.span,
                        "未知的诊断规则 `$slug`(规则与默认级别见 docs/diagnostics.md)",
                        fileName = path,
                    )
                level == null ->
                    diagnostics.error(Category.Syntax, v.span, "未知的诊断级别 `$levelText`(error、warning、ignore)", fileName = path)
                else -> acc = (acc ?: lint).with(slug, level) ?: acc
            }
        }
        return acc
    }

    /** 包名:非空、以点分隔、每段是 Java 标识符且不是 Java 关键字。 */
    private fun validateJvmPackage(value: String, a: Modifier, path: String) {
        val bad = badJavaPackageSegment(value)
        val message = when {
            value.isEmpty() -> "注解 @jvmPackage 的包名不能为空"
            bad != null && bad in javaKeywords -> "注解 @jvmPackage 的包名段 `$bad` 是 Java 关键字,换一个名字"
            bad != null -> "注解 @jvmPackage 的包名 `$value` 不合法:以点分隔的标识符段(如 com.acme.math)"
            else -> null
        }
        message?.let { diagnostics.error(Category.Syntax, a.span, it, fileName = path) }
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
        if (sym in pinned) {
            // 捕获是值快照:快照下来的不是 pin 槽的当前值,lambda 体内却又按指针视图解引用
            // (读到捕获瞬间的陈旧值);逃逸出 pin 块的闭包握着已失效的槽。与「禁止返回/传
            // inout/经非局部退出带出」是同一条规则:pin 槽只在块内有效,地址必须保持稳定。
            diagnostics.error(
                Category.Alias, span,
                "pin 作用域内禁止用 lambda 捕获 '${sym.name}'：地址必须保持稳定（槽只在块内有效）",
            )
            return
        }
        if (sym.type is SemaType.FfiStruct) {
            // ffi struct 值是帧内存指针,入闭包环境会随帧消亡(v1 点名拒绝)。
            diagnostics.error(Category.Unimplemented, span, "lambda 暂不能捕获 ffi struct 值")
            return
        }
        if (sym.type is SemaType.Mut && (sym.type as SemaType.Mut).local) {
            // 捕获是值快照(句柄快照):局部盒被 lambda 捕获后,lambda 的逃逸
            // (函数值)会把盒带出函数——写入即可见,与不逃逸冲突,点名拒绝。
            diagnostics.error(
                Category.Effect, span,
                "lambda 不能捕获局部 mut 盒（快照即逃逸；共享盒的写入需 act 域）",
            )
            return
        }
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
                ctx.captureOrder += cap
                capturesOf.getOrPut(sym) { mutableListOf() }.add(cap)
            }
        }
    }

    // ------------------------------------------------------- @when 条件编译

    /** 声明携带的 @when 条件(块头 + 声明级,语义取与);无则空。 */
    private fun whenModifiersOf(decl: Decl): List<Modifier> = when (decl) {
        is FunDecl -> decl.annotations
        is ConstDecl -> decl.modifiers
        else -> emptyList()
    }.filter { it.name == "when" }

    /** 清单根字段值(登记事实,docs/system-programming.md §2);未知字段 null。
     *  %%manifest 不做自动导入:仅此两字段,其余(或更深路径)点名。 */
    internal fun manifestFieldValue(segments: List<String>): String? = when (segments) {
        listOf("manifest", "arch") -> target.arch.key
        listOf("manifest", "env") -> target.env.key()
        else -> null
    }

    /** 注解表达式是否含 def 调用(第一轮挂起判据:名录未就绪时不折)。 */
    private fun hasDefCall(e: Expr): Boolean = when (e) {
        is lumos.standard.ast.CallExpr -> true
        is GroupExpr -> hasDefCall(e.inner)
        is BinaryExpr -> hasDefCall(e.left) || hasDefCall(e.right)
        is lumos.standard.ast.NamedArgExpr -> hasDefCall(e.value)
        else -> false
    }

    /**
     * 注解实参就地字面化:折常量后整表替换,后续消费点(段名/符号名/级别)
     * 与下降层直读字面量。求值失败(已点名)保持原表达式。只字面化值语义
     * 注解;@runtime 的 %%path 是绑定、@env 是形参声明——两者都不是值。
     *
     * defOk=false(第一轮):含 def 调用的声明挂起([pendingAnnotatedDecls]),
     * 名录就绪后第二轮(defOk=true)补折;此时 CallExpr 才可达(按需求值)。
     */
    private fun literalizeDecl(d: Decl, defOk: Boolean) {
        val anns: List<Modifier> = when (d) {
            is FunDecl -> d.annotations
            is ConstDecl -> d.modifiers
            else -> return
        }
        if (anns.isEmpty()) return
        if (!defOk && anns.any { m -> m.values.any { hasDefCall(it) } || m.named.any { hasDefCall(it.value) } }) {
            pendingAnnotatedDecls += d
            return
        }
        if (defOk) pendingAnnotatedDecls.remove(d) // 拉取路径已补折,主循环第二轮不再重折(防失败重复点名)
        val valueAnns = setOf("when", "section", "symbol", "mem") + JVM_BINDING_ANNOTATIONS
        for (m in anns) {
            if (m.name !in valueAnns) continue
            m.values = m.values.map { e ->
                constEval(e, "注解 @${m.name}", defOk = defOk)?.let {
                    when (it) {
                        is ConstVal.S -> StringLit(it.v, e.span)
                        is ConstVal.B -> BoolLit(it.v, e.span)
                        is ConstVal.I -> IntLit(it.v, null, e.span)
                        is ConstVal.T -> e
                    }
                } ?: e
            }
            for (na in m.named) {
                constEval(na.value, "注解 @${m.name}", defOk = defOk)?.let {
                    when (it) {
                        is ConstVal.S -> na.value = StringLit(it.v, na.value.span)
                        is ConstVal.B -> na.value = BoolLit(it.v, na.value.span)
                        is ConstVal.I -> na.value = IntLit(it.v, null, na.value.span)
                        is ConstVal.T -> na.value
                    }
                }
            }
        }
    }

    /**
     * 体检查的调度器通道(RFC §6 切片 3):体检查的相位推进全部经此——
     * 已达标跳过(注解 def 拉取与全量循环共用,诊断去重),窗口内做 per-声明
     * 体检查与诊断归属(拉取路径的文件栈此刻是调用方的,按声明归属回正)。
     * 无账本通道(纯检查)直接跑,行为同旧。
     */
    internal fun ensureBodyChecked(decl: Decl) {
        val sched = scheduler
        if (sched == null) {
            val savedFile = currentFileKey
            val file = declFiles[decl]
            if (file != null) diagnostics.pushFile(file)
            currentFileKey = file
            try {
                checkDeclBody(decl)
            } finally {
                if (file != null) diagnostics.popFile()
                currentFileKey = savedFile
            }
            return
        }
        val st = sched.state(decl)
        if (st.phase >= Phase.BodyChecked) return
        if (st.inProgress) {
            sched.ensure(decl, Phase.BodyChecked, "体检查")
            return
        }
        sched.enter(decl, Phase.BodyChecked)
        try {
            val savedFile = currentFileKey
            val file = declFiles[decl]
            if (file != null) diagnostics.pushFile(file)
            currentFileKey = file
            try {
                checkDeclBody(decl)
            } finally {
                if (file != null) diagnostics.popFile()
                currentFileKey = savedFile
            }
        } finally {
            sched.leave(decl, Phase.BodyChecked)
        }
    }

    /**
     * def 直呼的按需求值(RFC §6 切片 2/3):被调声明沿依赖边被拉过
     * 「体检查 + 值解释」——注解求值点(第二轮字面化)早于全量体检查,
     * 被调体在求值时必须先就绪。体检查走 [ensureBodyChecked] 统一通道。
     *
     * 栈窗口覆盖解释段:值级需求打到处理中节点(其求值窗口开着)即环——
     * def 值互指非法,运行时互递归只触发签名级需求不进此通道。已求值
     * 节点重解释(纯函数)。返回 null = 已点名/求值失败,调用方放弃。
     */
    private fun evalDefCall(decl: FunDecl, bound: Map<String, ConstVal>, via: String): ConstVal? {
        val sched = scheduler ?: return null
        val st = sched.state(decl)
        if (st.inProgress) {
            sched.ensure(decl, Phase.DefEvaled, via)
            return null
        }
        // 跨阶段拉取:被调注解字面化(其 def 调用递归拉取)在先;体检查
        // 已点名的声明不再解释(错误增量判定 + 带错记忆——首次拦增量,
        // 后续调用增量恒零,查记忆拦,避免求值器次生噪音)。
        if (decl in defEvalBlocked) return null
        literalizeDecl(decl, defOk = true)
        val errsBefore = diagnostics.all.count { it.severity == Severity.Error }
        ensureBodyChecked(decl)
        if (diagnostics.all.count { it.severity == Severity.Error } > errsBefore) {
            defEvalBlocked += decl
            return null
        }
        sched.enter(decl, Phase.DefEvaled)
        try {
            return evalDefBody(decl, bound, via)
        } finally {
            sched.leave(decl, Phase.DefEvaled)
        }
    }

    /** 条件求值;非常量条件诊断后按真放行——不误剪分支。 */
    private fun evalWhenCond(cond: Expr?): Boolean {
        if (cond == null) return true // 参数缺失/形态问题:validateAnnotations 点名,剪枝放行
        val v = constEval(cond, "@when 条件")
        return (v as? ConstVal.B)?.v ?: true
    }

    /**
     * 注解实参的受限常量求值(standard AST 层):字面量、%% 路径、字符串
     * 拼接、比较与逻辑运算;def 直呼(defOk 时)按需求拉取被调体后受限
     * 解释(docs/pipeline.md §6 纵切片 2)。env = def 形参绑定(嵌套解释),
     * defOk = def 调用通道开(仅第二轮字面化)。
     */
    internal fun constEval(
        e: Expr,
        where: String,
        env: MutableMap<String, ConstVal> = mutableMapOf(),
        defOk: Boolean = false,
    ): ConstVal? = when (e) {
        is StringLit -> ConstVal.S(e.value)
        is BoolLit -> ConstVal.B(e.value)
        is TriboolLit -> ConstVal.T(e.value)
        is IntLit -> ConstVal.I(
            e.value,
            e.type as? SemaType.PhaseInt,
            (e.type as? SemaType.Bits) ?: e.tag?.let { bitsTypeOf(it) },
        )
        is BuiltinPathExpr -> {
            val lit = lumos.builtin.BuiltinValues.byPath[e.segments]
            if (lit != null) {
                constEval(lit.withSpan(e.span), where, env, defOk)
            } else {
                manifestFieldValue(e.segments)?.let { ConstVal.S(it) } ?: run {
                    diagnostics.error(
                        Category.Name, e.span,
                        "$where 的清单根仅提供 %%manifest.arch 与 %%manifest.env:${e.segments.joinToString(".")}",
                    )
                    null
                }
            }
        }

        is GroupExpr -> constEval(e.inner, where, env, defOk)
        is IfExpr -> {
            val cond = constEval(e.cond, where, env, defOk)
            when {
                cond == null -> null
                cond !is ConstVal.B -> {
                    diagnostics.error(Category.Type, e.span, "$where 的 if 条件须是编译期布尔")
                    null
                }

                else -> {
                    val taken = if (cond.v) e.thenBlock else e.elseBlock
                    if (taken == null) {
                        diagnostics.error(Category.Type, e.span, "$where 的 if 表达式须有 else 分支(编译期求值须产出值)")
                        null
                    } else {
                        val stmts = taken.stmts
                        val tail = (stmts.lastOrNull() as? ExprStmt)?.expr
                        if (tail == null) {
                            diagnostics.error(Category.Type, taken.span, "$where 的 if 表达式分支须以值结尾(无 Unit 出口)")
                            null
                        } else {
                            // 块级快照恢复:分支内绑定不出块(遮蔽=同名覆盖,块外原值复位)。
                            val saved = env.toMap()
                            val v = try {
                                when (val pre = evalDefStmts(stmts.dropLast(1), env, where)) {
                                    is DefFlow.Fall -> constEval(tail, where, env, defOk)
                                    is DefFlow.Ret -> {
                                        diagnostics.error(
                                            Category.Unimplemented, taken.span,
                                            "$where 的 if 表达式分支内 return 暂不支持——把 return 提到语句位",
                                        )
                                        null
                                    }

                                    else -> {
                                        diagnostics.error(Category.Unimplemented, taken.span, "$where 的 if 表达式分支内出现循环控制语句")
                                        null
                                    }
                                }
                            } finally {
                                env.clear()
                                env.putAll(saved)
                            }
                            v
                        }
                    }
                }
            }
        }

        is BinaryExpr -> constEvalBinary(e, where, env, defOk)
        is NameExpr -> {
            // def 形参绑定(嵌套解释的实参引用)优先;预导入常量(true/false
            // = %%logic.*)裸名直译;def 求值域(defOk)引用顶层常量(值随引用
            // 递归求值,缓存防重复);其余裸名点名(不做自动导入)。
            val bound = env[e.name]
            val builtin = lumos.builtin.BuiltinValues.symbols[e.name]
            when {
                bound != null -> bound
                builtin != null -> constEval(builtin.value, where, env, defOk)
                defOk && constants[e.name] != null -> defConstValue(e.name, where)
                defOk -> {
                    diagnostics.error(
                        Category.Syntax, e.span,
                        "$where 引用了未定义或非编译期常量的名字 ${e.name}(可用:形参/true/false/顶层常量/def 函数)",
                    )
                    null
                }

                else -> {
                    diagnostics.error(
                        Category.Syntax, e.span,
                        "$where 的判据「${e.name}」须写完整路径 %%manifest.…(不做自动导入;清单根仅 arch/env 两字段)",
                    )
                    null
                }
            }
        }

        is lumos.standard.ast.CallExpr -> if (defOk) {
            constEvalCall(e, where, env)
        } else {
            // 第一轮:含 def 调用的注解已由 literalizeDecl 挂起,此处不达。
            null
        }

        is CastExpr -> constEvalCast(e, where, env, defOk)

        else -> {
            diagnostics.error(
                Category.Unimplemented, e.span,
                "$where 暂只支持常量表达式(字面量/%% 路径/拼接/比较/if 表达式;def 调用随按需求值引擎落地)",
            )
            null
        }
    }

    private fun constEvalCast(e: CastExpr, where: String, env: MutableMap<String, ConstVal>, defOk: Boolean): ConstVal? {
        val value = constEval(e.inner, where, env, defOk) as? ConstVal.I ?: return null
        val phase = value.phase ?: e.inner.type as? SemaType.PhaseInt
        val target = resolveType(e.target) as? SemaType.Bits
        if (phase == null || target == null || target.arith == NumArith.Float ||
            (e.op != CastOp.As && e.op != CastOp.To)
        ) {
            diagnostics.error(Category.Type, e.span, "$where 仅支持编译期整数经 as/to 物化为定宽整数")
            return null
        }
        val unsigned = target.arith == NumArith.Unsigned
        val upper = java.math.BigInteger.ONE.shiftLeft(if (unsigned) target.width else target.width - 1)
        val min = if (unsigned) java.math.BigInteger.ZERO else upper.negate()
        val max = upper.subtract(java.math.BigInteger.ONE)
        if (e.op == CastOp.As) {
            if (value.v < min || value.v > max) {
                diagnostics.error(Category.Type, e.span, "$where 的编译期整数 ${value.v} 超出目标值域，as 不能保值")
                return null
            }
            return ConstVal.I(value.v, bits = target)
        }
        val modulus = java.math.BigInteger.ONE.shiftLeft(target.width)
        val wrapped = if (unsigned) {
            value.v.mod(modulus)
        } else {
            value.v.add(upper).mod(modulus).subtract(upper)
        }
        return ConstVal.I(wrapped, bits = target)
    }

    /**
     * 注解实参的 def 直呼求值:被调须是用户 def 函数(名录符号回指声明),
     * 实参按序在常量域求值并按形参名绑定;被调体按需拉过体检查后受限
     * 解释——v1 只认单 return(表达式体/块体同形)与常量表达式/def 调用。
     */
    private fun constEvalCall(e: lumos.standard.ast.CallExpr, where: String, env: MutableMap<String, ConstVal>): ConstVal? {
        val callee = e.callee as? NameExpr
        if (callee == null) {
            diagnostics.error(Category.Unimplemented, e.span, "$where 暂只支持对 def 函数的直接调用")
            return null
        }
        val sym = functions[callee.name] as? FunSymbol
        val decl = sym?.decl as? FunDecl
        if (sym == null || decl == null || sym.color != Color.Def) {
            diagnostics.error(
                Category.Unimplemented, e.span,
                "$where 的被调「${callee.name}」不是用户 def 函数(注解实参 v1 只开放 def 直呼)",
            )
            return null
        }
        val argVals = e.args.map { constEval(it, where, env, defOk = true) }
        if (argVals.any { it == null }) return null
        if (argVals.size != decl.params.size) {
            diagnostics.error(
                Category.Type, e.span,
                "${decl.name} 期望 ${decl.params.size} 个参数,得到 ${argVals.size}",
            )
            return null
        }
        val mismatch = decl.params.withIndex().firstOrNull { (i, p) ->
            !constValMatches(argVals[i]!!, decl.semaParams?.getOrNull(i))
        }
        if (mismatch != null) {
            diagnostics.error(
                Category.Type, e.span,
                "${decl.name} 的形参 ${mismatch.value.name} 与实参种类不匹配",
            )
            return null
        }
        if (scheduler == null) {
            diagnostics.error(
                Category.Unimplemented, e.span,
                "$where 的 def 调用需要调度器通道(纯检查模式不开放注解实参 def 直呼)",
            )
            return null
        }
        val bound = mutableMapOf<String, ConstVal>()
        for ((i, p) in decl.params.withIndex()) {
            bound[p.name] = coerceConstToDeclType(argVals[i]!!, decl.semaParams?.getOrNull(i), e.args[i].span) ?: return null
        }
        return evalDefCall(decl, bound, "$where 的 def 调用")
    }

    /** 常量值种类与 def 形参声明类型的大类对齐(semaParams 由体检查回填)。 */
    private fun constValMatches(v: ConstVal, t: SemaType?): Boolean = when (v) {
        is ConstVal.S -> t is SemaType.Str
        is ConstVal.B -> t == SemaType.Bool || t == SemaType.Tribool
        is ConstVal.T -> t == SemaType.Tribool
        is ConstVal.I -> when (t) {
            is SemaType.PhaseInt -> v.bits == null &&
                phaseSignCompatible(v.phase?.sign ?: SemaType.PseudoSign.Undecided, t) &&
                (t.sign != SemaType.PseudoSign.Unsigned || v.v.signum() >= 0)

            is SemaType.Bits -> v.phase == null && (v.bits == null || v.bits == t) &&
                (v.bits != null || constFitsBits(v.v, t))

            else -> t is SemaType.PseudoInt && v.phase == null && v.bits == null
        }
    }

    private fun constFitsBits(v: java.math.BigInteger, bits: SemaType.Bits): Boolean {
        if (bits.arith == NumArith.Float) return false
        val unsigned = bits.arith == NumArith.Unsigned
        val upper = java.math.BigInteger.ONE.shiftLeft(if (unsigned) bits.width else bits.width - 1)
        val min = if (unsigned) java.math.BigInteger.ZERO else upper.negate()
        return v >= min && v < upper
    }

    private fun coerceConstToDeclType(v: ConstVal, t: SemaType?, span: Span): ConstVal? {
        if (v is ConstVal.T) return if (t == SemaType.Tribool) v else null
        if (v is ConstVal.B && t == SemaType.Tribool) return ConstVal.T(Tribool.fromBool(v.v))
        if (t is SemaType.Bits && t.arith != NumArith.Float) {
            val i = v as? ConstVal.I ?: return null
            if (i.phase != null || (i.bits != null && i.bits != t) || !constFitsBits(i.v, t)) return null
            return ConstVal.I(i.v, bits = t)
        }
        if (t !is SemaType.PhaseInt) return v
        val i = v as? ConstVal.I ?: return null
        if (i.bits != null) return null
        if (t.sign == SemaType.PseudoSign.Unsigned && i.v.signum() < 0) {
            diagnostics.error(Category.Type, span, "uint 不能保存负数 ${i.v}")
            return null
        }
        return ConstVal.I(i.v, t)
    }

    /**
     * 顶层常量的编译期值(注解求值域;inferConstTypes 之后名录完整):值是
     * 常量表达式,递归求值可再触 def 调用(evalDefCall 的环判定兜底值循环)。
     * 缓存按名——重复引用与相互引用只求值一次;失败(null)同样入缓存,
     * 防级联重复点名。
     */
    private fun defConstValue(name: String, where: String): ConstVal? {
        if (defConstValCache.containsKey(name)) return defConstValCache[name]
        val sym = constants.getValue(name)
        defConstValCache[name] = null
        val v = constEval(sym.value, where, mutableMapOf(), defOk = true)
        defConstValCache[name] = v
        return v
    }

    /** def 体受限解释的执行流:Ret 求值出口,Fall 块自然结束,Break/Continue
     *  循环控制,Err 诊断已点名(向上终止求值)。 */
    private sealed interface DefFlow {
        data class Ret(val v: ConstVal) : DefFlow
        data object Fall : DefFlow
        data class Break(val label: String?) : DefFlow
        data object Continue : DefFlow
        data object Err : DefFlow
    }

    /**
     * def 体受限解释(RFC §2.1 的编译期值域;docs/pipeline.md §6.2 的求值端):
     * 逐语句——return(求值出口)、val 绑定、if/else、while/for(双界半开,
     * break/continue,10 万轮上限)、表达式语句。var/mut 绑定与赋值、match、
     * 带标签循环点名(编译期无堆对象/模式求值未及;与 CoreEval 的解释域
     * 对齐——两条通道的语义一致是约束,收敛为单一求值端点是终局)。
     */
    private fun evalDefBody(fn: FunDecl, bound: Map<String, ConstVal>, where: String): ConstVal? {
        val env = bound.toMutableMap()
        return when (val flow = evalDefStmts(fn.body.stmts, env, where)) {
            is DefFlow.Ret -> coerceConstToDeclType(flow.v, fn.semaReturnType, fn.body.span)
            is DefFlow.Fall -> {
                diagnostics.error(Category.Type, fn.body.span, "$where 的 def 函数 ${fn.name} 未 return 值(体自然结束)")
                null
            }

            else -> null
        }
    }

    private fun evalDefStmts(stmts: List<Stmt>, env: MutableMap<String, ConstVal>, where: String): DefFlow {
        for (stmt in stmts) {
            when (val flow = evalDefStmt(stmt, env, where)) {
                is DefFlow.Fall -> {}
                else -> return flow
            }
        }
        return DefFlow.Fall
    }

    private fun evalDefStmt(stmt: Stmt, env: MutableMap<String, ConstVal>, where: String): DefFlow = when (stmt) {
        is BindStmt -> {
            if (stmt.kind != BindKind.Val || stmt.names != null) {
                diagnostics.error(
                    Category.Unimplemented, stmt.span,
                    "$where 的 def 求值暂不支持 var/mut 绑定与元组解构(编译期无堆对象)",
                )
                DefFlow.Err
            } else {
                constEval(stmt.value, where, env, defOk = true)?.let { v ->
                    env[stmt.name] = v
                    DefFlow.Fall
                } ?: DefFlow.Err
            }
        }

        is ExprStmt -> when (val inner = stmt.expr) {
            is WhileExpr -> evalDefWhile(inner, env, where)
            is ForExpr -> evalDefFor(inner, env, where)
            // 跳转表达式(单形态):return 产 Ret(值由体尾核对),break/
            // continue 产循环控制,leave 点名(def 域无 lambda 帧)。
            is ReturnExpr -> {
                val v = inner.value
                if (v == null) {
                    diagnostics.error(Category.Type, inner.span, "$where 的 def 求值:裸 return 无值(def 是编译期函数,须产出值)")
                    DefFlow.Err
                } else {
                    constEval(v, where, env, defOk = true)?.let { DefFlow.Ret(it) } ?: DefFlow.Err
                }
            }

            is BreakExpr -> DefFlow.Break(inner.label)
            is ContinueExpr -> DefFlow.Continue
            is LeaveExpr -> {
                diagnostics.error(Category.Unimplemented, inner.span, "$where 的 def 求值暂不支持 leave(def 域无 lambda 帧)")
                DefFlow.Err
            }

            else -> {
                constEval(inner, where, env, defOk = true) ?: return DefFlow.Err
                DefFlow.Fall
            }
        }

        else -> {
            diagnostics.error(
                Category.Unimplemented, stmt.span,
                "$where 的 def 求值暂不支持该语句(赋值/match/leave 等;与 CoreEval 解释域对齐中)",
            )
            DefFlow.Err
        }
    }

    /** while 的编译期解释(单形态节点;10 万轮上限防失控)。 */
    private fun evalDefWhile(we: WhileExpr, env: MutableMap<String, ConstVal>, where: String): DefFlow {
        if (we.label != null) {
            diagnostics.error(Category.Unimplemented, we.span, "$where 的 def 求值暂不支持带标签循环")
            return DefFlow.Err
        }
        var rounds = 0
        while (true) {
            val cond = constEval(we.cond, where, env, defOk = true)
            if (cond == null) return DefFlow.Err
            if (cond !is ConstVal.B) {
                diagnostics.error(Category.Type, we.span, "$where 的 def 求值:while 条件须是编译期布尔")
                return DefFlow.Err
            }
            if (!cond.v) return DefFlow.Fall
            when (val body = evalDefBlock(we.body, env, where)) {
                is DefFlow.Break -> return DefFlow.Fall
                is DefFlow.Continue -> {}
                is DefFlow.Err -> return DefFlow.Err
                is DefFlow.Ret -> return body
                is DefFlow.Fall -> {}
            }
            if (++rounds > 100_000) {
                diagnostics.error(Category.Type, we.span, "$where 的 def 求值循环超过 100000 轮上限")
                return DefFlow.Err
            }
        }
    }

    /** for 的编译期解释(双界半开区间,与 CoreEval 同语义;单界迭代点名)。 */
    private fun evalDefFor(fe: ForExpr, env: MutableMap<String, ConstVal>, where: String): DefFlow {
        if (fe.label != null) {
            diagnostics.error(Category.Unimplemented, fe.span, "$where 的 def 求值暂不支持带标签循环")
            return DefFlow.Err
        }
        if (fe.end == null) {
            diagnostics.error(
                Category.Unimplemented, fe.span,
                "$where 的 def 求值 for 暂只支持双界区间(单界迭代数组/字符串未及;与 CoreEval 解释域对齐中)",
            )
            return DefFlow.Err
        }
        val lo = constEval(fe.start, where, env, defOk = true) as? ConstVal.I
        val hi = constEval(fe.end, where, env, defOk = true) as? ConstVal.I
        if (lo == null || hi == null) {
            diagnostics.error(Category.Type, fe.span, "$where 的 def 求值:for 区间端点须是编译期整数")
            return DefFlow.Err
        }
        var rounds = 0
        var i = lo.v
        while (i < hi.v) {
            env[fe.name] = ConstVal.I(i)
            val body = evalDefBlock(fe.body, env, where)
            when (body) {
                is DefFlow.Break -> return DefFlow.Fall
                is DefFlow.Continue -> {}
                is DefFlow.Err -> return DefFlow.Err
                is DefFlow.Ret -> return body
                is DefFlow.Fall -> {}
            }
            i = i.add(java.math.BigInteger.ONE)
            if (++rounds > 100_000) {
                diagnostics.error(Category.Type, fe.span, "$where 的 def 求值循环超过 100000 轮上限")
                return DefFlow.Err
            }
        }
        return DefFlow.Fall
    }

    /** 块执行:快照恢复(块内绑定不出块——内层遮蔽外层,块外原值复位)。 */
    private fun evalDefBlock(block: Block, env: MutableMap<String, ConstVal>, where: String): DefFlow {
        val saved = env.toMap()
        val flow = try {
            evalDefStmts(block.stmts, env, where)
        } finally {
            env.clear()
            env.putAll(saved)
        }
        return flow
    }

    private fun constEvalBinary(e: BinaryExpr, where: String, env: MutableMap<String, ConstVal>, defOk: Boolean): ConstVal? {
        val l = constEval(e.left, where, env, defOk) ?: return null
        if (e.op == BinOp.BoolAnd || e.op == BinOp.BoolOr) {
            if (l is ConstVal.T) {
                if (e.op == BinOp.BoolAnd && l.v == Tribool.False) return ConstVal.T(Tribool.False)
                if (e.op == BinOp.BoolOr && l.v == Tribool.True) return ConstVal.T(Tribool.True)
            } else {
                val lb = l as? ConstVal.B ?: return typeMismatch(e.span, where)
                if (e.op == BinOp.BoolAnd && !lb.v) return ConstVal.B(false)
                if (e.op == BinOp.BoolOr && lb.v) return ConstVal.B(true)
            }
        }
        val r = constEval(e.right, where, env, defOk)
        if (r == null) return null
        // 整数算术与位运算(def 求值域的数值面;除零点名,与 CoreEval 同纪律)。
        fun ints(op: String, f: (java.math.BigInteger, java.math.BigInteger) -> java.math.BigInteger): ConstVal? {
            val li = l as? ConstVal.I ?: return typeMismatch(e.span, where)
            val ri = r as? ConstVal.I ?: return typeMismatch(e.span, where)
            if ((e.op == BinOp.Div || e.op == BinOp.Mod) && ri.v.signum() == 0) {
                diagnostics.error(Category.Type, e.span, "$where 的 $op 除零")
                return null
            }
            var raw = f(li.v, ri.v)
            val phase = e.type as? SemaType.PhaseInt ?: li.phase ?: ri.phase
            val bits = if (phase == null) e.type as? SemaType.Bits ?: li.bits ?: ri.bits else null
            if (phase?.sign == SemaType.PseudoSign.Unsigned && raw.signum() < 0) {
                diagnostics.error(Category.Type, e.span, "$where 的 uint 运算产生负数 $raw")
                return null
            }
            if (bits != null && bits.arith != NumArith.Float) {
                val unsigned = bits.arith == NumArith.Unsigned
                val upper = java.math.BigInteger.ONE.shiftLeft(if (unsigned) bits.width else bits.width - 1)
                raw = if (unsigned) {
                    raw.mod(java.math.BigInteger.ONE.shiftLeft(bits.width))
                } else {
                    raw.add(upper).mod(java.math.BigInteger.ONE.shiftLeft(bits.width)).subtract(upper)
                }
            }
            return ConstVal.I(raw, phase, bits)
        }

        fun ordered(f: (Int) -> Boolean): ConstVal? = when {
            l is ConstVal.I && r is ConstVal.I -> ConstVal.B(f(l.v.compareTo(r.v)))
            l is ConstVal.S && r is ConstVal.S -> ConstVal.B(f(l.v.compareTo(r.v)))
            else -> typeMismatch(e.span, where)
        }

        fun valuesEqual(): Boolean = when {
            l is ConstVal.I && r is ConstVal.I -> l.v == r.v
            else -> l == r
        }

        return when (e.op) {
            BinOp.Add -> when {
                l is ConstVal.S && r is ConstVal.S -> ConstVal.S(l.v + r.v)
                l is ConstVal.I && r is ConstVal.I -> ints("加法") { a, b -> a.add(b) }
                else -> typeMismatch(e.span, where)
            }

            BinOp.Sub -> ints("减法", java.math.BigInteger::subtract)
            BinOp.Mul -> ints("乘法", java.math.BigInteger::multiply)
            BinOp.Div -> ints("除法", java.math.BigInteger::divide)
            BinOp.Mod -> ints("取余") { a, b -> a.remainder(b) }
            BinOp.BitAnd -> ints("按位与", java.math.BigInteger::and)
            BinOp.BitOr -> ints("按位或", java.math.BigInteger::or)
            BinOp.BitXor -> ints("按位异或", java.math.BigInteger::xor)
            BinOp.Shl -> ints("左移") { a, b -> a.shiftLeft(b.intValueExact()) }
            BinOp.Shr -> ints("右移") { a, b -> a.shiftRight(b.intValueExact()) }
            BinOp.Eq -> ConstVal.B(valuesEqual())
            BinOp.Ne -> ConstVal.B(!valuesEqual())
            BinOp.Lt -> ordered { it < 0 }
            BinOp.Le -> ordered { it <= 0 }
            BinOp.Gt -> ordered { it > 0 }
            BinOp.Ge -> ordered { it >= 0 }
            BinOp.BoolAnd -> when {
                l is ConstVal.T || r is ConstVal.T -> {
                    val a = (l as? ConstVal.T)?.v ?: (l as? ConstVal.B)?.let { Tribool.fromBool(it.v) }
                        ?: return typeMismatch(e.span, where)
                    val b = (r as? ConstVal.T)?.v ?: (r as? ConstVal.B)?.let { Tribool.fromBool(it.v) }
                        ?: return typeMismatch(e.span, where)
                    ConstVal.T(kleeneAnd(a, b))
                }
                l is ConstVal.B && r is ConstVal.B -> ConstVal.B(l.v && r.v)
                else -> typeMismatch(e.span, where)
            }

            BinOp.BoolOr -> when {
                l is ConstVal.T || r is ConstVal.T -> {
                    val a = (l as? ConstVal.T)?.v ?: (l as? ConstVal.B)?.let { Tribool.fromBool(it.v) }
                        ?: return typeMismatch(e.span, where)
                    val b = (r as? ConstVal.T)?.v ?: (r as? ConstVal.B)?.let { Tribool.fromBool(it.v) }
                        ?: return typeMismatch(e.span, where)
                    ConstVal.T(kleeneOr(a, b))
                }
                l is ConstVal.B && r is ConstVal.B -> ConstVal.B(l.v || r.v)
                else -> typeMismatch(e.span, where)
            }

            BinOp.Rol, BinOp.Ror -> {
                // 循环移位的宽度语义:rotate 需要循环宽度(ConstVal.I 未携带
                // 类型宽度;左操作数字面量的值域推断不可靠),随求值引擎扩展。
                diagnostics.error(
                    Category.Unimplemented, e.span,
                    "$where 暂不支持循环移位(宽度语义未及;与 CoreEval 解释域对齐中)",
                )
                null
            }

            BinOp.Select -> {
                diagnostics.error(Category.Unimplemented, e.span, "$where 暂不支持选择/聚合运算符 ~>")
                null
            }
        }
    }

    private fun kleeneAnd(a: Tribool, b: Tribool): Tribool = when {
        a == Tribool.False || b == Tribool.False -> Tribool.False
        a == Tribool.True && b == Tribool.True -> Tribool.True
        else -> Tribool.Unknown
    }

    private fun kleeneOr(a: Tribool, b: Tribool): Tribool = when {
        a == Tribool.True || b == Tribool.True -> Tribool.True
        a == Tribool.False && b == Tribool.False -> Tribool.False
        else -> Tribool.Unknown
    }

    private fun typeMismatch(span: Span, where: String): ConstVal? {
        diagnostics.error(Category.Type, span, "$where 的运算两侧种类不匹配")
        return null
    }

}

/** 注解实参的折常量结果(docs/system-programming.md §2.1 的受限求值域)。 */
internal sealed interface ConstVal {
    data class S(val v: String) : ConstVal
    data class B(val v: Boolean) : ConstVal
    data class T(val v: Tribool) : ConstVal
    data class I(
        val v: java.math.BigInteger,
        val phase: SemaType.PhaseInt? = null,
        val bits: SemaType.Bits? = null,
    ) : ConstVal
}

/**
 * 检查语境快照:函数窗口(checkFun/checkGenericFun)与常量窗口(顶层 val
 * 推导/初值检查)进入时全量保存、finally 恢复。手工保存清单的遗漏类
 * bug(inferConstTypes 曾在 continue 路径漏恢复 inConstInit)被结构消除
 * ——新增语境字段入此快照即自动受全部窗口保护。
 */
internal class FunCtx(
    internal val color: Color,
    internal val funDecl: FunDecl?,
    internal val retType: SemaType,
    internal val rawmem: Boolean,
    internal val syscall: Boolean,
    internal val noAutoFail: Boolean,
    internal val constInit: Boolean,
    internal val constDecl: ConstDecl?,
    internal val linkedConstIndexCtx: Boolean,
    internal val genericParams: Set<String>,
)

/** 处于作用域的循环:break/continue 的目标。 */
internal class LoopCtx(
    val label: String?,
    /** 循环帧 id(Check 分配,单个 Check 实例内唯一;预导入与用户程序可能撞号,
     *  Desugar 按函数体重新映射为程序内唯一后带到 CoreWhileStmt.loopId)。 */
    val id: Int,
    /** 进入循环时的 lambda 嵌套深度:跳转点的深度大于它即跨 lambda(需控制帧通道)。 */
    val ownerLambdaDepth: Int,
    /** 是否有 break 指向本循环(含跨 lambda 的):恒真条件 + 无 break 才是永不完成。 */
    var breakTargeted: Boolean = false,
)

/**
 * 处理链的链站候选:`a or b()` 的这一环恰是调用时由 orChain 登记(求值该环期间有效,
 * 求值完即恢复外层候选)。immediateUseGate 据此区分链站与普通调用位:与左侧同 T or E
 * 的链站透传。按调用节点身份匹配——实参里的嵌套调用不算链站(仍在普通调用位)。
 */
internal class CatchStation(
    val call: CallExpr,
    val leftOr: SemaType.Or,
)

/**
 * 过滤处理块(Check 回填,见 [lumos.standard.ast.BlockExpr.orFilter]):只处理 [covered] 里的错误类型,
 * 其余重抛给右边的下一环。[inputErr] 是到达本块的错误类型(联合),[remaining] 是重抛的(收窄后的)
 * 错误类型,块类型 = 成功类型 or remaining。[errRef] 是当前错误值在下降层的绑定名(过滤块的参数由
 * Desugar 合成的 match 按成员分支绑定,不走 catch 的错误绑定名)。
 */
internal class OrFilter(
    val inputErr: SemaType,
    val covered: List<SemaType>,
    val remaining: SemaType,
    val errRef: String,
)

/** lambda 检查上下文(leave/return 的目标与退出类型合并现场)。 */
internal class LambdaCtx(
    val expr: LambdaExpr,
    val baseScopeDepth: Int,
    val parent: LambdaCtx?,
    /** lambda 标签（`name@{ ... }`）；`leave@name` 据此定位。 */
    val label: String? = null,
    var color: Color = Color.Fun,
    var retType: SemaType? = null,
    /** 出口值里有立即处理型值(未收束的 or 链等):lambda 的函数类型是立即处理型(调用结果须就地处理)。 */
    var retImmediate: Boolean = false,
    /** 期望返回类型是联合时:出口值(尾表达式/leave)按它加宽(lambdaExpr 回填;非联合为 null)。 */
    var expectedUnionRet: SemaType.Variant? = null,
    var retDomain: Domain? = Domain.Empty,
    var retDomainUnknown: Boolean = false,
    var hasReturn: Boolean = false,
    var hasFail: Boolean = false,
    /** 捕获登记表（身份键；只作查重——迭代序取决于身份哈希，同一 JVM 内每次编译都可能不同，不能当布局用）。 */
    val captures: MutableMap<Symbol, Capture> = IdentityHashMap(),
    /** 捕获的登记序（首个使用点在前）——闭包 env 的槽位按此排布，必须确定。 */
    val captureOrder: MutableList<Capture> = mutableListOf(),
)

/** 参数读写追踪(别名/逃逸分析的现场)。 */
internal class Access {
    val reads: MutableSet<Symbol> = identitySet()
    val writes: MutableSet<Symbol> = identitySet()
}
