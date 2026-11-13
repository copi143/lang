# 语法核心修订提案：跨语言比较与组合取舍

状态：研究提案，部分实现；各项实现状态见下文更新。调研日期：2026-10-02。

实现更新：第 4.5 节的立即处理调用契约、普通 Result 和 wrap 已有首版实现，另支持 Result 的显式构造、上下文类型推导与 match 解包。当前语法、兼容性及未实现范围见 [Result 使用说明](result.md)。第 7.1 节的字符/字符串条目已定案实现，见 [字符与字符串操作](char-ops.md)。本提案其余扩展仍未全部实现。

术语更新：本语言的 tagged union 声明关键字已由 `enum` 改为 `variant`（诊断会提示迁移），数据表形式的 `enum` 另见 [enum 数据表](enum-table.md)。下文示例与表格中的本语言 `enum` 一律读作 `variant`；对他家语言的指称不变。

本提案基于文末官方文档及语言项目维护的资料，比较 Rust、Swift、Kotlin、Go、Zig、OCaml、TypeScript、Python、C++、Koka 的相关设计。覆盖的是与本项目有关的设计维度，不是所有语言的完整排名。跨语言事实与本项目建议分开陈述；建议并不意味着来源语言采用了完全相同的规则。

## 1. 目标与判断标准

建议定位：**面向应用与数据处理的静态编译语言，普通数据默认具有值语义，支持受控原地更新，以明确的类型、效果和错误边界构建可组合程序。** 延续现有后端和自动内存管理路线。实时、无堆分配、内核开发不作为第一版承诺。

希望结合的优势是：读写直观、错误可组合、数据建模准确、局部推理容易、实现有优化空间。它们之间存在代价，不能同时保证任意共享可变图、无 GC、无借用限制、零复制及简单编译器。

选择规则：

1. 一项核心机制应解决一类问题，并可与其他机制组合。
2. 求值顺序、失败路径、别名和生命周期必须定义，不能只给 EBNF。
3. 能由可靠展开规则表达的便利写法放在语法糖层。
4. 容器、算法、I/O、格式化尽量使用标准库；其所需的类型和资源保证仍由核心提供。
5. 先保证实现语义正确，再决定 COW、move、栈分配和函数特化。

## 2. 代表性语言对比

| 来源 | 值得借鉴的机制 | 本项目的采用方式 | 代价与不照搬的部分 |
|---|---|---|---|
| Rust [R1][R2] | 有效引用、借用排他性、带约束泛型、实现一致性 | 对原地写回检查重叠访问；泛型在定义处检查；不让局部引用逃逸 | Rust 的 `&mut` 是独占借用，与当前允许多个 `mut` 别名不等价；普通值暂不要求显式生命周期 |
| Swift [S1][S2] | struct/enum 值语义，集合 COW，inout 访问排他性 | 语义复制与物理复制分离；显式标记写回参数 | Swift 值里仍可含 class 引用；本提案普通值域限制更强。排他性也不是自动事务回滚 |
| Kotlin [K1] | 显式空性、短路访问、稳定变量上的类型收窄 | 默认无空值；使用 `Option<T>`，便利访问以后降到 match | Kotlin 的 `val` 不等于深不可变。本项目不能用这个词形推导相同语义 |
| Go [G1] | 小接口、显式错误检查、defer、统一格式化 | 小型 API、显式清理、确定的格式化工具 | 不采用所有容器共享可写的语义；`(value, error)` 可同时携带两者，与二选一 Result 不同 |
| Zig [Z1] | 错误联合、try/catch、编译期执行、defer/errdefer | 一个 Result 机制；传播是展开；编译期与运行期分开 | 不引入完整 comptime 元编程，也不要求普通程序显式传 allocator |
| OCaml [O1] | 代数数据类型、模式匹配、参数多态、Option/Result | struct + enum + 函数是主要建模工具；穷尽检查 | 第一版不用高阶类型推断、自动柯里化和隐式异常传播 |
| TypeScript [T1] | 判别联合、控制流收窄、never 支持穷尽推理 | 对 enum 分支精确绑定载荷；引入 `Never` | 不采用 `any`、隐式真值转换或复杂条件类型作为核心 |
| Python [P1] | 清晰的迭代协议、with 资源作用域 | `for-in` 与资源作用域有明确展开目标 | 不采用动态属性/猴子补丁；资源清理不隐式吞掉错误 |
| C++ [C1] | RAII、资源责任明确、抽象成本意识 | 内存回收与文件/锁清理分离；资源不能当普通可复制数据 | 不采用完整构造/析构/复制重载体系；零成本需要证据，不能一概承诺 |
| Koka [E1] | 小而可组合的核心、效果类型、RC 与复用分析 | 效果进入函数类型；值语义支撑 RC 消减与原地复用 | 完整效果行、多态处理器、续延实现成本高，暂缓引入 |

参考材料的性质也不同：Go Effective Go 明示没有完整覆盖后来的泛型；C++ Core Guidelines 是指导而非 ISO 规范；Zig master 是滚动参考。这里只使用实际查阅到的机制，不据此推断所有版本行为。

## 3. 四层架构

| 层 | 负责什么 | 例子 |
|---|---|---|
| 语义核心 | 有效程序、求值、状态与控制流 | 类型、作用域、写回、效果、匹配、返回、清理 |
| 表面语法 | 用户直接书写的稳定形式 | `fun`、`var`、`match`、`T or E` |
| 标准库 | 在核心上定义的可复用能力 | Option/Result、Vec、Map、Eq 字典、I/O、迭代器 |
| 实现策略 | 不改变可观察行为的实现 | flat/boxed、COW、RC、GC、move、内联、特化 |

标准库类型也可能由编译器识别，例如 Result 的未处理诊断。称其为库类型不等于编译器对其毫无规则。资源作用域能展开成调用，也不意味着其防逃逸保证是普通函数自动具备的。

## 4. 建议保留的最小语义核心

### 4.1 类型与数据

保留名义类型：两个同形但不同名称的 struct 仍是不同类型。组合类型包括：

```text
bool, i32, i64, u8, f64, char, string
Unit, Never
struct、enum、(T, U)、一般类型应用 Name[T, U]
fun(T, var U) -> R
act(T, var U) -> R
```

