package lumos

import lumos.entry.Compiler
import lumos.shared.emit.LlvmJit
import lumos.shared.fs.TempDirs
import lumos.shared.target.Arch
import org.lwjgl.llvm.LLVMCore
import org.lwjgl.llvm.LLVMLinker
import java.nio.file.Path

/** LLVM 后端测试的公共编译/运行辅助。 */
internal object LlvmTestSupport {
    /** .lm 内置运行时对象(不含 rt.o;自带 rt.c 源码编译的测试链路用)。 */
    val builtinObjects: List<Path>
        get() = Compiler().cachedBuiltinObjects()

    /** 链接一个用户模块(.o/.ll)所需的全部运行时对象:.lm 内置运行时 .o + rt 对象组
     *  (均为内容寻址缓存;.lm 内置运行时在对象级链接,IR 文本侧只见 declare)。 */
    val linkObjects: List<Path>
        // 注意 listOf 包装:java.nio.file.Path 实现 Iterable<Path>,
        // List<Path> + Path 会选中 plus(elements: Iterable) 重载,把路径按目录段展开。
        get() = builtinObjects + Compiler().cachedRtObjects()

    /** 发射用户模块的 IR 文本(IR 断言用;.lm 内置运行时在对象级链接,文本侧只见 declare)。 */
    fun emit(src: String, fileName: String = "test.lm"): String = Compiler().emitLlvm(src, fileName)

    /**
     * 把 rt 运行时的全部 C 资源([lumos.shared.emit.RtSources])写入 [dir]
     * 并返回 .c 路径列表——混合输入 clang 命令(.ll + rt.c + helper.c)直接
     * 展开;头文件同目录就位。
     */
    fun writeRtSources(dir: Path): List<Path> {
        val rt = lumos.shared.emit.RtSources
        rt.writeTo(dir)
        return rt.cSources.map { dir.resolve(it) }
    }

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

    /** 内置 .lm 运行时的 module 原型缓存(JIT 通道;LLVMLinkModules2 消耗源模块,克隆隔离)。
     *  与用户模块同驻 [LlvmJit.sharedContext](链接前提),进程级持有不销毁。 */
    private val builtinModulePrototypes: List<Long> by lazy {
        Compiler().builtinLmResources.map { Compiler().compileLmModule(it, LlvmJit.sharedContext) }
    }

    /**
     * MCJIT 进程内执行(快速通道):克隆内置运行时原型链入用户模块后直接调用 main。
     * 免 clang 编译与二进制进程往返。仅适用正常退出(main return 任意 exit code
     * 均可捕获,与进程路径的 waitFor 语义一致);rt 的 die() 走 lm_panic(exit_group 134),会杀死
     * 宿主 JVM——崩溃断言(trap)用例必须走 [run] 进程路径。
     */
    fun jitOutcome(src: String, fileName: String = "test.lm"): LlvmJit.Outcome {
        val user = Compiler().emitRawModule(src, fileName, jitContext = LlvmJit.sharedContext)
        for (proto in builtinModulePrototypes) {
            val clone = LLVMCore.LLVMCloneModule(proto)
            check(!LLVMLinker.LLVMLinkModules2(user, clone)) { "LlvmJit: 内置运行时链接失败" }
        }
        return LlvmJit.runMain(user)
    }

    /** [jitOutcome] 的便利封装:断言 exit 0 并返回输出。 */
    fun jitRun(src: String, fileName: String = "test.lm"): String {
        val outcome = jitOutcome(src, fileName)
        check(outcome.code == 0) { "program failed (exit ${outcome.code}):\n${outcome.output}" }
        return outcome.output
    }

    // ---- 跨架构(qemu 用户态模拟) ----

    private fun commandExists(name: String): Boolean = runCatching {
        ProcessBuilder("which", name).redirectErrorStream(true).start().waitFor() == 0
    }.getOrDefault(false)

    /** 目标架构的 qemu 用户态模拟器名;缺席返回 null(调用方 assumeTrue 跳过)。
     *  thumbv7m 是裸机目标,没有用户态模拟——系统级运行见 [bareMetalRun]。 */
    fun qemuFor(arch: Arch): String? {
        val name = when (arch) {
            Arch.Amd64 -> "qemu-x86_64"
            Arch.Arm64 -> "qemu-aarch64"
            Arch.Ia32 -> "qemu-i386"
            Arch.Thumbv7m -> return null
        }
        return if (commandExists(name)) name else null
    }

    /** 动态链接目标的装载器/sysroot(Debian 交叉包布局;-L 前缀);null = 宿主根直接可见。 */
    private fun qemuSysroot(arch: Arch): String? = when (arch) {
        Arch.Arm64 -> "/usr/aarch64-linux-gnu"
        Arch.Amd64 -> "/usr/x86_64-linux-gnu"
        // ia32:Debian 多架构包(libc6-dev-i386)把 32 位 libc 放在宿主根
        // (/lib32、/usr/lib/i386-linux-gnu),qemu-i386 直接可见,无需前缀。
        Arch.Ia32 -> null
        Arch.Thumbv7m -> null
    }

