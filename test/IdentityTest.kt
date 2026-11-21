package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 身份类型:类型层的共享语义。
 * - `identity struct`:传递即共享唯一对象,内部修改全局可见,永不拷贝
 * - `mut(T)`:内建身份盒,单槽,`x[]` 读穿/写穿
 * - `same(a, b)`:身份同一性(指针相等),仅身份类型
 * - 效果纪律:身份写入必须 act 位(fun 只读)
 * - 塌缩定理的边界:值类型的 val/var 语义不受影响
 */
class IdentityTest : LumosTest() {
    @Test
    fun identityStructSharesOnPassing() {
        // 核心演示:val 句柄冻结的是名字,不是内容;写入全局可见。
        runs(
            """
            identity struct Cell { v: i32 }
            act main() -> i32 {
                val a = Cell#{ v: 1 }
                val b = a
                b.v = 99
                print(a.v)
                return 0
            }
            """.trimIndent(),
            "99\n",
        )
    }

    @Test
    fun identityVarRebindsHandle() {
        // var 换的是名字指向,原对象不动。
        runs(
            """
            identity struct Cell { v: i32 }
            act main() -> i32 {
                var c = Cell#{ v: 1 }
                val old = c
                c = Cell#{ v: 7 }
                print(c.v)
                print(old.v)
                return 0
            }
            """.trimIndent(),
            "7\n1\n",
        )
    }

