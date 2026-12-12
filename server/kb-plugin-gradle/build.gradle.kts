plugins {
    application
}

application {
    applicationName = "kb-gradle-server"
    mainClass.set("dev.kblang.gradle.Main")
}

repositories {
    google()
}

dependencies {
    implementation(project(":kb-workspace-api"))
    implementation("org.gradle:gradle-tooling-api:9.7.1")
    implementation("com.android.tools.build:builder-model:9.5.3")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("org.apache.groovy:groovy:4.0.29")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.16")
}
