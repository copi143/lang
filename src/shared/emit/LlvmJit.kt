package lumos.shared.emit

import lumos.shared.fs.TempDirs
import org.lwjgl.PointerBuffer
import org.lwjgl.llvm.LLVMCore
import org.lwjgl.llvm.LLVMExecutionEngine
import org.lwjgl.llvm.LLVMSupport
import org.lwjgl.llvm.LLVMMCJITCompilerOptions
import org.lwjgl.system.MemoryUtil
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.lang.foreign.ValueLayout
import java.lang.invoke.MethodHandle
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

/**
 * MCJIT 进程内执行:模块 main 直接调用,免 clang 编译与二进制进程往返(测试快速通道)。
 *
 * 与对象级链接路径的关系:rt.c 同时以 rt.o(链接器路径)与 rt.so(本路径,
 * 经 [LLVMExecutionEngine.LLVMLoadLibraryPermanently] 注册供 MCJIT 符号解析)
 * 两种形态缓存;内置 .lm 运行时不经本类——调用方以 LLVMCloneModule 克隆原型
 * 后 LLVMLinkModules2 链入用户模块。
 *
 * 边界:JIT 内 lm_panic/trap(exit_group)会连带杀死宿主 JVM,会崩溃的程序必须走进程路径。
 */
object LlvmJit {

    /** 执行结果:exit code 与捕获的 stdout+stderr(与进程路径 redirectErrorStream 对齐)。 */
    class Outcome(val code: Int, val output: String)

    private var runtimeReady = false

    /**
     * JIT 共享 context:克隆的内置运行时原型与用户模块必须在同一 context
     * (LLVMLinkModules2 的前提);进程级持有,不销毁(进程退出回收)。
     */
    val sharedContext: Long by lazy {
        ensureRuntime()
        LLVMCore.LLVMContextCreate()
    }

    @Synchronized
    private fun ensureRuntime() {
        if (runtimeReady) return
        LlvmSupport.ensureLoaded()
        LLVMExecutionEngine.LLVMLinkInMCJIT()
        // MCJIT 的默认符号解析走 DynamicLibrary::SearchForAddressOfSymbol,
        // LoadLibraryPermanently 加载即注册;rt.so 提供全部 rt_* 原生函数。
        check(!LLVMSupport.LLVMLoadLibraryPermanently(rtSharedLibrary().toString())) {
            "LlvmJit: 无法加载 rt 共享库"
        }
        // i128 除法/取模、f128 四则等在 x86 上无硬件指令,LLVM 生成 libcall
        // (__divti3/__addtf3 等);进程路径由 clang 链接 libgcc/compiler-rt 提供,
        // MCJIT 需显式加载。已随 JVM 加载时 dlopen 返回同一句柄,幂等。
        check(!LLVMSupport.LLVMLoadLibraryPermanently("libgcc_s.so.1")) {
            "LlvmJit: 无法加载 libgcc_s(soft-float/int builtins)"
        }
        runtimeReady = true
    }

