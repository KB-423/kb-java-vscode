plugins {
    application
}

dependencies {
    implementation(project(":app-lib"))
}

application {
    mainClass.set("demo.gjava.cli.AppMain")
}