其他整数宽度按后端支持扩充，不让词法上可写 `i123` 自动等于已经支持。函数参数与具名函数返回类型显式声明；省略返回类型仅表示 `Unit`。局部绑定和 lambda 结果使用局部推断。泛型参数在声明中显式列出，不根据函数体偷偷泛化可变局部。

```text
struct Point {
    x: i32
    y: i32
}

enum Option[T] { none, some(T) }
enum Result[T, E] { ok(T), err(E) }
enum Shape { circle(f64), rectangle((f64, f64)) }
```

建议变体使用限定名：`Option::some(3)`、`Shape::circle(2.0)`。未限定的模式名字只表示绑定，消除“新增一个 enum 变体改变既有模式含义”的风险。第一版不做隐式变体导入。这里的泛型 `variant` 仍是设计目标；当前实现只有泛型函数与泛型 struct（`fun f[T]` / `struct S[T]`），泛型 variant 尚未实现。

`Unit` 只有值 `()`；`Never` 没有值，描述 return、fail、break 等不正常落到下一表达式的路径。它不等于 `Unit`。

普通值可递归包含其他普通值，构成有限树或共享 DAG；递归类型后端可插入间接表示，不必把 `Box` 强加给日常源码。安全值域不提供能构造可变引用环的操作；循环状态图属于后续共享状态扩展。

### 4.2 绑定和布局完全分离

```text
val a = Point#{ x: 1, y: 2 }
var b = a
b.x = 9
// a.x 仍为 1
```

`val` 不可重绑定，也不能经该路径修改值；`var` 可以。对普通值，这条规则跨标量、enum、struct、集合及其嵌套字段一致。flat 是布局事实，不是免于遵守绑定规则的类型类别。

复制普通值在语义上产生独立副本；物理上可共享缓冲。最后使用点 move 是不可观察的优化，不使合法性依赖优化开关。外部资源与共享状态句柄不是普通值，不能无条件套用这条复制规则。

### 4.3 写回参数

沿用 `var` 参数，建议调用点同步标注：

```text
fun increment(var x: i32) -> Unit {
    x = x + 1
}

var n = 1
increment(var n)
```

这是一个写回协议：读取调用前值、计算新值、正常成功返回时提交。不规定先复制还是原地执行。

第一阶段只允许可静态识别的局部根绑定作为写回实参；字段和索引写回在能证明路径不重叠后再开放。`f(var x, var x)` 一律拒绝。同一根同时作为普通实参和写回实参也暂拒绝，以简化借用保活规则；显式 `val old = x; f(old, var x)` 可表达读取旧副本的意图。

调用的普通实参从左到右求值，每个一次；发现与已保留写回位置冲突的后续实参计算，报错。整个调用包含后续实参求值、函数执行及提交，分析不能只检查 callee 的函数体。运行时 COW 缓冲相同不等于源语言中同一写回位置。

当返回契约为 `T or E` 或返回类型为 `Result[T,E]` 时，所有 `var` 参数在外层 `ok` 路径一起提交，在外层 `err` 路径全部不提交，包括嵌套普通值的修改。此保证统一适用于 `fun`/`act`，与 `mut` 或 I/O 已经发生的效果无关。嵌套 Result 不自动压平，内部错误不改变外层成功判定。这是本项目自己的事务式写回选择，不能归因于 Swift 或 Rust。

### 4.4 效果与错误正交

建议保留两种运行期函数颜色，但修正定义：

| 函数 | 允许的可观察变化 | 允许返回 `T or E` / Result |
|---|---|---|
| `fun` | 仅签名明确列出的 `var` 输出，以及返回值 | 是 |
| `act` | 上述变化，加 I/O、共享状态访问等外部效果 | 是 |

`fun` 可以分配、修改局部普通值、递归及失败；不能读时钟、随机源、可变全局状态或共享状态。`fun` 没有隐式外部效果，但带 `var` 的 `fun` 不是严格意义的纯函数。只有没有外部写回的 `fun` 才适合进一步按输入快照理解为纯计算；也不承诺终止或永不 trap。

`fun` 可提升为相同参数模式和结果类型的 `act` 函数值；反向不行。提升不改变写回保证。高阶函数的参数类型带颜色：`map` 接受 `fun(T)->U`；需要效果的遍历使用 `act` 版本。先接受两个 API，等真实需求出现再引入效果多态。

### 4.5 立即处理契约与普通 Result

本节根据讨论修订：**`Result[T,E]` 是可存储的数据类型；返回位置的 `T or E` 是要求调用方立即处理的函数返回契约；`wrap` 将本次调用的结果显式转换成普通 Result。** 两者可以采用相同的运行时表示，但不是类型别名，不能在静态检查中无条件互换。

显式结果构造为 `Result::ok(v)` / `Result::err(e)`。根据再次讨论，成功返回保留**自动包装**，与现有实现一致：`return v` 中 v 已与整个返回结果类型相同时直接返回；只有它等于成功载荷类型时才自动包装一层 ok；两者都不匹配是类型错误，不做猜测。成功类型本身也是 Result 的嵌套歧义由"整类型精确匹配优先"消除：返回 `Result[T,E] or E2` 的函数对 `Result[T,E]` 值原样返回，想要嵌套包装才须显式构造。`Result::ok`/`Result::err` 是对普通 Result 的显式构造与匹配手段，不是成功返回的必经仪式。立即处理要求施加在调用表达式上，不禁止被调用函数在自身函数体中构造普通 Result。

```text
enum ParseError { invalid, negative }

fun check(n: i32) -> i32 or ParseError {
    if n < 0 { fail ParseError::negative }
    return n
}

fun check_result(n: i32) -> Result[i32, ParseError] {
    return wrap check(n)
}
```

`check` 要求每个调用点作出处理决定；`check_result` 则把结果作为普通数据交给调用方。`fail e` 展开为返回 `Result::err(e)`，只能用于返回 `T or E` 或 `Result[T,E]` 的函数，错误类型须匹配；两种签名采用相同的写回成功/失败判定。

#### 4.5.1 调用方的使用规则

“立即”是静态表达式约束，不是时间限制，也不要求写在同一物理行。返回 `T or E` 的调用必须先由 `or` 恢复/传播，或由 `wrap` 封装，才能进入普通值上下文。括号不改变要求。

