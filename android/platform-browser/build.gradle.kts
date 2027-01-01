import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.huayu.agent.platform.browser"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// Built-in lightweight HyBrowser (headed + headless WebView, CDP adapter, Accessibility fallback).
// Strictly zero .so / UniFFI / Room / WorkManager / SQLite / external Chromium dependencies.
dependencies {
    implementation(project(":design-dawn"))
    implementation(project(":core-bridge"))

    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    implementation(composeBom)

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20180813")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")

    // Align unit-test classpath with the cached androidx.activity artifacts used by :app.
    constraints {
        testImplementation("androidx.activity:activity:1.10.1")
        testImplementation("androidx.activity:activity-ktx:1.10.1")
        testImplementation("androidx.activity:activity-compose:1.10.1")
    }
}
