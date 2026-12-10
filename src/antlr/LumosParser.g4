// 语法文法:声明/语句/表达式(二元优先级链见 expr 系注释)。
// 词法(token 定义/换行与括号深度/字面量形态)见 LumosLexer.g4;
// 语义与实现状态见 docs/language-design.md(本文件与词法文件即当前语法的单一事实源)。
parser grammar LumosParser;

options { tokenVocab = LumosLexer; }

@header { package lumos.parse; }

@parser::members {
    /**
     * 头部语境深度:if/while/for/match 的头部表达式(headExpr)内禁用尾随 lambda——
     * 花括号在此绑定到控制结构;freeExpr(括号/实参表/索引/字面量元素等嵌套语境)
     * 恢复完整尾随 lambda 能力("lambda 条件需加括号"的声明式实现)。
     */
    private int headDepth = 0;
    private boolean braceAllowed() { return headDepth == 0; }
}

/*
 * 第一版编译器实现子集：fun/act、val/var/rw、struct/variant、表 enum、数组、
 * lambda 与函数值、if/for/while/match、leave、T or E、宽整数(i8..i128/u8..u128/f32/f64)。
 */

program: (decl | nl)* EOF;

decl
    : useDecl
    | defDecl
    | constDecl
    | funDecl
    | actDecl
    | ffiDecl
    | structDecl
    | ffiStructDecl
    | variantTypeDecl
    | enumTableDecl
    | markDecl
    | contractDecl
    | declBlock
    ;

// 能力域块:`@rawmem { ... }` / `@normal { ... }`——块内全部声明获得该域
// (ffi 声明=通道归类,lumos 函数=能力授予);声明级注解与块取并集。
// v1 块不可嵌套,块内只收函数类声明(构建器点名)。

// use:左别名 = 文件路径(规范形);省略别名 = 文件 stem(- 格式化为 _);
// pub use = 导入并转发(聚合入口文件的写法)。全局根导入(::)期 3。
useDecl: PUB? USE useTarget;
useTarget
    : NAME ASSIGN STRING
    | usePattern ASSIGN STRING
    | STRING
    | NAME ASSIGN DCOLON qualifiedName
    ;

// 通配改名的别名模式:恰一个 *,前缀/后缀/前后缀(My* / *Vec / My*Vec)。
usePattern: NAME? STAR NAME?;

markDecl: PUB? MARK NAME;

// 能力域块:注解 + 声明块;域语义与校验在 Check(见 docs/language-design.md 能力域节)。
declBlock: annotation+ LBRACE (decl | nl)* RBRACE;

defDecl
    : PUB? DEF NAME genericParams? paramList (ARROW annotation* type)? fnBody
    ;

// 顶层 val 是编译期常量(与函数内 val 的运行时绑定不同;顶层 var/mut 不支持)。
// ffi val = 导出常量:实体化为外部符号并强制保留(llvm.used);@section(".seg") 仅改段
// (见 docs/system-programming.md)。
constDecl: PUB? (annotation nl?)* FFI? VAL NAME (COLON type)? ASSIGN expr;

// 声明修饰:`@inline fun foo(...)`。注解名用 NAME 承载,避免成为全局关键字。
// `@env(t: T, ...)` 携带 env 绑定参数(隐式可变参数声明);其余注解带参由 Check 点名。
annotation: AT NAME (LPAREN annotationArg (COMMA annotationArg)* RPAREN)?;
// 注解实参与调用实参同文法:值参(表达式,按序)在前、命名参(name = 表达式)
// 在后。取值在 Check 折常量并按注解的种类核对;@env 的绑定(name: Type)是
// 形参声明不是值,保留独立形态。
annotationArg: envBind | NAME ASSIGN expr | expr;
// 命名参数:`sealed = true`;值是完整表达式(Check 折常量后按种类核对)。
namedArg: NAME ASSIGN expr;
envBind: NAME COLON type;
// 契约:身份集合的命名视图;签名以 Self 接收者(第一参数)标记实现位。
// 依赖双向可写:A :> B(A 为 B 超集)/ A <: B(子集),推理归一为集合包含。
contractDecl: PUB? CONTRACT NAME depClause? LBRACE (contractSig | nl)* RBRACE;
depClause: (SUPSET | SUBSET) qualifiedName (COMMA qualifiedName)*;
contractSig: NAME paramList (ARROW type)?;

