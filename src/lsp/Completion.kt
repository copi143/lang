package lumos.lsp

import lumos.ast.BuiltinRegistry
import lumos.ast.DefConstDecl
import lumos.ast.EnumDecl
import lumos.ast.FunDecl
import lumos.ast.MarkDecl
import lumos.ast.Pattern
import lumos.ast.StructDecl
import lumos.ast.TypeAst
import lumos.ast.VariantTypeDecl
import lumos.ast.standard.*
import lumos.diag.DiagnosticBag
import lumos.parse.Load
import lumos.parse.LumosLexer
import lumos.sema.Check
import org.antlr.v4.runtime.CharStreams
import org.antlr.v4.runtime.Token
import org.eclipse.lsp4j.CompletionItemKind

/**
 * textDocument/completion(与悬停/跳转同层的第三件查询)。
 *
 * 与 hover/definition 的关键差别:**补全的常态就是残缺代码**——被补全的那半个
 * 名字本身就是"未定义名字"错误。因此这里不做"Check 失败即空",而是:
 *
 * 1. lenient 解析(ANTLR 错误恢复产出残缺树,use 依赖照常展开);
 * 2. 尽力 Check(忽略失败——顺带回填 NameExpr.symbol 与 BuiltinRegistry);
 * 3. 候选来自三层:语法层作用域走(局部绑定)+ 尽力 Check 的符号定型
 *    (接收者字段/枚举列)+ 声明表(全局符号/关键字)。
 *
 * 三个上下文:
 * - **普通位置**:局部绑定 + 全局声明 + 保留类型名 + 内建 + 关键字;
 * - **`.` 之后**:接收者为 struct 时的字段、enum 表行值时的列、UFCS 的
 *   内建与全局函数(`recv.f()` 等价 `f(recv, ...)`,对任意接收者成立);
 * - **`::` 之后**:`Result::` 的 ok/err(文法里 `::` 仅此一处)。
 *
 * 局部绑定的可见性按"声明位置在光标之前"近似(无词法作用域区间信息,
 * 同名取声明最晚者≈内层遮蔽);光标在两个函数之间时会看到前一函数的
 * 尾部绑定——过度提供而非错提供,编辑器前缀过滤下代价可忽略。
 */
object Completion {

    data class Item(val label: String, val kind: CompletionItemKind, val detail: String?)

    /** 文法关键字(含 true/false 字面量;来自 LumosLexer.g4 的保留词表)。 */
    private val keywords = listOf(
        "act", "as", "bitcast", "break", "continue", "def", "else", "enum", "fail", "false",
        "for", "fun", "if", "in", "leave", "mark", "match", "mut", "or", "pin", "return",
        "struct", "to", "true", "use", "val", "var", "variant", "while", "with", "wrap",
    )

    /** 书写白名单内的内建类型名(language-design §53)。 */
    private val typeNames = listOf(
        "bool", "string", "char", "name",
        "i8", "i16", "i32", "i64", "i128", "u8", "u16", "u32", "u64", "u128", "f32", "f64",
    )

    fun complete(text: String, fileName: String, line0: Int, colU16: Int): List<Item> {
        val offset = offsetOf(text, line0, colU16) ?: return emptyList()
        if (inLiteralOrComment(text, offset)) return emptyList()

        // 前缀与上下文触发词。
        var start = offset
        while (start > 0 && text[start - 1].let { it.isLetterOrDigit() || it == '_' }) start--
        val prefix = text.substring(start, offset)
        val before = text.substring(0, start)
        val context = when {
            before.endsWith("::") -> Context.ColonColon(identBefore(before.dropLast(2)))
            before.endsWith(".") -> Context.Dot(identBefore(before.dropLast(1)))
            else -> Context.Plain
        }

        val program = try {
            val bag = DiagnosticBag()
            Load.load(text, fileName, bag, lenient = true)
        } catch (_: Exception) {
            null
        }
        // 尽力 Check:失败不致命——登记过的内建名录与已回填的符号照常可用。
        if (program != null) {
            try {
                Check(DiagnosticBag()).check(program)
            } catch (_: Exception) {
                // 残缺代码常态;已回填的部分符号保留在 AST 上。
            }
        }

        val raw = when (context) {
            is Context.Plain -> plainCandidates(program, line0, colU16)
            is Context.Dot -> dotCandidates(program, context.receiver, line0, colU16)
            is Context.ColonColon -> colonColonCandidates(context.qualifier)
        }
        return raw
            .filter { prefix.isEmpty() || it.label.startsWith(prefix) }
            .distinctBy { it.label }
            .sortedBy { it.label }
    }

