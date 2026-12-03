plugins {
    alias(libs.plugins.androidApplication)
    kotlin("android")
}

android {
    namespace = "dev.nucleusframework.securestorageandroiddemo"
    compileSdk = 37
    defaultConfig {
        applicationId = "dev.nucleusframework.securestorageandroiddemo"
        minSdk = 23
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // The torture engine shared with secure-storage's JVM suites.
    sourceSets.getByName("main").java.srcDir(rootProject.file("secure-storage/src/torture/kotlin"))
}

dependencies {
    implementation(project(":secure-storage"))
    implementation(libs.coroutines.android)
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        optIn.add("dev.nucleusframework.securestorage.ExperimentalNucleusSecureStorageApi")
    }
}
