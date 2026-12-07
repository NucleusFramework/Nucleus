# AWT-toolkit-free Tao apps

A Nucleus app on `window-runtime` (Tao) has no AWT window, so it must never start the AWT
toolkit (`XToolkit` / `WToolkit` / `LWCToolkit`). Starting it costs a lot and adds a second UI thread:

- on Linux, an X11 connection even under native Wayland;
- the `AWT-XAWT`, `AWT-EventQueue-0` (EDT), `AWT-Shutdown` and `TimerQueue` threads;
- Compose callbacks run on the EDT, beside the Tao main thread that owns the composition. That is
  a threading bug, not only a cost.

`java.awt` *data* types are fine: `DataFlavor` / `Transferable` for the clipboard and DnD,
`java.awt.Font`, `BufferedImage`, geometry. Loading `libawt` / `libawt_xawt` for an event class
initialiser is fine too: it opens no display.

## What started it, and what replaced it

| Trigger | Path to the toolkit | Fix |
| --- | --- | --- |
| Compose `postDelayed` (`RectManager` throttling, on every window's first layout) | Skiko `MainUIDispatcher` → `SwingDispatcher` → `SwingUtilities.invokeLater` | Plugin transform: `MainUIDispatcher_awtKt.getMainUIDispatcher()` returns a generated `org.jetbrains.skiko.NucleusMainUIDispatcher` that forwards to `Dispatchers.Main` (Tao's). It falls back to `SwingDispatcher` when no Main module exists: Compose 1.13 desktop no longer brings `kotlinx-coroutines-swing`, so `Dispatchers.Main` can throw |
| Wheel scrolls fed to Compose | `TaoSyntheticMouseWheelEvent` is a `java.awt.event.MouseWheelEvent`, and `MouseEvent.<clinit>` calls `Toolkit.getDefaultToolkit()` | Plugin transform: foundation's `DesktopScrollable_desktopKt.getScrollAmount` / `getShouldScrollByPage` / `isPreciseWheelRotation` first read a generated `androidx.compose.foundation.gestures.NucleusWheelEvent` carrier (`scrollAmount`, `scrollByPage`, `preciseWheelRotation`). `window-runtime` puts that carrier in `PointerEvent.nativeEvent` (`TaoWheelEventCarrier`), and still sends the AWT event when the class is missing |
| `LocalUriHandler` on Windows / macOS | Compose's default `PlatformUriHandler` → `Desktop.getDesktop().browse` | `TaoUriHandler` (renamed from `TaoLinuxUriHandler`) opens links with the OS opener on every OS: `open`, `rundll32 url.dll,FileProtocolHandler`, `xdg-open`. It runs on a daemon thread |
| `NucleusUiThread.post` before the Tao loop registers its executor | `EventQueue.invokeLater` | Under `WindowBackend.Tao` the block is held, then run by `setExecutor` |
| Copy / paste | Compose's `AwtPlatformClipboard` → `Toolkit.getSystemClipboard()`; foundation's paste enablement also reads `Clipboard.awtClipboard` synchronously. On Linux the copy / paste itself already went through GTK (#582), but `Clipboard.nativeClipboard` was still AWT's, so the first right-click in a text field started `XToolkit` | `ProvideTaoClipboard` gives every window a native `TaoNativeClipboard`, over the Win32 clipboard, NSPasteboard and the GTK selection (see below) |

Checked and found fine:

- `DeepLinkHandler`: only the deprecated `register` touches `Desktop`.

### The native clipboards (Windows, macOS, Linux)

The platform-agnostic part is shared (`clipboard/TaoNative*`): `TaoNativeClipboard` /
`TaoNativeClipboardManager` (Compose's `Clipboard` and the deprecated `ClipboardManager`, with the
AWT fallback for JVM-local flavors), `TaoNativeAwtClipboard` (the `java.awt.datatransfer.Clipboard`
base), `TaoClipboardOwnership` (the last published entry, keyed by the OS clipboard's generation) and
`ClipboardPayload` (what a `Transferable` carries that an OS clipboard takes). Each platform only
reads a snapshot and publishes a payload in its own formats.

#### Windows

`window-runtime` reads and writes the Win32 clipboard itself (`clipboard/TaoWindows*`,
`ffi/NativeTaoWindowsClipboardBridge`, `native/src/platform/windows/clipboard.rs`):

- **The Rust side is format-agnostic**, a thin layer over `clipboard-win` (BSL-1.0): open the
  clipboard for the window's HWND (10 attempts 5 ms apart, Chromium's value), list its formats, read
  one as raw bytes, publish a set of formats after one `EmptyClipboard`, and CF_HDROP (typed,
  because `DragQueryFileW` already handles wide and ANSI `DROPFILES`). Every entry point runs under
  `catch_unwind` and returns null / false. The release profile is `panic = "abort"`, so that guard
  only helps in dev builds; the bodies avoid every panicking path instead.
- **Every codec is Kotlin** (`TaoWindowsClipboardFormats.kt`, `TaoWindowsClipboardImages.kt`, unit-tested): CF_UNICODETEXT as
  UTF-16LE (exact, lone surrogates included), CF_HTML, RTF (bytes, NUL-terminated), "PNG" written
  next to a 32-bit straight-alpha CF_DIBV5, and CF_DIB / CF_DIBV5 read by prepending a
  `BITMAPFILEHEADER` and handing the BMP to ImageIO.
- **CF_HTML is our own.** `clipboard-win`'s writer is spec-correct but its reader parses
  `trim_start_matches('0')` (so `0000000000` and `-1` fail) and takes no context, so both
  directions are Kotlin: UTF-8 byte offsets, `-1` and zero-padded values accepted, the
  `<!--StartFragment-->` markers as a fallback when the offsets are wrong, and padding past
  `EndHTML` ignored. `fragmentHtmlFlavor` (and a bare `text/html` String) is the fragment,
  `allHtmlFlavor` the whole context. A written document gets its markers inside its `<body>`; a
  fragment is wrapped.
- **Flavors** are AWT's for the same formats (string, `text/html` ×4, `text/rtf` as stream and
  String, image + `image/png` stream, file list + `text/uri-list`). Text is read up front, the rest on
  first use, behind a `GetClipboardSequenceNumber` check (a stale snapshot reads as `IOException`).
