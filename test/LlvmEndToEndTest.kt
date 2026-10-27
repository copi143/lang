package lang

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assumptions.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals

class LlvmEndToEndTest {
    private val exampleOutputs = mapOf(
        "caesar.lang" to "uryyb\nB\n",
        "chars.lang" to "A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n",
        "cow.lang" to "1\n10\n",
        "infix.lang" to "11\n14\n7\n5\n3\n2\n-1\n-1\n7\n",
        "list.lang" to "3\n10\n20\n30\n3\n4\n40\n",
        "mut.lang" to "10\n10\n",
        "pal.lang" to "1\n0\n1\n1\n0\n",
        "rich.lang" to "45\n55\n7\n0\n1\n",
        "rpn.lang" to "14\n18\n5\n6\n-1\n-1\n-1\n7\n",
        "search.lang" to "3\n0\n4\n-1\n",
        "sieve.lang" to "2\n3\n5\n7\n11\n13\n17\n19\n",
        "sort.lang" to "1\n1\n3\n4\n5\n",
        "stack.lang" to "3\n2\n1\n1\n",
        "vm.lang" to "14\n7\n-1\n-1\n",
        "walk.lang" to "10\n20\n30\n60\na\nb\n",
    )

    @Test
    fun examplesMatchExpectedOutputs() {
        val files = Files.list(Path.of("examples")).use {
            it.filter { p -> p.toString().endsWith(".lang") }.toList()
        }
        check(files.isNotEmpty())
        assertEquals(exampleOutputs.keys, files.map { it.fileName.toString() }.toSet())
        for (file in files.sorted()) {
            val expected = exampleOutputs.getValue(file.fileName.toString())
            assertEquals(expected, LlvmTestSupport.run(file.toFile().readText(), file.toString()), "example ${file.fileName}")
        }
    }

    @Test
    fun cBackendDiffMatchesExamplesWhenEnabled() {
        assumeTrue(
            System.getProperty("lang.cDiff") == "1",
            "C 后端已降级为实验性对照；设置 -Dlang.cDiff=1 显式启用差分测试",
        )
        val files = Files.list(Path.of("examples")).use {
            it.filter { p -> p.toString().endsWith(".lang") }.toList()
        }
        for (file in files.sorted()) {
            val src = file.toFile().readText()
            assertEquals(
                LlvmTestSupport.runC(src, file.toString()),
                LlvmTestSupport.run(src, file.toString()),
                "example ${file.fileName}",
            )
        }
    }

    @Test
    fun printsAndReturns() {
        assertEquals(
            "1\n",
            LlvmTestSupport.run(
                """
                act main() -> i32 {
                    print(1)
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }
}
