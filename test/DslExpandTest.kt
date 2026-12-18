package lumos

import lumos.ast.StructDecl
import lumos.dsl.DslContext
import lumos.dsl.DslExpansion
import lumos.dsl.DslProcessor
import lumos.dsl.DslRegistry
import lumos.dsl.DslWord
import lumos.standard.parse.Parse
import lumos.shared.diag.Category
import lumos.shared.diag.Diagnostic
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Severity
import lumos.shared.fs.TempDirs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * DSL 展开层：处理器接口与内嵌的 `regmap` 处理器。编译器把正文交给处理器，处理器返回语法树——
 * 替换表达式位置的那棵，以及插入别处的（所在顶层声明之前的定义、所在语句之前的语句）。
 */
class DslExpandTest : LumosTest() {

    // ---------- regmap:表达式位 + 定义 ----------

    @Test
    fun regmapBuildsAValueAndItsTypes() = this run """
    act main -> i32 {
        val USART = regmap```
            SR  0x00  rw
            # 注释行只是排版
            CR  4     w
        ```
        print(USART.SR.addr)
        print(USART.SR.writable)
        print(USART.CR.readable)
        return 0
    }
    """ expect "0\n1\n0\n"

    @Test
    fun regmapAtTopLevelInsertsTypesBeforeTheConstant() {
        val src = "val USART = regmap```\n    SR  0  rw\n    BRR 0x1C  rw\n```\n" +
            "act main -> i32 {\n    print(USART.BRR.addr)\n    return 0\n}\n"
        this run src expect "28\n"
        val program = Parse.parse(src, "t.lm", DiagnosticBag(), lenient = true)
        // 共享的 RegmapReg 与这个词专属的 Regmap_1 插在包含它的顶层声明之前。
        assertEquals(
            listOf("RegmapReg", "Regmap_1", "DefConstDecl", "FunDecl"),
            program.decls.map { (it as? StructDecl)?.name ?: it::class.simpleName },
        )
    }

    @Test
    fun sharedTypeIsGeneratedOncePerFile() {
        val src = "fun f() -> u32 {\n    val A = regmap```\n    X 0 rw\n```\n    return A.X.addr\n}\n" +
            "val B = regmap```\n    Y 2 r\n```\n" +
            "act main -> i32 {\n    print(f())\n    print(B.Y.readable)\n    return 0\n}\n"
        this run src expect "0\n1\n"
        val program = Parse.parse(src, "t.lm", DiagnosticBag(), lenient = true)
        // once:RegmapReg 只在第一个词处生成一次;fresh:两个词各有一个专属类型,分别插在各自声明的上一行。
        assertEquals(
            listOf("RegmapReg" to 3, "Regmap_1" to 2, "Regmap_2" to 7),
            program.decls.filterIsInstance<StructDecl>().map { it.name to it.span.line },
        )
    }

    @Test
    fun bodyErrorsPointBackIntoTheBody() {
        val result: Result = this run "act main -> i32 {\n    val USART = regmap```\n        SR  0x00  rw\n        DR  4  q\n    ```\n    return 0\n}\n"
        val errors = errorsOf(result)
        // 处理器报一条,Check 对放弃展开的词不重复报。
        assertEquals(1, errors.size, errors.toString())
        assertEquals("4:15", "${errors.single().span.line}:${errors.single().span.left}")
        assertEquals(Category.Syntax, errors.single().category)
        assertTrue(errors.single().message.contains("访问 `q` 应为 r、w 或 rw"), errors.toString())
    }

    @Test
    fun emptyAndDuplicateBlocksAreNamed() {
        val empty = errorsOf(this run "act main -> i32 {\n    val U = regmap```\n    ```\n    return 0\n}\n")
        assertEquals(listOf("3:0" to "寄存器块为空"), empty.map { "${it.span.line}:${it.span.left}" to it.message.substringAfter("：") })
        val dup = errorsOf(this run "act main -> i32 {\n    val U = regmap```\n    SR 0 r\n    SR 1 r\n    ```\n    return 0\n}\n")
        assertEquals(listOf("4:4" to "寄存器 `SR` 重复"), dup.map { "${it.span.line}:${it.span.left}" to it.message.substringAfter("：") })
    }

    @Test
    fun generatedCodeDiagnosticsLandOnTheMatchingBodyLine() {
        // 偏移超出 u32:错误出在处理器生成的字面量上,位置应落在正文的那一行(第 3 行)。
        val errors = errorsOf(this run "act main -> i32 {\n    val U = regmap```\n    SR 0x1FFFFFFFFF rw\n    ```\n    return 0\n}\n")
        assertTrue(errors.isNotEmpty())
        assertTrue(errors.all { it.span.line == 3 }, errors.toString())
    }

