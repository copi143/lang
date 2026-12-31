package lumos

import lumos.entry.Compiler
import lumos.entry.CompilerMode
import lumos.project.Manifest
import lumos.entry.lsp.MatchWalker
import lumos.entry.lsp.applyRuleToText
import lumos.entry.lsp.tryFrontend
import lumos.recast.parseRulesFile
import lumos.recast.Rule
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.CompileError
import lumos.shared.diag.LintSettings
import lumos.shared.target.Target
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.writeText
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // 清单模式:lumos(无参)/ lumos run / lumos build [--manifest <path>]——发现或显式指定清单并按 src 工作。
    when (args.firstOrNull()) {
        null, "run", "build", "--manifest" -> {
            val mode = args.firstOrNull()
            var manifestArg: String? = null
            var i = if (mode == "run" || mode == "build") 1 else 0
            while (i < args.size) {
                when (args[i]) {
                    "--manifest" -> {
                        if (i + 1 >= args.size) {
                            System.err.println("usage: lumos [run | build] [--manifest <path>]")
                            exitProcess(2)
                        }
                        manifestArg = args[++i]
                    }
                    else -> {
                        System.err.println("usage: lumos [run | build] [--manifest <path>]")
                        exitProcess(2)
                    }
                }
                i++
            }
            val manifestFile = if (manifestArg != null) {
                val p = Path(manifestArg).toAbsolutePath().normalize()
                if (!java.nio.file.Files.isRegularFile(p)) {
                    System.err.println("清单不存在:$p")
                    exitProcess(1)
                }
                p
            } else {
                Manifest.find(Path(".").toAbsolutePath().normalize()) ?: run {
                    System.err.println("找不到 ${Manifest.FILE_NAME}(自当前目录向上);直接编译请给 .lm 文件")
                    exitProcess(1)
                }
            }
            runManifest(manifestFile, build = mode == "build")
            return
        }
        "recast" -> {
            if (args.size < 2) {
                System.err.println("usage: lumos recast [--matches | --check | --recasting] <rule.lr> [file...]")
                exitProcess(2)
            }
            var mode = "apply"
            val rest = mutableListOf<String>()
            var i = 1
            while (i < args.size) {
                when {
                    args[i] == "--matches" -> mode = "matches"
                    args[i] == "--check" -> mode = "check"
                    args[i] == "--recasting" -> mode = "recasting"
                    else -> rest += args[i]
                }
                i++
            }
            if (rest.isEmpty()) {
                System.err.println("usage: lumos recast [--matches | --check | --recasting] <rule.lr> [file...]")
                exitProcess(2)
            }
            val rulesFile = Path(rest[0])
            val targets = if (rest.size > 1) rest.drop(1).map { Path(it) } else listOf(Path("."))
            when (mode) {
                "check" -> runCheck(rulesFile)
                "matches" -> runMatches(rulesFile, targets)
                "recasting" -> runRecasting(rulesFile, targets)
                else -> runApply(rulesFile, targets)
            }
            return
        }
    }
    val opts = Args.parse(args) ?: run {
        System.err.println("usage: lumos [--emit-llvm | --emit-jvm] [--arch <key>] [--env <spec>] [--mode fast|full] [-Xno-verify] [-O0..-O3] [--lint <slug>=<level>] [-o out] <file>")
        System.err.println("  --emit-jvm                          生成 JVM 字节码:-o x.jar 可执行 jar(自带运行时类与 Kotlin 标准库,java -jar 即可运行),")
        System.err.println("                                      -o 目录 输出类目录(含运行时类;类路径上另需 Kotlin 标准库);缺省写当前目录的 <stem>.jar")
        System.err.println("  --arch <amd64|arm64|ia32|thumbv7m>  编译目标(默认宿主;跨架构经交叉工具链链接,qemu 运行)")
        System.err.println("  --env <none|<os>+<runtime>>         软件环境(与 --arch 组合经登记表解析;决定 triple 与入口/链接通道)")
        System.err.println("  --lint short-circuit-effect=error|warning|ignore  (默认 error)")
        System.err.println("  --lint sibling-effect=error|warning|ignore        (默认 warning)")
        System.err.println("  --lint statement-effect=error|warning|ignore      (默认 warning)")
        System.err.println("  --lint pipeline-effect=error|warning|ignore       (默认 ignore;只能与语句规则同级或更宽松)")
        System.err.println("  --lint var-never-written=error|warning|ignore     (默认 warning)")
        System.err.println("  --lint or-bind-type=error|warning|ignore         (默认 error;val/var 手动标注 T or E)")
        System.err.println("  --lint duplicate-union-member=error|warning|ignore  (默认 warning;联合类型成员重复)")
        System.err.println("  --lint unreachable-or-tail=error|warning|ignore     (默认 warning;or 处理链的错误已被全部处理,其后的 or 不可达)")
        System.err.println("  --lint unreachable-assert=error|warning|ignore     (默认 warning;不可达路径上的断言)")
        System.err.println("  --lint unreachable-code=error|warning|ignore       (默认 warning;不可达路径上的代码,不判定证出为假)")
        exitProcess(2)
    }
    try {
        val compiler = Compiler(opts.lint, verify = opts.verify, optLevel = opts.optLevel, target = opts.target, mode = opts.mode)
        if (opts.emitJvm) {
            // JVM 字节码后端:--arch/--env 对它没有意义(产物在 JVM 上运行,不经 LLVM 与链接器)。
            // 缺省输出与原生产物同一约定:当前目录下的 <stem>(这里是 <stem>.jar)。
            val out = opts.output ?: Path(opts.input.fileName.toString().removeSuffix(".lm") + ".jar")
            val output = compiler.compileToJvmOutput(opts.input.toFile().readText(), opts.input.toString())
            val runtime = lumos.jvm.JvmArtifact.runtimeClasses()
            if (out.fileName.toString().endsWith(".jar")) {
                // 可执行 jar 的 Main-Class 跟随入口类:入口文件写了 @jvmPackage 时它不在 Lm 包。
                lumos.jvm.JvmArtifact.writeJar(out, output.classes, runtime + lumos.jvm.JvmArtifact.kotlinStdlibClasses(), output.mainClass)
            } else {
                lumos.jvm.JvmArtifact.writeDirectory(out, output.classes + runtime)
            }
        } else if (opts.emitLlvm) {
            // 只发射用户模块 IR 文本:内置 .lm 运行时(rt_fabs/rt_print_bool/rt_put_ascii)
            // 在对象级链接(见 Compiler.compileToBinary),文本侧只见 declare。
            val ir = compiler.emitLlvm(opts.input.toFile().readText(), opts.input.toString())
            if (opts.output != null) opts.output.writeText(ir) else print(ir)
        } else {
            val out = opts.output ?: Path(opts.input.fileName.toString().removeSuffix(".lm"))
            compiler.compileToBinary(opts.input, out)
        }
        for (w in compiler.warnings) System.err.println(w)
    } catch (e: CompileError) {
        System.err.println(e.message ?: "compile failed")
        exitProcess(1)
    } catch (e: lumos.jvm.JvmUnsupported) {
        System.err.println("JVM 字节码后端不支持:${e.message}")
        exitProcess(1)
    }
}

