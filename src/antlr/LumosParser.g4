parser grammar LumosParser;

options { tokenVocab = LumosLexer; }

@header { package lumos.parse; }

program: nl* fileAnnotations? (decl | nl)* EOF;

// 文件注解列表(文件头):@file [ @xxx(...), @yyy, ]——只许出现在文件开头、第一条声明之前;
// 方括号内的换行由词法忽略,列表项复用 annotation(带 @)。
fileAnnotations: AT NAME LBRACK (annotation | COMMA)* RBRACK;

decl
    : useDecl
    | constDecl
    | funDecl
    | structDecl
    | variantTypeDecl
    | enumTableDecl
    | markDecl
    | opaqueDecl
    | contractDecl
    | declBlock
    | implBlock
    ;

// 批量附加注解的声明块。
declBlock: annotation+ LBRACE (decl | nl)* RBRACE;

// 可见性
// - pub 对所有人可见
// - prv 只有本文件可见
// - 默认包内可见
vis: PUB | PRV;

// 导入
// - use "path/to/file.lm" 导入文件 file.lm 为 file
// - use * = "path/to/file.lm" 导入文件 file.lm 内的所有顶层符号
// - use ::dependency.foo 导入依赖包 dependency 内的路径 foo
// - use My* = ::dependency 导入依赖包 dependency 内的所有顶层符号并全部添加前缀 My
// 其余形式不一一列举
useDecl
    : annotations? vis?
      annotations? USE
      ((useName | usePattern) ASSIGN)?
      useTarget
    ;

useName: NAME; // 别名
usePattern: NAME? STAR NAME?; // 通配别名，My* / *Vec / My*Vec
useTarget: STRING | qualifiedName (DOT STAR | STAR NAME?)?;

markDecl
    : annotations? vis?
      annotations? MARK NAME
    ;

// 不透明外部类型：表示由外部定义，lumos 看不到内部；值是外来句柄。
// = 右边是外部名（JVM 后端上是 Java 类名「包.类」），可省。
opaqueDecl
    : annotations? vis?
      annotations? OPAQUE NAME
      (ASSIGN STRING)?
    ;

// 实现块，暂时只支持常量，注解不被内部继承
implBlock
    : annotations? vis?
      annotations? IMPL qualifiedName
      LBRACE (decl | nl)* RBRACE
    ;

// 顶层暂时只支持 val，var 目前不支持
constDecl
    : annotations? vis?
      annotations? FFI?
      annotations? (VAL | VAR)
      qualifiedName (COLON type)? ASSIGN freeExpr
    ;

// 注解
// - @name
// - @name()
// - @name(xxx = expr1, yyy = expr2, expr3, ...)
// - @name(name: Type, ...)
// - @env(val name: Type, var other: Type)
annotations: (annotation nl?)+;
annotation: AT NAME (LPAREN (annotationArg (COMMA annotationArg)*)? RPAREN)?;
annotationArg: (VAL | VAR)? NAME COLON type | NAME ASSIGN freeExpr | freeExpr;

// 契约，身份的集合，支持定义超集与子集
contractDecl
    : annotations? vis?
      annotations? CONTRACT
      NAME depClause?
      LBRACE (contractSig | contractDefault | nl)* RBRACE;
depClause: (SUPSET | SUBSET) qualifiedName (COMMA qualifiedName)*;
contractSig: NAME paramList (ARROW type)?;
// 显式默认行:`default 名字 = 契约.函数`;与签名行通过第二个记号区分。
contractDefault: NAME NAME ASSIGN qualifiedName;

// 限定路径，内建/全局路径或本地匹配
qualifiedName: (PP | CC)? NAME (DOT NAME)*;

funType
    : annotations? (DEF | FUN | ACT)
      LPAREN (type (COMMA type)*)? RPAREN (ARROW ret=type)?
    ;

funDecl
    : annotations? vis?
      annotations? FFI?
      annotations? (DEF | FUN | ACT)
      qualifiedName genericParams? paramList? (ARROW annotation* type)?
      fnBody?
    ;

