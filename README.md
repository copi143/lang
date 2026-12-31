# lumos

一门实验性编译型语言：值语义 struct、tagged union（variant）、数据表 enum、`Result[T, E]` 错误处理、lambda 与非局部退出、显式所有权（`val` / `var` / `inout` 参数）、
泛型与契约、use 文件模块（别名 / 可见性 prv·默认包内可见·pub / 通配 / 目录导入）。
编译到 LLVM IR，自带小型 C 运行时（引用计数）；另一个后端直接生成 JVM 字节码（`--emit-jvm`）。

> **事实源声明**：仓库当前实现、测试与 `LumosParser.g4`/`LumosLexer.g4` 是语言语义、语法、诊断、ABI、运行时与工具链的唯一事实源。版本之间保持最新实现的一致性，兼容性以当前实现为准。

## 特性

- **值语义 struct**：字段直比，`==` 内容相等，拷贝产生独立值。
- **tagged union**：variant 带标签的和类型，支持限定名构造与穷尽 match。
- **数据表 enum**：编译期固定的行列表，首列 `name` 为主键，零载荷变体复用 flat variant 通道。
- **标准库 std**：随编译器分发的普通依赖包，提供 syscall、I/O、文件、时间、文本、数学、集合、路径、格式化与随机数模块，见 [系统级编程](docs/system-programming.md) §6。
- **错误处理**：`Result[T, E]` 可存储数据类型，返回位置的 `T or E` 要求调用方立即处理，`or`/`fail`/`as Result` 构成立即处理契约。
- **lambda 与非局部退出**：捕获快照、颜色推断（fun/act）、`leave` 关键字、函数值存储/传参/返回/调用、非局部 `return`。
- **显式所有权**：`val` / `var` / `inout` 参数（`val` 只读副本、`var` 函数内可重绑定局部副本、`inout` 事务性写回与回滚），末次使用分析（LastUse）、失败回滚（FailOrder）、唯一性数据流（Uniq）。
- **编译期整数**：`int` / `sint` / `uint` 提供任意精度阶段计算；签名含这些类型的 `def` 强制编译期执行并消去，`as/to` 显式物化为定宽整数。
- **三值逻辑**：`tribool` 取 `true` / `false` / `unknown`，`!`、`&&`、`||` 按 Kleene 三值逻辑运算，`match` 须覆盖全部三个值，见 [语言设计](docs/language-design.md)「类型与表达式」。
- **泛型与契约**：混合单态化通道，泛型 fun/act 与泛型 struct，契约定义需求集，方法式调用解析到唯一身份或 `default` 行指定的默认身份，其余身份用限定式。
- **文件模块**：`use` 装载文件模块，支持别名 / 可见性（`prv` 只有本文件可见，什么都不写 = 包内可见，`pub` 对所有人可见）/ 通配 / 目录导入，`%%` 全路径恒可达。
- **双后端**：原生后端（LLVM IR + 引用计数 C 运行时）与 JVM 字节码后端消费同一份 Core，可观察行为一致；`./gradlew jvmTest` 让同一套语义用例在两个后端上运行并逐字节比对输出，见 [JVM 字节码后端](docs/jvm-backend.md)。
- **可选 checked arithmetic**：`@checked` 对局部整数 `add/sub/mul/div/mod/shift/neg/cast` 做值域证明，能证明则消除 overflow 检查，证出为假则报编译错误 `[TYP-005]`，不能证明则保留运行时检查；固定/动态数组下标也可在可证时消除边界检查——循环归纳（for-in/while，步长与条件界形态见文档 §2.1）、函数契约 `@requires`/`@ensures` 与循环不变量 `invariant(cond)` 都为证明提供事实；默认 wrap 语义不变，见 [Checked Arithmetic](docs/checked-arithmetic.md)。
  `ffi` 声明可经 `@jvmStatic` / `@jvmMethod` / `@jvmNew` 绑定到 Java 方法（原生后端仍绑 C 符号），不透明外部类型 `opaque` 在两个后端上传送外部对象的句柄。

## 快速开始

