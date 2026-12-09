import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Manual demo of the pdf-compose module on the Tao window runtime.

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    id("dev.nucleusframework")
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(project(":pdf-compose"))
    implementation(project(":window-runtime"))
    implementation(project(":nucleus-application"))
    implementation(libs.compose.material3)
    implementation(libs.coroutines.core)
    implementation(libs.filekit.core)
    implementation(libs.filekit.dialogs)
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
    mainClass = "dev.nucleusframework.pdf.demo.MainKt"

    nativeDistributions {
        packageName = "PdfComposeDemo"
        packageVersion = "1.0.0"
    }
}
