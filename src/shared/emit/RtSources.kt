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
    val cSources = listOf(
        "rt.c", "lm_alloc.c", "tlsf.c",
        "lm_string.c", "lm_io.c", "lm_fmt.c", "ryu/d2fixed.c",
    )
    val cHeaders = listOf(
        "lm_alloc.h", "lm_platform.h", "tlsf.h", "lm_string.h", "lm_io.h",
        "ryu/ryu.h", "ryu/common.h", "ryu/digit_table.h",
        "ryu/d2fixed_full_table.h", "ryu/d2s_intrinsics.h",
    )

    fun read(name: String): String =
        RtSources::class.java.getResource("/runtime/$name")!!.readText()

    /** 缓存键材料：全部相关文件内容（改动任何一个都使缓存失效）。 */
    fun contentMaterial(): String = (cSources + cHeaders).joinToString(" ") { read(it) }

    /** 对象名（拍平路径分隔，同目录输出，与 cSources 顺序一一对应）。 */
    val objNames: List<String> = cSources.map { it.removeSuffix(".c").replace('/', '_') + ".o" }

    /** 全部源与头写入 [dir]（含 ryu/ 子目录），供编译通道暂存。 */
    fun writeTo(dir: Path) {
        for (name in cSources + cHeaders) {
            val p = dir.resolve(name)
            Files.createDirectories(p.parent)
            Files.writeString(p, read(name))
        }
    }

    /** 逐 TU 附加编译参数：lm_string.c 关闭 builtin 识别——字节循环被
     *  loop-idiom 改写为对自身符号的调用即无限递归（no_builtin 属性
     *  之外的保险）。 */
    fun extraFlags(name: String): List<String> = when (name) {
        "lm_string.c" -> listOf("-fno-builtin")
        // Ryu 的非 buffered 包装函数(d2exp/d2s/…)引用 malloc;函数分段使
        // 步 5 链接加 -Wl,--gc-sections 时未引用节(含 malloc 引用)被裁掉。
        "ryu/d2fixed.c" -> listOf("-ffunction-sections")
        else -> emptyList()
    }
}
