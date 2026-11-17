package lumos.core.pipeline

import lumos.ast.SemaType
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreParam
import lumos.shared.diag.InternalCompilerError

/** 一个运行时形参与其实参的配对。 */
internal data class CoreRuntimeArgument(
    val param: CoreParam,
    val expr: CoreExpr,
)

/**
 * 把源级调用实参投影到运行时形参。
 *
 * Core 调用点保留完整源级实参（含 mark），而 [CoreFunction.params] 只保留
 * 运行时形参。两边必须经由同一投影对齐，不能各自假设下标相同。
 */
internal fun projectRuntimeArguments(
    fn: CoreFunction,
    sourceArgs: List<CoreExpr>,
    stage: String,
): List<CoreRuntimeArgument> {
    if (sourceArgs.size != fn.sourceParams.size) {
        throw InternalCompilerError(
            stage = stage,
            invariant = "core-call-arg-projection",
            span = fn.body.span,
            detail = "函数 ${fn.name} 有 ${fn.sourceParams.size} 个源级形参，但调用点给出 ${sourceArgs.size} 个实参",
        )
    }
    val projected = fn.sourceParams.zip(sourceArgs).filterNot { (param, _) -> param.type is SemaType.Mark }
    val runtimeParams = fn.params
    val aligned = projected.size == runtimeParams.size && projected.zip(runtimeParams).all { (source, runtime) ->
        source.first.type == runtime.type && source.first.kind == runtime.kind
    }
    if (!aligned) {
        throw InternalCompilerError(
            stage = stage,
            invariant = "core-call-arg-projection",
            span = fn.body.span,
            detail = "函数 ${fn.name} 的源级形参投影与运行时形参不一致",
        )
    }
    return projected.mapIndexed { index, (_, expr) -> CoreRuntimeArgument(runtimeParams[index], expr) }
}
