# Low-level AST 设计与实现状态

## 当前状态

已经建立最小骨架：

- `src/ast/low/LowAst.kt`（`lumos.ast.low`）：类型、基本块、值、指令和终结符。
- `src/low/CoreToLow.kt`：Core -> Low 的入口；已经完成最小函数体下降：
  - 参数和局部绑定使用 alloca 槽位；
  - 常量、名字、算术、比较、直接调用；
  - `CoreMultiBranch` -> 基本块 + `LowCondBr`；
  - `while` -> 基本块 + `LowCondBr`，`break` -> `LowBr`；
  - 字段和 `[]i32` 下标 -> `LowGep` + `LowLoad` / `LowStore`；
  - 当前具名函数的 `CoreExitStmt(Success)` -> `LowReturn`；
  - `Result` 用 `LowResult(ok, err)` 表示，`fail` -> 构造 err 结果后 `LowReturn`；
  - Result 读取侧：`CoreTagExpr` / `CorePayloadExpr` -> `LowGep` + `LowLoad`（`or` / `match` 的产物）；`CoreResultExpr`（`Result::ok` / `err`）-> 复用 `buildResult` 构造；flat variant（含表 enum）的 tag 直接用值本身；同类型 Result 的 `return`（`wrap` 透传）直接返回；
  - `&&` / `||` -> 短路基本块（结果经 alloca 槽跨块）；
  - `CoreCastExpr` -> `LowCast`（`SExt` / `ZExt` / `Trunc` / `SIToFP` / `UIToFP` / `FPToSI` / `FPToUI`，u8 无符号其余有符号）；
  - `CoreStringLit` -> 字节进只读全局（`LowGlobal` + `LowConstString`，经 `LowGlobalRef` 引用），求值时调 `rt_new_str` 构造托管对象；
  - flat variant 值（含表 enum 行）-> 行号常量 `LowConstInt`；
  - 内建 `print` / `len` / `array` -> 运行时函数调用（`rt_print_i32` / `i64` / `f64` / `bool` / `char` / `str` / `cstr`、`rt_len`、`rt_new_i32_array`）；void 调用（如 `print`）照常求值副作用；
  - 所有权基线（P2 第一阶段）：owned 对象绑定按值语义接管（borrow 拷贝走 `LowRetain`，`CoreLastUse` 的 move 位点直接转移并清空源槽）；块正常结束逆序 `LowRelease`，`return` / `fail` 退出路径释放全部活跃帧后恢复词法帧（双路径各释放一次，计数平衡）；`break` 释放循环体内绑定；对象赋值先释放旧值再接管新值；owned 临时实参（构造 / 调用结果）在调用后释放；Result 构造接管载荷（owned 转移 / borrow 的对象载荷 retain 一份）。
  - 所有权进阶（P2 第二阶段）：`CoreNewExpr` -> `rt_new_record` / `rt_new_mixed` + 槽写入（字段按值语义接管）；struct 与数组访问切换到运行时 ABI（`rt_slot_i32` / `rt_slot_obj` / `rt_i32_field` / `rt_i32_at`，边界检查内建）；变异点（下标 / 字段写）按需 `LowCow` 并写回绑定槽，`CoreUniq` 的 skip 命中时跳过（唯一引用免复制）；move 的接收者（字段 / 下标读取）用毕即释放；Result 绑定登记进作用域帧，块结束按 tag 分支释放有效载荷（三块），borrow Result 透传返回时拷贝载荷——`or` / `match` 链的引用计数闭合。
  - `var` / `mut` 参数写回（P2 第三阶段）：inout ABI 传绑定槽地址（`LowPtr(T)`）；可失败函数的 var 对象参数入口 `LowClone`（变异独立于调用方，失败即丢弃——这是 skip 免 COW 的前提），mut 与不可失败场景 retain 共享；成功提交 = 释放调用方槽旧值并转移本地份，var 失败不提交（归还引用），mut 失败也提交；调用点 inout 位直传槽地址、不求值。
  - 闭包转换（P3）：lambda lifting 成独立低层函数（`env` 在 0 号参数、`isClosureBody`、lambda `frameId`），统一 `(env, params...)` ABI；entry 把捕获经 `LowEnvLoad` 快照进本地槽（引用归 env，不登记释放），嵌套 lambda 的外层捕获沿 entry 快照自然传递；创建点 `LowClosureCreate`（对象捕获 retain 一份，带对象捕获的 lambda 生成 `drop(env)` 释放函数）；`leave` 是 lambda 帧的提前返回；函数值调用经 `rt_closure_fn` / `rt_closure_env` 拆闭包后 `LowCallIndirect`；具名函数值经生成的 adapter 闭包转发（inout 位直传参数槽）。
- `src/low/LowCheck.kt`：Low 模块验证器——块与标签完整性、跳转参数个数、SSA 唯一定义与 use 有定义、指令操作数类型一致（`LowPtr(null)` 为指针通配）、返回值与签名一致；指令与终结符遍历穷尽 `when`（新增节点由编译器强制补验证）。支配树与所有权配对检查随后续阶段补充。`LowAstTest` 的全部正向用例在下降后立即过验证。
- `src/low/LowToLlvm.kt`：Low -> LLVM IR 的机械翻译——类型映射（`LowPtr` 一律 opaque 指针）、指令与终结符直译、运行时函数按 `LowFuncRef` 携带的签名声明；alloca 统一提升到 entry（dummy 锚点）、用户函数统一 `fn_` 前缀并由生成的 C `main` 包装、env 捕获槽 8 字节按字节偏移寻址、rt 调用实参整型宽度自适应（i1/i8 -> i32）。经 `Compiler.emitLlvmViaLow`（Check -> LowCheck -> LowToLlvm）提供第二条发射路径。
- `test/LowEndToEndTest.kt`：端到端测试——经 Low -> LLVM 编译并运行，断言固定期望输出（原为与旧 Core emitter 的双路径差分，差分清零后旧 emitter 删除，examples 的固定期望输出由 `LlvmEndToEndTest` 承担）。
- `test/LowAstTest.kt`：验证签名映射、帧 id、基本块下降、运行时槽访问、`fail` / Result、tag / 载荷读取、构造与透传、内建运行时调用、短路块、cast、flat variant 常量、向量类型；`test/LowCheckTest.kt` 覆盖非法结构的拒绝；`test/LowOwnershipTest.kt` 覆盖所有权路径（retain / move / 双路径释放、构造、COW 与 skip、Result 载荷闭合、var 写回与回滚、mut 别名直改）；`test/LowClosureTest.kt` 覆盖闭包转换（lifting、捕获与 drop、函数值调用、adapter、`leave`、嵌套捕获）。

