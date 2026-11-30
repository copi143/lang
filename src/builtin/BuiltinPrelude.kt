package lumos.builtin

import lumos.ast.FunSymbol

/**
 * prelude 直连内建的注册槽——`@runtime(%%path) fun …` 声明的符号面派生。
 *
 * prelude 源(resources/runtime/prelude_*.lm)由 Check 的 [ensurePrelude][lumos.sema.Check]
 * 惰性装载并 Check 一次:路径绑定注册进 [pathFuns](内建树的函数面延伸),
 * 裸名预导入由消费方 putAll(用户同名声明覆盖 = shadow,与 BuiltinFuncs.symbols
 * 同款;真身经 %% 路径恒可达)。
 *
 * 本体是完全普通的 Lumos 函数:普通调用检查、可作函数值、IR 走
 * builtinLmResources 的 .lm 拼接通道(fn_ 前缀 define)。槽只存数据——
 * 装载逻辑在 sema(避免 builtin → sema 循环依赖)。
 */
object BuiltinPrelude {
    /** %% 路径 → 直连函数符号(内建树函数面的 runtime 延伸;用户 shadow 不覆盖路径)。 */
    @Volatile
    var pathFuns: Map<List<String>, FunSymbol> = emptyMap()

    /**
     * prelude 的声明本体(已 Check 一次):并入用户 program 使 Core 生成
     * 携带函数体(物化符号 ↔ Core 函数对应;用户 shadow 的同名声明剔除)。
     */
    @Volatile
    var decls: List<lumos.ast.Decl> = emptyList()

    /** 裸名面(路径末段;预导入别名与补全枚举)。 */
    val names: Set<String> get() = pathFuns.values.map { it.name }.toSet()

    /** Core/Low 内部名:prelude 直连函数的 Core 函数名(与用户同名声明不撞名)。 */
    fun coreFunName(bare: String): String = "prelude_$bare"

    /** 内部名全集(CoreFunction.name 对照;CoreEval 的 def 求值域判别)。 */
    val coreNames: Set<String> get() = pathFuns.values.map { it.coreName ?: it.name }.toSet()

    /** 裸名 → 符号(用户函数名录物化;用户同名声明 shadow 覆盖)。 */
    val bareFuns: Map<String, FunSymbol> get() = pathFuns.values.associateBy { it.name }

    /** 惰性装载是否已发生(幂等;装载逻辑在 sema.Check.ensurePrelude)。 */
    @Volatile
    var loaded: Boolean = false
}
