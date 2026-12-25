package lumos

import lumos.entry.Compiler
import lumos.ast.core.CoreProgram
import lumos.ast.low.*
import lumos.core.lowering.CoreToLow
import lumos.low.LowCheck
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Low-level AST 骨架和 CoreToLow 的最小结构测试。 */
class LowAstTest {
    /** 下降后立即跑 LowCheck：所有正向用例同时也是验证器的回归。 */
    private fun lowerChecked(core: CoreProgram): LowModule {
        val low = CoreToLow().lower(core)
        LowCheck(low).check()
        return low
    }

    @Test
    fun coreToLowBuildsFunctionSignatures() {
        val core = Compiler().lowerToCore(
            """
            fun add(a: i32, b: i32) -> i32 { return a + b }
            act main -> i32 {
                return add(1, 2)
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        // F3-A:add(1, 2) 的常量调用点额外产生 add$const0 版本(签名删常量位)。
        assertEquals(
            listOf("add", "main", "add\$const0"),
            low.functions.filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }.map { it.name },
        )

        val add = low.functions.single { it.name == "add" }
        assertEquals(listOf(LowI32, LowI32), add.params.map { it.type })
        assertEquals(LowI32, add.ret)
        assertEquals(Ownership.Borrowed, add.params.single { it.name == "a" }.ownership)
        assertEquals(1, add.blocks.size)

        val entry = add.blocks.single()
        assertTrue(entry.instructions.any { it is LowAlloca })
        assertTrue(entry.instructions.any { it is LowStore })
        assertTrue(entry.instructions.any { it is LowBin })
        assertIs<LowReturn>(entry.terminator)

        val frameIds = low.functions
            .filter { it.name !in lumos.builtin.BuiltinPrelude.coreNames }
            .mapNotNull { it.frameId }
        assertEquals(2, frameIds.distinct().size)
    }

    @Test
    fun coreMultiBranchLowersToCondBr() {
        val core = Compiler().lowerToCore(
            """
            fun pick(n: i32) -> i32 {
                if n > 0 { return 1 }
                return 0
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val pick = low.functions.single { it.name == "pick" }
        assertTrue(pick.blocks.size >= 3)
        assertTrue(pick.blocks.any { it.terminator is LowCondBr })
        assertTrue(pick.blocks.any { it.terminator is LowReturn })
    }

    @Test
    fun whileAndBreakLowerToBlocks() {
        val core = Compiler().lowerToCore(
            """
            fun sum(n: i32) -> i32 {
                var i = 0
                var s = 0
                while i < n {
                    s = s + i
                    i = i + 1
                }
                return s
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val sum = low.functions.single { it.name == "sum" }
        assertTrue(sum.blocks.size >= 3)
        assertTrue(sum.blocks.any { it.terminator is LowCondBr })
        assertTrue(sum.blocks.any { it.terminator is LowBr })
    }

    @Test
    fun fieldAndIndexLowerToRuntimeSlots() {        val core = Compiler().lowerToCore(
            """
            struct Box {n: i32}
            fun get(b: Box) -> i32 { return b.n }
            fun first(xs: [i32]) -> i32 { return xs[0] }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val get = low.functions.single { it.name == "get" }
        val getInsts = get.blocks.flatMap { it.instructions }
        // 纯标量 record 的字段读取已布局透明化:Obj 头(16)+偏移的字节寻址 GEP +
        // 类型化 load,无 rt 调用(rt_field_slot 内联消除)。
        assertTrue(
            getInsts.filterIsInstance<LowCall>().none { (it.callee as? LowFuncRef)?.name == "rt_field_slot" },
        )
        assertTrue(getInsts.filterIsInstance<LowGep>().any { it.byteIndexed })

        val first = low.functions.single { it.name == "first" }
        val firstCalls = first.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
        // 数组下标读取走带边界检查的 rt_array_slot + 类型化 load。
        assertTrue(firstCalls.any { (it.callee as? LowFuncRef)?.name == "rt_array_slot" })
    }

    // P1 边界检查消除:结构性安全的下标跳过 rt 检查调用,未证明位保持检查。
    @Test
    fun provenIndexSkipsBoundsCheck() {
        val core = Compiler().lowerToCore(
            """
            fun sum(xs: [i32]) -> i32 {
                var t = 0
                for x in xs {
                    t = t + x
                }
                return t
            }
            fun sumStr(ss: [string]) -> i32 {
                var n = 0
                for s in ss {
                    n = n + len(s)
                }
                return n
            }
            fun third(a: [i32, 3]) -> i32 { return a[2] }
            fun dyn(xs: [i32], i: i32) -> i32 { return xs[i] }
            fun dynObj(xs: [string], i: i32) -> string { return xs[i] }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        fun callNames(fn: String) = low.functions.single { it.name == fn }
            .blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
            .mapNotNull { (it.callee as? LowFuncRef)?.name }

        // for-in 的元素读结构性安全(i < len(xs') 由循环结构保证):标量无 rt_array_slot。
        assertTrue("rt_array_slot" !in callNames("sum"))
        // for-in 对象元素:无 rt_obj_array_get(退回无检查的 rt_slot_obj + retain)。
        val sumStr = callNames("sumStr")
        assertTrue("rt_obj_array_get" !in sumStr)
        assertTrue("rt_slot_obj" in sumStr)
        // 定长数组的界内常量下标:编译期长度 × 常量即证明,检查消除。
        assertTrue("rt_array_slot" !in callNames("third"))
        // 未证明的动态下标保持检查(P0 基线不回归)。
        assertTrue("rt_array_slot" in callNames("dyn"))
        assertTrue("rt_obj_array_get" in callNames("dynObj"))
    }

    // P2 归纳证明:手写 while i < len(xs)(尾部自增)与 for i in 0..len(xs) 命中。
    @Test
    fun boundsProveInductionSkipsBoundsCheck() {
        val core = Compiler().lowerToCore(
            """
            fun sumWhile(xs: [i32]) -> i32 {
                var t = 0
                var i = 0
                while i < len(xs) {
                    t = t + xs[i]
                    i = i + 1
                }
                return t
            }
            fun sumRange(xs: [i32]) -> i32 {
                var t = 0
                for i in 0..len(xs) {
                    t = t + xs[i]
                }
                return t
            }
            fun sumWhileStepTwo(xs: [i32]) -> i32 {
                var t = 0
                var i = 0
                while i < len(xs) {
                    t = t + xs[i]
                    i = i + 2
                }
                return t
            }
            fun sumWhileValStep(xs: [i32]) -> i32 {
                val k = 2
                var t = 0
                var i = 0
                while i < len(xs) {
                    t = t + xs[i]
                    i = i + k
                }
                return t
            }
            fun sumWhileFlipped(xs: [i32]) -> i32 {
                var t = 0
                var i = 0
                while len(xs) > i {
                    t = t + xs[i]
                    i = i + 1
                }
                return t
            }
            fun leConstBound(a: [i32, 4]) -> i32 {
                var t = 0
                var i = 0
                while i <= 3 {
                    t = t + a[i]
                    i = i + 1
                }
                return t
            }
            fun sumWhileObj(ss: [string]) -> i32 {
                var n = 0
                var i = 0
                while i < len(ss) {
                    n = n + len(ss[i])
                    i = i + 1
                }
                return n
            }
            fun writeWhile() -> i32 {
                // array(n) 内建构造(rt 内部初始化),避开字面量填充的 rt_array_slot。
                var xs: [i32] = array(4)
                var i = 0
                while i < len(xs) {
                    xs[i] = i
                    i = i + 1
                }
                return len(xs)
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        fun callNames(fn: String) = low.functions.single { it.name == fn }
            .blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
            .mapNotNull { (it.callee as? LowFuncRef)?.name }

        // 手写 while i < len(xs):读路径检查消除。
        assertTrue("rt_array_slot" !in callNames("sumWhile"))
        // for i in 0..len(xs):LowerFor 产物同构,归纳证明命中。
        assertTrue("rt_array_slot" !in callNames("sumRange"))
        // 步长泛化 i = i + k(k ≥ 0 字面量):步长 2 的归纳同样命中。
        assertTrue("rt_array_slot" !in callNames("sumWhileStepTwo"))
        // val 命名步长(值域可证 ≥ 0 且循环域内未重绑):归纳命中。
        assertTrue("rt_array_slot" !in callNames("sumWhileValStep"))
        // 翻向条件(len(xs) > i ≡ i < len(xs),左侧为非名字表达式):归纳命中。
        assertTrue("rt_array_slot" !in callNames("sumWhileFlipped"))
        // Le 常量界(i <= 3 ⇒ i < 4 ≤ 容量 4):归纳命中。
        assertTrue("rt_array_slot" !in callNames("leConstBound"))
        // 对象元素版:无 rt_obj_array_get。
        assertTrue("rt_obj_array_get" !in callNames("sumWhileObj"))
        // 写路径(xs[i] = i,COW 不改长度):无 rt_array_slot。
        assertTrue("rt_array_slot" !in callNames("writeWhile"))
    }

    // P2 保守纪律:证明要素任一不命中即保持运行期检查。
    @Test
    fun boundsProveNegativeCasesKeepChecks() {
        val core = Compiler().lowerToCore(
            """
            fun sideWrite(xs: [i32]) -> i32 {
                var t = 0
                var i = 0
                while i < len(xs) {
                    t = t + xs[i]
                    i = 0
                    i = i + 1
                }
                return t
            }
            fun leBound(xs: [i32]) -> i32 {
                var t = 0
                var i = 0
                while i <= len(xs) {
                    t = t + xs[i]
                    i = i + 1
                }
                return t
            }
            fun rebindXs(xs: [i32]) -> i32 {
                var ys = xs
                var t = 0
                var i = 0
                while i < len(ys) {
                    t = t + ys[i]
                    ys = xs
                    i = i + 1
                }
                return t
            }
            fun geBoundFlipped(xs: [i32]) -> i32 {
                var t = 0
                var i = 0
                while len(xs) >= i {
                    t = t + xs[i]
                    i = i + 1
                }
                return t
            }
            fun leConstOverflow(a: [i32, 4]) -> i32 {
                var t = 0
                var i = 0
                while i <= 4 {
                    t = t + a[i]
                    i = i + 1
                }
                return t
            }
            fun ambiguousFlip(xs: [i32]) -> i32 {
                val n = 0
                var t = 0
                var i = 0
                while n > i {
                    t = t + xs[i]
                    i = i + 1
                }
                return t
            }
            fun reboundStep(xs: [i32]) -> i32 {
                var k = 1
                var t = 0
                var i = 0
                while i < len(xs) {
                    t = t + xs[i]
                    k = k + 1
                    i = i + k
                }
                return t
            }
            fun dynConstBound(xs: [i32]) -> i32 {
                var t = 0
                var i = 0
                while i < 3 {
                    t = t + xs[i]
                    i = i + 1
                }
                return t
            }
            fun fixedConstBound(a: [i32, 4]) -> i32 {
                var t = 0
                var i = 0
                while i < 3 {
                    t = t + a[i]
                    i = i + 1
                }
                return t
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        fun callNames(fn: String) = low.functions.single { it.name == fn }
            .blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
            .mapNotNull { (it.callee as? LowFuncRef)?.name }

        // body 内对 i 的旁写(两次写入,唯一写入不在尾部):不证明。
        assertTrue("rt_array_slot" in callNames("sideWrite"))
        // Le 上界不在第一批:不证明。
        assertTrue("rt_array_slot" in callNames("leBound"))
        // 翻向的 ≥(翻成 ≤)同样不在第一批:不证明(i ≤ len 不蕴含 i < len)。
        assertTrue("rt_array_slot" in callNames("geBoundFlipped"))
        // Le 常量界越界形态(i <= 4 ⇒ i < 5 > 容量 4):不证明。
        assertTrue("rt_array_slot" in callNames("leConstOverflow"))
        // 两侧皆名字的歧义翻向(n > i):保守拒绝,不证明。
        assertTrue("rt_array_slot" in callNames("ambiguousFlip"))
        // var xs 在循环域内被重绑,len 快照失真:不证明。
        assertTrue("rt_array_slot" in callNames("rebindXs"))
        // 命名步长在循环域内被重绑:值跨迭代不恒定,不证明。
        assertTrue("rt_array_slot" in callNames("reboundStep"))
        // 常量上界 + 动态数组接收者(长度编译期未知):不证明。
        assertTrue("rt_array_slot" in callNames("dynConstBound"))
        // 常量上界 + 定长接收者且 n >= k:证明命中。
        assertTrue("rt_array_slot" !in callNames("fixedConstBound"))
    }

    @Test
    fun failExitBuildsErrResult() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or i32 {
                if n < 0 { fail 7 }
                return n
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val f = low.functions.single { it.name == "f" }
        val ret = assertIs<LowType.Result>(f.ret)
        assertEquals(LowI32, ret.ok)
        assertEquals(LowI32, ret.err)
        assertTrue(f.blocks.flatMap { it.instructions }.any { it is LowGep })
        assertTrue(f.blocks.flatMap { it.instructions }.any { it is LowStore })
    }

    @Test
    fun orLoweringReadsTagAndPayload() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i32 or i32 {
                if n < 0 { fail 7 }
                return n
            }
            act main -> i32 {
                val x = f(3) or -1
                return x
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val insts = main.blocks.flatMap { it.instructions }
        // tag 读取与 payload 读取都是 GEP + load；错误分支走 CondBr。
        assertTrue(insts.filterIsInstance<LowGep>().size >= 2)
        assertTrue(insts.filterIsInstance<LowLoad>().size >= 2)
        assertTrue(main.blocks.any { it.terminator is LowCondBr })
    }

    @Test
    fun resultConstructorLowersToResultLayout() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                val r: Result[i32, i32] = Result.ok(42)
                val y = r or -1
                return y
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val insts = main.blocks.flatMap { it.instructions }
        // 构造：alloca LowType.Result 槽 + 写 tag=1 的 store；读取：GEP + load。
        assertTrue(insts.any { it is LowAlloca && it.type is LowType.Result })
        assertTrue(insts.any { it is LowStore && (it.value as? LowConstInt)?.value == 1L })
        assertTrue(insts.any { it is LowGep })
    }

    @Test
    fun resultPassthroughReturnLowersDirectly() {
        val core = Compiler().lowerToCore(
            """
            fun g(n: i32) -> i32 or i32 {
                if n < 0 { fail 1 }
                return n
            }
            fun h(n: i32) -> Result[i32, i32] {
                return g(n) as Result
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val h = low.functions.single { it.name == "h" }
        // 同类型 Result 的 return（wrap 透传）直接返回：无 tag 拆装，无 Result 构造。
        assertTrue(h.blocks.flatMap { it.instructions }.none { it is LowGep })
        assertTrue(h.blocks.all { it.terminator !is LowUnreachable })
    }

    @Test
    fun vectorTypeIsFirstClassAndKeepsElementSignednessOut() {
        val i16x8 = LowType.Vector(LowType.Int(16), 8)
        assertEquals(LowType.Int(16), i16x8.elem)
        assertEquals(8, i16x8.lanes)
        assertEquals(false, i16x8.scalable)

        val mask = LowType.Vector(LowI1, 4)
        assertEquals(LowI1, mask.elem)
        assertEquals(4, mask.lanes)
    }

    @Test
    fun builtinsLowerToRuntimeCalls() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                print(41 + 1)
                val a = array(4)
                print(len(a))
                print("hi")
                return 0
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val calls = main.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
        // print(i32) -> rt_print_i32；array -> rt_new_array；len -> rt_len_es；字符串 -> 静态 Obj + rt_print_str。
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_print_i32" })
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_new_array" })
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_len_es" })
        assertTrue(calls.none { (it.callee as? LowFuncRef)?.name == "rt_new_str" })
        assertTrue(calls.any { (it.callee as? LowFuncRef)?.name == "rt_print_str" })
        // 字符串字面量进静态 Obj 全局(rc 哨兵,零分配);prelude 直连函数并入
        // 后其字面量(upper/lower 的初始 "")也进全局——不锁总数(随调用面浮动),
        // 只锁用户字面量的静态化形态。
        assertIs<LowConstStrObj>(low.globals.first { it.init is LowConstStrObj }.init)
    }

    @Test
    fun staticStringLiteralDedupsAndAvoidsAllocation() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                print("dup")
                print("dup")
                val s = "other"
                print(s)
                return 0
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val calls = main.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>()
        // 字面量静态化:零分配,无 rt_new_str 调用。
        assertTrue(calls.none { (it.callee as? LowFuncRef)?.name == "rt_new_str" })
        // 同值字面量去重:"dup" 一处、"other" 一处(prelude 的字面量全局一并计入,
        // 用户面断言只锁 用户字面量齐全 + 同值去重)。
        val strObjGlobals = low.globals.filter { it.init is LowConstStrObj }
        val values = strObjGlobals.map { (it.init as LowConstStrObj).value }
        assertTrue(values.toSet().containsAll(setOf("dup", "other")))
        assertEquals(1, values.count { it == "dup" })
    }

    @Test
    fun staticStringRetainReleaseEliminated() {
        val core = Compiler().lowerToCore(
            """
            act main -> i32 {
                print("static")
                val s = "bound"
                print(s)
                return 0
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val insts = main.blocks.flatMap { it.instructions }
        // 静态 Obj(rc 哨兵)的 retain/release 编译期消除:
        // 不存在以静态字符串全局为值的 LowRetain/LowRelease。
        val staticNames = low.globals.filter { it.init is LowConstStrObj }.map { it.name }.toSet()
        assertTrue(staticNames.isNotEmpty())
        val bad = insts.filter {
            (it as? LowRetain)?.value?.let { v -> (v as? LowGlobalRef)?.name in staticNames } == true ||
                (it as? LowRelease)?.value?.let { v -> (v as? LowGlobalRef)?.name in staticNames } == true
        }
        assertEquals(emptyList(), bad)
    }

    @Test
    fun shortCircuitLowerToBlocks() {
        val core = Compiler().lowerToCore(
            """
            fun f(a: i32, b: i32) -> bool {
                return a > 0 && b > 0
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val f = low.functions.single { it.name == "f" }
        // && 产生：短路槽 + 左侧 CondBr + 右侧求值块 + 合并块（label 带编号后缀）。
        assertTrue(f.blocks.any { it.label.contains("and.right") })
        assertTrue(f.blocks.any { it.label.contains("short.end") })
        assertTrue(f.blocks.count { it.terminator is LowCondBr } >= 1)
    }

    @Test
    fun castLowersToLowCast() {
        val core = Compiler().lowerToCore(
            """
            fun f(n: i32) -> i64 {
                return n as i64
            }
            act main -> i32 { return 0 }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val f = low.functions.single { it.name == "f" }
        val cast = f.blocks.flatMap { it.instructions }.filterIsInstance<LowCast>().single()
        assertEquals(LowCastKind.SExt, cast.kind)
        assertEquals(LowI64, cast.to)
    }

    @Test
    fun flatVariantValueLowersToTagConstant() {
        val core = Compiler().lowerToCore(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1],
              [B, 2],
}

            fun tagOf(e: E) -> i32 {
                return match e {
                    A => 10
                    B => 20
                }
            }

            act main -> i32 {
                val x = tagOf(B)
                return x
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val call = main.blocks.flatMap { it.instructions }.filterIsInstance<LowCall>().first()
        // B 的实参是行号常量 1。
        val arg = call.args.single()
        val const = assertIs<LowConstInt>(arg)
        assertEquals(1L, const.value)
        assertEquals(LowI32, const.type)
    }

    @Test
    fun enumTableColumnAccessLowersToSwitch() {
        val core = Compiler().lowerToCore(
            """
            enum E {
              [name: enum, code: i32, tag2: string],
              [A, 1, "a"],
              [B, 2, "b"],
}

            fun f(e: E) -> i32 { return e.code }

            act main -> i32 {
                print(f(A))
                if B.name == "B" { print(1) }
                return 0
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val f = low.functions.single { it.name == "f" }
        // 列访问按行号 switch 分派。
        assertTrue(f.blocks.any { it.terminator is LowSwitch })
        val main = low.functions.single { it.name == "main" }
        // name 列是静态 string Obj;与字面量的比较走 rt 内容比较(rt_array_eq)。
        val calls = main.blocks.flatMap { it.instructions }
            .filterIsInstance<LowCall>()
            .map { (it.callee as? LowFuncRef)?.name }
        assertTrue("rt_array_eq" in calls)
        assertTrue(low.globals.isNotEmpty())
    }

    @Test
    fun boxedVariantLowersToRuntimeRecord() {
        val core = Compiler().lowerToCore(
            """
            variant Opt {none, some(i32)}

            fun unwrap(x: Opt) -> i32 {
                return match x {
                    none => 0
                    some(v) => v
                }
            }

            act main -> i32 {
                print(unwrap(some(7)))
                print(unwrap(none))
                return 0
            }
            """.trimIndent(),
        )

        val low = lowerChecked(core)
        val main = low.functions.single { it.name == "main" }
        val calls = main.blocks.flatMap { it.instructions }
            .filterIsInstance<LowCall>()
            .map { (it.callee as? LowFuncRef)?.name }
        // 带载荷构造走 rt record；tag/payload 的 i32 槽写入已布局透明化
        // (recordI32Slot 内联 GEP,rt_set_i32_field 消除)。
        assertTrue("rt_new_record" in calls)
        val writes = main.blocks.flatMap { it.instructions }
            .filterIsInstance<LowStore>()
        assertTrue(writes.size >= 3)

        // match 的 tag 读取在 i32 槽 0(布局透明化,rt_i32_field 消除)。
        val unwrap = low.functions.single { it.name == "unwrap" }
        val unwrapInsts = unwrap.blocks.flatMap { it.instructions }
        assertTrue(unwrapInsts.filterIsInstance<LowCall>().none { (it.callee as? LowFuncRef)?.name == "rt_i32_field" })
        assertTrue(unwrapInsts.filterIsInstance<LowGep>().any { it.byteIndexed })

        // 构造的 variant 对象由帧释放。
        assertTrue(
            main.blocks.flatMap { it.instructions }.any { it is LowRelease },
            "boxed variant 构造结果应进入所有权管理",
        )
    }
}
