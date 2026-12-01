// Runs the media-player conformance suite on an Android device or emulator:
//   ./gradlew :examples:media-player-android-conformance:installDebug
//   adb shell am start -W -n dev.nucleusframework.mediaplayer.androidconformance/.ConformanceActivity [--es scenario <name>]
//   adb logcat -s MediaConformance     (CHECK ok|fail <scenario>, NOTE ..., DONE failures=<n>)
// See docs/internals/media-player.md, "Contract".
plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlinComposePlugin)
    kotlin("android")
}

android {
    namespace = "dev.nucleusframework.mediaplayer.androidconformance"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.nucleusframework.mediaplayer.androidconformance"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    // The shared fixtures, copied to the app's files at launch.
    sourceSets["main"].assets.srcDir(rootProject.file("media-player/fixtures"))
}

dependencies {
    implementation(project(":examples:media-player-conformance"))
    implementation(project(":media-player"))
    implementation(project(":media-session"))
    implementation(libs.media3.session)
    implementation(libs.coroutines.android)
    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.foundation)
    implementation(libs.compose.ui)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
