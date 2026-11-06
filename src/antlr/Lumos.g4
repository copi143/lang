grammar Lumos;

@header { package lumos.parse; }

@lexer::members {
    /** 括号深度:() 与 [] 内的换行不产生 NL token(表达式可任意换行);
     *  {} 不计入——词法无法区分 block 与 struct 字面量的花括号。 */
    private int bracketDepth = 0;
}

/*
 * 第一版编译器实现子集：fun/act、val/var/mut、struct/variant、表 enum、数组、
 * lambda 与函数值、if/for/while/match、leave、T or E、宽整数(i8..i128/u8..u128/f32/f64)。
 * 语言语义与实现状态见 docs/language-design.md(本文件即当前语法的单一事实源)。
 */

program: (decl | nl)* EOF;

decl
    : useDecl
    | defDecl
    | constDecl
    | funDecl
    | actDecl
    | structDecl
    | variantTypeDecl
    | enumTableDecl
    | markDecl
    ;

useDecl: USE STRING;

markDecl: MARK NAME;

defDecl
    : DEF NAME genericParams? paramList (ARROW type)? block
    ;

// 顶层 val 是编译期常量(与函数内 val 的运行时绑定不同;顶层 var/mut 不支持)。
constDecl: VAL NAME (':' type)? '=' expr;

// 声明修饰:`@inline fun foo(...)`。注解名用 NAME 承载,避免成为全局关键字。
annotation: AT NAME;
funDecl: annotation* FUN NAME genericParams? paramList? (ARROW type)? block;
actDecl: annotation* ACT NAME genericParams? paramList? (ARROW type)? block;

genericParams: '<' NAME (',' NAME)* '>';

paramList: LPAREN (param (',' param)*)? RPAREN;

param
    : VAR NAME ':' type
    | MUT NAME ':' type
    | NAME ':' type
    ;

structDecl: STRUCT NAME genericParams? '{' (field | nl)* '}';
field: NAME ':' type;

// tagged union；源码关键字为 variant（原 enum），数据表形式的 enum 见 docs/enum-table.md。
// 尾逗号的取舍由布局规则裁决(单行禁/多行必,见 LayoutCheck)。
variantTypeDecl: VARIANT NAME genericParams? '{' (variant | ',' | nl)* '}';
variant: NAME (LPAREN type RPAREN)?;

// 数据表 enum：静态关联数据表，行即 variant；见 docs/enum-table.md。
// 尾逗号的取舍由布局规则裁决(单行禁/多行必,见 LayoutCheck)。
enumTableDecl: ENUM NAME '{' (tableHeader | tableRow | ',' | nl)* '}';
tableHeader: LBRACK nameHeaderCol (',' tableCol)* ','? RBRACK;
nameHeaderCol: NAME ':' ENUM;
tableCol: NAME ':' tableColType tableAttr*;
tableColType: NAME;
// 标注用 NAME 承载（unique / repeatable / index），避免它们成为全局关键字；取值在构建器校验。
tableAttr: NAME;
tableRow: LBRACK NAME (',' expr)* RBRACK;

type: typePrimary (OR typePrimary)?;

typePrimary
    : ADDR '<' type '>'
    | LBRACK RBRACK type
    | LBRACK arraySize RBRACK type
    | LBRACK type RBRACK
    | funType
    | actType
    | NAME ('<' type (',' type)* '>')?
    | LPAREN type RPAREN
    ;

funType: FUN funParamList (ARROW type)?;
actType: ACT funParamList (ARROW type)?;

funParamList: LPAREN (funParam (',' funParam)*)? RPAREN;
funParam: type;

arraySize: INT | NAME;

// ';' 只作语句分隔符;是否"有效"(后面还有语句)由 LayoutCheck 裁决并点名,
// 文法放开是为了让错误恢复与报错定位不受损。
block: '{' (stmt | ';' | nl)* '}';

stmt
    : bindStmt
    | assignStmt
    | withStmt
    | ifStmt
    | forStmt
    | whileStmt
    | returnStmt
    | leaveStmt
    | breakStmt
    | continueStmt
    | expr
    ;

bindStmt
    : VAL NAME (':' type)? '=' expr
    | VAR NAME (':' type)? '=' expr
    | MUT NAME (':' type)? '=' expr
    ;

assignStmt: lvalue '=' expr;

lvalue
    : NAME
    | lvalue '.' NAME
    | lvalue LBRACK expr RBRACK
    | '*' unaryExpr
    ;

withStmt
    : WITH PIN NAME block
    | WITH NAME '=' PIN expr block
    ;

ifStmt: IF expr block (ELSE ifStmt | ELSE block)?;
ifExpr: IF expr block (ELSE ifExpr | ELSE block)?;
// 循环标签:`name@for` / `name@while`,配合 `break@name` / `continue@name` 跳转。
label: NAME AT;
forStmt: label? FOR NAME IN expr ('..' expr)? block;
whileStmt: label? WHILE expr block;
// return@name 指定具名函数(名字即标签)；leave@name 指定外层 lambda 标签。
returnStmt: RETURN (AT NAME)? expr?;
leaveStmt: LEAVE (AT NAME)? expr?;
breakStmt: BREAK (AT NAME)?;
continueStmt: CONTINUE (AT NAME)?;

matchExpr: MATCH expr '{' (matchArm | nl)* '}';
matchArm: pattern '=>' expr;
pattern
    : resultPattern
    | INT
    | RADIX_INT
    | NAME (LPAREN pattern RPAREN)?
    ;

resultPattern: NAME '::' NAME LPAREN pattern RPAREN;

