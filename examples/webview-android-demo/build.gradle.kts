// The webview module's Android backend on a device or emulator. Its page has `<input type=file>`
// controls (single, multiple, accept filters) that report what was picked through document.title:
//   ./gradlew :examples:webview-android-demo:installDebug
//   adb shell am start -W -n dev.nucleusframework.webviewandroiddemo/.MainActivity
//   adb logcat -s WebViewDemo      (TITLE <document.title>)
// scripts/webview-android-file-chooser-e2e.sh drives it end to end (#1002).
plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlinComposePlugin)
    kotlin("android")
}

android {
    namespace = "dev.nucleusframework.webviewandroiddemo"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.nucleusframework.webviewandroiddemo"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
}

dependencies {
    implementation(project(":webview"))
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