| 写法 | `f` 返回 `T or E` | `f` 返回 `Result[T,E]` |
|---|---|---|
| `val r = f()` | 非法 | 合法 |
| `consume(f())` | 非法 | 参数类型匹配时合法 |
| `return f()` | 非法，不隐式传播 | 返回类型/契约匹配时合法 |
| `match f() { ... }` | 非法，先写 `match (wrap f())` | 合法 |
| `f() or fallback` | 合法，得到 T | 合法，得到 T |
| `f() or fail` | 外层允许传播且错误类型匹配时合法 | 同左 |
| `wrap f()` | 合法，得到 `Result[T,E]` | 非法，拒绝冗余 wrap |
| 单独 `f()` | 非法 | 受普通 Result 未处理诊断约束 |

合法的处理与嵌套组合：

```text
val a = check(3) or 0
val b = check(3) or e => recover(e)
val c = check(3) or fail
val d = check(3) or e => fail convert_error(e)
val saved = wrap check(3)
print(check(3) or 0)
queue.push(wrap check(3))
```

`or` 同时接受立即处理型调用和普通 Result，含义统一为成功取值、失败执行右侧。左侧只求值一次；第一版右侧类型为成功类型 T 或 Never，不自动把 `T`、`Result[T,E]`、不同 E 混成一个推断规则。要返回替代 Result，先按需 wrap，再明确写 match。裸 `or fail` 传播原错误；`or fail e` 用新错误替换后传播，不进行隐式错误类型转换。

#### 4.5.2 wrap 的语义

```text
val saved = wrap check(3)        // 现在执行，保存成功或错误结果
val n = saved or 0              // 稍后使用同一套 or 规则处理
val task = { -> wrap check(3) } // 调用 task 时才执行 check
```

`wrap` 的操作数是返回 `T or E` 的调用（允许括号分组）；调用求值一次，成功封装为 ok，失败封装为 err。它不推迟执行、不吞掉错误、不增加一层嵌套 Result，也不撤销已有副作用。共享运行时表示时通常无需额外分配，但不固定 ABI 或承诺所有实现零成本。

`wrap f() or d` 解析为 `(wrap f()) or d`。wrap 绑定整个调用表达式，但不吞掉外层 or、算术等运算；处理完结果后才能继续普通运算。第一版不提供对任意表达式或整个块的隐式 wrap。

#### 4.5.3 函数类型与泛型必须保留契约

```text
fun(string) -> i32 or ParseError
fun(string) -> Result[i32, ParseError]
```

这两个函数类型不同，不隐式互转。`val parser = parse` 后调用 `parser(text)` 仍须立即处理。泛型实例化、高阶参数和 lambda 类型推断必须保留此区别；改变 fun/act 颜色也不得丢失契约。需要转换时，用 `check_result` 那样的显式适配器。

第一版 `T or E` 仅允许出现在函数声明或函数类型的返回位置：

```text
val parser: fun(string) -> i32 or ParseError = parse // 合法，保留 parse 的契约
val r: i32 or ParseError                    // 非法，改用 Result
Vec[i32 or ParseError]                      // 非法，改用 Vec[Result[...]]
```

返回带该契约的函数值是允许的；禁止的是把“尚未处理的一次调用结果”作为普通值保存。检查器可以内部表示待处理结果，但不将其暴露为任意可存储类型。语言表面的立即处理契约属于核心静态语义，不能在检查前当类型别名擦除。

#### 4.5.4 回滚、效果与未处理结果

`val r = wrap update(var data)` 中，update 失败仍不提交其 var 输出；wrap 只接住错误，不把失败变成成功。随后调用方是否恢复、传播或保存该 Result，不会重新决定这次调用的提交状态。

允许暂存和返回 Result，禁止静默丢弃 Result；函数退出前未使用的 Result 也是诊断。必须匹配、恢复、传播或显式交给一个处理函数。最外层无错误返回的 `main` 将错误映射为输出/退出码。这里“必须处理”是静态使用约束，不是证明业务上处理正确。

**fun/act 均可选择两种返回形式；是否必须立即处理由被调用者的返回契约决定，与调用方颜色无关。** 文件读取、网络重试、保存配置可逐层传播错误；允许传播并不表示外部效果自动回滚。该规则替代旧草案的“只有 fun 可返回错误、act 必须立即 or”。

### 4.6 Option 与空值

普通 T 不含空值。缺失用 `Option[T]` 表示；没有默认 null、无检查取值或隐式真值转换。`if` 的条件必须是 bool。

先只使用 `Option::none`、`Option::some` 和 match；`T?`、`?.`、`??` 等简写延后。Option 表示缺失，Result 表示有原因的失败，暂不让 `or` 同时服务两者。

### 4.7 控制流和模式匹配

保留块、if、match、while、return、break、continue。没有隐式 switch 穿透，赋值不是返回值表达式。

```text
fun area(s: Shape) -> f64 {
    return match s {
        Shape::circle(r) => 3.14159 * r * r
        Shape::rectangle((w, h)) => w * h
    }
}
```

match 对 enum 必须穷尽；整数等开放值域必须有兜底分支。模式绑定仅在所属分支内可见。第一版支持字面量、`_`、绑定、限定变体和元组；guard 以后加入，且 guard 不算覆盖所有该变体。

块的最后一个表达式产生值；显式分号可以丢弃其普通值并得到 Unit，但不能绕过 Result 的未处理诊断。if 作为值使用时必须有 else；仅作 Unit 语句使用可以没有 else。分支类型须相同，Never 路径不约束其他分支的正常结果类型。

### 4.8 泛型和函数值

参数多态属于核心：

```text
fun identity[T](x: T) -> T { return x }
fun map[T, U](xs: Vec[T], f: fun(T) -> U) -> Vec[U] { ... }
```

泛型定义独立检查；不允许仅靠某个实例恰好有字段/运算符就通过。类型参数默认限于普通值；状态句柄、资源、借用视图需要后续独立约束，不能偷偷进入任意 T。

第一版约束使用显式能力字典，避免同时引入 trait、impl、隐式搜索和重载：

```text
struct Eq[T] { equal: fun(T, T) -> bool }
fun same[T](a: T, b: T, eq: Eq[T]) -> bool {
    return (eq.equal)(a, b)
}
```

这是对 Rust trait / Go 小接口目的的吸收，不是复制其实现方式。后续如果引入 `where T: Eq`，要先定义字典来源、实现唯一性与冲突规则；仅隐藏参数可称糖，自动寻找哪个实现是新的语义规则。

