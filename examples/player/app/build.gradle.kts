import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Nucleus Player: a small VLC-like media player in Jewel, built like the Lab. This module only
// assembles the Metro graph from the feature modules and owns the shell (window, menus, panes).
plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.metro)
    id("dev.nucleusframework")
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_25)
    }
}

dependencies {
    implementation(compose.desktop.currentOs)
    implementation(project(":examples:player:designsystem"))
    implementation(project(":examples:player:features:playback"))
    implementation(project(":examples:player:features:playlist"))
    implementation(project(":examples:player:features:tools"))
    implementation(project(":examples:player:features:session"))
    implementation(project(":darkmode-detector"))
}

// Jewel's icon libraries depend on IntelliJ's fork of kotlinx-coroutines (the same classes as the
// library itself) and on jna-jpms (the same classes as jna): one copy of each, as in the Lab.
configurations.configureEach {
    exclude(group = "org.jetbrains.intellij.deps.kotlinx")
    exclude(group = "net.java.dev.jna", module = "jna-jpms")
}

// Compiled to class file 69: the app runs on a 25 JVM, resolved through a toolchain.
val jvm25 =
    javaToolchains
        .launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) }
        .map { it.metadata.installationPath.asFile.absolutePath }

nucleus.application {
    mainClass = "dev.nucleusframework.player.app.MainKt"
    javaHome = jvm25.get()

    // Every runtime optimization, as in the Lab.
    nucleusOptimization = true

    graalvm {
        isEnabled = true
        javaLanguageVersion = 25
        imageName = "nucleus-player"
    }

    nativeDistributions {
        packageName = "NucleusPlayer"
        // media-engine's HeaderProxy serves request headers through com.sun.net.httpserver.
        modules("jdk.httpserver")
        packageVersion = "1.0.0"
        description = "A small media player built with Nucleus and Jewel"
    }
}
