plugins {
    application
}

application {
    applicationName = "maven-worker"
    mainClass.set("dev.kblang.maven.worker.Main")
}

dependencies {
    implementation("com.google.code.gson:gson:2.15.0")
}