Low 层当前已能下降：内建 `codepoint` / `chr` / `is_ascii` / `bytes` / `str`、string 下标（`rt_str_at`）与标量长度（`rt_str_len`）、UFCS 调用（含 inout 首参）、def 整型常量折叠、嵌套变异（`rt_cow_slot`）。

boxed variant（P0b 已定案）：表示为 rt record 对象（槽 0 = tag、槽 1 = 载荷，载荷按 i32 槽存储）；构造（无载荷值与带载荷调用）、tag / 载荷读取（`rt_i32_field`，bool 载荷读取后截位）、对象内容相等比较（string / 数组 / boxed variant 统一走 `rt_i32_array_eq`，owned 操作数用毕释放）均已下降。struct 与 variant 共享 rt 类型 id 空间。

inout / COW 链已根治（16/16 差分通过）：

- `rt_set_slot_obj` 内部 retain 即接管：对象字段写入（构造与赋值）不再额外 retain，owned 临时在转移后归还一份；
- void 函数的隐式返回补 inout 提交（此前修改留在本地克隆上丢失）；
- `skipCow` 只信 `CoreUniq` 的 normal 变体（unique.skip 仅在调用点走 unique 版本时成立）；
- mut 绑定是别名语义，变异直改共享对象、不做 COW。

2026-11 正确性审查修复（消除对上游 anf 原子化 / CoreLastUse 位点策略的巧合性依赖）：

- 字段 / 下标 / tag / 载荷读取对 owned（move）接收者**先读取后释放**（此前先释放后读取是潜在 UAF）；
- 调用点的 owned 临时释放改为**调用点局部**登记（此前共享字段会被嵌套调用提前冲刷），且 Result 走分支释放而非对聚合值直接 release；
- UFCS 的 inout 首参**先判定再取槽地址**（此前无条件求值接收者，move 会清空槽）；
- `Result::ok/err` 构造返回 owned（透传返回不再双重 retain 载荷）；lambda 尾表达式对借用的 Result 补 `retainResult`；tag / 载荷读取对 owned Result 用毕释放；
- 块值只有最后一条非 Unit 表达式语句是值，中间表达式值立即释放；
- match 载荷等借用绑定（`owned=false`）不再接管引用；
- 死代码清理：`lowerLValueAddr` 删除；具名函数的 adapter 闭包按函数名缓存；UFCS 与直调合并为 `lowerNamedCall`。

已知待办（审查记录）：（2026-11 正确性加固后清空：表列访问的 `LowSwitch` default 改为写零值的防御块；`Builder.finish` 保留 Unit 返回的隐式 return（合法语义），非 Unit 返回的未终结块直接断言失败。）

切换默认后端（2026-11）：清零切换清单（51 项缺口全部修复）后，`emitLlvm` 默认走 Low 路径（Core -> CoreToLow -> LowCheck -> LowToLlvm），全量测试（含 examples 差分、ASan）在 Low 路径下通过。旧 emitter（LlvmEmitter，约 2900 行）与 `emitLlvmViaCore` 已删除（2026-11）：断言旧路径 flat 布局 / cow 计数的 IR 用例随之移除（行为断言保留），`LlvmSupport`（LLVM C API 封装）由 LowToLlvm 继续共用。清零过程中修复的缺口：数值提升（u8/i64 比较与 print）、struct 逐槽内容相等、mark 参数 ABI 擦除（签名与实参双侧过滤）、UFCS 内建（recv.len() 等）、块值尾值接管（borrow 出块前持引用）、return 存储结果按实际 tag 决定 var 写回（err 回滚）、buildResult 对嵌套 Result 载荷的递归接管与透传/非透传出口的接管-释放顺序（UAF）、块级名字作用域（or arm 绑定遮蔽外层）、for-in 循环帧被 break 连锁释放后的误弹外层帧（UAF）、闭包字段类型与临时释放（isObj 补 Fun）。

非局部退出（P4 第一阶段，显式传播模型）：

- 程序含带非局部退出的 lambda 时生成模块级 `rt_nl_pending` 全局（i32 零初始化，其余程序零开销）；
- 目标函数 entry 分配 NlRet 帧（`{pending: i32, value?}`，`LowStruct` + GEP 槽寻址）；
- 闭包 env 前置 nl 槽（有非局部或嵌套传播时），创建点从当前函数帧或外层 lambda 的 env 注入目标帧指针，嵌套 lambda 沿 env 链逐层传递；
- lambda 内 `return` / `fail`：按目标返回类型打包（Result 目标构造完整结果）写入 NlRet、置 pending，释放本地后按零值返回；
- 每个直接 / 间接调用后的传播检查：pending 未置继续；本帧 NlRet 命中则清全局、按成功提交 inout、返回真实结果；否则归还 inout 引用、释放本地、按零值上抛。

已验证：非局部 return / fail 穿透高阶调用、目标函数 var 参数按成功提交写回（与 `LlvmNonLocalExitTest` 同款期望）。

P4 复审补丁（2026-11，消除"写得快"留下的四处缺口）：