/** 清单模式:发现 → 校验 → 编译到 build/bin/<name|src-stem>;run 直接执行。 */
private fun runManifest(manifestFile: Path, build: Boolean) {
    try {
        val errs = mutableListOf<String>()
        val manifest = Manifest.load(manifestFile, { errs += it })
        if (manifest == null) {
            errs.forEach(System.err::println)
            exitProcess(1)
        }
        val outDir = manifest.path.parent.resolve("build/bin")
        java.nio.file.Files.createDirectories(outDir)
        // 匿名项目:src 是文件 → 入口 stem;是目录 → 包根目录名。
        val outName = manifest.name ?: if (manifest.src.fileName.toString().endsWith(".lm"))
            manifest.src.fileName.toString().removeSuffix(".lm")
        else manifest.path.parent.fileName.toString()
        val out = outDir.resolve(outName)
        // 清单 arch/env 键(装载时已登记校验);缺省宿主。
        val target = if (manifest.arch != null || manifest.env != null) {
            Target.resolve(manifest.arch ?: lumos.shared.target.Arch.host().key, manifest.env) { }
                ?: error("清单登记校验被绕过(编译器事故): ${manifest.arch} × ${manifest.env}")
        } else {
            Target.host()
        }
        val compiler = Compiler(target = target)
        compiler.compileToBinary(manifest.src, out, manifest = manifest)
        for (w in compiler.warnings) System.err.println(w)
        if (build) {
            println(out)
        } else {
            val code = ProcessBuilder(out.toString()).inheritIO().start().waitFor()
            exitProcess(code)
        }
    } catch (e: CompileError) {
        System.err.println(e.message ?: "compile failed")
        exitProcess(1)
    }
}

