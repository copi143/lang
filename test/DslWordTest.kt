package lumos

import lumos.ast.FunDecl
import lumos.entry.lsp.Completion
import lumos.entry.lsp.SemanticHighlight
import lumos.parse.LumosLexer
import lumos.shared.DslWords
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Severity
import lumos.standard.ast.BinaryExpr
import lumos.standard.ast.BindStmt
import lumos.standard.ast.DslWordExpr
import lumos.standard.ast.FieldExpr
import lumos.standard.ast.Program
import lumos.standard.parse.Parse
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.Token
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * DSL 词：名字紧贴反引号的原始正文，单行（`名字`内容``）与多行（名字紧贴三个以上反引号）两种形态。
 * 词法与文法已接入（字面量位的表达式，产出 [DslWordExpr]）；有处理器的词在建树时展开（见
 * [DslExpandTest]），没有处理器的由 Check 点名。词法层的问题由解码器点名。解码约定见 [DslWords]。
 */
class DslWordTest : LumosTest() {

    // ---------- 解码器 ----------

    @Test
    fun decoderKeepsBodyVerbatim() {
        val p = DslWords.parse("json```\n    {\"a\": 1}\n  \n\ttab\n```", 5, 2)
        assertEquals("json", p.name)
        assertTrue(p.closed)
        // 不转义、不去缩进;各行以 \n 连接,不含末尾换行。
        assertEquals("    {\"a\": 1}\n  \n\ttab", p.value)
        assertEquals(emptyList(), p.issues)
        // 正文首字符的位置:多行形态是开头行的下一行行首。
        assertEquals(6, p.bodyLine)
        assertEquals(0, p.bodyColumn)
        val line = DslWords.parse("q`abc`", 3, 7)
        assertEquals(3, line.bodyLine)
        assertEquals(9, line.bodyColumn) // 名字与开头反引号之后
        assertEquals("q", DslWords.nameOf("q`abc`"))
    }

    @Test
    fun longerFenceKeepsShorterBacktickLinesAsBody() {
        // 开头 4 个反引号:3 个反引号的行只是正文;闭合行可以更长,前面可以有缩进。
        val p = DslWords.parse("md````\n```\ncode\n```\n   `````", 1, 0)
        assertTrue(p.closed)
        assertEquals("```\ncode\n```", p.value)
        assertEquals(emptyList(), p.issues)
    }

    @Test
    fun closingLineNeedsAtLeastAsManyBackticksAsTheOpening() {
        val p = DslWords.parse("md````\na\n```\n", 1, 0)
        assertFalse(p.closed)
        assertEquals("a\n```", p.value)
        assertEquals("未闭合的 DSL 词：闭合行需要一段不少于 4 个反引号", p.issues.single().message)
    }

    @Test
    fun headerAllowsOnlyWhitespaceAndComments() {
        assertEquals(emptyList(), DslWords.parse("x``` // 备注\nb\n```", 1, 0).issues)
        assertEquals(emptyList(), DslWords.parse("x``` /* c */ \t// d\nb\n```", 1, 0).issues)
        val bad = DslWords.parse("x``` arg\nb\n```", 1, 0)
        assertEquals(
            listOf(
                DslWords.Issue(1, 5, "三个反引号的 DSL 词必须多行：开始反引号之后只能有空白或注释，正文从下一行开始（单行内容写作 名字`内容`）"),
            ),
            bad.issues,
        )
        assertEquals("b", bad.value)
        // 块注释必须在开头行内闭合。
        assertEquals(1, DslWords.parse("x``` /* c\nb\n```", 1, 0).issues.size)
    }

    @Test
    fun newlinesAreNormalizedAndEmptyBodyIsAllowed() {
        assertEquals("a\nb", DslWords.parse("x```\r\na\r\nb\r\n```\r\n", 1, 0).value)
        val bareCr = DslWords.parse("x```\na\rb\n```\n", 1, 0)
        assertEquals("a\nb", bareCr.value)
        val empty = DslWords.parse("x```\n```", 1, 0)
        assertTrue(empty.closed)
        assertEquals("", empty.value)
    }

    @Test
    fun unclosedWordKeepsBodyToEof() {
        val p = DslWords.parse("x```\nabc", 1, 0)
        assertFalse(p.closed)
        assertEquals("abc", p.value)
        assertEquals(DslWords.Issue(1, 0, "未闭合的 DSL 词：闭合行需要一段不少于 3 个反引号"), p.issues.single())
        // 开头行都没有写完(LSP 边输入边解析的残缺形态)。
        val stub = DslWords.parse("x```", 1, 0)
        assertEquals("未闭合的 DSL 词：缺少只含反引号的闭合行", stub.issues.single().message)
    }

