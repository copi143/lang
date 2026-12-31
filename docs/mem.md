# 内存契约与 @mem 分级

**当前状态：部分实现。** `@mem("stack")`（L1）与 `@mem("local")`（L2）已实现并
由编译期验证（`NoHeap` pass）；`@mem("region")`（L3）部分实现（bump region、逃逸
验证与逃逸物化已落地）；`@mem("scoped")`（L4）
为设计定稿未实施。分级体系、验证语义与未实施级别的精确语义由本文定义；
堆分配/引用计数的运行时形态见 [object-model.md](object-model.md)，
版本化的种类、触发与契约见 [versioning.md](versioning.md)，栈化与
flat 版本化的实现见 `src/core/passes/Stackify.kt` 与
`src/core/passes/Versionize.kt`。

## 1. 范围

本文回答两个问题：

1. **`@mem` 注解的分级语义**——每级承诺什么、如何验证、违反时发生什么；
2. **调用传播规则**——被标注函数调用未标注函数时的版本化要求。

能力域（`@normal`/`@rawmem`，效果语义）与 `@mem`（资源语义）正交：
前者约束可观察效果，后者约束存储来源。`@rawmem @mem("stack")` 是合法
组合（裸内存操作但全在栈上）。

## 2. 分级总览

五级阶梯按**验证强度递减**排列（L1 最严）。每级都是编译期可验证的
契约，不是文档纪律。**不标注 = L5（默认，无限制）**。

| 级别 | 注解 | 一句话语义 | 状态 |
|---|---|---|---|
| L1 | `@mem("stack")` | 纯栈值函数：参数按值、体内零堆访问零分配 | 已实现 |
| L2 | `@mem("local")` | 借入产栈：参数可借堆上对象，新产生的内容不上堆 | 已实现 |
| L3 | `@mem("region")` | 函数域替代栈：大块进入时分配（bump），退出释放 | 部分实现 |
| L4 | `@mem("scoped")` | 词法所有权域：内部可分配可局部逃逸，禁 RC/GC | 设计定稿 |
| L5 | 不标注 | 无限制 | 现状 |

### 与经典方案的对照

| 现有方案 | 痛点 | lumos 的做法 |
|---|---|---|
| Rust `no_std`/禁 alloc | 全局传染——整个程序或 crate 级 | 逐函数契约，不传染：调用未标注函数时编译器自动派生合规版本 |
| Zig 显式 allocator 传参 | 签名污染——allocator 蛰传整条调用链 | 调用签名不变，版本派生是编译器的事 |
| C 的 MISRA 静态扫描（查 malloc） | 外置工具、无诊断精度、无版本化 | 语言内契约 + 精确诊断（"被调 g 无法改写为无堆版本：参数被存储"） |

## 3. L1：`@mem("stack")`——纯栈值函数

### 语义

**所有内容在寄存器或栈上，不得访问栈外任何内存，包括传入参数。**

- **参数按值**：聚合参数强制 flat ABI（拆标量传值）——函数体内根本
  拿不到堆指针；堆引用类型参数（string/array/Map/mut 盒/含对象字段
  的 struct）在 Check 点名拒绝；
- **返回限标量**（聚合返回的按值 ABI 未实施，点名拒绝）；
- **体内零堆**：继承 L2 的全部分配验证；
- **flat 是唯一 ABI 形态**：不产 Obj 版本——任意上下文可调（堆实参由
  调用侧读字段传值），函数值语境点名拒绝。

### 验证（`NoHeap` pass，违规抛 CompileError）

| 违反形态 | 诊断 |
|---|---|
| 堆引用类型参数 | `参数 s 是堆上引用类型(L1 参数必须按值)` |
| 非标量返回 | `返回类型必须标量(聚合返回的按值 ABI 未实施)` |
| 聚合参数不可拆（含对象字段/含 lambda/写回参数） | `聚合参数 b 无法拆值传递` |
| 函数值语境 | `不能作为函数值(flat 是唯一 ABI 形态)` |
| 体内分配/闭包/逃逸装箱等 | 继承 L2 全部诊断 |

### 已实现语义的边界

- 多聚合参数全拆（`dot(a: Point, b: Point)` → `fn_dot$flat(i32×4)`）；
- 只读常量段（字符串字面量静态 Obj）不在禁止之列——零分配零别名交互。

## 4. L2：`@mem("local")`——借入产栈

### 语义

**传入参数及其内部的对象可以放在栈外（借用读），但函数内产生的
内容不允许上堆。**

- 参数可借堆上对象（borrow 语义，读字段合法）；
- 函数内新产生的一切在栈上：本地构造栈化（`Stackify`；带对象字段的 struct 与 identity struct 经 `EscapeAnalysis` 判为不逃逸的小对象时同样栈化，无对象头/伪头，对象字段在帧尾释放；传给函数时调用被调的 `f$raw` 无头版本）、构造即传参
  走 flat 分派；
- `var`/`inout` 对象参数的入口克隆/COW 分配是堆分配——点名拒绝。

### 调用传播：约束驱动版本化

L_n 函数调用任何函数 g 时，**g 必须存在满足 L_n 约束的版本**：

