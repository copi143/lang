package lumos.shared.target

/**
 * 编译目标声明(docs/system-programming.md §2 的首批落地子集)。
 *
 * 只登记 64 位小端架构——与现有布局引擎(LP64、指针 8 字节)的前提一致;
 * `arm32`/`riscv*` 等取值在设计内,登记即布局工作的开始,故留扩展位。
 */

/** 已登记的硬件架构:key 是清单/`--arch` 的声明形态,triple 是规范 LLVM 三元组。 */
enum class Arch(val key: String, val triple: String) {
    Amd64("amd64", "x86_64-unknown-linux-gnu"),
    Arm64("arm64", "aarch64-unknown-linux-gnu"),
    ;

    companion object {
        /** 已登记键(诊断点名用)。 */
        val registered: List<String> = entries.map { it.key }

        fun byKey(key: String): Arch? = entries.firstOrNull { it.key == key }

        /** 宿主架构(os.arch 归一化);未登记的宿主点名——静默猜测会让产物错位。 */
        fun host(): Arch = when (val a = System.getProperty("os.arch").lowercase()) {
            "amd64", "x86_64", "x64" -> Amd64
            "aarch64", "arm64" -> Arm64
            else -> error("宿主架构 $a 不在已登记表(${registered.joinToString("、")})")
        }
    }
}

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
