package lumos

import lumos.shared.diag.Diag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 诊断编号注册表 ↔ docs/diagnostics.md 的同步锁(rtSigs 式对照):
 * 注册表每条必须出现在文档索引表中,文档索引行必须对应注册表条目——漂移即红。
 */
class DiagDocSyncTest {
    private val docPath = "docs/diagnostics.md"

    /** 文档索引表中的编号行(解析 `| EFF-001 | slug | 默认 | 说明 |` 形态)。 */
    private fun docEntries(): Map<String, Pair<String, String>> {
        val text = File(docPath).readText()
        val rows = Regex("""^\| ([A-Z]{3}-\d{3}) \| ([a-z-]+) \| (Error|Warning|Ignore) \| (.+) \|$""", RegexOption.MULTILINE)
        return rows.findAll(text).associate {
            it.groupValues[1] to (it.groupValues[2] to it.groupValues[4])
        }
    }

    @Test
    fun everyRegistryEntryIsDocumented() {
        val doc = docEntries()
        for (d in Diag.entries) {
            val row = doc[d.code]
            assertTrue(row != null, "注册表条目 ${d.code}(${d.slug}) 未写入 $docPath")
            assertEquals(d.slug, row!!.first, "${d.code} 的 slug 与文档不一致")
        }
    }

    @Test
    fun everyDocRowExistsInRegistry() {
        val doc = docEntries()
        assertTrue(doc.isNotEmpty(), "$docPath 缺少索引表")
        for ((code, row) in doc) {
            val d = Diag.entries.firstOrNull { it.code == code }
            assertTrue(d != null, "文档中的编号 $code 不在注册表中(编号只增不改;废弃需保留条目)")
            assertEquals(row.first, d!!.slug, "$code 的 slug 与注册表不一致")
        }
    }

    @Test
    fun codesAreUniqueAndWellFormed() {
        val codes = Diag.entries.map { it.code }
        assertEquals(codes.size, codes.toSet().size, "编号重复")
        for (d in Diag.entries) {
            assertTrue(Regex("[A-Z]{3}-\\d{3}").matches(d.code), "编号形态非法:${d.code}")
            assertEquals(d.category.prefix, d.code.substringBefore('-'), "编号前缀与大类不一致:${d.code}")
        }
    }
}