genericParams: LBRACK genericParam (COMMA genericParam)* RBRACK;

// 类型参数约束:T: C / T: C1 + C2。
genericParam: NAME (COLON constraint)?;
constraint: qualifiedName (PLUS qualifiedName)*;

// vararg 尾位:... / ...: T。
paramList: LPAREN (param (COMMA param)*)? (COMMA ELLIPSIS (COLON type)?)? RPAREN;

// 参数前缀：
// - val 默认前缀（只读副本，不写回）
// - var 函数内可重绑定的局部副本，不写回调用方
// - inout 可读写副本，成功返回时写回、失败回滚
// - 其余（含旧前缀 rw、未实现的 ro/wo）视为 val 保证函数类型正常解析，后续 pass 拒绝
param: annotation* (VAL | VAR | NAME)? NAME COLON type;

// 值类型或身份类型
// ffi struct 不允许泛型
structDecl
    : annotations? vis?
      annotations? (IDENTITY | FFI)?
      annotations? STRUCT
      NAME genericParams?
      LBRACE (field | COMMA | nl)* RBRACE
    ;
field: NAME COLON type;

variantTypeDecl: annotations? vis? annotations? VARIANT NAME genericParams? LBRACE (variant | COMMA | nl)* RBRACE;
variant: NAME (LPAREN type RPAREN)?;

// 数据表 enum。
enumTableDecl: annotations? vis? annotations? ENUM NAME LBRACE (tableHeader | tableRow | COMMA | nl)* RBRACE;
tableHeader: LBRACK nameHeaderCol (tableCol | COMMA tableCol)* COMMA? RBRACK;
nameHeaderCol: NAME COLON ENUM;
// 列表项:列名:类型名 [列标注...]。
tableCol: NAME COLON NAME NAME*;
tableRow: LBRACK NAME (COMMA freeExpr)* RBRACK;

type: typePrimary (OR typePrimary)?;

typePrimary
    : tupleType
    | funType
    | LBRACK type (COMMA freeExpr)* RBRACK // [T] 切片 / [T, N, ...] 数组
    | (AMP | STAR) typePrimary // &T 有担保指针 / *T 无担保地址
	| MUT LBRACK type RBRACK // 下方的 qualifiedName 为 mut 时的情况，之后合并
	| qualifiedName (LBRACK type (COMMA type)* RBRACK)? // 名称 + 泛型实参
    | LPAREN type RPAREN
    // 联合类型 (A | B | C):必须带括号(与 T or E、或模式、契约代数的 | 区分);
    // 成员是 typePrimary——函数类型等自带括号,成员里不出现 or
    | LPAREN typePrimary (PIPE typePrimary)+ RPAREN
    ;

// 元组类型 (T1, T2, ...) / (x: T1, y: T2, ...):至少两元;(T) 是分组。
tupleType: LPAREN (NAME COLON)? type (COMMA (NAME COLON)? type)+ RPAREN;

// 代码块 / lambda
// - `* ... ->` 带参块
// - `->` 或 无前缀 零参块
// 代码块与 lambda 表达式合并处理，语义由上下文决定
braceBlock: LBRACE (nl* (STAR lambdaParams)? ARROW)? braceBody RBRACE;
// 块体
// - 空或只有分隔符
// - 首句加后续语句
braceBody: sep* (stmt moreStmts)?;
moreStmts: (sep+ stmt)* sep*;
sep: SEMI | nl;

// 函数体:块或 = 表达式。
fnBody: braceBlock | ASSIGN freeExpr;

stmt
    : bindStmt
    | assignStmt
    | assertStmt
    | freeExpr
    // 语句块里的函数声明(嵌套函数):文法已开放,Check 报未实现。只有 braceBlock 是语句块
    // (函数体/if·else·while·for 体/lambda 体/run 块/or 右侧块/match 臂块);struct 体、
    // 构造块、字面量块、类型体块、顶层声明块各有自己的规则,不受影响。
    // `fun/def/act 名字` 是声明形态,与表达式位的函数类型 `fun(…) -> …` 由下一个记号区分。
    | funDecl
    ;