### 构建

```
./gradlew build --offline
```

需要 JDK 25（Gradle toolchain，见 `build.gradle.kts` 的 `jvmToolchain(25)`）。LLVM / clang 仅在运行 LLVM 后端测试与编译产物时需要。

### 测试

```
./gradlew test --offline        # 全量测试（含 examples 差分与 JVM 后端的固定期望用例）
./gradlew build --offline       # 构建产物
./gradlew jvmTest --offline     # JVM 字节码后端差分（语义用例改在 JVM 后端上运行，输出与原生期望比对）
./gradlew heavyTest --offline   # 重型测试（超时看门狗 / fuzz / 差分 / ASan，默认 test 不含）
```

编译期 fuzz（`CompileFuzzTest`）只要求一件事：编译器不抛非 `CompileError` 的异常。默认跑种子 1..128；
`-Plumos.fuzz.seed=N` 复现单个种子，`-Plumos.fuzz.count=N` 跑更大规模，`-Plumos.fuzz.dir=<目录>` 把生成的程序落盘。

### 运行示例

```
./gradlew installDist --offline
build/install/lumos/bin/lumos examples/no-manifest/basics/caesar.lm -o caesar
./caesar
```

带清单的多包示例：

```
build/install/lumos/bin/lumos run --manifest examples/with-manifest/apps/greeter/lumos.toml
```

CLI 用法：`lumos [--emit-llvm | --emit-jvm] [--arch <key>] [--env <spec>] [--mode fast|full] [-Xno-verify] [-O0..-O3] [--lint <slug>=<level>] [-o out] <file>`。
默认编译到二进制，`--emit-llvm` 输出 LLVM IR 文本，`--emit-jvm` 生成 JVM 字节码（`-o x.jar` 可执行 jar，`java -jar` 直接运行；`-o 目录` 类目录；见 [JVM 字节码后端](docs/jvm-backend.md)）；`--arch`/`--env` 声明目标（缺省宿主，见 [系统级编程](docs/system-programming.md) §2），
`--mode fast` 把代码生成档收缩为外部可达闭包（缺省 `full`，见 [编译管线](docs/pipeline.md)），`-Xno-verify` 关闭 Core 形态逐 pass 验证，`-O0..-O3` 是 clang 优化级别（默认 `-O2`）。
清单模式：在含 `lumos.toml` 的目录下 `lumos`、`lumos run` 或 `lumos build`，也可用 `--manifest <path>` 显式指定清单，见 [项目清单规范](docs/manifest.md)。
`--lint <slug>=error|warning|ignore` 按 slug 调整诊断级别（如 `--lint sibling-effect=error`）；slug 与默认级别见 [诊断编号索引](docs/diagnostics.md)。
按文件的级别用文件头注解 `@file [ @lint("sibling-effect=error"), ]`，只作用于所在文件（见 [语言设计](docs/language-design.md)「文件头」）。

示例源码：

```lumos
act main -> i32 {
    print("hello")
    return 0
}
```

更多示例在 `examples/` 目录，按 `no-manifest/`（无清单单文件）与 `with-manifest/`（带清单多包项目）分类；
无清单示例再按 `basics/`、`types/`、`errors/`、`memory-ffi/`、`algorithms/`、`misc/` 归类，
带清单示例见 `with-manifest/apps/greeter/`。

## 项目结构

