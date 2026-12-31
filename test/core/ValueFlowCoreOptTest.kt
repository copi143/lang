package lumos

import lumos.entry.Compiler
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * ValueFlow 桥接到 Core 层优化的端到端与 IR 锁定测试：
 * 1. 未写入的 var 在 Core 层自动降级为 Val（触发 Stackify / StackifyLambda / BoundsProve / @mem("stack")）；
 * 2. ValueFlow 区间接入 BoundsProve 消除定长数组 / array(k) / 数组字面量 / 归纳循环 / F3-D trusted 版本的边界检查；
 * 3. 可靠性红线：循环内重绑 var 数组、inout 实参缩容数组、下标子式重绑数组、mut([T]) 与上界超长下标均必须保留检查并 trap。
 */
class ValueFlowCoreOptTest : LumosTest() {

    private fun fnBody(src: String, name: String): String {
        val ir = Compiler().emitLlvm(src.trimIndent())
        val header = Regex("""define [^\n]+@"?fn_$name(?:\$[^\s"(]+)?"?\(""").find(ir)
            ?: error("找不到函数 @fn_$name:\n$ir")
        val end = ir.indexOf("\n}\n", header.range.first)
        return ir.substring(header.range.first, if (end < 0) ir.length else end + 2)
    }

    // ========== 1. 未写入的 var 自动降级为 Val（Stackify / StackifyLambda / BoundsProve） ==========

    @Test
    fun unwrittenVarIsDemotedToValForStackifyAndNoHeap() {
        val src = """
            struct Point { x: i32, y: i32 }
            fun sumPoint(a: i32, b: i32) -> i32 {
                var p = Point#{ x: a, y: b }
                return p.x + p.y
            }
            @mem("local")
            fun sumPointLocal(a: i32, b: i32) -> i32 {
                var p = Point#{ x: a, y: b }
                return p.x + p.y
            }
            fun twice(x: i32, f: fun(i32) -> i32) -> i32 { return f(f(x)) }
            fun applyUnwrittenVarLambda(x: i32) -> i32 {
                var f = lambda { *n: i32 -> n + 1 }
                return twice(x, f)
            }
            fun sumWithUnwrittenLenVar(xs: [i32]) -> i32 {
                var n = len(xs)
                var s = 0
                for i in 0..n {
                    s += xs[i]
                }
                return s
            }
            act main -> i32 {
                print(sumPoint(3, 4))
                print(sumPoint(1, 2))
                print(sumPointLocal(5, 6))
                print(applyUnwrittenVarLambda(5))
                print(sumWithUnwrittenLenVar(#[1, 2, 3, 4]))
                return 0
            }
        """
        val pBody = fnBody(src, "sumPoint")
        assertTrue("alloca { i128, i32, i32 }" in pBody, "未写入的 var struct 应降级为 Val 并栈化:\n$pBody")
        assertFalse("rt_new_record" in pBody, "栈化后不应再调用 rt_new_record:\n$pBody")

        val lamBody = fnBody(src, "applyUnwrittenVarLambda")
        assertTrue("alloca { i128, ptr, ptr, ptr }" in lamBody, "未写入的 var lambda 应降级为 Val 并走栈闭包:\n$lamBody")
        assertFalse("rt_new_closure" in lamBody, "栈闭包不应再调用 rt_new_closure:\n$lamBody")

        val sumBody = fnBody(src, "sumWithUnwrittenLenVar")
        assertFalse("rt_array_slot" in sumBody, "未写入的 var n = len(xs) 应降级为 Val 让 BoundsProve 消除边界检查:\n$sumBody")

        this run src expect "7\n3\n11\n7\n10\n"
    }

    // 通过泛型 inout 参数写入的 var 不得误降级为 Val。
    @Test
    fun genericRwWrittenVarStaysMutable() = this run """
        act swap[T](inout a: T, inout b: T) {
            val t = a
            a = b
            b = t
        }
        act main -> i32 {
            var x = 1
            var y = 2
            swap(x, y)
            print(x)
            print(y)
            return 0
        }
    """ expect "2\n1\n"