- **own 消费按 ok 位分支写回**：Result 目标读 NlRet 值的 tag——ok 提交 / err 回滚（此前无条件 `success = true`，非局部 fail 到达目标帧时 var 参数被错误提交）；
- **borrow 透传的所有权**：非局部 `return` 的值来自 load 槽（borrow）时，嵌套 Result 直通走 `retainResult`、对象值走 `retain`——否则 `releaseAllOwned` 释放原槽后 NlRet 载荷悬垂（UAF）；
- **own / 传播分支接手展开点实参**：`propagationCheck(pend)` 把 owned 实参清单传入，own 消费与上抛路径统一补释（此前两分支 return 后调用点的释放代码不可达，闭包等实参泄漏）；
- **闭包实参临时释放**：`dropOwnedTemp` 补 `SemaType.Fun` 分支（闭包是 rt 堆对象，`isObj` 不含 Fun 属存量设计——别名槽的 isObj 全链路覆盖仍是已知缺口）；
- **扫描完备性**：`nlBlockHas` / `collectNlTargets` 补 `CoreMatchExpr` / `CoreCatchExpr` / `CoreIfExpr` / `CoreNewExpr`（lambda 在 match arm、or handler、if 分支内的调用实参上时，pending 全局与 NlRet 帧曾不会生成）；`collectNlTargets` 只信 `hasNonLocalExit`（`exitTarget` 无条件填充，曾让所有含普通 lambda 的函数白白分配 NlRet）。

ASan 验证：非局部 return 局部对象（borrow 透传）、非局部 fail 回滚（含闭包 env 回收）双场景干净。

已知取舍（与 emit 一致）：传播路径丢弃中间帧 var 写回（含 mut）。`isObj(Fun)` 全链路已覆盖（2026-11 验证：var 别名槽、failable inout 克隆、struct fun 字段的 COW 与析构在 LSan 下零泄漏；顺带修复 `rt_clone` 对 `RT_CLOSURE` 的 memcpy 克隆共享裸 env 导致的 double-free——闭包不可变，克隆即 retain 共享）。

换行敏感化（2026-11）：表达式在括号外遇换行即中断，括号内任意换行。实现取“括号深度”路线而非全量 NL 文法：词法维护 bracketDepth（`(` `[` 深度+1，`)` `]` 深度-1，`{` 不计入——词法无法区分 block 与 struct 字面量的花括号），`NL: [\r\n]+` 在深度 0 发射 token、括号内 skip——表达式文法因此完全不含 NL，括号外换行自然“接不上”（诊断点名“表达式在换行处被中断…请用小括号包裹”），括号内换行隐藏。语句位放行 NL：program/block/lambdaBody/lambdaParams/match 臂/struct 字段/variant 成员/enum 表头与行的文法加入 `nl` 交替；括号字面量改名 LPAREN/RPAREN/LBRACK/RBRACK（带深度动作）；WS 拆出 `\n`；enum 声明改为 `(tableHeader | tableRow | ',' | nl)*`（表头唯一性由构建器诊断，AstBuilder 取首个）。struct 字面量花括号内换行经文法放行（`(fieldInit | ',' | nl)*`）。存量测试的表达式断行由诊断驱动的修复脚本合并回行。修复脚本踩过三个坑(均已成防御):诊断显示列是 1 基而插入按 0 基,整体偏移 1 位;同一行多处插入必须按列降序执行,升序会让先插入的 `; ` 使后续列号失效、把分号插进移位后的词中间而雪崩(修复器熔断 + Kotlin 字符串拼接链需先合并再修);NL token 进入默认通道后,LayoutCheck 的 prevSignificant 必须同时跳过 HIDDEN 与 NL,否则 enum 尾逗号检查会把换行当"前一个 token"。

语句分隔规范化（2026-11）：`;` 成为显式语句分隔符——文法放开 `block: '{' (stmt | ';')* '}'` 与 lambdaBody 同构（`';'` 记入孩子序列），规则由 LayoutCheck 裁决：`;` 前后都必须有语句或尾表达式（打头、尾随、连续分号点名"无效的分号"）；同一行相邻语句必须 `;` 分隔（`;` 或换行二选一，`val a = 1 val b = 2` 并排非法）。纯文法路线（`stmt (';' stmt)*`）被否决：尾随分号的报错会指到 `}` 而非分号本身。存量测试的单行多语句写法由编译器诊断驱动的修复脚本批量补 `;`（诊断显示列是 1 基，脚本按 0 基用曾整体偏移 1 位，已修正）。

声明层列表布局规范化（2026-11）：variant 成员、enum 表头、enum 行遵守"单行禁尾逗号 / 多行必尾逗号"——多行的判定是列表区域出现任何换行（含只是开/收括号另起一行）。实现走解析后布局检查（`src/parse/LayoutCheck.kt`，parse 完成后用 token 行号裁决，诊断点名"variant 成员/enum 表头/enum 行"），文法保持换行不敏感、只放开表头尾逗号（`tableHeader` 补 `','?`）。纯 ANTLR 路线被否决：语义谓词会让报错退化成 no viable alternative、削弱全上下文预测、错误恢复时可能被跳过；换行进词法则是表达式续行规则的大改。语句"一行一条"暂缓（存量测试大量单行多语句写法，拆行波及面大）。存量示例与测试的 23 处多行列表补齐尾逗号。

项目名统一 lumos（2026-11）：编译器/项目名 lumosc → lumos（rootProject、二进制、安装目录 build/install/lumos/、诊断 source 标签、usage 文本）；LSP 入口保持 lumos-lsp，与 bin/lumos 并列。

语言更名 lumos（2026-11）：语言名 lang → lumos、扩展名 .lang → .lm（直接切换不留兼容）、CLI langc → lumosc（LSP 入口随之 langc-lsp → lumos-lsp）、Kotlin 包名 lang.* → lumos.* 全量同步（86 个文件，git mv + 分层 sed，顺序：长特异（langc-lsp）→ 词边界（langc、LangParser、LangTest）→ 包语句/import/FQN（lang.）→ 扩展名（.lang\b））。语法文件 Lang.g4 → Lumos.g4（grammar Lumos，生成 LumosLexer/LumosParser）。docs/core-revision.md 是历史审阅记录，保持旧名原样。坑：CreateStartScripts 的 outputDir 不随任务配置自清理，更名后旧脚本会混进 installDist，需删 build/lsp-scripts 重装。

