package lumos

import kotlin.test.Test

/**
 * 契约层基座(§15.2-15.5):声明/身份铸造/集合代数/实现/双形态调用/歧义纪律。
 * 泛型约束([T: C])与实现集 ⊇ 需求集判定随后(Round 2)。
 */
class ContractTest : LumosTest() {
    // 方法式与限定式完全等价(§15.5);string 接收者同权。
    @Test
    fun implAndBothCallForms() = this run """
    contract Show {
        show(a: Self) -> string
    }
    struct Point { x: i32, y: i32 }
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
    """ expect "pt\npt\nstr\nstr\n"

    // 标量接收者;伪类型字面量接收者按梯子凝固后命中能力集(3.show() → i32)。
    @Test
    fun scalarReceiverAndPseudoMaterialize() = this run """
    contract Num {
        show(a: Self) -> string
    }
    fun Num.show(a: i32) -> string { return "int" }
    act main -> i32 {
        print((3).show())
        print((21 * 2).show())
        print(Num.show(7))
        return 0
    }
    """ expect "int\nint\nint\n"

    // Named :> Show:Named 集合含 Show:foo(继承身份不重算,保留铸造路径);
    // 限定式沿集合解析回铸造根的实现。
    @Test
    fun dependencyResolvesToMintingRoot() = this run """
    contract Show {
        show(a: Self) -> string
    }
    contract Named :> Show {
        name(a: Self) -> string
    }
    struct P {x: i32}
    fun Show.show(a: P) -> string { return "P-show" }
    fun Named.name(a: P) -> string { return "P-name" }
    act main -> i32 {
        val p = P#{ x: 1 }
        print(Named.show(p))
        print(Show.show(p))
        print(p.name())
        return 0
    }
    """ expect "P-show\nP-show\nP-name\n"

    // 互为超集 = 同一集合的多个名字(别名等价,合法);双向可调。
    @Test
    fun aliasCycleCondenses() = this run """
    contract A :> B { foo(a: Self) -> i32 }
    contract B :> A { bar(a: Self) -> i32 }
    struct X {v: i32}
    fun A.foo(a: X) -> i32 { return 1 }
    fun B.bar(a: X) -> i32 { return 2 }
    act main -> i32 {
        val x = X#{ v: 0 }
        print(B.foo(x))
        print(A.bar(x))
        return 0
    }
    """ expect "1\n2\n"

    @Test
    fun subsetDirectionIsSetSemantics() {
        // Small <: Big:Small 的集合不含 Big 的函数(调用按集合解析);
        // 但 Big 的能力直接登记在类型上,x.bar() 方法式照常命中。
        this run """
        contract Big {
            foo(a: Self) -> i32
            bar(a: Self) -> i32
        }
        contract Small <: Big { }
        struct X {v: i32}
        fun Big.foo(a: X) -> i32 { return 1 }
        fun Big.bar(a: X) -> i32 { return 2 }
        act main -> i32 {
            val x = X#{ v: 0 }
            print(x.bar())
            print(Big.foo(x))
            return 0
        }
        """ expect "2\n1\n"
        this run """
        contract Big { foo(a: Self) -> i32 }
        contract Small <: Big { }
        struct X {v: i32}
        fun Big.foo(a: X) -> i32 { return 1 }
        act main -> i32 { val x = X#{ v: 0 } ; print(Small.foo(x)) ; return 0 }""" compile "契约 Small 的集合里没有函数 foo"
    }

