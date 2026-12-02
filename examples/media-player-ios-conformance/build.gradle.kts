// Runs the media-player conformance suite on the iOS simulator, in a real app hosting real
// VideoPlayerSurfaces: scripts/ios-media-player-conformance.sh [scenario] [simulator-udid].
// See docs/internals/media-player.md, "iOS".
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
}

kotlin {
    iosSimulatorArm64 {
        binaries.executable {
            entryPoint = "dev.nucleusframework.mediaplayer.iosconformance.main"
        }
    }

    sourceSets {
        iosSimulatorArm64Main.dependencies {
            implementation(project(":examples:media-player-conformance"))
            implementation(project(":media-player"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.coroutines.core)
        }
    }
}
