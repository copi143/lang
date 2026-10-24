package lang

import lang.diag.CompileError
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.io.path.writeText
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val opts = Args.parse(args) ?: run {
        System.err.println("usage: langc [--emit-c] [-o out] <file>")
        exitProcess(2)
    }
    try {
        val compiler = Compiler()
        if (opts.emitC) {
            val c = compiler.emitC(opts.input.toFile().readText(), opts.input.toString())
            if (opts.output != null) opts.output.writeText(c) else print(c)
        } else {
            val out = opts.output ?: Path(opts.input.fileName.toString().removeSuffix(".lang"))
            compiler.compileToBinary(opts.input, out)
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
) {
    companion object {
        fun parse(args: Array<String>): Args? {
            var emitC = false
            var output: Path? = null
            val rest = mutableListOf<String>()
            var i = 0
            while (i < args.size) {
                when (args[i]) {
                    "--emit-c" -> emitC = true
                    "-o" -> {
                        if (i + 1 >= args.size) return null
                        output = Path(args[++i])
                    }

                    else -> rest += args[i]
                }
                i++
            }
            if (rest.size != 1) return null
            return Args(Path(rest[0]), output, emitC)
        }
    }
}
