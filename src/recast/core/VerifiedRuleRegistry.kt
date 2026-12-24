package lumos.recast.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path

/** 构建期写出、运行期直接信任的精简注册表；文件里不携带证明义务或证书。 */
internal object VerifiedRuleRegistry {
    const val RESOURCE_PATH = "/META-INF/lumos/recast/verified-rules.bin"
    private const val MAGIC = 0x4c524331 // LRC1
    private const val MAX_RULES = 4096

    fun write(rules: List<ProvenCoreRule>, output: Path) {
        require(rules.isNotEmpty()) { "Recast 注册表不能为空" }
        require(rules.size <= MAX_RULES) { "Recast 规则数超过上限 $MAX_RULES: ${rules.size}" }
        require(rules.map { it.name }.distinct().size == rules.size) { "Recast 注册表含重复规则名" }
        output.parent?.let(Files::createDirectories)
        DataOutputStream(Files.newOutputStream(output).buffered()).use { out ->
            out.writeInt(MAGIC)
            out.writeInt(rules.size)
            for (rule in rules) {
                out.writeUTF(rule.name)
                out.writeUTF(rule.schema.id)
            }
        }
    }

    fun read(input: InputStream): List<ProvenCoreRule> = DataInputStream(input.buffered()).use { data ->
        require(data.readInt() == MAGIC) { "Recast 注册表格式版本不兼容" }
        val count = data.readInt()
        require(count in 1..MAX_RULES) { "Recast 注册表规则数异常: $count" }
        val names = mutableSetOf<String>()
        val rules = (0 until count).map {
            val name = data.readUTF()
            require(names.add(name)) { "Recast 注册表含重复规则名 `$name`" }
            val schemaId = data.readUTF()
            val schema = CoreRuleSchema.byId(schemaId)
                ?: throw IllegalArgumentException("Recast 注册表引用未知 schema `$schemaId`")
            ProvenCoreRule(name, schema, RESOURCE_PATH)
        }
        require(data.read() == -1) { "Recast 注册表末尾含多余数据" }
        rules
    }

    fun loadBuiltIn(): List<ProvenCoreRule> {
        val resources = javaClass.classLoader.getResources(RESOURCE_PATH.removePrefix("/")).asSequence().toList()
        check(resources.size == 1) {
            "内建 Recast 已验证注册表 $RESOURCE_PATH 应恰好有一个，实际 ${resources.size} 个；" +
                "请执行 Gradle recastProve 并检查 classpath 是否存在同名资源遮蔽"
        }
        return read(resources.single().openStream())
    }
}