    @Test
    fun sameComparesIdentityNotContent() {
        runs(
            """
            identity struct Cell { v: i32 }
            act main() -> i32 {
                val a = Cell#{ v: 1 }
                val b = a
                val c = Cell#{ v: 1 }
                print(if same(a, b) { 1 } else { 0 })
                print(if same(a, c) { 1 } else { 0 })
                print(if same(a, a) { 1 } else { 0 })
                print(if !same(a, c) { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n0\n1\n1\n",
        )
    }

    @Test
    fun equalityRejectedOnIdentity() {
        assertDiagnostic(
            """
            identity struct C { v: i32 }
            act main() -> i32 {
                val a = C#{ v: 1 }
                val b = C#{ v: 1 }
                print(if a == b { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "身份类型没有内容相等:用 same(a, b) 比较是否同一对象",
        )
    }

    @Test
    fun equalityRejectedOnStructContainingIdentity() {
        // 含身份字段的 struct:内容相等对身份字段无定义,整体拒绝。
        assertDiagnostic(
            """
            identity struct Cell { v: i32 }
            struct Wrap { c: Cell }
            act main() -> i32 {
                val w1 = Wrap#{ c: Cell#{ v: 1 } }
                val w2 = Wrap#{ c: Cell#{ v: 1 } }
                print(if w1 == w2 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "该类型不能用 == 比较内容",
        )
    }

    @Test
    fun sameRejectedOnValueTypes() {
        assertDiagnostic(
            """
            struct P { x: i32 }
            act main() -> i32 {
                val a = P#{ x: 1 }
                print(if same(a, a) { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "same 只比较身份类型(mut(T) 或 identity struct);值类型请用 ==",
        )
    }

    @Test
    fun funCannotWriteIdentity() {
        assertDiagnostic(
            """
            identity struct C { v: i32 }
            fun bad(c: C) -> i32 {
                c.v = 5
                return c.v
            }
            act main() -> i32 { return 0 }
            """.trimIndent(),
            "fun 不能写身份对象",
        )
    }

    @Test
    fun funCanReadIdentityAndSame() {
        // fun 只读:读字段、same 判同一,都是纯操作。
        runs(
            """
            identity struct C { v: i32 }
            fun rd(c: C) -> i32 = c.v
            fun samePair(a: C, b: C) -> bool = same(a, b)
            act main() -> i32 {
                val a = C#{ v: 3 }
                val b = a
                print(rd(a))
                print(if samePair(a, b) { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "3\n1\n",
        )
    }

    @Test
    fun actParamWritesAreVisible() {
        // val 参数共享:被调方(act)的写入对调用方可见。
        runs(
            """
            identity struct Cell { v: i32 }
            act bump(c: Cell) -> i32 {
                c.v = c.v + 10
                return c.v
            }
            act main() -> i32 {
                val a = Cell#{ v: 1 }
                print(bump(a))
                print(a.v)
                return 0
            }
            """.trimIndent(),
            "11\n11\n",
        )
    }

    @Test
    fun varAndMutParamsRejectedForIdentity() {
        assertDiagnostic(
            """
            identity struct C { v: i32 }
            act f(var c: C) -> i32 { return 0 }
            act main() -> i32 { return 0 }
            """.trimIndent(),
            "身份类型参数只收 val",
        )
    }

    @Test
    fun topLevelValRejectsIdentity() {
        assertDiagnostic(
            """
            identity struct C { v: i32 }
            val K: C = C#{ v: 1 }
            act main() -> i32 { return 0 }
            """.trimIndent(),
            "顶层 val 是编译期常量,身份类型",
        )
    }

    @Test
    fun mutBoxCounter() {
        runs(
            """
            act main() -> i32 {
                val n = mut(1)
                n[] = n[] + 1
                print(n[])
                val m = n
                m[] = 100
                print(n[])
                var k = n
                k = mut(7)
                print(k[])
                print(if same(n, m) { 1 } else { 0 })
                print(if same(n, k) { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "2\n100\n7\n1\n0\n",
        )
    }

    @Test
    fun mutBoxHoldsObjectsAndNests() {
        runs(
            """
            act main() -> i32 {
                val s = mut("ab")
                s[] = s[] + "cd"
                print(s[])
                val n = mut(mut(3))
                n[][] = n[][] + 1
                print(n[][] + 0)
                val d = mut(2.5)
                d[] = d[] * 2.0
                print(d[])
                val f = mut(true)
                f[] = false
                print(if f[] { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "abcd\n4\n5\n0\n",
        )
    }

    @Test
    fun mutBoxDeepWrites() {
        // 经盒的深层写:字段写穿(b[].v)与数组元素写穿(n[][0]);盒是身份,
        // 槽内值元素写按 COW(先前取出的快照保持旧值)。
        runs(
            """
            identity struct C { v: i32 }
            act main() -> i32 {
                val b = mut(C#{ v: 1 })
                b[].v = 5
                print(b[].v)
                val n = mut(array(2))
                n[][0] = 9
                print(n[][0])
                val m = n
                m[][1] = 7
                print(n[][1])
                return 0
            }
            """.trimIndent(),
            "5\n9\n7\n",
        )
    }

    @Test
    fun mutBoxValueSnapshotIsolation() {
        // 值元素经盒写:COW 隔离——先前取出的句柄保持旧值,盒槽持有新值。
        runs(
            """
            act main() -> i32 {
                val n = mut(array(2))
                n[][0] = 1
                val snapshot = n[]
                n[][0] = 99
                print(snapshot[0])
                print(n[][0])
                return 0
            }
            """.trimIndent(),
            "1\n99\n",
        )
    }

    @Test
    fun mutBoxWriteRequiresAct() {
        assertDiagnostic(
            """
            fun bad(n: mut(i32)) -> i32 {
                n[] = 5
                return n[]
            }
            act main() -> i32 { return 0 }
            """.trimIndent(),
            "fun 不能写身份对象",
        )
    }

    @Test
    fun mutBoxRebindingIsTypeChecked() {
        // x = 2 对 mut(i32) 是类型错误:名字赋值恒为重绑,不写穿。
        assertDiagnostic(
            """
            act main() -> i32 {
                var x = mut(1)
                x = 2
                return 0
            }
            """.trimIndent(),
            "类型不匹配",
        )
    }

    @Test
    fun valueStructCopySharesIdentityField() {
        // 值 struct 含身份字段:外层拷贝浅拷引用,身份对象共享。
        runs(
            """
            identity struct Cell { v: i32 }
            struct Wrap { c: Cell }
            act main() -> i32 {
                val w1 = Wrap#{ c: Cell#{ v: 1 } }
                var w2 = w1
                w2.c.v = 50
                print(w1.c.v)
                return 0
            }
            """.trimIndent(),
            "50\n",
        )
    }

    @Test
    fun genericIdentityStructInstantiates() {
        runs(
            """
            identity struct Box[T] { item: T }
            act main() -> i32 {
                val a = Box[i32]#{ item: 5 }
                val b = a
                b.item = 9
                print(a.item)
                return 0
            }
            """.trimIndent(),
            "9\n",
        )
    }

    @Test
    fun valueTypesUnchangedByIdentityWorld() {
        // 塌缩定理的另一半:值类型世界的 COW 隔离不受影响。
        runs(
            """
            struct P { x: i32 }
            act main() -> i32 {
                var a = P#{ x: 1 }
                var b = a
                b.x = 99
                print(a.x)
                print(if a == b { 0 } else { 1 })
                return 0
            }
            """.trimIndent(),
            "1\n1\n",
        )
    }
}
