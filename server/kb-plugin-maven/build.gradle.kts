plugins {
    application
}

application {
    applicationName = "kb-maven-server"
    mainClass.set("dev.kblang.maven.Main")
}

dependencies {
    implementation(project(":kb-workspace-api"))
    implementation("org.apache.maven:maven-resolver-provider:3.9.9")
    implementation("org.apache.maven.resolver:maven-resolver-supplier:1.9.22")
    implementation("org.apache.maven.resolver:maven-resolver-api:1.9.22")
    implementation("org.apache.maven.resolver:maven-resolver-util:1.9.22")
    implementation("org.apache.maven:maven-model-builder:3.9.9")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.16")
}
