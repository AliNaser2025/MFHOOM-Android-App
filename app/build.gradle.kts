val verMajor = 5
val verMinor = 5
val verPatch = 2

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.chaquo.python") version "15.0.1"
}

android {
    compileSdk = 34

    signingConfigs {
        create("unified") {
            storeFile = file("mfhoom_unified.jks")
            storePassword = "mfhoom2026"
            keyAlias = "mfhoom"
            keyPassword = "mfhoom2026"
        }
    }

    defaultConfig {
        applicationId = "com.mfhoom.app"
        minSdk = 24
        targetSdk = 34
        versionCode = verMajor * 10000 + verMinor * 100 + verPatch
        versionName = "$verMajor.$verMinor.$verPatch"
        val ciBuildRun = project.findProperty("buildRun")?.toString()?.toIntOrNull()
            ?: System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
            ?: 0
        buildConfigField("int", "BUILD_RUN", "$ciBuildRun")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("unified")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("unified")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    namespace = "com.mfhoom.app"
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf("-opt-in=androidx.camera.core.ExperimentalGetImage")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.fragment:fragment-ktx:1.8.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.google.android.material:material:1.12.0")

    // OkHttp for Persistent 4G/5G WebSocket TLS Signaling & Self-Updater
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // CameraX & ML Kit QR Scanning
    implementation("androidx.camera:camera-camera2:1.3.4")
    implementation("androidx.camera:camera-lifecycle:1.3.4")
    implementation("androidx.camera:camera-view:1.3.4")
    implementation("com.google.mlkit:barcode-scanning:17.2.0")

    // ZXing Core for QR Code Generation
    implementation("com.google.zxing:core:3.5.3")

    // Security Crypto (EncryptedSharedPreferences)
    implementation("androidx.security:security-crypto:1.0.0")

    // AndroidX Media3 (ExoPlayer + UI + MediaSessionService)
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")

    // Embedded HTTP Server (Pure Kotlin E2EE Voice Engine uses native AudioRecord/AudioTrack + OkHttp + UDP)
    implementation("org.nanohttpd:nanohttpd:2.3.1")
}

chaquopy {
    defaultConfig {
        version = "3.11"
        buildPython("python3")
        pip {
            install("yt-dlp")
            install("requests")
        }
    }
}
