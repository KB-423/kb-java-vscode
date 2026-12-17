plugins {
    java
}

data class VsixBackend(
    val module: String,
    val application: String,
    val extension: String,
    val copyTaskName: String
)

allprojects {
    group = "dev.kblang"
    version = "0.2.0"

    repositories {
        mavenCentral()
        maven { url = uri("https://repo.gradle.org/gradle/libs-releases") }
    }
}

val extensionsDir = rootProject.layout.projectDirectory.dir("../extensions").asFile
val isWindowsHost = System.getProperty("os.name").lowercase().contains("windows")
val vsixBackends = listOf(
    VsixBackend("kb-jvm-server", "kb-jvm-server", "kb-java", "copyKbJvmServerRuntime"),
    VsixBackend("kb-plugin-gradle", "kb-gradle-server", "kb-gradle", "copyKbGradleServerRuntime"),
    VsixBackend("kb-plugin-maven", "kb-maven-server", "kb-maven", "copyKbMavenServerRuntime"),
    VsixBackend("kb-maven-worker", "maven-worker", "kb-maven", "copyKbMavenWorkerRuntime")
)

val copyBackendTasks = vsixBackends.map { backend ->
    tasks.register<Sync>(backend.copyTaskName) {
        group = "distribution"
        description = "Copies ${backend.application} runtime JARs into the ${backend.extension} extension."
        if (backend.module == "kb-jvm-server") {
            dependsOn(":kb-jvm-server:shrinkRuntime")
            from(layout.projectDirectory.dir("kb-jvm-server/build/shrunk-lib")) {
                include("*.jar")
                into("lib")
            }
        } else {
            dependsOn(":${backend.module}:installDist")
            from(layout.projectDirectory.dir(
                "${backend.module}/build/install/${backend.application}/lib"
            )) {
                include("*.jar")
                into("lib")
            }
        }
        into(extensionsDir.resolve("${backend.extension}/server/${backend.application}"))
    }
}

tasks.register<Exec>("packageVsix") {
    group = "distribution"
    description = "Builds non-fat backend distributions, copies runtime JARs, and packages all VSIX files."
    dependsOn(copyBackendTasks)
    workingDir(extensionsDir)

    val packageArgs = listOf(
        "run",
        "package:vsix",
        "--",
        "--skip-server-build",
        "--skip-stage"
    )
    if (isWindowsHost) {
        commandLine("cmd.exe", "/d", "/s", "/c", "npm.cmd", *packageArgs.toTypedArray())
    } else {
        commandLine("npm", *packageArgs.toTypedArray())
    }
}

subprojects {
    apply(plugin = "java")

    tasks.withType<JavaCompile>().configureEach {
        options.encoding = "UTF-8"
        options.release.set(17)
    }

    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        systemProperty("kb.gradle.test.home", gradle.gradleHomeDir?.absolutePath ?: "")
        System.getProperty("kb.gradle.integration.project")?.let {
            systemProperty("kb.gradle.integration.project", it)
        }
    }

    dependencies {
        testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
        testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    }
}
