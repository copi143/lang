package lumos.entry.lsp

import lumos.ast.*
import lumos.standard.ast.*
import lumos.builtin.BuiltinTypes
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span
import lumos.shared.fs.FileSystem
import lumos.shared.fs.InMemoryFileSystem
import lumos.entry.lsp.Completion.SENTINEL
import lumos.parse.LumosLexer
import lumos.sema.Check
import lumos.sema.Unions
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
 * 3. 候选来自三层：语法层作用域走(局部绑定)+ 尽力 Check 的符号定型
 *    (接收者字段/枚举列)+ 声明表(全局符号/关键字)。
 *
 * 三个上下文:
 * - **普通位置**:局部绑定 + 全局声明 + 保留类型名 + 内建 + 关键字;
 * - **`.` 之后**:接收者为 struct 时的字段、enum 表行值时的列、UFCS 的
 *   内建与全局函数(`recv.f()` 等价 `f(recv, ...)`,对任意接收者成立)、
 *   类型名接收者的变体成员/Result 构造器(`Color.red`/`Result.ok`);
 * - **`::` 之后**:全局根路径段(`::` 前缀位是全局根,中缀限定已退役)。
 *
 * 局部绑定的可见性按"声明位置在光标之前"近似(无词法作用域区间信息,
 * 同名取声明最晚者≈内层遮蔽);光标在两个函数之间时会看到前一函数的
 * 尾部绑定——过度提供而非错提供，编辑器前缀过滤下代价可忽略。
 */
object Completion {

    data class Item(val label: String, val kind: CompletionItemKind, val detail: String?)

    /**
     * 文法关键字(含 true/false 字面量；手工维护,须与 LumosLexer.g4 的保留词表同步,
     * 由 KeywordSyncTest 对照锁定)。`and`/`by` 是留给以后的保留字,文法未使用,不进补全。
     */
    private val keywords = listOf(
        "act", "as", "assert", "bitcast", "break", "continue", "def", "else", "enum", "fail", "false",
        "contract", "ffi", "for", "fun", "identity", "if", "impl", "in", "invariant", "leave", "mark",
        "match", "opaque",
        "mut", "or", "pin", "prv", "pub", "return", "struct", "to", "true", "use", "val", "var",
        "variant", "while", "with",
    )

    /** 内建类型候选(派生自 BuiltinTypes 名录;Unit 不作补全候选,Result 另计入)。 */
    private val typeNames: List<String> =
        (BuiltinTypes.all.map { it.name }.filter { it != "unit" && it != "never" }) + "Result"

    fun complete(text: String, fileName: String, line0: Int, colU16: Int, fs: FileSystem = InMemoryFileSystem()): List<Item> {
        val offset = offsetOf(text, line0, colU16) ?: return emptyList()
        if (inLiteralOrComment(text, offset)) return emptyList()

        // 前缀与上下文触发词。
        var start = offset
        while (start > 0 && text[start - 1].let { it.isLetterOrDigit() || it == '_' }) start--
        val prefix = text.substring(start, offset)
        val before = text.substring(0, start)
        val globalPath = globalPathBefore(before)
        val context = when {
            globalPath != null -> Context.ColonColon(globalPath)
            before.endsWith(".") -> Context.Dot(identBefore(before.dropLast(1)))
            else -> Context.Plain
        }

        // 尽力前端:失败不致命——登记过的内建名录与已回填的符号照常可用。
        val fe = tryFrontend(text, fileName, DiagnosticBag(), lenient = true, fs = fs)
        val program = fe.program
        val checker = fe.checker

        // 类型位判定(Plain 上下文):内建类型组候选只在类型上下文出现;
        // 用户类型名兼构造器身份(表达式位 Name#{}/Name.variant),照旧两处弹。
        val userTypeNames = userTypeNames(program)
        val typeCtx = context is Context.Plain &&
            isTypeContext(before, typeNames.toSet() + userTypeNames)

        val raw = when (context) {
            is Context.Plain -> plainCandidates(program, line0, colU16).let { items ->
                if (typeCtx) {
                    // 类型位:关键字收窄到类型位词 mut。
                    items.filter { it.kind != CompletionItemKind.Keyword || it.label == "mut" }
                } else {
                    // 表达式位:内建类型组不弹(输入 i 不出现 i32/i64/…)。
                    items.filter { it.label !in typeNames }
                }
            }

            is Context.Dot -> dotCandidates(program, checker, context.receiver, line0, colU16)
            is Context.ColonColon -> colonColonCandidates(program, fileName, context.path)
        }
        return raw
            .filter { item ->
                // 开放族(iN/uN/fN)只在精确等于档名时保留;封闭集照常前缀匹配。
                prefix.isEmpty() ||
                    item.label.startsWith(prefix) && (!isOpenNumeric(item.label) || item.label == prefix)
            }
            .distinctBy { it.label }
            .sortedBy { it.label }
    }

