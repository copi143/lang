package lumos

import lumos.entry.Compiler
import lumos.shared.diag.Category
import lumos.shared.fs.TempDirs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Map[K, V]:值语义 COW 哈希表。
 * - 字面量 #{k: v, ...}(键值映射门面;空表 #{} 类型经期望)
 * - 读下标 m[k] -> V or MapErr(or 机制处理缺失);写下标 m[k] = v(COW)
 * - 键域:非浮点标量与 string(身份/结构化键拒绝);值域 = ≤64 位整型/string/对象
 * - len/has/keys 内建;== 内容相等(与顺序无关);for-in keys
 */
class MapTest : LumosTest() {
    // Map 的 == 是「键值集等价(与顺序无关)」:对象值(数组、字符串、struct)按内容比。此前 rt_map_eq
    // 对值用 memcmp——对象值比的是指针,两个内容相同的 Map 因值对象不同而判为不等;而且直接拿
    // 一侧的槽序读另一侧,冲突链的槽位不同时会比到别的键的值。
    @Test
    fun mapEqualityComparesObjectValuesByContent() {
        this run """
        struct P {a: i32}
        act main() -> i32 {
            val x: Map[string, [i32]] = #{ "k": #[1, 2] }
            val y: Map[string, [i32]] = #{ "k": #[1, 2] }
            val z: Map[string, [i32]] = #{ "k": #[1, 3] }
            print(if x == y { 1 } else { 0 })
            print(if x == z { 1 } else { 0 })
            val s: Map[string, string] = #{ "k": "abc" }
            val t: Map[string, string] = #{ "k": "abd" }
            print(if s == s { 1 } else { 0 })
            print(if s == t { 1 } else { 0 })
            val p: Map[string, P] = #{ "k": P#{ a: 1 } }
            val q: Map[string, P] = #{ "k": P#{ a: 1 } }
            print(if p == q { 1 } else { 0 })
            // 顺序无关:标量值与对象值各一组,插入顺序相反。
            val a1: Map[i32, [i32]] = #{ 1: #[1], 2: #[2], 3: #[3] }
            val a2: Map[i32, [i32]] = #{ 3: #[3], 1: #[1], 2: #[2] }
            val a3: Map[i32, [i32]] = #{ 3: #[9], 1: #[1], 2: #[2] }
            print(if a1 == a2 { 1 } else { 0 })
            print(if a1 == a3 { 1 } else { 0 })
            val b1: Map[string, i32] = #{ "a": 1, "b": 2, "c": 3 }
            val b2: Map[string, i32] = #{ "c": 3, "a": 1, "b": 2 }
            val b3: Map[string, i32] = #{ "a": 1, "b": 2 }
            print(if b1 == b2 { 1 } else { 0 })
            print(if b1 == b3 { 1 } else { 0 })
            return 0
        }
        """ expect "1\n0\n1\n0\n1\n1\n0\n1\n0\n"
    }

    @Test
    fun literalReadWriteAndMissing() = this run """
        act main() -> i32 {
            var m = #{"a": 1, "b": 2, "c": 3}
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
            var m = #{1: "a", 2: "b"}
            m[3] = m[1] or "-"
            print(m[3] or "?")
            val wide = #{1'i64: 2'i64, 3'i64: 4'i64}
            val (k, v) = (1'i64, 2'i64)
            print(if has(wide, k) { v } else { 0'i64 })
            print(len(#{true: 1, false: 2}))
            return 0
        }
    """ expect "a\n2\n2\n"

    @Test
    fun mixedValueTypesRejected() = this run """
        act main() -> i32 {
            var m = #{"i": 1'i64, "f": 2.5}
            return 0
        }
    """ compile "值类型不一致"

    @Test
    fun equalityAndIteration() = this run """
        act main() -> i32 {
            var m = #{"a": 1, "b": 2}
            print(if m == #{"b": 2, "a": 1} { 1 } else { 0 })
            print(if m == #{"a": 9, "b": 2} { 1 } else { 0 })
            print(if m != #{"a": 1} { 1 } else { 0 })
            for k in keys(m) {
                print(has(m, k))
            }
            return 0
        }
    """ expect "1\n0\n1\n1\n1\n"

