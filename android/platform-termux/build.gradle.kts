import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.huayu.agent.platform.exec"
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

// Unified HyExecRouter (HyShell / HySandbox / HyVm / HyExtBridge).
// Zero embedded Ubuntu/proot/QEMU images, zero AGPL dependencies, zero .so/UniFFI.
dependencies {
    implementation(project(":core-bridge"))
}
