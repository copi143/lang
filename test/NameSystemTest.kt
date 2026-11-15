package lumos

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 名字体系期 1:内建根(%%)与保留名制废除(docs/name-system.md)。
 * %% 路径恒指编译器内嵌物；内建裸名是预导入别名，用户同名声明 = shadow。
 */
class NameSystemTest : LumosTest() {
    @Test
    fun builtinPathsResolve() {
        // 类型位与调用位全形态；任意宽度按名生成；错误变体类型可达。
        runs(
            """
            act main() -> i32 {
                val a: %%types.num.i32 = 5
                print(%%text.len("hello"))
                val b: %%types.num.i72 = 1000000000000000000000
                print(b)
                print(%%num.max(3, 9))
                return 0
            }
            """.trimIndent(),
            "5\n1000000000000000000000\n9\n",
        )
    }

    @Test
    fun shadowingBuiltinNamesIsLegal() {
        // 保留名制废除:用户同名声明 shadow 预导入别名——裸名走用户声明,
        // 真内建经 %% 路径恒可达(曾经"重复的类型/函数(与内建同名)"点名)。
        runs(
            """
            struct string { v: i32 }
            fun len(x: i32) -> i32 = 42
            act main() -> i32 {
                print(len(7))
                print(%%text.len("abc"))
                val s: string = string#{ v: 1 }
                print(s.v)
                return 0
            }
            """.trimIndent(),
            "42\n3\n1\n",
        )
        // 裸名走用户声明:用户 len 只吃 i32,实参 string 是类型错(shadow 后的裸名语义)。
        assertDiagnostic(
            """
            fun len(x: i32) -> i32 = 42
            act main() -> i32 { print(len("abc")) ; return 0 }
            """.trimIndent(),
            "类型不匹配",
        )
    }

    @Test
    fun builtinPathErrors() {
        assertDiagnostic(
            "act main() -> i32 { val a: %%types.num.i032 = 1 ; return 0 }",
            "%% 路径不存在:types.num.i032",
        )
        assertDiagnostic(
            "act main() -> i32 { print(%%num.pow(2, 3)) ; return 0 }",
            "%% 路径不存在:num.pow",
        )
        // %% 路径不作值:独立表达式位点名(内建函数不是值)。
        assertDiagnostic(
            "act main() -> i32 { val f = %%text.len ; return 0 }",
            "%% 路径只在类型位与调用位可用",
        )
    }

    @Test
    fun numericNamespaceOnlyAcceptsNumericTypes() {
        // 树的形状即语义：types.num 下只能解析数值族，非数值内建名不得借道落下。
        assertDiagnostic(
            "act main() -> i32 { val a: %%types.num.bool = true ; return 0 }",
            "%% 路径不存在:types.num.bool",
        )
        assertDiagnostic(
            "act main() -> i32 { val a: %%types.num.string = \"x\" ; return 0 }",
            "%% 路径不存在:types.num.string",
        )
    }

    @Test
    fun preludeDefaultIsDocumentedForm() {
        // 默认预导入的文档化形态:每个裸名都能映射到 %% 路径(树与名录互洽)。
        val prelude = lumos.builtin.BuiltinTree.defaultPrelude
        assertTrue(prelude.containsKey("i32") && prelude["i32"] == listOf("types", "num", "i32"), prelude.toString())
        assertTrue(prelude.containsKey("string") && prelude["string"] == listOf("types", "text", "string"))
        assertTrue(prelude.containsKey("len") && prelude["len"] == listOf("text", "len"))
        assertTrue(prelude.containsKey("print") && prelude["print"] == listOf("io", "print"))
        assertTrue(prelude.containsKey("bool") && prelude["bool"] == listOf("types", "logic", "bool"))
        // 全表不变式：裸名指向的目标必须在树里真实可达（防名录/树漂移）。
        for ((bare, target) in prelude) {
            val reachable = lumos.builtin.BuiltinTree.typeAt(target) != null ||
                lumos.builtin.BuiltinTree.funcs.containsKey(target)
            assertTrue(reachable, "预导入 $bare -> ${target.joinToString(".")} 在树中不可达")
        }
    }
}
