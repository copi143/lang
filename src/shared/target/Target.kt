package lumos.shared.target

/**
 * 一次编译的目标。tripleOverride 为空表示取 LLVM 默认三元组(宿主的历史
 * 行为形态);显式声明(清单 arch 键 / `--arch`)用登记表的规范三元组。
 */
data class Target(val arch: Arch, val tripleOverride: String? = null) {
    /** 目标是宿主机(显式声明宿主架构也算:产物与默认一致,链接照常)。 */
    val isHost: Boolean get() = arch == Arch.host()

    companion object {
        fun host(): Target = Target(Arch.host())

        /** 登记键解析;未登记返回 null,由调用方点名(清单解析/CLI 各自语境)。 */
        fun byKey(key: String): Target? = Arch.byKey(key)?.let { Target(it, it.triple) }

        /** 未登记键的诊断文案(清单与 CLI 共用)。 */
        fun unregisteredMessage(key: String): String =
            "未登记的 arch「$key」;已登记:${Arch.registered.joinToString("、")}"
    }
}
