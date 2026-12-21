package lumos.shared.target

/**
 * 编译目标声明(docs/system-programming.md §2):arch + env 组合经登记表
 * ([Registered])决定 triple,入口点与链接通道由 env 通道([EnvSpec.Channel])
 * 决定。缺省取宿主(arch = 宿主架构,env = linux+glibc,triple 缺省 =
 * LLVM 宿主默认——与历史行为逐字节一致);显式声明的 triple 取登记表规范值。
 *
 * thumbv7m 是 Cortex-M3 裸机目标(STM32F1):env = none,无 syscall,输出走
 * USART1,链接走 `-nostdlib` + 内置向量表/启动代码 + STM32F1 布局链接脚本。
 */
/**
 * 编译的目标后端。前端整体与后端无关,只有 ffi 声明的签名域按它核对:原生上按 C ABI 的域
 * (`char`、超过 64 位的整数不收),JVM 上按 JVM 绑定的域(见 `sema.CheckJvmBinding`)。
 * LSP 与其余检查通道不知道后端,按原生核对。
 */
enum class Backend { Native, Jvm }

data class Target(
    val arch: Arch,
    val env: EnvSpec,
    /** 缺省 null = LLVM 宿主默认三元组(历史行为);显式声明取登记表规范值。 */
    val tripleOverride: String? = null,
    /** 交叉编译 sysroot(缺省 null = 宿主编译);按 triple 推导为 /usr/<triple>，由 resolve() 填充。 */
    val sysroot: String? = null,
) {
    /** 裸机(env = none):内置向量表入口,静态重定位(无动态链接器填 GOT)。 */
    val bareMetal: Boolean get() = env.bareMetal

    /** 逐函数分段(未引用节可被 --gc-sections 裁剪):裸机与 syscall 通道
     *  都走 -nostdlib 链接——简易运行时里未被引用的 rt_print_f64→Ryu 链
     *  若不分段,其 malloc 引用会让 -nostdlib 链接直接失败。 */
    val sectioned: Boolean get() = env.channel != EnvSpec.Channel.Libc

    /** 目标是宿主机(产物与默认一致,链接照常)。显式声明宿主架构也算。 */
    val isHost: Boolean get() = arch == Arch.host() && tripleOverride == null

    companion object {
        /** 宿主缺省 env;thumbv7m 的唯一已实施组合是 none,取它。 */
        fun defaultEnv(arch: Arch): EnvSpec =
            if (arch == Arch.Thumbv7m) EnvSpec.NONE else EnvSpec.parse("linux+glibc")!!

        /** 宿主缺省目标(triple 缺省 = LLVM 宿主默认,与历史行为一致)。 */
        fun host(): Target = Target(Arch.host(), defaultEnv(Arch.host()))

        /**
         * 按登记表解析声明(arch 键 + 可选 env 键)→ Target;失败返回 null
         * 并已通过 [error] 点名(清单与 CLI 共用同一份诊断文案)。
         */
        fun resolve(archKey: String, envKey: String?, error: (String) -> Unit): Target? {
            val arch = Arch.byKey(archKey) ?: run {
                error(unregisteredMessage(archKey))
                return null
            }
            val env = if (envKey == null) {
                defaultEnv(arch)
            } else {
                EnvSpec.parse(envKey) ?: run {
                    error(
                        "env 形态非法:「$envKey」(合法:none 或 <os>+<runtime>;os 取 linux/windows/unknown,runtime 取 glibc/musl/ucrt/syscall/kernel)"
                    )
                    return null
                }
            }
            val triple = Registered.tripleOf(archKey, env) ?: run {
                if (Registered.isDesignedUnimplemented(archKey, env)) {
                    error("组合 arch「$archKey」× env「${env.key()}」设计已定稿,链接通道未实施")
                } else {
                    error(Registered.unregisteredComboMessage(archKey, env.key()))
                }
                return null
            }
            // 交叉编译 sysroot:Debian 多架构布局下为 /usr/<cpu>-linux-gnu，
            // 其中 <cpu> 是 triple 的首段(如 aarch64-unknown-linux-gnu → aarch64)。
            // 目录存在时启用；裸机/none 目标不设 sysroot。
            val sysroot = when {
                triple != null && env.bareMetal.not() -> {
                    val cpu = triple.substringBefore('-')
                    val candidate = java.io.File("/usr/$cpu-linux-gnu")
                    if (candidate.isDirectory) candidate.absolutePath else null
                }
                else -> null
            }
            return Target(arch, env, triple, sysroot)
        }

        /** 按键解析(缺省 env);未登记返回 null,由调用方点名。 */
        fun byKey(key: String): Target? = resolve(key, null) { }

        /** 未登记 arch 键的诊断文案(清单与 CLI 共用)。 */
        fun unregisteredMessage(key: String): String =
            "未登记的 arch「$key」;已登记:${Arch.registered.joinToString("、")}"
    }
}
