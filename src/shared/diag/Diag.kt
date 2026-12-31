package lumos.shared.diag

/**
 * 诊断编号注册表——细分与编号的单一事实源(docs/diagnostics.md 为其文档镜像)。
 *
 * - **大类**:编号按 [Category] 分段,前缀即大类助记(SYN/NAM/TYP/EFF/RES/ALI/CHR/LIM);
 *   431 个发射点的类别归属已 100% 存在(发射位携带 Category),大类划分 = 类别集合本身。
 * - **编号**:`大类前缀-段内三位序号`(EFF-001),**只增、不改、不复用**;消息文案可改、
 *   类别可精化,编号恒定。严重度与编号解耦——大多数诊断可调整
 *   (`--lint <slug>=<level>`),显示的 错误/警告 标签随生效级别走。
 * - **可调整性**:默认全部可调整(--lint 按 slug 开关);个别不可调整的条目
 *   (若出现)以 `adjustable = false` 显式标记。
 * - **同步纪律**:registry ↔ docs/diagnostics.md 由锁测试对照,漂移即红。
 */
enum class Diag(
    val category: Category,
    val seq: Int,
    val slug: String,
    val default: LintLevel,
    val doc: String,
) {
    // ---- 效果(EFF) ----
    ShortCircuitEffect(
        Category.Effect, 1, "short-circuit-effect", LintLevel.Error,
        "&&/|| 的右操作数含副作用,可能被短路跳过;条件副作用应写成 if 形态",
    ),
    SiblingEffect(
        Category.Effect, 2, "sibling-effect", LintLevel.Warning,
        "同一值运算并列组合了多个副作用;建议一行一个,先 val 绑定各效果再组合",
    ),
    StatementEffect(
        Category.Effect, 3, "statement-effect", LintLevel.Warning,
        "一个顺序语句包含多个副作用;建议拆成多个语句,Atomic 读改写应改用单个 RMW",
    ),
    PipelineEffect(
        Category.Effect, 4, "pipeline-effect", LintLevel.Ignore,
        "线性数据流管道包含多个副作用;只能与 statement-effect 同级或更宽松,更严格的配置被收敛",
    ),
    // ---- 语法(SYN):布局与分隔(LayoutCheck;格式强制可调,默认 Error) ----
    LayoutStmtSeparator(
        Category.Syntax, 1, "layout-separator", LintLevel.Error,
        "语句分隔纪律:分号前后都必须有语句,同行语句之间必须有分号或换行",
    ),
    LayoutMemberSeparator(
        Category.Syntax, 2, "layout-member-separator", LintLevel.Error,
        "声明层列表的成员之间必须用逗号分隔(换行不是分隔符)",
    ),
    LayoutTrailingComma(
        Category.Syntax, 3, "layout-trailing-comma", LintLevel.Error,
        "尾逗号纪律:单行书写禁尾逗号,闭合括号独立一行必须以尾逗号收束",
    ),
    RedundantArrow(
        Category.Syntax, 4, "redundant-arrow", LintLevel.Warning,
        "空参数的 -> 冗余:{ } 与 { -> } 等价,箭头只是参数表与体的分隔",
    ),
    NestedArrayType(
        Category.Syntax, 5, "nested-array-type", LintLevel.Warning,
        "显式嵌套数组类型 [[T, M], N] 可简写为 [T, N, M],下标均可写 x[n][m] 或 x[n, m]",
    ),
    EnvEmptyArgs(
        Category.Syntax, 6, "env-empty-args", LintLevel.Warning,
        "@env() 是空注解:直接写 @env 或列出绑定(@env(r: RngEnv));空括号不提供任何依赖",
    ),
    EnvConsecutive(
        Category.Syntax, 7, "env-consecutive", LintLevel.Warning,
        "相邻的 @env 注解可直接合并为一条(或放入同一个 @env 块);块头与内部声明的各一条不算相邻",
    ),
    // ---- 类型(TYP):宽度纪律 ----
    MixedWidthBitwise(
        Category.Type, 1, "mixed-width-bitwise", LintLevel.Error,
        "按位运算的操作数宽度不一致(窄侧按符号性值保持扩展参与,位结果一致);溢出语义无关故可调,算术运算仍要求同型",
    ),
    UnreachableMatchArm(
        Category.Type, 2, "unreachable-match-arm", LintLevel.Warning,
        "match 分支不可达:模式与 scrutinee 的静态可能性集合无交集,或前面的分支已覆盖全部情况",
    ),
    UnreachableOrTail(
        Category.Type, 4, "unreachable-or-tail", LintLevel.Warning,
        "or 处理链的错误已被前面的处理块全部处理,其后的 or 不可达(死代码;兜底可留作日后新增错误类型的默认处理)",
    ),
    DuplicateUnionMember(
        Category.Type, 3, "duplicate-union-member", LintLevel.Warning,
        "联合类型 (A | B) 的成员重复(含嵌套展平后的重复);成员是集合,重复项去重后照常成立,去重后只剩一个成员时类型退化为该成员",
    ),
    // @checked 的检查被证出为假(断言、下标、溢出、契约等):值域与合法范围完全不相交,
    // 到达该处的每次执行都必然失败。默认 Error;降级后运行时检查照常保留。
    CheckedRefuted(
        Category.Type, 5, "checked-refuted", LintLevel.Error,
        "@checked 的检查被证出为假:断言、下标、溢出、前置/后置条件与循环不变量的值域和合法范围完全不相交,到达该处的每次执行都必然失败",
    ),
    // 不可达路径上的断言:到达断言的路径已被值域事实排除(死代码),断言不会执行。
    // 与 checked-refuted 分开:检查并未被证出为假,只是该点不可达。默认 Warning——
    // 与 unreachable-code 及其余死代码 lint 同级;死代码里的断言(含从不执行的循环上的
    // invariant)不会让程序编译失败。
    UnreachableAssert(
        Category.Type, 6, "unreachable-assert", LintLevel.Warning,
        "不可达路径上的断言:到达该断言的路径已被值域事实排除(死代码),断言不会执行",
    ),
    // 不可达路径上的其他检查(如下标):不判定证出为假,只提示死代码。
    UnreachableCode(
        Category.Type, 7, "unreachable-code", LintLevel.Warning,
        "不可达路径上的代码(死代码):到达该处的路径已被值域事实排除,不判定为证出为假",
    ),
    EnvBuiltinType(
        Category.Type, 8, "env-builtin-type", LintLevel.Error,
        "env 类型是内建类型(i32 等):容易与其他同类型 env 用途冲突,建议用专用 struct 包裹;可降级/忽略",
    ),
    // ---- 别名(ALI):val/var/COW 写回 ----
    VarNeverWritten(
        Category.Alias, 1, "var-never-written", LintLevel.Warning,
        "var 绑定在其作用域内从未被写入(赋值/inout 实参/pin);如无写回需要,声明为 val 即可",
    ),
    // 只读绑定/参数不可重绑定(赋值目标);默认 Error 维持拦截,可 --lint 降级观察。
    ValRebind(
        Category.Alias, 2, "val-rebind", LintLevel.Error,
        "只读绑定不可重绑定:val 绑定/参数在其作用域内不能赋值;需要可写重绑请声明为 var,需要改内容请用 mut 盒",
    ),
    // 只读副本不能写字段/下标(经 var 的字段/下标写要求根绑定可写)。
    ReadonlyWrite(
        Category.Alias, 3, "readonly-write", LintLevel.Error,
        "只读副本不能写:对只读绑定的字段/下标写入被拒绝;要原地修改请用 var 绑定或可变根",
    ),
    // pin 作用域内禁止对 pinned 变量赋值(地址稳定性承诺)。
    PinAssign(
        Category.Alias, 4, "pin-assign", LintLevel.Error,
        "pin 作用域内禁止对 pinned 变量赋值:pin 保证地址稳定,重绑定会破坏该承诺",
    ),
    // mark(编译期擦除的标记类型)只能经 val 传递,不能做字段。
    MarkValOnly(
        Category.Alias, 5, "mark-val-only", LintLevel.Error,
        "mark 只能用 val 传递(编译期擦除的零尺寸类型);做字段或经其他绑定会破坏擦除语义",
    ),
    // ---- 名称(NAM):遮蔽(内层遮蔽外层是合法机制;纪律由 --lint 自选,默认全关) ----
    ShadowBuiltin(
        Category.Name, 1, "shadow-builtin", LintLevel.Ignore,
        "局部绑定/参数遮蔽内建与预导入名(如 true/print/find);作用域内裸名指向新绑定,真内建经 %% 路径恒可达",
    ),
    ShadowGlobal(
        Category.Name, 2, "shadow-global", LintLevel.Ignore,
        "局部绑定/参数遮蔽全局函数或常量;作用域内同名引用不再指全局声明",
    ),
    ShadowLocal(
        Category.Name, 3, "shadow-local", LintLevel.Ignore,
        "局部绑定/参数遮蔽外层局部绑定(含 lambda 参数);内层优先,同名不同物",
    ),
    PublicSignatureVisibility(
        Category.Name, 4, "pub-signature-visibility", LintLevel.Warning,
        "pub 声明的签名引用了没写 pub 的用户类型(文件私有/包内可见);包外拿得到值却写不出这个类型",
    ),
    EnvBindTypeSameName(
        Category.Name, 5, "env-bind-type-same-name", LintLevel.Warning,
        "env 绑定名与类型名同名(Foo: Foo):体内值位解析为 env 绑定、类型位解析为类型;建议变量小写、类型大写",
    ),
    // ---- 错误处理(RES):T or E 的位置纪律 ----
    OrBindType(
        Category.Result, 1, "or-bind-type", LintLevel.Error,
        "val/var 标注里手写 T or E 类型(而非 Result[T, E]):T or E 只能用于函数返回位置,存储结果请使用 Result[T, E](降级后等同 Result 标注;值仍须经 as Result 得到)",
    ),
    ;

    /** 显示编号:大类助记-三位序号(严重度中性——可调整诊断的级别随 --lint 走)。 */
    val code: String get() = "${category.prefix}-${seq.toString().padStart(3, '0')}"

    companion object {
        /** slug → 条目(--lint 开关名与注册表的对照点)。 */
        fun bySlug(slug: String): Diag? = entries.firstOrNull { it.slug == slug }
    }
}

/** 诊断规则发射:按 --lint 覆盖解析生效级别(Ignore 不发射),编号随诊断透传。 */
fun DiagnosticBag.report(diag: Diag, span: Span, message: String, lint: LintSettings): Boolean {
    val level = lintFor(lint).levelOf(diag)
    return when (level) {
        LintLevel.Ignore -> false
        LintLevel.Warning -> {
            warning(diag.category, span, message, code = diag.code); true
        }

        LintLevel.Error -> {
            error(diag.category, span, message, code = diag.code); true
        }
    }
}
