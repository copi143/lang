package lumos.standard.parse

import lumos.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span
import lumos.shared.fs.FileSystem
import lumos.shared.fs.RealFileSystem
import lumos.standard.ast.Program
import lumos.standard.ast.UseDecl
import java.nio.file.Path

/**
 * 文件根装载(docs/name-system.md §6/§8)。
 *
 * 装载图从入口出发:use 递归、同一文件只装载一次(身份键 = 规范形绝对路径)、
 * **自环拒绝**(直接 use 自身)、深环静默跳过重入(环上折返名由 Check 的
 * 归属判定屏蔽)。非入口文件的**单段顶层名**改写为内部名 `mN$原名`
 * (N = 装载序号；入口不前缀——单文件程序零变化);含点名的声明
 * (契约实现 `fun A.foo`)不机械改写，由 Check 按文件语境解析。
 * 非入口文件的 main 是普通私有函数(不删除)。
 */
object Load {
    /** overlay:编辑器(LSP)在内存中打开的文档优先于磁盘内容；磁盘行为不受影响。 */
    fun load(
        source: String,
        fileName: String,
        diagnostics: DiagnosticBag,
        overlay: (Path) -> String? = { null },
        lenient: Boolean = false,
        fs: FileSystem = RealFileSystem(),
    ): Program {
        val entry = Path.of(fileName).toAbsolutePath().normalize()
        val ctx = Loader(diagnostics, overlay, lenient, fs)
        if (fs.open(entry)?.isDir ?: false) {
            // 清单 src=目录:入口文件 = 目录中的 main.lm(名字约定,缺失点名),
            // 目录是它的互见环境;其余成员的 main 私有(不冲突)。
            val mainLm = fs.resolve(entry, "main.lm")
            if (!(fs.open(mainLm)?.isFile ?: false)) {
                diagnostics.error(
                    Category.Syntax, Span.none,
                    "src 是目录但缺 main.lm(目录入口的执行入口约定):$entry",
                )
                return Program(emptyList())
            }
            ctx.directory(entry, Span.none, entryStem = "main")
        } else {
            ctx.file(source, entry, Span.none, isEntry = true, parentKey = null)
        }
        return ctx.finishProgram()
    }

    internal class ParsedFile(
        val path: String,
        val index: Int,
        val isEntry: Boolean,
        val decls: List<Decl>,
        val rawUses: List<UseDecl>,
        /** pub 短名 → 内部名(pub 声明直系；转发随后并入)。 */
        val ownExports: MutableMap<String, String>,
        val imports: MutableMap<String, String>,
        /** pub use 的(别名→目标键),exports 二遍计算用。 */
        val reExports: MutableMap<String, String>,
        /** 通导入声明(模式|null, 目标键);finish 二遍展开。 */
        val globSpecs: MutableList<Pair<String?, String>> = mutableListOf(),
        /** 子模块导航(目录虚拟模块:stem → 成员键)。 */
        var submodules: Map<String, String> = emptyMap(),
        /** use :: 导入(别名 → 段)。 */
        var globalUses: Map<String, List<String>> = emptyMap(),
    ) {
        val shortNames = mutableMapOf<String, String>()
    }

