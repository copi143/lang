grammar example;

/*
 * 引用三档（T 是对象类型；变量里没有值语义）：
 *   val x: T     COW 只读副本，本绑定不可写，占着共享缓冲
 *   var x: T     COW 可写副本，不唯一则写时分裂，其它 val/var 看不见
 *   mut x: T     可变引用，原地写，所有 mut 别名立刻看见；编译器永不隐式拷贝
 *
 * 铁律：mut 不得与 val/var 同时指向同一对象。
 *
 * 函数颜色：
 *   def  编译期，只收 val，只调 def
 *   fun  无副作用，只收 val/var，只调 fun/def，禁止 pin 与可写 [T]
 *   act  有副作用，三档都能收，可 pin
 *   fun 用在 act 位置时自动升
 *
 * 相等：只比内容，不提供身份比较。val/var 语义上可随时拷贝。
 *
 * 错误：fun 可声明 -> T or E；fail e 走错误侧；x or d 短路得到 T。
 * x or fail 原样穿透；x or fail e 包装成新错误再穿透。
 * x or e => expr 绑定原来的 E；or 右边是任意表达式。
 * 两边都是相同的 T or E 则结果仍是 T or E。
 * 会失败的 fun 对 var 对象参数先拷再写，成功写回，失败丢副本。
 * act 必须立刻用 or 处理 T or E，不能把错误再往外抛。
 *
 * 布尔：&& ||。or 只用于错误。
 * 表达式：if / match / 块 / fail 都是表达式。
 *
 * mark T  编译期证明，只能 val 传递，运行时擦除。需要身份时自己放 UUID 一类字段。
 *
 * 内存：源码不写 gc/rc/arena/pool/Frame。{} 都是 region 候选，失败则 GC。
 *
 * 成员调用只是糖：recv.f(a) ≡ f(recv, a)。没有 this、没有 impl。
 *
 * 导入：use "file.lang" 相对当前文件，名字摊进同一空间。
 * 同一文件只收一次。循环导入报错。路径必须相对。
 * 导入文件里的 main 丢掉，只留入口文件的 main。
 * 没有改名、没有选择导入、没有包。
 *
 * COW 实现策略（不改语义：val/var 语义上都是拷贝；move/eager/COW 是实现选择）：
 *   var b = a 按（类型 × 源活性）分三档：
 *     源绑定之后不再读        → move，零成本
 *     flat 且 ≤ 内联预算      → eager copy，纯值类型，连 val 绑定都直接拷，无 refcount
 *     其余（boxed / 大 flat） → 真 COW，val 共享免费，var 首次写分裂
 *   flat = 无堆字段的定长类型；「内联预算」与栈内联优化共用同一个旋钮，不进 spec。
 *
 * 唯一性是可传播的数据流事实：
 *   别名只在两处产生：绑定语句、调用边界（callee 持有实参）。
 *   两个别名点之间的连续写共享一次唯一性检查；循环内不造别名则检查提出循环外。
 *   fun 无全局可写状态，逃逸分析容易，调用常常不破坏唯一性。
 *   双实现克隆：f$cow 为默认版本；调用点静态证明实参唯一时，按需实例化 f$unique，
 *   其内部写检查全消。只为单个热 var 参数特化，防 2^n 组合与泛型单态化叠加膨胀。
 *
 * 失败回滚（-> T or E 的 var 参数）：
 *   spec 只规定「失败时 var 参数对外无可见变化」，语义即 var 绑定 + 成功写回。
 *   优化器按 fail 点与写点的偏序分四档：
 *     从不写            → 本应是 val，lint
 *     可证无 fail       → unique 版本纯 inout，零拷贝零检查
 *     fail 全在写之前   → unique 版本原地写，失败时尚未动手
 *     写之后仍可能 fail → eager copy，失败丢副本
 */

program: decl* EOF;

decl
    : useDecl
    | defDecl
    | funDecl
    | actDecl
    | structDecl
    | enumDecl
    | markDecl
    ;

useDecl: USE STRING;

markDecl: MARK NAME;

// def WIDTH: i32 = 640
// def fib(n: i32) -> i32 { ... }
defDecl
    : DEF NAME ':' type '=' expr
    | DEF NAME genericParams? paramList (ARROW type)? block
    ;

funDecl: FUN NAME genericParams? paramList? (ARROW type)? block;
actDecl: ACT NAME genericParams? paramList? (ARROW type)? block;

genericParams: '<' NAME (',' NAME)* '>';

paramList: '(' (param (',' param)*)? ')';

// p: T 默认 val；var p: T 可写 COW inout；mut p: T 仅 act
param
    : VAR NAME ':' type
    | MUT NAME ':' type
    | NAME ':' type
    ;

structDecl: STRUCT NAME genericParams? '{' field* '}';
field: NAME ':' type;

enumDecl: ENUM NAME genericParams? '{' (variant (',' variant)* ','?)? '}';
variant: NAME ('(' type ')')?;

/*
 * 类型：
 *   T / List<T> / i32     托管引用（默认 COW / val）
 *   T or E                成功 T 或失败 E
 *   [T]                   原始指针，恰好一个有效元素（非空、未释放）
 *   []T                   slice，{ [T], len }
 *   [N]T                  数组，N 为整数或 def 常量
 *   Addr<T>               仅 native 地址，无「有效元素」约定
 *
 * [T] 指向元素本体，不是 COW 格子。&x.field 是 [U]，不是 Addr<U>。
 * Addr 只用于算术、未知合法性、和 C 交互。
 */