    // 需求集内同名多身份合法——组合永不失败。方法式默认一个都不选:泛型体内不带限定
    // 的调用在调用处点名;铸造根的限定式照常;同一身份经菱形继承仍是一个身份。
    @Test
    fun demandSetNameCollisionSelectsNoneByDefault() {
        val src = """
            contract A { foo(a: Self) -> i32 }
            contract B { foo(a: Self) -> i32 }
            contract C :> A, B { bar(a: Self) -> i32 }
            struct X {v: i32}
            fun A.foo(a: X) -> i32 { return 1 }
            fun B.foo(a: X) -> i32 { return 2 }
            fun C.bar(a: X) -> i32 { return 3 }
            fun g[T: C](x: T) -> i32 { return A.foo(x) * 10 + B.foo(x) + x.bar() }
            act main -> i32 {
                print(g(X#{ v: 0 }))
                return 0
            }
        """.trimIndent()
        this run src expect "15\n"
        this run src.replace("x.bar() }", "x.bar() + x.foo() }") compile
            "T 的需求集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32),方法式调用无法消歧:请用限定式(契约.函数),或用 default 为契约指定默认"
        // 以派生契约名限定:视图里没有默认,写铸造根。
        this run src.replace("print(g(X#{ v: 0 }))", "print(C.foo(X#{ v: 0 }))") compile
            "契约 C 的需求集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32),限定式请写铸造根(A.foo / B.foo)"
        // 同一身份经菱形继承:A :> B, C :> B, D :> A, C —— B:foo 只有一个身份。
        this run """
        contract B { foo(a: Self) -> i32 }
        contract A :> B { }
        contract C :> B { }
        contract D :> A, C { }
        struct X {v: i32}
        fun B.foo(a: X) -> i32 { return 1 }
        act main -> i32 { print(D.foo(X#{ v: 0 })) ; return 0 }
        """ expect "1\n"
    }

    // default 行:显式选中方法式默认的身份,其余身份用限定式;以本契约名限定也走默认。
    // 具体类型上的方法式调用仍走能力集纪律(不借契约的默认)。
    @Test
    fun defaultLineSelectsMethodStyleIdentity() {
        val src = """
            contract A { foo(a: Self) -> i32 }
            contract B { foo(a: Self) -> i32 }
            contract C :> A, B {
                default foo = B.foo
            }
            struct X {v: i32}
            fun A.foo(a: X) -> i32 { return 1 }
            fun B.foo(a: X) -> i32 { return 2 }
            fun g[T: C](x: T) -> i32 { return x.foo() * 10 + A.foo(x) }
            act main -> i32 {
                val x = X#{ v: 0 }
                print(g(x))
                print(C.foo(x))
                return 0
            }
        """.trimIndent()
        this run src expect "21\n2\n"
        // 泛型体内以派生契约名限定:同样走默认(B:foo)。
        this run src.replace("A.foo(x)", "C.foo(x)") expect "22\n2\n"
        this run src.replace("print(C.foo(x))", "print(x.foo())") compile
            "能力集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32),方法式调用无法消歧,请用限定式(契约.函数)"
        // 默认只管调用,不减少需求:类型仍须把两个身份都实现。
        this run src.replace("struct X {v: i32}", "struct X {v: i32}\nstruct Y {v: i32}")
            .replace("print(C.foo(x))", "print(C.foo(x))\n                print(g(Y#{ v: 0 }))") compile "需求集未满足"
    }

