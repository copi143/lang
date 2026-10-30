package lang

import lang.core.Anf
import lang.core.CoreCheck
import lang.core.CoreFailOrder
import lang.core.CoreLastUse
import lang.core.CoreProgram
import lang.core.CoreUniq
import lang.core.Desugar
import lang.core.FlattenBranches
import lang.core.LowerFor
import lang.core.LowerIf
import lang.core.LowerMatch
import lang.diag.DiagnosticBag
import lang.emit.LlvmEmitter
import lang.parse.Load
import lang.sema.Check
import lang.sema.Layout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** LLVM 是唯一的编译后端；源码先经过 Check、声明级 Layout，再进入 Core AST。 */
class Compiler {
    private class PreparedCore(
        val program: lang.ast.Program,
        val flat: Set<String>,
        val flatEnums: Set<String>,
    )

    /** Core 路径只需要声明级布局；LastUse/Uniq/FailOrder 都在 Core 上分析。 */
    private fun prepareCore(source: String, fileName: String): PreparedCore {
        val diagnostics = DiagnosticBag()
        val program = Load.load(source, fileName, diagnostics)
        diagnostics.check()
        Check(diagnostics).check(program)
        diagnostics.check()
        val layout = Layout(program)
        return PreparedCore(program, layout.flat, layout.flatEnums)
    }

    /** 去糖并检查 Core AST，供后端和 Core 结构测试使用。 */
    fun lowerToCore(source: String, fileName: String = "<src>"): CoreProgram {
        val p = prepareCore(source, fileName)
        var core = Desugar(p.program, p.flat, p.flatEnums).lower()
        core = LowerFor(core).lower()
        core = Anf(core).lower()
        core = LowerIf(core).lower()
        core = FlattenBranches(core).lower()
        core = LowerMatch(core).lower()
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
        keep: Path? = null,
    ) {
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