- g 的 struct 参数使用画像全 FIELD_READ/DROPPED（`CallFacts`）→
  可改写为 flat 版（签名不变）→ 约束满足，零堆；
- 改写失败 → 点名：`被调 store 无法改写为无堆分配版本(struct 参数
  含存储/转发/值语义使用,或含 lambda/多 struct 参数)`；
- v1 保守边界：普通（非 flat）调用要求被调自身也标注 `@mem("local")`
  或已在 flat 计划内——"未标注但整函数无堆"的静默证明通道留给后续。

### 验证

分配可达性分析（递归、带 visited）：栈化构造✓、字符串字面量✓
（静态 Obj 零分配）、flat 分派✓（递归验证被调体内）、无头分派✓（递归验证
被调的 `f$raw` 版本体内）、escapeBox 装箱被 flat 消解✓、**栈化 lambda**✓
（F1c——本帧 callee 位调用或实参传给有对应无头 fun 参数位/无头转发链的
lambda 走栈闭包，创建零堆）；未栈化构造、数组/Map 字面量、分配类内建
（array/str/concat/push 等）、**逃逸 lambda**（白名单外的堆闭包）、未标注
被调的普通调用、`var`/`inout` 对象参数——全部✗点名。

lambda 栈化的判定（`StackifyLambda` pass，CallGraph 之后）与使用白名单
（本帧 callee 位 / 无头 fun 参数位实参 / 纯丢弃 / 转名 / 转发给另一个无头
fun 参数位）见 `src/core/passes/StackifyLambda.kt`；栈闭包是**无头**布局
`[fn, env, drop]`（无 Obj 头/伪头，按指针宽度排列，32 位目标上偏移 0/4/8、
块共 12 字节），本帧间接调用走 `rt_closure_fn_raw`/`rt_closure_env_raw`，
传给函数时走被调的 `f$raw` 无头版本；v1 边界：全标量捕获（不含 `Result`——
它带载荷引用，需要 drop 函数）、无非局部退出。栈上的 env 是与堆闭包同一布局的
8 字节槽栅格。

## 5. L3：`@mem("region")`——函数域替代栈（部分实现）

### 语义

**当函数需要较大的栈空间时，进入时分配一块替代栈（region，bump
分配器），退出时整体释放——释放位置由词法确定。**

- region 内的分配（大数组/大聚合）走 bump 分配（分配 = 指针递增）；
- region 对象**不得逃逸出函数**：标量可浅拷贝的逃逸位物化成 heap 形态
  （`rt_region_materialize`），拷贝成本显式可见（不可观察行为不变）；
- 递归时每层一个 region（`rt_region_push` 按 `prev` 链恢复外层——内层
  拆解后外层分配仍走 bump，不退回 heap）；
- region 是**编译器实现策略**而非类型层概念——依赖数组类型的
  存储中立语义（见 `docs/array-semantics.md`）。

### 依赖

- rt 层的 region allocator（bump 分配 + 函数绑定）；
- 逃逸物化点（region 形态 → heap 形态的拷贝）——与 F4 代价模型联合。

### 已实现语义的边界（v1）

- **装配/拆解**：`rt_region_new`/`rt_region_push`（prologue）与
  `rt_region_pop`/`rt_region_free`（挂在 `releaseAllOwned` 的同级位置
  ——return/fail/NL 上抛的每条退出路径同覆盖）；递归每层一个 region；
- **分配路由在 rt 层**：`rt_alloc` 见 current region 走 bump 分配
  （chunk 链，旧指针恒有效）——编译器零分配点路由，rt 内部构造
  （str_cat/push 等）同通道；
- **rc 哨兵**：region 对象的 rc 是 `RT_RC_REGION`（retain/release
  no-op，与 `RT_RC_STATIC` 同款机制）——释放只由 region 整体决定；
- **chunk 池有上限**（`RT_REGION_POOL_MAX`）：region 链内的标准块
  全部还池、`rt_region_new` 每次只取一块——不封顶时"链内非首块"
  的标准块每次调用净增 64KB（分配超一个 chunk 的 region 函数即泄漏）；
  峰值并发之外的块直接 free（`test/core/MemRegionTest.kt` 的 ulimit
  回归锁定）；
- **闭包对象恒走堆**（`rt_new_closure` 绕开 region 分派）：闭包是
  rc 对象，释放要跑 `drop_env` 并 `free(env)`——`RT_RC_REGION` 让
  release 变 no-op 时 env 与捕获的 rc 账目都会漏（region × lambda
  NL 组合曾每次调用漏一块 chunk + env）。
- **逃逸验证（NoHeap）**：返回限标量；逃逸判定走 **may-region 前向
  数据流**（`RegionEscapeFlow`，与 LenFlow 同纪律的结构化数据流）；
  标量或标量元素数组可安全浅拷贝的逃逸位**物化到堆**
  （`rt_region_materialize`——CoreToLow 在逃逸表达式处插入，生存期独立于
  region 帧）；含对象元素的容器浅拷贝不安全，v1 仍点名拒绝（不可逃逸）；
