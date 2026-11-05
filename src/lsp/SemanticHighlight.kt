package lumos.lsp

import lumos.ast.Decl
import lumos.ast.EnumDecl
import lumos.ast.Expr
import lumos.ast.FunDecl
import lumos.ast.FunSymbol
import lumos.ast.BuiltinSymbol
import lumos.ast.ConstSymbol
import lumos.ast.DefConstDecl
import lumos.ast.LocalSymbol
import lumos.ast.MarkSymbol
import lumos.ast.NamedType
import lumos.ast.ParamSymbol
import lumos.ast.Pattern
import lumos.ast.StructDecl
import lumos.ast.StructSymbol
import lumos.ast.Symbol
import lumos.ast.TypeAst
import lumos.ast.VariantDecl
import lumos.ast.VariantSymbol
import lumos.ast.VariantTypeDecl
import lumos.ast.VariantTypeSymbol
import lumos.ast.standard.AssignStmt
import lumos.ast.standard.BindStmt
import lumos.ast.standard.Block
import lumos.ast.standard.BlockExpr
import lumos.ast.standard.BinaryExpr
import lumos.ast.standard.CallExpr
import lumos.ast.standard.CastExpr
import lumos.ast.standard.CatchExpr
import lumos.ast.standard.DerefLValue
import lumos.ast.standard.ExprStmt
import lumos.ast.standard.FailExpr
import lumos.ast.standard.FieldExpr
import lumos.ast.standard.FieldLValue
import lumos.ast.standard.ForStmt
import lumos.ast.standard.GroupExpr
import lumos.ast.standard.IfExpr
import lumos.ast.standard.IfStmt
import lumos.ast.standard.IndexExpr
import lumos.ast.standard.IndexLValue
import lumos.ast.standard.LValue
import lumos.ast.standard.LambdaExpr
import lumos.ast.standard.LeaveStmt
import lumos.ast.standard.MatchExpr
import lumos.ast.standard.NameExpr
import lumos.ast.standard.NameLValue
import lumos.ast.standard.ArrayLit
import lumos.ast.standard.NewExpr
import lumos.ast.standard.ReturnStmt
import lumos.ast.standard.StandardExpr
import lumos.ast.standard.Stmt
import lumos.ast.standard.ResultExpr
import lumos.ast.standard.UnaryMinus
import lumos.ast.standard.WhileStmt
import lumos.ast.standard.WrapExpr
import lumos.diag.CompileError
import lumos.diag.DiagnosticBag
import lumos.parse.Load
import lumos.parse.LumosLexer
import lumos.sema.Check
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.Token

/**
 * 语义高亮(textDocument/semanticTokens)。
 *
 * 两层合成,语义层覆盖词法层:
 * 1. 词法层永远可用(残缺代码也能高亮):关键字/字符串/数字/注释直接按词法规则分类;
 *    NAME 按前驱 token 定位声明名(fun/struct/val/for 后)与字段访问(. 后)、限定名(:: 后)。
 * 2. 语义层在 Load+Check 成功时叠加:Check 填好的 NameExpr/NameLValue.symbol 精确分类
 *    引用(局部变量/参数/函数/变体,天然处理遮蔽),NamedType 覆盖类型位置,
 *    NewExpr/ResultExpr/Pattern.Name 覆盖构造点与 match 模式。
 *
 * ANTLR 行列(1 基行、码点列)与 token 文本长度统一换算成 LSP 的 UTF-16 码元。
 */
object SemanticHighlight {
    val tokenTypes = listOf(
        "comment", "keyword", "string", "number", "type", "function",
        "variable", "parameter", "property", "enumMember",
    )
    val tokenModifiers = listOf("declaration", "builtin")

    private const val T_COMMENT = 0
    private const val T_KEYWORD = 1
    private const val T_STRING = 2
    private const val T_NUMBER = 3
    private const val T_TYPE = 4
    private const val T_FUNCTION = 5
    private const val T_VARIABLE = 6
    private const val T_PARAMETER = 7
    private const val T_PROPERTY = 8
    private const val T_ENUM_MEMBER = 9
    private const val M_DECLARATION = 1
    private const val M_BUILTIN = 2

    /** 一条高亮:行(0 基)、列(UTF-16 码元)、长度(UTF-16)、类型、修饰位。 */
    private class Hit(val line: Int, val col: Int, val len: Int, val type: Int, val mods: Int)

