package lumos.shared.target

/**
 * 软件环境声明(docs/system-programming.md §2):单值 `none`(裸机——无 OS 即无
 * runtime,不带 + 段)或 `<os>+<runtime>`。os 取 linux/windows/unknown;
 * runtime 取 glibc/musl/ucrt/syscall/kernel。
 *
 * env 与 arch 的组合决定 triple、入口点与链接通道(登记表见 [Registered]):
 * - `none`(裸机):入口 = 内置向量表/启动代码,-nostdlib 链接,静态重定位;
 * - libc 系(glibc/musl/ucrt):入口 = crt → C main,常规链接;
 * - `syscall`:入口 = 编译器提供的 `_start`(call main → exit_group),
 *   `-static -nostdlib -Wl,--gc-sections` 链接,无任何 libc 依赖。
 */
data class EnvSpec private constructor(val os: String?, val runtime: String?) {
    /** 裸机(none):无 OS 即无 runtime。 */
    val bareMetal: Boolean get() = os == null

    /** 入口与链接通道。 */
    val channel: Channel get() = when {
        bareMetal -> Channel.BareMetal
        runtime == "syscall" -> Channel.Syscall
        else -> Channel.Libc
    }

    enum class Channel { BareMetal, Syscall, Libc }

    /** 清单/CLI 的声明形态。 */
    fun key(): String = if (bareMetal) "none" else "$os+$runtime"

    companion object {
        val NONE = EnvSpec(null, null)
        private val osValues = setOf("linux", "windows", "unknown")
        private val runtimeValues = setOf("glibc", "musl", "ucrt", "syscall", "kernel")

        /** 解析声明形态;形态或取值非法返回 null(调用方点名)。 */
        fun parse(text: String): EnvSpec? {
            if (text == "none") return NONE
            val parts = text.split('+')
            if (parts.size != 2) return null
            val (os, runtime) = parts
            if (os !in osValues || runtime !in runtimeValues) return null
            return EnvSpec(os, runtime)
        }
    }
}

/**
 * 组合登记表(docs/system-programming.md §2)。已实施组合定义 triple 与入口
 * 通道,声明即生效;设计定稿而通道未实施的组合(musl/ucrt/kernel 系)声明即
 * 点名「未实施」,与「未登记」区分。
 */
object Registered {
    /** 已实施组合:arch 键 → (env 声明形态 → triple)。 */
    private val combos: Map<String, Map<String, String>> = mapOf(
        "amd64" to mapOf(
            "linux+glibc" to "x86_64-unknown-linux-gnu",
            "linux+syscall" to "x86_64-unknown-linux-gnu",
            "unknown+syscall" to "x86_64-unknown-none",
        ),
        "arm64" to mapOf("linux+glibc" to "aarch64-unknown-linux-gnu"),
        "ia32" to mapOf("linux+glibc" to "i686-linux-gnu"),
        "thumbv7m" to mapOf("none" to "thumbv7m-none-eabi"),
    )

    /** 设计定稿、通道未实施的组合:声明即点名「未实施」。 */
    private val designedUnimplemented: Set<Pair<String, String>> = setOf(
        "amd64" to "linux+musl",
        "amd64" to "windows+ucrt",
        "amd64" to "linux+kernel",
        "arm64" to "linux+kernel",
    )

    /** 组合的 triple;组合不在已实施表返回 null。 */
    fun tripleOf(archKey: String, env: EnvSpec): String? =
        combos[archKey]?.get(env.key())

    /** 组合是否「已设计未实施」。 */
    fun isDesignedUnimplemented(archKey: String, env: EnvSpec): Boolean =
        (archKey to env.key()) in designedUnimplemented

    /** 未登记组合的诊断文案(该 arch 已登记的 env 一并点名)。 */
    fun unregisteredComboMessage(archKey: String, envKey: String): String {
        val live = combos[archKey]?.keys
        return if (live.isNullOrEmpty()) {
            "未登记的 arch「$archKey」;已登记:${Arch.registered.joinToString("、")}"
        } else {
            "未登记的组合 arch「$archKey」× env「$envKey」;该 arch 已登记的 env:${live.joinToString("、")}"
        }
    }
}
