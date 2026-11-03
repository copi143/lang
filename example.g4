grammar example;

/*
 * 语言设计、语义约定、实现状态及设计评价见 docs/language-design.md。
 * 本文件保留完整语法草案；编译器当前实现语法见 src/main/antlr/Lang.g4。
 */

program: decl* EOF;

decl
    : useDecl
    | defDecl
    | funDecl
    | actDecl
    | structDecl
    | variantTypeDecl
    | enumTableDecl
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

// tagged union；数据表形式的 enum（[name: enum, ...] 行语法）另行声明，见 docs/enum-table.md。
variantTypeDecl: VARIANT NAME genericParams? '{' (variant (',' variant)* ','?)? '}';
variant: NAME ('(' type ')')?;

// 数据表 enum：静态关联数据表，行即 variant；列默认唯一，repeatable 放弃唯一，index 生成反查。
// 标注用 NAME 承载（unique / repeatable / index），避免它们成为全局关键字。
enumTableDecl: ENUM NAME '{' tableHeader (',' tableRow)* ','? '}';
tableHeader: '[' nameHeaderCol (',' tableCol)* ']';
nameHeaderCol: NAME ':' ENUM;
tableCol: NAME ':' type tableAttr*;
tableAttr: NAME;
tableRow: '[' NAME (',' expr)* ']';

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
    : resultPattern
    | INT
    | RADIX_INT
    | NAME ('(' pattern ')')?
    ;

resultPattern: NAME '::' NAME '(' pattern ')';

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
    : WRAP postfixExpr      // 将立即处理型调用显式封装为 Result
    | '&' unaryExpr          // 取 [T]；GC 对象须已 pin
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
    : resultConstruct
    | INT
    | FLOAT
    | STRING
    | CHAR
    | CHAR_CODE
    | RADIX_INT
    | TRUE
    | FALSE
    | NAME ('<' type (',' type)* '>')? '{' (fieldInit (',' fieldInit)*)? '}'
    | NAME
    | matchExpr
    | ifExpr
    | FAIL expr?   // 有参数必须同一行；or fail 单独出现则原样穿透
    | '(' expr ')'
    | '(' ')'
    | block
    ;

fieldInit: NAME ':' expr;
resultConstruct: NAME '::' NAME argList;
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
VARIANT: 'variant';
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
WRAP: 'wrap';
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
// 字符字面量：撇号前缀 + 一个码点（无闭合引号）；码点书写用 \' + 十六进制标量。
CHAR: '\'' ~[\r\n];
CHAR_CODE: '\\' '\'' [0-9A-Fa-f]+;

// 进制数字字面量：b'1010 / o'644 / h'e03（可选类型后缀 h'FF_i64）。
RADIX_INT: [boh] '\'' [0-9a-zA-Z]+ ('_' [iuf] DIGIT+)?;

WS: [ \t\r\n]+ -> channel(HIDDEN);
LINE_COMMENT: '//' ~[\r\n]* -> channel(HIDDEN);
BLOCK_COMMENT: '/*' .*? '*/' -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment LETTER: [a-zA-Z];
