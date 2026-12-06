package lumos.standard.parse

import lumos.parse.LumosLexer
import lumos.parse.LumosParser
import lumos.ast.VariadicSpec
import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.Span
import lumos.shared.CharLiterals
import lumos.shared.num.NumberLiterals
import lumos.shared.num.NumLit
import lumos.shared.ParsedNumber
import org.antlr.v4.runtime.ParserRuleContext
import org.antlr.v4.runtime.Token
import org.antlr.v4.runtime.tree.TerminalNode

class AstBuilder {
    private companion object {
        /** 列标注的合法取值；默认 unique 不需要写出。 */
        val TABLE_ATTRS = setOf("unique", "repeatable", "index")
    }

    fun build(ctx: LumosParser.ProgramContext): Program =
        Program(ctx.decl().flatMap { topDecls(it) }, span(ctx))

    /**
     * 顶层声明:能力域块展开为块内声明序列(块注解并入各声明),其余单条。
     * 块语法对所有注解开放——不在这里按注解名拦截;块注解置 origin(块 span,
     * 同块共享=块身份),实际不支持块形式的注解由 Check 按 origin 点名拒绝。
     */
    private fun topDecls(ctx: LumosParser.DeclContext): List<Decl> {
        val blk = ctx.declBlock() ?: return listOf(decl(ctx))
        val blockAnns = annotations(blk.annotation()).map { it.copy(origin = span(blk)) }
        return blk.decl().map { inner ->
            when {
                // v1 块不可嵌套。
                inner.declBlock() != null ->
                    UnsupportedDecl("<能力域块>", "能力域块不可嵌套(v1)", span(inner))
                else -> when (val d = decl(inner)) {
                    // 块注解与声明级注解取并集(块注解开前,span 指向块头)。
                    is FunDecl -> d.copy(annotations = blockAnns + d.annotations)
                    is DefConstDecl -> d.copy(modifiers = blockAnns + d.modifiers)
                    is UnsupportedDecl -> d
                    // 结构性边界:块内声明必须能携带注解(其余声明类无注解位)。
                    else -> UnsupportedDecl(
                        "<能力域块>",
                        "@${blockAnns.first().name} 块内只支持 fun/act/ffi/顶层 val 声明",
                        span(inner),
                    )
                }
            }
        }
    }

    /**
     * 声明级隔离:lenient 装载(LSP)下，错误恢复的树可能缺 token(如 `fun f( ->`
     * 的 NAME 为 null),本构建器会在 .text 上抛空指针。单条声明构建失败只把
     * 该声明降级为 UnsupportedDecl,其余声明照常产出——sema 不再因一处语法
     * 错误整体缺阵。严格装载(CLI)在语法错误时于 AstBuilder 之前即中止,
     * 此兜底不会触发。
     */
    private fun decl(ctx: LumosParser.DeclContext): Decl = try {
        declStrict(ctx)
    } catch (_: RuntimeException) {
        UnsupportedDecl("<语法错误>", "声明包含语法错误，已跳过该声明的检查", span(ctx))
    }

    private fun declStrict(ctx: LumosParser.DeclContext): Decl = when {
        ctx.useDecl() != null -> {
            val u = ctx.useDecl()
            val t = u.useTarget()
            when {
                // 全局根导入：期 3,装载点名。
                t.DCOLON() != null -> UseDecl(
                    "::" + t.qualifiedName().text,
                    span(u),
                    alias = t.NAME()?.text,
                    pub = u.PUB() != null,
                )
                // 模式别名(通导改名)/ 显式别名 / 省略别名(stem 由装载层格式化)。
                else -> {
                    val path = unquote(t.STRING().text)
                        ?: return UnsupportedDecl("<use>", "use 路径含未知转义(支持 \\n \\t \\r \\0 \\' \\\" \\\\)：${t.STRING().text}", span(u))
                    UseDecl(
                        path,
                        span(u),
                        alias = t.usePattern()?.text ?: t.NAME()?.text,
                        pub = u.PUB() != null,
                    )
                }
            }
        }
        ctx.defDecl() != null -> defDecl(ctx.defDecl())
        ctx.constDecl() != null -> DefConstDecl(
            ctx.constDecl().NAME().text,
            ctx.constDecl().type()?.let { type(it) },
            expr(ctx.constDecl().expr()),
            span(ctx.constDecl()),
            pub = ctx.constDecl().PUB() != null,
            modifiers = annotations(ctx.constDecl().annotation()),
            isFfi = ctx.constDecl().FFI() != null,
        )
        ctx.funDecl() != null -> {
            val (prefix, retAnn) = splitAnnotations(ctx.funDecl().annotation(), ctx.funDecl().ARROW()?.symbol)
            fn(
                ctx.funDecl().qualifiedName().text,
                ctx.funDecl().qualifiedName().NAME(0).symbol,
                Color.Fun,
                ctx.funDecl().PUB() != null,
                ctx.funDecl().genericParams(),
                ctx.funDecl().paramList(),
                ctx.funDecl().type(),
                ctx.funDecl().fnBody(),
                prefix,
                retAnnotations = retAnn,
            )
        }

        ctx.contractDecl() != null -> contractDecl(ctx.contractDecl())

        ctx.actDecl() != null -> {
            val (prefix, retAnn) = splitAnnotations(ctx.actDecl().annotation(), ctx.actDecl().ARROW()?.symbol)
            fn(
                ctx.actDecl().NAME().text,
                ctx.actDecl().NAME().symbol,
                Color.Act,
                ctx.actDecl().PUB() != null,
                ctx.actDecl().genericParams(),
                ctx.actDecl().paramList(),
                ctx.actDecl().type(),
                ctx.actDecl().fnBody(),
                prefix,
                retAnnotations = retAnn,
            )
        }

        ctx.ffiDecl() != null -> {
            val fdc = ctx.ffiDecl()
            val color = if (fdc.FUN() != null) Color.Fun else Color.Act
            val (prefix, retAnn) = splitAnnotations(fdc.annotation(), fdc.ARROW()?.symbol)
            fn(
                fdc.qualifiedName().text,
                fdc.qualifiedName().NAME(0).symbol,
                color,
                fdc.PUB() != null,
                fdc.genericParams(),
                fdc.paramList(),
                fdc.type(),
                fdc.fnBody(), // ffi 体可选(外部声明),fnBody 处理缺失情况
                prefix,
                retAnnotations = retAnn,
                isFfi = true,
            )
        }

        ctx.structDecl() != null -> struct(ctx.structDecl())
        ctx.ffiStructDecl() != null -> ffiStruct(ctx.ffiStructDecl())
        ctx.variantTypeDecl() != null -> variantTypeDecl(ctx.variantTypeDecl())
        ctx.enumTableDecl() != null -> enumTableDecl(ctx.enumTableDecl())
        ctx.markDecl() != null -> MarkDecl(ctx.markDecl().NAME().text, span(ctx.markDecl()), ctx.markDecl().PUB() != null)
        else -> UnsupportedDecl("<unknown>", "未知声明", span(ctx))
    }

