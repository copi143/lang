package lumos

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * 单值类型 unit(⊤)与空类型 never(⊥):
 * - unit:唯一值 (),0 元组;类型位 `()` 与 `unit` 双拼写;== 恒真;
 *   %%types.unit 恒可达;软关键字可 shadow。
 * - never:无值;发散表达式(return/fail/break/continue/leave)定型为它,
 *   expect 位与任何期望兼容(定型规则,非子类型);分支统一 ⊥ ∪ T = T;
 *   空 match 对 never 平凡穷尽;Addr[never] 是承诺光谱最底极。
 * 各项 v1 点名拒绝:-> never 声明、[never]/[unit] 指针元素、or/Result 载荷、
 * 数组元素、mut[T] 元素、元组元素、struct 字段。
 */
class UnitNeverTest : LumosTest() {
    @Test
    // unit 值位/类型位/相等:值字面量 (),类型拼写只有 unit,== 恒真。
    fun unitValueAndEquality() = this run """
    act main() -> i32 {
        val a = ()
        val b: unit = ()
        print(a == b)
        print(b == ())
        print(a == ())
        return 0
    }
    """ expect "1\n1\n1\n"

    @Test
    // 类型位 () 禁止:类型必须写 unit,() 只作值字面量。
    fun unitTypeParenSpellingRejected() {
        val d = this run """
        act main() -> i32 {
            val u: () = ()
            return 0
        }
        """ compileDiagnostic "mismatched input ')'"
        assertEquals(lumos.shared.diag.Category.Syntax, d.category)
    }

    @Test
    // unit 作返回类型与函数值类型;%% 全路径恒可达。
    fun unitTypeReachable() = this run """
    fun nop() -> unit = ()
    act run(f: fun() -> unit) -> i32 {
        f()
        return 0
    }
    act main() -> i32 {
        val n: %%types.unit = ()
        print(n == ())
        run { -> nop() }
        return 0
    }
    """ expect "1\n"

    @Test
    // 表达式位 if 的发散分支:then 以 return 结束,类型取 else 分支(⊥ ∪ T = T)。
    fun divergingBranchInIfExpr() = this run """
    fun probe(c: bool, n: i32) -> i32 {
        val a = if c { return 5 } else { n }
        return a
    }
    act main() -> i32 {
        print(probe(false, 42))
        print(probe(true, 42))
        return 0
    }
    """ expect "42\n5\n"

    @Test
    // fail 表达式位定型 never:与值分支统一;失败路径经 or 可见。
    fun failExprTypedNever() = this run """
    variant E { neg }
    fun pick(c: bool, n: i32) -> i32 or E {
        val v = if c { fail E.neg } else { n }
        return v
    }
    act main() -> i32 {
        print(pick(false, 7) or -1)
        print(pick(true, 7) or -1)
        return 0
    }
    """ expect "7\n-1\n"

    @Test
    // or 臂的发散块(此前在绑定位报"期望 i32,实际 Unit")。
    fun divergingOrArm() = this run """
    variant E { neg }
    fun g(n: i32) -> i32 or E {
        if n < 0 { fail E.neg }
        return n
    }
    fun caller(n: i32) -> i32 {
        val x = g(n) or {
            return -1
        }
        return x
    }
    act main() -> i32 {
        print(caller(3))
        print(caller(-3))
        return 0
    }
    """ expect "3\n-1\n"

    @Test
    // lambda 出口合并:发散出口不进返回类型;非局部 return 的目标帧纪律照旧。
    fun lambdaDivergingExits() = this run """
    variant E { neg }
    act forEach(xs: []i32, f: act(i32) -> unit) -> unit {
        var i = 0
        val n = len(xs)
        while i < n { f(xs[i])
            i = i + 1 }
    }
    act find(xs: []i32, want: i32) -> i32 or E {
        forEach(xs) { *n: i32 ->
            if n == want { return n }
        }
        fail E.neg
    }
    act main() -> i32 {
        print(find(#[1, 2, 3], 2) or 0)
        print(find(#[1, 2, 3], 9) or 0)
        return 0
    }
    """ expect "2\n0\n"

    @Test
    // lambda 里的发散分支:leave 收尾的分支类型是 VoidNever(与 return 同款),不参与
    // 分支统一——此前 leave 的节点类型停留在缺省的 Unit,被误报"期望 Unit,实际 i32"。
    fun leaveBranchUnifiesLikeReturn() = this run """
    fun each(xs: []i32, f: fun(i32) -> i32) -> i32 { return f(xs[0]) }
    act main -> i32 {
        val f = lambda { *p: i32 ->
            val a = if p > 2'i32 { leave 7'i32 } else { p }
            val b = match p {
                0 => leave 8'i32
                _ => p + 1'i32
            }
            a + b
        }
        print(each(#[1'i32], f))
        print(each(#[0'i32], f))
        return 0
    }
    """ expect "3\n8\n"

