# lumos

一门实验性语言:值语义 struct、tagged union(`variant`)、数据表 enum、`Result[T, E]` 错误处理、
lambda 与非局部退出、显式所有权(`val` / `var` / `mut` inout 参数)、
泛型与契约、`use` 文件模块(别名/`pub`/通配/目录导入)。
编译到 LLVM IR,自带小型 C 运行时(引用计数)。

> **事实源声明**:仓库当前实现、测试与 `LumosParser.g4`/`LumosLexer.g4` 是语言语义、
> 语法、诊断、ABI、运行时与工具链的唯一事实源。版本之间保持最新实现的一致性,
> 兼容性以当前实现为准。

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

`lumos [--emit-llvm] [--lint <rule>=<level>] [-o out] <file>`:默认编译到二进制,`--emit-llvm` 输出 LLVM IR 文本;
`--lint short-circuit-effects=error|warning|ignore`(默认 error)与 `--lint sibling-effects=...`(默认 warning)
控制效果风格诊断,规则见语言设计"表达式与效果风格"节。

## 编译器怎么读(目录地图)

数据与操作分离:**三层 IR 的节点定义**在 `lumos.ast` 子树,**变换与分析**在顶层包。

| 包 | 职责 | 关键文件 |
|---|---|---|
| `lumos.parse` | 文法到前端 AST、`use` 装载图 | `Parse.kt`, `AstBuilder.kt`, `Load.kt`, `FileModule.kt` |
| `lumos.sema` | 类型检查、泛型/契约解析、布局 | `Check.kt`(壳/相位)+ `CheckDecl.kt` / `CheckStmt.kt` / `CheckExpr.kt` / `CheckCall.kt` / `CheckType.kt`, `GenericCall.kt`, `GenericStruct.kt`, `Layout.kt` |
| `lumos.builtin` | 内建名录(`%%` 树/预导入别名/表驱动检查) | `BuiltinTypes.kt`, `BuiltinFuncs.kt`, `BuiltinTree.kt` |
| `lumos.ast` | IR 数据定义与跨层词汇 | `Shared.kt`/`TypeAst.kt`/`SemaType.kt`/`Symbol.kt`/`SharedDecl.kt`/`Pattern.kt`/`Conversion.kt`/`ConversionKind.kt` |
| `lumos.ast.standard` | 前端 AST 节点 | `StandardAst.kt` |
| `lumos.ast.core` | Core AST 节点(去糖后的核心) | `CoreAst.kt` |
| `lumos.ast.low` | Low AST 节点(接近 LLVM IR) | `LowType.kt`/`LowValue.kt`/`LowAst.kt`/`LowTerminator.kt` |
| `lumos.core` | Core 上的 pass:去糖 / 规范化 / 求值 / 单态化 / 分析 | `Desugar.kt`, `CoreEval.kt`, `Monomorphize.kt`, `Anf.kt`, `CoreLastUse.kt`, `CoreWalk.kt`(遍历基类) |
| `lumos.low` | Core→Low 下降与 Low→LLVM 翻译 | `CoreToLow.kt`(入口与骨架), `LowerExpr.kt` 等(按职责的扩展文件) |
| `lumos.emit` | LLVM C API 封装(LowToLlvm 共用) | `LlvmSupport.kt` |
| `resources/runtime` | C 运行时(引用计数 / 字符串 / 数组;包装层按需下沉为生成的 LLVM IR) | `rt.c` |

一段源码的旅程:`parse → Load(use 闭包) → Check → Layout → Desugar → CoreEval →
LowerFor → Anf → LowerIf → FlattenBranches → LowerMatch → LowerCatch → Monomorphize →
分析(LastUse/FailOrder/Uniq)→ CoreCheck` 得到 Core;然后
`CoreToLow → LowCheck → LowToLlvm` 生成 LLVM IR。

## 文档

- [docs/README.md](docs/README.md) — 文档规范（风格、术语、状态标注）
- [docs/language-design.md](docs/language-design.md) — 语言语义总览
- [docs/compiler-layers.md](docs/compiler-layers.md) — 分层设计与包结构约定
- [docs/core-ast.md](docs/core-ast.md) — Core AST、去糖与 def 求值
- [docs/low-level-ast.md](docs/low-level-ast.md) — Low-level AST 设计与实现
- [docs/object-model.md](docs/object-model.md) — 运行时对象模型与所有权
- [docs/ownership.md](docs/ownership.md) — 所有权语义与求解器（部分实现）
- [docs/conversions.md](docs/conversions.md) — 类型转换体系
- [docs/lambda.md](docs/lambda.md) — 闭包与非局部退出
- [docs/result.md](docs/result.md) — Result 与失败回滚
- [docs/enum-table.md](docs/enum-table.md) — 数据表 enum
- [docs/char-ops.md](docs/char-ops.md) — 字符与字符串操作
- [docs/name-system.md](docs/name-system.md) — 名字体系(`%%`/`::`/文件根/预导入)
- [docs/manifest.md](docs/manifest.md) — 项目清单规范(设计定稿,未实施)
- [docs/exit-cleanup.md](docs/exit-cleanup.md) — 程序退出清理模式(设计定稿,未实施)
- [docs/core-revision.md](docs/core-revision.md) — 语法核心修订提案
- [docs/lsp.md](docs/lsp.md) — LSP 服务(lumos-lsp,编辑器集成)
