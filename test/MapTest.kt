package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.assertTrue

/**
 * Map[K, V]:值语义 COW 哈希表。
 * - 字面量 #[k: v, ...](冒号形态);空表 #[:](类型经期望)
 * - 读下标 m[k] -> V or MapErr(or 机制处理缺失);写下标 m[k] = v(COW)
 * - 键域:标量与 string(§7.2:相等与 hash 一致的不可变值;身份/结构化键拒绝)
 * - len/has/keys 内建;== 内容相等(键值集等价,与顺序无关);for-in keys
 */
class MapTest : LumosTest() {
    @Test
    fun literalReadWriteAndMissing() {
        runs(
            """
            act main() -> i32 {
                var m = #["a": 1, "b": 2, "c": 3]
                print(1)
                print(m["b"] or 0)
                print(m["z"] or -1)
                m["d"] = 4
                print(2)
                print(m["d"] or -9)
                return 0
            }
            """.trimIndent(),
            "1\n2\n-1\n2\n4\n",
        )
    }

    @Test
    fun integerKeysAndValueTypes() {
        runs(
            """
            act main() -> i32 {
                var m = #[1: "a", 2: "b"]
                m[3] = m[1] or "-"
                print(m[3] or "?")
                val wide = #[1'i64: 2'i64, 3'i64: 4'i64]
                val (k, v) = (1'i64, 2'i64)
                print(if has(wide, k) { v } else { 0'i64 })
                print(len(#[true: 1, false: 2]))
                return 0
            }
            """.trimIndent(),
            "a\n2\n2\n",
        )
    }

    @Test
    fun mixedValueTypesRejected() {
        // Map[K, V] 同值型:字面量混合值型点名。
        assertDiagnostic(
            "act main() -> i32 {\n    var m = #[\"i\": 1'i64, \"f\": 2.5]\n    return 0\n}",
            "值类型不一致",
        )
    }

    @Test
    fun equalityAndIteration() {
        // == 内容相等(与插入顺序无关);keys 无序但元素完备。
        runs(
            """
            act main() -> i32 {
                var m = #["a": 1, "b": 2]
                print(if m == #["b": 2, "a": 1] { 1 } else { 0 })
                print(if m == #["a": 9, "b": 2] { 1 } else { 0 })
                print(if m != #["a": 1] { 1 } else { 0 })
                for k in keys(m) {
                    print(has(m, k))
                }
                return 0
            }
            """.trimIndent(),
            "1\n0\n1\n1\n1\n",
        )
    }

    @Test
    fun valueSemanticsCopyOnWrite() {
        // 值语义:别名读写不泄漏(COW);mut 盒提供共享可变。
        runs(
            """
            act main() -> i32 {
                var m = #["k": 1]
                val snapshot = m
                m["k"] = 99
                print(snapshot["k"] or 0)
                print(m["k"] or 0)
                val box = mut(#["n": 5])
                val alias = box
                alias[] = #["n": 50]
                print(box[]["n"] or 0)
                return 0
            }
            """.trimIndent(),
            "1\n99\n50\n",
        )
    }

    @Test
    fun keyDomainAndRejections() {
        // 浮点键拒绝;身份元素键拒绝;嵌套容器写点名。
        assertDiagnostic(
            "act main() -> i32 {\n    var m = #[1.5: 1]\n    return 0\n}",
            "Map 的键必须是标量或 string",
        )
        assertDiagnostic(
            """
            identity struct C { v: i32 }
            act main() -> i32 {
                var m = #[C#{ v: 1 }: 1]
                return 0
            }
            """.trimIndent(),
            "Map 的键必须是标量或 string",
        )
        assertDiagnostic(
            """
            act main() -> i32 {
                var m = #["a": 1]
                print(m[1] or 0)
                return 0
            }
            """.trimIndent(),
            "类型不匹配",
        )
        assertDiagnostic(
            """
            struct S { m: Map[string, i32] }
            act main() -> i32 {
                val s = S#{ m: #["a": 1] }
                s.m["b"] = 2
                return 0
            }
            """.trimIndent(),
            "容器下标赋值的目标必须是局部绑定",
        )
    }

    @Test
    fun emptyMapNeedsContext() {
        val err = assertFailsWith<CompileError> {
            Compiler().emitLlvm("act main() -> i32 {\n    val m = #[:]\n    return 0\n}")
        }
        println("[DIAGS] " + err.diagnostics.map { it.message })
        assertTrue(err.diagnostics.any { it.message.contains("空 Map 字面量需要类型上下文") })
        runs(
            """
            act main() -> i32 {
                val m: Map[i32, i32] = #[:]
                print(len(m))
                return 0
            }
            """.trimIndent(),
            "0\n",
        )
    }

    @Test
    fun mapInStructField() {
        // Map 作为 struct 字段(对象槽);读经字段链 ✓,写经字段链点名未支持。
        runs(
            """
            struct Env { vars: Map[string, i32] }
            act main() -> i32 {
                val e = Env#{ vars: #["x": 1] }
                print(e.vars["x"] or 0)
                print(if has(e.vars, "y") { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "1\n0\n",
        )
    }
}
