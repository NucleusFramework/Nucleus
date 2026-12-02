import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl

// Torture bench of the web WebView (an iframe composed with Compose's HtmlElementView): scroll
// clipping, lazy lists, insertions, resizes, focus, navigation and the JS bridge, driven from the
// browser console with wvCmd(...), state in window.wv. Open #scroll, #lazy, #multi, #nav, #focus,
// #move or #bg; torture.py checks them all (usage in its header).
plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinComposePlugin)
    alias(libs.plugins.jetbrainsCompose)
}

kotlin {
    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        browser {
            commonWebpackConfig { outputFileName = "webview-web-demo.js" }
        }
        binaries.executable()
    }

    sourceSets {
        wasmJsMain.dependencies {
            implementation(project(":webview"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.ui)
            implementation(libs.compose.foundation)
            implementation(libs.coroutines.core)
        }
    }
}
