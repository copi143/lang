package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * match 守卫与 struct 模式:
 * - 守卫 `pattern if cond => e`:模式命中且守卫为真才进臂;绑定先于守卫可见;
 *   守卫失败续试余下臂(嵌套展开);穷尽性只计无守卫的兜底臂。
 * - struct 模式 `P#{ x: 子模式 }`:未列字段按通配;子模式支持字面量四族/
 *   范围/or/名字绑定/嵌套 struct;字段值直比(不经 tag)。
 */
class MatchGuardTest : LumosTest() {
    @Test
    fun guardSequencesFallThrough() {
        runs(
            """
            variant Opt { none, some(i32) }
            act classify(x: Opt) -> i32 = match x {
                none => 0
                some(v) if v > 10 => 1
                some(v) if v > 3 => 2
                some(_) => 3
            }
            act main() -> i32 {
                print(classify(none))
                print(classify(some(99)))
                print(classify(some(5)))
                print(classify(some(1)))
                return 0
            }
            """.trimIndent(),
            "0\n1\n2\n3\n",
        )
    }

    @Test
    fun guardFallsToWildcard() {
        // 守卫失败且模式命中:续试余下臂。
        runs(
            """
            act main() -> i32 {
                val n = 5
                print(match n {
                    5 if n > 100 => 1
                    _ => 2
                })
                print(match n {
                    5 if n > 3 => 1
                    _ => 2
                })
                return 0
            }
            """.trimIndent(),
            "2\n1\n",
        )
    }

    @Test
    fun guardSeesBindingsAndWorksAfterOrPattern() {
        runs(
            """
            act main() -> i32 {
                val n = 7
                print(match n {
                    0 | 1 if n == 0 => 10
                    3..9 if n % 2 == 1 => 20
                    _ => 30
                })
                return 0
            }
            """.trimIndent(),
            "20\n",
        )
    }

    @Test
    fun guardedCatchAllDoesNotSatisfyExhaustiveness() {
        // 带守卫的兜底臂不构成覆盖:bool match 仍要求无守卫的 true/false 或 _。
        assertDiagnostic(
            """
            act main() -> i32 {
                val b = true
                print(match b {
                    true if b => 1
                    false => 2
                })
                return 0
            }
            """.trimIndent(),
            "bool match 必须覆盖 true 和 false",
        )
    }

    @Test
    fun structPatternLiteralDispatchAndBinding() {
        runs(
            """
            struct P { x: i32
                y: i32
            }
            act main() -> i32 {
                val p = P#{ x: 1, y: 2 }
                print(match p {
                    P#{ x: 1, y: b } => b + 10
                    P#{ x: _, y: _ } => 99
                })
                print(match p {
                    P#{ x: 5, y: _ } => 50
                    P#{ x: 1, y: _ } => 60
                    _ => 70
                })
                val q = P#{ x: 7, y: 0 }
                print(match q {
                    P#{ x: 5, y: _ } => 50
                    P#{ x: 1, y: _ } => 60
                    _ => 70
                })
                return 0
            }
            """.trimIndent(),
            "12\n60\n70\n",
        )
    }

    @Test
    fun nestedStructRangeOrSubPatternsAndGuards() {
        runs(
            """
            struct Inner { v: i32
            }
            struct Outer { i: Inner
                tag: i32
            }
            act main() -> i32 {
                val o = Outer#{ i: Inner#{ v: 4 }, tag: 2 }
                print(match o {
                    Outer#{ i: Inner#{ v: 3 }, tag: _ } => 30
                    Outer#{ i: Inner#{ v: v }, tag: t } if v > 3 && t == 2 => v * 100
                    _ => 99
                })
                print(match o.i {
                    Inner#{ v: 0..5 } => 1
                    _ => 2
                })
                print(match o.i {
                    Inner#{ v: 1 | 4 } => 10
                    _ => 20
                })
                return 0
            }
            """.trimIndent(),
            "400\n1\n10\n",
        )
    }

    @Test
    fun identityStructPatternMatchesCurrentState() {
        // 身份 struct 的模式按当前内容判(共享对象演化后重判)。
        runs(
            """
            identity struct Cell { v: i32
            }
            act main() -> i32 {
                val c = Cell#{ v: 5 }
                print(match c {
                    Cell#{ v: 9 } => 90
                    Cell#{ v: b } => b + 1
                    _ => 0
                })
                c.v = 8
                print(match c {
                    Cell#{ v: 9 } => 90
                    Cell#{ v: b } => b + 1
                    _ => 0
                })
                return 0
            }
            """.trimIndent(),
            "6\n9\n",
        )
    }

    @Test
    fun structPatternRejections() {
        assertDiagnostic(
            """
            struct P { x: i32 }
            act main() -> i32 {
                val p = P#{ x: 1 }
                print(match p {
                    P#{ z: _ } => 0
                    _ => 1
                })
                return 0
            }
            """.trimIndent(),
            "struct P 没有字段 z",
        )
        assertDiagnostic(
            """
            struct P { x: i32 }
            act main() -> i32 {
                val p = P#{ x: 1 }
                print(match p {
                    Q#{ x: _ } => 0
                    _ => 1
                })
                return 0
            }
            """.trimIndent(),
            "不是已知 struct",
        )
    }
}
