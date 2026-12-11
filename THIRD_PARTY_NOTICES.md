# Third-Party Notices

Nucleus itself is distributed under the MIT license (see [`LICENSE`](LICENSE)). This file lists
the third-party components that Nucleus **redistributes** — as derived source, as vendored source,
or as binaries inside a published artifact — together with their licenses and where the full
license text lives.

Full license texts are in [`licenses/`](licenses/):

| File | Applies to |
|------|------------|
| [`licenses/LICENSE-APACHE-2.0.txt`](licenses/LICENSE-APACHE-2.0.txt) | Gradle plugin (derived), `tao`, AccessKit crates (Apache option), `compose-webview-multiplatform` (derived source in `webview`), AndroidX Media3 (derived source in `media-engine`) |
| [`licenses/LICENSE-MIT-accesskit.txt`](licenses/LICENSE-MIT-accesskit.txt) | AccessKit crates (MIT option) |
| [`licenses/LICENSE-BSD-3-Clause-angle.txt`](licenses/LICENSE-BSD-3-Clause-angle.txt) | ANGLE runtime libraries and EGL/KHR headers |
| [`licenses/LICENSE-MIT-robius.txt`](licenses/LICENSE-MIT-robius.txt) | `robius-share` (derived source in `share`), `robius-authentication` (derived source in `authentication`) |
| [`licenses/LICENSE-MIT-robius-speech.txt`](licenses/LICENSE-MIT-robius-speech.txt) | `robius-speech` (desktop binary, Kotlin ports in `speech-recognition`) |
| [`licenses/LICENSE-MIT-tauri-plugin-iap.txt`](licenses/LICENSE-MIT-tauri-plugin-iap.txt) | `tauri-plugin-iap` (derived source in `microsoft-store`) |
| [`licenses/pdfium/`](licenses/pdfium/) | PDFium binaries in `pdfium` / `pdf` / `pdfium-android` and the libraries built into them |

The artifacts that redistribute third-party code ship this file and `licenses/` inside their JAR
under `META-INF/` (`nucleus.window-runtime`, the desktop JARs of `nucleus.share` and
`nucleus.authentication`, the JVM JAR and AAR of `nucleus.speech-recognition`,
`nucleus.microsoft-store`, the desktop JARs of `nucleus.webview` and `nucleus.media-engine`, the desktop JAR of
`nucleus.pdfium` and the AAR of `nucleus.pdfium-android-natives` (PDFium's notices only, under
`META-INF/licenses/pdfium/`) and the
`dev.nucleusframework` Gradle plugin), as required by Apache-2.0 §4(a) and the MIT notice clause.

---

## 1. Compose Multiplatform Gradle plugin — derived source (Apache-2.0)

The Nucleus Gradle plugin (`plugin-build/plugin`) is a **derivative work** of the JetBrains Compose
Multiplatform Gradle plugin (`org.jetbrains.compose.desktop.application`). 127 Kotlin files under
`plugin-build/plugin/src/` retain their original copyright header, for example:

```
Copyright 2020-2022 JetBrains s.r.o. and respective authors and developers.
Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE.txt file.
```

- Project: JetBrains Compose Multiplatform — https://github.com/JetBrains/compose-multiplatform
- License: Apache License, Version 2.0 — [`licenses/LICENSE-APACHE-2.0.txt`](licenses/LICENSE-APACHE-2.0.txt)
- Copyright 2020-2026 JetBrains s.r.o. and respective authors and developers.

Nucleus has substantially modified and extended these files (GraalVM native-image support,
electron-builder packaging backend, AOT cache generation, signing/notarization, auto-update
manifests, sandboxing). Modifications are © Elie Gambache and are MIT-licensed where they are
separable; the Apache-2.0 terms continue to apply to the derived files themselves.

## 2. tao — vendored source, compiled into a shipped binary (Apache-2.0)

