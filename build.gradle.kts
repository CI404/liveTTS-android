// Root build file. Toolchain versions are pinned here on purpose:
//   AGP 8.9.1     -> supports compileSdk 36, requires Gradle 8.11.1+
//   Kotlin 2.1.10 -> ships the Compose compiler plugin (no composeOptions needed)
// The JDK is pinned through org.gradle.java.home in gradle.properties.
plugins {
    id("com.android.application") version "8.9.1" apply false
    id("org.jetbrains.kotlin.android") version "2.1.10" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.1.10" apply false
}
