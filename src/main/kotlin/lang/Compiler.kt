package lang

import lang.diag.CompileError
import lang.diag.DiagnosticBag
import lang.emit.CEmitter
import lang.parse.Load
import lang.sema.Check
import lang.sema.FailOrder
import lang.sema.LastUse
import lang.sema.Layout
import lang.sema.Uniq
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

class Compiler {
    fun emitC(source: String, fileName: String = "<src>"): String {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, fileName, diagnostics)
        diagnostics.check()
        Check(diagnostics).check(program)
        diagnostics.check()
        val moves = LastUse(program).analyze()
        val layout = Layout(program)
        val valued = layout.flat + layout.flatEnums
        val failPlans = FailOrder(program, valued).analyze()
        return CEmitter(
            program,
            Uniq(program, moves, failPlans, valued).analyze(),
            moves,
            failPlans,
            layout.flat,
            layout.flatEnums,
        ).emit()
    }

    fun compileToBinary(sourceFile: Path, output: Path, keepC: Path? = null) {
        val c = emitC(sourceFile.readText(), sourceFile.toString())
        keepC?.writeText(c)
        val cFile = keepC ?: output.resolveSibling(output.fileName.toString() + ".c")
        if (keepC == null) cFile.writeText(c)
        val proc = ProcessBuilder("gcc", "-std=c11", "-O0", "-o", output.toString(), cFile.toString())
            .inheritIO()
            .start()
        val code = proc.waitFor()
        if (keepC == null) cFile.toFile().delete()
        if (code != 0) error("gcc 失败 (exit $code)")
    }
}

fun compileOrExit(source: String, fileName: String): String =
    try {
        Compiler().emitC(source, fileName)
    } catch (e: CompileError) {
        System.err.println(e.message)
        kotlin.system.exitProcess(1)
    }
