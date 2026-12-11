# lumos

一门实验性编译型语言：值语义 struct、tagged union（variant）、数据表 enum、Result[T, E] 错误处理、lambda 与非局部退出、显式所有权（val / var / mut inout 参数）、
泛型与契约、use 文件模块（别名 / 可见性 prv·默认包内可见·pub / 通配 / 目录导入）
。\n编译到 LLVM IR，自带小型 C 运行时（引用计数）。

> **事实源声明**：仓库当前实现、测试与 `LumosParser.g4`/`LumosLexer.g4` 是语言语义、语法、诊断、ABI、运行时与工具链的唯一事实源。版本之间保持最新实现的一致性，兼容性以当前实现为准。

## 特性

- **值语义 struct**：字段直比，`==` 内容相等，拷贝产生独立值。
- **tagged union**：variant 带标签的和类型，支持限定名构造与穷尽 match。
- **数据表 enum**：编译期固定的行列表，首列 `name` 为主键，零载荷变体复用 flat variant 通道。
- **错误处理**：`Result[T, E]` 可存储数据类型，返回位置的 `T or E` 要求调用方立即处理，`wrap`/`or`/`fail`/`check`/`check_result` 形成完整契约。
- **lambda 与非局部退出**：捕获快照、颜色推断（fun/act）、`leave` 关键字、函数值存储/传参/返回/调用、非局部 `return`。
- **显式所有权**：`val` / `var` / `mut` inout 参数，写回与回滚，末次使用分析（LastUse）、失败回滚（FailOrder）、唯一性数据流（Uniq）。
- **泛型与契约**：混合单态化通道，泛型 fun/act 与泛型 struct，契约定义需求集，调用解析到唯一身份。
- **文件模块**：`use` 装载文件模块，支持别名 / 可见性（`prv` 只有本文件可见，什么都不写 = 包内可见，`pub` 对所有人可见）/ 通配 / 目录导入，`%%` 全路径恒可达。

## 快速开始

### 构建

```
./gradlew build --offline
```

需要 JDK。LLVM / clang 仅在运行 LLVM 后端测试与编译产物时需要。

### 测试

```
./gradlew test --offline        # 全量测试（含 examples 差分）
./gradlew build --offline       # 构建产物
./gradlew heavyTest --offline   # 重型测试（超时看门狗 / fuzz / 差分 / ASan，默认 test 不含）
```

编译期 fuzz（`CompileFuzzTest`）只要求一件事：编译器不抛非 `CompileError` 的异常。默认跑种子 1..128；
`-Plumos.fuzz.seed=N` 复现单个种子，`-Plumos.fuzz.count=N` 跑更大规模，`-Plumos.fuzz.dir=<目录>` 把生成的程序落盘。

### 运行示例

```
./gradlew installDist --offline
build/install/lumos/bin/lumos examples/caesar.lm -o caesar
./caesar
```

CLI 用法：`lumos [--emit-llvm] [--lint <rule>=<level>] [-o out] <file>`。默认编译到二进制，`--emit-llvm` 输出 LLVM IR 文本。
`--lint short-circuit-effects=error|warning|ignore`（默认 error）与 `--lint sibling-effects=...`（默认 warning）控制效果风格诊断。

示例源码：

```text
act main -> i32 {
    print("hello")
    return 0
}
```

更多示例在 `examples/` 目录：`caesar.lm`、`chars.lm`、`generics.lm`、`mut.lm`、`patterns.lm`
、`rpn.lm`、`sieve.lm`、`sort.lm`、`walk.lm` 等。

## 项目结构

```
.
├── README.md             # 项目概览与文档索引（本文件）
├── docs/                 # 语言设计与实现文档
├── examples/             # 可运行示例源码
├── resources/runtime     # C 运行时（rt.c，引用计数 / 字符串 / 数组）
├── src/                  # Kotlin 编译器源码
│   ├── antlr/            # ANTLR 文法（LumosParser.g4 / LumosLexer.g4）
│   ├── parse/            # 前端：文法到前端 AST
│   ├── ast/              # IR 节点定义（standard / core / low）
│   ├── core/             # Core 上的 pass（去糖 / 求值 / 单态化 / 分析）
│   ├── low/              # Core→Low 下降与 Low→LLVM 翻译
│   ├── emit/             # LLVM C API 封装
│   └── builtin/          # 内建名录（%% 树 / 预导入别名）
├── test/                 # 编译器测试
├── build.gradle.kts      # Gradle 构建脚本
├── settings.gradle.kts
└── gradlew               # Gradle 包装器
```

## 文档索引

所有文档遵循 `docs/README.md` 的写作规范。状态标注含义：

| 状态 | 含义 |
|---|---|
| 已实现 | 规则由当前代码与测试覆盖 |
| 部分实现 | 一部分规则已落地，其余逐项标注 |
| 设计定稿，未实施 | 语义已定，代码未落地 |
| 设计阶段 | 语义存在未选择方案 |
| 研究提案 | 跨语言比较与候选方案 |
| 开发阶段 | 文档同时覆盖已实现与未实施部分 |
| 已裁决 | 已做出设计裁决，不再引入 |