    fun compute(text: String, fileName: String): List<Int> {
        val lines = text.split('\n')

        /** ANTLR 码点列 -> LSP UTF-16 列。 */
        fun col16(line1: Int, colCp: Int): Int {
            val lineText = lines.getOrNull(line1 - 1) ?: return colCp
            val limit = lineText.codePointCount(0, lineText.length)
            return lineText.offsetByCodePoints(0, colCp.coerceIn(0, limit))
        }

        val hits = LinkedHashMap<String, Hit>()
        fun put(line1: Int, colCp: Int, len16: Int, type: Int, mods: Int) {
            if (len16 <= 0 || type < 0) return
            hits["$line1:$colCp"] = Hit(line1 - 1, col16(line1, colCp), len16, type, mods)
        }

        val nameTokens = lexPass(text, fileName, ::put)
        semanticPass(text, fileName, nameTokens, ::put)

        val sorted = hits.values.sortedWith(compareBy({ it.line }, { it.col }))
        val out = mutableListOf<Int>()
        var prevLine = 0
        var prevCol = 0
        for (h in sorted) {
            val dl = h.line - prevLine
            val dc = if (dl == 0) h.col - prevCol else h.col
            out += listOf(dl, dc, h.len, h.type, h.mods)
            prevLine = h.line
            prevCol = h.col
        }
        return out
    }

    // ---------- 词法层 ----------

    private class NameToken(val line: Int, val col: Int, val text: String)

    private fun lexPass(text: String, fileName: String, put: (Int, Int, Int, Int, Int) -> Unit): List<NameToken> {
        val lexer = LumosLexer(CharStreams.fromString(text, fileName))
        lexer.removeErrorListeners()
        val names = mutableListOf<NameToken>()
        var prevType = Token.EOF
        var prevText = ""
        var lastName: Triple<Int, Int, Int>? = null
        while (true) {
            val t = lexer.nextToken()
            if (t.type == Token.EOF) break
            val type = t.type
            val line = t.line
            val col = t.charPositionInLine
            val tokText = t.text ?: ""
            when (type) {
                LumosLexer.LINE_COMMENT, LumosLexer.BLOCK_COMMENT -> put(line, col, tokText.length, T_COMMENT, 0)
                LumosLexer.STRING, LumosLexer.CHAR, LumosLexer.CHAR_CODE -> put(line, col, tokText.length, T_STRING, 0)
                LumosLexer.INT, LumosLexer.FLOAT, LumosLexer.RADIX_INT -> put(line, col, tokText.length, T_NUMBER, 0)
                LumosLexer.ADDR -> put(line, col, tokText.length, T_TYPE, 0)
                LumosLexer.LSHARPBRACK, LumosLexer.LSHARPLBRACE -> {
                    // 构造标记;紧邻其前的 NAME 是类型名(i32#[…] / S#{…}),补标类型色。
                    lastName?.let { (l, c, n) -> put(l, c, n, T_TYPE, 0) }
                    put(line, col, tokText.length, T_KEYWORD, 0)
                }
                LumosLexer.AT -> {
                    // 循环标签:`name@for` 的声明名字紧跟 AT 之前;break@name 的引用在 AT 之后。
                    if (prevType == LumosLexer.NAME) lastName?.let { (l, c, n) -> put(l, c, n, T_FUNCTION, 0) }
                    put(line, col, tokText.length, T_KEYWORD, 0)
                }
                LumosLexer.NAME -> {
                    names += NameToken(line, col, tokText)
                    lastName = Triple(line, col, tokText.length)
                    val (ty, mods) = when {
                        prevType == LumosLexer.AT -> T_FUNCTION to 0
                        prevText == "." || prevText == "::" -> T_PROPERTY to 0
                        prevType == LumosLexer.FUN || prevType == LumosLexer.ACT || prevType == LumosLexer.DEF ->
                            T_FUNCTION to M_DECLARATION
                        prevType == LumosLexer.STRUCT || prevType == LumosLexer.VARIANT ||
                            prevType == LumosLexer.ENUM || prevType == LumosLexer.MARK -> T_TYPE to M_DECLARATION
                        prevType == LumosLexer.VAL || prevType == LumosLexer.VAR || prevType == LumosLexer.MUT ||
                            prevType == LumosLexer.FOR -> T_VARIABLE to M_DECLARATION
                        else -> -1 to 0
                    }
                    put(line, col, tokText.length, ty, mods)
                }
                else -> if (type in KEYWORDS) put(line, col, tokText.length, T_KEYWORD, 0)
            }
            if (t.channel != LumosLexer.HIDDEN && t.type != LumosLexer.NL) {
                prevType = type
                prevText = tokText
            }
        }
        return names
    }

    private val KEYWORDS = setOf(
        LumosLexer.USE, LumosLexer.DEF, LumosLexer.FUN, LumosLexer.ACT,
        LumosLexer.VAL, LumosLexer.VAR, LumosLexer.MUT,
        LumosLexer.STRUCT, LumosLexer.VARIANT, LumosLexer.ENUM, LumosLexer.MARK,
        LumosLexer.IF, LumosLexer.ELSE, LumosLexer.FOR, LumosLexer.WHILE, LumosLexer.IN,
        LumosLexer.MATCH, LumosLexer.RETURN, LumosLexer.BREAK, LumosLexer.CONTINUE, LumosLexer.FAIL,
        LumosLexer.WRAP, LumosLexer.WITH, LumosLexer.PIN, LumosLexer.LEAVE,
        LumosLexer.TRUE, LumosLexer.FALSE, LumosLexer.AS, LumosLexer.TO,
        LumosLexer.BITCAST, LumosLexer.OR,
    )

