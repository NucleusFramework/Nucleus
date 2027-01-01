# A Tao app without `java.desktop` (prototype)

**Status: prototype, measured on Linux x64, checked on macOS arm64 and Windows x64.** `nucleusOptimization { noJavaDesktop = true }` builds the
jlink runtime of a Tao app without `java.desktop`, `jdk.accessibility` and
`jdk.unsupported.desktop`. The Material 3 hello world (`examples/cmp-demo`) and the Lab
(`examples/lab/app`, Jewel) run from such an image on Wayland and on X11. It is opt-in, the
`nucleusOptimization = true` master does not turn it on, and nothing here is a clean design yet:
it proves the idea and measures it. macOS ([macOS](#macos-arm64)) and
Windows ([Windows](#windows-x64)) were built and run.

Why: once the AWT toolkit is never started ([awt-toolkit-free.md](awt-toolkit-free.md)), the module
still costs ~23 MB of runtime image (~5.6 MB of the `.deb`), and the Lab still loads ~330 of its
classes (Jewel typography, Compose's AWT event plumbing, cursors) for ~170 ms of class loading.

## What the switch does

- `runtimeModules(app)` (`ApplyNucleusOptimization.kt`) drops the three modules from the jlink
  list (`suggestRuntimeModules`, `createRuntimeImage`) and adds `java.datatransfer` and `java.xml`,
  which `java.desktop` used to pull in transitively: Compose's clipboard API is
  `java.awt.datatransfer` (its own module, kept), and the Lab parses XML.
- `run` gets `--limit-modules=<the same list>`, so the dev loop fails the way the packaged app does
  instead of silently using the JDK's `java.desktop`.
- `checkNoJavaDesktop` (`AbstractCheckNoJavaDesktopTask`, a dependency of `createRuntimeImage`)
  scans the runtime classpath with ASM and writes `build/nucleus/no-java-desktop-report.txt`:
  - **link time**: classes that extend, implement or catch a `java.desktop` type; they cannot load
    at all;
  - **init time**: a `<clinit>` touching one; the whole class fails on first use;
  - **run time**: per-jar counts of the remaining references, which only fail on the path that
    executes them. Guarded references (the transform's own `if (absent)`) are still counted.
  For the Lab: 88 link-time classes (all on paths a Tao app never takes: `ComposeWindow`,
  `SkiaLayer`, JNA's `WindowUtils`, FileKit's AWT pickers), 13 init-time, 376 run-time.
- `NoJavaDesktopTransform` (Gradle artifact transform, chained after `AwtToolkitFreeTransform`,
  layer damage and LCD) rewrites `ui-desktop`, `foundation-desktop` and `jewel-*` jars; each rule
  calls `NoJavaDesktopHooks` (`window-runtime`, package `dev.nucleusframework.internal.nojavadesktop`,
  out of the ABI dump). Every hook behaves as the code it replaced when `java.desktop` is present,
  so a patched jar still works on a full runtime.

### The transform's rules

| # | Where | What fails without `java.desktop` | Rewrite |
|---|---|---|---|
| 1 | any class | a `catch (HeadlessException)` (Compose's clipboard) fails the class at link time | catch type → its JDK superclass (`UnsupportedOperationException`, `Error`, `Exception`, `IllegalStateException`) |
| 2 | `AwtEvents_desktopKt.getAwtEventOrNull*` | `instanceof java.awt.event.*` on the Tao event | `if (absent) return null` |
| 3 | `TextFieldKeyInput_desktopKt.isTypedEvent` | same, on every key press in a text field | asks `typedEventState(nativeEvent)` (the Tao carrier says `KEY_TYPED` + printable) |
| 4 | `PointerIcon(Cursor(n))`, `AwtCursor(Cursor(n))` | `new java.awt.Cursor` (Compose's text / hand icons, Jewel's links) | `pointerIcon(n)` → `TaoPointerIcon` |
| 5 | Jewel `computeLineHeightPx(Font)` callers | AWT `Font` + `FontMetrics` (Jewel typography) | `lineHeightPx(anchor, ".ttf", size)` from Skia metrics |
| 6 | `<clinit>` static fields of AWT type | Jewel's `TypographyKt.image` `BufferedImage` | `if (absent) F = null else <original>` (straight-line initializers only) |
| 7 | `GraphicsEnvironment.isHeadless()` | Jewel's text context menu | `isHeadless()` hook; `KeyEvent.getKeyText(int)` (Compose `Key.toString()`) → `keyText()` |
| 8 | every Jewel class naming Swing's `KeyStroke` (`MenuController`, `MenuItemShortcutProvider`…) | the shortcuts of an open menu (Ctrl+A, Ctrl+C) | the type becomes `MenuKeyStroke` (`window-runtime`), signatures included: an app must not call these members with a `KeyStroke` |
| 9 | Jewel `StandaloneMenuItemShortcutHintProvider.getShortcutHint` | `KeyStroke` + `KeyEvent` texts | `jewelShortcutHint` ("Ctrl+C", "⌘C") |
| 10 | Compose `DragAndDropEvent.awtTransferable` | `instanceof DropTarget*Event` | `dropTransferable(nativeEvent)` reads the Tao drop carrier |
| 14 | indy lambdas whose impl ignores an AWT parameter (Jewel popups' `onMove`) | native image only: the lambda's functional type names `MouseEvent` | that parameter becomes `Object` in the impl, `bsmArgs[1]` and `[2]` |
| 15 | FileKit `XdgFilePickerPortal.resolveXdgPortalParent`, `WindowsFilePicker.resolveWindowsDialogHandle` | native image only: JNA `Native::getWindowID` / `getWindowPointer` as the converter | `if (absent) noAwtWindowResolver() else <original>` |
| 16 | any class of a patched JAR | native image only: generic signatures naming AWT (`Function1<MouseEvent, Unit>` on Jewel's `OnMoveNode`) | the `Signature` attribute is dropped |
| 17 | JNA `com.sun.jna.Native` | native image only: its reflection entry makes `getWindowID(Window)` & co. queryable | the five AWT handle methods are removed |
| 18 | any class of a patched JAR: Compose resources' `getSystemEnvironment()` | `Toolkit.getDefaultToolkit().getScreenResolution()`, behind every `getString(Res.string…)` outside a composition (a view model): the coroutine dies, the window stays | `screenResolution()`: 160 (`mdpi`), what the library takes itself when AWT is headless |

Rule 4 needs a constant cursor type: the default splitter of `components-splitpane` chooses its own with a
branch (`Cursor(if (isHorizontal) E_RESIZE else S_RESIZE)`) and still fails; give the split pane a
`splitter { }` of the app's.

The pre-filter only opens classes whose constant pool names `java/awt/` or `javax/swing/`
(the second one was missing at first: `StandaloneShortcutProvider` names only Swing, so rule 8 never
ran).

### `window-runtime`

- Synthetic key events: `taoKeyEvent` / `taoTypedKeyEvent` hand Compose a `TaoKeyEventCarrier`
  (id, modifiers, key code, char, location, repeat) instead of a `java.awt.event.KeyEvent` when
  the module is absent; `KeyEvent.isRepeat` reads it.
- Inbound drag and drop: `TaoInboundDragEvents` builds a `TaoPlainDragEvent` (payload + position)
  instead of the `DropTargetDragEvent` / `DropTargetDropEvent` pair, which stays behind
  `TaoAwtDragEvents`; the same event serves a headless AWT (see
  [tao-linux-dnd.md](tao-linux-dnd.md)).
- Clipboard: `ClipboardPayload.from` skips `DataFlavor.imageFlavor` (null without AWT, see the
  pitfalls) and keeps the PNG stream, its AWT image work moved to `AwtClipboardImages`; the Linux /
  macOS / Windows transferables only offer
  `imageFlavor` when it exists. Images travel as `image/png` bytes. On Windows, Skia converts them
  to and from the DIB formats (`pngToDibV5`, `dibToPng`), which many apps read or write alone.
- The AWT splash screen is only closed when the module exists.

### The Lab

`ClipboardPort` writes and reads `image/png` (Skia encodes and decodes) when `java.desktop` is
absent, and its AWT images live in `AwtImages`. Its `Flavored` transferable now returns a fresh
stream per read (see the pitfalls).

## Verified (Linux x64, GNOME Shell nested, Wayland and `--x11`)

`scripts/awt-toolkit-free-e2e.py` now fails on any `NoClassDefFoundError` /
`ClassNotFoundException` / `LinkageError` naming an AWT, Swing, `sun.awt`, `sun.java2d`,
`sun.font`, ImageIO, accessibility or beans class, on `VerifyError` /
`ExceptionInInitializerError` / an unhandled Tao exception, and when the app exited. `--steps`
scripts clicks, right-clicks, hovers, drags, typing, keys and screenshots.

- cmp-demo: the standard scenario on Wayland and X11.
- Lab: Popups & menus, Clipboard (type, Ctrl+A/C/V, the Jewel text context menu and its hints,
  Copy image → Read clipboard = `image/png` 64×32, Copy text), Keyboard & IME (key log with
  `Key.toString()`, IME field), Pointer & hover (hover on a Jewel link), Focus, Scroll, Spellcheck,
  Accessibility, Gestures, Overview, Drag & drop (outbound drags start a native session).
- Release builds (ProGuard) of both: the same scenarios for the Lab's clipboard and keyboard
  probes, the standard one for cmp-demo. The release run caught the ProGuard frame pitfall below.
- Not exercised: an inbound drop. Mutter's RemoteDesktop pointer never completes a drop into
  the same window, with or without `java.desktop` (same "cancelled" result on the full runtime),
  so rule 10 is untested end to end. `TaoHeadlessDndTest` covers the events and the hook.

## Measured

Linux x64, release builds, `nucleusOptimization = true` (cmp-demo through
`-Pnucleus.demo.optimization=true`), the app images copied to the NVMe disk (not `/tmp`, a tmpfs).
Cold = every file of the app evicted with `posix_fadvise(DONTNEED)`, then launch → first window in
a nested GNOME Shell; warm = the next launch; PSS of the process tree 5 s after the window. The
build switches: `-Pnucleus.demo.noJavaDesktop=true`, `-Pnucleus.lab.noJavaDesktop=true`,
`-Pnucleus.lab.aot=true`.

Sizes (release, ProGuard; runtime = `lib/runtime`, xz = `tar -cJ` at `-9`):

| | runtime | runtime xz | `.deb` |
|---|---|---|---|
| cmp-demo (JDK 27), with `java.desktop` | 90.9 MB | 19.8 MB | 39.4 MB |
| cmp-demo, `noJavaDesktop` | 67.6 MB | 14.1 MB | 33.8 MB (−5.6) |
| Lab (JDK 25.0.5.1), with | 92.0 MB | 19.7 MB | 67.9 MB |
| Lab, `noJavaDesktop` | 70.7 MB | 14.9 MB | 63.1 MB (−4.8) |
| Lab + AOT cache, with | 92.0 MB | | 77.3 MB (`app.aot` 58.2 MB) |
| Lab + AOT cache, `noJavaDesktop` | 70.7 MB | | 71.7 MB (−5.5; `app.aot` 55.0 MB) |

Startup, launch → first window, and PSS (6 interleaved runs, medians):

| | cold | warm | PSS |
|---|---|---|---|
| cmp-demo, with | 1009 ms | 830 ms | 144 MB |
| cmp-demo, `noJavaDesktop` | 995 ms | 830 ms | 151 MB |
| Lab, with | 1520 ms | 1245 ms | 231 MB |
| Lab, `noJavaDesktop` | 1445 ms (−75) | 1203 ms (−42) | 248 MB |
| Lab + AOT cache, with | 710 ms | 607 ms | 205 MB |
| Lab + AOT cache, `noJavaDesktop` | 672 ms (−38) | 568 ms (−39) | 207 MB |

### With stored JARs

`nucleusOptimization { storedJars }` ([stored-jars.md](stored-jars.md), cherry-picked here from
`feat/stored-jars`) writes the app JARs with STORED entries so the `.deb`'s xz sees the classes in
the clear (checked: every entry of `lib/app/*.jar` is stored). Same release builds, all
optimizations; "deflated" is `-P…storedJars=false`. Sizes in MB (app = `lib/app`, AOT cache
included); times and PSS are medians of 5, cold = page cache evicted.

| | `.deb` | runtime | app | cold | warm | PSS |
|---|---|---|---|---|---|---|
| cmp-demo, with, deflated | 39.4 | 90.9 | 35.8 | 1003 ms | 845 ms | 148 |
| cmp-demo, with, stored | 31.5 | 90.9 | 50.0 | 974 ms | 796 ms | 148 |
| cmp-demo, `noJavaDesktop`, deflated | 33.8 | 67.6 | 35.8 | 1001 ms | 834 ms | 156 |
| cmp-demo, `noJavaDesktop`, stored | **25.8** | 67.6 | 50.0 | 968 ms | 794 ms | 157 |
| Lab, with, deflated | 67.9 | 92.0 | 71.2 | 1541 ms | 1256 ms | 237 |
| Lab, with, stored | 43.4 | 92.0 | 120.7 | 1462 ms | 1148 ms | 237 |
| Lab, `noJavaDesktop`, deflated | 63.1 | 70.7 | 71.2 | 1434 ms | 1201 ms | 249 |
| Lab, `noJavaDesktop`, stored | **38.5** | 70.7 | 120.7 | 1403 ms | 1128 ms | 257 |
| Lab + AOT, with, deflated | 77.3 | 92.0 | 129.4 | 733 ms | 605 ms | 208 |
| Lab + AOT, with, stored | 52.5 | 92.0 | 178.8 | 725 ms | 596 ms | 208 |
| Lab + AOT, `noJavaDesktop`, deflated | 71.7 | 70.7 | 126.2 | 704 ms | 578 ms | 208 |
| Lab + AOT, `noJavaDesktop`, stored | **46.9** | 70.7 | 175.6 | 690 ms | 578 ms | 209 |

The two savings add up almost exactly (cmp-demo −5.6 and −8.0 MB, Lab −4.8 / −5.5 and −24.6 /
−24.8 MB). Against the native images ([above](#native-images-graalvm)): the JVM hello world with
both is 25.8 MB vs 17.8 MB native (20.7 MB native with `java.desktop`), i.e. 8 MB (45 %) above
the native `.deb` and 5 MB above the native image that keeps AWT; the Lab without AOT is 38.5 MB
vs 46.6 MB native, *smaller* than its native image (stored bytecode under xz beats compiled
code), and 46.9 MB with the AOT cache, about the same. Installed size is the other way round:
the stored Lab takes 191 MB of runtime + app (246 MB with AOT) against 183 MB native, and starts
in 0.7–1.4 s against 0.41 s. cmp-demo has no AOT row: its training run never ends on its own
(below).

Classes loaded (`-Xlog:class+load`, standard E2E scenario): Lab 8636 → 8153, of which
`java.desktop` 334 → 0; cmp-demo 4538 → 4470, `java.desktop` 29 → 0 (`HeadlessException`,
`SplashScreen`, `GraphicsEnvironment`, the `KeyEvent` chain, `Toolkit`).

Reading it:

- The size win is the whole point and it is real: −23 MB of runtime, −5.6 MB of `.deb` (xz
  already squeezes AWT's native libraries well), on top of the toolkit-free work.
- Startup: nothing for the hello world (it only loaded 29 classes of the module), ~40 ms for
  the Lab with or without the AOT cache (its Jewel typography no longer goes through AWT fonts).
- PSS: no gain. cmp-demo's runs alternate 142 / 154 MB in both variants (noise); without the AOT
  cache the Lab measured +17 MB, every run (236–255 vs 226–233 MB), with it the two are equal. Not
  explained; the Skia line-height hook now closes its typefaces at once, measured before that change.
- cmp-demo has no AOT numbers: its app never ends the training run on its own
  (`generateReleaseAotCache` times out), with or without `java.desktop`.
- Without the AOT cache these images have no CDS archive at all, which is why their absolute
  times are about twice the AOT ones; compare variants within a row pair only.

## Native images (GraalVM)

The JDK native-image compiles from always has `java.desktop`, so the switch cannot remove a
module there: it must keep AWT *unreachable*. AWT cost the image twice: the companion libraries
copied next to the executable (`libawt*`, `libfontmanager`, `libjavajpeg`, `liblcms`, …, ~5 MB)
and the AWT / Java2D / X11 code compiled in. `graalvm { headless = true }` drops both but also
Skiko's and Compose's metadata, so it is no option for a GUI. With `noJavaDesktop` the plugin:

- passes `-Dnucleus.noJavaDesktop=true` and initializes `NoJavaDesktopHooks` (window-runtime) and
  `NoJavaDesktopFlag` (core-runtime) **at build time**: `isAbsent` is a constant, so every
  `if (absent)` of the transform and of the runtime code folds and the AWT branch is never analysed
  (on the JVM the same field still reads the module layer);
- excludes the services `java.desktop` provides (`-H:ServiceLoaderFeatureExcludeServices`, list in
  `NO_JAVA_DESKTOP_SERVICES`): `DataFlavor` loads `DesktopDatatransferService` by ServiceLoader and
  its provider starts the toolkit, which alone pulled XToolkit into every image;
- skips the L1 packs `jdk-awt`, `jdk-fonts`, `jdk-graphics2d` and every `java.desktop` type of the
  other packs, the L3 platform metadata, the static analysis, the L2 repository and the metadata
  embedded in the libraries' JARs (`--exclude-config` + a filtered copy; window-runtime registers
  `java.awt.dnd.*`), all through `JavaDesktopTaint` (`NoJavaDesktopMetadata.kt`): a class is
  *tainted* when its superclass, interfaces, fields or method signatures name a `java.desktop`
  class, transitively. Only *AWT-bound* types are dropped whole (`isAwtBound`: a `java.desktop`
  class, a class that extends one or is nested in one that does, an AWT wrapper whose instance
  fields or constructors take a `java.desktop` type); elsewhere a method or field
  whose signature is tainted is removed, and `allDeclaredMethods` / `allDeclaredFields` on a class
  with one such member are expanded into the clean list (JNA's `Native.getComponentID(Component)`).
  The static analysis registers *every* method of a class with natives for JNI: non-native ones
  whose code names AWT are dropped too (Skiko's `WinApiEdtInvoker.invokeAndWaitWhilePumping`);
- no longer copies the AWT libraries (nor the `libjvm` / `libjava` shims they link) and deletes
  stale ones from the shared output directory;
- transform rules 11–13 and runtime guards for the remaining code roots (found with
  `-H:+PrintAnalysisCallTree -H:PrintAnalysisCallTreeType=CSV` and `-H:AbortOnTypeReachable=`,
  through `-Pnucleus.demo.nativeImageArgs` / `-Pnucleus.lab.nativeImageArgs`): Skiko's
  `Setup.init` system look and feel, the `SwingDispatcher` fallback of the generated
  `NucleusMainUIDispatcher`, Compose's `isRtl` (`ComponentOrientation`, which would also fail on
  the JVM), `DesktopUriHandler` (→ `TaoUriHandler`), Compose's AWT system clipboard, the AWT
  `MouseWheelEvent` fallback of `TaoSyntheticMouseWheelEvent`, the clipboard's ImageIO paths,
  `NucleusUiThread.post`'s `EventQueue`.

Both images now reach no `java.desktop` class at all (only `java.awt.datatransfer`, which is the
`java.datatransfer` module). The hello world kept five AWT `<clinit>`s as roots (`Toolkit`,
`Component`, `AWTEvent`, `Cursor`, `Canvas`) through two registrations whose members the filter had
already cleaned:

- Compose's `AwtCursor`, registered for reflection by the L1 pack: its `cursor` field is a
  `java.awt.Cursor`, queryable like every member of a reflection-registered type, and
  `Cursor.<clinit>` reaches `Toolkit` and `GraphicsEnvironment`.
- Skiko's `HardwareLayer.Companion`, registered for JNI by the static analysis: its hub names
  `HardwareLayer` (a `Canvas`) as its declaring class, so `Component.<clinit>` and `AWTEvent` came
  along.

Hence the AWT-bound rule above; it also removed 26 types from the Lab. The Lab kept XToolkit until
four more roots were cut, none of them code a call tree shows (`MouseEvent`'s `<clinit>` calls
`Toolkit.getDefaultToolkit()`, so the mere reachability of the type pulls the whole toolkit in):

- **FileKit** handed its pickers JNA's `Native::getWindowID` / `getWindowPointer` as the AWT
  window converter: transform rule 15 passes `NoJavaDesktopHooks.noAwtWindowResolver()` instead.
- **Jewel lambdas** (`ListComboBox`, `SearchTextField` popups) take a `MouseEvent` they never read;
  the class native-image generates for an indy lambda embeds the functional type: rule 14 retypes
  that parameter to `Object`.
- **Generic signatures**: native-image registers the types named by the generic signatures of
  every class it keeps in the image heap or for reflection (`ReflectionDataBuilder.
  registerTypesForHeapType` → `registerTypesForGenericSignature`). Jewel's `OnMoveElement` /
  `OnMoveNode` carry `Function1<MouseEvent, Unit>`; rule 16 drops every `Signature` attribute that
  names a `java.desktop` type (only reflection reads them).
- **Reflection-registered classes make every member queryable**: a type in the `reflection`
  section, even with only `jniAccessible: true` and no member list, registers the parameter types
  of all its methods. `launcher-windows`' `NativeWindowsTaskbarBridge.nativeGetHwnd(Window)` now
  takes `Any` (same JNI symbol, a `jobject` either way), and rule 17 removes JNA `Native`'s five
  AWT handle methods (`getWindowID`, `getComponentID`, `getWindowPointer`, `getComponentPointer`,
  `getWindowHandle0`), which cannot run without `java.desktop` anyway. Entries of the `jni`
  section do not do this (Skiko's `HardwareLayer` there keeps `InputMethodEvent` unreachable).

At run time neither image maps an AWT library or starts a toolkit thread (E2E, Wayland and
`--x11`).

| native, Linux x64, CE 25.6.5 | executable | installed | `.deb` | cold | warm | PSS |
|---|---|---|---|---|---|---|
| cmp-demo, with | 41.9 MB | 69.8 MB | 20.7 MB | 304 ms | 232 ms | 89 MB |
| cmp-demo, `noJavaDesktop` | 36.3 MB | 59.3 MB | 17.8 MB (−2.9) | 321 ms | 232 ms | 87 MB |
| Lab, with | 162.5 MB | 197.2 MB | 50.4 MB | 421 ms | 265 ms | 161 MB |
| Lab, `noJavaDesktop` | 153.3 MB | 183.2 MB | 46.6 MB (−3.8) | 413 ms | 256 ms | 152 MB |

Medians of 5 (cold = page cache of the app folder evicted, on disk). The win is size and a
little memory; startup moves within the noise (the hello world's cold start went from 37 ms faster
to 17 ms slower between two runs of the same images). Cutting the
Lab's last four roots (XToolkit gone: 41,592 → 39,576 reachable types against the image with AWT; cmp-demo 13,450 → 11,853)
took its executable from 156.1 to 153.3 MB and its `.deb` from 47.1 to 46.6 MB.

## What still needs AWT on Windows and macOS

- `DeepLinkHandler.register` (deprecated) and `installAwtAppleEventHandler` need `java.awt.Desktop`;
  `nucleusApplication { onDeepLink { } }` does not: tao's `application:openURLs:` feeds it.
- `NucleusUiThread` uses `EventQueue` (AWT EDT detection).
- `launcher-windows` and `taskbar-progress` take a `java.awt.Window` in part of their API
  (`WindowsWindowHandle`, overlay icon, thumbnail toolbar).
- `graalvm-runtime` sets `swing.defaultlaf` and ships AWT / font substitutions (harmless: nothing
  reaches them in a `noJavaDesktop` image, see [Native images](#native-images-graalvm)).
- Third-party: FileKit's AWT / Swing pickers (Linux uses the portal picker,
  [awt-toolkit-free.md](awt-toolkit-free.md)), JNA's `WindowUtils`, Skiko's `SkiaLayer` /
  `Setup.init`; none is reached by a Tao app on Linux.
- Line heights: Jewel computed them with AWT under the default HiDPI transform; the Skia formula
  reproduces AWT's `FontMetrics.getHeight()` for an identity transform. Compared on Windows with
  scales from 1.25 to 3, for sizes from 6 to 40 px by half pixels: always equal for Inter; for
  JetBrains Mono, 1 px less than AWT at one to four half sizes per scale (13.5, 23.5, 27.5, 33.5 px),
  where its descent falls on AWT's rounding limit.

## Windows (x64)

Windows 11, cmp-demo and the Lab, release (ProGuard) JVM builds and native images. Every Lab probe was
opened in a process of its own: no `java.desktop` class on the JVM, no AWT DLL in the native image.
Clipboard (text, HTML, PNG, DIB, files), typing, IME field, wheel, cursors, drags inside the window
(text, URL, file), popups, context menus, dialogs and FileKit's native pickers work. The NSIS
installer of cmp-demo goes from 37.4 to 31.8 MB (JVM) and from 22.6 to 19.7 MB (native image). Found
there:

- **`jdk.accessibility` goes with `java.desktop`.** The L3 metadata registers
  `com.sun.java.accessibility.internal.AccessBridge` for JNI, and its methods take `Component`,
  `JTable`...: the native image kept `WToolkit`. The packages of `jdk.accessibility` and
  `jdk.unsupported.desktop` now count as `java.desktop`, and the services both provide are excluded.
- The AWT DLLs were still copied beside the executable, and `GraalVmInitializer` loaded
  `fontmanager.dll`, which brings `awt.dll`, `java.dll` and `jvm.dll` in.
- "Copy image" published `PNG` only, and an image offered only as a DIB was announced as `image/png`
  and then failed to read.

Not checked: a drop from another app, a real scaled display, MSIX.

## macOS (arm64)

macOS 27.2, debug builds: cmp-demo (JVM and native image) and the Lab (JVM, every probe opened by an
OS deep link) start and load no `java.desktop` class on the JVM. Not checked: real keyboard and
pointer input, inbound drops, release (ProGuard) builds, the Lab's native image.

- `--add-opens=java.desktop/...` is left out of the default JVM arguments (one warning each).
- Native image: the AWT dylibs are not copied, and `sun.lwawt`, `com.apple.laf`, `com.apple.eawt`…
  count as `java.desktop` packages: the L3 metadata registered `LWCToolkit` and its peers, which
  kept the whole toolkit in the image.

## Pitfalls and rejected attempts

- **A lambda returning an AWT type loads it when the lambda is created**, not when it runs: its
  `invokedynamic` carries the return type in a `MethodType`. `val image: BufferedImage? by lazy { }`
  in the clipboard transferables failed their constructor, i.e. every paste of another process's
  content, plain text included (an app pasting its own copy gets its own entry back and hides it).
  Typing the property `Any?` is not enough, Kotlin keeps the inferred type: `lazy<Any?> { }`.

- **Native image: dropping every "tainted" type whole breaks libraries.** `com.sun.jna.Native` has
  one `Component` method; removing its registration would kill JNA. Drop members, not classes.
- **Native image: `AbortOnTypeReachable` only shows the first reason**, and "manually created
  constant" names none (it is `ObjectScanner.OtherReason.UNKNOWN`, used by the JNI feature, the
  reflection builder and plain universe lookups alike). The call-tree CSV (direct invokes from
  non-AWT code into AWT) found the code roots, a grep of every metadata directory the registration
  roots; neither shows the generic-signature and queryable-member roots. What found those: a
  `-J-javaagent` on the builder that instruments `com.oracle.svm.hosted.reflect.*` and
  `com.oracle.svm.hosted.jni.*` methods to dump the stack (and the method being registered) when an
  argument names the type. `-H:+PrintImageObjectTree` and `-H:+PrintJNIMethods` were dead ends
  here (the type is not in the heap; the natives listed are never invoked);
  `-H:+ReportDynamicAccessInference` crashes CE 25.6.5.1.
- **Kotlin lambda bodies are not `ACC_SYNTHETIC`** (`private static final …$lambda$0`): a rule
  that waits for the synthetic flag never applies; match the name and `ACC_PRIVATE`.

- **The verifier loads classes for assignability checks.** A method returning
  `object : java.awt.Component() {}` as `Component`, or passing a `TaoSyntheticDropEvent` where a
  `DropTargetDragEvent` is expected, makes the verifier load the AWT superclass while verifying
  the *whole enclosing class*: the class fails even if that path never runs. A top-level `val`
  failed, then `by lazy` still failed; the AWT code must live in a class of its own (the nested
  `TaoAwtKeyEvent.Source`, `TaoAwtDragEvents`, `AwtCalls`).
- **ProGuard recomputes the stack map frames**, and a guard is not enough: in the release Lab,
  `ClipboardPayload.from` had `if (absent) null else (imageFlavor as? Image)?.toBufferedImage() ?:
  decodeImage(png)`; ProGuard's frame at the `?:` merges `java.awt.Image` and `BufferedImage`, the
  verifier loads both to check it, and the whole companion fails on the first copy, behind the
  guard (the debug build worked). The AWT side moved to `AwtClipboardImages`, called only when the
  module exists. Every E2E must also run on a **release** build.
- **Linking every class to find these does not work with reflection**: `getDeclaredMethods()` /
  `getDeclaredFields()` link the class but also resolve the signature types, so every class with a
  `BufferedImage` field or parameter is reported (406 "failures" in the debug Lab, most harmless).
  A real check needs a link without reflection (a CDS dump of a class list, or an ASM verifier
  that loads classes the way HotSpot does); not done.
- **Catch types are resolved at link time**: one `catch (HeadlessException)` fails the whole
  class (Compose's `PlatformClipboard_desktopKt`, at the first `RootNodeOwner`).
- **`instanceof` / `checkcast` of an AWT class on a non-null object throws
  `NoClassDefFoundError`**; on `null` it does not resolve. Hence the carriers are checked first and
  the Compose accessors are short-circuited.
- **`DataFlavor.imageFlavor` is `null`** without `java.desktop` (the JDK cannot load
  `java.awt.Image` and swallows the error); Kotlin's non-null parameter checks then throw an NPE
  far from the cause (`ClipboardPayload.from` on Ctrl+C).
- **Hand-written stack map frames**: `FrameNode(F_NEW, nLocal, …)` with `nLocal = 0` gave
  `VerifyError: Bad local variable type`; use the method's full initial locals.
- **Skiko's `FontMetrics` is a value class**: Java cannot call its mangled getters, so the hooks
  are Kotlin.
- **Single-use streams**: the Lab's transferable returned one `ByteArrayInputStream`; the
  clipboard read it twice and published empty `image/png` bytes (`Failed to Image::makeFromEncoded`
  on read-back). Return a fresh stream per `getTransferData`.
- **`grep` here is a ugrep wrapper that skips binary files**: searching `.class` files needs
  `command grep -a`.
- **Mutter RemoteDesktop coordinates are window fractions in the E2E**, but an X11 window is not
  maximized, so the same fractions miss the controls; compute them per backend.
