// Nucleus Player feature: session. The system's media controls (MPRIS, SMTC, Now Playing) show
// the player and drive it. Gateway + Feature, as a Lab probe; no screen, so no Contract or ViewModel.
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
    implementation(project(":media-session"))
}
