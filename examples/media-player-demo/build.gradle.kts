import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Manual demo of the media-player module on the Tao window runtime.

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    id("dev.nucleusframework")
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(project(":media-player"))
    implementation(project(":window-runtime"))
    implementation(project(":nucleus-application"))
    implementation(libs.compose.material3)
    implementation(libs.coroutines.core)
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
    mainClass = "dev.nucleusframework.mediaplayer.demo.MainKt"

    nativeDistributions {
        packageName = "MediaPlayerDemo"
        // media-engine's HeaderProxy serves request headers through com.sun.net.httpserver.
        modules("jdk.httpserver")
        packageVersion = "1.0.0"
    }
}
