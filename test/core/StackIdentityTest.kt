package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 非逃逸 identity struct 的栈化：身份语义（别名共享、字段写穿、same）在无头栈槽上
 * 与堆对象一致；传给用户函数时走被调的无头版本（f$raw），字段访问与闭包拆解按
 * 无头布局内联（GEP/load/store + retain/release）；真正逃逸（返回/存储）的构造仍走标准 rt 堆对象。
 */
class StackIdentityTest : LumosTest() {
    private fun llvm(src: String): String = Compiler().emitLlvm(src.trimIndent(), "test.lm")

    private fun mainBody(src: String): String = LlvmText.function(llvm(src), "fn_main")

    private fun fnBody(src: String, fn: String): String = LlvmText.function(llvm(src), fn)

    @Test
    fun nonEscapingScalarIdentityIsStackPlaced() {
        val src = """
            identity struct Cell { v: i32 }
            act main -> i32 {
                val a = Cell#{ v: 1 }
                val b = a
                b.v = b.v + 40
                print(a.v)
                print(if same(a, b) { 1 } else { 0 })
                val c = Cell#{ v: 1 }
                print(if same(a, c) { 0 } else { 1 })
                return 0
            }
        """.trimIndent()
        val body = mainBody(src)
        assertTrue("rt_new_record" !in body && "rt_new_mixed" !in body, "非逃逸 identity struct 不应堆分配:$body")
        assertTrue("i128" !in body, "栈化 identity struct 不应有伪头/对象头:$body")
        assertTrue("alloca { i32 }" in body, "无头栈槽应只有字段布局:$body")
        this run src expect "41\n1\n1\n"
    }

    @Test
    fun nonEscapingMixedIdentityIsStackPlacedAndMutable() {
        val src = """
            identity struct Tag { name: string }
            act main -> i32 {
                val t = Tag#{ name: "x" }
                val u = t
                print(if same(t, u) { 1 } else { 0 })
                u.name = "y"
                print(t.name)
                u.name = t.name + "!"
                print(t.name)
                return 0
            }
        """.trimIndent()
        val body = mainBody(src)
        assertTrue("rt_new_mixed" !in body && "rt_new_record" !in body, "非逃逸 identity struct 不应堆分配:$body")
        assertTrue("i128" !in body, "栈化 MIXED identity struct 不应有伪头/对象头:$body")
        assertTrue("rt_slot_obj" !in body && "rt_set_slot_obj" !in body, "字段读写应内联，不应调用槽访问运行时:$body")
        assertTrue("getelementptr" in body, "无头字段访问应按固定偏移内联定址:$body")
        assertTrue("@rt_retain(" in body && "@rt_release(" in body, "字段写应保留 retain/release 所有权动作:$body")
        this run src expect "1\ny\ny!\n"
    }

    @Test
    fun nestedFieldAndArrayWritesOnStackIdentity() {
        val holder = """
            identity struct Holder { xs: [i32] }
            act main -> i32 {
                val h = Holder#{ xs: array(2) }
                h.xs[0] = 7
                print(h.xs[0])
                return 0
            }
        """.trimIndent()
        val holderBody = mainBody(holder)
        assertTrue("rt_new_mixed" !in holderBody, "identity struct 本体应栈化(数组字段仍是堆数组):$holderBody")
        assertTrue("i128" !in holderBody, "栈化 Holder 不应有伪头:$holderBody")
        this run holder expect "7\n"

        val boxed = """
            identity struct Cell { v: i32 }
            identity struct Box { cell: Cell }
            act main -> i32 {
                val b = Box#{ cell: Cell#{ v: 1 } }
                b.cell.v = 5
                print(b.cell.v)
                return 0
            }
        """.trimIndent()
        val boxedBody = mainBody(boxed)
        assertTrue("rt_new_mixed" !in boxedBody, "Box 本体应栈化(内层 Cell 因存入字段逃逸留在堆):$boxedBody")
        assertTrue("i128" !in boxedBody, "栈化 Box 不应有伪头:$boxedBody")
        this run boxed expect "5\n"
    }

    @Test
    fun identityPassedToFunctionUsesHeaderlessVersion() {
        val src = """
            identity struct Cell { v: i32 }
            act bump(c: Cell) -> i32 {
                c.v = c.v + 1
                return c.v
            }
            act main -> i32 {
                val a = Cell#{ v: 5 }
                print(bump(a))
                print(a.v)
                return 0
            }
        """.trimIndent()
        val ir = llvm(src)
        val main = LlvmText.function(ir, "fn_main")
        assertTrue("rt_new_record" !in main && "rt_new_mixed" !in main, "无头调用链不应堆分配:$main")
        assertTrue("i128" !in main, "无头调用链不应有对象头/伪头:$main")
        assertTrue("fn_bump\$raw" in main, "identity 实参应分派到无头版本:$main")
        val bump = LlvmText.function(ir, "fn_bump\$raw")
        assertTrue("i32 0" in bump && "i32 16" !in bump, "无头版本字段访问应从无头偏移 0 起:$bump")
        this run src expect "6\n6\n"
    }

