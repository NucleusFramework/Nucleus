// Nucleus Player's shared layer, as the Lab's core: the Feature contract, the MVI base, the
// Metro view-model factory and the app-wide services (the one player, shell commands, settings).
plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.metro)
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    api(libs.compose.runtime)
    api(libs.compose.foundation)
    api(libs.metrox.viewmodel.compose)
    api(libs.coroutines.core)
    api(project(":core-runtime"))
    api(project(":nucleus-application"))
    api(project(":window-runtime"))
    api(project(":media-player"))
    implementation(libs.kotlinx.serialization.json)
}