- **`nativeClipboard` is a `java.awt.datatransfer.Clipboard` subclass** (`TaoWindowsAwtClipboard`),
  not AWT's system clipboard: foundation's context menu and text toolbar call
  `Clipboard.awtClipboard?.isDataFlavorAvailable(...)` synchronously, and returning AWT's object
  there would start the toolkit on the first right-click.
- **`AnnotatedString` survives an in-app copy / paste** the way AWT keeps it: the last published
  `Transferable` is handed back while the sequence number is the one our write produced (shared by
  every window; `TaoClipboardOwnership`). `ClipboardOwner.lostOwnership` is delivered lazily, on the next access after
  another process wrote.
- **Any thread.** Win32 clipboard calls pair `OpenClipboard` / `CloseClipboard` inside one native
  call, so nothing hops to the Tao thread; Compose already reads transferables on `Dispatchers.IO`.

The headful cases (`WindowsClipboardHeadfulCases`) check every format both ways against another
process (.NET's WinForms clipboard in a Windows PowerShell child) and HTML / RTF against Word over
COM (Word's delay-rendered copy, then Word pasting our HTML with `wdFormatHTML`), with an AWT
fallback that fails the case if it is consulted.

#### macOS

`window-runtime` reads and writes the general NSPasteboard itself (`clipboard/TaoMacOs*`,
`ffi/NativeTaoMacOsClipboardBridge`, `native/macos/clipboard.m`):

- **The native side is format-agnostic too**: list the types, read one as a String (`stringForType:`,
  which also serves the UTF-16 and legacy text types) or as raw bytes, publish an ordered list of
  (type, bytes) on one item after one `clearContents`, and file URLs (one item each, read with
  `readObjectsForClasses:`). It is linked into `libnucleus_tao_dnd.dylib` beside `dnd.m` (same
  framework, JNI exports that survive, no new library for CI to verify). Strings cross as UTF-16.
- **Any thread, one autorelease pool per call.** Compose reads on `Dispatchers.IO`; hopping to the
  main thread would deadlock a main-thread caller blocking on an IO one, and a JVM thread has no pool
  (every `NSData` read would leak).
- **Types**: `public.utf8-plain-text`, `public.html`, `public.rtf`, `public.png` then `public.tiff`
  (ImageIO's TIFF reader), `public.file-url`. Written richest first: PNG + TIFF (what AWT and older
  Cocoa readers ask for), HTML, RTF, text. Flavors are AWT's for the same types.
- **HTML is declared UTF-8.** macOS HTML has no CF_HTML header, and Cocoa's HTML import (WebKit:
  TextEdit, Mail, Pages) decodes `public.html` as Latin-1 unless it declares a charset (`café` came
  back `cafÃ©`). Like Chromium, we prefix `<meta charset='utf-8'>` when there is no declaration, and
  the fragment flavors strip that exact prefix (or take the `<!--StartFragment-->` part when there
  are markers); `allHtmlFlavor` is the whole HTML.
- **File paths are normalized to NFC.** NSURL hands back the file system representation, decomposed
  (`e` + U+0301); the JDK reports macOS paths in NFC, and a `File` compared with one of its own
  would not be equal.
- **The generation is `changeCount`**, bumped by every `clearContents` from any process; the same
  `AnnotatedString` hand-back and lazy `lostOwnership` as on Windows.

The headful cases (`MacOsClipboardHeadfulCases`) check every type both ways against another process
(AppKit from `osascript -l JavaScript`), including the Cocoa text system: an `NSAttributedString`
written the way a text view copies it (we read its RTF, bold included), and our HTML read back by
`NSAttributedString`, bold and non-ASCII intact. Clipboard sync tools (AnyDesk, Universal
Clipboard) may rewrite the pasteboard between the peer's write and our read; one run of the file
list case saw a single file that way.

#### Linux

`window-runtime` reads and writes the GTK `CLIPBOARD` selection of the default display, i.e. the
clipboard of whichever GDK backend the window runs on, Wayland or X11 (`clipboard/TaoLinux*`,
`ffi/NativeTaoLinuxClipboardBridge`, `native/linux/nucleus_tao_linux_clipboard.c`, GTK `dlopen`-ed):

- **One selection carries every format.** The C side is format-agnostic like the other two: one
  `gtk_clipboard_set_with_data` with GTK's text targets (`gtk_target_list_add_text_targets`, served
  with `gtk_selection_data_set_text`, so GTK converts to `STRING` / `COMPOUND_TEXT` itself) plus any
  number of raw (MIME target, bytes) pairs; reads are the target list, the text, the raw bytes of one
  target, any image re-encoded to PNG by GdkPixbuf, and `text/uri-list`. Before this, each format
  was its own `gtk_clipboard_set_*` call, so a copy carried only one of them (text won).
