package lumos.shared.target

/** 已登记的硬件架构:key 是清单/`--arch` 的声明形态,triple 是规范 LLVM 三元组。 */
@Suppress("SpellCheckingInspection")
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
