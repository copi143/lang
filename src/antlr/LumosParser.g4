// 语法文法:声明/语句/表达式(表达式位两分与二元优先级见 headExpr / freeExpr 系注释)。
// 词法(token 定义/换行与括号深度/字面量形态)见 LumosLexer.g4;
// 语义与实现状态见 docs/language-design.md(本文件与词法文件即当前语法的单一事实源)。
parser grammar LumosParser;

options { tokenVocab = LumosLexer; }

@header { package lumos.parse; }

/*
 * 第一版编译器实现子集：fun/act、val/var/rw、struct/variant、表 enum、数组、
 * lambda 与函数值、if/for/while/match、leave、T or E、宽整数(i8..i128/u8..u128/f32/f64)。
 */

program: (decl | nl)* EOF;

decl
    : useDecl
    | constDecl
    | funDecl
    | structDecl
    | ffiStructDecl
    | variantTypeDecl
    | enumTableDecl
    | markDecl
    | contractDecl
    | declBlock
    | implBlock
    ;

// 可见性:pub(对所有人可见)/ prv(只有本文件可见);什么都不写 = 包内可见(默认,没有
// 关键字)。包 = 清单目录,见 docs/name-system.md §8.1。
vis: PUB | PRV;

// 能力域块:`@rawmem { ... }` / `@normal { ... }`——块内全部声明获得该域
// (ffi 声明=通道归类,lumos 函数=能力授予);声明级注解与块取并集。
// v1 块不可嵌套,块内只收函数类声明(构建器点名)。

// use:左别名 = 文件路径(规范形);省略别名 = 文件 stem(- 格式化为 _);
// pub use = 导入并转发(聚合入口文件的写法)。全局根导入(::)期 3。
useDecl: vis? USE useTarget;
useTarget
    : NAME ASSIGN STRING
    | usePattern ASSIGN STRING
    | STRING
    | NAME ASSIGN DCOLON qualifiedName
    ;

// 通配改名的别名模式:恰一个 *,前缀/后缀/前后缀(My* / *Vec / My*Vec)。
usePattern: NAME? STAR NAME?;

markDecl: vis? MARK NAME;

// impl 块:在 owner 类型上批量附加静态成员,内部 val 省略 owner 前缀。
// `impl A { val a = 1; val b = 2 }` 等价于 `val A.a = 1; val A.b = 2`。
// 块头的可见性(pub impl / prv impl)并入没写 vis 的成员;块内只收 val 声明——
// 静态成员的检查/求值/导出与顶层 val 同一条管线(见 docs/language-design.md 静态成员条目)。
implBlock: vis? IMPL qualifiedName LBRACE (constDecl | nl)* RBRACE;

// 能力域块:注解 + 声明块;域语义与校验在 Check(见 docs/language-design.md 能力域节)。
declBlock: annotation+ LBRACE (decl | nl)* RBRACE;

// 顶层 val 是编译期常量(与函数内 val 的运行时绑定不同;顶层 var/mut 不支持)。
// ffi val = 导出常量:实体化为外部符号并强制保留(llvm.used);@section(".seg") 仅改段
// (见 docs/system-programming.md)。
constDecl: vis? (annotation nl?)* FFI? VAL qualifiedName (COLON type)? ASSIGN freeExpr;

// 声明修饰:`@inline fun foo(...)`。注解名用 NAME 承载,避免成为全局关键字。
// `@env(t: T, ...)` 携带 env 绑定参数(隐式可变参数声明);其余注解带参由 Check 点名。
annotation: AT NAME (LPAREN annotationArg (COMMA annotationArg)* RPAREN)?;
// 注解实参与调用实参同文法:值参(表达式,按序)在前、命名参(name = 表达式)
// 在后。取值在 Check 折常量并按注解的种类核对;@env 的绑定(name: Type)是
// 形参声明不是值,保留独立形态。
annotationArg: envBind | NAME ASSIGN freeExpr | freeExpr;
// 命名参数:`sealed = true`;值是完整表达式(Check 折常量后按种类核对)。
namedArg: NAME ASSIGN freeExpr;
envBind: NAME COLON type;
// 契约:身份集合的命名视图;签名以 Self 接收者(第一参数)标记实现位。
// 依赖双向可写:A :> B(A 为 B 超集)/ A <: B(子集),推理归一为集合包含。
contractDecl: vis? CONTRACT NAME depClause? LBRACE (contractSig | contractDefault | nl)* RBRACE;
depClause: (SUPSET | SUBSET) qualifiedName (COMMA qualifiedName)*;
contractSig: NAME paramList (ARROW type)?;
// 显式默认行:`default 名字 = 契约.函数`——需求集内该名字有多个身份时,方法式调用走
// 这一个身份,其余身份用限定式。default 是软关键字(AstBuilder 按文本匹配,不设硬
// 关键字);与签名行靠第二个记号区分(签名行的 NAME 后紧跟 `(`)。
contractDefault: NAME NAME ASSIGN qualifiedName;