注释与文档清理（2026-11）：清除对已删除旧 emitter / C 实验性对照后端的全部残留引用（lambda.md 三处、language-design.md 三处、LowerNonLocal/LowerExpr 注释、LowEndToEndTest 头注释）；low-level-ast.md 删除与"切换完成"矛盾的"剩余约 34 项"中途清单与双路径差分表述，标题从"草案"改为"设计与实现状态"；enum-table.md 开头状态与后文对齐（列访问 / name 类型已实现）、删除已完成的"实现顺序"段；result.md / char-ops.md 更新"函数值未实现 / []i32 唯一数组"等过期状态；compiler-layers.md / core-ast.md 的"后续计划"收敛为真正待办（lambda 下降、Full/Standard 拆分）；rt.c 删除无消费者的 `setjmp.h`；Lumos.g4 文件头特性清单补齐（表 enum、数组、lambda、宽整数）。

语法单一事实源（2026-11）：删除仓库根目录的 example.g4（历史语法草案，与实现分叉后靠人工同步），`src/antlr/Lumos.g4` 成为唯一语法事实源；`variantTypeDecl` 的 `(VARIANT | ENUM)` 过渡兼容删除——enum 关键字专属表 enum 形态，tagged union 一律 variant（AstBuilder 的"enum 已改名为 variant"降级分支随之删除，零存量消费者）。

类型名标识符化（2026-11，第四轮）：词法删除 INT_TYPE/UINT_TYPE/FLOAT_TYPE/BOOL/STR/CH 六条类型专词——类型位置统一匹配 NAME，`resolveType` 集中解析（数值宽度白名单、bool/char/string 软关键字）。`BuiltinType` AST 节点删除（类型名只有 `NamedType` 一种形态）；顺带清除 Core 化漏网的 TypeAst 二轨：`CoreToLow.lowTypeOf(ast)`/`fieldLowType`/`lowFieldType` 整族删除，struct 布局改用 Check 注入的 `FieldDecl.sema`（此前按 TypeAst 解析不认识 i16/u128 等新宽度）。`i32x` 类书写从"词法撕成 i32 + x 的意外语法错误"变为点名宽度诊断。

宽整数按需打印（2026-11，第三轮）：Core/Low 对任意位宽整数的通路收口——书写白名单加入 i128/u128（字面量值仍受 i63 书写域限制，大数靠运算构造）；rt 数组元素尺寸放宽到 {1,2,4,8,16} 字节（偏移与尺寸同级对齐）；print 通道三分：≤32 位扩展走 `rt_print_i32`、33..64 走 `rt_print_i64`、>64 位由 emitter 扫描 `__print_bits{N}_{s|u}` 调用**按需生成 IR 定义**（递归 `udiv 10` 核心 `_uc` + 带换行入口，余数用 `v - q*10` 避免 URem 原语，数字位经新 rt 原语 `rt_put_ascii` 输出；生成先于函数体并登记 `rtFns`，防止同名重复声明被 LLVM 自动改名）。s 版依赖 uc 版递归生成。任意非常规宽度（i48/i256）在 Bits 表示与 `lowTypeOf`/`intType(N)` 映射层已通用，书写白名单外待逐个开放。

数值类型能力集（2026-11，第二轮）：`SemaType.Int(width, signed)` 与 `F64` 单例合并为 `SemaType.Bits(width, bitwise, shift, arith)`——N 位二进制数据 + 三种能力状态（按位 / 移位 / 算术类别 `NumArith{None,Signed,Unsigned,Float}`），`==`/`!=` 不属算术能力（任何类型永远可判等，浮点走 oeq）。能力组合全部合法（不一定有源码书写对应，为将来"仅按位 flags"等类型预留表示）；源码书写在 `resolveType` 集中映射（`bitsTypeOf`）并做宽度白名单：整数 {8,16,32,64} 的 i/u 两系（i8/i16/u16/u32/u64 随之开放书写）、浮点 {32,64}（f32 开放，字面量后缀 `_f32`），f31/i48/u256 点名诊断。运算检查从类型名白名单迁移到能力查询（`isUnsignedInt` 改读 `arith`、一元负号要求算术能力、print 放行全部 Bits）。连锁修复：emitter 的 `LowF32` 从"回落 f64"改为真实 float 类型（f32 算术此前会走整数指令族）；`LowType.Int` 任意位宽精确映射 `iN`（此前 i16 槽被 i64 容纳，print 的 ZExt 生成 `zext i64 to i32` 非法 IR）；新增 `LowCastKind.FpExt/FpTrunc`（f32↔f64 转换）；print 窄整按 arith 选 ZExt/SExt（此前恒 ZExt，i8/i16 负数打印会错）。

整数类型参数化（2026-11）：`SemaType.Int(width, signed)` 取代 I32/I64/U8 三个单例（companion 别名同名保留，既有引用与相等比较零改动），为将来开放任意宽度（u16/u32/i128…）铺路——`lowTypeOf` 直接 `LowType.Int(width)` 映射，数组元素尺寸、提升与比较 promote、cast/print 的符号性决策全部改按类型携带的 `signed`（新增 `isUnsignedInt`），不再按类型名匹配。顺带修复两个存量 u8 语义 bug：序比较恒用有符号谓词（`200_u8 > 100_u8` 为假，改按提升目标选 Ult/Ugt）；除法恒用 SDiv 且 emitter 的 UDiv 也误映射到 SDiv（`200_u8 / 3_u8` 得 238，补 `intUDiv` 并按操作数选 UDiv）。语言前端的书写（类型名/字面量后缀）仍限 i32/i64/u8。