函数值和闭包环境属于核心。沿用 `{ x: i32 -> x + 1 }`、`{ -> 1 }`，箭头不可省。第一版只捕获 val 普通值的快照，不能捕获 var/mut/资源/借用；外层 var 可先显式绑定为 val 再捕获。lambda 参数暂显式标类型，返回类型由所有 return 路径与尾表达式共同确定。

构造或传递 act 函数值不等于执行 act。一个 fun 可以构造仅捕获普通值的 act 闭包，调用它才需要 act 上下文。此规则修订旧 lambda 草案的“fun 中不能构造 act lambda”；结果是否为 Result 不再决定 lambda 的颜色。

#### 4.8.1 return 与 leave：lambda 体内的两级退出

修订本节及旧 lambda 草案中的 return 规则：**`return [e]` 永远从具名函数返回**，无论写在具名函数体还是 lambda 里。

- 在 lambda 里写 `return e`，目标是词法外层最近的具名函数；第一版不允许跨多层指定目标。`return e` 的类型须满足该具名函数的返回类型，含 T or E 契约与立即处理规则；`fail` 语义不变。
- lambda 自身的提前退出用新关键字 **`leave [e]`**：`leave e` 以 e 为 lambda 返回值，`leave` 无值仅当返回类型为 Unit。尾表达式仍是正常出口；`leave` 与 `break` 是并列的本层控制流。
- 非局部 return 的静态前提是**目标帧必然存活**：带 `return` 的 lambda 只能作为实参传给具名高阶函数，且该形参不得逃逸；设计上可由调用点完整内联实现，展开后 return 即外层 return。lambda 可被存储（val 绑定、struct 字段、跨文件）时构成独立函数体，只能 `leave` 退出，写 `return` 报编译错误。默认 LLVM 后端以静态逃逸检查加显式结果传播实现同一可观察语义，并在传播路径上完成清理和目标 `var` 参数写回；已降级的 C 实验性对照后端仍用运行时跳转，其边界行为见 [Lambda 与函数值规定](lambda.md)。
- 语法骨架相应增补：`statement ::= ... | "leave" [expr] SEP`。

## 5. `mut`：保留语义，但划出扩展边界

现有 `mut` 表示可共享的可变别名，不是 Rust 式唯一可变引用。若改成独占借用，会改变现有程序的含义；本提案不把这种替换伪装为优化。

推荐将其放入显式状态扩展，而非普通值核心：

- `mut a = Point#{ ... }` 创建共享可变对象；`mut b = a` 是同一对象的别名，写入即时可见。
- 它们只在 act 中创建、读取、修改和传给 mut 参数；不得作为普通 val/var 对象实参或普通值字段保存。读取标量字段得到值允许。
- 普通值与状态之间只允许显式快照/复制转换。禁止 `val b = a` 悄悄共享 mut 对象；快照操作本身是 act。
- 第一阶段只允许局部及调用期间的状态别名，状态对象载荷为普通值；不允许逃逸闭包、状态字段相互引用及循环图。
- 状态别名可重绑定到其他同型状态对象；重绑定本身不改变旧对象，也不改变其他别名的指向。mut 参数第一版只借用对象、不能替换调用方绑定；需要替换绑定另行设计，避免与 var 混淆。
- mut 不享受 Result 失败回滚；act 返回 err 之前发生的共享状态写入保留。

这比现有宽泛“同对象不能同时 mut 与 val/var”更容易检查，但也更限制状态结构。若未来需要任意图，应选择受控状态区域、循环回收或专用图容器，并重新评估成本。单线程多别名允许不等于线程安全；并发扩展必须另定传递/同步规则。

Swift/Rust 提供的启发是精确定义访问持续时间和冲突，不是要求本语言同时拥有两套含义相反的 mut。

## 6. 编译期、资源与指针

### 6.1 `def` 是阶段约束

保留 def 常量和 def 函数，但将其与运行期 fun/act 效果轴分开。def 调用在编译期执行，实参须编译期已知；不能获得运行时状态或 I/O。运行期可读取已算好的常量。

第一阶段 def 可调用内建纯函数表（`CoreEval` 的 `builtinEvalHandlers` 处理器表：len/abs/min/max、字符串与数组操作等）；用户 `fun` 仍不开放，后续可加入满足编译期约束的 fun。需要执行步数/递归/内存预算，超限是编译错误。不把优化器常量折叠当作 def 的实现契约，也不立即让普通类型成为任意编译期程序的返回值。

### 6.2 资源清理是核心保证，便利语法可以是糖

RC 释放内存不等于在正确时间关闭文件、释放锁。资源应采用作用域管理，借鉴 Python with、Go/Zig defer 和 C++ RAII 的责任边界。

建议首个资源版本只提供作用域内不可逃逸句柄：获得成功后，所有正常控制流退出（包括 return、fail、break）都执行一次清理，嵌套资源逆序清理。不能复制为独立所有者、保存到外部、返回或捕获；作用域本身确保句柄生存。清理不得改变待返回的结果或再次 fail；可能失败的 flush/提交必须在离开前显式调用。

清理原语可在核心 IR 表示为 `scope(acquire, body, cleanup)`，具体 `with` 表面语法待资源 API 一起确定。进程 abort/OOM/外部强杀不承诺清理。以后支持资源转移需要新的拥有权规则，不能声称加一个 defer 关键字就已经具备 RAII 安全性。

### 6.3 指针是独立的系统扩展

不把 `[T]` 同时当“原始地址”和“永远有效的安全引用”。建议低层地址用 `Addr[T]`，读写需要 unsafe/FFI 扩展；安全视图应携带作用域和只读/可写能力。

pin 只保证地址稳定，不能单独证明对象存活、对齐、初始化和无冲突访问。取得可写地址前必须建立普通值的独立性；作用域内禁止 COW 替换、扩容、移动、释放及地址逃逸。只允许已审查的 FFI 包装调用，不能因为被 pin 就信任任意 C 函数。

核心语义不得依赖类型最终位于栈、region 或堆。第一版先不暴露可存储的安全借用引用类型，因此也无需立即引入用户可书写的 lifetime 参数。

## 7. 标准库与表示的边界

### 7.1 容器与字符串

建议使用 `Vec[T]` 表示拥有元素的动态值序列；借用视图另命名 `View[T]`，固定数组保留 `[N]T`。现有 `[]i32` 实际承担拥有型 COW 数组，而原注释称其为 `{pointer,len}` slice，两种语义不应继续混用。