// 限定名:实现位(fun A.foo)与依赖位的路径;更长路径预留给命名空间。
qualifiedName: NAME (DOT NAME)*;

// 函数族声明统一(fun/act/def/ffi):注解可散布于 vis/ffi 两侧(与 constDecl 的
// 注解在前形态对齐)。原分立规则的语法差异下沉到 Check 裁决:
// - 体:ffi 外部声明与 @runtime 协议函数可无体(FunDecl.hasBody 区分显式空块),其余必需;
// - 实现位名(fun A.foo)仅 fun 颜色合法(def 编译期、act 效果面均不实现契约);
// - vararg 尾位仅 ffi 合法(见 paramList 注);def 不泛型(构建器点名)。
// 返回位注解(逃逸标记 @own/@end/@borrow):仅 ffi 签名有意义,Check 点名。
funDecl
    : (annotation nl?)* vis?
      (annotation nl?)* FFI?
      (annotation nl?)* (DEF | FUN | ACT)
      qualifiedName genericParams? paramList? (ARROW annotation* type)?
      fnBody?
    ;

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
param: annotation* (VAL | VAR | NAME)? NAME COLON type;

structDecl: vis? IDENTITY? STRUCT NAME genericParams? LBRACE (field | COMMA | nl)* RBRACE;

/** ffi struct:C 布局(声明序 + 自然对齐),字段域限 C 可表示类型;不可重排。 */
ffiStructDecl: vis? FFI STRUCT NAME LBRACE (field | COMMA | nl)* RBRACE;
field: NAME COLON type;

// 尾逗号的取舍由布局规则裁决(单行禁/多行必,见 LayoutCheck)。
variantTypeDecl: vis? VARIANT NAME genericParams? LBRACE (variant | COMMA | nl)* RBRACE;
variant: NAME (LPAREN type RPAREN)?;

// 数据表 enum：静态关联数据表，行即 variant；见 docs/enum-table.md。
// 尾逗号的取舍由布局规则裁决(单行禁/多行必,见 LayoutCheck)。
enumTableDecl: vis? ENUM NAME LBRACE (tableHeader | tableRow | COMMA | nl)* RBRACE;
tableHeader: LBRACK nameHeaderCol (tableCol | COMMA tableCol)* COMMA? RBRACK;
nameHeaderCol: NAME COLON ENUM;
tableCol: NAME COLON tableColType tableAttr*;
tableColType: NAME;
// 标注用 NAME 承载（unique / repeatable / index），避免它们成为全局关键字；取值在构建器校验。
tableAttr: NAME;
tableRow: LBRACK NAME (COMMA freeExpr)* RBRACK;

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
//
// 统一绑定块:lambda 与 block 的语法合并(统一模型的 parser 侧终点)——花括号的唯一语法
// 形态,全部位置同一种解析,语义由绑定结构决定(Check)。花括号的归属只看 `{` 之后第一个
// 有效记号(其间的换行随意,与参数表内一致),不必读进体内:
//   `*`    带参 lambda:`*` 引出参数表,直到 `->`;
//   `->`   零参 lambda 的显式写法(冗余:`{ }` 与 `{ -> }` 等价,lint(redundant-arrow 点名);
//   其余   块,或省略箭头的零参 lambda(体即块)。
// 带参必须写 `*`:不写的话 `{ x …` 既是参数表的开头又是语句的开头,要读到 `->`、甚至把
// 整条语句读完才能裁决——判定的代价随体长增长,恢复也差(参数表难解析的根源)。
braceBlock
    : LBRACE nl* STAR lambdaParams ARROW braceBody RBRACE
    | LBRACE nl* ARROW braceBody RBRACE
    | LBRACE braceBody RBRACE
    ;