数组泛化（2026-11）：`SemaType.Array(elem)` 参数化（原 `ArrayI32` 单例），第一版元素为标量（i32/i64/u8/f64/bool/char）。对象模型不变（rt type_id 2 的 RT_BLOB 平铺），rt.c 新增 `rt_new_array(n, elem_size)` / `rt_len_es` / `rt_array_slot`（边界检查 + 元素地址）/ `rt_array_eq`（memcmp，对任意平铺标量成立）；下标读写从类型化的 `rt_i32_at` / `rt_i32_put` 改为 `rt_array_slot` 定址 + 编译器生成的类型化 load/store（f64 等宽度自然正确）。`array(n)` 经期望类型推断元素（无期望默认 `[]i32` 兼容既有代码），for-in / len / == / struct 字段同步泛化；旧 i32 函数族仅剩 rt.c 内部消费者（`rt_str_from_bytes` 等）。

函数值调用补全（2026-11）：lambda 字面量直接调用（`{ x: i32 -> x + k }(5)`，含 `f(1)(2)` 链式）与函数值字段调用（`b.f(3)`：UFCS 全局函数优先，未命中时读字段闭包间接调用）在 Check 放行——lowering 的函数值调用路径（`lowerExpr(callee)` 拆包 `rt_closure_fn`/`rt_closure_env` 后 `LowCallIndirect`）与 ANF 的 callee 原子化本就支持任意 callee 形态，两处拦截只在 Check。带非局部退出的 lambda 字面量直接调用仍被“不安全位置”检查拦截（callee 位 `safePosition=false`）。

正确性加固（2026-11）：`rt_clone` 对 `RT_CLOSURE` 改为 retain 共享（memcpy 克隆曾使两个闭包共享裸 env，任一 free 连带 free env，闭包作 failable var 参数即 double-free——ASan 定位，回归测试 `closureOwnershipIsCleanUnderAsan`）；表列访问 `LowSwitch` default 增加写零值防御块（行号不匹配不再读未初始化槽）；`Builder.finish` 区分 Unit（隐式 return 是合法自然结束）与非 Unit（断言失败，消灭静默补 unreachable）；struct 函数值字段调用给出定向 Unimplemented 诊断（此前误报“未定义的名字”）。

简洁性重构（2026-11，纯重构零行为变化）：非局部元数据改为程序级单遍扫描（`NlScan`：any / targets / needsSlot 三表，替代 nlHas 家族 + 每函数 lazy 的 `collectNlTargets`，消 O(N²)，节点覆盖一处维护）；rt 签名集中一张 `rtSigs` 表（`callRt` 按名查表，替代 30 处内联 `rtFun(...)`，与 rt.c 原型对照维护，print / `rt_new_i32_array` 一并统一）；inout 归并提取 `releaseInoutLocalRefs()`；常用常量 `zeroI32` / `oneI32` / `nlPendingGlobal` 共享。行数持平（集中化的表抵消散删），结构性收益：新 Core 节点只需在 `NlScan` 一处补扫描、rt 新函数只加一行表项。

Core 遍历的单一事实源（2026-11）：`src/core/CoreWalk.kt` 开放递归基类承载"节点 → 子节点"结构（求值顺序、含 LValue、已降级节点防御性访问）。已迁移：`CoreToLow.NlScan`、`CoreCheck`（152→91 行）、旧 emitter 的 RefWalker（105→8 行，已随其删除）。新增 Core 节点只改 `CoreWalk` 一处；新的分析 pass 应继承它，override 感兴趣的节点。不适用：变换 pass（Anf / LowerIf / LowerMatch / LowerCatch / LowerFor / FlattenBranches / Desugar，重建节点）与顺序敏感分析（`CoreFailOrder` 的顺序合并、`CoreLastUse` 的作用域解析、`CoreUniq`）；`LlvmEmitter.collectNode`（lambda 提升的业务逻辑与遍历交织）。

`lumos.ast` 的复用面分离（2026-11）：`Ast.kt` 拆为 `Ast.kt`（纯前端节点，仅 parse 构造 / Check / Desugar 消费，52 个声明）与 `Shared.kt`（去糖之后仍被 Core 及后端持有的词汇与声明，37 个：Color / BindKind / BinOp、TypeAst 族、SemaType、Symbol 族、FunDecl / StructDecl / variant / 表 enum / mark 声明族）。同包零 import 搅动。`Shared.kt` 是受控共享面——Core 化（`CoreFunction.decl` 摆脱前端 `FunDecl`、`semaOfTypeAst` 双轨收敛）完成前的债务清单就集中在这一个文件。

CoreToLow 按职责拆分（2026-11，2327 行单文件 → 7 个）：`CoreToLow.kt`（707 行：程序级状态、rtSigs、NlScan、lower 骨架、FunctionLowering 壳（字段 + run / runLambda + outer 成员转发层 + 工厂）、Builder、类型工具、Sig / LV 等数据壳）；扩展文件 `LowerExpr.kt`（748）、`LowerOwnership.kt`（383）、`LowerControl.kt`（374）、`LowerNonLocal.kt`（253）、`LowerLambda.kt`（224）、`LowerBuiltin.kt`（185）——均以 `fun CoreToLow.FunctionLowering.xxx` 双接收者扩展承载。注意：Kotlin 扩展函数访问 outer（CoreToLow）成员须经壳内的转发层；构造嵌套下降实例须经 `newLambdaLowering` / `newAdapterLowering` 工厂。

Core 化收尾（2026-11）：Core 节点不再引用 TypeAst / FunDecl——`CoreFunction` 自立（name / color / params（`CoreParam`，SemaType 类型，mark 参数在去糖时滤除）/ retType），`CoreLambdaExpr.params`、`CoreBindStmt`（删只写不读的 type 字段）、`CoreCastExpr`（删 target）同步收敛；Check 的解析结果经注入字段（`FunDecl.semaReturnType` / `semaParams`、`FieldDecl.sema`、`TableColumnDecl.sema`）流向后端，CoreToLow 的 `semaOfTypeAst` 双轨与 mark 名单判定删除。`lumos.ast` 根部（Shared.kt）只剩词汇与声明数据。