迁移时可暂把 `[]T` 作为 Vec[T] 的兼容简写，并明确废弃日程；它不得同时表示无所有权视图。Map、Set、List 是库类型，不增加独立控制流。

`char` 表示 Unicode 标量值、`string` 表示合法 Unicode 文本的建议已定案并实现：字符串不提供可写整数下标，读下标与迭代以标量为单位，字节通过 `bytes()` 独立副本访问，`len(string)` 的单位固定为标量个数。构造入口全部校验 UTF-8，非法编码 trap。当前行为与测试清单见 [字符与字符串操作](char-ops.md)；字素簇库 API 仍未实现，需要单独设计。旧的下标写入模型已移除，相关示例（`caesar`、`infix`、`rpn` 等）已随本次迁移一并改写。

### 7.2 数值与相等

有符号整数溢出、除零、越界在所有构建模式下均定义为 trap；可恢复版本使用 checked 库函数返回 Result，显式 wrapping 操作提供模运算。任何后端都不能把源语言有定义的情况降为宿主语言的未定义行为。

类型间不做一般隐式数值转换；字面量可按期望类型检查。无损转换可显式 as，可能丢失信息的转换使用 checked/truncate 等不同 API。具体浮点舍入与转换边界需补完整规则后开放。

`==` 对可比较普通值按结构/内容比较；浮点遵循 IEEE 比较（NaN 不自等），不能据此自动满足数学等价关系约束。函数、资源、mut 对象默认不支持内容相等；业务身份用显式 ID。哈希集合要求相等与 hash 一致，不能把任意浮点或可变对象默认当安全键。

## 8. 模块与名字

**本章已由 [名字体系](name-system.md) 接管(设计定稿,期 1/2 已实施)**:四根模型
(内建根 `%%`/全局根 `::`/文件根/预导入)、builtin 与 std 的分界(内建不可替换,
标准是 `::std` 下的普通可替换依赖包,无 core/alloc 式分层)、依赖清单与别名纪律、
保留名制废除。文件即模块、pub 可见性、循环导入拒绝、同一文件只装载一次、
入口 main 归属等装载语义保持本章原有裁定。

方法式调用的解析纪律不变:先查接收者类型的能力集(契约方法式,命中必须唯一),
未命中再落 UFCS(`x.f(a)` 展开为 `f(x,a)`),不同时隐式尝试类方法、扩展方法与
函数字段;调用函数字段明确写 `(x.f)(a)`。同一作用域函数名唯一,不做一般重载。

## 9. 语法糖的严格展开

| 表面写法 | 展开目标 | 必须保留的约束 |
|---|---|---|
| `x.f(a)` | `f(x,a)` | 相同名字解析；x 求值一次且先于 a |
| `wrap f()` | 将已检查的待处理调用结果作为普通 Result 使用 | f 仅执行一次；保留错误与提交判定 |
| `r or d` | match r 的 ok/err 分支 | r 一次，d 仅失败时计算 |
| `r or e => d` | err 分支绑定 e 后执行 d | e 只在该分支可见 |
| `r or fail` | err 分支返回原 Result 错误 | 不做隐式错误类型转换 |
| `fail e` | `return Result::err(e)` | 执行清理和不提交写回 |
| `a && b` / `a \|\| b` | 布尔分支 | 不能降成预先求值两参的普通调用 |
| `for x in xs` | 创建迭代状态 + while/match | xs 一次；结束及 break 正确清理 |
| `a += b` | 读取/计算/写回一个 place | 下标与接收者各一次，不能简单文本替换 |

普通 Vec 的 `for-in` 第一版迭代开始时的逻辑快照，每轮生成新的 val 元素绑定；遍历期间修改原 Vec 不改变本次遍历序列。范围 `a..b` 为左闭右开，边界各求值一次；递增不能在 b 到达后溢出。借用迭代、流式 I/O 迭代需独立协议，不能以同一展开掩盖差异。

错误恢复的具体展开：

```text
val x = parse(text) or e => fallback(e)

// 内部新鲜名字，不与用户绑定冲突
val $r = parse(text)
val x = match $r {
    Result::ok(v) => v
    Result::err(e) => fallback(e)
}
```

上述 `$r` 是完成立即处理检查后的内部临时值，不意味着用户可以直接绑定未处理的调用结果。`T or E` 的返回契约与普通 Result 的区别属于核心静态语义，不列为类型简写。卫生名字、短路、清理与写回顺序属于展开正确性的条件。闭包捕获、泛型实例有效性、资源防逃逸和效果检查不属于文本改写。

## 10. 核心表面语法骨架

以下是供评审的 EBNF 骨架，不是可直接替换 ANTLR 的完整语法。字面量、完整运算优先级、换行 token 和错误恢复另需词法规范。`SEP` 表示语句/成员边界；`tailExpr` 是块结束前不以显式分号丢弃的表达式。

```ebnf
program     = { declaration } EOF ;
declaration = import | ["pub"] (function | record | variant | constant) ;
import      = "use" STRING "as" NAME SEP ;
constant    = "def" NAME ":" type "=" expr SEP ;
function    = ("fun" | "act" | "def") NAME [typeParams]
              "(" [params] ")" ["->" returnSpec] block ;
typeParams  = "<" NAME {"," NAME} ">" ;
params      = param {"," param} ;
param       = ["var"] NAME ":" type ;
record      = "struct" NAME [typeParams] "{" {field SEP} "}" ;
field       = NAME ":" type ;
variant     = "enum" NAME [typeParams]
              "{" [case {"," case} [","]] "}" ;
case        = NAME ["(" type ")"] ;
returnSpec  = type ["or" type] ;
type        = atomicType ;
atomicType  = path ["<" type {"," type} ">"]
            | "(" type ")" | "(" type "," type {"," type} ")"
            | ("fun" | "act") "(" [paramTypes] ")" "->" returnSpec
            | "[" constSize "]" atomicType ;
paramTypes  = ["var"] type {"," ["var"] type} ;
path        = NAME {"::" NAME} ;
block       = "{" {statement} [tailExpr] "}" ;
statement   = ("val" | "var") NAME [":" type] "=" expr SEP
            | place "=" expr SEP | "return" [expr] SEP | "leave" [expr] SEP
            | "while" expr block | "break" SEP | "continue" SEP
            | expr SEP ;
callArg     = expr | "var" place ;
wrapExpr    = "wrap" callOperand ;
lambda      = "{" [params] "->" {statement} [tailExpr] "}" ;
match       = "match" expr "{" {pattern "=>" expr SEP} "}" ;
pattern     = "_" | literal | NAME
            | qualifiedCase ["(" pattern ")"]
            | "(" pattern "," pattern {"," pattern} ")" ;
```