    // 默认沿依赖边纯传递:该名字的身份集合不变就沿用(D :> C 只加新函数);并入第三个
    // foo 后集合变了,不再传递;两个来源的默认不一致视为没有默认,本契约表态后恢复。
    @Test
    fun defaultPassesThroughOnlyWhileTheIdentitySetIsUnchanged() {
        val pre = """
            contract A { foo(a: Self) -> i32 }
            contract B { foo(a: Self) -> i32 }
            contract C :> A, B {
                default foo = A.foo
            }
            contract E { foo(a: Self) -> i32 }
            struct X {v: i32}
            fun A.foo(a: X) -> i32 { return 1 }
            fun B.foo(a: X) -> i32 { return 2 }
            fun E.foo(a: X) -> i32 { return 3 }
        """.trimIndent()
        // D :> C:纯扩展,沿用 C 的默认(A:foo)。
        this run """
            $pre
            contract D :> C { extra(a: Self) -> i32 }
            fun D.extra(a: X) -> i32 { return 0 }
            fun g[T: D](x: T) -> i32 { return x.foo() }
            act main -> i32 {
                print(g(X#{ v: 0 }))
                return 0
            }
        """.trimIndent() expect "1\n"
        // D :> C, E:并入第三个 foo,默认不再传递。
        this run """
            $pre
            contract D :> C, E { }
            fun g[T: D](x: T) -> i32 { return x.foo() }
            act main -> i32 { return 0 }
        """.trimIndent() compile
            "T 的需求集内 foo 有 3 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32, E:foo(Self) -> i32),方法式调用无法消歧"
        // D :> C, C2:C2 :> A, B 不改变 foo 的身份集合(仍是 {A:foo, B:foo})→ 沿用 C 的默认。
        this run """
            $pre
            contract C2 :> A, B { }
            contract D :> C, C2 { }
            fun g[T: D](x: T) -> i32 { return x.foo() }
            act main -> i32 {
                print(g(X#{ v: 0 }))
                return 0
            }
        """.trimIndent() expect "1\n"
        // C 指定 A:foo、C2 指定 B:foo:D 不表态就没有默认;表态后按 D 自己的。
        val both = """
            $pre
            contract C2 :> A, B {
                default foo = B.foo
            }
        """.trimIndent()
        this run """
            $both
            contract D :> C, C2 { }
            fun g[T: D](x: T) -> i32 { return x.foo() }
            act main -> i32 { return 0 }
        """.trimIndent() compile
            "T 的需求集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32),方法式调用无法消歧"
        this run """
            $both
            contract D :> C, C2 {
                default foo = B.foo
            }
            fun g[T: D](x: T) -> i32 { return x.foo() }
            act main -> i32 {
                print(g(X#{ v: 0 }))
                return 0
            }
        """.trimIndent() expect "2\n"
    }

    // default 行的对照:右侧是两段的铸造根(根内按名唯一)、函数名与左侧一致、身份须在
    // 本契约需求集内、同名不重复;第一个词不是 default 的行不认。唯一身份的名字也可写
    // (预先钉住默认)。
    @Test
    fun defaultLineValidation() {
        fun c(body: String, extra: String = "") = """
            contract A { foo(a: Self) -> i32 }
            contract B { foo(a: Self) -> i32 }
            contract D { foo(a: Self, z: i32) -> i32 }
            $extra
            contract C :> A, B {
                $body
            }
            act main -> i32 { return 0 }
        """.trimIndent()
        this run c("default foo = Missing.foo") compile "未定义的契约 Missing(默认行)"
        this run c("default foo = D.missing") compile "契约 D 的集合里没有函数 missing(默认行)"
        this run c("default bar = A.foo") compile "默认行左侧是 bar,右侧却是 foo 的身份"
        this run c("default foo = D.foo") compile
            "D:foo(Self, i32) -> i32 不在契约 C 的需求集里(默认必须是本契约需求集内的身份)"
        this run c("default foo = A.foo\n    default foo = A.foo") compile "契约 C 内 foo 的默认重复指定"
        this run c("default foo = x.A.foo") compile "默认行 foo = x.A.foo 第一版是 契约.函数 两段(铸造根)"
        // 根内有同名多身份:要写能唯一确定身份的铸造根。
        this run c("default foo = C2.foo", extra = "contract C2 :> A, B { }") compile
            "契约 C2 内 foo 有 2 个身份,默认行要写能唯一确定的铸造根(A.foo / B.foo)"
        // 第一个词不是 default:按文本不认。
        this run c("prefer foo = A.foo") compile "契约内的默认行写作 default 名字 = 契约.函数(收到 \"prefer foo = …\")"
        // 唯一身份的名字:写了也不报错,方法式照常。
        this run """
        contract S { show(a: Self) -> string }
        contract N :> S {
            default show = S.show
        }
        struct X {v: i32}
        fun S.show(a: X) -> string = "x"
        fun g[T: N](v: T) -> string = v.show()
        act main -> i32 { print(g(X#{ v: 0 })) ; return 0 }
        """ expect "x\n"
    }

