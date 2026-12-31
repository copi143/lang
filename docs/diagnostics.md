# 诊断编号索引

**当前状态：部分实现。** 诊断编号基建已落地，按大类扫尾中。 诊断的细分与编号以注册表
`src/shared/diag/Diag.kt` 为单一事实源,本页是其文档镜像;两者由锁测试
(`DiagDocSyncTest`)对照,漂移即红。

## 编号体系

- **大类**:编号按 Category(`src/shared/diag/Helper.kt`)分段,前缀即大类助记;
  类别的用户面说明见 [语言设计](language-design.md)「当前实现范围」。
  576 个发射点的类别归属在发射位携带,大类划分 = 类别集合本身(覆盖率 100%)
  (统计口径:`src/` 内非注释代码中 `Category.<大类>` 的出现次数,不含 `src/shared/diag/`;
  数字随实现演进变动,下表「现有发射点」列同此口径)。
- **编号形态**:`大类助记-段内三位序号`(如 `EFF-001`)——**严重度中性**:
  大多数诊断可调整(`--lint <slug>=error|warning|ignore`),显示的 错误/警告
  标签随生效级别走,编号恒定。
- **级别的来源**:命令行 `--lint` 对一次编译的全部文件生效;文件头 `@file [ @lint("slug=level"), ]`
  只对所在文件生效,语法层与检查层的可调整诊断都适用(见 [语言设计](language-design.md)「文件头」)。
- **纪律**:只增、不改、不复用;消息文案可改、类别可精化,编号恒定;
  每条目含 编号/大类/序号/slug(--lint 开关名)/默认级别/说明。
- **显示**:`文件:行:列: [NAM-004] 名称: 消息`;警告为 `文件:行:列: [SYN-004] 警告(语法): 消息`;
  诊断携带来源文件时带文件名前缀(依赖文件的诊断显示该文件名);
  未编号的发射位(扫尾中)无 `[...]` 段。

## 大类分段

| 前缀 | 大类 | 现有发射点 | 说明 |
|---|---|---:|---|
| SYN | 语法 | 78 | 语句与表达式的结构规则、模块装载、布局规则 |
| NAM | 名称 | 131 | 解析、导入、shadow、可见性、通配冲突;遮蔽 lint 三条默认 Ignore(--lint shadow-* 开) |
| TYP | 类型 | 219 | 匹配、转换、数值域、伪类型、FFI 类型通道、联合类型(内部以 slug 命名空间细分,如 `type/ffi-*`) |
| EFF | 效果 | 15 | fun/act 颜色、能力域、env、短路门、兄弟效果(中心化发射位一地多种) |
| RES | 错误处理 | 26 | or/Result/fail/as Result 契约;`T or E` 绑定标注 lint(RES-001,默认 Error 维持拦截) |
| ALI | 别名 | 24 | val/var/inout/COW、重叠读写、写回 |
| CHR | 字符 | 2 | char/string 标量模型 |
| LIM | 未实现 | 81 | 核心子集边界点名——状态段:实现落地后条目迁出到领域段,编号废弃留空 |

## 编号索引

