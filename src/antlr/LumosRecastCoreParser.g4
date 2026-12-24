parser grammar LumosRecastCoreParser;

options { tokenVocab = LumosRecastCoreLexer; }

@header { package lumos.recast.core; }

program
    : equivRule* EOF
    ;

equivRule
    : EQUIV NAME LBRACE matchClause whereClause replaceClause proofClause RBRACE
    ;

matchClause
    : MATCH expr
    ;

whereClause
    : WHERE guard (AND guard)*
    ;

guard
    : NAME LPAREN META RPAREN
    ;

replaceClause
    : REPLACE expr
    ;

proofClause
    : PROOF NAME
    ;

expr
    : NAME LPAREN expr COMMA expr RPAREN
    | NAME LPAREN expr RPAREN
    | META
    | INT
    ;
