package lumos.entry.lsp

import lumos.ast.ConstDecl
import lumos.ast.ContractDecl
import lumos.ast.DefConstDecl
import lumos.ast.EnumDecl
import lumos.ast.FunDecl
import lumos.ast.NamedType
import lumos.ast.SemaType
import lumos.ast.StaticValDecl
import lumos.ast.StructDecl
import lumos.ast.Symbol
import lumos.ast.TypeAst
import lumos.ast.VariantTypeDecl
import lumos.ast.Visibility
import lumos.ast.exportedVisibility
import lumos.recast.Action
import lumos.recast.Condition
import lumos.recast.FactStore
import lumos.recast.Pattern
import lumos.recast.Rule
import lumos.sema.Check
import lumos.sema.TypeDisplay
import lumos.standard.ast.CallExpr
import lumos.standard.ast.NameExpr
import lumos.standard.ast.NewExpr
import lumos.standard.ast.ResultExpr
import lumos.standard.ast.StringLit
import lumos.standard.ast.Program
import lumos.shared.diag.Span

/** 在单个 lumos 源文件前端 AST 上跑一条 find 规则,返回所有命中位置。 */
internal class MatchWalker(
    private val text: String,
    private val rule: Rule.Simple,
    private val checker: Check? = null,
) : StandardWalker() {

    private val hits = mutableListOf<Hit>()
    private val symbolVisibility = java.util.IdentityHashMap<Symbol, Visibility>()
    private var currentProgram: Program? = null

    fun run(program: Program): List<Hit> {
        hits.clear()
        symbolVisibility.clear()
        currentProgram = program
        buildVisibilityTable(program)
        program.decls.forEach { decl(it) }
        return hits.toList()
    }

    /** 从 checker 中把声明符号与可见性建表。 */
    private fun buildVisibilityTable(program: Program) {
        checker ?: return
        for (d in program.decls) {
            val sym = when (d) {
                is FunDecl -> checker.functions[d.name]
                is DefConstDecl -> checker.constants[d.name]
                is StaticValDecl -> checker.staticMembers[d.owner]?.get(d.name)
                is StructDecl -> checker.structs[d.name]
                is VariantTypeDecl -> checker.variants[d.name]?.firstOrNull()
                else -> program.typeSymbols[d.name]
            }
            if (sym != null) symbolVisibility[sym] = d.exportedVisibility
        }
    }

    private fun spanText(span: Span): String {
        val lines = text.split('\n')
        val line = lines.getOrNull(span.line - 1) ?: return ""
        val start = span.left
        val end = span.right.coerceAtMost(line.length)
        return if (end > start) line.substring(start, end) else ""
    }

    /** 判断给定符号/节点类型是否满足规则的 where 条件。 */
    private fun conditionsSatisfied(symbol: Symbol?, nodeType: String, autoFail: SemaType.Or? = null): Boolean {
        for (c in rule.conditions) {
            when (c) {
                is Condition.Kind -> {
                    if (c.kind != nodeType) return false
                }
                is Condition.Visibility -> {
                    if (symbol == null) return false
                    val vis = symbolVisibility[symbol]
                    val ok = when (c.visibility) {
                        "prv" -> vis == Visibility.Private
                        "pub" -> vis == Visibility.Public
                        else -> vis == Visibility.Package
                    }
                    if (!ok) return false
                }
                is Condition.File -> {
                    // 文件范围由调用方在路径层面过滤,此处默认通过
                }
                is Condition.Type -> {
                    if (symbol == null) return false
                    val typeStr = TypeDisplay.type(symbol.type)
                    if (typeStr != c.type) return false
                }
                is Condition.FactCondition -> {
                    // 语义事实条件：unknown 不视为 true，阻止变换适用
                    if (!FactStore.Default.isSatisfied(c.predicate, *c.args.toTypedArray())) return false
                }
                is Condition.Handled -> {
                    // autoFail == null 表示已在 or/as Result 消费位,视为 handled
                    if (autoFail != null) return false
                }
                is Condition.NotHandled -> {
                    // autoFail != null 表示需要自动 or fail,视为 not handled
                    if (autoFail == null) return false
                }
                is Condition.Expr -> {
                    // 留给后续
                }
            }
        }
        return true
    }

    /** 命中记录(先校验 where 条件)。 */
    private fun hit(span: Span, matchedText: String, symbol: Symbol?, nodeType: String, autoFail: SemaType.Or? = null) {
        if (!conditionsSatisfied(symbol, nodeType, autoFail)) return
        hits += Hit(span, matchedText, rule.action)
    }

    /** 判断名字是否匹配 pattern 的 name(单标识符模式时 nodeType 为 null)。 */
    private fun nameMatches(pattern: Pattern, actualName: String?): Boolean =
        when (pattern) {
            is Pattern.NodeType -> pattern.name == null || pattern.name == actualName
            is Pattern.StringLiteral -> false
        }

    // ---------- 表达式层 ----------

    override fun onNameExpr(e: NameExpr) {
        val name = e.symbol?.name ?: e.name
        when (rule.pattern) {
            is Pattern.NodeType -> {
                if (rule.pattern.nodeType == "NameExpr" && nameMatches(rule.pattern, name)) {
                    hit(e.span, name, e.symbol, "NameExpr")
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    override fun onCallExpr(e: CallExpr) {
        // call print:匹配调用表达式,callee 是 NameExpr 且名字匹配
        val callee = e.callee
        val calleeName = if (callee is NameExpr) callee.name else null
        when (rule.pattern) {
            is Pattern.NodeType -> {
                if (rule.pattern.nodeType == "call" && nameMatches(rule.pattern, calleeName)) {
                    val calleeSym = if (callee is NameExpr) callee.symbol else null
                    // CallExpr.span 可能不含 callee,优先用 callee 的 span 做精确替换
                    val targetSpan = if (callee is NameExpr) callee.span else e.span
                    val targetText = if (callee is NameExpr) callee.name else e.span.let { spanText(it) }
                    hit(targetSpan, targetText, calleeSym, "call", e.autoFail)
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    override fun onNewExpr(e: NewExpr) {
        when (rule.pattern) {
            is Pattern.NodeType -> {
                if (rule.pattern.nodeType == "NewExpr" && nameMatches(rule.pattern, e.typeName)) {
                    hit(e.span, e.typeName, null, "NewExpr")
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    override fun onResultExpr(e: ResultExpr) {
        when (rule.pattern) {
            is Pattern.NodeType -> {
                if (rule.pattern.nodeType == "ResultExpr" && nameMatches(rule.pattern, e.qualifier)) {
                    hit(e.span, e.qualifier, null, "ResultExpr")
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    override fun onStringLit(e: StringLit) {
        when (rule.pattern) {
            is Pattern.StringLiteral -> {
                if (rule.pattern.value == e.value) {
                    // StringLit.span 包括引号,调整为只覆盖引号内的内容,替换后保留引号
                    val innerSpan = Span(e.span.line, e.span.left + 1, e.span.right - 1)
                    hit(innerSpan, e.value, null, "StringLit")
                }
            }
            is Pattern.NodeType -> {}
        }
    }

    override fun type(t: TypeAst?) {
        if (t is NamedType) {
            when (rule.pattern) {
                is Pattern.NodeType -> {
                    if (rule.pattern.nodeType == "type" && nameMatches(rule.pattern, t.name)) {
                        hit(t.span, t.name, null, "type")
                    }
                }
                is Pattern.StringLiteral -> {}
            }
        }
        super.type(t)
    }

    // ---------- 声明层 ----------

    override fun onFunDecl(d: FunDecl) {
        // fun main / act main
        when (rule.pattern) {
            is Pattern.NodeType -> {
                val isFun = rule.pattern.nodeType in listOf("fun", "act")
                if (isFun && nameMatches(rule.pattern, d.name)) {
                    val sym = checker?.functions[d.name]
                    hit(d.span, d.name, sym, "fun")
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    override fun onStructDecl(d: StructDecl) {
        when (rule.pattern) {
            is Pattern.NodeType -> {
                if (rule.pattern.nodeType == "struct" && nameMatches(rule.pattern, d.name)) {
                    val sym = currentProgram?.typeSymbols[d.name]
                    hit(d.span, d.name, sym, "struct")
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    override fun onVariantTypeDecl(d: VariantTypeDecl) {
        when (rule.pattern) {
            is Pattern.NodeType -> {
                if (rule.pattern.nodeType == "variant" && nameMatches(rule.pattern, d.name)) {
                    val sym = currentProgram?.typeSymbols[d.name]
                    hit(d.span, d.name, sym, "variant")
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    override fun onEnumDecl(d: EnumDecl) {
        when (rule.pattern) {
            is Pattern.NodeType -> {
                if (rule.pattern.nodeType == "enum" && nameMatches(rule.pattern, d.name)) {
                    val sym = currentProgram?.typeSymbols[d.name]
                    hit(d.span, d.name, sym, "enum")
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    override fun onConstDecl(d: ConstDecl) {
        when (rule.pattern) {
            is Pattern.NodeType -> {
                if (rule.pattern.nodeType in listOf("val", "const") && nameMatches(rule.pattern, d.name)) {
                    val sym = checker?.constants[d.name]
                    hit(d.span, d.name, sym, "val")
                }
            }
            is Pattern.StringLiteral -> {}
        }
    }

    data class Hit(
        val span: Span,
        val matchedText: String,
        val action: Action?,
    )
}
