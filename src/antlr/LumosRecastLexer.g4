lexer grammar LumosRecastLexer;

@header { package lumos.recast; }

REWRITE: 'rewrite';
MATCH: 'match';
REPLACE: 'replace';
WHERE: 'where';
AND: 'and';
OR: 'or';
NOT: 'not';
WITH: 'with';
PRESERVE: 'preserve';
VERIFY: 'verify';
COST: 'cost';
SEMANTIC: 'semantic';
FILE: 'file';
KIND: 'kind';
TYPE: 'type';
VISIBILITY: 'visibility';
HANDLED: 'handled';
DELETE: 'delete';
INSERT: 'insert';
AT: 'at';
TEXT: 'text';
RENAME: 'rename';
TO: 'to';

ARROW: '->';
COLON: ':';
DOT: '.';
COMMA: ',';
LBRACE: '{';
RBRACE: '}';
LPAREN: '(';
RPAREN: ')';
PLUS: '+';
MINUS: '-';
STAR: '*';
SLASH: '/';
EQ: '==';
NEQ: '!=';
LT: '<';
GT: '>';
LE: '<=';
GE: '>=';
ASSIGN: '=';
SEMI: ';';

STRING
    : '"' ( ~["\\] | '\\' . )* '"'
    ;

NAME
    : LETTER (LETTER | DIGIT | '_' | '$')*
    ;

fragment LETTER
    : [a-zA-Z]
    ;

fragment DIGIT
    : [0-9]
    ;

INT
    : DIGIT+
    ;

COMMENT
    : '#' ~[\r\n]* -> skip
    ;

WS
    : [ \t\r\n]+ -> skip
    ;