- **事实与合并**：按**绑定身份（slotId）**流三事实——`be`（值本身可能是 region 对象）、
  `holdBind`（值可能是持有 region 指针的容器，绑定/赋值来源）、
  `holdTaint`（同上，元素/字段写穿透来源）。分支合流/循环回边取
  **并集**（危险是 may 语义，漏 = 悬垂）；循环头不动点，逃逸诊断只在
  收敛后的记录遍落钉；体内 break/continue 时退出态并入"体内曾构"slot
  集；事实按绑定身份键，块内 BindStmt 是**独立实体**——影子绑定天然不
  污染外层同名绑定（分支内 `var xs = array(9)` 的污染只落在内层 slot
  上），不需要名字层的块出口恢复补丁；穿透写（元素/字段写）的
  `holdTaint` 按被写 lvalue 根绑定的 slot 归属，不可擦；
- **值层面谓词**：下标/字段/解引用读出按"接收者 may-region + 结果
  类型是对象"定型——早期分析只跟踪名字，数组元素读出再外传整个够不着
  （实测 chunk 复用覆写的静默损坏）；来源覆盖 record/数组字面量/Map
  字面量/变体/分配类内建/**字符串 `+` 运算符**（rt str_cat 的新鲜
  对象——运算符形态不走内建调用节点，漏识别曾让 region 字符串经外部
  数组元素写静默损坏）；
- **逃逸位**：返回/失败值、语言函数（含未解析/分发）实参、赋值 RHS
  写入外部容器根（参数/全局/解引用根——本地绑定根是帧内重绑/存储，
  传递构造性不逃逸）、闭包捕获（env 生命周期超过 region 帧）；
- **白名单使用位**：容器接收者读、内建实参（rt 纯操作）、二元运算
  操作数、纯丢弃、构造器组件位（region 容器装 region 值，同生共死）；
- **已知边界**：`push` 到参数传入的外部数组不点名（目标数组的存储
  类别追踪留待物化实施）。（名字制事实的影子混淆已随 SlotResolve 消除：
  事实按 slotId 键，块内 BindStmt 是新实体，污染/回归天然隔离——
  `test/core/MemRegionTest.kt` 的 regionFactsTaintLandsOnTheSlotThatWasWritten
  锁这一点。）

## 6. L4：`@mem("scoped")`——词法所有权域（设计定稿，未实施）

### 语义

**函数内允许通过 malloc/free 或类似机制分配内存，函数内调用过程中
也允许局部逃逸（对象在函数内调用图里传递/存储），但不得逃逸出被
注解的函数本身；不得使用无法限定释放位置的 RC/GC。**

- 分配原语：region API（alloc within region + 函数退出自动释放）优先
  于裸 malloc/free——free 的错误（早释放/双释放/泄漏）正是"不限定
  释放位置"的风险，region 从构造上消除；
- 局部逃逸的验证：逃逸分析到函数边界（返回值/全局/闭包捕获/存储到
  外部对象）——比 Stackify 的白名单更广；
- **禁 RC 验证**：region 内不得出现 `rt_retain`/`rt_release`/
  `rt_clone`（Low IR 的 rt 调用白名单，LowCheck 层执行）；
- 返回值约束：可返回标量/值/参数传入的引用——不可返回内部分配的
  指针。

### 依赖

- L3 的全部设施；
- 显式分配原语的语言面（`alloc`/`free` 内建或 region API——需效果
  标注：分配效果、释放效果）。

## 7. 与效果系统的关系

`@mem` 是**资源效果**（存储来源），与 `@normal`/`@rawmem`（可观察
效果）正交组合：

```lumos
@rawmem @mem("stack") fun raw_copy(dst: *[u8, 4], src: &[u8, 4]) -> Unit
// 裸内存操作,但全在栈上——合法组合
```

`fun`（无副作用维度）+ `@mem("stack")` 是最常见的底层形态（纯计算 +
零堆）。

## 8. 语法与形态

```lumos
@mem("local") fun f(p: Point) -> i32 { return p.x }
@mem("stack") fun dot(a: Point, b: Point) -> i32 { return a.x * b.x }
```

- 注解名：`@mem`，参数是级别名字符串字面量（`@mem("local")`）；
- 当前实现级别：`local`、`stack`、`region`；`scoped` 写出即报
  Unimplemented（设计定稿可查）；
- 未带参数、未知级别 → 语法错误点名。

## 9. 未选择方案

1. **region 作为类型层概念**（`local [T]` 之类限定词）：拒绝了——
   类型不编码存储是既定原则（见数组语义文档），region 是实现策略；
   逃逸检查靠流程分析（NoHeap 模式）。
2. **逐函数传染标注**（Rust no_std 式）：拒绝了——调用传播规则
   （约束驱动版本化）让上层代码不被迫标注。
3. **裸 malloc/free 直接进语言**（L4 第一版）：暂缓——region API
   优先（构造上消除 free 错误）；裸形态是否提供待 L4 实施时裁决。
4. **`@mem("local")` 对未标注被调的静默证明**：暂缓——v1 要求被调
   标注或 flat 可改写；静默全程序证明通道（无诊断模式）留待验证
   框架成熟后。
