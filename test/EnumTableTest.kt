package lang

import kotlin.test.Test

/** 表 enum：声明语法、静态检查（表头/标注/唯一性/列值）与值和 match 复用 flat variant 通道。 */
class EnumTableTest : LangTest() {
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
    fun columnAccessIsNotImplementedYet() {
        assertDiagnostic(
            """
            enum E {
              [name: enum, code: i32],
              [A, 1]
            }

            act main -> i32 { print(A.code) return 0 }
            """.trimIndent(),
            "表 enum 列访问第一版未实现",
        )
    }
}
