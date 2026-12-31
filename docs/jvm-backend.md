# JVM 字节码后端

**当前状态：已实现。**

本文定义 lumos 的第二个代码生成后端：把完全下降的 Core 程序编译成 JVM 字节码。本文覆盖定位、命令行、产物形态、值表示、语义对应、可观察行为、测试方式与边界。语言语义由各专题文档定义，本文只描述它在 JVM 上的实现映射：原生后端的管线见 [编译管线](pipeline.md) 与 [编译器分层](compiler-layers.md)，值语义与写回规则见 [对象模型](object-model.md)、[Result](result.md)、[Lambda 与函数值](lambda.md)。

## 1. 定位

- 两个后端消费同一份 Core：`Compiler().lowerToCore(...)` 的返回值（每个 pass 前后由 `CoreVerifier` 验证形态的最终 Core）既交给原生路径的 `CoreToLow`，也交给 JVM 后端的 `JvmBackend`。
- 原生路径经 `CoreToLow -> LowCheck -> LowToLlvm` 生成 LLVM IR 并链接 C 运行时。JVM 路径由 Core 直接生成类文件，运行时是 `src/jvm/rt/Rt.kt` 编译出的 `lumos.jvm.rt.*` 类。
- 两个后端的可观察行为一致：`./gradlew jvmTest` 让同一套语义用例在两个后端上运行并逐字节比对输出（见 §6）。

## 2. 命令行

```text
lumos --emit-jvm [-o out] <file>
```

| `-o` | 产物 | 运行方式 |
|---|---|---|
| `x.jar` | 可执行 jar：生成的类、运行时类与 Kotlin 标准库 | `java -jar x.jar` |
| 目录 | 类目录：生成的类与运行时类 | `java -cp 目录:<kotlin-stdlib 的 jar> Lm.Program`（入口类随入口文件的 `@jvmPackage` 变，见 §3） |
| 省略 | 当前目录下的 `<stem>.jar`，与原生产物 `<stem>` 同一约定 | `java -jar <stem>.jar` |

- `--emit-jvm` 与 `--emit-llvm` 互斥。
- `--arch`、`--env` 与 `-O0..-O3` 作用于原生产物；JVM 产物在 JVM 上运行，由 JIT 编译。
- 程序用到 §7 列出的目标相关特性时，编译器输出`JVM 字节码后端不支持:…`并以退出码 1 结束。
- 产物在 JDK 25 及以上的运行时上执行：运行时类随编译器以工具链 25 编译，生成的类是 class 文件版本 17。
- 可执行 jar 的条目带固定时间戳，同样的源程序得到逐字节相同的 jar；`Main-Class` 是入口类，入口文件写了 `@jvmPackage` 时它在那个包里。

示例：

```bash
./gradlew installDist --offline
build/install/lumos/bin/lumos --emit-jvm -o tour.jar examples/no-manifest/types/tour.lm
java -jar tour.jar
```

`tour.jar` 的输出与 `examples/no-manifest/types/tour.lm` 的原生可执行文件逐字节一致；`test/backend/JvmEndToEndTest.kt` 对全部无清单示例做这项比对。

## 3. 产物形态

| 类 | 内容 |
|---|---|
| `Lm/Program` | 没写 `@jvmPackage` 的文件的顶层函数是它的静态方法（`lm_<名字>`）；链接期常量是它的静态字段；入口文件没写 `@jvmPackage` 时 lumos 的 `main` 另有 JVM 入口 `main(String[])` |
| `Lm/S_<name>` | 每个 struct（含元组、泛型实例）一个类：字段按声明序，带 `lm$clone`（浅拷贝）与 `lm$eq`（逐字段值相等） |
| `Lm/V_<name>` | flat 通道之外的每个变体类型一个类：`tag` 与载荷联合槽（`i`、`d`、`o`） |
| `Lm/Lambda_<n>` | 每个 lambda 一个类，实现函数类型接口；捕获是字段，构造时拷入 |
| `Lm/A_<fn>` | 具名函数作值时的适配器单例 |
| `lumos/jvm/rt/Fn$<签名>` | 按函数类型签名生成的接口，方法 `call` |

- JVM 入口调用 lumos 的 `main`，返回值作进程退出码；它在入口文件所在单元的程序类里（见下）。
- trap 的报告方式与退出码见 §5.4。