其中 lambda 第一阶段把 params 限制为 val 参数；带 var 的 lambda 在写回函数值 ABI 完成后再开放。`expr` 包含调用、wrapExpr、构造、字段、下标、if、match、lambda、块和运算；`callOperand` 是调用表达式或其括号分组，另由类型检查限定为立即处理型调用。`place` 是可赋值位置，不是任意表达式。构造始终 `Type { field: expr }`，不增加 positional constructor 第二套记法。

`or` 只通过 returnSpec 引入返回契约，不在普通 type 层引入联合类型。函数返回位置按最近的函数箭头归属解析；若外层成功类型本身为函数类型，要求加括号区分，例如 `-> (fun() -> T) or E` 与 `-> fun() -> T or E`。完整解析器需落实该规则。

词法建议：保留换行边界；括号内或前一 token 明确要求后续操作数时可续行，行末 return/fail 不偷偷吞下一行表达式。裸 fail 仅作为 `or fail` 特例，普通 fail 必须带同一逻辑行的错误表达式。跨行链式调用以行尾操作符或括号明确连接；同一行多个简单语句用分号。

泛型实参不在表达式位书写：类型由约束位绑定（实参、期望位、后置 `as`）；类型位置统一写后缀方括号 `Vec[i32]`，`<` 只剩比较用途。无参函数声明仍写 `()`。完整规范还需明确 `if Name { ... }` 与 struct 构造的歧义处理；建议条件位置的直接 struct 字面量必须加括号。

mut、资源作用域、pin、unsafe、trait、并发不偷偷塞进这份最小语法骨架；它们在扩展各自定案后增加规则。

## 11. 一段组合示例

以下代码使用提案语法；Vec、push、print 属于假定的标准库 API，不是当前编译器可执行测试。

```text
enum Error { negative }

fun append_checked(var xs: Vec[i32], n: i32) -> Unit or Error {
    if n < 0 { fail Error::negative }
    push(var xs, n)
    return ()
}

act main() -> i32 {
    var xs: Vec[i32] = vec_empty()
    append_checked(var xs, 3) or e => {
        print("append failed")
        return 1
    }
    val old = xs
    append_checked(var xs, 4) or e => {
        print("append failed")
        return 1
    }
    print(len(old)) // 1
    print(len(xs))  // 2
    return 0
}
```

`vec_empty()` 的类型由变量标注 `Vec[i32]` 的期望位绑定；它与 struct 的具名字段构造使用不同名称，不引入构造器重载规则。

## 12. 与现有方案的差异及迁移成本

| 项目 | 当前方案/实现 | 提案 | 成本 |
|---|---|---|---|
| fun | 文档称“无可观察副作用”，但允许 var 写回 | “无隐式外部效果”，显式输出进入签名 | 规范与效果检查调整 |
| act 错误 | 禁止返回 T or E | 可返回立即处理型结果或普通 Result | Check、返回/清理/回滚代码与测试调整 |
| or 与 Result | 前版提案视为类型别名 | 区分返回契约和数据类型；wrap 显式封装 | 函数类型、泛型、表达式使用检查及新关键字 |
| 成功返回 | 自动包装成功值 | 保留自动包装（与现行实现一致）；显式构造仅用于普通 Result 与嵌套场景 | 无迁移；检查规则已按整类型精确匹配优先实现 |
| 写回调用 | `f(x)` 由形参决定 | `f(var x)` | AST/调用解析/所有示例迁移 |
| enum 名字 | 变体全局可见 | `Enum::case` | 名称解析与模式 AST 调整 |
| 布局 | 文档给 flat 值特殊表述 | 全部普通值共享相同语义 | 优化保持，测试覆盖表示切换 |
| 泛型 | 函数与 struct 泛型已实现（单态化 / 实例化注入），约束层 `[T: C]` 已实现 | 参数多态 + 约束 | 已落地；剩余泛型 variant、通用容器 |
| mut | 对象别名已部分实现 | 状态扩展，限制存储/逃逸 | 现有状态用例需分类核对 |
| use | 文件根/`use`/`pub`/通配/目录导入已实现；`::` 全局根与清单未实施 | 模块限定和 pub | 期 3 仍需全局根/清单装载 |
| 容器 | []i32 的 COW 拥有行为 | Vec[T] 与 View[T] 分离 | 库/API/泛型支持 |
| 闭包 | 草案用是否能构造 act 限制外层 | 构造效果与调用效果分开 | 函数值检查及捕获规则 |
| 字符串 | 已有读写和迭代 | 已定案并实现：标量单位、bytes() 字节副本、chr/str 显式构造，非法编码 trap；见 char-ops.md | 详细行为见 [字符与字符串操作](char-ops.md) |

第一步应是语义一致性，而非一次性重写所有语法：

1. **收紧现有核心。** 明确值复制、求值顺序、重叠写回、Result 回滚范围、整数/相等行为。先用现有语法建立回归测试。
2. **提高可组合性。** act 可返回错误；T or E 调用必须立即 or/wrap，普通 Result 可暂存但不可静默丢弃；完善 match 穷尽与 Never。显式 Result 构造和限定变体一起迁移。
3. **支持库抽象。** 模块/可见性、函数类型、泛型、val 捕获闭包、Vec/Option/Result 及能力字典。
4. **开放受控扩展。** 状态、资源、FFI/pin；分别建立安全规则与测试。最后考虑效果多态、接口语法糖和并发。

前两步建议在引入更多布局特化前完成；性能工作仍可独立验证，但不能依赖尚未规定的语义。

## 13. 评审与验证清单

提案落地时至少覆盖：