// 块体:空(或只有分隔符),或首句加后续语句。
braceBody
    : sep*
    | sep* stmt moreStmts
    ;
// 首句之后:每条后续语句与前一语句之间必须有分隔符。
moreStmts: (sep+ stmt)* sep*;
sep: SEMI | nl;

// 函数体:块,或 = freeExpr(表达式体,严格展开为 { return expr }——AstBuilder 合成,下游零改动)。
fnBody: braceBlock | ASSIGN freeExpr;

stmt
    : bindStmt
    | assignStmt
    | withStmt
    | freeExpr
    ;

// 绑定语句:位模式 = 名字/通配/嵌套元组(val (a, _, (b, c)) = e;Check 走 bindPattern)。
bindStmt: (VAL | VAR) bindPattern (COLON type)? ASSIGN freeExpr;

// 绑定模式:名字("_" = 通配)或嵌套元组(至少两元,单元素括号位不构成解构)。
bindPattern: NAME | LPAREN bindPattern (COMMA bindPattern)+ RPAREN;

// 复合赋值:目标 op= 值——词法上「二元运算符紧邻 ASSIGN」的组合识别
// (op 与 = 之间无空格;`x + = 1` 的 token 流相同,静默按复合赋值解析——
// 错拼容错,语义与书写意图一致)。AstBuilder 展开为读-改-写(Check 保证
// 下标纯性)。并行赋值:(a, b) = e——RHS 求值一次后逐位写(交换
// (a, b) = (b, a) 正确)。循环移位的复合 `x <<~= n` 同规则天然支持。
assignStmt
    : lvalue assignOp freeExpr
    | LPAREN lvalue (COMMA lvalue)+ RPAREN ASSIGN freeExpr
    ;
assignOp
    : ASSIGN
    | (PLUS | MINUS | STAR | SLASH | PERCENT
      | SHL | SHR | ROL | ROR
      | AMP | PIPE | CARET) ASSIGN
    ;

lvalue
    : NAME
    | lvalue DOT NAME
    | lvalue LBRACK freeExpr RBRACK
    | lvalue LBRACK RBRACK
    ;

withStmt
    : WITH PIN NAME braceBlock
    | WITH NAME ASSIGN PIN headExpr braceBlock
    // env 遮蔽:`with RngEnv#{seed: 42} { ... }`——表达式(外层语境求值)的 struct
    // 类型决定遮蔽的 env 槽,更新不外泄(遮蔽点即测试的种子注入点)。
    | WITH headExpr braceBlock
    ;

// 控制流单形态(braceBlock 统一模型的收尾):if/while/for 各一条规则,
// 语句位与表达式位解析到同一节点——语句位经 ExprStmt 包装(循环产出
// Void,值位门控在 freeExpr() 主分派收口;语句位由 ExprStmt 特判绕开——
// 循环不产值不点名)。标签:`name@for` / `name@while`,配合
// `break@name` / `continue@name` 跳转。
// if:条件之后按首个记号分两种体——`{` 花括号形态,`,` 逗号简写。提公因式是为了让这个
// 判定只看一个记号(两个备选各写一遍 `IF headExpr` 的话,预测要横跨整个条件)。
ifExpr: IF headExpr ifTail;
ifTail
    : braceBlock (ELSE ifExpr | ELSE braceBlock)?
    | shortTail
    ;
