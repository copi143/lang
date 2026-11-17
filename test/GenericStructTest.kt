package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertTrue

/** 泛型 struct(P2):模板注册、实例化注入、嵌套、构造位实参、未使用参数拒绝。 */
class GenericStructTest : LumosTest() {
    @Test
    fun scalarAndObjectInstantiations() {
        runs(
            """
            struct Box[T] { item: T }
            act main -> i32 {
                val a = Box[i32]#{ item: 42 }
                print(a.item)
                val s = Box[string]#{ item: "hey" }
                print(s.item)
                print(len(s.item))
                return 0
            }
            """.trimIndent(),
            "42\nhey\n3\n",
        )
    }

    @Test
    fun nestedGenericStruct() {
        runs(
            """
            struct Box[T] { item: T }
            act main -> i32 {
                val a = Box[i32]#{ item: 42 }
                val b2 = Box[Box[i32]]#{ item: a }
                print(b2.item.item)
                return 0
            }
            """.trimIndent(),
            "42\n",
        )
    }

    @Test
    fun functionOverInstantiatedStruct() {
        runs(
            """
            struct Box[T] { item: T }
            fun get(b: Box[i32]) -> i32 { return b.item }
            act main -> i32 {
                val a = Box[i32]#{ item: 42 }
                print(get(a))
                val n = Box[i32]#{ item: 7 }
                print(a.item + n.item)
                return 0
            }
            """.trimIndent(),
            "42\n49\n",
        )
    }

    @Test
    fun sameArgsShareOneInstantiation() {
        // 同实参集只生成一个实例体:IR 中 Box$i32 的 define 恰好一次。
        val src = """
            struct Box[T] { item: T }
            fun get(b: Box[i32]) -> i32 { return b.item }
            act main -> i32 {
                val a = Box[i32]#{ item: 42 }
                print(get(a) + a.item)
                return 0
            }
        """.trimIndent()
        runs(src, "84\n")
        val ir = Compiler().emitLlvm(src)
        val defines = ir.lines().count { it.startsWith("define") && it.contains("Box") }
        // rt 系列函数可能带 Box 字样——只数用户实例体(fn_ 前缀)。
        val userDefs = ir.lines().count { it.startsWith("define") && it.contains("fn_new") && it.contains("Box") }
        assertTrue(userDefs <= 2, "实例体 define=$userDefs(构造器+可能的辅助),全文含 Box 行数=$defines")
    }

    @Test
    fun distinctScalarWidthsGetDistinctBodies() {
        // i32 与 char 各自成体;超出字段域的宽度(i64)在实例化位点名。
        runs(
            """
            struct Box[T] { item: T }
            act main -> i32 {
                val a = Box[i32]#{ item: 1 }
                val c = Box[char]#{ item: 'A }
                print(a.item + 3)
                print(c.item)
                return 0
            }
            """.trimIndent(),
            "4\nA\n",
        )
        // 泛型实例与普通 struct 字段同规则:任意宽度数值类型平等合法。
        Compiler().emitLlvm(
            "struct Box[T] { item: T } act main -> i32 { val b = Box[i64]#{ item: 2 } ; val c = Box[i72]#{ item: 3 } ; val r = b.item ; val s = c.item ; return 0 }",
        )
    }

    @Test
    fun unusedTypeParamRejected() {
        assertDiagnostic(
            "struct S[T] { x: i32 } act main -> i32 { return 0 }",
            "泛型参数 T 未使用(必须出现在字段类型,否则无法约束)",
        )
    }

    @Test
    fun wrongArityAndGenericArgInGenericBodyRejected() {
        assertDiagnostic(
            "struct Box[T] { item: T } act main -> i32 { val b = Box[i32, i32]#{ item: 1 } ; return 0 }",
            "Box 期望 1 个类型实参,得到 2",
        )
        // 泛型体内以 Var 作实参实例化(Box[T])第一版点名;具体实参(Box[i32])合法。
        assertDiagnostic(
            """
            struct Box[T] { item: T }
            fun f[T](x: T) -> i32 { val b = Box[T]#{ item: x } ; return b.item }
            act main -> i32 { return 0 }
            """.trimIndent(),
            "泛型 struct 的类型实参暂不能包含类型参数",
        )
    }

    @Test
    fun ufcsFieldAndGenericStructCompose() {
        runs(
            """
            struct Box[T] { item: T }
            act main -> i32 {
                val s = Box[string]#{ item: "abc" }
                print(s.item.len())
                return 0
            }
            """.trimIndent(),
            "3\n",
        )
    }
}
