import org.gradle.api.plugins.antlr.AntlrSourceDirectorySet

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kover)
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
    // JVM 字节码后端:生成 .class(最新稳定版见 libs.versions.toml)。
    implementation(libs.asm)
    runtimeOnly(variantOf(libs.lwjgl) { classifier("natives-linux") })
    runtimeOnly(variantOf(libs.lwjgl.llvm) { classifier("natives-linux") })
    testImplementation(kotlin("test"))
}

/** 同一 jar 的第二个入口：bin/lumos-lsp(LSP 服务,stdio JSON-RPC)。 */
val lspStartScripts = tasks.register<CreateStartScripts>("lspStartScripts") {
    applicationName = "lumos-lsp"
    mainClass.set("lumos.entry.lsp.LspMainKt")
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
    // 拆分文法共用一张 token 编号表:词法增删 token 会移动其后全部编号,
    // 而 ANTLR 插件的增量处理只重跑内容变化的 .g4——parser 不换却拿着旧编号表,
    // 产物静默错位(曾表现为全部换行报"表达式在换行处被中断")。词法/语法
    // 任一变动都必须双双重生成;生成耗时约一秒,直接禁增量保正确。
    outputs.upToDateWhen { false }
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

val recastVerifiedRoot = layout.buildDirectory.dir("generated/recast/resources")
val recastVerifiedRegistry = layout.buildDirectory.file("generated/recast/resources/META-INF/lumos/recast/verified-rules.bin")
val recastProofReport = layout.buildDirectory.file("reports/recast/proof-report.txt")

sourceSets.main {
    java.setSrcDirs(listOf(layout.buildDirectory.dir("generated/sources/antlr")))
    kotlin.setSrcDirs(listOf(layout.buildDirectory.dir("generated/sources/antlr"), "src"))
    resources.setSrcDirs(listOf("resources"))
    resources.srcDir(recastVerifiedRoot)
    extensions.configure<AntlrSourceDirectorySet>("antlr") {
        setSrcDirs(listOf("src/antlr"))
    }
}

sourceSets.test {
    java.setSrcDirs(emptyList<String>())
    kotlin.setSrcDirs(listOf("test"))
    resources.setSrcDirs(emptyList<String>())
}

/**
 * 内建 Core 等价规则只在构建期证明。输出是仅含 rule/schema 的二进制注册表，
 * 编译器运行时不读取原始 .lr、不运行证明器；原始规则不会直接打进 jar。
 */
val recastProve = tasks.register<JavaExec>("recastProve") {
    group = "verification"
    description = "证明 resources/recast/core 的内建等价规则并生成运行期受信注册表"
    dependsOn("compileKotlin", "compileJava")
    classpath = files(sourceSets.main.get().output.classesDirs, configurations.runtimeClasspath)
    mainClass.set("lumos.recast.core.RecastProofMainKt")
    val ruleFiles = fileTree("resources/recast/core") { include("**/*.lr") }
    inputs.files(ruleFiles).withPropertyName("recastCoreRules").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("recastRegistryFormat", 1)
    outputs.file(recastVerifiedRegistry)
    outputs.file(recastProofReport)
    args(
        file("resources/recast/core").absolutePath,
        recastVerifiedRegistry.get().asFile.absolutePath,
        recastProofReport.get().asFile.absolutePath,
    )
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(recastProve)
    exclude("recast/core/**")
}

tasks.named("check") {
    dependsOn(recastProve)
}

kover {
    reports {
        filters {
            excludes {
                // ANTLR 生成产物(build/generated/sources/antlr),非手写代码,
                // 计入覆盖率只会稀释指标;其控制流由端到端测试间接覆盖。
                packages("lumos.parse")
            }
        }
    }
}

tasks.named("compileKotlin") {
    dependsOn("generateGrammarSource")
}

tasks.named("compileJava") {
    dependsOn("generateGrammarSource")
}

tasks.test {
    useJUnitPlatform {
        // 重型测试(超时看门狗/fuzz/差分/ASan)打 "heavy" 标签,默认排除;
        // 由 heavyTest 目标单独执行(如 ./gradlew heavyTest,fuzz 规模经
        // -Plumos.fuzz.count=N 控制)。
        excludeTags("heavy")
    }
    // 测试类分散到多个 fork JVM 并行执行(fork 内用例仍串行);
    // 取一半核心数,给测试内部拉起的 clang 等子进程留出余量。
    maxParallelForks = maxOf(1, Runtime.getRuntime().availableProcessors() / 2)
}

/** 重型测试目标:tag=heavy 的类(超时看门狗/fuzz/差分/ASan),默认 test 不含。 */
tasks.register<Test>("heavyTest") {
    group = "verification"
    description = "重型测试(timeout/fuzz/差分/ASan;默认 test 排除,此目标单独执行)"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("heavy") }
    maxParallelForks = maxOf(1, Runtime.getRuntime().availableProcessors() / 2)
}

/**
 * JVM 字节码后端差分:tag=dsl 的语义用例(LumosTest 家族)改在 JVM 字节码后端上执行,
 * 输出必须与原生后端的固定期望一致;后端明确不支持(抛 JvmUnsupported)的用例按跳过计。
 * 与 test/heavyTest 一样从 build/test-results/<任务名> 读结果。
 */
tasks.register<Test>("jvmTest") {
    group = "verification"
    description = "JVM 字节码后端差分(语义用例改走 JVM 后端;后端不支持的特性按跳过计)"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("dsl"); excludeTags("heavy") }
    systemProperty("lumos.test.runOnJvm", "true")
    maxParallelForks = maxOf(1, Runtime.getRuntime().availableProcessors() / 2)
}

// gradle run 与测试同款栈深:用户侧深嵌套程序(ANTLR Parse + Check 递归
// 下降)在默认 ~1MB 栈上会在 CLI 崩而测试过(-Xss16m 兜底)。
tasks.named<JavaExec>("run") { jvmArgs("-Xss16m") }

tasks.withType<Test>().configureEach {
    outputs.upToDateWhen { false }
    maxHeapSize = "2g"
    jvmArgs("-Xss16m")
    // 转发 fuzz 参数到测试 JVM:-Plumos.fuzz.seed=N 复现单种子,-Plumos.fuzz.count=N 跑大规模,
    // -Plumos.fuzz.dir=<目录> 把 compile fuzz 生成的程序落盘(CompileFuzzTest;查合法率/做语料)。
    listOf("lumos.fuzz.seed", "lumos.fuzz.count", "lumos.fuzz.dir").forEach { key ->
        providers.gradleProperty(key).orNull?.let { systemProperty(key, it) }
    }
}

tasks.named<Jar>("jar") {
    manifest {
        attributes["Main-Class"] = "lumos.MainKt"
    }
}