### 文件单元与 `@jvmPackage`

- 没写 `@jvmPackage` 的文件全部落在默认单元：包 `Lm`、程序类 `Lm/Program`。
- 文件头写了 `@jvmPackage("com.acme.math")` 的文件自成单元，落在包 `com.acme.math`：
  - 它的顶层函数是类 `com.acme.math.<类名>` 的静态方法。入口文件的类叫 `Program`；其余文件按文件名取名（`my_lib.lm` → `My_lib`：首字母大写，非法字符换成 `_`）。
  - 它声明的 struct、变体，体内创建的 lambda 与具名函数的适配器类也生成在这个包里。
  - 同一包里两个文件的类名相同时，后者追加序号（`Util`、`Util_2`）。
- 单元之间经 public 静态方法互相调用，跨单元的类型引用照常。
- 包名的形态由 Check 核对：非空、以点分隔、每段是 Java 标识符且在 Java 关键字之外；同一文件只出现一次。写在声明上时诊断为「只能写在文件头」。
- `@jvmPackage` 是 JVM 后端的提示：原生后端接受它，生成的原生程序与不写时相同。
- 预导入函数与编译器注入的错误变体是编译器自带的，始终留在 `Lm`。

## 4. 值表示

| lumos 类型 | JVM 形态 |
|---|---|
| `bool`、`char`、宽度 ≤ 32 的整数 | `int`；窄宽度在运算后按位宽与符号归一化 |
| 宽度 33..64 的整数 | `long` |
| 宽度 > 64 的整数 | `java.math.BigInteger`；槽内恒为该类型的数学值（有符号可为负，无符号非负），运算后由 `Rt.bigNorm` 归一化 |
| `tribool` | `int`，值为编码 `0`/`1`/`2`（`false`/`true`/`unknown`，与 `bool` 的 `0`/`1` 对齐） |
| `f16`、`f32` | `float` |
| `f64`、`f128` | `double` |
| `string` | `java.lang.String`；下标、`len` 与迭代按 Unicode 标量 |
| 数组 | Java 数组。基本类型元素用对应的基本数组；对象域元素（string、struct、变体、数组、函数值等）一律 `Object[]`，读元素时转回该处的具体类型 |
| struct（含元组、泛型实例） | 生成类 `Lm/S_<name>` |
| flat 通道之外的变体 | `Lm/V_<name>` |
| `T or E` | `lumos.jvm.rt.Res`：`isOk` 与载荷槽 `i`、`d`、`o` |
| `mut[T]` | `lumos.jvm.rt.Mut`：载荷槽 `i`、`d`、`o` |
| `Map[K, V]` | `java.util.LinkedHashMap`，键与值装箱 |
| 不透明外部类型（`opaque Name = "包.类"`） | 外部名所指类的对象引用；产物里没有与它对应的类，函数接口签名里擦成 `Object`。值的来源是 Java 侧：经 JVM 绑定（§5.6）的构造器与方法返回，或 Java 调用 lumos 函数时传入实参；`same` 是引用比较 |
| 函数值 | 接口 `lumos.jvm.rt.Fn$<签名>` 的引用 |
| `unit`、mark | 零尺寸值：求值产生副作用；落到槽位时占一个哑元 `int`，读取时不占操作数栈 |

- 函数接口的签名规范化：对象域的参数与返回类型在签名里一律擦成 `Object`。同一个函数值在具体型（`fun(Pair) -> i32`）与擦除型（`fun(Object) -> i32`）下对应同一个接口；进入适配器或 lambda 时 `checkcast` 回具体类型。标量按位宽单态化，签名保持原形态。
- 泛型的对象域代码是共享的擦除版本（如 `singleton$Obj` 服务全部对象类型），它创建的数组是 `Object[]`；数组表示与函数签名因此采用同一条擦除规则。
- 浮点语义与原生一致，边界上的换算由 `lumos.jvm.rt.Rt` 的静态辅助承担：浮→整转换向零截断，越界与无穷饱和到目标整数域，NaN 转 0（`floatToSatInt` 一族）；算术与转换产生的 NaN 规范化为正的 quiet-NaN（`canonF`、`canonD`）；`f16` 以 `float` 承载，每次算术运算之后与每次收缩转换时舍入到半精度（`roundF16`；从 `double` 收缩时用 `roundF16D`）；`u64` 转 `BigInteger` 按无符号解释（`bigFromLong`）。规则本身见[类型转换体系](conversions.md)。

