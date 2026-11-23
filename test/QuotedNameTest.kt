package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import lumos.entry.lsp.SemanticHighlight
import lumos.entry.lsp.SymbolQuery

/**
 * 引号名字(`$"..."`,词法见 LumosLexer.g4 QNAME):内容即名字本身,解引后与同名
 * NAME 完全等价(`$"bool"` ≡ bool,声明/引用可混写);内容为任意字符(Unicode/
 * 空格/运算符/关键字文本),转义仅 `\"` 与 `\\`;保留边界 `$` `.` NUL 由解析层
 * 点名(QuotedNameCheck);ffi 函数名限 C 标识符域(直译 C 符号)。
 */
class QuotedNameTest : LumosTest() {

    /** 源码书写辅助:q("bool") → `$"bool"`;参数即名字内容,内部按引号名规则
     *  转义(\ 与 "),所以 q("a\"b") 生成名字为 a"b 的合法源码。 */
    private fun q(content: String) =
        "${'$'}\"" + content.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

    // ----- 等价性 -----

    @Test
    fun quotedSoftKeywordIsSameName() {
        // bool 是软关键字(NAME 承载):$"bool" 与 bool 是同一个类型名。
        runs(
            """
            fun neg(x: ${q("bool")}) -> bool = !x
            act main -> i32 {
                val b: ${q("bool")} = true
                print(if neg(b) { 1 } else { 0 })
                val c: bool = false
                print(if neg(c) { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "0\n1\n",
        )
    }

    @Test
    fun quotedAndBareSpellingsAreTheSameSymbol() {
        // 声明裸写、引用引号(与反过来)指向同一个符号。
        runs(
            """
            fun add(a: i32, b: i32) -> i32 = a + b
            act main -> i32 {
                val x = 1
                val ${q("y")} = 2
                print(${q("add")}(${q("x")}, y))
                return 0
            }
            """.trimIndent(),
            "3\n",
        )
    }

    @Test
    fun quotedBuiltinRootPath() {
        // %% 路径段同样是名字:引号写法直达内建根。
        runs(
            """
            fun id(x: %%${q("types")}.${q("num")}.${q("i32")}) -> i32 = x
            act main -> i32 {
                print(id(9))
                return 0
            }
            """.trimIndent(),
            "9\n",
        )
    }

    // ----- 任意字符 -----

    @Test
    fun arbitraryCharactersInNames() {
        runs(
            """
            fun ${q("加法")}(a: i32, b: i32) -> i32 = a + b
            fun ${q("hello world")}() -> i32 = 41
            act main -> i32 {
                print(${q("加法")}(${q("hello world")}(), 1))
                return 0
            }
            """.trimIndent(),
            "42\n",
        )
    }

    @Test
    fun hardKeywordAsName() {
        // 硬关键字经引号可作名字($"if" 是名字 if,与 if 关键字 token 无关)。
        runs(
            """
            act main -> i32 {
                val ${q("if")} = 40
                print(${q("if")} + 2)
                return 0
            }
            """.trimIndent(),
            "42\n",
        )
    }

    @Test
    fun escapesInQuotedNames() {
        // \" 与 \\ 是仅有的转义;内容分别是 a"b 与 a\b。
        runs(
            """
            act main -> i32 {
                val ${q("a\"b")} = 7
                val ${q("a\\b")} = 8
                print(${q("a\"b")} + ${q("a\\b")})
                return 0
            }
            """.trimIndent(),
            "15\n",
        )
    }

    @Test
    fun quotedStructAndFieldNames() {
        runs(
            """
            struct ${q("点 2D")} {
                ${q("x 坐标")}: i32
            }
            act main -> i32 {
                val p = ${q("点 2D")}#{ ${q("x 坐标")}: 3 }
                print(p.${q("x 坐标")})
                return 0
            }
            """.trimIndent(),
            "3\n",
        )
    }

    @Test
    fun quotedVariantAndMatch() {
        runs(
            """
            variant ${q("形 状")} {
                ${q("圆 形")}(i32),
                ${q("方 形")},
            }
            fun area(s: ${q("形 状")}) -> i32 {
                return match s {
                    ${q("圆 形")}(r) => r * r
                    ${q("方 形")} => 0
                }
            }
            act main -> i32 {
                print(area(${q("圆 形")}(4)))
                return 0
            }
            """.trimIndent(),
            "16\n",
        )
    }

    @Test
    fun quotedLoopLabels() {
        runs(
            """
            act main -> i32 {
                ${q("外 层")}@for i in 0..10 {
                    if i == 3 { break@${q("外 层")} }
                }
                print("done")
                return 0
            }
            """.trimIndent(),
            "done\n",
        )
    }

    @Test
    fun quotedLambdaParamAndConstAndDef() {
        runs(
            """
            val ${q("π 近似")}: i32 = 314
            def ${q("三倍")}(n: i32) -> i32 = n * 3
            act main -> i32 {
                val f = { ${q("λ x")}: i32 -> ${q("λ x")} + 1 }
                print(f(41))
                print(${q("三倍")}(7))
                print(${q("π 近似")} / 100)
                return 0
            }
            """.trimIndent(),
            "42\n21\n3\n",
        )
    }

    @Test
    fun quotedMainIsEntry() {
        // $"main" 就是 main:C 包装照常识别入口。
        runs("act ${q("main")} -> i32 { print(7); return 0 }", "7\n")
    }

    // ----- 多文件 -----

    @Test
    fun quotedNameAcrossFiles() {
        // 被导入文件的引号成员名:装载期照常前缀化(mN$ 判定按点分段,引号名的
        // 任意字符不影响其单段性),别名限定访问与定义文件内互引都工作。
        val dir = java.nio.file.Files.createTempDirectory("lumos-qn")
        dir.resolve("util.lm").toFile().writeText(
            """
            pub fun ${q("工具 函数")}(x: i32) -> i32 = x * 2
            pub fun helper(x: i32) -> i32 = ${q("工具 函数")}(x) + 1
            """.trimIndent(),
        )
        val main = dir.resolve("main.lm")
        main.toFile().writeText(
            """
            use util = "util.lm"
            act main -> i32 {
                print(util.${q("工具 函数")}(21))
                print(util.helper(10))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("42\n21\n", runProgram(main.toFile()))
    }

    @Test
    fun quotedNameViaGlobImport() {
        // 通配导入面同样由导出面承载:引号名经 use "util.lm.*" 可见。
        val dir = java.nio.file.Files.createTempDirectory("lumos-qn")
        dir.resolve("util.lm").toFile().writeText(
            "pub fun ${q("工具 函数")}(x: i32) -> i32 = x * 2\n",
        )
        val main = dir.resolve("main.lm")
        main.toFile().writeText(
            """
            use "util.lm.*"
            act main -> i32 {
                print(${q("工具 函数")}(21))
                return 0
            }
            """.trimIndent(),
        )
        assertEquals("42\n", runProgram(main.toFile()))
    }

    // ----- 修饰键不撞车 -----

    @Test
    fun quotedNamesDoNotCollideWithMangledKeys() {
        // struct 名撞元组显示形 (i32, bool):修饰键走长度前缀原始名(mangleTypeKey),
        // 两个 Box 实例必须是不同的具体 struct。
        runs(
            """
            struct ${q("(i32, bool)")} {
                x: i32
            }
            struct Box[T] {
                item: T
            }
            act main -> i32 {
                val a = Box[(i32, bool)]#{ item: (1, true) }
                val b = Box[${q("(i32, bool)")}]#{ item: ${q("(i32, bool)")}#{ x: 2 } }
                val (m, n) = a.item
                print(m)
                print(if n { 1 } else { 0 })
                print(b.item.x)
                return 0
            }
            """.trimIndent(),
            "1\n1\n2\n",
        )
    }

    @Test
    fun nestedTuplesStillWork() {
        // 元组修饰名换成注入性编码后,嵌套元组照常(回归:旧键是可读显示形)。
        runs(
            """
            act main -> i32 {
                val t = ((1, true), 2)
                val (ab, c) = t
                val (a, b) = ab
                print(a)
                print(if b { 1 } else { 0 })
                print(c)
                return 0
            }
            """.trimIndent(),
            "1\n1\n2\n",
        )
    }

    // ----- 保留边界 -----

    @Test
    fun dollarSignIsReserved() {
        assertDiagnostic("act main -> i32 { val ${q("a${'$'}b")} = 1\n return 0 }", "保留字符")
    }

    @Test
    fun dotIsReserved() {
        assertDiagnostic("act main -> i32 { val ${q("a.b")} = 1\n return 0 }", "限定路径分隔符")
    }

    @Test
    fun unterminatedQuotedNameGetsFriendlyError() {
        assertDiagnostic("act main -> i32 { val ${'$'}\"abc = 1\n return 0 }", "引号名字写作")
    }

    @Test
    fun ffiNameMustBeCIdentifier() {
        assertDiagnostic("ffi fun ${q("not c")}(x: i32)", "C 标识符")
    }

    // ----- LSP -----

    private data class Tok(val line: Int, val char: Int, val len: Int, val type: String, val mods: Int)

    private fun decode(data: List<Int>): List<Tok> {
        val out = mutableListOf<Tok>()
        var line = 0
        var char = 0
        var i = 0
        while (i < data.size) {
            line += data[i]
            char = if (data[i] == 0) char + data[i + 1] else data[i + 1]
            out += Tok(line, char, data[i + 2], SemanticHighlight.tokenTypes[data[i + 3]], data[i + 4])
            i += 5
        }
        return out
    }

    @Test
    fun highlightCoversWholeQuotedToken() {
        val src = "act main -> i32 {\n    val ${q("my var")} = 1\n    return 0\n}"
        // 声明位:val 前驱规则,着色区间是整个 $"my var"(9 码元),不是解引后的 6。
        val hit = decode(SemanticHighlight.compute(src, "test.lm")).firstOrNull { it.line == 1 && it.char == 8 }
        assertEquals(Tok(1, 8, 9, "variable", 1), hit)
    }

    @Test
    fun hoverInsideQuotedName() {
        val src = "act main -> i32 {\n    val ${q("my var")}: i32 = 1\n    print(${q("my var")})\n    return 0\n}"
        // 引用位:光标落在引号名内部任一位置都命中整个名字。
        val h = SymbolQuery.hover(src, "t.lm", 2, 12)
        assertNotNull(h)
        assertTrue(h.contains("my var"), h)
    }
}
