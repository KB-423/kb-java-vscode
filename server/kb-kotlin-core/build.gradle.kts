plugins {
    application
}

application {
    applicationName = "kb-kotlin-server"
    mainClass.set("dev.kblang.kotlin.Main")
}

val kotlinVersion = "2.5.0"

dependencies {
    implementation(project(":kb-workspace-api"))
    implementation(project(":kb-kotlin-k2"))
    implementation("org.eclipse.lsp4j:org.eclipse.lsp4j:0.24.0")
    implementation("org.jetbrains.kotlin:kotlin-scripting-jvm:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-stdlib:$kotlinVersion")
    implementation("org.jetbrains.kotlin:kotlin-metadata-jvm:$kotlinVersion")
    implementation("org.vineflower:vineflower:1.11.1")
}