    private fun defDecl(ctx: LumosParser.DefDeclContext): Decl {
        val (prefix, retAnn) = splitAnnotations(ctx.annotation(), ctx.ARROW()?.symbol)
        return fn(
            // def 只剩函数形态;编译期常量用顶层 val(constDecl)。
            ctx.NAME().text,
            ctx.NAME().symbol,
            Color.Def,
            ctx.PUB() != null,
            ctx.genericParams(),
            ctx.paramList(),
            ctx.type(),
            ctx.fnBody(),
            prefix,
            retAnnotations = retAnn,
        )
    }

    /** 声明注解按 ARROW 分流:箭头前是声明前缀修饰,箭头后是返回位注解(逃逸标记)。 */
    private fun splitAnnotations(
        list: List<LumosParser.AnnotationContext>,
        arrow: org.antlr.v4.runtime.Token?,
    ): Pair<List<Modifier>, List<Modifier>> {
        if (arrow == null) return annotations(list) to emptyList()
        val (before, after) = list.partition { it.start.tokenIndex < arrow.tokenIndex }
        return annotations(before) to annotations(after)
    }

    /** @when 条件表达式 → 判据树;字符串解引失败按空串落位(Check 的比较
     *  语义不变,非法转义在 @section 等通道已有同款宽限)。 */
    private fun whenCond(ctx: LumosParser.WhenCondContext): WhenCond {
        val parts = ctx.whenAnd().map { whenAnd(it) }
        return if (parts.size == 1) parts.single() else WhenOr(parts, span(ctx))
    }

    private fun whenAnd(ctx: LumosParser.WhenAndContext): WhenCond {
        val parts = ctx.whenCmp().map { whenCmp(it) }
        return if (parts.size == 1) parts.single() else WhenAnd(parts, span(ctx))
    }

    private fun whenCmp(ctx: LumosParser.WhenCmpContext): WhenCond {
        // 括号分组:括号里是完整条件(与/或/比较),直接作为本比较位。
        if (ctx.LPAREN() != null) return whenCond(ctx.whenCond())
        val op = ctx.EQ() ?: ctx.NE()
        return WhenCmp(
            whenAtom(ctx.whenAtom(0)),
            op?.symbol?.type == LumosParser.NE,
            whenAtom(ctx.whenAtom(1)),
            span(ctx),
        )
    }

    private fun whenAtom(ctx: LumosParser.WhenAtomContext): WhenAtom = when {
        ctx.PP() != null -> WhenPath(ctx.qualifiedName().NAME().map { it.text }, span(ctx))
        ctx.STRING() != null -> WhenStr(unquote(ctx.STRING().text) ?: "", span(ctx))
        else -> WhenBare(ctx.NAME().text, span(ctx))
    }

    private fun annotations(list: List<LumosParser.AnnotationContext>): List<Modifier> =
        list.map { a ->
            // 注解参数六形:@env 的绑定(name: Type)、@runtime 的路径绑定(%%path)、
            // @mem 的级别名(裸名)、@section 的段名(字符串字面量)、@when 的条件
            // 表达式、命名参数(name = value)。
            val pathArg = a.annotationArg().firstOrNull { it.PP() != null }?.qualifiedName()?.NAME()?.map { it.text }
            val memArg = a.annotationArg().firstOrNull {
                it.PP() == null && it.envBind() == null && it.STRING() == null && it.namedArg() == null &&
                    it.whenCond() == null
            }?.NAME()?.text
            // 字符串参数的解引/转义失败(未知转义)按 null 落位,Check 点名段名缺失。
            val strArg = a.annotationArg().firstOrNull { it.STRING() != null }?.let { unquote(it.STRING().text) }
            val whenC = a.annotationArg().firstOrNull { it.whenCond() != null }?.let { whenCond(it.whenCond()) }
            val named = a.annotationArg().mapNotNull { it.namedArg() }.map { na ->
                NamedArg(
                    na.NAME(0).text,
                    na.STRING()?.let { unquote(it.text) ?: it.text } ?: na.NAME(1).text,
                    span(na),
                )
            }
            Modifier(
                name = a.NAME().text,
                args = a.annotationArg().mapNotNull { it.envBind() }.map { EnvBind(it.NAME().text, type(it.type()), span(it)) },
                runtimePath = pathArg,
                memMode = memArg,
                stringArg = strArg,
                whenCond = whenC,
                namedArgs = named,
                span = span(a),
            )
        }

