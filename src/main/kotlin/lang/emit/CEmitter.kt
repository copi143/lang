package lang.emit

import lang.ast.*
import lang.sema.Uniq
import lang.sema.unwrapTypeAst

class CEmitter(
    private val program: Program,
    private val analysis: Uniq.Result,
    private val moves: Set<NameExpr> = emptySet(),
    private val failPlans: Map<FunDecl, lang.sema.FailOrder.Plan> = emptyMap(),
    private val flat: Set<String> = emptySet(),
    private val flatEnums: Set<String> = emptySet(),
) {
    private enum class Repr { I32, I64, U8, F64, Bool, Char, Obj, Unit, Res, Flat }

    private val body = StringBuilder()
    private var tmp = 0
    private val structFields = linkedMapOf<String, List<Pair<String, Repr>>>()
    private val structIds = mutableMapOf<String, Int>()
    private val enumNames = mutableSetOf<String>()
    private val enumNFields = mutableMapOf<String, Int>()
    private val variantInfo = mutableMapOf<String, Triple<String, Int, Boolean>>()
    private val constI32 = mutableMapOf<String, Long>()
    private val funDecls = mutableMapOf<String, FunDecl>()
    private val markNames = mutableSetOf<String>()
    private val resultStructs = linkedMapOf<String, Pair<SemaType, SemaType>>()
    private val indentStack = ArrayDeque<String>().apply { add("") }
    private val scope = ArrayDeque<MutableList<Pair<String, Repr>>>()
    private var currentFun: FunDecl? = null
    private var failable = false
    private var varObjParams = listOf<String>()
    private var varScalarParams = listOf<String>()
    private var varFlatParams = listOf<String>()
    private var currentAssign: AssignStmt? = null
    private var curAnalysis: Uniq.FnAnalysis = Uniq.FnAnalysis(emptySet(), emptySet())

    private fun needCow(): Boolean = currentAssign !in curAnalysis.skip

    fun emit(): String {
        collect()
        for (decl in program.decls) {
            if (decl is FunDecl) {
                val cloneEntry = failableOf(decl) && failPlans[decl]?.violation != false
                emitFun(decl, cName(decl.name), analysis.normal.getValue(decl), cloneEntry)
                analysis.unique[decl]?.let { emitFun(decl, cNameUq(decl.name), it, cloneAtEntry = false) }
            }
        }
        emitCMain()
        val rt = CEmitter::class.java.getResource("/runtime/rt.c")!!.readText()
        return rt + "\n" + prototypes() + "\n" + body
    }

    private fun collect() {
        var id = 100
        for (decl in program.decls) {
            when (decl) {
                is StructDecl -> {
                    structFields[decl.name] = decl.fields.map { it.name to repr(it.type) }
                    structIds[decl.name] = id++
                }
                is EnumDecl -> {
                    val n = if (decl.variants.any { it.payload != null }) 2 else 1
                    enumNames += decl.name
                    enumNFields[decl.name] = n
                    structIds[decl.name] = id++
                    decl.variants.forEachIndexed { i, v ->
                        variantInfo[v.name] = Triple(decl.name, i, v.payload != null)
                    }
                }
                is DefConstDecl -> {
                    val v = decl.value
                    if (v is IntLit) constI32[decl.name] = v.value
                }
                is FunDecl -> {
                    funDecls[decl.name] = decl
                    orParts(decl.returnType)?.let { resName(it.first, it.second) }
                }
                is MarkDecl -> markNames += decl.name
                else -> Unit
            }
        }
    }

    private fun prototypes(): String = buildString {
        for ((name, fields) in structFields) {
            if (name !in flat) continue
            append("typedef struct $name {\n")
            for ((fname, r) in fields) append("    ${scalarC(r)} $fname;\n")
            append("} $name;\n")
        }
        for ((name, parts) in resultStructs) {
            val (ok, err) = parts
            append("typedef struct $name {\n")
            append("    int32_t ok;\n")
            append("    ${resFieldC(ok)} value;\n")
            append("    ${resFieldC(err)} error;\n")
            append("} $name;\n")
        }
        for (decl in program.decls.filterIsInstance<FunDecl>()) {
            append(funSig(decl, cName(decl.name))).append(";\n")
            if (analysis.unique.containsKey(decl)) {
                append(funSig(decl, cNameUq(decl.name))).append(";\n")
            }
        }
    }

    private fun funSig(decl: FunDecl, cname: String): String {
        val ret = cType(decl.returnType)
        val kept = decl.params.filter { !isMark(it.type) }
        val params = if (kept.isEmpty()) "void" else
            kept.joinToString(", ") { paramC(it) }
        return "$ret $cname($params)"
    }

    private fun isMark(ast: TypeAst?): Boolean = when (ast) {
        is ParenType -> isMark(ast.inner)
        is NamedType -> ast.name in markNames
        else -> false
    }

    private fun isMark(ty: SemaType): Boolean = ty is SemaType.Mark

    private fun paramC(p: Param): String = when {
        isVarObj(p) -> "Obj** p_${p.name}"
        isVarFlat(p) -> "${cType(p.type)}* p_${p.name}"
        isVarScalar(p) -> "${cType(p.type)}* p_${p.name}"
        else -> "${cType(p.type)} ${local(p.name)}"
    }

    private fun isInout(p: Param): Boolean =
        p.kind == BindKind.Var || p.kind == BindKind.Mut

    private fun isVarObj(p: Param): Boolean =
        isInout(p) && repr(p.type) == Repr.Obj

    private fun isVarFlat(p: Param): Boolean =
        isInout(p) && repr(p.type) == Repr.Flat

    private fun isVarScalar(p: Param): Boolean {
        if (!isInout(p)) return false
        val r = repr(p.type)
        return r != Repr.Obj && r != Repr.Unit && r != Repr.Res && r != Repr.Flat
    }

    private fun emitCMain() {
        val main = funDecls["main"] ?: return
        line("int main(void) {")
        indent {
            when (repr(main.returnType)) {
                Repr.I32, Repr.I64, Repr.U8, Repr.F64, Repr.Char -> line("return (int)${cName("main")}();")
                Repr.Unit -> {
                    line("${cName("main")}();")
                    line("return 0;")
                }
                Repr.Flat -> {
                    line("${cName("main")}();")
                    line("return 0;")
                }
                Repr.Obj -> {
                    line("Obj* r = ${cName("main")}();")
                    line("rt_release(r);")
                    line("return 0;")
                }
                Repr.Bool -> line("return ${cName("main")}() ? 0 : 1;")
                Repr.Res -> line("return ${cName("main")}().ok ? 0 : 1;")
            }
        }
        line("}")
    }

    private fun failableOf(decl: FunDecl): Boolean = orParts(decl.returnType) != null

    private fun emitFun(decl: FunDecl, cname: String, fnAnalysis: Uniq.FnAnalysis, cloneAtEntry: Boolean) {
        currentFun = decl
        curAnalysis = fnAnalysis
        failable = failableOf(decl)
        varObjParams = decl.params.filter { isVarObj(it) }.map { it.name }
        varScalarParams = decl.params.filter { isVarScalar(it) }.map { it.name }
        varFlatParams = decl.params.filter { isVarFlat(it) }.map { it.name }
        line("${funSig(decl, cname)} {")
        indent {
            scope.clear()
            scope.add(mutableListOf())
            for (p in decl.params.filter { isVarObj(it) }) {
                when {
                    failable && cloneAtEntry -> line("Obj* ${local(p.name)} = rt_clone(*p_${p.name});")
                    else -> line("Obj* ${local(p.name)} = rt_retain(*p_${p.name});")
                }
            }
            for (p in decl.params.filter { isVarFlat(it) }) {
                line("${cType(p.type)} ${local(p.name)} = *p_${p.name};")
            }
            for (p in decl.params.filter { isVarScalar(it) }) {
                line("${cType(p.type)} ${local(p.name)} = *p_${p.name};")
            }
            emitBlock(decl.body, isFunBody = true)
            if (!alwaysReturns(decl.body)) {
                writebackVarParams(success = true)
                releaseFrame(scope.last())
            }
        }
        line("}")
        line("")
        currentFun = null
        curAnalysis = Uniq.FnAnalysis(emptySet(), emptySet())
        varObjParams = emptyList()
        varScalarParams = emptyList()
        varFlatParams = emptyList()
        failable = false
    }

    private fun emitBlock(block: Block, isFunBody: Boolean = false) {
        for (stmt in block.stmts) emitStmt(stmt)
        if (!isFunBody && !alwaysReturns(block)) releaseFrame(scope.last())
    }

    private fun emitStmt(stmt: Stmt) {
        when (stmt) {
            is BindStmt -> {
                if (isMark(stmt.value.type)) return
                val rhs = emitExpr(stmt.value, own = true)
                line("${cType(stmt.value.type)} ${local(stmt.name)} = ${rhs.code};")
                scope.last() += stmt.name to rhs.repr
            }
            is AssignStmt -> emitAssign(stmt)
            is IfStmt -> {
                val c = emitExpr(stmt.cond, own = true)
                line("if (${c.code}) {")
                indent {
                    scope.addLast(mutableListOf())
                    emitBlock(stmt.thenBlock)
                    scope.removeLast()
                }
                line("} else {")
                indent {
                    if (stmt.elseBlock != null) {
                        scope.addLast(mutableListOf())
                        emitBlock(stmt.elseBlock)
                        scope.removeLast()
                    }
                }
                line("}")
            }
            is WhileStmt -> {
                line("for (;;) {")
                indent {
                    val c = emitExpr(stmt.cond, own = true)
                    line("if (!(${c.code})) break;")
                    scope.addLast(mutableListOf())
                    emitBlock(stmt.body)
                    scope.removeLast()
                }
                line("}")
            }
            is ForStmt -> {
                if (stmt.end != null) {
                    val lo = emitExpr(stmt.start, own = true)
                    val hi = emitExpr(stmt.end, own = true)
                    line("int32_t ${local(stmt.name)};")
                    line("for (${local(stmt.name)} = ${lo.code}; ${local(stmt.name)} < ${hi.code}; ${local(stmt.name)}++) {")
                    indent {
                        scope.addLast(mutableListOf())
                        emitBlock(stmt.body)
                        scope.removeLast()
                    }
                    line("}")
                } else {
                    val xs = emitExpr(stmt.start, own = true)
                    val i = "t${tmp++}"
                    val isStr = stmt.start.type == SemaType.Str
                    val lenFn = if (isStr) "rt_str_len" else "rt_len"
                    val atFn = if (isStr) "rt_str_at" else "rt_i32_at"
                    val elemC = if (isStr) "uint8_t" else "int32_t"
                    line("int32_t $i;")
                    line("$elemC ${local(stmt.name)};")
                    line("for ($i = 0; $i < $lenFn(${xs.code}); $i++) {")
                    indent {
                        line("${local(stmt.name)} = ($elemC)$atFn(${xs.code}, $i);")
                        scope.addLast(mutableListOf())
                        emitBlock(stmt.body)
                        scope.removeLast()
                    }
                    line("}")
                    if (xs.repr == Repr.Obj) line("rt_release(${xs.code});")
                }
            }
            is ReturnStmt -> {
                val v = stmt.value?.let { emitExpr(it, own = true) }
                emitExit(ok = true, v, stmt.value?.type ?: SemaType.Unit)
            }
            is BreakStmt -> line("break;")
            is ExprStmt -> emitExpr(stmt.expr, own = true)
            is UnsupportedStmt -> Unit
        }
    }

    private fun emitExit(ok: Boolean, v: V?, valueTy: SemaType) {
        val parts = currentFun?.returnType?.let { orParts(it) }
        if (parts != null) {
            val rn = resName(parts.first, parts.second)
            val t = "t${tmp++}"
            line("$rn $t;")
            if (ok) {
                if (valueTy is SemaType.Or) line("$t = ${v!!.code};")
                else {
                    line("$t.ok = 1;")
                    if (v != null && parts.first != SemaType.Unit) line("$t.value = ${v.code};")
                }
                writebackVarParams(success = true)
            } else {
                line("$t.ok = 0;")
                if (v != null) line("$t.error = ${v.code};")
                writebackVarParams(success = false)
            }
            releaseAll()
            line("return $t;")
        } else {
            writebackVarParams(success = true)
            releaseAll()
            if (v == null) line("return;") else line("return ${v.code};")
        }
    }

    private fun writebackVarParams(success: Boolean) {
        for (name in varObjParams) {
            val v = local(name)
            val p = "p_$name"
            when {
                failable && !success -> line("rt_release($v);")
                failable && success -> {
                    line("rt_release(*$p);")
                    line("*$p = $v;")
                }
                else -> line("if (*$p != $v) { rt_release(*$p); *$p = $v; } else { rt_release($v); }")
            }
        }
        if (!failable || success) {
            for (name in varFlatParams) {
                line("*p_$name = ${local(name)};")
            }
            for (name in varScalarParams) {
                line("*p_$name = ${local(name)};")
            }
        }
    }

    private fun emitAssign(stmt: AssignStmt) {
        currentAssign = stmt
        when (val t = stmt.target) {
            is NameLValue -> {
                val v = emitExpr(stmt.value, own = true)
                if (v.repr == Repr.Obj) line("rt_release(${local(t.name)});")
                line("${local(t.name)} = ${v.code};")
            }
            is FieldLValue -> {
                val root = rootNameLValue(t)
                if (isFlatRoot(root)) {
                    val v = emitExpr(stmt.value, own = true)
                    line("${local(root.name)}.${t.field} = ${v.code};")
                    return
                }
                if (rootKind(root) == BindKind.Var && needCow()) {
                    line("${local(root.name)} = rt_cow(${local(root.name)});")
                }
                val v = emitExpr(stmt.value, own = true)
                val (recv, index, fieldRepr) = fieldPath(t)
                val mixed = mixedStruct(root)
                when (fieldRepr) {
                    Repr.I32, Repr.Bool ->
                        if (mixed) line("rt_set_slot_i32($recv, $index, ${v.code});")
                        else line("rt_set_i32_field($recv, $index, ${v.code});")
                    Repr.Obj -> {
                        line("rt_set_slot_obj($recv, $index, ${v.code});")
                        line("rt_release(${v.code});")
                    }
                    else -> error("不支持的字段类型")
                }
            }
            is IndexLValue -> {
                val arr = emitArrayForIndex(t.receiver)
                val idx = emitExpr(t.index, own = true)
                val v = emitExpr(stmt.value, own = true)
                val put = if (indexedType(t.receiver) == SemaType.Str) "rt_str_put" else "rt_i32_put"
                line("$put($arr, ${idx.code}, ${v.code});")
            }
            else -> Unit
        }
    }

    private fun isFlatRoot(root: NameLValue): Boolean =
        (root.symbol?.type as? SemaType.Struct)?.name in flat

    private fun mixedStruct(root: NameLValue): Boolean {
        val ty = root.symbol?.type as? SemaType.Struct ?: return false
        return structFields[ty.name]!!.any { it.second == Repr.Obj }
    }

    private fun emitArrayForIndex(lv: LValue): String = when (lv) {
        is NameLValue -> {
            if (rootKind(lv) == BindKind.Var && needCow()) {
                line("${local(lv.name)} = rt_cow(${local(lv.name)});")
            }
            local(lv.name)
        }
        is FieldLValue -> {
            val root = rootNameLValue(lv)
            if (rootKind(root) == BindKind.Var && needCow()) {
                line("${local(root.name)} = rt_cow(${local(root.name)});")
            }
            val (_, index, _) = fieldPath(lv)
            val t = "t${tmp++}"
            if (rootKind(root) == BindKind.Var) {
                line("Obj* $t = rt_cow_slot(${local(root.name)}, $index);")
            } else {
                line("Obj* $t = rt_slot_obj(${local(root.name)}, $index);")
            }
            t
        }
        else -> error("不支持的下标左值")
    }

    private fun indexedType(lv: LValue): SemaType = when (lv) {
        is NameLValue -> lv.symbol!!.type
        is FieldLValue -> {
            val root = rootNameLValue(lv)
            val st = root.symbol!!.type as SemaType.Struct
            val fields = structFields[st.name]!!
            val i = fields.indexOfFirst { it.first == lv.field }
            if (fields[i].second == Repr.Obj) {
                val decl = program.decls.filterIsInstance<StructDecl>().find { it.name == st.name }!!
                val ast = decl.fields.find { it.name == lv.field }!!.type
                when {
                    ast is BuiltinType && ast.name == "string" -> SemaType.Str
                    ast is NamedType && ast.name == "string" -> SemaType.Str
                    ast is SliceType -> SemaType.ArrayI32
                    else -> SemaType.ArrayI32
                }
            } else SemaType.I32
        }
        else -> SemaType.ArrayI32
    }

    private fun rootNameLValue(lv: LValue): NameLValue = when (lv) {
        is NameLValue -> lv
        is FieldLValue -> rootNameLValue(lv.receiver)
        is IndexLValue -> rootNameLValue(lv.receiver)
        else -> error("unsupported lvalue")
    }

    private fun rootKind(lv: NameLValue): BindKind = when (val s = lv.symbol) {
        is LocalSymbol -> s.kind
        is ParamSymbol -> s.kind
        else -> BindKind.Val
    }

    private fun fieldPath(lv: FieldLValue): Triple<String, Int, Repr> {
        val recvLv = lv.receiver as? NameLValue ?: error("第一版只支持 x.field 赋值")
        val structName = (recvLv.symbol!!.type as SemaType.Struct).name
        val fields = structFields[structName]!!
        val index = fields.indexOfFirst { it.first == lv.field }
        return Triple(local(recvLv.name), index, fields[index].second)
    }

    private fun emitExpr(expr: Expr, own: Boolean): V = when (expr) {
        is IntLit -> intLitV(expr)
        is BoolLit -> V(if (expr.value) "1" else "0", Repr.Bool)
        is CharLit -> V("${expr.value}u", Repr.Char)
        is FloatLit -> V(expr.value.toString(), Repr.F64)
        is StringLit -> emitStrLit(expr)
        is CastExpr -> {
            val inner = emitExpr(expr.inner, own = true)
            val to = expr.type
            V("((${cType(to)})(${inner.code}))", repr(to))
        }
        is NameExpr -> nameExpr(expr, own)
        is GroupExpr -> emitExpr(expr.inner, own)
        is UnaryMinus -> {
            val inner = emitExpr(expr.inner, own = true)
            V("(-(${inner.code}))", repr(expr.type))
        }
        is BinaryExpr -> emitBin(expr)
        is FieldExpr -> emitField(expr, own)
        is IndexExpr -> {
            val recv = emitExpr(expr.receiver, own = false)
            val idx = emitExpr(expr.index, own = true)
            val at = if (expr.receiver.type == SemaType.Str) "rt_str_at" else "rt_i32_at"
            val r = if (expr.receiver.type == SemaType.Str) Repr.U8 else Repr.I32
            V("($at(${recv.code}, ${idx.code}))", r)
        }
        is CallExpr -> emitCall(expr)
        is NewExpr -> emitNew(expr)
        is MatchExpr -> emitMatch(expr)
        is CatchExpr -> emitCatch(expr)
        is IfExpr -> emitIfExpr(expr)
        is BlockExpr -> emitBlockValue(expr.block)
        is FailExpr -> {
            val inner = expr.value ?: return V("0", repr(expr.type))
            val v = emitExpr(inner, own = true)
            emitExit(ok = false, v, inner.type)
            V("0", repr(expr.type))
        }
        is FloatLit, is UnsupportedExpr -> V("0", Repr.I32)
    }

    private fun nameExpr(expr: NameExpr, own: Boolean): V {
        constI32[expr.name]?.let { return V(it.toString(), Repr.I32) }
        if (isMark(expr.type)) return V("0", Repr.Unit)
        variantInfo[expr.name]?.let { return emitVariant(it.first, it.second, null) }
        val r = repr(expr.type)
        if (r != Repr.Obj) return V(local(expr.name), r)
        if (own && expr in moves) {
            // move：偷指针并置空源，作用域结束的 rt_release(0) 是空操作
            val t = "t${tmp++}"
            line("Obj* $t = ${local(expr.name)};")
            line("${local(expr.name)} = 0;")
            return V(t, Repr.Obj)
        }
        if (!own) return V(local(expr.name), Repr.Obj)
        val t = "t${tmp++}"
        line("Obj* $t = rt_retain(${local(expr.name)});")
        return V(t, Repr.Obj)
    }

    private fun intLitV(expr: IntLit): V {
        val r = when (expr.tag) {
            "i64" -> Repr.I64
            "u8" -> Repr.U8
            else -> Repr.I32
        }
        val code = if (r == Repr.I64) "${expr.value}LL" else expr.value.toString()
        return V(code, r)
    }

    private fun emitStrLit(expr: StringLit): V {
        val bytes = expr.value.encodeToByteArray()
        val t = "t${tmp++}"
        if (bytes.isEmpty()) {
            line("Obj* $t = rt_new_str(\"\", 0);")
        } else {
            val nums = bytes.joinToString(",") { (it.toInt() and 0xff).toString() }
            line("Obj* $t = rt_new_str((const char*)(unsigned char[]){$nums}, ${bytes.size});")
        }
        return V(t, Repr.Obj)
    }

    private fun emitBin(expr: BinaryExpr): V {
        when (expr.op) {
            BinOp.And -> {
                val l = emitExpr(expr.left, own = true)
                val t = "t${tmp++}"
                line("int32_t $t = 0;")
                line("if (${l.code}) {")
                indent {
                    val r = emitExpr(expr.right, own = true)
                    line("$t = ${r.code};")
                }
                line("}")
                return V(t, Repr.Bool)
            }
            BinOp.Or -> {
                val l = emitExpr(expr.left, own = true)
                val t = "t${tmp++}"
                line("int32_t $t = 1;")
                line("if (!(${l.code})) {")
                indent {
                    val r = emitExpr(expr.right, own = true)
                    line("$t = ${r.code};")
                }
                line("}")
                return V(t, Repr.Bool)
            }
            BinOp.Eq, BinOp.Ne -> return emitEq(expr)
            BinOp.Add if expr.left.type == SemaType.Str -> {
                val l = emitExpr(expr.left, own = true)
                val r = emitExpr(expr.right, own = true)
                val t = "t${tmp++}"
                line("Obj* $t = rt_str_cat(${l.code}, ${r.code});")
                if (l.repr == Repr.Obj) line("rt_release(${l.code});")
                if (r.repr == Repr.Obj) line("rt_release(${r.code});")
                return V(t, Repr.Obj)
            }
            else -> Unit
        }
        val l = emitExpr(expr.left, own = true)
        val r = emitExpr(expr.right, own = true)
        val promo = promoteCompare(expr.left.type, expr.right.type)
        val lc = if (promo != null) cmpCast(l, expr.left.type, promo) else l.code
        val rc = if (promo != null) cmpCast(r, expr.right.type, promo) else r.code
        val code = when (expr.op) {
            BinOp.Add -> "(${l.code} + ${r.code})"
            BinOp.Sub -> "(${l.code} - ${r.code})"
            BinOp.Mul -> "(${l.code} * ${r.code})"
            BinOp.Div -> "(${l.code} / ${r.code})"
            BinOp.Lt -> "($lc < $rc)"
            BinOp.Le -> "($lc <= $rc)"
            BinOp.Gt -> "($lc > $rc)"
            BinOp.Ge -> "($lc >= $rc)"
            BinOp.And, BinOp.Or, BinOp.Eq, BinOp.Ne -> error("unreachable")
        }
        val out = when (expr.op) {
            BinOp.Add, BinOp.Sub, BinOp.Mul, BinOp.Div -> repr(expr.type)
            else -> Repr.Bool
        }
        return V(code, out)
    }

    private fun cmpCast(v: V, from: SemaType, to: SemaType): String =
        if (from == to) v.code else "((${cType(to)})(${v.code}))"

    private fun emitEq(expr: BinaryExpr): V {
        val l = emitExpr(expr.left, own = false)
        val r = emitExpr(expr.right, own = false)
        val promo = promoteCompare(expr.left.type, expr.right.type)
        val eq = when {
            promo != null -> "(${cmpCast(l, expr.left.type, promo)} == ${cmpCast(r, expr.right.type, promo)})"
            else -> when (val ty = expr.left.type) {
            SemaType.ArrayI32, SemaType.Str -> "rt_i32_array_eq(${l.code}, ${r.code})"
            is SemaType.Struct -> {
                val fields = structFields[ty.name]!!
                if (ty.name in flat) {
                    fields.joinToString(" && ") { (name, _) -> "((${l.code}).$name == (${r.code}).$name)" }.ifEmpty { "1" }
                } else {
                val mixed = fields.any { it.second == Repr.Obj }
                fields.indices.joinToString(" && ") { i ->
                    when (fields[i].second) {
                        Repr.Obj -> "rt_i32_array_eq(rt_slot_obj(${l.code}, $i), rt_slot_obj(${r.code}, $i))"
                        else -> {
                            val get = if (mixed) "rt_slot_i32" else "rt_i32_field"
                            "($get(${l.code}, $i) == $get(${r.code}, $i))"
                        }
                    }
                }.ifEmpty { "1" }
                }
            }
            is SemaType.Enum -> {
                if (ty.name in flatEnums) "(${l.code} == ${r.code})"
                else {
                val n = enumNFields[ty.name]!!
                val tag = "(rt_i32_field(${l.code}, 0) == rt_i32_field(${r.code}, 0))"
                if (n > 1) "($tag && rt_i32_field(${l.code}, 1) == rt_i32_field(${r.code}, 1))" else tag
                }
            }
            else -> "(${l.code} == ${r.code})"
            }
        }
        val code = if (expr.op == BinOp.Eq) eq else "!($eq)"
        return V(code, Repr.Bool)
    }

    private fun emitCatch(expr: CatchExpr): V {
        val left = emitExpr(expr.left, own = true)
        val orTy = expr.left.type as SemaType.Or
        val okTy = orTy.ok
        val errTy = orTy.err
        if (expr.errBind != null) {
            val t = "t${tmp++}"
            line("${cType(okTy)} $t;")
            line("if (${left.code}.ok) {")
            indent { line("$t = ${left.code}.value;") }
            line("} else {")
            indent {
                line("${cType(errTy)} ${local(expr.errBind)} = ${left.code}.error;")
                scope.addLast(mutableListOf(expr.errBind to repr(errTy)))
                val right = emitExpr(expr.right, own = true)
                line("$t = ${right.code};")
                releaseFrame(scope.last())
                scope.removeLast()
            }
            line("}")
            return V(t, repr(okTy))
        }
        val fail = expr.right as? FailExpr
        if (fail != null && fail.value == null) {
            val t = "t${tmp++}"
            line("${cType(okTy)} $t;")
            line("if (${left.code}.ok) {")
            indent { line("$t = ${left.code}.value;") }
            line("} else {")
            indent {
                emitExit(ok = false, V("${left.code}.error", repr(errTy)), errTy)
            }
            line("}")
            return V(t, repr(okTy))
        }
        if (expr.type is SemaType.Or) {
            val t = "t${tmp++}"
            line("${cType(orTy)} $t;")
            line("if (${left.code}.ok) {")
            indent { line("$t = ${left.code};") }
            line("} else {")
            indent {
                if (repr(errTy) == Repr.Obj) line("rt_release(${left.code}.error);")
                val right = emitExpr(expr.right, own = true)
                line("$t = ${right.code};")
            }
            line("}")
            return V(t, Repr.Res)
        }
        val t = "t${tmp++}"
        line("${cType(okTy)} $t;")
        line("if (${left.code}.ok) {")
        indent { line("$t = ${left.code}.value;") }
        line("} else {")
        indent {
            if (repr(errTy) == Repr.Obj) line("rt_release(${left.code}.error);")
            val right = emitExpr(expr.right, own = true)
            line("$t = ${right.code};")
        }
        line("}")
        return V(t, repr(okTy))
    }

    private fun emitIfExpr(expr: IfExpr): V {
        val c = emitExpr(expr.cond, own = true)
        val ty = expr.type
        val r = repr(ty)
        val t = "t${tmp++}"
        if (r != Repr.Unit) line("${cType(ty)} $t;")
        line("if (${c.code}) {")
        indent {
            scope.addLast(mutableListOf())
            val v = emitBlockValue(expr.thenBlock)
            if (r != Repr.Unit) line("$t = ${v.code};")
            scope.removeLast()
        }
        line("} else {")
        indent {
            if (expr.elseBlock != null) {
                scope.addLast(mutableListOf())
                val v = emitBlockValue(expr.elseBlock)
                if (r != Repr.Unit) line("$t = ${v.code};")
                scope.removeLast()
            }
        }
        line("}")
        return if (r == Repr.Unit) V("0", Repr.Unit) else V(t, r)
    }

    private fun emitBlockValue(block: Block): V {
        if (block.stmts.isEmpty()) return V("0", Repr.Unit)
        for (stmt in block.stmts.dropLast(1)) emitStmt(stmt)
        return when (val last = block.stmts.last()) {
            is ExprStmt -> emitExpr(last.expr, own = true)
            else -> {
                emitStmt(last)
                V("0", Repr.Unit)
            }
        }
    }

    private fun emitCall(expr: CallExpr): V {
        val (name, callArgs) = when (val c = expr.callee) {
            is NameExpr -> c.name to expr.args
            is FieldExpr -> c.field to (listOf(c.receiver) + expr.args)
            else -> error("只能调用函数")
        }
        if (name == "codepoint") {
            val a = emitExpr(callArgs[0], own = true)
            return V("((int32_t)${a.code})", Repr.I32)
        }
        if (name == "array") {
            val n = emitExpr(callArgs[0], own = true)
            val t = "t${tmp++}"
            line("Obj* $t = rt_new_i32_array(${n.code});")
            return V(t, Repr.Obj)
        }
        if (name == "len") {
            val a = emitExpr(callArgs[0], own = true)
            val t = "t${tmp++}"
            val fn = if (callArgs[0].type == SemaType.Str) "rt_str_len" else "rt_len"
            line("int32_t $t = $fn(${a.code});")
            if (a.release && a.repr == Repr.Obj) line("rt_release(${a.code});")
            return V(t, Repr.I32)
        }
        variantInfo[name]?.let { info ->
            val arg = emitExpr(callArgs[0], own = true)
            return emitVariant(info.first, info.second, arg)
        }
        val fn = funDecls[name]
        val args = callArgs.mapIndexed { i, arg ->
            val p = fn?.params?.getOrNull(i)
            if (p != null && isMark(p.type)) null
            else if (p != null && isVarObj(p)) {
                val n = if (arg is GroupExpr) arg.inner else arg
                V("&${local((n as NameExpr).name)}", Repr.Obj, release = false)
            } else if (p != null && isVarFlat(p)) {
                val n = if (arg is GroupExpr) arg.inner else arg
                V("&${local((n as NameExpr).name)}", Repr.Flat, release = false)
            } else if (p != null && isVarScalar(p)) {
                val n = if (arg is GroupExpr) arg.inner else arg
                V("&${local((n as NameExpr).name)}", repr(p.type), release = false)
            } else {
                borrowArg(arg, fn?.params?.getOrNull(i)) ?: emitExpr(arg, own = true)
            }
        }.filterNotNull()
        if (name == "print") {
            when (callArgs[0].type) {
                SemaType.Str -> {
                    line("rt_print_str(${args[0].code});")
                    if (args[0].release && args[0].repr == Repr.Obj) line("rt_release(${args[0].code});")
                }
                SemaType.Char -> line("rt_print_char(${args[0].code});")
                SemaType.I64 -> line("printf(\"%lld\\n\", (long long)${args[0].code});")
                SemaType.U8 -> line("printf(\"%u\\n\", (unsigned)${args[0].code});")
                SemaType.F64 -> line("printf(\"%g\\n\", ${args[0].code});")
                else -> line("printf(\"%d\\n\", ${args[0].code});")
            }
            return V("0", Repr.Unit)
        }
        val call = "${callName(name, expr)}(${args.joinToString(", ") { it.code }})"
        val result = when (val ty = expr.type) {
            SemaType.Unit -> {
                line("$call;")
                V("0", Repr.Unit)
            }
            else -> {
                val t = "t${tmp++}"
                line("${cType(ty)} $t = $call;")
                V(t, repr(ty))
            }
        }
        for (a in args) if (a.release && a.repr == Repr.Obj) line("rt_release(${a.code});")
        return result
    }

    // val 对象参数的借用约定：实参是局部绑定时不 retain、不 release，
    // 调用期间由调用方的引用保活；callee 逃逸路径（存字段/return/绑给 var）自行 retain
    private fun borrowArg(arg: Expr, p: Param?): V? {
        if (p != null && p.kind != BindKind.Val) return null
        if (repr(arg.type) != Repr.Obj) return null
        val n = lang.sema.unwrapName(arg) ?: return null
        if (n in moves) return null
        if (n.name in variantInfo || n.name in constI32) return null
        return V(local(n.name), Repr.Obj, release = false)
    }

    private fun emitVariant(enumName: String, tag: Int, payload: V?): V {
        if (payload == null && enumName in flatEnums) return V("$tag", Repr.I32)
        val n = enumNFields[enumName]!!
        val id = structIds[enumName]!!
        val obj = "t${tmp++}"
        line("Obj* $obj = rt_new_record($id, $n);")
        line("rt_set_i32_field($obj, 0, $tag);")
        if (payload != null) line("rt_set_i32_field($obj, 1, ${payload.code});")
        return V(obj, Repr.Obj)
    }

    private fun emitMatch(expr: MatchExpr): V {
        val scrut = emitExpr(expr.scrutinee, own = false)
        val resultRepr = repr(expr.type)
        val t = "t${tmp++}"
        if (resultRepr != Repr.Unit) line("${cType(expr.type)} $t;")
        val scrutTy = expr.scrutinee.type
        val scrutCode = if (scrutTy is SemaType.Enum && scrutTy.name !in flatEnums) {
            "rt_i32_field(${scrut.code}, 0)"
        } else {
            scrut.code
        }
        expr.arms.forEachIndexed { i, arm ->
            val cond = armCond(arm.pattern, scrutCode)
            line(if (i == 0) "if ($cond) {" else "} else if ($cond) {")
            indent {
                bindArm(arm.pattern, scrut.code)
                val v = emitExpr(arm.result, own = true)
                if (resultRepr != Repr.Unit) line("$t = ${v.code};")
            }
        }
        line("}")
        return if (resultRepr == Repr.Unit) V("0", Repr.Unit) else V(t, resultRepr)
    }

    private fun armCond(pattern: Pattern, tagCode: String): String = when (pattern) {
        is WildcardPattern -> "1"
        is IntPattern -> "($tagCode == ${pattern.value})"
        is NamePattern -> {
            val v = variantInfo[pattern.name]
            if (v != null) "($tagCode == ${v.second})" else "1"
        }
    }

    private fun bindArm(pattern: Pattern, scrut: String) {
        if (pattern is NamePattern && pattern.inner is NamePattern) {
            val inner = pattern.inner
            line("int32_t ${local(inner.name)} = rt_i32_field($scrut, 1);")
        } else if (pattern is NamePattern && pattern.inner == null && pattern.name !in variantInfo) {
            line("int32_t ${local(pattern.name)} = $scrut;")
        }
    }

    private fun emitField(expr: FieldExpr, own: Boolean): V {
        val recv = emitExpr(expr.receiver, own = false)
        val st = expr.receiver.type as SemaType.Struct
        val fields = structFields[st.name]!!
        val index = fields.indexOfFirst { it.first == expr.field }
        val fieldRepr = fields[index].second
        if (st.name in flat) {
            return V("(${recv.code}).${expr.field}", fieldRepr)
        }
        val mixed = fields.any { it.second == Repr.Obj }
        if (fieldRepr == Repr.Obj) {
            val code = "rt_slot_obj(${recv.code}, $index)"
            if (!own) return V(code, Repr.Obj)
            val t = "t${tmp++}"
            line("Obj* $t = rt_retain($code);")
            return V(t, Repr.Obj)
        }
        val get = if (mixed) "rt_slot_i32" else "rt_i32_field"
        return V("$get(${recv.code}, $index)", fieldRepr)
    }

    private fun emitNew(expr: NewExpr): V {
        val fields = structFields[expr.typeName]!!
        val values = expr.fields.associate { it.first to emitExpr(it.second, own = true) }
        if (expr.typeName in flat) {
            val t = "t${tmp++}"
            val init = fields.joinToString(", ") { (name, _) -> values[name]!!.code }
            line("${expr.typeName} $t = { $init };")
            return V(t, Repr.Flat)
        }
        val id = structIds[expr.typeName]!!
        val mixed = fields.any { it.second == Repr.Obj }
        val obj = "t${tmp++}"
        if (mixed) {
            var mask = 0
            fields.forEachIndexed { i, (_, r) -> if (r == Repr.Obj) mask = mask or (1 shl i) }
            line("Obj* $obj = rt_new_mixed($id, ${fields.size}, $mask);")
            fields.forEachIndexed { i, (name, r) ->
                if (r == Repr.Obj) {
                    line("rt_set_slot_obj($obj, $i, ${values[name]!!.code});")
                    line("rt_release(${values[name]!!.code});")
                } else line("rt_set_slot_i32($obj, $i, ${values[name]!!.code});")
            }
        } else {
            line("Obj* $obj = rt_new_record($id, ${fields.size});")
            fields.forEachIndexed { i, (name, _) ->
                line("rt_set_i32_field($obj, $i, ${values[name]!!.code});")
            }
        }
        return V(obj, Repr.Obj)
    }

    private fun alwaysReturns(block: Block): Boolean {
        val last = block.stmts.lastOrNull() ?: return false
        return when (last) {
            is ReturnStmt -> true
            is ExprStmt -> alwaysReturnsExpr(last.expr)
            is IfStmt ->
                last.elseBlock != null &&
                    alwaysReturns(last.thenBlock) &&
                    alwaysReturns(last.elseBlock)
            else -> false
        }
    }

    private fun alwaysReturnsExpr(expr: Expr): Boolean = when (expr) {
        is FailExpr -> true
        is BlockExpr -> alwaysReturns(expr.block)
        is IfExpr ->
            expr.elseBlock != null &&
                alwaysReturns(expr.thenBlock) &&
                alwaysReturns(expr.elseBlock)
        is GroupExpr -> alwaysReturnsExpr(expr.inner)
        else -> false
    }

    private fun releaseFrame(frame: List<Pair<String, Repr>>) {
        for ((name, repr) in frame) {
            if (repr == Repr.Obj) line("rt_release(${local(name)});")
        }
    }

    private fun releaseAll() {
        for (frame in scope.reversed()) releaseFrame(frame)
    }

    private fun repr(ty: SemaType): Repr = when (ty) {
        SemaType.I32 -> Repr.I32
        SemaType.I64 -> Repr.I64
        SemaType.U8 -> Repr.U8
        SemaType.F64 -> Repr.F64
        SemaType.Bool -> Repr.Bool
        SemaType.Char -> Repr.Char
        SemaType.Unit, is SemaType.Mark -> Repr.Unit
        is SemaType.Or -> Repr.Res
        is SemaType.Struct -> if (ty.name in flat) Repr.Flat else Repr.Obj
        is SemaType.Enum -> if (ty.name in flatEnums) Repr.I32 else Repr.Obj
        SemaType.ArrayI32, SemaType.Str -> Repr.Obj
        else -> Repr.Obj
    }

    private fun repr(ast: TypeAst?): Repr = when (ast) {
        null -> Repr.Unit
        is ParenType -> repr(ast.inner)
        is OrType -> Repr.Res
        is BuiltinType if ast.name == "i32" || ast.name == "bool" -> if (ast.name == "bool") Repr.Bool else Repr.I32
        is BuiltinType if ast.name == "i64" -> Repr.I64
        is BuiltinType if ast.name == "u8" -> Repr.U8
        is BuiltinType if ast.name == "f64" -> Repr.F64
        is NamedType if ast.name == "i32" -> Repr.I32
        is NamedType if ast.name == "i64" -> Repr.I64
        is NamedType if ast.name == "u8" -> Repr.U8
        is NamedType if ast.name == "f64" -> Repr.F64
        is NamedType if ast.name == "bool" -> Repr.Bool
        is BuiltinType if ast.name == "char" -> Repr.Char
        is NamedType if ast.name == "char" -> Repr.Char
        is BuiltinType if ast.name == "string" -> Repr.Obj
        is NamedType if ast.name == "string" -> Repr.Obj
        is NamedType if ast.name in markNames -> Repr.Unit
        is NamedType if ast.name in flat -> Repr.Flat
        is NamedType if ast.name in flatEnums -> Repr.I32
        else -> Repr.Obj
    }

    private fun orParts(ast: TypeAst?): Pair<SemaType, SemaType>? = when (ast) {
        is ParenType -> orParts(ast.inner)
        is OrType -> semaOf(ast.ok) to semaOf(ast.err)
        else -> null
    }

    private fun semaOf(ast: TypeAst): SemaType = when (ast) {
        is ParenType -> semaOf(ast.inner)
        is OrType -> SemaType.Or(semaOf(ast.ok), semaOf(ast.err))
        is BuiltinType -> when (ast.name) {
            "i64" -> SemaType.I64
            "u8" -> SemaType.U8
            "f64" -> SemaType.F64
            "bool" -> SemaType.Bool
            "char" -> SemaType.Char
            "string" -> SemaType.Str
            else -> SemaType.I32
        }
        is NamedType -> when (ast.name) {
            "i64" -> SemaType.I64
            "u8" -> SemaType.U8
            "f64" -> SemaType.F64
            "bool" -> SemaType.Bool
            "char" -> SemaType.Char
            "string" -> SemaType.Str
            "i32" -> SemaType.I32
            in structFields.keys -> SemaType.Struct(ast.name)
            in enumNames -> SemaType.Enum(ast.name)
            in markNames -> SemaType.Mark(ast.name)
            else -> SemaType.Unit
        }
        is SliceType -> SemaType.ArrayI32
        else -> SemaType.Unit
    }

    private fun resName(ok: SemaType, err: SemaType): String {
        val n = "Res_${resTag(ok)}_${resTag(err)}"
        resultStructs.putIfAbsent(n, ok to err)
        return n
    }

    private fun resTag(ty: SemaType): String = when (ty) {
        SemaType.I32, SemaType.Bool, SemaType.Unit -> "i32"
        SemaType.Char -> "char"
        SemaType.I64 -> "i64"
        SemaType.U8 -> "u8"
        SemaType.F64 -> "f64"
        is SemaType.Struct -> if (ty.name in flat) ty.name else "obj"
        is SemaType.Enum -> if (ty.name in flatEnums) "i32" else "obj"
        else -> "obj"
    }

    private fun resFieldC(ty: SemaType): String =
        if (ty is SemaType.Struct && ty.name in flat) ty.name else scalarC(repr(ty))

    private fun scalarC(r: Repr): String = when (r) {
        Repr.I32, Repr.Bool -> "int32_t"
        Repr.Char -> "uint32_t"
        Repr.I64 -> "int64_t"
        Repr.U8 -> "uint8_t"
        Repr.F64 -> "double"
        Repr.Obj -> "Obj*"
        else -> "int32_t"
    }

    private fun cType(ty: SemaType): String = when (ty) {
        SemaType.I32, SemaType.Bool -> "int32_t"
        SemaType.Char -> "uint32_t"
        SemaType.I64 -> "int64_t"
        SemaType.U8 -> "uint8_t"
        SemaType.F64 -> "double"
        SemaType.Unit -> "void"
        is SemaType.Or -> resName(ty.ok, ty.err)
        is SemaType.Struct -> if (ty.name in flat) ty.name else "Obj*"
        is SemaType.Enum -> if (ty.name in flatEnums) "int32_t" else "Obj*"
        else -> "Obj*"
    }

    private fun cType(ast: TypeAst?): String {
        val parts = orParts(ast)
        if (parts != null) return resName(parts.first, parts.second)
        val r = repr(ast)
        if (r == Repr.Unit) return "void"
        if (r == Repr.Flat) return (unwrapTypeAst(ast) as NamedType).name
        return scalarC(r)
    }

    private data class V(val code: String, val repr: Repr, val release: Boolean = true)

    private fun callName(name: String, expr: CallExpr): String =
        if (expr in curAnalysis.uniqueCalls) cNameUq(name) else cName(name)

    private fun cName(name: String): String = "fn_$name"
    private fun cNameUq(name: String): String = "fn_${name}_uq"
    private fun local(name: String): String = "v_$name"

    private val indent get() = indentStack.last()

    private fun line(s: String) {
        body.append(indent).append(s).append('\n')
    }

    private inline fun indent(block: () -> Unit) {
        indentStack.addLast(indent + "    ")
        block()
        indentStack.removeLast()
    }
}
