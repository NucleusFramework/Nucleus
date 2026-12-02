// Nucleus Player feature: playback. Contract + Gateway + ViewModel + Feature, as a Lab probe.
plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.metro)
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    implementation(project(":examples:player:designsystem"))
}