`window-runtime` vendors a patched fork of the Rust `tao` crate at
`window-runtime/src/main/native/vendor/tao/`, redirected via `[patch.crates-io]`. It is
compiled into `libnucleus_tao.{dylib,so,dll}`, which ships inside the
`nucleus.window-runtime` JAR.

- Project: tao — https://github.com/tauri-apps/tao
- Version: 0.35.0 (crates.io), plus the six local patches listed in
  `window-runtime/src/main/native/vendor/tao-patches/README.md`
- License: Apache License, Version 2.0 — upstream text kept at
  `window-runtime/src/main/native/vendor/tao/LICENSE`
- Copyright: Tauri Programme within The Commons Conservancy; The winit contributors

## 3. AccessKit — vendored source, compiled into a shipped binary (MIT OR Apache-2.0)

Three AccessKit crates are vendored and patched to project the accessibility tree to AT-SPI
(Linux) and UI Automation (Windows). Each divergence from upstream is documented in the crate's
`VENDORED.md`.

| Crate | Version | Path |
|-------|---------|------|
| `accesskit_windows` | 0.34.0 | `window-runtime/src/main/native/vendor/accesskit_windows/` |
| `accesskit_unix` | 0.22.1 | `window-runtime/src/main/native/vendor/accesskit_unix/` |
| `accesskit_atspi_common` | 0.19.1 | `window-runtime/src/main/native/vendor/accesskit_atspi_common/` |

- Project: AccessKit — https://github.com/AccessKit/accesskit
- License: MIT OR Apache-2.0 (dual). Upstream texts are kept next to each vendored crate as
  `LICENSE-MIT` and `LICENSE-APACHE`.
- Copyright: The AccessKit Authors

## 4. ANGLE (libEGL.dll, libGLESv2.dll) — shipped binary (BSD 3-Clause)

The Tao Windows backend (`window-runtime`) depends on the ANGLE runtime libraries `libEGL.dll`
and `libGLESv2.dll` to provide a Direct3D 11 render path (OpenGL ES translated to D3D11, with a WARP
software fallback for RDP / VM / driverless environments), so they reach every application built on
it.

- Project: The ANGLE Project — https://chromium.googlesource.com/angle/angle
- License: BSD 3-Clause — [`licenses/LICENSE-BSD-3-Clause-angle.txt`](licenses/LICENSE-BSD-3-Clause-angle.txt)
- Copyright 2018 The ANGLE Project Authors. All rights reserved.

