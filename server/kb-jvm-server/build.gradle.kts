plugins {
    application
}

val jvmServerCompilerOpens = listOf(
    "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.jvm=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED",
    "--add-opens=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED"
)

application {
    applicationName = "kb-jvm-server"
    mainClass.set("dev.kblang.jvm.Main")
    applicationDefaultJvmArgs = jvmServerCompilerOpens
}

tasks.withType<Test>().configureEach {
    jvmArgs(jvmServerCompilerOpens)
    systemProperty(
        "kb.fixture.dir",
        rootProject.layout.projectDirectory.dir("../test-fixtures/kb-ecosystem-fixture").asFile.absolutePath
    )
    systemProperty(
        "kb.fixtures.root",
        rootProject.layout.projectDirectory.dir("../test-fixtures").asFile.absolutePath
    )
    gradle.gradleHomeDir?.let { homeDir ->
        systemProperty("kb.gradle.test.home", homeDir.absolutePath)
    }
}

repositories {
    google()
}

dependencies {
    implementation(project(":kb-workspace-api"))
    implementation(project(":kb-semantic-core"))
    implementation(project(":kb-kotlin-core"))
    testImplementation(project(":kb-plugin-maven"))
    testImplementation(project(":kb-plugin-gradle"))
}