    private sealed interface Context {
        data object Plain : Context
        data class Dot(val receiver: String?) : Context
        data class ColonColon(val qualifier: String?) : Context
    }

    // ---------------------------------------------------------------- 候选

    private fun plainCandidates(program: Program?, line0: Int, colU16: Int): List<Item> {
        val items = mutableListOf<Item>()
        keywords.forEach { items += Item(it, CompletionItemKind.Keyword, null) }
        typeNames.forEach { items += Item(it, CompletionItemKind.Class, "内建类型") }
        BuiltinRegistry.registered.forEach { items += Item(it, CompletionItemKind.Function, "内建函数") }
        if (program == null) return items

        program.decls.forEach { d ->
            when (d) {
                is FunDecl -> items += Item(
                    d.name, CompletionItemKind.Function,
                    "(" + d.params.joinToString { it.name + ": " + typeText(it.type) } + ")" +
                        (d.returnType?.let { " -> " + typeText(it) } ?: ""),
                )

                is StructDecl -> items += Item(d.name, CompletionItemKind.Class, "struct")
                is VariantTypeDecl -> {
                    items += Item(d.name, CompletionItemKind.Class, "variant")
                    d.variants.forEach { v ->
                        items += Item(
                            v.name, CompletionItemKind.EnumMember,
                            v.payload?.let { "${d.name} 载荷 " + typeText(it) } ?: d.name,
                        )
                    }
                }

                is EnumDecl -> {
                    items += Item(d.name, CompletionItemKind.Enum, "enum 表")
                    d.rows.forEach { items += Item(it.name, CompletionItemKind.EnumMember, "${d.name} 行") }
                }

                is DefConstDecl -> items += Item(d.name, CompletionItemKind.Constant, "编译期常量")
                is MarkDecl -> items += Item(d.name, CompletionItemKind.Class, "mark 标记类型")
                else -> {}
            }
        }
        localsAt(program, line0, colU16).forEach { (name, info) ->
            items += Item(name, CompletionItemKind.Variable, info.typeText)
        }
        return items
    }

    private fun dotCandidates(program: Program?, receiver: String?, line0: Int, colU16: Int): List<Item> {
        if (receiver == null) return emptyList()
        val items = mutableListOf<Item>()

        // 接收者定型三级:引用位符号扫描 → 声明位值符号 → 语法层注记/构造器。
        val locals = localsAt(program, line0, colU16)
        val sema = receiverSymbol(program, receiver, line0, colU16)?.type ?: locals[receiver]?.semaType
        val structName = when {
            sema is lumos.ast.SemaType.Struct -> sema.name
            else -> locals[receiver]?.let { info ->
                val annotated = info.typeText?.takeIf { program?.decls?.any { d -> d is StructDecl && d.name == it } == true }
                annotated ?: info.ctorStruct
            }
        }
        if (structName != null) {
            (program?.decls?.filterIsInstance<StructDecl>()?.firstOrNull { it.name == structName })
                ?.fields?.forEach { f -> items += Item(f.name, CompletionItemKind.Field, typeText(f.type)) }
        }
        // enum 表行值:列访问。
        if (sema is lumos.ast.SemaType.Variant) {
            (program?.decls?.filterIsInstance<EnumDecl>()?.firstOrNull { it.name == sema.name })
                ?.columns?.forEach { c -> items += Item(c.name, CompletionItemKind.Field, typeText(c.type)) }
        }

        // UFCS:内建与全局函数对任意接收者可用(recv.f() == f(recv, ...))。
        BuiltinRegistry.registered.forEach { items += Item(it, CompletionItemKind.Function, "内建(UFCS)") }
        program?.decls?.filterIsInstance<FunDecl>()?.forEach { d ->
            items += Item(
                d.name, CompletionItemKind.Function,
                "(recv, " + d.params.joinToString { it.name + ": " + typeText(it.type) } + ")" +
                    (d.returnType?.let { " -> " + typeText(it) } ?: ""),
            )
        }
        return items
    }

