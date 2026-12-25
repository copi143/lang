# 测试目录

测试文件按主题分目录，Kotlin 包名统一保持 `lumos`，Gradle 递归编译全部 `.kt` 文件。

| 目录 | 内容 |
|---|---|
| `support/` | 测试基类、LLVM/JVM/LSP 辅助、示例与 fuzz 生成器 |
| `syntax/` | 词法、语法、布局、字面量、DSL 词与语法扩展 |
| `sema/` | 类型检查、名字、契约、泛型、错误处理、模式匹配与语义规则 |
| `core/` | Core AST、去糖、所有权/别名/值域分析、内存契约、优化与证明 |
| `backend/` | LLVM/JVM 后端、Low 层、FFI/ABI、原子与 volatile |
| `stdlib/` | `resources/std` 标准库与 syscall 封装 |
| `tooling/` | LSP、CLI、项目/清单、诊断、补全、符号查询与性能基准 |
| `examples/` | `examples/` 示例行为回归 |
| `fuzz/` | 编译期与 JVM 差分 fuzz |
| `regression/` | 审计回归、超时看门狗、信任版本与版本边界 |

运行全量测试：`./gradlew --offline test`。