- 每种 flat/boxed 表示下，复制后修改对旧值不可见，包括嵌套对象。
- 非最后使用借用、多实参嵌套调用、返回实参、字段保存及失败路径不会提前释放。
- 多个 var 参数全部成功提交或全部失败保留；同根重叠拒绝。
- act 失败保留 I/O 和 mut 效果，同时不提交普通 var 输出。
- Result 恢复仅一次求值；Never 分支不导致错误的结果类型；嵌套 Result 不自动压平。
- T or E 调用直接绑定、传参、返回、匹配或丢弃均被拒绝；or/wrap 后可进入相应普通值上下文。
- 普通 Result 可以保存后使用 or；wrap 立即执行一次且不改变错误、写回和外部效果；冗余 wrap 被拒绝。
- 函数值、lambda、泛型和 fun 到 act 的提升保留立即处理契约，不能隐式转换成返回普通 Result 的函数类型。
- 变体新增触发穷尽检查；同名变体在不同 enum/module 中不冲突。
- 闭包构造与执行颜色不同；捕获资源/状态/借用被拒绝。
- 带非局部 return 的 lambda 只出现在目标帧必然存活的实参位置（当前以后端静态逃逸检查实现）；lambda 可存储时仅可 leave，return 报编译错误；leave 不改变外层帧的清理序。
- 资源在各个正常控制流出口清理一次，清理不会吞掉原结果。
- 关闭优化与开启优化语义一致；配合 sanitizer、差分测试、分配计数及有效基准。

当前文档只完成资料比较和设计审阅；示例尚不能由现有编译器验证。它不构成内存安全的形式证明，也不承诺吸收这些机制就比各来源语言更快。

## 14. 参考资料

- [R1] Rust Book，References and Borrowing：https://doc.rust-lang.org/book/ch04-02-references-and-borrowing.html
- [R2] Rust Book，Traits / trait bounds / coherence：https://doc.rust-lang.org/book/ch10-02-traits.html
- [S1] Swift Book，Structures and Classes（官方源码，含值语义及集合 COW）：https://github.com/swiftlang/swift-book/blob/main/TSPL.docc/LanguageGuide/ClassesAndStructures.md
- [S2] Swift Book，Memory Safety（官方源码，含 inout 重叠访问）：https://github.com/swiftlang/swift-book/blob/main/TSPL.docc/LanguageGuide/MemorySafety.md
- [K1] Kotlin，Null safety：https://kotlinlang.org/docs/null-safety.html
- [G1] Go，Effective Go（interfaces、defer、formatting）：https://go.dev/doc/effective_go
- [Z1] Zig，Language Reference（Errors、Optionals、comptime、defer）：https://ziglang.org/documentation/master/
- [O1] OCaml，Basic Data Types and Pattern Matching：https://ocaml.org/docs/basic-data-types
- [T1] TypeScript，Narrowing / discriminated unions / never：https://www.typescriptlang.org/docs/handbook/2/narrowing.html
- [P1] Python，Compound statements，with / for：https://docs.python.org/3/reference/compound_stmts.html
- [C1] C++ Core Guidelines，R.1 与资源管理：https://isocpp.github.io/CppCoreGuidelines/CppCoreGuidelines#Rr-raii
- [E1] Koka Book，2.1–2.5（小核心、效果类型、Perceus）：https://koka-lang.github.io/koka/doc/book.html#why-mingen

本地依据：`src/antlr/LumosParser.g4`、`src/antlr/LumosLexer.g4`、`docs/language-design.md`、`docs/lambda.md`、`src/parse/Load.kt` 及此前审阅的 Check/Layout/运行时代码。

## 15. 契约与泛型提案（设计定稿；契约基座、泛型函数与泛型 struct 均已实现）

状态：架构与语义已定稿（2026-11 讨论）。**契约基座已实现**（2026-11-11）：
契约声明（`contract`，依赖 `:>`/`<:` 双向写法、SC 别名等价）、身份铸造
（铸造契约路径⊕函数名⊕签名，首参数 Self 接收者）、集合计算（不动点并集，
继承身份不重算）、实现（`fun A.foo`，签名完全一致、按接收者类型修饰内部名）、
双形态调用（方法式走接收者能力集、限定式按身份路径直取，伪类型接收者梯子凝固）、
歧义两层纪律（需求集同名双身份声明处报错；能力集碰撞可共存、方法式点名指向限定式）；
Self 定位泛化（首参数=方法形态；其他参数位=限定式按该位实参定位；仅返回位=构造形态按
期望定位）；**泛型约束已实现**（`[T: C]`/`[T: C1 + C2]`、需求集解析与组合纪律、
泛型体内符号化身份分派（方法式/限定式/构造形态）、实例化时实现集 ⊇ 需求集判定）。

**语义与实现的分层**（语言只规定前者）：约束定义需求集；调用解析到需求集内的唯一身份；
判定 = 实现集 ⊇ 需求集（编译期，保证能力调用可用）。**分派方式是实现策略**——当前
= 实例化时静态展开（CoreDispatchCall 符号化节点 → 单态化按定位实参的具体类型解析
为具体实现调用；约束参数豁免对象域归约、逐类型实例化）；将来可为部分展开+部分动态
分派（挂点就在 CoreDispatchCall，语义层零改动）。**泛型基座与泛型 struct 已实现**：泛型 fun/act 走混合单态化通道（符号化体检查 + 实参推断 + 实例化键域归约 + Core 深拷贝替换 + 修饰名生成）；泛型 struct 走实例化注入（模板符号化 → `Box[i32]` 在 Check 生成字段已替换的 `Box$i32` 具体声明并入 program.decls，下游 Layout/下降零改动；**全单态化不做域擦除**——字段需要精确类型）；语法统一为后缀方括号 `Name[...]`（声明位 `fun f[T]`、类型位 `Vec[i32]`，与前导的 `[]T`/`[3]T`/`[T]`指针 零重叠；尖括号只剩比较用途，`<<`/`>>` 拆分条款整体消失）。泛型体内以 Var 作 struct 实参（`Box[T]`）仍待后续。

### 15.1 定位

泛型约束层：为类型参数声明"必须具备哪些函数"。契约是**表层语法的命名视图**；Check
与下降层只消费**函数身份集合**，不存在"契约"实体。零运行时成本（纯编译期名录）。

### 15.2 身份内核

- **函数身份 = 铸造契约路径 ⊕ 函数名 ⊕ 签名**（参数与返回全类型）。只在契约声明处
  铸造，全局唯一；不同契约的同签名函数是**不同身份**（名义制）。
- 语言无重载：同一契约内函数名唯一；需求集内同名双身份一律报错（见 15.4）。

### 15.3 契约 = 身份集合的命名视图

- 契约的集合 = 直接声明的身份 ∪ 各依赖契约的集合。**继承的身份不重算**，保留铸造
  路径（`S ⊂ A` 时 S 视图里的 foo 身份仍是 `A:foo`）。
