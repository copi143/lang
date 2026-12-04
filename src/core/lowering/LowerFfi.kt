package lumos.core.lowering

import lumos.ast.SemaType
import lumos.ast.core.CoreDerefExpr
import lumos.ast.core.CoreDerefLValue
import lumos.ast.core.CoreFieldLValue
import lumos.ast.core.CoreIndexLValue
import lumos.ast.core.CoreLValue
import lumos.ast.core.CoreNameLValue
import lumos.ast.core.CoreNewExpr
import lumos.ast.low.LowCast
import lumos.ast.low.LowCastKind
import lumos.ast.low.LowConstInt
import lumos.ast.low.LowGep
import lumos.ast.low.LowI1
import lumos.ast.low.LowI8
import lumos.ast.low.LowI32
import lumos.ast.low.LowI64
import lumos.ast.low.LowF64
import lumos.ast.low.LowLoad
import lumos.ast.low.LowStore
import lumos.ast.low.LowType
import lumos.ast.low.LowValue
import lumos.low.FfiSigPlan
import lumos.low.FfiChunk

/**
 * ffi struct 值模型:值为指向 C 布局内存的指针——
 * - 构造在当前帧 alloca(owned);绑定/赋值按值语义逐字节复制(借用源复制到新 alloca);
 * - 字段访问 = GEP(非打包字面结构体布局与 C 一致);
 * - 值不能从普通函数返回、不能被 lambda 捕获(v1,sema 点名);
 * - 可嵌入托管 struct(纯 C 字节,克隆/比较/释放天然正确);
 * - 跨 ffi 边界:按 SysV 块装填寄存器或 byval;普通 struct 经隐式视图物化转换。
 */

/** ffi struct 构造：alloca + 逐字段 GEP store(纯 C 内存,无 rt 调用)。owned=独占新内存。 */
internal fun CoreToLow.FunctionLowering.lowerFfiNew(expr: CoreNewExpr): LV {
    val decl = ctx.ffiStructDecls.getValue(expr.typeName)
    val structTy = ctx.ffiStructTypes.getValue(expr.typeName)
    val slot = builder.alloca(structTy, "ffi.${expr.typeName}")
    for ((i, f) in decl.fields.withIndex()) {
        val arg = expr.fields.firstOrNull { it.first == f.name }?.second
            ?: error("CoreToLow: ffi struct ${expr.typeName} 缺字段 ${f.name}")
        val v = lowerExpr(arg)
        val fp = builder.temp(LowType.Ptr(structTy.fields[i]))
        builder.emit(LowGep(fp, slot, listOf(LowConstInt(i.toLong(), LowI32))))
        when {
            // 字段为嵌套 ffi struct:值即指针,逐字节复制进内联槽。
            arg.type is SemaType.FfiStruct -> copyFfiBytes(structTy.fields[i] as LowType.Struct, v.value, fp)
            // bool 字段按 i8 落槽(与字段写路径 storeFfiField 同款截断)。
            arg.type == SemaType.Bool -> {
                val b = builder.temp(LowI8)
                builder.emit(LowCast(b, v.value, LowI8, LowCastKind.Trunc))
                builder.emit(LowStore(fp, b))
            }
            else -> builder.emit(LowStore(fp, v.value))
        }
        if (v.owned && isObj(arg.type)) release(v.value, ctx.lowTypeOf(arg.type))
    }
    return LV(slot, owned = true)
}

/** ffi struct 字段读取(GEP):标量 load;嵌套 ffi struct 返回内联地址(借用)。 */
internal fun CoreToLow.FunctionLowering.lowerFfiField(
    structTy: LowType.Struct,
    base: LowValue,
    index: Int,
    sema: SemaType,
): LV {
    val fp = builder.temp(LowType.Ptr(structTy.fields[index]))
    builder.emit(LowGep(fp, base, listOf(LowConstInt(index.toLong(), LowI32))))
    return when {
        sema is SemaType.FfiStruct -> LV(fp, false)
        sema == SemaType.Bool -> {
            val raw = builder.temp(LowI8)
            builder.emit(LowLoad(raw, fp, LowI8))
            val w = builder.temp(LowI32)
            builder.emit(LowCast(w, raw, LowI32, LowCastKind.ZExt))
            LV(w, false)
        }
        else -> {
            val raw = builder.temp(structTy.fields[index])
            builder.emit(LowLoad(raw, fp, structTy.fields[index]))
            LV(raw, false)
        }
    }
}

