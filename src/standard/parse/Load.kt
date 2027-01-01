package lumos.standard.parse

import lumos.ast.*
import lumos.project.ModuleId
import lumos.project.PackageId
import lumos.project.samePackageOf
import lumos.shared.diag.Category
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.LintSettings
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
 * (契约实现 `fun A.foo`)不机械改写，由 Check 按文件语境解析。静态成员常量(`val A.a`)
 * 的 owner 随本文件声明的类型一起内部化,成员名本身不是顶层名(不进短名表与可见面)。
 * 非入口文件的 main 是普通声明(不作入口;可见性同其它声明)。
 *
 * 可见性(docs/name-system.md §8):每个文件记两册可见面——`pub` 进导出面(FileModule.exports,
 * 包外也看得到);什么都不写的声明进包面(FileModule.packageExports,同包才看得到);`prv`
 * 不出文件。pub use 转发与目录虚拟模块都按原级别并入(转发不提升可见性),同名不同来源点名。
 *
 * 包面只对同包有意义:装载器经 [Loader.packageOf] 知道每个文件的包(清单归属;纯文件装载
 * 不设,全部同属匿名包),转发、目录合并、通配展开都**不带过包内可见的名字**——否则包外的
 * 目标经 pub use 转发后,它的包内可见名字会进入转发者所在包的包面,绕过包边界。
 */
object Load {
    /** 内容来源由 [fs] 决定;LSP 传分层文件系统(打开文档在内存层、其余回落磁盘)。 */
    fun load(
        source: String,
        fileName: String,
        diagnostics: DiagnosticBag,
        lenient: Boolean = false,
        fs: FileSystem = RealFileSystem(),
        lint: LintSettings = LintSettings(),
    ): Program {
        val entry = Path.of(fileName).toAbsolutePath().normalize()
        val ctx = Loader(diagnostics, lenient, fs, lint)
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
        val reExports: MutableMap<UseDecl, String>,
        /** 包内可见(没写 pub/prv)的短名 → 内部名;转发随后并入,级别不变。 */
        val ownPackageExports: MutableMap<String, String> = mutableMapOf(),
        /** 通导入声明(模式|null, 目标键);finish 二遍展开。 */
        val globSpecs: MutableList<Pair<String?, String>> = mutableListOf(),
        /** 子模块导航(目录虚拟模块:stem → 成员键)。 */
        var submodules: Map<String, String> = emptyMap(),
        /** use :: 导入(别名 → 段)。 */
        var globalUses: Map<String, List<String>> = emptyMap(),
        /** 具名 use :: 导入的声明位置(别名 → Span;pub use :: 转发除外)。 */
        var globalUseSpans: Map<String, Span> = emptyMap(),
        /** use ::alias.* 通配(声明, 目标模块段);finish 二遍展开。 */
        val globalGlobSpecs: MutableList<Pair<UseDecl, List<String>>> = mutableListOf(),
        /** pub use :: 转发(声明, 目标路径段);computeFaces 并入导出面。 */
        val globalReExports: MutableList<Pair<UseDecl, List<String>>> = mutableListOf(),
        /** 文件头里描述文件自身的注解(批量类已在建树时并入声明)。 */
        val fileAnnotations: List<Modifier> = emptyList(),
    ) {
        val shortNames = mutableMapOf<String, String>()
    }

