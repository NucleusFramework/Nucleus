// System probes: appearance, system info, energy, filesystem watcher, share sheet, authentication, secure storage, location, Store purchases (Microsoft Store, Mac App Store), Flatpak updates, native library extraction.
plugins {
    alias(libs.plugins.kotlin)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
    alias(libs.plugins.metro)
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        optIn.add("dev.nucleusframework.window.ExperimentalNucleusApi")
        optIn.add("dev.nucleusframework.securestorage.ExperimentalNucleusSecureStorageApi")
    }
}

dependencies {
    implementation(project(":examples:lab:designsystem"))
    implementation(project(":darkmode-detector"))
    implementation(project(":system-color"))
    implementation(project(":system-info"))
    implementation(project(":energy-manager"))
    implementation(project(":fs-watcher"))
    implementation(project(":share"))
    implementation(project(":authentication"))
    implementation(project(":secure-storage"))
    implementation(project(":location"))
    implementation(project(":microsoft-store"))
    implementation(project(":flatpak"))
    implementation(project(":mac-app-store"))
    // Extract-and-load JNI library (#317): the call site the sandboxed pipeline rewrites.
    implementation(libs.zstd.kmp.jvm)

    testImplementation(kotlin("test"))
}