// 限定名:实现位(fun A.foo)与依赖位的路径;更长路径预留给命名空间。
qualifiedName: NAME (DOT NAME)*;

// 返回位注解(逃逸标记 @own/@end/@borrow):仅 ffi 签名有意义,Check 点名。
funDecl: PUB? (annotation nl?)* FUN qualifiedName genericParams? paramList? (ARROW annotation* type)? fnBody;
actDecl: PUB? (annotation nl?)* ACT NAME genericParams? paramList? (ARROW annotation* type)? fnBody;
ffiDecl: PUB? (annotation nl?)* FFI (FUN | ACT) qualifiedName genericParams? paramList? (ARROW annotation* type)? fnBody?;

genericParams: LBRACK genericParam (COMMA genericParam)* RBRACK;

// 类型参数约束:T: C / T: C1 + C2(组合 = 需求集并集;| 与 - 是开放项)。
genericParam: NAME (COLON constraint)?;
constraint: qualifiedName (PLUS qualifiedName)*;

// vararg 尾位(仅 ffi 声明合法,Check 层拦截普通 fun/act):
// `...: T` 同型尾参(逐个 expect T);裸 `...` 按 C 默认实参提升白域传递。
paramList: LPAREN (param (COMMA param)*)? (COMMA ELLIPSIS (COLON type)?)? RPAREN;

// 参数注解(逃逸标记 @esc/@own/@borrow):仅 ffi 签名有意义,Check 点名。
// 参数可变性前缀(软关键字):rw=读写副本(成功写回/失败回滚),ro/wo 保留语法位置但 v1 拒绝。
// rw/ro/wo 作为 NAME 普通标识符,仅在参数位置由 AstBuilder 按文本匹配,不设为硬关键字。
// val/var 是 Lexer 中的硬关键字(VAL/VAR),也可出现在参数前缀位置。
// 未知前缀当作 val 处理,但 Check 阶段报错。
param
    : annotation* (VAL | VAR | NAME)? NAME COLON type
    ;

structDecl: PUB? IDENTITY? STRUCT NAME genericParams? LBRACE (field | COMMA | nl)* RBRACE;

/** ffi struct:C 布局(声明序 + 自然对齐),字段域限 C 可表示类型;不可重排。 */
ffiStructDecl: PUB? FFI STRUCT NAME LBRACE (field | COMMA | nl)* RBRACE;
field: NAME COLON type;

// 尾逗号的取舍由布局规则裁决(单行禁/多行必,见 LayoutCheck)。
variantTypeDecl: PUB? VARIANT NAME genericParams? LBRACE (variant | COMMA | nl)* RBRACE;
variant: NAME (LPAREN type RPAREN)?;

// 数据表 enum：静态关联数据表，行即 variant；见 docs/enum-table.md。
// 尾逗号的取舍由布局规则裁决(单行禁/多行必,见 LayoutCheck)。
enumTableDecl: PUB? ENUM NAME LBRACE (tableHeader | tableRow | COMMA | nl)* RBRACE;
tableHeader: LBRACK nameHeaderCol (tableCol | COMMA tableCol)* COMMA? RBRACK;
nameHeaderCol: NAME COLON ENUM;
tableCol: NAME COLON tableColType tableAttr*;
tableColType: NAME;
// 标注用 NAME 承载（unique / repeatable / index），避免它们成为全局关键字；取值在构建器校验。
tableAttr: NAME;
tableRow: LBRACK NAME (COMMA expr)* RBRACK;

type: typePrimary (OR typePrimary)?;

typePrimary
    : tupleType
    | PP qualifiedName
    | DCOLON qualifiedName
    | LBRACK RBRACK type
    | LBRACK arraySize RBRACK type
    | LBRACK type RBRACK
    | MUT LBRACK type RBRACK
    | funType
    | actType
    // Addr 软关键字化(ADDR 专词退役):Addr[...] 走具名类型路径
    // (构建器把"Addr + 恰一实参"特判为 AddrType)。
    | qualifiedName LBRACK type (COMMA type)* RBRACK
    | qualifiedName
    | LPAREN type RPAREN
    ;