    private fun fn(
        name: String,
        nameTok: org.antlr.v4.runtime.Token,
        color: Color,
        pub: Boolean = false,
        generics: LumosParser.GenericParamsContext?,
        params: LumosParser.ParamListContext?,
        ret: LumosParser.TypeContext?,
        body: LumosParser.FnBodyContext?,
        annotations: List<Modifier> = emptyList(),
        retAnnotations: List<Modifier> = emptyList(),
        isFfi: Boolean = false,
    ): Decl {
        if (generics != null && color == Color.Def) {
            return UnsupportedDecl(name, "def 不支持泛型(def 是编译期求值函数)", span(nameTok))
        }
        // ffi 声明体可选:外部声明无体时用空块
        val actualBody = if (body != null) fnBody(body) else Block(emptyList(), span(nameTok))
        // vararg 尾位:`...: T` 同型 / 裸 `...`(仅 ffi 合法,Check 拦截普通函数)。
        val variadic = when {
            params?.ELLIPSIS() == null -> VariadicSpec.None
            params.type() != null -> VariadicSpec.Typed(type(params.type()))
            else -> VariadicSpec.Bare
        }
        return FunDecl(
            pub = pub,
            color = color,
            name = name,
            params = params?.param()?.map { param(it) } ?: emptyList(),
            variadic = variadic,
            returnType = ret?.let { type(it) },
            body = actualBody,
            span = span(nameTok),
            annotations = annotations,
            retAnnotations = retAnnotations,
            genericParams = generics?.genericParam()?.map { it.NAME().text } ?: emptyList(),
            genericParamConstraints = generics?.genericParam()?.mapNotNull { gp ->
                gp.constraint()?.qualifiedName()?.map { it.text }?.takeIf { it.isNotEmpty() }
                    ?.let { gp.NAME().text to it }
            }?.toMap() ?: emptyMap(),
            genericConstraintTypes = generics?.genericParam()?.mapNotNull { gp ->
                gp.constraint()?.qualifiedName()?.map { qn ->
                    NamedType(qn.text, emptyList(), span(qn))
                }?.takeIf { it.isNotEmpty() }?.let { gp.NAME().text to it }
            }?.toMap() ?: emptyMap(),
            isFfi = isFfi,
            // @runtime 无参 = 协议函数(直译纪律);带 %%path = 路径绑定的普通函数。
            isRuntime = !isFfi && annotations.any { it.name == "runtime" && it.runtimePath == null },
            runtimePath = if (isFfi) null else annotations.firstOrNull { it.name == "runtime" }?.runtimePath,
            memLocal = !isFfi && annotations.any { it.name == "mem" && it.memMode == "local" },
            memStack = !isFfi && annotations.any { it.name == "mem" && it.memMode == "stack" },
            memRegion = !isFfi && annotations.any { it.name == "mem" && it.memMode == "region" },
        )
    }

    /** 契约声明:身份集合的命名视图;依赖双向写法原样保留(Check 归一为集合包含)。 */
    private fun contractDecl(ctx: LumosParser.ContractDeclContext): Decl {
        val dep = ctx.depClause()
        return ContractDecl(
            pub = ctx.PUB() != null,
            name = ctx.NAME().text,
            supersets = if (dep?.SUPSET() != null) dep.qualifiedName().map { it.text } else emptyList(),
            subsets = if (dep?.SUBSET() != null) dep.qualifiedName().map { it.text } else emptyList(),
            depTypes = dep?.qualifiedName()?.map { qn -> NamedType(qn.text, emptyList(), span(qn)) } ?: emptyList(),
            sigs = ctx.contractSig().map { sig ->
                ContractSig(
                    sig.NAME().text,
                    sig.paramList().param().map { param(it) },
                    sig.type()?.let { type(it) },
                    span(sig),
                )
            },
            span = span(ctx),
        )
    }

    private fun param(ctx: LumosParser.ParamContext): Param {
        val names = ctx.NAME()
        val prefixName = when {
            names.size == 2 -> names[0].text
            ctx.VAL() != null -> "val"
            ctx.VAR() != null -> "var"
            else -> null
        }
        val paramName = names.last().text
        val (kind, explicitVal) = when (prefixName) {
            "rw" -> BindKind.Inout to false
            "var" -> BindKind.Var to false
            "val" -> BindKind.Val to true
            "ro", "wo" -> BindKind.Val to false
            else -> BindKind.Val to false // 未知前缀：当作 val，Check 阶段报错
        }
        return Param(
            kind, paramName, type(ctx.type()), span(ctx),
            annotations = annotations(ctx.annotation()),
            explicitVal = explicitVal,
            paramPrefix = prefixName,
        )
    }

    private fun struct(ctx: LumosParser.StructDeclContext): Decl {
        return StructDecl(
            pub = ctx.PUB() != null,
            identity = ctx.IDENTITY() != null,
            genericParams = ctx.genericParams()?.genericParam()?.map { it.NAME().text } ?: emptyList(),
            genericParamConstraints = ctx.genericParams()?.genericParam()?.mapNotNull { gp ->
                gp.constraint()?.qualifiedName()?.map { it.text }?.takeIf { it.isNotEmpty() }
                    ?.let { gp.NAME().text to it }
            }?.toMap() ?: emptyMap(),
            name = ctx.NAME().text,
            fields = ctx.field().map { FieldDecl(it.NAME().text, type(it.type()), span(it)) },
            span = span(ctx),
        )
    }

    private fun ffiStruct(ctx: LumosParser.FfiStructDeclContext): Decl {
        return FfiStructDecl(
            pub = ctx.PUB() != null,
            name = ctx.NAME().text,
            fields = ctx.field().map { FieldDecl(it.NAME().text, type(it.type()), span(it)) },
            span = span(ctx),
        )
    }

