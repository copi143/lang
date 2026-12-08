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

    /** 调用实参:位置实参(表达式)或命名实参(name = expr → NamedArgExpr 包装)。 */
    private fun callArg(ctx: LumosParser.CallArgContext): StandardExpr =
        if (ctx.NAME() != null) {
            lumos.standard.ast.NamedArgExpr(ctx.NAME().text, expr(ctx.freeExpr()!!.expr()), span(ctx))
        } else {
            expr(ctx.freeExpr()!!.expr())
        }

    private fun annotations(list: List<LumosParser.AnnotationContext>): List<Modifier> =
        list.map { a ->
            // 实参与调用实参同文法:值参(表达式,按序)在前、命名参在后;
            // @env 的绑定(name: Type)是形参声明,单列。种类核对在 Check
            // (折常量后按注解核对,见 docs/system-programming.md §2.1)。
            // 注解上下文里 NAME() 直接子只存在于命名参(位置表达式的 NAME
            // 嵌在 expr 内),据此区分两族。
            val values = a.annotationArg().filter { it.envBind() == null && it.NAME() == null }
                .map { arg -> expr(arg.expr()!!) }
            val named = a.annotationArg().filter { it.NAME() != null }.map { na ->
                lumos.standard.ast.NamedArgExpr(na.NAME().text, expr(na.expr()!!), span(na))
            }
            Modifier(
                name = a.NAME().text,
                args = a.annotationArg().mapNotNull { it.envBind() }.map { EnvBind(it.NAME().text, type(it.type()), span(it)) },
                values = values,
                named = named,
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
            isRuntime = !isFfi && annotations.any { it.name == "runtime" && it.values.isEmpty() },
            runtimePath = if (isFfi) null else annotations.firstOrNull { it.name == "runtime" }?.constPath,
            memLocal = !isFfi && annotations.any { it.name == "mem" && it.constString == "local" },
            memStack = !isFfi && annotations.any { it.name == "mem" && it.constString == "stack" },
            memRegion = !isFfi && annotations.any { it.name == "mem" && it.constString == "region" },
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

    /** 统一绑定块(块位):stmt 序列原样,参数哨兵与箭头标记透传(Check 裁决:
     *  块位 params 必须为空,空参数哨兵是冗余箭头 lint)。 */
    private fun block(ctx: LumosParser.BraceBlockContext): Block = Block(
        ctx.braceBody().stmt().map { stmt(it) },
        span(ctx),
        params = ctx.lambdaParams()?.lambdaParam()?.map { lambdaParam(it) } ?: emptyList(),
        hasArrow = ctx.ARROW() != null,
    )

    /** 函数体:块原样;`= expr` 严格展开为 { return expr }(糖在此消化,下游零改动)。 */
    private fun fnBody(ctx: LumosParser.FnBodyContext): Block =
        if (ctx.braceBlock() != null) block(ctx.braceBlock())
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
                    val body = block(ws.braceBlock())
                    PinStmt(name, body, span(ws))
                }
                ws.ASSIGN() != null ->
                    // with x = pin expr { ... } - 第一版暂不支持
                    UnsupportedStmt("with x = pin expr 第一版未实现", span(ws))
                else -> {
                    // with RngEnv#{seed = 42} { ... } —— env 遮蔽
                    WithEnvStmt(expr(ws.expr()), block(ws.braceBlock()), span(ws))
                }
            }
        }
        ctx.ifStmt() != null -> ifStmt(ctx.ifStmt())
        ctx.forStmt() != null -> ForStmt(
            ctx.forStmt().NAME().text,
            expr(ctx.forStmt().headExpr(0).expr()),
            ctx.forStmt().headExpr().getOrNull(1)?.let { expr(it.expr()) },
            block(ctx.forStmt().braceBlock()),
            ctx.forStmt().label()?.NAME()?.text,
            span(ctx),
        )

        ctx.whileStmt() != null -> WhileStmt(
            expr(ctx.whileStmt().headExpr().expr()),
            block(ctx.whileStmt().braceBlock()),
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
            ctx.braceBlock().size > 1 -> block(ctx.braceBlock(1))
            else -> null
        }
        return IfStmt(expr(ctx.headExpr().expr()), block(ctx.braceBlock(0)), elseBlock, span(ctx))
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
            acc = CatchExpr(acc, bindBareBlock(expr(rhs.expr())), span(ctx.OR(i).symbol), bind)
        }
        return acc
    }

    /** 绑定结构的花括号豁免:or 右侧块(隐式 e 的作用域)与 match 臂结果块
     *  绑定到前面的语法结构,不是裸块——bare 降级;分组/包装隔层的仍算裸块。 */
    private fun bindBareBlock(e: StandardExpr): StandardExpr =
        if (e is BlockExpr && e.bare) BlockExpr(e.block, e.span) else e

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
                // 尾随 lambda:并入调用实参表末尾(先判 lambda——lambdaParam 的
                // type/label 的 NAME 会误中下方按 op.type()/op.NAME() 的分支)。
                // 无调用前缀时(`f { ... }`)合成零参调用;`f(x) { ... }` 追加到末尾。
                op.braceBlock() != null -> {
                    val lam = lambdaExpr(
                        op.braceBlock(),
                        op.label()?.NAME()?.text,
                        annotations(op.annotation()),
                    )
                    when (acc) {
                        is CallExpr -> acc.also { it.args = it.args + lam }
                        else -> CallExpr(acc, listOf(lam), span(op))
                    }
                }
                op.NAME() != null -> FieldExpr(acc, op.NAME().text, span(op), span(op.NAME().symbol))
                op.argList() != null -> CallExpr(acc, op.argList().callArg().map { callArg(it) }, span(op))
                op.freeExpr() != null -> IndexExpr(acc, expr(op.freeExpr().expr()), span(op))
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
                op.LBRACK() != null && op.RBRACK() != null && op.freeExpr() == null -> DerefExpr(acc, span(op))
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
            val exprs = tec.freeExpr().map { expr(it.expr()) }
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

        ctx.MUT() != null -> MutNewExpr(expr(ctx.freeExpr().expr()), span(ctx))

        ctx.NUM() != null -> numLit(ctx.NUM().text, span(ctx))
        ctx.STRING() != null -> stringLit(ctx.STRING().text, span(ctx))
        ctx.CHAR() != null -> CharLit(CharLiterals.parseDirect(ctx.CHAR().text), span(ctx))
        ctx.CHAR_CODE() != null -> when (val c = CharLiterals.parseCode(ctx.CHAR_CODE().text)) {
            is ParsedNumber.Ok -> CharLit(c.value, span(ctx))
            is ParsedNumber.Invalid -> UnsupportedExpr(c.reason, span(ctx))
        }

        // true/false 软关键字化(TRUE/FALSE 专词退役):表达式位走名字解析
        // (内建常量,预导入别名 true/false = %%logic.true/false,用户可 shadow)。
        // #[ 只构造数组(有序列表);Map 字面量走裸 #{...} 门面。
        ctx.arrayLit() != null -> ArrayLit(
            ctx.arrayLit().NAME()?.text,
            ctx.arrayLit().freeExpr().map { expr(it.expr()) },
            span(ctx),
        )
        ctx.matchExpr() != null -> matchExpr(ctx.matchExpr())
        ctx.ifExpr() != null -> ifExpr(ctx.ifExpr())
        // while/for 表达式形态:产出 Void(禁止使用标记,Check 门控)。
        ctx.whileExpr() != null -> WhileExpr(expr(ctx.whileExpr().headExpr().expr()), block(ctx.whileExpr().braceBlock()), span(ctx))
        ctx.forExpr() != null -> ForExpr(
            ctx.forExpr().NAME().text,
            expr(ctx.forExpr().headExpr(0).expr()),
            ctx.forExpr().headExpr(1)?.let { expr(it.expr()) },
            block(ctx.forExpr().braceBlock()),
            span(ctx),
        )
        ctx.FAIL() != null -> FailExpr(ctx.expr()?.let { expr(it) }, span(ctx))
        ctx.LSHARPLBRACE() != null && ctx.qualifiedName() != null -> NewExpr(
            // 构造形态:qualifiedName[...]#{...}(DCOLON 前缀的成员经点接名解析)。
            ctx.qualifiedName().text,
            ctx.fieldInit().map { it.NAME().text to expr(it.freeExpr().expr()) },
            span(ctx),
            typeArgs = ctx.type().map { type(it) },
        )
        // Map 字面量(键值映射门面):裸 #{k: v, ...},空表 #{}。
        ctx.LSHARPLBRACE() != null -> MapLit(
            ctx.mapEntry().map { me -> expr(me.freeExpr(0).expr()) to expr(me.freeExpr(1).expr()) },
            span(ctx),
        )

        ctx.freeExpr() != null -> GroupExpr(expr(ctx.freeExpr().expr()), span(ctx))
        // 裸块(不绑定任何语法结构):Check 点名拒绝——立即求值块走 run { -> ... }。
        ctx.braceBlock() != null -> BlockExpr(block(ctx.braceBlock()), span(ctx), bare = true)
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

    /** 统一绑定块(lambda 位):参数哨兵即 lambda 参数;braceBody 的 stmt* 贪婪
     *  吞掉末尾表达式——与块值语义一致,把最后一个 ExprStmt 还原为尾表达式。 */
    private fun lambdaExpr(
        ctx: LumosParser.BraceBlockContext,
        label: String?,
        annotations: List<Modifier> = emptyList(),
    ): StandardExpr {
        val params = ctx.lambdaParams()?.lambdaParam()?.map { lambdaParam(it) } ?: emptyList()
        val parsedStmts = ctx.braceBody().stmt().map { stmt(it) }
        val tailExpr = (parsedStmts.lastOrNull() as? ExprStmt)?.expr
        val bodyStmts = if (tailExpr != null) parsedStmts.dropLast(1) else parsedStmts
        return LambdaExpr(
            params, Block(bodyStmts, span(ctx)), tailExpr, span(ctx),
            label = label, annotations = annotations,
            hasArrow = ctx.ARROW() != null,
        )
    }

    private fun lambdaParam(ctx: LumosParser.LambdaParamContext): Pair<String, TypeAst?> {
        return ctx.NAME().text to ctx.type()?.let { type(it) }
    }

    private fun ifExpr(ctx: LumosParser.IfExprContext): IfExpr {
        val elseBlock = when {
            ctx.ifExpr() != null -> Block(
                listOf(ExprStmt(ifExpr(ctx.ifExpr()), span(ctx.ifExpr()))), span(ctx.ifExpr())
            )

            ctx.braceBlock().size > 1 -> block(ctx.braceBlock(1))
            else -> null
        }
        return IfExpr(expr(ctx.headExpr().expr()), block(ctx.braceBlock(0)), elseBlock, span(ctx))
    }

    private fun matchExpr(ctx: LumosParser.MatchExprContext): StandardExpr = MatchExpr(
        expr(ctx.headExpr().expr()),
        ctx.matchArm().map { arm ->
            val alts = arm.pattern().map { pattern(it) }
            val p = if (alts.size == 1) alts[0] else Pattern.Or(alts, span(arm))
            // expr(0) = 守卫(若有 IF),末位 = 臂值。
            val exprs = arm.expr()
            MatchArm(p, bindBareBlock(expr(exprs.last())), span(arm), if (exprs.size > 1) expr(exprs.first()) else null)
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
