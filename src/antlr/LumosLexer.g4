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

    /** MSTRING 的扫描不经过 ATN 的逐字符备选:开始三引号之后的全部文本都属于同一个 token,
     *  因而内部换行绝不产生 NL。只有「物理行开头至此全是空格/tab」处的三引号才闭合;
     *  内容行通常先写 |,所以正文与注释里的行内三引号自然不会误闭合。 */
    private void consumeMultiStringChar() {
        int c = _input.LA(1);
        // LexerATNSimulator 只把 LF 计为换行;给裸 CR 补上同样的位置维护(CRLF 仍由 LF 计数)。
        boolean bareCr = c == '\r' && _input.LA(2) != '\n';
        getInterpreter().consume(_input);
        if (bareCr) {
            setLine(getLine() + 1);
            setCharPositionInLine(0);
        }
    }

    private void consumeMultiStringNewline() {
        if (_input.LA(1) == '\r') {
            consumeMultiStringChar();
            if (_input.LA(1) == '\n') consumeMultiStringChar();
        } else if (_input.LA(1) == '\n') {
            consumeMultiStringChar();
        }
    }

    private void scanMultiString() {
        // 头部(空,或一个空格 + 注释标记)的合法性由 Kotlin 侧统一解码器诊断;
        // 这里只越过首个换行,以便残缺输入也能一直恢复出一个字面量 token。
        int c = _input.LA(1);
        while (c != org.antlr.v4.runtime.Token.EOF && c != '\r' && c != '\n') {
            consumeMultiStringChar();
            c = _input.LA(1);
        }
        if (c == org.antlr.v4.runtime.Token.EOF) return;
        consumeMultiStringNewline();

        boolean onlyIndentBefore = true;
        while ((c = _input.LA(1)) != org.antlr.v4.runtime.Token.EOF) {
            if (onlyIndentBefore && (c == ' ' || c == '\t')) {
                consumeMultiStringChar();
                continue;
            }
            if (onlyIndentBefore && c == '"' && _input.LA(2) == '"' && _input.LA(3) == '"') {
                consumeMultiStringChar();
                consumeMultiStringChar();
                consumeMultiStringChar();
                return;
            }
            if (c == '\r' || c == '\n') {
                consumeMultiStringNewline();
                onlyIndentBefore = true;
            } else {
                onlyIndentBefore = false;
                consumeMultiStringChar();
            }
        }
    }

    /** DSL 词的扫描(规则 DSTRING 的动作,进入时「名字```」已经匹配):先把开头行余下的反引号并入
     *  定界符(N = 反引号个数),越过开头行;之后逐行找闭合——只有「物理行开头至此全是空格/tab」处的
     *  一段反引号(个数不少于 N)才闭合,其后立即恢复普通词法(可以直接接表达式);反引号不足的行
     *  只是正文。开头行的合法性由 Kotlin 侧解码器(DslWords)诊断,这里只负责越过,以便残缺输入
     *  也能一直恢复出一个字面量 token。 */
    private void scanDslWord() {
        int fences = 3;
        while (_input.LA(1) == '`') {
            consumeMultiStringChar();
            fences++;
        }
        int c = _input.LA(1);
        while (c != org.antlr.v4.runtime.Token.EOF && c != '\r' && c != '\n') {
            consumeMultiStringChar();
            c = _input.LA(1);
        }
        if (c == org.antlr.v4.runtime.Token.EOF) return;
        consumeMultiStringNewline();
        while (true) {
            // 行首空白后的反引号段:不少于 N 个即闭合,其余交回普通词法。
            c = _input.LA(1);
            while (c == ' ' || c == '\t') {
                consumeMultiStringChar();
                c = _input.LA(1);
            }
            if (c == '`') {
                int run = 0;
                while (_input.LA(1) == '`') {
                    consumeMultiStringChar();
                    run++;
                }
                if (run >= fences) return;
            }
            // 这一行是正文:越过余下部分与行尾换行。
            c = _input.LA(1);
            while (c != org.antlr.v4.runtime.Token.EOF && c != '\r' && c != '\n') {
                consumeMultiStringChar();
                c = _input.LA(1);
            }
            if (c == org.antlr.v4.runtime.Token.EOF) return;
            consumeMultiStringNewline();
        }
    }

    /** 单行 DSL 词的扫描(规则 DSTRING 第二个备选的动作,进入时「名字`」已经匹配):到同一行的下一个
     *  反引号为止是正文,遇到即闭合;先遇到行尾或 EOF 则保持未闭合——不吞换行,下一行的代码照常,
     *  由 Kotlin 侧解码器点名。两个反引号相邻时第二个立即闭合(空正文),是否合法同样由解码器裁决。 */
    private void scanDslWordLine() {
        int c = _input.LA(1);
        while (c != org.antlr.v4.runtime.Token.EOF && c != '\r' && c != '\n') {
            consumeMultiStringChar();
            if (c == '`') return;
            c = _input.LA(1);
        }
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
OPAQUE: 'opaque'; // 不透明外部类型（值是外来句柄）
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
INVARIANT: 'invariant';
ASSERT: 'assert';

AND: 'and'; // 保留字
OR: 'or'; // 错误类型与错误处理

IN: 'in';
WITH: 'with';
PIN: 'pin';

BY: 'by'; // 保留字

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

// 向右箭头
ARROW: '->';
LARROW: '-->';
DARROW: '->>';
FATARROW: '=>';
LFATARROW: '==>';
DFATARROW: '=>>';

ARROWL: '<-';
LARROWL: '<--';
DARROWL: '<<-';

SPACESHIP: '<=>'; // 比较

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

SELECT: '~>';
LT_TILDE: '<~'; // 保留

// 算术运算
PLUS: '+';
MINUS: '-';
STAR: '*';
SLASH: '/';
PERCENT: '%';

COLON: ':'; // 类型位标记 / 泛型约束 (name: Type)
ASSIGN: '='; // 赋值 / 绑定
COMMA: ',';

TILDE: '~'; // 保留

SEMI: ';'; // 语句分隔符

DOT: '.';
DOTDOT: '..';
ELLIPSIS: '...';

// 只有代码块内换行有意义

LPAREN: '(' { bracketDepth++; };
LSHARPLPAREN: '#(' { bracketDepth++; };
RPAREN: ')' { if (bracketDepth > 0) bracketDepth--; };

LBRACK: '[' { bracketDepth++; };
LSHARPBRACK: '#[' { bracketDepth++; };
RBRACK: ']' { if (bracketDepth > 0) bracketDepth--; };

LBRACE: '{' { savedBracketDepth.addLast(bracketDepth); bracketDepth = 0; };
LSHARPLBRACE: '#{' { savedBracketDepth.addLast(bracketDepth); bracketDepth = 0; };
RBRACE: '}' { bracketDepth = savedBracketDepth.isEmpty() ? bracketDepth : savedBracketDepth.removeLast(); };

// ---- 标识符与字面量 ----

NAME: NAME_PART;

// DSL 词:名字紧贴反引号,两种形态,闭合之后都立即恢复普通词法(其后可以直接接表达式):
// - 单行:一个反引号,之后到同一行的下一个反引号为止是正文(类似单行字符串,不转义);
// - 多行:N ≥ 3 个反引号(N = 开头反引号的个数),必须是多行——开头行上反引号之后只能有空白与
//   注释;下一行起到「行首空白后一段不少于 N 个反引号」为止全是正文——不转义、无格式要求,反引号
//   不足 N 个的行只是正文(正文需要反引号行时加长开头的反引号,与 Markdown 同理)。
// 两个反引号不是合法形态。取值、开头行合法性、未闭合与闭合规则都在 Kotlin 侧解码器(DslWords);
// 扫描到行尾/EOF 也保留 DSTRING,让解析层给出未闭合诊断,LSP 则能把它当作覆盖光标所在区域的
// 残缺字面量。文法已接入为字面量位的表达式;建树时交给处理器展开,没有处理器的由 Check 点名(见 docs/dsl.md)。
DSTRING
    : NAME_PART '```' { scanDslWord(); }
    | NAME_PART '`' { scanDslWordLine(); }
    ;

// 引号名字:$"..." 可包含 Unicode/空格/运算符/关键字文本;仅 \" 与 \\ 转义,不可换行。
QNAME:
	'$"' (~["\\\r\n] | '\\' .)* '"' {
        if (unfoldQuotedNames) {
            setType(NAME);
            setText(unfoldQuotedName(getText()));
        }
    };

// 数字字面量
// - 123 / 123.456 等常规数字
// - 123'i32 / 456'f32 等后缀标注类型
// - h'1A2B3C / b'1010_1101 等进制前缀
// - 1.5p3 / 1.5n3 等指数形式
NUM: ([0-9] | [bBfFoOhH] '\'') ([0-9A-Za-z_'] | '.' {_input.LA(1) != '.'}?)*;

// 原始字符，不支持换行符
CHAR: '\'' ~[\r\n];
// 字符码点 \'00 / \'1b / \'1F600 等十六进制标量。
CHAR_CODE: '\\' '\'' [0-9A-Fa-f]+;

// 多行原始字符串:""" 后必须换行,或写一个空格/tab + 注释标记再换行。正文不转义;
// 每行的 margin、注释与换行归一化由 MultiLineStrings 解码。扫描到 EOF 也保留 MSTRING,
// 让解析层给出未闭合诊断,LSP 则能把它当作覆盖光标所在区域的残缺字面量。
MSTRING: '"""' { scanMultiString(); };

STRING: '"' (~["\\\r\n] | '\\' .)* '"';

// ---- 换行 / 空白 / 注释 ----

// 换行:括号深度为 0 时保留,否则跳过。
NL: [\r\n]+ { if (bracketDepth > 0) skip(); };
WS: [ \t]+ -> channel(HIDDEN);
LINE_COMMENT: '//' ~[\r\n]* -> channel(HIDDEN);
BLOCK_COMMENT: '/*' .*? '*/' -> channel(HIDDEN);

fragment DIGIT: [0-9];
fragment LETTER: [a-zA-Z];
// 名字的字符形状:NAME 与 DSL 词(DSTRING)共用。
fragment NAME_START: LETTER | '_';
fragment NAME_PART: NAME_START (LETTER | DIGIT | '_')*;