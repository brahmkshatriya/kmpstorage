pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
    plugins {
        kotlin("multiplatform") version "2.5.0"
        kotlin("plugin.serialization") version "2.5.0"
        id("com.android.kotlin.multiplatform.library") version "9.5.3"
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "kmpstorage"
include(":lib", ":db")
