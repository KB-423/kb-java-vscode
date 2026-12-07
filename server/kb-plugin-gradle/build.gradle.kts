plugins {
    application
}

application {
    applicationName = "kb-gradle-server"
    mainClass.set("dev.kblang.gradle.Main")
}
dependencies {
    implementation(project(":kb-workspace-api"))
    implementation("org.gradle:gradle-tooling-api:9.7.1")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.16")
}
