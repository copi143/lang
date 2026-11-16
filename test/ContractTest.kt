package lumos

import kotlin.test.Test

/**
 * 契约层基座(§15.2-15.5):声明/身份铸造/集合代数/实现/双形态调用/歧义纪律。
 * 泛型约束([T: C])与实现集 ⊇ 需求集判定随后(Round 2)。
 */
class ContractTest : LumosTest() {
    @Test
    fun implAndBothCallForms() {
        // 方法式与限定式完全等价(§15.5);string 接收者同权。
        runs(
            """
            contract Show {
                show(a: Self) -> string
            }
            struct Point { x: i32 y: i32 }
            fun Show.show(a: Point) -> string { return "pt" }
            fun Show.show(a: string) -> string { return "str" }
            act main -> i32 {
                val p = Point#{ x: 1, y: 2 }
                print(p.show())
                print(Show.show(p))
                print("hi".show())
                print(Show.show("hi"))
                return 0
            }
            """.trimIndent(),
            "pt\npt\nstr\nstr\n",
        )
    }

    @Test
    fun scalarReceiverAndPseudoMaterialize() {
        // 标量接收者;伪类型字面量接收者按梯子凝固后命中能力集(3.show() → i32)。
        runs(
            """
            contract Num {
                show(a: Self) -> string
            }
            fun Num.show(a: i32) -> string { return "int" }
            act main -> i32 {
                print(3.show())
                print((21 * 2).show())
                print(Num.show(7))
                return 0
            }
            """.trimIndent(),
            "int\nint\nint\n",
        )
    }

    @Test
    fun dependencyResolvesToMintingRoot() {
        // Named :> Show:Named 集合含 Show:foo(继承身份不重算,保留铸造路径);
        // 限定式沿集合解析回铸造根的实现。
        runs(
            """
            contract Show {
                show(a: Self) -> string
            }
            contract Named :> Show {
                name(a: Self) -> string
            }
            struct P { x: i32 }
            fun Show.show(a: P) -> string { return "P-show" }
            fun Named.name(a: P) -> string { return "P-name" }
            act main -> i32 {
                val p = P#{ x: 1 }
                print(Named.show(p))
                print(Show.show(p))
                print(p.name())
                return 0
            }
            """.trimIndent(),
            "P-show\nP-show\nP-name\n",
        )
    }

    @Test
    fun aliasCycleCondenses() {
        // 互为超集 = 同一集合的多个名字(别名等价,合法);双向可调。
        runs(
            """
            contract A :> B { foo(a: Self) -> i32 }
            contract B :> A { bar(a: Self) -> i32 }
            struct X { v: i32 }
            fun A.foo(a: X) -> i32 { return 1 }
            fun B.bar(a: X) -> i32 { return 2 }
            act main -> i32 {
                val x = X#{ v: 0 }
                print(B.foo(x))
                print(A.bar(x))
                return 0
            }
            """.trimIndent(),
            "1\n2\n",
        )
    }

    @Test
    fun subsetDirectionIsSetSemantics() {
        // Small <: Big:Small 的集合不含 Big 的函数(调用按集合解析);
        // 但 Big 的能力直接登记在类型上,x.bar() 方法式照常命中。
        runs(
            """
            contract Big {
                foo(a: Self) -> i32
                bar(a: Self) -> i32
            }
            contract Small <: Big { }
            struct X { v: i32 }
            fun Big.foo(a: X) -> i32 { return 1 }
            fun Big.bar(a: X) -> i32 { return 2 }
            act main -> i32 {
                val x = X#{ v: 0 }
                print(x.bar())
                print(Big.foo(x))
                return 0
            }
            """.trimIndent(),
            "2\n1\n",
        )
        assertDiagnostic(
            "contract Big { foo(a: Self) -> i32 }\ncontract Small <: Big { }\n" +
                "struct X { v: i32 }\nfun Big.foo(a: X) -> i32 { return 1 }\n" +
                "act main -> i32 { val x = X#{ v: 0 } ; print(Small.foo(x)) ; return 0 }",
            "契约 Small 的集合里没有函数 foo",
        )
    }