    /** rt 运行时(全部 C TU,与对象级链接同一源清单 [RtSources])的共享库
     *  (内容寻址缓存;MCJIT 符号解析用,与对象级链接的 rt 对象组并存)。 */
    private fun rtSharedLibrary(): Path {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest("${RtSources.contentMaterial()}\u0000jit".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val xdg = System.getenv("XDG_CACHE_HOME")
        val cacheRoot = if (xdg != null) Path.of(xdg, "lumos", "rt")
        else Path.of(System.getProperty("user.home"), ".cache", "lumos", "rt")
        Files.createDirectories(cacheRoot)
        val so = cacheRoot.resolve("$hash.so")
        if (Files.exists(so)) return so
        // 同目录暂存 + 原子 rename(与 cachedRtObjects 同纪律)。
        val tmpDir = Files.createTempDirectory(cacheRoot, "staging-")
        try {
            RtSources.writeTo(tmpDir)
            val tmpSo = tmpDir.resolve("rt.so")
            // 单命令多 TU 无法逐文件追加 extraFlags,统一 -fno-builtin
            // (JIT 通道,rt.c 的 memcpy 内联损失可接受);-DNDEBUG 同对象通道。
            val proc = ProcessBuilder(
                listOf(
                    "clang", "-std=c11", "-O0", "-fPIC", "-shared", "-DNDEBUG", "-fno-builtin",
                    "-I", tmpDir.toString(), "-o", tmpSo.toString(),
                ) + RtSources.cSources.map { tmpDir.resolve(it).toString() },
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.readBytes().decodeToString()
            check(proc.waitFor() == 0) { "clang rt.so failed:\n$out" }
            Files.move(
                tmpSo, so,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            return so
        } finally {
            tmpDir.toFile().deleteRecursively()
        }
    }

    /** 在 MCJIT 上执行 module 的 main;module 所有权移交 ExecutionEngine(销毁时连带释放)。 */
    fun runMain(module: Long): Outcome {
        ensureRuntime()
        val eeOut = PointerBuffer.allocateDirect(1)
        val errOut = PointerBuffer.allocateDirect(1)
        val opts = LLVMMCJITCompilerOptions.calloc(1)
        try {
            LLVMExecutionEngine.LLVMInitializeMCJITCompilerOptions(opts)
            val failed = LLVMExecutionEngine.LLVMCreateMCJITCompilerForModule(eeOut, module, opts, errOut)
            if (failed) {
                val p = errOut.get(0)
                val msg = if (p == 0L) "unknown error" else MemoryUtil.memUTF8(p)
                // 创建失败:module 未被接管,手动释放防泄漏。
                LLVMCore.LLVMDisposeModule(module)
                error("LlvmJit: MCJIT 创建失败: $msg")
            }
        } finally {
            opts.free()
        }
        val ee = eeOut.get(0)
        try {
            val main = LLVMCore.LLVMGetNamedFunction(module, "main")
            check(main != 0L) { "LlvmJit: 模块缺少 main 入口" }
            return StdoutCapture.capture {
                // n* 原生入口:argc=0 + argv/envp=NULL(LWJGL 包装层的 checkBuffer 不接受空 buffer)。
                LLVMExecutionEngine.nLLVMRunFunctionAsMain(ee, main, 0, 0L, 0L)
            }
        } finally {
            LLVMExecutionEngine.LLVMDisposeExecutionEngine(ee)
        }
    }

    /**
     * stdout/stderr 捕获:JIT 代码经 lm_write 直写宿主 fd,无法 Java 层拦截;
     * POSIX fd 层重定向(FFM downcall dup/dup2/creat/fflush)把执行窗口的
     * fd1/fd2 切到临时文件,结束后恢复。fflush(NULL) 冲刷全部 FILE 缓冲,
     * 保证捕获边界干净。测试 fork JVM 内用例串行,无并发竞态。
     */
    private object StdoutCapture {
        private val linker = Linker.nativeLinker()
        private val libc = linker.defaultLookup()

        private fun fn(name: String, ret: ValueLayout, vararg args: ValueLayout): MethodHandle =
            linker.downcallHandle(libc.find(name).get(), FunctionDescriptor.of(ret, *args))

        private val dup = fn("dup", ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        private val dup2 = fn("dup2", ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        private val closeFn = fn("close", ValueLayout.JAVA_INT, ValueLayout.JAVA_INT)
        private val creat = fn("creat", ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT)
        private val fflush = fn("fflush", ValueLayout.JAVA_INT, ValueLayout.ADDRESS)

        fun capture(block: () -> Int): Outcome {
            val dir = TempDirs.create("jit-out-")
            val tmp = dir.resolve("out.txt")
            try {
                Arena.ofConfined().use { arena ->
                    val path = arena.allocateFrom(tmp.toString())
                    // creat(path, 0600) = open(path, O_WRONLY|O_CREAT|O_TRUNC, 0600)
                    val fd = creat.invoke(path, 384) as Int
                    check(fd >= 0) { "LlvmJit: 捕获文件创建失败: $tmp" }
                    val saved1 = dup.invoke(1) as Int
                    val saved2 = dup.invoke(2) as Int
                    check(saved1 >= 0 && saved2 >= 0) { "LlvmJit: stdout/stderr 备份失败" }
                    try {
                        dup2.invoke(fd, 1)
                        dup2.invoke(fd, 2)
                        closeFn.invoke(fd)
                        fflush.invoke(MemorySegment.NULL) // 清既有缓冲,不捕获他人输出
                        val code = block()
                        fflush.invoke(MemorySegment.NULL)
                        return Outcome(code, tmp.toFile().readText())
                    } finally {
                        fflush.invoke(MemorySegment.NULL)
                        dup2.invoke(saved1, 1)
                        dup2.invoke(saved2, 2)
                        closeFn.invoke(saved1)
                        closeFn.invoke(saved2)
                    }
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    }
}
