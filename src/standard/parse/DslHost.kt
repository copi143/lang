package lumos.standard.parse

import lumos.dsl.DslContext
import lumos.dsl.DslGiveUp
import lumos.dsl.DslRegistry
import lumos.dsl.DslWord
import lumos.ast.Decl
import lumos.standard.ast.DslWordExpr
import lumos.standard.ast.StandardExpr
import lumos.standard.ast.Stmt
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span

/** 处理器产出片段的形态：表达式 / 语句序列 / 声明序列。 */
internal enum class FragmentKind { Expr, Stmts, Decls }

/**
 * 展开层的宿主：AstBuilder 建树时遇到 DSL 词，经它调用处理器，并把产出的树拼进正在构建的树。
 * 一个实例对应一次文件装载——处理器产出的定义归属这个文件，共享定义（[DslContext.once]）与
 * 唯一名字（[DslContext.fresh]）也以文件为范围。
 */
internal class DslHost(private val diagnostics: DiagnosticBag?, private val fileName: String?) {
    private companion object {
        /** 处理器产出的代码里又可以有 DSL 词；防止同类处理器互相触发无限展开。 */
        const val MAX_DEPTH = 16
    }

    private val onceKeys = mutableSetOf<String>()
    private var freshCounter = 0
    private var depth = 0

    /** 正在构建的顶层声明 / 语句（栈：嵌套时内层优先——处理器为它里面的词产出的树插在它之前）。 */
    private val topFrames = ArrayDeque<MutableList<Decl>>()
    private val stmtFrames = ArrayDeque<MutableList<Stmt>>()

    /** 片段建树复用本宿主（共享 once/fresh 计数与插入位）。 */
    private val fragmentBuilder: AstBuilder by lazy { AstBuilder(this) }

    /** 构建一条顶层声明：返回（处理器为它里面的 DSL 词产出的定义，这条声明）。 */
    fun <T> topLevel(build: () -> T): Pair<List<Decl>, T> {
        val frame = mutableListOf<Decl>()
        topFrames.addLast(frame)
        return try {
            frame to build()
        } finally {
            topFrames.removeLast()
        }
    }

    /** 构建一条语句：返回（处理器为它里面的 DSL 词产出的语句，这条语句）。 */
    fun <T> statement(build: () -> T): Pair<List<Stmt>, T> {
        val frame = mutableListOf<Stmt>()
        stmtFrames.addLast(frame)
        return try {
            frame to build()
        } finally {
            stmtFrames.removeLast()
        }
    }

    /** 展开一个 DSL 词：返回替换它的表达式。没有处理器的词原样返回（Check 点名）。 */
    fun expand(node: DslWordExpr): StandardExpr {
        val processor = DslRegistry.find(node.name) ?: return node
        if (depth >= MAX_DEPTH) {
            node.failed = true
            reportAt(node.span, Category.Unimplemented, "DSL 词 `${node.name}` 展开嵌套过深(处理器产出的代码里又有同类 DSL 词?)")
            return node
        }
        depth++
        try {
            val ctx = Context(DslWord(node.name, node.value, node.bodyLine, node.bodyColumn))
            var hostReported = false
            val expansion = try {
                processor.expand(ctx.word, ctx)
            } catch (_: DslGiveUp) {
                null
            } catch (e: RuntimeException) {
                hostReported = true
                reportAt(node.span, Category.Unimplemented, "DSL 处理器 `${node.name}` 失败: ${e::class.simpleName}: ${e.message}")
                null
            }
            if (expansion == null) {
                // 未展开的词留在树里但不再由 Check 重复点名;到这里还一条诊断都没有(处理器放弃
                // 却没报错)时补一条。
                node.failed = true
                if (ctx.errors == 0 && !hostReported) reportAt(node.span, Category.Unimplemented, "DSL 词 `${node.name}` 未能展开")
                return node
            }
            if (expansion.decls.isNotEmpty()) {
                val frame = topFrames.lastOrNull()
                if (frame == null) {
                    reportAt(node.span, Category.Unimplemented, "DSL 词 `${node.name}` 在这个位置不能插入顶层定义")
                } else {
                    frame += expansion.decls
                }
            }
            if (expansion.statements.isNotEmpty()) {
                val frame = stmtFrames.lastOrNull()
                if (frame == null) {
                    reportAt(node.span, Category.Unimplemented, "DSL 词 `${node.name}` 在这个位置不能插入语句(它不在任何语句里)")
                } else {
                    frame += expansion.statements
                }
            }
            return expansion.expr
        } finally {
            depth--
        }
    }

    private fun reportAt(span: Span, category: Category, message: String) {
        diagnostics?.error(category, Span(span.line, span.left, span.left), message, fileName)
    }

    private inner class Context(override val word: DslWord) : DslContext {
        var errors = 0

        override fun error(line: Int, column: Int, message: String) {
            errors++
            diagnostics?.error(Category.Syntax, Span(line, column, column), "DSL `${word.name}`：$message", fileName)
        }

        override fun expr(source: String, line: Int, column: Int): StandardExpr =
            fragment(source, line, column, FragmentKind.Expr) as? StandardExpr ?: giveUp()

        @Suppress("UNCHECKED_CAST")
        override fun decls(source: String, line: Int, column: Int): List<Decl> =
            fragment(source, line, column, FragmentKind.Decls) as? List<Decl> ?: giveUp()

        @Suppress("UNCHECKED_CAST")
        override fun statements(source: String, line: Int, column: Int): List<Stmt> =
            fragment(source, line, column, FragmentKind.Stmts) as? List<Stmt> ?: giveUp()

        override fun <T> once(key: String, produce: () -> List<T>): List<T> =
            if (onceKeys.add(key)) produce() else emptyList()

        override fun fresh(prefix: String): String = "${prefix}_${++freshCounter}"

        override fun giveUp(): Nothing = throw DslGiveUp()

        /** 片段无法解析是处理器的缺陷：按未实现点名，带片段内的位置(已对齐到源码)。 */
        private fun fragment(source: String, atLine: Int, atColumn: Int, kind: FragmentKind): Any? =
            fragmentBuilder.buildFragment(source, atLine, atColumn, kind) { line, column, what ->
                errors++
                diagnostics?.error(
                    Category.Unimplemented, Span(line, column, column),
                    "DSL 处理器 `${word.name}` 产出的代码无法解析：$what", fileName,
                )
            }
    }
}