/** ffi struct 字段写入(GEP):标量直存;嵌套 ffi struct 逐字节复制。 */
internal fun CoreToLow.FunctionLowering.storeFfiField(
    structTy: LowType.Struct,
    base: LowValue,
    index: Int,
    sema: SemaType,
    value: LowValue,
) {
    val fp = builder.temp(LowType.Ptr(structTy.fields[index]))
    builder.emit(LowGep(fp, base, listOf(LowConstInt(index.toLong(), LowI32))))
    when {
        sema is SemaType.FfiStruct -> copyFfiBytes(structTy.fields[index] as LowType.Struct, value, fp)
        sema == SemaType.Bool -> {
            val b = builder.temp(LowI8)
            builder.emit(LowCast(b, value, LowI8, LowCastKind.Trunc))
            builder.emit(LowStore(fp, b))
        }
        else -> builder.emit(LowStore(fp, value))
    }
}

/** ffi 值字节复制：src(指向 C 内存) → dst 内存(聚合 load/store)。 */
internal fun CoreToLow.FunctionLowering.copyFfiBytes(structTy: LowType.Struct, src: LowValue, dstMem: LowValue) {
    val tmp = builder.temp(structTy)
    builder.emit(LowLoad(tmp, src, structTy))
    builder.emit(LowStore(dstMem, tmp))
}

/** 把托管 struct 记录物化为 C 视图：alloca 视图 + 逐字段从记录拷贝。 */
internal fun CoreToLow.FunctionLowering.materializeFfiView(name: String, record: LowValue): LowValue {
    val viewTy = ctx.ffiViewStructType(name)
    val slots = ctx.structFieldSlots.getValue(name)
    val view = builder.alloca(viewTy, "view.$name")
    val decl = ctx.structDecls.getValue(name)
    for ((i, f) in decl.fields.withIndex()) {
        val sema = f.sema ?: SemaType.Error
        val partA = slots[i]
        val fp = builder.temp(LowType.Ptr(viewTy.fields[i]))
        builder.emit(LowGep(fp, view, listOf(LowConstInt(i.toLong(), LowI32))))
        when {
            isObj(sema) -> error("CoreToLow: 视图字段域外的对象字段 ${f.name}")
            sema is SemaType.Struct -> {
                // 嵌套托管 struct:取记录槽里的记录指针,递归物化,内联进视图。
                val sub = builder.temp(objPtr)
                callRt(sub, "rt_slot_obj", listOf(record, LowConstInt(partA.unit.toLong(), LowI32)))
                val subView = materializeFfiView(sema.name, sub)
                copyFfiBytes(viewTy.fields[i] as LowType.Struct, subView, fp)
            }
            sema is SemaType.FfiStruct -> {
                // 内联 C 字节:整块拷贝。
                val srcTy = ctx.ffiStructTypes.getValue(sema.name)
                val sp = recordFieldAddrAs(record, partA.offset, srcTy)
                copyFfiBytes(srcTy, sp, fp)
            }
            sema == SemaType.Bool -> {
                val sp = recordFieldAddrAs(record, partA.offset, LowI32)
                val raw = builder.temp(LowI32)
                builder.emit(LowLoad(raw, sp, LowI32))
                val b = builder.temp(LowI8)
                builder.emit(LowCast(b, raw, LowI8, LowCastKind.Trunc))
                builder.emit(LowStore(fp, b))
            }
            else -> {
                val srcTy = ctx.lowTypeOf(sema)
                val sp = recordFieldAddrAs(record, partA.offset, srcTy)
                val sv = builder.temp(srcTy)
                builder.emit(LowLoad(sv, sp, srcTy))
                builder.emit(LowStore(fp, sv))
            }
        }
    }
    return view
}