// 逗号简写(单行;要换行就加括号):`if c, a` ≡ `if c { a }`,`if c, a else b` ≡
// `if c { a } else { b }`——AstBuilder 把两个臂各降成只含一条表达式语句的块,下游零
// 改动(无 else 的 a 必须是 Unit 或发散,与花括号形态同一条规则)。else 归最近的 if:
// then 位可以再嵌 if(`if a, if b, x else y` 的 else 属于内层),不加括号的嵌套靠这个
// 约定消歧。
shortTail: COMMA freeExpr (ELSE shortElse)?;
// 简写的 else 位:与 freeExpr 同形的一条链,只是最底层不收花括号形态的 if 与裸花括号
// 块——要写就加括号:`else (if c { … } else { … })`。`else if c, b else c` 这样的链照常
// (简写形态的 if 在内)。
// 为什么限制:ANTLR 的 SLL 预测用"近似后继"判一个分支是否还活着(规则结尾顺着所有调用
// 点往外走,不分调用栈)。简写让 `else` 可以跟在表达式之后,于是每个普通的
// `if c { … } else …` 在 `else` 处,"这个 else 归外层简写"的那一支也活着:else 位若能
// 是花括号 if,这一支要把整个 else 部分并行模拟一遍——不简写的代码也跟着付预测代价
// (实测 200 个生成程序 DFA 状态 +16%,if/else 密集的文件 125 → 755 个状态);else 位只收
// 简写 if 时,这一支在条件结束处(见到 `{`)即死(同一批实测 +0.4%,125 → 128)。
shortElse: shortElseBinary (OR freeCatchRhs)*;
shortElseBinary: shortElseUnary (binOp shortElseUnary)*;
shortElseUnary: (EXCL | AMP | MINUS | TILDE) shortElseUnary | shortElsePostfix;
shortElsePostfix: shortElsePrimary (postfixOp | lambdaSuffix)*;
shortElsePrimary
    : primaryAtom
    | IF headExpr shortTail
    ;
label: NAME AT;
whileExpr: label? WHILE headExpr braceBlock;
forExpr: label? FOR NAME IN headExpr (DOTDOT headExpr)? braceBlock;

// 表达式位两分——没有运行期状态,也没有谓词:
//   headExpr  控制结构的头部(if/while/for/match/with 的条件位):整条链里没有尾随 lambda,
//              其后的花括号静态地绑定到控制结构。lambda 想进头部要加括号
//              (`if (f { ... }) { ... }`:括号里是 freeExpr)。
//   freeExpr  其余一切位置:后缀链里可以出现尾随 lambda(调用尾部 `f(x) { ... }`、`f { ... }`)。
// 两条链同形,只在最底层(后缀)不同——各是"二元链 → 一元 → 后缀"三层,共 6 条一行规则。
// (旧做法是共用一条链、在尾随 lambda 的备选上挂上下文谓词:ANTLR 在 SLL 预测里把谓词
// 推迟到接受态才求值,`if c {` 的 `{` 只得把整块按"lambda 体"和"控制结构的块"两种解读
// 各模拟一遍,嵌套头部的代价指数增长。)
//
// 二元优先级(高到低):* / %  →  + -  →  移位  →  关系  →  相等  →  &  →  ^  →  |  →  &&  →  ||  →  or-catch。
// 层级不写成规则阶梯:每条链压平成 `操作数 二元运算符 操作数 …`,由 AstBuilder 按优先级表
// 左折叠(全部左结合)——阶梯写法下头部链要把 11 层各拷贝一份。or-catch 仍是独立的一层
// (右侧的花括号块是隐式 e 的作用域)。移位是单 token '<<'/'>>';泛型实参用后缀方括号
// Name[...],与数组 []T/定长 [3]T/指针 [T] 的前导形态零重叠——尖括号只剩比较用途。
headExpr: headBinary (OR headCatchRhs)*;
freeExpr: freeBinary (OR freeCatchRhs)*;
// catch 右侧:错误绑定是隐式的 e(在 RHS 作用域定义,嵌套 catch 指最内层)。
// 旧显式形态 `or name => expr` 的形状保留,Check 点名迁移(删除 'name =>',直接用 e)。
// 右侧的花括号块(`x or { ... }`)经 primary 的 braceBlock 解析,由构建器豁免裸块裁决。
headCatchRhs: NAME MATCHARROW headExpr | headExpr;
freeCatchRhs: NAME MATCHARROW freeExpr | freeExpr;
headBinary: headUnary (binOp headUnary)*;
freeBinary: freeUnary (binOp freeUnary)*;
binOp
    : STAR | SLASH | PERCENT
    | PLUS | MINUS
    // 循环移位:`x <<~ n` / `x ~>> n`——移位量 mod 宽度(fshl/fshr,超界安全)。
    | SHL | SHR | ROL | ROR
    | LT | GT | LE | GE
    | EQ | NE
    | AMP | CARET | PIPE
    | ANDAND | OROR
    ;
