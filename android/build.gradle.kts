plugins {
    id("com.android.library") version "9.3.1" apply false
    id("org.jetbrains.kotlin.android") version "2.3.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
}

// HuayuAgent Hard Redline #1: Zero SQLite, Room, WorkManager, or media3-database
// across every Android module's compile, runtime, and test dependency graphs.
subprojects {
    configurations.configureEach {
        exclude(group = "androidx.sqlite")
        exclude(group = "androidx.room")
        exclude(group = "androidx.work")
        exclude(group = "androidx.media3", module = "media3-database")
    }
}
