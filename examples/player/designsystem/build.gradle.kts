// Nucleus Player's visual language: Jewel (IntelliJ's Int UI) underneath, as in the Lab. Features
// see only this module's API; Jewel stays an implementation detail.
plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
}

kotlin {
    jvmToolchain(25)
}

dependencies {
    api(project(":examples:player:core"))
    implementation(project(":window-jewel"))
    val jewelExclusions =
        Action<ExternalModuleDependency> {
            exclude(group = "org.jetbrains.skiko", module = "skiko-awt-runtime-all")
        }
    api(libs.jewel.int.ui.standalone, jewelExclusions)
    // Jewel's IntUiTheme needs IconManager/DefaultIconManager from these.
    implementation(libs.intellij.icons)
    implementation(libs.intellij.icons.api)
    implementation(libs.intellij.icons.impl)
    // Jewel's StandalonePlatformCursorController uses JNA at runtime.
    implementation(libs.jna.jpms)
}
