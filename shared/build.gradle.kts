plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api(libs.coroutines.core)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.default.headers)
    implementation(libs.serialization.json)
    implementation(libs.zxing.core)

    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.coroutines.test)
}

// The receiver web page lives in /web and is bundled into the jar under "web/".
tasks.processResources {
    from(rootProject.layout.projectDirectory.dir("web")) {
        include("index.html", "app.css", "app.js", "util.js", "logo.svg")
        into("web")
    }
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed", "skipped"); showStandardStreams = false }
}
