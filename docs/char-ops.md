# 字符与字符串操作：当前实现

**当前状态：已实现。** `char` 是 Unicode 标量值（0..0x10FFFF，不含代理区 0xD800–0xDFFF），运行时定长 32 位。
`string` 是合法规范编码的 UTF-8 字节序列，payload 不变量由所有构造路径维护：字面量按源文本编码、`+` 拼接两侧合法则结果合法、`str()` 构造时校验。
任何违反不变量的构造都以 trap 结束，可观察文本始终保持合法。

由此，string 的"字符"单位只有一种：**标量**。`len(s)` 返回标量个数；`s[i]` 读第 i 个标量；`for c in s` 迭代标量。字节数与字节访问一律经由独立的字节视图，不再混入 string 本身。

## 操作面

```text
codepoint(c: char) -> i32    // 取标量值
chr(v: i32) -> char          // 由标量值构造 char；代理区或超出 0..0x10FFFF 时 trap
bytes(s: string) -> [i32]    // 独立字节副本；元素为各字节的无符号值 0..255
str(c: char) -> string       // 单标量字符串
str(bs: [i32]) -> string     // 字节构造；元素必须都在 0..255 且整体为合法规范 UTF-8，否则 trap
is_ascii(c: char) -> bool    // 标量值 <= 0x7F
```

既有操作保持既有语义：`+` 拼接两个 string；`==` 逐字节比较（两侧均为合法规范 UTF-8，等价于按标量序列比较）。
`print(char)` 按标量值输出 UTF-8 并校验合法性；`print(string)` 原样输出 payload。`print(string)` 的实参是空指针时同样 trap（`rt: null obj`，与 `len`、传参与其余对象入口一致）——空指针不是任何合法的 string 值，来源只有被 move 清空或未赋值的槽（如 `[string]` 数组的未赋值元素）；空串 `""` 是合法值，照常输出一个换行。

## 多行原始字符串字面量

多行字符串以 `"""` 开始，开始定界符后必须换行；正文**不支持任何转义**，反斜杠只是普通字符。只有物理行中 `"""` 之前全是空格或 tab 时，它才是结束定界符，因此 `| text """ text` 中的三引号属于正文，`| """` 可以写出以三引号开头的内容行。

```text
val x = """
    | line 1
    | line 2
    | line 3
"""
```

上例的值是 `line 1\nline 2\nline 3`，定界符自身不贡献首尾换行。每行先去掉 `|` 前的缩进与 `|` 本身；若 `|` 后紧跟一个空格或 tab（`[ \t]`），再删除且仅删除这个字符，其余缩进和后缀空白原样保留。无 `|` 的空行、纯空白行直接跳过，无 `|` 的非空正文行是语法错误；裸 `|`、`| ` 或 `|` 后接一个 tab 表示显式空行。各内容行以 LF 连接，源码中的 LF、CRLF、CR 统一归一为 LF。

开始定界符后可以写一个空格或 tab 和自定义**注释标记**，再换行。标记不能为空，不能包含空格、tab、换行或 `"""`。正文中首次出现该标记的位置到行尾都是注释，同时删除标记左侧紧邻的连续 `[ \t]`；没有标记的行不修剪后缀空白。无标记形式完全禁用这套注释解释，`//`、`#` 等都只是正文。LSP 中正文与定界符使用字符串高亮，自定义标记到行尾使用注释高亮；开始行的标记声明本身仍是定界符的一部分，使用字符串高亮。

```text
val x = """ //
    // 删除注释后是无 | 空行，跳过
    | line 1   // 删除注释及其前面的三个空格
    | line 2···
    | // 删除注释后仍有 |，产生显式空行
    | line 3// 标记前不要求有空格
"""
```

上例中的 `·` 仅用于展示三个后缀空格，实际源码写普通空格；其值是 `line 1\nline 2   \n\nline 3`。注释中的行内 `"""` 同样不会闭合；若要结束字面量，仍须把它放在只有行首缩进的位置。

