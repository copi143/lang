package lumos.dsl

import lumos.ast.Decl
import lumos.standard.ast.StandardExpr
import lumos.standard.ast.Stmt

/**
 * DSL 处理器的接口（展开层）。
 *
 * 编译器在构建语法树时遇到 DSL 词，把它的名字与正文交给登记过的处理器；处理器返回语法树——
 * 替换这个词位置的表达式，以及要插入别处的语法树（所在顶层声明之前的定义、所在语句之前的语句）。
 * 编译器把返回的树拼进普通的 Program，下游（名字解析、检查、下降、LSP）不感知 DSL。
 *
 * 树由处理器经 [DslContext] 的能力构造：把一段 lumos 源码解析成树，位置对齐到正文，处理器产出的
 * 代码的诊断因此指回源码。内嵌处理器也可以直接构造 Standard AST 节点。
 *
 * 当前处理器登记在编译器内（[DslRegistry]）；做成 jar 扩展包时，处理器只依赖本文件与
 * [DslContext] 的这几个能力即可原样迁移——树以源码片段的形式过边界，由编译器侧的同一套
 * 解析与拼接能力重建。
 */

/** 编译器交给处理器的 DSL 词：名字与正文原文，以及正文首字符在源码中的 1 基行、0 基码点列。 */
data class DslWord(
    val name: String,
    val value: String,
    val line: Int,
    val column: Int,
)

/** 处理器的产出：都是语法树，由编译器拼进正在构建的 Program。 */
class DslExpansion(
    /** 替换 DSL 词的表达式（DSL 词是字面量位的表达式）。 */
    val expr: StandardExpr,
    /** 插入到包含这个词的顶层声明之前：处理器生成的类型、函数、常量等定义。 */
    val decls: List<Decl> = emptyList(),
    /** 插入到包含这个词的语句之前：处理器生成的局部绑定等。 */
    val statements: List<Stmt> = emptyList(),
)

interface DslProcessor {
    /** 本处理器负责的 DSL 名字（DSL 词里紧贴反引号的那个）。 */
    val names: Set<String>

    /** 展开一个 DSL 词。无法产出时用 [DslContext.error] 点名后 [DslContext.giveUp]。 */
    fun expand(word: DslWord, ctx: DslContext): DslExpansion
}

/** 编译器提供给处理器的能力。行列均相对 DSL 词所在的文件（1 基行、0 基码点列）。 */
interface DslContext {
    /** 正在展开的 DSL 词。 */
    val word: DslWord

    /** 报一条诊断（语法类，Error）。 */
    fun error(line: Int, column: Int, message: String)

    /** 把一段 lumos 源码解析成表达式；片段首行的首列对齐到 [line]/[column]（默认是正文首字符）。 */
    fun expr(source: String, line: Int = word.line, column: Int = word.column): StandardExpr

    /** 把一段 lumos 源码解析成声明列表（对齐规则同 [expr]）。 */
    fun decls(source: String, line: Int = word.line, column: Int = word.column): List<Decl>

    /** 把一段 lumos 源码解析成语句列表（对齐规则同 [expr]）。 */
    fun statements(source: String, line: Int = word.line, column: Int = word.column): List<Stmt>

    /**
     * 共享定义只生成一次：本文件内第一次以 [key] 调用时执行 [produce] 并返回其结果，之后返回空列表。
     * 多个 DSL 词共用的类型、函数用它产出，避免重复定义。
     */
    fun <T> once(key: String, produce: () -> List<T>): List<T>

    /** 本文件内唯一的名字（合法标识符）：[prefix] 加序号。 */
    fun fresh(prefix: String): String

    /** 处理器无法产出时调用：以已经报出的诊断为准，这个词不展开。 */
    fun giveUp(): Nothing
}

/** 处理器登记表：DSL 名字 → 处理器。一个名字只能有一个处理器。 */
object DslRegistry {
    private val byName = linkedMapOf<String, DslProcessor>()

    init {
        BuiltinDslProcessors.all.forEach(::register)
    }

    fun find(name: String): DslProcessor? = byName[name]

    fun register(processor: DslProcessor) {
        for (name in processor.names) {
            require(name !in byName) { "DSL 名 `$name` 已由 ${byName.getValue(name)::class.simpleName} 处理" }
            byName[name] = processor
        }
    }

    internal fun unregister(processor: DslProcessor) {
        processor.names.forEach { byName.remove(it) }
    }
}

/** 处理器放弃展开的控制流异常（[DslContext.giveUp]），由宿主捕获。 */
internal class DslGiveUp : RuntimeException(null, null, false, false)