The binaries are not committed to this repository, nor built by it. `window-runtime` declares
a dependency on `dev.nucleusframework:nucleus.angle-natives`, published from
[NucleusFramework/angle](https://github.com/NucleusFramework/angle) — a fork of
[google/angle](https://github.com/google/angle) that builds the unmodified upstream sources of the
ANGLE release branch stable Chrome ships, with everything Nucleus cannot reach disabled at build
configuration level: the Vulkan, desktop-GL/WGL, SwiftShader, WebGPU and OpenCL backends. The
artifact version is the Chromium branch number, so it tracks ANGLE's own cadence.

That artifact redistributes the upstream BSD 3-Clause `LICENSE` as `META-INF/LICENSE.angle`,
alongside a per-architecture `META-INF/nucleus/angle-build-win32-*.json` recording the exact ANGLE
commit and the full build configuration. The same BSD 3-Clause text also covers the vendored
Khronos/ANGLE EGL headers used at build time
(`window-runtime/src/main/native/vendor/angle-headers/LICENSE.angle`).

---

## 5. robius-share — derived source, compiled into a shipped binary (MIT)

The `share` module's desktop bridge follows `robius-share`'s payload model and per-platform
strategies (Windows `DataTransferManager` interop, macOS `NSSharingServicePicker`, the Linux XDG
portal), and its minimal D-Bus client is ported from it:

| Nucleus file | Derived from |
|--------------|--------------|
| `share/src/main/native/src/platform/linux/{mod,dbus}.rs` | `crates/share/src/sys/linux.rs`, `crates/share/src/sys/linux/dbus.rs` |
| `share/src/main/native/src/platform/{windows,macos}.rs` | `crates/share/src/sys/{windows,macos}.rs` |
| `share/src/commonMain/kotlin/dev/nucleusframework/share/MimeTypes.kt` | `primaryMimeType` in `crates/share/src/sys/android/ShareSheet.java` |

- Project: Project Robius — https://github.com/project-robius/robius (commit `71966dc2`)
- License: MIT — [`licenses/LICENSE-MIT-robius.txt`](licenses/LICENSE-MIT-robius.txt)
- Copyright (c) 2023-2025 Project Robius

---

## 6. robius-speech — compiled into a shipped binary, and ported to Kotlin (MIT)

`speech-recognition` builds its desktop library (`nucleus_speech`) against the `robius-speech`
crate, pinned by commit in `speech-recognition/src/main/native/Cargo.toml` (it is not published on
crates.io): Windows SAPI dictation, and on macOS its Swift bridge to SFSpeechRecognizer, both
statically linked. The module's Kotlin sources also port parts of it: `Dictation` and the word
comparisons (from `dictation.rs`), the Android backend (from `NativeSpeech.java` /
`SpeechPermissionFragment.java`), and the iOS backend with its segment tracking (from
`NativeSpeech.swift`).

- Project: Project Robius — https://github.com/project-robius/robius (`crates/speech`)
- License: MIT — [`licenses/LICENSE-MIT-robius-speech.txt`](licenses/LICENSE-MIT-robius-speech.txt)
- Copyright (c) 2026 Project Robius Developers

---

## 7. robius-authentication — derived source, compiled into a shipped binary (MIT)

The `authentication` module's desktop bridge follows `robius-authentication`'s per-platform
strategies (macOS `LAContext` policy and `LAError` mapping, Windows Hello through
`IUserConsentVerifierInterop` with a CredUI + `LogonUserW` password fallback, polkit
`CheckAuthorization` on Linux); the Windows fallback is ported from it:

| Nucleus file | Derived from |
|--------------|--------------|
| `authentication/src/main/native/src/platform/windows/fallback.rs` | `crates/authentication/src/sys/windows/fallback.rs` |
| `authentication/src/main/native/src/platform/windows/mod.rs` | `crates/authentication/src/sys/windows/mod.rs` |
| `authentication/src/main/native/src/platform/macos.rs` | `crates/authentication/src/sys/apple.rs` |
| `authentication/src/main/native/src/platform/linux/mod.rs` | `crates/authentication/src/sys/linux/mod.rs` |

The Linux D-Bus client (`platform/linux/dbus.rs`) reuses the marshalling of `share`'s, itself
ported from `robius-share` (§5).

- Project: Project Robius — https://github.com/project-robius/robius (commit `ad00d61b`)
- License: MIT — [`licenses/LICENSE-MIT-robius.txt`](licenses/LICENSE-MIT-robius.txt)
- Copyright (c) 2023-2025 Project Robius

---

## 8. tauri-plugin-iap — derived source, compiled into a shipped binary (MIT)

The Windows backend of `microsoft-store` is derived from tauri-plugin-iap's desktop code and keeps
its copyright notice in the file headers:

| Nucleus file | Derived from |
|--------------|--------------|
| `microsoft-store/src/main/native/src/windows_store.rs` | `src/windows.rs` |
| `microsoft-store/src/main/native/src/protocol.rs` | `src/windows.rs` |

Both are compiled into `nucleus_msstore.dll`. Nucleus decoupled the code from Tauri, replaced its model
and FFI with a JSON protocol of its own, and reworked the parts listed in the file headers.

- Project: tauri-plugin-iap — https://github.com/Choochmeque/tauri-plugin-iap
- License: MIT — [`licenses/LICENSE-MIT-tauri-plugin-iap.txt`](licenses/LICENSE-MIT-tauri-plugin-iap.txt)
- Copyright (c) 2025 Vladimir Pankratov

---

## 9. stb_image / stb_image_resize2 — vendored source, compiled into a shipped binary (MIT OR public domain)

`tray/src/main/native/linux/stb_image.h` and `stb_image_resize2.h` (Sean Barrett and contributors,
https://github.com/nothings/stb) are compiled into `libnucleus_tray.so` to decode and scale tray
icons. They are dual-licensed; Nucleus uses them under the MIT License (Alternative A at the end of
each header):

```
Copyright (c) 2017 Sean Barrett
Permission is hereby granted, free of charge, to any person obtaining a copy of
this software and associated documentation files (the "Software"), to deal in
the Software without restriction, including without limitation the rights to
use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies
of the Software, and to permit persons to whom the Software is furnished to do
so, subject to the following conditions:
The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.
THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## 10. compose-webview-multiplatform — derived source (Apache-2.0)

The `webview` module (imported from NucleusFramework/ComposeNativeWebview, itself Apache-2.0)
keeps the API and the mobile implementations of `compose-webview-multiplatform` almost verbatim,
under the `dev.nucleusframework.webview` package:

| Nucleus path | Derived from |
|--------------|--------------|
| `webview/src/commonMain/kotlin/dev/nucleusframework/webview/**` (`WebView`, `WebViewState`, `WebViewNavigator`, settings, cookies, JS bridge, request interception) | `webview/src/commonMain/kotlin/com/multiplatform/webview/**` |
| `webview/src/androidMain/**` | `webview/src/androidMain/kotlin/com/multiplatform/webview/**` |
| `webview/src/iosMain/**`, `webview/src/nativeInterop/**` | `webview/src/iosMain/kotlin/com/multiplatform/webview/**`, `webview/src/nativeInterop/**` |

Changes: package rename, explicit API, the desktop (Nucleus `NativeView`: WebView2 / WKWebView /
WebKitGTK) and Wasm (IFrame) targets, and the fixes described in
[`docs/internals/webview.md`](docs/internals/webview.md).

- Project: compose-webview-multiplatform — https://github.com/KevinnZou/compose-webview-multiplatform
- License: Apache-2.0 — [`licenses/LICENSE-APACHE-2.0.txt`](licenses/LICENSE-APACHE-2.0.txt)
- Copyright (c) KevinnZou and contributors

---

## 11. PDFium — shipped binary (BSD 3-Clause, with bundled third-party libraries)

`pdfium`, `pdf` and `pdf-compose` render PDF documents with PDFium. The binaries are not built by this repository:
they are the prebuilt releases of [bblanchon/pdfium-binaries](https://github.com/bblanchon/pdfium-binaries)
(MIT build scripts, unmodified PDFium sources), pinned in
`pdfium/src/main/native/shared/pdfium.version`, and, for iOS, a static build of the same
release published by [NucleusFramework/pdfium-binaries](https://github.com/NucleusFramework/pdfium-binaries).
They reach consumers as:

| Artifact | PDFium binary |
|----------|---------------|
| `nucleus.pdfium` (desktop JAR) | `pdfium.dll` / `libpdfium.dylib` / `libpdfium.so` beside `nucleus_pdfium` |
| `nucleus.pdfium-android-natives` (AAR) | `libpdfium.so` per ABI |
| `nucleus.pdfium` (iOS klib) | `libpdfium.a`, linked into the app |
| `nucleus.pdf` (js / wasmJs klib) | `pdfium.wasm` and its emscripten glue |

- Project: PDFium — https://pdfium.googlesource.com/pdfium/
- License: BSD 3-Clause — [`licenses/pdfium/pdfium.txt`](licenses/pdfium/pdfium.txt)
- Copyright 2014 The PDFium Authors

PDFium links third-party libraries whose notices travel with it, one file each in
[`licenses/pdfium/`](licenses/pdfium/): Abseil, AGG 2.3, fast_float, FreeType, ICU, Little CMS,
libjpeg-turbo, OpenJPEG, libpng, LLVM libc, simdutf, zlib, and on Android Catapult,
cpu_features and libunwind. `pdfium-binaries.txt` is the MIT license of bblanchon's build scripts.

---

## 12. AndroidX Media3 — derived source (Apache-2.0)

### Extractors

`media-engine` plays Matroska / WebM, Ogg and FLV on macOS and iOS (containers AVFoundation
refuses) by demuxing them in Kotlin: Media3's extractors and the reader utilities they need are
ported from Java to common Kotlin, under `dev.nucleusframework.mediaplayer.demux`. Decoding is the
OS's (VideoToolbox, AudioToolbox); no Media3 decoder or binary is shipped.

| Nucleus path | Derived from (Media3 1.10.1) |
|--------------|------------------------------|
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/demux/*.kt` (`ParsableByteArray`, `ParsableBitArray`, `Extractor`, `ExtractorInput`, `TrackOutput`, `SeekMap`, `Format`, `AvcConfig`, `HevcConfig`, `NalUnitUtil`, constants) | `libraries/common/src/main/java/androidx/media3/common/**`, `libraries/container/src/main/java/androidx/media3/container/**`, `libraries/extractor/src/main/java/androidx/media3/extractor/*.java` |
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/demux/mkv/**` | `libraries/extractor/src/main/java/androidx/media3/extractor/mkv/**` |
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/demux/ogg/**` (with `VorbisUtil`, `OpusUtil`, the FLAC readers) | `libraries/extractor/src/main/java/androidx/media3/extractor/ogg/**`, `…/extractor/{VorbisUtil,VorbisBitArray,OpusUtil,FlacStreamMetadata,FlacMetadataReader,FlacFrameReader,FlacSeekTableSeekMap}.java` |
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/demux/flv/**` | `libraries/extractor/src/main/java/androidx/media3/extractor/flv/**`, `…/extractor/AacUtil.java` |

Changes: translated to Kotlin for every target (no JVM API), cut down to what the extractors use
(no `ExtractorsFactory`, DRM, Dolby Vision, TrueHD rechunking or subtitle transcoding), and the
additions described in [`docs/internals/media-player.md`](docs/internals/media-player.md)
("Demuxed containers"). Each file names the Media3 source it follows.

### Subtitle parsers

The subtitle parsers of `media-engine` are Kotlin ports of Media3's, under the
`dev.nucleusframework.mediaplayer.subtitle` package:

| Nucleus path | Derived from (Media3 1.10.1) |
|--------------|------------------------------|
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/subtitle/Ssa*.kt` | `libraries/extractor/src/main/java/androidx/media3/extractor/text/ssa/**` |
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/subtitle/Ttml*.kt` | `libraries/extractor/src/main/java/androidx/media3/extractor/text/ttml/**` |
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/subtitle/PgsParser.kt` | `libraries/extractor/src/main/java/androidx/media3/extractor/text/pgs/PgsParser.java` |
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/subtitle/Cea608Decoder.kt` | `libraries/extractor/src/main/java/androidx/media3/extractor/text/cea/Cea608Decoder.java` |
| `media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/subtitle/Cea708Decoder.kt` | `libraries/extractor/src/main/java/androidx/media3/extractor/text/cea/Cea708Decoder.java` |

Changes: translated to Kotlin common code (no Android types: our own cue, span and layout model,
a small XML reader in place of `XmlPullParser`), one cue per event instead of time slices, the
`.sup` and Scenarist SCC file framing added, image (TTML), ruby and vertical text dropped.

### Offline segment addressing (ported logic)

`MediaDownloads` stores DASH and Smooth Streaming streams on the desktop and the web with a
crawler of ours that addresses segments as Media3 does. No Media3 source is copied; the behaviour
of these classes is ported to Kotlin in
`media-engine/src/commonMain/kotlin/dev/nucleusframework/mediaplayer/offline/AdaptiveManifests.kt`:

| Behaviour | Media3 source |
|-----------|---------------|
| Inheritance of `SegmentBase` / `SegmentList` / `SegmentTemplate` across Period, AdaptationSet and Representation, `SegmentTimeline` repeats, segment counts of a duration-based template | `exoplayer-dash`: `DashManifestParser`, `SegmentBase` |
| URL template identifiers (`$RepresentationID$`, `$Number$`, `$Time$`, `$Bandwidth$`, `$$`, `%0<width>d`) | `exoplayer-dash`: `UrlTemplate` |
| ISO 8601 durations (average months and years) | `common`: `Util.parseXsDuration` |
| Smooth Streaming chunk start times (`t` / `d` / `r`), URL placeholders, the `.ism[l][/Manifest]` test | `exoplayer-smoothstreaming`: `SsManifestParser`, `SsManifest.StreamElement`, `SsMediaSource` |

The Android target uses Media3 itself (a dependency, not redistributed source).

- Project: AndroidX Media — https://github.com/androidx/media
- License: Apache-2.0 — [`licenses/LICENSE-APACHE-2.0.txt`](licenses/LICENSE-APACHE-2.0.txt)
- Copyright (C) The Android Open Source Project

---

## Build-time tools (not redistributed)

These are resolved on the build machine and are **not** shipped inside any Nucleus artifact. They
are listed for transparency, not as a redistribution notice.

- **electron-builder** 26.18.1 (MIT) — packaging backend for 17 of the 18 target formats. The
  plugin embeds only a pinned `package.json` / `package-lock.json` pair
  (`plugin-build/plugin/src/main/resources/nucleus/electron-builder/`) and installs the tree with
  `npm ci --ignore-scripts` into a build-local directory. See
  `scripts/update-electron-builder-lock.sh`.
- **GraalVM** (GraalVM CE: GPLv2 with Classpath Exception; Oracle GraalVM: GFTC) — downloaded on
  demand when `graalvm { isEnabled = true }`. Selecting `GraalvmDistribution.ORACLE` makes the
  plugin emit a licensing warning, because the GFTC restricts charging a fee in connection with
  redistributing the program.

## Transitive Rust crates

`libnucleus_tao` statically links the full Rust dependency tree of the `nucleus_tao` crate (`jni`,
`once_cell`, the `gtk-rs` stack, `zbus`, `windows`, `x11-dl`, …), which is permissively licensed
(predominantly MIT and Apache-2.0). The authoritative, version-exact list is
`window-runtime/src/main/native/Cargo.lock`; regenerate a per-crate license inventory with
`cargo license` or `cargo about` from `window-runtime/src/main/native/`. Sections 2 and 3
above cover the crates Nucleus has forked and therefore redistributes as source. One exception
to MIT / Apache-2.0: on Windows, `clipboard-win` and its `error-code` dependency are under the Boost
Software License 1.0, which requires no notice for copies in machine-executable object code only.

`libnucleus_location` (`nucleus.location`) likewise statically links its crate tree (`jni`,
`windows`, `objc2` / `objc2-core-location`, `zbus`, …), all MIT and/or Apache-2.0; the list is
`location/src/main/native/Cargo.lock`. Its design follows
[robius-location](https://github.com/project-robius/robius/tree/main/crates/location) (MIT), from
which no source is copied.

`libnucleus_secure_storage` (`nucleus.secure-storage`) statically links keyring-rs's crates
([keyring-rs](https://github.com/open-source-cooperative/keyring-rs): `keyring-core`,
`apple-native-keyring-store`, `windows-native-keyring-store`, `zbus-secret-service-keyring-store`,
all MIT OR Apache-2.0) and their tree (`security-framework`, `windows-sys`, `secret-service`,
`zbus`, RustCrypto's `aes` / `cbc` / `hkdf` / `sha2`, …), all MIT and/or Apache-2.0; the list is
`secure-storage/src/main/native/Cargo.lock`. They are used as published, unmodified.