- 依赖可双向声明：`A :> B`（A 为 B 的超集，实现 A 自动实现 B）或 `A <: B`（子集，
  实现 B 自动实现 A）——源码两种都可用（免拆旧代码），推理归一为集合包含偏序。
  强连通分量（含互为子集）= 同一集合的多个名字，即**别名等价**，合法。

### 15.4 集合代数与无歧义纪律

- `A + B`：并集。
- `A | B`：**包含或**——实现至少一支的全体函数。两支皆备时，泛型体内的静态分支
  （`if T impl A`，单态化下实例期定型）按声明序取第一支。**不做互斥**：互斥与
  依赖闭包冲突（超集依赖使 A 的实现者自动满足 B），且反组合。
- `A - B`：差集，**子集雕刻糖**——等价于声明一个匿名子集契约（集合 = A ∖ 与 B
  同身份者，依赖边同步剪除）。不引入"禁止实现某函数"的否定性约束。
- **歧义纪律（两层，均为报错，绝不静默择一）**：
  - 需求集（契约组合 / 泛型声明）：同名双身份 → **声明处报错**（方法式调用必须
    总是可用）；经依赖继承为同一身份则豁免。
  - 能力集（类型实现）：碰撞身份**可共存**（跨库各自实现同名函数是正当的），
    但对该名字的方法式调用报错并指向限定式。

### 15.5 调用语法

`a.foo(x)` 与 `A.foo(a, x)` **完全等价**，与内建 UFCS（`recv.f()` == `f(recv, …)`）
同一条调用协议：方法式在接收者能力集中解析（命中必须唯一），限定式按身份路径
直取，**永远无歧义**。

### 15.6 泛型基座（已实现）

- **混合单态化**：标量域（iN/uN/f32/f64/bool/char/name）按用到的具体类型逐实例
  生成；对象域（string/array/struct/variant/closure）擦除共享一个 `Obj` 特化体
  （rt 统一表示下与逐类型特化零差别；`[]T` 的标量内联/对象引用槽分叉即此策略的
  既有先例）。**实例化键 = 每类型参数 →（具体标量类型 | Obj 域标记）**。
- **符号化预检 + 实例替换期检查**：泛型体先以 `T` 为不透明类型做一次符号化检查
  （移动/存储/传递/返回之外的操作点名拒绝），实例化后在 Core 深拷贝时按具体替换
  再做字面量物化与值域检查——两者合起来等价于“每实例化检查”；iN/uN 泛型由此自然
  成立（每宽度一体，字面量伪类型/符号性/值域全套逐实例照常），未调用的泛型不检查。
- **约束式实例化（无表达式位实例化语法）**：类型实参只从**约束位**绑定——实参
  类型、期望位（`val` 标注/函数实参/return），以及**后置 `as`**：`foo(x) as i32`
  把 as 目标作为期望穿给调用，返回位的 T 据此绑定（与数字字面量的期望自适应
  同构）。同型 `as` 是合法恒等并**记警告**——除非它承担了实际工作（物化无后缀字面量、
或绑定泛型返回位的类型参数），冗余的同型转换提示可省略；始终无约束则点名。
  **禁止未使用的泛型参数**（必须出现在参数或返回类型，否则任何约束位都够不着）。
  由此表达式位不存在任何实例化语法（没有 `f<...>` / `f[...]` 调用形态），
  类型实参只从约束位进入。
- **范围**：v1 只类型参数（编译期值参数后置，供宽度感知体与定长数组泛型化）；
  泛型 fun/act 与泛型 struct 均已实现（struct 实例化当前只接受具体类型实参，
  泛型体内写 `Box[T]` 仍未支持，且字段域限 i32/char/bool/对象）；泛型 variant 与
  通用容器仍未实现；`[]T` 保持编译器内建；def 不泛型。
- **提升钩子**：`@mono`（手动强制全单态化的性能 pragma）；约束参数在**当前实现**
  下豁免对象域归约（实例键保持具体类型——身份分派依赖定位实参的具体类型，
  AnyObj 共享体会丢失分派信息；这是实现策略，不是语义规则）。
- SemaType 需 `Var(name)`（类型参数）与 `AnyObj`（擦除体里 T 的定型，即对象域）。

### 15.7 实现语法（已实现）

`fun A.foo(参数) -> 返回 { … }`：实现处的限定路径**沿依赖边解析回铸造根**（写
`fun S.foo` 解析为 `A:foo`；集合纪律保证按名唯一）。实现签名与契约声明**完全一致**
（Self ≔ 接收者类型；v1 不做协变；实现参数全 val）。类型的实现集 = 各实现的身份并集，
判定 = 实现集 ⊇ 需求集（判定位在泛型约束，随后）。

实现细则：契约签名必须**至少含一个 Self**（参数任意位或返回位，否则点名
"与实现类型无关联,请用普通函数"）；Self 的位置决定调用定位——**首参数 =
方法形态**（`a.foo(x)` ≡ `A.foo(a, x)` 双形态）、**其他参数位**（限定式按该位
实参类型定位实现）、**仅返回位 = 构造形态**（限定式按期望类型定位实现，
`val p: Point = Make.from_i32(5)`；无期望点名）。归属类型（实现登记进哪个类型
的能力集）随之推导：首个 Self 参数的类型,或构造形态的返回类型。同名不同接收者的实现共享表面名，**内部按接收者类型修饰**
（`Show.show$Point`，Check 调用点重写与 Desugar 同规则推导），Core/lowering 层按名
唯一索引；实现同时进普通函数名录（限定名直接可调）。

**命名空间预留**：`ContractSymbol.path` 与 `ContractIdentity.path` 均为段列表
（v1 恰一段）；限定实现第一版恰两段（契约.函数），更长路径（命名空间.契约.函数）
点位名拒绝并声明预留给命名空间——命名空间落地时只扩路径长度,身份与集合机制不变。

### 15.8 开放项

- **孤儿实现 / 邻接规则**（谁可为 T 实现 A.foo）：单文件阶段无关，模块化时必须定。
- 编译期值参数（`f<N>`）或轻量 comptime 查询（`width(T)`/`max(T)`）——宽度感知体。
- 关联类型 / 关联常量；trait 对象（动态分派形态，与 Obj 擦除体的关系）。
- `@mono` 的粒度（函数位 / 调用位 / 实例位）与传递性。
