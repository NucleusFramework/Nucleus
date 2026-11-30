# webview internals

Imported from NucleusFramework/ComposeNativeWebview as one **Kotlin Multiplatform** module, `webview` (`nucleus.webview`, package `dev.nucleusframework.webview`, Apache-2.0: the API and the Android / iOS implementations derive from KevinnZou/compose-webview-multiplatform, THIRD_PARTY_NOTICES §10).

- `commonMain`: `WebView(state, navigator, webViewJsBridge, …)`, `WebViewState`, `WebViewNavigator`, settings, cookies, the JS bridge (`WebViewJsBridge`, `IJsMessageHandler`), request interception.
- `jvmMain` (desktop): a `NativeView` from `window-runtime` around the platform engine: WebView2 on Windows, WKWebView on macOS, WebKitGTK on Linux (natives `nucleus_webview`, plus `WebView2Loader.dll` as a sidecar on Windows). Outside a Tao window there is no `NativeView` host and the WebView stays an empty box.
- `androidMain` (`android.webkit.WebView`), `iosMain` (`WKWebView`, KVO observer through the `observer` cinterop), `wasmJsMain` (an IFrame).

Logging goes through `KLogger`, which reaches `java.util.logging` (`dev.nucleusframework.webview`) on the JVM.

## Shared desktop rules (`WebViewDesktop.kt`)

