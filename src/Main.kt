package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.writeText
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val opts = Args.parse(args) ?: run {
        System.err.println("usage: lumos [--emit-llvm] [-o out] <file>")
        exitProcess(2)
    }
    try {
        val compiler = Compiler()
        if (opts.emitLlvm) {
            // 与 compileToBinary 同源：内置 .lm 运行时(rt_fabs/rt_print_bool/rt_put_ascii)
            // 经 emitLlvmWithBuiltins 前置，否则 IR 只含对它们的调用而无定义。
            val ir = compiler.emitLlvmWithBuiltins(opts.input.toFile().readText(), opts.input.toString())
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

private data class Args(
    val input: Path,
    val output: Path?,
    val emitLlvm: Boolean,
) {
    companion object {
        fun parse(args: Array<String>): Args? {
            var emitLlvm = false
            var output: Path? = null
            val rest = mutableListOf<String>()
            var i = 0
            while (i < args.size) {
                when (args[i]) {
                    "--emit-llvm" -> emitLlvm = true
                    "-o" -> {
                        if (i + 1 >= args.size) return null
                        output = Path(args[++i])
                    }

                    else -> rest += args[i]
                }
                i++
            }
            if (rest.size != 1) return null
            return Args(Path(rest[0]), output, emitLlvm)
        }
    }
}
