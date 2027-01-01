package lumos.standard.parse

import lumos.parse.LumosLexer
import lumos.ast.Modifier
import lumos.parse.LumosParser
import lumos.ast.ConstDecl
import lumos.standard.ast.Program
import lumos.standard.ast.UnsupportedDecl
import lumos.shared.DslWords
import lumos.shared.MultiLineStrings
import lumos.shared.diag.Category
import lumos.shared.diag.Diag
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Span
import lumos.shared.diag.report
import org.antlr.v4.runtime.*
import org.antlr.v4.runtime.atn.ATN
import org.antlr.v4.runtime.atn.ATNConfigSet
import org.antlr.v4.runtime.atn.ATNState
import org.antlr.v4.runtime.atn.ParserATNSimulator
import org.antlr.v4.runtime.atn.PredictionContextCache
import org.antlr.v4.runtime.atn.PredictionMode
import org.antlr.v4.runtime.dfa.DFA
import org.antlr.v4.runtime.misc.IntervalSet
import java.util.IdentityHashMap
import org.antlr.v4.runtime.misc.ParseCancellationException

object Parse {

    /** 声明关键字:只在顶层(或能力域块)合法,不能开启块内语句。 */
    private val DECL_KEYWORDS = setOf(
        LumosLexer.USE, LumosLexer.DEF, LumosLexer.FUN, LumosLexer.FFI, LumosLexer.CONTRACT,
        LumosLexer.PUB, LumosLexer.PRV, LumosLexer.ACT, LumosLexer.IDENTITY, LumosLexer.STRUCT, LumosLexer.VARIANT,
        LumosLexer.ENUM, LumosLexer.MARK, LumosLexer.OPAQUE,
    )

    /** 函数类声明关键字(提示 lambda 替代写法)。 */
    private val FUN_LIKE = setOf(LumosLexer.FUN, LumosLexer.ACT, LumosLexer.DEF)

    /** 语句起点的前一个显著 token:块开括号、lambda 箭头、分号、前一语句块的收括号、else。 */
    private val STATEMENT_STARTERS = setOf(
        LumosLexer.LBRACE, LumosLexer.ARROW, LumosLexer.SEMI, LumosLexer.RBRACE, LumosLexer.ELSE,
    )

    /** 报错 token 是声明关键字且落在语句起点(块内声明)。 */
    private fun isDeclInBlock(recognizer: Recognizer<*, *>?, token: Token): Boolean {
        if (token.type !in DECL_KEYWORDS) return false
        val stream = (recognizer as? Parser)?.tokenStream ?: return false
        var i = token.tokenIndex - 1
        while (i >= 0) {
            val t = stream.get(i)
            if (t.channel != Token.HIDDEN_CHANNEL && t.type != LumosLexer.NL) {
                return t.type in STATEMENT_STARTERS
            }
            i--
        }
        return false
    }

    /**
     * ANTLR 预测缓存的一代:DFA(每个判定一个)+ 共享预测上下文缓存。
     *
     * 为什么不直接用生成器自带的:ANTLR 把这两个缓存放在解析器类的**静态字段**
     * 里,跨所有解析器实例共享且从不清退。普通程序的 SLL 预测是有界的(示例集
     * 反复解析,DFA 稳定在约 2k 个状态);但花括号控制头嵌套时(`if cond {` 的
     * `{` 既是控制结构的块、又可能是 cond 的尾随 lambda),postfixExpr/primary
     * 的判定会落到全上下文预测,DFA 状态按调用栈上下文键控——每个这样的程序
     * 新增上千状态、约 10MB,且永不释放(compile fuzz 连跑约 150 个种子即耗尽
     * 2GB 堆;LSP 边输入边解析残缺程序同样会累积)。静态字段是 final,只能绕开:
     * 每个解析器挂到当前这一代缓存上,一次解析后状态数超预算就整体换代——
     * 旧代被在途解析引用到结束为止,之后随 GC 回收。
     */
    private class PredictionCache(atn: ATN) {
        val dfas: Array<DFA> = Array(atn.numberOfDecisions) { DFA(atn.getDecisionState(it), it) }
        val contexts = PredictionContextCache()

        fun stateCount(): Int = dfas.sumOf { it.states.size }
    }

    /** 预测缓存的状态数预算(约 2k 是正常程序的稳态;每个状态平均几 KB)。 */
    private const val PREDICTION_STATE_BUDGET = 8192

    @Volatile
    private var predictionCache = PredictionCache(LumosParser._ATN)
    private val predictionCacheLock = Any()

    /** 一次解析后检查:缓存超出预算即换代(比对代际身份,并发解析下只换一次)。 */
    private fun trimPredictionCache(used: PredictionCache) {
        if (used.stateCount() <= PREDICTION_STATE_BUDGET) return
        synchronized(predictionCacheLock) {
            if (predictionCache === used) predictionCache = PredictionCache(LumosParser._ATN)
        }
    }