    /**
     * 跨架构端到端:按目标编译二进制,经 qemu 用户态模拟执行并返回输出。
     * 宿主目标直接执行(不需要模拟器);非宿主目标在 qemu 缺席时返回 null,
     * 调用方用 assumeTrue(out != null) 跳过。交叉工具链(clang --target +
     * 目标 sysroot)是编译前提,缺席时 clang 错误经 check 上抛。
     */
    fun crossRun(
        src: String,
        target: lumos.shared.target.Target,
        fileName: String = "test.lm",
        lint: lumos.shared.diag.LintSettings = lumos.shared.diag.LintSettings(),
    ): String? {
        val dir = TempDirs.create("cross-test-")
        try {
            val srcFile = dir.resolve("main.lm")
            srcFile.toFile().writeText(src)
            val bin = dir.resolve("out")
            Compiler(target = target, lint = lint).compileToBinary(srcFile, bin)
            val cmd = if (target.arch == lumos.shared.target.Arch.host()) {
                // 宿主架构的二进制原生可跑(syscall 通道显式 triple 也在内)。
                listOf(bin.toString())
            } else {
                val qemu = qemuFor(target.arch) ?: return null
                val cmdList = mutableListOf(qemu)
                qemuSysroot(target.arch)?.let {
                    cmdList.add("-L")
                    cmdList.add(it)
                }
                cmdList.add(bin.toString())
                cmdList
            }
            val process = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            val code = process.waitFor()
            check(code == 0) { "program failed (exit $code,cmd: ${cmd.joinToString(" ")}):\n$out" }
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 编译 + 原生运行,返回 (stdout, 退出码)。与 [crossRun] 的差别:退出码
     * 参与断言(syscall 通道的 main 返回值经 _start 的 exit_group 退出)。
     */
    fun runWithExitCode(
        src: String,
        target: lumos.shared.target.Target,
        fileName: String = "test.lm",
        mode: lumos.entry.CompilerMode = lumos.entry.CompilerMode.Full,
    ): Pair<String, Int>? {
        val dir = TempDirs.create("exitcode-test-")
        try {
            val srcFile = dir.resolve("main.lm")
            srcFile.toFile().writeText(src)
            val bin = dir.resolve("out")
            Compiler(target = target, mode = mode).compileToBinary(srcFile, bin)
            val process = ProcessBuilder(listOf(bin.toString())).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            val code = process.waitFor()
            return out to code
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * 编译到可执行文件后用 `nm` 读出的符号名集合——导出保留的端到端断言:`--gc-sections`
     * 在链接时才裁剪,IR 里登记了 llvm.used 不代表符号留在产物里。`nm` 缺席返回 null,
     * 调用方用 assumeTrue(symbols != null) 跳过。
     */
    fun nmSymbols(sourceFile: Path): Set<String>? {
        if (!commandExists("nm")) return null
        val dir = TempDirs.create("nm-")
        try {
            val bin = dir.resolve("out")
            Compiler().compileToBinary(sourceFile, bin)
            val process = ProcessBuilder(listOf("nm", bin.toString())).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            process.waitFor()
            // 行形态:`<地址> <类型> <名称>`;未定义符号没有地址(`                 U name`)。
            return out.lineSequence().filter { it.isNotBlank() }.map { it.trim().substringAfterLast(' ') }.toSet()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** [nmSymbols] 的源码文本入口。 */
    fun nmSymbolsOf(src: String, fileName: String = "test.lm"): Set<String>? {
        val dir = TempDirs.create("nm-src-")
        try {
            val srcFile = dir.resolve(fileName)
            srcFile.toFile().writeText(src)
            return nmSymbols(srcFile)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** qemu-system(-M [machine])是否可用(裸机端到端的前提)。 */
    fun qemuSystemFor(arch: Arch): String? {
        val name = when (arch) {
            Arch.Thumbv7m -> "qemu-system-arm"
            else -> return null
        }
        return if (commandExists(name)) name else null
    }

    /**
     * 裸机端到端(thumbv7m):按目标编译固件,在 qemu-system 的 stm32vldiscovery
     * (STM32F100,F1 同宗)上运行并收割 USART1 输出。固件从 main 返回后 WFI
     * 停机、没有进程级退出码,故按超时收割输出再断言内容;模拟器或交叉工具链
     * (arm-none-eabi-gcc)缺席时返回 null,调用方用 assumeTrue 跳过。
     */
    fun bareMetalRun(src: String, target: lumos.shared.target.Target, fileName: String = "test.lm"): String? {
        if (!commandExists("arm-none-eabi-gcc")) return null
        val qemu = qemuSystemFor(target.arch) ?: return null
        val dir = TempDirs.create("baremetal-test-")
        try {
            val srcFile = dir.resolve("main.lm")
            srcFile.toFile().writeText(src)
            val elf = dir.resolve("out.elf")
            Compiler(target = target).compileToBinary(srcFile, elf)
            val process = ProcessBuilder(
                listOf("timeout", "15", qemu, "-M", "stm32vldiscovery", "-nographic", "-kernel", elf.toString()),
            ).redirectErrorStream(true).start()
            val out = process.inputStream.readBytes().decodeToString()
            process.waitFor()
            return out
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
