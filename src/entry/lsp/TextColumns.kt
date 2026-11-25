package lumos.entry.lsp

/**
 * LSP 的列单位换算。
 *
 * ANTLR 词法列按码点计(0 基)，LSP 协议按 UTF-16 码元计(0 基)；
 * 两者只能在具体行文本上换算。换算集中在此，各特性不再各写一份。
 */

/** 码点列(0 基) -> 本行文本的 UTF-16 码元偏移；越界夹取到行首/行尾。 */
internal fun String.utf16OffsetOfCpCol(colCp: Int): Int {
    val limit = codePointCount(0, length)
    return offsetByCodePoints(0, colCp.coerceIn(0, limit))
}

/** 1 基行号 + 码点列 -> UTF-16 偏移；行不存在时不换算(原样返回码点列)。 */
internal fun List<String>.col16(line1: Int, colCp: Int): Int =
    getOrNull(line1 - 1)?.utf16OffsetOfCpCol(colCp) ?: colCp
