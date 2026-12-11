package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** 静态成员常量：`val A.a = 1` / `val B.b = 2` 在 struct/mark 上附加静态成员。 */
class StaticValTest : LumosTest() {

    @Test
    fun structStaticValDeclared() {
        val src = """
            struct A {}
            val A.a = 1
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun markStaticValDeclared() {
        val src = """
            mark B
            val B.b = 2
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun structStaticValWithType() {
        val src = """
            struct A {}
            val A.a: i64 = 1
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun duplicateStaticMemberRejected() {
        val src = """
            struct A {}
            val A.a = 1
            val A.a = 2
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("重复的成员") })
    }

    @Test
    fun unknownOwnerRejected() {
        val src = """
            val Z.z = 1
            act main -> i32 { return 0 }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("未知的类型") })
    }

    @Test
    fun implBlockStructStaticVal() {
        val src = """
            struct A {}
            impl A {
                val a = 1
                val b = 2
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun implBlockMarkStaticVal() {
        val src = """
            mark B
            impl B {
                val b = 2
                val c = 3
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun implBlockWithExplicitType() {
        val src = """
            struct A {}
            impl A {
                val a: i64 = 1
                val b: i32 = 2
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun implBlockPub() {
        val src = """
            struct A {}
            pub impl A {
                val a = 1
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun implBlockExplicitOwnerInside() {
        val src = """
            struct A {}
            struct C {}
            impl A {
                val a = 1
                val C.c = 2
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        Compiler().emitLlvm(src)
    }

    @Test
    fun useStructStaticVal() {
        val src = """
            struct A {}
            val A.a = 41
            act main -> i32 {
                print(A.a)
                return 0
            }
        """.trimIndent()
        this run src expect "41\n"
    }

    @Test
    fun useMarkStaticVal() {
        val src = """
            mark B
            val B.b = 7
            act main -> i32 {
                print(B.b)
                return 0
            }
        """.trimIndent()
        this run src expect "7\n"
    }

    @Test
    fun useImplBlockStaticVal() {
        val src = """
            struct A {}
            impl A {
                val a = 10
                val b = 20
            }
            act main -> i32 {
                print(A.a)
                print(A.b)
                return 0
            }
        """.trimIndent()
        this run src expect "10\n20\n"
    }

    @Test
    fun useStructStaticValInExpression() {
        val src = """
            struct A {}
            val A.a = 3
            act main -> i32 {
                print(A.a + 2)
                return 0
            }
        """.trimIndent()
        this run src expect "5\n"
    }

    @Test
    fun unknownStaticMemberRejected() {
        val src = """
            struct A {}
            act main -> i32 {
                print(A.z)
                return 0
            }
        """.trimIndent()
        val err = assertFailsWith<CompileError> { Compiler().emitLlvm(src) }
        assertTrue(err.diagnostics.any { it.message.contains("没有静态成员") })
    }
}
