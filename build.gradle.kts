import org.gradle.api.plugins.antlr.AntlrSourceDirectorySet

plugins {
    alias(libs.plugins.kotlin.jvm)
    application
    antlr
}

kotlin {
    jvmToolchain(25)
}

application {
    mainClass.set("lumos.MainKt")
}

dependencies {
    antlr(libs.antlr.tool)
    implementation(libs.antlr.runtime)
    implementation(libs.lwjgl)
    implementation(libs.lwjgl.llvm)
    implementation(libs.lsp4j)
    runtimeOnly(variantOf(libs.lwjgl) { classifier("natives-linux") })
    runtimeOnly(variantOf(libs.lwjgl.llvm) { classifier("natives-linux") })
    testImplementation(kotlin("test"))
}

/** 同一 jar 的第二个入口：bin/lumos-lsp(LSP 服务,stdio JSON-RPC)。 */
val lspStartScripts = tasks.register<CreateStartScripts>("lspStartScripts") {
    applicationName = "lumos-lsp"
    mainClass.set("lumos.lsp.LspMainKt")
    // 与 application 插件默认 startScripts 同款:jar + 运行时依赖,
    // 这样脚本里的 CLASSPATH 解析为 $APP_HOME/lib/lumos.jar 等安装布局内的路径。
    classpath = tasks.named<Jar>("jar").get().outputs.files + configurations.runtimeClasspath.get()
    outputDir = layout.buildDirectory.dir("lsp-scripts").get().asFile
}

tasks.named<Sync>("installDist") {
    dependsOn(lspStartScripts)
    // outputDir 不能放在 build/scripts 下(默认 startScripts 的输出目录),
    // 否则会被应用插件的分发规格当作自己的产物整体复制进 bin。
    from(lspStartScripts.get().outputDir!!.absoluteFile) {
        into("bin")
    }
}

tasks.named<AntlrTask>("generateGrammarSource") {
    outputDirectory = layout.buildDirectory.dir("generated/sources/antlr/lumos/parse").get().asFile
    arguments = listOf("-visitor", "-no-listener")
    // 拆分文法的 tokenVocab:编辑器侧的 ANTLR 工具(vscode-antlr4 等)按默认
    // 查找路径在文法目录解析 LumosLexer.tokens,而生成产物在 build 目录。
    // 把 .tokens 复制一份回 src/antlr(gitignore;构建自身不消费这些副本,
    // 首次构建后编辑器即不再报 error(114))。直接扫输出目录——outputs.files
    // 在 doLast 时点的解析不可靠(冷构建实测为空)。
    doLast {
        val outDir = layout.buildDirectory.dir("generated/sources/antlr/lumos/parse").get().asFile
        val grammarDir = rootProject.file("src/antlr")
        outDir.listFiles { f -> f.isFile && f.name.endsWith(".tokens") }?.forEach { f ->
            f.copyTo(File(grammarDir, f.name), overwrite = true)
        }
    }
}

sourceSets.main {
    java.setSrcDirs(listOf(layout.buildDirectory.dir("generated/sources/antlr")))
    kotlin.setSrcDirs(listOf(layout.buildDirectory.dir("generated/sources/antlr"), "src"))
    resources.setSrcDirs(listOf("resources"))
    extensions.configure<AntlrSourceDirectorySet>("antlr") {
        setSrcDirs(listOf("src/antlr"))
    }
}

sourceSets.test {
    java.setSrcDirs(emptyList<String>())
    kotlin.setSrcDirs(listOf("test"))
    resources.setSrcDirs(emptyList<String>())
}

tasks.named("compileKotlin") {
    dependsOn("generateGrammarSource")
}

tasks.named("compileJava") {
    dependsOn("generateGrammarSource")
}

tasks.test {
    useJUnitPlatform()
    // 测试类分散到多个 fork JVM 并行执行(fork 内用例仍串行);
    // 取一半核心数,给测试内部拉起的 clang 等子进程留出余量。
    maxParallelForks = maxOf(1, Runtime.getRuntime().availableProcessors() / 2)
}

tasks.withType<Test>().configureEach {
    outputs.upToDateWhen { false }
}

tasks.named<Jar>("jar") {
    manifest {
        attributes["Main-Class"] = "lumos.MainKt"
    }
}
