package lang.emit

import lang.ast.*
import lang.sema.Uniq
import lang.sema.resultParts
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

    private data class Binding(val name: String, val code: String, val type: SemaType, val owned: Boolean)

    private val scope = ArrayDeque<MutableList<Binding>>()
    private val usedLocalNames = mutableSetOf<String>()
    private val loopFrames = ArrayDeque<Int>()

    // 已求值、等待后续子表达式完成的拥有型临时值，供提前退出路径清理。
    private val pendingTemps = mutableListOf<Pair<V, SemaType>>()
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
                }

                is MarkDecl -> markNames += decl.name
                else -> Unit
            }
        }
        funDecls.values.forEach { decl -> orParts(decl.returnType)?.let { resName(it.first, it.second) } }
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
        isInout(p) && repr(p.type) in setOf(Repr.Flat, Repr.Res)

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
                Repr.Res -> {
                    line("${cType(main.returnType)} r = ${cName("main")}();")
                    releaseValue("r", semaOf(main.returnType!!))
                    line("return r.ok ? 0 : 1;")
                }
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
            usedLocalNames.clear()
            usedLocalNames.addAll(decl.params.map { it.name })
            loopFrames.clear()
            pendingTemps.clear()
            scope.add(mutableListOf())
            for (p in decl.params.filter { isVarObj(it) }) {
                when {
                    failable && cloneAtEntry && p.kind == BindKind.Var -> line("Obj* ${local(p.name)} = rt_clone(*p_${p.name});")
                    else -> line("Obj* ${local(p.name)} = rt_retain(*p_${p.name});")
                }
            }
            for (p in decl.params.filter { isVarFlat(it) }) {
                line("${cType(p.type)} ${local(p.name)} = *p_${p.name};")
                retainValue(local(p.name), semaOf(p.type))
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
                declareLocal(stmt.name, stmt.value.type, rhs.code)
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
                    loopFrames.addLast(scope.size - 1)
                    emitBlock(stmt.body)
                    loopFrames.removeLast()
                    scope.removeLast()
                }
                line("}")
            }

            is ForStmt -> {
                if (stmt.end != null) {
                    val lo = emitExpr(stmt.start, own = true)
                    val hi = emitExpr(stmt.end, own = true)
                    scope.addLast(mutableListOf())
                    declareLocal(stmt.name, SemaType.I32, "0", owned = false)
                    line("for (${local(stmt.name)} = ${lo.code}; ${local(stmt.name)} < ${hi.code}; ${local(stmt.name)}++) {")
                    indent {
                        scope.addLast(mutableListOf())
                        loopFrames.addLast(scope.size - 1)
                        emitBlock(stmt.body)
                        loopFrames.removeLast()
                        scope.removeLast()
                    }
                    line("}")
                    scope.removeLast()
                } else {
                    val xs = emitExpr(stmt.start, own = true)
                    val i = "t${tmp++}"
                    val isStr = stmt.start.type == SemaType.Str
                    val lenFn = if (isStr) "rt_str_len" else "rt_len"
                    val atFn = if (isStr) "rt_str_at" else "rt_i32_at"
                    val elemTy = if (isStr) SemaType.Char else SemaType.I32
                    val elemC = cType(elemTy)
                    line("int32_t $i;")
                    scope.addLast(mutableListOf())
                    val buffer = declareLocal("iter${tmp++}", stmt.start.type, xs.code)
                    // len 提升为循环前一次求值：string 的标量计数是 O(n) 扫描，
                    // 放在循环条件里会变成 O(n^2)
                    val count = declareLocal("itern${tmp++}", SemaType.I32, "0", owned = false)
                    line("$count = $lenFn($buffer);")
                    declareLocal(stmt.name, elemTy, "0", owned = false)
                    line("for ($i = 0; $i < $count; $i++) {")
                    indent {
                        line("${local(stmt.name)} = ($elemC)$atFn($buffer, $i);")
                        scope.addLast(mutableListOf())
                        loopFrames.addLast(scope.size - 1)
                        emitBlock(stmt.body)
                        loopFrames.removeLast()
                        scope.removeLast()
                    }
                    line("}")
                    releaseFrame(scope.last())
                    scope.removeLast()
                }
            }

            is ReturnStmt -> {
                val value = stmt.value
                val v = value?.let {
                    val inner = if (it is GroupExpr) it.inner else it
                    if (inner is FailExpr) {
                        // fail 表达式本身即失败返回：只执行一次失败路径，不再按成功路径提交 var。
                        val ev = inner.value?.let { emitExpr(it, own = true) }
                        emitExit(ok = false, ev, inner.value?.type ?: SemaType.Unit)
                        null
                    } else emitExpr(it, own = true)
                }
                if (value == null || v != null) {
                    emitExit(ok = true, v, value?.type ?: SemaType.Unit)
                }
            }

            is BreakStmt -> {
                scope.drop(loopFrames.last()).asReversed().forEach(::releaseFrame)
                line("break;")
            }

            is ExprStmt -> {
                val v = emitExpr(stmt.expr, own = true)
                if (v.release && !alwaysReturnsExpr(stmt.expr)) releaseValue(v.code, stmt.expr.type)
            }

            is UnsupportedStmt -> Unit
        }
    }

    private fun emitExit(ok: Boolean, v: V?, valueTy: SemaType) {
        val parts = currentFun?.returnType?.let { orParts(it) }
        if (parts != null) {
            val rn = resName(parts.first, parts.second)
            val t = "t${tmp++}"
            line("$rn $t = {0};")
            if (ok) {
                if (valueTy == SemaType.Or(parts.first, parts.second)) {
                    line("$t = ${v!!.code};")
                    line("if ($t.ok) {")
                    indent { writebackVarParams(success = true) }
                    line("} else {")
                    indent { writebackVarParams(success = false) }
                    line("}")
                } else {
                    line("$t.ok = 1;")
                    if (v != null && parts.first != SemaType.Unit) line("$t.value = ${v.code};")
                    writebackVarParams(success = true)
                }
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
            val v = "v_$name"
            val p = "p_$name"
            val transactional = failable && currentFun!!.params.first { it.name == name }.kind == BindKind.Var
            when {
                transactional && !success -> line("rt_release($v);")
                transactional && success -> {
                    line("rt_release(*$p);")
                    line("*$p = $v;")
                }

                else -> line("if (*$p != $v) { rt_release(*$p); *$p = $v; } else { rt_release($v); }")
            }
        }
        for (name in varFlatParams) {
            val p = currentFun!!.params.first { it.name == name }
            val ty = semaOf(p.type)
            if (!failable || success || p.kind == BindKind.Mut) {
                releaseValue("(*p_$name)", ty)
                line("*p_$name = v_$name;")
            } else releaseValue("v_$name", ty)
        }
        for (name in varScalarParams) {
            if (!failable || success || currentFun!!.params.first { it.name == name }.kind == BindKind.Mut) {
                line("*p_$name = v_$name;")
            }
        }
    }

    private fun emitAssign(stmt: AssignStmt) {
        currentAssign = stmt
        when (val t = stmt.target) {
            is NameLValue -> {
                val v = emitExpr(stmt.value, own = true)
                releaseValue(local(t.name), stmt.value.type)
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
                line("rt_i32_put($arr, ${idx.code}, ${v.code});")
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
        is WrapExpr -> emitExpr(expr.inner, own)
        is ResultExpr -> {
            val ty = expr.type as SemaType.Or
            val value = emitExpr(expr.args.single(), own = true)
            val t = "t${tmp++}"
            val ok = expr.variant == "ok"
            line("${cType(ty)} $t = {0};")
            line("$t.ok = ${if (ok) 1 else 0};")
            if ((if (ok) ty.ok else ty.err) != SemaType.Unit) {
                line("$t.${if (ok) "value" else "error"} = ${value.code};")
            }
            V(t, Repr.Res)
        }

        is UnaryMinus -> {
            val inner = emitExpr(expr.inner, own = true)
            V("(-(${inner.code}))", repr(expr.type))
        }

        is BinaryExpr -> withTemps { emitBin(expr) }
        is FieldExpr -> emitField(expr, own)
        is IndexExpr -> {
            val recv = emitExpr(expr.receiver, own = false)
            val idx = emitExpr(expr.index, own = true)
            val isStr = expr.receiver.type == SemaType.Str
            val at = if (isStr) "rt_str_at" else "rt_i32_at"
            val r = if (isStr) Repr.Char else Repr.I32
            V("($at(${recv.code}, ${idx.code}))", r)
        }

        is CallExpr -> withTemps { emitCall(expr) }
        is NewExpr -> withTemps { emitNew(expr) }
        is MatchExpr -> emitMatch(expr)
        is CatchExpr -> emitCatch(expr)
        is IfExpr -> emitIfExpr(expr)
        is BlockExpr -> emitBlockValue(expr.block)
        is FailExpr -> {
            val inner = expr.value ?: return V("0", repr(expr.type))
            val v = emitExpr(inner, own = true)
            emitExit(ok = false, v, inner.type)
            V(if (repr(expr.type) in setOf(Repr.Res, Repr.Flat)) "(${cType(expr.type)}){0}" else "0", repr(expr.type))
        }

        is FloatLit, is UnsupportedExpr -> V("0", Repr.I32)
    }

    private fun nameExpr(expr: NameExpr, own: Boolean): V {
        if (expr.symbol is ConstSymbol) constI32[expr.name]?.let { return V(it.toString(), Repr.I32) }
        if (isMark(expr.type)) return V("0", Repr.Unit)
        if (expr.symbol is VariantSymbol) variantInfo[expr.name]?.let { return emitVariant(it.first, it.second, null) }
        val r = repr(expr.type)
        if (r == Repr.Res && own) {
            val t = "t${tmp++}"
            line("${cType(expr.type)} $t = ${local(expr.name)};")
            retainValue(t, expr.type)
            return V(t, r)
        }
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
                val l = hold(emitExpr(expr.left, own = true), expr.left.type)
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
        val l = hold(emitExpr(expr.left, own = true), expr.left.type)
        val r = emitExpr(expr.right, own = true)
        val promo = promoteCompare(expr.left.type, expr.right.type)
        val eq = when {
            promo != null -> "(${cmpCast(l, expr.left.type, promo)} == ${cmpCast(r, expr.right.type, promo)})"
            else -> when (val ty = expr.left.type) {
                SemaType.ArrayI32, SemaType.Str -> "rt_i32_array_eq(${l.code}, ${r.code})"
                is SemaType.Struct -> {
                    val fields = structFields[ty.name]!!
                    if (ty.name in flat) {
                        fields.joinToString(" && ") { (name, _) -> "((${l.code}).$name == (${r.code}).$name)" }
                            .ifEmpty { "1" }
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
        val t = "t${tmp++}"
        line("int32_t $t = $code;")
        releaseValue(l.code, expr.left.type)
        releaseValue(r.code, expr.right.type)
        return V(t, Repr.Bool)
    }

    private fun emitCatch(expr: CatchExpr): V {
        val left = emitExpr(expr.left, own = true)
        val orTy = expr.left.type as SemaType.Or
        val okTy = orTy.ok
        val errTy = orTy.err
        if (expr.errBind != null) {
            val t = "t${tmp++}"
            line("${resFieldC(okTy)} $t;")
            line("if (${left.code}.ok) {")
            indent { line("$t = ${left.code}.value;") }
            line("} else {")
            indent {
                scope.addLast(mutableListOf())
                declareLocal(expr.errBind, errTy, "${left.code}.error")
                val right = emitExpr(expr.right, own = true)
                if (!alwaysReturnsExpr(expr.right)) {
                    line("$t = ${right.code};")
                    releaseFrame(scope.last())
                }
                scope.removeLast()
            }
            line("}")
            return V(t, repr(okTy))
        }
        val fail = expr.right as? FailExpr
        if (fail != null && fail.value == null) {
            val t = "t${tmp++}"
            line("${resFieldC(okTy)} $t;")
            line("if (${left.code}.ok) {")
            indent { line("$t = ${left.code}.value;") }
            line("} else {")
            indent {
                emitExit(ok = false, V("${left.code}.error", repr(errTy)), errTy)
            }
            line("}")
            return V(t, repr(okTy))
        }
        if (expr.type == orTy && expr.type != okTy) {
            val t = "t${tmp++}"
            line("${cType(orTy)} $t;")
            line("if (${left.code}.ok) {")
            indent { line("$t = ${left.code};") }
            line("} else {")
            indent {
                releaseValue("${left.code}.error", errTy)
                val right = emitExpr(expr.right, own = true)
                line("$t = ${right.code};")
            }
            line("}")
            return V(t, Repr.Res)
        }
        val t = "t${tmp++}"
        line("${resFieldC(okTy)} $t;")
        line("if (${left.code}.ok) {")
        indent { line("$t = ${left.code}.value;") }
        line("} else {")
        indent {
            releaseValue("${left.code}.error", errTy)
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
        scope.addLast(mutableListOf())
        for (stmt in block.stmts.dropLast(1)) emitStmt(stmt)
        val result = when (val last = block.stmts.last()) {
            is ExprStmt -> emitExpr(last.expr, own = true)
            else -> {
                emitStmt(last)
                V("0", Repr.Unit)
            }
        }
        if (!alwaysReturns(block)) releaseFrame(scope.last())
        scope.removeLast()
        return result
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
        if (name == "chr") {
            val a = emitExpr(callArgs[0], own = true)
            return V("rt_chr(${a.code})", Repr.Char)
        }
        if (name == "is_ascii") {
            val a = emitExpr(callArgs[0], own = true)
            return V("(${a.code} <= 0x7Fu)", Repr.Bool)
        }
        if (name == "bytes") {
            val a = emitExpr(callArgs[0], own = true)
            val t = "t${tmp++}"
            line("Obj* $t = rt_bytes(${a.code});")
            if (a.release && a.repr == Repr.Obj) line("rt_release(${a.code});")
            return V(t, Repr.Obj)
        }
        if (name == "str") {
            val a = emitExpr(callArgs[0], own = true)
            val fn = if (callArgs[0].type == SemaType.ArrayI32) "rt_str_from_bytes" else "rt_str_from_char"
            val t = "t${tmp++}"
            line("Obj* $t = $fn(${a.code});")
            if (a.release && a.repr == Repr.Obj) line("rt_release(${a.code});")
            return V(t, Repr.Obj)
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
                val n = requireNotNull(lang.sema.unwrapName(arg))
                V("&${local(n.name)}", Repr.Obj, release = false)
            } else if (p != null && isVarFlat(p)) {
                val n = requireNotNull(lang.sema.unwrapName(arg))
                V("&${local(n.name)}", Repr.Flat, release = false)
            } else if (p != null && isVarScalar(p)) {
                val n = requireNotNull(lang.sema.unwrapName(arg))
                V("&${local(n.name)}", repr(p.type), release = false)
            } else {
                hold(borrowArg(arg, fn?.params?.getOrNull(i)) ?: emitExpr(arg, own = true), arg.type)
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
        args.zip(callArgs.filterNot { isMark(it.type) }).forEach { (a, arg) ->
            if (a.release) releaseValue(a.code, arg.type)
        }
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
        val resultScrut = expr.scrutinee.type as? SemaType.Or
        val source = emitExpr(expr.scrutinee, own = resultScrut != null)
        scope.addLast(mutableListOf())
        val scrut = if (resultScrut != null) {
            val name = "match${tmp++}"
            V(declareLocal(name, resultScrut, source.code), Repr.Res)
        } else source
        val resultRepr = repr(expr.type)
        val t = "t${tmp++}"
        if (resultRepr != Repr.Unit) line("${cType(expr.type)} $t;")
        val scrutTy = expr.scrutinee.type
        val scrutCode = if (resultScrut != null) "${scrut.code}.ok"
        else if (scrutTy is SemaType.Enum && scrutTy.name !in flatEnums) {
            "rt_i32_field(${scrut.code}, 0)"
        } else {
            scrut.code
        }
        expr.arms.forEachIndexed { i, arm ->
            val cond = armCond(arm.pattern, scrutCode)
            line(if (i == 0) "if ($cond) {" else "} else if ($cond) {")
            indent {
                scope.addLast(mutableListOf())
                bindArm(arm.pattern, scrut.code, expr.scrutinee.type)
                val v = emitExpr(arm.result, own = true)
                if (resultRepr != Repr.Unit) line("$t = ${v.code};")
                releaseFrame(scope.last())
                scope.removeLast()
            }
        }
        line("}")
        releaseFrame(scope.last())
        scope.removeLast()
        return if (resultRepr == Repr.Unit) V("0", Repr.Unit) else V(t, resultRepr)
    }

    private fun armCond(pattern: Pattern, tagCode: String): String = when (pattern) {
        is ResultPattern -> "($tagCode == ${if (pattern.variant == "ok") 1 else 0})"
        is WildcardPattern -> "1"
        is IntPattern -> "($tagCode == ${pattern.value})"
        is NamePattern -> {
            val v = variantInfo[pattern.name]
            if (v != null) "($tagCode == ${v.second})" else "1"
        }
    }

    private fun bindArm(pattern: Pattern, scrut: String, ty: SemaType) {
        if (pattern is ResultPattern && pattern.inner is NamePattern) {
            val result = ty as SemaType.Or
            val payload = if (pattern.variant == "ok") result.ok else result.err
            val field = if (pattern.variant == "ok") "value" else "error"
            declareLocal(pattern.inner.name, payload, "$scrut.$field", owned = false)
        } else if (pattern is NamePattern && pattern.inner is NamePattern) {
            val inner = pattern.inner
            declareLocal(inner.name, SemaType.I32, "rt_i32_field($scrut, 1)", owned = false)
        } else if (pattern is NamePattern && pattern.inner == null && pattern.name !in variantInfo) {
            declareLocal(pattern.name, ty, scrut, owned = false)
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
        val values = expr.fields.associate { it.first to hold(emitExpr(it.second, own = true), it.second.type) }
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

    private fun releaseFrame(frame: List<Binding>) {
        for (binding in frame.asReversed()) if (binding.owned) releaseValue(binding.code, binding.type)
    }

    private fun retainValue(code: String, ty: SemaType) = manageValue(code, ty, retain = true)
    private fun releaseValue(code: String, ty: SemaType) = manageValue(code, ty, retain = false)

    private fun manageValue(code: String, ty: SemaType, retain: Boolean) {
        if (ty is SemaType.Or) {
            line("if ($code.ok) {")
            indent { manageValue("$code.value", ty.ok, retain) }
            line("} else {")
            indent { manageValue("$code.error", ty.err, retain) }
            line("}")
        } else if (repr(ty) == Repr.Obj) {
            line("rt_${if (retain) "retain" else "release"}($code);")
        }
    }

    private fun releaseAll() {
        for ((v, ty) in pendingTemps.asReversed()) releaseValue(v.code, ty)
        for (frame in scope.reversed()) releaseFrame(frame)
    }

    private fun hold(v: V, ty: SemaType): V {
        if (v.release && repr(ty) in setOf(Repr.Obj, Repr.Res)) pendingTemps += v to ty
        return v
    }

    private inline fun withTemps(block: () -> V): V {
        val start = pendingTemps.size
        try {
            return block()
        } finally {
            // 正常路径已由所属表达式释放/转移；登记仅用于该表达式内的提前退出。
            pendingTemps.subList(start, pendingTemps.size).clear()
        }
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
        is NamedType if ast.name == "Result" -> Repr.Res
        is NamedType if ast.name == "Unit" -> Repr.Unit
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

    private fun orParts(ast: TypeAst?): Pair<SemaType, SemaType>? =
        resultParts(ast)?.let { semaOf(it.first) to semaOf(it.second) }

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
            "Result" -> SemaType.Or(semaOf(ast.args[0]), semaOf(ast.args[1]))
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
        is SemaType.Or -> "nested_${resName(ty.ok, ty.err)}_end"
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
        if (ty is SemaType.Or) cType(ty)
        else if (ty is SemaType.Struct && ty.name in flat) ty.name else scalarC(repr(ty))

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
    private fun local(name: String): String {
        for (frame in scope.reversed()) frame.lastOrNull { it.name == name }?.let { return it.code }
        return "v_$name"
    }

    private fun declareLocal(name: String, ty: SemaType, value: String, owned: Boolean = true): String {
        val code = if (usedLocalNames.add(name)) "v_$name" else "v_${name}_${tmp++}"
        line("${resFieldC(ty)} $code = $value;")
        scope.last() += Binding(name, code, ty, owned)
        return code
    }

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
