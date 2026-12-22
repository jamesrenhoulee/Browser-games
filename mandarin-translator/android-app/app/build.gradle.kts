plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.mandarin.translator"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.mandarin.translator"
        minSdk = 30            // Android 11+: needed for "All files access" shared model folder
        targetSdk = 34
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = "1.0.${versionCode}"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // A fixed (committed) debug key so every CI build has the same signature and
    // installs over the previous one as an update instead of requiring an uninstall.
    signingConfigs {
        getByName("debug") {
            storeFile = file("../debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") { isDebuggable = false }   // optimised native + JS, still debug-signed
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = false; pickFirsts += "**/libc++_shared.so" } }
}

dependencies {
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    // On-device translation + language detection (models are downloaded per language via Google Play Services).
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    // ONNX Runtime runs the PaddleOCR models. The models themselves are downloaded by the app, not bundled.
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
}