另一种原始正文形态是 **DSL 词**：名字紧贴反引号，单行写作 ``名字`内容` ``，多行写作 ``名字``` `` 起头、闭合行只含反引号的块。正文不参与任何排版规则，由名字对应的处理器解释；它已是字面量位的表达式，展开层尚未实现，见 [DSL 词](dsl.md)。

## 静态规则

- string 的整数下标只有读形式，返回 `char`；任何 string 下标赋值都是编译错误，提示改用 `bytes()`。
- `for c in s` 的迭代变量类型是 `char`；`for i in a..b` 的范围形式不变。
- `len` 接受任意数组 `[T]` 和 string：数组返回元素个数，string 返回标量个数，两种单位不共用一个名称下的多义性。
- `as` 只发生在数值类型之间；char 到数值 `as` 等价于取标量值。数值到 char 一律拒绝，必须用 `chr()` 显式构造并接受运行时校验。
- char 参与 `==` 与大小比较，按标量值的大小关系定义；char 不参与 `+`/`-` 等算术，也不与数值隐式混算。
- 内建 `len`、`print`、`codepoint`、`chr`、`bytes`、`str`、`is_ascii`、`array` 是预导入里的别名；用户同名声明合法并 shadow 预导入。
- 真内建经 `%%` 全路径恒可达（保留名制已废除）。
- `bytes(s)` 与 `str(...)` 的结果视为新值（不与实参建立别名关系），对结果写入按普通值语义处理，不触发别名诊断。

## 运行时行为

- string 的下标读与 `len` 是对 UTF-8 payload 的线性扫描：非 ASCII 下标访问为 O(i)、`len` 为 O(n)。
- for-in 把 `len` 提升为循环前一次求值，避免 O(n^2)。`len` 结果缓存属于后端实现策略，不属于语义。
- for-in 遵循通用契约：以迭代开始时的 string 为准，每轮生成新的 `val` 绑定；遍历期间不会观察外部修改。
- `bytes(s)` 产生之间相互独立的字节副本；对副本的写入不会影响源 string 或其他副本。string 本身已无任何原位写入口，其 COW 行为只作为实现优化存在。
- 运行时 trap 字符串：`invalid codepoint`（代理区/超界标量）、`invalid utf8`（非法或非规范编码）、`index out of bounds`、`null obj`（空指针对象，`print(string)` 亦然）。

## 支持范围

- 语法层：`char` 字面量、`\n`/`\t`/`\r`/`\0`/`\'`/`\"`/`\\` 转义；源码中的非 ASCII 字符直接按 UTF-8 读取。
- 数组元素支持全部标量（字节视图沿用 `[i32]`）；`u8` 标量保留，用于需要字节类型标注的代码。
- 范围边界：迭代单位是码点（字素簇迭代不在范围内）；`==` 保证逐码点相等（归一化等价不在范围内）。
- 算术覆盖标量值（uchar 算术不在范围内）；string 下标为只读（可写整数下标不在范围内）；`char` 构造经 `chr`（`as char` 缩写不在范围内）。

## 与设计文档的关系

[core-revision.md](core-revision.md) 第 7.1 节的字符/字符串条目已按本文定案落地；[language-design.md](language-design.md) 的类型与当前实现范围段落同步更新。

## 验证清单

- 标量单位：多字节字符串的 `len`、`for-in`、`s[i]` 均按标量计数（`stringScalarSemantics`）。
- 视图独立性：`bytes()` 副本写入不影响源 string 与其他绑定（`bytesViewIsIndependentCopy`、`bytesStrRoundTrip`）。
- 构造校验：`chr` 接受合法标量、拒绝代理区（`chrConstructsAndValidatesScalar`、`chrTrapOnSurrogate`）。
- `str([i32])` 拒绝非法字节序列（`strFromBytesTrapOnInvalidUtf8`）。
- 静态拒绝：string 下标写（`stringIndexWriteIsRejected`）、`str` 错误实参（`strWrongArgTypeIsRejected`）。
- `as char`（`castToCharIsRejected`）。
- 示例回归：`chars.lm`、`caesar.lm`、`infix.lm`、`rpn.lm`、`pal.lm`、`walk.lm` 由
`ExamplesBehaviorTest`（金样 + 优化开关差分）与 `LlvmEndToEndTest` 锁定。
- 运行用例经 clang 编译运行（临时产物在 `${java.io.tmpdir}/lumos/` 下创建并清理）；`./gradlew --offline test` 全量通过。
