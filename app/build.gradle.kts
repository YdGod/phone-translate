plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.screentranslator.app"
    compileSdk = 35
    ndkVersion = "29.0.14206865"
    defaultConfig {
        applicationId = "com.screentranslator.app"
        minSdk = 34
        targetSdk = 35
        versionCode = 23
        versionName = "0.4.15"
        testInstrumentationRunner = "com.screentranslator.app.OcrImageInstrumentation"
        externalNativeBuild {
            cmake { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    signingConfigs {
        getByName("debug") { storeFile = rootProject.file(".tools/debug.keystore") }
    }
    buildTypes {
        release { isMinifyEnabled = false }
    }
    lint { abortOnError = true }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("com.google.mlkit:text-recognition-japanese:16.0.1")
    implementation("com.google.mlkit:text-recognition-korean:16.0.1")
    implementation("com.google.mlkit:language-id:17.0.6")
    // Official Maven artifact, locally pinned after verifying the published checksum.
    // Kept local so the optional OCR runtime can build without a slow repository retry.
    implementation(files("libs/onnxruntime-android-1.31.1.aar"))
    implementation(files("libs/sherpa-onnx-2.0.3-voice.aar", "libs/moonshine-voice-0.1.6-voice.aar"))
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("org.robolectric:robolectric:4.16.1")
}
