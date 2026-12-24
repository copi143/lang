package lumos

import lumos.recast.core.CoreRuleProver
import lumos.recast.core.VerifiedRuleRegistry
import lumos.recast.core.parseEquivRules
import lumos.shared.fs.TempDirs
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 等价 DSL、证明模板约束与注册表格式测试。 */
class RecastProofTest {
    @Test
    fun checkedInRulesPassBuildTimeProof() {
        val rules = parseEquivRules(Path.of("resources/recast/core/int-identities.lr"))
        val proven = CoreRuleProver.proveAll(rules)
        assertEquals(listOf(
            "int_add_zero", "int_sub_zero", "int_mul_one", "int_mul_two_shl_one", "uint_div_two_shr_one",
            "int_mul_pow2_shl", "uint_div_pow2_shr",
        ), proven.map { it.schema.id })
        assertTrue(proven.all { it.certificate != null })
    }

    @Test
    fun changedReplacementCannotReuseProof() {
        val rule = parseEquivRules(
            """
            equiv bad {
                match add(?x, 0)
                where integer(?x)
                replace 0
                proof int_add_zero
            }
            """.trimIndent(),
            "bad.lr",
        ).single()
        val error = assertFailsWith<IllegalArgumentException> { CoreRuleProver.prove(rule) }
        assertTrue("replace" in error.message!!)
    }

    @Test
    fun strengthReductionProofChecksConstantRelation() {
        val rule = parseEquivRules(
            """
            equiv bad_shift {
                match mul(?x, 2)
                where integer(?x)
                replace shl(?x, 2)
                proof int_mul_two_shl_one
            }
            """.trimIndent(),
            "bad.lr",
        ).single()
        val error = assertFailsWith<IllegalArgumentException> { CoreRuleProver.prove(rule) }
        assertTrue("replace" in error.message!!)
    }

    @Test
    fun unsignedDivisionProofRejectsSignedGuard() {
        val rule = parseEquivRules(
            """
            equiv bad_div {
                match div(?x, 2)
                where integer(?x)
                replace shr(?x, 1)
                proof uint_div_two_shr_one
            }
            """.trimIndent(),
            "bad.lr",
        ).single()
        val error = assertFailsWith<IllegalArgumentException> { CoreRuleProver.prove(rule) }
        assertTrue("where" in error.message!!)
    }

    @Test
    fun changedMatchOrGuardCannotReuseProof() {
        for ((body, fragment) in listOf(
            "match add(?x, 1)" to "match",
            "where float(?x)" to "where",
        )) {
            val rule = parseEquivRules(
                """
                equiv bad {
                    ${if (body.startsWith("match")) body else "match add(?x, 0)"}
                    ${if (body.startsWith("where")) body else "where integer(?x)"}
                    replace ?x
                    proof int_add_zero
                }
                """.trimIndent(),
                "bad.lr",
            ).single()
            val error = assertFailsWith<IllegalArgumentException> { CoreRuleProver.prove(rule) }
            assertTrue(fragment in error.message!!)
        }
    }

    @Test
    fun valueOnlyIdentityCannotAuthorizeArbitraryExpressionElimination() {
        val rule = parseEquivRules(
            """
            equiv bad {
                match mul(?x, 0)
                where integer(?x)
                replace 0
                proof int_mul_zero
            }
            """.trimIndent(),
            "bad.lr",
        ).single()
        val error = assertFailsWith<IllegalArgumentException> { CoreRuleProver.prove(rule) }
        assertTrue("未知证明 schema" in error.message!!)
    }

    @Test
    fun malformedRuleFailsInsteadOfBeingRecovered() {
        for (text in listOf(
            "equiv broken { match add(?x, 0) }",
            "equiv broken { match add(?x, 0) where integer(?x) replace ?x proof int_add_zero } trailing",
        )) {
            assertFailsWith<IllegalArgumentException> { parseEquivRules(text, "broken.lr") }
        }
    }

    @Test
    fun duplicateRuleNamesAreRejected() {
        val rule = parseEquivRules(Path.of("resources/recast/core/int-identities.lr")).first()
        val error = assertFailsWith<IllegalArgumentException> { CoreRuleProver.proveAll(listOf(rule, rule)) }
        assertTrue("重复的规则名" in error.message!!)
    }

    @Test
    fun verifiedRegistryRoundTripKeepsOnlyNamesAndSchemas() {
        val dir = TempDirs.create("recast-registry-")
        try {
            val output = dir.resolve("rules.bin")
            val proven = CoreRuleProver.proveAll(parseEquivRules(Path.of("resources/recast/core/int-identities.lr")))
            VerifiedRuleRegistry.write(proven, output)
            val restored = VerifiedRuleRegistry.read(output.toFile().inputStream())
            assertEquals(proven.map { it.name to it.schema }, restored.map { it.name to it.schema })
            assertTrue(restored.all { it.source == VerifiedRuleRegistry.RESOURCE_PATH })
            assertTrue(restored.all { it.certificate == null })

            val empty = output.readBytes().also { bytes -> for (index in 4..7) bytes[index] = 0 }
            assertFailsWith<IllegalArgumentException> { VerifiedRuleRegistry.read(empty.inputStream()) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun registryWriterRejectsEmptyAndDuplicateRules() {
        val dir = TempDirs.create("recast-registry-invalid-")
        try {
            val output = dir.resolve("rules.bin")
            assertFailsWith<IllegalArgumentException> { VerifiedRuleRegistry.write(emptyList(), output) }
            val rule = CoreRuleProver.proveAll(parseEquivRules(Path.of("resources/recast/core/int-identities.lr"))).first()
            assertFailsWith<IllegalArgumentException> { VerifiedRuleRegistry.write(listOf(rule, rule), output) }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