    @Test
    fun definitionsBelongToTheFileOfTheWord() {
        val dir = TempDirs.create("dsl-")
        try {
            // 依赖文件里的词:生成的类型归属依赖文件,随它的 pub 面被主文件使用。
            dir.resolve("lib.lm").toFile().writeText("pub val USART = regmap```\n    SR 0 rw\n    DR 4 w\n```\n")
            val main = dir.resolve("main.lm")
            main.toFile().writeText("use \"lib.lm.*\"\nact main -> i32 {\n    print(USART.DR.addr)\n    return 0\n}\n")
            assertEquals("4\n", runProgram(main.toFile().readText(), main.toString()))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // ---------- 接口的其余能力(只在测试里登记的处理器) ----------

    @Test
    fun statementsAreInsertedBeforeTheEnclosingStatement() {
        this run "act main -> i32 {\n    val x = counter`t`\n    print(x)\n    return 0\n}\n" expect "42\n"
        // 嵌套块里的词:语句插在它所在的内层块里、那条语句之前。
        this run """
        act main -> i32 {
            var x = 0
            if true {
                x = counter`t`
            }
            print(x)
            return 0
        }
        """ expect "42\n"
    }

    @Test
    fun processorOutputThatDoesNotParseIsNamed() {
        val errors = errorsOf(this run "act main -> i32 {\n    val x = broken`x`\n    return 0\n}\n")
        assertEquals(1, errors.size, errors.toString())
        assertEquals(Category.Unimplemented, errors.single().category)
        assertTrue(errors.single().message.contains("DSL 处理器 `broken` 产出的代码无法解析"), errors.toString())
    }

    @Test
    fun processorCrashAndSilentGiveUpAreNamed() {
        val crash = errorsOf(this run "act main -> i32 {\n    val x = crash`x`\n    return 0\n}\n")
        assertEquals(1, crash.size, crash.toString())
        assertTrue(crash.single().message.contains("DSL 处理器 `crash` 失败: IllegalStateException: boom"), crash.toString())
        val silent = errorsOf(this run "act main -> i32 {\n    val x = silent`x`\n    return 0\n}\n")
        assertEquals(listOf("DSL 词 `silent` 未能展开"), silent.map { it.message })
    }

    @Test
    fun statementsCannotBeInsertedOutsideAnyStatement() {
        val errors = errorsOf(this run "val X = decl`x`\nact main -> i32 { return 0 }\n")
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors.single().message.contains("DSL 词 `decl` 在这个位置不能插入语句"), errors.toString())
    }

    @Test
    fun runawayExpansionIsBounded() {
        val errors = errorsOf(this run "act main -> i32 {\n    val x = loop`x`\n    return 0\n}\n")
        assertEquals(1, errors.size, errors.toString())
        assertTrue(errors.single().message.contains("展开嵌套过深"), errors.toString())
    }

    @Test
    fun fragmentsMustBeExactlyOneExpression() {
        val notExpr = errorsOf(this run "act main -> i32 {\n    val x = notexpr`x`\n    return 0\n}\n")
        assertTrue(notExpr.single().message.contains("片段必须是表达式"), notExpr.toString())
        val trailing = errorsOf(this run "act main -> i32 {\n    val x = trailing`x`\n    return 0\n}\n")
        assertTrue(trailing.single().message.contains("意外的 `2`"), trailing.toString())
    }

    @Test
    fun testCaseCount() = assertTestCaseCount(14)

    private fun errorsOf(result: Result): List<Diagnostic> {
        assertTrue(result is Result.Compile, result.msg)
        return result.exception.diagnostics.filter { it.severity == Severity.Error }
    }

    private val testProcessors = listOf(CounterDsl, BrokenDsl, CrashDsl, SilentDsl, DeclOnlyDsl, LoopDsl, NotExprDsl, TrailingDsl)

    @BeforeTest
    fun register() {
        testProcessors.forEach(DslRegistry::register)
    }

    @AfterTest
    fun unregister() {
        testProcessors.forEach(DslRegistry::unregister)
    }
}

/** 所在语句之前插入一条局部绑定，表达式位引用它。 */
private object CounterDsl : DslProcessor {
    override val names = setOf("counter")
    override fun expand(word: DslWord, ctx: DslContext) = DslExpansion(
        statements = ctx.statements("val ${word.value}__base = 41"),
        expr = ctx.expr("${word.value}__base + 1"),
    )
}

/** 产出无法解析的代码。 */
private object BrokenDsl : DslProcessor {
    override val names = setOf("broken")
    override fun expand(word: DslWord, ctx: DslContext) = DslExpansion(ctx.expr("1 +"))
}

/** 处理器自己崩溃。 */
private object CrashDsl : DslProcessor {
    override val names = setOf("crash")
    override fun expand(word: DslWord, ctx: DslContext): DslExpansion = throw IllegalStateException("boom")
}

/** 一条诊断都不报就放弃。 */
private object SilentDsl : DslProcessor {
    override val names = setOf("silent")
    override fun expand(word: DslWord, ctx: DslContext): DslExpansion = ctx.giveUp()
}

/** 顶层常量位(不在任何语句里)却要插入语句。 */
private object DeclOnlyDsl : DslProcessor {
    override val names = setOf("decl")
    override fun expand(word: DslWord, ctx: DslContext) = DslExpansion(ctx.expr("0"), statements = ctx.statements("val q = 1"))
}

/** 产出的代码里又是自己的 DSL 词。 */
private object LoopDsl : DslProcessor {
    override val names = setOf("loop")
    override fun expand(word: DslWord, ctx: DslContext) = DslExpansion(ctx.expr("loop`x`"))
}

private object NotExprDsl : DslProcessor {
    override val names = setOf("notexpr")
    override fun expand(word: DslWord, ctx: DslContext) = DslExpansion(ctx.expr("val a = 1"))
}

private object TrailingDsl : DslProcessor {
    override val names = setOf("trailing")
    override fun expand(word: DslWord, ctx: DslContext) = DslExpansion(ctx.expr("1 2"))
}
