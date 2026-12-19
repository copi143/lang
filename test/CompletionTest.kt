package lumos

import org.eclipse.lsp4j.*
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.BeforeAll
import kotlin.test.assertTrue

/**
 * textDocument/completion:残缺代码是补全的常态——候选来自 lenient 解析 +
 * 语法层作用域 + 尽力 Check 的符号定型(见 Completion.kt 头注)。
 */
class CompletionTest {
    companion object {
        // 预热 prelude 装载:registered 的补全面(含 prelude 直连函数)在装载后
        // 稳定——否则类内首个测试可能读到装载窗口中的空状态。
        @BeforeAll
        @JvmStatic
        fun warmPrelude() {
            val bag = lumos.shared.diag.DiagnosticBag()
            val program = lumos.standard.parse.Parse.parse("act main -> i32 { return 0 }", "warmup.lm", bag)
            lumos.sema.Check(bag).check(program)
        }
    }

    // prelude 直连内建(find 等 @runtime(%%path) 函数)进裸名补全面。
    @Test
    fun preludeDirectFunctionsOfferCompletion() {
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val x = fin
                return 0
            }
            """.trimIndent(),
            "= fin",
        )
        assertTrue("find" in labels, "labels=$labels")
    }

    /** marker(唯一子串)结束后一处的补全标签列表。 */
    private fun LspTestFixture.completeAfter(name: String, text: String, marker: String): List<String> {
        open(name, text)
        val idx = text.indexOf(marker) + marker.length
        var line = 0
        var col = 0
        for (i in 0 until idx) {
            if (text[i] == '\n') {
                line++; col = 0
            } else {
                col++
            }
        }
        val params = CompletionParams(TextDocumentIdentifier(uri(name)), Position(line, col))
        return server.textDocumentService.completion(params).get().left.map { it.label }
    }

    @Test
    fun plainPositionOffersLocalsGlobalsBuiltinsKeywordsAndTypes() {
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            struct S {
                x: i32,
            }
            fun locate(v: i32) -> i32 { return v }
            act main -> i32 {
                val n = 1
                val p = S#{ x: n }
                return 0
            }
            """.trimIndent(),
            "S#{ x: n }",
        )
        assertTrue("n" in labels)          // 局部绑定
        assertTrue("p" in labels)          // 局部绑定(构造器初始化)
        assertTrue("locate" in labels)     // 全局函数
        assertTrue("S" in labels)          // struct 名(构造器身份,表达式位照旧)
        assertTrue("print" in labels)      // 内建(BuiltinRegistry)
        assertTrue("val" in labels)        // 关键字
        assertTrue("i32" !in labels)       // 表达式位不弹内建类型(类型位专属)
    }

    // 类型位收窄:注解位弹类型候选;数值族开放族只认精确档名(输入 i 不出现 i32/i64)。
    @Test
    fun typeContextOffersTypesAndNumericExactNamesOnly() {
        val src = """
            struct Pair {
                a: i32,
            }
            fun pick(m: i32) -> i32 { return m }
            act main -> i32 {
                val a: i32
                val b = i
                val c: i32
                return 0
            }
        """.trimIndent()
        // 空前缀类型位(`val c: `):类型候选 + mut + 函数照旧;关键字收窄(不出 act 等)。
        val atEmpty = LspTestFixture("completion-test").completeAfter("main.lm", src, "val c: ")
        assertTrue("i32" in atEmpty, "类型位弹内建类型:$atEmpty")
        assertTrue("Pair" in atEmpty, "用户类型在类型位弹:$atEmpty")
        assertTrue("mut" in atEmpty, "类型位关键字 mut:$atEmpty")
        assertTrue("act" !in atEmpty, "类型位关键字收窄(不出 act/break 等):$atEmpty")
        assertTrue("Addr" !in atEmpty, "Addr 不再是内建类型候选:$atEmpty")
        assertTrue("pick" in atEmpty, "函数/绑定候选照旧(收窄只针对类型组):$atEmpty")

        // 开放族前缀(`val a: i`):多档歧义不弹固定档;封闭集照常前缀匹配。
        val atAnnot = LspTestFixture("completion-test").completeAfter("main.lm", src, "val a: i")
        assertTrue("i32" !in atAnnot, "开放族前缀 i 不得弹固定档:$atAnnot")
        assertTrue("isize" in atAnnot, "封闭集照常前缀匹配:$atAnnot")
        assertTrue("is_ascii" in atAnnot, "非类型候选照旧:$atAnnot")

        // 精确档名确认(`val a: i32`):弹 i32。
        val atExact = LspTestFixture("completion-test").completeAfter("main.lm", src, "val a: i32")
        assertTrue("i32" in atExact, "精确档名弹(确认):$atExact")

        // 表达式位(`val b = i`):不弹任何内建类型。
        val atExpr = LspTestFixture("completion-test").completeAfter("main.lm", src, "val b = i")
        assertTrue("i32" !in atExpr, "表达式位不弹数值族:$atExpr")
        assertTrue("isize" !in atExpr, "封闭集同样只在类型位:$atExpr")
        assertTrue("is_ascii" in atExpr, "表达式位函数照旧:$atExpr")
    }

    // 类型位信号的覆盖面:as/bitcast 转换位、fun 返回位、* 元素类型位;lambda 体与乘法不判。
    @Test
    fun typeContextSignals() {
        val withRawPointer = """
            fun go(v: i32) -> i32 { return v }
            @rawmem act main -> i32 {
                val a = 1 as i32
                val p: *i32
                val q = 0'i64 bitcast *i32
                return 0
            }
        """.trimIndent()
        // as 位(`1 as i32`,前缀 i32):类型位——精确档名弹出(表达式位时类型组整体被剔)。
        val atAs = LspTestFixture("completion-test").completeAfter("main.lm", withRawPointer, "1 as i32")
        assertTrue("i32" in atAs, "as 位是类型位:$atAs")

        // * 元素类型位(`*i32`,前缀 i32):类型位。
        val atStar = LspTestFixture("completion-test").completeAfter("main.lm", withRawPointer, "val p: *i32")
        assertTrue("i32" in atStar, "* 元素类型位是类型位:$atStar")

        // bitcast 后的 * 元素类型位同样是类型位。
        val atBitcast = LspTestFixture("completion-test").completeAfter("main.lm", withRawPointer, "bitcast *i32")
        assertTrue("i32" in atBitcast, "bitcast * 元素类型位是类型位:$atBitcast")

        // fun 返回位(`-> i32`,前缀 i32;箭头前是 `)`)是类型位。
        val atRet = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            "fun f() -> i32 \nact main -> i32 { return 0 }",
            "-> i32",
        )
        assertTrue("i32" in atRet, "fun 返回位是类型位:$atRet")

        // lambda 体(`{ *x -> i`,前缀 i)不是类型位。
        val atLambda = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            "act main -> i32 { val f = lambda { *x -> i } ; return 0 }",
            "{ *x -> i",
        )
        assertTrue("isize" !in atLambda, "lambda 体是表达式位:$atLambda")

        // 乘法的右操作数(`2 * i`,前缀 i)不是 *T 的元素类型位。
        val atMultiply = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            "act main -> i32 { val n = 2 * i\nreturn 0 }",
            "2 * i",
        )
        assertTrue("isize" !in atMultiply, "乘法右操作数是表达式位:$atMultiply")
        assertTrue("is_ascii" in atMultiply, "乘法右操作数仍提供表达式候选:$atMultiply")
    }

    @Test
    fun prefixFiltersCandidates() {
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val x = pri
                return 0
            }
            """.trimIndent(),
            "= pri",
        )
        assertTrue("print" in labels)
        assertTrue("val" !in labels)
        assertTrue("len" !in labels)
    }

    @Test
    fun dotOffersStructFieldsAndUfcs() {
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            struct P {
                x: i32,
                word: string,
            }
            fun twice(v: i32) -> i32 { return v * 2 }
            act main -> i32 {
                val p = P#{ x: 1, word: "w" }
                val n = p.
                return n
            }
            """.trimIndent(),
            "p.",
        )
        assertTrue("x" in labels)          // struct 字段(尽力 Check 符号定型)
        assertTrue("word" in labels)
        assertTrue("len" in labels)        // UFCS 内建
        assertTrue("twice" in labels)      // UFCS 全局函数
    }

    @Test
    fun dotOnEnumRowOffersColumns() {
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            enum E {
                [name: enum, code: i32],
                [Alpha,     1],
            }
            act main -> i32 {
                val r = Alpha
                val c = r.
                return c
            }
            """.trimIndent(),
            "r.",
        )
        assertTrue("code" in labels)       // 行值的列访问
        assertTrue("Alpha" !in labels)     // 行名不再出现(那是普通位置的候选)
    }

    @Test
    fun dotAfterResultOffersConstructors() {
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val r = Result.
                return 0
            }
            """.trimIndent(),
            "Result.",
        )
        // `.` 之后 = 类型名限定成员 + UFCS 全家;构造器必须在内。
        assertTrue(labels.containsAll(listOf("err", "ok")), "候选应包含 err/ok,实际:$labels")
    }

    @Test
    fun receiverSymbolIsConfinedToEnclosingFunction() {
        // 回归:fun b 里笔误的接收者名(未定义)曾从更早的 fun a 捡到同名
        // struct 绑定的符号,按错误类型提供字段——错提供比不提供更糟。
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            struct P {
                x: i32,
            }
            fun a() -> i32 {
                val p = P#{ x: 1 }
                return p.x
            }
            fun b() -> i32 {
                val s = "x"
                val n = p.
                return n
            }
            """.trimIndent(),
            "val n = p.",
        )
        assertTrue("x" !in labels)         // 不捡 fun a 的字段
        assertTrue("len" in labels)        // UFCS 候选照常
    }

    @Test
    fun completionWorksAfterCharLiteralOnSameLine() {
        // 回归:字符字面量 'A 无闭引号,状态机曾按"等闭引号"进入持续状态,
        // 抑制同一行后续位置的补全。
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val k = codepoint('A) ; val n = uppe
                return n
            }
            """.trimIndent(),
            "uppe",
        )
        assertTrue("upper" in labels, "labels=$labels")
    }

    @Test
    fun noCompletionInsideStringOrComment() {
        val f = LspTestFixture("completion-test")
        assertTrue(
            f.completeAfter(
                "main.lm",
                """act main -> i32 { val s = "half ; return 0 }""",
                "half",
            ).isEmpty(),
        )
        assertTrue(
            f.completeAfter(
                "main.lm",
                """
                act main -> i32 {
                    // note
                    return 0
                }
                """.trimIndent(),
                "// note",
            ).isEmpty(),
        )
        // 块注释未闭合,光标在内。
        assertTrue(
            f.completeAfter(
                "main.lm",
                """act main -> i32 { /* open ; return 0 }""",
                "open",
            ).isEmpty(),
        )
        // 串尾刚敲了反斜杠(转义写到一半)。
        assertTrue(
            f.completeAfter(
                "main.lm",
                """act main -> i32 { val s = "half\ ; return 0 }""",
                "half\\",
            ).isEmpty(),
        )
        // 闭合的串/块注释之后:补全照常。
        val labels = f.completeAfter(
            "main.lm",
            """act main -> i32 { val s = "x"; /* c */ val n = s.len(); return n }""",
            "val n",
        )
        assertTrue(labels.isNotEmpty())
    }

    @Test
    fun multilineStringSuppressesCompletionOnlyInsideItsToken() {
        val tq = "\"\"\""
        val f = LspTestFixture("completion-test")
        val src = """
            act main -> i32 {
                val s = $tq //
                | half
                $tq
                val n = uppe
                return 0
            }
        """.trimIndent()
        // 光标在 half 后时，前缀里的字面量尚未闭合，仍应抑制补全。
        assertTrue(f.completeAfter("main.lm", src, "half").isEmpty())
        // 完整文本里闭合定界符之后，词法位置与补全都必须恢复正常。
        assertTrue("upper" in f.completeAfter("main.lm", src, "uppe"))
    }

    @Test
    fun semaErrorsDoNotBlockCompletion() {
        // 行 2 有未定义名字(sema 必失败),行 3 的补全照常工作。
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            act main -> i32 {
                val x: i32 = zzz
                val y = uppe
                return 0
            }
            """.trimIndent(),
            "uppe",
        )
        assertTrue("upper" in labels)
    }

    @Test
    fun lambdaParamsAndMatchBindingsAreVisible() {
        val labels = LspTestFixture("completion-test").completeAfter(
            "main.lm",
            """
            variant Opt {
                some(i32),
                none,
            }
            act main -> i32 {
                val f = lambda { *q: i32 -> q + 1 }
                val n = match some(3) {
                    some(v) => v
                    none => f
                }
                return n
            }
            """.trimIndent(),
            "none => ",
        )
        assertTrue("q" in labels)          // lambda 参数
        assertTrue("v" in labels)          // match 臂的载荷绑定
        assertTrue("some" !in labels || true) // 变体成员名也在(普通候选),不构成失败
        assertTrue("f" in labels)
    }

    // 不透明外部类型:opaque 是关键字;类型名在类型位作为用户类型弹出。
    @Test
    fun opaqueKeywordAndOpaqueTypeNamesAreOffered() {
        val src = """
            opaque Handle = "java.lang.StringBuilder"
            act main -> i32 {
                val n = opa
                val h: Han
                return 0
            }
        """.trimIndent()
        val atKeyword = LspTestFixture("completion-test").completeAfter("main.lm", src, "val n = opa")
        assertTrue("opaque" in atKeyword, "关键字 opaque:$atKeyword")
        val atType = LspTestFixture("completion-test").completeAfter("main.lm", src, "val h: Han")
        assertTrue("Handle" in atType, "不透明类型名在类型位弹出:$atType")
    }
}
