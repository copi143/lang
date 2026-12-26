package lumos.core.lowering

import lumos.ast.SemaType
import lumos.ast.VariantSymbol
import lumos.ast.core.*
import lumos.ast.low.*

/**
 * 栈化执行（P1a，决策在 Core 层的 Stackify pass，标记为 CoreBindStmt.stackSlot）：
 * 栈槽 = `[i128 伪头, 原布局]` 的 alloca——伪头 16 字节使 objFieldSlot/
 * recordI32Slot 的"Obj 头 + 偏移"寻址原样命中；槽即对象本体（lowerName
 * 对栈名直接返回槽地址，不 load）。
 *
 * rc 消除是结构性的：栈名 LV.owned 恒 false——borrowReceiver/dropOwnedTemp
 * 的 owned 守卫天然 no-op；栈名不登记 ownedScopes（无帧释放）。逃逸白名单
 * 由 Core 层判定（Stackify/LocalUseRules，CoreVerifier 契约验证），本文件
 * 纯机械执行。栈化收益与保守边界见 Stackify.kt 头注。
 */
internal fun CoreToLow.FunctionLowering.lowerStackBind(stmt: CoreBindStmt) {
    stackSlots += stmt.slotId!!
    when (val ctor = stmt.value) {
        is CoreNewExpr -> {
            val decl = ctx.structDecls.getValue(ctor.typeName)
            val fieldSema = ctor.fields.associate { (name, e) -> name to e.type }
            // 带对象字段的 MIXED 记录:对象字段有所有权账目,走单独路径(帧尾逐字段释放)。
            if (decl.fields.any { isObj(fieldSema.getValue(it.name)) }) {
                lowerStackMixedRecord(stmt, ctor, fieldSema)
                return
            }
            // 求值全部字段(候选保证全标量,无接管/复制语义)。
            val values = LinkedHashMap<String, LowValue>()
            for ((name, e) in ctor.fields) values[name] = lowerExpr(e).value
            val slot = builder.alloca(stackStructSlotTy(ctor.typeName, decl.fields.map { it.sema ?: SemaType.Unit }), stmt.name)
            defineSlot(stmt.slotId!!, slot)
            decl.fields.forEach { f ->
                var v = values[f.name] ?: zeroValue(LowI32)
                val fs = fieldSema[f.name] ?: SemaType.Unit
                if (fs == SemaType.Bool) v = widenBoolToI32(v)
                val s = ctx.fieldSlot(ctor.typeName, f.name)
                builder.emit(LowStore(objFieldSlot(slot, s.offset), v, align = s.align))
            }
        }

        is CoreCallExpr -> {
            val sym = (ctor.callee as CoreNameExpr).symbol as VariantSymbol
            // 载荷求值(候选保证标量)。
            val payload = ctor.args.singleOrNull()?.let { lowerExpr(it).value }
            val slotCount = ctx.variantSlotCount.getValue(sym.variantTypeName)
            val slot = builder.alloca(stackVariantSlotTy(sym.variantTypeName, slotCount), stmt.name)
            defineSlot(stmt.slotId!!, slot)
            // tag 在 i32 槽 0,载荷 i32 槽 1(record 变体的槽约定;bool 载荷加宽)。
            inlineI32Store(recordI32Slot(slot, 0), LowConstInt(sym.tag.toLong(), LowI32))
            if (payload != null) {
                var p = payload
                if (sym.payload == SemaType.Bool) p = widenBoolToI32(p)
                inlineI32Store(recordI32Slot(slot, 1), p)
            }
        }

        is CoreMutNewExpr -> {
            // mut 盒消除(单别名,Core 层判定):伪头槽 [I128, T] 直接装初值——
            // boxSlotRead/assignDeref 的 objFieldSlot(槽, 0) 寻址原样命中
            // (P2 寻址通用),读写路径零改动;无盒 Obj、无 rc 账目。
            val elem = (ctor.type as? SemaType.Mut)?.elem ?: SemaType.Error
            var v = lowerExpr(ctor.value).value
            if (elem == SemaType.Bool) v = widenBoolToI32(v)
            val slot = builder.alloca(stackMutSlotTy(elem), stmt.name)
            defineSlot(stmt.slotId!!, slot)
            builder.emit(LowStore(objFieldSlot(slot, 0), v))
        }

        is CoreLambdaExpr -> {
            // lambda 栈化(F1c,StackifyLambda 判定):{fn, env, drop} 三字段
            // 值放栈槽(零堆零 rc)——[i128 伪头, fn, env, drop] 与堆闭包
            // Obj+payload 同布局,间接调用(rt_closure_fn/env)与 lambda 体
            // 调用对栈闭包指针原样工作。v1 候选保证全标量捕获(env = 捕获
            // 槽数组,无 drop 函数)且无非局部退出(env 无 nl/转发槽——
            // 布局与 runLambda 的 capBase=0 对齐)。
            val lam = ctor
            val retType = if (ctx.isVoidType(lam.inferredRetType)) null else ctx.lowTypeOf(lam.inferredRetType)
            val lamName = "lambda.${ctx.lambdaCounter++}"
            val lamCtx = LambdaCtx(
                lam, lamName, retType,
                lam.captures.mapIndexed { i, c -> c.name to i }.toMap(),
                hasNl = false,
                nlType = null,
                lambdaNlTypes = emptyList(),
            )
            val body = newLambdaLowering(null, sigs, lamCtx).runLambda()
            ctx.extraFns += body

            // 栈闭包块:[i128 伪头, fn, env, drop](与 rt_new_closure 的
            // Obj 头 16B + {fn, env, drop} payload 同布局)。
            val block = builder.alloca(
                LowType.Struct(
                    "closure\$stk",
                    listOf(STACK_HEADER, LowType.Ptr(null), LowType.Ptr(null), LowType.Ptr(null)),
                ),
                stmt.name,
            )
            // fn 指针字段(payload+0)。
            builder.emit(LowStore(objFieldSlot(block, 0), LowFuncRef(lamName, LowType.Func(
                listOf(LowType.Ptr(null)) + lam.params.map { ctx.lowTypeOf(it.second) },
                retType,
            ))))
            // env 块:标量捕获直存栈上的 env 槽(捕获源 load;无 retain——
            // 源与 lambda 同帧,标量无 rc)。与堆闭包同一布局(EnvCaptureLayout):
            // 8 字节槽栅格,逐单元写入,与 LowEnvLoad 的读法对称。此前 env 块的
            // 类型是「捕获类型组成的结构体」、却按「捕获序号 × 结构体大小」寻址——
            // 第二个捕获起写到块外,lambda 体按 槽号 × 8 读到的不是它。
            val layout = EnvCaptureLayout.of(lam.captures.map { ctx.lowTypeOf(it.type) }, 0)
            val envBlock = builder.alloca(
                LowType.Struct("env\$stk", List(layout.slots) { LowI64 }), "env.stk"
            )
            // opaque 基址 + 字节索引:按 env 槽的字节偏移寻址(带 pointee 的基址会按
            // 元素大小缩放索引)。
            val envOpaque = builder.temp(LowType.Ptr(null))
            builder.emit(LowCast(envOpaque, envBlock, LowType.Ptr(null), LowCastKind.BitCast))
            lam.captures.forEachIndexed { ci, cap ->
                val ty = ctx.lowTypeOf(cap.type)
                // 捕获的槽按**外层**绑定身份取(SlotResolve 解析目标)。
                val srcSlot = slots[cap.slotId ?: error("CoreToLow: 捕获 ${cap.name} 未解析外层绑定")]
                    ?: error("CoreToLow: 未知捕获源 ${cap.name}")
                emitCaptureCells(srcSlot, ty, layout.cells(ci)) { v, cellTy, cellSlot ->
                    val capAddr = builder.temp(LowType.Ptr(cellTy))
                    builder.emit(
                        LowGep(
                            capAddr, envOpaque,
                            listOf(LowConstInt((cellSlot * 8).toLong(), LowI32)),
                            byteIndexed = true,
                        )
                    )
                    builder.emit(LowStore(capAddr, v, align = ctx.envCellAlign(cellTy)))
                }
            }
            // env/drop 字段紧随 fn、按指针宽度排列(与 rt 的 struct Closure 同布局)。
            // 32 位目标是 +4/+8(块共 28 字节)——按 8 字节写会把 drop 写到块外,踩坏
            // 相邻的栈槽。标量捕获无 drop,写 null。
            builder.emit(LowStore(objFieldSlot(block, ctx.ptrBytes), envBlock))
            builder.emit(LowStore(objFieldSlot(block, 2 * ctx.ptrBytes), LowConstNull(LowType.Ptr(null))))
            // 登记用 opaque 句柄(与堆闭包同型 Ptr(null);同地址——间接调用
            // 侧的 rt_closure_fn/env 读字段原样工作)。
            val opaque = builder.temp(LowType.Ptr(null))
            builder.emit(LowCast(opaque, block, LowType.Ptr(null), LowCastKind.BitCast))
            defineSlot(stmt.slotId!!, opaque)
        }

        is CoreNameExpr -> {
            val sym = ctor.symbol
            if (sym is VariantSymbol) {
                // 无载荷变体的引用:tag 槽即对象。
                val slot = builder.alloca(stackVariantSlotTy(sym.variantTypeName, 1), stmt.name)
                defineSlot(stmt.slotId!!, slot)
                inlineI32Store(recordI32Slot(slot, 0), LowConstInt(sym.tag.toLong(), LowI32))
            } else {
                // 转名 bind(bind(p, NameExpr(t))):槽直通——源名的 bind 在前,
                // 槽已建;val 不可重绑,别名共享同一槽是安全的。
                defineSlot(stmt.slotId!!, slots.getValue(ctor.bindingSlot()))
            }
        }

        else -> error("CoreToLow: 栈化绑定形态不在候选集内(${stmt.name})")
    }
}

