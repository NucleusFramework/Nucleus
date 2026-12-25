<p align="center">
  <img src="art/header.png" alt="Nucleus" />
</p>

[![Gradle Plugin Portal](https://img.shields.io/gradle-plugin-portal/v/dev.nucleusframework?label=Gradle%20Plugin%20Portal)](https://plugins.gradle.org/plugin/dev.nucleusframework)
[![Maven Central](https://img.shields.io/maven-central/v/dev.nucleusframework/nucleus.core-runtime?label=Maven%20Central)](https://central.sonatype.com/search?q=dev.nucleusframework)
[![Pre Merge Checks](https://github.com/NucleusFramework/Nucleus/actions/workflows/pre-merge.yaml/badge.svg)](https://github.com/NucleusFramework/Nucleus/actions/workflows/pre-merge.yaml)
[![License: MIT](https://img.shields.io/github/license/NucleusFramework/Nucleus)](https://github.com/NucleusFramework/Nucleus/blob/main/LICENSE)
![Kotlin](https://img.shields.io/badge/Kotlin-2.4%2B-7F52FF?logo=kotlin&logoColor=white)
![Platform](https://img.shields.io/badge/Platform-macOS%20%7C%20Windows%20%7C%20Linux-blue)

The Nucleus framework lets you write cross-platform desktop applications using
Kotlin. It is based on [Compose Multiplatform](https://www.jetbrains.com/compose-multiplatform/)
and adds native window decorations, deep operating-system integration, code signing,
and native installers — all configured through a single Gradle DSL. Your app runs
either as a [GraalVM Native Image](https://www.graalvm.org/) or on the JVM.

It targets the gap between "a Compose Desktop window" and "an application the operating
system treats as its own" — the work that is normally spread across a dozen half-maintained
libraries and a hand-written packaging pipeline. Every OS integration is a real platform
API behind a Kotlin one: no AWT dependency on the Tao backend, and the accessibility layer
is verified against AT-SPI, UI Automation, and macOS AX in CI on all three platforms.

Read [Why Nucleus](https://nucleusframework.dev/en/docs/why-nucleus) for how it compares to
vanilla Compose Desktop, Electron, and Tauri.

## Project status

Published releases are `3.0.x` (latest tag `v3.0.2`). Nucleus is under active development
and moves fast. All published runtime modules run in Kotlin `explicitApi()` mode with
their public surface locked by a binary-compatibility dump (`api/*.api`, checked by
`apiCheck` via kotlinx binary-compatibility-validator). Breaking changes to a public FQN
or signature fail CI. The one exception is `window-jewel` (JVM 25 bytecode),
which still uses `explicitApi()` but is not dumped until BCV can read class-file major
version 69.

Windowing runs on a single backend: the no-AWT Tao one. The legacy AWT-based backends
(`decorated-window-jni`, `decorated-window-jbr`, and the shared `decorated-window-awt`
chrome) were removed in 3.0. To migrate from 2.5: depend on `nucleus.window-runtime` (named `nucleus.decorated-window-tao` up to 2.5), drop the
`backend = NucleusBackend.…` argument (`NucleusBackend` and `LocalNucleusBackend` are gone),
and replace AWT-typed window access (`window.unsafe.awtWindow`, Compose Desktop's `Window` /
`Dialog` / `Tray`) with `nucleusWindow`, `HostedWindow` / `HostedDialog`, and an AWT-free
tray.

## Used by

Each line is the Nucleus surface that project actually depends on:

- [Spotube](https://github.com/team-spotube/spotube) ![stars](https://img.shields.io/github/stars/team-spotube/spotube?style=social) — packaging plugin, Tao backend, nucleus-application, core-runtime, darkmode-detector, media-control, graalvm-runtime, tray, webview
- [Animeko](https://github.com/open-ani/animeko) ![stars](https://img.shields.io/github/stars/open-ani/animeko?style=social) — tray
- [AB Download Manager](https://github.com/amir1376/ab-download-manager) ![stars](https://img.shields.io/github/stars/amir1376/ab-download-manager?style=social) — packaging plugin, aot-runtime, darkmode-detector, tray
- [Metrolist](https://github.com/MetrolistGroup/Metrolist) ![stars](https://img.shields.io/github/stars/MetrolistGroup/Metrolist?style=social) — Tao backend, darkmode-detector, media-control, launcher, taskbar-progress, share, tray, webview
- [SimpMusic](https://github.com/maxrave-dev/SimpMusic) ![stars](https://img.shields.io/github/stars/maxrave-dev/SimpMusic?style=social) — core-runtime, tray
- [Tasks.org](https://github.com/tasks/tasks) ![stars](https://img.shields.io/github/stars/tasks/tasks?style=social) — notifications
- [StreetComplete](https://github.com/streetcomplete/StreetComplete) ![stars](https://img.shields.io/github/stars/streetcomplete/StreetComplete?style=social) — packaging plugin, Tao backend, nucleus-application, share, system-info, webview
- [Keyguard](https://github.com/AChep/keyguard-app) ![stars](https://img.shields.io/github/stars/AChep/keyguard-app?style=social) — tray
- [CrossPaste](https://github.com/CrossPaste/crosspaste-desktop) ![stars](https://img.shields.io/github/stars/CrossPaste/crosspaste-desktop?style=social) — tray
- [Husi](https://github.com/xchacha20-poly1305/husi) ![stars](https://img.shields.io/github/stars/xchacha20-poly1305/husi?style=social) — notifications, autolaunch, darkmode-detector, scheduler, core-runtime, tray
- [Flare](https://github.com/flaresocialapp/Flare) ![stars](https://img.shields.io/github/stars/flaresocialapp/Flare?style=social) — packaging plugin, JNI window backend, darkmode-detector, system-color, aot-runtime, media-player, webview
- [miuix](https://github.com/compose-miuix-ui/miuix) ![stars](https://img.shields.io/github/stars/compose-miuix-ui/miuix?style=social) — packaging plugin, Tao backend, nucleus-application, darkmode-detector
- [Amethyst (Nostr)](https://github.com/vitorpamplona/amethyst) ![stars](https://img.shields.io/github/stars/vitorpamplona/amethyst?style=social) — notifications, core-runtime, media-player, audio-player, tray
- [FileKit](https://github.com/vinceglb/FileKit) ![stars](https://img.shields.io/github/stars/vinceglb/FileKit?style=social) — packaging plugin, Tao backend, nucleus-application
- [ShiGuang Schedule](https://github.com/ShiGuangSchedule/shiguangschedule) ![stars](https://img.shields.io/github/stars/ShiGuangSchedule/shiguangschedule?style=social) — packaging plugin, Tao backend, nucleus-application, window-core, core-runtime, darkmode-detector, system-color, autolaunch, notifications, tray
- [Rush](https://github.com/shub39/Rush) ![stars](https://img.shields.io/github/stars/shub39/Rush?style=social) — packaging plugin
- [Hammer](https://github.com/Darkrock-Studios/hammer-editor) ![stars](https://img.shields.io/github/stars/Darkrock-Studios/hammer-editor?style=social) — Tao backend, nucleus-application, window-material3, darkmode-detector, launcher, updater
- [OtakuWorld](https://github.com/jakepurple13/OtakuWorld) ![stars](https://img.shields.io/github/stars/jakepurple13/OtakuWorld?style=social) — packaging plugin, nucleus-application, window-material3, notifications, scheduler, taskbar-progress, system-color, system-info, core-runtime, aot-runtime, updater, tray
- [MapLibre Compose](https://github.com/maplibre/maplibre-compose) ![stars](https://img.shields.io/github/stars/maplibre/maplibre-compose?style=social) — packaging plugin, Tao backend, nucleus-application
- [Ketch](https://github.com/linroid/Ketch) ![stars](https://img.shields.io/github/stars/linroid/Ketch?style=social) — packaging plugin, Tao backend, nucleus-application
- [QPlayer](https://github.com/TIMER-err/qplayer) ![stars](https://img.shields.io/github/stars/TIMER-err/qplayer?style=social) — packaging plugin, Tao backend, nucleus-application, tray
- [PiPixiv](https://github.com/darriousliu/PiPixiv) ![stars](https://img.shields.io/github/stars/darriousliu/PiPixiv?style=social) — packaging plugin, Tao backend, nucleus-application, webview
- [Hachimi World](https://github.com/HachimiWorld/hachimi-world-client) ![stars](https://img.shields.io/github/stars/HachimiWorld/hachimi-world-client?style=social) — tray
- [ZonePane](https://zonepane.com/) — packaging plugin, Tao backend
- [WG Tunnel](https://github.com/wgtunnel/desktop) — packaging plugin, Tao backend, nucleus-application, window-material3, core-runtime, darkmode-detector, system-color, energy-manager, system-info, autolaunch, service-management-macos, updater, native-http-ktor, graalvm-runtime, tray
- [YPtun](https://github.com/yanisplugg/yptun) — tray
- [FuoEvolve](https://github.com/feeluown/FuoEvolve) — packaging plugin, Tao backend, nucleus-application, graalvm-runtime, media-control, notifications, launcher, taskbar-progress-tao, tray
- [Zayit](https://github.com/kdroidFilter/Zayit) — packaging plugin, Tao backend, nucleus-application, window-core, window-jewel, core-runtime, darkmode-detector, system-color, system-info, energy-manager, notifications, updater, aot-runtime, graalvm-runtime, native-http, native-http-ktor, native-ssl, launcher, menu-macos, taskbar-progress-tao, sf-symbols, share, microsoft-store
- [v2whitelist](https://github.com/NullCoreDeveloper/v2whitelist) — tray
- [SchildiChat Revenge](https://github.com/SchildiChat/schildi-revenge) — tray
- [Lampcord](https://github.com/l6t9/Lampcord) — packaging plugin, Tao backend, nucleus-application, darkmode-detector, system-color, energy-manager, notifications, native-http-ktor, tray, webview
- [git-writer](https://github.com/jotalac/git-writer) — spellcheck
- [NOMM](https://github.com/Combat787/NOMM) — packaging plugin, Tao backend, nucleus-application, window-material3, core-runtime, darkmode-detector, notifications, taskbar-progress, updater, aot-runtime, native-http, native-http-ktor, fs-watcher
- [ArkAscendedServerManager](https://github.com/JensvandeWiel/ArkAscendedServerManager) — packaging plugin, JNI window backend, window-jewel, darkmode-detector, system-color, updater
- [PixelSafe](https://github.com/StefanOltmann/pixelsafe) — packaging plugin, JNI window backend, aot-runtime
- [SHTTPS](https://github.com/truefedex/shttps) — core-runtime, tray
- [KittyTuneDesktop](https://github.com/alan7383/KittyTuneDesktop) — packaging plugin, Tao backend, nucleus-application, notifications, menu-macos, tray
- [CozySpace](https://github.com/terrakok/CozySpace) — packaging plugin, Tao backend, nucleus-application, window-core, darkmode-detector, tray
- [Amethyst](https://github.com/anthonyhfm/Amethyst) — packaging plugin, Tao backend, nucleus-application, updater, menu-macos, global-hotkey, system-info
- [GitVantage](https://github.com/rocketraman/gitvantage) — packaging plugin, Tao backend, nucleus-application, darkmode-detector, notifications, fs-watcher
- [CacheLinker](https://github.com/taomoe/CacheLinker) — packaging plugin, Tao backend, nucleus-application
- [kc](https://github.com/domo-domino-desu/kc) — packaging plugin, Tao backend, nucleus-application, window-material3, core-runtime, media-player, webview
- [MiWuX](https://github.com/sky130/MiWuX) — packaging plugin, Tao backend, nucleus-application, tray, tray-app
- [CPPlayer-KMP](https://github.com/Aurora-Nasa-1/CPPlayer-KMP) — packaging plugin, Tao backend, nucleus-application, window-core, graalvm-runtime, notifications, tray
- [Just Chatting](https://github.com/outadoc/just-chatting) — packaging plugin, core-runtime, darkmode-detector, updater
- [Mach-O-viewer](https://github.com/terrakok/Mach-O-viewer) — packaging plugin, JNI window backend, window-jewel, core-runtime, darkmode-detector, system-color, aot-runtime
- [CopyManga_Neo](https://github.com/rchdliang/CopyManga_Neo) — packaging plugin, Tao backend, nucleus-application, taskbar-progress-tao, notifications, tray
- [ScrcpyViewerV2](https://github.com/jakepurple13/ScrcpyViewerV2) — packaging plugin, Tao backend, nucleus-application, window-material3, notifications, taskbar-progress-tao, share, updater, tray
- [PakkuDesktop](https://github.com/juraj-hrivnak/PakkuDesktop) — packaging plugin, Tao backend, nucleus-application, window-core, window-jewel, core-runtime, darkmode-detector, graalvm-runtime, updater
- [Warlock 3](https://github.com/sproctor/warlock3) — packaging plugin, Tao backend, nucleus-application, core-runtime, updater
- [PaltaSound](https://github.com/AndresTarma1/PaltaSound) — packaging plugin, Tao backend, nucleus-application, window-material3, graalvm-runtime, notifications, global-hotkey, media-control, autolaunch, updater, tray
- [Ryntra](https://github.com/Ryntra-App/Ryntra) — packaging plugin, Tao backend, nucleus-application, darkmode-detector, notifications, updater, tray
- [umami-kotlin](https://github.com/AppOutlet/umami-kotlin) — packaging plugin, Tao backend, nucleus-application, core-runtime, system-info
- [ERKIN](https://github.com/yulbax/ERKIN) — tray
- [Muzik](https://github.com/MuzikGroup/Muzik) — darkmode-detector, media-control, launcher, share, tray
- [Advanced-MenuBar](https://github.com/HansHolz09/Advanced-MenuBar) — packaging plugin, Tao backend, core-runtime, graalvm-runtime
- [compose-docking](https://github.com/sproctor/compose-docking) — Tao backend, nucleus-application
- [Lore Designer](https://github.com/cuervolu/lore-designer) — packaging plugin, Tao backend, nucleus-application, core-runtime, darkmode-detector, menu-macos, system-info, taskbar-progress-tao, updater
- [FolderSpan](https://github.com/Qqv0V6ge/FolderSpan) — core-runtime, tray
- [BluePad](https://github.com/tuuhin/BluePad) — packaging plugin, Tao backend, nucleus-application, window-material3, system-color
- [hop](https://github.com/BoD/hop) — core-runtime, system-color
- [KmpBattery](https://github.com/tuuhin/KmpBattery) — packaging plugin, Tao backend, nucleus-application, window-material3, system-color
- [robomori](https://github.com/robomori/robomori-app) — packaging plugin, aot-runtime, updater
- [Beste-Noten-App](https://github.com/HansHolz09/Beste-Noten-App) — packaging plugin, Tao backend, core-runtime, system-color, aot-runtime, graalvm-runtime, webview
- [Vercors](https://github.com/skyecodes/vercors) — packaging plugin, nucleus-application, notifications, native-http-ktor, taskbar-progress-tao, updater, tray
- [Clipbird](https://github.com/srilakshmikanthanp/clipbird) — packaging plugin, Tao backend, nucleus-application, darkmode-detector, notifications, tray, tray-app
- [embyEx](https://github.com/DeFerence3/embyEx) — packaging plugin, nucleus-application, updater
- [Astra](https://github.com/Xryonz/Astra) — notifications

## Showcase

- [EdgeTranslator](https://github.com/NucleusFramework/EdgeTranslator) — offline AI translator

## Installation

Nucleus ships as a Gradle plugin. Apply it alongside the Kotlin and Compose plugins in
your module's `build.gradle.kts`:

```kotlin title="build.gradle.kts"
plugins {
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.compose") version "2.4.21"
    id("org.jetbrains.compose") version "1.13.0"
    id("dev.nucleusframework") version "3.0.0"
}

repositories {
    mavenCentral()
    google()
}

dependencies {
    implementation(compose.desktop.currentOs)
    // Entry point — nucleusApplication and DecoratedWindow, with the Tao window runtime
    implementation("dev.nucleusframework:nucleus.nucleus-application:3.0.0")
}
```

Unreleased work ships as `3.1.0-dev-*` builds, listed as pre-releases on the
[releases](https://github.com/NucleusFramework/Nucleus/releases) page.

For more installation options, see the
[install guide](https://nucleusframework.dev/en/docs/start/install) and
[project setup](https://nucleusframework.dev/en/docs/start/project-setup).

## Requirements

Nucleus builds on Compose Multiplatform and requires:

| Requirement | Version | Note |
|-------------|---------|------|
| JDK | 17+ (25+ for AOT cache) | Any vendor — no JetBrains Runtime needed |
| Kotlin | 2.4.21+ | This repo builds with Kotlin 2.4.21 |
| Compose Multiplatform | 1.13.0 | Required by the 3.0 line; will not run on 1.12.x |
| Gradle | 9.0+ | Bundled wrapper is Gradle 9.8.0 |

## Platform support

Each build can compile, run, and package for macOS, Windows, and Linux from a single
codebase.

* **macOS** — Intel (`x64`) and Apple Silicon (`arm64`), shipped as a universal binary. Liquid Glass on macOS 26.
* **Windows** — `x64` and `arm64`.
* **Linux** — `x64` and `arm64`, with Wayland and X11 support.

## Getting started

Create `src/main/kotlin/com/example/Main.kt`:

```kotlin
package com.example

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.Text
import androidx.compose.ui.Modifier
import dev.nucleusframework.application.DecoratedWindow
import dev.nucleusframework.application.nucleusApplication

fun main(args: Array<String>) = nucleusApplication(args) {
    DecoratedWindow(
        onCloseRequest = ::exitApplication,
        title = "MyApp",
    ) {
        Box(Modifier.fillMaxSize()) {
            Text("Hello from Nucleus")
        }
    }
}
```

`nucleusApplication` initializes GraalVM native-image support, takes the
single-instance lock, and primes autolaunch / Windows AUMID when those
modules are on the classpath. Pass the process `args` so deep links,
file associations, and "started at login" see the original command line.
Windows are Tao-backed: the native event loop owns the main thread and doubles
as `Dispatchers.Main`, with no AWT in the process. Inside the block you can call
`onDeepLink { }` and `aotTraining()`; plugin-injected metadata is `NucleusApp`,
not a generated constants object.

On macOS the Tao backend delivers trackpad gestures to Compose as pan events
(`PointerEventType.PanStart` / `PanMove` / `PanEnd`, with `panOffset` in
pixels) and mouse-wheel notches as `Scroll`, with the same distances AWT-based
Compose Desktop produces. Foundation's `Modifier.scrollable` handles both; a custom
`pointerInput` that only reacts to `PointerEventType.Scroll` must also handle
pan, or start the app with `-Dnucleus.tao.trackpadPanEvents=false` to receive
AWT-style `Scroll` events for everything.

Then configure packaging in `build.gradle.kts`:

```kotlin
nucleus.application {
    mainClass = "com.example.MainKt"

    nativeDistributions {
        packageName = "MyApp"
        packageVersion = "1.0.0"
        targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
    }
}
```

```shell
./gradlew run                              # Run locally in a native Tao window
./gradlew packageDistributionForCurrentOS  # Build an installer for your OS
```

The full [quickstart](https://nucleusframework.dev/en/docs/start/quickstart) walks through
each step.

## Resources for learning Nucleus

* [nucleusframework.dev/en/docs](https://nucleusframework.dev/en/docs) — all of Nucleus's documentation
* [Quickstart](https://nucleusframework.dev/en/docs/start/quickstart) — build and package your first app
* [Architecture](https://nucleusframework.dev/en/docs/concepts/architecture) — the layered model behind the framework
* [examples/lab](examples/lab) — the Nucleus Lab, one app that exercises every runtime module, plus the [other samples](examples/)

## What Nucleus provides

**Ship everywhere** — 18 packaging formats (DMG, PKG, EXE, MSI, NSIS, NSIS-Web, Portable,
AppX, DEB, RPM, Pacman, AppImage, raw AppImage, Snap, Flatpak, ZIP, TAR, 7Z), store
publishing (Mac App Store, Microsoft Store, Snapcraft, Flathub), code signing and
notarization, built-in auto-update, deep links, and file associations.

**Feel native** — Decorated windows with native controls, notifications, taskbar/dock
badges and menus, media controls (MPRIS, Now Playing, SMTC), dark mode, accent colors,
global hotkeys, system tray, native context menus, and OS spell check — all behind
clean Kotlin APIs.

**Perform** — GraalVM Native Image compiles your app to a standalone binary with automatic
reachability metadata; a Hello-World Compose window cold-starts in about 0.2 s and around
30 MB of RAM (measured on Windows 11). Or stay on the JVM with an AOT cache (JDK 25+) and
ProGuard-optimized release builds.

## Runtime modules

Each module is published independently to Maven Central — use them together or standalone.

| Module | Description |
|--------|-------------|
| `nucleus.nucleus-application` | `nucleusApplication`, `DecoratedWindow` / `HostedWindow` |
| `nucleus.core-runtime` | Platform detection, single instance, deep links, `NucleusApp` metadata |
| `nucleus.aot-runtime` | AOT cache mode detection |
| `nucleus.updater-runtime` | Auto-update (GitHub / S3 / local directory), SHA-512, delta/blockmap, progress, update level, Windows NSIS hot update |
| `nucleus.updater-testing` | Test updates without publishing — `UpdateFeedServer`, a fault-injecting loopback release host |
| `nucleus.darkmode-detector` | Reactive OS dark mode detection |
| `nucleus.system-color` | Reactive accent color & high contrast detection |
| `nucleus.system-info` | CPU, memory, GPU (NVIDIA/AMD/Intel), temperature, network, processes, disks & volumes (connection type, live updates, eject requests) |
| `nucleus.screen-capture` | Native screen & window capture in physical pixels, window listing, no AWT (GDI / ScreenCaptureKit / X11 / xdg-desktop-portal) |
| `nucleus.window-runtime` | Windowing runtime (Rust `tao`, no AWT) |
| `nucleus.window-core` | Shared window types, layout, chrome (design-system agnostic) |
| `nucleus.window-jewel` | Jewel (IntelliJ theme) integration |
| `nucleus.window-material2` | Material 2 integration |
| `nucleus.window-material3` | Material 3 integration |
| `nucleus.tray` | System tray icon with a native menu (Win32 / NSStatusItem / StatusNotifierItem + DBusMenu), no window backend |
| `nucleus.tray-app` | `TrayApp` — a popup window anchored to the tray icon |
| `nucleus.webview` | Compose WebView, Kotlin Multiplatform — WebView2 / WKWebView / WebKitGTK on desktop, Android, iOS, web |
| `nucleus.widget-runtime` | Glance-like widgets: `NucleusWidget` composables, typed state, inputs — Kotlin Multiplatform (desktop, Android app widgets) |
| `nucleus.widget-windows` | Windows 11 widgets board (Adaptive Cards over `Microsoft.Windows.Widgets.Providers`) |
| `nucleus.widget-macos` | macOS WidgetKit widgets and controls |
| `nucleus.widget-ios` | iOS WidgetKit widgets and controls |
| `nucleus.notification-common` | Cross-platform notification DSL with per-platform option blocks |
| `nucleus.notification-macos` | macOS User Notifications |
| `nucleus.notification-windows` | Windows Toast Notifications |
| `nucleus.notification-linux` | Freedesktop Desktop Notifications |
| `nucleus.launcher-macos` | macOS Dock API — badge, menus |
| `nucleus.launcher-windows` | Windows taskbar — badges, jump lists, overlay icons, thumbnail toolbar |
| `nucleus.launcher-linux` | Unity Launcher — badge, progress, urgency, quicklist |
| `nucleus.media-control` | OS media controls — MPRIS (Linux), Now Playing (macOS), SMTC (Windows) |
| `nucleus.media-engine` | Media playback engine, Kotlin Multiplatform, no UI — Media Foundation / AVPlayer / GStreamer on desktop, ExoPlayer, iOS `AVPlayer`, `<video>` |
| `nucleus.media-player` | Compose video player — zero-copy GPU surface, fullscreen, subtitles, picture-in-picture |
| `nucleus.audio-player` | `AudioPlayer`, audio playback on the same engine (MP3 / AAC / FLAC / WAV everywhere) |
| `nucleus.media-hls` | HLS streaming (Media3 on Android, hls.js on the web; native on desktop and iOS) |
| `nucleus.media-dash` | MPEG-DASH streaming (Media3 on Android, dash.js on the web; native on Windows and Linux) |
| `nucleus.media-smoothstreaming` | Smooth Streaming (Media3 on Android, dash.js on the web, GStreamer on Linux) |
| `nucleus.media-session` | Binds a player to the system media session (Media3 `MediaSession`, `media-control`, Now Playing, `navigator.mediaSession`) |
| `nucleus.menu-macos` | Native macOS menu bar |
| `nucleus.spellcheck` | OS spell check (Hunspell / NSSpellChecker / Windows Spell Checking) |
| `nucleus.freedesktop-icons` | Type-safe freedesktop icon naming constants |
| `nucleus.sf-symbols` | Type-safe SF Symbols catalog |
| `nucleus.taskbar-progress` | Cross-platform taskbar progress bar & attention requests |
| `nucleus.taskbar-progress-tao` | Taskbar progress on the Tao backend |
| `nucleus.global-hotkey` | System-wide keyboard shortcuts |
| `nucleus.energy-manager` | Energy efficiency & screen-awake APIs |
| `nucleus.autolaunch` | Start the app at user login across all platforms |
| `nucleus.scheduler` | OS-scheduled background tasks (Task Scheduler / launchd / systemd) |
| `nucleus.scheduler-testing` | Test doubles for `scheduler` |
| `nucleus.fs-watcher` | Native filesystem watcher |
| `nucleus.share` | Native share sheet, Kotlin Multiplatform (Android, iOS, macOS, Windows, Linux, web) |
| `nucleus.print` | The native print dialog (AppKit, the XDG Print portal, Win32), and pages drawn on the paper chosen there |
| `nucleus.document-writer` | Writes PDF (outlines, links, forms, PDF/A, PDF/UA, encryption, signatures) and XPS documents in pure Kotlin Multiplatform (JVM, Android, iOS, JS) |
| `nucleus.authentication` | Device-owner authentication — Touch ID / Face ID, Windows Hello, polkit, BiometricPrompt — Kotlin Multiplatform |
| `nucleus.secure-storage` | Secrets in the OS credential store (Keychain, Credential Manager, Secret Service / Flatpak Secret portal, Android Keystore) and `SafeStorage` encryption, Kotlin Multiplatform (JVM, Android, iOS) over keyring-rs on desktop |
| `nucleus.speech-recognition` | Streaming speech-to-text, Kotlin Multiplatform (Windows, macOS, Android, iOS) |
| `nucleus.microsoft-store` | The Microsoft Store (`Windows.Services.Store`): in-app purchases (products, consumables, subscriptions, app license and trial) and in-app Store updates |
| `nucleus.flatpak` | Flatpak in-app updates through the Flatpak portal: update monitor, install with progress, restart on the new version, store page (Flathub or any remote) |
| `nucleus.mac-app-store` | The Mac App Store (StoreKit 2): in-app products, with a StoreKit Testing development mode that needs no Apple account |
| `nucleus.location` | Kotlin Multiplatform geolocation — Rust bridge on desktop (Windows Geolocator, Core Location, XDG portal / GeoClue), `LocationManager` on Android, Core Location on iOS, Geolocation API on the web (JS / Wasm) |
| `nucleus.service-management-macos` | macOS `SMAppService` — login items, launch agents, daemons |
| `nucleus.native-ssl` | OS trust store integration |
| `nucleus.native-http` | HTTP client with native SSL |
| `nucleus.native-http-okhttp` | OkHttp engine on `native-http` |
| `nucleus.native-http-ktor` | Ktor engine on `native-http` |
| `nucleus.native-proxy` | OS proxy configuration — WPAD/PAC (Windows), SCDynamicStore/PAC (macOS), GSettings/KDE/env (Linux) |
| `nucleus.linux-hidpi` | Native HiDPI scale detection on Linux |
| `nucleus.graalvm-runtime` | Native-image bootstrap, font fixes, automatic resource inclusion. Daemons/CLIs: `graalvm { headless = true }` to skip AWT/Skiko metadata and GUI `.so`/`.dll` copies |

## Documentation

Full documentation is available at
**[nucleusframework.dev](https://nucleusframework.dev/)** (English and French).

## Community

Ask questions, report bugs, and share what you're building on
[GitHub Discussions](https://github.com/NucleusFramework/Nucleus/discussions), the
[issue tracker](https://github.com/NucleusFramework/Nucleus/issues), and
[#nucleus](https://kotlinlang.slack.com/archives/C0BQYKHBGR0) on the Kotlin Slack.

## License

[MIT](LICENSE)
