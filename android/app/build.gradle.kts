import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.huayu.agent"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.huayu.agent"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        getByName("debug") {
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
        }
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

// Hard Redline #1: Zero SQLite, Room, WorkManager, or .so/UniFFI direct UI coupling.
dependencies {
    implementation(project(":design-dawn"))
    implementation(project(":core-bridge"))
    implementation(project(":debug-api"))
    implementation(project(":feature-chat"))
    implementation(project(":feature-items"))
    implementation(project(":feature-workers"))
    implementation(project(":feature-automations"))
    implementation(project(":feature-artifacts"))
    implementation(project(":platform-keepalive"))
    implementation(project(":platform-shizuku"))
    implementation(project(":platform-termux"))
    implementation(project(":platform-browser"))

    val composeBom = platform("androidx.compose:compose-bom:2025.05.00")
    implementation(composeBom)

    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.1")
}