/** 把 C 视图内存物化回托管 struct 记录（视图 → rt_new_record 逐字段拷贝）。 */
internal fun CoreToLow.FunctionLowering.materializeStructFromView(name: String, view: LowValue): LowValue {
    val viewTy = ctx.ffiViewStructType(name)
    val slots = ctx.structFieldSlots.getValue(name)
    val id = ctx.structIds.getValue(name)
    val payloadSize = ctx.structPayloadSizes.getValue(name)
    val obj = builder.temp(objPtr)
    callRt(obj, "rt_new_record", listOf(LowConstInt(id.toLong(), LowI32), LowConstInt(payloadSize.toLong(), LowI32)))
    val decl = ctx.structDecls.getValue(name)
    for ((i, f) in decl.fields.withIndex()) {
        val sema = f.sema ?: SemaType.Error
        val partA = slots[i]
        val fp = builder.temp(LowType.Ptr(viewTy.fields[i]))
        builder.emit(LowGep(fp, view, listOf(LowConstInt(i.toLong(), LowI32))))
        when {
            isObj(sema) -> error("CoreToLow: 视图字段域外的对象字段 ${f.name}")
            sema is SemaType.Struct -> {
                // 嵌套托管 struct:视图内联字节 → 物化为嵌套记录 → 存入对象槽。
                val subRecord = materializeStructFromView(sema.name, fp)
                callRt(null, "rt_set_slot_obj", listOf(obj, LowConstInt(partA.unit.toLong(), LowI32), subRecord))
            }
            sema is SemaType.FfiStruct -> {
                val srcTy = ctx.ffiStructTypes.getValue(sema.name)
                val dp = recordFieldAddrAs(obj, partA.offset, srcTy)
                copyFfiBytes(srcTy, fp, dp)
            }
            sema == SemaType.Bool -> {
                val raw = builder.temp(LowI8)
                builder.emit(LowLoad(raw, fp, LowI8))
                val w = builder.temp(LowI32)
                builder.emit(LowCast(w, raw, LowI32, LowCastKind.ZExt))
                val dp = recordFieldAddrAs(obj, partA.offset, LowI32)
                builder.emit(LowStore(dp, w))
            }
            else -> {
                val srcTy = ctx.lowTypeOf(sema)
                val sv = builder.temp(srcTy)
                builder.emit(LowLoad(sv, fp, srcTy))
                val dp = recordFieldAddrAs(obj, partA.offset, srcTy)
                builder.emit(LowStore(dp, sv))
            }
        }
    }
    return obj
}

/** LValue 的 sema 类型(名字=符号类型;字段=字段类型;解引用=解引用表达式类型)。 */
internal fun CoreToLow.FunctionLowering.lvalueSemaType(lv: CoreLValue): SemaType? = when (lv) {
    is CoreNameLValue -> lv.symbol?.type
    is CoreFieldLValue -> {
        val recv = lvalueSemaType(lv.receiver) ?: return null
        when (recv) {
            is SemaType.Struct -> ctx.structDecls.getValue(recv.name).fields.firstOrNull { it.name == lv.field }?.sema
            is SemaType.FfiStruct -> ctx.ffiStructDecls.getValue(recv.name).fields.firstOrNull { it.name == lv.field }?.sema
            else -> null
        }
    }
    is CoreDerefLValue -> (lv.expr.type as? SemaType.Mut)?.elem
    is CoreIndexLValue -> null
}

/** ffi struct 接收者的基址:绑定=槽内指针;解引用=Addr 值重解释;嵌套字段=GEP。 */
internal fun CoreToLow.FunctionLowering.ffiReceiverAddr(lv: CoreLValue, structTy: LowType.Struct): LowValue = when (lv) {
    is CoreDerefLValue -> {
        val raw = lowerExpr(lv.expr).value
        val typed = builder.temp(LowType.Ptr(structTy))
        builder.emit(LowCast(typed, raw, LowType.Ptr(structTy), LowCastKind.BitCast))
        typed
    }
    is CoreFieldLValue -> {
        val recvSema = lvalueSemaType(lv) ?: error("CoreToLow: ffi 字段接收者缺类型")
        val recvStructTy = when (recvSema) {
            is SemaType.FfiStruct -> ctx.ffiStructTypes.getValue(recvSema.name)
            else -> error("CoreToLow: ffi 字段接收者不是 ffi struct")
        }
        val index = ctx.ffiStructDecls.getValue(recvSema.name).fields.indexOfFirst { it.name == lv.field }
        val base = ffiReceiverAddr(lv.receiver, recvStructTy)
        val fp = builder.temp(LowType.Ptr(recvStructTy.fields[index]))
        builder.emit(LowGep(fp, base, listOf(LowConstInt(index.toLong(), LowI32))))
        fp
    }
    is CoreNameLValue -> {
        val slot = slots.getValue(lv.bindingSlot())
        val ptr = builder.temp(LowType.Ptr(structTy))
        builder.emit(LowLoad(ptr, slot, LowType.Ptr(structTy)))
        ptr
    }
    else -> error("CoreToLow: ffi 字段接收者形态不支持")
}

