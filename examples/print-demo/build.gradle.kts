import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// The system's print dialog from a Tao window (nucleus.print), and its E2E on Linux
// (scripts/linux-print-e2e.sh).

plugins {
    kotlin("jvm")
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    id("dev.nucleusframework")
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(compose.material3)
    implementation(project(":core-runtime"))
    implementation(project(":window-runtime"))
    implementation(project(":nucleus-application"))
    implementation(project(":print"))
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
    mainClass = "printdemo.MainKt"
}

// The E2E launches the app JVM itself, so it can find and stop it.
tasks.register("writeE2eClasspath") {
    val classpath = sourceSets.main.get().runtimeClasspath
    val out = layout.buildDirectory.file("e2e-classpath.txt")
    inputs.files(classpath)
    outputs.file(out)
    doLast { out.get().asFile.writeText(classpath.asPath) }
}