```
.
├── README.md             # 项目概览与文档索引（本文件）
├── docs/                 # 语言设计与实现文档
├── examples/             # 可运行示例：no-manifest/（无清单）与 with-manifest/（有清单）
├── resources/baremetal   # 裸机目标（thumbv7m）的链接脚本、向量表与头文件垫片
├── resources/recast      # 内建 Core 等价规则（core/*.lr），构建期证明后打包为受信注册表
├── resources/runtime     # C 运行时（rt.c：引用计数 / 字符串 / 数组 / Map）与 .lm 内置运行时
├── resources/std         # 随编译器分发的标准库包（std = "default"）
├── src/                  # Kotlin 编译器源码
│   ├── antlr/            # ANTLR 文法（LumosParser.g4 / LumosLexer.g4）
│   ├── standard/         # 前端：parse/（文法到前端 AST、use 装载图）、lowering/（去糖与 def 求值）
│   ├── ast/              # IR 节点定义（standard / core / low）
│   ├── sema/             # 类型检查、泛型/契约解析、布局
│   ├── core/             # Core 上的 pass（passes/）、Core→Low 下降（lowering/）、管线与验证（pipeline/）
│   ├── dsl/              # DSL 展开层（处理器接口与内嵌 regmap 处理器）
│   ├── low/              # Low 验证、Low→LLVM 翻译与 ffi ABI
│   ├── builtin/          # 内建名录（%% 树 / 预导入别名）
│   ├── entry/            # CLI 编译器入口（Compiler.kt）与 LSP 服务（lsp/）
│   ├── project/          # 项目层：清单校验、依赖图遍历（loader/）、随编译器分发的 std 包
│   ├── proof/            # 证明请求与结果；值域分析（range/：区间运算、局部值域分析与下标证明内核）
│   ├── recast/           # Recast 源码变换与 Core 等价规则（core/：规则 DSL、构建期证明、受信注册表）
│   ├── jvm/              # JVM 字节码后端（JvmBackend、BodyGen、JvmArtifact；rt/ 运行时类）
│   ├── pipeline/         # 按需编译的节点账本与调度器
│   └── shared/           # 跨层工具：诊断、emit/（LLVM C API 封装）、文件系统、目标三元组
├── test/                 # 编译器测试（按主题分目录，见 test/README.md）
├── build.gradle.kts      # Gradle 构建脚本
├── settings.gradle.kts
└── gradlew               # Gradle 包装器
```

## 文档索引

所有文档遵循 [`docs/README.md`](docs/README.md) 的写作规范；下表「状态」一栏的取值与含义见该规范 §3。

### 已实现

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/char-ops.md](docs/char-ops.md) | 字符与字符串操作：当前实现 | 已实现 |
| [docs/dsl.md](docs/dsl.md) | DSL 词（名字紧贴反引号的原始正文；接口与内嵌处理器） | 词法、文法与内嵌处理器已实现，jar 扩展包未接入 |
| [docs/enum-table.md](docs/enum-table.md) | enum 数据表 | 已实现 |
| [docs/lambda.md](docs/lambda.md) | Lambda 与函数值规定 | 已实现 |
| [docs/lsp.md](docs/lsp.md) | LSP 服务（lumos-lsp） | 已实现 |
| [docs/low-level-ast.md](docs/low-level-ast.md) | Low-level AST 设计与实现 | 已实现 |
| [docs/jvm-backend.md](docs/jvm-backend.md) | JVM 字节码后端：命令行、产物、值表示、语义对应与边界 | 已实现 |
| [docs/object-model.md](docs/object-model.md) | 运行时对象模型与所有权 | 已实现 |
| [docs/mem.md](docs/mem.md) | 内存契约与 @mem 分级 | 部分实现 |
| [docs/versioning.md](docs/versioning.md) | 函数版本化与上下文敏感 ABI | 部分实现 |
| [docs/array-semantics.md](docs/array-semantics.md) | 数组语义与存储中立 | 部分实现 |
| [docs/result.md](docs/result.md) | or、Result 与 as Result：当前实现 | 已实现 |
| [docs/union.md](docs/union.md) | 联合类型 `(A \| B \| C)`：当前实现 | 已实现 |

### 开发阶段

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/language-design.md](docs/language-design.md) | 语言设计 | 开发阶段 |
| [docs/system-programming.md](docs/system-programming.md) | 系统级编程：目标环境与编译断言 | 开发阶段（arch、ffi val/@section、@symbol、syscall、&f、Volatile[T]、Atomic[T]、lm_alloc/TLSF、lm_write/lm_panic、memcpy 系自备已实现） |

### 设计阶段

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/flags.md](docs/flags.md) | 位标志与多状态字段（flags） | 设计阶段 |

