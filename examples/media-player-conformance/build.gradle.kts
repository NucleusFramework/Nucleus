import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// The media-player conformance suite: the contract's scenarios, run against every real engine
// by a platform runner (media-player's desktop E2E, examples/media-player-android-conformance,
// the web runner). Not published; see docs/internals/media-player.md, "Contract".
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKotlinMultiplatformLibrary)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
}

kotlin {
    jvmToolchain(21)
    jvm()
    android {
        namespace = "dev.nucleusframework.mediaplayer.conformance"
        compileSdk = 36
        minSdk = 23
    }
    iosArm64()
    iosSimulatorArm64()
    js { browser() }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs { browser() }

    sourceSets {
        commonMain.dependencies {
            api(project(":media-player"))
            implementation(libs.compose.runtime)
            implementation(libs.coroutines.core)
        }
    }
}
