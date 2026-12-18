package lumos

import lumos.ast.Color
import lumos.ast.FieldDecl
import lumos.ast.NamedType
import lumos.ast.SemaType
import lumos.ast.StructSymbol
import lumos.sema.Check
import lumos.sema.IdentityAnalysis
import lumos.sema.IdentityFact
import lumos.sema.identityAnalysis
import lumos.sema.identityFact
import lumos.sema.mangleStruct
import lumos.shared.diag.DiagnosticBag
import lumos.shared.diag.Span
import lumos.standard.parse.Parse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** 深层身份值图分析：只验证类型事实，不改变现有类型检查或代码生成行为。 */
class IdentityAnalysisTest {
    private val main = "act main -> i32 { return 0 }"

    private fun checker(source: String): Check {
        val bag = DiagnosticBag()
        val program = Parse.parse(source, "identity-analysis.lm", bag)
        val check = Check(bag)
        check.check(program)
        assertFalse(bag.hasErrors, bag.all.joinToString("\n") { it.message })
        return check
    }

    private fun assertFact(expected: IdentityFact, check: Check, type: SemaType): IdentityAnalysis {
        val result = check.identityAnalysis(type)
        assertEquals(expected, result.fact, "type=$type, path=${result.path}")
        assertEquals(expected, check.identityFact(type), "identityFact(type=$type)")
        return result
    }

    @Test
    fun scalarAndSimpleValueGraphsAreFree() {
        val check = checker(main)
        val types = listOf(
            SemaType.I32,
            SemaType.Str,
            SemaType.Bool,
            SemaType.Char,
            SemaType.Unit,
            SemaType.Never,
            SemaType.Mark("M"),
            SemaType.Array(SemaType.Str),
            SemaType.Map(SemaType.Str, SemaType.I32),
            SemaType.Or(SemaType.I32, SemaType.Str),
        )
        for (type in types) {
            val result = assertFact(IdentityFact.Free, check, type)
            assertTrue(result.path.isEmpty())
        }
    }

    @Test
    fun directIdentityAndMutAreContains() {
        val check = checker("identity struct Cell { v: i32 }\n$main")
        assertFact(IdentityFact.Contains, check, SemaType.Struct("Cell"))
        assertFact(IdentityFact.Contains, check, SemaType.Mut(SemaType.I32))
        assertFact(IdentityFact.Contains, check, SemaType.Mut(SemaType.Struct("Cell")))
    }

    @Test
    fun nestedIdentityReportsConcretePath() {
        val check = checker(
            """
            identity struct Cell { v: i32 }
            struct Wrap { c: Cell }
            struct Outer { w: Wrap }
            $main
            """.trimIndent(),
        )
        val result = assertFact(IdentityFact.Contains, check, SemaType.Struct("Outer"))
        assertEquals(listOf("Outer.w", "Wrap.c", "Cell"), result.path)
    }

    @Test
    fun containersAndVariantsCheckEveryChild() {
        val check = checker(
            """
            identity struct Cell { v: i32 }
            variant Choice { number(i32), cell(Cell) }
            $main
            """.trimIndent(),
        )
        val cell = SemaType.Struct("Cell")
        assertFact(IdentityFact.Contains, check, SemaType.Variant("Choice"))
        assertFact(IdentityFact.Contains, check, SemaType.Array(SemaType.Array(cell)))
        assertFact(IdentityFact.Contains, check, SemaType.Map(SemaType.Str, cell))
        assertFact(IdentityFact.Contains, check, SemaType.Map(cell, SemaType.I32))
        assertFact(IdentityFact.Contains, check, SemaType.Or(SemaType.I32, cell))
        // Contains 优先于 Unknown：成功支未知也不能掩盖错误支里的身份。
        assertFact(IdentityFact.Contains, check, SemaType.Or(SemaType.Var("T"), cell))
        assertFact(IdentityFact.Unknown, check, SemaType.Array(SemaType.Var("T")))
    }

    @Test
    fun genericInstancesUseConcreteFields() {
        val check = checker(
            """
            struct Box[T] { item: T }
            identity struct Cell { v: i32 }
            identity struct IdBox[T] { item: T }
            act main -> i32 {
                val a = Box[i32]#{ item: 1 }
                val b = Box[Cell]#{ item: Cell#{ v: 2 } }
                val c = IdBox[i32]#{ item: 3 }
                return 0
            }
            """.trimIndent(),
        )
        val intBox = SemaType.Struct(mangleStruct("Box", listOf(SemaType.I32)))
        val cellBox = SemaType.Struct(mangleStruct("Box", listOf(SemaType.Struct("Cell"))))
        val intIdBox = SemaType.Struct(mangleStruct("IdBox", listOf(SemaType.I32)))

        assertFact(IdentityFact.Free, check, intBox)
        val containing = assertFact(IdentityFact.Contains, check, cellBox)
        assertTrue(containing.path.first().endsWith(".item"), containing.path.toString())
        assertEquals("Cell", containing.path.last())
        assertFact(IdentityFact.Contains, check, intIdBox)
    }

    @Test
    fun recursiveValueTypeTerminatesAndCanBeCached() {
        val check = checker("struct Node { next: [Node] }\n$main")
        val node = SemaType.Struct("Node")
        val first = assertFact(IdentityFact.Free, check, node)
        val second = assertFact(IdentityFact.Free, check, node)
        assertEquals(first, second)
    }

    @Test
    fun recursiveCacheDoesNotKeepPartialResult() {
        val check = Check(DiagnosticBag())
        fun field(name: String, sema: SemaType) = FieldDecl(
            name,
            NamedType("ignored", span = Span.none),
            Span.none,
            sema,
        )
        val a = SemaType.Struct("A")
        val b = SemaType.Struct("B")
        val cell = SemaType.Struct("Cell")
        check.structs["Cell"] = StructSymbol("Cell", emptyList(), identity = true)
        check.structs["A"] = StructSymbol(
            "A",
            listOf(field("b", SemaType.Array(b)), field("cell", cell)),
        )
        check.structs["B"] = StructSymbol("B", listOf(field("a", SemaType.Array(a))))

        // B → A → B 的回边先结束，A 的 cell 字段随后才证明 Contains。
        // 若把 B 的回边中间结果缓存为 Free，第二次查询就会错误放行。
        assertFact(IdentityFact.Contains, check, a)
        assertFact(IdentityFact.Contains, check, b)
    }

    @Test
    fun enumTableValueIsIdentityFree() {
        val check = checker("enum Status { [name: enum, code: i32], [Ok, 200] }\n$main")
        assertFact(IdentityFact.Free, check, SemaType.Variant("Status"))
    }

    @Test
    fun insufficientOrOpaqueInformationIsUnknown() {
        val check = checker(main)
        val types = listOf(
            SemaType.Var("T"),
            SemaType.AnyObj,
            SemaType.Self,
            SemaType.Error,
            SemaType.Fun(emptyList(), SemaType.I32, Color.Fun),
            SemaType.FfiStruct("External"),
            SemaType.Ptr(SemaType.I32),
            SemaType.Ptr(SemaType.I32, volatile = true),
            SemaType.Ptr(SemaType.I32, volatile = true, atomic = true),
            SemaType.Addr(SemaType.I32),
            SemaType.Struct("Missing"),
            SemaType.Variant("Missing"),
        )
        for (type in types) assertFact(IdentityFact.Unknown, check, type)
    }
}