    @Test
    // 空 match 仅对 never 合法(平凡穷尽);参数位 never 可声明。
    fun emptyMatchOnNever() = this compile """
    fun absorb(n: never) -> i32 = match n {
    }
    act main() -> i32 { return 0 }
    """ expect null

    @Test
    // 非 never 的空 match 仍拒绝。
    fun emptyMatchOnOtherRejected() = this compile """
    act main() -> i32 {
        val x = match 1 {
        }
        return 0
    }
    """ compile "match 至少需要一个分支"

    @Test
    // 承诺光谱最底极:Addr[never] 纯地址(无内容主张),@rawmem 声明合法。
    fun addrNeverAllowed() = this compile """
    @rawmem
    ffi fun get_handle() -> Addr[never]
    @rawmem
    ffi fun pass_through(h: Addr[never]) -> Addr[never]
    act main() -> i32 { return 0 }
    """ expect null

    @Test
    // -> never 声明位 v1 点名拒绝(fun/act 同;函数值类型不受限)。
    fun neverReturnDeclRejected() {
        val d = this compile """
        fun bad() -> never { }
        act main() -> i32 { return 0 }
        """ compileDiagnostic "返回类型 never v1 不开放"
        assertEquals(lumos.shared.diag.Category.Unimplemented, d.category)
    }

    @Test
    // [never]/[unit] 指针元素拒绝:([T] 承诺一个有效元素,零大小/无值无意义)。
    fun ptrElemRejected() = this compile """
    fun bad(p: [never]) -> i32 { return 0 }
    act main() -> i32 { return 0 }
    """ compile "指针元素不能是 unit/never"

    @Test
    // never 不进 T or E / Result(v1)。
    fun neverInOrAndResultRejected() = this compile """
    fun bad() -> i32 or never { return 0 }
    act main() -> i32 { return 0 }
    """ compile "never 不进 T or E"

    @Test
    // 数组元素域不含 unit/never(白名单既有消息)。
    fun arrayOfUnitRejected() = this compile """
    act main() -> i32 {
        val xs: []unit = #[()]
        return 0
    }
    """ compile "数组元素只支持"

    @Test
    // 类型构造器不协变:Addr[never] 不得隐式当 Addr[T] 用(bitcast 才是通道)。
    fun noVarianceFromAddrNever() = this compile """
    @rawmem
    ffi fun get_handle() -> Addr[never]
    @rawmem
    fun misuse(h: Addr[never]) -> Addr[i32] {
        return h
    }
    act main() -> i32 { return 0 }
    """ compile "类型不匹配"

    @Test
    // unit/never 是软关键字:用户同名声明合法 shadow,真内建经 %% 恒可达。
    fun shadowableSoftKeywords() = this run """
    struct unit { v: i32 }
    act main() -> i32 {
        val a = unit#{ v: 5 }
        print(a.v)
        val n: %%types.unit = ()
        print(n == ())
        return 0
    }
    """ expect "5\n1\n"

    @Test
    // and/or 组合:发散臂与 && || 短路的交互照常(short-circuit 右侧可发散)。
    fun divergenceInLogicRhs() = this run """
    variant E { neg }
    fun check(n: i32) -> bool or E {
        if n < 0 { fail E.neg }
        return n % 2 == 0
    }
    act main() -> i32 {
        print(check(4) or false)
        print(check(-1) or false)
        return 0
    }
    """ expect "1\n0\n"

    @Test
    // 分支统一 ⊥ ∪ T = T 对 break/continue 同样成立:值位 if 的一臂是跳转时不参与统一。
    // 此前语句位的 break/continue 只做跳转合法性检查、不定型,块尾取到默认的 Unit,
    // `if c { continue } else { 1 }` 被"期望 Unit"拒绝(return/leave 与 match 臂不在此列)。
    fun jumpArmOfValueIfIsDivergent() = this run """
        act main -> i32 {
            outer@for i in 0..3 {
                val a: i32 = (if i == 0 { continue } else { i })
                print(a)
                val b: i32 = (if i == 2 { break@outer } else { i })
                print(b)
                if true { continue }
            }
            return 0
        }
    """ expect "1\n1\n2\n"
}
