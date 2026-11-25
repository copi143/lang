package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * flat variant（无载荷纯值,tag 即 i32）作为值嵌入聚合的端到端语义：
 * 变体载荷 / struct 字段 / 数组元素三条路径。
 *
 * 历史上这三条路径按 `isObjType` 粗口径把纯值当引用处理,在
 * `rt_set_slot_obj` 处以 LLVM IR 校验失败崩溃（编译器内部错误,非语言诊断）。
 * 判定统一到 `isObjSema`（flat 精化）后,flat variant 按标量槽嵌入。
 */
class FlatVariantEmbedTest : LumosTest() {
    @Test
    fun flatVariantAsBoxedVariantPayload() {
        assertEquals(
            "100\n200\n1\n2\n",
            runProgram(
                """
                variant Color { red green blue }
                variant Opt { some(Color) none }

                act main -> i32 {
                    val a = some(green)
                    val r = match a {
                        some(x) => if x == green { 100 } else { 200 }
                        none => 300
                    }
                    print(r)
                    val b = some(red)
                    print(match b { some(x) => if x == green { 100 } else { 200 } none => 300 })
                    print(match a { some(x) => 1 none => 2 })
                    print(match none { some(x) => 1 none => 2 })
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun flatVariantAsStructField() {
        assertEquals(
            "1\nred\n0\n",
            runProgram(
                """
                variant Color { red green blue }
                struct Pixel { c: Color n: i32 }

                act main -> i32 {
                    val p = Pixel#{ c: red, n: 1 }
                    print(p.n)
                    print(if p.c == red { "red" } else { "other" })
                    val q = p
                    print(if q.c == green { 1 } else { 0 })
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun flatVariantAsArrayElement() {
        assertEquals(
            "2\nred\nblue\n3\n",
            runProgram(
                """
                variant Color { red green blue }

                act main -> i32 {
                    val a = #[red, green]
                    print(len(a))
                    print(if a[0] == red { "red" } else { "other" })
                    val b = #[blue, red, green]
                    print(if b[0] == blue { "blue" } else { "other" })
                    print(len(b))
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }

    /** 限定名三形态:值引用(Color.red)/构造(Opt.some(c))/模式(Color.circle(x) 与 Result.ok/err)。 */
    @Test
    fun qualifiedNameForms() {
        assertEquals(
            "100\n7\n-1\n0\n",
            runProgram(
                """
                variant Color { red green blue }
                variant Opt { some(Color) none }

                fun pick(o: Opt) -> i32 {
                    return match o {
                        Opt.some(x) => if x == Color.green { 100 } else { 200 }
                        Opt.none => 300
                    }
                }

                fun fromResult(r: Result[i32, string]) -> i32 {
                    return match r {
                        Result.ok(n) => n
                        Result.err(_) => -1
                    }
                }

                act main() -> i32 {
                    print(pick(Opt.some(Color.green)))
                    print(fromResult(Result.ok(7)))
                    print(fromResult(Result.err("x")))
                    val c: Color = Color.red
                    print(if c == red { 0 } else { 1 })
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }

    /** 循环构造/丢弃:flat 载荷槽无 rc 动作,压力循环验证无泄漏/无双重释放(ASan 由 LlvmSanitizerTest 覆盖)。 */
    @Test
    fun flatVariantPayloadChurn() {
        assertEquals(
            "0\n",
            runProgram(
                """
                variant Color { red green blue }
                variant Opt { some(Color) none }

                act main -> i32 {
                    var i = 0
                    var total = 0
                    while i < 1000 {
                        val o = some(if i % 2 == 0 { red } else { green })
                        total = total + match o { some(x) => if x == green { 1 } else { 0 } none => 0 }
                        i = i + 1
                    }
                    print(if total == 500 { 0 } else { 1 })
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }
}