    @Test
    fun demandSetAmbiguityNamedAtDeclaration() {
        // 需求集纪律:同名双身份在声明处报错(经依赖继承为同一身份则豁免)。
        assertDiagnostic(
            """
            contract A { foo(a: Self) -> i32 }
            contract B { foo(a: Self) -> i32 }
            contract C :> A, B { bar(a: Self) -> i32 }
            act main -> i32 { return 0 }
            """.trimIndent(),
            "契约 C 的需求集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32)",
        )
        // 同一身份经菱形继承豁免:A :> B, C :> B, D :> A, C —— B:foo 只有一个身份。
        runs(
            """
            contract B { foo(a: Self) -> i32 }
            contract A :> B { }
            contract C :> B { }
            contract D :> A, C { }
            struct X { v: i32 }
            fun B.foo(a: X) -> i32 { return 1 }
            act main -> i32 { print(D.foo(X#{ v: 0 })) ; return 0 }
            """.trimIndent(),
            "1\n",
        )
    }

    @Test
    fun capabilityCollisionCoexistsButMethodCallNamed() {
        // 能力集纪律:碰撞身份可共存(跨契约同名实现正当),方法式点名并指向限定式。
        val src = """
            contract A { foo(a: Self) -> i32 }
            contract B { foo(a: Self) -> i32 }
            struct X { v: i32 }
            fun A.foo(a: X) -> i32 { return 1 }
            fun B.foo(a: X) -> i32 { return 2 }
            act main -> i32 {
                val x = X#{ v: 1 }
                print(A.foo(x))
                print(B.foo(x))
                return 0
            }
        """.trimIndent()
        runs(src, "1\n2\n")
        assertDiagnostic(
            src.replace("print(A.foo(x))", "print(x.foo())"),
            "能力集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32),方法式调用无法消歧,请用限定式",
        )
    }

    @Test
    fun implementationShapeErrors() {
        assertDiagnostic(
            "contract A { foo(a: Self, b: i32) -> i32 }\nstruct X { v: i32 }\n" +
                "fun A.foo(a: X, b: i64) -> i32 { return 1 }\nact main -> i32 { return 0 }",
            "实现签名与契约声明不一致",
        )
        assertDiagnostic(
            "contract A { foo(a: Self) -> i32 }\nstruct X { v: i32 }\n" +
                "fun A.foo(a: X) -> i32 { return 1 }\nfun A.foo(a: X) -> i32 { return 2 }\n" +
                "act main -> i32 { return 0 }",
            "已实现 A:foo(Self) -> i32(重复实现)",
        )
        assertDiagnostic(
            "contract A { foo(a: Self) -> i32 }\nstruct X { v: i32 }\n" +
                "fun A.bar(a: X) -> i32 { return 1 }\nact main -> i32 { return 0 }",
            "契约 A 的集合里没有函数 bar",
        )
        assertDiagnostic(
            "contract A { foo(a: i32) -> i32 }\nact main -> i32 { return 0 }",
            "契约函数 foo 的签名不含 Self,与实现类型无关联(请用普通函数)",
        )
    }

    @Test
    fun qualifiedCallNeedsExistingImpl() {
        assertDiagnostic(
            "contract A { foo(a: Self) -> i32 }\nstruct X { v: i32 }\n" +
                "act main -> i32 { print(A.foo(X#{ v: 0 })) ; return 0 }",
            "X 未实现 A:foo(Self) -> i32(限定式调用需要既有实现)",
        )
    }

    @Test
    fun dependencyAndPathErrors() {
        assertDiagnostic(
            "contract A :> Missing { foo(a: Self) -> i32 }\nact main -> i32 { return 0 }",
            "未定义的契约 Missing(依赖 :>)",
        )
        assertDiagnostic(
            "contract A { foo(a: Self) -> i32 }\nstruct X { v: i32 }\n" +
                "fun a.b.c(a: X) -> i32 { return 1 }\nact main -> i32 { return 0 }",
            "限定实现第一版是 契约.函数 两段(更长路径预留给命名空间)",
        )
        assertDiagnostic(
            "fun Unknown.foo(a: i32) -> i32 { return 1 }\nact main -> i32 { return 0 }",
            "未定义的契约 Unknown",
        )
    }

