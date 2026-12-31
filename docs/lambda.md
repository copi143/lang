# Lambda 与函数值规定（已实现）

**当前状态：已实现。** lambda 与函数值为核心修订（core-revision §4.8、§4.5.3）的一部分；
本文是按该修订整理后的现行规定。
当前实现已覆盖函数类型语法、具名函数值、lambda、捕获、`leave`、颜色推断以及非局部 `return`/`fail`；
具体实现策略与已知限制见文末「实现备注」。

## 动机与基本形状

需要把一小段计算当值传出去时，不必再起一个顶层名字。
语法形态是**统一绑定块**（`braceBlock`，lambda 与 block 的语法合并——统一模型的 parser 侧终点）：花括号的唯一语法形态，全部位置同一种解析，语义由绑定结构决定。带 `*` 是参数段（`{ *params -> body }`：`*` 引出参数表，`->` 分隔参数表与体），无 `*` 是块形态（`{ body }`，体与块同形）。**lambda 是尾随的后缀运算符**（`f(x) { … }`、`f { … }`，也可跟在 `xs[i] { … }`、`a.b { … }` 等后缀运算符之后）；其他值位不直接接受 lambda 字面量，需要把 lambda 当值使用时经内建函数 `lambda`（恒等通道，直接返回实参函数值）值化，如 `val f = lambda { *y: i32 -> y + 1 }`。空参数表 lambda 获得隐式参数绑定 `it`（见「语法」节）。

## 语法

`*` 引出参数表：带参数必须写（`{ *x: i32 -> x }`；`->` 分隔参数表与体），`*` 是 `{` 之后第一个有效记号，其间的换行与参数表内的换行都随意、无尾逗号；空参数不写（`{ 1 }`、`{ stmt }`——体与块同形，`it` 隐式参数照常），`{ -> }` ≡ `{ }`——空参数的显式箭头是**冗余箭头 lint**（SYN-004，默认 Warning，可调 `--lint redundant-arrow=error|warning|ignore`）。有了 `*`，花括号的归属只看 `{` 之后第一个有效记号——`*` 是带参 lambda，`->` 是零参 lambda 的显式写法，其余按块解析——不必读进体内。

歧义消解：尾随 lambda 是后缀运算符，结合优先级高于一切二元运算符——`f() { … } + 1` 是 `(f() { … }) + 1`，`1 + f() { … } * 3` 是 `1 + ((f() { … }) * 3)`。if/while/for/match/with 的头部是一条不含尾随 lambda 的表达式链（`headExpr`）——花括号在此静态地绑定到控制结构，lambda 想进头部需加括号（`if (f { … }) { … }`：括号里恢复完整尾随 lambda）。

```text
lambdaSuffix: annotation* label? braceBlock;   // 后缀运算符:与调用、下标、成员访问并列

braceBlock
    : '{' '*' param (',' param)* ARROW stmt* [tailExpr] '}'   // 带参:* 引出参数表(记号间的换行随意)
    | '{' ARROW stmt* [tailExpr] '}'                          // 零参的显式写法(冗余箭头 lint)
    | '{' stmt* [tailExpr] '}'                                // 块;需要函数值的位置即零参 lambda
    ;

param: NAME [':' type];   // 参数不可写(只有 val);类型可省略——从期望函数类型按位推导
```

位置规则：lambda 是后缀运算符，紧跟在被调表达式之后同行出现，可跟在任意后缀运算符之后（`f(x) { … }`、`f { … }`、`xs[i] { … }`、`a.b { … }`；可带标签/注解前缀：`name@{ … }`、`@inline { … }`），构造上并入调用的实参表末尾（前面没有调用时合成零参调用）；括号内实参位、绑定位、返回位等其余位置一律解析不出 lambda 字面量。值化通道是内建 `lambda`：`lambda { … }`、`lambda(fnName)` 都合法，`lambda` 原样返回实参函数值（恒等），编译期透明展开，无包装开销。

隐式参数绑定 `it`：空参数表 lambda（`{ -> … }`）在期望函数类型给出参数时获得隐式绑定——元数 1 时 `it` 即该参数（`twice(3) { -> it + 1 }`），元数 ≥2 时 `it` 是全部参数打包的匿名元组（`add2 { -> it.v1 + it.v2 }`，字段从 `v1` 起编号），想要具名时可复用解构（`{ -> val (a, b) = it\n a + b }`）。期望缺席（如无类型注解的 `lambda { -> it }`）、期望参数为零或显式写出参数时不产生绑定，`it` 按普通名字解析（未定义即点名）。嵌套 lambda 的 `it` 指代最内层有参数的 lambda；外层 `it` 可被内层 lambda 按 val 捕获。

