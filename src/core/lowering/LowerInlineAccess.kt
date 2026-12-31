package lumos.core.lowering

import lumos.ast.SemaType
import lumos.ast.core.CoreExpr
import lumos.ast.core.CoreIntLit
import lumos.ast.low.*

/**
 * 布局透明化的内联访问（P2）：rt 纯算术族 → GEP + 类型化 load/store。
 *
 * Obj 布局常量与 rt.c 锁定（rtSigs 对照 + ASan 兜底）：
 * - 头 16B（rc/type_id/payload_size/flags 各 4）；
 * - BLOB record 的字段自 payload 起按声明序自然对齐（FieldSlot.offset/align）；
 * - MIXED 有 8B 头（低 4 位掩码），槽自 payload+8 起 8B 栅格；
 * - record 变体的 tag/payload 是 payload 内 i32 槽（4i）。
 *
 * 常量槽序的 MIXED 对象槽读写也在此内联（无头对象槽在 base+unit*8，堆 MIXED
 * 在 Obj 头+8B 掩码头后；写路径展开为 load 旧值 + retain + store + release）；
 * COW 族、clone/deep_eq 与动态下标的数组访问仍走 rt。Obj* 恒非 null
 * （语言无空对象，C 侧 null 检查是防御），GEP 化不改变语言语义；
 * 收益是每次字段/tag/闭包访问省一次 call，且 LLVM 的内存优化
 * （CSE/SROA/load 拆分）从此可见载荷内存。
 */

/** Obj 头字节数（rc/type_id/payload_size/flags）。 */
internal const val OBJ_HEADER_BYTES: Int = 16

/** Obj payload 内 byteOffset 处的地址。先把句柄 BitCast 到 opaque 指针
 *  (洗掉句柄自身可能携带的 typed pointee——byteIndexed 的 GEP 按 pointee
 *  元素缩放;opaque 在 byteIndexed 下按 i8 字节寻址,且 opaque 临时不进入
 *  LowCheck 的退出点引用账目),结果配类型化 load/store。 */
internal fun CoreToLow.FunctionLowering.objFieldSlot(obj: LowValue, byteOffset: Int): LowValue {
    // 无头对象（栈槽/f$raw 参数）：偏移从对象基址 0 起；堆对象仍加 16 字节 Obj 头。
    val base = if (isHeaderless(obj)) 0 else OBJ_HEADER_BYTES
    val opaque = builder.temp(LowType.Ptr(null))
    builder.emit(LowCast(opaque, obj, LowType.Ptr(null), LowCastKind.BitCast))
    val p = builder.temp(LowType.Ptr(null))
    builder.emit(
        LowGep(p, opaque, listOf(LowConstInt((base + byteOffset).toLong(), LowI32)), byteIndexed = true)
    )
    return p
}

/** struct 字段地址：按对象是否无头选择堆 payload 偏移或栈布局偏移
 *  （MIXED 栈布局没有 8 字节掩码头，字段整体前移 8）。 */
internal fun CoreToLow.FunctionLowering.fieldAddr(obj: LowValue, structName: String, slot: FieldSlot): LowValue =
    objFieldSlot(obj, if (isHeaderless(obj)) ctx.stackFieldOffset(structName, slot) else slot.offset)

/** MIXED 对象槽地址（常量槽序）：无头对象槽在 base+unit*8；堆 MIXED 槽在
 *  Obj 头 16B + 8B 掩码头之后（payload+8+unit*8）。 */
private fun CoreToLow.FunctionLowering.slotObjAddr(obj: LowValue, unit: Int): LowValue =
    objFieldSlot(obj, if (isHeaderless(obj)) unit * 8 else 8 + unit * 8)

/** 对象槽读（常量槽序）：直接 load 槽内 Obj*（借用，不 retain）。 */
internal fun CoreToLow.FunctionLowering.slotObjRead(obj: LowValue, unit: Int): LowValue {
    val addr = slotObjAddr(obj, unit)
    val t = builder.temp(objPtr)
    builder.emit(LowLoad(t, addr, objPtr, align = ctx.ptrBytes))
    return t
}

/** 对象槽写（常量槽序）：内联等价于 rt_set_slot_obj(_raw)——读旧值、retain 新值、
 *  写槽、release 旧值。 */
internal fun CoreToLow.FunctionLowering.slotObjSet(obj: LowValue, unit: Int, v: LowValue) {
    val addr = slotObjAddr(obj, unit)
    val old = builder.temp(objPtr)
    builder.emit(LowLoad(old, addr, objPtr, align = ctx.ptrBytes))
    retain(v, objPtr)
    builder.emit(LowStore(addr, v, align = ctx.ptrBytes))
    release(old, objPtr)
}

/** 对象槽 COW：无头对象走 rt_cow_slot_raw。 */
internal fun CoreToLow.FunctionLowering.slotCow(obj: LowValue, unit: Int): LowValue {
    val t = builder.temp(objPtr)
    if (isHeaderless(obj)) {
        callRt(t, "rt_cow_slot_raw", listOf(obj, LowConstInt(unit.toLong(), LowI32)))
    } else {
        callRt(t, "rt_cow_slot", listOf(obj, LowConstInt(unit.toLong(), LowI32)))
    }
    return t
}

