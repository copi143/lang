package lumos.lsp

import lumos.ast.*
import lumos.ast.Decl
import lumos.ast.Expr
import lumos.ast.NamedType
import lumos.ast.TypeAst
import lumos.ast.standard.*
import lumos.diag.CompileError
import lumos.diag.DiagnosticBag
import lumos.diag.Severity
import lumos.diag.Span
import lumos.parse.Load
import lumos.sema.Check
import lumos.sema.TypeDisplay

/**
 * 符号查询(textDocument/hover 与 textDocument/definition)。
 *
 * 与语义高亮同构:Load+Check 成功时遍历 AST,收集名字引用(NameExpr /
 * NameLValue 携带 Check 回填的 symbol,遮蔽天然正确;NamedType 走类型表),
 * 找覆盖光标的那个。跳转经 Symbol.declSpan/declFile 定位(use 依赖的声明
 * 跳到其自身文件)。Check 失败(语法/语义错误)时返回 null——悬停与跳转
 * 不对残缺代码做猜测。
 */
object SymbolQuery {

    /** 名字引用:1 基行、0 基码点列、文本与解析出的符号。 */
    data class NameRef(val line: Int, val col: Int, val text: String, val symbol: lumos.ast.Symbol?)

    fun hover(text: String, fileName: String, line: Int, colU16: Int): String? {
        val ref = refAt(text, fileName, line, colU16) ?: return null
        val sym = ref.symbol ?: return null
        return TypeDisplay.symbol(sym)
    }

    /** 声明位置(声明文件路径 + 1 基 span);null = 光标不在名字上或符号无位置。 */
    fun definition(text: String, fileName: String, line: Int, colU16: Int): Pair<String, Span>? {
        val ref = refAt(text, fileName, line, colU16) ?: return null
        val sym = ref.symbol ?: return null
        val span = sym.declSpan
        if (span == Span.none) return null
        return (sym.declFile ?: fileName) to span
    }

    // ---------- 命中查找 ----------

    internal fun refAt(text: String, fileName: String, line0: Int, colU16: Int): NameRef? {
        val refs = collect(text, fileName) ?: return null
        val lines = text.split('\n')
        val lineText = lines.getOrNull(line0) ?: return null
        val line1 = line0 + 1
        // LSP UTF-16 列 -> 码点列(与 Span.col 同基)。
        val cp = utf16ToCodepoint(lineText, colU16)
        // 名字 token 的码点起点 ≤ 光标 < 起点+长度;按最长命中取(引用重叠时优先)。
        return refs.filter { it.line == line1 && it.col <= cp && cp < it.col + it.text.length }
            .maxByOrNull { it.text.length }
    }

    /** LSP UTF-16 列 -> 码点列(与 Span.col 同基)。 */
    private fun utf16ToCodepoint(line: String, u16: Int): Int {
        var cp = 0
        var u = 0
        while (u < u16 && u < line.length) {
            val c = line[u]
            u += if (c.isHighSurrogate() && u + 1 < line.length && line[u + 1].isLowSurrogate()) 2 else 1
            cp++
        }
        return cp
    }

    /** Check 失败返回 null;成功返回全部名字引用。 */
    internal fun collect(text: String, fileName: String): List<NameRef>? {
        val bag = DiagnosticBag()
        val program = try {
            Load.load(text, fileName, bag)
        } catch (_: Exception) {
            return null
        }
        if (bag.all.any { it.severity == Severity.Error }) return null
        val checked = try {
            Check(bag).check(program)
        } catch (_: Exception) {
            return null
        }
        if (bag.all.any { it.severity == Severity.Error }) return null

        val out = mutableListOf<NameRef>()
        val lines = text.split('\n')
        fun nameOf(span: Span): String? {
            val t = lines.getOrNull(span.line - 1) ?: return null
            val limit = t.codePointCount(0, t.length)
            if (span.col >= limit) return null
            val start16 = t.offsetByCodePoints(0, span.col)
            var end16 = start16
            while (end16 < t.length && (t[end16].isLetterOrDigit() || t[end16] == '_')) end16++
            return if (end16 > start16) t.substring(start16, end16) else null
        }

        fun add(span: Span, symbol: lumos.ast.Symbol?) {
            if (symbol == null) return
            val name = nameOf(span) ?: return
            out += NameRef(span.line, span.col, name, symbol)
        }

        val w = Collector(::add, checked.typeSymbols)
        checked.decls.forEach(w::decl)
        return out
    }