    @Test
    fun valueSemanticsCopyOnWrite() = this run """
        act main() -> i32 {
            var m = #{"k": 1}
            val snapshot = m
            m["k"] = 99
            print(snapshot["k"] or 0)
            print(m["k"] or 0)
            val box = mut(#{"n": 5})
            val alias = box
            alias[] = #{"n": 50}
            print(box[]["n"] or 0)
            return 0
        }
    """ expect "1\n99\n50\n"

    @Test
    fun keyDomainAndRejections() {
        this run "act main() -> i32 {\n    var m = #{1.5: 1}\n    return 0\n}" compile "Map 的键必须是标量或 string"
        this run "act main() -> i32 {\n    var m = #{\"a\": 1}\n    print(m[1] or 0)\n    return 0\n}" compile "类型不匹配"
        this run "act main() -> i32 {\n    val f = #{\"f\": 2.5}\n    return 0\n}" compile "Map 的值暂不支持"
        this run "act main() -> i32 {\n    var m = #{\"a\": 1}\n    print(m[1] or 0)\n    return 0\n}" compile "类型不匹配"
    }

    @Test
    fun nestedWriteViaFieldNamed() {
        this run """
            struct S {m: Map[string, i32]}
            act main() -> i32 {
                val s = S#{ m: #{"a": 1} }
                s.m["b"] = 2
                return 0
            }
        """ compile "容器下标赋值的目标必须是局部绑定"
    }

    @Test
    fun emptyMapNeedsContext() {
        this run "act main() -> i32 {\n    val m = #{}\n    return 0\n}" compile "空 Map 字面量需要类型上下文"
        this run """
            act main() -> i32 {
                val m: Map[i32, i32] = #{}
                print(len(m))
                return 0
            }
        """ expect "0\n"
    }

    @Test
    fun mapInStructField() = this run """
        struct Env {vars: Map[string, i32]}
        act main() -> i32 {
            val e = Env#{ vars: #{"x": 1} }
            print(e.vars["x"] or 0)
            print(if has(e.vars, "y") { 1 } else { 0 })
            return 0
        }
    """ expect "1\n0\n"

    @Test
    fun multiTypeMapsCoexist() = this run """
        act main() -> i32 {
            var m = #{"i": 1'i64, "j": 2'i64}
            print(m["i"] or 0'i64)
            val f = #{"f": 2}
            print(has(f, "f"))
            val s = #{"s": "three"}
            print(s["s"] or "?")
            var arr = #{"arr": #[7, 8]}
            print(if has(arr, "arr") { len(arr["arr"] or #[0]) } else { 0 })
            return 0
        }
    """ expect "1\n1\nthree\n2\n"

    @Test
    fun mapLiteralMultiLineLayout() = this run """
        act main() -> i32 {
            var m = #{
                "a": 1,
                "b": 2,
            }
            print(m["a"] or 0)
            print(m["b"] or 0)
            return 0
        }
    """ expect "1\n2\n"

    // 裸 NAME 键按表达式取值(与 struct 字段名相区别),警告提示字面字符串键写法。
    @Test
    fun mapLiteralBareNameKeyWarning() {
        val c = Compiler()
        c.emitLlvm("""
        act main() -> i32 {
            val k = "a"
            val m = #{k: 1}
            return 0
        }
        """)
        assertTrue(c.warnings.any { it.message.contains("按表达式求值") }, "裸 NAME 键警告缺失:${c.warnings.map { it.message }}")
    }

    // 旧冒号形态 #[k: v] 随门面迁移退役:#[ 只构造数组。
    @Test
    fun hashBrackMapFormRejected() {
        val d = this run "act main -> i32 { val m = #[1: 1]; return 0 }" compileDiagnostic "mismatched input"
        assertEquals(Category.Syntax, d.category)
    }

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
            var m = #{1: 1}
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

    @Test
    fun mapGrowthKeepsValueBytesForEquality() {
        // 扩容路径的 value_bytes 回归(静默错答案):map_grow 曾把 payload+12
        // (value_bytes) memset 成 0,rt_map_eq 的 memcmp 长度随之变 0——
        // 同 count 的异值表被判相等(实测 7 键两图 a == b 返回 1;不扩容
        // 的 2 键对照正确返回 0)。修复:扩容原样搬运 value_bytes。
        this run """
            act main -> i32 {
                var a = #{1: 1}
                a[2] = 2
                a[3] = 3
                a[4] = 4
                a[5] = 5
                a[6] = 6
                a[7] = 7
                var c = #{1: 1, 2: 2, 3: 3, 4: 4, 5: 5, 6: 6, 7: 7}
                var b = #{1: 111, 2: 222, 3: 333, 4: 444, 5: 555, 6: 666, 7: 777}
                print(if a == b { 1 } else { 0 })
                print(if a == c { 1 } else { 0 })
                print(if a == a { 1 } else { 0 })
                return 0
            }
        """ expect "0\n1\n1\n"
    }

