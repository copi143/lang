# LSP 服务(lumos-lsp)

诊断先行的语言服务器:打开/修改即检查,语法与类型错误实时推送到编辑器。

## 构建与配置

```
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
  `Load + Check`(文件小,单次检查毫秒级,增量解析暂无必要)。
- **语义高亮**(textDocument/semanticTokens/full):两层合成——词法层永远可用
  (关键字/字符串/数字/注释 + 前驱 token 规则定位声明名与 `.field`/`::member`),
  Check 成功时叠加语义层(`NameExpr.symbol` 精确分类引用,天然处理遮蔽;NamedType
  覆盖类型位置;NewExpr/ResultExpr/match 模式覆盖构造点)。类别:comment/keyword/
  string/number/type/function/variable/parameter/property/enumMember,修饰
  declaration/builtin。残缺代码退化为纯词法着色。
- **内存覆盖磁盘**:打开的文档以内存文本参与 `use` 依赖装载——依赖文件的未保存修改
  立即生效于引用它的文件;任一文档变化后重查全部打开文档(依赖失效的最简正确解)。
- **诊断归组**:语法错误按 Parse 标注的来源文件归组发布(依赖文件的语法错误显示在该
  文件上);错误修复后推送空诊断清空波浪线。
- **位置换算**:内部 `Span`(1 基行、0 基列、Unicode 码点)换算为 LSP(0 基、UTF-16
  码元);范围从报错点延到词尾便于渲染。
- 诊断范围是 `Check` 的完整用户面:语法/名称/类型/效果/错误处理/别名/字符/未实现八类。
- **悬停**(textDocument/hover):光标处名字显示符号信息——局部绑定的
  `val/var/mut name: T`、参数、函数签名(`fun add(i32, i32) -> i32`)、内建、
  编译期常量、struct/variant 摘要。遮蔽天然正确(引用经 `NameExpr.symbol`)。
- **跳转定义**(textDocument/definition):名字引用跳到声明位置;`use` 依赖的
  声明跳到其自身文件(声明位置与来源文件由 Symbol.declSpan/declFile 携带,
  Load 装载时按声明粒度回填)。Check 失败时两者都答 null——不对残缺代码做猜测。

## 已知限制(第一版)

- (已解决)sema 错误归声明所在文件:Load 装载时按声明粒度记录来源文件
  (Program.declFiles),Check 按声明压栈,诊断自动归组——`use` 依赖里的类型错误
  显示在依赖文件上;CLI 输出带文件名前缀(单文件一致显示)。
- **依赖语法错误中止装载**:某文件语法错误会让整条装载链提前中断(与 CLI 同款行为),
  其他文件的 sema 检查要等语法修复后才恢复。
- 悬停/跳转的已知边界:声明名本身的悬停不做(引用面已覆盖);类型名(类型位置与
  构造点 `S#{...}`)的悬停/跳转经 Check 暴露的类型表(Program.typeSymbols)工作,
  内建类型名(i32 等)无结果;跳转落点在声明语句起点(绑定名没有独立 span)。
  补全未实现。
- `Span` 是单点不是区间,重命名等需要 range 的操作前需先把 span 扩成 range
  (高亮/悬停/跳转不受影响——token 流自带长度)。

## 测试

- `test/LspTest.kt`:录制客户端断言发布行为——打开/修改/关闭、UTF-16 换算(😀 同行
  差 1)、依赖内存覆盖、依赖修改的跨文件失效、错误修复清空。
- `test/SemanticTokensTest.kt`:词法层在残缺代码上可用、函数声明/调用/内建、局部
  遮蔽内建仍标 variable、参数/类型注解/构造点/变体与 match 模式、UTF-16 列换算、
  delta 编码良构。
- 协议冒烟(python 构帧,stdin/stdout):initialize 握手 → didOpen 出诊断 →
  didChange 清空 → shutdown/exit 退出码 0;semanticTokens/full 端到端解码校验。
