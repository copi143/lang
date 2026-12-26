package lumos.entry.lsp

import lumos.ast.*
import lumos.standard.ast.*
import lumos.shared.diag.DiagnosticBag
import lumos.shared.fs.FileSystem
import lumos.shared.fs.InMemoryFileSystem
import lumos.parse.LumosLexer
import lumos.sema.Unions
import lumos.shared.QuotedNames
import lumos.shared.MultiLineStrings
import lumos.shared.diag.Span
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.Token

/**
 * 语义高亮(textDocument/semanticTokens)。
 *
 * 两层合成，语义层覆盖词法层:
 * 1. 词法层永远可用(残缺代码也能高亮):关键字/字符串/数字/注释直接按词法规则分类;
 *    NAME 按前驱 token 定位声明名(fun/struct/val/for 后)与字段访问(. 后)、限定名(:: 后)。
 * 2. 语义层在 Load+Check 成功时叠加:Check 填好的 NameExpr/NameLValue.symbol 精确分类
 *    引用(局部变量/参数/函数/变体，天然处理遮蔽),NamedType 覆盖类型位置,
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
    private val LINE_BREAKS = Regex("\\r\\n|\\r|\\n")

    /** 一条高亮：行(0 基)、列(UTF-16 码元)、长度(UTF-16)、类型、修饰位。 */
    private class Hit(val line: Int, val col: Int, val len: Int, val type: Int, val mods: Int)

    fun compute(text: String, fileName: String, fs: FileSystem = InMemoryFileSystem()): List<Int> {
        val lines = text.split('\n')

        val hits = LinkedHashMap<String, Hit>()
        fun put(line1: Int, colCp: Int, len16: Int, type: Int, mods: Int) {
            if (len16 <= 0 || type < 0) return
            hits["$line1:$colCp"] = Hit(line1 - 1, lines.col16(line1, colCp), len16, type, mods)
        }

        val nameTokens = lexPass(text, fileName, ::put)
        semanticPass(text, fileName, nameTokens, ::put, fs)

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
        // 引号名字保留 QNAME 原貌:着色长度按原始文本(编译路径会在词法层改写为 NAME)。
        lexer.unfoldQuotedNames = false
        // 全量收 token(单遍前瞻:fun Show.foo 的段色需要看下一个 token)。
        val toks = generateSequence { lexer.nextToken() }.takeWhile { it.type != Token.EOF }.toList()
        val names = mutableListOf<NameToken>()
        var prevType = Token.EOF
        var prevText = ""
        var lastName: Triple<Int, Int, Int>? = null
        // LSP semantic token 不跨行；多行字符串/块注释按物理行拆开，行列仍分别做码点→UTF-16 换算。
        fun putLexeme(t: Token, tokenType: Int) {
            val raw = t.text ?: return
            val parts = raw.split(LINE_BREAKS)
            for ((index, part) in parts.withIndex()) {
                put(t.line + index, if (index == 0) t.charPositionInLine else 0, part.length, tokenType, 0)
            }
        }

        /** DSL 词逐行着色：名字是选择处理器的标签，着 keyword；反引号与正文着 string。 */
        fun putDslWord(t: Token) {
            val raw = t.text ?: return
            val nameEnd = raw.indexOf('`').coerceAtLeast(0)
            val parts = raw.split(LINE_BREAKS)
            for ((index, part) in parts.withIndex()) {
                val from = if (index == 0) nameEnd else 0
                put(t.line + index, if (index == 0) t.charPositionInLine + from else from, part.length - from, T_STRING, 0)
            }
            put(t.line, t.charPositionInLine, nameEnd, T_KEYWORD, 0)
        }

        /** 多行字符串仍逐行着色，但自定义注释标记至行尾改着 comment；开始行的标记声明本身属于 string。 */
        fun putMultiString(t: Token) {
            val raw = t.text ?: return
            val comments = MultiLineStrings.parse(raw, t.line, t.charPositionInLine).comments.associateBy { it.line }
            val parts = raw.split(LINE_BREAKS)
            for ((index, part) in parts.withIndex()) {
                val line = t.line + index
                val baseColumn = if (index == 0) t.charPositionInLine else 0
                val comment = comments[line]
                if (comment == null) {
                    put(line, baseColumn, part.length, T_STRING, 0)
                    continue
                }
                val relativeColumn = (comment.column - baseColumn).coerceIn(0, part.codePointCount(0, part.length))
                val commentOffset16 = part.offsetByCodePoints(0, relativeColumn)
                put(line, baseColumn, commentOffset16, T_STRING, 0)
                put(comment.line, comment.column, comment.text.length, T_COMMENT, 0)
            }
        }
        for ((idx, t) in toks.withIndex()) {
            val nextText = toks.getOrNull(idx + 1)?.text ?: ""
            val type = t.type
            val line = t.line
            val col = t.charPositionInLine
            val tokText = t.text ?: ""
            when (type) {
                LumosLexer.LINE_COMMENT, LumosLexer.BLOCK_COMMENT -> putLexeme(t, T_COMMENT)
                LumosLexer.MSTRING -> putMultiString(t)
                LumosLexer.DSTRING -> putDslWord(t)
                LumosLexer.STRING, LumosLexer.CHAR, LumosLexer.CHAR_CODE -> putLexeme(t, T_STRING)
                LumosLexer.NUM -> put(line, col, tokText.length, T_NUMBER, 0)
                LumosLexer.LSHARPBRACK, LumosLexer.LSHARPLBRACE -> {
                    // 构造标记;紧邻其前的 NAME 是类型名(i32#[…] / S#{…}),补标类型色。
                    lastName?.let { (l, c, n) -> put(l, c, n, T_TYPE, 0) }
                    put(line, col, tokText.length, T_KEYWORD, 0)
                }

                LumosLexer.AT -> {
                    // 循环标签:`name@for` 的声明名字紧跟 AT 之前;break@name 的引用在 AT 之后。
                    if (prevType == LumosLexer.NAME || prevType == LumosLexer.QNAME) lastName?.let { (l, c, n) -> put(l, c, n, T_FUNCTION, 0) }
                    put(line, col, tokText.length, T_KEYWORD, 0)
                }

                // 引号名字与 NAME 同一套前驱分类;文本比较用解引内容,着色长度按原始文本。
                LumosLexer.NAME, LumosLexer.QNAME -> {
                    val content = if (type == LumosLexer.QNAME) QuotedNames.unfold(tokText) else tokText
                    names += NameToken(line, col, tokText)
                    lastName = Triple(line, col, tokText.length)
                    val (ty, mods) = when {
                        prevType == LumosLexer.AT -> T_FUNCTION to 0
                        prevText == "." || prevText == "::" -> T_PROPERTY to 0
                        prevType == LumosLexer.ACT || prevType == LumosLexer.DEF
                        -> T_FUNCTION to M_DECLARATION
                        prevType == LumosLexer.CONTRACT
                        -> T_TYPE to M_DECLARATION
                        // fun 后首个名字:契约实现段(后随 .)→ 类型色;函数名 → 函数声明色。
                        prevType == LumosLexer.FUN && nextText == "."
                        -> T_TYPE to M_DECLARATION
                        prevType == LumosLexer.FUN
                        -> T_FUNCTION to M_DECLARATION
                        prevType == LumosLexer.STRUCT || prevType == LumosLexer.VARIANT ||
                            prevType == LumosLexer.ENUM || prevType == LumosLexer.MARK ||
                            prevType == LumosLexer.OPAQUE
                        -> T_TYPE to M_DECLARATION
                        // Self:契约签名的接收者占位(保留名,词法级即可定色)。
                        content == "Self" -> T_TYPE to 0

                        prevType == LumosLexer.VAL || prevType == LumosLexer.VAR ||
                            prevType == LumosLexer.MUT || prevType == LumosLexer.FOR
                        -> T_VARIABLE to M_DECLARATION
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

    /** 词法层着 keyword 色的记号:词法保留词全集(含留给以后的 and/by,由 KeywordSyncTest 对照锁定)与运算字。 */
    private val KEYWORDS = setOf(
        LumosLexer.PUB, LumosLexer.PRV, LumosLexer.FFI, LumosLexer.IDENTITY, LumosLexer.IMPL,
        LumosLexer.ASSERT, LumosLexer.INVARIANT, LumosLexer.AND, LumosLexer.BY,
        LumosLexer.USE, LumosLexer.DEF, LumosLexer.FUN, LumosLexer.ACT,
        LumosLexer.VAL, LumosLexer.VAR, LumosLexer.MUT,
        LumosLexer.STRUCT, LumosLexer.VARIANT, LumosLexer.ENUM, LumosLexer.MARK, LumosLexer.OPAQUE,
        LumosLexer.IF, LumosLexer.ELSE, LumosLexer.FOR, LumosLexer.WHILE, LumosLexer.IN,
        LumosLexer.MATCH, LumosLexer.RETURN, LumosLexer.BREAK, LumosLexer.CONTINUE, LumosLexer.FAIL,
        LumosLexer.WITH, LumosLexer.PIN, LumosLexer.LEAVE,
        LumosLexer.AS, LumosLexer.TO,
        LumosLexer.BITCAST, LumosLexer.OR,
        LumosLexer.CONTRACT, LumosLexer.SUPSET, LumosLexer.SUBSET,
    )

    // ---------- 语义层 ----------

    /**
     * 语义层 walker(骨架见 [StandardWalker]):按 Check 解析结果给名字引用
     * 精确分类(局部变量/参数/函数/变体,天然处理遮蔽),类型位置与构造点
     * 覆盖为类型色,match 模式按变体名集合分类。
     */
    private class Walker(
        nameTokens: List<NameToken>,
        private val variantNames: Set<String>,
        private val put: (Int, Int, Int, Int, Int) -> Unit,
    ) : StandardWalker() {
        private val nameLen = nameTokens.associate { "${it.line}:${it.col}" to it.text.length }

        private fun mark(line: Int, col: Int, type: Int, mods: Int = 0) {
            val len = nameLen["$line:$col"] ?: return
            put(line, col, len, type, mods)
        }

        override fun onNamedType(t: NamedType) {
            mark(t.span.line, t.span.left, T_TYPE)
        }

        override fun onForVar(name: String, span: Span) {
            mark(span.line, span.left, T_VARIABLE, M_DECLARATION)
        }

        private fun symbolAt(sym: Symbol?, line: Int, left: Int) {
            val (ty, mods) = when (sym) {
                is FunSymbol -> T_FUNCTION to 0
                is ContractSymbol -> T_TYPE to 0
                is FfiStructSymbol -> T_TYPE to 0
                GlobConflictSymbol -> return
                is BuiltinSymbol -> T_FUNCTION to M_BUILTIN
                is ParamSymbol -> T_PARAMETER to 0
                is LocalSymbol -> T_VARIABLE to 0
                is VariantSymbol -> T_ENUM_MEMBER to 0
                is StructSymbol, is VariantTypeSymbol, is MarkSymbol, is BuiltinTypeSymbol,
                is OpaqueSymbol -> T_TYPE to 0
                is ConstSymbol -> T_VARIABLE to 0
                null -> return
            }
            mark(line, left, ty, mods)
        }

        override fun onNameLValue(lv: NameLValue) {
            symbolAt(lv.symbol, lv.span.line, lv.span.left)
        }

        override fun onNameExpr(e: NameExpr) {
            symbolAt(e.symbol, e.span.line, e.span.left)
        }

        override fun onNewExpr(e: NewExpr) {
            mark(e.span.line, e.span.left, T_TYPE)
        }

        override fun onResultExpr(e: ResultExpr) {
            mark(e.span.line, e.span.left, T_TYPE)
        }

        override fun pattern(p: Pattern) {
            when (p) {
                is Pattern.Name -> if (p.name in variantNames) mark(p.span.line, p.span.left, T_ENUM_MEMBER)
                is Pattern.Result -> pattern(p.inner)
                else -> {}
            }
        }
    }

    private fun semanticPass(
        text: String,
        fileName: String,
        nameTokens: List<NameToken>,
        put: (Int, Int, Int, Int, Int) -> Unit,
        fs: FileSystem,
    ) {
        val bag = DiagnosticBag()
        // check 中途抛出也算语义层缺席:只保留词法高亮。
        val fe = tryFrontend(text, fileName, bag, fs = fs)
        val program = fe.program ?: return
        if (fe.checked == null) return
        // 顶层名全局唯一;变体/表行名进全局集合(match 模式与裸变体引用按名命中)。
        val variantNames = mutableSetOf<String>()
        for (decl in program.decls) when (decl) {
            // 联合(匿名类型)的成员以类型命名,不进构造器名集合。
            is VariantTypeDecl -> if (!Unions.isUnionName(decl.name)) decl.variants.forEach { variantNames += it.name }
            is EnumDecl -> decl.rows.forEach { variantNames += it.name }
            else -> {}
        }
        Walker(nameTokens, variantNames, put).let { w -> program.decls.forEach(w::decl) }
    }
}
