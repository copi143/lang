package lumos.builtin

import lumos.ast.ConstSymbol
import lumos.ast.NoDeclSpan
import lumos.ast.SemaType
import lumos.standard.ast.BoolLit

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
    data class Decl(val name: String, val value: Boolean, val path: List<String>)

    private fun path(vararg segments: String) = segments.toList()

    val all: List<Decl> = listOf(
        Decl("true", true, path("logic", "true")),
        Decl("false", false, path("logic", "false")),
    )

    val names: Set<String> = all.map { it.name }.toSet()

    /** Check 的常量名录物化(用户同名顶层声明在 registerDecls 覆盖 = shadow)。 */
    val symbols: Map<String, ConstSymbol> = all.associate {
        it.name to ConstSymbol(it.name, SemaType.Bool, BoolLit(it.value, NoDeclSpan))
    }
}