// 元组类型 (T1, T2, ...) / (x: T1, y: T2, ...):arity >= 2;(T) 是 ParenType ≡ T,一元元组不存在。
// 混合写法(部分匿名部分命名)由构建器点名拒绝。
tupleType: LPAREN (NAME COLON)? type (COMMA (NAME COLON)? type)+ RPAREN;

funType: FUN funParamList (ARROW type)?;
actType: ACT funParamList (ARROW type)?;

funParamList: LPAREN (funParam (COMMA funParam)*)? RPAREN;
funParam: type;

arraySize: NUM | NAME;

// 语句分隔:sep = 分号(显式)或换行(隐式),语句之间必须写。这不是风格检查——相邻语句若
// 能零分隔,`f` 后的 `(` 就既是调用实参表又是下一条语句的开头,只能回溯整个调用之后按
// 备选顺序二选一。规则按状态机书写(首句/后续语句各就各位),每个分隔符的归属唯一:写成
// `sep* stmt? (sep+ stmt)* sep*` 时,打头的分隔符有两种等价切分,判定要把后面那条语句
// 整个模拟完,语句一出错恢复就丢掉整块。打头/尾随/连续的分号文法照收(错误恢复与报错
// 定位不受损),"分号前后都必须有语句"由 LayoutCheck 点名;同行语句缺分隔符时解析器在
// 第二条语句开头报错,Parse 补一个分号重解析后按同一条布局诊断报出(见 Parse.repair)。
// 统一绑定块:lambda 与 block 的语法合并(统一模型的 parser 侧终点)——
// 花括号的唯一语法形态,全部位置同一种解析,语义由绑定结构决定(Check):
// 带 -> 是参数哨兵(lambda 参数;块位拒绝),无 -> 是块形态;
// 空参数哨兵({ -> })冗余,lint(redundant-arrow)点名。
braceBlock: LBRACE lambdaParams? ARROW braceBody RBRACE
          | LBRACE braceBody RBRACE;
// 块体:空(或只有分隔符),或首句加后续语句。
braceBody
    : sep*
    | sep* stmt moreStmts
    ;
// 首句之后:每条后续语句与前一语句之间必须有分隔符。
moreStmts: (sep+ stmt)* sep*;
sep: SEMI | nl;

// 函数体:块,或 = expr(表达式体,严格展开为 { return expr }——AstBuilder 合成,下游零改动)。
fnBody: braceBlock | ASSIGN expr;

stmt
    : bindStmt
    | assignStmt
    | withStmt
    | expr
    ;

bindStmt
    : VAL NAME (COLON type)? ASSIGN expr
    | VAR NAME (COLON type)? ASSIGN expr
    // 元组解构:val (a, _, (b, c)) = e(位 = 名字/通配/嵌套元组;Check 走 bindPattern)。
    | (VAL | VAR) LPAREN tupleBindPattern (COMMA tupleBindPattern)+ RPAREN (COLON type)? ASSIGN expr
    ;

tupleBindPattern: NAME | LPAREN tupleBindPattern (COMMA tupleBindPattern)+ RPAREN;

// 复合赋值:目标 op= 值。AstBuilder 展开为读-改-写(Check 保证下标纯性)。
// 并行赋值:(a, b) = e——RHS 求值一次后逐位写(交换 (a, b) = (b, a) 正确)。
assignStmt
    : lvalue assignOp expr
    | LPAREN lvalue (COMMA lvalue)+ RPAREN ASSIGN expr
    ;
assignOp
    : ASSIGN
    | PLUSEQ | MINUSEQ | STAREQ | SLASHEQ | PERCENTEQ
    | SHLEQ | SHREQ | AMPEQ | PIPEEQ | CARETEQ
    ;

lvalue
    : NAME
    | lvalue DOT NAME
    | lvalue LBRACK expr RBRACK
    | lvalue LBRACK RBRACK
    ;

withStmt
    : WITH PIN NAME braceBlock
    | WITH NAME ASSIGN PIN expr braceBlock
    // env 遮蔽:`with RngEnv#{seed: 42} { ... }`——表达式(外层语境求值)的 struct
    // 类型决定遮蔽的 env 槽,更新不外泄(遮蔽点即测试的种子注入点)。
    | WITH expr braceBlock
    ;

