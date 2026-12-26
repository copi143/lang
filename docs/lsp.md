# LSP 服务（lumos-lsp）

**当前状态：已实现。** 诊断先行的语言服务器：打开/修改即检查，语法与类型错误实时推送到编辑器。

## 构建与配置

```bash
./gradlew installDist --offline
```

同一 jar 两个入口:`bin/lumos`(CLI 编译器)与 `bin/lumos-lsp`(LSP,stdio JSON-RPC)。

Neovim(内置客户端):

```lua
vim.api.nvim_create_autocmd({ "BufRead", "BufNewFile" }, {
  pattern = "*.lm",
  callback = function(args)
    vim.lsp.start({
      name = "lumos",
      cmd = { "/path/to/lumos/build/install/lumos/bin/lumos-lsp" },
      root_dir = vim.fs.dirname(vim.fs.find({ ".git" }, { upward = true })[1] or args.file),
    })
  end,
})
```

VS Code:任选一个通用 LSP 客户端扩展(如 `marioslab.vscode-lsp` 类),server 命令填
`build/install/lumos/bin/lumos-lsp`,文件关联 `*.lm`。

## 工作方式

- **文档同步 Full**:每次 didOpen/didChange 编辑器推送全文,防抖 250ms 后全量
  `Load + Check`(文件小,单次检查毫秒级,增量解析不在当前范围)。
- **语义高亮**(textDocument/semanticTokens/full):两层合成——词法层永远可用
  (关键字/字符串/数字/注释 + 前驱 token 规则定位声明名与 `.field`/`::member`;
  关键字按词法保留词全集着色，含留给以后的 `and`/`by`)，
  Check 成功时叠加语义层(`NameExpr.symbol` 精确分类引用,天然处理遮蔽;NamedType
  覆盖类型位置;NewExpr/ResultExpr/match 模式覆盖构造点)。类别:comment/keyword/
  string/number/type/function/variable/parameter/property/enumMember,修饰
  declaration/builtin。残缺代码退化为纯词法着色。DSL 词的名字着 keyword、正文着 string
  (见 [DSL 词](dsl.md))。
- **内存覆盖磁盘**:打开的文档以内存文本参与 `use` 依赖装载——依赖文件的未保存修改
  立即生效于引用它的文件;任一文档变化后重查全部打开文档(依赖失效的最简正确解)。
- **清单模式**:打开文档所在目录向上存在 `lumos.toml` 时,前端经 `ProjectLoader`
  装载依赖图与项目语境(`::` 全局根、包可见性、`[prelude]` 均生效);打开非入口文件
  时该文件作为入口装载,其余包按清单图装载。
- **诊断归组**:语法错误按 Parse 标注的来源文件归组发布(依赖文件的语法错误显示在该
  文件上);错误修复后推送空诊断清空波浪线。
- **位置换算**:内部 `Span`(1 基行、0 基列、Unicode 码点)换算为 LSP(0 基、UTF-16
  码元);范围从报错点延到词尾便于渲染。
- 诊断范围是 `Check` 的完整用户面:语法/名称/类型/效果/错误处理/别名/字符/未实现八类。
- **悬停**(textDocument/hover):光标处名字显示符号信息——局部绑定的
  `val/var/inout name: T`、参数、函数签名(`fun add(i32, i32) -> i32`)、内建、
  编译期常量、struct/variant 摘要。遮蔽天然正确(引用经 `NameExpr.symbol`)。
  顶层声明显示**有效可见性**(`prv` 文件私有 / 包内可见(默认) / `pub`——中间
  一档没有关键字,由悬停写明);函数局部绑定与参数追加**所有权决策**段
  (move@末次使用等,`CoreOwnership` 采集,与所有权转储同源数据)。静态成员常量
  `A.a` 的成员段同样有悬停(`val A.a: T` + 静态成员常量 + 可见性)与跳转。
- **跳转定义**(textDocument/definition):名字引用跳到声明位置;`use` 依赖的
  声明跳到其自身文件(声明位置与来源文件由 Symbol.declSpan/declFile 携带,
  Load 装载时按声明粒度回填)。Check 失败时两者都答 null——不对残缺代码做猜测。
- **补全**(textDocument/completion,触发词 `.` 与 `:`):残缺代码是补全的
  常态,补全在残缺代码上照常提供候选——lenient 解析(ANTLR 错误恢复产出残缺树,
  use 依赖照常展开)+ 尽力 Check(顺带回填符号与内建名录)。三个上下文:
  - 普通位置:局部绑定(声明位置在光标前,同名取最晚≈内层遮蔽)+ 全局声明
    (函数/struct/variant 及成员/enum 表及行/常量/mark)+ 内建函数 + 关键字
    (文法使用的保留字；`and`/`by` 留作保留，不补全。着色表、补全表与词法保留词表的同步由
    `test/tooling/KeywordSyncTest.kt` 锁定);
    **内建类型组(含 Result)只在类型位出现**——类型位按词法回扫判定
    (`:` 注解位、`as`/`as?`/`to`/`bitcast` 转换位、`->` 返回位(紧前是 `)`,lambda 体排除)、
    `[` 链(`[T]`/`[T, N]` 嵌套与 `Name[T]` 泛型实参——紧前标识符是类型名,
    变量下标排除)、`*T` 的 `*` 元素类型位);类型位关键字收窄到 `mut`;
    **数值开放族(iN/uN/fN)只在
    前缀精确等于档名时弹**(任意宽度下任何前缀枚举都是误导性采样;
    封闭集 bool/string/isize/用户类型…枚举即全集,照常前缀匹配);
    用户类型名兼构造器身份,表达式位照旧;
  - `.` 之后:接收者为 struct 时补字段、enum 表行值时补列;类型名作接收者时补
    变体成员、表行值、`Result` 构造器(`Color.red`/`Result.ok`)与静态成员常量
    (按 owner 的源名匹配,同名 owner 属于不同文件时一并给出);接收者类型
    实现的契约方法式调用按能力集补入;UFCS 对任意接收者补内建与全局函数
    (`recv.f()` 等价 `f(recv, ...)`)。接收者定型
    三级:引用位符号扫描 → 声明位值符号(`val r = Alpha` 式)→ 语法层
    注记/构造器;
  - `::` 之后:按当前文件的清单语境补全全局根路径——`::` 后给直接依赖别名,
    `::alias.` 给该模块的子模块与 `pub` 导出名,`::alias.sub.` 继续按子模块导航;
    前缀过滤照常。`Result` 的限定构造走 `.`。
  字符串与注释内不补全;前缀过滤大小写敏感。
  类型位判定的已知边界(保守不判):`or` 右侧(`T or E` 的 err 位——or 也是
  值操作符)、`mut(`(类型与 mut 表达式同形)、`(` 内 funType 参数位(与调用
  实参同形)——宁漏勿错;后续期望驱动收窄(契约实现位/泛型约束)规划中。

