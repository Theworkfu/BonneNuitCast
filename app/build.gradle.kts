plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.bonnenuit.cast"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.bonnenuit.cast"
        minSdk = 26
        targetSdk = 34
        // Sur GitHub, le numéro de build sert de versionCode : chaque APK est plus récent que le précédent
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0"
    }

    // Clé de signature fixe : les APK successifs se mettent à jour sans désinstaller
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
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