    /** 当前代预测缓存的状态数(测试观测用:解析任意多程序后都必须不超预算)。 */
    internal fun predictionCacheStates(): Int = predictionCache.stateCount()

    // ------------------------------------------------- 出错文件:全上下文重解析与修复

    /** 修复带来的重解析次数上限:每尝试一处修复都要把文件重新解析一遍,失败的尝试也算。 */
    private const val MAX_REPARSES = 24

    /** 能结束一条语句的 token:表达式结尾(右括号/名字/字面量)与裸的 break / continue。
     *  缺分隔符处的第二条语句,前面必须是其中之一。 */
    private val STMT_END = setOf(
        LumosLexer.RPAREN, LumosLexer.RBRACK, LumosLexer.RBRACE, LumosLexer.NAME, LumosLexer.NUM,
        LumosLexer.STRING, LumosLexer.MSTRING, LumosLexer.CHAR, LumosLexer.CHAR_CODE, LumosLexer.BREAK, LumosLexer.CONTINUE,
    )

    /** 语句能以之开头的 token(名字/字面量/关键字/前缀运算符/路径根)。实参表的 `(`、索引的 `[`、
     *  尾随 lambda 的 `{` 不在其列:它们接在表达式后面时属于这个表达式。 */
    private val STMT_START = setOf(
        LumosLexer.NAME, LumosLexer.NUM, LumosLexer.STRING, LumosLexer.MSTRING, LumosLexer.CHAR, LumosLexer.CHAR_CODE,
        LumosLexer.VAL, LumosLexer.VAR, LumosLexer.IF, LumosLexer.WHILE, LumosLexer.FOR, LumosLexer.MATCH,
        LumosLexer.RETURN, LumosLexer.LEAVE, LumosLexer.BREAK, LumosLexer.CONTINUE, LumosLexer.WITH,
        LumosLexer.PIN,
        LumosLexer.FAIL, LumosLexer.EXCL, LumosLexer.MINUS, LumosLexer.AMP,
        LumosLexer.PP, LumosLexer.CC,
    )

    /**
     * 错误路径专用的预测器:每次判定都按完整的调用上下文预测,不走 SLL 捷径。
     *
     * SLL 不知道自己处在哪个调用位置,"退出循环/规则"这个备选一旦走到规则末尾就被当作恒
     * 可行。于是任何备选内部出了语法错——调用实参表里、尾随 lambda 的花括号块里、struct
     * 字面量里……——这个备选就落选,"退出"(或另一个备选)获胜:报错落在判定的起点(调用的
     * `(`、块的开括号)而不是真正出错的地方,恢复还会丢掉其后整段。全上下文下"退出"要经
     * 得起真实后续 token 的检验,备选死在哪里错误就落在哪里,诊断也不随预测缓存的历史漂移。
     * 只有出错的文件才走这里(SLL 快路径失败之后),慢一点无妨。
     *
     * DFA 是这个预测器私有的:全上下文预测会往起始状态里写与调用位置相关的闭包,不能污染
     * 共享的那一代(见 PredictionCache)。
     */
    private class FullContextPrediction(
        parser: Parser,
        atn: ATN,
        contexts: PredictionContextCache,
    ) : ParserATNSimulator(parser, atn, Array(atn.numberOfDecisions) { DFA(atn.getDecisionState(it), it) }, contexts) {

        /** 预测在何处死去时各备选还能接受的 token(报错措辞用;按异常对象取)。 */
        val expected = IdentityHashMap<NoViableAltException, IntervalSet>()

        override fun adaptivePredict(input: TokenStream, decision: Int, outerContext: ParserRuleContext): Int {
            val mark = input.mark()
            _input = input
            _startIndex = input.index()
            _outerContext = outerContext
            val dfa = decisionToDFA[decision]
            _dfa = dfa
            try {
                val start = computeStartState(dfa.atnStartState, outerContext, true)
                return execATNWithFullContext(dfa, null, start, input, _startIndex, outerContext)
            } catch (e: NoViableAltException) {
                e.deadEndConfigs?.let { expected[e] = acceptable(it) }
                throw e
            } finally {
                input.seek(_startIndex)
                input.release(mark)
                _dfa = null
                mergeCache = null
            }
        }

        /**
         * 死前一刻各备选还能接受的 token:各状态的后继 token 只是粗略候选(其中有在此处
         * 走不通的),逐个做一步可达性检验。
         */
        private fun acceptable(deadEnd: ATNConfigSet): IntervalSet {
            val candidates = IntervalSet()
            for (config in deadEnd) {
                // 规则末尾的状态没有后继 token(它靠调用方的后续接住)。
                if (config.state.stateType != ATNState.RULE_STOP) candidates.addAll(atn.nextTokens(config.state))
            }
            candidates.remove(Token.EPSILON)
            val result = IntervalSet()
            for (t in candidates.toList()) {
                if (computeReachSet(deadEnd, t, true) != null) result.add(t)
            }
            return result
        }
    }