    // 约束组合 [T: A + B] 是匿名的需求集,同一条规则:并集里唯一就能用;同名多身份只从
    // "该名字的身份集合与并集相同"的来源契约接默认;接不到就用限定式或定义具名契约。
    @Test
    fun constraintCombinationUsesTheSameRule() {
        val pre = """
            contract A {
                foo(a: Self) -> i32
                baz(a: Self) -> i32
            }
            contract B { foo(a: Self) -> i32 }
            contract C :> A, B {
                default foo = B.foo
            }
            struct X {v: i32}
            fun A.foo(a: X) -> i32 { return 1 }
            fun B.foo(a: X) -> i32 { return 2 }
            fun A.baz(a: X) -> i32 { return 4 }
        """.trimIndent()
        val main = """
            act main -> i32 {
                print(g(X#{ v: 0 }))
                return 0
            }
        """.trimIndent()
        // [T: A + B]:foo 两个身份,没有来源能做主——用限定式。
        this run "$pre\nfun g[T: A + B](x: T) -> i32 { return A.foo(x) * 10 + B.foo(x) + x.baz() }\n$main" expect "16\n"
        this run "$pre\nfun g[T: A + B](x: T) -> i32 { return x.foo() }\n$main" compile
            "T 的需求集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32),方法式调用无法消歧"
        // [T: A + B + C]:C 的 foo 身份集合与并集相同,接它的默认(B:foo)。
        this run "$pre\nfun g[T: A + B + C](x: T) -> i32 { return x.foo() }\n$main" expect "2\n"
        // [T: A + C]:A 的 foo 只有一个身份(不是并集),不接;C 的接。
        this run "$pre\nfun g[T: A + C](x: T) -> i32 { return x.foo() }\n$main" expect "2\n"
    }

    // 实现的限定路径必须唯一确定身份:派生契约名下有同名多身份时写铸造根(写了默认
    // 也不行——默认只管调用,不管实现的是谁)。
    @Test
    fun implThroughCollidedDerivedNameRejected() {
        this run """
        contract A { foo(a: Self) -> i32 }
        contract B { foo(a: Self) -> i32 }
        contract C :> A, B {
            default foo = A.foo
        }
        struct X {v: i32}
        fun C.foo(a: X) -> i32 { return 1 }
        act main -> i32 { return 0 }
        """ compile "契约 C 的需求集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32),实现请写铸造根的路径(A.foo / B.foo)"
    }

    @Test
    fun capabilityCollisionCoexistsButMethodCallNamed() {
        // 能力集纪律:碰撞身份可共存(跨契约同名实现正当),方法式点名并指向限定式。
        val src = """
            contract A { foo(a: Self) -> i32 }
            contract B { foo(a: Self) -> i32 }
            struct X {v: i32}
            fun A.foo(a: X) -> i32 { return 1 }
            fun B.foo(a: X) -> i32 { return 2 }
            act main -> i32 {
                val x = X#{ v: 1 }
                print(A.foo(x))
                print(B.foo(x))
                return 0
            }
        """.trimIndent()
        this run src expect "1\n2\n"
        this run src.replace("print(A.foo(x))", "print(x.foo())") compile "能力集内 foo 有 2 个身份(A:foo(Self) -> i32, B:foo(Self) -> i32),方法式调用无法消歧,请用限定式"
    }

    @Test
    fun implementationShapeErrors() {
        this run """
        contract A { foo(a: Self, b: i32) -> i32 }
        struct X {v: i32}
        fun A.foo(a: X, b: i64) -> i32 { return 1 }
        act main -> i32 { return 0 }""" compile "实现签名与契约声明不一致"
        this run """
        contract A { foo(a: Self) -> i32 }
        struct X {v: i32}
        fun A.foo(a: X) -> i32 { return 1 }
        fun A.foo(a: X) -> i32 { return 2 }
        act main -> i32 { return 0 }""" compile "已实现 A:foo(Self) -> i32(重复实现)"
        this run """
        contract A { foo(a: Self) -> i32 }
        struct X {v: i32}
        fun A.bar(a: X) -> i32 { return 1 }
        act main -> i32 { return 0 }""" compile "契约 A 的集合里没有函数 bar"
        this run "contract A { foo(a: i32) -> i32 }\nact main -> i32 { return 0 }" compile "契约函数 foo 的签名不含 Self,与实现类型无关联(请用普通函数)"
    }

