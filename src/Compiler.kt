package lang

import lang.core.CoreCheck
import lang.core.CoreFailOrder
import lang.core.CoreLastUse
import lang.core.CoreProgram
import lang.core.CoreUniq
import lang.core.Desugar
import lang.diag.CompileError
import lang.diag.DiagnosticBag
import lang.emit.CEmitter
import lang.emit.LlvmEmitter
import lang.parse.Load
import lang.sema.*
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** LLVM 是默认后端；C 后端已降级为实验性对照实现，不保证完整语义。 */
enum class Backend { C, LLVM }

class Compiler {
    private class Prepared(
        val program: lang.ast.Program,
        val analysis: Uniq.Result,
        val moves: Set<lang.ast.NameExpr>,
        val failPlans: Map<lang.ast.FunDecl, FailOrder.Plan>,
        val flat: Set<String>,
        val flatEnums: Set<String>,
    )

    private class PreparedCore(
        val program: lang.ast.Program,
        val flat: Set<String>,
        val flatEnums: Set<String>,
    )

    private fun prepare(source: String, fileName: String): Prepared {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, fileName, diagnostics)
        diagnostics.check()
        Check(diagnostics).check(program)
        diagnostics.check()
        val moves = LastUse(program).analyze()
        val layout = Layout(program)
        val valued = layout.flat + layout.flatEnums
        val failPlans = FailOrder(program, valued).analyze()
        return Prepared(
            program,
            Uniq(program, moves, failPlans, valued).analyze(),
            moves,
            failPlans,
            layout.flat,
            layout.flatEnums,
        )
    }

    /** LLVM/Core 路径只需要声明级布局；LastUse/Uniq/FailOrder 都在 Core 上重新分析。 */
    private fun prepareCore(source: String, fileName: String): PreparedCore {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, fileName, diagnostics)
        diagnostics.check()
        Check(diagnostics).check(program)
        diagnostics.check()
        val layout = Layout(program)
        return PreparedCore(program, layout.flat, layout.flatEnums)
    }

    fun emitC(source: String, fileName: String = "<src>"): String {
        val p = prepare(source, fileName)
        return CEmitter(p.program, p.analysis, p.moves, p.failPlans, p.flat, p.flatEnums).emit()
    }

    /** 去糖并检查 Core AST，供后端和 Core 结构测试使用。 */
    fun lowerToCore(source: String, fileName: String = "<src>"): CoreProgram {
        val p = prepareCore(source, fileName)
        var core = Desugar(p.program, p.flat, p.flatEnums).lower()
        CoreLastUse(core).analyze()
        val violations = CoreFailOrder(core).analyze()
        core = core.copy(
            functions = core.functions.map { funDecl ->
                funDecl.copy(failPlanViolation = violations[funDecl])
            },
        )
        val uniq = CoreUniq(core).analyze()
        core = core.copy(
            functions = core.functions.map { funDecl ->
                funDecl.copy(
                    normal = uniq.normal.getValue(funDecl),
                    unique = uniq.unique[funDecl],
                )
            },
        )
        CoreCheck(core).check()
        return core
    }

    fun emitLlvm(source: String, fileName: String = "<src>"): String {
        return LlvmEmitter(lowerToCore(source, fileName)).emit()
    }

    fun compileToBinary(
        sourceFile: Path,
        output: Path,
        backend: Backend = Backend.LLVM,
        keep: Path? = null,
    ) {
        when (backend) {
            Backend.C -> {
                val c = emitC(sourceFile.readText(), sourceFile.toString())
                keep?.writeText(c)
                val cFile = keep ?: output.resolveSibling(output.fileName.toString() + ".c")
                if (keep == null) cFile.writeText(c)
                val proc =
                    ProcessBuilder("gcc", "-std=c11", "-O0", "-o", output.toString(), cFile.toString()).inheritIO().start()
                val code = proc.waitFor()
                if (keep == null) cFile.toFile().delete()
                if (code != 0) error("gcc 失败 (exit $code)")
            }

            Backend.LLVM -> {
                val ir = emitLlvm(sourceFile.readText(), sourceFile.toString())
                keep?.writeText(ir)
                val tmpDir = Files.createTempDirectory("langc-llvm")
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
        }
    }
}

fun compileOrExit(source: String, fileName: String): String = try {
    Compiler().emitC(source, fileName)
} catch (e: CompileError) {
    System.err.println(e.message)
    kotlin.system.exitProcess(1)
}
