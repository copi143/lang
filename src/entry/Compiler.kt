package lumos.entry

import lumos.ast.core.CoreProgram
import lumos.core.lowering.CoreToLow
import lumos.core.pipeline.CoreForm
import lumos.core.pipeline.CorePipeline
import lumos.core.pipeline.CoreVerifier
import lumos.low.LowCheck
import lumos.low.LowToLlvm
import lumos.sema.Check
import lumos.sema.Layout
import lumos.shared.diag.*
import lumos.shared.fs.FileSystem
import lumos.shared.fs.RealFileSystem
import lumos.shared.fs.TempDirs
import lumos.standard.ast.Program
import lumos.standard.lowering.CoreEval
import lumos.standard.lowering.Desugar
import lumos.standard.parse.GlobalRootLoader
import lumos.standard.parse.Load
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import kotlin.io.path.writeText

/** LLVM 是唯一的编译后端；源码先经过 Check、声明级 Layout，再进入 Core AST。 */
class Compiler(
    val lint: LintSettings = LintSettings(),
    /** Core 形态验证开关(-Xno-verify;默认开,见 CorePipeline 同名参数)。 */
    val verify: Boolean = true,
    /** clang 优化级别(-O0..-O3;默认 0,作用于用户 IR 与 rt.o 缓存键)。 */
    val optLevel: Int = 0,
) {
    internal class PreparedCore(
        val program: Program,
        val flat: Set<String>,
        val flatVariants: Set<String>,
        /** 契约实现名录(身份 → 归属类型 → 实现);单态化的身份分派解析表。 */
        val impls: Map<lumos.ast.ContractIdentity, Map<lumos.ast.SemaType, lumos.ast.FunSymbol>>,
        /** 泛型约束需求集(函数名 → 约束参数 → 契约身份需求)。 */
        val genericConstraints: Map<String, Map<String, Set<lumos.ast.ContractIdentity>>>,
        /** 具体类型的能力集；单态化后重新校验泛型约束。 */
        val capabilitySets: Map<lumos.ast.SemaType, Set<lumos.ast.ContractIdentity>>,
    )

    /** 最近一次 prepareCore 收集到的警告（CLI 打印用；LSP 自行读取 DiagnosticBag）。 */
    var warnings: List<Diagnostic> = emptyList()
        private set

    /** 清单模式装载:依赖图 + 主 src;全局根与清单归属随 Program 传递。 */
    internal fun loadManifestProgram(manifest: Manifest, fs: FileSystem = RealFileSystem()): Program {
        val diagnostics = DiagnosticBag()
        val ctx = Load.Loader(diagnostics, false, fs)
        val roots = GlobalRootLoader.loadDeps(
            manifest.path, { p ->
                val errs = mutableListOf<String>()
                val loaded = Manifest.load(p, { errs += it }, fs)
                if (loaded == null) errs.forEach { e -> diagnostics.error(Category.Name, Span.none, e) }
                loaded
            }, ctx, diagnostics, fs = fs
        ).roots
        if (fs.open(manifest.src)?.isDir ?: false) {
            ctx.directory(manifest.src, Span.none, entryStem = "main")
        } else {
            // src 是文件:按入口装载(不前缀;磁盘读取,与 Load.load 的单文件分支对齐)。
            ctx.file(null, manifest.src, Span.none, isEntry = true, parentKey = null)
        }
        val program = ctx.finishProgram()
        diagnostics.check()
        // 清单归属:文件在哪个清单的 src 之下就归属哪个(路径前缀)。
        val manifests = listOf(manifest) + collectDepManifests(manifest, fs)
        val fileManifest = HashMap<String, String>()
        for (fm in program.fileModules.orEmpty().keys) {
            val owner = manifests.lastOrNull { m ->
                val s = fs.toAbsoluteNormalized(m.src).toString()
                fm == s || fm.startsWith("$s/")
            }
            if (owner != null) fileManifest[fm] = fs.toAbsoluteNormalized(owner.path).toString()
        }
        // per-manifest prelude 配置(含依赖库各自的)。
        val manifestPreludes = HashMap<String, Any?>()
        val manifestPreludeErrors = HashMap<String, Any?>()
        for (m in manifests) {
            val key = fs.toAbsoluteNormalized(m.path).toString()
            manifestPreludes[key] = m.prelude
            manifestPreludeErrors[key] = m.preludeErrors
        }
        return program.copy(
            globalRoots = roots,
            fileManifest = fileManifest,
            manifestPreludes = manifestPreludes,
            manifestPreludeErrors = manifestPreludeErrors,
        )
    }

    /** 递归收集 path 依赖的清单(归属计算用;环由装载期拒绝)。 */
    private fun collectDepManifests(m: Manifest, fs: FileSystem = RealFileSystem()): List<Manifest> {
        val out = mutableListOf<Manifest>()
        val seen = mutableSetOf(fs.toAbsoluteNormalized(m.path).toString())
        fun walk(cur: Manifest) {
            for (dep in cur.deps.values) {
                if (dep is Manifest.Dep.Local) {
                    val p = fs.resolve(dep.dir, Manifest.FILE_NAME)
                    val key = fs.toAbsoluteNormalized(p).toString()
                    if (key !in seen) {
                        val sub = Manifest.load(p, { }, fs)
                        if (sub != null) {
                            seen += key
                            out += sub
                            walk(sub)
                        }
                    }
                }
            }
        }
        walk(m)
        return out
    }

    private fun prepareCore(
        source: String,
        fileName: String,
        fs: FileSystem = RealFileSystem(),
        mergePrelude: Boolean = true,
    ): PreparedCore {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, fileName, diagnostics, fs = fs, lint = lint)
        return prepareFromProgram(program, diagnostics, mergePrelude)
    }

    /** 清单模式入口:装载(依赖图 + 主 src)后走同一检查管线。 */
    internal fun prepareFromManifest(manifest: Manifest, fs: FileSystem = RealFileSystem()): PreparedCore {
        val diagnostics = DiagnosticBag()
        val program = loadManifestProgram(manifest, fs)
        return prepareFromProgram(program, diagnostics)
    }

    private fun prepareFromProgram(
        program0: Program,
        diagnostics: DiagnosticBag,
        mergePrelude: Boolean = true,
    ): PreparedCore {
        var program = program0
        diagnostics.check()
        val checker = Check(diagnostics, lint)
        program = checker.check(program)
        // prelude 直连声明并入:Core 生成需携带函数体(物化符号 ↔ Core 函数对应)。
        // 只在生成最终 IR 的入口并入(用户 shadow 的同名声明剔除——裸名走用户
        // 声明,%% 路径仍指真身);其余 Check 通道(rt_*.lm 编译/def 求值)不并入,
        // 否则 fn_find 在拼接 IR 里重复 define。
        // prelude 直连声明全量并入:Core/Low 内部名(prelude_*)与用户同名声明
        // 不撞名(同名即用户 shadow 裸名,%% 路径与 prelude 内部互调仍恒指真身)。
        if (mergePrelude) {
            val preludeDecls = lumos.builtin.BuiltinPrelude.decls
            if (preludeDecls.isNotEmpty()) {
                for (d in preludeDecls) program.declFiles[d] = "runtime://prelude_text.lm"
                program = program.copy(decls = program.decls + preludeDecls)
            }
        }
        diagnostics.check()
        return finishPrepared(program, checker, diagnostics)
    }

    /** PreparedCore 的公共收尾:布局计算 + 警告收集 + 名录快照。 */
    private fun finishPrepared(program: Program, checker: Check, diagnostics: DiagnosticBag): PreparedCore {
        val layout = Layout(program)
        warnings = diagnostics.all.filter { it.severity == Severity.Warning }
        return PreparedCore(
            program = program,
            flat = layout.flat,
            flatVariants = layout.flatVariants,
            impls = checker.impls,
            genericConstraints = checker.genericFunConstraints.mapValues { (_, demands) ->
                demands.mapValues { (_, identities) -> identities.toSet() }
            },
            capabilitySets = checker.capabilitySets.mapValues { (_, identities) -> identities.toSet() },
        )
    }

    /** 去糖并检查 Core AST，供后端和 Core 结构测试使用。 */
    fun lowerToCore(
        source: String,
        fileName: String = "<src>",
        fs: FileSystem = RealFileSystem(),
        mergePrelude: Boolean = true,
    ): CoreProgram {
        val p = prepareCore(source, fileName, fs, mergePrelude)
        return finishLowering(p)
    }

    /** 清单模式:依赖图装载后下降(与 lowerToCore 同管线)。 */
    fun lowerToCoreFromManifest(manifest: Manifest, fs: FileSystem = RealFileSystem()): CoreProgram =
        finishLowering(prepareFromManifest(manifest, fs))

    private fun finishLowering(p: PreparedCore, fileName: String = "<src>"): CoreProgram {
        var core = Desugar(p.program, p.flat, p.flatVariants).lower()
        if (verify) CoreVerifier(core).verify(CoreForm.Surface, "Desugar")
        // def 的编译期求值：调用点/常量引用替换为字面量；失败转诊断(带位置)。
        val (evaled, evalFailures) = CoreEval(core).evaluate()
        if (evalFailures.isNotEmpty()) {
            val diagnostics = DiagnosticBag()
            evalFailures.forEach { f ->
                diagnostics.error(Category.Unimplemented, f.span, "def 编译期求值失败:${f.message}", fileName)
            }
            diagnostics.check()
        }
        core = evaled
        if (verify) CoreVerifier(core).verify(CoreForm.Surface, "CoreEval")
        // 结构下降与分析由阶段契约驱动；每个 pass 前后都验证对应 CoreForm。
        core = CorePipeline(p.impls, p.genericConstraints, p.capabilitySets, verify = verify).lower(core)
        return core
    }

    /** 默认发射路径：Core -> Low（LowCheck 校验）-> LowToLlvm。 */
    fun emitLlvm(source: String, fileName: String = "<src>", fs: FileSystem = RealFileSystem()): String {
        return emitLlvmViaLow(source, fileName, fs)
    }

    /** 经 Low-level AST 的发射路径：下降 -> LowCheck -> LowToLlvm。 */
    fun emitLlvmViaLow(source: String, fileName: String = "<src>", fs: FileSystem = RealFileSystem()): String {
        val low = CoreToLow().lower(lowerToCore(source, fileName, fs))
        LowCheck(low).check()
        return LowToLlvm(low).emit()
    }


    /** 从 LLVM IR 中提取 .lm 运行时的内容，剥离模块头部、declare 声明与 @global 全局变量，
     * 只保留 define 函数定义。.lm 中调用的 libc 函数（如 puts/printf）由主模块的
     * declareLibcFunctions() 统一提供，不需要在 .lm 中重复声明。 */
    private fun extractLlvmDefinitions(ir: String): String {
        val lines = ir.lines()
        val result = mutableListOf<String>()
        var inDefine = false
        var braceDepth = 0
        for (line in lines) {
            val trimmed = line.trimStart()
            if (!inDefine) {
                // 跳过模块头部与空行;declare/@global(字符串常量)保留——
                // .lm 实现可依赖 rt_* 运行时函数与字面量常量。
                if (trimmed.startsWith(";") || trimmed.isBlank() || trimmed.startsWith("target ") || trimmed.startsWith(
                        "source_filename"
                    )
                ) {
                    continue
                }
                if (trimmed.startsWith("declare") || trimmed.startsWith("@")) {
                    result.add(line)
                    continue
                }
                if (trimmed.startsWith("define")) {
                    inDefine = true
                    braceDepth = 0
                } else {
                    continue
                }
            }
            result.add(line)
            for (c in line) {
                if (c == '{') braceDepth++
                if (c == '}') braceDepth--
            }
            if (inDefine && braceDepth <= 0) {
                inDefine = false
                result.add("")
            }
        }
        return result.joinToString("\n")
    }

    /** 带内置 .lm 运行时的发射：头部在最前面，随后是 .lm 定义和用户正文。 */
    fun emitLlvmWithBuiltins(source: String, fileName: String = "<src>", fs: FileSystem = RealFileSystem()): String {
        val userIr = emitLlvmViaLow(source, fileName, fs)
        return prependBuiltinRuntime(userIr)
    }

    /** 清单模式的发射(依赖图装载;内建 .lm 运行时前置)。 */
    fun emitLlvmWithBuiltinsFromManifest(manifest: Manifest, fs: FileSystem = RealFileSystem()): String {
        val core = lowerToCoreFromManifest(manifest, fs)
        val low = CoreToLow().lower(core)
        LowCheck(low).check()
        return prependBuiltinRuntime(LowToLlvm(low).emit())
    }

    private fun prependBuiltinRuntime(userIr: String): String {
        val builtin = builtinRuntime
        if (builtin.ir.isBlank()) return userIr

        // 从用户 IR 中移除已由 .lm 定义的函数的 declare 声明，避免与 .lm define 重复
        val userIrWithoutDecl = builtin.ffiFnNames.fold(userIr) { acc, fnName ->
            acc.replace(Regex("""declare [^\n]*@$fnName\([^\n]*\n"""), "")
        }

        // 提取用户 IR 的模块头部（到 target triple 为止），其余作为正文
        val userLines = userIrWithoutDecl.lines()
        var headerEnd = 0
        while (headerEnd < userLines.size) {
            if (userLines[headerEnd].startsWith("target triple =")) {
                headerEnd++
                break
            }
            headerEnd++
        }
        while (headerEnd < userLines.size && userLines[headerEnd].isBlank()) headerEnd++
        val userHeader = userLines.subList(0, headerEnd).joinToString("\n")
        val userBody = userLines.subList(headerEnd, userLines.size).joinToString("\n")

        // 头部在最前，然后 .lm 定义，再用户正文;拼接后全文 declare 去重
        // (.lm 段的 declare 与主模块 IR 生成的 define 也会互撞,方向对称)。
        return dedupDeclares("$userHeader\n${builtin.ir}\n$userBody")
    }

    /** 内置运行时 .lm 资源列表，按依赖顺序排列(prelude 直连内建走主管线,不在此列)。 */
    internal val builtinLmResources: List<String> = listOf(
        "rt_fabs.lm",
        "rt_put_ascii.lm",
        "rt_print_bool.lm",
    )

    /** 由内置 .lm 资源定义的 ffi 函数名集合，用于避免在主模块中重复 declare。 */
    internal val builtinFfiFnNames: MutableSet<String> = mutableSetOf()

    /** 编译内嵌 .lm 运行时资源为 LLVM IR 文本，并记录其中定义的函数名。 */
    internal fun compileLmResource(name: String, lmResourceIndex: Int): String {
        val src = Compiler::class.java.getResource("/runtime/$name")!!.readText()
        // mergePrelude = false:资源编译不并入 prelude 直连声明(否则 fn_* 双重 define)。
        val low = CoreToLow().lower(lowerToCore(src, name, mergePrelude = false))
        LowCheck(low).check()
        // skipLibcDecl = true：.lm 中不声明 libc 函数，避免与主模块重复。
        // .lm 中调用的 libc 函数（如 puts）由主模块的 declareLibcFunctions() 统一提供。
        val ir = LowToLlvm(low, skipSimpleRuntime = true, skipLibcDecl = true).emit()
        // 记录 .lm 中定义的函数名(define)与依赖的声明名(declare)——
        // 用户段同名 declare 会被移除:define 侧避免重复定义,declare 侧去重。
        for (line in ir.lines()) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith("define ") || trimmed.startsWith("declare ")) {
                val nameMatch = trimmed.substringAfter("@").substringBefore("(").trim()
                if (nameMatch.isNotEmpty()) builtinFfiFnNames += nameMatch
            }
        }
        // 剥离模块头部,保留 define/declare/@global;字符串常量名按资源重命名
        // (各资源独立编译都从 @.str.0 编号,拼接会撞名)。
        val renamed = ir.replace("@.str.", "@lm$lmResourceIndex.str.")
        return extractLlvmDefinitions(renamed)
    }

    fun compileToBinary(
        sourceFile: Path,
        output: Path,
        keep: Path? = null,
        manifest: Manifest? = null,
        fs: FileSystem = RealFileSystem(),
    ) {
        val ir = if (manifest != null) {
            emitLlvmWithBuiltinsFromManifest(manifest, fs)
        } else {
            // sourceFile 可以是目录(Load 的目录入口分支自行读取;文本参数不被消费)。
            val source = if (fs.open(sourceFile)?.isDir ?: false) {
                ""
            } else {
                fs.open(sourceFile)?.asFile?.readText() ?: throw IOException("无法读取 $sourceFile")
            }
            emitLlvmWithBuiltins(source, sourceFile.toString(), fs)
        }
        keep?.let { fs.openOrCreateFile(it)?.asFile?.writeText(ir) ?: throw IOException("无法写入 $it") }
        val tmpDir = TempDirs.create("llvm-")
        try {
            val irFile = tmpDir.resolve("out.ll")
            Files.writeString(irFile, ir)
            val rtObj = cachedRtObject()
            val proc = ProcessBuilder(
                "clang", "-std=c11", "-O$optLevel", "-Wno-override-module",
                "-o", output.toString(), irFile.toString(), rtObj.toString(),
            ).inheritIO().start()
            val code = proc.waitFor()
            if (code != 0) error("clang 失败 (exit $code)")
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    /** rt.o 内容寻址缓存:按 rt.c 内容 + 优化级别缓存预编译对象,免每次全量重编。
     *  缓存根取 XDG_CACHE_HOME(回退 ~/.cache/lumos);miss 时 clang -c 并原子落盘。 */
    internal fun cachedRtObject(): Path {
        val rt = Compiler::class.java.getResource("/runtime/rt.c")!!.readText()
        val hashInput = "$rt\u0000-O$optLevel"
        val hash = MessageDigest.getInstance("SHA-256").digest(hashInput.toByteArray()).joinToString("") { "%02x".format(it) }
        val cacheRoot = run {
            val xdg = System.getenv("XDG_CACHE_HOME")
            if (xdg != null) Path.of(xdg, "lumos", "rt")
            else Path.of(System.getProperty("user.home"), ".cache", "lumos", "rt")
        }
        Files.createDirectories(cacheRoot)
        val obj = cacheRoot.resolve("$hash.o")
        if (Files.exists(obj)) return obj
        // miss:同目录暂存后原子 rename(同文件系统才成立;并发 miss 双写无害,
        // 内容寻址同名同物)。暂存区放 cacheRoot 而非系统 tmp——跨文件系统的
        // move 退化为复制,部分写入对并发读者可见。
        val tmpDir = Files.createTempDirectory(cacheRoot, "staging-")
        try {
            val rtFile = tmpDir.resolve("rt.c")
            rtFile.writeText(rt)
            val tmpObj = tmpDir.resolve("rt.o")
            val proc = ProcessBuilder(
                "clang", "-std=c11", "-O$optLevel", "-Wno-override-module",
                "-c", "-o", tmpObj.toString(), rtFile.toString(),
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.readBytes().decodeToString()
            check(proc.waitFor() == 0) { "clang rt.c failed:\n$out" }
            Files.move(
                tmpObj, obj,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            return obj
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    /** 内置 .lm 运行时编译产物：拼接后的 IR 文本与其定义的 ffi 函数名。 */
    private class BuiltinRuntime(val ir: String, val ffiFnNames: Set<String>)

    companion object {
        /**
         * 内置 .lm 运行时的编译结果：只取决于只读 classpath 资源，
         * 进程内编译一次、所有 Compiler 实例共享。此前每次发射都重新
         * 走完整管道编译三个 .lm 文件，是端到端测试的主要重复开销之一。
         */
        /** 拼接后的全文去重:与 define 重名的 declare 移除(declare+define 重复是非法 IR);
         *  同名 declare 只留首个(LLVM 与 C 不同,重复 declare 也报 invalid redefinition)。 */
        private fun dedupDeclares(ir: String): String {
            val defined = mutableSetOf<String>()
            val seenDeclares = mutableSetOf<String>()
            return ir.lines().filter { line ->
                val t = line.trimStart()
                when {
                    t.startsWith("define ") -> {
                        defined += t.substringAfter("@").substringBefore("(").trim(); true
                    }

                    t.startsWith("declare ") -> {
                        val name = t.substringAfter("@").substringBefore("(").trim()
                        name !in defined && seenDeclares.add(name)
                    }

                    else -> true
                }
            }.joinToString("\n")
        }

        private val builtinRuntime: BuiltinRuntime by lazy {
            val c = Compiler()
            val ir = dedupDeclares(
                c.builtinLmResources.mapIndexed { i, name -> c.compileLmResource(name, i) }.joinToString("\n")
            )
            BuiltinRuntime(ir, c.builtinFfiFnNames.toSet())
        }
    }
}
