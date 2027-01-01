import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.huayu.agent.bridge"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Wave 1 contract-only stub: strictly zero .so / UniFFI / JNA dependencies.
// Wave 3 (W3-B) will wire runtime/, uniffi/, and jniLibs/ behind these interfaces.
dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
}
