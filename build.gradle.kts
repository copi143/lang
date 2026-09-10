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
    outputDirectory = layout.buildDirectory.dir("generated/sources/antlr/main/lang/parse/antlr").get().asFile
    arguments = listOf("-visitor", "-no-listener")
}

sourceSets.named("main") {
    java.srcDir(layout.buildDirectory.dir("generated/sources/antlr/main"))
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