// 控制流单形态(braceBlock 统一模型的收尾):if/while/for 各一条规则,
// 语句位与表达式位解析到同一节点——语句位经 ExprStmt 包装(循环产出
// Void,值位门控在 expr() 主分派收口;语句位由 ExprStmt 特判绕开——
// 循环不产值不点名)。标签:`name@for` / `name@while`,配合
// `break@name` / `continue@name` 跳转。
ifExpr: IF headExpr braceBlock (ELSE ifExpr | ELSE braceBlock)?;
label: NAME AT;
whileExpr: label? WHILE headExpr braceBlock;
forExpr: label? FOR NAME IN headExpr (DOTDOT headExpr)? braceBlock;

// 头部表达式:if/while/for/match 的条件位——花括号在此绑定到控制结构
// (postfixOp 的尾随 lambda 被 braceAllowed 谓词禁用);lambda 想进头部
// 需经 freeExpr 恢复("lambda 条件需加括号")。
headExpr: { int saved = headDepth; headDepth++; } expr { headDepth = saved; } ;
// 自由表达式:括号/实参表/索引/元组/字面量元素/字段初始化等嵌套语境,
// 恢复完整尾随 lambda 能力。
freeExpr: { int saved = headDepth; headDepth = 0; } expr { headDepth = saved; } ;
/** 跳转表达式(控制流单形态收尾):return/leave/break/continue 作为表达式,
 *  产出 VoidNever(永不产出值)——合法位置 = 块尾表达式与独立语句
 *  (ExprStmt 包装,经 blockValue/CheckStmt 特判豁免点名);表达式中间
 *  直接消费点名「跳转不产出值」。return@name 指定具名函数(名字即标签);
 *  leave@name 指定外层 lambda 标签。 */
returnExpr: RETURN (AT NAME)? expr?;
leaveExpr: LEAVE (AT NAME)? expr?;
breakExpr: BREAK (AT NAME)?;
continueExpr: CONTINUE (AT NAME)?;

matchExpr: MATCH headExpr LBRACE (matchArm | nl)* RBRACE;
// or 模式:A | B => e;分支不得绑定(绑定存在性无法在各分支间对齐)。
// 守卫在整个模式(含 or 分支)之后:绑定先于守卫可见。
matchArm: pattern (PIPE pattern)* (IF expr)? MATCHARROW expr;
pattern
    : structPattern
    | tuplePattern
    | parenPattern
    | NUM DOTDOT NUM
    | NUM
    | CHAR
    | CHAR_CODE
    | NAME (LPAREN pattern RPAREN)?
    | qualifiedName LPAREN pattern RPAREN
    | qualifiedName
    ;

// struct 模式 P#{ x: 子模式, y: _ }:未列字段忽略(通配)。
structPattern: qualifiedName LSHARPLBRACE (fieldPattern | COMMA | nl)* RBRACE;
fieldPattern: NAME COLON pattern (PIPE pattern)*;

// 元组模式 (p1, p2)(arity >= 2);(p) 是分组 ≡ p,一元元组模式不存在。
tuplePattern: LPAREN pattern (COMMA pattern)+ RPAREN;
parenPattern: LPAREN pattern RPAREN;

// 二元优先级(高到低):* /  →  + -  →  移位  →  关系  →  相等  →  &  →  ^  →  |  →  &&  →  ||  →  or-catch。
// 移位是单 token '<<'/'>>';泛型实参用后缀方括号 Name[...],与数组
// []T/定长 [3]T/指针 [T] 的前导形态零重叠——尖括号只剩比较用途。
// expr 即最低优先级层(or-catch):透传包装层已裁掉,优先级链每层都是必要的。
expr: orExpr (OR catchRhs)*;
// catch 右侧:错误绑定是隐式的 e(在 RHS 作用域定义,嵌套 catch 指最内层)。
// 旧显式形态 `or name => expr` 的形状保留,Check 点名迁移(删除 'name =>',直接用 e)。
catchRhs: NAME MATCHARROW expr | expr;
orExpr: andExpr (OROR andExpr)*;
andExpr: bitOrExpr (AND bitOrExpr)*;
bitOrExpr: bitXorExpr (PIPE bitXorExpr)*;
bitXorExpr: bitAndExpr (CARET bitAndExpr)*;
bitAndExpr: eqExpr (AMP eqExpr)*;
eqExpr: relExpr ((EQ | NE) relExpr)*;
relExpr: shiftExpr ((LT | GT | LE | GE) shiftExpr)*;
// 循环移位:`x <<~ n` / `x ~>> n`——移位量 mod 宽度(fshl/fshr,超界安全)。
shiftExpr: addExpr ((SHL | SHR | SHLROT | SHRROT) addExpr)*;
addExpr: mulExpr ((PLUS | MINUS) mulExpr)*;
mulExpr: unaryExpr ((STAR | SLASH | PERCENT) unaryExpr)*;

