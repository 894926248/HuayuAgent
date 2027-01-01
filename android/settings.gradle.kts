pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "HuayuAgentAndroid"

// Wave 1 foundation modules (zero .so / UniFFI dependencies).
// Wave 2/3 modules (:app, :feature-*, :platform-*, :debug-api) will be registered here as they land.
include(
    ":design-dawn",
    ":core-bridge",
    ":platform-keepalive",
    ":platform-shizuku",
    ":platform-termux",
    ":debug-api",
    ":platform-browser",
    ":app",
    ":feature-chat",
    ":feature-items",
    ":feature-workers",
    ":feature-automations",
    ":feature-artifacts",
)
