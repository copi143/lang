package lumos

import lumos.entry.Compiler
import lumos.shared.fs.TempDirs
import java.nio.file.Path

/** LLVM 后端测试的公共编译/运行辅助。 */
internal object LlvmTestSupport {
    /** .lm 内置运行时对象(不含 rt.o;自带 rt.c 源码编译的测试链路用)。 */
    val builtinObjects: List<Path>
        get() = Compiler().cachedBuiltinObjects()

    /** 链接一个用户模块(.o/.ll)所需的全部运行时对象:.lm 内置运行时 .o + rt.o
     *  (均为内容寻址缓存;.lm 内置运行时在对象级链接,IR 文本侧只见 declare)。 */
    val linkObjects: List<Path>
        // 注意 listOf 包装:java.nio.file.Path 实现 Iterable<Path>,
        // List<Path> + Path 会选中 plus(elements: Iterable) 重载,把路径按目录段展开。
        get() = builtinObjects + listOf(Compiler().cachedRtObject())

    /** 发射用户模块的 IR 文本(IR 断言用;.lm 内置运行时在对象级链接,文本侧只见 declare)。 */
    fun emit(src: String, fileName: String = "test.lm"): String = Compiler().emitLlvm(src, fileName)

    fun run(src: String, fileName: String = "test.lm"): String {
        val dir = TempDirs.create("llvm-test-")
        try {
            val irFile = dir.resolve("out.ll")
            val bin = dir.resolve("out")
            irFile.toFile().writeText(emit(src, fileName))
            // clang 驱动接受混合输入:编译 .ll 并与对象级运行时(.lm 内置 .o + rt.o)链接。
            val cmd = listOf("clang", "-std=c11", "-O0", "-Wno-override-module", "-o", bin.toString(),
                irFile.toString()) + linkObjects.map(Path::toString)
            val clang = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val clangOut = clang.inputStream.readBytes().decodeToString()
            check(clang.waitFor() == 0) { "clang failed:\n$clangOut\n${irFile.toFile().readText()}" }
            val process = ProcessBuilder(bin.toString()).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            val code = process.waitFor()
            check(code == 0) { "program failed (exit $code):\n$out\n${irFile.toFile().readText()}" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
