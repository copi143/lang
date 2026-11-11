package lumos

import lumos.ast.core.CoreProgram
import lumos.ast.standard.Program
import lumos.core.*
import lumos.diag.Category
import lumos.diag.Diagnostic
import lumos.diag.DiagnosticBag
import lumos.diag.Severity
import lumos.low.CoreToLow
import lumos.low.LowCheck
import lumos.low.LowToLlvm
import lumos.parse.Load
import lumos.sema.Check
import lumos.sema.Layout
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** LLVM 是唯一的编译后端；源码先经过 Check、声明级 Layout，再进入 Core AST。 */
class Compiler {
    private class PreparedCore(
        val program: Program,
        val flat: Set<String>,
        val flatVariants: Set<String>,
        /** 契约实现名录(身份 → 归属类型 → 实现);单态化的身份分派解析表。 */
        val impls: Map<lumos.ast.ContractIdentity, Map<lumos.ast.SemaType, lumos.ast.FunSymbol>>,
    )

    /** 最近一次 prepareCore 收集到的警告（CLI 打印用；LSP 自行读取 DiagnosticBag）。 */
    var warnings: List<Diagnostic> = emptyList()
        private set

    /** 布局只需要声明级信息；LastUse/Uniq/FailOrder 都在 Core 上分析。 */
    private fun prepareCore(source: String, fileName: String): PreparedCore {
        val diagnostics = DiagnosticBag()
        var program = Load.load(source, fileName, diagnostics)
        diagnostics.check()
        val checker = Check(diagnostics)
        program = checker.check(program)
        diagnostics.check()
        val layout = Layout(program)
        warnings = diagnostics.all.filter { it.severity == Severity.Warning }
        return PreparedCore(program, layout.flat, layout.flatVariants, checker.impls)
    }

    /** 去糖并检查 Core AST，供后端和 Core 结构测试使用。 */
    fun lowerToCore(source: String, fileName: String = "<src>"): CoreProgram {
        val p = prepareCore(source, fileName)
        var core = Desugar(p.program, p.flat, p.flatVariants).lower()
        // def 的编译期求值:调用点/常量引用替换为字面量;失败转诊断(带位置)。
        val (evaled, evalFailures) = CoreEval(core).evaluate()
        if (evalFailures.isNotEmpty()) {
            val diagnostics = DiagnosticBag()
            evalFailures.forEach { f ->
                diagnostics.error(Category.Unimplemented, f.span, "def 编译期求值失败:${f.message}", fileName)
            }
            diagnostics.check()
        }
        core = evaled
        core = LowerFor(core).lower()
        core = Anf(core).lower()
        core = LowerIf(core).lower()
        core = FlattenBranches(core).lower()
        core = LowerMatch(core).lower()
        core = LowerCatch(core).lower()
        // 泛型单态化:结构下降完成后、Core 分析之前(实例体同样接受
        // LastUse/FailOrder/Uniq/CoreCheck 的全套检查)。
        core = Monomorphize(core, p.impls).lower()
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

    fun compileToBinary(
        sourceFile: Path,
        output: Path,
        keep: Path? = null,
    ) {
        val ir = emitLlvm(sourceFile.readText(), sourceFile.toString())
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
}
