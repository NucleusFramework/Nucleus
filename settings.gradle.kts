import org.gradle.api.specs.Specs

pluginManagement {
    repositories {
        google()
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
        maven("https://www.jetbrains.com/intellij-repository/releases")
        maven("https://www.jetbrains.com/intellij-repository/snapshots")
    }
}

plugins {
    id("com.gradle.develocity") version "4.6.1"
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

develocity {
    buildScan.termsOfUseUrl = "https://gradle.com/terms-of-service"
    buildScan.termsOfUseAgree = "yes"
    // CI publishes a scan for failed builds. Locally nothing is published, through a Gradle spec
    // rather than a lambda: a settings-script lambda breaks the configuration cache of a
    // continuous build (`-t`, which Compose Hot Reload's `--auto` runs) once it reconfigures.
    if (System.getenv("GITHUB_ACTIONS") == "true") {
        buildScan.publishing.onlyIf { it.buildResult.failures.isNotEmpty() }
    } else {
        buildScan.publishing.onlyIf(Specs.satisfyNone())
    }
}

rootProject.name = "Nucleus"

include(":core-runtime")
include(":aot-runtime")
include(":updater-runtime")
include(":darkmode-detector")
include(":native-ssl")
include(":native-http")
include(":native-http-okhttp")
include(":native-http-ktor")
include(":native-proxy")
include(":linux-hidpi")
include(":spellcheck")
include(":system-color")
include(":screen-capture")
include(":tray")
include(":tray-app")
include(":webview")
include(":pdfium")
include(":pdf")
include(":pdf-worker")
include(":pdf-compose")
include(":pdfium-android")
include(":document-writer")
include(":print")
include(":window-core")
include(":window-runtime")
include(":nucleus-application")
include(":window-jewel")
include(":window-material2")
include(":window-material3")
include(":graalvm-runtime")
include(":graalvm-annotations")
include(":energy-manager")
include(":taskbar-progress")
include(":taskbar-progress-tao")
include(":notification-macos")
include(":service-management-macos")
include(":notification-linux")
include(":notification-windows")
include(":widget-runtime")
include(":widget-windows")
include(":widget-macos")
include(":widget-ios")
include(":notification-common")
include(":launcher-windows")
include(":launcher-linux")
include(":global-hotkey")
include(":media-control")
include(":media-engine")
include(":media-hls")
include(":media-dash")
include(":media-smoothstreaming")
include(":media-session")
include(":media-player")
include(":audio-player")
include(":launcher-macos")
include(":menu-macos")
include(":freedesktop-icons")
include(":sf-symbols")
include(":system-info")
include(":autolaunch")
include(":scheduler")
include(":scheduler-testing")
include(":updater-testing")
include(":fs-watcher")
include(":share")
include(":authentication")
include(":secure-storage")
include(":speech-recognition")
include(":flatpak")
include(":location")
include(":microsoft-store")
include(":mac-app-store")

// Nucleus Lab: the single test bench app (examples/lab). One module per probe domain;
// each contributes its probes to the Metro graph assembled by :examples:lab:app.
include(":examples:widget-ios-demo")
include(":examples:player:core")
include(":examples:player:designsystem")
include(":examples:player:features:playback")
include(":examples:player:features:playlist")
include(":examples:player:features:tools")
include(":examples:player:features:session")
include(":examples:player:app")
include(":examples:lab:core")
include(":examples:lab:designsystem")
include(":examples:lab:probes:window")
include(":examples:lab:probes:workspace")
include(":examples:lab:probes:input")
include(":examples:lab:probes:rendering")
include(":examples:lab:probes:shell")
include(":examples:lab:probes:notifications")
include(":examples:lab:probes:lifecycle")
include(":examples:lab:probes:updater")
include(":examples:lab:probes:system")
include(":examples:lab:probes:fixtures")
include(":examples:lab:app")

// Apps beside the Lab: fixtures driven by CI or scripts, and samples with a build shape of their
// own (KMP/Android, JS, appex signing, the benchmark matrix, headless native-image smokes).
include(":examples:cmp-demo")
include(":examples:fs-watcher-smoke")
include(":examples:location-demo")
include(":examples:location-android-demo")
include(":examples:secure-storage-android-demo")
include(":examples:webview-android-demo")
include(":examples:widget-android-demo")
include(":examples:location-web-demo")
include(":examples:orphan-reflect-smoke")
include(":examples:benchmark-demo")
include(":examples:tao-native-test")
include(":examples:macos-appex-demo")
include(":examples:hot-update-demo")
include(":examples:share-web-demo")
include(":examples:webview-web-demo")
include(":examples:authentication-ios-demo")
include(":examples:hotkey-activation-demo")
include(":examples:app-links-demo")
include(":examples:dialog-owner-demo")
include(":examples:resize-lag-demo")
include(":examples:wayland-swap-stall-demo")
include(":examples:screen-capture-demo")
include(":examples:tray-demo")
include(":examples:print-demo")
include(":examples:media-player-demo")
include(":examples:pdf-compose-demo")
include(":examples:media-player-conformance")
include(":examples:media-player-android-conformance")
include(":examples:media-player-ios-conformance")
includeBuild("plugin-build")