### 已实现

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/char-ops.md](docs/char-ops.md) | 字符与字符串操作：当前实现 | 已实现 |
| [docs/enum-table.md](docs/enum-table.md) | enum 数据表 | 已实现 |
| [docs/lambda.md](docs/lambda.md) | Lambda 与函数值规定 | 已实现 |
| [docs/lsp.md](docs/lsp.md) | LSP 服务（lumos-lsp） | 已实现 |
| [docs/low-level-ast.md](docs/low-level-ast.md) | Low-level AST 设计与实现 | 已实现 |
| [docs/object-model.md](docs/object-model.md) | 运行时对象模型与所有权 | 已实现 |
| [docs/mem.md](docs/mem.md) | 内存契约与 @mem 分级 | 部分实现 |
| [docs/versioning.md](docs/versioning.md) | 函数版本化与上下文敏感 ABI | 部分实现 |
| [docs/array-semantics.md](docs/array-semantics.md) | 数组语义与存储中立 | 部分实现 |
| [docs/result.md](docs/result.md) | or、Result 与 as Result：当前实现 | 已实现 |

### 开发阶段

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/language-design.md](docs/language-design.md) | 语言设计 | 开发阶段 |
| [docs/system-programming.md](docs/system-programming.md) | 系统级编程：目标环境与编译断言 | 开发阶段（arch、ffi val/@section、@symbol、syscall、&f、lm_alloc/TLSF、lm_write/lm_panic、memcpy 系自备已实现） |

### 部分实现

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/ownership.md](docs/ownership.md) | 所有权语义与求解器 | 部分实现 |

### 设计定稿，未实施

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/exit-cleanup.md](docs/exit-cleanup.md) | 程序退出清理模式 | 设计定稿，未实施 |
| [docs/manifest.md](docs/manifest.md) | 项目清单规范 | 设计定稿，期1-3已实施 |
| [docs/name-system.md](docs/name-system.md) | 名字体系 | 设计定稿，期 1/2 已实施 |

### 研究提案

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/core-revision.md](docs/core-revision.md) | 语法核心修订提案：跨语言比较与组合取舍 | 研究提案，部分实现 |

### 已裁决

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/move-borrow-syntax.md](docs/move-borrow-syntax.md) | 显式 move/borrow 语法提案 | 已裁决：暂不引入 |

### 编译器内部设计

| 文档 | 主题 | 备注 |
|---|---|---|
| [docs/compiler-layers.md](docs/compiler-layers.md) | 编译器分层 | 分层设计与包结构约定 |
| [docs/core-ast.md](docs/core-ast.md) | Core AST 与去糖 | Core AST、去糖与 def 求值 |
| [docs/conversions.md](docs/conversions.md) | 类型转换体系 | 六类转换与属性矩阵 |
| [docs/diagnostics.md](docs/diagnostics.md) | 诊断编号索引 | 编号基建已落地，按大类扫尾中 |

## 编译器目录地图

| 包 | 职责 | 关键文件 |
|---|---|---|
| `lumos.parse` | 文法到前端 AST、`use` 装载图 | `Parse.kt`, `AstBuilder.kt`, `Load.kt`, `FileModule.kt` |
| `lumos.sema` | 类型检查、泛型/契约解析、布局 | `Check.kt`, `CheckDecl.kt`, `CheckStmt.kt`, `CheckExpr.kt`, `CheckCall.kt`, `CheckType.kt`, `GenericCall.kt`, `GenericStruct.kt`, `Layout.kt` |
| `lumos.builtin` | 内建名录（%% 树 / 预导入别名 / 表驱动检查） | `BuiltinTypes.kt`, `BuiltinFuncs.kt`, `BuiltinTree.kt` |
| `lumos.ast` | IR 数据定义与跨层词汇 | `Shared.kt`, `TypeAst.kt`, `SemaType.kt`, `Symbol.kt`, `SharedDecl.kt`, `Pattern.kt`, `Conversion.kt`, `ConversionKind.kt` |
| `lumos.ast.standard` | 前端 AST 节点 | `StandardAst.kt` |
| `lumos.ast.core` | Core AST 节点（去糖后的核心） | `CoreAst.kt` |
| `lumos.ast.low` | Low AST 节点（接近 LLVM IR） | `LowType.kt`, `LowValue.kt`, `LowAst.kt`, `LowTerminator.kt` |
| `lumos.core` | Core 上的 pass：去糖 / 规范化 / 求值 / 单态化 / 分析 | `Desugar.kt`, `CoreEval.kt`, `Monomorphize.kt`, `Anf.kt`, `CoreLastUse.kt`, `CoreWalk.kt` |
| `lumos.low` | Core→Low 下降与 Low→LLVM 翻译 | `CoreToLow.kt`, `LowerExpr.kt` 等 |
| `lumos.emit` | LLVM C API 封装（LowToLlvm 共用） | `LlvmSupport.kt` |

### 一段源码的旅程

```
parse → Load(use 闭包) → Check → Layout → Desugar → CoreEval →
LowerFor → Anf → LowerIf → FlattenBranches → LowerMatch → LowerCatch →
Monomorphize → 分析(LastUse/FailOrder/Uniq) → CoreCheck   得到 Core
CoreToLow → LowCheck → LowToLlvm   生成 LLVM IR
```

## 开发

- 文档改写原则：先删除明确的旧迁移记录，再处理历史表述，最后处理超长行；拆分按中文句终止符进行，表格行和代码定义行不拆分。
- 提交所有文档更改到 git：`git add docs/ && git commit`。

## 许可

本项目为实验性语言研究项目，文档与代码随实现演进，以当前实现为准。