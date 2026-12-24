package lumos

import lumos.core.passes.AliasFlow
import lumos.core.passes.MemoryFlow
import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * MemoryFlow × AliasFlow 的联合一致性验证:
 * 两个独立的数据流实现(初始化事实/别名组成员集)在局部构造场景对同一程序的
 * mut 名字集合给出一致出口快照——数据流实现的交叉检验(任一实现的覆盖缺口
 * 在差异处现形),并以「写点共享/独占的静态判定 == 运行行为」锁定消费语义。
 * mut 参数是刻意的例外:初始化已知,但调用方别名未知,不能要求两集合相同。
 */
class MemoryJointTest : LumosTest() {

    private fun joint(src: String): Pair<Set<String>, Map<String, Set<String>>> {
        val core = Compiler().lowerToCore(src)
        val main = core.functions.single { it.name == "main" }
        val memory = MemoryFlow(core).factsOf(main)
        val alias = AliasFlow(core).scan().getValue("main")
        return memory to alias
    }

    /** 构造与别名转移:两通道的 mut 名字集合一致(共享写对双方可见)。 */
    @Test
    fun jointConsistencyOnAliasShare() {
        val src = """
            act main -> i32 {
                val a = mut(1)
                var b: mut[i32] = a
                b[] = 99
                print(a[])
                return 0
            }
        """.trimIndent()
        val (memory, alias) = joint(src)
        assertEquals(setOf("a", "b"), memory, "MemoryFlow 出口:构造 + 别名转移均初始化")
        assertEquals(setOf("a", "b"), alias.keys, "AliasFlow 出口:同一 mut 名字集合")
        // 静态判定 == 行为:b 的别名组 {a, b} 共享写,行为上 a 可见 99
        assertEquals(setOf("a", "b"), alias["b"], "共享写:b 的别名组含双方")
        assertEquals("99\n", runProgram(src))
    }

    /** 重绑:a 脱离旧组后,两通道的 mut 名字集合仍一致(初始化恒真 × 组收缩)。 */
    @Test
    fun jointConsistencyOnRebind() {
        val src = """
            act main -> i32 {
                var a = mut(1)
                var b: mut[i32] = a
                a = mut(2)
                b[] = 7
                print(a[])
                print(b[])
                return 0
            }
        """.trimIndent()
        val (memory, alias) = joint(src)
        assertEquals(setOf("a", "b"), memory, "重绑后两名字仍初始化(mut 类型恒真)")
        assertEquals(setOf("a", "b"), alias.keys, "AliasFlow 出口同一 mut 名字集合")
        // 静态判定 == 行为:a 脱离旧组(独占),b 独占——写互不影响
        assertEquals(setOf("a"), alias["a"], "a 重绑后独占")
        assertEquals(setOf("b"), alias["b"], "b 保持旧组收缩后的独占")
        assertEquals("2\n7\n", runProgram(src))
    }

    /** scope 消亡:消亡名字在两通道同步消失(别名组收缩 + 初始化事实消亡)。 */
    @Test
    fun jointConsistencyOnScopeExit() {
        val src = """
            act main -> i32 {
                val a = mut(1)
                if true {
                    var inner: mut[i32] = a
                    inner[] = 5
                }
                a[] = 9
                print(a[])
                return 0
            }
        """.trimIndent()
        val (memory, alias) = joint(src)
        assertEquals(setOf("a"), memory, "scope 内名字消亡后 MemoryFlow 只余 a")
        assertEquals(setOf("a"), alias.keys, "AliasFlow 同步收缩")
        assertEquals("9\n", runProgram(src))
    }

    /** 真实 Core 的分支分歧:单侧 a=c 后,合流不得把 a/c 误证为独占或分离。 */
    @Test
    fun branchDivergenceFailsClosedOnLoweredCore() {
        val src = """
            act main -> i32 {
                var a = mut(1)
                val c = mut(2)
                val k = 1
                if k == 1 {
                    a = c
                } else {
                    a[] = 5
                }
                a[] = 7
                print(a[])
                print(c[])
                return 0
            }
        """.trimIndent()
        val (memory, alias) = joint(src)
        assertEquals(setOf("a", "c"), memory)
        assertNull(alias["a"], "then 的 a/c 同组只是可能关系")
        assertNull(alias["c"], "else 的分离不能覆盖 then 路径")
        assertEquals("7\n7\n", runProgram(src), "then 路径共享写")
        assertEquals("7\n2\n", runProgram(src.replace("val k = 1", "val k = 0")), "else 路径写互不影响")
    }

    /** mut 参数:MemoryFlow 已知初始化,AliasFlow 对调用方别名必须未知。 */
    @Test
    fun mutParameterIsInitializedButNotExclusive() {
        val src = """
            act take(p: mut[i32]) -> i32 {
                p[] = 99
                return 0
            }
            act main -> i32 {
                val a = mut(1)
                var b: mut[i32] = a
                take(a)
                print(b[])
                return 0
            }
        """.trimIndent()
        val core = Compiler().lowerToCore(src)
        val take = core.functions.single { it.name == "take" }
        assertTrue("p" in MemoryFlow(core).factsOf(take), "参数必然已初始化")
        assertNull(AliasFlow(core).scan().getValue("take")["p"], "参数可能携带调用方别名")
        assertEquals("99\n", runProgram(src), "调用方别名 b 可见参数写")
    }
}