bindStmt: (VAL | VAR) bindPattern (COLON type)? ASSIGN freeExpr;

// 断言语句:运行时验证 + 证明事实(@checked 的 checked 上下文中条件事实
// 对后续代码可用;违反即 trap)。
assertStmt: ASSERT freeExpr;

// 绑定模式:名字("_" = 通配)或嵌套元组(至少两元,单元素括号位不构成解构)。
bindPattern: NAME | LPAREN bindPattern (COMMA bindPattern)+ RPAREN;

// 单目标或元组目标的赋值/复合赋值。
assignStmt
    : lvalue assignOp freeExpr
    | LPAREN lvalue (COMMA lvalue)+ RPAREN assignOp freeExpr
    ;

// 原地修改 `x = x + 1` => `x += 1`，`x = x <= y` 不会有类型允许
assignOp: binOp? ASSIGN;

lvalue
    : qualifiedName
    | lvalue DOT NAME // 元素访问
    | lvalue LBRACK freeExpr (COMMA freeExpr)* RBRACK // 取下标
    | lvalue LBRACK RBRACK // 取全体
    ;

// if 条件后的首记号决定臂形态;提取 ifTail 避免预测横跨整个条件。
ifExpr: IF headExpr ifTail;
ifTail: ifBranch (ELSE elseBranch)?;
// 简写臂只收表达式:函数声明不能放在简写臂位。`else fun g() { … }` 的 `{` 既是 g 的函数体、
// 又可能是无体声明后接的尾随 lambda,funDecl 的 fnBody? 判定因此不再是 LL(1),且所有调用位置
// (含顶层声明)共享——函数体里一旦有语法错,"无体"备选就会胜出。要声明请用花括号块。
ifBranch: braceBlock | COMMA freeExpr;
elseBranch: braceBlock | freeExpr;
// else 归最近的 if。
// 循环标签:name@for / name@while。
label: NAME AT;
whileExpr: label? WHILE headExpr invariantExpr? braceBlock;
invariantExpr: INVARIANT '(' freeExpr ')';
forExpr: label? FOR NAME IN headExpr (DOTDOT headExpr)? braceBlock;

// 表达式位两分:
// - headExpr 用于控制结构头部,不允许尾随 lambda,其后的花括号绑定到控制结构;
//   lambda 想进头部需加括号,如 `if (f { ... }) { ... }`。
// - freeExpr 用于其余位置,允许 `f(x) { ... }`、`f { ... }` 等尾随 lambda。
// 两条链同形,仅后缀层不同。
//
// 二元运算全部左结合;or-catch 独立一层,右侧可写花括号块。
headExpr: headBinary (OR headBinary)*;
freeExpr: freeBinary (OR freeBinary)*;
headBinary: headUnary (binOp headUnary)*;
freeBinary: freeUnary (binOp freeUnary)*;
// 二元运算，按优先级排序：
// - `*` `/` `%`
// - `+` `-`
// - `<<` `>>` `<<~` `~>>`
// - `<` `>` `<=` `>=`
// - `==` `!=`
// - `&`
// - `^`
// - `|`
// - `&&`
// - `||`
// - `~>`
binOp
    : STAR | SLASH | PERCENT
    | PLUS | MINUS
    | SHL | SHR | ROL | ROR
    | LT | GT | LE | GE
    | EQ | NE
    | AMP | CARET | PIPE
    | ANDAND | OROR
    | SELECT
    ;
headUnary: (EXCL | AMP | MINUS) headUnary | headPostfix;
freeUnary: (EXCL | AMP | MINUS) freeUnary | freePostfix;
headPostfix: primary postfixOp*;
freePostfix: primary (postfixOp | lambdaSuffix)*;

// 尾随 lambda 是高于二元运算的后缀形式,可带注解/标签前缀:
// `f(x) { ... }` / `xs[i] { ... }` / `a.b { ... }` / `f { ... }`。
lambdaSuffix: annotation* label? braceBlock;

