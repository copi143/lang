package lumos.shared

import java.util.Collections
import java.util.IdentityHashMap

/** 按引用相等比较的可变集合（IdentityHashMap 语义）。 */
internal fun <T> identitySet(): MutableSet<T> = Collections.newSetFromMap(IdentityHashMap())
