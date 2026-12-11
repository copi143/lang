# or、Result 与 as Result：当前实现

**当前状态：已实现。
** `T or E` 是函数返回契约：调用结果必须立即由 `or` 处理，或通过 `as Result` 转成普通 `Result[T,E]`。
`Result[T,E]` 可以保存在局部变量中、作为参数传递、返回、复制、重新赋值或稍后处理。

这一区别适用于 fun 和 act。act 可以返回上述两种结果，但 fun 仍不能调用 act。两种返回形式共用 C 结果结构；立即处理要求保存在函数类型的 `immediate` 标记中，由类型检查执行。

## 可运行示例

```text
variant Error { negative }

fun check(n: i32) -> i32 or Error {
    if n < 0 { fail negative }
    return n
}

fun check_result(n: i32) -> Result[i32, Error] {
    return check(n) as Result
}

act main() -> i32 {
    print(check(3) or 0)

    val saved: Result[i32, Error] = check(-1) as Result
    print(saved or -7)

    val ordinary = check_result(4)
    print(match ordinary {
        Result.ok(value) => value
        Result.err(_) => 0
    })
    return 0
}
```

输出为 `3`、`-7`、`4`，各占一行。当前仍使用未限定的用户 variant 变体名；Result 构造与匹配使用限定名。`return value` 成功返回是定案的自动包装写法。

## 显式构造与上下文推导

```text
// 函数体内（顶层 val 的初值走 def 求值，不支持 Result 构造）：
val a: Result[i32, Error] = Result.ok(42)
val b: Result[i32, Error] = Result.err(Error.negative)

fun make() -> Result[i32, Error] {
    return Result.ok(42)
}

fun take(r: Result[i32, Error]) -> i32 { return r or 0 }
print(take(Result.err(Error.negative)))
```

构造器从显式变量类型、赋值目标、函数参数或函数返回类型获得完整的 `Result[T,E]` 上下文；上下文会继续传入括号、块尾表达式、if/match 分支及嵌套构造器。不会跨语句猜测类型，也不会仅凭另一个分支自动补全未标注的结果类型。

`val r = Result.ok(42)` 缺少错误类型，报错并提示补全上下文。载荷类型不匹配、未知构造器、零个或多个载荷参数也会报错。Unit 载荷显式使用 `()`：`Result.ok(())`。

嵌套结果必须明确保留层次：

```text
fun nested() -> Result[Result[i32, Error], Error] {
    return Result.ok(Result.err(negative))
}
```

这里外层成功、内层失败，不会自动压平。
`return value` 的自动包装规则是：若 value 已经与整个返回结果类型相同则直接返回，否则只有它等于成功载荷类型时才包装一层 ok；
两者都不匹配报类型错误。
显式构造器按上下文确定自己的整层 Result 类型，再检查其载荷。

构造器不解除立即处理要求：`Result.ok(f())` 中若 f 返回 `T or E`，仍须先 `or` 或 `as Result`，并与当前载荷类型匹配。

## 静态规则

- 返回 `T or E` 的调用不能直接绑定、作为普通实参、直接返回、直接 match 或丢弃；括号不消除限制。
- 合法写法包括 `f() or fallback`、`f() or recover(e)`（错误隐式绑定为 `e`）、`f() or fail`、`f() as Result`。
- `as Result` 只接受立即处理型调用或其括号分组，拒绝普通 Result、普通值以及重复封装。调用立即执行一次；延迟执行由闭包显式表达。
- `f() as Result or fallback` 等价于 `(f() as Result) or fallback`。
- 普通 Result 也能使用 `or`；成功时取值，失败时才求值右侧。`or fail` 需要外层函数的错误返回类型匹配。
- `T or E` 仅允许在函数返回位置；局部变量、参数或嵌套类型需要写 Result。
- `Result.ok(name)` / `Result.err(name)` 匹配可绑定载荷，也允许 `_`。
- 必须覆盖两个分支，或提供兜底模式。
- 载荷内部的递归模式属于未选择方案（见 [语法核心修订提案](core-revision.md) §15.8）。
- Result 表达式不能作为无用语句丢弃。局部 Result 完全未使用，或在使用前被覆盖，会产生诊断。该检查基于绑定的使用情况；逐路径的线性责任证明属于独立机制。
- 函数值已实现：`T or E` 契约随函数类型保留，`fun(i32) -> i32 or E` 与 `fun(i32) -> Result[i32, E]` 是不同类型、不隐式互转，
- 见 [Lambda 与函数值规定](lambda.md)。

## 运行时与回滚

Result 的有效载荷类型覆盖标量、flat struct、托管对象与另一个 Result。复制时持有当前有效分支的对象引用，覆盖与离开作用域时释放该分支。恢复、返回与 match 解包保留正确的载荷所有权。

两种返回形式都按最外层结果标签决定 `var` 参数写回：成功提交，失败不提交。`as Result` 不改变被调用函数的判定；返回已保存的错误 Result 同样不提交。嵌套 Result 不压平，外层成功可以包含一个内部失败结果。

