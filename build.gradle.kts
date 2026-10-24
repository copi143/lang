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
    source = layout.projectDirectory.dir("src/antlr").asFileTree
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
