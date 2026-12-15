parser grammar LumosParser;

options { tokenVocab = LumosLexer; }

@header { package lumos.parse; }

program: (decl | nl)* EOF;

decl
    : useDecl
    | constDecl
    | funDecl
    | structDecl
    | variantTypeDecl
    | enumTableDecl
    | markDecl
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

useDecl: vis? USE useTarget;
useTarget
    : NAME ASSIGN STRING
    | usePattern ASSIGN STRING
    | STRING
    | NAME ASSIGN qualifiedName
    ;

// 通配别名模式:My* / *Vec / My*Vec。
usePattern: NAME? STAR NAME?;

markDecl: annotations? vis? annotations? MARK NAME;

// impl 块:在 owner 类型上批量附加静态成员,内部 val 省略 owner 前缀。
// `impl A { val a = 1; val b = 2 }` 等价于 `val A.a = 1; val A.b = 2`。
// 块头的可见性(pub impl / prv impl)并入没写 vis 的成员;块内只收 val 声明——
// 静态成员的检查/求值/导出与顶层 val 同一条管线(见 docs/language-design.md 静态成员条目)。
implBlock: vis? IMPL qualifiedName LBRACE (constDecl | nl)* RBRACE;

// 顶层暂时只支持 val，var 目前不支持
constDecl
    : annotations? vis?
      annotations? FFI?
      annotations? (VAL | VAR)
      qualifiedName (COLON type)? ASSIGN freeExpr
    ;

// 注解
// - @name
// - @name(xxx = expr1, yyy = expr2, expr3, ...)
// - @name(name: Type, ...)
annotations: (annotation nl?)+;
annotation: AT NAME (LPAREN annotationArg (COMMA annotationArg)* RPAREN)?;
annotationArg: NAME COLON type | NAME ASSIGN freeExpr | freeExpr;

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
// - val 默认前缀
// - var 函数内可换绑，无法影响外部
// - rw 内部修改后随函数返回传递给外部
// - 其余视为 val 保证函数类型正常解析，后续 pass 拒绝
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
    | LBRACK type (COMMA freeExpr)* RBRACK // [T] 切片 / [T, N, ...] 数组
    | AMP typePrimary // &T 有担保指针
    | STAR typePrimary // *T 无担保地址
    | funType
	| MUT LBRACK type RBRACK // 下方的 qualifiedName 为 mut 时的情况，之后合并
	| qualifiedName (LBRACK type (COMMA type)* RBRACK)? // 名称 + 泛型实参
    | LPAREN type RPAREN
    ;

// 元组类型 (T1, T2, ...) / (x: T1, y: T2, ...):至少两元;(T) 是分组。
tupleType: LPAREN (NAME COLON)? type (COMMA (NAME COLON)? type)+ RPAREN;

funType: (DEF | FUN | ACT) LPAREN (type (COMMA type)*)? RPAREN (ARROW ret=type)?;

// 语句之间必须由分号或换行分隔。
// lambda 与块共用花括号语法:
// - `* ... ->` 带参 lambda;
// - `->` 显式零参 lambda;
// - 其余为块或省略箭头的零参 lambda。
// 带参必须以 `*` 开头,以便与块内语句区分。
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
    | withStmt
    | freeExpr
    ;

bindStmt: (VAL | VAR) bindPattern (COLON type)? ASSIGN freeExpr;

// 绑定模式:名字("_" = 通配)或嵌套元组(至少两元,单元素括号位不构成解构)。
bindPattern: NAME | LPAREN bindPattern (COMMA bindPattern)+ RPAREN;

// 单目标或元组目标的赋值/复合赋值。
assignStmt
    : lvalue assignOp freeExpr
    | LPAREN lvalue (COMMA lvalue)+ RPAREN assignOp freeExpr
    ;
assignOp
    : ASSIGN
    | (PLUS | MINUS | STAR | SLASH | PERCENT
      | SHL | SHR | ROL | ROR
      | AMP | PIPE | CARET) ASSIGN
    ;

lvalue
    : qualifiedName
    | lvalue DOT NAME // 元素访问
    | lvalue LBRACK freeExpr (COMMA freeExpr)* RBRACK // 取下标
    | lvalue LBRACK RBRACK // 取全体
    ;

withStmt
    : WITH PIN NAME braceBlock // 将值从托管域取出
	| WITH NAME ASSIGN PIN headExpr braceBlock // 将值从托管域取出
    | WITH headExpr braceBlock // 设定环境变量
    ;

// if 条件后的首记号决定臂形态;提取 ifTail 避免预测横跨整个条件。
ifExpr: IF headExpr ifTail;
ifTail: ifBranch (ELSE elseBranch)?;
ifBranch: braceBlock | COMMA freeExpr;
elseBranch: braceBlock | freeExpr;
// else 归最近的 if。
// 循环标签:name@for / name@while。
label: NAME AT;
whileExpr: label? WHILE headExpr braceBlock;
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
binOp
    : STAR | SLASH | PERCENT
    | PLUS | MINUS
    | SHL | SHR | ROL | ROR
    | LT | GT | LE | GE
    | EQ | NE
    | AMP | CARET | PIPE
    | ANDAND | OROR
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
    | braceBlock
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

literal: NUM | STRING | MSTRING | CHAR | CHAR_CODE;

terminalExpr
    : t = (RETURN | LEAVE | BREAK | CONTINUE | FAIL)
      ({$t.line == _input.LT(1).getLine()}? AT NAME)?
      ({$t.line == _input.LT(1).getLine()}? freeExpr)?
    ;

matchExpr: MATCH headExpr LBRACE (matchArm | nl)* RBRACE;
// or 模式与可选守卫:A | B if cond => e。
matchArm: pattern (PIPE pattern)* (IF freeExpr)? MATCHARROW freeExpr;
pattern
    : structPattern
    | tuplePattern
    | parenPattern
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
