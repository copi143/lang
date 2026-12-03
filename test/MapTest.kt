package lumos

import kotlin.test.Test

/**
 * Map[K, V]:值语义 COW 哈希表。
 * - 字面量 #[k: v, ...](冒号形态);空表 #[:](类型经期望)
 * - 读下标 m[k] -> V or MapErr(or 机制处理缺失);写下标 m[k] = v(COW)
 * - 键域:非浮点标量与 string(身份/结构化键拒绝);值域 = ≤64 位整型/string/对象
 * - len/has/keys 内建;== 内容相等(与顺序无关);for-in keys
 */
class MapTest : LumosTest() {
    @Test
    fun literalReadWriteAndMissing() = this run """
        act main() -> i32 {
            var m = #["a": 1, "b": 2, "c": 3]
            print(m["b"] or 0)
            print(m["z"] or -1)
            m["d"] = 4
            print(m["d"] or -9)
            return 0
        }
    """ expect "2\n-1\n4\n"

    @Test
    fun integerKeysAndValueTypes() = this run """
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
    """ expect "a\n2\n2\n"

    @Test
    fun mixedValueTypesRejected() = this run """
        act main() -> i32 {
            var m = #["i": 1'i64, "f": 2.5]
            return 0
        }
    """ compile "值类型不一致"

    @Test
    fun equalityAndIteration() = this run """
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
    """ expect "1\n0\n1\n1\n1\n"

    @Test
    fun valueSemanticsCopyOnWrite() = this run """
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
    """ expect "1\n99\n50\n"

    @Test
    fun keyDomainAndRejections() {
        this run "act main() -> i32 {\n    var m = #[1.5: 1]\n    return 0\n}" compile "Map 的键必须是标量或 string"
        this run "act main() -> i32 {\n    var m = #[\"a\": 1]\n    print(m[1] or 0)\n    return 0\n}" compile "类型不匹配"
        this run "act main() -> i32 {\n    val f = #[\"f\": 2.5]\n    return 0\n}" compile "Map 的值暂不支持"
        this run "act main() -> i32 {\n    var m = #[\"a\": 1]\n    print(m[1] or 0)\n    return 0\n}" compile "类型不匹配"
    }

    @Test
    fun nestedWriteViaFieldNamed() {
        this run """
            struct S {m: Map[string, i32]}
            act main() -> i32 {
                val s = S#{ m: #["a": 1] }
                s.m["b"] = 2
                return 0
            }
        """ compile "容器下标赋值的目标必须是局部绑定"
    }

    @Test
    fun emptyMapNeedsContext() {
        this run "act main() -> i32 {\n    val m = #[:]\n    return 0\n}" compile "空 Map 字面量需要类型上下文"
        this run """
            act main() -> i32 {
                val m: Map[i32, i32] = #[:]
                print(len(m))
                return 0
            }
        """ expect "0\n"
    }

    @Test
    fun mapInStructField() = this run """
        struct Env {vars: Map[string, i32]}
        act main() -> i32 {
            val e = Env#{ vars: #["x": 1] }
            print(e.vars["x"] or 0)
            print(if has(e.vars, "y") { 1 } else { 0 })
            return 0
        }
    """ expect "1\n0\n"

    @Test
    fun multiTypeMapsCoexist() = this run """
        act main() -> i32 {
            var m = #["i": 1'i64, "j": 2'i64]
            print(m["i"] or 0'i64)
            val f = #["f": 2]
            print(has(f, "f"))
            val s = #["s": "three"]
            print(s["s"] or "?")
            var arr = #["arr": #[7, 8]]
            print(if has(arr, "arr") { len(arr["arr"] or #[0]) } else { 0 })
            return 0
        }
    """ expect "1\n1\nthree\n2\n"

    @Test
    fun mapGrowthLoopWriteDoesNotCorruptHeap() {
    // 扩容路径回归(实测堆损坏):map_grow 把键指针转交新表时未 retain,
    // 随后 rt_release(旧表) 走 map_release_entries 释放同一批键——
    // 新旧两表各释放一次 → rc 下溢 → 键盒提前 free → glibc tcache
    // 崩塌(unaligned tcache chunk / SIGABRT)。扩容阈值(count*4 >=
    // cap*3,初 cap=8)之下的小写数次不触发,循环写 40 个键穿 8→16→32
    // →64 三次扩容。runProc:崩显著 abort,JIT 会杀宿主 JVM。
    this runProc """
        act main -> i32 {
            var m = #[1: 1]
            var i = 0
            while i < 40 { m[i] = i * 2 ; i = i + 1 }
            var s = 0
            var j = 0
            while j < 40 { s = s + (m[j] or -1) ; j = j + 1 }
            print(s)
            return 0
        }
    """ expect "1560\n"
}
}
