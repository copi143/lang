package lumos.shared.target

/**
 * 编译目标声明(docs/system-programming.md §2 的落地子集)。
 *
 * 已登记四类:64 位小端(amd64/arm64)与 32 位小端(ia32/thumbv7m)。
 * 32 位目标的指针宽度为 4 字节,托管堆引用槽/闭包 env 槽随之变 4 字节;
 * MIXED 槽与 Obj 头保持 8 字节(与指针宽度无关,见 rt.c)。thumbv7m 是
 * Cortex-M3 裸机目标(STM32F1):无 syscall,输出走 USART1,退出为 WFI,
 * 链接走 `-nostdlib` + 内置向量表/启动代码 + STM32F1 布局链接脚本。
 */

/** 已登记的硬件架构:key 是清单/`--arch` 的声明形态,triple 是规范 LLVM 三元组。 */
enum class Arch(val key: String, val triple: String) {
    Amd64("amd64", "x86_64-unknown-linux-gnu"),
    Arm64("arm64", "aarch64-unknown-linux-gnu"),
    /** 32 位 x86(i686,SSE2 基线);保留 SysV i386 cdecl 调用约定。 */
    Ia32("ia32", "i686-linux-gnu"),
    /** Cortex-M3 裸机(thumbv7m);USART1 输出(F1 std 角线),退出为 WFI。 */
    Thumbv7m("thumbv7m", "thumbv7m-none-eabi"),
    ;

    /** 指针与寄存器宽度(字节);托管堆槽语义注意:ref 槽 = pointerBytes。 */
    val pointerBytes: Int
        get() = when (this) {
            Amd64, Arm64 -> 8
            Ia32, Thumbv7m -> 4
        }

    /** TargetMachine 创建 CPU:裸机 Cortex-M3 显式指定(指令集即 ISA 子集)。 */
    val cpu: String get() = if (this == Thumbv7m) "cortex-m3" else ""

    /** 裸机目标:无操作系统,输出走 USART1(STM32F1),产物走 -nostdlib 专用链接。 */
    val bareMetal: Boolean get() = this == Thumbv7m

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
