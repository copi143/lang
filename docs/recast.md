# Recast：源码变换与受信 Core 等价重写

**当前状态：Core 等价重写与简化参数化代数证明器已实现。**

Recast 分为两条互不混用的路径：

- **源码变换**：原有 `lumos recast` CLI、surface AST 与文本编辑，可表达不等价迁移，不进入编译管线。
- **Core 等价重写**：`resources/recast/core/**/*.lr` 使用独立的受限 `equiv` 文法，经 Gradle 构建期证明后进入 `CorePipeline`。

## 1. 等价规则

当前文法允许二元表达式、`log2` 等受限一元表达式，以及用 `and` 连接的类型与常量条件：

```text
equiv int_add_zero {
    match add(?x, 0)
    where integer(?x)
    replace ?x
    proof int_add_zero
}
```

已实现 schema：

| schema | 变换 | 语义域 |
|---|---|---|
| `int_add_zero` | `x + 0 → x` | 语言合法位宽 `N∈[2,65536]` 的有符号/无符号整数 |
| `int_sub_zero` | `x - 0 → x` | 同上 |
| `int_mul_one` | `x * 1 → x` | 同上 |
| `int_mul_two_shl_one` | `x * 2 → x << 1` | 同上，另要求 `shift=true` 且 `width>1` |
| `uint_div_two_shr_one` | 无符号 `x / 2 → x >> 1` | 无符号整数，另要求 `shift=true` 且 `width>1` |
| `int_mul_pow2_shl` | `x * 2^k → x << k` | 有符号/无符号整数，`k≥1` 且 `k<N` |
| `uint_div_pow2_shr` | 无符号 `x / 2^k → x >> k` | 无符号整数，`k≥1` 且 `k<N` |

通用规则的书写形式是：

```text
equiv int_mul_pow2_shl {
    match mul(?x, ?c)
    where integer(?x) and pow2(?c)
    replace shl(?x, log2(?c))
    proof int_mul_pow2_shl
}
```

运行时从实际 `CoreIntLit` 计算 `k = log2(c)`，拒绝非正数、非 2 的幂、不可表示字面量和 `k≥N`。原有乘二/除二规则保留为精确特例，通用规则不会把 1 或 0 当成可优化常量。

证明内核采用 Core 的模 `2^width` 回绕语义。三条恒等式中 `x` 在两侧都只求值一次，另一操作数是无效果字面量，因此保持数值、效果、trap 和发散行为。强度削减 `x * 2 → x << 1` 对同样的有符号/无符号模运算域成立，但只在类型支持移位且移位量 1 小于位宽时应用。无符号 `x / 2 → x >> 1` 使用逻辑右移保持向下取整；有符号类型被拒绝，因为负数除法舍入不能这样替换。浮点、`NumArith.None` 和其他类型不匹配。

构建期先做受信 schema 形状核对，再调用 `parametric-algebra-v1` 简化定理证明器。证明器不实例化 N，而是把位宽保留为符号变量：原始值满足 `0 ≤ x < 2^N`，字面量必须落在对应 `iN/uN` 的数学值域内，Core 运算被编码为模 `2^N` 的 wrap、幂 `2^k` 和非负整数域的向下整除。LHS/RHS 分别规范化，只有正规形式完全相同才签发证明证书；不能编码的语义、显式除零、错误移位和正规形式不同都会拒绝。运行时同步检查 `N∈[2,65536]` 和字面量值域，使命中范围不超出证明范围。

当前证明器支持交换律、常量折叠、加减乘恒等式、wrap 幂等性、`2^1 = 2` 以及 `2^(log2 c) = c` 等受限代数引理。`pow2(?c)` 把 `?c` 声明为编译期 2 的幂常量，证明报告会记录 `c = 2^k（k = log2(c)）` 和 `k<N`。为避免把可能 trap 的子式当成可自由消除的总值，`div/shr` 只允许位于表达式根部，且其操作数不得再包含 `div/shr`。它不是通用 SMT 或任意 Core 定理证明器：调用、效果、内存和控制流不在语义片段内，应用规则仍需通过求值次数和类型前提检查。例如 `x * 0 → 0` 没有可用 schema，因为它可能删除 `x` 的效果、trap 或发散。

证明证书记录假设、编码结果、两侧正规形式和结论，只写入 `build/reports/recast/proof-report.txt`，不进入运行期注册表。假设同时以结构化 `ProofObligation` 保存：`WidthRange`、`RawValueDomain`、`LiteralsInRange`、`UnsignedValue`、`PowerOfTwoConstant` 和 `ShiftBound`。`CoreRuleSchema.obligations` 与证书共用 `ProofObligations.fromRule`，运行时 `ProofObligationChecker` 直接解释同一组义务，因此 `pow2/log2(c)<N` 等前提不再只靠人工与 matcher 同步。典型报告片段：

