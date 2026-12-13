package lumos

import lumos.ast.FfiStructDecl
import lumos.ast.ContractDecl
import lumos.ast.EnumDecl
import lumos.ast.MarkDecl
import lumos.ast.StructDecl
import lumos.ast.VariantTypeDecl
import lumos.shared.diag.DiagnosticBag
import lumos.standard.ast.IntLit
import lumos.standard.parse.Parse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** struct / identity struct / ffi struct 的声明注解接入。 */
class StructAnnotationTest : LumosTest() {
    @Test
    fun annotationsKeepSourceOrderAcrossDeclarationPositions() {
        val program = Parse.parse(
            """
            @first pub @second identity @third(4) struct S { x: i32 }
            @outer ffi @inner struct F { x: i32 }
            """.trimIndent(),
            "test.lm",
            DiagnosticBag(),
        )
        val value = program.decls.filterIsInstance<StructDecl>().single()
        assertEquals(listOf("first", "second", "third"), value.annotations.map { it.name })
        assertTrue(value.identity)
        assertEquals(4, (value.annotations[2].values.single() as IntLit).value.intValueExact())

        val ffi = program.decls.filterIsInstance<FfiStructDecl>().single()
        assertEquals(listOf("outer", "inner"), ffi.annotations.map { it.name })
    }

    @Test
    fun unsupportedStructAnnotationIsNotSilentlyIgnored() {
        this run "@future struct S { x: i32 } act main -> i32 { return 0 }" compile "struct 注解 @future 尚未实施"
    }

    @Test
    fun otherTypeDeclarationsKeepAnnotations() {
        val program = Parse.parse(
            """
            @ca pub @cb contract C { }
            @va pub @vb variant V { A }
            @ea pub @eb enum E { [name: enum], [A] }
            @ma pub @mb mark M
            """.trimIndent(),
            "test.lm",
            DiagnosticBag(),
        )
        assertEquals(listOf("ca", "cb"), program.decls.filterIsInstance<ContractDecl>().single().annotations.map { it.name })
        assertEquals(listOf("va", "vb"), program.decls.filterIsInstance<VariantTypeDecl>().single().annotations.map { it.name })
        assertEquals(listOf("ea", "eb"), program.decls.filterIsInstance<EnumDecl>().single().annotations.map { it.name })
        assertEquals(listOf("ma", "mb"), program.decls.filterIsInstance<MarkDecl>().single().annotations.map { it.name })
    }

    @Test
    fun otherTypeAnnotationDiagnosticsNameTheirDeclarationKind() {
        for ((kind, declaration) in listOf(
            "contract" to "@future contract C { }",
            "variant" to "@future variant V { A }",
            "enum" to "@future enum E { [name: enum], [A] }",
            "mark" to "@future mark M",
        )) {
            this run "$declaration act main -> i32 { return 0 }" compile "$kind 注解 @future 尚未实施"
        }
    }
}