    private sealed interface Context {
        data object Plain : Context
        data class Dot(val receiver: String?) : Context
        data class ColonColon(val path: List<String>) : Context
    }

    private fun isIdentChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_'

    /** 光标前是否处于 `::` 全局路径中;返回分隔符之前的路径段(根处为空表),否则 null。 */
    private fun globalPathBefore(before: String): List<String>? {
        if (before.endsWith("::")) {
            val prev = before.dropLast(2)
            return if (prev.isEmpty() || !isIdentChar(prev.last())) emptyList() else null
        }
        if (!before.endsWith(".")) return null
        val end = before.length - 1
        var i = end
        while (i > 0 && (isIdentChar(before[i - 1]) || before[i - 1] == '.')) i--
        val chain = before.substring(i, end)
        val prefix = before.substring(0, i)
        if (!prefix.endsWith("::")) return null
        val beforeColon = prefix.dropLast(2)
        if (beforeColon.isNotEmpty() && isIdentChar(beforeColon.last())) return null
        if (chain.isEmpty()) return null
        val segs = chain.split('.')
        if (segs.any { it.isEmpty() }) return null
        return segs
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
                    "(${d.params.joinToString { "${it.name}: ${typeText(it.type)}" }})${d.returnType?.let { " -> ${typeText(it)}" } ?: ""}",
                )

                is StructDecl -> items += Item(d.name, CompletionItemKind.Class, "struct")
                // 联合是匿名类型(成员以类型命名,由带类型的绑定匹配):不作为构造器补全。
                is VariantTypeDecl -> if (!Unions.isUnionName(d.name)) {
                    items += Item(d.name, CompletionItemKind.Class, "variant")
                    d.variants.forEach { v ->
                        items += Item(
                            v.name, CompletionItemKind.EnumMember,
                            v.payload?.let { "${d.name} 载荷 ${typeText(it)}" } ?: d.name,
                        )
                    }
                }

                is EnumDecl -> {
                    items += Item(d.name, CompletionItemKind.Enum, "enum 表")
                    d.rows.forEach { items += Item(it.name, CompletionItemKind.EnumMember, "${d.name} 行") }
                }

