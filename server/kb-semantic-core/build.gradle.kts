plugins {
    application
}

val lombokCompilerOpens = listOf(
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
    applicationName = "kb-java-server"
    mainClass.set("dev.kblang.semantic.Main")
    applicationDefaultJvmArgs = lombokCompilerOpens
}

tasks.withType<Test>().configureEach {
    jvmArgs(lombokCompilerOpens)
}

dependencies {
    implementation(project(":kb-workspace-api"))
    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j:0.24.0")
    implementation("org.vineflower:vineflower:1.11.1")
    implementation("com.microsoft.java:com.microsoft.java.debug.core:0.53.1")
    implementation("com.palantir.javaformat:palantir-java-format:2.85.0")
    // Bundled modern Lombok processor JAR for in-process javac APT compatibility on JDK 21-25+
    // when user projects declare older Lombok versions (e.g. 1.18.16-1.18.36) in pom.xml/build.gradle.
    runtimeOnly("org.projectlombok:lombok:1.18.48")
}
