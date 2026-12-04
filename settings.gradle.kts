rootProject.name = "orangedrop"

pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
    }
}

include(":shared")   // server core (JVM): Ktor, auth, transfers, session coordinator
include(":ui")       // Compose Multiplatform screens used by both apps
include(":android")  // APK
include(":desktop")  // Windows EXE