    @Test
    fun selfPositioningForms() {
        // Self 定位三形态:首参数(方法形态)/其他参数位(按该位实参定位)/仅返回位(构造,期望定位)。
        runs(
            """
            contract Pick { pick(a: i32, b: Self) -> bool }
            contract Make { from_i32(x: i32) -> Self }
            contract Show { show(a: Self) -> string }
            struct Point { x: i32 y: i32 }
            fun Pick.pick(a: i32, b: Point) -> bool = b.x > a
            fun Make.from_i32(x: i32) -> Point = Point#{ x: x, y: 0 }
            fun Show.show(a: Point) -> string = "pt"
            act main -> i32 {
                val p = Point#{ x: 5, y: 0 }
                print(Pick.pick(3, p))
                print(Pick.pick(9, p))
                val q: Point = Make.from_i32(7)
                print(q.x)
                print(p.show())
                return 0
            }
            """.trimIndent(),
            "1\n0\n7\npt\n",
        )
    }

    @Test
    fun selfPositioningErrors() {
        // 零 Self:与实现类型无关联;非首 Self 方法式点名;构造无期望点名。
        assertDiagnostic(
            "contract B { helper(x: i32) -> i32 }\nact main -> i32 { return 0 }",
            "契约函数 helper 的签名不含 Self,与实现类型无关联(请用普通函数)",
        )
        assertDiagnostic(
            """
            contract Pick { pick(a: i32, b: Self) -> bool }
            struct Point { x: i32 }
            fun Pick.pick(a: i32, b: Point) -> bool = b.x > a
            act main -> i32 {
                val p = Point#{ x: 5 }
                print(p.pick(3))
                return 0
            }
            """.trimIndent(),
            "能力集内 pick 的 Self 不在接收者位,方法式调用不可用,请用限定式",
        )
        assertDiagnostic(
            """
            contract Make { from_i32(x: i32) -> Self }
            struct Point { x: i32 }
            fun Make.from_i32(x: i32) -> Point = Point#{ x: x }
            act main -> i32 { print(Make.from_i32(7).x) ; return 0 }
            """.trimIndent(),
            "构造形态(返回 Self),限定式调用需要期望类型定位实现",
        )
    }

    // ----- 泛型约束(§15.1 定位:约束 = 需求集;分派方式是实现策略) -----

    @Test
    fun constrainedDispatchAllForms() {
        // 泛型体内方法式/构造形态的符号化分派;对象类型逐实例(string/Point 各自解析实现)。
        runs(
            """
            contract Show { show(a: Self) -> string }
            contract Make { from_i32(x: i32) -> Self }
            struct Point { x: i32 y: i32 }
            fun Show.show(a: Point) -> string = "pt"
            fun Show.show(a: string) -> string = "str"
            fun Make.from_i32(x: i32) -> Point = Point#{ x: x, y: 0 }
            fun announce[T: Show](v: T) -> string = v.show()
            fun build[T: Make](n: i32) -> T = Make.from_i32(n)
            act main() -> i32 {
                print(announce(Point#{ x: 1, y: 2 }))
                print(announce("hey"))
                val q: Point = build(7)
                print(q.x)
                return 0
            }
            """.trimIndent(),
            "pt\nstr\n7\n",
        )
    }

    @Test
    fun nestedConstrainedDispatch() {
        // 约束参数嵌套传递:外层实例化的类型替换沿嵌套调用传递,
        // 内层分派按具体类型解析(曾经的 AnyObj 归约丢失分派信息,已豁免)。
        runs(
            """
            contract Show { show(a: Self) -> string }
            struct Point { x: i32 }
            fun Show.show(a: Point) -> string = "pt"
            fun announce[T: Show](v: T) -> string = v.show()
            fun outer[T: Show](v: T) -> string = announce(v)
            act main() -> i32 { print(outer(Point#{ x: 1 })) ; return 0 }
            """.trimIndent(),
            "pt\n",
        )
    }

    @Test
    fun unsatisfiedConstraintNamed() {
        assertDiagnostic(
            """
            contract Show { show(a: Self) -> string }
            struct Q { v: i32 }
            fun announce[T: Show](v: T) -> string = v.show()
            act main() -> i32 { print(announce(Q#{ v: 1 })) ; return 0 }
            """.trimIndent(),
            "类型 Q 未实现 Show:show(Self) -> string(约束 T 的需求集未满足)",
        )
    }