- **Targets**, as Chromium, Firefox, LibreOffice and the GTK file managers write and read them:
  `image/png`; `text/html`; `text/rtf` + `application/rtf` (`text/richtext` read too); `text/uri-list`
  (CRLF, `file:///` URIs) + `x-special/gnome-copied-files` (`copy`, then one URI per line), which
  Nautilus, Nemo and Caja paste from. An image offered without `image/png` (BMP, TIFF, JPEG) is read
  through GdkPixbuf.
- **HTML is declared UTF-8 with Chromium's prefix** (`<meta http-equiv="content-type"
  content="text/html; charset=utf-8">`), which Chromium strips again on paste; on read a leading
  charset `<meta>` is stripped from the fragment flavors, the `<!--StartFragment-->` markers win
  when present, and a UTF-16 BOM (what Firefox wrote for years) is honoured.
- **Threading is GTK's.** GTK is only touched on its thread, the Tao loop (`Dispatchers.Main`). The
  suspending path Compose uses (`TaoNativeAwtClipboard.readContents` / `write` / `clearContents`)
  hops there and waits on GTK's asynchronous requests; the blocking `java.awt.datatransfer.Clipboard`
  methods (paste enablement, the deprecated `ClipboardManager`) use `gtk_clipboard_wait_for_*` on that
  thread, which spin a nested main loop until the owner answers, and the asynchronous requests from
  any other thread. Nothing is `@Synchronized` here, unlike Win32 / NSPasteboard: a caller holding the
  monitor while it waits on the GTK thread would deadlock with that thread entering it.
- **The generation is our write's serial while it owns the selection**, 0 once GTK called its clear
  function (another client took the selection, or we cleared it): the C side keeps it, readable from
  any thread. Same `AnnotatedString` hand-back and lazy `lostOwnership` as elsewhere. X11 and Wayland
  report a change between two *foreign* owners only through the event loop, so a lazy read from such
  a snapshot returns the new owner's data for that target (or `IOException` when it has none).
- **Clipboard managers** keep every target after we exit (`gtk_clipboard_set_can_store`), as
  `gtk_clipboard_set_text` did.

The headful cases (`LinuxClipboardHeadfulCases`) check every format both ways against another
process, a GTK 3 client in a Python child (PyGObject) that owns the selection with
`gtk_selection_owner_set` + `selection-get` and reads it with `gtk_clipboard_wait_for_*`, plus UTF-16
HTML, a BMP-only image, the ownership hand-back and the blocking reads on the Tao thread. They run on
X11 only (an X11 selection needs no focus, a Wayland client's does), so run them under Xvfb with the
app forced onto X11 (GDK falls back to `wayland-0` when `WAYLAND_DISPLAY` is unset):

```bash
env -u WAYLAND_DISPLAY GDK_BACKEND=x11 NUCLEUS_TAO_LINUX_RENDERER=x11 xvfb-run -a \
  ./gradlew :window-runtime:taoHeadfulTest -Dnucleus.tao.headful.filter="GTK clipboard"