    // ---------- 语义层 ----------

    /** 前端 AST walker:互递归方法收每个名字位置与类型位置,按 Check 解析结果分类。 */
    private class Walker(
        nameTokens: List<NameToken>,
        private val variantNames: Set<String>,
        private val put: (Int, Int, Int, Int, Int) -> Unit,
    ) {
        private val nameLen = nameTokens.associate { "${it.line}:${it.col}" to it.text.length }

        private fun mark(line: Int, col: Int, type: Int, mods: Int = 0) {
            val len = nameLen["$line:$col"] ?: return
            put(line, col, len, type, mods)
        }

        fun type(t: TypeAst?) {
            when (t) {
                is NamedType -> {
                    mark(t.span.line, t.span.col, T_TYPE)
                    t.args.forEach(::type)
                }
                is lumos.ast.ParenType -> type(t.inner)
                is lumos.ast.PtrType -> type(t.inner)
                is lumos.ast.SliceType -> type(t.inner)
                is lumos.ast.ArrayType -> type(t.inner)
                is lumos.ast.AddrType -> type(t.inner)
                is lumos.ast.OrType -> {
                    type(t.ok); type(t.err)
                }
                is lumos.ast.FunType -> {
                    t.params.forEach(::type); type(t.ret)
                }
                is lumos.ast.ActType -> {
                    t.params.forEach(::type); type(t.ret)
                }
                else -> {}
            }
        }

        private fun symbolAt(sym: Symbol?, line: Int, col: Int) {
            val (ty, mods) = when (sym) {
                is FunSymbol -> T_FUNCTION to 0
                is BuiltinSymbol -> T_FUNCTION to M_BUILTIN
                is ParamSymbol -> T_PARAMETER to 0
                is LocalSymbol -> T_VARIABLE to 0
                is VariantSymbol -> T_ENUM_MEMBER to 0
                is StructSymbol, is VariantTypeSymbol, is MarkSymbol -> T_TYPE to 0
                is ConstSymbol -> T_VARIABLE to 0
                null -> return
            }
            mark(line, col, ty, mods)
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
                is NameLValue -> symbolAt(lv.symbol, lv.span.line, lv.span.col)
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
                is NameExpr -> symbolAt(se.symbol, se.span.line, se.span.col)
                is BinaryExpr -> {
                    expr(se.left); expr(se.right)
                }
                is UnaryMinus -> expr(se.inner)
                is CastExpr -> {
                    expr(se.inner); type(se.target)
                }
                is FieldExpr -> expr(se.receiver)
                is IndexExpr -> {
                    expr(se.receiver); expr(se.index)
                }
                is CallExpr -> {
                    expr(se.callee); se.args.forEach(::expr)
                }
                is NewExpr -> mark(se.span.line, se.span.col, T_TYPE)
                is ArrayLit -> se.elements.forEach(::expr)
                is GroupExpr -> expr(se.inner)
                is WrapExpr -> expr(se.inner)
                is ResultExpr -> mark(se.span.line, se.span.col, T_TYPE)
                is MatchExpr -> {
                    expr(se.scrutinee)
                    se.arms.forEach { arm ->
                        pattern(arm.pattern)
                        expr(arm.result)
                    }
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

        private fun pattern(p: Pattern) {
            when (p) {
                is Pattern.Name -> if (p.name in variantNames) mark(p.span.line, p.span.col, T_ENUM_MEMBER)
                is Pattern.Result -> pattern(p.inner)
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

    private fun semanticPass(
        text: String,
        fileName: String,
        nameTokens: List<NameToken>,
        put: (Int, Int, Int, Int, Int) -> Unit,
    ) {
        val bag = DiagnosticBag()
        val program = try {
            Load.load(text, fileName, bag).also { Check(bag).check(it) }
        } catch (_: CompileError) {
            return // 语义层缺席,只保留词法高亮
        }
        // 顶层名全局唯一;变体/表行名进全局集合(match 模式与裸变体引用按名命中)。
        val variantNames = mutableSetOf<String>()
        for (decl in program.decls) when (decl) {
            is VariantTypeDecl -> decl.variants.forEach { variantNames += it.name }
            is EnumDecl -> decl.rows.forEach { variantNames += it.name }
            else -> {}
        }
        Walker(nameTokens, variantNames, put).let { w -> program.decls.forEach(w::decl) }
    }
}