    private fun variantTypeDecl(ctx: LumosParser.VariantTypeDeclContext): Decl {
        if (ctx.genericParams() != null) {
            return UnsupportedDecl(ctx.NAME().text, "泛型第一版未实现", span(ctx))
        }
        return VariantTypeDecl(
            pub = ctx.PUB() != null,
            name = ctx.NAME().text,
            variants = ctx.variant().map {
                VariantDecl(it.NAME().text, it.type()?.let { t -> type(t) }, span(it))
            },
            span = span(ctx),
        )
    }

    private fun enumTableDecl(ctx: LumosParser.EnumTableDeclContext): Decl {
        val header = ctx.tableHeader().firstOrNull() ?: run {
            return UnsupportedDecl(ctx.NAME().text, "enum 缺少表头", span(ctx))
        }
        if (ctx.tableHeader().size > 1) {
            return UnsupportedDecl(ctx.NAME().text, "enum 只能有一个表头", span(ctx.tableHeader()[1]))
        }
        if (header.nameHeaderCol().NAME().text != "name") {
            return UnsupportedDecl(ctx.NAME().text, "表头第一列必须是 name: enum", span(ctx))
        }
        val badAttr = header.tableCol().flatMap { col -> col.tableAttr().map { col to it } }
            .firstOrNull { it.second.NAME().text !in TABLE_ATTRS }
        if (badAttr != null) {
            return UnsupportedDecl(ctx.NAME().text, "未知列标注 ${badAttr.second.NAME().text}", span(badAttr.second))
        }
        return EnumDecl(
            pub = ctx.PUB() != null,
            name = ctx.NAME().text,
            columns = header.tableCol().map { col ->
                TableColumnDecl(
                    name = col.NAME().text,
                    type = NamedType(col.tableColType().NAME().text, emptyList(), span(col.tableColType().start)),
                    repeatable = col.tableAttr().any { it.NAME().text == "repeatable" },
                    index = col.tableAttr().any { it.NAME().text == "index" },
                    span = span(col),
                )
            },
            rows = ctx.tableRow().map { row ->
                TableRowDecl(
                    name = row.NAME().text,
                    values = row.expr().map { expr(it) },
                    span = span(row),
                )
            },
            span = span(ctx),
        )
    }

    private fun block(ctx: LumosParser.BlockContext): Block = Block(ctx.stmt().map { stmt(it) }, span(ctx))

    /** 函数体:块原样;`= expr` 严格展开为 { return expr }(糖在此消化,下游零改动)。 */
    private fun fnBody(ctx: LumosParser.FnBodyContext): Block =
        if (ctx.block() != null) block(ctx.block())
        else Block(listOf(ReturnStmt(expr(ctx.expr()), span(ctx))), span(ctx))

    private fun stmt(ctx: LumosParser.StmtContext): Stmt = when {
        ctx.bindStmt() != null -> bind(ctx.bindStmt())
        ctx.assignStmt() != null -> {
            val lvs = ctx.assignStmt().lvalue()
            val value = expr(ctx.assignStmt().expr())
            if (lvs.size > 1) {
                // 并行赋值:(a, b) = e(无复合形态)。
                AssignStmt(TupleLValue(lvs.map { lvalue(it) }, span(ctx)), value, span(ctx))
            } else {
                AssignStmt(lvalue(lvs[0]), value, span(ctx), compoundOp(ctx.assignStmt().assignOp()))
            }
        }

        ctx.withStmt() != null -> {
            val ws = ctx.withStmt()
            when {
                ws.PIN() != null -> {
                    // with pin x { ... }
                    val name = ws.NAME().text
                    val body = block(ws.block())
                    PinStmt(name, body, span(ws))
                }
                ws.ASSIGN() != null ->
                    // with x = pin expr { ... } - 第一版暂不支持
                    UnsupportedStmt("with x = pin expr 第一版未实现", span(ws))
                else -> {
                    // with RngEnv#{seed = 42} { ... } —— env 遮蔽
                    WithEnvStmt(expr(ws.expr()), block(ws.block()), span(ws))
                }
            }
        }
        ctx.ifStmt() != null -> ifStmt(ctx.ifStmt())
        ctx.forStmt() != null -> ForStmt(
            ctx.forStmt().NAME().text,
            expr(ctx.forStmt().expr(0)),
            ctx.forStmt().expr().getOrNull(1)?.let { expr(it) },
            block(ctx.forStmt().block()),
            ctx.forStmt().label()?.NAME()?.text,
            span(ctx),
        )

        ctx.whileStmt() != null -> WhileStmt(
            expr(ctx.whileStmt().expr()),
            block(ctx.whileStmt().block()),
            ctx.whileStmt().label()?.NAME()?.text,
            span(ctx),
        )

        ctx.returnStmt() != null -> ReturnStmt(
            ctx.returnStmt().expr()?.let { expr(it) },
            span(ctx),
            ctx.returnStmt().NAME()?.text,
        )

        ctx.leaveStmt() != null -> LeaveStmt(
            ctx.leaveStmt().expr()?.let { expr(it) },
            span(ctx),
            ctx.leaveStmt().NAME()?.text,
        )
        ctx.breakStmt() != null -> BreakStmt(ctx.breakStmt().NAME()?.text, span(ctx))
        ctx.continueStmt() != null -> ContinueStmt(ctx.continueStmt().NAME()?.text, span(ctx))
        ctx.expr() != null -> ExprStmt(expr(ctx.expr()), span(ctx))
        else -> UnsupportedStmt("未知语句", span(ctx))
    }

    private fun bind(ctx: LumosParser.BindStmtContext): BindStmt {
        val kind = when {
            ctx.VAL() != null -> BindKind.Val
            else -> BindKind.Var
        }
        // 元组解构:名字位占位(内部名不可书写),位模式(名字/通配/嵌套)走 names。
        if (ctx.tupleBindPattern().isNotEmpty()) {
            val sp = span(ctx)
            return BindStmt(
                kind, "<tup@${sp}>",
                ctx.type()?.let { type(it) }, expr(ctx.expr()), sp,
                names = ctx.tupleBindPattern().map { destructurePos(it) },
            )
        }
        return BindStmt(kind, ctx.NAME().text, ctx.type()?.let { type(it) }, expr(ctx.expr()), span(ctx))
    }

