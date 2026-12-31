plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ir.persianassistant"
    compileSdk = 35

    defaultConfig {
        applicationId = "ir.persianassistant"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "0.3-offline-brain"
        ndk { abiFilters += "arm64-v8a" }
    }

    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(17)
}
