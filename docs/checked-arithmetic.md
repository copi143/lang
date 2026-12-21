# Checked Arithmetic：局部值域证明与检查消除

**当前状态：首个纵切片已实现（opt-in）。**

`@checked` 为 `fun/act` 声明开启局部算术值域分析。未标注的函数继续保持既有模 `2^N` 回绕语义，默认行为不变。

## 1. 使用方式

```lumos
@checked
fun inc(x: i32) -> i32 {
    if x < 2147483647 {
        return x + 1
    }
    return x
}
```

编译器先建立 checked 运算，再进行值域证明：

- 能证明结果位于目标类型值域内：消除 overflow 检查；
- 不能证明：保留运行时检查，并在溢出时 trap；
- 分析结果为 `Unknown` 时按未证明处理，不当作性质不成立。

当前支持 `fun/act` 语言内函数；`def`、ffi 和 lambda 会明确拒绝 `@checked`。泛型函数在单态化后分析。

## 2. 当前证明范围

支持有符号和无符号整数的 `add/sub/mul/div/mod/shl/shr`、一元负号和整数类型转换，包括自动生成的 `iN/uN` 位宽。区间使用任意精度 `BigInteger`，不依赖宿主 `Int/Long`。

局部分析覆盖：

- 字面量和局部绑定；
- 参数与局部变量的类型全域；
- `if`/多分支条件；
- ANF 临时变量携带的比较关系；
- `&&`/`||` 的受限路径收窄；
- `add/sub/mul` 与一元负号的区间运算；
- 常量移位量的精确区间（左移 = 乘 2^k，右移 = 除以 2^k 向下取整）；
- 分支出口的区间并集和作用域恢复。

各运算的检查点：

| 运算 | 运行时检查 | 免检查条件 |
|---|---|---|
| `add/sub/mul` | wrapped 结果检测（同既有规则） | 结果区间 ⊆ 类型值域 |
| `div/mod`（有符号） | `left == MIN && right == -1` | `left ≠ MIN` 或 `right ≠ -1` 可证；无符号没有此形态 |
| `shl`/`shr` | 移位量 `< 0 || >= width`；`shl` 再检测回移不还原 | 移位量区间 ⊆ `[0, width)`；`shl` 还需 `区间 × 2^k ⊆ 值域` |
| 一元负号 | `x == MIN`（有符号）；`x != 0`（无符号） | 操作数 ≠ `MIN`（无符号：操作数必为 0） |
| `to`/`bitcast`（整→整） | 源值与目标值域边界比较 | 源区间 ⊆ 目标值域；值保持 `as` 永不越界，不插检查 |

移位量越界是底层 poison（与除零同级的未防护项），因此 `shl/shr` 先拦移位量再谈溢出。除零沿用既有运行时 trap，`@checked` 不重复插检查。浮点与 `NumArith.None` 不进入整数证明域。

## 2.1 循环归纳事实

归纳事实有两个来源，条件与更新方向必须匹配（区间 soundness 依据：循环条件每轮求值给出更新方向上的界、变量沿该方向单调、更新表达式的溢出由检查拦截；条件界在循环域内不得被重绑——界被改写后循环前的值域事实跨迭代失效，循环变量可越过陈旧事实的区间，识别即误证，故一律不识别）。「改写/重绑」含**调用写回**：传给 `rw`/`var` 形参的裸名实参被调方成功时写回，值在调用点变化而无赋值语句——写回条件界使界事实失效，写回循环变量使单调性被任意跳跃破坏（`while i < n { …; flip(i) }`，flip 为 `var x` 形参函数），写回步长操作数使步长跨迭代不恒定；三种形态一律不识别（与 BoundsProve 的 `callWrittenArgNames` 同口径）：

- **`for-in` 形态**：`step` 字段只由 LowerFor 产生，是 for-in 的可靠特征——`while i < hi { body } step { i = i + 1 }`；
- **通用 while 的 body 内更新**：更新位置不限（尾部、分支内、更新后引用变量均可，区间由循环条件保证覆盖每轮实际值）；continue 停滞与 break 提前退出不影响。

识别条件（经 ANF 的块条件与临时绑定回溯）：循环变量可在比较任一侧——候选解释按「左侧原样、右侧等价翻向（`n > i` ≡ `i < n`，比较符同步翻转）」序尝试，取第一个通过全部守卫的解释（错误解释被界重绑守卫或更新方向画像拦截）：