/** recast --check:只解析 DSL 规则文件,报告语法正确性与规则数量。 */
private fun runCheck(rulesFile: Path) {
    val rules = try {
        parseRulesFile(rulesFile)
    } catch (e: Exception) {
        System.err.println("lumos recast --check: 解析规则失败: $rulesFile -> ${e.message}")
        exitProcess(1)
    }
    val simple = rules.filterIsInstance<Rule.Simple>()
    val rewrite = rules.filterIsInstance<Rule.Rewrite>()
    println("lumos recast --check: $rulesFile 解析通过")
    println("  简单规则: ${simple.size} 条")
    println("  重写规则: ${rewrite.size} 条")
    for (r in simple) {
        val act = when (r.action) {
            is lumos.recast.Action.Replace -> "-> ${r.action.code}"
            lumos.recast.Action.Delete -> "-> delete"
            is lumos.recast.Action.Insert -> "-> insert at ${r.action.at}"
            is lumos.recast.Action.Rename -> "-> rename ${r.action.newName}"
            null -> "(只查找)"
        }
        println("  - ${r.pattern} $act${if (r.conditions.isNotEmpty()) " where {${r.conditions.joinToString("; ")}}" else ""}")
    }
    for (r in rewrite) {
        println("  - rewrite ${r.name} -> ${r.target} (${r.body.size} 条子句)")
    }
}

/** 对单个 .lm 文件应用一组 find 规则,每条规则的命中通过 onHits 回调处理。 */
private fun runRulesOnFile(
    text: String,
    target: Path,
    rules: List<Rule.Simple>,
    onHits: (rule: Rule.Simple, hits: List<MatchWalker.Hit>) -> Unit
) {
    val bag = DiagnosticBag()
    val outcome = tryFrontend(text, target.toString(), bag, lenient = true)
    val program = outcome.program ?: return
    for (rule in rules) {
        val walker = MatchWalker(text, rule, null)
        val hits = walker.run(program)
        if (hits.isNotEmpty()) {
            onHits(rule, hits)
        }
    }
}

/** recast --matches:只搜索,报告命中位置,不修改文件。 */
private fun runMatches(rulesFile: Path, targets: List<Path>) {
    val rules = try {
        parseRulesFile(rulesFile)
    } catch (e: Exception) {
        System.err.println("lumos recast --matches: 解析规则失败: $rulesFile -> ${e.message}")
        exitProcess(1)
    }
    val findRules = rules.filterIsInstance<Rule.Simple>()
    if (findRules.isEmpty()) {
        println("lumos recast --matches: 无可执行的 find 规则")
        return
    }
    var total = 0
    for (target in targets) {
        val f = target.toFile()
        if (!f.isFile || !f.name.endsWith(".lm")) continue
        val text = try {
            java.nio.file.Files.readString(f.toPath())
        } catch (e: Exception) {
            System.err.println("lumos recast --matches: 读取失败 $target: ${e.message}")
            continue
        }
        runRulesOnFile(text, target, findRules) { _, hits ->
            for (hit in hits) {
                val line = hit.span.line
                val col = hit.span.left + 1
                println("$target:$line:$col: ${hit.matchedText}")
                total++
            }
        }
    }
    println("lumos recast --matches: 命中 $total 处")
}