    /** 与 SemanticHighlight.Walker 同构的收集器(两处遍历需随新节点同步)。 */
    private class Collector(
        private val add: (Span, lumos.ast.Symbol?) -> Unit,
        private val typeSymbols: Map<String, lumos.ast.Symbol>,
    ) {

        fun type(t: TypeAst?) {
            if (t is NamedType) add(t.span, typeSymbols[t.name])
        }

        fun block(b: Block) = b.stmts.forEach(::stmt)

        fun stmt(s: Stmt) {
            when (s) {
                is BindStmt -> {
                    type(s.type); expr(s.value)
                }

                is AssignStmt -> {
                    lvalue(s.target); expr(s.value)
                }

                is IfStmt -> {
                    expr(s.cond); block(s.thenBlock); s.elseBlock?.let(::block)
                }

                is WhileStmt -> {
                    expr(s.cond); block(s.body)
                }

                is ForStmt -> {
                    expr(s.start); s.end?.let(::expr); block(s.body)
                }

                is ReturnStmt -> s.value?.let(::expr)
                is LeaveStmt -> s.value?.let(::expr)
                is ExprStmt -> expr(s.expr)
                else -> {}
            }
        }

        private fun lvalue(lv: LValue) {
            when (lv) {
                is NameLValue -> add(lv.span, lv.symbol)
                is FieldLValue -> lvalue(lv.receiver)
                is IndexLValue -> {
                    lvalue(lv.receiver); expr(lv.index)
                }

                is DerefLValue -> expr(lv.expr)
                else -> {}
            }
        }

        fun expr(e: Expr) {
            val se = e as? StandardExpr ?: return
            when (se) {
                is NameExpr -> add(se.span, se.symbol)
                is BinaryExpr -> {
                    expr(se.left); expr(se.right)
                }

                is BitNotExpr -> expr(se.inner)
                is UnaryMinus -> expr(se.inner)
                is CastExpr -> {
                    expr(se.inner); type(se.target)
                }

                is NewExpr -> add(se.span, typeSymbols[se.typeName])
                is FieldExpr -> expr(se.receiver)
                is IndexExpr -> {
                    expr(se.receiver); expr(se.index)
                }

                is CallExpr -> {
                    expr(se.callee); se.args.forEach(::expr)
                }

                is ArrayLit -> se.elements.forEach(::expr)
                is GroupExpr -> expr(se.inner)
                is WrapExpr -> expr(se.inner)
                is MatchExpr -> {
                    expr(se.scrutinee)
                    se.arms.forEach { arm -> expr(arm.result) }
                }

                is CatchExpr -> {
                    expr(se.left); expr(se.right)
                }

                is IfExpr -> {
                    expr(se.cond); block(se.thenBlock); se.elseBlock?.let(::block)
                }

                is BlockExpr -> block(se.block)
                is FailExpr -> se.value?.let(::expr)
                is LambdaExpr -> {
                    se.params.forEach { type(it.second) }
                    block(se.body)
                    se.tailExpr?.let(::expr)
                }

                else -> {}
            }
        }

        fun decl(d: Decl) {
            when (d) {
                is FunDecl -> {
                    d.params.forEach { type(it.type) }
                    type(d.returnType)
                    block(d.body)
                }

                is StructDecl -> d.fields.forEach { type(it.type) }
                is VariantTypeDecl -> d.variants.forEach { type(it.payload) }
                is EnumDecl -> {
                    d.columns.forEach { type(it.type) }
                    d.rows.forEach { row -> row.values.forEach(::expr) }
                }

                is DefConstDecl -> {
                    type(d.type); expr(d.value)
                }

                else -> {}
            }
        }
    }
}
