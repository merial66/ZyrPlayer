plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.zyr.player"
    compileSdk = 34

    defaultConfig {
        applicationId = "ru.zyr.player"
        minSdk = 24          // Android 7.0 (Redmi Note 4)
        targetSdk = 28       // классический доступ к файлам музыки
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint { abortOnError = false }
}