postfixOp
    : DOT NAME
    | LBRACK freeExpr (COMMA freeExpr)* RBRACK
    | LBRACK RBRACK
    | argList
    | AS type
    | ASQ type
    | TO type
    | BITCAST type
    ;

primary
    : primaryAtom
    | ifExpr
    | pinExpr
    | withExpr
    | braceBlock
    ;

pinExpr
    : PIN NAME braceBlock // 将已有绑定钉在稳定地址
    | PIN NAME ASSIGN headExpr braceBlock // 求值并绑定到新的稳定地址槽
    ;

withExpr
    : WITH headExpr braceBlock // 设定环境变量
    ;

primaryAtom
    : tupleExpr
    | qualifiedName (LBRACK type (COMMA type)* RBRACK)? LSHARPLBRACE (fieldInit | COMMA | nl)* RBRACE
    | MUT LPAREN freeExpr RPAREN
    | literal
    | LSHARPLBRACE (mapEntry | COMMA | nl)* RBRACE
    | arrayLit
    | qualifiedName
    | matchExpr
    | whileExpr
    | forExpr
    | terminalExpr
    | LPAREN freeExpr RPAREN
    | LPAREN RPAREN
    ;

// DSL 词(DSTRING)是字面量位的表达式:闭合之后可以直接接表达式;建树时交给处理器展开(见 docs/dsl.md)。
literal: NUM | STRING | MSTRING | CHAR | CHAR_CODE | DSTRING;

terminalExpr
    : t = (RETURN | LEAVE | BREAK | CONTINUE | FAIL)
      ({$t.line == _input.LT(1).getLine()}? AT NAME)?
      ({$t.line == _input.LT(1).getLine()}? freeExpr)?
    ;

matchExpr: MATCH headExpr LBRACE (matchArm | nl)* RBRACE;
// or 模式与可选守卫:A | B if cond => e。
matchArm: pattern (PIPE pattern)* (IF freeExpr)? FATARROW freeExpr;
pattern
    : structPattern
    | tuplePattern
    | parenPattern
    | NAME COLON type // 带类型的绑定 n: T(联合按成员类型拆;仅 match 分支顶层合法)
    | NUM (DOTDOT NUM)?
    | CHAR
    | CHAR_CODE
    | qualifiedName (LPAREN pattern RPAREN)?
    ;

// struct 模式：P#{ x: 子模式, y: _ }
structPattern: qualifiedName LSHARPLBRACE (fieldPattern | COMMA | nl)* RBRACE;
fieldPattern: NAME COLON pattern (PIPE pattern)*;

// 元组模式 (p1, p2)(arity >= 2);(p) 是分组 ≡ p,一元元组模式不存在。
tuplePattern: LPAREN pattern (COMMA pattern)+ RPAREN;
parenPattern: LPAREN pattern RPAREN;

// 元组表达式 (e1, e2, ...):至少两元;(e) 是括号分组。
tupleExpr: LPAREN (NAME COLON)? freeExpr (COMMA (NAME COLON)? freeExpr)+ RPAREN;

// lambda 参数段:至少一个参数,逗号分隔,无尾逗号,允许换行。
lambdaParams: nl* lambdaParam (COMMA nl* lambdaParam)* nl*;
// lambda 参数类型可省略。
lambdaParam: NAME (COLON type)?;

fieldInit: NAME COLON freeExpr;
// 数组字面量:#[1, 2, 3] / i32#[1, 2],可显式标注元素类型并允许尾逗号。
arrayLit: type? LSHARPBRACK (freeExpr (COMMA freeExpr)* COMMA?)? RBRACK;

mapEntry: freeExpr COLON freeExpr;
argList: LPAREN (callArg (COMMA callArg)*)? RPAREN;
// 命名实参:name = 表达式;NAME 后的 = 可与表达式实参无歧义地区分。
callArg: NAME ASSIGN freeExpr | freeExpr;

nl: NL+;