    /** 解构位 → 模式:名字("_" = 通配)或嵌套元组。 */
    private fun destructurePos(ctx: LumosParser.TupleBindPatternContext): Pattern {
        if (ctx.NAME() != null) {
            val name = ctx.NAME().text
            return if (name == "_") Pattern.Wildcard(span(ctx)) else Pattern.Name(name, null, span(ctx))
        }
        return Pattern.Tuple(ctx.tupleBindPattern().map { destructurePos(it) }, span(ctx))
    }

    private fun ifStmt(ctx: LumosParser.IfStmtContext): IfStmt {
        val elseBlock = when {
            ctx.ifStmt() != null -> Block(listOf(ifStmt(ctx.ifStmt())), span(ctx.ifStmt()))
            ctx.block().size > 1 -> block(ctx.block(1))
            else -> null
        }
        return IfStmt(expr(ctx.expr()), block(ctx.block(0)), elseBlock, span(ctx))
    }

    /** 复合赋值 token → 二元算子(普通赋值为 null)。 */
    private fun compoundOp(ctx: LumosParser.AssignOpContext?): BinOp? = when {
        ctx == null || ctx.ASSIGN() != null -> null
        ctx.PLUSEQ() != null -> BinOp.Add
        ctx.MINUSEQ() != null -> BinOp.Sub
        ctx.STAREQ() != null -> BinOp.Mul
        ctx.SLASHEQ() != null -> BinOp.Div
        ctx.PERCENTEQ() != null -> BinOp.Mod
        ctx.SHLEQ() != null -> BinOp.Shl
        ctx.SHREQ() != null -> BinOp.Shr
        ctx.AMPEQ() != null -> BinOp.BitAnd
        ctx.PIPEEQ() != null -> BinOp.BitOr
        ctx.CARETEQ() != null -> BinOp.BitXor
        else -> null
    }

    private fun lvalue(ctx: LumosParser.LvalueContext): LValue = when {
        ctx.NAME() != null && ctx.lvalue() == null -> NameLValue(ctx.NAME().text, span(ctx))
        ctx.lvalue() != null && ctx.NAME() != null -> FieldLValue(lvalue(ctx.lvalue()), ctx.NAME().text, span(ctx))
        ctx.lvalue() != null && ctx.expr() != null -> IndexLValue(lvalue(ctx.lvalue()), expr(ctx.expr()), span(ctx))
        // x[] = e:身份盒写穿(接收者按名字/字段链接回表达式)。
        ctx.lvalue() != null -> DerefLValue(lvalueExpr(ctx.lvalue()), span(ctx))
        else -> NameLValue("<invalid>", span(ctx))
    }

    /** 写穿接收者的表达式回构:名字/字段链/解引用(n[][] 的内层 n[])。 */
    private fun lvalueExpr(ctx: LumosParser.LvalueContext): StandardExpr = when {
        ctx.NAME() != null && ctx.lvalue() == null -> NameExpr(ctx.NAME().text, span(ctx))
        ctx.lvalue() != null && ctx.NAME() != null -> FieldExpr(
            lvalueExpr(ctx.lvalue()),
            ctx.NAME().text,
            span(ctx),
        )

        ctx.lvalue() != null -> DerefExpr(lvalueExpr(ctx.lvalue()), span(ctx))
        else -> UnsupportedExpr("该写穿接收者形态第一版未支持", span(ctx))
    }

    private fun type(ctx: LumosParser.TypeContext): TypeAst {
        val left = typePrimary(ctx.typePrimary(0))
        if (ctx.OR() != null) return OrType(left, typePrimary(ctx.typePrimary(1)), span(ctx))
        return left
    }

    private fun typePrimary(ctx: LumosParser.TypePrimaryContext): TypeAst {
        if (ctx.DCOLON() != null) {
            return lumos.ast.GlobalPathType(
                ctx.qualifiedName().NAME().map { it.text },
                span(ctx.DCOLON().symbol),
            )
        }
        if (ctx.PP() != null) {
            return lumos.ast.BuiltinPathType(
                ctx.qualifiedName().NAME().map { it.text },
                span(ctx.PP().symbol),
            )
        }
        if (ctx.funType() != null) return funType(ctx.funType())
        if (ctx.actType() != null) return actType(ctx.actType())
        if (ctx.tupleType() != null) {
            val ttc = ctx.tupleType()
            val types = ttc.type().map { type(it) }
            val names = ttc.NAME().map { it.text }
            // 拒绝混合写法(部分匿名部分命名)
            if (names.size != 0 && names.size != types.size) {
                throw IllegalArgumentException("元组类型不能混合匿名与命名字段:请统一使用 (T1, T2, ...) 或 (x: T1, y: T2, ...)")
            }
            val fields = types.mapIndexed { i, t ->
                val label = if (i < names.size) names[i] else null
                lumos.ast.TupleTypeField(label, t)
            }
            return lumos.ast.TupleType(fields, span(ctx))
        }
        if (ctx.MUT() != null) return lumos.ast.MutType(type(ctx.type(0)), span(ctx))
        if (ctx.qualifiedName() != null) {
            val args = ctx.type().map { type(it) }
            // Addr 软关键字化(ADDR 专词退役,保留名制废除):Addr[...] 形态构造
            // AddrType;单段名且恰一实参才走内建通道,其余(用户遮蔽/arity
            // 错误/点接名)走 NamedType。
            if (ctx.qualifiedName().text == "Addr" && args.size == 1) {
                return AddrType(args[0], span(ctx))
            }
            // 点接名:alias.Point 的模块限定(单段名与既有行为一致)。
            return NamedType(ctx.qualifiedName().text, args, span(ctx))
        }
        if (ctx.arraySize() != null) return ArrayType(ctx.arraySize().text, type(ctx.type(0)), span(ctx))
        if (ctx.type() != null && ctx.type().size == 1 && ctx.getChild(0).text == "(") {
            return ParenType(type(ctx.type(0)), span(ctx))
        }
        val inner = type(ctx.type(0))
        return if (ctx.getChild(1).text == "]") SliceType(inner, span(ctx)) else PtrType(inner, span(ctx))
    }