    @Test
    fun nestedGenericConstraintIsRevalidatedAfterConcreteization() {
        assertDiagnostic(
            """
            contract Show { show(a: Self) -> string }
            struct Q { v: i32 }
            fun requireShow[T: Show](v: T) -> i32 { return 1 }
            fun outer[T](v: T) -> i32 { return requireShow(v) }
            act main() -> i32 { print(outer(Q#{ v: 1 })) ; return 0 }
            """.trimIndent(),
            "类型 Q 未实现 Show:show(Self) -> string(约束 T 的需求集未满足)",
        )
    }

    @Test
    fun nestedInheritedConstraintAcceptsConcreteType() {
        runs(
            """
            contract Show { show(a: Self) -> string }
            struct Point { x: i32 }
            fun Show.show(a: Point) -> string = "pt"
            fun requireShow[T: Show](v: T) -> string = v.show()
            fun outer[T](v: T) -> string = requireShow(v)
            act main() -> i32 { print(outer(Point#{ x: 1 })) ; return 0 }
            """.trimIndent(),
            "pt\n",
        )
    }

    @Test
    fun dependencyTransitiveDemand() {
        // T: Named 的需求集 = Named 集合(⊇ Show:show,铸造身份保留)——体内可调 show。
        runs(
            """
            contract Show { show(a: Self) -> string }
            contract Named :> Show { name(a: Self) -> string }
            struct Point { x: i32 }
            fun Show.show(a: Point) -> string = "pt"
            fun Named.name(a: Point) -> string = "pt-name"
            fun describe[T: Named](v: T) -> string = v.show() + "/" + v.name()
            act main() -> i32 { print(describe(Point#{ x: 1 })) ; return 0 }
            """.trimIndent(),
            "pt/pt-name\n",
        )
    }

    // ----- 完整性体检第二轮:组合盲区矩阵 -----

    @Test
    fun receiverKindMatrix() {
        // 归属类型矩阵:定长数组/标量族(u8/f64/bool/char)全部可作能力接收者。
        runs(
            """
            contract Tag { tag(a: Self) -> string }
            fun Tag.tag(a: [3]i32) -> string = "arr3"
            fun Tag.tag(a: u8) -> string = "u8"
            fun Tag.tag(a: f64) -> string = "f64"
            fun Tag.tag(a: bool) -> string = "bool"
            fun Tag.tag(a: char) -> string = "char"
            act main() -> i32 {
                val arr: [3]i32 = #[1, 2, 3]
                print(arr.tag())
                print((7'u8).tag())
                print((2.5).tag())
                print(true.tag())
                print(('x).tag())
                return 0
            }
            """.trimIndent(),
            "arr3\nu8\nf64\nbool\nchar\n",
        )
    }

    @Test
    fun builtinNameConflictLayers() {
        // 契约函数名撞内建(len):方法式走能力集、裸调走内建、UFCS 函数体内也走能力集。
        runs(
            """
            contract Len2 { len(a: Self) -> i32 }
            struct W { v: i32 }
            fun Len2.len(a: W) -> i32 = 77
            fun get(a: W) -> i32 = a.len()
            act main() -> i32 {
                val w = W#{ v: 1 }
                print(w.len())
                print(len("abc"))
                print(get(w))
                return 0
            }
            """.trimIndent(),
            "77\n3\n77\n",
        )
    }

    @Test
    fun torEContractReturnAndOrExpectation() {
        // 契约签名返回 Self or E:深位 Self(Or 内嵌)检测/替换、构造形态归属提取、
        // or 的期望透传(成功类型穿给左侧调用定位实现)。
        runs(
            """
            contract Make2 { make(s: string) -> Self or CastErr }
            struct Q { v: i32 }
            fun Make2.make(s: string) -> Q or CastErr = Q#{ v: 1 }
            act main() -> i32 {
                val q: Q = Make2.make("x") or Q#{ v: 0 }
                print(q.v)
                return 0
            }
            """.trimIndent(),
            "1\n",
        )
    }

    @Test
    fun plainUfcsCoexistsWithCapabilities() {
        // 同名普通函数与能力集并行:无该能力的类型走普通 UFCS;有能力的方法式先命中契约。
        runs(
            """
            contract C { tag(a: Self) -> string }
            struct X { v: i32 }
            fun C.tag(a: X) -> string { return "cap" }
            fun tag(a: string) -> string { return "plain" }
            act main -> i32 {
                val x = X#{ v: 0 }
                print(x.tag())
                print("s".tag())
                return 0
            }
            """.trimIndent(),
            "cap\nplain\n",
        )
    }
}
