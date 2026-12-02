plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.rmtt.controller"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.rmtt.controller"
        minSdk = 24
        targetSdk = 34
        versionCode = 36
        versionName = "1.35"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
