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
        compileSdk = 37
        minSdk = 23
    }
    iosArm64()
    iosSimulatorArm64()
    js { browser() }

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs { browser() }

    compilerOptions {
        optIn.add("dev.nucleusframework.mediaplayer.InternalMediaPlayerApi")
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":media-player"))
            api(project(":audio-player"))
            // HLS is a module of its own (like Media3's): the runners carry it.
            api(project(":media-hls"))
            api(project(":media-dash"))
            api(project(":media-smoothstreaming"))
            api(project(":media-session"))
            implementation(libs.compose.runtime)
            implementation(libs.coroutines.core)
        }
    }
}

// No browser tests here, so no executable to bundle Skiko with: the Compose plugin's guard does not apply.
tasks
    .matching {
        it.name == "checkComposeUiTestConfigurationForWasmJs" ||
            it.name == "checkComposeUiTestConfigurationForJs"
    }.configureEach { enabled = false }