Core 变换 pass 的透传骨架合并（2026-11）：新增 `src/core/CoreRewrite.kt`（`CoreWalk` 的对偶——自底向上变换基类），承载全部节点的默认透传与 pre 语义（Anf 风格的 `前置语句 + 结果`、循环条件 / 分支条件 / 短路右侧的 pre 包回 BlockExpr、lambda 边界 tailPre 不外泄、`wrapPre` / `freshName` 公共件）。六个变换 pass 迁移为子类，只 override 业务分支（`else -> super` 保留透传）：LowerFor 159→85、FlattenBranches 102→65、LowerIf 322→71、LowerMatch 380→179、LowerCatch 383→198、Anf 320→266，净减约 580 行。新增 Core 节点只需补 `CoreWalk`（分析）与 `CoreRewrite`（变换）两处。分析类 pass 的遍历仍以 `CoreWalk` 为准。

`InlineLambda` pass（`ForceInline` 内联与块复制重写）属 P4 第二阶段。

已知边界：

- `CoreUniq` 的 uniqueCalls 调用特化未下降（skip 收敛后已不再需要它维持正确性，属优化项）。

其他：非局部退出、`for` 的 Low 层表示（当前已由 LowerFor 下降成 `while`）、向量下降、低层 IR 文本格式。

表 enum 列访问：列值编译期已知，按行号 `LowSwitch` 分派到各行块写入结果槽——name 列为静态字节全局（零分配），string 列在行块内构造新值（owned）；行名与列字符串字面量共享字符串全局。

## 目标

Low-level AST 位于 Core AST 和 LLVM IR 之间：

```text
Core AST -> Low-level AST -> LLVM IR
```

它应该是：

- 平台无关，但已经非常接近 LLVM IR；
- 控制流已经显式化成基本块、块参数和终结符；
- 闭包、环境、所有权、调用约定已经显式化；
- 不再包含 `for` / `if` / `match` / `or` / lambda 等语言级构造；
- 不包含宏、SDL、名字解析、类型推断等高层次信息。

LLVM emitter 应该只做机械翻译，不再做语义决策。

## 与 Core AST 的边界

Core AST 保留：

- 语言语义和已经确定的类型；
- 结构化分支 `CoreMultiBranch`；
- 带目标帧的退出 `CoreExitStmt`；
- 显式捕获的 lambda 元数据（`CoreCapture` / `frameId` / `inlinePolicy`）；
- 所有权和失败顺序分析结果。

Low-level AST 负责：

- 闭包转换 / lambda lifting；
- 环境结构体布局和访问；
- 基本块、块参数、终结符；
- `CoreExitStmt` 到显式控制流或传播逻辑的下降；
- 显式的 retain / release / clone / COW；
- 强制内联和跨帧退出的目标重写。

## 最小节点草案

节点基本按此草案落地（`src/ast/low/LowAst.kt`；另有 `LowFuncRef` / `LowGlobalRef` / `LowConstString` 等实现中补充的节点，向量族已定义、暂无下降方）。

### 类型

```kotlin
sealed interface LowType

/** 任意宽度标量整数；符号性在操作和转换里，不在类型里。 */
data class LowInt(val width: Int) : LowType
val LowI1 = LowInt(1)
val LowI8 = LowInt(8)
val LowI32 = LowInt(32)
val LowI64 = LowInt(64)

/** 浮点也保留宽度，方便以后 f16 / f32 / f64。 */
data class LowFloat(val width: Int) : LowType
val LowF32 = LowFloat(32)
val LowF64 = LowFloat(64)

data class LowPtr(val pointee: LowType?) : LowType
data class LowStruct(val name: String, val fields: List<LowType>) : LowType
data class LowArray(val elem: LowType, val size: Int) : LowType
data class LowFunc(val params: List<LowType>, val ret: LowType?) : LowType

/** Result 的结构化表示：tag / ok / err 三个字段。 */
data class LowResult(val ok: LowType, val err: LowType) : LowType

/** 向量：iN*M 即 LowVector(LowInt(N), M)。 */
data class LowVector(
    val elem: LowType,
    val lanes: Int,
    /** 预留给 LLVM <vscale x M x T>。 */
    val scalable: Boolean = false,
) : LowType
```

说明：

- 不在这里做 flat / boxed 选择，Core 阶段已经决定并写入类型描述。
- 指针没有 LLVM 那样的 pointee 类型要求，但草案仍保留可选 pointee 方便校验。
- `iN` / `uN` 的符号性不放在类型上，和 LLVM IR 一致；`Add` / `Sub` / `Mul` 这类不区分符号的操作不需要复制。
- `bool` 标量是 `LowI1`，掩码向量是 `LowVector(LowI1, M)`。

### 整数符号性与操作

```kotlin
enum class Signedness { Signed, Unsigned }

enum class LowBinOp {
    Add, Sub, Mul,
    SDiv, UDiv,
    SRem, URem,
    Shl, LShr, AShr,
    And, Or, Xor,
}

enum class LowCmpPred {
    Eq, Ne,
    Slt, Sle, Sgt, Sge,
    Ult, Ule, Ugt, Uge,
}

enum class LowCastKind {
    Trunc,
    ZExt,
    SExt,
    BitCast,
    SIToFP,
    UIToFP,
    FPToSI,
    FPToUI,
}
```

布局和 ABI 提升由 `LowInt(width)` 推导，不写死在类型里：

```kotlin
data class LowIntLayout(
    val storageBytes: Int,
    val align: Int,
)
```

### 模块 / 函数 / 基本块

