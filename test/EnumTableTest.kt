package lumos

import lumos.entry.Compiler
import lumos.shared.diag.CompileError
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.Test

/** 表 enum：声明语法、静态检查（表头/标注/唯一性/列值）与值和 match 复用 flat variant 通道。 */
class EnumTableTest : LumosTest() {
    @Test
    fun tableRowsWorkAsVariantsAndMatch() = this run """
    enum HttpStatus {
      [name: enum, code: i32, message: string],
      [OK,         200, "OK"        ],
      [NotFound,   404, "Not Found" ],
    }

    fun label(s: HttpStatus) -> i32 {
        return match s {
            OK => 1
            NotFound => 2
        }
    }

    act main -> i32 {
        print(label(OK))
        print(label(NotFound))
        return 0
    }
    """ expect "1\n2\n"

    @Test
    fun repeatableColumnAllowsDuplicateValues() = this run """
    enum E {
      [name: enum, cat: i32 repeatable],
      [A, 1],
      [B, 1],
    }

    act main -> i32 {
        print(match A { A => 10 B => 20 })
        return 0
    }
    """ expect "10\n"

    @Test
    fun explicitUniqueAttributeIsAccepted() = this run """
                enum E {
                  [name: enum, code: i32 unique],
                  [A, 1],
    }

                act main -> i32 { return 0 }
    """ expect ""

    @Test
    fun headerMustStartWithNameEnum() = this run """
                enum E {
                  [tag: enum, code: i32],
                  [A, 1],
    }

                act main -> i32 { return 0 }
    """ compile "表头第一列必须是 name: enum"

    @Test
    fun nameColumnNameIsReserved() = this run """
                enum E {
                  [name: enum, name: i32],
                  [A, 1],
    }

                act main -> i32 { return 0 }
    """ compile "name 列由 variant 名称保留"

    @Test
    fun duplicateColumnIsRejected() = this run """
                enum E {
                  [name: enum, code: i32, code: i32],
                  [A, 1, 2],
    }

                act main -> i32 { return 0 }
    """ compile "重复的列 code"

    @Test
    fun indexColumnMustBeUnique() = this run """
                enum E {
                  [name: enum, code: i32 repeatable index],
                  [A, 1],
    }

                act main -> i32 { return 0 }
    """ compile "index 列必须唯一"

    @Test
    fun defaultUniqueRejectsDuplicateValues() = this run """
                enum E {
                  [name: enum, code: i32],
                  [A, 200],
                  [B, 200],
    }

                act main -> i32 { return 0 }
    """ compile "列 code 默认唯一"

    @Test
    fun rowArityMismatchIsRejected() = this run """
                enum E {
                  [name: enum, code: i32, flag: bool],
                  [A, 1, true],
                  [B, 2],
    }

                act main -> i32 { return 0 }
    """ compile "行 B 的列数与表头不一致"

    @Test
    fun columnValueTypeMismatchIsRejected() = this run """
                enum E {
                  [name: enum, code: i32],
                  [A, "x"],
    }

                act main -> i32 { return 0 }
    """ compile "列 code 的值必须是匹配类型的编译期字面量"

    @Test
    fun nonLiteralColumnValueIsRejected() = this run """
                enum E {
                  [name: enum, code: i32],
                  [A, n],
    }

                act main -> i32 { return 0 }
    """ compile "列 code 的值必须是匹配类型的编译期字面量"

    @Test
    fun duplicateRowNameIsRejected() = this run """
                enum E {
                  [name: enum, code: i32],
                  [A, 1],
                  [A, 2],
    }

                act main -> i32 { return 0 }
    """ compile "重复的变体 A"

    @Test
    fun duplicateTypeNameIsRejected() = this run """
                variant E {a}
                enum E {
                  [name: enum, code: i32],
                  [A, 1],
    }

                act main -> i32 { return 0 }
    """ compile "重复的类型 E"

    @Test
    fun unknownColumnAttributeIsRejected() = this run """
                enum E {
                  [name: enum, code: i32 sort],
                  [A, 1],
    }

                act main -> i32 { return 0 }
    """ compile "未知列标注 sort"

    @Test
    fun columnAccessNameTypeAndStr() = this run """
    enum HttpStatus {
      [name: enum, code: i32, message: string],
      [OK,         200, "OK"        ],
      [NotFound,   404, "Not Found" ],
    }

    fun pick(s: HttpStatus) -> i32 { return s.code }

    act main -> i32 {
        print(OK.name)
        print(OK.message)
        print(pick(NotFound))
        print(str(OK.name))
        if OK.name == "OK" { print(1) }
        if OK.name == NotFound.name { print(0) } else { print(2) }
        if OK.message == "OK" { print(3) }
        if NotFound.name == OK.message { print(4) } else { print(5) }
        val n: string = NotFound.name
        if n == "NotFound" { print(6) } else { print(7) }
        if OK.name != NotFound.name { print(8) }
        return 0
    }
    """ expect "OK\nOK\n404\nOK\n1\n2\n3\n5\n6\n8\n"

    @Test
    fun unknownColumnIsRejected() = this run """
                enum E {
                  [name: enum, code: i32],
                  [A, 1],
    }

                act main -> i32 { print(A.tag) ; return 0 }
    """ compile "E 没有列 tag"

    @Test
    fun nameAssignsToString() = this run """
                enum E {
                  [name: enum, code: i32],
                  [A, 1],
    }

                act main -> i32 { val s: string = A.name ; print(s) ; return 0 }
    """ expect "A\n"

    @Test
    fun nameConcatenates() = this run """
                enum E {
                  [name: enum, code: i32],
                  [A, 1],
    }

                act main -> i32 { print("x" + A.name) ; return 0 }
    """ expect "xA\n"

    @Test
    fun nameStructFieldWorks() = this run """
                enum E {
                  [name: enum, code: i32],
                  [A, 1],
    }

                struct Box {n: string}
                act main -> i32 { print(Box#{n: A.name}.n) ; return 0 }
    """ expect "A\n"

    @Test
    fun nameAliasWarnsAndResolvesToString() {
        // name 软淘汰:别名解析为 string 并给迁移警告。
        val c = Compiler()
        c.emitLlvm(
            """
            enum E { [name: enum, code: i32], [A, 1] }
            act main -> i32 { val n: name = A.name ; return 0 }
            """.trimIndent(),
        )
        assertTrue(c.warnings.any { it.message.contains("name 类型已并入 string") }, "别名警告缺失: ${c.warnings}")
    }
}
