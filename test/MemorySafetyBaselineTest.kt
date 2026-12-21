package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 内存安全的行为基线(docs/pointer-safety.md §5 阶段 0):
 * 锁定 mut[T] 盒在别名共享、深层写与 COW 交互下的既有语义——
 * 后续内存证明切片(盒初始化数据流/别名陈述)以这些行为为对照基准。
 */
class MemorySafetyBaselineTest : LumosTest() {

    // 读写与自增:盒是可变单元,m[] 读写同一槽。
    @Test
    fun boxReadAndWrite() = this run """
    act main -> i32 {
        val box = mut(41)
        box[] = box[] + 1
        print(box[])
        return 0
    }
    """ expect "42\n"

    // 别名共享:var 绑定别名同一盒,别名侧写对原别名可见(传递即共享)。
    @Test
    fun aliasSharesTheSameBox() = this run """
    act main -> i32 {
        val a = mut(7)
        var b: mut[i32] = a
        b[] = 100
        print(a[])
        print(b[])
        return 0
    }
    """ expect "100\n100\n"

    // 值域 var 的 COW:对象写产生副本,写后各自独立(值语义别名安全)。
    @Test
    fun cowKeepsValueSemantics() = this run """
    struct P { x: i32 }
    act main -> i32 {
        var p = P#{ x: 1 }
        var q = p
        q.x = 99
        print(p.x)
        print(q.x)
        return 0
    }
    """ expect "1\n99\n"

    // mut(v) 构造是拷贝:构造后与源独立(盒不共享源槽)。
    @Test
    fun boxConstructionCopies() = this run """
    act main -> i32 {
        var src = 5
        val box = mut(src)
        box[] = 6
        print(src)
        print(box[])
        return 0
    }
    """ expect "5\n6\n"

    // 盒内数组元素的句柄代际(深层元素写):值句柄(h)绑定的是绑定时刻的
    // 快照,深层槽写(box[][0])对最新读可见但不回写句柄——「句柄代际」的
    // 行为对照基线(阶段 3 后段的代际陈述以此为可推理契约的目标行为)。
    @Test
    fun deepElementWriteKeepsValueHandleSnapshot() = this run """
    act main -> i32 {
        val box = mut(#[1, 2, 3])
        val h = box[][0]
        box[][0] = 99
        print(h)
        print(box[][0])
        return 0
    }
    """ expect "1\n99\n"

    // 盒内数组元素的共享句柄:对象元素句柄是引用语义,深层替换槽后
    // 旧句柄保持旧对象、新槽指向新对象(身份与值的二分)。
    @Test
    fun deepElementReplacementKeepsIdentityHandle() = this run """
    identity struct Tag { v: i32 }
    act main -> i32 {
        val box = mut(#[Tag#{ v: 1 }, Tag#{ v: 2 }])
        val handle = box[][0]
        box[][0] = Tag#{ v: 99 }
        print(handle.v)
        print(box[][0].v)
        return 0
    }
    """ expect "1\n99\n"

    // ---- 盒内复合值更新语义的行为锁定(docs/pointer-safety.md §3.3 前置探索)----
    // 值元素续写当前一律被别名检查拒绝(fail-closed:box[] 读位是值快照,
    // 无写回通道)。以下锁定拒绝诊断——语义演化(读改写下降/更新语法/维持
    // 现状)时这些测试必须显式更新,行为不静默漂移。

    // 槽写字段(box[].x = e):值元素字段写被拒——「只读副本不能写字段」+
    // 盒写回指引(解引用根必是 mut 盒,指引限定盒形态)。
    @Test
    fun slotFieldWriteOnValueStructIsRejected() = this run """
    struct P { x: i32 }
    act main -> i32 {
        val box = mut(P#{ x: 1 })
        box[].x = 99
        return 0
    }
    """ compile "只读副本不能写字段(盒内值元素续写):先把盒值绑定到局部变量,改完再整体写回 box[] = b"

    // 嵌套字段写(box[].inner.v = e):同上,拒绝诊断同型(含指引)。
    @Test
    fun nestedFieldWriteInBoxIsRejected() = this run """
    struct Inner { v: i32 }
    struct Outer { inner: Inner }
    act main -> i32 {
        val box = mut(Outer#{ inner: Inner#{ v: 1 } })
        box[].inner.v = 99
        return 0
    }
    """ compile "只读副本不能写字段(盒内值元素续写):先把盒值绑定到局部变量,改完再整体写回 box[] = b"

    // 槽字段内下标写(box[].arr[0] = e):「只读副本不能写下标」+ 同款指引。
    @Test
    fun indexWriteUnderBoxSlotFieldIsRejected() = this run """
    struct P { arr: [i32, 4] }
    act main -> i32 {
        val box = mut(P#{ arr: #[1, 2, 3, 4] })
        box[].arr[0] = 99
        return 0
    }
    """ compile "只读副本不能写下标(盒内值元素续写):先把盒值绑定到局部变量,改完再整体写回 box[] = b"

    // 对照:已支持的三条盒写通道行为不变——整槽写穿、身份元素字段直改、
    // 盒内数组按位写(值元素续写被拒不波及这三条)。
    @Test
    fun supportedBoxWriteFormsKeepWorking() = this run """
    struct P { x: i32 }
    identity struct Q { v: i32 }
    act main -> i32 {
        val box = mut(P#{ x: 1 })
        box[] = P#{ x: 42 }
        val q = mut(Q#{ v: 1 })
        q[].v = 9
        val a = mut(#[1, 2, 3])
        a[][0] = 99
        print(box[].x)
        print(q[].v)
        print(a[][0])
        return 0
    }
    """ expect "42\n9\n99\n"

    @Test
    fun testCaseCount() = assertTestCaseCount(11)
}