    @Test
    fun qualifiedCallNeedsExistingImpl() {
        this run """
        contract A { foo(a: Self) -> i32 }
        struct X {v: i32}
        act main -> i32 { print(A.foo(X#{ v: 0 })) ; return 0 }
        """ compile "X 未实现 A:foo(Self) -> i32(限定式调用需要既有实现)"
    }

    @Test
    fun dependencyAndPathErrors() {
        this run "contract A :> Missing { foo(a: Self) -> i32 }\nact main -> i32 { return 0 }" compile "未定义的契约 Missing(依赖 :>)"
        this run """
        contract A { foo(a: Self) -> i32 }
        struct X {v: i32}
        fun a.b.c(a: X) -> i32 { return 1 }
        act main -> i32 { return 0 }""" compile "限定实现第一版是 契约.函数 两段(更长路径预留给命名空间)"
        this run "fun Unknown.foo(a: i32) -> i32 { return 1 }\nact main -> i32 { return 0 }" compile "未定义的契约 Unknown"
    }

    // Self 定位三形态:首参数(方法形态)/其他参数位(按该位实参定位)/仅返回位(构造,期望定位)。
    @Test
    fun selfPositioningForms() = this run """
    contract Pick { pick(a: i32, b: Self) -> bool }
    contract Make { from_i32(x: i32) -> Self }
    contract Show { show(a: Self) -> string }
    struct Point { x: i32, y: i32 }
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
    """ expect "1\n0\n7\npt\n"

    @Test
    fun selfPositioningErrors() {
        // 零 Self:与实现类型无关联;非首 Self 方法式点名;构造无期望点名。
        this run "contract B { helper(x: i32) -> i32 }\nact main -> i32 { return 0 }" compile "契约函数 helper 的签名不含 Self,与实现类型无关联(请用普通函数)"
        this run """
        contract Pick { pick(a: i32, b: Self) -> bool }
        struct Point {x: i32}
        fun Pick.pick(a: i32, b: Point) -> bool = b.x > a
        act main -> i32 {
            val p = Point#{ x: 5 }
            print(p.pick(3))
            return 0
        }
        """ compile "能力集内 pick 的 Self 不在接收者位,方法式调用不可用,请用限定式"
        this run """
        contract Make { from_i32(x: i32) -> Self }
        struct Point {x: i32}
        fun Make.from_i32(x: i32) -> Point = Point#{ x: x }
        act main -> i32 { print(Make.from_i32(7).x) ; return 0 }
        """ compile "构造形态(返回 Self),限定式调用需要期望类型定位实现"
    }

    // ----- 泛型约束(§15.1 定位:约束 = 需求集;分派方式是实现策略) -----

    // 泛型体内方法式/构造形态的符号化分派;对象类型逐实例(string/Point 各自解析实现)。
    @Test
    fun constrainedDispatchAllForms() = this run """
    contract Show { show(a: Self) -> string }
    contract Make { from_i32(x: i32) -> Self }
    struct Point { x: i32, y: i32 }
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
    """ expect "pt\nstr\n7\n"

    // 约束参数嵌套传递:外层实例化的类型替换沿嵌套调用传递,
    // 内层分派按具体类型解析(曾经的 AnyObj 归约丢失分派信息,已豁免)。
    @Test
    fun nestedConstrainedDispatch() = this run """
    contract Show { show(a: Self) -> string }
    struct Point {x: i32}
    fun Show.show(a: Point) -> string = "pt"
    fun announce[T: Show](v: T) -> string = v.show()
    fun outer[T: Show](v: T) -> string = announce(v)
    act main() -> i32 { print(outer(Point#{ x: 1 })) ; return 0 }
    """ expect "pt\n"

    @Test
    fun unsatisfiedConstraintNamed() = this run """
    contract Show { show(a: Self) -> string }
    struct Q {v: i32}
    fun announce[T: Show](v: T) -> string = v.show()
    act main() -> i32 { print(announce(Q#{ v: 1 })) ; return 0 }
    """ compile "类型 Q 未实现 Show:show(Self) -> string(约束 T 的需求集未满足)"