    internal class Loader(
        private val diagnostics: DiagnosticBag,
        private val lenient: Boolean,
        private val fs: FileSystem = RealFileSystem(), // 默认真实文件系统，测试可注入
        private val lint: LintSettings = LintSettings(),
    ) {
        private val done = LinkedHashMap<String, ParsedFile>()
        private val visiting = mutableSetOf<String>()
        private var nextIndex = 1 // 入口 0 不占号

        /** 文件键 → 它的包;null = 无归属。须在装载任何文件之前设好(目录合并在装载期进行)。 */
        internal var packageOf: (String?) -> PackageId? = { null }

        /** 每包的全局根(别名 → 模块身份);finish 解析 use :: 通配/转发时使用。 */
        internal var globalRoots: Map<PackageId, Map<String, ModuleId>> = emptyMap()

        /** 两个文件是否同包(无归属的文件彼此同包 = 匿名包)。 */
        private fun samePackage(a: String?, b: String?): Boolean = samePackageOf(packageOf, a, b)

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
            val parsed = Parse.parse(text, key, diagnostics, lenient, lint)
            val index = if (isEntry) 0 else nextIndex++
            val prefix = if (isEntry) "" else "m$index$"
            // 依赖相对路径以入口所在目录为基准;入口可只存在于内存/overlay(不要求磁盘存在)。
            val dir = fs.toAbsoluteNormalized(path).parent ?: Path.of(".").toAbsolutePath()

            // 先装载依赖(use 递归),再定型本文件名表。
            val imports = mutableMapOf<String, String>()
            val reExports = mutableMapOf<UseDecl, String>()
            val ownExports = mutableMapOf<String, String>()
            val ownPackageExports = mutableMapOf<String, String>()
            val localGlobSpecs = mutableListOf<Pair<String?, String>>()
            val localGlobalUses = mutableMapOf<String, List<String>>()
            val localGlobalUseSpans = mutableMapOf<String, Span>()
            val localGlobalGlobSpecs = mutableListOf<Pair<UseDecl, List<String>>>()
            val localGlobalReExports = mutableListOf<Pair<UseDecl, List<String>>>()
            val rawUses = mutableListOf<UseDecl>()
            val renamed = mutableListOf<Decl>()
            for (d in parsed.decls) {
                when (d) {
                    is UseDecl -> {
                        // use 前后的注解此前无人校验(UseDecl.annotations 注释写「Check 按名点名裁决」,未实现):
                        // 至少先拦住实参个数不对的形态。
                        diagnostics.reportAnnotationArityErrors(d.annotations)
                        rawUses += d
                        if (d.path.startsWith("::")) {
                            // use vec = ::std.x.y / use ::std.* / pub use ::std.x:
                            // 单名记录(别名 → 段)供 Check 注入文件根;通配与转发在 finish 展开。
                            val raw = d.path.removePrefix("::")
                            val isGlob = raw.endsWith(".*")
                            val pathPart = if (isGlob) raw.dropLast(2) else raw
                            val segs = pathPart.split('.')
                            if (segs.any { it.isEmpty() }) {
                                diagnostics.error(Category.Name, d.span, "use :: 路径非法:${d.path}")
                                continue
                            }
                            if (isGlob) {
                                val pattern = d.alias
                                if (pattern != null && pattern.count { it == '*' } != 1) {
                                    diagnostics.error(
                                        Category.Name, d.span,
                                        "通配改名的别名必须恰含一个 *:$pattern",
                                    )
                                    continue
                                }
                                localGlobalGlobSpecs += d to segs
                                if (d.visibility == Visibility.Public) localGlobalReExports += d to segs
                                continue
                            }
                            val alias = d.alias ?: segs.last()
                            if (alias in imports || alias in localGlobalUses) {
                                diagnostics.error(Category.Name, d.span, "重复的别名 $alias")
                                continue
                            }
                            localGlobalUses[alias] = segs
                            // pub use :: 转发由 computeFaces 在装载期点名;其余留给 Check 在声明处解析。
                            if (d.visibility == Visibility.Public) localGlobalReExports += d to segs else localGlobalUseSpans[alias] = d.span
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
                        if (alias in imports || alias in localGlobalUses) {
                            diagnostics.error(Category.Name, d.span, "重复的别名 $alias")
                            continue
                        }
                        imports[alias] = target
                        if (d.visibility == Visibility.Public) reExports[d] = target
                    }

                    else -> {
                        // 静态成员常量不是可按名导入的顶层名(经 owner 类型访问):owner 是本文件
                        // 声明的类型时随类型一起内部化;不进可见面,也不进短名表。
                        val r = if (d is StaticValDecl) renameStatic(d, prefix, parsed.decls) else rename(d, prefix)
                        renamed += r
                        // 可见面按级别分册:pub 进导出面,默认(包内可见)进包面,prv 不出文件。
                        // 含点名的声明(契约实现)不是可按名导入的名字。
                        if (d is SharedDecl && d !is StaticValDecl && r is SharedDecl && !d.name.contains('.')) {
                            when (d.exportedVisibility) {
                                Visibility.Public -> ownExports[d.name] = r.name
                                Visibility.Package -> ownPackageExports[d.name] = r.name
                                Visibility.Private -> Unit
                            }
                        }
                    }
                }
            }

            val f = ParsedFile(
                key, index, isEntry, renamed, rawUses, ownExports, imports, reExports, ownPackageExports,
                fileAnnotations = parsed.fileAnnotations,
            )
            f.globSpecs += localGlobSpecs
            f.globalUses = localGlobalUses
            f.globalUseSpans = localGlobalUseSpans
            f.globalGlobSpecs += localGlobalGlobSpecs
            f.globalReExports += localGlobalReExports
            // 短名表:顶层名(含私有)→ 内部名;含点名(契约实现)不改不进短名表
            // (Check 按文件语境解析其段)。判定按点而非标识符字符:引号名字
            // (可含空格等任意字符)也是单段名,必须进表并前缀化。静态成员常量
            // (val A.a)的成员名不是顶层名(经 owner 类型访问),不进表。
            for (d in parsed.decls) {
                if (d is SharedDecl && d !is StaticValDecl && !d.name.contains('.')) {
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
            file(null, fs.toAbsoluteNormalized(path), span, isEntry = false, parentKey = null)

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
                if (name == lumos.project.Manifest.FILE_NAME) continue // 清单文件不是目录成员(src = "." 布局)
                val stem: String
                if (fs.open(m)?.isDir ?: false) {
                    val s = validateStem(name)
                    if (s == null) {
                        diagnostics.error(Category.Name, span, "目录名必须是标识符形态(- 为例外):$name")
                        continue
                    }
                    stem = s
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
                    val s = validateStem(rawStem)
                    if (s == null) {
                        diagnostics.error(Category.Name, span, "文件名 stem 必须是标识符形态(- 为例外):$rawStem")
                        continue
                    }
                    stem = s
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
            // 虚拟模块的可见面 = 各成员可见面的并集(装载期即可定:成员已完成),按级别分册。
            // 同名不同来源点名——此前是静默后者覆盖。同名即冲突,不分级别(包内访问者会歧义)。
            val dirLabel = "目录 ${normalizedDir.fileName}"
            val seen = mutableMapOf<String, String>() // 短名 → 已收入的成员 stem
            fun absorb(face: MutableMap<String, String>, stem: String, short: String, internal: String) {
                val prior = seen[short]
                if (prior == null) {
                    face[short] = internal
                    seen[short] = stem
                } else if (face[short] != internal) {
                    diagnostics.error(
                        Category.Name, span,
                        "$dirLabel 的成员 $prior 与 $stem 都导出了同名 $short;请在成员处消歧(改名,或收窄为 prv)",
                    )
                }
            }
            for ((stem, member) in loadedMembers) {
                val m = member ?: continue
                for ((short, internal) in m.ownExports) absorb(virtual.ownExports, stem, short, internal)
                // 成员的包内可见名字只在本目录与它同包时并入(目录的包 = 按路径归属解析)。
                if (samePackage(key, m.path)) {
                    for ((short, internal) in m.ownPackageExports) absorb(virtual.ownPackageExports, stem, short, internal)
                }
            }
            virtual.submodules = children.toMap()
            visiting.remove(key)
            done[key] = virtual
            return virtual
        }

        /**
         * 全图装载完成后计算可见面:pub use 转发递归并入两册(级别不变;转发环上不并入 = 屏蔽),
         * 再展开通配。本文件自己的声明优先于转发来的同名(显式优先);两条转发带来同名
         * 不同来源时点名(此前是静默先到者胜)。
         */
        fun finish(): FileModules {
            val out = FileModules()
            val computed = mutableSetOf<String>()
            // 转发来源:文件键 → (短名 → 带入它的别名),同名不同来源点名用;本文件声明不入表。
            val sources = mutableMapOf<String, MutableMap<String, String>>()
            fun absorb(f: ParsedFile, face: MutableMap<String, String>, short: String, internal: String, via: String, use: UseDecl) {
                val src = sources.getOrPut(f.path) { mutableMapOf() }
                if (src[short] == null) {
                    if (face[short] == null) {
                        face[short] = internal
                        src[short] = via
                    }
                } else if (src[short] != via && face[short] != internal) {
                    diagnostics.error(
                        Category.Name, use.span,
                        "pub use 转发:名字 $short 已由另一条转发(${src[short]})带入,同名不同来源;请改为逐名导入,或在其中一个模块里改名",
                    )
                }
            }
            val reportedGlobal = mutableSetOf<String>()
            fun reportGlobal(use: UseDecl, path: String) {
                val key = "${use.span.line}:${use.span.left}:$path"
                if (reportedGlobal.add(key)) {
                    diagnostics.error(Category.Name, use.span, ":: 路径不可达:$path")
                }
            }
            fun renamed(pattern: String?, short: String): String {
                val star = pattern?.indexOf('*') ?: return short
                return pattern.substring(0, star) + short + pattern.substring(star + 1)
            }
            fun resolveGlobalModule(filePath: String, segs: List<String>): ParsedFile? {
                if (segs.isEmpty()) return null
                val roots = packageOf(filePath)?.let { globalRoots[it] } ?: return null
                val firstKey = roots[segs[0]]?.key ?: return null
                var module = done[firstKey] ?: return null
                for (i in 1 until segs.size) {
                    val next = module.submodules[segs[i]] ?: return null
                    module = done[next] ?: return null
                }
                return module
            }
            /** 计算 f 的两册可见面;f 在转发环上(折返)时返回 false,调用方不并入。 */
            fun computeFaces(f: ParsedFile, resolving: MutableSet<String>): Boolean {
                if (f.path in computed) return true
                if (f.path in resolving) return false
                resolving += f.path
                for ((use, targetKey) in f.reExports) {
                    val target = done[targetKey] ?: continue
                    if (!computeFaces(target, resolving)) continue
                    for ((short, internal) in target.ownExports) absorb(f, f.ownExports, short, internal, use.name, use)
                    // 转发不提升可见性,也不带过包边界:目标的包内可见名字只在本文件与它同包时并入。
                    if (samePackage(f.path, target.path)) {
                        for ((short, internal) in target.ownPackageExports) {
                            absorb(f, f.ownPackageExports, short, internal, use.name, use)
                        }
                    }
                }
                for ((use, segs) in f.globalReExports) {
                    if (use.path.endsWith(".*")) {
                        val target = resolveGlobalModule(f.path, segs)
                        if (target == null) {
                            reportGlobal(use, "${segs.joinToString(".")}.*")
                            continue
                        }
                        if (!computeFaces(target, resolving)) continue
                        val pattern = use.alias
                        for ((short, internal) in target.ownExports) {
                            absorb(f, f.ownExports, renamed(pattern, short), internal, use.name, use)
                        }
                    } else {
                        val target = resolveGlobalModule(f.path, segs.dropLast(1))
                        if (target == null) {
                            reportGlobal(use, segs.joinToString("."))
                            continue
                        }
                        if (!computeFaces(target, resolving)) continue
                        val member = segs.last()
                        val internal = target.ownExports[member]
                        if (internal == null) {
                            reportGlobal(use, segs.joinToString("."))
                            continue
                        }
                        absorb(f, f.ownExports, member, internal, use.name, use)
                    }
                }
                resolving.remove(f.path)
                computed.add(f.path)
                return true
            }
            for (f in done.values) computeFaces(f, mutableSetOf())
            // 通导展开(语义展开):目标面此时已完成(含转发)。两册都只收与本文件同包的来源
            // (pub 天然如此;包内可见的名字不出包);同名不同源 → 冲突标记。
            val globMap = HashMap<String, HashMap<String, String>>()
            val globPackageMap = HashMap<String, HashMap<String, String>>()
            val submodulesOf = done.values.associate { it.path to it.submodules }
            val globalModuleImportsOf = HashMap<String, Map<String, String>>()
            for (f in done.values) {
                val moduleImports = LinkedHashMap<String, String>()
                for ((alias, segs) in f.globalUses) {
                    val target = resolveGlobalModule(f.path, segs)
                    if (target != null) moduleImports[alias] = target.path
                }
                globalModuleImportsOf[f.path] = moduleImports
            }
            for (f in done.values) {
                val names = globMap.getOrPut(f.path) { HashMap() }
                val packageNames = globPackageMap.getOrPut(f.path) { HashMap() }
                fun collect(face: Map<String, String>, into: HashMap<String, String>, pattern: String?) {
                    for ((short, internal) in face) {
                        val name = renamed(pattern, short)
                        when (into[name]) {
                            null -> into[name] = internal
                            FileModule.GLOB_CONFLICT -> {}
                            else -> if (into[name] != internal) into[name] = FileModule.GLOB_CONFLICT
                        }
                    }
                }
                for ((pattern, targetKey) in f.globSpecs) {
                    val target = done[targetKey] ?: continue
                    collect(target.ownExports, names, pattern)
                    if (samePackage(f.path, target.path)) collect(target.ownPackageExports, packageNames, pattern)
                }
                for ((use, segs) in f.globalGlobSpecs) {
                    val target = resolveGlobalModule(f.path, segs)
                    if (target == null) {
                        reportGlobal(use, "${segs.joinToString(".")}.*")
                        continue
                    }
                    collect(target.ownExports, names, use.alias)
                }
            }
            for (f in done.values) {
                out.byPath[f.path] = FileModule(
                    path = f.path,
                    index = f.index,
                    shortNames = f.shortNames,
                    exports = f.ownExports,
                    packageExports = f.ownPackageExports,
                    imports = f.imports,
                    isEntry = f.isEntry,
                    globNames = globMap[f.path] ?: emptyMap(),
                    globPackageNames = globPackageMap[f.path] ?: emptyMap(),
                    submodules = submodulesOf[f.path] ?: emptyMap(),
                    globalUses = f.globalUses,
                    globalUseSpans = f.globalUseSpans,
                    globalModuleImports = globalModuleImportsOf[f.path] ?: emptyMap(),
                    annotations = f.fileAnnotations,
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
                is OpaqueDecl -> d.copy(name = prefix + d.name)
                is DefConstDecl -> d.copy(name = prefix + d.name)
                is ContractDecl -> d.copy(name = prefix + d.name)
                is VariantTypeDecl -> d.copy(name = prefix + d.name)
                is EnumDecl -> d.copy(name = prefix + d.name)
                else -> d
            }
        }

        /** 静态成员的 owner 内部化:owner 是本文件声明的 struct(含泛型模板)时加 `mN$`
         *  前缀,与 [rename] 给类型的内部名对齐——mark 不在 [rename] 的前缀化之列,
         *  故 mark owner 同样保持原名。不是本文件声明的保持原名,Check 点名
         *  「静态成员只能声明在 owner 类型所在的文件」。 */
        private fun renameStatic(d: StaticValDecl, prefix: String, decls: List<Decl>): Decl {
            val local = decls.any { it is StructDecl && it.name == d.owner }
            return if (local) d.copy(owner = prefix + d.owner) else d
        }
    }
}
