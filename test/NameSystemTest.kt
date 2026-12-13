package lumos

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * 名字体系期 1:内建根(%%)与保留名制废除(docs/name-system.md)。
 * %% 路径恒指编译器内嵌物；内建裸名是预导入别名，用户同名声明 = shadow。
 */
class NameSystemTest : LumosTest() {
    @Test
    // 类型位与调用位全形态；任意宽度按名生成；错误变体类型可达。
    fun builtinPathsResolve() = this run """
    act main() -> i32 {
        val a: %%types.num.i32 = 5
        print(%%text.len("hello"))
        val b: %%types.num.i72 = 1000000000000000000000
        print(b)
        print(%%num.max(3, 9))
        return 0
    }
    """ expect "5\n1000000000000000000000\n9\n"

    @Test
    fun shadowingBuiltinNamesIsLegal() {
        // 保留名制废除:用户同名声明 shadow 预导入别名——裸名走用户声明,
        // 真内建经 %% 路径恒可达(曾经"重复的类型/函数(与内建同名)"点名)。
        this run """
        struct string {v: i32}
        fun len(x: i32) -> i32 = 42
        act main() -> i32 {
            print(len(7))
            print(%%text.len("abc"))
            val s: string = string#{ v: 1 }
            print(s.v)
            return 0
        }
        """ expect "42\n3\n1\n"
        // 裸名走用户声明:用户 len 只吃 i32,实参 string 是类型错(shadow 后的裸名语义)。
        this run """
        fun len(x: i32) -> i32 = 42
        act main() -> i32 { print(len("abc")) ; return 0 }
        """ compile "类型不匹配"
    }

    @Test
    // 错误 variant 路径全员可达(名录派生;MapErr 曾经缺席树)。
    fun builtinErrorPathsResolve() = this run """
    act main() -> i32 {
        val c: %%types.err.CastErr = CastErr.overflow
        val p: %%types.err.ParseErr = ParseErr.invalid
        val m: %%types.err.MapErr = MapErr.missing
        print(0)
        return 0
    }
    """ expect "0\n"

    @Test
    fun builtinPathErrors() {
        this run "act main() -> i32 { val a: %%types.num.i032 = 1 ; return 0 }" compile "%% 路径不存在:types.num.i032"
        this run "act main() -> i32 { print(%%num.pow(2, 3)) ; return 0 }" compile "%% 路径不存在:num.pow"
        // %% 路径不作值:独立表达式位点名(内建函数不是值)。
        this run "act main() -> i32 { val f = %%text.len ; return 0 }" compile "%% 路径只在类型位与调用位可用"
    }

    @Test
    fun preludeDirectPathsUsableAsFunctionValues() {
        // prelude 直连函数(@runtime(%%path))是普通 Lumos 函数:值位可作
        // 函数值(与内建树函数的"不作值"纪律相对;34edea5 的契约——
        // CheckExpr 值位分支曾漏查 pathFuns,把 %%text.upper 误报路径不存在)。
        this run """
            fun twice(f: fun(string) -> string, s: string) -> string = f(f(s))

            fun upper(s: string) -> string = "MINE"

            act main() -> i32 {
                print(upper("ab"))
                print(%%text.upper("ab"))
                print(twice(%%text.upper, "ab"))
                print(%%text.trim("  x  "))
                return 0
            }
        """ expect "MINE\nAB\nAB\nx\n"
        // 对照:内建树函数(%%text.len)仍不作值——既有纪律不被 prelude 面破坏。
        this run "act main() -> i32 { val f = %%text.len ; return 0 }" compile "%% 路径只在类型位与调用位可用"
        // 不存在的 prelude 路径仍点名不存在(错误文案不退化)。
        this run "act main() -> i32 { val f = %%text.nope ; return 0 }" compile "%% 路径不存在:text.nope"
    }

    @Test
    fun numericNamespaceOnlyAcceptsNumericTypes() {
        // 树的形状即语义：types.num 下只能解析数值族，非数值内建名不得借道落下。
        this run "act main() -> i32 { val a: %%types.num.bool = true ; return 0 }" compile "%% 路径不存在:types.num.bool"
        this run "act main() -> i32 { val a: %%types.num.string = \"x\" ; return 0 }" compile "%% 路径不存在:types.num.string"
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

    @Test
    // qualifiedName 统一为 `(PP | CC)? NAME (DOT NAME)*`：不允许根前缀的声明位、模式位与构造位由 AstBuilder 清晰点名。
    fun unifiedQualifiedNameValidatesPrefixesByPosition() {
        this run "fun ::foo() -> i32 { return 0 }\nact main -> i32 { return 0 }" compile "函数声明名不能带 :: 前缀"
        this run "val %%x = 1\nact main -> i32 { return 0 }" compile "常量声明名不能带 %% 前缀"
        this run "struct A { x: i32 }\nimpl ::A { val k = 1 }\nact main -> i32 { return 0 }" compile "impl 块的类型名不能带 :: 前缀"
        this run "use m = lib.foo\nact main -> i32 { return 0 }" compile "use 路径必须是字符串或全局根路径"
        this run "act main -> i32 { val a: %%types.num.i32[i32] = 1 ; return 0 }" compile "内建路径 %%types.num.i32 不接受类型实参"
        this run "act main -> i32 { val x = %%types.num.i32#{ a: 1 } ; return 0 }" compile "内建路径 %%types.num.i32 不能作为结构体构造"
        this run """
            variant V { a }
            act main -> i32 {
                val x = V.a
                return match x {
                    ::V.a => 1
                }
            }
        """ compile "模式暂不支持 :: 根路径前缀"
        this run """
            struct S { a: i32 }
            act main -> i32 {
                val s = S#{ a: 1 }
                return match s {
                    ::S#{ a: 1 } => 1
                    _ => 0
                }
            }
        """ compile "struct 模式暂不支持 :: 根路径前缀"
    }
}
