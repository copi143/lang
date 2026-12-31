package lumos

import lumos.ast.core.CoreBindStmt
import lumos.ast.core.CoreNewExpr
import lumos.ast.core.CoreProgram
import lumos.ast.core.CoreStmt
import lumos.core.passes.CoreWalk
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * 带对象字段的值 struct（MIXED 记录）的栈化——逃逸分析的结果进入代码生成的通道。
 *
 * 判定（Stackify）：构造点先经 EscapeAnalysis 判为「不逃逸的小对象」
 * （CoreProgram.stackPlaced），且全部使用落在 MIXED 白名单内（字段读、纯丢弃、Val
 * 转名；==/!= 走 rt 深比较，不在列）。执行（LowerStackify.lowerStackMixedRecord）：
 * 槽 = 无头布局 [字段]（无 Obj 头、无 8 字节掩码头），对象字段的所有权与堆记录逐条对应，记录所属帧的每条
 * 出口路径上各 release 一次——漏一条是泄漏，多一条是双重释放；运行时的对象来自
 * mmap 的 TLSF 区，ASan/LSan 看不到对象级泄漏，所以这里对 IR 做结构计数。
 */
class StackMixedRecordTest : LumosTest() {
    private val name = "struct Name { first: string, last: string, hits: i32 }"

