package lumos.recast

class DslVisitor : LumosRecastParserBaseVisitor<Any?>() {

    override fun visitProgram(ctx: LumosRecastParser.ProgramContext): List<Rule> =
        ctx.rule_().mapNotNull { visit(it) as? Rule } +
            ctx.rewriteRule().mapNotNull { visit(it) as? Rule }

    override fun visitRule(ctx: LumosRecastParser.RuleContext): Rule? {
        val pattern = visit(ctx.pattern()) as Pattern
        val action = ctx.action()?.let {
            val codeText = visit(it.code()) as String
            if (codeText == "delete") Action.Delete else Action.Replace(codeText)
        }
        val conditions = ctx.whereBlock()?.whereItem()?.map { c -> visit(c) as Condition } ?: emptyList()
        return Rule.Simple(pattern, action, conditions)
    }

    override fun visitRewriteRule(ctx: LumosRecastParser.RewriteRuleContext): Rule? {
        val name = ctx.NAME(0).text
        val target = ctx.NAME(1).text
        val b = ctx.rewriteBody()
        val body = mutableListOf<RewriteBodyItem>()
        b.matchClause().forEach { body += visit(it) as RewriteBodyItem }
        b.replaceClause().forEach { body += visit(it) as RewriteBodyItem }
        b.whereBlock().forEach { body += visit(it) as RewriteBodyItem }
        b.preserveClause().forEach { body += visit(it) as RewriteBodyItem }
        b.verifyClause().forEach { body += visit(it) as RewriteBodyItem }
        b.costClause().forEach { body += visit(it) as RewriteBodyItem }
        return Rule.Rewrite(name, target, body)
    }

    override fun visitMatchClause(ctx: LumosRecastParser.MatchClauseContext): RewriteBodyItem =
        RewriteBodyItem.Match(visit(ctx.pattern()) as Pattern)

    override fun visitReplaceClause(ctx: LumosRecastParser.ReplaceClauseContext): RewriteBodyItem =
        RewriteBodyItem.Replace(visit(ctx.pattern()) as Pattern)

    override fun visitWhereBlock(ctx: LumosRecastParser.WhereBlockContext): RewriteBodyItem =
        RewriteBodyItem.Where(ctx.whereItem().map { c -> visit(c) as Condition })

    override fun visitPreserveClause(ctx: LumosRecastParser.PreserveClauseContext): RewriteBodyItem =
        RewriteBodyItem.Preserve(ctx.NAME().text)

    override fun visitVerifyClause(ctx: LumosRecastParser.VerifyClauseContext): RewriteBodyItem =
        RewriteBodyItem.Verify(ctx.NAME().text)

    override fun visitCostClause(ctx: LumosRecastParser.CostClauseContext): RewriteBodyItem =
        RewriteBodyItem.Cost(ctx.STRING().text)

    override fun visitPattern(ctx: LumosRecastParser.PatternContext): Pattern {
        if (ctx.STRING() != null) {
            return Pattern.StringLiteral(ctx.STRING().text.removeSurrounding("\""))
        }
        if (ctx.TYPE() != null) {
            val nameToken = ctx.NAME()
            val name = nameToken?.text
            return Pattern.NodeType("type", name)
        }
        val nodeType = ctx.nodeType().NAME().text
        val nameToken = ctx.NAME()
        val name = nameToken?.text
        return Pattern.NodeType(nodeType, name)
    }

    override fun visitAction(ctx: LumosRecastParser.ActionContext): Action {
        if (ctx.RENAME() != null) return Action.Rename(ctx.NAME().text)
        if (ctx.INSERT() != null) {
            val at = ctx.NAME().text
            val text = ctx.code().text
            return Action.Insert(at, text)
        }
        val text = visit(ctx.code()) as String
        return if (text == "delete") Action.Delete else Action.Replace(text)
    }

    override fun visitCode(ctx: LumosRecastParser.CodeContext): String =
        if (ctx.STRING() != null) ctx.STRING().text.removeSurrounding("\"")
        else if (ctx.DELETE() != null) "delete"
        else ctx.NAME().text

    override fun visitWhereItem(ctx: LumosRecastParser.WhereItemContext): Condition {
        if (ctx.FILE() != null) return Condition.File(ctx.STRING().text)
        if (ctx.KIND() != null) return Condition.Kind(ctx.NAME().text)
        if (ctx.TYPE() != null) {
            val tr = ctx.typeRef()
            val t = if (tr.STRING() != null) tr.STRING().text.removeSurrounding("\"") else tr.NAME().text
            return Condition.Type(t)
        }
        if (ctx.VISIBILITY() != null) return Condition.Visibility(ctx.NAME().text)
        if (ctx.NOT() != null) return Condition.NotHandled
        if (ctx.HANDLED() != null) return Condition.Handled
        if (ctx.expr() != null) {
            val e = ctx.expr()
            val op = e.EQ()?.text ?: e.NEQ()?.text ?: ""
            return Condition.Expr(e.NAME().text, op, e.STRING().text)
        }
        throw IllegalStateException("Unknown where item: ${ctx.text}")
    }
}