act 已经产生的输出及身份写入不回滚。新增测试同时验证普通数组（var 参数）的写入被撤销、身份 struct 的数组字段写入保留。

多实参调用按绑定身份检查重叠读写：同一绑定不能在多个实参中一边读取、一边写回，也不能重复作为可写参数。检查包含实参中的嵌套调用和赋值块；val/常量不能作为 `var`/`rw` 实参。两个独立的 COW 副本可以分别作为普通实参和写回实参。

前面的实参、字段或字符串操作数已产生拥有型临时值时，其后表达式提前失败会释放这些临时值。同名变量遮蔽、循环迭代及提前返回的清理由各自绑定独立管理。

## 失败回滚范围

> 明确界定 `var` 参数的事务性保证边界，**仅回滚直接参数的浅层字段**。

### 回滚覆盖

- **直接 `var` 参数**的**浅层字段赋值**（即函数体内对 `x.f = ...`、`x[i] = ...` 的写入）
- 参数绑定本身（失败时参数槽恢复为调用前的值）

### 非事务性效果

| 类别 | 说明 |
|------|------|
| 可达对象图 | 保证范围只覆盖直接参数的浅层字段；`var` 参数嵌套的值类型对象（struct/数组/variant/string）在当前实现里经入口克隆与 COW 隔离，失败后调用方观察到原值（见下方示例） |
| 身份类型句柄 | 经 `identity struct`/`mut[T]` 盒句柄的写入——共享对象已演化，不回滚 |
| 全局/静态状态 | 模块级常量、全局变量（当前无语法） |
| I/O 与外部副作用 | `print`、文件操作、C FFI 调用等 |
| 分配/释放 | 失败路径上已发生的 `retain`/`release`/`clone` |

### 约束与契约

- `fun` **禁止产生不可回滚的外部副作用**（由 Check 强制：`fun` 不能调用 act、执行 I/O 或写身份对象）
- 调用可失败函数的 `fun`，其 `var` 参数必须满足：失败路径不修改可观察状态  
  （当前由 `CoreFailOrder` 分析保证：失败前的写入标记为 conditional）
- 回滚实现在 LLVM 后端：`CoreFailOrder` 产出的 `failPlanViolation` 传递到 `CoreToLow` 的 `InoutParam.alwaysCommit=false` 分支，失败块跳过写回

### 示例

```lumos
struct Inner { v: i32 }
struct Node { v: i32, inner: Inner }
variant Err { boom }

fun mutate(var n: Node) -> i32 or Err {
    n.v = 10           // 浅层字段：失败时回滚
    n.inner.v = 20     // 嵌套的值类型对象：写入经入口克隆与 COW 隔离，失败后调用方仍见原值
    fail Err.boom
}

act main() {
    var node = Node#{ v: 1, inner: Inner#{ v: 2 } }
    mutate(node) or 0
    print(node.v)       // 输出 1
    print(node.inner.v) // 输出 2
}
```

对照：经身份类型句柄的写入在失败后保留（`fun` 不能写身份对象，下例用 `act`）：

```lumos
identity struct Cell { v: i32 }
variant Err { boom }

act touch(cell: Cell) -> i32 or Err {
    cell.v = 40
    fail Err.boom
}

act main() {
    val cell = Cell#{ v: 0 }
    touch(cell) or 0
    print(cell.v)       // 输出 40（身份写不回滚）
}
```

---

## 当前边界与兼容性

- Result 是编译器内建的参数化结果类型；用户定义泛型已另行实现（函数与 struct，语法为后缀方括号 `[T]`），但 Result 仍由编译器专门建模。
- 支持局部 val/var Result、val/var Result 参数和返回值；Result struct 字段与 mut Result 按不支持诊断处理。
- `Result.ok(...)` / `Result.err(...)` 支持显式构造与匹配；构造需要完整上下文，构造器上的独立泛型实参属于未选择方案。
- 通用容器处于未实施状态；函数类型语法、函数值与 lambda 已实现（见 [Lambda 与函数值规定](lambda.md)）。
- 失败传播的消费方式：`or fail`、`as Result`，或**在返回 `T or E` 的 `fun` 内自动传播**（签名即授权，Check 合成 `or fail`；err 类型不匹配点名，`@noautofail` 可禁用）；`act` 与 lambda 内保持显式——裸调用必须 `or fail` 或 `as Result`。`as Result` 复用转换中缀 `as` 与内建类型名 `Result`，不是独立关键字。

验证：`./gradlew --offline test`。`test/ResultTest.kt` 覆盖静态拒绝规则和运行行为；运行用例经 clang 编译并链接对象级运行时（或经 MCJIT 进程内执行），临时产物在 `${java.io.tmpdir}/lumos/` 下创建并清理。ASan 覆盖由重型测试 `test/LlvmSanitizerTest.kt` 承担（`./gradlew heavyTest --offline`）。
