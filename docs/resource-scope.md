# 资源作用域与清理（with）

**当前状态：设计定稿，部分实现。**  
块级作用域语法已实现：`pin` 作用域与 `with` env 遮蔽；通用 `with` 资源作用域与清理机制语法已定案，等待 `sema` 层完整落地。

## 设计原则

| 原则 | 说明 |
|------|------|
| **内存自动，资源显式** | 托管对象（struct/数组/闭包/string）的分配、COW、RC 回收对程序员不可见，交给 RC/GC 自动裁决；只有外部确定性资源（文件句柄、互斥锁、socket、C 句柄等）才需要在语法上绑定到确定的作用域。 |
| **作用域即生命周期** | 资源在 `with` 块内绑定，离开大括号时立即清理，不等函数结束，不依赖“合理时间后”回收。 |
| **清理不吞主体结果** | `with` 作为表达式，其值永远是块内尾表达式的值；清理错误不覆盖主体的 `return` 或 `fail`。 |
| **无析构钩子，无函数级 defer** | 不引入 `Drop`/`deinit`/`__exit__`；清理代码是普通的 `fun`/`act`，通过契约声明，由编译器在块退出处静态插入调用。 |
| **不可逃逸** | `with` 绑定的资源不得逃离块（不得赋给外层变量、返回、存入外层字段、捕获进 lambda），否则编译错误。 |

## 语法

沿用现有 `with` 块语法，无新关键字：

```lumos
val n = with f = open("log.txt") {
    read_all(f)
} // f 在这里关闭
```

- `with res = acquire() { body }`：`acquire()` 获取资源并绑定给 `res`；`body` 的尾表达式作为整个 `with` 表达式的值；
- 块的每一条退出路径（正常结束、`return`、`fail`、`break`、`continue`、`leave`）都会执行清理；
- 清理调用由编译器在块退出处静态插入，零运行时闭包开销。

## 清理契约：如何自定义清理代码

用户通过定义一个**清理契约**，并为资源类型实现清理函数，来指定“如何清理”。这完全复用 lumos 已有的契约系统，不需要新语法。

### 1. 声明清理契约

```lumos
contract Closeable {
    close(f: Self)
}
```

`close` 的首参数为 `Self` 接收者，返回 `Unit`（省略即 Unit），不携带错误契约。契约的声明语法见 [核心修订提案](core-revision.md) §15.7。这样避免“清理失败覆盖主体成功/失败”的复杂语义；若清理可能失败，应在函数体内用 `or` 自行处理。

### 2. 定义资源类型并实现清理

```lumos
struct File { handle: &i8 }

fun Closeable.close(f: File) {
    ffi act c_close(f.handle)   // 示意：经 ffi 关闭句柄
}
```

### 3. 使用

```lumos
val n = with f = open("log.txt") {
    read_all(f)
}
// 离开块时自动执行 close(f)
```

## 清理错误的处理

### 默认行为：clean 错误不干扰主体控制流

清理函数内部自己用 `or` 处理错误（记录、忽略、或转为日志），不影响 `with` 表达式的返回值：

```lumos
fun Closeable.close(f: File) {
    c_close(f.handle) or log("close failed: $e")
}

// 使用：极其简洁，无任何额外语法
val n = with f = open("log.txt") {
    read_all(f)
}
```

适用场景：关文件、释放锁、归还临时缓冲区——即使清理偶尔失败，也不应让整个函数的成功/失败逻辑因此混乱。

### 需要感知 clean 错误：可选后置子句

只在少数需要时，在 `with` 块后加轻量后置子句处理 clean 错误，不改变 `with` 的主体返回值：

```lumos
val n = with f = open("log.txt") {
    read_all(f)
} catch err => log("cleanup failed: $err")
```

或更贴近 lumos 现有风格：

```lumos
val n = with f = open("log.txt") {
    read_all(f)
} close err => log("cleanup failed: $err")
```

关键约定：
- `with ... { ... }` 的值永远是块内尾表达式的值；
- `catch` / `close err =>` 只处理 clean-up 阶段的错误，不干扰 `with` 的返回值；
- 主体的 `return`、`fail` 优先级高于 clean 错误，clean 错误不会覆盖主体结果。