type: typePrimary (OR typePrimary)?;

typePrimary
    : ADDR '<' type '>'
    | '[' ']' type
    | '[' arraySize ']' type
    | '[' type ']'
    | INT_TYPE
    | UINT_TYPE
    | FLOAT_TYPE
    | BOOL
    | STR
    | CH
    | NAME ('<' type (',' type)* '>')?
    | '(' type ')'
    ;

arraySize: INT | NAME;

block: '{' stmt* '}';

stmt
    : bindStmt
    | assignStmt
    | withStmt
    | ifStmt
    | forStmt
    | whileStmt
    | returnStmt
    | breakStmt
    | expr
    ;

// val/var/mut 决定引用档，类型可省略
bindStmt
    : VAL NAME (':' type)? '=' expr
    | VAR NAME (':' type)? '=' expr
    | MUT NAME (':' type)? '=' expr
    ;

assignStmt: lvalue '=' expr;

lvalue
    : NAME
    | lvalue '.' NAME
    | lvalue '[' expr ']'
    | '*' unaryExpr
    ;

/*
 * with pin x { }          x 换模式，名字不变；块内可 &x、&x.field
 * with y = pin x { }      y: [T]；块内 x 冻结
 *
 * 栈/region：直接 &
 * GC 对象：必须先 pin 再 &
 * val 只能得到只读 [T]
 * var 先保证唯一（该分裂就分裂）再 pin，才能得到可写 [T]
 * mut pin 后可写 [T]，别名看见
 * 钉住期间禁止 COW 分裂、禁止改 backing、禁止重绑定；[T]/Addr 不能逃出 with
 */
withStmt
    : WITH PIN NAME block
    | WITH NAME '=' PIN expr block
    ;

ifStmt: IF expr block (ELSE ifStmt | ELSE block)?;
ifExpr: IF expr block (ELSE ifExpr | ELSE block)?;
forStmt: FOR NAME IN expr ('..' expr)? block;
whileStmt: WHILE expr block;
returnStmt: RETURN expr?;
breakStmt: BREAK;

matchExpr: MATCH expr '{' matchArm* '}';
matchArm: pattern '=>' expr;
pattern
    : INT
    | NAME ('(' pattern ')')?
    ;

expr: catchExpr;
catchExpr: orExpr (OR catchRhs)*;
catchRhs: NAME '=>' expr | expr;
orExpr: andExpr (OROR andExpr)*;
andExpr: eqExpr (AND eqExpr)*;
eqExpr: relExpr (('==' | '!=') relExpr)*;
relExpr: addExpr (('<' | '>' | '<=' | '>=') addExpr)*;
addExpr: mulExpr (('+' | '-') mulExpr)*;
mulExpr: unaryExpr (('*' | '/') unaryExpr)*;

unaryExpr
    : '&' unaryExpr          // 取 [T]；GC 对象须已 pin
    | '-' unaryExpr
    | '*' unaryExpr          // 解引用 [T] / Addr<T>
    | postfixExpr
    ;

postfixExpr
    : primary postfixOp*
    ;

postfixOp
    : '.' NAME
    | '[' expr ']'
    | argList
    | AS type
    ;

primary
    : INT
    | FLOAT
    | STRING
    | CHAR
    | TRUE
    | FALSE
    | NAME ('<' type (',' type)* '>')? '{' (fieldInit (',' fieldInit)*)? '}'
    | NAME
    | matchExpr
    | ifExpr
    | FAIL expr?   // 有参数必须同一行；or fail 单独出现则原样穿透
    | '(' expr ')'
    | block
    ;

fieldInit: NAME ':' expr;
argList: '(' (expr (',' expr)*)? ')';

// ----- lexer -----
// 关键字必须在 NAME / INT_TYPE 之前

USE: 'use';
DEF: 'def';
FUN: 'fun';
ACT: 'act';

VAL: 'val';
VAR: 'var';
MUT: 'mut';

STRUCT: 'struct';
ENUM: 'enum';
MARK: 'mark';

IF: 'if';
ELSE: 'else';
FOR: 'for';
WHILE: 'while';
IN: 'in';
MATCH: 'match';
RETURN: 'return';
BREAK: 'break';
FAIL: 'fail';
WITH: 'with';
PIN: 'pin';
TRUE: 'true';
FALSE: 'false';
BOOL: 'bool';
STR: 'string';
CH: 'char';
ADDR: 'Addr';
AS: 'as';

AND: '&&';
OROR: '||';
OR: 'or';

ARROW: '->';

INT_TYPE: 'i' DIGIT+;
UINT_TYPE: 'u' DIGIT+;
FLOAT_TYPE: 'f' DIGIT+;

NAME: (LETTER | '_') (LETTER | DIGIT | '_')*;

INT: DIGIT+ ('_' [iu] DIGIT+)?;
FLOAT: DIGIT+ '.' DIGIT+ ('_' 'f' DIGIT+)?;

STRING: '"' (~["\\\r\n] | '\\' .)* '"';
CHAR: '\'' (~['\\\r\n] | '\\' .) '\'';

WS: [ \t\r\n]+ -> channel(HIDDEN);
LINE_COMMENT: '//' ~[\r\n]* -> channel(HIDDEN);
BLOCK_COMMENT: '/*' .*? '*/' -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment LETTER: [a-zA-Z];
