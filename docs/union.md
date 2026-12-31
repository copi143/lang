# 联合类型 (A | B | C)：当前实现

**当前状态：已实现。**
联合类型是**以类型为构造器的匿名 variant**：值是成员类型之一的值，标签就是类型本身。
表示与 `variant` 相同（tag + 载荷），布局、所有权、COW 与穷尽性分析全部复用 variant 的既有机制。

## 可运行示例

```lumos
fun show(v: (i32 | string)) -> i32 {
    return match v {
        n: i32 => n * 10
        _: string => 1
    }
}

act main -> i32 {
    val a: (i32 | string) = 3      // 成员类型的值直接合法(隐式加宽)
    val b: (i32 | string) = "hi"
    print(show(a))                 // 30
    print(show(b))                 // 1
    return 0
}
```

## 规则

- **必须带括号**：写作 `(A | B | C)`。`(T)` 仍是分组，`|` 只在括号内表示联合——与返回位的
  `T or E`、match 的或模式 `A | B`、契约代数的包含或互不冲突。函数类型作成员自带括号
  （`((fun(i32) -> i32) | A)`）；成员里不出现 `or`（`T or E` 只在返回位）。
- **成员唯一、顺序无关、自动展平**：`(A | B)` 与 `(B | A)` 是同一类型，`((A | B) | C)` ≡ `(A | B | C)`。
  成员是集合，同一类型只出现一次——同一类型要表达两种含义请用具名 `variant`。
  重复写法 `(A | A | B)` 去重并由 lint `duplicate-union-member`（TYP-003，默认 Warning）提示；
  `(A | A)` 去重后不成联合，类型退化为 `A`（同一条 lint）。
- **成员域**与变体载荷同域：数值标量（任意宽度）/bool/tribool/char，或对象（string/数组/struct/variant/闭包）。
  类型参数、`T or E`/`Result`、unit/never、mark、指针、身份盒不能作成员（第一版）。
- **隐式加宽**：成员类型的值在期望联合处直接合法——下降为成员构造器调用，所有权与移动规则
  和显式构造一致。子联合的值可以给超联合（`(A | B)` 的值给 `(A | B | C)`，按成员重标记）。
- **编译期伪类型的唯一物化路径**（按类型判定，与值域无关）：
  - 无后缀整数字面量：恰好一个整型成员才合法。`(i32 | string)` 给 `123` 落到 `i32`；
    `(i32 | i64)` 给 `123` 非法（同一个字面量不会因为别的成员的值域而时合法时不合法）。
    报错时若按值恰有一个成员放得下，会提示修正写法（`(i8 | i64)` 给 `300` → 提示写 `300'i64`）。
  - lambda 字面量：恰好一个函数类型成员才合法；多个时点名。
- **按类型拆分**：match 用带类型的绑定 `n: T` / `_: T`，只在分支顶层合法（顶层或模式里不绑定，
  守卫可用绑定）。穷尽性照常按 scrutinee 的静态可能性集合判定：成员未知时必须覆盖全部成员。
- **`as (A | B)`**：第一版只保证能解析——加宽是隐式的，取成员走 match。
- 联合的规范名即人读形 `(A | B)`（成员按类型名排序），跨文件签名里同形联合是同一类型；
  匹配、数组元素、struct 字段、参数与返回位都可使用。

## 错误类型的联合

`T or (A | B)` 是错误处理链与联合的直接交汇：

- **自动传播、`or fail`、`fail a`、`or fail a`** 的失败值自动加宽成联合成员：

  ```lumos
  variant Io {eof}
  variant Ps {bad}
  fun read(n: i32) -> string or Io {
      if n < 0 { fail eof }
      return "text"
  }
  fun parse(s: string, n: i32) -> i32 or Ps {
      if n == 0 { fail bad }
      return n
  }

  fun load(n: i32) -> i32 or (Io | Ps) {
      val s = read(n)      // 失败自动加宽成 Io 成员传出
      return parse(s, n)   // 同上
  }
  ```

- **处理链上各站的错误类型可以不同**：返回 `T or E'` 的一环（链站调用、括号子链）接住了到此为止
  的错误，剩余错误换成它自己的；链收束后剩下的错误是各站错误的并集时，用联合表示
  （见 [Result 使用说明](result.md)「处理链」）。
- **错误侧加宽**：`T or E1` 的值在期望 `T or (E1 | E2)` 处直接合法——返回位，以及 `as Result`
  （链值经 `as Result` 保存或传参时按期望加宽；未收束的链不能不经 `as Result` 直接绑定或传参）。
- **按错误类型过滤的处理块**（同其它语言的 catch）：给处理块的参数标注错误类型，就只处理这几种，
  其余原样重抛给右边的下一环；链的错误类型随处理收窄：

  ```lumos
  // fetch: i32 or (Io | Ps) —— Io 在链里处理掉,只剩 Ps
  fun load(n: i32) -> i32 or Ps {
      return fetch(n) or { *e: Io -> -1 }
  }

  // 只处理某几种,其余走兜底
  act main -> i32 {
      print(fetch(0) or { *e: Io -> -1 } or { *e: Ps -> -2 })
      return 0
  }
  ```

  标注可以是子联合（`{ *e: (A | B) -> … }` 一次处理两种），块内参数的类型就是标注。

## 第一版边界

- `as (A | B)` 的转换语义未定（只保证解析）；按成员取值只有 match。
- 含类型参数的联合（`(T | Err)`）不支持（同泛型 variant）。
- 成员本身是具名 variant 时按两级匹配：先按类型（`x: Io => …`），再按该 variant 的构造器。
- `val`/`var`/`inout` 绑定与参数位写 `T or E` 的既有纪律不变（RES-001 与硬错误），联合不受影响。

验证：`./gradlew --offline test`。`test/sema/UnionTypeTest.kt` 覆盖上述规则与运行行为；
ASan 覆盖见重型测试 `LlvmSanitizerTest.unionWideningIsCleanUnderAsan`（`./gradlew heavyTest --offline`）。