    private fun funType(ctx: LumosParser.FunTypeContext): TypeAst {
        val params = ctx.funParamList()?.funParam()?.map { type(it.type()) } ?: emptyList()
        val ret = ctx.type()?.let { type(it) }
        return FunType(params, ret, span(ctx))
    }

    private fun actType(ctx: LumosParser.ActTypeContext): TypeAst {
        val params = ctx.funParamList()?.funParam()?.map { type(it.type()) } ?: emptyList()
        val ret = ctx.type()?.let { type(it) }
        return ActType(params, ret, span(ctx))
    }

    private fun funParam(ctx: LumosParser.FunParamContext): TypeAst {
        return type(ctx.type())
    }

    /** expr 即最低优先级层(or-catch):左链折叠,`or e => rhs` 绑定 e。 */
    private fun expr(ctx: LumosParser.ExprContext): StandardExpr {
        var acc = or(ctx.orExpr())
        ctx.catchRhs().forEachIndexed { i, rhs ->
            val bind = if (rhs.NAME() != null) rhs.NAME().text else null
            acc = CatchExpr(acc, expr(rhs.expr()), span(ctx.OR(i).symbol), bind)
        }
        return acc
    }

    private fun or(ctx: LumosParser.OrExprContext): StandardExpr =
        fold(ctx.andExpr().map { and(it) }, ctx.OROR().map { it.symbol }, BinOp.Or)

    private fun and(ctx: LumosParser.AndExprContext): StandardExpr =
        fold(ctx.bitOrExpr().map { bitOr(it) }, ctx.AND().map { it.symbol }, BinOp.And)

    private fun bitOr(ctx: LumosParser.BitOrExprContext): StandardExpr =
        binFold(ctx.bitXorExpr().map { bitXor(it) }, ctx) { BinOp.BitOr }

    private fun bitXor(ctx: LumosParser.BitXorExprContext): StandardExpr =
        binFold(ctx.bitAndExpr().map { bitAnd(it) }, ctx) { BinOp.BitXor }

    private fun bitAnd(ctx: LumosParser.BitAndExprContext): StandardExpr =
        binFold(ctx.eqExpr().map { eq(it) }, ctx) { BinOp.BitAnd }

    /** 左折叠二元链:操作符 token 在 2*i-1(eq/rel/shift/add/mul 与位运算同布局)。 */
    private fun binFold(parts: List<StandardExpr>, ctx: ParserRuleContext, opOf: (TerminalNode) -> BinOp): StandardExpr {
        if (parts.size == 1) return parts[0]
        var acc = parts[0]
        for (i in 1 until parts.size) {
            val opTok = ctx.getChild(2 * i - 1) as TerminalNode
            acc = BinaryExpr(opOf(opTok), acc, parts[i], span(opTok.symbol))
        }
        return acc
    }

    private fun eq(ctx: LumosParser.EqExprContext): StandardExpr =
        binFold(ctx.relExpr().map { rel(it) }, ctx) { if (it.text == "==") BinOp.Eq else BinOp.Ne }

    private fun rel(ctx: LumosParser.RelExprContext): StandardExpr =
        binFold(ctx.shiftExpr().map { shift(it) }, ctx) {
            when (it.text) {
                "<" -> BinOp.Lt
                "<=" -> BinOp.Le
                ">" -> BinOp.Gt
                else -> BinOp.Ge
            }
        }

    private fun shift(ctx: LumosParser.ShiftExprContext): StandardExpr =
        binFold(ctx.addExpr().map { add(it) }, ctx) { if (it.symbol.type == LumosLexer.SHL) BinOp.Shl else BinOp.Shr }

    private fun add(ctx: LumosParser.AddExprContext): StandardExpr =
        binFold(ctx.mulExpr().map { mul(it) }, ctx) { if (it.text == "+") BinOp.Add else BinOp.Sub }

    private fun mul(ctx: LumosParser.MulExprContext): StandardExpr =
        binFold(ctx.unaryExpr().map { unary(it) }, ctx) {
            when (it.text) {
                "*" -> BinOp.Mul
                "%" -> BinOp.Mod
                else -> BinOp.Div
            }
        }

    private fun unary(ctx: LumosParser.UnaryExprContext): StandardExpr {
        if (ctx.postfixExpr() != null) return postfix(ctx.postfixExpr())
        return when (ctx.getChild(0).text) {
            "!" -> NotExpr(unary(ctx.unaryExpr()), span(ctx))
            "&" -> FnAddrExpr(unary(ctx.unaryExpr()), span(ctx))
            "~" -> BitNotExpr(unary(ctx.unaryExpr()), span(ctx))
            else -> UnaryMinus(unary(ctx.unaryExpr()), span(ctx))
        }
    }