    // ---------- 词法器 ----------

    private fun lex(src: String): List<Token> {
        val lexer = LumosLexer(CharStreams.fromString(src))
        lexer.removeErrorListeners()
        return generateSequence { lexer.nextToken() }
            .takeWhile { it.type != Token.EOF }
            .filter { it.channel == Token.DEFAULT_CHANNEL }
            .toList()
    }

    private fun lexKinds(src: String): List<Int> = lex(src).filter { it.type != LumosLexer.NL }.map { it.type }

    @Test
    fun lexerResumesNormalLexingAfterTheClosingFence() {
        val toks = lex("val n = t```\n  a {\n   ``` + f(1)\n")
        assertEquals(
            listOf(
                LumosLexer.VAL, LumosLexer.NAME, LumosLexer.ASSIGN, LumosLexer.DSTRING,
                LumosLexer.PLUS, LumosLexer.NAME, LumosLexer.LPAREN, LumosLexer.NUM, LumosLexer.RPAREN, LumosLexer.NL,
            ),
            toks.map { it.type },
        )
        assertEquals("t```\n  a {\n   ```", toks[3].text)
        assertEquals(1, toks[3].line)
        assertEquals(8, toks[3].charPositionInLine)
        // 闭合行其后恢复普通词法:列紧接在反引号段之后。
        assertEquals(3, toks[4].line)
        assertEquals(7, toks[4].charPositionInLine)
        assertEquals(3, toks.last().line)
    }

    @Test
    fun lexerKeepsLineNumbersAcrossCrlfAndBareCr() {
        val toks = lex("x```\r\na\rb\n```\nval y = 1\n")
        assertEquals("x```\r\na\rb\n```", toks.first().text)
        // 正文占 4 行:其后的 val 在第 5 行。
        val after = toks.first { it.type == LumosLexer.VAL }
        assertEquals(5, after.line)
        assertEquals(0, after.charPositionInLine)
    }

    @Test
    fun nameMustTouchTheBackticks() {
        assertEquals(listOf(LumosLexer.NAME), lexKinds("t ``` \n")) // 名字与反引号之间有空白:不是 DSL 词
        assertEquals(listOf(LumosLexer.MSTRING), lexKinds("\"\"\"\n```\n\"\"\"\n")) // 多行字符串里的反引号行只是正文
        assertEquals(listOf(LumosLexer.NAME, LumosLexer.DSTRING), lexKinds("a b```\n```\n")) // 紧贴才算:前面隔一个名字
        // 关键字文本也可以当 DSL 名:最长匹配下 `fun``` ` 比 `fun` 长(关键字本来就不能紧跟反引号)。
        assertEquals(listOf(LumosLexer.DSTRING), lexKinds("fun``` \n"))
    }

    // ---------- 单行形态 ----------

    @Test
    fun singleLineFormEndsAtTheNextBacktick() {
        val p = DslWords.parse("q`abc`", 1, 0)
        assertEquals("q", p.name)
        assertTrue(p.closed)
        assertEquals("abc", p.value)
        assertEquals(emptyList(), p.issues)
        // 闭合之后立即恢复普通词法:可以直接接表达式。
        assertEquals(
            listOf(LumosLexer.VAL, LumosLexer.NAME, LumosLexer.ASSIGN, LumosLexer.NUM, LumosLexer.PLUS, LumosLexer.DSTRING, LumosLexer.PLUS, LumosLexer.NUM, LumosLexer.NL),
            lex("val x = 1 + q`abc` + 2\n").map { it.type },
        )
        assertEquals(listOf(LumosLexer.DSTRING, LumosLexer.DOT, LumosLexer.NAME), lexKinds("q`abc`.len\n"))
        assertEquals(listOf(LumosLexer.DSTRING), lexKinds("fun`abc`\n")) // 关键字文本同样可以
    }

    @Test
    fun singleLineBodyIsRaw() {
        // 不转义:反斜杠原样保留。
        assertEquals("a\\nb {\"k\": [1]}", DslWords.parse("q`a\\nb {\"k\": [1]}`", 1, 0).value)
    }

    @Test
    fun unclosedSingleLineWordStopsAtEndOfLine() {
        val p = DslWords.parse("q`abc", 1, 0)
        assertFalse(p.closed)
        assertEquals("abc", p.value)
        assertEquals(
            "未闭合的单行 DSL 词：内容必须在同一行的结束反引号处结束（多行内容用三个反引号）",
            p.issues.single().message,
        )
        // token 不吞换行:下一行的代码照常;未闭合只是词法层的一条诊断。
        val (errors, program) = parseLenient("act main -> i32 {\n    val x = q`abc\n    return 0\n}\n")
        assertEquals(
            listOf("2:12 未闭合的单行 DSL 词：内容必须在同一行的结束反引号处结束（多行内容用三个反引号）"),
            errors,
        )
        val main = program.decls.filterIsInstance<lumos.ast.FunDecl>().single()
        assertEquals(2, main.body.stmts.size, main.body.stmts.toString())
    }

