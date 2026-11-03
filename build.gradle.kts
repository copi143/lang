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
    // 这样脚本里的 CLASSPATH 解析为 $APP_HOME/lib/lumosc.jar 等安装布局内的路径。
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
}

tasks.withType<Test>().configureEach {
    outputs.upToDateWhen { false }
}

tasks.named<Jar>("jar") {
    manifest {
        attributes["Main-Class"] = "lumos.MainKt"
    }
}
