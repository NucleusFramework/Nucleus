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

Checked and found fine:

- `DeepLinkHandler`: only the deprecated `register` touches `Desktop`.
- The Linux clipboard: `ProvideTaoClipboard` uses GTK.

### The transform

`AwtToolkitFreeTransform` (`plugin-build/.../internal/transforms/`) is an artifact transform on the
non-test runtime classpaths, like the LCD and layer-damage ones (`requestPatchedRuntimeVariant`):

- The attribute is `dev.nucleusframework.awt-toolkit-free`.
- It is on by default. Opt out with `-Pnucleus.compose.awtToolkitFree.patch=false`.
- It dispatches on the jar name: `skiko-awt-*` (not `skiko-awt-runtime`) and `foundation-desktop-*`.
  Every other jar passes through.
- It checks every member it needs first. If one is missing (a Compose / Skiko refactor), it logs a
  warning and copies the jar unchanged. The build never fails, and the app only loses the fix.
- It writes stack map frames by hand (`EXPAND_FRAMES`, `F_NEW`), not with `COMPUTE_FRAMES`, which
  would need the whole classpath to resolve common supertypes.

`window-runtime` compiles against a stub `NucleusWheelEvent` (`src/composeStubs`, `compileOnly`,
never packaged). Without the patch (IDE run, hot reload, no plugin) the `LinkageError` is caught
once, and wheel events go through the AWT event again, starting the toolkit as before.

### Still starting the toolkit

- **Windows / macOS clipboard.** Compose's AWT clipboard starts the toolkit on the first copy or
  paste. Linux uses GTK. The fix is a native clipboard per OS, still to do.
- **App code** that uses `java.awt.Desktop`, `Toolkit`, Swing dialogs, or `java.awt.Robot`.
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
- **`AccessBridge` / `AccessibleRole` and the accessibility bundles.** On Windows the clipboard still
  starts the toolkit. A JAWS user's `assistive_technologies` setting then loads the bridge, and a
  missing class is an `AWTError`.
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
- `--keep` keeps before/after screenshots of a wheel scroll.

Verified on Linux (Wayland and X11, JVM and native image) for cmp-demo and the Lab: no toolkit
thread, toolkit never instantiated, scrolling and typing work, and the Lab renders Jewel's fonts and
icons from the pruned native image. Windows and macOS are not covered by this E2E.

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
