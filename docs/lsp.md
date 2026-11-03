# LSP 服务(lumos-lsp)

诊断先行的语言服务器:打开/修改即检查,语法与类型错误实时推送到编辑器。

## 构建与配置

```
./gradlew installDist --offline
```

同一 jar 两个入口:`bin/lumosc`(CLI 编译器)与 `bin/lumos-lsp`(LSP,stdio JSON-RPC)。

Neovim(内置客户端):

```lua
vim.api.nvim_create_autocmd({ "BufRead", "BufNewFile" }, {
  pattern = "*.lm",
  callback = function(args)
    vim.lsp.start({
      name = "lumosc",
      cmd = { "/path/to/lumos/build/install/lumosc/bin/lumos-lsp" },
      root_dir = vim.fs.dirname(vim.fs.find({ ".git" }, { upward = true })[1] or args.file),
    })
  end,
})
```

VS Code:任选一个通用 LSP 客户端扩展(如 `marioslab.vscode-lsp` 类),server 命令填
`build/install/lumosc/bin/lumos-lsp`,文件关联 `*.lm`。

## 工作方式

- **文档同步 Full**:每次 didOpen/didChange 编辑器推送全文,防抖 250ms 后全量
  `Load + Check`(文件小,单次检查毫秒级,增量解析暂无必要)。
- **内存覆盖磁盘**:打开的文档以内存文本参与 `use` 依赖装载——依赖文件的未保存修改
  立即生效于引用它的文件;任一文档变化后重查全部打开文档(依赖失效的最简正确解)。
- **诊断归组**:语法错误按 Parse 标注的来源文件归组发布(依赖文件的语法错误显示在该
  文件上);错误修复后推送空诊断清空波浪线。
- **位置换算**:内部 `Span`(1 基行、0 基列、Unicode 码点)换算为 LSP(0 基、UTF-16
  码元);范围从报错点延到词尾便于渲染。
- 诊断范围是 `Check` 的完整用户面:语法/名称/类型/效果/错误处理/别名/字符/未实现八类。

## 已知限制(第一版)

- **sema 错误归入口文件**:`use` 进来的函数体内的类型错误会标注到当前编辑的文件
  (AST 声明尚未携带来源文件信息;语法错误无此问题)。后续给声明族补 fileName 后修正。
- **依赖语法错误中止装载**:某文件语法错误会让整条装载链提前中断(与 CLI 同款行为),
  其他文件的 sema 检查要等语法修复后才恢复。
- 未实现补全/悬停/跳转定义等请求(能力未声明,编辑器不会发送);`Span` 是单点不是
  区间,做跳转/高亮前需先把 span 扩成 range。

## 测试

- `test/LspTest.kt`:录制客户端断言发布行为——打开/修改/关闭、UTF-16 换算(😀 同行
  差 1)、依赖内存覆盖、依赖修改的跨文件失效、错误修复清空。
- 协议冒烟(python 构帧,stdin/stdout):initialize 握手 → didOpen 出诊断 →
  didChange 清空 → shutdown/exit 退出码 0。
