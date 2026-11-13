package lumos.low

import lumos.ast.low.*

/**
 * Low-level AST 的内部不变量检查。
 *
 * 与 CoreCheck 同样定位：下降器产出的结构自洽性兜底，违反时以异常终止。
 * 当前覆盖：
 * - 每个函数有基本块，块标签唯一，终结符引用的块都存在，跳转参数个数匹配；
 * - SSA：每个 temp 恰好定义一次，每处 use 都有定义（支配性检查随后续阶段补充）；
 * - 指令操作数类型一致（含 `LowType.Ptr(null)` 作为指针通配）；
 * - `LowReturn` 与函数签名一致。
 *
 * 所有权配对（retain/release）与支配树分析属 P2/P5，占位不查。
 */
class LowCheck(private val module: LowModule) {
    fun check() {
        for (fn in module.functions) checkFunction(fn)
    }

    private fun checkFunction(fn: LowFunction) {
        // ffi 外部函数仅有签名声明，无函数体，跳过基本块检查。
        if (fn.isFfi && fn.blocks.isEmpty()) return
        check(fn.blocks.isNotEmpty()) { "LowCheck: 函数 ${fn.name} 没有基本块" }
        val labels = mutableSetOf<String>()
        fn.blocks.forEach { b ->
            check(labels.add(b.label)) { "LowCheck: 重复的块标签 ${b.label}（${fn.name}）" }
        }
        val byLabel = fn.blocks.associateBy { it.label }

        // SSA 唯一定义。
        val defs = mutableMapOf<Int, LowType>()
        for (b in fn.blocks) {
            for (inst in b.instructions) {
                defOf(inst)?.let { d ->
                    check(dsPut(defs, d)) { "LowCheck: temp %${d.id} 在 ${fn.name} 被定义多次" }
                }
            }
        }

        for (b in fn.blocks) {
            val where = "${fn.name}@${b.label}"
            val used = mutableListOf<LowValue>()
            for (inst in b.instructions) {
                used += usesOf(inst)
                checkInst(inst, where)
            }
            used += usesOfTerminator(b.terminator)
            checkTerminator(b.terminator, byLabel, fn, where)
            for (v in used) {
                if (v is LowTemp) {
                    check(defs.containsKey(v.id)) { "LowCheck: $where 使用了未定义的 temp %${v.id}" }
                }
            }
        }
    }

    // ------------------------------------------------------------- defs/uses

    private fun dsPut(defs: MutableMap<Int, LowType>, t: LowTemp): Boolean =
        defs.put(t.id, t.type) == null

    /** 指令的结果定义；alloca 的结果是槽指针。 */
    private fun defOf(inst: LowInst): LowTemp? = when (inst) {
        is LowAlloca -> inst.result
        is LowLoad -> inst.result
        is LowGep -> inst.result
        is LowBin -> inst.result
        is LowCmp -> inst.result
        is LowCast -> inst.result
        is LowSelect -> inst.result
        is LowCall -> inst.result
        is LowCallIndirect -> inst.result
        is LowClosureCreate -> inst.result
        is LowEnvLoad -> inst.result
        is LowClone -> inst.result
        is LowCow -> inst.result
        is LowVectorBin -> inst.result
        is LowVectorCmp -> inst.result
        is LowVectorSelect -> inst.result
        is LowVectorSplat -> inst.result
        is LowVectorExtract -> inst.result
        is LowVectorInsert -> inst.result
        is LowVectorShuffle -> inst.result
        is LowVectorReduce -> inst.result
        is LowVectorCast -> inst.result
        // 无结果指令。
        is LowStore, is LowEnvStore, is LowRetain, is LowRelease -> null
    }