    @Test
    fun nestedGenericConstraintIsRevalidatedAfterConcreteization() = this run """
    contract Show { show(a: Self) -> string }
    struct Q {v: i32}
    fun requireShow[T: Show](v: T) -> i32 { return 1 }
    fun outer[T](v: T) -> i32 { return requireShow(v) }
    act main() -> i32 { print(outer(Q#{ v: 1 })) ; return 0 }
    """ compile "类型 Q 未实现 Show:show(Self) -> string(约束 T 的需求集未满足)"

    @Test
    fun nestedInheritedConstraintAcceptsConcreteType() = this run """
    contract Show { show(a: Self) -> string }
    struct Point {x: i32}
    fun Show.show(a: Point) -> string = "pt"
    fun requireShow[T: Show](v: T) -> string = v.show()
    fun outer[T](v: T) -> string = requireShow(v)
    act main() -> i32 { print(outer(Point#{ x: 1 })) ; return 0 }
    """ expect "pt\n"

    // T: Named 的需求集 = Named 集合(⊇ Show:show,铸造身份保留)——体内可调 show。
    @Test
    fun dependencyTransitiveDemand() = this run """
    contract Show { show(a: Self) -> string }
    contract Named :> Show { name(a: Self) -> string }
    struct Point {x: i32}
    fun Show.show(a: Point) -> string = "pt"
    fun Named.name(a: Point) -> string = "pt-name"
    fun describe[T: Named](v: T) -> string = v.show() + "/" + v.name()
    act main() -> i32 { print(describe(Point#{ x: 1 })) ; return 0 }
    """ expect "pt/pt-name\n"

    // ----- 完整性体检第二轮:组合盲区矩阵 -----

    // 归属类型矩阵:定长数组/标量族(u8/f64/bool/char)全部可作能力接收者。
    @Test
    fun receiverKindMatrix() = this run """
    contract Tag { tag(a: Self) -> string }
    fun Tag.tag(a: [i32, 3]) -> string = "arr3"
    fun Tag.tag(a: u8) -> string = "u8"
    fun Tag.tag(a: f64) -> string = "f64"
    fun Tag.tag(a: bool) -> string = "bool"
    fun Tag.tag(a: char) -> string = "char"
    act main() -> i32 {
        val arr: [i32, 3] = #[1, 2, 3]
        print(arr.tag())
        print((7'u8).tag())
        print((2.5).tag())
        print(true.tag())
        print(('x).tag())
        return 0
    }
    """ expect "arr3\nu8\nf64\nbool\nchar\n"

    // 契约函数名撞内建(len):方法式走能力集、裸调走内建、UFCS 函数体内也走能力集。
    @Test
    fun builtinNameConflictLayers() = this run """
    contract Len2 { len(a: Self) -> i32 }
    struct W {v: i32}
    fun Len2.len(a: W) -> i32 = 77
    fun get(a: W) -> i32 = a.len()
    act main() -> i32 {
        val w = W#{ v: 1 }
        print(w.len())
        print(len("abc"))
        print(get(w))
        return 0
    }
    """ expect "77\n3\n77\n"

    // 契约签名返回 Self or E:深位 Self(Or 内嵌)检测/替换、构造形态归属提取、
    // or 的期望透传(成功类型穿给左侧调用定位实现)。
    @Test
    fun torEContractReturnAndOrExpectation() = this run """
    contract Make2 { make(s: string) -> Self or CastErr }
    struct Q {v: i32}
    fun Make2.make(s: string) -> Q or CastErr = Q#{ v: 1 }
    act main() -> i32 {
        val q: Q = Make2.make("x") or Q#{ v: 0 }
        print(q.v)
        return 0
    }
    """ expect "1\n"

    // 同名普通函数与能力集并行:无该能力的类型走普通 UFCS;有能力的方法式先命中契约。
    @Test
    fun plainUfcsCoexistsWithCapabilities() = this run """
    contract C { tag(a: Self) -> string }
    struct X {v: i32}
    fun C.tag(a: X) -> string { return "cap" }
    fun tag(a: string) -> string { return "plain" }
    act main -> i32 {
        val x = X#{ v: 0 }
        print(x.tag())
        print("s".tag())
        return 0
    }
    """ expect "cap\nplain\n"
}