## 5. 语义对应与可观察行为

### 5.1 值语义

- 变异点按 `fn.normal.skip` 决定是否复制，判定与原生下降的 `skipCow` 是同一条：`skip` 里的赋值已证明独占，直接修改；其余赋值沿左值路径复制每一级值对象（struct 的 `lm$clone` 浅拷贝、数组的 `clone()`、Map 的 `cloneMap`）并写回，别名保持旧值。
- identity struct 与 `mut` 盒是共享句柄，经它们的写入对全部别名可见。
- `box[i] = v` 是按别名直接写：此前经 `box[]` 读出的数组快照看得到这次写入。显式的 `box[][i] = v` 经解引用走写时复制，快照保持旧值。两种写法的结果与原生运行时的 `rt_cow_slot` 行为一致。

### 5.2 写回参数

- `inout` 前缀的形参在运行时同律：调用方把实参装进单元素数组传入，被调方入口取出工作副本，成功出口写回，失败出口丢弃。`var` 前缀的形参是局部副本，按普通参数槽传入，修改不写回调用方。
- 返回 `T or E` 的被调方在入口克隆值对象实参：函数体内的写入落在副本上，失败后调用方观察到原值（见 [Result](result.md)「运行时与回滚」）。

### 5.3 非局部退出

- lambda 里的 `return` 与 `fail`（指向所在具名函数）、跨 lambda 的 `break` 与 `continue`（指向外层循环）、跨 lambda 的 `leave@label`（指向外层 lambda）抛出 `lumos.jvm.rt.Exit`，携带种类、目标标记与按目标返回类型打包的值。
- 目标具名函数、目标循环与目标 lambda 各持有一个标记：具名函数与循环是专用的 `Object`，lambda 是它自身的对象。lambda 经构造器接收更外层的帧标记、循环标记与 lambda 引用，并在体内创建更深的 lambda 时转发。
- 目标帧的处理程序按引用识别目标后消费这次退出；途经的帧原样放行。
- 异常表按内层在前的顺序登记：JVM 取异常表里第一个匹配的条目，内层循环的处理器必须先于外层被匹配。

### 5.4 输出与 trap

- `print` 的格式与原生运行时一致：浮点按 C 的 `%g`（默认精度 6，舍入 half-even），`u32`、`u64` 与更宽的无符号整数按无符号打印，`bool` 打印 `0` 或 `1`，`tribool` 打印 `true`、`false` 或 `unknown`，`char` 按 UTF-8 标量输出。
- 运行期不变量违规按 rt 的方式报告：标准错误输出 `rt: <消息>`，退出码 134。消息含下标越界（`index out of bounds`）、空对象（`null obj`）、子串越界（`substring bounds`）、切片越界（`slice bounds`）、除零（`division by zero`）、非法标量（`invalid codepoint`、`invalid utf8`）。
- `@checked` 函数的溢出检查、`@requires`/`@ensures` 契约检查与 `assert` 语句在失败时调用 `Rt.trap`，同样报 `rt: <消息>`、退出码 134；消息取自检查点，如 `Add overflow`、`Cast overflow`、`requires violated`、`assertion failed`（见 [Checked Arithmetic](checked-arithmetic.md)）。
- 入口兜底：生成的代码对空对象取字段、取长度或调方法时 JVM 抛出的 `NullPointerException`，以及越过已省略检查的数组越界，按 `null obj` 与 `index out of bounds` 报告成同样的 trap。
- 下标免检的判定与原生是同一条：访问已证明在界（`boundsProven`），或定长数组上的常量下标确实在界内；其余访问都带检查。

### 5.5 与原生后端的已知差异

