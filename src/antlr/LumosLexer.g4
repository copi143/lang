// 词法文法:关键字/符号/字面量/换行与括号深度跟踪。
// 语义说明随规则就地注释;语法整体见 LumosParser.g4(单一事实源,
// 语义与实现状态见 docs/language-design.md)。
lexer grammar LumosLexer;

@header { package lumos.parse; }

@members {
    /** 括号深度:() 与 [] 内的换行不产生 NL token(表达式可任意换行);
     *  {} 不计入——词法无法区分 block 与 struct 字面量的花括号。 */
    private int bracketDepth = 0;
}

// ---- 关键字(类型位置的名字 bool/string/char 等是软关键字,由 NAME 承载) ----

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

// ---- 标点与运算符(多字符在前,同名不再依赖次序;最长匹配由 ANTLR 保证) ----

DCOLON: '::';
MATCHARROW: '=>';
EQ: '==';
NE: '!=';
LE: '<=';
GE: '>=';
DOTDOT: '..';

COLON: ':';
ASSIGN: '=';
LT: '<';
GT: '>';
COMMA: ',';
LBRACE: '{';
RBRACE: '}';
DOT: '.';
STAR: '*';
PIPE: '|';
CARET: '^';
AMP: '&';
PLUS: '+';
MINUS: '-';
SLASH: '/';
TILDE: '~';
SEMI: ';';

// 括号对:() 与 [] 维护深度(括号内换行隐藏),#[ 同为开括号家族,#{ 不计。
LPAREN: '(' { bracketDepth++; };
RPAREN: ')' { if (bracketDepth > 0) bracketDepth--; };
LSHARPBRACK: '#[' { bracketDepth++; };
LSHARPLBRACE: '#{';
LBRACK: '[' { bracketDepth++; };
RBRACK: ']' { if (bracketDepth > 0) bracketDepth--; };

// ---- 标识符与字面量 ----

NAME: (LETTER | '_') (LETTER | DIGIT | '_')*;

// 后缀形态统一放行 _i/_u/_f 三族:错配后缀(123_f32、1.5_i32)由 Check 点名
// ("整型/浮点字面量后缀第一版支持 …"),而不是撕成 字面量+NAME 的意外语法错误
// (与 parseRadix 的"词法圈定形态,进制位点名校验"同一哲学)。
INT: DIGIT+ ('_' [iuf] DIGIT+)?;
FLOAT: DIGIT+ '.' DIGIT+ ('_' [iuf] DIGIT+)?;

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

// ---- 换行 / 空白 / 注释 ----

// 换行:深度 0 时是语句分隔 token,括号内隐藏(表达式任意换行)。
NL: [\r\n]+ { if (bracketDepth > 0) skip(); };
WS: [ \t]+ -> channel(HIDDEN);
LINE_COMMENT: '//' ~[\r\n]* -> channel(HIDDEN);
BLOCK_COMMENT: '/*' .*? '*/' -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment LETTER: [a-zA-Z];