## 第一版范围与边界

- (已解决)sema 错误归声明所在文件:Load 装载时按声明粒度记录来源文件
  (Program.declFiles),Check 按声明压栈,诊断自动归组——`use` 依赖里的类型错误
  显示在依赖文件上;CLI 输出带文件名前缀(单文件一致显示)。
- (已解决)依赖语法错误中止装载:诊断管线改走 lenient 通道——语法错误按声明粒度
  隔离(单条声明降级为 UnsupportedDecl 并报"声明包含语法错误"),其余声明的 sema
  照常;Check 中途抛出时已收集的诊断照常发布。CLI 编译主路径保持严格(fail-fast)。
- (已解决)常量初值被换行截断拖垮后续声明:`val N: i32 =` 之后直接换行、下一行起头一条声明时,
  解析器会把那条声明吞进初值、语法树从此脱轨。修复通道在等号后补占位值让声明就地收束
  (只报"表达式在换行处被中断"一条),lenient 装载下被截断的声明隔离为 UnsupportedDecl
  (报"声明包含语法错误,已跳过该声明的检查"),其后的顶层声明照常检查(`test/tooling/LspTest.kt`
  `brokenConstValueDoesNotAbortCheck`)。
- 悬停/跳转的覆盖范围:引用面已覆盖,声明名本身的悬停不在当前范围;类型名(类型位置与
  构造点 `S#{...}`)的悬停/跳转经 Check 暴露的类型表(Program.typeSymbols)工作,
  内建类型名(`i32` 等)经 `BuiltinTypeSymbol` 给出文档;任意宽度 `iN`/`uN` 不在静态
  符号表,悬停时按名即时合成条目(编译器生成的非源级修饰名按符号缺失处理);
  跳转落点在声明语句起点(绑定名没有独立 span)。
- 补全的已知边界:`Span` 无区间,光标在两个函数之间时会看到前一函数的尾部
  绑定(候选范围偏宽,正确性不受影响);接收者是复杂表达式(`xs[0].`、`f().`)时只给
  UFCS 候选不定型字段;语法错误严重到树残缺时退化为关键字+内建。
- `Span` 是单点;重命名等需要 range 的操作以 span 扩成 range 为前提
  (高亮/悬停/跳转不受影响——token 流自带长度)。

## 测试

- `test/tooling/LspTest.kt`:录制客户端断言发布行为——打开/修改/关闭、UTF-16 换算(😀 同行
  差 1)、依赖内存覆盖、依赖修改的跨文件失效、错误修复清空。
- `test/tooling/CompletionTest.kt`:三上下文(普通/`.` 之后/`::` 之后)、前缀过滤、
  sema 失败不阻断、字符串与注释内不补全、lambda 参数与 match 臂绑定可见。
- `test/tooling/ProjectTest.kt`:项目层(单次依赖遍历/diamond/环/严格清单/版本门)、
  `use ::alias.*` 通配与模式改名、`pub use ::` 转发、LSP 清单模式与 `::` 补全。
- `test/tooling/SemanticTokensTest.kt`:词法层在残缺代码上可用、函数声明/调用/内建、局部
  遮蔽内建仍标 variable、参数/类型注解/构造点/变体与 match 模式、UTF-16 列换算、
  delta 编码良构。
- `test/tooling/SymbolQueryTest.kt`:悬停的结构化块、内建类型、局部/参数/函数/常量悬停、
  跳转落点、类型名悬停与跳转、残缺代码不猜测、遮蔽取最内层。
- `test/tooling/OwnershipHoverTest.kt`:函数局部绑定悬停显示 move 决策;函数名调用点无所有权段。
- `test/tooling/ContractLspTest.kt`:契约引用位、身份分派调用点、限定式实现调用与泛型调用点的
  悬停与跳转。
- `test/backend/StaticValTest.kt` 的 `lspHoverDefinitionAndCompletion`:静态成员的悬停、跳转、
  类型名之后的成员补全与 `impl` 关键字。
- 协议冒烟(python 构帧,stdin/stdout):initialize 握手 → didOpen 出诊断 →
  didChange 清空 → shutdown/exit 退出码 0;semanticTokens/full 端到端解码校验。