- **增形态**：条件 `变量 < 上界` 或 `变量 ≤ 上界` + 线性更新 `变量 = 变量 + k`（k ≥ 0）→ 区间 `[初值下界, 上界 - 1]`（`<`；`≤` 端点不收缩，即 `[初值下界, 上界]`）；乘法更新 `变量 = 变量 * k`（k ≥ 1）在初值下界 ≥ 0 时同区间（负值翻倍更负，非单调）；
- **减形态**：条件 `变量 > 下界` 或 `变量 ≥ 下界` + 线性更新 `变量 = 变量 - k`（k ≥ 0）→ 区间 `[下界 + 1, 初值上界]`（`>`；`≥` 端点不收缩）；除法更新 `变量 = 变量 / k`（k ≥ 1）在条件下界 ≥ 0 时同区间（负值除法向零回移，非单调）。

步长 k 为字面量，或**值域可证的表达式**：单赋值绑定（ANF 临时、恰好绑定一次的块内 val）递归解析到叶子形态，解析全程涉及的名字都不得在块内被改写——赋值或调用写回（值跨迭代恒定，下界在每个更新点都成立），且求得的值域有有限下界（加减 ≥ 0、乘除 ≥ 1）——`i = i + n`（n 为参数、`if n >= 0` 收窄值域）、`i = i + (n - 2)`（n ∈ [2, 10]）一类形态据此识别归纳。步长操作数（或其内部名字）在块内任意位置被改写都破坏跨迭代单调性，一律不识别；同名多绑定（兄弟作用域遮蔽）不追溯，值域求不出的保守处理。

错配（`<` 配减法、`>` 配加法的发散形态）与负系数不识别。取址通道不存在：`&` 只取函数地址，mut 盒按值拷贝。

循环体的证明环境 = 非循环变量事实全部宽化（它们可能被前几轮改写，循环前事实不覆盖后续轮次）+ 活跃归纳事实（嵌套时外层事实保留——外层 body 已验证未改写其循环变量）+ 循环条件收窄。于是循环内：

循环退出后按**入口快照**恢复事实：本循环域（cond/body/step）内未被改写（赋值或调用写回）的名字值恒定，其入口事实在循环后仍成立——外层归纳事实在内层循环结束后对外层 body 的后续语句仍有效（`while i < n { while j < i { … }; i = i + 1 }` 的自增免检查依赖此恢复）；域内被改写的名字实际值可能越出入口区间，不恢复。

- 循环变量相关的算术（`i * 2`、`i + 1`、自增）按归纳区间证明，可证即免检查；
- 定长数组下标 `a[i]`（配合 `if n <= 长度` 收窄）可证明在界，置 `boundsProven` 免运行时检查；
- 其余事实为 unknown，检查照插——归纳不放宽任何保守性。

循环变量被体内改写、或初值/上界不可精确求值时，归纳失效，走原保守路径。lambda 不继承外层 checked 证明；函数调用返回值摘要与通用内存访问证明仍不做。

## 2.2 循环不变量：`invariant` 专用语法与 `assert` 语句

`while cond invariant(inv) { body }` 是循环不变量的专用语法：`inv` 须为 `Bool`（Check 点名），下降为循环体顶部的 `assert inv`（`src/standard/lowering/Desugar.kt`）——每轮迭代运行时验证（违反即 `assertion failed` trap），`@checked` 上下文中条件事实收窄进循环体证明环境。专用语法把「不变量」的意图与位置（循环体顶部）交给文法固定，`invariant` 是保留关键字。

```lumos
@checked
fun fill(a: [i32, 10], n: i32) -> i32 {
    var b = a
    if n >= 0 && n <= 10 {
        var i = 0
        while i < n invariant(i >= 0 && i < 10) {
            b[i] = i * 2              // 下标在界可证,算术免检查
            i = i + 1
        }
    }
    return b[3]
}
```

`assert cond` 是语言级语句（所有函数可用）：运行时验证（违反即 `assertion failed` trap），`@checked` 上下文中条件事实收窄进后续代码。循环体顶部的断言即手写的循环不变量（与 `invariant` 专用语法等价），不依赖 for-in 的结构归纳：

```lumos
@checked
fun fill(a: [i32, 10], n: i32) -> i32 {
    var b = a
    if n >= 0 && n <= 10 {
        var i = 0
        while i < n {
            assert i >= 0 && i < 10   // 每轮运行时验证 + 事实收窄
            b[i] = i * 2              // 下标在界可证,算术免检查
            i = i + 1
        }
    }
    return b[3]
}
```

条件须为 `Bool`。`val`/参数绑定的值域事实跨循环宽化保留（`RangeFact.immutable`，赋值重绑只在名字本身可写时覆盖），因此 `assert i < limit` 等 val 边界的不变量可参与收窄；`var` 边界与调用返回值的事实被宽化为全域，收不进区间的部分照常保留运行时检查。从未被写的 `var` 经既有 effectivelyVal 优化降级为 val，同 val 行为。

支撑机制与保守性：