    /** 解析器报出的一条原始语法错误:先收集,修复之后再统一报出(行列取自 token,重解析不改变)。 */
    private class RawError(
        val token: Token,
        val line: Int,
        val col: Int,
        val msg: String,
        /** 报错 token 是声明关键字且落在语句起点(见 isDeclInBlock)。 */
        val declKeyword: Token?,
    )

    /** 一次全上下文 + 默认恢复的解析:token 序列、对应的流、语法树与收集到的错误。 */
    private class Attempt(
        val tokens: List<Token>,
        val stream: CommonTokenStream,
        val tree: LumosParser.ProgramContext,
        val errors: List<RawError>,
    )

    /** 语法层最终报出的条目,按位置排序:词法错误、补上的分隔符(布局诊断 SYN-001)与余下的解析错误。 */
    private sealed class SyntaxItem(val line: Int, val col: Int) {
        class LexError(line: Int, col: Int, val message: String) : SyntaxItem(line, col)

        class Separator(line: Int, col: Int) : SyntaxItem(line, col)
        class Error(val error: RawError) : SyntaxItem(error.line, error.col)

        /** 被截断修复收束的声明(等号的位置):不出诊断,只用于 lenient 装载下把该声明隔离。 */
        class CutDecl(line: Int, col: Int) : SyntaxItem(line, col)
    }

    /**
     * 一轮修复的共享状态:预测缓存、剩余的重解析次数,以及文件里第一处词法错误的位置。
     * 词法错误会让 token 流缺一块(`# 3` 只剩 `3`),其后看到的"两条语句并排"未必是真的
     * ——那之后不再补分号,先让用户修词法错误。
     */
    private class RepairSession(
        val generation: PredictionCache,
        val firstLexerError: Pair<Int, Int>?,
        var reparsesLeft: Int = MAX_REPARSES,
    )

    /** 再解析一次;额度用尽返回 null(修复止步,余下错误原样报出)。 */
    private fun RepairSession.reparse(tokens: List<Token>): Attempt? {
        if (reparsesLeft <= 0) return null
        reparsesLeft--
        return attempt(tokens, generation)
    }

