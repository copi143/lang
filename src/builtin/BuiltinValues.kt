package lumos.builtin

import lumos.ast.ConstSymbol
import lumos.ast.NoDeclSpan
import lumos.ast.SemaType
import lumos.ast.Tribool
import lumos.standard.ast.BoolLit
import lumos.standard.ast.StandardExpr
import lumos.standard.ast.TriboolLit
import lumos.shared.diag.Span

/**
 * 内建值名录——%% 根的值面(true/false):TRUE/FALSE 专词退役后由 NAME 承载,
 * 表达式位走完整名字解析(预导入别名 true/false = %%logic.true/false,
 * 用户同名声明 shadow,%% 形态留作审计路径——值不进 %% 调用位)。
 *
 * 注册形态是 [ConstSymbol](值随符号携带 BoolLit):引用点由 CoreEval 直译为
 * 字面量(值是 BoolLit 的常量无需 def.const 合成体);模式位的 true/false
 * 在构建器恒转换为 bool 字面量模式(与 3 是整数字面量拼写同理)。
 */
object BuiltinValues {
    data class Decl(val name: String, val value: StandardExpr, val path: List<String>)

    private fun path(vararg segments: String) = segments.toList()

    val all: List<Decl> = listOf(
        Decl("true", BoolLit(true, NoDeclSpan), path("logic", "true")),
        Decl("false", BoolLit(false, NoDeclSpan), path("logic", "false")),
        Decl("unknown", TriboolLit(Tribool.Unknown, NoDeclSpan), path("logic", "unknown")),
    )

    val names: Set<String> = all.map { it.name }.toSet()

    /**
     * %% 树的值路径表(logic.true/false/unknown → 字面量):表达式位 `%%logic.*` 的
     * 解析目标(值随符号携带,引用点直译字面量——与裸名 true/false/unknown 的
     * ConstSymbol 引用同构;值不进 %% 调用位的律精确化为"内建函数不作值")。
     */
    val byPath: Map<List<String>, StandardExpr> by lazy {
        all.associate { it.path to it.value }
    }

    /** Check 的常量名录物化(用户同名顶层声明在 registerDecls 覆盖 = shadow)。 */
    val symbols: Map<String, ConstSymbol> = all.associate {
        val ty = when (it.value) {
            is BoolLit -> SemaType.Bool
            is TriboolLit -> SemaType.Tribool
            else -> SemaType.Error
        }
        it.name to ConstSymbol(it.name, ty, it.value)
    }
}

/** 内建值字面量换 span(byPath 的模板字面量在引用点物化)。 */
fun StandardExpr.withSpan(span: Span): StandardExpr = when (this) {
    is BoolLit -> copy(span = span)
    is TriboolLit -> copy(span = span)
    else -> this
}