    @Test
    fun twoBackticksAreNotAForm() {
        val p = DslWords.parse("q``", 1, 0)
        assertTrue(p.closed)
        assertEquals("", p.value)
        assertEquals("DSL 词的反引号只能是一个（单行）或至少三个（多行）", p.issues.single().message)
        val (errors, _) = parseLenient("val x = q``\n")
        assertEquals(listOf("1:8 DSL 词的反引号只能是一个（单行）或至少三个（多行）"), errors)
    }

    @Test
    fun tripleBacktickFormMustBeMultiLine() {
        val (errors, _) = parseLenient("val x = q```abc```\n")
        assertTrue(
            "1:12 三个反引号的 DSL 词必须多行：开始反引号之后只能有空白或注释，正文从下一行开始（单行内容写作 名字`内容`）" in errors,
            errors.toString(),
        )
    }

    @Test
    fun strayBacktickIsExplained() {
        val (errors, _) = parseLenient("val x = 1 ` 2\n")
        assertTrue("1:10 游离的反引号:DSL 词写作 名字`内容`(单行)或 名字``` 起头的多行块" in errors, errors.toString())
    }

    // ---------- 解析层 ----------

    private fun parseLenient(src: String): Pair<List<String>, Program> {
        val bag = DiagnosticBag()
        val program = Parse.parse(src, "t.lm", bag, lenient = true)
        return bag.all.filter { it.severity == Severity.Error }.map { "${it.span.line}:${it.span.left} ${it.message}" } to program
    }

    @Test
    fun dslWordIsAnExpressionNode() {
        val src = "fun f() -> i32 { return 1 }\n" +
            "act main -> i32 {\n" +
            "    val x = f() + cfg```\n a\n```.len\n" +
            "    return 0\n" +
            "}\n"
        val (errors, program) = parseLenient(src)
        assertEquals(emptyList<String>(), errors)
        assertEquals(listOf("f", "main"), program.decls.filterIsInstance<FunDecl>().map { it.name })
        val main = program.decls.filterIsInstance<FunDecl>().last()
        // 闭合之后直接恢复普通词法:`…```.len` 是对这个表达式取字段。
        val sum = (main.body.stmts.first() as BindStmt).value as BinaryExpr
        val word = (sum.right as FieldExpr).receiver as DslWordExpr
        assertEquals("cfg", word.name)
        assertEquals(" a", word.value)
        assertEquals(4, word.bodyLine) // 正文从开头行(第 3 行)的下一行行首开始
        assertEquals(0, word.bodyColumn)
        assertEquals(2, main.body.stmts.size, main.body.stmts.toString())
    }

    @Test
    fun bareDslWordAtTopLevelIsRejectedWithHint() {
        val (errors, program) = parseLenient("regmap```\n  SR 0x00\n```\nfun g() -> i32 { return 2 }\n")
        assertEquals(
            listOf("1:0 DSL 词 `regmap` 只能作为表达式使用(例如 val x = regmap`…`;顶层的词请绑定到名字上)"),
            errors,
        )
        // 其后的声明照常。
        assertEquals(listOf("g"), program.decls.filterIsInstance<FunDecl>().map { it.name })
    }

    @Test
    fun checkNamesEachDslWordOnce() {
        val d = this run "act main -> i32 {\n    val x = q`abc`\n    return 0\n}\n" compileDiagnostic "DSL 词 `q` 没有对应的处理器"
        assertEquals(Category.Unimplemented, d.category)
        // 各个表达式位:恰一条未实现诊断,没有别的错误。
        val cases = listOf(
            "act main -> i32 {\n    val x = q`abc`\n    return 0\n}",
            "act main -> i32 {\n    val x: i32 = q`abc`\n    return 0\n}",
            "act main -> i32 {\n    print(q`abc`)\n    return 0\n}",
            "act main -> i32 {\n    q`abc`\n    return 0\n}",
        )
        for (src in cases) {
            val result: Result = this run src
            assertTrue(result is Result.Compile, result.msg)
            val errors = result.exception.diagnostics.filter { it.severity == Severity.Error }
            assertEquals(1, errors.size, "$src\n${result.exception.diagnostics}")
            assertEquals(Category.Unimplemented, errors.single().category)
        }
        // 一行里的两个词各报一条。
        val two: Result = this run "act main -> i32 {\n    val x = a`1` + b```\n 2\n```\n    return 0\n}"
        val messages = (two as Result.Compile).exception.diagnostics.map { it.message }
        assertEquals(2, messages.count { "没有对应的处理器" in it }, messages.toString())
    }