                is DefConstDecl -> items += Item(d.name, CompletionItemKind.Constant, "编译期常量")
                is MarkDecl -> items += Item(d.name, CompletionItemKind.Class, "mark 标记类型")
                is OpaqueDecl -> items += Item(d.name, CompletionItemKind.Class, "opaque 不透明外部类型")
                is ContractDecl -> items += Item(d.name, CompletionItemKind.Interface, "契约")
                else -> {}
            }
        }
        localsAt(program, line0, colU16).forEach { (name, info) ->
            items += Item(name, CompletionItemKind.Variable, info.typeText)
        }
        return items
    }

    private fun dotCandidates(
        program: Program?,
        checker: Check?,
        receiver: String?,
        line0: Int,
        colU16: Int,
    ): List<Item> {
        if (receiver == null) return emptyList()
        val items = mutableListOf<Item>()
        val locals = localsAt(program, line0, colU16)

        // 类型名限定成员:Type.member —— Result 构造器(builtin)与用户
        // variant/enum 表类型的成员(限定名引用/构造)。接收者无局部绑定时按
        // 类型名解析(与 Check 的 typeMemberRef/typeQualifiedCall 同一套词法)。
        if (program != null && locals[receiver] == null) {
            if (receiver == "Result") {
                items += Item("ok", CompletionItemKind.EnumMember, "Result 构造:成功")
                items += Item("err", CompletionItemKind.EnumMember, "Result 构造:错误")
            } else {
                (program.decls.filterIsInstance<VariantTypeDecl>().firstOrNull { it.name == receiver && !Unions.isUnionName(it.name) })
                    ?.variants?.forEach { v ->
                        items += Item(
                            v.name, CompletionItemKind.EnumMember,
                            v.payload?.let { typeText(it) } ?: "无载荷(tag 值)",
                        )
                    }
                (program.decls.filterIsInstance<EnumDecl>().firstOrNull { it.name == receiver })
                    ?.rows?.forEach { r -> items += Item(r.name, CompletionItemKind.EnumMember, "表行(行值)") }
            }
            // 静态成员常量:A.a —— owner 是 struct/mark/泛型 struct 模板。按 owner 的源名匹配
            // (非入口文件的 owner 是内部名 mN$A;同名 owner 属于不同文件时一并给出——
            // 补全的纪律是过度提供而非错提供,级别不足由 Check 点名)。
            checker?.staticMembers?.forEach { (owner, members) ->
                if (owner.sourceName() != receiver) return@forEach
                members.forEach { (name, sym) ->
                    items += Item(
                        name, CompletionItemKind.Constant,
                        "静态成员常量 val: ${lumos.sema.TypeDisplay.type(sym.type)}",
                    )
                }
            }
        }

        // 接收者定型三级:引用位符号扫描 → 声明位值符号 → 语法层注记/构造器。
        val sema = receiverSymbol(program, receiver, line0, colU16)?.type ?: locals[receiver]?.semaType
        val structName = when {
            sema is SemaType.Struct -> sema.name
            else -> locals[receiver]?.let { info ->
                val annotated =
                    info.typeText?.takeIf { program?.decls?.any { d -> d is StructDecl && d.name == it } == true }
                annotated ?: info.ctorStruct
            }
        }
        if (structName != null) {
            (program?.decls?.filterIsInstance<StructDecl>()?.firstOrNull { it.name == structName })
                ?.fields?.forEach { f -> items += Item(f.name, CompletionItemKind.Field, typeText(f.type)) }
        }
        // enum 表行值:列访问。
        if (sema is SemaType.Variant) {
            (program?.decls?.filterIsInstance<EnumDecl>()?.firstOrNull { it.name == sema.name })
                ?.columns?.forEach { c -> items += Item(c.name, CompletionItemKind.Field, typeText(c.type)) }
        }

        // 能力集方法:接收者类型实现的契约身份(方法式调用位)。
        if (sema != null) {
            checker?.capabilitySets?.get(sema)?.forEach { id ->
                items += Item(id.funName, CompletionItemKind.Method, id.toString())
            }
        }
        // UFCS:内建与全局函数对任意接收者可用(recv.f() == f(recv, ...))。
        // 限定名实现(契约.函数)不在此列——它们只经能力集/限定式调用。
        BuiltinRegistry.registered.forEach { items += Item(it, CompletionItemKind.Function, "内建(UFCS)") }
        program?.decls?.filterIsInstance<FunDecl>()?.forEach { d ->
            if ('.' in d.name) return@forEach
            items += Item(
                d.name, CompletionItemKind.Function,
                "(recv, ${d.params.joinToString { "${it.name}: ${typeText(it.type)}" }})${d.returnType?.let { " -> ${typeText(it)}" } ?: ""}",
            )
        }
        return items
    }

    private fun colonColonCandidates(program: Program?, fileName: String, path: List<String>): List<Item> {
        if (program == null) return emptyList()
        val project = program.project ?: return emptyList()
        val roots = project.rootsFor(fileName)
        if (path.isEmpty()) {
            return roots.keys.map { Item(it, CompletionItemKind.Module, "依赖别名") }
        }
        val firstKey = roots[path[0]]?.key ?: return emptyList()
        var module = program.fileModules?.get(firstKey) ?: return emptyList()
        for (seg in path.drop(1)) {
            val nextKey = module.submodules[seg] ?: return emptyList()
            module = program.fileModules?.get(nextKey) ?: return emptyList()
        }
        val items = mutableListOf<Item>()
        module.submodules.keys.forEach { items += Item(it, CompletionItemKind.Module, "子模块") }
        module.exports.keys.forEach { items += Item(it, CompletionItemKind.Function, "导出") }
        return items
    }

    // ---------------------------------------------------------------- 类型位与候选分派

    /** 用户类型名(类型位候选 + `[` 泛型实参消歧;与 plainCandidates 的类型声明收集同源)。 */
    private fun userTypeNames(program: Program?): Set<String> =
        program?.decls?.mapNotNull { d ->
            when (d) {
                is StructDecl -> d.name
                is VariantTypeDecl -> d.name.takeUnless { Unions.isUnionName(it) }
                is EnumDecl -> d.name
                is ContractDecl -> d.name
                is MarkDecl -> d.name
                is OpaqueDecl -> d.name
                else -> null
            }
        }?.toSet() ?: emptySet()

    /**
     * 开放族(iN/uN/fN 数值梯子)候选:非空前缀只在**精确等于档名**时保留——
     * 任意宽度下任何前缀枚举都是误导性采样(`i3` 之外 i320 同样合法,
     * 弹 i32 暗示了不存在的东西);封闭集(bool/string/用户类型…)枚举即
     * 全集,照常前缀匹配。`isize` 以 i 开头但非数值形态,属封闭集。
     */
    private fun isOpenNumeric(label: String): Boolean =
        label.length >= 2 && label[0] in "iuf" && label.substring(1).all { it.isDigit() } &&
            BuiltinTypes.parseWidth(label) != null

    /**
     * 光标前文本是否处于"类型位"(类型候选只在类型上下文出现)。
     * 词法回扫,残缺安全;信号集第一版(宁漏勿错):
     * - `:`(非 `::`):val/var/参数/struct 字段/enum 列注解位;
     * - `as`/`as?`/`to`/`bitcast`:转换目标位;
     * - `->`(且紧前是 `)`):fun/act/def 声明返回位与 funType——lambda 体
     *   同用 ARROW 但其前不是 `)`,被排除(match 箭头是独立 token `=>`);
     * - `]`:`[T, N]` 定长尺寸位之后(下标后不会跟名字输入,误给代价可忽略);
     * - `[`:类型位链——紧前标识符是类型名 → 泛型实参位(`Name[T]`),
     *   是变量(下标)或 `=`/操作符(数组字面量)则非类型位;无标识符则递归
     *   链判(`: [`、`[[]` 嵌套);
     * - `*`:`*T` 的元素类型位,递归判断前缀本身是否处于类型位。
     *
     * 已知边界(保守不判,后续期望驱动收窄):`or` 右侧(`T or E` 的 err 位
     * ——or 也是值操作符,`x or 兜底值` 右侧是表达式)、`mut(`(类型与
     * mut 表达式同形)、`(` 内 funType 参数位(与调用实参同形)。
     */
    private fun isTypeContext(before: String, typeNames: Set<String>): Boolean {
        var i = before.length
        while (i > 0 && before[i - 1].isWhitespace()) i--
        if (i == 0) return false
        val head = before.substring(0, i)
        return when (val c = head.last()) {
            ':' -> !(head.length >= 2 && head[head.length - 2] == ':')
            ']' -> true
            '?' -> head.dropLast(1).trimEnd().endsWith("as")
            '*' -> isTypeContext(head.dropLast(1), typeNames)
            // `->` 返回位(尾字符是 >;比较 `a > ` 不以 -> 结尾被排除)。
            '>' -> head.endsWith("->") && head.dropLast(2).trimEnd().endsWith(")")
            '[' -> {
                val prev = head.dropLast(1).trimEnd()
                val ident = identBefore(prev)
                when {
                    ident != null -> ident in typeNames // Name[ :类型名 → 实参位;变量 → 下标
                    prev.isEmpty() -> false
                    else -> isTypeContext(prev, typeNames) // 链式起点递归(`: [`/`[[]`)
                }
            }

            else -> {
                val ident = identBefore(head) ?: return c == '['
                ident == "as" || ident == "to" || ident == "bitcast"
            }
        }
    }

    // ---------------------------------------------------------------- 局部作用域(语法层)

    data class BindingInfo(val typeText: String?, val ctorStruct: String?, val semaType: SemaType?)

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
        program.decls.filterIsInstance<VariantTypeDecl>().filterNot { Unions.isUnionName(it.name) }
            .flatMap { d -> d.variants.map { it.name } }.toSet() +
                program.decls.filterIsInstance<EnumDecl>().flatMap { t -> t.rows.map { it.name } }

    /**
     * 语法层作用域走(骨架见 [StandardWalker]):收集光标前可见的绑定——
     * 局部 val/var/mut、for 变量、lambda 参数、match 模式捕获、catch 的 err
     * 绑定;声明位值符号借尽力 Check 的回填(如 `val r = Alpha`)。
     */
    private class ScopeWalk(
        private val cursor: Cursor,
        private val variantNames: Set<String>,
    ) : StandardWalker() {
        val out = LinkedHashMap<String, BindingInfo>()

        fun bind(
            name: String,
            typeText: String?,
            ctorStruct: String?,
            span: Span,
            semaType: SemaType? = null,
        ) {
            if (name == "_" || name.isEmpty()) return
            val visible = span.line < cursor.line || (span.line == cursor.line && span.left <= cursor.col)
            if (visible) out[name] = BindingInfo(typeText, ctorStruct, semaType)
        }

        override fun type(t: TypeAst?) {} // 补全不消费类型位置

        override fun bindStmt(s: BindStmt) {
            expr(s.value)
            // 声明位符号定型:值是简单名字时借尽力 Check 回填的符号
            // (如 val r = Alpha → Variant(E)),供 `.` 补全分派字段/列。
            bind(
                s.name, typeText(s.type), (s.value as? NewExpr)?.typeName, s.span,
                (s.value as? NameExpr)?.symbol?.type,
            )
        }

        override fun onForVar(name: String, span: Span) {
            bind(name, null, null, span)
        }

        override fun lambdaExpr(e: LambdaExpr) {
            e.params.forEach { (n, t) -> bind(n, typeText(t), null, e.span) }
            block(e.body)
            e.tailExpr?.let(::expr)
        }

        override fun onErrBind(e: StandardExpr) {
            bind("e", null, null, e.span)
        }

        /** 模式绑定:裸名是捕获(除非是变体成员名),`some(x)` 绑内层 x。 */
        override fun pattern(p: Pattern) {
            when (p) {
                is Pattern.Name -> {
                    if (p.inner != null) {
                        pattern(p.inner)
                    } else if (p.name !in variantNames) {
                        bind(p.name, null, null, p.span)
                    }
                }

                is Pattern.Result -> pattern(p.inner)
                else -> {}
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
    private fun receiverSymbol(program: Program?, name: String, line0: Int, colU16: Int): Symbol? {
        if (program == null) return null
        val cursor = Cursor(line0 + 1, colU16)
        // 与 localsAt 同启发:声明起点在光标前的最后一个函数(无区间信息)。
        val enclosing = program.decls.filterIsInstance<FunDecl>().lastOrNull { it.span.line <= cursor.line } ?: return null
        var best: Symbol? = null
        var bestSpan: Span? = null

        fun visit(e: StandardExpr?) {
            when (e) {
                is NameExpr -> if (e.name == name && e.symbol != null) {
                    val before = e.span.line < cursor.line || (e.span.line == cursor.line && e.span.left <= cursor.col)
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
                else -> {}
            }
        }

        enclosing.body.stmts.forEach(::visitStmt)
        return best
    }

    private fun later(a: Span, b: Span): Boolean =
        a.line > b.line || (a.line == b.line && a.left > b.left)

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
                LumosLexer.STRING, LumosLexer.MSTRING, LumosLexer.DSTRING, LumosLexer.BLOCK_COMMENT -> t.stopIndex >= cpOffset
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
        is UnionType -> t.members.joinToString(" | ", "(", ")") { typeText(it) ?: "?" }
        is GlobalPathType -> "::${t.segments.joinToString(".")}"
        is BuiltinPathType -> t.segments.joinToString(".")
        is MutType -> "mut[${typeText(t.inner) ?: "?"}]"
        is TupleType -> t.fields.map { it.type }.joinToString(", ", "(", ")") { typeText(it) ?: "?" }
        is NamedType ->
            if (t.args.isEmpty()) t.name
            else t.name + t.args.joinToString(", ", "<", ">") { typeText(it) ?: "?" }

        is ParenType -> "(${typeText(t.inner) ?: "?"})"
        is SliceType -> "[${typeText(t.inner) ?: "?"}]"
        is ArrayType -> {
            val dimensions = mutableListOf<String>()
            var current: ArrayType = t
            while (current.fromMultiDim && current.inner is ArrayType) {
                dimensions += current.sizeText
                current = current.inner
            }
            dimensions += current.sizeText
            if (current.fromMultiDim) {
                "[${typeText(current.inner) ?: "?"}, ${dimensions.joinToString(", ")}]"
            } else {
                "[${typeText(t.inner) ?: "?"}, ${t.sizeText}]"
            }
        }
        is PtrType -> "&${typeText(t.inner) ?: "?"}"
        is AddrType -> """*${typeText(t.inner) ?: "?"}"""
        is OrType -> "${typeText(t.ok) ?: "?"} or ${typeText(t.err) ?: "?"}"
        is FunType ->
            "${t.color.label}(${t.params.joinToString { typeText(it) ?: "?" }}) -> ${t.ret?.let { typeText(it) } ?: "()"}"
    }
}
