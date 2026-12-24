package lumos.recast.core

import java.nio.file.Files
import java.nio.file.Path
import java.util.stream.Collectors
import kotlin.io.path.writeText

/**
 * Gradle recastProve 的独立入口。只有全部规则通过证明才写注册表；编译器运行时不调用本类。
 * 参数：规则目录、注册表输出、证明报告输出。
 */
fun main(args: Array<String>) {
    require(args.size == 3) { "usage: RecastProofMain <rules-dir> <registry-out> <report-out>" }
    val input = Path.of(args[0])
    val registryOut = Path.of(args[1])
    val reportOut = Path.of(args[2])
    require(Files.isDirectory(input)) { "Recast 规则目录不存在: $input" }

    val files = Files.walk(input).use { paths ->
        paths.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".lr") }
            .sorted(Comparator.comparing { path -> input.relativize(path).toString() })
            .collect(Collectors.toList())
    }
    val parsed = files.flatMap { file ->
        val source = input.relativize(file).joinToString("/") { it.toString() }
        parseEquivRules(file, source)
    }
    require(parsed.isNotEmpty()) { "Recast 规则目录没有 .lr 等价规则: $input" }

    val proven = CoreRuleProver.proveAll(parsed)
    registryOut.toFile().delete()
    VerifiedRuleRegistry.write(proven, registryOut)
    reportOut.parent?.let(Files::createDirectories)
    reportOut.writeText(buildString {
        appendLine("Lumos Recast proof report")
        appendLine("result: PROVEN")
        appendLine("engine: parametric-algebra-v1")
        appendLine("rules: ${proven.size}")
        for (rule in proven) {
            appendLine("${rule.name}: ${rule.schema.id} (${rule.source})")
            val certificate = checkNotNull(rule.certificate) { "构建期规则 ${rule.name} 缺少证明证书" }
            certificate.assumptions.forEach { appendLine("  assume $it") }
            certificate.steps.forEach { appendLine("  $it") }
        }
    })
    println("recastProve: ${proven.size} 条 Core 等价规则全部通过构建期证明")
}
