# 示例目录

示例按**是否需要清单**分为两类，再按主题归类：

- `no-manifest/`：无清单单文件示例，可直接用 `lumos <file>.lm` 编译运行。
- `with-manifest/`：带 `lumos.toml` 的多文件/多包项目，用 `lumos`、`lumos run`、`lumos build` 或 `--manifest <path>` 运行。

## no-manifest/（无清单）

### basics/ 基础语法
| 文件 | 特性 |
|------|------|
| `caesar.lm` | 函数、循环、字符串操作（凯撒加密） |
| `chars.lm` | char 类型、码点、大小写转换 |
| `compiletime.lm` | def 域编译期求值、顶层常量、内建纯函数 |
| `infix.lm` | 中缀表达式求值器：struct 游标与 `inout` 参数、递归下降处理运算符优先级、`T or E` 错误恢复 |
| `rich.lm` | variant 声明与带载荷构造、match 模式、递归函数、bool 条件 |
| `stats.lm` | 泛化数组 `[f64]`/`[char]`/`[bool]`：统计、词表、标志位 |
| `walk.lm` | for-in 遍历：数组元素与 string 标量 |

### types/ 类型系统
| 文件 | 特性 |
|------|------|
| `bigint.lm` | 任意宽度整数（超 i64 的无界字面量） |
| `generics.lm` | 泛型函数、泛型 struct、单态化 |
| `mut.lm` | `mut[T]` 身份盒：传递即共享，写入全局可见 |
| `tour.lm` | **综合示例**：结构体、命名/匿名元组、match（守卫/struct 模式）、`T or E`、`fail`、`or` 分支、`fun`/`act`、`while`/`for-in`、泛型、契约、身份盒、并行赋值、复合赋值、顶层常量、递归 |

### errors/ 错误处理
| 文件 | 特性 |
|------|------|
| `errors.lm` | `T or E`、`variant`、`fail`、`or` 默认值、`or` 右侧的隐式错误绑定 `e` |

### memory-ffi/ 内存与 FFI
| 文件 | 特性 |
|------|------|
| `cow.lm` | Copy-on-Write（值语义、共享引用原地写/深拷贝） |
| `ffi.lm` | C 函数声明（`ffi fun`/`ffi act`）、FFI struct |
| `section.lm` | `@section` 常量段放置与强制保留 |
| `vectors.lm` | `&f` 函数地址、链接期常量、`@section` 中断向量表 |

### algorithms/ 算法与数据结构
| 文件 | 特性 |
|------|------|
| `list.lm` | 手写列表 `ListI32`：`pub` 声明、`inout` 参数写回、方法式（UFCS）调用、值语义（拷贝后写入不外泄）、`prv` 私有函数 |
| `pal.lm` | 回文判断 |
| `rpn.lm` | 逆波兰表达式求值 |
| `search.lm` | 查找算法 |
| `sieve.lm` | 埃拉托斯特尼筛法（素数） |
| `sort.lm` | 排序算法 |
| `stack.lm` | 栈结构 |
| `vm.lm` | 简单虚拟机 |

### misc/ 其他语言机制
| 文件 | 特性 |
|------|------|
| `builtinroot.lm` | `%%` 内建根路径 |
| `contracts.lm` | 契约：能力集、限定名实现、泛型约束 |
| `lambda.lm` | lambda 与函数值：尾随 lambda（唯一语法位置）、`lambda` 内建值化、隐式参数绑定 `it`、参数类型推导、捕获快照、`leave` |
| `patterns.lm` | match 模式：字面量/范围/or/通配/守卫/struct 模式 |
| `status.lm` | enum 数据表：`.name`、列访问、`name` 列的字符串比较 |

## with-manifest/（有清单）

### apps/ 多包应用
| 项目 | 特性 |
|------|------|
| `greeter/` | 根包 + path 依赖库：`lumos.toml` 声明 `[deps]`，库用 `pub` 导出，应用用 `use ::greeter.*` 通配导入，并在本地模块用 `pub use ::greeter.VERSION` 转发 |

运行方式：

```bash
# 在示例项目目录内
cd examples/with-manifest/apps/greeter
lumos run

# 或在仓库根显式指定清单
build/install/lumos/bin/lumos run --manifest examples/with-manifest/apps/greeter/lumos.toml
```

预期输出：

```text
Hello, Lumos!
v0.1.0
0.1.0
```

## 测试锁定

所有示例由以下测试锁定，任何行为回归都会在此现形：

- `ExamplesBehaviorTest.exampleOutputsMatchGoldens`：输出逐字节等于金样
- `ExamplesBehaviorTest.exampleOutputsAreStableAcrossOptimizationSwitches`：优化开/关两态行为一致
- `ExamplesBehaviorTest.exampleOutputsAreStableAcrossLlvmOptLevels`：LLVM `-O0`/`-O2` 输出一致
- `LlvmEndToEndTest.examplesMatchExpectedOutputs`：端到端编译（LLVM IR → clang → 二进制）输出一致
- `LlvmSanitizerTest.examplesRunCleanUnderAsan`：ASan 下无内存错误（重型测试）

带清单示例由 `ExamplesBehaviorTest` 与 `LlvmEndToEndTest` 按清单模式编译运行并核对金样；JVM 后端测试覆盖无清单示例。

新增 example 时，请在 `ExamplesBehaviorTest.kt` 和 `LlvmEndToEndTest.kt` 的 `goldens`/`exampleOutputs` map 中补上输出，再运行测试确认。
