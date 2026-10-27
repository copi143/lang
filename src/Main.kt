package lang

import lang.diag.CompileError
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.writeText
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val opts = Args.parse(args) ?: run {
        System.err.println("usage: langc [--emit-c|--emit-llvm] [--backend c|llvm] [-o out] <file>")
        exitProcess(2)
    }
    try {
        val compiler = Compiler()
        when {
            opts.emitC -> {
                val c = compiler.emitC(opts.input.toFile().readText(), opts.input.toString())
                if (opts.output != null) opts.output.writeText(c) else print(c)
            }

            opts.emitLlvm -> {
                val ir = compiler.emitLlvm(opts.input.toFile().readText(), opts.input.toString())
                if (opts.output != null) opts.output.writeText(ir) else print(ir)
            }

            else -> {
                if (opts.backend == Backend.C) {
                    System.err.println("警告: C 后端已降级为实验性对照后端，不保证非局部出口的清理与写回语义")
                }
                val out = opts.output ?: Path(opts.input.fileName.toString().removeSuffix(".lang"))
                compiler.compileToBinary(opts.input, out, opts.backend)
            }
        }
    } catch (e: CompileError) {
        System.err.println(e.message ?: "compile failed")
        exitProcess(1)
    }
}

private data class Args(
    val input: Path,
    val output: Path?,
    val emitC: Boolean,
    val emitLlvm: Boolean,
    val backend: Backend,
) {
    companion object {
        fun parse(args: Array<String>): Args? {
            var emitC = false
            var emitLlvm = false
            var backend = Backend.LLVM
            var output: Path? = null
            val rest = mutableListOf<String>()
            var i = 0
            while (i < args.size) {
                when (args[i]) {
                    "--emit-c" -> emitC = true
                    "--emit-llvm" -> emitLlvm = true
                    "--backend" -> {
                        if (i + 1 >= args.size) return null
                        backend = parseBackend(args[++i]) ?: return null
                    }

                    "-o" -> {
                        if (i + 1 >= args.size) return null
                        output = Path(args[++i])
                    }

                    else -> {
                        val arg = args[i]
                        if (arg.startsWith("--backend=")) {
                            backend = parseBackend(arg.removePrefix("--backend=")) ?: return null
                        } else {
                            rest += arg
                        }
                    }
                }
                i++
            }
            if (rest.size != 1) return null
            if (emitC && emitLlvm) return null
            return Args(Path(rest[0]), output, emitC, emitLlvm, backend)
        }

        private fun parseBackend(value: String): Backend? = when (value) {
            "c" -> Backend.C
            "llvm" -> Backend.LLVM
            else -> null
        }
    }
}