    private fun postfix(ctx: LumosParser.PostfixExprContext): StandardExpr {
        var acc = primary(ctx.primary())
        for (op in ctx.postfixOp()) {
            acc = when {
                op.NAME() != null -> FieldExpr(acc, op.NAME().text, span(op), span(op.NAME().symbol))
                op.argList() != null -> CallExpr(acc, op.argList().expr().map { expr(it) }, span(op))
                op.expr() != null -> IndexExpr(acc, expr(op.expr()), span(op))
                // as Result:failable 调用结果提升为可存储的 Result 聚合
                // (类型形态转换;与 wrap 旧关键字同语义,IR 层零操作)。
                op.type() != null && op.start.type == LumosLexer.AS &&
                        type(op.type()).let { it is NamedType && it.name == "Result" && it.args.isEmpty() } ->
                    WrapExpr(acc, span(op))
                op.type() != null -> CastExpr(
                    acc,
                    type(op.type()),
                    when (op.start.type) {
                        LumosLexer.ASQ -> CastOp.AsQ
                        LumosLexer.TO -> CastOp.To
                        LumosLexer.BITCAST -> CastOp.Bitcast
                        else -> CastOp.As
                    },
                    span(op),
                )
                op.LBRACK() != null && op.RBRACK() != null && op.expr() == null -> DerefExpr(acc, span(op))
                else -> acc
            }
        }
        return acc
    }

    private fun primary(ctx: LumosParser.PrimaryContext): StandardExpr = when {
        ctx.DCOLON() != null && ctx.LSHARPLBRACE() == null -> GlobalPathExpr(
            ctx.qualifiedName().NAME().map { it.text },
            span(ctx.DCOLON().symbol),
        )

        ctx.PP() != null -> BuiltinPathExpr(
            ctx.qualifiedName().NAME().map { it.text },
            span(ctx.PP().symbol),
        )

        ctx.tupleExpr() != null -> {
            val tec = ctx.tupleExpr()
            val exprs = tec.expr().map { expr(it) }
            val names = tec.NAME().map { it.text }
            // 拒绝混合写法(部分匿名部分命名)
            if (names.size != 0 && names.size != exprs.size) {
                return UnsupportedExpr("元组构造不能混合匿名与命名字段:请统一使用 (e1, e2, ...) 或 (x: e1, y: e2, ...)", span(ctx))
            }
            val fields = exprs.mapIndexed { i, e ->
                val label = if (i < names.size) names[i] else null
                lumos.standard.ast.TupleFieldExpr(label, e)
            }
            TupleExpr(null, fields, span(ctx))
        }

        ctx.MUT() != null -> MutNewExpr(expr(ctx.expr()), span(ctx))

        ctx.NUM() != null -> numLit(ctx.NUM().text, span(ctx))
        ctx.STRING() != null -> stringLit(ctx.STRING().text, span(ctx))
        ctx.CHAR() != null -> CharLit(CharLiterals.parseDirect(ctx.CHAR().text), span(ctx))
        ctx.CHAR_CODE() != null -> when (val c = CharLiterals.parseCode(ctx.CHAR_CODE().text)) {
            is ParsedNumber.Ok -> CharLit(c.value, span(ctx))
            is ParsedNumber.Invalid -> UnsupportedExpr(c.reason, span(ctx))
        }

        // true/false 软关键字化(TRUE/FALSE 专词退役):表达式位走名字解析
        // (内建常量,预导入别名 true/false = %%logic.true/false,用户可 shadow)。
        ctx.arrayLit() != null -> {
            val al = ctx.arrayLit()
            when {
                // 冒号形态 = Map 字面量(#[k: v] / #[:] 空表);否则数组。
                al.mapEntry().isNotEmpty() -> MapLit(
                    al.mapEntry().map { me -> expr(me.expr(0)) to expr(me.expr(1)) },
                    span(ctx),
                )

                al.COLON() != null -> MapLit(emptyList(), span(ctx))
                else -> ArrayLit(
                    al.NAME()?.text,
                    al.expr().map { expr(it) },
                    span(ctx),
                )
            }
        }
        ctx.matchExpr() != null -> matchExpr(ctx.matchExpr())
        ctx.ifExpr() != null -> ifExpr(ctx.ifExpr())
        ctx.FAIL() != null -> FailExpr(ctx.expr()?.let { expr(it) }, span(ctx))
        ctx.lambdaExpr() != null -> lambdaExpr(
            ctx.lambdaExpr(),
            ctx.label()?.NAME()?.text,
            annotations(ctx.annotation()),
        )
        ctx.LSHARPLBRACE() != null -> NewExpr(
            // 构造形态:qualifiedName[...]#{...}(DCOLON 前缀的成员经点接名解析)。
            ctx.qualifiedName().text,
            ctx.fieldInit().map { it.NAME().text to expr(it.expr()) },
            span(ctx),
            typeArgs = ctx.type().map { type(it) },
        )

        ctx.expr() != null -> GroupExpr(expr(ctx.expr()), span(ctx))
        ctx.block() != null -> BlockExpr(block(ctx.block()), span(ctx))
        // 点接路径:单段 = 名字引用;多段折叠为字段链(alias.f 限定访问的载体)。
        // 每段 fieldSpan = 段 token 自身位置(限定式重写后的悬停/跳转位)。
        ctx.qualifiedName() != null -> {
            val toks = ctx.qualifiedName().NAME()
            toks.drop(1).fold(NameExpr(toks[0].text, span(toks[0].symbol)) as StandardExpr) { acc, t ->
                FieldExpr(acc, t.text, span(ctx), span(t.symbol))
            }
        }
        ctx.text == "()" -> BlockExpr(Block(emptyList(), span(ctx)), span(ctx))
        else -> UnsupportedExpr("未知表达式", span(ctx))
    }

    private fun lambdaExpr(
        ctx: LumosParser.LambdaExprContext,
        label: String?,
        annotations: List<Modifier> = emptyList(),
    ): StandardExpr {
        val params = ctx.lambdaParams()?.lambdaParam()?.map { lambdaParam(it) } ?: emptyList()
        val parsedStmts = ctx.lambdaBody()?.stmt()?.map { stmt(it) } ?: emptyList()
        // lambdaBody 的 stmt* 会贪婪吞掉末尾表达式；与块值语义一致，
        // 把最后一个 ExprStmt 还原为尾表达式，否则 return 类型推断会丢值。
        val tailExpr = ctx.lambdaBody()?.expr()?.let { expr(it) } ?: (parsedStmts.lastOrNull() as? ExprStmt)?.expr
        val bodyStmts =
            if (tailExpr != null && ctx.lambdaBody()?.expr() == null) parsedStmts.dropLast(1) else parsedStmts
        return LambdaExpr(
            params, Block(bodyStmts, span(ctx)), tailExpr, span(ctx),
            label = label, annotations = annotations,
        )
    }

