plugins {
    application
}

application {
    applicationName = "kb-kotlin-server"
    mainClass.set("dev.kblang.kotlin.Main")
}

dependencies {
    implementation(project(":kb-workspace-api"))
    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j:0.24.0")
    implementation("org.jetbrains.kotlin:kotlin-compiler-embeddable:2.2.21")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.2.21")
}
