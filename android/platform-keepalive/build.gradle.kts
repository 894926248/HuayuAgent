import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.huayu.agent.platform.keepalive"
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

// Hard Redline #1: Zero SQLite, Room, or external job scheduler dependencies.
// Uses solely specialUse Foreground Service + reference-counted WakeLock + AlarmManager.
dependencies {
    implementation(project(":core-bridge"))
}