### 部分实现

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/ownership.md](docs/ownership.md) | 所有权语义与求解器 | 部分实现 |
| [docs/resource-scope.md](docs/resource-scope.md) | 资源作用域与清理（with） | 设计定稿，部分实现（`pin`、`with env` 已实现） |

### 设计定稿，未实施

| 文档 | 主题 | 状态 |
|---|---|---|
| [docs/exit-cleanup.md](docs/exit-cleanup.md) | 程序退出清理模式 | 设计定稿，未实施 |
| [docs/manifest.md](docs/manifest.md) | 项目清单规范 | 设计定稿，期 1-4 已实施（层 2 lock 随包管理器落地） |
| [docs/name-system.md](docs/name-system.md) | 名字体系 | 设计定稿，期 1-4 已实施（收编 `+` 随 registry 留位） |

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
| [docs/pipeline.md](docs/pipeline.md) | 编译管线：按需编译架构 | 部分实现（纵切片 1-4 已落地，切片 5 未实施） |
| [docs/conversions.md](docs/conversions.md) | 类型转换体系 | 六类转换与属性矩阵 |
| [docs/recast.md](docs/recast.md) | Recast 源码变换与受信 Core 等价重写 | 等价重写与参数化代数证明器已实现 |
| [docs/checked-arithmetic.md](docs/checked-arithmetic.md) | `@checked` 值域证明与检查消除：`assert`、`invariant`、`@requires`/`@ensures`、下标证明与循环归纳 | 已实现（opt-in） |
| [docs/pointer-safety.md](docs/pointer-safety.md) | 指针与别名安全：证明方向 | 开发阶段（阶段 1、阶段 2 与阶段 3 前段已实现；阶段 3 后段的槽代际陈述未实施） |
| [docs/diagnostics.md](docs/diagnostics.md) | 诊断编号索引 | 编号基建已落地，按大类扫尾中 |

## 编译器目录地图

