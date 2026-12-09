package lumos.standard.parse

import lumos.parse.LumosLexer
import lumos.parse.LumosParser
import lumos.standard.ast.Program
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintSettings
import lumos.shared.diag.Span
import org.antlr.v4.runtime.*
import org.antlr.v4.runtime.atn.ATN
import org.antlr.v4.runtime.atn.ParserATNSimulator
import org.antlr.v4.runtime.atn.PredictionContextCache
import org.antlr.v4.runtime.atn.PredictionMode
import org.antlr.v4.runtime.dfa.DFA
import org.antlr.v4.runtime.misc.ParseCancellationException

object Parse {

    /** 声明关键字:只在顶层(或能力域块)合法,不能开启块内语句。 */
    private val DECL_KEYWORDS = setOf(
        LumosLexer.USE, LumosLexer.DEF, LumosLexer.FUN, LumosLexer.FFI, LumosLexer.CONTRACT,
        LumosLexer.PUB, LumosLexer.ACT, LumosLexer.IDENTITY, LumosLexer.STRUCT, LumosLexer.VARIANT,
        LumosLexer.ENUM, LumosLexer.MARK,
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
        val parser = LumosParser(tokens)
        // 块内声明的已报位置:同一 token 上 ANTLR 可能连报两种错误(no viable
        // alternative + missing '}'),按位置去重。
        val declInBlockReported = mutableSetOf<Pair<Int, Int>>()
        val listener = object : BaseErrorListener() {
            override fun syntaxError(
                recognizer: Recognizer<*, *>?,
                offendingSymbol: Any?,
                line: Int,
                charPositionInLine: Int,
                msg: String,
                e: RecognitionException?,
            ) {
                val token = offendingSymbol as? Token
                val declKeyword = token?.takeIf { isDeclInBlock(recognizer, it) }
                if (declKeyword != null && !declInBlockReported.add(line to charPositionInLine)) return
                val message = when {
                    token?.text?.contains('\n') == true ->
                        "表达式在换行处被中断:括号外的换行结束语句,跨行表达式请用小括号包裹"

                    msg.startsWith("token recognition error at: '#") ->
                        // #[/#{ 是单记号(数组/struct 构造符),与 :: => 一样不容内部空格。
                        "游离的 '#':构造标记 #[ (数组)与 #{ (struct)中间不能有空格"

                    msg.startsWith("token recognition error at: '\$") ->
                        // $ 只出现在引号名字 $"...":未闭合(断行/缺收引号)或游离的 $。
                        "游离或未闭合的 '\$\"':引号名字写作 \$\"...\"(单行,收引号不可缺)"

                    declKeyword != null -> {
                        // 块内声明:声明关键字落在语句起点。文法没有嵌套函数/局部
                        // 类型,裸报是"no viable alternative at input '{ fun'"加一串
                        // 恢复级联——首条点名意图。
                        val hint = if (declKeyword.type in FUN_LIKE) {
                            "——局部函数请用 lambda 绑定(val helper = lambda { ... })"
                        } else {
                            ""
                        }
                        "声明不能出现在块内:'${declKeyword.text}' 只能在顶层(或 @rawmem/@normal 块)声明$hint"
                    }

                    else -> msg
                }
                diagnostics.error(
                    Category.Syntax,
                    Span(line, charPositionInLine, charPositionInLine),
                    message,
                    fileName,
                )
            }
        }
        lexer.removeErrorListeners()
        lexer.addErrorListener(listener)
        // 解析器挂到当前代的预测缓存上(见 PredictionCache)。
        val generation = predictionCache
        parser.interpreter = ParserATNSimulator(parser, LumosParser._ATN, generation.dfas, generation.contexts)
        // 两段式解析:第一遍 SLL + Bail(快路径,语法正确时零错误处理开销,
        // 也不产生诊断);失败则倒带重跑 LL + 默认错误恢复——SLL 在歧义处
        // 可能误报,完整 LL 保证诊断与树形态和单遍解析一致。
        parser.removeErrorListeners()
        parser.interpreter.predictionMode = PredictionMode.SLL
        parser.errorHandler = BailErrorStrategy()
        val tree = try {
            parser.program()
        } catch (e: ParseCancellationException) {
            // parser.reset() 自带 input.seek(0),token 流倒带重放。
            parser.reset()
            parser.interpreter.predictionMode = PredictionMode.LL
            parser.errorHandler = DefaultErrorStrategy()
            parser.addErrorListener(listener)
            parser.program()
        } finally {
            trimPredictionCache(generation)
        }
        QuotedNameCheck.check(tokens, diagnostics)
        LayoutCheck.check(tree, tokens, diagnostics, lint)
        if (!lenient) diagnostics.check()
        return AstBuilder().build(tree)
    }
}
