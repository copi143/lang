package lumos.entry

import lumos.ast.ContractIdentity
import lumos.ast.ConstDecl
import lumos.ast.FunDecl
import lumos.ast.FunSymbol
import lumos.ast.SemaType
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
import lumos.shared.target.Backend
import lumos.shared.target.Target
import lumos.standard.ast.Program
import lumos.standard.lowering.CoreEval
import lumos.standard.lowering.Desugar
import lumos.standard.parse.GlobalRootLoader
import lumos.standard.parse.Load
import java.io.IOException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/** 代码生成档(RFC docs/pipeline.md §4):full 两档根全开(产物与全量管线
 *  一致,缺省);fast 收缩为外部可达集——死代码停在体检查,机器码不发射。 */
enum class CompilerMode { Full, Fast }

/** LLVM 是唯一的编译后端；源码先经过 Check、声明级 Layout，再进入 Core AST。 */
class Compiler(
    val lint: LintSettings = LintSettings(),
    /** Core 形态验证开关(-Xno-verify;默认开,见 CorePipeline 同名参数)。 */
    val verify: Boolean = true,
    /** clang 优化级别(-O0..-O3;默认 0,作用于用户 IR 与 rt.o 缓存键)。 */
    val optLevel: Int = 0,
    /** 编译目标(--arch/清单 arch 键;默认宿主,产物与历史行为一致)。 */
    val target: Target = Target.host(),
    /** 代码生成档(--mode;默认 full)。检查档两模式同面:体检查全量,诊断不受影响。 */
    val mode: CompilerMode = CompilerMode.Full,
) {
    internal class PreparedCore(
        val program: Program,
        val flat: Set<String>,
        val flatVariants: Set<String>,
        /** 契约实现名录(身份 → 归属类型 → 实现);单态化的身份分派解析表。 */
        val impls: Map<ContractIdentity, Map<SemaType, FunSymbol>>,
        /** 泛型约束需求集(函数名 → 约束参数 → 契约身份需求)。 */
        val genericConstraints: Map<String, Map<String, Set<ContractIdentity>>>,
        /** 具体类型的能力集；单态化后重新校验泛型约束。 */
        val capabilitySets: Map<SemaType, Set<ContractIdentity>>,
    )

    /** 最近一次 prepareCore 收集到的警告（CLI 打印用；LSP 自行读取 DiagnosticBag）。 */
    var warnings: List<Diagnostic> = emptyList()
        private set

    /** 最近一次 prepareFromProgram 建立的需求驱动账本(节点阶段/依赖边;
     *  切片 1 只建账——各阶段照旧全量跑,行为零变化)。 */
    internal var scheduler: lumos.pipeline.Scheduler? = null
        private set

    /** 清单模式装载:依赖图 + 主 src;全局根与清单归属随 Program 传递。 */
    internal fun loadManifestProgram(manifest: Manifest, fs: FileSystem = RealFileSystem()): Program {
        val diagnostics = DiagnosticBag()
        // 清单归属(包成员关系):文件在哪个清单所在的目录之下就归属哪个——最长前缀优先
        // (嵌套清单取内层)。可见性按包取舍(name-system.md §8.1):装载器合并可见面时就要
        // 知道(目录合并在装载期进行),所以先于一切装载设好。此前按清单的 src 前缀算,src 是
        // 文件时同目录的其它文件算无归属;不在任何清单目录下的文件无归属(同属匿名包)。
        val manifests = listOf(manifest) + collectDepManifests(manifest, fs)
        val manifestDirs = manifests.map { m -> m to fs.toAbsoluteNormalized(m.path).parent?.toString() }
        fun ownerOf(fileKey: String): Manifest? = manifestDirs
            .filter { (_, dir) -> dir != null && (fileKey == dir || fileKey.startsWith("$dir/")) }
            .maxByOrNull { it.second!!.length }
            ?.first
        fun manifestKey(m: Manifest) = fs.toAbsoluteNormalized(m.path).toString()
        val ctx = Load.Loader(diagnostics, false, fs)
        ctx.packageOf = { key -> ownerOf(key)?.let { manifestKey(it) } }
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
        // 清单归属随 Program 传递(`::` 与预导入按文件的清单语境解析;可见性的同包判定同用)。
        val fileManifest = HashMap<String, String>()
        for (fm in program.fileModules.orEmpty().keys) ownerOf(fm)?.let { fileManifest[fm] = manifestKey(it) }
        // per-manifest prelude 配置(含依赖库各自的)。
        val manifestPreludes = HashMap<String, Any?>()
        val manifestPreludeErrors = HashMap<String, Any?>()
        for (m in manifests) {
            val key = manifestKey(m)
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
        backend: Backend = Backend.Native,
    ): PreparedCore {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, fileName, diagnostics, fs = fs, lint = lint)
        return prepareFromProgram(program, diagnostics, mergePrelude, backend)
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
        backend: Backend = Backend.Native,
    ): PreparedCore {
        var program = program0
        diagnostics.check()
        // 调度器账本(docs/pipeline.md 切片 1):Check 登记符号→声明与体级
        // 依赖边;体检查完成后批量推进节点阶段(检查档根 = 全部用户声明)。
        val scheduler = lumos.pipeline.Scheduler(diagnostics)
        this.scheduler = scheduler
        val checker = Check(diagnostics, lint, target, scheduler, backend)
        program = checker.check(program)
        scheduler.advanceAll(program.decls, lumos.pipeline.Phase.BodyChecked)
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
        scheduler?.advanceAll(program.decls, lumos.pipeline.Phase.Layouted)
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

    /**
     * 代码生成档收缩(RFC §4 快速模式):Desugar 输入 = 外部可达闭包
     * (根沿依赖边)。检查档不变——体检查全量,诊断给全;死代码停在体
     * 检查,机器码不发射。保守面全保留:类型/变体/mark 声明(布局引用)、
     * prelude(runtime://)、契约实现与泛型模板(动态分派面,单态化时才
     * 定形)——误裁即产物缺符号,宁可多留。
     */
    private fun trimToReachable(program: Program): Program {
        val sched = scheduler ?: return program
        val reach = sched.reachableClosure()
        val trimmed = program.decls.filter { d ->
            when {
                d !is FunDecl && d !is ConstDecl -> true
                d in reach -> true
                program.declFiles[d]?.startsWith("runtime://") == true -> true
                d is FunDecl && (d.name.contains('.') || d.genericParams.isNotEmpty()) -> true
                else -> false
            }
        }
        return program.copy(decls = trimmed)
    }

    private fun finishLowering(p: PreparedCore, fileName: String = "<src>"): CoreProgram {
        val genProgram = if (mode == CompilerMode.Fast) trimToReachable(p.program) else p.program
        var core = Desugar(genProgram, p.flat, p.flatVariants).lower()
        if (verify) CoreVerifier(core).verify(CoreForm.Surface, "Desugar")
        // Core 层阶段完成入账(RFC §6 切片 3):Desugar/CoreEval 的节点级按需
        // 化属切片 4 的换根(死代码裁剪发生在降下输入),此处先把完成状态记全。
        scheduler?.advanceAll(p.program.decls, lumos.pipeline.Phase.CoreLowered)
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
        scheduler?.advanceAll(p.program.decls, lumos.pipeline.Phase.DefEvaled)
        // 结构下降与分析由阶段契约驱动；每个 pass 前后都验证对应 CoreForm。
        core = CorePipeline(p.impls, p.genericConstraints, p.capabilitySets, verify = verify).lower(core)
        return core
    }

    /** 默认发射路径：Core -> Low（LowCheck 校验）-> LowToLlvm。 */
    /**
     * JVM 字节码后端:完全下降的 CoreProgram → 一组类(内名 → 字节码)。落盘见 [lumos.jvm.JvmArtifact]。
     * 遇到 JVM 表示不了的特性(ffi、指针、原子操作……)抛 [lumos.jvm.JvmUnsupported]。
     * 入口文件没写 `@jvmPackage` 时入口类是 [lumos.jvm.PROGRAM_CLASS];写了的话在它的包里,
     * 要入口类的调用方用 [compileToJvmOutput]。
     */
    fun compileToJvm(source: String, fileName: String = "<src>", fs: FileSystem = RealFileSystem()): Map<String, ByteArray> =
        compileToJvmOutput(source, fileName, fs).classes

    /** 同 [compileToJvm],连同 JVM 入口类一起返回(入口类随入口文件的 `@jvmPackage` 变)。 */
    fun compileToJvmOutput(
        source: String,
        fileName: String = "<src>",
        fs: FileSystem = RealFileSystem(),
    ): lumos.jvm.JvmOutput {
        // ffi 声明的签名按 JVM 绑定的域核对(原生上按 C ABI)。
        val prepared = prepareCore(source, fileName, fs, backend = Backend.Jvm)
        // 文件头的 @jvmPackage 在装载产物(FileModule)上:后端按它划分生成单元。
        return try {
            lumos.jvm.JvmBackend(finishLowering(prepared), fileModules = prepared.program.fileModules?.values ?: emptyList())
                .generateOutput()
        } catch (e: lumos.jvm.JvmUnboundOpaque) {
            // 不透明类型缺 JVM 绑定是声明上的问题:按声明的位置报,不混进后端「不支持」的口径。
            throw CompileError(
                listOf(
                    Diagnostic(
                        e.decl.span, e.text, Severity.Error, Category.Type,
                        fileName = prepared.program.declFiles[e.decl],
                    ),
                ),
            )
        }
    }

    fun emitLlvm(source: String, fileName: String = "<src>", fs: FileSystem = RealFileSystem()): String {
        return emitLlvmViaLow(source, fileName, fs)
    }

    /** 经 Low-level AST 的发射路径：下降 -> LowCheck -> LowToLlvm。 */
    fun emitLlvmViaLow(source: String, fileName: String = "<src>", fs: FileSystem = RealFileSystem()): String {
        val low = CoreToLow(arch = target.arch).lower(lowerToCore(source, fileName, fs))
        LowCheck(low).check()
        return LowToLlvm(low, target = target).emit()
    }

    /** 清单模式的 IR 文本发射(用户模块;.lm 内置运行时在对象级链接,文本侧只见 declare)。 */
    fun emitLlvmFromManifest(manifest: Manifest, fs: FileSystem = RealFileSystem()): String {
        val core = lowerToCoreFromManifest(manifest, fs)
        val low = CoreToLow(arch = target.arch).lower(core)
        LowCheck(low).check()
        return LowToLlvm(low, target = target).emit()
    }

    /** 发射原始 LLVM module(MCJIT 用;所有权移交调用方,见 LowToLlvm.emitRawModule)。 */
    internal fun emitRawModule(
        source: String,
        fileName: String = "<src>",
        fs: FileSystem = RealFileSystem(),
        jitContext: Long = 0L,
    ): Long {
        val low = CoreToLow(arch = target.arch).lower(lowerToCore(source, fileName, fs))
        LowCheck(low).check()
        return LowToLlvm(low, jitContext = jitContext, target = target).emitRawModule()
    }

    /** 编译一个内置 .lm 资源为原始 module(JIT 链接用;克隆原型后 LLVMLinkModules2 链入)。 */
    internal fun compileLmModule(name: String, jitContext: Long = 0L): Long {
        val src = Compiler::class.java.getResource("/runtime/$name")!!.readText()
        // mergePrelude = false:资源编译不并入 prelude 直连声明(否则 fn_* 双重 define)。
        val low = CoreToLow(arch = target.arch).lower(lowerToCore(src, name, mergePrelude = false))
        LowCheck(low).check()
        // skipSimpleRuntime:简易运行时由用户模块提供,避免重复定义。
        return LowToLlvm(low, skipSimpleRuntime = true, jitContext = jitContext, target = target).emitRawModule()
    }

    /** 内置运行时 .lm 资源列表，按依赖顺序排列(prelude 直连内建走主管线,不在此列)。 */
    internal val builtinLmResources: List<String> = listOf(
        "rt_fabs.lm",
        "rt_put_ascii.lm",
        "rt_print_bool.lm",
        "rt_print_tribool.lm",
        "rt_print_f64.lm",
    )

    /** 内置 .lm 运行时的对象文件(进程内 memo;内容寻址跨进程缓存,键 = 资源内容 + 优化级别)。
     *  对象级链接:用户模块中的 declare 与 .lm 模块的 define 由链接器解析,
     *  无需对 IR 文本做拼接/去重手术。 */
    private val builtinObjects: List<Path> by lazy {
        builtinLmResources.map { name ->
            val src = Compiler::class.java.getResource("/runtime/$name")!!.readText()
            cacheBuiltinObject(name, src)
        }
    }

    internal fun cachedBuiltinObjects(): List<Path> = builtinObjects

    private fun cacheBuiltinObject(name: String, src: String): Path {
        val hash = sha256("$src\u0000-O$optLevel$cacheTargetTag")
        val cacheRoot = cacheDir("builtins")
        val obj = cacheRoot.resolve("$hash.o")
        if (Files.exists(obj)) return obj
        // mergePrelude = false:资源编译不并入 prelude 直连声明(否则 fn_* 双重 define)。
        val low = CoreToLow(arch = target.arch).lower(lowerToCore(src, name, mergePrelude = false))
        LowCheck(low).check()
        // skipSimpleRuntime = true:.lm 不生成简易运行时(由用户模块提供),避免重复定义。
        val tmpDir = Files.createTempDirectory(cacheRoot, "staging-")
        try {
            val tmpObj = tmpDir.resolve("$name.o")
            LowToLlvm(low, skipSimpleRuntime = true, target = target).emitObject(tmpObj, optLevel)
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

    /** XDG_CACHE_HOME(回退 ~/.cache/lumos)下的 [kind] 缓存根。 */
    private fun cacheDir(kind: String): Path {
        val xdg = System.getenv("XDG_CACHE_HOME")
        val root = if (xdg != null) Path.of(xdg, "lumos", kind)
        else Path.of(System.getProperty("user.home"), ".cache", "lumos", kind)
        Files.createDirectories(root)
        return root
    }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    /** 显式目标时的 clang 参数(规范三元组);宿主缺省为空,与历史调用一致。
     *  不追加 --sysroot:Debian 交叉包的 libc.so 链接脚本用绝对路径
     *  (/usr/<triple>/lib/...),带 --sysroot 会被 ld 二次加前缀而找不到库,
     *  且 clang 会退回宿主 /usr/bin/ld(不支持目标仿真);clang 的交叉
     *  gcc 工具链探测本身已能找到目标头文件与库。 */
    private val clangTargetArgs: List<String>
        get() = target.tripleOverride?.let { triple -> listOf("--target=$triple") } ?: emptyList()

    /** 对象缓存键的目标段:显式目标按 arch×env 分槽(同 arch 不同 env 的
     *  通道旗标与分段发射不同,产物不同),宿主缺省与既有缓存同键。 */
    private val cacheTargetTag: String
        get() = target.tripleOverride?.let { "\u0000${target.arch.key}-${target.env.key()}" } ?: ""

    fun compileToBinary(
        sourceFile: Path,
        output: Path,
        keep: Path? = null,
        manifest: Manifest? = null,
        fs: FileSystem = RealFileSystem(),
    ) {
        // 跨架构:rt.o/builtin 对象按目标交叉编译(clang --target),链接同样
        // --target;交叉工具链缺席时 clang 的错误原样上抛。运行侧靠 qemu
        // 用户态模拟(测试基建 crossRun;模拟器缺席即跳过)。
        val core = if (manifest != null) {
            lowerToCoreFromManifest(manifest, fs)
        } else {
            // sourceFile 可以是目录(Load 的目录入口分支自行读取;文本参数不被消费)。
            val source = if (fs.open(sourceFile)?.isDir ?: false) {
                ""
            } else {
                fs.open(sourceFile)?.asFile?.readText() ?: throw IOException("无法读取 $sourceFile")
            }
            lowerToCore(source, sourceFile.toString(), fs)
        }
        val low = CoreToLow(arch = target.arch).lower(core)
        LowCheck(low).check()
        val tmpDir = TempDirs.create("llvm-")
        try {
            // 对象级发射:用户模块在进程内经 TargetMachine 直接出 .o,
            // 与内容寻址缓存的 .lm 内置运行时 .o、rt.o 一起由 clang 链接。
            val userObj = tmpDir.resolve("user.o")
            val irText = LowToLlvm(low, target = target).emitObject(userObj, optLevel)
            // keep 保留的是用户模块 IR 文本(与对象内容一致;.lm 内置运行时在对象侧)。
            keep?.let { fs.openOrCreateFile(it)?.asFile?.writeText(irText) ?: throw IOException("无法写入 $it") }
            // 列表合并链 ≤3 项;更长的命令用 mutableListOf += 增量构造。
            val objs = listOf(userObj.toString()) +
                cachedBuiltinObjects().map { it.toString() } +
                cachedRtObjects().map { it.toString() }
            when (target.env.channel) {
                lumos.shared.target.EnvSpec.Channel.BareMetal -> {
                    // 裸机(thumbv7m,Cortex-M3/F103):无 libc、无入口 crt——提取内置向量表/启动
                    // 与链接脚本,arm-none-eabi-gcc -nostdlib 链接;输出走 USART1(F1)。
                    val bareDir = tmpDir.resolve("baremetal")
                    Files.createDirectories(bareDir)
                    fun extract(res: String, name: String): Path {
                        val p = bareDir.resolve(name)
                        Compiler::class.java.getResourceAsStream("/baremetal/arm/$res")!!.use { input ->
                            p.toFile().outputStream().use { input.copyTo(it) }
                        }
                        return p
                    }

                    val vectorsS = extract("thumbv7m_vectors.S", "thumbv7m_vectors.S")
                    val ldScript = extract("thumbv7m.ld", "thumbv7m.ld")
                    val vectorsObj = tmpDir.resolve("thumbv7m_vectors.o")
                    val asmCmd = listOf(
                        "arm-none-eabi-gcc", "-mcpu=cortex-m3", "-mthumb", "-c",
                        "-o", vectorsObj.toString(), vectorsS.toString(),
                    )
                    val asm = ProcessBuilder(asmCmd).redirectErrorStream(true).start()
                    val asmOut = asm.inputStream.readBytes().decodeToString()
                    if (asm.waitFor() != 0) error("arm-none-eabi-gcc 汇编启动文件失败:\n$asmOut")
                    val cmd = mutableListOf(
                        "arm-none-eabi-gcc", "-mcpu=cortex-m3", "-mthumb", "-nostdlib",
                        "-Wl,--gc-sections",
                        "-T", ldScript.toString(), "-o", output.toString(),
                    )
                    cmd += objs
                    cmd += vectorsObj.toString()
                    cmd += "-lgcc"
                    val proc = ProcessBuilder(cmd).inheritIO().start()
                    val code = proc.waitFor()
                    if (code != 0) error("arm-none-eabi-gcc 链接(裸机)失败 (exit $code)")
                    return
                }

                lumos.shared.target.EnvSpec.Channel.Syscall -> {
                    // linux+syscall / unknown+syscall:无 crt,入口 = rt 的 lm_start.o
                    // (_start:call main → exit_group);-static -nostdlib + --gc-sections
                    // 裁掉未引用的 rt 节(含 Ryu 包装的 malloc 引用),全程零 libc。
                    val cmd = mutableListOf("clang", "-static", "-nostdlib", "-Wl,--gc-sections")
                    cmd += clangTargetArgs
                    cmd += listOf("-o", output.toString())
                    cmd += objs
                    val proc = ProcessBuilder(cmd).inheritIO().start()
                    val code = proc.waitFor()
                    if (code != 0) error("clang 链接(syscall)失败 (exit $code)")
                    return
                }

                lumos.shared.target.EnvSpec.Channel.Libc -> {}
            }
            val cmd = mutableListOf("clang", "-O$optLevel")
            cmd += clangTargetArgs
            cmd += listOf("-o", output.toString())
            cmd += objs
            val proc = ProcessBuilder(cmd).inheritIO().start()
            val code = proc.waitFor()
            if (code != 0) error("clang 链接失败 (exit $code)")
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    /** rt 对象组内容寻址缓存:按全部 C 源与头内容 + 优化级别 + 目标缓存预编译对象。
     *  缓存根取 XDG_CACHE_HOME(回退 ~/.cache/lumos);miss 时逐 TU clang -c,
     *  暂存目录整体原子 rename 落盘(并发 miss 双写无害,内容寻址同名同物)。
     *  源清单与 MCJIT 共享库通道共用([lumos.shared.emit.RtSources])。 */
    internal fun cachedRtObjects(): List<Path> {
        val channel = target.env.channel
        val rt = lumos.shared.emit.RtSources
        // 键纳入全部影响产物的入量:内容 + 优化级别 + 目标 + freestanding 旗标版本。
        val keyMaterial =
            "${rt.contentMaterial(channel)}\u0000-O$optLevel$cacheTargetTag${if (channel == lumos.shared.target.EnvSpec.Channel.Libc) "" else "\u0000rtflags:freestanding-sections-v1"}"
        val hash = sha256(keyMaterial)
        val cacheRoot = cacheDir("rt")
        val objNames = rt.objNamesFor(channel)
        val dir = cacheRoot.resolve(hash)
        if (objNames.all { Files.exists(dir.resolve(it)) }) return objNames.map { dir.resolve(it) }
        val tmpDir = Files.createTempDirectory(cacheRoot, "staging-")
        try {
            rt.writeTo(tmpDir, channel)
            for ((i, name) in rt.cSourcesFor(channel).withIndex()) {
                // -DNDEBUG:vendored TU 的 assert 退出依赖面(__assert_fail 属 libc)。
                val cmd = mutableListOf(
                    "clang", "-std=c11", "-O$optLevel", "-Wno-override-module", "-DNDEBUG",
                    "-I", tmpDir.toString(),
                )
                cmd += clangTargetArgs
                cmd += when (channel) {
                    // freestanding 系通道(-nostdlib 链接):不依赖任何 libc 运行时。
                    // 函数与数据双分段:--gc-sections 才能把未被引用的
                    // lm_fmt_f64→Ryu 大查表(POW10_SPLIT 系,~100KB)整链裁掉;
                    // 不分段时 user.o 里未引用路径的 malloc 引用会让链接失败。
                    // -fno-stack-protector:Debian clang 默认 strong,守卫失败
                    // 路径引用 __stack_chk_fail(属 libc),-nostdlib 下无定义。
                    lumos.shared.target.EnvSpec.Channel.BareMetal -> listOf(
                        "-mcpu=cortex-m3", "-ffreestanding", "-fno-stack-protector",
                        "-ffunction-sections", "-fdata-sections",
                        "-I", tmpDir.resolve("shim").toString(),
                    )

                    lumos.shared.target.EnvSpec.Channel.Syscall -> buildList {
                        addAll(
                            listOf(
                                "-ffreestanding", "-fno-stack-protector",
                                "-ffunction-sections", "-fdata-sections",
                            )
                        )
                        // none-triple(unknown+syscall)无系统头:libc 头走 shim 替身;
                        // linux-gnu triple 有系统头,直接用。
                        if (target.tripleOverride?.endsWith("-none") == true) {
                            add("-I")
                            add(tmpDir.resolve("shim").toString())
                        }
                    }

                    lumos.shared.target.EnvSpec.Channel.Libc -> emptyList()
                }
                cmd += rt.extraFlags(name, channel)
                cmd += listOf("-c", "-o", tmpDir.resolve(objNames[i]).toString(), tmpDir.resolve(name).toString())
                val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
                val out = proc.inputStream.readBytes().decodeToString()
                check(proc.waitFor() == 0) { "clang $name failed:\n$out" }
            }
            try {
                Files.move(tmpDir, dir)
            } catch (_: FileAlreadyExistsException) {
                // 并发 miss 的输家:赢家的目录完整可用(rename 原子)。
            }
            return objNames.map { dir.resolve(it) }
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }
}
