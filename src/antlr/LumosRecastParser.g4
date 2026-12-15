parser grammar LumosRecastParser;

options { tokenVocab = LumosRecastLexer; }

@header { package lumos.recast; }

program
    : (rule | rewriteRule | SEMI)* EOF
    ;

rule
    : pattern (ARROW action)? (WHERE whereBlock)?
    ;

pattern
    : nodeType NAME?
    | TYPE NAME?
    | STRING
    | nodeType
    ;

nodeType
    : NAME
    ;

action
    : code
    | RENAME NAME
    | INSERT AT NAME TEXT code
    ;

code
    : STRING
    | NAME
    | DELETE
    ;

whereBlock
    : LBRACE whereItem* RBRACE
    ;

whereItem
    : FILE COLON STRING
    | KIND COLON NAME
    | TYPE COLON typeRef
    | VISIBILITY COLON NAME
    | HANDLED
    | NOT HANDLED
    | expr
    ;

typeRef
    : STRING
    | NAME
    ;

expr
    : NAME EQ STRING
    | NAME NEQ STRING
    ;

rewriteRule
    : REWRITE NAME TO NAME LBRACE rewriteBody RBRACE
    ;

rewriteBody
    : (matchClause | replaceClause | whereBlock | preserveClause | verifyClause | costClause | SEMI)*
    ;

matchClause
    : MATCH pattern
    ;

replaceClause
    : REPLACE pattern
    ;

preserveClause
    : PRESERVE NAME
    ;

verifyClause
    : VERIFY NAME
    ;

costClause
    : COST STRING
    ;