    private fun colonColonCandidates(qualifier: String?): List<Item> =
        if (qualifier == "Result") {
            listOf(
                Item("ok", CompletionItemKind.EnumMember, "Result 构造:成功"),
                Item("err", CompletionItemKind.EnumMember, "Result 构造:错误"),
            )
        } else {
            emptyList()
        }

    // ---------------------------------------------------------------- 局部作用域(语法层)

    data class BindingInfo(val typeText: String?, val ctorStruct: String?, val semaType: lumos.ast.SemaType?)

    /**
     * 光标处可见的局部绑定:包住光标的函数(近似:声明起点在光标前的最后一个)
     * 内,声明位置在光标之前的全部绑定,同名取最晚声明(≈内层遮蔽)。
     */
    private fun localsAt(program: Program?, line0: Int, colU16: Int): Map<String, BindingInfo> {
        if (program == null) return emptyMap()
        val cursor = Cursor(line0 + 1, colU16)
        val fn = program.decls.filterIsInstance<FunDecl>()
            .filter { it.span.line <= cursor.line }.lastOrNull() ?: return emptyMap()
        val w = ScopeWalk(cursor, variantNames(program))
        fn.params.forEach { w.bind(it.name, typeText(it.type), null, it.span) }
        w.block(fn.body)
        return w.out
    }

    private class Cursor(val line: Int, val col: Int)

    private fun variantNames(program: Program): Set<String> =
        program.decls.filterIsInstance<VariantTypeDecl>().flatMap { d -> d.variants.map { it.name } }.toSet() +
            program.decls.filterIsInstance<EnumDecl>().flatMap { t -> t.rows.map { it.name } }

    private class ScopeWalk(
        private val cursor: Cursor,
        private val variantNames: Set<String>,
    ) {
        val out = LinkedHashMap<String, BindingInfo>()

        fun bind(
            name: String,
            typeText: String?,
            ctorStruct: String?,
            span: lumos.diag.Span,
            semaType: lumos.ast.SemaType? = null,
        ) {
            if (name == "_" || name.isEmpty()) return
            val visible = span.line < cursor.line || (span.line == cursor.line && span.col <= cursor.col)
            if (visible) out[name] = BindingInfo(typeText, ctorStruct, semaType)
        }

        fun block(b: Block) = b.stmts.forEach(::stmt)

        fun stmt(s: Stmt) {
            when (s) {
                is BindStmt -> {
                    expr(s.value)
                    // 声明位符号定型:值是简单名字时借尽力 Check 回填的符号
                    // (如 val r = Alpha → Variant(E)),供 `.` 补全分派字段/列。
                    bind(
                        s.name, typeText(s.type), (s.value as? NewExpr)?.typeName, s.span,
                        (s.value as? NameExpr)?.symbol?.type,
                    )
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
                    expr(s.start); s.end?.let(::expr)
                    bind(s.name, null, null, s.span)
                    block(s.body)
                }

                is ReturnStmt -> s.value?.let(::expr)
                is LeaveStmt -> s.value?.let(::expr)
                is ExprStmt -> expr(s.expr)
                else -> {}
            }
        }

        private fun lvalue(lv: LValue) {
            when (lv) {
                is FieldLValue -> lvalue(lv.receiver)
                is IndexLValue -> {
                    lvalue(lv.receiver); expr(lv.index)
                }

                is DerefLValue -> expr(lv.expr)
                else -> {}
            }
        }

        fun expr(e: StandardExpr?) {
            when (e) {
                null -> {}
                is LambdaExpr -> {
                    e.params.forEach { (n, t) -> bind(n, typeText(t), null, e.span) }
                    block(e.body); e.tailExpr?.let(::expr)
                }

                is MatchExpr -> {
                    expr(e.scrutinee)
                    e.arms.forEach { arm ->
                        pattern(arm.pattern)
                        expr(arm.result)
                    }
                }

                is CatchExpr -> {
                    expr(e.left)
                    e.errBind?.let { bind(it, null, null, e.span) }
                    expr(e.right)
                }

                is BinaryExpr -> {
                    expr(e.left); expr(e.right)
                }

                is BitNotExpr -> expr(e.inner)
                is UnaryMinus -> expr(e.inner)
                is CastExpr -> expr(e.inner)
                is FieldExpr -> expr(e.receiver)
                is IndexExpr -> {
                    expr(e.receiver); expr(e.index)
                }

                is CallExpr -> {
                    expr(e.callee); e.args.forEach(::expr)
                }

                is ArrayLit -> e.elements.forEach(::expr)
                is GroupExpr -> expr(e.inner)
                is WrapExpr -> expr(e.inner)
                is IfExpr -> {
                    expr(e.cond); block(e.thenBlock); e.elseBlock?.let(::block)
                }

                is BlockExpr -> block(e.block)
                is FailExpr -> e.value?.let(::expr)
                is ResultExpr -> e.args.forEach(::expr)
                else -> {}
            }
        }

        /** 模式绑定:裸名是捕获(除非是变体成员名),`some(x)` 绑内层 x。 */
        private fun pattern(p: Pattern?) {
            when (p) {
                null, is Pattern.Wildcard, is Pattern.Int, is Pattern.Invalid -> {}
                is Pattern.Name -> {
                    if (p.inner != null) {
                        pattern(p.inner)
                    } else if (p.name !in variantNames) {
                        bind(p.name, null, null, p.span)
                    }
                }

                is Pattern.Result -> pattern(p.inner)
            }
        }
    }

