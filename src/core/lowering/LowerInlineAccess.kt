package lumos.core.lowering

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
 * 不在此列（rc 语义保留在 rt）：引用槽 rt_slot_obj/rt_set_slot_obj
 * （槽内 retain/release）、COW 族、clone/deep_eq。Obj* 恒非 null
 * （语言无空对象，C 侧 null 检查是防御），GEP 化不改变语言语义；
 * 收益是每次字段/tag 读写省一次 call，且 LLVM 的内存优化
 * （CSE/SROA/load 拆分）从此可见载荷内存。
 */

/** Obj 头字节数（rc/type_id/payload_size/flags）。 */
internal const val OBJ_HEADER_BYTES: Int = 16

/** Obj payload 内 byteOffset 处的地址。先把句柄 BitCast 到 opaque 指针
 *  (洗掉句柄自身可能携带的 typed pointee——byteIndexed 的 GEP 按 pointee
 *  元素缩放;opaque 在 byteIndexed 下按 i8 字节寻址,且 opaque 临时不进入
 *  LowCheck 的退出点引用账目),结果配类型化 load/store。 */
internal fun CoreToLow.FunctionLowering.objFieldSlot(obj: LowValue, byteOffset: Int): LowValue {
    val opaque = builder.temp(LowType.Ptr(null))
    builder.emit(LowCast(opaque, obj, LowType.Ptr(null), LowCastKind.BitCast))
    val p = builder.temp(LowType.Ptr(null))
    builder.emit(
        LowGep(p, opaque, listOf(LowConstInt((OBJ_HEADER_BYTES + byteOffset).toLong(), LowI32)), byteIndexed = true)
    )
    return p
}

/** MIXED 槽地址（payload+8 头起，8B 栅格；tag 在槽 0）。 */
internal fun CoreToLow.FunctionLowering.mixedSlotAddr(obj: LowValue, slot: Int): LowValue =
    objFieldSlot(obj, 8 + slot * 8)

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