/** ffi 调用实参展开:标量直传;聚合按块装填或 byval;sret 先备结果内存。
 *  返回 (展开实参, sret 结果缓冲)。 */
internal fun CoreToLow.FunctionLowering.expandFfiArgs(
    plan: FfiSigPlan,
    argValues: List<LowValue>,
): Pair<List<LowValue>, LowValue?> {
    val expanded = mutableListOf<LowValue>()
    var sretBuf: LowValue? = null
    if (plan.ret.sret) {
        val memTy = when {
            plan.ret.ffiOf != null -> ctx.ffiStructTypes.getValue(plan.ret.ffiOf)
            else -> ctx.ffiViewStructType(plan.ret.materializeOf ?: error("CoreToLow: sret 返回缺 struct 名"))
        }
        sretBuf = builder.alloca(memTy, "ffi.sret")
        expanded += sretBuf
    }
    for ((i, p) in plan.args.withIndex()) {
        val v = argValues[i]
        when {
            !p.byval && p.chunks.isEmpty() -> expanded += v
            p.byval && p.viewOf != null -> expanded += materializeFfiView(p.viewOf, v)
            p.byval -> expanded += v
            else -> {
                val mem = if (p.viewOf != null) materializeFfiView(p.viewOf, v) else v
                for (chunk in p.chunks) expanded += loadFfiChunk(mem, chunk)
            }
        }
    }
    // vararg 尾实参:超出计划之外的实参照原样直传(Check 已物化为 C 提升后形态)。
    for (i in plan.args.size until argValues.size) {
        expanded += argValues[i]
    }
    return expanded to sretBuf
}

/** 从聚合内存按 SysV 块装载寄存器值。 */
/**
 * 动态界视图 [[N]T] 的 Low 表示:{addr, len} 胖值(界是运行期元数据;
 * 静态界保持瘦指针,无稳定 ABI,编译器对可折叠界可自由瘦身)。
 * 内存往返模式与 Result 聚合相同:alloca 存聚合,字段按 GEP 读写。
 */
internal fun CoreToLow.FunctionLowering.dynViewType(): LowType.Struct =
    LowType.Struct("dynview", listOf(LowType.Ptr(null), LowI32))

/** 从胖视图解出地址与界分量(第二个分量即 [[N]T] 的 N)。 */
internal fun CoreToLow.FunctionLowering.dynViewParts(view: LowValue): Pair<LowValue, LowValue> {
    val ty = dynViewType()
    val mem = builder.alloca(ty, "dynview.mem")
    builder.emit(LowStore(mem, view))
    val addrPtr = builder.temp(LowType.Ptr(null))
    builder.emit(LowGep(addrPtr, mem, listOf(ctx.zeroI32)))
    val addr = builder.temp(LowType.Ptr(null))
    builder.emit(LowLoad(addr, addrPtr, LowType.Ptr(null)))
    val lenPtr = builder.temp(LowType.Ptr(null))
    builder.emit(LowGep(lenPtr, mem, listOf(ctx.oneI32)))
    val len = builder.temp(LowI32)
    builder.emit(LowLoad(len, lenPtr, LowI32))
    return addr to len
}

