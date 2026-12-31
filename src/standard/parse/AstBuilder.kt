package lumos.standard.parse

import lumos.ast.*
import lumos.parse.LumosLexer
import lumos.parse.LumosParser
import lumos.shared.CharLiterals
import lumos.shared.DslWords
import lumos.shared.MultiLineStrings
import lumos.shared.ParsedNumber
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span
import lumos.shared.num.NumLit
import lumos.shared.num.NumberLiterals
import lumos.standard.ast.*
import org.antlr.v4.runtime.BaseErrorListener
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.CommonTokenStream
import org.antlr.v4.runtime.ListTokenSource
import org.antlr.v4.runtime.misc.ParseCancellationException
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.RecognitionException
import org.antlr.v4.runtime.Recognizer
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.TokenStream
import org.antlr.v4.runtime.tree.ParseTree
import org.antlr.v4.runtime.tree.TerminalNode

class AstBuilder internal constructor(
    private val dsl: DslHost,
    private val tokens: TokenStream? = null,
) {
    /** 常规装载:每个文件一个宿主——处理器产出的定义归属这个文件,共享定义与唯一名字也以文件为范围。 */
    constructor(
        diagnostics: DiagnosticBag? = null,
        fileName: String? = null,
        tokens: TokenStream? = null,
    ) : this(DslHost(diagnostics, fileName), tokens)

    private companion object {
        /** 列标注的合法取值；默认 unique 不需要写出。 */
        val TABLE_ATTRS = setOf("unique", "repeatable", "index")
    }

    /** 文件头 `@file [ … ]` 里的注解,原样映射(名字与实参是否合法由 Check 裁决);没有文件头时为空。 */
    fun headerAnnotations(header: LumosParser.FileAnnotationsContext?): List<Modifier> =
        header?.let { annotations(it.annotation(), detectEnvConsecutive = false) } ?: emptyList()

    /**
     * 顶层声明逐条构建。Parse 的出错路径把"快路径已解析完的声明"与"全上下文重解析的尾部"
     *  拼成一个列表传进来;span 取文件首 token(与整棵树的 program 上下文同位)。
     *  DSL 处理器为某条声明里面的词产出的定义插在这条声明之前(见 DslHost)。
     *
     * 文件头的注解列表按名字分两路(名字的合法性不在这一层裁决):批量类([BATCH_ANNOTATIONS],与块头
     *  同一集合)标上文件头身份后并入本文件的全部声明——含 DSL 处理器产出的定义;其余留在
     *  `Program.fileAnnotations`,由 Check 裁决(描述文件自身的注解在那里生效)。
     */
    fun build(
        decls: List<LumosParser.DeclContext>,
        span: Span,
        header: LumosParser.FileAnnotationsContext? = null,
    ): Program {
        val items = headerAnnotations(header)
        val origin = header?.let { span(it) }
        val batch = items.filter { it.name in BATCH_ANNOTATIONS }.map { it.copy(origin = origin) }
        val fileLevel = items.filterNot { it.name in BATCH_ANNOTATIONS }
        val out = mutableListOf<Decl>()
        for (d in decls) {
            val (before, built) = dsl.topLevel { d.buildTopDecls() }
            out += before
            out += built
        }
        // 文件头的批量注解对没有注解位的声明(struct/variant/enum 等)不生效,原样保留。
        val withBatch = if (batch.isEmpty()) out else out.map { withBatchAnnotations(it, batch) ?: it }
        return Program(withBatch, span, fileAnnotations = fileLevel)
    }

    /**
     * 批量注解(块头或文件头)并入一条声明:只作用于能携带注解的声明(fun/act/ffi/顶层 val),批量注解
     *  开在声明级注解之前;并入后刷新由注解派生的 @mem 级别位。其余声明种类没有注解位,返回 null——
     *  块内由此点名拒绝,文件头原样跳过。
     */
    private fun withBatchAnnotations(d: Decl, batch: List<Modifier>): Decl? = when (d) {
        is FunDecl -> {
            val merged = batch + d.annotations
            d.copy(
                annotations = merged,
                memLocal = !d.isFfi && merged.any { it.name == "mem" && it.constString == "local" },
                memStack = !d.isFfi && merged.any { it.name == "mem" && it.constString == "stack" },
                memRegion = !d.isFfi && merged.any { it.name == "mem" && it.constString == "region" },
            )
        }
        is DefConstDecl -> d.copy(modifiers = batch + d.modifiers)
        is StaticValDecl -> d.copy(modifiers = batch + d.modifiers)
        else -> null
    }

    /**
     * 顶层声明:能力域块展开为块内声明序列(块注解并入各声明),其余单条。
     * 块语法对所有注解开放——不在这里按注解名拦截;块注解置 origin(块 span,
     * 同块共享=块身份),实际不支持块形式的注解由 Check 按 origin 点名拒绝。
     */
    private fun LumosParser.DeclContext.buildTopDecls(): List<Decl> {
        val blk = this.declBlock()
        val ib = this.implBlock()
        if (blk != null) {
            val blockAnns = annotations(blk.annotation()).map { it.copy(origin = span(blk)) }
            return blk.decl().map { inner ->
                when {
                    // v1 块不可嵌套。
                    inner.declBlock() != null -> UnsupportedDecl("<能力域块>", "能力域块不可嵌套(v1)", span(inner))

                    inner.implBlock() != null -> UnsupportedDecl(
                        "<能力域块>", "impl 块不能嵌在注解块内(v1)", span(inner)
                    )

                    else -> when (val built = inner.buildDecl()) {
                        // 块内声明自己就有问题:保留它自己的说明。块注解与声明级注解取并集(块注解开前,span 指向块头)。
                        is UnsupportedDecl -> built
                        else -> withBatchAnnotations(built, blockAnns) ?: UnsupportedDecl(
                            // 结构性边界:块内声明必须能携带注解(其余声明类无注解位)。
                            "<能力域块>",
                            "@${blockAnns.first().name} 块内只支持 fun/act/ffi/顶层 val 声明",
                            span(inner),
                        )
                    }
                }
            }
        }
        if (ib != null) return buildImplBlock(ib)
        return listOf(this.buildDecl())
    }

    /** 路径的根前缀文本（"%%" / "::"），无前缀返回 null。 */
    private fun pathPrefix(qn: LumosParser.QualifiedNameContext): String? = when {
        qn.PP() != null -> "%%"
        qn.CC() != null -> "::"
        else -> null
    }

    private fun pathSegments(qn: LumosParser.QualifiedNameContext): List<String> = qn.NAME().map { it.text }

    private fun pathDotted(qn: LumosParser.QualifiedNameContext): String = qn.NAME().joinToString(".") { it.text }

    /** impl 块展开:内部的 val 省略 owner 前缀时,自动补上 impl 的 owner。
     *  `impl A { val a = 1; val b = 2 }` → StaticValDecl(owner="A", name="a") 等。
     *  块头的可见性(`pub impl` / `prv impl`)并入没写可见性的成员——成员自身的
     *  vis 优先(与注解块「块头并入成员」同一纪律)。写出限定名的成员
     *  (`val C.c = 2`)归属该 owner;多于两段的路径点名(owner 必须是单个类型名)。 */
    private fun buildImplBlock(ib: LumosParser.ImplBlockContext): List<Decl> {
        val ownerQn = ib.qualifiedName()
        pathPrefix(ownerQn)?.let { prefix ->
            return listOf(
                UnsupportedDecl(
                    "<impl>", "impl 块的类型名不能带 $prefix 前缀：${ownerQn.text}", span(ownerQn)
                )
            )
        }
        val owner = pathDotted(ownerQn)
        val blockVis = ib.vis()?.visibility()
        return ib.decl().map { d ->
            val cd = d.constDecl() ?: return@map UnsupportedDecl("<impl>", "impl 块内暂时只支持 val 常量声明", d.span)
            if (cd.VAR() != null) {
                return@map UnsupportedDecl(cd.qualifiedName().text, "impl 块内暂不支持 var，请使用 val", cd.span)
            }
            val cdQn = cd.qualifiedName()
            pathPrefix(cdQn)?.let { prefix ->
                return@map UnsupportedDecl("<静态成员>", "静态成员名不能带 $prefix 前缀：${cdQn.text}", cdQn.span)
            }
            val cdQNames = pathSegments(cdQn)
            if (cdQNames.size > 2) {
                return@map UnsupportedDecl(
                    "<静态成员>",
                    "静态成员的 owner 必须是单个类型名(本文件声明的 struct/mark):${cdQNames.joinToString(".")}",
                    span(cd),
                )
            }
            StaticValDecl(
                // 省略 owner 的成员(`val a = 1`)归属 impl 的 owner;写出限定名的取路径首段。
                owner = if (cdQNames.size > 1) cdQNames.first() else owner,
                name = cdQNames.last(),
                type = cd.type()?.build(),
                value = freeExpr(cd.freeExpr()),
                span(cd),
                visibility = cd.vis()?.visibility() ?: blockVis ?: Visibility.Package,
                modifiers = annotations(annotationSequence(cd.annotations())),
                isFfi = cd.FFI() != null,
            )
        }
    }

    /**
     * 声明级隔离:lenient 装载(LSP)下，错误恢复的树可能缺 token(如 `fun f( ->`
     * 的 NAME 为 null),本构建器会在 .text 上抛空指针。单条声明构建失败只把
     * 该声明降级为 UnsupportedDecl,其余声明照常产出——sema 不再因一处语法
     * 错误整体缺阵。严格装载(CLI)在语法错误时于 AstBuilder 之前即中止,
     * 此兜底不会触发。
     */
    private fun LumosParser.DeclContext.buildDecl(): Decl = try {
        this.buildDeclStrict()
    } catch (_: RuntimeException) {
        UnsupportedDecl("<语法错误>", "声明包含语法错误，已跳过该声明的检查", span(this))
    }

    private fun LumosParser.DeclContext.buildDeclStrict(): Decl = when {
        this.useDecl() != null -> {
            val u = this.useDecl()
            val t = u.useTarget()
            // 别名(显式别名 useName 或通配别名 usePattern)在 useDecl 级别,而非 useTarget 内。
            val alias = u.useName()?.text ?: u.usePattern()?.text
            // useDecl 有两组 annotations?(文法前后各一),合并为一组 Modifiers。
            val useAnns = annotations(annotationSequence(u.annotations()))
            when {
                // 全局根导入：期 3,装载点名（useTarget 的 qualifiedName 须带 :: 前缀）。
                t.qualifiedName() != null -> {
                    val qn = t.qualifiedName()
                    if (qn.CC() == null) {
                        return UnsupportedDecl("<use>", "use 路径必须是字符串或全局根路径(::模块):${qn.text}", span(u))
                    }
                    val glob = t.DOT() != null && t.STAR() != null
                    UseDecl(
                        "::${pathDotted(qn)}" + if (glob) ".*" else "",
                        u.span,
                        alias = alias,
                        visibility = u.vis()?.visibility() ?: Visibility.Package,
                        annotations = useAnns,
                    )
                }
                // 模式别名(通导改名)/ 显式别名 / 省略别名(stem 由装载层格式化)。
                else -> {
                    val path = unquote(t.STRING().text) ?: return UnsupportedDecl(
                        "<use>", "use 路径含未知转义(支持 \\n \\t \\r \\0 \\' \\\" \\\\)：${t.STRING().text}", span(u)
                    )
                    UseDecl(
                        path,
                        u.span,
                        alias = alias,
                        visibility = u.vis()?.visibility() ?: Visibility.Package,
                        annotations = useAnns,
                    )
                }
            }
        }

        this.constDecl() != null -> {
            val cd = this.constDecl()
            if (cd.VAR() != null) {
                return UnsupportedDecl(cd.qualifiedName().text, "顶层 var 暂不支持，请使用 val", span(cd))
            }
            val qn = cd.qualifiedName()
            pathPrefix(qn)?.let { prefix ->
                return UnsupportedDecl("<常量>", "常量声明名不能带 $prefix 前缀：${qn.text}", span(qn))
            }
            val qNames = pathSegments(qn)
            if (qNames.size > 2) {
                // val a.b.c = …:owner 必须是单个类型名(多于两段的路径此前静默丢弃中段)。
                return UnsupportedDecl(
                    "<静态成员>",
                    "静态成员的 owner 必须是单个类型名(本文件声明的 struct/mark):${qNames.joinToString(".")}",
                    span(cd),
                )
            }
            val isStatic = qNames.size > 1
            if (isStatic) {
                // val A.a = 1 / val B.b = 2：在 owner 类型上附加静态成员
                StaticValDecl(
                    owner = qNames.first(),
                    name = qNames.last(),
                    type = cd.type()?.build(),
                    value = freeExpr(cd.freeExpr()),
                    span(cd),
                    visibility = cd.vis()?.visibility() ?: Visibility.Package,
                    modifiers = annotations(annotationSequence(cd.annotations())),
                    isFfi = cd.FFI() != null,
                )
            } else {
                DefConstDecl(
                    qNames.single(),
                    cd.type()?.build(),
                    freeExpr(cd.freeExpr()),
                    span(cd),
                    visibility = cd.vis()?.visibility() ?: Visibility.Package,
                    modifiers = annotations(annotationSequence(cd.annotations())),
                    isFfi = cd.FFI() != null,
                )
            }
        }

        this.funDecl() != null -> this.funDecl()!!.buildFunDecl()
        this.contractDecl() != null -> this.contractDecl().build()
        this.structDecl() != null -> this.structDecl().build()
        this.variantTypeDecl() != null -> this.variantTypeDecl().build()
        this.enumTableDecl() != null -> this.enumTableDecl().build()
        this.markDecl() != null -> {
            val md = this.markDecl()
            MarkDecl(
                md.NAME().text,
                span(md),
                visibility = md.vis()?.visibility() ?: Visibility.Package,
                annotations = annotations(annotationSequence(md.annotations())),
            )
        }

        this.opaqueDecl() != null -> {
            val od = this.opaqueDecl()
            val extern = od.STRING()?.text?.let { raw ->
                unquote(raw) ?: return UnsupportedDecl(
                    od.NAME().text,
                    "opaque 的外部名含未知转义(支持 \\n \\t \\r \\0 \\' \\\")：$raw",
                    span(od),
                )
            }
            OpaqueDecl(
                od.NAME().text,
                span(od),
                // 外部名的形态(Java 类名)由 Check 核对;这里只解引号。
                externName = extern,
                visibility = od.vis()?.visibility() ?: Visibility.Package,
                annotations = annotations(annotationSequence(od.annotations())),
            )
        }

        else -> UnsupportedDecl("<unknown>", "未知声明", span(this))
    }

    /** 声明注解按 ARROW 分流:箭头前是声明前缀修饰,箭头后是返回位注解(逃逸标记)。 */
    private fun splitAnnotations(
        list: List<LumosParser.AnnotationContext>,
        arrow: Token?,
    ): Pair<List<Modifier>, List<Modifier>> {
        if (arrow == null) return annotations(list) to emptyList()
        val (before, after) = list.partition { it.start.tokenIndex < arrow.tokenIndex }
        return annotations(before) to annotations(after)
    }

    /** 调用实参:位置实参(表达式)或命名实参(name = expr → NamedArgExpr 包装)。 */
    private fun LumosParser.CallArgContext.build(): StandardExpr = if (this.NAME() != null) {
        NamedArgExpr(this.NAME().text, freeExpr(this.freeExpr()!!), span(this))
    } else {
        freeExpr(this.freeExpr()!!)
    }

    private fun annotationSequence(group: LumosParser.AnnotationsContext?): List<LumosParser.AnnotationContext> =
        listOfNotNull(group).flatMap { it.annotation() }.sortedBy { it.start.tokenIndex }

    private fun annotationSequence(groups: List<LumosParser.AnnotationsContext>): List<LumosParser.AnnotationContext> =
        groups.flatMap { it.annotation() }.sortedBy { it.start.tokenIndex }

    /** 同一注解列表内前后两条注解之间只有空白/注释/换行(没有可见 token)。 */
    private fun directlyAdjacent(
        prev: LumosParser.AnnotationContext,
        next: LumosParser.AnnotationContext,
    ): Boolean {
        val stream = tokens ?: return false
        val from = prev.stop.tokenIndex + 1
        val to = next.start.tokenIndex
        for (i in from until to) {
            val t = stream.get(i)
            if (t.channel == Token.HIDDEN_CHANNEL) continue
            if (t.type == LumosLexer.NL) continue
            return false
        }
        return true
    }

    private fun annotations(
        list: List<LumosParser.AnnotationContext>,
        detectEnvConsecutive: Boolean = true,
    ): List<Modifier> {
        var prev: LumosParser.AnnotationContext? = null
        var envRunMarked = false
        return list.map { a ->
            // 实参与调用实参同文法:值参(表达式,按序)在前、命名参在后;@env 的绑定([val|var] name: Type)单列。
            // COLON 标记 env 绑定,ASSIGN 标记命名实参,其余为位置表达式;种类核对在 Check。
            val values = a.annotationArg().filter { it.COLON() == null && it.ASSIGN() == null }
                .map { arg -> freeExpr(arg.freeExpr()!!) }
            val named = a.annotationArg().filter { it.ASSIGN() != null }.map { na ->
                NamedArgExpr(na.NAME().text, freeExpr(na.freeExpr()!!), span(na))
            }
            val isEnv = a.NAME().text == "env"
            val p = prev
            val adjacent = p != null && directlyAdjacent(p, a)
            val directEnv = detectEnvConsecutive && isEnv && p?.NAME()?.text == "env" && adjacent
            val markAdjacentEnv = directEnv && !envRunMarked
            if (!isEnv || !adjacent) envRunMarked = false
            if (markAdjacentEnv) envRunMarked = true
            prev = a
            Modifier(
                name = a.NAME().text,
                args = a.annotationArg().filter { it.COLON() != null }
                    .map { arg ->
                        val kind = when {
                            arg.VAL() != null -> BindKind.Val
                            arg.VAR() != null -> BindKind.Var
                            else -> BindKind.Var
                        }
                        EnvBind(arg.NAME().text, arg.type().build(), span(arg), kind)
                    },
                values = values,
                named = named,
                span = a.span,
                hasArgList = a.LPAREN() != null,
                adjacentEnv = markAdjacentEnv,
            )
        }
    }

    private fun fn(
        name: String,
        nameTok: Token,
        color: Color,
        visibility: Visibility = Visibility.Package,
        generics: LumosParser.GenericParamsContext?,
        params: LumosParser.ParamListContext?,
        ret: LumosParser.TypeContext?,
        body: LumosParser.FnBodyContext?,
        annotations: List<Modifier> = emptyList(),
        retAnnotations: List<Modifier> = emptyList(),
        isFfi: Boolean = false,
        /** 源码显式携带函数体;缺失时用空块占位,必需性由 Check 点名。 */
        hasBody: Boolean = true,
    ): Decl {
        if (generics != null && color == Color.Def) {
            return UnsupportedDecl(name, "def 不支持泛型(def 是编译期求值函数)", span(nameTok))
        }
        // 体可选(ffi 外部声明/@runtime 协议函数):缺失时用空块占位,
        // hasBody 区分"真无体"与显式空块,必需性由 Check 点名。
        val actualBody = body?.build() ?: Block(emptyList(), span(nameTok))
        // vararg 尾位:`...: T` 同型 / 裸 `...`(仅 ffi 合法,Check 拦截普通函数)。
        val variadic = when {
            params?.ELLIPSIS() == null -> VariadicSpec.None
            params.type() != null -> VariadicSpec.Typed(params.type()!!.build())
            else -> VariadicSpec.Bare
        }
        generics?.genericParam()?.forEach { gp ->
            gp.constraint()?.qualifiedName()?.forEach { qn ->
                pathPrefix(qn)?.let { prefix ->
                    return UnsupportedDecl(name, "类型约束名不能带 $prefix 前缀：${qn.text}", span(qn))
                }
            }
        }
        return FunDecl(
            visibility = visibility,
            color = color,
            name = name,
            params = params?.param()?.map { it.build() } ?: emptyList(),
            variadic = variadic,
            returnType = ret?.build(),
            body = actualBody,
            span = nameTok.span,
            annotations = annotations,
            retAnnotations = retAnnotations,
            genericParams = generics?.genericParam()?.map { it.NAME().text } ?: emptyList(),
            genericParamConstraints = generics?.genericParam()?.mapNotNull { gp ->
                gp.constraint()?.qualifiedName()?.map { pathDotted(it) }?.takeIf { it.isNotEmpty() }
                    ?.let { gp.NAME().text to it }
            }?.toMap() ?: emptyMap(),
            genericConstraintTypes = generics?.genericParam()?.mapNotNull { gp ->
                gp.constraint()?.qualifiedName()?.map { qn ->
                    NamedType(pathDotted(qn), emptyList(), span(qn))
                }?.takeIf { it.isNotEmpty() }?.let { gp.NAME().text to it }
            }?.toMap() ?: emptyMap(),
            isFfi = isFfi,
            hasBody = hasBody,
            // @runtime 无参 = 协议函数(直译纪律);带 %%path = 路径绑定的普通函数。
            isRuntime = !isFfi && annotations.any { it.name == "runtime" && it.values.isEmpty() },
            runtimePath = if (isFfi) null else annotations.firstOrNull { it.name == "runtime" }?.constPath,
            memLocal = !isFfi && annotations.any { it.name == "mem" && it.constString == "local" },
            memStack = !isFfi && annotations.any { it.name == "mem" && it.constString == "stack" },
            memRegion = !isFfi && annotations.any { it.name == "mem" && it.constString == "region" },
        )
    }

    /** vis → 可见性:`pub` 公开、`prv` 文件私有;什么都不写 = 包内可见(默认,没有关键字)。 */
    private fun LumosParser.VisContext?.visibility(): Visibility = when {
        this?.PUB() != null -> Visibility.Public
        this?.PRV() != null -> Visibility.Private
        else -> Visibility.Package
    }

    /** 契约声明:身份集合的命名视图;依赖双向写法原样保留(Check 归一为集合包含)。 */
    private fun LumosParser.ContractDeclContext.build(): Decl {
        val anns = annotations(annotationSequence(this.annotations()))
        // 默认行的第一个词必须是软关键字 default;写成别的普通名字(如 prefer)按文本不认,
        // 整份声明降级(硬关键字开头的行到不了这条规则,由语法层拒绝)。
        this.contractDefault().firstOrNull { it.NAME(0).text != "default" }?.let { bad ->
            return UnsupportedDecl(
                this.NAME().text,
                "契约内的默认行写作 default 名字 = 契约.函数(收到 \"${bad.NAME(0).text} ${bad.NAME(1).text} = …\")",
                span(bad),
            )
        }
        val dep = this.depClause()
        dep?.qualifiedName()?.forEach { qn ->
            pathPrefix(qn)?.let { prefix ->
                return UnsupportedDecl(this.NAME().text, "契约依赖路径暂不支持 $prefix 前缀：${qn.text}", span(qn))
            }
        }
        this.contractDefault().forEach { d ->
            pathPrefix(d.qualifiedName())?.let { prefix ->
                return UnsupportedDecl(
                    this.NAME().text,
                    "契约默认行路径暂不支持 $prefix 前缀：${d.qualifiedName().text}",
                    span(d.qualifiedName())
                )
            }
        }
        return ContractDecl(
            visibility = this.vis()?.visibility() ?: Visibility.Package,
            name = this.NAME().text,
            supersets = if (dep?.SUPSET() != null) dep.qualifiedName().map(::pathDotted) else emptyList(),
            subsets = if (dep?.SUBSET() != null) dep.qualifiedName().map(::pathDotted) else emptyList(),
            depTypes = dep?.qualifiedName()?.map { qn -> NamedType(pathDotted(qn), emptyList(), span(qn)) }
                ?: emptyList(),
            sigs = this.contractSig().map { sig ->
                ContractSig(
                    sig.NAME().text,
                    sig.paramList().param().map { it.build() },
                    sig.type()?.build(),
                    span(sig),
                )
            },
            defaults = this.contractDefault().map { d ->
                ContractDefault(d.NAME(1).text, pathSegments(d.qualifiedName()), span(d))
            },
            span = span(this),
            annotations = anns,
        )
    }

    private fun LumosParser.ParamContext.build(): Param {
        val names = this.NAME()
        val prefixName = when {
            names.size == 2 -> names[0].text
            this.VAL() != null -> "val"
            this.VAR() != null -> "var"
            else -> null
        }
        val paramName = names.last().text
        val (kind, explicitVal) = when (prefixName) {
            "inout" -> BindKind.Inout to false
            "var" -> BindKind.Var to false
            "val" -> BindKind.Val to true
            "ro", "wo" -> BindKind.Val to false
            else -> BindKind.Val to false // 未知前缀：当作 val，Check 阶段报错
        }
        return Param(
            kind, paramName, this.type().build(), span(this),
            annotations = annotations(this.annotation()),
            explicitVal = explicitVal,
            paramPrefix = prefixName,
        )
    }

    private fun LumosParser.StructDeclContext.build(): Decl {
        // 注解可位于 vis、identity/ffi 与 struct 两侧;按源码位置而非文法分组保序合并。
        val anns = annotations(annotationSequence(this.annotations()))
        if (this.FFI() != null) {
            if (this.genericParams() != null) {
                return UnsupportedDecl(this.NAME().text, "ffi struct 不支持泛型参数", span(this))
            }
            return FfiStructDecl(
                visibility = this.vis()?.visibility() ?: Visibility.Package,
                name = this.NAME().text,
                fields = this.field().map { FieldDecl(it.NAME().text, it.type().build(), span(it)) },
                span = span(this),
                annotations = anns,
            )
        }
        this.genericParams()?.genericParam()?.forEach { gp ->
            gp.constraint()?.qualifiedName()?.forEach { qn ->
                pathPrefix(qn)?.let { prefix ->
                    return UnsupportedDecl(this.NAME().text, "类型约束名不能带 $prefix 前缀：${qn.text}", span(qn))
                }
            }
        }
        return StructDecl(
            visibility = this.vis()?.visibility() ?: Visibility.Package,
            identity = this.IDENTITY() != null,
            genericParams = this.genericParams()?.genericParam()?.map { it.NAME().text } ?: emptyList(),
            genericParamConstraints = this.genericParams()?.genericParam()?.mapNotNull { gp ->
                gp.constraint()?.qualifiedName()?.map(::pathDotted)?.takeIf { it.isNotEmpty() }
                    ?.let { gp.NAME().text to it }
            }?.toMap() ?: emptyMap(),
            name = this.NAME().text,
            fields = this.field().map { FieldDecl(it.NAME().text, it.type().build(), span(it)) },
            span = span(this),
            annotations = anns,
        )
    }

    private fun LumosParser.VariantTypeDeclContext.build(): Decl {
        val anns = annotations(annotationSequence(this.annotations()))
        if (this.genericParams() != null) {
            return UnsupportedDecl(this.NAME().text, "泛型第一版未实现", span(this))
        }
        return VariantTypeDecl(
            visibility = this.vis()?.visibility() ?: Visibility.Package,
            name = this.NAME().text,
            variants = this.variant().map {
                VariantDecl(it.NAME().text, it.type()?.build(), span(it))
            },
            span = span(this),
            annotations = anns,
        )
    }

    private fun LumosParser.EnumTableDeclContext.build(): Decl {
        val anns = annotations(annotationSequence(this.annotations()))
        val header = this.tableHeader().firstOrNull() ?: run {
            return UnsupportedDecl(this.NAME().text, "enum 缺少表头", span(this))
        }
        if (this.tableHeader().size > 1) {
            return UnsupportedDecl(this.NAME().text, "enum 只能有一个表头", span(this.tableHeader()[1]))
        }
        if (header.nameHeaderCol().NAME().text != "name") {
            return UnsupportedDecl(this.NAME().text, "表头第一列必须是 name: enum", span(this))
        }
        val badAttr = header.tableCol().flatMap { col -> col.NAME().drop(2).map { col to it } }
            .firstOrNull { it.second.text !in TABLE_ATTRS }
        if (badAttr != null) {
            return UnsupportedDecl(this.NAME().text, "未知列标注 ${badAttr.second.text}", span(badAttr.second.symbol))
        }
        return EnumDecl(
            visibility = this.vis()?.visibility() ?: Visibility.Package,
            name = this.NAME().text,
            columns = header.tableCol().map { col ->
                val attrs = col.NAME().drop(2)
                TableColumnDecl(
                    name = col.NAME(0).text,
                    type = NamedType(col.NAME(1).text, emptyList(), span(col.NAME(1).symbol)),
                    repeatable = attrs.any { it.text == "repeatable" },
                    index = attrs.any { it.text == "index" },
                    span = span(col),
                )
            },
            rows = this.tableRow().map { row ->
                TableRowDecl(
                    name = row.NAME().text,
                    values = row.freeExpr().map { freeExpr(it) },
                    span = span(row),
                )
            },
            span = span(this),
            annotations = anns,
        )
    }

    /** 块里的语句逐条构建:DSL 处理器为某条语句里面的词产出的语句插在这条语句之前(见 DslHost)。 */
    private fun buildStmts(ctxs: List<LumosParser.StmtContext>): List<Stmt> {
        val out = mutableListOf<Stmt>()
        for (c in ctxs) {
            val (before, stmt) = dsl.statement { c.build() }
            out += before
            out += stmt
        }
        return out
    }

    /** 块体里的语句(首句 + 后续语句 moreStmts),按书写顺序。 */
    private fun LumosParser.BraceBodyContext?.build(): List<LumosParser.StmtContext> =
        listOfNotNull(this?.stmt()) + (this?.moreStmts()?.stmt() ?: emptyList())

    /** 统一绑定块(块位):stmt 序列原样,参数哨兵与箭头标记透传(Check 裁决:
     *  块位 params 必须为空,空参数哨兵是冗余箭头 lint)。 */
    private fun LumosParser.BraceBlockContext.build(): Block = Block(
        buildStmts(this.braceBody()?.build() ?: emptyList()),
        span(this),
        params = this.lambdaParams()?.lambdaParam()?.map { it.build() } ?: emptyList(),
        hasArrow = this.ARROW() != null,
    )

    /** 函数体:块原样;`= expr` 严格展开为 { return expr }(糖在此消化,下游零改动)。 */
    private fun LumosParser.FnBodyContext.build(): Block = if (this.braceBlock() != null) this.braceBlock()!!.build()
    else Block(listOf(ExprStmt(ReturnExpr(freeExpr(this.freeExpr()), span(this)), span(this))), span(this))

    /** 函数族声明的构建(顶层与语句块里的嵌套函数共用)。 */
    private fun LumosParser.FunDeclContext.buildFunDecl(): Decl {
        // 函数族统一声明(def/fun/act 按关键字定颜色,ffi 按前缀定 isFfi);
        // 体可选性(hasBody)与实现位名合法性由 Check 裁决。
        val fdc = this
        val fqn = fdc.qualifiedName()
        pathPrefix(fqn)?.let { prefix ->
            return UnsupportedDecl("<函数>", "函数声明名不能带 $prefix 前缀：${fqn.text}", span(fqn))
        }
        val color = when {
            fdc.DEF() != null -> Color.Def
            fdc.ACT() != null -> Color.Act
            else -> Color.Fun
        }
        val funAnnotations =
            (annotationSequence(fdc.annotations()) + fdc.annotation()).sortedBy { it.start.tokenIndex }
        val (prefix, retAnn) = splitAnnotations(funAnnotations, fdc.ARROW()?.symbol)
        return fn(
            pathDotted(fqn),
            fqn.NAME(0).symbol,
            color,
            fdc.vis()?.visibility() ?: Visibility.Package,
            fdc.genericParams(),
            fdc.paramList(),
            fdc.type(),
            fdc.fnBody(),
            prefix,
            retAnnotations = retAnn,
            isFfi = fdc.FFI() != null,
            hasBody = fdc.fnBody() != null,
        )
    }

    private fun LumosParser.StmtContext.build(): Stmt = when {
        this.funDecl() != null -> DeclStmt(this.funDecl()!!.buildFunDecl(), span(this))
        this.bindStmt() != null -> this.bindStmt()!!.build()
        this.assignStmt() != null -> {
            val lvs = this.assignStmt().lvalue()
            if (lvs.any { it.buildHasRootPrefixedTarget() }) {
                return UnsupportedStmt("赋值目标不支持 %% 或 :: 根路径", span(this))
            }
            val value = freeExpr(this.assignStmt().freeExpr())
            if (lvs.size > 1) {
                // 并行赋值:(a, b) = e / (a, b) op= e;复合形态复用统一的读-改-写展开。
                AssignStmt(
                    TupleLValue(lvs.map { it.buildLvalue() }, span(this)),
                    value,
                    span(this),
                    this.assignStmt().assignOp().buildCompoundOp(),
                    this.assignStmt().assignOp().buildSplitCompoundOp(),
                )
            } else {
                AssignStmt(
                    lvs[0].buildLvalue(),
                    value,
                    span(this),
                    this.assignStmt().assignOp().buildCompoundOp(),
                    this.assignStmt().assignOp().buildSplitCompoundOp(),
                )
            }
        }

        this.assertStmt() != null -> AssertStmt(freeExpr(this.assertStmt()!!.freeExpr()), span(this))
        this.freeExpr() != null -> ExprStmt(freeExpr(this.freeExpr()), span(this))
        else -> UnsupportedStmt("未知语句", span(this))
    }

    private fun LumosParser.BindStmtContext.build(): BindStmt {
        val kind = when {
            this.VAL() != null -> BindKind.Val
            else -> BindKind.Var
        }
        val bp = this.bindPattern()
        // 元组解构:名字位占位(内部名不可书写),位模式(名字/通配/嵌套)走 names。
        if (bp.LPAREN() != null) {
            val sp = span(this)
            return BindStmt(
                kind, "<tup@${sp}>",
                this.type()?.build(), freeExpr(this.freeExpr()), sp,
                names = bp.bindPattern().map { it.build() },
            )
        }
        return BindStmt(kind, bp.NAME().text, this.type()?.build(), freeExpr(this.freeExpr()), span(this))
    }

    /** 解构位 → 模式:名字("_" = 通配)或嵌套元组。 */
    private fun LumosParser.BindPatternContext.build(): Pattern {
        if (this.NAME() != null) {
            val name = this.NAME().text
            return if (name == "_") Pattern.Wildcard(span(this)) else Pattern.Name(name, null, span(this))
        }
        return Pattern.Tuple(this.bindPattern().map { it.build() }, span(this))
    }

    /** 复合赋值的二元运算符与 = 是否被空白或注释拆开(单纯 `=` 不检查)。 */
    private fun LumosParser.AssignOpContext?.buildSplitCompoundOp(): Boolean {
        if (this == null) return false
        if (this.start.type == LumosLexer.ASSIGN) return false
        val assign = this.ASSIGN().symbol
        return this.start.stopIndex + 1 != assign.startIndex
    }

    /** 复合赋值 → 二元算子(普通赋值为 null):assignOp 是「二元运算符 token
     *  紧邻 ASSIGN」的组合识别(语法糖——复合赋值正名为读-改-写的书写形态)。
     *  判别以运算符 token 的存在为准——组合形态同样含 ASSIGN,不能用它排除。 */
    private fun LumosParser.AssignOpContext?.buildCompoundOp(): BinOp? = this?.binOp().build()

    @JvmName("buildQ")
    private fun LumosParser.BinOpContext?.build(): BinOp? = this?.build()
    private fun LumosParser.BinOpContext.build(): BinOp = when {
        this.STAR() != null -> BinOp.Mul
        this.SLASH() != null -> BinOp.Div
        this.PERCENT() != null -> BinOp.Mod
        this.PLUS() != null -> BinOp.Add
        this.MINUS() != null -> BinOp.Sub
        this.SHL() != null -> BinOp.Shl
        this.SHR() != null -> BinOp.Shr
        this.ROL() != null -> BinOp.Rol
        this.ROR() != null -> BinOp.Ror
        this.LT() != null -> BinOp.Lt
        this.GT() != null -> BinOp.Gt
        this.LE() != null -> BinOp.Le
        this.GE() != null -> BinOp.Ge
        this.EQ() != null -> BinOp.Eq
        this.NE() != null -> BinOp.Ne
        this.AMP() != null -> BinOp.BitAnd
        this.CARET() != null -> BinOp.BitXor
        this.PIPE() != null -> BinOp.BitOr
        this.ANDAND() != null -> BinOp.BoolAnd
        this.OROR() != null -> BinOp.BoolOr
        this.SELECT() != null -> BinOp.Select
        else -> throw IllegalStateException()
    }

    private fun LumosParser.LvalueContext.buildHasRootPrefixedTarget(): Boolean {
        val qn = this.qualifiedName()
        if (qn != null && pathPrefix(qn) != null) return true
        return this.lvalue()?.buildHasRootPrefixedTarget() == true
    }

    private fun LumosParser.LvalueContext.buildQualifiedLValue(): LValue {
        val names = this.qualifiedName().NAME()
        var acc: LValue = NameLValue(names[0].text, span(this))
        for (name in names.drop(1)) acc = FieldLValue(acc, name.text, span(this))
        return acc
    }

    private fun LumosParser.LvalueContext.buildQualifiedLValueExpr(): StandardExpr {
        val names = this.qualifiedName().NAME()
        var acc: StandardExpr = NameExpr(names[0].text, span(this))
        for (name in names.drop(1)) acc = FieldExpr(acc, name.text, span(this))
        return acc
    }

    private fun LumosParser.LvalueContext.buildLvalue(): LValue = when {
        this.qualifiedName() != null && this.lvalue() == null -> this.buildQualifiedLValue()
        this.lvalue() != null && this.NAME() != null -> FieldLValue(this.lvalue()!!.buildLvalue(), this.NAME().text, span(this))
        this.lvalue() != null && this.freeExpr().isNotEmpty() -> this.freeExpr()
            .fold(this.lvalue()!!.buildLvalue()) { base, index ->
                IndexLValue(base, freeExpr(index), span(this))
            }
        // x[] = e:身份盒写穿(接收者按名字/字段链接回表达式)。
        this.lvalue() != null -> DerefLValue(this.lvalue()!!.buildLvalueExpr(), span(this))
        else -> NameLValue("<invalid>", span(this))
    }

    /** 写穿接收者的表达式回构:名字/字段链/解引用(n[][] 的内层 n[])。 */
    private fun LumosParser.LvalueContext.buildLvalueExpr(): StandardExpr = when {
        this.qualifiedName() != null && this.lvalue() == null -> this.buildQualifiedLValueExpr()
        this.lvalue() != null && this.NAME() != null -> FieldExpr(
            this.lvalue()!!.buildLvalueExpr(),
            this.NAME().text,
            span(this),
        )

        this.lvalue() != null -> DerefExpr(this.lvalue()!!.buildLvalueExpr(), span(this))
        else -> UnsupportedExpr("该写穿接收者形态第一版未支持", span(this))
    }

    private fun LumosParser.TypeContext.build(): TypeAst {
        val left = this.typePrimary(0).build()
        if (this.OR() != null) return OrType(left, this.typePrimary(1).build(), span(this))
        return left
    }

    private fun LumosParser.TypePrimaryContext.build(): TypeAst {
        // 联合 (A | B | C):只有这一备选含 PIPE,先于其余按位置判定的备选。
        // (本备选让 typePrimary()/PIPE() 的访问器成为列表形态——下面的单成员备选一律用下标取。)
        if (this.PIPE().isNotEmpty()) return UnionType(this.typePrimary().map { it.build() }, span(this))
        if (this.AMP() != null) return PtrType(this.typePrimary(0)!!.build(), span(this))
        if (this.STAR() != null) return AddrType(this.typePrimary(0)!!.build(), span(this))
        if (this.funType() != null) return this.funType()!!.build()
        if (this.tupleType() != null) {
            val ttc = this.tupleType()
            val types = ttc.type().map { it.build() }
            val names = ttc.NAME().map { it.text }
            // 拒绝混合写法(部分匿名部分命名)
            if (names.isNotEmpty() && names.size != types.size) {
                throw IllegalArgumentException("元组类型不能混合匿名与命名字段:请统一使用 (T1, T2, ...) 或 (x: T1, y: T2, ...)")
            }
            val fields = types.mapIndexed { i, t ->
                val label = if (i < names.size) names[i] else null
                TupleTypeField(label, t)
            }
            return TupleType(fields, span(this))
        }
        if (this.MUT() != null) return MutType(this.type(0).build(), span(this))
        if (this.qualifiedName() != null) {
            val qn = this.qualifiedName()
            val args = this.type().map { it.build() }
            if (qn.CC() != null) {
                return GlobalPathType(pathSegments(qn), span(qn.CC().symbol), args)
            }
            if (qn.PP() != null) {
                return BuiltinPathType(pathSegments(qn), span(qn.PP().symbol), args)
            }
            val dotted = pathDotted(qn)
            // 点接名:alias.Point 的模块限定(单段名与既有行为一致)。
            return NamedType(dotted, args, span(this))
        }
        val sizeCtxs = this.freeExpr()
        if (sizeCtxs.isNotEmpty()) {
            var inner = this.type(0).build()
            // [T, N, M] ≡ [[T, M], N]:尺寸从右向左包裹,访问顺序仍是 x[n][m]。
            for (sizeCtx in sizeCtxs.asReversed()) {
                inner = ArrayType(freeExpr(sizeCtx), inner, span(this), sizeCtx.text, fromMultiDim = sizeCtxs.size > 1)
            }
            return inner
        }
        if (this.type() != null && this.type().size == 1 && this.getChild(0).text == "(") {
            return ParenType(this.type(0).build(), span(this))
        }
        val inner = this.type(0).build()
        return SliceType(inner, span(this))
    }

    private fun LumosParser.FunTypeContext.build(): TypeAst {
        val color = when {
            this.DEF() != null -> Color.Def
            this.ACT() != null -> Color.Act
            else -> Color.Fun
        }
        val retCtx = this.ret
        val allTypes = this.type()
        val paramCtxs = if (retCtx != null) allTypes.dropLast(1) else allTypes
        val params = paramCtxs.map { it.build() }
        val ret = retCtx?.build()
        // funType 的 annotations? 在关键字前,合并为 Modifiers。
        val funAnns = annotations(annotationSequence(this.annotations()))
        return FunType(color, params, ret, span(this), annotations = funAnns)
    }

    /** 自由表达式(非头部的一切位置):or-catch 链,右端绑定隐式的 e。 */
    private fun freeExpr(ctx: ParserRuleContext): StandardExpr = catchChain(ctx)

    /** 控制结构头部的表达式(if/while/for/match/pin/with 的条件位):同样是 or-catch 链,链里没有尾随 lambda。 */
    private fun headExpr(ctx: ParserRuleContext): StandardExpr = catchChain(ctx)

    /**
     * `binary (OR binary)*`:一条处理链(列表,没有结合律):首项是链首,其后每项是依序的一环;括号是
     * 显式分组的子链。Check.orChain 沿链从左到右推进,带着「剩余错误类型」一个状态:兜底值与完全
     * 处理的块让链收束,过滤块与返回 T or E' 的表达式把未处理的错误继续向右传。环的表达式绑定到前面
     * 的 or(花括号块是错误值的作用域,不是裸块)。头部链与自由链同形,只是规则族不同——生成的上下文
     * 类不相干,这里按 ParserRuleContext 处理。
     */
    private fun catchChain(ctx: ParserRuleContext): StandardExpr {
        var head: StandardExpr? = null
        var pendingOr: Span? = null
        val links = ArrayList<OrLink>()
        for (child in ctx.children) {
            when (child) {
                is TerminalNode -> if (child.symbol.type == LumosLexer.OR) pendingOr = span(child.symbol)
                is ParserRuleContext -> {
                    val operand = binary(child)
                    val orSpan = pendingOr
                    if (orSpan == null) {
                        head = operand
                    } else {
                        links += OrLink(bindBareBlock(operand), orSpan)
                        pendingOr = null
                    }
                }

                else -> Unit
            }
        }
        val first = head ?: return UnsupportedExpr("空表达式", span(ctx))
        return if (links.isEmpty()) first else OrChain(first, links, span(ctx))
    }

    /** 绑定结构的花括号豁免:or 的环(错误值的作用域)与 match 臂结果块绑定到前面的语法结构,
     *  不是裸块——bare 降级;分组/包装隔层的仍算裸块。 */
    private fun bindBareBlock(e: StandardExpr): StandardExpr =
        if (e is BlockExpr && e.bare) BlockExpr(e.block, e.span) else e

    /**
     * 压平的二元链 `操作数 (binOp 操作数)*`:按 `BinOp` 内建的优先级与结合律折叠。
     * 文法里不写优先级阶梯(阶梯写法下头部链要把每一层各拷贝一份),层次在这里恢复:
     * 遇到新的运算符时,栈里那些优先级不低于它的运算先结合——它们右侧的操作数不会再被抢走。
     * 右结合运算符在优先级相等时不折叠,让右侧操作数先与当前运算符结合。
     */
    private fun binary(ctx: ParserRuleContext): StandardExpr {
        val ops = ctx.children.filterIsInstance<LumosParser.BinOpContext>()
        val operands = ctx.children.filterIsInstance<ParserRuleContext>().filter { it !is LumosParser.BinOpContext }
        val values = ArrayDeque<StandardExpr>()
        val pendingOps = ArrayDeque<BinOp>()
        val pendingSpans = ArrayDeque<Span>()
        values.addLast(unary(operands[0]))
        fun fold() {
            val right = values.removeLast()
            val left = values.removeLast()
            val op = pendingOps.removeLast()
            val sp = pendingSpans.removeLast()
            values.addLast(BinaryExpr(op, left, right, sp))
        }
        /** 栈顶运算符是否应先于当前运算符结合(按结合律裁决)。 */
        fun shouldFold(pending: BinOp, current: BinOp): Boolean {
            return when (pending.associativity) {
                Associativity.Left -> pending.precedence >= current.precedence
                Associativity.Right -> pending.precedence > current.precedence
                // Chain / None:链式或未声明结合律,按左结合保守处理。
                else -> pending.precedence >= current.precedence
            }
        }
        ops.zip(operands.drop(1)).forEach { (opCtx, operand) ->
            val op = opCtx.build()
            val sp = opCtx.start.span
            while (pendingOps.isNotEmpty() && shouldFold(pendingOps.last(), op)) {
                fold()
            }
            pendingOps.addLast(op)
            pendingSpans.addLast(sp)
            values.addLast(unary(operand))
        }
        while (pendingOps.isNotEmpty()) fold()
        return values.last()
    }

    /** 一元前缀(`!` 逻辑非/按位非 / `&` 函数地址 / `-` 取负)——比一切二元运算符结合得紧。 */
    private fun unary(ctx: ParserRuleContext): StandardExpr {
        val first = ctx.getChild(0)
        // 没有前缀运算符:唯一的孩子是后缀链(primary 加若干后缀)。
        if (first !is TerminalNode) {
            val chain = first as ParserRuleContext
            return postfix(chain.getChild(0) as ParserRuleContext, chain.children.drop(1))
        }
        val inner = unary(ctx.getChild(1) as ParserRuleContext)
        return when (first.text) {
            "!" -> NotExpr(inner, span(ctx))
            "&" -> FnAddrExpr(inner, span(ctx))
            else -> UnaryMinus(inner, span(ctx))
        }
    }

    /** 后缀链 `primary (postfixOp | lambdaSuffix)*`:自左向右逐个施加。 */
    private fun postfix(ctx: ParserRuleContext, suffixes: List<ParseTree>): StandardExpr {
        var acc = primary(ctx)
        for (suffix in suffixes) {
            acc = when (val op = suffix as ParserRuleContext) {
                // 尾随 lambda:并入调用实参表末尾(先判 lambda——label 的 NAME 会误中下方
                // 按 op.NAME() 的分支)。
                is LumosParser.LambdaSuffixContext -> attachLambda(
                    acc,
                    op.braceBlock().buildLambdaExpr(op.label()?.NAME()?.text, annotations(op.annotation())),
                    op,
                )

                is LumosParser.PostfixOpContext -> when {
                    op.NAME() != null -> FieldExpr(acc, op.NAME().text, span(op), span(op.NAME().symbol))
                    op.argList() != null -> CallExpr(acc, op.argList().callArg().map { it.build() }, span(op))
                    op.freeExpr().isNotEmpty() -> op.freeExpr().fold(acc) { base, index ->
                        IndexExpr(base, freeExpr(index), span(op))
                    }
                    // as Result:failable 调用结果提升为可存储的 Result 聚合
                    // (类型形态转换;与 wrap 旧关键字同语义,IR 层零操作)。
                    op.type() != null && op.start.type == LumosLexer.AS && op.type().build().let { it is NamedType && it.name == "Result" && it.args.isEmpty() } -> WrapExpr(
                        acc, span(op)
                    )

                    op.type() != null -> CastExpr(
                        acc,
                        op.type().build(),
                        when (op.start.type) {
                            LumosLexer.ASQ -> CastOp.AsQ
                            LumosLexer.TO -> CastOp.To
                            LumosLexer.BITCAST -> CastOp.Bitcast
                            else -> CastOp.As
                        },
                        span(op),
                    )

                    op.LBRACK() != null && op.RBRACK() != null && op.freeExpr().isEmpty() -> DerefExpr(acc, span(op))
                    else -> acc
                }

                else -> acc
            }
        }
        return acc
    }

    /** 尾随 lambda 挂到它前面的调用上:`f(x) { ... }` 追加为末位实参;没有调用前缀时
     *  (`f { ... }`、`xs[i] { ... }`)合成零参调用。 */
    private fun attachLambda(callee: StandardExpr, lambda: StandardExpr, at: ParserRuleContext): StandardExpr =
        if (callee is CallExpr) callee.also { it.args += lambda } else CallExpr(
            callee, listOf(lambda), span(at)
        )

    /** 表达式链的最底层:普通原子、if 或裸花括号块。 */
    private fun primary(ctx: ParserRuleContext): StandardExpr = when (ctx) {
        is LumosParser.PrimaryContext -> when {
            ctx.primaryAtom() != null -> ctx.primaryAtom().build()
            ctx.ifExpr() != null -> ctx.ifExpr().build()
            ctx.pinExpr() != null -> ctx.pinExpr()!!.build()
            ctx.withExpr() != null -> ctx.withExpr()!!.build()
            // 裸块(不绑定任何语法结构):Check 点名拒绝——立即求值块走 run { -> ... }。
            ctx.braceBlock() != null -> BlockExpr(ctx.braceBlock()!!.build(), span(ctx), bare = true)
            else -> UnsupportedExpr("未知表达式", span(ctx))
        }

        else -> UnsupportedExpr("未知表达式", span(ctx))
    }

    /** `pinExpr` 构建:`pin x { ... }` / `pin x = expr { ... }`;值取块体最后一条表达式语句。 */
    private fun LumosParser.PinExprContext.build(): StandardExpr {
        val name = this.NAME().text
        val body = this.braceBlock()!!.build()
        val value = this.headExpr()?.let { headExpr(it) }
        return PinExpr(name, body, span(this), tailExpr = lastExprOf(body), value = value)
    }

    /** `withExpr` 构建:`with <expr> { ... }` env 遮蔽;值取块体最后一条表达式语句。 */
    private fun LumosParser.WithExprContext.build(): StandardExpr {
        val body = this.braceBlock()!!.build()
        return WithEnvExpr(headExpr(this.headExpr()), body, span(this), tailExpr = lastExprOf(body))
    }

    /** 块末尾若为表达式语句则取其值(块值语义),否则 null(定型为 Unit)。 */
    private fun lastExprOf(block: Block): StandardExpr? =
        block.stmts.lastOrNull()?.takeIf { it is ExprStmt }?.let { (it as ExprStmt).expr }

    private fun LumosParser.LiteralContext.build(): StandardExpr = when {
        this.NUM() != null -> numLit(this.NUM().text, span(this))
        this.STRING() != null -> stringLit(this.STRING().text, span(this))
        this.MSTRING() != null -> multiStringLit(this.MSTRING().symbol)
        this.DSTRING() != null -> dslWordLit(this.DSTRING().symbol)
        this.CHAR() != null -> CharLit(CharLiterals.parseDirect(this.CHAR().text), span(this))
        this.CHAR_CODE() != null -> when (val c = CharLiterals.parseCode(this.CHAR_CODE().text)) {
            is ParsedNumber.Ok -> CharLit(c.value, span(this))
            is ParsedNumber.Invalid -> UnsupportedExpr(c.reason, span(this))
        }

        else -> UnsupportedExpr("未知字面量", span(this))
    }

    /** primary 的其余备选(字面量/名字/括号/构造/控制流表达式;不含 if 与裸花括号块)。 */
    private fun LumosParser.PrimaryAtomContext.build(): StandardExpr = when {
        this.tupleExpr() != null -> {
            val tec = this.tupleExpr()
            val exprs = tec.freeExpr().map { freeExpr(it) }
            val names = tec.NAME().map { it.text }
            // 拒绝混合写法(部分匿名部分命名)
            if (names.isNotEmpty() && names.size != exprs.size) {
                return UnsupportedExpr(
                    "元组构造不能混合匿名与命名字段:请统一使用 (e1, e2, ...) 或 (x: e1, y: e2, ...)", span(this)
                )
            }
            val fields = exprs.mapIndexed { i, e ->
                val label = if (i < names.size) names[i] else null
                TupleFieldExpr(label, e)
            }
            TupleExpr(null, fields, span(this))
        }

        this.MUT() != null -> MutNewExpr(freeExpr(this.freeExpr()), span(this))

        this.literal() != null -> this.literal().build()
        // true/false 软关键字化(TRUE/FALSE 专词退役):表达式位走名字解析
        // (内建常量,预导入别名 true/false = %%logic.true/false,用户可 shadow)。
        // #[ 只构造数组(有序列表);Map 字面量走裸 #{...} 门面。
        this.arrayLit() != null -> ArrayLit(
            this.arrayLit().type()?.build(),
            this.arrayLit().freeExpr().map { freeExpr(it) },
            span(this),
        )

        this.matchExpr() != null -> this.matchExpr().build()
        // 控制流单形态:语句位经 ExprStmt 包装(循环 Void,值位门控收口)。
        this.whileExpr() != null -> WhileExpr(
            headExpr(this.whileExpr().headExpr()),
            this.whileExpr().braceBlock()!!.build(),
            this.whileExpr().label()?.NAME()?.text,
            this.whileExpr().invariantExpr()?.freeExpr()?.let { freeExpr(it) },
            span(this),
        )

        this.forExpr() != null -> ForExpr(
            this.forExpr().NAME().text,
            headExpr(this.forExpr().headExpr(0)),
            this.forExpr().headExpr(1)?.let { headExpr(it) },
            this.forExpr().braceBlock()!!.build(),
            this.forExpr().label()?.NAME()?.text,
            span(this),
        )
        // 终结表达式(五关键字统一规则):按关键字分派为五个 AST 节点,产出
        // VoidNever——语句位经 ExprStmt 包装(检查在 CheckStmt 特判豁免点名),
        // 表达式中间直接消费点名。
        this.terminalExpr() != null -> {
            val t = this.terminalExpr()
            val label = t.NAME()?.text
            val value = t.freeExpr()
            when {
                t.FAIL() != null -> FailExpr(value?.let { freeExpr(it) }, span(this), label)
                t.RETURN() != null -> ReturnExpr(value?.let { freeExpr(it) }, span(this), label)
                t.LEAVE() != null -> LeaveExpr(value?.let { freeExpr(it) }, span(this), label)
                // break/continue 不携带值:值位语法从宽开放(统一关键字形态),
                // 带值经 UnsupportedExpr 点名(Check 对该节点有既有通道)。
                t.BREAK() != null -> if (value == null) BreakExpr(label, span(this))
                else UnsupportedExpr("break 不携带值(循环终止不产出)", span(this))

                else -> if (value == null) ContinueExpr(label, span(this))
                else UnsupportedExpr("continue 不携带值(进入下一次迭代不产出)", span(this))
            }
        }

        this.LSHARPLBRACE() != null && this.qualifiedName() != null -> {
            val qn = this.qualifiedName()
            if (qn.PP() != null) {
                UnsupportedExpr("内建路径 ${qn.text} 不能作为结构体构造", span(this))
            } else {
                // 构造形态:qualifiedName[...]#{...}(CC 前缀剥离后由 Check 按清单根路径解析)。
                NewExpr(
                    pathDotted(qn),
                    this.fieldInit().map { it.NAME().text to freeExpr(it.freeExpr()) },
                    span(this),
                    typeArgs = this.type().map { it.build() },
                )
            }
        }
        // Map 字面量(键值映射门面):裸 #{k: v, ...},空表 #{}。
        this.LSHARPLBRACE() != null -> MapLit(
            this.mapEntry().map { me -> freeExpr(me.freeExpr(0)) to freeExpr(me.freeExpr(1)) },
            span(this),
        )

        this.freeExpr() != null -> GroupExpr(freeExpr(this.freeExpr()), span(this))
        // 统一路径分派：:: → GlobalPathExpr，%% → BuiltinPathExpr，无前缀 → NameExpr / FieldExpr 链。
        this.qualifiedName() != null -> {
            val qn = this.qualifiedName()
            when {
                qn.CC() != null -> GlobalPathExpr(pathSegments(qn), span(qn.CC().symbol))
                qn.PP() != null -> BuiltinPathExpr(pathSegments(qn), span(qn.PP().symbol))
                else -> {
                    val toks = qn.NAME()
                    toks.drop(1).fold(NameExpr(toks[0].text, span(toks[0].symbol)) as StandardExpr) { acc, t ->
                        FieldExpr(acc, t.text, span(this), span(t.symbol))
                    }
                }
            }
        }

        this.text == "()" -> BlockExpr(Block(emptyList(), span(this)), span(this))
        else -> UnsupportedExpr("未知表达式", span(this))
    }

    /** 统一绑定块(lambda 位):参数哨兵即 lambda 参数;braceBody 的 stmt* 贪婪
     *  吞掉末尾表达式——与块值语义一致,把最后一个 ExprStmt 还原为尾表达式;
     *  跳转表达式(return/leave/break/continue)除外——它们是语句,留在语句位
     *  走语句解包(块尾跳转的 Core 形态是 CoreExitStmt 等语句节点)。 */
    private fun LumosParser.BraceBlockContext.buildLambdaExpr(
        label: String?,
        annotations: List<Modifier> = emptyList(),
    ): StandardExpr {
        val params = this.lambdaParams()?.lambdaParam()?.map { it.build() } ?: emptyList()
        val parsedStmts = buildStmts(this.braceBody()?.build() ?: emptyList())
        val last = parsedStmts.lastOrNull() as? ExprStmt
        val tailExpr =
            last?.expr?.takeUnless { it is ReturnExpr || it is LeaveExpr || it is BreakExpr || it is ContinueExpr }
        val bodyStmts = if (tailExpr != null) parsedStmts.dropLast(1) else parsedStmts
        return LambdaExpr(
            params, Block(bodyStmts, span(this)), tailExpr, span(this),
            label = label, annotations = annotations,
            hasArrow = this.ARROW() != null,
        )
    }

    private fun LumosParser.LambdaParamContext.build(): Pair<String, TypeAst?> {
        return this.NAME().text to this.type()?.build()
    }

    private fun LumosParser.IfExprContext.build(): IfExpr {
        val tail = this.ifTail()
        val thenBranch = tail.ifBranch()
        val thenBlock = thenBranch.braceBlock()?.build() ?: expressionBlock(freeExpr(thenBranch.freeExpr()))
        val elseBlock = tail.elseBranch()?.let { branch ->
            branch.braceBlock()?.build() ?: expressionBlock(freeExpr(branch.freeExpr()))
        }
        return IfExpr(headExpr(this.headExpr()), thenBlock, elseBlock, span(this))
    }

    /** 简写臂与花括号臂统一成 Block;`else if` 只是 expressionBlock 中嵌套另一个 IfExpr。 */
    private fun expressionBlock(expr: StandardExpr): Block = Block(listOf(ExprStmt(expr, expr.span)), expr.span)

    private fun LumosParser.MatchExprContext.build(): StandardExpr = MatchExpr(
        headExpr(this.headExpr()),
        this.matchArm().map { arm ->
            val alts = arm.pattern().map { it.build() }
            val p = if (alts.size == 1) alts[0] else Pattern.Or(alts, span(arm))
            // freeExpr(0) = 守卫(若有 IF),末位 = 臂值。
            val exprs = arm.freeExpr()
            MatchArm(
                p,
                bindBareBlock(freeExpr(exprs.last())),
                span(arm),
                if (exprs.size > 1) freeExpr(exprs.first()) else null
            )
        },
        span(this),
    )

    private fun LumosParser.PatternContext.build(): Pattern = when {
        // 带类型的绑定 n: T / _: T(联合按成员类型拆):只在 match 分支顶层合法,Check 归一并裁决。
        this.COLON() != null && this.qualifiedName() == null ->
            Pattern.Typed(this.NAME().text.takeIf { it != "_" }, this.type().build(), span(this))

        // 统一路径模式：1 段裸名（_ / true / false / 裸名绑定或变体），2 段限定变体/Result，带根前缀或 ≥3 段拒绝。
        this.qualifiedName() != null -> this.qualifiedName().let { qn ->
            val prefix = pathPrefix(qn)
            val names = pathSegments(qn)
            when {
                prefix != null -> Pattern.Invalid("模式暂不支持 $prefix 根路径前缀：${qn.text}", span(qn))
                names.size == 1 -> {
                    val n = names[0]
                    when {
                        n == "_" && this.pattern() == null -> Pattern.Wildcard(span(this))
                        // 模式位的 true/false 恒为 bool 字面量(与 3 是整数字面量拼写同理);
                        // unknown 是三值逻辑字面量模式。
                        (n == "true" || n == "false") && this.pattern() == null -> Pattern.Bool(n == "true", span(this))
                        n == "unknown" && this.pattern() == null -> Pattern.TriboolLit(Tribool.Unknown, span(this))
                        else -> Pattern.Name(n, this.pattern()?.build(), span(this))
                    }
                }

                names.size == 2 -> Pattern.Result(
                    names[0], names[1], this.pattern()?.build() ?: Pattern.Wildcard(span(qn)), span(qn),
                )

                else -> Pattern.Invalid("限定变体模式暂只支持两段:类型名.成员(子模式)", span(qn))
            }
        }

        this.tuplePattern() != null -> Pattern.Tuple(
            this.tuplePattern().pattern().map { it.build() },
            span(this),
        )

        this.parenPattern() != null -> this.parenPattern().pattern().build()

        this.structPattern() != null -> this.structPattern().let { sp ->
            val qn = sp.qualifiedName()
            val prefix = pathPrefix(qn)
            if (prefix != null) {
                Pattern.Invalid("struct 模式暂不支持 $prefix 根路径前缀：${qn.text}", span(qn))
            } else {
                Pattern.Struct(
                    pathDotted(qn),
                    sp.fieldPattern().map { fp ->
                        val alts = fp.pattern().map { it.build() }
                        val sub = if (alts.size == 1) alts[0] else Pattern.Or(alts, span(fp))
                        fp.NAME().text to sub
                    },
                    span(sp),
                )
            }
        }

        // 范围模式 lo..hi:两端都是无后缀整数(上界开区间,与 for 一致)。
        this.NUM().size == 2 -> {
            val lo = NumberLiterals.parse(this.NUM(0).text)
            val hi = NumberLiterals.parse(this.NUM(1).text)
            if (lo is NumLit.Int && lo.tag == null && hi is NumLit.Int && hi.tag == null) {
                Pattern.Range(lo.value, hi.value, span(this))
            } else {
                Pattern.Invalid("范围模式两端必须是无后缀整数字面量", span(this))
            }
        }

        this.NUM().size == 1 -> patternInt(NumberLiterals.parse(this.NUM(0).text), span(this))
        this.CHAR() != null -> Pattern.Char(CharLiterals.parseDirect(this.CHAR().text), span(this))
        this.CHAR_CODE() != null -> when (val c = CharLiterals.parseCode(this.CHAR_CODE().text)) {
            is ParsedNumber.Ok -> Pattern.Char(c.value, span(this))
            is ParsedNumber.Invalid -> Pattern.Invalid(c.reason, span(this))
        }

        else -> Pattern.Wildcard(span(this))
    }

    /** 模式整数字面量(十进制/进制共用):Pattern 无错误通道,带后缀或非法形态在此 fail-fast。 */
    private fun patternInt(n: NumLit, span: Span): Pattern = when (n) {
        is NumLit.Int if n.tag == null -> Pattern.Int(n.value, span)
        // 与表达式侧 UnsupportedExpr 同款:降级为携带原因的节点,Check 报诊断
        // (不再 error() 崩溃——lenient 装载下会拖垮其余声明的检查)。
        is NumLit.Int -> Pattern.Invalid("match 模式字面量不支持类型后缀 '${n.tag}(第一版只支持无后缀的 i32)", span)
        is NumLit.Flt -> Pattern.Invalid("match 模式字面量不支持浮点(${n.value})", span)
        is NumLit.Imaginary -> Pattern.Invalid("match 模式字面量不支持虚数/四元数 '${n.kind}'", span)
        is NumLit.Bad -> Pattern.Invalid("match 模式字面量不合法：${n.reason}", span)
    }

    private fun fold(parts: List<StandardExpr>, ops: List<Token>, op: BinOp): StandardExpr {
        if (parts.size == 1) return parts[0]
        var acc = parts[0]
        for (i in 1 until parts.size) {
            acc = BinaryExpr(op, acc, parts[i], span(ops[i - 1]))
        }
        return acc
    }

    /** NUM 字面量:按解析结果分整/浮(456'f32 无点浮点在解析层已判浮)。 */
    private fun numLit(raw: String, span: Span): StandardExpr = when (val n = NumberLiterals.parse(raw)) {
        is NumLit.Int -> IntLit(n.value, n.tag, span)
        is NumLit.Flt -> FloatLit(n.value, n.tag, span)
        is NumLit.Imaginary -> UnsupportedExpr("暂不支持虚数/四元数字面量 '${n.kind}'：$raw", span)
        is NumLit.Bad -> UnsupportedExpr(n.reason, span)
    }

    /**
     * 字符串字面量解引 + 转义展开。词法接受任意 `\x`(`'\\' .`),此处按
     * 字符字面量同款转义集(\n \t \r \0 \' \" \\)展开;未知转义返回 null,
     * 由调用方落 UnsupportedExpr 点名(项目约定:无静默兜底)。
     */
    private fun unquote(raw: String): String? {
        val body = raw.substring(1, raw.length - 1)
        if ('\\' !in body) return body
        val out = StringBuilder(body.length)
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c != '\\') {
                out.append(c)
                i++
                continue
            }
            val esc = body.getOrNull(i + 1) ?: return null
            out.append(
                when (esc) {
                    'n' -> '\n'
                    't' -> '\t'
                    'r' -> '\r'
                    '0' -> '\u0000'
                    '\'' -> '\''
                    '"' -> '"'
                    '\\' -> '\\'
                    else -> return null
                }
            )
            i += 2
        }
        return out.toString()
    }

    /** 多行字符串的诊断已在 Parse 按 token 统一发出；这里复用同一份解码结果构建普通 StringLit。
     *  lenient/LSP 通道即使有残缺也保留尽力解码的值，避免重复诊断或中断后续符号分析。 */
    private fun multiStringLit(token: Token): StandardExpr =
        StringLit(MultiLineStrings.parse(token.text, token.line, token.charPositionInLine).value, span(token))

    /** DSL 词:名字、正文与正文起点取自统一解码器(词法层的问题由 Parse 点名),随即交给展开层——
     *  有处理器的词在这里就换成了它产出的表达式;没有处理器的原样留着,由 Check 点名。 */
    private fun dslWordLit(token: Token): StandardExpr {
        val parsed = DslWords.parse(token.text, token.line, token.charPositionInLine)
        return dsl.expand(DslWordExpr(parsed.name, parsed.value, parsed.bodyLine, parsed.bodyColumn, span(token)))
    }

    internal fun topDeclsOf(d: LumosParser.DeclContext): List<Decl> = d.buildTopDecls()

    internal fun statementOf(s: LumosParser.StmtContext): Stmt = s.build()

    /**
     * DSL 片段建树(展开层):处理器产出的 lumos 源码按 [atLine]/[atColumn] 对齐后当作独立输入解析,
     * 产出的树的位置因此指回源码。无法解析时经 [fail](行, 列, 原因) 点名并返回 null。
     * 复用本构建器的宿主:片段里的 DSL 词照常展开,共享定义与唯一名字与外层是同一份。
     */
    internal fun buildFragment(
        source: String,
        atLine: Int,
        atColumn: Int,
        kind: FragmentKind,
        fail: (Int, Int, String) -> Unit,
    ): Any? {
        val padded = "\n".repeat((atLine - 1).coerceAtLeast(0)) + " ".repeat(atColumn.coerceAtLeast(0)) + source
        val lexer = LumosLexer(CharStreams.fromString(padded))
        lexer.removeErrorListeners()
        var lexError: Triple<Int, Int, String>? = null
        lexer.addErrorListener(object : BaseErrorListener() {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String,
                e: RecognitionException?,
            ) {
                if (lexError == null) lexError = Triple(line, charPositionInLine, msg)
            }
        })
        val tokens = CommonTokenStream(lexer)
        tokens.fill()
        lexError?.let { (line, column, msg) ->
            fail(line, column, msg)
            return null
        }
        // 入口规则不吃前导换行(对齐用的占位空行):从第一个真实 token 起解析。
        val stream = CommonTokenStream(ListTokenSource(tokens.tokens.dropWhile { it.type == LumosLexer.NL }))
        var parser: LumosParser? = null
        val result = try {
            Parse.parseFragment(stream) { p ->
                parser = p
                when (kind) {
                    FragmentKind.Decls -> p.program().decl().flatMap { topDeclsOf(it) }
                    FragmentKind.Stmts -> (listOf(p.stmt()) + p.moreStmts().stmt()).map(::statementOf)
                    FragmentKind.Expr -> statementOf(p.stmt())
                }
            }
        } catch (e: ParseCancellationException) {
            val token = (e.cause as? RecognitionException)?.offendingToken
            if (token == null) fail(atLine, atColumn, "语法错误") else fail(token.line, token.charPositionInLine, "意外的 `${token.text}`")
            return null
        }
        // 入口规则之后只允许换行与结尾:片段不能再带别的东西。
        val p = parser ?: return null
        while (p.currentToken.type == LumosLexer.NL) p.tokenStream.consume()
        if (p.currentToken.type != Token.EOF) {
            fail(p.currentToken.line, p.currentToken.charPositionInLine, "意外的 `${p.currentToken.text}`")
            return null
        }
        if (kind == FragmentKind.Expr) {
            val stmt = result as? Stmt
            val expr = (stmt as? ExprStmt)?.expr
            if (expr == null) {
                val actual = stmt?.let { it::class.simpleName } ?: "空"
                fail(atLine, atColumn, "片段必须是表达式(实际是 $actual)")
                return null
            }
            return expr
        }
        return result
    }

    /** 字符串字面量:解引失败(未知转义)落 UnsupportedExpr 点名。 */
    private fun stringLit(raw: String, span: Span): StandardExpr = unquote(raw)?.let { StringLit(it, span) }
        ?: UnsupportedExpr("字符串含未知转义(支持 \\n \\t \\r \\0 \\' \\\" \\\\)：$raw", span)

    @Deprecated("ReplaceWith(\"ctx.span\")", ReplaceWith("ctx.span"))
    private fun span(ctx: ParserRuleContext): Span = span(ctx.start)
    @Deprecated("ReplaceWith(\"token.span\")", ReplaceWith("token.span"))
    private fun span(token: Token): Span = token.span

    private val ParserRuleContext.span get() = this.start.span
    private val Token.span get() = Span(this.line, this.charPositionInLine, this.charPositionInLine + (this.text?.length ?: 0))
}