| 包 | 职责 | 关键文件 |
|---|---|---|
| `lumos.standard.parse` | 文法到前端 AST、`use` 装载图与可见面 | `Parse.kt`, `AstBuilder.kt`, `Load.kt`, `FileModule.kt`, `GlobalRootLoader.kt`, `LayoutCheck.kt` |
| `lumos.standard.lowering` | 去糖（surface AST → Core）与 def 编译期求值 | `Desugar.kt`, `CoreEval.kt` |
| `lumos.sema` | 类型检查、泛型/契约解析、编译期整数、ffi 声明的 JVM 绑定核对、布局 | `Check.kt`, `CheckDecl.kt`, `CheckStmt.kt`, `CheckExpr.kt`, `CheckCall.kt`, `CheckType.kt`, `GenericCall.kt`, `GenericStruct.kt`, `PhaseInt.kt`, `CheckJvmBinding.kt`, `Layout.kt` |
| `lumos.builtin` | 内建名录（%% 树 / 预导入别名 / 表驱动检查） | `BuiltinTypes.kt`, `BuiltinFuncs.kt`, `BuiltinTree.kt` |
| `lumos.ast` | IR 数据定义与跨层词汇 | `Shared.kt`, `TypeAst.kt`, `SemaType.kt`, `Symbol.kt`, `SharedDecl.kt`, `Pattern.kt`, `Conversion.kt`, `ConversionKind.kt` |
| `lumos.ast.standard` | 前端 AST 节点 | `StandardAst.kt` |
| `lumos.ast.core` | Core AST 节点（去糖后的核心） | `CoreAst.kt` |
| `lumos.ast.low` | Low AST 节点（接近 LLVM IR） | `LowType.kt`, `LowValue.kt`, `LowAst.kt`, `LowTerminator.kt` |
| `lumos.core.passes` | Core 上的 pass：结构下降、单态化、等价重写、证明与检查消除、内存与别名的数据流事实、逃逸分析、栈化与版本化、所有权分析 | `LowerFor.kt`, `Anf.kt`, `LowerMatch.kt`, `LowerCatch.kt`, `Monomorphize.kt`, `RecastOptimize.kt`, `CheckedArithmetic.kt`, `MemoryFlow.kt`, `AliasFlow.kt`, `FfiPermissionCheck.kt`, `FieldWriteFusion.kt`, `EscapeAnalysis.kt`, `Stackify.kt`, `Versionize.kt`, `SlotResolve.kt`, `NoHeap.kt`, `CoreOwnership.kt` |
| `lumos.core.lowering` | Core→Low 下降 | `CoreToLow.kt`, `LowerExpr.kt`, `LowerOwnership.kt`, `LowerLambda.kt` 等 |
| `lumos.core.pipeline` | pass 编排与形态契约验证 | `CorePipeline.kt`, `CoreForm.kt`, `CoreVerifier.kt` |
| `lumos.dsl` | DSL 展开层：处理器接口与内嵌 regmap 处理器 | `DslApi.kt`, `BuiltinDsl.kt`, `RegMapDsl.kt` |
| `lumos.recast` | Recast 源码变换：规则文件的解析与文本编辑（`lumos recast`，不进入编译管线） | `DslAst.kt`, `DslVisitor.kt`, `RecastRunner.kt`, `FactStore.kt`, `SemanticFact.kt` |
| `lumos.recast.core` | Core 等价重写：规则应用、规则 DSL、构建期证明与已验证注册表 | `CoreRewriteRules.kt`, `CoreRuleDsl.kt`, `CoreRuleProof.kt`, `SimpleTheoremProver.kt`, `ProofObligations.kt`, `VerifiedRuleRegistry.kt` |
| `lumos.proof` | 统一证明请求与结果；区间运算、局部值域分析与数组下标证明内核 | `ProofApi.kt`, `range/Range.kt`, `range/RangeAnalysis.kt`, `range/BoundsProof.kt` |
| `lumos.low` | Low 验证、Low→LLVM 翻译、ffi ABI 分类 | `LowCheck.kt`, `LowToLlvm.kt`, `FfiAbi.kt` |
| `lumos.jvm` | JVM 字节码后端（Core → 类文件）与产物的运行时类 | `JvmBackend.kt`, `BodyGen.kt`, `JvmBindingGen.kt`, `JvmTypes.kt`, `JvmArtifact.kt`, `rt/Rt.kt` |
| `lumos.shared.emit` | LLVM C API 封装与运行时源清单 | `LlvmSupport.kt`, `LlvmJit.kt`, `RtSources.kt` |
| `lumos.project` | 项目层：清单校验、依赖图的单次遍历（缓存、去重、环检测）、随编译器分发的 std 包 | `Manifest.kt`, `ProjectModel.kt`, `loader/ProjectLoader.kt`, `BundledStd.kt` |
| `lumos.entry` | CLI 编译器入口与 LSP 服务 | `Compiler.kt`, `lsp/` |
| `lumos.pipeline` | 按需编译的节点账本与调度器 | `Demand.kt` |

### 一段源码的旅程

```
Parse → Load(use 闭包) → Check → Layout → Desugar → CoreEval →
LowerFor → BoundsProve → Anf → LowerIf → FlattenBranches → LowerMatch → LowerCatch →
Monomorphize → RecastOptimize → CheckedArithmetic → FfiPermissionCheck → FieldWriteFusion → EscapeAnalysis
→ Stackify → CallGraph → StackifyLambda → Versionize → MemoryFlow → SlotResolve → NoHeap →
CoreLastUse → CoreFailOrder → CoreUniq     得到 Core（每个 pass 前后由 CoreVerifier 验证形态）
CoreToLow → LowCheck → LowToLlvm            生成 LLVM IR
JvmBackend（--emit-jvm）                   生成 JVM 字节码，见 docs/jvm-backend.md
```

## 开发

- 文档改写原则：先删除明确的旧迁移记录，再处理历史表述，最后处理超长行；拆分按中文句终止符进行，表格行和代码定义行不拆分。
- 提交所有文档更改到 git：`git add docs/ && git commit`。

## 许可

本项目为实验性语言研究项目，文档与代码随实现演进，以当前实现为准。