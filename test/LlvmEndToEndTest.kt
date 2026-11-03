package lumos

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class LlvmEndToEndTest {
    private val exampleOutputs = mapOf(
        "caesar.lm" to "uryyb\nB\n",
        "chars.lm" to "A\nz\n65\n122\n1\n1\n中\n0\n中\n1\n3\n20013\n",
        "cow.lm" to "1\n10\n",
        "infix.lm" to "11\n14\n7\n5\n3\n2\n-1\n-1\n7\n",
        "list.lm" to "3\n10\n20\n30\n3\n4\n40\n",
        "mut.lm" to "10\n10\n",
        "pal.lm" to "1\n0\n1\n1\n0\n",
        "rich.lm" to "45\n55\n7\n0\n1\n",
        "rpn.lm" to "14\n18\n5\n6\n-1\n-1\n-1\n7\n",
        "search.lm" to "3\n0\n4\n-1\n",
        "sieve.lm" to "2\n3\n5\n7\n11\n13\n17\n19\n",
        "sort.lm" to "1\n1\n3\n4\n5\n",
        "stack.lm" to "3\n2\n1\n1\n",
        "stats.lm" to "2.5\n1\na\nc\n",
        "status.lm" to "OK\n200\n404\nNot Found\nError\n1\n",
        "vm.lm" to "14\n7\n-1\n-1\n",
        "walk.lm" to "10\n20\n30\n60\na\nb\n",
    )

    @Test
    fun examplesMatchExpectedOutputs() {
        val files = Files.list(Path.of("examples")).use {
            it.filter { p -> p.toString().endsWith(".lm") }.toList()
        }
        check(files.isNotEmpty())
        assertEquals(exampleOutputs.keys, files.map { it.fileName.toString() }.toSet())
        for (file in files.sorted()) {
            val expected = exampleOutputs.getValue(file.fileName.toString())
            assertEquals(
                expected,
                LlvmTestSupport.run(file.toFile().readText(), file.toString()),
                "example ${file.fileName}"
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
