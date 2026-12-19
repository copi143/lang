package lumos.jvm

import java.io.ByteArrayOutputStream
import java.io.PrintStream

/**
 * 在当前 JVM 里装载并运行生成的类（测试用）：
 * 父类装载器是编译器自己的类装载器，所以运行时类（lumos.jvm.rt.*）直接可见。
 */
class GeneratedClassLoader(private val classes: Map<String, ByteArray>, parent: ClassLoader) :
    ClassLoader(parent) {
    /** 类表按内部名(Lm/Program)存放;装载器收到的是二进制名(Lm.Program)。 */
    override fun loadClass(name: String, resolve: Boolean): Class<*> {
        val bytes = classes[name.replace('.', '/')]
        if (bytes != null) {
            synchronized(getClassLoadingLock(name)) {
                val loaded = findLoadedClass(name)
                if (loaded == null) {
                    val c = defineClass(name, bytes, 0, bytes.size)
                    if (resolve) resolveClass(c)
                    return c
                }
                return loaded
            }
        }
        return super.loadClass(name, resolve)
    }
}

/** 入口把退出码交给这个异常：测试 JVM 不能真的 System.exit。 */
class Exited(val code: Int) : RuntimeException(null, null, false, false)

/** 一次运行的结果：退出码、标准输出与标准错误（UTF-8 解码）。 */
class RunResult(val code: Int, val output: String, val errors: String = "") {
    /** 与子进程 `redirectErrorStream(true)` 相当:标准输出在前,标准错误在后(trap 的 `rt: ...` 报告在这里)。 */
    val merged: String get() = output + errors
}

object GeneratedRunner {
    /** 运行时类的输出流与退出钩子是进程级状态：同一 JVM 里同时只能有一个程序在跑。 */
    private val gate = Any()

    /** 运行入口类的 `main(String[])`，捕获标准输出、标准错误与退出码。 */
    fun run(classes: Map<String, ByteArray>, mainClass: String, args: Array<String> = emptyArray()): RunResult = synchronized(gate) {
        val loader = GeneratedClassLoader(classes, GeneratedRunner::class.java.classLoader)
        val main = Class.forName(mainClass.replace('/', '.'), true, loader).getMethod("main", Array<String>::class.java)
        val buffer = ByteArrayOutputStream()
        val errBuffer = ByteArrayOutputStream()
        val savedOut = lumos.jvm.rt.Rt.out
        val savedErr = lumos.jvm.rt.Rt.err
        val savedHook = lumos.jvm.rt.Rt.exitHook
        var code = 0
        try {
            lumos.jvm.rt.Rt.out = PrintStream(buffer, true, Charsets.UTF_8)
            lumos.jvm.rt.Rt.err = PrintStream(errBuffer, true, Charsets.UTF_8)
            lumos.jvm.rt.Rt.exitHook = lumos.jvm.rt.Rt.ExitHook { c ->
                code = c
                throw Exited(c)
            }
            try {
                main.invoke(null, args)
            } catch (e: java.lang.reflect.InvocationTargetException) {
                // 反射调用把目标异常包一层:退出请求落定成退出码,其余原样抛出。
                val cause = e.targetException
                if (cause is Exited) code = cause.code else throw cause
            }
        } finally {
            lumos.jvm.rt.Rt.out.flush()
            lumos.jvm.rt.Rt.err.flush()
            lumos.jvm.rt.Rt.out = savedOut
            lumos.jvm.rt.Rt.err = savedErr
            lumos.jvm.rt.Rt.exitHook = savedHook
        }
        RunResult(code, buffer.toString("UTF-8"), errBuffer.toString("UTF-8"))
    }
}
