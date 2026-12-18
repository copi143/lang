package lumos

import lumos.ast.BindKind
import lumos.ast.Color
import lumos.ast.FunSymbol
import lumos.ast.SemaType
import lumos.ast.core.CoreBlock
import lumos.ast.core.CoreCallExpr
import lumos.ast.core.CoreExprStmt
import lumos.ast.core.CoreFunction
import lumos.ast.core.CoreIntLit
import lumos.ast.core.CoreNameExpr
import lumos.ast.core.CoreParam
import lumos.ast.core.CoreProgram
import lumos.core.pipeline.CoreForm
import lumos.core.pipeline.CoreVerifier
import lumos.sema.containsVolatileType
import lumos.shared.diag.InternalCompilerError
import lumos.shared.diag.Span
import java.math.BigInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Volatile 不得借 FFI 签名、数组视图适配或裸 vararg 边界被擦除。 */
class VolatileFfiBoundaryTest : LumosTest() {
    private fun rejects(src: String, expected: String) {
        (this run src.trimIndent()) compile expected
    }

    @Test
    fun ffiRejectsVolatileAnywhereInSignatureTypeTree() {
        val declarations = listOf(
            "@rawmem ffi act touch(p: Volatile[i32])",
            "@rawmem ffi act touch(p: *Volatile[i32])",
            "@rawmem ffi act touch(p: &Volatile[i32])",
            "@rawmem ffi act touch(p: *mut[Volatile[i32]])",
            "@rawmem ffi act touch() -> *Volatile[i32]",
        )
        declarations.forEach { declaration ->
            rejects(
                """
                $declaration
                act main -> i32 { return 0 }
                """,
                "暂不作为 FFI 签名类型",
            )
        }
    }

    @Test
    fun containsVolatileTypeWalksCompositeTypes() {
        val volatile = SemaType.Ptr(SemaType.I32, volatile = true)
        assertTrue(containsVolatileType(SemaType.Addr(volatile)))
        assertTrue(containsVolatileType(SemaType.Ptr(volatile)))
        assertTrue(containsVolatileType(SemaType.Array(volatile, size = 4)))
        assertTrue(containsVolatileType(SemaType.Map(SemaType.I32, SemaType.Mut(volatile))))
        assertTrue(containsVolatileType(SemaType.Or(SemaType.I32, SemaType.Addr(SemaType.Array(volatile)))))
        assertTrue(
            containsVolatileType(
                SemaType.Fun(listOf(SemaType.I32, SemaType.Mut(volatile)), SemaType.I32, Color.Fun),
            ),
        )
        assertFalse(containsVolatileType(SemaType.Addr(SemaType.Ptr(SemaType.Array(SemaType.I32)))))
    }

    @Test
    fun ffiArrayViewDoesNotEraseVolatileFlag() {
        rejects(
            """
            @rawmem ffi act sum4(p: &[i32, 4]) -> i32
            @rawmem act forward(p: Volatile[[i32, 4]]) -> i32 { return sum4(p) }
            act main -> i32 { return 0 }
            """,
            "类型不匹配",
        )
    }

    @Test
    fun bareVarargRejectsDirectAndNestedVolatile() {
        listOf("Volatile[i32]", "*Volatile[i32]", "&Volatile[i32]").forEach { type ->
            rejects(
                """
                @rawmem ffi act sink(flag: i32, ...) -> i32
                @rawmem act forward(p: $type) -> i32 { return sink(0, p) }
                act main -> i32 { return 0 }
                """,
                "裸 vararg 尾实参的类型树不得包含 Volatile",
            )
        }
    }

    @Test
    fun coreVerifierComparesPtrVolatileFlag() {
        val ordinary = SemaType.Ptr(SemaType.I32)
        val volatile = SemaType.Ptr(SemaType.I32, volatile = true)
        val symbol = FunSymbol(
            name = "target",
            type = SemaType.Fun(listOf(ordinary), SemaType.I32, Color.Fun),
            color = Color.Fun,
            paramKinds = listOf(BindKind.Val),
        )
        val target = CoreFunction(
            name = "target",
            color = Color.Fun,
            params = listOf(CoreParam("p", ordinary, BindKind.Val)),
            retType = SemaType.I32,
            body = CoreBlock(emptyList(), Span.none),
            frameId = 1,
        )
        val call = CoreCallExpr(
            callee = CoreNameExpr("target", symbol, SemaType.Unit, move = false, span = Span.none),
            args = listOf(CoreIntLit(BigInteger.ZERO, "i32", volatile, Span.none)),
            type = SemaType.I32,
            span = Span.none,
        )
        val caller = CoreFunction(
            name = "caller",
            color = Color.Fun,
            params = emptyList(),
            retType = SemaType.I32,
            body = CoreBlock(listOf(CoreExprStmt(call, Span.none)), Span.none),
            frameId = 2,
        )
        val program = CoreProgram(decls = emptyList(), functions = listOf(target, caller))

        val error = assertFailsWith<InternalCompilerError> {
            CoreVerifier(program).verify(CoreForm.Monomorphic, "volatile Ptr")
        }
        assertEquals("core-call-argument-type", error.invariant)
    }
}