    private fun llvm(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    /** `fn` 的函数体：define 行之后到收尾的 `}` 之前。 */
    private fun fnBody(ir: String, fn: String): String {
        val start = Regex("define [^\\n]*@\"?fn_$fn\"?\\(").find(ir)?.range?.first
            ?: error("IR 中没有函数 fn_$fn:\n$ir")
        return ir.substring(start, ir.indexOf("\n}", start))
    }

    private val ssa = "(?:%\"[^\"]*\"|%[-\\w.$]+)"

    /** 栈上 MIXED 记录的槽：`[至少 2 × i64]`（无头布局，无伪头/掩码头）。 */
    private fun stackRecordSlots(body: String): Set<String> =
        Regex("($ssa) = alloca \\{ i64, i64[^}]*\\}").findAll(body).map { it.groupValues[1] }.toSet()

    /** 栈槽对象字段的释放点：从槽 GEP → load ptr → rt_release 的指令序列，按偏移合计次数。 */
    private fun fieldReleasesByOffset(body: String): Map<Int, Int> {
        val slots = stackRecordSlots(body)
        val out = sortedMapOf<Int, Int>()
        Regex(
            "getelementptr i8, ptr ($ssa), i32 (\\d+)\\n" +
                "\\s*$ssa = load ptr, ptr $ssa, align 8\\n" +
                "\\s*call void @rt_release\\(ptr $ssa\\)",
        ).findAll(body).forEach { m ->
            if (m.groupValues[1] in slots) {
                val offset = m.groupValues[2].toInt()
                out[offset] = (out[offset] ?: 0) + 1
            }
        }
        return out
    }

    private fun ctorBinds(core: CoreProgram, fn: String): List<CoreBindStmt> {
        val out = mutableListOf<CoreBindStmt>()
        object : CoreWalk() {
            override fun walkStmt(stmt: CoreStmt) {
                if (stmt is CoreBindStmt && stmt.value is CoreNewExpr) out += stmt
                super.walkStmt(stmt)
            }
        }.walkBlock(core.functions.single { it.name == fn }.body)
        return out
    }

    // Name 的无头字段偏移：first@0、last@8（hits 是标量，@16）。
    private val bothFields = mapOf(0 to 1, 8 to 1)

    @Test
    fun nonEscapingRecordIsStackPlaced() {
        val src = """
            $name
            act main -> i32 {
                val n = Name#{ first: "Ada", last: "Lovelace", hits: 3 }
                print(n.first + " " + n.last)
                print(n.hits)
                val m = n
                print(m.last)
                return 0
            }
        """.trimIndent()
        val body = fnBody(llvm(src), "main")
        assertTrue("rt_new_mixed" !in body && "rt_new_record" !in body, "不逃逸的 MIXED 记录不应堆分配:$body")
        assertEquals(1, stackRecordSlots(body).size, body)
        // 唯一的出口（main 的 return）上两个字段各释放一次
        assertEquals(bothFields, fieldReleasesByOffset(body))
        this run src expect "Ada Lovelace\n3\nLovelace\n"
    }

    @Test
    fun decisionIsMarkedOnCoreAndBackedByEscapeAnalysis() {
        val core = Compiler().lowerToCore(
            """
                $name
                act main -> i32 {
                    val n = Name#{ first: "Ada", last: "Lovelace", hits: 3 }
                    print(n.hits)
                    return 0
                }
            """.trimIndent(),
        )
        val ctor = ctorBinds(core, "main").single()
        assertTrue((ctor.value as CoreNewExpr).span in core.stackPlaced, "逃逸分析应判该构造点为不逃逸的小对象")
        assertTrue(ctor.stackSlot, "Stackify 应据此置栈化标记")
    }

    @Test
    fun everyExitPathReleasesEachObjectFieldOnce() {
        val src = """
            $name
            fun f(k: i32) -> i32 {
                val n = Name#{ first: "a", last: "b", hits: k }
                if k > 10 { return n.hits + 100 }
                if k < 0 { return 0 - n.hits }
                return n.hits
            }
            act main -> i32 {
                print(f(20))
                print(f(0 - 5))
                print(f(3))
                return 0
            }
        """.trimIndent()
        val body = fnBody(llvm(src), "f")
        assertTrue("rt_new_mixed" !in body, body)
        assertEquals(3, Regex("ret i32").findAll(body).count(), body)
        // 三条 return 路径，每条释放两个字段
        assertEquals(mapOf(0 to 3, 8 to 3), fieldReleasesByOffset(body))
        this run src expect "120\n5\n3\n"
    }

    @Test
    fun loopIterationsAndJumpsReleaseFieldsOnce() {
        val src = """
            $name
            act main -> i32 {
                var total = 0
                var i = 0
                while i < 6 {
                    val outer = Name#{ first: "o", last: "O", hits: i * 100 }
                    var j = 0
                    while j < 6 {
                        val inner = Name#{ first: "i", last: "I", hits: j }
                        if (i + j) % 4 == 0 { j = j + 1 ; continue }
                        if j == 5 { total = total + outer.hits ; break }
                        total = total + inner.hits
                        j = j + 1
                    }
                    i = i + 1
                }
                print(total)
                return 0
            }
        """.trimIndent()
        val body = fnBody(llvm(src), "main")
        assertTrue("rt_new_mixed" !in body, body)
        assertEquals(2, stackRecordSlots(body).size, body)
        // 内层记录：continue、break、块尾三条路径；外层记录：外层块尾一条路径
        assertEquals(mapOf(0 to 4, 8 to 4), fieldReleasesByOffset(body))
        this run src expect "1243\n"
    }

    @Test
    fun borrowedAndOwnedFieldValuesAreTakenOver() {
        val src = """
            $name
            fun make(s: string, k: i32) -> i32 {
                val r = run {
                    val n = Name#{ first: s, last: s + "!", hits: k }
                    n.hits + len(n.last)
                }
                return r + k
            }
            act main -> i32 {
                print(make("ab", 7))
                return 0
            }
        """.trimIndent()
        val body = fnBody(llvm(src), "make")
        assertTrue("rt_new_mixed" !in body, body)
        // 借用的形参 s 由记录 retain 一份，owned 的拼接结果直接转移；块尾各 release 一次
        assertEquals(bothFields, fieldReleasesByOffset(body))
        this run src expect "17\n"
    }

    @Test
    fun escapingAndLargeRecordsStayOnHeap() {
        val cases = listOf(
            // 传参：逃逸
            """
                $name
                fun firstOf(n: Name) -> string { return n.first }
                act main -> i32 {
                    val n = Name#{ first: "Ada", last: "Lovelace", hits: 3 }
                    print(firstOf(n))
                    print(n.hits)
                    return 0
                }
            """ to "Ada\n3\n",
            // ==：逃逸分析不把比较的操作数算逃逸，但 MIXED 白名单不含深比较（要真实对象头）
            """
                $name
                act main -> i32 {
                    val a = Name#{ first: "Ada", last: "Lovelace", hits: 3 }
                    val b = Name#{ first: "Ada", last: "Lovelace", hits: 3 }
                    print(if a == b { 1 } else { 0 })
                    return 0
                }
            """ to "1\n",
            // 超过小对象阈值（9 个对象字段，估算 72 字节）：留在堆上
            """
                struct Big { a: string, b: string, c: string, d: string, e: string, f: string, g: string, h: string, i: string }
                act main -> i32 {
                    val b = Big#{ a: "1", b: "2", c: "3", d: "4", e: "5", f: "6", g: "7", h: "8", i: "9" }
                    print(b.a + b.i)
                    return 0
                }
            """ to "19\n",
            // identity struct 逃逸（被调返回句柄）：仍留在堆上
            """
                identity struct Tag { name: string }
                fun keep(t: Tag) -> Tag { return t }
                act main -> i32 {
                    val t = Tag#{ name: "x" }
                    print(keep(t).name)
                    return 0
                }
            """ to "x\n",
        )
        for ((src, expected) in cases) {
            val body = fnBody(llvm(src), "main")
            assertTrue("rt_new_mixed" in body, "该构造应留在堆上:$src\n$body")
            this run src.trimIndent() expect expected
        }
        // `==` 那一例：逃逸分析判不逃逸，是白名单把它拦下的
        val compared = Compiler().lowerToCore(cases[1].first.trimIndent())
        val ctor = ctorBinds(compared, "main").first()
        assertTrue((ctor.value as CoreNewExpr).span in compared.stackPlaced)
        assertFalse(ctor.stackSlot, "MIXED 白名单不含 ==，不应栈化")
    }

    @Test
    fun stackifyOnOffSameBehavior() {
        val src = """
            $name
            fun f(k: i32) -> i32 {
                val n = Name#{ first: "a", last: "b", hits: k }
                if k > 10 { return n.hits + 100 }
                return n.hits
            }
            act main -> i32 {
                print(f(20))
                print(f(3))
                var i = 0
                while i < 5000 {
                    val n = Name#{ first: "x", last: "y", hits: i }
                    if i % 7 == 0 { i = i + 1 ; continue }
                    print(len(n.first) + n.hits - i)
                    i = i + 1
                }
                return 0
            }
        """.trimIndent()
        val expected = "120\n3\n" + (1 until 5000).filter { it % 7 != 0 }.joinToString("") { "1\n" }
        val on = runProgram(src.trimIndent())
        System.setProperty("lang.opt.stackify", "false")
        val off = try {
            runProgram(src.trimIndent())
        } finally {
            System.clearProperty("lang.opt.stackify")
        }
        assertEquals(expected, on)
        assertEquals(on, off, "栈化开关两态的行为必须一致")
    }

    @Test
    fun memLocalFunctionMayBuildMixedRecordFromBorrowedValues() {
        // L2「借入产栈」：新产生的内容不上堆。此前带对象字段的 struct 在这里被判
        // 「构造无法栈化」，现在不逃逸的记录整个在栈上。
        val src = """
            $name
            @mem("local")
            fun describe(s: string, k: i32) -> i32 {
                val n = Name#{ first: s, last: "x", hits: k }
                return n.hits * 2
            }
            act main -> i32 {
                print(describe("q", 21))
                return 0
            }
        """.trimIndent()
        val body = fnBody(llvm(src), "describe")
        assertTrue("rt_new_mixed" !in body, body)
        assertEquals(bothFields, fieldReleasesByOffset(body))
        assertEquals("42\n", runProgram(src.trimIndent()))
    }
}