    /**
     * @param lenient 为 true 时不因诊断抛出:ANTLR 错误恢复仍产出(残缺)树,
     * 供 LSP 补全等需要容错消费方的场景；编译主路径保持失败即中止。
     */
    fun parse(
        source: String,
        fileName: String,
        diagnostics: DiagnosticBag,
        lenient: Boolean = false,
        lint: LintSettings = LintSettings(),
    ): Program {
        val lexer = LumosLexer(CharStreams.fromString(source, fileName))
        val tokens = CommonTokenStream(lexer)
        // 词法错误先收集:与语法层的条目一起按位置报出(见下)。
        val lexerErrors = mutableListOf<SyntaxItem.LexError>()
        lexer.removeErrorListeners()
        lexer.addErrorListener(object : BaseErrorListener() {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String,
                e: RecognitionException?,
            ) {
                val message = when {
                    msg.startsWith("token recognition error at: '#") ->
                        // #[/#{ 是单记号(数组/struct 构造符),与 :: => 一样不容内部空格。
                        "游离的 '#':构造标记 #[ (数组)与 #{ (struct)中间不能有空格"

                    msg.startsWith("token recognition error at: '\$") ->
                        // $ 只出现在引号名字 $"...":未闭合(断行/缺收引号)或游离的 $。
                        "游离或未闭合的 '\$\"':引号名字写作 \$\"...\"(单行,收引号不可缺)"

                    msg.startsWith("token recognition error at: '`'") ->
                        // 反引号只出现在 DSL 词的名字之后。关键字文本同样可以当 DSL 名,所以能走到这里的
                        // 只有前面根本不是名字的情况(行首、右括号之后、引号名字之后……)。
                        "游离的反引号:DSL 词写作 名字`内容`(单行)或 名字``` 起头的多行块"

                    else -> msg
                }
                lexerErrors += SyntaxItem.LexError(line, charPositionInLine, message)
            }
        })
        // 先取满 token:错误路径上的修复要重排 token 序列。
        tokens.fill()
        // 文件头的 @file [ … ] 没有闭合:诊断已报,在第一条声明之前补一个 ] 重新解析
        // (未闭合的方括号会让词法吞掉其后的全部换行,原样解析只会得到一串错位的报错)。
        FileHeader.check(source, tokens.tokens, diagnostics, fileName)?.let { at ->
            return parse(source.substring(0, at) + "]" + source.substring(at), fileName, diagnostics, lenient, lint)
        }
        // 解析器挂到当前代的预测缓存上(见 PredictionCache)。
        val generation = predictionCache
        val outcome: Outcome
        try {
            val firstLexerError = lexerErrors.minWithOrNull(compareBy({ it.line }, { it.col }))?.let { it.line to it.col }
            outcome = topLevel(tokens, RepairSession(generation, firstLexerError))
        } finally {
            trimPredictionCache(generation)
        }
        // 文件头的 @lint 对本文件生效:语法层的可调诊断(分隔纪律、布局纪律)与检查层同属这个文件。
        val builder = AstBuilder(diagnostics, fileName, outcome.stream)
        val fileLint = lintOf(builder.headerAnnotations(outcome.header), lint)
        // 同一位置的同一条消息只报一次:ANTLR 会在同一个 token 上把一处错误报两遍
        // (预测处一次、恢复时 match 又一次;块内声明是 no viable alternative + missing '}')。
        val reported = mutableSetOf<Triple<Int, Int, String>>()
        for (item in (lexerErrors + outcome.items).sortedWith(compareBy({ it.line }, { it.col }))) {
            when (item) {
                is SyntaxItem.Separator -> {
                    val message = "同一行的语句之间必须有分号(或换行分隔)"
                    if (reported.add(Triple(item.line, item.col, message))) {
                        diagnostics.report(Diag.LayoutStmtSeparator, Span(item.line, item.col, item.col), message, fileLint)
                    }
                }
                is SyntaxItem.LexError -> {
                    if (reported.add(Triple(item.line, item.col, item.message))) {
                        diagnostics.error(Category.Syntax, Span(item.line, item.col, item.col), item.message, fileName)
                    }
                }
                is SyntaxItem.Error -> reportSyntaxError(item.error, diagnostics, fileName, reported)
                // 被截断修复收束的声明:诊断已由保留的那条换行错误承担。
                is SyntaxItem.CutDecl -> Unit
            }
        }
        QuotedNameCheck.check(outcome.stream, diagnostics)
        LayoutCheck.check(outcome.decls, outcome.stream, diagnostics, fileLint)
        checkMultiStrings(outcome.stream, diagnostics, fileName)
        checkDslWords(outcome.stream, diagnostics, fileName)
        if (!lenient) diagnostics.check()
        // 建树时 DSL 词交给展开层(DslHost):处理器产出的定义与诊断归属这个文件。
        val program = builder.build(outcome.decls, spanOf(tokens.tokens.first()), outcome.header)
        // 初值被换行截断的顶层声明:初值只是修复补的占位,按"含语法错误"隔离(严格装载在上方已中止)。
        val cuts = outcome.items.filterIsInstance<SyntaxItem.CutDecl>()
        if (cuts.isEmpty()) return program
        return program.copy(
            decls = program.decls.map { d ->
                if (d is ConstDecl && cuts.any { it.line in d.span.line..(d.span.line + d.span.height) }) {
                    UnsupportedDecl("<语法错误>", "声明包含语法错误，已跳过该声明的检查", d.span)
                } else {
                    d
                }
            },
        )
    }

    /** 多行字符串的头部、margin 与闭合诊断属于语法层；AST 构建稍后复用同一解码器取值。 */
    private fun checkMultiStrings(stream: CommonTokenStream, diagnostics: DiagnosticBag, fileName: String) {
        for (token in stream.tokens) {
            if (token.type != LumosLexer.MSTRING) continue
            val parsed = MultiLineStrings.parse(token.text, token.line, token.charPositionInLine)
            for (issue in parsed.issues) {
                diagnostics.error(
                    Category.Syntax,
                    Span(issue.line, issue.column, issue.column),
                    issue.message,
                    fileName,
                )
            }
        }
    }

    /**
     * DSL 片段解析用的解析器(展开层):与主入口共用当前这一代预测缓存——片段虽小,数量与形态不定,
     * 不走换代机制的话静态缓存同样会累积。只用快路径(SLL + Bail):处理器产出的代码出错时整段放弃。
     */
    internal fun <T> parseFragment(tokens: TokenStream, parse: (LumosParser) -> T): T {
        val generation = predictionCache
        val parser = LumosParser(tokens)
        parser.interpreter = ParserATNSimulator(parser, LumosParser._ATN, generation.dfas, generation.contexts)
        parser.removeErrorListeners()
        parser.errorHandler = BailErrorStrategy()
        try {
            return parse(parser)
        } finally {
            trimPredictionCache(generation)
        }
    }

    /** DSL 词的词法层问题(开头行、未闭合、两个反引号):与多行字符串同款,由解码器统一点名。 */
    private fun checkDslWords(stream: CommonTokenStream, diagnostics: DiagnosticBag, fileName: String) {
        for (token in stream.tokens) {
            if (token.type != LumosLexer.DSTRING) continue
            val parsed = DslWords.parse(token.text, token.line, token.charPositionInLine)
            for (issue in parsed.issues) {
                diagnostics.error(
                    Category.Syntax,
                    Span(issue.line, issue.column, issue.column),
                    issue.message,
                    fileName,
                )
            }
        }
    }

    /** 一次(分段)解析的产物:顶层声明、与它们的下标一致的 token 流、待报的语法层条目。 */
    private class Outcome(
        val decls: List<LumosParser.DeclContext>,
        val stream: CommonTokenStream,
        val items: List<SyntaxItem>,
        /** 文件头的注解列表(`@file [ … ]`);没有,或出错路径上它不在重解析的树里时为 null。 */
        val header: LumosParser.FileAnnotationsContext? = null,
    )

    /**
     * 两段式解析。第一遍 SLL + Bail(快路径,语法正确时零错误处理开销,也不产生诊断);
     * 出错时是两段拼起来的——出错之前的声明原样保留(快路径已经解析完),从出错的那条
     * 声明起换成全上下文重解析并修复(见 repair)。全上下文预测慢得多,只花在出错的位置
     * 之后:LSP 边输入边解析时错误通常在文件末尾。
     */
    private fun topLevel(tokens: CommonTokenStream, session: RepairSession): Outcome {
        val generation = session.generation
        val fast = LumosParser(tokens)
        fast.interpreter = ParserATNSimulator(fast, LumosParser._ATN, generation.dfas, generation.contexts)
        fast.removeErrorListeners()
        fast.interpreter.predictionMode = PredictionMode.SLL
        fast.errorHandler = BailErrorStrategy()
        try {
            val tree = fast.program()
            return Outcome(tree.decl(), tokens, emptyList(), tree.fileAnnotations())
        } catch (e: ParseCancellationException) {
            // 出错时解析器规则调用栈上最外层的顶层声明;错误落在声明之外(顶层游离
            // token)则从出错的 token 起。它之前的声明都已解析完,原样保留。
            val enclosing = declAtFailure(e)
            val split = enclosing?.start?.tokenIndex ?: offendingTokenIndex(e)
            val head = tokens.tokens.subList(0, split)
            val (repaired, items) = repair(tokens.tokens.subList(split, tokens.tokens.size), session)
            // 出错那一刻的 program 上下文里,出错声明(或游离 token)之前的顶层声明都已解析完。
            val before = programAtFailure(e)?.decl().orEmpty().takeWhile { it !== enclosing }
            // 拼回整份 token:出错之前的原样 + 修复之后的尾部(布局检查要按下标回看 token)。
            // (取满 token:这条流没有解析器替它拉,布局检查却要按下标回看。)
            val stream = CommonTokenStream(ListTokenSource(head + repaired.tokens)).apply { fill() }
            // 重新解析的尾部是一份独立解析的程序:写在出错点之后的 `@file [ … ]` 会被它当成自己的
            // 文件头而静默通过(紧跟第一个文件头的第二个同理)。尾部不是从文件开头起解析时,文件头
            // 按位置点名,注解不带入程序。
            var header = repaired.tree.fileAnnotations()
            var reported = items
            if (header != null && (split > 0 || before.isNotEmpty())) {
                val at = repaired.tokens.first()
                reported = (items + SyntaxItem.Error(
                    RawError(at, at.line, at.charPositionInLine, "文件注解列表只能出现在文件开头(第一条声明或 use 之前)", null),
                )).sortedWith(compareBy({ it.line }, { it.col }))
                header = null
            }
            return Outcome(before + repaired.tree.decl(), stream, reported, header)
        }
    }

    /**
     * 快路径中断时所在的最外层顶层声明:出错那一刻解析器规则调用栈上、program 之下的那个
     * decl(取异常自带的规则上下文——Bail 逐层退出规则时不保留调用栈,但上下文之间的
     * parent 链还在)。错误落在声明之外(顶层游离 token)时为 null。
     */
    private fun programAtFailure(e: ParseCancellationException): LumosParser.ProgramContext? {
        var c = (e.cause as? RecognitionException)?.ctx as ParserRuleContext?
        while (c?.parent != null) c = c.parent as? ParserRuleContext
        return c as? LumosParser.ProgramContext
    }

    private fun declAtFailure(e: ParseCancellationException): LumosParser.DeclContext? {
        var c = (e.cause as? RecognitionException)?.ctx as ParserRuleContext?
        while (c != null && c.parent != null) {
            if (c is LumosParser.DeclContext && c.parent is LumosParser.ProgramContext) return c
            c = c.parent as? ParserRuleContext
        }
        return null
    }

    /** 快路径中断时的出错 token(Bail 包着的 NoViableAlt / InputMismatch 都带)。 */
    private fun offendingTokenIndex(e: ParseCancellationException): Int {
        val token = (e.cause as? RecognitionException)?.offendingToken ?: return 0
        return token.tokenIndex.coerceAtLeast(0)
    }

    private fun spanOf(token: Token): Span =
        Span(token.line, token.charPositionInLine, token.charPositionInLine + (token.text?.length ?: 0))

    /** 解析器错误的措辞:换行中断 / 块内声明点名意图,其余用 ANTLR 原消息。 */
    private fun reportSyntaxError(
        e: RawError,
        diagnostics: DiagnosticBag,
        fileName: String,
        reported: MutableSet<Triple<Int, Int, String>>,
    ) {
        val message = when {
            // 禁用连写:<- / <~ 不是运算符,提醒加空格或改用 ~>。
            e.token.type == LumosLexer.ARROWL ->
                "`<-` 不是运算符：比较 `<` 与负号 `-` 之间必须加空格（写作 `a < -b`）"

            e.token.type == LumosLexer.LT_TILDE ->
                "`<~` 不是运算符：选择/聚合运算符写作 `~>`（选择子/索引在左、数据在右）；`<` 与后续表达式之间请加空格或改写"

            // 连写的比较/移位记号同属禁用连写(词法器为消除歧义单列,不参与任何产生式)。
            e.token.type == LumosLexer.DARROWL ->
                "`<<-` 不是运算符：左移后面跟负数时必须加空格（写作 `a << -1`）"

            e.token.type == LumosLexer.LARROWL ->
                "`<--` 不是运算符：比较 `<` 与后面的负号之间必须加空格（写作 `a < -b`）"

            e.token.type == LumosLexer.SPACESHIP ->
                "`<=>` 不是运算符：没有三路比较；请分别用 `<`、`<=` 等比较"

            // DSL 词是字面量位的表达式:出现在别的位置(顶层声明位、类型位……)时点名意图——
            // ANTLR 的原话会把整段正文倒进消息里。
            e.token.type == LumosLexer.DSTRING -> {
                val name = DslWords.nameOf(e.token.text)
                "DSL 词 `$name` 只能作为表达式使用(例如 val x = $name`…`;顶层的词请绑定到名字上)"
            }


            e.token.type != LumosLexer.MSTRING && e.token.text?.contains('\n') == true ->
                "表达式在换行处被中断:括号外的换行结束语句,跨行表达式请用小括号包裹"

            e.declKeyword != null -> {
                // 块内声明:声明关键字落在语句起点。文法没有嵌套函数/局部
                // 类型,裸报是"no viable alternative at input '{ fun'"加一串
                // 恢复级联——首条点名意图。
                val declKeyword = e.declKeyword
                val hint = if (declKeyword.type in FUN_LIKE) {
                    "——局部函数请用 lambda 绑定(val helper = lambda { ... })"
                } else {
                    ""
                }
                "声明不能出现在块内:'${declKeyword.text}' 只能在顶层(或 @rawmem/@normal 块)声明$hint"
            }

            else -> e.msg
        }
        if (reported.add(Triple(e.line, e.col, message))) {
            diagnostics.error(Category.Syntax, Span(e.line, e.col, e.col), message, fileName)
        }
    }

    /**
     * 全上下文预测在备选全部死去的地方抛的是 no viable alternative(不带期望集)。那里各备选
     * 还能接受的 token 就是期望集:报成 mismatched input … expecting {…},与 match 失败时的
     * 措辞一致——用户看到的是"这里本该是什么"。
     */
    private fun expectedMessage(parser: Parser?, token: Token, msg: String, e: RecognitionException?): String {
        val p = parser ?: return msg
        val expected = (e as? NoViableAltException)?.let { (p.interpreter as? FullContextPrediction)?.expected?.get(it) }
        if (expected == null || expected.isNil) return msg
        val shown = when {
            token.type == Token.EOF -> "<EOF>"
            token.type == LumosLexer.DSTRING -> "'${DslWords.nameOf(token.text)}…'"
            else -> "'${token.text}'"
        }
        return "mismatched input $shown expecting ${expected.toString(p.vocabulary)}"
    }

    /** 一次全上下文 + 默认恢复的解析;错误只收集不报(报出时机与措辞见 parse / reportSyntaxError)。 */
    private fun attempt(tokens: List<Token>, generation: PredictionCache): Attempt {
        val stream = CommonTokenStream(ListTokenSource(tokens))
        val errors = mutableListOf<RawError>()
        val parser = LumosParser(stream)
        parser.interpreter = FullContextPrediction(parser, LumosParser._ATN, generation.contexts)
        parser.removeErrorListeners()
        parser.addErrorListener(object : BaseErrorListener() {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String,
                e: RecognitionException?,
            ) {
                val token = offendingSymbol as? Token ?: return
                errors += RawError(
                    token, line, charPositionInLine, expectedMessage(recognizer as? Parser, token, msg, e),
                    token.takeIf { isDeclInBlock(recognizer, it) },
                )
            }
        })
        parser.errorHandler = DefaultErrorStrategy()
        return Attempt(tokens, stream, parser.program(), errors)
    }

    /**
     * 错误路径上的解析:全上下文 + 默认恢复,并逐条尝试修复——修复后重解析,只有这条错误
     * 确实消失或严格后移才算数;修好一处再从头看,修不了的记下位置、继续看它后面的错误。
     *
     * 文法要求语句之间必须有分隔符(braceBody 的 sep),解析器于是把"同一行的两条语句"
     * 当成语法错误报在第二条语句的开头(no viable alternative / mismatched input)。对用户
     * 这仍是布局规则 SYN-001:在这里补一个分号重解析(见 insertSeparator),报点、文案、
     * 可调级别都与 LayoutCheck 的那条相同,树也是完整的。
     *
     * 返回最终的解析结果与待报条目(按位置排序)。
     */
    private fun repair(tokens: List<Token>, session: RepairSession): Pair<Attempt, List<SyntaxItem>> {
        var current = attempt(tokens, session.generation)
        val fixed = mutableListOf<SyntaxItem>()
        // 已判定修不了的位置:修复总是重解析整个文件,不越过它的话其后的错误就没机会尝试。
        var unrepairable: Token? = null
        while (true) {
            val mark = unrepairable
            val first = current.errors.firstOrNull { mark == null || after(it, mark) } ?: break
            val next = insertSeparator(current.tokens, current.errors, first, session)
                ?: cutDeclValueAtNewline(current.tokens, current.errors, first, session)
            if (next == null) {
                unrepairable = first.token
                continue
            }
            fixed += next.second
            current = next.first
        }
        val items = fixed + current.errors.map { SyntaxItem.Error(it) }
        return current to items.sortedWith(compareBy({ it.line }, { it.col }))
    }

    /**
     * 同一行的两条语句之间缺分隔符:在第二条语句的开头补一个分号重解析。候选位置是这条
     * 错误的 token,或它前面的名字(尾随 lambda 的标签 `name@` 让预测多吃进第二句开头的
     * 名字,错误才落到下一个 token 上);候选必须像一条语句的开头。只有重解析后这条错误
     * 消失或严格后移才算数:别的原因造成的错误不会被误报成缺分隔符。
     */
    private fun insertSeparator(
        tokens: List<Token>,
        errors: List<RawError>,
        first: RawError,
        session: RepairSession,
    ): Pair<Attempt, List<SyntaxItem>>? {
        val index = first.token.tokenIndex
        if (index !in tokens.indices) return null
        val candidates = buildList {
            val nameIndex = previousSignificantIndex(tokens, index)
            val name = tokens.getOrNull(nameIndex)
            // 名字前面的 token 必须是同一行上一条语句的结尾。
            if (name != null && name.type == LumosLexer.NAME && name.line == first.token.line &&
                startsStatement(tokens, nameIndex)
            ) {
                add(nameIndex)
            }
            if (startsStatement(tokens, index)) add(index)
        }
        val lexerError = session.firstLexerError
        for (at in candidates) {
            if (lexerError != null && !beforeTokens(tokens[at], lexerError)) continue
            val semicolon = synthetic(LumosLexer.SEMI, ";", tokens[at])
            val next = session.reparse(tokens.subList(0, at) + semicolon + tokens.subList(at, tokens.size)) ?: return null
            if (improves(errors, next.errors, tokens[at])) {
                return next to listOf(SyntaxItem.Separator(tokens[at].line, tokens[at].charPositionInLine))
            }
        }
        return null
    }

    /**
     * 初值被换行截断的声明:`val N: i32 =` 之后直接换行,下一行起头一条声明(`fun bad() …`)。
     * 等号后没有值,解析器却会把下一行的 `fun` 当作表达式位的东西吞进初值(函数类型能起头
     * 表达式),语法树从此脱轨、后面的声明整条丢失。在等号后补一个占位值,让声明在换行处收束;
     * 修复有效的判据与分隔符相同(换行处的错误消失或严格后移)。原错误(表达式在换行处被中断)
     * 照常报出,被截断的声明记为 [SyntaxItem.CutDecl](lenient 装载下隔离)。
     */
    private fun cutDeclValueAtNewline(
        tokens: List<Token>,
        errors: List<RawError>,
        first: RawError,
        session: RepairSession,
    ): Pair<Attempt, List<SyntaxItem>>? {
        // 报错 token 是换行;换行前一个显著 token 是 `=`;换行后一个显著 token 起头一条声明。
        if (first.token.type != LumosLexer.NL) return null
        val eqIndex = previousSignificantIndex(tokens, first.token.tokenIndex)
        val eq = tokens.getOrNull(eqIndex) ?: return null
        if (eq.type != LumosLexer.ASSIGN) return null
        val next = nextSignificantIndex(tokens, first.token.tokenIndex)?.let(tokens::get) ?: return null
        if (next.type !in DECL_KEYWORDS) return null
        val lexerError = session.firstLexerError
        if (lexerError != null && !beforeTokens(eq, lexerError)) return null
        val placeholder = synthetic(LumosLexer.NAME, "<初值被换行截断>", eq)
        val repaired = session.reparse(tokens.subList(0, eqIndex + 1) + placeholder + tokens.subList(eqIndex + 1, tokens.size))
            ?: return null
        if (!improves(errors, repaired.errors, eq)) return null
        return repaired to listOf(SyntaxItem.Error(first), SyntaxItem.CutDecl(eq.line, eq.charPositionInLine))
    }

    /**
     * 修复有效的判据:from 处或其后的第一条错误,修复后消失或严格后移(from 之前的错误
     * 不参与——修复总是重解析整个文件,它们原样保留)。
     */
    private fun improves(oldErrors: List<RawError>, newErrors: List<RawError>, from: Token): Boolean {
        val old = firstErrorFrom(oldErrors, from) ?: return false
        val now = firstErrorFrom(newErrors, from)
        return now == null || after(now, old.token)
    }

    /** at 处或其后的第一条错误(按位置取最小)。 */
    private fun firstErrorFrom(errors: List<RawError>, at: Token): RawError? =
        errors.filterNot { before(it, at) }.minWithOrNull(compareBy({ it.line }, { it.col }))

    /** e 的报点在 token 之前。 */
    private fun before(e: RawError, token: Token): Boolean =
        e.line < token.line || (e.line == token.line && e.col < token.charPositionInLine)

    /** token 在给定位置(行,列)之前。 */
    private fun beforeTokens(token: Token, at: Pair<Int, Int>): Boolean =
        token.line < at.first || (token.line == at.first && token.charPositionInLine < at.second)

    /** e 的报点严格晚于 token。 */
    private fun after(e: RawError, token: Token): Boolean =
        e.line > token.line || (e.line == token.line && e.col > token.charPositionInLine)

    /** token[i] 像是"紧跟在同一行前一条语句后面的语句起点":是语句能以之开头的 token,且
     *  与前一个显著 token 同行、后者能结束一条语句(块开括号/箭头/else 之后是首句,不缺分隔符;
     *  词法错误留下的坏 token 之后也不是)。
     */
    private fun startsStatement(tokens: List<Token>, i: Int): Boolean {
        val t = tokens[i]
        if (t.type !in STMT_START) return false
        val prev = previousSignificant(tokens, i) ?: return false
        return prev.line == t.line && prev.type in STMT_END
    }

    /** index 之前最近的默认通道 token 的下标(空白与注释在隐藏通道;NL 是默认通道的真实
     *  token:隔着换行即不同行);没有则 -1。 */
    private fun previousSignificantIndex(tokens: List<Token>, index: Int): Int {
        for (i in index - 1 downTo 0) {
            if (tokens[i].channel == Token.DEFAULT_CHANNEL) return i
        }
        return -1
    }

    private fun previousSignificant(tokens: List<Token>, index: Int): Token? =
        tokens.getOrNull(previousSignificantIndex(tokens, index))

    /** index 之后最近的默认通道非换行 token 的下标;没有则 null。 */
    private fun nextSignificantIndex(tokens: List<Token>, index: Int): Int? {
        for (i in index + 1 until tokens.size) {
            val t = tokens[i]
            if (t.channel == Token.DEFAULT_CHANNEL && t.type != LumosLexer.NL) return i
        }
        return null
    }

    /** 修复用的人造 token:类型与文本给定,位置落在 at 上。经 at 的来源工厂创建——错误恢复
     *  在文件尾补"缺失的 token"时要读前一个 token 的来源。 */
    private fun synthetic(type: Int, text: String, at: Token): Token {
        val source = at.tokenSource
        return source.tokenFactory.create(
            org.antlr.v4.runtime.misc.Pair(source, source.inputStream), type, text, Token.DEFAULT_CHANNEL,
            at.startIndex, at.startIndex - 1, at.line, at.charPositionInLine,
        )
    }
}

/**
 * 注解实参个数的形态校验,与声明种类无关:带体/无体函数之外的位置也适用。
 * 常量、无体 ffi 声明与 use 此前完全不校验——`@when()` 写在 fun 上报「需要恰一个条件
 * 表达式」,写在 val 前却被静默接受。放置(哪些声明允许哪些注解)不在此列。
 *  做成 DiagnosticBag 的扩展,放在 parse 层:use 在装载阶段(Load)展开,那里没有 Check
 *  实例;依赖方向是 sema -> parse。
 */
internal fun DiagnosticBag.reportAnnotationArityErrors(annotations: List<Modifier>) {
    for (a in annotations) {
        val expected = when (a.name) {
            "requires" -> "@requires 需要恰一个布尔表达式(@requires(x >= 0 && x < 100))"
            "ensures" -> "@ensures 需要恰一个布尔表达式(@ensures(result >= 0))"
            "when" -> "@when 需要恰一个条件表达式(判据:%%manifest.arch/env 与字符串字面量的比较)"
            else -> null
        }
        if (expected != null && a.values.size != 1) error(Category.Syntax, a.span, expected)
    }
}