/** MIXED 槽地址（payload+8 头起，8B 栅格；tag 在槽 0）。 */
internal fun CoreToLow.FunctionLowering.mixedSlotAddr(obj: LowValue, slot: Int): LowValue =
    objFieldSlot(obj, 8 + slot * 8)

/** 定长数组的界内常量下标判定(P1):长度是编译期不变量(构造位点名校验元素数),
 *  常量比较即证明,越界常量保持运行期 trap 语义不变(不打标、照常检查)。 */
internal fun constIndexProven(arr: SemaType.Array, index: CoreExpr): Boolean {
    val n = arr.size ?: return false
    val k = (index as? CoreIntLit)?.value ?: return false
    return k.signum() >= 0 && k < java.math.BigInteger.valueOf(n.toLong())
}

/** 已证明在界(0 <= idx < len)的数组元素定址:payload 基址 + idx * elemBytes,
 *  无边界检查(P1 消除:仅 boundsProven 位与定长常量下标使用)。idx 恒 i32
 *  (Check 的下标约定);积 < payload_size ≤ 2^31,i32 乘法不溢出。
 *  注意 byteIndexed GEP 的 pointee 是 i8(非聚合),只能带单索引——
 *  头偏移与元素偏移先按 i32 加总再一次 GEP。 */
internal fun CoreToLow.FunctionLowering.arraySlotUnchecked(obj: LowValue, idx: LowValue, elemBytes: Int): LowValue {
    val scaled = if (elemBytes == 1) {
        idx
    } else {
        val t = builder.temp(LowI32)
        builder.emit(LowBin(t, LowBinOp.Mul, idx, LowConstInt(elemBytes.toLong(), LowI32)))
        t
    }
    val total = builder.temp(LowI32)
    builder.emit(LowBin(total, LowBinOp.Add, scaled, LowConstInt(OBJ_HEADER_BYTES.toLong(), LowI32)))
    val opaque = builder.temp(LowType.Ptr(null))
    builder.emit(LowCast(opaque, obj, LowType.Ptr(null), LowCastKind.BitCast))
    val p = builder.temp(LowType.Ptr(null))
    builder.emit(LowGep(p, opaque, listOf(total), byteIndexed = true))
    return p
}

/** Volatile 外部内存的显式字节偏移；先擦成 opaque，保证 GEP 以 i8 计址。 */
internal fun CoreToLow.FunctionLowering.rawByteOffset(base: LowValue, byteOffset: Int): LowValue {
    val opaque = builder.temp(LowType.Ptr(null))
    builder.emit(LowCast(opaque, base, LowType.Ptr(null), LowCastKind.BitCast))
    val ptr = builder.temp(LowType.Ptr(null))
    builder.emit(
        LowGep(ptr, opaque, listOf(LowConstInt(byteOffset.toLong(), LowI32)), byteIndexed = true),
    )
    return ptr
}

/**
 * 整块 Volatile 操作的确定性分块：64 位目标最多 16 字节，32 位目标最多 4 字节。
 * 每块取不超过剩余字节数的最大 2 的幂，序列按地址从低到高排列。
 */
internal fun CoreToLow.volatileChunkPlan(totalBytes: Int): IntArray {
    require(totalBytes > 0) { "Volatile 内存块大小必须为正" }
    val maxChunk = if (arch.pointerBytes >= 8) 16 else arch.pointerBytes
    val chunks = mutableListOf<Int>()
    var remaining = totalBytes
    while (remaining > 0) {
        val chunk = minOf(maxChunk, Integer.highestOneBit(remaining))
        chunks += chunk
        remaining -= chunk
    }
    return chunks.toIntArray()
}

/** record 变体的 i32 槽地址（payload 内 4i；tag 在槽 0，载荷槽 1）。 */
internal fun CoreToLow.FunctionLowering.recordI32Slot(obj: LowValue, index: Int): LowValue =
    objFieldSlot(obj, index * 4)

/** 槽位 i32 读（record/盒与 MIXED 窄标量共用的 4B 对齐）。 */
internal fun CoreToLow.FunctionLowering.inlineI32Load(addr: LowValue): LowValue {
    val t = builder.temp(LowI32)
    builder.emit(LowLoad(t, addr, LowI32, align = 4))
    return t
}

internal fun CoreToLow.FunctionLowering.inlineI32Store(addr: LowValue, v: LowValue) {
    builder.emit(LowStore(addr, v, align = 4))
}

/** MIXED 槽的 i64 读（8B 对齐；33..64 位标量载荷经此通道）。 */
internal fun CoreToLow.FunctionLowering.inlineI64Load(addr: LowValue): LowValue {
    val t = builder.temp(LowI64)
    builder.emit(LowLoad(t, addr, LowI64, align = 8))
    return t
}

internal fun CoreToLow.FunctionLowering.inlineI64Store(addr: LowValue, v: LowValue) {
    builder.emit(LowStore(addr, v, align = 8))
}
