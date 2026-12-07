# 示例目录

本目录下的 `.lm` 文件是语言特性的单一示例，每个文件聚焦一个主题，可直接用 `lumos <file>.lm` 编译运行。

## 按特性域分类

### 基础语法
| 文件 | 特性 |
|------|------|
| `caesar.lm` | 函数、循环、字符串操作（凯撒加密） |
| `chars.lm` | char 类型、码点、大小写转换 |
| `compiletime.lm` | def 域编译期求值、顶层常量、内建纯函数 |
| `infix.lm` | 运算符优先级、复合赋值 |
| `list.lm` | 数组构造、下标、遍历 |
| `rich.lm` | 结构体、方法式调用、契约实现 |
| `stats.lm` | 统计（平均值、极值、字符频数） |

### 类型系统
| 文件 | 特性 |
|------|------|
| `bigint.lm` | 任意宽度整数（超 i64 的无界字面量） |
| `generics.lm` | 泛型函数、泛型 struct、单态化 |
| `mut.lm` | `mut[T]` 身份盒：传递即共享，写入全局可见 |
| `tour.lm` | **综合示例**：结构体、命名/匿名元组、match（守卫/struct 模式）、`T or E`、`fail`、`or` 分支、`fun`/`act`、`while`/`for-in`、泛型、契约、身份盒、并行赋值、复合赋值、顶层常量、递归 |

### 错误处理
| 文件 | 特性 |
|------|------|
| `errors.lm` | `T or E`、`variant`、`fail`、`or` 默认值、`or e =>` 绑定分支 |

### 内存与 FFI
| 文件 | 特性 |
|------|------|
| `cow.lm` | Copy-on-Write（值语义、共享引用原地写/深拷贝） |
| `ffi.lm` | C 函数声明（`ffi fun`/`ffi act`）、FFI struct |
| `section.lm` | `@section` 常量段放置与强制保留 |
| `walk.lm` | 指针、内存遍历 |

### 算法与数据结构
| 文件 | 特性 |
|------|------|
| `pal.lm` | 回文判断 |
| `rpn.lm` | 逆波兰表达式求值 |
| `search.lm` | 查找算法 |
| `sieve.lm` | 埃拉托斯特尼筛法（素数） |
| `sort.lm` | 排序算法 |
| `stack.lm` | 栈结构 |
| `vm.lm` | 简单虚拟机 |

### 其他
| 文件 | 特性 |
|------|------|
| `builtinroot.lm` | `%%` 内建根路径 |
| `contracts.lm` | 契约：能力集、限定名实现、泛型约束 |
| `lambda.lm` | lambda 与函数值：尾随 lambda（唯一语法位置）、`lambda` 内建值化、隐式参数绑定 `it`、参数类型推导、捕获快照、`leave` |
| `patterns.lm` | match 模式：字面量/范围/or/通配/守卫/struct 模式 |
| `status.lm` | 状态码、枚举式返回 |

## 测试锁定

所有 example 均由以下测试锁定，任何行为回归都会在此现形：

- `ExamplesBehaviorTest.exampleOutputsMatchGoldens`：输出逐字节等于金样
- `ExamplesBehaviorTest.exampleOutputsAreStableAcrossOptimizationSwitches`：优化开/关两态行为一致
- `ExamplesBehaviorTest.exampleOutputsAreStableAcrossLlvmOptLevels`：LLVM `-O0`/`-O2` 输出一致
- `LlvmEndToEndTest.examplesMatchExpectedOutputs`：端到端编译（LLVM IR → clang → 二进制）输出一致

新增 example 时，请在 `ExamplesBehaviorTest.kt` 和 `LlvmEndToEndTest.kt` 的 `goldens`/`exampleOutputs` map 中补上输出，再运行测试确认。
