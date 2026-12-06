package lumos.shared.emit

import java.nio.file.Files
import java.nio.file.Path

/**
 * rt 运行时的 C 资源清单（rt.c + lm_alloc/lm_string/lm_io/lm_fmt +
 * vendored TLSF 与 Ryu）——对象级链接（Compiler.cachedRtObjects）、
 * MCJIT 共享库（LlvmJit.rtSharedLibrary）、测试混合编译通道共用
 * 同一份事实。头文件不进编译列表但进缓存键。
 */
object RtSources {
    /** 通用 TU(与目标无关)。lm_io 依目标分叉:linux 用 lm_io.c,裸机(STM32F1)用 lm_io_stm32.c。 */
    private val commonCSources = listOf("rt.c", "lm_alloc.c", "tlsf.c", "lm_string.c", "lm_fmt.c", "ryu/d2fixed.c")
    private val lmIoLinux = "lm_io.c"
    private val lmIoBare = "lm_io_stm32.c"

    /** 目标对应的 C 源清单(null = 宿主/Linux 语义,历史行为)。 */
    fun cSourcesFor(bareMetal: Boolean): List<String> =
        if (bareMetal) commonCSources + lmIoBare else commonCSources + lmIoLinux

    fun cHeadersFor(@Suppress("UNUSED_PARAMETER") bareMetal: Boolean): List<String> = listOf(
        "lm_alloc.h", "lm_platform.h", "tlsf.h", "lm_string.h", "lm_io.h",
        "ryu/ryu.h", "ryu/common.h", "ryu/digit_table.h",
        "ryu/d2fixed_full_table.h", "ryu/d2s_intrinsics.h",
    )

    /** 默认(Linux/宿主)清单,保持与 RtSources 历史 API 兼容。 */
    val cSources: List<String> get() = cSourcesFor(bareMetal = false)
    val cHeaders: List<String> get() = cHeadersFor(false)

    fun read(name: String): String =
        RtSources::class.java.getResource("/runtime/$name")!!.readText()

    /** 缓存键材料:全部相关文件内容(改动任何一个都使缓存失效)。 */
    fun contentMaterial(bareMetal: Boolean = false): String =
        (cSourcesFor(bareMetal) + cHeadersFor(bareMetal)).joinToString(" ") { read(it) }

    /** 对象名(拍平路径分隔,同目录输出,与 cSourcesFor 顺序一一对应)。 */
    fun objNamesFor(bareMetal: Boolean): List<String> =
        cSourcesFor(bareMetal).map { it.removeSuffix(".c").replace('/', '_') + ".o" }

    val objNames: List<String> get() = objNamesFor(false)

    /** 全部源与头写入 [dir](含 ryu/ 子目录),供编译通道暂存。 */
    private val shimHeaders = listOf("string.h", "stdlib.h", "assert.h", "inttypes.h")

    /** freestanding shim 头:写入 [dir]/shim,供裸机 TU 用 -I 引用。 */
    fun writeShims(dir: Path) {
        val shimDir = dir.resolve("shim")
        Files.createDirectories(shimDir)
        for (name in shimHeaders) {
            Files.writeString(shimDir.resolve(name),
                RtSources::class.java.getResource("/baremetal/shim/$name")!!.readText())
        }
    }

    fun writeTo(dir: Path, bareMetal: Boolean = false) {
        for (name in cSourcesFor(bareMetal) + cHeadersFor(bareMetal)) {
            val p = dir.resolve(name)
            Files.createDirectories(p.parent)
            Files.writeString(p, read(name))
        }
        if (bareMetal) writeShims(dir)
    }

    /** 逐 TU 附加编译参数:lm_string.c 关闭 builtin 识别——字节循环被
     *  loop-idiom 改写为对自身符号的调用即无限递归(no_builtin 属性
     *  之外的保险)。bareMetal 时 lm_alloc 切静态池(LM_ALLOC_STATIC_POOL)。 */
    fun extraFlags(name: String, bareMetal: Boolean = false): List<String> = when (name) {
        "lm_string.c" -> listOf("-fno-builtin")
        // Ryu 的非 buffered 包装函数(d2exp/d2s/…)引用 malloc;函数分段使
        // 步 5 链接加 -Wl,--gc-sections 时未引用节(含 malloc 引用)被裁掉。
        "ryu/d2fixed.c" -> listOf("-ffunction-sections")
        "lm_alloc.c" -> if (bareMetal) listOf("-DLM_ALLOC_STATIC_POOL") else emptyList()
        else -> emptyList()
    }
}