```kotlin
data class LowModule(
    val globals: List<LowGlobal>,
    val functions: List<LowFunction>,
)

data class LowFunction(
    val name: String,
    val params: List<LowParam>,
    val ret: LowType?,
    val frameId: Int?,          // 对应 Core 的函数帧或 lambda 帧
    val blocks: List<LowBlock>,
    val isClosureBody: Boolean,
)

data class LowParam(
    val name: String,
    val type: LowType,
    val ownership: Ownership,
)

enum class Ownership { Owned, Borrowed, Inout }

data class LowBlock(
    val label: String,
    val params: List<LowParam>, // SSA 块参数
    val instructions: List<LowInst>,
    val terminator: LowTerminator,
)
```

### 值 / 指令

值采用 SSA 表示，块参数代替 phi：

```kotlin
sealed interface LowValue
data class LowTemp(val id: Int, val type: LowType) : LowValue
data class LowParamRef(val index: Int, val type: LowType) : LowValue

/** 第一版只覆盖 width <= 64。 */
data class LowConstInt(val value: Long, val type: LowInt) : LowValue
data class LowConstFloat(val value: Double, val type: LowFloat) : LowValue

/** width > 64 的常量预留；bits 低位在前。 */
data class LowConstWide(val bits: List<Int>, val type: LowInt) : LowValue

data class LowConstNull(val type: LowType) : LowValue
data object LowUnitValue : LowValue
```

指令：

```kotlin
sealed interface LowInst

/** 只在需要取地址、可变参数、var/mut 参数或环境字段时使用。 */
data class LowAlloca(val result: LowTemp, val type: LowType, val name: String?) : LowInst
data class LowLoad(val result: LowTemp, val ptr: LowValue, val type: LowType, val align: Int? = null) : LowInst
data class LowStore(val ptr: LowValue, val value: LowValue, val align: Int? = null) : LowInst
data class LowGep(val result: LowTemp, val base: LowValue, val indices: List<LowValue>) : LowInst

data class LowBin(val result: LowTemp, val op: LowBinOp, val left: LowValue, val right: LowValue) : LowInst
data class LowCmp(val result: LowTemp, val pred: LowCmpPred, val left: LowValue, val right: LowValue) : LowInst
data class LowCast(val result: LowTemp, val value: LowValue, val to: LowType) : LowInst
data class LowSelect(val result: LowTemp, val cond: LowValue, val thenValue: LowValue, val elseValue: LowValue) : LowInst

data class LowCall(
    val result: LowTemp?,
    val callee: LowValue,
    val args: List<LowValue>,
) : LowInst

data class LowCallIndirect(
    val result: LowTemp?,
    val fn: LowValue,
    val env: LowValue?,          // 闭包调用时的环境
    val args: List<LowValue>,
) : LowInst

/** 闭包创建：分配环境、保存捕获、写入函数指针和 drop 函数。 */
data class LowClosureCreate(
    val result: LowTemp,
    val fn: LowValue,
    val captures: List<LowCaptureStore>,
    val dropFn: LowValue?,
) : LowInst

data class LowCaptureStore(
    val value: LowValue,
    val type: LowType,
    val ownership: Ownership,
)

/** 环境读取 / 写入；闭包体内访问捕获或 nl 字段。 */
data class LowEnvLoad(val result: LowTemp, val env: LowValue, val index: Int, val type: LowType) : LowInst
data class LowEnvStore(val env: LowValue, val index: Int, val value: LowValue) : LowInst

data class LowRetain(val value: LowValue, val type: LowType) : LowInst
data class LowRelease(val value: LowValue, val type: LowType) : LowInst
data class LowClone(val result: LowTemp, val value: LowValue, val type: LowType) : LowInst
data class LowCow(val result: LowTemp, val ptr: LowValue, val type: LowType) : LowInst

/** 逐元素算术；符号性仍在 op 里。 */
data class LowVectorBin(
    val result: LowTemp,
    val op: LowBinOp,
    val left: LowValue,
    val right: LowValue,
    val type: LowVector,
) : LowInst

/** 逐元素比较，结果通常是 i1 向量掩码。 */
data class LowVectorCmp(
    val result: LowTemp,
    val pred: LowCmpPred,
    val left: LowValue,
    val right: LowValue,
    val type: LowVector,
) : LowInst

data class LowVectorSelect(
    val result: LowTemp,
    val cond: LowValue,
    val thenValue: LowValue,
    val elseValue: LowValue,
    val type: LowVector,
) : LowInst

data class LowVectorSplat(
    val result: LowTemp,
    val scalar: LowValue,
    val type: LowVector,
) : LowInst

data class LowVectorExtract(
    val result: LowTemp,
    val vector: LowValue,
    val index: Int,
) : LowInst

data class LowVectorInsert(
    val result: LowTemp,
    val vector: LowValue,
    val scalar: LowValue,
    val index: Int,
) : LowInst

data class LowVectorShuffle(
    val result: LowTemp,
    val left: LowValue,
    val right: LowValue,
    /** 负数可以表示 undef。 */
    val mask: List<Int>,
    val type: LowVector,
) : LowInst

enum class LowVectorReduceKind { Add, Mul, Min, Max, And, Or, Xor }

data class LowVectorReduce(
    val result: LowTemp,
    val vector: LowValue,
    val kind: LowVectorReduceKind,
) : LowInst

data class LowVectorCast(
    val result: LowTemp,
    val value: LowValue,
    val from: LowVector,
    val to: LowVector,
    val kind: LowCastKind,
) : LowInst
```

向量内存访问直接复用带 `align` 的 `LowLoad` / `LowStore`。

第一版可以先只支持一部分，例如：

- `Alloca` / `Load` / `Store` / `Gep`
- `Call` / `CallIndirect`
- `ClosureCreate` / `EnvLoad`
- `Retain` / `Release`
- 常量、算术、比较、分支

### 终结符

