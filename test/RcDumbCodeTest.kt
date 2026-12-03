package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 引用计账的"愚蠢代码"审查（P2）：LLVM 消不掉的 rt_* 调用——rt.o 独立
 * 编译无 LTO，rt 调用是不透明屏障；编译期可知的 no-op 调用（空指针 rc、
 * 可证明抵消的 retain/release 对、唯一引用处的 COW）应在发射侧消除，
 * 不能指望 -O2。
 *
 * S2 空指针 rc：ZeroExpr 零初始化槽（if 表达式/块表达式的先声明后赋值
 * 临时）的 retain/release——rt 侧 `if (!o) return` 是 no-op，但调用本身
 * 是不透明屏障。修复：CoreToLow 的 retain/release 助手对 LowConstNull
 * 编译期消除（与静态 Obj 哨兵同款）。
 */
class RcDumbCodeTest : LumosTest() {

    private fun ir(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    /** if 表达式形状:__lc$ 临时槽零初始化 + 两分支接管——S2 的载体。 */
    private val ifExprCase = """
        fun pick(c: bool, a: string, b: string) -> string {
            val r = if c { a } else { b }
            return r
        }
        act main -> i32 {
            var i = 0
            var t = ""
            while i < 3 { t = t + pick(i > 1, "x", "y") ; i = i + 1 }
            print(t)
            return 0
        }
    """

    @Test
    fun zeroSlotRetainIsNotEmitted() {
        // 零初始化槽的 retain(null) 是不透明 no-op——发射侧消除(生产路径
        // -O2 也消不掉:rt 声明无 readnone 属性,LLVM 无权删)。
        val text = ir(ifExprCase)
        val nullRetains = Regex("""rt_retain\(ptr null\)""").findAll(text).count()
        assertEquals(0, nullRetains, "零值槽不应发 retain(null):$text")
        run(ifExprCase.trimIndent()) expect "yyx\n"
    }

    @Test
    fun zeroSlotReleaseAtO2Folds() {
        // -O2 生产路径:零值链路(store null → load → release)整条无 null
        // rc 调用——retain 侧发射消除 + release 侧的常量前推。
        val text = Compiler(optLevel = 2).emitLlvm(ifExprCase.trimIndent(), "test.lm")
        val nullRc = Regex("""rt_(retain|release)\(ptr null\)""").findAll(text).count()
        assertEquals(0, nullRc, "-O2 IR 不应有空指针 rc 调用:$text")
    }

    // ----- S4:接管 retain/release 冗余对(move 位不进循环曾是过度保守) -----

    /** 循环体内"构造临时 → 赋值接管"形状:ANF 临时是每迭代值。 */
    private val loopTakeoverCase = """
        struct Node { name: string, tag: i32 }
        fun getName(n: Node) -> string { return n.name }
        act main -> i32 {
            val n = Node#{ name: "abc", tag: 7 }
            var i = 0
            var t = ""
            while i < 3 { t = t + getName(n) ; i = i + 1 }
            print(t)
            return 0
        }
    """

    @Test
    fun loopTakeoverRetainPairIsEliminated() {
        // move 位曾对循环内一律不置(不动点早期迭代活性不全的旧防御)——
        // 两遍法(不动点推进 + 收敛后记录)后,每迭代临时的接管 retain
        // 与临时死后 release 的冗余对中 retain 侧消除(槽清空 + owned
        // 转移)。锁 IR:循环体(标签行到回边)无 retain、行为不变。
        val text = ir(loopTakeoverCase)
        val main = text.substringAfter("define i32 @fn_main").substringBefore("\ndefine ")
        // 按标签行定位循环体:第一个 while.body 字样出现在 cond 块的 br
        // 里(旧实现据此截取会 vacuously 通过);标签行带尾随注释,
        // 终止于下一标签行或函数尾括号。
        val bodyRe = Regex("""(?m)^main\.while\.body\.\d+:.*\n([\s\S]*?)(?:^main\.[a-z.]+\d+:|^\})""")
        val body = bodyRe.find(main)?.groupValues?.get(1)
            ?: error("未找到 main 的循环体:$main")
        assertTrue(
            "rt_retain" !in body,
            "循环体内的接管 retain 应被 move 消除:$body",
        )
        run(loopTakeoverCase.trimIndent()) expect "abcabcabc\n"
    }

    @Test
    fun loopCarriedValuesAreNotMoved() {
        // 反向安全锁:循环携带值(循环外绑定、跨迭代读)活性穿越回边,
        // move 不得置位——置位即清空槽,下一轮读 null(rt: null obj)。
        // (move 位由 CoreOwnershipLastUse 的两遍法保证;这里端到端锁行为。)
        val src = """
            struct Node { name: string, tag: i32 }
            fun getName(n: Node) -> string { return n.name }
            act main -> i32 {
                val n = Node#{ name: "z", tag: 1 }
                var i = 0
                var t = ""
                while i < 5 { t = t + getName(n) ; i = i + 1 }
                print(t)
                return 0
            }
        """.trimIndent()
        // runProc:回归形态是 abort(rt: null obj),JIT 路径会杀宿主 JVM。
        this runProc src expect "zzzzz\n"
    }

    @Test
    fun movedSlotReleaseIsSkippedInSameBlock() {
        // S4 收尾:move 清空的槽,同块内的 scope-end release 是 no-op
        // (rt_release(null) 不透明,-O2 删不掉)——块内位置即支配,发射侧
        // 跳;跨块不跳(汇合路径留着值,跳过会泄漏)。
        val text = ir(loopTakeoverCase)
        val main = text.substringAfter("define i32 @fn_main").substringBefore("\ndefine ")
        val bodyRe = Regex("""(?m)^main\.while\.body\.\d+:.*\n([\s\S]*?)(?:^main\.[a-z.]+\d+:|^\})""")
        val body = bodyRe.find(main)?.groupValues?.get(1) ?: error("未找到循环体")
        assertTrue("store ptr null" in body, "move 应清空临时槽:$body")
        val rcCalls = Regex("""rt_(retain|release)""").findAll(body).count()
        assertEquals(2, rcCalls, "循环体应只剩 2 次合法 rc(t 旧值 + getName 临时):$body")
    }

    @Test
    fun movedSlotReleaseKeptAcrossBlocks() {
        // 反向安全锁:move 在分支块内、scope-end release 在汇合/出口块——
        // 未走分支的路径槽里仍有值,跳过即泄漏。跨块不跳。
        val src = """
            fun pick(c: bool) -> string {
                val s = "ab" + "cd"
                var r = ""
                if c { r = s } else { r = "z" }
                return r + r
            }
            act main -> i32 {
                print(pick(true))
                return 0
            }
        """.trimIndent()
        val text = ir(src)
        val fn = text.substringAfter("@fn_pick(").substringBefore("\ndefine ")
        // 精确锁:s 在分支块内被 move 清空(store null, ptr %s),其
        // scope-end release 在汇合块——必须保留(load %s → release)。
        assertTrue(
            Regex("""load ptr, ptr %s, align 8\n\s*call void @rt_release""").containsMatchIn(fn),
            "汇合后对 s 的 release 必须保留(else 路径留着值,名字制跳过会泄漏):$fn",
        )
        run(src) expect "abcdabcd\n"
    }
}