    internal class Loader(
        private val diagnostics: DiagnosticBag,
        private val overlay: (Path) -> String?,
        private val lenient: Boolean,
        private val fs: FileSystem = RealFileSystem(), // 默认真实文件系统，测试可注入
    ) {
        private val done = LinkedHashMap<String, ParsedFile>()
        private val visiting = mutableSetOf<String>()
        private var nextIndex = 1 // 入口 0 不占号

        fun file(source: String?, path: Path, span: Span, isEntry: Boolean, parentKey: String?): ParsedFile? {
            val key = fs.toAbsoluteNormalized(path).toString()
            done[key]?.let { return it }
            // 自环(直接引用自身)先于环判定:拒绝。
            if (parentKey != null && key == parentKey) {
                diagnostics.error(Category.Syntax, span, "use 自环(文件引用自身)")
                return null
            }
            if (key in visiting) return null // 深环:静默跳过(装载由外层完成;折返名 Check 屏蔽)
            visiting += key
            val text: String
            if (source != null) {
                text = source
            } else if (overlay(path) != null) {
                text = overlay(path)!!
            } else {
                val file = fs.open(path)?.asFile ?: run {
                    diagnostics.error(Category.Syntax, span, "找不到文件 $path")
                    visiting.remove(key)
                    return null
                }
                text = file.readText() ?: run {
                    diagnostics.error(Category.Syntax, span, "读取文件失败 $path")
                    visiting.remove(key)
                    return null
                }
            }
            val parsed = Parse.parse(text, key, diagnostics, lenient)
            val index = if (isEntry) 0 else nextIndex++
            val prefix = if (isEntry) "" else "m$index$"
            // 依赖相对路径以入口所在目录为基准;入口可只存在于内存/overlay(不要求磁盘存在)。
            val dir = fs.toAbsoluteNormalized(path).parent ?: Path.of(".").toAbsolutePath()

            // 先装载依赖(use 递归),再定型本文件名表。
            val imports = mutableMapOf<String, String>()
            val reExports = mutableMapOf<String, String>()
            val ownExports = mutableMapOf<String, String>()
            val localGlobSpecs = mutableListOf<Pair<String?, String>>()
            val localGlobalUses = mutableMapOf<String, List<String>>()
            val rawUses = mutableListOf<UseDecl>()
            val renamed = mutableListOf<Decl>()
            for (d in parsed.decls) {
                when (d) {
                    is UseDecl -> {
                        rawUses += d
                        if (d.path.startsWith("::")) {
                            // use vec = ::std.x.y:记录(别名 → 段),Check 按清单语境注入文件根。
                            val segs = d.path.removePrefix("::").split('.')
                            if (segs.any { it.isEmpty() }) {
                                diagnostics.error(Category.Name, d.span, "use :: 路径非法:${d.path}")
                                continue
                            }
                            val alias = d.alias ?: segs.last()
                            if (alias in localGlobalUses) {
                                diagnostics.error(Category.Name, d.span, "重复的别名 $alias")
                            }
                            localGlobalUses[alias] = segs
                            continue
                        }
                        // 通配形态:路径以 .* 结尾;目标可为文件或目录。
                        val isGlob = d.path.endsWith(".*")
                        val rawPath = if (isGlob) d.path.dropLast(2) else d.path
                        val targetDirCandidate = fs.resolve(dir, rawPath)
                        val isDirTarget =
                            fs.open(targetDirCandidate)?.isDir ?: false || (!fs.exists(targetDirCandidate) && !rawPath.endsWith(
                                ".lm"
                            ))
                        val stem = if (isDirTarget) {
                            validateDirPath(rawPath, d.span, diagnostics) ?: continue
                        } else {
                            validateUsePath(rawPath, d.span, diagnostics) ?: continue
                        }
                        val target = targetDirCandidate.toString()
                        val dep = if (isDirTarget) {
                            directory(targetDirCandidate, d.span)
                        } else {
                            file(null, Path.of(target), d.span, isEntry = false, parentKey = key)
                        }
                        if (isGlob) {
                            // 通导收集(finish 二遍展开,转发面先算完)。
                            val pattern = d.alias
                            if (pattern != null && pattern.count { it == '*' } != 1) {
                                diagnostics.error(
                                    Category.Name, d.span,
                                    "通配改名的别名必须恰含一个 *:$pattern",
                                )
                                continue
                            }
                            localGlobSpecs += pattern to target
                            continue
                        }
                        val alias = d.alias ?: stem
                        if (alias in imports) {
                            diagnostics.error(Category.Name, d.span, "重复的别名 $alias")
                            continue
                        }
                        imports[alias] = target
                        if (d.pub) reExports[alias] = target
                    }

                    else -> {
                        val r = rename(d, prefix)
                        renamed += r
                        val pub = when (d) {
                            is FunDecl -> d.pub
                            is StructDecl -> d.pub
                            is DefConstDecl -> d.pub
                            is ContractDecl -> d.pub
                            is VariantTypeDecl -> d.pub
                            is EnumDecl -> d.pub
                            is MarkDecl -> d.pub
                            else -> false
                        }
                        if (pub && d is SharedDecl && r is SharedDecl) {
                            ownExports[d.name] = r.name
                        }
                    }
                }
            }

            val f = ParsedFile(key, index, isEntry, renamed, rawUses, ownExports, imports, reExports)
            f.globSpecs += localGlobSpecs
            f.globalUses = localGlobalUses
            // 短名表:顶层名(含私有)→ 内部名;含点名(契约实现)不改不进短名表
            // (Check 按文件语境解析其段)。判定按点而非标识符字符:引号名字
            // (可含空格等任意字符)也是单段名,必须进表并前缀化。
            for (d in parsed.decls) {
                if (d is SharedDecl && !d.name.contains('.')) {
                    f.shortNames[d.name] = prefix + d.name
                }
            }
            visiting.remove(key)
            done[key] = f
            return f
        }

        fun finishProgram(): Program {
            val modules = finish()
            val decls = mutableListOf<Decl>()
            val declFiles = java.util.IdentityHashMap<Decl, String>()
            for (f in loaded()) {
                for (d in f.decls) {
                    decls += d
                    declFiles[d] = f.path
                }
            }
            return Program(decls, declFiles = declFiles, fileModules = modules.byPath)
        }

        fun loaded(): Collection<ParsedFile> = done.values

        /** 文件作为库模块装载(pub 面即库面;[Load.Loader] 的公开封装)。 */
        fun filePublic(path: Path, span: Span): ParsedFile? =
            file(null, path.toAbsolutePath().normalize(), span, isEntry = false, parentKey = null)

        /**
         * 目录导入(§6.1):扫描生成虚拟模块——只含 use 的合成命名空间。
         * 成员:直接 .lm 文件与子目录(递归同规则);名字排序装载(确定性);
         * 非法名报错;点开头隐藏排除;文件与子目录同名报错;空目录 = 空间。
         * 成员互见:每个成员自动 use 兄弟(私有,别名 = stem);互见名与默认
         * 预导入冲突 = 编译错误(自动注入不容许悄悄遮蔽默认名)。
         */
        fun directory(dirPath: Path, span: Span, entryStem: String? = null): ParsedFile? {
            val normalizedDir = fs.toAbsoluteNormalized(dirPath)
            val key = normalizedDir.toString()
            done[key]?.let { return it }
            if (key in visiting) return null
            visiting += key
            val index = nextIndex++
            val members = fs.open(normalizedDir)?.asDir?.list() ?: run {
                diagnostics.error(Category.Syntax, span, "列出目录失败 $dirPath")
                emptyList()
            }
            val fileStems = mutableMapOf<String, Path>()
            val dirStems = mutableMapOf<String, Path>()
            val children = mutableListOf<Pair<String, String>>() // stem -> 成员键(虚拟模块的子模块导航表)
            val virtual = ParsedFile(
                key, index, isEntry = false,
                decls = emptyList(), rawUses = emptyList(),
                ownExports = mutableMapOf(), imports = mutableMapOf(), reExports = mutableMapOf(),
            )
            val preludeNames = lumos.builtin.BuiltinTree.defaultPrelude.keys
            for (m in members) {
                val name = m.fileName.toString()
                if (name.startsWith(".")) continue // 隐藏排除
                if (name == lumos.entry.Manifest.FILE_NAME) continue // 清单文件不是目录成员(src = "." 布局)
                val stem: String
                if (fs.open(m)?.isDir ?: false) {
                    if (name.any { !it.isLetterOrDigit() && it != '_' && it != '-' } || name.startsWith("-") || name.endsWith(
                            "-"
                        )) {
                        diagnostics.error(Category.Name, span, "目录名必须是标识符形态(- 为例外):$name")
                        continue
                    }
                    stem = name.replace('-', '_')
                    if (stem in fileStems || stem in dirStems) {
                        diagnostics.error(Category.Name, span, "目录成员同名冲突:$stem")
                        continue
                    }
                    dirStems[stem] = m
                } else {
                    val dot = name.lastIndexOf('.')
                    if (dot != name.length - 3 || name.substring(dot + 1) != "lm") {
                        diagnostics.error(Category.Name, span, "目录成员后缀必须是 .lm:$name")
                        continue
                    }
                    val rawStem = name.substring(0, dot)
                    if (rawStem.isEmpty() || rawStem.any { !it.isLetterOrDigit() && it != '_' && it != '-' } || rawStem.startsWith(
                            "-"
                        ) || rawStem.endsWith("-")) {
                        diagnostics.error(Category.Name, span, "文件名 stem 必须是标识符形态(- 为例外):$rawStem")
                        continue
                    }
                    stem = rawStem.replace('-', '_')
                    if (stem in fileStems || stem in dirStems) {
                        diagnostics.error(Category.Name, span, "目录成员同名冲突:$stem")
                        continue
                    }
                    fileStems[stem] = m
                }
                if (stem in preludeNames) {
                    diagnostics.error(
                        Category.Name, span,
                        "目录成员 $stem 与默认预导入同名(自动互见不容许遮蔽默认名,请改名)",
                    )
                }
            }
            // 成员装载(排序确定);互见注入(兄弟 stem → 键,幂等)。
            val loadedMembers = mutableListOf<Pair<String, ParsedFile?>>()
            for ((stem, p) in (fileStems.entries.sortedBy { it.key } + dirStems.entries.sortedBy { it.key })) {
                // 入口目录:main.lm 约定的成员按入口装载(不前缀;其 main 即程序入口)。
                val child = if (fs.open(p)?.isDir ?: false) directory(p, span)
                else file(null, p, span, isEntry = stem == entryStem, parentKey = null)
                loadedMembers += stem to child
                if (child != null) children += stem to child.path
            }
            for ((stemA, a) in loadedMembers) {
                for ((stemB, b) in loadedMembers) {
                    if (stemA == stemB) continue
                    if (b != null && a != null) b.imports.putIfAbsent(stemA, a.path)
                }
            }
            // 虚拟模块导出面 = 各成员 pub 面并集(装载期即可定:成员已完成)。
            for (member in loadedMembers) {
                member.second?.let { virtual.ownExports.putAll(it.ownExports) }
            }
            virtual.submodules = children.toMap()
            visiting.remove(key)
            done[key] = virtual
            return virtual
        }

        /** 全图装载完成后计算导出面(pub use 转发递归并入;转发环上不并入 = 屏蔽)。 */
        fun finish(): FileModules {
            val out = FileModules()
            val computed = mutableSetOf<String>()
            fun exportsOf(f: ParsedFile, resolving: MutableSet<String>): Map<String, String> {
                if (f.path in computed) return f.ownExports
                if (f.path in resolving) return emptyMap() // 转发环:折返名不并入
                resolving += f.path
                for ((_, targetKey) in f.reExports) {
                    val target = done[targetKey] ?: continue
                    for ((short, internal) in exportsOf(target, resolving)) f.ownExports.putIfAbsent(short, internal)
                }
                resolving.remove(f.path)
                computed.add(f.path)
                return f.ownExports
            }
            for (f in done.values) exportsOf(f, mutableSetOf())
            // 通导展开(语义展开):目标面此时已完成(含转发);同名不同源 → 冲突标记。
            val globMap = HashMap<String, HashMap<String, String>>()
            val submodulesOf = done.values.associate { it.path to it.submodules }
            for (f in done.values) {
                val names = globMap.getOrPut(f.path) { HashMap() }
                for ((pattern, targetKey) in f.globSpecs) {
                    val target = done[targetKey] ?: continue
                    val star = pattern?.indexOf('*')
                    for ((short, internal) in target.ownExports) {
                        val name = when {
                            star == null -> short
                            else -> pattern.substring(0, star) + short + pattern.substring(star + 1)
                        }
                        when (names[name]) {
                            null -> names[name] = internal
                            FileModule.GLOB_CONFLICT -> {}
                            else -> if (names[name] != internal) names[name] = FileModule.GLOB_CONFLICT
                        }
                    }
                }
            }
            for (f in done.values) {
                out.byPath[f.path] = FileModule(
                    path = f.path,
                    index = f.index,
                    shortNames = f.shortNames,
                    exports = f.ownExports,
                    imports = f.imports,
                    isEntry = f.isEntry,
                    globNames = globMap[f.path] ?: emptyMap(),
                    submodules = submodulesOf[f.path] ?: emptyMap(),
                    globalUses = f.globalUses,
                )
            }
            return out
        }

        /** 单段顶层名前缀化;含点名(契约实现)与 UseDecl 原样。
         *  判定按点(引号名字的任意字符不影响其单段性)。 */
        private fun rename(d: Decl, prefix: String): Decl {
            if (prefix.isEmpty()) return d
            if (d !is SharedDecl) return d
            if (d.name.contains('.')) return d
            return when (d) {
                is FunDecl -> d.copy(name = prefix + d.name)
                is StructDecl -> d.copy(name = prefix + d.name)
                is DefConstDecl -> d.copy(name = prefix + d.name)
                is ContractDecl -> d.copy(name = prefix + d.name)
                is VariantTypeDecl -> d.copy(name = prefix + d.name)
                is EnumDecl -> d.copy(name = prefix + d.name)
                else -> d
            }
        }
    }
}
