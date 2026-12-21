package lumos.core.passes

import lumos.ast.SemaType
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreProgram
import lumos.shared.diag.Category
import lumos.shared.diag.CompileError
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.Severity

/**
 * FFI 指针权限检查(阶段 2,notAlias 数据流消费端):作用于**全部**函数(权限是
 * 内存安全性质,不限 @checked),遍历函数体的 ffi 调用点,用 AliasFlow 别名
 * 事实检查 @notAlias 实参的别名性——
 * 被调方 @notAlias 参数实参的别名组不得与其他指针实参的别名组重叠
 * (AliasFlow 精确化,超越符号同名:val b = a 后 a 与 b 不同名但同组,重叠即拒绝)。
 *
 * 非名字实参(表达式)视为未知,不判(不误报)。被调方非 ffi 或无 notAlias
 * 参数时跳过。与 @writable 的调用点匹配(sema 层)互补——本 pass 是数据流
 * 精确层,在 Core 形态上运行(Desugar/Monomorphize 之后,别名关系已成形)。
 */
internal class FfiPermissionCheck(private val program: CoreProgram) {
    private val functionsByName = program.functions.associateBy { it.name }

    /** 别名事实(函数名 → 名字 → 别名组成员集);对每个函数的 body 逐函数扫描。 */
    private val aliasFacts = AliasFlow(program).scan()

    fun lower(): CoreProgram {
        for (fn in program.functions) {
            checkFunction(fn)
        }
        return program
    }

    private fun checkFunction(fn: CoreFunction) {
        val fnFacts = aliasFacts[fn.name] ?: emptyMap()
        object : CoreWalk() {
            override fun walkExpr(expr: CoreExpr) {
                if (expr is CoreCallExpr) {
                    checkCall(expr, fnFacts)
                }
                super.walkExpr(expr)
            }
        }.walkBlock(fn.body)
    }

    private fun checkCall(expr: CoreCallExpr, fnFacts: Map<String, Set<String>>) {
        val calleeName = (expr.callee as? CoreNameExpr)?.name ?: return
        val permissions = functionsByName[calleeName]?.paramPermissions ?: return
        if (permissions.none { it == "notAlias" }) return
        val argNames = expr.args.mapNotNull { (it as? CoreNameExpr)?.name }
        expr.args.forEachIndexed { i, arg ->
            if (permissions.getOrNull(i) != "notAlias") return@forEachIndexed
            val name = (arg as? CoreNameExpr)?.name ?: return@forEachIndexed
            val group = fnFacts[name] ?: setOf(name)
            val overlap = argNames.filter { it != name }.any { other ->
                (fnFacts[other] ?: setOf(other)).any { it in group }
            }
            if (overlap) {
                throw CompileError(
                    listOf(
                        Diagnostic(
                            expr.span,
                            "@notAlias 实参 $name 与其他指针实参别名(AliasFlow 组重叠),违反别名性权限",
                            Severity.Error,
                            Category.Alias,
                        ),
                    ),
                )
            }
        }
    }
}
