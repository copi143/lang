package lumos

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import lumos.entry.Compiler
import lumos.jvm.JvmUnsupported

/**
 * JVM 字节码后端的端到端对照:示例程序在 JVM 上的输出必须与原生后端的固定期望逐字节一致。
 * 依赖目标平台的特性(ffi、@section、指针)不在 JVM 表示内:用到它们的示例必须以
 * [JvmUnsupported] 明确失败,不能悄悄生成错误的代码。
 */
class JvmEndToEndTest {
    /** 示例 → 编译失败信息里必须出现的原因。日后支持了某项特性,把对应示例移回逐字节对照。 */
    private val unsupported = mapOf(
        "ffi.lm" to "ffi 函数",
        "section.lm" to "ffi val 导出常量",
        // vectors.lm 还用了 `ffi act`、指针类型 `*T` 与 bitcast;导出常量检查最先命中。
        "vectors.lm" to "ffi val 导出常量",
    )

    @Test
    fun examplesMatchNativeOutputs() {
        val files = Files.list(Path.of("examples")).use {
            it.filter { p -> p.toString().endsWith(".lm") }.toList().sorted()
        }
        check(files.isNotEmpty())
        val failures = mutableListOf<String>()
        var passed = 0
        for (file in files) {
            val name = file.fileName.toString()
            val src = file.toFile().readText()
            if (unsupported.containsKey(name)) {
                val e = assertFailsWith<JvmUnsupported>("$name 应当以 JvmUnsupported 失败") {
                    Compiler().compileToJvm(src, file.toString())
                }
                val why = unsupported.getValue(name)
                assertTrue(e.message.orEmpty().contains(why), "$name: 期望提到「$why」,实际是「${e.message}」")
                continue
            }
            val expected = exampleOutputs.getValue(name)
            val actual = try {
                val r = JvmTestSupport.runRaw(src, file.toString())
                if (r.code != 0) "<exit ${r.code}>\n${r.output}" else r.output
            } catch (e: Throwable) {
                val cause = if (e is java.lang.reflect.InvocationTargetException) e.targetException else e
                val frames = cause.stackTrace.take(9).joinToString(" ") {
                    "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
                }
                "<${cause::class.simpleName}: ${cause.message?.take(200)?.replace("\n", " ")}> $frames"
            }
            if (actual == expected) passed++ else failures += "$name\n  期望: ${preview(expected)}\n  实际: ${preview(actual)}"
        }
        assertTrue(failures.isEmpty(), "通过 $passed 个;失败:\n" + failures.joinToString("\n"))
    }

    @Test
    fun unsupportedListHasNoStaleEntries() {
        // 清单里的每个示例都必须真实存在:改名或删除后不要留下过时的豁免。
        val names = Files.list(Path.of("examples")).use { it.map { p -> p.fileName.toString() }.toList() }
        for (name in unsupported.keys) assertTrue(name in names, "examples/$name 不存在,unsupported 里的条目过时了")
    }

    private fun preview(s: String): String {
        val t = s.replace("\n", "⏎")
        return if (t.length > 400) t.take(400) + "…" else t
    }
}
