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
    mainClass.set("lang.MainKt")
}

dependencies {
    antlr(libs.antlr.tool)
    implementation(libs.antlr.runtime)
    implementation(libs.lwjgl)
    implementation(libs.lwjgl.llvm)
    runtimeOnly(variantOf(libs.lwjgl) { classifier("natives-linux") })
    runtimeOnly(variantOf(libs.lwjgl.llvm) { classifier("natives-linux") })
    testImplementation(kotlin("test"))
}

tasks.named<AntlrTask>("generateGrammarSource") {
    outputDirectory = layout.buildDirectory.dir("generated/sources/antlr/lang/parse").get().asFile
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
    // LLVM 是默认且主要的测试后端；-Dlang.backend=c 仅用于调试已降级的 C 对照后端。
    systemProperty("lang.backend", System.getProperty("lang.backend", "llvm"))
    // C 后端不再作为默认语义基准；-Dlang.cDiff=1 显式开启示例差分。
    systemProperty("lang.cDiff", System.getProperty("lang.cDiff", "0"))
}

tasks.withType<Test>().configureEach {
    outputs.upToDateWhen { false }
}

tasks.named<Jar>("jar") {
    manifest {
        attributes["Main-Class"] = "lang.MainKt"
    }
}