unaryExpr
    : EXCL unaryExpr
    | AMP unaryExpr
    | MINUS unaryExpr
    | TILDE unaryExpr
    | postfixExpr
    ;

postfixExpr: primary postfixOp*;

postfixOp
    : DOT NAME
    | LBRACK freeExpr RBRACK
    | LBRACK RBRACK
    | argList
    // 尾随 lambda:lambda 的唯一语法位置是调用尾部(`f(x) { ... }`、
    // `f { ... }`,可带注解/标签前缀);构建器把它并入调用的实参表末尾。
    // 值位(lambda 绑定/返回/存字段等)经内建 `lambda { ... }` 恒等通道。
    // braceAllowed 谓词:头部语境(if/while/for/match 的 headExpr)内禁用,
    // 花括号绑定到控制结构;freeExpr(括号/实参表等嵌套)恢复。
    | {braceAllowed()}? annotation* label? braceBlock
    | AS type
    | ASQ type
    | TO type
    | BITCAST type
    ;

primary
    : tupleExpr
    | PP qualifiedName
    // struct 字面量必须排在裸路径(DCOLON qualifiedName / qualifiedName)之前:
    // `::lib.P#{ v: 5 }` 否则会被解析为"裸路径 + 裸 Map 字面量语句"——
    // #{ 现在能开启新语句,裸路径的 follow 不再失败,歧义按备选序号取前者。
    | (qualifiedName | DCOLON qualifiedName) (LBRACK type (COMMA type)* RBRACK)? LSHARPLBRACE (fieldInit | COMMA | nl)* RBRACE
    | DCOLON qualifiedName
    | MUT LPAREN freeExpr RPAREN
    | NUM
    | STRING
    | CHAR
    | CHAR_CODE
    // Map 字面量(键值映射门面):#{k: v, ...},空表 #{}(类型经期望);
    // 与 struct 字面量同族配对——带类型名是静态记录(struct),裸 #{ 是动态记录(Map)。
    // 键是表达式(取值语义),与 struct 字段名(编译期名字)相区别。
    | LSHARPLBRACE (mapEntry | COMMA | nl)* RBRACE
    | arrayLit
    | qualifiedName
    | matchExpr
    | ifExpr
    | whileExpr
    | forExpr
    | returnExpr
    | leaveExpr
    | breakExpr
    | continueExpr
    | FAIL ({$FAIL.line == _input.LT(1).getLine()}? expr)?
    | LPAREN freeExpr RPAREN
    | LPAREN RPAREN
    | braceBlock
    ;

// lambda 与块已合并为统一绑定块(见上方 braceBlock——统一模型的 parser 侧
// 终点:花括号的唯一语法形态);lambdaParams 是其参数哨兵段。
// 元组表达式 (e1, e2, ...):arity >= 2;(e) 仍是括号分组。
tupleExpr: LPAREN (NAME COLON)? freeExpr (COMMA (NAME COLON)? freeExpr)+ RPAREN;

lambdaParams: (lambdaParam | COMMA | nl)*;
// 参数类型可省略:省略时从期望函数类型按位推导(Check 点名无型可推的名字)。
lambdaParam: NAME (COLON type)?;

fieldInit: NAME COLON freeExpr;
// 数组字面量:#[1, 2, 3] 自动推断;i32#[1, 2] 显式标注元素类型。
// Map 字面量走裸 #{...} 门面(见 primary),#[ 只构造数组(有序列表)。
arrayLit
    : NAME? LSHARPBRACK (freeExpr (COMMA freeExpr)*)? RBRACK
    ;

mapEntry: freeExpr COLON freeExpr;
argList: LPAREN (callArg (COMMA callArg)*)? RPAREN;
// 调用实参:位置实参(表达式)在前、命名实参(name = 表达式)在后——
// 赋值是语句不是表达式,实参位 NAME 后跟 = 无歧义地判为命名实参。
callArg: NAME ASSIGN freeExpr | freeExpr;

nl: NL+;