- **发散感知分支合并**：以 trap/fail/return 结尾的臂出口不可达，不参与出口环境合并——assert 展开的 else 臂是纯 trap，条件事实因此保留；对用户代码的 fail/return 臂同样生效；
- **循环体证明环境**：非 for 形态的 while 先宽化全部值域事实（循环前 `var` 事实不覆盖后续轮次），恢复活跃归纳事实，再收窄循环条件（每轮求值，可信）；body 中途的赋值覆盖事实，`Unknown` 回退检查；
- **数组长度事实不随宽化失效**：长度随对象本身，重绑定有绑定语句覆盖，COW 副本长度不变。

## 3. 证明基建

`src/proof` 提供独立的 `Predicate`、`ProofRequest`、`ProofResult`、`ProofCertificate` 和 `ProofBackend`：

```text
Proven(certificate)
Counterexample(model)
Unknown(reason)
```

`ProofContext` 每次函数分析独立创建，没有跨编译的全局事实状态。`range-v1` 后端把表达式区间与 `iN/uN` 值域比较，并在不能证明时返回区间反例（若能给出）。

`src/proof/range` 提供任意精度端点、区间交并、类型值域、加减乘和一元负号；`BoundsProof` 是数组下标的共享判定内核。Recast 的 `ProofObligation` 也实现统一的 `Predicate` 标记接口，但现有 Recast schema 与构建期证明流程不变。

## 4. 数组下标证明

`Predicate.InBounds` 复用同一区间后端，目标为 `0 ≤ index < len(receiver)`：

- 定长数组类型 `[T, n]` 提供精确长度；
- 数组字面量提供元素数；
- `array(n)` 的长度取 `n` 的当前区间；
- `len(xs)` 调用的长度取 `xs` 的长度事实（`@requires` 谓词与循环条件可写 `len`）；
- 动态数组参数在版本化（F3-D trusted 副本）下可证：调用点实参是 `array(k)` 构造时，`@requires(i < len(xs))` 收出的参数区间（配合 k）作为判定前提传入 `BoundsProve.proveWith`，版本副本的该下标免检查；副本由 CheckedArithmetic 重写后的函数体拷贝而来，溢出检查与 requires 入口验证随体继承。运行时 requires 验证通过则区间成立，免检查 sound。原版函数保持运行时边界检查（非版本化调用方语义不变）。

下标判定统一收敛到 `proof/range/BoundsProof.kt`。`BoundsProve` 的常量/ValueFlow 区间、`RangeAnalysis` 的局部区间和 `CheckedArithmetic` 的动态长度事实都归约为同一内核；证明成功时设置 `CoreIndexExpr.boundsProven` 或 `CoreIndexLValue.boundsProven`，沿用既有免检查下降路径。未知下标保留原运行时边界检查。结构性 `for-in` 继续使用 `LowerFor` 已提供的安全性标记，普通 `while` 不做循环归纳。

`len(xs)` 内建调用参与区间求值：`rangeOf(len(xs))` 取实参的长度事实、`arrayLengthOf(len(xs))` 递归取值——`@requires(i < len(a))` 谓词（配合定长数组或 `array(k)` 的参数区间）与 `while j < len(v)` 条件由此可表达并可参与收窄；长度区间上界为无穷时（无前提的动态数组）收窄自然失败，保守回退运行时检查。

## 4.1 函数契约：`@requires` / `@ensures`

`@checked` 函数可以声明 `@requires(cond)` 前置条件与 `@ensures(cond)` 后置条件（各自可叠加多条，语义为合取）：

```lumos
@checked
@requires(a >= 0 && b >= 0 && a <= 100 && b <= 100)
@ensures(result >= 0 && result <= 200)
fun add(a: i32, b: i32) -> i32 {
    return a + b   // 前提收窄后 [0, 200] ⊆ i32,检查被证明消除
}
```

`@ensures` 条件里的 `result` 名字指返回值（在参数作用域内检查）。语义闭环由两端共同保证：

- **`@requires`**：前置条件在函数入口收窄参数值域（复用 `RangeEnvironment.narrow`），体内证明以收窄后的事实为前提；入口对每条前置条件插检查，违反即 `requires violated` trap。
- **`@ensures`**：每个成功 `return` 出口对返回值插检查，违反即 `ensures violated` trap；`@checked` 调用点把被调方契约收窄进返回值事实——调用点后续证明可以引用。

契约传播只信任被验证的前提：`@ensures` 只从 `@checked` 被调方传播（其出口被运行时验证）；失败传播（fail）与循环跳转出口不受后置条件约束。递归调用返回值同样按自身契约收窄（出口验证保证 soundness）。

多层传播：若中间函数显式声明 `@ensures` 引用被调方的返回值，其返回值事实可透过多层调用继续向外传播。编译器不会自动推导未声明 `@ensures` 的中间函数的返回值事实（跨函数值域摘要的完整系统仍不做），此类场景保守保留运行时检查。