```

The #582 cases in `ClipboardHeadfulCases` cover Wayland with `wl-copy` / `wl-paste`.

### The transform

`AwtToolkitFreeTransform` (`plugin-build/.../internal/transforms/`) is an artifact transform on the
non-test runtime classpaths, like the LCD and layer-damage ones (`requestPatchedRuntimeVariant`):

- The attribute is `dev.nucleusframework.awt-toolkit-free`.
- It is on by default. Opt out with `-Pnucleus.compose.awtToolkitFree.patch=false`.
- It dispatches on the jar name: `skiko-awt-*` (not `skiko-awt-runtime`), `foundation-desktop-*`
  and `filekit-dialogs-jvm.jar` (FileKit publishes it without a version). Every other jar passes
  through.
- It checks every member it needs first. If one is missing (a Compose / Skiko refactor), it logs a
  warning and copies the jar unchanged. The build never fails, and the app only loses the fix.
- It writes stack map frames by hand (`EXPAND_FRAMES`, `F_NEW`), not with `COMPUTE_FRAMES`, which
  would need the whole classpath to resolve common supertypes.

`window-runtime` compiles against a stub `NucleusWheelEvent` (`src/composeStubs`, `compileOnly`,
never packaged). Without the patch (IDE run, hot reload, no plugin) the `LinkageError` is caught
once, and wheel events go through the AWT event again, starting the toolkit as before.

### Still starting the toolkit

- **Something at launch on macOS** (not the clipboard). In the Lab on the JVM, `LWCToolkit` is
  instantiated 0.75 s after start, before any copy or paste: `+[AWTStarter starter:headless:]` runs
  on the AppKit main thread (inside Tao's `-[NSApplication run]`). Not tracked down yet. Note that
  `LWCToolkit` being *class-initialised* proves nothing (`CGraphicsEnvironment.<clinit>` does it);
  count instances (`jcmd <pid> GC.class_histogram -all | grep LWCToolkit`) instead.
- **A clip entry with only JVM-local flavors** (a custom `DataFlavor`, nothing textual, no image,
  no file), on every OS: the native clipboard cannot publish it and hands it to Compose's AWT one.
- **App code** that uses `java.awt.Desktop`, `Toolkit`, Swing dialogs, or `java.awt.Robot`.
- **Nothing in FileKit any more** (Linux). Its AWT `FileDialog` and Swing `JFileChooser` fallbacks
  for a missing XDG portal are replaced by the portal picker itself (see below): without a portal, a
  pick fails instead of starting the toolkit.
- **Not the toolkit:** `java.awt.Font.createFont` / `BufferedImage.createGraphics` (Jewel measures
  Inter with them) start the `Java2D Disposer` thread and, on Linux, an X11 `GraphicsEnvironment`
  connection. That is the font manager, not the toolkit: no EDT, no `AWT-XAWT`. The E2E reports it
  as a note.

## GraalVM metadata: no Swing for a Tao app

Some reflection registrations in the shipped metadata were roots for all of Swing and Compose's AWT
window stack:

- Swing look-and-feel and UI-delegate constructors: `GTKLookAndFeel`, `SynthLookAndFeel`,
  `WindowsLookAndFeel`, `MetalRootPaneUI`, `BasicPanelUI`, `WindowsRootPaneUI`.
- `JRootPane`, `JLayeredPane` and `JPanel`.
- `androidx.compose.ui.awt.ComposeWindow` / `ComposeDialog` / `ComposeWindowPanel` / `SwingInteropViewGroup`, …
- Skiko's `SkiaLayer` / `HardwareLayer`.

A registered constructor is an analysis entry point, so native-image compiled all of it. None of it
can run on Tao, which has no AWT window. Those entries, their resource bundles and the Swing `plaf`
resource globs were removed from:

- `library-metadata/jdk-awt.json`, `compose-ui.json` and `skia-skiko.json`;
- `platform-metadata/{linux,windows,macos}-reachability-metadata.json`.

The X11 heavyweight peers (`XFramePeer`, `XDialogPeer`, `XCanvasPeer`, `XContentWindow`) went too.

Kept on purpose:

- **Every JNI field / method that an AWT `initIDs` reads.** Examples: `AWTEvent`, `Component`,
  `KeyEvent`, `Font`, `sun.font.*`, the Java2D loops. Without them, loading the class throws
  `NoSuchFieldError` at run time, and Compose's API types (`java.awt.Cursor`, event classes, fonts)
  still load them.
- **`XDesktopPeer.supportedActions`.** `java.awt.Desktop` reads it from native code, so an app calling
  `Desktop.browse` would crash without it.
- **`AccessBridge` / `AccessibleRole` and the accessibility bundles.** The Windows clipboard no longer
  starts the toolkit, but `Toolkit.getDefaultToolkit()` stays reachable (app code, the clipboard's
  fallback for JVM-local flavors, `Desktop`), and it loads assistive technologies itself: a JAWS
  user's `assistive_technologies` setting then loads the bridge, and a missing class is an
  `AWTError`. Removing it needs the toolkit to be unreachable, not merely unstarted.
- **`XToolkit`, `SunToolkit` and the font-manager entries.** The toolkit is still statically
  reachable through the paths above.

An app that really uses Swing in a native image (a `JOptionPane`, `JFileChooser`) adds the
look-and-feel it uses back to its own `reachability-metadata.json`. `GraalVmInitializer` already
sets `swing.defaultlaf` to Metal.

### Measured (cmp-demo, Linux x64, GraalVM CE 25.6.5.1, stripped)

| | Before | After | Δ |
| --- | --- | --- | --- |
| Reachable methods | 89 437 | 65 183 | −27.1 % |
| Reachable types | 16 648 | 13 422 | −19.4 % |
| Code area | 21.97 MiB | 13.92 MiB | −36.6 % |
| Image heap | 30.88 MiB | 24.88 MiB | −19.4 % |
| Executable | 56 114 536 B | 41 368 888 B | −14.7 MB (−26.3 %) |
| App directory | 113 975 888 B | 99 230 240 B | −14.7 MB (−12.9 %) |
| `.deb` (xz) | 31 953 316 B | 27 446 240 B | −4.5 MB (−14.1 %) |
| `.rpm` | 31 965 589 B | 27 460 597 B | −4.5 MB (−14.1 %) |
| `.AppImage` | 41 289 012 B | 35 720 998 B | −5.6 MB (−13.5 %) |

For reference, a fully headless image of the same app (`graalvm { headless = true }`, no AWT at
all) has a 13.5 MiB code area. The transform alone changes no size (+6 reachable methods): the
toolkit is still statically reachable, and the size comes from the metadata.

### A real app: the Lab, and the four ways back into Swing

The same metadata change gained little on the Lab (−3 500 methods, −2.7 MB executable): Swing was
still compiled in. Four independent roots each kept all of it, and removing any one of them alone
changed almost nothing (−80 methods, then −2 700):

| Root | Why it keeps Swing | Fix |
| --- | --- | --- |
| `window-runtime`'s own metadata registered `javax.swing.JPanel` constructors | A stale entry: the synthetic event sources became a bare `java.awt.Component` long ago (see `TaoSyntheticKey`). A `JPanel` constructor runs `updateUI()`, which pulls in the whole look-and-feel | Entry removed |
| `kotlinx-coroutines-swing` on the classpath | Its Oracle metadata (L2) registers about a dozen `…UI.createUI` methods (`BasicPopupMenuUI`, `MetalButtonUI`, …), reached as soon as `kotlinx.coroutines.swing.Swing` is | Lab dependency removed (unused: nothing used `Dispatchers.Swing`) |
| FileKit's Linux picker builds an `AwtFilePicker` and a `SwingFilePicker` as fallbacks for a missing XDG portal | Creating them is enough: every FileKit call ends in `PlatformFilePicker.openFilePicker(...)` on a receiver read through a `Lazy`, which the analysis cannot narrow, so every instantiated implementation is compiled. Removing only the directory-picker call does not help, and the AWT one is no way out: the X11 `FileDialog` peer builds a Swing `JTextField` (`XTextFieldPeer$XAWTTextField`) | `AwtToolkitFreeTransform` hands the portal picker in both places in `PlatformFilePicker.Companion.createPlatformFilePicker()`. Without a portal a pick now fails instead of opening AWT or Swing on top of a Tao window. With the portal, and on macOS and Windows, nothing changes |
| The Lab's `swing-tao` fixture | A Swing frame on the Tao loop, on purpose | Fixture removed |

One path stays in every app and costs little: Skiko's `Library.load` → `Setup.init` →
`setSystemLookAndFeel` → `UIManager.setLookAndFeel` (Metal defaults). With no Swing component ever
instantiated, the UI delegates stay out.

**How to find them.** The call-tree CSV (`-H:+PrintAnalysisCallTree`) attributes too much: virtual
calls are over-approximated, so a type like `HardwareLayer` or a megamorphic `Runnable.run` looks
like the cause when it is not. What settles it is the type that gets *instantiated*:

```kotlin
graalvm {
    buildArgs.addAll(
        "-H:+UnlockExperimentalVMOptions",
        "-H:ReportAnalysisForbiddenType=javax.swing.JComponent:Instantiated",
    )
}
```

The build fails at the first allocation of a forbidden type (subtypes included) with the exact
parsing context, e.g. `JFileChooser` ← `SwingFilePicker.callSwingFilePicker` ←
`FileKit_jvmKt$platformOpenFilePicker$2`. Remove that root, rebuild, repeat until the build passes.
`-H:AbortOnTypeReachable` is less useful: it also fires on a mere signature reference.

Measured on the Lab (Linux x64, GraalVM CE 25.6.5.1, with #1037's JDK shims). "Metadata only" is
the pruned metadata alone; "No Swing" adds the four fixes above. FileKit is still in the image and
`-H:ReportAnalysisForbiddenType=javax.swing.JComponent:Instantiated` passes:

| | `main` | Metadata only | No Swing |
| --- | --- | --- | --- |
| Reachable methods | 202 175 | 198 641 | 184 975 |
| Code area | 65.33 MiB | 64.23 MiB | 58.26 MiB |
| Image heap | 99.06 MiB | 97.69 MiB | 94.69 MiB |
| Executable | 173 161 960 B | 170 540 520 B | 161 168 872 B |
| App directory | 235 380 456 B | 203 011 720 B | 193 640 072 B |
| `.deb` | 60 055 184 B | 52 624 452 B | 49 673 228 B |
| `.rpm` | 60 171 977 B | 52 719 601 B | 49 771 813 B |
| `.AppImage` | 83 818 004 B | 74 520 970 B | 70 577 434 B |

The app-directory drop from `main` to "Metadata only" is mostly #1037 (a 9 KB `libjvm.so` stub
instead of 29.6 MB).

## E2E

`scripts/awt-toolkit-free-e2e.py` boots a nested `gnome-shell --headless` (its own D-Bus session and
Wayland socket), launches the app there, and drives a real pointer and keyboard through
`org.gnome.Mutter.RemoteDesktop`: clicks, discrete and smooth wheel scrolls, typing,
Ctrl+A / C / V, corner and title-bar hovers. It then reads back the threads, the mapped `awt`
libraries, and who loaded the toolkit:

```bash
JCMD=/usr/lib/jvm/java-25-openjdk-amd64/bin/jcmd scripts/awt-toolkit-free-e2e.py -- <java> -jar <uber.jar>
scripts/awt-toolkit-free-e2e.py --x11 --scroll-at 0.1,0.6 --type-at 0.5,0.022 -- examples/lab/app/build/compose/binaries/main/graalvm-app/NucleusLab/nucleus-lab
```

- On a JVM, threads come from `jcmd Thread.print`, and the toolkit's loader is printed as a Java
  stack through `-XX:LogClassLoadingCauseFor` (on a launcher, through `JAVA_TOOL_OPTIONS`).
- A native image has neither: threads come from `/proc/<pid>/task/*/comm`, which Substrate sets
  from the Java name and cuts to its last 15 characters (`AWT-EventQueue-0` reads `WT-EventQueue-0`).
- `--keep` keeps before/after screenshots of a wheel scroll, and one of the context menu.
- `--memory` logs RSS, PSS, private and anonymous memory from `/proc/<pid>/smaps_rollup` once the
  window is up.

Verified on Linux (Wayland and X11, JVM and native image) for cmp-demo and the Lab: no toolkit
thread, toolkit never instantiated, scrolling and typing work, and the Lab renders Jewel's fonts and
icons from the pruned native image. Windows and macOS are not covered by this E2E.

The run ends with a right click where it typed, which opens the text context menu (Paste enablement
reads `Clipboard.awtClipboard` synchronously). Aim it at a text field, or it checks nothing: on the
Lab's clipboard probe, `LAB_PROBE=input.clipboard … --keep --type-at 0.45,0.264` puts it on the
Draft field, and `--keep` saves `context-menu.png` to confirm the menu opened.

`--clipboard` (on the Lab's clipboard probe) also exchanges the clipboard with another Wayland or X11
client: Mutter's RemoteDesktop clipboard (`EnableClipboard`, `SetSelection`, `SelectionRead`) plays
the other app. The desktop offers text and `text/html`; the app pastes into Draft and copies it back
(the desktop must read the exact text, emoji and Hebrew included); `--copy-html-at` clicks "Copy
HTML" and the desktop must read `text/html` with Chromium's charset `<meta>`; `--read-at` clicks
"Read clipboard" on the desktop's HTML and `--keep` saves `html-read.png`. Lab coordinates:
`--type-at 0.45,0.264 --copy-html-at 0.27,0.303 --read-at 0.219,0.343` on Wayland, `--x11 --type-at
0.396,0.25 --copy-html-at 0.30,0.29 --read-at 0.244,0.33` on X11. Verified in all four
configurations (JVM / native image × Wayland / X11), and by hand against Chrome 158 under Xvfb
(X11): "Copy HTML" pastes as `<b>…</b> <i>…</i>` in a `contenteditable`, and a bold/italic
selection Chrome copied is read back as its fragment, without the `<meta>`.

**Windows, by hand** (the Lab's `input.clipboard` probe, `LAB_PROBE=input.clipboard`, driven from
outside the process: `java.awt.Robot` would start the toolkit being checked). Ctrl+A / C / V in a text
field, a right-click context menu (Paste enabled, i.e. the synchronous `awtClipboard` read), every
"Copy …" button, reads, the watch poll, and text / HTML / files copied by another process: on the
JVM (`:examples:lab:app:run`) no `AWT-Windows` / `AWT-EventQueue-0` thread in `jcmd Thread.print`; in
the native image (`runGraalvmNative`) no `SunAwtToolkit` window in the process. Signals to use:

- **Not `WToolkit` being loaded.** `Win32GraphicsEnvironment.<clinit>` calls `WToolkit.loadLibraries()`,
  so `jcmd VM.classes` lists `sun.awt.windows.WToolkit` as initialised in every Tao app, toolkit or not
  (the Windows twin of the `XToolkit` / `XWM` pitfall below).
- **A native image names no Windows thread** (Substrate does not call `SetThreadDescription`), so
  there is no thread list to read. The toolkit's constructor creates its hidden `SunAwtToolkit` window;
  enumerate the process's windows (`EnumWindows` plus `FindWindowEx(HWND_MESSAGE, …)`, by pid) and look
  for that class. A two-line `Toolkit.getDefaultToolkit().getSystemClipboard()` program shows it.

**macOS, by hand** (same probe, JVM, driven with CGEvent clicks and System Events keystrokes from
outside the process): every "Copy …" button, Read, the watch poll seeing external writes, Cmd+A / C / V
in the draft field and a right-click menu with Paste enabled. No `sun.lwawt.macosx.CClipboard` instance
and no `AWT-EventQueue-0` thread afterwards; `TaoMacOsAwtClipboard` is the only clipboard instance.
The `LWCToolkit` instance that does exist predates any clipboard use (see "Still starting the toolkit").
`pbcopy` without a UTF-8 `LANG` writes MacRoman: use `LANG=en_US.UTF-8 pbcopy` when testing non-ASCII.

## Pitfalls and rejected attempts

- **Only the last `-XX:LogClassLoadingCauseFor` counts.** It takes one class name, as a prefix
  match. Several flags log only the last class.
- **Key on `sun.awt.X11.XWM`, not `XToolkit`.** `X11GraphicsEnvironment` loads the `XToolkit` class
  for its statics without starting the toolkit, which gives a false positive. `XWM` is loaded by
  `XToolkit`'s constructor alone.
- **The nested shell's `DISPLAY` and `XAUTHORITY`.** Without `DISPLAY`, AWT switches to headless
  silently (it loads `libawt_headless`) and the check proves nothing. Without the nested Xwayland's
  `XAUTHORITY`, the app fails with "Invalid MIT-MAGIC-COOKIE".
- **Match the app's window by pid.** GNOME's Desktop Icons extension opens a full-screen window in
  the nested shell at the same time.
- **Compose 1.13 has no `kotlinx-coroutines-swing`.** The generated dispatcher must not assume a
  Main module, hence the `IllegalStateException` fallback in its `<clinit>`.
- **The generated dispatcher does not implement `Delay`, and keeps `isDispatchNeeded = true`.**
  Compose's `postDelayed` must stay asynchronous, as with Swing, so it never runs inline inside
  layout.
- **Wheel input needs time to land.** The first wheel events of a run can arrive before the surface
  has the pointer. The E2E clicks first and sends several rounds.
- **Metadata entries that look like Swing but are JNI fields of `initIDs` cannot go.** Removing them
  compiles fine and fails at run time with `NoSuchFieldError`.
- **Swing has several roots, and each one keeps all of it.** Removing them one at a time and
  measuring shows no gain until the last one goes. Find them all with
  `-H:ReportAnalysisForbiddenType` first, then measure.
- **The call-tree CSV is not a culprit list.** Its virtual-call edges are over-approximated; trust the
  instantiation context of `ReportAnalysisForbiddenType`.
- **AWT is not a Swing-free fallback on Linux.** `FileDialog`'s X11 peer is built from Swing
  components, so swapping FileKit's Swing picker for its AWT one kept Swing.
- **FileKit's jar has no version in its name** (`filekit-dialogs-jvm.jar` in the Gradle cache). A
  `startsWith("filekit-dialogs-jvm-")` filter never matched it.
- **.NET Framework reads CF_HTML as ANSI.** `Clipboard.GetText(TextDataFormat.Html)` decodes the
  payload with the system code page, so a correct UTF-8 payload comes back as mojibake there. Word and
  Chromium read it as UTF-8; the headful case undoes .NET's decoding before comparing.
- **ASM keeps the old class name in the constant pool** when a `ClassWriter` is built from the
  `ClassReader`. Check the instructions (`NEW` operands), not the bytes, to prove a type is no
  longer built.