    // ========== 2. ValueFlow 区间接入 BoundsProve 消除边界检查 ==========

    @Test
    fun valueFlowRangesEliminateBoundsChecksOnFixedAndKnownLenArrays() {
        val src = """
            fun fixedBitMask(a: [i32, 4], x: i32) -> i32 {
                return a[x & 3]
            }
            fun fixedGuardReadWrite(a0: [i32, 4], i: i32) -> i32 {
                var a = a0
                if i < 0 || i >= 4 { return -1 }
                a[i] = 99
                return a[i]
            }
            fun fixedClamp(a: [i32, 4], i0: i32) -> i32 {
                var i = i0
                if i < 0 { i = 0 }
                if i > 3 { i = 3 }
                return a[i]
            }
            fun fixedU2Index(a: [i32, 4], u: u2) -> i32 {
                return a[u as i32]
            }
            fun fixedReverseLoop(a: [i32, 4]) -> i32 {
                var s = 0
                for i in 0..4 {
                    s += a[3 - i]
                }
                return s
            }
            fun fixedGuardedUpperFor(a: [i32, 4], end: i32) -> i32 {
                if end > 4 { return 0 }
                var s = 0
                for i in 0..end {
                    s += a[i]
                }
                return s
            }
            fun fixedObjArrayMask(a: [string, 4], x: i32) -> string {
                return a[x & 3]
            }
            fun lookupTableU8(b: u8) -> i32 {
                val tbl: [i32] = array(256)
                return tbl[b as i32]
            }
            fun literalArrayMask(x: i32) -> i32 {
                val xs = #[10, 20, 30, 40]
                return xs[x & 3]
            }
            fun computedArrayLen(x: i32) -> i32 {
                var k = 2
                k *= 2
                val xs: [i32] = array(k)
                return xs[x & 3]
            }
            fun sumFromGuardedStart(xs: [i32], start: i32) -> i32 {
                if start < 0 { return 0 }
                var s = 0
                for i in start..len(xs) {
                    s += xs[i]
                }
                return s
            }
            fun sumFromU8Start(xs: [i32], start: u8) -> i32 {
                var s = 0
                var i = start as i32
                while i < len(xs) {
                    s += xs[i]
                    i = i + 1
                }
                return s
            }
            act main -> i32 {
                val a: [i32, 4] = #[1, 2, 3, 4]
                print(fixedBitMask(a, 7))
                print(fixedGuardReadWrite(a, 2))
                print(fixedClamp(a, 100))
                print(fixedU2Index(a, 3))
                print(fixedReverseLoop(a))
                print(fixedGuardedUpperFor(a, 3))
                val sa: [string, 4] = #["a", "b", "c", "d"]
                print(fixedObjArrayMask(sa, 5))
                print(lookupTableU8(255))
                print(literalArrayMask(6))
                print(computedArrayLen(3))
                print(sumFromGuardedStart(#[1, 2, 3, 4], 2))
                print(sumFromU8Start(#[1, 2, 3, 4], 1))
                return 0
            }
        """
        val scalarFns = listOf(
            "fixedBitMask", "fixedGuardReadWrite", "fixedClamp", "fixedU2Index",
            "fixedReverseLoop", "fixedGuardedUpperFor", "lookupTableU8",
            "computedArrayLen", "sumFromGuardedStart", "sumFromU8Start",
        )
        for (name in scalarFns) {
            val body = fnBody(src, name)
            assertFalse("rt_array_slot" in body, "$name 应由 ValueFlow + BoundsProve 消除 rt_array_slot:\n$body")
        }
        // literalArrayMask 构造 #[10, 20, 30, 40] 本身有 4 次 rt_array_slot，xs[x & 3] 不应再增加第 5 次。
        val litBody = fnBody(src, "literalArrayMask")
        val litSlotCalls = Regex("@rt_array_slot\\(").findAll(litBody).count()
        assertTrue(litSlotCalls == 4, "literalArrayMask 的 xs[x & 3] 应免检（仅保留 4 次字面量构造），实际 $litSlotCalls:\n$litBody")
        val objBody = fnBody(src, "fixedObjArrayMask")
        assertFalse("rt_obj_array_get" in objBody, "fixedObjArrayMask 应消除 rt_obj_array_get:\n$objBody")

        this run src expect "4\n99\n4\n4\n10\n6\nb\n0\n30\n0\n7\n9\n"
    }

