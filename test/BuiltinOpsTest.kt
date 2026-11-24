package lumos

import kotlin.test.Test

/**
 * 数值与集合内建:abs / min / max(同型数值，无符比较按无符语义)、
 * substr(越界 trap)、concat(标量与对象数组拼接，元素逐份引用)。
 */
class BuiltinOpsTest : LumosTest() {

    @Test
    fun absMinMaxMatrix() {
        runs(
            """
            act main -> i32 {
                print(abs(-5))
                print(abs(5))
                print(if abs(-2.5) == 2.5 { 1 } else { 0 })
                print(min(-1, 1))
                print(max(-1, 1))
                print(max(1'i64, 2'i64) to i32)
                print(min(200'u8, 0'u8) as i32)
                print(if min(1.5, 0.25) == 0.25 { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "5\n5\n1\n-1\n1\n2\n0\n1\n",
        )
    }

    @Test
    fun substringWorksAndTrapsOutOfBounds() {
        runs(
            """
            act main -> i32 {
                print(substr("hello, world", 7, 5))
                print(len(substr("abc", 0, 3)))
                print(substr("abc", 1, 0))
                return 0
            }
            """.trimIndent(),
            "world\n3\n\n",
        )
        expectTrap(
            "act main -> i32 { print(substr(\"abc\", 2, 5)) ; return 0 }",
            "substring bounds",
        )
    }

    @Test
    fun concatScalarAndObjectArrays() {
        runs(
            """
            act main -> i32 {
                val xs = concat(#[1, 2], #[3, 4])
                print(len(xs))
                print(xs[0] + xs[3])
                val ss = concat(#["a", "b"], #["c"])
                print(ss[2])
                print(len(ss))
                print(if concat(#["x"], #["x"]) == #["x", "x"] { 1 } else { 0 })
                return 0
            }
            """.trimIndent(),
            "4\n5\nc\n3\n1\n",
        )
    }

    @Test
    fun findContainsSliceAndParse() {
        runs(
            """
            act main -> i32 {
                print(find("hello, world", "o, w"))
                print(find("hello", "zz"))
                print(if contains("banana", "nan") { 1 } else { 0 })
                print(if contains("banana", "xyz") { 1 } else { 0 })
                val xs = #[10, 20, 30, 40]
                print(len(slice(xs, 1, 2)))
                print(slice(xs, 1, 2)[1])
                val ss = #["aa", "bb", "cc"]
                print(slice(ss, 2, 1)[0])
                print(parse("42") or -1)
                print(parse("-7") or -1)
                print(parse("4x2") or 99)
                print(parse("2147483648") or 77)
                print(parse("2147483647") or -1)
                return 0
            }
            """.trimIndent(),
            "4\n-1\n1\n0\n2\n30\ncc\n42\n-7\n99\n77\n2147483647\n",
        )
        expectTrap(
            "act main -> i32 { val xs = #[1] ; print(len(slice(xs, 1, 5))) ; return 0 }",
            "slice bounds",
        )
    }

    @Test
    fun stringCaseTrimAffixAndPush() {
        runs(
            """
            act main -> i32 {
                print(upper("Hello, World 42"))
                print(lower("Hello, World 42"))
                print(trim("  hi  ") + "|")
                print(if starts_with("banana", "ban") { 1 } else { 0 })
                print(if ends_with("banana", "nana") { 1 } else { 0 })
                print(if starts_with("ab", "abc") { 1 } else { 0 })
                val xs = push(#[1, 2], 3)
                print(len(xs))
                print(xs[2])
                val ss = push(#["a"], "b")
                print(ss[1])
                print(len(push(i32#[], 9)))
                return 0
            }
            """.trimIndent(),
            "HELLO, WORLD 42\nhello, world 42\nhi|\n1\n1\n0\n3\n3\nb\n1\n",
        )
    }

    @Test
    fun parseIsStrictAndFindIsCodepointIndexed() {
        runs(
            """
            act main -> i32 {
                print(parse(" 42") or -1)
                print(parse("+42") or -1)
                print(parse("-0") or -1)
                print(parse("42x") or -1)
                print(parse("-2147483648") or -1)
                print(parse("2147483648") or -1)
                val s = "中文abc"
                print(find(s, "abc"))
                print(s[find(s, "abc")])
                print(find("aaa", "aa"))
                return 0
            }
            """.trimIndent(),
            "-1\n42\n0\n-1\n-2147483648\n-1\n2\na\n0\n",
        )
    }

    @Test
    fun ufcsWorksAcrossAllBuiltins() {
        // 回归：下降层的 UFCS 名录曾停在最初 5 个内建，其余经 recv.f() 调用
        // 直接内部崩溃;名录现由 Check 注册表派生(登记即生效)。
        runs(
            """
            act main -> i32 {
                print("ab".len())
                print("a".upper())
                print("  x ".trim() + "|")
                print(if "banana".starts_with("ban") { 1 } else { 0 })
                print(#[1, 2].push(3)[2])
                print("42".parse() or -1)
                print(#["a"].concat(#["b"])[1])
                print((-5).abs())
                print(3.min(4))
                print("hello"[1].codepoint())
                return 0
            }
            """.trimIndent(),
            "2\nA\nx|\n1\n3\n42\nb\n5\n3\n101\n",
        )
    }

    @Test
    fun mixedTypesAreRejected() {
        assertDiagnostic(
            "act main -> i32 { val x = min(1, 2'i64) ; return 0 }",
            "同一数值类型",
        )
        assertDiagnostic(
            "act main -> i32 { val x = abs(\"s\") ; return 0 }",
            "abs 只支持数值类型",
        )
        assertDiagnostic(
            "act main -> i32 { val x = concat(#[1], #[\"a\"]) ; return 0 }",
            "同一元素类型",
        )
    }

    @Test
    fun unsignedModDivLowerToUnsignedOps() {
        // 回归(URem/UDiv):无符号 % / 必须走 LLVM URem/UDiv;
        // 历史上 URem 误接 SRem,4294967294'u32(补码 -2)% 7 运行时得 -2(编译期得 2)。
        runs(
            """
            fun id[T](x: T) -> T = x
            act main() -> i32 {
                print(id(4294967294'u32) % id(7'u32))
                print(id(4294967294'u32) / id(7'u32))
                print(id(255'u8) % id(16'u8))
                print(id(200'u8) % id(7'u8))
                print(id(-9'i32) % id(4'i32))
                return 0
            }
            """.trimIndent(),
            "2\n613566756\n15\n4\n-1\n",
        )
    }
}