    // ---------------------------------------------------------------- 尽力 Check 的符号定型

    /**
     * 包住光标的函数内,同名 NameExpr 中光标前最近者的符号(Check 回填;
     * 残缺树下可能部分回填,查不到返回 null,由语法层兜底)。
     * 限定在包住光标的函数:否则笔误的接收者名会从更早函数捡到同名绑定的
     * 符号,按错误类型提供字段(错提供比不提供更糟)。
     */
    private fun receiverSymbol(program: Program?, name: String, line0: Int, colU16: Int): lumos.ast.Symbol? {
        if (program == null) return null
        val cursor = Cursor(line0 + 1, colU16)
        // 与 localsAt 同启发:声明起点在光标前的最后一个函数(无区间信息)。
        val enclosing = program.decls.filterIsInstance<FunDecl>()
            .filter { it.span.line <= cursor.line }.lastOrNull() ?: return null
        var best: lumos.ast.Symbol? = null
        var bestSpan: lumos.diag.Span? = null

        fun visit(e: StandardExpr?) {
            when (e) {
                is NameExpr -> if (e.name == name && e.symbol != null) {
                    val before = e.span.line < cursor.line || (e.span.line == cursor.line && e.span.col <= cursor.col)
                    if (before && (bestSpan == null || later(e.span, bestSpan!!))) {
                        best = e.symbol; bestSpan = e.span
                    }
                }

                is CallExpr -> {
                    visit(e.callee); e.args.forEach(::visit)
                }

                is BinaryExpr -> {
                    visit(e.left); visit(e.right)
                }

                is IndexExpr -> {
                    visit(e.receiver); visit(e.index)
                }

                is FieldExpr -> visit(e.receiver)
                is GroupExpr -> visit(e.inner)
                else -> {}
            }
        }

        fun visitStmt(st: Stmt) {
            when (st) {
                is BindStmt -> visit(st.value)
                is ExprStmt -> visit(st.expr)
                is ReturnStmt -> st.value?.let(::visit)
                is IfStmt -> {
                    visit(st.cond); st.thenBlock.stmts.forEach(::visitStmt); st.elseBlock?.stmts?.forEach(::visitStmt)
                }

                is WhileStmt -> {
                    visit(st.cond); st.body.stmts.forEach(::visitStmt)
                }

                else -> {}
            }
        }

        enclosing.body.stmts.forEach(::visitStmt)
        return best
    }

    private fun later(a: lumos.diag.Span, b: lumos.diag.Span): Boolean =
        a.line > b.line || (a.line == b.line && a.col > b.col)