headUnary: (EXCL | AMP | MINUS | TILDE) headUnary | headPostfix;
freeUnary: (EXCL | AMP | MINUS | TILDE) freeUnary | freePostfix;
headPostfix: primary postfixOp*;
freePostfix: primary (postfixOp | lambdaSuffix)*;

// 尾随 lambda:后缀运算符,结合优先级高于一切二元运算符(只低于成员访问 `.`),可跟在
// 任意后缀运算符之后(`f(x) { ... }`、`xs[i] { ... }`、`a.b { ... }`、`f { ... }`),可带
// 注解/标签前缀。构建器把它并入调用的实参表末尾(没有调用前缀时合成零参调用)。
// 值位(lambda 绑定/返回/存字段等)经内建 `lambda { ... }` 恒等通道。
lambdaSuffix: annotation* label? braceBlock;

postfixOp
    : DOT NAME
    | LBRACK freeExpr RBRACK
    | LBRACK RBRACK
    | argList
    | AS type
    | ASQ type
    | TO type
    | BITCAST type
    ;

// primary 分三层:primaryAtom(其余备选)、if、裸花括号块——简写的 else 位只收其中不
// 含花括号 if 的部分(见 shortElsePrimary),分出来才不必把 primaryAtom 的备选再抄一份。
primary
    : primaryAtom
    | ifExpr
    | braceBlock
    ;

primaryAtom
    : tupleExpr
    | PP qualifiedName
    // struct 字面量必须排在裸路径(DCOLON qualifiedName / qualifiedName)之前:
    // `::lib.P#{ v: 5 }` 否则会被解析成"裸路径 + 裸 Map 字面量语句"——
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
    | whileExpr
    | forExpr
    | terminalExpr
    | LPAREN freeExpr RPAREN
    | LPAREN RPAREN
    ;

/** 终结表达式(跳转控制流单形态收尾,五关键字统一一条规则):产出 VoidNever
 *  (永不产出值)——合法位置 = 块尾表达式与独立语句(ExprStmt 包装,经
 *  blockValue/CheckStmt 特判豁免点名);表达式中间直接消费点名「跳转不产出值」。
 *  前缀标签 @name:return 指定具名函数(名字即标签),leave 指定外层 lambda
 *  标签,break/continue 指定外层循环;fail 的标签位语法开放、语义待定,构建器
 *  暂点名拒绝。break/continue 的值位语法从宽开放,带值由构建器经 UnsupportedExpr
 *  点名拒绝。
 *  行敏感(标签与值位各一行号谓词):仅当紧随 token 与关键字同行才尝试匹配——
 *  括号内换行被词法删除,无谓词时贪婪可选会把下一行 token 吞进标签/值位
 *  (漏分隔符的错误被静默误析);括号外紧随的 NL 与关键字同行,谓词空转。 */
terminalExpr
    : t = (RETURN | LEAVE | BREAK | CONTINUE | FAIL)
      ({$t.line == _input.LT(1).getLine()}? AT NAME)?
      ({$t.line == _input.LT(1).getLine()}? freeExpr)?
    ;

matchExpr: MATCH headExpr LBRACE (matchArm | nl)* RBRACE;
// or 模式:A | B => e;分支不得绑定(绑定存在性无法在各分支间对齐)。
// 守卫在整个模式(含 or 分支)之后:绑定先于守卫可见。
matchArm: pattern (PIPE pattern)* (IF freeExpr)? MATCHARROW freeExpr;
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

// lambda 与块已合并为统一绑定块(见上方 braceBlock——统一模型的 parser 侧
// 终点:花括号的唯一语法形态);lambdaParams 是 `*` 引出的参数段:至少一个参数,
// 逗号分隔(无尾逗号),换行随意。
// 元组表达式 (e1, e2, ...):arity >= 2;(e) 仍是括号分组。
tupleExpr: LPAREN (NAME COLON)? freeExpr (COMMA (NAME COLON)? freeExpr)+ RPAREN;

lambdaParams: nl* lambdaParam (COMMA nl* lambdaParam)* nl*;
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