    private fun usesOf(inst: LowInst): List<LowValue> = when (inst) {
        is LowAlloca -> emptyList()
        is LowLoad -> listOf(inst.ptr)
        is LowStore -> listOfNotNull(inst.ptr, inst.value)
        is LowGep -> listOf(inst.base) + inst.indices
        is LowBin -> listOf(inst.left, inst.right)
        is LowCmp -> listOf(inst.left, inst.right)
        is LowCast -> listOf(inst.value)
        is LowSelect -> listOf(inst.cond, inst.thenValue, inst.elseValue)
        is LowCall -> listOf(inst.callee) + inst.args
        is LowCallIndirect -> listOfNotNull(inst.fn, inst.env) + inst.args
        is LowClosureCreate -> listOfNotNull(inst.fn, inst.dropFn) + inst.captures.map { it.value }
        is LowEnvLoad -> listOf(inst.env)
        is LowEnvStore -> listOf(inst.env, inst.value)
        is LowRetain -> listOf(inst.value)
        is LowRelease -> listOf(inst.value)
        is LowClone -> listOf(inst.value)
        is LowCow -> listOf(inst.ptr)
        is LowVectorBin -> listOf(inst.left, inst.right)
        is LowVectorCmp -> listOf(inst.left, inst.right)
        is LowVectorSelect -> listOf(inst.cond, inst.thenValue, inst.elseValue)
        is LowVectorSplat -> listOf(inst.scalar)
        is LowVectorExtract -> listOf(inst.vector)
        is LowVectorInsert -> listOf(inst.vector, inst.scalar)
        is LowVectorShuffle -> listOf(inst.left, inst.right)
        is LowVectorReduce -> listOf(inst.vector)
        is LowVectorCast -> listOf(inst.value)
    }

    private fun usesOfTerminator(t: LowTerminator): List<LowValue> = when (t) {
        is LowBr -> t.args
        is LowCondBr -> listOf(t.cond) + t.thenArgs + t.elseArgs
        is LowSwitch -> listOf(t.value)
        is LowReturn -> listOfNotNull(t.value)
        is LowUnreachable -> emptyList()
    }

    // ------------------------------------------------------------ type rules

    private fun typeOf(v: LowValue): LowType? = when (v) {
        is LowTemp -> v.type
        is LowParamRef -> v.type
        is LowConstInt -> v.type
        is LowConstFloat -> v.type
        is LowConstWide -> v.type
        is LowConstNull -> v.type
        is LowFuncRef -> v.type
        is LowGlobalRef -> v.type
        is LowConstString -> null
        LowUnitValue -> null
    }

    /** `LowType.Ptr(null)` 是不透明指针（opaque pointer），与任意类型兼容。 */
    private fun compatible(expected: LowType?, actual: LowType?): Boolean = when {
        expected == null || actual == null -> true
        expected == actual -> true
        // 任意一边是 opaque 指针（pointee 为 null），与任何类型兼容
        (expected is LowType.Ptr && expected.pointee == null) ||
        (actual is LowType.Ptr && actual.pointee == null) -> true
        else -> false
    }

    private fun isNumeric(t: LowType?) = t is LowType.Int || t is LowType.Float

    private fun checkOperand(v: LowValue, expected: LowType?, where: String, what: String) {
        val actual = typeOf(v)
        check(compatible(expected, actual)) {
            "LowCheck: $where 的 $what 期望 $expected，实际 $actual"
        }
    }

    private fun checkSame(left: LowValue, right: LowValue, where: String, what: String) {
        val lt = typeOf(left)
        val rt = typeOf(right)
        check(compatible(lt, rt)) { "LowCheck: $where 的 $what 两侧类型不一致：$lt vs $rt" }
    }

