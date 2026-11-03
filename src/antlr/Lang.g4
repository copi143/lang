grammar Lang;

@header { package lang.parse; }

/*
 * 第一版编译器实现子集：fun/act、val/var/mut、struct/variant、if/for、T or E。
 * 完整语义见仓库根目录 example.g4。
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

defDecl
    : DEF NAME ':' type '=' expr
    | DEF NAME genericParams? paramList (ARROW type)? block
    ;

funDecl: FUN NAME genericParams? paramList? (ARROW type)? block;
actDecl: ACT NAME genericParams? paramList? (ARROW type)? block;

genericParams: '<' NAME (',' NAME)* '>';

paramList: '(' (param (',' param)*)? ')';

param
    : VAR NAME ':' type
    | MUT NAME ':' type
    | NAME ':' type
    ;

structDecl: STRUCT NAME genericParams? '{' field* '}';
field: NAME ':' type;

// tagged union；源码关键字为 variant（原 enum），数据表形式的 enum 见 docs/enum-table.md。
variantTypeDecl: (VARIANT | ENUM) NAME genericParams? '{' (variant (',' variant)* ','?)? '}';
variant: NAME ('(' type ')')?;

// 数据表 enum：静态关联数据表，行即 variant；见 docs/enum-table.md。
enumTableDecl: ENUM NAME '{' tableHeader (',' tableRow)* ','? '}';
tableHeader: '[' nameHeaderCol (',' tableCol)* ']';
nameHeaderCol: NAME ':' ENUM;
tableCol: NAME ':' tableColType tableAttr*;
tableColType: INT_TYPE | UINT_TYPE | FLOAT_TYPE | BOOL | STR | CH;
// 标注用 NAME 承载（unique / repeatable / index），避免它们成为全局关键字；取值在构建器校验。
tableAttr: NAME;
tableRow: '[' NAME (',' expr)* ']';

type: typePrimary (OR typePrimary)?;

typePrimary
    : ADDR '<' type '>'
    | '[' ']' type
    | '[' arraySize ']' type
    | '[' type ']'
    | funType
    | actType
    | INT_TYPE
    | UINT_TYPE
    | FLOAT_TYPE
    | BOOL
    | STR
    | CH
    | NAME ('<' type (',' type)* '>')?
    | '(' type ')'
    ;

funType: FUN funParamList (ARROW type)?;
actType: ACT funParamList (ARROW type)?;

funParamList: '(' (funParam (',' funParam)*)? ')';
funParam: type;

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
    | leaveStmt
    | breakStmt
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
    | lvalue '[' expr ']'
    | '*' unaryExpr
    ;

withStmt
    : WITH PIN NAME block
    | WITH NAME '=' PIN expr block
    ;

ifStmt: IF expr block (ELSE ifStmt | ELSE block)?;
ifExpr: IF expr block (ELSE ifExpr | ELSE block)?;
forStmt: FOR NAME IN expr ('..' expr)? block;
whileStmt: WHILE expr block;
returnStmt: RETURN expr?;
leaveStmt: LEAVE expr?;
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
    : WRAP postfixExpr
    | '&' unaryExpr
    | '-' unaryExpr
    | '*' unaryExpr
    | postfixExpr
    ;

postfixExpr: primary postfixOp*;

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
    | FAIL ({$FAIL.line == _input.LT(1).getLine()}? expr)?
    | '(' expr ')'
    | '(' ')'
    | lambdaExpr
    | block
    ;

lambdaExpr: '{' lambdaParams? ARROW lambdaBody '}'
    ;

lambdaParams: lambdaParam (',' lambdaParam)*;
lambdaParam: NAME ':' type;

lambdaBody: stmt* expr?;

fieldInit: NAME ':' expr;
resultConstruct: NAME '::' NAME argList;
argList: '(' (expr (',' expr)*)? ')';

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
LEAVE: 'leave';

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

WS: [ \t\r\n]+ -> channel(HIDDEN);
LINE_COMMENT: '//' ~[\r\n]* -> channel(HIDDEN);
BLOCK_COMMENT: '/*' .*? '*/' -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment LETTER: [a-zA-Z];
