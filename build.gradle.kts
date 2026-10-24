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
    testImplementation(kotlin("test"))
}

tasks.named<AntlrTask>("generateGrammarSource") {
    outputDirectory = layout.buildDirectory.dir("generated/sources/antlr").get().asFile
    arguments = listOf("-visitor", "-no-listener")
}

sourceSets.main {
    java.srcDirs.clear()
    kotlin.srcDirs.clear()
    resources.srcDirs.clear()
    java.srcDirs(layout.buildDirectory.dir("generated/sources/antlr"))
    kotlin.srcDirs("src")
    resources.srcDirs("resources")
    extensions.configure<AntlrSourceDirectorySet>("antlr") {
        setSrcDirs(listOf("src/antlr"))
    }
}

sourceSets.test {
    java.srcDirs.clear()
    kotlin.srcDirs.clear()
    resources.srcDirs.clear()
    kotlin.srcDirs("test")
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

tasks.named<Jar>("jar") {
    manifest {
        attributes["Main-Class"] = "lang.MainKt"
    }
}
