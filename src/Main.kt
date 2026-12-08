package lumos

import lumos.entry.Compiler
import lumos.entry.CompilerMode
import lumos.entry.Manifest
import lumos.shared.diag.CompileError
import lumos.shared.diag.LintSettings
import lumos.shared.target.Target
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.writeText
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // 清单模式:lumos(无参)/ lumos run / lumos build——发现清单并按 src 工作。
    when (args.firstOrNull()) {
        null, "run", "build" -> {
            if (args.size > 1) {
                System.err.println("usage: lumos [run | build](清单模式不收参数)")
                exitProcess(2)
            }
            val manifestFile = Manifest.find(Path(".").toAbsolutePath().normalize())
            if (manifestFile == null) {
                System.err.println("找不到 ${Manifest.FILE_NAME}(自当前目录向上);直接编译请给 .lm 文件")
                exitProcess(1)
            }
            runManifest(manifestFile, build = args.firstOrNull() == "build")
            return
        }
    }
    val opts = Args.parse(args) ?: run {
        System.err.println("usage: lumos [--emit-llvm] [--arch <key>] [--env <spec>] [--mode fast|full] [-Xno-verify] [-O0..-O3] [--lint <slug>=<level>] [-o out] <file>")
        System.err.println("  --arch <amd64|arm64|ia32|thumbv7m>  编译目标(默认宿主;跨架构经交叉工具链链接,qemu 运行)")
        System.err.println("  --env <none|<os>+<runtime>>         软件环境(与 --arch 组合经登记表解析;决定 triple 与入口/链接通道)")
        System.err.println("  --lint short-circuit-effect=error|warning|ignore  (默认 error)")
        System.err.println("  --lint sibling-effect=error|warning|ignore        (默认 warning)")
        System.err.println("  --lint var-never-written=error|warning|ignore     (默认 warning)")
        exitProcess(2)
    }
    try {
        val compiler = Compiler(opts.lint, verify = opts.verify, optLevel = opts.optLevel, target = opts.target, mode = opts.mode)
        if (opts.emitLlvm) {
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
        // lumos 版本门:检查语义自 0.1 起。本编译器是 0.1 前的开发版
        // (完全不保证兼容),因此 >= 0.1 的声明一律拒绝;更低的忽略。
        manifest.lumos?.let { v ->
            val major = v.substringBefore('.').toIntOrNull() ?: 0
            val minor = v.substringAfter('.', "").substringBefore('.').toIntOrNull() ?: 0
            if (major > 0 || minor >= 1) {
                System.err.println("本编译器早于 lumos 0.1(开发版),不满足清单声明 lumos = \"$v\"")
                exitProcess(1)
            }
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

private data class Args(
    val input: Path,
    val output: Path?,
    val emitLlvm: Boolean,
    val lint: LintSettings = LintSettings(),
    val verify: Boolean = true,
    val optLevel: Int = 0,
    val target: Target = Target.host(),
    val mode: CompilerMode = CompilerMode.Full,
) {
    companion object {
        fun parse(args: Array<String>): Args? {
            var emitLlvm = false
            var output: Path? = null
            var lint = LintSettings()
            var verify = true
            var optLevel = 0
            var archKey: String? = null
            var envKey: String? = null
            var mode = CompilerMode.Full
            val rest = mutableListOf<String>()
            var i = 0
            while (i < args.size) {
                when {
                    args[i] == "--emit-llvm" -> emitLlvm = true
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
                        // --lint <rule>=<level>:rule ∈ short-circuit-effect|sibling-effect|var-never-written,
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
            return Args(Path(rest[0]), output, emitLlvm, lint, verify, optLevel, target, mode)
        }
    }
}
