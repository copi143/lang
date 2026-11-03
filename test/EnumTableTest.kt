package lumos

import kotlin.test.Test
import kotlin.test.assertFailsWith
import lumos.diag.CompileError

/** 表 enum：声明语法、静态检查（表头/标注/唯一性/列值）与值和 match 复用 flat variant 通道。 */
class EnumTableTest : LumosTest() {
    @Test
    fun enumKeywordIsTableOnly() {
        // enum 关键字专属表形态;tagged union 一律 variant(过渡期 (VARIANT | ENUM) 兼容已删除)。
        assertFailsWith<CompileError> {
            Compiler().emitLlvm("enum Err { bad } act main -> i32 { return 0 }")
        }
    }

    @Test
    fun tableRowsWorkAsVariantsAndMatch() {
        runs(
            """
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
            """.trimIndent(),
            "1\n2\n",
        )
    }

    @Test
    fun repeatableColumnAllowsDuplicateValues() {
        runs(
            """
            enum E {
              [name: enum, cat: i32 repeatable],
              [A, 1],
              [B, 1],
            }

            act main -> i32 {
                print(match A { A => 10 B => 20 })
                return 0
            }
            """.trimIndent(),
            "10\n",
        )
    }

    @Test
    fun explicitUniqueAttributeIsAccepted() {
        runs(
            """
            enum E {
              [name: enum, code: i32 unique],
              [A, 1]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "",
        )
    }

    @Test
    fun headerMustStartWithNameEnum() {
        assertDiagnostic(
            """
            enum E {
              [tag: enum, code: i32],
              [A, 1]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "表头第一列必须是 name: enum",
        )
    }

    @Test
    fun nameColumnNameIsReserved() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, name: i32],
              [A, 1]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "name 列由 variant 名称保留",
        )
    }

    @Test
    fun duplicateColumnIsRejected() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32, code: i32],
              [A, 1, 2]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "重复的列 code",
        )
    }

    @Test
    fun indexColumnMustBeUnique() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32 repeatable index],
              [A, 1]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "index 列必须唯一",
        )
    }

    @Test
    fun defaultUniqueRejectsDuplicateValues() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, 200],
              [B, 200]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "列 code 默认唯一",
        )
    }

    @Test
    fun rowArityMismatchIsRejected() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32, flag: bool],
              [A, 1, true],
              [B, 2]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "行 B 的列数与表头不一致",
        )
    }

    @Test
    fun columnValueTypeMismatchIsRejected() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, "x"]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "列 code 的值必须是匹配类型的编译期字面量",
        )
    }

    @Test
    fun nonLiteralColumnValueIsRejected() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, n]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "列 code 的值必须是匹配类型的编译期字面量",
        )
    }

    @Test
    fun duplicateRowNameIsRejected() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1],
              [A, 2]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "重复的变体 A",
        )
    }

    @Test
    fun duplicateTypeNameIsRejected() {
        assertDiagnostic(
            """
            variant E { a }
            enum E {
              [name: enum, code: i32],
              [A, 1]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "重复的类型 E",
        )
    }

    @Test
    fun unknownColumnAttributeIsRejected() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32 sort],
              [A, 1]
            }

            act main -> i32 { return 0 }
            """.trimIndent(),
            "未知列标注 sort",
        )
    }

    @Test
    fun columnAccessNameTypeAndStr() {
        runs(
            """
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
                val n: name = NotFound.name
                if n == "NotFound" { print(6) } else { print(7) }
                if OK.name != NotFound.name { print(8) }
                return 0
            }
            """.trimIndent(),
            "OK\nOK\n404\nOK\n1\n2\n3\n5\n6\n8\n",
        )
    }

    @Test
    fun unknownColumnIsRejected() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1]
            }

            act main -> i32 { print(A.tag) return 0 }
            """.trimIndent(),
            "E 没有列 tag",
        )
    }

    @Test
    fun nameIsNotAssignableToString() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1]
            }

            act main -> i32 { val s: string = A.name return 0 }
            """.trimIndent(),
            "类型不匹配",
        )
    }

    @Test
    fun nameDoesNotConcatenate() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1]
            }

            act main -> i32 { print("x" + A.name) return 0 }
            """.trimIndent(),
            "期望 Str，实际 Name",
        )
    }

    @Test
    fun nameStructFieldIsRejected() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1]
            }

            struct Box { n: name }
            act main -> i32 { return 0 }
            """.trimIndent(),
            "name 字段布局尚未实现",
        )
    }
}