    @Test
    fun mapGrowthDoesNotLeakTables() {
        // 扩容路径的 rc 回归(每次扩容净漏一张表):map_grow 尾部在 rt_alloc
        // (rc 已为 1)之后又 rt_retain(n)——调用方(slot)只接管一份引用,
        // 多出的 retain 永无对应 release,表卡在 rc=1 泄漏(实测 40 键循环
        // 写 alloc 7 / free 4,三次扩容各漏一张)。修复:删掉重复 retain。
        // ulimit -v 锁总量:25 万轮 × 每轮 3 次扩容 ≈ 6.9 亿吨级字节,
        // 修复前必 OOM(abort),修复后平坦。崩显著 abort,runProc 而非 JIT。
        val src = """
            act main -> i32 {
                var acc = 0
                var round = 0
                while round < 250000 {
                    var m = #{0: 0}
                    var i = 1
                    while i < 40 { m[i] = i ; i = i + 1 }
                    acc = acc + (m[39] or 0)
                    round = round + 1
                }
                print(acc)
                return 0
            }
        """.trimIndent()
        val dir = TempDirs.create("map-leak-")
        try {
            val irFile = dir.resolve("out.ll")
            irFile.toFile().writeText(Compiler().emitLlvm(src, "test.lm"))
            val bin = dir.resolve("out")
            val clangLog = dir.resolve("clang.log")
            val clang = ProcessBuilder(
                listOf("clang", "-std=c11", "-O0", "-Wno-override-module",
                    "-o", bin.toString(), irFile.toString()) +
                    LlvmTestSupport.linkObjects.map { it.toString() },
            ).redirectErrorStream(true).redirectOutput(clangLog.toFile()).start()
            check(clang.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) { "clang 超时" }
            check(clang.exitValue() == 0) { "clang failed:\n${clangLog.toFile().readText()}" }
            val runLog = dir.resolve("run.log")
            // bash -c 'ulimit -v …; exec "$0"' bin:$0 = 二进制路径。
            val run = ProcessBuilder(
                listOf("bash", "-c", "ulimit -v 300000; exec \"$0\"", bin.toString()),
            ).redirectErrorStream(true).redirectOutput(runLog.toFile()).start()
            check(run.waitFor(120, java.util.concurrent.TimeUnit.SECONDS)) { "程序超时(死循环?)" }
            val out = runLog.toFile().readText()
            check(run.exitValue() == 0) { "map 扩容表泄漏?(exit ${run.exitValue()}):\n$out" }
            assertEquals("9750000\n", out)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    // 臂结果与 or 右侧直接写字面量(没有前导语句):构造是惰性位置的复合表达式,ANF 把它
    // 包进惰性块——此前原样透传,验证器即拒(core-anf-atomic"match 臂结果 仍是复合表达式
    // CoreMapLit")。
    @Test
    fun literalAsMatchArmAndCatchRhs() = this run """
        variant Err { bad }
        fun pick(c: bool) -> Map[string, i32] or Err {
            val m = #{"a": 1}
            if c { return m }
            fail bad
        }
        act main() -> i32 {
            val k = 'a
            val m = match k {
                'a => #{"a": 1}
                _ => #{"b": 2}
            }
            val r = pick(false) or #{"b": 2}
            print(m["a"] or 0)
            print(m["b"] or 0)
            print(r["b"] or 0)
            return 0
        }
    """ expect "1\n0\n2\n"

    @Test
    fun testCaseCountGuard() {
        // 用例数核对(见 LumosTest.assertTestCaseCount):本类新增测试必须同步
        // +1——被误嵌进上一个方法体的局部函数不会被 JUnit 发现(曾让两个
        // map_grow 回归"绿"而从未执行,BUILD SUCCESSFUL 是假象)。
        assertTestCaseCount(19)
    }
}
