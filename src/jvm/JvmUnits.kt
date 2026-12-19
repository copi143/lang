package lumos.jvm

import lumos.standard.parse.FileModule

/**
 * 一个文件在 JVM 产物里的落点。
 *
 * 没写 `@jvmPackage` 的文件全部落在默认单元（包 `Lm`、程序类 `Lm/Program`，与引入文件注解之前完全相同）；
 * 写了的文件自成单元：它的顶层函数进 `<包>/<类名>` 这个类的静态方法，它声明的 struct、变体，以及
 * 体内生成的 lambda、适配器类也都放在它的包里。跨单元的调用是 public 静态方法调用，两个方向都通。
 *
 * @param pkg Java 包（内名形态，段之间是 `/`）
 * @param programClass 承载本单元顶层函数的类（内名）
 */
class JvmUnit(val pkg: String, val programClass: String) {
    /** 本单元里生成的辅助类（struct、变体、lambda、适配器）的类名前缀。 */
    val prefix: String get() = "$pkg/"
}

/** 文件序号 → 单元。Core 名字经装载层的 `mN$` 前缀归到文件。 */
class JvmUnits(private val byIndex: Map<Int, JvmUnit>) {
    val default: JvmUnit = JvmUnit(DEFAULT_PACKAGE, PROGRAM_CLASS)

    fun ofFile(index: Int): JvmUnit = byIndex[index] ?: default

    /**
     * Core 名字（函数、struct、变体）→ 所在文件的单元。装载时非入口文件的顶层名字带 `mN$` 前缀
     * （N 是装载序号），单态化与版本化派生出的名字沿用这个前缀；没有前缀的是入口文件的顶层名字。
     * 预导入函数与编译器注入的错误变体名字上也没有前缀，它们是编译器自带的，留在默认单元。
     */
    fun ofName(coreName: String): JvmUnit {
        val m = FILE_INDEX.matchAt(coreName, 0) ?: return if (isCompilerProvided(coreName)) default else ofFile(0)
        return ofFile(m.groupValues[1].toInt())
    }

    private fun isCompilerProvided(name: String): Boolean =
        name.startsWith("prelude_") || name.substringBefore('$') in builtinErrorNames

    companion object {
        private const val DEFAULT_PACKAGE = "Lm"
        private val FILE_INDEX = Regex("m(\\d+)\\$")
        private val builtinErrorNames = lumos.builtin.BuiltinErrors.all.map { it.name }.toHashSet()

        /**
         * 按各文件头的 `@jvmPackage` 划分单元。入口文件的程序类叫 `Program`，其余文件按文件名取名
         * （首字母大写，非法字符换成 `_`）；同一包里撞名时追加序号。包名的合法性由 Check 核对。
         */
        fun of(fileModules: Collection<FileModule>): JvmUnits {
            val used = hashSetOf(PROGRAM_CLASS)
            val byIndex = HashMap<Int, JvmUnit>()
            for (fm in fileModules.sortedBy { it.index }) {
                // 实参形态已由 Check 核对;这里的兜底只保证拿到的是一个非空包名(检查没拦住时留在默认单元)。
                val pkg = fm.annotations.filter { it.name == "jvmPackage" }.singleOrNull()
                    ?.constString?.replace('.', '/')?.takeIf { it.isNotEmpty() } ?: continue
                // `Lm` 就是默认单元的包:写它等于不写。
                if (pkg == DEFAULT_PACKAGE) continue
                val base = if (fm.isEntry) "Program" else classStemOf(fm.path)
                var name = "$pkg/$base"
                var n = 2
                while (!used.add(name)) name = "$pkg/${base}_${n++}"
                byIndex[fm.index] = JvmUnit(pkg, name)
            }
            return JvmUnits(byIndex)
        }

        /** 文件名 → 类名：去掉目录与扩展名，合法化成 Java 标识符并把首字母大写。 */
        private fun classStemOf(path: String): String {
            val stem = ClassNames.sanitize(path.substringAfterLast('/').substringBeforeLast('.'))
            if (stem == "_") return "Module"
            return if (stem[0].isDigit()) "_$stem" else stem.replaceFirstChar { it.uppercaseChar() }
        }
    }
}

/** 一次 JVM 编译的产物：生成的类（内名 → 字节码）与 JVM 入口类（内名）。 */
class JvmOutput(val classes: Map<String, ByteArray>, val mainClass: String)