### 不推荐：`with ... or ...`

```lumos
// 不推荐：歧义
val n = with f = open("log.txt") {
    read_all(f)
} or fallback
```

会有两个问题：
1. `e` 到底是 `read_all(f)` 的错误，还是 `close(f)` 的错误？
2. 主体已经 `return v` 或 `fail e1` 时，clean 又失败 `e2`，到底传播哪个？

因此 clean 错误不应混进 `with` 表达式的主体返回通道。

### 清理失败必须影响整体结果：显式处理

如果清理失败是业务上必须处理的（如分布式事务提交），不要依赖 `with` 的自动清理，而是在块内最后一行显式调用清理并用 `or` 处理：

```lumos
act commit() -> Unit or Err {
    val tx = begin_transaction()
    // ... 业务逻辑 ...
    
    commit_transaction(tx) or {
        log("commit failed: $e")
        return e
    }
}
```

此时编译器不会再自动调用一次 clean-up（或将资源标记为已消费），清理错误完全由程序员通过 `or` 掌控。

## 退出路径与清理时机

| 路径 | 清理行为 |
|------|----------|
| 块正常结束 | 调用清理函数 |
| `return v` | 调用清理函数，返回值 `v` 保留 |
| `fail e` | 调用清理函数，错误 `e` 继续传播 |
| `break` / `continue` | 调用清理函数，跳转正常进行 |
| `leave v`（退出 lambda） | 调用清理函数，lambda 结果 `v` 保留 |

清理不吞掉主体结果：`return` 的值和 `fail` 的错误优先保留，清理仅作为副作用执行。

## 颜色与效果检查

清理函数的颜色决定 `with` 块能否出现在何处：

- `close` 若是 `fun`：`with` 块可在 `fun` 和 `act` 中使用；
- `close` 若是 `act`：`with` 块只能在 `act` 中使用，编译器按契约签名拒绝在 `fun` 内使用。

这与 lumos 已有的效果系统对齐，不需要额外规则。

## 逃逸检查

`with` 绑定的资源**不能逃离块**，否则清理后块外代码还会持有无效句柄。编译器在块结束时拒绝：

- 将资源赋给外层变量：`var g = f`
- 将资源作为函数返回值：`return f`
- 将资源存入外层 struct 字段：`outer.field = f`
- 将资源捕获进 lambda：`{ -> f }`

这与 `pin` 的不可逃逸检查可复用同一机制。

## 示例

### 文件句柄

```lumos
act main() -> i32 {
    with f = open("data.txt") {
        val content = read_all(f)
        return parse(content)
    } // f 确定关闭，即使 return
}
```

### 互斥锁（临界区结束即释放）

```lumos
act update() -> Unit {
    with lock = mutex_lock(m) {
        // 临界区代码
    } // lock 确定释放
}
```

### 临时目录

```lumos
act work() -> Unit {
    with dir = create_temp_dir() {
        // 在 dir 内写文件
    } // 离开块时递归删除 temp dir
}
```

## 与 RC/GC 自动裁决的关系

不冲突：

| 资源种类 | 管理方式 | `with` 的角色 |
|----------|----------|---------------|
| 托管内存（struct/数组/闭包/string） | RC/GC 自动回收，程序员无感 | 不涉及 `with` |
| 外部确定性资源（文件/锁/C 句柄） | `with` 绑定到块，块结束确定释放 | 负责生命周期；clean 错误处理由清理函数或可选 `catch` 承担 |

将来无论运行时选 RC、GC 还是区域分配，普通内存对象的回收对程序员透明；`with` 只负责那些**不能靠“合理时间内”回收**的外部资源，两者分层，互不干扰。

## 已实施与未实施

- 已实施：`pin` 作用域与 `with env` 遮蔽的块级作用域语法；
- 未实施：通用资源作用域 `with res = acquire() { ... }` 的完整 `sema` 层检查（契约匹配、逃逸检查、块退出清理注入）、`catch` / `close err =>` 子句的解析与类型检查。