放置限制：`@requires`/`@ensures` 只能与 `@checked` 搭配（单独使用不检查也不传播，静默忽略违背 fail-closed，故点名拒绝）；`def`/ffi/lambda/泛型函数暂不支持。条件表达式按 `Bool` 类型检查（`@ensures` 在 `result: 返回类型` 的独立作用域内，检查后该作用域关闭，不泄漏进函数体）。

信任模型说明：入口检查只属于 `@checked` 函数自身（opt-in 语义一致）——非 checked 调用方调用 checked 函数时，该函数的入口与出口检查照常执行，与既有 overflow trap 行为一致。

实现细节：入口检查在函数体重写之后前置、出口检查在语句级重写里就地展开，条件单独经表达式重写 instrument——若走分支合并的语句级重写，条件为假的路径会并回全域，体内证明前提失效。

## 5. CorePipeline 与运行时检查

顺序为：

```text
Monomorphize → RecastOptimize → CheckedArithmetic → Stackify → … → CoreUniq
```

Recast 当前只有 wrap 规则，因此会跳过 `@checked` 函数，避免把 checked 运算降级成 wrap 运算。

未证明的运算先对操作数各求值一次，再计算 wrapped 结果并检测：

- unsigned add：结果小于左操作数；
- unsigned sub：左操作数小于右操作数；
- unsigned mul：右操作数非零且 `result / right != left`；
- signed add/sub：按操作数与结果符号检测；
- signed mul：额外处理 `MIN * -1`，再检测 `result / right != left`；
- signed div/mod：`left == MIN && right == -1`（除零仍走运行时既有 trap）；
- shl/shr：先拦移位量，左移再检测 `result >> k != left`（移位量已拦，比较值良定义）；
- 一元负号：`x == MIN` 或 `x != 0`；
- `to`/`bitcast`：源值与目标值域边界比较，界值超出源表示的一侧恒不违反、不发射。

检查失败后使用内部 `CoreTrapExpr`。原生后端直接生成 `lm_panic("<Op> overflow")`，JVM 后端直接调用 `Rt.trap(...)`。该节点不对应用户函数，也不要求新增内建函数。

## 6. 差分等价验证

`test/ProofDifferentialTest.kt` 是证明体系的 soundness 网：同一表达式在 wrap 与 `@checked` 两种语义下运行，与测试内独立计算的数学模型三方对照——

- 数学值落在目标值域内：wrap 输出 == checked 输出 == 数学值（检查消除不得改变可达路径语义）；
- 数学值越出值域：`@checked` 必须 trap，wrap 输出等于目标域回绕表示。

场景面为 u8/i8 全边界值 × 表达式面（`+ - * / %`、`<< >>`、一元负号、`as` 宽化与 `bitcast` 同宽重解释），结果类型域独立于源类型域（cast 的越域判定与回绕表示都按目标类型计算）。任何证明消除的语义偏差、检查遗漏或双后端不一致都会在此现形。

## 7. 当前边界

- `@checked` 是 opt-in，不改变默认 wrap 语义；
- 覆盖局部整数 `add/sub/mul/div/mod/shl/shr`、一元负号和整数 `to`/`bitcast` 转换；浮点转换、除零与移位量越界的 wrap 函数行为保持原样（除零与越界移位量本就是运行时未防护项）；
- `@requires`/`@ensures` 函数契约已实现（见 §4.1）；契约条件暂限于局部区间可表达的比较；`@ensures` 仅从 `@checked` 被调方传播，中间函数若显式声明 `@ensures` 可支持多层传播，但编译器不自动推导未声明 `@ensures` 中间函数的返回值事实（跨函数值域摘要的完整系统不做）；
- 循环归纳（§2.1）已覆盖 for-in 与通用 while 的单调更新形态（增/减两方向、严格与非严格边界 `<`/`≤`/`>`/`≥`、变量在比较任一侧——右侧等价翻向、任意位置、字面量或值域可证表达式步长——加减可证非负、乘除可证 ≥ 1、单赋值绑定递归解析、分支内更新、带非负前提的乘除更新）；方向错配、负系数、涉及块内被改写名字（含调用写回）的步长表达式、循环域内被改写（含调用写回）的条件界、循环变量本身被调用写回与同名多绑定不识别、保守；指针/生命周期/别名证明不做；
- 动态数组参数化长度的版本化已接入 @requires（§4 数组下标证明的 trusted 副本条目）；跨函数值域摘要的完整系统不做；
- 未证明不是失败证明：始终保留检查或拒绝不支持的语义，不能静默放行。

后续可复用同一 `Predicate` 和证明后端接口扩展非单调更新的区间收敛、更完整的循环不变量与内存权限分析。