    @Test
    fun lexicalIssuesAreReportedAlongsideTheParser() {
        val (errors, _) = parseLenient("act main -> i32 {\n    val x = q``` arg\n    body\n    return 0\n}\n")
        // 解码器的两条:开头行违规报在违规字符处,未闭合报在名字处。
        val lexical = errors.filter { it.startsWith("2:") }
        assertEquals(
            setOf(
                "2:12 未闭合的 DSL 词：闭合行需要一段不少于 3 个反引号",
                "2:17 三个反引号的 DSL 词必须多行：开始反引号之后只能有空白或注释，正文从下一行开始（单行内容写作 名字`内容`）",
            ),
            lexical.toSet(),
        )
        // 未闭合的词延伸到文件尾:其后的代码(连同函数的收括号)都在词里,于是只剩文件尾的收尾错误。
        val rest = errors.filterNot { it.startsWith("2:") }
        assertTrue(rest.isNotEmpty() && rest.all { it.startsWith("6:0 ") && "EOF" in it }, errors.toString())
    }

    @Test
    fun unclosedWordAtEofDoesNotSwallowTheFileInLenientMode() {
        val (errors, program) = parseLenient("fun g() -> i32 { return 2 }\nnote```\n未写完\n")
        assertEquals(
            listOf(
                "2:0 DSL 词 `note` 只能作为表达式使用(例如 val x = note`…`;顶层的词请绑定到名字上)",
                "2:0 未闭合的 DSL 词：闭合行需要一段不少于 3 个反引号",
            ),
            errors,
        )
        assertEquals(listOf("g"), program.decls.filterIsInstance<FunDecl>().map { it.name })
    }

    // ---------- LSP ----------

    private data class Tok(val line: Int, val char: Int, val len: Int, val type: String)

    private fun highlight(src: String): List<Tok> {
        val data = SemanticHighlight.compute(src, "t.lm")
        val out = mutableListOf<Tok>()
        var line = 0
        var char = 0
        var i = 0
        while (i < data.size) {
            line += data[i]
            char = if (data[i] == 0) char + data[i + 1] else data[i + 1]
            out += Tok(line, char, data[i + 2], SemanticHighlight.tokenTypes[data[i + 3]])
            i += 5
        }
        return out
    }

    @Test
    fun highlightColorsTheNameAsKeywordAndTheBodyAsString() {
        val toks = highlight(
            "act main -> i32 {\n    val x = json```\n      {\"a\": 1}\n    ```\n    val y = q`abc`.len\n    return 0\n}\n",
        )
        fun at(line: Int, char: Int) = toks.firstOrNull { it.line == line && it.char == char }
        assertEquals(Tok(1, 12, 4, "keyword"), at(1, 12)) // json
        assertEquals(Tok(1, 16, 3, "string"), at(1, 16)) // ```
        assertEquals(Tok(2, 0, "      {\"a\": 1}".length, "string"), at(2, 0))
        assertEquals(Tok(3, 0, "    ```".length, "string"), at(3, 0))
        // 单行形态同律;词之后的代码照常着色。
        assertEquals(Tok(4, 12, 1, "keyword"), at(4, 12)) // q
        assertEquals(Tok(4, 13, 5, "string"), at(4, 13)) // `abc`
        assertEquals(Tok(5, 4, 6, "keyword"), at(5, 4)) // return
    }

    @Test
    fun noCompletionsInsideADslWord() {
        val word = "    val x = json```\n    counter\n    ```\n"
        val withWord = "act main -> i32 {\n    val counter = 1\n" + word + "    print(1)\n    cou\n    return 0\n}\n"
        val without = "act main -> i32 {\n    val counter = 1\n    print(1)\n    cou\n    return 0\n}\n"
        // 光标在正文行(line0 = 3)的 "    co" 之后:字面量内不给补全。
        assertTrue(Completion.complete(withWord, "t.lm", 3, 6).isEmpty())
        // 对照:闭合之后的同一处补全与没有这个词时一致。
        val after = Completion.complete(withWord, "t.lm", 6, 7).map { it.label }
        val plain = Completion.complete(without, "t.lm", 3, 7).map { it.label }
        assertEquals(plain, after)
        assertTrue("counter" in after, "labels=$after")
        // 单行形态同理:光标在 q`ab 之后。
        val single = "act main -> i32 {\n    val counter = 1\n    val z = q`abc`\n    cou\n    return 0\n}\n"
        assertTrue(Completion.complete(single, "t.lm", 2, 16).isEmpty())
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(23)
}
