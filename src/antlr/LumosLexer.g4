// 词法文法:关键字/符号/字面量/换行与括号深度跟踪。 语义说明随规则就地注释;语法整体见 LumosParser.g4(单一事实源, 语义与实现状态见
// docs/language-design.md)。
lexer grammar LumosLexer;

@header { package lumos.parse; }

@members {
    /** 括号深度:() 与 [] 内的换行不产生 NL token(表达式可任意换行)。
     *  深度按最内层花括号重新计数:进入 `{` / `#{` 时把外层深度压栈并清零,遇到配对的
     *  `}` 恢复——花括号内(即使花括号嵌在调用实参表里)的换行重新有效:块/lambda 体靠
     *  换行分隔语句;struct/Map 字面量的字段之间靠逗号,多出的 NL 文法照收。 */
    private int bracketDepth = 0;
    private final java.util.ArrayDeque<Integer> savedBracketDepth = new java.util.ArrayDeque<>();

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

// ---- 关键字 ----

// 可见性，默认为 protected，目前未完整实现
PUB: 'pub';
PRV: 'prv';

// 函数
DEF: 'def'; // 纯函数 + 允许编译期执行
FUN: 'fun'; // 纯函数
ACT: 'act'; // 副作用函数

// 绑定
VAL: 'val'; // 不可变绑定
VAR: 'var'; // 可变绑定

USE: 'use'; // 别名 / 导入

FFI: 'ffi'; // 外部变量与函数

CONTRACT: 'contract'; // 契约 / trait / 接口

MUT: 'mut'; // 可变包装

IDENTITY: 'identity'; // 身份类型 / identity struct
STRUCT: 'struct'; // 结构
VARIANT: 'variant'; // 变体 / tagged union
ENUM: 'enum'; // 枚举 / 静态表
MARK: 'mark'; // 带身份空单例，目前编译期擦除
IMPL: 'impl'; // 实现块

// 块终结符，具名函数作为硬边界，其余边界均可穿过
RETURN: 'return'; // 退出具名函数
LEAVE: 'leave'; // 退出匿名函数
BREAK: 'break'; // 终止整个迭代
CONTINUE: 'continue'; // 进入下一次迭代
FAIL: 'fail'; // 失败

// 块声明符
IF: 'if';
ELSE: 'else';
MATCH: 'match';
FOR: 'for';
WHILE: 'while';

AND: 'and'; // 保留字
OR: 'or'; // 错误类型与错误处理

IN: 'in';
WITH: 'with';
PIN: 'pin';

// 类型转换
AS: 'as';
ASQ: 'as?';
TO: 'to';
TOQ: 'to?';
BITCAST: 'bitcast';

AT: '@'; // 注解与标签

// ---- 标点与运算符(多字符在前,同名不再依赖次序;最长匹配由 ANTLR 保证) ----

// 根标记，用于限定路径，不写则按照作用域向上查找直到文件根
PP: '%%'; // 内建
CC: '::'; // 全局

// 契约依赖方向
SUPSET: ':>';
SUBSET: '<:';

ARROW: '->';
LARROW: '-->';
DARROW: '->>';
MATCHARROW: '=>';
LFATARROW: '==>';
DFATARROW: '=>>';

// 逻辑运算符
ANDAND: '&&';
OROR: '||';

// 算术/二进制运算符，所有运算必须纯

// 比较运算符
EQ: '==';
NE: '!=';
LE: '<=';
GE: '>=';
LT: '<';
GT: '>';

// 按位运算
PIPE: '|'; // 或
AMP: '&'; // 与
CARET: '^'; // 异或
EXCL: '!'; // 取反

// 移位运算
SHL: '<<';
SHR: '>>';
ROL: '<<~';
ROR: '~>>';

// 算术运算
PLUS: '+';
MINUS: '-';
STAR: '*';
SLASH: '/';
PERCENT: '%';

COLON: ':'; // 类型位标记 / 泛型约束 (name: Type)
ASSIGN: '=';
COMMA: ',';

TILDE: '~'; // 保留

SEMI: ';'; // 语句分隔符

DOT: '.';
DOTDOT: '..';
ELLIPSIS: '...';

// 括号对:() 与 [] 维护深度(括号内换行隐藏);#[ 同为开括号家族,#{ 是花括号边界。
LPAREN: '(' { bracketDepth++; };
LSHARPLPAREN: '#(' { bracketDepth++; };
RPAREN: ')' { if (bracketDepth > 0) bracketDepth--; };

LBRACK: '[' { bracketDepth++; };
LSHARPBRACK: '#[' { bracketDepth++; };
RBRACK: ']' { if (bracketDepth > 0) bracketDepth--; };

// 花括号边界:括号深度按最内层花括号重新计数(见 savedBracketDepth)。
LBRACE: '{' { savedBracketDepth.addLast(bracketDepth); bracketDepth = 0; };
LSHARPLBRACE: '#{' { savedBracketDepth.addLast(bracketDepth); bracketDepth = 0; };
RBRACE: '}' { bracketDepth = savedBracketDepth.isEmpty() ? bracketDepth : savedBracketDepth.removeLast(); };

// ---- 标识符与字面量 ----

NAME: (LETTER | '_') (LETTER | DIGIT | '_')*;

// 引号名字:$"..." 的内容即名字本身——任意字符(Unicode/空格/运算符/关键字文本), 转义仅 \" 与 \\;换行不可书写(断行即未闭合错误)。保留边界:$ . NUL
// (内部修饰名分隔符/限定路径分隔符/C 字符串边界,见 QuotedNameCheck),内容含之由解析层点名。 展开开关开启时(编译路径)此处直接改写成 NAME:下游一切位置等价。
QNAME:
	'$"' (~["\\\r\n] | '\\' .)* '"' {
        if (unfoldQuotedNames) {
            setType(NAME);
            setText(unfoldQuotedName(getText()));
        }
    };

// 数字字面量:单规则吃满最长匹配——位串中的点可重复或位于末尾,畸形形态由解析层整词点名;但点号后紧跟另一个点号时停止,
// 不吞范围运算符 ..(1..5 / h'1..h'5 仍分成 NUM DOTDOT NUM)。进制前缀(b'/o'/h' 小写正式,大写整词识别后由解析层点名)、分隔符 _、
// 后缀定界 '(123'i32 / 456'f32 无点浮点 / h'def'f32);指数 p/n(1.5p3/1.5n3) 也全在位串内——字面量内没有任何符号特判,+/- 恒为运算符;
// f' 是浮点位形态(位模式直译,宽度由位数决定,见 NumberLiterals)。' 在位串内,故 123'i32'a 也是一个 token(双后缀由解析层点名),词法永不撕裂。
NUM: ([0-9] | [bBfFoOhH] '\'') ([0-9A-Za-z_'] | '.' {_input.LA(1) != '.'}?)*;

STRING: '"' (~["\\\r\n] | '\\' .)* '"';
// 字符字面量：撇号前缀 + 一个码点（'A / '字 / ''），不设闭合引号。 换行排除在外：断行错误应报错，而不是静默吞成 LF 字符值（书写请用 \'0a）。
CHAR: '\'' ~[\r\n];

// 码点书写：\' 十六进制标量（\'00 / \'1b / \'1F600），贪婪吃连续 hex 位。 与 CHAR 前缀分立（' 与 \），扫描时一眼分流；与数字字面量的后缀体系同属
// "前缀声明解释方式" 家族。
CHAR_CODE: '\\' '\'' [0-9A-Fa-f]+;

// ---- 换行 / 空白 / 注释 ----

// 换行:括号深度为 0 时是语句分隔 token;() 与 [] 内隐藏(表达式任意换行)。
// 深度按最内层花括号计数(见 LBRACE):花括号内的换行一律有效,花括号嵌在括号里也一样。
NL: [\r\n]+ { if (bracketDepth > 0) skip(); };
WS: [ \t]+ -> channel(HIDDEN);
LINE_COMMENT: '//' ~[\r\n]* -> channel(HIDDEN);
BLOCK_COMMENT: '/*' .*? '*/' -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment LETTER: [a-zA-Z];