package lumos.entry.lsp

import lumos.ast.*
import lumos.builtin.BuiltinTypes
import lumos.entry.Compiler
import lumos.sema.TypeDisplay
import lumos.shared.QuotedNames
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Severity
import lumos.shared.diag.Span
import lumos.shared.fs.FileSystem
import lumos.shared.fs.InMemoryFileSystem
import lumos.standard.ast.NameExpr
import lumos.standard.ast.NameLValue
import lumos.standard.ast.NewExpr
import lumos.standard.ast.ResultExpr

/**
 * 符号查询(textDocument/hover 与 textDocument/definition)。
 *
 * 遍历走共享骨架 StandardWalker(与语义高亮/补全同一份分派):
 * Load+Check 成功时收集名字引用(NameExpr /
 * NameLValue 携带 Check 回填的 symbol,遮蔽天然正确;NamedType 走类型表),
 * 找覆盖光标的那个。跳转经 Symbol.declSpan/declFile 定位(use 依赖的声明
 * 跳到其自身文件)。Check 失败(语法/语义错误)时返回 null——悬停与跳转
 * 不对残缺代码做猜测。
 */
object SymbolQuery {

    /** 名字引用:1 基行、0 基码点列、文本与解析出的符号;[visibility] 是顶层声明的可见性
     *  (局部绑定 / 内建为 null)——可见性没有关键字可看,悬停把它显示出来。 */
    data class NameRef(
        val line: Int,
        val col: Int,
        val text: String,
        val symbol: Symbol?,
        val visibility: Visibility? = null,
    )

    /** 悬停文档:结构化块序列(类型签名 + 所有权决策;块集见 [Doc])。 */
    fun hoverDocs(
        text: String,
        fileName: String,
        line: Int,
        colU16: Int,
        fs: FileSystem = InMemoryFileSystem()
    ): List<Doc>? {
        val ref = refAt(text, fileName, line, colU16, fs) ?: return null
        val sym = ref.symbol ?: return null
        val blocks = mutableListOf<Doc>(Doc.Code("lumos", TypeDisplay.symbol(sym)))
        // 顶层声明的可见性:prv / 包内可见(默认)/ pub。
        ref.visibility?.let { blocks += Doc.KV("可见性", visibilityLabel(it)) }
        // 函数局部绑定:追加所有权决策(move@末次使用 等;CoreOwnership 采集)。
        ownershipBlocks(text, fileName, sym, fs)?.let { blocks += it }
        return blocks
    }

    fun hover(text: String, fileName: String, line: Int, colU16: Int, fs: FileSystem = InMemoryFileSystem()): String? =
        hoverDocs(text, fileName, line, colU16, fs)?.let(::render)

    /** 所有权决策块(仅函数局部绑定;核心管线失败或无记录时 null)。 */
    private fun ownershipBlocks(text: String, fileName: String, sym: Symbol, fs: FileSystem): List<Doc>? {
        if (sym !is LocalSymbol && sym !is ParamSymbol) return null
        val program = try {
            Compiler().lowerToCore(text, fileName, fs)
        } catch (_: Exception) {
            return null
        }
        val entries = program.ownershipDecisions
            .filter { it.name == ((sym as? LocalSymbol)?.name ?: (sym as? ParamSymbol)?.name) }
        if (entries.isEmpty()) return null
        return listOf(
            Doc.KV("所有权", "决策链如下"),
            Doc.Bullet(entries.map { "**${it.kind}**: ${it.reason}(${it.spanText})" }),
        )
    }

    /** 声明位置(声明文件路径 + 1 基 span);null = 光标不在名字上或符号无位置。 */
    fun definition(
        text: String,
        fileName: String,
        line: Int,
        colU16: Int,
        fs: FileSystem = InMemoryFileSystem()
    ): Pair<String, Span>? {
        val ref = refAt(text, fileName, line, colU16, fs) ?: return null
        val sym = ref.symbol ?: return null
        val span = sym.declSpan
        if (span == Span.none) return null
        return (sym.declFile ?: fileName) to span
    }

    // ---------- 命中查找 ----------

    internal fun refAt(
        text: String,
        fileName: String,
        line0: Int,
        colU16: Int,
        fs: FileSystem = InMemoryFileSystem()
    ): NameRef? {
        val refs = collect(text, fileName, fs) ?: return null
        val lines = text.split('\n')
        val lineText = lines.getOrNull(line0) ?: return null
        val line1 = line0 + 1
        // LSP UTF-16 列 -> 码点列(与 Span.col 同基)。
        val cp = utf16ToCodepoint(lineText, colU16)
        // 名字 token 的码点起点 ≤ 光标 < 起点+长度;按最长命中取(引用重叠时优先)。
        return refs.filter { it.line == line1 && it.col <= cp && cp < it.col + it.text.length }
            .maxByOrNull { it.text.length }
    }