    private fun lambdaParam(ctx: LumosParser.LambdaParamContext): Pair<String, TypeAst> {
        return ctx.NAME().text to type(ctx.type())
    }

    private fun ifExpr(ctx: LumosParser.IfExprContext): IfExpr {
        val elseBlock = when {
            ctx.ifExpr() != null -> Block(
                listOf(ExprStmt(ifExpr(ctx.ifExpr()), span(ctx.ifExpr()))), span(ctx.ifExpr())
            )

            ctx.block().size > 1 -> block(ctx.block(1))
            else -> null
        }
        return IfExpr(expr(ctx.expr()), block(ctx.block(0)), elseBlock, span(ctx))
    }

    private fun matchExpr(ctx: LumosParser.MatchExprContext): StandardExpr = MatchExpr(
        expr(ctx.expr()),
        ctx.matchArm().map { arm ->
            val alts = arm.pattern().map { pattern(it) }
            val p = if (alts.size == 1) alts[0] else Pattern.Or(alts, span(arm))
            // expr(0) = 守卫(若有 IF),末位 = 臂值。
            val exprs = arm.expr()
            MatchArm(p, expr(exprs.last()), span(arm), if (exprs.size > 1) expr(exprs.first()) else null)
        },
        span(ctx),
    )

    private fun pattern(ctx: LumosParser.PatternContext): Pattern = when {
        // 限定名变体/Result 模式:Type.member(子模式) / Type.member(无载荷)。
        // (单段裸名模式由下方 NAME 规则处理;两形态在文法层按段数分流。)
        ctx.qualifiedName() != null -> ctx.qualifiedName().let {
            val names = it.NAME().map { n -> n.text }
            if (names.size != 2) {
                Pattern.Invalid("限定变体模式暂只支持两段:类型名.成员(子模式)", span(it))
            } else {
                // 无括号形态(无载荷成员)以 Wildcard 兜底内层。
                Pattern.Result(names[0], names[1], ctx.pattern()?.let(::pattern) ?: Pattern.Wildcard(span(it)), span(it))
            }
        }

        ctx.tuplePattern() != null -> Pattern.Tuple(
            ctx.tuplePattern().pattern().map { pattern(it) },
            span(ctx),
        )

        ctx.parenPattern() != null -> pattern(ctx.parenPattern().pattern())

        ctx.structPattern() != null -> ctx.structPattern().let {
            Pattern.Struct(
                it.qualifiedName().text,
                it.fieldPattern().map { fp ->
                    val alts = fp.pattern().map { pattern(it) }
                    val sub = if (alts.size == 1) alts[0] else Pattern.Or(alts, span(fp))
                    fp.NAME().text to sub
                },
                span(it),
            )
        }

        // 范围模式 lo..hi:两端都是无后缀整数(上界开区间,与 for 一致)。
        ctx.NUM().size == 2 -> {
            val lo = NumberLiterals.parse(ctx.NUM(0).text)
            val hi = NumberLiterals.parse(ctx.NUM(1).text)
            if (lo is NumLit.Int && lo.tag == null && hi is NumLit.Int && hi.tag == null) {
                Pattern.Range(lo.value, hi.value, span(ctx))
            } else {
                Pattern.Invalid("范围模式两端必须是无后缀整数字面量", span(ctx))
            }
        }

        ctx.NUM().size == 1 -> patternInt(NumberLiterals.parse(ctx.NUM(0).text), span(ctx))
        ctx.CHAR() != null -> Pattern.Char(CharLiterals.parseDirect(ctx.CHAR().text), span(ctx))
        ctx.CHAR_CODE() != null -> when (val c = CharLiterals.parseCode(ctx.CHAR_CODE().text)) {
            is ParsedNumber.Ok -> Pattern.Char(c.value, span(ctx))
            is ParsedNumber.Invalid -> Pattern.Invalid(c.reason, span(ctx))
        }

        ctx.NAME() != null && ctx.NAME().text == "_" && ctx.pattern() == null -> Pattern.Wildcard(span(ctx))
        // 模式位的 true/false 恒为 bool 字面量(与 3 是整数字面量拼写同理;
        // 模式语法只有字面量/变体名/绑定,值引用不进入模式;绑定同名用引号名)。
        ctx.NAME() != null && ctx.pattern() == null && ctx.NAME().text in setOf("true", "false")
        -> Pattern.Bool(ctx.NAME().text == "true", span(ctx))
        ctx.NAME() != null -> Pattern.Name(ctx.NAME().text, ctx.pattern()?.let { pattern(it) }, span(ctx))
        else -> Pattern.Wildcard(span(ctx))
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
    private fun numLit(raw: String, span: Span): StandardExpr =
        when (val n = NumberLiterals.parse(raw)) {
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

    /** 字符串字面量:解引失败(未知转义)落 UnsupportedExpr 点名。 */
    private fun stringLit(raw: String, span: Span): StandardExpr =
        unquote(raw)?.let { StringLit(it, span) }
            ?: UnsupportedExpr("字符串含未知转义(支持 \\n \\t \\r \\0 \\' \\\" \\\\)：$raw", span)

    private fun span(ctx: ParserRuleContext): Span = span(ctx.start)
    private fun span(token: Token): Span =
        Span(token.line, token.charPositionInLine, token.charPositionInLine + (token.text?.length ?: 0))
}
