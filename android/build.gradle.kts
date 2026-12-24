// Top-level build file. Plugin versions per PLAN.md §2:
// compileSdk/targetSdk 36, Compose BOM 2024.12.01, Kotlin 2.0.21.
plugins {
    id("com.android.application") version "8.9.2" apply false
    // Kotlin 2.2.10 matches the stdlib that media3 1.11.x depends on.
    id("org.jetbrains.kotlin.android") version "2.2.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10" apply false
}
