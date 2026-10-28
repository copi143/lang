# Core AST 与去糖

## 目标

在 surface AST 和后端之间增加一层独立的核心 AST，避免后端直接理解全部源语言语法，同时保持现有用户诊断不变。

当前采用分阶段方案：先把函数体从 surface AST 中分离出来，去掉纯表达式包装，并让 LLVM 后端只消费 Core AST；`for`、`if` 表达式、`match`、`or`、lambda 等高层节点仍保留在 Core 中，后续再逐步下降。

## 流程

当前编译路径：

```text
Source
  -> Parse（surface AST）
  -> Check（名字、类型、效果、lambda 捕获/逃逸、别名规则）
  -> Layout（surface，类型/声明级信息）
  -> Desugar（保留符号/类型/声明级信息）
  -> CoreLastUse（Core 上的末次使用分析）
  -> CoreFailOrder（Core 上的失败回滚分析）
  -> CoreUniq（Core 上的唯一性数据流分析）
  -> CoreCheck（内部不变量）
  -> LlvmEmitter（LLVM IR）
```

## 当前去糖边界

`src/core/Desugar.kt` 当前做以下转换：

- `GroupExpr` -> 内部表达式
- `WrapExpr` -> 内部表达式（类型检查已经完成，运行时无需额外节点）
- 函数体从 surface `Block` 转成 `CoreBlock`
- 顶层函数声明、struct/enum/const/mark 声明继续复用 surface 声明和类型节点
- lambda 的捕获、颜色、返回目标、非局部出口标记复制到 `CoreLambdaExpr`

`src/core/CoreLastUse.kt` 执行末次使用分析，把 move 位点写到 `CoreNameExpr.move`。`src/core/CoreFailOrder.kt` 执行失败回滚分析，填充 `CoreFunction.failPlanViolation`。`src/core/CoreUniq.kt` 最后执行唯一性数据流分析，填充 `CoreFunction.normal` / `unique` 的 `skip` 和 `uniqueCalls`。

`for`、`if` 表达式、`match`、`or`、lambda 仍作为高层 Core 节点存在，因此这一阶段主要建立稳定的中间层边界，而不是一次性把所有语法都降到最小 IR。

## CoreCheck

`src/core/CoreCheck.kt` 只检查内部不变量，不承担用户可见诊断：

- 顶层声明中不再包含 surface `FunDecl`
- 函数名不重复
- `CoreNameExpr` / `CoreNameLValue` 都已完成符号解析
- `CoreNameExpr.move` 只出现在本地绑定上
- Core 表达式不再带 `SemaType.Error`
- lambda 已有推断后的函数类型
- `CoreFnAnalysis` 的 `skip` / `uniqueCalls` 只引用当前函数体内的 Core 节点

名字、类型、错误处理和别名错误仍由 surface `Check` 报出；CoreCheck 失败表示编译器内部去糖或映射有 bug。

## 后续下降路径

1. 把 `for` 降成显式索引、长度和控制流。
2. 把表达式形式的 `if` / block 值降成临时变量和语句。
3. 把 `match` 降成标签判断和绑定语句。
4. 把 `or` / `fail` 降成显式 Result 检查和传播。
5. 把 lambda 降成显式闭包转换、捕获环境和非局部出口帧。

## 测试

- `test/CoreAstTest.kt`：验证表达式包装被去掉、lambda 元数据保留、声明和函数体分离、CoreLastUse 的 move 判定、CoreCheck 能拒绝未解析名字。
- `test/CoreLastUseTest.kt` / `test/CoreFailOrderTest.kt` / `test/CoreUniqTest.kt`：在样本上断言 move 数量、violation、`skip` / `uniqueCalls` 和唯一变体生成。
- 现有 LLVM 语义、IR、非局部出口、示例和 ASan 测试覆盖 Core -> LLVM 的端到端行为。