| 场景 | JVM 后端 | 原生后端（当前实现） |
|---|---|---|
| 值 ≥ 2³¹ 的 `u32` 打印 | 按无符号打印，如 `4294967294` | 走 `i32` 的有符号打印，如 `-2` |
| 运行期整数除零 | `rt: division by zero`，退出码 134；[语法核心修订提案](core-revision.md) 把除零定义为 trap | 以 SIGFPE 结束进程，退出码 136，没有输出 |
| 浮点 `%g` 的平局舍入与进位 | 与 glibc 一致：平局取偶，进位扩展有效位 | 平局舍入的结果与 glibc 有出入；进位超出 6 位有效数字时丢高位 |
| 内存耗尽 | `java.lang.OutOfMemoryError`，进程以非零码结束；上限取决于 JVM 的堆大小 | 分配池有定长上限，报 `rt: oom`，退出码 134 |
| `f128` 算术与转换精度 | 用 `double` 承载（§4）：`1.0'f128 + 2⁻⁶⁰` 在 `double` 精度下舍回 `1.0`，`1p400'f128 to i128` 饱和值正确但精度为 `double` 级 | 真 `fp128`：113 位精度，`1.0'f128 + 2⁻⁶⁰` 可表示，宽整数转换按 `fp128` 精确展开 |

### 5.6 ffi 声明的 JVM 绑定

无体的 ffi 声明带 `@jvmStatic` / `@jvmMethod` / `@jvmNew` 时，后端把这个 lumos 函数生成为对 Java 方法的转发：
函数的外形与普通函数相同（所在单元的程序类上的 `public static lm_<名字>`），方法体是一条调用加边界上的换算，
调用点、函数值、适配器与跨单元调用照常。写法、类型域与检查规则见[语言设计](language-design.md)「ffi 声明的
JVM 绑定」；本节列出产物与运行期的事实。

- 生成的类只引用绑定里的类与方法（`invokestatic`、`invokevirtual`、`invokeinterface`、`invokespecial <init>`），
  编译器在编译期不加载任何 Java 类；类与方法是否存在在运行期由 JVM 解析。
- 边界上的换算由 `lumos.jvm.rt.Rt` 的三个静态辅助承担：`nonNull`（引用类型的 null 返回转 trap）、
  `checkBmp`（描述符是 `C` 的 `char` 参数查 16 位范围）、`trapOf`（Java 异常转 `Trap`）。
- 转发体用异常表捕获 `java/lang/Exception` 并转成 trap，报 `rt: <类名>: <消息>`、退出码 134，与 §5.4 同一出口。
  `Error`（`NoClassDefFoundError`、`NoSuchMethodError`、`OutOfMemoryError`、`StackOverflowError`）在捕获范围之外：
  JVM 以默认方式打印栈并结束进程。绑定的 Java 方法调用 `System.exit` 时进程同样直接退出。
- 第三方 jar 不进产物：可执行 jar 只带生成的类、运行时类与 kotlin-stdlib，被引用的类由运行时的类路径提供
  （`java -cp app.jar:lib/x.jar <入口类>`）。

## 6. 测试与验证

| 命令 | 内容 |
|---|---|
| `./gradlew test --offline` | 默认套件含 JVM 后端的七组用例：生成与装载运行的基础用例（`test/backend/JvmInfraTest.kt`）、按特性分组的固定期望用例（`test/backend/JvmBackendTest.kt`）、全部示例的逐字节比对（`test/backend/JvmEndToEndTest.kt`）、产物的自包含性与在纯 `java` 上运行（`test/backend/JvmArtifactTest.kt`）、浮点格式对照（`test/backend/JvmRuntimeFormatTest.kt`）、`@jvmPackage` 的文件单元（`test/backend/JvmPackageTest.kt`）、ffi 声明的 JVM 绑定（`test/backend/JvmBindingTest.kt`） |
| `./gradlew jvmTest --offline` | 差分：`LumosTest` 家族的语义用例改在 JVM 后端上执行（测试 JVM 带 `-Dlumos.test.runOnJvm=true`），输出必须与原生后端的固定期望一致；后端以 `JvmUnsupported` 拒绝的用例按跳过计，跳过原因即 §7 的边界 |
| `./gradlew heavyTest --offline` | 重型套件含 JVM 差分 fuzz（`test/fuzz/JvmFuzzTest.kt`）：编译 fuzz 生成的随机程序在两个后端上各运行一次，退出码与输出必须一致；`-Plumos.fuzz.count=N` 扩大种子规模。fuzz 程序的运行时行为没有定义时（不终止、以信号结束、内存耗尽）跳过，差异落在 §5.5 的已知差异内时按通过计 |

