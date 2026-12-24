package lumos.core.passes

import lumos.ast.BuiltinSymbol
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreMutNewExpr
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

    fun lower(): CoreProgram {
        // 别名事实按调用点当前状态检查(不能拿函数出口快照:调用点后的重绑
        // 会改变出口组,既可能漏报也可能误报)。
        AliasFlow(program) { call, facts -> checkCall(call, facts) }.scan()
        return program
    }

    private fun checkCall(expr: CoreCallExpr, fnFacts: Map<String, Set<String>>) {
        val callee = expr.callee as? CoreNameExpr ?: return
        if (callee.symbol !is FunSymbol) return
        val fn = functionsByName[callee.name] ?: return
        if (!fn.isFfi) return
        val permissions = fn.paramPermissions
        if (permissions.none { "notAlias" in it }) return
        val pointerIndices = expr.args.indices.filter { i ->
            val t = fn.params.getOrNull(i)?.type
            t is SemaType.Ptr || t is SemaType.Addr || t is SemaType.Mut
        }
        if (pointerIndices.size < 2) return
        // 每个指针实参的别名组:名字查 AliasFlow;view/mut 构造每次求值都是
        // 新分配,视为独立组;其他非名字表达式未知(保守视为可能重叠)。
        val freshIndices = pointerIndices.filter { isFreshPointerExpr(expr.args[it]) }.toSet()
        val groups = pointerIndices.associateWith { i ->
            val arg = expr.args[i]
            when {
                arg is CoreNameExpr -> fnFacts[arg.name]
                i in freshIndices -> setOf("<fresh#$i>")
                else -> null
            }
        }
        for (i in pointerIndices) {
            if ("notAlias" !in permissions.getOrNull(i).orEmpty()) continue
            val group = groups[i]
            val overlap = pointerIndices.any { j ->
                if (j == i) return@any false
                // 新分配表达式(view/mut 构造)不可能与任何其他实参别名。
                if (i in freshIndices || j in freshIndices) return@any false
                val otherGroup = groups[j]
                // 未知指针(参数/非 view 调用结果)可能携带任意别名:保守视为重叠。
                if (group == null || otherGroup == null) true else group.any { it in otherGroup }
            }
            if (overlap) {
                val name = (expr.args[i] as? CoreNameExpr)?.name ?: "<expr>"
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

    /** 每次求值都产生新物理对象的指针表达式:与任何其他实参都不别名。 */
    private fun isFreshPointerExpr(expr: CoreExpr): Boolean = when (expr) {
        is CoreMutNewExpr -> true
        is CoreCallExpr -> {
            val callee = expr.callee as? CoreNameExpr
            callee?.name == "view" && callee.symbol is BuiltinSymbol &&
                (expr.type is SemaType.Ptr || expr.type is SemaType.Addr)
        }
        else -> false
    }
}
