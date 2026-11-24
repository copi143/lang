// 词法文法:关键字/符号/字面量/换行与括号深度跟踪。
// 语义说明随规则就地注释;语法整体见 LumosParser.g4(单一事实源,
// 语义与实现状态见 docs/language-design.md)。
lexer grammar LumosLexer;

@header { package lumos.parse; }

@members {
    /** 括号深度:() 与 [] 内的换行不产生 NL token(表达式可任意换行);
     *  {} 不计入——词法无法区分 block 与 struct 字面量的花括号。 */
    private int bracketDepth = 0;

    /** 引号名字展开开关:true(默认,编译路径)时 $"..." 直接改写为 NAME
     *  (文本为解引内容),语法/构建层零改动,$"bool" 与 bool 因此是同一个名字;
     *  false(LSP 高亮路径)保留 QNAME 原貌——着色长度需要原始文本。 */
    public boolean unfoldQuotedNames = true;

    /** $"..." → 内容解引:仅 \" 与 \\ 是转义,其余反斜杠序列原样保留。
     *  与 Kotlin 侧 lumos.shared.QuotedNames.unfold 保持同一规则(两处都是唯一事实源的
     *  双语文 mirror——ANTLR action 只能是 Java)。 */
    private static String unfoldQuotedName(String raw) {
        String body = raw.substring(2, raw.length() - 1);
        if (body.indexOf('\\') < 0) return body;
        StringBuilder sb = new StringBuilder(body.length());
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (c == '\\' && i + 1 < body.length()) {
                char n = body.charAt(i + 1);
                if (n == '"' || n == '\\') { sb.append(n); i++; continue; }
            }
            sb.append(c);
        }
        return sb.toString();
    }
}

// ---- 关键字(类型位置的名字 bool/string/char 等是软关键字,由 NAME 承载) ----

USE: 'use';
DEF: 'def';
FUN: 'fun';
FFI: 'ffi';
CONTRACT: 'contract';
PUB: 'pub';
ACT: 'act';

VAL: 'val';
VAR: 'var';
MUT: 'mut';
IDENTITY: 'identity';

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

ESC: 'esc';
OWN: 'own';
END: 'end';
BORROW: 'borrow';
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
// 契约依赖方向:A :> B(A 是 B 的超集)/ A <: B(子集)。最长匹配优先于 : 与 <。
SUPSET: ':>';
SUBSET: '<:';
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
PLUSEQ: '+=';
MINUSEQ: '-=';
STAREQ: '*=';
SLASHEQ: '/=';
PERCENTEQ: '%=';
SHLEQ: '<<=';
SHREQ: '>>=';
AMPEQ: '&=';
PIPEEQ: '|=';
CARETEQ: '^=';
PIPE: '|';
CARET: '^';
AMP: '&';
PLUS: '+';
MINUS: '-';
SLASH: '/';
TILDE: '~';
EXCL: '!';
// 内建根标记(%%types.num.i32)。紧邻的两个 % 贪婪成 PP;a % % b(带空格)仍是两个取模。
PP: '%%';
PERCENT: '%';
SEMI: ';';

// 括号对:() 与 [] 维护深度(括号内换行隐藏),#[ 同为开括号家族,#{ 不计。
LPAREN: '(' { bracketDepth++; };
RPAREN: ')' { if (bracketDepth > 0) bracketDepth--; };
ELLIPSIS: '...';
LSHARPBRACK: '#[' { bracketDepth++; };
LSHARPLBRACE: '#{';
LBRACK: '[' { bracketDepth++; };
RBRACK: ']' { if (bracketDepth > 0) bracketDepth--; };

// ---- 标识符与字面量 ----

NAME: (LETTER | '_') (LETTER | DIGIT | '_')*;

// 引号名字:$"..." 的内容即名字本身——任意字符(Unicode/空格/运算符/关键字文本),
// 转义仅 \" 与 \\;换行不可书写(断行即未闭合错误)。保留边界:$ . NUL
// (内部修饰名分隔符/限定路径分隔符/C 字符串边界,见 QuotedNameCheck),内容含之由解析层点名。
// 展开开关开启时(编译路径)此处直接改写成 NAME:下游一切位置等价。
QNAME: '$"' (~["\\\r\n] | '\\' .)* '"' {
    if (unfoldQuotedNames) {
        setType(NAME);
        setText(unfoldQuotedName(getText()));
    }
};

// 数字字面量:单规则吃满最长匹配——十进制(可带一个点,点后必须是数字)、
// 进制前缀(b'/o'/h' 小写正式,大写整词识别后由解析层点名)、分隔符 _、
// 后缀定界 '(123'i32 / 456'f32 无点浮点 / h'def'f32);指数 p/n(1.5p3/1.5n3)
// 也全在位串内——字面量内没有任何符号特判,+/- 恒为运算符;f' 是浮点位形态
// (位模式直译,宽度由位数决定,见 NumberLiterals)。' 在位串内,故
// 123'i32'a 也是一个 token(双后缀由解析层点名),词法永不撕裂。
NUM: [0-9] [0-9A-Za-z_']* ('.' [0-9] [0-9A-Za-z_']*)?
    | [bBfFoOhH] '\'' [0-9A-Za-z_']*
    ;

STRING: '"' (~["\\\r\n] | '\\' .)* '"';
// 字符字面量：撇号前缀 + 一个码点（'A / '字 / ''），不设闭合引号。
// 换行排除在外：断行错误应报错，而不是静默吞成 LF 字符值（书写请用 \'0a）。
CHAR: '\'' ~[\r\n];

// 码点书写：\' 十六进制标量（\'00 / \'1b / \'1F600），贪婪吃连续 hex 位。
// 与 CHAR 前缀分立（' 与 \），扫描时一眼分流；与数字字面量的后缀体系同属
// "前缀声明解释方式" 家族。
CHAR_CODE: '\\' '\'' [0-9A-Fa-f]+;


// ---- 换行 / 空白 / 注释 ----

// 换行:深度 0 时是语句分隔 token,括号内隐藏(表达式任意换行)。
NL: [\r\n]+ { if (bracketDepth > 0) skip(); };
WS: [ \t]+ -> channel(HIDDEN);
LINE_COMMENT: '//' ~[\r\n]* -> channel(HIDDEN);
BLOCK_COMMENT: '/*' .*? '*/' -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment LETTER: [a-zA-Z];
