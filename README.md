# lumos

一门实验性语言:值语义 struct、tagged union(`variant`)、数据表 enum、`Result<T, E>` 错误处理、
lambda 与非局部退出、显式所有权(`val` / `var` / `mut` inout 参数)。
编译到 LLVM IR,自带小型 C 运行时(引用计数)。

> **开发阶段声明**:lumos 尚在开发阶段。语言语义、语法、诊断、ABI、运行时与工具链的
> 所有约定均不稳定,随时可能更改,且**不保留兼容性**;一切以仓库当前实现、测试与
> `LumosParser.g4`/`LumosLexer.g4` 为准,不做迁移承诺。

```
act main -> i32 {
    print("hello")
    return 0
}
```

## 构建与测试

```
./gradlew test --offline     # 全量测试(含 examples 差分)
./gradlew build --offline
```

需要 JDK;LLVM / clang 仅在运行 LLVM 后端测试与编译产物时需要。

## 运行一个例子

```
./gradlew installDist --offline
build/install/lumos/bin/lumos examples/caesar.lm -o caesar
./caesar
```

`lumos [--emit-llvm] [-o out] <file>`:默认编译到二进制,`--emit-llvm` 输出 LLVM IR 文本。

## 编译器怎么读(目录地图)

数据与操作分离:**三层 IR 的节点定义**在 `lumos.ast` 子树,**变换与分析**在顶层包。

| 包 | 职责 | 关键文件 |
|---|---|---|
| `lumos.parse` | 文法到前端 AST | `Parse.kt`, `AstBuilder.kt` |
| `lumos.sema` | 类型检查、布局 | `Check.kt`(壳/相位)+ `CheckDecl.kt` / `CheckStmt.kt` / `CheckExpr.kt` / `CheckCall.kt` / `CheckType.kt`, `Layout.kt` |
| `lumos.ast` | IR 数据定义与跨层词汇 | `Shared.kt`/`TypeAst.kt`/`SemaType.kt`/`Symbol.kt`/`SharedDecl.kt`/`Pattern.kt` |
| `lumos.ast.standard` | 前端 AST 节点 | `StandardAst.kt` |
| `lumos.ast.core` | Core AST 节点(去糖后的核心) | `CoreAst.kt` |
| `lumos.ast.low` | Low AST 节点(接近 LLVM IR) | `LowAst.kt` |
| `lumos.core` | Core 上的 pass:去糖 / 规范化 / 分析 | `Desugar.kt`, `Anf.kt`, `CoreLastUse.kt`, `CoreWalk.kt`(遍历基类) |
| `lumos.low` | Core→Low 下降与 Low→LLVM 翻译 | `CoreToLow.kt`(入口与骨架), `LowerExpr.kt` 等(按职责的扩展文件) |
| `lumos.emit` | LLVM C API 封装(LowToLlvm 共用) | `LlvmSupport.kt` |
| `resources/runtime` | C 运行时(引用计数 / 字符串 / 数组) | `rt.c` |

一段源码的旅程:`parse → sema → Desugar → LowerFor → Anf → LowerIf/Match/Catch → 分析
(LastUse/FailOrder/Uniq)→ CoreCheck` 得到 Core;然后 `CoreToLow → LowCheck → LowToLlvm`
生成 LLVM IR。

## 文档

- [docs/language-design.md](docs/language-design.md) — 语言语义总览
- [docs/compiler-layers.md](docs/compiler-layers.md) — 分层设计与包结构约定
- [docs/core-ast.md](docs/core-ast.md) — Core AST 与去糖规则
- [docs/low-level-ast.md](docs/low-level-ast.md) — Low-level AST 设计与实现
- [docs/lambda.md](docs/lambda.md) — 闭包与非局部退出
- [docs/result.md](docs/result.md) — Result 与失败回滚
- [docs/enum-table.md](docs/enum-table.md) — 数据表 enum
- [docs/lsp.md](docs/lsp.md) — LSP 服务(lumos-lsp,编辑器集成)