选项 `leave` 与 `return`：

```text
stmt: ... | "return" [expr] | "leave" [expr] | ...
```

```text
{ -> 1 }
{ 1 }               // 无箭头:等价于 { -> 1 }
{ *x: i32 -> x + 1 }
{ *x: i32, y: i32 ->
    val z = x + y
    z
}
```

非法/合法示例：

```text
{ 1 }              // 合法:空参 lambda(体与块同形)
{ *x: i32 -> x + 1 }  // 合法:参数不可写(只有 val)
{ x: i32 -> x }    // 非法:缺 `*`——`{ x: i32` 是块的开头,`: i32` 不是语句
{ *x: i32 }        // 非法:参数表后缺 ->(块位拒绝带参写法)
{ *x -> x }        // 类型可省略:从期望函数类型按位推导
{ *x: i32 -> }     // 全部出口皆 Unit，这个合法
fun f() -> i32     // 函数声明返回类型的 ->，与 lambda 无关
```

`->` 在 `{ … }` 里是参数表与体的分隔符（带参必写，零参可省）。函数声明的 `-> T` 仍只出现在 `fun`/`act`/`def` 头上。

## 类型

- 参数类型显式或省略：省略时从期望函数类型按位推导（`twice(3) { *x -> x + 1 }`、混写 `{ *x, y: i32 -> x + y }` 均可）；期望缺席、期望不是函数类型或元数不符时逐名点名。
- 返回类型不写，由**所有出口共同确定**：`return`/`leave` 带值的类型与尾表达式类型必须一致，全无值为 Unit。
- 第一版有具体函数类型 `fun(T1, T2) -> R` / `act(T1, T2) -> R`，可写在参数与 `val` 类型上；lambda 对接受 `fun` 参数的位置固定为该具体类型。
- `T or E` 契约随函数类型保留：`fun(string) -> i32 or E` 与 `fun(string) -> Result[i32, E]` 是不同类型，不隐式互转（core-revision §4.5.3）。
- 若外层成功类型本身是函数类型，返回位置加括号区分。

## return 与 leave（核心规定）

**`return [e]` 永远从具名函数返回**，与它写在普通函数体还是 lambda 里无关：

- 在 lambda 里写 `return e`，含义是「从这个 lambda 词法外层最近的具名函数返回 e」。第一版目标就是该词法外层具名函数，不允许跨多层再指定。
- 嵌套 lambda 里的 `return` 同样指向最外层具名函数。
- `return e` 的类型必须满足外层具名函数的返回类型（含 `T or E` 契约与立即处理规则）。
- `fail` 语义不变：沿调用链传播直到被 `or`/`as Result` 接住；会失败的 lambda 被调用处必须立即处理。

**`leave [e]` 只退出当前 lambda**：

- `leave e` 以 e 作为 lambda 的返回值；`leave`（无值）仅当 lambda 的返回类型是 Unit。
- 尾表达式仍是正常出口；`leave` 用于提前退出的路径。
- `leave` 只退出这个 lambda，不影响 lambda 之外的循环等控制结构；`break` / `continue` 则以**词法上最近的循环**为目标，可以穿出 lambda（见下文「跨 lambda 的 break/continue」）。

**带标签形式**：

- `name@{ -> ... }` 给 lambda 命名。`leave@name` 指定标签对应的 lambda（可指定外层 lambda——跨 lambda 退出已实现，见下文）。
- `return@name` 指定具名函数；`name` 必须是当前词法具名函数的名字，跨具名函数不允许。
- 嵌套出现同名 lambda 标签直接报错；标签不跨 sibling lambda 泄漏。
- lambda 可带 `@inline` 前缀（`@inline { -> ... }`）：记录为 `InlinePolicy.ForceInline`；强制内联处于未实施状态（Check 警告），下降按普通闭包处理。

> 跨 lambda 退出（`leave@outer`）已实现：目标 lambda 在入口分配自己的退出帧（`{pending, value?}`），内层 lambda 的环境额外携带该帧指针并逐层转发；
内层 lambda 写入值、置模块 pending 后按零值返回，沿调用点传播到目标 lambda，目标 lambda 消费并作为自己的结果返回。
带跨 lambda leave 的 lambda 与带非局部 `return` 的 lambda 受同一位置纪律约束（直接传给不会保存该回调的具名函数，或绑定到只被直接调用的局部 `val`，见「非局部退出的合法性前提」）。
同一 lambda 子树出现多个不同的 leave 目标时，闭包环境为每个转发目标各留一个槽（有序列表，按下标对齐）。

```text
variant Err { negative }

fun find(xs: [i32], want: i32) -> i32 or Err {
    // forEach 是同步调用回调的具名高阶函数（完整内联未实施，走显式结果传播）
    forEach(xs) { *n: i32 ->
        if n == want { return n }   // 返回目标是外层 find
    }
    fail negative                    // 全部元素未命中，继续走 fail 路径
}
```

```text
fun badge(n: i32) -> i32 {
    val f = lambda { *x: i32 ->
        if x < 0 { leave 0 }         // 只退出 lambda，f 被正常存值
        x
    }
    return f(n)
}
```

### 非局部退出的合法性前提

lambda 的 `return` 能飞离 lambda 帧；跨 lambda 的 `leave` 与 `break`/`continue` 同样要穿出 lambda 帧。前提是一样的：这条 lambda 被调用时，目标帧一定存活。当前实现用**静态位置检查 + 逃逸扫描 + 显式结果传播**保证这一点。带这类退出的 lambda 只允许出现在两种位置：

1. **直接作为具名高阶函数的实参**（通常是尾随 lambda）。接受它的形参在函数体内必须只被同步调用——不能绑定、返回、存入 struct、放进数组/表/元组、被另一个 lambda 捕获或取地址，也不能传给间接被调方。**可以原样转交给另一个具名函数的形参**，条件是那个形参同样满足本条：编译器沿转交关系递归判定（自递归、互递归的转交只要没有直接保存就安全）。转交给会保存它的函数，整条转交链都不安全。其余形态按逃逸报错。
2. **绑定到局部 `val`**（`val f = lambda { … }`，可带类型注解与括号），且 `f` 的每一处使用都是**直接调用** `f(…)`：调用点与绑定在同一帧的非 lambda 代码里（`run { }` 内联块算同帧），或者位于若干层嵌套 lambda 之内、而这些 lambda 自身都处于本节两种位置之一。`f` 被传走、起别名（`val g = f`）、存进数据结构，或在会逃逸的 lambda 里被调用，都在报错之列——诊断同时点名那处使用。

绑定到 `var` 不算位置 2（变量可被改写）；lambda 字面量的立即调用 `lambda { … }(…)` 同样不在范围内（既有规则）。不带上述退出的 lambda 不受本节约束，照常可以存储、传递、返回。

满足位置要求后：

- 目标具名函数在栈上分配非局部出口帧 `NlRet`，闭包环境保存该帧指针（嵌套 lambda 沿 env 逐层转发）。`return`/`fail` 写入目标帧并设置模块内 pending 标记，然后按普通返回值返回到调用点。
- 每个调用点检查 pending：未到达目标帧时，当前帧丢弃未完成调用的 `inout` 参数写回、释放已进入作用域的局部值，并返回零值继续向上传播；
  到达目标帧时，由目标帧完成清理、按成功/失败写回自己的 `inout` 参数，并返回真实结果。
- 可观察语义与“return 直接从外层具名函数返回”一致。

> `NlRet` 帧、循环控制帧与显式结果传播属于后端实现策略，源码契约由本节规定的可观察语义构成。完整内联是同等可接受的实现路径，替换实现后上述可观察语义保持不变。

三类退出对**外层 lambda** 的要求并不相同。`return`/`fail` 飞向具名函数：从这个 lambda 到该函数之间的每一层 lambda 都必须满足位置要求（它们都要在跳转时刻活着）。跨 lambda 的 `leave` 与 `break`/`continue` 的目标在更近处（某个外层 lambda / 循环）：从写跳转的 lambda 到目标之间的每一层 lambda 各自受检即可；目标之外更外层的 lambda 是否逃逸无关紧要——例如存下来的事件处理器内部有循环，循环里的回调跳出该循环是安全的。

### 跨 lambda 的 break/continue

lambda 不是循环跳转的边界，具名函数才是：

- lambda 里的 `break`/`continue`（可带标签）指向**词法上**最近的循环，哪怕循环在 lambda 之外、隔任意层 lambda。`each(xs) { *x -> if x == 0 { break } }` 跳出的是外层循环，不是 `each` 内部的迭代。
- 跨 lambda 的 `continue` 落到目标循环的步进/条件（`for` 里照常递增）；`break` 让循环出口可达——恒真循环 `while true { … }` 只要被这样的 `break` 指向就可以结束，其后的代码可达。
- 跳转沿调用链向上展开：途经的具名函数与 lambda 帧都没有正常返回，释放各自的局部值、丢弃未完成的 `inout` 参数写回（与非局部 `return` 同纪律）；到达目标循环所在帧后释放循环体内的绑定，跳到出口或步进。
- 这类 lambda 受上一节的位置纪律约束：回调若被保存，就可能在目标循环结束后才被调用，编译报错。
- 具名函数体内没有词法外围循环时，`break`/`continue` 仍报「只能用在循环里」；循环标签的作用域同样跨 lambda（lambda 里的循环不能与 lambda 之外的循环同名）。

### 非局部退出的静态位置范围

- 带非局部 `return`/`fail`、跨 lambda `leave`、跨 lambda `break`/`continue` 的 lambda：直接传给不会保存回调的具名函数，或绑定到只被直接调用的局部 `val`。存入字段、作为返回值、传给会保存它的函数等形态属于范围之外。

## 颜色

构造与调用分开（core-revision §4.8）：

- 构造或传递 `act` 函数值不等于执行 act。`fun` 里可以构造仅捕获普通值的 act lambda 并传递；调用它才需要 act 上下文。
- lambda 的颜色由身体按具名函数同一套规则推出；结果是否含 `or` 不改变颜色。
- 颜色属于函数类型：`fun(i32) -> i32` 与 `act(i32) -> i32` 分属不同类型；`fun` 值可提升到需要 `act` 的位置，反向不行；提升保留契约。
- `def` 第一版不接收 lambda。

## 捕获

第一版**只捕获 `val`**，语义是快照：

- 捕获对象限定为 `val`（含 `mut[T]` 身份盒——闭包写穿共享盒是招牌用例）；`var`/资源/借用的捕获形式属于范围之外，外层 `var` 先显式绑定为 `val` 或装盒再捕获。
- 为支撑"快照"语义，被捕获绑定视为逃逸引用：进入 lambda 环境即禁止因"最后使用"而被 move，外层写入照常按复制语义分裂。
- 捕获值在 lambda 内只读。
- `mark` 可按 `val` 捕获（本身就是编译期标记，仅用 `val` 传递）。

## 值与调用

- lambda 值可以绑定 `val`、作为实参、作为返回值、存入 struct 字段，并可经变量或字段读取后调用（值位 lambda 一律经内建 `lambda` 值化，如 `val f = lambda { *x: i32 -> x + 1 }`）；
- `lambda { *x: i32 -> x + 1 }(5)` 字面量直接调用也支持（用后即释，`f(1)(2)` 链式同理）；
- 带非局部 `return`/`fail`（或其他跨 lambda 退出）的 lambda 只能直接传给不会保存回调的具名函数，或绑定到只被直接调用的局部 `val`；不能字面量直接调用。
- 具名函数引用为值（`val f = fnName`）与 lambda 同属函数值，遵守同一调用与颜色规则；带 `inout` 参数或带 `mark` 的函数不能作为值（`var` 参数是局部副本，可作为值）。
- 局部函数尚未实现，先用 lambda 绑定替代：语句块（函数体、if/while 体、lambda 体、`run` 块、`or` 右侧块、match 臂块这一类语句块，分类见 [language-design.md](language-design.md)「花括号块的四类」）内写 `fun`/`def`/`act` 声明，语法上已被接受并解析成完整的声明节点（`DeclStmt`，外层函数的其余语句不受影响），Check 对每处声明点名一次「块内函数尚未实现(语法已开放)」；替代写法是 `val helper = lambda { *y: i32 -> y * 2 }`。简写臂（`else fun g() { … }`）与构造块、map 字面量是表达式位，不接受函数声明。
- 没有用户自定义的成员方法；`obj.f(...)` 先按接收者类型的能力集解析（契约方法式，命中必须唯一），未命中再落 UFCS/具名函数（全局函数优先）；全局函数缺席且 receiver 有函数值字段时，`f` 按函数值调用（读取字段闭包后间接调用，COW 语义与普通字段一致）。
- `==` 不比较函数值。

## 与块的区分

| 写法 | 含义 |
|---|---|
| `{ *x: i32 -> x + 1 }` | 带参 lambda，只有一个解读 |
| `{ print(1) }` | 块表达式，类型 Unit |
| `{ -> print(1) }` | 无参 act lambda |
| `{ 1 }` | 块，最后表达式 i32 |
| `{ -> 1 }` | 无参 fun lambda，返回 i32 |

解析：看 `{` 之后第一个有效记号——`*` 是带参 lambda，`->` 是零参 lambda 的显式写法，其余当块（位置上需要函数值时，这个块就是零参 lambda）。条件位置的直接 struct 字面量按 core-revision 规则加括号。

## 范围边界

- 语法形态：带参写法以 `*` 起头（与块消歧的记号），`->` 分隔参数表与体；参数类型显式或省略（省略时从期望函数类型按位推导）；解构参数不在语法内；`it` 隐式参数绑定已开放（空参数表 lambda 从期望函数类型取得参数，元数 1 解包、≥2 打包元组）。
- 调用形态：lambda 是尾随的后缀运算符（`f(x) { … }`、`f { … }`、`xs[i] { … }`），结合优先级高于一切二元运算符；括号内实参位与其余值位不直接接受 lambda 字面量，值化统一走内建 `lambda`（恒等通道）。
- **`run` 内建**：立即求值的块通道（统一模型的内联块形态）。`run { -> … }` 的体按普通块检查/下降（不建 lambda 帧）——`var` 直访外层槽、`return`/`break`/`continue`/`leave` 透明穿透（leave 打外层 lambda，覆盖语义随内联 lambda 机制落地）；块值 = 尾表达式，空块 Unit；参数/标签/注解点名拒绝。语句位的 run 没有免检通行证：块产出非 Unit 值被丢弃即冗余，点名"用 val 绑定该值或删除"。箭头可省：`run { … }` 与 `run { -> … }` 等价（显式箭头是冗余箭头 lint SYN-004）。
- 接收者：lambda 无接收者；`T.() ->` 与默认接收者捕获不在语法内。
- 函数类型作泛型参数：以能力字典落地为前提。
- 分支语法：`match` 与 `or`（隐式绑定 `e`）使用各自的模式语法，闭包语法保持独立。
- 非局部 `return`：目标限于最近的具名函数，跨多层目标指定不在语法内。
- 循环跳转：`break`/`continue` 以词法上最近的循环为目标，可以穿出 lambda；具名函数是硬边界（跨 lambda 的跳转受非局部退出的位置纪律约束）。
- `inout` 参数 lambda：以写回函数值 ABI 为开放前提。

## 实现备注

- 后端是 `CoreToLow -> LowToLlvm`。函数值表示为运行时 `RT_CLOSURE` 对象：统一 ABI 的函数指针、堆环境指针与 env 释放函数；每个 lambda 编译成一个独立函数。
- lambda 的语法位置是后缀运算符（`lambdaSuffix`，与 `postfixOp` 并列；控制结构头部的表达式链 `headExpr` 不含它，其余位置的 `freeExpr` 含它）；内建 `lambda`（`%%lambda.lambda`）是值化的恒等通道，Desugar 把它透明展开为实参本身，Core 层无包装，下游（Stackify/所有权/LowerLambda）看到的形态与值位 lambda 一致。
- 捕获按符号身份去重（顺序取首个使用点），环境持有所捕获 `val` 的引用计数——捕获 `Result` 时持有的是其**有效载荷**的一份引用（构造点按 tag retain，闭包释放时按 tag 释放）；嵌套 lambda 的捕获沿外层 lambda 逐层传递。捕获在构造点按读取处理并禁止 move，`CoreUniq` 将捕获绑定标记为共享。
- 闭包 env 是 8 字节槽的栅格：`Result`、动态界视图按字段拆开逐槽存放，128 位整数占 2 槽，其余标量各占 1 槽；堆闭包与栈闭包共用同一布局。
- 具名函数值通过生成的适配器转换成同一 `(void* env, params...)` ABI。带 `inout` 参数或带 `mark` 的函数不能作为值。
- LLVM 后端的非局部出口使用目标函数栈上的 `NlRet` 帧和模块内 pending 标记；调用点检查后沿调用链返回零值，目标帧消费真实结果并完成清理与写回。
- 跨 lambda 的 `break`/`continue` 复用同一通道：目标循环所在帧为被指向的循环在入口分配控制帧 `{pending, kind}`，指针经各层 lambda 的 env 转发（`CoreLambdaExpr.forwardLoops` 列出要转发的循环，`CoreWhileStmt.loopId` 标识循环）；调用点的接力检查先查本帧活动循环的控制帧（由内向外），命中则释放并跳到出口/步进。没有被跨 lambda 指向的循环不分配控制帧，调用点也不生成对应分支（零开销）；局部 `break`/`continue` 仍是结构化跳转，不经过这条通道。
- `test/sema/LambdaTest.kt` 覆盖语法、类型、捕获、颜色、存储、返回、`leave`、非局部 `return`/`fail`、非局部退出的位置纪律（具名函数实参 / 回调在具名函数之间的转交 / 只被直接调用的局部 `val` / 逃逸拒绝）与诊断拒绝；
- `test/sema/ClosureCaptureTest.kt` 覆盖捕获的 env 布局（`Result` / 128 位 / 动态界视图、载荷所有权、栈闭包、捕获顺序确定），`test/backend/LowClosureTest.kt` 断言 Low 层的槽位与 drop 结构；
- `test/sema/LoopLabelTest.kt` 覆盖跨 lambda 的 `break`/`continue`（多层数、带标签、目标循环在外层 lambda 内、`while true` 的发散性）；
- `test/backend/LlvmNonLocalExitTest.kt` 覆盖 LLVM 后端的非局部出口清理、目标 `inout` 参数提交/回滚，以及被展开的中间函数不提交 `inout` 写回；
- `test/sema/ResultTest.kt` 覆盖立即处理契约随函数值保留。
- `test/syntax/ParseRecoveryTest.kt` 覆盖块内函数声明：各语句块位置与 `fun`/`def`/`act` 恰报一条未实现诊断（无语法错误、无级联）、非函数声明仍是「声明不能出现在块内」、lenient 装载保留 `DeclStmt` 与外层函数体。
- `test/backend/LlvmEndToEndTest.kt` 使用固定期望输出运行全部示例；
- `test/backend/LlvmSemanticsTest.kt` 补充 LLVM 端到端语义用例。
- `test/backend/LlvmSanitizerTest.kt` 用 LLVM ASan pass 插桩 IR，再链接 gcc 的 ASan 运行时，覆盖全部示例以及 COW、可失败 `inout` 回滚
- Result/`or`/`match`、闭包捕获和非局部出口；
- 缺少 `opt`/clang/gcc ASan 工具链时跳过。
- `or` 的所选载荷所有权归属表达式结果，Obj/Res 结果会在使用点释放，避免成功值和 fallback 泄漏。
- `test/core/CoreAstTest.kt` 检查 surface AST 到 Core AST 的去糖边界、lambda 元数据/捕获保留、声明与函数体分离、CoreLastUse 的 move 判定
- 以及 CoreVerifier 对未解析名字的拒绝；
- `test/core/CoreLastUseTest.kt` / `test/core/CoreFailOrderTest.kt` / `test/core/CoreUniqTest.kt` 断言 Core 分析结果和唯一变体生成。
- LLVM 后端只消费 Low（经 `CoreToLow`），CoreLastUse/CoreFailOrder/CoreUniq 在下降前运行。
- 整体流程见 [Core AST 与去糖](core-ast.md)。

## 实现状态

已实现：函数类型语法、具名函数值、lambda 解析（尾随后缀位置）与 `lambda` 内建恒等值化通道、隐式参数绑定 `it`（期望类型推导，元数 1 解包、≥2 打包元组）、显式参数类型的按位推导（省略写法）、捕获快照、颜色推断与 `fun`→`act` 提升、`leave`、函数值存储/传参/返回/调用
- 非局部 `return`/`fail` 的静态位置检查与运行行为、lambda 标签与 `return@name` / `leave@name`（含跨 lambda 退出的运行时）；
默认 LLVM 后端在非局部出口路径上完成局部清理和目标函数 `inout` 参数写回。

当前边界：lambda 体内不参与外层唯一性分析（保守按需 COW，语义不变）；非局部出口用显式结果传播实现，完整内联处于未实施状态。完整内联落地时保持本文规定的可观察语义。