/** recast --recasting:只查看原有哪些内容会被替换成什么,不修改文件。 */
private fun runRecasting(rulesFile: Path, targets: List<Path>) {
    val rules = try {
        parseRulesFile(rulesFile)
    } catch (e: Exception) {
        System.err.println("lumos recast --recasting: 解析规则失败: $rulesFile -> ${e.message}")
        exitProcess(1)
    }
    val findRules = rules.filterIsInstance<Rule.Simple>()
    if (findRules.isEmpty()) {
        println("lumos recast --recasting: 无可执行的 find 规则")
        return
    }
    var total = 0
    for (target in targets) {
        val f = target.toFile()
        if (!f.isFile || !f.name.endsWith(".lm")) continue
        val text = try {
            java.nio.file.Files.readString(f.toPath())
        } catch (e: Exception) {
            System.err.println("lumos recast --recasting: 读取失败 $target: ${e.message}")
            continue
        }
        runRulesOnFile(text, target, findRules) { _, hits ->
            for (hit in hits) {
                val line = hit.span.line
                val col = hit.span.left + 1
                val replacement = when (hit.action) {
                    is lumos.recast.Action.Replace -> hit.action.code
                    lumos.recast.Action.Delete -> "(删除)"
                    is lumos.recast.Action.Insert -> "insert ${hit.action.text} at ${hit.action.at}"
                    is lumos.recast.Action.Rename -> "rename to ${hit.action.newName}"
                    null -> "(保留)"
                }
                println("$target:$line:$col: \"${hit.matchedText}\" => $replacement")
                total++
            }
        }
    }
    println("lumos recast --recasting: 预计替换 $total 处(文件未修改)")
}

/** recast(默认):应用变换。基于 Span 的源码文本替换，从后往前写回文件。 */
private fun runApply(rulesFile: Path, targets: List<Path>) {
    val rules = try {
        parseRulesFile(rulesFile)
    } catch (e: Exception) {
        System.err.println("lumos recast: 解析规则失败: $rulesFile -> ${e.message}")
        exitProcess(1)
    }
    val findRules = rules.filterIsInstance<Rule.Simple>()
    if (findRules.isEmpty()) {
        println("lumos recast: 无可执行的 find 规则")
        return
    }
    var totalChanged = 0
    for (target in targets) {
        val f = target.toFile()
        if (!f.isFile || !f.name.endsWith(".lm")) continue
        val original = try {
            java.nio.file.Files.readString(f.toPath())
        } catch (e: Exception) {
            System.err.println("lumos recast: 读取失败 $target: ${e.message}")
            continue
        }
        // 收集所有规则的 hits（基于原始文本），一次性应用，避免位移。
        val allHits = mutableListOf<MatchWalker.Hit>()
        runRulesOnFile(original, target, findRules) { _, hits ->
            allHits += hits
        }
        if (allHits.isNotEmpty()) {
            val newText = applyRuleToText(original, findRules.first(), allHits)
            try {
                java.nio.file.Files.writeString(f.toPath(), newText)
                println("lumos recast: 已修改 $target (${allHits.size} 处替换)")
                totalChanged++
            } catch (e: Exception) {
                System.err.println("lumos recast: 写入失败 $target: ${e.message}")
            }
        } else {
            println("lumos recast: 无变更 $target")
        }
    }
    println("lumos recast: 已修改 $totalChanged 个文件")
}

