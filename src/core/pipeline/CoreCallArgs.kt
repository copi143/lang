package lumos.core.pipeline

import lumos.ast.SemaType
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreParam
import lumos.shared.diag.InternalCompilerError
import lumos.ast.BindKind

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
    // vararg ffi:固定前缀之外的可变尾实参照原样直传(无投影标记)。
    if (sourceArgs.size < fn.sourceParams.size ||
        (!fn.isVariadic && sourceArgs.size != fn.sourceParams.size)
    ) {
        throw InternalCompilerError(
            stage = stage,
            invariant = "core-call-arg-projection",
            span = fn.body.span,
            detail = "函数 ${fn.name} 有 ${fn.sourceParams.size} 个源级形参，但调用点给出 ${sourceArgs.size} 个实参",
        )
    }
    val fixed = sourceArgs.take(fn.sourceParams.size)
    val tail = sourceArgs.drop(fn.sourceParams.size)
    val projected = fn.sourceParams.zip(fixed).filterNot { (param, _) -> param.type is SemaType.Mark }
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
    val result = projected.mapIndexed { index, (_, expr) -> CoreRuntimeArgument(runtimeParams[index], expr) }
        .toMutableList()
    // vararg 尾实参:无对应形参声明,以哑运行时形参(Val 传递)挂尾部。
    for (extra in tail) {
        result += CoreRuntimeArgument(
            CoreParam("__vararg", extra.type, BindKind.Val),
            extra,
        )
    }
    return result
}
