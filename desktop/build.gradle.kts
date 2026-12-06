import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    implementation(project(":shared"))
    implementation(project(":ui"))
    implementation(compose.desktop.currentOs)
    implementation(compose.runtime)
    implementation(compose.foundation)
    implementation(compose.ui)
    implementation(libs.coroutines.swing)
}

compose.desktop {
    application {
        mainClass = "app.orangedrop.desktop.MainKt"

        nativeDistributions {
            // Installer (.exe). The portable folder comes from the createDistributable task.
            targetFormats(TargetFormat.Exe)
            packageName = "OrangeDrop"
            packageVersion = "1.0.0"
            description = "Przesyłanie plików przez Wi-Fi"
            vendor = "OrangeDrop"
            // Bundle every JDK module so the packaged app never fails on a missing one.
            includeAllModules = true

            windows {
                iconFile.set(project.file("icon.ico"))
                menuGroup = "OrangeDrop"
                shortcut = true
                dirChooser = true
                perUserInstall = true
                upgradeUuid = "6c2f3f0e-5b1a-4f7e-9d63-2f0a8b7c1d45"
            }
        }
    }
}
