plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.linkjuiced.beam"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.linkjuiced.beam"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
    }
    // Fixed debug key, so each new build installs over the old one instead of needing an uninstall
    signingConfigs {
        getByName("debug") {
            storeFile = file("beam-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // Prebuilt Google WebRTC (org.webrtc.*): screen capture, hardware H.264 encoding, peer connections
    implementation("io.getstream:stream-webrtc-android:1.3.9")
}
