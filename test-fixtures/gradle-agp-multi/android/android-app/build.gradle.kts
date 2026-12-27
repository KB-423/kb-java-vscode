plugins {
    id("com.android.application")
}

android {
    namespace = "demo.agp.app"
    compileSdk = 35
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        applicationId = "demo.agp.app"
        minSdk = 24
        targetSdk = 35
    }
}

dependencies {
    implementation(project(":android-lib"))
}