- Each composition owns the backend it creates. It used to reuse the live one found in `state.webView`: a recreated composition (the WebView moved under another parent, a keyed list reordered) took the backend the old composition's `onDispose` destroyed right after, leaving a dead, blank WebView. The `NativeView` is keyed on the backend for the same reason (it keeps the platform view its factory made first, so a new backend never got its bounds). `onDispose` only clears `state.webView` / the bridge / the cookie manager if they still point at its own backend.
- A backend that cannot be made degrades to an empty WebView (logged): the factory used to throw inside composition and take the application down. A creation that fails later (WebView2 gives up after 12 s to over a minute) lands in `state.errorsForCurrentRequest`, and the loading state goes to `Finished` instead of `Initializing` forever.
- `WebViewState` outlives its backend: attaching a new live one resets `loadingState` to `Initializing`. It kept the `Finished` the previous backend left, so a moved or recreated WebView read as loaded before its page existed.
- `LoadingState` comes from a 120 ms poll of the backend. There is no "document ready" shortcut any more: the URL is known as soon as a navigation starts, and treating "loading with a URL" as `Finished` reported pages that did not exist yet (page scripts and the bridge called too early). A backend whose `isLoading` can stick must be fixed in the backend.
- `errorsForCurrentRequest` holds the main-frame failures of the latest request (ComposeNativeWebview#69): the poller clears it when a request starts or one ended unseen between two polls (`completedNavigations` moved), then adds the failures `drainLoadErrors` tagged with the latest finished navigation. macOS and WebKitGTK report them; WebView2 does not yet (`NavigationCompleted.IsSuccess`).
- `WebViewJsBridge.dispatch` catches and logs a handler that throws (all platforms): the exception escaped into the composition that drains the IPC queue and closed the application.

## Windows (WebView2)

`webview/src/main/native/windows/`: `webview_host.cpp` (one host per window), `webview_view.cpp` (lifecycle, marshalling), `webview_ops.cpp` (navigation, scripts, cookies, capture), `webview_jni.cpp`. Rewritten after the torture suite; each rule below fixes something it caught.

- **One host per HWND.** A window accepts one DirectComposition target, so the views of a window share one device + target + container visual; each view adds its own visual on top (z-order and hit-testing follow creation order). A target per view made every WebView after the first fail and the app abort.
- **`SetWindowSubclass`**, not `SetWindowLongPtr`: the old chain could not be unwound out of order, so a foreign subclass installed after it left a dangling procedure that sent every message to `DefWindowProc` (Compose went deaf).
- **Input.** `NativeView` replays unconsumed Compose pointer events on the window (`hwnd == 0`); the subclass feeds them to the view's `SendMouseInput`. A click on a view that is not up yet (still being created, or failed) is swallowed: nobody consumed it, it re-entered Tao's own WndProc from inside its pointer dispatch, and the window froze for good. Placement is recorded at once for that reason, ready or not, and applied when WebView2 is there.
- **Thread affinity.** Everything WebView2 / DComp touches runs on the window's thread. JNI entry points called from another thread post their work there (a registered message handled by the subclass); creation must run there (composition does). Off-thread calls used to fail silently (`RPC_E_WRONG_THREAD`): scripts never answered, navigations were dropped.
- **Asynchronous creation.** Creation used to pump a nested `GetMessage` loop until WebView2 answered: every Tao event ran inside the composition that created the view, and a `WM_QUIT` taken there was lost. It is now asynchronous on the window's own loop; work requested meanwhile is queued in order and run once the controller exists. One environment per user data folder, shared by its views (one browser process), released with its last view.
- **Requests carry an id** (scripts, cookies, captures) both ways. Answers used to be matched to callers by arrival order per view. Every waiter is answered exactly once: by WebView2, or empty when the view is released, its window is destroyed (`WM_NCDESTROY` closes its views) or its creation fails. `setCookie` / `removeCookies` answer once WebView2 stored the change, so a `getCookies` issued after them sees it.
- **Strings stay UTF-16** across JNI (`NewString` / `GetStringRegion`). `NewStringUTF` takes modified UTF-8, so astral characters arrived as garbage; U+0000 cut a message short. IPC messages are read as WebView2's JSON form and decoded in Kotlin, since `TryGetWebMessageAsString` returns a NUL-terminated string. Lone surrogates come back as U+FFFD: Chromium serializes through UTF-8 (a WebView2 limit, not ours).
- **Loading state.** `isLoading` is set before the new URL is published: a poll in between saw "not loading, has a URL" and declared a page that did not exist yet `Finished`.
- **Large HTML.** `loadHtml` navigates to a `data:` URL (keeps back/forward history). Past Chromium's 2 MiB URL limit (where `NavigateToString` also stops) the page is served from memory through `WebResourceRequested` under `https://nucleus-webview.invalid/page/<n>` (the last four stay, for history). Such a page has that origin, not an opaque one. `baseUrl` is not honoured (a `data:` URL has none).
- **Profiles.** WebView2's default profile is `<exe>.WebView2` next to the executable: next to `java.exe` in development, and inside Program Files, where the app cannot write, once installed per machine. The default is now `%LOCALAPPDATA%\<NucleusApp.appId>\WebView2`. Incognito views get a temporary folder that is deleted when its browser process exits (the environment is kept alive until `BrowserProcessExited`; the event is never raised for an environment already released).
- Navigation listeners must all allow a navigation; one that throws allows it (logged). `about:`, `data:`, `blob:` and the served-page origin are never offered to listeners or the request interceptor.
- `WebView2Loader.dll` is loaded from next to `nucleus_webview.dll` with `LOAD_WITH_ALTERED_SEARCH_PATH`; the old code changed the process-wide `SetDllDirectory`.
- `NUCLEUS_WEBVIEW_TRACE=1`: one stderr line per input dispatch and release step, to locate a hang or a lost event.

## Torture

`./gradlew :webview:jvmTest --tests '*WindowsWebViewTortureTest*'` on Windows, `--tests '*MacWebViewTortureTest*'` on macOS, `--tests '*LinuxWebViewTortureTest*'` on Linux (headful: a real engine in a real Tao window, ~2 min, ~6 on Linux). Each scenario runs `torture/WebViewTortureMain` in its own JVM (a real `nucleusApplication` hosting WebViews through the public `WebView` composable, driven from a side thread) and reports `CHECK ok|fail` lines; the child's whole output goes to `webview/build/torture/<scenario>.log`. Oracles come from the page itself (JavaScript), the engine or the OS (`TortureOs`: `WindowsTortureOs`, `MacTortureOs`), never from the backend's own bookkeeping. Windows posts clicks to the window like real input (a cross-thread `SendMessage` runs the handler inside an input-synchronous call, which real input never does); macOS posts `NSEvent`s to `NSApp` from the main thread, so they go through AppKit, Tao, Compose and the NativeView replay like a real mouse. Linux drives a uinput device (an absolute pointer and a keyboard, see Linux below): kernel input, through libinput, the compositor, GDK, Tao and the replay.

The scenarios below are shared unless marked; strings come back exactly as sent on macOS and Linux (JavaScriptCore stays UTF-16), with lone surrogates as U+FFFD on Windows.

| Scenario | Checks |
|---|---|
| `js-roundtrip` | hostile strings (NUL, astral, lone surrogate, 300 k chars, separators) come back intact; 300 scripts in flight each answer their own caller, once; a throwing script answers |
| `ipc` | the same strings through `window.ipc.postMessage`, in order; `Finished` means the page's own scripts ran |
| `lifecycle` | seeded create / dispose churn at every stage (before creation, mid-load, scripts in flight): every callback answered once, handles / GDI / USER / `msedgewebview2` processes bounded, Compose still gets clicks |
| `multi` | two WebViews in one window load their own pages and get their own clicks (overlap: the one on top); removing one leaves the other alive |
| `threads` | scripts, navigation and cookies from plain threads and background coroutines |
| `subclass` | a foreign `SetWindowLongPtr` subclass installed after the WebView, removed before it: the window keeps working |
| `nav-storm` | 120 rapid navigations end on the last one, `Finished`, title published; a throwing listener does not wedge loading |
| `cookies` | 40 cookies set in parallel, 8 parallel reads each see all of them; `removeAllCookies` empties the jar |
| `screenshot` | 12 concurrent captures each decode at the WebView's size |
| `recreate` / `rehost` | a new state, or a move under another parent, gives a new live WebView laid out in its slot; the old processes go |
| `resize` | 40 random resizes converge (`innerWidth` / `innerHeight`), clicks land |
| `js-bridge` | hostile strings round-trip through `kmpJsBridge.callNative`; a throwing handler is contained; the bridge exists before a new document's first script |
| `reentrancy` | a script callback and a navigation listener that remove their own WebView |
| `big-html` | 0.5, 1.5 and 3 MB pages load |
| `data-dir` | no profile next to `java.exe`; the default lives under `%LOCALAPPDATA%`; the incognito folder is deleted |
| `create-failure` | an impossible profile: calls are answered, the error is reported, a sibling WebView works |
| `window-close` | a second window closed with live WebViews and calls in flight, 4 times |
| `interceptor` | `Reject` leaves the page and the loading state alone; `Modify` redirects |
| `click-pending` | clicks on WebViews not up yet do not freeze the window |
| `exit-live` | the JVM exits with live WebViews and calls in flight, and leaves no `msedgewebview2` behind |
| `keyboard` (macOS, Linux) | a click gives the page the keyboard; posted key events reach its input; ⌘A / ⌘C / ⌘X / ⌘V / ⌘Z / ⇧⌘Z edit it (the user's pasteboard is restored), and ⌘A leaves it alone once Compose has the keyboard. Linux: the Ctrl chords, a page that handles Ctrl+Z itself keeps it; the clipboard is not restored |
| `load-error` (macOS, Linux) | a refused connection lands in `errorsForCurrentRequest`, the next page clears it, an interceptor refusal is no error |
| `hash-bridge` (shared, run on macOS and Linux) | the JS bridge keeps answering across `location.hash` changes (ComposeNativeWebview#42) |
| `page-background` (macOS, Linux) | the page's own background shows in a capture |
| `data-dir` (macOS, Linux) | two WebViews on one `dataDirectory` share cookies; another directory and incognito do not |
| `lossy-html` (macOS, Linux) | HTML holding a lone surrogate loads |
| `context-menu` (Linux) | three right clicks reach the page and open WebKit's menu (closed with Escape) without taking the app down (ComposeNativeWebview#45); the page and Compose still take clicks |

Windows only: `subclass`, `data-dir`, `create-failure`, `click-pending` (WebView2 profiles and the asynchronous creation have no macOS counterpart: a WKWebView exists once `nativeCreate` returns).

The macOS child runs with `NSZombieEnabled=YES` and `MallocScribble=1` (a message to a released view or a read of freed memory crashes it) and `OBJC_DEBUG_MISSING_POOLS=YES`: a scenario fails on an object of the WebView code autoreleased without a pool. AppKit and WebKit leave their own on their threads (`_LSDatabase`, `CUI*`, `NSURL`, `WKRBSAssertionDelegate`, one `NSHTTPCookie` per store on its first `setCookie`), so the check matches our classes only. Mach ports are allowed 6 per WebView in `lifecycle`: WebKit keeps 3 of every WKWebView it made (a bare Objective-C loop creating, loading and releasing WKWebViews shows it); the JVM shows about 5, the rest not attributed yet. WebKit content processes are counted by responsible process (they are launchd's children, charged to the app that launched the JVM) and start time.

Seeds are printed (`[torture] WebView <scenario> seed=`); rerun with `-PwebviewSeed=<seed>`, scale the churn with `-PwebviewIterations=<n>`, run one scenario with `-PwebviewScenario=<name> --tests '*WindowsWebViewTortureTest*named*'` (or `*MacWebViewTortureTest*named*`, `*LinuxWebViewTortureTest*named*`). The engine-specific scenarios of macOS and Linux live in `torture/EngineScenarios.kt`.

Not covered: keyboard and IME on Windows (Win32 sends keys to the focused HWND, which only a real keyboard reaches), IME on macOS, HiDPI other than the machine's (the dev machine is 100 %), and Compose content drawn over a WebView (the tests post input straight to the window, below the blending overlay that real input reaches first).

Compose note for test authors: a `continue` inside a composable `for` loop makes Compose recreate the keyed groups after a removed item instead of moving them; filter the list instead.

## macOS (WKWebView)

`webview/src/main/native/macos/`: `webview_view.m` (one `NucleusWebView` per handle: creation, delegates, KVO, release), `webview_ops.m` (navigation, scripts, cookies, capture), `webview_jni.m`. Rewritten on the Windows rules; each line below is a bug of the imported backend.

- **Handles are registry ids**, not pointers: a call on a released view finds nothing. The imported handle was the object's address, freed on release.
- **Thread affinity.** WebKit is only touched on the main thread; JNI entry points called from another thread queue their work there in order. Getters (`isLoading`, URL, title, history) read state the main thread caches from KVO, so they never touch WebKit off it. Every entry point, dispatched block and completion handler has its own autorelease pool: Tao's loop does not drain one around main-queue blocks, and a JNI call from a plain thread has none.
- **Requests carry an id** (scripts, cookies, captures) and every waiter is answered once, empty when the view is released. `setCookie` / `removeCookies` answer once WebKit stored the change. Script results are JSON like WebView2's (`null` for `undefined` and for a script that throws).
- **Strings stay UTF-16** across JNI. `loadHtml` turns unpaired surrogates into U+FFFD before loading: `loadHTMLString` loads nothing at all for such a page.
- **Loading state.** `WKWebView.loading` only turns on when the web process starts the provisional load: between `loadRequest` and that, a poll saw "not loading, has a URL" and declared the page finished. A navigation started here is loading from the call on, until WebKit reports it (started, finished, failed, refused by a listener; a 10 s watchdog for one it never reports, a same-document one). The view also counts finished navigations (`completedNavigations`): a small `loadHtml` page with no title starts and ends between two polls and still has `about:blank` as its URL, and stayed `Initializing` for good.
- **Release order.** `NativeView` removes the view from its window *after* the composition destroyed the backend; the backend used to remove and free it first, under the host. The `NSView` NativeView gets carries a reference of its own, dropped by the platform view's `dispose()`.
- The script message handler holds the view weakly (WKUserContentController retains its handlers: the view kept itself alive). Navigation listeners must all allow a navigation, main frame only, a throwing one allows it. `about:`, `data:`, `blob:` are never offered.
- **No forced background.** The imported backend injected `html, body { background-color: #fff !important }` into every page. A non-white or transparent background now turns off `drawsBackground` and colours the layer.
- **Edit shortcuts** (ComposeNativeWebview#68). The view is a `WKWebView` subclass whose `performKeyEquivalent:` sends ⌘X / ⌘C / ⌘V / ⌘A / ⌘Z / ⇧⌘Z to the responder chain while the page has the keyboard: a Mac app's Edit menu owns them, and Nucleus's has no key equivalents (Compose handles those keys itself), so they beeped. Once Compose has the keyboard they go to Compose as before.
- **Load errors** (ComposeNativeWebview#69): `didFailProvisionalNavigation` / `didFailNavigation` reach `errorsForCurrentRequest`, except a load cancelled by the one replacing it (`NSURLErrorCancelled`) and one a listener refused (WebKit 102).
- `dataDirectory` names a website data store of its own (`dataStoreForIdentifier`, a UUID derived from the path, macOS 14+; older systems use the default store and log it): WebKit decides where stores live. Incognito is the non-persistent store. `openDevTools` makes the page inspectable (Safari's Develop menu): WebKit has no public call that opens the inspector.

## Linux (WebKitGTK)

`webview/src/main/native/linux/`: `webview_view.c` (registry, GTK thread, web contexts, signals, creation and release), `webview_ops.c` (navigation, scripts, cookies, capture), `webview_jni.c` (strings, callbacks). Rewritten on the macOS rules; each line below is a bug of the imported backend or something the torture caught.

- **Handles are registry ids**, not the address of the backend's state (freed on release while calls were on their way).
- **Thread affinity.** GTK and WebKit are only touched on the GTK thread, Tao's event loop (the thread of the first `nativeCreate`, i.e. composition). JNI entry points called from another thread attach an idle source to GTK's default context, so the work runs on that loop in order; never `g_main_context_invoke`, which runs it on the calling thread whenever that thread can acquire the context. Getters read state the GTK thread caches (`notify::uri` / `title` / `is-loading`, `load-changed`, the back-forward list's `changed`) under the view's lock. The imported backend called GTK from whatever thread called it.
- **Requests carry an id** (scripts, cookies, captures) both ways and every waiter is answered once, empty when the view is released; answers used to be paired with callers by arrival order. `setCookie` / `removeCookies` answer once WebKit stored the change; `removeAllCookies` clears the data manager's cookies.
- **Strings stay UTF-16** across JNI (`GetStringRegion` / `NewString`, UTF-8 converted by hand). WebKit's C API is UTF-8, so: a lone surrogate in a script travels as its `\uXXXX` escape (a string literal gives that very unit back; elsewhere it was a syntax error anyway), in HTML, URLs and cookies it becomes U+FFFD. Script results are `jsc_value_to_json` (JSON.stringify escapes U+0000 and lone surrogates; `null` for `undefined`, a value JSON cannot hold or a script that throws), IPC messages too, decoded in Kotlin. The imported backend used `NewStringUTF` and `g_strescape`, which escapes every non-ASCII byte as octal: script results and cookie values with any non-ASCII character came back mangled.
- **Loading state.** `is-loading` turns on when the provisional load starts, after the call; the URL is published from inside it. A navigation started here is loading from the call on, until WebKit reports it (started, failed, refused by a listener; a 10 s watchdog for one it never reports). `completedNavigations` counts finished navigations; a failed one is counted at `load-failed`, not at the `FINISHED` that follows, so its error is tagged with the right request.
- **Load errors** (ComposeNativeWebview#69): `load-failed` reaches `errorsForCurrentRequest`, except a cancelled load and a policy interruption. The signal is handled: WebKitGTK's default handler loads an error page of its own, a navigation that moved the count past the failed one (the torture caught it). The previous page stays, as on macOS.
- **Widget lifetime.** `NativeView` takes no reference on the `GtkWidget`, and its detach (`gtk_container_remove`) runs before `dispose()`. The backend keeps its own reference until its teardown; the platform view holds another, dropped by its `dispose()`. Teardown (on the GTK thread) disconnects every handler and stops loading without unparenting the widget: `NativeView` still places it until it detaches it. The toplevel destroyed first (window closed) destroys the widget: `destroy` tears the backend down.
- **One web context per data directory**, shared by its views (one network process, one cookie jar), released with its last view; incognito views share one ephemeral context. The default profile is `$XDG_DATA_HOME/<appId>/webkitgtk` (cache under `$XDG_CACHE_HOME`), cookies in `cookies.sqlite` there. The imported backend made a context per view, and an ephemeral one when no directory was given: cookies were never shared between views nor kept.
- **Undo keys.** WebKitGTK takes its key bindings from GtkTextView, which has no undo in GTK 3 (browsers bind it as an application action), so Ctrl+Z did nothing. The backend handles Ctrl+Z, Ctrl+Shift+Z and Ctrl+Y after WebKit: the page sees the key first and a page that handles it (`preventDefault`) keeps it. Cut, copy, paste and select all are WebKit's own.
- Navigation listeners must all allow a navigation (the imported backend allowed it when any did); a throwing one allows it. `about:`, `data:`, `blob:` are never offered. WebKitGTK 4.1 does not say which frame a navigation action targets: subframe navigations are offered too.
- **No forced background.** The imported backend injected `html, body { background-color: #ffffff !important }` into every opaque page; the view's background colour now shows under a page that has none.
- `openDevTools` turns developer extras on and shows the inspector.

Wayland only: on X11 the Compose surface is a separate window above the GTK tree and the embedded widget does not show (a `window-runtime` limit, `NucleusPlatformView.GtkWidget`).

**Torture on Linux.** Wayland gives no client a way to inject input or to know where its window is, and synthetic `TaoWindow.dispatch` input never reaches an embedded widget (the replay forwards the real GDK event). `LinuxTortureOs` creates a uinput device (an absolute pointer and a keyboard; the QEMU tablet kind libinput treats as a mouse) and calibrates it once per run: it sweeps the desktop, records where Compose sees the pointer, and fits one line per axis, then checks a target lands within 3 px. It needs a Wayland session and a writable `/dev/uinput` (the `uinput` group); without them the suite is skipped (no Wayland) or fails (no uinput). The test moves the real pointer, clicks inside its own window and takes the clipboard: leave the machine alone while it runs. The `lifecycle` leak check counts threads and descriptors of the process and the WebKit processes it spawned (`/proc`). GLib criticals in the child's output fail the scenario.

Not covered on Linux: X11, IME, HiDPI other than the machine's.
