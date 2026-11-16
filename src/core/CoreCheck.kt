package lumos.core

import lumos.ast.core.CoreProgram

/**
 * Core AST 的最终内部不变量检查。
 *
 * 具体约束由 [CoreVerifier] 按 [CoreForm] 统一实现；CoreCheck 保留为兼容入口，
 * 表示“最终 Core 已达到可交给 CoreToLow 的 Analyzed 形态”。
 */
class CoreCheck(private val program: CoreProgram) {
    fun check() {
        CoreVerifier(program).verify(CoreForm.Analyzed, "CoreCheck")
    }
}