    @Test
    fun identityParamChainUsesHeaderlessVersions() {
        val src = """
            identity struct Cell { v: i32 }
            act inc(c: Cell) -> i32 { c.v = c.v + 2 ; return c.v }
            act bump(c: Cell) -> i32 { return inc(c) }
            act main -> i32 {
                val a = Cell#{ v: 5 }
                print(bump(a))
                return 0
            }
        """.trimIndent()
        val ir = llvm(src)
        val main = LlvmText.function(ir, "fn_main")
        val bump = LlvmText.function(ir, "fn_bump\$raw")
        val inc = LlvmText.function(ir, "fn_inc\$raw")
        assertTrue("rt_new_record" !in main && "i128" !in main, "调用链不应堆分配/带对象头:$main")
        assertTrue("fn_bump\$raw" in main, main)
        assertTrue("fn_inc\$raw" in bump, bump)
        assertTrue("rt_new_record" !in inc && "i128" !in inc, inc)
        this run src expect "7\n"
    }

    // raw 参数的 Val 别名是借用:绑定时未 retain,作实参转发时不能以 owned 身份流出。
    // 此前 lowerName 对末次使用的别名返回 owned,调用点在调用后 rt_release 的是调用方的
    // 栈槽——标量字段被当引用计数减一(v=1 时减到 0 触发释放),MIXED identity 直接段错误。
    @Test
    fun identityAliasForwardedAsArgumentStaysBorrowed() {
        val src = """
            identity struct Cell { v: i32 }
            fun twice(c: Cell) -> i32 { return c.v * 2 }
            fun viaAlias(c: Cell) -> i32 { val d = c ; return twice(d) }
            fun viaTwoAliases(c: Cell) -> i32 { val d = c ; val e = d ; return twice(e) }
            fun aliasDropped(c: Cell) -> i32 { val d = c ; return twice(c) }
            fun aliasThenParam(c: Cell) -> i32 { val d = c ; val e = twice(d) ; return e + c.v }
            act main -> i32 {
                val one = Cell#{ v: 1 }
                print(viaAlias(one))
                print(one.v)
                val three = Cell#{ v: 3 }
                print(viaTwoAliases(three))
                print(three.v)
                print(aliasDropped(three))
                print(three.v)
                print(aliasThenParam(three))
                print(three.v)
                return 0
            }
        """.trimIndent()
        val ir = llvm(src)
        val viaAlias = LlvmText.function(ir, "fn_viaAlias\$raw")
        assertTrue("call void @rt_release" !in viaAlias, "无头版本里转发别名不应释放借用的指针:$viaAlias")
        this run src expect "2\n1\n6\n3\n6\n3\n9\n3\n"

        // MIXED identity(带对象字段):同一形态此前直接段错误。
        val mixed = """
            identity struct Tag { name: string, hits: i32 }
            fun twiceTag(t: Tag) -> i32 { return t.hits * 2 }
            fun viaAliasTag(t: Tag) -> i32 { val d = t ; return twiceTag(d) }
            act main -> i32 {
                val p = Tag#{ name: "x", hits: 3 }
                print(viaAliasTag(p))
                print(p.hits)
                print(p.name)
                return 0
            }
        """.trimIndent()
        val mixedAlias = LlvmText.function(llvm(mixed), "fn_viaAliasTag\$raw")
        assertTrue("call void @rt_release" !in mixedAlias, "无头版本里转发别名不应释放借用的指针:$mixedAlias")
        this run mixed expect "6\n3\nx\n"
    }

    // same() 的两侧可以来自不同表示:栈化绑定给出栈槽句柄(pointee 带 $stk 名),堆对象是 Ptr(T)。
    // 此前两侧直接送进比较,LowCheck 判为类型不一致——编译器内部错误(e5690b0 让 identity struct
    // 开始栈化后出现;两侧同在栈上或同在堆上不受影响)。
    @Test
    fun sameAcrossStackAndHeapIdentity() {
        val src = """
            identity struct Leaf { v: i32 }
            fun mk() -> Leaf { return Leaf#{ v: 5 } }
            fun isLocal(c: Leaf) -> i32 {
                val d = Leaf#{ v: 1 }
                if same(c, d) { return 1 }
                return 0
            }
            act main -> i32 {
                val a = Leaf#{ v: 5 }
                val h = mk()
                print(if same(a, h) { 1 } else { 0 })
                print(if same(a, a) { 1 } else { 0 })
                print(if same(h, h) { 1 } else { 0 })
                print(isLocal(a))
                print(isLocal(Leaf#{ v: 1 }))
                return 0
            }
        """.trimIndent()
        this run src expect "0\n1\n1\n0\n0\n"
    }