```text
encode lhs  = (wrap[N] (* x 2))
encode rhs  = (wrap[N] (* x (pow2 1)))
normal lhs  = (wrap[N] (* 2 x))
normal rhs  = (wrap[N] (* 2 x))
qed         = 正规形式完全相同
```

## 2. 构建期证明与运行期信任

```text
compileKotlin / compileJava
  → recastProve
      扫描 resources/recast/core/**/*.lr
      严格解析并逐条证明
      写 build/generated/recast/resources/META-INF/lumos/recast/verified-rules.bin
      写 build/reports/recast/proof-report.txt
  → processResources
      排除原始 recast/core/**.lr
      只打包已验证二进制注册表
```

`recastProve` 在任一语法错误、未知 schema、模板不一致或重复规则名时失败；没有“证明失败后沿用旧注册表”的成功路径。规则文件、证明器 classpath 和注册表格式都是任务输入，输出可用于 Gradle 增量构建。

编译器运行时只读取 jar 内的 `META-INF/lumos/recast/verified-rules.bin`。注册表仅保存有序的规则名和 schema ID，不含证明义务或证书；运行时不解析原始规则、不调用证明器，也没有从外部路径装载受信规则的入口。缺失注册表、格式不兼容、空表、重复规则名、未知 schema 或 classpath 中出现多个同名注册表都视为构建/部署产物异常，不能回退到原始配置，也不会静默选择 classpath 中的第一个资源。

“受信”指不再重复证明定理。每次命中仍必须执行低成本实例前提检查：节点与操作符、整数字面量、具体整数类型以及左右操作数和结果的类型一致性；强度削减还检查移位能力和移位量边界。上述检查由 `ProofObligationChecker` 按 schema 与证书共享的结构化义务执行。

可显式运行：

```bash
./gradlew recastProve --offline
```

`processResources`、`jar`、`test` 和 `check` 都会经任务依赖获得已验证注册表。

## 3. CorePipeline 位置

`RecastOptimize` 位于 `Monomorphize` 后、`CheckedArithmetic` 前，输入输出均为 `CoreForm.Monomorphic`：

```text
Monomorphize → RecastOptimize → CheckedArithmetic → Stackify → CallGraph → … → CoreUniq
```

此时类型已具体化，高层控制结构已下降，后续调用事实、槽号、版本化与所有权分析尚未建立。首版只做一次自底向上的局部表达式遍历，没有不动点、跨函数改写或外部规则。

运行期匹配器复用 `CoreRewrite` 的 `pre + expression` 求值顺序模型。替换发生在既有分析之前，后续 LLVM 与 JVM 后端消费同一份改写后的 Core。全程序无命中时返回原 `CoreProgram`，有命中时未改变的函数也保留原对象，避免无谓分配和身份键事实扰动。当前 schema 都是 wrap 语义规则，因此 `@checked` 函数会跳过 Recast，改由 `CheckedArithmetic` 处理。

差分对照可用 JVM 系统属性 `lang.opt.recast=false` 关闭该 pass。它只关闭规则应用，不会打开原始规则装载或绕开构建期证明。

## 4. 添加内建规则

1. 先在 `CoreRuleSchema` 和证明内核中定义并论证新 schema，包括数值、求值次数、效果、trap、发散与所有权前提。
2. 在 `resources/recast/core/` 添加与其完全一致的 `equiv` 规则。
3. 增加正向证明测试，以及改变 match/guard/replace 后必须拒绝的反向测试。
4. 增加 Core 结构测试和 Recast 开关两态行为差分；涉及双后端的用例同时跑 JVM。
5. 执行 `./gradlew test --offline`，必要时再跑 `jvmTest` 与 `heavyTest`。

不要通过放宽运行期类型检查来“提高命中率”；这会使命中实例超出构建期证明范围。

## 5. 测试

- `SimpleTheoremProverTest`：任意 N 的证明证书、模幂恒等式、无符号整除、交换律、`2^(log2 c)=c`、结构化义务与 schema/运行时同源、错误移位反例、有符号除法拒绝和部分运算根部限制。
- `RecastProofTest`：内建规则证明、match/guard/replace 篡改、重复规则名、未证明表达式删除、严格语法错误、空/重复注册表拒绝、证明证书不进入注册表与注册表往返。
- `CoreRecastTest`：注册表打包与原始规则排除、三条整数恒等规则、乘二左移与无符号除二右移、通用 `2^k` 移位量计算、最大合法移位、非 2 的幂和越界常量拒绝、完整类型前提反例、负数/奇数/溢出以及 i24/u72 任意宽度行为、浮点拒绝、双后端开关差分，以及无命中和混合命中时的对象身份保持。

首版之后的主要扩展是：更多证明 schema、受限自动等价求解、有预算的多规则迭代，以及需要额外分析失效纪律的控制流或过程间规则。
