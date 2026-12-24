package lumos

import kotlin.test.Test

/** tribool 三值逻辑:true / false / unknown、Kleene 运算符、match、print 与容器/泛型/def。 */
class TriboolTest : LumosTest() {
    @Test
    fun literalsAndPrint() = this run """
    act main() -> i32 {
        val a: tribool = true
        val b: tribool = false
        val c: tribool = unknown
        print(a)
        print(b)
        print(c)
        print(%%logic.unknown)
        return 0
    }
    """ expect "true\nfalse\nunknown\nunknown\n"

    @Test
    fun notOperator() = this run """
    fun neg(t: tribool) -> tribool = !t
    act main() -> i32 {
        print(neg(true))
        print(neg(false))
        print(neg(unknown))
        print(!unknown)
        return 0
    }
    """ expect "false\ntrue\nunknown\nunknown\n"

    @Test
    fun kleeneAndOrTruthTable() = this run """
    fun tri_and(a: tribool, b: tribool) -> tribool = a && b
    fun tri_or(a: tribool, b: tribool) -> tribool = a || b
    act main() -> i32 {
        print(tri_and(false, unknown))
        print(tri_and(true, unknown))
        print(tri_and(unknown, false))
        print(tri_and(unknown, true))
        print(tri_and(unknown, unknown))
        print(tri_or(true, unknown))
        print(tri_or(false, unknown))
        print(tri_or(unknown, true))
        print(tri_or(unknown, false))
        print(tri_or(unknown, unknown))
        return 0
    }
    """ expect "false\nunknown\nfalse\nunknown\nunknown\ntrue\nunknown\ntrue\nunknown\nunknown\n"

    @Test
    fun shortCircuitEffectDiscipline() {
        this compile """
        act bump() -> tribool {
            print("bump")
            return true
        }
        act main() -> i32 {
            print(false && bump())
            return 0
        }
        """ compile "右操作数含副作用"
    }

    @Test
    fun equalityAndInequality() = this run """
    act main() -> i32 {
        val t: tribool = true
        val f: tribool = false
        val u: tribool = unknown
        print(t == true)
        print(t == false)
        print(u == unknown)
        print(u == true)
        print(u != false)
        print(f == false)
        return 0
    }
    """ expect "1\n0\n1\n0\n1\n1\n"

    @Test
    fun matchExhaustiveAndPatterns() = this run """
    fun describe(t: tribool) -> i32 = match t {
        true => 1
        false => 2
        unknown => 3
    }
    fun infer(t: tribool) -> tribool = match t {
        true => true
        false => false
        unknown => unknown
    }
    act main() -> i32 {
        print(describe(true))
        print(describe(false))
        print(describe(unknown))
        print(infer(unknown))
        return 0
    }
    """ expect "1\n2\n3\nunknown\n"

    @Test
    fun matchMissingUnknownRejected() {
        this compile """
        fun f(t: tribool) -> i32 = match t {
            true => 1
            false => 2
        }
        """ compile "tribool match 必须覆盖 true、false 和 unknown"
    }

    @Test
    fun unknownPatternOnBoolRejected() {
        this compile """
        fun f(b: bool) -> i32 = match b {
            true => 1
            false => 2
            unknown => 3
        }
        """ compile "tribool 模式 unknown 只能匹配 tribool"
    }

    @Test
    fun triboolConditionRejected() {
        this compile """
        act main() -> i32 {
            val t: tribool = unknown
            if t { return 1 } else { return 0 }
        }
        """ compile "tribool 不能直接作条件"
    }

    @Test
    fun boolVariableNotImplicitlyTribool() {
        this compile """
        act main() -> i32 {
            val b = true
            val t: tribool = b
            return 0
        }
        """ compile "bool 不能隐式转为 tribool"
    }

    @Test
    fun castAndOrderingRejected() {
        this compile """
        act main() -> i32 {
            val t: tribool = unknown
            val x = t as i32
            return 0
        }
        """ compile "只能在数值类型之间转换"
        this compile """
        act main() -> i32 {
            val a: tribool = true
            val b: tribool = false
            print(a < b)
            return 0
        }
        """ compile "比较两边必须是可提升的数值类型"
    }

    @Test
    fun containersAndGenerics() = this run """
    struct S { t: tribool }
    struct Box[T] { item: T }
    fun id(t: tribool) -> tribool = t
    act main() -> i32 {
        val s = S#{ t: unknown }
        print(s.t)
        val arr: [tribool] = #[true, false, unknown]
        print(arr[2])
        val m: Map[tribool, i32] = #{ true: 1, unknown: 3 }
        print(m[unknown] or 0)
        print(has(m, true))
        val b = Box[tribool]#{ item: true }
        print(b.item)
        print(id(unknown))
        return 0
    }
    """ expect "unknown\nunknown\n3\n1\ntrue\nunknown\n"

    @Test
    fun defEvaluation() = this run """
    def triAnd(a: tribool, b: tribool) -> tribool = a && b
    def triNot(a: tribool) -> tribool = !a
    act main() -> i32 {
        print(triAnd(unknown, true))
        print(triAnd(false, unknown))
        print(triNot(unknown))
        return 0
    }
    """ expect "unknown\nfalse\nunknown\n"

    @Test
    fun enumTableColumn() = this run """
    enum T {
      [name: enum, v: tribool],
      [A, true],
      [B, unknown],
    }
    act main() -> i32 {
        print(A.v)
        print(B.v)
        return 0
    }
    """ expect "true\nunknown\n"

    @Test
    fun orPatternAndEqualityNarrowing() = this run """
    fun classify(t: tribool) -> i32 = match t {
        true | unknown => 1
        false => 2
    }
    fun narrow(t: tribool) -> i32 {
        if t == true { return 1 }
        if t == false { return 2 }
        return 3
    }
    act main() -> i32 {
        print(classify(true))
        print(classify(unknown))
        print(classify(false))
        print(narrow(true))
        print(narrow(false))
        print(narrow(unknown))
        return 0
    }
    """ expect "1\n1\n2\n1\n2\n3\n"

    @Test
    fun variantPayload() = this run """
    variant V {
        wrap(tribool),
        empty,
    }
    fun unwrap(v: V) -> tribool = match v {
        wrap(x) => x
        empty => unknown
    }
    act main() -> i32 {
        print(unwrap(wrap(unknown)))
        print(unwrap(wrap(true)))
        print(unwrap(empty))
        return 0
    }
    """ expect "unknown\ntrue\nunknown\n"
}
