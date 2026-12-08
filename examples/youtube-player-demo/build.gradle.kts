import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Manual demo of the youtube-player module on the Tao window runtime.

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    id("dev.nucleusframework")
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(project(":youtube-player"))
    implementation(project(":window-runtime"))
    implementation(project(":nucleus-application"))
    implementation(libs.compose.material3)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

nucleus.application {
    mainClass = "dev.nucleusframework.youtube.demo.MainKt"

    nativeDistributions {
        packageName = "YouTubePlayerDemo"
        packageVersion = "1.0.0"
    }
}
