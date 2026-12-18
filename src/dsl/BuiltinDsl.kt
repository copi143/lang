package lumos.dsl

/** 编译器内嵌的 DSL 处理器，启动时登记进 [DslRegistry]。 */
object BuiltinDslProcessors {
    val all: List<DslProcessor> = listOf(RegMapDsl)
}
