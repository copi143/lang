lexer grammar LumosRecastCoreLexer;

@header { package lumos.recast.core; }

EQUIV: 'equiv';
MATCH: 'match';
WHERE: 'where';
REPLACE: 'replace';
PROOF: 'proof';
AND: 'and';

LBRACE: '{';
RBRACE: '}';
LPAREN: '(';
RPAREN: ')';
COMMA: ',';

META
    : '?' NAME
    ;

INT
    : DIGIT+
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

COMMENT
    : '#' ~[\r\n]* -> skip
    ;

WS
    : [ \t\r\n]+ -> skip
    ;
