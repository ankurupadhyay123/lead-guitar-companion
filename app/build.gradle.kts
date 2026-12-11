plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.3.0"
}

android {
    namespace = "org.guitarcompanion"
    compileSdk = 36

    // Keep the universal sideload APK small enough to transfer to a phone.
    packaging {
        jniLibs.useLegacyPackaging = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    defaultConfig {
        applicationId = "org.guitarcompanion"
        minSdk = 29
        targetSdk = 36
        testInstrumentationRunner = "org.guitarcompanion.CodecBenchmark"
        versionCode = 44
        versionName = "0.14.1"
    }
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.27.0")
}
