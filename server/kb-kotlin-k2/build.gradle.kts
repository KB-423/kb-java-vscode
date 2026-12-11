import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    `java-library`
    kotlin("jvm") version "2.4.20"
}

val analysisApiVersion = "2.5.0"

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":kb-workspace-api"))
    api("org.jetbrains.kotlin:kotlin-analysis-api:$analysisApiVersion")
    api("org.jetbrains.kotlin:kotlin-analysis-api-standalone-surface:$analysisApiVersion")
    api("org.jetbrains.kotlin:kotlin-analysis-api-implementation:$analysisApiVersion")
    api("org.jetbrains.kotlin:kotlin-analysis-api-standalone-implementation:$analysisApiVersion")
    api("org.jetbrains.kotlin:kotlin-analysis-api-intellij-implementation-components:$analysisApiVersion")
    runtimeOnly("org.jetbrains.kotlin:kotlin-assignment-compiler-plugin:$analysisApiVersion")
}