/**
 * 栈上 MIXED 记录(带对象字段的值 struct;判定见 Stackify.isMixedStructCtor):槽 =
 * [伪头, MIXED payload(8 字节掩码头 + 字段)],登记为不透明句柄——字段读
 * (rt_slot_obj)与寻址同堆记录。对象字段的所有权与堆记录逐条对应:构造时
 * rt_set_slot_obj 的「retain 新值 / owned 转移」在此内联为 store + 借用 retain
 * (rt_set_slot_obj 还会 release 槽内旧值,栈槽初值未定义,不能直接调它);释放时机
 * 与堆记录被 release 的时机相同(记录所属的词法帧:块尾、break/continue/return/
 * fail 的提前释放),只是记录本体不 free,改为逐对象字段 release
 * (OwnedEntry.StackRecord → releaseStackRecord,即 rt_free_obj 的 RT_MIXED 分支)。
 */
internal fun CoreToLow.FunctionLowering.lowerStackMixedRecord(
    stmt: CoreBindStmt,
    ctor: CoreNewExpr,
    fieldSema: Map<String, SemaType>,
) {
    val decl = ctx.structDecls.getValue(ctor.typeName)
    // 求值全部字段(顺序同堆路径;全部写完才登记帧释放——字段求值的失败路径不留半成品)。
    val values = LinkedHashMap<String, LowValue>()
    val ownedFields = HashMap<String, Boolean>()
    for ((name, e) in ctor.fields) {
        val v = lowerExpr(e)
        values[name] = v.value
        ownedFields[name] = v.owned
    }
    val payloadSize = ctx.structPayloadSizes.getValue(ctor.typeName)
    val slots = ctx.structFieldSlots.getValue(ctor.typeName)
    // 栈槽必须装下每个字段:偏移与 payload 大小出自同一张布局表(buildStructLayouts),
    // 字段末端超出 payload 意味着两者失配——此后每次字段访问都会越出 alloca。
    slots.forEachIndexed { i, s ->
        check(s.offset + s.size <= payloadSize) {
            "CoreToLow: MIXED 记录 ${ctor.typeName} 的字段 ${decl.fields[i].name} 超出 payload" +
                "(偏移 ${s.offset} + ${s.size} 字节 > $payloadSize)"
        }
    }
    val slot = builder.alloca(stackMixedSlotTy(ctor.typeName, payloadSize), stmt.name)
    // MIXED payload 头:低 4 字节是对象槽掩码(与 rt_new_mixed 写入的一致),其余清零。
    inlineI32Store(objFieldSlot(slot, 0), LowConstInt(mixedMask(ctor.typeName, fieldSema).toLong(), LowI32))
    inlineI32Store(objFieldSlot(slot, 4), ctx.zeroI32)
    val objFieldOffsets = mutableListOf<Int>()
    decl.fields.forEachIndexed { i, f ->
        val fs = fieldSema.getValue(f.name)
        val s = slots[i]
        val addr = objFieldSlot(slot, s.offset)
        if (isObj(fs)) {
            val v = values[f.name] ?: zeroValue(objPtr)
            builder.emit(LowStore(addr, v, align = 8))
            if (ownedFields[f.name] != true) retain(v, objPtr)
            objFieldOffsets += s.offset
        } else {
            var v = values[f.name] ?: zeroValue(LowI32)
            if (fs == SemaType.Bool) v = widenBoolToI32(v)
            builder.emit(LowStore(addr, v, align = s.align))
        }
    }
    val handle = builder.temp(objPtr)
    builder.emit(LowCast(handle, slot, objPtr, LowCastKind.BitCast))
    defineSlot(stmt.slotId!!, handle)
    ownedScopes.last() += OwnedEntry.StackRecord(handle, objFieldOffsets)
}