    /** 可见性的显示文案(没有关键字的一档写明"默认")。 */
    private fun visibilityLabel(v: Visibility): String = when (v) {
        Visibility.Private -> "文件私有(prv):只有本文件可见"
        Visibility.Package -> "包内可见(默认):本包之内可见,包外不可见"
        Visibility.Public -> "pub:所有人可见,包括依赖方"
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
    internal fun collect(text: String, fileName: String, fs: FileSystem = InMemoryFileSystem()): List<NameRef>? {
        val bag = DiagnosticBag()
        val fe = tryFrontend(text, fileName, bag, fs = fs)
        // 分析中途抛出或有语法/语义错误:不提供跳转(精确度优先于覆盖率)。
        val checked = fe.checked ?: return null
        if (bag.all.any { it.severity == Severity.Error }) return null

        val out = mutableListOf<NameRef>()
        val lines = text.split('\n')
        // 顶层声明的可见性,按符号身份建表(悬停显示):函数 / 常量查 Check 名录,
        // 类型查类型符号表;泛型函数与内建没有对应符号,不显示。
        val checker = fe.checker
        val visibilityBySymbol = java.util.IdentityHashMap<Symbol, Visibility>()
        if (checker != null) {
            for (d in checked.decls) {
                if (d !is SharedDecl) continue
                val sym = when (d) {
                    is FunDecl -> checker.functions[d.name]
                    is DefConstDecl -> checker.constants[d.name]
                    // 静态成员常量:经 owner 的静态成员表取符号(成员名不是顶层名)。
                    is StaticValDecl -> checker.staticMembers[d.owner]?.get(d.name)
                    else -> checked.typeSymbols[d.name]
                }
                if (sym != null) visibilityBySymbol[sym] = d.exportedVisibility
            }
        }
        fun nameOf(span: Span): String? {
            val t = lines.getOrNull(span.line - 1) ?: return null
            val limit = t.codePointCount(0, t.length)
            if (span.left >= limit) return null
            val start16 = t.utf16OffsetOfCpCol(span.left)
            // 引号名字:整个 $"..." 区间即名字 token(命中区间含引号)。
            QuotedNames.quotedSpanIn(t, start16)?.let { return t.substring(it) }
            var end16 = start16
            while (end16 < t.length && (t[end16].isLetterOrDigit() || t[end16] == '_')) end16++
            return if (end16 > start16) t.substring(start16, end16) else null
        }

        fun add(span: Span, symbol: Symbol?) {
            if (symbol == null) return
            val name = nameOf(span) ?: return
            out += NameRef(span.line, span.left, name, symbol, visibilityBySymbol[symbol])
        }

        // 任意宽度(iN/uN 按名生成)不在静态符号表:悬停时按名即时造条目。
        val staticSymbols = checked.typeSymbols
        val symbols = object : Map<String, Symbol> by staticSymbols {
            override fun get(key: String): Symbol? {
                staticSymbols[key]?.let { return it }
                if (key == "Self") {
                    return BuiltinTypeSymbol(
                        "Self", SemaType.Self, "契约签名的接收者占位(实现处被具体类型替换)",
                    )
                }
                val sema = BuiltinTypes.byName[key] ?: return null
                val bits = sema as? SemaType.Bits ?: return null
                val unsigned = bits.arith == NumArith.Unsigned
                return BuiltinTypeSymbol(key, sema, "${bits.width} 位${if (unsigned) "无" else ""}符号整数")
            }
        }
        val w = Collector(::add, symbols)
        checked.decls.forEach(w::decl)
        return out
    }

    /** 名字引用收集器(骨架见 [StandardWalker]):名字/构造点经 Check 回填的 symbol 定位。 */
    private class Collector(
        private val add: (Span, Symbol?) -> Unit,
        private val typeSymbols: Map<String, Symbol>,
    ) : StandardWalker() {
        override fun type(t: TypeAst?) {
            if (t is NamedType) add(t.span, typeSymbols[t.name])
            // super 递归内层:[T]/[T]/[T, n]/addr<T>/括号/或 类型的内层 NamedType
            // 也要收集(漏 super 曾使数组元素位的类型名悬停全空)。
            super.type(t)
        }

        override fun onNameLValue(lv: NameLValue) {
            add(lv.span, lv.symbol)
        }

        override fun onNameExpr(e: NameExpr) {
            add(e.span, e.symbol)
        }

        override fun onNewExpr(e: NewExpr) {
            add(e.span, typeSymbols[e.typeName])
        }

        override fun onResultExpr(e: ResultExpr) {
            add(e.span, typeSymbols[e.qualifier])
        }
    }
}
