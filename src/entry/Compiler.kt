package lumos.entry

import lumos.ast.core.CoreProgram
import lumos.standard.ast.Program
import lumos.standard.lowering.Desugar
import lumos.standard.lowering.CoreEval
import lumos.core.pipeline.CorePipeline
import lumos.core.pipeline.CoreVerifier
import lumos.core.pipeline.CoreForm
import lumos.shared.diag.Category
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Severity
import lumos.core.lowering.CoreToLow
import lumos.low.LowCheck
import lumos.low.LowToLlvm
import lumos.standard.parse.Load
import lumos.sema.Check
import lumos.sema.Layout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** LLVM 是唯一的编译后端；源码先经过 Check、声明级 Layout，再进入 Core AST。 */
class Compiler {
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

    /** 布局只需要声明级信息；LastUse/Uniq/FailOrder 都在 Core 上分析。 */
    /** 清单模式装载:依赖图 + 主 src;全局根与清单归属随 Program 传递。 */
    internal fun loadManifestProgram(manifest: lumos.entry.Manifest): Program {
        val diagnostics = DiagnosticBag()
        val ctx = lumos.standard.parse.Load.Loader(diagnostics, { null }, false)
        val roots = lumos.standard.parse.GlobalRootLoader.loadDeps(
            manifest.path, { p ->
                val errs = mutableListOf<String>()
                lumos.entry.Manifest.load(p) { errs += it }.also {
                    if (it == null) errs.forEach { e -> diagnostics.error(lumos.shared.diag.Category.Name, Span_none, e) }
                }
            }, ctx, diagnostics,
        ).roots
        val program = if (java.nio.file.Files.isDirectory(manifest.src)) {
            ctx.directory(manifest.src, Span_none, entryStem = "main")
            ctx.finishProgram()
        } else {
            ctx.finishProgram()
        }
        diagnostics.check()
        // 清单归属:文件在哪个清单的 src 之下就归属哪个(路径前缀)。
        val manifests = listOf(manifest) + collectDepManifests(manifest)
        val fileManifest = HashMap<String, String>()
        for (fm in program.fileModules.orEmpty().keys) {
            val owner = manifests.lastOrNull { m ->
                val s = m.src.toAbsolutePath().normalize().toString()
                fm == s || fm.startsWith("$s/")
            }
            if (owner != null) fileManifest[fm] = owner.path.toAbsolutePath().normalize().toString()
        }
        // per-manifest prelude 配置(含依赖库各自的)。
        val manifestPreludes = HashMap<String, Any?>()
        val manifestPreludeErrors = HashMap<String, Any?>()
        for (m in listOf(manifest) + collectDepManifests(manifest)) {
            val key = m.path.toAbsolutePath().normalize().toString()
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

    private val Span_none: lumos.shared.diag.Span get() = lumos.shared.diag.Span.none

    /** 递归收集 path 依赖的清单(归属计算用;环由装载期拒绝)。 */
    private fun collectDepManifests(m: lumos.entry.Manifest): List<lumos.entry.Manifest> {
        val out = mutableListOf<lumos.entry.Manifest>()
        val seen = mutableSetOf(m.path.toAbsolutePath().normalize().toString())
        fun walk(cur: lumos.entry.Manifest) {
            for (dep in cur.deps.values) {
                if (dep is lumos.entry.Manifest.Dep.Local) {
                    val p = dep.dir.resolve(lumos.entry.Manifest.FILE_NAME)
                    val key = p.toAbsolutePath().normalize().toString()
                    if (key !in seen) {
                        val sub = lumos.entry.Manifest.load(p) {}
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

    private fun prepareCore(source: String, fileName: String): PreparedCore {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, fileName, diagnostics)
        return prepareFromProgram(program, diagnostics)
    }

    /** 清单模式入口:装载(依赖图 + 主 src)后走同一检查管线。 */
    internal fun prepareFromManifest(manifest: lumos.entry.Manifest): PreparedCore {
        val diagnostics = DiagnosticBag()
        val program = loadManifestProgram(manifest)
        return prepareFromProgram(program, diagnostics)
    }

    private fun prepareFromProgram(program0: Program, diagnostics: DiagnosticBag): PreparedCore {
        var program = program0
        diagnostics.check()
        val checker = Check(diagnostics)
        program = checker.check(program)
        diagnostics.check()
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
    fun lowerToCore(source: String, fileName: String = "<src>"): CoreProgram {
        val p = prepareCore(source, fileName)
        return finishLowering(p)
    }

    /** 清单模式:依赖图装载后下降(与 lowerToCore 同管线)。 */
    fun lowerToCoreFromManifest(manifest: lumos.entry.Manifest): CoreProgram =
        finishLowering(prepareFromManifest(manifest))

    private fun finishLowering(p: PreparedCore, fileName: String = "<src>"): CoreProgram {
        var core = Desugar(p.program, p.flat, p.flatVariants).lower()
        CoreVerifier(core).verify(CoreForm.Surface, "Desugar")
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
        CoreVerifier(core).verify(CoreForm.Surface, "CoreEval")
        // 结构下降与分析由阶段契约驱动；每个 pass 前后都验证对应 CoreForm。
        core = CorePipeline(p.impls, p.genericConstraints, p.capabilitySets).lower(core)
        return core
    }

    /** 默认发射路径：Core -> Low（LowCheck 校验）-> LowToLlvm。 */
    fun emitLlvm(source: String, fileName: String = "<src>"): String {
        return emitLlvmViaLow(source, fileName)
    }

    /** 经 Low-level AST 的发射路径：下降 -> LowCheck -> LowToLlvm。 */
    fun emitLlvmViaLow(source: String, fileName: String = "<src>"): String {
        val low = CoreToLow().lower(lowerToCore(source, fileName))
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
                // 跳过模块头部、declare 声明、@global 全局变量、空行、注释
                if (trimmed.startsWith(";") || trimmed.isBlank() ||
                    trimmed.startsWith("target ") || trimmed.startsWith("source_filename") ||
                    trimmed.startsWith("declare") || trimmed.startsWith("@")) {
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
    fun emitLlvmWithBuiltins(source: String, fileName: String = "<src>"): String {
        val userIr = emitLlvmViaLow(source, fileName)
        return prependBuiltinRuntime(userIr)
    }

    /** 清单模式的发射(依赖图装载;内建 .lm 运行时前置)。 */
    fun emitLlvmWithBuiltinsFromManifest(manifest: lumos.entry.Manifest): String {
        val core = lowerToCoreFromManifest(manifest)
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

        // 头部在最前，然后 .lm 定义，再用户正文
        return "$userHeader\n${builtin.ir}\n$userBody"
    }

    /** 内置运行时 .lm 资源列表，按依赖顺序排列。 */
    internal val builtinLmResources: List<String> = listOf(
        "rt_fabs.lm",
        // "rt_print_cstr.lm",  // 暂时移除，字符串输出有问题
        "rt_put_ascii.lm",
        "rt_print_bool.lm",
    )

    /** 由内置 .lm 资源定义的 ffi 函数名集合，用于避免在主模块中重复 declare。 */
    internal val builtinFfiFnNames: MutableSet<String> = mutableSetOf()

    /** 编译内嵌 .lm 运行时资源为 LLVM IR 文本，并记录其中定义的函数名。 */
    internal fun compileLmResource(name: String): String {
        val src = Compiler::class.java.getResource("/runtime/$name")!!.readText()
        val low = CoreToLow().lower(lowerToCore(src, name))
        LowCheck(low).check()
        // skipLibcDecl = true：.lm 中不声明 libc 函数，避免与主模块重复。
        // .lm 中调用的 libc 函数（如 puts）由主模块的 declareLibcFunctions() 统一提供。
        val ir = LowToLlvm(low, skipSimpleRuntime = true, skipLibcDecl = true).emit()
        // 记录 .lm 中定义的函数名（从 define 行提取）
        for (line in ir.lines()) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith("define ")) {
                // define <ret> @<name>(...)
                val nameMatch = trimmed.substringAfter("@").substringBefore("(").trim()
                if (nameMatch.isNotEmpty()) builtinFfiFnNames += nameMatch
            }
        }
        // 剥离模块头部、declare 声明与 @global 全局变量，只保留 define 函数定义
        return extractLlvmDefinitions(ir)
    }

    fun compileToBinary(
        sourceFile: Path,
        output: Path,
        keep: Path? = null,
        manifest: lumos.entry.Manifest? = null,
    ) {
        val ir = if (manifest != null) {
            emitLlvmWithBuiltinsFromManifest(manifest)
        } else {
            // 清单 src 可以是目录(Load 的目录入口分支自行读取;文本参数不被消费)。
            val source = if (Files.isDirectory(sourceFile)) "" else sourceFile.readText()
            emitLlvmWithBuiltins(source, sourceFile.toString())
        }
        // 清单 src 可以是目录(Load 的目录入口分支自行读取;文本参数不被消费)。
        val source = if (Files.isDirectory(sourceFile)) "" else sourceFile.readText()
        keep?.writeText(ir)
        val tmpDir = Files.createTempDirectory("lumos-llvm")
        try {
            val irFile = tmpDir.resolve("out.ll")
            irFile.writeText(ir)
            val rtFile = tmpDir.resolve("rt.c")
            val rt = Compiler::class.java.getResource("/runtime/rt.c")!!.readText()
            rtFile.writeText(rt)
            val proc = ProcessBuilder(
                "clang", "-std=c11", "-O0", "-Wno-override-module",
                "-o", output.toString(), irFile.toString(), rtFile.toString(),
            ).inheritIO().start()
            val code = proc.waitFor()
            if (code != 0) error("clang 失败 (exit $code)")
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
        private val builtinRuntime: BuiltinRuntime by lazy {
            val c = Compiler()
            val ir = c.builtinLmResources.joinToString("\n") { c.compileLmResource(it) }
            BuiltinRuntime(ir, c.builtinFfiFnNames.toSet())
        }
    }
}