    // F3-D 边界可信版本化结合 ValueFlow 区间：lookup(array(256), b: u8) 生成免检查 trusted 版本。
    @Test
    fun trustedVersionUsesValueFlowIndexRange() {
        val src = """
            fun lookup(xs: [i32], b: u8) -> i32 {
                return xs[b as i32]
            }
            fun runLookup(b: u8) -> i32 {
                val tbl: [i32] = array(256)
                return lookup(tbl, b)
            }
            act main -> i32 {
                print(runLookup(42))
                print(runLookup(255))
                return 0
            }
        """
        val ir = Compiler().emitLlvm(src.trimIndent())
        assertTrue("lookup\$trusted" in ir, "lookup 应经 F3-D + ValueFlow 生成 trusted 版本:\n$ir")
        val trustedHeader = Regex("""define [^\n]+@"?fn_lookup\${'$'}trusted[^\n]*\(""").find(ir)!!
        val trustedEnd = ir.indexOf("\n}\n", trustedHeader.range.first)
        val trustedBody = ir.substring(trustedHeader.range.first, trustedEnd)
        assertFalse("rt_array_slot" in trustedBody, "lookup\$trusted 不应保留 rt_array_slot:\n$trustedBody")
        this run src expect "0\n0\n"
    }

    // ========== 3. 可靠性红线（绝不得误消边界检查） ==========

    @Test
    fun outOfBoundsMustStillTrapWhenArrayMutatesOrBoundsExceed() {
        // 循环内重绑 var 数组为更短长度：第 2 轮 xs[3] 必须 trap（不能沿用循环前的 arrayLen=4）。
        this runProc """
        act main -> i32 {
            var xs: [i32] = array(4)
            var k = 0
            while k < 2 {
                print(xs[3])
                xs = array(1)
                k = k + 1
            }
            return 0
        }
        """ trap "index out of bounds"

        // inout 实参把数组缩容：之后 xs[3] 必须 trap。
        this runProc """
        act shrink(inout a: [i32]) { a = array(1) }
        act main -> i32 {
            var xs: [i32] = array(4)
            shrink(xs)
            print(xs[3])
            return 0
        }
        """ trap "index out of bounds"

        // 下标子式里把数组重绑成更短数组：不得沿用旧的 arrayLen=4 误消检查，下标 3 必须 trap。
        this runProc """
        act main -> i32 {
            var xs: [i32] = array(4)
            print(xs[run { xs = array(1); 3 }])
            return 0
        }
        """ trap "index out of bounds"

        // mut([i32]) 盒内动态数组长度可变：缩容后必须 trap。
        this runProc """
        act main -> i32 {
            val m = mut(#[1, 2, 3, 4])
            m[] = array(1)
            print(m[][3])
            return 0
        }
        """ trap "index out of bounds"

        // 上界超过数组长度（i < 5 而数组长 4）：i = 4 必须 trap。
        this runProc """
        fun readAt(a: [i32, 4], i: i32) -> i32 {
            if i < 0 || i >= 5 { return -1 }
            return a[i]
        }
        act main -> i32 {
            val a: [i32, 4] = #[1, 2, 3, 4]
            print(readAt(a, 4))
            return 0
        }
        """ trap "index out of bounds"
    }
}
