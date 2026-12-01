package lumos.shared.fs

import java.nio.file.Files
import java.nio.file.Path

/**
 * 统一临时目录根:`${java.io.tmpdir}/lumos`。编译器与测试的临时产物
 * 都收在其下(按前缀分子目录),不散落在系统 tmp 根。
 */
object TempDirs {
    val root: Path = Path.of(System.getProperty("java.io.tmpdir"), "lumos")

    /** 在统一根下创建带 [prefix] 前缀的临时目录。 */
    fun create(prefix: String): Path {
        Files.createDirectories(root)
        return Files.createTempDirectory(root, prefix)
    }
}
