plugins {
    id("com.android.application")
}

android {
    namespace = "demo.agp.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "demo.agp.app"
        minSdk = 24
        targetSdk = 34
    }
}

dependencies {
    implementation(project(":android-lib"))
}