    private fun checkInst(inst: LowInst, where: String) {
        when (inst) {
            is LowAlloca ->
                check(inst.result.type is LowType.Ptr) { "LowCheck: $where 的 alloca 结果必须是指针" }

            is LowLoad -> {
                check(typeOf(inst.ptr) is LowType.Ptr) { "LowCheck: $where 的 load 目标必须是指针" }
                val pointee = (typeOf(inst.ptr) as? LowType.Ptr)?.pointee
                checkOperand(inst.ptr, null, where, "指针")
                check(compatible(pointee, inst.type)) {
                    "LowCheck: $where 的 load 类型 ${inst.type} 与指针 pointee $pointee 不一致"
                }
            }

            is LowStore -> {
                check(typeOf(inst.ptr) is LowType.Ptr) { "LowCheck: $where 的 store 目标必须是指针" }
                val pointee = (typeOf(inst.ptr) as? LowType.Ptr)?.pointee
                check(compatible(pointee, typeOf(inst.value))) {
                    "LowCheck: $where 的 store 值 ${typeOf(inst.value)} 与 pointee $pointee 不一致"
                }
            }

            is LowGep ->
                check(typeOf(inst.base) is LowType.Ptr) { "LowCheck: $where 的 gep 基址必须是指针" }

            is LowBin -> {
                checkSame(inst.left, inst.right, where, "二元运算")
                check(isNumeric(typeOf(inst.left))) { "LowCheck: $where 的二元运算操作数不是数值" }
                check(compatible(typeOf(inst.left), inst.result.type)) {
                    "LowCheck: $where 的二元运算结果类型与操作数不一致"
                }
            }

            is LowCmp -> {
                checkSame(inst.left, inst.right, where, "比较")
                check(inst.result.type == LowI1) { "LowCheck: $where 的比较结果必须是 i1" }
            }

            is LowCast ->
                check(isNumeric(inst.to) || inst.to is LowType.Ptr) {
                    "LowCheck: $where 的 cast 目标必须是数值或指针"
                }

            is LowSelect -> {
                check(typeOf(inst.cond) == LowI1) {
                    "LowCheck: $where 的 select 条件必须是 i1"
                }
                checkSame(inst.thenValue, inst.elseValue, where, "select")
                check(compatible(typeOf(inst.thenValue), inst.result.type)) {
                    "LowCheck: $where 的 select 结果类型与分支不一致"
                }
            }

            is LowCall -> {
                val fn = typeOf(inst.callee) as? LowType.Func
                check(fn != null) { "LowCheck: $where 的被调者必须是函数引用" }
                if (fn != null) {
                    check(fn.params.size == inst.args.size) {
                        "LowCheck: $where 的调用实参数 ${inst.args.size} 与形参数 ${fn.params.size} 不一致"
                    }
                    inst.args.forEachIndexed { i, a ->
                        checkOperand(a, fn.params[i], where, "第 $i 个实参")
                    }
                    inst.result?.let { r ->
                        check(compatible(fn.ret, r.type)) {
                            "LowCheck: $where 的调用结果类型与签名不一致"
                        }
                    }
                }
            }

            // 以下指令尚未由 CoreToLow 生成；规则随下降实现补充，这里只保证类型可查。
            is LowCallIndirect, is LowClosureCreate, is LowEnvLoad, is LowEnvStore,
            is LowRetain, is LowRelease, is LowClone, is LowCow,
            is LowVectorBin, is LowVectorCmp, is LowVectorSelect, is LowVectorSplat,
            is LowVectorExtract, is LowVectorInsert, is LowVectorShuffle,
            is LowVectorReduce, is LowVectorCast -> Unit
        }
    }

    private fun checkTerminator(
        term: LowTerminator,
        byLabel: Map<String, LowBlock>,
        fn: LowFunction,
        where: String,
    ) {
        fun target(label: String, args: List<LowValue>, what: String) {
            val dest = byLabel[label]
            check(dest != null) { "LowCheck: $where 的 $what 跳转到不存在的块 $label" }
            if (dest != null) {
                check(dest.params.size == args.size) {
                    "LowCheck: $where 跳转 $label 的参数个数 ${args.size} 与块参数 ${dest.params.size} 不一致"
                }
            }
        }

        when (term) {
            is LowBr -> target(term.dest, term.args, "br")
            is LowCondBr -> {
                check(typeOf(term.cond) == LowI1) { "LowCheck: $where 的条件跳转条件必须是 i1" }
                target(term.thenBlock, term.thenArgs, "then")
                target(term.elseBlock, term.elseArgs, "else")
            }

            is LowSwitch -> {
                check(isNumeric(typeOf(term.value))) { "LowCheck: $where 的 switch 值必须是数值" }
                term.cases.forEach { (tag, label) -> target(label, emptyList(), "case $tag") }
                target(term.default, emptyList(), "default")
            }

            is LowReturn -> {
                val v = term.value
                when {
                    fn.ret == null ->
                        check(v == null || v === LowUnitValue || typeOf(v) == null) {
                            "LowCheck: $where 的 void 函数不能返回值"
                        }

                    v == null ->
                        check(fn.ret == null) { "LowCheck: $where 缺少返回值" }

                    else -> checkOperand(v, fn.ret, where, "返回值")
                }
            }

            is LowUnreachable -> Unit
        }
    }
}
