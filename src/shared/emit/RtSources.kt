package lumos.shared.emit

/**
 * rt 运行时的 C 资源清单（rt.c + lm_alloc + vendored TLSF）——对象级链接
 * （Compiler.cachedRtObjects）与 MCJIT 共享库（LlvmJit.rtSharedLibrary）
 * 两条消费通道共用同一份事实。头文件不进编译列表但进缓存键。
 */
object RtSources {
    val cSources = listOf("rt.c", "lm_alloc.c", "tlsf.c")
    val cHeaders = listOf("lm_alloc.h", "lm_platform.h", "tlsf.h")

    fun read(name: String): String =
        RtSources::class.java.getResource("/runtime/$name")!!.readText()

    /** 缓存键材料：全部相关文件内容（改动任何一个都使缓存失效）。 */
    fun contentMaterial(): String = (cSources + cHeaders).joinToString(" ") { read(it) }
}