/** 伪头 i128:16 字节,对齐 16——与 Obj 头同宽,字段偏移整体后移 16。 */
private val STACK_HEADER = LowType.Int(128)

/**
 * MIXED 记录的栈槽类型:[伪头, payloadSize/8 × i64]——MIXED payload 以 8 字节掩码头
 * 起、按 8 字节取整;字段经 objFieldSlot 的字节偏移与显式对齐访问,槽类型只需总大小
 * 与对齐(不小于 8)正确。
 */
private fun stackMixedSlotTy(name: String, payloadSize: Int): LowType.Struct =
    LowType.Struct("$name\$stk", listOf(STACK_HEADER) + List(payloadSize / 8) { LowI64 })

/**
 * 单逃逸装箱(F1b):栈槽拷贝成 rt 对象——struct 逐字段(候选保证全标量)、
 * record 变体的 tag/payload(recordI32Slot 双侧直拷)。产物 owned=true,
 * 由逃逸位(传参/存储)的消费方接管。
 */
internal fun CoreToLow.FunctionLowering.boxStackSlot(slot: LowValue, sema: SemaType): LowValue = when (sema) {
    is SemaType.Struct -> {
        val id = ctx.structIds.getValue(sema.name)
        val size = ctx.structPayloadSizes.getValue(sema.name)
        val obj = builder.temp(objPtr)
        callRt(obj, "rt_new_record", listOf(LowConstInt(id.toLong(), LowI32), LowConstInt(size.toLong(), LowI32)))
        val decl = ctx.structDecls.getValue(sema.name)
        val slots = ctx.structFieldSlots.getValue(sema.name)
        decl.fields.forEachIndexed { i, f ->
            val fs = f.sema ?: SemaType.Unit
            val ty = ctx.lowTypeOf(fs)
            val v = builder.temp(ty)
            builder.emit(LowLoad(v, objFieldSlot(slot, slots[i].offset), ty, align = slots[i].align))
            builder.emit(LowStore(objFieldSlot(obj, slots[i].offset), v, align = slots[i].align))
        }
        obj
    }

    is SemaType.Variant -> {
        val slotCount = ctx.variantSlotCount.getValue(sema.name)
        val id = ctx.structIds.getValue(sema.name)
        val obj = builder.temp(objPtr)
        callRt(obj, "rt_new_record", listOf(LowConstInt(id.toLong(), LowI32), LowConstInt((slotCount * 4).toLong(), LowI32)))
        for (i in 0 until slotCount) {
            val v = inlineI32Load(recordI32Slot(slot, i))
            inlineI32Store(recordI32Slot(obj, i), v)
        }
        obj
    }

    else -> error("CoreToLow: 栈化逃逸装箱只支持 struct/variant(得到 $sema)")
}

/** struct 的栈槽类型:[伪头, 原字段布局](LLVM 自然对齐 = buildStructLayouts 的 offset 规则)。 */
internal fun CoreToLow.FunctionLowering.stackStructSlotTy(name: String, fieldSema: List<SemaType>): LowType.Struct =
    LowType.Struct("$name\$stk", listOf(STACK_HEADER) + fieldSema.map { ctx.lowTypeOf(it) })

/** record 变体的栈槽类型:[伪头, slotCount × i32](tag/payload 槽约定)。 */
private fun CoreToLow.FunctionLowering.stackVariantSlotTy(name: String, slotCount: Int): LowType.Struct =
    LowType.Struct("$name\$stk", listOf(STACK_HEADER) + List(slotCount) { LowI32 })

/** mut 盒消除后的栈槽:[伪头, 元素](元素按 8 字节栅格对齐,与盒单槽约定一致)。 */
private fun CoreToLow.FunctionLowering.stackMutSlotTy(elem: SemaType): LowType.Struct =
    LowType.Struct("mut\$stk", listOf(STACK_HEADER, ctx.lowTypeOf(elem)))
