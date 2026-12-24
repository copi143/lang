package lumos.sema

/**
 * 泛型 struct(设计见 docs/core-revision.md §15.6 P2):
 *
 * - 声明 `struct Box[T] { item: T }` 注册为模板(字段符号化解析,T → Var);
 * - 类型位/构造位出现 `Box[i32]` 时**实例化**:字段 sema 按 (T→i32) 替换,
 *   以修饰名 `Box$i32` 生成的具体 StructDecl 注入 structs 表与最终
 *   program.decls——Layout/下降/rt 槽全部按既有具体 struct 通道工作，零改动;
 * - struct **全单态化**(不做对象域擦除):字段需要精确类型(Box[string].item
 *   就是 string);泛型函数才做域擦除(参数只是流过)。
 */

import lumos.ast.*
import lumos.shared.diag.Category
import lumos.shared.diag.Span

/** struct 实例化修饰名：按具体类型键(非域归约;注入性编码见 mangleTypeKey)。 */
internal fun mangleStruct(name: String, args: List<SemaType>): String =
    "${name}$${args.joinToString("$") { mangleTypeKey(it) }}"

/** 实例化泛型 struct:字段 sema 替换、具体声明入表；同一实参集只生成一次。 */
internal fun Check.instantiateStruct(decl: StructDecl, args: List<SemaType>, span: Span): SemaType {
    if (args.any { it is SemaType.PhaseInt }) {
        diagnostics.error(Category.Unimplemented, span, "编译期整数不能作为泛型 struct 类型实参，请先物化为定宽整数")
        return SemaType.Error
    }
    val mangled = mangleStruct(decl.name, args)
    if (mangled !in structs) {
        // 自足实例化：签名解析可能早于 checkDecls 的模板符号化——缺 sema 就地补
        // (T → Var),使实例化顺序无关。
        if (decl.fields.any { it.sema == null }) {
            val saved = genericTypeParams
            genericTypeParams = decl.genericParams.toSet()
            try {
                decl.fields.forEach { if (it.sema == null) it.sema = resolveType(it.type) }
            } finally {
                genericTypeParams = saved
            }
        }
        val binding = decl.genericParams.zip(args).toMap()
        val fields = decl.fields.map { f ->
            val sema = f.sema?.let { substituteVars(it, binding) } ?: SemaType.Error
            // 具体字段域校验(与普通 struct 同款):所有数值类型/char/bool 平等合法;
            // 模板符号化检查放过的不可表示类型在此点名,而不是下沉后炸内部错误。
            val scalarOk = sema == SemaType.Char || sema == SemaType.Bool || sema == SemaType.Tribool || sema is SemaType.Bits ||
                sema is SemaType.Opaque
            if (sema != SemaType.Error && !scalarOk && !sema.isObjType) {
                diagnostics.error(
                    Category.Unimplemented, f.span,
                    "泛型实例 ${decl.name}[${args.joinToString(", ") { TypeDisplay.type(it) }}] 的字段 ${f.name} 类型(${TypeDisplay.type(sema)})超出当前字段域(数值类型/char/bool 或对象)",
                )
            }
            FieldDecl(f.name, f.type, f.span, sema)
        }
        val inst = StructDecl(mangled, fields, span, identity = decl.identity)
        structInstantiations[mangled] = inst
        structs[mangled] = StructSymbol(mangled, fields, identity = decl.identity).also { it.declSpan = decl.span }
    }
    return SemaType.Struct(mangled)
}

/** 解析类型实参列表并实例化;实参含 Var(泛型体内引用泛型 struct)第一版点名。 */
internal fun Check.instantiateStructByAst(decl: StructDecl, args: List<TypeAst>, span: Span): SemaType {
    val resolved = args.map { resolveType(it) }
    if (resolved.any { containsVar(it) }) {
        diagnostics.error(
            Category.Type, span,
            "泛型 struct 的类型实参暂不能包含类型参数(泛型体内的实例化待后续支持)",
        )
        return SemaType.Error
    }
    if (resolved.size != decl.genericParams.size) {
        diagnostics.error(
            Category.Type, span,
            "${decl.name} 期望 ${decl.genericParams.size} 个类型实参,得到 ${resolved.size}",
        )
        return SemaType.Error
    }
    return instantiateStruct(decl, resolved, span)
}