// 二元优先级(高到低):* /  →  + -  →  移位  →  关系  →  相等  →  &  →  ^  →  |  →  &&  →  ||  →  or-catch。
// 按位/移位全用符号;<< 与 >> 不设独立 token,写成 '<' '<' / '>' '>' 两个 token——
// 否则 '>>' 会吞掉嵌套泛型 Vec<Vec<i32>> 的闭合尖括号。
expr: catchExpr;
catchExpr: orExpr (OR catchRhs)*;
catchRhs: NAME '=>' expr | expr;
orExpr: andExpr (OROR andExpr)*;
andExpr: bitOrExpr (AND bitOrExpr)*;
bitOrExpr: bitXorExpr ('|' bitXorExpr)*;
bitXorExpr: bitAndExpr ('^' bitAndExpr)*;
bitAndExpr: eqExpr ('&' eqExpr)*;
eqExpr: relExpr (('==' | '!=') relExpr)*;
relExpr: shiftExpr (('<' | '>' | '<=' | '>=') shiftExpr)*;
shiftExpr: addExpr (('<' '<' | '>' '>') addExpr)*;
addExpr: mulExpr (('+' | '-') mulExpr)*;
mulExpr: unaryExpr (('*' | '/') unaryExpr)*;

unaryExpr
    : WRAP postfixExpr
    | '&' unaryExpr
    | '-' unaryExpr
    | '*' unaryExpr
    | '~' unaryExpr
    | postfixExpr
    ;

postfixExpr: primary postfixOp*;

postfixOp
    : '.' NAME
    | LBRACK expr RBRACK
    | argList
    | AS type
    | ASQ type
    | TO type
    | BITCAST type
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
    | NAME ('<' type (',' type)* '>')? LSHARPLBRACE (fieldInit | ',' | nl)* '}'
    | arrayLit
    | NAME
    | matchExpr
    | ifExpr
    | FAIL ({$FAIL.line == _input.LT(1).getLine()}? expr)?
    | LPAREN expr RPAREN
    | LPAREN RPAREN
    | annotation+ label? lambdaExpr
    | label lambdaExpr
    | lambdaExpr
    | block
    ;

lambdaExpr: '{' lambdaParams? ARROW lambdaBody '}'
    ;

lambdaParams: (lambdaParam | ',' | nl)*;
lambdaParam: NAME ':' type;

lambdaBody: (stmt | ';' | nl)* expr? nl*;

fieldInit: NAME ':' expr;
// 数组字面量:#[1, 2, 3] 自动推断;i32#[1, 2, 3] 显式标注元素类型。
arrayLit: NAME? LSHARPBRACK (expr (',' expr)*)? RBRACK;
resultConstruct: NAME '::' NAME argList;
argList: LPAREN (expr (',' expr)*)? RPAREN;

USE: 'use';
DEF: 'def';
FUN: 'fun';
ACT: 'act';

VAL: 'val';
VAR: 'var';
MUT: 'mut';

STRUCT: 'struct';
VARIANT: 'variant';
// 已由 variant 取代；保留以输出迁移诊断。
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
CONTINUE: 'continue';
FAIL: 'fail';
WRAP: 'wrap';
WITH: 'with';
PIN: 'pin';
TRUE: 'true';
FALSE: 'false';
ADDR: 'Addr';
AS: 'as';
ASQ: 'as?';
TO: 'to';
BITCAST: 'bitcast';
LEAVE: 'leave';

AND: '&&';
OROR: '||';
OR: 'or';

ARROW: '->';

// 循环标签标记:`name@for` / `break@name`。仅出现在 label / break / continue 位置。
AT: '@';

NAME: (LETTER | '_') (LETTER | DIGIT | '_')*;

INT: DIGIT+ ('_' [iu] DIGIT+)?;
FLOAT: DIGIT+ '.' DIGIT+ ('_' 'f' DIGIT+)?;

STRING: '"' (~["\\\r\n] | '\\' .)* '"';
// 字符字面量：撇号前缀 + 一个码点（'A / '字 / ''），不设闭合引号。
// 换行排除在外：断行错误应报错，而不是静默吞成 LF 字符值（书写请用 \'0a）。
CHAR: '\'' ~[\r\n];

// 码点书写：\' 十六进制标量（\'00 / \'1b / \'1F600），贪婪吃连续 hex 位。
// 与 CHAR 前缀分立（' 与 \），扫描时一眼分流；与数字字面量的后缀体系同属
// "前缀声明解释方式" 家族。
CHAR_CODE: '\\' '\'' [0-9A-Fa-f]+;

// 进制数字字面量：b'1010 / o'644 / h'e03（可选类型后缀 h'FF_i64）。
// 词法只圈定形态（最长匹配整串归此，b/o/h 紧贴撇号在表达式位置本就非法），
// 按进制的字符集合法性由 NumberLiterals.parseRadix 校验并给出点名诊断。
RADIX_INT: [boh] '\'' [0-9a-zA-Z]+ ('_' [iuf] DIGIT+)?;

// 换行:深度 0 时是语句分隔 token,括号内隐藏(表达式任意换行)。
NL: [\r\n]+ { if (bracketDepth > 0) skip(); };
nl: NL+;

WS: [ \t]+ -> channel(HIDDEN);
SEMI: ';';
LPAREN: '(' { bracketDepth++; };
RPAREN: ')' { if (bracketDepth > 0) bracketDepth--; };
LSHARPBRACK: '#[' { bracketDepth++; };
LSHARPLBRACE: '#{';
LBRACK: '[' { bracketDepth++; };
RBRACK: ']' { if (bracketDepth > 0) bracketDepth--; };
LINE_COMMENT: '//' ~[\r\n]* -> channel(HIDDEN);
BLOCK_COMMENT: '/*' .*? '*/' -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment LETTER: [a-zA-Z];
