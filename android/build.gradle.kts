plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    jvmToolchain(17)
}

android {
    namespace = "app.orangedrop.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.orangedrop"
        minSdk = 29
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"
    }

    // A fixed key committed to the repo, so every CI build is signed the same way and a new APK
    // installs over the previous one. Fine for a personal sideloaded app; use a private key to publish.
    signingConfigs {
        create("orangedrop") {
            storeFile = file("orangedrop.jks")
            storePassword = "orangedrop"
            keyAlias = "orangedrop"
            keyPassword = "orangedrop"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("orangedrop")
            isMinifyEnabled = false
        }
        debug {
            signingConfig = signingConfigs.getByName("orangedrop")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/INDEX.LIST",
                "META-INF/DEPENDENCIES",
                "META-INF/io.netty.versions.properties",
            )
        }
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(project(":ui"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.documentfile)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.compose.ui)
    implementation(libs.coroutines.android)
    implementation(libs.zxing.android)
}
