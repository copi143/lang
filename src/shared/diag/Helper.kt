package lumos.shared.diag

/**
 * 例如在首行的 `use` 被表示为 Span(1, 0, 3)，
 * 列号从首个字符左侧开始从零递增 `<0> u <1> s <2> e <3>`，
 * 使用 unicode 码点作为计数单位。
 */
data class Span(
    /** 该 Span 开始的行号，首行为 1，对文件整体的诊断信息中使用 0 */
    val line: Int,
    /** 左侧的列号 */
    val left: Int,
    /** 右侧的列号 */
    val right: Int,
    /** 包含的行数 */
    val height: Int,
    /** 包含的字符数 */
    val length: Int,
) {
    constructor(line: Int, left: Int, right: Int) : this(line, left, right, 1, right - left)

    override fun toString(): String = when {
        line == 0 -> if (height == 0) "none:none" else "all:any"
        height == 1 -> if (left == right) "$line:$left" else "$line:$left-$right"
        else -> "$line-${line + height - 1}:any"
    }

    companion object {
        val none: Span = Span(0, 0, 0, 0, 0)
        val all: Span = Span(0, 0, 0, -1, 0)
    }
}

data class FileSpan(val file: String, val span: Span)

/** 诊断严重级别。第一版只产生 Error；Warning 为后续引入 lint 预留的通道。 */
enum class Severity(val label: String) { Error("错误"), Warning("警告") }

/**
 * 诊断类别。类别是面向使用者的稳定归类，不等于内部检查阶段；
 * 同一文件、同一阶段可能报告多种类别。
 */
enum class Category(val label: String, val prefix: String) {
    /** 语句与表达式的结构规则、模块装载与语法错误。 */
    Syntax("语法", "SYN"),

    /** 名字的定义、解析与可见性。 */
    Name("名称", "NAM"),

    /** 类型不匹配、运算与转换的合法性、内建调用签名。 */
    Type("类型", "TYP"),

    /** fun/act 颜色与副作用约束(含能力域/env/效果风格开关)。 */
    Effect("效果", "EFF"),

    /** T or E 返回契约、Result、or/fail/wrap/match。 */
    Result("错误处理", "RES"),

    /** val/var/mut 绑定种类、别名排他与 COW、标记、写回实参。 */
    Alias("别名", "ALI"),

    /** char/string 的标量模型与构造校验。 */
    Char("字符", "CHR"),

    /** 核心子集尚未覆盖的能力限制。 */
    Unimplemented("未实现", "LIM"),
}
