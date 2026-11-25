package lumos

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * 变体成员的全局唯一约束放松（批次 4）：跨类型同名成员合法。
 *
 * - 限定名（Type.member）是消歧权威：表达式/构造/模式三语法位；
 * - 模式位裸名天然无歧义（scrutinee 类型已约束，按类型解析）；
 * - 表达式位裸名在多值时报错（点名限定名）；唯一时兼容（过渡期警告）。
 */
class VariantNamespaceTest : LumosTest() {
    @Test
    fun sameMemberAcrossTypesViaQualifiedName() {
        assertEquals(
            "100\n200\n0\n1\n",
            runProgram(
                """
                variant Color { red, green, blue }
                variant Light { red, off }

                act main() -> i32 {
                    val c: Color = Color.red
                    val l: Light = Light.red
                    print(if c == Color.red { 100 } else { 900 })
                    print(if l == Light.red { 200 } else { 900 })
                    print(if c == Color.green { 1 } else { 0 })
                    print(if l == Light.off { 0 } else { 1 })
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun sameMemberMatchPatternsResolveByScrutineeType() {
        assertEquals(
            "10\n20\n30\n40\n",
            runProgram(
                """
                variant A { tag(i32), none }
                variant B { tag(i32), none }

                act main() -> i32 {
                    // 模式位裸名:scrutinee 类型已约束,同名成员按类型解析。
                    print(match A.tag(10) { tag(n) => n none => 0 })
                    print(match B.tag(20) { tag(n) => n none => 0 })
                    // 限定模式:跨类型同名的显式消歧(成员归属校验)。
                    print(match A.tag(30) { A.tag(n) => n A.none => 0 _ => -1 })
                    print(match B.none { B.tag(n) => n B.none => 40 _ => -1 })
                    return 0
                }
                """.trimIndent(),
            ),
        )
    }

    @Test
    fun bareNameAmbiguityInExpressionRequiresQualification() {
        // 跨类型同名成员的裸名引用(表达式位)被拒——限定名是唯一消歧路径。
        this run """
        variant A { tag(i32), none }
        variant B { tag(i32), none }
        act main() -> i32 {
            val x = tag(1)
            return 0
        }
        """ compile "同名于多个类型"
    }

    @Test
    fun sameTypeDuplicateMembersStillRejected() {
        this run """
        variant A { tag(i32), tag(i32) }
        act main() -> i32 { return 0 }
        """ compile "重复的变体 tag"
    }
}