| 编号 | slug | 默认 | 说明 |
|---|---|---|---|
| SYN-001 | layout-separator | Error | 语句分隔纪律:分号前后都必须有语句,同行语句之间必须有分号或换行 |
| SYN-002 | layout-member-separator | Error | 声明层列表的成员之间必须用逗号分隔(换行不是分隔符) |
| SYN-003 | layout-trailing-comma | Error | 尾逗号纪律:单行书写禁尾逗号,闭合括号独立一行必须以尾逗号收束 |
| SYN-004 | redundant-arrow | Warning | 空参数的 `->` 冗余:`{ }` 与 `{ -> }` 等价,箭头只是参数表与体的分隔 |
| SYN-005 | nested-array-type | Warning | 显式嵌套数组类型 `[[T, M], N]` 可简写为 `[T, N, M]`,下标均可写 `x[n][m]` 或 `x[n, m]` |
| SYN-006 | env-empty-args | Warning | `@env()` 是空注解:直接写 `@env` 或列出绑定(`@env(r: RngEnv)`);空括号不提供任何依赖 |
| SYN-007 | env-consecutive | Warning | 相邻的 `@env` 注解可直接合并为一条(或放入同一个 `@env` 块);块头与内部声明的各一条不算相邻 |
| EFF-001 | short-circuit-effect | Error | `&&`/`\|\|` 的右操作数含副作用,可能被短路跳过;条件副作用应写成 if 形态 |
| EFF-002 | sibling-effect | Warning | 同一值运算并列组合了多个副作用;建议一行一个,先 val 绑定各效果再组合 |
| EFF-003 | statement-effect | Warning | 一个顺序语句包含多个副作用;建议拆成多个语句,Atomic 读改写应改用单个 RMW |
| EFF-004 | pipeline-effect | Ignore | 线性数据流管道包含多个副作用;只能与 statement-effect 同级或更宽松,更严格的配置被收敛 |
| ALI-001 | var-never-written | Warning | var 绑定在其作用域内从未被写入(赋值/inout 实参/pin);如无写回需要,声明为 val 即可 |
| ALI-002 | val-rebind | Error | 只读绑定不可重绑定:val 绑定/参数在其作用域内不能赋值;需要可写重绑请声明为 var,需要改内容请用 mut 盒 |
| ALI-003 | readonly-write | Error | 只读副本不能写:对只读绑定的字段/下标写入被拒绝;要原地修改请用 var 绑定或可变根 |
| ALI-004 | pin-assign | Error | pin 作用域内禁止对 pinned 变量赋值:pin 保证地址稳定,重绑定会破坏该承诺 |
| ALI-005 | mark-val-only | Error | mark 只能用 val 传递(编译期擦除的零尺寸类型);做字段或经其他绑定会破坏擦除语义 |
| TYP-001 | mixed-width-bitwise | Error | 按位运算的操作数宽度不一致;窄侧按符号性值保持扩展参与(逐位结果一致,下降层出 zext/sext),算术运算仍要求同型 |
| TYP-002 | unreachable-match-arm | Warning | match 分支不可达:模式与 scrutinee 的静态可能性集合无交集,或前面的分支已覆盖全部情况 |
| TYP-004 | unreachable-or-tail | Warning | or 处理链的错误已被前面的处理块全部处理,其后的 or 不可达(死代码;兜底可留作日后新增错误类型的默认处理) |
| TYP-003 | duplicate-union-member | Warning | 联合类型 `(A \| B)` 的成员重复(含嵌套展平后的重复);成员是集合,重复项去重后照常成立,去重后只剩一个成员时类型退化为该成员 |
| TYP-005 | checked-refuted | Error | `@checked` 的检查被证出为假:断言、下标、溢出、前置/后置条件与循环不变量的值域和合法范围完全不相交,到达该处的每次执行都必然失败 |
| TYP-006 | unreachable-assert | Warning | 不可达路径上的断言:到达该断言的路径已被值域事实排除(死代码),断言不会执行 |
| TYP-007 | unreachable-code | Warning | 不可达路径上的代码(死代码):到达该处的路径已被值域事实排除,不判定为证出为假 |
| TYP-008 | env-builtin-type | Error | env 类型是内建类型(`i32` 等):容易与其他同类型 env 用途冲突,建议用专用 struct 包裹;可降级/忽略 |
| NAM-001 | shadow-builtin | Ignore | 局部绑定/参数遮蔽内建与预导入名(如 true/print/find);作用域内裸名指向新绑定,真内建经 %% 路径恒可达 |
| NAM-002 | shadow-global | Ignore | 局部绑定/参数遮蔽全局函数或常量;作用域内同名引用不再指全局声明 |
| NAM-003 | shadow-local | Ignore | 局部绑定/参数遮蔽外层局部绑定(含 lambda 参数);内层优先,同名不同物 |
| NAM-004 | pub-signature-visibility | Warning | pub 声明的签名(参数/返回位/字段/载荷)引用了没写 pub 的用户类型;包外拿得到值却写不出这个类型,给类型写 pub 或收窄声明 |
| NAM-005 | env-bind-type-same-name | Warning | env 绑定名与类型名同名(`Foo: Foo`):体内值位解析为 env 绑定、类型位解析为类型;建议变量小写、类型大写 |
| RES-001 | or-bind-type | Error | val/var 标注里手写 `T or E` 类型(而非 `Result[T, E]`);`T or E` 只能用于函数返回位置,存储结果请使用 `Result[T, E]`(降级后等同 Result 标注;值仍须经 `as Result` 得到) |

(扫尾按大类分批推进:每批 = 该类全部发射位定编号 + 本表增行,一个批次一个提交。)