private data class Args(
    val input: Path,
    val output: Path?,
    val emitLlvm: Boolean,
    val emitJvm: Boolean = false,
    val lint: LintSettings = LintSettings(),
    val verify: Boolean = true,
    val optLevel: Int = 2,
    val target: Target = Target.host(),
    val mode: CompilerMode = CompilerMode.Full,
) {
    companion object {
        fun parse(args: Array<String>): Args? {
            var emitLlvm = false
            var emitJvm = false
            var output: Path? = null
            var lint = LintSettings()
            var verify = true
            var optLevel = 2
            var archKey: String? = null
            var envKey: String? = null
            var mode = CompilerMode.Full
            val rest = mutableListOf<String>()
            var i = 0
            while (i < args.size) {
                when {
                    args[i] == "--emit-llvm" -> emitLlvm = true
                    // --emit-jvm:经 JVM 字节码后端生成类(与原生路径并列,见 docs/jvm-backend.md)。
                    args[i] == "--emit-jvm" -> emitJvm = true
                    // --mode <fast|full>:代码生成档(docs/pipeline.md §4)。full
                    // (缺省)全开——产物与全量管线一致;fast 收缩为外部可达集,
                    // 死代码不进产物(体检查仍全量,诊断不受影响)。
                    args[i] == "--mode" -> {
                        if (i + 1 >= args.size) return null
                        mode = when (args[++i]) {
                            "fast" -> CompilerMode.Fast
                            "full" -> CompilerMode.Full
                            else -> return null
                        }
                    }
                    // --arch <key>:编译目标(登记表见 docs/system-programming.md §2)。
                    args[i] == "--arch" -> {
                        if (i + 1 >= args.size) return null
                        archKey = args[++i]
                    }
                    // --env <spec>:软件环境(none 或 <os>+<runtime>),与 --arch
                    // 组合经登记表解析,决定 triple 与入口/链接通道。
                    args[i] == "--env" -> {
                        if (i + 1 >= args.size) return null
                        envKey = args[++i]
                    }
                    args[i] == "-o" -> {
                        if (i + 1 >= args.size) return null
                        output = Path(args[++i])
                    }
                    // -Xno-verify:关闭 Core 形态逐 pass 验证(省约 1/3 前端时间;
                    // 破坏不变量会拖到 emitter 才暴露,调编译器自身时别开)。
                    args[i] == "-Xno-verify" -> verify = false
                    // -O0..-O3:clang 优化级别(同时作用于 rt.o 缓存键)。
                    args[i].matches(Regex("-O[0-3]")) -> optLevel = args[i][2] - '0'
                    args[i] == "--lint" -> {
                        // --lint <rule>=<level>:rule 由 Diag 注册表定义,
                        // level ∈ error|warning|ignore;可重复。
                        if (i + 1 >= args.size) return null
                        val spec = args[++i]
                        val rule = spec.substringBefore('=')
                        val levelText = spec.substringAfter('=', "")
                        val level = LintSettings.parseLevel(levelText)
                        if (levelText.isEmpty() || level == null) return null
                        lint = lint.with(rule, level) ?: return null
                    }

                    else -> rest += args[i]
                }
                i++
            }
            if (rest.size != 1) return null
            // arch/env 都缺省 → 宿主默认(triple 缺省,与历史行为一致);
            // 任一显式 → 登记表组合解析(未登记/未实施在此点名)。
            val target = if (archKey == null && envKey == null) {
                Target.host()
            } else {
                Target.resolve(archKey ?: lumos.shared.target.Arch.host().key, envKey) {
                    System.err.println(it)
                } ?: return null
            }
            if (emitLlvm && emitJvm) return null
            return Args(Path(rest[0]), output, emitLlvm, emitJvm, lint, verify, optLevel, target, mode)
        }
    }
}