/** 由地址与界构造胖视图;构造门禁:负界 trap。 */
internal fun CoreToLow.FunctionLowering.dynViewBuild(addr: LowValue, len: LowValue): LowValue {
    callRt(null, "rt_view_len_check", listOf(len))
    val ty = dynViewType()
    val mem = builder.alloca(ty, "dynview.mk")
    val addrPtr = builder.temp(LowType.Ptr(null))
    builder.emit(LowGep(addrPtr, mem, listOf(ctx.zeroI32)))
    builder.emit(LowStore(addrPtr, addr))
    val lenPtr = builder.temp(LowType.Ptr(null))
    builder.emit(LowGep(lenPtr, mem, listOf(ctx.oneI32)))
    builder.emit(LowStore(lenPtr, len))
    val agg = builder.temp(ty)
    builder.emit(LowLoad(agg, mem, ty))
    return agg
}

internal fun CoreToLow.FunctionLowering.loadFfiChunk(aggPtr: LowValue, chunk: FfiChunk): LowValue {
    return if (chunk.loadAsInt) {
        // 两 float 同块:按 i64 读入后位重解释为 double(寄存器内容与 C ABI 一致)。
        val ip = builder.temp(LowType.Ptr(LowI64))
        builder.emit(LowCast(ip, aggPtr, LowType.Ptr(LowI64), LowCastKind.BitCast))
        val ia = builder.temp(LowType.Ptr(LowI64))
        builder.emit(LowGep(ia, ip, listOf(LowConstInt((chunk.offset / 8).toLong(), LowI32)), byteIndexed = true))
        val raw = builder.temp(LowI64)
        builder.emit(LowLoad(raw, ia, LowI64))
        val d = builder.temp(LowF64)
        builder.emit(LowCast(d, raw, LowF64, LowCastKind.BitCast))
        d
    } else {
        val elemBytes = lowTypeBytes(chunk.lowTy)
        val p = builder.temp(LowType.Ptr(chunk.lowTy))
        builder.emit(LowCast(p, aggPtr, LowType.Ptr(chunk.lowTy), LowCastKind.BitCast))
        val addr = builder.temp(LowType.Ptr(chunk.lowTy))
        builder.emit(
            LowGep(addr, p, listOf(LowConstInt((chunk.offset / elemBytes).toLong(), LowI32)), byteIndexed = true),
        )
        val v = builder.temp(chunk.lowTy)
        builder.emit(LowLoad(v, addr, chunk.lowTy))
        v
    }
}

/** 记录内字段地址(Part A 布局,rt_field_slot 字节偏移寻址)。 */
internal fun CoreToLow.FunctionLowering.recordFieldAddr(record: LowValue, offset: Int): LowValue {
    val t = builder.temp(objPtr)
    callRt(t, "rt_field_slot", listOf(record, LowConstInt(offset.toLong(), LowI32)))
    return t
}

/** 记录内字段地址(重解释为指定类型指针)。 */
internal fun CoreToLow.FunctionLowering.recordFieldAddrAs(record: LowValue, offset: Int, ty: LowType): LowValue {
    val raw = recordFieldAddr(record, offset)
    val p = builder.temp(LowType.Ptr(ty))
    builder.emit(LowCast(p, raw, LowType.Ptr(ty), LowCastKind.BitCast))
    return p
}

/** Low 类型的字节大小(布局引擎域内:标量/聚合均按声明布局)。 */
internal fun lowTypeBytes(ty: LowType): Int = when (ty) {
    is LowType.Int -> (ty.width + 7) / 8
    is LowType.Float -> ty.width / 8
    is LowType.Struct -> {
        // 非打包字面结构体:C 自然对齐布局。
        var cursor = 0
        var maxAlign = 1
        for (f in ty.fields) {
            val (b, a) = lowTypeShape(f)
            cursor = (cursor + a - 1) / a * a + b
            if (a > maxAlign) maxAlign = a
        }
        cursor
    }
    is LowType.Ptr -> 8
    else -> error("CoreToLow: 无字节大小的类型 $ty")
}

private fun lowTypeShape(ty: LowType): Pair<Int, Int> = when (ty) {
    is LowType.Int -> {
        val b = (ty.width + 7) / 8
        var a = 1
        while (a < b && a < 8) a *= 2
        b to a
    }
    is LowType.Float -> ty.width / 8 to ty.width / 8
    is LowType.Struct -> lowTypeBytes(ty) to 8 // 聚合对齐简化为 8(成员为标量/指针时正确)
    is LowType.Ptr -> 8 to 8
    else -> error("CoreToLow: 无布局的类型 $ty")
}