```kotlin
sealed interface LowTerminator

data class LowBr(val dest: String, val args: List<LowValue>) : LowTerminator
data class LowCondBr(
    val cond: LowValue,
    val thenBlock: String,
    val thenArgs: List<LowValue>,
    val elseBlock: String,
    val elseArgs: List<LowValue>,
) : LowTerminator

data class LowSwitch(
    val value: LowValue,
    val cases: List<Pair<Long, String>>,
    val default: String,
) : LowTerminator

data class LowReturn(val value: LowValue?) : LowTerminator
data object LowUnreachable : LowTerminator
```

约束：

- 每个 `LowBlock` 必须以终结符结束。
- 正常控制流的分支必须显式传块参数。
- 不允许隐式 fallthrough。

## 向量类型策略

向量作为 Low-level 的一等值类型，目标是保留足够的语义给 LLVM 做本机 SIMD 选择：

- `iN*M` -> `LowVector(LowInt(N), M)`。
- `f32*4` -> `LowVector(LowF32, 4)`。
- 掩码 -> `LowVector(LowI1, M)`。
- 指针向量先预留 `LowVector(LowPtr(...), M)`，对象向量的所有权规则以后单独定。
- `scalable` 预留 LLVM 的 `<vscale x M x T>`，第一版固定 `lanes`。

分工建议：

- Standard / Core 负责向量语义、逐元素规则、splat、掩码、归约和 shuffle 的表达。
- Core -> Low 保留向量操作，不提前手工标量化。
- LLVM 负责本机 SIMD 选择；对不支持或不友好的宽度 / lane 数，先让 LLVM legalize。
- 如果以后需要控制本机宽度，再加一个 late `LegalizeVectors` pass，不要把它塞进类型系统。

## 闭包转换方案

Core 中的：

```kotlin
data class CoreLambdaExpr(
    val frameId: Int,
    val captures: List<CoreCapture>,
    val exitTarget: FunctionFrame?,
    val hasNonLocalExit: Boolean,
    val inlinePolicy: InlinePolicy,
    ...
)
```

在 Core -> Low-level 阶段会变成：

1. 一个独立的低层函数：
   ```text
   lambda_7(env: ptr, x: i32) -> i32
   ```
2. 一个环境结构体：
   ```text
   LambdaEnv_7 {
     nl: ptr?,        // 有非局部退出时才有
     cap_n: i32,
     cap_s: ptr,
     ...
   }
   ```
3. 调用点：
   - `ClosureCreate` 分配环境并 retain 捕获对象；
   - `CallIndirect` 或 `ClosureCall` 传环境调用。

`exitTarget` 和 `hasNonLocalExit` 决定是否在环境中放入 `nl` 字段，以及非局部退出时写哪个目标帧。

## `CoreExitStmt` 的下降

Core 中退出是：

```kotlin
CoreExitStmt(target: CoreFrameRef, effect: ExitEffect, value)
```

到 Low-level 时有两条路：

### 未内联

- 目标是当前具名函数：
  - `Success` -> `RETURN value` 或返回 Result；
  - `Fail` -> 构造 `Result::err` 后 `RETURN`。
- 目标是最近具名函数，但当前在 lambda 内：
  - 写目标帧的 `pending` / `value` / `ok`；
  - `RETURN` 当前 lambda 的零值；
  - 调用点检查 pending 并沿调用链传播。
- 目标是当前 lambda：
  - `Success` -> 返回当前 lambda 的返回值；
  - `Fail` -> 目前不合法。

### 强制内联 / 跨 lambda 返回

在 CFG 层有一个 `InlineLambda` pass：

- 复制 lambda 体基本块；
- 分配新的块标签；
- 把 `leave` 的目标改成调用点的 continuation 块；
- 把指向被内联帧的 `return` / `fail` 改成对目标 exit block 的 `LowBr`；
- 如果目标帧没有被内联，仍然走非局部传播。

`InlinePolicy.ForceInline` 的 lambda 必须内联，否则报错。

## 所有权与清理

Core 的 `CoreLastUse` / `CoreUniq` / `CoreFailOrder` 已经把：

- move 位点
- skip 的 COW 点
- unique 调用
- 失败回滚压力

写入 Core 节点。Core -> Low-level 阶段把它们变成显式的：

- `LowRetain`
- `LowRelease`
- `LowClone`
- `LowCow`
- 失败路径上的 release / 写回

这样 LLVM emitter 只需要按顺序翻译。

## 迁移策略

不建议一次性重写 emitter。推荐分阶段：

1. 先定义 Low-level AST 和 `CoreToLow` pass 的接口。
2. 优先下降已经稳定的部分：
   - 标量和基本运算；
   - `CoreMultiBranch` -> 基本块；
   - `CoreExitStmt` -> 终结符 / 传播。
3. 再下降闭包：
   - `ClosureCreate` / 环境布局 / `CallIndirect`；
   - 非局部出口帧。
4. 然后添加 `InlineLambda` pass。
5. 最后新增 `LowToLlvm` emitter，替换现有直接消费 Core 的 emitter。
6. 在完全等价前，保留现有 emitter 作为回退路径。

## 待决问题

- 值表示：是否全面 SSA + 块参数，还是仅对地址无关值使用 SSA，其余走 alloca。
- `var` / `mut` 参数：Low-level 是否用显式指针参数，还是保留 inout 标记到 emitter。
- 闭包对象表示：继续使用运行时 `RT_CLOSURE`，还是在 Low-level 直接展开为 `{ fn, env, drop }` 结构体。
- 非局部退出的传播：是保留全局 pending 标志，还是改成每帧显式返回状态。
- `InlineLambda` 放在 CFG 之后是否足够处理跨多层退出，还是需要在 Core 层先做部分帧消除。
- 是否允许 Low-level 仍然调用运行时函数（`rt_retain` / `rt_release` 等），还是全部展开成显式原语。
- 向量 legalize：完全交给 LLVM，还是增加 late `LegalizeVectors` pass 处理本机宽度 / lane 数。
- 向量 ABI：参数按寄存器还是按内存传递；`align` 是显式还是推断。
- 对象 / 指针向量：所有权和引用计数语义如何定义，还是第一版直接禁止。