    @Test
    fun mixedIdentityPassedToFunctionUsesHeaderlessLayout() {
        val src = """
            identity struct Tag { name: string }
            fun tagName(t: Tag) -> string { return t.name }
            act rename(t: Tag, s: string) -> i32 { t.name = s ; return len(t.name) }
            act main -> i32 {
                val t = Tag#{ name: "x" }
                print(tagName(t))
                print(rename(t, "hello"))
                print(tagName(t))
                return 0
            }
        """.trimIndent()
        val ir = llvm(src)
        val main = LlvmText.function(ir, "fn_main")
        val tagName = LlvmText.function(ir, "fn_tagName\$raw")
        val rename = LlvmText.function(ir, "fn_rename\$raw")
        assertTrue("rt_new_mixed" !in main && "i128" !in main, "无头 identity struct 不应堆分配/带对象头:$main")
        assertTrue("fn_tagName\$raw" in main && "fn_rename\$raw" in main, main)
        assertTrue("rt_slot_obj" !in tagName && "rt_set_slot_obj" !in tagName, "无头读应内联 load:$tagName")
        assertTrue("rt_slot_obj" !in rename && "rt_set_slot_obj" !in rename, "无头写应内联 load/store:$rename")
        assertTrue("getelementptr" in tagName && "getelementptr" in rename, "字段访问应按无头固定偏移定址")
        assertTrue("@rt_retain(" in rename && "@rt_release(" in rename, "字段写应保留 retain/release:$rename")
        this run src expect "x\n5\nhello\n"
    }

    @Test
    fun multipleIdentityParamsUsePerSubsetHeaderlessVersions() {
        val src = """
            identity struct Cell { v: i32 }
            act bump2(a: Cell, b: Cell) -> i32 {
                a.v = a.v + 1
                b.v = b.v + 2
                return a.v + b.v
            }
            fun make(v: i32) -> Cell { return Cell#{ v: v } }
            act main -> i32 {
                val a = Cell#{ v: 5 }
                val b = Cell#{ v: 10 }
                print(bump2(a, b))
                print(a.v)
                print(b.v)
                val h = make(100)
                val c = Cell#{ v: 1 }
                print(bump2(c, h))
                print(c.v)
                print(h.v)
                return 0
            }
        """.trimIndent()
        val ir = llvm(src)
        val main = LlvmText.function(ir, "fn_main")
        assertTrue("rt_new_record" !in main && "rt_new_mixed" !in main && "i128" !in main, main)
        assertTrue("fn_bump2\$raw0_1" in main, "两个无头实参应走双无头版本:$main")
        assertTrue("fn_bump2\$raw0" in main, "仅首位无头、次位堆对象应走单无头版本:$main")
        val both = LlvmText.function(ir, "fn_bump2\$raw0_1")
        assertTrue("i32 16" !in both, "双无头版本两个字段都应从无头偏移 0/8 访问:$both")
        val only0 = LlvmText.function(ir, "fn_bump2\$raw0")
        assertTrue("i32 16" in only0, "单无头版本仍按堆布局访问次位参数:$only0")
        this run src expect "18\n6\n12\n104\n2\n102\n"
    }

    @Test
    fun identityAndStackClosureShareHeaderlessVersion() {
        val src = """
            identity struct Cell { v: i32 }
            fun apply(c: Cell, f: fun(i32) -> i32) -> i32 { return f(c.v) }
            act main() -> i32 {
                val c = Cell#{ v: 5 }
                val g = lambda { *x: i32 -> x + 1 }
                print(apply(c, g))
                return 0
            }
        """.trimIndent()
        val ir = llvm(src)
        val main = LlvmText.function(ir, "fn_main")
        assertTrue("rt_new_record" !in main && "rt_new_closure" !in main && "i128" !in main, main)
        assertTrue("fn_apply\$raw0_1" in main, "identity 与栈闭包实参应共用双无头版本:$main")
        val apply = LlvmText.function(ir, "fn_apply\$raw0_1")
        assertTrue("@rt_closure_fn" !in apply && "@rt_closure_env" !in apply, "闭包拆解应内联为固定偏移 load:$apply")
        assertTrue("getelementptr" in apply, apply)
        this run src expect "6\n"
    }

    @Test
    fun returnedIdentityStaysHeap() {
        val src = """
            identity struct Cell { v: i32 }
            fun keep(c: Cell) -> Cell { return c }
            act main -> i32 {
                val a = Cell#{ v: 5 }
                print(keep(a).v)
                return 0
            }
        """.trimIndent()
        val ir = llvm(src)
        val main = LlvmText.function(ir, "fn_main")
        assertTrue("rt_new_record" in main, "返回句柄（真正逃逸）的 identity struct 应留在堆上:$main")
        this run src expect "5\n"
    }
}
