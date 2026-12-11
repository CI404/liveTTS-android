// Root build file. Toolchain versions are pinned here on purpose:
//   AGP 8.9.1     -> supports compileSdk 36, requires Gradle 8.11.1+
//   Kotlin 2.3.20 -> ships the Compose compiler plugin (no composeOptions needed)
// The JDK is pinned through org.gradle.java.home in gradle.properties.
//
// A6 (Miuix UI): Kotlin moved 2.1.10 -> 2.3.20 because Miuix 0.8.8 is compiled
// with Kotlin 2.3.20 (its POM pins kotlin-stdlib 2.3.20). Kotlin metadata is
// only readable by a compiler of the same or a newer version, so 2.1.10 dies
// with "was compiled with a newer version of Kotlin".
plugins {
    id("com.android.application") version "8.9.1" apply false
    id("org.jetbrains.kotlin.android") version "2.3.20" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.20" apply false
}