    // ---------------------------------------------------------------- 工具

    /** (0 基行, UTF-16 列) -> 全文索引;越界返回 null。 */
    private fun offsetOf(text: String, line0: Int, colU16: Int): Int? {
        val lines = text.split('\n')
        val line = lines.getOrNull(line0) ?: return null
        return lines.take(line0).sumOf { it.length + 1 } + colU16.coerceIn(0, line.length)
    }

    /** 标识符立即前缀(如 `val x = p.of` 的 `p`);可能为 null。 */
    private fun identBefore(text: String): String? {
        var end = text.length
        while (end > 0 && text[end - 1] == ' ') end-- // `s .` 之间容忍空格
        var start = end
        while (start > 0 && text[start - 1].let { it.isLetterOrDigit() || it == '_' }) start--
        return if (start < end) text.substring(start, end) else null
    }

    /**
     * 光标是否在字符串或注释内(不补全)。跑真 LumosLexer:给光标前缀拼上
     * 哨兵 [SENTINEL] 让未闭合的字符串/块注释得以在光标后闭合成 token,
     * 再按 token 区间判定"光标在内":
     * - 字符串/块注释:start 在光标前且 stop 达到光标(由哨兵收尾——
     *   自然闭合的 token 一定整体停在光标之前);
     * - 行注释:无闭符,token 吃到光标前一字符即在内(stop >= 光标-1);
     * - 字符字面量永不抑制('A 无闭引号,语法上还未成字面量,补全照常)。
     *
     * 与旧手写状态机的两处已知差(均为单键瞬态位置,这里的行为更合理):
     * 光标在 `//`/`/*` 两字符之间不抑制(第二斜杠未敲,还算注释);
     * 在 `*/` 两字符之间抑制(斜杠未敲,注释仍开)。
     */
    private fun inLiteralOrComment(text: String, offset: Int): Boolean {
        val prefix = text.substring(0, offset.coerceAtMost(text.length))
        // LSP 光标偏移按 UTF-16 码元计,ANTLR token 索引按码点计——统一到码点。
        val cpOffset = prefix.codePointCount(0, prefix.length)
        val lexer = LumosLexer(CharStreams.fromString(prefix + SENTINEL))
        lexer.removeErrorListeners()
        while (true) {
            val t = lexer.nextToken()
            if (t.type == Token.EOF) return false
            if (t.startIndex >= cpOffset) continue // 哨兵区域产生的 token
            val inside = when (t.type) {
                LumosLexer.STRING, LumosLexer.BLOCK_COMMENT -> t.stopIndex >= cpOffset
                LumosLexer.LINE_COMMENT -> t.stopIndex >= cpOffset - 1
                else -> false
            }
            if (inside) return true
        }
    }

    /** 哨兵:首个 `"` 闭串(或与串尾反斜杠配成转义),中段闭块注释,末 `"` 兜底闭串。 */
    private const val SENTINEL = "\" */\""

    /** 类型注记的文本形态(细节列展示用,非权威)。 */
    internal fun typeText(t: TypeAst?): String? = when (t) {
        null -> null
        is lumos.ast.NamedType ->
            if (t.args.isEmpty()) t.name
            else t.name + t.args.joinToString(", ", "<", ">") { typeText(it) ?: "?" }

        is lumos.ast.ParenType -> "(" + (typeText(t.inner) ?: "?") + ")"
        is lumos.ast.SliceType -> "[]" + (typeText(t.inner) ?: "?")
        is lumos.ast.ArrayType -> "[" + t.size + "]" + (typeText(t.inner) ?: "?")
        is lumos.ast.PtrType -> "[" + (typeText(t.inner) ?: "?") + "]"
        is lumos.ast.AddrType -> "Addr<" + (typeText(t.inner) ?: "?") + ">"
        is lumos.ast.OrType -> (typeText(t.ok) ?: "?") + " or " + (typeText(t.err) ?: "?")
        is lumos.ast.FunType, is lumos.ast.ActType -> {
            val f = t as lumos.ast.FunType
            "(" + f.params.joinToString { typeText(it) ?: "?" } + ") -> " + (f.ret?.let { typeText(it) } ?: "()")
        }
    }
}