- 调试开关 `-Dlumos.jvm.noframes=true` 让生成的类只计算最大栈、使用 class 文件版本 49：栈深不一致时 ASM 只抛数组越界，这个开关把类落盘（`JvmTestSupport.dump`），由旧式验证器给出出错的指令偏移。
- `src/jvm/StackDepthCheck.kt` 是后端的栈深自检：生成过程中 ASM 因汇合点栈深不一致失败时，后端重新生成一遍并报出类、方法与指令，形式为内部错误 `JVM 后端生成了栈深不一致的字节码:…`。

## 7. 边界

以下特性依赖目标平台（C ABI、裸机、链接脚本），JVM 表示里没有对应物。用到它们的程序在生成字节码时被拒绝，编译器的输出是`JVM 字节码后端不支持:…`：

- 没有带 JVM 绑定（`@jvmStatic`、`@jvmMethod`、`@jvmNew`）的 ffi 函数声明；带体的 ffi 函数（导出给 C 的定义）。
- ffi val 导出常量，含 `@section` 放置。引用点虽然编译期内联，导出常量的语义是把符号实体化到产物的数据面，JVM 产物里没有数据面。
- 指针与地址：`&x` 与 `pin`、`*T`、`view`、`Volatile[T]`、`Atomic[T]` 与原子内建、`syscall`、`ffi struct`、函数取地址 `&f`。

不透明外部类型（`opaque`）在两个后端上都支持。JVM 后端要求用到的不透明类型带外部名（Java 类名）：用到没有外部名的类型时，编译器按声明的位置报`不透明类型 … 没有 JVM 绑定`。只声明、未使用的类型在没有外部名时照常通过。

## 8. 代码地图

| 文件 | 职责 |
|---|---|
| `src/jvm/JvmBackend.kt` | 编排：struct 与变体类、程序类与入口、函数值接口与适配器、lambda 类；非局部退出目标的预扫描 |
| `src/jvm/BodyGen.kt` | 语句与表达式的生成 |
| `src/jvm/JvmBindingGen.kt` | ffi 声明的 JVM 绑定：对 Java 方法的转发体（参数装载、边界换算、异常转 trap） |
| `src/jvm/JvmUnits.kt` | 文件 → 生成单元（包与程序类）的划分；编译产物 `JvmOutput` |
| `src/jvm/JvmTypes.kt` | 类型到描述符的映射、类名分配、函数签名规范化 |
| `src/jvm/Asm.kt` | 类型化的 ASM 辅助（按描述符选指令） |
| `src/jvm/ClassSink.kt` | 类收集与栈帧计算 |
| `src/jvm/StackDepthCheck.kt` | 栈深自检 |
| `src/jvm/JvmArtifact.kt` | 产物落盘（类目录、可执行 jar）与运行时类收集 |
| `src/jvm/GeneratedRunner.kt` | 测试用：在本进程装载并运行生成的类 |
| `src/jvm/rt/Rt.kt` | 运行时：输出与 `%g` 格式、整数回绕与归一化、浮点边界换算（饱和转换、NaN 规范化、f16 舍入）、字符串标量操作、`tribool` 打印、`Res`、`Mut`、`Trap`、`Exit`、深相等、Map、宽整数 |
| `src/sema/CheckJvmBinding.kt` | `@jvmStatic` / `@jvmMethod` / `@jvmNew` 的解析与核对：实参形态、描述符与 lumos 签名逐项对应；按 `Check.backend` 分派 ffi 签名的类型域 |
| `src/entry/Compiler.kt` | 入口 `compileToJvm`（以 `Backend.Jvm` 运行前端） |

## 未选择方案

运行时类对 Kotlin 标准库的依赖：

- 路线 A（当前）：运行时保持 Kotlin 源码；可执行 jar 打入 Kotlin 标准库（约 1.9 MB），类目录输出要求类路径上另放标准库。取舍：实现成本低，运行时与编译器共用语言与工具链；产物体积大。
- 路线 B：运行时改写为 Java 源，产物只依赖 JDK。取舍：产物小，类目录输出自包含；需要迁移运行时源码并重新验证浮点格式与输出对照。
